/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import ai.sol.next.core.net.SolUniversalModelAdapter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Universal Any-Model & Any-Thinking-Intensity Engine (`SolAnyModelMasterEngine`).
 *
 * Guarantees that NO MATTER WHICH model family (DeepSeek, Claude, GPT/o3/o4/Codex, Gemini,
 * Qwen, Kimi, GLM, Grok, OpenRouter, Sub2API, New-API, local Ollama/vLLM/LM Studio) and NO
 * MATTER WHICH thinking intensity (`auto`, `off`/`none`, `low`, `medium`, `high`, `max`/`xhigh`)
 * the user chooses, execution reaches CLI-grade speed, intelligence, and rock-solid stability:
 *
 * 1. **Dual-Phase Smart Thinking Allocation**:
 *    - Strategic Turn 0 & Stall/Recovery turns honor full user-selected thinking depth
 *      so reasoning models produce genius multi-step plans (`ui_action_chain` / `browser_agent`) in ONE shot.
 *    - Smooth continuation turns stay blazing fast so High/Max never stalls 12s per trivial tap.
 * 2. **Provider-Exact Wire Normalization + Dynamic Headroom & Timeouts**:
 *    - Maps user thinking intensity cleanly to native parameters across all 11 model families,
 *      scales `max_tokens` / `max_completion_tokens`, per-call timeout, and TTFT hedge breakers
 *      so deep reasoning NEVER truncates JSON or trips premature watchdogs.
 * 3. **5-Format Universal Tool/Action Recovery + Cross-Model Alias Canonicalization**:
 *    - Strips `<think>/<thought>/<reasoning>/<reflection>`, repairs malformed JSON, and recovers
 *      XML `<tool_call>`, fenced JSON / JSON arrays, and NDJSON even when weaker/local/reasoning
 *      models forget formal `tool_calls`.
 */
object SolAnyModelMasterEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    enum class ModelFamily {
        DEEPSEEK,
        ANTHROPIC,
        OPENAI_REASONING, // o1, o3, o4, gpt-5
        OPENAI_RESPONSES, // gpt-5.3-codex, /v1/responses
        OPENAI_COMPAT,    // gpt-4o, OpenRouter, Sub2API, New-API
        GEMINI,
        QWEN,
        KIMI,
        GLM,
        GROK,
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

    fun selectSchemaTier(baseUrl: String, model: String, protocol: String = ""): ToolSchemaTier {
        val family = detectFamily(baseUrl, model, protocol)
        val m = model.trim().lowercase()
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
        val effectivePhase: String,              // "strategic" | "fast_continue" | "recovery"
        val effectiveLevel: String = "low",      // "none" | "low" | "medium" | "high" | "max"
        val qwenEnableThinking: Boolean? = null,
        val ollamaThink: Boolean? = null,
        val vendorThinkingType: String? = null,  // "enabled" | "disabled" (DeepSeek / Kimi / GLM)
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
        val sourceFormat: String, // "xml_tag" | "ndjson" | "fenced_json"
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
        val u = baseUrl.trim().lowercase()
        val m = model.trim().lowercase()
        val p = protocol.trim().lowercase()
        return when {
            p == "anthropic" || u.contains("anthropic.com") || m.startsWith("claude") || m.contains("/claude") ->
                ModelFamily.ANTHROPIC
            p == "gemini" || u.contains("generativelanguage.googleapis.com") || m.startsWith("gemini") || m.contains("/gemini") ->
                ModelFamily.GEMINI
            u.contains("deepseek.com") || m.contains("deepseek") ->
                ModelFamily.DEEPSEEK
            p == "openai_responses" || p == "responses" || m.contains("codex") ->
                ModelFamily.OPENAI_RESPONSES
            m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") ||
                m.contains("/o1") || m.contains("/o3") || m.contains("/o4") ||
                m.contains("gpt-5") ->
                ModelFamily.OPENAI_REASONING
            u.contains("11434") || u.contains("1234") || u.contains("ollama") || u.contains("lmstudio") ||
                u.contains("localhost") || u.contains("127.0.0.1") || p == "ollama" ->
                ModelFamily.OLLAMA_LOCAL
            m.contains("qwen") || m.contains("qwq") || u.contains("dashscope") ->
                ModelFamily.QWEN
            m.contains("kimi") || m.contains("moonshot") || u.contains("moonshot") ->
                ModelFamily.KIMI
            m.contains("glm") || u.contains("bigmodel.cn") || u.contains("zhipu") ->
                ModelFamily.GLM
            m.contains("grok") || u.contains("x.ai") ->
                ModelFamily.GROK
            m.contains("ui-tars") || m.contains("uitars") ->
                ModelFamily.UI_TARS_VLM
            m.contains("gemma") ->
                ModelFamily.GEMMA
            m.contains("llama") ->
                ModelFamily.LLAMA_OPEN
            m.contains("mistral") || m.contains("mixtral") ->
                ModelFamily.MISTRAL_OPEN
            else -> ModelFamily.OPENAI_COMPAT
        }
    }

