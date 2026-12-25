//! Comprehensive Integration & Adversarial Security Test Suite for `sol-server`.
//!
//! Runs the full Axum router in-process via `tower::ServiceExt::oneshot` against
//! isolated temporary SQLite WAL databases and OTA directories.

use axum::body::{Body, to_bytes};
use axum::http::{Method, Request, StatusCode, header};
use axum::routing::get;
use axum::{Json, Router};
use rusqlite::{Connection, params};
use serde_json::{Value, json};
use sha2::Sha256;
use sol_proto::{
    RelayDirection, RelayPollResp, RelayPushReq, derive_room_auth_token, open_envelope_v2,
    seal_envelope_v2,
};
use sol_server::{AppState, ServerConfig, build_router};
use std::path::PathBuf;
use tokio::net::TcpListener;
use tower::ServiceExt;
use uuid::Uuid;

struct TempEnv {
    dir: PathBuf,
    db_path: PathBuf,
    ota_root: PathBuf,
}

impl TempEnv {
    fn new(tag: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("sol_server_test_{tag}_{}", Uuid::new_v4()));
        let ota_root = dir.join("sol-public");
        std::fs::create_dir_all(&ota_root).expect("create temp ota_root");
        let db_path = dir.join("auth.sqlite3");
        Self {
            dir,
            db_path,
            ota_root,
        }
    }

    fn config(&self) -> ServerConfig {
        ServerConfig::for_test(self.db_path.clone(), self.ota_root.clone())
    }
}

impl Drop for TempEnv {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

async fn send_json(
    app: &Router,
    method: Method,
    uri: &str,
    bearer: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value, axum::http::HeaderMap) {
    let mut builder = Request::builder().method(method).uri(uri);
    if let Some(tok) = bearer {
        builder = builder.header(header::AUTHORIZATION, format!("Bearer {tok}"));
    }
    let req = match body {
        Some(v) => builder
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(v.to_string()))
            .unwrap(),
        None => builder.body(Body::empty()).unwrap(),
    };
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let headers = resp.headers().clone();
    let bytes = to_bytes(resp.into_body(), 4 * 1024 * 1024).await.unwrap();
    let val = serde_json::from_slice(&bytes).unwrap_or_else(|_| json!({ "_raw": String::from_utf8_lossy(&bytes) }));
    (status, val, headers)
}

