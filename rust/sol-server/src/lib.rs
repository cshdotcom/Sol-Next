//! `sol-server` — Production Rust 2024 VPS Backend for Sol Next vNext.
//!
//! Modular `axum 0.8 + tokio + rusqlite (bundled WAL via r2d2) + argon2 + pbkdf2` backend:
//! - `db`: SQLite WAL connection pool with idempotent migrations compatible with live `auth.sqlite3`
//! - `rate_limit`: Bounded-memory token-bucket rate limiter keyed by IP and account identifier
//! - `auth`: Argon2id + transparent PBKDF2 auto-upgrade, 30-day bounded sessions, atomic lockout,
//!   fail-closed Google OAuth, real GitHub API OAuth
//! - `community`: Authenticated Plugin Plaza (with ownership protection) & Global Social Square
//! - `relay`: Persistent monotonic E2EE relay with constant-time `room_auth_mac` auth & boot_id tracking
//! - `ota`: Zero-traversal OTA manifest & APK server with HTTP `Range` (`206`) and `HEAD` support

pub mod auth;
pub mod community;
pub mod db;
mod model_proxy;
mod model_service;
pub mod ota;
pub mod rate_limit;
pub mod relay;
pub mod search_proxy;

use axum::Json;
use axum::Router;
use axum::extract::{DefaultBodyLimit, Request, State};
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, StatusCode, header};
use axum::middleware::{self, Next};
use axum::response::Response;
use axum::routing::{delete, get, patch, post};
use db::{DbError, DbPool};
use rate_limit::RateLimiter;
use relay::RelayNotifierMap;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::Semaphore;
use tower_http::cors::{AllowOrigin, CorsLayer};
use uuid::Uuid;

pub const MAX_BODY_BYTES: usize = 2 * 1024 * 1024; // 2 MiB
pub const PASSWORD_HASH_CONCURRENCY: usize = 4;

#[derive(Clone, Debug)]
pub struct ServerConfig {
    pub db_path: PathBuf,
    pub ota_root: PathBuf,
    pub public_base_url: String,
    pub google_client_id: String,
    pub google_client_secret: String,
    pub google_redirect_uri: String,
    pub google_tokeninfo_url: String,
    pub google_token_url: String,
    pub google_userinfo_url: String,
    pub github_user_api_url: String,
    pub resend_api_key: String,
    pub resend_api_url: String,
    pub email_from: String,
    pub admin_stats_token: String,
    pub deepseek_search_api_key: String,
    pub deepseek_search_api_base: String,
    pub allow_loopback_outbound_urls: bool,
    pub session_ttl_ms: i64,
    pub cors_allowed_origins: Vec<String>,
    pub trust_proxy_headers: bool,
    pub ip_rate_limit_capacity: f64,
    pub ip_rate_limit_refill_per_sec: f64,
    pub account_rate_limit_capacity: f64,
    pub account_rate_limit_refill_per_sec: f64,
    pub relay_ip_rate_limit_capacity: f64,
    pub relay_ip_rate_limit_refill_per_sec: f64,
    pub max_bridge_rooms: i64,
}

