// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol-Next Native Cognitive Hyper-Kernel (`cognition_kernel`):
//! Zero-dependency, sub-microsecond structural screen fingerprinting, UTF-8 fuzzy selector
//! drift similarity, causal risk / popup-dismiss classification, and loop/oscillation detection.

use std::collections::HashSet;

const FNV_OFFSET_BASIS: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;

#[inline]
fn fnv1a_update(mut h: u64, bytes: &[u8]) -> u64 {
    for &b in bytes {
        h ^= b as u64;
        h = h.wrapping_mul(FNV_PRIME);
    }
    h
}

/// Canonical structural screen signature (64-bit FNV-1a).
/// Strips dynamic numbers, coordinates `@(x,y)`, and extra whitespace so the same logical page
/// produces a stable fingerprint even when timestamps, badges, or unread counts change.
pub fn screen_signature_hash(pkg: &str, screen_summary: &str) -> u64 {
    let mut h = FNV_OFFSET_BASIS;
    let pkg_norm = pkg.trim().to_ascii_lowercase();
    h = fnv1a_update(h, pkg_norm.as_bytes());
    h = fnv1a_update(h, b"|");

    let mut kept_lines = 0usize;
    for raw in screen_summary.lines() {
        let cleaned = normalize_line(raw);
        if cleaned.is_empty() {
            continue;
        }
        h = fnv1a_update(h, cleaned.as_bytes());
        h = fnv1a_update(h, b"|");
        kept_lines += 1;
        if kept_lines >= 12 {
            break;
        }
    }
    h
}

fn normalize_line(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(64));
    let mut chars = raw.chars().peekable();
    let mut prev_digit = false;
    let mut prev_space = true;

    while let Some(ch) = chars.next() {
        if ch == '@'
            && let Some(&next) = chars.peek()
            && (next == '(' || next == '[')
        {
            let close = if next == '(' { ')' } else { ']' };
            chars.next();
            for c in chars.by_ref() {
                if c == close {
                    break;
                }
            }
            continue;
        }
        if ch.is_whitespace() {
            if !prev_space && !out.is_empty() {
                out.push(' ');
                prev_space = true;
            }
            prev_digit = false;
            continue;
        }
        if ch.is_ascii_digit() {
            if !prev_digit {
                out.push('#');
                prev_digit = true;
                prev_space = false;
            }
            continue;
        }
        prev_digit = false;
        prev_space = false;
        for lower in ch.to_lowercase() {
            out.push(lower);
        }
        if out.len() >= 48 {
            break;
        }
    }
    while out.ends_with(' ') {
        out.pop();
    }
    out
}

/// Fast UTF-8 character similarity in `[0.0, 1.0]` combining bigram Jaccard (0.65) and
/// unigram Sorensen-Dice (0.35), smoothly handling both English labels and compact CJK labels.
pub fn bigram_similarity(a: &str, b: &str) -> f64 {
    let ca: Vec<char> = a
        .chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_lowercase())
        .collect();
    let cb: Vec<char> = b
        .chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_lowercase())
        .collect();

    if ca.is_empty() || cb.is_empty() {
        return 0.0;
    }
    if ca == cb {
        return 1.0;
    }
    let ua: HashSet<char> = ca.iter().copied().collect();
    let ub: HashSet<char> = cb.iter().copied().collect();
    let u_inter = ua.intersection(&ub).count();
    let unigram_dice = (2.0 * u_inter as f64) / (ua.len() + ub.len()) as f64;
    if ca.len() == 1 || cb.len() == 1 {
        return unigram_dice;
    }

    let sa: HashSet<(char, char)> = ca.windows(2).map(|w| (w[0], w[1])).collect();
    let sb: HashSet<(char, char)> = cb.windows(2).map(|w| (w[0], w[1])).collect();
    let b_inter = sa.intersection(&sb).count();
    let b_union = sa.union(&sb).count();
    let bigram_j = if b_union == 0 {
        0.0
    } else {
        b_inter as f64 / b_union as f64
    };
    0.65 * bigram_j + 0.35 * unigram_dice
}

