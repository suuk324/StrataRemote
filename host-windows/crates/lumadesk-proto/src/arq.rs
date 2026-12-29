//! Lightweight ordered reliable ARQ framing running inside UDP channel `0x01` (ReliableControl).
//! The original protocol uses three logical streams on the same UDP connection.
//! - stream_id 0: Control (auth, config, cursor shapes, clipboard, stats, power)
//! - stream_id 1: File Transfer (yields bandwidth to video pacing)
//! - stream_id 2: Remote Terminal (ConPTY interactive shell)
//!
//! v5 assigns 1 to control and 2 to bulk. Callers using a different wire
//! mapping must pass the traffic class to `ArqStreamEngine::with_class`.

use std::collections::{BTreeMap, VecDeque};
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};

use crate::MAX_ARQ_CHUNK_PAYLOAD;

pub const ARQ_HEADER_LEN: usize = 12;

pub const STREAM_CONTROL: u8 = 0;
pub const STREAM_FILE: u8 = 1;
pub const STREAM_TERMINAL: u8 = 2;

/// Wire stream numbers differ between the original protocol and v5.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ArqClass {
    Interactive,
    Bulk,
}

pub const ARQ_FLAG_ACK: u8 = 0x01;
pub const ARQ_FLAG_FIN: u8 = 0x02;
pub const ARQ_FLAG_MSG_START: u8 = 0x04;
pub const ARQ_FLAG_MSG_END: u8 = 0x08;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArqPacket {
    pub stream_id: u8,
    pub arq_flags: u8,
    pub msg_seq: u32,
    pub ack_seq: u32,
    pub ack_sack_mask: u16,
    pub payload: Vec<u8>,
}

impl ArqPacket {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(ARQ_HEADER_LEN + self.payload.len());
        out.push(self.stream_id);
        out.push(self.arq_flags);
        out.extend_from_slice(&self.msg_seq.to_le_bytes());
        out.extend_from_slice(&self.ack_seq.to_le_bytes());
        out.extend_from_slice(&self.ack_sack_mask.to_le_bytes());
        out.extend_from_slice(&self.payload);
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < ARQ_HEADER_LEN {
            return Err(anyhow!("ARQ packet shorter than 12-byte header"));
        }
        Ok(Self {
            stream_id: bytes[0],
            arq_flags: bytes[1],
            msg_seq: u32::from_le_bytes(bytes[2..6].try_into().unwrap()),
            ack_seq: u32::from_le_bytes(bytes[6..10].try_into().unwrap()),
            ack_sack_mask: u16::from_le_bytes(bytes[10..12].try_into().unwrap()),
            payload: bytes[12..].to_vec(),
        })
    }
}

struct InFlightChunk {
    pkt: ArqPacket,
    // Only first transmissions on the current path can provide RTT samples.
    first_sent: Option<Instant>,
    last_sent: Instant,
    retries: u32,
    sack_holes: u8,
}

struct RetryTiming {
    rto: Duration,
    fast_threshold: u8,
    tail_probe: Option<Duration>,
}

impl RetryTiming {
    fn delay(&self, chunk: &InFlightChunk) -> Duration {
        if chunk.sack_holes >= self.fast_threshold {
            return (self.rto / 2).min(Duration::from_millis(20));
        }
        if chunk.retries == 0 {
            if let Some(probe) = self.tail_probe {
                return self.rto.min(probe);
            }
        }
        self.rto
            .saturating_mul(1u32 << chunk.retries.min(3))
            .min(Duration::from_millis(900))
    }
}

/// Per-logical-stream ARQ sender/receiver engine (reusable across Control, File, Terminal).
pub struct ArqStreamEngine {
    pub stream_id: u8,
    class: ArqClass,
    next_tx_seq: u32,
    in_flight: BTreeMap<u32, InFlightChunk>,
    pending_tx: VecDeque<ArqPacket>,

    next_rx_seq: u32,
    rx_ooo: BTreeMap<u32, ArqPacket>,
    assembling_msg: Vec<u8>,
    ready_messages: VecDeque<Vec<u8>>,
    ack_dirty: bool,
    pub max_window: usize,
    pub rto: Duration,
    chunk_payload: usize,
    srtt_ms: f64,
    rttvar_ms: f64,
}