impl ServerConfig {
    pub fn from_env() -> Self {
        let db_path = std::env::var("SOL_AUTH_DB")
            .or_else(|_| std::env::var("SOL_AUTH_DB_PATH"))
            .unwrap_or_else(|_| "/var/lib/sol-auth-cloud/auth.sqlite3".to_string());

        let ota_root = std::env::var("SOL_OTA_ROOT").unwrap_or_else(|_| {
            let static_root = std::env::var("SOL_STATIC_ROOT")
                .unwrap_or_else(|_| "/var/lib/sol-auth-cloud/static".to_string());
            PathBuf::from(static_root)
                .join("sol-public")
                .to_string_lossy()
                .to_string()
        });

        let public_base_url = std::env::var("SOL_PUBLIC_BASE_URL")
            .unwrap_or_else(|_| "https://webui.67-230-181-51.sslip.io/sol-world".to_string())
            .trim_end_matches('/')
            .to_string();

        let google_client_id = std::env::var("SOL_GOOGLE_CLIENT_ID")
            .or_else(|_| std::env::var("GOOGLE_CLIENT_ID"))
            .unwrap_or_default()
            .trim()
            .to_string();

        let google_client_secret = std::env::var("SOL_GOOGLE_CLIENT_SECRET")
            .or_else(|_| std::env::var("GOOGLE_CLIENT_SECRET"))
            .unwrap_or_default()
            .trim()
            .to_string();

        let google_redirect_uri = std::env::var("SOL_GOOGLE_REDIRECT_URI")
            .unwrap_or_else(|_| format!("{public_base_url}/v1/auth/oauth/google/callback"))
            .trim()
            .to_string();

        let ttl_days: i64 = std::env::var("SOL_SESSION_TTL_DAYS")
            .ok()
            .and_then(|s| s.parse().ok())
            .unwrap_or(30)
            .clamp(1, 365);

        let cors_raw = std::env::var("SOL_CORS_ORIGINS")
            .unwrap_or_else(|_| "https://webui.67-230-181-51.sslip.io".to_string());
        let cors_allowed_origins: Vec<String> = cors_raw
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect();

        let trust_proxy_headers = std::env::var("SOL_TRUST_PROXY")
            .map(|v| !matches!(v.trim().to_lowercase().as_str(), "0" | "false" | "no"))
            .unwrap_or(true);

        let resend_api_key = std::env::var("SOL_RESEND_API_KEY")
            .unwrap_or_default()
            .trim()
            .to_string();

        let resend_api_url_raw = std::env::var("SOL_RESEND_API_URL")
            .unwrap_or_else(|_| "https://api.resend.com/emails".to_string())
            .trim()
            .to_string();
        let resend_api_url = match sol_safety::validate_outbound_url(&resend_api_url_raw, false) {
            Ok(valid) => valid.to_string(),
            Err(err) => {
                tracing::warn!(
                    error = %err,
                    "SOL_RESEND_API_URL rejected by outbound URL validator; email OTP disabled until fixed"
                );
                String::new()
            }
        };

        let email_from = std::env::var("SOL_EMAIL_FROM")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty() && !s.contains('\r') && !s.contains('\n'))
            .unwrap_or_else(|| "Sol Next <no-reply@solnext.ai>".to_string());

        let admin_stats_token = std::env::var("SOL_ADMIN_STATS_TOKEN")
            .unwrap_or_default()
            .trim()
            .to_string();

        let deepseek_search_api_key = std::env::var("SOL_DEEPSEEK_SEARCH_API_KEY")
            .unwrap_or_default()
            .trim()
            .to_string();

        let deepseek_search_api_base_raw = std::env::var("SOL_DEEPSEEK_SEARCH_API_BASE")
            .unwrap_or_else(|_| "https://api.deepseek.com".to_string())
            .trim()
            .trim_end_matches('/')
            .to_string();
        let deepseek_search_api_base =
            match sol_safety::validate_outbound_url(&deepseek_search_api_base_raw, false) {
                Ok(valid) => valid.to_string().trim_end_matches('/').to_string(),
                Err(err) => {
                    tracing::warn!(
                        error = %err,
                        "SOL_DEEPSEEK_SEARCH_API_BASE rejected by outbound URL validator; cloud search disabled until fixed"
                    );
                    String::new()
                }
            };

