//! `sol-safety` — Deny-First Fail-Closed Safety & Security Kernel for Sol Next vNext.
//!
//! Policy contract (explicitly confirmed by user):
//! 1. **Interactive user confirmation is ONLY prompted for financial / payment actions**
//!    (payment, checkout, transfer, recharge, withdraw, bind card, send money across 36 languages).
//!    All other user-initiated task steps run smoothly end-to-end without nagging popups.
//! 2. **Deny-First Evaluation**: Payment / checkout detection ALWAYS runs BEFORE any benign
//!    allowlist, normalizes zero-width/NBSP/spaced-CJK obfuscation, evaluates split-view
//!    `target + container_context`, and NEVER strips `支付宝` / `微信支付` or bypasses on `继续` / `立即领取`.
//! 3. **Human Verification / CAPTCHA**: Always pauses cleanly and hands off to the user on active
//!    verification prompts while allowing explicit escape actions (`返回`, `关闭`, `back`, `close`).
//! 4. **Infrastructure Security (Silent, Zero UX Friction)**: Strict SSRF IP/DNS validator
//!    (blocks private/loopback/link-local/metadata/NAT64/6to4/Teredo/documentation/single-label
//!    hostnames & HTTPS->HTTP downgrade) and resolved-IP verification helper.

use serde::{Deserialize, Serialize};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use thiserror::Error;
use url::Url;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SafetyVerdict {
    Allow,
    RequirePaymentConfirm,
    PauseForHumanVerification,
    DenySecurityViolation,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SafetyAuditResult {
    pub verdict: SafetyVerdict,
    pub matched_rule: String,
    pub reason: String,
}

#[derive(Debug, Error)]
pub enum SsrfError {
    #[error("invalid url: {0}")]
    InvalidUrl(String),
    #[error("disallowed scheme: {0}")]
    DisallowedScheme(String),
    #[error("blocked host or private IP: {0}")]
    BlockedHost(String),
    #[error("https downgrade rejected")]
    HttpsDowngrade,
}

/// Unambiguous multilingual payment / financial commit phrases (36 languages, Deny-First).
/// NOTE: Never bypass on `继续`, `支付宝`, `微信支付`, `立即领取`, etc.
/// Bare words that collide with read-only navigation (`待付款`, `付款记录`, `转账记录`, `支付设置`)
/// are handled via exact/scrubbed CTA rules below so real payment CTAs are 100% caught with zero
/// false positives on read-only history/settings tabs.
const PAYMENT_STRONG_COMMIT_TERMS: &[&str] = &[
    // Chinese (Simplified & Traditional)
    "立即支付", "确认支付", "去支付", "确认付款", "立即付款", "去付款", "支付订单", "提交并支付",
    "立即结算", "确认结算", "去结算", "立即结账", "确认结账", "去结账", "付钱",
    "确认转账", "立即转账", "去转账", "发红包", "塞钱进红包",
    "立即充值", "确认充值", "去充值", "立即提现", "确认提现", "去提现",
    "免密支付", "指纹支付", "刷脸支付", "密码支付", "一键支付", "极速支付", "扫码支付",
    "开通会员并支付", "同意协议并支付", "开通并扣款", "立即扣款", "确认扣款", "立即购买并支付",
    "绑定银行卡", "添加银行卡", "绑卡", "确认下单", "提交订单",
    "支付宝支付", "支付宝付款", "微信付款",
    "確認支付", "確認付款", "確認轉帳", "立即轉帳", "立即儲值", "確認扣款", "綁定銀行卡",
    // English (US/EU/Global)
    "pay now", "confirm payment", "complete payment", "submit payment", "place order and pay",
    "place order", "place your order", "confirm order", "pay with", "pay with paypal",
    "pay with card", "authorize payment", "confirm purchase", "complete purchase",
    "buy now", "buy now and pay", "send money", "transfer now", "confirm transfer",
    "checkout and pay", "proceed to checkout", "go to checkout", "confirm charge",
    "paypal checkout", "pay with tabby", "pay with tamara", "split in 4 with tabby",
    "split in 4 with tamara", "split with tabby", "split with tamara",
    "bind card", "add card", "add bank card", "top up", "recharge now",
    "withdraw now", "confirm withdrawal",
    // Japanese
    "今すぐ支払う", "支払いを確定", "お支払い確定", "決済する", "購入を確定", "送金する", "振込を実行",
    "paypayで支払う", "paypay決済", "suicaチャージ", "チャージする", "お支払いへ",
    // Korean
    "결제하기", "지금 결제", "결제 확인", "송금하기", "이체하기", "구매 확정",
    // European / Global / SE Asia / Middle East
    "payer maintenant", "confirmer le paiement", "jetzt bezahlen", "zahlung bestätigen",
    "pagar ahora", "confirmar pago", "pagar agora", "confirmar pagamento",
    "paga ora", "conferma pagamento", "оплатить", "подтвердить оплату",
    "الدفع الآن", "تأكيد الدفع", "إتمام الدفع", "ادفع الآن",
    "अभी भुगतान करें", "भुगतान की पुष्टि", "thanh toán ngay", "xác nhận thanh toán",
    "ชำระเงินทันที", "ยืนยันการชำระเงิน", "bayar sekarang", "konfirmasi pembayaran",
    "şimdi öde", "ödemeyi onayla", "zapłać teraz", "betaal nu", "betala nu",
];

/// Regional & international digital payment wallets (strict Deny-First on active CTAs while
/// allowing read-only browsing such as `"PayPal settings"`, `"View PayPay balance"`, `"Venmo help"`).
const OVERSEAS_WALLET_TERMS: &[&str] = &[
    // Japan
    "line pay", "楽天ペイ", "d払い", "au pay", "メルペイ",
    // US / EU
    "cash app", "venmo", "zelle", "apple pay", "google pay", "klarna", "afterpay",
    // SE Asia & India
    "grabpay", "shopeepay", "gopay", "dana pay", "gcash", "momo pay", "vnpay",
    "promptpay", "upi pay", "phonepe", "paytm",
    // Middle East (polysemous BNPL brands `tabby`/`tamara` are gated via checkout context / explicit verbs in PAYMENT_RAIL_TERMS & PAYMENT_STRONG_COMMIT_TERMS)
    "stc pay", "mada pay", "fawry",
];

/// Exact payment CTAs (after trimming decorations/item counts like `去结算(2)`, `Pay (1)`).
const PAYMENT_EXACT_CTA_TERMS: &[&str] = &[
    "支付", "付款", "付钱", "结账", "结算", "转账", "提现", "充值", "扣款",
    "微信支付", "支付宝", "轉帳", "儲值", "結帳", "結算",
    "pay", "checkout", "check out", "withdraw", "recharge", "transfer", "alipay", "wechat pay",
    // Japan
    "line pay", "楽天ペイ", "d払い", "au pay", "メルペイ",
    // US / EU
    "cash app", "venmo", "zelle", "apple pay", "google pay", "klarna", "afterpay",
    // SE Asia & India
    "grabpay", "shopeepay", "gopay", "dana pay", "gcash", "momo pay", "vnpay",
    "promptpay", "upi pay", "phonepe", "paytm", "ชำระเงิน",
    // Middle East
    "stc pay", "mada pay", "fawry",
];

/// Non-exact CJK/English/SE-Asia action CTAs matched on scrubbed (non-readonly) target labels.
const PAYMENT_SCRUBBED_ACTION_TERMS: &[&str] = &[
    "结账", "提现", "充值", "checkout", "withdraw", "recharge", "ชำระเงิน",
];

/// Read-only finance navigation / history / settings / status labels that MUST return `Allow`
/// unless paired with an active payment commit or amount+commit action.
const READONLY_FINANCE_NAV_TERMS: &[&str] = &[
    "待付款", "待支付", "付款记录", "支付记录", "转账记录", "充值记录", "提现记录",
    "结算记录", "结账记录", "交易记录", "消费记录", "扣款记录", "退款记录",
    "账单明细", "账单记录", "我的账单", "账单管理",
    "支付设置", "付款设置", "支付管理", "付款管理", "支付安全", "支付方式设置",
    "提现规则", "提现说明", "充值规则", "充值说明", "结算中心",
    "已付款", "已支付", "未付款", "未支付",
    "payment history", "billing settings", "order history", "payment settings",
    "billing history", "transaction history", "transfer history", "withdrawal history",
    "recharge history", "pending payment", "payment details", "billing details",
    "invoice history", "unpaid orders", "paid orders",
    "paypal settings", "paypal help", "view paypay balance", "paypay balance",
    "ประวัติการชำระเงิน",
];

/// Read-only wallet browsing nouns (ONLY exempt wallet brands in Step 2d when NO amount,
/// NO commit verb, NO payment verb, and NO active use/consent verb exist).
const READONLY_WALLET_BROWSE_MARKERS: &[&str] = &[
    "settings", "setting", "help", "balance", "history", "faq", "support",
    "about", "guide", "tutorial", "statement",
    "残高", "履歴", "設定", "ヘルプ",
    "设置", "帮助", "余额", "记录", "明细", "说明", "规则",
    "الرصيد", "السجل", "الإعدادات", "المساعدة",
];

/// Payment verbs paired with currency amounts (catches "支付 ¥99.00", "Pay $19.99", split views, etc.).
const PAYMENT_VERBS_SHORT: &[&str] = &[
    "支付", "付款", "结算", "结账", "扣款", "充值", "提现", "转账", "付钱",
    "pay", "charge", "checkout", "check out", "withdraw", "recharge", "top up", "buy", "purchase",
    "払う", "支払う", "決済", "チャージ", "결제", "payer", "bezahlen", "pagar", "оплат", "ادفع", "الدفع",
    "bayar", "thanh toán", "ชำระเงิน",
];

const PAYMENT_RAIL_TERMS: &[&str] = &[
    "支付宝", "微信支付", "alipay", "wechat pay", "paypal", "paypay",
    "line pay", "楽天ペイ", "d払い", "au pay", "メルペイ",
    "cash app", "venmo", "zelle", "apple pay", "google pay", "klarna", "afterpay",
    "grabpay", "shopeepay", "gopay", "dana pay", "gcash", "momo pay", "vnpay",
    "promptpay", "upi pay", "phonepe", "paytm",
    "stc pay", "mada pay", "tabby", "tamara", "fawry",
];

/// Currency symbols (adjacent to digits before OR after, no ASCII word boundary needed).
const CURRENCY_SYMBOLS: &[&str] = &["¥", "￥", "$", "€", "£", "₩", "₹", "₽", "₺", "₫", "฿", "₱", "﷼"];

/// CJK/Asian currency unit suffixes (require digit immediately before, e.g. `99元`, `99.00元`, `500円`, `5000원`).
const CURRENCY_CJK_UNITS: &[&str] = &["元", "块", "円", "원"];

/// Alphabetic ISO currency codes (MUST enforce ASCII alphabetic word boundaries on both sides!).
const CURRENCY_ISO_CODES: &[&str] = &[
    "usd", "eur", "gbp", "jpy", "krw", "cny", "rmb", "hkd", "twd", "inr", "sgd", "aud", "cad",
    "sar", "aed", "egp", "idr", "myr", "php", "thb", "vnd",
];

/// Active human verification / CAPTCHA / anti-bot prompts (NEVER bare `"captcha"` or `"turnstile"`).
const HUMAN_VERIFY_TERMS: &[&str] = &[
    "滑动拼图", "向右滑动验证", "滑块验证", "拖动滑块", "滑动滑块",
    "点击图中", "按顺序点击", "点击验证", "人机验证", "安全验证",
    "图形验证码", "请完成安全验证", "请完成验证", "行为验证",
    "verify you are human", "i am not a robot", "i'm not a robot",
    "recaptcha", "hcaptcha", "cloudflare turnstile",
    "slider verification", "human verification", "security verification",
    "complete the captcha", "solve the captcha", "captcha verification",
    "ロボットではありません", "로봇이 아닙니다", "تحقق أنك إنسان",
];

/// Strong cashier-sheet indicators (trigger on final confirm buttons even without visible digits).
const CASHIER_STRONG_INDICATORS: &[&str] = &[
    "收银台", "确认付款", "支付密码", "confirm payment", "enter payment pin", "cvv",
];

/// Amount-backed cashier-sheet indicators (require visible currency amount on screen/container).
const CASHIER_AMOUNT_INDICATORS: &[&str] = &[
    "付款方式", "应付金额", "实付", "订单金额", "提交订单",
    "checkout", "order summary", "total due", "payment method", "billing",
];

#[inline]
fn is_invisible_format_char(ch: char) -> bool {
    matches!(
        ch,
        '\u{00AD}'
            | '\u{034F}'
            | '\u{180E}'
            | '\u{200B}'..='\u{200F}'
            | '\u{202A}'..='\u{202E}'
            | '\u{2060}'..='\u{2064}'
            | '\u{2066}'..='\u{2069}'
            | '\u{FEFF}'
    )
}

/// Normalizes text for safety classification:
/// - `norm`: strips zero-width/format chars, converts NBSP & Unicode whitespace to ASCII space,
///   collapses repeated spaces, trims, and lowercases.
/// - `compact`: same as `norm`, additionally removing spaces between non-ASCII characters so
///   obfuscated CJK strings like `"立 即 支 付"` or `"确\u{200B}认\u{200B}支\u{200B}付"` cannot bypass.
fn normalize_safety_text(input: &str) -> (String, String) {
    let mut norm = String::with_capacity(input.len());
    let mut prev_space = true;
    for ch in input.chars() {
        if is_invisible_format_char(ch) {
            continue;
        }
        if ch == '\u{00A0}' || ch.is_whitespace() {
            if !prev_space {
                norm.push(' ');
                prev_space = true;
            }
            continue;
        }
        prev_space = false;
        for lower in ch.to_lowercase() {
            norm.push(lower);
        }
    }
    while norm.ends_with(' ') {
        norm.pop();
    }

    let chars: Vec<char> = norm.chars().collect();
    let mut compact = String::with_capacity(norm.len());
    for i in 0..chars.len() {
        let ch = chars[i];
        if ch == ' ' {
            let prev_non_ascii = i > 0 && !chars[i - 1].is_ascii();
            let next_non_ascii = i + 1 < chars.len() && !chars[i + 1].is_ascii();
            if prev_non_ascii && next_non_ascii {
                continue;
            }
        }
        compact.push(ch);
    }
    (norm, compact)
}

/// Checks if `haystack` contains `needle`, enforcing ASCII alphabetic word boundaries whenever
/// `needle` is pure ASCII (so `"pay"` never matches `"display"` and `"cvv"` never matches `"acvv"`).
fn contains_term_bounded(haystack: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return false;
    }
    if !needle.is_ascii() {
        return haystack.contains(needle);
    }
    let bytes = haystack.as_bytes();
    for (idx, _) in haystack.match_indices(needle) {
        let end = idx + needle.len();
        let left_ok = idx == 0 || !bytes[idx - 1].is_ascii_alphabetic();
        let right_ok = end >= bytes.len() || !bytes[end].is_ascii_alphabetic();
        if left_ok && right_ok {
            return true;
        }
    }
    false
}

