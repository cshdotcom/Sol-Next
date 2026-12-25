//! Authentication, Argon2id + legacy PBKDF2 auto-upgrade, bounded-TTL sessions,
//! atomic login lockout (zero TOCTOU), and fail-closed Google/GitHub OAuth.

use crate::AppState;
use crate::db::{DbConn, DbError, DbPool, now_ms};
use crate::rate_limit::{MaybeConnectInfo, extract_client_ip};
use argon2::password_hash::SaltString;
use argon2::{Argon2, PasswordHash, PasswordHasher, PasswordVerifier};
use axum::body::Bytes;
use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode, header};
use axum::response::{Html, IntoResponse, Redirect, Response};
use axum::Json;
use rusqlite::{OptionalExtension, TransactionBehavior, params};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use sol_proto::{
    ChangePasswordReq, DeleteAccountReq, GithubTokenReq, GoogleIdTokenReq, LoginReq, RegisterReq,
    UpdateProfileReq, UserPayload,
};
use std::net::SocketAddr;
use std::sync::OnceLock;
use std::time::Duration;
use subtle::ConstantTimeEq;
use zeroize::Zeroize;

pub const DEFAULT_SESSION_TTL_MS: i64 = 30 * 24 * 3600 * 1000; // 30 days
pub const OAUTH_STATE_TTL_MS: i64 = 600_000; // 10 minutes
pub const SESSION_LAST_SEEN_THROTTLE_MS: i64 = 60_000; // 60 seconds
pub const STALE_LOGIN_FAILURE_TTL_MS: i64 = 24 * 3600 * 1000; // 24 hours
pub const AUTH_CLEANUP_INTERVAL_SECS: u64 = 30 * 60; // 30 minutes
pub const LEGACY_VPS_PBKDF2_ITERS: u32 = 120_000;
pub const MIN_PWD_LEN: usize = 6;
pub const MAX_PWD_LEN: usize = 128;
pub const MAX_FAILURES: i64 = 5;
pub const LOCKOUT_MS: i64 = 300_000; // 5 minutes
pub const PLAN_FREE_DEEPSEEK: &str = "free_deepseek";
pub const DEFAULT_ENTITLEMENTS_JSON: &str = r#"["deepseek-flash"]"#;
pub const EMAIL_OTP_TTL_MS: i64 = 10 * 60 * 1000; // 10 minutes
pub const EMAIL_OTP_COOLDOWN_MS: i64 = 45 * 1000; // 45 seconds
pub const EMAIL_OTP_MAX_ATTEMPTS: i64 = 5;
pub const EMAIL_OTP_HTTP_TIMEOUT_SECS: u64 = 8;

static DUMMY_ARGON2_HASH: OnceLock<String> = OnceLock::new();

fn dummy_argon2_hash() -> &'static str {
    DUMMY_ARGON2_HASH
        .get_or_init(|| {
            hash_argon2id("sol-timing-equalizer-dummy-secret")
                .expect("dummy argon2id hash initialization")
        })
        .as_str()
}

/// Runs a real Argon2id verification against a static dummy hash so nonexistent
/// or passwordless accounts do not leak existence via response latency.
fn verify_dummy_password(password: &str) {
    let _ = verify_argon2id(password, dummy_argon2_hash());
}

#[derive(Debug, Clone)]
pub struct UserRow {
    pub uid: String,
    pub identifier: String,
    pub identifier_type: String,
    pub provider: String,
    pub display_name: String,
    pub phone_masked: String,
    pub email: String,
    pub password_salt: Option<Vec<u8>>,
    pub password_hash: Option<Vec<u8>>,
    pub pbkdf2_iters: u32,
    pub argon2_hash: String,
    pub plan: String,
    pub entitlements_json: String,
    pub oauth_provider: String,
    pub oauth_subject: String,
}

#[derive(Debug, Clone)]
pub struct AuthenticatedSession {
    pub user: UserRow,
    pub token_hash: String,
    pub expires_at_ms: i64,
}

impl UserRow {
    pub fn from_row(r: &rusqlite::Row<'_>) -> Result<Self, rusqlite::Error> {
        let iters_i64: i64 = r
            .get::<_, Option<i64>>("pbkdf2_iters")?
            .unwrap_or(LEGACY_VPS_PBKDF2_ITERS as i64);
        Ok(Self {
            uid: r.get("uid")?,
            identifier: r.get("identifier")?,
            identifier_type: r.get("identifier_type")?,
            provider: r.get("provider")?,
            display_name: r.get("display_name")?,
            phone_masked: r.get::<_, Option<String>>("phone_masked")?.unwrap_or_default(),
            email: r.get::<_, Option<String>>("email")?.unwrap_or_default(),
            password_salt: r.get::<_, Option<Vec<u8>>>("password_salt")?,
            password_hash: r.get::<_, Option<Vec<u8>>>("password_hash")?,
            pbkdf2_iters: if iters_i64 <= 0 {
                LEGACY_VPS_PBKDF2_ITERS
            } else {
                iters_i64 as u32
            },
            argon2_hash: r.get::<_, Option<String>>("argon2_hash")?.unwrap_or_default(),
            plan: r
                .get::<_, Option<String>>("plan")?
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| PLAN_FREE_DEEPSEEK.to_string()),
            entitlements_json: r
                .get::<_, Option<String>>("entitlements_json")?
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| DEFAULT_ENTITLEMENTS_JSON.to_string()),
            oauth_provider: r
                .get::<_, Option<String>>("oauth_provider")?
                .unwrap_or_default(),
            oauth_subject: r
                .get::<_, Option<String>>("oauth_subject")?
                .unwrap_or_default(),
        })
    }

    pub fn has_password(&self) -> bool {
        !self.argon2_hash.is_empty() || self.password_hash.is_some()
    }

    pub fn to_payload(&self, token: Option<String>, expires_at_ms: Option<i64>) -> UserPayload {
        let entitlements: Vec<String> = serde_json::from_str::<Vec<String>>(&self.entitlements_json)
            .ok()
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| vec!["deepseek-flash".to_string()]);
        UserPayload {
            ok: true,
            uid: self.uid.clone(),
            provider: self.provider.clone(),
            identifier: self.identifier.clone(),
            identifier_type: self.identifier_type.clone(),
            display_name: self.display_name.clone(),
            phone_masked: self.phone_masked.clone(),
            email: self.email.clone(),
            plan: self.plan.clone(),
            entitlements,
            has_password: self.has_password(),
            token,
            expires_at_ms,
        }
    }
}

pub fn sha256_bytes(raw: &str) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(raw.as_bytes());
    let mut out = [0u8; 32];
    out.copy_from_slice(&h.finalize());
    out
}

pub fn sha256_hex(raw: &str) -> String {
    hex::encode(sha256_bytes(raw))
}

pub fn stable_uid(provider: &str, subject: &str) -> String {
    let digest = sha256_hex(&format!("{provider}:{subject}"));
    format!("{provider}_{}", &digest[..16])
}

pub fn random_hex(num_bytes: usize) -> Result<String, String> {
    let mut buf = vec![0u8; num_bytes];
    getrandom::getrandom(&mut buf).map_err(|e| format!("csprng error: {e}"))?;
    Ok(hex::encode(buf))
}

/// Hashes a password with Argon2id (OWASP default parameters) and a 128-bit CSPRNG salt.
pub fn hash_argon2id(password: &str) -> Result<String, String> {
    let mut salt_bytes = [0u8; 16];
    getrandom::getrandom(&mut salt_bytes).map_err(|e| format!("csprng error: {e}"))?;
    let salt = SaltString::encode_b64(&salt_bytes).map_err(|e| format!("salt encode: {e}"))?;
    let hash = Argon2::default()
        .hash_password(password.as_bytes(), &salt)
        .map_err(|e| format!("argon2 hash failed: {e}"))?
        .to_string();
    Ok(hash)
}

pub fn verify_argon2id(password: &str, phc_hash: &str) -> bool {
    let Ok(parsed) = PasswordHash::new(phc_hash) else {
        return false;
    };
    Argon2::default()
        .verify_password(password.as_bytes(), &parsed)
        .is_ok()
}

/// Verifies a legacy Python `hashlib.pbkdf2_hmac("sha256", ..., dklen=32)` hash in constant time.
pub fn verify_legacy_pbkdf2(password: &str, salt: &[u8], expected: &[u8], iters: u32) -> bool {
    if salt.is_empty() || expected.len() != 32 {
        return false;
    }
    let rounds = if iters == 0 {
        LEGACY_VPS_PBKDF2_ITERS
    } else {
        iters
    };
    let mut derived = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<Sha256>(password.as_bytes(), salt, rounds, &mut derived);
    let ok = bool::from(derived.ct_eq(expected));
    derived.zeroize();
    ok
}

fn verify_user_password(user: &UserRow, password: &str) -> (bool, bool) {
    if !user.argon2_hash.is_empty() {
        return (verify_argon2id(password, &user.argon2_hash), false);
    }
    if let (Some(salt), Some(expected)) = (user.password_salt.as_deref(), user.password_hash.as_deref()) {
        if verify_legacy_pbkdf2(password, salt, expected, user.pbkdf2_iters) {
            return (true, true);
        }
        return (false, false);
    }
    // OAuth-only / passwordless user: equalize timing with dummy Argon2id verification
    verify_dummy_password(password);
    (false, false)
}

/// Prunes expired sessions, stale login_failures (> 24h old), and expired OAuth states.
/// Returns `(pruned_sessions, pruned_login_failures)`.
pub fn cleanup_stale_auth_rows_sync(
    pool: &DbPool,
    session_ttl_ms: i64,
) -> Result<(usize, usize), DbError> {
    let ts = now_ms();
    let legacy_session_cutoff = ts.saturating_sub(session_ttl_ms);
    let failure_cutoff = ts.saturating_sub(STALE_LOGIN_FAILURE_TTL_MS);

    let mut conn = pool.get()?;
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;

    let pruned_sessions = tx.execute(
        "DELETE FROM sessions
         WHERE (expires_at_ms > 0 AND expires_at_ms < ?1)
            OR (expires_at_ms = 0 AND created_at_ms < ?2)
            OR (revoked != 0 AND last_seen_ms < ?3)",
        params![ts, legacy_session_cutoff, failure_cutoff],
    )?;

    let pruned_failures = tx.execute(
        "DELETE FROM login_failures
         WHERE updated_at_ms < ?1 AND locked_until_ms <= ?2",
        params![failure_cutoff, ts],
    )?;

    let _ = tx.execute(
        "DELETE FROM oauth_states WHERE expires_at_ms < ?1",
        params![ts],
    )?;

    let _ = tx.execute(
        "DELETE FROM email_otp_codes WHERE expires_at_ms < ?1",
        params![ts],
    )?;

    tx.commit()?;
    Ok((pruned_sessions, pruned_failures))
}

/// Spawns a lightweight background task that prunes expired `sessions` and stale
/// `login_failures` older than 24h every 30 minutes.
pub fn spawn_cleanup_task(pool: DbPool, session_ttl_ms: i64) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_secs(AUTH_CLEANUP_INTERVAL_SECS));
        // Skip immediate tick so startup stays instantaneous
        ticker.tick().await;
        loop {
            ticker.tick().await;
            let p = pool.clone();
            match tokio::task::spawn_blocking(move || {
                cleanup_stale_auth_rows_sync(&p, session_ttl_ms)
            })
            .await
            {
                Ok(Ok((sessions, failures))) => {
                    if sessions > 0 || failures > 0 {
                        tracing::info!(
                            pruned_sessions = sessions,
                            pruned_login_failures = failures,
                            "auth background cleanup completed"
                        );
                    }
                }
                Ok(Err(err)) => {
                    tracing::warn!(error = %err, "auth background cleanup failed");
                }
                Err(err) => {
                    tracing::warn!(error = %err, "auth background cleanup task join error");
                }
            }
        }
    })
}

fn mask_phone(digits: &str) -> String {
    let d: String = digits.chars().filter(|c| c.is_ascii_digit()).collect();
    if d.len() >= 11 {
        format!("{}****{}", &d[..3], &d[d.len() - 4..])
    } else if d.len() >= 7 {
        format!("{}***{}", &d[..2], &d[d.len() - 2..])
    } else {
        d
    }
}

fn is_valid_email(raw: &str) -> bool {
    let s = raw.trim();
    if s.len() < 6 || s.len() > 120 || s.chars().any(|c| c.is_whitespace()) {
        return false;
    }
    let mut parts = s.split('@');
    let Some(local) = parts.next() else {
        return false;
    };
    let Some(domain) = parts.next() else {
        return false;
    };
    if parts.next().is_some() {
        return false;
    }
    if local.is_empty()
        || domain.len() < 3
        || !domain.contains('.')
        || domain.starts_with('.')
        || domain.ends_with('.')
    {
        return false;
    }
    true
}

fn is_valid_username(raw: &str) -> bool {
    let s = raw.trim();
    if s.len() < 3 || s.len() > 24 || s.contains("..") || s.ends_with('.') {
        return false;
    }
    let mut chars = s.chars();
    let Some(first) = chars.next() else {
        return false;
    };
    if !first.is_ascii_alphabetic() {
        return false;
    }
    chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
}