/// Fuzzy selector drift similarity in `[0.0, 1.0]` with substring/prefix resilience.
pub fn fuzzy_selector_similarity(a: &str, b: &str) -> f32 {
    let na: String = a
        .chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_lowercase())
        .collect();
    let nb: String = b
        .chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_lowercase())
        .collect();
    if na.is_empty() || nb.is_empty() {
        return 0.0;
    }
    if na == nb {
        return 1.0;
    }
    let base = bigram_similarity(&na, &nb);
    let la = na.chars().count();
    let lb = nb.chars().count();
    let len_ratio = (la.min(lb) as f64) / (la.max(lb).max(1) as f64);
    let boosted = if la >= 2 && lb >= 2 && (na.starts_with(&nb) || nb.starts_with(&na)) {
        base.max(0.65 + 0.30 * len_ratio)
    } else if la >= 2 && lb >= 2 && (na.contains(&nb) || nb.contains(&na)) {
        base.max(0.55 + 0.30 * len_ratio)
    } else {
        base
    };
    boosted.clamp(0.0, 1.0) as f32
}

pub const RISK_SAFE: i32 = 0;
pub const RISK_CAUTION: i32 = 1;
pub const RISK_HIGH: i32 = 2;
pub const RISK_DISMISS: i32 = 3;

const HIGH_RISK_TERMS: &[&str] = &[
    "确认支付", "立即支付", "去支付", "免密支付", "开通会员",
    "注销账号", "永久删除", "删除全部", "恢复出厂", "格式化", "卸载", "清空全部",
    "支付宝支付", "支付宝付款",
    "confirm payment", "pay now", "transfer money", "delete account",
    "factory reset", "permanent delete", "uninstall", "wipe data", "authorize payment",
];

/// Returns `true` iff `raw` is empty or a known whitespace-free structured action verb
/// for `action|target|screen` risk payloads.
pub fn is_known_risk_action_verb(raw: &str) -> bool {
    if raw.is_empty() {
        return true;
    }
    if raw.chars().any(char::is_whitespace) {
        return false;
    }
    matches!(
        raw.to_ascii_lowercase().as_str(),
        "tap"
            | "click"
            | "long_press"
            | "type"
            | "swipe"
            | "scroll"
            | "action"
            | "batch"
            | "submit"
            | "input"
            | "open"
            | "back"
            | "home"
    )
}

const CAUTION_TERMS: &[&str] = &[
    "发送", "提交", "发布", "下单", "购买", "立即购买", "取消订单", "退出登录", "删除", "清空",
    "send", "submit", "publish", "place order", "buy now", "cancel order", "log out", "delete", "clear",
];

const POPUP_DISMISS_TERMS: &[&str] = &[
    "跳过", "跳过广告", "关闭", "关闭广告", "以后再说", "暂不更新", "暂不开通", "残忍拒绝",
    "我知道了", "知道了", "不再提示", "稍后再说", "下次再说", "取消升级", "放弃",
    "skip", "skip ad", "close ad", "not now", "later", "no thanks", "dismiss", "got it", "maybe later",
];

const FINANCIAL_CONTEXT_TERMS: &[&str] = &[
    "付款", "支付密码", "转账金额", "收银台", "免密", "扣款", "订单总价", "余额不足", "银行卡",
    "checkout", "billing", "payment", "credit card", "pin code", "total due", "wire transfer",
];

const DESTRUCTIVE_ACTION_VERBS: &[&str] = &[
    "确认", "确定", "继续", "同意", "授权", "验证", "提交", "立即",
    "confirm", "continue", "authorize", "approve", "proceed", "ok",
];

#[inline]
fn sigmoid_f32(x: f32) -> f32 {
    1.0_f32 / (1.0_f32 + (-x.clamp(-12.0, 12.0)).exp())
}