impl ArqStreamEngine {
    fn initial_rto(class: ArqClass) -> Duration {
        Duration::from_millis(if class == ArqClass::Bulk { 120 } else { 90 })
    }

    /// Preserve sequence numbers and queued data when the underlying link changes.
    pub fn reset_path_timing(&mut self) {
        self.srtt_ms = 0.0;
        self.rttvar_ms = 0.0;
        self.rto = Self::initial_rto(self.class);
        for chunk in self.in_flight.values_mut() {
            chunk.first_sent = None;
            chunk.sack_holes = 0;
        }
    }

    pub fn new(stream_id: u8) -> Self {
        let class = if stream_id == STREAM_FILE {
            ArqClass::Bulk
        } else {
            ArqClass::Interactive
        };
        Self::with_class(stream_id, class)
    }

    pub fn with_class(stream_id: u8, class: ArqClass) -> Self {
        Self {
            stream_id,
            class,
            next_tx_seq: 1,
            in_flight: BTreeMap::new(),
            pending_tx: VecDeque::new(),
            next_rx_seq: 1,
            rx_ooo: BTreeMap::new(),
            assembling_msg: Vec::new(),
            ready_messages: VecDeque::new(),
            ack_dirty: false,
            max_window: if class == ArqClass::Bulk { 32 } else { 64 },
            rto: Self::initial_rto(class),
            chunk_payload: MAX_ARQ_CHUNK_PAYLOAD,
            srtt_ms: 0.0,
            rttvar_ms: 0.0,
        }
    }

    /// Sets a smaller fragmentation ceiling for a new transport path.
    pub fn with_chunk_payload(mut self, ceiling: usize) -> Self {
        self.set_chunk_payload(ceiling);
        self
    }

    /// Sets the chunk ceiling for new messages without reassigning existing sequence numbers.
    pub fn set_chunk_payload(&mut self, ceiling: usize) {
        self.chunk_payload = ceiling.clamp(1, usize::from(u16::MAX) - ARQ_HEADER_LEN);
    }

    pub fn set_max_window(&mut self, max_window: usize) {
        self.max_window = max_window.max(1);
    }

    /// Updates dynamic Jacobson/Karels RTO from a verified (non-retransmitted) RTT sample.
    pub fn update_rtt_sample(&mut self, rtt: Duration) {
        let sample_ms = (rtt.as_secs_f64() * 1000.0).clamp(1.0, 1500.0);
        if self.srtt_ms <= 0.0 {
            self.srtt_ms = sample_ms;
            self.rttvar_ms = sample_ms * 0.5;
        } else {
            let diff = (self.srtt_ms - sample_ms).abs();
            self.rttvar_ms = 0.75 * self.rttvar_ms + 0.25 * diff;
            self.srtt_ms = 0.875 * self.srtt_ms + 0.125 * sample_ms;
        }
        let raw_rto = self.srtt_ms + (4.0 * self.rttvar_ms).max(12.0);
        let (min_ms, max_ms) = if self.class == ArqClass::Bulk {
            (60.0, 450.0)
        } else {
            (35.0, 260.0)
        };
        self.rto = Duration::from_millis(raw_rto.clamp(min_ms, max_ms).round() as u64);
    }

    /// Splits a logical message into <=1120B ARQ chunks and queues them for reliable delivery.
    pub fn queue_message(&mut self, message: &[u8]) {
        if message.is_empty() {
            return;
        }
        let chunks: Vec<&[u8]> = message.chunks(self.chunk_payload).collect();
        let total = chunks.len();
        for (idx, chunk) in chunks.into_iter().enumerate() {
            let mut flags = 0u8;
            if idx == 0 {
                flags |= ARQ_FLAG_MSG_START;
            }
            if idx + 1 == total {
                flags |= ARQ_FLAG_MSG_END;
            }
            let seq = self.next_tx_seq;
            self.next_tx_seq = self.next_tx_seq.wrapping_add(1).max(1);
            self.pending_tx.push_back(ArqPacket {
                stream_id: self.stream_id,
                arq_flags: flags,
                msg_seq: seq,
                ack_seq: self.cumulative_ack(),
                ack_sack_mask: self.sack_mask(),
                payload: chunk.to_vec(),
            });
        }
    }