/// Normalizes email, custom username, or phone number.
/// Returns `(canonical_identifier, identifier_type, phone_masked, email)`.
pub fn normalize_identifier(
    raw: &str,
    country_code: &str,
) -> Option<(String, String, String, String)> {
    let s = raw.trim();
    if s.is_empty() {
        return None;
    }
    if s.contains('@') {
        let low = s.to_lowercase();
        if is_valid_email(&low) {
            return Some((low.clone(), "email".to_string(), String::new(), low));
        }
        return None;
    }
    if s.chars().any(|c| c.is_alphabetic()) {
        let low = s.to_lowercase();
        let bare = low.strip_prefix("user:").unwrap_or(&low);
        if is_valid_username(bare) {
            return Some((
                format!("user:{bare}"),
                "username".to_string(),
                String::new(),
                String::new(),
            ));
        }
        return None;
    }

    let cc_digits: String = country_code
        .chars()
        .filter(|c| c.is_ascii_digit())
        .collect();
    let cc = if cc_digits.is_empty() {
        "+86".to_string()
    } else {
        format!("+{cc_digits}")
    };

    if let Some(rest) = s.strip_prefix('+') {
        let all_digits: String = rest.chars().filter(|c| c.is_ascii_digit()).collect();
        if all_digits.starts_with("86") && all_digits.len() == 13 {
            let local = &all_digits[2..];
            let b = local.as_bytes();
            if b.len() == 11 && b[0] == b'1' && (b'3'..=b'9').contains(&b[1]) {
                return Some((
                    format!("+86{local}"),
                    "phone".to_string(),
                    format!("+86 {}", mask_phone(local)),
                    String::new(),
                ));
            }
            return None;
        }
        if (8..=15).contains(&all_digits.len()) {
            return Some((
                format!("+{all_digits}"),
                "phone".to_string(),
                format!("+{} {}", &all_digits[..2], mask_phone(&all_digits[2..])),
                String::new(),
            ));
        }
        return None;
    }

    let digits: String = s.chars().filter(|c| c.is_ascii_digit()).collect();
    if cc == "+86" {
        let b = digits.as_bytes();
        if b.len() == 11 && b[0] == b'1' && (b'3'..=b'9').contains(&b[1]) {
            return Some((
                format!("+86{digits}"),
                "phone".to_string(),
                format!("+86 {}", mask_phone(&digits)),
                String::new(),
            ));
        }
        return None;
    }
    if (7..=15).contains(&digits.len()) {
        return Some((
            format!("{cc}{digits}"),
            "phone".to_string(),
            format!("{cc} {}", mask_phone(&digits)),
            String::new(),
        ));
    }
    None
}

fn default_display_name(canonical: &str, id_type: &str, phone_masked: &str) -> String {
    if id_type == "username" {
        let uname: String = canonical
            .strip_prefix("user:")
            .unwrap_or(canonical)
            .chars()
            .take(24)
            .collect();
        if uname.is_empty() {
            "Sol 用户".to_string()
        } else {
            uname
        }
    } else if id_type == "email" {
        let prefix: String = canonical
            .split('@')
            .next()
            .unwrap_or("")
            .chars()
            .take(24)
            .collect();
        if prefix.is_empty() {
            "Sol 用户".to_string()
        } else {
            prefix
        }
    } else {
        let raw = phone_masked
            .split_once(' ')
            .map(|(_, r)| r.to_string())
            .unwrap_or_else(|| mask_phone(canonical));
        let truncated: String = raw.chars().take(24).collect();
        if truncated.is_empty() {
            "Sol 用户".to_string()
        } else {
            truncated
        }
    }
}

fn sanitize_device_hint(headers: &HeaderMap) -> String {
    headers
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .chars()
        .take(120)
        .collect()
}

pub fn extract_bearer_token(headers: &HeaderMap) -> Option<String> {
    let auth = headers.get(header::AUTHORIZATION)?.to_str().ok()?.trim();
    if auth.len() < 7 {
        return None;
    }
    let (scheme, rest) = auth.split_at(7);
    if !scheme.eq_ignore_ascii_case("bearer ") {
        return None;
    }
    let tok = rest.trim();
    if tok.is_empty() {
        None
    } else {
        Some(tok.to_string())
    }
}

fn issue_session_tx(
    conn: &rusqlite::Connection,
    uid: &str,
    device_hint: &str,
    ts: i64,
    session_ttl_ms: i64,
) -> Result<(String, i64), rusqlite::Error> {
    let rand_part = random_hex(24).map_err(|_| rusqlite::Error::InvalidQuery)?;
    let token = format!("sol_sess_{rand_part}");
    let expires_at_ms = ts.saturating_add(session_ttl_ms);
    let hint: String = device_hint.chars().take(120).collect();
    conn.execute(
        "INSERT INTO sessions (token_hash, uid, created_at_ms, last_seen_ms, device_hint, revoked, expires_at_ms)
         VALUES (?1, ?2, ?3, ?4, ?5, 0, ?6)",
        params![sha256_hex(&token), uid, ts, ts, hint, expires_at_ms],
    )?;
    Ok((token, expires_at_ms))
}

/// Resolves an active, non-revoked, non-expired session for `bearer_token`.
/// Enforces bounded TTL on BOTH new rows (`expires_at_ms > 0`) and legacy rows
/// (`expires_at_ms == 0` -> `created_at_ms + session_ttl_ms`).
pub fn resolve_active_session_sync(
    pool: &DbPool,
    bearer_token: &str,
    session_ttl_ms: i64,
) -> Result<Option<AuthenticatedSession>, DbError> {
    let tok = bearer_token.trim();
    if !tok.starts_with("sol_sess_") || tok.len() < 20 || tok.len() > 256 {
        return Ok(None);
    }
    let th = sha256_hex(tok);
    let ts = now_ms();
    let conn = pool.get()?;
    let row_opt = conn
        .query_row(
            "SELECT u.*, s.created_at_ms AS sess_created_at_ms, s.last_seen_ms AS sess_last_seen_ms, s.expires_at_ms AS sess_expires_at_ms, s.revoked AS sess_revoked
             FROM sessions s
             JOIN users u ON u.uid = s.uid
             WHERE s.token_hash = ?1",
            params![th],
            |r| {
                let user = UserRow::from_row(r)?;
                let sess_created: i64 = r.get("sess_created_at_ms")?;
                let sess_last_seen: i64 = r.get::<_, Option<i64>>("sess_last_seen_ms")?.unwrap_or(0);
                let sess_expires: i64 = r.get::<_, Option<i64>>("sess_expires_at_ms")?.unwrap_or(0);
                let revoked: i64 = r.get::<_, Option<i64>>("sess_revoked")?.unwrap_or(0);
                Ok((user, sess_created, sess_last_seen, sess_expires, revoked))
            },
        )
        .optional()?;

    let Some((user, sess_created, sess_last_seen, sess_expires, revoked)) = row_opt else {
        return Ok(None);
    };
    if revoked != 0 {
        return Ok(None);
    }
    let effective_expires = if sess_expires > 0 {
        sess_expires
    } else {
        sess_created.saturating_add(session_ttl_ms)
    };
    if ts >= effective_expires {
        return Ok(None);
    }

    // Throttle `last_seen_ms` writes to once per 60s to avoid SQLite write-lock contention on GETs.
    if ts.saturating_sub(sess_last_seen) >= SESSION_LAST_SEEN_THROTTLE_MS {
        let _ = conn.execute(
            "UPDATE sessions SET last_seen_ms = ?1 WHERE token_hash = ?2",
            params![ts, th],
        );
    }

    Ok(Some(AuthenticatedSession {
        user,
        token_hash: th,
        expires_at_ms: effective_expires,
    }))
}

pub fn unauthorized_json() -> (StatusCode, Json<Value>) {
    (
        StatusCode::UNAUTHORIZED,
        Json(json!({
            "ok": false,
            "error": "unauthorized",
            "message": "登录状态已失效，请重新登录"
        })),
    )
}

pub fn internal_error_json() -> (StatusCode, Json<Value>) {
    (
        StatusCode::INTERNAL_SERVER_ERROR,
        Json(json!({
            "ok": false,
            "error": "internal_error",
            "message": "服务暂时不可用，请稍后重试"
        })),
    )
}

/// Async helper to require an active, non-revoked, non-expired Bearer session.
pub async fn require_auth(
    state: &AppState,
    headers: &HeaderMap,
) -> Result<AuthenticatedSession, (StatusCode, Json<Value>)> {
    let Some(token) = extract_bearer_token(headers) else {
        return Err(unauthorized_json());
    };
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let resolved = tokio::task::spawn_blocking(move || resolve_active_session_sync(&pool, &token, ttl))
        .await
        .map_err(|_| internal_error_json())?
        .map_err(|_| internal_error_json())?;

    resolved.ok_or_else(unauthorized_json)
}

/// Async helper to resolve an optional Bearer session (returns `None` on missing/invalid/expired).
pub async fn optional_auth(state: &AppState, headers: &HeaderMap) -> Option<AuthenticatedSession> {
    let token = extract_bearer_token(headers)?;
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    tokio::task::spawn_blocking(move || resolve_active_session_sync(&pool, &token, ttl))
        .await
        .ok()?
        .ok()?
}

fn check_auth_ip_rate_limit(
    state: &AppState,
    headers: &HeaderMap,
    peer_addr: Option<SocketAddr>,
) -> Result<(), (StatusCode, Json<Value>)> {
    let ip = extract_client_ip(headers, peer_addr, state.config.trust_proxy_headers);
    state
        .rate_limiter
        .check_and_consume(
            "auth_ip",
            &ip,
            state.config.ip_rate_limit_capacity,
            state.config.ip_rate_limit_refill_per_sec,
        )
        .map_err(|retry| {
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({
                    "ok": false,
                    "error": "rate_limited",
                    "retry_after_sec": retry,
                    "message": format!("请求过于频繁，请 {retry} 秒后再试")
                })),
            )
        })
}

fn check_account_rate_limit(
    state: &AppState,
    canonical: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    state
        .rate_limiter
        .check_and_consume(
            "auth_acct",
            canonical,
            state.config.account_rate_limit_capacity,
            state.config.account_rate_limit_refill_per_sec,
        )
        .map_err(|retry| {
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({
                    "ok": false,
                    "error": "rate_limited",
                    "retry_after_sec": retry,
                    "message": format!("该账号请求过于频繁，请 {retry} 秒后再试")
                })),
            )
        })
}

// ---------------------------------------------------------------------------
// Route Handlers
// ---------------------------------------------------------------------------

pub async fn providers(State(state): State<AppState>) -> Json<Value> {
    let google_idtoken = !state.config.google_client_id.trim().is_empty();
    let google_web = google_idtoken && !state.config.google_client_secret.trim().is_empty();
    let email_otp = !state.config.resend_api_key.trim().is_empty()
        && sol_safety::validate_outbound_url(
            &state.config.resend_api_url,
            state.config.allow_loopback_outbound_urls,
        )
        .is_ok();
    Json(json!({
        "ok": true,
        "phone_otp": false,
        "email_otp": email_otp,
        "username_password": true,
        "email_password_reset": email_otp,
        "quick_passcode": true,
        "wechat": false,
        "qq": false,
        "feishu": false,
        "google": google_idtoken,
        "google_web": google_web,
        "github": true,
        "sms_gateway": ""
    }))
}

