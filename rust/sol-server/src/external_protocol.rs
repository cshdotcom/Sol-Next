// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! Stateless external protocol adapters. Only ordinary chat and caller-executed
//! functions reach the existing allowlist, validator and billing transport.
use super::*;
use axum::body::{Body, HttpBody, to_bytes};
use std::{future::poll_fn, pin::Pin};
use tokio::io::{AsyncWriteExt, DuplexStream};
use tokio_util::io::ReaderStream;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Format {
    Chat,
    Responses,
    Messages,
}

type Parsed<T> = Result<T, &'static str>;
const BAD: &str =
    "Invalid or unsupported input. Supply the full conversation and paired tool results.";
const UNSUPPORTED: &str = "Unsupported field or content type. Only stateless text, inline images and client functions are available.";
const TOOLS: &str = "Only client-side function tools are supported. Hosted tools are unavailable.";
const STATE: &str = "Storage, background jobs and references to server-side history are unavailable. Send the full input with store=false.";

fn check(ok: bool) -> Parsed<()> {
    ok.then_some(()).ok_or(BAD)
}
fn only(value: &Value, keys: &[&str]) -> Parsed<()> {
    if value
        .as_object()
        .ok_or(BAD)?
        .keys()
        .any(|k| !keys.contains(&k.as_str()))
    {
        return Err(UNSUPPORTED);
    }
    Ok(())
}
fn string<'a>(v: &'a Value, key: &str) -> Parsed<&'a str> {
    v[key].as_str().ok_or(BAD)
}
fn list(value: &Value, max: usize) -> Parsed<&[Value]> {
    value
        .as_array()
        .filter(|v| !v.is_empty() && v.len() <= max)
        .map(Vec::as_slice)
        .ok_or(BAD)
}
fn copy(from: &Value, to: &mut Value, names: &[&str]) {
    for &name in names {
        if let Some(v) = from.get(name).filter(|v| !v.is_null()) {
            to[name] = v.clone();
        }
    }
}

impl Format {
    pub(super) fn error(self, error: ApiError) -> ApiError {
        if self != Self::Messages {
            return error;
        }
        let (status, Json(detail)) = error;
        let kind = match status.as_u16() {
            401 => "authentication_error",
            402 | 403 => "permission_error",
            413 => "request_too_large",
            429 => "rate_limit_error",
            400..=499 => "invalid_request_error",
            503 => "overloaded_error",
            _ => "api_error",
        };
        let message = detail["error"]["message"]
            .as_str()
            .unwrap_or("Request unavailable.");
        (
            status,
            Json(json!({"type":"error","error":{"type":kind,"message":message}})),
        )
    }

    pub(super) fn input(self, data: Value) -> ApiResult<Value> {
        if self == Self::Chat {
            return Ok(data);
        }
        self.translate(&data)
            .map_err(|message| api_error(StatusCode::BAD_REQUEST, "invalid_request_error", message))
    }

    fn translate(self, data: &Value) -> Parsed<Value> {
        let mut request = json!({"model":string(data,"model")?, "stream":false});
        copy(data, &mut request, &["temperature", "top_p", "stream"]);
        let mut messages = Vec::new();
        if self == Self::Responses {
            if ["previous_response_id", "conversation", "prompt"]
                .iter()
                .any(|k| data.get(*k).is_some())
                || data.get("store").is_some_and(|v| v != false)
                || data.get("background").is_some_and(|v| v != false)
            {
                return Err(STATE);
            }
            only(
                data,
                &[
                    "model",
                    "stream",
                    "input",
                    "instructions",
                    "tools",
                    "tool_choice",
                    "parallel_tool_calls",
                    "max_output_tokens",
                    "temperature",
                    "top_p",
                    "reasoning",
                    "text",
                    "store",
                    "background",
                    "include",
                    "truncation",
                    "metadata",
                    "service_tier",
                ],
            )?;
            check(
                data.get("include")
                    .is_none_or(|v| v.as_array().is_some_and(Vec::is_empty))
                    && data.get("truncation").is_none_or(|v| v == "disabled")
                    && data
                        .get("service_tier")
                        .is_none_or(|v| v == "auto" || v == "default"),
            )?;
            copy(data, &mut request, &["parallel_tool_calls"]);
            if let Some(limit) = data.get("max_output_tokens") {
                request["max_completion_tokens"] = limit.clone();
            }
            if let Some(reasoning) = data.get("reasoning") {
                only(reasoning, &["effort"])?;
                if !reasoning["effort"].is_null() {
                    request["reasoning_effort"] = reasoning["effort"].clone();
                }
            }
            if let Some(text) = data.get("text") {
                only(text, &["format"])?;
                if let Some(format) = text.get("format") {
                    only(format, &["type"])?;
                    check(matches!(
                        format["type"].as_str(),
                        Some("text" | "json_object")
                    ))?;
                    request["response_format"] = format.clone();
                }
            }
            if let Some(instructions) = data.get("instructions") {
                check(instructions.is_string())?;
                messages.push(json!({"role":"system","content":instructions}));
            }
            response_input(&data["input"], &mut messages)?;
        } else {
            only(
                data,
                &[
                    "model",
                    "stream",
                    "messages",
                    "system",
                    "tools",
                    "tool_choice",
                    "max_tokens",
                    "temperature",
                    "top_p",
                    "stop_sequences",
                    "metadata",
                ],
            )?;
            check(data["max_tokens"].as_u64().is_some_and(|v| v > 0))?;
            request["max_tokens"] = data["max_tokens"].clone();
            if let Some(stop) = data.get("stop_sequences") {
                if !stop.as_array().is_some_and(Vec::is_empty) {
                    request["stop"] = stop.clone();
                }
            }
            if let Some(system) = data.get("system") {
                messages.push(json!({"role":"system","content":self.content(system)?}));
            }
            for message in list(&data["messages"], 1024)? {
                anthropic_input(message, &mut messages)?;
            }
        }
        check(data.get("metadata").is_none_or(Value::is_object))?;
        request["messages"] = Value::Array(messages);
        self.functions(data, &mut request)?;
        Ok(request)
    }

