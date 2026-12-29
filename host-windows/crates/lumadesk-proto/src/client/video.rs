//! Reassemble and order encoded frames before they reach the platform decoder.

use std::collections::HashMap;
use std::time::{Duration, Instant};

use crate::fec::decode_missing_data;
use crate::media::{VideoCodecId, VideoShard};
use crate::MAX_VIDEO_SHARD_PAYLOAD;

const MAX_BUFFERED_FRAMES: usize = 12;
const MAX_FRAME_BYTES: usize = 3 * 1024 * 1024;
const REORDER_WINDOW: Duration = Duration::from_millis(55);
const ASSEMBLY_TIMEOUT: Duration = REORDER_WINDOW.saturating_mul(2);

#[derive(Debug)]
pub struct EncodedFrame {
    pub id: u32,
    pub timestamp_us: u64,
    pub codec: VideoCodecId,
    pub keyframe: bool,
    pub data: Vec<u8>,
}

struct PartialFrame {
    first_at: Instant,
    timestamp_us: u64,
    codec: VideoCodecId,
    keyframe: bool,
    data_count: usize,
    frame_bytes: usize,
    shard_bytes: usize,
    received: usize,
    shards: Vec<Option<Vec<u8>>>,
}

#[derive(Default)]
pub struct VideoReceiver {
    pending: HashMap<u32, PartialFrame>,
    ready: HashMap<u32, (Instant, EncodedFrame)>,
    last_frame: Option<u32>,
    synchronized: bool,
}

impl VideoReceiver {
    pub fn needs_keyframe(&self) -> bool {
        !self.synchronized
    }

    pub fn reset_decoder(&mut self) {
        self.synchronized = false;
        self.pending.clear();
        self.ready.clear();
    }

    pub fn start_format(&mut self, first_video_frame_id: u32) {
        self.reset_decoder();
        self.last_frame = Some(first_video_frame_id.wrapping_sub(1));
    }

    // This must also run on a poll without new video. Otherwise an incomplete
    // last update to a static desktop never causes a keyframe request.
    fn expire_incomplete(&mut self, now: Instant) {
        let before = self.pending.len();
        self.pending
            .retain(|_, frame| now.saturating_duration_since(frame.first_at) < ASSEMBLY_TIMEOUT);
        if self.pending.len() != before {
            self.synchronized = false;
        }
    }

    pub fn push(&mut self, shard: VideoShard, now: Instant) {
        let id = shard.frame_id;
        if self.last_frame.is_some_and(|last| !comes_after(id, last))
            || self.ready.contains_key(&id)
        {
            return;
        }
        let data_count = usize::from(shard.data_shards);
        let total = data_count + usize::from(shard.parity_shards);
        let index = usize::from(shard.shard_index);
        let frame_bytes = shard.frame_byte_len as usize;
        // Older hosts packetize using 1144-byte shards.
        let supported_data_count = data_count == frame_bytes.div_ceil(MAX_VIDEO_SHARD_PAYLOAD)
            || data_count == frame_bytes.div_ceil(1144);
        if frame_bytes == 0
            || frame_bytes > MAX_FRAME_BYTES
            || !supported_data_count
            || shard.parity_shards > 255
            || index >= total
            || shard.is_parity() != (index >= data_count)
            || shard.data.len() != frame_bytes.div_ceil(data_count)
        {
            return;
        }
        self.expire_incomplete(now);
        let keyframe = shard.is_keyframe();
        if !self.pending.contains_key(&id) && self.pending.len() >= MAX_BUFFERED_FRAMES {
            if !keyframe {
                return;
            }
            // A burst of incomplete P frames must not block the recovery frame.
            let oldest = self
                .pending
                .iter()
                .min_by_key(|(_, f)| (f.keyframe, f.first_at))
                .map(|(&id, _)| id)
                .unwrap();
            self.pending.remove(&oldest);
            self.synchronized = false;
        }
        let frame = self.pending.entry(id).or_insert_with(|| PartialFrame {
            first_at: now,
            timestamp_us: shard.timestamp_us,
            codec: shard.codec,
            keyframe,
            data_count,
            frame_bytes,
            shard_bytes: shard.data.len(),
            received: 0,
            shards: vec![None; total],
        });
        if frame.timestamp_us != shard.timestamp_us
            || frame.codec != shard.codec
            || frame.keyframe != keyframe
            || frame.data_count != data_count
            || frame.frame_bytes != frame_bytes
            || frame.shard_bytes != shard.data.len()
            || frame.shards.len() != total
            || frame.shards[index].is_some()
        {
            return;
        }
        frame.shards[index] = Some(shard.data);
        frame.received += 1;
        if frame.received < data_count {
            return;
        }
        if decode_missing_data(&mut frame.shards, data_count, total - data_count).is_err() {
            return;
        }
        let frame = self.pending.remove(&id).unwrap();
        if self.ready.len() >= MAX_BUFFERED_FRAMES {
            if !keyframe {
                return;
            }
            let oldest = self
                .ready
                .iter()
                .min_by_key(|(_, (at, f))| (f.keyframe, *at))
                .map(|(&id, _)| id)
                .unwrap();
            self.ready.remove(&oldest);
        }
        let mut data = Vec::with_capacity(frame_bytes);
        for bytes in frame.shards.into_iter().take(data_count).flatten() {
            data.extend_from_slice(&bytes[..bytes.len().min(frame_bytes - data.len())]);
        }
        let ready = EncodedFrame {
            id,
            timestamp_us: frame.timestamp_us,
            codec: frame.codec,
            keyframe,
            data,
        };
        self.ready.insert(id, (frame.first_at, ready));
    }