        Self {
            db_path: PathBuf::from(db_path),
            ota_root: PathBuf::from(ota_root),
            public_base_url,
            google_client_id,
            google_client_secret,
            google_redirect_uri,
            google_tokeninfo_url: "https://oauth2.googleapis.com/tokeninfo".to_string(),
            google_token_url: "https://oauth2.googleapis.com/token".to_string(),
            google_userinfo_url: "https://openidconnect.googleapis.com/v1/userinfo".to_string(),
            github_user_api_url: "https://api.github.com/user".to_string(),
            resend_api_key,
            resend_api_url,
            email_from,
            admin_stats_token,
            deepseek_search_api_key,
            deepseek_search_api_base,
            allow_loopback_outbound_urls: false,
            session_ttl_ms: ttl_days * 24 * 3600 * 1000,
            cors_allowed_origins,
            trust_proxy_headers,
            ip_rate_limit_capacity: 60.0,
            ip_rate_limit_refill_per_sec: 1.5,
            account_rate_limit_capacity: 30.0,
            account_rate_limit_refill_per_sec: 0.5,
            relay_ip_rate_limit_capacity: 180.0,
            relay_ip_rate_limit_refill_per_sec: 15.0,
            max_bridge_rooms: relay::MAX_BRIDGE_ROOMS,
        }
    }

    /// Convenience constructor for integration tests using isolated temp SQLite & OTA directories.
    pub fn for_test(db_path: PathBuf, ota_root: PathBuf) -> Self {
        Self {
            db_path,
            ota_root,
            public_base_url: "https://example.test/sol-world".to_string(),
            google_client_id: String::new(),
            google_client_secret: String::new(),
            google_redirect_uri: "https://example.test/sol-world/v1/auth/oauth/google/callback"
                .to_string(),
            google_tokeninfo_url: "https://oauth2.googleapis.com/tokeninfo".to_string(),
            google_token_url: "https://oauth2.googleapis.com/token".to_string(),
            google_userinfo_url: "https://openidconnect.googleapis.com/v1/userinfo".to_string(),
            github_user_api_url: "https://api.github.com/user".to_string(),
            resend_api_key: String::new(),
            resend_api_url: "https://api.resend.com/emails".to_string(),
            email_from: "Sol Next <no-reply@solnext.ai>".to_string(),
            admin_stats_token: String::new(),
            deepseek_search_api_key: String::new(),
            deepseek_search_api_base: "https://api.deepseek.com".to_string(),
            allow_loopback_outbound_urls: true,
            session_ttl_ms: auth::DEFAULT_SESSION_TTL_MS,
            cors_allowed_origins: vec!["https://example.test".to_string()],
            trust_proxy_headers: true,
            ip_rate_limit_capacity: 200.0,
            ip_rate_limit_refill_per_sec: 20.0,
            account_rate_limit_capacity: 100.0,
            account_rate_limit_refill_per_sec: 10.0,
            relay_ip_rate_limit_capacity: 180.0,
            relay_ip_rate_limit_refill_per_sec: 15.0,
            max_bridge_rooms: relay::MAX_BRIDGE_ROOMS,
        }
    }
}

#[derive(Clone)]
pub struct AppState {
    pub db: DbPool,
    models: Option<Arc<model_service::Service>>,
    pub config: Arc<ServerConfig>,
    pub rate_limiter: Arc<RateLimiter>,
    pub http_client: reqwest::Client,
    pub search_http_client: reqwest::Client,
    pub boot_id: Arc<String>,
    pub relay_notifiers: Arc<RelayNotifierMap>,
    pub password_hash_sem: Arc<Semaphore>,
    pub search_proxy_sem: Arc<Semaphore>,
}

impl AppState {
    pub fn from_config(config: ServerConfig) -> Result<Self, DbError> {
        let db = db::init_pool(&config.db_path)?;
        let models = model_service::Service::from_env().map(Arc::new);
        if models.is_some() {
            model_service::init(&*db.get()?)?;
        }
        Ok(Self::with_pool(config, db, models))
    }

    /// Fail closed before opening the login database if the bridge is not configured.
    pub fn bridge_from_config(config: ServerConfig) -> Result<Self, DbError> {
        let models = model_service::Service::from_env().ok_or(DbError::BridgeConfigRequired)?;
        let db = db::init_bridge_pool(&config.db_path)?;
        Ok(Self::with_pool(config, db, Some(Arc::new(models))))
    }