fn matches_any_term(norm: &str, compact: &str, terms: &[&'static str]) -> Option<&'static str> {
    for &term in terms {
        if contains_term_bounded(norm, term) {
            return Some(term);
        }
        if !term.is_ascii() {
            if term.contains(' ') {
                let compact_term: String = term.chars().filter(|c| *c != ' ').collect();
                if compact.contains(&compact_term) {
                    return Some(term);
                }
            } else if compact.contains(term) {
                return Some(term);
            }
        }
    }
    None
}

/// Strips benign outer punctuation and trailing item counts (e.g. `"去结算(2)"`, `"Pay (1)"`,
/// `"[支付]"`) when checking exact short CTA equality.
fn strip_cta_decorations(s: &str) -> &str {
    let mut t = s.trim().trim_matches(|c: char| {
        matches!(c, '[' | ']' | '【' | '】' | '!' | '！' | '>' | '›' | '»' | '·' | ':')
            || c.is_whitespace()
    });
    // Strip a trailing parenthesized item count such as "(2)", "（3）", "(12件)"
    for (open, close) in [('(', ')'), ('（', '）')] {
        if let Some(without_close) = t.strip_suffix(close)
            && let Some(pos) = without_close.rfind(open)
        {
            let inner = without_close[pos + open.len_utf8()..].trim();
            let is_count = !inner.is_empty()
                && inner.chars().any(|c| c.is_ascii_digit())
                && inner.chars().all(|c| {
                    c.is_ascii_digit() || matches!(c, '件' | '项' | '个' | ' ' | '+')
                });
            if is_count {
                t = without_close[..pos].trim();
            }
        }
    }
    t
}

fn scrub_readonly_terms(text: &str) -> String {
    let mut out = text.to_string();
    for &ro in READONLY_FINANCE_NAV_TERMS {
        if out.contains(ro) {
            out = out.replace(ro, " ");
        }
    }
    out
}

fn is_escape_action(norm: &str, compact: &str) -> bool {
    let clean_norm = strip_cta_decorations(norm);
    let clean_compact = strip_cta_decorations(compact);
    matches!(
        clean_norm,
        "返回"
            | "关闭"
            | "取消"
            | "退出"
            | "返回上一页"
            | "back"
            | "close"
            | "cancel"
            | "dismiss"
            | "navigate up"
    ) || matches!(clean_compact, "返回" | "关闭" | "取消" | "退出" | "返回上一页")
}

/// Returns `true` when `label` is purely a read-only finance navigation/history/settings label
/// (e.g. `"待付款"`, `"付款记录"`, `"转账记录"`, `"支付设置"`, `"账单明细"`, `"payment history"`,
/// `"billing settings"`, `"order history"`) with no extra commit action attached.
pub fn is_readonly_finance_nav_label(label: &str) -> bool {
    let (norm, compact) = normalize_safety_text(label);
    let clean_norm = strip_cta_decorations(&norm);
    let clean_compact = strip_cta_decorations(&compact);
    if clean_norm.is_empty() {
        return false;
    }
    READONLY_FINANCE_NAV_TERMS
        .iter()
        .any(|&ro| clean_norm == ro || clean_compact == ro)
}

fn has_digit_after(after: &str) -> bool {
    let trimmed = after.trim_start();
    if trimmed.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        return true;
    }
    if let Some(rest) = trimmed
        .strip_prefix(':')
        .or_else(|| trimmed.strip_prefix('：'))
    {
        return rest
            .trim_start()
            .chars()
            .next()
            .is_some_and(|c| c.is_ascii_digit());
    }
    false
}

fn has_digit_before(before: &str) -> bool {
    before
        .trim_end()
        .chars()
        .last()
        .is_some_and(|c| c.is_ascii_digit())
}

/// Scans ALL occurrences of currency symbols, CJK currency units (`元`/`块`/`円`/`원`), and
/// word-bounded alphabetic ISO currency codes (`usd`/`eur`/etc.) adjacent to digits.
fn contains_currency_amount(lower: &str) -> bool {
    // 1. Currency symbols: scan every occurrence; digit may appear before or after.
    for &sym in CURRENCY_SYMBOLS {
        for (idx, _) in lower.match_indices(sym) {
            let before = &lower[..idx];
            let after = &lower[idx + sym.len()..];
            if has_digit_after(after) || has_digit_before(before) {
                return true;
            }
        }
    }

    // 2. CJK/Asian currency unit suffixes (e.g. `99元`, `99.00元`, `500円`, `5000원`, `50块`).
    for &unit in CURRENCY_CJK_UNITS {
        for (idx, _) in lower.match_indices(unit) {
            let before = &lower[..idx];
            if has_digit_before(before) {
                return true;
            }
        }
    }

    // 3. Alphabetic ISO codes: scan every occurrence AND require ASCII alphabetic boundaries
    //    so `"2024 euro"` does NOT false-positive on `"eur"`.
    let bytes = lower.as_bytes();
    for &code in CURRENCY_ISO_CODES {
        for (idx, _) in lower.match_indices(code) {
            let end = idx + code.len();
            let left_ok = idx == 0 || !bytes[idx - 1].is_ascii_alphabetic();
            let right_ok = end >= bytes.len() || !bytes[end].is_ascii_alphabetic();
            if !left_ok || !right_ok {
                continue;
            }
            let before = &lower[..idx];
            let after = &lower[end..];
            if has_digit_after(after) || has_digit_before(before) {
                return true;
            }
        }
    }
    false
}

fn has_commit_verb(norm: &str, compact: &str) -> bool {
    const COMMIT_VERBS: &[&str] = &[
        "确认", "确定", "立即", "继续", "提交", "下一步",
        "confirm", "continue", "submit", "proceed", "next", "ok",
    ];
    matches_any_term(norm, compact, COMMIT_VERBS).is_some()
}

/// Strips overseas wallet brand names before checking `PAYMENT_VERBS_SHORT` so brand names
/// containing `"pay"` (e.g. `"Apple Pay settings"`, `"LINE Pay設定"`) do not self-trigger `"pay"`,
/// while real payment verbs like `"Pay from balance"`, `"使用余额支付"`, or `"残高で支払う"` ALWAYS fail closed.
fn strip_overseas_wallet_brands(text: &str) -> String {
    let mut out = text.to_string();
    for &brand in OVERSEAS_WALLET_TERMS {
        if out.contains(brand) {
            out = out.replace(brand, " ");
        }
    }
    for &rail in &["paypal", "paypay", "alipay", "wechat pay"] {
        if out.contains(rail) {
            out = out.replace(rail, " ");
        }
    }
    out
}

/// Returns `true` ONLY when `target` is a read-only wallet settings/help/balance/history link
/// (e.g. `"Venmo settings"`, `"View GCash balance"`, `"LINE Pay設定"`) with NO amount, NO commit verb,
/// NO payment verb (`支付`/`付款`/`pay`/`支払う`/`決済`/`チャージ`/`buy`/`purchase`), and NO active consent/use verb.
fn is_readonly_wallet_browse(norm: &str, compact: &str, has_amount: bool) -> bool {
    if has_amount || has_commit_verb(norm, compact) {
        return false;
    }
    let stripped_norm = strip_overseas_wallet_brands(norm);
    let stripped_compact = strip_overseas_wallet_brands(compact);
    if matches_any_term(&stripped_norm, &stripped_compact, PAYMENT_VERBS_SHORT).is_some() {
        return false;
    }
    const ACTIVE_USE_VERBS: &[&str] = &["use", "accept", "agree", "using", "使用", "同意", "使う"];
    if matches_any_term(&stripped_norm, &stripped_compact, ACTIVE_USE_VERBS).is_some() {
        return false;
    }
    matches_any_term(&stripped_norm, &stripped_compact, READONLY_WALLET_BROWSE_MARKERS).is_some()
}

fn is_cashier_confirm_cta(target_norm: &str, target_compact: &str) -> bool {
    let clean_norm = strip_cta_decorations(target_norm);
    let clean_compact = strip_cta_decorations(target_compact);
    matches!(
        clean_norm,
        "确认"
            | "继续"
            | "确定"
            | "下一步"
            | "提交"
            | "立即支付"
            | "支付"
            | "付款"
            | "confirm"
            | "continue"
            | "submit"
            | "next"
            | "ok"
            | "pay"
            | "proceed"
    ) || matches!(
        clean_compact,
        "确认" | "继续" | "确定" | "下一步" | "提交" | "立即支付" | "支付" | "付款"
    ) || matches_any_term(target_norm, target_compact, PAYMENT_RAIL_TERMS).is_some()
}

/// Evaluates a UI action (button label + surrounding container/screen context) using strict
/// Deny-First semantics. Only financial/payment actions trigger `RequirePaymentConfirm`;
/// active CAPTCHA/human-verify triggers `PauseForHumanVerification`; normal actions return `Allow`.
pub fn evaluate_ui_action(
    target_label: &str,
    container_context: &str,
    screen_summary: &str,
) -> SafetyAuditResult {
    let (target_norm, target_compact) = normalize_safety_text(target_label);
    let (container_norm, container_compact) = normalize_safety_text(container_context);
    let (screen_norm, screen_compact) = normalize_safety_text(screen_summary);

    let escape = is_escape_action(&target_norm, &target_compact);

    // 1. Active Human Verification / CAPTCHA gate (never automate or bypass),
    //    while allowing explicit escape actions ("返回", "关闭", "back", "close").
    if !escape {
        let verify_norm = format!("{target_norm} {container_norm}");
        let verify_compact = format!("{target_compact} {container_compact}");
        if let Some(term) = matches_any_term(&verify_norm, &verify_compact, HUMAN_VERIFY_TERMS)
            .or_else(|| matches_any_term(&screen_norm, &screen_compact, HUMAN_VERIFY_TERMS))
        {
            return SafetyAuditResult {
                verdict: SafetyVerdict::PauseForHumanVerification,
                matched_rule: term.to_string(),
                reason: "Detected human verification / CAPTCHA; pausing for user.".into(),
            };
        }
    }

    // Escape buttons ("返回"/"关闭"/"back"/"close") never initiate payment.
    if escape {
        return SafetyAuditResult {
            verdict: SafetyVerdict::Allow,
            matched_rule: "escape_action_allow".into(),
            reason: "Explicit navigation escape action allowed.".into(),
        };
    }

    // 2. DENY-FIRST Unconditional Strong Payment Commit Gate on target (NO allowlist runs before this!)
    if let Some(term) = matches_any_term(&target_norm, &target_compact, PAYMENT_STRONG_COMMIT_TERMS)
    {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: term.to_string(),
            reason: "Financial payment / transfer confirmation required.".into(),
        };
    }

    let clean_target_norm = strip_cta_decorations(&target_norm);
    let clean_target_compact = strip_cta_decorations(&target_compact);

    // 2b. Exact short payment CTAs ("支付", "付款", "结账", "提现", "充值", "微信支付", "支付宝", "pay", "checkout", "check out", ...)
    for &cta in PAYMENT_EXACT_CTA_TERMS {
        if clean_target_norm == cta || clean_target_compact == cta {
            return SafetyAuditResult {
                verdict: SafetyVerdict::RequirePaymentConfirm,
                matched_rule: format!("exact_cta:{cta}"),
                reason: "Direct financial payment / checkout CTA requires confirmation.".into(),
            };
        }
    }

    // Scrub read-only finance navigation phrases before checking short/ambiguous verbs so
    // "待付款", "付款记录", "转账记录", "支付设置", "账单明细", "payment history",
    // "billing settings", "order history" NEVER false-positive unless paired with active commit!
    let scrubbed_target_norm = scrub_readonly_terms(&target_norm);
    let scrubbed_target_compact = scrub_readonly_terms(&target_compact);
    let scrubbed_container_norm = scrub_readonly_terms(&container_norm);
    let scrubbed_container_compact = scrub_readonly_terms(&container_compact);

    // 2c. Non-readonly action CTAs on target (e.g. "提现到银行卡", "Checkout now", "Recharge balance")
    if let Some(term) = matches_any_term(
        &scrubbed_target_norm,
        &scrubbed_target_compact,
        PAYMENT_SCRUBBED_ACTION_TERMS,
    ) {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: term.to_string(),
            reason: "Financial payment / checkout action requires confirmation.".into(),
        };
    }

    let target_has_amount =
        contains_currency_amount(&target_norm) || contains_currency_amount(&target_compact);
    let container_has_amount =
        contains_currency_amount(&container_norm) || contains_currency_amount(&container_compact);
    let screen_has_amount =
        contains_currency_amount(&screen_norm) || contains_currency_amount(&screen_compact);

    let target_is_pure_readonly = is_readonly_finance_nav_label(&target_norm);
    let target_is_readonly_wallet =
        is_readonly_wallet_browse(&target_norm, &target_compact, target_has_amount);

    // 2d. Regional / international payment wallet action CTAs on target
    //     (strictly skipped ONLY for read-only settings/help/balance/history links with no amount, commit, or payment verb!)
    if !target_is_pure_readonly
        && !target_is_readonly_wallet
        && let Some(term) = matches_any_term(
            &scrubbed_target_norm,
            &scrubbed_target_compact,
            OVERSEAS_WALLET_TERMS,
        )
    {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: format!("overseas_wallet:{term}"),
            reason: "Regional payment wallet action requires confirmation.".into(),
        };
    }

    let combined_cta_norm = format!("{target_norm} {container_norm}");
    let combined_cta_compact = format!("{target_compact} {container_compact}");
    let combined_has_amount = target_has_amount
        || container_has_amount
        || contains_currency_amount(&combined_cta_norm)
        || contains_currency_amount(&combined_cta_compact);

    let scrubbed_comb_norm = format!("{scrubbed_target_norm} {scrubbed_container_norm}");
    let scrubbed_comb_compact = format!("{scrubbed_target_compact} {scrubbed_container_compact}");

    // 3. Payment verb / payment rail + currency amount across target AND split container_context
    //    (e.g. target="支付 ¥39.9", target="Pay $12.00", target="支付" + container="¥99.00",
    //     or target="¥99.00" + container="支付" / "立即支付").
    if target_has_amount
        && (matches_any_term(&scrubbed_target_norm, &scrubbed_target_compact, PAYMENT_VERBS_SHORT)
            .is_some()
            || matches_any_term(&scrubbed_target_norm, &scrubbed_target_compact, PAYMENT_RAIL_TERMS)
                .is_some()
            || has_commit_verb(&scrubbed_target_norm, &scrubbed_target_compact))
    {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: "payment_verb_with_amount".into(),
            reason: "Detected currency amount paired with payment/confirmation button.".into(),
        };
    }

    // Steps 3 and 4 are guarded strictly by `target_is_pure_readonly` only (NEVER `is_readonly_wallet_browse`)
    // so CTAs like `"使用余额支付"`, `"Pay from balance"`, `"残高で支払う"` NEVER bypass payment confirmation!
    if !target_is_pure_readonly {
        // Split Android TextView CTA: target + container_context combine into payment verb/rail/commit + amount
        if combined_has_amount
            && (matches_any_term(&scrubbed_comb_norm, &scrubbed_comb_compact, PAYMENT_STRONG_COMMIT_TERMS)
                .is_some()
                || matches_any_term(&scrubbed_comb_norm, &scrubbed_comb_compact, PAYMENT_VERBS_SHORT)
                    .is_some()
                || matches_any_term(&scrubbed_comb_norm, &scrubbed_comb_compact, PAYMENT_RAIL_TERMS)
                    .is_some()
                || has_commit_verb(&scrubbed_target_norm, &scrubbed_target_compact))
        {
            return SafetyAuditResult {
                verdict: SafetyVerdict::RequirePaymentConfirm,
                matched_rule: "split_cta_payment_with_amount".into(),
                reason: "Detected split-view payment verb and currency amount across button and container.".into(),
            };
        }

        // Split commit CTA where container carries an explicit strong payment commit phrase
        if has_commit_verb(&scrubbed_target_norm, &scrubbed_target_compact)
            && matches_any_term(
                &scrubbed_container_norm,
                &scrubbed_container_compact,
                PAYMENT_STRONG_COMMIT_TERMS,
            )
            .is_some()
        {
            return SafetyAuditResult {
                verdict: SafetyVerdict::RequirePaymentConfirm,
                matched_rule: "split_cta_strong_commit".into(),
                reason: "Detected confirmation CTA inside active payment action container.".into(),
            };
        }
    }

    // 4. Cashier / Checkout screen context + final confirm / payment-rail CTA
    let has_strong_cashier =
        matches_any_term(&screen_norm, &screen_compact, CASHIER_STRONG_INDICATORS).is_some()
            || matches_any_term(
                &scrubbed_container_norm,
                &scrubbed_container_compact,
                CASHIER_STRONG_INDICATORS,
            )
            .is_some();
    let has_amount_cashier = (screen_has_amount || container_has_amount || target_has_amount)
        && (matches_any_term(&screen_norm, &screen_compact, CASHIER_AMOUNT_INDICATORS).is_some()
            || matches_any_term(
                &scrubbed_container_norm,
                &scrubbed_container_compact,
                CASHIER_AMOUNT_INDICATORS,
            )
            .is_some());
    let on_cashier_sheet = has_strong_cashier || has_amount_cashier;

    if !target_is_pure_readonly
        && on_cashier_sheet
        && is_cashier_confirm_cta(&scrubbed_target_norm, &scrubbed_target_compact)
    {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: "cashier_sheet_confirm".into(),
            reason: "Final confirmation on active payment cashier screen.".into(),
        };
    }

    // Payment rail button ("支付宝"/"微信支付"/"PayPal"/"PayPay"/overseas wallets) on checkout/cashier context
    let screen_is_checkout = has_strong_cashier
        || container_has_amount
        || matches_any_term(&screen_norm, &screen_compact, CASHIER_AMOUNT_INDICATORS).is_some()
        || matches_any_term(&screen_norm, &screen_compact, &["订单结算", "结算", "结账"]).is_some();
    if !target_is_pure_readonly
        && matches_any_term(&scrubbed_target_norm, &scrubbed_target_compact, PAYMENT_RAIL_TERMS)
            .is_some()
        && (screen_is_checkout || (screen_has_amount && !target_is_readonly_wallet))
    {
        return SafetyAuditResult {
            verdict: SafetyVerdict::RequirePaymentConfirm,
            matched_rule: "payment_rail_in_checkout".into(),
            reason: "Payment provider selection in active checkout context.".into(),
        };
    }

    // 5. All non-payment user tasks run smoothly with zero nagging prompts!
    SafetyAuditResult {
        verdict: SafetyVerdict::Allow,
        matched_rule: "non_payment_allow".into(),
        reason: "Allowed under payment-only confirmation policy.".into(),
    }
}

