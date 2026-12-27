/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.HttpsURLConnection

/**
 * Fresh, typed WebRTC SDP signaling exchange with OpenAI's official Skydive endpoint
 * (`https://chatgpt.com/realtime/sd`). Neither peer nor tools can supply custom URLs or headers.
 */
class SolSkydiveSignaling(
    private val login: (Int) -> SolChatCredentials,
    private val clock: () -> Long,
    private val budgetMs: Int,
    private val cleanup: Executor,
) : AutoCloseable {

    data class Answer(val id: String, val sdp: String, val type: String)

    enum class Platform(val wire: String) {
        ANDROID("android"),
        MACOS_EVALUATION("macos"),
    }

    class Status(val code: Int, detail: InputStream?, val retryAfter: String? = null) : IOException("Skydive HTTP $code") {
        val category: String = categorize(code, detail)

        fun accessDenied(): Boolean = code == 403 || (code == 400 && category == "entitlement")
        fun usageLimited(): Boolean = category == "usage_limit"

        companion object {
            private fun isUsageLimit(id: Any?): Boolean =
                id == "rate_limit_exceeded" || id == "usage_limit_reached"

            private fun hasUsageLimit(body: String): Boolean = try {
                val response = JSONObject(body)
                val error = if (response.has("error")) response.optJSONObject("error") else response
                error != null && (isUsageLimit(error.opt("code")) || isUsageLimit(error.opt("type")))
            } catch (_: JSONException) {
                false
            }

            /** Emits only local category constants; never echoes server validation payloads. */
            fun categorize(code: Int, detail: InputStream?): String {
                if (code == 401 || code == 403) return "access"
                if (code != 400 && code != 429) return ""
                if (detail == null) return if (code == 400) "empty" else ""
                return try {
                    detail.use { stream ->
                        val body = stream.readSkydiveUtf8(8192)
                        if (hasUsageLimit(body)) return "usage_limit"
                        if (code == 429) return ""
                        val message = body.lowercase(Locale.ROOT)
                        if (message.isBlank()) return "empty"
                        if ("<html" in message) return "html"
                        if ("platform" in message || "macos" in message || "android" in message) return "platform"
                        val words = message.replace('_', ' ').replace('-', ' ')
                        if (listOf(
                                "entitlement", "access denied", "no access", "not have access",
                                "n't have access", "n\u2019t have access", "skydive access required",
                                "forbidden", "not entitled", "permission denied",
                                "skydive not enabled", "skydive is not enabled",
                            ).any { it in words }
                        ) return "entitlement"
                        if (listOf(
                                "permission", "access", "unauthorized", "not allowed",
                                "unsupported client", "entitlement", "forbidden",
                                "not enabled", "authorization",
                            ).any { it in message }
                        ) return "access"
                        if ("sdp" in message || "webrtc" in message) return "transport"
                        for (field in listOf(
                            "keyboard", "command_extensions", "timing", "reasoning_effort",
                            "drawing", "previews", "model", "audio", "video", "transport",
                            "computer", "input", "session",
                        )) {
                            if (field in message) return field
                        }
                        if ("missing" in message || "required" in message || "validation" in message) return "schema"
                        if (message.trimStart().startsWith("{")) "json" else "other"
                    }
                } catch (_: IOException) {
                    "unreadable"
                }
            }
        }
    }

    @Volatile private var closed = false
    @Volatile private var pending: HttpsURLConnection? = null

    private fun remaining(deadline: Long): Int {
        val ms = deadline - clock()
        if (closed) throw IOException("Skydive ended")
        if (ms <= 0L) throw java.net.SocketTimeoutException()
        return ms.toInt()
    }

    private val deadline = clock() + budgetMs

    fun answer(sdp: String, ink: Boolean = true): Answer {
        val body = buildOffer(sdp, DEFAULT_PLATFORM, ink).toString().toByteArray(StandardCharsets.UTF_8)
        val credential = login(remaining(deadline))
        val request = URL(ENDPOINT).openConnection() as HttpsURLConnection
        pending = request
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = remaining(deadline)
            request.readTimeout = remaining(deadline)
            request.requestMethod = "POST"
            request.doOutput = true
            request.setFixedLengthStreamingMode(body.size)
            request.setRequestProperty("User-Agent", "CodexGo-Android/1")
            request.setRequestProperty("Content-Type", "application/json")
            authorize(request, credential)
            remaining(deadline)
            request.outputStream.use { out ->
                remaining(deadline)
                out.write(body)
            }
            request.readTimeout = remaining(deadline)
            val status = request.responseCode
            if (status / 100 != 2) {
                throw Status(status, if (status == 400 || status == 429) request.errorStream else null,
                    request.getHeaderField("Retry-After"))
            }
            request.inputStream.use { stream ->
                val bytes = ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (true) {
                    request.readTimeout = remaining(deadline)
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (bytes.size() + n > 131_072) throw IOException("Oversized Skydive answer")
                    bytes.write(chunk, 0, n)
                }
                return parseAnswer(JSONObject(bytes.toString("UTF-8")))
            }
        } finally {
            pending = null
            request.disconnect()
        }
    }

    override fun close() {
        closed = true
        val req = pending ?: return
        try {
            cleanup.execute { runCatching { req.disconnect() } }
        } catch (_: RejectedExecutionException) {
            // Request is bounded and disconnects in finally.
        }
    }

    companion object {
        const val ENDPOINT = "https://chatgpt.com/realtime/sd"
        val DEFAULT_PLATFORM: Platform = Platform.ANDROID

        /** A single retry for an explicit temporary rejection or a failure before the POST. */
        internal suspend fun <T> negotiate(
            current: () -> Boolean,
            pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
            exchange: (refresh: Boolean) -> T,
        ): T {
            var refreshed = false
            var retried = false
            var forceRefresh = false
            while (current()) {
                val refresh = forceRefresh
                forceRefresh = false
                try {
                    return exchange(refresh)
                } catch (e: IOException) {
                    if (e is Status && e.code == 401 && !refreshed) {
                        refreshed = true
                        forceRefresh = true
                        continue
                    }
                    // No retry on permission, usage, lost responses, or refresh uncertainty.
                    if (retried || !current()) throw e
                    val delayMs = when {
                        e is Status && e.code == 503 -> when (e.retryAfter?.trim()) {
                            null, "0" -> 650L
                            "1", "2" -> e.retryAfter.trim().toLong() * 1000L
                            else -> throw e
                        }
                        !refresh && (e is java.net.UnknownHostException || e is java.net.ConnectException) -> 650L
                        else -> throw e
                    }
                    retried = true
                    pause(delayMs)
                }
            }
            throw SolOpenAiPkceLogin.AccountChangedException()
        }

        fun authorize(request: HttpsURLConnection, credentials: SolChatCredentials) {
            if (credentials.token.isBlank()) throw IOException("Sign-in required")
            request.setRequestProperty("Authorization", "Bearer ${credentials.token}")
            if (!credentials.accountId.isNullOrBlank()) {
                request.setRequestProperty("ChatGPT-Account-Id", credentials.accountId)
            }
        }

        fun buildOffer(
            sdp: String,
            platform: Platform = DEFAULT_PLATFORM,
            ink: Boolean = true,
        ): JSONObject {
            val drawing = JSONArray()
            if (ink) {
                drawing.put("ink")
                drawing.put("annotations.clear")
            }
            val computer = JSONObject()
                .put("platform", platform.wire)
                .put("reasoning_effort", "low")
                .put("command_extensions", JSONArray().put("hangup"))
                .put(
                    "timing",
                    JSONObject()
                        .put("sleep_mode", "relative")
                        .put("client_monotonic", true)
                        .put("client_action_freshness", true),
                )
                .put(
                    "keyboard",
                    JSONObject()
                        .put("keys", JSONArray())
                        .put("symbolic_hotkeys", JSONArray()),
                )
                .put("drawing", JSONObject().put("supported", drawing))
                .put("previews", JSONArray())
            return JSONObject()
                .put(
                    "session",
                    JSONObject()
                        .put("type", "skydive")
                        .put("computer", computer)
                        .put("input", JSONArray()),
                )
                .put(
                    "transport",
                    JSONObject()
                        .put("type", "webrtc")
                        .put("dcid", 0)
                        .put("sdp", sdp),
                )
        }

        fun parseAnswer(body: JSONObject): Answer {
            val session = body.getJSONObject("session")
            val transport = body.getJSONObject("transport")
            val dcidOk = !transport.has("dcid") || transport.optInt("dcid", -1) == 0
            val id = session.optString("id", "")
            val sdp = transport.optString("sdp", "")
            if (transport.optString("type") != "webrtc" || !dcidOk ||
                id.isBlank() || id.length > 256 || !sdp.startsWith("v=0")
            ) {
                throw IOException("Invalid Skydive answer")
            }
            return Answer(id, sdp, "skydive")
        }
    }
}