pub async fn register(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<RegisterReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let Some((canonical, id_type, phone_masked, email)) =
        normalize_identifier(&req.identifier, &req.country_code)
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_identifier",
                "message": "请输入有效的手机号、邮箱地址或用户名（3–24 位字母开头）"
            })),
        );
    };

    if let Err(resp) = check_account_rate_limit(&state, &canonical) {
        return resp;
    }

    let pwd_chars = req.password.chars().count();
    if pwd_chars < MIN_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "weak_password",
                "message": format!("密码长度至少为 {MIN_PWD_LEN} 位字符")
            })),
        );
    }
    if req.password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "password_too_long",
                "message": format!("密码长度不能超过 {MAX_PWD_LEN} 位")
            })),
        );
    }

    let display_name_clean: String = req.display_name.trim().chars().take(24).collect();
    let resolved_name = if display_name_clean.is_empty() {
        default_display_name(&canonical, &id_type, &phone_masked)
    } else {
        display_name_clean
    };
    let uid = stable_uid(&id_type, &canonical);
    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let password = req.password;

    // Hash password under bounded concurrency semaphore with ZERO DB connection held.
    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let argon2_hash = match tokio::task::spawn_blocking(move || {
        let _permit = permit;
        hash_argon2id(&password)
    })
    .await
    {
        Ok(Ok(h)) => h,
        _ => return internal_error_json(),
    };

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let exists: Option<String> = tx
            .query_row(
                "SELECT uid FROM users WHERE identifier = ?1",
                params![canonical],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        if exists.is_some() {
            return Ok((
                StatusCode::CONFLICT,
                json!({
                    "ok": false,
                    "error": "account_exists",
                    "message": "该账号已注册，请直接切换到「密码登录」"
                }),
            ));
        }

        tx.execute(
            "INSERT INTO users (
                uid, identifier, identifier_type, provider, display_name,
                phone_masked, email, password_salt, password_hash,
                pbkdf2_iters, argon2_hash, plan, entitlements_json,
                created_at_ms, updated_at_ms
            ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, NULL, NULL, 0, ?8, ?9, ?10, ?11, ?12)",
            params![
                uid,
                canonical,
                id_type,
                id_type,
                resolved_name,
                phone_masked,
                email,
                argon2_hash,
                PLAN_FREE_DEEPSEEK,
                DEFAULT_ENTITLEMENTS_JSON,
                ts,
                ts
            ],
        )
        .map_err(|e| e.to_string())?;

        let (token, expires_at_ms) =
            issue_session_tx(&tx, &uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;

        let user = tx
            .query_row("SELECT * FROM users WHERE uid = ?1", params![uid], UserRow::from_row)
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let payload = user.to_payload(Some(token), Some(expires_at_ms));
        Ok((
            StatusCode::OK,
            serde_json::to_value(payload).map_err(|e| e.to_string())?,
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

/// Records an atomic password failure inside an `IMMEDIATE` transaction,
/// returning either `429 locked_out` or `401` with remaining attempts.
fn record_password_failure_tx(
    tx: &rusqlite::Transaction<'_>,
    identifier: &str,
    ts: i64,
    err_code: &str,
    err_msg: &str,
) -> Result<(StatusCode, Value), String> {
    let fail_row: Option<(i64, i64)> = tx
        .query_row(
            "SELECT count, locked_until_ms FROM login_failures WHERE identifier = ?1",
            params![identifier],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(|e| e.to_string())?;

    if let Some((_, locked_until)) = fail_row
        && locked_until > ts
    {
        let retry_sec = ((locked_until - ts + 999) / 1000).max(1);
        return Ok((
            StatusCode::TOO_MANY_REQUESTS,
            json!({
                "ok": false,
                "error": "locked_out",
                "retry_after_sec": retry_sec,
                "message": format!("密码错误次数过多，请 {retry_sec} 秒后再试")
            }),
        ));
    }

    let prev_cnt = fail_row.map(|(c, _)| c).unwrap_or(0);
    let new_cnt = prev_cnt + 1;
    if new_cnt >= MAX_FAILURES {
        let locked_until = ts.saturating_add(LOCKOUT_MS);
        tx.execute(
            "INSERT INTO login_failures (identifier, count, locked_until_ms, updated_at_ms)
             VALUES (?1, 0, ?2, ?3)
             ON CONFLICT(identifier) DO UPDATE SET
                count = 0,
                locked_until_ms = excluded.locked_until_ms,
                updated_at_ms = excluded.updated_at_ms",
            params![identifier, locked_until, ts],
        )
        .map_err(|e| e.to_string())?;
        return Ok((
            StatusCode::TOO_MANY_REQUESTS,
            json!({
                "ok": false,
                "error": "locked_out",
                "retry_after_sec": LOCKOUT_MS / 1000,
                "message": "密码错误次数过多，账号已临时锁定 5 分钟，请稍后再试"
            }),
        ));
    }

    tx.execute(
        "INSERT INTO login_failures (identifier, count, locked_until_ms, updated_at_ms)
         VALUES (?1, ?2, 0, ?3)
         ON CONFLICT(identifier) DO UPDATE SET
            count = excluded.count,
            locked_until_ms = 0,
            updated_at_ms = excluded.updated_at_ms",
        params![identifier, new_cnt, ts],
    )
    .map_err(|e| e.to_string())?;
    Ok((
        StatusCode::UNAUTHORIZED,
        json!({
            "ok": false,
            "error": err_code,
            "remaining_attempts": MAX_FAILURES - new_cnt,
            "message": err_msg
        }),
    ))
}

pub async fn login(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<LoginReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let Some((canonical, _id_type, _phone_masked, _email)) =
        normalize_identifier(&req.identifier, &req.country_code)
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_identifier",
                "message": "请输入有效的手机号、邮箱地址或用户名"
            })),
        );
    };

    if req.password.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "missing_password",
                "message": "请输入登录密码"
            })),
        );
    }
    if req.password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "password_too_long",
                "message": format!("密码长度不能超过 {MAX_PWD_LEN} 位")
            })),
        );
    }

    if let Err(resp) = check_account_rate_limit(&state, &canonical) {
        return resp;
    }

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let password = req.password;

    // Phase 1: Short DB read checkout -> fetch lockout status & user row, then DROP `conn`!
    let pre_pool = pool.clone();
    let pre_canonical = canonical.clone();
    let pre_res = tokio::task::spawn_blocking(
        move || -> Result<Result<Option<UserRow>, (StatusCode, Value)>, String> {
            let ts_pre = now_ms();
            let conn = pre_pool.get().map_err(|e| e.to_string())?;

            let pre_locked: Option<i64> = conn
                .query_row(
                    "SELECT locked_until_ms FROM login_failures WHERE identifier = ?1",
                    params![pre_canonical],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;

            if let Some(locked_until) = pre_locked
                && locked_until > ts_pre
            {
                let retry_sec = ((locked_until - ts_pre + 999) / 1000).max(1);
                return Ok(Err((
                    StatusCode::TOO_MANY_REQUESTS,
                    json!({
                        "ok": false,
                        "error": "locked_out",
                        "retry_after_sec": retry_sec,
                        "message": format!("密码错误次数过多，请 {retry_sec} 秒后再试")
                    }),
                )));
            }

            let user_opt: Option<UserRow> = conn
                .query_row(
                    "SELECT * FROM users WHERE identifier = ?1",
                    params![pre_canonical],
                    UserRow::from_row,
                )
                .optional()
                .map_err(|e| e.to_string())?;

            Ok(Ok(user_opt))
        },
    )
    .await;

    let user_opt = match pre_res {
        Ok(Ok(Ok(u))) => u,
        Ok(Ok(Err((code, body)))) => return (code, Json(body)),
        _ => return internal_error_json(),
    };

    // Phase 2: Bounded-concurrency CPU verification with ZERO SQLite connection held!
    // Always runs dummy Argon2id verification when user does not exist (eliminates timing oracle).
    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let user_for_verify = user_opt.clone();
    let verify_res = tokio::task::spawn_blocking(move || -> Result<(bool, Option<String>), String> {
        let _permit = permit;
        match &user_for_verify {
            Some(user) => {
                let (ok, needs_upgrade) = verify_user_password(user, &password);
                if ok && needs_upgrade {
                    Ok((true, Some(hash_argon2id(&password)?)))
                } else {
                    Ok((ok, None))
                }
            }
            None => {
                verify_dummy_password(&password);
                Ok((false, None))
            }
        }
    })
    .await;

    let (pwd_valid, upgrade_hash) = match verify_res {
        Ok(Ok(pair)) => pair,
        _ => return internal_error_json(),
    };

    // Phase 3: Re-acquire DB conn for short atomic IMMEDIATE lockout/upgrade/session tx!
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        let ts = now_ms();

        let locked_opt: Option<i64> = tx
            .query_row(
                "SELECT locked_until_ms FROM login_failures WHERE identifier = ?1",
                params![canonical],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        if let Some(locked_until) = locked_opt
            && locked_until > ts
        {
            let retry_sec = ((locked_until - ts + 999) / 1000).max(1);
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::TOO_MANY_REQUESTS,
                json!({
                    "ok": false,
                    "error": "locked_out",
                    "retry_after_sec": retry_sec,
                    "message": format!("密码错误次数过多，请 {retry_sec} 秒后再试")
                }),
            ));
        }

        if !pwd_valid {
            let resp = record_password_failure_tx(
                &tx,
                &canonical,
                ts,
                "invalid_credentials",
                "账号或密码错误，请核对后重试",
            )?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok(resp);
        }

        // Valid login: transparently upgrade legacy PBKDF2 to Argon2id if needed
        let user = user_opt.expect("user exists when pwd_valid is true");
        if let Some(new_hash) = upgrade_hash {
            tx.execute(
                "UPDATE users
                 SET argon2_hash = ?1, password_salt = NULL, password_hash = NULL, pbkdf2_iters = 0, updated_at_ms = ?2
                 WHERE uid = ?3 AND argon2_hash = ''",
                params![new_hash, ts, user.uid],
            )
            .map_err(|e| e.to_string())?;
        }

        tx.execute(
            "DELETE FROM login_failures WHERE identifier = ?1",
            params![canonical],
        )
        .map_err(|e| e.to_string())?;

        let (token, expires_at_ms) =
            issue_session_tx(&tx, &user.uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let payload = user.to_payload(Some(token), Some(expires_at_ms));
        Ok((
            StatusCode::OK,
            serde_json::to_value(payload).map_err(|e| e.to_string())?,
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

pub async fn me(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    let payload = sess.user.to_payload(None, Some(sess.expires_at_ms));
    match serde_json::to_value(payload) {
        Ok(v) => (StatusCode::OK, Json(v)),
        Err(_) => internal_error_json(),
    }
}

#[derive(Debug, Default, Deserialize)]
struct LogoutBody {
    #[serde(default)]
    all_devices: bool,
}

/// Rejects missing, invalid, revoked, or expired tokens with `401 Unauthorized`
/// so a revoked token can NEVER log out other active devices!
pub async fn logout(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Bytes,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    let parsed: LogoutBody = if body.is_empty() {
        LogoutBody::default()
    } else {
        serde_json::from_slice(&body).unwrap_or_default()
    };

    let pool = state.db.clone();
    let uid = sess.user.uid;
    let token_hash = sess.token_hash;
    let all_devices = parsed.all_devices;

    let res = tokio::task::spawn_blocking(move || -> Result<(), String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        if all_devices {
            tx.execute(
                "UPDATE sessions SET revoked = 1 WHERE uid = ?1",
                params![uid],
            )
            .map_err(|e| e.to_string())?;
        } else {
            tx.execute(
                "UPDATE sessions SET revoked = 1 WHERE token_hash = ?1",
                params![token_hash],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    })
    .await;

    match res {
        Ok(Ok(())) => (StatusCode::OK, Json(json!({ "ok": true }))),
        _ => internal_error_json(),
    }
}

pub async fn update_profile(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<UpdateProfileReq>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    let name = req.display_name.trim().to_string();
    let char_len = name.chars().count();
    if !(1..=24).contains(&char_len) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_display_name",
                "message": "昵称长度需在 1–24 个字符之间"
            })),
        );
    }

    let pool = state.db.clone();
    let uid = sess.user.uid;
    let name_ret = name.clone();
    let res = tokio::task::spawn_blocking(move || -> Result<(), String> {
        let conn = pool.get().map_err(|e| e.to_string())?;
        conn.execute(
            "UPDATE users SET display_name = ?1, updated_at_ms = ?2 WHERE uid = ?3",
            params![name, now_ms(), uid],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    })
    .await;

    match res {
        Ok(Ok(())) => (
            StatusCode::OK,
            Json(json!({ "ok": true, "display_name": name_ret })),
        ),
        _ => internal_error_json(),
    }
}

