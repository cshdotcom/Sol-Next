//! Hardened OTA manifest & APK file server with zero path traversal,
//! symlink containment verification, HTTP `Range` (`206 Partial Content`), and `HEAD` support.

use crate::AppState;
use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode, Uri, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::json;
use sol_proto::is_safe_path_segment;
use std::io::SeekFrom;
use std::path::{Path as StdPath, PathBuf};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio_util::io::ReaderStream;

fn guess_content_type(path: &StdPath) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("json") => "application/json; charset=utf-8",
        Some("apk") => "application/vnd.android.package-archive",
        Some("txt") => "text/plain; charset=utf-8",
        Some("sha256") => "text/plain; charset=utf-8",
        Some("html") | Some("htm") => "text/html; charset=utf-8",
        Some("js") | Some("mjs") => "application/javascript; charset=utf-8",
        Some("css") => "text/css; charset=utf-8",
        Some("svg") => "image/svg+xml",
        Some("png") => "image/png",
        Some("webp") => "image/webp",
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("onnx") => "application/octet-stream",
        _ => "application/octet-stream",
    }
}

fn cache_control_for(path: &StdPath) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("json") => "no-cache, must-revalidate",
        _ => "public, max-age=86400",
    }
}

/// Layer-1 check on the raw (undecoded) URI path to block encoded traversal tricks
/// such as `..%2F`, `%2e%2e`, `%5c`, NUL bytes, and backslashes before decoding.
fn raw_uri_has_forbidden_encoding(uri: &Uri) -> bool {
    let raw = uri.path();
    let lower = raw.to_ascii_lowercase();
    lower.contains("%2e")
        || lower.contains("%2f")
        || lower.contains("%5c")
        || lower.contains("%00")
        || raw.contains('\\')
        || raw.contains('\0')
        || raw.contains("..")
}

/// Splits a relative OTA path into segments and verifies EVERY segment via `sol_proto::is_safe_path_segment`.
fn parse_safe_segments(rel_path: &str) -> Result<Vec<String>, ()> {
    let trimmed = rel_path.strip_prefix('/').unwrap_or(rel_path);
    if trimmed.is_empty() || trimmed.len() > 512 {
        return Err(());
    }
    let mut out = Vec::new();
    for seg in trimmed.split('/') {
        if !is_safe_path_segment(seg) {
            return Err(());
        }
        out.push(seg.to_string());
    }
    if out.is_empty() || out.len() > 8 {
        return Err(());
    }
    Ok(out)
}

#[derive(Debug, Clone, Copy)]
enum RangeSpec {
    Full,
    Partial { start: u64, end: u64 },
    Unsatisfiable,
}

fn parse_range_header(range_hdr: Option<&str>, size: u64) -> RangeSpec {
    let Some(raw) = range_hdr.map(str::trim).filter(|s| !s.is_empty()) else {
        return RangeSpec::Full;
    };
    let Some(spec_all) = raw.strip_prefix("bytes=") else {
        return RangeSpec::Full;
    };
    // Single range only
    let first = spec_all.split(',').next().unwrap_or("").trim();
    let Some((start_str, end_str)) = first.split_once('-') else {
        return RangeSpec::Unsatisfiable;
    };
    if size == 0 {
        return RangeSpec::Unsatisfiable;
    }

    let start_str = start_str.trim();
    let end_str = end_str.trim();

    let (start, end) = if !start_str.is_empty() && !end_str.is_empty() {
        let Ok(s) = start_str.parse::<u64>() else {
            return RangeSpec::Unsatisfiable;
        };
        let Ok(e) = end_str.parse::<u64>() else {
            return RangeSpec::Unsatisfiable;
        };
        (s, e.min(size - 1))
    } else if !start_str.is_empty() {
        let Ok(s) = start_str.parse::<u64>() else {
            return RangeSpec::Unsatisfiable;
        };
        (s, size - 1)
    } else if !end_str.is_empty() {
        let Ok(suffix) = end_str.parse::<u64>() else {
            return RangeSpec::Unsatisfiable;
        };
        if suffix == 0 {
            return RangeSpec::Unsatisfiable;
        }
        (size.saturating_sub(suffix), size - 1)
    } else {
        return RangeSpec::Unsatisfiable;
    };

    if start >= size || start > end {
        return RangeSpec::Unsatisfiable;
    }
    RangeSpec::Partial { start, end }
}

