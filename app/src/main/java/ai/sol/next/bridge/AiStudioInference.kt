// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.InterruptedIOException

/** One budget per inference, including protocol negotiation. Never replay a stream or a lost POST. */
internal class AiStudioInference {
    var retries = 0
        private set

    fun send(
        request: Request,
        current: () -> Boolean,
        pause: (Long) -> Unit = Thread::sleep,
        execute: (Request) -> Response,
    ): Response {
        if (request.method != "POST" || !official(request.url.toString()) ||
            !generation.matches(request.url.encodedPath)) return execute(request)
        while (true) {
            val response = execute(request)
            // Retry only a completed upstream overload/gateway response. A transport failure
            // may have reached inference, so replaying it could duplicate a generation.
            // Mobile chat bodies carry explicit one-shot semantics so that transport
            // recovery cannot replay a prompt after an ambiguous delivery. The HTTP
            // gateway response is completed, but the RequestBody still owns that
            // safety boundary and must not be consumed a second time.
            if (response.code !in setOf(502, 503, 504) || retries >= 2 || request.body?.isOneShot() == true)
                return response
            val retryAfter = response.header("Retry-After")
            val delayMs = if (retryAfter == null) {
                if (retries == 0) 600L else 1_600L
            } else {
                // Do not shorten a provider's wait or guess when it supplied an HTTP date.
                val seconds = retryAfter.trim().toLongOrNull()?.takeIf { it in 0L..3L } ?: return response
                (seconds * 1000L).coerceAtLeast(300L)
            }
            response.close()
            if (!current()) throw InterruptedIOException()
            try {
                pause(delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            if (!current()) throw InterruptedIOException()
            retries++
        }
    }

    companion object {
        private val generation = Regex("/v1(?:beta)?/(?:openai/chat/completions|models/[A-Za-z0-9._-]+:(?:streamGenerateContent|generateContent))")
        private val safeModel = Regex("(?:models/)?gemini-[A-Za-z0-9._-]{1,72}")
        private fun official(url: String): Boolean = url.toHttpUrlOrNull()?.run {
            isHttps && host == "generativelanguage.googleapis.com" && port == 443 &&
                username.isEmpty() && password.isEmpty()
        } == true

        fun isStudio(base: String): Boolean = official(SolProviderGateway.normalizeGatewayBaseUrl(base))
        fun nativeBase(base: String): String {
            val clean = SolProviderGateway.normalizeGatewayBaseUrl(base)
            if (!official(clean)) return base.trimEnd('/')
            return if (clean.toHttpUrlOrNull()?.encodedPath == "/openai")
                "https://generativelanguage.googleapis.com/v1beta" else clean.removeSuffix("/openai")
        }

        // The Gemini and OpenAI shapes use different paths even on the same host.
        fun chatBase(base: String): String {
            val clean = SolProviderGateway.normalizeGatewayBaseUrl(base)
            if (!official(clean)) return clean
            return when (clean.toHttpUrlOrNull()?.encodedPath) {
                "/v1", "/v1beta", "/v1/openai", "/openai" ->
                    "https://generativelanguage.googleapis.com/v1beta/openai"
                else -> clean
            }
        }

        fun levelModel(model: String) = model.startsWith("gemini-3") ||
            model.startsWith("gemini-4-") || model.startsWith("gemini-helium")

        // Keep unsupported controls off the wire. An unnecessary 400 is especially
        // expensive on the first mobile request and may disable thinking for later turns.
        fun effort(model: String, requested: String): String {
            val bare = ai.sol.next.core.v2.SolAnyModelMasterEngine.normalizeBareModelId(model)
            val value = when (requested.lowercase()) {
                "xhigh", "extra_high", "max", "ultra", "persistent" -> "xhigh"
                "none", "off", "0" -> "none"
                else -> requested.lowercase()
            }
            if (bare.startsWith("gemini-2.5")) return when {
                value == "none" && bare.startsWith("gemini-2.5-pro") -> "minimal"
                value == "xhigh" -> "high"
                else -> value
            }
            if (!levelModel(bare)) return value
            val helium = bare.startsWith("gemini-helium")
            return when (value) {
                "none", "minimal" -> if (!helium && (bare.startsWith("gemini-4-") ||
                    bare.startsWith("gemini-3.8-flash") || bare.contains("-pro"))) "low" else "minimal"
                "xhigh" -> if (helium || bare.startsWith("gemini-4-neon") ||
                    bare.startsWith("gemini-4-hydrogen")) "xhigh" else "high"
                "medium" -> if (bare.startsWith("gemini-3-pro")) "high" else "medium"
                else -> value
            }
        }

        // Use only a fixed, non-sensitive category in errors; upstream messages can echo
        // tool arguments, image data or API keys. Never mistake a signature error for a
        // rejection of thinking settings and re-submit the same broken conversation.
        fun rejectsThinking(body: String): Boolean {
            val message = body.lowercase().replace("_", "")
            if ("thoughtsignature" in message || "thought signature" in message ||
                "functiondeclarations" in message) return false
            return listOf("thinkingconfig", "thinkingbudget", "thinkinglevel", "includethoughts",
                "thinking is not supported", "does not support thinking", "thinking budget",
                "thinking level", "thinking mode is not supported").any { it in message }
        }

        fun rejection(body: String): String? {
            val message = body.lowercase().replace("_", "")
            return when {
                "apikeyinvalid" in message || "api key not valid" in message -> "密钥无效，请在模型设置中重新填写 Google AI Studio 密钥。"
                "user location is not supported" in message -> "当前地区不支持该 Google AI Studio 服务。"
                "thoughtsignature" in message || "thought signature" in message ->
                    "工具调用的思考签名缺失或不匹配，请先核对操作结果，再开启新对话。"
                "functiondeclarations" in message || "parametersjsonschema" in message ->
                    "Google 拒绝了工具的参数定义，请检查当前启用的工具。"
                "functionresponse" in message || "function response" in message ->
                    "工具结果与上一轮调用不匹配，请核对任务进度。"
                rejectsThinking(body) || "reasoningeffort" in message -> "当前模型不支持所选思考设置。"
                else -> null
            }
        }

        // Only an upstream HTTP response has a status. Local IO errors also map to 502/504 at the proxy.
        fun message(model: String, code: Int?, retries: Int, original: String): String {
            val label = model.takeIf { safeModel.matches(it) }?.removePrefix("models/")?.let { " · $it" }.orEmpty()
            val reason = when (code) {
                502, 503, 504 -> "Google 暂时无法处理请求（HTTP $code）。" +
                    (if (retries > 0) "已重试 ${retries} 次。" else "") +
                    "请稍后再试，或在模型设置中获取可用模型并选择“对话”。"
                404 -> "模型或接口不可用（HTTP 404）。请获取可用模型，核对完整模型 ID 和协议。"
                429 -> "请求受限（HTTP 429）。请检查 AI Studio 配额或稍后再试。"
                else -> original
            }
            val detail = if (retries > 0 && code !in setOf(502, 503, 504)) {
                "此前已重试 $retries 次。" + reason.replace("本次请求未自动重发", "此后未再自动重发")
            } else reason
            return "Google AI Studio$label · $detail"
        }
    }
}
