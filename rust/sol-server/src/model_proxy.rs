//! Sub2 handles all charging. This single-alias transport verifies the stream.
//! No provider error, metadata or response header
//! is serialized to clients. User-visible text and function arguments are data.
//!
//! Live SSE releases sanitized deltas on event boundaries. A separate, bounded
//! worker finishes usage processing even if the Android client disconnects.
use axum::{
    body::{Body, Bytes},
    http::{StatusCode, header},
    response::Response,
};
use serde_json::{Value, json};
use std::{
    collections::HashSet,
    sync::{Arc, OnceLock},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncWriteExt, DuplexStream},
    sync::oneshot,
    time::timeout,
};
use tokio_util::io::ReaderStream;
use uuid::Uuid;

pub const MAX_BODY_BYTES: usize = 1024 * 1024;
const MAX_REPLY_BYTES: usize = 8 * 1024 * 1024;
// Limit wire overhead separately from the retained model content and individual events.
const MAX_STREAM_BYTES: usize = 64 * 1024 * 1024;
const MAX_FRAME_BYTES: usize = 2 * 1024 * 1024;
// The ingress waits 200 seconds for the first response. The live stream
// sends heartbeats once open, with a separate upper bound on its lifetime.
const READ_TIMEOUT: Duration = Duration::from_secs(180);
const BUFFERED_TIMEOUT: Duration = Duration::from_secs(170);
const STREAM_TIMEOUT: Duration = Duration::from_secs(25 * 60);
const MAX_CALLS: usize = 128;
const MAX_IMAGES: usize = 6;

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub struct ProxyError {
    pub code: &'static str,
    pub status: StatusCode,
}

const INVALID: ProxyError = ProxyError {
    code: "invalid_request",
    status: StatusCode::BAD_REQUEST,
};
const TOO_LARGE: ProxyError = ProxyError {
    code: "request_too_large",
    status: StatusCode::PAYLOAD_TOO_LARGE,
};
const DISABLED: ProxyError = ProxyError {
    code: "model_unavailable",
    status: StatusCode::SERVICE_UNAVAILABLE,
};
const FAILED: ProxyError = ProxyError {
    code: "completion_failed",
    status: StatusCode::BAD_GATEWAY,
};
const TIMED_OUT: ProxyError = ProxyError {
    code: "completion_timeout",
    status: StatusCode::GATEWAY_TIMEOUT,
};
const TRUNCATED: ProxyError = ProxyError {
    code: "completion_truncated",
    status: StatusCode::BAD_GATEWAY,
};
type Result<T> = std::result::Result<T, ProxyError>;

fn transport_error(error: reqwest::Error) -> ProxyError {
    if error.is_timeout() {
        TIMED_OUT
    } else if error.is_body() || error.is_decode() {
        TRUNCATED
    } else {
        FAILED
    }
}

// Deliberately no Debug or Serialize for request and completion payloads.
pub struct Prepared {
    catalog_route: bool,
    private: Option<PrivateRoute>,
    pub max_input_tokens: u64,
    pub max_output_tokens: u64,
    body: Value,
    alias: String,
    stream: bool,
    tools: HashSet<String>,
    require_tool: bool,
    parallel: bool,
}

#[cfg_attr(not(test), allow(dead_code))]
pub struct Completion {
    pub reply: Response,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cached_tokens: u64,
}

