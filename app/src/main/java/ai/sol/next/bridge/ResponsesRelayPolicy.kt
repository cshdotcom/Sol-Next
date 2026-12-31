// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Response

/** Some relays wrap a missing Responses route in a 5xx. Never replay an ambiguous POST. */
internal object ResponsesRelayPolicy {
    enum class Decision { KEEP, REJECTED_PATH, NEXT_TURN }

    private val pathCodes = setOf("unsupported_endpoint", "endpoint_not_found", "route_not_found")
    private val pathDescriptions = setOf("unsupported endpoint", "endpoint not found", "route not found", "unknown endpoint")
    private val transientMessages = setOf("server error", "internal server error", "bad gateway", "service unavailable")
    private val genericCodes = setOf("server_error", "internal_error", "internal_server_error",
        "new_api_error", "bad_gateway", "service_unavailable", "upstream_error", "500", "502", "503")
    private val keys = setOf("error", "code", "type", "message", "detail", "param", "request_id",
        "accepted", "sent", "submitted", "dispatched", "charged", "retryable")
    private val forbidden = Regex(
        """quota|balance|billing|payment|credit|charged|insufficient|already|completed|rate.?limit|unauthori[sz]ed|permission|forbidden|access denied|api.?key|model.?not.?found|余额|额度|扣费|限流|充值|密钥|权限"""
    )
    private val missing = Regex(
        """(?:responses api (?:is )?(?:not supported|not implemented)|(?:cannot post|unknown endpoint|unsupported (?:endpoint|route)|no route for|route not found):? (?:post )?/(?:[a-z0-9._-]+/)*responses/?|invalid url \(post /(?:[a-z0-9._-]+/)*responses/?\))[.!]?"""
    )

    fun rejectedPath(response: Response): Boolean = classify(response) == Decision.REJECTED_PATH

    private val evidenceOfWork = setOf(
        "choices", "candidates", "output", "usage", "response", "content", "tool_calls",
        "accepted", "submitted", "sent", "dispatched", "charged",
    )

    fun canNegotiate(response: Response): Boolean =
        response.priorResponse == null && response.header("Retry-After") == null &&
            !response.header("x-should-retry").equals("false", true)

    fun missingChatEndpoint(response: Response): Boolean {
        if (response.code !in setOf(400, 404, 405, 422, 501) || !canNegotiate(response) ||
            response.request.method != "POST" || !response.request.url.encodedPath.endsWith("/chat/completions") ||
            response.header("Content-Type").orEmpty().startsWith("text/event-stream", true)) return false
        val raw = try { response.peekBody(16_385L).bytes() } catch (_: java.io.IOException) { return false }
        if (raw.size > 16_384) return false
        return missingPath(response.code, raw.decodeToString(), chat = true)
    }

    fun missingPath(code: Int, raw: String, chat: Boolean = false): Boolean {
        if (code !in setOf(400, 404, 405, 422, 501)) return false
        if (raw.length > 256 * 1024) return false
        val body = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val error = body?.get("error") as? JsonObject ?: body
        // Routes can only be renegotiated before the service accepts anything.
        if (body != null && (body.keys + error.orEmpty().keys).any { it in evidenceOfWork }) return false
        fun field(name: String) = (error?.get(name) as? JsonPrimitive)?.contentOrNull?.lowercase()
        val kind = field("code") ?: field("type")
        val message = field("message") ?: field("detail") ?: field("error") ?: raw.trim().lowercase()
        // An error about another handler says nothing about the submitted POST.
        if (if (chat) "/responses" in message || "responses api" in message else "/chat/completions" in message) return false
        if (forbidden.containsMatchIn(message)) return false
        if (kind in pathCodes) return true
        if (code in setOf(400, 404, 405, 501) &&
            kind !in setOf("model_not_found", "permission_denied", "authentication_error", "rate_limit_exceeded") &&
            (Regex("""invalid url\s*\(\s*post\s+/(?:[a-z0-9._-]+/)*(?:chat/completions|responses)/?\s*\)""").containsMatchIn(message) ||
                Regex("""(?:unsupported|unknown)\s+(?:endpoint|path|route)\s*:?\s*(?:post\s+)?/(?:[a-z0-9._-]+/)*(?:chat/completions|responses)/?""").containsMatchIn(message) ||
                Regex("""responses\s+api\s+(?:is\s+)?not\s+(?:supported|implemented|available)""").containsMatchIn(message))
        ) {
            return true
        }
        // Model, file, permission and continuation errors are definitive, even if a
        // gateway mapped one of those errors to HTTP 405 or 501.
        if (kind != null && kind !in setOf(code.toString(), "not_found", "method_not_allowed", "not_implemented")) return false
        if (code == 405 || code == 501) {
            return message in setOf("", "method not allowed", "405 method not allowed", "not implemented", "501 not implemented") ||
                "<title>405 not allowed</title>" in message
        }
        if (code != 404) return false
        // Framework route misses have a distinct shape. An empty response, arbitrary
        // "not found", or an ambiguous JSON error is not proof that Chat is safe.
        // A local OpenAI-compatible adapter can serve Chat only. Match the actual
        // HTTP handler's missing-route page, never an arbitrary HTML/model error.
        if (body == null && message.startsWith("<!doctype html>")) {
            val handlerMiss = "<title>error response</title>" in message &&
                "<p>error code: 404</p>" in message && "<p>message: not found.</p>" in message &&
                "<p>error code explanation: 404 - nothing matches the given uri.</p>" in message
            if (handlerMiss || Regex("""<pre>cannot post /(?:[a-z0-9._-]+/)*(?:chat/completions|responses)/?</pre>""").containsMatchIn(message)) return true
        }
        return (body?.keys == setOf("detail") && field("detail") == "not found") ||
            message in setOf("404 page not found", "endpoint not found", "route not found") ||
            "<title>404 not found</title>" in message ||
            Regex("""(?:cannot post|no route for|route not found:?) (?:post )?/(?:[a-z0-9._-]+/)*(?:chat/completions|responses)/?""").matches(message)
    }

