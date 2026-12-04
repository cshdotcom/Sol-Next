//! Open Plugin Plaza & Global Social Square API handlers.
//!
//! Security invariants:
//! - ALL write endpoints require an active, non-revoked, non-expired Bearer session.
//! - `author_uid`, `owner_uid`, `follower_uid`, `reporter_uid` are ALWAYS derived from the verified session.
//! - `POST /v1/plugins/submit` validates via `PluginManifestDto::validate_submission()`, validates URLs
//!   against SSRF (`sol_safety::validate_outbound_url`), forces `verified = 0`, and returns `403 Forbidden`
//!   if an existing plugin belongs to a different `owner_uid` or has `owner_uid == ''` (official/verified).
//! - `GET /v1/social/feed` strictly filters `COALESCE(parent_post_id, '') = ''` so replies never leak into
//!   the main timeline.

use crate::AppState;
use crate::auth::{internal_error_json, optional_auth, require_auth};
use crate::db::now_ms;
use crate::rate_limit::{MaybeConnectInfo, extract_client_ip};
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use rusqlite::{OptionalExtension, TransactionBehavior, params, types::Value as SqlValue};
use serde::Deserialize;
use serde_json::{Value, json};
use sol_proto::{
    BumpFriendReq, CreatePostReq, EmbeddedPluginCardDto, FollowReq, PluginManifestDto,
    PluginQuickActionDto, ReportReq, SocialPostDto,
};
use std::collections::HashSet;
use std::net::SocketAddr;
use uuid::Uuid;

const MAX_PLUGIN_URL_LEN: usize = 240;

fn row_to_plugin(r: &rusqlite::Row<'_>) -> Result<PluginManifestDto, rusqlite::Error> {
    let permissions_raw = r
        .get::<_, Option<String>>("permissions_json")?
        .unwrap_or_default();
    let slash_raw = r
        .get::<_, Option<String>>("slash_commands_json")?
        .unwrap_or_default();
    let quick_raw = r
        .get::<_, Option<String>>("quick_actions_json")?
        .unwrap_or_default();

    let permissions: Vec<String> = serde_json::from_str(&permissions_raw).unwrap_or_default();
    let slash_commands: Vec<String> = serde_json::from_str(&slash_raw).unwrap_or_default();
    let quick_actions: Vec<PluginQuickActionDto> =
        serde_json::from_str(&quick_raw).unwrap_or_default();

    Ok(PluginManifestDto {
        id: r.get("id")?,
        name: r.get("name")?,
        tagline: r.get("tagline")?,
        description: r.get::<_, Option<String>>("description")?.unwrap_or_default(),
        version: r
            .get::<_, Option<String>>("version")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "1.0.0".to_string()),
        author_name: r
            .get::<_, Option<String>>("author_name")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "Sol Community".to_string()),
        author_handle: r
            .get::<_, Option<String>>("author_handle")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "@sol_dev".to_string()),
        category: r
            .get::<_, Option<String>>("category")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "productivity".to_string()),
        kind: r
            .get::<_, Option<String>>("kind")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "skill_pack".to_string()),
        icon_emoji: r
            .get::<_, Option<String>>("icon_emoji")?
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "🧩".to_string()),
        brand_id: r.get::<_, Option<String>>("brand_id")?.unwrap_or_default(),
        repo_url: r.get::<_, Option<String>>("repo_url")?.unwrap_or_default(),
        mcp_endpoint_url: r
            .get::<_, Option<String>>("mcp_endpoint_url")?
            .unwrap_or_default(),
        permissions,
        slash_commands,
        system_prompt_rule: r
            .get::<_, Option<String>>("system_prompt_rule")?
            .unwrap_or_default(),
        quick_actions,
        downloads: r.get::<_, Option<i64>>("downloads")?.unwrap_or(0),
        stars: r.get::<_, Option<i64>>("stars")?.unwrap_or(0),
        verified: r.get::<_, Option<i64>>("verified")?.unwrap_or(0) != 0,
        owner_uid: r.get::<_, Option<String>>("owner_uid")?.unwrap_or_default(),
        created_at_ms: r.get::<_, Option<i64>>("created_at_ms")?.unwrap_or(0),
    })
}

