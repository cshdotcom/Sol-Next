/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable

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
    const val DEEPSEEK_V41_FLASH_MODEL = "deepseek-flash"
    private val DEEPSEEK_V41_FLASH_ID = Regex(
        "^deepseek-(?:flash|v4[.-]?1-?flash)(?:-\\d{4,12})?$",
    )

    /** Returns true when [modelId] or [baseUrl] targets the DeepSeek model family. */
    fun isDeepSeekFamilyTarget(modelId: String, baseUrl: String = ""): Boolean {
        val lowModel = modelId.trim().lowercase(Locale.ROOT)
        val lowUrl = baseUrl.trim().lowercase(Locale.ROOT)
        if (lowUrl.toHttpUrlOrNull()?.host == "api.deepseek.com") return true
        return lowModel.isNotEmpty() && lowModel.contains("deepseek")
    }

    /** Only the built-in quota is tied to Flash. A BYOK route owns its model namespace. */
    fun isAllowedDeepSeekModel(modelId: String, baseUrl: String = "", isBuiltInCharity: Boolean = false): Boolean {
        if (isBuiltInCharity) return isDeepSeekV41Flash(modelId)
        if (!isDeepSeekFamilyTarget(modelId, baseUrl)) return true
        return modelId.isNotBlank() && modelId.trim().none(Char::isISOControl)
    }

    /** Capability defaults such as the Flash context window never apply to arbitrary DeepSeek IDs. */
    fun isDeepSeekV41Flash(modelId: String): Boolean =
        deepSeekFlashLeaf(modelId.trim().lowercase(Locale.ROOT)) != null

    // Magpie exposes SenseNova's branded leaf under raccoon/. Strip its prefix
    // for the family check only. The complete ID still selects the upstream route.
    internal fun deepSeekFlashLeaf(lowerId: String): String? {
        val id = lowerId.removeSuffix(":free")
        val leaf = id.substringAfterLast('/')
        if (DEEPSEEK_V41_FLASH_ID.matches(leaf)) return leaf
        if (!id.startsWith("raccoon/sn-deepseek-v4")) return null
        return id.removePrefix("raccoon/sn-").takeIf(DEEPSEEK_V41_FLASH_ID::matches)
    }

    /** Some relays echo only the selected model's leaf. Never infer a namespace
     * for a different provider, different release, or arbitrary reported ID. */
    internal fun allowedModelReport(requested: String, reported: String): Boolean {
        if (!isDeepSeekFamilyTarget(requested) && !isDeepSeekFamilyTarget(reported)) return true
        if (requested.equals(reported, ignoreCase = true)) return true
        if ('/' in requested) {
            return '/' !in reported && requested.substringAfterLast('/').equals(reported, ignoreCase = true)
        }
        // The unversioned Flash aliases may resolve to a dated Flash snapshot.
        if ('/' in reported) return false
        val requestedFlash = deepSeekFlashLeaf(requested.lowercase(Locale.ROOT)) ?: return false
        return requestedFlash.endsWith("flash") && isDeepSeekV41Flash(reported)
    }

    /** Historical settings/import entry point. Only an empty official selection gets the default.
     * Keep the full upstream ID (including casing, namespaces, dates and local tags) on the wire. */
    fun enforceDeepSeekV41Flash(modelId: String, baseUrl: String = ""): String {
        val clean = modelId.trim()
        return if (clean.isEmpty() && isDeepSeekFamilyTarget(clean, baseUrl)) DEEPSEEK_V41_FLASH_MODEL else clean
    }

    /** Keep every usable upstream model ID, including user-hosted DeepSeek variants. */
    fun filterAllowedModels(models: List<String>, baseUrl: String = ""): List<String> {
        return models
            .map(String::trim)
            .filter { it.isNotEmpty() && isAllowedDeepSeekModel(it, baseUrl) }
            .distinct()
    }
    const val PROTO_OPENAI = "openai"
    const val PROTO_OPENAI_RESPONSES = "openai_responses"
    const val PROTO_ANTHROPIC = "anthropic"
    const val PROTO_GEMINI = "gemini"
    const val PROTO_NEWAPI = "newapi"
    const val PROTO_SUB2API = "sub2api"

    // A complete URL carries information that normalizing to a base URL would lose.
    // These are routing preferences, never additional wire formats or UI choices.
    const val PROTO_AUTO_CHAT = "auto_chat"
    const val PROTO_AUTO_RESPONSES = "auto_responses"
    val automaticModes = setOf(PROTO_AUTO, PROTO_NEWAPI, PROTO_SUB2API, PROTO_AUTO_CHAT, PROTO_AUTO_RESPONSES)

    val VALID_PROTOCOLS = setOf(
        PROTO_AUTO,
        PROTO_AUTO_CHAT,
        PROTO_AUTO_RESPONSES,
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
        val agentModel: String = "",
        val visionModel: String = "",
        val voiceModel: String = "",
        val imageModel: String = "",
        val videoModel: String = "",
        val app: String = "",
        val nativeProviderJson: String = "",
        val sourceId: String = "",
        /** Alternate endpoints only. The primary endpoint remains [baseUrl]. */
        val endpoints: List<String> = emptyList(),
        /** Desktop selection metadata. Importing a link does not activate this provider. */
        val isCurrent: Boolean = false,
    )

    data class ModelsFetchResult(
        val ok: Boolean,
        val models: List<String> = emptyList(),
        val latencyMs: Long = 0L,
        val message: String = "",
        val modelMetadata: List<ModelMetadata> = emptyList(),
        val catalogReceived: Boolean = ok,
    )

    private val reasoningLevel = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    fun validEffort(raw: String): String? =
        raw.trim().lowercase(Locale.ROOT).takeIf(reasoningLevel::matches)

    private fun HttpUrl.isStudioOrigin() = isHttps && host == "generativelanguage.googleapis.com" &&
        port == 443 && username.isEmpty() && password.isEmpty()

    /** Google lists resource names as models/<id>. Keep other providers' namespaces intact. */
    fun catalogId(model: String, baseUrl: String): String {
        val id = model.trim()
        if (!id.startsWith("models/")) return id
        val url = baseUrl.toHttpUrlOrNull()
        return if (url?.isStudioOrigin() == true)
            id.removePrefix("models/") else id
    }

    fun catalogMetadata(baseUrl: String, modelId: String, metadata: List<ModelMetadata>): ModelMetadata? {
        val selected = catalogId(modelId, baseUrl)
        return metadata.firstOrNull { catalogId(it.id, baseUrl) == selected }
    }

    /** Public, provider-reported model capabilities. Unknown fields remain unknown. */
    @Serializable
    data class ModelMetadata(
        val id: String,
        val contextWindow: Long? = null,
        val maxOutputTokens: Long? = null,
        val inputModalities: List<String> = emptyList(),
        val supportsReasoning: Boolean? = null,
        val reasoningEfforts: List<String> = emptyList(),
        val outputModalities: List<String> = emptyList(),
        val supportsGenerateContent: Boolean? = null,
        val supportsTools: Boolean? = null,
        /** Only a declared operation. Never an endpoint URL, provider label or model-name guess. */
        val advertisedWire: String? = null,
        /** An explicit priority tier on this exact provider model, never a user preference. */
        val supportsPriority: Boolean = false,
    ) {
        val advertisedProtocol: String? get() = when (advertisedWire) {
            PROTO_OPENAI_RESPONSES, PROTO_OPENAI -> advertisedWire
            "messages.create" -> PROTO_ANTHROPIC
            "models.generateContent" -> PROTO_GEMINI
            else -> null
        }

        val supportedLevels: List<String>
            get() = if (supportsReasoning == false) emptyList() else reasoningEfforts.mapNotNull(::validEffort).distinct()

        /** Match exact vendor levels before considering aliases. Never invent a wire value. */
        fun matchEffort(value: String): String? {
            val requested = value.trim().lowercase(Locale.ROOT)
            val levels = supportedLevels
            if (requested in levels) return requested
            val aliases = when (requested) {
                "none", "off", "disabled", "0" -> listOf("none", "off", "disabled", "0")
                "low", "fast", "lowest" -> listOf("low", "fast", "lowest")
                "medium", "balanced", "med" -> listOf("medium", "balanced", "med")
                "high", "deep" -> listOf("high", "deep")
                else -> emptyList()
            }
            return aliases.firstOrNull { it in levels }
        }

        fun preferredEffort(requested: String): String = when {
            supportsReasoning == false -> "none"
            supportedLevels.isEmpty() -> requested
            else -> matchEffort(requested) ?: listOf("high", "medium", "low", "minimal", "none")
                .firstOrNull { it in supportedLevels } ?: supportedLevels.first()
        }

        fun outputLimit(): Int? = maxOutputTokens?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }

    // Null means discovery has not been requested. An empty result must never
    // resurrect a cached Flash entry after the server reports only Pro.
    fun selectableModel(model: String, baseUrl: String, catalog: List<String>?): Boolean {
        val id = model.trim()
        return id.isNotEmpty() && isAllowedDeepSeekModel(id, baseUrl) &&
            (!isDeepSeekFamilyTarget(id, baseUrl) || catalog == null || id in catalog)
    }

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
                DEEPSEEK_V41_FLASH_MODEL,
            ),
            hint = "支持 Sub2API 聚合订阅（Chat / Responses / Claude Messages 与 /v1/models 自动发现）",
        ),
        ProviderPreset(
            id = "newapi",
            label = "New API",
            badge = "聚合中转",
            defaultBaseUrl = "https://your-newapi.example.com/v1",
            defaultModel = DEEPSEEK_V41_FLASH_MODEL,
            protocol = PROTO_NEWAPI,
            quickModels = listOf(
                DEEPSEEK_V41_FLASH_MODEL,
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
            defaultModel = DEEPSEEK_V41_FLASH_MODEL,
            protocol = PROTO_OPENAI,
            quickModels = listOf(DEEPSEEK_V41_FLASH_MODEL),
            hint = "使用自己的密钥直连 DeepSeek，可从账号可用的模型中选择",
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
            defaultModel = DEEPSEEK_V41_FLASH_MODEL,
            protocol = PROTO_OPENAI,
            quickModels = listOf(DEEPSEEK_V41_FLASH_MODEL, "anthropic/claude-sonnet-4", "openai/gpt-4o-mini", "google/gemini-2.5-flash"),
            hint = "支持 PKCE 一键网页授权与数百款全球旗舰模型",
        ),
        ProviderPreset(
            id = "siliconflow",
            label = "硅基流动",
            badge = "国内高速",
            defaultBaseUrl = "https://api.siliconflow.cn/v1",
            defaultModel = "Qwen/Qwen2.5-72B-Instruct",
            protocol = PROTO_OPENAI,
            quickModels = listOf("Qwen/Qwen2.5-72B-Instruct", DEEPSEEK_V41_FLASH_MODEL),
            hint = "国内高速直连节点，支持 Qwen 与 DeepSeek V4.1 Flash",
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
            quickModels = listOf("llama-3.3-70b-versatile", "qwen/qwen3-32b"),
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
            quickModels = listOf("meta-llama/Llama-3.3-70B-Instruct-Turbo", "Qwen/Qwen2.5-72B-Instruct-Turbo"),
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
            quickModels = listOf("qwen3:8b", "llama3.3:8b"),
            hint = "连接局域网 Mac/PC/Linux Ollama 或 vLLM 服务",
        ),
    )

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    fun normalizeProtocol(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_').orEmpty()
        return when (clean) {
            PROTO_AUTO_CHAT, PROTO_AUTO_RESPONSES -> clean
            PROTO_OPENAI, "openai_chat", "openai_chat_completions", "openai_completions", "openai_compatible",
            "chat", "chat_completions" -> PROTO_OPENAI
            PROTO_OPENAI_RESPONSES, "openai_responses_api", "responses", "codex", "codex_responses" -> PROTO_OPENAI_RESPONSES
            PROTO_ANTHROPIC, "claude", "messages", "anthropic_messages" -> PROTO_ANTHROPIC
            PROTO_GEMINI, "google", "google_gemini", "google_genai", "google_generative_ai", "gemini_native" -> PROTO_GEMINI
            PROTO_NEWAPI, "new_api", "oneapi", "one_api" -> PROTO_NEWAPI
            PROTO_SUB2API, "sub2_api", "sub2" -> PROTO_SUB2API
            "completions" -> PROTO_OPENAI
            "@ai_sdk/openai" -> PROTO_OPENAI_RESPONSES
            "@ai_sdk/openai_compatible" -> PROTO_OPENAI
            "@ai_sdk/anthropic" -> PROTO_ANTHROPIC
            "@ai_sdk/google" -> PROTO_GEMINI
            else -> PROTO_AUTO
        }
    }

    private fun recognizedImportProtocol(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return normalizeProtocol(clean).takeUnless { it == PROTO_AUTO && !clean.equals(PROTO_AUTO, ignoreCase = true) }
    }

    fun protocolDisplayLabel(protocol: String): String = when (normalizeProtocol(protocol)) {
        PROTO_SUB2API -> "Sub2API"
        PROTO_NEWAPI -> "New API"
        PROTO_ANTHROPIC -> "Claude 原生"
        PROTO_GEMINI -> "Gemini 原生"
        PROTO_OPENAI_RESPONSES -> "Responses API"
        PROTO_OPENAI -> "Chat Completions"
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

    private val astraId = Regex("""(?:gpt[- ]?)?(6(?:\.[0-9]+)?)[- ]astra""")

    /** Match the model field only. Never change the name that the gateway expects on the wire. */
    fun canonicalAstraModelId(modelId: String): String? {
        val bare = modelId.trim().substringAfterLast('/').substringBefore(':').lowercase(Locale.ROOT)
        val version = astraId.matchEntire(bare)?.groupValues?.get(1) ?: return null
        return "gpt-$version-astra"
    }

    fun isAstraReasoningModel(modelId: String): Boolean = canonicalAstraModelId(modelId) != null

    /** Persistent is an execution mode on Responses, never a Chat Completions effort. */
    fun routeEfforts(model: String, metadata: ModelMetadata?, responses: Boolean): List<String> {
        if (metadata?.supportsReasoning == false) return emptyList()
        val astra = canonicalAstraModelId(model) == "gpt-6.3-astra"
        val reported = metadata?.supportedLevels.orEmpty()
        val levels = if (reported.isNotEmpty()) reported else if (astra) {
            listOf("low", "medium", "high", "xhigh", "max", "persistent")
        } else emptyList()
        return levels.filter { it != "persistent" || responses && astra }
    }

    private val CHAT_ONLY_CODEX_HOSTS = setOf(
        "api.groq.com",
        "api.deepseek.com",
        "api.siliconflow.cn",
        "api.moonshot.cn",
        "api.moonshot.ai",
        "open.bigmodel.cn",
        "api.together.xyz",
        "api.perplexity.ai",
        "api.mistral.ai",
        "api.fireworks.ai",
        "api.cerebras.ai",
        "dashscope.aliyuncs.com",
        "dashscope-intl.aliyuncs.com",
    )

    private val geminiMethod = Regex("""/models/[^/]+:(?:streamgeneratecontent|generatecontent)$""")

    /** Normalize only user-managed profiles. OAuth, built-in plans and actual transport
     * calls keep their internal wire contracts. A saved API format from an older client
     * may just be the result of a previous test, so do not lock the CLI to that wire. */
    fun automaticProtocol(baseUrl: String, hint: String? = null, modelId: String = ""): String {
        val mode = normalizeProtocol(hint)
        val raw = baseUrl.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        val target = normalizeGatewayBaseUrl(raw).toHttpUrlOrNull()
        val host = target?.host.orEmpty()
        val officialGoogle = host == "generativelanguage.googleapis.com"
        if (host == "api.openai.com") return PROTO_AUTO_RESPONSES
        if (host == "api.anthropic.com") return PROTO_ANTHROPIC
        if (officialGoogle) return if (target?.encodedPath?.trimEnd('/')?.endsWith("/openai", true) == true)
            PROTO_AUTO_CHAT else PROTO_GEMINI
        endpointPreference(raw)?.let { return it }
        if (mode == PROTO_AUTO_CHAT || mode == PROTO_AUTO_RESPONSES) return mode
        val inferred = resolveWireProtocol(raw, PROTO_AUTO, modelId)
        if (inferred == PROTO_ANTHROPIC || inferred == PROTO_GEMINI) return inferred
        if (mode == PROTO_NEWAPI || mode == PROTO_SUB2API) return mode
        // Private Messages / Gemini endpoints may have a completely opaque prefix.
        if (host !in CHAT_ONLY_CODEX_HOSTS && (mode == PROTO_ANTHROPIC || mode == PROTO_GEMINI)) return mode
        return PROTO_AUTO
    }

    /**
     * Only the CLI has a native Responses stream and a checked Chat adapter. Other clients
     * must keep resolving their own wire format through [resolveWireProtocol].
     */
    fun resolveCodexWireProtocol(
        baseUrl: String,
        explicitProtocol: String = PROTO_AUTO,
        modelId: String = "",
    ): String = resolveCodexWireProtocol(baseUrl, explicitProtocol, modelId, null)

    /** Catalog evidence is valid only for this exact model on the caller's current profile.
     * A declared operation can override a provider-wide guess, never an explicit
     * method, a native authentication contract, or a managed account route. */
    fun resolveCodexWireProtocol(
        baseUrl: String,
        explicitProtocol: String,
        modelId: String,
        modelMetadata: ModelMetadata?,
    ): String {
        val mode = normalizeProtocol(explicitProtocol)
        if (mode !in automaticModes) return mode
        if (mode == PROTO_AUTO_CHAT) return PROTO_OPENAI
        if (mode == PROTO_AUTO_RESPONSES) return PROTO_OPENAI_RESPONSES
        // Some callers supply the pasted method before the settings layer strips it.
        if (endpointPreference(baseUrl.substringBefore('#')) != null) {
            return resolveWireProtocol(baseUrl, automaticProtocol(baseUrl, mode, modelId), modelId)
        }
        // Sub2 and New API describe gateways, not a request format. Honor native paths
        // before attempting a Responses POST with the OpenAI authentication scheme.
        val native = resolveWireProtocol(baseUrl, PROTO_AUTO, modelId)
        if (native == PROTO_ANTHROPIC || native == PROTO_GEMINI) return native
        val target = normalizeGatewayBaseUrl(baseUrl).toHttpUrlOrNull() ?: return PROTO_OPENAI
        val host = target.host.lowercase(Locale.ROOT)
        val path = target.encodedPath.trimEnd('/')
        if ((host == "api.solnext.app" && path == "/v1/models-service/v1") ||
            path.endsWith("/v2/trial/v1")) return PROTO_OPENAI
        val advertised = modelMetadata?.advertisedProtocol
        if (modelMetadata != null && advertised != null &&
            host != "api.openai.com" && host != "chatgpt.com" && host != "chat.openai.com" &&
            host != "generativelanguage.googleapis.com" && modelId.isNotBlank() &&
            catalogId(modelMetadata.id, baseUrl) == catalogId(modelId, baseUrl)) {
            // A native declaration is useful on mixed gateways only when the existing
            // adapter can address exactly this model on the configured API base.
            when (advertised) {
                PROTO_ANTHROPIC -> if (path.endsWith("/v1") && host !in CHAT_ONLY_CODEX_HOSTS) return advertised
                PROTO_GEMINI -> if (host !in CHAT_ONLY_CODEX_HOSTS && !path.endsWith("/openai") &&
                    (path.endsWith("/v1") || path.endsWith("/v1beta")) &&
                    modelId.removePrefix("models/").matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,179}"))) return advertised
                else -> return advertised
            }
        }
        if (host in CHAT_ONLY_CODEX_HOSTS) return PROTO_OPENAI
        if (host == "api.cloudflare.com" && path.endsWith("/ai/v1")) return PROTO_OPENAI
        if (host == "generativelanguage.googleapis.com" && target.encodedPath.contains("/openai", ignoreCase = true)) {
            return PROTO_OPENAI
        }
        return PROTO_OPENAI_RESPONSES
    }

    /**
     * Resolves the effective wire transport (`"anthropic"`, `"gemini"`, `"openai_responses"`, or `"openai"`)
     * from an internal adapter, gateway URL hints, and model name.
     */
    fun resolveWireProtocol(
        baseUrl: String,
        explicitProtocol: String = PROTO_AUTO,
        modelId: String = "",
    ): String {
        val norm = normalizeProtocol(explicitProtocol)
        if (norm == PROTO_ANTHROPIC) return PROTO_ANTHROPIC
        if (norm == PROTO_GEMINI) return PROTO_GEMINI
        if (norm == PROTO_OPENAI_RESPONSES || norm == PROTO_AUTO_RESPONSES) return PROTO_OPENAI_RESPONSES
        if (norm == PROTO_OPENAI || norm == PROTO_AUTO_CHAT) return PROTO_OPENAI

        val cleanUrl = normalizeGatewayBaseUrl(baseUrl)
        val uri = runCatching { URI(cleanUrl) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val path = uri?.path.orEmpty().trimEnd('/').lowercase(Locale.ROOT)

        if (host == "api.anthropic.com" || host.endsWith(".anthropic.com") ||
            "anthropic" in path.split('/') || path.contains("/antigravity/") ||
            ((host == "ark.cn-beijing.volces.com" || (host.startsWith("ark.") && host.endsWith(".volces.com"))) &&
                (path == "/api/coding" || path == "/api/coding/v1"))
        ) {
            return PROTO_ANTHROPIC
        }
        if ((host == "generativelanguage.googleapis.com" ||
                ((path == "/v1beta" || path.endsWith("/v1beta")) &&
                    modelId.trim().lowercase(Locale.ROOT).contains("gemini"))) &&
            !path.endsWith("/openai") && !path.contains("/openai/")
        ) {
            return PROTO_GEMINI
        }
        if (norm == PROTO_SUB2API) {
            val m = modelId.trim().lowercase(Locale.ROOT)
            // Preserve the Codex request, tool schemas and per-turn effort on Sub2.
            // Explicit Chat and New API routes were already resolved above.
            if (m.contains("codex") || isAstraReasoningModel(m)) return PROTO_OPENAI_RESPONSES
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
            return parseProviderJson(obj)
        }

        // Format 2: Deep link `ccswitch://v1/import?...` or `solnext://v1/import?...`
        val prefix = raw.substringBefore('?').trimEnd('/').lowercase(Locale.ROOT)
        if (prefix != "ccswitch://v1/import" && prefix != "solnext://v1/import") return null
        val query = raw.substringAfter('?', "").substringBefore('#')
        if (query.isBlank()) return null

        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decodeUrlParam(pair.substring(0, eq)).lowercase(Locale.ROOT)
            val v = decodeUrlParam(pair.substring(eq + 1)).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                params[k] = if (k in endpointListKeys || k == "endpoint") {
                    listOfNotNull(params[k], v).joinToString(",")
                } else v
            }
        }

        if (params["resource"]?.lowercase(Locale.ROOT)?.let { it != "provider" } == true) return null
        // CC Switch deep links use config/data/payload. Codex Go adds a portable
        // mobileConfig copy so unknown desktop fields can make a safe round trip.
        val packed = params["mobileconfig"] ?: params["config"] ?: params["data"] ?: params["payload"]
        if (!packed.isNullOrBlank()) {
            val decoded = runCatching {
                val b64 = packed.replace('-', '+').replace('_', '/').replace(' ', '+')
                val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
            }.getOrNull().orEmpty().trim()
            val appHint = params["app"] ?: params["apptype"] ?: params["app_type"]
            val config = when {
                decoded.startsWith("{") -> runCatching { lenientJson.parseToJsonElement(decoded) as? JsonObject }.getOrNull()
                params["configformat"].equals("toml", ignoreCase = true) && decoded.isNotEmpty() ->
                    JsonObject(mapOf("config" to JsonPrimitive(decoded)))
                else -> null
            }
            if (config != null) {
                parseProviderJson(config, appHint, allowModelOnly = params.keys.any { it in importUrlKeys })?.let { inner ->
                    fun outer(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                        params[key]?.takeIf(String::isNotBlank)
                    }
                    val outerEndpoint = importUrlKeys.firstNotNullOfOrNull { params[it] }
                    val outerUrls = outerEndpoint.orEmpty().split(',').map(String::trim).filter(String::isNotBlank)
                    if (outerEndpoint != null && outerUrls.isEmpty()) return null
                    val selectedBaseUrl = if (outerUrls.isEmpty()) inner.baseUrl
                        else normalizeImportEndpoint(outerUrls.first()) ?: return null
                    val keepOrigin = outerEndpoint == null || sameImportOrigin(inner.baseUrl, selectedBaseUrl)
                    val outerChatModel = outer("model", "modelid", "model_id", "defaultmodel", "default_model")
                    val outerClaudeTierFallback = outer("sonnetmodel", "opusmodel", "haikumodel")
                    return inner.copy(
                        displayName = outer("name") ?: inner.displayName,
                        apiKey = importKeyAliases.firstNotNullOfOrNull { params[it] }?.let(::literalImportValue)
                            ?: if (keepOrigin) inner.apiKey else "",
                        baseUrl = selectedBaseUrl,
                        modelId = outerChatModel?.trim()
                            ?: inner.modelId.ifBlank { outerClaudeTierFallback.orEmpty().trim() },
                        agentModel = outer("agentmodel", "agent_model", "subagentmodel", "subagent_model")
                            ?: inner.agentModel,
                        visionModel = outer("visionmodel", "vision_model") ?: inner.visionModel,
                        voiceModel = outer("voicemodel", "voice_model") ?: inner.voiceModel,
                        imageModel = outer("imagemodel", "image_model") ?: inner.imageModel,
                        videoModel = outer("videomodel", "video_model") ?: inner.videoModel,
                        protocol = endpointPreference(outerUrls.firstOrNull()) ?: explicitImportProtocol(params) ?: inner.protocol,
                        app = outer("app", "apptype", "app_type") ?: inner.app,
                        sourceId = outer("sourceid", "source_id") ?: inner.sourceId,
                        isCurrent = currentSelection(outer("iscurrent", "is_current")) ?: inner.isCurrent,
                        // Native settings can contain an independent credential in env/auth/config.
                        nativeProviderJson = if (keepOrigin) inner.nativeProviderJson else "",
                        endpoints = mergeAlternateEndpoints(
                            selectedBaseUrl,
                            (if (keepOrigin) inner.endpoints else emptyList()) + outerUrls.drop(1) +
                                listOfNotNull(params["endpoints"], params["custom_endpoints"], params["customendpoints"]),
                        ) ?: return null,
                    )
                }
            }
            if ("mobileconfig" in params || "config" in params) return null
        }

        return parseFromMap(params)
    }

    private val endpointListKeys = setOf("endpoints", "custom_endpoints", "customendpoints")
    private val importUrlKeys = listOf(
        "endpoint", "baseurl", "base_url", "apiurl", "api_url", "url", "anthropic_base_url",
        "openai_base_url", "openai_api_base", "google_gemini_base_url",
    )
    private val importKeyAliases = listOf(
        "apikey", "api_key", "key", "token", "anthropic_auth_token", "anthropic_api_key",
        "openai_api_key", "gemini_api_key", "google_api_key",
    )

    private fun literalImportValue(value: String): String = value.trim().takeUnless {
        it.startsWith('$') || it.startsWith("env:", ignoreCase = true) || it.startsWith('!') ||
            it.startsWith("{env:", ignoreCase = true) || it.startsWith("{file:", ignoreCase = true)
    }.orEmpty()

    private fun endpointValues(obj: JsonObject?): List<String> {
        fun endpoint(item: JsonElement): String? = when (item) {
            is JsonPrimitive -> item.takeIf { it.isString }?.contentOrNull
            is JsonObject -> listOf("url", "baseUrl", "baseURL", "base_url", "endpoint")
                .firstNotNullOfOrNull { (item[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            else -> null
        }
        return obj?.entries.orEmpty().filter { it.key.lowercase(Locale.ROOT) in endpointListKeys }.flatMap { (_, values) ->
            when (values) {
                is JsonArray -> values.mapNotNull(::endpoint)
                is JsonObject -> values.mapNotNull { (key, item) -> endpoint(item) ?: key.takeIf { "://" in it } }
                else -> listOfNotNull(endpoint(values))
            }
        }
    }

    /** Accept a desktop Provider, the app-specific settings carried by config=, or a flat profile. */
    private fun parseProviderJson(obj: JsonObject, appHint: String? = null, allowModelOnly: Boolean = false): ImportedProvider? {
        val fields = obj.entries.mapNotNull { (key, element) ->
            val value = (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            key.lowercase(Locale.ROOT) to value
        }.toMap(linkedMapOf())
        if (fields["resource"]?.equals("provider", ignoreCase = true) == false) return null
        val metadata = obj["meta"] as? JsonObject
        val providerType = (metadata?.get("providerType") ?: metadata?.get("provider_type")) as? JsonPrimitive
        if (providerType?.contentOrNull?.contains("oauth", ignoreCase = true) == true ||
            (fields["providertype"] ?: fields["provider_type"])?.contains("oauth", ignoreCase = true) == true) return null
        val app = fields["app"] ?: fields["apptype"] ?: fields["app_type"] ?: fields["appid"] ?: fields["app_id"] ?: appHint
        if (obj.containsKey("settingsConfig") || obj.containsKey("settings_config")) {
            return parseCcSwitchProviderObject(obj, app, allowModelOnly)
        }
        if (obj["env"] is JsonObject || obj["auth"] is JsonObject || obj["options"] is JsonObject ||
            obj["provider"] is JsonObject || obj["gateway"] is JsonObject || obj["config"] is JsonObject ||
            (obj["config"] as? JsonPrimitive)?.isString == true
        ) {
            val record = JsonObject(mapOf("settingsConfig" to obj) +
                obj.filterKeys { it in setOf("id", "name", "meta", "isCurrent", "is_current", "apiFormat", "protocol") } +
                (app?.let { mapOf("appType" to JsonPrimitive(it)) } ?: emptyMap()))
            return parseCcSwitchProviderObject(record, app, allowModelOnly)
        }
        if (app != null) fields["app"] = app
        fields["sourceid"] = fields["sourceid"] ?: fields["source_id"] ?: fields["id"].orEmpty()
        fields["protocol"] = explicitImportProtocol(fields)
            ?: firstRecognizedImportProtocol(
                (metadata?.get("apiFormat") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (metadata?.get("api_format") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                fields["api"].orEmpty(), fields["api_mode"].orEmpty(), fields["wire_api"].orEmpty(), fields["npm"].orEmpty(),
            )
        fields["endpoints"] = (endpointValues(obj) + endpointValues(metadata)).joinToString(",")
        return parseFromMap(fields, allowModelOnly)
    }

    private fun sameImportOrigin(original: String, replacement: String): Boolean {
        val source = original.toHttpUrlOrNull() ?: return false
        val target = replacement.toHttpUrlOrNull() ?: return false
        return source.scheme == target.scheme && source.host == target.host && source.port == target.port &&
            source.username.isEmpty() && source.password.isEmpty() && target.username.isEmpty() && target.password.isEmpty()
    }

    private fun currentSelection(raw: String?): Boolean? {
        val value = raw?.trim() ?: return null
        return value.lowercase(Locale.ROOT).toBooleanStrictOrNull() ?: value.toLongOrNull()?.let { it != 0L }
    }

    // Read only literal strings in the selected provider table and known model fields.
    // Never pair an API key from one TOML table with a different table's URL.
    private fun selectedTomlFields(text: String, grok: Boolean): Map<String, String>? {
        if (text.isBlank()) return emptyMap()
        val header = Regex("""^\[([^\[\]]+)]\s*(?:#.*)?$""")
        val assignment = Regex("""^([A-Za-z0-9_-]+)\s*=\s*(?:"([^"\\]*)"|'([^']*)')\s*(?:#.*)?$""")
        val top = mutableMapOf<String, String>()
        val agents = mutableMapOf<String, String>()
        val models = mutableMapOf<String, String>()
        val providers = linkedMapOf<String, MutableMap<String, String>>()
        val prefix = if (grok) "model." else "model_providers."
        var section: MutableMap<String, String>? = top
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (line.contains("\"\"\"") || line.contains("'''")) return null
            if (line.startsWith('[')) {
                section = null
                val name = header.matchEntire(line)?.groupValues?.get(1)?.trim().orEmpty()
                section = when {
                    name == "agents" -> agents
                    name == "models" -> models
                    name.startsWith(prefix) -> {
                        val id = name.removePrefix(prefix).trim()
                        val key = when {
                            id.startsWith('"') && id.endsWith('"') -> id.removeSurrounding("\"")
                            id.startsWith('\'') && id.endsWith('\'') -> id.removeSurrounding("'")
                            '.' !in id -> id
                            else -> continue
                        }
                        if (key.isEmpty() || key in providers) return null
                        mutableMapOf<String, String>().also { providers[key] = it }
                    }
                    else -> null
                }
                continue
            }
            val values = section ?: continue
            val match = assignment.matchEntire(line) ?: continue
            val key = match.groupValues[1]
            if (key in values) return null
            values[key] = (match.groups[2]?.value ?: match.groupValues[3]).trim()
        }
        val selected = if (grok) models["default"] else top["model_provider"]
        val route = when {
            providers.isEmpty() -> top
            !selected.isNullOrBlank() -> providers[selected] ?: return null
            else -> providers.values.singleOrNull() ?: return null
        }
        return buildMap {
            for (key in listOf("base_url", "wire_api", "experimental_bearer_token", "api_key")) {
                route[key]?.let { put(key, it) }
            }
            (if (grok) route["model"] else top["model"])?.let { put("model", it) }
            (agents["default_subagent_model"] ?: top["default_subagent_model"])?.let { put("default_subagent_model", it) }
        }
    }

    /** Reads the portable fields from one CC Switch Provider record without importing its app database. */
    private fun parseCcSwitchProviderObject(provider: JsonObject, app: String?, allowModelOnly: Boolean): ImportedProvider? {
        val settings = (provider["settingsConfig"] ?: provider["settings_config"]) as? JsonObject ?: return null
        val env = settings["env"] as? JsonObject
        val auth = settings["auth"] as? JsonObject
        val options = settings["options"] as? JsonObject
        val nestedProvider = settings["provider"] as? JsonObject
        val gateway = settings["gateway"] as? JsonObject
        val configModel = (settings["config"] as? JsonObject)?.get("model") as? JsonObject
        val metadata = provider["meta"] as? JsonObject
        fun value(obj: JsonObject?, vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
            (obj?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        }.orEmpty()
        fun firstValue(vararg values: String): String = values.firstOrNull(String::isNotBlank).orEmpty()
        fun firstConfiguredModel(): String {
            val models = settings["models"] ?: gateway?.get("models")
            val fromArray = (models as? JsonArray)?.firstNotNullOfOrNull { item ->
                if (item is JsonPrimitive && item.isString) return@firstNotNullOfOrNull item.content.trim().takeIf(String::isNotBlank)
                val obj = item as? JsonObject ?: return@firstNotNullOfOrNull null
                value(obj, "id", "model", "modelId", "model_id").takeIf(String::isNotBlank)
            }
            val fromObject = (models as? JsonObject)?.entries?.firstNotNullOfOrNull { (id, item) ->
                val obj = item as? JsonObject
                value(obj, "model", "modelId", "model_id").ifBlank { id }
            }
            return firstValue(fromArray.orEmpty(), fromObject.orEmpty())
        }

        val providerType = value(metadata, "providerType", "provider_type").lowercase(Locale.ROOT)
        // Official login owns its refresh tokens. Do not retain an auth.json account in a BYOK profile.
        if (auth?.containsKey("tokens") == true || value(auth, "auth_mode").equals("chatgpt", true) ||
            value(settings, "providerType", "provider_type").contains("oauth", true)) return null

        val toml = selectedTomlFields(value(settings, "config"), app.equals("grokbuild", ignoreCase = true))
            ?: return null
        fun tomlString(key: String): String = toml[key].orEmpty()

        val importedKey = value(settings, "apiKey", "api_key", "token")
            .ifBlank { value(options, "apiKey", "api_key", "token") }
            .ifBlank { value(nestedProvider, "apiKey", "api_key", "token", "bearerToken") }
            .ifBlank {
                value(env, "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GEMINI_API_KEY", "GOOGLE_API_KEY")
            }.ifBlank { value(auth, "OPENAI_API_KEY", "apiKey", "api_key") }
            .ifBlank { value(settings, "OPENAI_API_KEY", "GEMINI_API_KEY", "GOOGLE_API_KEY") }
            .ifBlank { tomlString("experimental_bearer_token").ifBlank { tomlString("api_key") } }
            .let(::literalImportValue)
        val params = linkedMapOf(
            "name" to value(provider, "name"),
            "app" to app.orEmpty(),
            "provider" to value(provider, "kind", "type", "provider")
                .ifBlank { providerType },
            "baseurl" to value(settings, "baseUrl", "baseURL", "base_url", "url", "endpoint", "GOOGLE_GEMINI_BASE_URL")
                .ifBlank { value(options, "baseUrl", "baseURL", "base_url", "url") }
                .ifBlank { value(nestedProvider, "baseUrl", "baseURL", "base_url", "url") }
                .ifBlank {
                    value(env, "ANTHROPIC_BASE_URL", "OPENAI_BASE_URL", "OPENAI_API_BASE", "GOOGLE_GEMINI_BASE_URL")
                }.ifBlank { tomlString("base_url") },
            "apikey" to importedKey,
            "model" to value(settings, "model", "modelId", "model_id", "defaultModel", "default_model")
                .ifBlank {
                    firstValue(
                        value(configModel, "name"),
                        value(env, "ANTHROPIC_MODEL", "OPENAI_MODEL", "GEMINI_MODEL", "GOOGLE_GEMINI_MODEL"),
                        value(settings, "GEMINI_MODEL", "GOOGLE_GEMINI_MODEL"),
                        value(gateway, "defaultModel", "default_model"),
                        value(nestedProvider, "model", "modelId", "model_id"),
                        value(options, "model", "modelId", "model_id"),
                        // CC Switch Claude routes are tiered. Sonnet is the stable general chat default.
                        value(settings, "sonnetModel", "sonnet_model"),
                        value(env, "ANTHROPIC_DEFAULT_SONNET_MODEL"),
                        value(settings, "opusModel", "opus_model"),
                        value(env, "ANTHROPIC_DEFAULT_OPUS_MODEL"),
                        value(settings, "haikuModel", "haiku_model"),
                        value(env, "ANTHROPIC_DEFAULT_HAIKU_MODEL"),
                        firstConfiguredModel(),
                    )
                }.ifBlank { tomlString("model") },
            "protocol" to firstRecognizedImportProtocol(
                value(provider, "apiFormat", "api_format"),
                value(provider, "protocol"),
                value(metadata, "apiFormat", "api_format"),
                value(settings, "apiFormat", "api_format"),
                value(settings, "protocol"),
                value(settings, "wire_api", "wireApi"),
                value(settings, "api"),
                value(settings, "api_mode"),
                value(settings, "npm"),
                value(settings, "kind"),
                value(options, "apiFormat", "api_format"),
                value(options, "protocol"),
                value(gateway, "apiFormat", "api_format"),
                value(nestedProvider, "protocol"),
                value(nestedProvider, "apiFormat", "api_format"),
                value(nestedProvider, "type"),
            ).orEmpty()
                .ifBlank {
                    when (tomlString("wire_api").lowercase(Locale.ROOT)) {
                        "responses" -> PROTO_OPENAI_RESPONSES
                        "chat", "chat_completions" -> PROTO_OPENAI
                        else -> ""
                    }
                },
        )
        val parsed = parseFromMap(params, allowModelOnly) ?: return null

        fun setting(vararg keys: String): String = firstValue(
            value(settings, *keys),
            value(options, *keys),
            value(nestedProvider, *keys),
            value(env, *keys),
            value(auth, *keys),
        )

        val customEndpoints = endpointValues(provider) + endpointValues(settings) + endpointValues(metadata)

        return parsed.copy(
            agentModel = literalImportValue(setting(
                "agentModel", "agent_model", "subagentModel", "subagent_model", "CLAUDE_CODE_SUBAGENT_MODEL",
                "OPENAI_AGENT_MODEL", "CODEX_AGENT_MODEL",
            ).ifBlank { tomlString("default_subagent_model") }),
            visionModel = literalImportValue(setting("visionModel", "vision_model", "VISION_MODEL", "OPENAI_VISION_MODEL")),
            voiceModel = literalImportValue(setting("voiceModel", "voice_model", "VOICE_MODEL", "OPENAI_VOICE_MODEL")),
            imageModel = literalImportValue(setting("imageModel", "image_model", "IMAGE_MODEL", "OPENAI_IMAGE_MODEL")),
            videoModel = literalImportValue(setting("videoModel", "video_model", "VIDEO_MODEL", "OPENAI_VIDEO_MODEL")),
            app = params["app"].orEmpty(),
            nativeProviderJson = provider.toString(),
            sourceId = value(provider, "id"),
            isCurrent = currentSelection(value(provider, "isCurrent", "is_current")) ?: false,
            endpoints = mergeAlternateEndpoints(parsed.baseUrl, parsed.endpoints + customEndpoints) ?: return null,
        )
    }

    // A recognized outer override wins over a packed profile. An unknown spelling
    // must not turn an explicit inner choice into an inferred gateway protocol.
    private fun explicitImportProtocol(params: Map<String, String>): String? {
        for (field in listOf("apiformat", "api_format", "protocol")) {
            val value = params[field]?.trim() ?: continue
            val normalized = normalizeProtocol(value)
            if (normalized != PROTO_AUTO || value.equals(PROTO_AUTO, ignoreCase = true)) return normalized
        }
        return null
    }

    private fun parseFromMap(params: Map<String, String>, allowModelOnly: Boolean = false): ImportedProvider? {
        // The mobile route has one origin. Never fan a provider key out to all
        // endpoints from a CC Switch link. Show the first URL for confirmation.
        val rawUrl = importUrlKeys.firstNotNullOfOrNull { params[it]?.takeIf(String::isNotBlank) }.orEmpty()
        val apiKey = literalImportValue(importKeyAliases.firstNotNullOfOrNull { params[it]?.takeIf(String::isNotBlank) }.orEmpty())

        val endpointParts = rawUrl.split(',').map(String::trim).filter(String::isNotBlank)
        val cleanUrl = if (rawUrl.isBlank()) "" else endpointParts.firstOrNull()?.let(::normalizeImportEndpoint) ?: return null
        val modelId = params["model"]
            ?: params["modelid"]
            ?: params["model_id"]
            ?: params["defaultmodel"]
            ?: params["default_model"]
            ?: params["anthropic_model"]
            ?: params["openai_model"]
            ?: params["gemini_model"]
            ?: params["google_gemini_model"]
            ?: params["sonnetmodel"]
            ?: params["sonnet_model"]
            ?: params["anthropic_default_sonnet_model"]
            ?: params["opusmodel"]
            ?: params["opus_model"]
            ?: params["anthropic_default_opus_model"]
            ?: params["haikumodel"]
            ?: params["haiku_model"]
            ?: params["anthropic_default_haiku_model"]
            ?: ""
        if (cleanUrl.isBlank() && apiKey.isBlank() && !(allowModelOnly && modelId.isNotBlank())) return null
        val rawType = listOf("type", "app", "apptype", "app_type", "provider", "protocol")
            .firstNotNullOfOrNull { params[it]?.takeIf(String::isNotBlank) }.orEmpty().lowercase(Locale.ROOT)
        val protocol = explicitImportProtocol(params) ?: when {
            rawType.contains("sub2", ignoreCase = true) || cleanUrl.contains("sub2", ignoreCase = true) -> PROTO_SUB2API
            rawType.contains("newapi", ignoreCase = true) || rawType.contains("new-api", ignoreCase = true) ||
                rawType.contains("oneapi", ignoreCase = true) -> PROTO_NEWAPI
            rawType.contains("claude", ignoreCase = true) || rawType.contains("anthropic", ignoreCase = true) -> PROTO_ANTHROPIC
            rawType == "agy" || rawType.contains("gemini") || rawType.contains("google") -> PROTO_GEMINI
            rawType == "grokbuild" || rawType.contains("codex") || rawType.contains("response") -> PROTO_OPENAI_RESPONSES
            rawType in setOf("opencode", "openclaw", "hermes", "pi", "dsh", "mcode", "kimi", "omp", "copilot", "workbuddy", "zcode") -> PROTO_OPENAI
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
            modelId = literalImportValue(modelId),
            protocol = endpointPreference(endpointParts.firstOrNull()) ?: protocol,
            agentModel = params["agentmodel"] ?: params["agent_model"] ?: params["subagentmodel"] ?: params["subagent_model"] ?: "",
            visionModel = params["visionmodel"] ?: params["vision_model"] ?: "",
            voiceModel = params["voicemodel"] ?: params["voice_model"] ?: "",
            imageModel = params["imagemodel"] ?: params["image_model"] ?: "",
            videoModel = params["videomodel"] ?: params["video_model"] ?: "",
            app = params["app"] ?: params["apptype"] ?: params["app_type"] ?: "",
            nativeProviderJson = params["nativeproviderjson"] ?: params["native_provider_json"] ?: "",
            sourceId = params["sourceid"] ?: params["source_id"] ?: "",
            isCurrent = currentSelection(params["iscurrent"] ?: params["is_current"]) ?: false,
            endpoints = mergeAlternateEndpoints(
                cleanUrl,
                endpointParts.drop(1) + listOfNotNull(
                    params["endpoints"], params["custom_endpoints"], params["customendpoints"],
                ),
            ) ?: return null,
        )
    }

    // Validate before adding an https:// prefix. Otherwise an unsupported scheme can become a hostname.
    // Preserve just the terminal method before we strip it from a pasted address.
    // Other import metadata must round-trip untouched through the CC Switch parser.
    private fun endpointPreference(raw: String?): String? {
        if (raw == null) return null
        val value = literalImportValue(raw).substringBefore('?').trimEnd('/')
        val path = "/" + value.substringAfter("://").substringAfter('/', "").lowercase(Locale.ROOT)
        return when {
            path.endsWith("/chat/completions") -> PROTO_AUTO_CHAT
            path.endsWith("/responses") -> PROTO_AUTO_RESPONSES
            path.endsWith("/messages") -> PROTO_ANTHROPIC
            geminiMethod.containsMatchIn(path) -> PROTO_GEMINI
            else -> null
        }
    }

    private fun normalizeImportEndpoint(raw: String): String? {
        val value = literalImportValue(raw)
        if (value.isEmpty() || value.length > 4096 || value.any { it.isWhitespace() || it.isISOControl() } ||
            '#' in value || '\\' in value || value.startsWith('/') ||
            ("://" in value && !value.startsWith("https://", true) && !value.startsWith("http://", true))
        ) return null
        val normalized = normalizeGatewayBaseUrl(value)
        val url = normalized.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return normalized
    }

    private fun mergeAlternateEndpoints(primary: String, candidates: Iterable<String>): List<String>? {
        val seen = mutableSetOf(primary.toHttpUrlOrNull())
        val result = mutableListOf<String>()
        for (entry in candidates) {
            for (part in entry.split(',')) {
                if (part.isBlank()) continue
                val url = normalizeImportEndpoint(part) ?: return null
                if (seen.add(url.toHttpUrlOrNull())) result += url
            }
        }
        return result
    }

    private fun firstRecognizedImportProtocol(vararg values: String): String =
        values.firstNotNullOfOrNull(::recognizedImportProtocol).orEmpty()

    private fun decodeUrlParam(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    fun sanitizeHeaderValue(raw: String): String =
        raw.filter { ch -> ch == '\t' || ch in '\u0020'..'\u007E' }.trim()

    private const val MAX_STUDIO_PAGES = 6

    internal fun catalogRequest(httpUrl: HttpUrl, cleanKey: String, protocol: String): Request {
        val wire = resolveWireProtocol(httpUrl.toString().removeSuffix("/models"), protocol)
        val apiVersion = if (httpUrl.isStudioOrigin()) when (httpUrl.encodedPath) {
            "/v1/models", "/v1/openai/models" -> "v1"
            "/openai/models", "/v1beta/models", "/v1beta/openai/models" -> "v1beta"
            else -> null
        } else null
        // Users can change the protocol on an existing Google card. Use the matching
        // path and authentication together, without rewriting any custom gateway.
        val endpoint = when {
            apiVersion == null -> httpUrl
            wire == PROTO_GEMINI -> httpUrl.newBuilder().encodedPath("/$apiVersion/models")
                .setQueryParameter("pageSize", "1000").build()
            wire == PROTO_OPENAI -> httpUrl.newBuilder().encodedPath("/v1beta/openai/models").build()
            else -> httpUrl
        }
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .get()
            .header("Accept", "application/json")
        if (cleanKey.isNotEmpty()) {
            val reqHost = httpUrl.host.lowercase(Locale.ROOT)
            val isAnthropicOfficial = reqHost == "api.anthropic.com" || reqHost.endsWith(".anthropic.com")
            if (wire == PROTO_GEMINI) {
                reqBuilder.header("x-goog-api-key", cleanKey)
            } else if (isAnthropicOfficial) {
                reqBuilder.header("x-api-key", cleanKey)
                reqBuilder.header("anthropic-version", "2023-06-01")
            } else {
                reqBuilder.header("Authorization", "Bearer $cleanKey")
                if (reqHost != "api.openai.com" && reqHost != "generativelanguage.googleapis.com" &&
                    normalizeProtocol(protocol) in setOf(PROTO_ANTHROPIC, PROTO_SUB2API, PROTO_AUTO)
                ) {
                    reqBuilder.header("x-api-key", cleanKey)
                    reqBuilder.header("anthropic-version", "2023-06-01")
                }
            }
        }
        return reqBuilder.build()
    }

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
        if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty() || httpUrl.fragment != null) {
            return ModelsFetchResult(false, message = "请检查 API Base URL，不要包含账号信息或片段")
        }
        val cleanKey = sanitizeHeaderValue(apiKey)
        val t0 = System.nanoTime()
        return runCatching {
            val client = SolSharedHttp.newBuilder()
                // Vendor-specific key headers must never be forwarded to a redirect target.
                .followRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .build()
            val request = catalogRequest(httpUrl, cleanKey, protocol)
            readCatalog(request, cleanBase, t0) { client.newCall(it).execute() }
        }.getOrElse { err ->
            val safe = SolMeshClient.sanitizeErrorText(err.message.orEmpty(), listOf(apiKey.trim(), cleanKey))
                .ifBlank { err.javaClass.simpleName }
                .take(80)
            ModelsFetchResult(false, message = "拉取模型列表异常：$safe")
        }
    }

    /** Only native Google ListModels has an opaque nextPageToken. Always start
     * from the original URL. An incomplete snapshot must never replace a saved one. */
    internal fun readCatalog(
        first: Request, cleanBase: String, t0: Long = System.nanoTime(), execute: (Request) -> Response,
    ): ModelsFetchResult {
        fun elapsed() = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        fun incomplete() = ModelsFetchResult(false, latencyMs = elapsed(),
            message = "Google AI Studio 模型目录分页不完整，已保留原有模型。")
        val paginated = first.url.isStudioOrigin() && first.url.encodedPath in setOf("/v1beta/models", "/v1/models")
        val tokens = mutableSetOf<String>()
        val pages = mutableListOf<JsonElement>()
        var request = first
        var body: String
        while (true) {
            body = execute(request).use { resp ->
                if (!resp.isSuccessful) {
                    val ms = elapsed()
                    return ModelsFetchResult(false, latencyMs = ms,
                        message = "拉取模型列表失败 (HTTP ${resp.code} · ${ms} ms)")
                }
                resp.body?.string().orEmpty()
            }
            if (!paginated) break
            val root = runCatching { lenientJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
            if (root == null) {
                if (tokens.isNotEmpty()) return incomplete()
                break
            }
            val next = root["nextPageToken"]
            val token = (next as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (next != null && token == null) return incomplete()
            if (tokens.isEmpty() && token.isNullOrEmpty()) break
            val models = root["models"] as? JsonArray ?: return incomplete()
            pages.addAll(models)
            if (token.isNullOrEmpty()) {
                body = JsonArray(pages).toString()
                break
            }
            if (tokens.size >= MAX_STUDIO_PAGES - 1 || token.length > 4096 || !tokens.add(token)) return incomplete()
            request = first.newBuilder()
                .url(first.url.newBuilder().setQueryParameter("pageToken", token).build()).build()
        }
        val returned = parseModelsResponse(body, cleanBase)
        val models = filterAllowedModels(returned, cleanBase)
        val ids = models.toHashSet()
        val metadata = parseModelMetadataResponse(body, cleanBase).filter { it.id in ids }
        val ms = elapsed()
        if (models.isEmpty()) return ModelsFetchResult(false, latencyMs = ms, catalogReceived = returned.isNotEmpty(),
            message = "接口已连通 (${ms} ms)，但未返回可用模型列表")
        return ModelsFetchResult(true, models, ms, "✓ 已拉取 ${models.size} 个可用模型 · ${ms} ms", metadata)
    }

    private fun catalogEntryId(entry: JsonElement, baseUrl: String): String? {
        fun id(field: JsonElement?) = (field as? JsonPrimitive)?.contentOrNull
            ?.let { catalogId(it, baseUrl) }?.takeIf(String::isNotBlank)
        return if (entry is JsonObject) id(entry["id"]) ?: id(entry["slug"]) ?: id(entry["name"]) else id(entry)
    }

    /** Parses OpenAI / New API / Sub2API / Anthropic / Ollama `/models` JSON payloads cleanly. */
    fun parseModelsResponse(rawJson: String, baseUrl: String = ""): List<String> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching {
            val root = lenientJson.parseToJsonElement(rawJson)
            val arr: JsonArray? = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray)
                else -> null
            }
            if (arr == null) return@runCatching emptyList()
            arr.mapNotNull { catalogEntryId(it, baseUrl) }.distinct().sortedWith(
                compareByDescending<String> {
                    val m = it.lowercase(Locale.ROOT)
                    when {
                        m.contains("claude-sonnet-4") || m.contains("claude-opus-4") -> 5
                        m.contains("gpt-5") || (m.contains("deepseek-") && deepSeekFlashLeaf(m) != null) -> 4
                        m.contains("gemini-2.5") || m.contains("gpt-4o") -> 3
                        m.contains("deepseek") || m.contains("claude") || m.contains("qwen") -> 2
                        else -> 1
                    }
                }.thenBy { it.lowercase(Locale.ROOT) },
            )
        }.getOrDefault(emptyList())
    }

    private val endpointFields = listOf("supported_endpoints", "supported_endpoint_types", "supported_apis",
        "supported_protocols", "endpoints", "supportedEndpoints", "supportedEndpointTypes", "supportedApis",
        "supportedProtocols")
    private val operationFlags = mapOf(
        "supports_responses" to PROTO_OPENAI_RESPONSES, "supportsResponses" to PROTO_OPENAI_RESPONSES,
        "supports_responses_api" to PROTO_OPENAI_RESPONSES, "supportsResponsesApi" to PROTO_OPENAI_RESPONSES,
        "supports_chat_completions" to PROTO_OPENAI, "supportsChatCompletions" to PROTO_OPENAI,
    )
    private val methodFields = listOf("method", "http_method", "httpMethod")
    private val descriptorFields = listOf("path", "endpoint", "type", "protocol")

    private fun JsonObject.isOperationMap(): Boolean =
        "url" !in this && "base_url" !in this && "baseUrl" !in this &&
            this["enabled"]?.let { it == JsonPrimitive(true) } != false &&
            this["supported"]?.let { it == JsonPrimitive(true) } != false &&
            methodFields.none { it in this } && descriptorFields.none { it in this }

    /** Read operation names only. Never substitute a catalog-supplied URL for the configured gateway. */
    private fun catalogOperation(raw: String): String? {
        if (raw.length > 64) return null
        val text = raw.trim().lowercase(Locale.ROOT)
        val operation = if (text.startsWith("post /")) text.removePrefix("post ") else text
        return when (operation.removeSuffix("/").replace('_', '-')) {
            "messages.create", "anthropic-messages", "/v1/messages", "v1/messages", "/messages" -> "messages.create"
            "models.generatecontent", "generatecontent", "gemini-generate-content" -> "models.generateContent"
            "responses", "responses.create", "responses-api", "openai-responses", "openai-response",
            "openai-responses-api", "/responses", "v1/responses", "/v1/responses" -> PROTO_OPENAI_RESPONSES
            "chat-completions", "chat.completions", "chat.completions.create", "chat completions",
            "openai-chat-completions", "chat/completions", "/chat/completions", "v1/chat/completions",
            "/v1/chat/completions" -> PROTO_OPENAI
            else -> null
        }
    }

    private fun advertisedWire(item: JsonObject): String? {
        var responses: Boolean? = null
        var chat: Boolean? = null
        var messages: Boolean? = null
        var generateContent: Boolean? = null
        // A negative flag invalidates a conflicting advertisement, but never proves the other wire.
        fun observe(wire: String?, enabled: Boolean) {
            when (wire) {
                PROTO_OPENAI_RESPONSES -> responses = enabled && responses != false
                PROTO_OPENAI -> chat = enabled && chat != false
                "messages.create" -> messages = enabled && messages != false
                "models.generateContent" -> generateContent = enabled && generateContent != false
            }
        }
        fun descriptor(row: JsonObject, keyedWire: String? = null) {
            if ("url" in row || "base_url" in row || "baseUrl" in row) return
            for (key in methodFields) {
                val method = row[key] ?: continue
                if (method !is JsonPrimitive || !method.content.equals("POST", ignoreCase = true)) return
            }
            var wire = keyedWire
            for (key in descriptorFields) {
                val field = row[key] ?: continue
                val operation = (field as? JsonPrimitive)?.contentOrNull?.let(::catalogOperation)
                if (operation == null) {
                    if (key == "path" || key == "endpoint") return
                    continue
                }
                if (wire != null && wire != operation) return
                wire = operation
            }
            if (wire == null) return
            if (keyedWire != null && "enabled" !in row && "supported" !in row) return
            observe(wire, row["enabled"]?.let { it == JsonPrimitive(true) } != false &&
                row["supported"]?.let { it == JsonPrimitive(true) } != false)
        }
        fun capabilityMap(row: JsonObject) {
            for ((name, value) in row) {
                val wire = catalogOperation(name) ?: continue
                when (value) {
                    is JsonObject -> descriptor(value, wire)
                    is JsonPrimitive -> if (!value.isString) value.booleanOrNull?.let { observe(wire, it) }
                    else -> Unit
                }
            }
        }
        fun entry(value: JsonElement) {
            when (value) {
                is JsonPrimitive -> if (value.isString) observe(catalogOperation(value.content), true)
                is JsonObject -> if (value.isOperationMap()) capabilityMap(value) else descriptor(value)
                else -> Unit
            }
        }
        val capabilities = (item["capabilities"] as? JsonObject)?.takeIf { it.isOperationMap() }
        if (capabilities != null) capabilityMap(capabilities)
        for (row in listOfNotNull(item, capabilities)) {
            for ((field, wire) in operationFlags) {
                val flag = row[field] as? JsonPrimitive ?: continue
                if (!flag.isString) flag.booleanOrNull?.let { observe(wire, it) }
            }
            for (field in endpointFields) {
                val value = row[field] ?: continue
                if (value is JsonArray) value.forEach(::entry) else entry(value)
            }
        }
        return when {
            responses == true -> PROTO_OPENAI_RESPONSES
            chat == true -> PROTO_OPENAI
            messages == true && generateContent != true -> "messages.create"
            generateContent == true && messages != true -> "models.generateContent"
            else -> null
        }
    }

    /** Retains conservative capability facts from common OpenAI-compatible model catalogs. */
    fun parseModelMetadataResponse(rawJson: String, baseUrl: String = ""): List<ModelMetadata> {
        if (rawJson.isBlank()) return emptyList()
        val studio = baseUrl.toHttpUrlOrNull()?.isStudioOrigin() == true
        return runCatching {
            val root = lenientJson.parseToJsonElement(rawJson)
            val arr = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray)
                else -> null
            } ?: return@runCatching emptyList()
            arr.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = catalogEntryId(item, baseUrl) ?: return@mapNotNull null
                fun number(vararg paths: List<String>): Long? = paths.firstNotNullOfOrNull { path ->
                    var value: kotlinx.serialization.json.JsonElement? = item
                    for (key in path) value = (value as? JsonObject)?.get(key)
                    (value as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                }
                fun strings(value: kotlinx.serialization.json.JsonElement?): List<String> =
                    (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase(Locale.ROOT) }
                        ?.filter { it.matches(Regex("[a-z0-9_-]{1,32}")) }?.distinct().orEmpty()
                val modalityHint = listOf(
                    (item["architecture"] as? JsonObject)?.get("modality"),
                    item["modality"],
                    item["modalities"],
                ).firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull }
                fun modalities(hint: String?) = hint?.split('+', '/', ' ')
                    ?.map(String::trim)?.map { it.lowercase(Locale.ROOT) }
                    ?.filter { it in setOf("text", "image", "audio", "video", "file") }?.distinct().orEmpty()
                val inferredModalities = modalities(modalityHint?.substringBefore("->"))
                // A model that can read images does not necessarily generate them.
                val output = listOf(item["output_modalities"], item["outputModalities"],
                    (item["architecture"] as? JsonObject)?.get("output_modalities"))
                    .firstNotNullOfOrNull { strings(it).takeIf(List<String>::isNotEmpty) }
                    ?: modalities(modalityHint?.substringAfter("->", ""))
                val vision = listOf(
                    item["supports_vision"],
                    item["vision"],
                    (item["capabilities"] as? JsonObject)?.get("vision"),
                ).firstNotNullOfOrNull { (it as? JsonPrimitive)?.booleanOrNull }
                val explicitInput = listOf(item["input_modalities"], item["inputModalities"],
                    (item["architecture"] as? JsonObject)?.get("input_modalities"))
                    .firstNotNullOfOrNull { strings(it).takeIf(List<String>::isNotEmpty) }
                val input = explicitInput ?: run {
                    val inferred = (strings(item["modalities"]) + inferredModalities).distinct()
                    when (vision) {
                        true -> (inferred + "image").distinct()
                        false -> (inferred - "image").ifEmpty { listOf("text") }
                        null -> inferred
                    }
                }
                val params = strings(item["supported_parameters"]) + strings(item["supported_params"])
                val tools = listOf(item["supports_tools"], item["supports_function_calling"],
                    (item["capabilities"] as? JsonObject)?.get("tools"))
                    .firstNotNullOfOrNull { (it as? JsonPrimitive)?.booleanOrNull }
                    ?: true.takeIf { "tools" in params || "tool_choice" in params }
                val levelsRaw = (item["supported_reasoning_levels"] as? JsonArray)
                    ?: (item["reasoning_efforts"] as? JsonArray)
                    ?: (item["supported_reasoning_efforts"] as? JsonArray)
                    ?: (item["supportedReasoningEfforts"] as? JsonArray)
                val levels = levelsRaw?.mapNotNull { entry ->
                    val value = if (entry is JsonObject) {
                        ((entry["effort"] ?: entry["reasoningEffort"] ?: entry["reasoning_effort"]) as? JsonPrimitive)
                            ?.takeIf { it.isString }?.content
                    } else (entry as? JsonPrimitive)?.contentOrNull
                    value?.let(::validEffort)
                }?.distinct().orEmpty()
                val reasoning = (item["supports_reasoning"] as? JsonPrimitive)?.booleanOrNull ?: when {
                    levels.isNotEmpty() -> true
                    "reasoning" in params || "reasoning_effort" in params -> true
                    else -> null
                }
                val context = number(listOf("context_length"), listOf("context_window"), listOf("contextWindow"),
                    listOf("contextLength"), listOf("inputTokenLimit"))
                val maxOutput = number(listOf("max_output_tokens"), listOf("maxOutputTokens"),
                    listOf("outputTokenLimit"), listOf("top_provider", "max_completion_tokens"))
                val generateContent = if (studio) (item["supportedGenerationMethods"] as? JsonArray)?.any {
                    (it as? JsonPrimitive)?.contentOrNull.equals("generateContent", ignoreCase = true)
                } else null
                // A fast-looking model name, default or generic parameter is not a tier offer.
                val tiers = (item["service_tiers"] ?: item["serviceTiers"] ?: item["supported_service_tiers"]) as? JsonArray
                val priority = if (tiers != null) tiers.any { tier ->
                    tier == JsonPrimitive("priority") || tier is JsonObject && tier["id"] == JsonPrimitive("priority") &&
                        tier["available"] != JsonPrimitive(false) && tier["enabled"] != JsonPrimitive(false)
                } else (item["additional_speed_tiers"] as? JsonArray)?.contains(JsonPrimitive("fast")) == true
                val wire = advertisedWire(item)
                if (!priority && context == null && maxOutput == null && input.isEmpty() && reasoning == null && levels.isEmpty() &&
                    generateContent == null && output.isEmpty() && tools == null && wire == null) null
                else ModelMetadata(id, context, maxOutput, input, reasoning, if (reasoning == false) emptyList() else levels,
                    outputModalities = output, supportsGenerateContent = generateContent, supportsTools = tools,
                    advertisedWire = wire, supportsPriority = priority)
            }.distinctBy(ModelMetadata::id)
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