pub async fn change_password(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<ChangePasswordReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    if let Err(resp) = check_account_rate_limit(&state, &sess.user.identifier) {
        return resp;
    }

    if req.old_password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "password_too_long",
                "message": format!("密码长度不能超过 {MAX_PWD_LEN} 位")
            })),
        );
    }

    let new_chars = req.new_password.chars().count();
    if new_chars < MIN_PWD_LEN || req.new_password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_new_password",
                "message": format!("新密码长度需在 {MIN_PWD_LEN}–{MAX_PWD_LEN} 位之间")
            })),
        );
    }

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let user = sess.user;
    let old_pwd = req.old_password;
    let new_pwd = req.new_password;

    // Phase 1: Fast lockout pre-check (short DB read, dropped before hashing)
    let pre_pool = pool.clone();
    let pre_ident = user.identifier.clone();
    let pre_locked = tokio::task::spawn_blocking(move || -> Result<Option<(StatusCode, Value)>, String> {
        let ts_pre = now_ms();
        let conn = pre_pool.get().map_err(|e| e.to_string())?;
        let locked: Option<i64> = conn
            .query_row(
                "SELECT locked_until_ms FROM login_failures WHERE identifier = ?1",
                params![pre_ident],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if let Some(locked_until) = locked
            && locked_until > ts_pre
        {
            let retry_sec = ((locked_until - ts_pre + 999) / 1000).max(1);
            return Ok(Some((
                StatusCode::TOO_MANY_REQUESTS,
                json!({
                    "ok": false,
                    "error": "locked_out",
                    "retry_after_sec": retry_sec,
                    "message": format!("密码错误次数过多，请 {retry_sec} 秒后再试")
                }),
            )));
        }
        Ok(None)
    })
    .await;

    match pre_locked {
        Ok(Ok(Some((code, body)))) => return (code, Json(body)),
        Ok(Ok(None)) => {}
        _ => return internal_error_json(),
    }

    // Phase 2: Bounded CPU verify + hash under semaphore with ZERO DB connection held
    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let user_for_verify = user.clone();
    let verify_res = tokio::task::spawn_blocking(move || -> Result<Option<String>, String> {
        let _permit = permit;
        let (ok, _) = verify_user_password(&user_for_verify, &old_pwd);
        if !ok {
            return Ok(None);
        }
        let new_hash = hash_argon2id(&new_pwd)?;
        Ok(Some(new_hash))
    })
    .await;

    let new_hash_opt = match verify_res {
        Ok(Ok(h)) => h,
        _ => return internal_error_json(),
    };

    // Phase 3: Atomic IMMEDIATE transaction for lockout tracking or password/session rotation
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let Some(new_hash) = new_hash_opt else {
            let resp = record_password_failure_tx(
                &tx,
                &user.identifier,
                ts,
                "invalid_password",
                "原密码不正确，请重新输入",
            )?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok(resp);
        };

        tx.execute(
            "DELETE FROM login_failures WHERE identifier = ?1",
            params![user.identifier],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE users
             SET argon2_hash = ?1, password_salt = NULL, password_hash = NULL, pbkdf2_iters = 0, updated_at_ms = ?2
             WHERE uid = ?3",
            params![new_hash, ts, user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE sessions SET revoked = 1 WHERE uid = ?1",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        let (new_token, expires_at_ms) =
            issue_session_tx(&tx, &user.uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        Ok((
            StatusCode::OK,
            json!({
                "ok": true,
                "token": new_token,
                "expires_at_ms": expires_at_ms
            }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

pub async fn delete_account(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    body: Bytes,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    if let Err(resp) = check_account_rate_limit(&state, &sess.user.identifier) {
        return resp;
    }

    let req: DeleteAccountReq = if body.is_empty() {
        DeleteAccountReq {
            password: String::new(),
        }
    } else {
        serde_json::from_slice(&body).unwrap_or(DeleteAccountReq {
            password: String::new(),
        })
    };

    if req.password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "password_too_long",
                "message": format!("密码长度不能超过 {MAX_PWD_LEN} 位")
            })),
        );
    }

    let pool = state.db.clone();
    let user = sess.user;
    let password = req.password;

    if (user.provider == "phone" || user.provider == "email" || user.provider == "username") && user.has_password() {
        // Phase 1: Lockout pre-check (short DB read, dropped before hashing)
        let pre_pool = pool.clone();
        let pre_ident = user.identifier.clone();
        let pre_locked =
            tokio::task::spawn_blocking(move || -> Result<Option<(StatusCode, Value)>, String> {
                let ts_pre = now_ms();
                let conn = pre_pool.get().map_err(|e| e.to_string())?;
                let locked: Option<i64> = conn
                    .query_row(
                        "SELECT locked_until_ms FROM login_failures WHERE identifier = ?1",
                        params![pre_ident],
                        |r| r.get(0),
                    )
                    .optional()
                    .map_err(|e| e.to_string())?;
                if let Some(locked_until) = locked
                    && locked_until > ts_pre
                {
                    let retry_sec = ((locked_until - ts_pre + 999) / 1000).max(1);
                    return Ok(Some((
                        StatusCode::TOO_MANY_REQUESTS,
                        json!({
                            "ok": false,
                            "error": "locked_out",
                            "retry_after_sec": retry_sec,
                            "message": format!("密码错误次数过多，请 {retry_sec} 秒后再试")
                        }),
                    )));
                }
                Ok(None)
            })
            .await;

        match pre_locked {
            Ok(Ok(Some((code, body)))) => return (code, Json(body)),
            Ok(Ok(None)) => {}
            _ => return internal_error_json(),
        }

        // Phase 2: Bounded CPU password verification under semaphore with ZERO DB conn held
        let permit = match state.password_hash_sem.clone().acquire_owned().await {
            Ok(p) => p,
            Err(_) => return internal_error_json(),
        };
        let user_for_verify = user.clone();
        let pwd_ok = match tokio::task::spawn_blocking(move || {
            let _permit = permit;
            verify_user_password(&user_for_verify, &password).0
        })
        .await
        {
            Ok(ok) => ok,
            Err(_) => return internal_error_json(),
        };

        if !pwd_ok {
            let fail_pool = pool.clone();
            let fail_ident = user.identifier.clone();
            let fail_res =
                tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
                    let ts = now_ms();
                    let mut conn = fail_pool.get().map_err(|e| e.to_string())?;
                    let tx = conn
                        .transaction_with_behavior(TransactionBehavior::Immediate)
                        .map_err(|e| e.to_string())?;
                    let resp = record_password_failure_tx(
                        &tx,
                        &fail_ident,
                        ts,
                        "invalid_password",
                        "密码校验未通过，无法注销账号",
                    )?;
                    tx.commit().map_err(|e| e.to_string())?;
                    Ok(resp)
                })
                .await;
            return match fail_res {
                Ok(Ok((code, body))) => (code, Json(body)),
                _ => internal_error_json(),
            };
        }
    }

    // Phase 3: Delete user & ALL user-owned social/plugin state so re-registration
    // never inherits deleted user state.
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        // Decrement counters for reactions/replies this user made on other posts
        tx.execute(
            "UPDATE social_posts
             SET like_count = MAX(0, COALESCE(like_count, 0) - 1)
             WHERE id IN (SELECT post_id FROM social_likes WHERE uid = ?1)",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE social_posts
             SET repost_count = MAX(0, COALESCE(repost_count, 0) - 1)
             WHERE id IN (SELECT post_id FROM social_reposts WHERE uid = ?1)",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE social_posts
             SET reply_count = MAX(0, COALESCE(reply_count, 0) - 1)
             WHERE id IN (
                 SELECT parent_post_id FROM social_posts
                 WHERE author_uid = ?1 AND COALESCE(parent_post_id, '') != ''
             )",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;

        // Remove reactions/reports referencing this user or their posts
        tx.execute(
            "DELETE FROM social_likes
             WHERE uid = ?1 OR post_id IN (SELECT id FROM social_posts WHERE author_uid = ?1)",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM social_reposts
             WHERE uid = ?1 OR post_id IN (SELECT id FROM social_posts WHERE author_uid = ?1)",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM social_reports
             WHERE reporter_uid = ?1 OR post_id IN (SELECT id FROM social_posts WHERE author_uid = ?1)",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;

        tx.execute("DELETE FROM social_posts WHERE author_uid = ?1", params![user.uid])
            .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM social_follows WHERE follower_uid = ?1 OR target_uid = ?1",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM social_bump_friends WHERE uid_a = ?1 OR uid_b = ?1",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;

        // Release plugin ownership so a re-registered account cannot inherit prior ownership
        tx.execute(
            "UPDATE plaza_plugins SET owner_uid = '' WHERE owner_uid = ?1",
            params![user.uid],
        )
        .map_err(|e| e.to_string())?;

        tx.execute("DELETE FROM sessions WHERE uid = ?1", params![user.uid])
            .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM login_failures WHERE identifier = ?1",
            params![user.identifier],
        )
        .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM users WHERE uid = ?1", params![user.uid])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        Ok((
            StatusCode::OK,
            json!({ "ok": true, "message": "账号已永久注销" }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

// ---------------------------------------------------------------------------
// OAuth (Google FAIL-CLOSED + GitHub real API verification)
// ---------------------------------------------------------------------------

fn upsert_oauth_user_sync(
    conn: &mut DbConn,
    provider: &str,
    subject: &str,
    email: &str,
    display_name: &str,
    device_hint: &str,
    session_ttl_ms: i64,
) -> Result<UserPayload, String> {
    let clean_prov: String = provider
        .trim()
        .to_lowercase()
        .chars()
        .filter(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == '_' || *c == '-')
        .collect();
    let clean_prov = if clean_prov.is_empty() {
        "google".to_string()
    } else {
        clean_prov
    };
    let clean_sub = subject.trim().to_lowercase();
    let clean_email = email.trim().to_lowercase();
    let clean_name: String = display_name.trim().chars().take(24).collect();
    if clean_sub.is_empty() {
        return Err("empty oauth subject".to_string());
    }

    let canonical = format!("oauth:{clean_prov}:{clean_sub}");
    let default_uid = stable_uid(&clean_prov, &clean_sub);
    let resolved_name = if !clean_name.is_empty() {
        clean_name
    } else if let Some((local, _)) = clean_email.split_once('@') {
        let s: String = local.chars().take(24).collect();
        if s.is_empty() {
            format!("{clean_prov} 用户")
        } else {
            s
        }
    } else {
        let s: String = clean_sub.chars().take(24).collect();
        if s.is_empty() {
            format!("{clean_prov} 用户")
        } else {
            s
        }
    };

    let ts = now_ms();
    let tx = conn
        .transaction_with_behavior(TransactionBehavior::Immediate)
        .map_err(|e| e.to_string())?;

    let existing: Option<UserRow> = tx
        .query_row(
            "SELECT * FROM users
             WHERE (oauth_provider = ?1 AND oauth_subject = ?2)
                OR identifier = ?3
                OR (?4 != '' AND provider = ?1 AND oauth_subject = '' AND lower(email) = ?4)
             ORDER BY CASE
                WHEN oauth_provider = ?1 AND oauth_subject = ?2 THEN 0
                WHEN identifier = ?3 THEN 1
                ELSE 2
             END
             LIMIT 1",
            params![clean_prov, clean_sub, canonical, clean_email],
            UserRow::from_row,
        )
        .optional()
        .map_err(|e| e.to_string())?;

    let uid = match existing {
        None => {
            tx.execute(
                "INSERT INTO users (
                    uid, identifier, identifier_type, provider, display_name,
                    phone_masked, email, password_salt, password_hash,
                    pbkdf2_iters, oauth_provider, oauth_subject, argon2_hash,
                    plan, entitlements_json, created_at_ms, updated_at_ms
                ) VALUES (?1, ?2, ?3, ?4, ?5, '', ?6, NULL, NULL, 0, ?7, ?8, '', ?9, ?10, ?11, ?12)",
                params![
                    default_uid,
                    canonical,
                    clean_prov,
                    clean_prov,
                    resolved_name,
                    clean_email,
                    clean_prov,
                    clean_sub,
                    PLAN_FREE_DEEPSEEK,
                    DEFAULT_ENTITLEMENTS_JSON,
                    ts,
                    ts
                ],
            )
            .map_err(|e| e.to_string())?;
            default_uid
        }
        Some(row) => {
            let new_email = if row.email.is_empty() {
                clean_email
            } else {
                row.email.clone()
            };
            let new_op = if row.oauth_provider.is_empty() {
                clean_prov
            } else {
                row.oauth_provider.clone()
            };
            let new_osub = if row.oauth_subject.is_empty() {
                clean_sub
            } else {
                row.oauth_subject.clone()
            };
            let new_name = if row.display_name.is_empty() {
                resolved_name
            } else {
                row.display_name.clone()
            };
            if new_email != row.email
                || new_op != row.oauth_provider
                || new_osub != row.oauth_subject
                || new_name != row.display_name
            {
                tx.execute(
                    "UPDATE users SET email = ?1, oauth_provider = ?2, oauth_subject = ?3, display_name = ?4, updated_at_ms = ?5 WHERE uid = ?6",
                    params![new_email, new_op, new_osub, new_name, ts, row.uid],
                )
                .map_err(|e| e.to_string())?;
            }
            row.uid
        }
    };

    let (token, expires_at_ms) =
        issue_session_tx(&tx, &uid, device_hint, ts, session_ttl_ms).map_err(|e| e.to_string())?;
    let user = tx
        .query_row("SELECT * FROM users WHERE uid = ?1", params![uid], UserRow::from_row)
        .map_err(|e| e.to_string())?;
    tx.commit().map_err(|e| e.to_string())?;

    Ok(user.to_payload(Some(token), Some(expires_at_ms)))
}

fn is_truthy_json(val: Option<&Value>) -> bool {
    match val {
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_i64() == Some(1),
        Some(Value::String(s)) => matches!(s.trim().to_lowercase().as_str(), "true" | "1"),
        _ => false,
    }
}

/// `POST /v1/auth/oauth/google/idtoken`
/// FAIL-CLOSED when `GOOGLE_CLIENT_ID` is empty (returns 503 `google_oauth_unconfigured`).
pub async fn google_idtoken(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<GoogleIdTokenReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    // FAIL-CLOSED: NEVER skip `aud` verification when GOOGLE_CLIENT_ID is unset!
    let expected_aud = state.config.google_client_id.trim();
    if expected_aud.is_empty() {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "google_oauth_unconfigured",
                "message": "服务端暂未完成 Google 登录凭据配置，请先使用手机号或邮箱登录"
            })),
        );
    }

    let tok = req.id_token.trim();
    if tok.len() < 20 || tok.len() > 8192 {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "ok": false,
                "error": "invalid_google_id_token",
                "message": "Google 身份令牌格式无效"
            })),
        );
    }

    let resp = match state
        .http_client
        .get(&state.config.google_tokeninfo_url)
        .query(&[("id_token", tok)])
        .header(header::ACCEPT, "application/json")
        .header(header::USER_AGENT, "SolNext-Server/0.4")
        .send()
        .await
    {
        Ok(r) if r.status().is_success() => r,
        _ => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({
                    "ok": false,
                    "error": "invalid_google_id_token",
                    "message": "Google 身份令牌校验失败或已过期，请重新登录"
                })),
            );
        }
    };

    let info: Value = match resp.json().await {
        Ok(v) => v,
        Err(_) => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({
                    "ok": false,
                    "error": "invalid_google_id_token",
                    "message": "Google 身份令牌响应解析失败"
                })),
            );
        }
    };

    let sub = info.get("sub").and_then(Value::as_str).unwrap_or("").trim().to_string();
    let email = info
        .get("email")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_lowercase();
    let aud = info.get("aud").and_then(Value::as_str).unwrap_or("").trim();
    let email_verified = is_truthy_json(info.get("email_verified"));
    let name = info
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .chars()
        .take(24)
        .collect::<String>();

    let aud_ok = aud.len() == expected_aud.len()
        && bool::from(aud.as_bytes().ct_eq(expected_aud.as_bytes()));
    if sub.is_empty() || email.is_empty() || !email_verified || !aud_ok {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "ok": false,
                "error": "invalid_google_id_token",
                "message": "Google 身份令牌校验失败（aud 或邮箱验证不匹配）"
            })),
        );
    }

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;

    let res = tokio::task::spawn_blocking(move || -> Result<UserPayload, String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        upsert_oauth_user_sync(&mut conn, "google", &sub, &email, &name, &device_hint, ttl)
    })
    .await;

    match res {
        Ok(Ok(payload)) => match serde_json::to_value(payload) {
            Ok(v) => (StatusCode::OK, Json(v)),
            Err(_) => internal_error_json(),
        },
        _ => internal_error_json(),
    }
}

#[derive(Debug, Deserialize)]
pub struct LegacyOAuthReq {
    #[serde(default)]
    pub provider: String,
    #[serde(default)]
    pub id_token: String,
    #[serde(default)]
    pub access_token: String,
}

