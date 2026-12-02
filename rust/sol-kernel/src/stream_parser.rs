// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol-Next Rust v3.10 Streaming SSE Incremental Action Extractor (`stream_parser`):
//! Parses growing partial `os_batch_actions` JSON arguments chunk-by-chunk as tokens arrive,
//! emitting each complete atomic action object `{ ... }` the instant its closing brace arrives
//! so the background virtual display executes Step 1 while DeepSeek is still streaming Steps 2..N.

/// Compacts a balanced JSON object slice onto a single line without raw `\r`/`\n`,
/// preserving all characters inside string literals (escaping any stray unescaped `\r`/`\n`
/// inside strings so newline-delimited JNI transport can never split a step mid-object).
fn compact_json_single_line(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut in_string = false;
    let mut escaped = false;
    for ch in raw.chars() {
        if in_string {
            if escaped {
                out.push(ch);
                escaped = false;
            } else if ch == '\\' {
                out.push(ch);
                escaped = true;
            } else if ch == '"' {
                out.push(ch);
                in_string = false;
            } else if ch == '\n' {
                out.push_str("\\n");
            } else if ch == '\r' {
                out.push_str("\\r");
            } else {
                out.push(ch);
            }
        } else if ch == '"' {
            out.push(ch);
            in_string = true;
        } else if !ch.is_ascii_whitespace() {
            out.push(ch);
        }
    }
    out
}

/// Extracts all complete, balanced top-level JSON objects inside `"steps": [ ... ]`
/// from a partial (possibly truncated) JSON arguments string.
///
/// Each returned JSON step object is compacted to a single line so `\n`-delimited
/// JNI transport never corrupts pretty-printed / multiline JSON steps.
pub fn extract_completed_batch_steps(partial_json: &str) -> Vec<String> {
    let bytes = partial_json.as_bytes();
    let len = bytes.len();

    // Locate `"steps"` key outside string escapes, then the opening `[`
    let Some(array_start) = find_steps_array_start(bytes) else {
        return Vec::new();
    };

    let mut out = Vec::new();
    let mut i = array_start + 1;
    let mut in_string = false;
    let mut escaped = false;
    let mut depth = 0usize;
    let mut obj_start: Option<usize> = None;

    while i < len {
        let b = bytes[i];
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
            i += 1;
            continue;
        }
        match b {
            b'"' => {
                in_string = true;
            }
            b'{' => {
                if depth == 0 {
                    obj_start = Some(i);
                }
                depth += 1;
            }
            b'}' => {
                if depth > 0 {
                    depth -= 1;
                    if depth == 0
                        && let Some(start) = obj_start.take()
                    {
                        if let Ok(slice) = std::str::from_utf8(&bytes[start..=i]) {
                            let compacted = compact_json_single_line(slice.trim());
                            if compacted.contains("\"tool\"") || compacted.contains("\"op\"") {
                                out.push(compacted);
                            }
                        }
                    }
                }
            }
            b']' if depth == 0 => {
                break;
            }
            _ => {}
        }
        i += 1;
    }

    out
}

fn find_steps_array_start(bytes: &[u8]) -> Option<usize> {
    let needle = b"\"steps\"";
    let len = bytes.len();
    if len < needle.len() + 2 {
        return None;
    }
    let mut in_string = false;
    let mut escaped = false;
    let mut i = 0usize;
    while i < len {
        let b = bytes[i];
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
            i += 1;
            continue;
        }
        if b == b'"' {
            if i + needle.len() <= len && &bytes[i..i + needle.len()] == needle {
                // Advance past `"steps"`, whitespace, `:`, whitespace to `[`
                let mut j = i + needle.len();
                while j < len && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < len && bytes[j] == b':' {
                    j += 1;
                    while j < len && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    if j < len && bytes[j] == b'[' {
                        return Some(j);
                    }
                }
            }
            in_string = true;
        }
        i += 1;
    }
    None
}

/// Extracts completed Micro-DSL statements from `"dsl": "o 微信; ct 搜索|张三|1; ..."` mid-SSE.
/// Emits each statement as soon as `;` (or full-width `；`) or the closing `"` of the JSON string arrives,
/// prefixed with `DSL:` so the Kotlin prefire worker executes it in microseconds without waiting for JSON braces.
pub fn extract_completed_dsl_statements(partial_json: &str) -> Vec<String> {
    let bytes = partial_json.as_bytes();
    let Some(str_start) = find_string_value_start(bytes, b"\"dsl\"") else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut current = String::new();
    let mut i = str_start + 1;
    let len = bytes.len();
    let mut escaped = false;

    while i < len {
        let b = bytes[i];
        if escaped {
            match b {
                b'"' => current.push('"'),
                b'\\' => current.push('\\'),
                b'n' | b'r' => {
                    let t = current.trim();
                    if !t.is_empty() {
                        out.push(format!("DSL:{t}"));
                    }
                    current.clear();
                }
                b't' => current.push(' '),
                _ => {
                    current.push('\\');
                    current.push(b as char);
                }
            }
            escaped = false;
            i += 1;
            continue;
        }
        if b == b'\\' {
            escaped = true;
            i += 1;
            continue;
        }
        if b == b'"' {
            let t = current.trim();
            if !t.is_empty() {
                out.push(format!("DSL:{t}"));
            }
            break;
        }
        if b == b';' {
            let t = current.trim();
            if !t.is_empty() {
                out.push(format!("DSL:{t}"));
            }
            current.clear();
            i += 1;
            continue;
        }
        // Full-width UTF-8 semicolon `；` = E3 80 80? No, EF BC 9B!
        if i + 2 < len && b == 0xEF && bytes[i + 1] == 0xBC && bytes[i + 2] == 0x9B {
            let t = current.trim();
            if !t.is_empty() {
                out.push(format!("DSL:{t}"));
            }
            current.clear();
            i += 3;
            continue;
        }
        // Decode valid UTF-8 char slice safely
        if let Ok(rest) = std::str::from_utf8(&bytes[i..]) {
            if let Some(ch) = rest.chars().next() {
                if ch == '\n' || ch == '\r' {
                    let t = current.trim();
                    if !t.is_empty() {
                        out.push(format!("DSL:{t}"));
                    }
                    current.clear();
                } else {
                    current.push(ch);
                }
                i += ch.len_utf8();
                continue;
            }
        }
        break;
    }
    out
}

