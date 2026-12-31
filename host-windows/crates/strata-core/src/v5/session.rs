use std::{
    collections::{HashMap, VecDeque},
    time::{Duration, Instant},
};

use anyhow::{ensure, Result};
use lumadesk_proto::arq::{ArqClass, ArqPacket, ArqStreamEngine, ARQ_HEADER_LEN};
use lumadesk_proto::crypto::{random_bytes, ReplayWindow, DIRECTION_C2S, DIRECTION_S2C};
use lumadesk_proto::{
    fec::{decode_missing_data, encode_parity},
    media::{
        decode_input_batch, encode_input_batch, open_udp_packet, seal_udp_packet, CursorPosPacket,
        InputEvent, NackBitmapPacket, UdpChannel, VideoCodecId, MAX_CURSOR_PACKET, UDP_HEADER_LEN,
    },
};

use super::pacer::{PacedPacket, PacerTx, PacketClass, MAX_BURST_BYTES};
use super::signal::{SessionKeys, StreamMode};

pub const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(8);
const OVERHEAD: usize = UDP_HEADER_LEN + 16;
const ARQ_FRAGMENT_HEADER: usize = 14;
pub const TELEMETRY_INTERVAL: Duration = Duration::from_millis(500);
// Host status normally arrives every 500 ms, even on a static desktop.
const LINK_SILENCE: Duration = Duration::from_secs(2);
const RESUME_GRACE: Duration = Duration::from_millis(150);
pub const NACK_DELAY: Duration = Duration::from_millis(6);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Route {
    Lan,
    Wan,
    Relay,
}

impl Route {
    pub const fn mtu(self) -> usize {
        match self {
            Self::Lan => 1360,
            Self::Wan => 1180,
            Self::Relay => 1100,
        }
    }

    pub fn fec_ratio(self, loss_pct: f64) -> f64 {
        let (min, max) = match self {
            Self::Lan => (0.05, 0.10),
            Self::Wan => (0.12, 0.20),
            Self::Relay => (0.20, 0.25),
        };
        let weight = if loss_pct.is_finite() {
            (loss_pct / (min * 100.0)).clamp(0.0, 1.0)
        } else {
            0.0
        };
        min + (max - min) * weight
    }

    pub const fn video_payload_capacity(self) -> usize {
        self.mtu() - OVERHEAD - VIDEO_HEADER
    }
}

#[derive(Clone, Copy)]
pub enum Role {
    Controller,
    Host,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum ReliableStream {
    Control = 1,
    Bulk = 2,
}

impl ReliableStream {
    fn channel(self) -> UdpChannel {
        match self {
            Self::Control => UdpChannel::ReliableControl,
            Self::Bulk => UdpChannel::ReliableBulk,
        }
    }
}

pub enum Received {
    Realtime(UdpChannel, Vec<u8>),
    Reliable(ReliableStream, Vec<Vec<u8>>),
    Video(VideoFrame),
    Audio(Vec<OpusFrame>),
    Input(Vec<InputEvent>),
    Cursor(CursorPosPacket),
    CursorShape(CursorShape),
    Rfi(RfiRequest),
    Pending,
}

/// Per-peer packet state. Both reliable streams preserve their state across route changes.
pub struct Session {
    id: u32,
    mode: StreamMode,
    route: Route,
    role: Role,
    keys: SessionKeys,
    tx_seq: [u64; 32],
    rx: [ReplayWindow; 32],
    control: ArqStreamEngine,
    bulk: ArqStreamEngine,
    next_heartbeat: Option<Instant>,
    pending_heartbeat: Option<([u8; 16], Instant)>,
    video: Option<VideoState>,
    red: AudioRed,
    cursor: Option<CursorAssembly>,
    last_cursor_position_seq: Option<u64>,
    outgoing: VecDeque<PacedPacket>,
    arq_fragments: [HashMap<u64, ArqFragments>; 2],
    metrics: Measurements,
    peer_loss: Option<f64>,
    peer_loss_at: Option<Instant>,
    last_rx_at: Instant,
}

impl Session {
    pub fn new(
        id: [u8; 16],
        mode: StreamMode,
        route: Route,
        role: Role,
        keys: SessionKeys,
    ) -> Self {
        let ceiling = route.mtu() - OVERHEAD - ARQ_HEADER_LEN;
        let mut bulk = ArqStreamEngine::with_class(ReliableStream::Bulk as u8, ArqClass::Bulk)
            .with_chunk_payload(ceiling);
        // Preserve v5's existing bulk window and per-poll byte quota. Only its
        // retransmission policy should change, not high-RTT file throughput.
        bulk.set_max_window(64);
        Self {
            id: u32::from_le_bytes(id[..4].try_into().expect("session ID prefix")),
            mode,
            route,
            role,
            keys,
            tx_seq: [0; 32],
            rx: std::array::from_fn(|_| ReplayWindow::new()),
            control: ArqStreamEngine::with_class(ReliableStream::Control as u8, ArqClass::Interactive)
                .with_chunk_payload(ceiling),
            bulk,
            next_heartbeat: None,
            pending_heartbeat: None,
            video: (mode == StreamMode::Stream).then(VideoState::default),
            red: AudioRed::default(),
            cursor: None,
            last_cursor_position_seq: None,
            outgoing: VecDeque::new(),
            arq_fragments: std::array::from_fn(|_| HashMap::new()),
            metrics: Measurements::new(Instant::now()),
            peer_loss: None,
            peer_loss_at: None,
            last_rx_at: Instant::now(),
        }
    }

    pub fn last_rx_at(&self) -> Instant {
        self.last_rx_at
    }

    pub fn route(&self) -> Route {
        self.route
    }

    pub fn set_route(&mut self, route: Route) {
        self.set_route_at(route, Instant::now());
    }

    pub fn set_route_at(&mut self, route: Route, now: Instant) {
        if self.route != route {
            self.path_changed_at(route, now);
        }
    }

    /// An authenticated handover can change the path even within one route class.
    /// Keep stream state, media metadata and cumulative repair counters.
    pub fn path_changed_at(&mut self, route: Route, now: Instant) {
        self.pending_heartbeat = None;
        self.next_heartbeat = None;
        let ceiling = route.mtu() - OVERHEAD - ARQ_HEADER_LEN;
        for stream in [&mut self.control, &mut self.bulk] {
            stream.set_chunk_payload(ceiling);
            stream.reset_path_timing();
        }
        self.outgoing.retain(|packet| packet.bytes.len() <= route.mtu());
        self.peer_loss = None;
        self.peer_loss_at = None;
        self.metrics.start = now;
        self.metrics.frames = 0;
        self.metrics.wire_bytes = 0;
        self.metrics.rtt = None;
        self.metrics.jitter_ms = None;
        self.metrics.loss = None;
        self.metrics.missing_shards = 0;
        self.metrics.total_shards = 0;
        if let Some(video) = &mut self.video {
            // A frame straddling two paths can still be recovered, but its
            // missing shards cannot be attributed to the new path.
            for frame in &mut video.pending {
                frame.crossed_paths = true;
            }
        }
        self.route = route;
    }

    pub(crate) fn heartbeat_deadline(&self) -> Instant {
        self.next_heartbeat.unwrap_or_else(Instant::now)
    }

    /// Call from the transport timer on both peers, including in headless sessions.
    pub fn poll_heartbeat(&mut self, now: Instant) -> Result<Option<Vec<u8>>> {
        if self.next_heartbeat.is_some_and(|deadline| now < deadline) {
            return Ok(None);
        }
        let challenge = random_bytes();
        let datagram = self.send_realtime(UdpChannel::UdpPing, &challenge)?;
        self.pending_heartbeat = Some((challenge, now));
        self.next_heartbeat = Some(now + HEARTBEAT_INTERVAL);
        Ok(Some(datagram))
    }

    /// Echo only the authenticated payload returned by `receive` for a ping.
    pub fn reply_heartbeat(&mut self, challenge: &[u8]) -> Result<Vec<u8>> {
        ensure!(challenge.len() == 16, "invalid v5 heartbeat");
        self.send_realtime(UdpChannel::UdpPong, challenge)
    }

    /// Consumes the matching authenticated pong and returns one RTT sample.
    pub fn heartbeat_rtt(&mut self, response: &[u8], received_at: Instant) -> Option<Duration> {
        let (challenge, sent_at) = self.pending_heartbeat?;
        if response != challenge {
            return None;
        }
        let rtt = received_at.checked_duration_since(sent_at)?;
        self.pending_heartbeat = None;
        self.record_rtt(rtt);
        Some(rtt)
    }

    pub fn send_realtime(&mut self, channel: UdpChannel, payload: &[u8]) -> Result<Vec<u8>> {
        ensure!(
            !matches!(
                channel,
                UdpChannel::ReliableControl | UdpChannel::ReliableBulk
            ),
            "use the reliable stream"
        );
        self.seal(channel, payload)
    }

    fn validate_channel(&self, channel: UdpChannel) -> Result<()> {
        ensure!(
            channel != UdpChannel::HandshakePlain,
            "handshake channel unavailable"
        );
        if self.mode == StreamMode::Headless {
            ensure!(
                !matches!(
                    channel,
                    UdpChannel::Video | UdpChannel::NackBitmap | UdpChannel::KeyframeReq
                ),
                "video disabled in headless mode"
            );
        }
        Ok(())
    }

    fn seal(&mut self, channel: UdpChannel, payload: &[u8]) -> Result<Vec<u8>> {
        self.validate_channel(channel)?;
        ensure!(
            payload.len() <= self.route.mtu() - OVERHEAD,
            "v5 route MTU exceeded"
        );
        let seq = &mut self.tx_seq[channel as usize];
        *seq = seq
            .checked_add(1)
            .ok_or_else(|| anyhow::anyhow!("v5 nonce exhausted"))?;
        let (cipher, direction) = match self.role {
            Role::Controller => (&self.keys.c2s, DIRECTION_C2S),
            Role::Host => (&self.keys.s2c, DIRECTION_S2C),
        };
        seal_udp_packet(cipher, direction, self.id, channel, *seq, payload)
    }

    fn stream(&mut self, stream: ReliableStream) -> &mut ArqStreamEngine {
        match stream {
            ReliableStream::Control => &mut self.control,
            ReliableStream::Bulk => &mut self.bulk,
        }
    }

    pub fn queue_reliable(&mut self, stream: ReliableStream, payload: &[u8]) {
        self.stream(stream).queue_message(payload);
    }

    /// Allow one more bulk message while at most one window is waiting to be sent.
    pub fn can_accept_bulk(&self) -> bool {
        self.bulk.pending_count() <= self.bulk.max_window
    }