/// Legacy compatibility route `POST /v1/auth/oauth` — strictly delegates to verified Google/GitHub handlers.
pub async fn legacy_oauth(
    State(state): State<AppState>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<LegacyOAuthReq>,
) -> (StatusCode, Json<Value>) {
    match req.provider.trim().to_lowercase().as_str() {
        "" | "google" => {
            google_idtoken(
                State(state),
                connect_info,
                headers,
                Json(GoogleIdTokenReq {
                    id_token: req.id_token,
                }),
            )
            .await
        }
        "github" => {
            github_oauth(
                State(state),
                connect_info,
                headers,
                Json(GithubTokenReq {
                    access_token: req.access_token,
                }),
            )
            .await
        }
        _ => (
            StatusCode::FORBIDDEN,
            Json(json!({
                "ok": false,
                "error": "oauth_web_required",
                "message": "请通过已验证的第三方登录方式完成授权"
            })),
        ),
    }
}

#[derive(Debug, Deserialize)]
pub struct GoogleStartQuery {
    #[serde(default)]
    pub state: String,
}

/// `GET /v1/auth/oauth/google/start` — FAIL-CLOSED if Google OAuth credentials are unset.
pub async fn google_start(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Query(q): Query<GoogleStartQuery>,
) -> Response {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp.into_response();
    }
    if state.config.google_client_id.trim().is_empty()
        || state.config.google_client_secret.trim().is_empty()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "google_oauth_unconfigured",
                "message": "服务端暂未完成 Google 登录凭据配置，请先使用手机号或邮箱登录"
            })),
        )
            .into_response();
    }

    let client_state: String = q.state.trim().chars().take(256).collect();
    let pool = state.db.clone();
    let server_state = match tokio::task::spawn_blocking(move || -> Result<String, String> {
        let st = random_hex(24)?;
        let ts = now_ms();
        let exp = ts.saturating_add(OAUTH_STATE_TTL_MS);
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM oauth_states WHERE expires_at_ms < ?1", params![ts])
            .map_err(|e| e.to_string())?;
        tx.execute(
            "INSERT INTO oauth_states (server_state, client_state, provider, created_at_ms, expires_at_ms)
             VALUES (?1, ?2, 'google', ?3, ?4)",
            params![st, client_state, ts, exp],
        )
        .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(st)
    })
    .await
    {
        Ok(Ok(s)) => s,
        _ => return internal_error_json().into_response(),
    };

    let mut auth_url = match url::Url::parse("https://accounts.google.com/o/oauth2/v2/auth") {
        Ok(u) => u,
        Err(_) => return internal_error_json().into_response(),
    };
    auth_url
        .query_pairs_mut()
        .append_pair("client_id", state.config.google_client_id.trim())
        .append_pair("redirect_uri", state.config.google_redirect_uri.trim())
        .append_pair("response_type", "code")
        .append_pair("scope", "openid email profile")
        .append_pair("state", &server_state)
        .append_pair("prompt", "select_account");

    Redirect::temporary(auth_url.as_str()).into_response()
}

#[derive(Debug, Deserialize)]
pub struct GoogleCallbackQuery {
    #[serde(default)]
    pub code: String,
    #[serde(default)]
    pub state: String,
    #[serde(default)]
    pub error: String,
}

fn escape_html(raw: &str) -> String {
    raw.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#39;")
}

fn render_oauth_trampoline_html(
    deep_link: &str,
    title: &str,
    subtitle: &str,
    is_error: bool,
) -> String {
    let esc_link = escape_html(deep_link);
    let js_link = serde_json::to_string(deep_link).unwrap_or_else(|_| "\"\"".to_string());
    let esc_title = escape_html(title);
    let esc_sub = escape_html(subtitle);
    let accent = if is_error { "#ef4444" } else { "#10b981" };
    let icon = if is_error { "!" } else { "✓" };
    let btn_text = if is_error {
        "返回 Sol Next"
    } else {
        "打开 Sol Next 完成登录"
    };
    format!(
        r#"<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{esc_title} · Sol Next</title>
<meta http-equiv="refresh" content="0;url={esc_link}">
<style>
  body {{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
          font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;
          background:#0b0f17; color:#f3f4f6; padding:24px; box-sizing:border-box; }}
  .card {{ max-width:420px; width:100%; background:#141b29; border:1px solid rgba(255,255,255,.1);
           border-radius:20px; padding:28px 24px; text-align:center; box-shadow:0 20px 50px rgba(0,0,0,.45); }}
  .dot {{ width:52px; height:52px; border-radius:50%; background:{accent}; color:#fff;
          display:inline-flex; align-items:center; justify-content:center; font-size:26px; margin-bottom:14px; }}
  h1 {{ font-size:20px; margin:0 0 8px; font-weight:600; }}
  p {{ font-size:14px; color:#9ca3af; line-height:1.6; margin:0 0 22px; }}
  a.btn {{ display:block; padding:14px 18px; border-radius:12px; background:#f472b6; color:#0b0f17;
           font-weight:700; text-decoration:none; font-size:15px; }}
</style>
</head>
<body>
  <div class="card">
    <div class="dot">{icon}</div>
    <h1>{esc_title}</h1>
    <p>{esc_sub}</p>
    <a class="btn" id="openApp" href="{esc_link}">{btn_text}</a>
  </div>
  <script>
    try {{ window.location.replace({js_link}); }} catch (e) {{}}
    setTimeout(function() {{ try {{ window.location.href = {js_link}; }} catch (e) {{}} }}, 350);
  </script>
</body>
</html>"#
    )
}

/// `GET /v1/auth/oauth/google/callback`
pub async fn google_callback(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Query(q): Query<GoogleCallbackQuery>,
) -> Response {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp.into_response();
    }
    if state.config.google_client_id.trim().is_empty()
        || state.config.google_client_secret.trim().is_empty()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "google_oauth_unconfigured",
                "message": "服务端暂未完成 Google 登录凭据配置"
            })),
        )
            .into_response();
    }

    let server_state = q.state.trim().to_string();
    let pool = state.db.clone();
    let client_state_opt = match tokio::task::spawn_blocking(move || -> Result<Option<String>, String> {
        if server_state.is_empty() {
            return Ok(None);
        }
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        let row: Option<(String, i64)> = tx
            .query_row(
                "SELECT client_state, expires_at_ms FROM oauth_states WHERE server_state = ?1 AND provider = 'google'",
                params![server_state],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM oauth_states WHERE server_state = ?1 OR expires_at_ms < ?2",
            params![server_state, ts],
        )
        .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        match row {
            Some((cs, exp)) if exp >= ts => Ok(Some(cs)),
            _ => Ok(None),
        }
    })
    .await
    {
        Ok(Ok(v)) => v,
        _ => return internal_error_json().into_response(),
    };

    let Some(client_state) = client_state_opt else {
        let html = render_oauth_trampoline_html(
            "solnext://auth/session?provider=google&error=invalid_state",
            "授权状态已失效",
            "请返回 Sol Next 重新点击 Google 登录。",
            true,
        );
        return (StatusCode::BAD_REQUEST, Html(html)).into_response();
    };

    let build_dl = |params_list: &[(&str, &str)]| -> String {
        let mut u = url::Url::parse("solnext://auth/session").expect("valid deep link");
        {
            let mut qp = u.query_pairs_mut();
            for (k, v) in params_list {
                qp.append_pair(k, v);
            }
            if !client_state.is_empty() {
                qp.append_pair("state", &client_state);
            }
        }
        u.to_string()
    };

    let err_str = q.error.trim();
    let code_str = q.code.trim();
    if !err_str.is_empty() || code_str.is_empty() {
        let safe_err: String = if err_str.is_empty() {
            "cancelled".to_string()
        } else {
            err_str.chars().take(48).collect()
        };
        let dl = build_dl(&[("provider", "google"), ("error", &safe_err)]);
        let html = render_oauth_trampoline_html(
            &dl,
            "Google 登录未完成",
            "你已取消授权或未返回授权码，点击下方按钮返回 Sol Next。",
            true,
        );
        return (StatusCode::OK, Html(html)).into_response();
    }

    // Exchange authorization code for access token
    let tok_resp = state
        .http_client
        .post(&state.config.google_token_url)
        .header(header::ACCEPT, "application/json")
        .header(header::USER_AGENT, "SolNext-Server/0.4")
        .form(&[
            ("code", code_str),
            ("client_id", state.config.google_client_id.trim()),
            ("client_secret", state.config.google_client_secret.trim()),
            ("redirect_uri", state.config.google_redirect_uri.trim()),
            ("grant_type", "authorization_code"),
        ])
        .send()
        .await;

    let access_token = match tok_resp {
        Ok(r) if r.status().is_success() => r
            .json::<Value>()
            .await
            .ok()
            .and_then(|v| v.get("access_token").and_then(Value::as_str).map(str::to_string))
            .unwrap_or_default(),
        _ => String::new(),
    };

    if access_token.is_empty() {
        let dl = build_dl(&[("provider", "google"), ("error", "token_exchange_failed")]);
        let html = render_oauth_trampoline_html(
            &dl,
            "Google 验证失败",
            "未能换取 Google 账号信息，请返回 Sol Next 重试。",
            true,
        );
        return (StatusCode::BAD_GATEWAY, Html(html)).into_response();
    }

    let uinfo_resp = state
        .http_client
        .get(&state.config.google_userinfo_url)
        .header(header::AUTHORIZATION, format!("Bearer {access_token}"))
        .header(header::ACCEPT, "application/json")
        .header(header::USER_AGENT, "SolNext-Server/0.4")
        .send()
        .await;

    let uinfo: Value = match uinfo_resp {
        Ok(r) if r.status().is_success() => match r.json().await {
            Ok(v) => v,
            Err(_) => Value::Null,
        },
        _ => Value::Null,
    };

    let sub = uinfo.get("sub").and_then(Value::as_str).unwrap_or("").trim().to_string();
    let email = uinfo
        .get("email")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_lowercase();
    let ev = is_truthy_json(uinfo.get("email_verified"));
    let name: String = uinfo
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .chars()
        .take(24)
        .collect();

    if sub.is_empty() || email.is_empty() || !ev {
        let dl = build_dl(&[("provider", "google"), ("error", "token_exchange_failed")]);
        let html = render_oauth_trampoline_html(
            &dl,
            "Google 验证失败",
            "Google 账号邮箱未验证，请返回 Sol Next 重试。",
            true,
        );
        return (StatusCode::BAD_GATEWAY, Html(html)).into_response();
    }

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let payload_res = tokio::task::spawn_blocking(move || -> Result<UserPayload, String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        upsert_oauth_user_sync(&mut conn, "google", &sub, &email, &name, &device_hint, ttl)
    })
    .await;

    let tok = match payload_res {
        Ok(Ok(p)) => p.token.unwrap_or_default(),
        _ => String::new(),
    };
    if tok.is_empty() {
        let dl = build_dl(&[("provider", "google"), ("error", "session_issue_failed")]);
        let html = render_oauth_trampoline_html(
            &dl,
            "登录会话创建失败",
            "请返回 Sol Next 重试。",
            true,
        );
        return (StatusCode::INTERNAL_SERVER_ERROR, Html(html)).into_response();
    }

    let dl = build_dl(&[("token", &tok), ("provider", "google")]);
    let html = render_oauth_trampoline_html(
        &dl,
        "Google 授权成功",
        "正在自动跳回 Sol Next；如未自动跳转，请点击下方按钮。",
        false,
    );
    (StatusCode::OK, Html(html)).into_response()
}

/// `POST /v1/auth/oauth/github`
/// Verifies a real GitHub `access_token` against `https://api.github.com/user`
/// and NEVER trusts any self-asserted subject from the client.
pub async fn github_oauth(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<GithubTokenReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let access_token = req.access_token.trim();
    if access_token.len() < 10 || access_token.len() > 4096 {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "ok": false,
                "error": "github_token_required",
                "message": "需要有效的 GitHub access_token"
            })),
        );
    }

    let resp = match state
        .http_client
        .get(&state.config.github_user_api_url)
        .header(header::AUTHORIZATION, format!("Bearer {access_token}"))
        .header(header::ACCEPT, "application/vnd.github+json")
        .header(header::USER_AGENT, "SolNext-Server/0.4")
        .send()
        .await
    {
        Ok(r) if r.status().is_success() => r,
        _ => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({
                    "ok": false,
                    "error": "invalid_github_token",
                    "message": "GitHub access_token 校验失败"
                })),
            );
        }
    };

    let gh: Value = match resp.json().await {
        Ok(v) => v,
        Err(_) => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({
                    "ok": false,
                    "error": "invalid_github_token",
                    "message": "GitHub 用户响应解析失败"
                })),
            );
        }
    };

    let gh_id = gh.get("id").and_then(Value::as_u64).unwrap_or(0);
    if gh_id == 0 {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "ok": false,
                "error": "invalid_github_token",
                "message": "GitHub 账号标识无效"
            })),
        );
    }

    let sub = gh_id.to_string();
    let login = gh.get("login").and_then(Value::as_str).unwrap_or("").trim();
    let name_raw = gh.get("name").and_then(Value::as_str).unwrap_or("").trim();
    let display_name: String = if !name_raw.is_empty() { name_raw } else { login }
        .chars()
        .take(24)
        .collect();
    let email = gh
        .get("email")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_lowercase();

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;

    let res = tokio::task::spawn_blocking(move || -> Result<UserPayload, String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        upsert_oauth_user_sync(&mut conn, "github", &sub, &email, &display_name, &device_hint, ttl)
    })
    .await;

    match res {
        Ok(Ok(payload)) => match serde_json::to_value(payload) {
            Ok(v) => (StatusCode::OK, Json(v)),
            Err(_) => internal_error_json(),
        },
        _ => internal_error_json(),
    }
}