    fn functions(self, data: &Value, request: &mut Value) -> Parsed<()> {
        if let Some(tools) = data
            .get("tools")
            .filter(|v| !v.as_array().is_some_and(Vec::is_empty))
        {
            let mut declarations = Vec::new();
            for tool in list(tools, 128)? {
                let mut f = json!({});
                if self == Self::Responses {
                    if tool["type"] != "function" {
                        return Err(TOOLS);
                    }
                    only(
                        tool,
                        &["type", "name", "description", "parameters", "strict"],
                    )?;
                    copy(tool, &mut f, &["parameters", "strict"]);
                } else {
                    if tool.get("type").is_some_and(|t| t != "custom") {
                        return Err(TOOLS);
                    }
                    only(
                        tool,
                        &["type", "name", "description", "input_schema", "strict"],
                    )?;
                    check(tool["input_schema"].is_object())?;
                    f["parameters"] = tool["input_schema"].clone();
                    copy(tool, &mut f, &["strict"]);
                }
                copy(tool, &mut f, &["name", "description"]);
                declarations.push(json!({"type":"function","function":f}));
            }
            request["tools"] = Value::Array(declarations);
        }
        if let Some(choice) = data.get("tool_choice") {
            let value = if self == Self::Responses {
                match choice.as_str() {
                    Some("none" | "auto" | "required") => choice.clone(),
                    None if choice["type"] == "function" => {
                        only(choice, &["type", "name"])?;
                        json!({"type":"function","function":{"name":string(choice,"name")?}})
                    }
                    _ => return Err(TOOLS),
                }
            } else {
                only(choice, &["type", "name", "disable_parallel_tool_use"])?;
                if let Some(disable) = choice.get("disable_parallel_tool_use") {
                    request["parallel_tool_calls"] = json!(!disable.as_bool().ok_or(BAD)?);
                }
                match string(choice, "type")? {
                    "auto" => json!("auto"),
                    "none" => json!("none"),
                    "any" => json!("required"),
                    "tool" => json!({"type":"function","function":{"name":string(choice,"name")?}}),
                    _ => return Err(TOOLS),
                }
            };
            if value != "auto" || request.get("tools").is_some() {
                request["tool_choice"] = value;
            }
        }
        Ok(())
    }

    fn content(self, input: &Value) -> Parsed<Value> {
        if input.is_string() {
            return Ok(input.clone());
        }
        let parts = list(input, 128)?
            .iter()
            .map(|v| self.part(v))
            .collect::<Parsed<Vec<_>>>()?;
        Ok(Value::Array(parts))
    }

    fn part(self, v: &Value) -> Parsed<Value> {
        match (self, string(v, "type")?) {
            (Self::Responses, "input_text" | "output_text" | "text") | (Self::Messages, "text") => {
                only(v, &["type", "text", "annotations", "logprobs"])?;
                for key in ["annotations", "logprobs"] {
                    check(
                        v.get(key)
                            .is_none_or(|a| a.is_null() || a.as_array().is_some_and(Vec::is_empty)),
                    )?;
                }
                Ok(json!({"type":"text","text":string(v,"text")?}))
            }
            (Self::Responses, "input_image") => {
                only(v, &["type", "image_url", "detail"])?;
                let mut image = json!({"url":string(v,"image_url")?});
                copy(v, &mut image, &["detail"]);
                Ok(json!({"type":"image_url","image_url":image}))
            }
            (Self::Messages, "image") => {
                only(v, &["type", "source"])?;
                let src = &v["source"];
                only(src, &["type", "media_type", "data"])?;
                check(src["type"] == "base64")?;
                let url = format!(
                    "data:{};base64,{}",
                    string(src, "media_type")?,
                    string(src, "data")?
                );
                Ok(json!({"type":"image_url","image_url":{"url":url}}))
            }
            _ => Err(UNSUPPORTED),
        }
    }
}

fn function(id: &str, name: &str, arguments: &str) -> Parsed<Value> {
    check(serde_json::from_str::<Value>(arguments).is_ok_and(|v| v.is_object()))?;
    Ok(json!({"id":id,"type":"function","function":{"name":name,"arguments":arguments}}))
}

