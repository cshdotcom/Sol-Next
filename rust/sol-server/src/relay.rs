//! Persistent monotonic E2EE Desktop Relay (`bridge_rooms` + `bridge_messages` in SQLite WAL).
//!
//! Security & Reliability guarantees:
//! - Authenticates every push & poll with constant-time comparison (`subtle::ConstantTimeEq`)
//!   against the SHA-256 hash of the room's registered `room_auth_mac`.
//! - TOFU room registration on first valid authenticated push (or authenticated `/v1/bridge/bind`).
//! - Unauthenticated pollers NEVER create or squat unregistered rooms.
//! - Monotonic `seq` + bounded queue (max 200 messages/room, 24h TTL) persisted in SQLite WAL.
//! - Returns fresh `boot_id` on every server restart alongside preserved `current_seq` so clients
//!   detect restarts cleanly and never stall.

use crate::AppState;
use crate::auth::{internal_error_json, require_auth, sha256_bytes, sha256_hex};
use crate::db::now_ms;
use crate::rate_limit::{MaybeConnectInfo, extract_client_ip};
use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use serde::Deserialize;
use serde_json::{Value, json};
use sol_proto::{PROTOCOL_VERSION, RelayDirection, RelayEnvelopeV2, RelayPollResp};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::sync::Notify;

pub const MAX_MESSAGES_PER_ROOM: i64 = 200;
pub const RELAY_TTL_MS: i64 = 24 * 3600 * 1000; // 24 hours
pub const MAX_BRIDGE_ROOMS: i64 = 10_000;
pub const ROOM_IDLE_TTL_MS: i64 = 7 * 24 * 3600 * 1000; // 7 days
pub const MAX_NEW_ROOMS_PER_HOUR_PER_IP: f64 = 10.0;
const NEW_ROOM_REFILL_PER_SEC: f64 = MAX_NEW_ROOMS_PER_HOUR_PER_IP / 3600.0;
const MAX_NOTIFIER_ROOMS: usize = 4096;

#[derive(Debug)]
pub struct RelayNotifierMap {
    rooms: Mutex<HashMap<String, Arc<Notify>>>,
    max_rooms: usize,
}

impl Default for RelayNotifierMap {
    fn default() -> Self {
        Self::with_capacity(MAX_NOTIFIER_ROOMS)
    }
}

impl RelayNotifierMap {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_capacity(max_rooms: usize) -> Self {
        Self {
            rooms: Mutex::new(HashMap::new()),
            max_rooms: max_rooms.max(1),
        }
    }

    /// Read-only lookup that NEVER allocates or inserts an entry.
    pub fn get(&self, room_id: &str) -> Option<Arc<Notify>> {
        let guard = self
            .rooms
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.get(room_id).cloned()
    }

    pub fn get_or_create(&self, room_id: &str) -> Arc<Notify> {
        let mut guard = self
            .rooms
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(existing) = guard.get(room_id) {
            return existing.clone();
        }
        if guard.len() >= self.max_rooms {
            // Evict ONLY idle entries with no active waiters (strong_count == 1).
            // NEVER call `guard.clear()`, which would sever active long-poll waiters!
            guard.retain(|_, n| Arc::strong_count(n) > 1);
            if guard.len() >= self.max_rooms {
                return Arc::new(Notify::new());
            }
        }
        let n = Arc::new(Notify::new());
        guard.insert(room_id.to_string(), n.clone());
        n
    }

    pub fn notify(&self, room_id: &str) {
        let notifier = {
            let guard = self
                .rooms
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.get(room_id).cloned()
        };
        if let Some(n) = notifier {
            n.notify_waiters();
        }
    }