pub async fn sub2_entitlement() -> Json<Value> {
    Json(json!({ "ok": true, "enabled": false }))
}

pub async fn otp_unconfigured() -> (StatusCode, Json<Value>) {
    (
        StatusCode::SERVICE_UNAVAILABLE,
        Json(json!({
            "ok": false,
            "error": "otp_not_configured",
            "message": "服务端暂未开启短信验证码通道，请使用邮箱验证码、密码登录、用户名注册或一键通行码"
        })),
    )
}

#[derive(Debug, Deserialize)]
pub struct ResetPasswordEmailReq {
    #[serde(default)]
    pub identifier: String,
    #[serde(default)]
    pub email: String,
    #[serde(default)]
    pub code: String,
    #[serde(default)]
    pub new_password: String,
}

#[derive(Debug, Deserialize)]
pub struct QuickStartReq {
    #[serde(default)]
    pub display_name: String,
}

#[derive(Debug, Deserialize)]
pub struct PasscodeLoginReq {
    #[serde(default)]
    pub passcode: String,
}

const PASSCODE_ALPHABET: &[u8; 32] = b"23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

fn generate_quick_passcode() -> Result<(String, String, String), String> {
    let mut raw = [0u8; 16];
    getrandom::getrandom(&mut raw).map_err(|e| format!("csprng error: {e}"))?;
    let mut chars = String::with_capacity(16);
    for b in raw {
        chars.push(PASSCODE_ALPHABET[(b & 0x1F) as usize] as char);
    }
    let formatted = format!(
        "SOL-{}-{}-{}-{}",
        &chars[0..4],
        &chars[4..8],
        &chars[8..12],
        &chars[12..16]
    );
    let canonical_secret = format!("SOL{chars}");
    let lookup_id = format!("pass:{}", chars[0..8].to_lowercase());
    Ok((formatted, canonical_secret, lookup_id))
}

/// Normalizes a user-entered passcode (with or without `SOL-` prefix / hyphens / spaces).
/// Returns `(canonical_secret, lookup_identifier)`.
pub fn normalize_passcode(raw: &str) -> Option<(String, String)> {
    let cleaned: String = raw
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '-' && *c != '_')
        .map(|c| c.to_ascii_uppercase())
        .collect();
    let body = cleaned.strip_prefix("SOL").unwrap_or(&cleaned);
    if body.len() != 16 {
        return None;
    }
    if !body.bytes().all(|b| PASSCODE_ALPHABET.contains(&b)) {
        return None;
    }
    let canonical_secret = format!("SOL{body}");
    let lookup_id = format!("pass:{}", body[0..8].to_lowercase());
    Some((canonical_secret, lookup_id))
}

/// `POST /v1/auth/password/reset`
/// Resets an existing email account's password using a verified single-use 6-digit email OTP,
/// revokes prior sessions, and returns a fresh session token.
pub async fn reset_password_with_email_code(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<ResetPasswordEmailReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }
    let email_otp_ready = !state.config.resend_api_key.trim().is_empty()
        && sol_safety::validate_outbound_url(
            &state.config.resend_api_url,
            state.config.allow_loopback_outbound_urls,
        )
        .is_ok();
    if !email_otp_ready {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "email_otp_not_configured",
                "message": "邮箱验证码服务暂未配置，暂时无法通过邮箱重置密码"
            })),
        );
    }

    let raw_email = if !req.email.trim().is_empty() {
        &req.email
    } else {
        &req.identifier
    };
    let Some(email) = normalize_otp_email(raw_email) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_email",
                "message": "请输入有效的邮箱地址以重置密码"
            })),
        );
    };
    if let Err(resp) = check_account_rate_limit(&state, &email) {
        return resp;
    }

    let code = req.code.trim().to_string();
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_code",
                "message": "请输入 6 位数字邮箱验证码"
            })),
        );
    }
    let pwd_chars = req.new_password.chars().count();
    if pwd_chars < MIN_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "weak_password",
                "message": format!("新密码长度至少为 {MIN_PWD_LEN} 位字符")
            })),
        );
    }
    if req.new_password.len() > MAX_PWD_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "password_too_long",
                "message": format!("新密码长度不能超过 {MAX_PWD_LEN} 位")
            })),
        );
    }

    // Phase 1: Quick pre-check that a live unconsumed OTP row exists before burning Argon2id CPU.
    let pre_pool = state.db.clone();
    let pre_email = email.clone();
    let pre_ok = tokio::task::spawn_blocking(move || -> Result<Option<(StatusCode, Value)>, String> {
        let ts = now_ms();
        let conn = pre_pool.get().map_err(|e| e.to_string())?;
        let row: Option<(String, i64, i64)> = conn
            .query_row(
                "SELECT code_hash, expires_at_ms, attempts FROM email_otp_codes WHERE email = ?1",
                params![pre_email],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let Some((stored_hash, expires_at_ms, attempts)) = row else {
            return Ok(Some((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_or_expired_code",
                    "message": "验证码无效或已过期，请重新获取"
                }),
            )));
        };
        if expires_at_ms <= ts || stored_hash.is_empty() {
            return Ok(Some((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "code_expired",
                    "message": "验证码已过期，请重新获取"
                }),
            )));
        }
        if attempts >= EMAIL_OTP_MAX_ATTEMPTS {
            return Ok(Some((
                StatusCode::TOO_MANY_REQUESTS,
                json!({
                    "ok": false,
                    "error": "too_many_attempts",
                    "message": "验证码错误次数过多，请重新获取"
                }),
            )));
        }
        Ok(None)
    })
    .await;

    match pre_ok {
        Ok(Ok(Some((st, body)))) => return (st, Json(body)),
        Ok(Ok(None)) => {}
        _ => return internal_error_json(),
    }

    // Phase 2: Hash new password under bounded concurrency semaphore with ZERO DB conn held.
    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let new_pwd = req.new_password;
    let new_argon2 = match tokio::task::spawn_blocking(move || {
        let _permit = permit;
        hash_argon2id(&new_pwd)
    })
    .await
    {
        Ok(Ok(h)) => h,
        _ => return internal_error_json(),
    };

    // Phase 3: Atomic OTP verify + consume + password update + session rotation.
    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let row_opt: Option<(String, String, i64, i64)> = tx
            .query_row(
                "SELECT code_hash, salt, expires_at_ms, attempts FROM email_otp_codes WHERE email = ?1",
                params![email],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let Some((stored_hash, salt, expires_at_ms, attempts)) = row_opt else {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_or_expired_code",
                    "message": "验证码无效或已过期，请重新获取"
                }),
            ));
        };
        if expires_at_ms <= ts {
            tx.execute("DELETE FROM email_otp_codes WHERE email = ?1", params![email])
                .map_err(|e| e.to_string())?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "code_expired",
                    "message": "验证码已过期，请重新获取"
                }),
            ));
        }
        if attempts >= EMAIL_OTP_MAX_ATTEMPTS || stored_hash.is_empty() {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::TOO_MANY_REQUESTS,
                json!({
                    "ok": false,
                    "error": "too_many_attempts",
                    "message": "验证码错误次数过多或已失效，请重新获取"
                }),
            ));
        }

        let expected_bytes = hex::decode(&stored_hash).ok();
        let actual_bytes = hash_email_otp_bytes(&salt, &code);
        let matched = expected_bytes
            .as_deref()
            .filter(|b| b.len() == actual_bytes.len())
            .is_some_and(|b| bool::from(b.ct_eq(&actual_bytes)));

        if !matched {
            let new_attempts = attempts + 1;
            if new_attempts >= EMAIL_OTP_MAX_ATTEMPTS {
                tx.execute(
                    "UPDATE email_otp_codes SET code_hash = '', salt = '', attempts = ?1 WHERE email = ?2",
                    params![new_attempts, email],
                )
                .map_err(|e| e.to_string())?;
                tx.commit().map_err(|e| e.to_string())?;
                return Ok((
                    StatusCode::TOO_MANY_REQUESTS,
                    json!({
                        "ok": false,
                        "error": "too_many_attempts",
                        "remaining_attempts": 0,
                        "message": "验证码错误次数过多，请重新获取"
                    }),
                ));
            }
            tx.execute(
                "UPDATE email_otp_codes SET attempts = ?1 WHERE email = ?2",
                params![new_attempts, email],
            )
            .map_err(|e| e.to_string())?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_code",
                    "remaining_attempts": EMAIL_OTP_MAX_ATTEMPTS - new_attempts,
                    "message": "邮箱验证码不正确，请检查后重试"
                }),
            ));
        }

        // Consume OTP atomically while keeping `sent_at_ms` cooldown intact
        tx.execute(
            "UPDATE email_otp_codes SET code_hash = '', salt = '', attempts = 0 WHERE email = ?1",
            params![email],
        )
        .map_err(|e| e.to_string())?;

        let existing: Option<UserRow> = tx
            .query_row(
                "SELECT * FROM users
                 WHERE identifier = ?1 OR lower(email) = ?1
                 ORDER BY CASE
                    WHEN identifier = ?1 THEN 0
                    WHEN provider = 'email' THEN 1
                    ELSE 2
                 END
                 LIMIT 1",
                params![email],
                UserRow::from_row,
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let Some(existing_user) = existing else {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::NOT_FOUND,
                json!({
                    "ok": false,
                    "error": "account_not_found",
                    "message": "该邮箱尚未注册，请直接切换「验证码登录」或「注册账号」"
                }),
            ));
        };

        tx.execute(
            "UPDATE users
             SET argon2_hash = ?1, password_salt = NULL, password_hash = NULL, pbkdf2_iters = 0, updated_at_ms = ?2
             WHERE uid = ?3",
            params![new_argon2, ts, existing_user.uid],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM login_failures WHERE identifier = ?1",
            params![existing_user.identifier],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE sessions SET revoked = 1 WHERE uid = ?1",
            params![existing_user.uid],
        )
        .map_err(|e| e.to_string())?;

        let (token, expires_at_ms) =
            issue_session_tx(&tx, &existing_user.uid, &device_hint, ts, ttl)
                .map_err(|e| e.to_string())?;
        let updated = tx
            .query_row(
                "SELECT * FROM users WHERE uid = ?1",
                params![existing_user.uid],
                UserRow::from_row,
            )
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let payload = updated.to_payload(Some(token), Some(expires_at_ms));
        Ok((
            StatusCode::OK,
            serde_json::to_value(payload).map_err(|e| e.to_string())?,
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

/// `POST /v1/auth/quick-start`
/// Creates a real cloud account backed by a CSPRNG 80-bit recovery passcode (`SOL-XXXX-XXXX-XXXX-XXXX`),
/// stores only its Argon2id hash, and issues a live session token immediately (no email/phone needed).
pub async fn quick_start(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    body: Bytes,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }
    let req: QuickStartReq = if body.is_empty() {
        QuickStartReq {
            display_name: String::new(),
        }
    } else {
        serde_json::from_slice(&body).unwrap_or(QuickStartReq {
            display_name: String::new(),
        })
    };

    let Ok((formatted_passcode, canonical_secret, lookup_id)) = generate_quick_passcode() else {
        return internal_error_json();
    };
    let clean_name: String = req
        .display_name
        .trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(24)
        .collect();
    let suffix = formatted_passcode
        .strip_prefix("SOL-")
        .and_then(|s| s.get(0..4))
        .unwrap_or("USER");
    let resolved_name = if clean_name.is_empty() {
        format!("Codex_{suffix}")
    } else {
        clean_name
    };
    let uid = stable_uid("passcode", &lookup_id);
    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;

    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let secret_for_hash = canonical_secret;
    let argon2_hash = match tokio::task::spawn_blocking(move || {
        let _permit = permit;
        hash_argon2id(&secret_for_hash)
    })
    .await
    {
        Ok(Ok(h)) => h,
        _ => return internal_error_json(),
    };

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        tx.execute(
            "INSERT INTO users (
                uid, identifier, identifier_type, provider, display_name,
                phone_masked, email, password_salt, password_hash,
                pbkdf2_iters, argon2_hash, plan, entitlements_json,
                created_at_ms, updated_at_ms
            ) VALUES (?1, ?2, 'passcode', 'passcode', ?3, '', '', NULL, NULL, 0, ?4, ?5, ?6, ?7, ?8)",
            params![
                uid,
                lookup_id,
                resolved_name,
                argon2_hash,
                PLAN_FREE_DEEPSEEK,
                DEFAULT_ENTITLEMENTS_JSON,
                ts,
                ts
            ],
        )
        .map_err(|e| e.to_string())?;

        let (token, expires_at_ms) =
            issue_session_tx(&tx, &uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;
        let user = tx
            .query_row("SELECT * FROM users WHERE uid = ?1", params![uid], UserRow::from_row)
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let mut val = serde_json::to_value(user.to_payload(Some(token), Some(expires_at_ms)))
            .map_err(|e| e.to_string())?;
        if let Some(obj) = val.as_object_mut() {
            obj.insert("passcode".to_string(), json!(formatted_passcode));
        }
        Ok((StatusCode::OK, val))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

/// `POST /v1/auth/passcode/login`
/// Authenticates an existing quick-start account via its recovery passcode (`SOL-XXXX-XXXX-XXXX-XXXX`)
/// with Argon2id verification, timing equalization, and atomic brute-force lockout.
pub async fn passcode_login(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<PasscodeLoginReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }
    let Some((canonical_secret, lookup_id)) = normalize_passcode(&req.passcode) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_passcode",
                "message": "请输入有效的 16 位通行码（格式如 SOL-XXXX-XXXX-XXXX-XXXX）"
            })),
        );
    };
    if let Err(resp) = check_account_rate_limit(&state, &lookup_id) {
        return resp;
    }

    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;

    // Phase 1: Check lockout & fetch user row (short read, drop DB conn before Argon2id)
    let pre_pool = pool.clone();
    let pre_lookup = lookup_id.clone();
    let pre_res = tokio::task::spawn_blocking(
        move || -> Result<Result<Option<UserRow>, (StatusCode, Value)>, String> {
            let ts_pre = now_ms();
            let conn = pre_pool.get().map_err(|e| e.to_string())?;
            let pre_locked: Option<i64> = conn
                .query_row(
                    "SELECT locked_until_ms FROM login_failures WHERE identifier = ?1",
                    params![pre_lookup],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            if let Some(locked_until) = pre_locked
                && locked_until > ts_pre
            {
                let retry_sec = ((locked_until - ts_pre + 999) / 1000).max(1);
                return Ok(Err((
                    StatusCode::TOO_MANY_REQUESTS,
                    json!({
                        "ok": false,
                        "error": "locked_out",
                        "retry_after_sec": retry_sec,
                        "message": format!("通行码错误次数过多，请 {retry_sec} 秒后再试")
                    }),
                )));
            }
            let user_opt: Option<UserRow> = conn
                .query_row(
                    "SELECT * FROM users WHERE identifier = ?1 AND provider = 'passcode'",
                    params![pre_lookup],
                    UserRow::from_row,
                )
                .optional()
                .map_err(|e| e.to_string())?;
            Ok(Ok(user_opt))
        },
    )
    .await;

    let user_opt = match pre_res {
        Ok(Ok(Ok(u))) => u,
        Ok(Ok(Err((code, body)))) => return (code, Json(body)),
        _ => return internal_error_json(),
    };

    // Phase 2: Bounded-concurrency Argon2id verify with ZERO DB conn held
    let permit = match state.password_hash_sem.clone().acquire_owned().await {
        Ok(p) => p,
        Err(_) => return internal_error_json(),
    };
    let verify_user = user_opt.clone();
    let secret_check = canonical_secret;
    let verified = match tokio::task::spawn_blocking(move || {
        let _permit = permit;
        match verify_user {
            Some(ref u) => verify_user_password(u, &secret_check).0,
            None => {
                verify_dummy_password(&secret_check);
                false
            }
        }
    })
    .await
    {
        Ok(v) => v,
        Err(_) => return internal_error_json(),
    };

    // Phase 3: Issue session or record atomic failure
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        if !verified || user_opt.is_none() {
            let resp = record_password_failure_tx(
                &tx,
                &lookup_id,
                ts,
                "invalid_passcode",
                "通行码无效或输入有误，请核对后重试",
            )?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok(resp);
        }

        let user = user_opt.unwrap();
        tx.execute(
            "DELETE FROM login_failures WHERE identifier = ?1",
            params![lookup_id],
        )
        .map_err(|e| e.to_string())?;
        let (token, expires_at_ms) =
            issue_session_tx(&tx, &user.uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let payload = user.to_payload(Some(token), Some(expires_at_ms));
        Ok((
            StatusCode::OK,
            serde_json::to_value(payload).map_err(|e| e.to_string())?,
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

// ---------------------------------------------------------------------------
// Global International Email OTP Login (Resend API) & Admin Global Stats
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
pub struct EmailSendCodeReq {
    #[serde(default)]
    pub email: String,
    #[serde(default)]
    pub lang: String,
}

#[derive(Debug, Deserialize)]
pub struct EmailVerifyCodeReq {
    #[serde(default)]
    pub email: String,
    #[serde(default)]
    pub code: String,
    #[serde(default)]
    pub display_name: String,
}

#[derive(Debug, Deserialize)]
pub struct AdminGlobalStatsQuery {
    #[serde(default)]
    pub days: Option<i64>,
}

/// Validates and normalizes an email address for OTP delivery:
/// rejects CR/LF/NUL/whitespace/control chars, caps length at 180, validates `@` and domain labels.
fn normalize_otp_email(raw: &str) -> Option<String> {
    if raw.contains('\r') || raw.contains('\n') || raw.contains('\0') {
        return None;
    }
    let s = raw.trim().to_lowercase();
    if s.len() < 5 || s.len() > 180 {
        return None;
    }
    if s.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return None;
    }
    let mut parts = s.split('@');
    let local = parts.next()?;
    let domain = parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    if local.is_empty()
        || local.len() > 64
        || local.starts_with('.')
        || local.ends_with('.')
        || local.contains("..")
        || !local
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '%' | '+' | '-'))
    {
        return None;
    }
    if domain.len() < 3
        || !domain.contains('.')
        || domain.starts_with('.')
        || domain.ends_with('.')
        || domain.contains("..")
    {
        return None;
    }
    let labels: Vec<&str> = domain.split('.').collect();
    if labels.len() < 2 {
        return None;
    }
    for label in &labels {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        let bytes = label.as_bytes();
        if !bytes[0].is_ascii_alphanumeric() || !bytes[bytes.len() - 1].is_ascii_alphanumeric() {
            return None;
        }
        if !bytes.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'-') {
            return None;
        }
    }
    let tld = labels.last()?;
    if tld.len() < 2 || !tld.bytes().all(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    Some(s)
}

/// Generates a uniform CSPRNG 6-digit OTP code (`000000..=999999`) via OS entropy with rejection sampling.
fn generate_csprng_6digit_code() -> Result<String, String> {
    const UPPER_BOUND: u32 = 4_294_000_000; // Largest multiple of 1_000_000 <= u32::MAX + 1
    let mut buf = [0u8; 4];
    loop {
        getrandom::getrandom(&mut buf).map_err(|e| format!("csprng error: {e}"))?;
        let n = u32::from_be_bytes(buf);
        if n < UPPER_BOUND {
            return Ok(format!("{:06}", n % 1_000_000));
        }
    }
}

fn hash_email_otp_bytes(salt: &str, code: &str) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(salt.as_bytes());
    h.update(b":");
    h.update(code.as_bytes());
    let mut out = [0u8; 32];
    out.copy_from_slice(&h.finalize());
    out
}

