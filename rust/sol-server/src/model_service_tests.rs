// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! The application uses its production router and an in-memory database.
//! Disposable loopback listeners only. The opt-in HTTP test requires an explicit
//! synthetic redaction host. No real accounts or provider keys are needed.
use super::Manual;
use super::{CreditState, Service, init};
use crate::{AppState, ServerConfig, build_router, db};
use axum::{
    Json, Router,
    body::{Body, to_bytes},
    extract::State,
    http::{HeaderMap, Method, Request, StatusCode, header},
    routing::{get, post},
};
use serde_json::{Value, json};
use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
use std::sync::{Arc, Mutex};
use tower::ServiceExt;

const ROOT: &str = "/v1/models-service";
const WEB: &str = "https://api.solnext.app";
const LAUNCH: &str = "https://api.solnext.app/go/launch#";
const GROUP: i64 = 42;
const MEDIA_GROUP: i64 = 43;

struct NativeUser {
    email: String,
    password: String,
    opening_balance: Option<f64>,
    balance: f64,
    key: Option<String>,
    media_key: Option<String>,
}
#[derive(Default)]
struct Native {
    users: Vec<NativeUser>,
    creates: usize,
    keys: usize,
    usage_calls: usize,
    usage_faults: Vec<StatusCode>,
    settings_calls: usize,
    orders: usize,
    alternate_usage_mode: bool,
}
type Shared = Arc<Mutex<Native>>;
type Reply = Result<Json<Value>, StatusCode>;

fn native(value: Value) -> Reply {
    Ok(Json(json!({"code":0,"message":"success","data":value})))
}
fn bearer(headers: &HeaderMap) -> Result<&str, StatusCode> {
    headers
        .get(header::AUTHORIZATION)
        .and_then(|h| h.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .filter(|s| !s.is_empty())
        .ok_or(StatusCode::UNAUTHORIZED)
}
fn panel_token(id: usize) -> String {
    format!("local-test-panel-jwt-{id:032}")
}
fn owner(headers: &HeaderMap, db: &Native) -> Result<usize, StatusCode> {
    let token = bearer(headers)?;
    (0..db.users.len())
        .find(|i| panel_token(*i + 1) == token)
        .ok_or(StatusCode::UNAUTHORIZED)
}
async fn create_user(
    State(state): State<Shared>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Reply {
    if headers.contains_key("x-api-key")
        || body.get("balance").is_some()
        || body.get("role").is_some()
    {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let email = body["email"]
        .as_str()
        .filter(|s| s.contains('@'))
        .ok_or(StatusCode::BAD_REQUEST)?;
    let password = body["password"]
        .as_str()
        .filter(|s| s.len() >= 6)
        .ok_or(StatusCode::BAD_REQUEST)?;
    let mut db = state.lock().unwrap();
    db.creates += 1;
    if db.users.iter().any(|u| u.email == email) {
        return Err(StatusCode::CONFLICT);
    }
    let opening_balance = match body.get("promo_code") {
        None => Some(0.0),
        Some(v) if v == "fixture-promo" => None,
        _ => return Err(StatusCode::BAD_REQUEST),
    };
    db.users.push(NativeUser {
        email: email.into(),
        password: password.into(),
        opening_balance,
        balance: opening_balance.unwrap_or(0.65),
        key: None,
        media_key: None,
    });
    native(
        json!({"access_token":panel_token(db.users.len()),"user":{"id":db.users.len(),"email":email,"role":"user","balance":opening_balance.unwrap_or(0.65)}}),
    )
}
async fn login(State(state): State<Shared>, Json(body): Json<Value>) -> Reply {
    let db = state.lock().unwrap();
    let (pos, u) = db
        .users
        .iter()
        .enumerate()
        .find(|(_, u)| body["email"] == u.email && body["password"] == u.password)
        .ok_or(StatusCode::UNAUTHORIZED)?;
    native(
        json!({"access_token":panel_token(pos+1),"token_type":"Bearer","expires_in":3600,
        "user":{"id":pos+1,"email":u.email,"role":"user","balance":u.balance}}),
    )
}
async fn create_key(
    State(state): State<Shared>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Reply {
    let mut db = state.lock().unwrap();
    let i = owner(&headers, &db)?;
    db.keys += 1;
    let key = body["custom_key"].as_str().ok_or(StatusCode::BAD_REQUEST)?;
    let media = body["group_id"] == MEDIA_GROUP && body["name"] == "codex go media";
    if !(16..=128).contains(&key.len())
        || !key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
        || (!media && body["group_id"] != GROUP)
        || body["name"].as_str().is_none_or(str::is_empty)
        || body["ip_whitelist"]
            .as_array()
            .is_none_or(|ips| ips.is_empty() || !ips.iter().all(Value::is_string))
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    if db
        .users
        .iter()
        .any(|u| u.key.as_deref() == Some(key) || u.media_key.as_deref() == Some(key))
    {
        return Err(StatusCode::CONFLICT);
    }
    let slot = if media {
        &mut db.users[i].media_key
    } else {
        &mut db.users[i].key
    };
    if slot.is_some() {
        return Err(StatusCode::CONFLICT);
    }
    *slot = Some(key.to_owned());
    native(json!({"id":100+i,"key":key,"group_id":body["group_id"],"status":"active"}))
}
async fn usage(State(state): State<Shared>, headers: HeaderMap) -> Reply {
    let key = bearer(&headers)?;
    let mut db = state.lock().unwrap();
    let balance = db
        .users
        .iter()
        .find(|u| u.key.as_deref() == Some(key) || u.media_key.as_deref() == Some(key))
        .map(|u| u.balance)
        .ok_or(StatusCode::UNAUTHORIZED)?;
    db.usage_calls += 1;
    if let Some(code) = db.usage_faults.pop() {
        return Err(code);
    }
    // v0.2.29 uses "unrestricted". Exercise a deployment using the alternate
    // name too. The gateway's response has no /api/v1 dashboard envelope.
    let mode = if db.alternate_usage_mode {
        "unlimited"
    } else {
        "unrestricted"
    };
    Ok(Json(
        json!({"mode":mode,"balance":balance,"unit":"USD","remaining":balance}),
    ))
}
async fn settings(State(state): State<Shared>) -> Reply {
    state.lock().unwrap().settings_calls += 1;
    native(json!({"payment_enabled":true}))
}
fn order_page(id: usize) -> Value {
    json!({"items":[{"id":200+id,"amount":1.30,"pay_amount":10,"status":"COMPLETED","order_type":"balance"}],
        "page":1,"page_size":10,"pages":1,"total":1})
}
async fn native_orders(State(state): State<Shared>, headers: HeaderMap) -> Reply {
    let mut db = state.lock().unwrap();
    let i = owner(&headers, &db)?;
    db.orders += 1;
    native(order_page(i + 1))
}
async fn native_me(State(state): State<Shared>, headers: HeaderMap) -> Reply {
    let db = state.lock().unwrap();
    let i = owner(&headers, &db)?;
    native(
        json!({"id":i+1,"role":"user","status":"active","balance":db.users[i].balance,
        "bonus_amount":0.65,"total_recharged":0.65}),
    )
}
async fn native_history() -> Reply {
    native(json!([
        {"type":"promo","status":"used","value":0.65},
        {"type":"admin_balance","status":"used","value":4.2,"notes":"bonus 0.65","used_by":1},
        {"type":"admin_balance","status":"used","value":123,"used_by":2},
        {"type":"admin_balance","status":"unused","value":42,"used_by":1}
    ]))
}
async fn native_usage() -> Reply {
    native(
        json!({"stats":{"balance":0.65,"total_tokens":120,"total_cost":0.05,"promo_credit":0.65},
        "items":[{"model":"example","input_tokens":100,"actual_cost":0.01,"total_cost":0.05,"credit":{"amount":0.65}}],
        "page":1,"total":1,"user":{"balance":0.65},"redeem":[{"type":"promo","value":0.65}]}),
    )
}

struct Fixture {
    app: Router,
    state: AppState,
    native: Shared,
    markers: std::path::PathBuf,
    task: tokio::task::JoinHandle<()>,
}
impl Drop for Fixture {
    fn drop(&mut self) {
        self.task.abort();
        let _ = std::fs::remove_dir_all(&self.markers);
    }
}
impl Fixture {
    fn mark(&self, id: i64, value: &str) {
        let path = self.markers.join(format!("{id}.state"));
        std::fs::write(&path, value).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600)).unwrap();
    }
}
async fn fixture(since: i64) -> Fixture {
    with_mode(since, false).await
}
const FIXTURE_SESSION_TTL_MS: i64 = 2 * 60 * 60 * 1000;
async fn with_mode(since: i64, manual: bool) -> Fixture {
    with_catalog(since, manual, Default::default()).await
}
async fn with_catalog(since: i64, manual: bool, catalog: super::catalog::Catalog) -> Fixture {
    with_directories(since, manual, catalog, Default::default()).await
}
async fn with_directories(
    since: i64,
    manual: bool,
    catalog: super::catalog::Catalog,
    media: super::media::Directory,
) -> Fixture {
    let native = Shared::default();
    let peer = Router::new()
        .route("/api/v1/auth/register", post(create_user))
        .route("/api/v1/auth/login", post(login))
        .route("/api/v1/auth/me", get(native_me))
        .route("/api/v1/redeem/history", get(native_history))
        .route("/api/v1/usage", get(native_usage))
        .route("/api/v1/usage/dashboard/snapshot-v2", get(native_usage))
        .route("/api/v1/keys", post(create_key))
        .route("/v1/usage", get(usage))
        .route("/v1/images/generations", post(external_keys::mock_media))
        .route("/v1/videos/generations", post(external_keys::mock_media))
        .route("/v1/videos/sample_job", get(external_keys::mock_media))
        .route(
            "/v1/videos/sample_job/content",
            get(external_keys::mock_media),
        )
        .route("/v1/tts", post(external_keys::mock_media))
        .route("/v1/stt", post(external_keys::mock_media))
        .route("/api/v1/settings/public", get(settings))
        .route("/api/v1/payment/orders/my", get(native_orders))
        .with_state(native.clone());
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0))
        .await
        .unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    let task = tokio::spawn(async move { axum::serve(listener, peer).await.unwrap() });
    let pool = db::DbPool::builder()
        .max_size(1)
        .build(r2d2_sqlite::SqliteConnectionManager::memory())
        .unwrap();
    {
        let mut conn = pool.get().unwrap();
        db::run_migrations(&mut conn).unwrap();
        init(&conn).unwrap();
    }
    let mut config = ServerConfig::for_test(":memory:".into(), ".".into());
    config.cors_allowed_origins = vec![WEB.to_string()];
    config.session_ttl_ms = FIXTURE_SESSION_TTL_MS;
    let markers = std::env::temp_dir().join(format!(
        "sol-credit-test-{}",
        super::random_token().unwrap()
    ));
    std::fs::DirBuilder::new()
        .mode(0o700)
        .create(&markers)
        .unwrap();
    let state = AppState {
        db: pool,
        models: Some(Arc::new({
            let mut service = Service::fixture(origin, since);
            service.catalog = catalog;
            service.media = media;
            service.credit_state_dir = Some(markers.clone());
            if manual {
                service.manual = Some(Manual {
                    alipay: "https://qr.alipay.com/synthetic123456".to_owned(),
                    image: format!("iVBORw0KGgo{}", "a".repeat(1024)),
                });
            }
            service
        })),
        config: Arc::new(config),
        rate_limiter: Arc::new(crate::rate_limit::RateLimiter::default_production()),
        http_client: reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap(),
        search_http_client: reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap(),
        boot_id: Arc::new("local-contract".into()),
        relay_notifiers: Arc::new(crate::relay::RelayNotifierMap::new()),
        password_hash_sem: Arc::new(tokio::sync::Semaphore::new(1)),
        search_proxy_sem: Arc::new(tokio::sync::Semaphore::new(4)),
    };
    Fixture {
        app: build_router(state.clone()),
        state,
        native,
        markers,
        task,
    }
}