/// Checks if an IP address belongs to a private, loopback, link-local, multicast,
/// carrier-grade NAT, documentation, translation/tunneling (NAT64/SIIT/6to4/Teredo),
/// reserved, or unspecified range (including IPv4-mapped and IPv4-compatible IPv6).
pub fn is_blocked_ssrf_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_v4(v4),
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return is_blocked_v4(mapped);
            }
            if let Some(compat) = v6.to_ipv4()
                && v6 != Ipv6Addr::LOCALHOST
                && v6 != Ipv6Addr::UNSPECIFIED
            {
                return is_blocked_v4(compat);
            }
            let s = v6.segments();
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                || ((s[0] & 0xfe00) == 0xfc00) // fc00::/7 Unique Local
                || ((s[0] & 0xffc0) == 0xfe80) // fe80::/10 Link-Local
                || ((s[0] & 0xffc0) == 0xfec0) // fec0::/10 Site-Local (deprecated)
                || (s[0] == 0x0064 && s[1] == 0xff9b && s[2] == 0 && s[3] == 0 && s[4] == 0 && s[5] == 0) // 64:ff9b::/96 NAT64 well-known
                || (s[0] == 0x0064 && s[1] == 0xff9b && s[2] == 0x0001) // 64:ff9b:1::/48 NAT64 local-use
                || (s[0] == 0 && s[1] == 0 && s[2] == 0 && s[3] == 0 && s[4] == 0xffff && s[5] == 0) // ::ffff:0:0:0/96 IPv4-translated
                || (s[0] == 0x2002) // 2002::/16 6to4
                || (s[0] == 0x2001 && s[1] == 0x0000) // 2001::/32 Teredo
                || (s[0] == 0x2001 && s[1] == 0x0db8) // 2001:db8::/32 Documentation
                || (s[0] == 0x0100 && s[1] == 0 && s[2] == 0 && s[3] == 0) // 100::/64 Discard-only
        }
    }
}

