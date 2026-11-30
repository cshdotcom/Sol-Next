// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! Sol-Next Rust v3.10 Ultra-Compact UI Tree Pruner (`ui_pruner`):
//! Strips non-interactive layout containers (LinearLayout/FrameLayout/ViewGroup/etc.),
//! removes invisible/password/zero-area nodes, deduplicates spatial clusters, and maps
//! verbose Android resource-ids to short numeric indices `[1]`, `[2]`, `[3]`...
//! Cuts LLM input token volume by ~65-75% to drastically reduce TTFT.

use std::collections::HashSet;
use std::time::Instant;

const NOISE_CONTAINERS: &[&str] = &[
    "linearlayout",
    "framelayout",
    "relativelayout",
    "constraintlayout",
    "coordinatorlayout",
    "viewgroup",
    "view",
    "cardview",
    "materialcardview",
    "toolbar",
    "appbarlayout",
    "collapsingtoolbarlayout",
    "drawerlayout",
    "nestedscrollview",
    "scrollview",
    "horizontalscrollview",
    "recyclerview",
    "listview",
    "gridview",
    "viewpager",
    "viewpager2",
    "fragmentcontainerview",
    "actionbaroverlaylayout",
    "decorview",
    "contentframelayout",
    "fitwindowslinearlayout",
    "space",
];

fn is_noise_container(class_name: &str) -> bool {
    let simple = class_name
        .rsplit('.')
        .next()
        .unwrap_or(class_name)
        .trim()
        .to_ascii_lowercase();
    NOISE_CONTAINERS.contains(&simple.as_str())
}

fn sanitize_field(s: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(s.len().min(max_chars * 3));
    let mut count = 0usize;
    let mut prev_ws = true;
    for ch in s.chars() {
        if ch == '|' || ch == '\n' || ch == '\r' || ch == '\t' {
            if !prev_ws && !out.is_empty() {
                out.push(' ');
                prev_ws = true;
                count += 1;
            }
        } else if ch.is_whitespace() {
            if !prev_ws && !out.is_empty() {
                out.push(' ');
                prev_ws = true;
                count += 1;
            }
        } else {
            out.push(ch);
            prev_ws = false;
            count += 1;
        }
        if count >= max_chars {
            break;
        }
    }
    while out.ends_with(' ') {
        out.pop();
    }
    out
}