fn response_input(input: &Value, messages: &mut Vec<Value>) -> Parsed<()> {
    if let Some(text) = input.as_str() {
        messages.push(json!({"role":"user","content":text}));
        return Ok(());
    }
    // Consecutive function calls form one parallel assistant turn. Pairing
    // and all ID and function-name checks are enforced by proxy::prepare.
    for item in list(input, 1024)? {
        check(item.get("status").is_none_or(|s| s == "completed"))?;
        let kind = item
            .get("type")
            .map_or(Ok("message"), |v| v.as_str().ok_or(BAD))?;
        match kind {
            "message" => {
                only(item, &["id", "type", "role", "content", "status"])?;
                let role = string(item, "role")?;
                check(matches!(
                    role,
                    "user" | "assistant" | "system" | "developer"
                ))?;
                messages.push(
                    json!({"role":role,"content":Format::Responses.content(&item["content"])?}),
                );
            }
            "function_call" => {
                only(
                    item,
                    &["id", "type", "name", "arguments", "call_id", "status"],
                )?;
                let call = function(
                    string(item, "call_id")?,
                    string(item, "name")?,
                    string(item, "arguments")?,
                )?;
                if let Some(prev) = messages.last_mut().filter(|m| m["role"] == "assistant") {
                    if prev.get("tool_calls").is_none() {
                        prev["tool_calls"] = json!([]);
                    }
                    prev["tool_calls"].as_array_mut().ok_or(BAD)?.push(call);
                } else {
                    messages.push(json!({"role":"assistant","content":null,"tool_calls":[call]}));
                }
            }
            "function_call_output" => {
                only(item, &["id", "type", "call_id", "output", "status"])?;
                messages.push(json!({"role":"tool","tool_call_id":string(item,"call_id")?,
                    "content":Format::Responses.content(&item["output"])?}));
            }
            _ => return Err(UNSUPPORTED),
        }
    }
    Ok(())
}

fn anthropic_input(message: &Value, messages: &mut Vec<Value>) -> Parsed<()> {
    only(message, &["role", "content"])?;
    let role = string(message, "role")?;
    check(matches!(role, "user" | "assistant"))?;
    if message["content"].is_string() {
        messages.push(message.clone());
        return Ok(());
    }
    let mut content = Vec::new();
    let mut calls = Vec::new();
    for block in list(&message["content"], 128)? {
        match string(block, "type")? {
            "tool_use" if role == "assistant" => {
                only(block, &["type", "id", "name", "input"])?;
                check(block["input"].is_object())?;
                calls.push(function(
                    string(block, "id")?,
                    string(block, "name")?,
                    &block["input"].to_string(),
                )?);
            }
            "tool_result" if role == "user" && content.is_empty() => {
                only(block, &["type", "tool_use_id", "content", "is_error"])?;
                let mut result = Format::Messages.content(&block["content"])?;
                if let Some(err) = block.get("is_error") {
                    if err.as_bool().ok_or(BAD)? {
                        if let Some(parts) = result.as_array_mut() {
                            parts.insert(0, json!({"type":"text","text":"Tool error:"}));
                        } else {
                            result = json!(format!("Tool error: {}", result.as_str().ok_or(BAD)?));
                        }
                    }
                }
                messages.push(json!({"role":"tool","tool_call_id":string(block,"tool_use_id")?,"content":result}));
            }
            _ if calls.is_empty() => content.push(Format::Messages.part(block)?),
            _ => return Err(UNSUPPORTED),
        }
        check(messages.len() <= 1024)?;
    }
    if !calls.is_empty() || !content.is_empty() {
        let mut out = json!({"role":role,"content":null});
        if !content.is_empty() {
            out["content"] = Value::Array(content);
        }
        if !calls.is_empty() {
            out["tool_calls"] = Value::Array(calls);
        }
        messages.push(out);
    }
    Ok(())
}

const MAX_OUTPUT: usize = 8 * 1024 * 1024;
const MAX_WIRE: usize = 64 * 1024 * 1024;
type Valid<T> = Result<T, ()>;
fn valid(ok: bool) -> Valid<()> {
    ok.then_some(()).ok_or(())
}
fn identifier(prefix: &str) -> String {
    format!("{prefix}_{}", uuid::Uuid::new_v4().simple())
}

// All values consumed below already passed the chat decoder's provider
// redaction, tool allowlist, identity, and accounting checks. The adapter
// never sees the account key, provider headers, upstream IDs or raw errors.
struct Events {
    format: Format,
    sequence: u64,
    sent: u64,
    bytes: Vec<u8>,
}
impl Events {
    fn new(format: Format) -> Self {
        Self {
            format,
            sequence: 0,
            sent: 0,
            bytes: Vec::new(),
        }
    }
    fn push(&mut self, kind: &str, mut value: Value) {
        value["type"] = json!(kind);
        if self.format == Format::Responses {
            value["sequence_number"] = json!(self.sequence);
            self.sequence += 1;
        }
        self.bytes.extend_from_slice(b"event: ");
        self.bytes.extend_from_slice(kind.as_bytes());
        self.bytes.extend_from_slice(b"\ndata: ");
        self.bytes.extend_from_slice(value.to_string().as_bytes());
        self.bytes.extend_from_slice(b"\n\n");
    }
    async fn flush(&mut self, pipe: &mut DuplexStream) -> Valid<()> {
        tokio::time::timeout(Duration::from_secs(15), pipe.write_all(&self.bytes))
            .await
            .map_err(|_| ())?
            .map_err(|_| ())?;
        self.bytes.clear();
        self.sent = self.sequence;
        Ok(())
    }
}

