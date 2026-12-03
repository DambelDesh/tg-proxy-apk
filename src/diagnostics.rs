//! Bounded, process-local diagnostic events. No network I/O or periodic tasks.
use once_cell::sync::Lazy;
use parking_lot::Mutex;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

const LIMIT: usize = 256;
static EVENTS: Lazy<Mutex<VecDeque<String>>> = Lazy::new(|| Mutex::new(VecDeque::with_capacity(LIMIT)));
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

pub fn id() -> u64 { NEXT_ID.fetch_add(1, Ordering::Relaxed) }

pub fn event(message: String) {
    let line = format!("{:.3} {}", crate::config::now_unix_f64(), crate::config::censor_domains(&message));
    let mut events = EVENTS.lock();
    if events.len() >= LIMIT { events.pop_front(); }
    events.push_back(line);
}
pub fn snapshot() -> String {
    EVENTS.lock().iter().cloned().collect::<Vec<_>>().join("\n")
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