fn row_to_post(
    r: &rusqlite::Row<'_>,
    liked_ids: &HashSet<String>,
    reposted_ids: &HashSet<String>,
    following_uids: &HashSet<String>,
) -> Result<SocialPostDto, rusqlite::Error> {
    let id: String = r.get("id")?;
    let author_uid: String = r.get("author_uid")?;
    let tags_raw = r.get::<_, Option<String>>("tags_json")?.unwrap_or_default();
    let card_raw = r
        .get::<_, Option<String>>("plugin_card_json")?
        .unwrap_or_default();

    let tags: Vec<String> = serde_json::from_str(&tags_raw).unwrap_or_default();
    let plugin_card: Option<EmbeddedPluginCardDto> = if card_raw.trim().is_empty() {
        None
    } else {
        serde_json::from_str(&card_raw).ok()
    };

    Ok(SocialPostDto {
        liked_by_me: liked_ids.contains(&id),
        reposted_by_me: reposted_ids.contains(&id),
        following_author: following_uids.contains(&author_uid),
        id,
        author_uid,
        author_name: r.get("author_name")?,
        author_handle: r.get("author_handle")?,
        author_bio: r.get::<_, Option<String>>("author_bio")?.unwrap_or_default(),
        author_verified: r.get::<_, Option<i64>>("author_verified")?.unwrap_or(0) != 0,
        author_badge: r.get::<_, Option<String>>("author_badge")?.unwrap_or_default(),
        content: r.get("content")?,
        tags,
        plugin_card,
        parent_post_id: r
            .get::<_, Option<String>>("parent_post_id")?
            .unwrap_or_default(),
        like_count: r.get::<_, Option<i64>>("like_count")?.unwrap_or(0),
        repost_count: r.get::<_, Option<i64>>("repost_count")?.unwrap_or(0),
        reply_count: r.get::<_, Option<i64>>("reply_count")?.unwrap_or(0),
        created_at_ms: r.get::<_, Option<i64>>("created_at_ms")?.unwrap_or(0),
    })
}

#[derive(Default)]
struct ViewerSets {
    liked: HashSet<String>,
    reposted: HashSet<String>,
    following: HashSet<String>,
}

fn load_viewer_sets(
    conn: &rusqlite::Connection,
    viewer_uid: Option<&str>,
    post_ids: &[String],
    author_uids: &[String],
) -> Result<ViewerSets, rusqlite::Error> {
    let Some(uid) = viewer_uid.filter(|u| !u.is_empty()) else {
        return Ok(ViewerSets::default());
    };
    if post_ids.is_empty() && author_uids.is_empty() {
        return Ok(ViewerSets::default());
    }

    let mut liked = HashSet::new();
    let mut reposted = HashSet::new();
    if !post_ids.is_empty() {
        let placeholders = vec!["?"; post_ids.len()].join(", ");
        let mut bind_vals: Vec<SqlValue> = Vec::with_capacity(1 + post_ids.len());
        bind_vals.push(SqlValue::Text(uid.to_string()));
        for pid in post_ids {
            bind_vals.push(SqlValue::Text(pid.clone()));
        }

        let sql_likes = format!(
            "SELECT post_id FROM social_likes WHERE uid = ? AND post_id IN ({placeholders})"
        );
        {
            let mut st = conn.prepare(&sql_likes)?;
            for row in st.query_map(rusqlite::params_from_iter(bind_vals.iter().cloned()), |r| {
                r.get::<_, String>(0)
            })? {
                liked.insert(row?);
            }
        }

        let sql_reposts = format!(
            "SELECT post_id FROM social_reposts WHERE uid = ? AND post_id IN ({placeholders})"
        );
        {
            let mut st = conn.prepare(&sql_reposts)?;
            for row in st.query_map(rusqlite::params_from_iter(bind_vals), |r| {
                r.get::<_, String>(0)
            })? {
                reposted.insert(row?);
            }
        }
    }

    let mut following = HashSet::new();
    if !author_uids.is_empty() {
        let mut unique_authors: Vec<&String> = Vec::with_capacity(author_uids.len());
        let mut seen = HashSet::with_capacity(author_uids.len());
        for a in author_uids {
            if seen.insert(a.as_str()) {
                unique_authors.push(a);
            }
        }
        let placeholders = vec!["?"; unique_authors.len()].join(", ");
        let mut bind_vals: Vec<SqlValue> = Vec::with_capacity(1 + unique_authors.len());
        bind_vals.push(SqlValue::Text(uid.to_string()));
        for a in unique_authors {
            bind_vals.push(SqlValue::Text(a.clone()));
        }
        let sql_follows = format!(
            "SELECT target_uid FROM social_follows WHERE follower_uid = ? AND target_uid IN ({placeholders})"
        );
        let mut st = conn.prepare(&sql_follows)?;
        for row in st.query_map(rusqlite::params_from_iter(bind_vals), |r| {
            r.get::<_, String>(0)
        })? {
            following.insert(row?);
        }
    }

    Ok(ViewerSets {
        liked,
        reposted,
        following,
    })
}

fn apply_viewer_sets(posts: &mut [SocialPostDto], sets: &ViewerSets) {
    for p in posts {
        p.liked_by_me = sets.liked.contains(&p.id);
        p.reposted_by_me = sets.reposted.contains(&p.id);
        p.following_author = sets.following.contains(&p.author_uid);
    }
}

fn check_write_rate_limit(
    state: &AppState,
    headers: &HeaderMap,
    peer_addr: Option<SocketAddr>,
    uid: &str,
) -> Result<(), (StatusCode, Json<Value>)> {
    let ip = extract_client_ip(headers, peer_addr, state.config.trust_proxy_headers);
    let key = format!("{uid}:{ip}");
    state
        .rate_limiter
        .check_and_consume("comm_write", &key, 40.0, 1.0)
        .map_err(|retry| {
            (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({
                    "ok": false,
                    "error": "rate_limited",
                    "retry_after_sec": retry,
                    "message": format!("操作过于频繁，请 {retry} 秒后再试")
                })),
            )
        })
}