    pub fn drain(&mut self, now: Instant) -> Vec<EncodedFrame> {
        self.expire_incomplete(now);
        let mut output = Vec::new();
        loop {
            if self.synchronized {
                let next = self
                    .last_frame
                    .expect("synchronized video has a frame")
                    .wrapping_add(1);
                if !self.ready.contains_key(&next) {
                    if !self
                        .ready
                        .values()
                        .any(|(at, _)| now.duration_since(*at) >= REORDER_WINDOW)
                        && self.ready.len() < MAX_BUFFERED_FRAMES
                    {
                        break;
                    }
                    self.synchronized = false;
                }
            }
            let frame_id = if self.synchronized {
                self.last_frame.unwrap().wrapping_add(1)
            } else {
                // Small P frames can finish before the larger IDR they depend
                // on. Keep them briefly, but only a keyframe can restart output.
                self.ready.retain(|_, (at, frame)| {
                    frame.keyframe || now.saturating_duration_since(*at) < ASSEMBLY_TIMEOUT
                });
                let Some((&id, _)) = self
                    .ready
                    .iter()
                    .filter(|(_, (_, frame))| frame.keyframe)
                    .min_by_key(|(_, (at, _))| *at)
                else {
                    break;
                };
                id
            };
            let (_, frame) = self.ready.remove(&frame_id).unwrap();
            self.synchronized = true;
            self.last_frame = Some(frame_id);
            self.ready.retain(|&id, _| comes_after(id, frame_id));
            self.pending.retain(|&id, _| comes_after(id, frame_id));
            output.push(frame);
        }
        output
    }
}