/// Verifies `candidate` resolves inside `ota_root` via `canonicalize().starts_with(root_canon)`
/// and serves it with `Range` (`206 Partial Content`) and `HEAD` support.
async fn serve_contained_file(
    ota_root: &StdPath,
    candidate: &StdPath,
    method: &Method,
    headers: &HeaderMap,
) -> Response {
    let Ok(root_canon) = tokio::fs::canonicalize(ota_root).await else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "ok": false, "error": "not_found" })),
        )
            .into_response();
    };

    let file_canon = match tokio::fs::canonicalize(candidate).await {
        Ok(p) => p,
        Err(_) => {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({ "ok": false, "error": "not_found" })),
            )
                .into_response();
        }
    };

    // CRITICAL: Symlink & path escape containment check!
    if !file_canon.starts_with(&root_canon) {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({ "ok": false, "error": "forbidden_path" })),
        )
            .into_response();
    }

    let Ok(meta) = tokio::fs::metadata(&file_canon).await else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "ok": false, "error": "not_found" })),
        )
            .into_response();
    };
    if !meta.is_file() {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "ok": false, "error": "not_found" })),
        )
            .into_response();
    }

    let size = meta.len();
    let content_type = guess_content_type(&file_canon);
    let cache_ctrl = cache_control_for(&file_canon);
    let range_hdr = headers.get(header::RANGE).and_then(|v| v.to_str().ok());

    let (status, start, length, content_range) = match parse_range_header(range_hdr, size) {
        RangeSpec::Full => (StatusCode::OK, 0u64, size, None),
        RangeSpec::Partial { start, end } => (
            StatusCode::PARTIAL_CONTENT,
            start,
            end - start + 1,
            Some(format!("bytes {start}-{end}/{size}")),
        ),
        RangeSpec::Unsatisfiable => {
            let mut resp = StatusCode::RANGE_NOT_SATISFIABLE.into_response();
            if let Ok(v) = HeaderValue::from_str(&format!("bytes */{size}")) {
                resp.headers_mut().insert(header::CONTENT_RANGE, v);
            }
            resp.headers_mut()
                .insert(header::CONTENT_LENGTH, HeaderValue::from_static("0"));
            return resp;
        }
    };

    let body = if *method == Method::HEAD || length == 0 {
        Body::empty()
    } else {
        let mut file = match tokio::fs::File::open(&file_canon).await {
            Ok(f) => f,
            Err(_) => {
                return (
                    StatusCode::NOT_FOUND,
                    Json(json!({ "ok": false, "error": "not_found" })),
                )
                    .into_response();
            }
        };
        if start > 0 && file.seek(SeekFrom::Start(start)).await.is_err() {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({ "ok": false, "error": "io_error" })),
            )
                .into_response();
        }
        let limited = file.take(length);
        let stream = ReaderStream::with_capacity(limited, 64 * 1024);
        Body::from_stream(stream)
    };

    let mut builder = Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, length.to_string())
        .header(header::CACHE_CONTROL, cache_ctrl);

    if let Some(cr) = content_range {
        builder = builder.header(header::CONTENT_RANGE, cr);
    }

    builder.body(body).unwrap_or_else(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "ok": false, "error": "response_build_failed" })),
        )
            .into_response()
    })
}

async fn resolve_latest_tag(ota_root: &StdPath) -> Option<String> {
    let latest_path = ota_root.join("latest.json");
    let raw = tokio::fs::read_to_string(&latest_path).await.ok()?;
    let val: serde_json::Value = serde_json::from_str(&raw).ok()?;
    let tag = val.get("tag").and_then(|v| v.as_str())?.trim();
    if is_safe_path_segment(tag) {
        Some(tag.to_string())
    } else {
        None
    }
}

/// `GET /v1/ota/latest` (also handles `HEAD` & `Range`)
pub async fn ota_latest(
    State(state): State<AppState>,
    method: Method,
    headers: HeaderMap,
) -> Response {
    let candidate = state.config.ota_root.join("latest.json");
    serve_contained_file(&state.config.ota_root, &candidate, &method, &headers).await
}

/// `GET /v1/ota/assets/sol-public/{*path}`
pub async fn ota_asset_public(
    State(state): State<AppState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    Path(rel_path): Path<String>,
) -> Response {
    if raw_uri_has_forbidden_encoding(&uri) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    }

    let Ok(segments) = parse_safe_segments(&rel_path) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    };

    let mut candidate = PathBuf::from(&state.config.ota_root);
    for seg in &segments {
        candidate.push(seg);
    }

    // Alias fallback for single-segment APK/checksum filenames inside tagged folders
    if !tokio::fs::try_exists(&candidate).await.unwrap_or(false) && segments.len() == 1 {
        let req_name = segments[0].as_str();
        // 1) Explicit versioned filename: Sol-Next-v0.3.1-arm64.apk -> <ota_root>/v0.3.1/<fname>
        if let Some(rest) = req_name.strip_prefix("Sol-Next-")
            && let Some((tag, _)) = rest.split_once('-')
            && tag.starts_with('v')
            && is_safe_path_segment(tag)
        {
            let versioned = state.config.ota_root.join(tag).join(req_name);
            if tokio::fs::try_exists(&versioned).await.unwrap_or(false) {
                return serve_contained_file(&state.config.ota_root, &versioned, &method, &headers)
                    .await;
            }
        }
        // 2) Latest alias: Sol-Next-latest-*.apk / SHA256SUMS.txt -> <ota_root>/<latest_tag>/<fname>
        if let Some(tag) = resolve_latest_tag(&state.config.ota_root).await {
            let resolved_name = match req_name {
                "Sol-Next-latest-arm64.apk" | "Sol-Next-arm64.apk" => {
                    format!("Sol-Next-{tag}-arm64.apk")
                }
                "Sol-Next-latest-universal.apk" | "Sol-Next-universal.apk" => {
                    format!("Sol-Next-{tag}-universal.apk")
                }
                other => other.to_string(),
            };
            if is_safe_path_segment(&resolved_name) {
                let aliased = state.config.ota_root.join(&tag).join(&resolved_name);
                if tokio::fs::try_exists(&aliased).await.unwrap_or(false) {
                    return serve_contained_file(&state.config.ota_root, &aliased, &method, &headers)
                        .await;
                }
            }
        }
    }

    serve_contained_file(&state.config.ota_root, &candidate, &method, &headers).await
}

