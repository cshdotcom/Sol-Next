// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Some relays wrap a missing Responses route in a 5xx. Never replay an ambiguous POST. */
internal object ResponsesRelayPolicy {
    enum class Decision { KEEP, REJECTED_PATH, NEXT_TURN }

    private val pathCodes = setOf("unsupported_endpoint", "endpoint_not_found", "route_not_found")
    private val protocolCodes = pathCodes + setOf("unsupported_protocol", "unsupported_api_type", "unsupported_route")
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

    private val progressHeader = Regex(
        """(?:^|[-_])(?:id|charge|charged|cost|billing|usage|processing-ms|amount|transaction|accepted|submitted|sent|dispatched|output|partial|completed)(?:$|[-_])""",
        RegexOption.IGNORE_CASE,
    )
    private val traceId = Regex("[A-Za-z0-9_./:-]{1,128}")

    internal fun validHeaders(response: Response): Boolean {
        if (response.priorResponse != null || response.header("WWW-Authenticate") != null ||
            response.header("Proxy-Authenticate") != null) return false
        // Many gateways issue a trace ID even for a rejected URL. A unique trace ID
        // on a validation/route error is not a receipt. Never make this exception
        // for auth failures, rate limits, gateway failures or duplicate headers.
        val traceAllowed = response.code in setOf(400, 404, 405, 422, 501) &&
            response.headers.values("X-Request-ID").singleOrNull()?.matches(traceId) == true
        if (response.headers.names().any { progressHeader.containsMatchIn(it) &&
                !(traceAllowed && it.equals("X-Request-ID", ignoreCase = true)) })
            return false
        val retry = response.headers.values("x-should-retry")
        if (retry.isNotEmpty() && !retry.singleOrNull().equals("true", true)) return false
        val lengths = response.headers.values("Content-Length")
        return response.headers.values("Content-Type").size <= 1 && (lengths.isEmpty() ||
            (response.header("Transfer-Encoding") == null && lengths.singleOrNull() == response.body?.contentLength()?.toString()))
    }

    fun canNegotiate(response: Response): Boolean = response.header("Retry-After") == null && validHeaders(response)

    private const val MAX_CHAT_ERROR_BYTES = 16_384L
    private val eventPrefix = Regex("""^\s*(?:data:|event:|id:|retry:|:)""")

    /** A single bounded peek serves both endpoint and parameter negotiation. A slow,
     * truncated or streaming error never establishes that a second POST is safe. */
    fun chatErrorText(response: Response): String? {
        if (response.code !in setOf(400, 404, 405, 422, 501) || !canNegotiate(response) ||
            response.request.method != "POST" || !response.request.url.encodedPath.endsWith("/chat/completions")) return null
        return boundedErrorText(response, allowEmpty = response.code == 405 || response.code == 501)
    }

    /** Only surface known error codes. A 403 on its own does not identify
     * which account, model, proxy or access rule caused the rejection. */
    enum class Refusal(val diagnostic: String) {
        QUOTA("chat_quota"), LIMIT("chat_rate_limit"), AUTH("chat_auth"),
        MODEL("chat_model"), SIZE("chat_size"),
        REGION("chat_region"), POLICY("chat_policy"), CHANNEL("chat_channel"),
    }