impl Prepared {
    pub fn is_stream(&self) -> bool {
        self.stream
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Usage {
    pub input_tokens: u64,
    pub output_tokens: u64,
    /// A subset of input_tokens. Zero if the provider supplies no cache evidence.
    pub cached_tokens: u64,
}

pub struct Live {
    pub reply: Response,
    pub settlement: oneshot::Receiver<Result<Usage>>,
}

fn require(valid: bool) -> Result<()> {
    if valid { Ok(()) } else { Err(INVALID) }
}

fn fields(v: &Value, allowed: &[&str]) -> Result<()> {
    let obj = v.as_object().ok_or(INVALID)?;
    require(obj.keys().all(|key| allowed.contains(&key.as_str())))
}

fn ident(s: &str, limit: usize) -> bool {
    !s.is_empty()
        && s.len() <= limit
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

fn function_name(function: &Value) -> Result<&str> {
    function["name"]
        .as_str()
        .filter(|s| ident(s, 64))
        .ok_or(INVALID)
}

// Parameters are JSON schema data, never interpreted by the transport.
// Only document-local references are supported.
fn schema(value: &Value, depth: usize) -> Result<()> {
    require(depth <= 32)?;
    if let Some(obj) = value.as_object() {
        for (key, v) in obj {
            if matches!(key.as_str(), "$ref" | "$dynamicRef" | "$recursiveRef") {
                require(v.as_str().is_some_and(|s| s.starts_with('#')))?;
            }
            schema(v, depth + 1)?;
        }
    } else if let Some(arr) = value.as_array() {
        for v in arr {
            schema(v, depth + 1)?;
        }
    }
    Ok(())
}

fn tools(body: &Value) -> Result<(HashSet<String>, bool)> {
    let mut names = HashSet::new();
    if let Some(list) = body.get("tools") {
        let list = list.as_array().ok_or(INVALID)?;
        require(!list.is_empty() && list.len() <= MAX_CALLS)?;
        for entry in list {
            fields(entry, &["type", "function"])?;
            require(entry["type"] == "function")?;
            let f = &entry["function"];
            fields(f, &["name", "description", "parameters", "strict"])?;
            require(names.insert(function_name(f)?.to_owned()))?;
            require(
                f.get("description").is_none_or(Value::is_string)
                    && f.get("strict").is_none_or(Value::is_boolean),
            )?;
            if let Some(params) = f.get("parameters") {
                require(params.is_object())?;
                schema(params, 0)?;
            }
        }
    }
    let mut required = false;
    if let Some(choice) = body.get("tool_choice") {
        match choice.as_str() {
            Some("none") => names.clear(),
            Some("auto") => require(!names.is_empty())?,
            Some("required") => {
                require(!names.is_empty())?;
                required = true;
            }
            None => {
                fields(choice, &["type", "function"])?;
                require(choice["type"] == "function")?;
                fields(&choice["function"], &["name"])?;
                let name = function_name(&choice["function"])?;
                require(names.contains(name))?;
                names.retain(|n| n == name);
                required = true;
            }
            _ => return Err(INVALID),
        }
    }
    Ok((names, required))
}

// Validate a base64 data URI in-place. Only inspect the magic bytes needed
// for format discrimination. Never open a path, fetch a URL or decode pixels.
fn inline_image(image: &Value) -> Result<()> {
    fields(image, &["url", "detail"])?;
    if let Some(detail) = image.get("detail") {
        require(matches!(detail.as_str(), Some("low" | "high" | "auto")))?;
    }
    let (mime, encoded) = image["url"]
        .as_str()
        .ok_or(INVALID)?
        .split_once(";base64,")
        .ok_or(INVALID)?;
    let data = encoded.trim_end_matches('=');
    require(
        encoded.len() >= 16
            && encoded.len().is_multiple_of(4)
            && encoded.len() - data.len() <= 2
            && data
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'/'),
    )?;
    // A WebP RIFF file has 'WEBP' at bytes 8..12, which start partway
    // through the third base64 quartet.
    require(match mime {
        "data:image/jpeg" | "data:image/jpg" => data.starts_with("/9j/"),
        "data:image/png" => data.starts_with("iVBORw0KGgo"),
        "data:image/webp" => data.starts_with("UklGR") && data.get(11..16) == Some("XRUJQ"),
        _ => false,
    })
}

fn messages(body: &Value) -> Result<(usize, usize)> {
    let list = body["messages"].as_array().ok_or(INVALID)?;
    require(!list.is_empty() && list.len() <= 1024)?;
    let mut images = 0;
    let mut pending = HashSet::new();
    for msg in list {
        let role = msg["role"].as_str().ok_or(INVALID)?;
        if let Some(name) = msg.get("name") {
            require(name.as_str().is_some_and(|s| ident(s, 64)))?;
        }
        if role == "tool" {
            fields(msg, &["role", "name", "content", "tool_call_id"])?;
            let id = msg["tool_call_id"].as_str().ok_or(INVALID)?;
            require(pending.remove(id))?;
        } else {
            require(pending.is_empty())?;
        }
        match role {
            "tool" => {}
            "assistant" => {
                fields(
                    msg,
                    &["role", "name", "content", "tool_calls", "reasoning_content"],
                )?;
                require(msg.get("reasoning_content").is_none_or(Value::is_string))?;
                if let Some(calls) = msg.get("tool_calls") {
                    let calls = calls.as_array().ok_or(INVALID)?;
                    require(!calls.is_empty() && calls.len() <= MAX_CALLS)?;
                    for call in calls {
                        fields(call, &["id", "type", "function"])?;
                        let id = call["id"].as_str().ok_or(INVALID)?;
                        require(
                            call["type"] == "function" && ident(id, 128) && pending.insert(id),
                        )?;
                        let f = &call["function"];
                        fields(f, &["name", "arguments"])?;
                        function_name(f)?;
                        require(f["arguments"].is_string())?;
                    }
                }
                if msg["content"].is_null() {
                    require(!pending.is_empty())?;
                    continue;
                }
            }
            "developer" | "system" | "user" => fields(msg, &["role", "name", "content"])?,
            _ => return Err(INVALID),
        }
        let content = &msg["content"];
        if content.is_string() {
            continue;
        }
        let parts = content.as_array().ok_or(INVALID)?;
        require(!parts.is_empty() && parts.len() <= 128)?;
        for part in parts {
            match part["type"].as_str() {
                Some("text") => {
                    fields(part, &["type", "text"])?;
                    require(part["text"].is_string())?;
                }
                Some("image_url") if matches!(role, "user" | "tool") => {
                    fields(part, &["type", "image_url"])?;
                    images += 1;
                    require(images <= MAX_IMAGES)?;
                    inline_image(&part["image_url"])?;
                }
                _ => return Err(INVALID),
            }
        }
    }
    require(pending.is_empty())?;
    Ok((list.len(), images))
}

// Older mobile catalogs embed a static CLI prompt which advertises optional tools,
// including when the CLI did not register them. Match only the shipped text in
// the first system message. Preserve any leading/trailing app instructions, all
// conversation data, the exact tool allowlist, and the original billing limits.
fn align_mobile_instructions(body: &mut Value, tools: &HashSet<String>) {
    use sha2::{Digest, Sha256};
    const PREFIX: &str =
        "You are a coding agent running in the Codex CLI, a terminal-based coding assistant.";
    const PROMPT_BYTES: usize = 20902;
    const DIGEST: &str = "ebfcbdce4a6c353e85d6cde37e508b89c77a902bd27771c91caba5fd494bdb83";
    if tools.is_empty() || (tools.contains("update_plan") && tools.contains("apply_patch")) {
        return;
    }
    let Some(first) = body
        .get_mut("messages")
        .and_then(Value::as_array_mut)
        .and_then(|a| a.first_mut())
    else {
        return;
    };
    if first["role"] != "system" {
        return;
    }
    let Some(Value::String(text)) = first.get_mut("content") else {
        return;
    };
    let Some(start) = text.find(PREFIX) else {
        return;
    };
    let Some(original) = text.get(start..start + PROMPT_BYTES) else {
        return;
    };
    if format!("{:x}", Sha256::digest(original.as_bytes())) != DIGEST {
        return;
    }
    let revised = align_tool_hints(original, tools);
    if revised.len() <= original.len() {
        text.replace_range(start..start + PROMPT_BYTES, &revised);
    }
}

fn align_tool_hints(original: &str, tools: &HashSet<String>) -> String {
    let mut instructions = original.to_owned();
    if !tools.contains("update_plan") {
        if let Some((head, _)) = instructions.split_once("## `update_plan`") {
            instructions = head.trim_end().to_owned();
        }
        if let Some((head, tail)) = instructions.split_once("## Planning")
            && let Some((_, task)) = tail.split_once("## Task execution")
        {
            instructions = format!(
                "{head}## Planning\n\nKeep track of progress internally. Give concise progress updates as text. Call only functions in this request's tools list, using their exact names.\n\n## Task execution{task}"
            );
        }
    }
    if !tools.contains("apply_patch") {
        let edit = if tools.contains("exec_command") {
            "- For permitted edits, use the declared exec_command function with its cmd parameter. Only call exact tool names listed in this request."
        } else {
            "- Use only the exact available function names in this request for permitted edits."
        };
        instructions = instructions.replace(r#"- Use the `apply_patch` tool to edit files (NEVER try `applypatch` or `apply-patch`, only `apply_patch`): {"command":["apply_patch","*** Begin Patch\\n*** Update File: path/to/file.py\\n@@ def example():\\n- pass\\n+ return 123\\n*** End Patch"]}"#,edit).replace("after calling `apply_patch` on them", "after editing them").replace("modified files using `apply_patch`", "modified files");
    }
    instructions
}

/// Only called after the account service resolves an enabled catalog entry.
/// The loopback billing gateway maps these public names to provider models.
pub(super) fn prepare_catalog(body: Value, alias: &str, limit: u64) -> Result<Prepared> {
    let mut request = prepare(body, alias, limit)?;
    request.catalog_route = true;
    // Provider tool templates and system prompts can add thousands of tokens
    // even for a short message. Keep a bounded allowance only on catalog routes.
    request.max_input_tokens += 7168;
    Ok(request)
}

/// Also cap the raw HTTP request body at MAX_BODY_BYTES before deserialization.
/// The reservation ceiling is a byte-based safety margin, not a token quote.
/// Actual usage outside either bound fails closed before settlement.
pub fn prepare(mut body: Value, public_alias: &str, max_output_tokens: u64) -> Result<Prepared> {
    if max_output_tokens == 0
        || public_alias.trim().is_empty()
        || public_alias.len() > 96
        || public_alias.chars().any(char::is_control)
    {
        return Err(DISABLED);
    }
    fields(
        &body,
        &[
            "model",
            "messages",
            "tools",
            "tool_choice",
            "parallel_tool_calls",
            "reasoning_effort",
            "stream",
            "stream_options",
            "max_tokens",
            "max_completion_tokens",
            "temperature",
            "top_p",
            "frequency_penalty",
            "presence_penalty",
            "n",
            "stop",
            "response_format",
        ],
    )?;
    require(body["model"].as_str() == Some(public_alias))?;
    let bytes = serde_json::to_vec(&body).map_err(|_| INVALID)?.len();
    if bytes > MAX_BODY_BYTES {
        return Err(TOO_LARGE);
    }

    let (count, images) = messages(&body)?;
    let (tools, require_tool) = tools(&body)?;
    align_mobile_instructions(&mut body, &tools);
    require(body.get("n").is_none_or(|n| n.as_u64() == Some(1)))?;
    for (k, lo, hi) in [
        ("temperature", 0., 2.),
        ("top_p", 0., 1.),
        ("frequency_penalty", -2., 2.),
        ("presence_penalty", -2., 2.),
    ] {
        if let Some(n) = body.get(k) {
            require(n.as_f64().is_some_and(|n| n >= lo && n <= hi))?;
        }
    }
    if let Some(effort) = body.get("reasoning_effort") {
        match (public_alias, effort.as_str()) {
            // Automatic selection is a client setting, not a provider effort.
            ("go-gpt-6.3-astra", Some("auto")) => {
                body.as_object_mut()
                    .ok_or(INVALID)?
                    .remove("reasoning_effort");
            }
            ("go-gpt-6.3-astra", Some("max")) => (),
            (_, Some("none" | "minimal" | "low" | "medium" | "high" | "xhigh")) => (),
            _ => return Err(INVALID),
        }
    }
    if let Some(stop) = body.get("stop") {
        require(
            stop.is_string()
                || stop
                    .as_array()
                    .is_some_and(|s| (1..=4).contains(&s.len()) && s.iter().all(Value::is_string)),
        )?;
    }
    if let Some(format) = body.get("response_format") {
        fields(format, &["type"])?;
        require(matches!(
            format["type"].as_str(),
            Some("text" | "json_object")
        ))?;
    }
    let boolean = |k: &str, default| {
        body.get(k)
            .map_or(Ok(default), |v| v.as_bool().ok_or(INVALID))
    };
    let parallel = boolean("parallel_tool_calls", true)?;
    let stream = boolean("stream", false)?;
    if let Some(options) = body.get("stream_options") {
        fields(options, &["include_usage"])?;
        require(stream && options.get("include_usage").is_none_or(Value::is_boolean))?;
    }
    if stream {
        body["stream_options"] = json!({"include_usage":true});
    }
    let key = if body.get("max_completion_tokens").is_some() {
        require(body.get("max_tokens").is_none())?;
        "max_completion_tokens"
    } else {
        "max_tokens"
    };
    let limit = match body.get(key) {
        Some(n) => n
            .as_u64()
            .filter(|n| *n > 0)
            .ok_or(INVALID)?
            .min(max_output_tokens),
        None => max_output_tokens,
    };
    body[key] = Value::from(limit);
    let tool_count = body["tools"].as_array().map_or(0, Vec::len);
    Ok(Prepared {
        catalog_route: false,
        private: None,
        max_input_tokens: bytes as u64
            + 1024
            + 32 * count as u64
            + 64 * tool_count as u64
            + 32768 * images as u64,
        max_output_tokens: limit,
        body,
        alias: public_alias.to_owned(),
        stream,
        tools,
        require_tool,
        parallel,
    })
}

// The public model name is deliberate. Only identities derived from this
// server's own transport settings are protected. Do not block arbitrary URLs,
// strings that happen to look like keys, or the caller's other credentials.
// No Debug, Serialize, logging or persistent copies of routing data.
struct PrivateRoute {
    key: zeroize::Zeroizing<String>,
    hosts: Vec<String>,
    labels: Vec<String>,
}

impl PrivateRoute {
    fn new(url: &url::Url, key: &str, model: &str, alias: &str) -> Result<Self> {
        let host = url
            .domain()
            .ok_or(DISABLED)?
            .trim_end_matches('.')
            .to_ascii_lowercase();
        if host.is_empty() || key.is_empty() {
            return Err(DISABLED);
        }
        let mut hosts = vec![host.clone()];
        let mut labels = Vec::new();
        let public = format!("{model} {alias}").to_ascii_lowercase();
        let mut rest = host.as_str();
        // Strip conventional front-door labels only. Never promote a bare
        // public suffix, a model name, or a generic route segment to a brand.
        while let Some((label, domain)) = rest.split_once('.') {
            if !matches!(
                label,
                "api"
                    | "www"
                    | "gateway"
                    | "gw"
                    | "llm"
                    | "proxy"
                    | "openai"
                    | "chat"
                    | "ai"
                    | "v1"
                    | "v2"
                    | "api-gateway"
            ) {
                break;
            }
            if !domain.contains('.')
                || domain.split_once('.').is_some_and(|(p, _)| {
                    matches!(p, "co" | "ac" | "org" | "com" | "net" | "gov" | "edu")
                })
            {
                break;
            }
            hosts.push(domain.to_owned());
            rest = domain;
        }
        let label = rest.split('.').next().unwrap_or("");
        if label.len() >= 5
            && !public.contains(label)
            && !matches!(
                label,
                "api-gateway"
                    | "gateway"
                    | "cloud"
                    | "chatbot"
                    | "example"
                    | "provider"
                    | "service"
                    | "server"
                    | "proxy"
                    | "openai"
                    | "models"
                    | "model"
                    | "localhost"
                    | "endpoint"
                    | "router"
                    | "public"
                    | "regional"
                    | "studio"
                    | "default"
                    | "platform"
                    | "shared"
                    | "azure"
                    | "google"
                    | "amazonaws"
                    | "workers"
                    | "cloudflare"
                    | "inference"
            )
        {
            labels.push(label.to_owned());
        }
        Ok(Self {
            key: zeroize::Zeroizing::new(key.to_owned()),
            hosts,
            labels,
        })
    }

    // Return the leading bytes which cannot become a protected match in a
    // later delta. Exact credentials are case sensitive. Hostnames are not.
    fn cut(&self, text: &str, preceding: Option<u8>, done: bool) -> Result<usize> {
        fn joined(c: u8) -> bool {
            c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-')
        }
        fn prior(s: &str, pos: usize, prev: Option<u8>) -> Option<u8> {
            if pos == 0 {
                prev
            } else {
                Some(s.as_bytes()[pos - 1])
            }
        }
        fn partial(s: &str, needle: &str, prev: Option<u8>, boundary: bool) -> usize {
            let bytes = s.as_bytes();
            let needle = needle.as_bytes();
            for k in (1..=bytes.len().min(needle.len() - 1)).rev() {
                let pos = bytes.len() - k;
                if bytes[pos..] == needle[..k]
                    && (!boundary || !prior(s, pos, prev).is_some_and(joined))
                {
                    return pos;
                }
            }
            bytes.len()
        }
        valid(!text.contains(self.key.as_str()))?;
        let mut stop = if done {
            text.len()
        } else {
            partial(text, self.key.as_str(), preceding, false)
        };
        let lower = zeroize::Zeroizing::new(text.to_ascii_lowercase());
        for (needle, word) in self
            .hosts
            .iter()
            .map(|n| (n, false))
            .chain(self.labels.iter().map(|n| (n, true)))
        {
            for (pos, _) in lower.match_indices(needle.as_str()) {
                if prior(&lower, pos, preceding).is_some_and(joined) {
                    continue;
                }
                let after = &lower.as_bytes()[pos + needle.len()..];
                if after.first().copied().is_some_and(joined) {
                    continue;
                }
                // A different hostname may reuse the same label. A final
                // sentence period is punctuation, not a domain extension.
                if after.first() == Some(&b'.') && after.get(1).copied().is_some_and(joined) {
                    continue;
                }
                if !done && (after.is_empty() || after == b".") {
                    stop = stop.min(pos);
                    continue;
                }
                if word && prior(&lower, pos, preceding) == Some(b'.') {
                    continue;
                }
                return Err(rejected());
            }
            if !done {
                stop = stop.min(partial(&lower, needle, preceding, true));
            }
        }
        Ok(stop)
    }
}

// Decode one extra layer of ASCII JSON escapes without changing emitted
// strings. The outer event is already decoded by serde_json. In particular,
// arguments are themselves a JSON document, whose escapes can span events.
fn escaped_byte(bytes: &[u8], done: bool) -> Option<(u8, usize)> {
    let b = *bytes.first()?;
    if b == b'\\' {
        match bytes.get(1).copied() {
            None if !done => return None,
            Some(b'/' | b'\\' | b'"') => return Some((bytes[1], 2)),
            Some(b'u') => {
                let mut value = 0;
                for i in 2..6 {
                    let Some(&c) = bytes.get(i) else {
                        return done.then_some((b, 1));
                    };
                    let Some(d) = char::from(c).to_digit(16) else {
                        return Some((b, 1));
                    };
                    value = value * 16 + d;
                }
                if value < 128 {
                    return Some((value as u8, 6));
                }
            }
            _ => {}
        }
    }
    Some((b, 1))
}

#[derive(Default)]
struct Pending {
    raw: zeroize::Zeroizing<String>,
    previous: Option<u8>,
}

impl Pending {
    fn accept(&mut self, guard: Option<&PrivateRoute>, text: &str, done: bool) -> Result<String> {
        let Some(guard) = guard else {
            return Ok(text.to_owned());
        };
        let mut raw = std::mem::take(&mut self.raw);
        raw.push_str(text);
        let mut cut = guard.cut(&raw, self.previous, done)?;
        let mut last = None;
        if raw.as_bytes().contains(&b'\\') {
            let mut decoded = zeroize::Zeroizing::new(Vec::with_capacity(raw.len()));
            let mut i = 0;
            while let Some((byte, len)) = escaped_byte(&raw.as_bytes()[i..], done) {
                decoded.push(byte);
                i += len;
            }
            let view = std::str::from_utf8(&decoded).map_err(|_| rejected())?;
            let safe = guard.cut(view, self.previous, done)?;
            // Map the safe decoded prefix back to the exact original bytes.
            // No per-byte offset table and no rewriting of tool arguments.
            let mut position = 0;
            for _ in 0..safe {
                let (byte, len) =
                    escaped_byte(&raw.as_bytes()[position..], done).ok_or_else(|| rejected())?;
                if position + len > cut {
                    break;
                }
                position += len;
                last = Some(byte);
            }
            cut = position;
        } else if cut > 0 {
            last = Some(raw.as_bytes()[cut - 1]);
        }
        valid(!done || cut == raw.len())?;
        self.previous = last.or(self.previous);
        self.raw.push_str(raw.get(cut..).ok_or_else(|| rejected())?);
        Ok(raw[..cut].to_owned())
    }
}

struct Call {
    upstream_id: Option<String>,
    name: String,
    args: String,
    pending: Pending,
}

struct Decoder<'a> {
    request: &'a Prepared,
    content: Pending,
    upstream_id: Option<String>,
    upstream_model: Option<String>,
    public_id: String,
    created: u64,
    calls: Vec<Call>,
    finished: bool,
    has_text: bool,
    usage: Option<Usage>,
    provisional_usage: Option<Usage>,
    produced: usize,
    retained: usize,
    payload: Vec<u8>,
}

// Record the validation site only. Never log event bodies, request identifiers,
// tool arguments, model names or account data.
#[track_caller]
fn rejected() -> ProxyError {
    tracing::warn!(
        site = std::panic::Location::caller().line(),
        "managed_stream_rejected"
    );
    FAILED
}

#[track_caller]
fn valid(ok: bool) -> Result<()> {
    if ok { Ok(()) } else { Err(rejected()) }
}

// Omitted identities on later fragments are normal. Check any supplied identity
// before replacing it with our local alias/ID, including on usage-only trailers.
fn bind_identity(bound: &mut Option<String>, field: &Value) -> Result<()> {
    if field.is_null() {
        return Ok(());
    }
    let value = field.as_str().ok_or_else(|| rejected())?;
    valid(value.len() <= 256 && !value.trim().is_empty())?;
    match bound {
        Some(previous) => valid(previous == value),
        None => {
            *bound = Some(value.to_owned());
            Ok(())
        }
    }
}

impl Decoder<'_> {
    fn usage(&mut self, raw: &Value) -> Result<Value> {
        let input = raw["prompt_tokens"].as_u64().ok_or_else(|| rejected())?;
        let output = raw["completion_tokens"]
            .as_u64()
            .ok_or_else(|| rejected())?;
        let total = input.checked_add(output).ok_or_else(|| rejected())?;
        valid(
            input > 0
                && input <= self.request.max_input_tokens
                && output > 0
                && output <= self.request.max_output_tokens
                && raw
                    .get("total_tokens")
                    .is_none_or(|n| n.as_u64() == Some(total)),
        )?;
        fn optional(raw: &Value, key: &str) -> Result<Option<u64>> {
            raw.get(key).map(|n| n.as_u64().ok_or(FAILED)).transpose()
        }
        let details = &raw["prompt_tokens_details"];
        valid(details.is_null() || details.is_object())?;
        let hit = optional(raw, "prompt_cache_hit_tokens")?;
        let standard = optional(details, "cached_tokens")?;
        let miss = optional(raw, "prompt_cache_miss_tokens")?;
        let cached = hit.or(standard).unwrap_or(0);
        valid(
            cached <= input
                && hit.is_none_or(|n| n == cached)
                && standard.is_none_or(|n| n == cached)
                && miss.is_none_or(|n| {
                    n <= input && ((hit.is_none() && standard.is_none()) || n == input - cached)
                }),
        )?;
        let verified = Usage {
            input_tokens: input,
            output_tokens: output,
            cached_tokens: cached,
        };
        valid(self.usage.is_none_or(|previous| previous == verified))?;
        self.usage = Some(verified);
        let mut usage =
            json!({"prompt_tokens":input,"completion_tokens":output,"total_tokens":total});
        if hit.or(standard).is_some() {
            usage["prompt_tokens_details"] = json!({"cached_tokens":cached});
        }
        Ok(usage)
    }

    fn calls(&mut self, raw: &Value) -> Result<Value> {
        let parts = raw.as_array().ok_or_else(|| rejected())?;
        valid(parts.len() <= MAX_CALLS)?;
        // Parallel calls can first appear in reverse index order in one delta.
        // Keep fragments for each index in wire order; never fill gaps or infer owners.
        let mut parts: Vec<_> = parts.iter().collect();
        if self.request.stream && parts.len() > 1 {
            parts.sort_by_key(|part| part["index"].as_u64());
        }
        let mut clean = Vec::with_capacity(parts.len());
        for (position, part) in parts.into_iter().enumerate() {
            valid(
                part.is_object()
                    && part
                        .get("type")
                        .is_none_or(|t| t == "function" || t.is_null()),
            )?;
            let index = if self.request.stream {
                let n = part["index"].as_u64().ok_or_else(|| rejected())?;
                valid(n < MAX_CALLS as u64)?;
                n as usize
            } else {
                position
            };
            valid(index <= self.calls.len() && (index == 0 || self.request.parallel))?;
            let mut out = json!({"function":{}});
            if self.request.stream {
                out["index"] = json!(index);
            }
            if index == self.calls.len() {
                // Never forward provider IDs or opaque state. The synthetic ID
                // is used for both sides of the next chat history turn.
                out["id"] = json!(format!("call_{}", Uuid::new_v4().simple()));
                out["type"] = json!("function");
                self.calls.push(Call {
                    upstream_id: None,
                    name: String::new(),
                    args: String::new(),
                    pending: Pending::default(),
                });
            }
            let f = &part["function"];
            valid(f.is_object())?;
            if self.request.stream && !part["id"].is_null() && part["id"] != "" {
                bind_identity(&mut self.calls[index].upstream_id, &part["id"])?;
                valid(self.calls.iter().enumerate().all(|(i, other)| {
                    i == index || other.upstream_id != self.calls[index].upstream_id
                }))?;
            }
            let call = &mut self.calls[index];
            for (key, dst) in [("name", &mut call.name), ("arguments", &mut call.args)] {
                if !f[key].is_null() {
                    let text = f[key].as_str().ok_or_else(|| rejected())?;
                    // Count only bytes actually retained, independent of tool framing.
                    self.retained += text.len();
                    valid(self.retained <= MAX_REPLY_BYTES)?;
                    dst.push_str(text);
                    let value = if key == "arguments" {
                        call.pending.accept(
                            self.request.private.as_ref(),
                            text,
                            !self.request.stream,
                        )?
                    } else {
                        text.to_owned()
                    };
                    out["function"][key] = Value::String(value);
                }
            }
            // In live mode reject an unrecognized name before writing its first invalid fragment.
            valid(
                call.name.len() <= 64
                    && self.request.tools.iter().any(|declared| {
                        declared.starts_with(call.name.as_str())
                            && self
                                .request
                                .private
                                .as_ref()
                                .is_none_or(|g| g.cut(declared, None, true).is_ok())
                    }),
            )?;
            clean.push(out);
        }
        Ok(Value::Array(clean))
    }

    fn choice(&mut self, raw: &Value) -> Result<Value> {
        let stream = self.request.stream;
        valid(
            !self.finished
                && raw.is_object()
                && raw.get("index").is_none_or(|n| n.as_u64() == Some(0)),
        )?;
        let key = if stream { "delta" } else { "message" };
        let msg = &raw[key];
        valid(
            msg.is_object()
                && (msg["role"].is_null() || msg["role"] == "assistant")
                && msg["error"].is_null()
                && raw["error"].is_null(),
        )?;
        let mut clean = json!({});
        if !stream || msg["role"] == "assistant" {
            clean["role"] = json!("assistant");
        }
        let end = !stream || !raw["finish_reason"].is_null();
        if !msg["content"].is_null() || (end && !self.content.raw.is_empty()) {
            let text = if msg["content"].is_null() {
                ""
            } else {
                msg["content"].as_str().ok_or_else(|| rejected())?
            };
            self.has_text |= !text.is_empty();
            clean["content"] = Value::String(self.content.accept(
                self.request.private.as_ref(),
                text,
                end,
            )?);
        } else if !stream {
            clean["content"] = Value::Null;
        }
        if !msg["tool_calls"].is_null() {
            clean["tool_calls"] = self.calls(&msg["tool_calls"])?;
        }

        let mut out = json!({"index":0,"finish_reason":null});
        out[key] = clean;
        if !raw["finish_reason"].is_null() {
            let finish = raw["finish_reason"].as_str().ok_or_else(|| rejected())?;
            valid(matches!(
                finish,
                "stop" | "tool_calls" | "length" | "content_filter"
            ))?;
            if matches!(finish, "length" | "content_filter") {
                // Both interruptions can arrive before any visible text or
                // mid-call. Preserve the reason and require normal accounting,
                // but never complete a tool or expose a filtered final delta.
                let message = out[key].as_object_mut().ok_or_else(|| rejected())?;
                message.remove("tool_calls");
                if finish == "content_filter" {
                    message.remove("content");
                }
                out["finish_reason"] = Value::String(finish.to_owned());
            } else if self.calls.is_empty() {
                valid(finish != "tool_calls" && !self.request.require_tool && self.has_text)?;
                out["finish_reason"] = Value::String(finish.to_owned());
            } else {
                valid(matches!(finish, "stop" | "tool_calls"))?;
                for (index, call) in self.calls.iter_mut().enumerate() {
                    valid(
                        self.request.tools.contains(&call.name)
                            && serde_json::from_str::<Value>(&call.args)
                                .is_ok_and(|v| v.is_object()),
                    )?;
                    if !call.pending.raw.is_empty() {
                        let rest = call
                            .pending
                            .accept(self.request.private.as_ref(), "", true)?;
                        let msg = &mut out[key];
                        if msg["tool_calls"].is_null() {
                            msg["tool_calls"] = json!([]);
                        }
                        msg["tool_calls"]
                            .as_array_mut()
                            .ok_or_else(|| rejected())?
                            .push(json!({"index":index,"function":{"arguments":rest}}));
                    }
                }
                out["finish_reason"] = json!("tool_calls");
            }
            self.finished = true;
        }
        Ok(out)
    }

    fn event(&mut self, data: &[u8]) -> Result<()> {
        let raw: Value = serde_json::from_slice(data).map_err(|_| rejected())?;
        valid(raw.is_object() && raw["error"].is_null())?;
        if self.request.stream {
            // Some Responses relays add a local assistant/whitespace prelude with
            // a temporary resp- ID before the first upstream resp_ event.
            // Ignore only this empty prelude, never a content or tool fragment.
            let delta = &raw["choices"][0]["delta"];
            if self.request.catalog_route
                && self.upstream_id.is_none()
                && raw["id"].as_str().is_some_and(|id| id.starts_with("resp-"))
                && raw["usage"].is_null()
                && raw["choices"].as_array().is_some_and(|a| a.len() == 1)
                && raw["choices"][0]["finish_reason"].is_null()
                && raw["choices"][0]["error"].is_null()
                && raw["choices"][0].get("index").is_none_or(|v| v == 0)
                && delta
                    .as_object()
                    .is_some_and(|d| d.keys().all(|k| matches!(k.as_str(), "role" | "content")))
                && (delta["role"].is_null() || delta["role"] == "assistant")
                && (delta["content"].is_null()
                    || delta["content"]
                        .as_str()
                        .is_some_and(|s| s.trim().is_empty()))
            {
                bind_identity(&mut self.upstream_model, &raw["model"])?;
                return Ok(());
            }
            bind_identity(&mut self.upstream_id, &raw["id"])?;
            bind_identity(&mut self.upstream_model, &raw["model"])?;
        }
        let choices = raw["choices"].as_array().ok_or_else(|| rejected())?;
        let clean_choices = if self.finished {
            valid(self.request.stream && !raw["usage"].is_null())?;
            // Some gateways retain a single empty choice in the usage trailer.
            // Exact equality forbids any additional data, even another finish.
            if !choices.is_empty() {
                valid(choices.as_slice() == [json!({"index":0,"delta":{},"finish_reason":null})])?;
            }
            Vec::new()
        } else {
            let [choice] = choices.as_slice() else {
                return Err(rejected());
            };
            vec![self.choice(choice)?]
        };
        let kind = if self.request.stream {
            "chat.completion.chunk"
        } else {
            "chat.completion"
        };
        let mut event = json!({"id":self.public_id, "object":kind, "created":self.created,
            "model":self.request.alias, "choices":clean_choices});
        if !raw["usage"].is_null() {
            let repeated = self.usage.is_some();
            let counts = self.usage(&raw["usage"])?;
            if let Some(prior) = self.provisional_usage {
                valid(Some(prior) == self.usage)?;
            }
            // A few relays include final counts on the tool fragment AND the
            // stop frame. Require matching final counts and emit them once.
            if !self.finished {
                valid(self.request.catalog_route && self.request.stream && !self.calls.is_empty())?;
                self.provisional_usage = self.usage.take();
            } else {
                event["usage"] = counts;
            }
            // Some gateways repeat the final counts after the stop chunk.
            // Only validated empty usage trailers may follow the finish.
            // Emit exactly one accounting record.
            if repeated {
                return Ok(());
            }
        }
        let bytes = serde_json::to_vec(&event).map_err(|_| rejected())?;
        self.produced += bytes.len() + if self.request.stream { 8 } else { 0 };
        let wire_limit = if self.request.stream {
            MAX_STREAM_BYTES
        } else {
            MAX_REPLY_BYTES
        };
        valid(self.produced + 16 <= wire_limit)?;
        if self.request.stream {
            self.payload.extend_from_slice(b"data: ");
        }
        self.payload.extend_from_slice(&bytes);
        if self.request.stream {
            self.payload.extend_from_slice(b"\n\n");
        }
        Ok(())
    }

    fn checked_usage(&self) -> Result<Usage> {
        valid(self.finished)?;
        self.usage.ok_or(FAILED)
    }
}

fn decoder(request: &Prepared) -> Decoder<'_> {
    Decoder {
        request,
        content: Pending::default(),
        upstream_id: None,
        upstream_model: None,
        public_id: format!("chatcmpl-{}", Uuid::new_v4().simple()),
        created: SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs(),
        calls: Vec::new(),
        finished: false,
        has_text: false,
        usage: None,
        provisional_usage: None,
        produced: 0,
        retained: 0,
        payload: Vec::new(),
    }
}

