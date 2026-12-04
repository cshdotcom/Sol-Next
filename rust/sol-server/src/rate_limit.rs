//! Thread-safe bounded-memory token-bucket rate limiter keyed by IP and account identifier.
//!
//! Periodically evicts stale entries and enforces a hard `max_entries` cap so
//! randomized-IP floods cannot exhaust server memory.

use axum::extract::{ConnectInfo, FromRequestParts};
use axum::http::HeaderMap;
use axum::http::request::Parts;
use std::collections::HashMap;
use std::convert::Infallible;
use std::net::SocketAddr;
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// Optional peer `SocketAddr` extractor that succeeds both under real
/// `into_make_service_with_connect_info::<SocketAddr>()` and in `oneshot` tests.
#[derive(Debug, Clone, Copy)]
pub struct MaybeConnectInfo(pub Option<SocketAddr>);

impl<S: Send + Sync> FromRequestParts<S> for MaybeConnectInfo {
    type Rejection = Infallible;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        let addr = parts
            .extensions
            .get::<ConnectInfo<SocketAddr>>()
            .map(|ci| ci.0);
        Ok(Self(addr))
    }
}

#[derive(Debug, Clone)]
struct Bucket {
    tokens: f64,
    last_refill: Instant,
    last_seen: Instant,
}

#[derive(Debug)]
struct LimiterInner {
    buckets: HashMap<String, Bucket>,
    last_sweep: Instant,
}

#[derive(Debug)]
pub struct RateLimiter {
    inner: Mutex<LimiterInner>,
    max_entries: usize,
    stale_ttl: Duration,
    sweep_interval: Duration,
}

impl RateLimiter {
    pub fn new(max_entries: usize, stale_ttl: Duration, sweep_interval: Duration) -> Self {
        Self {
            inner: Mutex::new(LimiterInner {
                buckets: HashMap::new(),
                last_sweep: Instant::now(),
            }),
            max_entries: max_entries.max(64),
            stale_ttl,
            sweep_interval,
        }
    }

    pub fn default_production() -> Self {
        Self::new(
            50_000,
            Duration::from_secs(600),
            Duration::from_secs(60),
        )
    }

    /// Attempts to consume 1 token for `(namespace, key)`.
    /// Returns `Ok(())` if allowed, or `Err(retry_after_secs)` if rate-limited.
    ///
    /// Existing-key lookups are strictly O(1) with zero map scans. Eviction only
    /// runs when inserting a new key into a map at capacity (or during periodic
    /// new-key sweeps).
    pub fn check_and_consume(
        &self,
        namespace: &str,
        key: &str,
        capacity: f64,
        refill_per_sec: f64,
    ) -> Result<(), u64> {
        let now = Instant::now();
        let cap = capacity.max(1.0);
        let rate = refill_per_sec.max(1e-5);
        let full_key = format!("{namespace}:{key}");

        let mut guard = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        // Fast O(1) path for existing keys — NEVER runs O(N) retain scans!
        if let Some(bucket) = guard.buckets.get_mut(&full_key) {
            let elapsed = now.duration_since(bucket.last_refill).as_secs_f64();
            bucket.tokens = (bucket.tokens + elapsed * rate).min(cap);
            bucket.last_refill = now;
            bucket.last_seen = now;

            return if bucket.tokens >= 1.0 {
                bucket.tokens -= 1.0;
                Ok(())
            } else {
                let needed = 1.0 - bucket.tokens;
                let retry_after = (needed / rate).ceil().max(1.0) as u64;
                Err(retry_after)
            };
        }

        // New-key insertion path: run stale eviction only when at capacity (or periodic sweep)
        if guard.buckets.len() >= self.max_entries {
            let before = guard.buckets.len();
            let stale_ttl = self.stale_ttl;
            guard
                .buckets
                .retain(|_, b| now.duration_since(b.last_seen) < stale_ttl);
            guard.last_sweep = now;

            // If retain removed 0 entries (or still at/above cap), evict a bounded batch
            // of oldest `last_refill` entries so subsequent inserts stay amortized O(1).
            if guard.buckets.len() == before || guard.buckets.len() >= self.max_entries {
                let cur_len = guard.buckets.len();
                if cur_len > 0 {
                    let over = cur_len.saturating_sub(self.max_entries) + 1;
                    let batch = (self.max_entries / 4)
                        .clamp(1, 64)
                        .max(over)
                        .min(cur_len);
                    let mut ages: Vec<(String, Instant)> = guard
                        .buckets
                        .iter()
                        .map(|(k, b)| (k.clone(), b.last_refill))
                        .collect();
                    if batch < ages.len() {
                        ages.select_nth_unstable_by_key(batch - 1, |(_, refill)| *refill);
                    }
                    for (k, _) in ages.into_iter().take(batch) {
                        guard.buckets.remove(&k);
                    }
                }
            }
        } else if now.duration_since(guard.last_sweep) >= self.sweep_interval {
            let stale_ttl = self.stale_ttl;
            guard
                .buckets
                .retain(|_, b| now.duration_since(b.last_seen) < stale_ttl);
            guard.last_sweep = now;
        }

        guard.buckets.insert(
            full_key,
            Bucket {
                tokens: cap - 1.0,
                last_refill: now,
                last_seen: now,
            },
        );
        Ok(())
    }

