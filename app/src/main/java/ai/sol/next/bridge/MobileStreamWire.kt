// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException

internal object MobileStreamWire {
    private val bom = "\uFEFF".encodeUtf8()
    private val streamFields = listOf("data:", "event:", "id:", "retry:", ":").map { it.encodeUtf8() }

    // Some relays preserve the upstream SSE bytes but replace the media type.
    // Look at the first field only, without consuming it or waiting for a
    // newline/EOF. Never inspect error responses, HTML or arbitrary binaries.
    fun isEventStream(response: Response): Boolean {
        val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        if (type == "text/event-stream") return true
        if (!response.isSuccessful || !(type.isNullOrEmpty() || type == "text/plain" ||
                type == "application/json" || type?.endsWith("+json") == true)) return false
        val source = response.body?.source() ?: return false
        try {
            var offset = if (source.rangeEquals(0L, bom)) bom.size.toLong() else 0L
            while (offset < 32L && source.request(offset + 1L)) {
                when (source.buffer[offset].toInt()) {
                    10, 13 -> offset++
                    else -> return streamFields.any { source.rangeEquals(offset, it) }
                }
            }
            return false
        } catch (failure: IOException) {
            // Gemini and Anthropic can probe before entering Response.use.
            response.close()
            throw failure
        }
    }

    /** Only an explicit stream parameter rejection can fall back to a single JSON reply. */
    fun unsupported(code: Int, error: String, gemini: Boolean = false): Boolean {
        if (code !in setOf(400, 404, 405, 422)) return false
        val root = runCatching { Json.parseToJsonElement(error) as? JsonObject }.getOrNull() ?: return false
        val obj = root["error"] as? JsonObject ?: root
        fun field(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()
        val message = field("message")?.trim().orEmpty()
        if (gemini && code in setOf(404,405) && "streamgeneratecontent" in message &&
            ("method not found" in message || "not supported for streamgeneratecontent" in message)) return true
        if (code != 400 && code != 422) return false
        if (field("param") == "stream" && field("code") in setOf("unsupported_parameter", "unsupported_value")) return true
        return message.trimEnd('.') in setOf("streaming is not supported", "stream not supported",
            "stream is not supported", "unsupported parameter: 'stream'", "stream must be false",
            "streaming is not supported for this model")
    }

    fun open(request: (Boolean) -> Request, send: (Request) -> Response, gemini: Boolean = false): Response {
        val first = send(request(true))
        if (first.code !in setOf(400, 404, 405, 422)) return first
        val retry = try { unsupported(first.code, first.peekBody(16_384L).string(), gemini) }
            catch (_: Exception) { false }
        if (!retry) return first
        first.close()
        return send(request(false))
    }
}