/// Framing is independent of HTTP chunk boundaries, including split UTF-8,
/// CRLF, multi-line data, comments, and a terminal event without a final LF.
#[derive(Default)]
struct Framing {
    started: bool,
    cr: bool,
    done: bool,
    received: usize,
    line: Vec<u8>,
    data: Vec<u8>,
}

impl Framing {
    fn boundary(&mut self, decoder: &mut Decoder<'_>) -> Result<()> {
        let line = std::str::from_utf8(&self.line).map_err(|_| rejected())?;
        let line = if self.started {
            line
        } else {
            self.started = true;
            line.trim_start_matches('\u{feff}')
        };
        if line.is_empty() {
            if !self.data.is_empty() {
                valid(!self.done)?;
                if self.data.trim_ascii() == b"[DONE]" {
                    decoder.checked_usage()?;
                    self.done = true;
                    decoder.payload.extend_from_slice(b"data: [DONE]\n\n");
                } else {
                    decoder.event(&self.data)?;
                }
                self.data.clear();
            }
        } else if let Some(value) = line.strip_prefix("data:") {
            valid(!self.done)?;
            self.data
                .extend_from_slice(value.strip_prefix(' ').unwrap_or(value).as_bytes());
            self.data.push(b'\n');
        } else if let Some(value) = line.strip_prefix("event:") {
            valid(matches!(value.trim(), "message" | "chat.completion.chunk"))?;
        } else {
            valid(line.starts_with(':') || line.starts_with("id:") || line.starts_with("retry:"))?;
        }
        self.line.clear();
        Ok(())
    }