#[derive(Default)]
struct Call {
    id: String,
    name: String,
    arguments: String,
}

struct Answer {
    format: Format,
    id: String,
    message_id: String,
    model: String,
    created: u64,
    parallel: bool,
    text: String,
    calls: Vec<Call>,
    retained: usize,
    finish: Option<String>,
    usage: Option<Value>,
}
impl Answer {
    fn new(format: Format, model: String, parallel: bool) -> Self {
        Self {
            format,
            id: identifier(if format == Format::Messages {
                "msg"
            } else {
                "resp"
            }),
            message_id: identifier("msg"),
            created: crate::db::now_ms().max(0) as u64 / 1000,
            model,
            parallel,
            text: String::new(),
            calls: Vec::new(),
            retained: 0,
            finish: None,
            usage: None,
        }
    }
    fn response(&self, status: &str) -> Value {
        json!({"id":self.id,"object":"response","created_at":self.created,"model":self.model,
            "status":status,"error":null,"incomplete_details":null,"output":[],
            "usage":null,"store":false,"parallel_tool_calls":self.parallel,"metadata":{}})
    }
    fn message(&self) -> Value {
        json!({"id":self.id,"type":"message","role":"assistant","content":[],"model":self.model,
            "stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":0,"output_tokens":0}})
    }
    fn start(&self, events: &mut Events) {
        if self.format == Format::Responses {
            let response = self.response("in_progress");
            events.push("response.created", json!({"response":response}));
            events.push("response.in_progress", json!({"response":response}));
        } else {
            events.push("message_start", json!({"message":self.message()}));
        }
    }
    fn failure(&self, events: &mut Events) {
        if self.format == Format::Responses {
            let mut failed = self.response("failed");
            failed["error"] =
                json!({"code":"server_error","message":"The model response was interrupted."});
            events.push("response.failed", json!({"response":failed}));
        } else {
            events.push("error",json!({"error":{"type":"api_error","message":"The model response was interrupted."}}));
        }
    }
    fn delta(&self, events: &mut Events, text: &str) {
        if self.format == Format::Responses {
            if self.text.is_empty() {
                events.push("response.output_item.added",json!({"output_index":0,
                    "item":{"id":self.message_id,"type":"message","role":"assistant","status":"in_progress","content":[]}}));
                events.push("response.content_part.added",json!({"item_id":self.message_id,"output_index":0,
                    "content_index":0,"part":{"type":"output_text","text":"","annotations":[],"logprobs":[]}}));
            }
            events.push(
                "response.output_text.delta",
                json!({"item_id":self.message_id,"output_index":0,
                "content_index":0,"delta":text,"logprobs":[]}),
            );
        } else {
            if self.text.is_empty() {
                events.push(
                    "content_block_start",
                    json!({"index":0,"content_block":{"type":"text","text":""}}),
                );
            }
            events.push(
                "content_block_delta",
                json!({"index":0,"delta":{"type":"text_delta","text":text}}),
            );
        }
    }

    fn consume(&mut self, chunk: &Value, mut events: Option<&mut Events>) -> Valid<()> {
        let streaming = events.is_some();
        valid(
            chunk["model"] == self.model && chunk.get("error").is_none() && self.usage.is_none(),
        )?;
        let choices = chunk["choices"].as_array().ok_or(())?;
        if let [choice] = choices.as_slice() {
            valid(self.finish.is_none())?;
            let msg = &choice[if streaming { "delta" } else { "message" }];
            valid(msg.is_object())?;
            if let Some(text) = msg["content"].as_str().filter(|v| !v.is_empty()) {
                self.retained += text.len();
                valid(self.retained <= MAX_OUTPUT)?;
                if let Some(out) = events.as_mut() {
                    self.delta(out, text);
                }
                self.text.push_str(text);
            }
            if let Some(parts) = msg.get("tool_calls") {
                for (i, part) in parts.as_array().ok_or(())?.iter().enumerate() {
                    let index = if streaming {
                        part["index"].as_u64().ok_or(())?
                    } else {
                        i as u64
                    };
                    valid(index < 128 && index <= self.calls.len() as u64)?;
                    let index = index as usize;
                    if index == self.calls.len() {
                        let id = part["id"].as_str().ok_or(())?;
                        valid(id.starts_with("call_") && id.len() <= 128)?;
                        self.calls.push(Call {
                            id: id.into(),
                            ..Default::default()
                        });
                    } else {
                        valid(part.get("id").is_none())?;
                    }
                    let call = &mut self.calls[index];
                    for (field, target) in
                        [("name", &mut call.name), ("arguments", &mut call.arguments)]
                    {
                        if let Some(value) = part["function"].get(field) {
                            let text = value.as_str().ok_or(())?;
                            self.retained += text.len();
                            valid(self.retained <= MAX_OUTPUT)?;
                            target.push_str(text);
                        }
                    }
                }
            }
            if let Some(reason) = choice["finish_reason"].as_str() {
                valid(matches!(
                    reason,
                    "stop" | "tool_calls" | "length" | "content_filter"
                ))?;
                self.finish = Some(reason.into());
            }
        } else {
            valid(streaming && choices.is_empty() && self.finish.is_some())?;
        }
        if let Some(usage) = chunk.get("usage") {
            valid(self.finish.is_some())?;
            let input = usage["prompt_tokens"].as_u64().ok_or(())?;
            let output = usage["completion_tokens"].as_u64().ok_or(())?;
            let total = input.checked_add(output).ok_or(())?;
            valid(input > 0 && output > 0 && usage["total_tokens"] == total)?;
            let mut stats = json!({"input_tokens":input,"output_tokens":output});
            if self.format == Format::Responses {
                stats["total_tokens"] = json!(total);
                if let Some(cached) = usage["prompt_tokens_details"]["cached_tokens"].as_u64() {
                    stats["input_tokens_details"] = json!({"cached_tokens":cached});
                }
            }
            self.usage = Some(stats);
        }
        Ok(())
    }

    // Buffer tool fragments until both the finish and accounting trailer are
    // verified. A truncated tool must never become an executable event.
    fn finish(&self, mut events: Option<&mut Events>) -> Valid<Value> {
        let reason = self.finish.as_deref().ok_or(())?;
        let usage = self.usage.as_ref().ok_or(())?;
        let incomplete = matches!(reason, "length" | "content_filter");
        if !incomplete {
            valid((reason == "tool_calls") == !self.calls.is_empty())?;
            valid(!self.text.is_empty() || !self.calls.is_empty())?;
        }
        let status = if incomplete {
            "incomplete"
        } else {
            "completed"
        };
        let responses = self.format == Format::Responses;
        let mut items = Vec::new();
        if !self.text.is_empty() {
            if responses {
                let part =
                    json!({"type":"output_text","text":self.text,"annotations":[],"logprobs":[]});
                let item = json!({"id":self.message_id,"type":"message","role":"assistant","status":status,"content":[part]});
                if let Some(out) = events.as_mut() {
                    out.push(
                        "response.output_text.done",
                        json!({"output_index":0,"item_id":self.message_id,
                        "content_index":0,"text":self.text,"logprobs":[]}),
                    );
                    out.push(
                        "response.content_part.done",
                        json!({"output_index":0,"item_id":self.message_id,
                        "content_index":0,"part":part}),
                    );
                    out.push(
                        "response.output_item.done",
                        json!({"output_index":0,"item":item}),
                    );
                }
                items.push(item);
            } else {
                items.push(json!({"type":"text","text":self.text}));
                if let Some(out) = events.as_mut() {
                    out.push("content_block_stop", json!({"index":0}));
                }
            }
        }
        if !incomplete {
            for call in &self.calls {
                valid(!call.name.is_empty())?;
                let input: Value = serde_json::from_str(&call.arguments).map_err(|_| ())?;
                valid(input.is_object())?;
                let index = items.len();
                if responses {
                    let id = identifier("fc");
                    let item = json!({"type":"function_call","id":id,"call_id":call.id,
                        "name":call.name,"arguments":call.arguments,"status":"completed"});
                    if let Some(out) = events.as_mut() {
                        out.push("response.output_item.added",json!({"output_index":index,
                           "item":{"type":"function_call","id":id,"call_id":call.id,"name":call.name,
                              "arguments":"","status":"in_progress"}}));
                        out.push(
                            "response.function_call_arguments.delta",
                            json!({"output_index":index,
                            "item_id":id,"delta":call.arguments}),
                        );
                        out.push(
                            "response.function_call_arguments.done",
                            json!({"output_index":index,
                            "item_id":id,"name":call.name,"arguments":call.arguments}),
                        );
                        out.push(
                            "response.output_item.done",
                            json!({"output_index":index,"item":item}),
                        );
                    }
                    items.push(item);
                } else {
                    let item =
                        json!({"type":"tool_use","id":call.id,"name":call.name,"input":input});
                    if let Some(out) = events.as_mut() {
                        out.push("content_block_start",json!({"index":index,
                            "content_block":{"type":"tool_use","id":call.id,"name":call.name,"input":{}}}));
                        out.push(
                            "content_block_delta",
                            json!({"index":index,
                            "delta":{"type":"input_json_delta","partial_json":call.arguments}}),
                        );
                        out.push("content_block_stop", json!({"index":index}));
                    }
                    items.push(item);
                }
            }
        }
        if responses {
            let mut result = self.response(status);
            result["output"] = Value::Array(items);
            result["usage"] = usage.clone();
            if incomplete {
                result["incomplete_details"] = json!({"reason":if reason=="length" {"max_output_tokens"} else {"content_filter"}});
            }
            if let Some(out) = events {
                out.push(
                    if incomplete {
                        "response.incomplete"
                    } else {
                        "response.completed"
                    },
                    json!({"response":result}),
                );
            }
            Ok(result)
        } else {
            let mut result = self.message();
            let stop = match reason {
                "tool_calls" => "tool_use",
                "length" => "max_tokens",
                "content_filter" => "refusal",
                _ => "end_turn",
            };
            result["content"] = Value::Array(items);
            result["usage"] = usage.clone();
            result["stop_reason"] = json!(stop);
            if let Some(out) = events {
                out.push(
                    "message_delta",
                    json!({"delta":{"stop_reason":stop,"stop_sequence":null},"usage":usage}),
                );
                out.push("message_stop", json!({}));
            }
            Ok(result)
        }
    }
}