async fn request(
    f: &Fixture,
    path: &str,
    token: &str,
    body: Option<Value>,
    expected: StatusCode,
) -> Value {
    let url = if path.starts_with("/v1/auth/") {
        path.to_owned()
    } else {
        format!("{ROOT}{path}")
    };
    let method = if body.is_some() {
        Method::POST
    } else {
        Method::GET
    };
    let mut req = Request::builder()
        .method(method)
        .uri(url)
        .header(header::CONTENT_TYPE, "application/json");
    if !token.is_empty() {
        req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
    }
    if path == "/redeem" || path.starts_with("/web/") {
        req = req.header(header::ORIGIN, WEB);
    }
    let body = body
        .map(|b| Body::from(b.to_string()))
        .unwrap_or_else(Body::empty);
    let resp = f
        .app
        .clone()
        .oneshot(req.body(body).unwrap())
        .await
        .unwrap();
    assert_eq!(resp.status(), expected, "unexpected status at {path}");
    let bytes = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    if !expected.is_success() {
        return Value::Null;
    }
    let text = std::str::from_utf8(&bytes).unwrap();
    // Do not include credentials in a failed assertion's diagnostic.
    for (i, u) in f.native.lock().unwrap().users.iter().enumerate() {
        assert!(!text.contains(&u.password));
        assert!(!text.contains(&panel_token(i + 1)));
        if let Some(ref key) = u.key {
            assert!(!text.contains(key.as_str()));
        }
        if let Some(ref key) = u.media_key {
            assert!(!text.contains(key.as_str()));
        }
    }
    serde_json::from_str(text).expect("JSON response")
}
async fn register(f: &Fixture, account: &str) -> String {
    let result=request(f,"/v1/auth/register","",Some(json!({
        "identifier":format!("{account}@example.com"),"password":"Local-test-42!","display_name":"Example"
    })),StatusCode::OK).await;
    result["token"].as_str().unwrap().to_string()
}
async fn status(f: &Fixture, user: &str) -> Value {
    request(f, "/status", user, None, StatusCode::OK).await
}
async fn activate(f: &Fixture, user: &str) -> Value {
    request(f, "/activate", user, Some(json!({})), StatusCode::OK).await
}
async fn launch(f: &Fixture, user: &str, page: &str) -> String {
    let result = request(
        f,
        "/portal",
        user,
        Some(json!({"page":page})),
        StatusCode::OK,
    )
    .await;
    let code = result["url"]
        .as_str()
        .and_then(|s| s.strip_prefix(LAUNCH))
        .expect("launch fragment");
    assert!(code.len() == 64 && code.bytes().all(|b| b.is_ascii_hexdigit()));
    code.to_owned()
}
async fn redeem(f: &Fixture, code: &str, expected: StatusCode) -> Value {
    request(f, "/redeem", "", Some(json!({"code":code})), expected).await
}

fn assert_hidden(v: &Value, trial: bool, available: bool) {
    assert_eq!(v["trial_only"], trial);
    assert_eq!(v["hide_balance"], true);
    assert_eq!(v["credit_available"], available);
    for key in ["balance", "balance_usd", "bonus_amount", "total_recharged"] {
        assert!(v.get(key).is_none(), "unexpected amount field {key}");
    }
}

#[tokio::test]
async fn marker_is_bound_to_verified_user_and_fails_closed() {
    let f = fixture(1).await;
    let cfg = f.state.models.as_ref().unwrap();
    assert_eq!(cfg.credit_state(None).await, CreditState::Unknown);
    assert_eq!(cfg.credit_state(Some(1)).await, CreditState::Unknown);
    for value in ["", "paid ", "PAID", "paid\n\n", "paid\ntrial", "paid\0"] {
        f.mark(1, value);
        assert_eq!(cfg.credit_state(Some(1)).await, CreditState::Unknown);
    }
    f.mark(1, "paid\n");
    assert_eq!(cfg.credit_state(Some(1)).await, CreditState::Paid);
    let path = f.markers.join("1.state");
    std::os::unix::fs::symlink(&path, f.markers.join("2.state")).unwrap();
    assert_eq!(cfg.credit_state(Some(2)).await, CreditState::Unknown);
    std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o666)).unwrap();
    assert_eq!(cfg.credit_state(Some(1)).await, CreditState::Unknown);
    f.mark(1, "paid");
    std::fs::set_permissions(&f.markers, std::fs::Permissions::from_mode(0o770)).unwrap();
    assert_eq!(cfg.credit_state(Some(1)).await, CreditState::Unknown);
}

#[tokio::test]
async fn trial_amount_is_absent_across_portal_history_and_dashboard_until_paid() {
    let f = fixture(1).await;
    let session = register(&f, "trial").await;
    f.mark(1, "regular");
    // A promotion can land after the initial snapshot was exported.
    assert_hidden(&activate(&f, &session).await, false, true);
    f.mark(1, "trial");
    assert_hidden(&status(&f, &session).await, true, true);
    let code = launch(&f, &session, "dashboard").await;
    let portal = redeem(&f, &code, StatusCode::OK).await;
    assert_hidden(&portal["user"], true, true);
    assert!(!portal.to_string().contains("0.65"));
    let web = portal["token"].as_str().unwrap();
    let me = request(&f, "/web/auth/me", web, None, StatusCode::OK).await;
    assert_hidden(&me["data"], true, true);
    for path in ["/web/usage", "/web/usage/dashboard/snapshot-v2"] {
        let view = request(&f, path, web, None, StatusCode::OK).await;
        assert_eq!(view["data"]["items"][0]["input_tokens"], 100);
        assert_eq!(view["data"]["items"][0]["actual_cost"], 0.01);
        assert_eq!(view["data"]["items"][0]["total_cost"], 0.05);
        assert_eq!(view["data"]["stats"]["total_cost"], 0.05);
        assert_eq!(view["data"]["stats"]["total_tokens"], 120);
        assert_eq!(view["data"]["total"], 1);
        assert!(!view.to_string().contains("0.65"));
    }
    let history = request(&f, "/web/redeem/history", web, None, StatusCode::OK).await;
    assert_eq!(history["data"], json!([]));
    f.native.lock().unwrap().users[0].balance = 0.;
    assert_hidden(&status(&f, &session).await, true, false);
    f.native.lock().unwrap().users[0].balance = 4.2;
    f.mark(1, "paid");
    let me = request(&f, "/web/auth/me", web, None, StatusCode::OK).await;
    assert_eq!(me["data"]["balance"], 4.2);
    assert_eq!(me["data"]["hide_balance"], false);
    assert!(!me.to_string().contains("0.65"));
    let history = request(&f, "/web/redeem/history", web, None, StatusCode::OK).await;
    assert_eq!(history["data"].as_array().unwrap().len(), 1);
    assert_eq!(history["data"][0]["value"], 4.2);
    assert!(!history.to_string().contains("0.65"));
    let summary = request(
        &f,
        "/web/usage/dashboard/snapshot-v2",
        web,
        None,
        StatusCode::OK,
    )
    .await;
    assert!(summary["data"]["stats"].get("balance").is_none());
    assert_eq!(summary["data"]["stats"]["total_cost"], 0.05);
    assert!(summary["data"].get("redeem").is_none());
    assert!(summary["data"]["items"][0].get("credit").is_none());
    std::fs::remove_file(f.markers.join("1.state")).unwrap();
    let me = request(&f, "/web/auth/me", web, None, StatusCode::OK).await;
    assert_hidden(&me["data"], false, true);
}

#[test]
fn preview_only_opens_when_unset_or_exactly_listed() {
    use std::os::unix::ffi::OsStringExt;
    let mut cfg = Service::fixture("http://127.0.0.1:1".into(), 1);
    cfg.preview_uids = super::preview_uids(None);
    assert!(cfg.check_preview("any").is_ok());
    cfg.preview_uids = super::preview_uids(Some("email_A, TEST-2".into()));
    for uid in ["email_A", "TEST-2"] {
        assert!(cfg.check_preview(uid).is_ok());
    }
    for uid in ["email_a", "email_", "email_A2", "test-2"] {
        assert!(cfg.check_preview(uid).is_err());
    }
    for raw in [
        "",
        " ",
        "*",
        "email_A,",
        ",email_A",
        "email_A,,b",
        "email_A,*",
        "email_A,b c",
        "email_A\nb",
    ] {
        cfg.preview_uids = super::preview_uids(Some(raw.into()));
        assert!(cfg.check_preview("email_A").is_err());
    }
    cfg.preview_uids = super::preview_uids(Some(std::ffi::OsString::from_vec(vec![0xff])));
    assert!(cfg.check_preview("email_A").is_err());
}