    pub fn len(&self) -> usize {
        self.rooms
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

fn extract_room_auth_header(headers: &HeaderMap) -> Option<String> {
    headers
        .get("x-room-auth")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn is_valid_room_id(room_id: &str) -> bool {
    let r = room_id.trim();
    (3..=80).contains(&r.len())
        && r.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
        && !r.contains("..")
}

fn is_valid_room_auth_mac(mac: &str) -> bool {
    let m = mac.trim();
    (32..=128).contains(&m.len())
        && m.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

/// Constant-time verification of `candidate_mac` against the stored SHA-256 hex hash.
fn verify_room_auth_ct(candidate_mac: &str, stored_hash_hex: &str) -> bool {
    let Ok(stored_bytes) = hex::decode(stored_hash_hex.trim()) else {
        return false;
    };
    if stored_bytes.len() != 32 {
        return false;
    }
    let candidate_hash = sha256_bytes(candidate_mac.trim());
    bool::from(candidate_hash.as_slice().ct_eq(stored_bytes.as_slice()))
}

fn normalize_dir_filter(raw: &str) -> Option<&'static str> {
    match raw.trim().to_lowercase().as_str() {
        "" => None,
        "m2d" | "mobile_to_desktop" | "phone2pc" => Some(RelayDirection::MobileToDesktop.as_tag()),
        "d2m" | "desktop_to_mobile" | "pc2phone" => Some(RelayDirection::DesktopToMobile.as_tag()),
        _ => Some("__invalid__"),
    }
}

fn check_relay_ip_rate_limit(
    state: &AppState,
    ip: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    state
        .rate_limiter
        .check_and_consume(
            "relay_ip",
            ip,
            state.config.relay_ip_rate_limit_capacity,
            state.config.relay_ip_rate_limit_refill_per_sec,
        )
        .map_err(|retry| {
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({
                    "ok": false,
                    "error": "rate_limited",
                    "retry_after_sec": retry
                })),
            )
        })
}

fn check_relay_room_rate_limit(
    state: &AppState,
    ip: &str,
    room_id: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    let key = format!("{room_id}:{ip}");
    state
        .rate_limiter
        .check_and_consume("relay_room", &key, 120.0, 10.0)
        .map_err(|retry| {
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({
                    "ok": false,
                    "error": "rate_limited",
                    "retry_after_sec": retry
                })),
            )
        })
}

fn check_relay_rate_limits(
    state: &AppState,
    headers: &HeaderMap,
    peer_addr: Option<SocketAddr>,
    room_id: &str,
) -> Result<String, (StatusCode, Json<Value>)> {
    let ip = extract_client_ip(headers, peer_addr, state.config.trust_proxy_headers);
    check_relay_ip_rate_limit(state, &ip)?;
    check_relay_room_rate_limit(state, &ip, room_id)?;
    Ok(ip)
}

/// Checks per-IP new-room creation rate limit, evicts idle rooms older than 7 days,
/// and enforces the global `max_bridge_rooms` capacity cap inside an active write tx.
fn guard_new_room_creation_tx(
    tx: &rusqlite::Transaction<'_>,
    rate_limiter: &crate::rate_limit::RateLimiter,
    ip: &str,
    ts: i64,
    max_bridge_rooms: i64,
) -> Result<Option<(StatusCode, Value)>, String> {
    if let Err(retry) = rate_limiter.check_and_consume(
        "relay_new_room",
        ip,
        MAX_NEW_ROOMS_PER_HOUR_PER_IP,
        NEW_ROOM_REFILL_PER_SEC,
    ) {
        return Ok(Some((
            StatusCode::TOO_MANY_REQUESTS,
            json!({
                "ok": false,
                "error": "room_creation_rate_limited",
                "retry_after_sec": retry
            }),
        )));
    }

    // Evict idle bridge_rooms older than 7 days (and their messages)
    let idle_cutoff = ts.saturating_sub(ROOM_IDLE_TTL_MS);
    tx.execute(
        "DELETE FROM bridge_messages
         WHERE room_id IN (SELECT room_id FROM bridge_rooms WHERE updated_at_ms < ?1)",
        params![idle_cutoff],
    )
    .map_err(|e| e.to_string())?;
    tx.execute(
        "DELETE FROM bridge_rooms WHERE updated_at_ms < ?1",
        params![idle_cutoff],
    )
    .map_err(|e| e.to_string())?;

    let room_count: i64 = tx
        .query_row("SELECT COUNT(*) FROM bridge_rooms", [], |r| r.get(0))
        .map_err(|e| e.to_string())?;
    if room_count >= max_bridge_rooms {
        return Ok(Some((
            StatusCode::SERVICE_UNAVAILABLE,
            json!({
                "ok": false,
                "error": "relay_capacity_exceeded"
            }),
        )));
    }

    Ok(None)
}

#[derive(Debug, Deserialize)]
pub struct RelayBindReq {
    pub room_id: String,
    #[serde(default)]
    pub room_auth_mac: String,
}

#[derive(Debug, Deserialize)]
pub struct RelayPushBody {
    pub room_id: String,
    #[serde(default)]
    pub room_auth_mac: String,
    pub envelope: RelayEnvelopeV2,
}

