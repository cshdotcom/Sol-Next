// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/** Only retry a model gateway's explicit refusal. MobileInferenceTransport alone
 * handles connection recovery. Neither a dropped POST nor a stream is replayable. */
internal object MobileModelRecovery {
    private enum class Inference { PROMPT, TOOL_CONTINUATION }
    private const val MAX_RETRIES = 2
    private val transient = setOf(429, 502, 503, 504)
    internal val rateLimits = setOf("rate_limit_error", "rate_limit_exceeded", "too_many_requests")
    private val beforeDispatch = setOf("not_sent", "rejected_before_dispatch", "upstream_not_connected")
    private val gatewayDescriptions = setOf(
        "not sent", "request not sent", "rejected before dispatch", "request rejected before dispatch",
        "upstream not connected", "server error", "upstream error", "bad gateway", "service unavailable",
        "gateway timeout",
    )
    private val chatFields = setOf(
        "model", "messages", "tools", "tool_choice", "stream", "stream_options", "parallel_tool_calls",
        "prompt_cache_key", "max_tokens", "max_completion_tokens", "reasoning_effort", "temperature", "top_p",
        "thinking", "store", "background", "n",
    )
    private val callId = Regex("[A-Za-z0-9_.:/+@-]{1,192}")
    private val functionName = Regex("[A-Za-z0-9_-]{1,64}")

    fun send(
        request: Request, current: () -> Boolean, record: (String, Int, Int) -> Unit,
        execute: (Request) -> Response,
    ): Response = sendWithDelay(request, current, record, Thread::sleep, execute)

