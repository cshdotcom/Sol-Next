//! Authenticated, rate-limited, SSRF-hardened Cloud Web Search & Fetch Proxy.
//!
//! Proxies authenticated Android/desktop sessions to DeepSeek's official Search
//! (`/v1/tools/search`) and Fetch (`/v1/tools/fetch`) APIs while keeping the
//! operator API key strictly server-side (never bundled into open-source clients).
//!
//! Security invariants:
//! - Mandatory active Bearer session (`require_auth`) — unauthenticated callers get `401`.
//! - Fail-closed `503` when `SOL_DEEPSEEK_SEARCH_API_KEY` or upstream base is unconfigured.
//! - Per-IP and per-account token-bucket rate limits + bounded upstream concurrency semaphore.
//! - Strict SSRF validation (`sol_safety::validate_outbound_url`) on both upstream endpoints
//!   and every user-supplied `fetch` target URL (always blocking private/loopback/metadata IPs).
//! - Zero leakage of upstream credentials, headers, or raw error bodies.

use crate::AppState;
use crate::auth::require_auth;
use crate::rate_limit::{MaybeConnectInfo, extract_client_ip};
use axum::Json;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use serde::Deserialize;
use serde_json::{Value, json};
use std::net::SocketAddr;
use std::time::{Duration, Instant};

const MAX_QUERY_CHARS: usize = 512;
const MAX_URL_CHARS: usize = 2048;
const MAX_RESULTS: usize = 10;
const MAX_TITLE_CHARS: usize = 240;
const MAX_SNIPPET_CHARS: usize = 420;
const MAX_SUMMARY_CHARS: usize = 1800;
// Per-page text and aggregate output budgets, independent of the raw upstream byte cap.
const MAX_SEARCH_CONTENT_CHARS: usize = 12_000;
const MAX_TOTAL_SEARCH_CONTENT_CHARS: usize = 48_000;
const MAX_FETCH_CONTENT_CHARS: usize = 20_000;
const MAX_UPSTREAM_BODY_BYTES: usize = 2 * 1024 * 1024;
const SEARCH_TIMEOUT: Duration = Duration::from_secs(14);
const FETCH_TIMEOUT: Duration = Duration::from_secs(30);
const SEMAPHORE_WAIT_TIMEOUT: Duration = Duration::from_secs(2);

pub const SEARCH_PROXY_CONCURRENCY: usize = 16;

#[derive(Debug, Deserialize)]
pub struct SearchProxyReq {
    #[serde(default)]
    pub query: String,
    #[serde(default)]
    pub count: Option<u8>,
    #[serde(default)]
    pub ori_question: Option<String>,
    #[serde(default)]
    pub need_content: bool,
}

#[derive(Debug, Deserialize)]
pub struct FetchProxyReq {
    #[serde(default)]
    pub url: String,
}

fn truncate_chars(raw: &str, max_chars: usize) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= max_chars {
        trimmed.to_string()
    } else {
        trimmed.chars().take(max_chars).collect()
    }
}

fn rate_limited_json(retry_after: u64) -> (StatusCode, Json<Value>) {
    (
        StatusCode::TOO_MANY_REQUESTS,
        Json(json!({
            "ok": false,
            "error": "rate_limited",
            "retry_after_secs": retry_after,
            "message": "搜索请求过于频繁，请稍后再试"
        })),
    )
}

fn check_tool_rate_limits(
    state: &AppState,
    headers: &HeaderMap,
    peer_addr: Option<SocketAddr>,
    uid: &str,
    tool: &str,
    user_cap: f64,
    user_refill: f64,
    ip_cap: f64,
    ip_refill: f64,
) -> Result<(), (StatusCode, Json<Value>)> {
    let ip = extract_client_ip(headers, peer_addr, state.config.trust_proxy_headers);
    let ip_ns = format!("tool_{tool}_ip");
    if let Err(retry) = state
        .rate_limiter
        .check_and_consume(&ip_ns, &ip, ip_cap, ip_refill)
    {
        return Err(rate_limited_json(retry));
    }
    let user_ns = format!("tool_{tool}_uid");
    if let Err(retry) = state
        .rate_limiter
        .check_and_consume(&user_ns, uid, user_cap, user_refill)
    {
        return Err(rate_limited_json(retry));
    }
    Ok(())
}