    fn with_pool(
        config: ServerConfig,
        db: DbPool,
        models: Option<Arc<model_service::Service>>,
    ) -> Self {
        let http_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(12))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("reqwest client build");
        let search_http_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(32))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("reqwest search client build");
        let boot_id = format!("boot_{}", &Uuid::new_v4().simple().to_string()[..12]);

        Self {
            models,
            db,
            config: Arc::new(config),
            rate_limiter: Arc::new(RateLimiter::default_production()),
            http_client,
            search_http_client,
            boot_id: Arc::new(boot_id),
            relay_notifiers: Arc::new(RelayNotifierMap::new()),
            password_hash_sem: Arc::new(Semaphore::new(PASSWORD_HASH_CONCURRENCY)),
            search_proxy_sem: Arc::new(Semaphore::new(search_proxy::SEARCH_PROXY_CONCURRENCY)),
        }
    }
}

async fn health_handler(State(state): State<AppState>) -> (StatusCode, Json<Value>) {
    let pool = state.db.clone();
    let check = tokio::task::spawn_blocking(move || db::health_check(&pool)).await;
    match check {
        Ok(Ok(())) => (
            StatusCode::OK,
            Json(json!({
                "ok": true,
                "service": "sol-server",
                "version": env!("CARGO_PKG_VERSION"),
                "boot_id": state.boot_id.as_str(),
                "db": "ok"
            })),
        ),
        _ => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "service": "sol-server",
                "error": "db_unavailable"
            })),
        ),
    }
}

/// Security headers + strict zero-PII/zero-query request logging middleware.
/// NEVER logs query strings, Authorization headers, tokens, or request bodies.
async fn security_and_safe_log_middleware(req: Request, next: Next) -> Response {
    let method = req.method().clone();
    // Strictly log path ONLY (no query string, no room_auth_mac, no OAuth codes!)
    let safe_path = req.uri().path().to_string();
    let started = Instant::now();

    let mut resp = next.run(req).await;
    let status = resp.status();
    let elapsed_ms = started.elapsed().as_millis();

    tracing::info!(
        method = %method,
        path = %safe_path,
        status = status.as_u16(),
        latency_ms = elapsed_ms,
        "http_request"
    );

    let headers = resp.headers_mut();
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    if !headers.contains_key(header::CACHE_CONTROL) {
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    }

    resp
}

/// Validates a strict 2-letter uppercase ISO 3166-1 alpha-2 country code (`^[A-Z]{2}$`),
/// explicitly excluding Cloudflare placeholder codes `"XX"` (unknown) and `"T1"` (Tor).
pub fn is_valid_iso_country_code(raw: &str) -> bool {
    let b = raw.as_bytes();
    if b.len() != 2 || !b[0].is_ascii_uppercase() || !b[1].is_ascii_uppercase() {
        return false;
    }
    raw != "XX" && raw != "T1"
}

/// Extracts a privacy-safe 2-letter uppercase ISO country code ONLY from
/// `CF-IPCountry` -> `X-Country-Code` -> `X-Sol-Region` headers.
/// NEVER reads or stores client IP addresses or user identifiers.
pub fn extract_country_code(headers: &HeaderMap) -> Option<String> {
    for name in ["cf-ipcountry", "x-country-code", "x-sol-region"] {
        if let Some(val) = headers.get(name).and_then(|v| v.to_str().ok()) {
            let trimmed = val.trim();
            if trimmed.is_empty() {
                continue;
            }
            if is_valid_iso_country_code(trimmed) {
                return Some(trimmed.to_string());
            }
            // Do not allow client-supplied fallback headers to override an explicit
            // Cloudflare privacy/unknown sentinel (`XX`, `T1`, etc.).
            if name == "cf-ipcountry" {
                return None;
            }
        }
    }
    None
}

fn spawn_country_metric_upsert(pool: DbPool, country_code: String, event_type: &'static str) {
    let day_utc = db::utc_day_string(db::now_ms());
    drop(tokio::task::spawn_blocking(move || {
        // Non-blocking `try_get()` so telemetry NEVER contends with real user DB traffic.
        let Some(conn) = pool.try_get() else {
            return;
        };
        let _ = conn.execute(
            "INSERT INTO country_daily_metrics (day_utc, country_code, event_type, count)
             VALUES (?1, ?2, ?3, 1)
             ON CONFLICT(day_utc, country_code, event_type)
             DO UPDATE SET count = count + 1",
            rusqlite::params![day_utc, country_code, event_type],
        );
    }));
}

