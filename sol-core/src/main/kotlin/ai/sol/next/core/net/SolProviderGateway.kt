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
    const val PROTO_GEMINI = "gemini"
    const val PROTO_NEWAPI = "newapi"
    const val PROTO_SUB2API = "sub2api"

    val VALID_PROTOCOLS = setOf(
        PROTO_AUTO,
        PROTO_OPENAI,
        PROTO_OPENAI_RESPONSES,
        PROTO_ANTHROPIC,
        PROTO_GEMINI,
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
            id = "gemini",
            label = "Gemini",
            badge = "Google 原生",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-2.5-flash",
            protocol = PROTO_GEMINI,
            quickModels = listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
            hint = "原生 Google Gemini streamGenerateContent 协议（支持思考预算与多模态识图）",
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
            id = "volc_coding_plan",
            label = "火山 Coding Plan",
            badge = "编程套餐",
            defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/coding/v3",
            defaultModel = "ark-code-latest",
            protocol = PROTO_OPENAI,
            quickModels = listOf(
                "ark-code-latest",
                "doubao-seed-2.0-code",
                "doubao-seed-2.0-pro",
                "deepseek-v3.2",
                "kimi-k2.5",
                "glm-4.7",
                "minimax-m2.5",
            ),
            hint = "火山方舟 Coding Plan 专属通道（请填写 Coding Plan 专属 API Key；也支持填 /api/coding 走 Claude 兼容协议）",
        ),
        ProviderPreset(
            id = "volc_agent_plan",
            label = "火山 Agent Plan",
            badge = "智能体套餐",
            defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/plan/v3",
            defaultModel = "doubao-seed-2.1-pro",
            protocol = PROTO_OPENAI,
            quickModels = listOf(
                "doubao-seed-2.1-pro",
                "doubao-seed-2.0-pro",
                "doubao-seed-2.0-code",
                "doubao-seed-2.1-turbo",
                "doubao-seed-2.0-lite",
                "kimi-k2.5",
                "glm-4.7",
                "deepseek-v3.2",
            ),
            hint = "火山方舟 Agent Plan 专属通道（请填写 Agent Plan 订阅页生成的专属 API Key）",
        ),
        ProviderPreset(
            id = "cloudflare_workers_ai",
            label = "Cloudflare Workers AI",
            badge = "边缘 GPU",
            defaultBaseUrl = "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
            defaultModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
            protocol = PROTO_OPENAI,
            quickModels = listOf(
                "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                "@cf/qwen/qwq-32b",
                "@cf/deepseek-ai/deepseek-r1-distill-qwen-32b",
                "@cf/meta/llama-4-scout-17b-16e-instruct",
                "@cf/mistralai/mistral-small-3.1-24b-instruct",
            ),
            hint = "将 {account_id} 替换为 Cloudflare 32 位 Account ID 并填入 Workers AI API Token（全球边缘免费额度高）",
        ),
        ProviderPreset(
            id = "groq",
            label = "Groq Cloud",
            badge = "LPU 极速",
            defaultBaseUrl = "https://api.groq.com/openai/v1",
            defaultModel = "llama-3.3-70b-versatile",
            protocol = PROTO_OPENAI,
            quickModels = listOf("llama-3.3-70b-versatile", "qwen/qwen3-32b", "deepseek-r1-distill-llama-70b"),
            hint = "Groq LPU 毫秒级推理，同时兼容 Whisper v3 Turbo 极速云端语音识别",
        ),
        ProviderPreset(
            id = "xai_grok",
            label = "xAI Grok",
            badge = "官方直连",
            defaultBaseUrl = "https://api.x.ai/v1",
            defaultModel = "grok-3-mini",
            protocol = PROTO_OPENAI,
            quickModels = listOf("grok-3-mini", "grok-3", "grok-2-vision-1212"),
            hint = "xAI 官方 Grok OpenAI 兼容接口",
        ),
        ProviderPreset(
            id = "kimi",
            label = "Kimi 月之暗面",
            badge = "国内直连",
            defaultBaseUrl = "https://api.moonshot.cn/v1",
            defaultModel = "kimi-k2-0711-preview",
            protocol = PROTO_OPENAI,
            quickModels = listOf("kimi-k2-0711-preview", "moonshot-v1-32k", "moonshot-v1-128k"),
            hint = "月之暗面 Kimi 官方高速超长上下文接口",
        ),
        ProviderPreset(
            id = "zhipu_glm",
            label = "智谱 GLM",
            badge = "国内直连",
            defaultBaseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4.5-flash",
            protocol = PROTO_OPENAI,
            quickModels = listOf("glm-4.5-flash", "glm-4.5", "glm-4v-plus"),
            hint = "智谱 BigModel 官方接口，免费 Flash 与多模态视觉模型直连",
        ),
        ProviderPreset(
            id = "together",
            label = "Together AI",
            badge = "开源云算力",
            defaultBaseUrl = "https://api.together.xyz/v1",
            defaultModel = "meta-llama/Llama-3.3-70B-Instruct-Turbo",
            protocol = PROTO_OPENAI,
            quickModels = listOf("meta-llama/Llama-3.3-70B-Instruct-Turbo", "deepseek-ai/DeepSeek-V3", "Qwen/Qwen2.5-72B-Instruct-Turbo"),
            hint = "Together AI 高速开源旗舰模型托管集群",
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
            PROTO_GEMINI, "google", "google_gemini", "gemini_native" -> PROTO_GEMINI
            PROTO_NEWAPI, "new-api", "oneapi", "one-api" -> PROTO_NEWAPI
            PROTO_SUB2API, "sub2" -> PROTO_SUB2API
            else -> PROTO_AUTO
        }
    }

    fun protocolDisplayLabel(protocol: String): String = when (normalizeProtocol(protocol)) {
        PROTO_SUB2API -> "Sub2API"
        PROTO_NEWAPI -> "New API"
        PROTO_ANTHROPIC -> "Claude 原生"
        PROTO_GEMINI -> "Gemini 原生"
        PROTO_OPENAI_RESPONSES -> "Responses API"
        PROTO_OPENAI -> "OpenAI 兼容"
        else -> "自动识别"
    }

    /**
     * Normalizes user-pasted Base URLs cleanly for New API, Sub2API, OpenAI, Anthropic, Gemini,
     * Zhipu, DashScope, OpenRouter, and Volcano Ark relays:
     * strips trailing endpoint paths (`/chat/completions`, `/responses`, `/messages`, `/models`),
     * preserves custom prefixes (`/antigravity/v1`, `/compatible-mode/v1`, `/v1beta/openai`),
     * and appends the vendor-exact base path when the user only pasted a bare domain root.
     */
    fun normalizeGatewayBaseUrl(rawUrl: String): String {
        var u = rawUrl.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            u = "https://$u"
        }
        // Strip query strings on pasted endpoint URLs (e.g., `?alt=sse`)
        val qIdx = u.indexOf('?')
        if (qIdx > 0) {
            u = u.substring(0, qIdx).trimEnd('/')
        }
        // Strip native Gemini `:streamGenerateContent` / `:generateContent` model paths
        val geminiActionMatch = Regex("""/models/[^/]+:(?:streamGenerateContent|generateContent)$""", RegexOption.IGNORE_CASE)
            .find(u)
        if (geminiActionMatch != null) {
            u = u.substring(0, geminiActionMatch.range.first).trimEnd('/')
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
        val uri = runCatching {
            URI(u.replace("{", "%7B").replace("}", "%7D"))
        }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val path = uri?.path?.trimEnd('/').orEmpty()
        if (path.isEmpty()) {
            u = when {
                host == "api.perplexity.ai" -> u
                host == "open.bigmodel.cn" || host.endsWith(".bigmodel.cn") -> "$u/api/paas/v4"
                host == "dashscope.aliyuncs.com" || host == "dashscope-intl.aliyuncs.com" -> "$u/compatible-mode/v1"
                host == "openrouter.ai" || host.endsWith(".openrouter.ai") -> "$u/api/v1"
                host == "ark.cn-beijing.volces.com" || (host.startsWith("ark.") && host.endsWith(".volces.com")) -> "$u/api/v3"
                host == "generativelanguage.googleapis.com" -> "$u/v1beta"
                host == "api.groq.com" -> "$u/openai/v1"
                else -> "$u/v1"
            }
        } else if (host == "api.cloudflare.com" && path.contains("/ai", ignoreCase = true) && !path.endsWith("/ai/v1", ignoreCase = true)) {
            u = if (path.endsWith("/ai", ignoreCase = true)) "$u/v1" else u
        } else if (host == "ark.cn-beijing.volces.com" || (host.startsWith("ark.") && host.endsWith(".volces.com"))) {
            when {
                path.equals("/api/plan", ignoreCase = true) -> u = "$u/v3"
                path.equals("/api/coding", ignoreCase = true) -> u = "$u/v1"
            }
        }
        return u
    }

    /**
     * Resolves the effective wire transport (`"anthropic"`, `"gemini"`, `"openai_responses"`, or `"openai"`)
     * from explicit user protocol selection, gateway URL hints, and model name.
     */
    fun resolveWireProtocol(
        baseUrl: String,
        explicitProtocol: String = PROTO_AUTO,
        modelId: String = "",
    ): String {
        val norm = normalizeProtocol(explicitProtocol)
        if (norm == PROTO_ANTHROPIC) return PROTO_ANTHROPIC
        if (norm == PROTO_GEMINI) return PROTO_GEMINI
        if (norm == PROTO_OPENAI_RESPONSES) return PROTO_OPENAI_RESPONSES
        if (norm == PROTO_OPENAI || norm == PROTO_NEWAPI) return PROTO_OPENAI

        val cleanUrl = normalizeGatewayBaseUrl(baseUrl)
        val uri = runCatching { URI(cleanUrl) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val path = uri?.path.orEmpty().trimEnd('/').lowercase(Locale.ROOT)

        if (host == "api.anthropic.com" || host.endsWith(".anthropic.com") ||
            path == "/anthropic" || path.startsWith("/anthropic/") || path.contains("/antigravity/") ||
            ((host == "ark.cn-beijing.volces.com" || (host.startsWith("ark.") && host.endsWith(".volces.com"))) &&
                (path == "/api/coding" || path == "/api/coding/v1"))
        ) {
            return PROTO_ANTHROPIC
        }
        if (host == "generativelanguage.googleapis.com" &&
            !path.endsWith("/openai") && !path.contains("/openai/")
        ) {
            return PROTO_GEMINI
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
            rawType.contains("gemini", ignoreCase = true) || rawType.contains("google", ignoreCase = true) -> PROTO_GEMINI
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
                    PROTO_GEMINI -> "Gemini"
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
                val wire = resolveWireProtocol(cleanBase, protocol)
                val reqHost = httpUrl.host.lowercase(Locale.ROOT)
                val isAnthropicOfficial = reqHost == "api.anthropic.com" || reqHost.endsWith(".anthropic.com")
                if (wire == PROTO_GEMINI) {
                    reqBuilder.header("x-goog-api-key", cleanKey)
                } else if (isAnthropicOfficial) {
                    reqBuilder.header("x-api-key", cleanKey)
                    reqBuilder.header("anthropic-version", "2023-06-01")
                } else {
                    reqBuilder.header("Authorization", "Bearer $cleanKey")
                    if (normalizeProtocol(protocol) in setOf(PROTO_ANTHROPIC, PROTO_SUB2API, PROTO_AUTO)) {
                        reqBuilder.header("x-api-key", cleanKey)
                        reqBuilder.header("anthropic-version", "2023-06-01")
                    }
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
     * Multi-vendor live balance / quota probe supporting:
     * - DeepSeek (`/user/balance`)
     * - OpenRouter (`/api/v1/credits` & `/api/v1/auth/key`)
     * - SiliconFlow (`/v1/user/info`)
     * - Moonshot / Kimi (`/v1/users/me/balance`)
     * - New API / One API / Sub2API (`/dashboard/billing/subscription` + `/dashboard/billing/usage` & `/api/user/self`)
     * Never throws; returns `available = false` silently if a provider does not expose a billing API.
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

        val uri = runCatching { URI(cleanBase.replace("{", "%7B").replace("}", "%7D")) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val isLocalMock = host == "127.0.0.1" || host == "localhost"
        // Early-return for official vendors that do NOT expose a public balance API (avoids 22s hangs & key leaks).
        val isOfficialNoBalanceVendor = !isLocalMock && (
            host == "api.openai.com" ||
                host == "api.anthropic.com" || host.endsWith(".anthropic.com") ||
                host == "generativelanguage.googleapis.com" || host.endsWith(".googleapis.com") ||
                host == "dashscope.aliyuncs.com" || host == "dashscope-intl.aliyuncs.com" ||
                host.endsWith(".volces.com") ||
                host == "api.cloudflare.com" ||
                host == "open.bigmodel.cn" || host.endsWith(".bigmodel.cn") ||
                host == "api.groq.com" ||
                host == "api.x.ai" ||
                host == "api.together.xyz" ||
                host == "api.perplexity.ai"
            )
        if (isOfficialNoBalanceVendor) return BalanceProbeResult(false)

        val origin = runCatching {
            val u = uri ?: URI(cleanBase.replace("{", "%7B").replace("}", "%7D"))
            val portPart = if (u.port > 0) ":${u.port}" else ""
            if (u.scheme.isNullOrBlank() || u.host.isNullOrBlank()) "" else "${u.scheme}://${u.host}$portPart"
        }.getOrDefault("")

        fun fetchJsonObject(urlStr: String): JsonObject? {
            val httpUrl = urlStr.toHttpUrlOrNull() ?: return null
            return runCatching {
                val req = Request.Builder()
                    .url(httpUrl)
                    .get()
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $cleanKey")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val obj = lenientJson.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
                        ?: return@use null
                    // Reject HTTP 200 error envelopes (`success == false`, `status == false`, non-200 `code`, etc.)
                    val successStr = (obj["success"] as? JsonPrimitive)?.contentOrNull
                    val statusStr = (obj["status"] as? JsonPrimitive)?.contentOrNull
                    val okStr = (obj["ok"] as? JsonPrimitive)?.contentOrNull
                    if (successStr.equals("false", ignoreCase = true) ||
                        statusStr.equals("false", ignoreCase = true) ||
                        okStr.equals("false", ignoreCase = true)
                    ) {
                        return@use null
                    }
                    if (obj["error"] != null && obj["error"] !is kotlinx.serialization.json.JsonNull) {
                        return@use null
                    }
                    val codeNum = (obj["code"] as? JsonPrimitive)?.longOrNull
                    val explicitlyOk = successStr.equals("true", ignoreCase = true) ||
                        statusStr.equals("true", ignoreCase = true)
                    if (codeNum != null && codeNum != 200L && !(explicitlyOk && (codeNum == 0L || codeNum == 20000L))) {
                        return@use null
                    }
                    obj
                }
            }.getOrNull()
        }

        fun formatCurrency(currency: String, amount: Double): String {
            val sym = when (currency.trim().uppercase(Locale.ROOT)) {
                "CNY", "RMB", "¥" -> "¥"
                "EUR", "€" -> "€"
                else -> "$"
            }
            return String.format(Locale.US, "%s%.2f", sym, amount)
        }

        // 1. DeepSeek official `/user/balance`
        if (origin.isNotBlank() && (host.contains("deepseek.com") || isLocalMock)) {
            fetchJsonObject("$origin/user/balance")?.let { obj ->
                val infos = obj["balance_infos"] as? JsonArray
                val parsedInfos = infos?.mapNotNull { el ->
                    val entry = el as? JsonObject ?: return@mapNotNull null
                    val totalNum = (entry["total_balance"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                        ?: (entry["total_balance"] as? JsonPrimitive)?.doubleOrNull
                        ?: return@mapNotNull null
                    val currency = (entry["currency"] as? JsonPrimitive)?.contentOrNull ?: "CNY"
                    currency to totalNum
                }.orEmpty()
                val chosen = parsedInfos.firstOrNull { it.second > 0.0 } ?: parsedInfos.firstOrNull()
                if (chosen != null) {
                    return BalanceProbeResult(
                        available = true,
                        summary = "余额 ${formatCurrency(chosen.first, chosen.second)}",
                    )
                }
            }
            if (!isLocalMock && host.contains("deepseek.com")) return BalanceProbeResult(false)
        }

        // 2. OpenRouter official `/api/v1/credits` (and fallback `/api/v1/auth/key`)
        if (origin.isNotBlank() && (host.contains("openrouter.ai") || isLocalMock)) {
            fetchJsonObject("$origin/api/v1/credits")?.let { root ->
                val data = root["data"] as? JsonObject ?: root
                val totalCredits = (data["total_credits"] as? JsonPrimitive)?.doubleOrNull
                val totalUsage = (data["total_usage"] as? JsonPrimitive)?.doubleOrNull
                if (totalCredits != null) {
                    val remaining = (totalCredits - (totalUsage ?: 0.0)).coerceAtLeast(0.0)
                    val usedText = if (totalUsage != null) String.format(Locale.US, " (已用 \$%.2f)", totalUsage) else ""
                    return BalanceProbeResult(
                        available = true,
                        summary = String.format(Locale.US, "余额 \$%.2f%s", remaining, usedText),
                    )
                }
            }
            if (host.contains("openrouter.ai")) {
                fetchJsonObject("$origin/api/v1/auth/key")?.let { root ->
                    val data = root["data"] as? JsonObject ?: root
                    val remaining = (data["limit_remaining"] as? JsonPrimitive)?.doubleOrNull
                    val usage = (data["usage"] as? JsonPrimitive)?.doubleOrNull
                    when {
                        remaining != null -> return BalanceProbeResult(
                            available = true,
                            summary = String.format(Locale.US, "剩余额度 \$%.2f", remaining),
                        )
                        usage != null -> return BalanceProbeResult(
                            available = true,
                            summary = String.format(Locale.US, "已消耗 \$%.2f", usage),
                        )
                    }
                }
                if (!isLocalMock) return BalanceProbeResult(false)
            }
        }

        // 3. SiliconFlow `/v1/user/info`
        if (origin.isNotBlank() && (host.contains("siliconflow.") || isLocalMock)) {
            fetchJsonObject("$origin/v1/user/info")?.let { root ->
                val data = root["data"] as? JsonObject ?: root
                val bal = (data["totalBalance"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                    ?: (data["totalBalance"] as? JsonPrimitive)?.doubleOrNull
                    ?: (data["balance"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                    ?: (data["balance"] as? JsonPrimitive)?.doubleOrNull
                if (bal != null) {
                    val cur = if (host.endsWith(".com")) "USD" else "CNY"
                    return BalanceProbeResult(
                        available = true,
                        summary = "余额 ${formatCurrency(cur, bal)}",
                    )
                }
            }
            if (!isLocalMock && host.contains("siliconflow.")) return BalanceProbeResult(false)
        }

        // 4. Moonshot / Kimi `/v1/users/me/balance`
        if (origin.isNotBlank() && (host.contains("moonshot.") || isLocalMock)) {
            fetchJsonObject("$origin/v1/users/me/balance")?.let { root ->
                val data = root["data"] as? JsonObject ?: root
                val avail = (data["available_balance"] as? JsonPrimitive)?.doubleOrNull
                    ?: (data["available_balance"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                if (avail != null) {
                    val cur = if (host.endsWith(".ai")) "USD" else "CNY"
                    return BalanceProbeResult(
                        available = true,
                        summary = "余额 ${formatCurrency(cur, avail)}",
                    )
                }
            }
            if (!isLocalMock && host.contains("moonshot.")) return BalanceProbeResult(false)
        }

        // 5. OpenAI / New API / Sub2API compatible `/dashboard/billing/subscription` (+ optional usage diff)
        fetchJsonObject("${cleanBase.trimEnd('/')}/dashboard/billing/subscription")?.let { obj ->
            val unlimited = (obj["unlimited_quota"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
            val limitUsd = (obj["hard_limit_usd"] as? JsonPrimitive)?.doubleOrNull
                ?: (obj["system_hard_limit_usd"] as? JsonPrimitive)?.doubleOrNull
            if (unlimited || (limitUsd != null && limitUsd >= 99_999_999.0)) {
                return BalanceProbeResult(available = true, summary = "无限额度")
            }
            if (limitUsd != null && limitUsd >= 0.0) {
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                val calStart = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                    add(java.util.Calendar.DAY_OF_YEAR, -90)
                }
                val calEnd = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                    add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
                val startDate = fmt.format(calStart.time)
                val endDate = fmt.format(calEnd.time)
                val usageObj = fetchJsonObject("${cleanBase.trimEnd('/')}/dashboard/billing/usage?start_date=$startDate&end_date=$endDate")
                val usedCents = (usageObj?.get("total_usage") as? JsonPrimitive)?.doubleOrNull
                val summary = if (usedCents != null && usedCents >= 0.0) {
                    val usedUsd = usedCents / 100.0
                    val rem = (limitUsd - usedUsd).coerceAtLeast(0.0)
                    String.format(Locale.US, "余额 \$%.2f / \$%.2f", rem, limitUsd)
                } else {
                    String.format(Locale.US, "总额度 \$%.2f", limitUsd)
                }
                return BalanceProbeResult(available = true, summary = summary)
            }
        }

        // 6. New API / Sub2API `/api/user/self` (`quota` divided by 500,000 = USD)
        if (origin.isNotBlank()) {
            fetchJsonObject("$origin/api/user/self")?.let { root ->
                val data = root["data"] as? JsonObject ?: root
                val unlimited = (data["unlimited_quota"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
                val quota = (data["quota"] as? JsonPrimitive)?.longOrNull
                if (unlimited || (quota != null && quota.toDouble() / 500_000.0 >= 99_999_999.0)) {
                    return BalanceProbeResult(available = true, summary = "无限额度")
                }
                val used = (data["used_quota"] as? JsonPrimitive)?.longOrNull
                if (quota != null && quota >= 0L) {
                    val usd = quota.toDouble() / 500_000.0
                    val usedPart = if (used != null && used > 0L) {
                        String.format(Locale.US, " (已用 \$%.2f)", used.toDouble() / 500_000.0)
                    } else {
                        ""
                    }
                    return BalanceProbeResult(
                        available = true,
                        summary = String.format(Locale.US, "剩余额度 \$%.2f%s", usd, usedPart),
                    )
                }
                val directBal = (data["balance"] as? JsonPrimitive)?.doubleOrNull
                if (directBal != null) {
                    if (directBal >= 99_999_999.0) {
                        return BalanceProbeResult(available = true, summary = "无限额度")
                    }
                    return BalanceProbeResult(
                        available = true,
                        summary = String.format(Locale.US, "余额 \$%.2f", directBal),
                    )
                }
            }
        }
        return BalanceProbeResult(false)
    }
}