fn find_string_value_start(bytes: &[u8], needle: &[u8]) -> Option<usize> {
    let len = bytes.len();
    if len < needle.len() + 2 {
        return None;
    }
    let mut in_string = false;
    let mut escaped = false;
    let mut i = 0usize;
    while i < len {
        let b = bytes[i];
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
            i += 1;
            continue;
        }
        if b == b'"' {
            if i + needle.len() <= len && &bytes[i..i + needle.len()] == needle {
                let mut j = i + needle.len();
                while j < len && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < len && bytes[j] == b':' {
                    j += 1;
                    while j < len && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    if j < len && bytes[j] == b'"' {
                        return Some(j);
                    }
                }
            }
            in_string = true;
        }
        i += 1;
    }
    None
}

pub fn extract_completed_steps_newline(partial_json: &str) -> String {
    let dsl_steps = extract_completed_dsl_statements(partial_json);
    if !dsl_steps.is_empty() {
        return dsl_steps.join("\n");
    }
    extract_completed_batch_steps(partial_json).join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_completed_steps_mid_stream_and_ignores_braces_in_strings() {
        let partial1 = r#"{"steps":[{"tool":"os_open_app","query":"设置"},{"tool":"os_click_text","query":"无线{测试}""#;
        let s1 = extract_completed_batch_steps(partial1);
        assert_eq!(s1.len(), 1);
        assert_eq!(s1[0], r#"{"tool":"os_open_app","query":"设置"}"#);

        let partial2 = r#"{"steps":[{"tool":"os_open_app","query":"设置"},{"tool":"os_click_text","query":"无线{测试}"},{"tool":"os_wait_for","te"#;
        let s2 = extract_completed_batch_steps(partial2);
        assert_eq!(s2.len(), 2);
        assert_eq!(s2[1], r#"{"tool":"os_click_text","query":"无线{测试}"}"#);

        let full = r#"{"steps":[{"tool":"os_open_app","query":"设置"},{"tool":"os_click_text","query":"无线{测试}"},{"tool":"os_wait_for","text":"已连接"}],"finishSummary":"ok"}"#;
        let s3 = extract_completed_batch_steps(full);
        assert_eq!(s3.len(), 3);
        assert_eq!(s3[2], r#"{"tool":"os_wait_for","text":"已连接"}"#);
    }

    #[test]
    fn extracts_micro_dsl_statements_mid_stream_on_semicolon() {
        let p1 = r#"{"dsl":"o 微信; ct 搜索|张"#;
        let d1 = extract_completed_dsl_statements(p1);
        assert_eq!(d1, vec!["DSL:o 微信"]);

        let p2 = r#"{"dsl":"o 微信; ct 搜索|张三|1； c? 跳过; d 200,500>800,500","finishSummary":"done"}"#;
        let d2 = extract_completed_dsl_statements(p2);
        assert_eq!(
            d2,
            vec![
                "DSL:o 微信",
                "DSL:ct 搜索|张三|1",
                "DSL:c? 跳过",
                "DSL:d 200,500>800,500",
            ]
        );
    }

    #[test]
    fn extracts_multiline_pretty_printed_json_steps_as_single_lines() {
        let pretty = "{\n  \"steps\": [\n    {\n      \"tool\": \"os_open_app\",\n      \"query\": \"微信\"\n    },\n    {\n      \"tool\": \"os_type\",\n      \"text\": \"第一行\\n第二行 with spaces\"\n    },\n    {\n      \"tool\": \"os_click_text\",\n      \"query\": \"发";
        let joined = extract_completed_steps_newline(pretty);
        let lines: Vec<&str> = joined.lines().collect();
        assert_eq!(lines.len(), 2, "joined={joined:?}");
        assert_eq!(lines[0], r#"{"tool":"os_open_app","query":"微信"}"#);
        assert_eq!(lines[1], r#"{"tool":"os_type","text":"第一行\n第二行 with spaces"}"#);
        assert!(lines.iter().all(|l| !l.contains('\n') && !l.contains('\r')));
    }
}