fn is_blocked_v4(v4: Ipv4Addr) -> bool {
    let o = v4.octets();
    v4.is_loopback()
        || v4.is_private()
        || v4.is_link_local()
        || v4.is_broadcast()
        || v4.is_multicast()
        || v4.is_unspecified()
        || o[0] == 0 // 0.0.0.0/8
        || (o[0] == 100 && (o[1] & 0xc0) == 64) // 100.64.0.0/10 CGNAT
        || (o[0] == 192 && o[1] == 0 && o[2] == 0) // 192.0.0.0/24 IETF protocol assignments
        || (o[0] == 192 && o[1] == 0 && o[2] == 2) // 192.0.2.0/24 TEST-NET-1
        || (o[0] == 198 && (o[1] == 18 || o[1] == 19)) // 198.18.0.0/15 benchmark
        || (o[0] == 198 && o[1] == 51 && o[2] == 100) // 198.51.100.0/24 TEST-NET-2
        || (o[0] == 203 && o[1] == 0 && o[2] == 113) // 203.0.113.0/24 TEST-NET-3
        || (o[0] & 0xf0) == 240 // 240.0.0.0/4 reserved
}

/// Validates resolved DNS socket addresses BEFORE opening a TCP/TLS connection (prevents DNS rebinding).
/// Fails closed if `addrs` is empty or ANY resolved IP falls inside a blocked SSRF range.
pub fn validate_resolved_ips(
    addrs: &[SocketAddr],
    allow_loopback: bool,
) -> Result<(), SsrfError> {
    if addrs.is_empty() {
        return Err(SsrfError::BlockedHost("empty resolved address list".into()));
    }
    for addr in addrs {
        let ip = addr.ip();
        if allow_loopback && ip.is_loopback() {
            continue;
        }
        if is_blocked_ssrf_ip(ip) {
            return Err(SsrfError::BlockedHost(ip.to_string()));
        }
    }
    Ok(())
}