// The inner decoder emits exactly one canonical data line per event (or a
// keepalive). Its HTTP body can split anywhere, including inside a UTF-8 codepoint.
async fn relay(
    mut body: Body,
    answer: &mut Answer,
    events: &mut Events,
    pipe: &mut DuplexStream,
) -> Valid<()> {
    answer.start(events);
    events.flush(pipe).await?;
    let mut line = Vec::new();
    let mut done = false;
    let mut received = 0usize;
    while let Some(frame) = poll_fn(|cx| Pin::new(&mut body).poll_frame(cx)).await {
        let bytes = frame.map_err(|_| ())?.into_data().map_err(|_| ())?;
        received += bytes.len();
        valid(received <= MAX_WIRE)?;
        for piece in bytes.split_inclusive(|v| *v == b'\n') {
            valid(line.len() + piece.len() <= MAX_OUTPUT)?;
            line.extend_from_slice(piece);
            if !piece.ends_with(b"\n") {
                continue;
            }
            if line != b"\n" {
                valid(!done)?;
                if line == b": keep-alive\n" {
                    events.bytes.extend_from_slice(b": keep-alive\n\n");
                } else if line == b"data: [DONE]\n" {
                    done = true;
                } else {
                    let data = line.strip_prefix(b"data: ").ok_or(())?;
                    let chunk = serde_json::from_slice(data).map_err(|_| ())?;
                    answer.consume(&chunk, Some(events))?;
                }
            }
            line.clear();
            if events.bytes.len() >= 64 * 1024 {
                events.flush(pipe).await?;
            }
        }
        if !events.bytes.is_empty() {
            events.flush(pipe).await?;
        }
    }
    valid(done && line.is_empty())?;
    answer.finish(Some(events))?;
    events.flush(pipe).await
}