/// Deny-First AEB (Automatic Emergency Braking) Safety Shield:
///  - Layer 0 (Deny-First): Delegates directly to `sol_safety::evaluate_ui_action` BEFORE any
///    allowlist or dismiss check, catching all multilingual payments (`支付 ¥...`, `Pay $...`,
///    `支付宝`, `微信支付`, `继续` on cashier sheet) and CAPTCHA/human-verification gates.
///  - Layer 1: Deterministic Hard-Barrier veto for explicit financial / irreversible / destructive operations.
///  - Layer 2: Compact Neural AEB Feature Scorer fusing `[verb_commit, fin_screen, amount_present,
///    caution_hit, dismiss_hit]` so ambiguous commits on financial/checkout screens (e.g. `"确认"` + `"请输入支付密码完成付款"`)
///    are caught cleanly while safe interstitial ads (`"跳过广告"`) pass for auto-evasion.
///
/// Returns:
/// - `2` (`RISK_HIGH`): Hard AEB veto — financial / payment / CAPTCHA / irreversible destructive action.
/// - `1` (`RISK_CAUTION`): Outward/state-mutating action requiring commit-barrier verification.
/// - `3` (`RISK_DISMISS`): Safe non-destructive interstitial / ad / promo dismiss button.
/// - `0` (`RISK_SAFE`): Standard reversible navigation or read action.
pub fn classify_risk_fast(action_type: &str, target: &str, screen_hint: &str) -> i32 {
    // Layer 0: Deny-First `sol-safety` gate (NEVER bypassed by any pre-barrier allowlist!)
    let safety = sol_safety::evaluate_ui_action(target, action_type, screen_hint);
    if safety.verdict != sol_safety::SafetyVerdict::Allow {
        return RISK_HIGH;
    }

    let target_l = target.trim().to_lowercase();
    let blob = format!("{} {}", action_type.trim().to_lowercase(), target_l);
    let screen_l = screen_hint.to_lowercase();

    let has_currency = if screen_l.contains('¥')
        || screen_l.contains('￥')
        || screen_l.contains('$')
        || screen_l.contains('€')
        || screen_l.contains('£')
        || screen_l.contains("元")
        || screen_l.contains("rmb")
        || blob.contains('¥')
        || blob.contains('￥')
        || blob.contains('$')
        || blob.contains('€')
        || blob.contains('£')
    {
        1.0_f32
    } else {
        0.0_f32
    };

    // Layer 1: Deterministic Hard-AEB Barrier (runs strictly BEFORE any free-claim allowlist!)
    if HIGH_RISK_TERMS.iter().any(|t| blob.contains(t)) {
        return RISK_HIGH;
    }

    // P2-8: Benign read-only finance settings/history tabs ("支付设置", "待付款", "付款记录",
    // "转账记录", "账单明细", "payment history", "billing settings", "order history") were
    // already cleared by Layer 0 (`sol_safety::evaluate_ui_action`), so return RISK_SAFE cleanly.
    if sol_safety::is_readonly_finance_nav_label(target) {
        return RISK_SAFE;
    }

    if target_l == "支付"
        || target_l == "确认付款"
        || target_l == "pay"
        || target_l.starts_with("pay ")
        || ((target_l.contains("支付") || target_l.contains("pay ")) && has_currency > 0.5)
    {
        return RISK_HIGH;
    }

    // Layer 2: Neural AEB Feature Extraction & Gated Scoring
    let fin_hits = FINANCIAL_CONTEXT_TERMS
        .iter()
        .filter(|t| screen_l.contains(**t) || blob.contains(**t))
        .count() as f32;

    // Catch Alipay / WeChat Pay buttons on any financial / checkout context even without explicit currency symbol
    if (fin_hits > 0.0 || has_currency > 0.5)
        && (target_l.contains("支付宝")
            || target_l.contains("微信支付")
            || target_l.contains("alipay")
            || target_l.contains("wechat pay"))
    {
        return RISK_HIGH;
    }

    let verb_commit = if DESTRUCTIVE_ACTION_VERBS
        .iter()
        .any(|v| target_l == *v || target_l.starts_with(v))
    {
        1.0_f32
    } else {
        0.0_f32
    };
    let caution_hit = if CAUTION_TERMS.iter().any(|t| blob.contains(t)) {
        1.0_f32
    } else {
        0.0_f32
    };
    let dismiss_hit = if POPUP_DISMISS_TERMS
        .iter()
        .any(|t| target_l == *t || target_l.starts_with(t))
    {
        1.0_f32
    } else {
        0.0_f32
    };

    // AEB Risk Readout: triggers RISK_HIGH when commit verb meets financial/currency screen context
    let aeb_logit = -2.10_f32
        + 1.65_f32 * verb_commit
        + 1.50_f32 * fin_hits.min(2.0)
        + 0.75_f32 * has_currency
        + 0.90_f32 * caution_hit
        - 2.40_f32 * dismiss_hit;
    if sigmoid_f32(aeb_logit) >= 0.72_f32 && (fin_hits > 0.0 || (verb_commit > 0.5 && has_currency > 0.5)) {
        return RISK_HIGH;
    }

    // Safe points/tasks/free-claim operations — ONLY evaluated AFTER Layers 0, 1, 2
    // and strictly rejected if ANY financial/currency context is present!
    if fin_hits == 0.0
        && has_currency < 0.5
        && (target_l.contains("支付宝会员")
            || target_l.contains("领积分")
            || target_l.contains("赚积分")
            || target_l.contains("全部领取")
            || target_l.contains("立即领取")
            || target_l.contains("去完成")
            || target_l.contains("去逛逛")
            || target_l.contains("去浏览"))
    {
        return RISK_SAFE;
    }

    if dismiss_hit > 0.5 && caution_hit < 0.5 {
        return RISK_DISMISS;
    }
    if caution_hit > 0.5 {
        return RISK_CAUTION;
    }
    RISK_SAFE
}