    /** Nothing a Chat adapter could silently discard or change into a new tool choice. */
    fun canAdapt(request: JsonObject): Boolean {
        val choice = request["tool_choice"]
        if (choice != null && choice != JsonNull && choice != JsonPrimitive("auto")) return false
        return canTranslateState(request)
    }

    fun canTranslateState(request: JsonObject): Boolean {
        if (listOf("previous_response_id", "conversation").any { request[it]?.let { v -> v !is JsonNull } == true })
            return false
        if (request["background"] == JsonPrimitive(true) || request["store"] == JsonPrimitive(true) ||
            "prompt" in request || "mcp_servers" in request || "actions" in request) return false
        return (request["input"] as? JsonArray)?.none {
            val type = ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content
            type == "item_reference" || type == "computer_call" || type == "computer_call_output" ||
                type == "mcp_approval_request" || type == "mcp_approval_response"
        } != false
    }

    fun classify(response: Response): Decision {
        if ((response.code != 500 && response.code != 502 && response.code != 503) || !canNegotiate(response) ||
            response.request.method != "POST" || !response.request.url.encodedPath.endsWith("/responses"))
            return Decision.KEEP
        val body = response.body ?: return Decision.KEEP
        val type = (response.header("Content-Type") ?: body.contentType()?.toString().orEmpty())
            .substringBefore(';').trim().lowercase()
        if (type.isNotEmpty() && type != "application/json" && !type.endsWith("+json") && type != "text/plain")
            return Decision.KEEP
        // A bounded peek leaves the original error available to diagnostics. No SSE or indefinite read.
        val size = body.contentLength()
        if (size !in 1L..16_384L) return Decision.KEEP
        val raw = try {
            val bytes = response.peekBody(size).bytes()
            if (bytes.size.toLong() != size) return Decision.KEEP
            bytes.decodeToString().trim()
        } catch (_: Exception) { return Decision.KEEP }
        if (raw.lowercase() in transientMessages) return Decision.NEXT_TURN
        if (type == "text/plain" && missing.matches(raw.lowercase())) return Decision.REJECTED_PATH
        val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return Decision.KEEP
        val error = if ("error" in root) root["error"] as? JsonObject ?: return Decision.KEEP else root
        var rejected = false
        var generic = false
        var unrelated = false
        for (row in if (root === error) listOf(root) else listOf(root, error)) {
            for ((key, value) in row) {
                if (key == "error" && value === error) continue
                // Reject unknown fields including any progress, usage, nested partial output or billing.
                if (key !in keys || value !is JsonPrimitive) return Decision.KEEP
                val text = value.content.trim().lowercase()
                when (key) {
                    "accepted", "sent", "submitted", "dispatched", "charged" ->
                        if (value != JsonPrimitive(false)) return Decision.KEEP
                    "retryable" -> if (value != JsonPrimitive(true)) return Decision.KEEP
                    "param" -> if (value != JsonNull && text !in setOf("", "endpoint", "path")) return Decision.KEEP
                    "type", "code" -> when (text) {
                        in pathCodes -> rejected = true
                        in genericCodes -> generic = true
                        "", "null", "invalid_request_error", "not_found_error" -> Unit
                        else -> return Decision.KEEP
                    }
                    "message", "detail" -> {
                        if (forbidden.containsMatchIn(text)) return Decision.KEEP
                        if (missing.matches(text)) rejected = true
                        else if (text.isNotBlank() && text !in pathDescriptions) unrelated = true
                        if (text in transientMessages ||
                            text.startsWith("we’re currently experiencing high demand") ||
                            text.startsWith("we're currently experiencing high demand")) generic = true
                    }
                }
            }
        }
        return when {
            rejected -> if (unrelated) Decision.KEEP else Decision.REJECTED_PATH
            generic -> Decision.NEXT_TURN
            else -> Decision.KEEP
        }
    }
}
