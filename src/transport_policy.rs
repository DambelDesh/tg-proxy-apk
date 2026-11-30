//! CF WebSocket retry policy, adapted from Flowseal v1.12.0 (MIT).
//! No network I/O: deterministic decisions can be tested independently.
use std::collections::HashMap;
use std::time::{Duration, Instant};

pub const ATTEMPT_TIMEOUTS: [u64; 5] = [3, 3, 5, 5, 10];
const COOLDOWN: Duration = Duration::from_secs(30);

#[derive(Default)]
pub struct TransportPolicy {
    tls_ok: u64,
    plain_ok: u64,
    until: HashMap<(String, bool), Instant>,
    latency: HashMap<String, u64>,
}

impl TransportPolicy {
    pub fn route_score(&self, domain: &str) -> u64 { self.latency.get(domain).copied().unwrap_or(1000) }
    pub fn record_latency(&mut self, domain: &str, duration: Duration) {
        let ms = duration.as_millis().min(30_000) as u64;
        let old = self.latency.entry(domain.to_owned()).or_insert(ms);
        *old = (*old * 3 + ms) / 4;
    }
    pub fn prefers_tls(&self) -> bool { self.tls_ok >= self.plain_ok }

    pub fn available(&self, domain: &str, tls: bool, now: Instant) -> bool {
        self.until.get(&(domain.to_owned(), tls)).map_or(true, |t| *t <= now)
    }

    pub fn mode(&self, domain: &str, preferred: bool, plain_only: bool, now: Instant) -> Option<bool> {
        let first = preferred && !plain_only;
        if self.available(domain, first, now) { Some(first) }
        else if !plain_only && self.available(domain, !first, now) { Some(!first) }
        else { None }
    }

    pub fn timeout(&mut self, domain: &str, tls: bool, now: Instant) {
        self.until.retain(|_, t| *t > now);
        self.until.insert((domain.to_owned(), tls), now + COOLDOWN);
    }

    pub fn success(&mut self, domain: &str, tls: bool) {
        self.until.remove(&(domain.to_owned(), tls));
        if tls { self.tls_ok = self.tls_ok.saturating_add(1); }
        else { self.plain_ok = self.plain_ok.saturating_add(1); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn route_latency_smoothed() {
        let mut p = TransportPolicy::default();
        p.record_latency("a.test", Duration::from_millis(100));
        p.record_latency("a.test", Duration::from_millis(300));
        assert_eq!(p.route_score("a.test"), 150);
        assert_eq!(p.route_score("unknown"), 1000);
    }
    #[test]
    fn initially_tls_and_learns_from_successes() {
        let mut p = TransportPolicy::default();
        let t = Instant::now();
        assert_eq!(p.mode("example.test", p.prefers_tls(), false, t), Some(true));
        p.success("example.test", false);
        assert!(!p.prefers_tls());
        p.success("example.test", true);
        assert!(p.prefers_tls());
    }
    #[test]
    fn timeout_is_per_transport_and_expires() {
        let mut p = TransportPolicy::default();
        let t = Instant::now();
        p.timeout("a.test", true, t);
        assert_eq!(p.mode("a.test", true, false, t), Some(false));
        assert_eq!(p.mode("b.test", true, false, t), Some(true));
        p.timeout("a.test", false, t);
        assert_eq!(p.mode("a.test", true, false, t), None);
        assert_eq!(p.mode("a.test", true, false, t + COOLDOWN), Some(true));
    }
    #[test]
    fn plain_only_never_uses_tls() {
        let mut p = TransportPolicy::default();
        let t = Instant::now();
        assert_eq!(p.mode("a.test", true, true, t), Some(false));
        p.timeout("a.test", false, t);
        assert_eq!(p.mode("a.test", true, true, t), None);
    }
    #[test]
    fn success_clears_cooldown() {
        let mut p = TransportPolicy::default();
        let t = Instant::now();
        p.timeout("a.test", true, t);
        p.success("a.test", true);
        assert!(p.available("a.test", true, t));
    }
}
