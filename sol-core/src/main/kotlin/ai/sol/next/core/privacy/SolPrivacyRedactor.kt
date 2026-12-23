/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.privacy

import java.util.concurrent.atomic.AtomicLong

/**
 * On-Device Zero-Config Privacy Firewall (Android Private Compute Core inspired).
 *
 * Runs strictly locally in `< 0.1ms` BEFORE any screen dump or prompt is sent to ANY cloud LLM
 * (DeepSeek, OpenAI, Claude, Gemini, Qwen, GLM, Kimi, OpenRouter, custom BYOK):
 *  - Masks 18-digit Chinese national ID numbers (with province + calendar month/day validation, plain or grouped)
 *  - Masks 15–19 digit payment/bank card numbers (IIN + Luhn checksum verified, plus explicit card-label catches)
 *  - Masks SMS / dynamic OTP verification codes (both label-before-code and code-before-label)
 *  - Masks API secrets / Bearer / Basic tokens / JWTs / PEM private keys (`sk-...`, `AIza...`, `AKIA...`, `ghp_...`, `eyJ...`)
 *  - Masks explicit password / CVV / PIN field values
 *  - Optional strict mode (`redactPhones = true` / `redactStrict`) also masks mobile phone numbers
 *
 * Never corrupts normal prices (`¥1399.50`, `$599`), dates/times (`2026-11-28 14:30`), coordinates `(690,545)`,
 * or user-specified phone numbers in default agent execution mode.
 */
object SolPrivacyRedactor {

    private val totalRedacted = AtomicLong(0L)

    fun totalRedactedCount(): Long = totalRedacted.get()

    fun resetCounterForTest() {
        totalRedacted.set(0L)
    }

    // Valid PRC provincial prefixes (GB/T 2260)
    private val VALID_PROVINCE_PREFIXES = setOf(
        11, 12, 13, 14, 15, 21, 22, 23, 31, 32, 33, 34, 35, 36, 37,
        41, 42, 43, 44, 45, 46, 50, 51, 52, 53, 54, 61, 62, 63, 64, 65,
        71, 81, 82, 83,
    )

    // 18-digit PRC Resident ID (contiguous or grouped as 6-8-4 with spaces/hyphens)
    private val CN_ID_REGEX = Regex(
        """(?<!\d)([1-8]\d{5}[ -]?(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])[ -]?\d{3}[\dXx])(?!\d)""",
    )

    // 15-19 digit bank/credit card numbers (contiguous or grouped with single space/hyphen)
    private val BANK_CARD_REGEX = Regex("""(?<![\d.])((?:\d[ -]?){14,18}\d)(?![\d.])""")

    // Explicitly labeled bank card numbers (catches even 1-digit mistyped card numbers)
    private val EXPLICIT_BANK_CARD_REGEX = Regex(
        """((?:银行卡号?|储蓄卡号?|信用卡号?|借记卡号?|卡号)\s*[:：=]?\s*)([3-6](?:[ -]?\d){14,18})(?!\d)""",
    )

    // SMS / App OTP & verification codes (label before 4-8 digit code)
    private val OTP_AFTER_LABEL_REGEX = Regex(
        """((?:短信|登录|动态|支付|安全|手机|邮箱)?(?:验证码|校验码|动态码|动态口令|确认码|verification\s*code|security\s*code|passcode|otp(?:\s*code)?)\s*(?:为|是|:|：|=|is)?\s*[「『【\["']?)(\d{4,8})(?!\d)""",
        RegexOption.IGNORE_CASE,
    )

    // Chinese SMS style where the 4-8 digit OTP appears right before "是您的验证码"
    private val OTP_BEFORE_LABEL_REGEX = Regex(
        """(?<!\d)(\d{4,8})(\s*(?:为|是)(?:您|你)?的?[^\n，,。；;]{0,8}(?:验证码|校验码|动态码|动态口令))""",
    )

