// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.serialization.json.*

/** A literal predicate only. No expressions, scripts, coordinates or nested actions. */
internal data class ScreenCondition(
    val text: String = "",
    val id: Int? = null,
    val state: String = "visible",
    val timeoutMs: Long = 1_500L,
    val anyText: List<String> = emptyList(),
    val cardId: Int? = null,
) {
    val labels: List<String> = if (text.isNotEmpty()) listOf(text) else anyText

    fun accepts(node: UiElement) = when (state) {
        "visible" -> true
        "enabled" -> node.enabled
        "disabled" -> !node.enabled
        "checked" -> node.checkable && node.checked
        "unchecked" -> node.checkable && !node.checked
        "selected" -> node.selected
        "focused" -> node.focused
        else -> false
    }

    fun valid(): Boolean = state in states && timeoutMs in 1..5_000L &&
        (cardId == null || cardId > 0 && id == null && state != "window_changed" &&
            labels.isNotEmpty() && labels.none { secret.containsMatchIn(it) || personal.containsMatchIn(it) }) &&
        when {
            state == "window_changed" -> id == null && text.isEmpty() && anyText.isEmpty()
            anyText.isNotEmpty() -> id == null && text.isEmpty() && anyText.size in 2..6 &&
                anyText.all { validText(it) && it == it.trim() &&
                    !secret.containsMatchIn(it) && !personal.containsMatchIn(it) } &&
                anyText.toSortedSet(String.CASE_INSENSITIVE_ORDER).size == anyText.size
            id != null -> id > 0 && text.isEmpty()
            else -> validText(text)
        }

    companion object {
        // A wait cannot request a private label that the control page would suppress.
        val secret = Regex("""密码|口令|验证码|动态码|助记词|私钥|密钥|付款码|收款码|支付码|安全验证|人机验证|身份验证|扫码登录|滑块验证|password|passcode|passkey|verification[ _-]?code|captcha|one[ _-]?time[ _-]?(?:code|password)|\b(?:otp|pin|cvv|cvc)\b|private key|api[ _-]?key""", RegexOption.IGNORE_CASE)
        val personal = Regex("""\d{6,}|[^\s@]+@[^\s@]+|(?:https?://|www\.)\S+""",RegexOption.IGNORE_CASE)
        val fields = setOf("text", "any_text", "id", "state", "timeout_ms", "card_id")
        private val states = listOf("visible", "enabled", "disabled", "checked", "unchecked",
            "selected", "focused", "window_changed")
        private val hidden = Regex("""[\p{Cc}\p{Cf}]|\[已隐藏]|已本机脱敏""")

        fun validText(text: String) = text.length in 1..80 && text.isNotBlank() &&
            !hidden.containsMatchIn(text) && SolPrivacyRedactor.redactStrict(text) == text

        fun parse(args: JsonObject): ScreenCondition? {
            if (args.keys.any { it !in fields }) return null
            fun field(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun number(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            val state = if ("state" in args) field("state") ?: return null else "visible"
            if ("text" in args && ("id" in args || state == "window_changed")) return null
            val alternatives = if ("any_text" in args) {
                if ("text" in args || "id" in args || state == "window_changed") return null
                val values = args["any_text"] as? JsonArray ?: return null
                if (values.size !in 2..6) return null
                values.map {
                    val value = (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return null
                    if (value.length > 80 || hidden.containsMatchIn(value)) return null
                    value.trim()
                }
            } else emptyList()
            return ScreenCondition(
                text = if ("text" in args) field("text")?.trim() ?: return null else "",
                id = if ("id" in args) number("id") ?: return null else null,
                state = state,
                timeoutMs = if ("timeout_ms" in args) number("timeout_ms")?.toLong() ?: return null else 1_500L,
                anyText = alternatives,
                cardId = if ("card_id" in args) number("card_id") ?: return null else null,
            ).takeIf { it.valid() }
        }

        fun schema() = buildJsonObject {
            putJsonObject("id") { put("type", "integer"); put("minimum", 1) }
            putJsonObject("card_id") { put("type", "integer"); put("minimum", 1) }
            putJsonObject("text") { put("type", "string"); put("minLength", 1); put("maxLength", 80) }
            putJsonObject("any_text") {
                put("type", "array")
                put("minItems", 2)
                put("maxItems", 6)
                put("uniqueItems", true)
                putJsonObject("items") { put("type", "string"); put("minLength", 1); put("maxLength", 80) }
            }
            putJsonObject("state") {
                put("type", "string")
                put("enum", JsonArray(states.map(::JsonPrimitive)))
            }
            putJsonObject("timeout_ms") {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", 5_000)
                put("default", 1_500)
            }
        }
    }
}