/// Non-blocking privacy-safe country metric helper (ZERO IP/UID storage, 0ms response latency).
/// Errors are silently swallowed so live traffic is NEVER impacted.
pub fn record_country_metric(pool: DbPool, headers: &HeaderMap, event_type: &'static str) {
    if let Some(country_code) = extract_country_code(headers) {
        spawn_country_metric_upsert(pool, country_code, event_type);
    }
}

fn classify_country_metric_event(method: &Method, path: &str) -> Option<&'static str> {
    match (method, path) {
        (&Method::GET | &Method::HEAD, "/v1/ota/latest") => Some("ota_check"),
        (&Method::GET | &Method::HEAD, p)
            if (p.starts_with("/v1/ota/")
                || p.starts_with("/assets/sol-public/")
                || p.starts_with("/assets/sol-updates/"))
                && p.ends_with("/latest.json") =>
        {
            Some("ota_check")
        }
        (&Method::POST, "/v1/auth/login")
        | (&Method::POST, "/v1/auth/oauth")
        | (&Method::POST, "/v1/auth/oauth/google/idtoken")
        | (&Method::GET, "/v1/auth/oauth/google/callback")
        | (&Method::POST, "/v1/auth/oauth/github")
        | (&Method::POST, "/v1/auth/email/verify-code")
        | (&Method::POST, "/v1/auth/password/reset")
        | (&Method::POST, "/v1/auth/passcode/login") => Some("auth_login"),
        (&Method::POST, "/v1/auth/register") | (&Method::POST, "/v1/auth/quick-start") => {
            Some("auth_register")
        }
        (&Method::GET, "/v1/plugins/catalog") => Some("plaza_view"),
        (&Method::GET, "/v1/social/feed") => Some("social_view"),
        (&Method::GET, p) if p.starts_with("/v1/social/posts/") && p.ends_with("/replies") => {
            Some("social_view")
        }
        (&Method::POST, "/v1/bridge/bind") => Some("bridge_bind"),
        _ => None,
    }
}

async fn country_metrics_middleware(
    State(state): State<AppState>,
    req: Request,
    next: Next,
) -> Response {
    let metric = classify_country_metric_event(req.method(), req.uri().path())
        .and_then(|ev| extract_country_code(req.headers()).map(|cc| (cc, ev)));

    let resp = next.run(req).await;

    if let Some((country_code, event_type)) = metric
        && resp.status().is_success()
    {
        spawn_country_metric_upsert(state.db.clone(), country_code, event_type);
    }

    resp
}

fn build_cors_layer(origins: &[String]) -> CorsLayer {
    let mut cors = CorsLayer::new()
        .allow_methods([
            Method::GET,
            Method::HEAD,
            Method::POST,
            Method::PATCH,
            Method::DELETE,
            Method::OPTIONS,
        ])
        .allow_headers([
            header::CONTENT_TYPE,
            header::AUTHORIZATION,
            header::RANGE,
            header::ACCEPT,
            HeaderName::from_static("x-room-auth"),
            HeaderName::from_static("x-sol-region"),
            HeaderName::from_static("x-country-code"),
        ])
        .expose_headers([
            header::CONTENT_RANGE,
            header::CONTENT_LENGTH,
            header::ACCEPT_RANGES,
            HeaderName::from_static("x-content-type-options"),
        ]);

    if origins.iter().any(|o| o == "*") {
        cors = cors.allow_origin(AllowOrigin::any());
    } else {
        let parsed: Vec<HeaderValue> = origins
            .iter()
            .filter_map(|o| HeaderValue::from_str(o).ok())
            .collect();
        if !parsed.is_empty() {
            cors = cors.allow_origin(AllowOrigin::list(parsed));
        }
    }
    cors
}