/// Prunes raw Accessibility node TSV records into an ultra-compact numeric-indexed format.
///
/// Input line format (tab-separated, 12 fields):
///   `class \t text \t desc \t hint \t resId \t clickable \t editable \t checkable \t checked \t scrollable \t selected \t visible \t password \t cx \t cy \t area`
///
/// Output format:
///   Line 1: `META\traw_nodes\tkept_nodes\traw_chars\tcompact_chars\tsaved_pct\telapsed_us`
///   Lines 2..N: `idx\ttag\tlabel\tres_id\tcx\tcy\tsel`
///   where `tag` is compact: `I` (Input), `S1`/`S0` (Switch ON/OFF), `C` (Click), `R` (Scroll), `T` (Text).
pub fn prune_ui_nodes_tsv(raw_tsv: &str, max_nodes: usize) -> String {
    let started = Instant::now();
    let cap = max_nodes.clamp(8, 80);
    let raw_chars = raw_tsv.len();
    let mut raw_nodes = 0usize;
    let mut seen_keys: HashSet<String> = HashSet::with_capacity(cap * 2);
    let mut kept_rows: Vec<(usize, &'static str, String, String, i32, i32, bool)> =
        Vec::with_capacity(cap);

    for line in raw_tsv.lines() {
        if line.is_empty() {
            continue;
        }
        raw_nodes += 1;
        let mut parts = line.split('\t');
        let class_name = parts.next().unwrap_or("");
        let text = parts.next().unwrap_or("").trim();
        let desc = parts.next().unwrap_or("").trim();
        let hint = parts.next().unwrap_or("").trim();
        let raw_id = parts.next().unwrap_or("").trim();
        let clickable = parts.next().unwrap_or("0") == "1";
        let editable = parts.next().unwrap_or("0") == "1";
        let checkable = parts.next().unwrap_or("0") == "1";
        let checked = parts.next().unwrap_or("0") == "1";
        let scrollable = parts.next().unwrap_or("0") == "1";
        let selected = parts.next().unwrap_or("0") == "1";
        let visible = parts.next().unwrap_or("1") == "1";
        let password = parts.next().unwrap_or("0") == "1";
        let cx = parts.next().unwrap_or("-1").parse::<i32>().unwrap_or(-1);
        let cy = parts.next().unwrap_or("-1").parse::<i32>().unwrap_or(-1);
        let area = parts.next().unwrap_or("0").parse::<i32>().unwrap_or(0);

        // Hard drop invisible, password, or zero-area nodes
        if !visible || password || area <= 0 || cx < 0 || cy < 0 {
            continue;
        }

        let short_id = raw_id.rsplit('/').next().unwrap_or(raw_id).trim();
        let label_raw = if !text.is_empty() {
            text
        } else if !desc.is_empty() {
            desc
        } else {
            hint
        };
        let label = sanitize_field(label_raw, 36);
        let interactive = clickable || editable || checkable;

        // Drop pure structural containers that carry neither interactive meaning nor visible text
        if label.is_empty() {
            if !interactive || short_id.is_empty() || is_noise_container(class_name) {
                continue;
            }
        } else if !interactive && !scrollable && is_noise_container(class_name) {
            // Pure container mirroring child text is redundant noise
            continue;
        }

        let tag: &'static str = if editable {
            "I"
        } else if checkable {
            if checked { "S1" } else { "S0" }
        } else if clickable {
            "C"
        } else if scrollable && !label.is_empty() {
            "R"
        } else {
            "T"
        };

        let display = if !label.is_empty() {
            label
        } else {
            sanitize_field(short_id, 28)
        };
        if display.is_empty() {
            continue;
        }

        // Spatial + semantic deduplication (24-unit grid on 0..999 normalized screen)
        let dedup_key = format!(
            "{}|{}|{}|{}",
            tag,
            display.to_lowercase(),
            cx / 24,
            cy / 24
        );
        if !seen_keys.insert(dedup_key) {
            continue;
        }

        let idx = kept_rows.len() + 1;
        kept_rows.push((
            idx,
            tag,
            display,
            sanitize_field(short_id, 28),
            cx.clamp(0, 999),
            cy.clamp(0, 999),
            selected,
        ));
        if kept_rows.len() >= cap {
            break;
        }
    }

    // Measure compact prompt character count (`[1]C"WLAN"@500,240`)
    let mut compact_chars = 0usize;
    let mut body = String::with_capacity(kept_rows.len() * 34);
    for (idx, tag, display, res_id, cx, cy, sel) in &kept_rows {
        let compact_line_len = 8 + display.len() + if *sel { 1 } else { 0 };
        compact_chars += compact_line_len;
        body.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\n",
            idx,
            tag,
            display,
            res_id,
            cx,
            cy,
            if *sel { 1 } else { 0 }
        ));
    }

    let saved_pct = if raw_chars > 0 {
        let saved = raw_chars.saturating_sub(compact_chars);
        ((saved * 100) / raw_chars).min(99)
    } else {
        0
    };
    let elapsed_us = started.elapsed().as_micros().max(1) as u64;

    let mut out = String::with_capacity(body.len() + 64);
    out.push_str(&format!(
        "META\t{}\t{}\t{}\t{}\t{}\t{}\n",
        raw_nodes,
        kept_rows.len(),
        raw_chars,
        compact_chars,
        saved_pct,
        elapsed_us
    ));
    out.push_str(&body);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prunes_containers_invisible_and_passwords_while_indexing_interactive_nodes() {
        let mut raw = String::new();
        // 15 noisy container wrappers
        for i in 0..15 {
            raw.push_str(&format!(
                "android.widget.LinearLayout\t\t\t\tcom.android.settings:id/container_{i}\t0\t0\t0\t0\t0\t0\t1\t0\t500\t300\t10000\n"
            ));
            raw.push_str(&format!(
                "android.widget.FrameLayout\t\t\t\tcom.android.settings:id/frame_{i}\t0\t0\t0\t0\t0\t0\t1\t0\t500\t300\t10000\n"
            ));
        }
        // Invisible & password nodes must be stripped
        raw.push_str("android.widget.EditText\t123456\t\t密码\tcom.app:id/pwd\t1\t1\t0\t0\t0\t0\t1\t1\t500\t400\t5000\n");
        raw.push_str("android.widget.TextView\t隐藏文本\t\t\tcom.app:id/hidden\t1\t0\t0\t0\t0\t0\t0\t0\t500\t400\t5000\n");
        // Real interactive nodes
        raw.push_str("android.widget.TextView\tWLAN\t\t\tcom.android.settings:id/title\t1\t0\t0\t0\t0\t0\t1\t0\t320\t240\t8000\n");
        raw.push_str("android.widget.Switch\t深色主题\t\t\tcom.android.settings:id/switch_widget\t1\t0\t1\t1\t0\t0\t1\t0\t820\t410\t4000\n");
        raw.push_str("android.widget.EditText\t\t\t搜索设置\tcom.android.settings:id/search_box\t1\t1\t0\t0\t0\t0\t1\t0\t500\t120\t9000\n");

        let pruned = prune_ui_nodes_tsv(&raw, 48);
        let lines: Vec<&str> = pruned.lines().collect();
        assert!(lines[0].starts_with("META\t35\t3\t"));
        assert!(lines[1].starts_with("1\tC\tWLAN\ttitle\t320\t240\t0"));
        assert!(lines[2].starts_with("2\tS1\t深色主题\tswitch_widget\t820\t410\t0"));
        assert!(lines[3].starts_with("3\tI\t搜索设置\tsearch_box\t500\t120\t0"));
        assert!(!pruned.contains("123456"));
        assert!(!pruned.contains("隐藏文本"));
        let meta: Vec<&str> = lines[0].split('\t').collect();
        let saved_pct: usize = meta[5].parse().unwrap_or(0);
        assert!(saved_pct >= 70, "expected >=70% compression, got {}%", saved_pct);
    }
}
