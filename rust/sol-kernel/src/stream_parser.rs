// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! Sol-Next Rust v3.10 Streaming SSE Incremental Action Extractor (`stream_parser`):
//! Parses growing partial `os_batch_actions` JSON arguments chunk-by-chunk as tokens arrive,
//! emitting each complete atomic action object `{ ... }` the instant its closing brace arrives
//! so the background virtual display executes Step 1 while DeepSeek is still streaming Steps 2..N.

/// Extracts all complete, balanced top-level JSON objects inside `"steps": [ ... ]`
/// from a partial (possibly truncated) JSON arguments string.
///
/// Returns complete JSON step objects separated by `\n`.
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
                            let trimmed = slice.trim();
                            if trimmed.contains("\"tool\"") {
                                out.push(trimmed.to_string());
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
                current.push(ch);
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
}
