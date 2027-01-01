//! Identity adapter for an operator-owned Sub2API instance. No local wallet,
//! tariffs, orders or payment state. Only Sub2 can grant or charge credit.
use crate::{
    AppState, auth,
    db::{self, DbPool},
    model_proxy as proxy,
};
use axum::{
    Json, Router,
    body::Bytes,
    extract::{DefaultBodyLimit, OriginalUri, Path, State},
    http::{HeaderMap, Method, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use hmac::{Hmac, Mac};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    env,
    path::{Path as FsPath, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use zeroize::Zeroizing;

#[path = "managed_catalog.rs"]
mod catalog;
#[path = "dot.rs"]
mod dot;
#[path = "external_keys.rs"]
mod external_keys;
#[path = "managed_media.rs"]
mod media;
type ApiError = (StatusCode, Json<Value>);
type ApiResult<T> = Result<T, ApiError>;
const ALIAS: &str = "go-assistant";
const INTERNAL_MODEL: &str = "go-flash-1214";
const PRIVATE: &str = "http://127.0.0.1:19465";
const SITE: &str = "https://api.solnext.app";
const TICKET_MS: i64 = 300_000;
const WEB_MS: i64 = 15 * 60_000;
fn error(code: StatusCode, message: &'static str) -> ApiError {
    (
        code,
        Json(json!({"error":{"code":message,"message":message}})),
    )
}
fn internal() -> ApiError {
    error(StatusCode::SERVICE_UNAVAILABLE, "service_unavailable")
}
fn invalid() -> ApiError {
    error(StatusCode::BAD_REQUEST, "invalid_request")
}
fn denied() -> ApiError {
    error(StatusCode::FORBIDDEN, "unavailable")
}
fn auth_error() -> ApiError {
    auth::unauthorized_json()
}
fn secure(s: &str) -> bool {
    !s.is_empty() && s.len() <= 8192 && s.bytes().all(|b| b.is_ascii_graphic())
}
fn random_token() -> ApiResult<String> {
    let mut b = [0u8; 32];
    getrandom::getrandom(&mut b).map_err(|_| internal())?;
    Ok(hex::encode(b))
}
fn config_secret(name: &str) -> Option<Zeroizing<String>> {
    use std::os::unix::fs::PermissionsExt;
    let p = std::path::PathBuf::from(env::var(name).ok()?);
    let meta = p.symlink_metadata().ok()?;
    if !p.is_absolute()
        || !meta.is_file()
        || meta.len() > 8192
        || meta.permissions().mode() & 0o037 != 0
    {
        return None;
    }
    let raw = Zeroizing::new(std::fs::read_to_string(p).ok()?);
    let value = Zeroizing::new(raw.trim().to_string());
    (value.len() >= 32 && secure(&value)).then_some(value)
}

// A read-only payment instruction. The app and browser have no balance
// mutation endpoint. The operator verifies actual deposits inside Alipay.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Manual {
    alipay: String,
    image: String,
}
impl Manual {
    fn verified(&self) -> bool {
        let Some(code) = self.alipay.strip_prefix("https://qr.alipay.com/") else {
            return false;
        };
        (12..=100).contains(&code.len())
            && code
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
            && self.image.starts_with("iVBORw0KGgo")
            && (1000..=700000).contains(&self.image.len())
            && self
                .image
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/' | b'='))
    }
    fn load(path: std::path::PathBuf) -> Option<Self> {
        if !path.is_absolute() {
            return None;
        }
        let meta = path.symlink_metadata().ok()?;
        if !meta.is_file() || meta.len() > 750000 {
            return None;
        }
        let details: Self = serde_json::from_slice(&std::fs::read(path).ok()?).ok()?;
        details.verified().then_some(details)
    }
}
struct Web {
    jwt: Zeroizing<String>,
    uid: String,
    session: String,
    subject: String,
    expires: i64,
}

// A read-only projection of Sub2's ledger. Do not infer a successful grant
// from a signup date or a positive balance. A stale 'regular' marker may
// predate a promotion, so only confirmed payments permit numeric balances.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
enum CreditState {
    #[default]
    Unknown,
    Trial,
    Regular,
    Paid,
}
impl CreditState {
    fn read(dir: &FsPath, user: i64) -> Option<Self> {
        use std::io::Read;
        use std::os::unix::fs::MetadataExt;
        if !dir.is_absolute() || user <= 0 {
            return None;
        }
        let parent = dir.symlink_metadata().ok()?;
        if !parent.is_dir() || parent.mode() & 0o022 != 0 {
            return None;
        }
        let path = dir.join(format!("{user}.state"));
        let file = path.symlink_metadata().ok()?;
        if !file.is_file() || file.mode() & 0o022 != 0 || file.len() > 8 {
            return None;
        }
        let input = std::fs::File::open(path).ok()?;
        let current = input.metadata().ok()?;
        if file.dev() != current.dev() || file.ino() != current.ino() || current.mode() & 0o022 != 0
        {
            return None;
        }
        let mut raw = String::new();
        input.take(9).read_to_string(&mut raw).ok()?;
        match raw.strip_suffix('\n').unwrap_or(&raw) {
            "paid" => Some(Self::Paid),
            "trial" => Some(Self::Trial),
            "regular" => Some(Self::Regular),
            _ => None,
        }
    }
    fn annotate(self, out: &mut Value, balance: &Value) {
        out["trial_only"] = json!(self == Self::Trial);
        out["hide_balance"] = json!(self != Self::Paid);
        out["credit_available"] = json!(balance.as_f64().is_some_and(|n| n > 0.0));
    }
}
pub(super) struct Service {
    catalog: catalog::Catalog,
    media: media::Directory,
    origin: String,
    manual: Option<Manual>,
    credit_state_dir: Option<PathBuf>,
    dot: Option<dot::Broker>,
    preview_uids: Option<HashSet<String>>,
    client: reqwest::Client,
    promo: Zeroizing<String>,
    seed: Zeroizing<String>,
    since: i64,
    group: i64,
    limit: u64,
    web: Mutex<HashMap<String, Arc<Web>>>,
    creation: Vec<tokio::sync::Mutex<()>>,
}
struct Identity {
    uid: String,
    session: String,
    subject: String,
    eligible: bool,
    expires: i64,
    bound: Option<i64>,
}
// Inference credentials carry no phone session and cannot activate accounts.
struct BillingAccount {
    subject: String,
    user: i64,
}
#[derive(serde::Serialize)]
struct PublicModel<'a> {
    id: &'a str,
    display_name: &'a str,
    capability: &'a str,
    recommended: bool,
}
enum Access<'a> {
    Public,
    User(&'a str),
}
// Only a missing variable means unrestricted access. A malformed list, including
// an empty entry or invalid encoding, closes the preview for every account.
fn preview_uids(value: Option<std::ffi::OsString>) -> Option<HashSet<String>> {
    let value = value?;
    let mut uids = HashSet::new();
    for field in value.to_str().unwrap_or_default().split(',') {
        let uid = field.trim_matches([' ', '\t']);
        if uid.is_empty()
            || uid.len() > 128
            || !uid
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
        {
            return Some(HashSet::new());
        }
        uids.insert(uid.to_owned());
    }
    Some(uids)
}
impl Service {
    fn check_preview(&self, uid: &str) -> ApiResult<()> {
        if self
            .preview_uids
            .as_ref()
            .is_some_and(|uids| !uids.contains(uid))
        {
            return Err(denied());
        }
        Ok(())
    }
    pub(super) fn from_env() -> Option<Self> {
        if env::var("SOL_MODELS_ENABLED").ok()?.as_str() != "1" || !proxy::redaction_configured() {
            return None;
        }
        let since = env::var("SOL_MODELS_NEW_ACCOUNTS_FROM_MS")
            .ok()?
            .parse()
            .ok()?;
        let group = env::var("SOL_SUB2_GROUP_ID").ok()?.parse().ok()?;
        let promo = config_secret("SOL_SUB2_SIGNUP_CODE_FILE")?;
        let seed = config_secret("SOL_SUB2_IDENTITY_SECRET_FILE")?;
        if since <= 0 || group <= 0 || promo == seed {
            return None;
        }
        let mut service = Self::build(PRIVATE.into(), promo, seed, since, group)?;
        if let Some(path) = env::var_os("SOL_MODELS_CATALOG_FILE") {
            service.catalog = catalog::Catalog::load(path.into())?;
        }
        if let Some(path) = env::var_os("SOL_MODELS_MEDIA_FILE") {
            service.media = media::Directory::load(path.into())?;
        }
        service.dot = config_secret("SOL_DOT_WORKER_FILE").map(dot::Broker::new);
        service.credit_state_dir = env::var_os("SOL_SUB2_CREDIT_STATE_DIR").map(PathBuf::from);
        service.preview_uids = preview_uids(env::var_os("SOL_MODELS_PREVIEW_UIDS"));
        if let Some(path) = env::var_os("SOL_SUB2_MANUAL_DETAILS_FILE") {
            service.manual = Some(Manual::load(path.into())?);
        }
        Some(service)
    }
    fn build(
        origin: String,
        promo: Zeroizing<String>,
        seed: Zeroizing<String>,
        since: i64,
        group: i64,
    ) -> Option<Self> {
        let client = reqwest::Client::builder()
            .no_proxy()
            .referer(false)
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .tcp_nodelay(true)
            .tcp_keepalive(Duration::from_secs(30))
            .connect_timeout(Duration::from_secs(2))
            .timeout(Duration::from_secs(25))
            .pool_max_idle_per_host(64)
            .pool_idle_timeout(Duration::from_secs(120))
            .build()
            .ok()?;
        Some(Self {
            origin,
            catalog: catalog::Catalog::default(),
            media: media::Directory::default(),
            manual: None,
            credit_state_dir: None,
            preview_uids: None,
            dot: None,
            client,
            promo,
            seed,
            since,
            group,
            limit: 65536,
            web: Mutex::default(),
            creation: (0..64).map(|_| tokio::sync::Mutex::new(())).collect(),
        })
    }
    #[cfg(test)]
    fn fixture(origin: String, since: i64) -> Self {
        assert!(origin.starts_with("http://127.0.0.1:"));
        Self::build(
            origin,
            Zeroizing::new("fixture-promo".into()),
            Zeroizing::new("fixture-identity-seed".into()),
            since,
            42,
        )
        .unwrap()
    }
    fn derive(&self, purpose: &str, subject: &str) -> Zeroizing<String> {
        let mut mac =
            Hmac::<sha2::Sha256>::new_from_slice(self.seed.as_bytes()).expect("valid HMAC key");
        mac.update(purpose.as_bytes());
        mac.update(b"\0");
        mac.update(subject.as_bytes());
        Zeroizing::new(hex::encode(mac.finalize().into_bytes()))
    }
    fn email(&self, subject: &str) -> String {
        format!(
            "go-{}@members.solnext.invalid",
            &self.derive("email", subject)[..36]
        )
    }
    fn key(&self, id: &Identity) -> Zeroizing<String> {
        self.inference_key(&id.subject)
    }
    fn inference_key(&self, subject: &str) -> Zeroizing<String> {
        Zeroizing::new(format!("go_{}", self.derive("inference", subject).as_str()))
    }
    async fn native(&self, route: &str, auth: Access<'_>, body: Option<Value>) -> ApiResult<Value> {
        let url = format!("{}{}", self.origin, route);
        let mut r = if let Some(v) = body {
            self.client.post(url).json(&v)
        } else {
            self.client.get(url)
        };
        r = match auth {
            Access::Public => r,
            Access::User(k) => r.bearer_auth(k),
        };
        let mut res = r.send().await.map_err(|_| internal())?;
        if !res.status().is_success() {
            return Err(internal());
        }
        let v = read_json(&mut res).await?;
        if v["code"] != 0 || v["data"].is_null() {
            return Err(internal());
        }
        Ok(v["data"].clone())
    }
    async fn login(
        &self,
        subject: &str,
        bound: Option<i64>,
    ) -> ApiResult<(Zeroizing<String>, Value)> {
        let email = self.email(subject);
        let result = self
            .native(
                "/api/v1/auth/login",
                Access::Public,
                Some(json!({
                    "email":email,"password":self.derive("login",subject).as_str()
                })),
            )
            .await?;
        self.verified(subject, bound, result)
    }
    fn verified(
        &self,
        subject: &str,
        bound: Option<i64>,
        result: Value,
    ) -> ApiResult<(Zeroizing<String>, Value)> {
        let email = self.email(subject);
        let user = &result["user"];
        let uid = user["id"]
            .as_i64()
            .filter(|i| *i > 0)
            .ok_or_else(internal)?;
        if user["role"] != "user"
            || user["email"] != email
            || bound.is_some_and(|expected| expected != uid)
        {
            return Err(denied());
        }
        let jwt = result["access_token"]
            .as_str()
            .filter(|s| secure(s))
            .ok_or_else(internal)?;
        Ok((Zeroizing::new(jwt.to_owned()), user.clone()))
    }
    async fn provision(&self, id: &Identity) -> ApiResult<i64> {
        // Sub2's signup promotion is redeemed inside its native registration flow.
        // Nothing in this process can create an admin session or edit a balance.
        let mut account = json!({"email":self.email(&id.subject),"password":self.derive("login",&id.subject).as_str()});
        if id.eligible {
            account["promo_code"] = json!(self.promo.as_str())
        }
        let registration = self
            .native("/api/v1/auth/register", Access::Public, Some(account))
            .await;
        // If a prior signup completed but the response was lost, recover only
        // by authenticating the same deterministic, private account.
        let (jwt, user) = match registration {
            Ok(auth) => self.verified(&id.subject, id.bound, auth)?,
            Err(_) => self.login(&id.subject, id.bound).await?,
        };
        let key = self.key(id);
        let check = |v: &Value| {
            v["key"] == key.as_str()
                && v["group_id"] == self.group
                && v["id"].as_i64().is_some_and(|i| i > 0)
                && v["status"] == "active"
        };
        let result=self.native("/api/v1/keys",Access::User(&jwt),Some(json!({
            "name":"codex go","custom_key":key.as_str(),"group_id":self.group,"ip_whitelist":["127.0.0.1"]
        }))).await;
        match result {
            Ok(obj) if check(&obj) => (),
            Ok(_) => return Err(denied()),
            Err(_) => {
                let existing = self
                    .native(
                        "/api/v1/keys?page=1&page_size=100",
                        Access::User(&jwt),
                        None,
                    )
                    .await?;
                if !existing["items"]
                    .as_array()
                    .is_some_and(|a| a.iter().any(check))
                {
                    return Err(internal());
                }
            }
        }
        user["id"].as_i64().ok_or_else(internal)
    }
    async fn credit_state(&self, user: Option<i64>) -> CreditState {
        let (Some(dir), Some(user)) = (self.credit_state_dir.clone(), user) else {
            return CreditState::Unknown;
        };
        tokio::task::spawn_blocking(move || CreditState::read(&dir, user))
            .await
            .ok()
            .flatten()
            .unwrap_or_default()
    }
    // Isolate recovery to the balance read. Never replay enrollment, key creation,
    // inference or payment requests. Do not cache a previous user's authorization.
    async fn status_usage(&self, key: &str) -> ApiResult<Value> {
        for attempt in 0..2 {
            let result = self
                .client
                .get(format!("{}/v1/usage", self.origin))
                .bearer_auth(key)
                .timeout(Duration::from_secs(3))
                .send()
                .await;
            let problem = match result {
                Ok(mut response) if response.status() == StatusCode::OK => {
                    let usage = read_json(&mut response).await.inspect_err(|_| {
                        tracing::warn!("model status: unreadable response");
                    })?;
                    if usage["unit"] != "USD"
                        || !matches!(usage["mode"].as_str(), Some("unrestricted" | "unlimited"))
                        || !usage["balance"].is_number()
                        || usage["isValid"] == false
                    {
                        tracing::warn!("model status: invalid usage contract");
                        return Err(internal());
                    }
                    return Ok(usage);
                }
                Ok(response) => {
                    let code = response.status();
                    if code != StatusCode::REQUEST_TIMEOUT && !code.is_server_error() {
                        tracing::warn!(code = code.as_u16(), "model status: read denied");
                        if code == StatusCode::TOO_MANY_REQUESTS {
                            return Err(error(code, "rate_limited"));
                        }
                        return Err(internal());
                    }
                    "busy"
                }
                Err(e) if e.is_timeout() => "timeout",
                Err(_) => "transport",
            };
            if attempt == 0 {
                tokio::time::sleep(Duration::from_millis(140)).await;
            } else {
                tracing::warn!(problem, "model status: read unavailable");
            }
        }
        Err(internal())
    }

    async fn status(&self, id: &Identity) -> ApiResult<Json<Value>> {
        if id.bound.is_none() {
            let mut out =
                json!({"enabled":true,"model":ALIAS,"linked":false,"payment_enabled":false});
            self.catalog.advertise(&mut out);
            self.media.advertise(&mut out);
            CreditState::Unknown.annotate(&mut out, &Value::Null);
            return Ok(Json(out));
        }
        let key = self.key(id);
        let (info, payment, credit) = tokio::join!(
            self.status_usage(&key),
            async {
                self.manual.is_none()
                    && matches!(
                        tokio::time::timeout(Duration::from_secs(2),
                            self.native("/api/v1/settings/public", Access::Public, None)).await,
                        Ok(Ok(settings)) if settings["payment_enabled"] == true
                    )
            },
            self.credit_state(id.bound)
        );
        let info = info?;
        let balance = info["balance"].as_number().ok_or_else(internal)?;
        let mut out = json!({"enabled":true,"model":ALIAS,"linked":true,"payment_enabled":payment,"manual_topup":self.manual.is_some(),"sub2_user_id":id.bound});
        self.catalog.advertise(&mut out);
        self.media.advertise(&mut out);
        credit.annotate(&mut out, &info["balance"]);
        if credit == CreditState::Paid {
            out["balance_usd"] = Value::String(balance.to_string());
        }
        Ok(Json(out))
    }
}
async fn read_json(res: &mut reqwest::Response) -> ApiResult<Value> {
    let mut bytes = Zeroizing::new(Vec::new());
    while let Some(chunk) = res.chunk().await.map_err(|_| internal())? {
        if bytes.len() + chunk.len() > 4 * 1024 * 1024 {
            return Err(internal());
        }
        bytes.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&bytes).map_err(|_| internal())
}

pub(super) fn init(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch("CREATE TABLE IF NOT EXISTS model_bindings(
    subject TEXT PRIMARY KEY NOT NULL,sub2_user INTEGER NOT NULL UNIQUE CHECK(sub2_user>0));
 CREATE TABLE IF NOT EXISTS model_auth_tokens(
    digest TEXT PRIMARY KEY NOT NULL,scope TEXT NOT NULL,uid TEXT NOT NULL,session_hash TEXT NOT NULL,
    expires_at_ms INTEGER NOT NULL);
 CREATE INDEX IF NOT EXISTS model_expiry ON model_auth_tokens(expires_at_ms);
 CREATE TABLE IF NOT EXISTS model_identity_epochs(uid TEXT PRIMARY KEY NOT NULL,gen TEXT NOT NULL);
 CREATE TRIGGER IF NOT EXISTS model_revoke_on_delete BEFORE DELETE ON users BEGIN
    INSERT OR REPLACE INTO model_identity_epochs(uid,gen) VALUES(OLD.uid,lower(hex(randomblob(24))));
    DELETE FROM model_auth_tokens WHERE uid=OLD.uid;
 END;")?;
    external_keys::init(c)
}
pub(super) fn routes() -> Router<AppState> {
    Router::new()
        .route("/status", get(status))
        .route(
            "/external-keys",
            get(external_keys::app).post(external_keys::app),
        )
        .route("/external/models", get(external_keys::models))
        .route("/external/models/{model}", get(external_keys::model))
        .route("/external/chat/completions", post(external_keys::chat))
        .route("/external/responses", post(external_keys::chat))
        .route("/external/messages", post(external_keys::chat))
        .route("/activate", post(activate))
        .route("/portal", post(portal))
        .route("/redeem", post(redeem))
        .route("/web/{*route}", get(web).post(web))
        .route("/ticket", post(ticket))
        .route("/v1/chat/completions", post(chat))
        .layer(DefaultBodyLimit::max(proxy::MAX_BODY_BYTES))
        .merge(media::routes())
        .route(
            "/dot",
            post(dot::app).layer(DefaultBodyLimit::max(128 * 1024)),
        )
        .route("/dot/poll", post(dot::poll))
        .route(
            "/dot/finish",
            post(dot::finish).layer(DefaultBodyLimit::max(2 * 1024 * 1024)),
        )
}
async fn blocking<T: Send + 'static>(
    pool: DbPool,
    work: impl FnOnce(&mut Connection) -> ApiResult<T> + Send + 'static,
) -> ApiResult<T> {
    tokio::task::spawn_blocking(move || {
        let mut db = pool.get().map_err(|_| internal())?;
        work(&mut db)
    })
    .await
    .map_err(|_| internal())?
}
fn enabled(s: &AppState) -> ApiResult<Arc<Service>> {
    s.models.clone().ok_or_else(internal)
}
fn throttle(s: &AppState, uid: &str, scope: &str, cap: f64, rate: f64) -> ApiResult<()> {
    s.rate_limiter
        .check_and_consume(scope, uid, cap, rate)
        .map_err(|_| error(StatusCode::TOO_MANY_REQUESTS, "too_many_requests"))
}
fn identity(c: &Connection, session: &str, since: i64, session_ttl_ms: i64) -> ApiResult<Identity> {
    let now = db::now_ms();
    let (uid, created, generation, expiry, session_created): (String, i64, String, i64, i64) = c
        .query_row(
            "SELECT u.uid,u.created_at_ms,coalesce(e.gen,''),coalesce(s.expires_at_ms,0),s.created_at_ms FROM sessions s
   JOIN users u ON u.uid=s.uid LEFT JOIN model_identity_epochs e ON e.uid=u.uid
   WHERE s.token_hash=?1 AND s.revoked=0",
            [session],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .map_err(|_| auth_error())?;
    // Derived tickets and browser sessions must obey the original login's
    // lifetime even on legacy rows. Use session creation, not account signup.
    let expires = if expiry == 0 {
        session_created.saturating_add(session_ttl_ms)
    } else {
        expiry
    };
    if now >= expires {
        return Err(auth_error());
    }
    let subject = auth::sha256_hex(&format!("sub2-v1|{uid}|{created}|{generation}"));
    let bound = c
        .query_row(
            "SELECT sub2_user FROM model_bindings WHERE subject=?1",
            [&subject],
            |r| r.get(0),
        )
        .optional()
        .map_err(|_| internal())?;
    Ok(Identity {
        uid,
        session: session.to_owned(),
        subject,
        eligible: since <= created && generation.is_empty(),
        expires,
        bound,
    })
}
async fn signed_in(s: &AppState, h: &HeaderMap) -> ApiResult<Identity> {
    let session = auth::require_auth(s, h).await?;
    let cfg = enabled(s)?;
    cfg.check_preview(&session.user.uid)?;
    session_identity(s, session, cfg.since).await
}
async fn session_identity(
    s: &AppState,
    session: auth::AuthenticatedSession,
    since: i64,
) -> ApiResult<Identity> {
    let ttl = s.config.session_ttl_ms;
    blocking(s.db.clone(), move |c| {
        let mut id = identity(c, &session.token_hash, since, ttl)?;
        id.expires = id.expires.min(session.expires_at_ms);
        Ok(id)
    })
    .await
}
async fn status(State(s): State<AppState>, h: HeaderMap) -> ApiResult<Json<Value>> {
    let session = auth::require_auth(&s, &h).await?;
    let Some(cfg) = s
        .models
        .as_ref()
        .filter(|cfg| cfg.check_preview(&session.user.uid).is_ok())
    else {
        let mut out = json!({"enabled":false});
        CreditState::Unknown.annotate(&mut out, &Value::Null);
        return Ok(Json(out));
    };
    let id = session_identity(&s, session, cfg.since).await?;
    throttle(&s, &id.uid, "model_status", 20., 1.)?;
    cfg.status(&id).await
}
async fn activate(State(s): State<AppState>, h: HeaderMap) -> ApiResult<Json<Value>> {
    let cfg = enabled(&s)?;
    let id = signed_in(&s, &h).await?;
    throttle(&s, &id.uid, "model_activate", 5., 0.1)?;
    let _guard = cfg.creation[id.subject.as_bytes()[0] as usize % cfg.creation.len()]
        .lock()
        .await;
    let mut id = signed_in(&s, &h).await?;
    if id.bound.is_none() {
        let user = cfg.provision(&id).await?;
        let (session, subject, since) = (id.session.clone(), id.subject.clone(), cfg.since);
        let ttl = s.config.session_ttl_ms;
        id=blocking(s.db.clone(),move|c|{
       let current=identity(c,&session,since,ttl)?;
       if current.subject!=subject{return Err(auth_error())}
       c.execute("INSERT INTO model_bindings(subject,sub2_user) VALUES (?1,?2) ON CONFLICT(subject) DO NOTHING",params![subject,user]).map_err(|_|internal())?;
       let bound=identity(c,&session,since,ttl)?;
       if bound.bound!=Some(user){return Err(denied())} Ok(bound)
   }).await?;
    }
    cfg.status(&id).await
}
async fn issue(s: &AppState, id: Identity, scope: String, ttl: i64) -> ApiResult<(String, i64)> {
    if id.bound.is_none() {
        return Err(denied());
    }
    let expires = (db::now_ms() + ttl).min(id.expires);
    let token = if scope == "chat" {
        format!("go_mt_{}", random_token()?)
    } else {
        random_token()?
    };
    blocking(s.db.clone(),move|c|{
   let now=db::now_ms();
   if expires<=now{return Err(auth_error())}
   c.execute("DELETE FROM model_auth_tokens WHERE expires_at_ms<=?1",[now]).map_err(|_|internal())?;
   c.execute("INSERT INTO model_auth_tokens(digest,scope,uid,session_hash,expires_at_ms) VALUES (?1,?2,?3,?4,?5)",
        params![auth::sha256_hex(&token),scope,id.uid,id.session,expires]).map_err(|_|internal())?;
   Ok((token,expires))
 }).await
}
async fn resolve(s: &AppState, token: &str, portal: bool) -> ApiResult<(Identity, String)> {
    let digest = auth::sha256_hex(token);
    let cfg = enabled(s)?;
    let since = cfg.since;
    let ttl = s.config.session_ttl_ms;
    blocking(s.db.clone(),move|c|{
   let sql=if portal {
     "DELETE FROM model_auth_tokens WHERE digest=?1 AND scope!='chat' AND expires_at_ms>?2 RETURNING session_hash,scope,uid"
   }else{
     "SELECT session_hash,scope,uid FROM model_auth_tokens WHERE digest=?1 AND scope='chat' AND expires_at_ms>?2"
   };
   let (hash,page,uid):(String,String,String)=c.query_row(sql,params![digest,db::now_ms()],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?))).map_err(|_|auth_error())?;
   let id=identity(c,&hash,since,ttl)?;
   if id.uid!=uid || id.bound.is_none(){return Err(auth_error())}
   cfg.check_preview(&id.uid)?;
   Ok((id,page))
 }).await
}
async fn ticket(State(s): State<AppState>, h: HeaderMap) -> ApiResult<Json<Value>> {
    let id = signed_in(&s, &h).await?;
    throttle(&s, &id.uid, "model_ticket", 12., 0.5)?;
    let (ticket, expiry) = issue(&s, id, "chat".into(), TICKET_MS).await?;
    Ok(Json(
        json!({"model":ALIAS,"ticket":ticket,"expires_at_ms":expiry}),
    ))
}
async fn chat(
    State(s): State<AppState>,
    h: HeaderMap,
    body: Result<Json<Value>, axum::extract::rejection::JsonRejection>,
) -> ApiResult<Response> {
    let Json(body) = body.map_err(|e| {
        if e.status() == StatusCode::PAYLOAD_TOO_LARGE {
            error(e.status(), "request_too_large")
        } else {
            error(e.status(), "invalid_request")
        }
    })?;
    let cfg = enabled(&s)?;
    let token = auth::extract_bearer_token(&h)
        .filter(|s| s.len() == 70 && s.starts_with("go_mt_"))
        .ok_or_else(auth_error)?;
    let (id, _) = resolve(&s, &token, false).await?;
    throttle(&s, &id.uid, "model_run", 12., 2.)?;
    let (request, backend) = prepare_chat(&cfg, body)?;
    let key = cfg.key(&id);
    inference_with_model(request, &key, backend).await
}
fn prepare_chat(cfg: &Service, body: Value) -> ApiResult<(proxy::Prepared, &str)> {
    let (alias, backend) = cfg
        .catalog
        .resolve(body["model"].as_str().ok_or_else(invalid)?)
        .ok_or_else(invalid)?;
    let request = if alias == ALIAS {
        proxy::prepare(body, alias, cfg.limit)
    } else {
        proxy::prepare_catalog(body, alias, cfg.limit)
    }
    .map_err(|e| error(e.status, e.code))?;
    Ok((request, backend))
}
async fn inference_with_model(
    request: proxy::Prepared,
    key: &str,
    backend: &str,
) -> ApiResult<Response> {
    // The same native user key is used for usage and inference. No fallback
    // to shared credentials, conversion to money or second debit at this layer.
    if request.is_stream() {
        let live = proxy::stream(request, proxy::SUB2_LOOPBACK, backend, key)
            .await
            .map_err(|e| error(e.status, e.code))?;
        // Sub2 owns usage recording even when the caller has disconnected.
        drop(live.settlement);
        Ok(live.reply)
    } else {
        let answer = proxy::complete(request, proxy::SUB2_LOOPBACK, backend, key)
            .await
            .map_err(|e| error(e.status, e.code))?;
        Ok(answer.reply)
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Page {
    page: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    code: String,
}
async fn portal(
    State(s): State<AppState>,
    h: HeaderMap,
    Json(page): Json<Page>,
) -> ApiResult<Json<Value>> {
    let id = signed_in(&s, &h).await?;
    let manual = enabled(&s)?.manual.is_some();
    if !matches!(page.page.as_str(), "dashboard" | "usage")
        && !(manual && page.page == "topup")
        && !(!manual && matches!(page.page.as_str(), "purchase" | "orders"))
    {
        return Err(invalid());
    }
    throttle(&s, &id.uid, "model_portal", 8., 0.25)?;
    let (code, _) = issue(&s, id, page.page, 60_000).await?;
    Ok(Json(json!({"url":format!("{SITE}/go/launch#{code}")})))
}
fn user_view(user: &Value, credit: CreditState) -> Value {
    let mut out = json!({});
    for k in [
        "id",
        "role",
        "username",
        "email",
        "status",
        "concurrency",
        "created_at",
        "updated_at",
    ] {
        if let Some(v) = user.get(k) {
            out[k] = v.clone()
        }
    }
    credit.annotate(&mut out, &user["balance"]);
    if credit == CreditState::Paid && user["balance"].is_number() {
        out["balance"] = user["balance"].clone();
    }
    out
}
async fn redeem(
    State(s): State<AppState>,
    h: HeaderMap,
    Json(body): Json<Launch>,
) -> ApiResult<Json<Value>> {
    if h.get("origin").and_then(|o| o.to_str().ok()) != Some(SITE) {
        return Err(denied());
    }
    if body.code.len() != 64 || !body.code.bytes().all(|x| x.is_ascii_hexdigit()) {
        return Err(auth_error());
    }
    let cfg = enabled(&s)?;
    let (id, page) = resolve(&s, &body.code, true).await?;
    let (login, credit) =
        tokio::join!(cfg.login(&id.subject, id.bound), cfg.credit_state(id.bound));
    let (jwt, user) = login?;
    let now = db::now_ms();
    let expires = (now + WEB_MS).min(id.expires);
    if expires <= now {
        return Err(auth_error());
    }
    let token = format!("go_web_{}", random_token()?);
    let mut sessions = cfg.web.lock().map_err(|_| internal())?;
    sessions.retain(|_, v| v.expires > now);
    if sessions.len() >= 8192 {
        return Err(internal());
    }
    sessions.insert(
        auth::sha256_hex(&token),
        Arc::new(Web {
            jwt,
            uid: id.uid,
            session: id.session,
            subject: id.subject,
            expires,
        }),
    );
    Ok(Json(
        json!({"page":page,"token":token,"user":user_view(&user,credit),"expires_at_ms":expires}),
    ))
}

// Only the native user pages are exposed. Never forward a caller-selected URL,
// auth header, account identifier, credentials, or an admin endpoint.
fn permitted(method: &Method, path: &str) -> bool {
    fn number(s: &str) -> bool {
        !s.is_empty() && s.len() <= 19 && s.bytes().all(|b| b.is_ascii_digit())
    }
    if method == Method::GET {
        matches!(
            path,
            "auth/me"
                | "go/manual-details"
                | "go/external-keys"
                | "subscriptions/active"
                | "subscriptions/summary"
                | "announcements"
                | "payment/config"
                | "payment/checkout-info"
                | "payment/plans"
                | "payment/limits"
                | "payment/orders/my"
                | "payment/orders/refund-eligible-providers"
                | "user/platform-quotas"
                | "usage"
                | "usage/stats"
                | "usage/dashboard/stats"
                | "usage/dashboard/trend"
                | "usage/dashboard/models"
                | "usage/dashboard/snapshot-v2"
                | "groups/available"
                | "groups/rates"
                | "keys"
                | "redeem/history"
        ) || path.strip_prefix("payment/orders/").is_some_and(number)
    } else if method == Method::POST {
        matches!(
            path,
            "auth/logout"
                | "go/external-keys"
                | "payment/orders"
                | "payment/orders/verify"
                | "usage/dashboard/api-keys-usage"
        ) || matches!(path.split('/').collect::<Vec<_>>().as_slice(),
         ["payment","orders",n,"cancel"|"refund-request"] | ["announcements",n,"read"] if number(n))
    } else {
        false
    }
}
// A grant may be represented as a redemption, and a redemption note can
// contain free-form amounts. Only expose completed administrator deposits
// once the operator has independently confirmed a payment for this user.
fn deposit_history(data: &Value, user: i64) -> Value {
    let deposits = data
        .as_array()
        .or_else(|| data["items"].as_array())
        .into_iter()
        .flatten()
        .filter(|r| {
            r["type"] == "admin_balance"
                && r["status"] == "used"
                && r["value"].as_f64().is_some_and(|v| v > 0.)
                && ["user_id", "used_by"]
                    .iter()
                    .all(|key| r.get(*key).is_none_or(|id| id.as_i64() == Some(user)))
        })
        .map(|r| {
            json!({"id":r["id"],"type":"admin_balance","status":"used","value":r["value"],
            "created_at":r["created_at"],"used_at":r["used_at"]})
        })
        .collect();
    Value::Array(deposits)
}

// Preserve native per-request charges and spend statistics for the usage table,
// charts and CSV. Remove any account balances or grant records nested in them.
fn redact(value: &mut Value) {
    match value {
        Value::Array(items) => items.iter_mut().for_each(redact),
        Value::Object(obj) => {
            obj.retain(|key, _| {
                let name = key.to_ascii_lowercase();
                ![
                    "balance",
                    "promo",
                    "bonus",
                    "trial",
                    "redeem",
                    "credit",
                    "grant",
                    "recharge",
                    "gift",
                    "redemption",
                    "reward",
                ]
                .iter()
                .any(|part| name.contains(*part))
                    && !key.starts_with("upstream")
                    && !matches!(
                        key.as_str(),
                        "ip_address"
                            | "account_id"
                            | "account"
                            | "account_name"
                            | "user_agent"
                            | "provider_credentials"
                            | "api_key_value"
                            | "base_url"
                            | "key"
                            | "credentials"
                            | "access_token"
                            | "refresh_token"
                            | "headers"
                            | "request_headers"
                            | "response_headers"
                            | "api_key_secret"
                            | "api_key_hash"
                            | "channel_id"
                            | "channel_name"
                            | "endpoint"
                            | "user_id_internal"
                            | "account_rate_multiplier"
                            | "upstream_rate_multiplier"
                            | "account_cost"
                            | "error_body"
                    )
            });
            if obj.get("api_key").is_some_and(|v| v.is_string()) {
                obj.remove("api_key");
            }
            for v in obj.values_mut() {
                redact(v)
            }
        }
        _ => (),
    }
}
async fn web(
    State(s): State<AppState>,
    Path(route): Path<String>,
    method: Method,
    OriginalUri(uri): OriginalUri,
    h: HeaderMap,
    body: Bytes,
) -> ApiResult<Response> {
    let cfg = enabled(&s)?;
    let token = auth::extract_bearer_token(&h)
        .filter(|s| s.len() == 71 && s.starts_with("go_web_"))
        .ok_or_else(auth_error)?;
    if !permitted(&method, &route) || uri.path().contains('%') {
        return Err(denied());
    }
    if method == Method::POST && h.get("origin").and_then(|v| v.to_str().ok()) != Some(SITE) {
        return Err(denied());
    }
    let digest = auth::sha256_hex(&token);
    let web = {
        let mut sessions = cfg.web.lock().map_err(|_| internal())?;
        let active = sessions
            .get(&digest)
            .filter(|v| v.expires > db::now_ms())
            .cloned();
        if cfg.preview_uids.is_some() {
            cfg.check_preview(&active.as_ref().ok_or_else(auth_error)?.uid)?;
        }
        if route == "auth/logout" {
            sessions.remove(&digest);
            return Ok(Json(json!({"code":0,"data":{}})).into_response());
        }
        active.ok_or_else(auth_error)?
    };
    let (session, since) = (web.session.clone(), cfg.since);
    let ttl = s.config.session_ttl_ms;
    let id = blocking(s.db.clone(), move |c| identity(c, &session, since, ttl)).await?;
    if id.uid != web.uid || id.subject != web.subject || id.bound.is_none() {
        return Err(auth_error());
    }
    throttle(&s, &id.uid, "model_page", 90., 6.)?;
    if route == "go/external-keys" {
        if uri.query().is_some() {
            return Err(invalid());
        }
        return external_keys::manage(&s, id, method, h, body).await;
    }
    if route == "go/manual-details" {
        let m = cfg.manual.as_ref().ok_or_else(denied)?;
        let user = cfg
            .native("/api/v1/auth/me", Access::User(&web.jwt), None)
            .await?;
        if user["role"] != "user" || user["id"].as_i64() != id.bound || user["status"] != "active" {
            return Err(denied());
        }
        return Ok(
            Json(json!({"sub2_user_id":id.bound,"alipay":m.alipay,"image":m.image}))
                .into_response(),
        );
    }
    if cfg.manual.is_some() && route.starts_with("payment/") {
        return Err(denied());
    }
    let credit = if matches!(route.as_str(), "auth/me" | "redeem/history") {
        cfg.credit_state(id.bound).await
    } else {
        CreditState::Unknown
    };
    if route == "redeem/history" && credit != CreditState::Paid {
        return Ok(Json(json!({"code":0,"data":[]})).into_response());
    }
    let mut url = format!("{}/api/v1/{}", cfg.origin, route);
    if let Some(query) = uri.query() {
        if query.len() > 4096 {
            return Err(invalid());
        }
        url.push('?');
        url.push_str(query)
    }
    let mut r = cfg
        .client
        .request(method.clone(), url)
        .bearer_auth(web.jwt.as_str())
        .header("origin", SITE)
        .header("referer", format!("{SITE}/purchase"))
        .header("x-forwarded-proto", "https")
        .header("x-forwarded-host", "api.solnext.app")
        .header("host", "api.solnext.app");
    for name in ["user-agent", "accept-language", "idempotency-key"] {
        if let Some(v) = h.get(name) {
            r = r.header(name, v)
        }
    }
    if method == Method::POST && !body.is_empty() {
        let value: Value = serde_json::from_slice(&body).map_err(|_| invalid())?;
        if !value.is_object() {
            return Err(invalid());
        }
        r = r.json(&value)
    }
    let mut res = r.send().await.map_err(|_| internal())?;
    let code = res.status();
    if !code.is_success() {
        let status = if code.is_client_error() {
            code
        } else {
            StatusCode::BAD_GATEWAY
        };
        return Ok((
            status,
            Json(json!({"code":status.as_u16(),"message":"Request unavailable"})),
        )
            .into_response());
    }
    let mut result = read_json(&mut res).await?;
    if result["code"] != 0 {
        return Err(internal());
    }
    if route == "auth/me" {
        if result["data"]["id"].as_i64() != id.bound || result["data"]["role"] != "user" {
            return Err(denied());
        }
        return Ok(
            Json(json!({"code":0,"data":user_view(&result["data"],credit)})).into_response(),
        );
    }
    if route == "redeem/history" {
        return Ok(Json(json!({"code":0,"data":deposit_history(&result["data"],id.bound.ok_or_else(auth_error)?)})).into_response());
    }
    if route == "usage" || route.starts_with("usage/") {
        let usage = result["data"].take();
        result = json!({"code":0,"data":usage});
    }
    if route == "keys" {
        if let Some(items) = result["data"]["items"].as_array_mut() {
            for k in items {
                *k = json!({"id":k["id"],"name":k["name"],"status":k["status"],"group_id":k["group_id"]});
            }
        }
    }
    // Payment fields including the payment URL and provider resume token are
    // native Sub2 payloads and must be delivered intact.
    if !route.starts_with("payment/") {
        redact(&mut result)
    }
    Ok((code, Json(result)).into_response())
}

#[cfg(test)]
#[path = "model_service_tests.rs"]
mod tests;