async fn read_bounded_json(
    resp: reqwest::Response,
    max_bytes: usize,
) -> Result<Value, &'static str> {
    let mut stream = resp;
    let mut buf: Vec<u8> = Vec::new();
    while let Some(chunk) = stream.chunk().await.map_err(|_| "upstream_read_failed")? {
        if buf.len().saturating_add(chunk.len()) > max_bytes {
            return Err("upstream_response_too_large");
        }
        buf.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&buf).map_err(|_| "upstream_invalid_json")
}

fn search_payload(req: &SearchProxyReq, count: usize) -> Value {
    let mut payload = json!({
        "query": req.query.trim(),
        "count": count,
    });
    if req.need_content {
        payload["need_content"] = Value::Bool(true);
    }
    if let Some(ori) = req
        .ori_question
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        payload["ori_question"] = Value::String(truncate_chars(ori, MAX_QUERY_CHARS));
    }
    payload
}

/// `POST /v1/tools/search` — Authenticated cloud search powered by DeepSeek Search API.
pub async fn web_search(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<SearchProxyReq>,
) -> (StatusCode, Json<Value>) {
    let session = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    if state.config.deepseek_search_api_key.is_empty()
        || state.config.deepseek_search_api_base.is_empty()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "search_unconfigured",
                "message": "云端搜索引擎未配置"
            })),
        );
    }

    if let Err(resp) = check_tool_rate_limits(
        &state,
        &headers,
        peer_addr,
        &session.user.uid,
        "search",
        20.0,
        0.5,
        40.0,
        1.0,
    ) {
        return resp;
    }

    let query = req.query.trim();
    if query.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "empty_query",
                "message": "搜索词不能为空"
            })),
        );
    }
    if query.chars().count() > MAX_QUERY_CHARS {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "query_too_long",
                "message": "搜索词长度超出限制"
            })),
        );
    }

    let count = usize::from(req.count.unwrap_or(5)).clamp(1, MAX_RESULTS);
    let endpoint = format!(
        "{}/v1/tools/search",
        state.config.deepseek_search_api_base.trim_end_matches('/')
    );
    if sol_safety::validate_outbound_url(&endpoint, state.config.allow_loopback_outbound_urls)
        .is_err()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "search_unconfigured",
                "message": "云端搜索引擎地址无效"
            })),
        );
    }

    let _permit = match tokio::time::timeout(
        SEMAPHORE_WAIT_TIMEOUT,
        state.search_proxy_sem.clone().acquire_owned(),
    )
    .await
    {
        Ok(Ok(p)) => p,
        _ => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({
                    "ok": false,
                    "error": "search_busy",
                    "message": "云端搜索正忙，请稍后重试"
                })),
            );
        }
    };

    let payload = search_payload(&req, count);
    let started = Instant::now();
    let upstream_resp = match state
        .search_http_client
        .post(&endpoint)
        .bearer_auth(&state.config.deepseek_search_api_key)
        .header("Accept", "application/json")
        .timeout(SEARCH_TIMEOUT)
        .json(&payload)
        .send()
        .await
    {
        Ok(r) => r,
        Err(err) => {
            let (status, code) = if err.is_timeout() {
                (StatusCode::GATEWAY_TIMEOUT, "search_upstream_timeout")
            } else {
                (StatusCode::BAD_GATEWAY, "search_upstream_failed")
            };
            tracing::warn!(error_code = code, "deepseek search proxy request failed");
            return (
                status,
                Json(json!({
                    "ok": false,
                    "error": code,
                    "message": "云端搜索暂时不可用"
                })),
            );
        }
    };

    if !upstream_resp.status().is_success() {
        tracing::warn!(
            upstream_status = upstream_resp.status().as_u16(),
            "deepseek search proxy non-2xx"
        );
        return (
            StatusCode::BAD_GATEWAY,
            Json(json!({
                "ok": false,
                "error": "search_upstream_failed",
                "message": "云端搜索返回异常"
            })),
        );
    }

    let body = match read_bounded_json(upstream_resp, MAX_UPSTREAM_BODY_BYTES).await {
        Ok(v) => v,
        Err(code) => {
            tracing::warn!(error_code = code, "deepseek search proxy body parse failed");
            return (
                StatusCode::BAD_GATEWAY,
                Json(json!({
                    "ok": false,
                    "error": "search_upstream_failed",
                    "message": "云端搜索结果解析失败"
                })),
            );
        }
    };

    let clean_results = clean_search_results(&body, count, req.need_content);
    let elapsed_ms = started.elapsed().as_millis() as u64;
    (
        StatusCode::OK,
        Json(json!({
            "ok": true,
            "provider": "deepseek",
            "elapsed_ms": elapsed_ms,
            "results": clean_results,
        })),
    )
}