// ---------------------------------------------------------------------------
// Open Plugin Plaza Handlers
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
pub struct CatalogQuery {
    #[serde(default)]
    pub q: String,
    #[serde(default)]
    pub category: String,
    #[serde(default)]
    pub limit: Option<usize>,
}

pub async fn plugins_catalog(
    State(state): State<AppState>,
    Query(query): Query<CatalogQuery>,
) -> (StatusCode, Json<Value>) {
    let q = query.q.trim().to_lowercase();
    let cat = query.category.trim().to_lowercase();
    let limit = query.limit.unwrap_or(100).clamp(1, 100) as i64;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<Vec<PluginManifestDto>, String> {
        let conn = pool.get().map_err(|e| e.to_string())?;
        let mut sql = String::from("SELECT * FROM plaza_plugins WHERE 1=1");
        let mut bind_vals: Vec<SqlValue> = Vec::new();

        if !cat.is_empty() && cat != "all" {
            sql.push_str(" AND lower(COALESCE(category, '')) = ?");
            bind_vals.push(SqlValue::Text(cat));
        }
        if !q.is_empty() {
            sql.push_str(
                " AND (INSTR(lower(name), ?) > 0 OR INSTR(lower(tagline), ?) > 0 OR INSTR(lower(id), ?) > 0)",
            );
            bind_vals.push(SqlValue::Text(q.clone()));
            bind_vals.push(SqlValue::Text(q.clone()));
            bind_vals.push(SqlValue::Text(q));
        }
        sql.push_str(" ORDER BY downloads DESC, created_at_ms DESC LIMIT ?");
        bind_vals.push(SqlValue::Integer(limit));

        let mut stmt = conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(rusqlite::params_from_iter(bind_vals), row_to_plugin)
            .map_err(|e| e.to_string())?;

        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| e.to_string())?);
        }
        Ok(out)
    })
    .await;

    match res {
        Ok(Ok(plugins)) => (StatusCode::OK, Json(json!({ "ok": true, "plugins": plugins }))),
        _ => internal_error_json(),
    }
}