fn hash_email_otp_hex(salt: &str, code: &str) -> String {
    hex::encode(hash_email_otp_bytes(salt, code))
}

fn email_otp_display_name(email: &str) -> String {
    let local: String = email
        .split('@')
        .next()
        .unwrap_or("")
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
        .take(18)
        .collect();
    let suffix = random_hex(2).unwrap_or_else(|_| "0000".to_string());
    if local.is_empty() {
        format!("sol_{suffix}")
    } else {
        format!("{local}_{suffix}")
    }
}

fn render_email_otp_content(lang_raw: &str, code: &str) -> (&'static str, String) {
    let primary = lang_raw
        .trim()
        .to_lowercase()
        .split(['-', '_'])
        .next()
        .unwrap_or("en")
        .to_string();

    let (dir, subject, heading, intro, footer) = match primary.as_str() {
        "zh" => (
            "ltr",
            "Sol Next 登录验证码",
            "验证你的邮箱",
            "请在 Sol Next 应用中输入以下 6 位验证码（10 分钟内有效）：",
            "如非本人操作，请直接忽略此邮件，切勿将验证码分享给他人。",
        ),
        "ja" => (
            "ltr",
            "Sol Next 認証コード",
            "メールアドレスの確認",
            "Sol Next アプリで以下の6桁の認証コードを入力してください（有効期限：10分間）：",
            "このメールに心当たりがない場合は、このまま破棄してください。コードを他人に共有しないでください。",
        ),
        "ar" => (
            "rtl",
            "رمز التحقق الخاص بك في Sol Next",
            "تأكيد بريدك الإلكتروني",
            "أدخل رمز التحقق المكون من 6 أرقام في تطبيق Sol Next (صالح لمدة 10 دقائق):",
            "إذا لم تطلب هذا الرمز، يمكنك تجاهل هذه الرسالة بأمان ولا تشارك الرمز مع أي شخص.",
        ),
        _ => (
            "ltr",
            "Your Sol Next verification code",
            "Verify your email",
            "Enter the 6-digit verification code below in Sol Next (valid for 10 minutes):",
            "If you did not request this code, you can safely ignore this email. Never share your code.",
        ),
    };

    let html = format!(
        r#"<!doctype html>
<html dir="{dir}">
<body style="margin:0;padding:24px;background:#0b0f17;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#f3f4f6;">
  <div style="max-width:440px;margin:0 auto;background:#141b29;border:1px solid rgba(255,255,255,0.1);border-radius:16px;padding:28px 24px;">
    <div style="font-size:13px;font-weight:700;letter-spacing:0.08em;color:#f472b6;text-transform:uppercase;margin-bottom:10px;">Sol Next</div>
    <h1 style="margin:0 0 12px;font-size:20px;font-weight:600;color:#ffffff;">{heading}</h1>
    <p style="margin:0 0 20px;font-size:14px;line-height:1.6;color:#cbd5e1;">{intro}</p>
    <div dir="ltr" style="text-align:center;padding:16px;border-radius:12px;background:#0b0f17;border:1px solid rgba(244,114,182,0.35);font-size:32px;font-weight:700;letter-spacing:8px;color:#ffffff;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;">{code}</div>
    <p style="margin:20px 0 0;font-size:12px;line-height:1.5;color:#94a3b8;">{footer}</p>
  </div>
</body>
</html>"#
    );

    (subject, html)
}

/// `POST /v1/auth/email/send-code`
/// Fail-closed (`503 email_otp_not_configured`) when `SOL_RESEND_API_KEY` is unset
/// or `SOL_RESEND_API_URL` fails outbound URL validation.
pub async fn email_send_code(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<EmailSendCodeReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let api_key = state.config.resend_api_key.trim();
    if api_key.is_empty()
        || sol_safety::validate_outbound_url(
            &state.config.resend_api_url,
            state.config.allow_loopback_outbound_urls,
        )
        .is_err()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "email_otp_not_configured",
                "message": "Email verification code sign-in is not configured on this server."
            })),
        );
    }

    let Some(email) = normalize_otp_email(&req.email) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_email",
                "message": "Please enter a valid email address."
            })),
        );
    };

    if let Err(resp) = check_account_rate_limit(&state, &email) {
        return resp;
    }

    enum EmailOtpPrep {
        Ready { code: String, code_hash: String },
        Cooldown(StatusCode, Value),
    }

    let pool = state.db.clone();
    let email_db = email.clone();
    let prep = tokio::task::spawn_blocking(move || -> Result<EmailOtpPrep, String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let prev_sent: Option<i64> = tx
            .query_row(
                "SELECT sent_at_ms FROM email_otp_codes WHERE email = ?1",
                params![email_db],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        if let Some(sent_at) = prev_sent {
            let elapsed = ts.saturating_sub(sent_at);
            if elapsed < EMAIL_OTP_COOLDOWN_MS {
                let retry_sec = ((EMAIL_OTP_COOLDOWN_MS - elapsed + 999) / 1000).max(1);
                tx.commit().map_err(|e| e.to_string())?;
                return Ok(EmailOtpPrep::Cooldown(
                    StatusCode::TOO_MANY_REQUESTS,
                    json!({
                        "ok": false,
                        "error": "cooldown_active",
                        "retry_after_sec": retry_sec,
                        "message": format!("Please wait {retry_sec} seconds before requesting another code.")
                    }),
                ));
            }
        }

        let code = generate_csprng_6digit_code()?;
        let salt = random_hex(16)?;
        let code_hash = hash_email_otp_hex(&salt, &code);
        let expires_at_ms = ts.saturating_add(EMAIL_OTP_TTL_MS);

        tx.execute(
            "INSERT INTO email_otp_codes (email, code_hash, salt, expires_at_ms, attempts, sent_at_ms)
             VALUES (?1, ?2, ?3, ?4, 0, ?5)
             ON CONFLICT(email) DO UPDATE SET
                code_hash = excluded.code_hash,
                salt = excluded.salt,
                expires_at_ms = excluded.expires_at_ms,
                attempts = 0,
                sent_at_ms = excluded.sent_at_ms",
            params![email_db, code_hash, salt, expires_at_ms, ts],
        )
        .map_err(|e| e.to_string())?;

        tx.commit().map_err(|e| e.to_string())?;
        Ok(EmailOtpPrep::Ready { code, code_hash })
    })
    .await;

    let (mut code, code_hash) = match prep {
        Ok(Ok(EmailOtpPrep::Ready { code, code_hash })) => (code, code_hash),
        Ok(Ok(EmailOtpPrep::Cooldown(st, body))) => return (st, Json(body)),
        _ => return internal_error_json(),
    };

    let (subject, html) = render_email_otp_content(&req.lang, &code);
    code.zeroize();

    let payload = json!({
        "from": state.config.email_from.as_str(),
        "to": [email.as_str()],
        "subject": subject,
        "html": html
    });

    let send_res = state
        .http_client
        .post(&state.config.resend_api_url)
        .timeout(Duration::from_secs(EMAIL_OTP_HTTP_TIMEOUT_SECS))
        .header(header::AUTHORIZATION, format!("Bearer {api_key}"))
        .header(header::ACCEPT, "application/json")
        .header(header::USER_AGENT, "SolNext-Server/0.4")
        .json(&payload)
        .send()
        .await;

    let delivered = matches!(send_res, Ok(ref resp) if resp.status().is_success());
    if !delivered {
        // Roll back the stored OTP row (only if it still matches this send) so the user can retry.
        let rollback_pool = state.db.clone();
        let rollback_email = email;
        let _ = tokio::task::spawn_blocking(move || {
            if let Ok(conn) = rollback_pool.get() {
                let _ = conn.execute(
                    "DELETE FROM email_otp_codes WHERE email = ?1 AND code_hash = ?2",
                    params![rollback_email, code_hash],
                );
            }
        })
        .await;
        tracing::warn!("email OTP upstream delivery failed");
        return (
            StatusCode::BAD_GATEWAY,
            Json(json!({
                "ok": false,
                "error": "email_delivery_failed",
                "message": "Failed to send verification email. Please try again shortly."
            })),
        );
    }

    (
        StatusCode::OK,
        Json(json!({
            "ok": true,
            "expires_in_sec": EMAIL_OTP_TTL_MS / 1000,
            "cooldown_sec": EMAIL_OTP_COOLDOWN_MS / 1000
        })),
    )
}

