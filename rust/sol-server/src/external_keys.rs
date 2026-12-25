// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! Public, revocable inference-only credentials. Neither a phone login nor a
//! native billing key may be used here. All amounts remain in Sub2.
use super::*;
use axum::http::header;
use rusqlite::TransactionBehavior;
use std::os::unix::fs::MetadataExt;

const MODEL: &str = "deepseek-v4.1-flash";
const LIMIT: i64 = 5;
const PREFIX: &str = "sk-go-";
const DOMAIN: &str = "inference-external-v1";
const BASE: &str = "https://api.solnext.app/v1";

pub(super) fn init(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch("
        CREATE TABLE IF NOT EXISTS model_external_keys (
          id TEXT PRIMARY KEY NOT NULL,
          digest TEXT UNIQUE,
          uid TEXT NOT NULL, subject TEXT NOT NULL, sub2_user INTEGER NOT NULL CHECK(sub2_user>0),
          label TEXT NOT NULL, suffix TEXT NOT NULL, request_id TEXT NOT NULL,
          created_at_ms INTEGER NOT NULL, revoked_at_ms INTEGER,
          UNIQUE(subject, request_id),
          CHECK ((digest IS NULL) = (revoked_at_ms IS NOT NULL))
        );
        CREATE INDEX IF NOT EXISTS model_external_active ON model_external_keys(subject,revoked_at_ms);
        CREATE TRIGGER IF NOT EXISTS model_external_delete BEFORE DELETE ON users BEGIN
            DELETE FROM model_external_keys WHERE uid=OLD.uid;
        END;
        CREATE TRIGGER IF NOT EXISTS model_external_unbind BEFORE DELETE ON model_bindings BEGIN
            DELETE FROM model_external_keys WHERE subject=OLD.subject;
        END;
        CREATE TRIGGER IF NOT EXISTS model_external_rebind BEFORE UPDATE OF sub2_user,subject ON model_bindings
          WHEN NEW.subject<>OLD.subject OR NEW.sub2_user<>OLD.sub2_user BEGIN
            DELETE FROM model_external_keys WHERE subject=OLD.subject;
        END;")
}
fn hex_id(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

// A single successfully completed ledger export is the proof of freshness.
// Changes to an individual .state file alone cannot unlock external use.
fn paid(dir: Option<&FsPath>, user: i64) -> bool {
    fn read(dir: &FsPath, user: i64) -> Option<bool> {
        use std::io::Read;
        if CreditState::read(dir, user)? != CreditState::Paid {
            return Some(false);
        }
        let path = dir.join("paid.snapshot");
        let meta = path.symlink_metadata().ok()?;
        if !meta.is_file() || meta.mode() & 0o022 != 0 || meta.len() > 4 * 1024 * 1024 {
            return None;
        }
        let stream = std::fs::File::open(path).ok()?;
        let opened = stream.metadata().ok()?;
        if meta.dev() != opened.dev()
            || meta.ino() != opened.ino()
            || opened.mode() & 0o022 != 0
            || opened.modified().ok()?.elapsed().ok()? > Duration::from_secs(60)
        {
            return None;
        }
        let mut list = String::new();
        stream.take(meta.len() + 1).read_to_string(&mut list).ok()?;
        if list.len() as u64 != meta.len() || !list.ends_with('\n') {
            return Some(false);
        }
        let mut found = false;
        for value in list.lines() {
            let id = value.parse::<i64>().ok()?;
            if id <= 0 || !value.bytes().all(|b| b.is_ascii_digit()) || value.starts_with('0') {
                return None;
            }
            found |= id == user;
        }
        Some(found)
    }
    dir.and_then(|d| read(d, user)).unwrap_or(false)
}
#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "lowercase", deny_unknown_fields)]
enum Change {
    Create { name: String, request_id: String },
    Revoke { id: String },
}
fn valid_name(s: &str) -> bool {
    (1..=32).contains(&s.trim().chars().count()) && !s.chars().any(|c| c.is_control() ||
        matches!(c,'\u{200b}'..='\u{200f}'|'\u{2028}'..='\u{202e}'|'\u{2066}'..='\u{2069}'|'\u{feff}'))
        && !s.trim().starts_with(PREFIX)
}
fn conflict() -> ApiError {
    error(StatusCode::CONFLICT, "key_conflict")
}
fn api_error(code: StatusCode, kind: &str, msg: &str) -> ApiError {
    (
        code,
        Json(json!({"error":{"type":kind,"code":kind,"message":msg,"param":null}})),
    )
}
fn invalid_key() -> ApiError {
    api_error(
        StatusCode::UNAUTHORIZED,
        "invalid_api_key",
        "Use a valid codex go API key.",
    )
}
fn require_current(c: &Connection, id: &Identity, cfg: &Service, ttl: i64) -> ApiResult<()> {
    let now = identity(c, &id.session, cfg.since, ttl)?;
    if now.subject != id.subject || now.uid != id.uid || now.bound != id.bound {
        return Err(auth_error());
    }
    cfg.check_preview(&id.uid)
}

pub(super) async fn app(
    State(s): State<AppState>,
    method: Method,
    OriginalUri(uri): OriginalUri,
    h: HeaderMap,
    body: Bytes,
) -> ApiResult<Response> {
    if uri.query().is_some() || h.contains_key(header::ORIGIN) {
        return Err(denied());
    }
    let id = signed_in(&s, &h).await?;
    manage(&s, id, method, h, body).await
}
pub(super) async fn manage(
    s: &AppState,
    id: Identity,
    method: Method,
    h: HeaderMap,
    body: Bytes,
) -> ApiResult<Response> {
    let cfg = enabled(s)?;
    let user = id.bound.ok_or_else(denied)?;
    if h.get_all(header::AUTHORIZATION).iter().count() != 1 || body.len() > 2048 {
        return Err(invalid());
    }
    let change = if method == Method::POST {
        if !h
            .get(header::CONTENT_TYPE)
            .and_then(|k| k.to_str().ok())
            .is_some_and(|v| {
                v.split(';')
                    .next()
                    .unwrap_or("")
                    .trim()
                    .eq_ignore_ascii_case("application/json")
            })
        {
            return Err(invalid());
        }
        let op = serde_json::from_slice::<Change>(&body).map_err(|_| invalid())?;
        match &op {
            Change::Create { name, request_id } if valid_name(name) && hex_id(request_id, 32) => (),
            Change::Revoke { id } if hex_id(id, 32) => (),
            _ => return Err(invalid()),
        }
        throttle(s, &id.uid, "external_key_change", 16., 0.15)?;
        Some(op)
    } else if method == Method::GET && body.is_empty() {
        throttle(s, &id.uid, "external_key_list", 24., 1.)?;
        None
    } else {
        return Err(invalid());
    };
    let ttl = s.config.session_ttl_ms;
    blocking(s.db.clone(),move |c|{
        let eligible=paid(cfg.credit_state_dir.as_deref(),user);
        let mode=if change.is_some(){TransactionBehavior::Immediate}else{TransactionBehavior::Deferred};
        let tx=c.transaction_with_behavior(mode).map_err(|_|internal())?;
        require_current(&tx,&id,&cfg,ttl)?;
        let active=params![id.subject,user];
        let result=match change{
            None=>{
                let mut stmt=tx.prepare("SELECT id,label,suffix,created_at_ms FROM model_external_keys
                   WHERE subject=?1 AND sub2_user=?2 AND revoked_at_ms IS NULL ORDER BY created_at_ms DESC,id").map_err(|_|internal())?;
                let keys=stmt.query_map(active,|r| Ok(json!({"id":r.get::<_,String>(0)?,
                        "name":r.get::<_,String>(1)?,"suffix":r.get::<_,String>(2)?,
                        "created_at_ms":r.get::<_,i64>(3)?})))
                    .map_err(|_|internal())?.collect::<rusqlite::Result<Vec<_>>>().map_err(|_|internal())?;
                Json(json!({"eligible":eligible,"keys":keys,"limit":LIMIT,"base_url":BASE,"model":MODEL})).into_response()
            }
            Some(Change::Create{name,request_id})=>{
                if !eligible{return Err(denied())}
                let used:i64=tx.query_row("SELECT COUNT(*) FROM model_external_keys WHERE subject=?1 AND sub2_user=?2 AND revoked_at_ms IS NULL",active,|r|r.get(0)).map_err(|_|internal())?;
                if used>=LIMIT {return Err(conflict())}
                let name=name.trim();
                let mut raw=Zeroizing::new(String::from(PREFIX));
                raw.push_str(&Zeroizing::new(random_token()?));
                let key_id=uuid::Uuid::new_v4().simple().to_string();
                let digest=cfg.derive(DOMAIN,&raw);
                let suffix=&raw[raw.len()-6..];
                let now=db::now_ms();
                let n=tx.execute("INSERT INTO model_external_keys(id,digest,uid,subject,sub2_user,label,suffix,request_id,created_at_ms)
                    VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9) ON CONFLICT(subject,request_id) DO NOTHING",
                    params![key_id,digest.as_str(),id.uid,id.subject,user,name,suffix,request_id,now]).map_err(|_|internal())?;
                if n!=1 {return Err(conflict())}
                (StatusCode::CREATED,Json(json!({"id":key_id,"name":name,"suffix":suffix,"created_at_ms":now,"key":raw.as_str()}))).into_response()
            }
            Some(Change::Revoke{id:key_id})=>{
                let n=tx.execute("UPDATE model_external_keys SET digest=NULL,label='',suffix='',revoked_at_ms=?1
                     WHERE id=?2 AND subject=?3 AND sub2_user=?4 AND revoked_at_ms IS NULL",
                     params![db::now_ms(),key_id,id.subject,user]).map_err(|_|internal())?;
                if n!=1 {return Err(error(StatusCode::NOT_FOUND,"key_not_found"))}
                Json(json!({"revoked":true})).into_response()
            }
        };
        tx.commit().map_err(|_|internal())?;
        Ok(result)
    }).await
}

async fn authenticate(s: &AppState, h: &HeaderMap) -> ApiResult<Zeroizing<String>> {
    let cfg = enabled(s)?;
    if h.get_all(header::AUTHORIZATION).iter().count() != 1 {
        return Err(invalid_key());
    }
    let token = Zeroizing::new(auth::extract_bearer_token(h).ok_or_else(invalid_key)?);
    if !token.strip_prefix(PREFIX).is_some_and(|v| hex_id(v, 64)) {
        return Err(invalid_key());
    }
    let digest = cfg.derive(DOMAIN, &token);
    let identity_cfg = cfg.clone();
    let (uid, subject) = blocking(s.db.clone(), move |c| {
        let row = c
            .query_row(
                "SELECT k.uid,k.subject,k.sub2_user,u.created_at_ms,coalesce(e.gen,'')
          FROM model_external_keys k JOIN users u ON k.uid=u.uid
          JOIN model_bindings b ON k.subject=b.subject AND k.sub2_user=b.sub2_user
          LEFT JOIN model_identity_epochs e ON e.uid=k.uid
          WHERE k.digest=?1 AND k.revoked_at_ms IS NULL",
                [digest.as_str()],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, i64>(2)?,
                        r.get::<_, i64>(3)?,
                        r.get::<_, String>(4)?,
                    ))
                },
            )
            .optional()
            .map_err(|_| internal())?
            .ok_or_else(invalid_key)?;
        let (uid, subject, user, created, generation) = row;
        if subject != auth::sha256_hex(&format!("sub2-v1|{uid}|{created}|{generation}")) {
            return Err(invalid_key());
        }
        identity_cfg.check_preview(&uid)?;
        if !paid(identity_cfg.credit_state_dir.as_deref(), user) {
            return Err(api_error(
                StatusCode::FORBIDDEN,
                "paid_account_required",
                "A verified top-up is required. Check the account in codex go.",
            ));
        }
        Ok((uid, subject))
    })
    .await?;
    throttle(s, &uid, "model_run", 12., 2.)?;
    Ok(cfg.inference_key(&subject))
}
fn catalog_entry() -> Value {
    json!({"id":MODEL,"object":"model","created":1797206400,"owned_by":"codex-go"})
}
pub(super) async fn models(
    State(s): State<AppState>,
    OriginalUri(uri): OriginalUri,
    h: HeaderMap,
) -> ApiResult<Json<Value>> {
    if uri.query().is_some() {
        return Err(invalid());
    }
    let _ = authenticate(&s, &h).await?;
    if uri.path().ends_with("/models") {
        Ok(Json(json!({"object":"list","data":[catalog_entry()]})))
    } else {
        Ok(Json(catalog_entry()))
    }
}
fn request_too_large() -> ApiError {
    api_error(
        StatusCode::PAYLOAD_TOO_LARGE,
        "request_too_large",
        "Reduce the input size.",
    )
}
pub(super) async fn chat(
    State(s): State<AppState>,
    OriginalUri(uri): OriginalUri,
    h: HeaderMap,
    body: Result<Bytes, axum::extract::rejection::BytesRejection>,
) -> ApiResult<Response> {
    let body = body.map_err(|e| {
        if e.status() == StatusCode::PAYLOAD_TOO_LARGE {
            request_too_large()
        } else {
            invalid()
        }
    })?;
    if uri.query().is_some() {
        return Err(invalid());
    }
    let key = authenticate(&s, &h).await?;
    let cfg = enabled(&s)?;
    let bad = || {
        api_error(
            StatusCode::BAD_REQUEST,
            "invalid_request_error",
            "Select deepseek-v4.1-flash and send a valid Chat Completions request.",
        )
    };
    let mut data: Value = serde_json::from_slice(&body).map_err(|_| bad())?;
    if let Some(fields) = data.as_object_mut() {
        fields.retain(|_, v| !v.is_null());
        if fields
            .get("tools")
            .is_some_and(|v| v.as_array().is_some_and(|arr| arr.is_empty()))
        {
            fields.remove("tools");
        }
        if fields.get("store") == Some(&Value::Bool(false)) {
            fields.remove("store");
        }
    }
    let prepared = proxy::prepare(data, MODEL, cfg.limit).map_err(|e| {
        if e.status == StatusCode::PAYLOAD_TOO_LARGE {
            request_too_large()
        } else {
            bad()
        }
    })?;
    inference(prepared, &key)
        .await
        .map_err(|(status, Json(details))| {
            let (kind, message) = match status.as_u16() {
                413 => return request_too_large(),
                504 => ("completion_timeout", "The model request timed out."),
                502 if details["error"]["code"] == "completion_truncated" => (
                    "completion_truncated",
                    "The model response ended unexpectedly.",
                ),
                402 => (
                    "insufficient_quota",
                    "Check your available credit in codex go.",
                ),
                429 => (
                    "rate_limit_exceeded",
                    "Too many requests. Please wait before retrying.",
                ),
                400 => (
                    "invalid_request_error",
                    "Unsupported Chat Completions request.",
                ),
                _ => (
                    "model_unavailable",
                    "The model did not return a usable response.",
                ),
            };
            api_error(status, kind, message)
        })
}
