/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Clean-room Apache-2.0 Gateway & Provider Protocol Adapter for Sol Next.
 *
 * Deeply supports **Sub2API**, **New API / One API**, OpenAI Chat Completions,
 * OpenAI Responses API (`/v1/responses`), Anthropic Messages API (`/v1/messages`),
 * live `/v1/models` discovery, New API quota balance lookup, and Deep-Link deep-link import
 * (`ccswitch://v1/import?...` / `solnext://v1/import?...`).
 */
object SolProviderGateway {

    const val PROTO_AUTO = "auto"
    const val PROTO_OPENAI = "openai"
    const val PROTO_OPENAI_RESPONSES = "openai_responses"
    const val PROTO_ANTHROPIC = "anthropic"
    const val PROTO_NEWAPI = "newapi"
    const val PROTO_SUB2API = "sub2api"

    val VALID_PROTOCOLS = setOf(
        PROTO_AUTO,
        PROTO_OPENAI,
        PROTO_OPENAI_RESPONSES,
        PROTO_ANTHROPIC,
        PROTO_NEWAPI,
        PROTO_SUB2API,
    )

    data class ProviderPreset(
        val id: String,
        val label: String,
        val badge: String,
        val defaultBaseUrl: String,
        val defaultModel: String,
        val protocol: String,
        val quickModels: List<String>,
        val hint: String,
    )

    data class ImportedProvider(
        val displayName: String,
        val baseUrl: String,
        val apiKey: String,
        val modelId: String,
        val protocol: String,
    )

    data class ModelsFetchResult(
        val ok: Boolean,
        val models: List<String> = emptyList(),
        val latencyMs: Long = 0L,
        val message: String = "",
    )

    data class BalanceProbeResult(
        val available: Boolean,
        val summary: String = "",
    )

