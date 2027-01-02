//! V5 carries one Annex-B access unit per picture. Validate the envelope
//! after packet repair, before any native decoder can consume its references.
//! This deliberately does not parse compressed slice data.

use super::session::{
    ReliableStream, Session, VideoFrame, VideoMetadata, FULL_RANGE, HDR10, KEYFRAME, YUV444,
};
use lumadesk_proto::media::VideoCodecId;
use std::time::{Duration, Instant};

const MAX_BYTES: usize = 8 * 1024 * 1024;
const MAX_PARAMETER: usize = 64 * 1024;
const MAX_UNITS: usize = 512;
const REQUEST_INTERVAL: Duration = Duration::from_millis(650);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Picture {
    None,
    Delta,
    Sync,
}

#[derive(Debug)]
pub struct AccessUnit<'a> {
    pub picture: Picture,
    parameters: [Option<&'a [u8]>; 3],
}

impl AccessUnit<'_> {
    pub fn has_headers(&self) -> bool {
        self.parameters[1].is_some()
    }
    pub fn independent(&self) -> bool {
        self.picture == Picture::Sync && self.has_headers()
    }

    fn headers(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for n in self.parameters.iter().flatten() {
            out.extend_from_slice(&[0, 0, 0, 1]);
            out.extend_from_slice(n);
        }
        out
    }
}

fn start(data: &[u8], from: usize) -> Option<(usize, usize)> {
    // Search for the last byte of the prefix. Escaped 00 00 03 01 is payload.
    let mut i = from + 2;
    while i < data.len() {
        if data[i] == 1 && data[i - 1] == 0 && data[i - 2] == 0 {
            let four = i >= from + 3 && data[i - 3] == 0;
            return Some((i - if four { 3 } else { 2 }, i + 1));
        }
        i += 1;
    }
    None
}

/// No allocation or slicing past a truncated NAL, including at the final prefix.
/// A partial replacement must not be combined with the preceding configuration.
pub fn inspect(codec: VideoCodecId, data: &[u8]) -> Option<AccessUnit<'_>> {
    if data.len() > MAX_BYTES {
        return None;
    }
    let hevc = codec == VideoCodecId::Hevc;
    let (prefix, mut cursor) = start(data, 0)?;
    if data[..prefix].iter().any(|&x| x != 0) {
        return None;
    }
    let mut result = AccessUnit {
        picture: Picture::None,
        parameters: [None; 3],
    };
    let mut count = 0;
    loop {
        count += 1;
        if count > MAX_UNITS {
            return None;
        }
        let next = start(data, cursor);
        let n = &data[cursor..next.map_or(data.len(), |p| p.0)];
        if n.len() < if hevc { 3 } else { 2 } {
            return None;
        }
        if n[0] & 0x80 != 0 || (hevc && n[1] & 7 == 0) {
            return None;
        }
        let kind = if hevc { n[0] >> 1 & 63 } else { n[0] & 31 };
        let parameter = match (hevc, kind) {
            (true, 32..=34) => Some(usize::from(kind - 32)),
            (false, 7..=8) => Some(usize::from(kind - 6)),
            _ => None,
        };
        if let Some(index) = parameter {
            if n.len() > MAX_PARAMETER
                || result.picture != Picture::None
                || result.parameters[index].is_some_and(|prior| prior != n)
            {
                return None;
            }
            result.parameters[index] = Some(n);
        } else if matches!((hevc, kind), (true, 0..=31) | (false, 1..=5)) {
            let picture = if matches!((hevc, kind), (true, 16..=21) | (false, 5)) {
                Picture::Sync
            } else {
                Picture::Delta
            };
            if result.picture != Picture::None && result.picture != picture {
                return None;
            }
            result.picture = picture;
        }
        match next {
            Some((_, at)) => cursor = at,
            None => break,
        }
    }
    let headers = &result.parameters[usize::from(!hevc)..];
    if headers.iter().any(Option::is_some) {
        if headers.iter().any(Option::is_none) {
            return None;
        }
    } else if result.picture == Picture::None {
        return None;
    }
    Some(result)
}

