//! Go's `keyedLimiter` over `golang.org/x/time/rate`: a token bucket per key
//! with a bounded number of keys, the same refill arithmetic and the same
//! eviction of full buckets.

use std::collections::HashMap;
use std::sync::Mutex;

struct Bucket {
    tokens: f64,
    /// Nanoseconds since the epoch of the last change; None before the first.
    last: Option<i128>,
}

pub struct KeyedLimiter {
    /// Tokens per second.
    limit: f64,
    burst: i64,
    max: usize,
    entries: Mutex<HashMap<String, Bucket>>,
}

impl Bucket {
    /// `advance`: the tokens at `t` without changing the bucket.
    fn advance(&self, limit: f64, burst: i64, t: i128) -> f64 {
        // time.Time.Sub saturates at the largest Duration; the zero time is
        // centuries before any `t`.
        let elapsed = match self.last {
            None => i64::MAX,
            Some(l) => (t - l.min(t)).min(i64::MAX as i128) as i64,
        };
        let delta = (elapsed as f64 / 1e9) * limit;
        (self.tokens + delta).min(burst as f64)
    }
}

impl KeyedLimiter {
    /// `newKeyedLimiter(every, burst, max)`.
    pub fn new(every_secs: f64, burst: i64, max: usize) -> Self {
        KeyedLimiter {
            limit: 1.0 / every_secs,
            burst,
            max,
            entries: Mutex::new(HashMap::new()),
        }
    }

    /// `allow(key, now)` with `now` in nanoseconds since the epoch.
    pub fn allow(&self, key: &str, now: i128) -> bool {
        let Ok(mut entries) = self.entries.lock() else {
            return false;
        };
        if !entries.contains_key(key) {
            if entries.len() >= self.max {
                let (limit, burst) = (self.limit, self.burst);
                entries.retain(|_, b| b.advance(limit, burst, now) < burst as f64);
                if entries.len() >= self.max {
                    return false;
                }
            }
            entries.insert(
                key.to_string(),
                Bucket {
                    tokens: self.burst as f64,
                    last: None,
                },
            );
        }
        let b = entries.get_mut(key).expect("bucket");
        // reserveN(now, 1, 0).
        let tokens = b.advance(self.limit, self.burst, now) - 1.0;
        let wait_ns = if tokens < 0.0 {
            let d = (-tokens / self.limit) * 1e9;
            if d > i64::MAX as f64 {
                i64::MAX
            } else {
                d as i64
            }
        } else {
            0
        };
        let ok = 1 <= self.burst && wait_ns <= 0;
        if ok {
            b.last = Some(now);
            b.tokens = tokens;
        }
        ok
    }

    pub fn reset(&self, key: &str) {
        if let Ok(mut e) = self.entries.lock() {
            e.remove(key);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::KeyedLimiter;

    #[test]
    fn bursts_then_refills() {
        let l = KeyedLimiter::new(60.0, 5, 10);
        let t = 1_000_000_000_000i128;
        for _ in 0..5 {
            assert!(l.allow("a", t));
        }
        assert!(!l.allow("a", t));
        assert!(l.allow("a", t + 60_000_000_000));
        assert!(l.allow("b", t));
    }
}