    // PEM private key blocks
    private val PEM_KEY_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )

    // High-entropy cloud/API keys, tokens, and JWTs (works cleanly next to CJK characters too!)
    private val API_KEY_REGEX = Regex(
        """(?<![A-Za-z0-9_-])(sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{28,}|AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{24,}|gho_[A-Za-z0-9]{24,}|github_pat_[A-Za-z0-9_]{30,}|glpat-[A-Za-z0-9_-]{20,}|xox[baprs]-[A-Za-z0-9-]{16,}|gsk_[A-Za-z0-9]{20,}|hf_[A-Za-z0-9]{20,}|pplx-[A-Za-z0-9]{20,}|[pr]k_live_[A-Za-z0-9]{16,}|eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,})(?![A-Za-z0-9_-])""",
    )

    // `Authorization: Bearer <token>` / `Basic <base64>` pasted from docs, curl commands or screens
    private val AUTH_HEADER_REGEX = Regex("""(?i)(\b(?:Bearer|Basic)\s+)([A-Za-z0-9._~+/=-]{12,})""")

    // Quoted credential field values in JSON / YAML / JS objects (`"password": "secret"`, `'api_key': 'xyz'`)
    private val QUOTED_SECRET_FIELD_REGEX = Regex(
        """((?:[\u4e00-\u9fa5]{0,4}(?:密码|密钥|口令)(?:\s*/\s*(?:密码|密钥|口令))?|api[_\-\s]?key|access[_\-\s]?key|secret[_\-\s]?key|auth[_\-\s]?token|access[_\-\s]?token|refresh[_\-\s]?token|password|passwd|passcode|secret|token|cvv|cvc|pin码|pin)["']?\s*[:：=]\s*)(["'])([^"'\n]{3,128})\2""",
        RegexOption.IGNORE_CASE,
    )

    // Unquoted explicit credential label followed by secret value (密码/密钥, 密钥, password, token, secret, api_key, CVV, PIN)
    private val SECRET_FIELD_REGEX = Regex(
        """((?:[\u4e00-\u9fa5]{0,4}(?:密码|密钥|口令)(?:\s*/\s*(?:密码|密钥|口令))?|api[_\-\s]?key|access[_\-\s]?key|secret[_\-\s]?key|auth[_\-\s]?token|access[_\-\s]?token|refresh[_\-\s]?token|password|passwd|passcode|secret|token|cvv|cvc|pin码|pin)\s*[:：=]\s*)([^\s,，;；"'\n}\]]{3,128})""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_SECRET_LITERAL_VALUES = setOf("null", "true", "false", "none", "undefined", "redacted")

    // PRC mobile phone number (used in strict/export/log redaction mode so default agent dialing stays intact)
    private val CN_MOBILE_REGEX = Regex("""(?<![\d.])((?:\+?86[- ]?)?1[3-9]\d)[- ]?\d{4}[- ]?(\d{4})(?![\d.])""")

    fun redact(text: String): String = redact(text, redactPhones = false)

    /** Strict PII redaction mode that also masks phone numbers (ideal for telemetry, exports, and logs). */
    fun redactStrict(text: String): String = redact(text, redactPhones = true)

    fun redact(text: String, redactPhones: Boolean): String {
        if (isPlainShortText(text)) return text
        return applyRules(text, redactPhones)
    }

    // Revisit these exclusions whenever adding a rule. OTPs and all numeric IDs
    // need at least four digits. Even the shortest supported token/header exceeds
    // 14 characters. Credential fields require a separator (:, ： or =).
    // Restrict the alphabet so Unicode digits, controls and punctuation always
    // receive the full checks. Count digits even when separated by spaces.
    private fun isPlainShortText(text: String): Boolean {
        if (text.length > 14) return false
        var digits = 0
        for (c in text) when (c) {
            in '0'..'9' -> if (++digits >= 4) return false
            in 'a'..'z', in 'A'..'Z', in '\u4e00'..'\u9fff', ' ' -> Unit
            else -> return false
        }
        return true
    }

    internal fun applyRules(text: String, redactPhones: Boolean): String {
        var hits = 0
        var out = PEM_KEY_REGEX.replace(text) {
            hits++
            "[私钥已本机脱敏]"
        }
        out = CN_ID_REGEX.replace(out) { m ->
            if (isPlausibleCnId(m.value)) {
                hits++
                "[身份证号已本机脱敏]"
            } else {
                m.value
            }
        }
        out = EXPLICIT_BANK_CARD_REGEX.replace(out) { m ->
            val digits = m.groupValues[2].filter(Char::isDigit)
            if (digits.length in 15..19 && !digits.all { it == digits[0] }) {
                hits++
                "${m.groupValues[1]}[银行卡号已本机脱敏]"
            } else {
                m.value
            }
        }
        out = BANK_CARD_REGEX.replace(out) { m ->
            val digits = m.value.filter(Char::isDigit)
            if (isPlausibleBankCard(digits)) {
                hits++
                "[银行卡号已本机脱敏]"
            } else {
                m.value
            }
        }
        out = OTP_AFTER_LABEL_REGEX.replace(out) { m ->
            hits++
            "${m.groupValues[1]}[验证码已本机脱敏]"
        }
        out = OTP_BEFORE_LABEL_REGEX.replace(out) { m ->
            hits++
            "[验证码已本机脱敏]${m.groupValues[2]}"
        }
        out = API_KEY_REGEX.replace(out) {
            hits++
            "[API密钥已本机脱敏]"
        }
        out = AUTH_HEADER_REGEX.replace(out) { m ->
            if (m.groupValues[2].startsWith("[")) {
                m.value
            } else {
                hits++
                "${m.groupValues[1]}[API密钥已本机脱敏]"
            }
        }
        out = QUOTED_SECRET_FIELD_REGEX.replace(out) { m ->
            val quote = m.groupValues[2]
            val valPart = m.groupValues[3]
            if (valPart.startsWith("[") || valPart.lowercase() in NON_SECRET_LITERAL_VALUES) {
                m.value
            } else {
                hits++
                "${m.groupValues[1]}$quote[敏感凭据已本机脱敏]$quote"
            }
        }
        out = SECRET_FIELD_REGEX.replace(out) { m ->
            val valPart = m.groupValues[2]
            if (valPart.startsWith("[") || valPart.lowercase() in NON_SECRET_LITERAL_VALUES) {
                m.value
            } else {
                hits++
                "${m.groupValues[1]}[敏感凭据已本机脱敏]"
            }
        }
        if (redactPhones) {
            out = CN_MOBILE_REGEX.replace(out) { m ->
                hits++
                "${m.groupValues[1]}****${m.groupValues[2]}"
            }
        }
        if (hits > 0) {
            totalRedacted.addAndGet(hits.toLong())
        }
        return out
    }

    internal fun isPlausibleCnId(raw: String): Boolean {
        val compact = raw.filter { it.isDigit() || it == 'X' || it == 'x' }
        if (compact.length != 18) return false
        val prov = compact.substring(0, 2).toIntOrNull() ?: return false
        if (prov !in VALID_PROVINCE_PREFIXES) return false
        val year = compact.substring(6, 10).toIntOrNull() ?: return false
        val month = compact.substring(10, 12).toIntOrNull() ?: return false
        val day = compact.substring(12, 14).toIntOrNull() ?: return false
        if (year !in 1900..2099 || month !in 1..12) return false
        val maxDay = when (month) {
            2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        return day in 1..maxDay
    }

    private fun isPlausibleBankCard(digits: String): Boolean {
        if (digits.length !in 15..19 || !passesLuhn(digits)) return false
        // 15-digit cards must be Amex (34/37); 16-19 digit cards start with known payment network IINs (2-6).
        if (digits.length == 15) {
            return digits.startsWith("34") || digits.startsWith("37")
        }
        return digits[0] in '2'..'6'
    }

    internal fun passesLuhn(digits: String): Boolean {
        if (digits.length < 13 || digits.all { it == digits[0] }) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (n !in 0..9) return false
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}