    fn push(&mut self, bytes: &[u8], decoder: &mut Decoder<'_>) -> Result<()> {
        valid(bytes.len() <= MAX_STREAM_BYTES - self.received)?;
        self.received += bytes.len();
        for &b in bytes {
            if self.cr && b == b'\n' {
                self.cr = false;
                continue;
            }
            self.cr = b == b'\r';
            if self.cr || b == b'\n' {
                self.boundary(decoder)?;
            } else {
                valid(self.line.len() + self.data.len() < MAX_FRAME_BYTES)?;
                self.line.push(b);
            }
        }
        Ok(())
    }

    fn close(&mut self, decoder: &mut Decoder<'_>) -> Result<()> {
        if !self.line.is_empty() {
            self.boundary(decoder)?;
        }
        self.boundary(decoder)?;
        if self.done { Ok(()) } else { Err(TRUNCATED) }
    }
}

fn decode(request: &Prepared, bytes: &[u8]) -> Result<Completion> {
    valid(!bytes.is_empty() && bytes.len() <= MAX_REPLY_BYTES)?;
    let mut decoder = decoder(request);
    let mime = if request.stream {
        let mut frames = Framing::default();
        frames.push(bytes, &mut decoder)?;
        frames.close(&mut decoder)?;
        "text/event-stream; charset=utf-8"
    } else {
        decoder.event(bytes)?;
        "application/json"
    };
    let Usage {
        input_tokens,
        output_tokens,
        cached_tokens,
    } = decoder.checked_usage()?;
    // No upstream header collection is available at this boundary.
    let reply = Response::builder()
        .header(header::CONTENT_TYPE, mime)
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(decoder.payload))
        .map_err(|_| FAILED)?;
    Ok(Completion {
        reply,
        input_tokens,
        output_tokens,
        cached_tokens,
    })
}

#[cfg(test)]
pub fn simulated(request: Prepared, response: &[u8]) -> Result<Completion> {
    decode(&request, response)
}

// The only cleartext destination is the local, isolated Sub2API gateway.
// This string is compared before any URL decoding or normalization.
pub(super) const SUB2_LOOPBACK: &str = "http://127.0.0.1:19465/v1/chat/completions";

// Unit tests may only send requests to their own bound loopback fixture.
// A developer workstation can already have a tunnel on the production port.
#[cfg(test)]
pub(super) static SUB2_FIXTURE_PORT: OnceLock<u16> = OnceLock::new();

fn redactions(value: &str) -> Result<Vec<url::Url>> {
    if value.is_empty() || value.len() > 2048 {
        return Err(DISABLED);
    }
    value
        .split(',')
        .map(|s| {
            let host = s.trim();
            if !host.contains('.')
                || !host
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
            {
                return Err(DISABLED);
            }
            let u = url::Url::parse(&format!("https://{host}/")).map_err(|_| DISABLED)?;
            u.domain().ok_or(DISABLED)?;
            Ok(u)
        })
        .collect()
}
pub(super) fn redaction_configured() -> bool {
    redactions(&std::env::var("SOL_MODELS_REDACT_HOSTS").unwrap_or_default()).is_ok()
}

fn private_route(url: &url::Url, key: &str, model: &str, alias: &str) -> Result<PrivateRoute> {
    if url.as_str() != SUB2_LOOPBACK {
        return PrivateRoute::new(url, key, model, alias);
    }
    let sources = redactions(&std::env::var("SOL_MODELS_REDACT_HOSTS").unwrap_or_default())?;
    let mut filter = PrivateRoute::new(&sources[0], key, model, alias)?;
    for source in &sources[1..] {
        let other = PrivateRoute::new(source, key, model, alias)?;
        filter.hosts.extend(other.hosts);
        filter.labels.extend(other.labels);
    }
    filter.hosts.push("127.0.0.1:19465".into());
    Ok(filter)
}
fn provider_url(endpoint: &str) -> Result<url::Url> {
    if endpoint == SUB2_LOOPBACK {
        return url::Url::parse(SUB2_LOOPBACK).map_err(|_| DISABLED);
    }
    let url = sol_safety::validate_outbound_url(endpoint, false).map_err(|_| DISABLED)?;
    if !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || url.domain().is_none()
        || !url.path().ends_with("/chat/completions")
    {
        return Err(DISABLED);
    }
    Ok(url)
}

// Validate every fresh DNS result at the connector. Existing pooled TLS
// connections stay pinned to their already checked destinations. Never keep
// provider credentials on the shared client.
struct PublicResolver;
impl reqwest::dns::Resolve for PublicResolver {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        Box::pin(async move {
            let addresses: Vec<_> = timeout(
                Duration::from_secs(5),
                tokio::net::lookup_host((name.as_str(), 0)),
            )
            .await??
            .collect();
            sol_safety::validate_resolved_ips(&addresses, false)
                .map_err(|_| std::io::Error::other("resolution failed"))?;
            Ok(Box::new(addresses.into_iter()) as reqwest::dns::Addrs)
        })
    }
}

fn pooled_client(endpoint: &str) -> Result<reqwest::Client> {
    static INTERNAL: OnceLock<Result<reqwest::Client>> = OnceLock::new();
    if endpoint == SUB2_LOOPBACK {
        return INTERNAL
            .get_or_init(|| {
                reqwest::Client::builder()
                    .no_proxy()
                    .referer(false)
                    .redirect(reqwest::redirect::Policy::none())
                    .retry(reqwest::retry::never())
                    .tcp_nodelay(true)
                    .tcp_keepalive(Duration::from_secs(30))
                    .pool_max_idle_per_host(64)
                    .pool_idle_timeout(Duration::from_secs(120))
                    .connect_timeout(Duration::from_secs(2))
                    .read_timeout(READ_TIMEOUT)
                    .timeout(BUFFERED_TIMEOUT)
                    .build()
                    .map_err(|_| FAILED)
            })
            .clone();
    }
    static CLIENT: OnceLock<Result<reqwest::Client>> = OnceLock::new();
    CLIENT
        .get_or_init(|| {
            reqwest::Client::builder()
                .https_only(true)
                .no_proxy()
                .referer(false)
                .redirect(reqwest::redirect::Policy::none())
                .retry(reqwest::retry::never())
                .dns_resolver(Arc::new(PublicResolver))
                .pool_max_idle_per_host(16)
                .pool_idle_timeout(Duration::from_secs(60))
                .connect_timeout(Duration::from_secs(10))
                .read_timeout(READ_TIMEOUT)
                .timeout(BUFFERED_TIMEOUT)
                .build()
                .map_err(|_| FAILED)
        })
        .clone()
}

// The managed and user-facing aliases share Sub2 billing. Only expose known
// categories. In particular, an upstream auth error is not a phone login error.
fn check_sub2_response(status: StatusCode) -> Result<()> {
    match status {
        StatusCode::OK => Ok(()),
        // Sub2 has no upstream available. Keep this distinct from an individual
        // user's quota and never replay the request or relay provider details.
        StatusCode::SERVICE_UNAVAILABLE => Err(ProxyError {
            code: "managed_capacity_unavailable",
            status,
        }),
        StatusCode::PAYMENT_REQUIRED => Err(ProxyError {
            code: "insufficient_quota",
            status,
        }),
        StatusCode::TOO_MANY_REQUESTS => Err(ProxyError {
            code: "rate_limited",
            status,
        }),
        StatusCode::PAYLOAD_TOO_LARGE => Err(TOO_LARGE),
        StatusCode::REQUEST_TIMEOUT | StatusCode::GATEWAY_TIMEOUT => Err(TIMED_OUT),
        StatusCode::BAD_REQUEST | StatusCode::UNPROCESSABLE_ENTITY => Err(INVALID),
        _ => Err(FAILED),
    }
}

// Sub2 also returns 403 for a depleted wallet. Only classify the specific
// loopback billing envelope. A key/permission failure is not a request to pay.
pub(super) fn sub2_credit_exhausted(body: &[u8]) -> bool {
    let Ok(envelope) = serde_json::from_slice::<Value>(body) else {
        return false;
    };
    // The API-key precheck uses a flat code. Later, the billing middleware
    // uses a nested envelope instead. Both are HTTP 403 on the same route.
    if let Some(code) = envelope.get("code") {
        return code == "INSUFFICIENT_BALANCE" && envelope.get("error").is_none();
    }
    let error = &envelope["error"];
    error["type"] == "billing_error"
        && error["message"]
            .as_str()
            .is_some_and(|s| s.trim().eq_ignore_ascii_case("insufficient balance"))
}

async fn sub2_forbidden(mut response: reqwest::Response) -> ProxyError {
    const MAX: usize = 4096;
    if response.content_length().is_some_and(|n| n > MAX as u64) {
        return FAILED;
    }
    let read = async {
        let mut body = Vec::new();
        while let Some(chunk) = response.chunk().await.map_err(transport_error)? {
            if chunk.len() > MAX - body.len() {
                return Err(FAILED);
            }
            body.extend_from_slice(&chunk);
        }
        Ok(sub2_credit_exhausted(&body))
    };
    if matches!(timeout(Duration::from_secs(2), read).await, Ok(Ok(true))) {
        ProxyError {
            status: StatusCode::PAYMENT_REQUIRED,
            code: "insufficient_quota",
        }
    } else {
        FAILED
    }
}

fn upstream_body(request: &mut Prepared, model: &str) -> Result<Vec<u8>> {
    request.body["model"] = Value::String(model.to_owned());
    // prepare adds stream_options and a token cap. Enforce the same limit
    // on the exact bytes to be sent, including the private model name.
    let body = serde_json::to_vec(&request.body).map_err(|_| INVALID)?;
    request.body = Value::Null;
    if body.len() > MAX_BODY_BYTES {
        return Err(TOO_LARGE);
    }
    Ok(body)
}

/// All three transport settings must be supplied by the server. The endpoint
/// is public HTTPS or the exact server-local Sub2API address.
async fn open(
    request: &mut Prepared,
    endpoint: &str,
    upstream_model: &str,
    api_key: &str,
) -> Result<reqwest::Response> {
    if upstream_model.is_empty()
        || (upstream_model == request.alias
            && !(request.catalog_route && endpoint == SUB2_LOOPBACK))
        || upstream_model.len() > 256
        || upstream_model.chars().any(char::is_control)
        || api_key.is_empty()
        || !api_key.bytes().all(|b| b.is_ascii_graphic())
    {
        return Err(DISABLED);
    }
    let url = provider_url(endpoint)?;
    request.private = Some(private_route(
        &url,
        api_key,
        upstream_model,
        &request.alias,
    )?);
    #[cfg(test)]
    let url = if endpoint == SUB2_LOOPBACK {
        let mut fixture = url;
        let port = *SUB2_FIXTURE_PORT.get().ok_or(DISABLED)?;
        fixture.set_port(Some(port)).map_err(|_| DISABLED)?;
        fixture
    } else {
        url
    };
    let client = pooled_client(endpoint)?;
    let expected = if request.stream {
        "text/event-stream"
    } else {
        "application/json"
    };
    let body = upstream_body(request, upstream_model)?;
    let response = client
        .post(url)
        .timeout(if request.stream {
            STREAM_TIMEOUT
        } else {
            BUFFERED_TIMEOUT
        })
        .bearer_auth(api_key)
        .header(header::ACCEPT, expected)
        .header(header::ACCEPT_ENCODING, "identity")
        .header(header::CONTENT_TYPE, "application/json")
        .body(body)
        .send()
        .await
        .map_err(transport_error)?;
    if endpoint == SUB2_LOOPBACK {
        if response.status() == StatusCode::FORBIDDEN {
            return Err(sub2_forbidden(response).await);
        }
        check_sub2_response(response.status())?;
    }
    let max_wire = if request.stream {
        MAX_STREAM_BYTES
    } else {
        MAX_REPLY_BYTES
    };
    valid(
        response.status() == StatusCode::OK
            && response
                .content_length()
                .is_none_or(|n| n <= max_wire as u64)
            && response
                .headers()
                .get(header::CONTENT_TYPE)
                .and_then(|h| h.to_str().ok())
                .and_then(|s| s.split(';').next())
                .is_some_and(|s| s.trim().eq_ignore_ascii_case(expected)),
    )?;
    Ok(response)
}

pub async fn complete(
    mut request: Prepared,
    endpoint: &str,
    upstream_model: &str,
    api_key: &str,
) -> Result<Completion> {
    let mut response = open(&mut request, endpoint, upstream_model, api_key).await?;
    let mut raw = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(transport_error)? {
        valid(chunk.len() <= MAX_REPLY_BYTES - raw.len())?;
        raw.extend_from_slice(&chunk);
    }
    decode(&request, &raw)
}

enum Upstream {
    Http(reqwest::Response),
    #[cfg(test)]
    Fixture(tokio::sync::mpsc::Receiver<Bytes>),
}

impl Upstream {
    async fn next(&mut self) -> Result<Option<Bytes>> {
        match self {
            Self::Http(response) => response.chunk().await.map_err(transport_error),
            #[cfg(test)]
            Self::Fixture(chunks) => Ok(chunks.recv().await),
        }
    }
}

const QUEUE_BYTES: usize = 64 * 1024;
const SSE_FAILURE: &[u8] =
    b"data: {\"error\":{\"code\":\"completion_failed\",\"message\":\"completion_failed\"}}\n\n";

const SSE_TIMEOUT: &[u8] =
    b"data: {\"error\":{\"code\":\"completion_timeout\",\"message\":\"completion_timeout\"}}\n\n";
const SSE_TRUNCATED: &[u8] =
    b"data: {\"error\":{\"code\":\"completion_truncated\",\"message\":\"completion_truncated\"}}\n\n";