    /** Dynamic CLI-grade timeout per call so high/max reasoning never gets prematurely cut off. */
    fun recommendedTimeoutMs(userThinkingIntensity: String): Long = when (userThinkingIntensity.trim().lowercase()) {
        "none", "off", "0", "minimal", "low", "fast" -> 65_000L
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
    ): WireThinkingPlan {
        val family = detectFamily(baseUrl, model, protocol)
        val raw = userThinkingIntensity.trim().lowercase()
        val mLower = model.trim().lowercase()
        val phase = when {
            consecutiveFailures >= 1 || isComplexSynthesis -> "recovery"
            turnIndex == 0 -> "strategic"
            else -> "fast_continue"
        }

        // Normalize target intensity while keeping Turn 0 / recovery deeply intelligent and fast-continue snappy!
        val effectiveLevel = when (raw) {
            "none", "off", "0", "disabled", "minimal" -> if (consecutiveFailures >= 2) "low" else "none"
            "low", "fast" -> if (consecutiveFailures >= 2) "medium" else "low"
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
            else -> when (phase) { // "auto"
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
        val recBreaker = when {
            effectiveLevel == "max" -> 45_000L
            effectiveLevel == "high" -> 30_000L
            effectiveLevel == "medium" -> 14_000L
            family == ModelFamily.OPENAI_REASONING || family == ModelFamily.OPENAI_RESPONSES ||
                mLower.contains("reasoner") || mLower.contains("r1") -> 18_000L
            else -> 3_500L
        }

        return when (family) {
            ModelFamily.ANTHROPIC -> {
                val budget = when (effectiveLevel) {
                    "max" -> 12_288
                    "high" -> 6_144
                    "medium" -> 2_048
                    else -> null // Omit thinking for instant TTFT on none/low
                }
                val minMax = if (budget != null) budget + 4_096 else 4_096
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
            ModelFamily.OPENAI_REASONING, ModelFamily.OPENAI_RESPONSES -> {
                // OpenAI o1/o3/o4/gpt-5/codex rejects "none" and rejects non-default temperature!
                val effort = when (effectiveLevel) {
                    "max", "high" -> "high"
                    "medium" -> "medium"
                    else -> "low"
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
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.DEEPSEEK -> {
                val isReasoner = mLower.contains("reasoner") || mLower.contains("r1")
                val effort = when (effectiveLevel) {
                    "none" -> "none"
                    "low" -> "low"
                    "medium" -> "medium"
                    else -> "high"
                }
                val vendorThinking = when {
                    isReasoner -> null
                    effectiveLevel == "none" || effectiveLevel == "low" -> "disabled"
                    effectiveLevel == "high" || effectiveLevel == "max" -> "enabled"
                    else -> null
                }
                WireThinkingPlan(
                    family = family,
                    openAiReasoningEffort = effort,
                    anthropicThinkingBudget = null,
                    anthropicMinMaxTokens = recMaxTok,
                    allowTemperature = !isReasoner && effort == "none",
                    effectivePhase = phase,
                    effectiveLevel = effectiveLevel,
                    vendorThinkingType = vendorThinking,
                    recommendedMaxTokens = recMaxTok,
                    recommendedTimeoutMs = recTimeout,
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.GEMINI -> {
                val effort = when (effectiveLevel) {
                    "none" -> "none"
                    "low" -> "low"
                    "medium" -> "medium"
                    else -> "high"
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
            ModelFamily.QWEN -> {
                val enableThink = effectiveLevel in setOf("medium", "high", "max")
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
                    recommendedTtftBreakerMs = maxOf(recBreaker, 15_000L),
                )
            }
            ModelFamily.KIMI, ModelFamily.GLM -> {
                val isThinkModel = mLower.contains("thinking") || mLower.contains("z1")
                val vendorType = when {
                    isThinkModel -> null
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
                    recommendedTtftBreakerMs = recBreaker,
                )
            }
            ModelFamily.GROK -> {
                val effort = when (effectiveLevel) {
                    "none", "low" -> "low"
                    "high", "max" -> "high"
                    else -> null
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
            ModelFamily.LLAMA_OPEN, ModelFamily.GEMMA, ModelFamily.MISTRAL_OPEN, ModelFamily.UI_TARS_VLM -> {
                // Open-weight & GUI-VLM endpoints (Llama / Gemma / Mistral / UI-TARS): omit proprietary reasoning fields
                // so strict vLLM / Together / Fireworks / Ollama relays never throw HTTP 400!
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
                val effort = if (effectiveLevel == "none") null else if (effectiveLevel == "max") "high" else effectiveLevel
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
            .trim()
        val cleanName = strippedRaw.lowercase()
        val obj = runCatching {
            json.parseToJsonElement(SolUniversalModelAdapter.repairToolArgsJson(argumentsJson)) as? JsonObject
        }.getOrNull()
        fun remap(targetName: String, extraTransform: ((JsonObject) -> JsonObject)? = null): Pair<String, String> {
            val outObj = if (obj != null && extraTransform != null) extraTransform(obj) else obj
            return targetName to (outObj?.toString() ?: SolUniversalModelAdapter.repairToolArgsJson(argumentsJson))
        }
        return when (cleanName) {
            "click", "tap", "press", "os_tap", "select", "left_single", "single_click" -> remap("ui_click") { o ->
                val canon = ai.sol.next.core.agent.SolGroundedActionValidator.canonicalizeCoordinates(o)
                buildJsonObject {
                    canon.forEach { (k, v) -> put(k, v) }
                    if (canon["text"] == null && canon["target"] != null) put("text", canon["target"]!!)
                }
            }
            "type", "input", "enter", "fill", "write", "os_type" -> remap("ui_type") { o ->
                val canon = ai.sol.next.core.agent.SolGroundedActionValidator.canonicalizeCoordinates(o)
                buildJsonObject {
                    canon.forEach { (k, v) -> put(k, v) }
                    if (canon["text"] == null && (canon["value"] != null || canon["content"] != null)) {
                        put("text", canon["value"] ?: canon["content"]!!)
                    }
                }
            }
            "scroll", "swipe", "os_scroll" -> remap("ui_scroll") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["direction"] == null && (o["scroll_direction"] != null || o["target"] != null)) {
                        put("direction", o["scroll_direction"] ?: o["target"]!!)
                    }
                }
            }
            "open", "launch", "start", "open_app", "os_open" -> remap("app_open") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["app"] == null && (o["package"] != null || o["target"] != null)) {
                        put("app", o["package"] ?: o["target"]!!)
                    }
                }
            }
            "back", "home", "recents", "wait" -> remap("ui_navigate") { o ->
                if (o["action"] == null) {
                    buildJsonObject {
                        o.forEach { (k, v) -> put(k, v) }
                        put("action", JsonPrimitive(cleanName))
                    }
                } else o
            }
            "done", "finish", "complete", "completed" -> remap("task_finish") { o ->
                buildJsonObject {
                    o.forEach { (k, v) -> put(k, v) }
                    if (o["status"] == null) put("status", "done")
                    if (o["summary"] == null) {
                        val s = (o["expect"] as? JsonPrimitive)?.contentOrNull
                            ?: (o["message"] as? JsonPrimitive)?.contentOrNull
                            ?: "任务已完成。"
                        put("summary", s)
                    }
                }
            }
            else -> strippedRaw to SolUniversalModelAdapter.repairToolArgsJson(argumentsJson)
        }
    }

    /**
     * Recovers structured action/tool calls from raw assistant text when a weaker, local,
     * or reasoning-heavy model emits `<tool_call>`, NDJSON, JSON arrays, or fenced JSON
     * instead of formal `tool_calls`.
     */
    fun recoverActionsFromText(rawContent: String): List<RecoveredAction> {
        val cleaned = SolUniversalModelAdapter.stripThinkingTags(rawContent).trim()
        if (cleaned.isEmpty()) return emptyList()

        val recovered = mutableListOf<RecoveredAction>()

        // 1. XML `<tool_call>...</tool_call>` / `<action>` / `<function_call>` blocks
        for (m in XML_TOOL_CALL.findAll(cleaned)) {
            parseActionBlock(m.groupValues[1], "xml_tag", recovered)
        }
        if (recovered.isNotEmpty()) return recovered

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
            val balanced = SolUniversalModelAdapter.extractFirstBalancedJsonObject(cleaned)
            if (balanced != null) {
                parseActionObject(balanced, "bare_json")?.let { recovered += it }
            }
        }
        if (recovered.isNotEmpty()) return recovered

        // 4. Pythonic / UI-TARS / OS-Atlas dialect: e.g. `Action: click(start_box='(420, 680)')`, `type(content='hello')`
        val pyRegex = Regex("""(?:Action\s*:\s*)?\b(click|tap|press|type|input|scroll|swipe|open_app|open|launch|back|home|wait|finished|done|ui_click|ui_type|ui_scroll|ui_navigate|app_open|task_finish)\s*\(((?:[^()\n]|\([^()\n]*\)){0,360})\)""", RegexOption.IGNORE_CASE)
        val kvRegex = Regex("""([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*(?:'([^']*)'|"([^"]*)"|(\[[^\]]*\])|([^\s,]+))""")
        for (m in pyRegex.findAll(cleaned)) {
            val fn = m.groupValues[1].trim().lowercase()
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

    private fun parseActionBlock(raw: String, source: String, out: MutableList<RecoveredAction>) {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val cleanedArr = trimmed.replace(Regex(""",\s*([}\]])"""), "$1")
            val arr = runCatching { json.parseToJsonElement(cleanedArr) as? JsonArray }.getOrNull()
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
        val repaired = SolUniversalModelAdapter.repairToolArgsJson(raw)
        val root = runCatching { json.parseToJsonElement(repaired) as? JsonObject }.getOrNull() ?: return null
        // Unwrap {"tool_call": {...}} or {"function": {...}}
        val obj = (root["tool_call"] as? JsonObject) ?: (root["function"] as? JsonObject) ?: root
        val toolName = (obj["name"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["tool"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["op"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["action"] as? JsonPrimitive)?.contentOrNull
            ?: return null
        val argsEl = obj["arguments"] ?: obj["args"] ?: obj["parameters"]
        val argsJson = when (argsEl) {
            is JsonObject -> argsEl.toString()
            is JsonPrimitive -> SolUniversalModelAdapter.repairToolArgsJson(argsEl.contentOrNull.orEmpty())
            else -> obj.toString()
        }
        return RecoveredAction(
            name = toolName.trim(),
            argumentsJson = argsJson,
            sourceFormat = source,
        )
    }
}