pub async fn plugins_submit(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(mut req): Json<PluginManifestDto>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    req.id = req.id.trim().to_lowercase();
    if let Err(e) = req.validate_submission() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_plugin_manifest",
                "message": e.to_string()
            })),
        );
    }

    // Validate URL lengths BEFORE SSRF validation — NEVER truncate a URL post-validation!
    let mcp_url = req.mcp_endpoint_url.trim().to_string();
    if mcp_url.len() > MAX_PLUGIN_URL_LEN || mcp_url.chars().count() > MAX_PLUGIN_URL_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_mcp_endpoint",
                "message": format!("mcpEndpointUrl 长度不能超过 {MAX_PLUGIN_URL_LEN} 字符")
            })),
        );
    }
    let repo_url = req.repo_url.trim().to_string();
    if repo_url.len() > MAX_PLUGIN_URL_LEN || repo_url.chars().count() > MAX_PLUGIN_URL_LEN {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_repo_url",
                "message": format!("repoUrl 长度不能超过 {MAX_PLUGIN_URL_LEN} 字符")
            })),
        );
    }

    // Defense-in-depth SSRF validation for submitted outbound endpoints
    if !mcp_url.is_empty()
        && let Err(e) = sol_safety::validate_outbound_url(&mcp_url, false)
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_mcp_endpoint",
                "message": format!("mcpEndpointUrl 被安全策略拒绝: {e}")
            })),
        );
    }
    if !repo_url.is_empty()
        && let Err(e) = sol_safety::validate_outbound_url(&repo_url, false)
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_repo_url",
                "message": format!("repoUrl 被安全策略拒绝: {e}")
            })),
        );
    }

    let owner_uid = sess.user.uid;
    let fallback_author_name = sess.user.display_name;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let pid = req.id.clone();
        let name: String = req.name.trim().chars().take(64).collect();
        let tagline: String = req.tagline.trim().chars().take(140).collect();
        let description: String = req.description.trim().chars().take(2000).collect();
        let version: String = {
            let v: String = req.version.trim().chars().take(24).collect();
            if v.is_empty() { "1.0.0".to_string() } else { v }
        };
        let author_name: String = {
            let a: String = req.author_name.trim().chars().take(40).collect();
            if a.is_empty() {
                fallback_author_name.chars().take(40).collect()
            } else {
                a
            }
        };
        let author_handle: String = {
            let h: String = req.author_handle.trim().chars().take(40).collect();
            if h.is_empty() { "@sol_dev".to_string() } else { h }
        };
        let category: String = {
            let c: String = req.category.trim().to_lowercase().chars().take(32).collect();
            if c.is_empty() { "productivity".to_string() } else { c }
        };
        let kind: String = {
            let k: String = req.kind.trim().to_lowercase().chars().take(32).collect();
            if k.is_empty() { "skill_pack".to_string() } else { k }
        };
        let icon_emoji: String = {
            let e: String = req.icon_emoji.trim().chars().take(8).collect();
            if e.is_empty() { "🧩".to_string() } else { e }
        };
        let brand_id: String = req.brand_id.trim().chars().take(32).collect();
        let mcp_endpoint_url = mcp_url;
        let system_prompt_rule: String = req.system_prompt_rule.trim().chars().take(4000).collect();
        let perms_json = serde_json::to_string(&req.permissions).map_err(|e| e.to_string())?;
        let slash_json = serde_json::to_string(&req.slash_commands).map_err(|e| e.to_string())?;
        let quick_json = serde_json::to_string(&req.quick_actions).map_err(|e| e.to_string())?;

        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let existing_owner: Option<String> = tx
            .query_row(
                "SELECT COALESCE(owner_uid, '') FROM plaza_plugins WHERE id = ?1",
                params![pid],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        match existing_owner {
            Some(existing) if existing.is_empty() || existing != owner_uid => {
                // Blocks overwriting another user's plugin AND blocks hijacking official/verified plugins (owner_uid == '')
                return Ok((
                    StatusCode::FORBIDDEN,
                    json!({
                        "ok": false,
                        "error": "forbidden_plugin_owner",
                        "message": "无权覆盖他人或官方认证插件"
                    }),
                ));
            }
            Some(_) => {
                // Same owner updating their own plugin; client submissions ALWAYS keep verified = 0
                tx.execute(
                    "UPDATE plaza_plugins SET
                        name = ?1,
                        tagline = ?2,
                        description = ?3,
                        version = ?4,
                        author_name = ?5,
                        author_handle = ?6,
                        category = ?7,
                        kind = ?8,
                        icon_emoji = ?9,
                        brand_id = ?10,
                        repo_url = ?11,
                        mcp_endpoint_url = ?12,
                        permissions_json = ?13,
                        slash_commands_json = ?14,
                        system_prompt_rule = ?15,
                        quick_actions_json = ?16,
                        verified = 0
                     WHERE id = ?17 AND owner_uid = ?18",
                    params![
                        name,
                        tagline,
                        description,
                        version,
                        author_name,
                        author_handle,
                        category,
                        kind,
                        icon_emoji,
                        brand_id,
                        repo_url,
                        mcp_endpoint_url,
                        perms_json,
                        slash_json,
                        system_prompt_rule,
                        quick_json,
                        pid,
                        owner_uid
                    ],
                )
                .map_err(|e| e.to_string())?;
            }
            None => {
                tx.execute(
                    "INSERT INTO plaza_plugins (
                        id, name, tagline, description, version, author_name, author_handle,
                        category, kind, icon_emoji, brand_id, repo_url, mcp_endpoint_url,
                        permissions_json, slash_commands_json, system_prompt_rule, quick_actions_json,
                        downloads, stars, verified, owner_uid, created_at_ms
                    ) VALUES (
                        ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                        ?8, ?9, ?10, ?11, ?12, ?13,
                        ?14, ?15, ?16, ?17,
                        1, 1, 0, ?18, ?19
                    )",
                    params![
                        pid,
                        name,
                        tagline,
                        description,
                        version,
                        author_name,
                        author_handle,
                        category,
                        kind,
                        icon_emoji,
                        brand_id,
                        repo_url,
                        mcp_endpoint_url,
                        perms_json,
                        slash_json,
                        system_prompt_rule,
                        quick_json,
                        owner_uid,
                        ts
                    ],
                )
                .map_err(|e| e.to_string())?;
            }
        }

        let plugin = tx
            .query_row(
                "SELECT * FROM plaza_plugins WHERE id = ?1",
                params![pid],
                row_to_plugin,
            )
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        Ok((
            StatusCode::OK,
            json!({
                "ok": true,
                "message": format!("✓ 插件「{}」已发布到全球插件广场！", plugin.name),
                "plugin": plugin
            }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

async fn increment_plugin_install(
    state: AppState,
    peer_addr: Option<SocketAddr>,
    headers: HeaderMap,
    plugin_id: String,
) -> (StatusCode, Json<Value>) {
    let ip = extract_client_ip(&headers, peer_addr, state.config.trust_proxy_headers);
    if let Err(retry) = state
        .rate_limiter
        .check_and_consume("plugin_install", &ip, 60.0, 2.0)
    {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({
                "ok": false,
                "error": "rate_limited",
                "retry_after_sec": retry
            })),
        );
    }

    let pid = plugin_id.trim().to_lowercase();
    if pid.is_empty() || pid.len() > 64 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_plugin_id" })),
        );
    }

    let pool = state.db.clone();
    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        let updated = tx
            .execute(
                "UPDATE plaza_plugins SET downloads = COALESCE(downloads, 0) + 1 WHERE id = ?1",
                params![pid],
            )
            .map_err(|e| e.to_string())?;
        if updated == 0 {
            return Ok((
                StatusCode::NOT_FOUND,
                json!({ "ok": false, "error": "plugin_not_found" }),
            ));
        }
        let downloads: i64 = tx
            .query_row(
                "SELECT COALESCE(downloads, 0) FROM plaza_plugins WHERE id = ?1",
                params![pid],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok((
            StatusCode::OK,
            json!({ "ok": true, "downloads": downloads }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

pub async fn plugin_install_by_path(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> (StatusCode, Json<Value>) {
    increment_plugin_install(state, peer_addr, headers, id).await
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LegacyPluginInstallReq {
    #[serde(default)]
    pub plugin_id: String,
}

pub async fn plugin_install_legacy(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<LegacyPluginInstallReq>,
) -> (StatusCode, Json<Value>) {
    increment_plugin_install(state, peer_addr, headers, req.plugin_id).await
}

// ---------------------------------------------------------------------------
// Global Social Square Handlers
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
pub struct FeedQuery {
    #[serde(default)]
    pub tab: String,
    #[serde(default)]
    pub cursor: Option<i64>,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default)]
    pub q: String,
}

pub async fn social_feed(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<FeedQuery>,
) -> (StatusCode, Json<Value>) {
    let viewer_uid = optional_auth(&state, &headers).await.map(|s| s.user.uid);
    let tab = query.tab.trim().to_lowercase();
    let cursor = query.cursor;
    let limit = query.limit.unwrap_or(30).clamp(1, 50);
    let q = query.q.trim().to_lowercase();
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<(Vec<SocialPostDto>, Option<i64>), String> {
        let conn = pool.get().map_err(|e| e.to_string())?;

        if (tab == "following" || tab == "friends") && viewer_uid.is_none() {
            return Ok((Vec::new(), None));
        }

        // STRICT: replies NEVER leak into main timeline!
        let mut sql = String::from(
            "SELECT * FROM social_posts WHERE COALESCE(parent_post_id, '') = ''",
        );
        let mut bind_vals: Vec<SqlValue> = Vec::new();

        if let Some(before_ms) = cursor {
            sql.push_str(" AND created_at_ms < ?");
            bind_vals.push(SqlValue::Integer(before_ms));
        }

        match tab.as_str() {
            "following" => {
                let v = viewer_uid.as_deref().unwrap_or("");
                sql.push_str(
                    " AND (author_uid = ? OR author_uid IN (SELECT target_uid FROM social_follows WHERE follower_uid = ?))",
                );
                bind_vals.push(SqlValue::Text(v.to_string()));
                bind_vals.push(SqlValue::Text(v.to_string()));
            }
            "friends" => {
                let v = viewer_uid.as_deref().unwrap_or("");
                sql.push_str(
                    " AND (author_uid = ? OR author_uid IN (
                        SELECT CASE WHEN uid_a = ? THEN uid_b ELSE uid_a END
                        FROM social_bump_friends
                        WHERE uid_a = ? OR uid_b = ?
                    ))",
                );
                bind_vals.push(SqlValue::Text(v.to_string()));
                bind_vals.push(SqlValue::Text(v.to_string()));
                bind_vals.push(SqlValue::Text(v.to_string()));
                bind_vals.push(SqlValue::Text(v.to_string()));
            }
            "plugins" => {
                sql.push_str(
                    " AND (COALESCE(plugin_card_json, '') != ''
                        OR INSTR(lower(COALESCE(tags_json, '')), 'plugin') > 0
                        OR INSTR(COALESCE(tags_json, ''), '插件') > 0)",
                );
            }
            _ => {} // for_you (default)
        }

        if !q.is_empty() {
            sql.push_str(
                " AND (INSTR(lower(content), ?) > 0 OR INSTR(lower(author_name), ?) > 0)",
            );
            bind_vals.push(SqlValue::Text(q.clone()));
            bind_vals.push(SqlValue::Text(q));
        }

        sql.push_str(" ORDER BY created_at_ms DESC, id DESC LIMIT ?");
        bind_vals.push(SqlValue::Integer((limit + 1) as i64));

        let empty = HashSet::new();
        let mut stmt = conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(rusqlite::params_from_iter(bind_vals), |r| {
                row_to_post(r, &empty, &empty, &empty)
            })
            .map_err(|e| e.to_string())?;

        let mut posts = Vec::new();
        for item in rows {
            posts.push(item.map_err(|e| e.to_string())?);
        }

        let has_more = posts.len() > limit;
        if has_more {
            posts.truncate(limit);
        }

        // Scope viewer reaction/follow lookups strictly to this page's IDs (zero full-table scans!)
        let page_post_ids: Vec<String> = posts.iter().map(|p| p.id.clone()).collect();
        let page_author_uids: Vec<String> = posts.iter().map(|p| p.author_uid.clone()).collect();
        let viewer_sets = load_viewer_sets(
            &conn,
            viewer_uid.as_deref(),
            &page_post_ids,
            &page_author_uids,
        )
        .map_err(|e| e.to_string())?;
        apply_viewer_sets(&mut posts, &viewer_sets);

        let next_cursor = if has_more {
            posts.last().map(|p| p.created_at_ms)
        } else {
            None
        };

        Ok((posts, next_cursor))
    })
    .await;

    match res {
        Ok(Ok((posts, next_cursor))) => (
            StatusCode::OK,
            Json(json!({
                "ok": true,
                "posts": posts,
                "nextCursor": next_cursor
            })),
        ),
        _ => internal_error_json(),
    }
}

