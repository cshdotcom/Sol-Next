// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okhttp3.Response

internal object MobileStreamWire {
    fun isEventStream(response: Response): Boolean =
        response.header("Content-Type")?.substringBefore(';')?.trim().equals("text/event-stream", true)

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