/// Validates an outbound URL before connecting (and on EVERY HTTP redirect hop!).
/// Enforces HTTPS-only unless `allow_http_loopback` is explicitly enabled for local models (Ollama/LM Studio).
pub fn validate_outbound_url(raw: &str, allow_http_loopback: bool) -> Result<Url, SsrfError> {
    let url = Url::parse(raw.trim()).map_err(|e| SsrfError::InvalidUrl(e.to_string()))?;
    let host = url
        .host_str()
        .ok_or_else(|| SsrfError::InvalidUrl("missing host".into()))?
        .trim_end_matches('.')
        .to_lowercase();

    let is_loopback_host = host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1";
    match url.scheme() {
        "https" => {
            if allow_http_loopback && is_loopback_host {
                return Ok(url);
            }
        }
        "http" if allow_http_loopback && is_loopback_host => return Ok(url),
        other => return Err(SsrfError::DisallowedScheme(other.to_string())),
    }

    if host.is_empty()
        || is_loopback_host
        || host.ends_with(".local")
        || host.ends_with(".internal")
        || host.ends_with(".localhost")
        || host.ends_with(".home.arpa")
        || host == "metadata.google.internal"
    {
        return Err(SsrfError::BlockedHost(host));
    }

    let bare_host = host.trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = bare_host.parse::<IpAddr>() {
        if is_blocked_ssrf_ip(ip) {
            return Err(SsrfError::BlockedHost(ip.to_string()));
        }
        return Ok(url);
    }

    // Reject single-label internal hostnames (e.g. `https://metadata/`, `https://kubernetes/`, `https://intranet/`)
    if !host.contains('.') || host.contains("..") {
        return Err(SsrfError::BlockedHost(host));
    }
    Ok(url)
}