fn clean_search_results(body: &Value, count: usize, need_content: bool) -> Vec<Value> {
    let Some(raw_results) = body.get("results").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut content_left = if need_content {
        MAX_TOTAL_SEARCH_CONTENT_CHARS
    } else {
        0
    };
    let mut clean_results = Vec::with_capacity(raw_results.len().min(count));
    for item in raw_results.iter().take(count) {
        let Some(obj) = item.as_object() else {
            continue;
        };
        let url_raw = obj
            .get("url")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .trim();
        let url_lower = url_raw.to_ascii_lowercase();
        if !(url_lower.starts_with("http://") || url_lower.starts_with("https://")) {
            continue;
        }
        let url = truncate_chars(url_raw, MAX_URL_CHARS);
        let title_raw = obj
            .get("title")
            .and_then(|v| v.as_str())
            .unwrap_or_default();
        let title = {
            let t = truncate_chars(title_raw, MAX_TITLE_CHARS);
            if t.is_empty() { url.clone() } else { t }
        };
        let snippet = truncate_chars(
            obj.get("snippet")
                .and_then(|v| v.as_str())
                .unwrap_or_default(),
            MAX_SNIPPET_CHARS,
        );
        let summary_raw = obj
            .get("summary")
            .and_then(|v| v.as_str())
            .unwrap_or_default();
        let summary = if summary_raw.trim().is_empty() {
            snippet.clone()
        } else {
            truncate_chars(summary_raw, MAX_SUMMARY_CHARS)
        };
        let rerank_score = obj
            .get("rerank_score")
            .and_then(|v| v.as_f64())
            .filter(|v| v.is_finite())
            .map(|v| v.clamp(0.0, 10.0))
            .unwrap_or(0.0);

        let mut hit = json!({
            "title": title,
            "url": url,
            "snippet": snippet,
            "summary": summary,
            "rerank_score": rerank_score,
        });
        if let Some(raw) = obj
            .get("content")
            .and_then(Value::as_str)
            .filter(|s| content_left > 0 && !s.trim().is_empty())
        {
            let content = truncate_chars(raw, content_left.min(MAX_SEARCH_CONTENT_CHARS));
            content_left -= content.chars().count();
            hit["content"] = Value::String(content);
        }
        clean_results.push(hit);
    }
    clean_results
}