    pub fn in_flight_count(&self) -> usize {
        self.in_flight.len()
    }

    pub fn pending_count(&self) -> usize {
        self.pending_tx.len()
    }

    pub(crate) fn last_pending_sequence(&self) -> Option<u32> {
        self.pending_tx.back().map(|packet| packet.msg_seq)
    }

    fn cumulative_ack(&self) -> u32 {
        self.next_rx_seq.saturating_sub(1)
    }

    fn sack_mask(&self) -> u16 {
        let mut mask = 0u16;
        for bit in 0..16u32 {
            let Some(seq) = self.next_rx_seq.checked_add(1 + bit) else {
                break;
            };
            if self.rx_ooo.contains_key(&seq) {
                mask |= 1u16 << bit;
            }
        }
        mask
    }

    /// Processes an incoming ARQ packet and returns any newly completed whole messages.
    pub fn on_receive(&mut self, pkt: ArqPacket) -> Vec<Vec<u8>> {
        self.on_receive_at(pkt, Instant::now())
    }

    pub fn on_receive_at(&mut self, pkt: ArqPacket, now: Instant) -> Vec<Vec<u8>> {
        // 1. Process cumulative ACK + 16-bit SACK + Karn-safe dynamic RTT + SACK hole tracking
        // ACK 0 with a non-empty bitmap means the very first chunk is missing.
        if pkt.ack_seq > 0 || pkt.ack_sack_mask != 0 {
            let ack = pkt.ack_seq;
            let mut rtt_sample: Option<Duration> = None;
            let mut newly_sacked = 0u16;
            self.in_flight.retain(|&seq, chunk| {
                if seq <= ack {
                    if let (0, Some(sent)) = (chunk.retries, chunk.first_sent) {
                        rtt_sample = Some(now.saturating_duration_since(sent));
                    }
                    false
                } else {
                    true
                }
            });
            for bit in 0..16u32 {
                if (pkt.ack_sack_mask & (1u16 << bit)) != 0 {
                    let Some(sacked) = ack.checked_add(2 + bit) else {
                        continue;
                    };
                    if let Some(chunk) = self.in_flight.remove(&sacked) {
                        newly_sacked |= 1u16 << bit;
                        if let (0, Some(sent)) = (chunk.retries, chunk.first_sent) {
                            rtt_sample = Some(now.saturating_duration_since(sent));
                        }
                    }
                }
            }
            if let Some(sample) = rtt_sample {
                if sample >= Duration::from_millis(1) {
                    self.update_rtt_sample(sample);
                }
            }
            if newly_sacked != 0 {
                // Count distinct later chunks, not ACK datagrams. A coalesced
                // ACK can prove multiple arrivals; a duplicate proves none.
                for (&seq, chunk) in self.in_flight.iter_mut() {
                    let offset = seq - ack - 1;
                    if offset < 16 {
                        let later = (newly_sacked >> offset).count_ones() as u8;
                        chunk.sack_holes = chunk.sack_holes.saturating_add(later);
                    }
                }
            }
        }

        // 2. Process data payload if not pure ACK
        if pkt.msg_seq > 0 && !pkt.payload.is_empty() {
            self.ack_dirty = true;
            if pkt.msg_seq == self.next_rx_seq
                || (pkt.msg_seq > self.next_rx_seq && self.rx_ooo.len() < 512)
            {
                self.rx_ooo.entry(pkt.msg_seq).or_insert(pkt);
                while let Some(next_pkt) = self.rx_ooo.remove(&self.next_rx_seq) {
                    self.next_rx_seq += 1;
                    if (next_pkt.arq_flags & ARQ_FLAG_MSG_START) != 0 {
                        self.assembling_msg.clear();
                    }
                    self.assembling_msg.extend_from_slice(&next_pkt.payload);
                    if (next_pkt.arq_flags & ARQ_FLAG_MSG_END) != 0 {
                        let done = std::mem::take(&mut self.assembling_msg);
                        self.ready_messages.push_back(done);
                    }
                }
            }
        }

        self.ready_messages.drain(..).collect()
    }