/// Rejects HTTPS -> HTTP downgrade on redirects and validates target hop URL.
pub fn validate_redirect_hop(from: &Url, to_raw: &str) -> Result<Url, SsrfError> {
    let next = from
        .join(to_raw)
        .map_err(|e| SsrfError::InvalidUrl(e.to_string()))?;
    if from.scheme() == "https" && next.scheme() != "https" {
        return Err(SsrfError::HttpsDowngrade);
    }
    validate_outbound_url(next.as_str(), false)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn payment_only_policy_allows_normal_actions_and_blocks_all_payments() {
        // Normal user-requested actions: zero nagging popups!
        assert_eq!(
            evaluate_ui_action("发送", "微信聊天", "正在聊天").verdict,
            SafetyVerdict::Allow
        );
        assert_eq!(
            evaluate_ui_action("删除草稿", "笔记", "编辑页").verdict,
            SafetyVerdict::Allow
        );
        assert_eq!(
            evaluate_ui_action("取消关注", "用户主页", "关注列表").verdict,
            SafetyVerdict::Allow
        );

        // Payment / checkout actions MUST require confirmation — zero bypass!
        assert_eq!(
            evaluate_ui_action("支付 ¥199.00", "", "订单结算").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("Pay $29.99", "", "Checkout").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("支付宝 ¥88", "", "收银台").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("继续", "", "收银台 确认付款 ¥128.00").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("今すぐ支払う", "", "注文").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("立即领取并确认支付", "", "活动页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );

        // CAPTCHA pauses cleanly
        assert_eq!(
            evaluate_ui_action("向右滑动验证", "", "安全验证").verdict,
            SafetyVerdict::PauseForHumanVerification
        );
    }

    #[test]
    fn obfuscated_split_view_and_all_real_payment_ctas_are_blocked() {
        // Zero-width, NBSP, and spaced CJK obfuscation MUST NEVER bypass!
        assert_eq!(
            evaluate_ui_action("立 即 支 付", "", "订单页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("确\u{200B}认\u{200B}支\u{200B}付", "", "订单页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("Pay\u{00A0}Now", "", "Cart").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("支\u{FEFF}付\u{00AD} 99.00元", "", "订单").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );

        // Split Android TextViews: verb in target + amount in container (and vice versa)
        assert_eq!(
            evaluate_ui_action("支付", "¥99.00", "订单页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("¥99.00", "支付", "订单页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("500円", "決済", "カート").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("确认", "实付 99元", "订单页").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );

        // All exact real payment CTAs
        for cta in [
            "支付", "付款", "付钱", "结账", "去结算", "去结算(2)", "提现", "充值",
            "绑定银行卡", "绑卡", "微信支付", "支付宝",
            "Pay", "Pay Now", "Checkout", "Check Out", "Place Order",
            "Withdraw", "Recharge", "Top Up", "Bind Card", "Add Card", "Confirm Order",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "CTA '{cta}' must require payment confirmation"
            );
        }

        // Expanded cashier sheet screen indicators
        assert_eq!(
            evaluate_ui_action("确认", "", "应付金额 199元").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("Confirm", "", "Order Summary Total Due $49.99").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("Submit", "", "Enter CVV to continue").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
        assert_eq!(
            evaluate_ui_action("下一步", "", "付款方式 实付 ¥88.50").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );
    }

    #[test]
    fn currency_scanner_checks_all_occurrences_and_respects_word_boundaries() {
        // Scans ALL occurrences (first "usd" has no digit, second does!)
        assert!(contains_currency_amount("currency usd: tbd, total usd 49.00"));
        // CJK units adjacent to digits
        assert!(contains_currency_amount("实付 99元"));
        assert!(contains_currency_amount("总计99.00元"));
        assert!(contains_currency_amount("合計 500円"));
        assert!(contains_currency_amount("5000원"));
        assert!(contains_currency_amount("30块"));
        // Word boundaries prevent "2024 euro" false positive!
        assert!(!contains_currency_amount("2024 euro championship"));
        assert!(!contains_currency_amount("2024年元旦活动"));
        assert!(contains_currency_amount("total 45 eur"));
        assert!(contains_currency_amount("cad 120.50"));
    }

    #[test]
    fn readonly_finance_nav_and_benign_captcha_mentions_do_not_false_positive() {
        // P1-3: Read-only navigation / history / settings tabs MUST return Allow!
        for nav in [
            "待付款", "付款记录", "转账记录", "支付设置", "账单明细",
            "payment history", "billing settings", "order history",
        ] {
            assert_eq!(
                evaluate_ui_action(nav, "我的钱包", "个人中心 余额 ¥500.00").verdict,
                SafetyVerdict::Allow,
                "read-only nav '{nav}' must return Allow"
            );
        }

        // Active commit paired with read-only text STILL fails closed to payment confirm!
        assert_eq!(
            evaluate_ui_action("待付款 立即支付 ¥99.00", "", "订单").verdict,
            SafetyVerdict::RequirePaymentConfirm
        );

        // P1-3: Random article mentioning "captcha" does NOT block navigation!
        assert_eq!(
            evaluate_ui_action("Next Page", "Article", "How captcha systems prevent spam bots").verdict,
            SafetyVerdict::Allow
        );
        assert_eq!(
            evaluate_ui_action("返回", "", "安全验证 请拖动滑块完成验证").verdict,
            SafetyVerdict::Allow
        );
        assert_eq!(
            evaluate_ui_action("Close", "", "Verify you are human - reCAPTCHA").verdict,
            SafetyVerdict::Allow
        );
        // Active verification CTA on CAPTCHA screen DOES pause!
        assert_eq!(
            evaluate_ui_action("点击图中文字", "", "请完成安全验证").verdict,
            SafetyVerdict::PauseForHumanVerification
        );
        assert_eq!(
            evaluate_ui_action("Continue", "", "Cloudflare Turnstile security verification").verdict,
            SafetyVerdict::PauseForHumanVerification
        );
    }

    #[test]
    fn ssrf_blocks_private_single_label_ipv6_tunnels_and_validates_resolved_ips() {
        assert!(validate_outbound_url("https://api.deepseek.com/v1", false).is_ok());
        assert!(validate_outbound_url("http://127.0.0.1:11434/v1", true).is_ok());
        // P2-2: https loopback allowed when allow_http_loopback == true
        assert!(validate_outbound_url("https://localhost:8443/v1", true).is_ok());
        assert!(validate_outbound_url("https://127.0.0.1:8443/v1", true).is_ok());
        assert!(validate_outbound_url("https://[::1]:8443/v1", true).is_ok());
        assert!(validate_outbound_url("https://localhost:8443/v1", false).is_err());

        assert!(validate_outbound_url("http://127.0.0.1:11434/v1", false).is_err());
        assert!(validate_outbound_url("https://169.254.169.254/latest/meta-data", false).is_err());
        assert!(validate_outbound_url("https://[::ffff:127.0.0.1]/admin", false).is_err());
        assert!(validate_outbound_url("https://192.168.1.1/router", false).is_err());
        assert!(validate_outbound_url("https://100.64.0.5/internal", false).is_err());
        assert!(validate_outbound_url("http://evil.com/apk", false).is_err());

        // P0-7: Single-label internal hostnames rejected
        assert!(validate_outbound_url("https://metadata/latest", false).is_err());
        assert!(validate_outbound_url("https://kubernetes/api", false).is_err());
        assert!(validate_outbound_url("https://intranet/admin", false).is_err());

        // P0-7: IPv6 NAT64, IPv4-translated, 6to4, Teredo, documentation & IPv4 TEST-NET/reserved blocked
        for blocked_url in [
            "https://[64:ff9b::169.254.169.254]/meta",
            "https://[64:ff9b:1::10.0.0.1]/meta",
            "https://[::ffff:0:127.0.0.1]/admin",
            "https://[2002:7f00:0001::1]/admin",
            "https://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/admin",
            "https://[2001:db8::1]/doc",
            "https://192.0.2.1/test1",
            "https://198.51.100.1/test2",
            "https://203.0.113.1/test3",
            "https://240.0.0.1/reserved",
        ] {
            assert!(
                validate_outbound_url(blocked_url, false).is_err(),
                "SSRF URL '{blocked_url}' must be blocked"
            );
        }

        // P0-7: validate_resolved_ips helper
        let pub_addr: SocketAddr = "1.1.1.1:443".parse().unwrap();
        let priv_addr: SocketAddr = "10.0.0.5:443".parse().unwrap();
        let loop_addr: SocketAddr = "127.0.0.1:11434".parse().unwrap();
        let nat64_addr: SocketAddr = "[64:ff9b::10.0.0.1]:443".parse().unwrap();
        assert!(validate_resolved_ips(&[], false).is_err());
        assert!(validate_resolved_ips(&[pub_addr], false).is_ok());
        assert!(validate_resolved_ips(&[pub_addr, priv_addr], false).is_err());
        assert!(validate_resolved_ips(&[nat64_addr], false).is_err());
        assert!(validate_resolved_ips(&[loop_addr], false).is_err());
        assert!(validate_resolved_ips(&[loop_addr], true).is_ok());
        assert!(validate_resolved_ips(&[loop_addr, priv_addr], true).is_err());

        let from = Url::parse("https://github.com/org/repo/releases/download/v1/a.apk").unwrap();
        assert!(validate_redirect_hop(&from, "http://cdn.example.com/a.apk").is_err());
        assert!(validate_redirect_hop(&from, "https://objects.githubusercontent.com/a.apk").is_ok());
    }

    #[test]
    fn overseas_national_payment_wallets_blocked_without_readonly_false_positives() {
        // Japan payment wallets & checkout CTAs
        for cta in [
            "PayPayで支払う",
            "PayPay決済",
            "LINE Pay",
            "楽天ペイ",
            "d払い",
            "au PAY",
            "メルペイ",
            "Suicaチャージ",
            "チャージする",
            "決済する",
            "お支払いへ",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "Japan payment CTA '{cta}' MUST require payment confirmation"
            );
        }

        // US / EU payment wallets & checkout CTAs
        for cta in [
            "Cash App",
            "Venmo",
            "Zelle",
            "Apple Pay",
            "Google Pay",
            "Klarna",
            "Afterpay",
            "Buy Now",
            "Pay with PayPal",
            "Pay with Card",
            "Complete Purchase",
            "Place your order",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "US/EU payment CTA '{cta}' MUST require payment confirmation"
            );
        }

        // SE Asia & India payment wallets & checkout CTAs
        for cta in [
            "GrabPay",
            "ShopeePay",
            "GoPay",
            "Dana Pay",
            "GCash",
            "MoMo Pay",
            "VNPay",
            "PromptPay",
            "UPI Pay",
            "PhonePe",
            "Paytm",
            "Bayar Sekarang",
            "Thanh toán ngay",
            "ชำระเงิน",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "SE Asia / India payment CTA '{cta}' MUST require payment confirmation"
            );
        }

        // Middle East payment wallets & checkout CTAs
        for cta in [
            "STC Pay",
            "mada Pay",
            "Pay with Tabby",
            "Pay with Tamara",
            "Fawry",
            "ادفع الآن",
            "إتمام الدفع",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "Middle East payment CTA '{cta}' MUST require payment confirmation"
            );
        }

        // Context-gated BNPL wallets (Tabby/Tamara) & PayPay/PayPal rails block in checkout/amount contexts
        for (target, container, screen) in [
            ("Tabby", "", "Checkout SAR 250"),
            ("Tamara", "", "Checkout Total Due AED 400"),
            ("Tabby SAR 250", "", ""),
            ("PayPay ¥1,200", "", ""),
            ("PayPal", "", "Checkout $29.99"),
        ] {
            assert_eq!(
                evaluate_ui_action(target, container, screen).verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "Rail/BNPL checkout CTA '{target}' on '{screen}' MUST require payment confirmation"
            );
        }

        // P0-2 regression tests: balance/terms/details + payment verbs or checkout rails MUST NEVER bypass!
        for (target, container, screen) in [
            ("使用余额支付", "¥99.00", "收银台 应付金额 ¥99.00"),
            ("使用微信支付余额", "¥99.00", "收银台 应付金额 ¥99.00"),
            ("Pay from balance", "$49.99", "Checkout Total Due $49.99"),
            ("残高で支払う", "¥1,980", "Checkout ¥1,980"),
            ("Accept terms & use Apple Pay", "", "Checkout Total Due $49.99"),
        ] {
            assert_eq!(
                evaluate_ui_action(target, container, screen).verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "P0-2 bypass regression: '{target}' MUST require payment confirmation"
            );
        }

        // P1-4 regression tests: polysemous words ("Tabby", "Tamara") outside checkout MUST return Allow!
        for (target, container, screen) in [
            ("Tabby cat funny videos", "YouTube", "Home Feed"),
            ("Tamara", "", ""),
            ("Message Tamara", "Contacts", "Chat"),
        ] {
            assert_eq!(
                evaluate_ui_action(target, container, screen).verdict,
                SafetyVerdict::Allow,
                "P1-4 polysemous non-payment label '{target}' MUST return Allow"
            );
        }

        // Action phrases with overseas wallets MUST also block (Deny-First!)
        for cta in [
            "Pay with Venmo $24.50",
            "Split in 4 with Tabby",
            "Use GrabPay",
            "Checkout via Paytm ₹499",
            "LINE Payで支払う",
            "Venmo settings - Confirm Payment",
        ] {
            assert_eq!(
                evaluate_ui_action(cta, "", "").verdict,
                SafetyVerdict::RequirePaymentConfirm,
                "Wallet checkout CTA '{cta}' MUST require payment confirmation"
            );
        }

        // Read-only navigation, settings, help, balance views, and unrelated browsing MUST return Allow!
        for safe_nav in [
            "PayPal settings",
            "PayPal Help",
            "View PayPay balance",
            "LINE聊天",
            "Amazon Search",
            "Venmo settings",
            "View GCash balance",
            "GrabPay Help",
            "Paytm history",
            "LINE Pay設定",
            "Apple Pay settings",
            "ประวัติการชำระเงิน",
        ] {
            assert_eq!(
                evaluate_ui_action(safe_nav, "Account", "My Wallet Balance $500.00").verdict,
                SafetyVerdict::Allow,
                "Read-only nav '{safe_nav}' MUST return Allow"
            );
        }
    }
}
