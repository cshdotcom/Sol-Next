/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import ai.sol.next.core.net.SolUniversalModelAdapter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Universal Any-Model & Any-Thinking-Intensity Engine (`SolAnyModelMasterEngine`).
 *
 * Guarantees that NO MATTER WHICH model family (DeepSeek, Claude, GPT/o3/o4/Codex, Gemini,
 * Qwen, Kimi, GLM, Grok, Doubao/Ark, MiniMax, OpenRouter, Sub2API, New-API, local Ollama/vLLM/LM Studio)
 * and NO MATTER WHICH thinking intensity (`auto`, `off`/`none`, `low`, `medium`, `high`, `max`/`xhigh`)
 * the user chooses, execution reaches CLI-grade speed, intelligence, and rock-solid stability:
 *
 * 1. **Single Authoritative Vision & ModelFamily Registry**:
 *    - Normalizes vendor-prefixed and tag-suffixed model IDs (`deepseek-ai/DeepSeek-V3:free` -> `deepseek-v3`)
 *      so vision detection and wire thinking controls have zero false positives or false negatives.
 * 2. **Dual-Phase Smart Thinking Allocation & Strictly Gated Vendor Fields**:
 *    - Maps user thinking intensity cleanly to native parameters across all model families,
 *      strictly gating vendor-only fields (`enable_thinking`, `thinking`, `think`, `reasoning`)
 *      to exact host+model combinations so no model ever gets unsolicited HTTP 400s.
 * 3. **Universal Multi-Format Special-Token Tool Recovery + Cross-Model Alias Canonicalization**:
 *    - Parses DeepSeek native/DSML, Qwen3 XML, GLM `<arg_key>`, Kimi K2, Llama `<function=...>`,
 *      XML `<tool_call>`, fenced JSON / JSON arrays, NDJSON, and Pythonic/UI-TARS outputs.
 */
object SolAnyModelMasterEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val syntheticToolIdSeq = AtomicLong(1L)

    @Serializable
    enum class ModelFamily {
        DEEPSEEK,
        ANTHROPIC,
        OPENAI_REASONING, // o1, o3, o4, gpt-5
        OPENAI_RESPONSES, // gpt-5.3-codex, /v1/responses
        OPENAI_COMPAT,    // generic OpenAI-compatible relays / Sub2API / New-API
        OPENAI_STANDARD,  // standard non-reasoning OpenAI (gpt-4o, gpt-4.1, gpt-4.5, gpt-3.5)
        GEMINI,
        QWEN,
        KIMI,
        GLM,
        GROK,
        DOUBAO_ARK,       // Volcano Engine Ark / ByteDance Doubao
        MINIMAX,          // MiniMax M1 / M2 / abab
        OPENROUTER,       // OpenRouter routed vendor-prefixed models (openrouter.ai)
        OLLAMA_LOCAL,
        LLAMA_OPEN,
        GEMMA,
        MISTRAL_OPEN,
        UI_TARS_VLM,
    }

    /** Schema complexity tier tailored to model capability so small/local models achieve near-frontier tool reliability. */
    enum class ToolSchemaTier {
        FULL_FRONTIER,
        STANDARD_CORE,
        COMPACT_8_FLAT,
    }

    /**
     * Normalizes any provider-prefixed or quantized-tag model ID into its canonical bare lowercase ID:
     * e.g. `"Pro/deepseek-ai/DeepSeek-V3:free"` -> `"deepseek-v3"`, `"openai/o3-mini"` -> `"o3-mini"`.
     */
    fun normalizeBareModelId(model: String): String {
        val lower = model.trim().lowercase(Locale.ROOT)
        if (lower.startsWith("raccoon/sn-")) {
            ai.sol.next.core.net.SolProviderGateway.deepSeekFlashLeaf(lower)?.let { return it }
        }
        return lower.substringAfterLast('/').substringBefore(':')
    }

    /** Formats an exact 9-character alphanumeric tool_call_id (`sol000001`, etc.) accepted by Mistral/Anthropic/OpenAI/Gemini. */
    fun nextSyntheticToolCallId(): String {
        val raw = syntheticToolIdSeq.getAndIncrement() % 1_000_000L
        val safe = if (raw <= 0L) 1L else raw
        return String.format(Locale.US, "sol%06d", safe)
    }

    /** True for the recognized OpenAI reasoning series, including the mobile Astra catalog. */
    fun isOpenAiReasoningModel(bare: String): Boolean =
        bare == "o1" ||
            bare.startsWith("o1-") ||
            bare == "o3" ||
            bare.startsWith("o3-") ||
            bare == "o4" ||
            bare.startsWith("o4-") ||
            bare.startsWith("gpt-5") ||
            ai.sol.next.core.net.SolProviderGateway.isAstraReasoningModel(bare)

    /** True ONLY when host/port/protocol explicitly targets Ollama (`11434` or `ollama`), NEVER LM Studio (`1234`) or generic localhost proxies. */
    fun isOllamaEndpoint(baseUrl: String, protocol: String = ""): Boolean {
        val p = protocol.trim().lowercase(Locale.ROOT)
        if (p == "ollama") return true
        val u = baseUrl.trim().lowercase(Locale.ROOT)
        if (u.isEmpty()) return false
        val uri = runCatching { URI(u) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.ROOT)
        val port = uri?.port ?: -1
        return port == 11434 || host.contains("ollama") || u.contains(":11434")
    }

    /** True when Anthropic [model] supports extended thinking (`claude-3-7`, `claude-sonnet-4`, `claude-opus-4`, `claude-haiku-4-5`, `claude-4`). */
    fun supportsAnthropicExtendedThinking(model: String): Boolean {
        val bare = normalizeBareModelId(model)
        return bare.startsWith("claude-3-7") ||
            bare.startsWith("claude-3.7") ||
            bare.startsWith("claude-sonnet-4") ||
            bare.startsWith("claude-opus-4") ||
            bare.startsWith("claude-haiku-4-5") ||
            bare.startsWith("claude-haiku-4.5") ||
            bare.startsWith("claude-4")
    }

    /** Legacy Anthropic `max_tokens` ceiling (`4096` for Claude 3.0, `8192` for Claude 3.5, `0` = no legacy cap). */
    fun anthropicMaxTokensCapFor(model: String): Int {
        val bare = normalizeBareModelId(model)
        if (!bare.startsWith("claude-")) return 0
        if (bare.startsWith("claude-3-5") || bare.startsWith("claude-3.5")) return 8_192
        if (bare.startsWith("claude-3-") && !bare.startsWith("claude-3-7")) return 4_096
        if (bare.startsWith("claude-3.0") || bare.startsWith("claude-2")) return 4_096
        return 0
    }

    private val GLM_VISION_REGEX = Regex("""^glm-\d+(?:\.\d+)?v(?:\b|[-_]|$)""")

    /**
     * Authoritative vision-capable model classifier (single source of truth across `SolMeshClient`
     * and secondary multimodal engines). Zero false positives on text-only sibling models!
     */
    fun isKnownVisionModel(model: String, baseUrl: String = ""): Boolean {
        val full = model.trim().lowercase(Locale.ROOT)
        val bare = normalizeBareModelId(model)
        if (bare.isEmpty()) return false

        // Explicit text-only exceptions that share prefixes with vision families
        if (bare == "o1-mini" || bare.startsWith("o1-mini-") ||
            bare == "o1-preview" || bare.startsWith("o1-preview-") ||
            bare == "o3-mini" || bare.startsWith("o3-mini-")
        ) {
            return false
        }
        if (bare.startsWith("gemma-3") || bare.startsWith("gemma3")) {
            // Gemma 3 4B / 12B / 27B are multimodal; Gemma 3 1B / 270M are text-only.
            return !full.contains("1b") && !full.contains("270m")
        }

        return bare.startsWith("kimi-k2.5") ||
            bare.startsWith("kimi-vl") ||
            bare.startsWith("qvq") ||
            bare == "o1" || bare.startsWith("o1-") ||
            bare == "o3" || bare.startsWith("o3-") ||
            bare == "o4" || bare.startsWith("o4-") ||
            bare.startsWith("gpt-4o") ||
            bare.startsWith("chatgpt-4o") ||
            bare.startsWith("gpt-4.1") ||
            bare.startsWith("gpt-4.5") ||
            bare.startsWith("gpt-5") ||
            bare.startsWith("gpt-4-vision") ||
            bare.startsWith("gpt-4-turbo") ||
            bare.startsWith("claude-3") ||
            bare.startsWith("claude-4") ||
            bare.startsWith("claude-sonnet") ||
            bare.startsWith("claude-opus") ||
            bare.startsWith("claude-haiku") ||
            bare.startsWith("gemini") ||
            bare.startsWith("grok-2-vision") ||
            bare.startsWith("grok-4") ||
            bare.startsWith("llama-4") ||
            bare.startsWith("llama4") ||
            (bare.startsWith("llama") && bare.contains("vision")) ||
            bare.startsWith("pixtral") ||
            bare.startsWith("qwen-vl") ||
            bare.startsWith("qwen2-vl") ||
            bare.startsWith("qwen2.5-vl") ||
            bare.startsWith("qwen3-vl") ||
            bare.startsWith("qwen-omni") ||
            bare.startsWith("qwen2.5-omni") ||
            bare.startsWith("qwen3-omni") ||
            GLM_VISION_REGEX.containsMatchIn(bare) ||
            bare.startsWith("doubao-1-5-vision") ||
            bare.startsWith("doubao-1.5-vision") ||
            bare.startsWith("doubao-vision") ||
            bare.startsWith("doubao-seed-1-6") ||
            bare.startsWith("doubao-seed-1.6") ||
            bare.startsWith("step-1v") ||
            bare.startsWith("step-1o") ||
            bare.startsWith("step-2v") ||
            bare.startsWith("internvl") ||
            bare.startsWith("minicpm-v") ||
            bare.startsWith("llava") ||
            bare.startsWith("deepseek-vl") ||
            // DeepSeek Flash aliases share the same multimodal model family. Providers may expose
            // the public alias, a versioned ID, or a provider-prefixed/dated variant.
            bare.startsWith("deepseek-v4.1-flash") ||
            bare.startsWith("deepseek-v41-flash") ||
            bare.startsWith("deepseek-v4-1-flash") ||
            bare == "deepseek-flash" ||
            bare.startsWith("deepseek-flash-") ||
            bare.contains("ui-tars") ||
            bare.contains("uitars") ||
            bare.contains("-vl") ||
            bare.contains("vision") ||
            bare.contains("omni")
    }

    /**
     * Authoritative text-only model classifier (single source of truth across `SolMeshClient`
     * and secondary engines). Any model matched here MUST NOT receive base64 `image_url` blocks.
     */
    fun isKnownTextOnlyModel(model: String, baseUrl: String = ""): Boolean {
        val full = model.trim().lowercase(Locale.ROOT)
        val bare = normalizeBareModelId(model)
        if (bare.isEmpty()) return false
        if (isKnownVisionModel(model, baseUrl)) return false

        return bare == "deepseek-chat" ||
            bare == "deepseek-reasoner" ||
            bare.startsWith("deepseek-v2") ||
            bare.startsWith("deepseek-v3") ||
            bare.startsWith("deepseek-r1") ||
            bare.startsWith("doubao-1-5-pro") ||
            bare.startsWith("doubao-1.5-pro") ||
            bare.startsWith("doubao-pro") ||
            bare.startsWith("doubao-lite") ||
            bare.startsWith("doubao-1-5-lite") ||
            bare.startsWith("doubao-1.5-lite") ||
            bare.startsWith("doubao-1-5-thinking") ||
            bare.startsWith("doubao-1.5-thinking") ||
            bare.startsWith("grok-3") ||
            bare == "grok-2" || bare.startsWith("grok-2-") ||
            bare.startsWith("kimi-k2-0711") ||
            bare.startsWith("kimi-k2-turbo") ||
            bare.startsWith("kimi-k2-thinking") ||
            bare == "kimi-k2" ||
            bare.startsWith("moonshot-v1") ||
            bare.startsWith("glm-4-flash") ||
            bare.startsWith("glm-4-air") ||
            bare.startsWith("glm-4-plus") ||
            bare.startsWith("glm-4-long") ||
            bare == "glm-4" ||
            bare.startsWith("glm-4.5") ||
            bare.startsWith("glm-4.6") ||
            bare.startsWith("glm-4.7") ||
            bare.startsWith("glm-5") ||
            bare.startsWith("glm-z1") ||
            bare.startsWith("minimax-m1") ||
            bare.startsWith("minimax-m2") ||
            bare.startsWith("minimax-text") ||
            bare.startsWith("abab") ||
            bare.startsWith("qwen-plus") ||
            bare.startsWith("qwen-turbo") ||
            bare.startsWith("qwen-max") ||
            bare.startsWith("qwen-long") ||
            bare.startsWith("qwen2.5") ||
            bare.startsWith("qwen3") ||
            bare.startsWith("qwq") ||
            bare.startsWith("gpt-3.5") ||
            bare == "o1-mini" || bare.startsWith("o1-mini-") ||
            bare == "o1-preview" || bare.startsWith("o1-preview-") ||
            bare == "o3-mini" || bare.startsWith("o3-mini-") ||
            bare.startsWith("llama-3") ||
            bare.startsWith("llama3") ||
            bare.startsWith("llama-2") ||
            bare.startsWith("llama2") ||
            bare.startsWith("gemma-2") ||
            bare.startsWith("gemma2") ||
            ((bare.startsWith("gemma-3") || bare.startsWith("gemma3")) && (full.contains("1b") || full.contains("270m"))) ||
            bare.startsWith("mistral") ||
            bare.startsWith("mixtral") ||
            bare.startsWith("codestral") ||
            bare.startsWith("hunyuan-turbo") ||
            bare.startsWith("hunyuan-pro") ||
            bare.startsWith("hunyuan-lite") ||
            bare.startsWith("hunyuan-standard") ||
            bare.startsWith("spark-") ||
            bare.startsWith("nemotron") ||
            bare.startsWith("step-1-") ||
            bare.startsWith("ernie-") ||
            bare.startsWith("baichuan") ||
            bare.startsWith("yi-")
    }

    fun selectSchemaTier(baseUrl: String, model: String, protocol: String = ""): ToolSchemaTier {
        val family = detectFamily(baseUrl, model, protocol)
        val m = model.trim().lowercase(Locale.ROOT)
        val isSmallWeight = Regex("""\b(?:1\.5b|3b|4b|7b|8b|9b|12b|14b|mini|nano|tiny|distill|phi-3|phi-4|gemma)\b""").containsMatchIn(m)
        return when {
            family == ModelFamily.OLLAMA_LOCAL || family == ModelFamily.GEMMA || family == ModelFamily.UI_TARS_VLM -> ToolSchemaTier.COMPACT_8_FLAT
            (family == ModelFamily.LLAMA_OPEN || family == ModelFamily.MISTRAL_OPEN) && isSmallWeight -> ToolSchemaTier.COMPACT_8_FLAT
            isSmallWeight && !m.contains("gpt-5") && !m.contains("gemini") -> ToolSchemaTier.COMPACT_8_FLAT
            family == ModelFamily.DEEPSEEK || family == ModelFamily.ANTHROPIC || family == ModelFamily.OPENAI_REASONING ||
                family == ModelFamily.OPENAI_RESPONSES || family == ModelFamily.GEMINI -> ToolSchemaTier.FULL_FRONTIER
            else -> ToolSchemaTier.STANDARD_CORE
        }
    }

    @Serializable
    data class WireThinkingPlan(
        val family: ModelFamily,
        val openAiReasoningEffort: String?,      // null = omit field
        val anthropicThinkingBudget: Int?,       // null = omit thinking block
        val anthropicMinMaxTokens: Int,
        val allowTemperature: Boolean,
        val effectivePhase: String,              // "strategic" | "fast_continue" | "recovery" | "routed"
        val effectiveLevel: String = "low",      // "none" | "low" | "medium" | "high" | "max"
        val qwenEnableThinking: Boolean? = null,
        val ollamaThink: Boolean? = null,
        val vendorThinkingType: String? = null,  // "enabled" | "disabled" (DeepSeek / Kimi K2.5 / GLM-4.5+ / Doubao Ark)
        val responsesReasoningEffort: String? = null,
        val useMaxCompletionTokens: Boolean = false,
        val recommendedMaxTokens: Int = 4096,
        val recommendedTimeoutMs: Long = 75_000L,
        val recommendedTtftBreakerMs: Long = 3_500L,
    )

    @Serializable
    data class RecoveredAction(
        val name: String,
        val argumentsJson: String,
        val sourceFormat: String, // "xml_tag" | "ndjson" | "fenced_json" | "deepseek_token" | "dsml" | "qwen3_xml" | "glm_arg" | "kimi_k2" | "llama_fn" | ...
    )

    private val DEEPSEEK_TOKEN_CALL = Regex(
        """<[｜|]tool[▁_]call[▁_]begin[｜|]>\s*(?:function\s*)?<[｜|]tool[▁_]sep[｜|]>\s*([A-Za-z0-9_.:/-]+)\s*(?:```(?:json)?\s*)?([\s\S]*?)(?:\s*```)?\s*<[｜|]tool[▁_]call[▁_]end[｜|]>""",
        RegexOption.IGNORE_CASE,
    )
    private val DEEPSEEK_DSML_INVOKE = Regex(
        """<[｜|]DSML[｜|]invoke\s+name\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</[｜|]DSML[｜|]invoke>""",
        RegexOption.IGNORE_CASE,
    )
    private val DEEPSEEK_DSML_PARAM = Regex(
        """<[｜|]DSML[｜|]parameter\s+name\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</[｜|]DSML[｜|]parameter>""",
        RegexOption.IGNORE_CASE,
    )
    private val KIMI_K2_TOOL_CALL = Regex(
        """<[｜|]tool_call_begin[｜|]>\s*([A-Za-z0-9_.:/-]+)\s*<[｜|]tool_call_argument_begin[｜|]>\s*([\s\S]*?)\s*<[｜|]tool_call_end[｜|]>""",
        RegexOption.IGNORE_CASE,
    )
    private val FUNCTION_EQ_BLOCK = Regex(
        """<function\s*=\s*([A-Za-z0-9_.:/-]+)\s*>([\s\S]*?)</function>""",
        RegexOption.IGNORE_CASE,
    )
    private val QWEN3_PARAM_TAG = Regex(
        """<parameter\s*=\s*([A-Za-z0-9_.-]+)\s*>([\s\S]*?)</parameter>""",
        RegexOption.IGNORE_CASE,
    )
    private val GLM_ARG_PAIR = Regex(
        """<arg_key>\s*([\s\S]*?)\s*</arg_key>\s*<arg_value>([\s\S]*?)</arg_value>""",
        RegexOption.IGNORE_CASE,
    )
    private val GLM_STANDALONE_CALL = Regex(
        """(?m)(?:^|\n)\s*([A-Za-z_][A-Za-z0-9_.:-]*)\s*((?:<arg_key>[\s\S]*?</arg_value>\s*)+)""",
        RegexOption.IGNORE_CASE,
    )
    private val XML_TOOL_CALL = Regex(
        """<(?:tool_call|action|function_call)\b[^>]*>([\s\S]*?)</(?:tool_call|action|function_call)>""",
        RegexOption.IGNORE_CASE,
    )
    private val FENCED_JSON = Regex(
        """```(?:json|jsonl)?\s*([\s\S]*?)\s*```""",
        RegexOption.IGNORE_CASE,
    )

    fun detectFamily(baseUrl: String, model: String, protocol: String = ""): ModelFamily {
        val u = baseUrl.trim().lowercase(Locale.ROOT)
        val m = model.trim().lowercase(Locale.ROOT)
        val bare = normalizeBareModelId(model)
        val p = protocol.trim().lowercase(Locale.ROOT)
        val isOpenRouter = u.contains("openrouter.ai")
        return when {
            // Check local Ollama ONLY when host/port/protocol explicitly indicates Ollama (11434 or ollama),
            // NEVER classifying LM Studio (1234) or generic localhost/127.0.0.1 proxies as Ollama!
            isOllamaEndpoint(baseUrl, protocol) ->
                ModelFamily.OLLAMA_LOCAL
            // OpenRouter vendor-prefixed routed models ("deepseek/deepseek-chat", "qwen/qwen3-235b", etc.)
            isOpenRouter && m.contains("/") ->
                ModelFamily.OPENROUTER
            p == "anthropic" || u.contains("anthropic.com") || bare.startsWith("claude") ->
                ModelFamily.ANTHROPIC
            p == "gemini" || u.contains("generativelanguage.googleapis.com") || bare.startsWith("gemini") ->
                ModelFamily.GEMINI
            u.contains("deepseek.com") || bare.startsWith("deepseek") ->
                ModelFamily.DEEPSEEK
            p == "openai_responses" || p == "responses" || bare.contains("codex") ->
                ModelFamily.OPENAI_RESPONSES
            isOpenAiReasoningModel(bare) ->
                ModelFamily.OPENAI_REASONING
            u.contains("ark.cn-beijing.volces.com") || u.contains("volces.com") || bare.startsWith("doubao") ->
                ModelFamily.DOUBAO_ARK
            u.contains("minimaxi.com") || u.contains("minimax.chat") || bare.startsWith("minimax") || bare.startsWith("abab") ->
                ModelFamily.MINIMAX
            bare.startsWith("qwen") || bare.startsWith("qwq") || bare.startsWith("qvq") || u.contains("dashscope") ->
                ModelFamily.QWEN
            bare.startsWith("kimi") || bare.startsWith("moonshot") || u.contains("moonshot") ->
                ModelFamily.KIMI
            bare.startsWith("glm") || u.contains("bigmodel.cn") || u.contains("zhipu") ->
                ModelFamily.GLM
            bare.startsWith("grok") || u.contains("x.ai") ->
                ModelFamily.GROK
            bare.contains("ui-tars") || bare.contains("uitars") ->
                ModelFamily.UI_TARS_VLM
            bare.startsWith("gemma") ->
                ModelFamily.GEMMA
            bare.startsWith("llama") ->
                ModelFamily.LLAMA_OPEN
            bare.startsWith("mistral") || bare.startsWith("mixtral") || bare.startsWith("codestral") || bare.startsWith("pixtral") ->
                ModelFamily.MISTRAL_OPEN
            (u.contains("api.openai.com") || u.contains("openai.azure.com")) &&
                (bare.startsWith("gpt-4") || bare.startsWith("gpt-3.5") || bare.startsWith("chatgpt-")) ->
                ModelFamily.OPENAI_STANDARD
            else -> ModelFamily.OPENAI_COMPAT
        }
    }

    /** Dynamic CLI-grade timeout per call so high/max reasoning never gets prematurely cut off. */
    fun recommendedTimeoutMs(userThinkingIntensity: String): Long = when (userThinkingIntensity.trim().lowercase(Locale.ROOT)) {
        "none", "off", "0", "disabled", "minimal", "low", "fast" -> 65_000L
        "medium", "med", "balanced", "auto", "" -> 95_000L
        "high", "deep" -> 140_000L
        "max", "xhigh", "ultra" -> 180_000L
        else -> 95_000L
    }

    /**
     * Resolves exact, HTTP-400-safe wire parameters for ANY model family and ANY user-chosen
     * thinking intensity (`auto`, `none`/`off`, `low`, `medium`, `high`, `max`/`xhigh`).
     */
    fun resolveWireThinking(
        baseUrl: String,
        model: String,
        userThinkingIntensity: String,
        protocol: String = "",
        turnIndex: Int = 0,
        consecutiveFailures: Int = 0,
        isComplexSynthesis: Boolean = false,
        effortAlreadyRouted: Boolean = false,
    ): WireThinkingPlan {
        val family = detectFamily(baseUrl, model, protocol)
        val raw = userThinkingIntensity.trim().lowercase(Locale.ROOT)
        val u = baseUrl.trim().lowercase(Locale.ROOT)
        val bare = normalizeBareModelId(model)
        val isOpenRouter = u.contains("openrouter.ai")
        // The virtual-screen agent already adjusted this step for progress and failures.
        // Keep adaptive chat routing for auto, and always apply model-specific limits below.
        val routed = effortAlreadyRouted && raw.isNotEmpty() && raw != "auto"
        val phase = when {
            routed -> "routed"
            consecutiveFailures >= 1 || isComplexSynthesis -> "recovery"
            turnIndex == 0 -> "strategic"
            else -> "fast_continue"
        }

        val customUpstreamLevel = raw.takeIf {
            it.matches(Regex("[a-z0-9][a-z0-9._-]{0,63}", RegexOption.IGNORE_CASE)) &&
                it !in setOf("auto", "none", "off", "0", "disabled", "minimal", "low", "fast", "medium", "med", "balanced", "high", "deep", "max", "xhigh", "ultra")
        }

        // Normalize target intensity while honoring explicit user "none"/"off" and keeping continuation snappy!
        val effectiveLevel = when (raw) {
            "none", "off", "0", "disabled" -> "none"
            "minimal" -> if (!routed && consecutiveFailures >= 2) "low" else "minimal"
            "low", "fast" -> if (!routed && consecutiveFailures >= 2) "medium" else "low"
            "medium", "med", "balanced" -> when (phase) {
                "recovery" -> "high"
                "fast_continue" -> "low"
                else -> "medium"
            }
            "high", "deep" -> when (phase) {
                "fast_continue" -> "medium" // Preserves sharp judgment without 12s stall on simple follow-ups
                else -> "high"
            }
            "max", "xhigh", "ultra" -> when (phase) {
                "fast_continue" -> "high"
                else -> "max"
            }
            else -> customUpstreamLevel ?: when (phase) { // "auto"
                "recovery" -> "high"
                "strategic" -> "low"
                else -> "none"
            }
        }

        val recMaxTok = when (effectiveLevel) {
            "max" -> 24_576
            "high" -> 16_384
            "medium" -> 8_192
            else -> 4_096
        }
        val recTimeout = recommendedTimeoutMs(effectiveLevel)
        val isSlowOrReasoningModel = family == ModelFamily.OPENAI_REASONING ||
            (family == ModelFamily.OPENAI_RESPONSES && (isOpenAiReasoningModel(bare) || bare.contains("codex"))) ||
            family == ModelFamily.OLLAMA_LOCAL ||
            bare.contains("reasoner") ||
            bare.contains("-r1") ||
            bare.startsWith("qwq") ||
            bare.startsWith("qvq") ||
            bare.contains("thinking") ||
            bare.startsWith("glm-z1") ||
            bare.startsWith("minimax-m1") ||
            bare.startsWith("gemini-2.5-pro") ||
            (family == ModelFamily.GROK && (bare.startsWith("grok-3-mini") || bare.startsWith("grok-4")))

        val recBreaker = when {
            effectiveLevel == "max" -> 45_000L
            effectiveLevel == "high" -> 30_000L
            effectiveLevel == "medium" -> 18_000L
            isSlowOrReasoningModel -> 18_000L
            else -> 3_500L
        }

        return when (family) {
            ModelFamily.ANTHROPIC -> {
                val canThink = supportsAnthropicExtendedThinking(model)
                val budget = if (!canThink) {
                    null
                } else {
                    when (effectiveLevel) {
                        "max" -> 12_288
                        "high" -> 6_144
                        "medium" -> 2_048
                        else -> null // Omit thinking for instant TTFT on none/low
                    }
                }
                val legacyCap = anthropicMaxTokensCapFor(model)
                val rawMinMax = if (budget != null) budget + 4_096 else 4_096
                val minMax = if (legacyCap > 0) rawMinMax.coerceAtMost(legacyCap) else rawMinMax
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = budget,
                    anthropicMinMaxTokens = minMax,
                    allowTemperature = budget == null, // Anthropic requires omitting temperature when thinking is enabled
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = minMax,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.OPENAI_REASONING -> {
                // OpenAI o1/o3/o4/gpt-5 rejects "none" and rejects non-default temperature!
                val effort = when (effectiveLevel) {
                    "max", "high" -> "high"
                    "medium" -> "medium"
                    else -> customUpstreamLevel ?: "low"
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = false,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    responsesReasoningEffort = effort,
                    useMaxCompletionTokens = true,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = maxOf(recBreaker, 18_000L),
                )
            }
            ModelFamily.OPENAI_RESPONSES -> {
                // ONLY attach `reasoning: {effort}` when `bare` is actually a reasoning model (`o1|o3|o4|gpt-5|codex`) —
                // NEVER on `gpt-4o` / `gpt-4.1` over Responses API!
                val isActualReasoning = isOpenAiReasoningModel(bare) || bare.contains("codex")
                val effort = if (isActualReasoning) {
                    when (effectiveLevel) {
                        "max", "high" -> "high"
                        "medium" -> "medium"
                        else -> customUpstreamLevel ?: "low"
                    }
                } else {
                    null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isActualReasoning,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    responsesReasoningEffort = effort,
                    useMaxCompletionTokens = isActualReasoning,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isActualReasoning) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.DEEPSEEK -> {
                val isReasoner = bare.contains("reasoner") || bare.contains("-r1")
                val isOfficialDeepSeek = u.contains("api.deepseek.com")
                val effort = when (effectiveLevel) {
                    "none" -> "none"
                    "low" -> "low"
                    "medium" -> "medium"
                    else -> customUpstreamLevel ?: "high"
                }
                // STRICT GATE: `thinking: {"type": "disabled"|"enabled"}` ONLY on official api.deepseek.com + deepseek-chat!
                // NEVER on OpenRouter DeepSeek, third-party relays, deepseek-reasoner, or deepseek-r1!
                val vendorThinking = when {
                    isReasoner -> null
                    !isOfficialDeepSeek || isOpenRouter -> null
                    bare != "deepseek-chat" -> null
                    effectiveLevel == "none" || effectiveLevel == "low" -> "disabled"
                    effectiveLevel == "high" || effectiveLevel == "max" -> "enabled"
                    else -> null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isReasoner && vendorThinking != "enabled",
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    vendorThinkingType = vendorThinking,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isReasoner) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.GEMINI -> {
                val isThinkingGemini = bare.startsWith("gemini-2.5") || bare.startsWith("gemini-3")
                val isPro = bare.startsWith("gemini-2.5-pro")
                // Clamp gemini-2.5-pro "none" -> "low" (Pro cannot disable thinking; gemini-2.5-flash accepts "none").
                val effort = if (!isThinkingGemini) {
                    null
                } else {
                    when (effectiveLevel) {
                        "none" -> if (isPro) "low" else "none"
                        "low" -> "low"
                        "medium" -> "medium"
                        else -> "high"
                    }
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isPro) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.QWEN -> {
                // STRICT GATE: `enable_thinking` ONLY on DashScope / SiliconFlow + qwen3 / qwen-plus-latest / qwen-turbo-latest
                // (NEVER qwq, NEVER qwen2.5, NEVER qvq, NEVER OpenRouter, NEVER LM Studio!).
                val isSupportedHost = (u.contains("dashscope") || u.contains("siliconflow")) && !isOpenRouter
                val isSupportedModel = !bare.startsWith("qwq") &&
                    !bare.startsWith("qvq") &&
                    !bare.startsWith("qwen2.5") &&
                    !bare.startsWith("qwen2-") &&
                    (bare.startsWith("qwen3") ||
                        bare == "qwen-plus-latest" ||
                        bare == "qwen-turbo-latest" ||
                        bare.startsWith("qwen-plus-2025") ||
                        bare.startsWith("qwen-turbo-2025"))
                val enableThink = if (isSupportedHost && isSupportedModel) {
                    effectiveLevel in setOf("medium", "high", "max")
                } else {
                    null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    qwenEnableThinking = enableThink,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.OLLAMA_LOCAL -> {
                // STRICT GATE: `think` ONLY on genuine Ollama endpoints (port 11434 / ollama).
                val ollamaThink = effectiveLevel in setOf("medium", "high", "max")
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    ollamaThink = ollamaThink,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = maxOf(recBreaker, 18_000L),
                )
            }
            ModelFamily.KIMI -> {
                val isThinkModel = bare.contains("thinking")
                // STRICT GATE: `thinking: {"type": ...}` ONLY for Moonshot `kimi-k2.5` (NEVER moonshot-v1, kimi-k2-turbo, kimi-k2-0711, or OpenRouter!).
                val vendorType = when {
                    isOpenRouter || isThinkModel -> null
                    !bare.startsWith("kimi-k2.5") -> null
                    effectiveLevel in setOf("none", "low") -> "disabled"
                    effectiveLevel in setOf("high", "max") -> "enabled"
                    else -> null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isThinkModel && vendorType != "enabled",
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    vendorThinkingType = vendorType,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isThinkModel) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.GLM -> {
                val isThinkModel = bare.startsWith("glm-z1") || bare.contains("thinking")
                // STRICT GATE: `thinking: {"type": ...}` ONLY for Zhipu `glm-4.5+` / `glm-5` (NEVER glm-4-flash/air/plus, glm-z1, or OpenRouter!).
                val supportsToggle = bare.startsWith("glm-4.5") ||
                    bare.startsWith("glm-4.6") ||
                    bare.startsWith("glm-4.7") ||
                    bare.startsWith("glm-5")
                val vendorType = when {
                    isOpenRouter || isThinkModel || !supportsToggle -> null
                    effectiveLevel in setOf("none", "low") -> "disabled"
                    effectiveLevel in setOf("high", "max") -> "enabled"
                    else -> null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isThinkModel,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    vendorThinkingType = vendorType,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isThinkModel) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.DOUBAO_ARK -> {
                // STRICT GATE: Volcano Ark `thinking: {"type": ...}` ONLY for `doubao-seed-1-6` / `doubao-seed-1.6` / `doubao-1-5-thinking`!
                val supportsArkThinking = !isOpenRouter && (
                    bare.startsWith("doubao-seed-1-6") ||
                        bare.startsWith("doubao-seed-1.6") ||
                        bare.startsWith("doubao-seed-2") ||
                        bare.startsWith("doubao-1-5-thinking") ||
                        bare.startsWith("doubao-1.5-thinking")
                    )
                val vendorType = when {
                    !supportsArkThinking -> null
                    effectiveLevel in setOf("none", "low") -> "disabled"
                    effectiveLevel in setOf("high", "max") -> "enabled"
                    else -> null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    vendorThinkingType = vendorType,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.GROK -> {
                val supportsGrokEffort = bare.startsWith("grok-3-mini") || bare.startsWith("grok-4")
                val effort = if (!supportsGrokEffort) {
                    null
                } else {
                    when (effectiveLevel) {
                        "none", "low" -> "low"
                        "high", "max" -> "high"
                        else -> null
                    }
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (supportsGrokEffort) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.OPENROUTER -> {
                // OpenRouter: standard `reasoning_effort` only, NEVER vendor-specific fields (`enable_thinking`/`thinking`/`think`).
                val isActualReasoning = isOpenAiReasoningModel(bare) || bare.contains("codex")
                val isProGemini = bare.startsWith("gemini-2.5-pro")
                val effort = when (effectiveLevel) {
                    "none" -> if (isActualReasoning || isProGemini) "low" else null
                    "max" -> "high"
                    else -> effectiveLevel
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isActualReasoning,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    useMaxCompletionTokens = isActualReasoning,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (isActualReasoning || isSlowOrReasoningModel) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.MINIMAX -> {
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = if (bare.startsWith("minimax-m1") || bare.startsWith("minimax-m2")) maxOf(recBreaker, 18_000L) else recBreaker,
                )
            }
            ModelFamily.OPENAI_STANDARD -> {
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    useMaxCompletionTokens = false,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.LLAMA_OPEN, ModelFamily.GEMMA, ModelFamily.MISTRAL_OPEN, ModelFamily.UI_TARS_VLM -> {
                // Open-weight & GUI-VLM endpoints: omit proprietary reasoning fields so strict vLLM/Together/Fireworks never 400!
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = null,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = maxOf(recBreaker, 8_000L),
                )
            }
            ModelFamily.OPENAI_COMPAT -> {
                val effort = if (isOpenRouter) {
                    if (effectiveLevel == "none") null else if (effectiveLevel == "max") "high" else effectiveLevel
                } else if (customUpstreamLevel != null) {
                    customUpstreamLevel
                } else {
                    null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = true,
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
        }
    }

    /**
     * Canonicalizes cross-model fallback tool names & argument aliases into native `SolGroundedAgent`
     * tools so weaker, local, or non-native-tool-call models execute seamlessly!
     */
    fun normalizeGroundedToolName(rawName: String, argumentsJson: String): Pair<String, String> {
        val strippedRaw = rawName.trim()
            .replace(Regex("""^(?:default_api|functions|tools|tool)[:./]+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex(""":\d+$"""), "")
            .trim()
        val cleanName = strippedRaw.lowercase(Locale.ROOT)
        val repairedRaw = SolUniversalModelAdapter.repairToolArgsJson(argumentsJson, cleanName)
        val obj = runCatching {
            json.parseToJsonElement(repairedRaw) as? JsonObject
        }.getOrNull()

        fun remap(targetName: String, extraTransform: ((JsonObject) -> JsonObject)? = null): Pair<String, String> {
            val baseObj = obj?.let { SolUniversalModelAdapter.normalizeUiIds(targetName, it) } ?: buildJsonObject {}
            val outObj = if (extraTransform != null) extraTransform(baseObj) else baseObj
            return targetName to (if (obj == null && extraTransform == null) repairedRaw else outObj.toString())
        }

        fun remapScroll(inferredDir: String? = null): Pair<String, String> = remap("ui_scroll") { o ->
            buildJsonObject {
                o.forEach { (k, v) -> put(k, v) }
                if (o["direction"] == null) {
                    val dirEl = o["scroll_direction"] ?: o["dir"] ?: o["target"]
                    when {
                        dirEl != null -> put("direction", dirEl)
                        inferredDir != null -> put("direction", inferredDir)
                    }
                }
            }
        }

        fun remapNavigate(inferredAction: String): Pair<String, String> = remap("ui_navigate") { o ->
            buildJsonObject {
                o.forEach { (k, v) -> put(k, v) }
                if (o["action"] == null) put("action", inferredAction)
                if (inferredAction == "wait" && o["duration_ms"] == null) {
                    val sec = (o["seconds"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                        ?: (o["duration"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                    if (sec != null && sec > 0.0) {
                        val ms = if (sec <= 30.0) (sec * 1_000.0).toInt() else sec.toInt()
                        put("duration_ms", ms.coerceIn(300, 6_000))
                    }
                }
            }
        }

        return when (cleanName) {
            "click", "tap", "press", "os_tap", "select", "left_single", "single_click",
            "tap_id", "tap_xy", "tap_text", "click_element", "click_id", "click_text",
            "os_click", "os_click_text", "touch" -> remap("ui_click") { o ->
                val canon = ai.sol.next.core.agent.SolGroundedActionValidator.canonicalizeCoordinates(o)
                buildJsonObject {
                    canon.forEach { (k, v) -> put(k, v) }
                    if (canon["id"] == null) {
                        val idEl = canon["element_id"] ?: canon["node_id"]
                        if (idEl != null) put("id", idEl)
                    }
                    if (canon["text"] == null) {
                        val txtEl = canon["target"] ?: canon["label"] ?: canon["element"] ?: canon["query"]
                        if (txtEl != null) put("text", txtEl)
                    }
                }
            }
            "type", "input", "enter", "fill", "write", "os_type",
            "type_text", "input_text", "set_text", "os_type_text", "enter_text" -> remap("ui_type") { o ->
                val canon = ai.sol.next.core.agent.SolGroundedActionValidator.canonicalizeCoordinates(o)
                buildJsonObject {
                    canon.forEach { (k, v) -> put(k, v) }
                    if (canon["id"] == null) {
                        val idEl = canon["element_id"] ?: canon["node_id"]
                        if (idEl != null) put("id", idEl)
                    }
                    if (canon["text"] == null) {
                        val txtEl = canon["value"] ?: canon["content"] ?: canon["input"] ?: canon["query"]
                        if (txtEl != null) put("text", txtEl)
                    }
                }
            }
            "scroll", "swipe", "os_scroll" -> remapScroll(null)
            "scroll_down", "swipe_up", "page_down" -> remapScroll("down")
            "scroll_up", "swipe_down", "page_up" -> remapScroll("up")
            "scroll_left", "swipe_right" -> remapScroll("left")
            "scroll_right", "swipe_left" -> remapScroll("right")
            "open", "launch", "start", "open_app", "os_open",
            "launch_app", "start_app", "os_open_app" -> remap("app_open") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["app"] == null) {
                        val appEl = o["package"] ?: o["package_name"] ?: o["app_name"] ?: o["target"] ?: o["name"] ?: o["query"]
                        if (appEl != null) put("app", appEl)
                    }
                }
            }
            "back", "go_back", "press_back" -> remapNavigate("back")
            "home", "go_home", "press_home" -> remapNavigate("home")
            "recents" -> remapNavigate("recents")
            "wait", "sleep" -> remapNavigate("wait")
            "screenshot", "inspect", "take_screenshot", "capture_screen", "look" -> remap("ui_inspect") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["mode"] == null) put("mode", "screenshot")
                }
            }
            "done", "finish", "complete", "completed",
            "finish_task", "final_answer", "finished", "complete_task" -> remap("task_finish") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["status"] == null) put("status", "done")
                    if (o["summary"] == null) {
                        val s = (o["answer"] as? JsonPrimitive)?.contentOrNull
                            ?: (o["result"] as? JsonPrimitive)?.contentOrNull
                            ?: (o["expect"] as? JsonPrimitive)?.contentOrNull
                            ?: (o["message"] as? JsonPrimitive)?.contentOrNull
                            ?: (o["text"] as? JsonPrimitive)?.contentOrNull
                            ?: "任务已完成。"
                        put("summary", s)
                    }
                }
            }
            "note", "save_note", "record_note" -> remap("task_note")
            "ask_human", "ask_question", "ask" -> remap("ask_user") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["question"] == null) {
                        val qEl = o["prompt"] ?: o["message"] ?: o["text"]
                        if (qEl != null) put("question", qEl)
                    }
                }
            }
            "action_chain", "batch_actions", "os_batch_actions" -> remap("ui_action_chain")
            else -> strippedRaw to repairedRaw
        }
    }

    /**
     * Recovers structured action/tool calls from raw assistant text across ALL major LLM tool-call
     * special-token dialects (DeepSeek native/DSML, Kimi K2, Qwen3 XML, GLM `<arg_key>`, Llama `<function=...>`,
     * XML `<tool_call>`, fenced JSON/arrays, NDJSON, bare JSON, and Pythonic/UI-TARS).
     */
    fun recoverActionsFromText(rawContent: String): List<RecoveredAction> {
        val cleaned = SolUniversalModelAdapter.stripThinkingTagsOutsideJson(rawContent).trim()
        if (cleaned.isEmpty()) return emptyList()

        val recovered = mutableListOf<RecoveredAction>()

        // 1A. DeepSeek native special-token tool calls (`<｜tool▁call▁begin｜>function<｜tool▁sep｜>NAME...<｜tool▁call▁end｜>`)
        for (m in DEEPSEEK_TOKEN_CALL.findAll(cleaned)) {
            val fnName = cleanSpecialTokenToolName(m.groupValues[1])
            val argsJson = SolUniversalModelAdapter.repairToolArgsJson(m.groupValues[2], fnName)
            if (fnName.isNotEmpty()) {
                recovered += RecoveredAction(fnName, argsJson, "deepseek_token")
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 1B. DeepSeek V3.2 DSML (`<｜DSML｜invoke name="NAME"><｜DSML｜parameter name="K">V</｜DSML｜parameter></｜DSML｜invoke>`)
        for (m in DEEPSEEK_DSML_INVOKE.findAll(cleaned)) {
            val fnName = cleanSpecialTokenToolName(m.groupValues[1])
            val inner = m.groupValues[2]
            if (fnName.isNotEmpty()) {
                val argsObj = buildJsonObject {
                    for (pm in DEEPSEEK_DSML_PARAM.findAll(inner)) {
                        val key = pm.groupValues[1].trim()
                        if (key.isNotEmpty()) put(key, parseTypedScalarOrJson(pm.groupValues[2]))
                    }
                }
                recovered += RecoveredAction(fnName, argsObj.toString(), "dsml")
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 1C. Kimi K2 (`<|tool_call_begin|>functions.NAME:0<|tool_call_argument_begin|>{...}<|tool_call_end|>`)
        for (m in KIMI_K2_TOOL_CALL.findAll(cleaned)) {
            val fnName = cleanSpecialTokenToolName(m.groupValues[1])
            val argsJson = SolUniversalModelAdapter.repairToolArgsJson(m.groupValues[2], fnName)
            if (fnName.isNotEmpty()) {
                recovered += RecoveredAction(fnName, argsJson, "kimi_k2")
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 1D. Qwen3 XML (`<function=NAME><parameter=K>V</parameter></function>`) & Llama (`<function=NAME>{...}</function>`)
        for (m in FUNCTION_EQ_BLOCK.findAll(cleaned)) {
            val fnName = cleanSpecialTokenToolName(m.groupValues[1])
            val inner = m.groupValues[2].trim()
            if (fnName.isEmpty()) continue
            val paramMatches = QWEN3_PARAM_TAG.findAll(inner).toList()
            if (paramMatches.isNotEmpty()) {
                val argsObj = buildJsonObject {
                    for (pm in paramMatches) {
                        val key = pm.groupValues[1].trim()
                        if (key.isNotEmpty()) put(key, parseTypedScalarOrJson(pm.groupValues[2]))
                    }
                }
                recovered += RecoveredAction(fnName, argsObj.toString(), "qwen3_xml")
            } else {
                val argsJson = SolUniversalModelAdapter.repairToolArgsJson(inner, fnName)
                recovered += RecoveredAction(fnName, argsJson, "llama_fn")
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 1E. XML `<tool_call>...</tool_call>` / `<action>` / `<function_call>` (including GLM `<arg_key>`/`<arg_value>`)
        for (m in XML_TOOL_CALL.findAll(cleaned)) {
            val inner = m.groupValues[1].trim()
            if (inner.contains("<arg_key>", ignoreCase = true)) {
                parseGlmArgBlock(inner)?.let { recovered += it }
            } else {
                parseActionBlock(inner, "xml_tag", recovered)
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 1F. Standalone GLM `<arg_key>K</arg_key><arg_value>V</arg_value>` outside `<tool_call>`
        if (cleaned.contains("<arg_key>", ignoreCase = true)) {
            for (m in GLM_STANDALONE_CALL.findAll(cleaned)) {
                val fnName = cleanSpecialTokenToolName(m.groupValues[1])
                val pairs = m.groupValues[2]
                if (fnName.isNotEmpty()) {
                    val argsObj = buildJsonObject {
                        for (pm in GLM_ARG_PAIR.findAll(pairs)) {
                            val key = pm.groupValues[1].trim()
                            if (key.isNotEmpty()) put(key, parseTypedScalarOrJson(pm.groupValues[2]))
                        }
                    }
                    recovered += RecoveredAction(fnName, argsObj.toString(), "glm_arg")
                }
            }
            if (recovered.isNotEmpty()) return recovered
        }

        // 2. Fenced ```json ... ``` blocks (supports single object, array, or NDJSON lines)
        for (m in FENCED_JSON.findAll(cleaned)) {
            val inner = m.groupValues[1].trim()
            val before = recovered.size
            parseActionBlock(inner, "fenced_json", recovered)
            if (recovered.size == before && inner.contains('\n')) {
                inner.lines().forEach { line ->
                    parseActionObject(line, "fenced_json")?.let { recovered += it }
                }
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 3. Bare NDJSON lines, single JSON object/array, OR narration + multi-line bare JSON block
        for (line in cleaned.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                parseActionObject(trimmed, "ndjson")?.let { recovered += it }
            }
        }
        if (recovered.isEmpty() && (cleaned.startsWith("{") || cleaned.startsWith("["))) {
            parseActionBlock(cleaned, "ndjson", recovered)
        }
        if (recovered.isEmpty() && cleaned.contains('{') && cleaned.contains('}')) {
            val balanced = SolUniversalModelAdapter.extractFirstJsonObject(cleaned)
            if (balanced != null) {
                parseActionObject(balanced, "bare_json")?.let { recovered += it }
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 4. Pythonic / UI-TARS / OS-Atlas dialect: e.g. `Action: click(start_box='(420, 680)')`, `type(content='hello')`
        val pyRegex = Regex(
            """(?:Action\s*:\s*)?\b(click|tap|press|type|input|scroll|swipe|open_app|open|launch|back|home|wait|sleep|finished|done|ui_click|ui_type|ui_scroll|ui_navigate|app_open|task_finish)\s*\(((?:[^()\n]|\([^()\n]*\)){0,360})\)""",
            RegexOption.IGNORE_CASE,
        )
        val kvRegex = Regex("""([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*(?:'([^']*)'|"([^"]*)"|(\[[^\]]*\])|([^\s,]+))""")
        for (m in pyRegex.findAll(cleaned)) {
            val fn = m.groupValues[1].trim().lowercase(Locale.ROOT)
            val argStr = m.groupValues[2].trim()
            val mappedObj = buildJsonObject {
                var matchedKv = false
                for (kv in kvRegex.findAll(argStr)) {
                    matchedKv = true
                    val k = kv.groupValues[1].trim()
                    val v = kv.groupValues[2].ifEmpty { kv.groupValues[3] }.ifEmpty { kv.groupValues[4] }.ifEmpty { kv.groupValues[5] }.trim()
                    val intVal = v.removePrefix("#").toIntOrNull()
                    if (intVal != null && (k == "id" || k == "element_id" || k == "x" || k == "y")) {
                        put(k, intVal)
                    } else {
                        put(k, v)
                    }
                }
                if (!matchedKv && argStr.isNotBlank()) {
                    val bare = argStr.trim('\'', '"')
                    when (fn) {
                        "open", "open_app", "launch", "app_open" -> put("app", bare)
                        "type", "input", "ui_type" -> put("text", bare)
                        "scroll", "swipe", "ui_scroll" -> put("direction", bare)
                        "finished", "done", "task_finish" -> put("summary", bare)
                        else -> put("text", bare)
                    }
                }
            }
            val canonical = ai.sol.next.core.agent.SolGroundedActionValidator.canonicalizeCoordinates(mappedObj)
            recovered += RecoveredAction(
                name = if (fn == "finished") "done" else fn,
                argumentsJson = canonical.toString(),
                sourceFormat = "pythonic_uitars",
            )
        }
        return recovered
    }

    private fun cleanSpecialTokenToolName(raw: String): String = raw.trim()
        .replace(Regex("""^(?:default_api|functions|tools|tool)[:./]+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex(""":\d+$"""), "")
        .trim()

    private fun parseGlmArgBlock(inner: String): RecoveredAction? {
        val firstTag = inner.indexOf("<arg_key>", ignoreCase = true)
        if (firstTag <= 0) return null
        val fnName = cleanSpecialTokenToolName(inner.substring(0, firstTag))
        if (fnName.isEmpty()) return null
        val argsObj = buildJsonObject {
            for (pm in GLM_ARG_PAIR.findAll(inner.substring(firstTag))) {
                val key = pm.groupValues[1].trim()
                if (key.isNotEmpty()) put(key, parseTypedScalarOrJson(pm.groupValues[2]))
            }
        }
        return RecoveredAction(fnName, argsObj.toString(), "glm_arg")
    }

    private fun parseTypedScalarOrJson(rawVal: String): JsonElement {
        val s = rawVal.trim()
        if (s.isEmpty()) return JsonPrimitive("")
        if (s.equals("true", ignoreCase = true)) return JsonPrimitive(true)
        if (s.equals("false", ignoreCase = true)) return JsonPrimitive(false)
        if (s.equals("null", ignoreCase = true) || s == "None") return JsonNull
        s.toLongOrNull()?.let { return JsonPrimitive(it) }
        if (s.contains('.') && s.toDoubleOrNull() != null) {
            return JsonPrimitive(s.toDouble())
        }
        if ((s.startsWith("{") && s.endsWith("}")) || (s.startsWith("[") && s.endsWith("]"))) {
            runCatching { json.parseToJsonElement(s) }.getOrNull()?.let { return it }
        }
        return JsonPrimitive(s)
    }

    private fun parseActionBlock(raw: String, source: String, out: MutableList<RecoveredAction>) {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val arr = runCatching { json.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                ?: runCatching {
                    json.parseToJsonElement(trimmed.replace(Regex(""",\s*([}\]])"""), "$1")) as? JsonArray
                }.getOrNull()
            if (arr != null) {
                for (el in arr) {
                    parseActionObject(el.toString(), source)?.let { out += it }
                }
                return
            }
            // Fallback for malformed array without closing bracket: extract each object line-by-line
            val before = out.size
            trimmed.lines().forEach { line ->
                parseActionObject(line, source)?.let { out += it }
            }
            if (out.size > before) return
        }
        parseActionObject(trimmed, source)?.let { out += it }
    }

    private fun parseActionObject(raw: String, source: String): RecoveredAction? {
        val repaired = SolUniversalModelAdapter.repairToolArgsJson(raw, toolName = "")
        val root = runCatching { json.parseToJsonElement(repaired) as? JsonObject }.getOrNull() ?: return null
        // Unwrap {"tool_call": {...}} or {"function": {...}}
        val obj = (root["tool_call"] as? JsonObject) ?: (root["function"] as? JsonObject) ?: root
        val toolName = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: (obj["tool"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: (obj["op"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: return null
        val cleanTool = toolName.trim()
        if (cleanTool.isEmpty()) return null
        val argsEl = obj["arguments"] ?: obj["args"] ?: obj["parameters"] ?: obj["input"] ?: obj["params"]
        val argsJson = when (argsEl) {
            is JsonObject -> SolUniversalModelAdapter.normalizeUiIds(cleanTool, argsEl).toString()
            is JsonPrimitive -> SolUniversalModelAdapter.repairToolArgsJson(argsEl.contentOrNull.orEmpty(), cleanTool)
            else -> SolUniversalModelAdapter.normalizeUiIds(cleanTool, obj).toString()
        }
        return RecoveredAction(
            name = cleanTool,
            argumentsJson = argsJson,
            sourceFormat = source,
        )
    }
}