    /// Current number of tracked entries (useful for diagnostics & tests).
    pub fn len(&self) -> usize {
        self.inner
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .buckets
            .len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

/// Extracts client IP safely:
/// - When `trust_proxy` is true: prefers `X-Real-IP`; if falling back to `X-Forwarded-For`,
///   takes the **rightmost** non-empty entry (set by the trusted reverse proxy, not client-spoofed leftmost).
/// - When `trust_proxy` is false (or headers absent): uses `ConnectInfo<SocketAddr>` if present.
pub fn extract_client_ip(
    headers: &HeaderMap,
    connect_addr: Option<SocketAddr>,
    trust_proxy: bool,
) -> String {
    if trust_proxy {
        if let Some(real_ip) = headers
            .get("x-real-ip")
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty() && s.len() <= 64)
        {
            return real_ip.to_string();
        }
        if let Some(xff) = headers
            .get("x-forwarded-for")
            .and_then(|v| v.to_str().ok())
            && let Some(rightmost) = xff
                .rsplit(',')
                .map(str::trim)
                .find(|s| !s.is_empty() && s.len() <= 64)
        {
            return rightmost.to_string();
        }
    }
    if let Some(addr) = connect_addr {
        return addr.ip().to_string();
    }
    "local".to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::HeaderValue;
    use std::net::{IpAddr, Ipv4Addr};

    #[test]
    fn rate_limiter_blocks_over_capacity_and_bounds_memory() {
        let rl = RateLimiter::new(64, Duration::from_secs(60), Duration::from_secs(60));
        for _ in 0..3 {
            assert!(rl.check_and_consume("auth_ip", "1.2.3.4", 3.0, 0.1).is_ok());
        }
        assert!(rl.check_and_consume("auth_ip", "1.2.3.4", 3.0, 0.1).is_err());

        // Flood with 200 distinct IPs — map must stay strictly bounded <= 64
        for i in 0..200 {
            let _ = rl.check_and_consume("auth_ip", &format!("10.0.0.{i}"), 5.0, 1.0);
        }
        assert!(rl.len() <= 64);
    }

    #[test]
    fn rate_limiter_existing_key_at_cap_does_not_evict() {
        let rl = RateLimiter::new(64, Duration::from_secs(600), Duration::from_secs(600));
        for i in 0..64 {
            assert!(rl.check_and_consume("ns", &format!("k{i}"), 10.0, 1.0).is_ok());
        }
        assert_eq!(rl.len(), 64);

        // Existing key lookup at full capacity must remain O(1) and keep all 64 keys intact
        assert!(rl.check_and_consume("ns", "k0", 10.0, 1.0).is_ok());
        assert_eq!(rl.len(), 64);

        // Inserting one new key at cap evicts a small batch (16) and inserts the new key
        assert!(rl.check_and_consume("ns", "k_new", 10.0, 1.0).is_ok());
        assert!(rl.len() <= 64);
        assert!(rl.len() > 32, "batch eviction should not wipe entire map");
    }

    #[test]
    fn extract_client_ip_prefers_real_ip_rightmost_xff_and_connect_info() {
        let peer = Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::new(198, 51, 100, 9)), 44321));

        // 1. trust_proxy=true with spoofed leftmost + proxy-appended rightmost X-Forwarded-For
        let mut h = HeaderMap::new();
        h.insert(
            "x-forwarded-for",
            HeaderValue::from_static("1.2.3.4, 203.0.113.77"),
        );
        assert_eq!(extract_client_ip(&h, peer, true), "203.0.113.77");

        // 2. X-Real-IP takes precedence over X-Forwarded-For when trust_proxy=true
        h.insert("x-real-ip", HeaderValue::from_static("198.51.100.42"));
        assert_eq!(extract_client_ip(&h, peer, true), "198.51.100.42");

        // 3. trust_proxy=false ignores proxy headers and uses ConnectInfo peer IP
        assert_eq!(extract_client_ip(&h, peer, false), "198.51.100.9");

        // 4. trust_proxy=true with no proxy headers falls back to ConnectInfo peer IP
        assert_eq!(extract_client_ip(&HeaderMap::new(), peer, true), "198.51.100.9");
    }
}