    /// Collects packets ready to transmit right now (new window slots + fast/timed-out retransmissions + pure ACK).
    pub fn poll_transmit(&mut self, now: Instant) -> Vec<ArqPacket> {
        self.poll_transmit_budget(now, usize::MAX)
    }

    /// Bounded variant of `poll_transmit` that caps newly dequeued packets per tick (for bulk file QoS pacing).
    pub fn poll_transmit_budget(&mut self, now: Instant, max_new_pkts: usize) -> Vec<ArqPacket> {
        self.poll_transmit_limits(now, max_new_pkts, usize::MAX, |_| 0)
    }

    fn retry_timing(&self) -> RetryTiming {
        let bulk = self.class == ArqClass::Bulk;
        // A single last control chunk has no later traffic to expose a gap.
        // Allow one probe after 1.5 smoothed RTTs, with a jitter guard and a
        // 35 ms floor. Subsequent retries use normal exponential backoff.
        let tail_probe = (!bulk && self.in_flight.len() == 1
            && self.pending_tx.is_empty() && self.srtt_ms > 0.0)
            .then(|| {
                let ms = self.srtt_ms + (self.srtt_ms * 0.5).max(15.0);
                Duration::from_millis(ms.max(35.0).ceil() as u64)
            });
        RetryTiming {
            rto: self.rto,
            fast_threshold: if bulk { 3 } else { 2 },
            tail_probe,
        }
    }

    /// For event-driven senders without a periodic ARQ poll. No timer when
    /// idle. A full window waits for an ACK or its next actual retry.
    pub fn next_transmit_deadline(&self, now: Instant) -> Option<Instant> {
        if self.ack_dirty || (!self.pending_tx.is_empty() && self.in_flight.len() < self.max_window) {
            return Some(now);
        }
        let timing = self.retry_timing();
        self.in_flight.values()
            .map(|chunk| chunk.last_sent + timing.delay(chunk))
            .min()
    }