/// `POST /v1/tools/fetch` — Authenticated cloud clean-Markdown fetch powered by DeepSeek Fetch API.
pub async fn web_fetch(
    State(state): State<AppState>,
    MaybeConnectInfo(peer_addr): MaybeConnectInfo,
    headers: HeaderMap,
    Json(req): Json<FetchProxyReq>,
) -> (StatusCode, Json<Value>) {
    let session = match require_auth(&state, &headers).await {
        Ok(s) => s,
        Err(resp) => return resp,
    };

    if state.config.deepseek_search_api_key.is_empty()
        || state.config.deepseek_search_api_base.is_empty()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "fetch_unconfigured",
                "message": "云端网页读取未配置"
            })),
        );
    }

    if let Err(resp) = check_tool_rate_limits(
        &state,
        &headers,
        peer_addr,
        &session.user.uid,
        "fetch",
        12.0,
        0.25,
        24.0,
        0.5,
    ) {
        return resp;
    }

    let raw_url = req.url.trim();
    if raw_url.is_empty() || raw_url.chars().count() > MAX_URL_CHARS {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "invalid_target_url",
                "message": "请提供有效的公开网页链接"
            })),
        );
    }

    // Strict SSRF block on target URL: ALWAYS disallow private/loopback/link-local/metadata hosts.
    let validated_target = match sol_safety::validate_outbound_url(raw_url, false) {
        Ok(valid) => valid.to_string(),
        Err(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({
                    "ok": false,
                    "error": "invalid_target_url",
                    "message": "安全拦截：仅允许读取公开的 http/https 网页链接"
                })),
            );
        }
    };

    let endpoint = format!(
        "{}/v1/tools/fetch",
        state.config.deepseek_search_api_base.trim_end_matches('/')
    );
    if sol_safety::validate_outbound_url(&endpoint, state.config.allow_loopback_outbound_urls)
        .is_err()
    {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "ok": false,
                "error": "fetch_unconfigured",
                "message": "云端网页读取地址无效"
            })),
        );
    }

    let _permit = match tokio::time::timeout(
        SEMAPHORE_WAIT_TIMEOUT,
        state.search_proxy_sem.clone().acquire_owned(),
    )
    .await
    {
        Ok(Ok(p)) => p,
        _ => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({
                    "ok": false,
                    "error": "fetch_busy",
                    "message": "云端网页读取正忙，请稍后重试"
                })),
            );
        }
    };

    let started = Instant::now();
    let upstream_resp = match state
        .search_http_client
        .post(&endpoint)
        .bearer_auth(&state.config.deepseek_search_api_key)
        .header("Accept", "application/json")
        .timeout(FETCH_TIMEOUT)
        .json(&json!({ "url": validated_target }))
        .send()
        .await
    {
        Ok(r) => r,
        Err(err) => {
            let (status, code) = if err.is_timeout() {
                (StatusCode::GATEWAY_TIMEOUT, "fetch_upstream_timeout")
            } else {
                (StatusCode::BAD_GATEWAY, "fetch_upstream_failed")
            };
            tracing::warn!(error_code = code, "deepseek fetch proxy request failed");
            return (
                status,
                Json(json!({
                    "ok": false,
                    "error": code,
                    "message": "云端网页读取暂时不可用"
                })),
            );
        }
    };

    if !upstream_resp.status().is_success() {
        tracing::warn!(
            upstream_status = upstream_resp.status().as_u16(),
            "deepseek fetch proxy non-2xx"
        );
        return (
            StatusCode::BAD_GATEWAY,
            Json(json!({
                "ok": false,
                "error": "fetch_upstream_failed",
                "message": "云端网页读取返回异常"
            })),
        );
    }

    let body = match read_bounded_json(upstream_resp, MAX_UPSTREAM_BODY_BYTES).await {
        Ok(v) => v,
        Err(code) => {
            tracing::warn!(error_code = code, "deepseek fetch proxy body parse failed");
            return (
                StatusCode::BAD_GATEWAY,
                Json(json!({
                    "ok": false,
                    "error": "fetch_upstream_failed",
                    "message": "云端网页内容解析失败"
                })),
            );
        }
    };

    let title = truncate_chars(
        body.get("title")
            .and_then(|v| v.as_str())
            .unwrap_or_default(),
        MAX_TITLE_CHARS,
    );
    let content = truncate_chars(
        body.get("content")
            .or_else(|| body.get("markdown"))
            .or_else(|| body.get("text"))
            .and_then(|v| v.as_str())
            .unwrap_or_default(),
        MAX_FETCH_CONTENT_CHARS,
    );
    let elapsed_ms = started.elapsed().as_millis() as u64;

    (
        StatusCode::OK,
        Json(json!({
            "ok": !content.is_empty(),
            "provider": "deepseek",
            "elapsed_ms": elapsed_ms,
            "url": validated_target,
            "title": title,
            "content": content,
        })),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn upstream_body_limit_counts_bytes_before_parsing() {
        let body = r#"{"results":[{"content":"酒店"}]}"#;
        let response = || reqwest::Response::from(axum::http::Response::new(body));
        let parsed = read_bounded_json(response(), body.len()).await.unwrap();
        assert_eq!(parsed["results"][0]["content"], "酒店");
        assert_eq!(
            read_bounded_json(response(), body.len() - 1)
                .await
                .unwrap_err(),
            "upstream_response_too_large"
        );
    }

    #[test]
    fn text_search_only_requests_and_returns_content_on_opt_in() {
        let mut request = json!({"query": " 许昌酒店 ", "extra": "ignored"});
        let response = json!({"results": [{
            "url": "https://example.org/", "title": "客房", "snippet": "简介",
            "content": "  正文  ", "extra": "ignored"
        }]});
        for opt_in in [None, Some(false), Some(true)] {
            if let Some(flag) = opt_in {
                request["need_content"] = json!(flag);
            }
            let parsed: SearchProxyReq = serde_json::from_value(request.clone()).unwrap();
            let mut expected = json!({"query": "许昌酒店", "count": 5});
            let mut hit = json!({
                "url": "https://example.org/", "title": "客房", "snippet": "简介",
                "summary": "简介", "rerank_score": 0.0
            });
            if opt_in == Some(true) {
                expected["need_content"] = json!(true);
                hit["content"] = json!("正文");
            }
            assert_eq!(search_payload(&parsed, 5), expected);
            assert_eq!(
                clean_search_results(&response, 5, parsed.need_content),
                vec![hit]
            );
        }
        request["need_content"] = json!("false");
        assert!(serde_json::from_value::<SearchProxyReq>(request).is_err());
    }

    #[test]
    fn content_budget_preserves_unicode_and_keeps_remaining_links() {
        let full = "房".repeat(MAX_SEARCH_CONTENT_CHARS + 1);
        let mut items = vec![
            json!({"url": "file:///x", "content": full}),
            json!({"url": "https://example.org/1", "content": "  "}),
            json!({"url": "https://example.org/2", "content": ["wrong type"]}),
            json!({"url": "https://example.org/3", "content": "房价"}),
        ];
        for i in items.len()..MAX_RESULTS {
            items.push(json!({"url": format!("https://example.org/{i}"), "content": full}));
        }
        let hits = clean_search_results(&json!({"results": items}), MAX_RESULTS, true);
        assert_eq!(hits.len(), MAX_RESULTS - 1);
        assert!(hits[0].get("content").is_none());
        assert!(hits[1].get("content").is_none());
        assert_eq!(hits[2]["content"], "房价");
        assert_eq!(
            hits[3]["content"].as_str().unwrap().chars().count(),
            MAX_SEARCH_CONTENT_CHARS
        );
        let used: usize = hits
            .iter()
            .filter_map(|hit| hit["content"].as_str())
            .map(|s| s.chars().count())
            .sum();
        assert_eq!(used, MAX_TOTAL_SEARCH_CONTENT_CHARS);
        assert!(hits.last().unwrap().get("content").is_none());
    }
}