    val PRESETS: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "sub2api",
            label = "Sub2API",
            badge = "订阅网关",
            defaultBaseUrl = "https://your-sub2api.example.com/v1",
            defaultModel = "claude-sonnet-4-6",
            protocol = PROTO_SUB2API,
            quickModels = listOf(
                "claude-sonnet-4-6",
                "claude-opus-4-6",
                "gpt-5.4",
                "gpt-5.3-codex",
                "gemini-2.5-pro",
                "deepseek-chat",
            ),
            hint = "支持 Sub2API 聚合订阅（Chat / Responses / Claude Messages 与 /v1/models 自动发现）",
        ),
        ProviderPreset(
            id = "newapi",
            label = "New API",
            badge = "聚合中转",
            defaultBaseUrl = "https://your-newapi.example.com/v1",
            defaultModel = "deepseek-chat",
            protocol = PROTO_NEWAPI,
            quickModels = listOf(
                "deepseek-chat",
                "deepseek-reasoner",
                "claude-sonnet-4-6",
                "gpt-4o",
                "gpt-5.4",
                "gemini-2.5-flash",
            ),
            hint = "深度兼容 New API / One API（一键拉取 /v1/models、余额查询、随时只改模型名）",
        ),
        ProviderPreset(
            id = "deepseek",
            label = "DeepSeek",
            badge = "官方直连",
            defaultBaseUrl = "https://api.deepseek.com/v1",
            defaultModel = "deepseek-chat",
            protocol = PROTO_OPENAI,
            quickModels = listOf("deepseek-chat", "deepseek-reasoner"),
            hint = "DeepSeek 官方高速直连，低延迟高性价比",
        ),
        ProviderPreset(
            id = "openai",
            label = "OpenAI",
            badge = "官方直连",
            defaultBaseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
            protocol = PROTO_OPENAI,
            quickModels = listOf("gpt-4o-mini", "gpt-4o", "gpt-5.4", "o4-mini"),
            hint = "支持 OpenAI Chat Completions 与 Responses API",
        ),
        ProviderPreset(
            id = "claude",
            label = "Claude",
            badge = "Anthropic",
            defaultBaseUrl = "https://api.anthropic.com/v1",
            defaultModel = "claude-sonnet-4-6",
            protocol = PROTO_ANTHROPIC,
            quickModels = listOf("claude-sonnet-4-6", "claude-opus-4-6", "claude-3-7-sonnet-latest"),
            hint = "原生 Anthropic /v1/messages 协议（支持 x-api-key 与 Bearer 双鉴权）",
        ),
        ProviderPreset(
            id = "openrouter",
            label = "OpenRouter",
            badge = "全球聚合",
            defaultBaseUrl = "https://openrouter.ai/api/v1",
            defaultModel = "deepseek/deepseek-chat",
            protocol = PROTO_OPENAI,
            quickModels = listOf("deepseek/deepseek-chat", "anthropic/claude-sonnet-4", "openai/gpt-4o-mini", "google/gemini-2.5-flash"),
            hint = "支持 PKCE 一键网页授权与数百款全球旗舰模型",
        ),
        ProviderPreset(
            id = "siliconflow",
            label = "硅基流动",
            badge = "国内高速",
            defaultBaseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "deepseek-ai/DeepSeek-V3",
            protocol = PROTO_OPENAI,
            quickModels = listOf("deepseek-ai/DeepSeek-V3", "deepseek-ai/DeepSeek-R1", "Qwen/Qwen2.5-72B-Instruct"),
            hint = "国内高速直连节点，支持 DeepSeek 与 Qwen 系列",
        ),
        ProviderPreset(
            id = "qwen",
            label = "通义千问",
            badge = "阿里云",
            defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-plus",
            protocol = PROTO_OPENAI,
            quickModels = listOf("qwen-plus", "qwen-turbo", "qwen-max", "qwq-plus"),
            hint = "阿里云百炼 OpenAI 兼容接口",
        ),
        ProviderPreset(
            id = "ollama",
            label = "Ollama 本地",
            badge = "局域网",
            defaultBaseUrl = "http://192.168.1.100:11434/v1",
            defaultModel = "qwen3:8b",
            protocol = PROTO_OPENAI,
            quickModels = listOf("qwen3:8b", "deepseek-r1:8b", "llama3.3:8b"),
            hint = "连接局域网 Mac/PC/Linux Ollama 或 vLLM 服务",
        ),
    )

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    fun normalizeProtocol(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (clean) {
            PROTO_OPENAI, "openai_chat", "chat", "chat_completions" -> PROTO_OPENAI
            PROTO_OPENAI_RESPONSES, "responses", "codex" -> PROTO_OPENAI_RESPONSES
            PROTO_ANTHROPIC, "claude", "messages" -> PROTO_ANTHROPIC
            PROTO_NEWAPI, "new-api", "oneapi", "one-api" -> PROTO_NEWAPI
            PROTO_SUB2API, "sub2" -> PROTO_SUB2API
            else -> PROTO_AUTO
        }
    }

    fun protocolDisplayLabel(protocol: String): String = when (normalizeProtocol(protocol)) {
        PROTO_SUB2API -> "Sub2API"
        PROTO_NEWAPI -> "New API"
        PROTO_ANTHROPIC -> "Claude 原生"
        PROTO_OPENAI_RESPONSES -> "Responses API"
        PROTO_OPENAI -> "OpenAI 兼容"
        else -> "自动识别"
    }

    /**
     * Normalizes user-pasted Base URLs cleanly for New API, Sub2API, OpenAI, and Anthropic relays:
     * strips trailing endpoint paths (`/chat/completions`, `/responses`, `/messages`, `/models`),
     * preserves custom Sub2API/New API prefixes (`/antigravity/v1`, `/compatible-mode/v1`),
     * and appends `/v1` when the user only pasted the bare domain root (`https://my-newapi.com`).
     */
    fun normalizeGatewayBaseUrl(rawUrl: String): String {
        var u = rawUrl.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            u = "https://$u"
        }
        val stripSuffixes = listOf(
            "/v1/chat/completions",
            "/chat/completions",
            "/v1/responses",
            "/responses",
            "/v1/messages",
            "/messages",
            "/v1/models",
            "/models",
        )
        for (suffix in stripSuffixes) {
            if (u.endsWith(suffix, ignoreCase = true)) {
                val keepV1 = suffix.startsWith("/v1/")
                u = u.dropLast(suffix.length).trimEnd('/')
                if (keepV1 && !u.endsWith("/v1", ignoreCase = true)) {
                    u = "$u/v1"
                }
                break
            }
        }
        val uri = runCatching { URI(u) }.getOrNull()
        val path = uri?.path?.trimEnd('/').orEmpty()
        if (path.isEmpty()) {
            u = "$u/v1"
        }
        return u
    }

    /**
     * Resolves the effective wire transport (`"anthropic"`, `"openai_responses"`, or `"openai"`)
     * from explicit user protocol selection, gateway URL hints, and model name.
     */
    fun resolveWireProtocol(
        baseUrl: String,
        explicitProtocol: String = PROTO_AUTO,
        modelId: String = "",
    ): String {
        val norm = normalizeProtocol(explicitProtocol)
        if (norm == PROTO_ANTHROPIC) return PROTO_ANTHROPIC
        if (norm == PROTO_OPENAI_RESPONSES) return PROTO_OPENAI_RESPONSES
        if (norm == PROTO_OPENAI || norm == PROTO_NEWAPI) return PROTO_OPENAI

        val cleanUrl = normalizeGatewayBaseUrl(baseUrl)
        val uri = runCatching { URI(cleanUrl) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val path = uri?.path.orEmpty().lowercase(Locale.ROOT)

        if (host == "api.anthropic.com" || host.endsWith(".anthropic.com") ||
            path == "/anthropic" || path.startsWith("/anthropic/") || path.contains("/antigravity/")
        ) {
            return PROTO_ANTHROPIC
        }
        if (norm == PROTO_SUB2API) {
            val m = modelId.trim().lowercase(Locale.ROOT)
            if (m.contains("codex")) return PROTO_OPENAI_RESPONSES
            return PROTO_OPENAI
        }
        return PROTO_OPENAI
    }

    /**
     * Parses a Deep-Link / New API / Sub2API deep-link (`ccswitch://v1/import?...`, `solnext://v1/import?...`)
     * OR a pasted JSON provider snippet into a clean [ImportedProvider].
     */
    fun parseCcSwitchImport(rawInput: String): ImportedProvider? {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return null

        // Format 1: JSON object snippet (`{"name":"...", "baseUrl":"...", "apiKey":"...", "model":"..."}`)
        if (raw.startsWith("{") && raw.endsWith("}")) {
            val obj = runCatching { lenientJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            return parseFromMap(
                obj.entries.associate { (k, v) ->
                    k.lowercase(Locale.ROOT) to ((v as? JsonPrimitive)?.contentOrNull.orEmpty())
                },
            )
        }

        // Format 2: Deep link `ccswitch://v1/import?...` or `solnext://v1/import?...`
        val lower = raw.lowercase(Locale.ROOT)
        if (!lower.startsWith("ccswitch://") && !lower.startsWith("solnext://")) return null
        val query = raw.substringAfter('?', "")
        if (query.isBlank()) return null

        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decodeUrlParam(pair.substring(0, eq)).lowercase(Locale.ROOT)
            val v = decodeUrlParam(pair.substring(eq + 1))
            if (k.isNotEmpty() && v.isNotEmpty()) {
                params[k] = v
            }
        }

        // Some New API / Sub2API ccswitch links pack JSON inside a `config` / `data` base64 parameter
        val packed = params["config"] ?: params["data"] ?: params["payload"]
        if (!packed.isNullOrBlank()) {
            val decoded = runCatching {
                val b64 = packed.replace('-', '+').replace('_', '/')
                val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
            }.getOrNull().orEmpty().trim()
            if (decoded.startsWith("{")) {
                parseCcSwitchImport(decoded)?.let { inner ->
                    return inner.copy(
                        displayName = params["name"]?.takeIf { it.isNotBlank() } ?: inner.displayName,
                        apiKey = params["apikey"] ?: params["api_key"] ?: params["key"] ?: params["token"] ?: inner.apiKey,
                        baseUrl = (params["endpoint"] ?: params["baseurl"] ?: params["base_url"] ?: params["url"])
                            ?.takeIf { it.isNotBlank() }?.let(::normalizeGatewayBaseUrl) ?: inner.baseUrl,
                    )
                }
            }
        }

        return parseFromMap(params)
    }

    private fun parseFromMap(params: Map<String, String>): ImportedProvider? {
        val rawUrl = params["endpoint"]
            ?: params["baseurl"]
            ?: params["base_url"]
            ?: params["apiurl"]
            ?: params["api_url"]
            ?: params["url"]
            ?: params["anthropic_base_url"]
            ?: params["openai_base_url"]
            ?: ""
        val apiKey = params["apikey"]
            ?: params["api_key"]
            ?: params["key"]
            ?: params["token"]
            ?: params["anthropic_auth_token"]
            ?: params["openai_api_key"]
            ?: ""
        if (rawUrl.isBlank() && apiKey.isBlank()) return null

        val cleanUrl = if (rawUrl.isNotBlank()) normalizeGatewayBaseUrl(rawUrl) else ""
        val modelId = params["model"]
            ?: params["modelid"]
            ?: params["model_id"]
            ?: params["defaultmodel"]
            ?: params["default_model"]
            ?: ""
        val rawType = params["protocol"] ?: params["type"] ?: params["app"] ?: params["provider"] ?: ""
        val protocol = when {
            rawType.contains("sub2", ignoreCase = true) || cleanUrl.contains("sub2", ignoreCase = true) -> PROTO_SUB2API
            rawType.contains("newapi", ignoreCase = true) || rawType.contains("new-api", ignoreCase = true) ||
                rawType.contains("oneapi", ignoreCase = true) -> PROTO_NEWAPI
            rawType.contains("claude", ignoreCase = true) || rawType.contains("anthropic", ignoreCase = true) -> PROTO_ANTHROPIC
            rawType.contains("codex", ignoreCase = true) || rawType.contains("response", ignoreCase = true) -> PROTO_OPENAI_RESPONSES
            else -> normalizeProtocol(rawType)
        }
        val hostTitle = runCatching { URI(cleanUrl).host.orEmpty() }.getOrDefault("")
        val displayName = (params["name"] ?: params["title"] ?: params["displayname"] ?: "")
            .trim()
            .ifBlank {
                when (protocol) {
                    PROTO_SUB2API -> "Sub2API"
                    PROTO_NEWAPI -> "New API"
                    else -> hostTitle.ifBlank { "导入服务商" }
                }
            }
        return ImportedProvider(
            displayName = displayName.take(28),
            baseUrl = cleanUrl,
            apiKey = apiKey.trim(),
            modelId = modelId.trim(),
            protocol = protocol,
        )
    }

    private fun decodeUrlParam(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    internal fun sanitizeHeaderValue(raw: String): String =
        raw.filter { ch -> ch == '\t' || ch in '\u0020'..'\u007E' }.trim()

    /**
     * Fetches the live model catalog from `GET {baseUrl}/models` (compatible with New API, Sub2API,
     * OpenAI, OpenRouter, DeepSeek, SiliconFlow, Anthropic, and Ollama).
     */
    fun fetchGatewayModels(
        baseUrl: String,
        apiKey: String,
        protocol: String = PROTO_AUTO,
    ): ModelsFetchResult {
        val cleanBase = normalizeGatewayBaseUrl(baseUrl)
        if (cleanBase.isBlank()) return ModelsFetchResult(false, message = "请先填写 API Base URL")
        val endpoint = "${cleanBase.trimEnd('/')}/models"
        val httpUrl = endpoint.toHttpUrlOrNull()
            ?: return ModelsFetchResult(false, message = "API Base URL 格式无效，请检查地址")
        val cleanKey = sanitizeHeaderValue(apiKey)
        val t0 = System.nanoTime()
        return runCatching {
            val client = SolSharedHttp.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .build()
            val reqBuilder = Request.Builder()
                .url(httpUrl)
                .get()
                .header("Accept", "application/json")
            if (cleanKey.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $cleanKey")
                if (normalizeProtocol(protocol) in setOf(PROTO_ANTHROPIC, PROTO_SUB2API, PROTO_AUTO)) {
                    reqBuilder.header("x-api-key", cleanKey)
                    reqBuilder.header("anthropic-version", "2023-06-01")
                }
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@use ModelsFetchResult(
                        ok = false,
                        latencyMs = ms,
                        message = "拉取模型列表失败 (HTTP ${resp.code} · ${ms} ms)",
                    )
                }
                val models = parseModelsResponse(body)
                if (models.isEmpty()) {
                    ModelsFetchResult(false, latencyMs = ms, message = "接口已连通 (${ms} ms)，但未返回可用模型列表")
                } else {
                    ModelsFetchResult(
                        ok = true,
                        models = models,
                        latencyMs = ms,
                        message = "✓ 已拉取 ${models.size} 个可用模型 · ${ms} ms",
                    )
                }
            }
        }.getOrElse { err ->
            val safe = SolMeshClient.sanitizeErrorText(err.message.orEmpty(), listOf(apiKey.trim(), cleanKey))
                .ifBlank { err.javaClass.simpleName }
                .take(80)
            ModelsFetchResult(false, message = "拉取模型列表异常：$safe")
        }
    }

    /** Parses OpenAI / New API / Sub2API / Anthropic / Ollama `/models` JSON payloads cleanly. */
    fun parseModelsResponse(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val root = lenientJson.parseToJsonElement(rawJson)
            val arr: JsonArray? = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray)
                else -> null
            }
            if (arr == null) return@runCatching emptyList()
            arr.mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    is JsonObject -> ((elem["id"] as? JsonPrimitive)?.contentOrNull
                        ?: (elem["name"] as? JsonPrimitive)?.contentOrNull)
                        ?.trim()
                        ?.removePrefix("models/")
                        ?.takeIf { it.isNotEmpty() }
                    else -> null
                }
            }.distinct().sortedWith(
                compareByDescending<String> {
                    val m = it.lowercase(Locale.ROOT)
                    when {
                        m.contains("claude-sonnet-4") || m.contains("claude-opus-4") -> 5
                        m.contains("gpt-5") || m.contains("deepseek-v") || m == "deepseek-chat" -> 4
                        m.contains("gemini-2.5") || m.contains("gpt-4o") -> 3
                        m.contains("deepseek") || m.contains("claude") || m.contains("qwen") -> 2
                        else -> 1
                    }
                }.thenBy { it.lowercase(Locale.ROOT) },
            )
        }.getOrDefault(emptyList())
    }

    /**
     * Best-effort balance / quota probe for New API (`/v1/dashboard/billing/subscription` & `/api/user/self`)
     * and Sub2API gateways; never throws and silently returns unavailable if gateway doesn't expose billing.
     */
    fun probeGatewayBalance(
        baseUrl: String,
        apiKey: String,
    ): BalanceProbeResult {
        val cleanBase = normalizeGatewayBaseUrl(baseUrl)
        val cleanKey = sanitizeHeaderValue(apiKey)
        if (cleanBase.isBlank() || cleanKey.isBlank()) return BalanceProbeResult(false)
        val client = SolSharedHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()

        // 1. OpenAI / New API / Sub2API compatible `/dashboard/billing/subscription`
        val subUrl = "${cleanBase.trimEnd('/')}/dashboard/billing/subscription".toHttpUrlOrNull()
        if (subUrl != null) {
            runCatching {
                val req = Request.Builder()
                    .url(subUrl)
                    .get()
                    .header("Authorization", "Bearer $cleanKey")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = lenientJson.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@use
                        val limitUsd = (obj["hard_limit_usd"] as? JsonPrimitive)?.doubleOrNull
                            ?: (obj["system_hard_limit_usd"] as? JsonPrimitive)?.doubleOrNull
                        if (limitUsd != null && limitUsd >= 0.0) {
                            return BalanceProbeResult(
                                available = true,
                                summary = String.format(Locale.US, "总额度 \$%.2f", limitUsd),
                            )
                        }
                    }
                }
            }
        }

        // 2. New API `/api/user/self` (`quota` divided by 500,000 = USD)
        val origin = runCatching {
            val u = URI(cleanBase)
            val portPart = if (u.port > 0) ":${u.port}" else ""
            if (u.scheme.isNullOrBlank() || u.host.isNullOrBlank()) "" else "${u.scheme}://${u.host}$portPart"
        }.getOrDefault("")
        val selfUrl = if (origin.isNotBlank()) "$origin/api/user/self".toHttpUrlOrNull() else null
        if (selfUrl != null) {
            runCatching {
                val req = Request.Builder()
                    .url(selfUrl)
                    .get()
                    .header("Authorization", "Bearer $cleanKey")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val root = lenientJson.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@use
                        val data = root["data"] as? JsonObject ?: root
                        val quota = (data["quota"] as? JsonPrimitive)?.longOrNull
                        if (quota != null && quota >= 0L) {
                            val usd = quota.toDouble() / 500_000.0
                            return BalanceProbeResult(
                                available = true,
                                summary = String.format(Locale.US, "剩余额度 \$%.2f", usd),
                            )
                        }
                    }
                }
            }
        }
        return BalanceProbeResult(false)
    }
}