#[derive(Debug, Deserialize)]
pub struct RepliesQuery {
    #[serde(default)]
    pub limit: Option<usize>,
}

pub async fn social_post_replies(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<String>,
    Query(query): Query<RepliesQuery>,
) -> (StatusCode, Json<Value>) {
    let parent_id = id.trim().chars().take(64).collect::<String>();
    if parent_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_post_id" })),
        );
    }

    let viewer_uid = optional_auth(&state, &headers).await.map(|s| s.user.uid);
    let limit = query.limit.unwrap_or(80).clamp(1, 100) as i64;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<Vec<SocialPostDto>, String> {
        let conn = pool.get().map_err(|e| e.to_string())?;
        let empty = HashSet::new();
        let mut stmt = conn
            .prepare(
                "SELECT * FROM social_posts
                 WHERE parent_post_id = ?1
                 ORDER BY created_at_ms ASC, id ASC
                 LIMIT ?2",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![parent_id, limit], |r| {
                row_to_post(r, &empty, &empty, &empty)
            })
            .map_err(|e| e.to_string())?;
        let mut replies = Vec::new();
        for item in rows {
            replies.push(item.map_err(|e| e.to_string())?);
        }

        let page_post_ids: Vec<String> = replies.iter().map(|p| p.id.clone()).collect();
        let page_author_uids: Vec<String> = replies.iter().map(|p| p.author_uid.clone()).collect();
        let viewer_sets = load_viewer_sets(
            &conn,
            viewer_uid.as_deref(),
            &page_post_ids,
            &page_author_uids,
        )
        .map_err(|e| e.to_string())?;
        apply_viewer_sets(&mut replies, &viewer_sets);

        Ok(replies)
    })
    .await;

    match res {
        Ok(Ok(replies)) => (StatusCode::OK, Json(json!({ "ok": true, "replies": replies }))),
        _ => internal_error_json(),
    }
}