impl Format {
    pub(super) async fn output(
        self,
        reply: Response,
        model: String,
        parallel: bool,
        stream: bool,
    ) -> ApiResult<Response> {
        if self == Self::Chat {
            return Ok(reply);
        }
        let mut answer = Answer::new(self, model, parallel);
        let body = reply.into_body();
        if !stream {
            let bad = || {
                api_error(
                    StatusCode::BAD_GATEWAY,
                    "completion_failed",
                    "The model did not return a complete response.",
                )
            };
            let bytes = to_bytes(body, MAX_OUTPUT).await.map_err(|_| bad())?;
            let chunk = serde_json::from_slice(&bytes).map_err(|_| bad())?;
            answer.consume(&chunk, None).map_err(|_| bad())?;
            let result = answer.finish(None).map_err(|_| bad())?;
            return Ok(([(header::CACHE_CONTROL, "no-store")], Json(result)).into_response());
        }
        let (reader, mut pipe) = tokio::io::duplex(64 * 1024);
        tokio::spawn(async move {
            let mut events = Events::new(self);
            if relay(body, &mut answer, &mut events, &mut pipe)
                .await
                .is_err()
            {
                events.bytes.clear();
                events.sequence = events.sent;
                answer.failure(&mut events);
                let _ = events.flush(&mut pipe).await;
            }
        });
        Ok((
            [
                ("content-type", "text/event-stream; charset=utf-8"),
                ("cache-control", "no-store, no-transform"),
                ("x-accel-buffering", "no"),
            ],
            Body::from_stream(ReaderStream::new(reader)),
        )
            .into_response())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const FORMS: [Format; 2] = [Format::Responses, Format::Messages];

    fn invocation(format: Format, stream: bool) -> Value {
        if format == Format::Responses {
            json!({"model":MODEL,"instructions":"Use a function","input":"Weather?","stream":stream,
                "max_output_tokens":64,"parallel_tool_calls":true,"tool_choice":{"type":"function","name":"lookup"},
                "tools":[{"type":"function","name":"lookup","description":"Weather","parameters":{"type":"object"}}]})
        } else {
            json!({"model":MODEL,"system":"Use a function","messages":[{"role":"user","content":"Weather?"}],
                "stream":stream,"max_tokens":64,"tool_choice":{"type":"tool","name":"lookup","disable_parallel_tool_use":false},
                "tools":[{"name":"lookup","description":"Weather","input_schema":{"type":"object"}}]})
        }
    }
    fn prepare(format: Format, input: Value) -> proxy::Prepared {
        proxy::prepare(format.input(input).unwrap(), MODEL, 256).unwrap()
    }
    fn counts() -> Value {
        json!({"prompt_tokens":22,"completion_tokens":14,"total_tokens":36,"prompt_tokens_details":{"cached_tokens":5}})
    }
    async fn convert(format: Format, reply: Response, stream: bool) -> String {
        let result = format
            .output(reply, MODEL.into(), true, stream)
            .await
            .unwrap();
        assert_eq!(result.status(), StatusCode::OK);
        let bytes = to_bytes(result.into_body(), 1024 * 1024).await.unwrap();
        let wire = String::from_utf8(bytes.to_vec()).unwrap();
        for hidden in [
            "private-route",
            "private-id",
            "private-call",
            "secret-thinking",
            "private-token",
            "[DONE]",
        ] {
            assert!(!wire.contains(hidden));
        }
        wire
    }
    #[tokio::test]
    async fn both_protocols_round_trip_parallel_calls_and_results_without_server_state() {
        for format in FORMS {
            let body = invocation(format, false);
            let chat = format.input(body.clone()).unwrap();
            assert_eq!(chat["messages"][0]["role"], "system");
            assert_eq!(chat["tools"][0]["function"]["name"], "lookup");
            assert_eq!(chat["tool_choice"]["function"]["name"], "lookup");
            let calls = [0, 1].map(|i| {
                json!({"id":format!("private-call-{i}"),"type":"function",
                "function":{"name":"lookup","arguments":json!({"city":i}).to_string()}})
            });
            let raw = json!({"model":"private-route","id":"private-id","token":"private-token",
                "choices":[{"message":{"role":"assistant","content":"Calling","tool_calls":calls,
                    "reasoning_content":"secret-thinking"},"finish_reason":"tool_calls"}],"usage":counts()});
            let completion =
                proxy::simulated(prepare(format, body.clone()), raw.to_string().as_bytes())
                    .unwrap();
            let output: Value =
                serde_json::from_str(&convert(format, completion.reply, false).await).unwrap();
            assert_eq!(output["model"], MODEL);
            assert_eq!(output["usage"]["input_tokens"], 22);
            assert_eq!(output["usage"]["output_tokens"], 14);
            let mut next = body.clone();
            next["tool_choice"] = if format == Format::Responses {
                json!("auto")
            } else {
                json!({"type":"auto"})
            };
            if format == Format::Responses {
                assert_eq!(output["store"], false);
                assert_eq!(output["usage"]["input_tokens_details"]["cached_tokens"], 5);
                assert_eq!(output["status"], "completed");
                assert_eq!(output["output"][0]["content"][0]["text"], "Calling");
                let mut input = vec![json!({"role":"user","content":"Weather?"})];
                input.extend_from_slice(output["output"].as_array().unwrap());
                for i in [2, 1] {
                    let call = &output["output"][i];
                    assert_eq!(call["type"], "function_call");
                    assert_eq!(call["name"], "lookup");
                    input.push(json!({"type":"function_call_output","call_id":call["call_id"],"output":"Clear"}));
                }
                next["input"] = Value::Array(input);
            } else {
                assert_eq!(output["stop_reason"], "tool_use");
                assert_eq!(output["content"][0]["text"], "Calling");
                let results = [2, 1].map(|i| {
                    let call = &output["content"][i];
                    assert_eq!(call["type"], "tool_use");
                    assert_eq!(call["input"]["city"], i - 1);
                    json!({"type":"tool_result","tool_use_id":call["id"],"content":"Clear"})
                });
                let history = next["messages"].as_array_mut().unwrap();
                history.push(json!({"role":"assistant","content":output["content"]}));
                history.push(json!({"role":"user","content":results}));
            }
            let history = format.input(next.clone()).unwrap();
            assert_eq!(
                history["messages"][2]["tool_calls"]
                    .as_array()
                    .unwrap()
                    .len(),
                2
            );
            assert_eq!(history["messages"][3]["role"], "tool");
            assert_eq!(
                history["messages"][3]["tool_call_id"],
                history["messages"][2]["tool_calls"][1]["id"]
            );
            prepare(format, next);
        }
    }
    #[test]
    fn accepts_inline_images_but_rejects_remote_content_opaque_state_and_hosted_tools() {
        let png = "iVBORw0KGgoAAAAB";
        for format in FORMS {
            let mut valid = invocation(format, false);
            if format == Format::Responses {
                valid["input"] = json!([{"role":"user","content":[{"type":"input_text","text":"Explain"},
                    {"type":"input_image","image_url":format!("data:image/png;base64,{png}")}]}]);
            } else {
                valid["messages"][0]["content"] = json!([{"type":"text","text":"Explain"},
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":png}}]);
            }
            prepare(format, valid.clone());
            let mut hosted = valid.clone();
            hosted["tools"] = json!([{"type":"web_search","name":"search"}]);
            let (_, Json(error)) = format.input(hosted).unwrap_err();
            assert_eq!(error["error"]["message"], TOOLS);
            let mut sensitive = valid.clone();
            sensitive["headers"] = json!({"authorization":"do-not-copy"});
            let (_, Json(error)) = format.input(sensitive).unwrap_err();
            assert!(!error.to_string().contains("do-not-copy"));
            if format == Format::Messages {
                valid["messages"][0]["content"][1]["source"] =
                    json!({"type":"url","url":"https://example.test"});
                assert!(format.input(valid).is_err());
            } else {
                valid["input"][0]["content"][1]["image_url"] = json!("https://example.test");
                assert!(proxy::prepare(format.input(valid).unwrap(), MODEL, 256).is_err());
            }
        }
        for (field, value) in [
            ("store", json!(true)),
            ("background", json!(true)),
            ("conversation", json!("c")),
            ("previous_response_id", json!("resp_test")),
            ("tools", json!([{"type":"code_interpreter"}])),
            ("input", json!([{"type":"item_reference","id":"msg_1"}])),
        ] {
            let mut data = invocation(Format::Responses, false);
            data[field] = value;
            assert!(Format::Responses.input(data).is_err());
        }
        let orphan = json!({"model":MODEL,"input":[{"type":"function_call_output","call_id":"extra","output":"test"}]});
        assert!(proxy::prepare(Format::Responses.input(orphan).unwrap(), MODEL, 256).is_err());
    }

    fn stream(events: &[Value], done: bool) -> String {
        let mut s = String::new();
        for event in events {
            s.push_str(&format!("data: {event}\n\n"));
        }
        if done {
            s.push_str("data: [DONE]\n\n");
        }
        s
    }
    fn events(wire: &str, format: Format) -> Vec<Value> {
        let mut values = Vec::new();
        for event in wire.split_terminator("\n\n") {
            let (name, data) = event.split_once("\ndata: ").unwrap();
            let packet: Value = serde_json::from_str(data).unwrap();
            assert_eq!(packet["type"], name.strip_prefix("event: ").unwrap());
            if format == Format::Responses {
                assert_eq!(packet["sequence_number"], values.len());
            }
            values.push(packet);
        }
        values
    }
    async fn projected(format: Format, frames: &[Value], done: bool) -> Vec<Value> {
        let prepared = prepare(format, invocation(format, true));
        let live = proxy::simulated_stream(prepared, stream(frames, done).as_bytes()).unwrap();
        let wire = convert(format, live.reply, true).await;
        events(&wire, format)
    }
    fn fragments() -> Vec<Value> {
        vec![
            json!({"id":"private-id","model":"private-route","choices":[{"delta":{"content":"查","reasoning_content":"secret-thinking"}}]}),
            json!({"choices":[{"delta":{"content":"询","tool_calls":[{"index":0,"id":"private-call",
                "function":{"name":"look","arguments":"{\"name\":\""}}]}}]}),
            json!({"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"up","arguments":"abc\"}"}}]},"finish_reason":"tool_calls"}]}),
            json!({"choices":[],"usage":counts()}),
        ]
    }
    #[tokio::test]
    async fn streaming_deltas_and_validated_functions_have_matching_ids_and_a_single_terminal() {
        for format in FORMS {
            let packets = projected(format, &fragments(), true).await;
            let by_type = |name: &str| {
                packets
                    .iter()
                    .filter(|v| v["type"] == name)
                    .cloned()
                    .collect::<Vec<_>>()
            };
            if format == Format::Responses {
                assert_eq!(packets[0]["type"], "response.created");
                assert_eq!(packets.last().unwrap()["type"], "response.completed");
                assert_eq!(by_type("response.completed").len(), 1);
                let result = &packets.last().unwrap()["response"];
                assert_eq!(result["id"], packets[0]["response"]["id"]);
                assert_eq!(result["output"][0]["content"][0]["text"], "查询");
                assert_eq!(result["usage"]["total_tokens"], 36);
                let call = &result["output"][1];
                assert_eq!(call["name"], "lookup");
                assert_eq!(call["arguments"], "{\"name\":\"abc\"}");
                assert_eq!(
                    by_type("response.function_call_arguments.delta")[0]["item_id"],
                    call["id"]
                );
                assert_eq!(by_type("response.output_text.delta").len(), 2);
                assert_eq!(by_type("response.output_item.done").len(), 2);
            } else {
                assert_eq!(packets[0]["type"], "message_start");
                assert_eq!(packets.last().unwrap()["type"], "message_stop");
                assert_eq!(by_type("message_stop").len(), 1);
                assert_eq!(
                    by_type("content_block_start")[1]["content_block"]["name"],
                    "lookup"
                );
                assert_eq!(
                    by_type("content_block_delta")[2]["delta"]["partial_json"],
                    "{\"name\":\"abc\"}"
                );
                assert_eq!(by_type("content_block_stop").len(), 2);
                assert_eq!(
                    by_type("message_delta")[0]["delta"]["stop_reason"],
                    "tool_use"
                );
                assert_eq!(by_type("message_delta")[0]["usage"]["output_tokens"], 14);
            }
        }
    }
    #[tokio::test]
    async fn missing_finish_usage_or_done_never_completes_or_releases_tool_arguments() {
        for format in FORMS {
            let mut frames = fragments();
            for (count, done) in [(2, false), (2, true), (3, true), (4, false)] {
                let packets = projected(format, &frames[..count], done).await;
                let last = packets.last().unwrap();
                assert_eq!(
                    last["type"],
                    if format == Format::Responses {
                        "response.failed"
                    } else {
                        "error"
                    }
                );
                let wire = json!(packets).to_string();
                for absent in [
                    "response.completed",
                    "message_stop",
                    "input_json_delta",
                    "function_call_arguments",
                    "lookup",
                ] {
                    assert!(!wire.contains(absent));
                }
            }
            frames[2]["choices"][0]["finish_reason"] = json!("length");
            let packets = projected(format, &frames, true).await;
            let last = packets.last().unwrap();
            if format == Format::Responses {
                assert_eq!(last["type"], "response.incomplete");
                assert_eq!(
                    last["response"]["incomplete_details"]["reason"],
                    "max_output_tokens"
                );
            } else {
                assert_eq!(
                    packets[packets.len() - 2]["delta"]["stop_reason"],
                    "max_tokens"
                );
            }
            assert!(!json!(packets).to_string().contains("lookup"));
        }
    }
}