    fun refusal(response: Response): Refusal? {
        if (response.code !in setOf(403, 429)) return null
        // Diagnostics must not wait on indefinite responses or expose provider text.
        val body = response.body ?: return null
        val length = body.contentLength()
        // Many relays omit Content-Length. A bounded, fully consumed JSON error
        // can inform the user, but an unframed reply never proves non-delivery.
        val json = body.contentType()?.subtype
        if (length !in 1..MAX_CHAT_ERROR_BYTES && !(length == -1L &&
                (json == "json" || json?.endsWith("+json") == true))) return null
        val raw = boundedErrorText(response) ?: return null
        val root = runCatching { ChatCompletionValidation.requireArguments(raw) }.getOrNull() ?: return null
        // Diagnostic evidence only. Do not feed these categories into negotiation or failover.
        fun JsonObject.text(field: String): String? =
            (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
        fun classify(key: String?): Refusal? = when (key) {
            "insufficient_quota", "insufficient_balance", "insufficient_credit", "insufficient_credits",
            "billing_hard_limit_reached", "quota_exceeded", "quota_exhausted", "credits_exhausted",
            "insufficient_user_quota", "insufficient_token_quota", "credit_balance_too_low" -> Refusal.QUOTA
            "rate_limit_error", "rate_limit_exceeded", "too_many_requests", "rate_limited",
            "concurrency_limit_exceeded", "requests_per_minute_exceeded", "tokens_per_minute_exceeded" -> Refusal.LIMIT
            "invalid_api_key", "authentication_error", "token_expired", "api_key_invalid", "api_key_expired",
            "api_key_revoked", "missing_api_key", "invalid_token", "invalid_access_token", "unauthenticated" -> Refusal.AUTH
            "model_not_found", "model_not_allowed", "model_access_denied", "model_permission_denied",
            "model_not_enabled", "unsupported_model", "model_not_supported" -> Refusal.MODEL
            "context_length_exceeded", "input_too_long", "request_too_large" -> Refusal.SIZE
            "unsupported_country_region_territory", "country_not_supported", "unsupported_country",
            "unsupported_region", "region_not_supported", "region_restricted", "geo_blocked" -> Refusal.REGION
            "content_policy_violation", "content_filter", "content_filter_error", "policy_violation",
            "policy_denied", "safety_blocked", "ip_not_allowed", "ip_restricted" -> Refusal.POLICY
            "no_available_channel", "no_available_channels", "channel_not_found", "channel_disabled",
            "channel_unavailable", "no_available_upstream", "no_available_provider" -> Refusal.CHANNEL
            else -> null
        }
        val matches = mutableSetOf<Refusal>()
        // Inspect only standard error envelopes, never arbitrary nested prompts, metadata or raw text.
        fun collect(row: JsonObject, depth: Int): Boolean {
            if (depth > 3) return false
            for (key in listOf("code", "type", "status", "reason")) classify(row.text(key))?.let(matches::add)
            // Sub2's billing middleware uses this exact pair instead of a machine-readable code.
            if (row.text("type") == "billing_error" && row.text("message") == "insufficient balance") {
                matches.add(Refusal.QUOTA)
            }
            for (detail in (row["details"] as? JsonArray).orEmpty()) {
                if (detail is JsonObject && detail.text("@type") == "type.googleapis.com/google.rpc.errorinfo") {
                    classify(detail.text("reason"))?.let(matches::add)
                }
            }
            for (field in listOf("error", "innererror", "inner_error")) {
                val child = row[field] ?: continue
                if (child !is JsonObject || !collect(child, depth + 1)) return false
            }
            return matches.size <= 1
        }
        return if (collect(root, 0)) matches.singleOrNull() else null
    }

    /** Recovery and endpoint selection inspect the same response. Cache even an
     * unsuccessful read so that a second consumer never waits for another deadline.
     * Keep the actual source and its close semantics owned by the calling transport. */
    private class ProbedBody(private val original: okhttp3.ResponseBody, val text: String?) : okhttp3.ResponseBody() {
        override fun contentType() = original.contentType()
        override fun contentLength() = original.contentLength()
        override fun source() = original.source()
    }

    fun probeOnce(response: Response): Response {
        val body = response.body ?: return response
        if (body is ProbedBody) return response
        val size = body.contentLength()
        val subtype = body.contentType()?.subtype
        if (size !in 1..MAX_CHAT_ERROR_BYTES && !(size == -1L && response.code in setOf(403, 429) &&
                (subtype == "json" || subtype?.endsWith("+json") == true))) return response
        return response.newBuilder().body(ProbedBody(body, boundedErrorText(response))).build()
    }

    fun boundedErrorText(response: Response, allowEmpty: Boolean = false): String? {
        val body = response.body ?: return null
        if (body is ProbedBody) return body.text
        val size = body.contentLength()
        if (size > MAX_CHAT_ERROR_BYTES ||
            response.headers.values("Content-Type").any { it.trimStart().startsWith("text/event-stream", true) } ||
            body.contentType()?.subtype.equals("event-stream", true)) return null

        // An explicitly empty response can be a valid 405/501. Do not
        // conflate it with a failed, incomplete, or timed-out read.
        if (size == 0L) return if (allowEmpty) "" else null
        val source = body.source()
        val timeout = source.timeout()
        val previous = if (timeout.hasDeadline()) timeout.deadlineNanoTime() else null
        val start = System.nanoTime()
        val budget = TimeUnit.SECONDS.toNanos(2)
        val deadline = if (previous != null && previous - start <= budget) previous else start + budget
        if (deadline - start <= 0) return null
        return try {
            timeout.deadlineNanoTime(deadline)
            val data = Buffer()
            source.peek().use { peek ->
                while (true) {
                    val n = peek.read(data, MAX_CHAT_ERROR_BYTES + 1 - data.size)
                    if (System.nanoTime() - deadline >= 0 || data.size > MAX_CHAT_ERROR_BYTES || n == 0L) return null
                    if (n == -1L) break
                }
            }
            if ((!allowEmpty && data.size == 0L) || (size >= 0 && size != data.size)) return null
            data.readByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
                .takeUnless { eventPrefix.containsMatchIn(it) }
        } catch (_: IOException) {
            null
        } finally {
            if (previous == null) timeout.clearDeadline() else timeout.deadlineNanoTime(previous)
        }
    }

    // Both protocols are exposed under the same base URL. A redirect, a generic
    // access denial or a server that has already started work is never a probe.
    fun protocolRefusal(response: Response, chat: Boolean): Boolean {
        if (response.code != 403 || !canNegotiate(response) || !MobileModelRecovery.hasRefusalEnvelope(response, allowProblemJson = true) ||
            !response.request.url.encodedPath.endsWith(if (chat) "/chat/completions" else "/responses")) return false
        val raw = boundedErrorText(response) ?: return false
        val body = runCatching { ChatCompletionValidation.requireArguments(raw) }.getOrNull() ?: return false
        return routeError(body, chat, requireDispatchProof = true)
    }

    private const val prefix = """/(?:[a-z0-9._-]{1,128}/){0,16}"""
    private fun unsupportedMessage(chat: Boolean): Regex {
        val path = if (chat) "chat/completions" else "responses"
        val other = if (chat) "responses" else "chat/completions"
        val api = if (chat) "chat completions" else "responses"
        val alternative = if (chat) "responses" else "chat completions"
        val target = """(?:$api api|$prefix$path/?(?: endpoint)?)"""
        val fallback = """(?:$alternative api|$prefix$other/?)"""
        return Regex(
            """(?:(?:the )?$target (?:is )?(?:unsupported|not (?:supported|implemented|available))(?: on this (?:gateway|endpoint|server|model))?""" +
                """|(?:this|the) (?:gateway|model|endpoint|server) does not support (?:the )?$target""" +
                """|(?:该网关|当前网关|当前渠道|当前模型|该模型)?不支持\s*$target\s*(?:接口)?(?:[，。]?\s*(?:请|请改为|请改用|请使用|改用|使用)\s*$fallback\s*(?:接口)?)?[。]?""" +
                """|invalid url\s*\(\s*post\s+$prefix$path/?\s*\)""" +
                """|(?:cannot post|no route for|route not found|(?:unsupported|unknown) (?:endpoint|path|route))\s*:?\s*(?:post\s+)?$prefix$path/?)""" +
                """(?:[.,;]? (?:please )?use (?:the )?$fallback(?: instead)?)?[.!]?""",
        )
    }
    private val responsesRejected = unsupportedMessage(false)
    private val chatRejected = unsupportedMessage(true)
    private fun rejectedMessage(message: String, chat: Boolean) =
        (if (chat) chatRejected else responsesRejected).matches(message)

    private fun routeError(body: JsonObject, chat: Boolean, requireDispatchProof: Boolean): Boolean {
        val error = if ("error" in body) body["error"] as? JsonObject ?: return false else body
        var negative = false
        var path = false
        var named = false
        val endpoint = if (chat) "chat/completions" else "responses"
        val protocol = if (chat) "chat_completions" else "responses"
        for (row in if (body === error) listOf(body) else listOf(body, error)) {
            for ((key, value) in row) {
                if (key == "error" && value === error) continue
                if (value !is JsonPrimitive) return false
                val text = value.content.trim().lowercase()
                when (key) {
                    "submitted", "dispatched", "sent" -> {
                        if (value != JsonPrimitive(false)) return false
                        negative = true
                    }
                    "accepted", "charged" -> if (value != JsonPrimitive(false)) return false
                    "retryable" -> if (value != JsonPrimitive(true)) return false
                    "param" -> if (value != JsonNull && text !in setOf("", "endpoint", "path", "protocol")) return false
                    "path", "endpoint", "protocol" -> {
                        // A structured target must agree with the rejected operation.
                        // Never follow an endpoint, origin or URL supplied in an error.
                        if (!value.isString || text.removeSuffix("/") !in setOf(
                                endpoint, "/$endpoint", "v1/$endpoint", "/v1/$endpoint", protocol, "${protocol}_api",
                            )) return false
                        path = true
                    }
                    "code", "type" -> when (text) {
                        "${protocol}_not_supported", "unsupported_$protocol", "${protocol}_api_not_supported" -> {
                            named = true
                            path = true
                        }
                        in protocolCodes -> named = true
                        "invalid_request_error", "not_found_error", "new_api_error", "", "null" -> Unit
                        else -> return false
                    }
                    "request_id" -> if (requireDispatchProof || !value.isString || !traceId.matches(text)) return false
                    "message", "detail" -> when {
                        rejectedMessage(text, chat) -> path = true
                        text.isBlank() || text in pathDescriptions -> Unit
                        else -> return false
                    }
                    else -> return false
                }
            }
        }
        return if (requireDispatchProof) named && path && negative else named || path
    }

    fun missingChatEndpoint(response: Response): Boolean =
        if (response.code == 403) protocolRefusal(response, chat = true)
        else chatErrorText(response)?.let { missingPath(response.code, it, chat = true) } == true

    /** Setup probes can try the other OpenAI method only after the same rejection as live chat. */
    fun rejectedProbePath(response: Response): Boolean {
        val path = response.request.url.encodedPath
        if (path.endsWith("/chat/completions")) return missingChatEndpoint(response)
        if (response.request.method != "POST" || !path.endsWith("/responses")) return false
        if (response.code !in setOf(400, 404, 405, 422, 501)) return rejectedPath(response)
        if (!canNegotiate(response)) return false
        val raw = boundedErrorText(response, allowEmpty = true) ?: return false
        return missingPath(response.code, raw)
    }

    fun missingPath(code: Int, raw: String, chat: Boolean = false): Boolean {
        if (code !in setOf(400, 404, 405, 422, 501) || raw.length > MAX_CHAT_ERROR_BYTES) return false
        val text = raw.trim()
        if (text.startsWith('[')) return false
        val body = if (text.startsWith('{')) {
            runCatching { ChatCompletionValidation.requireArguments(text) }.getOrNull() ?: return false
        } else null
        if (body != null) {
            if (routeError(body, chat, requireDispatchProof = false)) return true
            // Framework errors without an API error code can describe an exact route miss.
            if (body.keys.size != 1 || body.keys.single() !in setOf("detail", "message", "error") ||
                body.values.single() !is JsonPrimitive) return false
        }
        fun field(name: String) = (body?.get(name) as? JsonPrimitive)?.contentOrNull?.lowercase()
        val message = field("message") ?: field("detail") ?: field("error") ?: text.lowercase()
        if (forbidden.containsMatchIn(message)) return false
        if (rejectedMessage(message, chat)) return true
        if (if (chat) "/responses" in message || "responses api" in message else "/chat/completions" in message) return false
        // Model, file, permission and continuation errors are definitive, even if a
        // gateway mapped one of those errors to HTTP 405 or 501.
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
        if (response.code == 403) return if (protocolRefusal(response, chat = false)) Decision.REJECTED_PATH else Decision.KEEP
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
        val raw = boundedErrorText(response)?.trim() ?: return Decision.KEEP
        if (raw.lowercase() in transientMessages) return Decision.NEXT_TURN
        if (type == "text/plain" && missing.matches(raw.lowercase())) return Decision.REJECTED_PATH
        val root = runCatching { ChatCompletionValidation.requireArguments(raw) }.getOrNull() ?: return Decision.KEEP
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