pub async fn social_create_post(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<CreatePostReq>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    if let Err(e) = req.validate() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_post",
                "message": e.to_string()
            })),
        );
    }

    let author_uid = sess.user.uid;
    let author_name: String = sess.user.display_name.chars().take(40).collect();
    let author_handle: String = {
        let raw: String = req.author_handle.trim().chars().take(40).collect();
        if raw.is_empty() {
            let short_uid: String = author_uid.chars().take(12).collect();
            format!("@{short_uid}")
        } else if raw.starts_with('@') {
            raw
        } else {
            format!("@{raw}")
        }
    };
    let author_bio: String = req.author_bio.trim().chars().take(160).collect();
    let content = req.content.trim().to_string();
    let parent_post_id: String = req.parent_post_id.trim().chars().take(64).collect();
    let tags = req.tags;
    let plugin_card = req.plugin_card;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let post_id = format!("post_{}", &Uuid::new_v4().simple().to_string()[..12]);
        let tags_json = serde_json::to_string(&tags).map_err(|e| e.to_string())?;
        let card_json = match &plugin_card {
            Some(c) => serde_json::to_string(c).map_err(|e| e.to_string())?,
            None => String::new(),
        };

        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        if !parent_post_id.is_empty() {
            let parent_exists: Option<String> = tx
                .query_row(
                    "SELECT id FROM social_posts WHERE id = ?1",
                    params![parent_post_id],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            if parent_exists.is_none() {
                return Ok((
                    StatusCode::NOT_FOUND,
                    json!({
                        "ok": false,
                        "error": "parent_post_not_found",
                        "message": "所回复的帖子不存在"
                    }),
                ));
            }
        }

        tx.execute(
            "INSERT INTO social_posts (
                id, author_uid, author_name, author_handle, author_bio,
                author_verified, author_badge, content, tags_json, plugin_card_json,
                parent_post_id, like_count, repost_count, reply_count, created_at_ms
            ) VALUES (?1, ?2, ?3, ?4, ?5, 0, '', ?6, ?7, ?8, ?9, 0, 0, 0, ?10)",
            params![
                post_id,
                author_uid,
                author_name,
                author_handle,
                author_bio,
                content,
                tags_json,
                card_json,
                parent_post_id,
                ts
            ],
        )
        .map_err(|e| e.to_string())?;

        if !parent_post_id.is_empty() {
            tx.execute(
                "UPDATE social_posts SET reply_count = COALESCE(reply_count, 0) + 1 WHERE id = ?1",
                params![parent_post_id],
            )
            .map_err(|e| e.to_string())?;
        }

        let empty = HashSet::new();
        let post = tx
            .query_row(
                "SELECT * FROM social_posts WHERE id = ?1",
                params![post_id],
                |r| row_to_post(r, &empty, &empty, &empty),
            )
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;

        Ok((
            StatusCode::OK,
            json!({
                "ok": true,
                "message": "✓ 动态已发布到 Sol 全球广场",
                "post": post
            }),
        ))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

