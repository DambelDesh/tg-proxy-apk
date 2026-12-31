//! Bounded, process-local diagnostic events. No network I/O or periodic tasks.
use once_cell::sync::Lazy;
use parking_lot::Mutex;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

const LIMIT: usize = 256;
static EVENTS: Lazy<Mutex<VecDeque<String>>> = Lazy::new(|| Mutex::new(VecDeque::with_capacity(LIMIT)));
static NEXT_ID: AtomicU64 = AtomicU64::new(1);
const HANDSHAKE_REPORT_INTERVAL: Duration = Duration::from_secs(60);

#[derive(Default)]
struct HandshakeCounter {
    total: u64,
    pending: u64,
    last_summary: Option<Instant>,
}

impl HandshakeCounter {
    fn record(&mut self, now: Instant) -> Option<(u64, u64)> {
        self.total = self.total.saturating_add(1);
        self.pending = self.pending.saturating_add(1);
        if self.last_summary.is_none_or(|last| now.saturating_duration_since(last) >= HANDSHAKE_REPORT_INTERVAL) {
            self.last_summary = Some(now);
            let count = std::mem::take(&mut self.pending);
            Some((count, self.total))
        } else {
            None
        }
    }
}

static HANDSHAKES: Lazy<Mutex<HandshakeCounter>> = Lazy::new(|| Mutex::new(HandshakeCounter::default()));

/// Aggregate rejects without retaining handshake bytes, secrets or ephemeral client ports.
pub fn bad_handshake() -> Option<String> {
    let (count, total) = HANDSHAKES.lock().record(Instant::now())?;
    let summary = format!("bad handshake (wrong secret or proto): {} rejected since last summary; process_total={}", count, total);
    event(summary.clone());
    Some(summary)
}


pub fn id() -> u64 { NEXT_ID.fetch_add(1, Ordering::Relaxed) }

pub fn event(message: String) {
    let line = format!("{:.3} {}", crate::config::now_unix_f64(), crate::config::censor_domains(&message));
    let mut events = EVENTS.lock();
    if events.len() >= LIMIT { events.pop_front(); }
    events.push_back(line);
}
pub fn snapshot() -> String {
    let (total, pending) = {
        let counts = HANDSHAKES.lock();
        (counts.total, counts.pending)
    };
    let events = EVENTS.lock().iter().cloned().collect::<Vec<_>>().join("\n");
    format!("handshake_rejected_process_total={} pending_since_summary={}\n{}", total, pending, events)
}

/// Records the last in-flight stage even if an enclosing deadline cancels the future.
pub struct Stage<'a> {
    domain: &'a str,
    secure: bool,
    name: &'static str,
    started: Instant,
    completed: bool,
}
impl<'a> Stage<'a> {
    pub fn new(domain: &'a str, secure: bool, name: &'static str) -> Self {
        Self { domain, secure, name, started: Instant::now(), completed: false }
    }
    pub fn finish(&mut self, outcome: &str) {
        self.completed = true;
        event(format!("stage route={} tls={} phase={} outcome={} ms={}", self.domain, self.secure, self.name, outcome, self.started.elapsed().as_millis()));
    }
}
impl Drop for Stage<'_> {
    fn drop(&mut self) {
        if !self.completed {
            self.finish("interrupted_or_deadline");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handshake_summaries_do_not_drop_counts() {
        let mut counter = HandshakeCounter::default();
        let now = Instant::now();
        assert_eq!(counter.record(now), Some((1, 1)));
        for _ in 0..47 {
            assert_eq!(counter.record(now + Duration::from_secs(1)), None);
        }
        assert_eq!(counter.pending, 47);
        assert_eq!(counter.record(now + Duration::from_secs(60)), Some((48, 49)));
        assert_eq!(counter.pending, 0);
        assert_eq!(counter.total, 49);
    }
}