#[tokio::test]
async fn restricted_preview_hides_status_and_blocks_already_issued_credentials() {
    let mut f = fixture(1).await;
    let user = register(&f, "former-preview").await;
    let allowed = register(&f, "current-preview").await;
    activate(&f, &user).await;
    let ticket = request(&f, "/ticket", &user, Some(json!({})), StatusCode::OK).await;
    let code = launch(&f, &user, "dashboard").await;
    let web = redeem(&f, &code, StatusCode::OK).await;
    let pending = launch(&f, &user, "usage").await;
    let uid: String = f
        .state
        .db
        .get()
        .unwrap()
        .query_row(
            "SELECT uid FROM sessions WHERE token_hash=?1",
            [crate::auth::sha256_hex(&allowed)],
            |row| row.get(0),
        )
        .unwrap();
    // Simulate a configuration change without mutating process-wide environment.
    // Retain even the in-memory browser session to test the authorization check.
    let previous = f.state.models.as_ref().unwrap();
    let mut cfg = Service::fixture(previous.origin.clone(), previous.since);
    cfg.preview_uids = super::preview_uids(Some(format!("other, {uid}").into()));
    *cfg.web.lock().unwrap() = previous.web.lock().unwrap().clone();
    f.state.models = Some(Arc::new(cfg));
    f.app = build_router(f.state.clone());

    assert_eq!(
        status(&f, &user).await,
        json!({"enabled":false,"trial_only":false,"hide_balance":true,"credit_available":false})
    );
    assert_eq!(status(&f, &allowed).await["enabled"], true);
    request(&f, "/status", "", None, StatusCode::UNAUTHORIZED).await;
    for (path, body) in [
        ("/activate", json!({})),
        ("/ticket", json!({})),
        ("/portal", json!({"page":"dashboard"})),
    ] {
        request(&f, path, "", Some(body.clone()), StatusCode::UNAUTHORIZED).await;
        request(&f, path, &user, Some(body), StatusCode::FORBIDDEN).await;
    }
    redeem(&f, &pending, StatusCode::FORBIDDEN).await;
    for (path, token, body) in [
        ("/v1/chat/completions", &ticket["ticket"], Some(json!({}))),
        ("/web/payment/orders/my", &web["token"], None),
        ("/web/auth/logout", &web["token"], Some(json!({}))),
    ] {
        request(&f, path, "", body.clone(), StatusCode::UNAUTHORIZED).await;
        request(
            &f,
            path,
            token.as_str().unwrap(),
            body,
            StatusCode::FORBIDDEN,
        )
        .await;
    }
    assert_eq!(f.native.lock().unwrap().orders, 0);
    assert_eq!(activate(&f, &allowed).await["linked"], true);
    let code = launch(&f, &allowed, "orders").await;
    let browser = redeem(&f, &code, StatusCode::OK).await;
    request(
        &f,
        "/web/payment/orders/my",
        browser["token"].as_str().unwrap(),
        None,
        StatusCode::OK,
    )
    .await;
    assert_eq!(f.native.lock().unwrap().orders, 1);
}

#[tokio::test]
async fn status_does_not_enroll_and_activation_creates_one_user_and_one_key() {
    let f = fixture(1).await;
    let user = register(&f, "native").await;
    request(&f, "/status", "", None, StatusCode::UNAUTHORIZED).await;
    request(
        &f,
        "/activate",
        "",
        Some(json!({})),
        StatusCode::UNAUTHORIZED,
    )
    .await;
    let view = status(&f, &user).await;
    assert_eq!(view["enabled"], true);
    assert_eq!(view["linked"], false);
    assert_hidden(&view, false, false);
    assert_eq!(f.native.lock().unwrap().creates, 0);
    for state in [
        activate(&f, &user).await,
        activate(&f, &user).await,
        status(&f, &user).await,
    ] {
        assert_eq!(state["linked"], true);
        assert_hidden(&state, false, true);
        assert_eq!(state["payment_enabled"], true);
    }
    let token = request(&f, "/ticket", &user, Some(json!({})), StatusCode::OK).await;
    assert!(
        token["ticket"]
            .as_str()
            .is_some_and(|v| v.starts_with("go_mt_"))
    );
    let db = f.native.lock().unwrap();
    assert_eq!((db.creates, db.keys, db.users.len()), (1, 1, 1));
    assert_eq!(db.users[0].opening_balance, None);
    assert!(db.usage_calls > 0);
}

#[tokio::test]
async fn status_recovers_once_without_resubmitting_activation_or_fetching_manual_settings() {
    let f = with_mode(1, true).await;
    let user = register(&f, "status-recovery").await;
    f.mark(1, "trial");
    f.native
        .lock()
        .unwrap()
        .usage_faults
        .push(StatusCode::BAD_GATEWAY);
    let view = activate(&f, &user).await;
    assert_hidden(&view, true, true);
    {
        let mut db = f.native.lock().unwrap();
        assert_eq!(
            (db.creates, db.keys, db.usage_calls, db.settings_calls),
            (1, 1, 2, 0)
        );
        db.users[0].balance = 0.0;
        db.usage_faults.push(StatusCode::REQUEST_TIMEOUT);
    }
    assert_hidden(&status(&f, &user).await, true, false);
    let db = f.native.lock().unwrap();
    assert_eq!((db.usage_calls, db.settings_calls), (4, 0));
}

#[tokio::test]
async fn status_does_not_turn_errors_into_credit_or_retry_denials() {
    let f = with_mode(1, true).await;
    let user = register(&f, "status-denied").await;
    activate(&f, &user).await;
    for (source, expected, reads) in [
        (StatusCode::FORBIDDEN, StatusCode::SERVICE_UNAVAILABLE, 1),
        (StatusCode::UNAUTHORIZED, StatusCode::SERVICE_UNAVAILABLE, 1),
        (
            StatusCode::TOO_MANY_REQUESTS,
            StatusCode::TOO_MANY_REQUESTS,
            1,
        ),
        (
            StatusCode::SERVICE_UNAVAILABLE,
            StatusCode::SERVICE_UNAVAILABLE,
            2,
        ),
    ] {
        let before = {
            let mut db = f.native.lock().unwrap();
            db.usage_faults = vec![source; 3];
            db.usage_calls
        };
        let view = request(&f, "/status", &user, None, expected).await;
        assert!(view.get("balance_usd").is_none() && view.get("credit_available").is_none());
        assert_eq!(f.native.lock().unwrap().usage_calls - before, reads);
    }
}

#[tokio::test]
async fn old_accounts_omit_promotion_and_can_enter_native_purchase() {
    let f = fixture(db::now_ms() + 86_400_000).await;
    let user = register(&f, "existing").await;
    f.mark(1, "regular");
    let view = activate(&f, &user).await;
    assert_hidden(&view, false, false);
    assert_eq!(view["linked"], true);
    assert_eq!(view["payment_enabled"], true);
    assert_eq!(f.native.lock().unwrap().users[0].opening_balance, Some(0.0));
    let code = launch(&f, &user, "purchase").await;
    assert_eq!(redeem(&f, &code, StatusCode::OK).await["page"], "purchase");
}

#[tokio::test]
async fn two_accounts_use_distinct_credentials_and_native_balances() {
    let f = fixture(1).await;
    f.native.lock().unwrap().alternate_usage_mode = true;
    let a = register(&f, "alice").await;
    let b = register(&f, "bob").await;
    assert_hidden(&activate(&f, &a).await, false, true);
    assert_eq!(status(&f, &b).await["linked"], false);
    activate(&f, &b).await;
    {
        let mut db = f.native.lock().unwrap();
        assert_eq!((db.creates, db.keys), (2, 2));
        assert!(db.users[0].email != db.users[1].email);
        assert!(
            db.users[0].key.is_some()
                && db.users[1].key.is_some()
                && db.users[0].key != db.users[1].key
        );
        db.users[0].balance = 0.27;
    }
    f.mark(1, "paid");
    f.mark(2, "trial");
    assert_eq!(status(&f, &a).await["balance_usd"], "0.27");
    assert_hidden(&status(&f, &b).await, true, true);
}

#[tokio::test]
async fn one_time_portal_exchange_proxies_native_orders_and_expires_on_logout() {
    let f = fixture(1).await;
    let user = register(&f, "portal").await;
    activate(&f, &user).await;
    let code = launch(&f, &user, "orders").await;
    let result = redeem(&f, &code, StatusCode::OK).await;
    assert_eq!(result["page"], "orders");
    assert!(result["user"].is_object());
    assert!(result["expires_at_ms"].as_i64().unwrap() > db::now_ms());
    let web = result["token"].as_str().unwrap();
    assert!(web.starts_with("go_web_"));
    request(
        &f,
        "/web/channels/available",
        web,
        None,
        StatusCode::FORBIDDEN,
    )
    .await;
    redeem(&f, &code, StatusCode::UNAUTHORIZED).await;
    let path = "/web/payment/orders/my";
    let data = request(&f, path, web, None, StatusCode::OK).await;
    assert_eq!(data["code"], 0);
    assert_eq!(data["data"], order_page(1));
    request(
        &f,
        "/v1/auth/logout",
        &user,
        Some(json!({})),
        StatusCode::OK,
    )
    .await;
    request(&f, path, web, None, StatusCode::UNAUTHORIZED).await;
    request(
        &f,
        "/portal",
        &user,
        Some(json!({"page":"orders"})),
        StatusCode::UNAUTHORIZED,
    )
    .await;
    assert_eq!(f.native.lock().unwrap().orders, 1);
}