fn same_format(a: VideoMetadata, b: VideoMetadata) -> bool {
    a.codec == b.codec
        && a.width == b.width
        && a.height == b.height
        && (a.flags ^ b.flags) & (HDR10 | FULL_RANGE | YUV444) == 0
}

/// Per controller stream. The transport owns loss/FEC/RFI and reference ordering.
/// A completed payload can still be unusable. Quarantine it and all dependent
/// pictures until a verified sync picture and its configuration arrive.
#[derive(Default)]
pub struct VideoIngress {
    active: Option<VideoMetadata>,
    headers: Vec<u8>,
    pending: Option<(VideoMetadata, Vec<u8>)>,
    requested: Option<Instant>,
}

impl VideoIngress {
    fn admit(&mut self, mut frame: VideoFrame) -> Result<Option<VideoFrame>, ()> {
        let meta = frame.metadata;
        let unit = inspect(meta.codec, &frame.bytes).ok_or(())?;
        if unit.picture == Picture::None {
            self.active = None;
            self.pending = Some((meta, unit.headers()));
            return Ok(None);
        }
        let same = self.active.is_some_and(|prior| same_format(prior, meta));
        if unit.picture == Picture::Delta {
            if !same
                || meta.flags & KEYFRAME != 0
                || (unit.has_headers() && unit.headers() != self.headers)
            {
                return Err(());
            }
        } else {
            if unit.has_headers() {
                self.headers = unit.headers();
                self.pending = None;
            } else if let Some((prior, mut prefix)) = self.pending.take() {
                if !same_format(prior, meta) || prefix.len() + frame.bytes.len() > MAX_BYTES {
                    return Err(());
                }
                self.headers.clone_from(&prefix);
                prefix.extend_from_slice(&frame.bytes);
                frame.bytes = prefix;
            } else if !same {
                return Err(());
            }
            frame.metadata.flags |= KEYFRAME;
        }
        self.active = Some(meta);
        Ok(Some(frame))
    }

    fn process(&mut self, frame: VideoFrame, now: Instant) -> (Option<VideoFrame>, bool) {
        match self.admit(frame) {
            Ok(frame) => (frame, false),
            Err(()) => {
                self.active = None;
                self.pending = None;
                self.headers.clear();
                let ask = self
                    .requested
                    .is_none_or(|at| now.saturating_duration_since(at) >= REQUEST_INTERVAL);
                if ask {
                    self.requested = Some(now);
                }
                (None, ask)
            }
        }
    }

