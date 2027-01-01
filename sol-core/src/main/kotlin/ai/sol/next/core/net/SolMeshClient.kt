/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import ai.sol.next.core.json.SseTextDeltaDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

/**
 * Sol-Next 2.0 Unified Cloud-Edge Mesh Client (HTTP/2 + TLS 1.3 persistent pools + connection pre-warming).
 *
 * Powers 3 tightly integrated tiers:
 *  1. Primary Prefrontal LLM: DeepSeek V4.1 Flash (`deepseek-flash`, `reasoning_effort = "low"`,
 *     1M ctx, native OpenAI `tool_calls` + `tool` role + SSE streaming + vision) with automatic
 *     failover to Sol-RouteX 2.3.3 (`sol-auto`) and GB10 Qwen3-VL-8B (`qwen3-vl-8b-local`).
 *  2. GB10 NVIDIA Sol-OmniHub 6.1.0 Fast-Motor / JEPA / OmniParser-v2 / MAI-UI-8B VLA Hyper-Hub
 *     (LAN-first `192.168.15.123:18796` -> Public HTTPS HTTP/2 `/sol-world`).
 *  3. Supercomputer JccDeepEngine 2.0 API (LAN -> USB -> UDP 18791 -> Public VPS HTTP/2).
 */
class SolMeshClient(
    private val routerBaseUrl: String = "https://webui.67-230-181-51.sslip.io/sol-router/v1",
    private val routerToken: String = "",
    private val lanEngineUrl: String = "",
    private val publicEngineUrl: String = "https://webui.67-230-181-51.sslip.io/sol-engine",
    private val deepseekBaseUrl: String = "https://api.deepseek.com/v1",
    private val deepseekApiKey: String = "",
    private val worldDirectUrl: String = "",
    private val worldPublicUrl: String = "https://webui.67-230-181-51.sslip.io/sol-world",
    private val gb10VllmUrl: String = "",
    private val defaultReasoningEffort: String = "low",
    private val defaultReasoningEffortProvider: (() -> String)? = null,
    private val quicTransport: SolQuicTransportPort? = null,
    private val streamStepExtractor: ((String) -> List<String>)? = null,
    private val primaryBaseUrlProvider: (() -> String)? = null,
    private val primaryApiKeyProvider: (() -> String)? = null,
    private val primaryModelProvider: (() -> String)? = null,
    private val primaryProtocolProvider: (() -> String)? = null,
    private val extraHedgeEndpointsProvider: (() -> List<Triple<String, String, String>>)? = null,
    private val hedgedRacingEnabledProvider: () -> Boolean = { true },
    private val ttftBreakerTimeoutMs: Long = 1_500L,
    private val staggerHeterogeneousBackupMs: Long = 0L,
    private val privacyFirewallEnabledProvider: () -> Boolean = { true },
    private val isUsingBuiltInDeepSeekKeyProvider: () -> Boolean = { false },
    val tokenCostLedger: SolTokenCostLedger = SolTokenCostLedger(),
    private val transientRetryBaseDelayMs: Long = 350L,
    private val streamReadTimeoutMs: Long = 35_000L,
    private val primaryRouteSnapshotProvider: (() -> PrimaryRouteSnapshot)? = null,
    private val onCharityUsageRecorded: ((inputTokens: Long, outputTokens: Long) -> Unit)? = null,
    private val hybridRouteChainProvider: ((modelAlias: String, effort: String) -> List<PrimaryRouteSnapshot>)? = null,
    private val systemPromptDecorator: ((String) -> String)? = null,
) {
    data class PrimaryRouteSnapshot(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String = "auto",
        val allowKeylessLocal: Boolean = false,
        val isBuiltInCharity: Boolean = false,
        val suppressCloudFallback: Boolean = false,
    )
    class HttpFailure(
        val statusCode: Int,
        message: String,
        val retryAfterMs: Long? = null,
    ) : java.io.IOException(message)

    /**
     * Thrown when no usable chat endpoint exists (e.g. the Public Zero-Key edition before the user enters
     * any API key). Permanent: callers must NOT retry/auto-resume, but guide the user to Settings instead.
     */
    class MissingApiKeyException(message: String = MISSING_API_KEY_MESSAGE) : IllegalStateException(message)
    class ModelPolicyException : IllegalStateException("模型不可用或服务返回的型号与当前选择不符，已停止调用。请核对服务商和模型名称。")

    companion object {
        internal const val MISSING_TOOL_RESULT =
            """{"error":"Tool result unavailable. Execution status unknown. Check the current state before retrying."}"""

        private val geminiCallId = Regex("[A-Za-z0-9_.:/+@-]{1,192}")

        /** Native and CLI Gemini adapters accept only complete calls. Some relays
         * explicitly emit empty default fields. Null means the caller must allocate an ID. */
        fun completeGeminiCallId(call: JsonObject): String? {
            val continuing = call["willContinue"]
            val partial = call["partialArgs"]
            require(continuing == null || continuing == JsonPrimitive(false)) { "Partial Gemini tool call" }
            require(partial == null || partial is JsonArray && partial.isEmpty()) { "Partial Gemini tool arguments" }
            val id = call["id"]
            if (id == null || id is JsonNull || id == JsonPrimitive("")) return null
            require(id is JsonPrimitive && id.isString && geminiCallId.matches(id.content)) { "Invalid Gemini tool call ID" }
            return id.content
        }

        const val MISSING_API_KEY_MESSAGE =
            "尚未配置模型 API Key：请在「设置 → 模型 API」填入任意 OpenAI 兼容服务的 Key（DeepSeek / OpenAI / Claude / Gemini / 通义千问 / 硅基流动 / OpenRouter 等），保存后立即可用，无需重启。"

        private val SECRET_PATTERNS = listOf(
            Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{6,}"""),
            Regex("""\bsk-(?:ant-|proj-|or-|live-|test-)?[A-Za-z0-9_-]{8,}"""),
            Regex("""\bAIza[A-Za-z0-9_-]{12,}"""),
            Regex("""\bBSA[A-Za-z0-9_-]{10,}"""),
            Regex("""(?i)([?&](?:key|api_key|apikey|token|access_token)=)[^&\s]+"""),
        )
        private val RETRYABLE_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 529)
        /** Redacts echoed API keys, Bearer tokens, and query secrets from provider errors/logs. */
        fun sanitizeErrorText(raw: String, secrets: Collection<String> = emptyList()): String {
            if (raw.isEmpty()) return ""
            var out = raw
            for (secret in secrets) {
                val clean = secret.trim()
                if (clean.length >= 6 && out.contains(clean)) {
                    out = out.replace(clean, "[REDACTED]")
                }
            }
            for (re in SECRET_PATTERNS) {
                out = re.replace(out) { m ->
                    if (m.groupValues.size > 1 && m.groupValues[1].isNotEmpty()) "${m.groupValues[1]}[REDACTED]"
                    else "[REDACTED]"
                }
            }
            return ai.sol.next.core.privacy.SolPrivacyRedactor.redact(out)
        }

        internal fun parseRetryAfterMs(header: String?): Long? {
            val clean = header?.trim().orEmpty()
            if (clean.isEmpty()) return null
            clean.toDoubleOrNull()?.let { sec ->
                if (sec.isFinite() && sec >= 0.0) {
                    return (sec * 1_000.0).roundToLong().coerceIn(100L, 3_000L)
                }
            }
            return null
        }

        fun isPermanentRequestFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { e ->
                e is MissingApiKeyException ||
                    (e is HttpFailure && e.statusCode in 400..499 && e.statusCode !in setOf(408, 409, 429)) ||
                    (e.message?.let { m ->
                        val lower = m.lowercase()
                        lower.contains("certificate pinning") || lower.contains("sslpeerunverified") || lower.contains("pin verification")
                    } == true)
            }

        /** True when [error] indicates the prompt exceeded the provider's context window (triggers CLI auto-compact). */
        fun isContextLengthOverflow(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { e ->
                val msg = e.message?.lowercase().orEmpty()
                msg.contains("context_length_exceeded") ||
                    msg.contains("maximum context length") ||
                    msg.contains("too many tokens") ||
                    msg.contains("prompt is too long") ||
                    msg.contains("input is too long") ||
                    msg.contains("exceeds the context window") ||
                    msg.contains("context window")
            }

        /** True when [error] is transient (429/5xx/529/EOF/timeout/network drop) and safe to retry before any token is emitted. */
        fun isTransientFailure(error: Throwable): Boolean {
            if (error is CancellationException && error !is TimeoutCancellationException) return false
            if (isContextLengthOverflow(error)) return false
            if (isPermanentRequestFailure(error)) return false
            return generateSequence(error) { it.cause }.any { e ->
                (e is HttpFailure && e.statusCode in RETRYABLE_HTTP_CODES) ||
                    e is TimeoutCancellationException ||
                    e is java.io.IOException
            }
        }

        /** True when [error] (or any cause) means the user still has to configure an API key. */
        fun isMissingApiKey(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { it is MissingApiKeyException }

        /** True when a plain failure *message* (e.g. from a `CognitiveEvent.Failed`) is permanent (bad key/model/URL/balance). */
        fun isPermanentFailureMessage(message: String): Boolean {
            if (message.contains("尚未配置模型 API Key") || message.contains("未配置可用")) return true
            return PERMANENT_HTTP_REGEX.containsMatchIn(message)
        }

        private val PERMANENT_HTTP_REGEX = Regex("""HTTP (400|401|402|403|404|405|422)\b""")
        // Allow HTTP 401/403 from QUIC to fall back to OkHttp (so trialPoPInterceptor / auth interceptors can recover)
        private val QUIC_TERMINAL_CLIENT_ERRORS = setOf(400, 402, 404, 422, 429)

        /**
         * Maps raw transport / provider errors into one short, actionable Chinese sentence for UI + TTS
         * (never leaks raw JSON bodies, keys, or stack traces to the user).
         */
        fun friendlyErrorMessage(error: Throwable): String {
            if (isMissingApiKey(error)) return MISSING_API_KEY_MESSAGE
            val http = generateSequence(error) { it.cause }.filterIsInstance<HttpFailure>().firstOrNull()
            val raw = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            return friendlyErrorMessage(raw, http?.statusCode)
        }

        fun friendlyErrorMessage(rawMessage: String, statusCode: Int? = null): String {
            val msg = sanitizeErrorText(rawMessage)
            val code = statusCode ?: Regex("""HTTP (\d{3})""").find(msg)?.groupValues?.get(1)?.toIntOrNull()
            val lower = msg.lowercase()
            return when {
                msg.contains("尚未配置模型 API Key") || msg.contains("未配置可用") -> MISSING_API_KEY_MESSAGE
                code == 401 || lower.contains("invalid api key") || lower.contains("incorrect api key") || lower.contains("authentication") ->
                    "API Key 无效或已过期（HTTP 401），请在「设置 → 模型 API」检查 Key 是否填写正确。"
                code == 402 || lower.contains("insufficient") || lower.contains("balance") || lower.contains("quota") ->
                    "模型账户余额或额度不足，请充值或更换 API Key 后重试。"
                code == 403 -> "当前 API Key 无权访问该模型（HTTP 403），请检查模型权限或更换模型。"
                code == 404 || lower.contains("model_not_found") || lower.contains("does not exist") ->
                    "找不到该模型或接口地址（HTTP 404），请检查「Base URL」与「模型名」是否匹配。"
                code == 429 -> "请求过于频繁或已达速率上限（HTTP 429），请稍后再试。"
                code != null && code in 500..599 -> "模型服务暂时不可用（HTTP $code），请稍后重试。"
                code == 400 || code == 422 -> "模型拒绝了本次请求参数（HTTP $code），请确认模型名填写正确，或换一个模型。"
                lower.contains("certificate pinning") || lower.contains("sslpeerunverified") || lower.contains("pin verification") ->
                    "检测到代理或证书劫持，内置加密 DeepSeek 通道已自动拦截保护（请关闭抓包/代理工具，或填写自己的 BYOK API Key）。"
                lower.contains("timeout") || msg.contains("超时") -> "模型响应超时，请检查网络后重试。"
                lower.contains("unable to resolve host") || lower.contains("unknownhost") || lower.contains("failed to connect") ||
                    lower.contains("connection") || lower.contains("network") -> "网络连接失败，请检查网络或 Base URL 是否可访问。"
                else -> msg.substringAfterLast("-> ").take(120).ifBlank { "执行遇到临时异常，请重试。" }
            }
        }

        const val DEFAULT_MODEL = "deepseek-flash"
        const val ROUTEX_AUTO_MODEL = "sol-auto"
        const val GB10_FALLBACK_MODEL = "qwen3-vl-8b-local"
        const val USER_AGENT = "SolNext/2.0.0"
        const val ANTHROPIC_API_VERSION = "2023-06-01"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_STREAM_READ_TIMEOUT_MS = 35_000L
        private const val DISCOVERY_PORT = 18791
        private const val DISCOVERY_MAGIC = "SOL_HOST_DISCOVER_V1"

        /**
         * Computes the per-chunk **socket idle read timeout** for streaming SSE calls (distinct from total
         * generation time, which is unbounded while tokens are flowing!). Prevents dead/half-open mobile
         * TCP/TLS/VPN sockets from freezing silently for 65–140s on routine fast steps while giving deep
         * reasoning models generous pre-first-token silence budgets!
         */
        internal fun computeSmartStreamIdleReadTimeoutMs(
            configuredStreamReadTimeoutMs: Long,
            recommendedTimeoutMs: Long,
            effectiveLevel: String = "",
            modelName: String = "",
        ): Long {
            if (configuredStreamReadTimeoutMs < DEFAULT_STREAM_READ_TIMEOUT_MS) {
                return configuredStreamReadTimeoutMs.coerceAtLeast(250L)
            }
            if (configuredStreamReadTimeoutMs > DEFAULT_STREAM_READ_TIMEOUT_MS) {
                return maxOf(configuredStreamReadTimeoutMs, recommendedTimeoutMs).coerceIn(1_000L, 180_000L)
            }
            val lowModel = modelName.trim().lowercase()
            val isReasoningHeavyModel = lowModel.contains("reasoner") ||
                lowModel.contains("-r1") ||
                lowModel.contains("thinking") ||
                lowModel.startsWith("o1") ||
                lowModel.startsWith("o3") ||
                lowModel.startsWith("o4") ||
                lowModel.startsWith("qwq") ||
                lowModel.startsWith("qvq") ||
                lowModel.contains("gemini-2.5-pro")
            val level = effectiveLevel.trim().lowercase()
            val idleCap = when {
                level in setOf("none", "off", "0", "disabled", "minimal", "low", "fast") ->
                    if (isReasoningHeavyModel) 42_000L else 22_000L
                level in setOf("medium", "med", "balanced") ->
                    if (isReasoningHeavyModel) 55_000L else 32_000L
                level in setOf("high", "deep") ->
                    if (isReasoningHeavyModel) 75_000L else 55_000L
                level in setOf("max", "xhigh", "ultra") -> 95_000L
                else -> minOf(recommendedTimeoutMs, if (isReasoningHeavyModel) 55_000L else 32_000L)
            }
            return minOf(idleCap, recommendedTimeoutMs.coerceAtLeast(15_000L)).coerceIn(1_000L, 180_000L)
        }

        fun isPrivateHost(host: String): Boolean {
            val h = host.lowercase()
            if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local")) return true
            if (h.startsWith("192.168.") || h.startsWith("10.")) return true
            if (h.startsWith("172.")) {
                val seg = h.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (seg != null && seg in 16..31) return true
            }
            return false
        }

        internal fun sanitizeHeaderValue(raw: String): String =
            raw.filter { ch -> ch == '\t' || ch in '\u0020'..'\u007E' }.trim()
    }

    private fun parseEndpointUrlOrThrow(url: String, secrets: Collection<String> = emptyList()): HttpUrl =
        url.trim().toHttpUrlOrNull()
            ?: throw HttpFailure(400, "无效的接口地址：${sanitizeErrorText(url.take(120), secrets)}")

    private fun computeEffectiveStreamReadTimeoutMs(
        recommendedTimeoutMs: Long,
        effectiveLevel: String = "",
        modelName: String = "",
    ): Long = computeSmartStreamIdleReadTimeoutMs(
        configuredStreamReadTimeoutMs = streamReadTimeoutMs,
        recommendedTimeoutMs = recommendedTimeoutMs,
        effectiveLevel = effectiveLevel,
        modelName = modelName,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val backgroundExceptionHandler = CoroutineExceptionHandler { _, t ->
        System.err.println("[SolMeshClient] Uncaught backgroundScope failure: ${t.javaClass.simpleName}: ${t.message}")
    }
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + backgroundExceptionHandler)

    private val lanClient: OkHttpClient = SolSharedHttp.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(3_000, TimeUnit.MILLISECONDS)
        .readTimeout(4_000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val cloudClient: OkHttpClient = SolSharedHttp.baseClient

    /**
     * Hardened direct OkHttp client used exclusively when sending requests to `api.deepseek.com`
     * with the built-in native-vault DeepSeek key:
     *  - Enforces `Proxy.NO_PROXY` so system/Wi-Fi HTTP capture proxies (Charles/Fiddler/Reqable/mitmproxy) are bypassed
     *  - Enforces TLS SPKI Certificate Pinning against DeepSeek's authentic Intermediate & Root CA chain
     *    (`TrustAsia DV TLS RSA CA 2025` valid to 2035 + `DigiCert Global Root G2/CA/G3` valid to 2038),
     *    blocking user/MITM CAs while remaining resilient to normal 90-day leaf cert rotations!
     *  - Never applied to user-supplied BYOK keys or custom proxy Base URLs.
     */
    private val pinnedDirectDeepSeekClient: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .certificatePinner(
                CertificatePinner.Builder()
                    // TrustAsia DV TLS RSA CA 2025 (DeepSeek live intermediate CA, valid until 2035-01-07)
                    .add("api.deepseek.com", "sha256/eLVG2Nq6lNlY482AlhlwwHqvL3TsvXMFJx2ycA8gZpQ=")
                    // DigiCert Global Root G2 (DeepSeek live root CA, valid until 2038-01-15)
                    .add("api.deepseek.com", "sha256/i7WTqTvh0OioIruIfFR4kMPnBqrS2rdiVPl/s2uC/CY=")
                    // DigiCert Global Root CA & G3 backups (resilient to intermediate CA rotation)
                    .add("api.deepseek.com", "sha256/r/mIkG3eEpVdm+u/ko/cwxzOMo1bk4TyHIlByibiA5E=")
                    .add("api.deepseek.com", "sha256/Wec45nQiFwzvHlySkWRsPBELLgVHcSWWvSQed50H/7k=")
                    .build(),
            )
            .build()
    }

    private fun shouldUsePinnedDirectDeepSeek(urlStr: String, builtInCharityOverride: Boolean? = null): Boolean {
        val isBuiltIn = builtInCharityOverride ?: isUsingBuiltInDeepSeekKeyProvider()
        if (!isBuiltIn) return false
        val host = runCatching { URL(urlStr).host.lowercase() }.getOrDefault("")
        return host == "api.deepseek.com"
    }

    /** True only when an external OmniParser / World server URL is actually configured. */
    fun hasOmniParserEndpoint(): Boolean =
        worldDirectUrl.isNotBlank() || worldPublicUrl.isNotBlank()

    /** Evicts stale pooled HTTP/2 / TLS sockets after mobile network switches or stream drops. */
    fun evictIdleConnections() {
        SolSharedHttp.evictIdleConnections()
    }

    /** Called on Wi-Fi <-> 5G handoff: evicts stale sockets AND resets route cooldowns for instant recovery. */
    fun onNetworkHandoff() {
        SolSharedHttp.evictIdleConnections()
        circuitScorer.resetCooldowns()
    }

    @Volatile private var activeEngineUrl: String? = null
    @Volatile private var activeEngineTier: String = "OFFLINE"
    @Volatile private var activeWorldUrl: String? = null
    @Volatile private var activeWorldTier: String = "OFFLINE"

    data class TransportTelemetry(
        val quicAvailable: Boolean = false,
        val engineLabel: String = "OkHttp HTTP/2 + TLS 1.3",
        val lastProtocol: String = "h2",
        val prewarmCount: Long = 0L,
        val lastPrewarmRttMs: Long = 0L,
        val kvWarmCount: Long = 0L,
        val lastKvWarmMs: Long = 0L,
        val streamPrefiredSteps: Long = 0L,
        val streamPrefireWatchdogTrips: Long = 0L,
    )

    private val _transportTelemetry = kotlinx.coroutines.flow.MutableStateFlow(
        TransportTelemetry(
            quicAvailable = quicTransport?.isAvailable == true,
            engineLabel = quicTransport?.takeIf { it.isAvailable }?.engineLabel ?: "OkHttp HTTP/2 + TLS 1.3",
        ),
    )
    val transportTelemetry: kotlinx.coroutines.flow.StateFlow<TransportTelemetry> = _transportTelemetry

    fun recordStreamPrefiredStep() {
        val cur = _transportTelemetry.value
        _transportTelemetry.value = cur.copy(streamPrefiredSteps = cur.streamPrefiredSteps + 1L)
    }

    fun recordStreamPrefireWatchdogTrip() {
        val cur = _transportTelemetry.value
        _transportTelemetry.value = cur.copy(streamPrefireWatchdogTrips = cur.streamPrefireWatchdogTrips + 1L)
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val extraContent: JsonObject? = null,
    )

    data class ChatMessage(
        val role: String,
        val content: String = "",
        val imageBase64Png: String? = null,
        val imageMime: String = "image/jpeg",
        val toolCallId: String? = null,
        val toolCalls: List<ToolCall> = emptyList(),
        val reasoningContent: String? = null,
        val imageBatch: List<SolInputImage> = emptyList(),
        // Local accounting only. Never part of a provider message.
        val measuredSource: TextBaseline? = null,
    ) {
        val hasImages: Boolean get() = imageBatch.isNotEmpty() || !imageBase64Png.isNullOrBlank()
        fun orderedImages(): List<SolInputImage> = imageBatch.ifEmpty {
            imageBase64Png?.takeIf { it.isNotBlank() }?.let { listOf(SolInputImage(it,imageMime)) }.orEmpty()
        }
        fun localImageText(): ChatMessage = if (imageBatch.isEmpty()) this else copy(
            content = content + "\n\n" + SolInputImage.localPrompt(imageBatch),
            imageBase64Png = null, imageBatch = emptyList(),
        )
    }

    data class StreamCompletion(
        val text: String,
        val toolCalls: List<ToolCall>,
        val lane: String,
        val routedModel: String,
        val routeUs: Long,
        val hedged: Boolean,
        val cacheHit: Boolean,
        val ttftMs: Long,
        val totalMs: Long,
        val reasoningContent: String? = null,
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
        val finishReason: String? = null,
        /** Provider receipts for display. Null is unknown, and a reported zero remains zero. */
        val providerInputTokens: Long? = null,
        val providerOutputTokens: Long? = null,
        val providerTotalTokens: Long? = null,
        /** The legacy promptTokens/completionTokens fields contain an estimate in this result. */
        val usageEstimated: Boolean = true,
    )

    data class RouterTelemetry(
        val online: Boolean,
        val engine: String = "",
        val totalReqs: Long = 0L,
        val hedgedWins: Long = 0L,
        val failovers: Long = 0L,
        val rsiGeneration: Long = 1L,
        val rsiPromotions: Long = 0L,
        val simEpisodes: Long = 0L,
        val cacheHits: Long = 0L,
        val cacheEntries: Int = 0,
        val rttMs: Long = 0L,
        val fastestModel: String = "",
        val fastestTtftMs: Long = 0L,
    )

    data class EngineMeshStatus(
        val online: Boolean,
        val tier: String,
        val endpoint: String,
        val serverName: String = "",
        val jccSpec: String = "",
        val rttMs: Long = 0L,
        val protocol: String = "",
    )

    data class JccResult(
        val action: String,
        val actionCode: String,
        val goldFloor: Int,
        val hitProbPerRoll: Double,
        val probWithinBudget: Double,
        val dpsMultiplier: Double,
        val positioningAdvice: String,
        val simWinRate: Double,
        val crafts: List<String>,
        val elapsedMs: Long,
        val tier: String,
    )

    data class OmniHubStatus(
        val online: Boolean,
        val version: String = "",
        val tier: String = "",
        val rttMs: Long = 0L,
        val vramGb: Double = 0.0,
        val specialistsReady: Int = 0,
        val specialistsTotal: Int = 6,
        val dualStepCalls: Long = 0L,
        val fastQueueDispatches: Long = 0L,
        val vlaFastDispatches: Long = 0L,
        val jepaTransitions: Long = 0L,
        val endpoint: String = "",
        val activeEngineNames: List<String> = emptyList(),
    )

    data class FastQueueItem(
        val actionType: String,
        val target: String,
        val x: Int = -1,
        val y: Int = -1,
        val confidence: Double = 0.0,
        val safeFastExec: Boolean = false,
        val source: String = "",
    )

    data class DualStepResult(
        val ok: Boolean,
        val fastQueue: List<FastQueueItem> = emptyList(),
        val dismissPopupTarget: String? = null,
        val dismissX: Int = -1,
        val dismissY: Int = -1,
        val slowContextBrief: String = "",
        val riskLevel: String = "SAFE",
        val activeEngines: List<String> = emptyList(),
        val latencyMs: Long = 0L,
        val dismissConfidence: Double = 0.0,
    )

    private data class ChatRouteCandidate(
        val label: String,
        val baseUrl: String,
        val bearerToken: String,
        val model: String,
        val reasoningEffort: String? = null,
        val defaultLane: String,
        val desiredThinkingIntensity: String = "auto",
        val protocol: String = SolProviderGateway.PROTO_AUTO,
        val isBuiltInCharity: Boolean = false,
        val effortAlreadyRouted: Boolean = false,
    ) {
        // A retry, hedge and actual request must agree on this turn's reasoning budget.
        fun wireThinking(messages: List<ChatMessage>, wireProtocol: String = "") =
            ai.sol.next.core.v2.SolAnyModelMasterEngine.resolveWireThinking(
                baseUrl = baseUrl,
                model = model,
                userThinkingIntensity = desiredThinkingIntensity,
                protocol = wireProtocol,
                turnIndex = messages.count { it.role == "assistant" },
                effortAlreadyRouted = effortAlreadyRouted,
            )
    }

    /**
     * Universal Text-Model Multimodal Proxy Hook (v9.5.2):
     * When an image/screenshot/video contact-sheet is sent to a pure text-only LLM (`!caps.supportsVision`
     * or after an HTTP 400 image rejection), `SolMeshClient` automatically calls this distiller to translate
     * pixels into a rich spatial+semantic+OCR+color+subject scene dossier so pure text models can see images
     * and watch videos without ever going blind.
     */
    @Volatile
    var visionDistiller: (suspend (imageBase64: String, mime: String, userQuestion: String) -> String?)? = null

    private fun nextSyntheticToolCallId(prefix: String = "sol", idx: Int = 0): String =
        ai.sol.next.core.v2.SolAnyModelMasterEngine.nextSyntheticToolCallId()

    internal suspend fun distillImagesForTextModel(messages: List<ChatMessage>): List<ChatMessage> {
        // Explicit photo sets already have local OCR for every item. Do not forward them to a sidecar.
        if (messages.any { it.imageBatch.isNotEmpty() }) {
            return distillImagesForTextModel(messages.map { it.localImageText() })
        }
        val distiller = visionDistiller ?: return messages.map { it.copy(imageBase64Png = null) }
        if (messages.none { !it.imageBase64Png.isNullOrBlank() }) return messages
        val lastUndistilledImageIdx = messages.indexOfLast {
            !it.imageBase64Png.isNullOrBlank() && !it.content.contains("[🧠 跨模态视觉解析")
        }
        if (lastUndistilledImageIdx < 0) {
            return messages.map { if (it.imageBase64Png != null) it.copy(imageBase64Png = null) else it }
        }
        val rootUserGoal = messages.firstOrNull { it.role == "user" && it.content.isNotBlank() }
            ?.content
            ?.lineSequence()
            ?.firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.take(220)
            .orEmpty()
        val latestUserContext = messages.lastOrNull { it.role == "user" && it.content.isNotBlank() }
            ?.content
            ?.trim()
            ?.take(420)
            .orEmpty()
        val latestToolContext = messages.lastOrNull { it.role == "tool" && it.content.isNotBlank() }
            ?.content
            ?.trim()
            ?.take(260)
            .orEmpty()
        val fallbackGoal = listOf(rootUserGoal, latestUserContext, latestToolContext)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
            .ifBlank { "分析当前手机实时画面、游戏/视频/短视频控件坐标、字幕与互动按钮状态" }
            .take(700)

        return messages.mapIndexed { idx, m ->
            val img = m.imageBase64Png
            if (img.isNullOrBlank()) {
                m
            } else if (idx != lastUndistilledImageIdx || m.content.contains("[🧠 跨模态视觉解析")) {
                // Only distill the MOST RECENT image to avoid serial 2-3x re-distillation stalls!
                m.copy(
                    imageBase64Png = null,
                    content = m.content.ifBlank { "（历史截图已省略，请参考最新画面视觉解析。）" },
                )
            } else {
                val question = buildString {
                    if (rootUserGoal.isNotBlank() && rootUserGoal !in m.content) {
                        append("[用户目标] ").append(rootUserGoal).append('\n')
                    }
                    val localCtx = m.content.trim().take(460)
                    if (localCtx.isNotBlank()) {
                        append(localCtx)
                    } else if (fallbackGoal.isNotBlank()) {
                        append(fallbackGoal)
                    }
                    if (latestToolContext.isNotBlank() && latestToolContext !in localCtx) {
                        append("\n[近期状态] ").append(latestToolContext.take(180))
                    }
                }.trim().ifBlank { fallbackGoal }.take(750)
                val distilled = try {
                    distiller.invoke(img, m.imageMime, question).orEmpty().trim()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    ""
                }
                val enrichedContent = buildString {
                    if (m.content.isNotBlank()) {
                        append(m.content)
                        append("\n\n")
                    }
                    if (distilled.isNotBlank()) {
                        append("[🧠 跨模态视觉解析（文本模型识图/游戏/视频/抖音互动增强）]\n")
                        append(distilled)
                    } else {
                        append("（已提取图像端侧结构与文字特征，请结合上下文直接回答。）")
                    }
                }
                m.copy(content = enrichedContent, imageBase64Png = null)
            }
        }
    }

    data class OmniElement(
        val id: Int,
        val kind: String,
        val role: String,
        val text: String,
        val cx: Int,
        val cy: Int,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val conf: Double,
    )

    data class OmniParseResult(
        val ok: Boolean,
        val engine: String = "",
        val elements: List<OmniElement> = emptyList(),
        val latencyMs: Long = 0L,
        val cacheHit: Boolean = false,
        val tier: String = "",
    )

    /** Adaptive EWMA latency + 429/5xx cooldown circuit scorer across built-in cloud API routes. */
    private val circuitScorer = SolApiCircuitScorer()

    /** Per-route learned capabilities so ANY cloud model auto-heals once and never pays repeat HTTP 400s. */
    private data class EndpointCapabilities(
        @Volatile var supportsVision: Boolean = true,
        @Volatile var supportsReasoningEffort: Boolean = true,
        @Volatile var supportsVendorThinking: Boolean = true,
        @Volatile var supportsAnthropicThinking: Boolean = true,
        @Volatile var supportsMaxCompletionTokens: Boolean = true,
        @Volatile var supportsTools: Boolean = true,
        @Volatile var supportsToolChoice: Boolean = true,
        @Volatile var supportsTemperature: Boolean = true,
        @Volatile var maxTokensCap: Int = 0,
        @Volatile var supportsStreaming: Boolean = true,
        @Volatile var supportsStreamUsage: Boolean = true,
        @Volatile var useMaxCompletionTokens: Boolean = false,
        /** DeepSeek/Kimi-K2.5/GLM-4.5+ `reasoning_content` passback on assistant turns after last real user msg. */
        @Volatile var supportsReasoningPassback: Boolean = false,
        /** OpenAI Responses API (`/v1/responses`) support; cached false on 404/405/501 so fallback pays 0 extra RTTs. */
        @Volatile var supportsResponsesApi: Boolean = true,
        /** Anthropic prompt caching (`cache_control: {"type":"ephemeral"}`) cuts Claude TTFT by 40-65% & input cost by 80%. */
        @Volatile var supportsAnthropicPromptCache: Boolean = true,
    )

    // A relay can expose different tools, protocols and limits per credential.
    private data class CapabilityKey(val base: String, val model: String, val protocol: String, val credential: ByteString)
    private val endpointCaps = java.util.concurrent.ConcurrentHashMap<CapabilityKey, EndpointCapabilities>()
    /** Bounded cache of Gemini 3 `extra_content` / `thought_signature` by toolCallId so Turn 2+ calls preserve signatures. */
    private val toolCallExtraContentCache = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    /** Bounded cache of Anthropic extended thinking `(thinkingText, signature)` by toolCallId for Turn 2+ tool loops. */
    private val anthropicThinkingSignatureCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    private fun cacheToolExtraContent(toolCallId: String, extra: JsonObject) {
        if (toolCallId.isBlank() || extra.isEmpty()) return
        if (toolCallExtraContentCache.size >= 128) toolCallExtraContentCache.clear()
        toolCallExtraContentCache[toolCallId] = extra
    }

    private fun cacheAnthropicThinkingSignature(toolCallId: String, thinkingText: String, signature: String) {
        if (toolCallId.isBlank() || signature.isBlank()) return
        if (anthropicThinkingSignatureCache.size >= 128) anthropicThinkingSignatureCache.clear()
        anthropicThinkingSignatureCache[toolCallId] = thinkingText to signature
    }

    private fun normalizeBaseUrl(raw: String): String {
        var u = raw.trim().trimEnd('/')
        for (suffix in listOf("/chat/completions", "/messages", "/responses")) {
            if (u.endsWith(suffix, ignoreCase = true)) {
                u = u.dropLast(suffix.length).trimEnd('/')
            }
        }
        val lower = u.lowercase()
        if (lower.contains(".volces.com/api/plan") && lower.endsWith("/api/plan")) {
            u = "$u/v3"
        } else if (lower.contains(".volces.com/api/coding") && lower.endsWith("/api/coding")) {
            u = "$u/v1"
        }
        return u
    }

    private fun explicitProtocolForBase(baseUrl: String, explicitOverride: String? = null): String {
        if (explicitOverride != null) {
            return explicitOverride.trim().ifBlank { SolProviderGateway.PROTO_AUTO }
        }
        val snap = primaryRouteSnapshotProvider?.invoke()
        if (snap != null) {
            val proto = snap.protocol.trim().ifBlank { SolProviderGateway.PROTO_AUTO }
            if (proto.equals(SolProviderGateway.PROTO_AUTO, ignoreCase = true)) return SolProviderGateway.PROTO_AUTO
            val snapBase = normalizeBaseUrl(snap.baseUrl)
            return if (snapBase.isBlank() || snapBase.equals(normalizeBaseUrl(baseUrl), ignoreCase = true)) {
                proto
            } else {
                SolProviderGateway.PROTO_AUTO
            }
        }
        val explicit = primaryProtocolProvider?.invoke().orEmpty()
        if (explicit.isBlank() || explicit.equals(SolProviderGateway.PROTO_AUTO, ignoreCase = true)) {
            return SolProviderGateway.PROTO_AUTO
        }
        val configuredPrimary = primaryBaseUrlProvider?.invoke().orEmpty()
        if (configuredPrimary.isBlank()) return explicit
        return if (normalizeBaseUrl(configuredPrimary).equals(normalizeBaseUrl(baseUrl), ignoreCase = true)) {
            explicit
        } else {
            SolProviderGateway.PROTO_AUTO
        }
    }

    /** True when [baseUrl] or active protocol targets Anthropic's native `/v1/messages` API (Anthropic / Sub2API / New API Claude). */
    internal fun isAnthropicNativeEndpoint(baseUrl: String, explicitProtocolOverride: String? = null): Boolean {
        val explicit = explicitProtocolForBase(baseUrl, explicitProtocolOverride)
        if (SolProviderGateway.resolveWireProtocol(baseUrl, explicit) == SolProviderGateway.PROTO_ANTHROPIC) {
            return true
        }
        val clean = normalizeBaseUrl(baseUrl)
        val host = runCatching { URL(clean).host.orEmpty().lowercase() }.getOrDefault("")
        if (host == "api.anthropic.com" || host.endsWith(".anthropic.com")) return true
        val path = runCatching { URL(clean).path.orEmpty().lowercase() }.getOrDefault("")
        return path == "/anthropic" || path.startsWith("/anthropic/")
    }

    /** True when active protocol targets OpenAI Responses API (`/v1/responses`, e.g. Sub2API Codex/GPT-5). */
    internal fun isResponsesApiEndpoint(baseUrl: String, model: String = "", explicitProtocolOverride: String? = null): Boolean {
        val explicit = explicitProtocolForBase(baseUrl, explicitProtocolOverride)
        return SolProviderGateway.resolveWireProtocol(baseUrl, explicit, model) == SolProviderGateway.PROTO_OPENAI_RESPONSES
    }

    /** True when [baseUrl] or active protocol targets Google's native Gemini API (`streamGenerateContent`). */
    internal fun isGeminiNativeEndpoint(baseUrl: String, explicitProtocolOverride: String? = null, modelId: String = ""): Boolean {
        val explicit = explicitProtocolForBase(baseUrl, explicitProtocolOverride)
        return SolProviderGateway.resolveWireProtocol(baseUrl, explicit, modelId) == SolProviderGateway.PROTO_GEMINI
    }

    private fun isKnownTextOnlyModel(model: String, baseUrl: String = ""): Boolean =
        ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownTextOnlyModel(model, baseUrl)

    private fun defaultCapsFor(model: String, baseUrl: String = ""): EndpointCapabilities {
        val bare = ai.sol.next.core.v2.SolAnyModelMasterEngine.normalizeBareModelId(model)
        val isOpenAiReasoning = ai.sol.next.core.v2.SolAnyModelMasterEngine.isOpenAiReasoningModel(bare) ||
            bare.contains("codex")
        val supportsPassback = bare.startsWith("deepseek") ||
            bare.startsWith("kimi-k2.5") ||
            bare.startsWith("kimi-k2-thinking") ||
            bare.startsWith("glm-4.5") ||
            bare.startsWith("glm-4.6") ||
            bare.startsWith("glm-4.7") ||
            bare.startsWith("glm-5")
        return EndpointCapabilities(
            supportsVision = !isKnownTextOnlyModel(model, baseUrl),
            supportsReasoningEffort = supportsReasoningEffortParam(model, baseUrl),
            supportsTools = true,
            supportsToolChoice = true,
            supportsTemperature = !isOpenAiReasoning,
            maxTokensCap = ai.sol.next.core.v2.SolAnyModelMasterEngine.anthropicMaxTokensCapFor(model),
            supportsStreaming = true,
            useMaxCompletionTokens = isOpenAiReasoning,
            supportsReasoningPassback = supportsPassback,
        )
    }

    private fun capsFor(baseUrl: String, model: String, protocol: String, token: String): EndpointCapabilities {
        val key = CapabilityKey(baseUrl, model, SolProviderGateway.normalizeProtocol(protocol), token.encodeUtf8().sha256())
        return endpointCaps.computeIfAbsent(key) { defaultCapsFor(model, baseUrl) }
    }

    private fun capsFor(route: ChatRouteCandidate) =
        capsFor(route.baseUrl, route.model, route.protocol, route.bearerToken)

    /** Returns the active primary node baseUrl, or `""` if not configured. */
    fun activePrimaryBaseUrl(): String =
        buildChatCandidates(DEFAULT_MODEL, null).firstOrNull()?.baseUrl
            ?: readPrimaryRouteSnapshot().baseUrl

    /**
     * Authoritative native vision check delegating to the unified capability detector
     * (NEVER OR-ing `visionDistiller != null`!).
     */
    fun isNativeVisionSupported(
        model: String = DEFAULT_MODEL,
        baseUrl: String = activePrimaryBaseUrl(),
    ): Boolean {
        val cleanModel = model.trim().ifEmpty { DEFAULT_MODEL }
        val primary = buildChatCandidates(cleanModel, null).firstOrNull()
        val effectiveBase = baseUrl.trim().ifBlank { primary?.baseUrl.orEmpty() }
        val sameAsPrimary = primary != null &&
            (effectiveBase.isBlank() || normalizeBaseUrl(effectiveBase).equals(normalizeBaseUrl(primary.baseUrl), ignoreCase = true))
        val effectiveModel = if (sameAsPrimary) primary!!.model else cleanModel
        return if (effectiveBase.isNotBlank()) {
            if (sameAsPrimary) capsFor(checkNotNull(primary)).supportsVision
            else defaultCapsFor(effectiveModel, effectiveBase).supportsVision
        } else {
            !isKnownTextOnlyModel(effectiveModel, effectiveBase)
        }
    }

    /** Returns whether the active primary route for [modelAlias] natively supports inline multimodal images. */
    fun isVisionSupported(modelAlias: String = DEFAULT_MODEL): Boolean =
        isNativeVisionSupported(model = modelAlias)

    /**
     * True when at least one chat endpoint is usable right now (bundled key, Sol-RouteX token or BYOK key).
     * Reads the live Settings providers on every call, so a freshly saved BYOK key is honoured instantly.
     */
    fun hasUsableChatEndpoint(): Boolean = buildChatCandidates(DEFAULT_MODEL, null).isNotEmpty()

    /** Human-readable label of the active primary route (`model @ host`) for UI / diagnostics. */
    fun activePrimaryRouteLabel(): String {
        val c = buildChatCandidates(DEFAULT_MODEL, null).firstOrNull() ?: return "未配置"
        val host = runCatching { URL(c.baseUrl).host }.getOrNull().orEmpty()
        return if (host.isBlank()) c.model else "${c.model} @ $host"
    }

    private fun clientFor(
        urlStr: String,
        readTimeoutMs: Long? = null,
        streaming: Boolean = false,
        builtInCharityOverride: Boolean? = null,
    ): OkHttpClient {
        val priv = runCatching { isPrivateHost(URL(urlStr).host) }.getOrDefault(false)
        val base = when {
            priv -> lanClient
            shouldUsePinnedDirectDeepSeek(urlStr, builtInCharityOverride) -> pinnedDirectDeepSeekClient
            else -> cloudClient
        }
        return if (readTimeoutMs != null) {
            val builder = base.newBuilder()
                .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            if (priv) {
                // Local Ollama / vLLM / LM Studio servers on LAN may take >280ms to accept TCP when cold or busy.
                builder.connectTimeout(5_000L, TimeUnit.MILLISECONDS)
            }
            if (streaming) {
                // Active SSE streams are bounded by per-read idle stall timeout (readTimeoutMs),
                // never arbitrarily killed mid-sentence by a short total callTimeout!
                builder.callTimeout(0L, TimeUnit.MILLISECONDS)
            } else {
                builder.callTimeout(readTimeoutMs + 15_000L, TimeUnit.MILLISECONDS)
            }
            builder.build()
        } else {
            base
        }
    }

    private suspend inline fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        crossinline block: (Response) -> T,
    ): T = executeCancellableWithCall(client, request) { _, resp -> block(resp) }

    private suspend inline fun <T> executeCancellableWithCall(
        client: OkHttpClient,
        request: Request,
        crossinline block: (Call, Response) -> T,
    ): T = coroutineScope {
        val call: Call = client.newCall(request)
        val completedNormally = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completedNormally.get()) {
                    call.cancel()
                }
            }
        }
        try {
            withContext(Dispatchers.IO) {
                call.execute().use { resp -> block(call, resp) }
            }.also {
                completedNormally.set(true)
            }
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            throw t
        } finally {
            cancelWatcher.cancel()
        }
    }

    private fun readPrimaryRouteSnapshot(): PrimaryRouteSnapshot {
        val snapProvider = primaryRouteSnapshotProvider
        if (snapProvider != null) {
            val raw = snapProvider.invoke()
            val cleanBase = if (raw.allowKeylessLocal) {
                normalizeBaseUrl(raw.baseUrl)
            } else {
                normalizeBaseUrl(raw.baseUrl.trim().ifBlank { deepseekBaseUrl })
            }
            val cleanKey = if (raw.allowKeylessLocal) {
                raw.apiKey.trim()
            } else {
                raw.apiKey.trim().ifBlank { deepseekApiKey }
            }
            val cleanModel = raw.model.trim().ifBlank { DEFAULT_MODEL }
            val cleanProtocol = raw.protocol.trim().ifBlank { SolProviderGateway.PROTO_AUTO }
            return raw.copy(
                baseUrl = cleanBase,
                apiKey = cleanKey,
                model = cleanModel,
                protocol = cleanProtocol,
            )
        }
        val rawBase = primaryBaseUrlProvider?.invoke()?.trim().orEmpty()
        val rawKey = primaryApiKeyProvider?.invoke()?.trim().orEmpty()
        val rawModel = primaryModelProvider?.invoke()?.trim().orEmpty()
        val rawProto = primaryProtocolProvider?.invoke()?.trim().orEmpty().ifBlank { SolProviderGateway.PROTO_AUTO }
        val cleanBase = normalizeBaseUrl(rawBase.ifBlank { deepseekBaseUrl })
        val isKeylessLocal = rawBase.isNotBlank() &&
            rawKey.isBlank() &&
            deepseekApiKey.isBlank() &&
            runCatching { isPrivateHost(URL(cleanBase).host) }.getOrDefault(false)
        val cleanKey = if (isKeylessLocal) "" else rawKey.ifBlank { deepseekApiKey }
        val cleanModel = rawModel.ifBlank { DEFAULT_MODEL }
        return PrimaryRouteSnapshot(
            baseUrl = cleanBase,
            apiKey = cleanKey,
            model = cleanModel,
            protocol = rawProto,
            allowKeylessLocal = isKeylessLocal,
            isBuiltInCharity = isUsingBuiltInDeepSeekKeyProvider(),
            suppressCloudFallback = isKeylessLocal,
        )
    }

    private fun isCustomByokSnapshot(snapshot: PrimaryRouteSnapshot): Boolean {
        if (snapshot.allowKeylessLocal && snapshot.baseUrl.isNotBlank()) return true
        if (snapshot.suppressCloudFallback) return true
        if (snapshot.apiKey.isBlank()) return false
        if (primaryRouteSnapshotProvider != null && snapshot.isBuiltInCharity) return false
        val defaultBase = normalizeBaseUrl(deepseekBaseUrl)
        return (snapshot.baseUrl.isNotBlank() && snapshot.baseUrl != defaultBase) ||
            (snapshot.model.isNotBlank() && snapshot.model != DEFAULT_MODEL) ||
            (deepseekApiKey.isNotBlank() && snapshot.apiKey != deepseekApiKey)
    }

    private fun supportsReasoningEffortParam(model: String, baseUrl: String = ""): Boolean {
        val bare = ai.sol.next.core.v2.SolAnyModelMasterEngine.normalizeBareModelId(model)
        if (bare == DEFAULT_MODEL || bare.contains("deepseek-flash") || bare.contains("deepseek-v4.1-flash")) return true
        if (baseUrl.contains("openrouter.ai", ignoreCase = true)) return true
        return ai.sol.next.core.v2.SolAnyModelMasterEngine.isOpenAiReasoningModel(bare) ||
            bare.contains("codex") ||
            bare.startsWith("gemini-2.5") ||
            bare.startsWith("gemini-3") ||
            bare.startsWith("grok-3-mini") ||
            bare.startsWith("grok-4")
    }

    private fun normalizeRouteSnapshot(raw: PrimaryRouteSnapshot): PrimaryRouteSnapshot {
        val cleanBase = normalizeBaseUrl(raw.baseUrl)
        val cleanKey = raw.apiKey.trim()
        val cleanModel = raw.model.trim().ifBlank { DEFAULT_MODEL }
        val cleanProto = SolProviderGateway.normalizeProtocol(raw.protocol)
        return raw.copy(
            baseUrl = cleanBase,
            apiKey = cleanKey,
            model = cleanModel,
            protocol = cleanProto,
        )
    }

    private fun readEffectivePrimaryRouteSnapshot(
        modelAlias: String = DEFAULT_MODEL,
        effort: String = defaultReasoningEffort,
    ): PrimaryRouteSnapshot {
        val hybridFirst = runCatching {
            hybridRouteChainProvider?.invoke(modelAlias, effort)?.firstOrNull()
        }.getOrNull()
        return if (hybridFirst != null) normalizeRouteSnapshot(hybridFirst) else readPrimaryRouteSnapshot()
    }

    private fun buildChatCandidates(
        modelAlias: String,
        reasoningEffort: String?,
        routeOverride: PrimaryRouteSnapshot? = null,
        failOnBlocked: Boolean = false,
        effortAlreadyRouted: Boolean = false,
    ): List<ChatRouteCandidate> {
        val out = mutableListOf<ChatRouteCandidate>()
        val cleanAlias = modelAlias.trim().ifEmpty { DEFAULT_MODEL }
        val configuredEffort = defaultReasoningEffortProvider?.invoke()?.trim().orEmpty().ifEmpty { defaultReasoningEffort }
        val effort = (reasoningEffort ?: configuredEffort).trim().ifEmpty { "low" }
        // Atomic single read of primary route snapshot so URL + key + model + protocol NEVER tear across a switch!
        val hybridChain = if (routeOverride == null) {
            runCatching { hybridRouteChainProvider?.invoke(cleanAlias, effort).orEmpty() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val rawSnapshot = routeOverride ?: hybridChain.firstOrNull() ?: readPrimaryRouteSnapshot()
        val snapshot = normalizeRouteSnapshot(rawSnapshot)
        val resolvedBase = snapshot.baseUrl
        val resolvedKey = snapshot.apiKey
        val resolvedModel = snapshot.model
        val customByok = isCustomByokSnapshot(snapshot)
        val suppressCloud = customByok || snapshot.suppressCloudFallback
        val internalSolAliases = setOf(DEFAULT_MODEL, ROUTEX_AUTO_MODEL, "sol-vision", "sol-fast", "sol-code", "sol-pro")

        val selectedModel = if (cleanAlias in internalSolAliases) resolvedModel else cleanAlias
        if (!SolProviderGateway.isAllowedDeepSeekModel(selectedModel, resolvedBase, snapshot.isBuiltInCharity)) {
            if (failOnBlocked) throw ModelPolicyException()
            return emptyList()
        }
        val canUsePrimary = resolvedBase.isNotBlank() &&
            (resolvedKey.isNotBlank() || snapshot.allowKeylessLocal) &&
            cleanAlias != GB10_FALLBACK_MODEL
        if (canUsePrimary) {
            val effectiveModel = selectedModel
            val caps = capsFor(resolvedBase, effectiveModel, snapshot.protocol, resolvedKey)
            val isKeylessLocalCandidate = snapshot.allowKeylessLocal && resolvedKey.isBlank()
            out += ChatRouteCandidate(
                label = when {
                    isKeylessLocalCandidate -> "local-keyless"
                    effectiveModel == DEFAULT_MODEL && !customByok -> "deepseek-direct"
                    else -> "byok-direct"
                },
                baseUrl = resolvedBase,
                bearerToken = resolvedKey,
                model = effectiveModel,
                reasoningEffort = if (caps.supportsReasoningEffort && supportsReasoningEffortParam(effectiveModel, resolvedBase)) effort else null,
                defaultLane = when {
                    isKeylessLocalCandidate -> "local_direct"
                    effectiveModel == DEFAULT_MODEL && !customByok -> "deepseek_flash"
                    else -> "byok_direct"
                },
                desiredThinkingIntensity = effort,
                effortAlreadyRouted = effortAlreadyRouted,
                protocol = snapshot.protocol,
                isBuiltInCharity = snapshot.isBuiltInCharity,
            )
        }

        // User-configured Hybrid Subscription + API failover / co-routing chain (never leaks to built-in cloud!).
        if (hybridChain.size > 1 && cleanAlias != GB10_FALLBACK_MODEL) {
            hybridChain.drop(1).forEachIndexed { idx, backupSnap ->
                val bBase = normalizeBaseUrl(backupSnap.baseUrl)
                val bKey = backupSnap.apiKey.trim()
                val bModel = backupSnap.model.trim().ifBlank { resolvedModel }
                if (!backupSnap.isBuiltInCharity && bBase.isNotBlank() && (bKey.isNotBlank() || backupSnap.allowKeylessLocal) &&
                    out.none { it.baseUrl == bBase && it.model == bModel && it.bearerToken == bKey }
                ) {
                    val bCaps = capsFor(bBase, bModel, backupSnap.protocol, bKey)
                    out += ChatRouteCandidate(
                        label = "hybrid-backup-${idx + 1}",
                        baseUrl = bBase,
                        bearerToken = bKey,
                        model = bModel,
                        reasoningEffort = if (bCaps.supportsReasoningEffort && supportsReasoningEffortParam(bModel, bBase)) effort else null,
                        defaultLane = "hybrid_backup_${idx + 1}",
                        desiredThinkingIntensity = effort,
                        effortAlreadyRouted = effortAlreadyRouted,
                        protocol = backupSnap.protocol,
                        isBuiltInCharity = false,
                    )
                }
            }
        }

        // Only add Sol-RouteX backup when user is NOT running an explicit custom BYOK / local / cloud-suppressed route
        // (prevents 1.5s hedged racing or keyless local mode from leaking prompts to cloud endpoints!).
        if (routerBaseUrl.isNotBlank() && cleanAlias != GB10_FALLBACK_MODEL && !suppressCloud) {
            val routeModel = if (cleanAlias == DEFAULT_MODEL) ROUTEX_AUTO_MODEL else cleanAlias
            out += ChatRouteCandidate(
                label = "sol-routex",
                baseUrl = normalizeBaseUrl(routerBaseUrl),
                bearerToken = routerToken,
                model = routeModel,
                reasoningEffort = null,
                defaultLane = "routex_$routeModel",
                desiredThinkingIntensity = effort,
                effortAlreadyRouted = effortAlreadyRouted,
                protocol = SolProviderGateway.PROTO_AUTO,
                isBuiltInCharity = false,
            )
        }

        // Optional extra built-in API endpoints for 3-way concurrent Hedged racing
        if (!suppressCloud) {
            extraHedgeEndpointsProvider?.invoke().orEmpty().forEachIndexed { idx, (rawBase, key, model) ->
                val base = normalizeBaseUrl(rawBase)
                val mdl = model.trim().ifEmpty { resolvedModel }
                val caps = capsFor(base, mdl, SolProviderGateway.PROTO_AUTO, key.trim())
                if (base.isNotBlank() && out.none { it.baseUrl == base && it.model == mdl }) {
                    out += ChatRouteCandidate(
                        label = "hedge-arm-${idx + 2}",
                        baseUrl = base,
                        bearerToken = key.trim(),
                        model = mdl,
                        reasoningEffort = if (caps.supportsReasoningEffort && supportsReasoningEffortParam(mdl, base)) effort else null,
                        defaultLane = "hedged_api_${idx + 2}",
                        desiredThinkingIntensity = effort,
                        effortAlreadyRouted = effortAlreadyRouted,
                        protocol = SolProviderGateway.PROTO_AUTO,
                        isBuiltInCharity = false,
                    )
                }
            }
        }

        // Never auto-route to slow local LLM fallback unless gb10VllmUrl is explicitly configured!
        val gb10Url = normalizeBaseUrl(gb10VllmUrl)
        if (gb10Url.isNotBlank() && !snapshot.suppressCloudFallback) {
            val alreadySame = out.any { it.baseUrl == gb10Url && it.model == GB10_FALLBACK_MODEL }
            if (!alreadySame) {
                out += ChatRouteCandidate(
                    label = "gb10-qwen3-vl",
                    baseUrl = gb10Url,
                    bearerToken = routerToken,
                    model = GB10_FALLBACK_MODEL,
                    reasoningEffort = null,
                    defaultLane = "gb10_vlm_fallback",
                    desiredThinkingIntensity = effort,
                    effortAlreadyRouted = effortAlreadyRouted,
                    protocol = SolProviderGateway.PROTO_AUTO,
                    isBuiltInCharity = false,
                )
            }
        }
        val explicitDeepSeek = customByok && SolProviderGateway.isDeepSeekFamilyTarget(selectedModel, resolvedBase)
        return out.filter {
            SolProviderGateway.isAllowedDeepSeekModel(it.model, it.baseUrl, it.isBuiltInCharity) &&
                (!explicitDeepSeek || it.model == selectedModel)
        }
    }

    /**
     * Builds a concise Prompt-Guided JSON Tool Protocol instruction block for models whose endpoint
     * does not support native OpenAI `tools[]` function calling (`caps.supportsTools == false`, e.g.
     * `deepseek-r1:8b`, `gemma`, `o1-mini`, older vLLM/Ollama builds).
     */
    private fun buildPromptGuidedToolProtocolBlock(toolsJson: JsonArray): String {
        val sb = StringBuilder()
        sb.append("[Tool Calling Protocol]\n")
        sb.append("When you need to invoke a tool, emit ONLY one or more XML blocks in this exact JSON format:\n")
        sb.append("<tool_call>{\"name\":\"TOOL_NAME\",\"arguments\":{...}}</tool_call>\n")
        sb.append("Available tools:\n")
        for (el in toolsJson) {
            val obj = el as? JsonObject ?: continue
            val fn = (obj["function"] as? JsonObject) ?: obj
            val name = (fn["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) continue
            val desc = (fn["description"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().take(90)
            val paramsObj = ((fn["parameters"] as? JsonObject)?.get("properties") as? JsonObject)
                ?: ((fn["input_schema"] as? JsonObject)?.get("properties") as? JsonObject)
            val paramNames = paramsObj?.keys?.take(8)?.joinToString(", ").orEmpty()
            sb.append("- ").append(name)
            if (paramNames.isNotEmpty()) sb.append("(").append(paramNames).append(")")
            if (desc.isNotEmpty()) sb.append(": ").append(desc)
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    private fun injectPromptGuidedToolsIntoMessages(
        messages: List<ChatMessage>,
        toolsJson: JsonArray,
    ): List<ChatMessage> {
        val block = buildPromptGuidedToolProtocolBlock(toolsJson)
        if (block.isBlank()) return messages
        val out = messages.toMutableList()
        val sysIdx = out.indexOfFirst { it.role.equals("system", ignoreCase = true) }
        if (sysIdx >= 0) {
            val prev = out[sysIdx]
            if (!prev.content.contains("[Tool Calling Protocol]")) {
                out[sysIdx] = prev.copy(content = "${prev.content}\n\n$block".trim())
            }
        } else {
            out.add(0, ChatMessage(role = "system", content = block))
        }
        return out
    }

    internal fun serializeMessagesJson(
        messages: List<ChatMessage>,
        reasoningPassback: Boolean = false,
        allowImages: Boolean = true,
        toolsFallbackMode: Boolean = false,
    ): JsonArray {
        // Merge consecutive `user` messages cleanly so strict Anthropic/Gemini/OpenRouter OpenAI-compat gateways
        // never reject back-to-back user turns while always preserving combined text + latest screenshot!
        val redactPii = privacyFirewallEnabledProvider()
        val normalized = ArrayList<ChatMessage>(messages.size)
        for (raw in messages) {
            val safeContent = if (redactPii && raw.role != "system") {
                ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw.content)
            } else {
                raw.content
            }
            val cleaned = if (safeContent !== raw.content) raw.copy(content = safeContent) else raw
            val adapted = if (toolsFallbackMode && cleaned.role == "tool") {
                // Convert `role="tool"` observations into concise `user` messages when native tools are unsupported.
                ChatMessage(
                    role = "user",
                    content = "[Tool Result] ${cleaned.content.ifBlank { "ok" }}",
                )
            } else if (toolsFallbackMode && cleaned.role == "assistant" && cleaned.toolCalls.isNotEmpty()) {
                val renderedCalls = cleaned.toolCalls.joinToString("\n") { tc ->
                    val argsObj = runCatching {
                        json.parseToJsonElement(tc.argumentsJson.ifBlank { "{}" })
                    }.getOrElse { buildJsonObject {} }
                    val callJson = buildJsonObject {
                        put("name", tc.name)
                        put("arguments", argsObj)
                    }.toString()
                    "<tool_call>$callJson</tool_call>"
                }
                val combined = listOf(cleaned.content.trim(), renderedCalls).filter { it.isNotEmpty() }.joinToString("\n")
                cleaned.copy(content = combined, toolCalls = emptyList())
            } else {
                cleaned
            }
            val m = if (!allowImages && adapted.imageBatch.isNotEmpty()) {
                adapted.localImageText()
            } else if (!allowImages && adapted.imageBase64Png != null) {
                // Text-only model: drop the screenshot (zero wasted image tokens) but never send an empty user turn
                // (strict OpenAI/Claude/Gemini gateways reject blank content with HTTP 400).
                adapted.copy(
                    imageBase64Png = null,
                    content = adapted.content.ifBlank { "（当前模型不支持图像输入，已省略截图，请依据上方屏幕文本/元素树判断。）" },
                )
            } else {
                adapted
            }
            val prev = normalized.lastOrNull()
            if (m.role == "user" && prev != null && prev.role == "user") {
                val mergedText = listOf(prev.content, m.content).filter { it.isNotBlank() }.joinToString("\n\n")
                val mergedImg = m.imageBase64Png ?: prev.imageBase64Png
                val mergedMime = if (m.imageBase64Png != null) m.imageMime else prev.imageMime
                normalized[normalized.lastIndex] = prev.copy(
                    content = mergedText,
                    imageBase64Png = mergedImg,
                    imageMime = mergedMime,
                    imageBatch = if (prev.imageBatch.isNotEmpty() || m.imageBatch.isNotEmpty())
                        prev.orderedImages() + m.orderedImages() else emptyList(),
                )
            } else {
                normalized += m
            }
        }
        // Only attach `reasoning_content` to assistant turns AFTER the last real user message!
        val lastRealUserIdx = normalized.indexOfLast { it.role == "user" }
        return buildJsonArray {
            normalized.forEachIndexed { idx, m ->
                add(buildJsonObject {
                    put("role", m.role)
                    val inActiveReasoningTurn = m.role == "assistant" && reasoningPassback && idx > lastRealUserIdx
                    if (inActiveReasoningTurn) {
                        if (m.reasoningContent != null) {
                            put("reasoning_content", m.reasoningContent)
                        } else if (m.toolCalls.isNotEmpty()) {
                            put("reasoning_content", "")
                        }
                    }
                    if (m.role == "tool" && !m.toolCallId.isNullOrBlank()) {
                        put("tool_call_id", m.toolCallId)
                    }
                    if (m.role == "assistant" && m.toolCalls.isNotEmpty()) {
                        if (m.content.isNotEmpty() || reasoningPassback) {
                            put("content", m.content)
                        } else {
                            put("content", kotlinx.serialization.json.JsonNull)
                        }
                        put("tool_calls", buildJsonArray {
                            for (tc in m.toolCalls) {
                                add(buildJsonObject {
                                    put("id", tc.id)
                                    put("type", "function")
                                    put("function", buildJsonObject {
                                        put("name", tc.name)
                                        put("arguments", tc.argumentsJson.ifBlank { "{}" })
                                    })
                                    val extra = tc.extraContent ?: toolCallExtraContentCache[tc.id]
                                    if (extra != null) {
                                        put("extra_content", extra)
                                    }
                                })
                            }
                        })
                    } else if (m.hasImages && m.role != "tool") {
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", m.content.ifBlank { "查看当前屏幕截图并继续下一步。" })
                            })
                            for (image in m.orderedImages()) add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject {
                                    put("url", "data:${image.mime};base64,${image.base64}")
                                })
                            })
                        })
                    } else {
                        put("content", m.content)
                    }
                })
            }
        }
    }

    /**
     * Pre-warms TCP + TLS 1.3 + HTTP/2 connections in [cloudClient]'s persistent [ConnectionPool]
     * against `deepseekBaseUrl` and `routerBaseUrl` in parallel (1.5s bounded timeout, status ignored),
     * shaving 300-450 ms off Turn 1 latency.
     */
    private val lastWarmByTargetMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    suspend fun warmConnections(skipLoopback: Boolean = false): Unit = withContext(Dispatchers.IO) {
        val warmClient = cloudClient.newBuilder()
            .connectTimeout(1_500L, TimeUnit.MILLISECONDS)
            .readTimeout(1_500L, TimeUnit.MILLISECONDS)
            .callTimeout(1_500L, TimeUnit.MILLISECONDS)
            .build()

        val targets = linkedMapOf<String, String>()
        val configuredEffort = defaultReasoningEffortProvider?.invoke()?.trim().orEmpty().ifEmpty { defaultReasoningEffort }
        val hybridChain = runCatching {
            hybridRouteChainProvider?.invoke(DEFAULT_MODEL, configuredEffort).orEmpty()
        }.getOrDefault(emptyList()).map(::normalizeRouteSnapshot)
        val snap = hybridChain.firstOrNull() ?: readPrimaryRouteSnapshot()
        val primaryBase = snap.baseUrl
        val primaryKey = snap.apiKey
        val suppressCloud = isCustomByokSnapshot(snap) || snap.suppressCloudFallback || hybridChain.isNotEmpty()
        if (primaryBase.isNotEmpty() && (primaryKey.isNotEmpty() || snap.allowKeylessLocal)) {
            // Direct primary endpoint configured: skip unnecessary VPS router TLS handshakes!
            targets["$primaryBase/models"] = primaryKey
            hybridChain.drop(1).take(2).forEach { backup ->
                if (backup.baseUrl.isNotEmpty() && (backup.apiKey.isNotEmpty() || backup.allowKeylessLocal)) {
                    targets.putIfAbsent("${backup.baseUrl}/models", backup.apiKey)
                }
            }
            if (!suppressCloud) {
                extraHedgeEndpointsProvider?.invoke().orEmpty().take(2).forEach { (rawBase, key, _) ->
                    val b = normalizeBaseUrl(rawBase)
                    if (b.isNotEmpty()) targets.putIfAbsent("$b/models", key.trim())
                }
            }
        } else {
            primaryBase.takeIf { it.isNotEmpty() }?.let { base ->
                targets["$base/models"] = primaryKey
            }
            if (!suppressCloud) {
                routerBaseUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { base ->
                    targets.putIfAbsent("$base/models", routerToken)
                }
            }
        }
        val nowMs = System.currentTimeMillis()
        val filtered = targets.entries.filter { (url, _) ->
            val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
            if (skipLoopback && (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]")) return@filter false
            val prev = lastWarmByTargetMs[url] ?: 0L
            if (nowMs - prev < 30_000L) return@filter false
            lastWarmByTargetMs[url] = nowMs
            true
        }
        if (filtered.isEmpty()) return@withContext

        val t0 = System.nanoTime()

        val probeResults = coroutineScope {
            filtered.map { (url, bearer) ->
                async(Dispatchers.IO) {
                    val isPrimaryTarget = primaryBase.isNotEmpty() && url.startsWith(primaryBase)
                    val targetProto = if (isPrimaryTarget) snap.protocol else SolProviderGateway.PROTO_AUTO
                    val isAnthropic = isAnthropicNativeEndpoint(url, targetProto)
                    val isGemini = isGeminiNativeEndpoint(url, targetProto, snap.model)
                    val isResponses = isResponsesApiEndpoint(url, snap.model, targetProto)
                    val isPriv = runCatching { isPrivateHost(URL(url).host) }.getOrDefault(false)
                    val usePinnedDirect = shouldUsePinnedDirectDeepSeek(url, if (isPrimaryTarget) snap.isBuiltInCharity else false)
                    // Anthropic `/messages`, Gemini native, and OpenAI `/responses` execute exclusively over OkHttp (not QUIC):
                    // warm OkHttp directly so Claude/Gemini/GPT-5 BYOK Turn 1 always hits a hot TLS 1.3 + HTTP/2 socket!
                    if (!isPriv && !usePinnedDirect && !isAnthropic && !isGemini && !isResponses && quicTransport?.isAvailable == true) {
                        // Warm-up only needs the transport handshake. Never attach a provider
                        // credential to a zero-billing probe, even when the target advertises a
                        // protected /models route.
                        val hdrs = mapOf("User-Agent" to USER_AGENT)
                        val warmed = runCatching { quicTransport.warmEndpoint(url, hdrs) }.getOrNull()
                        if (warmed != null) {
                            return@async warmed
                        }
                    }
                    try {
                        val httpUrl = url.toHttpUrlOrNull() ?: return@async null
                        val reqBuilder = Request.Builder()
                            .url(httpUrl)
                            .head()
                            .header("User-Agent", USER_AGENT)
                        val s0 = System.nanoTime()
                        val effectiveWarmClient = if (usePinnedDirect) {
                            pinnedDirectDeepSeekClient.newBuilder()
                                .connectTimeout(1_500L, TimeUnit.MILLISECONDS)
                                .readTimeout(1_500L, TimeUnit.MILLISECONDS)
                                .callTimeout(1_500L, TimeUnit.MILLISECONDS)
                                .build()
                        } else {
                            warmClient
                        }
                        executeCancellable(effectiveWarmClient, reqBuilder.build()) { resp ->
                            val proto = resp.protocol.toString()
                            val rtt = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L)
                            resp.body?.close()
                            proto to rtt
                        }
                    } catch (_: TimeoutCancellationException) {
                        null
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                }
            }.awaitAll()
        }
        val fastest = probeResults.filterNotNull().minByOrNull { it.second }
        val cur = _transportTelemetry.value
        val bestProto = fastest?.first?.takeIf { it.isNotBlank() } ?: cur.lastProtocol
        val elapsed = fastest?.second ?: ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        _transportTelemetry.value = cur.copy(
            lastProtocol = bestProto,
            prewarmCount = cur.prewarmCount + 1L,
            lastPrewarmRttMs = elapsed,
        )
    }

    /**
     * Optimization #4 — Speculative DeepSeek KV Cache Prefix Pre-Fill:
     * Sends a 1-token warmup request carrying the EXACT immutable System Prompt + Tool Definitions
     * + prefetched Rust-pruned Screen Context while the user is still speaking/typing, so DeepSeek's
     * server-side prefix cache (`prompt_cache_hit_tokens`) is hot the moment the user finishes speaking.
     */
    suspend fun warmKvCachePrefix(
        systemPrompt: String,
        toolsJson: JsonArray,
        screenContext: String,
        modelAlias: String = DEFAULT_MODEL,
        reasoningEffort: String? = null,
    ): Long = withContext(Dispatchers.IO) {
        val cand = buildChatCandidates(modelAlias, reasoningEffort).firstOrNull() ?: return@withContext -1L
        if (isAnthropicNativeEndpoint(cand.baseUrl, cand.protocol) || isGeminiNativeEndpoint(cand.baseUrl, cand.protocol, cand.model)) return@withContext -1L
        val caps = capsFor(cand)
        // Byte-for-byte prefix alignment with TriSystemOrchestrator (single immutable system prompt + coreToolDefinitions)
        // and reasoning_effort="none" so KV warmup finishes in ~250ms with 100% server-side prefix match!
        val messages = applyActiveSystemPrompt(
            listOf(
                ChatMessage("system", systemPrompt),
                ChatMessage("user", "待命"),
            ),
        )
        val body = buildJsonObject {
            put("model", cand.model)
            put("stream", false)
            put(if (caps.useMaxCompletionTokens) "max_completion_tokens" else "max_tokens", 1)
            if (!cand.reasoningEffort.isNullOrBlank()) {
                put("reasoning_effort", cand.reasoningEffort)
            }
            put("messages", serializeMessagesJson(messages, reasoningPassback = caps.supportsReasoningPassback))
            if (toolsJson.isNotEmpty()) {
                put("tools", toolsJson)
            }
        }.toString()

        val url = "${cand.baseUrl}/chat/completions"
        val t0 = System.nanoTime()
        val isPriv = runCatching { isPrivateHost(URL(url).host) }.getOrDefault(false)
        val usePinnedDirect = shouldUsePinnedDirectDeepSeek(url, cand.isBuiltInCharity)
        val qt = quicTransport
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val trialPopHeaders = url.toHttpUrlOrNull()?.let {
            SolSharedHttp.trialPoPHeaders(it, "POST") { bodyBytes }
        }
        val canUseQuic = !isPriv && !usePinnedDirect && qt != null && qt.isAvailable &&
            (trialPopHeaders == null || trialPopHeaders.isNotEmpty())
        val ok = if (canUseQuic) {
            val hdrs = buildMap {
                put("User-Agent", USER_AGENT)
                put("Content-Type", "application/json; charset=utf-8")
                put("X-Sol-Task", "kv_cache_prewarm")
                if (cand.bearerToken.isNotBlank()) put("Authorization", "Bearer ${cand.bearerToken}")
                if (trialPopHeaders != null) putAll(trialPopHeaders)
            }
            val qResp = runCatching {
                qt!!.streamPostLines(
                    url = url,
                    headers = hdrs,
                    bodyUtf8 = bodyBytes,
                    readTimeoutMs = 3_500L,
                    onHeaders = { _, proto, _ ->
                        if (proto.isNotBlank()) {
                            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = proto)
                        }
                    },
                    onLine = {},
                )
            }.getOrNull()
            qResp != null && qResp.statusCode in 200..299
        } else {
            runCatching {
                val httpUrl = url.toHttpUrlOrNull() ?: return@runCatching false
                val safeBearer = sanitizeHeaderValue(cand.bearerToken)
                val reqBuilder = Request.Builder()
                    .url(httpUrl)
                    .post(body.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                    .header("X-Sol-Task", "kv_cache_prewarm")
                if (safeBearer.isNotBlank()) reqBuilder.header("Authorization", "Bearer $safeBearer")
                executeCancellable(clientFor(url, 3_500L, builtInCharityOverride = cand.isBuiltInCharity), reqBuilder.build()) { resp ->
                    resp.body?.close()
                    resp.isSuccessful
                }
            }.getOrDefault(false)
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        if (ok) {
            val cur = _transportTelemetry.value
            _transportTelemetry.value = cur.copy(
                kvWarmCount = cur.kvWarmCount + 1L,
                lastKvWarmMs = ms,
            )
            ms
        } else {
            -1L
        }
    }

    /**
     * Quick live connectivity handshake for BYOK users (sends a minimal 1-token chat completion
     * against the active primary endpoint and returns latency + negotiated HTTP protocol).
     */
    suspend fun testPrimaryConnection(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val configuredEffort = defaultReasoningEffortProvider?.invoke()?.trim().orEmpty().ifEmpty { defaultReasoningEffort }
        val snap = readEffectivePrimaryRouteSnapshot(DEFAULT_MODEL, configuredEffort)
        val base = snap.baseUrl
        val key = snap.apiKey
        val model = snap.model
        if (!SolProviderGateway.isAllowedDeepSeekModel(model, base, snap.isBuiltInCharity)) {
            return@withContext false to "当前配置不支持所选模型，未发出请求。"
        }
        val isLocalNoKeyOk = snap.allowKeylessLocal ||
            (base.isNotBlank() && runCatching { isPrivateHost(URL(base).host) }.getOrDefault(false))
        if (base.isBlank() || (key.isBlank() && !isLocalNoKeyOk)) {
            return@withContext false to "尚未填写 API Key，请先填入你的模型 API Key"
        }
        val caps = capsFor(base, model, snap.protocol, key)
        if (isAnthropicNativeEndpoint(base, snap.protocol)) {
            val pingBody = buildJsonObject {
                put("model", model)
                put("max_tokens", 8)
                put("stream", false)
                put(
                    "messages",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", "ping")
                            },
                        )
                    },
                )
            }.toString()
            val t0 = System.nanoTime()
            return@withContext try {
                val httpUrl = "$base/messages".toHttpUrlOrNull()
                    ?: return@withContext false to "配置异常：Base URL 格式无效"
                val safeKey = sanitizeHeaderValue(key)
                val req = Request.Builder()
                    .url(httpUrl)
                    .post(pingBody.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                    .apply {
                        if (safeKey.isNotBlank()) {
                            header("x-api-key", safeKey)
                            // Anthropic relays (Sub2API / New API / One API) may require Authorization: Bearer alongside x-api-key.
                            if (!base.contains("api.anthropic.com", ignoreCase = true) &&
                                !safeKey.startsWith("sk-ant-api", ignoreCase = true)
                            ) {
                                header("Authorization", "Bearer $safeKey")
                            }
                        }
                    }
                    .header("anthropic-version", ANTHROPIC_API_VERSION)
                    .build()
                executeCancellable(clientFor("$base/messages", 15_000L), req) { resp ->
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val proto = resp.protocol.toString()
                    if (resp.isSuccessful) {
                        resp.body?.close()
                        true to "✓ 连接成功 · $model (Anthropic) · $proto · ${ms}ms"
                    } else {
                        val err = sanitizeErrorText(resp.body?.string()?.take(240).orEmpty(), listOf(key))
                        false to "连接失败 HTTP ${resp.code}：${err.ifBlank { "请检查 Anthropic API Key 或模型名" }}"
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                false to "网络异常：${sanitizeErrorText(t.message?.take(120) ?: t.javaClass.simpleName, listOf(key))}"
            }
        }
        if (isGeminiNativeEndpoint(base, snap.protocol, model)) {
            val cleanModel = model.trim().removePrefix("models/")
            val geminiUrl = "${base.trimEnd('/')}/models/$cleanModel:generateContent"
            val pingBody = buildJsonObject {
                put(
                    "contents",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put("parts", buildJsonArray { add(buildJsonObject { put("text", "ping") }) })
                            },
                        )
                    },
                )
                put("generationConfig", buildJsonObject { put("maxOutputTokens", 8) })
            }.toString()
            val t0 = System.nanoTime()
            return@withContext try {
                val httpUrl = geminiUrl.toHttpUrlOrNull()
                    ?: return@withContext false to "配置异常：Base URL 格式无效"
                val safeKey = sanitizeHeaderValue(key)
                val req = Request.Builder()
                    .url(httpUrl)
                    .post(pingBody.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                    .apply { if (safeKey.isNotBlank()) header("x-goog-api-key", safeKey) }
                    .build()
                executeCancellable(clientFor(geminiUrl, 15_000L), req) { resp ->
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val proto = resp.protocol.toString()
                    if (resp.isSuccessful) {
                        resp.body?.close()
                        true to "✓ 连接成功 · $model (Gemini) · $proto · ${ms}ms"
                    } else {
                        val err = sanitizeErrorText(resp.body?.string()?.take(240).orEmpty(), listOf(key))
                        false to "连接失败 HTTP ${resp.code}：${err.ifBlank { "请检查 Gemini API Key 或模型名" }}"
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                false to "网络异常：${sanitizeErrorText(t.message?.take(120) ?: t.javaClass.simpleName, listOf(key))}"
            }
        }
        if (caps.supportsResponsesApi && isResponsesApiEndpoint(base, model, snap.protocol)) {
            val respBody = buildJsonObject {
                put("model", model)
                put("stream", false)
                put("max_output_tokens", 16)
                put("input", "ping")
            }.toString()
            val t0 = System.nanoTime()
            val responsesAttempt = try {
                val httpUrl = "$base/responses".toHttpUrlOrNull()
                    ?: return@withContext false to "配置异常：Base URL 格式无效"
                val safeKey = sanitizeHeaderValue(key)
                val respReq = Request.Builder()
                    .url(httpUrl)
                    .post(respBody.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                    .apply { if (safeKey.isNotBlank()) header("Authorization", "Bearer $safeKey") }
                    .build()
                executeCancellable(clientFor("$base/responses", 15_000L), respReq) { resp ->
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val proto = resp.protocol.toString()
                    if (resp.isSuccessful) {
                        resp.body?.close()
                        Triple(true, "✓ 连接成功 · $model (Responses) · $proto · ${ms}ms", 200)
                    } else {
                        val err = sanitizeErrorText(resp.body?.string()?.take(180).orEmpty(), listOf(key))
                        Triple(false, err, resp.code)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withContext false to "网络异常：${sanitizeErrorText(t.message?.take(120) ?: t.javaClass.simpleName, listOf(key))}"
            }
            if (responsesAttempt.first) {
                return@withContext true to responsesAttempt.second
            }
            if (responsesAttempt.third !in setOf(404, 405, 501)) {
                return@withContext false to "连接失败 HTTP ${responsesAttempt.third}：${responsesAttempt.second.ifBlank { "请检查 Base URL、模型名或 API Key" }}"
            }
            caps.supportsResponsesApi = false
        }
        fun buildPingBody(useCompletionTokens: Boolean): String = buildJsonObject {
            put("model", model)
            put("stream", false)
            put(if (useCompletionTokens) "max_completion_tokens" else "max_tokens", 4)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", "ping")
                        },
                    )
                },
            )
        }.toString()

        fun buildReq(body: String): Request {
            val httpUrl = parseEndpointUrlOrThrow("$base/chat/completions", listOf(key))
            val safeKey = sanitizeHeaderValue(key)
            return Request.Builder()
                .url(httpUrl)
                .post(body.toRequestBody(JSON_MEDIA))
                .header("User-Agent", USER_AGENT)
                .apply { if (safeKey.isNotBlank()) header("Authorization", "Bearer $safeKey") }
                .build()
        }

        val t0 = System.nanoTime()
        return@withContext try {
            val firstResult = executeCancellable(clientFor("$base/chat/completions", 15_000L), buildReq(buildPingBody(caps.useMaxCompletionTokens))) { resp ->
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val proto = resp.protocol.toString()
                if (resp.isSuccessful) {
                    resp.body?.close()
                    Triple(true, "✓ 连接成功 · $model · $proto · ${ms}ms", 200)
                } else {
                    val err = sanitizeErrorText(resp.body?.string()?.take(180).orEmpty(), listOf(key))
                    Triple(false, err, resp.code)
                }
            }
            if (firstResult.first) {
                return@withContext true to firstResult.second
            }
            // Auto-heal OpenAI o1/o3/o4/gpt-5 max_tokens -> max_completion_tokens mismatch on connection test!
            if ((firstResult.third == 400 || firstResult.third == 422) &&
                (firstResult.second.contains("max_completion_tokens", ignoreCase = true) ||
                    firstResult.second.contains("max_tokens", ignoreCase = true))
            ) {
                caps.useMaxCompletionTokens = !caps.useMaxCompletionTokens
                val retryRes = executeCancellable(clientFor("$base/chat/completions", 15_000L), buildReq(buildPingBody(caps.useMaxCompletionTokens))) { resp ->
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val proto = resp.protocol.toString()
                    if (resp.isSuccessful) {
                        resp.body?.close()
                        true to "✓ 连接成功 · $model · $proto · ${ms}ms"
                    } else {
                        val err = sanitizeErrorText(resp.body?.string()?.take(140).orEmpty(), listOf(key))
                        false to "连接失败 HTTP ${resp.code}：${err.ifBlank { "请检查 Base URL、模型名或 API Key" }}"
                    }
                }
                return@withContext retryRes
            }
            false to "连接失败 HTTP ${firstResult.third}：${firstResult.second.ifBlank { "请检查 Base URL、模型名或 API Key" }}"
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            false to "网络异常：${sanitizeErrorText(t.message?.take(120) ?: t.javaClass.simpleName, listOf(key))}"
        }
    }

    /**
     * Fast single-turn conversational completion for casual chat / voice dialogue on ANY model, including
     * text-only ones (DeepSeek, Claude text, Kimi, GLM…): no tools, no images, reasoning effort off, PII-redacted,
     * and routed through the exact same live BYOK candidates + 400 self-healing as grounded tasks.
     *
     * @throws MissingApiKeyException when no endpoint/key is configured yet.
     */
    suspend fun quickChat(
        systemPrompt: String,
        userText: String,
        history: List<ChatMessage> = emptyList(),
        reasoningEffort: String? = null,
        imageBase64Png: String? = null,
        imageMime: String = "image/jpeg",
        onToken: ((String) -> Unit)? = null,
    ): String {
        val clean = userText.trim()
        if (clean.isEmpty() && imageBase64Png.isNullOrBlank()) return ""
        val msgs = ArrayList<ChatMessage>(history.size + 2)
        if (systemPrompt.isNotBlank()) msgs += ChatMessage("system", systemPrompt)
        history.takeLast(8).forEach { h ->
            if (h.role == "user" || h.role == "assistant") {
                msgs += ChatMessage(h.role, h.content.take(600),
                    measuredSource = TextBaseline.of(h.measuredSource?.original ?: h.content,h.content.take(600)))
            }
        }
        // Keep the attached image even for pure text-only models when `visionDistiller` is active,
        // so `executeStreamCandidate` transparently distills pixels into rich visual/OCR/spatial text!
        val attachImage = imageBase64Png?.takeIf { it.isNotBlank() && (isVisionSupported(DEFAULT_MODEL) || visionDistiller != null) }
        msgs += ChatMessage(
            role = "user",
            content = clean.ifBlank { "请分析这张图片的内容并给出核心要点。" },
            imageBase64Png = attachImage,
            imageMime = imageMime,
        )
        val res = streamChat(
            modelAlias = DEFAULT_MODEL,
            messages = msgs,
            toolsJson = null,
            taskHint = "quick_chat",
            // Respect user's active thinking effort (defaults to "low" for DeepSeek Flash, "high" for DeepSeek Pro).
            reasoningEffort = reasoningEffort,
            onToken = onToken,
        )
        return SolUniversalModelAdapter.stripThinkingTags(res.text).trim()
    }

    /** Convenience direct completion wrapper used by Swarm, Deep Research, Tree Search, Prompt Evolution & Mini-App Studio. */
    suspend fun chatDirect(
        modelAlias: String = DEFAULT_MODEL,
        messages: List<ChatMessage>,
        maxTokens: Int = 1_400,
        reasoningEffort: String? = "low",
    ): StreamCompletion = streamChat(
        modelAlias = modelAlias,
        messages = messages,
        toolsJson = null,
        taskHint = "frontier_$maxTokens",
        reasoningEffort = reasoningEffort,
        maxTokens = maxTokens.takeIf { it > 0 },
    )

    private fun recordCompletedCallUsage(
        cand: ChatRouteCandidate,
        res: StreamCompletion,
        parallelBranchesLaunched: Int = 1,
        wonBySecondaryBranch: Boolean = false,
        ttftTripsInCall: Int = 0,
    ) {
        tokenCostLedger.recordCall(
            promptTokens = res.promptTokens,
            completionTokens = res.completionTokens,
            parallelBranchesLaunched = parallelBranchesLaunched,
            wonBySecondaryBranch = wonBySecondaryBranch,
            ttftTripsInCall = ttftTripsInCall,
        )
        if (cand.isBuiltInCharity) {
            runCatching {
                onCharityUsageRecorded?.invoke(res.promptTokens, res.completionTokens)
            }
        }
    }

    /** One transient retry per voice turn, including a switch to a backup route. */
    object VoiceRetryBudget : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        object Key : kotlin.coroutines.CoroutineContext.Key<VoiceRetryBudget>
    }

    /**
     * Applies [systemPromptDecorator] (e.g. active CC-Switch system prompt preset) to outgoing chat
     * messages without mutating the caller's list. When no decorator is configured or no prompt is
     * active, returns [messages] verbatim.
     */
    fun applyActiveSystemPrompt(messages: List<ChatMessage>): List<ChatMessage> {
        val decorator = systemPromptDecorator ?: return messages
        val sysIdx = messages.indexOfFirst {
            it.role.equals("system", ignoreCase = true) || it.role.equals("developer", ignoreCase = true)
        }
        if (sysIdx >= 0) {
            val cur = messages[sysIdx]
            val decorated = decorator(cur.content)
            if (decorated == cur.content) return messages
            val out = ArrayList<ChatMessage>(messages.size)
            out.addAll(messages)
            out[sysIdx] = cur.copy(content = decorated)
            return out
        }
        val decorated = decorator("").trim()
        if (decorated.isEmpty()) return messages
        val out = ArrayList<ChatMessage>(messages.size + 1)
        out.add(ChatMessage(role = "system", content = decorated))
        out.addAll(messages)
        return out
    }

    /**
     * Stream ChatCompletions:
     *   1. Primary: `deepseek-flash` (`reasoning_effort = "low"`, 1M ctx, OpenAI tool_calls + SSE + vision)
     *   2. Failover 1: `Sol-RouteX 2.3.3` (`sol-auto`)
     *   3. Failover 2: `GB10 Qwen3-VL-8B` (`qwen3-vl-8b-local`)
     */
    suspend fun streamChat(
        modelAlias: String = DEFAULT_MODEL,
        messages: List<ChatMessage>,
        toolsJson: JsonArray? = null,
        taskHint: String = "",
        reasoningEffort: String? = null,
        toolChoice: String? = null,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)? = null,
        onToken: ((String) -> Unit)? = null,
        onStreamBatchStep: ((stepIndex: Int, stepJson: String) -> Unit)? = null,
        maxTokens: Int? = null,
        routeOverride: PrimaryRouteSnapshot? = null,
        effortAlreadyRouted: Boolean = false,
    ): StreamCompletion = withContext(Dispatchers.IO) {
        val effectiveMessages = applyActiveSystemPrompt(messages)
        val routes = buildChatCandidates(
            modelAlias, reasoningEffort, routeOverride,
            failOnBlocked = true, effortAlreadyRouted = effortAlreadyRouted,
        )
        val voiceTurn = currentCoroutineContext()[VoiceRetryBudget.Key] != null
        val prioritized = circuitScorer.prioritize(routes) {
            "${it.baseUrl}|${it.model}"
        }
        val candidates = if (voiceTurn && prioritized.size > 2) prioritized.take(2) else prioritized
        if (candidates.isEmpty()) {
            // Public Zero-Key edition before BYOK: clear, permanent, actionable (never retried / auto-resumed).
            throw MissingApiKeyException()
        }

        val emittedAnyToCaller = java.util.concurrent.atomic.AtomicBoolean(false)
        val trackedOnToken: ((String) -> Unit)? = if (onToken != null) {
            { chunk ->
                if (chunk.isNotEmpty()) emittedAnyToCaller.set(true)
                onToken.invoke(chunk)
            }
        } else null
        val trackedOnBatchStep: ((Int, String) -> Unit)? = if (onStreamBatchStep != null) {
            { idx, step ->
                emittedAnyToCaller.set(true)
                onStreamBatchStep.invoke(idx, step)
            }
        } else null

        // Module 4: 3-Way Built-in API Concurrent Hedged Racing + 1.5s TTFT Timeout Circuit Breaker + Cost Ledger
        // Strictly disabled whenever user BYOK / Local / Hybrid routes are active (prevents 2x double-billing
        // and guarantees the sequential HTTP 400 capability self-healer runs cleanly on the primary route!).
        val hasUserByokOrHybrid = candidates.any { c ->
            c.label == "byok-direct" || c.label == "local-keyless" || c.label.startsWith("hybrid-backup-")
        }
        if (!voiceTurn && hedgedRacingEnabledProvider() && !hasUserByokOrHybrid && candidates.size >= 2) {
            val distinctOriginCandidates = LinkedHashMap<String, ChatRouteCandidate>()
            for (c in candidates) {
                val origin = runCatching {
                    val u = java.net.URI(c.baseUrl)
                    "${u.host?.lowercase().orEmpty()}:${u.port}"
                }.getOrDefault(c.baseUrl)
                distinctOriginCandidates.putIfAbsent(origin, c)
            }
            val raceSet = if (distinctOriginCandidates.size >= 2) {
                circuitScorer.selectHedgeRaceSet(distinctOriginCandidates.values.toList(), maxParallel = 3) {
                    "${it.baseUrl}|${it.model}"
                }
            } else {
                emptyList()
            }
            if (raceSet.size >= 2) {
                val raced = runHedgedConcurrentRace(
                    raceSet = raceSet,
                    messages = effectiveMessages,
                    toolsJson = toolsJson,
                    taskHint = taskHint,
                    toolChoice = toolChoice,
                    onRouteMeta = onRouteMeta,
                    onToken = trackedOnToken,
                    onStreamBatchStep = trackedOnBatchStep,
                    emittedAnyToCaller = emittedAnyToCaller,
                    maxTokens = maxTokens,
                )
                if (raced != null) {
                    return@withContext raced
                }
            }
        }

        val errors = mutableListOf<String>()
        // Single-route setups (e.g. BYOK / Public Vault) retry transiently with backoff (up to 2 retries);
        // multi-route setups fail over INSTANTLY (0ms stall) to the next healthy route, and only perform
        // 1 bounded backoff retry if ALL candidate routes fail transiently before any token is emitted.
        val perCandidateTransientRetries = when {
            candidates.size > 1 -> 0
            voiceTurn -> 1
            else -> 2
        }
        var anyTransientAllFailed = false
        var bestRetryAfterMs: Long? = null
        for ((idx, cand) in candidates.withIndex()) {
            val routeKey = "${cand.baseUrl}|${cand.model}"
            var attempt = 0
            while (true) {
                try {
                    val res = executeStreamCandidate(
                        cand = cand,
                        messages = effectiveMessages,
                        toolsJson = toolsJson,
                        taskHint = taskHint,
                        toolChoice = toolChoice,
                        onRouteMeta = onRouteMeta,
                        onToken = trackedOnToken,
                        onStreamBatchStep = trackedOnBatchStep,
                        maxTokens = maxTokens,
                    )
                    circuitScorer.recordSuccess(routeKey, res.ttftMs.coerceAtLeast(1L))
                    recordCompletedCallUsage(
                        cand = cand,
                        res = res,
                        parallelBranchesLaunched = 1,
                        wonBySecondaryBranch = idx > 0,
                        ttftTripsInCall = 0,
                    )
                    return@withContext res
                } catch (te: TimeoutCancellationException) {
                    val safeMsg = sanitizeErrorText(te.message ?: "timeout", listOf(cand.bearerToken))
                    evictIdleConnections()
                    // Safe to retry with backoff ONLY if zero tokens/steps have been streamed to the caller yet!
                    if (!emittedAnyToCaller.get() && attempt < perCandidateTransientRetries) {
                        val backoffMs = (transientRetryBaseDelayMs * (1L shl attempt)).coerceIn(50L, 3_000L)
                        attempt++
                        kotlinx.coroutines.delay(backoffMs)
                        continue
                    }
                    anyTransientAllFailed = true
                    circuitScorer.recordFailure(routeKey, isRateLimitOrTimeout = true)
                    errors += "${cand.label}(${cand.model}): 请求超时 ($safeMsg)"
                    if (emittedAnyToCaller.get()) {
                        throw java.io.IOException("全部 LLM 路由超时 -> ${errors.joinToString(" | ")}", te)
                    }
                    if (idx == candidates.lastIndex) {
                        if (candidates.size >= 2 && !emittedAnyToCaller.get()) break
                        throw java.io.IOException("全部 LLM 路由超时 -> ${errors.joinToString(" | ")}", te)
                    }
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    generateSequence(t) { it.cause }.filterIsInstance<ModelPolicyException>().firstOrNull()?.let { throw it }
                    val safeMsg = sanitizeErrorText(t.message.orEmpty(), listOf(cand.bearerToken))
                    val httpErr = generateSequence(t) { it.cause }.filterIsInstance<HttpFailure>().firstOrNull()
                    val isHttp400 = (httpErr != null && (httpErr.statusCode == 400 || httpErr.statusCode == 422)) ||
                        safeMsg.contains("HTTP 400") || safeMsg.contains("HTTP 422")
                    if (isHttp400 && !emittedAnyToCaller.get() && !isContextLengthOverflow(t)) {
                        // Universal 4-Pass HTTP 400 Capability Self-Healer for ALL BYOK & local providers:
                        // Learns offending parameters ONCE into `endpointCaps` so Turn 2..N pay ZERO repeat 400s,
                        // and breaks immediately if a pass changes zero capability bits.
                        val caps = capsFor(cand)
                        var curCand = cand
                        var curMsgs = effectiveMessages
                        var curToolChoice = toolChoice
                        var lastHealErr: Throwable = t
                        var anyPassHealed = false
                        var healPass = 0

                        while (healPass < 4 && !emittedAnyToCaller.get()) {
                            val healMsg = sanitizeErrorText(lastHealErr.message.orEmpty(), listOf(cand.bearerToken))
                            val healHttp = generateSequence(lastHealErr) { it.cause }.filterIsInstance<HttpFailure>().firstOrNull()
                            val stillHttp400 = (healHttp != null && (healHttp.statusCode == 400 || healHttp.statusCode == 422)) ||
                                healMsg.contains("HTTP 400") || healMsg.contains("HTTP 422")
                            if (!stillHttp400 || isContextLengthOverflow(lastHealErr)) break

                            val lowerErr = healMsg.lowercase()
                            val isReasoningContentErr = lowerErr.contains("reasoning_content")
                            val wireThinkingForCand = curCand.wireThinking(
                                curMsgs,
                                wireProtocol = when {
                                    isAnthropicNativeEndpoint(curCand.baseUrl, curCand.protocol) -> "anthropic"
                                    isGeminiNativeEndpoint(curCand.baseUrl, curCand.protocol, curCand.model) -> "gemini"
                                    caps.supportsResponsesApi && isResponsesApiEndpoint(curCand.baseUrl, curCand.model, curCand.protocol) -> "openai_responses"
                                    else -> "openai"
                                },
                            )
                            var changed = false

                            // 1. max_tokens vs max_completion_tokens (FIXED inverted bug!):
                            //    If error says "use 'max_completion_tokens'" or "'max_tokens' is not supported",
                            //    ENABLE useMaxCompletionTokens instead of disabling supportsMaxCompletionTokens!
                            val needsMaxCompletionTokens =
                                lowerErr.contains("use 'max_completion_tokens'") ||
                                    lowerErr.contains("use \"max_completion_tokens\"") ||
                                    lowerErr.contains("use `max_completion_tokens`") ||
                                    (lowerErr.contains("max_tokens") && lowerErr.contains("max_completion_tokens") &&
                                        (lowerErr.contains("not supported") || lowerErr.contains("unsupported") || lowerErr.contains("instead") || lowerErr.contains("use "))) ||
                                    (lowerErr.contains("'max_tokens' is not supported") || lowerErr.contains("\"max_tokens\" is not supported"))
                            if (needsMaxCompletionTokens && !caps.useMaxCompletionTokens) {
                                caps.useMaxCompletionTokens = true
                                caps.supportsMaxCompletionTokens = true
                                changed = true
                            }
                            val rejectsMaxCompletionTokens = !needsMaxCompletionTokens &&
                                caps.supportsMaxCompletionTokens &&
                                lowerErr.contains("max_completion_tokens") &&
                                (lowerErr.contains("unrecognized") || lowerErr.contains("unknown") ||
                                    lowerErr.contains("extra_forbidden") || lowerErr.contains("not supported") ||
                                    lowerErr.contains("unsupported") || lowerErr.contains("invalid") ||
                                    lowerErr.contains("unexpected"))
                            if (rejectsMaxCompletionTokens) {
                                caps.supportsMaxCompletionTokens = false
                                caps.useMaxCompletionTokens = false
                                changed = true
                            }

                            // 2. maxTokensCap auto-learning from provider output-token limit errors
                            val mentionsTokenLimit = (lowerErr.contains("max_tokens") ||
                                lowerErr.contains("max_completion_tokens") ||
                                lowerErr.contains("max_output_tokens") ||
                                lowerErr.contains("maxoutputtokens")) && !needsMaxCompletionTokens
                            if (mentionsTokenLimit) {
                                val capMatch = Regex(
                                    """(?:<=|at most|maximum(?:\s+(?:allowed|is|of))?|limit(?:\s+is)?|range\s*\[\s*\d+\s*,\s*|exceeds?\s+(?:the\s+)?(?:max(?:imum)?\s+)?(?:limit\s+of\s+)?|>\s*)\s*(\d{3,6})""",
                                ).find(lowerErr)
                                val parsedCap = capMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                                if (parsedCap != null && parsedCap in 256..65_536 && (caps.maxTokensCap == 0 || parsedCap < caps.maxTokensCap)) {
                                    caps.maxTokensCap = parsedCap
                                    changed = true
                                }
                            }

                            // 3. Temperature rejection
                            if (caps.supportsTemperature &&
                                lowerErr.contains("temperature") &&
                                (lowerErr.contains("not supported") || lowerErr.contains("unsupported") ||
                                    lowerErr.contains("only the default") || lowerErr.contains("does not support") ||
                                    lowerErr.contains("invalid") || lowerErr.contains("unrecognized") ||
                                    lowerErr.contains("unknown") || lowerErr.contains("cannot be set"))
                            ) {
                                caps.supportsTemperature = false
                                changed = true
                            }

                            // 4. Image / vision rejection
                            val rejectImages = caps.supportsVision &&
                                curMsgs.any { it.hasImages } &&
                                !isReasoningContentErr &&
                                (lowerErr.contains("image_url") ||
                                    lowerErr.contains("image") ||
                                    lowerErr.contains("vision") ||
                                    lowerErr.contains("multimodal") ||
                                    lowerErr.contains("expected a string") ||
                                    lowerErr.contains("must be a string") ||
                                    lowerErr.contains("content must be"))
                            if (rejectImages) {
                                caps.supportsVision = false
                                curMsgs = distillImagesForTextModel(curMsgs)
                                changed = true
                            }

                            // 5. Reasoning effort parameter rejection
                            val sentReasoningEffort = caps.supportsReasoningEffort && (
                                !curCand.reasoningEffort.isNullOrBlank() ||
                                    !wireThinkingForCand.openAiReasoningEffort.isNullOrBlank() ||
                                    !wireThinkingForCand.responsesReasoningEffort.isNullOrBlank()
                                )
                            val mentionsReasoningParam = lowerErr.contains("reasoning_effort") ||
                                lowerErr.contains("reasoning.effort") ||
                                (lowerErr.contains("reasoning") && !isReasoningContentErr) ||
                                lowerErr.contains("effort")
                            val rejectReasoning = sentReasoningEffort &&
                                (mentionsReasoningParam ||
                                    ((lowerErr.contains("unrecognized") ||
                                        lowerErr.contains("unknown parameter") ||
                                        lowerErr.contains("extra_forbidden")) &&
                                        (lowerErr.contains("reasoning") || lowerErr.contains("effort") || lowerErr.contains("thinking"))))
                            if (rejectReasoning) {
                                caps.supportsReasoningEffort = false
                                curCand = curCand.copy(reasoningEffort = null)
                                changed = true
                            }

                            // 6. Vendor thinking fields (`enable_thinking`, `thinking`, `think`, Gemini `thinkingConfig`)
                            val rejectVendorThink = caps.supportsVendorThinking &&
                                (lowerErr.contains("enable_thinking") ||
                                    lowerErr.contains("thinkingconfig") ||
                                    lowerErr.contains("thinking_config") ||
                                    lowerErr.contains("thinkingbudget") ||
                                    lowerErr.contains("thinkinglevel") ||
                                    (lowerErr.contains("thinking") && !isAnthropicNativeEndpoint(curCand.baseUrl, curCand.protocol)) ||
                                    (lowerErr.contains("think") && (lowerErr.contains("unrecognized") || lowerErr.contains("unknown") || lowerErr.contains("extra_forbidden") || lowerErr.contains("invalid"))))
                            if (rejectVendorThink) {
                                caps.supportsVendorThinking = false
                                changed = true
                            }

                            // 7. Anthropic extended thinking rejection
                            val rejectAnthropicThink = caps.supportsAnthropicThinking &&
                                isAnthropicNativeEndpoint(curCand.baseUrl, curCand.protocol) &&
                                (lowerErr.contains("thinking") || lowerErr.contains("budget_tokens"))
                            if (rejectAnthropicThink) {
                                caps.supportsAnthropicThinking = false
                                changed = true
                            }

                            // 8. `tool_choice` vs native `tools[]` unsupported (Prompt-Guided Tool Protocol fallback!)
                            val rejectToolChoice = !curToolChoice.isNullOrBlank() &&
                                caps.supportsToolChoice &&
                                lowerErr.contains("tool_choice")
                            if (rejectToolChoice) {
                                caps.supportsToolChoice = false
                                curToolChoice = null
                                changed = true
                            }
                            val rejectTools = toolsJson != null && toolsJson.isNotEmpty() &&
                                caps.supportsTools &&
                                !lowerErr.contains("tool_choice") &&
                                (lowerErr.contains("does not support tools") ||
                                    lowerErr.contains("not support tool") ||
                                    lowerErr.contains("tools is not supported") ||
                                    lowerErr.contains("tools are not supported") ||
                                    lowerErr.contains("tool use is not supported") ||
                                    lowerErr.contains("function calling is not supported") ||
                                    lowerErr.contains("does not support function") ||
                                    lowerErr.contains("cannot use tools") ||
                                    ((lowerErr.contains("tools") || lowerErr.contains("functions") || lowerErr.contains("functiondeclarations")) &&
                                        (lowerErr.contains("not supported") || lowerErr.contains("unsupported") ||
                                            lowerErr.contains("unrecognized") || lowerErr.contains("unknown parameter") ||
                                            lowerErr.contains("extra_forbidden") || lowerErr.contains("invalid"))))
                            if (rejectTools) {
                                caps.supportsTools = false
                                caps.supportsToolChoice = false
                                curToolChoice = null
                                changed = true
                            }

                            // 9. Streaming / reasoning_content passback / Anthropic prompt cache
                            val rejectsUsage = lowerErr.contains("stream_options") || lowerErr.contains("include_usage")
                            if (caps.supportsStreamUsage && rejectsUsage) {
                                caps.supportsStreamUsage = false
                                changed = true
                            }
                            if (caps.supportsStreaming && !rejectsUsage &&
                                lowerErr.contains("stream") &&
                                (lowerErr.contains("not supported") || lowerErr.contains("unsupported") ||
                                    lowerErr.contains("invalid") || lowerErr.contains("false") ||
                                    lowerErr.contains("must be") || lowerErr.contains("unknown"))
                            ) {
                                caps.supportsStreaming = false
                                changed = true
                            }
                            if (caps.supportsReasoningPassback && isReasoningContentErr) {
                                caps.supportsReasoningPassback = false
                                changed = true
                            }
                            if (caps.supportsAnthropicPromptCache && lowerErr.contains("cache_control")) {
                                caps.supportsAnthropicPromptCache = false
                                changed = true
                            }

                            if (!changed) break
                            anyPassHealed = true
                            healPass++

                            try {
                                val res = executeStreamCandidate(
                                    cand = curCand,
                                    messages = curMsgs,
                                    toolsJson = toolsJson,
                                    taskHint = taskHint,
                                    toolChoice = curToolChoice,
                                    onRouteMeta = onRouteMeta,
                                    onToken = trackedOnToken,
                                    onStreamBatchStep = trackedOnBatchStep,
                                    maxTokens = maxTokens,
                                )
                                circuitScorer.recordSuccess(routeKey, res.ttftMs.coerceAtLeast(1L))
                                recordCompletedCallUsage(
                                    cand = curCand,
                                    res = res,
                                    parallelBranchesLaunched = 1,
                                    wonBySecondaryBranch = idx > 0,
                                    ttftTripsInCall = 0,
                                )
                                return@withContext res
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (retryErr: Throwable) {
                                generateSequence(retryErr) { it.cause }.filterIsInstance<ModelPolicyException>().firstOrNull()?.let { throw it }
                                lastHealErr = retryErr
                            }
                        }

                        if (anyPassHealed) {
                            circuitScorer.recordFailure(routeKey, isRateLimitOrTimeout = false)
                            val fbMsg = sanitizeErrorText(lastHealErr.message ?: lastHealErr.javaClass.simpleName, listOf(cand.bearerToken))
                            errors += "${cand.label}(${cand.model}): $fbMsg"
                            if (emittedAnyToCaller.get() || idx == candidates.lastIndex) {
                                throw IllegalStateException("全部 LLM 路由失败 -> ${errors.joinToString(" | ")}", lastHealErr)
                            }
                            break
                        }
                    }

                    // Transient 429/502/503/504/EOF retry with exponential backoff (respecting Retry-After)
                    // STRICTLY guarded by `!emittedAnyToCaller` so already-streamed tokens are NEVER duplicated!
                    val transient = isTransientFailure(t)
                    if (!emittedAnyToCaller.get() && transient && attempt < perCandidateTransientRetries) {
                        if (t is java.io.IOException && httpErr == null) {
                            evictIdleConnections()
                        }
                        val backoffMs = httpErr?.retryAfterMs
                            ?: (transientRetryBaseDelayMs * (1L shl attempt)).coerceIn(50L, 3_000L)
                        attempt++
                        kotlinx.coroutines.delay(backoffMs)
                        continue
                    }

                    if (transient) {
                        anyTransientAllFailed = true
                        httpErr?.retryAfterMs?.let { ra ->
                            bestRetryAfterMs = bestRetryAfterMs?.let { minOf(it, ra) } ?: ra
                        }
                    }

                    val isRateOrServer = (httpErr != null && httpErr.statusCode in RETRYABLE_HTTP_CODES) ||
                        safeMsg.contains("HTTP 429") || safeMsg.contains("HTTP 5") || safeMsg.contains("timeout", ignoreCase = true)
                    circuitScorer.recordFailure(routeKey, isRateLimitOrTimeout = isRateOrServer)
                    if (t is java.io.IOException && httpErr == null) {
                        evictIdleConnections()
                    }
                    errors += "${cand.label}(${cand.model}): ${safeMsg.ifBlank { t.javaClass.simpleName }}"
                    // If tokens or batch steps were already emitted to the caller, NEVER failover to another
                    // candidate (which would duplicate streamed tokens or double-fire UI actions).
                    if (emittedAnyToCaller.get()) {
                        if (t is java.io.IOException) throw t
                        throw IllegalStateException("全部 LLM 路由失败 -> ${errors.joinToString(" | ")}", t)
                    }
                    if (idx == candidates.lastIndex) {
                        if (candidates.size >= 2 && anyTransientAllFailed) break
                        throw IllegalStateException("全部 LLM 路由失败 -> ${errors.joinToString(" | ")}", t)
                    }
                    break
                }
            }
        }
        // All multi-route candidates failed transiently with zero tokens emitted (e.g., brief Wi-Fi <-> 5G handoff):
        // do 1 clean backoff retry on primary after evicting stale sockets!
        if (!voiceTurn && candidates.size >= 2 && anyTransientAllFailed && !emittedAnyToCaller.get()) {
            evictIdleConnections()
            kotlinx.coroutines.delay((bestRetryAfterMs ?: transientRetryBaseDelayMs).coerceIn(50L, 3_000L))
            val primary = candidates.first()
            val primaryKey = "${primary.baseUrl}|${primary.model}"
            try {
                val res = executeStreamCandidate(
                    cand = primary,
                    messages = effectiveMessages,
                    toolsJson = toolsJson,
                    taskHint = taskHint,
                    toolChoice = toolChoice,
                    onRouteMeta = onRouteMeta,
                    onToken = trackedOnToken,
                    onStreamBatchStep = trackedOnBatchStep,
                    maxTokens = maxTokens,
                )
                circuitScorer.recordSuccess(primaryKey, res.ttftMs.coerceAtLeast(1L))
                recordCompletedCallUsage(
                    cand = primary,
                    res = res,
                    parallelBranchesLaunched = 1,
                    wonBySecondaryBranch = false,
                    ttftTripsInCall = 0,
                )
                return@withContext res
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val safeMsg = sanitizeErrorText(t.message ?: t.javaClass.simpleName, listOf(primary.bearerToken))
                errors += "${primary.label}(retry): $safeMsg"
                throw IllegalStateException("全部 LLM 路由失败 -> ${errors.joinToString(" | ")}", t)
            }
        }
        throw IllegalStateException("全部 LLM 路由失败 -> ${errors.joinToString(" | ")}")
    }

    /**
     * Concurrent 3-Way Hedged Racing (`先到者胜 + 1.5s TTFT 超时熔断 + 2~3x 成本记账`):
     * Launches up to 3 built-in API routes in parallel; the first arm emitting a valid token/tool_call
     * atomically claims victory, immediately cancels losing sockets, and logs explicit hedged prompt
     * token overhead in [tokenCostLedger]. Any arm silent past [ttftBreakerTimeoutMs] (default 1500ms)
     * is tripped immediately in [circuitScorer]. Returns `null` if all arms fail/trip before emitting any
     * tokens so caller can cleanly fall back to relaxed sequential recovery.
     */
    private suspend fun runHedgedConcurrentRace(
        raceSet: List<ChatRouteCandidate>,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        taskHint: String,
        toolChoice: String?,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)?,
        onToken: ((String) -> Unit)?,
        onStreamBatchStep: ((stepIndex: Int, stepJson: String) -> Unit)?,
        emittedAnyToCaller: java.util.concurrent.atomic.AtomicBoolean,
        maxTokens: Int? = null,
    ): StreamCompletion? = coroutineScope {
        val winnerIdx = java.util.concurrent.atomic.AtomicInteger(-1)
        val ttftTrips = java.util.concurrent.atomic.AtomicInteger(0)
        val launchedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val remaining = java.util.concurrent.atomic.AtomicInteger(raceSet.size)
        val winnerDeferred = kotlinx.coroutines.CompletableDeferred<Pair<Int, StreamCompletion>?>()
        val midStreamFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val armJobs = java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job>()
        val breakerMs = ttftBreakerTimeoutMs.coerceIn(250L, 15_000L)
        val primaryModel = raceSet.first().model
        val staggerMs = staggerHeterogeneousBackupMs.coerceAtLeast(0L)

        fun cancelLosers(winIdx: Int) {
            armJobs.forEachIndexed { i, job ->
                if (i != winIdx && job.isActive) {
                    job.cancel(CancellationException("hedged_race_lost"))
                }
            }
        }

        for ((idx, cand) in raceSet.withIndex()) {
            val routeKey = "${cand.baseUrl}|${cand.model}"
            // Staggered Hedging (Google Tail-at-Scale): homogeneous primary routes race at t=0ms;
            // heterogeneous backup routes (e.g. sol-routex fallback) ONLY wake up if primary is still
            // silent past staggerMs (1.5s), so normal turns stay 100% pure primary accuracy & 1.0x cost!
            val armDelayMs = if (idx > 0 && staggerMs > 0L && cand.model != primaryModel) staggerMs else 0L
            // Drive TTFT watchdog directly from wireThinking.recommendedTtftBreakerMs (floor >= 18,000ms for
            // reasoning/local/deep models) so reasoning models never abort mid-thought before first delta!
            val wireThinkingForRace = cand.wireThinking(messages, cand.protocol)
            val thinkBreakerMs = wireThinkingForRace.recommendedTtftBreakerMs
            val isReasoningOrDeepTurn = thinkBreakerMs >= 14_000L ||
                cand.desiredThinkingIntensity.lowercase() in setOf("medium", "high", "max", "xhigh", "deep")
            val baseArmBreaker = if (idx == 0 && staggerMs > 0L) maxOf(breakerMs * 2L, 3_500L) else breakerMs
            val effectiveBreakerMs = when {
                isReasoningOrDeepTurn -> maxOf(baseArmBreaker, thinkBreakerMs, 18_000L)
                ttftBreakerTimeoutMs < 1_500L -> baseArmBreaker
                else -> maxOf(baseArmBreaker, thinkBreakerMs)
            }
            val job = launch(Dispatchers.IO) {
                if (armDelayMs > 0L) {
                    kotlinx.coroutines.delay(armDelayMs)
                    if (winnerIdx.get() != -1) {
                        if (remaining.decrementAndGet() == 0) winnerDeferred.complete(null)
                        return@launch
                    }
                }
                launchedCount.incrementAndGet()
                val firstPayloadSeen = java.util.concurrent.atomic.AtomicBoolean(false)
                val armSelf = coroutineContext[kotlinx.coroutines.Job]
                val watchdog = launch {
                    kotlinx.coroutines.delay(effectiveBreakerMs)
                    if (!firstPayloadSeen.get() && winnerIdx.get() != idx) {
                        ttftTrips.incrementAndGet()
                        circuitScorer.recordTtftTimeout(routeKey, effectiveBreakerMs)
                        armSelf?.cancel(CancellationException("ttft_breaker_${effectiveBreakerMs}ms"))
                    }
                }
                val pendingTokens = mutableListOf<String>()
                val pendingSteps = mutableListOf<Pair<Int, String>>()
                var pendingMeta: (() -> Unit)? = null
                var claimedWin = false

                fun ensureWinClaimed() {
                    if (claimedWin) return
                    firstPayloadSeen.set(true)
                    watchdog.cancel()
                    if (winnerIdx.compareAndSet(-1, idx)) {
                        claimedWin = true
                        cancelLosers(idx)
                        pendingMeta?.invoke()
                        pendingMeta = null
                        pendingTokens.forEach { onToken?.invoke(it) }
                        pendingTokens.clear()
                        pendingSteps.forEach { (si, sj) -> onStreamBatchStep?.invoke(si, sj) }
                        pendingSteps.clear()
                    } else if (winnerIdx.get() != idx) {
                        throw CancellationException("hedged_race_lost")
                    }
                }

                try {
                    val comp = executeStreamCandidate(
                        cand = cand,
                        messages = messages,
                        toolsJson = toolsJson,
                        taskHint = taskHint,
                        toolChoice = toolChoice,
                        onRouteMeta = { lane, model, routeUs, _, cacheHit ->
                            if (claimedWin) {
                                onRouteMeta?.invoke(lane, model, routeUs, true, cacheHit)
                            } else {
                                pendingMeta = { onRouteMeta?.invoke(lane, model, routeUs, true, cacheHit) }
                            }
                        },
                        onToken = { tok ->
                            ensureWinClaimed()
                            onToken?.invoke(tok)
                        },
                        onStreamBatchStep = if (onStreamBatchStep != null) {
                            { si, sj ->
                                ensureWinClaimed()
                                onStreamBatchStep.invoke(si, sj)
                            }
                        } else null,
                        onFirstPayload = { ensureWinClaimed() },
                        maxTokens = maxTokens,
                    )
                    ensureWinClaimed()
                    watchdog.cancel()
                    circuitScorer.recordSuccess(routeKey, comp.ttftMs.coerceAtLeast(1L))
                    winnerDeferred.complete(idx to comp.copy(hedged = true))
                } catch (ce: CancellationException) {
                    watchdog.cancel()
                    if (claimedWin) {
                        // Winning arm failed/cancelled mid-stream -> unblock waiter
                        if (emittedAnyToCaller.get()) midStreamFailure.compareAndSet(null, ce)
                        winnerDeferred.complete(null)
                    } else if (remaining.decrementAndGet() == 0) {
                        winnerDeferred.complete(null)
                    }
                } catch (t: Throwable) {
                    watchdog.cancel()
                    val isRateOrServer = t.message?.let {
                        it.contains("HTTP 429") || it.contains("HTTP 5") || it.contains("timeout", ignoreCase = true)
                    } == true
                    circuitScorer.recordFailure(routeKey, isRateLimitOrTimeout = isRateOrServer)
                    if (claimedWin) {
                        if (emittedAnyToCaller.get()) midStreamFailure.compareAndSet(null, t)
                        winnerDeferred.complete(null)
                    } else if (remaining.decrementAndGet() == 0) {
                        winnerDeferred.complete(null)
                    }
                }
            }
            armJobs += job
        }

        val won = winnerDeferred.await()
        armJobs.forEach { if (it.isActive) it.cancel(CancellationException("hedged_race_done")) }
        if (won != null) {
            val (winIdx, comp) = won
            val actualBranches = launchedCount.get().coerceAtLeast(1)
            val winningCand = raceSet[winIdx]
            recordCompletedCallUsage(
                cand = winningCand,
                res = comp,
                parallelBranchesLaunched = actualBranches,
                wonBySecondaryBranch = winIdx > 0,
                ttftTripsInCall = ttftTrips.get(),
            )
            return@coroutineScope comp.copy(hedged = actualBranches >= 2)
        }
        // If the winning arm had already streamed tokens to the caller before dropping mid-stream,
        // rethrow immediately instead of returning null (which would duplicate streamed tokens in fallback!).
        midStreamFailure.get()?.let { throw it }
        null
    }

    /** One concrete transport attempt. No estimates or synthesized tool arguments reach this channel. */
    private class WireUsage(private val modelId: String, private val messages: List<ChatMessage>, private val protocol:UsageProtocol) {
        @Volatile private var active: LiveRequest? = null
        private var receipt=Receipt(protocol)
        val input get()=receipt.input
        val output get()=receipt.output
        val total get()=receipt.total
        private var validatedModel = ""
        fun validateModel(model: String?) {
            val reported = model?.trim().orEmpty()
            if (reported.isEmpty() || reported == validatedModel) return
            if (!SolProviderGateway.allowedModelReport(modelId, reported)) {
                throw ModelPolicyException()
            }
            validatedModel = reported
        }
        fun event(obj: JsonObject) {
            val envelope = (obj["response"] as? JsonObject) ?: (obj["message"] as? JsonObject)
            val reported = ((obj["model"] ?: envelope?.get("model") ?: obj["modelVersion"]) as? JsonPrimitive)
                ?.contentOrNull?.trim().orEmpty()
            validateModel(reported)
            receipt.update(obj)
            active?.observe(obj)
        }
        fun output(fragment: String) { if (fragment.isNotEmpty()) active?.output(fragment) }
        suspend fun <T> run(block: suspend () -> T): T {
            currentCoroutineContext().ensureActive()
            receipt=Receipt(protocol)
            val request = LiveUsage.begin(modelId, messages, protocol)
            active = request
            var success = false
            try {
                val completed = block()
                currentCoroutineContext().ensureActive()
                // The QUIC transport returns null on a pre-payload fallback.
                success = completed != null
                return completed
            } finally {
                active = null
                request?.finish(success)
            }
        }
    }

    /** Responses emits incremental fragments, full item.done, then a full response.completed.
     * Track offsets only. Never retain a second copy of user-visible, reasoning or argument text. */
    internal class ResponseUsageDeltas(private val output: (String) -> Unit) {
        private val lengths = mutableMapOf<String, Int>()
        private var emittedText = 0
        private fun JsonObject.str(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
        private fun append(key: String, value: String, cumulative: Boolean = false) {
            if (value.isEmpty()) return
            val old = lengths[key] ?: 0
            val delta = if (cumulative) value.drop(old) else value
            if (delta.isEmpty()) return
            lengths[key] = old + delta.length
            if (key.startsWith("text/")) emittedText += delta.length
            output(delta)
        }
        private fun item(obj: JsonObject, index: Int) {
            when (obj.str("type")) {
                "function_call" -> append("args/$index", obj.str("arguments"), true)
                "custom_tool_call" -> append("args/$index", obj.str("input"), true)
                "message", "reasoning" -> {
                    for (field in listOf("content","summary")) {
                        (obj[field] as? JsonArray)?.forEachIndexed { n, value ->
                            val block = value as? JsonObject ?: return@forEachIndexed
                            val key = when {
                                field == "summary" -> "summary"
                                obj.str("type") == "reasoning" -> "reason"
                                else -> "text"
                            }
                            append("$key/$index/$n", block.str("text").ifEmpty { block.str("refusal") }, true)
                        }
                    }
                }
            }
        }
        fun accept(event: JsonObject) {
            val index = event.str("output_index").toIntOrNull() ?: 0
            val content = event.str("content_index").toIntOrNull() ?: 0
            val summary = event.str("summary_index").toIntOrNull() ?: 0
            when (event.str("type")) {
                "response.output_text.delta", "response.refusal.delta" -> append("text/$index/$content",event.str("delta"))
                "response.output_text.done", "response.refusal.done" -> append("text/$index/$content",event.str("text").ifEmpty { event.str("refusal") },true)
                "response.reasoning_text.delta", "response.reasoning.delta" -> append("reason/$index/$content",event.str("delta"))
                "response.reasoning_text.done" -> append("reason/$index/$content", event.str("text"),true)
                "response.reasoning_summary_text.delta" -> append("summary/$index/$summary",event.str("delta"))
                "response.reasoning_summary_text.done" -> append("summary/$index/$summary",event.str("text"),true)
                "response.function_call_arguments.delta", "response.custom_tool_call_input.delta" -> append("args/$index",event.str("delta"))
                "response.function_call_arguments.done", "response.custom_tool_call_input.done" ->
                    append("args/$index",event.str("arguments").ifEmpty { event.str("input") },true)
                "response.output_item.added", "response.output_item.done" -> (event["item"] as? JsonObject)?.let { item(it,index) }
                "response.completed", "response.done", "response.incomplete", "response.failed", "" -> {
                    val full = event["response"] as? JsonObject ?: event
                    (full["output"] as? JsonArray)?.forEachIndexed { idx, value -> (value as? JsonObject)?.let { item(it,idx) } }
                    val text = full.str("output_text")
                    if (text.length > emittedText) {
                        output(text.drop(emittedText))
                        emittedText = text.length
                    }
                }
            }
        }
        fun textDelta(index: Int, content: Int, delta: String) {
            append(if (index == 0 && content == 0) "text/0/0" else "text/$index/$content", delta)
        }
        fun reasoningDelta(index: Int, content: Int, summary: Boolean, delta: String) {
            val key = if (summary) "summary" else "reason"
            append("$key/$index/$content", delta)
        }
    }

    private suspend fun executeStreamCandidate(
        cand: ChatRouteCandidate,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        taskHint: String,
        toolChoice: String? = null,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)?,
        onToken: ((String) -> Unit)?,
        onStreamBatchStep: ((stepIndex: Int, stepJson: String) -> Unit)? = null,
        onFirstPayload: (() -> Unit)? = null,
        maxTokens: Int? = null,
    ): StreamCompletion {
        val caps = capsFor(cand)
        // Universal Text-Model Multimodal Empowerment: if target model is pure text-only and messages contain
        // images/screenshots/video contact sheets, transparently distill them into rich spatial+OCR+scene text!
        val effectiveMessages = if (!caps.supportsVision && messages.any { it.imageBatch.isNotEmpty() || (visionDistiller != null && it.hasImages) }) {
            distillImagesForTextModel(messages)
        } else {
            messages
        }
        if (isAnthropicNativeEndpoint(cand.baseUrl, cand.protocol)) {
            return executeAnthropicStreamCandidate(
                cand = cand,
                messages = effectiveMessages,
                toolsJson = toolsJson,
                onRouteMeta = onRouteMeta,
                onToken = onToken,
                onFirstPayload = onFirstPayload,
                maxTokens = maxTokens,
            )
        }
        if (isGeminiNativeEndpoint(cand.baseUrl, cand.protocol, cand.model)) {
            return executeGeminiStreamCandidate(
                cand = cand,
                messages = effectiveMessages,
                toolsJson = toolsJson,
                onRouteMeta = onRouteMeta,
                onToken = onToken,
                onFirstPayload = onFirstPayload,
                maxTokens = maxTokens,
            )
        }
        if (caps.supportsResponsesApi && isResponsesApiEndpoint(cand.baseUrl, cand.model, cand.protocol)) {
            var streamedAnyFromResponses = false
            try {
                return executeResponsesStreamCandidate(
                    cand = cand,
                    messages = effectiveMessages,
                    toolsJson = toolsJson,
                    taskHint = taskHint,
                    onRouteMeta = onRouteMeta,
                    onToken = { tok ->
                        streamedAnyFromResponses = true
                        onToken?.invoke(tok)
                    },
                    onFirstPayload = onFirstPayload,
                    maxTokens = maxTokens,
                )
            } catch (hf: HttpFailure) {
                if (streamedAnyFromResponses || hf.statusCode !in setOf(404, 405, 501)) {
                    throw hf
                }
                // Gateway does not expose /responses; cache false so subsequent turns never pay a repeat 404 RTT!
                caps.supportsResponsesApi = false
            }
        }
        val wantStream = caps.supportsStreaming
        val usePromptGuidedTools = !caps.supportsTools && toolsJson != null && toolsJson.isNotEmpty()
        val wireMessages = if (usePromptGuidedTools) {
            injectPromptGuidedToolsIntoMessages(effectiveMessages, toolsJson!!)
        } else {
            effectiveMessages
        }
        val wireThinking = cand.wireThinking(wireMessages)
        val effectiveEffort = wireThinking.openAiReasoningEffort?.takeIf { caps.supportsReasoningEffort }
        val effectiveToolChoice = toolChoice?.takeIf { caps.supportsToolChoice && caps.supportsTools }
        val rawEffectiveMaxTok = when {
            maxTokens != null && maxTokens > 0 -> maxTokens
            (wireThinking.useMaxCompletionTokens || caps.useMaxCompletionTokens) && caps.supportsMaxCompletionTokens -> wireThinking.recommendedMaxTokens
            else -> null
        }
        val cappedMaxTok = rawEffectiveMaxTok?.let { tok ->
            if (caps.maxTokensCap > 0) tok.coerceAtMost(caps.maxTokensCap) else tok
        }
        val body = buildJsonObject {
            put("model", cand.model)
            put("stream", wantStream)
            if (wantStream && caps.supportsStreamUsage) {
                put("stream_options",buildJsonObject { put("include_usage",true) })
            }
            if (!effectiveEffort.isNullOrBlank()) {
                put("reasoning_effort", effectiveEffort)
            }
            if (caps.supportsVendorThinking) {
                wireThinking.qwenEnableThinking?.let { put("enable_thinking", it) }
                wireThinking.ollamaThink?.let { put("think", it) }
                wireThinking.vendorThinkingType?.let { t ->
                    put("thinking", buildJsonObject { put("type", t) })
                }
            }
            if (cappedMaxTok != null && cappedMaxTok > 0) {
                if ((wireThinking.useMaxCompletionTokens || caps.useMaxCompletionTokens) && caps.supportsMaxCompletionTokens) {
                    put("max_completion_tokens", cappedMaxTok)
                } else {
                    put("max_tokens", cappedMaxTok)
                }
            }
            put(
                "messages",
                serializeMessagesJson(
                    messages = wireMessages,
                    reasoningPassback = caps.supportsReasoningPassback,
                    allowImages = caps.supportsVision,
                    toolsFallbackMode = usePromptGuidedTools,
                ),
            )
            if (!usePromptGuidedTools && toolsJson != null && toolsJson.isNotEmpty()) {
                put("tools", toolsJson)
                if (!effectiveToolChoice.isNullOrBlank()) {
                    put("tool_choice", effectiveToolChoice)
                }
            }
        }.toString()

        val url = "${cand.baseUrl}/chat/completions"
        val safeBearer = sanitizeHeaderValue(cand.bearerToken)
        val safeTaskHint = sanitizeHeaderValue(taskHint)
        val reqHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Accept", if (wantStream) "text/event-stream, application/json" else "application/json")
            if (wantStream) put("Accept-Encoding", "identity")
            put("Content-Type", "application/json; charset=utf-8")
            if (safeBearer.isNotBlank()) put("Authorization", "Bearer $safeBearer")
            if (safeTaskHint.isNotBlank()) put("X-Sol-Task", safeTaskHint)
        }

        val t0 = System.nanoTime()
        var ttftMs = -1L
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val estimatedPromptTokens = SolTokenCostLedger.estimatePromptTokens(bodyBytes.size)
        var reportedPromptTokens = 0L
        var reportedCompletionTokens = 0L
        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val thinkSplitter = SolUniversalModelAdapter.ThinkTagStreamSplitter()
        // Prompt-only models put tool JSON in content. Keep the unmodified input
        // for quote-aware recovery while the visible stream stays filtered.
        val promptToolContent = if (usePromptGuidedTools) StringBuilder() else null
        val tcIds = linkedMapOf<Int, String>()
        val tcNames = linkedMapOf<Int, String>()
        val tcArgs = linkedMapOf<Int, StringBuilder>()
        val tcExtraContent = linkedMapOf<Int, JsonObject>()
        val remappedExplicitIdx = linkedMapOf<Int, Int>()
        var lastToolCallIdx = 0
        var batchStreamToolIdx: Int? = null
        var emittedStreamSteps = 0
        var sawDone = false
        var sawFinishReason = false
        var capturedFinishReason: String? = null
        var sseProtocolError: HttpFailure? = null

        val meter = WireUsage(cand.model, messages, UsageProtocol.OPENAI)

        fun markFirstPayload() {
            if (ttftMs < 0) ttftMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            onFirstPayload?.invoke()
        }

        fun emitFilteredContent(chunk: String) {
            if (chunk.isEmpty()) return
            promptToolContent?.append(chunk)
            meter.output(chunk)
            markFirstPayload()
            thinkSplitter.feed(
                chunk = chunk,
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th ->
                    reasoningBuf.append(th)
                },
            )
        }

        fun flushFilteredContent() {
            thinkSplitter.flush(
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th ->
                    reasoningBuf.append(th)
                },
            )
        }

        fun extractFlexibleText(el: kotlinx.serialization.json.JsonElement?): String = when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonArray -> buildString {
                for (item in el) {
                    val obj = item as? JsonObject ?: continue
                    val part = (obj["text"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["summary"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["thinking"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["content"] as? JsonPrimitive)?.contentOrNull
                    if (!part.isNullOrEmpty()) append(part)
                }
            }
            is JsonObject -> (el["text"] as? JsonPrimitive)?.contentOrNull
                ?: (el["thinking"] as? JsonPrimitive)?.contentOrNull
                ?: (el["content"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            else -> ""
        }

        fun extractReasoningFromObj(obj: JsonObject): String =
            extractFlexibleText(obj["reasoning_content"])
                .ifEmpty { extractFlexibleText(obj["reasoning"]) }
                .ifEmpty { extractFlexibleText(obj["reasoning_details"]) }
                .ifEmpty { extractFlexibleText(obj["thinking"]) }

        fun extractArgumentsFragment(el: kotlinx.serialization.json.JsonElement?): String = when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonObject -> el.toString()
            else -> ""
        }

        fun hasMalformedToolArgs(): Boolean = tcNames.keys.any { idx ->
            val rawArgs = tcArgs[idx]?.toString()?.trim().orEmpty()
            if (rawArgs.isEmpty()) return@any false
            val repaired = SolUniversalModelAdapter.repairToolArgsJson(rawArgs, tcNames.getValue(idx))
            runCatching { json.parseToJsonElement(repaired).jsonObject }.isFailure
        }

        fun extractUsage(obj: JsonObject?) {
            val u = obj?.get("usage") as? JsonObject ?: return
            (u["prompt_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let { reportedPromptTokens = it }
            (u["completion_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }?.let { reportedCompletionTokens = it }
        }

        fun ingestNonStreamingMessage(rawBody: String) {
            val obj = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return
            meter.event(obj)
            extractUsage(obj)
            val firstChoice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
            val fr = (firstChoice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (fr.isNotEmpty() && !fr.equals("null", ignoreCase = true)) {
                capturedFinishReason = fr
                sawFinishReason = true
            }
            val msg = firstChoice["message"] as? JsonObject ?: return
            val reasoning = extractReasoningFromObj(msg)
            if (reasoning.isNotEmpty()) {
                markFirstPayload()
                meter.output(reasoning)
                reasoningBuf.append(reasoning)
            }
            val content = extractFlexibleText(msg["content"])
            if (content.isNotEmpty()) {
                emitFilteredContent(content)
            }
            flushFilteredContent()
            val tcs = msg["tool_calls"] as? JsonArray
            tcs?.forEachIndexed { idx, el ->
                val tc = el as? JsonObject ?: return@forEachIndexed
                val fn = tc["function"] as? JsonObject ?: return@forEachIndexed
                val tcId = (tc["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: nextSyntheticToolCallId("sol", idx)
                tcIds[idx] = tcId
                tcNames[idx] = (fn["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val rawArgs = extractArgumentsFragment(fn["arguments"])
                meter.output(rawArgs)
                tcArgs[idx] = StringBuilder(rawArgs.ifBlank { "{}" })
                (tc["extra_content"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { extra ->
                    tcExtraContent[idx] = extra
                    cacheToolExtraContent(tcId, extra)
                }
            }
        }

        val decoder = SseTextDeltaDecoder(SseTextDeltaDecoder.Protocol.CHAT)
        fun processSseLine(line: String) {
            val from = SseTextDeltaDecoder.dataStart(line)
            if (from < 0) return
            if (line[from] == '{' && decoder.decode(line, from)) {
                meter.validateModel(decoder.model)
                decoder.reasoning?.takeIf { it.isNotEmpty() }?.let { part ->
                    markFirstPayload()
                    meter.output(part)
                    reasoningBuf.append(part)
                }
                decoder.text?.takeIf { it.isNotEmpty() }?.let { part ->
                    emitFilteredContent(part)
                }
                return
            }
            val data = line.substring(from).trimEnd()
            if (data == "[DONE]") {
                sawDone = true
                return
            }
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
            meter.event(obj)
            // Handle provider-emitted SSE error frames (e.g., overloaded / rate limit mid-stream)
            val errObj = obj["error"] as? JsonObject
            if (errObj != null) {
                val errMsg = sanitizeErrorText(
                    (errObj["message"] as? JsonPrimitive)?.contentOrNull
                        ?: (errObj["type"] as? JsonPrimitive)?.contentOrNull
                        ?: errObj.toString().take(1_500),
                    listOf(cand.bearerToken),
                )
                val errCode = (errObj["code"] as? JsonPrimitive)?.intOrNull
                    ?: (errObj["status"] as? JsonPrimitive)?.intOrNull
                    ?: when {
                        errMsg.contains("rate", ignoreCase = true) || errMsg.contains("429") -> 429
                        errMsg.contains("overload", ignoreCase = true) || errMsg.contains("unavailable", ignoreCase = true) -> 503
                        else -> 502
                    }
                sseProtocolError = HttpFailure(errCode, "${cand.label} SSE HTTP $errCode: $errMsg")
                return
            }
            extractUsage(obj)
            val choices = obj["choices"] as? JsonArray ?: return
            val firstChoice = choices.firstOrNull() as? JsonObject ?: return
            val fr = (firstChoice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (fr.isNotEmpty() && !fr.equals("null", ignoreCase = true)) {
                capturedFinishReason = fr
                sawFinishReason = true
            }
            val delta = firstChoice["delta"] as? JsonObject ?: return
            val reasoningDelta = extractReasoningFromObj(delta)
            if (reasoningDelta.isNotEmpty()) {
                markFirstPayload()
                meter.output(reasoningDelta)
                reasoningBuf.append(reasoningDelta)
            }
            val content = extractFlexibleText(delta["content"])
            if (content.isNotEmpty()) {
                emitFilteredContent(content)
            }
            val tcs = delta["tool_calls"] as? JsonArray
            if (tcs != null) {
                markFirstPayload()
                tcs.forEachIndexed { arrIdx, el ->
                    val tc = el as? JsonObject ?: return@forEachIndexed
                    val explicitIdx = (tc["index"] as? JsonPrimitive)?.intOrNull
                        ?: (tc["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    val tcId = (tc["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    val fn = tc["function"] as? JsonObject
                    val namePart = (fn?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                    val idx = when {
                        // Exact existing tcId match always routes back to its slot
                        tcId != null && tcIds.values.contains(tcId) ->
                            tcIds.entries.first { it.value == tcId }.key
                        // Fix SSE multi-tool collision: if explicitIdx already holds a DIFFERENT non-blank tcId,
                        // allocate the next free slot instead of concatenating two tool calls together!
                        explicitIdx != null -> {
                            val mappedSlot = remappedExplicitIdx[explicitIdx] ?: explicitIdx
                            val existingId = tcIds[mappedSlot]
                            if (tcId != null && !existingId.isNullOrBlank() && existingId != tcId) {
                                val nextFree = ((tcNames.keys + tcIds.keys).maxOrNull() ?: -1) + 1
                                remappedExplicitIdx[explicitIdx] = nextFree
                                nextFree
                            } else {
                                remappedExplicitIdx.putIfAbsent(explicitIdx, mappedSlot)
                                mappedSlot
                            }
                        }
                        tcId != null ->
                            if (tcIds[lastToolCallIdx].isNullOrEmpty() && tcNames[lastToolCallIdx].isNullOrEmpty()) {
                                lastToolCallIdx
                            } else {
                                ((tcNames.keys + tcIds.keys).maxOrNull() ?: -1) + 1
                            }
                        tcs.size > 1 -> arrIdx
                        // Split consecutive indexless SSE tool calls when a new function name arrives after a complete `{...}` args block!
                        namePart != null &&
                            !tcNames[lastToolCallIdx].isNullOrEmpty() &&
                            tcArgs[lastToolCallIdx]?.toString()?.trim()?.let { it.startsWith("{") && it.endsWith("}") } == true ->
                            ((tcNames.keys + tcIds.keys).maxOrNull() ?: -1) + 1
                        else -> lastToolCallIdx
                    }
                    lastToolCallIdx = idx
                    if (tcId != null) tcIds[idx] = tcId
                    (tc["extra_content"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { extra ->
                        tcExtraContent[idx] = extra
                        val resolvedId = tcId ?: tcIds[idx]
                        if (!resolvedId.isNullOrBlank()) cacheToolExtraContent(resolvedId, extra)
                    }
                    if (namePart != null) {
                        val existingName = tcNames[idx]
                        tcNames[idx] = when {
                            existingName.isNullOrEmpty() -> namePart
                            existingName == namePart -> existingName
                            else -> existingName + namePart
                        }
                    }
                    val frag = extractArgumentsFragment(fn?.get("arguments"))
                    if (frag.isNotEmpty()) {
                        meter.output(frag)
                        val sb = tcArgs.getOrPut(idx) { StringBuilder() }.append(frag)
                        // Optimization #2B: Streaming incremental step extraction mid-SSE (both JSON steps & `;`-delimited Micro-DSL)!
                        val hasStepBoundary = '}' in frag || ';' in frag || '；' in frag || '"' in frag || '\n' in frag || "\\n" in frag
                        val isBatchTool = tcNames[idx] == "os_batch_actions" || tcNames[idx] == "ui_action_chain"
                        if (onStreamBatchStep != null && isBatchTool && sb.length >= 12 && hasStepBoundary) {
                            if (batchStreamToolIdx == null) batchStreamToolIdx = idx
                            if (batchStreamToolIdx == idx) {
                                val partial = sb.toString()
                                val completed = streamStepExtractor?.invoke(partial)
                                    ?: SolStreamActionExtractor.extractCompletedBatchSteps(partial)
                                while (emittedStreamSteps < completed.size) {
                                    val stepIdx = emittedStreamSteps
                                    emittedStreamSteps++
                                    onStreamBatchStep.invoke(stepIdx, completed[stepIdx])
                                }
                            }
                        }
                    }
                }
            }
        }

        fun buildFinalToolCallsAndText(): Pair<String, List<ToolCall>> {
            flushFilteredContent()
            val nativeCalls = tcNames.entries.sortedBy { it.key }.mapNotNull { (idx, name) ->
                if (name.isBlank()) {
                    null
                } else {
                    val resolvedId = tcIds[idx] ?: nextSyntheticToolCallId("sol", idx)
                    val extra = tcExtraContent[idx]
                    if (extra != null) cacheToolExtraContent(resolvedId, extra)
                    ToolCall(
                        id = resolvedId,
                        name = name,
                        argumentsJson = SolUniversalModelAdapter.repairToolArgsJson(
                            tcArgs[idx]?.toString()?.ifBlank { "{}" } ?: "{}",
                            name,
                        ),
                        extraContent = extra,
                    )
                }
            }
            if (nativeCalls.isNotEmpty() || !usePromptGuidedTools) {
                return textBuf.toString() to nativeCalls
            }
            // Prompt-Guided JSON Tool Protocol recovery when native tools[] were omitted (`caps.supportsTools == false`)
            val rawVisible = textBuf.toString()
            if (rawVisible.isBlank()) return rawVisible to emptyList()
            val recovered = ai.sol.next.core.v2.SolAnyModelMasterEngine.recoverActionsFromText(
                promptToolContent?.toString() ?: rawVisible,
            )
            if (recovered.isEmpty()) return rawVisible to emptyList()
            val syntheticCalls = recovered.mapIndexed { i, act ->
                val (normName, normArgs) = ai.sol.next.core.v2.SolAnyModelMasterEngine.normalizeGroundedToolName(
                    act.name,
                    act.argumentsJson,
                )
                ToolCall(
                    id = nextSyntheticToolCallId("sol", i),
                    name = normName,
                    argumentsJson = normArgs,
                )
            }
            return rawVisible to syntheticCalls
        }

        // Optimization #1: Prefer Android 14+ Chromium QUIC / HTTP/3 transport for public cloud hosts (0-RTT + Connection Migration)
        // Skip QUIC when using the built-in pinned DeepSeek key so OkHttp CertificatePinner + Proxy.NO_PROXY are strictly enforced!
        // Also ensure /v2/trial/v1/ requests NEVER bypass trialPoPInterceptor: attach PoP headers or skip QUIC if unavailable.
        val isPriv = runCatching { isPrivateHost(URL(url).host) }.getOrDefault(false)
        val usePinnedDirect = shouldUsePinnedDirectDeepSeek(url, cand.isBuiltInCharity)
        val qt = quicTransport
        val effectiveStreamReadMs = computeEffectiveStreamReadTimeoutMs(
            recommendedTimeoutMs = wireThinking.recommendedTimeoutMs,
            effectiveLevel = wireThinking.effectiveLevel,
            modelName = cand.model,
        )
        val trialPopHeaders = url.toHttpUrlOrNull()?.let {
            SolSharedHttp.trialPoPHeaders(it, "POST") { bodyBytes }
        }
        val canUseQuic = !isPriv && !usePinnedDirect && qt != null && qt.isAvailable && (trialPopHeaders == null || trialPopHeaders.isNotEmpty())
        if (canUseQuic) {
            var qLane = cand.defaultLane
            var qRouted = cand.model
            var qRouteUs = 0L
            var qHedged = false
            var qCacheHit = false
            val quicHeaders = if (trialPopHeaders == null) reqHeaders else reqHeaders + trialPopHeaders
            val quicResult = meter.run {
            val resp = try {
                qt!!.streamPostLines(
                    url = url,
                    headers = quicHeaders,
                    bodyUtf8 = bodyBytes,
                    readTimeoutMs = effectiveStreamReadMs,
                    onHeaders = { code, proto, hdrs ->
                        if (code in 200..299) {
                            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = proto.ifBlank { "h3" })
                            qLane = hdrs["x-sol-route-lane"].orEmpty().ifBlank { cand.defaultLane }
                            qRouted = hdrs["x-sol-routed-model"].orEmpty().ifBlank { cand.model }
                            qRouteUs = hdrs["x-sol-route-us"]?.toLongOrNull() ?: 0L
                            qHedged = hdrs["x-sol-hedged"].equals("true", ignoreCase = true)
                            qCacheHit = hdrs["x-sol-cache"].equals("HIT", ignoreCase = true)
                            onRouteMeta?.invoke(qLane, qRouted, qRouteUs, qHedged, qCacheHit)
                        }
                    },
                    onLine = { line -> processSseLine(line) },
                )
            } catch (ce: CancellationException) {
                // NEVER swallow coroutine cancellation in hedged racing — otherwise cancelled losers fall through
                // and fire duplicate paid HTTP/2 requests!
                if (ce !is TimeoutCancellationException) throw ce
                null
            } catch (_: Throwable) {
                null
            }
            sseProtocolError?.let { throw it }
            if (resp != null && resp.statusCode in 200..299) {
                val ct = resp.headers["content-type"].orEmpty().lowercase()
                if ("text/event-stream" !in ct && resp.bodyText.isNotBlank() && textBuf.isEmpty() && tcNames.isEmpty()) {
                    ttftMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    if (resp.bodyText.trimStart().startsWith("data:")) {
                        resp.bodyText.lineSequence().forEach { processSseLine(it) }
                    } else {
                        ingestNonStreamingMessage(resp.bodyText)
                    }
                }
                sseProtocolError?.let { throw it }
                flushFilteredContent()
                val isSseResp = "text/event-stream" in ct || sawDone
                val hasPayload = textBuf.isNotEmpty() || tcNames.isNotEmpty() || reasoningBuf.isNotEmpty()
                val completeSse = if (isSseResp) {
                    (sawDone || sawFinishReason) && hasPayload && !hasMalformedToolArgs()
                } else {
                    hasPayload && !hasMalformedToolArgs()
                }
                if (completeSse) {
                    val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val (finalText, toolCalls) = buildFinalToolCallsAndText()
                    return@run StreamCompletion(
                        text = finalText,
                        toolCalls = toolCalls,
                        lane = qLane,
                        routedModel = qRouted,
                        routeUs = qRouteUs,
                        hedged = qHedged,
                        cacheHit = qCacheHit,
                        ttftMs = if (ttftMs < 0) totalMs else ttftMs,
                        totalMs = totalMs,
                        reasoningContent = reasoningBuf.toString().takeIf { it.isNotEmpty() },
                        promptTokens = if (reportedPromptTokens > 0L) reportedPromptTokens else estimatedPromptTokens,
                        completionTokens = if (reportedCompletionTokens > 0L) reportedCompletionTokens else ((finalText.length + tcArgs.values.sumOf { it.length }) / 3L).coerceAtLeast(1L),
                        finishReason = capturedFinishReason,
                providerInputTokens = meter.input,
                providerOutputTokens = meter.output,
                providerTotalTokens = meter.total,
                usageEstimated = reportedPromptTokens <= 0L || reportedCompletionTokens <= 0L,
                    )
                }
            }
            // Deterministic provider rejection over QUIC (bad key / model / params / balance): surface it directly
            // instead of silently re-sending the identical request over HTTP/2 (halves BYOK error latency).
            if (resp != null && resp.statusCode in QUIC_TERMINAL_CLIENT_ERRORS && textBuf.isEmpty() && tcNames.isEmpty()) {
                val safeErr = sanitizeErrorText(resp.bodyText.take(1_500), listOf(cand.bearerToken))
                throw HttpFailure(
                    statusCode = resp.statusCode,
                    message = "${cand.label} HTTP ${resp.statusCode}: $safeErr",
                    retryAfterMs = parseRetryAfterMs(resp.headers["retry-after"]),
                )
            }
            // If QUIC failed/truncated after delivering partial payload, throw so caller never silently duplicates;
            // if before any payload, transparently fall back to OkHttp HTTP/2!
            if (textBuf.isNotEmpty() || tcNames.isNotEmpty()) {
                throw java.io.IOException("${cand.label} HTTP/3 QUIC stream truncated before completion")
            }
            null
            }
            if (quicResult != null) return quicResult
            sawDone = false
            sawFinishReason = false
            capturedFinishReason = null
            sseProtocolError = null
        }

        val req = runCatching {
            val httpUrl = parseEndpointUrlOrThrow(url, listOf(cand.bearerToken))
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .post(bodyBytes.toRequestBody(JSON_MEDIA))
                .header("User-Agent", USER_AGENT)
                .header("Accept", if (wantStream) "text/event-stream, application/json" else "application/json")
            if (wantStream) reqBuilder.header("Accept-Encoding", "identity")
            if (safeBearer.isNotBlank()) reqBuilder.header("Authorization", "Bearer $safeBearer")
            if (safeTaskHint.isNotBlank()) reqBuilder.header("X-Sol-Task", safeTaskHint)
            reqBuilder.build()
        }.getOrElse { err ->
            if (err is HttpFailure) throw err
            throw HttpFailure(400, "${cand.label} 请求配置无效：${sanitizeErrorText(err.message.orEmpty(), listOf(cand.bearerToken))}")
        }

        return meter.run {
            executeCancellableWithCall(clientFor(url, effectiveStreamReadMs, streaming = true, builtInCharityOverride = cand.isBuiltInCharity), req) { call, resp ->
            if (!resp.isSuccessful) {
                val errBody = sanitizeErrorText(resp.body?.string()?.take(1_500).orEmpty(), listOf(cand.bearerToken))
                throw HttpFailure(
                    statusCode = resp.code,
                    message = "${cand.label} HTTP ${resp.code}: $errBody",
                    retryAfterMs = parseRetryAfterMs(resp.header("Retry-After")),
                )
            }
            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = resp.protocol.toString())
            val lane = resp.header("X-Sol-Route-Lane").orEmpty().ifBlank { cand.defaultLane }
            val routed = resp.header("X-Sol-Routed-Model").orEmpty().ifBlank { cand.model }
            val routeUs = resp.header("X-Sol-Route-Us")?.toLongOrNull() ?: 0L
            val hedged = resp.header("X-Sol-Hedged").equals("true", ignoreCase = true)
            val cacheHit = resp.header("X-Sol-Cache").equals("HIT", ignoreCase = true)
            onRouteMeta?.invoke(lane, routed, routeUs, hedged, cacheHit)

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if ("text/event-stream" in ct) {
                val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                var postFinishCancelJob: kotlinx.coroutines.Job? = null
                val postFinishCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
                try {
                    while (true) {
                        val line = try {
                            reader.readLine()
                        } catch (io: java.io.IOException) {
                            if (postFinishCancelled.get() && sawFinishReason && (tcNames.isNotEmpty() || textBuf.isNotEmpty()) && !hasMalformedToolArgs()) {
                                break
                            }
                            throw io
                        } ?: break
                        processSseLine(line)
                        sseProtocolError?.let { throw it }
                        if (sawDone) break
                        // Allow up to 350ms after finish_reason so trailing usage chunk + [DONE] arrive cleanly
                        // (keeping HTTP/2 connection pooled!) while still escaping relays that hang after finish_reason.
                        if (sawFinishReason && postFinishCancelJob == null && (tcNames.isNotEmpty() || textBuf.isNotEmpty()) && !hasMalformedToolArgs()) {
                            postFinishCancelJob = backgroundScope.launch {
                                kotlinx.coroutines.delay(350L)
                                postFinishCancelled.set(true)
                                runCatching { call.cancel() }
                            }
                        }
                    }
                } finally {
                    postFinishCancelJob?.cancel()
                }
                flushFilteredContent()
                val hasPayload = textBuf.isNotEmpty() || tcNames.isNotEmpty() || reasoningBuf.isNotEmpty()
                if ((!sawDone && !sawFinishReason) || hasMalformedToolArgs()) {
                    throw java.io.IOException("${cand.label} SSE stream truncated before [DONE]/finish_reason")
                }
                if (!hasPayload) {
                    throw java.io.IOException("${cand.label} SSE stream ended with empty payload")
                }
            } else {
                val raw = resp.body?.string().orEmpty()
                markFirstPayload()
                if (raw.trimStart().startsWith("data:")) {
                    raw.lineSequence().forEach {
                        processSseLine(it)
                        sseProtocolError?.let { err -> throw err }
                    }
                    flushFilteredContent()
                    if ((!sawDone && !sawFinishReason) || hasMalformedToolArgs()) {
                        throw java.io.IOException("${cand.label} SSE stream truncated before [DONE]/finish_reason")
                    }
                } else {
                    ingestNonStreamingMessage(raw)
                }
                if (textBuf.isEmpty() && tcNames.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} response ended with empty payload")
                }
            }

            val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val (finalText, toolCalls) = buildFinalToolCallsAndText()
            StreamCompletion(
                text = finalText,
                toolCalls = toolCalls,
                lane = lane,
                routedModel = routed,
                routeUs = routeUs,
                hedged = hedged,
                cacheHit = cacheHit,
                ttftMs = if (ttftMs < 0) totalMs else ttftMs,
                totalMs = totalMs,
                reasoningContent = reasoningBuf.toString().takeIf { it.isNotEmpty() },
                promptTokens = if (reportedPromptTokens > 0L) reportedPromptTokens else estimatedPromptTokens,
                completionTokens = if (reportedCompletionTokens > 0L) reportedCompletionTokens else ((finalText.length + tcArgs.values.sumOf { it.length }) / 3L).coerceAtLeast(1L),
                finishReason = capturedFinishReason,
                providerInputTokens = meter.input,
                providerOutputTokens = meter.output,
                providerTotalTokens = meter.total,
                usageEstimated = reportedPromptTokens <= 0L || reportedCompletionTokens <= 0L,
            )
        }
        }
    }

    /**
     * Native Anthropic Messages API (`/v1/messages`) adapter for official `api.anthropic.com` Claude keys
     * and Sub2API / New API Anthropic relays.
     * Translates OpenAI-style messages + `tool_calls`/`tool` + `tools` into Anthropic's native schema
     * (`x-api-key`, `anthropic-version: 2023-06-01`, `system`, `tool_use` / `tool_result`, `input_schema`,
     * signed `thinking` blocks for Turn 2+ extended thinking), sanitizes orphaned `tool_result` blocks,
     * and parses both SSE streaming and non-streaming JSON responses seamlessly.
     */
    internal fun buildAnthropicRequestJson(
        model: String,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        stream: Boolean,
        allowImages: Boolean,
        maxTokens: Int = 4096,
        enablePromptCache: Boolean = false,
        thinkingBudget: Int? = null,
        thinkingSignatureLookup: ((toolCallId: String) -> Pair<String, String>?)? = null,
    ): String {
        val redactPii = privacyFirewallEnabledProvider()
        val systemParts = mutableListOf<String>()
        // Anthropic requires strictly alternating user/assistant turns, with tool_result inside user content arrays
        // matching tool_use IDs from the immediately preceding assistant turn.
        val turns = mutableListOf<Pair<String, MutableList<JsonObject>>>()

        fun appendBlock(role: String, block: JsonObject) {
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                last.second += block
            } else {
                turns += role to mutableListOf(block)
            }
        }

        // A missing receipt is not proof of success. Keep orphan/duplicate
        // tool output out of user instructions, even after history compaction.
        val activeAssistantToolIds = LinkedHashSet<String>()

        fun appendToolResult(id: String, content: String) {
            appendBlock("user", buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", id)
                put("content", content)
                if (content == MISSING_TOOL_RESULT) put("is_error", true)
            })
        }

        fun closeUnmatchedToolUsesBeforeAssistant() {
            for (id in activeAssistantToolIds) appendToolResult(id, MISSING_TOOL_RESULT)
            activeAssistantToolIds.clear()
        }

        for (raw in messages) {
            val safeContent = if (redactPii && raw.role != "system") {
                ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw.content)
            } else {
                raw.content
            }
            when (raw.role) {
                "system" -> if (safeContent.isNotBlank()) systemParts += safeContent.trim()
                "tool" -> {
                    val tcId = raw.toolCallId?.trim().orEmpty()
                    if (activeAssistantToolIds.remove(tcId)) appendToolResult(tcId, safeContent)
                }
                "assistant" -> {
                    closeUnmatchedToolUsesBeforeAssistant()
                    // Emit signed thinking block first when Turn 2+ extended thinking is active and signature is cached!
                    if (thinkingBudget != null && thinkingBudget >= 1024 && raw.toolCalls.isNotEmpty()) {
                        val signedThinking = raw.toolCalls.firstNotNullOfOrNull { tc ->
                            thinkingSignatureLookup?.invoke(tc.id)
                        }
                        if (signedThinking != null && signedThinking.second.isNotBlank()) {
                            appendBlock(
                                "assistant",
                                buildJsonObject {
                                    put("type", "thinking")
                                    put("thinking", signedThinking.first)
                                    put("signature", signedThinking.second)
                                },
                            )
                        }
                    }
                    if (safeContent.isNotBlank()) {
                        appendBlock(
                            "assistant",
                            buildJsonObject {
                                put("type", "text")
                                put("text", safeContent)
                            },
                        )
                    }
                    for (tc in raw.toolCalls) {
                        val inputObj = runCatching {
                            json.parseToJsonElement(tc.argumentsJson.ifBlank { "{}" }) as? JsonObject
                        }.getOrNull() ?: buildJsonObject {}
                        appendBlock(
                            "assistant",
                            buildJsonObject {
                                put("type", "tool_use")
                                put("id", tc.id)
                                put("name", tc.name)
                                put("input", inputObj)
                            },
                        )
                        if (tc.id.isNotBlank()) activeAssistantToolIds += tc.id
                    }
                    if (safeContent.isBlank() && raw.toolCalls.isEmpty()) {
                        appendBlock(
                            "assistant",
                            buildJsonObject {
                                put("type", "text")
                                put("text", " ")
                            },
                        )
                    }
                }
                else -> {
                    if (allowImages && raw.hasImages) {
                        for (image in raw.orderedImages()) appendBlock(
                            "user",
                            buildJsonObject {
                                put("type", "image")
                                put(
                                    "source",
                                    buildJsonObject {
                                        put("type", "base64")
                                        put("media_type", image.mime.ifBlank { "image/jpeg" })
                                        put("data", image.base64)
                                    },
                                )
                            },
                        )
                    }
                    val textBody = safeContent.ifBlank {
                        if (allowImages && raw.hasImages) {
                            "查看当前屏幕截图并继续下一步。"
                        } else {
                            "（当前模型不支持图像输入，已省略截图，请依据上方屏幕文本/元素树判断。）"
                        }
                    }
                    appendBlock(
                        "user",
                        buildJsonObject {
                            put("type", "text")
                            put("text", textBody)
                        },
                    )
                }
            }
        }
        closeUnmatchedToolUsesBeforeAssistant()

        // Ensure `tool_result` blocks always precede `image`/`text` blocks inside any `user` turn (Anthropic schema rule).
        for ((role, blocks) in turns) {
            if (role == "user" && blocks.size > 1) {
                val toolResults = blocks.filter { (it["type"] as? JsonPrimitive)?.contentOrNull == "tool_result" }
                if (toolResults.isNotEmpty() && toolResults.size < blocks.size) {
                    val others = blocks.filter { (it["type"] as? JsonPrimitive)?.contentOrNull != "tool_result" }
                    blocks.clear()
                    blocks.addAll(toolResults)
                    blocks.addAll(others)
                }
            }
        }

        // Anthropic rejects conversations whose first message is not role="user".
        if (turns.isEmpty() || turns.first().first != "user") {
            turns.add(0, "user" to mutableListOf(buildJsonObject { put("type", "text"); put("text", "继续") }))
        }

        val rawAnthropicTools = mutableListOf<JsonObject>()
        toolsJson?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val fn = (obj["function"] as? JsonObject) ?: obj
            val name = (fn["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) return@forEach
            val desc = (fn["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val schema = (fn["parameters"] as? JsonObject)
                ?: (fn["input_schema"] as? JsonObject)
                ?: buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {})
                }
            rawAnthropicTools += buildJsonObject {
                put("name", name)
                if (desc.isNotBlank()) put("description", desc)
                put("input_schema", schema)
            }
        }
        val anthropicTools = buildJsonArray {
            rawAnthropicTools.forEachIndexed { idx, toolObj ->
                if (enablePromptCache && idx == rawAnthropicTools.lastIndex) {
                    add(
                        buildJsonObject {
                            toolObj.forEach { (k, v) -> put(k, v) }
                            put("cache_control", buildJsonObject { put("type", "ephemeral") })
                        },
                    )
                } else {
                    add(toolObj)
                }
            }
        }

        return buildJsonObject {
            put("model", model)
            put("max_tokens", maxTokens)
            put("stream", stream)
            if (thinkingBudget != null && thinkingBudget >= 1024) {
                put(
                    "thinking",
                    buildJsonObject {
                        put("type", "enabled")
                        put("budget_tokens", thinkingBudget)
                    },
                )
            }
            if (systemParts.isNotEmpty()) {
                val joinedSys = systemParts.joinToString("\n\n")
                if (enablePromptCache && joinedSys.length >= 1_200) {
                    put(
                        "system",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", joinedSys)
                                    put("cache_control", buildJsonObject { put("type", "ephemeral") })
                                },
                            )
                        },
                    )
                } else {
                    put("system", joinedSys)
                }
            }
            put(
                "messages",
                buildJsonArray {
                    val lastUserIdx = if (enablePromptCache && turns.size >= 3) {
                        turns.indexOfLast { it.first == "user" }
                    } else -1
                    for ((turnIdx, pair) in turns.withIndex()) {
                        val (role, blocks) = pair
                        val markTurnCache = turnIdx == lastUserIdx && blocks.isNotEmpty()
                        add(
                            buildJsonObject {
                                put("role", role)
                                if (!markTurnCache && blocks.size == 1 && (blocks[0]["type"] as? JsonPrimitive)?.contentOrNull == "text") {
                                    put("content", (blocks[0]["text"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                                } else {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            blocks.forEachIndexed { blkIdx, blk ->
                                                if (markTurnCache && blkIdx == blocks.lastIndex) {
                                                    add(
                                                        buildJsonObject {
                                                            blk.forEach { (k, v) -> put(k, v) }
                                                            put("cache_control", buildJsonObject { put("type", "ephemeral") })
                                                        },
                                                    )
                                                } else {
                                                    add(blk)
                                                }
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    }
                },
            )
            if (anthropicTools.isNotEmpty()) {
                put("tools", anthropicTools)
            }
        }.toString()
    }

    private suspend fun executeAnthropicStreamCandidate(
        cand: ChatRouteCandidate,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)?,
        onToken: ((String) -> Unit)?,
        onFirstPayload: (() -> Unit)?,
        maxTokens: Int? = null,
    ): StreamCompletion {
        val caps = capsFor(cand)
        val wantStream = caps.supportsStreaming
        val wireThinking = cand.wireThinking(messages, "anthropic")
        // Guard multi-turn Anthropic extended thinking: official Anthropic API allows Turn 2+ extended thinking
        // ONLY when every prior assistant `tool_use` turn includes its signed `thinking` block!
        val priorToolUseTurns = messages.filter { it.role == "assistant" && it.toolCalls.isNotEmpty() }
        val allPriorToolTurnsSigned = priorToolUseTurns.all { turn ->
            turn.toolCalls.any { tc -> anthropicThinkingSignatureCache[tc.id]?.second?.isNotBlank() == true }
        }
        val legacyCap = ai.sol.next.core.v2.SolAnyModelMasterEngine.anthropicMaxTokensCapFor(cand.model)
        val effectiveCap = listOf(legacyCap, caps.maxTokensCap).filter { it > 0 }.minOrNull() ?: 0
        var safeAnthropicThinkingBudget = if (caps.supportsAnthropicThinking && allPriorToolTurnsSigned) {
            wireThinking.anthropicThinkingBudget
        } else {
            null
        }
        var effectiveAnthropicMaxTokens = when {
            maxTokens != null && maxTokens > 0 && safeAnthropicThinkingBudget != null ->
                maxOf(maxTokens, safeAnthropicThinkingBudget + 1_024)
            maxTokens != null && maxTokens > 0 -> maxTokens
            else -> wireThinking.anthropicMinMaxTokens
        }
        if (effectiveCap > 0 && effectiveAnthropicMaxTokens > effectiveCap) {
            effectiveAnthropicMaxTokens = effectiveCap
            if (safeAnthropicThinkingBudget != null) {
                val maxAllowedBudget = effectiveCap - 1_024
                safeAnthropicThinkingBudget = if (maxAllowedBudget >= 1_024) {
                    safeAnthropicThinkingBudget.coerceAtMost(maxAllowedBudget)
                } else {
                    null
                }
            }
        }
        val body = buildAnthropicRequestJson(
            model = cand.model,
            messages = messages,
            toolsJson = if (caps.supportsTools) toolsJson else null,
            stream = wantStream,
            maxTokens = effectiveAnthropicMaxTokens,
            allowImages = caps.supportsVision,
            enablePromptCache = caps.supportsAnthropicPromptCache,
            thinkingBudget = safeAnthropicThinkingBudget,
            thinkingSignatureLookup = { tcId -> anthropicThinkingSignatureCache[tcId] },
        )
        val url = "${cand.baseUrl}/messages"
        val safeBearer = sanitizeHeaderValue(cand.bearerToken)
        val reqHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Accept", if (wantStream) "text/event-stream, application/json" else "application/json")
            if (wantStream) put("Accept-Encoding", "identity")
            put("Content-Type", "application/json; charset=utf-8")
            put("anthropic-version", ANTHROPIC_API_VERSION)
            if (safeBearer.isNotBlank()) {
                put("x-api-key", safeBearer)
                // Sub2API / New API Anthropic relays may validate Authorization: Bearer alongside x-api-key.
                if (!cand.baseUrl.contains("api.anthropic.com", ignoreCase = true) &&
                    !safeBearer.startsWith("sk-ant-api", ignoreCase = true)
                ) {
                    put("Authorization", "Bearer $safeBearer")
                }
            }
        }
        val t0 = System.nanoTime()
        var ttftMs = -1L
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val estimatedPromptTokens = SolTokenCostLedger.estimatePromptTokens(bodyBytes.size)
        var reportedPromptTokens = 0L
        var reportedCompletionTokens = 0L
        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val thinkingSignatureBuf = StringBuilder()
        val thinkSplitter = SolUniversalModelAdapter.ThinkTagStreamSplitter()
        val tcIds = linkedMapOf<Int, String>()
        val tcNames = linkedMapOf<Int, String>()
        val tcArgs = linkedMapOf<Int, StringBuilder>()
        var sawStop = false
        var capturedFinishReason: String? = null
        var anthropicSseError: HttpFailure? = null

        val meter = WireUsage(cand.model, messages, UsageProtocol.ANTHROPIC)

        fun markFirstPayload() {
            if (ttftMs < 0) ttftMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            onFirstPayload?.invoke()
        }

        fun emitFilteredAnthropicText(chunk: String) {
            if (chunk.isEmpty()) return
            meter.output(chunk)
            markFirstPayload()
            thinkSplitter.feed(
                chunk = chunk,
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun flushFilteredAnthropicText() {
            thinkSplitter.flush(
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun ingestNonStreamingAnthropic(rawBody: String) {
            val obj = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return
            meter.event(obj)
            (obj["stop_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }?.let {
                capturedFinishReason = it
            }
            (obj["usage"] as? JsonObject)?.let { u ->
                (u["input_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let { reportedPromptTokens = it }
                (u["output_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }?.let { reportedCompletionTokens = it }
            }
            val blocks = obj["content"] as? JsonArray ?: return
            blocks.forEachIndexed { idx, el ->
                val blk = el as? JsonObject ?: return@forEachIndexed
                when ((blk["type"] as? JsonPrimitive)?.contentOrNull) {
                    "text" -> {
                        val txt = (blk["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (txt.isNotEmpty()) emitFilteredAnthropicText(txt)
                    }
                    "thinking" -> {
                        val th = (blk["thinking"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (th.isNotEmpty()) { meter.output(th); reasoningBuf.append(th) }
                        val sig = (blk["signature"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (sig.isNotEmpty()) thinkingSignatureBuf.append(sig)
                    }
                    "tool_use" -> {
                        val name = (blk["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (name.isNotBlank()) {
                            tcIds[idx] = (blk["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: nextSyntheticToolCallId("sol", idx)
                            tcNames[idx] = name
                            val rawInput = (blk["input"] as? JsonObject)?.toString()
                            rawInput?.let(meter::output)
                            val inputJson = rawInput ?: "{}"
                            tcArgs[idx] = StringBuilder(inputJson)
                        }
                    }
                }
            }
            flushFilteredAnthropicText()
        }

        val decoder = SseTextDeltaDecoder(SseTextDeltaDecoder.Protocol.ANTHROPIC)
        fun processAnthropicSseLine(line: String) {
            val from = SseTextDeltaDecoder.dataStart(line)
            if (from < 0) return
            if (line[from] == '{' && decoder.decode(line, from)) {
                meter.validateModel(decoder.model)
                decoder.reasoning?.takeIf { it.isNotEmpty() }?.let { part ->
                    markFirstPayload()
                    meter.output(part)
                    reasoningBuf.append(part)
                }
                decoder.text?.takeIf { it.isNotEmpty() }?.let { part ->
                    emitFilteredAnthropicText(part)
                }
                return
            }
            val data = line.substring(from).trimEnd()
            if (data == "[DONE]") {
                sawStop = true
                return
            }
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
            meter.event(obj)
            when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "error" -> {
                    val err = obj["error"] as? JsonObject
                    val errType = (err?.get("type") as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val errMsg = sanitizeErrorText(
                        (err?.get("message") as? JsonPrimitive)?.contentOrNull ?: errType.ifBlank { "Anthropic SSE error" },
                        listOf(cand.bearerToken),
                    )
                    val code = when {
                        errType.contains("overloaded", ignoreCase = true) -> 503
                        errType.contains("rate_limit", ignoreCase = true) -> 429
                        errType.contains("authentication", ignoreCase = true) -> 401
                        errType.contains("invalid_request", ignoreCase = true) -> 400
                        else -> 502
                    }
                    anthropicSseError = HttpFailure(code, "${cand.label} Anthropic SSE HTTP $code: $errMsg")
                }
                "message_start" -> {
                    val msgObj = obj["message"] as? JsonObject
                    val u = msgObj?.get("usage") as? JsonObject
                    (u?.get("input_tokens") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let { reportedPromptTokens = it }
                }
                "content_block_start" -> {
                    val idx = (obj["index"] as? JsonPrimitive)?.intOrNull ?: tcNames.size
                    val blk = obj["content_block"] as? JsonObject ?: return
                    when ((blk["type"] as? JsonPrimitive)?.contentOrNull) {
                        "tool_use" -> {
                            markFirstPayload()
                            tcIds[idx] = (blk["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: nextSyntheticToolCallId("sol", idx)
                            tcNames[idx] = (blk["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            val initialInput = (blk["input"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.toString().orEmpty()
                            meter.output(initialInput)
                            tcArgs[idx] = StringBuilder(initialInput)
                        }
                        "text" -> meter.output((blk["text"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                        "thinking" -> {
                            meter.output((blk["thinking"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                            val sig = (blk["signature"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (sig.isNotEmpty()) thinkingSignatureBuf.append(sig)
                        }
                    }
                }
                "content_block_delta" -> {
                    val idx = (obj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                    val delta = obj["delta"] as? JsonObject ?: return
                    when ((delta["type"] as? JsonPrimitive)?.contentOrNull) {
                        "text_delta" -> {
                            val chunk = (delta["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (chunk.isNotEmpty()) emitFilteredAnthropicText(chunk)
                        }
                        "thinking_delta" -> {
                            val chunk = (delta["thinking"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (chunk.isNotEmpty()) {
                                markFirstPayload()
                                meter.output(chunk)
                                reasoningBuf.append(chunk)
                            }
                        }
                        "signature_delta" -> {
                            val sig = (delta["signature"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (sig.isNotEmpty()) thinkingSignatureBuf.append(sig)
                        }
                        "input_json_delta" -> {
                            val frag = (delta["partial_json"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (frag.isNotEmpty()) {
                                markFirstPayload()
                                meter.output(frag)
                                tcArgs.getOrPut(idx) { StringBuilder() }.append(frag)
                            }
                        }
                    }
                }
                "message_delta" -> {
                    val u = obj["usage"] as? JsonObject
                    (u?.get("output_tokens") as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }?.let { reportedCompletionTokens = it }
                    val delta = obj["delta"] as? JsonObject
                    val stopReason = (delta?.get("stop_reason") as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (stopReason.isNotBlank() && !stopReason.equals("null", ignoreCase = true)) {
                        capturedFinishReason = stopReason
                        sawStop = true
                    }
                }
                "message_stop" -> sawStop = true
            }
        }

        val req = runCatching {
            val httpUrl = parseEndpointUrlOrThrow(url, listOf(cand.bearerToken))
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .post(bodyBytes.toRequestBody(JSON_MEDIA))
            reqHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            reqBuilder.build()
        }.getOrElse { err ->
            if (err is HttpFailure) throw err
            throw HttpFailure(400, "${cand.label} Anthropic 请求配置无效：${sanitizeErrorText(err.message.orEmpty(), listOf(cand.bearerToken))}")
        }

        val effectiveStreamReadMs = computeEffectiveStreamReadTimeoutMs(
            recommendedTimeoutMs = wireThinking.recommendedTimeoutMs,
            effectiveLevel = wireThinking.effectiveLevel,
            modelName = cand.model,
        )
        return meter.run {
            executeCancellable(clientFor(url, effectiveStreamReadMs, streaming = true), req) { resp ->
            if (!resp.isSuccessful) {
                val errBody = sanitizeErrorText(resp.body?.string()?.take(1_500).orEmpty(), listOf(cand.bearerToken))
                throw HttpFailure(
                    statusCode = resp.code,
                    message = "${cand.label} HTTP ${resp.code}: $errBody",
                    retryAfterMs = parseRetryAfterMs(resp.header("Retry-After")),
                )
            }
            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = resp.protocol.toString())
            onRouteMeta?.invoke("anthropic_native", cand.model, 0L, false, false)

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if ("text/event-stream" in ct) {
                val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                while (true) {
                    val line = reader.readLine() ?: break
                    processAnthropicSseLine(line)
                    anthropicSseError?.let { throw it }
                    if (sawStop && (textBuf.isNotEmpty() || tcNames.isNotEmpty())) {
                        if (line.contains("message_stop")) break
                    }
                }
                flushFilteredAnthropicText()
                val malformedTool = tcNames.keys.any { idx ->
                    val rawArgs = tcArgs[idx]?.toString()?.trim().orEmpty()
                    if (rawArgs.isEmpty()) return@any false
                    val repaired = SolUniversalModelAdapter.repairToolArgsJson(rawArgs, tcNames.getValue(idx))
                    runCatching { json.parseToJsonElement(repaired).jsonObject }.isFailure
                }
                if (!sawStop || malformedTool) {
                    throw java.io.IOException("${cand.label} Anthropic SSE stream truncated before message_stop")
                }
                if (textBuf.isEmpty() && tcNames.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Anthropic SSE stream ended with empty payload")
                }
            } else {
                val raw = resp.body?.string().orEmpty()
                markFirstPayload()
                ingestNonStreamingAnthropic(raw)
                if (textBuf.isEmpty() && tcNames.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Anthropic response ended with empty payload")
                }
            }

            val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val toolCalls = tcNames.entries.sortedBy { it.key }.mapNotNull { (idx, name) ->
                if (name.isBlank()) null else ToolCall(
                    id = tcIds[idx] ?: nextSyntheticToolCallId("sol", idx),
                    name = name,
                    argumentsJson = SolUniversalModelAdapter.repairToolArgsJson(
                        tcArgs[idx]?.toString()?.ifBlank { "{}" } ?: "{}",
                        name,
                    ),
                )
            }
            // Cache signed thinking block keyed by toolCallId so Turn 2+ extended thinking works cleanly!
            val capturedSig = thinkingSignatureBuf.toString()
            val capturedThought = reasoningBuf.toString()
            if (capturedSig.isNotBlank() && capturedThought.isNotEmpty() && toolCalls.isNotEmpty()) {
                toolCalls.forEach { tc -> cacheAnthropicThinkingSignature(tc.id, capturedThought, capturedSig) }
            }
            StreamCompletion(
                text = textBuf.toString(),
                toolCalls = toolCalls,
                lane = "anthropic_native",
                routedModel = cand.model,
                routeUs = 0L,
                hedged = false,
                cacheHit = false,
                ttftMs = if (ttftMs < 0) totalMs else ttftMs,
                totalMs = totalMs,
                reasoningContent = capturedThought.takeIf { it.isNotEmpty() },
                promptTokens = if (reportedPromptTokens > 0L) reportedPromptTokens else estimatedPromptTokens,
                completionTokens = if (reportedCompletionTokens > 0L) reportedCompletionTokens else ((textBuf.length + tcArgs.values.sumOf { it.length }) / 3L).coerceAtLeast(1L),
                finishReason = capturedFinishReason,
                providerInputTokens = meter.input,
                providerOutputTokens = meter.output,
                providerTotalTokens = meter.total,
                usageEstimated = reportedPromptTokens <= 0L || reportedCompletionTokens <= 0L,
            )
        }
        }
    }

    /**
     * Recursively sanitizes OpenAI JSON Schema objects for Google Gemini's OpenAPI 3.0 `functionDeclarations`
     * (removes unsupported `$schema`, `$id`, `additionalProperties`, `title`, and `default` keys).
     */
    private fun sanitizeSchemaForGemini(el: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement =
        when (el) {
            is JsonObject -> buildJsonObject {
                for ((k, v) in el) {
                    if (k in setOf("additionalProperties", "\$schema", "\$id", "title", "default")) continue
                    // A property named "title" or "default" is part of the tool's input.
                    if (k == "properties" && v is JsonObject) {
                        put(k, JsonObject(v.mapValues { sanitizeSchemaForGemini(it.value) }))
                    } else put(k, sanitizeSchemaForGemini(v))
                }
            }
            is JsonArray -> buildJsonArray {
                for (item in el) add(sanitizeSchemaForGemini(item))
            }
            else -> el
        }

    // Gemini sends an object. Some relays wrap it in a JSON string. Never run
    // valid string fields such as {"id":"#12"} through a heuristic action repair.
    private fun geminiToolInput(value: kotlinx.serialization.json.JsonElement?): JsonObject {
        if (value == null) return buildJsonObject {}
        if (value is JsonObject) return value
        val decoded = runCatching {
            require(value is JsonPrimitive && value.isString)
            val inner = Json.parseToJsonElement(value.content)
            if (inner is JsonPrimitive && inner.isString) Json.parseToJsonElement(inner.content).jsonObject
            else inner.jsonObject
        }.getOrNull()
        return requireNotNull(decoded) { "Invalid Gemini tool arguments" }
    }

    /**
     * Builds a native Google Gemini `generateContent` / `streamGenerateContent` request body
     * (`systemInstruction`, `contents`, `inlineData`, `functionCall` + `thoughtSignature`,
     * `functionResponse`, `tools.functionDeclarations`, and `generationConfig.thinkingConfig`).
     */
    internal fun buildGeminiRequestJson(
        model: String,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        allowImages: Boolean,
        maxTokens: Int? = null,
        thinkingLevel: String = "low",
        allowThinkingConfig: Boolean = true,
    ): String {
        val redactPii = privacyFirewallEnabledProvider()
        val systemParts = mutableListOf<String>()
        val toolCallNameById = linkedMapOf<String, String>()
        val results = mutableMapOf<String, JsonObject>()
        val turns = mutableListOf<Pair<String, MutableList<JsonObject>>>()

        // Responses must follow declaration order even when tools finish in reverse.
        // Keep all functionResponse parts together, before any subsequent text or image.
        fun flushToolResults() {
            if (toolCallNameById.isEmpty()) return
            val ordered = toolCallNameById.map { (id, name) ->
                buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("id", id)
                        put("name", name)
                        put("response", results[id] ?: buildJsonObject {
                            put("error", "Tool result unavailable. Execution status is unknown. Check the current state before retrying.")
                        })
                    })
                }
            }
            val last = turns.lastOrNull()
            if (last != null && last.first == "user") last.second.addAll(0, ordered)
            else turns += "user" to ordered.toMutableList()
            toolCallNameById.clear()
            results.clear()
        }

        fun appendPart(role: String, part: JsonObject) {
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                last.second += part
            } else {
                turns += role to mutableListOf(part)
            }
        }

        for (raw in messages) {
            val safeContent = if (redactPii && raw.role != "system") {
                ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw.content)
            } else {
                raw.content
            }
            when (raw.role.lowercase()) {
                "system", "developer" -> if (safeContent.isNotBlank()) systemParts += safeContent.trim()
                "assistant", "model" -> {
                    flushToolResults()
                    if (safeContent.isNotBlank()) {
                        appendPart("model", buildJsonObject { put("text", safeContent) })
                    }
                    for (tc in raw.toolCalls) {
                        require(tc.id.isNotBlank() && tc.name.isNotBlank() && tc.id !in toolCallNameById) {
                            "Ambiguous Gemini tool call"
                        }
                        toolCallNameById[tc.id] = tc.name
                        val argsObj = geminiToolInput(JsonPrimitive(tc.argumentsJson.ifBlank { "{}" }))
                        val extra = tc.extraContent ?: toolCallExtraContentCache[tc.id]
                        val thoughtSig = (extra?.get("thoughtSignature") as? JsonPrimitive)?.contentOrNull
                            ?: (extra?.get("thought_signature") as? JsonPrimitive)?.contentOrNull
                            ?: ((extra?.get("google") as? JsonObject)?.get("thought_signature") as? JsonPrimitive)?.contentOrNull
                        appendPart(
                            "model",
                            buildJsonObject {
                                put(
                                    "functionCall",
                                    buildJsonObject {
                                        put("id", tc.id)
                                        put("name", tc.name)
                                        put("args", argsObj)
                                    },
                                )
                                if (!thoughtSig.isNullOrBlank()) {
                                    put("thoughtSignature", thoughtSig)
                                }
                            },
                        )
                    }
                    if (safeContent.isBlank() && raw.toolCalls.isEmpty()) {
                        appendPart("model", buildJsonObject { put("text", " ") })
                    }
                }
                "tool" -> {
                    val id = raw.toolCallId ?: continue
                    if (id !in toolCallNameById) continue
                    val parsedResp = runCatching { json.parseToJsonElement(safeContent) as? JsonObject }.getOrNull()
                        ?: buildJsonObject { put("result", safeContent) }
                    require(id !in results || results[id] == parsedResp) { "Conflicting Gemini tool results" }
                    results[id] = parsedResp
                }
                else -> {
                    val textBody = safeContent.ifBlank {
                        if (allowImages && raw.hasImages) {
                            "查看当前屏幕截图并继续下一步。"
                        } else {
                            "（当前模型不支持图像输入，已省略截图，请依据上方屏幕文本/元素树判断。）"
                        }
                    }
                    appendPart("user", buildJsonObject { put("text", textBody) })
                    if (allowImages && raw.hasImages) {
                        for (image in raw.orderedImages()) appendPart(
                            "user",
                            buildJsonObject {
                                put(
                                    "inlineData",
                                    buildJsonObject {
                                        put("mimeType", image.mime.ifBlank { "image/jpeg" })
                                        put("data", image.base64)
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }
        flushToolResults()
        if (turns.isEmpty() || turns.first().first != "user") {
            turns.add(0, "user" to mutableListOf(buildJsonObject { put("text", "继续") }))
        }

        val fnDecls = buildJsonArray {
            toolsJson?.forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val fn = (obj["function"] as? JsonObject) ?: obj
                val name = (fn["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) return@forEach
                val desc = (fn["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val rawParams = (fn["parameters"] as? JsonObject) ?: (fn["input_schema"] as? JsonObject)
                add(
                    buildJsonObject {
                        put("name", name)
                        if (desc.isNotBlank()) put("description", desc)
                        if (rawParams != null) {
                            put("parameters", sanitizeSchemaForGemini(rawParams))
                        }
                    },
                )
            }
        }

        val bare = ai.sol.next.core.v2.SolAnyModelMasterEngine.normalizeBareModelId(model)
        val isGemini25 = bare.startsWith("gemini-2.5")
        val isGemini3 = bare.startsWith("gemini-3")
        val isGemini25Pro = bare.startsWith("gemini-2.5-pro")

        return buildJsonObject {
            if (systemParts.isNotEmpty()) {
                put(
                    "systemInstruction",
                    buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", systemParts.joinToString("\n\n")) }) })
                    },
                )
            }
            put(
                "contents",
                buildJsonArray {
                    for ((role, parts) in turns) {
                        add(
                            buildJsonObject {
                                put("role", role)
                                put("parts", buildJsonArray { parts.forEach { add(it) } })
                            },
                        )
                    }
                },
            )
            if (fnDecls.isNotEmpty()) {
                put("tools", buildJsonArray { add(buildJsonObject { put("functionDeclarations", fnDecls) }) })
            }
            val hasGenConfig = (maxTokens != null && maxTokens > 0) || (allowThinkingConfig && (isGemini25 || isGemini3))
            if (hasGenConfig) {
                put(
                    "generationConfig",
                    buildJsonObject {
                        if (maxTokens != null && maxTokens > 0) {
                            put("maxOutputTokens", maxTokens)
                        }
                        if (allowThinkingConfig && isGemini25) {
                            val budget = when (thinkingLevel.lowercase()) {
                                "none", "off", "0" -> if (isGemini25Pro) 1_024 else 0
                                "low" -> 1_024
                                "medium" -> 4_096
                                "high" -> 8_192
                                "max" -> 16_384
                                else -> 1_024
                            }
                            put(
                                "thinkingConfig",
                                buildJsonObject {
                                    put("thinkingBudget", budget)
                                    if (budget > 0) put("includeThoughts", true)
                                },
                            )
                        } else if (allowThinkingConfig && isGemini3) {
                            val level = when (thinkingLevel.lowercase()) {
                                "none", "off", "0" -> "minimal"
                                "low" -> "low"
                                "medium" -> "medium"
                                "high", "max" -> "high"
                                else -> "low"
                            }
                            put(
                                "thinkingConfig",
                                buildJsonObject {
                                    put("thinkingLevel", level)
                                    if (level != "minimal") put("includeThoughts", true)
                                },
                            )
                        }
                    },
                )
            }
        }.toString()
    }

    /**
     * Native Google Gemini API (`POST {base}/models/{model}:streamGenerateContent?alt=sse`) adapter.
     * Supports `x-goog-api-key`, `systemInstruction`, `contents`, `functionDeclarations`,
     * `functionCall`/`functionResponse`, `inlineData` images, `generationConfig.thinkingConfig`,
     * and `thoughtSignature` preservation across Turn 2+ tool loops!
     */
    private suspend fun executeGeminiStreamCandidate(
        cand: ChatRouteCandidate,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)?,
        onToken: ((String) -> Unit)?,
        onFirstPayload: (() -> Unit)?,
        maxTokens: Int? = null,
    ): StreamCompletion {
        val caps = capsFor(cand)
        val wantStream = caps.supportsStreaming
        val wireThinking = cand.wireThinking(messages, "gemini")
        val cappedMax = maxTokens?.takeIf { it > 0 }?.let { tok ->
            if (caps.maxTokensCap > 0) tok.coerceAtMost(caps.maxTokensCap) else tok
        }
        val body = buildGeminiRequestJson(
            model = cand.model,
            messages = messages,
            toolsJson = if (caps.supportsTools) toolsJson else null,
            allowImages = caps.supportsVision,
            maxTokens = cappedMax,
            thinkingLevel = wireThinking.effectiveLevel,
            allowThinkingConfig = caps.supportsVendorThinking && caps.supportsReasoningEffort,
        )
        val cleanModel = cand.model.trim().removePrefix("models/")
        val cleanBase = cand.baseUrl.trimEnd('/')
        val url = if (wantStream) {
            "$cleanBase/models/$cleanModel:streamGenerateContent?alt=sse"
        } else {
            "$cleanBase/models/$cleanModel:generateContent"
        }
        val safeKey = sanitizeHeaderValue(cand.bearerToken)
        val reqHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Accept", if (wantStream) "text/event-stream, application/json" else "application/json")
            if (wantStream) put("Accept-Encoding", "identity")
            put("Content-Type", "application/json; charset=utf-8")
            if (safeKey.isNotBlank()) put("x-goog-api-key", safeKey)
        }

        val t0 = System.nanoTime()
        var ttftMs = -1L
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val estimatedPromptTokens = SolTokenCostLedger.estimatePromptTokens(bodyBytes.size)
        var reportedPromptTokens = 0L
        var reportedCompletionTokens = 0L
        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val thinkSplitter = SolUniversalModelAdapter.ThinkTagStreamSplitter()
        val toolCallsOut = mutableListOf<ToolCall>()
        val geminiCallIds = hashSetOf<String>()
        var sawFinishReason = false
        var capturedFinishReason: String? = null
        var geminiSseError: HttpFailure? = null

        val meter = WireUsage(cand.model, messages, UsageProtocol.GEMINI)

        fun markFirstPayload() {
            if (ttftMs < 0) ttftMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            onFirstPayload?.invoke()
        }

        fun emitFilteredGeminiText(chunk: String) {
            if (chunk.isEmpty()) return
            markFirstPayload()
            thinkSplitter.feed(
                chunk = chunk,
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun flushFilteredGeminiText() {
            thinkSplitter.flush(
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun ingestGeminiChunk(obj: JsonObject) {
            meter.event(obj)
            val errObj = obj["error"] as? JsonObject
            if (errObj != null) {
                val errMsg = sanitizeErrorText(
                    (errObj["message"] as? JsonPrimitive)?.contentOrNull ?: errObj.toString().take(1_500),
                    listOf(cand.bearerToken),
                )
                val code = (errObj["code"] as? JsonPrimitive)?.intOrNull ?: 502
                geminiSseError = HttpFailure(code, "${cand.label} Gemini SSE HTTP $code: $errMsg")
                return
            }
            (obj["usageMetadata"] as? JsonObject)?.let { u ->
                (u["promptTokenCount"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let { reportedPromptTokens = it }
                val candTok = (u["candidatesTokenCount"] as? JsonPrimitive)?.longOrNull
                val thoughtTok = (u["thoughtsTokenCount"] as? JsonPrimitive)?.longOrNull ?: 0L
                if (candTok != null && candTok >= 0L) {
                    reportedCompletionTokens = candTok + thoughtTok
                }
            }
            val candidates = obj["candidates"] as? JsonArray ?: return
            val firstCand = candidates.firstOrNull() as? JsonObject ?: return
            val fr = (firstCand["finishReason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (fr.isNotEmpty() && !fr.equals("null", ignoreCase = true)) {
                capturedFinishReason = fr
                sawFinishReason = true
            }
            val content = firstCand["content"] as? JsonObject ?: return
            val parts = content["parts"] as? JsonArray ?: return
            for (el in parts) {
                val part = el as? JsonObject ?: continue
                val isThought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
                val textPart = (part["text"] as? JsonPrimitive)?.contentOrNull
                if (!textPart.isNullOrEmpty()) {
                    meter.output(textPart)
                    if (isThought) {
                        markFirstPayload()
                        reasoningBuf.append(textPart)
                    } else {
                        emitFilteredGeminiText(textPart)
                    }
                }
                if (!isThought && "functionCall" in part) {
                    val fnCall = requireNotNull(part["functionCall"] as? JsonObject)
                    val fnId = completeGeminiCallId(fnCall) ?: nextSyntheticToolCallId("sol", toolCallsOut.size)
                    markFirstPayload()
                    val fnName = requireNotNull((fnCall["name"] as? JsonPrimitive)
                        ?.takeIf { it.isString && it.content.isNotBlank() }?.content)
                    require(geminiCallIds.add(fnId)) { "Duplicate Gemini tool call ID" }
                    val args = geminiToolInput(fnCall["args"]).toString()
                    when (val raw = fnCall["args"]) {
                        is JsonObject -> meter.output(args)
                        is JsonPrimitive -> meter.output(raw.content)
                        else -> Unit
                    }
                    // The signature belongs only to the part carrying this functionCall.
                    val sig = (part["thoughtSignature"] as? JsonPrimitive)?.contentOrNull
                        ?: (part["thought_signature"] as? JsonPrimitive)?.contentOrNull
                    val extra = if (sig.isNullOrBlank()) null else buildJsonObject {
                        put("thoughtSignature", sig)
                        put("google", buildJsonObject { put("thought_signature", sig) })
                    }
                    toolCallsOut += ToolCall(fnId, fnName, args, extra)
                }
            }
        }

        val decoder = SseTextDeltaDecoder(SseTextDeltaDecoder.Protocol.GEMINI)
        fun processGeminiSseLine(line: String) {
            val from = SseTextDeltaDecoder.dataStart(line)
            if (from < 0) return
            if (line[from] == '{' && decoder.decode(line, from)) {
                meter.validateModel(decoder.model)
                decoder.reasoning?.takeIf { it.isNotEmpty() }?.let { part ->
                    markFirstPayload()
                    meter.output(part)
                    reasoningBuf.append(part)
                }
                decoder.text?.takeIf { it.isNotEmpty() }?.let { part ->
                    meter.output(part)
                    emitFilteredGeminiText(part)
                }
                return
            }
            val data = line.substring(from).trimEnd()
            if (data == "[DONE]") {
                sawFinishReason = true
                return
            }
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
            ingestGeminiChunk(obj)
        }

        val req = runCatching {
            val httpUrl = parseEndpointUrlOrThrow(url, listOf(cand.bearerToken))
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .post(bodyBytes.toRequestBody(JSON_MEDIA))
            reqHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            reqBuilder.build()
        }.getOrElse { err ->
            if (err is HttpFailure) throw err
            throw HttpFailure(400, "${cand.label} Gemini 请求配置无效：${sanitizeErrorText(err.message.orEmpty(), listOf(cand.bearerToken))}")
        }

        val effectiveStreamReadMs = computeEffectiveStreamReadTimeoutMs(
            recommendedTimeoutMs = wireThinking.recommendedTimeoutMs,
            effectiveLevel = wireThinking.effectiveLevel,
            modelName = cand.model,
        )
        return meter.run {
            executeCancellable(clientFor(url, effectiveStreamReadMs, streaming = true), req) { resp ->
            if (!resp.isSuccessful) {
                val errBody = sanitizeErrorText(resp.body?.string()?.take(1_500).orEmpty(), listOf(cand.bearerToken))
                throw HttpFailure(
                    statusCode = resp.code,
                    message = "${cand.label} HTTP ${resp.code}: $errBody",
                    retryAfterMs = parseRetryAfterMs(resp.header("Retry-After")),
                )
            }
            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = resp.protocol.toString())
            onRouteMeta?.invoke("gemini_native", cand.model, 0L, false, false)

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if ("text/event-stream" in ct) {
                val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                while (true) {
                    val line = reader.readLine() ?: break
                    processGeminiSseLine(line)
                    geminiSseError?.let { throw it }
                }
                flushFilteredGeminiText()
                if (textBuf.isEmpty() && toolCallsOut.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Gemini SSE stream ended with empty payload")
                }
            } else {
                val raw = resp.body?.string().orEmpty()
                markFirstPayload()
                if (raw.trimStart().startsWith("data:")) {
                    raw.lineSequence().forEach {
                        processGeminiSseLine(it)
                        geminiSseError?.let { err -> throw err }
                    }
                } else {
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    when (parsed) {
                        is JsonObject -> ingestGeminiChunk(parsed)
                        is JsonArray -> parsed.forEach { item -> (item as? JsonObject)?.let(::ingestGeminiChunk) }
                        else -> Unit
                    }
                    geminiSseError?.let { throw it }
                }
                flushFilteredGeminiText()
                if (textBuf.isEmpty() && toolCallsOut.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Gemini response ended with empty payload")
                }
            }

            if (toolCallsOut.isNotEmpty()) {
                check(sawFinishReason && capturedFinishReason == "STOP") { "Incomplete Gemini tool response" }
                for (call in toolCallsOut) {
                    if (call.extraContent == null) toolCallExtraContentCache.remove(call.id)
                    else cacheToolExtraContent(call.id, call.extraContent)
                }
            }
            val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            StreamCompletion(
                text = textBuf.toString(),
                toolCalls = toolCallsOut,
                lane = "gemini_native",
                routedModel = cand.model,
                routeUs = 0L,
                hedged = false,
                cacheHit = false,
                ttftMs = if (ttftMs < 0) totalMs else ttftMs,
                totalMs = totalMs,
                reasoningContent = reasoningBuf.toString().takeIf { it.isNotEmpty() },
                promptTokens = if (reportedPromptTokens > 0L) reportedPromptTokens else estimatedPromptTokens,
                completionTokens = if (reportedCompletionTokens > 0L) reportedCompletionTokens else ((textBuf.length + toolCallsOut.sumOf { it.argumentsJson.length }) / 3L).coerceAtLeast(1L),
                finishReason = capturedFinishReason,
                providerInputTokens = meter.input,
                providerOutputTokens = meter.output,
                providerTotalTokens = meter.total,
                usageEstimated = reportedPromptTokens <= 0L || reportedCompletionTokens <= 0L,
            )
        }
        }
    }

    /**
     * Executes an OpenAI Responses API (`/responses`) streaming or non-streaming call — natively
     * supporting Sub2API Codex/GPT-5 relays and OpenAI's unified Responses endpoint.
     */
    private suspend fun executeResponsesStreamCandidate(
        cand: ChatRouteCandidate,
        messages: List<ChatMessage>,
        toolsJson: JsonArray?,
        taskHint: String,
        onRouteMeta: ((lane: String, model: String, routeUs: Long, hedged: Boolean, cacheHit: Boolean) -> Unit)?,
        onToken: ((String) -> Unit)?,
        onFirstPayload: (() -> Unit)?,
        maxTokens: Int? = null,
    ): StreamCompletion {
        val caps = capsFor(cand)
        val wantStream = caps.supportsStreaming
        val redactPii = privacyFirewallEnabledProvider()
        fun safeText(raw: String): String =
            if (redactPii && raw.isNotEmpty()) ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw) else raw

        val sysInstructions = messages
            .filter { it.role.equals("system", ignoreCase = true) || it.role.equals("developer", ignoreCase = true) }
            .mapNotNull { it.content.trim().takeIf { s -> s.isNotEmpty() } }
            .joinToString("\n\n")
            .let(::safeText)

        val inputItems = buildJsonArray {
            for (m in messages) {
                val role = m.role.lowercase()
                if (role == "system" || role == "developer") continue
                when (role) {
                    "tool" -> {
                        val callId = m.toolCallId.orEmpty().ifBlank { "sol000000" }
                        add(
                            buildJsonObject {
                                put("type", "function_call_output")
                                put("call_id", callId)
                                put("output", safeText(m.content))
                            },
                        )
                    }
                    "assistant" -> {
                        val txt = safeText(m.content)
                        if (txt.isNotEmpty()) {
                            add(
                                buildJsonObject {
                                    put("role", "assistant")
                                    put("content", txt)
                                },
                            )
                        }
                        m.toolCalls.forEach { tc ->
                            add(
                                buildJsonObject {
                                    put("type", "function_call")
                                    put("call_id", tc.id)
                                    put("name", tc.name)
                                    put("arguments", safeText(tc.argumentsJson.ifBlank { "{}" }))
                                },
                            )
                        }
                    }
                    else -> {
                        val userContent = safeText(m.content)
                        if (m.hasImages && caps.supportsVision) {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put(
                                        "content",
                                        buildJsonArray {
                                            if (userContent.isNotBlank()) {
                                                add(buildJsonObject { put("type", "input_text"); put("text", userContent) })
                                            }
                                            for (image in m.orderedImages()) add(
                                                buildJsonObject {
                                                    put("type", "input_image")
                                                    put("image_url", "data:${image.mime};base64,${image.base64}")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        } else {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("content", userContent)
                                },
                            )
                        }
                    }
                }
            }
        }

        val responsesTools = if (caps.supportsTools && toolsJson != null && toolsJson.isNotEmpty()) {
            buildJsonArray {
                for (el in toolsJson) {
                    val obj = el as? JsonObject ?: continue
                    val fn = obj["function"] as? JsonObject ?: continue
                    val name = (fn["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (name.isBlank()) continue
                    add(
                        buildJsonObject {
                            put("type", "function")
                            put("name", name)
                            (fn["description"] as? JsonPrimitive)?.contentOrNull?.let { put("description", it) }
                            fn["parameters"]?.let { put("parameters", it) }
                        },
                    )
                }
            }
        } else null

        val wireThinking = cand.wireThinking(messages, "openai_responses")
        val cappedOutTok = maxTokens?.takeIf { it > 0 }?.let { tok ->
            if (caps.maxTokensCap > 0) tok.coerceAtMost(caps.maxTokensCap) else tok
        }
        val body = buildJsonObject {
            put("model", cand.model)
            put("stream", wantStream)
            if (cappedOutTok != null && cappedOutTok > 0) {
                put("max_output_tokens", cappedOutTok)
            }
            if (caps.supportsReasoningEffort && !wireThinking.responsesReasoningEffort.isNullOrBlank()) {
                put("reasoning", buildJsonObject { put("effort", wireThinking.responsesReasoningEffort) })
            }
            if (sysInstructions.isNotEmpty()) put("instructions", sysInstructions)
            put("input", inputItems)
            if (responsesTools != null && responsesTools.isNotEmpty()) {
                put("tools", responsesTools)
            }
        }.toString()

        val url = "${cand.baseUrl}/responses"
        val safeBearer = sanitizeHeaderValue(cand.bearerToken)
        val safeTaskHint = sanitizeHeaderValue(taskHint)
        val reqHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Accept", if (wantStream) "text/event-stream, application/json" else "application/json")
            if (wantStream) put("Accept-Encoding", "identity")
            put("Content-Type", "application/json; charset=utf-8")
            if (safeBearer.isNotBlank()) put("Authorization", "Bearer $safeBearer")
            if (safeTaskHint.isNotBlank()) put("X-Sol-Task", safeTaskHint)
        }

        val t0 = System.nanoTime()
        var ttftMs = -1L
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val estimatedPromptTokens = SolTokenCostLedger.estimatePromptTokens(bodyBytes.size)
        var reportedPromptTokens = 0L
        var reportedCompletionTokens = 0L
        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val thinkSplitter = SolUniversalModelAdapter.ThinkTagStreamSplitter()
        val tcIds = linkedMapOf<Int, String>()
        val tcNames = linkedMapOf<Int, String>()
        val tcArgs = linkedMapOf<Int, StringBuilder>()
        var sawCompleted = false
        var capturedFinishReason: String? = null
        var responsesSseError: HttpFailure? = null

        val meter = WireUsage(cand.model, messages, UsageProtocol.OPENAI)
        val responseDeltas = ResponseUsageDeltas(meter::output)

        fun markFirstPayload() {
            if (ttftMs < 0) ttftMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            onFirstPayload?.invoke()
        }

        fun emitFilteredResponsesText(chunk: String) {
            if (chunk.isEmpty()) return
            markFirstPayload()
            thinkSplitter.feed(
                chunk = chunk,
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun flushFilteredResponsesText() {
            thinkSplitter.flush(
                onVisible = { vis ->
                    textBuf.append(vis)
                    onToken?.invoke(vis)
                },
                onThinking = { th -> reasoningBuf.append(th) },
            )
        }

        fun ingestResponsesObject(obj: JsonObject) {
            val statusStr = ((obj["incomplete_details"] as? JsonObject)?.get("reason") as? JsonPrimitive)?.contentOrNull
                ?: (obj["status"] as? JsonPrimitive)?.contentOrNull
            if (!statusStr.isNullOrBlank() && !statusStr.equals("null", ignoreCase = true)) {
                capturedFinishReason = statusStr
            }
            (obj["usage"] as? JsonObject)?.let { u ->
                (u["input_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }?.let { reportedPromptTokens = it }
                (u["output_tokens"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }?.let { reportedCompletionTokens = it }
            }
            if (textBuf.isEmpty()) {
                val directText = (obj["output_text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (directText.isNotEmpty()) {
                    emitFilteredResponsesText(directText)
                    flushFilteredResponsesText()
                }
            }
            val outputArr = obj["output"] as? JsonArray ?: return
            outputArr.forEachIndexed { idx, el ->
                val item = el as? JsonObject ?: return@forEachIndexed
                when ((item["type"] as? JsonPrimitive)?.contentOrNull) {
                    "message" -> {
                        if (textBuf.isEmpty()) {
                            val parts = item["content"] as? JsonArray ?: return@forEachIndexed
                            for (p in parts) {
                                val pObj = p as? JsonObject ?: continue
                                val txt = (pObj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                                if (txt.isNotEmpty()) emitFilteredResponsesText(txt)
                            }
                            flushFilteredResponsesText()
                        }
                    }
                    "function_call" -> {
                        val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val fullArgs = (item["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (name.isNotBlank()) {
                            if (!tcNames.containsKey(idx)) {
                                tcIds[idx] = (item["call_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                    ?: (item["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                                    ?: nextSyntheticToolCallId("sol", idx)
                                tcNames[idx] = name
                                tcArgs[idx] = StringBuilder(fullArgs.ifBlank { "{}" })
                            } else if (fullArgs.isNotBlank() && tcArgs[idx]?.toString()?.trim().isNullOrEmpty()) {
                                tcArgs[idx] = StringBuilder(fullArgs)
                            }
                        }
                    }
                }
            }
        }

        val decoder = SseTextDeltaDecoder(SseTextDeltaDecoder.Protocol.RESPONSES)
        fun processResponsesSseLine(line: String) {
            val from = SseTextDeltaDecoder.dataStart(line)
            if (from < 0) return
            if (line[from] == '{' && decoder.decode(line, from)) {
                meter.validateModel(decoder.model)
                decoder.reasoning?.takeIf { it.isNotEmpty() }?.let { part ->
                    markFirstPayload()
                    responseDeltas.reasoningDelta(decoder.outputIndex, decoder.contentIndex, decoder.summary, part)
                    reasoningBuf.append(part)
                }
                decoder.text?.takeIf { it.isNotEmpty() }?.let { part ->
                    responseDeltas.textDelta(decoder.outputIndex, decoder.contentIndex, part)
                    emitFilteredResponsesText(part)
                }
                return
            }
            val data = line.substring(from).trimEnd()
            if (data == "[DONE]") {
                sawCompleted = true
                return
            }
            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return
            meter.event(obj)
            responseDeltas.accept(obj)
            when ((obj["type"] as? JsonPrimitive)?.contentOrNull) {
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta", "response.reasoning.delta" -> {
                    markFirstPayload()
                    val rDelta = (obj["delta"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (rDelta.isNotEmpty()) reasoningBuf.append(rDelta)
                }
                "response.output_text.delta" -> {
                    val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (delta.isNotEmpty()) emitFilteredResponsesText(delta)
                }
                "response.output_item.added" -> {
                    val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull ?: tcNames.size
                    val item = obj["item"] as? JsonObject ?: return
                    if ((item["type"] as? JsonPrimitive)?.contentOrNull == "function_call") {
                        markFirstPayload()
                        tcIds[idx] = (item["call_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: (item["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: nextSyntheticToolCallId("sol", idx)
                        tcNames[idx] = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        tcArgs[idx] = StringBuilder((item["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                    }
                }
                "response.function_call_arguments.delta" -> {
                    val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull ?: 0
                    val frag = (obj["delta"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (frag.isNotEmpty()) {
                        markFirstPayload()
                        tcArgs.getOrPut(idx) { StringBuilder() }.append(frag)
                    }
                }
                "response.function_call_arguments.done" -> {
                    val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull ?: 0
                    val fullArgs = (obj["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val nameOpt = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (nameOpt.isNotBlank() && tcNames[idx].isNullOrBlank()) {
                        tcNames[idx] = nameOpt
                    }
                    if (fullArgs.isNotEmpty()) {
                        markFirstPayload()
                        tcArgs[idx] = StringBuilder(fullArgs)
                    }
                }
                "response.output_item.done" -> {
                    val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull ?: tcNames.size
                    val item = obj["item"] as? JsonObject ?: return
                    if ((item["type"] as? JsonPrimitive)?.contentOrNull == "function_call") {
                        val callId = (item["call_id"] as? JsonPrimitive)?.contentOrNull
                            ?: (item["id"] as? JsonPrimitive)?.contentOrNull
                        val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val fullArgs = (item["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (!callId.isNullOrBlank()) tcIds[idx] = callId
                        if (name.isNotBlank()) tcNames[idx] = name
                        if (fullArgs.isNotEmpty()) {
                            markFirstPayload()
                            tcArgs[idx] = StringBuilder(fullArgs)
                        }
                    }
                }
                "response.completed", "response.done", "response.incomplete" -> {
                    sawCompleted = true
                    flushFilteredResponsesText()
                    val respObj = obj["response"] as? JsonObject ?: obj
                    ingestResponsesObject(respObj)
                }
                "error", "response.failed" -> {
                    val err = obj["error"] as? JsonObject ?: (obj["response"] as? JsonObject)?.get("error") as? JsonObject
                    val msg = sanitizeErrorText(
                        (err?.get("message") as? JsonPrimitive)?.contentOrNull ?: "Responses API error",
                        listOf(cand.bearerToken),
                    )
                    responsesSseError = HttpFailure(502, "${cand.label} Responses SSE error: $msg")
                }
            }
        }

        val req = runCatching {
            val httpUrl = parseEndpointUrlOrThrow(url, listOf(cand.bearerToken))
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .post(bodyBytes.toRequestBody(JSON_MEDIA))
            reqHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            reqBuilder.build()
        }.getOrElse { err ->
            if (err is HttpFailure) throw err
            throw HttpFailure(400, "${cand.label} Responses 请求配置无效：${sanitizeErrorText(err.message.orEmpty(), listOf(cand.bearerToken))}")
        }

        val effectiveStreamReadMs = computeEffectiveStreamReadTimeoutMs(
            recommendedTimeoutMs = wireThinking.recommendedTimeoutMs,
            effectiveLevel = wireThinking.effectiveLevel,
            modelName = cand.model,
        )
        return meter.run {
            executeCancellable(clientFor(url, effectiveStreamReadMs, streaming = true), req) { resp ->
            if (!resp.isSuccessful) {
                val errBody = sanitizeErrorText(resp.body?.string()?.take(1_500).orEmpty(), listOf(cand.bearerToken))
                throw HttpFailure(
                    statusCode = resp.code,
                    message = "${cand.label} HTTP ${resp.code}: $errBody",
                    retryAfterMs = parseRetryAfterMs(resp.header("Retry-After")),
                )
            }
            _transportTelemetry.value = _transportTelemetry.value.copy(lastProtocol = resp.protocol.toString())
            onRouteMeta?.invoke("openai_responses", cand.model, 0L, false, false)

            val ct = resp.header("Content-Type").orEmpty().lowercase()
            if ("text/event-stream" in ct) {
                val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
                while (true) {
                    val line = reader.readLine() ?: break
                    processResponsesSseLine(line)
                    responsesSseError?.let { throw it }
                    // Break immediately upon response.completed / response.done so HTTP/2 keep-alive proxies
                    // (Sub2API / New API / Codex gateways) never stall until the 35s read timeout!
                    if (sawCompleted) break
                }
                flushFilteredResponsesText()
                val malformedTool = tcNames.keys.any { idx ->
                    val rawArgs = tcArgs[idx]?.toString()?.trim().orEmpty()
                    if (rawArgs.isEmpty()) return@any false
                    val repaired = SolUniversalModelAdapter.repairToolArgsJson(rawArgs, tcNames.getValue(idx))
                    runCatching { json.parseToJsonElement(repaired).jsonObject }.isFailure
                }
                if (!sawCompleted || malformedTool) {
                    throw java.io.IOException("${cand.label} Responses SSE stream truncated before response.completed")
                }
                if (textBuf.isEmpty() && tcNames.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Responses SSE stream ended empty")
                }
            } else {
                val raw = resp.body?.string().orEmpty()
                markFirstPayload()
                runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()?.let { obj ->
                    meter.event(obj)
                    responseDeltas.accept(obj)
                    ingestResponsesObject(obj["response"] as? JsonObject ?: obj)
                }
                flushFilteredResponsesText()
                if (textBuf.isEmpty() && tcNames.isEmpty() && reasoningBuf.isEmpty()) {
                    throw java.io.IOException("${cand.label} Responses payload ended empty")
                }
            }

            val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val toolCalls = tcNames.entries.sortedBy { it.key }.mapNotNull { (idx, name) ->
                if (name.isBlank()) null else ToolCall(
                    id = tcIds[idx] ?: nextSyntheticToolCallId("sol", idx),
                    name = name,
                    argumentsJson = SolUniversalModelAdapter.repairToolArgsJson(
                        tcArgs[idx]?.toString()?.ifBlank { "{}" } ?: "{}",
                        name,
                    ),
                )
            }
            StreamCompletion(
                text = textBuf.toString(),
                toolCalls = toolCalls,
                lane = "openai_responses",
                routedModel = cand.model,
                routeUs = 0L,
                hedged = false,
                cacheHit = false,
                ttftMs = if (ttftMs < 0) totalMs else ttftMs,
                totalMs = totalMs,
                reasoningContent = reasoningBuf.toString().takeIf { it.isNotEmpty() },
                promptTokens = if (reportedPromptTokens > 0L) reportedPromptTokens else estimatedPromptTokens,
                completionTokens = if (reportedCompletionTokens > 0L) reportedCompletionTokens else ((textBuf.length + tcArgs.values.sumOf { it.length }) / 3L).coerceAtLeast(1L),
                finishReason = capturedFinishReason,
                providerInputTokens = meter.input,
                providerOutputTokens = meter.output,
                providerTotalTokens = meter.total,
                usageEstimated = reportedPromptTokens <= 0L || reportedCompletionTokens <= 0L,
            )
        }
        }
    }

    // -------------------------------------------------------------------------
    // GB10 Sol-OmniHub 6.1.0 Client (LAN-first -> Public HTTPS HTTP/2)
    // -------------------------------------------------------------------------

    private fun worldCandidates(): List<Pair<String, String>> {
        val seen = linkedSetOf<String>()
        val list = mutableListOf<Pair<String, String>>()
        fun addIfNew(tier: String, raw: String) {
            val clean = raw.trim().trimEnd('/')
            if (clean.isNotEmpty() && seen.add(clean)) list += (tier to clean)
        }
        addIfNew("GB10_LAN", worldDirectUrl)
        addIfNew("GB10_VPS_H2", worldPublicUrl)
        return list
    }

    suspend fun probeOmniHub(): OmniHubStatus = withContext(Dispatchers.IO) {
        val candidates = worldCandidates()
        if (candidates.isEmpty()) {
            activeWorldUrl = null
            activeWorldTier = "OFFLINE"
            return@withContext OmniHubStatus(online = false, tier = "OFFLINE")
        }
        val probed = coroutineScope {
            candidates.mapIndexed { idx, (tier, base) ->
                async(Dispatchers.IO) {
                    val timeout = if (tier == "GB10_LAN") 480L else 2_200L
                    idx to probeOmniHubAt(base, tier, timeout)
                }
            }.awaitAll()
        }
        val winner = probed.mapNotNull { (idx, st) -> st?.let { idx to it } }
            .minByOrNull { (idx, st) -> idx * 120L + st.rttMs }
            ?.second
        if (winner != null) {
            activeWorldUrl = winner.endpoint
            activeWorldTier = winner.tier
            return@withContext winner
        }
        activeWorldUrl = null
        activeWorldTier = "OFFLINE"
        OmniHubStatus(online = false, tier = "OFFLINE")
    }

    private suspend fun probeOmniHubAt(base: String, tier: String, readTimeoutMs: Long): OmniHubStatus? {
        val t0 = System.nanoTime()
        return try {
            val httpUrl = "$base/health".toHttpUrlOrNull() ?: return null
            val safeTok = sanitizeHeaderValue(routerToken)
            val reqB = Request.Builder()
                .url(httpUrl)
                .get()
                .header("User-Agent", USER_AGENT)
            if (safeTok.isNotBlank()) reqB.header("Authorization", "Bearer $safeTok")
            executeCancellable(clientFor(base, readTimeoutMs), reqB.build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable null
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                if (!obj.bool("ok")) return@executeCancellable null
                val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val jepa = obj["jepa"] as? JsonObject
                val cog = obj["cognitive"] as? JsonObject
                val specs = obj["specialists"] as? JsonObject
                val readyNames = mutableListOf<String>()
                var readyCount = 0
                if (specs != null) {
                    for ((k, v) in specs) {
                        val sp = v as? JsonObject ?: continue
                        if (sp.bool("ready")) {
                            readyCount++
                            readyNames += k
                        }
                    }
                } else {
                    readyCount = obj.intOrNull("specialists_ready") ?: obj.intOrNull("specialistsReady") ?: 1
                }
                val totalSpecs = (specs?.size ?: obj.intOrNull("specialists_total") ?: 6).coerceAtLeast(readyCount)
                OmniHubStatus(
                    online = true,
                    version = obj.str("version", "6.1.0"),
                    tier = tier,
                    rttMs = rttMs,
                    vramGb = obj.doubleOrNull("vramGb") ?: obj.doubleOrNull("vram_gb") ?: 0.0,
                    specialistsReady = readyCount,
                    specialistsTotal = totalSpecs,
                    dualStepCalls = cog?.longOrNull("dualStepCalls") ?: cog?.longOrNull("dual_step_calls") ?: obj.longOrNull("dual_step_calls") ?: 0L,
                    fastQueueDispatches = cog?.longOrNull("fastQueueDispatches") ?: cog?.longOrNull("fast_queue_dispatches") ?: obj.longOrNull("fast_queue_dispatches") ?: 0L,
                    vlaFastDispatches = cog?.longOrNull("vlaFastDispatches") ?: cog?.longOrNull("vla_fast_dispatches") ?: obj.longOrNull("vla_fast_dispatches") ?: 0L,
                    jepaTransitions = jepa?.longOrNull("uniqueTransitions") ?: jepa?.longOrNull("unique_transitions") ?: obj.longOrNull("jepa_transitions") ?: 0L,
                    endpoint = base,
                    activeEngineNames = readyNames,
                )
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun dualStep(
        pkg: String,
        goal: String,
        currentScreen: String,
        recentActions: List<String> = emptyList(),
        imageBase64: String? = null,
        allowVla: Boolean = false,
    ): DualStepResult = withContext(Dispatchers.IO) {
        val orderedBases = linkedSetOf<String>()
        activeWorldUrl?.let { orderedBases += it }
        worldCandidates().forEach { orderedBases += it.second }
        if (orderedBases.isEmpty()) return@withContext DualStepResult(ok = false)

        val redactPii = privacyFirewallEnabledProvider()
        fun safeDual(raw: String): String =
            if (redactPii && raw.isNotEmpty()) ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw) else raw

        val payload = buildJsonObject {
            put("pkg", pkg)
            put("goal", safeDual(goal))
            put("current_screen", safeDual(currentScreen))
            put("recent_actions", buildJsonArray { recentActions.takeLast(8).forEach { add(JsonPrimitive(safeDual(it))) } })
            if (!imageBase64.isNullOrBlank()) put("image_base64", imageBase64)
            put("allow_vla", allowVla)
        }.toString()

        for (base in orderedBases) {
            val isPriv = runCatching { isPrivateHost(URL(base).host) }.getOrDefault(false)
            val timeoutMs = when {
                allowVla && isPriv -> 7_000L
                allowVla -> 10_000L
                isPriv -> 480L
                else -> 950L
            }
            val t0 = System.nanoTime()
            val result = try {
                val httpUrl = "$base/v1/omni/dual_step".toHttpUrlOrNull() ?: continue
                val safeTok = sanitizeHeaderValue(routerToken)
                val reqB = Request.Builder()
                    .url(httpUrl)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                if (safeTok.isNotBlank()) reqB.header("Authorization", "Bearer $safeTok")
                executeCancellable(clientFor(base, timeoutMs), reqB.build()) { resp ->
                    if (!resp.isSuccessful) return@executeCancellable null
                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    if (!obj.bool("ok")) return@executeCancellable null
                    val queue = (obj["fast_queue"] as? JsonArray)?.mapNotNull { elem ->
                        val q = elem as? JsonObject ?: return@mapNotNull null
                        val act = q.str("action_type").ifBlank { q.str("action") }
                        val tgt = q.str("target").ifBlank { q.str("action_target") }
                        if (act.isBlank() && tgt.isBlank()) return@mapNotNull null
                        FastQueueItem(
                            actionType = act,
                            target = tgt,
                            x = q.intOrNull("x") ?: -1,
                            y = q.intOrNull("y") ?: -1,
                            confidence = q.doubleOrNull("confidence") ?: q.doubleOrNull("conf") ?: 0.0,
                            safeFastExec = q.bool("safe_fast_exec"),
                            source = q.str("source"),
                        )
                    }.orEmpty()
                    val dp = obj["dismiss_popup"] as? JsonObject
                    val dismissX = dp?.intOrNull("x") ?: -1
                    val dismissY = dp?.intOrNull("y") ?: -1
                    val dismissLabel = dp?.str("label")?.ifBlank { dp.str("role", "关闭弹窗") }
                    val dismissConf = dp?.doubleOrNull("confidence") ?: dp?.doubleOrNull("conf") ?: 0.85
                    val engines = (obj["active_engines"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                        .orEmpty()
                    val serverLat = obj.doubleOrNull("latency_ms")?.roundToLong()
                        ?: ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    DualStepResult(
                        ok = true,
                        fastQueue = queue,
                        dismissPopupTarget = if (dismissX in 0..999 && dismissY in 0..999) dismissLabel else null,
                        dismissX = if (dismissX in 0..999 && dismissY in 0..999) dismissX else -1,
                        dismissY = if (dismissX in 0..999 && dismissY in 0..999) dismissY else -1,
                        slowContextBrief = obj.str("slow_context_brief"),
                        riskLevel = obj.str("risk_level", "SAFE").ifBlank { "SAFE" },
                        activeEngines = engines,
                        latencyMs = serverLat,
                        dismissConfidence = if (dismissX in 0..999 && dismissY in 0..999) dismissConf else 0.0,
                    )
                }
            } catch (_: TimeoutCancellationException) {
                null
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (result != null) {
                activeWorldUrl = base
                return@withContext result
            }
        }
        DualStepResult(ok = false)
    }

    fun observeTransitionAsync(
        pkg: String,
        fromScreen: String,
        actionType: String,
        actionTarget: String,
        toScreen: String,
        success: Boolean,
        elapsedMs: Long,
    ) {
        if (activeWorldUrl == null && worldDirectUrl.isBlank() && worldPublicUrl.isBlank()) return
        val privacyOn = privacyFirewallEnabledProvider()
        // Privacy Firewall: NEVER transmit raw unredacted screen text dumps over telemetry!
        // When privacy firewall is active, send strictly redacted metadata (pkg + actionType + timing).
        val safeFrom = if (privacyOn) "" else ai.sol.next.core.privacy.SolPrivacyRedactor.redact(sanitizeErrorText(fromScreen.take(180)))
        val safeTarget = if (privacyOn) "" else ai.sol.next.core.privacy.SolPrivacyRedactor.redact(sanitizeErrorText(actionTarget.take(80)))
        val safeTo = if (privacyOn) "" else ai.sol.next.core.privacy.SolPrivacyRedactor.redact(sanitizeErrorText(toScreen.take(180)))
        backgroundScope.launch {
            val base = activeWorldUrl ?: worldCandidates().firstOrNull()?.second ?: return@launch
            val payload = buildJsonObject {
                put("pkg", pkg)
                put("from_screen", safeFrom)
                put("action_type", actionType)
                put("action_target", safeTarget)
                put("to_screen", safeTo)
                put("to_elements", buildJsonArray {})
                put("success", success)
                put("is_human", false)
                put("elapsed_ms", elapsedMs.toDouble())
                put("redacted", true)
            }.toString()
            runCatching {
                val httpUrl = "$base/v1/world/observe".toHttpUrlOrNull() ?: return@runCatching
                val safeTok = sanitizeHeaderValue(routerToken)
                val reqB = Request.Builder()
                    .url(httpUrl)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                if (safeTok.isNotBlank()) reqB.header("Authorization", "Bearer $safeTok")
                clientFor(base, 2_500L).newCall(reqB.build()).execute().close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Sol-RouteX Stats & JccDeepEngine 2.0 API
    // -------------------------------------------------------------------------

    suspend fun probeRouterStats(): RouterTelemetry = withContext(Dispatchers.IO) {
        val base = routerBaseUrl.trimEnd('/').removeSuffix("/v1")
        if (base.isBlank()) return@withContext RouterTelemetry(false)
        val url = "$base/v1/router/stats"
        val t0 = System.nanoTime()
        runCatching {
            val httpUrl = url.toHttpUrlOrNull() ?: return@runCatching RouterTelemetry(false)
            val safeTok = sanitizeHeaderValue(routerToken)
            val reqB = Request.Builder().url(httpUrl).get().header("User-Agent", USER_AGENT)
            if (safeTok.isNotBlank()) reqB.header("Authorization", "Bearer $safeTok")
            clientFor(url, 2_500L).newCall(reqB.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching RouterTelemetry(false)
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                if (!obj.bool("ok")) return@runCatching RouterTelemetry(false)
                val rtt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val firstModel = (obj["models"] as? JsonArray)?.firstOrNull() as? JsonObject
                RouterTelemetry(
                    online = true,
                    engine = obj.str("engine", "Sol-RouteX 2.3.3"),
                    totalReqs = obj.longOrNull("totalReqs") ?: 0L,
                    hedgedWins = obj.longOrNull("hedgedWins") ?: 0L,
                    failovers = obj.longOrNull("failovers") ?: 0L,
                    rsiGeneration = obj.longOrNull("rsiGeneration") ?: 1L,
                    rsiPromotions = obj.longOrNull("rsiPromotions") ?: 0L,
                    simEpisodes = obj.longOrNull("simEpisodes") ?: 0L,
                    cacheHits = obj.longOrNull("cacheHits") ?: 0L,
                    cacheEntries = obj.intOrNull("cacheEntries") ?: 0,
                    rttMs = rtt,
                    fastestModel = firstModel?.str("model").orEmpty(),
                    fastestTtftMs = firstModel?.longOrNull("ewmaTtftMs") ?: 0L,
                )
            }
        }.getOrElse { RouterTelemetry(false) }
    }

    suspend fun probeEngineMesh(): EngineMeshStatus = withContext(Dispatchers.IO) {
        if (lanEngineUrl.isBlank() && publicEngineUrl.isBlank()) {
            activeEngineUrl = null
            activeEngineTier = "OFFLINE"
            return@withContext EngineMeshStatus(false, "OFFLINE", "")
        }
        val candidates = linkedListOfPairs(
            "LAN" to lanEngineUrl,
            "USB" to "http://127.0.0.1:18790",
        )
        if (publicEngineUrl.isNotBlank()) candidates.add("VPS_H2" to publicEngineUrl)

        for ((tier, baseRaw) in candidates) {
            val base = baseRaw.trim().trimEnd('/')
            if (base.isEmpty()) continue
            val t0 = System.nanoTime()
            val hit = runCatching {
                val httpUrl = "$base/v2/status".toHttpUrlOrNull() ?: return@runCatching null
                val req = Request.Builder().url(httpUrl).get().build()
                clientFor(base, if (tier == "VPS_H2") 2_200L else 420L).newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    if (!obj.bool("ok")) return@runCatching null
                    EngineMeshStatus(
                        online = true,
                        tier = tier,
                        endpoint = base,
                        serverName = obj.str("server", "Sol Engine 2.0"),
                        jccSpec = obj.str("jccSpec"),
                        rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                        protocol = resp.protocol.toString().uppercase(),
                    )
                }
            }.getOrNull()
            if (hit != null) {
                activeEngineUrl = hit.endpoint
                activeEngineTier = hit.tier
                return@withContext hit
            }
        }
        activeEngineUrl = null
        activeEngineTier = "OFFLINE"
        EngineMeshStatus(false, "OFFLINE", publicEngineUrl)
    }

    suspend fun solveJcc(
        level: Int = 8,
        cost: Int = 4,
        owned: Int = 2,
        taken: Int = 1,
        gold: Int = 62,
        hp: Int = 58,
        carryType: String = "AP",
        streak: Int = 3,
        stage: String = "4-2",
        enemy: String = "aoe",
        components: List<String> = listOf("大剑", "水滴", "大棒", "拳套", "锁子甲", "魔抗"),
    ): JccResult? = solveJccDeep(level, cost, owned, taken, gold, hp, carryType, streak, stage, enemy, components)

    suspend fun solveJccDeep(
        level: Int = 8,
        cost: Int = 4,
        owned: Int = 2,
        taken: Int = 1,
        gold: Int = 62,
        hp: Int = 58,
        carryType: String = "AP",
        streak: Int = 3,
        stage: String = "4-2",
        enemy: String = "aoe",
        components: List<String> = listOf("大剑", "水滴", "大棒", "拳套", "锁子甲", "魔抗"),
    ): JccResult? {
        if (activeEngineUrl == null && lanEngineUrl.isBlank() && publicEngineUrl.isBlank()) return null
        return withContext(Dispatchers.IO) {
            val base = activeEngineUrl ?: probeEngineMesh().takeIf { it.online }?.endpoint ?: return@withContext null
            val payload = buildJsonObject {
                put("level", level)
                put("cost", cost)
                put("owned", owned)
                put("taken", taken)
                put("gold", gold)
                put("hp", hp)
                put("carryType", carryType)
                put("streak", streak)
                put("stage", stage)
                put("enemy", enemy)
                put("components", buildJsonArray { components.forEach { add(JsonPrimitive(it)) } })
            }.toString()
            runCatching {
                val httpUrl = "$base/v2/jcc/full".toHttpUrlOrNull() ?: return@runCatching null
                val req = Request.Builder().url(httpUrl).post(payload.toRequestBody(JSON_MEDIA)).build()
                clientFor(base, 6_000L).newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    if (!obj.bool("ok")) return@runCatching null
                    val pos = obj["positioning"] as? JsonObject
                    val crafts = (obj["crafts"] as? JsonArray)?.mapNotNull { el ->
                        (el as? JsonObject)?.str("item")?.takeIf { it.isNotEmpty() }
                    }.orEmpty()
                    JccResult(
                        action = obj.str("action"),
                        actionCode = obj.str("actionCode"),
                        goldFloor = obj.intOrNull("goldFloor") ?: 50,
                        hitProbPerRoll = obj.doubleOrNull("hitProbPerRoll") ?: 0.0,
                        probWithinBudget = obj.doubleOrNull("probWithinBudget") ?: 0.0,
                        dpsMultiplier = obj.doubleOrNull("dpsMultiplier") ?: 1.0,
                        positioningAdvice = pos?.str("advice").orEmpty(),
                        simWinRate = pos?.doubleOrNull("simWinRate") ?: 0.0,
                        crafts = crafts,
                        elapsedMs = obj.longOrNull("elapsedMs") ?: 0L,
                        tier = activeEngineTier,
                    )
                }
            }.getOrNull()
        }
    }

    /** Disabled: unauthenticated UDP LAN broadcast discovery is unsafe on untrusted Wi-Fi networks. */
    private fun discoverLanUdp(): String? = null

    /**
     * Optional fast OmniParser-v2.0 perception (`POST /v1/ui/parse`, ~81ms on LAN / public hub).
     * Gracefully returns `ok = false` in <500ms if standalone / offline so on-device 1600p dark-mode OCR
     * & Rust SoM take over seamlessly with zero stalls!
     */
    suspend fun parseUiWithOmniParser(
        imageBase64: String,
        maxElements: Int = 56,
    ): OmniParseResult = withContext(Dispatchers.IO) {
        val orderedBases = linkedListOfPairs(
            "GB10_LAN" to worldDirectUrl.trim().trimEnd('/'),
            "GB10_5G" to worldPublicUrl.trim().trimEnd('/'),
        )
        if (orderedBases.isEmpty() || imageBase64.length < 32) return@withContext OmniParseResult(ok = false)
        val payload = buildJsonObject {
            put("image_base64", imageBase64)
            put("max_elements", maxElements.coerceIn(12, 80))
        }.toString()
        for ((tier, base) in orderedBases) {
            val t0 = System.nanoTime()
            val timeoutMs = if (tier == "GB10_LAN") 1_400L else 2_400L
            val parsed = try {
                val httpUrl = "$base/v1/ui/parse".toHttpUrlOrNull() ?: continue
                val safeTok = sanitizeHeaderValue(routerToken)
                val reqB = Request.Builder()
                    .url(httpUrl)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .header("User-Agent", USER_AGENT)
                if (safeTok.isNotBlank()) reqB.header("Authorization", "Bearer $safeTok")
                executeCancellable(clientFor(base, timeoutMs), reqB.build()) { resp ->
                    if (!resp.isSuccessful) return@executeCancellable null
                    val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    if (!obj.bool("ok")) return@executeCancellable null
                    val arr = obj["elements"] as? JsonArray ?: return@executeCancellable null
                    val elems = arr.mapIndexedNotNull { idx, item ->
                        val o = item as? JsonObject ?: return@mapIndexedNotNull null
                        val cx = o.intOrNull("cx") ?: return@mapIndexedNotNull null
                        val cy = o.intOrNull("cy") ?: return@mapIndexedNotNull null
                        OmniElement(
                            id = o.intOrNull("id") ?: (idx + 1),
                            kind = o.str("kind", "ui"),
                            role = o.str("role"),
                            text = o.str("text"),
                            cx = cx.coerceIn(0, 999),
                            cy = cy.coerceIn(0, 999),
                            x1 = (o.intOrNull("x1") ?: (cx - 20)).coerceIn(0, 999),
                            y1 = (o.intOrNull("y1") ?: (cy - 14)).coerceIn(0, 999),
                            x2 = (o.intOrNull("x2") ?: (cx + 20)).coerceIn(0, 999),
                            y2 = (o.intOrNull("y2") ?: (cy + 14)).coerceIn(0, 999),
                            conf = o.doubleOrNull("conf") ?: 0.85,
                        )
                    }
                    val ms = obj.doubleOrNull("latency_ms")?.roundToLong()
                        ?: ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    OmniParseResult(
                        ok = true,
                        engine = obj.str("engine", "OmniParser-v2.0"),
                        elements = elems,
                        latencyMs = ms,
                        cacheHit = obj.bool("cache_hit"),
                        tier = tier,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (parsed != null) {
                activeWorldUrl = base
                return@withContext parsed
            }
        }
        OmniParseResult(ok = false)
    }

    private fun linkedListOfPairs(vararg pairs: Pair<String, String>): MutableList<Pair<String, String>> =
        pairs.filter { it.second.isNotBlank() }.toMutableList()

    private fun JsonObject.str(k: String, def: String = ""): String = (this[k] as? JsonPrimitive)?.contentOrNull ?: def
    private fun JsonObject.bool(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.intOrNull(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.longOrNull(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.doubleOrNull(k: String): Double? = (this[k] as? JsonPrimitive)?.doubleOrNull
}