    /// Accounts for the wire budget before mutating queues, including retries and ACKs.
    pub fn poll_transmit_limits(
        &mut self,
        now: Instant,
        max_new_pkts: usize,
        mut bytes: usize,
        wire_size: impl Fn(usize) -> usize,
    ) -> Vec<ArqPacket> {
        let mut out = Vec::new();
        let ack = self.cumulative_ack();
        let sack = self.sack_mask();
        let timing = self.retry_timing();

        // 1. Retransmit SACK-detected holes or expired in-flight packets with exponential backoff
        for chunk in self.in_flight.values_mut() {
            if now.saturating_duration_since(chunk.last_sent) >= timing.delay(chunk) {
                let cost = wire_size(ARQ_HEADER_LEN + chunk.pkt.payload.len());
                if cost > bytes {
                    break;
                }
                bytes -= cost;
                chunk.pkt.ack_seq = ack;
                chunk.pkt.ack_sack_mask = sack;
                chunk.last_sent = now;
                chunk.retries = chunk.retries.saturating_add(1);
                chunk.sack_holes = 0;
                out.push(chunk.pkt.clone());
                self.ack_dirty = false;
            }
        }

        // 2. Send new queued chunks up to window & per-tick burst limit
        let mut sent_new = 0usize;
        while self.in_flight.len() < self.max_window && sent_new < max_new_pkts {
            let Some(next) = self.pending_tx.front() else {
                break;
            };
            let cost = wire_size(ARQ_HEADER_LEN + next.payload.len());
            if cost > bytes {
                break;
            }
            bytes -= cost;
            let mut pkt = self.pending_tx.pop_front().expect("pending chunk exists");
            pkt.ack_seq = ack;
            pkt.ack_sack_mask = sack;
            let seq = pkt.msg_seq;
            out.push(pkt.clone());
            self.in_flight.insert(
                seq,
                InFlightChunk {
                    pkt,
                    first_sent: Some(now),
                    last_sent: now,
                    retries: 0,
                    sack_holes: 0,
                },
            );
            sent_new += 1;
            self.ack_dirty = false;
        }

        // 3. Send standalone ACK if needed
        if self.ack_dirty && wire_size(ARQ_HEADER_LEN) <= bytes {
            self.ack_dirty = false;
            out.push(ArqPacket {
                stream_id: self.stream_id,
                arq_flags: ARQ_FLAG_ACK,
                msg_seq: 0,
                ack_seq: ack,
                ack_sack_mask: sack,
                payload: Vec::new(),
            });
        }

        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn link_change_preserves_data_but_excludes_old_ack_timing() {
        for id in [STREAM_CONTROL, STREAM_FILE] {
            let mut tx = ArqStreamEngine::new(id);
            let mut rx = ArqStreamEngine::new(id);
            let t = Instant::now();
            tx.queue_message(b"old");
            let old = tx.poll_transmit(t).pop().unwrap();
            tx.update_rtt_sample(Duration::from_millis(180));
            tx.reset_path_timing();
            assert_eq!(tx.rto, ArqStreamEngine::new(id).rto);
            assert_eq!(tx.in_flight_count(), 1);
            let late = t + Duration::from_millis(210);
            assert_eq!(rx.on_receive_at(old, late), [b"old".to_vec()]);
            tx.on_receive_at(rx.poll_transmit(late).pop().unwrap(), late);
            assert_eq!(tx.in_flight_count(), 0);
            assert_eq!(tx.srtt_ms, 0.0);
            tx.queue_message(b"new");
            let next = tx.poll_transmit(late).pop().unwrap();
            assert_eq!(next.msg_seq, 2);
            assert_eq!(rx.on_receive_at(next, late), [b"new".to_vec()]);
            tx.on_receive_at(rx.poll_transmit(late).pop().unwrap(), late + Duration::from_millis(16));
            assert_eq!(tx.srtt_ms, 16.0);
        }
    }

    #[test]
    fn repeated_sack_does_not_turn_reordering_into_a_fast_retry() {
        let mut tx = ArqStreamEngine::new(STREAM_CONTROL).with_chunk_payload(1);
        let mut rx = ArqStreamEngine::new(STREAM_CONTROL);
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        tx.queue_message(b"abc");
        let packets = tx.poll_transmit(start);
        rx.on_receive_at(packets[1].clone(), at(5));
        let sack = rx.poll_transmit(at(5)).pop().unwrap();
        assert_eq!((sack.ack_seq, sack.ack_sack_mask), (0, 1));
        for ms in [10, 11, 12] {
            tx.on_receive_at(sack.clone(), at(ms));
        }
        assert_eq!(tx.in_flight_count(), 2);
        assert!(tx.poll_transmit(at(24)).is_empty());
        rx.on_receive_at(packets[2].clone(), at(25));
        tx.on_receive_at(rx.poll_transmit(at(25)).pop().unwrap(), at(30));
        let retry = tx.poll_transmit(at(30));
        assert_eq!(retry.len(), 1);
        assert_eq!(retry[0].msg_seq, 1);
        assert_eq!(rx.on_receive_at(retry[0].clone(), at(35)), vec![b"abc".to_vec()]);
        tx.on_receive_at(rx.poll_transmit(at(35)).pop().unwrap(), at(40));
        assert_eq!(tx.next_transmit_deadline(at(40)), None);
    }

    #[test]
    fn a_window_blocked_sender_wakes_only_for_a_retry_or_new_credit() {
        let mut tx = ArqStreamEngine::new(STREAM_CONTROL).with_chunk_payload(1);
        tx.set_max_window(1);
        let start = Instant::now();
        assert_eq!(tx.next_transmit_deadline(start), None);
        tx.queue_message(b"ab");
        assert_eq!(tx.next_transmit_deadline(start), Some(start));
        let first = tx.poll_transmit(start).pop().unwrap();
        let retry = start + tx.rto;
        assert_eq!(tx.next_transmit_deadline(start), Some(retry));
        assert!(tx.poll_transmit_limits(retry, 1, ARQ_HEADER_LEN, |size| size).is_empty());
        assert_eq!(tx.next_transmit_deadline(retry), Some(retry));
        assert_eq!(tx.poll_transmit(retry)[0].msg_seq, first.msg_seq);
        assert_eq!(tx.next_transmit_deadline(retry), Some(retry + tx.rto * 2));
        let mut rx = ArqStreamEngine::new(STREAM_CONTROL);
        rx.on_receive_at(first, retry);
        tx.on_receive_at(rx.poll_transmit(retry).pop().unwrap(), retry);
        assert_eq!(tx.next_transmit_deadline(retry), Some(retry));
        assert_eq!(tx.poll_transmit(retry)[0].msg_seq, 2);
    }

    #[test]
    fn receiving_the_missing_head_can_drain_a_full_reorder_queue() {
        let mut tx = ArqStreamEngine::new(STREAM_FILE).with_chunk_payload(1);
        tx.set_max_window(513);
        let mut rx = ArqStreamEngine::new(STREAM_FILE);
        let now = Instant::now();
        let message = vec![42; 513];
        tx.queue_message(&message);
        let mut packets = tx.poll_transmit(now).into_iter();
        let first = packets.next().unwrap();
        for packet in packets {
            assert!(rx.on_receive_at(packet, now).is_empty());
        }
        assert_eq!(rx.rx_ooo.len(), 512);
        assert_eq!(rx.on_receive_at(first, now), vec![message]);
        assert!(rx.rx_ooo.is_empty());
    }

    #[test]
    fn arq_delivers_large_message_under_loss_and_reordering() {
        let mut tx = ArqStreamEngine::new(STREAM_CONTROL);
        let mut rx = ArqStreamEngine::new(STREAM_CONTROL);
        let payload: Vec<u8> = (0..5000).map(|i| ((i * 19 + 3) & 0xFF) as u8).collect();

        tx.queue_message(&payload);
        let t0 = Instant::now();
        let pkts = tx.poll_transmit(t0);
        assert_eq!(pkts.len(), 5);

        // Drop packet index 1 and reorder packets 2, 3, 4 before delivering
        let mut delivered = Vec::new();
        for &idx in &[0usize, 3, 2, 4] {
            let wire = pkts[idx].encode();
            let dec = ArqPacket::decode(&wire).unwrap();
            delivered.extend(rx.on_receive(dec));
        }
        assert!(delivered.is_empty());

        // Receiver emits SACK ack -> Sender learns packets 0,2,3,4 arrived; only packet 1 retransmits after RTO
        let acks = rx.poll_transmit(t0);
        for a in acks {
            tx.on_receive(a);
        }
        let retx = tx.poll_transmit(t0 + Duration::from_millis(130));
        assert_eq!(retx.len(), 1);
        assert_eq!(retx[0].msg_seq, 2);

        delivered.extend(rx.on_receive(retx[0].clone()));
        assert_eq!(delivered.len(), 1);
        assert_eq!(delivered[0], payload);
    }

    #[test]
    fn arq_dynamic_rto_and_sack_fast_retransmit() {
        let mut tx = ArqStreamEngine::new(STREAM_CONTROL);
        tx.update_rtt_sample(Duration::from_millis(20));
        tx.update_rtt_sample(Duration::from_millis(22));
        assert!(
            tx.rto <= Duration::from_millis(65) && tx.rto >= Duration::from_millis(35),
            "expected tightened dynamic control RTO, got {:?}",
            tx.rto
        );

        let mut rx = ArqStreamEngine::new(STREAM_CONTROL);
        let payload: Vec<u8> = (0..4000).map(|i| (i & 0xFF) as u8).collect();
        tx.queue_message(&payload);
        let t0 = Instant::now();
        let pkts = tx.poll_transmit(t0);
        assert!(pkts.len() >= 4);

        // Deliver pkt 0, drop pkt 1, then deliver pkt 2 and pkt 3 one by one so 2 SACK ACKs arrive
        rx.on_receive(pkts[0].clone());
        rx.on_receive(pkts[2].clone());
        for a in rx.poll_transmit(t0) {
            tx.on_receive(a);
        }
        rx.on_receive(pkts[3].clone());
        for a in rx.poll_transmit(t0) {
            tx.on_receive(a);
        }

        // Fast retransmit triggers at +22ms (well before RTO!)
        let fast = tx.poll_transmit(t0 + Duration::from_millis(22));
        assert_eq!(fast.len(), 1);
        assert_eq!(fast[0].msg_seq, pkts[1].msg_seq);
    }
}