    pub fn receive(
        &mut self,
        session: &mut Session,
        frame: VideoFrame,
        now: Instant,
    ) -> Option<VideoFrame> {
        let (frame, request) = self.process(frame, now);
        if request {
            session.queue_reliable(ReliableStream::Control, br#"{"type":"keyframe"}"#);
        }
        frame
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use VideoCodecId::{Hevc, H264};

    fn bytes(hex: &str) -> Vec<u8> {
        (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
            .collect()
    }

    fn frame(hex: &str, flags: u8) -> VideoFrame {
        VideoFrame {
            metadata: VideoMetadata {
                frame_id: 1,
                pts_us: 0,
                codec: H264,
                flags,
                width: 1280,
                height: 720,
            },
            bytes: bytes(hex),
        }
    }
    const CSD: &str = "00000167010000016802";
    const SYNC: &str = "000001670100000168020000016503";
    const BARE: &str = "0000016503";
    const P: &str = "0000014104";

    #[test]
    fn shared_access_unit_vectors() {
        let mut seen = std::collections::HashSet::new();
        for row in include_str!("../../../../../protocol/video_access_units.tsv")
            .lines()
            .filter(|l| !l.starts_with('#') && !l.is_empty())
        {
            let cols: Vec<_> = row.split('\t').collect();
            assert_eq!(cols.len(), 4);
            assert!(seen.insert(cols[0]));
            let codec = match cols[1] {
                "h264" => H264,
                "hevc" => Hevc,
                _ => panic!("unknown codec"),
            };
            let data = bytes(cols[3]);
            let kind = match inspect(codec, &data).map(|a| (a.picture, a.has_headers())) {
                Some((Picture::Sync, true)) => "sync_headers",
                Some((Picture::Sync, false)) => "sync",
                Some((Picture::Delta, true)) => "delta_headers",
                Some((Picture::Delta, false)) => "delta",
                Some((Picture::None, true)) => "headers",
                _ => "invalid",
            };
            assert_eq!(kind, cols[2], "{}", cols[0]);
        }
        assert_eq!(seen.len(), 32);
    }

    #[test]
    fn damaged_key_is_quarantined_without_a_request_storm() {
        let mut gate = VideoIngress::default();
        let at = Instant::now();
        assert!(gate.process(frame(SYNC, 0), at).0.unwrap().metadata.flags & KEYFRAME != 0);
        assert!(gate.process(frame(P, 0), at).0.is_some());
        assert!(gate.process(frame(P, KEYFRAME), at).1);
        for i in 1..650 {
            let (out, ask) = gate.process(
                frame(if i % 2 == 0 { P } else { BARE }, 0),
                at + Duration::from_millis(i),
            );
            assert!(out.is_none() && !ask);
        }
        assert!(gate.process(frame(P, 0), at + REQUEST_INTERVAL).1);
        assert!(gate
            .process(frame(SYNC, KEYFRAME), at + REQUEST_INTERVAL)
            .0
            .is_some());
        assert!(gate.process(frame(P, 0), at + REQUEST_INTERVAL).0.is_some());
    }

    #[test]
    fn split_headers_are_bound_to_one_exact_format() {
        let mut gate = VideoIngress::default();
        let now = Instant::now();
        let (out, ask) = gate.process(frame(CSD, 0), now);
        assert!(out.is_none() && !ask);
        let full = gate.process(frame(BARE, KEYFRAME), now).0.unwrap();
        assert!(inspect(H264, &full.bytes).unwrap().independent());
        assert!(gate.process(frame(BARE, 0), now).0.is_some());
        assert!(gate.process(frame(BARE, FULL_RANGE), now).0.is_none());
        gate.process(frame(CSD, 0), now);
        let mut resized = frame(BARE, KEYFRAME);
        resized.metadata.height = 540;
        assert!(gate.process(resized, now).0.is_none());
        assert!(gate.process(frame(BARE, KEYFRAME), now).0.is_none());
    }

    #[test]
    fn parameters_must_not_change_on_a_predicted_picture() {
        let mut gate = VideoIngress::default();
        let now = Instant::now();
        assert!(gate.process(frame(SYNC, 0), now).0.is_some());
        assert!(gate
            .process(frame("000001670100000168020000014109", 0), now)
            .0
            .is_some());
        assert!(gate
            .process(frame("000001670300000168040000014109", 0), now)
            .0
            .is_none());
        assert!(gate.process(frame(P, 0), now).0.is_none());
        assert!(gate.process(frame(SYNC, 0), now).0.is_some());
    }

    #[test]
    fn input_and_header_limits_apply_before_caching() {
        assert!(inspect(H264, &[0, 0, 1, 0x65, 1].repeat(MAX_UNITS + 1)).is_none());
        assert!(inspect(H264, &vec![1; MAX_BYTES + 1]).is_none());
        let mut huge = vec![0, 0, 1, 0x67];
        huge.extend(vec![1; MAX_PARAMETER]);
        huge.extend(bytes("0000016802"));
        assert!(inspect(H264, &huge).is_none());
    }
}