/// Independent loopback service. Never mount auth, OTA, admin, social, relay,
/// or the country metrics writer against a shared login database.
pub fn build_bridge_router(state: AppState) -> Router {
    let cors = build_cors_layer(&state.config.cors_allowed_origins);
    Router::new()
        .route("/v1/health", get(health_handler))
        .nest("/v1/models-service", model_service::routes())
        .layer(DefaultBodyLimit::max(MAX_BODY_BYTES))
        .route_layer(cors)
        .layer(middleware::from_fn(security_and_safe_log_middleware))
        .with_state(state)
}

#[cfg(test)]
#[tokio::test]
async fn bridge_router_isolated_from_auth_ota_and_operator_routes() {
    use axum::body::Body;
    use tower::ServiceExt;

    // Exercise the outer route guard without reading any real configuration.
    let db = DbPool::builder()
        .max_size(1)
        .build(r2d2_sqlite::SqliteConnectionManager::memory())
        .unwrap();
    let state = AppState::with_pool(
        ServerConfig::for_test(":memory:".into(), ".".into()),
        db,
        None,
    );
    let app = build_bridge_router(state);
    for (method, uri, expected) in [
        ("GET", "/v1/health", StatusCode::OK),
        ("GET", "/v1/models-service/status", StatusCode::UNAUTHORIZED),
        ("GET", "/", StatusCode::NOT_FOUND),
        ("GET", "/health", StatusCode::NOT_FOUND),
        ("GET", "/v1/world/status", StatusCode::NOT_FOUND),
        ("GET", "/v1/auth/me", StatusCode::NOT_FOUND),
        ("OPTIONS", "/v1/auth/me", StatusCode::NOT_FOUND),
        ("POST", "/v1/auth/register", StatusCode::NOT_FOUND),
        ("POST", "/v1/auth/logout", StatusCode::NOT_FOUND),
        ("GET", "/v1/admin/global-stats", StatusCode::NOT_FOUND),
        ("GET", "/v1/social/feed", StatusCode::NOT_FOUND),
        ("GET", "/v1/bridge/poll", StatusCode::NOT_FOUND),
        ("GET", "/v1/ota/latest", StatusCode::NOT_FOUND),
        ("POST", "/v1/tools/search", StatusCode::NOT_FOUND),
        ("POST", "/v1/tools/fetch", StatusCode::NOT_FOUND),
        ("GET", "/assets/sol-public/file", StatusCode::NOT_FOUND),
    ] {
        let response = app
            .clone()
            .oneshot(
                axum::http::Request::builder()
                    .method(method)
                    .uri(uri)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), expected, "{method} {uri}");
        assert_eq!(
            response.headers()[header::X_CONTENT_TYPE_OPTIONS],
            "nosniff"
        );
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
    }
}

