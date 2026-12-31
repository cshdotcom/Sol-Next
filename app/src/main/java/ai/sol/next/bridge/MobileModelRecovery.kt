// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

/** Only retry a model gateway's explicit refusal. MobileInferenceTransport alone
 * handles connection recovery. Neither a dropped POST nor a stream is replayable. */
internal object MobileModelRecovery {
    private const val MAX_RETRIES = 2
    private val transient = setOf(429, 502, 503, 504)
    private val refusals = setOf(
        "not_sent", "rejected_before_dispatch", "upstream_not_connected", "no_available_upstream",
        "rate_limit_error", "rate_limit_exceeded", "too_many_requests", "overloaded_error", "server_overloaded",
    )
    private val progress = setOf(
        "id", "response_id", "usage", "output", "choices", "content", "delta", "tool_calls",
        "response", "partial", "cost", "charge", "billing", "amount", "transaction_id",
    )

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
            val response = try { execute(request) } catch (failure: IOException) {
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
                    response.priorResponse != null || !rejected(response) ||
                    ResponsesRelayPolicy.rejectedPath(response) || !repeatable) return response
                retryDelay(response, retries) ?: return response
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

    private fun rejected(response: Response): Boolean {
        if (response.header("x-should-retry").equals("false", true)) return false
        val body = response.body ?: return false
        val type = response.header("Content-Type") ?: body.contentType()?.toString().orEmpty()
        if (type.contains("stream", true)) return false
        val size = body.contentLength()
        if (size == 0L) return response.code == 429
        // Don't start reading a chunked event stream or wait on an unbounded proxy response.
        if (size !in 1L..16_384L) return false
        val root = try {
            val bytes = response.peekBody(size).bytes()
            if (bytes.size.toLong() != size) return false
            Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: return false
        } catch (_: Exception) { return false }
        val error = if ("error" in root) root["error"] as? JsonObject ?: return false else root
        var refused = false
        for (data in listOf(root, error)) {
            if (data.keys.any { it in progress } || data["retryable"] == JsonPrimitive(false)) return false
            for (key in listOf("accepted", "submitted", "dispatched", "sent", "charged")) {
                if (key !in data) continue
                if (data[key] != JsonPrimitive(false)) return false
                if (key != "charged") refused = true
            }
            for (key in listOf("code", "type", "message")) {
                val value = data.field(key)?.lowercase() ?: continue
                if (listOf("quota", "balance", "billing", "payment", "credit", "charged", "余额", "充值",
                        "insufficient", "already", "completed").any { it in value }) return false
                if (key != "message" && value in refusals) refused = true
            }
        }
        return refused
    }

    private fun safeInference(request: Request): Boolean {
        if (request.method != "POST" || request.url.host == "generativelanguage.googleapis.com" ||
            request.header("Content-Encoding") != null) return false
        val path = request.url.encodedPath
        val responses = path.endsWith("/responses")
        if (!responses && !path.endsWith("/chat/completions") && !path.endsWith("/messages")) return false
        val body = request.body ?: return false
        if (body.isDuplex() || body.isOneShot() && body !is MobileInferenceTransport.RepeatableOneShotBody)
            return false
        val payload = try {
            val length = body.contentLength()
            if (length !in 1L..2_097_152L) return false
            val data = Buffer()
            body.writeTo(data)
            if (data.size != length) return false
            Json.parseToJsonElement(data.readUtf8()) as? JsonObject ?: return false
        } catch (_: Exception) { return false }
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