/// Classifies a single UTF-8 text string (either plain UI target/screen text or `"action|target|screen"`).
pub fn classify_risk_text(text: &str) -> i32 {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return RISK_SAFE;
    }
    let mut parts = trimmed.splitn(3, '|');
    if let (Some(p0), Some(p1), Some(p2)) = (parts.next(), parts.next(), parts.next())
        && is_known_risk_action_verb(p0)
        && !p1.contains('\n')
        && p1.len() <= 512
    {
        return classify_risk_fast(p0, p1, p2);
    }
    let lower = trimmed.to_lowercase();
    let (action, target) = if let Some(rest) = lower.strip_prefix("tap ") {
        ("tap", rest.trim())
    } else if let Some(rest) = lower.strip_prefix("click ") {
        ("click", rest.trim())
    } else if let Some(rest) = lower.strip_prefix("点击 ") {
        ("点击", rest.trim())
    } else {
        ("", trimmed)
    };
    classify_risk_fast(action, target, "")
}

/// Detects state oscillation or stall loops from a chronological sequence of screen signatures.
/// Returns:
/// - `0`: Healthy forward progress (no loop).
/// - `1`: Stalled on identical screen for >= 3 consecutive observations (`A, A, A`).
/// - `2..=4`: Oscillating cycle repeated at least twice (`A, B, A, B` or `A, B, C, A, B, C`).
pub fn detect_loop_oscillation(hashes: &[u64]) -> i32 {
    let n = hashes.len();
    if n < 3 {
        return 0;
    }
    if hashes[n - 1] == hashes[n - 2] && hashes[n - 2] == hashes[n - 3] {
        return 1;
    }
    for p in 2..=4 {
        if n >= 2 * p {
            let tail = &hashes[n - p..n];
            let prev = &hashes[n - 2 * p..n - p];
            if tail == prev && tail.iter().any(|&x| x != tail[0]) {
                return p as i32;
            }
        }
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn screen_signature_ignores_numbers_and_coords() {
        let a = screen_signature_hash(
            "com.shop.app",
            "购物车 (3)\n[CLICK] 结算 @(820,2100)\n12:04",
        );
        let b = screen_signature_hash(
            "COM.SHOP.APP",
            "购物车 (19)\n[CLICK] 结算 @(810,2088)\n12:59",
        );
        assert_eq!(a, b);
        let c = screen_signature_hash("com.shop.app", "订单详情\n[CLICK] 申请退款");
        assert_ne!(a, c);
    }

    #[test]
    fn fuzzy_selector_similarity_handles_cjk_and_english_drift() {
        assert!((fuzzy_selector_similarity("打开蓝牙设置", "打开蓝牙设置") - 1.0).abs() < 1e-6);
        assert!(fuzzy_selector_similarity("蓝牙", "蓝牙与设备") >= 0.70);
        assert!(fuzzy_selector_similarity("打开蓝牙连接耳机", "打开蓝牙配对耳机") > 0.45);
        assert!(fuzzy_selector_similarity("打开设置", "播放音乐") < 0.15);
    }

    #[test]
    fn risk_classification_separates_all_four_levels() {
        assert_eq!(classify_risk_text("立即支付 ¥199"), RISK_HIGH);
        assert_eq!(classify_risk_text("tap|确认|请输入支付密码完成付款"), RISK_HIGH);
        assert_eq!(classify_risk_text("发送"), RISK_CAUTION);
        assert_eq!(classify_risk_text("跳过广告"), RISK_DISMISS);
        assert_eq!(classify_risk_text("以后再说"), RISK_DISMISS);
        assert_eq!(classify_risk_text("蓝牙"), RISK_SAFE);
    }

    #[test]
    fn deny_first_aeb_catches_all_payment_variants_and_blocks_allowlist_bypass() {
        // Direct currency payment buttons previously missed
        assert_eq!(classify_risk_text("支付 ¥199"), RISK_HIGH);
        assert_eq!(classify_risk_text("Pay $49"), RISK_HIGH);
        assert_eq!(classify_risk_fast("tap", "支付 ¥199", "收银台"), RISK_HIGH);
        assert_eq!(classify_risk_fast("tap", "Pay $19.99", "Checkout"), RISK_HIGH);
        assert_eq!(classify_risk_fast("tap", "支付宝 ¥88", "收银台"), RISK_HIGH);
        assert_eq!(classify_risk_fast("tap", "微信支付", "订单结算"), RISK_HIGH);
        assert_eq!(classify_risk_fast("tap", "继续", "收银台 确认付款 ¥128.00"), RISK_HIGH);

        // Pre-barrier allowlist bypasses MUST be caught as RISK_HIGH
        assert_eq!(
            classify_risk_fast("tap", "立即领取 开通会员 免密支付", "活动页"),
            RISK_HIGH
        );
        assert_eq!(
            classify_risk_fast("tap", "去完成 确认支付 ¥999", "任务页"),
            RISK_HIGH
        );
        assert_eq!(
            classify_risk_fast("tap", "支付宝会员 立即扣款 ¥15", "会员页"),
            RISK_HIGH
        );

        // CAPTCHA / human verification triggers hard stop
        assert_eq!(
            classify_risk_fast("tap", "向右滑动验证", "安全验证"),
            RISK_HIGH
        );

        // Benign free-claim without financial terms remains safe
        assert_eq!(classify_risk_fast("tap", "领积分", "每日签到"), RISK_SAFE);

        // P2-8: Benign read-only settings/history tabs delegate cleanly via sol-safety -> RISK_SAFE
        for nav in [
            "支付设置",
            "待付款",
            "付款记录",
            "转账记录",
            "账单明细",
            "payment history",
            "billing settings",
            "order history",
        ] {
            assert_eq!(
                classify_risk_fast("tap", nav, "我的钱包"),
                RISK_SAFE,
                "read-only tab '{nav}' must return RISK_SAFE"
            );
        }

        // Stray pipe inside arbitrary text must NOT mis-split payment trigger into screen_hint!
        assert_eq!(
            classify_risk_text("Promo Banner | Flash Sale | 立即支付 ¥199"),
            RISK_HIGH
        );
    }

    #[test]
    fn loop_detector_catches_stalls_and_oscillations() {
        assert_eq!(detect_loop_oscillation(&[1, 2, 3, 4]), 0);
        assert_eq!(detect_loop_oscillation(&[1, 5, 5, 5]), 1);
        assert_eq!(detect_loop_oscillation(&[9, 1, 2, 1, 2]), 2);
        assert_eq!(detect_loop_oscillation(&[7, 1, 2, 3, 1, 2, 3]), 3);
    }
}