async fn toggle_post_reaction(
    state: AppState,
    peer_addr: Option<SocketAddr>,
    headers: HeaderMap,
    post_id: String,
    is_like: bool,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    let pid = post_id.trim().chars().take(64).collect::<String>();
    if pid.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_post_id" })),
        );
    }

    let uid = sess.user.uid;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        let post_exists: Option<String> = tx
            .query_row(
                "SELECT id FROM social_posts WHERE id = ?1",
                params![pid],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if post_exists.is_none() {
            return Ok((
                StatusCode::NOT_FOUND,
                json!({ "ok": false, "error": "post_not_found" }),
            ));
        }

        let (active, new_count) = if is_like {
            let exists: Option<i64> = tx
                .query_row(
                    "SELECT 1 FROM social_likes WHERE post_id = ?1 AND uid = ?2",
                    params![pid, uid],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let now_active = if exists.is_some() {
                tx.execute(
                    "DELETE FROM social_likes WHERE post_id = ?1 AND uid = ?2",
                    params![pid, uid],
                )
                .map_err(|e| e.to_string())?;
                tx.execute(
                    "UPDATE social_posts SET like_count = MAX(0, COALESCE(like_count, 0) - 1) WHERE id = ?1",
                    params![pid],
                )
                .map_err(|e| e.to_string())?;
                false
            } else {
                tx.execute(
                    "INSERT INTO social_likes (post_id, uid, created_at_ms) VALUES (?1, ?2, ?3)",
                    params![pid, uid, ts],
                )
                .map_err(|e| e.to_string())?;
                tx.execute(
                    "UPDATE social_posts SET like_count = COALESCE(like_count, 0) + 1 WHERE id = ?1",
                    params![pid],
                )
                .map_err(|e| e.to_string())?;
                true
            };
            let cnt: i64 = tx
                .query_row(
                    "SELECT COALESCE(like_count, 0) FROM social_posts WHERE id = ?1",
                    params![pid],
                    |r| r.get(0),
                )
                .map_err(|e| e.to_string())?;
            (now_active, cnt)
        } else {
            let exists: Option<i64> = tx
                .query_row(
                    "SELECT 1 FROM social_reposts WHERE post_id = ?1 AND uid = ?2",
                    params![pid, uid],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let now_active = if exists.is_some() {
                tx.execute(
                    "DELETE FROM social_reposts WHERE post_id = ?1 AND uid = ?2",
                    params![pid, uid],
                )
                .map_err(|e| e.to_string())?;
                tx.execute(
                    "UPDATE social_posts SET repost_count = MAX(0, COALESCE(repost_count, 0) - 1) WHERE id = ?1",
                    params![pid],
                )
                .map_err(|e| e.to_string())?;
                false
            } else {
                tx.execute(
                    "INSERT INTO social_reposts (post_id, uid, created_at_ms) VALUES (?1, ?2, ?3)",
                    params![pid, uid, ts],
                )
                .map_err(|e| e.to_string())?;
                tx.execute(
                    "UPDATE social_posts SET repost_count = COALESCE(repost_count, 0) + 1 WHERE id = ?1",
                    params![pid],
                )
                .map_err(|e| e.to_string())?;
                true
            };
            let cnt: i64 = tx
                .query_row(
                    "SELECT COALESCE(repost_count, 0) FROM social_posts WHERE id = ?1",
                    params![pid],
                    |r| r.get(0),
                )
                .map_err(|e| e.to_string())?;
            (now_active, cnt)
        };

        tx.commit().map_err(|e| e.to_string())?;

        if is_like {
            Ok((
                StatusCode::OK,
                json!({ "ok": true, "liked": active, "likeCount": new_count }),
            ))
        } else {
            Ok((
                StatusCode::OK,
                json!({ "ok": true, "reposted": active, "repostCount": new_count }),
            ))
        }
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}

pub async fn social_toggle_like(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> (StatusCode, Json<Value>) {
    toggle_post_reaction(state, peer_addr, headers, id, true).await
}

pub async fn social_toggle_repost(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> (StatusCode, Json<Value>) {
    toggle_post_reaction(state, peer_addr, headers, id, false).await
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LegacyPostActionReq {
    #[serde(default)]
    pub post_id: String,
}

pub async fn social_toggle_like_legacy(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<LegacyPostActionReq>,
) -> (StatusCode, Json<Value>) {
    toggle_post_reaction(state, peer_addr, headers, req.post_id, true).await
}

pub async fn social_toggle_repost_legacy(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<LegacyPostActionReq>,
) -> (StatusCode, Json<Value>) {
    toggle_post_reaction(state, peer_addr, headers, req.post_id, false).await
}

pub async fn social_follow(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<FollowReq>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    let follower_uid = sess.user.uid;
    let target_uid: String = req.target_uid.trim().chars().take(64).collect();
    if target_uid.is_empty() || target_uid == follower_uid {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_target_uid" })),
        );
    }

    let follow = req.follow;
    let pool = state.db.clone();
    let res = tokio::task::spawn_blocking(move || -> Result<(), String> {
        let ts = now_ms();
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;
        if follow {
            tx.execute(
                "INSERT OR IGNORE INTO social_follows (follower_uid, target_uid, created_at_ms)
                 VALUES (?1, ?2, ?3)",
                params![follower_uid, target_uid, ts],
            )
            .map_err(|e| e.to_string())?;
        } else {
            tx.execute(
                "DELETE FROM social_follows WHERE follower_uid = ?1 AND target_uid = ?2",
                params![follower_uid, target_uid],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    })
    .await;

    match res {
        Ok(Ok(())) => (
            StatusCode::OK,
            Json(json!({ "ok": true, "following": follow })),
        ),
        _ => internal_error_json(),
    }
}

pub async fn social_bump_friend(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<BumpFriendReq>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    let me_uid = sess.user.uid;
    let peer_uid: String = req.peer_uid.trim().chars().take(64).collect();
    let via: String = {
        let v: String = req.via.trim().chars().take(24).collect();
        if v.is_empty() { "ble".to_string() } else { v }
    };
    if peer_uid.is_empty() || peer_uid == me_uid {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_peer_uid" })),
        );
    }

    let pool = state.db.clone();
    let res = tokio::task::spawn_blocking(move || -> Result<bool, String> {
        let ts = now_ms();
        let (a, b) = if me_uid < peer_uid {
            (me_uid.clone(), peer_uid.clone())
        } else {
            (peer_uid.clone(), me_uid.clone())
        };
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        // ONLY insert `me_uid -> peer_uid` follow; NEVER unilaterally force `peer_uid` to follow `me_uid`!
        tx.execute(
            "INSERT OR IGNORE INTO social_follows (follower_uid, target_uid, created_at_ms)
             VALUES (?1, ?2, ?3)",
            params![me_uid, peer_uid, ts],
        )
        .map_err(|e| e.to_string())?;

        // Mark `social_bump_friends` mutual ONLY when BOTH users follow/bumped each other!
        let peer_follows_me: Option<i64> = tx
            .query_row(
                "SELECT 1 FROM social_follows WHERE follower_uid = ?1 AND target_uid = ?2",
                params![peer_uid, me_uid],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;

        let mutual = peer_follows_me.is_some();
        if mutual {
            tx.execute(
                "INSERT OR REPLACE INTO social_bump_friends (uid_a, uid_b, via, met_at_ms)
                 VALUES (?1, ?2, ?3, ?4)",
                params![a, b, via, ts],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(mutual)
    })
    .await;

    match res {
        Ok(Ok(mutual)) => (
            StatusCode::OK,
            Json(json!({
                "ok": true,
                "mutual": mutual,
                "message": if mutual {
                    "✓ 碰一碰好友互关同步成功"
                } else {
                    "✓ 已关注对方，等待对方碰一碰确认互为好友"
                }
            })),
        ),
        _ => internal_error_json(),
    }
}

pub async fn social_report(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<ReportReq>,
) -> (StatusCode, Json<Value>) {
    let sess = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    if let Err(resp) = check_write_rate_limit(&state, &headers, peer_addr, &sess.user.uid) {
        return resp;
    }

    let post_id: String = req.post_id.trim().chars().take(64).collect();
    if post_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_post_id" })),
        );
    }
    let reason: String = {
        let r: String = req.reason.trim().chars().take(120).collect();
        if r.is_empty() { "spam".to_string() } else { r }
    };
    let reporter_uid = sess.user.uid;
    let pool = state.db.clone();

    let res = tokio::task::spawn_blocking(move || -> Result<(StatusCode, Value), String> {
        let rep_id = format!("rep_{}", &Uuid::new_v4().simple().to_string()[..10]);
        let mut conn = pool.get().map_err(|e| e.to_string())?;
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|e| e.to_string())?;

        // Verify post exists (404 if missing)
        let post_exists: Option<String> = tx
            .query_row(
                "SELECT id FROM social_posts WHERE id = ?1",
                params![post_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if post_exists.is_none() {
            return Ok((
                StatusCode::NOT_FOUND,
                json!({ "ok": false, "error": "post_not_found" }),
            ));
        }

        // Deduplicate (post_id, reporter_uid) to prevent report flooding
        let already: Option<String> = tx
            .query_row(
                "SELECT id FROM social_reports WHERE post_id = ?1 AND reporter_uid = ?2 LIMIT 1",
                params![post_id, reporter_uid],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if already.is_some() {
            tx.commit().map_err(|e| e.to_string())?;
            return Ok((
                StatusCode::OK,
                json!({ "ok": true, "alreadyReported": true }),
            ));
        }

        tx.execute(
            "INSERT INTO social_reports (id, post_id, reporter_uid, reason, created_at_ms)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![rep_id, post_id, reporter_uid, reason, now_ms()],
        )
        .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok((StatusCode::OK, json!({ "ok": true })))
    })
    .await;

    match res {
        Ok(Ok((code, body))) => (code, Json(body)),
        _ => internal_error_json(),
    }
}