#[tokio::test]
async fn legacy_session_deadline_limits_portal_exchange_and_subsequent_requests() {
    let f = fixture(1).await;
    let user = register(&f, "legacy-session").await;
    activate(&f, &user).await;
    let change_deadline = |deadline: i64| {
        let updated = f
            .state
            .db
            .get()
            .unwrap()
            .execute(
                "UPDATE sessions SET expires_at_ms=0,created_at_ms=?1 WHERE token_hash=?2",
                rusqlite::params![
                    deadline - FIXTURE_SESSION_TTL_MS,
                    crate::auth::sha256_hex(&user)
                ],
            )
            .unwrap();
        assert_eq!(updated, 1);
    };
    let expires = db::now_ms() + 120_000;
    change_deadline(expires);
    let ticket = request(&f, "/ticket", &user, Some(json!({})), StatusCode::OK).await;
    assert_eq!(ticket["expires_at_ms"], expires);
    let code = launch(&f, &user, "orders").await;
    let web = redeem(&f, &code, StatusCode::OK).await;
    assert_eq!(web["expires_at_ms"], expires);
    let pending = launch(&f, &user, "dashboard").await;
    // Advance only the local session age. The launch code, ticket and
    // browser token are still within their individual lifetimes.
    change_deadline(db::now_ms() - 1);
    redeem(&f, &pending, StatusCode::UNAUTHORIZED).await;
    request(
        &f,
        "/web/payment/orders/my",
        web["token"].as_str().unwrap(),
        None,
        StatusCode::UNAUTHORIZED,
    )
    .await;
    // An empty payload cannot reach a model even if ticket validation regresses.
    request(
        &f,
        "/v1/chat/completions",
        ticket["ticket"].as_str().unwrap(),
        Some(json!({})),
        StatusCode::UNAUTHORIZED,
    )
    .await;
    assert_eq!(f.native.lock().unwrap().orders, 0);
}

#[tokio::test]
async fn dashboard_and_usage_are_native_and_legacy_payment_routes_are_absent() {
    let f = fixture(1).await;
    let user = register(&f, "links").await;
    activate(&f, &user).await;
    for page in ["dashboard", "usage"] {
        let code = launch(&f, &user, page).await;
        assert_eq!(redeem(&f, &code, StatusCode::OK).await["page"], page);
    }
    for path in ["/trial", "/orders", "/alipay/notify"] {
        request(&f, path, &user, Some(json!({})), StatusCode::NOT_FOUND).await;
    }
    request(&f, "/orders/123", &user, None, StatusCode::NOT_FOUND).await;
}

#[tokio::test]
async fn manual_instructions_only_and_no_automatic_credit() {
    let f = with_mode(1, true).await;
    let session = register(&f, "manual").await;
    f.mark(1, "trial\n");
    let before = activate(&f, &session).await;
    assert_hidden(&before, true, true);
    assert_eq!(before["manual_topup"], true);
    assert_eq!(before["payment_enabled"], false);
    assert_eq!(before["sub2_user_id"], 1);
    for name in ["orders", "purchase", "../admin"] {
        request(
            &f,
            "/portal",
            &session,
            Some(json!({"page":name})),
            StatusCode::BAD_REQUEST,
        )
        .await;
    }
    let code = launch(&f, &session, "topup").await;
    let data = redeem(&f, &code, StatusCode::OK).await;
    let web = data["token"].as_str().unwrap();
    request(
        &f,
        "/web/go/manual-details",
        &session,
        None,
        StatusCode::UNAUTHORIZED,
    )
    .await;
    let details = request(&f, "/web/go/manual-details", web, None, StatusCode::OK).await;
    assert_eq!(details["sub2_user_id"], 1);
    assert!(
        details["alipay"]
            .as_str()
            .unwrap()
            .starts_with("https://qr.alipay.com/")
    );
    request(
        &f,
        "/web/payment/orders/my",
        web,
        None,
        StatusCode::FORBIDDEN,
    )
    .await;
    request(
        &f,
        "/web/payment/orders",
        web,
        Some(json!({"amount":100})),
        StatusCode::FORBIDDEN,
    )
    .await;
    assert_eq!(status(&f, &session).await, before);
    assert_eq!(f.native.lock().unwrap().orders, 0);

    // Simulate one administrator deposit only inside the in-memory Sub2 fixture.
    // Reopening the instructions and refreshing must not apply it a second time.
    let second = register(&f, "other-manual").await;
    let other = activate(&f, &second).await;
    let credit = f.native.lock().unwrap().users[0].balance + 4.20;
    f.native.lock().unwrap().users[0].balance = credit;
    assert_hidden(&status(&f, &session).await, true, true);
    f.mark(1, "paid\n");
    let refreshed = status(&f, &session).await;
    assert_eq!(refreshed["hide_balance"], false);
    assert_eq!(refreshed["trial_only"], false);
    assert_eq!(refreshed["credit_available"], true);
    assert_eq!(refreshed["sub2_user_id"], before["sub2_user_id"]);
    assert_eq!(
        refreshed["balance_usd"]
            .as_str()
            .unwrap()
            .parse::<f64>()
            .unwrap(),
        credit
    );
    request(&f, "/web/go/manual-details", web, None, StatusCode::OK).await;
    assert_eq!(status(&f, &session).await, refreshed);
    assert_eq!(status(&f, &second).await, other);
    assert_eq!(f.native.lock().unwrap().orders, 0);
}
#[test]
fn merchant_payload_only_uses_the_expected_https_host_and_png() {
    let mut details = Manual {
        alipay: "https://qr.alipay.com/abcdefghijkl".into(),
        image: format!("iVBORw0KGgo{}", "a".repeat(1024)),
    };
    assert!(details.verified());
    for url in [
        "https://qr.alipay.com.evil.example/abcdefghijklm",
        "http://qr.alipay.com/abcdefghijklm",
        "https://qr.alipay.com/abcdefghijklm?q=other",
        "https://qr.alipay.com/../../abcdefghijklm",
    ] {
        details.alipay = url.into();
        assert!(!details.verified());
    }
}

mod external_keys {
    use super::super::{ALIAS, INTERNAL_MODEL};
    use super::*;
    use axum::response::{IntoResponse, Response};
    use std::time::{Duration, SystemTime};
    use tokio::{io::AsyncWriteExt, sync::Notify};

    const KEYS: &str = "/web/go/external-keys";
    const MODELS: &str = "/external/models";
    const CHAT: &str = "/external/chat/completions";
    const MODEL: &str = "deepseek-v4.1-flash";