    /// One final best-effort burst. SessionClose can reach the host even if
    /// earlier reliable control segments are missing. Do not drain bulk data.
    pub fn disconnect_packets(&mut self) -> Vec<Vec<u8>> {
        let mut packets = Vec::new();
        if let Ok(close) = self.send_realtime(UdpChannel::SessionClose, b"controller_disconnect") {
            packets.push(close);
        }
        self.queue_reliable(ReliableStream::Control, br#"{"type":"disconnect"}"#);
        if let Ok(control) = self.poll_reliable_bytes(
            ReliableStream::Control,
            Instant::now(),
            usize::MAX,
            MAX_BURST_BYTES,
        ) {
            packets.extend(control);
        }
        packets
    }

    pub fn poll_reliable(
        &mut self,
        stream: ReliableStream,
        now: Instant,
        new_packets: usize,
    ) -> Result<Vec<Vec<u8>>> {
        self.poll_reliable_bytes(stream, now, new_packets, usize::MAX)
    }

    pub fn receive(&mut self, datagram: &[u8]) -> Result<Received> {
        self.receive_at(datagram, Instant::now())
    }

    pub fn receive_at(&mut self, datagram: &[u8], now: Instant) -> Result<Received> {
        ensure!(datagram.len() <= self.route.mtu(), "v5 route MTU exceeded");
        let (cipher, direction) = match self.role {
            Role::Controller => (&self.keys.s2c, DIRECTION_S2C),
            Role::Host => (&self.keys.c2s, DIRECTION_C2S),
        };
        let (header, payload) = open_udp_packet(cipher, direction, datagram)?;
        ensure!(header.session_id == self.id, "wrong v5 session");
        self.validate_channel(header.channel)?;
        ensure!(
            self.rx[header.channel as usize].check_and_accept(header.seq),
            "replayed v5 datagram"
        );
        let received = self.decode_payload(header.channel, header.seq, payload, now)?;
        self.metrics.wire_bytes += datagram.len() as u64;
        // An entire update can vanish without leaving an incomplete frame.
        // Arm one refresh only when authenticated traffic actually resumes.
        if let Some(video) = &mut self.video {
            if header.channel == UdpChannel::SessionClose || matches!(received, Received::Video(_)) {
                video.resume_due = None;
            } else if matches!(self.role, Role::Controller)
                && video.last_good.is_some()
                && now.saturating_duration_since(self.last_rx_at) >= LINK_SILENCE
            {
                video.resume_due = Some(now + RESUME_GRACE);
            }
        }
        self.last_rx_at = now;
        Ok(received)
    }

    fn decode_payload(
        &mut self,
        channel: UdpChannel,
        seq: u64,
        payload: Vec<u8>,
        now: Instant,
    ) -> Result<Received> {
        if !matches!(
            channel,
            UdpChannel::ReliableControl | UdpChannel::ReliableBulk
        ) {
            return self.receive_media(channel, seq, payload, now);
        }
        let decoded;
        let body = if payload.first() == Some(&0) {
            let Some(reassembled) = self.accept_arq_fragment(channel, &payload)? else {
                return Ok(Received::Pending);
            };
            decoded = reassembled;
            decoded.as_slice()
        } else {
            payload.as_slice()
        };
        let packet = ArqPacket::decode(body)?;
        let stream = match packet.stream_id {
            1 => ReliableStream::Control,
            2 => ReliableStream::Bulk,
            _ => anyhow::bail!("invalid v5 reliable stream"),
        };
        ensure!(
            channel == stream.channel(),
            "reliable channel/stream mismatch"
        );
        Ok(Received::Reliable(
            stream,
            self.stream(stream).on_receive_at(packet, now),
        ))
    }
}

const VIDEO_TAG: &[u8; 2] = b"V5";
const VIDEO_HEADER: usize = 36;
const BLOCK_DATA: usize = 64;
const MAX_FRAME_BYTES: usize = 8 * 1024 * 1024;
const VIDEO_WINDOW: usize = 3;
const MAX_VIDEO_WINDOW: usize = 8;
const VIDEO_WINDOW_BYTES: usize = VIDEO_WINDOW * MAX_FRAME_BYTES;

// Keep the first retransmission reachable at 60 fps on a longer path.
// A short or unmeasured path keeps three slots. Neither side may retain
// more payload than the original three maximum-size pictures.
fn video_window(rtt: Option<Duration>) -> usize {
    let horizon = rtt.unwrap_or_default().saturating_add(NACK_DELAY);
    (horizon.as_millis().div_ceil(16) + 1)
        .clamp(VIDEO_WINDOW as u128, MAX_VIDEO_WINDOW as u128) as usize
}
const MAX_NACKS: u8 = 2;
const MAX_TIMED_IDR_REQUESTS: u8 = 3;
const NACK_TAG: &[u8; 2] = b"N5";
const RFI_TAG: &[u8; 2] = b"R5";
const LOSS_TAG: &[u8; 2] = b"L5";
const RED_TAG: &[u8; 2] = b"A5";
const INPUT_TAG: &[u8; 2] = b"I5";
const CURSOR_TAG: &[u8; 2] = b"C5";
const SHAPE_TAG: &[u8; 2] = b"S5";
const SHAPE_HEADER: usize = 22;
const OPUS_PT: u8 = 111;

pub const KEYFRAME: u8 = 1 << 0;
pub const FULL_RANGE: u8 = 1 << 1;
pub const HDR10: u8 = 1 << 2;
pub const YUV444: u8 = 1 << 3;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct VideoMetadata {
    pub frame_id: u32,
    pub pts_us: u64,
    pub width: u16,
    pub height: u16,
    pub codec: VideoCodecId,
    pub flags: u8,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct VideoFrame {
    pub metadata: VideoMetadata,
    pub bytes: Vec<u8>,
}

/// Copy the plan to the encoder thread to compute RS parity without a session lock.
#[derive(Clone, Copy)]
pub struct VideoPreparation {
    route: Route,
    ratio: f64,
}

pub struct PreparedVideo {
    route: Route,
    payload_len: usize,
    frame_id: u32,
    pub is_keyframe: bool,
    data: Vec<Vec<u8>>,
    parity: Vec<Vec<u8>>,
}

#[derive(Default)]
pub struct LatestPreparedVideo {
    pending: std::sync::Mutex<Option<PreparedVideo>>,
    ready: tokio::sync::Notify,
}

impl LatestPreparedVideo {
    pub fn replace(&self, frame: PreparedVideo) {
        let dropped = {
            let mut slot = self.pending.lock().expect("prepared video slot poisoned");
            if let Some(existing) = slot.as_ref() {
                if existing.is_keyframe && !frame.is_keyframe {
                    Some(frame)
                } else {
                    slot.replace(frame)
                }
            } else {
                *slot = Some(frame);
                None
            }
        };
        self.ready.notify_one();
        drop(dropped);
    }

    async fn next(&self) -> PreparedVideo {
        loop {
            if let Some(frame) = self
                .pending
                .lock()
                .expect("prepared video slot poisoned")
                .take()
            {
                return frame;
            }
            self.ready.notified().await;
        }
    }
}

struct VideoSealing {
    frame: PreparedVideo,
    sealed: Vec<Vec<u8>>,
}

impl VideoSealing {
    fn new(frame: PreparedVideo) -> Self {
        Self {
            sealed: Vec::with_capacity(frame.data.len() + frame.parity.len()),
            frame,
        }
    }

    fn step(&mut self, session: &mut Session) -> Result<bool> {
        let count = self.frame.data.len() + self.frame.parity.len();
        let mut bytes = 0;
        while self.sealed.len() < count {
            let index = self.sealed.len();
            let shard = if index < self.frame.data.len() {
                &self.frame.data[index]
            } else {
                &self.frame.parity[index - self.frame.data.len()]
            };
            let cost = shard.len() + OVERHEAD;
            if bytes + cost > MAX_BURST_BYTES {
                return Ok(false);
            }
            self.sealed.push(session.seal(UdpChannel::Video, shard)?);
            bytes += cost;
        }
        Ok(true)
    }

    fn finish(self, session: &mut Session) -> Vec<Vec<u8>> {
        let limit = video_window(session.metrics.rtt);
        let history = &mut session.video.as_mut().expect("stream mode").tx_history;
        let bytes = self.frame.payload_len;
        let mut buffered = history.iter().map(|f| f.bytes).sum::<usize>();
        while history.len() >= limit || buffered + bytes > VIDEO_WINDOW_BYTES {
            buffered -= history.pop_front().expect("non-empty video history").bytes;
        }
        history.push_back(EncodedVideo {
            frame_id: self.frame.frame_id,
            bytes,
            data: self.frame.data,
        });
        self.sealed
    }
}

impl VideoPreparation {
    pub fn prepare(
        self,
        frame: &VideoFrame,
        recovery: Option<RfiRequest>,
    ) -> Result<PreparedVideo> {
        if let Some(request) = recovery {
            ensure!(
                request.last_good_frame_id.is_some() || frame.metadata.flags & KEYFRAME != 0,
                "decoder without a reference requires IDR"
            );
        }
        self.prepare_inner(
            frame,
            recovery.and_then(|request| request.last_good_frame_id),
        )
    }

    fn prepare_inner(
        self,
        frame: &VideoFrame,
        recovery_base: Option<u32>,
    ) -> Result<PreparedVideo> {
        ensure!(
            (1..=MAX_FRAME_BYTES).contains(&frame.bytes.len())
                && frame.metadata.width > 0
                && frame.metadata.height > 0
                && frame.metadata.flags & !0x0f == 0,
            "invalid v5 video frame"
        );
        let header = VideoHeader {
            meta: frame.metadata,
            len: frame.bytes.len(),
            capacity: self.route.video_payload_capacity(),
            recovery_base,
        };
        let ratio = self.ratio;
        let mut data = Vec::new();
        let mut parity = Vec::new();
        for (block, content) in frame.bytes.chunks(header.capacity * BLOCK_DATA).enumerate() {
            let k = content.len().div_ceil(header.capacity);
            let m = ((ratio * k as f64).ceil() as usize).min(k.div_ceil(4));
            let shard_len = content.len().div_ceil(k);
            // Equal-sized shards, including a padded last shard.
            let mut padded = content.to_vec();
            padded.resize(shard_len * k, 0);
            let shards: Vec<_> = padded.chunks_exact(shard_len).collect();
            for (index, shard) in shards.iter().enumerate() {
                data.push(header.encode(block, k, m, index, shard));
            }
            for (index, shard) in encode_parity(&shards, m)?.iter().enumerate() {
                parity.push(header.encode(block, k, m, k + index, shard));
            }
        }
        Ok(PreparedVideo {
            route: self.route,
            payload_len: header.len,
            frame_id: header.meta.frame_id,
            is_keyframe: frame.metadata.flags & KEYFRAME != 0,
            data,
            parity,
        })
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RfiRequest {
    /// None tells the encoder to request an IDR.
    pub last_good_frame_id: Option<u32>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct OpusFrame {
    pub sequence: u64,
    pub timestamp_48khz: u32,
    pub opus: Vec<u8>,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct CursorShape {
    pub id: u32,
    pub width: u16,
    pub height: u16,
    pub hotspot_x: i16,
    pub hotspot_y: i16,
    pub rgba_deflate: Vec<u8>,
}

struct CursorAssembly {
    first_seq: u64,
    shape: CursorShape,
    extent: usize,
    fragments: Vec<Option<Vec<u8>>>,
    remaining: usize,
}

#[derive(Default)]
struct AudioRed {
    tx_sequence: u64,
    tx_previous: Option<OpusFrame>,
    delivered: ReplayWindow,
}

#[derive(Clone, Debug)]
pub struct V5Telemetry {
    pub route: Route,
    pub rtt_ms: Option<f64>,
    pub jitter_ms: Option<f64>,
    pub fps: f64,
    pub bitrate_kbps: f64,
    pub loss_pct: Option<f64>,
    pub fec_recovered: u64,
    pub nack_sent: u64,
    pub rfi_sent: u64,
    /// Complete pictures withheld because their reference was not confirmed.
    pub reference_drops: u64,
    pub codec: Option<VideoCodecId>,
    pub width: Option<u16>,
    pub height: Option<u16>,
}

struct Measurements {
    start: Instant,
    frames: u64,
    wire_bytes: u64,
    last_video: Option<VideoMetadata>,
    rtt: Option<Duration>,
    jitter_ms: Option<f64>,
    loss: Option<f64>,
    missing_shards: usize,
    total_shards: usize,
    fec_recovered: u64,
    nack_sent: u64,
    rfi_sent: u64,
    reference_drops: u64,
}

impl Measurements {
    fn new(start: Instant) -> Self {
        Self {
            start,
            frames: 0,
            wire_bytes: 0,
            last_video: None,
            rtt: None,
            jitter_ms: None,
            loss: None,
            missing_shards: 0,
            total_shards: 0,
            fec_recovered: 0,
            nack_sent: 0,
            rfi_sent: 0,
            reference_drops: 0,
        }
    }

    fn observe_loss(&mut self, missing: usize, total: usize) {
        self.missing_shards += missing;
        self.total_shards += total;
    }

    fn snapshot(&mut self, route: Route, now: Instant) -> Option<V5Telemetry> {
        let elapsed = now.saturating_duration_since(self.start);
        if elapsed < TELEMETRY_INTERVAL {
            return None;
        }
        self.start = now;
        let seconds = elapsed.as_secs_f64();
        let missing = std::mem::take(&mut self.missing_shards);
        let total = std::mem::take(&mut self.total_shards);
        if total > 0 {
            self.loss = Some(ewma(self.loss, missing as f64 * 100.0 / total as f64));
        } else {
            self.loss = self.loss.map(|previous| previous * 0.75);
        }
        Some(V5Telemetry {
            route,
            rtt_ms: self.rtt.map(ms),
            jitter_ms: self.jitter_ms,
            fps: std::mem::take(&mut self.frames) as f64 / seconds,
            bitrate_kbps: std::mem::take(&mut self.wire_bytes) as f64 * 0.008 / seconds,
            loss_pct: self.loss,
            fec_recovered: self.fec_recovered,
            nack_sent: self.nack_sent,
            rfi_sent: self.rfi_sent,
            reference_drops: self.reference_drops,
            codec: self.last_video.map(|meta| meta.codec),
            width: self.last_video.map(|meta| meta.width),
            height: self.last_video.map(|meta| meta.height),
        })
    }
}

fn ms(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1_000.0
}
fn ewma(prior: Option<f64>, current: f64) -> f64 {
    prior.map_or(current, |prior| prior * 0.75 + current * 0.25)
}

#[derive(Clone, Copy, Eq, PartialEq)]
struct VideoHeader {
    meta: VideoMetadata,
    len: usize,
    capacity: usize,
    recovery_base: Option<u32>,
}

impl VideoHeader {
    fn blocks(self) -> usize {
        self.len.div_ceil(self.capacity * BLOCK_DATA)
    }

    fn block_bytes(self, block: usize) -> usize {
        (self.len - block * self.capacity * BLOCK_DATA).min(self.capacity * BLOCK_DATA)
    }

    fn encode(self, block: usize, k: usize, m: usize, index: usize, data: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(VIDEO_HEADER + data.len());
        out.extend(VIDEO_TAG);
        out.extend(self.meta.frame_id.to_le_bytes());
        out.extend(self.meta.pts_us.to_le_bytes());
        out.extend(self.meta.width.to_le_bytes());
        out.extend(self.meta.height.to_le_bytes());
        out.extend([self.meta.codec as u8, self.meta.flags]);
        out.extend((self.len as u32).to_le_bytes());
        out.extend((self.capacity as u16).to_le_bytes());
        out.extend((block as u16).to_le_bytes());
        out.extend([k as u8, m as u8, index as u8]);
        out.push(u8::from(self.recovery_base.is_some()));
        out.extend(self.recovery_base.unwrap_or_default().to_le_bytes());
        out.extend(data);
        out
    }

    fn decode(bytes: &[u8]) -> Result<(Self, usize, usize, usize, usize)> {
        ensure!(bytes.len() >= VIDEO_HEADER, "short v5 video header");
        let meta = VideoMetadata {
            frame_id: read_u32(bytes, 2),
            pts_us: read_u64(bytes, 6),
            width: read_u16(bytes, 14),
            height: read_u16(bytes, 16),
            codec: match bytes[18] {
                1 => VideoCodecId::H264,
                2 => VideoCodecId::Hevc,
                _ => anyhow::bail!("unknown video codec"),
            },
            flags: bytes[19],
        };
        let header = Self {
            meta,
            len: read_u32(bytes, 20) as usize,
            capacity: read_u16(bytes, 24) as usize,
            recovery_base: match bytes[31] {
                0 => None,
                1 => Some(read_u32(bytes, 32)),
                _ => anyhow::bail!("invalid video recovery marker"),
            },
        };
        let block = read_u16(bytes, 26) as usize;
        let [k, m, index] = [bytes[28] as usize, bytes[29] as usize, bytes[30] as usize];
        ensure!(
            (1..=MAX_FRAME_BYTES).contains(&header.len)
                && ((Route::Relay.mtu() - OVERHEAD - VIDEO_HEADER)
                    ..=(Route::Lan.mtu() - OVERHEAD - VIDEO_HEADER))
                    .contains(&header.capacity)
                && meta.width > 0
                && meta.height > 0
                && meta.flags & !0x0f == 0,
            "invalid video metadata"
        );
        ensure!(block < header.blocks(), "invalid video block");
        let block_bytes = header.block_bytes(block);
        ensure!(
            k == block_bytes.div_ceil(header.capacity)
                && m <= k.div_ceil(4)
                && index < k + m
                && bytes.len() - VIDEO_HEADER == block_bytes.div_ceil(k),
            "invalid video shard geometry"
        );
        Ok((header, block, k, m, index))
    }
}

fn read_u16(bytes: &[u8], at: usize) -> u16 {
    u16::from_le_bytes(bytes[at..at + 2].try_into().expect("validated header"))
}
fn read_u32(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(bytes[at..at + 4].try_into().expect("validated header"))
}
fn read_u64(bytes: &[u8], at: usize) -> u64 {
    u64::from_le_bytes(bytes[at..at + 8].try_into().expect("validated header"))
}

struct EncodedVideo {
    frame_id: u32,
    bytes: usize,
    // Indexed by block * BLOCK_DATA + data shard.
    data: Vec<Vec<u8>>,
}

struct VideoBlock {
    k: usize,
    m: usize,
    shards: Vec<Option<Vec<u8>>>,
    count: usize,
    missing: Option<usize>,
}

impl VideoBlock {
    fn new(k: usize, m: usize) -> Self {
        Self {
            k,
            m,
            shards: vec![None; k + m],
            count: 0,
            missing: None,
        }
    }

    fn has_hole(&self) -> bool {
        self.missing.is_none()
            && self
                .shards
                .iter()
                .rposition(Option::is_some)
                .is_some_and(|last| {
                    self.shards[..(last + 1).min(self.k)]
                        .iter()
                        .any(Option::is_none)
                })
    }

    fn push(&mut self, index: usize, bytes: &[u8]) -> Result<usize> {
        if self.missing.is_some() || self.shards[index].is_some() {
            return Ok(0);
        }
        self.shards[index] = Some(bytes.to_vec());
        self.count += 1;
        if self.count < self.k {
            return Ok(0);
        }
        let missing = self.shards[..self.k].iter().filter(|v| v.is_none()).count();
        if missing > 0 {
            decode_missing_data(&mut self.shards, self.k, self.m)?;
        }
        self.missing = Some(missing);
        Ok(missing)
    }
}

struct PartialVideo {
    header: VideoHeader,
    blocks: Vec<Option<VideoBlock>>,
    crossed_paths: bool,
    progress: Instant,
    detected: Option<Instant>,
    last_nack: Option<Instant>,
    nacks: u8,
}

impl PartialVideo {
    fn new(header: VideoHeader, now: Instant) -> Self {
        Self {
            header,
            blocks: (0..header.blocks()).map(|_| None).collect(),
            crossed_paths: false,
            progress: now,
            detected: None,
            last_nack: None,
            nacks: 0,
        }
    }

    fn complete(&self) -> bool {
        self.blocks.iter().all(|block| {
            block.as_ref().is_some_and(|block| block.missing.is_some())
        })
    }

    // Assemble only after the reference chain is accepted. A quarantined
    // delta occupies its existing window slot, never a second frame buffer.
    fn into_frame(self) -> VideoFrame {
        let mut bytes = Vec::with_capacity(self.header.len);
        for (index, block) in self.blocks.into_iter().enumerate() {
            let mut remaining = self.header.block_bytes(index);
            let block = block.expect("completed block");
            for shard in block.shards.into_iter().take(block.k) {
                let shard = shard.expect("recovered data shard");
                let take = shard.len().min(remaining);
                bytes.extend_from_slice(&shard[..take]);
                remaining -= take;
            }
        }
        VideoFrame { metadata: self.header.meta, bytes }
    }

    fn loss(&self) -> (usize, usize) {
        if self.crossed_paths {
            return (0, 0);
        }
        let mut missing = 0;
        let mut total = 0;
        for (index, block) in self.blocks.iter().enumerate() {
            let k = self
                .header
                .block_bytes(index)
                .div_ceil(self.header.capacity);
            total += k;
            missing += block.as_ref().map_or(k, |block| {
                block.missing.unwrap_or_else(|| {
                    block.shards[..k]
                        .iter()
                        .filter(|shard| shard.is_none())
                        .count()
                })
            });
        }
        (missing, total)
    }

    fn missing_masks(&self, include_tail: bool) -> Vec<NackBitmapPacket> {
        let mut masks = Vec::new();
        let last_seen = self.blocks.iter().rposition(Option::is_some).unwrap_or(0);
        for (index, block) in self.blocks.iter().enumerate() {
            if !include_tail && index > last_seen {
                break;
            }
            let k = self
                .header
                .block_bytes(index)
                .div_ceil(self.header.capacity);
            let stop = if !include_tail && index == last_seen {
                block
                    .as_ref()
                    .and_then(|block| block.shards.iter().rposition(Option::is_some))
                    .map_or(0, |last| (last + 1).min(k))
            } else {
                k
            };
            let mut mask = 0u64;
            for shard in 0..stop {
                if block
                    .as_ref()
                    .is_none_or(|block| block.shards[shard].is_none())
                {
                    mask |= 1 << shard;
                }
            }
            if mask != 0 {
                masks.push(NackBitmapPacket {
                    frame_id: self.header.meta.frame_id,
                    base_shard: (index * BLOCK_DATA) as u16,
                    missing_mask: mask,
                });
            }
        }
        masks
    }
}

#[derive(Default)]
struct VideoState {
    pending: VecDeque<PartialVideo>,
    tx_history: VecDeque<EncodedVideo>,
    last_good: Option<u32>,
    retired: Option<u32>,
    rejected_delta: Option<u32>,
    resume_due: Option<Instant>,
    rfi_at: Option<Instant>,
    rfi_started_at: Option<Instant>,
    rfi_last_good_attempts: u8,
    rfi_idr_attempts: u8,
}

impl VideoState {
    fn compatible(previous: VideoMetadata, next: VideoMetadata) -> bool {
        previous.codec == next.codec && previous.width == next.width
            && previous.height == next.height
            && (previous.flags ^ next.flags) & (FULL_RANGE | HDR10 | YUV444) == 0
    }

    fn references(&self, header: VideoHeader, previous: Option<VideoMetadata>) -> bool {
        previous.is_some_and(|meta| {
            self.last_good == Some(meta.frame_id)
                && Self::compatible(meta, header.meta)
                && (header.recovery_base == self.last_good
                    || (header.recovery_base.is_none() && self.rfi_at.is_none()
                        && header.meta.frame_id == meta.frame_id.wrapping_add(1)))
        })
    }

    // A burst of deltas must not push the only in-flight IDR or explicit
    // repair out of the window. Already admitted packets can still finish.
    fn protected_anchor(&self, previous: Option<VideoMetadata>) -> bool {
        self.pending.front().is_some_and(|first| {
            first.header.meta.flags & KEYFRAME != 0
                || (first.header.recovery_base.is_some() && self.references(first.header, previous))
        })
    }

    // A small P picture can finish ahead of a much larger IDR. Retain it
    // only if every predecessor back to a known anchor is already in flight.
    fn waiting_for_predecessor(&self, at: usize, previous: Option<VideoMetadata>) -> bool {
        let mut next = self.pending[at].header;
        for prior in self.pending.iter().take(at).rev() {
            let header = prior.header;
            if next.recovery_base.is_some()
                || next.meta.frame_id != header.meta.frame_id.wrapping_add(1)
                || !Self::compatible(header.meta, next.meta)
            {
                return false;
            }
            if header.meta.flags & KEYFRAME != 0 || self.references(header, previous) {
                return true;
            }
            next = header;
        }
        false
    }

    fn confirm(&mut self, frame: PartialVideo, metrics: &mut Measurements) -> VideoFrame {
        let id = frame.header.meta.frame_id;
        self.retired = Some(id);
        if self.rejected_delta.is_some_and(|old| !later(old, id)) {
            self.rejected_delta = None;
        }
        self.last_good = Some(id);
        self.rfi_at = None;
        self.rfi_started_at = None;
        self.rfi_last_good_attempts = 0;
        self.rfi_idr_attempts = 0;
        self.resume_due = None;
        metrics.frames += 1;
        metrics.last_video = Some(frame.header.meta);
        frame.into_frame()
    }

    // An IDR can be much larger than a predictive frame. Give the encoder
    // and pacer time to deliver it before requesting another full refresh.
    fn rfi_interval(&self, rtt: Duration) -> Duration {
        let floor_ms = match self.rfi_idr_attempts {
            0 => 0,
            1 => 250,
            2 => 500,
            _ => 1000,
        };
        rtt.max(Duration::from_millis(floor_ms))
    }

    // A lost repair request may be the last datagram on a static desktop.
    // Stop autonomous retries after the bounded burst. Further evidence of
    // loss can still trigger a rate-limited request in receive_video.
    fn rfi_deadline(&self, rtt: Duration) -> Option<Instant> {
        let sent = self.rfi_at?;
        (self.rfi_idr_attempts < MAX_TIMED_IDR_REQUESTS)
            .then(|| sent + self.rfi_interval(rtt).max(Duration::from_millis(80)))
    }
}

fn later(frame: u32, earlier: u32) -> bool {
    let distance = frame.wrapping_sub(earlier);
    distance > 0 && distance < (1u32 << 31)
}

struct ArqFragments {
    length: usize,
    pieces: [Option<Vec<u8>>; 2],
}

fn arq_wire_size(payload: usize, mtu: usize) -> usize {
    if payload <= mtu - OVERHEAD {
        payload + OVERHEAD
    } else {
        payload + 2 * (OVERHEAD + ARQ_FRAGMENT_HEADER)
    }
}

pub struct RuntimeOutput {
    pub route: Route,
    pub datagrams: Vec<PacedPacket>,
    pub telemetry: Option<V5Telemetry>,
}

impl RuntimeOutput {
    /// Unsent packets remain available to retry before a subsequent poll.
    pub fn dispatch(&mut self, pacer: &PacerTx) {
        pacer.set_mtu(self.route.mtu());
        self.datagrams = self
            .datagrams
            .drain(..)
            .filter_map(|packet| match pacer.try_send(packet) {
                Ok(()) => None,
                Err(
                    std::sync::mpsc::TrySendError::Full(packet)
                    | std::sync::mpsc::TrySendError::Disconnected(packet),
                ) => Some(packet),
            })
            .collect();
    }
}

impl Session {
    /// Receives wire traffic and queues authenticated heartbeat replies in Stream 0.
    pub fn ingest(&mut self, bytes: &[u8], now: Instant) -> Result<Received> {
        match self.receive_at(bytes, now)? {
            Received::Realtime(UdpChannel::UdpPing, payload) => {
                let bytes = self.reply_heartbeat(&payload)?;
                self.outgoing.push_front(PacedPacket {
                    class: PacketClass::Realtime,
                    bytes,
                });
                Ok(Received::Pending)
            }
            Received::Realtime(UdpChannel::UdpPong, payload) => {
                self.heartbeat_rtt(&payload, now);
                Ok(Received::Pending)
            }
            received => Ok(received),
        }
    }

    pub fn record_rtt(&mut self, rtt: Duration) {
        if let Some(previous) = self.metrics.rtt {
            let variance = (ms(previous) - ms(rtt)).abs();
            self.metrics.jitter_ms = Some(ewma(self.metrics.jitter_ms, variance));
        }
        self.metrics.rtt = Some(rtt);
        self.control.update_rtt_sample(rtt);
        self.bulk.update_rtt_sample(rtt);
    }

    /// Receiver feedback for the *outgoing* video. Never reflect this value
    /// in our inbound loss report, or treat a missing report as zero loss.
    pub fn peer_video_loss(&self, now: Instant) -> Option<f64> {
        let at = self.peer_loss_at?;
        if now.saturating_duration_since(at) > TELEMETRY_INTERVAL * 3 {
            return None;
        }
        self.peer_loss
    }

    pub fn fec_ratio(&self) -> f64 {
        self.route.fec_ratio(self.peer_loss.unwrap_or_default())
    }

    fn poll_reliable_bytes(
        &mut self,
        stream: ReliableStream,
        now: Instant,
        max_new: usize,
        budget: usize,
    ) -> Result<Vec<Vec<u8>>> {
        let mtu = self.route.mtu();
        let channel = stream.channel();
        let packets = self
            .stream(stream)
            .poll_transmit_limits(now, max_new, budget, |size| arq_wire_size(size, mtu));
        let mut out = Vec::new();
        for packet in packets {
            let encoded = packet.encode();
            if encoded.len() <= mtu - OVERHEAD {
                out.push(self.seal(channel, &encoded)?);
            } else {
                // The route shrank after this ARQ message had already obtained sequence numbers.
                // Rewrap the same logical chunk so ACK and retransmit bookkeeping stay intact.
                let attempt = self.tx_seq[channel as usize]
                    .checked_add(1)
                    .ok_or_else(|| anyhow::anyhow!("v5 nonce exhausted"))?;
                let ceiling = mtu - OVERHEAD - ARQ_FRAGMENT_HEADER;
                for (index, bytes) in encoded.chunks(ceiling).enumerate() {
                    let mut fragment = vec![0, stream as u8, index as u8, 2];
                    fragment.extend(attempt.to_le_bytes());
                    fragment.extend((encoded.len() as u16).to_le_bytes());
                    fragment.extend(bytes);
                    out.push(self.seal(channel, &fragment)?);
                }
            }
        }
        Ok(out)
    }

    fn accept_arq_fragment(
        &mut self,
        channel: UdpChannel,
        bytes: &[u8],
    ) -> Result<Option<Vec<u8>>> {
        ensure!(bytes.len() > ARQ_FRAGMENT_HEADER, "truncated ARQ fragment");
        let (stream, index) = (bytes[1] as usize, bytes[2] as usize);
        let length = read_u16(bytes, 12) as usize;
        ensure!(
            ((channel == UdpChannel::ReliableControl && stream == 1)
                || (channel == UdpChannel::ReliableBulk && stream == 2))
                && index < 2
                && bytes[3] == 2
                && length <= Route::Lan.mtu() - OVERHEAD,
            "invalid ARQ fragment"
        );
        let attempt = read_u64(bytes, 4);
        let state = &mut self.arq_fragments[stream - 1];
        if state.len() >= 64 && !state.contains_key(&attempt) {
            if let Some(oldest) = state.keys().min().copied() {
                state.remove(&oldest);
            }
        }
        let group = state.entry(attempt).or_insert_with(|| ArqFragments {
            length,
            pieces: [None, None],
        });
        ensure!(group.length == length, "inconsistent ARQ fragment length");
        group.pieces[index] = Some(bytes[ARQ_FRAGMENT_HEADER..].to_vec());
        if group.pieces.iter().any(Option::is_none) {
            return Ok(None);
        }
        let group = state.remove(&attempt).expect("complete ARQ group");
        let [Some(mut first), Some(second)] = group.pieces else {
            unreachable!()
        };
        first.extend(second);
        ensure!(
            first.len() == length && first.first() == Some(&(stream as u8)),
            "invalid reconstructed ARQ packet"
        );
        Ok(Some(first))
    }

    pub fn send_input(&mut self, events: &[InputEvent]) -> Result<Vec<u8>> {
        let mut bytes = INPUT_TAG.to_vec();
        bytes.extend(encode_input_batch(events));
        self.send_realtime(UdpChannel::Input, &bytes)
    }

    pub fn send_cursor(&mut self, cursor: CursorPosPacket) -> Result<Vec<u8>> {
        let mut bytes = CURSOR_TAG.to_vec();
        bytes.extend(cursor.encode());
        self.send_realtime(UdpChannel::CursorPos, &bytes)
    }

    pub fn send_cursor_shape(&mut self, shape: &CursorShape) -> Result<Vec<Vec<u8>>> {
        ensure!(
            !shape.rgba_deflate.is_empty()
                && shape.rgba_deflate.len() <= MAX_CURSOR_PACKET
                && shape.width > 0
                && shape.height > 0,
            "invalid cursor shape"
        );
        let capacity = Route::Relay.mtu() - OVERHEAD - SHAPE_HEADER;
        shape
            .rgba_deflate
            .chunks(capacity)
            .enumerate()
            .map(|(index, fragment)| {
                let mut bytes = SHAPE_TAG.to_vec();
                bytes.extend(shape.id.to_le_bytes());
                bytes.extend(shape.width.to_le_bytes());
                bytes.extend(shape.height.to_le_bytes());
                bytes.extend(shape.hotspot_x.to_le_bytes());
                bytes.extend(shape.hotspot_y.to_le_bytes());
                bytes.extend((shape.rgba_deflate.len() as u32).to_le_bytes());
                bytes.extend((capacity as u16).to_le_bytes());
                bytes.extend((index as u16).to_le_bytes());
                bytes.extend(fragment);
                self.send_realtime(UdpChannel::CursorPos, &bytes)
            })
            .collect()
    }

    fn receive_shape(&mut self, bytes: &[u8], seq: u64) -> Result<Received> {
        ensure!(bytes.len() > SHAPE_HEADER, "truncated cursor shape");
        let id = read_u32(bytes, 2);
        let len = read_u32(bytes, 14) as usize;
        let capacity = read_u16(bytes, 18) as usize;
        let index = read_u16(bytes, 20) as usize;
        let part = &bytes[SHAPE_HEADER..];
        ensure!(
            (1..=MAX_CURSOR_PACKET).contains(&len)
                && capacity == Route::Relay.mtu() - OVERHEAD - SHAPE_HEADER
                && index < len.div_ceil(capacity)
                && part.len() == (len - index * capacity).min(capacity),
            "invalid cursor fragment"
        );
        // IDs are content hashes. send_cursor_shape emits consecutive packets
        // on this channel, so every fragment identifies the same transmission
        // even when it arrives out of order or a cached ID is sent again.
        let first_seq = seq
            .checked_sub(index as u64)
            .ok_or_else(|| anyhow::anyhow!("invalid cursor fragment sequence"))?;
        if self.cursor.as_ref().is_some_and(|cursor| first_seq < cursor.first_seq) {
            return Ok(Received::Pending);
        }
        let shape = CursorShape {
            id,
            width: read_u16(bytes, 6),
            height: read_u16(bytes, 8),
            hotspot_x: read_u16(bytes, 10) as i16,
            hotspot_y: read_u16(bytes, 12) as i16,
            rgba_deflate: Vec::new(),
        };
        ensure!(
            shape.width > 0 && shape.height > 0,
            "invalid cursor dimensions"
        );
        if self
            .cursor
            .as_ref()
            .is_none_or(|cursor| cursor.first_seq != first_seq)
        {
            self.cursor = Some(CursorAssembly {
                first_seq,
                shape: shape.clone(),
                extent: len,
                fragments: vec![None; len.div_ceil(capacity)],
                remaining: len.div_ceil(capacity),
            });
        }
        let assembly = self.cursor.as_mut().expect("cursor assembly exists");
        ensure!(
            assembly.extent == len && assembly.shape == shape,
            "inconsistent cursor shape"
        );
        if assembly.remaining == 0 || assembly.fragments[index].is_some() {
            return Ok(Received::Pending);
        }
        assembly.fragments[index] = Some(part.to_vec());
        assembly.remaining -= 1;
        if assembly.remaining != 0 {
            return Ok(Received::Pending);
        }
        let mut shape = assembly.shape.clone();
        for part in &mut assembly.fragments {
            shape
                .rgba_deflate
                .extend(part.take().expect("complete cursor shape"));
        }
        Ok(Received::CursorShape(shape))
    }

    pub fn send_microphone(&mut self, opus: &[u8]) -> Result<Vec<u8>> {
        ensure!(!opus.is_empty(), "empty microphone Opus packet");
        self.send_realtime(UdpChannel::Microphone, opus)
    }

    /// RFC 2198 uses a four-byte secondary header and one-byte primary header.
    /// The authenticated outer fields carry the sequence and 48 kHz timestamp.
    pub fn send_opus(&mut self, timestamp_48khz: u32, opus: &[u8]) -> Result<Vec<u8>> {
        ensure!(!opus.is_empty(), "empty Opus packet");
        let sequence = self
            .red
            .tx_sequence
            .checked_add(1)
            .ok_or_else(|| anyhow::anyhow!("Opus sequence exhausted"))?;
        let mut bytes = RED_TAG.to_vec();
        bytes.extend(sequence.to_le_bytes());
        bytes.extend(timestamp_48khz.to_be_bytes());
        let previous = self.red.tx_previous.as_ref().and_then(|prev| {
            let offset = timestamp_48khz.wrapping_sub(prev.timestamp_48khz);
            (offset > 0
                && offset <= 0x3fff
                && prev.opus.len() <= 0x03ff
                && bytes.len() + 5 + prev.opus.len() + opus.len() <= self.route.mtu() - OVERHEAD)
                .then_some((prev, offset as u16))
        });
        if let Some((prev, offset)) = previous {
            bytes.push(0x80 | OPUS_PT);
            let bits = (u32::from(offset) << 10) | prev.opus.len() as u32;
            bytes.extend(&bits.to_be_bytes()[1..]);
        }
        bytes.push(OPUS_PT);
        if let Some((prev, _)) = previous {
            bytes.extend(&prev.opus);
        }
        bytes.extend(opus);
        let datagram = self.send_realtime(UdpChannel::Audio, &bytes)?;
        self.red.tx_sequence = sequence;
        self.red.tx_previous = Some(OpusFrame {
            sequence,
            timestamp_48khz,
            opus: opus.to_vec(),
        });
        Ok(datagram)
    }

    fn receive_opus(&mut self, bytes: &[u8]) -> Result<Received> {
        ensure!(bytes.len() > 15, "truncated RFC 2198 packet");
        let sequence = read_u64(bytes, 2);
        let timestamp = u32::from_be_bytes(bytes[10..14].try_into()?);
        let mut pos = 14;
        let mut out = Vec::with_capacity(2);
        if bytes[pos] & 0x80 != 0 {
            ensure!(
                bytes.len() > 19 && bytes[pos] == OPUS_PT | 0x80 && sequence >= 2,
                "invalid RED block"
            );
            let bits = u32::from_be_bytes([0, bytes[15], bytes[16], bytes[17]]);
            let len = (bits & 0x03ff) as usize;
            let offset = bits >> 10;
            pos = 18;
            ensure!(
                bytes[pos] == OPUS_PT && offset != 0 && len > 0 && pos + 1 + len < bytes.len(),
                "invalid RED lengths"
            );
            if self.red.delivered.check_and_accept(sequence - 1) {
                out.push(OpusFrame {
                    sequence: sequence - 1,
                    timestamp_48khz: timestamp.wrapping_sub(offset),
                    opus: bytes[pos + 1..pos + 1 + len].to_vec(),
                });
            }
            pos += len;
        } else {
            ensure!(bytes[pos] == OPUS_PT, "invalid Opus payload type");
        }
        if self.red.delivered.check_and_accept(sequence) {
            out.push(OpusFrame {
                sequence,
                timestamp_48khz: timestamp,
                opus: bytes[pos + 1..].to_vec(),
            });
        }
        Ok(Received::Audio(out))
    }

    pub fn packetize_video(&mut self, frame: &VideoFrame) -> Result<Vec<Vec<u8>>> {
        self.packetize_video_inner(frame, None)
    }

    /// Call only for an encoded picture produced after applying the requested
    /// reference invalidation. With no retained reference the encoder must send IDR.
    pub fn packetize_rfi_video(
        &mut self,
        frame: &VideoFrame,
        request: RfiRequest,
    ) -> Result<Vec<Vec<u8>>> {
        ensure!(
            request.last_good_frame_id.is_some() || frame.metadata.flags & KEYFRAME != 0,
            "decoder without a reference requires IDR"
        );
        self.packetize_video_inner(frame, request.last_good_frame_id)
    }

    fn packetize_video_inner(
        &mut self,
        frame: &VideoFrame,
        recovery_base: Option<u32>,
    ) -> Result<Vec<Vec<u8>>> {
        let prepared = self
            .video_preparation()
            .ok_or_else(|| anyhow::anyhow!("video disabled in headless mode"))?
            .prepare_inner(frame, recovery_base)?;
        self.seal_prepared_video(prepared)
    }

    pub fn video_preparation(&self) -> Option<VideoPreparation> {
        self.video.as_ref().map(|_| VideoPreparation {
            route: self.route,
            ratio: self.fec_ratio(),
        })
    }

    pub fn seal_prepared_video(&mut self, prepared: PreparedVideo) -> Result<Vec<Vec<u8>>> {
        ensure!(self.video.is_some(), "video disabled in headless mode");
        ensure!(
            prepared.route == self.route,
            "prepared video uses an obsolete route"
        );
        let mut work = VideoSealing::new(prepared);
        while !work.step(self)? {}
        Ok(work.finish(self))
    }

    pub fn publish_video(&mut self, frame: &VideoFrame, pacer: &PacerTx) -> Result<()> {
        pacer.set_mtu(self.route.mtu());
        let is_keyframe = frame.metadata.flags & KEYFRAME != 0;
        pacer.publish_video_frame(self.packetize_video(frame)?, is_keyframe)
    }

    fn receive_media(
        &mut self,
        channel: UdpChannel,
        seq: u64,
        payload: Vec<u8>,
        now: Instant,
    ) -> Result<Received> {
        match channel {
            UdpChannel::Video if payload.starts_with(VIDEO_TAG) => {
                self.receive_video(&payload, now)
            }
            UdpChannel::Audio if payload.starts_with(RED_TAG) => self.receive_opus(&payload),
            UdpChannel::Input if payload.starts_with(INPUT_TAG) => {
                Ok(Received::Input(decode_input_batch(&payload[2..])?))
            }
            UdpChannel::CursorPos if payload.starts_with(CURSOR_TAG) => {
                // Positions supersede each other. Shape fragments on this same
                // channel must still be assembled independently in any order.
                let position = CursorPosPacket::decode(&payload[2..])?;
                if self.last_cursor_position_seq.is_some_and(|last| seq <= last) {
                    return Ok(Received::Pending);
                }
                self.last_cursor_position_seq = Some(seq);
                Ok(Received::Cursor(position))
            }
            UdpChannel::CursorPos if payload.starts_with(SHAPE_TAG) => self.receive_shape(&payload, seq),
            UdpChannel::NackBitmap if payload.starts_with(NACK_TAG) => {
                self.retransmit_video(&payload[2..])?;
                Ok(Received::Pending)
            }
            UdpChannel::NackBitmap if payload.starts_with(LOSS_TAG) => {
                ensure!(
                    payload.len() == 4 && read_u16(&payload, 2) <= 10_000,
                    "invalid video loss report"
                );
                self.peer_loss = Some(ewma(
                    self.peer_video_loss(now),
                    f64::from(read_u16(&payload, 2)) / 100.0,
                ));
                self.peer_loss_at = Some(now);
                Ok(Received::Pending)
            }
            UdpChannel::KeyframeReq if payload.starts_with(RFI_TAG) => {
                let last_good_frame_id = match payload.len() {
                    2 => None,
                    6 => Some(read_u32(&payload, 2)),
                    _ => anyhow::bail!("invalid RFI request"),
                };
                Ok(Received::Rfi(RfiRequest { last_good_frame_id }))
            }
            _ => Ok(Received::Realtime(channel, payload)),
        }
    }

    fn receive_video(&mut self, bytes: &[u8], now: Instant) -> Result<Received> {
        let (header, block_index, k, m, index) = VideoHeader::decode(bytes)?;
        let video = self.video.as_mut().expect("validated video channel");
        let id = header.meta.frame_id;
        if video.retired.is_some_and(|retired| !later(id, retired)) {
            return Ok(Received::Pending);
        }
        let mut rfi = false;
        let at = if let Some(at) = video
            .pending
            .iter()
            .position(|frame| frame.header.meta.frame_id == id)
        {
            at
        } else {
            let delta = header.meta.flags & KEYFRAME == 0 && header.recovery_base.is_none();
            if delta && video.rejected_delta == Some(id) {
                return Ok(Received::Pending);
            }
            let limit = video_window(self.metrics.rtt);
            let mut buffered = video.pending.iter().map(|f| f.header.len).sum::<usize>();
            while video.pending.len() >= limit || buffered + header.len > VIDEO_WINDOW_BYTES {
                if delta && video.protected_anchor(self.metrics.last_video) {
                    video.rejected_delta = Some(id);
                    self.queue_rfi(None, now)?;
                    return Ok(Received::Pending);
                }
                let expired = video.pending.pop_front().expect("video window full");
                buffered -= expired.header.len;
                if expired.complete() {
                    self.metrics.reference_drops += 1;
                }
                let (missing, total) = expired.loss();
                self.metrics.observe_loss(missing, total);
                video.retired = Some(expired.header.meta.frame_id);
                rfi = true;
                if !later(id, expired.header.meta.frame_id) {
                    let last_good = video.last_good;
                    self.queue_rfi(last_good, now)?;
                    return Ok(Received::Pending);
                }
            }
            let at = video.pending.iter()
                .position(|queued| later(queued.header.meta.frame_id, id))
                .unwrap_or(video.pending.len());
            video.pending.insert(at, PartialVideo::new(header, now));
            at
        };
        let frame = &mut video.pending[at];
        ensure!(frame.header == header, "inconsistent video frame header");
        let block = frame.blocks[block_index].get_or_insert_with(|| VideoBlock::new(k, m));
        ensure!(
            block.k == k && block.m == m,
            "inconsistent video block header"
        );
        if block.missing.is_none() && block.shards[index].is_none() {
            frame.progress = now;
            self.metrics.fec_recovered += block.push(index, &bytes[VIDEO_HEADER..])? as u64;
            let highest = frame.blocks.iter().rposition(Option::is_some).unwrap_or(0);
            if frame.blocks[highest]
                .as_ref()
                .is_some_and(VideoBlock::has_hole)
                || frame.blocks[..highest]
                    .iter()
                    .any(|block| block.as_ref().is_none_or(|block| block.missing.is_none()))
            {
                frame.detected.get_or_insert(now);
            } else {
                frame.detected = None;
            }
        }
        if !frame.complete() {
            if rfi {
                let last_good = video.last_good;
                self.queue_rfi(last_good, now)?;
            }
            return Ok(Received::Pending);
        }
        let previous = self.metrics.last_video;
        let keyframe = header.meta.flags & KEYFRAME != 0;
        let decodable = keyframe || video.references(header, previous);
        if !decodable && !rfi && video.waiting_for_predecessor(at, previous) {
            // Keep the earlier partial in the same bounded FEC/NACK window.
            // A dependent picture never extends its predecessor's timeout.
            return Ok(Received::Pending);
        }
        let frame = video.pending.remove(at).expect("completed frame exists");
        let (lost, total) = frame.loss();
        self.metrics.observe_loss(lost, total);
        if !decodable && at > 0 && video.protected_anchor(previous) {
            video.rejected_delta = Some(id);
            self.metrics.reference_drops += 1;
            self.queue_rfi(None, now)?;
            return Ok(Received::Pending);
        }
        video.pending.retain(|queued| {
            if !later(queued.header.meta.frame_id, id) {
                let (missing, total) = queued.loss();
                self.metrics.observe_loss(missing, total);
                if queued.complete() {
                    self.metrics.reference_drops += 1;
                }
                false
            } else {
                true
            }
        });
        if !decodable {
            // A complete access unit may still refer to a missing picture.
            // Never submit it to hardware, even while waiting for a repair.
            video.retired = Some(id);
            self.metrics.reference_drops += 1;
            let base = video.last_good.filter(|_| {
                previous.is_some_and(|meta| VideoState::compatible(meta, header.meta))
                    && header.recovery_base.is_none()
            });
            self.queue_rfi(base, now)?;
            return Ok(Received::Pending);
        }
        Ok(Received::Video(video.confirm(frame, &mut self.metrics)))
    }

    /// After a video event, drain in order before reading the next datagram.
    /// Otherwise a static desktop's last delta could wait forever for traffic.
    pub fn take_ready_video(&mut self) -> Option<VideoFrame> {
        let video = self.video.as_mut()?;
        let next = video.pending.front()?;
        if !next.complete() || !video.references(next.header, self.metrics.last_video) {
            return None;
        }
        let frame = video.pending.pop_front()?;
        let (lost, total) = frame.loss();
        self.metrics.observe_loss(lost, total);
        Some(video.confirm(frame, &mut self.metrics))
    }

    fn retransmit_video(&mut self, bytes: &[u8]) -> Result<()> {
        ensure!(
            !bytes.is_empty() && bytes.len() % 14 == 0,
            "invalid NACK bitmap batch"
        );
        for bitmap in bytes.chunks_exact(14) {
            let bitmap = NackBitmapPacket::decode(bitmap)?;
            let base = usize::from(bitmap.base_shard);
            ensure!(base % BLOCK_DATA == 0, "misaligned video NACK");
            for bit in 0..BLOCK_DATA {
                if bitmap.missing_mask & (1 << bit) == 0 {
                    continue;
                }
                let Some(shard) = self
                    .video
                    .as_ref()
                    .and_then(|video| {
                        video
                            .tx_history
                            .iter()
                            .find(|frame| frame.frame_id == bitmap.frame_id)
                    })
                    .and_then(|frame| frame.data.get(base + bit))
                    .cloned()
                else {
                    continue;
                };
                if self.outgoing.len() >= 1024 {
                    break;
                }
                if shard.len() <= self.route.mtu() - OVERHEAD {
                    let bytes = self.seal(UdpChannel::Video, &shard)?;
                    self.outgoing.push_back(PacedPacket {
                        class: PacketClass::VideoRepair,
                        bytes,
                    });
                }
            }
        }
        Ok(())
    }

    fn queue_rfi(&mut self, last_good_frame_id: Option<u32>, now: Instant) -> Result<()> {
        let (_, rtt, _) = self.recovery_timing();
        let idr_escalate_after = rtt
            .saturating_mul(2)
            .clamp(Duration::from_millis(180), Duration::from_millis(450));
        let video = self
            .video
            .as_mut()
            .expect("video recovery only in stream mode");
        if video
            .rfi_at
            .is_some_and(|sent| now.saturating_duration_since(sent) < video.rfi_interval(rtt))
        {
            return Ok(());
        }
        let started_at = *video.rfi_started_at.get_or_insert(now);
        let effective_last_good = match last_good_frame_id {
            Some(id) => {
                let timed_out = now.saturating_duration_since(started_at) >= idr_escalate_after;
                let attempts_exhausted = video.rfi_last_good_attempts >= 2;
                if timed_out || attempts_exhausted || video.rfi_idr_attempts > 0 {
                    None
                } else {
                    video.rfi_last_good_attempts = video.rfi_last_good_attempts.saturating_add(1);
                    Some(id)
                }
            }
            None => None,
        };
        video.rfi_at = Some(now);
        let mut payload = RFI_TAG.to_vec();
        if let Some(id) = effective_last_good {
            payload.extend(id.to_le_bytes());
        } else {
            video.rfi_idr_attempts = video.rfi_idr_attempts.saturating_add(1);
        }
        let bytes = self.seal(UdpChannel::KeyframeReq, &payload)?;
        self.outgoing.push_front(PacedPacket {
            class: PacketClass::Realtime,
            bytes,
        });
        self.metrics.rfi_sent += 1;
        Ok(())
    }

    fn recovery_timing(&self) -> (Duration, Duration, Duration) {
        let rtt = self.metrics.rtt.unwrap_or(NACK_DELAY * 2).max(Duration::from_millis(8));
        let expire = (rtt.saturating_mul(5) / 4).max(Duration::from_millis(40));
        (NACK_DELAY.min(rtt / 2), rtt, expire)
    }

    fn poll_recovery(&mut self, now: Instant) -> Result<()> {
        let (first, retry, expire) = self.recovery_timing();
        let Some(video) = &mut self.video else {
            return Ok(());
        };
        let mut masks = Vec::new();
        let mut rfi = false;
        let mut latest_retired = video.retired;
        video.pending.retain_mut(|frame| {
            if frame.complete() {
                // The earlier partial owns the repair timer. Drop the queued
                // dependants with it if the repair budget has been exhausted.
                if rfi || latest_retired.is_some_and(|id| !later(frame.header.meta.frame_id, id)) {
                    let (missing, total) = frame.loss();
                    self.metrics.observe_loss(missing, total);
                    self.metrics.reference_drops += 1;
                    latest_retired = Some(frame.header.meta.frame_id);
                    return false;
                }
                return true;
            }
            let silent = now.saturating_duration_since(frame.progress) >= first;
            let detected = frame.detected.or_else(|| silent.then_some(frame.progress));
            let Some(detected) = detected else {
                return true;
            };
            let age = now.saturating_duration_since(detected);
            if age >= expire {
                let (missing, total) = frame.loss();
                self.metrics.observe_loss(missing, total);
                let id = frame.header.meta.frame_id;
                if latest_retired.is_none_or(|last| later(id, last)) {
                    latest_retired = Some(id);
                }
                rfi = true;
                return false;
            }
            let next = frame
                .last_nack
                .map_or(detected + first, |last| last + retry);
            if frame.nacks < MAX_NACKS && now >= next {
                let missing = frame.missing_masks(silent);
                if !missing.is_empty() {
                    frame.detected = Some(detected);
                    frame.last_nack = Some(now);
                    frame.nacks += 1;
                    masks.extend(missing);
                }
            }
            true
        });
        video.retired = latest_retired;
        let last_good = video.last_good;
        if video.resume_due.is_some_and(|due| now >= due) {
            video.resume_due = None;
            self.queue_rfi(None, now)?;
        } else if rfi || video.rfi_deadline(retry).is_some_and(|due| now >= due) {
            self.queue_rfi(last_good, now)?;
        }
        let per_packet = (self.route.mtu() - OVERHEAD - NACK_TAG.len()) / 14;
        for batch in masks.chunks(per_packet) {
            let mut payload = NACK_TAG.to_vec();
            for mask in batch {
                payload.extend(mask.encode());
            }
            let bytes = self.seal(UdpChannel::NackBitmap, &payload)?;
            self.outgoing.push_front(PacedPacket {
                class: PacketClass::Realtime,
                bytes,
            });
            self.metrics.nack_sent += 1;
        }
        Ok(())
    }

    /// Next wake for event-driven clients. Keep a small gap between bursts
    /// when more data is ready than fits into one poll. An idle stream never
    /// causes a periodic wake. Paced hosts supply their own ARQ interval.
    pub fn next_client_deadline(&self, now: Instant) -> Instant {
        let mut deadline = self.next_runtime_deadline();
        for stream in [&self.control, &self.bulk] {
            if let Some(due) = stream.next_transmit_deadline(now) {
                deadline = deadline.min(due.max(now + Duration::from_millis(2)));
            }
        }
        deadline
    }

    /// The event loop should arm this deadline in addition to its ARQ poll cadence.
    pub fn next_runtime_deadline(&self) -> Instant {
        let (first, retry, expire) = self.recovery_timing();
        let mut deadline = self
            .heartbeat_deadline()
            .min(self.metrics.start + TELEMETRY_INTERVAL);
        if let Some(video) = &self.video {
            if let Some(due) = video.resume_due {
                deadline = deadline.min(due);
            }
            if let Some(due) = video.rfi_deadline(retry) {
                deadline = deadline.min(due);
            }
            for frame in &video.pending {
                if frame.complete() {
                    continue;
                }
                let detected = frame.detected.unwrap_or(frame.progress);
                let expires = detected + expire;
                let at = if frame.nacks < MAX_NACKS {
                    frame
                        .last_nack
                        .map_or(detected + first, |last| last + retry)
                        .min(expires)
                } else {
                    expires
                };
                deadline = deadline.min(at);
            }
        }
        deadline
    }

    /// Returns ready output in strict Stream 0, Stream 1, repair, Stream 2 order.
    /// Byte quotas include repeats, ACKs, fragmentation headers and each AEAD tag.
    pub fn poll_runtime(
        &mut self,
        now: Instant,
        control_bytes: usize,
        bulk_bytes: usize,
    ) -> Result<RuntimeOutput> {
        self.poll_recovery(now)?;
        let telemetry = self.metrics.snapshot(self.route, now);
        if let Some(loss) = telemetry.as_ref().and_then(|report| report.loss_pct) {
            let mut payload = LOSS_TAG.to_vec();
            payload.extend(((loss * 100.0).round() as u16).to_le_bytes());
            let bytes = self.seal(UdpChannel::NackBitmap, &payload)?;
            self.outgoing.push_front(PacedPacket {
                class: PacketClass::Realtime,
                bytes,
            });
        }
        if let Some(bytes) = self.poll_heartbeat(now)? {
            self.outgoing.push_front(PacedPacket {
                class: PacketClass::Realtime,
                bytes,
            });
        }
        let mut datagrams = Vec::new();
        let mut repairs = Vec::new();
        for packet in self.outgoing.drain(..) {
            if packet.class == PacketClass::Realtime {
                datagrams.push(packet);
            } else {
                repairs.push(packet);
            }
        }
        let control_bytes = control_bytes.min(MAX_BURST_BYTES);
        datagrams.extend(
            self.poll_reliable_bytes(ReliableStream::Control, now, usize::MAX, control_bytes)?
                .into_iter()
                .map(|bytes| PacedPacket {
                    class: PacketClass::Control,
                    bytes,
                }),
        );
        datagrams.extend(repairs);
        datagrams.extend(
            self.poll_reliable_bytes(
                ReliableStream::Bulk,
                now,
                usize::MAX,
                bulk_bytes.min(MAX_BURST_BYTES),
            )?
            .into_iter()
            .map(|bytes| PacedPacket {
                class: PacketClass::Bulk,
                bytes,
            }),
        );
        Ok(RuntimeOutput {
            route: self.route,
            datagrams,
            telemetry,
        })
    }
}

pub struct RealtimeMessage {
    pub channel: UdpChannel,
    pub payload: Vec<u8>,
}

pub struct RuntimeIngress {
    /// The route receive task supplies complete datagrams from direct UDP or TURN.
    pub network: tokio::sync::mpsc::Receiver<Vec<u8>>,
    pub realtime: tokio::sync::mpsc::Receiver<RealtimeMessage>,
    pub control: tokio::sync::mpsc::Receiver<Vec<u8>>,
    pub bulk: tokio::sync::mpsc::Receiver<Vec<u8>>,
    pub route: tokio::sync::watch::Receiver<Route>,
    pub video: Option<std::sync::Arc<LatestPreparedVideo>>,
}

pub struct RuntimeBudget {
    pub control_bytes: usize,
    pub bulk_bytes: usize,
    pub arq_interval: Duration,
}

pub enum RuntimeEvent {
    Message(Received),
    Telemetry(V5Telemetry),
}

impl Session {
    /// Runs timers even when no incoming packet or capture frame is available.
    ///
    /// The application callback must enqueue/dispatch without blocking. The
    /// realtime input has its own bounded queue independent of reliable work.
    /// Capture producers compute parity off-thread and overwrite the prepared
    /// slot. Sealing yields between bounded batches so realtime remains runnable.
    pub async fn drive(
        &mut self,
        mut ingress: RuntimeIngress,
        pacer: &PacerTx,
        budget: RuntimeBudget,
        mut on_event: impl FnMut(RuntimeEvent) -> Result<()>,
    ) -> Result<()> {
        use std::sync::mpsc::TrySendError;
        ensure!(!budget.arq_interval.is_zero(), "invalid ARQ timer interval");
        let mut pending_control = RuntimeOutput {
            route: self.route,
            datagrams: Vec::new(),
            telemetry: None,
        };
        let mut pending_bulk = RuntimeOutput {
            route: self.route,
            datagrams: Vec::new(),
            telemetry: None,
        };
        let mut pending_priority = RuntimeOutput {
            route: self.route,
            datagrams: Vec::new(),
            telemetry: None,
        };
        let mut next_arq = Instant::now();
        let mut video_work = None::<VideoSealing>;
        self.set_route(*ingress.route.borrow_and_update());
        loop {
            let now = Instant::now();
            if now >= self.next_runtime_deadline().min(next_arq) {
                let mut ready = self.poll_runtime(
                    now,
                    if pending_control.datagrams.is_empty() {
                        budget.control_bytes
                    } else {
                        0
                    },
                    if pending_bulk.datagrams.is_empty() {
                        budget.bulk_bytes
                    } else {
                        0
                    },
                )?;
                if let Some(report) = ready.telemetry.take() {
                    on_event(RuntimeEvent::Telemetry(report))?;
                }
                let mut repairs = Vec::new();
                for packet in ready.datagrams {
                    match packet.class {
                        PacketClass::Control => pending_control.datagrams.push(packet),
                        PacketClass::Bulk => pending_bulk.datagrams.push(packet),
                        PacketClass::VideoRepair => {
                            // A queued repair may expire. Never use its queue to backpressure realtime.
                            repairs.push(packet);
                        }
                        _ => pending_priority.datagrams.push(packet),
                    }
                }
                pending_priority.dispatch(pacer);
                pending_control.dispatch(pacer);
                for repair in repairs {
                    let _ = pacer.try_send(repair);
                }
                pending_bulk.dispatch(pacer);
                next_arq = now + budget.arq_interval;
            }
            let deadline = self.next_runtime_deadline().min(next_arq);
            tokio::select! {
                biased;
                result = ingress.route.changed() => {
                    if result.is_err() { return Ok(()); }
                    self.set_route(*ingress.route.borrow_and_update());
                    video_work = None;
                    for pending in [&mut pending_priority, &mut pending_control, &mut pending_bulk] {
                        pending.route = self.route;
                        pending.datagrams.retain(|packet| packet.bytes.len() <= self.route.mtu());
                    }
                    pacer.set_mtu(self.route.mtu());
                }
                Some(message) = ingress.realtime.recv(), if pending_priority.datagrams.is_empty() => {
                    let bytes = self.send_realtime(message.channel, &message.payload)?;
                    if let Err(error) = pacer.try_send(PacedPacket { class: PacketClass::Realtime, bytes }) {
                        match error {
                            TrySendError::Full(packet) => pending_priority.datagrams.push(packet),
                            TrySendError::Disconnected(_) => anyhow::bail!("media pacer stopped"),
                        }
                    }
                }
                _ = tokio::time::sleep_until(deadline.into()) => {}
                message = ingress.network.recv() => {
                    let Some(message) = message else { return Ok(()); };
                    // Shared UDP sockets may deliver foreign, malformed or replayed datagrams.
                    if let Ok(received) = self.ingest(&message, Instant::now()) {
                        if !matches!(received, Received::Pending) {
                            on_event(RuntimeEvent::Message(received))?;
                            while let Some(pic) = self.take_ready_video() {
                                on_event(RuntimeEvent::Message(Received::Video(pic)))?;
                            }
                        }
                    }
                }
                Some(message) = ingress.control.recv() => self.queue_reliable(ReliableStream::Control, &message),
                Some(message) = ingress.bulk.recv(), if self.can_accept_bulk() => {
                    self.queue_reliable(ReliableStream::Bulk, &message);
                }
                prepared = async {
                    match &ingress.video {
                        Some(slot) => slot.next().await,
                        None => std::future::pending().await,
                    }
                }, if self.video.is_some() && video_work.as_ref().is_none_or(|work| !work.frame.is_keyframe) => {
                    if prepared.route == self.route {
                        video_work = Some(VideoSealing::new(prepared));
                    }
                }
                _ = tokio::task::yield_now(), if video_work.is_some() => {
                    if video_work.as_mut().expect("video work exists").step(self)? {
                        let work = video_work.take().expect("video work completed");
                        let is_keyframe = work.frame.is_keyframe;
                        let done = work.finish(self);
                        pacer.publish_video_frame(done, is_keyframe)?;
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::group::GroupSecret;
    use crate::v5::lan::{open_group_signal, seal_group_signal};
    use crate::v5::signal::{accept_offer, Candidates, Mapping, NatProfile, PendingOffer, StreamProfile, V5Signal};
    use lumadesk_proto::crypto::HostIdentity;
    use lumadesk_proto::media::UdpEnvelopeHeader;

    fn make_pair() -> (Session, Session) {
        let client = HostIdentity::generate();
        let host = HostIdentity::generate();
        let profile = StreamProfile {
            codec: "hevc".into(),
            width: 1920,
            height: 1080,
            fps: 60,
            bitrate_kbps: 12_000,
            hdr: false,
            true_color_444: false,
            full_range_sdr: false,
            audio_enabled: false,
            hardware_cursor: true,
            scene_preset: "office".into(),
            mode: StreamMode::Stream,
        };
        let nat = NatProfile {
            mapping: Mapping::Cone,
            port_stride: None,
        };
        let pending = PendingOffer::new(&client, "client".into(), nat, Candidates::default(), profile.clone()).unwrap();
        let id = pending.offer().session_id;
        let auth = GroupSecret::generate();
        let label = hex::encode(id);
        let sealed = seal_group_signal(&auth, "client", "host", &label, &V5Signal::SessionOffer(pending.offer().clone())).unwrap();
        let V5Signal::SessionOffer(offer) = open_group_signal(&auth, "client", "host", &label, &sealed).unwrap() else {
            unreachable!();
        };
        let (answer, host_keys) = accept_offer(&offer, &client.public_bytes(), &host, nat, Candidates::default(), profile).unwrap();
        let client_keys = pending.finish(&answer, &host.public_bytes()).unwrap();
        (
            Session::new(id, StreamMode::Stream, Route::Wan, Role::Host, host_keys),
            Session::new(id, StreamMode::Stream, Route::Wan, Role::Controller, client_keys),
        )
    }

    fn mk_frame(id: u32, flags: u8) -> VideoFrame {
        VideoFrame {
            metadata: VideoMetadata {
                frame_id: id,
                pts_us: u64::from(id) * 8_333,
                width: 1920,
                height: 1080,
                codec: VideoCodecId::Hevc,
                flags,
            },
            bytes: vec![0xAA; 200],
        }
    }

    fn drain_rfis(client: &mut Session, host: &mut Session, now: Instant) -> Vec<RfiRequest> {
        client
            .poll_runtime(now, 0, 0)
            .unwrap()
            .datagrams
            .into_iter()
            .filter(|p| UdpEnvelopeHeader::from_bytes(&p.bytes).unwrap().channel == UdpChannel::KeyframeReq)
            .map(|p| match host.receive(&p.bytes).unwrap() {
                Received::Rfi(req) => req,
                _ => panic!("expected RFI"),
            })
            .collect()
    }

    fn feed_video(client: &mut Session, packets: &[Vec<u8>], at: Instant) -> Vec<VideoFrame> {
        let mut frames = Vec::new();
        for bytes in packets {
            if let Received::Video(frame) = client.receive_at(bytes, at).unwrap() {
                frames.push(frame);
                while let Some(next) = client.take_ready_video() {
                    frames.push(next);
                }
            }
        }
        frames
    }

    #[test]
    fn delayed_nack_recovers_across_six_pictures_at_80ms() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        for session in [&mut host, &mut client] {
            session.record_rtt(Duration::from_millis(80));
        }
        let mut key = mk_frame(1, KEYFRAME);
        key.bytes.resize(8_000, 0x31);
        let packets = host.packetize_video(&key).unwrap();
        let mut expected = vec![key];
        assert!(feed_video(&mut client, &packets[..1], start).is_empty());
        let nack = client.poll_runtime(start + NACK_DELAY, 0, 0).unwrap();
        assert_eq!(client.metrics.nack_sent, 1);
        for id in 2..=6 {
            let at = start + Duration::from_millis((id - 1) * 17);
            let p = mk_frame(id as u32, 0);
            assert!(feed_video(&mut client, &host.packetize_video(&p).unwrap(), at).is_empty());
            expected.push(p);
        }
        let due = start + Duration::from_millis(86);
        for packet in &nack.datagrams {
            host.ingest(&packet.bytes, due).unwrap();
        }
        let repair: Vec<_> = host.poll_runtime(due, 0, 0).unwrap().datagrams
            .into_iter().map(|p| p.bytes).collect();
        assert_eq!(feed_video(&mut client, &repair, due), expected);
        assert_eq!((client.metrics.reference_drops, client.metrics.rfi_sent), (0, 0));
    }

    #[test]
    fn extended_window_is_bounded_by_deadline_slots_and_original_payload_budget() {
        assert_eq!(video_window(None), VIDEO_WINDOW);
        assert_eq!(video_window(Some(Duration::from_millis(20))), VIDEO_WINDOW);
        assert_eq!(video_window(Some(Duration::MAX)), MAX_VIDEO_WINDOW);
        let (_, mut client) = make_pair();
        let now = Instant::now();
        client.record_rtt(Duration::from_millis(120));
        let capacity = Route::Wan.video_payload_capacity();
        for id in 1..=12 {
            let header = VideoHeader {
                meta: mk_frame(id, KEYFRAME).metadata,
                len: MAX_FRAME_BYTES,
                capacity,
                recovery_base: None,
            };
            let first = header.encode(0, BLOCK_DATA, 0, 0, &vec![0; capacity]);
            client.receive_video(&first, now).unwrap();
            let pending = &client.video.as_ref().unwrap().pending;
            assert!(pending.iter().map(|p| p.header.len).sum::<usize>() <= VIDEO_WINDOW_BYTES);
        }
        assert_eq!(client.video.as_ref().unwrap().pending.len(), VIDEO_WINDOW);
    }

    #[test]
    fn video_late_idr_releases_two_waiting_deltas_without_another_datagram() {
        let (mut host, mut client) = make_pair();
        let now = Instant::now();
        let mut idr = mk_frame(u32::MAX, KEYFRAME);
        idr.bytes.resize(7_000, 0x37);
        let key = host.packetize_video(&idr).unwrap();
        let p0 = mk_frame(0, 0);
        let p1 = mk_frame(1, 0);
        assert!(feed_video(&mut client, &key[..1], now).is_empty());
        for pic in [&p0, &p1] {
            assert!(feed_video(&mut client, &host.packetize_video(pic).unwrap(), now).is_empty());
        }
        assert_eq!(client.video.as_ref().unwrap().pending.len(), VIDEO_WINDOW);
        assert_eq!(feed_video(&mut client, &key[1..], now), vec![idr, p0, p1]);
        assert_eq!(client.metrics.rfi_sent, 0);
        assert_eq!(client.metrics.reference_drops, 0);
        assert!(client.take_ready_video().is_none());
    }

    #[test]
    fn video_deltas_cannot_evict_a_repairable_keyframe() {
        for gap in [true, false] {
            let (mut host, mut client) = make_pair();
            let now = Instant::now();
            let mut key = mk_frame(1, KEYFRAME);
            key.bytes.resize(8000, 5);
            let packets = host.packetize_video(&key).unwrap();
            feed_video(&mut client, &packets[..1], now);
            for id in (if gap { 3 } else { 2 })..=8 {
                let p = host.packetize_video(&mk_frame(id, 0)).unwrap();
                assert!(feed_video(&mut client, &p, now).is_empty());
                assert!(client.video.as_ref().unwrap().pending.len() <= VIDEO_WINDOW);
            }
            let out = feed_video(&mut client, &packets[1..], now);
            assert_eq!(out[0], key);
            assert_eq!(out.len(), if gap { 1 } else { 3 });
            assert_eq!(client.metrics.rfi_sent, 1);
        }
    }

    #[test]
    fn video_missing_reference_requires_matching_repair_or_idr() {
        let (mut host, mut client) = make_pair();
        let now = Instant::now();
        let idr = mk_frame(1, KEYFRAME);
        assert_eq!(feed_video(&mut client, &host.packetize_video(&idr).unwrap(), now), vec![idr]);
        for id in 3..=6 {
            let packets = host.packetize_video(&mk_frame(id, 0)).unwrap();
            assert!(feed_video(&mut client, &packets, now).is_empty());
        }
        let repair = drain_rfis(&mut client, &mut host, now);
        assert_eq!(repair, vec![RfiRequest { last_good_frame_id: Some(1) }]);
        let stale = RfiRequest { last_good_frame_id: Some(4) };
        let packets = host.packetize_rfi_video(&mk_frame(7, 0), stale).unwrap();
        assert!(feed_video(&mut client, &packets, now).is_empty());
        let fixed = mk_frame(8, 0);
        let packets = host.packetize_rfi_video(&fixed, repair[0]).unwrap();
        assert_eq!(feed_video(&mut client, &packets, now), vec![fixed]);
        let next = mk_frame(9, 0);
        assert_eq!(feed_video(&mut client, &host.packetize_video(&next).unwrap(), now), vec![next]);
        let t = client.poll_runtime(now + TELEMETRY_INTERVAL, 0, 0).unwrap().telemetry.unwrap();
        assert_eq!(t.reference_drops, 5);
        assert!(t.fps > 0.0 && t.fps <= 6.0);
    }

    #[test]
    fn video_format_change_without_idr_cannot_use_previous_reference() {
        for change in 0..3 {
            let (mut host, mut client) = make_pair();
            let now = Instant::now();
            let key = host.packetize_video(&mk_frame(10, KEYFRAME)).unwrap();
            feed_video(&mut client, &key, now);
            let mut switched = mk_frame(11, 0);
            match change {
                0 => switched.metadata.codec = VideoCodecId::H264,
                1 => switched.metadata.width = 1280,
                _ => switched.metadata.flags = HDR10,
            }
            let packets = host.packetize_rfi_video(&switched, RfiRequest { last_good_frame_id: Some(10) }).unwrap();
            assert!(feed_video(&mut client, &packets, now).is_empty());
            assert_eq!(drain_rfis(&mut client, &mut host, now), vec![RfiRequest { last_good_frame_id: None }]);
            switched.metadata.frame_id += 1;
            switched.metadata.flags |= KEYFRAME;
            let packets = host.packetize_video(&switched).unwrap();
            assert_eq!(feed_video(&mut client, &packets, now), vec![switched]);
        }
    }

    #[test]
    fn video_expired_anchor_removes_dependants_and_new_idr_supersedes_backlog() {
        for expire in [true, false] {
            let (mut host, mut client) = make_pair();
            let now = Instant::now();
            let mut first = mk_frame(1, KEYFRAME);
            first.bytes.resize(5000, 42);
            let key = host.packetize_video(&first).unwrap();
            feed_video(&mut client, &key[..1], now);
            let second = host.packetize_video(&mk_frame(2, 0)).unwrap();
            assert!(feed_video(&mut client, &second, now).is_empty());
            if expire {
                client.poll_runtime(now + Duration::from_millis(75), 0, 0).unwrap();
                assert!(client.video.as_ref().unwrap().pending.is_empty());
            }
            let fresh = mk_frame(3, KEYFRAME);
            let packets = host.packetize_video(&fresh).unwrap();
            assert_eq!(feed_video(&mut client, &packets, now + Duration::from_millis(80)), vec![fresh]);
            assert!(feed_video(&mut client, &key[1..], now + Duration::from_millis(85)).is_empty());
            assert_eq!(client.metrics.reference_drops, 1);
        }
    }

    #[test]
    fn video_sender_uses_receiver_loss_without_echo_or_stale_path_feedback() {
        let (mut host, mut client) = make_pair();
        let now = Instant::now() + TELEMETRY_INTERVAL;
        assert_eq!(host.peer_video_loss(now), None);
        client.metrics.observe_loss(3, 16);
        for packet in client.poll_runtime(now, 0, 0).unwrap().datagrams {
            host.ingest(&packet.bytes, now).unwrap();
        }
        assert_eq!(host.peer_video_loss(now), Some(18.75));
        assert_eq!(host.poll_runtime(now, 0, 0).unwrap().telemetry.unwrap().loss_pct, None);
        assert_eq!(host.peer_video_loss(now + Duration::from_secs(2)), None);
        host.path_changed_at(Route::Wan, now);
        assert_eq!(host.peer_video_loss(now), None);
    }

    #[test]
    fn retention_bulk_resumes_on_same_session_after_acks() -> Result<()> {
        let (mut host, mut client) = make_pair();
        let now = Instant::now();
        let bulk = ReliableStream::Bulk;
        // Approximate one base64-encoded 64 KiB download chunk on the wire.
        let chunk = vec![b'a'; 88 * 1024];
        assert!(host.can_accept_bulk());
        host.queue_reliable(bulk, &chunk);
        let first_window = host.poll_reliable(bulk, now, usize::MAX)?;
        assert_eq!(first_window.len(), host.bulk.max_window);
        assert!(host.can_accept_bulk());
        host.queue_reliable(bulk, &chunk);
        assert!(!host.can_accept_bulk());
        assert!(host.poll_reliable(bulk, now, usize::MAX)?.is_empty());

        host.queue_reliable(ReliableStream::Control, b"status");
        let control = host.poll_reliable(ReliableStream::Control, now, 1)?;
        assert!(matches!(
            client.receive_at(&control[0], now)?,
            Received::Reliable(ReliableStream::Control, messages) if messages == [b"status".to_vec()]
        ));
        assert!(!host.can_accept_bulk());

        let mut delivered = Vec::new();
        let mut packets = first_window;
        while !packets.is_empty() {
            for packet in packets {
                if let Received::Reliable(ReliableStream::Bulk, messages) =
                    client.receive_at(&packet, now)?
                {
                    delivered.extend(messages);
                }
            }
            for ack in client.poll_reliable(bulk, now, 0)? {
                host.receive_at(&ack, now)?;
            }
            packets = host.poll_reliable(bulk, now, usize::MAX)?;
        }
        assert_eq!(delivered, [chunk.clone(), chunk]);
        assert!(host.can_accept_bulk());
        Ok(())
    }

    #[test]
    fn link_change_discards_the_old_loss_window_and_rtt_without_losing_data() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        client.metrics.observe_loss(2, 4);
        client.metrics.fec_recovered = 7;
        client.record_rtt(Duration::from_millis(340));
        client.queue_reliable(ReliableStream::Control, b"before");
        client.set_route_at(Route::Lan, start);
        host.set_route_at(Route::Lan, start);
        client.metrics.observe_loss(0, 4);
        client.record_rtt(Duration::from_millis(12));
        let out = client.poll_runtime(start + TELEMETRY_INTERVAL, 1500, 0).unwrap();
        let report = out.telemetry.unwrap();
        assert_eq!(report.loss_pct, Some(0.0));
        assert_eq!(report.rtt_ms, Some(12.0));
        assert_eq!(report.jitter_ms, None);
        assert_eq!(report.fec_recovered, 7);
        assert_eq!(client.control.rto, Duration::from_millis(36));
        assert_eq!(client.bulk.rto, Duration::from_millis(60));
        assert!(out.datagrams.into_iter().any(|p| matches!(
            host.receive(&p.bytes), Ok(Received::Reliable(ReliableStream::Control, messages))
                if messages == [b"before".to_vec()]
        )));
    }

    #[test]
    fn link_change_same_route_excludes_incomplete_frames_and_keeps_new_samples() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        let mut frame = mk_frame(1, KEYFRAME);
        frame.bytes.resize(3800, 0x88);
        let packets = host.packetize_video(&frame).unwrap();
        client.receive_at(&packets[0], start).unwrap();
        client.record_rtt(Duration::from_millis(100));
        client.path_changed_at(Route::Wan, start);
        client.record_rtt(Duration::from_millis(20));
        client.set_route_at(Route::Wan, start);
        client.record_rtt(Duration::from_millis(80));
        let report = client.poll_runtime(start + TELEMETRY_INTERVAL, 0, 0)
            .unwrap().telemetry.unwrap();
        assert_eq!(report.loss_pct, None);
        assert_eq!(report.jitter_ms, Some(60.0));
        assert_eq!(report.rtt_ms, Some(80.0));
    }

    #[test]
    fn link_resume_recovers_when_every_shard_of_the_last_update_was_lost() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        for pkt in host.packetize_video(&mk_frame(1, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, start).unwrap();
        }
        drop(host.packetize_video(&mk_frame(2, 0)).unwrap());
        assert!(drain_rfis(&mut client, &mut host, at(2500)).is_empty());
        let ping = host.poll_heartbeat(at(2500)).unwrap().unwrap();
        client.ingest(&ping, at(2500)).unwrap();
        assert!(drain_rfis(&mut client, &mut host, at(2500)).is_empty());
        assert_eq!(client.next_client_deadline(at(2500)), at(2650));
        assert!(drain_rfis(&mut client, &mut host, at(2649)).is_empty());
        let refresh = RfiRequest { last_good_frame_id: None };
        assert_eq!(drain_rfis(&mut client, &mut host, at(2650)), vec![refresh]);
        // Drop the first request too. The bounded RFI retry must still run.
        assert_eq!(drain_rfis(&mut client, &mut host, at(2900)), vec![refresh]);
        for pkt in host.packetize_video(&mk_frame(3, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, at(2920)).unwrap();
        }
        assert_eq!(client.video.as_ref().unwrap().last_good, Some(3));
        assert!(drain_rfis(&mut client, &mut host, at(6000)).is_empty());
    }

    #[test]
    fn link_resume_leaves_static_desktops_with_traffic_and_fresh_frames_alone() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        for pkt in host.packetize_video(&mk_frame(1, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, start).unwrap();
        }
        for n in 1..=24 {
            let now = start + TELEMETRY_INTERVAL * n;
            let ping = host.send_realtime(UdpChannel::UdpPing, &[7; 16]).unwrap();
            client.ingest(&ping, now).unwrap();
            assert!(drain_rfis(&mut client, &mut host, now).is_empty());
        }
        let resumed = start + Duration::from_secs(16);
        let ping = host.send_realtime(UdpChannel::UdpPing, &[7; 16]).unwrap();
        client.ingest(&ping, resumed).unwrap();
        for pkt in host.packetize_video(&mk_frame(2, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, resumed + Duration::from_millis(90)).unwrap();
        }
        assert!(drain_rfis(&mut client, &mut host, resumed + TELEMETRY_INTERVAL).is_empty());
    }

    #[test]
    fn rfi_retries_a_lost_request_after_the_last_incomplete_frame_then_stops() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        client.record_rtt(Duration::from_millis(20));
        for pkt in host.packetize_video(&mk_frame(1, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, start).unwrap();
        }
        assert!(drain_rfis(&mut client, &mut host, start).is_empty());
        assert!(client.next_client_deadline(start) > at(300));

        // Only one shard arrives before the desktop goes quiet. Discard all
        // repair requests, including the one sent when the frame expires.
        let mut partial = mk_frame(2, 0);
        partial.bytes.resize(3500, 0xA5);
        let shards = host.packetize_video(&partial).unwrap();
        client.receive_at(&shards[0], at(10)).unwrap();
        let reference = RfiRequest { last_good_frame_id: Some(1) };
        let key = RfiRequest { last_good_frame_id: None };
        assert_eq!(drain_rfis(&mut client, &mut host, at(50)), vec![reference]);
        assert_eq!(client.next_client_deadline(at(50)), at(130));
        assert!(drain_rfis(&mut client, &mut host, at(129)).is_empty());
        assert_eq!(drain_rfis(&mut client, &mut host, at(130)), vec![reference]);
        assert_eq!(drain_rfis(&mut client, &mut host, at(210)), vec![key]);
        assert_eq!(drain_rfis(&mut client, &mut host, at(460)), vec![key]);
        assert_eq!(drain_rfis(&mut client, &mut host, at(960)), vec![key]);
        for now in [at(1960), at(3960), at(10_000)] {
            assert!(drain_rfis(&mut client, &mut host, now).is_empty());
            assert!(client.next_client_deadline(now) > now);
        }
    }

    #[test]
    fn rfi_limits_full_refresh_during_continuing_loss_and_cancels_on_keyframe() {
        let (mut host, mut client) = make_pair();
        let start = Instant::now();
        client.record_rtt(Duration::from_millis(10));
        let mut requests = Vec::new();
        for id in 1..=101 {
            let now = start + Duration::from_millis(u64::from(id - 1) * 10);
            for pkt in host.packetize_video(&mk_frame(id, 0)).unwrap() {
                client.receive_at(&pkt, now).unwrap();
            }
            requests.extend(drain_rfis(&mut client, &mut host, now));
        }
        assert_eq!(requests.len(), 3);
        let now = start + Duration::from_millis(1800);
        for pkt in host.packetize_video(&mk_frame(102, 0)).unwrap() {
            client.receive_at(&pkt, now).unwrap();
        }
        assert_eq!(drain_rfis(&mut client, &mut host, now).len(), 1);
        for pkt in host.packetize_video(&mk_frame(103, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, now).unwrap();
        }
        assert!(drain_rfis(&mut client, &mut host, now + Duration::from_secs(2)).is_empty());
    }

    #[test]
    fn rfi_escalates_to_forced_idr_after_two_attempts_and_resets_on_recovery() {
        let (mut host, mut client) = make_pair();
        let t0 = Instant::now();
        client.record_rtt(Duration::from_millis(20));

        // Frame 1 (keyframe) establishes last_good = Some(1).
        for pkt in host.packetize_video(&mk_frame(1, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, t0).unwrap();
        }

        // Frame 2 lost; Frame 3 (P-frame without recovery_base) triggers 1st last_good RFI.
        for pkt in host.packetize_video(&mk_frame(3, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(25)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(25)),
            vec![RfiRequest { last_good_frame_id: Some(1) }]
        );

        // Throttled inside rtt (20ms): Frame 4 at +35ms must NOT emit another RFI.
        for pkt in host.packetize_video(&mk_frame(4, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(35)).unwrap();
        }
        assert!(drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(35)).is_empty());

        // Frame 5 at +46ms sends 2nd last_good RFI.
        for pkt in host.packetize_video(&mk_frame(5, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(46)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(46)),
            vec![RfiRequest { last_good_frame_id: Some(1) }]
        );

        // Frame 6 at +70ms: 2 last_good attempts already failed -> escalates to forced IDR (None).
        for pkt in host.packetize_video(&mk_frame(6, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(70)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(70)),
            vec![RfiRequest { last_good_frame_id: None }]
        );

        // Receiving a KEYFRAME clears rfi_started_at and rfi_last_good_attempts.
        for pkt in host.packetize_video(&mk_frame(7, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(90)).unwrap();
        }
        // Future loss (frame 8 dropped, frame 9 arrives) starts fresh with Some(7).
        for pkt in host.packetize_video(&mk_frame(9, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(110)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(110)),
            vec![RfiRequest { last_good_frame_id: Some(7) }]
        );
    }

    #[test]
    fn rfi_escalates_to_forced_idr_on_time_budget_and_resets_on_acknowledged_recovery() {
        let (mut host, mut client) = make_pair();
        let t0 = Instant::now();
        // rtt = 120ms -> idr_escalate_after = (120 * 2).clamp(180, 450) = 240ms.
        client.record_rtt(Duration::from_millis(120));

        for pkt in host.packetize_video(&mk_frame(1, KEYFRAME)).unwrap() {
            client.receive_at(&pkt, t0).unwrap();
        }
        // 1st RFI at t = 10ms with Some(1).
        for pkt in host.packetize_video(&mk_frame(3, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(10)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(10)),
            vec![RfiRequest { last_good_frame_id: Some(1) }]
        );

        // Only 1 attempt so far, but elapsed (250 - 10 = 240ms) >= 240ms -> must escalate to None!
        for pkt in host.packetize_video(&mk_frame(4, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(250)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(250)),
            vec![RfiRequest { last_good_frame_id: None }]
        );

        // acknowledged_recovery (recovery_base = Some(1)) clears pending RFI state too.
        for pkt in host
            .packetize_rfi_video(&mk_frame(5, 0), RfiRequest { last_good_frame_id: Some(1) })
            .unwrap()
        {
            client.receive_at(&pkt, t0 + Duration::from_millis(270)).unwrap();
        }
        assert!(drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(270)).is_empty());

        for pkt in host.packetize_video(&mk_frame(7, 0)).unwrap() {
            client.receive_at(&pkt, t0 + Duration::from_millis(400)).unwrap();
        }
        assert_eq!(
            drain_rfis(&mut client, &mut host, t0 + Duration::from_millis(400)),
            vec![RfiRequest { last_good_frame_id: Some(5) }]
        );
    }

    #[test]
    fn recovery_timing_tightens_5g_rfi_expire_while_preserving_20ms_floor() {
        let (_host, mut client) = make_pair();
        client.record_rtt(Duration::from_millis(20));
        let (first, retry, expire) = client.recovery_timing();
        assert_eq!((first, retry, expire), (NACK_DELAY, Duration::from_millis(20), Duration::from_millis(40)));

        client.record_rtt(Duration::from_millis(60));
        assert_eq!(client.recovery_timing().2, Duration::from_millis(75));

        client.record_rtt(Duration::from_millis(80));
        assert_eq!(client.recovery_timing().2, Duration::from_millis(100));
    }
}
