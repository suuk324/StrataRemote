//! Order 10 ms Opus frames after RED recovery and before stateful decoding.
//! An empty output requests one frame of packet loss concealment (PLC).

use std::collections::BTreeMap;
use std::time::{Duration, Instant};

const MAX_WAIT: Duration = Duration::from_millis(16);
const MAX_PLC: u64 = 4;
const MAX_AHEAD: u64 = 64;

#[derive(Default)]
pub struct AudioReorderBuffer {
    last: Option<u64>,
    pending: BTreeMap<u64, (Instant, Vec<u8>)>,
}

impl AudioReorderBuffer {
    pub fn reset(&mut self) {
        self.last = None;
        self.pending.clear();
    }

    /// The oldest waiting packet sets the budget, regardless of sequence.
    pub fn deadline(&self) -> Option<Instant> {
        self.pending
            .values()
            .map(|(at, _)| *at)
            .min()
            .map(|at| at + MAX_WAIT)
    }

    pub fn push(&mut self, seq: u64, opus: Vec<u8>, now: Instant, mut emit: impl FnMut(&[u8])) {
        if opus.is_empty() {
            return;
        }
        self.drain(now, &mut emit);
        if let Some(prev) = self.last {
            if seq <= prev {
                return;
            }
            let missing = seq - prev - 1;
            if (1..=MAX_AHEAD).contains(&missing) {
                self.pending.entry(seq).or_insert((now, opus));
                return;
            }
            if missing > MAX_AHEAD {
                // A discontinuity is not a queue of hundreds of PLC frames.
                self.pending.clear();
            }
        }
        self.last = Some(seq);
        emit(&opus);
        self.drain(now, &mut emit);
    }

    pub fn flush_timeout(&mut self, now: Instant, mut emit: impl FnMut(&[u8])) {
        self.drain(now, &mut emit);
    }

    fn drain(&mut self, now: Instant, emit: &mut impl FnMut(&[u8])) {
        while let Some((&seq, _)) = self.pending.first_key_value() {
            let last = self.last.expect("queued audio has an anchor");
            let missing = seq - last - 1;
            if missing > 0 {
                if self.deadline().is_some_and(|due| now < due) {
                    break;
                }
                for _ in 0..missing.min(MAX_PLC) {
                    emit(&[]);
                }
            }
            let (_, (_, opus)) = self.pending.pop_first().unwrap();
            self.last = Some(seq);
            emit(&opus);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ordered_audio_is_immediate_and_long_breaks_skip_stale_packets() {
        let mut buf = AudioReorderBuffer::default();
        let t = Instant::now();
        let mut out = Vec::new();
        for id in [1, 2, 5, 5, 101, 4, 102] {
            buf.push(id, vec![id as u8], t, |v| out.push(v.to_vec()));
        }
        assert_eq!(out, [vec![1], vec![2], vec![101], vec![102]]);
        assert_eq!(buf.deadline(), None);
        buf.push(104, vec![104], t, |_| panic!("must defer"));
        buf.reset();
        buf.flush_timeout(t + MAX_WAIT, |_| panic!("stale audio"));
        buf.push(1, vec![1], t, |v| out.push(v.to_vec()));
        assert_eq!(out.len(), 5);
    }

    #[test]
    fn gaps_keep_independent_deadlines_and_max_sequence_is_delivered_once() {
        let t = Instant::now();
        let mut buf = AudioReorderBuffer::default();
        let mut out = Vec::new();
        for (id, when) in [(1, t), (3, t), (5, t + Duration::from_millis(8))] {
            buf.push(id, vec![id as u8], when, |v| out.push(v.to_vec()));
        }
        buf.flush_timeout(t + MAX_WAIT, |v| out.push(v.to_vec()));
        assert_eq!(out, [vec![1], vec![], vec![3]]);
        assert_eq!(buf.deadline(), Some(t + Duration::from_millis(24)));
        buf.push(4, vec![4], t + Duration::from_millis(17), |v| {
            out.push(v.to_vec())
        });
        assert_eq!(&out[3..], &[vec![4], vec![5]]);
        buf.push(u64::MAX, vec![9], t + MAX_WAIT * 2, |v| {
            out.push(v.to_vec())
        });
        buf.push(u64::MAX, vec![9], t + MAX_WAIT * 2, |_| panic!("duplicate"));
        assert_eq!(buf.deadline(), None);
    }
}