/// `GET /v1/ota/assets/sol-updates/models/sensevoice-small-int8/{fname}`
/// Serves ONLY the allowlisted SenseVoice-Small INT8 voice model files from local VPS SSD.
pub async fn ota_sensevoice_model(
    State(state): State<AppState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    Path(fname): Path<String>,
) -> Response {
    if raw_uri_has_forbidden_encoding(&uri) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    }
    if fname != "tokens.txt" && fname != "model.int8.onnx" {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "ok": false, "error": "not_found" })),
        )
            .into_response();
    }
    let models_root = state
        .config
        .ota_root
        .parent()
        .map(|p| p.join("models"))
        .unwrap_or_else(|| PathBuf::from("/var/lib/sol-auth-cloud/static/models"));
    let candidate = models_root.join("sensevoice-small-int8").join(&fname);
    serve_contained_file(&models_root, &candidate, &method, &headers).await
}

/// `GET /v1/ota/assets/sol-updates/{*path}`
/// Hardened compatibility endpoint for legacy OTA download URLs pointing to the official repo
/// (local SSD lookup ONLY — zero open-proxy SSRF!).
pub async fn ota_updates_compat(
    State(state): State<AppState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    Path(rel_path): Path<String>,
) -> Response {
    if raw_uri_has_forbidden_encoding(&uri) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    }
    let trimmed = rel_path.trim_start_matches('/');
    // Legacy GitHub release mirror path:
    // https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/<tag>/<fname>
    let lower = trimmed.to_ascii_lowercase();
    if let Some(pos) = lower.find("github.com/chongyangzhang92-hub/sol-next/releases/download/") {
        let after = &trimmed[pos + "github.com/chongyangzhang92-hub/sol-next/releases/download/".len()..];
        let mut parts = after.split('/');
        if let (Some(tag), Some(fname), None) = (parts.next(), parts.next(), parts.next())
            && is_safe_path_segment(tag)
            && is_safe_path_segment(fname)
        {
            let candidate = state.config.ota_root.join(tag).join(fname);
            return serve_contained_file(&state.config.ota_root, &candidate, &method, &headers)
                .await;
        }
    }
    // Legacy releases/latest JSON -> serve canonical latest.json
    if lower.ends_with("chongyangzhang92-hub/sol-next/releases/latest") || trimmed == "latest.json" {
        let candidate = state.config.ota_root.join("latest.json");
        return serve_contained_file(&state.config.ota_root, &candidate, &method, &headers).await;
    }
    (
        StatusCode::NOT_FOUND,
        Json(json!({ "ok": false, "error": "not_found" })),
    )
        .into_response()
}

/// `GET /v1/ota/download/{*path}`
pub async fn ota_download(
    State(state): State<AppState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    Path(rel_path): Path<String>,
) -> Response {
    if raw_uri_has_forbidden_encoding(&uri) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    }

    let Ok(segments) = parse_safe_segments(&rel_path) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "invalid_path" })),
        )
            .into_response();
    };

    let mut candidate = PathBuf::from(&state.config.ota_root);
    for seg in &segments {
        candidate.push(seg);
    }

    if !tokio::fs::try_exists(&candidate).await.unwrap_or(false)
        && segments.len() == 1
        && let Some(tag) = resolve_latest_tag(&state.config.ota_root).await
    {
        let fname = match segments[0].as_str() {
            "Sol-Next-latest-arm64.apk" | "Sol-Next-arm64.apk" => {
                format!("Sol-Next-{tag}-arm64.apk")
            }
            "Sol-Next-latest-universal.apk" | "Sol-Next-universal.apk" => {
                format!("Sol-Next-{tag}-universal.apk")
            }
            other => other.to_string(),
        };
        if is_safe_path_segment(&fname) {
            let aliased = state.config.ota_root.join(&tag).join(&fname);
            if tokio::fs::try_exists(&aliased).await.unwrap_or(false) {
                return serve_contained_file(
                    &state.config.ota_root,
                    &aliased,
                    &method,
                    &headers,
                )
                .await;
            }
        }
    }

    serve_contained_file(&state.config.ota_root, &candidate, &method, &headers).await
}