/// Backpressure is bounded in bytes and time. Once the client has gone away
/// or stopped consuming, discard only downstream output and still read usage.
async fn deliver(writer: &mut Option<DuplexStream>, bytes: &[u8]) {
    if let Some(pipe) = writer {
        if !bytes.is_empty()
            && !matches!(
                timeout(Duration::from_secs(15), pipe.write_all(bytes)).await,
                Ok(Ok(()))
            )
        {
            *writer = None;
        }
    }
}

async fn pump(
    request: Prepared,
    mut upstream: Upstream,
    writer: &mut Option<DuplexStream>,
    idle: Duration,
) -> Result<Usage> {
    let mut decoder = decoder(&request);
    let mut frames = Framing::default();
    let mut heartbeat = tokio::time::Instant::now() + idle;
    loop {
        // Preserve the in-flight read even across several ticks. Never relay private
        // provider comments. No synthetic model events, votes or usage are produced.
        let mut read = std::pin::pin!(upstream.next());
        let next = loop {
            tokio::select! {
                biased;
                chunk=&mut read=>break chunk?,
                _=tokio::time::sleep_until(heartbeat),if writer.is_some()=>{
                    deliver(writer,b": keep-alive\n\n").await;
                    heartbeat=tokio::time::Instant::now()+idle;
                }
            }
        };
        // HTTP chunks are arbitrary. Bound each batch of re-encoded events
        // independently of the stream's cumulative wire budget.
        if let Some(chunk) = next {
            for part in chunk.chunks(16 * 1024) {
                frames.push(part, &mut decoder)?;
                if !decoder.payload.is_empty() {
                    deliver(writer, &decoder.payload).await;
                    decoder.payload.clear();
                    heartbeat = tokio::time::Instant::now() + idle;
                }
                if frames.done {
                    break;
                }
            }
        } else {
            frames.close(&mut decoder)?;
            deliver(writer, &decoder.payload).await;
        }
        if frames.done {
            return decoder.checked_usage();
        }
    }
}

fn live(request: Prepared, upstream: Upstream) -> Result<Live> {
    live_with_idle(request, upstream, Duration::from_secs(15))
}
fn live_with_idle(request: Prepared, upstream: Upstream, idle: Duration) -> Result<Live> {
    live_with_deadline(request, upstream, idle, STREAM_TIMEOUT)
}
fn live_with_deadline(
    request: Prepared,
    upstream: Upstream,
    idle: Duration,
    deadline: Duration,
) -> Result<Live> {
    require(request.stream)?;
    let (reader, writer) = tokio::io::duplex(QUEUE_BYTES);
    let (finish, settlement) = oneshot::channel();
    let reply = Response::builder()
        .header(header::CONTENT_TYPE, "text/event-stream; charset=utf-8")
        .header(header::CACHE_CONTROL, "no-store, no-transform")
        .header("x-accel-buffering", "no")
        .body(Body::from_stream(ReaderStream::new(reader)))
        .map_err(|_| FAILED)?;
    tokio::spawn(async move {
        let mut downstream = Some(writer);
        let result = timeout(deadline, pump(request, upstream, &mut downstream, idle))
            .await
            .unwrap_or(Err(TIMED_OUT));
        let _ = finish.send(result);
        if let Err(error) = result {
            let kind = match error {
                TIMED_OUT => "timeout",
                TRUNCATED => "truncated",
                _ => "response",
            };
            tracing::warn!(kind, "managed_stream_interrupted");
            // HTTP headers may already be committed. Do not imply success with [DONE].
            let frame = match error {
                TIMED_OUT => SSE_TIMEOUT,
                TRUNCATED => SSE_TRUNCATED,
                _ => SSE_FAILURE,
            };
            deliver(&mut downstream, frame).await;
        }
    });
    Ok(Live { reply, settlement })
}

/// The upstream records usage. A client disconnect cannot interrupt stream validation.
pub async fn stream(
    mut request: Prepared,
    endpoint: &str,
    upstream_model: &str,
    api_key: &str,
) -> Result<Live> {
    require(request.stream)?;
    let response = open(&mut request, endpoint, upstream_model, api_key).await?;
    live(request, Upstream::Http(response))
}

