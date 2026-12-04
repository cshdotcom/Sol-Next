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

fn parse_hex4(chars: &mut std::str::Chars<'_>) -> Result<Option<u16>, [char; 4]> {
    let mut raw = ['\0'; 4];
    let mut count = 0usize;
    let mut val = 0u16;
    let mut valid = true;
    for slot in &mut raw {
        let Some(c) = chars.next() else {
            return Ok(None); // truncated stream mid-\uXXXX
        };
        *slot = c;
        count += 1;
        if let Some(d) = c.to_digit(16) {
            val = (val << 4) | (d as u16);
        } else {
            valid = false;
        }
    }
    if valid && count == 4 {
        Ok(Some(val))
    } else {
        Err(raw)
    }
}

/// Extracts completed Micro-DSL statements from `"dsl": "o 微信; ct 搜索|张三|1; ..."` mid-SSE.
/// Emits each statement as soon as `;` (or full-width `；`) or the closing `"` of the JSON string arrives,
/// prefixed with `DSL:` so the Kotlin prefire worker executes it in microseconds without waiting for JSON braces.
pub fn extract_completed_dsl_statements(partial_json: &str) -> Vec<String> {
    let bytes = partial_json.as_bytes();
    let Some(str_start) = find_string_value_start(bytes, b"\"dsl\"") else {
        return Vec::new();
    };
    // `str_start` points to ASCII `"` (0x22), so `str_start + 1` is guaranteed to be a UTF-8 char boundary.
    let mut out = Vec::new();
    let mut current = String::new();
    let mut chars = partial_json[str_start + 1..].chars();

    let flush = |cur: &mut String, out: &mut Vec<String>| {
        let t = cur.trim();
        if !t.is_empty() {
            out.push(format!("DSL:{t}"));
        }
        cur.clear();
    };

    while let Some(ch) = chars.next() {
        match ch {
            '\\' => {
                let Some(esc) = chars.next() else {
                    break; // truncated mid-escape at end of SSE chunk
                };
                match esc {
                    '"' => current.push('"'),
                    '\\' => current.push('\\'),
                    '/' => current.push('/'),
                    'n' | 'r' => flush(&mut current, &mut out),
                    't' => current.push(' '),
                    'b' => current.push('\u{0008}'),
                    'f' => current.push('\u{000C}'),
                    'u' => match parse_hex4(&mut chars) {
                        Ok(None) => break, // truncated mid-\uXXXX
                        Err(raw) => {
                            current.push('\\');
                            current.push('u');
                            for c in raw {
                                current.push(c);
                            }
                        }
                        Ok(Some(unit)) => {
                            let decoded = if (0xD800..=0xDBFF).contains(&unit) {
                                // High surrogate: peek ahead for `\uYYYY` low surrogate
                                let mut look = chars.clone();
                                if look.next() == Some('\\') {
                                    match look.next() {
                                        None => break, // truncated mid-surrogate pair
                                        Some('u') => match parse_hex4(&mut look) {
                                            Ok(None) => break, // truncated mid-low-surrogate
                                            Ok(Some(lo)) if (0xDC00..=0xDFFF).contains(&lo) => {
                                                chars = look;
                                                let cp = 0x10000
                                                    + ((((unit as u32) - 0xD800) << 10)
                                                        | ((lo as u32) - 0xDC00));
                                                char::from_u32(cp).unwrap_or('\u{FFFD}')
                                            }
                                            _ => '\u{FFFD}',
                                        },
                                        _ => '\u{FFFD}',
                                    }
                                } else {
                                    '\u{FFFD}'
                                }
                            } else {
                                char::from_u32(unit as u32).unwrap_or('\u{FFFD}')
                            };
                            if matches!(decoded, '\n' | '\r' | ';' | '；') {
                                flush(&mut current, &mut out);
                            } else {
                                current.push(decoded);
                            }
                        }
                    },
                    other => {
                        current.push('\\');
                        current.push(other);
                    }
                }
            }
            '"' => {
                flush(&mut current, &mut out);
                break;
            }
            ';' | '；' | '\n' | '\r' => {
                flush(&mut current, &mut out);
            }
            other => {
                current.push(other);
            }
        }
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

    #[test]
    fn dsl_parser_decodes_unicode_escapes_handles_non_ascii_escape_and_is_linear_time() {
        // \uXXXX CJK + surrogate-pair emoji + unknown escape before non-ASCII char
        let json = r#"{"dsl":"o \u5fae\u4fe1; ct \uD83D\uDE00\中; c 确认"}"#;
        let out = extract_completed_dsl_statements(json);
        assert_eq!(out, vec!["DSL:o 微信", "DSL:ct 😀\\中", "DSL:c 确认"]);

        // Truncated \uXX at SSE chunk boundary does not emit partial broken statement
        let trunc = r#"{"dsl":"o 微信; ct \u5f"#;
        assert_eq!(extract_completed_dsl_statements(trunc), vec!["DSL:o 微信"]);

        // 200KB payload must run in O(N) (< 100ms even in debug mode)
        let mut big = String::with_capacity(210_000);
        big.push_str(r#"{"dsl":""#);
        for _ in 0..10_000 {
            big.push_str("c 测试按钮; ");
        }
        big.push_str(r#""}"#);
        let started = std::time::Instant::now();
        let stmts = extract_completed_dsl_statements(&big);
        assert_eq!(stmts.len(), 10_000);
        assert!(
            started.elapsed().as_millis() < 500,
            "DSL parser took too long: {:?}",
            started.elapsed()
        );
    }
}