/// `POST /v1/auth/email/verify-code`
/// Verifies a single-use 6-digit email OTP code atomically inside an `IMMEDIATE` transaction
/// with constant-time SHA-256 verification and 5-attempt lockout, then signs in or creates the user.
pub async fn email_verify_code(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<EmailVerifyCodeReq>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let Some(email) = normalize_otp_email(&req.email) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_email",
                "message": "Please enter a valid email address."
            })),
        );
    };

    if let Err(resp) = check_account_rate_limit(&state, &email) {
        return resp;
    }

    let code = req.code.trim().to_string();
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_code",
                "message": "Verification code must be 6 digits."
            })),
        );
    }

    let requested_display_name: String = req
        .display_name
        .trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(24)
        .collect();
    let device_hint = sanitize_device_hint(&headers);
    let pool = state.db.clone();
    let ttl = state.config.session_ttl_ms;

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let row_opt: Option<(String, String, i64, i64)> = tx
            .query_row(
                "SELECT code_hash, salt, expires_at_ms, attempts FROM email_otp_codes WHERE email = ?1",
                params![email],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let Some((stored_hash, salt, expires_at_ms, attempts)) = row_opt else {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_or_expired_code",
                    "message": "Invalid or expired verification code."
                }),
            ));
        };

        if expires_at_ms <= ts {
            tx.execute("DELETE FROM email_otp_codes WHERE email = ?1", params![email])
                .map_err(|e| e.to_string())?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "code_expired",
                    "message": "Verification code has expired. Please request a new one."
                }),
            ));
        }

        // Preserve `sent_at_ms` row on lockout/consumption so 45s cooldown can NEVER be bypassed!
        if attempts >= EMAIL_OTP_MAX_ATTEMPTS {
            if !stored_hash.is_empty() {
                tx.execute(
                    "UPDATE email_otp_codes SET code_hash = '', salt = '' WHERE email = ?1",
                    params![email],
                )
                .map_err(|e| e.to_string())?;
            }
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::TOO_MANY_REQUESTS,
                json!({
                    "ok": false,
                    "error": "too_many_attempts",
                    "remaining_attempts": 0,
                    "message": "Too many incorrect attempts. Please request a new verification code."
                }),
            ));
        }

        if stored_hash.is_empty() {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_or_expired_code",
                    "message": "Invalid or expired verification code."
                }),
            ));
        }

        let expected_bytes = hex::decode(&stored_hash).ok();
        let actual_bytes = hash_email_otp_bytes(&salt, &code);
        let matched = expected_bytes
            .as_deref()
            .filter(|b| b.len() == actual_bytes.len())
            .is_some_and(|b| bool::from(b.ct_eq(&actual_bytes)));

        if !matched {
            let new_attempts = attempts + 1;
            if new_attempts >= EMAIL_OTP_MAX_ATTEMPTS {
                // Clear hash & salt atomically while KEEPING `sent_at_ms` intact to enforce 45s cooldown!
                tx.execute(
                    "UPDATE email_otp_codes SET code_hash = '', salt = '', attempts = ?1 WHERE email = ?2",
                    params![new_attempts, email],
                )
                .map_err(|e| e.to_string())?;
                tx.commit().map_err(|e| e.to_string())?;
                return Ok((
                    StatusCode::TOO_MANY_REQUESTS,
                    json!({
                        "ok": false,
                        "error": "too_many_attempts",
                        "remaining_attempts": 0,
                        "message": "Too many incorrect attempts. Please request a new verification code."
                    }),
                ));
            }
            tx.execute(
                "UPDATE email_otp_codes SET attempts = ?1 WHERE email = ?2",
                params![new_attempts, email],
            )
            .map_err(|e| e.to_string())?;
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::UNAUTHORIZED,
                json!({
                    "ok": false,
                    "error": "invalid_code",
                    "remaining_attempts": EMAIL_OTP_MAX_ATTEMPTS - new_attempts,
                    "message": "Invalid verification code."
                }),
            ));
        }

        // Single-use: clear hash & salt atomically on match while preserving `sent_at_ms` cooldown!
        tx.execute(
            "UPDATE email_otp_codes SET code_hash = '', salt = '', attempts = 0 WHERE email = ?1",
            params![email],
        )
        .map_err(|e| e.to_string())?;

        // Find existing user by email (prefer direct email identifier, then email provider, then any verified email)
        let existing: Option<UserRow> = tx
            .query_row(
                "SELECT * FROM users
                 WHERE identifier = ?1 OR lower(email) = ?1
                 ORDER BY CASE
                    WHEN identifier = ?1 THEN 0
                    WHEN provider = 'email' THEN 1
                    ELSE 2
                 END
                 LIMIT 1",
                params![email],
                UserRow::from_row,
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let uid = match existing {
            Some(row) => row.uid,
            None => {
                let candidate_uid = stable_uid("email", &email);
                let uid_taken: Option<String> = tx
                    .query_row(
                        "SELECT uid FROM users WHERE uid = ?1",
                        params![candidate_uid],
                        |r| r.get(0),
                    )
                    .optional()
                    .map_err(|e| e.to_string())?;
                let new_uid = if uid_taken.is_some() {
                    format!("email_{}", random_hex(8)?)
                } else {
                    candidate_uid
                };
                let display_name = if !requested_display_name.is_empty() {
                    requested_display_name
                } else {
                    email_otp_display_name(&email)
                };
                tx.execute(
                    "INSERT INTO users (
                        uid, identifier, identifier_type, provider, display_name,
                        phone_masked, email, password_salt, password_hash,
                        pbkdf2_iters, argon2_hash, plan, entitlements_json,
                        created_at_ms, updated_at_ms
                    ) VALUES (?1, ?2, 'email', 'email', ?3, '', ?4, NULL, NULL, 0, '', ?5, ?6, ?7, ?8)",
                    params![
                        new_uid,
                        email,
                        display_name,
                        email,
                        PLAN_FREE_DEEPSEEK,
                        DEFAULT_ENTITLEMENTS_JSON,
                        ts,
                        ts
                    ],
                )
                .map_err(|e| e.to_string())?;
                new_uid
            }
        };

        let (token, expires_at_ms) =
            issue_session_tx(&tx, &uid, &device_hint, ts, ttl).map_err(|e| e.to_string())?;
        let user = tx
            .query_row("SELECT * FROM users WHERE uid = ?1", params![uid], UserRow::from_row)
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        let payload = user.to_payload(Some(token), Some(expires_at_ms));
        Ok((
            StatusCode::OK,
            serde_json::to_value(payload).map_err(|e| e.to_string())?,
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

/// `GET /v1/admin/global-stats?days=30`
/// Fail-closed (`401`) if `SOL_ADMIN_STATS_TOKEN` is unset or Bearer token mismatches in constant time.
/// Returns strictly aggregate global metrics (ZERO PII, ZERO IPs, ZERO emails, ZERO UIDs).
pub async fn admin_global_stats(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Query(q): Query<AdminGlobalStatsQuery>,
) -> (StatusCode, Json<Value>) {
    if let Err(resp) = check_auth_ip_rate_limit(&state, &headers, peer_addr) {
        return resp;
    }

    let expected = state.config.admin_stats_token.trim();
    let provided = extract_bearer_token(&headers).unwrap_or_default();
    let auth_ok = !expected.is_empty()
        && !provided.is_empty()
        && bool::from(sha256_bytes(&provided).ct_eq(&sha256_bytes(expected)));
    if !auth_ok {
        return unauthorized_json();
    }

    let days = q.days.unwrap_or(30).clamp(1, 365);
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<Value, String> {
        let ts = now_ms();
        let cutoff_24h = ts.saturating_sub(24 * 3600 * 1000);
        let cutoff_7d = ts.saturating_sub(7 * 24 * 3600 * 1000);
        let start_day = crate::db::utc_day_string(ts.saturating_sub((days - 1) * 86_400_000));

        let conn = pool.get().map_err(|e| e.to_string())?;

        let total_users: i64 = conn
            .query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))
            .map_err(|e| e.to_string())?;
        let new_users_24h: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM users WHERE created_at_ms >= ?1",
                params![cutoff_24h],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        let dau_24h: i64 = conn
            .query_row(
                "SELECT COUNT(DISTINCT uid) FROM sessions WHERE revoked = 0 AND last_seen_ms >= ?1",
                params![cutoff_24h],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        let wau_7d: i64 = conn
            .query_row(
                "SELECT COUNT(DISTINCT uid) FROM sessions WHERE revoked = 0 AND last_seen_ms >= ?1",
                params![cutoff_7d],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;

        let mut stmt_country = conn
            .prepare(
                "SELECT
                    country_code,
                    COALESCE(SUM(count), 0) AS total_events,
                    COALESCE(SUM(CASE WHEN event_type = 'ota_check' THEN count ELSE 0 END), 0) AS ota_checks,
                    COALESCE(SUM(CASE WHEN event_type IN ('auth_login', 'auth_register') THEN count ELSE 0 END), 0) AS auth_events,
                    COALESCE(SUM(CASE WHEN event_type = 'plaza_view' THEN count ELSE 0 END), 0) AS plaza_views,
                    COALESCE(SUM(CASE WHEN event_type = 'social_view' THEN count ELSE 0 END), 0) AS social_views,
                    COALESCE(SUM(CASE WHEN event_type = 'bridge_bind' THEN count ELSE 0 END), 0) AS bridge_binds
                 FROM country_daily_metrics
                 WHERE day_utc >= ?1
                 GROUP BY country_code
                 ORDER BY total_events DESC, country_code ASC",
            )
            .map_err(|e| e.to_string())?;

        let by_country: Vec<Value> = stmt_country
            .query_map(params![start_day], |r| {
                let country_code: String = r.get(0)?;
                let total_events: i64 = r.get(1)?;
                let ota_checks: i64 = r.get(2)?;
                let auth_events: i64 = r.get(3)?;
                let plaza_views: i64 = r.get(4)?;
                let social_views: i64 = r.get(5)?;
                let bridge_binds: i64 = r.get(6)?;
                Ok(json!({
                    "country_code": country_code,
                    "total_events": total_events,
                    "ota_checks": ota_checks,
                    "auth_events": auth_events,
                    "plaza_views": plaza_views,
                    "social_views": social_views,
                    "bridge_binds": bridge_binds
                }))
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())?;

        let mut stmt_day = conn
            .prepare(
                "SELECT
                    day_utc,
                    COALESCE(SUM(count), 0) AS total_events,
                    COUNT(DISTINCT country_code) AS countries,
                    COALESCE(SUM(CASE WHEN event_type = 'ota_check' THEN count ELSE 0 END), 0) AS ota_checks,
                    COALESCE(SUM(CASE WHEN event_type IN ('auth_login', 'auth_register') THEN count ELSE 0 END), 0) AS auth_events,
                    COALESCE(SUM(CASE WHEN event_type = 'plaza_view' THEN count ELSE 0 END), 0) AS plaza_views,
                    COALESCE(SUM(CASE WHEN event_type = 'social_view' THEN count ELSE 0 END), 0) AS social_views,
                    COALESCE(SUM(CASE WHEN event_type = 'bridge_bind' THEN count ELSE 0 END), 0) AS bridge_binds
                 FROM country_daily_metrics
                 WHERE day_utc >= ?1
                 GROUP BY day_utc
                 ORDER BY day_utc DESC",
            )
            .map_err(|e| e.to_string())?;

        let by_day: Vec<Value> = stmt_day
            .query_map(params![start_day], |r| {
                let day_utc: String = r.get(0)?;
                let total_events: i64 = r.get(1)?;
                let countries: i64 = r.get(2)?;
                let ota_checks: i64 = r.get(3)?;
                let auth_events: i64 = r.get(4)?;
                let plaza_views: i64 = r.get(5)?;
                let social_views: i64 = r.get(6)?;
                let bridge_binds: i64 = r.get(7)?;
                Ok(json!({
                    "day_utc": day_utc,
                    "total_events": total_events,
                    "countries": countries,
                    "ota_checks": ota_checks,
                    "auth_events": auth_events,
                    "plaza_views": plaza_views,
                    "social_views": social_views,
                    "bridge_binds": bridge_binds
                }))
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())?;

        Ok(json!({
            "ok": true,
            "days": days,
            "total_users": total_users,
            "new_users_24h": new_users_24h,
            "dau_24h": dau_24h,
            "wau_7d": wau_7d,
            "by_country": by_country,
            "by_day": by_day
        }))
    })
    .await;

    match res {
        Ok(Ok(body)) => (StatusCode::OK, Json(body)),
        _ => internal_error_json(),
    }
}