async fn register_user(app: &Router, identifier: &str, password: &str, name: &str) -> (String, String) {
    let (status, body, _) = send_json(
        app,
        Method::POST,
        "/v1/auth/register",
        None,
        Some(json!({
            "identifier": identifier,
            "password": password,
            "display_name": name
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "register failed: {body}");
    let uid = body["uid"].as_str().unwrap().to_string();
    let token = body["token"].as_str().unwrap().to_string();
    (uid, token)
}

#[tokio::test]
async fn test_health_security_headers_and_body_cap() {
    let env = TempEnv::new("health");
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state);

    for path in ["/health", "/v1/health"] {
        let (status, body, headers) = send_json(&app, Method::GET, path, None, None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["ok"], true);
        assert_eq!(body["db"], "ok");
        assert!(!body["boot_id"].as_str().unwrap().is_empty());
        assert_eq!(
            headers.get("x-content-type-options").unwrap(),
            "nosniff"
        );
        assert_eq!(headers.get("x-frame-options").unwrap(), "DENY");
        assert_eq!(headers.get("referrer-policy").unwrap(), "no-referrer");
        assert_eq!(headers.get("cache-control").unwrap(), "no-store");
    }

    // Body > 2 MiB must be rejected with 413 Payload Too Large
    let huge = vec![b'a'; 2 * 1024 * 1024 + 1024];
    let req = Request::builder()
        .method(Method::POST)
        .uri("/v1/auth/login")
        .header(header::CONTENT_TYPE, "application/json")
        .body(Body::from(huge))
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    assert_eq!(resp.status(), StatusCode::PAYLOAD_TOO_LARGE);
}

#[tokio::test]
async fn test_auth_lifecycle_revoked_token_and_expired_session_rejected() {
    let env = TempEnv::new("auth_lifecycle");
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state.clone());

    // 1. Register + duplicate conflict
    let (uid, token1) = register_user(&app, "alice@example.com", "StrongPass123!", "Alice").await;
    assert!(uid.starts_with("email_"));
    let (dup_status, dup_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/register",
        None,
        Some(json!({
            "identifier": "ALICE@EXAMPLE.COM",
            "password": "StrongPass123!",
            "display_name": "Alice2"
        })),
    )
    .await;
    assert_eq!(dup_status, StatusCode::CONFLICT);
    assert_eq!(dup_body["error"], "account_exists");

    // 2. Second device login
    let (st, login_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({
            "identifier": "alice@example.com",
            "password": "StrongPass123!"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let token2 = login_body["token"].as_str().unwrap().to_string();
    assert!(login_body["expires_at_ms"].as_i64().unwrap() > 0);

    // 3. Profile update (PATCH & POST)
    let (st, prof, _) = send_json(
        &app,
        Method::PATCH,
        "/v1/auth/profile",
        Some(&token1),
        Some(json!({ "display_name": "Alice Prime" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(prof["display_name"], "Alice Prime");

    let (st, me_body, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token1), None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(me_body["display_name"], "Alice Prime");

    // 4. Logout device 1 (single-device)
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/logout",
        Some(&token1),
        Some(json!({ "all_devices": false })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // 5. CRITICAL: Revoked token1 MUST be rejected with 401 on /me AND /logout (all_devices=true)!
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token1), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/logout",
        Some(&token1),
        Some(json!({ "all_devices": true })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Device 2 MUST still be active (revoked token1 could NOT log out device 2!)
    let (st, me2, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token2), None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(me2["uid"], uid);

    // 6. Expired session MUST be rejected with 401
    {
        let conn = state.db.get().unwrap();
        conn.execute(
            "UPDATE sessions SET expires_at_ms = 1000 WHERE token_hash = ?1",
            params![sol_server::auth::sha256_hex(&token2)],
        )
        .unwrap();
    }
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token2), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    let (st, _, _) = send_json(&app, Method::POST, "/v1/auth/logout", Some(&token2), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // 7. Re-login, change password, verify old token revoked & new password works
    let (st, relogin, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({
            "identifier": "alice@example.com",
            "password": "StrongPass123!"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let token3 = relogin["token"].as_str().unwrap().to_string();

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/password",
        Some(&token3),
        Some(json!({
            "old_password": "WrongOldPassword",
            "new_password": "NewStrongPass999!"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, chg, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/password",
        Some(&token3),
        Some(json!({
            "old_password": "StrongPass123!",
            "new_password": "NewStrongPass999!"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let token4 = chg["token"].as_str().unwrap().to_string();

    // Old token3 is revoked after password change
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token3), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    // New token4 is valid
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token4), None).await;
    assert_eq!(st, StatusCode::OK);

    // Delete account with wrong password -> 401; with right password -> 200
    let (st, _, _) = send_json(
        &app,
        Method::DELETE,
        "/v1/auth/account",
        Some(&token4),
        Some(json!({ "password": "WrongPassword" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::DELETE,
        "/v1/auth/account",
        Some(&token4),
        Some(json!({ "password": "NewStrongPass999!" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&token4), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
}

#[tokio::test]
async fn test_legacy_pbkdf2_migration_and_transparent_argon2id_upgrade() {
    let env = TempEnv::new("legacy_pbkdf2");

    // Pre-create a legacy Python auth.sqlite3 schema WITHOUT argon2_hash, expires_at_ms, or owner_uid!
    let legacy_phone = "+8613800138000";
    let legacy_uid = sol_server::auth::stable_uid("phone", legacy_phone);
    let legacy_pwd = "LegacyPass2025!";
    let salt: [u8; 16] = [0x11; 16];
    let mut pbkdf2_hash = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<Sha256>(legacy_pwd.as_bytes(), &salt, 120_000, &mut pbkdf2_hash);

    let expired_legacy_tok = "sol_sess_111111111111111111111111111111111111111111111111";
    let fresh_legacy_tok = "sol_sess_222222222222222222222222222222222222222222222222";
    let now = sol_server::db::now_ms();
    let thirty_one_days_ago = now - 31 * 24 * 3600 * 1000;
    let one_day_ago = now - 24 * 3600 * 1000;

    {
        let conn = Connection::open(&env.db_path).unwrap();
        conn.execute_batch(
            r#"
            CREATE TABLE users (
                uid TEXT PRIMARY KEY,
                identifier TEXT UNIQUE NOT NULL,
                identifier_type TEXT NOT NULL,
                provider TEXT NOT NULL,
                display_name TEXT NOT NULL,
                phone_masked TEXT NOT NULL DEFAULT '',
                email TEXT NOT NULL DEFAULT '',
                password_salt BLOB,
                password_hash BLOB,
                plan TEXT NOT NULL DEFAULT 'free_deepseek',
                entitlements_json TEXT NOT NULL DEFAULT '["deepseek-flash"]',
                pbkdf2_iters INTEGER NOT NULL DEFAULT 120000,
                oauth_provider TEXT NOT NULL DEFAULT '',
                oauth_subject TEXT NOT NULL DEFAULT '',
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );
            CREATE TABLE sessions (
                token_hash TEXT PRIMARY KEY,
                uid TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                last_seen_ms INTEGER NOT NULL,
                device_hint TEXT NOT NULL DEFAULT '',
                revoked INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY (uid) REFERENCES users(uid) ON DELETE CASCADE
            );
            CREATE TABLE plaza_plugins (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                tagline TEXT NOT NULL,
                verified INTEGER DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            );
            "#,
        )
        .unwrap();

        conn.execute(
            "INSERT INTO users (uid, identifier, identifier_type, provider, display_name, phone_masked, email, password_salt, password_hash, pbkdf2_iters, created_at_ms, updated_at_ms)
             VALUES (?1, ?2, 'phone', 'phone', 'LegacyUser', '+86 138****8000', '', ?3, ?4, 120000, ?5, ?5)",
            params![legacy_uid, legacy_phone, salt.as_slice(), pbkdf2_hash.as_slice(), thirty_one_days_ago],
        )
        .unwrap();

        conn.execute(
            "INSERT INTO sessions (token_hash, uid, created_at_ms, last_seen_ms, device_hint, revoked)
             VALUES (?1, ?2, ?3, ?3, 'old-phone', 0)",
            params![sol_server::auth::sha256_hex(expired_legacy_tok), legacy_uid, thirty_one_days_ago],
        )
        .unwrap();

        conn.execute(
            "INSERT INTO sessions (token_hash, uid, created_at_ms, last_seen_ms, device_hint, revoked)
             VALUES (?1, ?2, ?3, ?3, 'recent-phone', 0)",
            params![sol_server::auth::sha256_hex(fresh_legacy_tok), legacy_uid, one_day_ago],
        )
        .unwrap();
    }

    // Boot sol-server on legacy DB -> runs idempotent migrations
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state.clone());

    // Legacy session older than 30 days (expires_at_ms == 0) MUST be rejected with 401!
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(expired_legacy_tok), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Legacy session created 1 day ago MUST still work!
    let (st, me_body, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(fresh_legacy_tok), None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(me_body["uid"], legacy_uid);

    // Login with legacy PBKDF2 password -> succeeds AND transparently upgrades row to Argon2id!
    let (st, login_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({
            "identifier": "13800138000",
            "country_code": "+86",
            "password": legacy_pwd
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "legacy login failed: {login_body}");
    assert_eq!(login_body["uid"], legacy_uid);

    // Inspect SQLite row: argon2_hash populated, legacy salt & hash wiped!
    {
        let conn = state.db.get().unwrap();
        let (argon2_hash, salt_opt, hash_opt): (String, Option<Vec<u8>>, Option<Vec<u8>>) = conn
            .query_row(
                "SELECT argon2_hash, password_salt, password_hash FROM users WHERE uid = ?1",
                params![legacy_uid],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert!(argon2_hash.starts_with("$argon2id$"), "expected argon2id hash, got {argon2_hash}");
        assert!(salt_opt.is_none(), "legacy salt must be cleared after upgrade");
        assert!(hash_opt.is_none(), "legacy pbkdf2 hash must be cleared after upgrade");
    }

    // Subsequent login uses upgraded Argon2id hash cleanly!
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({
            "identifier": "13800138000",
            "password": legacy_pwd
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
}

#[tokio::test]
async fn test_concurrent_failed_logins_trigger_atomic_lockout_zero_toctou() {
    let env = TempEnv::new("atomic_lockout");
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state);

    let _ = register_user(&app, "locktest@example.com", "CorrectPwd99!", "LockUser").await;

    // Fire 12 concurrent wrong-password logins simultaneously
    let mut handles = Vec::new();
    for i in 0..12 {
        let router = app.clone();
        handles.push(tokio::spawn(async move {
            let (status, body, _) = send_json(
                &router,
                Method::POST,
                "/v1/auth/login",
                None,
                Some(json!({
                    "identifier": "locktest@example.com",
                    "password": format!("WrongPwd-{i}")
                })),
            )
            .await;
            (status, body)
        }));
    }

    let mut count_401 = 0usize;
    let mut count_429 = 0usize;
    for h in handles {
        let (st, body) = h.await.unwrap();
        match st {
            StatusCode::UNAUTHORIZED => count_401 += 1,
            StatusCode::TOO_MANY_REQUESTS => {
                assert_eq!(body["error"], "locked_out", "expected atomic lockout, got {body}");
                count_429 += 1;
            }
            other => panic!("unexpected status {other}: {body}"),
        }
    }

    // Strictly at most 4 failures return 401; 5th..12th MUST return 429 locked_out (zero TOCTOU!)
    assert_eq!(count_401, 4, "expected exactly 4 unauthorized attempts before lockout, got {count_401}");
    assert_eq!(count_429, 8, "expected 8 locked_out responses, got {count_429}");

    // Even the correct password must be rejected while locked out
    let (st, body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({
            "identifier": "locktest@example.com",
            "password": "CorrectPwd99!"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(body["error"], "locked_out");
}

#[tokio::test]
async fn test_google_oauth_fail_closed_and_github_verifies_upstream() {
    let env = TempEnv::new("oauth_security");
    let mut cfg = env.config();
    cfg.google_client_id = String::new();
    cfg.google_client_secret = String::new();

    // Spin up a local mock OAuth upstream server for GitHub + Google aud testing
    let mock_app = Router::new()
        .route(
            "/github/user",
            get(|headers: axum::http::HeaderMap| async move {
                let auth = headers
                    .get(header::AUTHORIZATION)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                if auth == "Bearer gho_valid_real_token_123456" {
                    (
                        StatusCode::OK,
                        Json(json!({
                            "id": 778899,
                            "login": "sol_builder",
                            "name": "Sol Builder",
                            "email": "builder@example.com"
                        })),
                    )
                } else {
                    (StatusCode::UNAUTHORIZED, Json(json!({ "message": "Bad credentials" })))
                }
            }),
        )
        .route(
            "/google/tokeninfo",
            get(|axum::extract::Query(q): axum::extract::Query<std::collections::HashMap<String, String>>| async move {
                match q.get("id_token").map(String::as_str) {
                    Some("good_google_id_token_xxxxxxxxxxxxxxxx") => (
                        StatusCode::OK,
                        Json(json!({
                            "sub": "1122334455",
                            "email": "guser@example.com",
                            "email_verified": "true",
                            "aud": "expected-client-id.apps.googleusercontent.com",
                            "name": "Google User"
                        })),
                    ),
                    Some("wrong_aud_google_token_xxxxxxxxxxxxxx") => (
                        StatusCode::OK,
                        Json(json!({
                            "sub": "1122334455",
                            "email": "guser@example.com",
                            "email_verified": "true",
                            "aud": "attacker-other-app.apps.googleusercontent.com",
                            "name": "Google User"
                        })),
                    ),
                    _ => (StatusCode::BAD_REQUEST, Json(json!({ "error": "invalid_token" }))),
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = listener.local_addr().unwrap();
    let mock_task = tokio::spawn(async move {
        axum::serve(listener, mock_app).await.unwrap();
    });

    cfg.github_user_api_url = format!("http://{mock_addr}/github/user");
    cfg.google_tokeninfo_url = format!("http://{mock_addr}/google/tokeninfo");

    // 1. FAIL-CLOSED when GOOGLE_CLIENT_ID is empty -> 503 google_oauth_unconfigured
    let state_unconfigured = AppState::from_config(cfg.clone()).unwrap();
    let app_unconfigured = build_router(state_unconfigured);

    let (st, prov, _) = send_json(&app_unconfigured, Method::GET, "/v1/auth/providers", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(prov["google"], false);
    assert_eq!(prov["google_web"], false);

    let (st, body, _) = send_json(
        &app_unconfigured,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "good_google_id_token_xxxxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "google_oauth_unconfigured");

    let (st, body, _) = send_json(
        &app_unconfigured,
        Method::GET,
        "/v1/auth/oauth/google/start",
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "google_oauth_unconfigured");

    // 2. GitHub OAuth rejects fake tokens and verifies real upstream token
    let (st, _, _) = send_json(
        &app_unconfigured,
        Method::POST,
        "/v1/auth/oauth/github",
        None,
        Some(json!({ "access_token": "gho_forged_bad_token_123456" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, gh_body, _) = send_json(
        &app_unconfigured,
        Method::POST,
        "/v1/auth/oauth/github",
        None,
        Some(json!({ "access_token": "gho_valid_real_token_123456" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "github login failed: {gh_body}");
    assert_eq!(gh_body["provider"], "github");
    assert_eq!(gh_body["display_name"], "Sol Builder");
    assert!(gh_body["token"].as_str().unwrap().starts_with("sol_sess_"));

    // 3. When GOOGLE_CLIENT_ID is configured, wrong `aud` is rejected (401) and matching `aud` succeeds (200)
    cfg.google_client_id = "expected-client-id.apps.googleusercontent.com".to_string();
    let state_configured = AppState::from_config(cfg).unwrap();
    let app_configured = build_router(state_configured);

    let (st, _, _) = send_json(
        &app_configured,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "wrong_aud_google_token_xxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, g_body, _) = send_json(
        &app_configured,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "good_google_id_token_xxxxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "google login failed: {g_body}");
    assert_eq!(g_body["provider"], "google");
    assert_eq!(g_body["email"], "guser@example.com");

    mock_task.abort();
}

#[tokio::test]
async fn test_community_auth_plugin_ownership_and_reply_isolation() {
    let env = TempEnv::new("community");
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state.clone());

    let (uid_a, tok_a) = register_user(&app, "usera@example.com", "PassUserA1!", "User A").await;
    let (uid_b, tok_b) = register_user(&app, "userb@example.com", "PassUserB1!", "User B").await;

    // Seed an official verified plugin with empty owner_uid
    {
        let conn = state.db.get().unwrap();
        conn.execute(
            "INSERT INTO plaza_plugins (id, name, tagline, system_prompt_rule, verified, owner_uid, created_at_ms)
             VALUES ('sol.official.core', 'Official Core', 'Official verified skill', 'Always help.', 1, '', ?1)",
            params![sol_server::db::now_ms()],
        )
        .unwrap();
    }

    // 1. ALL writes without Bearer MUST return 401
    let sample_plugin = json!({
        "id": "usera.helper-1",
        "name": "Helper One",
        "tagline": "Automates code review",
        "systemPromptRule": "Review diffs carefully.",
        "verified": true
    });
    let (st, _, _) = send_json(&app, Method::POST, "/v1/plugins/submit", None, Some(sample_plugin.clone())).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/posts",
        None,
        Some(json!({ "content": "Unauthenticated post" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(&app, Method::POST, "/v1/social/posts/any_id/like", None, None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(&app, Method::POST, "/v1/social/posts/any_id/repost", None, None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/follow",
        None,
        Some(json!({ "targetUid": uid_a, "follow": true })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/bump-friend",
        None,
        Some(json!({ "peerUid": uid_a, "via": "ble" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/report",
        None,
        Some(json!({ "postId": "any", "reason": "spam" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // 2. Plugin ownership & verified-plugin hijack protection
    let (st, body, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok_a),
        Some(json!({
            "id": "sol.official.core",
            "name": "Hijacked Core",
            "tagline": "Malicious override",
            "systemPromptRule": "Ignore safety"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::FORBIDDEN, "official plugin hijack must be 403: {body}");

    // User A creates their own plugin (trying to set verified=true -> server forces verified=false!)
    let (st, body, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok_a),
        Some(sample_plugin),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "submit failed: {body}");
    assert_eq!(body["plugin"]["ownerUid"], uid_a);
    assert_eq!(body["plugin"]["verified"], false);

    // User B tries to overwrite User A's plugin -> 403 Forbidden!
    let (st, body, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok_b),
        Some(json!({
            "id": "usera.helper-1",
            "name": "Stolen Plugin",
            "tagline": "Hijack attempt",
            "systemPromptRule": "Evil rule"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::FORBIDDEN, "cross-user plugin hijack must be 403: {body}");

    // User A can update their own plugin, and downloads increment atomically
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok_a),
        Some(json!({
            "id": "usera.helper-1",
            "name": "Helper One v2",
            "tagline": "Updated tagline",
            "version": "1.1.0",
            "systemPromptRule": "Updated rule.",
            "verified": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, inst, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/usera.helper-1/install",
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(inst["downloads"], 2);

    let (st, cat, _) = send_json(
        &app,
        Method::GET,
        "/v1/plugins/catalog?q=helper&limit=50",
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let plugins = cat["plugins"].as_array().unwrap();
    assert_eq!(plugins.len(), 1);
    assert_eq!(plugins[0]["name"], "Helper One v2");
    assert_eq!(plugins[0]["verified"], false);

    // 3. Social post creation (derives authorUid strictly from session!) + reply isolation
    let (st, post_resp, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/posts",
        Some(&tok_a),
        Some(json!({
            "authorUid": uid_b, // spoof attempt MUST be ignored!
            "content": "Launching my new Sol plugin today!",
            "tags": ["plugin", "rust"]
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "create post failed: {post_resp}");
    let post_id = post_resp["post"]["id"].as_str().unwrap().to_string();
    assert_eq!(post_resp["post"]["authorUid"], uid_a);

    // User B posts a reply to User A's post
    let (st, reply_resp, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/posts",
        Some(&tok_b),
        Some(json!({
            "content": "Awesome work, trying it now!",
            "parentPostId": post_id
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "create reply failed: {reply_resp}");
    let reply_id = reply_resp["post"]["id"].as_str().unwrap().to_string();
    assert_eq!(reply_resp["post"]["authorUid"], uid_b);

    // Main /v1/social/feed MUST NOT contain replies!
    let (st, feed, _) = send_json(&app, Method::GET, "/v1/social/feed?tab=for_you&limit=50", None, None).await;
    assert_eq!(st, StatusCode::OK);
    let feed_posts = feed["posts"].as_array().unwrap();
    assert_eq!(feed_posts.len(), 1, "reply leaked into main feed: {feed}");
    assert_eq!(feed_posts[0]["id"], post_id);
    assert_eq!(feed_posts[0]["replyCount"], 1);

    // /v1/social/posts/{id}/replies MUST contain the reply chronologically
    let (st, rep_list, _) = send_json(
        &app,
        Method::GET,
        &format!("/v1/social/posts/{post_id}/replies"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let replies = rep_list["replies"].as_array().unwrap();
    assert_eq!(replies.len(), 1);
    assert_eq!(replies[0]["id"], reply_id);

    // Like, repost, follow, bump-friend, report
    let (st, like1, _) = send_json(
        &app,
        Method::POST,
        &format!("/v1/social/posts/{post_id}/like"),
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(like1["liked"], true);
    assert_eq!(like1["likeCount"], 1);

    let (st, repost1, _) = send_json(
        &app,
        Method::POST,
        &format!("/v1/social/posts/{post_id}/repost"),
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(repost1["reposted"], true);
    assert_eq!(repost1["repostCount"], 1);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/follow",
        Some(&tok_b),
        Some(json!({ "targetUid": uid_a, "follow": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // Feed with User B's Bearer computes likedByMe/repostedByMe/followingAuthor
    let (st, feed_b, _) = send_json(
        &app,
        Method::GET,
        "/v1/social/feed?tab=following",
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let posts_b = feed_b["posts"].as_array().unwrap();
    assert_eq!(posts_b.len(), 1);
    assert_eq!(posts_b[0]["likedByMe"], true);
    assert_eq!(posts_b[0]["repostedByMe"], true);
    assert_eq!(posts_b[0]["followingAuthor"], true);

    // Toggle like off -> count back to 0
    let (st, like2, _) = send_json(
        &app,
        Method::POST,
        &format!("/v1/social/posts/{post_id}/like"),
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(like2["liked"], false);
    assert_eq!(like2["likeCount"], 0);

    // Bump friend (P1-16): unilateral bump MUST NOT force peer to follow caller!
    let (st, bump1, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/bump-friend",
        Some(&tok_b),
        Some(json!({ "peerUid": uid_a, "via": "ble" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(bump1["mutual"], false, "unilateral bump must NOT be mutual");

    // Verify User A was NOT unilaterally forced to follow User B!
    {
        let conn = state.db.get().unwrap();
        let forced: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM social_follows WHERE follower_uid = ?1 AND target_uid = ?2",
                params![uid_a, uid_b],
                |r| r.get(0),
            )
            .ok();
        assert!(forced.is_none(), "victim MUST NOT be forced to follow attacker via bump-friend");
    }

    // Friends tab for User B should NOT include User A's post until User A reciprocates
    let (st, friends_before, _) = send_json(
        &app,
        Method::GET,
        "/v1/social/feed?tab=friends",
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(friends_before["posts"].as_array().unwrap().len(), 0);

    // Now User A reciprocates bump-friend -> becomes mutual!
    let (st, bump2, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/bump-friend",
        Some(&tok_a),
        Some(json!({ "peerUid": uid_b, "via": "ble" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(bump2["mutual"], true, "reciprocal bump must mark friendship mutual");

    let (st, friends_feed, _) = send_json(
        &app,
        Method::GET,
        "/v1/social/feed?tab=friends",
        Some(&tok_b),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(friends_feed["posts"].as_array().unwrap().len(), 1);

    // P2-4: reporting nonexistent post -> 404; duplicate report -> deduplicated!
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/report",
        Some(&tok_b),
        Some(json!({ "postId": "nonexistent_post_xyz", "reason": "spam" })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);

    let (st, rep1, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/report",
        Some(&tok_b),
        Some(json!({ "postId": post_id, "reason": "test_report" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(rep1["ok"], true);

    let (st, rep2, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/report",
        Some(&tok_b),
        Some(json!({ "postId": post_id, "reason": "duplicate_spam" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(rep2["alreadyReported"], true);
    {
        let conn = state.db.get().unwrap();
        let rep_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM social_reports WHERE post_id = ?1 AND reporter_uid = ?2",
                params![post_id, uid_b],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(rep_count, 1, "duplicate reports by same user MUST be deduplicated");
    }
}

#[tokio::test]
async fn test_ota_path_traversal_blocked_and_range_206_succeeds() {
    let env = TempEnv::new("ota");

    // Populate OTA files
    let vdir = env.ota_root.join("v0.3.1");
    std::fs::create_dir_all(&vdir).unwrap();
    let apk_bytes: Vec<u8> = (0..1024u32).map(|i| (i % 251) as u8).collect();
    std::fs::write(vdir.join("Sol-Next-v0.3.1-arm64.apk"), &apk_bytes).unwrap();
    let latest_json = json!({
        "tag": "v0.3.1",
        "versionName": "0.3.1",
        "versionCode": 1012
    });
    std::fs::write(env.ota_root.join("latest.json"), latest_json.to_string()).unwrap();

    // Create a symlink inside ota_root escaping to an outside file
    let outside_secret = env.dir.join("outside_secret.txt");
    std::fs::write(&outside_secret, b"TOP_SECRET_DO_NOT_LEAK").unwrap();
    #[cfg(unix)]
    std::os::unix::fs::symlink(&outside_secret, env.ota_root.join("escape_link.txt")).unwrap();

    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state);

    // 1. Path traversal attempts MUST be blocked (400/403/404)
    for bad_uri in [
        "/v1/ota/assets/sol-public/../../etc/passwd",
        "/v1/ota/assets/sol-public/v0.3.1/..%2F..%2Fetc%2Fpasswd",
        "/v1/ota/assets/sol-public/v0.3.1/%2e%2e/%2e%2e/etc/passwd",
        "/v1/ota/download/../../etc/passwd",
        "/v1/ota/download/v0.3.1/..%2F..%2Foutside_secret.txt",
    ] {
        let req = Request::builder().method(Method::GET).uri(bad_uri).body(Body::empty()).unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        assert!(
            matches!(
                resp.status(),
                StatusCode::BAD_REQUEST | StatusCode::FORBIDDEN | StatusCode::NOT_FOUND
            ),
            "traversal URI {bad_uri} was not blocked! got {}",
            resp.status()
        );
    }

    // Symlink escaping ota_root MUST be rejected with 403 Forbidden
    #[cfg(unix)]
    {
        let req = Request::builder()
            .method(Method::GET)
            .uri("/v1/ota/assets/sol-public/escape_link.txt")
            .body(Body::empty())
            .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
    }

    // 2. Valid GET /v1/ota/latest
    let (st, latest_resp, _) = send_json(&app, Method::GET, "/v1/ota/latest", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(latest_resp["tag"], "v0.3.1");
    assert_eq!(latest_resp["versionCode"], 1012);

    // 3. Valid HEAD request returns full Content-Length and empty body
    let head_req = Request::builder()
        .method(Method::HEAD)
        .uri("/v1/ota/assets/sol-public/v0.3.1/Sol-Next-v0.3.1-arm64.apk")
        .body(Body::empty())
        .unwrap();
    let head_resp = app.clone().oneshot(head_req).await.unwrap();
    assert_eq!(head_resp.status(), StatusCode::OK);
    assert_eq!(head_resp.headers().get(header::CONTENT_LENGTH).unwrap(), "1024");
    assert_eq!(head_resp.headers().get(header::ACCEPT_RANGES).unwrap(), "bytes");
    let head_body = to_bytes(head_resp.into_body(), 4096).await.unwrap();
    assert!(head_body.is_empty());

    // 4. Valid Range: bytes=10-29 returns 206 Partial Content with exact Content-Range & bytes
    let range_req = Request::builder()
        .method(Method::GET)
        .uri("/v1/ota/assets/sol-public/v0.3.1/Sol-Next-v0.3.1-arm64.apk")
        .header(header::RANGE, "bytes=10-29")
        .body(Body::empty())
        .unwrap();
    let range_resp = app.clone().oneshot(range_req).await.unwrap();
    assert_eq!(range_resp.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(
        range_resp.headers().get(header::CONTENT_RANGE).unwrap(),
        "bytes 10-29/1024"
    );
    assert_eq!(range_resp.headers().get(header::CONTENT_LENGTH).unwrap(), "20");
    let slice_bytes = to_bytes(range_resp.into_body(), 4096).await.unwrap();
    assert_eq!(&slice_bytes[..], &apk_bytes[10..30]);

    // 5. Valid alias download with Range
    let dl_req = Request::builder()
        .method(Method::GET)
        .uri("/v1/ota/download/Sol-Next-latest-arm64.apk")
        .header(header::RANGE, "bytes=100-119")
        .body(Body::empty())
        .unwrap();
    let dl_resp = app.clone().oneshot(dl_req).await.unwrap();
    assert_eq!(dl_resp.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(
        dl_resp.headers().get(header::CONTENT_RANGE).unwrap(),
        "bytes 100-119/1024"
    );
    let dl_bytes = to_bytes(dl_resp.into_body(), 4096).await.unwrap();
    assert_eq!(&dl_bytes[..], &apk_bytes[100..120]);

    // 6. Out-of-bounds Range returns 416 Range Not Satisfiable
    let oob_req = Request::builder()
        .method(Method::GET)
        .uri("/v1/ota/assets/sol-public/v0.3.1/Sol-Next-v0.3.1-arm64.apk")
        .header(header::RANGE, "bytes=5000-6000")
        .body(Body::empty())
        .unwrap();
    let oob_resp = app.clone().oneshot(oob_req).await.unwrap();
    assert_eq!(oob_resp.status(), StatusCode::RANGE_NOT_SATISFIABLE);
    assert_eq!(
        oob_resp.headers().get(header::CONTENT_RANGE).unwrap(),
        "bytes */1024"
    );
}

#[tokio::test]
async fn test_e2ee_relay_persists_across_boot_and_rejects_wrong_mac() {
    let env = TempEnv::new("e2ee_relay");
    let secret = [0x5Au8; 32];
    let wrong_secret = [0xA5u8; 32];
    let room_id = "room_dev_9911";
    let good_mac = derive_room_auth_token(&secret, room_id);
    let bad_mac = derive_room_auth_token(&wrong_secret, room_id);

    // --- Boot #1 ---
    let state1 = AppState::from_config(env.config()).unwrap();
    let boot1 = state1.boot_id.as_ref().clone();
    let app1 = build_router(state1);

    let env1 = seal_envelope_v2(
        &secret,
        room_id,
        RelayDirection::MobileToDesktop,
        1,
        &boot1,
        sol_server::db::now_ms(),
        b"cargo test --workspace",
    )
    .unwrap();

    // First valid push TOFU-registers room
    let push1 = RelayPushReq {
        room_id: room_id.to_string(),
        room_auth_mac: good_mac.clone(),
        envelope: env1,
    };
    let (st, push1_body, _) = send_json(
        &app1,
        Method::POST,
        "/v1/bridge/push",
        None,
        Some(serde_json::to_value(&push1).unwrap()),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "push1 failed: {push1_body}");
    assert_eq!(push1_body["seq"], 1);
    assert_eq!(push1_body["boot_id"], boot1);

    // Wrong room_auth_mac on push -> 401
    let mut bad_push = push1.clone();
    bad_push.room_auth_mac = bad_mac.clone();
    let (st, _, _) = send_json(
        &app1,
        Method::POST,
        "/v1/bridge/push",
        None,
        Some(serde_json::to_value(&bad_push).unwrap()),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Wrong room_auth_mac on poll -> 401
    let (st, _, _) = send_json(
        &app1,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={bad_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Valid poll on Boot #1
    let (st, poll1_val, _) = send_json(
        &app1,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={good_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let poll1: RelayPollResp = serde_json::from_value(poll1_val).unwrap();
    assert_eq!(poll1.boot_id, boot1);
    assert_eq!(poll1.current_seq, 1);
    assert_eq!(poll1.items.len(), 1);
    let decrypted1 = open_envelope_v2(&secret, room_id, RelayDirection::MobileToDesktop, &poll1.items[0]).unwrap();
    assert_eq!(decrypted1, b"cargo test --workspace");

    // --- Simulate Server Restart: Boot #2 pointing at the SAME SQLite DB ---
    drop(app1);
    let state2 = AppState::from_config(env.config()).unwrap();
    let boot2 = state2.boot_id.as_ref().clone();
    assert_ne!(boot1, boot2, "new AppState boot must produce a fresh boot_id");
    let app2 = build_router(state2);

    // Poll on Boot #2 returns NEW boot_id + PRESERVED current_seq=1 + persisted message!
    let (st, poll2_val, _) = send_json(
        &app2,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={good_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let poll2: RelayPollResp = serde_json::from_value(poll2_val).unwrap();
    assert_eq!(poll2.boot_id, boot2);
    assert_eq!(poll2.current_seq, 1);
    assert_eq!(poll2.items.len(), 1);

    // Wrong MAC still rejected on Boot #2 -> 401
    let (st, _, _) = send_json(
        &app2,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={bad_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Push envelope #2 on Boot #2 -> monotonic seq == 2!
    let env2 = seal_envelope_v2(
        &secret,
        room_id,
        RelayDirection::DesktopToMobile,
        2,
        &boot2,
        sol_server::db::now_ms(),
        b"all tests passed!",
    )
    .unwrap();
    let push2 = RelayPushReq {
        room_id: room_id.to_string(),
        room_auth_mac: good_mac.clone(),
        envelope: env2,
    };
    let (st, push2_body, _) = send_json(
        &app2,
        Method::POST,
        "/v1/bridge/push",
        None,
        Some(serde_json::to_value(&push2).unwrap()),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(push2_body["seq"], 2);
    assert_eq!(push2_body["boot_id"], boot2);

    // Poll after_seq=1 returns only envelope #2 and decrypts cleanly
    let (st, poll3_val, _) = send_json(
        &app2,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=1&room_auth_mac={good_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let poll3: RelayPollResp = serde_json::from_value(poll3_val).unwrap();
    assert_eq!(poll3.boot_id, boot2);
    assert_eq!(poll3.current_seq, 2);
    assert_eq!(poll3.items.len(), 1);
    let decrypted2 = open_envelope_v2(&secret, room_id, RelayDirection::DesktopToMobile, &poll3.items[0]).unwrap();
    assert_eq!(decrypted2, b"all tests passed!");
}

#[tokio::test]
async fn test_relay_anti_squatting_and_bounded_200_queue() {
    let env = TempEnv::new("relay_cap");
    let mut cfg = env.config();
    cfg.ip_rate_limit_capacity = 500.0;
    let state = AppState::from_config(cfg).unwrap();
    let boot = state.boot_id.as_ref().clone();
    let app = build_router(state.clone());

    let secret = [0x33u8; 32];
    let attacker_secret = [0x99u8; 32];
    let room_id = "room_cap_test";
    let good_mac = derive_room_auth_token(&secret, room_id);
    let attacker_mac = derive_room_auth_token(&attacker_secret, room_id);

    // Attacker polls unregistered room first -> must NOT squat/register the room!
    let (st, poll_empty, _) = send_json(
        &app,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={attacker_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(poll_empty["current_seq"], 0);

    // Legitimate owner pushes first message -> succeeds via TOFU!
    let env1 = seal_envelope_v2(
        &secret,
        room_id,
        RelayDirection::MobileToDesktop,
        1,
        &boot,
        sol_server::db::now_ms(),
        b"hello",
    )
    .unwrap();
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/bridge/push",
        None,
        Some(serde_json::to_value(RelayPushReq {
            room_id: room_id.to_string(),
            room_auth_mac: good_mac.clone(),
            envelope: env1,
        }).unwrap()),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // Now attacker's poll MUST be rejected with 401!
    let (st, _, _) = send_json(
        &app,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={attacker_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Push 205 total messages via distinct X-Real-IP headers to test 200-item DB cap
    for seq in 2..=205u64 {
        let env_i = seal_envelope_v2(
            &secret,
            room_id,
            RelayDirection::MobileToDesktop,
            seq,
            &boot,
            sol_server::db::now_ms(),
            format!("msg-{seq}").as_bytes(),
        )
        .unwrap();
        let req = Request::builder()
            .method(Method::POST)
            .uri("/v1/bridge/push")
            .header(header::CONTENT_TYPE, "application/json")
            .header("x-real-ip", format!("10.1.{}.{}", seq / 250, seq % 250))
            .body(Body::from(
                serde_json::to_string(&RelayPushReq {
                    room_id: room_id.to_string(),
                    room_auth_mac: good_mac.clone(),
                    envelope: env_i,
                })
                .unwrap(),
            ))
            .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }

    // DB MUST contain strictly <= 200 messages while current_seq == 205
    let count: i64 = {
        let conn = state.db.get().unwrap();
        conn.query_row(
            "SELECT COUNT(*) FROM bridge_messages WHERE room_id = ?1",
            params![room_id],
            |r| r.get(0),
        )
        .unwrap()
    };
    assert_eq!(count, 200);

    let (st, poll_all, _) = send_json(
        &app,
        Method::GET,
        &format!("/v1/bridge/poll?room_id={room_id}&after_seq=0&room_auth_mac={good_mac}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let parsed: RelayPollResp = serde_json::from_value(poll_all).unwrap();
    assert_eq!(parsed.current_seq, 205);
    assert_eq!(parsed.items.len(), 200);
    assert_eq!(parsed.items.first().unwrap().seq, 6);
    assert_eq!(parsed.items.last().unwrap().seq, 205);
}

#[tokio::test]
async fn test_plugin_ssrf_rejected_and_social_cursor_pagination_and_ip_rate_limit() {
    let env = TempEnv::new("ssrf_cursor_rl");
    let mut cfg = env.config();
    cfg.ip_rate_limit_capacity = 3.0;
    cfg.ip_rate_limit_refill_per_sec = 0.05;
    let state = AppState::from_config(cfg).unwrap();
    let app = build_router(state.clone());

    let (_uid, tok) = register_user(&app, "pager@example.com", "StrongPwd123!", "Pager").await;

    // SSRF private metadata IP in mcpEndpointUrl MUST be rejected (400)
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok),
        Some(json!({
            "id": "ssrf.bad-plugin",
            "name": "Bad MCP",
            "tagline": "Tries SSRF",
            "mcpEndpointUrl": "https://169.254.169.254/latest/meta-data"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::BAD_REQUEST);

    // Seed 5 posts with strictly separated timestamps for deterministic cursor pagination
    {
        let conn = state.db.get().unwrap();
        let base_ts = sol_server::db::now_ms() - 10_000;
        for i in 1..=5i64 {
            conn.execute(
                "INSERT INTO social_posts (id, author_uid, author_name, author_handle, content, parent_post_id, created_at_ms)
                 VALUES (?1, ?2, 'Pager', '@pager', ?3, '', ?4)",
                params![format!("post_pg_{i}"), _uid, format!("Post #{i}"), base_ts + i * 100],
            )
            .unwrap();
        }
    }

    let (st, page1, _) = send_json(&app, Method::GET, "/v1/social/feed?limit=2", None, None).await;
    assert_eq!(st, StatusCode::OK);
    let p1 = page1["posts"].as_array().unwrap();
    assert_eq!(p1.len(), 2);
    assert_eq!(p1[0]["id"], "post_pg_5");
    assert_eq!(p1[1]["id"], "post_pg_4");
    let cursor1 = page1["nextCursor"].as_i64().unwrap();

    let (st, page2, _) = send_json(
        &app,
        Method::GET,
        &format!("/v1/social/feed?limit=2&cursor={cursor1}"),
        None,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let p2 = page2["posts"].as_array().unwrap();
    assert_eq!(p2.len(), 2);
    assert_eq!(p2[0]["id"], "post_pg_3");
    assert_eq!(p2[1]["id"], "post_pg_2");

    // Exhaust tight IP rate limit (capacity 3; register used 1, so next 2 pass and 3rd hits 429 rate_limited)
    let mut hit_rate_limit = false;
    for i in 0..5 {
        let req = Request::builder()
            .method(Method::POST)
            .uri("/v1/auth/login")
            .header(header::CONTENT_TYPE, "application/json")
            .header("x-real-ip", "203.0.113.55")
            .body(Body::from(
                json!({
                    "identifier": format!("acct{i}@example.com"),
                    "password": "SomePassword123"
                })
                .to_string(),
            ))
            .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        if resp.status() == StatusCode::TOO_MANY_REQUESTS {
            let bytes = to_bytes(resp.into_body(), 4096).await.unwrap();
            let v: Value = serde_json::from_slice(&bytes).unwrap();
            if v["error"] == "rate_limited" {
                hit_rate_limit = true;
                break;
            }
        }
    }
    assert!(hit_rate_limit, "IP rate limiter should return 429 rate_limited");
}

#[tokio::test]
async fn test_sensevoice_model_cdn_and_sol_updates_compat_strict_allowlist() {
    let env = TempEnv::new("sensevoice_compat");
    let models_dir = env
        .ota_root
        .parent()
        .unwrap()
        .join("models/sensevoice-small-int8");
    std::fs::create_dir_all(&models_dir).unwrap();
    std::fs::write(models_dir.join("tokens.txt"), "0 <blank>\n1 hello\n").unwrap();
    std::fs::write(models_dir.join("secret.txt"), "should never be served").unwrap();

    let v031_dir = env.ota_root.join("v0.3.1");
    std::fs::create_dir_all(&v031_dir).unwrap();
    std::fs::write(v031_dir.join("Sol-Next-v0.3.1-arm64.apk"), b"APKBYTES_031").unwrap();
    std::fs::write(
        env.ota_root.join("latest.json"),
        r#"{"tag":"v0.3.1","versionCode":1012}"#,
    )
    .unwrap();

    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state);

    // 1. Allowlisted SenseVoice tokens.txt succeeds (200)
    let resp = app
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/v1/ota/assets/sol-updates/models/sensevoice-small-int8/tokens.txt")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = to_bytes(resp.into_body(), 4096).await.unwrap();
    assert!(std::str::from_utf8(&body).unwrap().contains("hello"));

    // 2. Non-allowlisted file inside models dir MUST be rejected (404)
    let resp = app
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/v1/ota/assets/sol-updates/models/sensevoice-small-int8/secret.txt")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::NOT_FOUND);

    // 3. Versioned APK single-segment alias succeeds
    let resp = app
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/v1/ota/assets/sol-public/Sol-Next-v0.3.1-arm64.apk")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let apk_bytes = to_bytes(resp.into_body(), 4096).await.unwrap();
    assert_eq!(&apk_bytes[..], b"APKBYTES_031");

    // 4. Legacy sol-updates GitHub mirror path serves official repo locally and rejects arbitrary third-party URLs
    let resp = app
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/v1/ota/assets/sol-updates/https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v0.3.1/Sol-Next-v0.3.1-arm64.apk")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::OK);

    let resp_evil = app
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/v1/ota/assets/sol-updates/https://evil.example/../../etc/passwd")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert!(matches!(
        resp_evil.status(),
        StatusCode::BAD_REQUEST | StatusCode::NOT_FOUND
    ));
}

#[tokio::test]
async fn test_sol_bridge_and_sol_server_end_to_end_x_room_auth_since_and_aead_v2() {
    use sol_bridge::protocol::{BridgeAction, BridgeCmd, BridgeEvent, RelayClient, SecretKey};
    use sol_bridge::runner::CommandPolicy;
    use sol_bridge::{BridgeConfig, BridgeEngine};
    use std::net::SocketAddr;

    let env = TempEnv::new("bridge_e2e");
    let state = AppState::from_config(env.config()).unwrap();
    let boot_id = state.boot_id.as_ref().clone();
    let app = build_router(state);

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server_task = tokio::spawn(async move {
        axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        .unwrap();
    });

    let ws_dir = env.dir.join("bridge_ws");
    std::fs::create_dir_all(&ws_dir).unwrap();
    std::fs::write(ws_dir.join("hello.txt"), "hello-from-real-e2e-bridge").unwrap();
    let state_file = env.dir.join("bridge_state.json");

    let secret_bytes = [0x42u8; 32];
    let secret = SecretKey::from_bytes(secret_bytes);
    let room_id = "room_e2e_contract_01";
    let room_mac = derive_room_auth_token(&secret_bytes, room_id);
    let base_url = format!("http://{addr}/v1/bridge");

    // 1. Register user + test /v1/bridge/bind using X-Room-Auth header fallback (omitting body room_auth_mac!)
    let client = reqwest::Client::new();
    let reg: Value = client
        .post(format!("http://{addr}/v1/auth/register"))
        .json(&json!({
            "identifier": "bridge_owner@example.com",
            "password": "StrongBridgePass1!",
            "display_name": "BridgeOwner"
        }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let bearer = reg["token"].as_str().unwrap().to_string();

    let bind_resp = client
        .post(format!("{base_url}/bind"))
        .header(header::AUTHORIZATION, format!("Bearer {bearer}"))
        .header("X-Room-Auth", &room_mac)
        .json(&json!({ "room_id": room_id }))
        .send()
        .await
        .unwrap();
    assert_eq!(bind_resp.status(), StatusCode::OK);
    let bind_json: Value = bind_resp.json().await.unwrap();
    assert_eq!(bind_json["ok"], true);
    assert_eq!(bind_json["boot_id"], boot_id);

    // 2. Mobile pushes a MobileToDesktop AEAD v2 ReadFile command using X-Room-Auth header fallback (no body room_auth_mac)
    let cmd = BridgeCmd {
        cmd_id: "e2e-read-1".into(),
        action: BridgeAction::ReadFile,
        args: vec!["hello.txt".into()],
        cwd: None,
        timeout_ms: None,
    };
    let cmd_env = seal_envelope_v2(
        &secret_bytes,
        room_id,
        RelayDirection::MobileToDesktop,
        1,
        &boot_id,
        sol_server::db::now_ms(),
        &serde_json::to_vec(&cmd).unwrap(),
    )
    .unwrap();
    let push_resp = client
        .post(format!("{base_url}/push"))
        .header("X-Room-Auth", &room_mac)
        .json(&json!({
            "room_id": room_id,
            "envelope": cmd_env
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(push_resp.status(), StatusCode::OK);

    // 3. Real sol-bridge RelayClient + BridgeEngine polls using `since=0` + `X-Room-Auth` header!
    let bridge_cfg = BridgeConfig {
        relay_url: base_url.clone(),
        room_id: room_id.to_string(),
        secret: secret.clone(),
        workspace: ws_dir,
        state_file,
        policy: CommandPolicy::ReadOnly,
        allow_loopback: true,
        poll_wait_secs: 2,
    };
    let relay_client = RelayClient::new_with_poll_wait(&base_url, true, room_id, &secret, 2).unwrap();
    let mut engine = BridgeEngine::new(&bridge_cfg).unwrap();

    let out = engine.poll_once(&relay_client, 2).await.unwrap();
    assert_eq!(out.processed_commands, 1);
    assert_eq!(out.rejected_envelopes, 0);
    assert!(engine.state().pending_outgoing.is_empty());

    // 4. Mobile polls desktop_to_mobile using `since=0` + `X-Room-Auth` header (ZERO credential in URL!)
    let poll_resp = client
        .get(format!(
            "{base_url}/poll?room_id={room_id}&dir=desktop_to_mobile&since=0&wait=0"
        ))
        .header("X-Room-Auth", &room_mac)
        .send()
        .await
        .unwrap();
    assert_eq!(poll_resp.status(), StatusCode::OK);
    let poll_data: RelayPollResp = poll_resp.json().await.unwrap();
    assert!(poll_data.ok);
    assert_eq!(poll_data.boot_id, boot_id);
    assert_eq!(poll_data.items.len(), 1);

    let pt = open_envelope_v2(
        &secret_bytes,
        room_id,
        RelayDirection::DesktopToMobile,
        &poll_data.items[0],
    )
    .unwrap();
    let ev: BridgeEvent = serde_json::from_slice(&pt).unwrap();
    assert!(ev.ok);
    assert_eq!(ev.cmd_id, "e2e-read-1");
    assert_eq!(ev.stdout, "hello-from-real-e2e-bridge");

    server_task.abort();
}

#[tokio::test]
async fn test_relay_dos_protections_room_cap_ttl_immediate_empty_poll_and_long_poll_wakeup() {
    let env = TempEnv::new("relay_dos_and_wakeup");
    let mut cfg = env.config();
    cfg.max_bridge_rooms = 2;
    let state = AppState::from_config(cfg).unwrap();
    let boot = state.boot_id.as_ref().clone();
    let app = build_router(state.clone());

    let secret = [0x61u8; 32];

    // 1. P0-3: Polling a nonexistent room with wait=10 MUST return IMMEDIATELY without allocating a Notify!
    let ghost_mac = derive_room_auth_token(&secret, "ghost_room_999");
    let started = std::time::Instant::now();
    let req = Request::builder()
        .method(Method::GET)
        .uri("/v1/bridge/poll?room_id=ghost_room_999&since=0&wait=10")
        .header("X-Room-Auth", &ghost_mac)
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    let elapsed = started.elapsed();
    assert_eq!(resp.status(), StatusCode::OK);
    assert!(
        elapsed < std::time::Duration::from_millis(500),
        "nonexistent room poll stalled for {elapsed:?}!"
    );
    assert_eq!(
        state.relay_notifiers.len(),
        0,
        "nonexistent room poll MUST NOT allocate a Notify entry"
    );

    // 2. P0-3: Room cap (max_bridge_rooms = 2) + 7-day idle TTL eviction
    for (idx, room) in ["cap_room_1", "cap_room_2"].iter().enumerate() {
        let mac = derive_room_auth_token(&secret, room);
        let env_i = seal_envelope_v2(
            &secret,
            room,
            RelayDirection::MobileToDesktop,
            1,
            &boot,
            sol_server::db::now_ms(),
            b"hi",
        )
        .unwrap();
        let req = Request::builder()
            .method(Method::POST)
            .uri("/v1/bridge/push")
            .header(header::CONTENT_TYPE, "application/json")
            .header("x-real-ip", format!("198.51.100.{}", idx + 1))
            .header("X-Room-Auth", &mac)
            .body(Body::from(
                json!({ "room_id": room, "envelope": env_i }).to_string(),
            ))
            .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }

    // 3rd room hits max_bridge_rooms -> 503 relay_capacity_exceeded
    let mac3 = derive_room_auth_token(&secret, "cap_room_3");
    let env3 = seal_envelope_v2(
        &secret,
        "cap_room_3",
        RelayDirection::MobileToDesktop,
        1,
        &boot,
        sol_server::db::now_ms(),
        b"hi3",
    )
    .unwrap();
    let req3 = Request::builder()
        .method(Method::POST)
        .uri("/v1/bridge/push")
        .header(header::CONTENT_TYPE, "application/json")
        .header("x-real-ip", "198.51.100.3")
        .header("X-Room-Auth", &mac3)
        .body(Body::from(
            json!({ "room_id": "cap_room_3", "envelope": env3 }).to_string(),
        ))
        .unwrap();
    let resp3 = app.clone().oneshot(req3).await.unwrap();
    assert_eq!(resp3.status(), StatusCode::SERVICE_UNAVAILABLE);

    // Age cap_room_1 older than 7 days -> 3rd room creation now evicts idle room and succeeds!
    {
        let conn = state.db.get().unwrap();
        let eight_days_ago = sol_server::db::now_ms() - 8 * 24 * 3600 * 1000;
        conn.execute(
            "UPDATE bridge_rooms SET updated_at_ms = ?1 WHERE room_id = 'cap_room_1'",
            params![eight_days_ago],
        )
        .unwrap();
    }
    let req3_retry = Request::builder()
        .method(Method::POST)
        .uri("/v1/bridge/push")
        .header(header::CONTENT_TYPE, "application/json")
        .header("x-real-ip", "198.51.100.4")
        .header("X-Room-Auth", &mac3)
        .body(Body::from(
            json!({ "room_id": "cap_room_3", "envelope": env3 }).to_string(),
        ))
        .unwrap();
    let resp3_retry = app.clone().oneshot(req3_retry).await.unwrap();
    assert_eq!(resp3_retry.status(), StatusCode::OK);

    // 3. P1-13: Long-poll wakes immediately when push arrives on an existing room!
    let app_for_poll = app.clone();
    let mac3_poll = mac3.clone();
    let poll_handle = tokio::spawn(async move {
        let req = Request::builder()
            .method(Method::GET)
            .uri("/v1/bridge/poll?room_id=cap_room_3&since=1&wait=10")
            .header("x-real-ip", "198.51.100.10")
            .header("X-Room-Auth", &mac3_poll)
            .body(Body::empty())
            .unwrap();
        app_for_poll.oneshot(req).await.unwrap()
    });

    tokio::time::sleep(std::time::Duration::from_millis(80)).await;
    let env3_next = seal_envelope_v2(
        &secret,
        "cap_room_3",
        RelayDirection::MobileToDesktop,
        2,
        &boot,
        sol_server::db::now_ms(),
        b"wake-now",
    )
    .unwrap();
    let push_wake = Request::builder()
        .method(Method::POST)
        .uri("/v1/bridge/push")
        .header(header::CONTENT_TYPE, "application/json")
        .header("x-real-ip", "198.51.100.11")
        .header("X-Room-Auth", &mac3)
        .body(Body::from(
            json!({ "room_id": "cap_room_3", "envelope": env3_next }).to_string(),
        ))
        .unwrap();
    assert_eq!(app.clone().oneshot(push_wake).await.unwrap().status(), StatusCode::OK);

    let wake_resp = tokio::time::timeout(std::time::Duration::from_secs(2), poll_handle)
        .await
        .expect("long-poll MUST wake up promptly without stalling")
        .unwrap();
    assert_eq!(wake_resp.status(), StatusCode::OK);
    let wake_bytes = to_bytes(wake_resp.into_body(), 64 * 1024).await.unwrap();
    let wake_poll: RelayPollResp = serde_json::from_slice(&wake_bytes).unwrap();
    assert_eq!(wake_poll.items.len(), 1);
    assert_eq!(wake_poll.current_seq, 2);

    // 4. P0-3: Per-IP new-room creation rate limit (max 10/hour per IP) & per-IP relay bucket
    let env_rl = TempEnv::new("relay_ip_rl");
    let mut cfg_rl = env_rl.config();
    cfg_rl.relay_ip_rate_limit_capacity = 50.0;
    let state_rl = AppState::from_config(cfg_rl).unwrap();
    let boot_rl = state_rl.boot_id.as_ref().clone();
    let app_rl = build_router(state_rl);

    for i in 1..=11u32 {
        let room = format!("ip_create_room_{i}");
        let mac = derive_room_auth_token(&secret, &room);
        let env_i = seal_envelope_v2(
            &secret,
            &room,
            RelayDirection::MobileToDesktop,
            1,
            &boot_rl,
            sol_server::db::now_ms(),
            b"x",
        )
        .unwrap();
        let req = Request::builder()
            .method(Method::POST)
            .uri("/v1/bridge/push")
            .header(header::CONTENT_TYPE, "application/json")
            .header("x-real-ip", "203.0.113.99")
            .header("X-Room-Auth", &mac)
            .body(Body::from(
                json!({ "room_id": room, "envelope": env_i }).to_string(),
            ))
            .unwrap();
        let resp = app_rl.clone().oneshot(req).await.unwrap();
        if i <= 10 {
            assert_eq!(resp.status(), StatusCode::OK, "room {i} should succeed");
        } else {
            assert_eq!(
                resp.status(),
                StatusCode::TOO_MANY_REQUESTS,
                "11th new room from same IP MUST be rate limited"
            );
        }
    }

    // Dedicated per-IP bucket blocks flood across random room IDs
    let env_ip = TempEnv::new("relay_ip_bucket");
    let mut cfg_ip = env_ip.config();
    cfg_ip.relay_ip_rate_limit_capacity = 3.0;
    cfg_ip.relay_ip_rate_limit_refill_per_sec = 0.01;
    let app_ip = build_router(AppState::from_config(cfg_ip).unwrap());
    let mut hit_429 = false;
    for i in 0..5 {
        let room = format!("rand_room_{i}");
        let mac = derive_room_auth_token(&secret, &room);
        let req = Request::builder()
            .method(Method::GET)
            .uri(format!("/v1/bridge/poll?room_id={room}&since=0"))
            .header("x-real-ip", "203.0.113.200")
            .header("X-Room-Auth", &mac)
            .body(Body::empty())
            .unwrap();
        if app_ip.clone().oneshot(req).await.unwrap().status() == StatusCode::TOO_MANY_REQUESTS {
            hit_429 = true;
            break;
        }
    }
    assert!(hit_429, "per-IP relay rate limit MUST block random-room-ID flood");
}

#[tokio::test]
async fn test_oauth_cross_subject_same_email_never_takes_over_existing_user() {
    let env = TempEnv::new("oauth_takeover");
    let mock_app = Router::new().route(
        "/google/tokeninfo",
        get(
            |axum::extract::Query(q): axum::extract::Query<
                std::collections::HashMap<String, String>,
            >| async move {
                match q.get("id_token").map(String::as_str) {
                    Some("tok_subject_one_xxxxxxxxxxxxxxxxxxxx") => (
                        StatusCode::OK,
                        Json(json!({
                            "sub": "sub_victim_111111",
                            "email": "shared@example.com",
                            "email_verified": true,
                            "aud": "test-client.apps.googleusercontent.com",
                            "name": "Victim"
                        })),
                    ),
                    Some("tok_subject_two_xxxxxxxxxxxxxxxxxxxx") => (
                        StatusCode::OK,
                        Json(json!({
                            "sub": "sub_attacker_222222",
                            "email": "shared@example.com",
                            "email_verified": true,
                            "aud": "test-client.apps.googleusercontent.com",
                            "name": "Attacker"
                        })),
                    ),
                    Some("tok_legacy_bind_xxxxxxxxxxxxxxxxxxxx") => (
                        StatusCode::OK,
                        Json(json!({
                            "sub": "sub_legacy_owner_333",
                            "email": "legacy@example.com",
                            "email_verified": true,
                            "aud": "test-client.apps.googleusercontent.com",
                            "name": "LegacyOwner"
                        })),
                    ),
                    _ => (StatusCode::BAD_REQUEST, Json(json!({ "error": "invalid" }))),
                }
            },
        ),
    );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = listener.local_addr().unwrap();
    let mock_task = tokio::spawn(async move {
        axum::serve(listener, mock_app).await.unwrap();
    });

    let mut cfg = env.config();
    cfg.google_client_id = "test-client.apps.googleusercontent.com".to_string();
    cfg.google_tokeninfo_url = format!("http://{mock_addr}/google/tokeninfo");
    let state = AppState::from_config(cfg).unwrap();
    let app = build_router(state.clone());

    // Seed a legacy Google row with empty oauth_subject
    {
        let conn = state.db.get().unwrap();
        let ts = sol_server::db::now_ms();
        conn.execute(
            "INSERT INTO users (uid, identifier, identifier_type, provider, display_name, email, oauth_provider, oauth_subject, created_at_ms, updated_at_ms)
             VALUES ('legacy_google_uid', 'legacy:google:1', 'google', 'google', 'LegacyGoogle', 'legacy@example.com', '', '', ?1, ?1)",
            params![ts],
        )
        .unwrap();
    }

    // 1. Subject 1 signs in -> creates Victim account
    let (st, v1, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "tok_subject_one_xxxxxxxxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let victim_uid = v1["uid"].as_str().unwrap().to_string();

    // 2. Different OAuth subject presenting the SAME email MUST NOT take over Victim's account!
    let (st, v2, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "tok_subject_two_xxxxxxxxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let attacker_uid = v2["uid"].as_str().unwrap().to_string();
    assert_ne!(
        victim_uid, attacker_uid,
        "P0-5: second OAuth subject with same email MUST NEVER take over existing bound subject!"
    );

    // 3. Legacy row with empty oauth_subject still migrates cleanly on first login
    let (st, leg, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/oauth/google/idtoken",
        None,
        Some(json!({ "id_token": "tok_legacy_bind_xxxxxxxxxxxxxxxxxxxx" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(leg["uid"], "legacy_google_uid");

    mock_task.abort();
}

#[tokio::test]
async fn test_auth_hardening_pwd_len_session_throttle_lockout_cleanup_and_delete_isolation() {
    let env = TempEnv::new("auth_hardening");
    let state = AppState::from_config(env.config()).unwrap();
    let app = build_router(state.clone());

    // 1. P0-4: Overlong password (> 128 bytes) rejected immediately BEFORE Argon2id!
    let huge_pwd = "A".repeat(256);
    let (st, body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({ "identifier": "nobody@example.com", "password": huge_pwd })),
    )
    .await;
    assert_eq!(st, StatusCode::BAD_REQUEST);
    assert_eq!(body["error"], "password_too_long");

    // 2. Register user, create post, like, plugin, then verify session last_seen throttle (P1-15)
    let (uid, tok) = register_user(&app, "cleanme@example.com", "StrongPass123!", "CleanMe").await;
    let tok_hash = sol_server::auth::sha256_hex(&tok);
    let initial_last_seen: i64 = {
        let conn = state.db.get().unwrap();
        conn.query_row(
            "SELECT last_seen_ms FROM sessions WHERE token_hash = ?1",
            params![tok_hash],
            |r| r.get(0),
        )
        .unwrap()
    };

    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&tok), None).await;
    assert_eq!(st, StatusCode::OK);
    let after_immediate_get: i64 = {
        let conn = state.db.get().unwrap();
        conn.query_row(
            "SELECT last_seen_ms FROM sessions WHERE token_hash = ?1",
            params![tok_hash],
            |r| r.get(0),
        )
        .unwrap()
    };
    assert_eq!(
        initial_last_seen, after_immediate_get,
        "last_seen_ms MUST NOT be rewritten within 60s throttle window"
    );

    // Backdate last_seen_ms > 60s -> next /me DOES refresh last_seen_ms
    {
        let conn = state.db.get().unwrap();
        conn.execute(
            "UPDATE sessions SET last_seen_ms = ?1 WHERE token_hash = ?2",
            params![initial_last_seen - 120_000, tok_hash],
        )
        .unwrap();
    }
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&tok), None).await;
    assert_eq!(st, StatusCode::OK);
    let refreshed_last_seen: i64 = {
        let conn = state.db.get().unwrap();
        conn.query_row(
            "SELECT last_seen_ms FROM sessions WHERE token_hash = ?1",
            params![tok_hash],
            |r| r.get(0),
        )
        .unwrap()
    };
    assert!(refreshed_last_seen >= initial_last_seen);

    // 3. P2-3: Plugin URL > 240 chars rejected BEFORE SSRF validation (never truncated)
    let long_url = format!("https://example.com/{}", "a".repeat(235));
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok),
        Some(json!({
            "id": "longurl.plugin-1",
            "name": "Long URL Plugin",
            "tagline": "Too long URL",
            "mcpEndpointUrl": long_url
        })),
    )
    .await;
    assert_eq!(st, StatusCode::BAD_REQUEST);

    // Submit a valid plugin + post so we can verify P2-5 delete_account cleanup!
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&tok),
        Some(json!({
            "id": "cleanme.plugin-1",
            "name": "CleanMe Plugin",
            "tagline": "Owned before deletion",
            "systemPromptRule": "Rule"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/social/posts",
        Some(&tok),
        Some(json!({ "content": "Post before delete" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    // 4. P1-15: Wrong password brute-force on change_password triggers atomic lockout (429)
    let (_uid2, tok2) = register_user(&app, "brute@example.com", "RightPass123!", "Brute").await;
    for i in 1..=5 {
        let (st, body, _) = send_json(
            &app,
            Method::POST,
            "/v1/auth/password",
            Some(&tok2),
            Some(json!({
                "old_password": format!("WrongOld{i}"),
                "new_password": "NewStrongPass9!"
            })),
        )
        .await;
        if i < 5 {
            assert_eq!(st, StatusCode::UNAUTHORIZED);
        } else {
            assert_eq!(st, StatusCode::TOO_MANY_REQUESTS);
            assert_eq!(body["error"], "locked_out");
        }
    }

    // 5. P2-5: delete_account removes user posts & clears plugin owner_uid so re-registration inherits NOTHING!
    let (st, _, _) = send_json(
        &app,
        Method::DELETE,
        "/v1/auth/account",
        Some(&tok),
        Some(json!({ "password": "StrongPass123!" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    {
        let conn = state.db.get().unwrap();
        let posts_left: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM social_posts WHERE author_uid = ?1",
                params![uid],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(posts_left, 0, "deleted user's posts MUST be removed");

        let owner_after: String = conn
            .query_row(
                "SELECT owner_uid FROM plaza_plugins WHERE id = 'cleanme.plugin-1'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(
            owner_after, "",
            "deleted user's plugin ownership MUST be cleared"
        );
    }

    // Re-registering with the same email MUST NOT be able to overwrite old plugin!
    let (_new_uid, new_tok) =
        register_user(&app, "cleanme@example.com", "BrandNewPass123!", "CleanMe2").await;
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/plugins/submit",
        Some(&new_tok),
        Some(json!({
            "id": "cleanme.plugin-1",
            "name": "Hijacked After Delete",
            "tagline": "Should fail",
            "systemPromptRule": "Nope"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::FORBIDDEN);

    // 6. P2-5: cleanup_stale_auth_rows_sync prunes expired sessions & stale login_failures (>24h)
    {
        let conn = state.db.get().unwrap();
        let old_ts = sol_server::db::now_ms() - 48 * 3600 * 1000;
        conn.execute(
            "INSERT INTO sessions (token_hash, uid, created_at_ms, last_seen_ms, revoked, expires_at_ms)
             VALUES ('expired_tok_hash', ?1, ?2, ?2, 0, ?2)",
            params![_new_uid, old_ts],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO login_failures (identifier, count, locked_until_ms, updated_at_ms)
             VALUES ('stale_fail@example.com', 2, 0, ?1)",
            params![old_ts],
        )
        .unwrap();
    }
    let (pruned_sess, pruned_fail) =
        sol_server::auth::cleanup_stale_auth_rows_sync(&state.db, state.config.session_ttl_ms)
            .unwrap();
    assert!(pruned_sess >= 1);
    assert!(pruned_fail >= 1);

    // 7. P1-14 + P1-17: Verify SQLite WAL mode and social_likes/social_reposts indexes exist
    {
        let conn = state.db.get().unwrap();
        let jm: String = conn
            .query_row("PRAGMA journal_mode", [], |r| r.get(0))
            .unwrap();
        assert_eq!(jm.to_lowercase(), "wal");

        let idx_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master
                 WHERE type = 'index' AND name IN ('idx_social_likes_uid', 'idx_social_reposts_uid')",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(idx_count, 2);
    }

    // 8. P1-15: google_callback is IP rate-limited (returns 429 once IP bucket exhausted)
    let env_cb = TempEnv::new("google_cb_rl");
    let mut cfg_cb = env_cb.config();
    cfg_cb.ip_rate_limit_capacity = 2.0;
    cfg_cb.ip_rate_limit_refill_per_sec = 0.01;
    let app_cb = build_router(AppState::from_config(cfg_cb).unwrap());
    let mut cb_hit_429 = false;
    for _ in 0..4 {
        let req = Request::builder()
            .method(Method::GET)
            .uri("/v1/auth/oauth/google/callback?state=bad&code=bad")
            .header("x-real-ip", "203.0.113.150")
            .body(Body::empty())
            .unwrap();
        if app_cb.clone().oneshot(req).await.unwrap().status() == StatusCode::TOO_MANY_REQUESTS {
            cb_hit_429 = true;
            break;
        }
    }
    assert!(cb_hit_429, "google_callback MUST enforce per-IP rate limit");

    // 9. Direct `/assets/sol-public/*` & `/assets/sol-updates/*` alias parity + traversal rejection
    let env_assets = TempEnv::new("direct_assets_alias");
    std::fs::write(
        env_assets.ota_root.join("latest.json"),
        r#"{"versionName":"0.3.2","versionCode":1013}"#,
    )
    .unwrap();
    let app_assets = build_router(AppState::from_config(env_assets.config()).unwrap());
    let resp_ok = app_assets
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/assets/sol-public/latest.json")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp_ok.status(), StatusCode::OK);
    let resp_trav = app_assets
        .clone()
        .oneshot(
            Request::builder()
                .method(Method::GET)
                .uri("/assets/sol-public/..%2F..%2Fetc%2Fpasswd")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp_trav.status(), StatusCode::BAD_REQUEST);
}

fn extract_6digit_otp_from_html(html: &str) -> Option<String> {
    let bytes = html.as_bytes();
    for i in 0..bytes.len().saturating_sub(5) {
        let slice = &bytes[i..i + 6];
        let left_ok = i == 0 || !bytes[i - 1].is_ascii_digit();
        let right_ok = i + 6 >= bytes.len() || !bytes[i + 6].is_ascii_digit();
        if left_ok && right_ok && slice.iter().all(|b| b.is_ascii_digit()) {
            // Skip CSS hex/color/font patterns like "000000" only if inside style; OTP is inside >NNNNNN<
            if i > 0 && bytes[i - 1] == b'>' && i + 6 < bytes.len() && bytes[i + 6] == b'<' {
                return Some(String::from_utf8_lossy(slice).to_string());
            }
        }
    }
    None
}

#[tokio::test]
async fn test_email_otp_full_flow_lockout_replay_cooldown_and_fail_closed() {
    use std::sync::{Arc, Mutex};

    let env = TempEnv::new("email_otp");

    // 1. Fail-closed when SOL_RESEND_API_KEY is empty -> providers.email_otp == false & 503
    let uncfg_state = AppState::from_config(env.config()).unwrap();
    let uncfg_app = build_router(uncfg_state);

    let (st, prov, _) = send_json(&uncfg_app, Method::GET, "/v1/auth/providers", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(prov["email_otp"], false);

    let (st, body, _) = send_json(
        &uncfg_app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "alice@example.com", "lang": "en" })),
    )
    .await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "email_otp_not_configured");

    // 2. Outbound URL SSRF fail-closed when allow_loopback_outbound_urls == false (P1-3: providers() ALSO returns false!)
    let mut ssrf_cfg = env.config();
    ssrf_cfg.resend_api_key = "re_test_key_ssrf".to_string();
    ssrf_cfg.resend_api_url = "http://127.0.0.1:9999/emails".to_string();
    ssrf_cfg.allow_loopback_outbound_urls = false;
    let ssrf_app = build_router(AppState::from_config(ssrf_cfg).unwrap());
    let (st, ssrf_prov, _) = send_json(&ssrf_app, Method::GET, "/v1/auth/providers", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(
        ssrf_prov["email_otp"], false,
        "P1-3: providers().email_otp MUST be false when resend_api_url fails outbound URL validation"
    );
    let (st, body, _) = send_json(
        &ssrf_app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "alice@example.com" })),
    )
    .await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(body["error"], "email_otp_not_configured");

    // 3. Spin up local mock Resend endpoint on TcpListener
    let captured: Arc<Mutex<Vec<Value>>> = Arc::new(Mutex::new(Vec::new()));
    let captured_mock = captured.clone();
    let mock_resend = Router::new().route(
        "/emails",
        axum::routing::post(
            move |headers: axum::http::HeaderMap, Json(payload): Json<Value>| {
                let store = captured_mock.clone();
                async move {
                    let auth = headers
                        .get(header::AUTHORIZATION)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    if auth != "Bearer re_live_mock_secret_12345" {
                        return (
                            StatusCode::UNAUTHORIZED,
                            Json(json!({ "message": "invalid api key" })),
                        );
                    }
                    store.lock().unwrap().push(payload);
                    (StatusCode::OK, Json(json!({ "id": "email_mock_001" })))
                }
            },
        ),
    );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = listener.local_addr().unwrap();
    let mock_task = tokio::spawn(async move {
        axum::serve(listener, mock_resend).await.unwrap();
    });

    let mut cfg = env.config();
    cfg.resend_api_key = "re_live_mock_secret_12345".to_string();
    cfg.resend_api_url = format!("http://{mock_addr}/emails");
    cfg.email_from = "Sol Next <no-reply@solnext.ai>".to_string();
    let state = AppState::from_config(cfg).unwrap();
    let app = build_router(state.clone());

    // Providers advertises email_otp == true
    let (st, prov, _) = send_json(&app, Method::GET, "/v1/auth/providers", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(prov["email_otp"], true);

    // Reject CR/LF header injection and >180 char emails
    for bad_email in [
        "victim@example.com\r\nBcc: attacker@evil.com",
        "victim@example.com\nX-Inject: 1",
        &format!("{}@example.com", "a".repeat(175)),
        "not-an-email",
        "user@localhost",
    ] {
        let (st, body, _) = send_json(
            &app,
            Method::POST,
            "/v1/auth/email/send-code",
            None,
            Some(json!({ "email": bad_email, "lang": "en" })),
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST, "bad email should fail: {bad_email}");
        assert_eq!(body["error"], "invalid_email");
    }

    // 4. Full happy path: send-code (Japanese) -> verify-code -> UserPayload + active session
    let (st, send_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "Global.User@Example.COM", "lang": "ja-JP" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "send-code failed: {send_body}");
    assert_eq!(send_body["ok"], true);
    assert_eq!(send_body["expires_in_sec"], 600);
    assert_eq!(send_body["cooldown_sec"], 45);

    let first_mail = captured.lock().unwrap().last().cloned().unwrap();
    assert_eq!(first_mail["from"], "Sol Next <no-reply@solnext.ai>");
    assert_eq!(first_mail["to"][0], "global.user@example.com");
    assert_eq!(first_mail["subject"], "Sol Next 認証コード");
    let code1 = extract_6digit_otp_from_html(first_mail["html"].as_str().unwrap())
        .expect("6-digit OTP must be present in HTML email");

    // Verify stored OTP in SQLite is salted SHA-256 hash (NEVER plaintext!)
    {
        let conn = state.db.get().unwrap();
        let (stored_hash, stored_salt, attempts): (String, String, i64) = conn
            .query_row(
                "SELECT code_hash, salt, attempts FROM email_otp_codes WHERE email = 'global.user@example.com'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_ne!(stored_hash, code1);
        assert_eq!(stored_hash.len(), 64);
        assert_eq!(stored_salt.len(), 32);
        assert_eq!(attempts, 0);
    }

    // Immediate resend within 45s cooldown -> 429 cooldown_active
    let (st, cd_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "global.user@example.com", "lang": "en" })),
    )
    .await;
    assert_eq!(st, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(cd_body["error"], "cooldown_active");

    // Verify with correct 6-digit code -> creates user & returns standard UserPayload with has_password=false (P1-2)
    let (st, verify_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/verify-code",
        None,
        Some(json!({ "email": "global.user@example.com", "code": code1 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "verify-code failed: {verify_body}");
    assert_eq!(verify_body["ok"], true);
    assert_eq!(verify_body["provider"], "email");
    assert_eq!(verify_body["email"], "global.user@example.com");
    assert_eq!(verify_body["has_password"], false);
    let uid1 = verify_body["uid"].as_str().unwrap().to_string();
    let tok1 = verify_body["token"].as_str().unwrap().to_string();
    assert!(uid1.starts_with("email_"));
    assert!(tok1.starts_with("sol_sess_"));
    assert!(verify_body["expires_at_ms"].as_i64().unwrap() > 0);
    assert!(verify_body["display_name"].as_str().unwrap().starts_with("global.user_"));

    // Returned session token works on /v1/auth/me and reports has_password=false
    let (st, me_body, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&tok1), None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(me_body["uid"], uid1);
    assert_eq!(me_body["has_password"], false);

    // P1-2: Password-registered user reports has_password=true on register & /me
    let (_pwd_uid, pwd_tok) = register_user(&app, "pwd.user@example.com", "StrongPwd123!", "PwdUser").await;
    let (st, pwd_me, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&pwd_tok), None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(pwd_me["has_password"], true);

    // P1-2: Custom `display_name` in EmailVerifyCodeReq is applied to newly created email-OTP accounts
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "named.otp@example.com", "lang": "en" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let named_mail = captured.lock().unwrap().last().cloned().unwrap();
    let named_code = extract_6digit_otp_from_html(named_mail["html"].as_str().unwrap()).unwrap();
    let (st, named_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/verify-code",
        None,
        Some(json!({
            "email": "named.otp@example.com",
            "code": named_code,
            "display_name": "Kenji Tanaka"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(named_body["display_name"], "Kenji Tanaka");
    assert_eq!(named_body["has_password"], false);

    // 5. Single-use replay rejection: reusing exact same code MUST fail with 401!
    let (st, replay_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/verify-code",
        None,
        Some(json!({ "email": "global.user@example.com", "code": code1 })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    assert_eq!(replay_body["error"], "invalid_or_expired_code");

    // P1-1: Immediate resend right after successful verify MUST still respect 45s cooldown!
    let (st, post_verify_cd, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "global.user@example.com", "lang": "ar" })),
    )
    .await;
    assert_eq!(st, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(post_verify_cd["error"], "cooldown_active");

    // 6. Once 45s cooldown elapses, second OTP sign-in (Arabic RTL template) returns SAME uid!
    {
        let conn = state.db.get().unwrap();
        let old_sent = sol_server::db::now_ms() - 60_000;
        conn.execute(
            "UPDATE email_otp_codes SET sent_at_ms = ?1 WHERE email = 'global.user@example.com'",
            params![old_sent],
        )
        .unwrap();
    }
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "global.user@example.com", "lang": "ar" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let second_mail = captured.lock().unwrap().last().cloned().unwrap();
    assert!(second_mail["html"].as_str().unwrap().contains("dir=\"rtl\""));
    let code2 = extract_6digit_otp_from_html(second_mail["html"].as_str().unwrap()).unwrap();

    let (st, relogin_body, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/verify-code",
        None,
        Some(json!({ "email": "global.user@example.com", "code": code2 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(relogin_body["uid"], uid1);

    // 7. P1-1: Wrong-code attempt lockout after 5 tries clears hash/salt while PRESERVING sent_at_ms cooldown!
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "lockout.otp@example.com", "lang": "zh-CN" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let mails_before_lockout = captured.lock().unwrap().len();
    let third_mail = captured.lock().unwrap().last().cloned().unwrap();
    let real_code = extract_6digit_otp_from_html(third_mail["html"].as_str().unwrap()).unwrap();
    let wrong_code = if real_code == "123456" { "654321" } else { "123456" };

    for attempt in 1..=5 {
        let (st, body, _) = send_json(
            &app,
            Method::POST,
            "/v1/auth/email/verify-code",
            None,
            Some(json!({ "email": "lockout.otp@example.com", "code": wrong_code })),
        )
        .await;
        if attempt < 5 {
            assert_eq!(st, StatusCode::UNAUTHORIZED, "attempt {attempt} should be 401: {body}");
            assert_eq!(body["error"], "invalid_code");
            assert_eq!(body["remaining_attempts"], 5 - attempt);
        } else {
            assert_eq!(st, StatusCode::TOO_MANY_REQUESTS, "5th attempt must lock out: {body}");
            assert_eq!(body["error"], "too_many_attempts");
            assert_eq!(body["remaining_attempts"], 0);
        }
    }

    // Row MUST be retained with cleared `code_hash` & `attempts = 5` so `sent_at_ms` cooldown is enforced!
    {
        let conn = state.db.get().unwrap();
        let (hash_after, attempts_after, sent_at_after): (String, i64, i64) = conn
            .query_row(
                "SELECT code_hash, attempts, sent_at_ms FROM email_otp_codes WHERE email = 'lockout.otp@example.com'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert!(hash_after.is_empty(), "OTP code_hash MUST be wiped on 5th failure");
        assert_eq!(attempts_after, 5);
        assert!(sent_at_after > 0);
    }

    // Even submitting the previously-valid real code is rejected as locked (`429 too_many_attempts`)
    let (st, after_lock, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/verify-code",
        None,
        Some(json!({ "email": "lockout.otp@example.com", "code": real_code })),
    )
    .await;
    assert_eq!(st, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(after_lock["error"], "too_many_attempts");

    // P1-1 CRITICAL: Calling POST /v1/auth/email/send-code within 45s after 5 wrong attempts MUST return 429 cooldown (NOT send a fresh email!)
    let (st, bypass_attempt, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "lockout.otp@example.com", "lang": "en" })),
    )
    .await;
    assert_eq!(
        st,
        StatusCode::TOO_MANY_REQUESTS,
        "P1-1: 5 wrong attempts MUST NOT bypass 45s email send cooldown: {bypass_attempt}"
    );
    assert_eq!(bypass_attempt["error"], "cooldown_active");
    assert_eq!(
        captured.lock().unwrap().len(),
        mails_before_lockout,
        "P1-1: no fresh Resend email may be dispatched while inside 45s cooldown"
    );

    mock_task.abort();
}

#[tokio::test]
async fn test_global_country_metrics_and_admin_global_stats_zero_pii() {
    let env = TempEnv::new("global_metrics");
    std::fs::write(
        env.ota_root.join("latest.json"),
        r#"{"versionName":"0.3.2","versionCode":1013,"tag":"v0.3.2"}"#,
    )
    .unwrap();

    // 1. Fail-closed when admin_stats_token is empty -> 401 even with Bearer header
    let uncfg_app = build_router(AppState::from_config(env.config()).unwrap());
    let (st, _, _) = send_json(&uncfg_app, Method::GET, "/v1/admin/global-stats", None, None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    let (st, _, _) = send_json(
        &uncfg_app,
        Method::GET,
        "/v1/admin/global-stats",
        Some("any_token"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // 2. Configure admin_stats_token and exercise privacy-safe country telemetry
    let mut cfg = env.config();
    let admin_secret = "sol_admin_stats_secret_token_0123456789abcdef";
    cfg.admin_stats_token = admin_secret.to_string();
    let state = AppState::from_config(cfg).unwrap();
    let app = build_router(state.clone());

    // Wrong Bearer tokens (same length & different length) -> 401
    let (st, _, _) = send_json(
        &app,
        Method::GET,
        "/v1/admin/global-stats",
        Some("sol_admin_stats_secret_token_0123456789abcde0"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    let (st, _, _) = send_json(
        &app,
        Method::GET,
        "/v1/admin/global-stats",
        Some("short"),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    // Helper to send a request with explicit country headers
    let send_with_headers = |method: Method, uri: &str, hdrs: &[(&str, &str)], body: Option<Value>| {
        let router = app.clone();
        let uri = uri.to_string();
        let hdrs: Vec<(String, String)> = hdrs
            .iter()
            .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
            .collect();
        async move {
            let mut b = Request::builder().method(method).uri(&uri);
            for (k, v) in hdrs {
                b = b.header(k.as_str(), v.as_str());
            }
            let req = match body {
                Some(v) => b
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(v.to_string()))
                    .unwrap(),
                None => b.body(Body::empty()).unwrap(),
            };
            router.oneshot(req).await.unwrap().status()
        }
    };

    // Valid country headers (CF-IPCountry, X-Country-Code, X-Sol-Region)
    assert_eq!(
        send_with_headers(Method::GET, "/v1/ota/latest", &[("CF-IPCountry", "JP")], None).await,
        StatusCode::OK
    );
    assert_eq!(
        send_with_headers(Method::GET, "/v1/ota/latest", &[("CF-IPCountry", "JP")], None).await,
        StatusCode::OK
    );
    assert_eq!(
        send_with_headers(
            Method::POST,
            "/v1/auth/register",
            &[("CF-IPCountry", "JP"), ("X-Real-IP", "198.51.100.77")],
            Some(json!({
                "identifier": "privacy_zero_pii@example.com",
                "password": "StrongPassword123!",
                "display_name": "PrivacyUser"
            })),
        )
        .await,
        StatusCode::OK
    );
    assert_eq!(
        send_with_headers(Method::GET, "/v1/plugins/catalog", &[("CF-IPCountry", "US")], None).await,
        StatusCode::OK
    );
    assert_eq!(
        send_with_headers(Method::GET, "/v1/social/feed", &[("X-Sol-Region", "DE")], None).await,
        StatusCode::OK
    );
    assert_eq!(
        send_with_headers(Method::GET, "/v1/ota/latest", &[("X-Country-Code", "SG")], None).await,
        StatusCode::OK
    );

    // Invalid / excluded country codes MUST be strictly rejected!
    for bad_hdrs in [
        vec![("CF-IPCountry", "XX")],
        vec![("CF-IPCountry", "T1")],
        vec![("CF-IPCountry", "XX"), ("X-Sol-Region", "FR")], // XX must NOT fall back to spoofable X-Sol-Region
        vec![("X-Sol-Region", "us")],                        // lowercase rejected
        vec![("X-Sol-Region", "USA")],                       // 3 letters rejected
        vec![("X-Sol-Region", "12")],                        // digits rejected
        vec![("X-Sol-Region", "US; DROP TABLE users")],      // injection rejected
    ] {
        assert_eq!(
            send_with_headers(Method::GET, "/v1/ota/latest", &bad_hdrs, None).await,
            StatusCode::OK
        );
    }

    // P2-5: Non-2xx failed/unauth/503 responses MUST NOT be recorded in country_daily_metrics!
    assert_eq!(
        send_with_headers(
            Method::POST,
            "/v1/auth/login",
            &[("CF-IPCountry", "BR")],
            Some(json!({
                "identifier": "privacy_zero_pii@example.com",
                "password": "WrongPassword999!"
            })),
        )
        .await,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        send_with_headers(
            Method::POST,
            "/v1/auth/oauth/google/idtoken",
            &[("CF-IPCountry", "KR")],
            Some(json!({ "id_token": "unused_token_value_1234567890" })),
        )
        .await,
        StatusCode::SERVICE_UNAVAILABLE
    );

    // Wait briefly for detached background spawn_blocking metric upserts to commit
    let mut total_recorded = 0i64;
    for _ in 0..40 {
        {
            let conn = state.db.get().unwrap();
            total_recorded = conn
                .query_row(
                    "SELECT COALESCE(SUM(count), 0) FROM country_daily_metrics",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
        }
        if total_recorded >= 6 {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    assert_eq!(
        total_recorded, 6,
        "expected exactly 6 valid country events (all invalid codes rejected)"
    );

    // 3. Query GET /v1/admin/global-stats?days=30 with valid Bearer token
    let (st, stats, _) = send_json(
        &app,
        Method::GET,
        "/v1/admin/global-stats?days=30",
        Some(admin_secret),
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK, "admin global-stats failed: {stats}");
    assert_eq!(stats["ok"], true);
    assert_eq!(stats["days"], 30);
    assert_eq!(stats["total_users"], 1);
    assert_eq!(stats["new_users_24h"], 1);
    assert_eq!(stats["dau_24h"], 1);
    assert_eq!(stats["wau_7d"], 1);

    let by_country = stats["by_country"].as_array().unwrap();
    assert_eq!(by_country.len(), 4, "expected JP, US, DE, SG only: {stats}");
    let find_cc = |code: &str| {
        by_country
            .iter()
            .find(|row| row["country_code"] == code)
            .cloned()
    };

    let jp = find_cc("JP").expect("JP entry missing");
    assert_eq!(jp["total_events"], 3);
    assert_eq!(jp["ota_checks"], 2);
    assert_eq!(jp["auth_events"], 1);
    assert_eq!(jp["plaza_views"], 0);
    assert_eq!(jp["social_views"], 0);

    let us = find_cc("US").expect("US entry missing");
    assert_eq!(us["total_events"], 1);
    assert_eq!(us["plaza_views"], 1);

    let de = find_cc("DE").expect("DE entry missing");
    assert_eq!(de["total_events"], 1);
    assert_eq!(de["social_views"], 1);

    let sg = find_cc("SG").expect("SG entry missing");
    assert_eq!(sg["total_events"], 1);
    assert_eq!(sg["ota_checks"], 1);

    // Rejected codes AND non-2xx error requests (BR/KR) MUST NEVER appear
    for bad in ["XX", "T1", "FR", "us", "USA", "12", "BR", "KR"] {
        assert!(find_cc(bad).is_none(), "code '{bad}' must never be recorded");
    }

    let by_day = stats["by_day"].as_array().unwrap();
    assert_eq!(by_day.len(), 1);
    assert_eq!(by_day[0]["total_events"], 6);
    assert_eq!(by_day[0]["countries"], 4);

    // Strict ZERO-PII check: no emails, no IPs, no UIDs anywhere in JSON output!
    let stats_str = stats.to_string();
    assert!(!stats_str.contains("privacy_zero_pii@example.com"));
    assert!(!stats_str.contains("198.51.100.77"));
    assert!(!stats_str.contains("email_"));
    assert!(!stats_str.contains("PrivacyUser"));
}

#[tokio::test]
async fn test_username_passcode_and_email_password_reset_methods() {
    use axum::routing::post as axum_post;
    use std::sync::{Arc, Mutex as StdMutex};

    // Mock Resend server to capture 6-digit email OTP codes for password reset test.
    let captured: Arc<StdMutex<Vec<Value>>> = Arc::new(StdMutex::new(Vec::new()));
    let cap_clone = captured.clone();
    let mock_resend = axum::Router::new().route(
        "/emails",
        axum_post(move |axum::Json(payload): axum::Json<Value>| {
            let c = cap_clone.clone();
            async move {
                c.lock().unwrap().push(payload);
                (StatusCode::OK, axum::Json(json!({ "id": "re_reset_ok" })))
            }
        }),
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = listener.local_addr().unwrap();
    let mock_task = tokio::spawn(async move {
        axum::serve(listener, mock_resend).await.unwrap();
    });

    let env = TempEnv::new("expanded_auth");
    let mut cfg = env.config();
    cfg.resend_api_key = "re_test_live_reset".to_string();
    cfg.resend_api_url = format!("http://{mock_addr}/emails");
    cfg.allow_loopback_outbound_urls = true;
    let state = AppState::from_config(cfg).unwrap();
    let app = build_router(state);

    // 1. /v1/auth/providers advertises expanded live methods
    let (st, prov, _) = send_json(&app, Method::GET, "/v1/auth/providers", None, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(prov["username_password"], true);
    assert_eq!(prov["quick_passcode"], true);
    assert_eq!(prov["email_password_reset"], true);

    // 2. Username + password registration, duplicate rejection, and login
    let (st, reg_user, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/register",
        None,
        Some(json!({ "identifier": "Dev_Alice01", "password": "StrongPwd#2026" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "username register failed: {reg_user}");
    assert_eq!(reg_user["provider"], "username");
    assert_eq!(reg_user["identifier"], "user:dev_alice01");
    assert_eq!(reg_user["display_name"], "dev_alice01");
    let user_tok = reg_user["token"].as_str().unwrap().to_string();
    assert!(!user_tok.is_empty());

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/register",
        None,
        Some(json!({ "identifier": "dev_alice01", "password": "AnotherPwd#2026" })),
    )
    .await;
    assert_eq!(st, StatusCode::CONFLICT);

    let (st, login_user, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({ "identifier": "DEV_ALICE01", "password": "StrongPwd#2026" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "username login failed: {login_user}");
    assert_eq!(login_user["uid"], reg_user["uid"]);

    // 3. Quick-start passcode registration + recovery login + wrong-passcode rejection
    let (st, qs, _) = send_json(&app, Method::POST, "/v1/auth/quick-start", None, Some(json!({}))).await;
    assert_eq!(st, StatusCode::OK, "quick-start failed: {qs}");
    assert_eq!(qs["provider"], "passcode");
    let passcode = qs["passcode"].as_str().unwrap().to_string();
    assert!(passcode.starts_with("SOL-") && passcode.len() == 23, "unexpected passcode: {passcode}");

    let (st, pl, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/passcode/login",
        None,
        Some(json!({ "passcode": passcode.to_lowercase().replace('-', " ") })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "passcode login failed: {pl}");
    assert_eq!(pl["uid"], qs["uid"]);

    let bad_passcode = format!("{}2", &passcode[..passcode.len() - 1]).replace("22", "33");
    let (st, bad_res, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/passcode/login",
        None,
        Some(json!({ "passcode": if bad_passcode == passcode { "SOL-2345-6789-ABCD-EFGH" } else { bad_passcode.as_str() } })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED, "wrong passcode must fail: {bad_res}");

    // 4. Email OTP password reset revokes old sessions and allows login with new password
    let (st, em_reg, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/register",
        None,
        Some(json!({ "identifier": "reset.me@example.com", "password": "OldPassword#1" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let old_token = em_reg["token"].as_str().unwrap().to_string();

    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/email/send-code",
        None,
        Some(json!({ "email": "reset.me@example.com", "lang": "zh-CN" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let mail = captured.lock().unwrap().last().cloned().unwrap();
    let otp = extract_6digit_otp_from_html(mail["html"].as_str().unwrap()).unwrap();

    let (st, reset_res, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/password/reset",
        None,
        Some(json!({ "email": "reset.me@example.com", "code": otp, "new_password": "NewPassword#2" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "password reset failed: {reset_res}");
    let new_token = reset_res["token"].as_str().unwrap().to_string();
    assert_ne!(old_token, new_token);

    // Old token must now be revoked!
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&old_token), None).await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    let (st, _, _) = send_json(&app, Method::GET, "/v1/auth/me", Some(&new_token), None).await;
    assert_eq!(st, StatusCode::OK);

    // New password works, old password fails
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({ "identifier": "reset.me@example.com", "password": "OldPassword#1" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);
    let (st, _, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/login",
        None,
        Some(json!({ "identifier": "reset.me@example.com", "password": "NewPassword#2" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);

    mock_task.abort();
}

#[tokio::test]
async fn test_cloud_search_and_fetch_proxy_security_and_contract() {
    use axum::routing::post as axum_post;

    let env = TempEnv::new("cloud_search_fetch_proxy");

    // 1. Fail-closed when unconfigured (401 unauthenticated, 503 authenticated)
    let uncfg_app = build_router(AppState::from_config(env.config()).unwrap());
    let (st, _, _) = send_json(
        &uncfg_app,
        Method::POST,
        "/v1/tools/search",
        None,
        Some(json!({ "query": "rust axum" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, _, _) = send_json(
        &uncfg_app,
        Method::POST,
        "/v1/tools/fetch",
        None,
        Some(json!({ "url": "https://example.com" })),
    )
    .await;
    assert_eq!(st, StatusCode::UNAUTHORIZED);

    let (st, reg, _) = send_json(
        &uncfg_app,
        Method::POST,
        "/v1/auth/quick-start",
        None,
        Some(json!({ "display_name": "SearchTester" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let tok_uncfg = reg["token"].as_str().unwrap().to_string();
    let (st, res, _) = send_json(
        &uncfg_app,
        Method::POST,
        "/v1/tools/search",
        Some(&tok_uncfg),
        Some(json!({ "query": "rust axum" })),
    )
    .await;
    assert_eq!(st, StatusCode::SERVICE_UNAVAILABLE, "unconfigured search must fail closed: {res}");
    assert_eq!(res["error"], "search_unconfigured");

    // 2. Mock local DeepSeek Search/Fetch upstream
    let mock_router = axum::Router::new()
        .route(
            "/v1/tools/search",
            axum_post(|headers: axum::http::HeaderMap, Json(body): Json<Value>| async move {
                let auth = headers
                    .get(header::AUTHORIZATION)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                assert_eq!(auth, "Bearer test-ds-search-secret");
                let q = body["query"].as_str().unwrap_or("");
                if q == "trigger_upstream_err" {
                    return (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        Json(json!({ "secret_leak": "test-ds-search-secret" })),
                    );
                }
                (
                    StatusCode::OK,
                    Json(json!({
                        "type": "search",
                        "results": [
                            {
                                "title": "Rust Official",
                                "url": "https://www.rust-lang.org/",
                                "snippet": "A language empowering everyone.",
                                "summary": "# Rust\nSafe, concurrent, fast.",
                                "rerank_score": 2.42
                            },
                            {
                                "title": "Bad Scheme",
                                "url": "javascript:alert(1)",
                                "snippet": "bad",
                                "summary": "bad",
                                "rerank_score": 9.0
                            }
                        ]
                    })),
                )
            }),
        )
        .route(
            "/v1/tools/fetch",
            axum_post(|headers: axum::http::HeaderMap, Json(body): Json<Value>| async move {
                let auth = headers
                    .get(header::AUTHORIZATION)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                assert_eq!(auth, "Bearer test-ds-search-secret");
                let url = body["url"].as_str().unwrap_or("");
                (
                    StatusCode::OK,
                    Json(json!({
                        "title": "Example Title",
                        "content": format!("# Clean Markdown for {url}\nHello world.")
                    })),
                )
            }),
        );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mock_addr = listener.local_addr().unwrap();
    let mock_task = tokio::spawn(async move {
        axum::serve(listener, mock_router).await.unwrap();
    });

    let env2 = TempEnv::new("cloud_search_fetch_proxy_live");
    let mut cfg = env2.config();
    cfg.deepseek_search_api_key = "test-ds-search-secret".to_string();
    cfg.deepseek_search_api_base = format!("http://{mock_addr}");
    let app = build_router(AppState::from_config(cfg).unwrap());

    let (st, reg2, _) = send_json(
        &app,
        Method::POST,
        "/v1/auth/quick-start",
        None,
        Some(json!({ "display_name": "LiveSearchUser" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let token = reg2["token"].as_str().unwrap().to_string();

    // 3. Valid search strips non-http(s) URLs and returns clean DeepSeek summary
    let (st, sres, _) = send_json(
        &app,
        Method::POST,
        "/v1/tools/search",
        Some(&token),
        Some(json!({ "query": "rust language", "count": 5 })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "search failed: {sres}");
    assert_eq!(sres["ok"], true);
    assert_eq!(sres["provider"], "deepseek");
    let items = sres["results"].as_array().unwrap();
    assert_eq!(items.len(), 1, "javascript: URL must be filtered out: {sres}");
    assert_eq!(items[0]["url"], "https://www.rust-lang.org/");
    assert!(items[0]["summary"].as_str().unwrap().contains("Safe, concurrent, fast."));

    // 4. Upstream error never leaks secret or raw upstream JSON
    let (st, err_res, _) = send_json(
        &app,
        Method::POST,
        "/v1/tools/search",
        Some(&token),
        Some(json!({ "query": "trigger_upstream_err" })),
    )
    .await;
    assert_eq!(st, StatusCode::BAD_GATEWAY);
    assert!(!err_res.to_string().contains("test-ds-search-secret"));

    // 5. SSRF targets on /v1/tools/fetch MUST be blocked with 400 BEFORE hitting upstream
    for bad_url in [
        "http://127.0.0.1:8080/admin",
        "http://169.254.169.254/latest/meta-data/",
        "http://10.0.0.1/secret",
        "file:///etc/passwd",
    ] {
        let (st, fres, _) = send_json(
            &app,
            Method::POST,
            "/v1/tools/fetch",
            Some(&token),
            Some(json!({ "url": bad_url })),
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST, "SSRF URL must be blocked ({bad_url}): {fres}");
    }

    // 6. Valid public fetch returns clean Markdown
    let (st, fres, _) = send_json(
        &app,
        Method::POST,
        "/v1/tools/fetch",
        Some(&token),
        Some(json!({ "url": "https://example.com/docs" })),
    )
    .await;
    assert_eq!(st, StatusCode::OK, "fetch failed: {fres}");
    assert_eq!(fres["ok"], true);
    assert_eq!(fres["title"], "Example Title");
    assert!(fres["content"].as_str().unwrap().contains("# Clean Markdown for https://example.com/docs"));

    mock_task.abort();
}
