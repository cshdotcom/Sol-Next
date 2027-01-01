// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Decode the field and reason once. A request ID or a model alias is never a parameter. */
internal object ModelParameterError {
    val possibleWork = Regex("""\b(?:accepted|charged|completed|executed|dispatched|processed|submitted|sent|generated|consumed|already|usage|output|quota|billing|payment|retry|rate.limit|tool.results?)\b|已执行|已扣费|已提交|限流|余额""", RegexOption.IGNORE_CASE)
    private val adjustable = Regex("""\b(?:stream(?:ing)?|stream_options|include_usage|prompt_cache_key|max_tokens|max_completion_tokens|parallel_tool_calls|reasoning[ _]effort|reasoning_content)\b""")
    private val invalidParameter = Regex(
        """\b(?:unsupported|invalid|unrecognized|unknown|unexpected|unrecognised|extra inputs|does not support|not enabled|should be|too many|only supports?|not (?:support(?:ed)?|allowed|permitted|accepted|one of)|must be|expected one of|(?:valid|allowed) values|exceeds?|too (?:high|large)|missing|required|maximum (?:number of )?output tokens)\b|不支持|不允许|无效|超出"""
    )
    private val parameterCodes = setOf("unsupported_parameter", "unsupported_value", "unknown_parameter",
        "invalid_parameter", "invalid_value", "extra_forbidden")
    private val requestCodes = setOf("invalid_request_error", "validation_error", "bad_request", "invalid_argument")

    fun errorBody(raw: String, status: Int?): JsonObject? {
        val root = runCatching { ChatCompletionValidation.requireArguments(raw) }.getOrNull() ?: return null
        // Some relays repeat the HTTP code. Never treat an application status as a rejection.
        val reported = root["status"] ?: return root
        if (reported != JsonPrimitive(400) && reported != JsonPrimitive(422)) return null
        if (status != null && reported != JsonPrimitive(status)) return null
        return JsonObject(root - "status")
    }

    fun decode(raw: String, status: Int? = null, chat: Boolean = false): String? {
        if (raw.length !in 1..16_384 || status != null && status != 400 && status != 422) return null
        if (!raw.trimStart().startsWith("{")) {
            if (raw.contains('{') || raw.contains('[') || chat && raw.contains("tools", true)) return null
            return rejection(raw.lowercase(), "", "", chat)
        }
        val root = errorBody(raw, status) ?: return null
        val error = root["error"] as? JsonObject ?: root
        if (error !== root && root.any { (key, value) -> key != "error" &&
                !(key == "type" && value == JsonPrimitive("error")) &&
                !(key == "request_id" && value is JsonPrimitive && value.isString) }) return null
        fun field(key: String) = (error[key] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
        val google = field("status") == "invalid_argument"
        if (error.any { (key, value) ->
                !(google && key in setOf("details", "status")) && (value !is JsonPrimitive ||
                    key !in setOf("type", "code", "message", "param", "detail", "request_id", "error"))
            }) return null
        val param = field("param")
        if (chat && param.substringBefore('[').substringBefore('.') == "tools") return null
        val codes = listOf(field("type"), field("code")).filter { it.isNotEmpty() }
        if (codes.any { it !in parameterCodes && it !in requestCodes && it != status?.toString() }) return null
        val message = listOf("message", "detail", "error").joinToString(" ") { field(it) }.trim()
        return rejection(message, param, codes.firstOrNull { it in parameterCodes }.orEmpty(), chat)
    }

    private fun rejection(message: String, param: String, code: String, chat: Boolean): String? {
        val subject = "$param $message"
        if (chat && !adjustable.containsMatchIn(subject)) return null
        if (code.isEmpty() && !invalidParameter.containsMatchIn(message)) return null
        var checked = message.replace("is not accepted", "is unsupported")
        if ("stream_options" in subject || "include_usage" in subject)
            checked = checked.replace("does not support usage", "unsupported")
        if ("max_tokens" in subject || "max_completion_tokens" in subject)
            checked = checked.replace("output tokens", "tokens")
        return if (possibleWork.containsMatchIn("$param $checked")) null else "$code $subject".trim()
    }
}