#[cfg(test)]
pub fn simulated_stream(request: Prepared, response: &[u8]) -> Result<Live> {
    valid(response.len() <= MAX_REPLY_BYTES)?;
    let (tx, rx) = tokio::sync::mpsc::channel(1);
    tx.try_send(Bytes::copy_from_slice(response))
        .map_err(|_| FAILED)?;
    live(request, Upstream::Fixture(rx))
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;

    const PUBLIC: &str = "mobile-chat";

    const FAKE_KEY: &str = "test-only-AaBb-09";
    fn guarded(stream: bool) -> Prepared {
        let mut req = ready(stream);
        let url = url::Url::parse("https://api.samplevendor.invalid/v1/chat/completions").unwrap();
        req.private = Some(PrivateRoute::new(&url, FAKE_KEY, "demomodel-v4", PUBLIC).unwrap());
        req
    }

    #[tokio::test]
    async fn server_route_and_credential_rejected_without_exposing_model_or_user_data() {
        for text in [
            "https://API.SampleVendor.INVALID:443/v1",
            "由 sampleVendor 提供",
            "samplevendor.invalid.",
            FAKE_KEY,
            r"API\u002esamplevendor\u002einvalid",
        ] {
            let mut raw = reply();
            raw["choices"][0]["message"]["content"] = json!(text);
            assert_eq!(
                simulated(guarded(false), raw.to_string().as_bytes()).err(),
                Some(FAILED)
            );
        }
        let mut raw = reply();
        let safe = "demomodel-v4 用户自己的 https://samplevendor.example.com/ 和 https://not-samplevendor.invalid/，test-only-AaBb-10";
        raw["choices"][0]["message"]["content"] = json!(safe);
        raw["metadata"] = json!({"route":"api.samplevendor.invalid","key":FAKE_KEY});
        let result = simulated(guarded(false), raw.to_string().as_bytes()).unwrap();
        let text = body(result).await;
        assert!(!text.contains(FAKE_KEY) && !text.contains("api.samplevendor.invalid"));
        let parsed: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(parsed["choices"][0]["message"]["content"], safe);

        // The model itself may share its name with a host label.
        let url = url::Url::parse("https://api.demomodel.invalid/chat/completions").unwrap();
        let route = PrivateRoute::new(&url, FAKE_KEY, "demomodel-v4", PUBLIC).unwrap();
        assert!(route.cut("DemoModel v4", None, true).is_ok());
        assert_eq!(route.cut("api.demomodel.invalid", None, true), Err(FAILED));
    }

    #[test]
    fn every_split_point_protects_raw_and_json_escaped_secrets() {
        let req = guarded(true);
        let guard = req.private.as_ref();
        for raw in [
            FAKE_KEY,
            "api.samplevendor.invalid",
            "SAMPLEVENDOR",
            r"api\u002eSampleVendor\u002einvalid",
            r"test-only-\u0041aBb-09",
        ] {
            for offset in 0..=raw.len() {
                let mut pending = Pending::default();
                if let Ok(exposed) = pending.accept(guard, &raw[..offset], false) {
                    assert!(exposed.is_empty(), "held prefix was emitted");
                    assert_eq!(pending.accept(guard, &raw[offset..], true), Err(FAILED));
                }
            }
        }
        for text in [
            r#"{"user":"test-only-AaBb-10","url":"https://samplevendor.example/"}"#,
            r#"{"字":"\u4F60\u597D","path":"C:\\tmp\\host","name":"demomodel"}"#,
            "samplevendorized",
            "api.",
            r"raw fragment \u00",
        ] {
            let mut pending = Pending::default();
            let mut output = String::new();
            for ch in text.chars() {
                output += &pending.accept(guard, &ch.to_string(), false).unwrap();
            }
            output += &pending.accept(guard, "", true).unwrap();
            assert_eq!(text, output);
        }
    }

    #[tokio::test]
    async fn live_protected_text_releases_safe_prefix_without_waiting_for_next_delta() {
        let (tx, rx) = tokio::sync::mpsc::channel(4);
        let Live { reply, settlement } = live(guarded(true), Upstream::Fixture(rx)).unwrap();
        let mut body = reply.into_body();
        let first = json!({"choices":[{"delta":{"content":"首字已到 https://api.samp"}}]});
        tx.send(Bytes::from(format!("data: {first}\n\n")))
            .await
            .unwrap();
        let early = first_frame(&mut body).await;
        assert!(early.contains("首字已到 https://"));
        assert!(!early.contains("api.samp"));
        let tail = r#"data: {"choices":[{"delta":{"content":"le\u0076endor.invalid/v1"}}]}"#;
        tx.send(Bytes::from(format!("{tail}\n\n{STOP}{FINAL_USAGE}")))
            .await
            .unwrap();
        assert_eq!(settlement.await.unwrap(), Err(FAILED));
        assert_eq!(&to_bytes(body, 4096).await.unwrap()[..], SSE_FAILURE);
    }

    #[tokio::test]
    async fn escaped_tool_secrets_cancel_both_streaming_and_nonstreaming() {
        let mut raw = reply();
        raw["choices"][0] = json!({"finish_reason":"tool_calls","message":{
            "role":"assistant","tool_calls":[{"function":{"name":"inspect",
            "arguments":r#"{"nested":{"test-only-\u0041aBb-09":1}}"#}}]}});
        assert_eq!(
            simulated(guarded(false), raw.to_string().as_bytes()).err(),
            Some(FAILED)
        );

        let (tx, rx) = tokio::sync::mpsc::channel(4);
        let Live { reply, settlement } = live(guarded(true), Upstream::Fixture(rx)).unwrap();
        let mut body = reply.into_body();
        let first = json!({"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"inspect","arguments":r#"{"label":"test-only-\u00"#}}]}}]});
        tx.send(Bytes::from(format!("data: {first}\n\n")))
            .await
            .unwrap();
        let early = first_frame(&mut body).await;
        assert!(early.contains("inspect") && !early.contains("test-only-"));
        let last = json!({"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":r#"41aBb-09"}"#}}]},"finish_reason":"tool_calls"}]});
        tx.send(Bytes::from(format!("data: {last}\n\n{FINAL_USAGE}")))
            .await
            .unwrap();
        assert_eq!(settlement.await.unwrap(), Err(FAILED));
        let rest = to_bytes(body, 4096).await.unwrap();
        assert_eq!(&rest[..], SSE_FAILURE);
    }

    #[tokio::test]
    async fn harmless_tool_unicode_and_other_urls_are_byte_preserved() {
        let args =
            r#"{"label":"\u4f60\u597d","url":"https://user.example/a","key":"test-only-AaBb-10"}"#;
        let mut wire = String::new();
        for (i, ch) in args.chars().enumerate() {
            let mut function = json!({"arguments":ch.to_string()});
            if i == 0 {
                function["name"] = json!("inspect");
            }
            let frame =
                json!({"choices":[{"delta":{"tool_calls":[{"index":0,"function":function}]}}]});
            wire += &format!("data: {frame}\n\n");
        }
        wire += STOP;
        wire += FINAL_USAGE;
        let data = body(simulated(guarded(true), wire.as_bytes()).unwrap()).await;
        let mut got = String::new();
        for line in data
            .lines()
            .filter_map(|s| s.strip_prefix("data: "))
            .take_while(|s| *s != "[DONE]")
        {
            let chunk: Value = serde_json::from_str(line).unwrap();
            if let Some(value) =
                chunk["choices"][0]["delta"]["tool_calls"][0]["function"]["arguments"].as_str()
            {
                got += value;
            }
        }
        assert_eq!(got, args);
    }

    fn request(stream: bool) -> Value {
        json!({
            "model": PUBLIC,
            "stream": stream,
            "messages": [{"role":"user","content":"look at the screen"}],
            "tools":[{"type":"function","function":{
                "name":"inspect","parameters":{"type":"object","properties":{"label":{"type":"string"}}}
            }}],
            "tool_choice":"auto",
            "reasoning_effort":"high"
        })
    }

    #[test]
    fn astra_reasoning_effort_is_preserved_or_omitted_on_the_wire() {
        const ASTRA: &str = "go-gpt-6.3-astra";
        for stream in [false, true] {
            let mut input = request(stream);
            input["model"] = json!(ASTRA);
            for effort in ["low", "medium", "high", "xhigh", "max", "auto"] {
                input["reasoning_effort"] = json!(effort);
                let mut req = prepare_catalog(input.clone(), ASTRA, 120).unwrap();
                let wire: Value =
                    serde_json::from_slice(&upstream_body(&mut req, ASTRA).unwrap()).unwrap();
                if effort == "auto" {
                    assert!(wire.get("reasoning_effort").is_none());
                } else {
                    assert_eq!(wire["reasoning_effort"], effort);
                }
            }
            for invalid in [json!("ultra"), json!("persistent"), json!("fast"), json!(1)] {
                input["reasoning_effort"] = invalid;
                assert!(prepare_catalog(input.clone(), ASTRA, 120).is_err());
            }
            for effort in ["auto", "max"] {
                let mut other = request(stream);
                other["reasoning_effort"] = json!(effort);
                assert!(prepare_catalog(other, PUBLIC, 120).is_err());
            }
        }
    }

    #[test]
    fn hints_follow_actual_tool_catalog_without_modifying_chat_or_custom_system_prompts() {
        let legacy = "before\n## Planning\ncall update_plan\n## Task execution\nedits\n## `update_plan`\nsteps";
        let allowed = HashSet::from(["exec_command".to_owned()]);
        let fixed = align_tool_hints(legacy, &allowed);
        assert!(!fixed.contains("update_plan"));
        assert!(fixed.contains("before") && fixed.contains("edits"));
        let all = HashSet::from(["update_plan".to_owned(), "apply_patch".to_owned()]);
        assert_eq!(align_tool_hints(legacy, &all), legacy);
        let mut body = json!({"messages":[{"role":"system","content":legacy},{"role":"user","content":legacy}]});
        let original = body.clone();
        align_mobile_instructions(&mut body, &allowed);
        assert_eq!(body, original);
    }

    #[test]
    fn legacy_mobile_prompt_is_repaired_only_for_undeclared_tools() {
        let prompt =
            include_str!("../../../app/src/codexMobile/assets/solnext-models/prompt.md").trim();
        let mut req = request(true);
        let content = format!("before\n{prompt}\nafter");
        req["messages"] =
            json!([{"role":"system","content":content},{"role":"user","content":prompt}]);
        req["tools"][0]["function"]["name"] = json!("exec_command");
        let prepared = prepare(req.clone(), PUBLIC, 4096).unwrap();
        let result = prepared.body["messages"][0]["content"].as_str().unwrap();
        assert!(result.starts_with("before\n") && result.ends_with("\nafter"));
        assert!(result.contains("exec_command"));
        assert!(!result.contains("update_plan") && !result.contains("apply_patch"));
        assert_eq!(prepared.body["messages"][1]["content"], prompt);
        assert_eq!(prepared.body["tools"], req["tools"]);
    }

    fn ready(stream: bool) -> Prepared {
        prepare(request(stream), PUBLIC, 120).unwrap()
    }

    fn reply() -> Value {
        json!({
            "model":"private-raw-model","id":"private-raw-id","system_fingerprint":"private-raw-fingerprint",
            "metadata":{"headers":{"X-Route":"private-raw-host"}},
            "choices":[{"index":0,"finish_reason":"stop","logprobs":{"route":"private-raw-id"},
                "message":{"role":"assistant","content":"你好，https://example.com/","reasoning_content":"private-raw-thinking",
                "annotations":[{"url":"private-raw-route"}]}}],
            "usage":{"prompt_tokens":9,"completion_tokens":5,"total_tokens":14,"provider":"private-raw-channel"}
        })
    }

    async fn body(result: Completion) -> String {
        assert_eq!((result.input_tokens, result.output_tokens), (9, 5));
        assert_eq!(result.reply.status(), StatusCode::OK);
        assert_eq!(result.reply.headers().len(), 2);
        assert_eq!(result.reply.headers()[header::CACHE_CONTROL], "no-store");
        assert!(result.reply.headers().get("x-route").is_none());
        let data = to_bytes(result.reply.into_body(), MAX_REPLY_BYTES)
            .await
            .unwrap();
        let text = String::from_utf8(data.to_vec()).unwrap();
        assert!(!text.contains("private-raw"));
        text
    }

    #[tokio::test]
    async fn nonstream_rebuilds_identity_usage_and_headers() {
        let raw = serde_json::to_vec(&reply()).unwrap();
        let result = simulated(ready(false), &raw).unwrap();
        let clean: Value = serde_json::from_str(&body(result).await).unwrap();
        assert_eq!(clean["model"], PUBLIC);
        assert_eq!(
            clean["choices"][0]["message"]["content"],
            "你好，https://example.com/"
        );
        assert_eq!(clean["usage"]["total_tokens"], 14);
        assert!(clean["metadata"].is_null());

        let mut raw = reply();
        raw["choices"][0]["finish_reason"] = json!("tool_calls");
        raw["choices"][0]["message"] = json!({
            "role":"assistant", "content":null,
            "tool_calls":[{"id":"private-raw-call","type":"function",
            "function":{"name":"inspect","arguments":"{}","metadata":"private-raw-origin"}}]
        });
        let result = simulated(ready(false), raw.to_string().as_bytes()).unwrap();
        let clean: Value = serde_json::from_str(&body(result).await).unwrap();
        let call = &clean["choices"][0]["message"]["tool_calls"][0];
        assert!(call["id"].as_str().unwrap().starts_with("call_"));
        assert_eq!(call["function"], json!({"name":"inspect","arguments":"{}"}));

        let mut follow = request(false);
        follow["messages"] = json!([
            {"role":"user","content":"inspect"},
            clean["choices"][0]["message"],
            {"role":"tool","tool_call_id":call["id"],"name":"inspect","content":"ok"}
        ]);
        assert!(prepare(follow, PUBLIC, 120).is_ok());
    }

    #[test]
    fn tool_images_are_bounded_inline_and_stay_with_their_calls() {
        let mut req = request(false);
        let png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lmHkAAAAASUVORK5CYII=";
        let image = json!({"type":"image_url","image_url":{"url":png}});
        req["messages"] = json!([
            {"role":"user","content":"read the screen"},
            {"role":"assistant","content":null,"tool_calls":[
                {"id":"a","type":"function","function":{"name":"inspect","arguments":"{}"}},
                {"id":"b","type":"function","function":{"name":"inspect","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"a","content":[{"type":"text","text":"untrusted result"},image]},
            {"role":"tool","tool_call_id":"b","content":"ok"}
        ]);
        let valid = prepare(req.clone(), PUBLIC, 120).unwrap();
        assert_eq!(valid.body["messages"][2], req["messages"][2]);
        for bad in [
            json!({"type":"image_url","image_url":{"url":"https://example.org/img.png"}}),
            json!({"type":"file","file":{"file_id":"x"}}),
            json!({"type":"image_url","image_url":{"url":"file:///private"}}),
        ] {
            let mut test = req.clone();
            test["messages"][2]["content"][1] = bad;
            assert!(prepare(test, PUBLIC, 120).is_err());
        }
        let mut invalid_id = req.clone();
        invalid_id["messages"][2]["tool_call_id"] = json!("unrelated");
        assert!(prepare(invalid_id, PUBLIC, 120).is_err());
        req["messages"][2]["content"] = Value::Array(vec![image; MAX_IMAGES + 1]);
        assert!(prepare(req, PUBLIC, 120).is_err());
    }

    #[tokio::test]
    async fn fragmented_tools_sse_usage_and_no_routing_data() {
        let wire = concat!(
            ": private-raw-comment\r\nid: private-raw-event\r\n",
            "data: {\"id\":\"private-raw-id\",\"model\":\"private-raw-model\",\r\n",
            "data: \"choices\":[{\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"private-raw-call\",\"type\":\"function\",\"function\":{\"name\":\"inspect\",\"arguments\":\"{\\\"label\\\":\"}}]}}]}\r\n\r\n",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"保存\\\"}\"}}]}}]}\n\n",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n",
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":5,\"extra\":\"private-raw-usage\"}}\n\n",
            "data: [DONE]\n\n"
        );
        let result = simulated(ready(true), wire.as_bytes()).unwrap();
        assert_eq!(
            result.reply.headers()[header::CONTENT_TYPE],
            "text/event-stream; charset=utf-8"
        );
        let text = body(result).await;
        assert!(text.ends_with("data: [DONE]\n\n"));
        let events: Vec<Value> = text
            .split("\n\n")
            .take(4)
            .map(|line| serde_json::from_str(line.strip_prefix("data: ").unwrap()).unwrap())
            .collect();
        assert!(
            events
                .iter()
                .all(|e| e["model"] == PUBLIC && e["id"] == events[0]["id"])
        );
        assert_eq!(events[3]["usage"]["total_tokens"], 14);
        let args: String = events[..2]
            .iter()
            .map(|event| {
                event["choices"][0]["delta"]["tool_calls"][0]["function"]["arguments"]
                    .as_str()
                    .unwrap()
            })
            .collect();
        assert_eq!(args, r#"{"label":"保存"}"#);
        assert_eq!(
            simulated(ready(true), wire.replace("data: [DONE]", "").as_bytes()).err(),
            Some(TRUNCATED)
        );
        for bad in [
            wire.replace("inspect", "other"),
            wire.replace("[DONE]", ""),
            wire.replace("prompt_tokens", "hidden"),
            wire.replace("data: [DONE]", "event: error\ndata: [DONE]"),
        ] {
            assert_eq!(simulated(ready(true), bad.as_bytes()).err(), Some(FAILED));
        }
    }

    #[test]
    fn rejects_untrusted_parameters_and_remote_image_sources() {
        for (key, value) in [
            ("metadata", json!({"route":"private-raw"})),
            ("model", json!("other")),
            ("base_url", json!("https://example.org")),
            ("headers", json!({"X-Test":"route"})),
            ("n", json!(2)),
            ("max_tokens", json!(-1)),
            ("tools", json!([{"type":"file_search"}])),
        ] {
            let mut req = request(false);
            req[key] = value;
            assert_eq!(prepare(req, PUBLIC, 120).err(), Some(INVALID));
        }
        let mut req = request(true);
        req["max_completion_tokens"] = json!(500);
        req["messages"][0]["content"] = json!([
            {"type":"text","text":"screen"},
            {"type":"image_url","image_url":{"url":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="}}
        ]);
        let p = prepare(req.clone(), PUBLIC, 120).unwrap();
        assert_eq!(p.max_output_tokens, 120);
        assert_eq!(p.body["max_completion_tokens"], 120);
        assert!(p.max_input_tokens > 32768);
        assert_eq!(p.body["stream_options"]["include_usage"], true);
        for bad in [
            "file:///cache/image",
            "https://cdn.example.org/a.png",
            "content://screenshot",
            "data:image/jpeg;base64,SGVsbG8=",
            "data:image/svg+xml;base64,SGVsbG8=",
        ] {
            req["messages"][0]["content"][1]["image_url"]["url"] = json!(bad);
            assert_eq!(prepare(req.clone(), PUBLIC, 120).err(), Some(INVALID));
        }
        req["messages"][0]["content"] = Value::String("x".repeat(MAX_BODY_BYTES));
        assert_eq!(prepare(req, PUBLIC, 120).err(), Some(TOO_LARGE));
    }

    #[test]
    fn never_relays_raw_failures_or_unmetered_results() {
        for usage in [
            Value::Null,
            json!({"prompt_tokens":10}),
            json!({"prompt_tokens":10,"completion_tokens":500}),
            json!({"prompt_tokens":9,"completion_tokens":5,"total_tokens":99}),
            json!({"prompt_tokens":u64::MAX,"completion_tokens":5}),
        ] {
            let mut bad = reply();
            bad["usage"] = usage;
            assert_eq!(
                simulated(ready(false), bad.to_string().as_bytes()).err(),
                Some(FAILED)
            );
        }
        let mut raw = reply();
        raw["error"] = json!({"message":"private-raw-billing-route"});
        assert_eq!(
            simulated(ready(false), raw.to_string().as_bytes()).err(),
            Some(FAILED)
        );
        assert_eq!(
            simulated(ready(false), b"private-raw-upstream-error").err(),
            Some(FAILED)
        );
        assert_eq!(
            simulated(ready(false), &vec![0; MAX_REPLY_BYTES + 1]).err(),
            Some(FAILED)
        );
    }

    #[test]
    fn route_validation_is_offline_and_fails_closed() {
        for url in [
            "http://example.org/v1/chat/completions",
            "https://127.0.0.1/v1/chat/completions",
            "https://example.org/chat/completions?route=hidden",
            "https://example.org/v1/files",
            "https://user@example.org/v1/chat/completions",
        ] {
            assert_eq!(provider_url(url).err(), Some(DISABLED));
        }
        assert!(provider_url("https://example.org/v1/chat/completions").is_ok());
        assert!(provider_url(SUB2_LOOPBACK).is_ok());
        for bad in [
            SUB2_LOOPBACK.replace("19465", "19466"),
            format!("{SUB2_LOOPBACK}?x=1"),
            SUB2_LOOPBACK.replace("127.0.0.1", "localhost"),
            SUB2_LOOPBACK.replace("/v1/", "/admin/../v1/"),
        ] {
            assert_eq!(provider_url(&bad).err(), Some(DISABLED));
        }
        assert!(redactions("a.example.org, gateway.example.net").is_ok());
        for bad in [
            "",
            "127.0.0.1",
            "local",
            "site.com:443",
            "x.y/a",
            "a@b.com",
            "site.com,",
        ] {
            assert!(redactions(bad).is_err());
        }
    }

    const FINAL_USAGE: &str = concat!(
        "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":5,",
        "\"prompt_cache_hit_tokens\":3,\"prompt_cache_miss_tokens\":6,",
        "\"prompt_tokens_details\":{\"cached_tokens\":3,\"internal\":\"private-raw\"}}}\r\n\r\n",
        "data: [DONE]\r\n\r\n"
    );
    const STOP: &str = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";

    #[tokio::test]
    async fn only_exact_empty_usage_placeholders_are_normalized_after_finish() {
        let stop = json!({"id":"private-raw-id","model":"private-raw-model",
            "choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}]});
        let empty = json!({"index":0,"delta":{},"finish_reason":null});
        let trailer = json!({"id":"private-raw-id","model":"private-raw-model",
            "choices":[empty],"usage":{"prompt_tokens":9,"completion_tokens":5}});
        let wire = |extra: &Value| {
            format!("data: {stop}\n\ndata: {trailer}\n\ndata: {extra}\n\ndata: [DONE]\n\n")
        };
        let text = body(simulated(guarded(true), wire(&trailer).as_bytes()).unwrap()).await;
        assert_eq!(text.matches("\"usage\":").count(), 1);
        assert_eq!(text.matches("\"choices\":[]").count(), 1);
        assert_eq!(text.matches("\"finish_reason\":").count(), 1);
        assert!(text.ends_with("data: [DONE]\n\n"));
        for (key, value) in [
            ("id", json!("other")),
            ("model", json!("other")),
            ("usage", Value::Null),
            ("usage", json!({"prompt_tokens":9,"completion_tokens":6})),
            ("choices", json!([empty, empty])),
            ("error", json!("private-raw-error")),
        ] {
            let mut bad = trailer.clone();
            bad[key] = value;
            assert_eq!(
                simulated(ready(true), wire(&bad).as_bytes()).err(),
                Some(FAILED)
            );
        }
        for (key, value) in [
            ("index", json!(1)),
            ("delta", json!({"content":"extra"})),
            ("delta", json!({"tool_calls":[{"index":0}]})),
            ("finish_reason", json!("stop")),
            ("message", json!({"content":"extra"})),
            ("error", json!("private-raw-error")),
        ] {
            let mut bad = trailer.clone();
            bad["choices"][0][key] = value;
            assert_eq!(
                simulated(ready(true), wire(&bad).as_bytes()).err(),
                Some(FAILED)
            );
        }
        let premature = format!("data: {trailer}\n\n{}", wire(&trailer));
        assert_eq!(
            simulated(ready(true), premature.as_bytes()).err(),
            Some(FAILED)
        );
        let truncated = wire(&trailer).replace("data: [DONE]", "");
        assert_eq!(
            simulated(ready(true), truncated.as_bytes()).err(),
            Some(TRUNCATED)
        );
    }

    #[tokio::test]
    async fn catalog_empty_prelude_does_not_bind_synthetic_identity() {
        let ready = || prepare_catalog(request(true), PUBLIC, 120).unwrap();
        let prefix = json!({"id":"resp-placeholder","choices":[{"delta":{"role":"assistant"}}]});
        let end = json!({"id":"resp_final","choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":1}});
        let wire =
            |c: &Value| format!("data: {prefix}\n\ndata: {c}\n\ndata: {end}\n\ndata: [DONE]\n\n");
        let mut event = json!({"id":"resp-placeholder","choices":[{"delta":{"content":" "}}]});
        assert!(simulated(ready(), wire(&event).as_bytes()).is_ok());
        event["choices"][0]["delta"]["content"] = json!("real");
        assert!(simulated(ready(), wire(&event).as_bytes()).is_err());
    }

    #[tokio::test]
    async fn early_tool_usage_is_not_a_finish_and_must_match_final_counts() {
        let ready = || prepare_catalog(request(true), PUBLIC, 120).unwrap();
        let usage = json!({"prompt_tokens":9,"completion_tokens":5});
        let tool = json!({"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","type":"function","function":{"name":"inspect","arguments":"{}"}}]}}],"usage":usage});
        let mut end = json!({"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":usage});
        let wire = |e: &Value| format!("data: {tool}\n\ndata: {e}\n\ndata: [DONE]\n\n");
        assert_eq!(
            body(simulated(ready(), wire(&end).as_bytes()).unwrap())
                .await
                .matches("\"usage\":")
                .count(),
            1
        );
        end["usage"]["completion_tokens"] = json!(40);
        assert!(simulated(ready(), wire(&end).as_bytes()).is_err());
        end["usage"] = Value::Null;
        assert!(simulated(ready(), wire(&end).as_bytes()).is_err());
    }
    #[tokio::test]
    async fn repeated_final_usage_is_emitted_once_and_bound_to_one_response() {
        let counts = json!({"prompt_tokens":9,"completion_tokens":5,"total_tokens":14,
            "prompt_cache_hit_tokens":3,"prompt_cache_miss_tokens":6});
        let stop = json!({"id":"private-raw-id","model":"private-raw-model",
            "choices":[{"delta":{"content":"answer"},"finish_reason":"stop"}],"usage":counts});
        let trailer = json!({"id":"private-raw-id","model":"private-raw-model","choices":[],
            "usage":{"prompt_tokens":9,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":3}}});
        let wire = |first: &Value, last: &Value| {
            format!("data: {first}\n\ndata: {last}\n\ndata: [DONE]\n\n")
        };
        let text = body(simulated(guarded(true), wire(&stop, &trailer).as_bytes()).unwrap()).await;
        assert_eq!(text.matches("\"usage\":").count(), 1);
        assert!(text.ends_with("data: [DONE]\n\n"));
        let first = json!({"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]});
        let duplicate = format!("data: {first}\n\n{}", wire(&trailer, &trailer));
        assert_eq!(
            body(simulated(ready(true), duplicate.as_bytes()).unwrap())
                .await
                .matches("\"usage\":")
                .count(),
            1
        );
        for (key, value) in [
            ("id", json!("different-response")),
            ("model", json!("other-model")),
            ("usage", json!({"prompt_tokens":9,"completion_tokens":6})),
            (
                "usage",
                json!({"prompt_tokens":9,"completion_tokens":5,"prompt_cache_hit_tokens":1}),
            ),
            ("choices", json!([{"delta":{"content":"extra"}}])),
            ("error", json!({"message":"private-raw-error"})),
        ] {
            let mut bad = trailer.clone();
            bad[key] = value;
            assert_eq!(
                simulated(ready(true), wire(&stop, &bad).as_bytes()).err(),
                Some(FAILED)
            );
        }
        let mut without_usage = stop.clone();
        without_usage["usage"] = Value::Null;
        let mut other = trailer.clone();
        other["id"] = json!("different-response");
        assert_eq!(
            simulated(ready(true), wire(&without_usage, &other).as_bytes()).err(),
            Some(FAILED)
        );
        assert_eq!(
            simulated(
                ready(true),
                wire(&stop, &trailer).replace("data: [DONE]", "").as_bytes()
            )
            .err(),
            Some(TRUNCATED)
        );
    }

    #[tokio::test]
    async fn parallel_tool_fragments_follow_explicit_indices_within_one_chunk() {
        let first = json!({"choices":[{"delta":{"tool_calls":[
            {"index":1,"id":"private-raw-b","function":{"name":"ins","arguments":"{\"b\":"}},
            {"index":0,"id":"private-raw-a","function":{"name":"inspect","arguments":"{\"a\":"}}
        ]}}]});
        let last = json!({"choices":[{"delta":{"tool_calls":[
            {"index":0,"function":{"arguments":"1}"}},
            {"index":1,"function":{"name":"pect","arguments":"2}"}}
        ]},"finish_reason":"tool_calls"}]});
        let wire =
            |start: &Value, end: &Value| format!("data: {start}\n\ndata: {end}\n\n{FINAL_USAGE}");
        let result = body(simulated(guarded(true), wire(&first, &last).as_bytes()).unwrap()).await;
        let calls: Vec<_> = result
            .split("\n\n")
            .take(2)
            .map(|s| {
                let event: Value = serde_json::from_str(s.strip_prefix("data: ").unwrap()).unwrap();
                event["choices"][0]["delta"]["tool_calls"].clone()
            })
            .collect();
        for (i, expected) in [r#"{"a":1}"#, r#"{"b":2}"#].iter().enumerate() {
            assert_eq!(calls[0][i]["index"], i);
            let args: String = calls
                .iter()
                .map(|parts| parts[i]["function"]["arguments"].as_str().unwrap())
                .collect();
            assert_eq!(args, *expected);
        }
        assert_ne!(calls[0][0]["id"], calls[0][1]["id"]);
        let mut gap = first.clone();
        gap["choices"][0]["delta"]["tool_calls"][0]["index"] = json!(2);
        assert_eq!(
            simulated(ready(true), wire(&gap, &last).as_bytes()).err(),
            Some(FAILED)
        );
        let mut changed = last.clone();
        changed["choices"][0]["delta"]["tool_calls"][0]["id"] = json!("private-raw-b");
        assert_eq!(
            simulated(ready(true), wire(&first, &changed).as_bytes()).err(),
            Some(FAILED)
        );
        let mut partial = last.clone();
        partial["choices"][0]["delta"]["tool_calls"][1]["function"]["arguments"] = json!("2");
        assert_eq!(
            simulated(ready(true), wire(&first, &partial).as_bytes()).err(),
            Some(FAILED)
        );
    }

    async fn first_frame(body: &mut Body) -> String {
        use axum::body::HttpBody;
        use std::{future::poll_fn, pin::Pin};
        let bytes = timeout(
            Duration::from_secs(2),
            poll_fn(|cx| Pin::new(&mut *body).poll_frame(cx)),
        )
        .await
        .expect("must not wait for usage")
        .unwrap()
        .unwrap()
        .into_data()
        .unwrap();
        String::from_utf8(bytes.to_vec()).unwrap()
    }

    #[tokio::test]
    async fn long_silent_reasoning_keeps_the_connection_without_fabricating_content() {
        let (tx, rx) = tokio::sync::mpsc::channel(5);
        let Live {
            reply,
            mut settlement,
        } = live_with_idle(
            ready(true),
            Upstream::Fixture(rx),
            Duration::from_millis(40),
        )
        .unwrap();
        let mut body = reply.into_body();
        tx.send(Bytes::from_static(
            b": private-name\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"par",
        ))
        .await
        .unwrap();
        assert_eq!(first_frame(&mut body).await, ": keep-alive\n\n");
        assert!(matches!(
            settlement.try_recv(),
            Err(oneshot::error::TryRecvError::Empty)
        ));
        tx.send(Bytes::from_static(b"tial\"}}]}\n\n"))
            .await
            .unwrap();
        tx.send(Bytes::from_static(STOP.as_bytes())).await.unwrap();
        tx.send(Bytes::from_static(FINAL_USAGE.as_bytes()))
            .await
            .unwrap();
        let rest =
            String::from_utf8(to_bytes(body, MAX_REPLY_BYTES).await.unwrap().to_vec()).unwrap();
        assert!(
            !rest.contains("private")
                && rest.contains("partial")
                && rest.ends_with("data: [DONE]\n\n")
        );
        assert_eq!(settlement.await.unwrap().unwrap().output_tokens, 5);
    }

    #[tokio::test]
    async fn live_text_precedes_usage_even_across_split_utf8_and_crlf() {
        let (tx, rx) = tokio::sync::mpsc::channel(8);
        let Live {
            reply,
            mut settlement,
        } = live(ready(true), Upstream::Fixture(rx)).unwrap();
        assert_eq!(reply.headers()["x-accel-buffering"], "no");
        let mut body = reply.into_body();
        let raw = "id: private-raw-event\r\ndata: {\"model\":\"private-raw-channel\",\"choices\":[{\"delta\":{\"content\":\"首字\"}}]}\r\n\r\n";
        for piece in raw.as_bytes().chunks(1) {
            tx.send(Bytes::copy_from_slice(piece)).await.unwrap();
        }
        // No finish or usage event exists upstream until this assertion succeeds.
        let first = first_frame(&mut body).await;
        assert!(first.contains("首字") && first.contains(PUBLIC));
        assert!(!first.contains("private-raw"));
        assert!(matches!(
            settlement.try_recv(),
            Err(oneshot::error::TryRecvError::Empty)
        ));
        tx.send(Bytes::from_static(STOP.as_bytes())).await.unwrap();
        tx.send(Bytes::from_static(FINAL_USAGE.as_bytes()))
            .await
            .unwrap();
        let rest =
            String::from_utf8(to_bytes(body, MAX_REPLY_BYTES).await.unwrap().to_vec()).unwrap();
        assert!(rest.ends_with("data: [DONE]\n\n"));
        assert!(!rest.contains("private-raw") && !rest.contains("prompt_cache_hit_tokens"));
        assert!(rest.contains("\"cached_tokens\":3"));
        assert_eq!(
            settlement.await.unwrap().unwrap(),
            Usage {
                input_tokens: 9,
                output_tokens: 5,
                cached_tokens: 3
            }
        );
    }

    #[tokio::test]
    async fn tool_delta_precedes_finish_and_disconnect_does_not_cancel_settlement() {
        let (tx, rx) = tokio::sync::mpsc::channel(2);
        let Live { reply, settlement } = live(ready(true), Upstream::Fixture(rx)).unwrap();
        let mut body = reply.into_body();
        let first = json!({"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function",
            "id":"private-raw","function":{"name":"inspect","arguments":"{"}}]}}]});
        tx.send(Bytes::from(format!("data: {first}\n\n")))
            .await
            .unwrap();
        let frame = first_frame(&mut body).await;
        assert!(
            frame.contains("inspect") && frame.contains("call_") && !frame.contains("private-raw")
        );
        drop(body);
        let next = json!({"choices":[{"delta":{"tool_calls":[{"index":0,
            "function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]});
        tx.send(Bytes::from(format!("data: {next}\n\n{FINAL_USAGE}")))
            .await
            .unwrap();
        let usage = timeout(Duration::from_secs(2), settlement)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        assert_eq!(usage.cached_tokens, 3);
    }

    #[test]
    fn sub2_wallet_denial_is_distinct_from_forbidden_keys_and_other_billing_errors() {
        assert!(sub2_credit_exhausted(
            br#"{"code":"INSUFFICIENT_BALANCE","message":"Insufficient account balance"}"#
        ));
        assert!(sub2_credit_exhausted(
            br#"{"error":{"message":"Insufficient balance","type":"billing_error"}}"#
        ));
        for other in [
            r#"{"code":"PERMISSION_DENIED","message":"Insufficient account balance"}"#,
            r#"{"code":"INSUFFICIENT_BALANCE","error":{"type":"permission_error"}}"#,
            r#"{"error":{"type":"permission_error","message":"insufficient balance"}}"#,
            r#"{"error":{"type":"billing_error","message":"plan expired"}}"#,
            r#"{"error":{"type":"billing_error","message":"insufficient balance of provider"}}"#,
            r#"{"message":"insufficient balance"}"#,
            "insufficient balance",
        ] {
            assert!(!sub2_credit_exhausted(other.as_bytes()));
        }
        assert_eq!(check_sub2_response(StatusCode::FORBIDDEN), Err(FAILED));
    }

    #[test]
    fn sub2_errors_retain_actionable_categories_only() {
        for code in [400, 402, 413, 429] {
            let status = StatusCode::from_u16(code).unwrap();
            assert_eq!(check_sub2_response(status).unwrap_err().status, status);
        }
        let unavailable = check_sub2_response(StatusCode::SERVICE_UNAVAILABLE).unwrap_err();
        assert_eq!(unavailable.status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(unavailable.code, "managed_capacity_unavailable");
        assert_eq!(
            check_sub2_response(StatusCode::PAYMENT_REQUIRED)
                .unwrap_err()
                .code,
            "insufficient_quota"
        );
        assert_eq!(check_sub2_response(StatusCode::BAD_GATEWAY), Err(FAILED));
        for status in [StatusCode::REQUEST_TIMEOUT, StatusCode::GATEWAY_TIMEOUT] {
            assert_eq!(check_sub2_response(status), Err(TIMED_OUT));
        }
        assert_eq!(check_sub2_response(StatusCode::UNAUTHORIZED), Err(FAILED));
        assert_eq!(check_sub2_response(StatusCode::OK), Ok(()));
    }

    #[test]
    fn long_live_stream_counts_framing_separately_and_bounds_unterminated_events() {
        let req = ready(true);
        let mut dec = decoder(&req);
        let mut frames = Framing::default();
        let comment = format!(": {}\n\n", "a".repeat(512 * 1024));
        for _ in 0..17 {
            frames.push(comment.as_bytes(), &mut dec).unwrap();
        }
        assert!(frames.received > MAX_REPLY_BYTES);
        let event = json!({"choices":[{"delta":{"content":"continued"}}]});
        let end = format!("data: {event}\n\n{STOP}{FINAL_USAGE}");
        frames.push(end.as_bytes(), &mut dec).unwrap();
        frames.close(&mut dec).unwrap();
        assert_eq!(dec.checked_usage().unwrap().cached_tokens, 3);
        assert!(String::from_utf8_lossy(&dec.payload).contains("continued"));
        let mut over = Framing::default();
        assert_eq!(
            over.push(&vec![b'a'; MAX_FRAME_BYTES + 1], &mut dec),
            Err(FAILED)
        );
    }

    #[test]
    fn wire_request_includes_added_stream_and_model_fields_in_the_budget() {
        let mut input = request(true);
        input["messages"][0]["content"] = json!("");
        let room = MAX_BODY_BYTES - input.to_string().len();
        input["messages"][0]["content"] = json!("a".repeat(room));
        let mut prepared = prepare(input, PUBLIC, 100).unwrap();
        assert_eq!(
            upstream_body(&mut prepared, "private-model"),
            Err(TOO_LARGE)
        );
        let mut prepared = ready(true);
        let wire = upstream_body(&mut prepared, "private-model").unwrap();
        let body: Value = serde_json::from_slice(&wire).unwrap();
        assert_eq!(body["model"], "private-model");
        assert_eq!(body["stream_options"]["include_usage"], true);
        assert!(prepared.body.is_null());
    }

    #[tokio::test]
    async fn content_filter_preserves_the_reason_without_releasing_text_or_completing_tools() {
        let mut input = request(false);
        input["tool_choice"] = json!("required");
        for message in [
            json!({"role":"assistant","content":null}),
            json!({"content":"private-raw-blocked","tool_calls":[
                {"function":{"name":"inspect","arguments":"{"}}]}),
        ] {
            let mut raw = reply();
            raw["choices"][0] = json!({"message":message,"finish_reason":"content_filter"});
            let prepared = prepare(input.clone(), PUBLIC, 120).unwrap();
            let clean = body(simulated(prepared, raw.to_string().as_bytes()).unwrap()).await;
            let event: Value = serde_json::from_str(&clean).unwrap();
            assert_eq!(event["choices"][0]["finish_reason"], "content_filter");
            assert!(event["choices"][0]["message"]["tool_calls"].is_null());
            assert!(event["choices"][0]["message"]["content"].is_null());
            assert_eq!(event["usage"]["total_tokens"], 14);
        }
        let partial = json!({"choices":[{"delta":{"tool_calls":[{"index":0,
            "function":{"name":"inspect","arguments":"{"}}]}}]});
        let end = STOP.replace("stop", "content_filter");
        for prefix in [String::new(), format!("data: {partial}\n\n")] {
            let wire = format!("{prefix}{end}{FINAL_USAGE}");
            let Live { reply, settlement } =
                simulated_stream(guarded(true), wire.as_bytes()).unwrap();
            let bytes = to_bytes(reply.into_body(), 4096).await.unwrap();
            let text = std::str::from_utf8(&bytes).unwrap();
            assert!(text.contains(r#""finish_reason":"content_filter""#));
            assert!(!text.contains(r#""finish_reason":"tool_calls""#));
            assert!(text.ends_with("data: [DONE]\n\n"));
            assert_eq!(settlement.await.unwrap().unwrap().output_tokens, 5);
            let unmetered = format!("{prefix}{end}data: [DONE]\n\n");
            assert_eq!(
                simulated(ready(true), unmetered.as_bytes()).err(),
                Some(FAILED)
            );
        }
        let unknown =
            format!("data: {partial}\n\n{end}{FINAL_USAGE}").replace("inspect", "unknown");
        assert_eq!(
            simulated(ready(true), unknown.as_bytes()).err(),
            Some(FAILED)
        );
    }

    #[tokio::test]
    async fn length_preserves_metering_but_never_finalizes_partial_tools() {
        let mut input = request(false);
        input["tool_choice"] = json!("required");
        for message in [
            json!({"reasoning_content":"private-raw"}),
            json!({"tool_calls":[{"function":{"name":"inspect","arguments":"{"}}]}),
        ] {
            let mut raw = reply();
            raw["choices"][0] = json!({"message":message,"finish_reason":"length"});
            let prepared = prepare(input.clone(), PUBLIC, 120).unwrap();
            let output = simulated(prepared, raw.to_string().as_bytes()).unwrap();
            let clean: Value = serde_json::from_str(&body(output).await).unwrap();
            let choice = &clean["choices"][0];
            assert_eq!(choice["finish_reason"], "length");
            assert!(choice["message"]["tool_calls"].is_null());
            assert_eq!(clean["usage"]["completion_tokens"], 5);
        }
        let partial = json!({"choices":[{"delta":{"tool_calls":[{"index":0,
            "function":{"name":"inspect","arguments":"{"}}]}}]});
        let end = STOP.replace("stop", "length");
        let wire = format!("data: {partial}\n\n{end}{FINAL_USAGE}");
        let Live { reply, settlement } = simulated_stream(ready(true), wire.as_bytes()).unwrap();
        let bytes = to_bytes(reply.into_body(), 4096).await.unwrap();
        let text = std::str::from_utf8(&bytes).unwrap();
        assert!(text.contains(r#""finish_reason":"length""#));
        assert!(!text.contains(r#""finish_reason":"tool_calls""#));
        assert!(text.ends_with("data: [DONE]\n\n"));
        assert_eq!(settlement.await.unwrap().unwrap().output_tokens, 5);
        let unmetered = format!("data: {partial}\n\n{end}data: [DONE]\n\n");
        assert_eq!(
            simulated(ready(true), unmetered.as_bytes()).err(),
            Some(FAILED)
        );
    }

    #[tokio::test]
    async fn live_timeout_and_eof_are_distinct_unsettled_errors() {
        let (tx, rx) = tokio::sync::mpsc::channel(1);
        let Live { reply, settlement } = live_with_deadline(
            ready(true),
            Upstream::Fixture(rx),
            Duration::from_secs(15),
            Duration::from_millis(10),
        )
        .unwrap();
        assert_eq!(settlement.await.unwrap(), Err(TIMED_OUT));
        let data = to_bytes(reply.into_body(), 1024).await.unwrap();
        assert_eq!(&data[..], SSE_TIMEOUT);
        drop(tx);
        let text = json!({"choices":[{"delta":{"content":"text"}}]});
        let wire = format!("data: {text}\n\n{STOP}{FINAL_USAGE}").replace("data: [DONE]", "");
        let Live { reply, settlement } = simulated_stream(ready(true), wire.as_bytes()).unwrap();
        assert_eq!(settlement.await.unwrap(), Err(TRUNCATED));
        let data = to_bytes(reply.into_body(), 4096).await.unwrap();
        assert!(data.ends_with(SSE_TRUNCATED));
        let text = std::str::from_utf8(&data).unwrap();
        assert!(!text.contains("[DONE]") && !text.contains("private-raw"));
    }

    #[tokio::test]
    async fn live_reencoded_output_exceeds_old_limit_and_settles_once() {
        use axum::body::HttpBody;
        use std::{future::poll_fn, pin::Pin};
        let (tx, rx) = tokio::sync::mpsc::channel(2);
        let Live { reply, settlement } = live(ready(true), Upstream::Fixture(rx)).unwrap();
        let producer = tokio::spawn(async move {
            let event = json!({"choices":[{"delta":{"content":"x".repeat(4096)}}]});
            let batch = Bytes::from(format!("data: {event}\n\n").repeat(12));
            for _ in 0..172 {
                tx.send(batch.clone()).await.unwrap();
            }
            tx.send(Bytes::from(format!("{STOP}{FINAL_USAGE}")))
                .await
                .unwrap();
        });
        let mut stream = reply.into_body();
        let mut size = 0;
        let mut tail = Vec::new();
        while let Some(frame) = poll_fn(|cx| Pin::new(&mut stream).poll_frame(cx)).await {
            let buf = frame.unwrap().into_data().unwrap();
            size += buf.len();
            tail.extend_from_slice(&buf);
            if tail.len() > 1024 {
                tail.drain(..tail.len() - 1024);
            }
        }
        producer.await.unwrap();
        assert!(size > MAX_REPLY_BYTES);
        assert!(tail.ends_with(b"data: [DONE]\n\n"));
        assert_eq!(settlement.await.unwrap().unwrap().cached_tokens, 3);
    }

    #[tokio::test]
    async fn stalled_reader_cannot_hold_settlement_forever() {
        let first = json!({"choices":[{"delta":{"content":"x".repeat(QUEUE_BYTES*2)}}]});
        let wire = format!("data: {first}\n\n{STOP}{FINAL_USAGE}");
        let Live { reply, settlement } = simulated_stream(ready(true), wire.as_bytes()).unwrap();
        // Keep the reader alive and deliberately never poll it.
        assert_eq!(
            timeout(Duration::from_secs(20), settlement)
                .await
                .unwrap()
                .unwrap()
                .unwrap()
                .cached_tokens,
            3
        );
        drop(reply);
    }

    #[tokio::test]
    async fn stream_failure_only_reports_static_code() {
        let wire = b"data: {\"error\":{\"message\":\"private-raw-billing\"}}\n\n";
        let Live { reply, settlement } = simulated_stream(ready(true), wire).unwrap();
        assert_eq!(settlement.await.unwrap(), Err(FAILED));
        assert_eq!(
            &to_bytes(reply.into_body(), 1024).await.unwrap()[..],
            SSE_FAILURE
        );
    }

    #[test]
    fn cache_accounting_is_a_verified_subset() {
        for details in [
            json!({"prompt_cache_hit_tokens":3}),
            json!({"prompt_tokens_details":{"cached_tokens":3}}),
            json!({"prompt_tokens_details":{"cached_tokens":3},"prompt_cache_hit_tokens":3,"prompt_cache_miss_tokens":6}),
        ] {
            let mut raw = reply();
            raw["usage"]
                .as_object_mut()
                .unwrap()
                .extend(details.as_object().unwrap().clone());
            let result = simulated(ready(false), raw.to_string().as_bytes()).unwrap();
            assert_eq!((result.input_tokens, result.cached_tokens), (9, 3));
        }
        for details in [
            json!({"prompt_cache_hit_tokens":10}),
            json!({"prompt_tokens_details":{"cached_tokens":10}}),
            json!({"prompt_cache_hit_tokens":3,"prompt_tokens_details":{"cached_tokens":1}}),
            json!({"prompt_cache_hit_tokens":3,"prompt_cache_miss_tokens":7}),
            json!({"prompt_tokens_details":{"cached_tokens":-1}}),
            json!({"prompt_cache_hit_tokens":"3"}),
        ] {
            let mut raw = reply();
            raw["usage"]
                .as_object_mut()
                .unwrap()
                .extend(details.as_object().unwrap().clone());
            assert_eq!(
                simulated(ready(false), raw.to_string().as_bytes()).err(),
                Some(FAILED)
            );
        }
    }
}