/// Optional authenticated room registration endpoint (`POST /v1/bridge/bind`).
/// Requires an active Bearer session and registers (or verifies) the room's `room_auth_mac` hash.
/// Accepts `room_auth_mac` in body or `X-Room-Auth` header as fallback.
pub async fn bridge_bind(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<RelayBindReq>,
) -> (StatusCode, Json<Value>) {
    let ip = extract_client_ip(&headers, peer_addr, state.config.trust_proxy_headers);
    if let Err(resp) = check_relay_ip_rate_limit(&state, &ip) {
        return resp;
    }

    let _sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    let room_id = req.room_id.trim().to_string();
    let mac = if !req.room_auth_mac.trim().is_empty() {
        req.room_auth_mac.trim().to_string()
    } else {
        extract_room_auth_header(&headers).unwrap_or_default()
    };
    if !is_valid_room_id(&room_id) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_room_id" })),
        );
    }
    if !is_valid_room_auth_mac(&mac) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "ok": false, "error": "invalid_room_auth" })),
        );
    }
    if let Err(resp) = check_relay_room_rate_limit(&state, &ip, &room_id) {
        return resp;
    }

    let pool = state.db.clone();
    let boot_id = state.boot_id.as_ref().clone();
    let rate_limiter = state.rate_limiter.clone();
    let max_bridge_rooms = state.config.max_bridge_rooms;

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mac_hash = sha256_hex(&mac);
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let existing: Option<(String, i64)> = tx
            .query_row(
                "SELECT room_auth_hash, next_seq FROM bridge_rooms WHERE room_id = ?1",
                params![room_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let current_seq = match existing {
            None => {
                if let Some(reject) =
                    guard_new_room_creation_tx(&tx, &rate_limiter, &ip, ts, max_bridge_rooms)?
                {
                    tx.commit().map_err(|e| e.to_string())?;
                    return Ok(reject);
                }
                tx.execute(
                    "INSERT INTO bridge_rooms (room_id, room_auth_hash, boot_id, next_seq, updated_at_ms)
                     VALUES (?1, ?2, ?3, 0, ?4)",
                    params![room_id, mac_hash, boot_id, ts],
                )
                .map_err(|e| e.to_string())?;
                0u64
            }
            Some((stored_hash, next_seq)) => {
                if !verify_room_auth_ct(&mac, &stored_hash) {
                    return Ok((
                        StatusCode::UNAUTHORIZED,
                        json!({ "ok": false, "error": "invalid_room_auth" }),
                    ));
                }
                tx.execute(
                    "UPDATE bridge_rooms SET boot_id = ?1, updated_at_ms = ?2 WHERE room_id = ?3",
                    params![boot_id, ts, room_id],
                )
                .map_err(|e| e.to_string())?;
                next_seq.max(0) as u64
            }
        };

        tx.commit().map_err(|e| e.to_string())?;
        Ok((
            StatusCode::OK,
            json!({
                "ok": true,
                "boot_id": boot_id,
                "current_seq": current_seq
            }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

/// `POST /v1/bridge/push`
/// Accepts `room_auth_mac` in body or `X-Room-Auth` header as fallback.
pub async fn bridge_push(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<RelayPushBody>,
) -> (StatusCode, Json<Value>) {
    let ip = extract_client_ip(&headers, peer_addr, state.config.trust_proxy_headers);
    if let Err(resp) = check_relay_ip_rate_limit(&state, &ip) {
        return resp;
    }

    let room_id = req.room_id.trim().to_string();
    let mac = if !req.room_auth_mac.trim().is_empty() {
        req.room_auth_mac.trim().to_string()
    } else {
        extract_room_auth_header(&headers).unwrap_or_default()
    };
    if !is_valid_room_id(&room_id) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_room_id" })),
        );
    }
    if !is_valid_room_auth_mac(&mac) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "ok": false, "error": "invalid_room_auth" })),
        );
    }
    if req.envelope.v != PROTOCOL_VERSION
        || req.envelope.room_id != room_id
        || req.envelope.nonce_b64.trim().is_empty()
        || req.envelope.ct_b64.trim().is_empty()
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_envelope" })),
        );
    }

    if let Err(resp) = check_relay_room_rate_limit(&state, &ip, &room_id) {
        return resp;
    }

    let envelope_json = match serde_json::to_string(&req.envelope) {
        Ok(s) if s.len() <= 512 * 1024 => s,
        _ => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "ok": false, "error": "envelope_too_large" })),
            );
        }
    };
    let dir_tag = req.envelope.dir.as_tag().to_string();
    let pool = state.db.clone();
    let boot_id = state.boot_id.as_ref().clone();
    let room_for_notify = room_id.clone();
    let rate_limiter = state.rate_limiter.clone();
    let max_bridge_rooms = state.config.max_bridge_rooms;

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let cutoff = ts.saturating_sub(RELAY_TTL_MS);
        let mac_hash = sha256_hex(&mac);
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let existing: Option<(String, i64)> = tx
            .query_row(
                "SELECT room_auth_hash, next_seq FROM bridge_rooms WHERE room_id = ?1",
                params![room_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let next_seq: i64 = match existing {
            None => {
                if let Some(reject) =
                    guard_new_room_creation_tx(&tx, &rate_limiter, &ip, ts, max_bridge_rooms)?
                {
                    tx.commit().map_err(|e| e.to_string())?;
                    return Ok(reject);
                }
                // TOFU registration on first valid authenticated push
                tx.execute(
                    "INSERT INTO bridge_rooms (room_id, room_auth_hash, boot_id, next_seq, updated_at_ms)
                     VALUES (?1, ?2, ?3, 1, ?4)",
                    params![room_id, mac_hash, boot_id, ts],
                )
                .map_err(|e| e.to_string())?;
                1
            }
            Some((stored_hash, current_seq)) => {
                if !verify_room_auth_ct(&mac, &stored_hash) {
                    return Ok((
                        StatusCode::UNAUTHORIZED,
                        json!({ "ok": false, "error": "invalid_room_auth" }),
                    ));
                }
                let next = current_seq.saturating_add(1);
                tx.execute(
                    "UPDATE bridge_rooms SET next_seq = ?1, boot_id = ?2, updated_at_ms = ?3 WHERE room_id = ?4",
                    params![next, boot_id, ts, room_id],
                )
                .map_err(|e| e.to_string())?;
                next
            }
        };

        tx.execute(
            "INSERT INTO bridge_messages (room_id, seq, dir, envelope_json, created_at_ms)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![room_id, next_seq, dir_tag, envelope_json, ts],
        )
        .map_err(|e| e.to_string())?;

        // Prune expired messages (24h TTL) and cap queue to max 200 messages/room
        tx.execute(
            "DELETE FROM bridge_messages WHERE room_id = ?1 AND created_at_ms < ?2",
            params![room_id, cutoff],
        )
        .map_err(|e| e.to_string())?;

        tx.execute(
            "DELETE FROM bridge_messages
             WHERE room_id = ?1
               AND seq NOT IN (
                   SELECT seq FROM bridge_messages
                   WHERE room_id = ?1
                   ORDER BY seq DESC
                   LIMIT ?2
               )",
            params![room_id, MAX_MESSAGES_PER_ROOM],
        )
        .map_err(|e| e.to_string())?;

        tx.commit().map_err(|e| e.to_string())?;

        Ok((
            StatusCode::OK,
            json!({
                "ok": true,
                "seq": next_seq as u64,
                "boot_id": boot_id
            }),
        ))
    })
    .await;

    match res {
        Ok(Ok((StatusCode::OK, body))) => {
            state.relay_notifiers.notify(&room_for_notify);
            (StatusCode::OK, Json(body))
        }
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

#[derive(Debug, Deserialize)]
pub struct RelayPollQuery {
    #[serde(default)]
    pub room_id: String,
    #[serde(default, alias = "since")]
    pub after_seq: u64,
    #[serde(default)]
    pub room_auth_mac: String,
    #[serde(default)]
    pub dir: String,
    #[serde(default)]
    pub wait: f64,
}

enum PollResult {
    Unauthorized,
    RoomNotFound(RelayPollResp),
    Ok(RelayPollResp),
}

fn poll_once_sync(
    pool: &crate::db::DbPool,
    room_id: &str,
    after_seq: u64,
    mac: &str,
    dir_filter: Option<&str>,
    boot_id: &str,
) -> Result<PollResult, String> {
    let ts = now_ms();
    let cutoff = ts.saturating_sub(RELAY_TTL_MS);
    let conn = pool.get().map_err(|e| e.to_string())?;

    let room_opt: Option<(String, String, i64)> = conn
        .query_row(
            "SELECT room_auth_hash, boot_id, next_seq FROM bridge_rooms WHERE room_id = ?1",
            params![room_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()
        .map_err(|e| e.to_string())?;

    let Some((stored_hash, stored_boot_id, next_seq)) = room_opt else {
        // Unregistered room: do NOT create/squat or long-poll; return empty queue immediately
        return Ok(PollResult::RoomNotFound(RelayPollResp {
            ok: true,
            boot_id: boot_id.to_string(),
            current_seq: 0,
            items: Vec::new(),
        }));
    };

    if !verify_room_auth_ct(mac, &stored_hash) {
        return Ok(PollResult::Unauthorized);
    }

    if stored_boot_id != boot_id {
        let _ = conn.execute(
            "UPDATE bridge_rooms SET boot_id = ?1, updated_at_ms = ?2 WHERE room_id = ?3",
            params![boot_id, ts, room_id],
        );
    }

    let mut items = Vec::new();
    let after_i64 = after_seq.min(i64::MAX as u64) as i64;
    if let Some(dir_tag) = dir_filter {
        let mut stmt = conn
            .prepare(
                "SELECT envelope_json FROM bridge_messages
                 WHERE room_id = ?1 AND seq > ?2 AND dir = ?3 AND created_at_ms >= ?4
                 ORDER BY seq ASC
                 LIMIT ?5",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(
                params![room_id, after_i64, dir_tag, cutoff, MAX_MESSAGES_PER_ROOM],
                |r| r.get::<_, String>(0),
            )
            .map_err(|e| e.to_string())?;
        for raw in rows {
            let s = raw.map_err(|e| e.to_string())?;
            if let Ok(env) = serde_json::from_str::<RelayEnvelopeV2>(&s) {
                items.push(env);
            }
        }
    } else {
        let mut stmt = conn
            .prepare(
                "SELECT envelope_json FROM bridge_messages
                 WHERE room_id = ?1 AND seq > ?2 AND created_at_ms >= ?3
                 ORDER BY seq ASC
                 LIMIT ?4",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(
                params![room_id, after_i64, cutoff, MAX_MESSAGES_PER_ROOM],
                |r| r.get::<_, String>(0),
            )
            .map_err(|e| e.to_string())?;
        for raw in rows {
            let s = raw.map_err(|e| e.to_string())?;
            if let Ok(env) = serde_json::from_str::<RelayEnvelopeV2>(&s) {
                items.push(env);
            }
        }
    }

    Ok(PollResult::Ok(RelayPollResp {
        ok: true,
        boot_id: boot_id.to_string(),
        current_seq: next_seq.max(0) as u64,
        items,
    }))
}

/// `GET /v1/bridge/poll?room_id=...&since=...` (with `X-Room-Auth` header preferred,
/// or optional legacy `?after_seq=...&room_auth_mac=...` query fallback).
pub async fn bridge_poll(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Query(q): Query<RelayPollQuery>,
) -> (StatusCode, Json<Value>) {
    let room_id = q.room_id.trim().to_string();
    // Prefer X-Room-Auth HTTP header to prevent credential leakage in URLs;
    // fall back to query param ONLY when header is absent.
    let mac = extract_room_auth_header(&headers)
        .unwrap_or_else(|| q.room_auth_mac.trim().to_string());

    if !is_valid_room_id(&room_id) {
        let ip = extract_client_ip(&headers, peer_addr, state.config.trust_proxy_headers);
        if let Err(resp) = check_relay_ip_rate_limit(&state, &ip) {
            return resp;
        }
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_room_id" })),
        );
    }

    if let Err(resp) = check_relay_rate_limits(&state, &headers, peer_addr, &room_id) {
        return resp;
    }

    if !is_valid_room_auth_mac(&mac) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "ok": false, "error": "invalid_room_auth" })),
        );
    }

    let dir_filter = normalize_dir_filter(&q.dir);
    if dir_filter == Some("__invalid__") {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_direction" })),
        );
    }

    let wait_secs = if q.wait.is_finite() {
        q.wait.clamp(0.0, 20.0)
    } else {
        0.0
    };
    let deadline = Instant::now() + Duration::from_secs_f64(wait_secs);

    // Do NOT allocate a Notify entry before confirming the room exists in SQLite.
    let mut notifier = if wait_secs > 0.0 {
        state.relay_notifiers.get(&room_id)
    } else {
        None
    };

    loop {
        if let Some(ref notify) = notifier {
            // Pin and synchronously enable the waiter BEFORE querying SQLite so any
            // `notify_waiters()` fired during `spawn_blocking` wakes us immediately (zero lost-wakeup race).
            let notified = notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();

            let pool = state.db.clone();
            let r_id = room_id.clone();
            let m = mac.clone();
            let b_id = state.boot_id.as_ref().clone();
            let after_seq = q.after_seq;
            let d_filter = dir_filter;

            let poll_res = tokio::task::spawn_blocking(move || {
                poll_once_sync(&pool, &r_id, after_seq, &m, d_filter, &b_id)
            })
            .await;

            match poll_res {
                Ok(Ok(PollResult::Unauthorized)) => {
                    return (
                        StatusCode::UNAUTHORIZED,
                        Json(json!({ "ok": false, "error": "invalid_room_auth" })),
                    );
                }
                Ok(Ok(PollResult::RoomNotFound(resp))) => {
                    return match serde_json::to_value(resp) {
                        Ok(v) => (StatusCode::OK, Json(v)),
                        Err(_) => internal_error_json(),
                    };
                }
                Ok(Ok(PollResult::Ok(resp))) => {
                    let now = Instant::now();
                    if !resp.items.is_empty() || now >= deadline {
                        return match serde_json::to_value(resp) {
                            Ok(v) => (StatusCode::OK, Json(v)),
                            Err(_) => internal_error_json(),
                        };
                    }
                    let rem = deadline.saturating_duration_since(now);
                    let _ = tokio::time::timeout(rem, notified).await;
                }
                _ => return internal_error_json(),
            }
        } else {
            let pool = state.db.clone();
            let r_id = room_id.clone();
            let m = mac.clone();
            let b_id = state.boot_id.as_ref().clone();
            let after_seq = q.after_seq;
            let d_filter = dir_filter;

            let poll_res = tokio::task::spawn_blocking(move || {
                poll_once_sync(&pool, &r_id, after_seq, &m, d_filter, &b_id)
            })
            .await;

            match poll_res {
                Ok(Ok(PollResult::Unauthorized)) => {
                    return (
                        StatusCode::UNAUTHORIZED,
                        Json(json!({ "ok": false, "error": "invalid_room_auth" })),
                    );
                }
                Ok(Ok(PollResult::RoomNotFound(resp))) => {
                    // Nonexistent room: return immediately without long-polling or allocating Notify!
                    return match serde_json::to_value(resp) {
                        Ok(v) => (StatusCode::OK, Json(v)),
                        Err(_) => internal_error_json(),
                    };
                }
                Ok(Ok(PollResult::Ok(resp))) => {
                    let now = Instant::now();
                    if !resp.items.is_empty() || now >= deadline || wait_secs <= 0.0 {
                        return match serde_json::to_value(resp) {
                            Ok(v) => (StatusCode::OK, Json(v)),
                            Err(_) => internal_error_json(),
                        };
                    }
                    // Room exists and MAC verified: allocate notifier and immediately loop
                    // to register+enable `notified` BEFORE re-querying SQLite.
                    notifier = Some(state.relay_notifiers.get_or_create(&room_id));
                }
                _ => return internal_error_json(),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn notifier_map_never_clears_active_waiters_at_capacity() {
        let map = RelayNotifierMap::with_capacity(2);
        let active1 = map.get_or_create("room_active_1");
        let active2 = map.get_or_create("room_active_2");
        assert_eq!(map.len(), 2);

        // Register a waiter on active1 BEFORE attempting overflow
        let fut1 = active1.notified();
        tokio::pin!(fut1);
        fut1.as_mut().enable();

        // Overflow while both entries are actively held: must NOT clear active1/active2!
        let oneshot_notify = map.get_or_create("room_overflow");
        assert_eq!(map.len(), 2);
        assert!(map.get("room_active_1").is_some());
        assert!(map.get("room_active_2").is_some());
        assert!(map.get("room_overflow").is_none());
        assert_eq!(Arc::strong_count(&oneshot_notify), 1);

        // Notifying active1 still wakes its waiter!
        map.notify("room_active_1");
        tokio::time::timeout(Duration::from_millis(200), fut1)
            .await
            .expect("active waiter must still be woken when map was at capacity");

        // Drop active2 -> becomes idle (strong_count == 1) and gets evicted on next insert
        drop(active2);
        let new_room = map.get_or_create("room_new");
        assert!(map.get("room_active_1").is_some());
        assert!(map.get("room_active_2").is_none());
        assert!(map.get("room_new").is_some());
        drop(new_room);
    }
}