    internal fun sendWithDelay(
        request: Request, current: () -> Boolean, record: (String, Int, Int) -> Unit,
        sleep: (Long) -> Unit, execute: (Request) -> Response,
    ): Response {
        fun checkCurrent() {
            if (Thread.currentThread().isInterrupted || !current())
                throw InterruptedIOException("Model session closed")
        }
        var retries = 0
        // Parse only on a candidate rejection. The streaming path must remain allocation-light.
        val repeatable by lazy(LazyThreadSafetyMode.NONE) { safeInference(request) }
        while (true) {
            checkCurrent()
            var response = try { execute(request) } catch (failure: IOException) {
                if (current() && !Thread.currentThread().isInterrupted) record("model_network", 0, retries)
                throw failure
            }
            val code = response.code
            val delayMs = try {
                checkCurrent()
                if (response.isSuccessful) {
                    if (retries > 0) record("recovered", code, retries)
                    return response
                }
                record("model_http", code, retries)
                if (retries >= MAX_RETRIES || code !in transient || request.url != response.request.url ||
                    response.request.method != request.method || !hasRefusalEnvelope(response)) return response
                val kind = repeatable ?: return response
                val delay = retryDelay(response, retries) ?: return response
                // The endpoint classifier (502/503) or refusal diagnostic (429)
                // may inspect this response again after recovery returns it.
                if (kind == Inference.PROMPT && (code == 429 ||
                        (code == 502 || code == 503) && request.url.encodedPath.endsWith("/responses"))) {
                    response = ResponsesRelayPolicy.probeOnce(response)
                }
                if (!rejected(response, kind) || ResponsesRelayPolicy.rejectedPath(response)) return response
                delay
            } catch (failure: Exception) {
                response.body?.close()
                throw failure
            }
            response.body?.close()
            checkCurrent()
            try {
                var remaining = delayMs
                while (remaining > 0) {
                    val interval = minOf(remaining, 100L)
                    sleep(interval)
                    checkCurrent()
                    remaining -= interval
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Model retry cancelled")
            }
            record("retry", code, ++retries)
        }
    }

    private fun retryDelay(response: Response, retries: Int): Long? {
        val values = response.headers.values("Retry-After")
        if (values.isEmpty()) return if (retries == 0) 250L else 650L
        // Never shorten a provider cooldown or guess when the clock is uncertain.
        val raw = values.singleOrNull()?.trim() ?: return null
        if (raw.length !in 1..3 || !raw.all { it in '0'..'9' }) return null
        return raw.toLong().takeIf { it <= 3L }?.let { maxOf(it * 1000L, 100L) }
    }

    private fun JsonObject.field(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    // Same transport requirements for a retry and a profile change. Check these
    // before peeking, especially for event streams and ambiguous framing.
    internal fun hasRefusalEnvelope(response: Response, allowProblemJson: Boolean = false): Boolean {
        if (response.request.method != "POST" || !ResponsesRelayPolicy.validHeaders(response) ||
            response.header("Transfer-Encoding") != null || response.header("Content-Encoding") != null) return false
        val body = response.body ?: return false
        val size = body.contentLength()
        if (size !in 1L..16_384L) return false
        val lengths = response.headers.values("Content-Length")
        if (lengths.isNotEmpty() && lengths.singleOrNull() != size.toString()) return false
        val type = body.contentType() ?: return false
        val types = response.headers.values("Content-Type")
        return type.type == "application" &&
            (type.subtype == "json" || allowProblemJson && type.subtype == "problem+json") &&
            (types.isEmpty() || types.singleOrNull()?.substringBefore(';')?.trim().equals("application/${type.subtype}", true))
    }

    private fun rejected(response: Response, kind: Inference): Boolean {
        if (kind == Inference.TOOL_CONTINUATION && response.code == 429) return false
        val raw = ResponsesRelayPolicy.boundedErrorText(response) ?: return false
        val root = try { ChatCompletionValidation.requireArguments(raw) } catch (_: Exception) { return false }
        val error = if ("error" in root) root["error"] as? JsonObject ?: return false else root
        return explicitlyNotDispatched(root, error, response.code == 429)
    }

    // A refusal code and an independent negative dispatch flag are both required
    // on every attempt. Unknown metadata may represent progress or billing.
    private fun explicitlyNotDispatched(root: JsonObject, error: JsonObject, limited: Boolean): Boolean {
        var code: String? = null
        var limitType: String? = null
        var notSent = false
        for (row in if (root === error) listOf(root) else listOf(root, error)) {
            for ((key, value) in row) {
                if (key == "error" && row === root && value === error) continue
                when (key) {
                    "code" -> {
                        val next = row.field(key) ?: return false
                        if (next !in beforeDispatch && !(limited && next in rateLimits)) return false
                        if (code != null && next != code) return false
                        code = next
                    }
                    "submitted", "sent", "dispatched" -> {
                        if (value != JsonPrimitive(false)) return false
                        notSent = true
                    }
                    "accepted", "charged" -> if (value != JsonPrimitive(false)) return false
                    "retryable" -> if (value != JsonPrimitive(true)) return false
                    "param" -> if (value != JsonNull) return false
                    "type", "message" -> {
                        val text = row.field(key) ?: return false
                        if (limited && key == "type" && text in rateLimits) {
                            if (limitType != null && limitType != text) return false
                            limitType = text
                            continue
                        }
                        val label = text.trim().lowercase().trimEnd('.').replace('_', ' ')
                        if (label !in gatewayDescriptions) return false
                    }
                    else -> return false
                }
            }
        }
        return code != null && notSent && (limitType == null || limitType == code)
    }

    private fun safeInference(request: Request): Inference? {
        if (request.method != "POST" || request.url.host == "generativelanguage.googleapis.com" ||
            request.header("Content-Encoding") != null) return null
        val path = request.url.encodedPath
        val responses = path.endsWith("/responses")
        if (!responses && !path.endsWith("/chat/completions") && !path.endsWith("/messages")) return null
        val body = request.body ?: return null
        if (body.isDuplex() || body.isOneShot() && body !is MobileInferenceTransport.RepeatableOneShotBody)
            return null
        val payload = try {
            val length = body.contentLength()
            if (length !in 1L..2_097_152L) return null
            val data = Buffer()
            body.writeTo(data)
            if (data.size != length) return null
            ChatCompletionValidation.requireArguments(data.readByteArray().decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) { return null }
        val messages = payload["messages"] as? JsonArray
        if (messages != null && messages.any { it is JsonObject && ("tool_calls" in it || it.field("role") == "tool") }) {
            if (!path.endsWith("/chat/completions") || request.url.query != null ||
                !completeLocalHistory(payload, messages)) return null
            return Inference.TOOL_CONTINUATION
        }
        return if (safePrompt(payload, responses)) Inference.PROMPT else null
    }

    // The transport can resend only the same inference POST. Never manufacture a
    // result, run a tool, or retry a turn with an unresolved or parallel action.
    private fun completeLocalHistory(payload: JsonObject, messages: JsonArray): Boolean {
        if (payload.keys.any { it !in chatFields } || payload.field("model").isNullOrBlank() ||
            (messages.lastOrNull() as? JsonObject)?.field("role") != "tool") return false
        for (key in listOf("background", "store")) {
            if (key in payload && payload[key] != JsonPrimitive(false)) return false
        }
        if ("n" in payload && payload["n"] != JsonPrimitive(1)) return false
        if ("tool_choice" in payload && payload.field("tool_choice") !in setOf("auto", "none")) return false
        for (key in listOf("parallel_tool_calls", "stream")) {
            if (key in payload && payload[key] !in setOf(JsonPrimitive(true), JsonPrimitive(false))) return false
        }
        if ("stream_options" in payload) {
            val options = payload["stream_options"] as? JsonObject ?: return false
            if (options.keys != setOf("include_usage") || options["include_usage"] != JsonPrimitive(true)) return false
        }
        if ("thinking" in payload) {
            val thinking = payload["thinking"] as? JsonObject ?: return false
            if (thinking.keys != setOf("type") || thinking.field("type") !in setOf("enabled", "disabled")) return false
        }
        val tools = payload["tools"] as? JsonArray ?: return false
        val declared = hashSetOf<String>()
        for (item in tools) {
            val tool = item as? JsonObject ?: return false
            if (tool.keys != setOf("type", "function") || tool.field("type") != "function") return false
            val fn = tool["function"] as? JsonObject ?: return false
            val name = fn.field("name") ?: return false
            if (fn.keys.any { it !in setOf("name", "description", "strict", "parameters") } ||
                ("parameters" in fn && fn["parameters"] !is JsonObject) ||
                !functionName.matches(name) || !declared.add(name)) return false
        }
        val seen = hashSetOf<String>()
        var user = false
        var index = 0
        while (index < messages.size) {
            val row = messages[index++] as? JsonObject ?: return false
            when (row.field("role")) {
                "user", "system", "developer" -> {
                    if (row.keys != setOf("role", "content") || row.field("content").isNullOrBlank()) return false
                    if (row.field("role") == "user") user = true
                }
                "assistant" -> {
                    if (!user || row.keys.any { it !in setOf("role", "content", "reasoning_content", "tool_calls") } ||
                        ("reasoning_content" in row && row.field("reasoning_content") == null)) return false
                    if ("tool_calls" !in row) {
                        if (row.field("content").isNullOrBlank()) return false
                        continue
                    }
                    if ("content" in row && row["content"] != JsonNull && row.field("content") == null) return false
                    val call = (row["tool_calls"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
                    val id = call.field("id") ?: return false
                    if (call.keys != setOf("id", "type", "function") || call.field("type") != "function" ||
                        !callId.matches(id) || !seen.add(id)) return false
                    val fn = call["function"] as? JsonObject ?: return false
                    val name = fn.field("name") ?: return false
                    if (name !in declared || fn.keys != setOf("name", "arguments")) return false
                    val args = fn.field("arguments") ?: return false
                    try {
                        ChatCompletionValidation.requireArguments(args)
                    } catch (_: IllegalArgumentException) { return false }
                    val result = messages.getOrNull(index++) as? JsonObject ?: return false
                    if (result.keys.any { it !in setOf("role", "tool_call_id", "name", "content") } ||
                        result.field("role") != "tool" || result.field("tool_call_id") != id ||
                        ("name" in result && result.field("name") != name) || result.field("content").isNullOrBlank())
                        return false
                }
                else -> return false
            }
        }
        return seen.isNotEmpty()
    }

    private fun safePrompt(payload: JsonObject, responses: Boolean): Boolean {
        if (payload.keys.any { it in setOf("previous_response_id", "conversation", "web_search_options",
                "plugins", "mcp_servers", "actions", "tool_outputs", "payment", "billing") } ||
            payload["background"] == JsonPrimitive(true) || payload["store"] == JsonPrimitive(true)) return false
        // Local function declarations are inert. Exclude hosted tools and ongoing tool exchanges.
        val tools = payload["tools"]
        if (tools != null && (tools !is JsonArray || tools.any {
                it !is JsonObject || it.field("type") != "function" ||
                    it["function"] !is JsonObject && it.field("name").isNullOrBlank()
            })) return false
        val input = payload[if (responses) "input" else "messages"]
        if (input is JsonPrimitive) return responses && input.isString
        if (input !is JsonArray || input.isEmpty()) return false
        var user = false
        for (row in input) {
            if (row !is JsonObject || "tool_calls" in row || "function_call" in row || "tool_call_id" in row ||
                ("type" in row && row.field("type") != "message")) return false
            when (row.field("role")) {
                "user" -> user = true
                "developer", "system", "assistant" -> Unit
                else -> return false
            }
            when (val content = row["content"]) {
                is JsonPrimitive -> if (!content.isString) return false
                is JsonArray -> if (content.any { it !is JsonObject ||
                        it.field("type") !in setOf("input_text", "output_text", "text", "image_url", "input_image") }) return false
                else -> return false
            }
        }
        return user
    }
}