fn comes_after(frame: u32, reference: u32) -> bool {
    let distance = frame.wrapping_sub(reference);
    distance != 0 && distance < (1 << 31)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::media::packetize_video_frame;

    fn submit(receiver: &mut VideoReceiver, id: u32, keyframe: bool, now: Instant, lose_one: bool) {
        let frame = vec![id as u8; 2200];
        let shards = packetize_video_frame(
            id,
            u64::from(id),
            VideoCodecId::H264,
            keyframe,
            0,
            &frame,
            true,
            0.0,
        )
        .unwrap();
        for shard in shards.into_iter().rev() {
            if shard.shard_index != 0 || !lose_one {
                receiver.push(shard, now);
            }
        }
    }

    #[test]
    fn recovers_a_missing_video_shard_and_orders_adjacent_frames() {
        let mut receiver = VideoReceiver::default();
        let now = Instant::now();
        submit(&mut receiver, 1, true, now, true);
        let first = receiver.drain(now).pop().unwrap();
        assert_eq!(first.data, vec![1; 2200]);
        submit(&mut receiver, 3, false, now, false);
        assert!(receiver.drain(now).is_empty());
        submit(&mut receiver, 2, false, now, false);
        assert_eq!(
            receiver
                .drain(now)
                .iter()
                .map(|frame| frame.id)
                .collect::<Vec<_>>(),
            [2, 3]
        );
    }

    #[test]
    fn skips_predictive_frames_after_loss_and_resumes_at_a_keyframe() {
        let mut receiver = VideoReceiver::default();
        let now = Instant::now();
        submit(&mut receiver, u32::MAX, true, now, false);
        assert_eq!(receiver.drain(now)[0].id, u32::MAX);
        submit(&mut receiver, 0, false, now, false);
        assert_eq!(receiver.drain(now)[0].id, 0);
        submit(&mut receiver, 2, false, now, false);
        let late = now + REORDER_WINDOW;
        assert!(receiver.drain(late).is_empty());
        assert!(receiver.needs_keyframe());
        submit(&mut receiver, 3, true, late, false);
        assert_eq!(receiver.drain(late)[0].id, 3);
        assert!(!receiver.needs_keyframe());
    }

    fn split_frame(id: u32, keyframe: bool) -> Vec<VideoShard> {
        packetize_video_frame(
            id,
            u64::from(id),
            VideoCodecId::H264,
            keyframe,
            0,
            &[7; 2200],
            false,
            0.0,
        )
        .unwrap()
    }

    #[test]
    fn silent_incomplete_tail_requests_a_keyframe_but_a_static_picture_does_not() {
        let mut rx = VideoReceiver::default();
        let now = Instant::now();
        submit(&mut rx, 1, true, now, false);
        assert_eq!(rx.drain(now).len(), 1);
        let later = now + Duration::from_secs(3600);
        assert!(rx.drain(later).is_empty());
        assert!(!rx.needs_keyframe());
        rx.push(split_frame(2, false).remove(0), later);
        assert!(rx.drain(later + REORDER_WINDOW).is_empty());
        assert!(!rx.needs_keyframe());
        let expired = later + REORDER_WINDOW * 2;
        assert!(rx.drain(expired).is_empty());
        assert!(
            rx.needs_keyframe(),
            "a final partial frame must not stall indefinitely"
        );
        assert!(rx.pending.is_empty());
        submit(&mut rx, 3, true, expired, false);
        assert_eq!(rx.drain(expired)[0].id, 3);
        assert!(!rx.needs_keyframe());
    }

    #[test]
    fn last_fragment_just_before_expiry_preserves_sync() {
        let mut rx = VideoReceiver::default();
        let now = Instant::now();
        submit(&mut rx, 0, true, now, false);
        rx.drain(now);
        let mut parts = split_frame(1, false);
        rx.push(parts.pop().unwrap(), now);
        let before = now + REORDER_WINDOW * 2 - Duration::from_micros(1);
        assert!(rx.drain(before).is_empty());
        rx.push(parts.pop().unwrap(), before);
        assert_eq!(rx.drain(before)[0].data, vec![7; 2200]);
        rx.drain(now + Duration::from_secs(1));
        assert!(!rx.needs_keyframe());
    }

    #[test]
    fn early_prediction_survives_a_late_keyframe_across_id_wrap() {
        let mut rx = VideoReceiver::default();
        let now = Instant::now();
        rx.start_format(u32::MAX);
        let mut key = split_frame(u32::MAX, true);
        rx.push(key.pop().unwrap(), now);
        submit(&mut rx, 0, false, now, false);
        assert!(rx.drain(now).is_empty());
        let later = now + Duration::from_millis(20);
        rx.push(key.pop().unwrap(), later);
        let ids: Vec<_> = rx.drain(later).iter().map(|frame| frame.id).collect();
        assert_eq!(ids, [u32::MAX, 0]);
    }

    #[test]
    fn full_queues_admit_a_recovery_keyframe_and_old_predictions_expire() {
        let mut rx = VideoReceiver::default();
        let now = Instant::now();
        for id in 1..=MAX_BUFFERED_FRAMES as u32 {
            rx.push(split_frame(id, false).remove(0), now);
        }
        submit(&mut rx, 13, true, now, false);
        assert_eq!(rx.drain(now).first().map(|f| f.id), Some(13));
        rx.reset_decoder();
        for id in 14..=30 {
            submit(&mut rx, id, false, now, false);
            assert!(rx.drain(now).is_empty());
            assert!(rx.ready.len() <= MAX_BUFFERED_FRAMES);
        }
        submit(&mut rx, 31, true, now, false);
        assert_eq!(rx.drain(now)[0].id, 31);
        rx.reset_decoder();
        submit(&mut rx, 33, false, now, false);
        rx.drain(now + Duration::from_secs(1));
        assert!(rx.ready.is_empty());
    }
}