/// Constructs the full production Axum router (reused directly by integration tests via `oneshot`).
pub fn build_router(state: AppState) -> Router {
    let cors = build_cors_layer(&state.config.cors_allowed_origins);

    Router::new()
        // Health checks (live SQLite `SELECT 1`)
        .route("/", get(health_handler))
        .route("/health", get(health_handler))
        .route("/v1/health", get(health_handler))
        .route("/v1/world/status", get(health_handler))
        .nest("/v1/models-service", model_service::routes())
        // Auth routes
        .route("/v1/auth/providers", get(auth::providers))
        .route("/v1/auth/register", post(auth::register))
        .route("/v1/auth/login", post(auth::login))
        .route("/v1/auth/me", get(auth::me))
        .route("/v1/auth/logout", post(auth::logout))
        .route(
            "/v1/auth/profile",
            patch(auth::update_profile).post(auth::update_profile),
        )
        .route("/v1/auth/password", post(auth::change_password))
        .route("/v1/auth/account", delete(auth::delete_account))
        .route("/v1/auth/account/delete", post(auth::delete_account))
        .route("/v1/auth/oauth", post(auth::legacy_oauth))
        .route("/v1/auth/oauth/google/idtoken", post(auth::google_idtoken))
        .route("/v1/auth/oauth/google/start", get(auth::google_start))
        .route("/v1/auth/oauth/google/callback", get(auth::google_callback))
        .route("/v1/auth/oauth/github", post(auth::github_oauth))
        .route("/v1/auth/sub2/entitlement", get(auth::sub2_entitlement))
        .route("/v1/auth/otp/send", post(auth::otp_unconfigured))
        .route("/v1/auth/otp/verify", post(auth::otp_unconfigured))
        .route("/v1/auth/password/reset", post(auth::reset_password_with_email_code))
        .route("/v1/auth/quick-start", post(auth::quick_start))
        .route("/v1/auth/passcode/login", post(auth::passcode_login))
        // International Email OTP login (fail-closed when Resend is unconfigured)
        .route("/v1/auth/email/send-code", post(auth::email_send_code))
        .route("/v1/auth/email/verify-code", post(auth::email_verify_code))
        // Privacy-safe operator global stats (constant-time Bearer token, zero PII)
        .route("/v1/admin/global-stats", get(auth::admin_global_stats))
        // Authenticated cloud web search & clean-Markdown fetch proxy (DeepSeek Search/Fetch)
        .route("/v1/tools/search", post(search_proxy::web_search))
        .route("/v1/tools/fetch", post(search_proxy::web_fetch))
        // Community: Open Plugin Plaza
        .route("/v1/plugins/catalog", get(community::plugins_catalog))
        .route("/v1/plugins/submit", post(community::plugins_submit))
        .route(
            "/v1/plugins/{id}/install",
            post(community::plugin_install_by_path),
        )
        .route(
            "/v1/plugins/install",
            post(community::plugin_install_legacy),
        )
        // Community: Global Social Square
        .route("/v1/social/feed", get(community::social_feed))
        .route(
            "/v1/social/posts/{id}/replies",
            get(community::social_post_replies),
        )
        .route("/v1/social/posts", post(community::social_create_post))
        .route(
            "/v1/social/posts/{id}/like",
            post(community::social_toggle_like),
        )
        .route(
            "/v1/social/posts/{id}/repost",
            post(community::social_toggle_repost),
        )
        .route(
            "/v1/social/like",
            post(community::social_toggle_like_legacy),
        )
        .route(
            "/v1/social/repost",
            post(community::social_toggle_repost_legacy),
        )
        .route("/v1/social/follow", post(community::social_follow))
        .route(
            "/v1/social/bump-friend",
            post(community::social_bump_friend),
        )
        .route("/v1/social/report", post(community::social_report))
        // E2EE Desktop Bridge Relay
        .route("/v1/bridge/bind", post(relay::bridge_bind))
        .route("/v1/bridge/push", post(relay::bridge_push))
        .route("/v1/bridge/poll", get(relay::bridge_poll))
        // OTA Manifest & Hardened File Downloads
        .route("/v1/ota/latest", get(ota::ota_latest))
        .route(
            "/v1/ota/assets/sol-public/{*path}",
            get(ota::ota_asset_public),
        )
        .route(
            "/v1/ota/assets/sol-updates/models/sensevoice-small-int8/{fname}",
            get(ota::ota_sensevoice_model),
        )
        .route(
            "/v1/ota/assets/sol-updates/{*path}",
            get(ota::ota_updates_compat),
        )
        // Direct `/assets/*` aliases so both rewritten (`/v1/ota/assets/*`) and direct
        // Nginx pass-through (`/assets/sol-public/*`, `/assets/sol-updates/*`) work identically.
        .route("/assets/sol-public/{*path}", get(ota::ota_asset_public))
        .route(
            "/assets/sol-updates/models/sensevoice-small-int8/{fname}",
            get(ota::ota_sensevoice_model),
        )
        .route("/assets/sol-updates/{*path}", get(ota::ota_updates_compat))
        .route("/v1/ota/download/{*path}", get(ota::ota_download))
        // Global Security & Privacy-Safe Telemetry Layers
        .layer(DefaultBodyLimit::max(MAX_BODY_BYTES))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            country_metrics_middleware,
        ))
        .layer(middleware::from_fn(security_and_safe_log_middleware))
        .layer(cors)
        .with_state(state)
}