    // Model only the output of the ledger exporter, without touching any system paths.
    fn snapshot(f: &Fixture, ids: &str) {
        let path = f.markers.join("paid.snapshot");
        std::fs::write(&path, ids).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o640)).unwrap();
    }

    async fn linked(f: &Fixture, account: &str, expected_id: i64) -> (String, String) {
        let session = register(f, account).await;
        assert_eq!(activate(f, &session).await["sub2_user_id"], expected_id);
        let code = launch(f, &session, "dashboard").await;
        let portal = redeem(f, &code, StatusCode::OK).await;
        (session, portal["token"].as_str().unwrap().to_owned())
    }

    async fn paid_user(f: &Fixture) -> (String, String) {
        f.mark(1, "paid");
        snapshot(f, "1\n");
        linked(f, "external-user", 1).await
    }

    fn hex(value: &str, width: usize) -> bool {
        value.len() == width
            && value
                .bytes()
                .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
    }

    fn create_body(name: &str) -> Value {
        let nonce = super::super::random_token().unwrap();
        json!({"action":"create", "name":name, "request_id":&nonce[..32]})
    }

    async fn create(f: &Fixture, web: &str, body: &Value) -> Value {
        let created = request(f, KEYS, web, Some(body.clone()), StatusCode::CREATED).await;
        let key = created["key"].as_str().unwrap();
        assert!(hex(key.strip_prefix("sk-go-").unwrap(), 64));
        assert!(hex(created["id"].as_str().unwrap(), 32));
        assert_eq!(created["name"], body["name"].as_str().unwrap().trim());
        assert!(created["suffix"].as_str() == Some(&key[key.len() - 6..]));
        assert!(created["created_at_ms"].as_i64().unwrap() > 0);
        created
    }

    async fn listing(f: &Fixture, web: &str, eligible: bool) -> Vec<Value> {
        let view = request(f, KEYS, web, None, StatusCode::OK).await;
        assert_eq!(view.as_object().unwrap().len(), 5);
        assert_eq!(view["eligible"], eligible);
        assert_eq!(view["limit"], 5);
        assert_eq!(view["base_url"], "https://api.solnext.app/v1");
        assert_eq!(view["model"], MODEL);
        assert!(!view.to_string().contains("sk-go-"));
        let keys = view["keys"].as_array().unwrap();
        for item in keys {
            let fields = item.as_object().unwrap();
            assert_eq!(fields.len(), 4);
            for name in ["id", "name", "suffix", "created_at_ms"] {
                assert!(fields.contains_key(name));
            }
        }
        keys.clone()
    }

    async fn listing_v2(
        f: &Fixture,
        path: &str,
        login: &str,
        offset: Option<&str>,
        expected: StatusCode,
    ) -> Value {
        let mut req = Request::get(format!("{ROOT}{path}"))
            .header(header::AUTHORIZATION, format!("Bearer {login}"))
            .header("X-Codex-Go-Keys", "2");
        if path == KEYS {
            req = req.header(header::ORIGIN, WEB);
        }
        if let Some(offset) = offset {
            req = req.header("X-Codex-Go-Keys-Page", offset);
        }
        let response = f
            .app
            .clone()
            .oneshot(req.body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), expected);
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        let bytes = to_bytes(response.into_body(), 128 * 1024).await.unwrap();
        if !expected.is_success() {
            return Value::Null;
        }
        let view: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(view.get("limit"), Some(&Value::Null));
        assert_eq!(view["model"], MODEL);
        assert_eq!(view["models"][0]["id"], MODEL);
        assert_eq!(view["models"][0]["capability"], "chat");
        assert!(!view.to_string().contains("sk-go-"));
        assert_eq!(view.get("total").is_some(), offset.is_some());
        view
    }

    async fn revoke(f: &Fixture, web: &str, created: &Value, expected: StatusCode) {
        let body = json!({"action":"revoke", "id":created["id"]});
        let result = request(f, KEYS, web, Some(body), expected).await;
        if expected.is_success() {
            assert_eq!(result, json!({"revoked":true}));
        }
    }

    async fn denied_inference(f: &Fixture, token: &str, expected: StatusCode) {
        request(f, MODELS, token, None, expected).await;
        // Invalid even if an authorization check regresses. Never send a runnable prompt.
        request(f, CHAT, token, Some(json!({})), expected).await;
    }

    #[tokio::test]
    async fn only_a_current_paid_snapshot_and_matching_user_marker_unlock_access() {
        let f = with_mode(1, true).await;
        f.mark(1, "trial");
        snapshot(&f, "1\n");
        let (session, web) = linked(&f, "external-trial", 1).await;
        // Both the promo balance and the fixture's total_recharged are positive.
        assert_hidden(&status(&f, &session).await, true, true);
        assert!(listing(&f, &web, false).await.is_empty());
        request(
            &f,
            KEYS,
            &web,
            Some(create_body("trial")),
            StatusCode::FORBIDDEN,
        )
        .await;
        f.mark(1, "regular");
        assert!(listing(&f, &web, false).await.is_empty());
        f.mark(1, "paid");
        let path = f.markers.join("paid.snapshot");
        std::fs::remove_file(&path).unwrap();
        assert!(listing(&f, &web, false).await.is_empty());
        snapshot(&f, "11\n21\n");
        assert!(listing(&f, &web, false).await.is_empty());
        snapshot(&f, "1\n");
        std::fs::File::open(&path)
            .unwrap()
            .set_modified(SystemTime::now() - Duration::from_secs(90))
            .unwrap();
        assert!(listing(&f, &web, false).await.is_empty());
        request(
            &f,
            KEYS,
            &web,
            Some(create_body("stale")),
            StatusCode::FORBIDDEN,
        )
        .await;
        snapshot(&f, "1\n");
        assert!(listing(&f, &web, true).await.is_empty());
    }

    #[tokio::test]
    async fn creation_shows_the_secret_once_and_replay_cannot_recover_it() {
        let f = with_mode(1, true).await;
        let (_, web) = paid_user(&f).await;
        let body = create_body("  笔记本电脑  ");
        let created = create(&f, &web, &body).await;
        request(&f, KEYS, &web, Some(body), StatusCode::CONFLICT).await;
        let items = listing(&f, &web, true).await;
        assert_eq!(items.len(), 1);
        for field in ["id", "name", "suffix", "created_at_ms"] {
            assert_eq!(items[0][field], created[field]);
        }
        let key = created["key"].as_str().unwrap();
        let models = request(&f, MODELS, key, None, StatusCode::OK).await;
        assert_eq!(models["object"], "list");
        assert_eq!(models["data"].as_array().unwrap().len(), 1);
        assert_eq!(models["data"][0]["id"], MODEL);
        assert!(!models.to_string().contains(key));
        assert!(!models.to_string().contains(super::super::INTERNAL_MODEL));
        let wrong_model = json!({"model":"unsupported-fixture-model",
            "messages":[{"role":"user","content":"fixture"}]});
        request(&f, CHAT, key, Some(wrong_model), StatusCode::BAD_REQUEST).await;
        assert_eq!(f.native.lock().unwrap().keys, 1);
    }

    #[tokio::test]
    async fn management_requires_the_portal_authorization_and_same_origin() {
        let f = fixture(1).await;
        let (session, web) = paid_user(&f).await;
        let ticket = request(&f, "/ticket", &session, Some(json!({})), StatusCode::OK).await;
        let ticket = ticket["ticket"].as_str().unwrap();
        for token in ["", &session, ticket] {
            request(&f, KEYS, token, None, StatusCode::UNAUTHORIZED).await;
        }
        let req = Request::builder()
            .method(Method::POST)
            .uri(format!("{ROOT}{KEYS}"))
            .header(header::CONTENT_TYPE, "application/json")
            .header(header::AUTHORIZATION, format!("Bearer {web}"))
            .body(Body::from(create_body("missing-origin").to_string()))
            .unwrap();
        let response = f.app.clone().oneshot(req).await.unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
        assert!(listing(&f, &web, true).await.is_empty());
        let created = create(&f, &web, &create_body("SDK")).await;
        let key = created["key"].as_str().unwrap();
        request(&f, KEYS, key, None, StatusCode::UNAUTHORIZED).await;
        request(
            &f,
            "/v1/chat/completions",
            key,
            Some(json!({})),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        let unknown = format!("sk-go-{}", super::super::random_token().unwrap());
        for token in ["", &session, ticket, &web, &unknown] {
            denied_inference(&f, token, StatusCode::UNAUTHORIZED).await;
        }
    }

    #[tokio::test]
    async fn validation_rejects_invalid_names_and_request_ids_without_using_a_slot() {
        let f = fixture(1).await;
        let (_, web) = paid_user(&f).await;
        for name in ["    ", "first\nsecond", &"名".repeat(33)] {
            request(
                &f,
                KEYS,
                &web,
                Some(create_body(name)),
                StatusCode::BAD_REQUEST,
            )
            .await;
        }
        for nonce in ["bad", &"A".repeat(32)] {
            let mut body = create_body("test");
            body["request_id"] = json!(nonce);
            request(&f, KEYS, &web, Some(body), StatusCode::BAD_REQUEST).await;
        }
        assert!(listing(&f, &web, true).await.is_empty());
        create(&f, &web, &create_body(&"名".repeat(32))).await;
    }

    #[tokio::test]
    async fn unlimited_keys_preserve_legacy_reads_and_independent_revocation() {
        let f = fixture(1).await;
        let (app, web) = paid_user(&f).await;
        let mut keys = Vec::new();
        for i in 1..=16 {
            let item = create(&f, &web, &create_body(&format!("device {i}"))).await;
            assert!(
                keys.iter()
                    .all(|old: &Value| old["key"] != item["key"] && old["id"] != item["id"])
            );
            keys.push(item);
        }
        let all = listing_v2(&f, KEYS, &web, None, StatusCode::OK).await;
        let items = all["keys"].as_array().unwrap();
        assert_eq!(items.len(), 16);
        assert_eq!(listing(&f, &web, true).await, items[..5]);
        for item in &keys {
            assert!(items.iter().any(|other| other["id"] == item["id"]));
            request(
                &f,
                MODELS,
                item["key"].as_str().unwrap(),
                None,
                StatusCode::OK,
            )
            .await;
        }
        // Exhausting creation's anti-abuse bucket must not delay revocation.
        revoke(&f, &web, &keys[0], StatusCode::OK).await;
        denied_inference(
            &f,
            keys[0]["key"].as_str().unwrap(),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        let page = listing_v2(&f, "/external-keys", &app, Some("0"), StatusCode::OK).await;
        let listed = page["keys"].as_array().unwrap();
        assert_eq!(page["total"], 15);
        assert_eq!(listed.len(), 15);
        assert!(listed.iter().all(|k| k["id"] != keys[0]["id"]));
        request(
            &f,
            MODELS,
            keys[1]["key"].as_str().unwrap(),
            None,
            StatusCode::OK,
        )
        .await;
    }

    #[tokio::test]
    async fn management_pages_use_a_stable_order_and_exclude_revoked_rows() {
        let f = fixture(1).await;
        let (app, web) = paid_user(&f).await;
        let real = create(&f, &web, &create_body("real")).await;
        // Seed a large, tied timestamp window without bypassing rate limits in production.
        f.state.db.get().unwrap().execute_batch("
          WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<103)
          INSERT INTO model_external_keys(id,digest,uid,subject,sub2_user,label,suffix,request_id,created_at_ms)
          SELECT printf('%032x',i),printf('%064x',i),uid,subject,sub2_user,label,suffix,printf('%032x',i),created_at_ms
          FROM model_external_keys CROSS JOIN n;").unwrap();
        revoke(&f, &web, &real, StatusCode::OK).await;
        let first = listing_v2(&f, "/external-keys", &app, Some("0"), StatusCode::OK).await;
        let last = listing_v2(&f, KEYS, &web, Some("100"), StatusCode::OK).await;
        assert_eq!(first["total"], 103);
        assert_eq!(last["total"], 103);
        assert_eq!(first["keys"].as_array().unwrap().len(), 100);
        assert_eq!(last["keys"].as_array().unwrap().len(), 3);
        assert_eq!(first["keys"][99]["id"], format!("{:032x}", 100));
        assert_eq!(last["keys"][0]["id"], format!("{:032x}", 101));
        for bad in ["-100", "foo", "99", "100000000000000000000"] {
            listing_v2(&f, KEYS, &web, Some(bad), StatusCode::BAD_REQUEST).await;
        }
    }

    #[tokio::test]
    async fn keys_are_private_to_the_owner_and_can_be_revoked_after_eligibility_lapses() {
        let f = with_mode(1, true).await;
        let (_, alice) = paid_user(&f).await;
        f.mark(2, "paid");
        snapshot(&f, "1\n2\n");
        let (_, bob) = linked(&f, "external-bob", 2).await;
        let a = create(&f, &alice, &create_body("Alice")).await;
        let b = create(&f, &bob, &create_body("Bob")).await;
        assert!(a["key"] != b["key"]);
        let listed = listing(&f, &bob, true).await;
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0]["id"], b["id"]);
        revoke(&f, &bob, &a, StatusCode::NOT_FOUND).await;
        let key = a["key"].as_str().unwrap();
        request(&f, MODELS, key, None, StatusCode::OK).await;
        snapshot(&f, "2\n");
        denied_inference(&f, key, StatusCode::FORBIDDEN).await;
        snapshot(&f, "1\n2\n");
        f.mark(1, "trial");
        denied_inference(&f, key, StatusCode::FORBIDDEN).await;
        revoke(&f, &alice, &a, StatusCode::OK).await;
        f.mark(1, "paid");
        denied_inference(&f, key, StatusCode::UNAUTHORIZED).await;
        request(&f, MODELS, b["key"].as_str().unwrap(), None, StatusCode::OK).await;
    }

    #[tokio::test]
    async fn deleting_and_registering_the_same_account_never_restores_a_key() {
        let f = fixture(1).await;
        let (session, web) = paid_user(&f).await;
        let created = create(&f, &web, &create_body("prior account")).await;
        let key = created["key"].as_str().unwrap();
        request(
            &f,
            "/v1/auth/account/delete",
            &session,
            Some(json!({"password":"Local-test-42!"})),
            StatusCode::OK,
        )
        .await;
        denied_inference(&f, key, StatusCode::UNAUTHORIZED).await;
        request(&f, KEYS, &web, None, StatusCode::UNAUTHORIZED).await;
        f.mark(2, "paid");
        snapshot(&f, "1\n2\n");
        let (_, new_web) = linked(&f, "external-user", 2).await;
        assert!(listing(&f, &new_web, true).await.is_empty());
        denied_inference(&f, key, StatusCode::UNAUTHORIZED).await;
        let replacement = create(&f, &new_web, &create_body("new account")).await;
        assert!(replacement["key"] != created["key"]);
    }

    const PRIVATE_HOST: &str = "route-fixture.invalid";

    pub(super) async fn mock_media(
        State(peer): State<Shared>,
        axum::extract::OriginalUri(uri): axum::extract::OriginalUri,
        headers: HeaderMap,
        data: axum::body::Bytes,
    ) -> Result<Response, StatusCode> {
        let key = bearer(&headers)?;
        let mut native = peer.lock().unwrap();
        let user = native
            .users
            .iter_mut()
            .find(|u| u.media_key.as_deref() == Some(key))
            .ok_or(StatusCode::UNAUTHORIZED)?;
        let body = serde_json::from_slice::<Value>(&data).unwrap_or(Value::Null);
        let response = match uri.path() {
            "/v1/images/generations" if body["model"] == "pic" && body["n"] == 1 => {
                Json(json!({"data":[{"b64_json":"YWJj","url":PRIVATE_HOST}],"debug":key}))
                    .into_response()
            }
            "/v1/videos/generations" if body["model"] == "film" && body["resolution"] == "480p" => {
                Json(json!({"request_id":"sample_job","private":key})).into_response()
            }
            "/v1/videos/sample_job" => {
                return Ok(
                    Json(json!({"status":"completed","video":{"url":PRIVATE_HOST}}))
                        .into_response(),
                );
            }
            "/v1/videos/sample_job/content" => {
                return Ok(([(header::CONTENT_TYPE, "video/mp4")], "sample video").into_response());
            }
            "/v1/tts" if body["model"] == "voice" && body["text"] == "hello" => {
                "ID3 sample".into_response()
            }
            "/v1/stt" if data.windows(9).any(|w| w == b"\r\nwords\r\n") => {
                Json(json!({"text":"transcribed","private":key})).into_response()
            }
            _ => return Err(StatusCode::BAD_REQUEST),
        };
        if user.balance < 0.125 {
            return Err(StatusCode::PAYMENT_REQUIRED);
        }
        user.balance -= 0.125;
        Ok(response)
    }

    async fn with_media() -> Fixture {
        let offers = json!([ALIAS, "go-example", "go-inactive"].map(|id| json!({
            "id":id,"display_name":"Example","recommended":id=="go-example",
            "available":id!="go-inactive","input_usd_per_million":"0.1","output_usd_per_million":"0.4"
        })));
        let models = [
            ("go-pic", "image", "image"),
            ("go-film", "video", "second"),
            ("go-voice", "speech", "character"),
            ("go-words", "transcription", "second"),
            ("go-disabled", "image", "image"),
        ]
        .map(|(id, capability, unit)| {
            json!({"id":id,"display_name":"Media",
            "capability":capability,"unit":unit,"price_usd":"0.1",
            "available":id!="go-disabled","recommended":false})
        });
        let media = json!({"group":MEDIA_GROUP,"models":models});
        with_directories(
            1,
            true,
            super::super::catalog::Catalog::parse(offers.to_string().as_bytes()).unwrap(),
            super::super::media::Directory::parse(media.to_string().as_bytes()).unwrap(),
        )
        .await
    }

    #[tokio::test]
    async fn enabled_catalog_matches_management_and_external_model_lookup() {
        let f = with_media().await;
        let (_, web) = paid_user(&f).await;
        let key = create(&f, &web, &create_body("client")).await;
        let token = key["key"].as_str().unwrap();
        let management = listing_v2(&f, KEYS, &web, None, StatusCode::OK).await;
        let models = request(&f, MODELS, token, None, StatusCode::OK).await;
        let items = models["data"].as_array().unwrap();
        assert_eq!(items.len(), 7);
        assert_eq!(management["models"].as_array().unwrap().len(), items.len());
        assert_eq!(items[2]["id"], "go-example");
        assert_eq!(items[2]["recommended"], true);
        for (index, item) in items.iter().enumerate() {
            for field in ["id", "display_name", "recommended", "capability"] {
                assert_eq!(item[field], management["models"][index][field]);
            }
            let lookup = format!("{MODELS}/{}", item["id"].as_str().unwrap());
            assert_eq!(
                request(&f, &lookup, token, None, StatusCode::OK).await,
                *item
            );
        }
        for name in ["go-inactive", "go-disabled", INTERNAL_MODEL, "unknown"] {
            assert!(!models.to_string().contains(name));
            request(
                &f,
                &format!("{MODELS}/{name}"),
                token,
                None,
                StatusCode::NOT_FOUND,
            )
            .await;
            request(
                &f,
                CHAT,
                token,
                Some(synthetic_chat(name, "no", false)),
                StatusCode::BAD_REQUEST,
            )
            .await;
        }
        request(
            &f,
            CHAT,
            token,
            Some(synthetic_chat("go-film", "no", false)),
            StatusCode::BAD_REQUEST,
        )
        .await;
        assert_eq!(f.native.lock().unwrap().keys, 1);
    }

    #[tokio::test]
    async fn external_media_uses_the_owners_billing_group_and_revocation_checks() {
        let f = with_media().await;
        let (app, web) = paid_user(&f).await;
        let issued = create(&f, &web, &create_body("client")).await;
        let key = issued["key"].as_str().unwrap();
        let ticket = request(&f, "/ticket", &app, Some(json!({})), StatusCode::OK).await;
        let ticket = ticket["ticket"].as_str().unwrap();
        let image_path = "/external/images/generations";
        let image = json!({"model":"go-pic","prompt":"example"});
        for wrong in [ticket, &app, &web] {
            request(
                &f,
                image_path,
                wrong,
                Some(image.clone()),
                StatusCode::UNAUTHORIZED,
            )
            .await;
        }
        request(
            &f,
            "/v1/images/generations",
            key,
            Some(image.clone()),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        for model in ["go-disabled", "go-film", "go-example"] {
            request(
                &f,
                image_path,
                key,
                Some(json!({"model":model,"prompt":"test"})),
                StatusCode::FORBIDDEN,
            )
            .await;
        }
        assert_eq!(f.native.lock().unwrap().keys, 1);
        f.native.lock().unwrap().users[0].balance = 1.0;
        let reply = request(&f, image_path, key, Some(image.clone()), StatusCode::OK).await;
        assert_eq!(
            reply,
            json!({"model":"go-pic","data":[{"b64_json":"YWJj"}]})
        );
        let video = request(
            &f,
            "/external/videos",
            key,
            Some(json!({"model":"go-film","prompt":"test","duration":5})),
            StatusCode::OK,
        )
        .await;
        let job = format!("/external/videos/{}", video["id"].as_str().unwrap());
        let status = request(&f, &job, key, None, StatusCode::OK).await;
        assert_eq!(status["status"], "completed");
        assert!(!status.to_string().contains(PRIVATE_HOST));
        request(
            &f,
            "/external/videos/sample_job",
            key,
            None,
            StatusCode::FORBIDDEN,
        )
        .await;
        let content = Request::get(format!("{ROOT}{job}/content"))
            .header(header::AUTHORIZATION, format!("Bearer {key}"))
            .body(Body::empty())
            .unwrap();
        let speech = Request::post(format!("{ROOT}/external/audio/speech"))
            .header(header::AUTHORIZATION, format!("Bearer {key}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(
                json!({"model":"go-voice","input":"hello"}).to_string(),
            ))
            .unwrap();
        for (req, kind, output) in [
            (content, "video/mp4", "sample video"),
            (speech, "audio/mpeg", "ID3 sample"),
        ] {
            let response = f.app.clone().oneshot(req).await.unwrap();
            assert_eq!(response.status(), StatusCode::OK);
            assert_eq!(response.headers()[header::CONTENT_TYPE], kind);
            assert_eq!(
                to_bytes(response.into_body(), 1024).await.unwrap().as_ref(),
                output.as_bytes()
            );
        }
        let wav = format!("RIFF1234WAVE{}", "0".repeat(32));
        let form = format!(
            "--fixture\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\n\r\n{wav}\r\n--fixture\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\ngo-words\r\n--fixture--"
        );
        let req = Request::post(format!("{ROOT}/external/audio/transcriptions"))
            .header(header::AUTHORIZATION, format!("Bearer {key}"))
            .header(
                header::CONTENT_TYPE,
                "multipart/form-data; boundary=fixture",
            )
            .body(Body::from(form))
            .unwrap();
        let response = f.app.clone().oneshot(req).await.unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let words: Value =
            serde_json::from_slice(&to_bytes(response.into_body(), 1024).await.unwrap()).unwrap();
        assert_eq!(words, json!({"text":"transcribed"}));
        assert_eq!(f.native.lock().unwrap().users[0].balance, 0.5);
        f.native.lock().unwrap().users[0].balance = 0.0;
        request(
            &f,
            image_path,
            key,
            Some(image.clone()),
            StatusCode::PAYMENT_REQUIRED,
        )
        .await;
        revoke(&f, &web, &issued, StatusCode::OK).await;
        request(&f, &job, key, None, StatusCode::UNAUTHORIZED).await;
        request(&f, image_path, key, Some(image), StatusCode::UNAUTHORIZED).await;
        request(
            &f,
            &job.replacen("/external/", "/v1/", 1),
            ticket,
            None,
            StatusCode::OK,
        )
        .await;
        assert_eq!(f.native.lock().unwrap().keys, 2);
    }

    // This mock accepts only the native key actually issued by /api/v1/keys.
    // Simulated unit charges are exact binary fractions, not a pricing rule.
    #[derive(Clone)]
    struct InferencePeer {
        native: Shared,
        calls: Arc<Mutex<Vec<bool>>>,
        release: Arc<Notify>,
        concurrent: Arc<tokio::sync::Barrier>,
    }

    async fn local_inference(
        State(peer): State<InferencePeer>,
        headers: HeaderMap,
        Json(body): Json<Value>,
    ) -> Result<Response, StatusCode> {
        let key = bearer(&headers)?;
        let stream = body["stream"].as_bool().ok_or(StatusCode::BAD_REQUEST)?;
        let prompt = body["messages"][0]["content"]
            .as_str()
            .ok_or(StatusCode::BAD_REQUEST)?;
        peer.calls.lock().unwrap().push(stream);
        if headers.contains_key("x-fixture-user")
            || headers.contains_key("x-api-key")
            || headers.contains_key(header::COOKIE)
            || body["model"]
                != if prompt == "catalog" {
                    "go-gpt-example"
                } else {
                    INTERNAL_MODEL
                }
            || (stream && body["stream_options"]["include_usage"] != true)
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        {
            let mut db = peer.native.lock().unwrap();
            let u = &mut db.users[0];
            if u.key.as_deref() != Some(key) {
                return Err(StatusCode::UNAUTHORIZED);
            }
            if matches!(prompt, "quota" | "capacity") {
                let status = if prompt == "quota" {
                    StatusCode::PAYMENT_REQUIRED
                } else {
                    StatusCode::SERVICE_UNAVAILABLE
                };
                return Ok(
                    (status, Json(json!({"provider":PRIVATE_HOST,"debug":key}))).into_response()
                );
            }
            u.balance -= 0.125;
        }
        // No response can complete until all calls on one key reach the gateway.
        if prompt == "parallel" {
            peer.concurrent.wait().await;
        }
        let n = if prompt == "catalog" { 5073 } else { 9 };
        let usage = json!({"prompt_tokens":n,"completion_tokens":5,"total_tokens":n+5,"provider":PRIVATE_HOST});
        let mut response = if stream {
            let (mut tx, rx) = tokio::io::duplex(1024);
            let (prefix, suffix) = if prompt == "private" {
                ("流式 https://route-fix", "ture.invalid/v1")
            } else {
                ("流式", "成功")
            };
            let first = json!({"id":"private-fixture","model":INTERNAL_MODEL,"system_fingerprint":PRIVATE_HOST,
                "choices":[{"delta":{"role":"assistant","content":prefix,"reasoning_content":key}}]});
            let last = json!({"id":"private-fixture","model":INTERNAL_MODEL,
                "choices":[{"delta":{"content":suffix},"finish_reason":"stop"}]});
            let stats = json!({"choices":[],"usage":usage});
            tokio::spawn(async move {
                tx.write_all(format!(": private-fixture\r\ndata: {first}\r\n\r\n").as_bytes())
                    .await
                    .unwrap();
                // No completion or usage can arrive before the client sees the first delta.
                peer.release.notified().await;
                tx.write_all(
                    format!("data: {last}\n\ndata: {stats}\n\ndata: [DONE]\n\n").as_bytes(),
                )
                .await
                .unwrap();
            });
            Response::builder()
                .header(header::CONTENT_TYPE, "text/event-stream")
                .body(Body::from_stream(tokio_util::io::ReaderStream::new(rx)))
                .unwrap()
        } else {
            let text = if prompt == "private" {
                PRIVATE_HOST
            } else {
                "同步成功"
            };
            Json(json!({"id":"private-fixture","model":INTERNAL_MODEL,"system_fingerprint":PRIVATE_HOST,
                "choices":[{"message":{"role":"assistant","content":text,"reasoning_content":key},"finish_reason":"stop"}],
                "usage":usage})).into_response()
        };
        response
            .headers_mut()
            .insert("x-fixture-route", PRIVATE_HOST.parse().unwrap());
        Ok(response)
    }

    fn synthetic_chat(model: &str, prompt: &str, stream: bool) -> Value {
        json!({"model":model,"stream":stream,"messages":[{"role":"user","content":prompt}]})
    }

    async fn wire(
        req: reqwest::RequestBuilder,
        expected: StatusCode,
        derived: &str,
        release: Option<&Notify>,
    ) -> String {
        let mut response = req
            .header("x-fixture-user", "private-fixture")
            .header(header::COOKIE, "local=private-fixture")
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), expected);
        assert!(!response.headers().contains_key("x-fixture-route"));
        let mut bytes = Vec::new();
        if let Some(gate) = release {
            assert!(
                response.headers()[header::CONTENT_TYPE]
                    .to_str()
                    .unwrap()
                    .starts_with("text/event-stream")
            );
            while !bytes
                .windows("流式".len())
                .any(|sep| sep == "流式".as_bytes())
            {
                bytes.extend_from_slice(&response.chunk().await.unwrap().unwrap());
            }
            let event = String::from_utf8_lossy(&bytes);
            assert!(event.contains("流式") && !event.contains("[DONE]"));
            assert!(!event.contains("response.completed") && !event.contains("message_stop"));
            gate.notify_one();
        }
        bytes.extend_from_slice(&response.bytes().await.unwrap());
        let body = std::str::from_utf8(&bytes).unwrap();
        for forbidden in [
            derived,
            PRIVATE_HOST,
            "route-fix",
            "ture.invalid",
            INTERNAL_MODEL,
            "127.0.0.1",
            "private-fixture",
            "reasoning_content",
        ] {
            assert!(!body.contains(forbidden));
        }
        body.to_owned()
    }

    fn parse(s: &str) -> Value {
        serde_json::from_str(s).unwrap()
    }

    // Run with synthetic redaction config from rust/:
    // SOL_MODELS_REDACT_HOSTS=route-fixture.invalid cargo test --locked --offline \
    //     -p sol-server --lib paid_loopback -- --ignored --test-threads=1
    #[tokio::test]
    #[ignore = "requires synthetic redaction configuration"]
    async fn paid_loopback_uses_the_same_native_key_for_app_sync_and_live_chat() {
        assert!(matches!(
            std::env::var("SOL_MODELS_REDACT_HOSTS").as_deref(),
            Ok(PRIVATE_HOST)
        ));
        assert_eq!(
            super::super::proxy::SUB2_LOOPBACK,
            "http://127.0.0.1:19465/v1/chat/completions"
        );
        // Keep our ephemeral socket bound even if the peer aborts.
        let guard = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        super::super::proxy::SUB2_FIXTURE_PORT
            .set(guard.local_addr().unwrap().port())
            .unwrap();
        guard.set_nonblocking(true).unwrap();
        let local = tokio::net::TcpListener::from_std(guard.try_clone().unwrap()).unwrap();
        let entries=json!([ALIAS,"go-gpt-example"].map(|id|json!({"id":id,"display_name":"Example","recommended":false,"available":true,"input_usd_per_million":"0.1","output_usd_per_million":"0.4"})));
        let offers = super::super::catalog::Catalog::parse(entries.to_string().as_bytes()).unwrap();
        let f = with_catalog(1, true, offers).await;
        let peer = InferencePeer {
            native: f.native.clone(),
            calls: Default::default(),
            release: Default::default(),
            concurrent: Arc::new(tokio::sync::Barrier::new(16)),
        };
        let upstream = Router::new()
            .route("/v1/chat/completions", post(local_inference))
            .with_state(peer.clone());
        let native_task = tokio::spawn(async move { axum::serve(local, upstream).await.unwrap() });
        let socket = tokio::net::TcpListener::bind(("127.0.0.1", 0))
            .await
            .unwrap();
        let base = format!("http://{}{ROOT}", socket.local_addr().unwrap());
        let app = f.app.clone();
        let app_task = tokio::spawn(async move { axum::serve(socket, app).await.unwrap() });
        let http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .timeout(Duration::from_secs(6))
            .build()
            .unwrap();

        f.mark(1, "trial");
        let (session, web) = linked(&f, "loopback-user", 1).await;
        let derived = {
            let conn = f.state.db.get().unwrap();
            let id = super::super::identity(
                &conn,
                &crate::auth::sha256_hex(&session),
                1,
                FIXTURE_SESSION_TTL_MS,
            )
            .unwrap();
            f.state.models.as_ref().unwrap().key(&id)
        };
        assert!(f.native.lock().unwrap().users[0].key.as_deref() == Some(derived.as_str()));
        let issue = || {
            http.post(format!("{base}{KEYS}"))
                .header(header::ORIGIN, WEB)
                .bearer_auth(&web)
                .json(&create_body("local client"))
        };
        wire(issue(), StatusCode::FORBIDDEN, &derived, None).await;
        f.native.lock().unwrap().users[0].balance = 2.0;
        f.mark(1, "paid");
        snapshot(&f, "1\n");
        let issued = parse(&wire(issue(), StatusCode::CREATED, &derived, None).await);
        let key = issued["key"].as_str().unwrap();
        assert!(hex(key.strip_prefix("sk-go-").unwrap(), 64));
        let app_keys = || {
            http.get(format!("{base}/external-keys"))
                .bearer_auth(&session)
        };
        let list = wire(app_keys(), StatusCode::OK, &derived, None).await;
        assert!(!list.contains(key) && parse(&list)["keys"][0]["id"] == issued["id"]);
        let models = || http.get(format!("{base}{MODELS}")).bearer_auth(key);
        let catalog = wire(models(), StatusCode::OK, &derived, None).await;
        assert!(!catalog.contains(key) && parse(&catalog)["data"][0]["id"] == MODEL);
        assert!(peer.calls.lock().unwrap().is_empty());

        let chat = |text: &str, stream| {
            http.post(format!("{base}{CHAT}"))
                .bearer_auth(key)
                .json(&synthetic_chat(MODEL, text, stream))
        };
        let sync = wire(chat("sync", false), StatusCode::OK, &derived, None).await;
        let response = parse(&sync);
        assert!(!sync.contains(key) && response["model"] == MODEL);
        assert!(
            response["choices"][0]["message"]["content"] == "同步成功"
                && response["usage"]["total_tokens"] == 14
        );
        assert_eq!(status(&f, &session).await["balance_usd"], "1.875");

        let live = wire(
            chat("live", true),
            StatusCode::OK,
            &derived,
            Some(&peer.release),
        )
        .await;
        assert!(!live.contains(key) && live.ends_with("data: [DONE]\n\n"));
        let events: Vec<_> = live
            .trim_end_matches("data: [DONE]\n\n")
            .split_terminator("\n\n")
            .map(|entry| parse(entry.strip_prefix("data: ").unwrap()))
            .collect();
        assert!(
            events.len() == 3
                && events
                    .iter()
                    .all(|event| event["model"] == MODEL
                        && event["object"] == "chat.completion.chunk")
        );
        assert!(
            events[1]["choices"][0]["delta"]["content"] == "成功"
                && events[1]["choices"][0]["finish_reason"] == "stop"
        );
        assert!(events[2]["usage"]["total_tokens"] == 14);
        assert_eq!(status(&f, &session).await["balance_usd"], "1.75");

        let ticket = request(&f, "/ticket", &session, Some(json!({})), StatusCode::OK).await;
        let native_call = http
            .post(format!("{base}/v1/chat/completions"))
            .bearer_auth(ticket["ticket"].as_str().unwrap())
            .json(&synthetic_chat(ALIAS, "app", false));
        let app_reply = parse(&wire(native_call, StatusCode::OK, &derived, None).await);
        assert!(
            app_reply["model"] == ALIAS
                && app_reply["choices"][0]["message"]["content"] == "同步成功"
        );
        assert_eq!(status(&f, &session).await["balance_usd"], "1.625");
        // A capacity outage must not look like a personal quota rejection.
        // Each rejected app request reaches Sub2 once and leaves the ledger intact.
        for (prompt, expected, code) in [
            (
                "capacity",
                StatusCode::SERVICE_UNAVAILABLE,
                "managed_capacity_unavailable",
            ),
            ("quota", StatusCode::PAYMENT_REQUIRED, "insufficient_quota"),
        ] {
            let before = peer.calls.lock().unwrap().len();
            let managed = http
                .post(format!("{base}/v1/chat/completions"))
                .bearer_auth(ticket["ticket"].as_str().unwrap())
                .json(&synthetic_chat(ALIAS, prompt, true));
            let denied = wire(managed, expected, &derived, None).await;
            assert_eq!(
                parse(&denied),
                json!({"error":{"code":code,"message":code}})
            );
            assert_eq!(peer.calls.lock().unwrap().len(), before + 1);
            assert_eq!(status(&f, &session).await["balance_usd"], "1.625");
        }
        let quota = wire(
            chat("quota", false),
            StatusCode::PAYMENT_REQUIRED,
            &derived,
            None,
        )
        .await;
        assert!(quota.contains("insufficient_quota") && !quota.contains(key));
        assert_eq!(status(&f, &session).await["balance_usd"], "1.625");
        let rejected = wire(
            chat("private", false),
            StatusCode::BAD_GATEWAY,
            &derived,
            None,
        )
        .await;
        assert!(rejected.contains("model_unavailable") && !rejected.contains(key));
        let interrupted = wire(
            chat("private", true),
            StatusCode::OK,
            &derived,
            Some(&peer.release),
        )
        .await;
        assert!(
            interrupted.contains("completion_failed")
                && !interrupted.contains("[DONE]")
                && !interrupted.contains(key)
        );

        let remove = http
            .post(format!("{base}/external-keys"))
            .bearer_auth(&session)
            .json(&json!({"action":"revoke","id":issued["id"]}));
        assert!(parse(&wire(remove, StatusCode::OK, &derived, None).await)["revoked"] == true);
        assert!(
            parse(&wire(app_keys(), StatusCode::OK, &derived, None).await)["keys"] == json!([])
        );
        for req in [models(), chat("sync", false), chat("live", true)] {
            assert!(
                !wire(req, StatusCode::UNAUTHORIZED, &derived, None)
                    .await
                    .contains(key)
            );
        }
        assert_eq!(
            *peer.calls.lock().unwrap(),
            [false, true, false, true, true, false, false, true]
        );
        // Only this external credential was revoked. Reissue from the Android API,
        // verify the same ledger and revoke from the web portal in the other direction.
        let create_app = http
            .post(format!("{base}/external-keys"))
            .bearer_auth(&session)
            .json(&create_body("new client"));
        let replacement = parse(&wire(create_app, StatusCode::CREATED, &derived, None).await);
        let other = replacement["key"].as_str().unwrap();
        assert!(other != key && replacement["id"] != issued["id"]);
        let fresh = http
            .post(format!("{base}{CHAT}"))
            .bearer_auth(other)
            .json(&synthetic_chat(MODEL, "replacement", false));
        let result = wire(fresh, StatusCode::OK, &derived, None).await;
        assert!(
            !result.contains(other) && !result.contains(key) && parse(&result)["model"] == MODEL
        );
        let revoke_web = http
            .post(format!("{base}{KEYS}"))
            .header(header::ORIGIN, WEB)
            .bearer_auth(&web)
            .json(&json!({"action":"revoke","id":replacement["id"]}));
        assert!(parse(&wire(revoke_web, StatusCode::OK, &derived, None).await)["revoked"] == true);
        for revoked in [key, other] {
            let req = http.get(format!("{base}{MODELS}")).bearer_auth(revoked);
            assert!(
                !wire(req, StatusCode::UNAUTHORIZED, &derived, None)
                    .await
                    .contains(revoked)
            );
        }
        assert_eq!(peer.calls.lock().unwrap().len(), 9);
        assert_eq!(f.native.lock().unwrap().keys, 1);
        // App tickets keep their own admission policy, independent of external calls.
        let mobile = |name: &str, stream| {
            http.post(format!("{base}/v1/chat/completions"))
                .bearer_auth(ticket["ticket"].as_str().unwrap())
                .json(&synthetic_chat(name, "catalog", stream))
        };
        let denied = mobile("go-unknown", false).send().await.unwrap();
        assert_eq!(denied.status(), StatusCode::BAD_REQUEST);
        let new_chat = wire(
            mobile("go-gpt-example", false),
            StatusCode::OK,
            &derived,
            None,
        )
        .await;
        assert_eq!(parse(&new_chat)["model"], "go-gpt-example");
        assert_eq!(parse(&new_chat)["usage"]["prompt_tokens"], 5073);
        let streamed = wire(
            mobile("go-gpt-example", true),
            StatusCode::OK,
            &derived,
            Some(&peer.release),
        )
        .await;
        assert!(streamed.contains("go-gpt-example") && streamed.ends_with("data: [DONE]\n\n"));
        assert_eq!(peer.calls.lock().unwrap().len(), 11);
        let fresh = parse(&wire(issue(), StatusCode::CREATED, &derived, None).await);
        let fresh_key = fresh["key"].as_str().unwrap();
        let external = |model: &str, text: &str, stream| {
            http.post(format!("{base}{CHAT}"))
                .bearer_auth(fresh_key)
                .json(&synthetic_chat(model, text, stream))
        };
        let catalog_reply = wire(
            external("go-gpt-example", "catalog", false),
            StatusCode::OK,
            &derived,
            None,
        )
        .await;
        assert_eq!(parse(&catalog_reply)["model"], "go-gpt-example");
        assert_eq!(parse(&catalog_reply)["usage"]["prompt_tokens"], 5073);
        let catalog_stream = wire(
            external("go-gpt-example", "catalog", true),
            StatusCode::OK,
            &derived,
            Some(&peer.release),
        )
        .await;
        assert!(
            catalog_stream.contains("go-gpt-example")
                && catalog_stream.ends_with("data: [DONE]\n\n")
        );
        f.native.lock().unwrap().users[0].balance = 4.0;
        let mut pending = tokio::task::JoinSet::new();
        for _ in 0..16 {
            let req = external(ALIAS, "parallel", false);
            pending.spawn(async move {
                let reply = req.send().await.unwrap();
                assert_eq!(reply.status(), StatusCode::OK);
                assert_eq!(reply.json::<Value>().await.unwrap()["model"], ALIAS);
            });
        }
        while let Some(done) = pending.join_next().await {
            done.unwrap();
        }
        assert_eq!(peer.calls.lock().unwrap().len(), 29);
        assert_eq!(f.native.lock().unwrap().users[0].balance, 2.0);
        assert_eq!(f.native.lock().unwrap().keys, 1);
        for path in ["responses", "messages"] {
            let responses = path == "responses";
            let post = || http.post(format!("{base}/external/{path}"));
            let send = |token: &str, stream| {
                if responses {
                    post()
                        .bearer_auth(token)
                        .json(&json!({"model":MODEL,"input":"sync","stream":stream,"store":false}))
                } else {
                    post().header("x-api-key",token).json(&json!({"model":MODEL,"messages":[{"role":"user","content":"sync"}],"stream":stream,"max_tokens":64}))
                }
            };
            wire(send(key, false), StatusCode::UNAUTHORIZED, &derived, None).await;
            wire(
                post()
                    .bearer_auth(fresh_key)
                    .header("x-api-key", fresh_key)
                    .json(&json!({})),
                StatusCode::UNAUTHORIZED,
                &derived,
                None,
            )
            .await;
            let unsupported = if responses {
                json!({"model":MODEL,"input":"sync","tools":[{"type":"web_search"}]})
            } else {
                json!({"model":MODEL,"messages":[{"role":"user","content":"sync"}],"max_tokens":64,"tools":[{"type":"web_search_20250305","name":"web_search"}]})
            };
            wire(
                post().bearer_auth(fresh_key).json(&unsupported),
                StatusCode::BAD_REQUEST,
                &derived,
                None,
            )
            .await;
            let sync = wire(send(fresh_key, false), StatusCode::OK, &derived, None).await;
            let parsed = parse(&sync);
            assert_eq!(parsed["model"], MODEL);
            assert_eq!(parsed["usage"]["output_tokens"], 5);
            let terminal = if responses {
                assert_eq!(parsed["output"][0]["content"][0]["text"], "同步成功");
                assert_eq!(parsed["status"], "completed");
                "event: response.completed\n"
            } else {
                assert_eq!(parsed["content"][0]["text"], "同步成功");
                assert_eq!(parsed["stop_reason"], "end_turn");
                "event: message_stop\n"
            };
            let live = wire(
                send(fresh_key, true),
                StatusCode::OK,
                &derived,
                Some(&peer.release),
            )
            .await;
            assert_eq!(live.matches(terminal).count(), 1);
            assert!(live.contains("成功") && !live.contains("[DONE]"));
            assert!(!live.contains(fresh_key) && !sync.contains(fresh_key));
        }
        assert_eq!(peer.calls.lock().unwrap().len(), 33);
        assert_eq!(f.native.lock().unwrap().users[0].balance, 1.5);
        assert_eq!(f.native.lock().unwrap().keys, 1);
        app_task.abort();
        native_task.abort();
        drop(guard);
    }
}

#[tokio::test]
async fn oversized_chat_is_a_static_413_before_auth_or_inference() {
    let f = fixture(0).await;
    for path in [
        "/v1/chat/completions",
        "/external/chat/completions",
        "/external/responses",
        "/external/messages",
    ] {
        let req = Request::post(format!("{ROOT}{path}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from("x".repeat(super::proxy::MAX_BODY_BYTES + 1)))
            .unwrap();
        let response = f.app.clone().oneshot(req).await.unwrap();
        assert_eq!(response.status(), StatusCode::PAYLOAD_TOO_LARGE);
        let data = to_bytes(response.into_body(), 512).await.unwrap();
        let json: Value = serde_json::from_slice(&data).unwrap();
        let kind = if path == "/external/messages" {
            "type"
        } else {
            "code"
        };
        assert_eq!(json["error"][kind], "request_too_large");
    }
    assert_eq!(f.native.lock().unwrap().usage_calls, 0);
}
