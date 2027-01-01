// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.serialization.json.*

/** A sol_proxy process has exactly one upstream route. Advertise only that route. */
internal object SolWebModelCatalog {
    private val fullAdjustableLevels = linkedMapOf(
        "none" to "关闭思考或使用模型默认设置",
        "minimal" to "极轻度思考，响应最快",
        "low" to "适合简单问题和快速回复",
        "medium" to "兼顾回复速度与推理深度",
        "high" to "适合复杂分析和多步骤任务",
        "xhigh" to "深度推理，适合极复杂任务",
    )

    private val nonReasoningUtilitySubstrings = listOf(
        "embedding",
        "text-embedding",
        "embed-",
        "bge-",
        "rerank",
        "moderation",
        "whisper",
        "transcribe",
        "audio",
        "realtime",
        "speech",
        "vision-only",
        "gpt-image",
        "image-",
        "-image",
        "image_",
        "_image",
        "dall-e",
        "dalle",
        "imagen",
        "midjourney",
        "ideogram",
        "recraft",
        "runway",
        "hailuo",
        "minimax-video",
        "jimeng",
        "seedream",
        "seedance",
        "wanx",
        "kling",
        "cogview",
        "cogvideo",
    )

    private val nonReasoningUtilityTokenRegex = Regex(
        """(?:^|[-_./])(?:tts|sora|veo|flux|ocr|luma|pika|vidu)(?:$|[-_./\d])""",
        RegexOption.IGNORE_CASE,
    )

    data class Binding(val file: File, val defaultEffort: String, val supportsReasoning: Boolean)

    data class ModelSpec(
        val slug: String,
        val upstreamModel: String,
        val displayName: String,
        val effort: String,
        val nativeResponses: Boolean,
        val chatCompletions: Boolean,
        val priority: Int = 1,
        val nativeThinking: Boolean = false,
        val modelMetadata: SolProviderGateway.ModelMetadata? = null,
    )

    data class MultiBinding(
        val file: File,
        val primaryDefaultEffort: String,
        val primarySupportsReasoning: Boolean,
        val supportsReasoningBySlug: Map<String, Boolean>,
    )

    private data class BuiltEntry(
        val json: JsonObject,
        val defaultEffort: String,
        val supportsReasoning: Boolean,
    )

    /**
     * Bound to one APK's immutable assets. Retain the public, API-enabled profiles
     * indexed by their shipped IDs. Never retain a route alias, requested effort, account
     * directory, generated document, or the caller's asset reader.
     */
    class BundledMetadata {
        private var profiles: Map<String, JsonObject>? = null
        private var prompt: String? = null

        @Synchronized
        fun profileFor(slug: String, readAsset: (String) -> String): JsonObject? {
            val cached = profiles
            if (cached != null) return cached[slug]
            val loaded = Json.parseToJsonElement(readAsset("models.json")).jsonObject.getValue("models").jsonArray
                .map { it.jsonObject }
                .filter {
                    it["visibility"] == JsonPrimitive("list") && it["supported_in_api"] == JsonPrimitive(true)
                }
                .mapNotNull { item -> (item["slug"] as? JsonPrimitive)?.contentOrNull?.let { it to item } }
                .toMap()
            profiles = loaded
            return loaded[slug]
        }

        @Synchronized
        fun prompt(readAsset: (String) -> String): String =
            prompt ?: readAsset("prompt.md").also { prompt = it }
    }

    /** Immutable APK metadata shared by short-lived WebSession runtimes. */
    val bundledMetadata = BundledMetadata()

    // The Chat adapter can also be used after a native endpoint explicitly rejects
    // /responses. Keep this check independent of an installed catalog or session.
    private val otherGpt6ChatModels = setOf("gpt-6-sol", "gpt-6.1-sol", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna")

    internal fun isNonReasoningUtilityModel(model: String): Boolean {
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
        if (bare.isEmpty()) return false
        if (bare == "image" || bare.endsWith("-embed") || bare.endsWith("ocr") ||
            nonReasoningUtilitySubstrings.any { bare.contains(it) }
        ) {
            return true
        }
        return nonReasoningUtilityTokenRegex.containsMatchIn(bare)
    }

    internal fun isGeminiThinkingModel(model: String): Boolean {
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
        return bare.startsWith("gemini-2.5") ||
            AiStudioInference.levelModel(bare) ||
            bare.startsWith("gemini-2.0-flash-thinking")
    }

    internal fun isNativeThinkingModel(model: String): Boolean =
        !isNonReasoningUtilityModel(model)

    internal fun isKnownReasoningModel(model: String): Boolean {
        if (isNonReasoningUtilityModel(model)) return false
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
        if (SolProviderGateway.isDeepSeekFamilyTarget(model)) {
            return SolProviderGateway.isDeepSeekV41Flash(model) || bare == "deepseek-reasoner" ||
                bare.startsWith("deepseek-r1") || bare.startsWith("deepseek-v4")
        }
        return SolAnyModelMasterEngine.isOpenAiReasoningModel(bare) ||
            bare in otherGpt6ChatModels ||
            SolProviderGateway.isAstraReasoningModel(model) ||
            SolAnyModelMasterEngine.supportsAnthropicExtendedThinking(model) ||
            isGeminiThinkingModel(model) ||
            bare.startsWith("grok-3-mini") ||
            bare.startsWith("grok-4") ||
            bare.startsWith("qwen3") ||
            bare.startsWith("qwq") ||
            bare.startsWith("kimi-k2") ||
            bare.startsWith("glm-4.5") ||
            bare.startsWith("glm-4.6") ||
            bare.startsWith("glm-4.7") ||
            bare.startsWith("glm-5") ||
            bare.startsWith("glm-z1")
    }

    private fun contextWindowFor(model: String): Int {
        if (SolProviderGateway.isDeepSeekV41Flash(model)) {
            return 1_048_576
        }
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
        return when {
            bare.startsWith("gemini-2.5") || bare.startsWith("gemini-3") || bare.startsWith("gemini-2.0") -> 1_048_576
            bare.startsWith("gpt-4.1") -> 1_048_576
            bare.startsWith("claude-") -> 200_000
            else -> 272_000
        }
    }

    // Align with SolAnyModelMasterEngine.resolveWireThinking for Flash, OpenAI Chat, and universal relays.
    // An empty fallback is the explicit retry without a rejected parameter.
    fun chatEffort(
        request: JsonObject,
        model: String,
        fallback: String,
        modelMetadata: SolProviderGateway.ModelMetadata? = null,
    ): String? {
        if (fallback.isBlank() || isNonReasoningUtilityModel(model) || modelMetadata?.supportsReasoning == false) return null
        val turn = ((request["reasoning"] as? JsonObject)?.get("effort") as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.isNotBlank() }
        val known = isKnownReasoningModel(model)
        val rawEffort = (turn ?: fallback).trim().lowercase(Locale.ROOT)
        if (rawEffort == "persistent") return null
        if (rawEffort == "auto") {
            // Keep the legacy default for existing configured routes. A per-turn Auto
            // selection must leave effort absent, including on the managed Astra path.
            return "high".takeIf { turn == null && known && !SolProviderGateway.isAstraReasoningModel(model) }
        }
        if (modelMetadata != null && modelMetadata.supportedLevels.isNotEmpty()) {
            return modelMetadata.matchEffort(rawEffort)?.takeUnless { it == "persistent" }
        }
        if (SolProviderGateway.canonicalAstraModelId(model) == "gpt-6.3-astra") {
            return rawEffort.takeIf { it in SolProviderGateway.routeEfforts(model, null, responses = false) }
        }
        return when (rawEffort) {
            "none", "off" -> if (turn != null && known) "none" else null
            "minimal" -> "minimal"
            "low" -> "low"
            "medium" -> "medium"
            "high" -> "high"
            "xhigh" -> "xhigh"
            "ultra" -> null
            "max" -> "xhigh"
            // An arbitrary per-turn value is only valid when explicitly configured.
            else -> rawEffort.takeIf {
                it == fallback.trim().lowercase(Locale.ROOT) && it.matches(Regex("[a-z0-9][a-z0-9._-]{0,63}"))
            }
        }
    }

    fun priorityRequested(request: JsonObject, metadata: SolProviderGateway.ModelMetadata?): Boolean =
        metadata?.supportsPriority == true && request["service_tier"] == JsonPrimitive("priority")

    // Forward reasoning on supported models; strip reasoning on utility models or when an unknown
    // model is left at its default "none" effort so standard Responses backends never choke on it.
    fun nativeRequest(
        request: JsonObject,
        model: String,
        supportsReasoning: Boolean,
        modelMetadata: SolProviderGateway.ModelMetadata? = null,
    ): JsonObject {
        val reasoning = request["reasoning"] as? JsonObject
        val effort = (reasoning?.get("effort") as? JsonPrimitive)?.contentOrNull
        val reported = modelMetadata?.takeIf { it.supportedLevels.isNotEmpty() }
        val body = request.toMutableMap()
        body["model"] = JsonPrimitive(model)
        // Never let the desktop's remembered Fast preference leak onto a new route.
        if (!priorityRequested(request, modelMetadata)) body.remove("service_tier")
        val limit = modelMetadata?.outputLimit()
        val requested = (request["max_output_tokens"] as? JsonPrimitive)?.longOrNull
        if (limit != null && requested != null && requested > limit) body["max_output_tokens"] = JsonPrimitive(limit)
        when {
            !supportsReasoning || modelMetadata?.supportsReasoning == false || isNonReasoningUtilityModel(model) ->
                body.remove("reasoning")
            effort == "persistent" || effort == "auto" ||
                (effort == "ultra" && reported == null) -> {
                val rest = reasoning.orEmpty() - "effort"
                if (rest.isEmpty()) body.remove("reasoning") else body["reasoning"] = JsonObject(rest)
            }
            effort != null && reported != null -> {
                val match = reported.matchEffort(effort)
                if (match == null) body.remove("reasoning")
                else if (match != effort) body["reasoning"] = JsonObject(reasoning + ("effort" to JsonPrimitive(match)))
            }
            effort?.trim()?.lowercase(Locale.ROOT) in setOf("none", "off") && !isKnownReasoningModel(model) ->
                body.remove("reasoning")
        }
        return JsonObject(body)
    }

    // Unmodified OpenAI Codex 0.181.0-alpha.15 models-manager/{models.json,prompt.md}
    // ship only in the mobile edition. Native Responses models retain their
    // actual templates. The proxy adapter supplies the custom-model capabilities.
    fun install(
        home: File, model: String, effort: String, nativeResponses: Boolean,
        chatCompletions: Boolean, metadata: BundledMetadata = BundledMetadata(),
        nativeThinking: Boolean = false,
        modelMetadata: SolProviderGateway.ModelMetadata? = null,
        interactive: Boolean = false,
        readAsset: (String) -> String,
    ): Binding {
        val spec = ModelSpec(
            slug = model,
            upstreamModel = model,
            displayName = "",
            effort = effort,
            nativeResponses = nativeResponses,
            chatCompletions = chatCompletions,
            priority = 1,
            nativeThinking = nativeThinking,
            modelMetadata = modelMetadata,
        )
        val built = buildEntry(spec, metadata, readAsset, overridePriority = false, interactive = interactive)
        val file = writeCatalog(home, listOf(built.json))
        return Binding(file, built.defaultEffort, built.supportsReasoning)
    }

    /**
     * Installs every configured chat model into `solnext-models.json` ordered by priority so the
     * Codex chat page model dropdown can hot-switch across all configured providers/models.
     */
    fun installAll(
        home: File,
        specs: List<ModelSpec>,
        metadata: BundledMetadata = BundledMetadata(),
        readAsset: (String) -> String,
    ): MultiBinding {
        require(specs.isNotEmpty())
        val built = specs.map { spec -> buildEntry(spec, metadata, readAsset, overridePriority = true, interactive = true) }
        val file = writeCatalog(home, built.map { it.json })
        val reasoningMap = linkedMapOf<String, Boolean>()
        specs.forEachIndexed { idx, spec ->
            reasoningMap[spec.slug] = built[idx].supportsReasoning
        }
        return MultiBinding(
            file = file,
            primaryDefaultEffort = built.first().defaultEffort,
            primarySupportsReasoning = built.first().supportsReasoning,
            supportsReasoningBySlug = reasoningMap,
        )
    }

    private fun buildEntry(
        spec: ModelSpec,
        metadata: BundledMetadata,
        readAsset: (String) -> String,
        overridePriority: Boolean,
        interactive: Boolean,
    ): BuiltEntry {
        require(spec.slug.isNotBlank() && spec.slug.none { it.isISOControl() })
        require(spec.upstreamModel.isNotBlank() && spec.upstreamModel.none { it.isISOControl() })
        val model = spec.upstreamModel
        val isUtility = isNonReasoningUtilityModel(model)
        val upstream = if (!spec.nativeResponses || isUtility) null else {
            // Match capabilities by canonical ID, but never rewrite a provider's
            // actual route (namespace, alias, case and variant suffix included).
            val canonical = SolProviderGateway.canonicalAstraModelId(model)
                ?: SolAnyModelMasterEngine.normalizeBareModelId(model)
            metadata.profileFor(canonical, readAsset)
        }
        val explicitlySupportsReasoning = spec.modelMetadata?.supportsReasoning
        val canAdjustEffort = (spec.chatCompletions || spec.nativeResponses || spec.nativeThinking) &&
            !isUtility && explicitlySupportsReasoning != false
        val providerLevels = if (canAdjustEffort) {
            SolProviderGateway.routeEfforts(model, spec.modelMetadata, spec.nativeResponses)
        } else emptyList()
        val provider = if (providerLevels.isEmpty()) null else
            SolProviderGateway.ModelMetadata(model, reasoningEfforts = providerLevels)
        val customLevel = SolProviderGateway.validEffort(spec.effort)?.takeIf {
            upstream == null && it !in fullAdjustableLevels && it !in setOf("off", "auto", "max", "ultra", "persistent")
        }
        // Codex InputModality accepts only these three values. File/video
        // capabilities stay on the profile for their dedicated mobile tools.
        val modalities = spec.modelMetadata?.inputModalities?.takeIf { it.isNotEmpty() }?.let { inputs ->
            inputs.filter { it in setOf("text", "image", "audio") }.distinct().ifEmpty { listOf("text") }
        }
        val knownReasoning = isKnownReasoningModel(model) || explicitlySupportsReasoning == true
        val options = when {
            providerLevels.isNotEmpty() -> providerLevels.associateWith { "由服务商模型目录提供" }
            canAdjustEffort && customLevel != null -> fullAdjustableLevels + (customLevel to "自定义推理等级")
            canAdjustEffort -> fullAdjustableLevels
            else -> mapOf("none" to "使用模型默认设置")
        }
        val default = if (!canAdjustEffort) {
            "none"
        } else if (provider != null) {
            provider.preferredEffort(spec.effort)
        } else if (upstream != null) {
            val preferred = when (val value = spec.effort.trim().lowercase(Locale.ROOT)) {
                "", "auto" -> "high"
                else -> value
            }
            val allowed = upstream.getValue("supported_reasoning_levels").jsonArray.map {
                it.jsonObject.getValue("effort").jsonPrimitive.content
            }
            when {
                preferred in allowed -> preferred
                preferred in setOf("max", "ultra") && "xhigh" in allowed -> "xhigh"
                else -> upstream.getValue("default_reasoning_level").jsonPrimitive.content
            }
        } else {
            when (val value = spec.effort.trim().lowercase(Locale.ROOT)) {
                "", "auto" -> if (knownReasoning) "high" else "none"
                "none", "off" -> "none"
                "minimal" -> "minimal"
                "low" -> "low"
                "medium" -> "medium"
                "high" -> "high"
                "xhigh", "max", "ultra" -> "xhigh"
                "persistent" -> if (SolProviderGateway.canonicalAstraModelId(model) == "gpt-6.3-astra") {
                    "high"
                } else if (knownReasoning) {
                    "high"
                } else {
                    "none"
                }
                else -> customLevel ?: if (knownReasoning) "high" else "none"
            }
        }
        val entry = upstream?.let { profile ->
            val upstreamLevels = (profile["supported_reasoning_levels"] as? JsonArray)?.size ?: 0
            buildJsonObject {
                for ((key, value) in profile) put(key, value)
                put("slug", spec.slug)
                if (spec.displayName.isNotBlank()) put("display_name", spec.displayName)
                if (overridePriority) put("priority", spec.priority)
                put("default_reasoning_level", default)
                if (providerLevels.isNotEmpty()) {
                    put("supported_reasoning_levels", buildJsonArray {
                        for (level in providerLevels) add(buildJsonObject {
                            put("effort", level)
                            put("description", "由服务商模型目录提供")
                        })
                    })
                    put("supports_reasoning_effort_updates", providerLevels.size > 1)
                } else if (explicitlySupportsReasoning == false) {
                    put("supported_reasoning_levels", buildJsonArray {
                        add(buildJsonObject {
                            put("effort", "none")
                            put("description", "使用模型默认设置")
                        })
                    })
                    put("supports_reasoning_effort_updates", false)
                    put("supports_reasoning_summary_parameter", false)
                }
                val providerContext = spec.modelMetadata?.contextWindow
                if (providerContext != null && providerContext > 0) {
                    put("context_window", providerContext)
                    put("max_context_window", providerContext)
                }
                spec.modelMetadata?.maxOutputTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
                if (modalities != null) {
                    put("input_modalities", JsonArray(modalities.map(::JsonPrimitive)))
                }
                if (providerLevels.isEmpty() && explicitlySupportsReasoning != false && upstreamLevels > 1) {
                    put("supports_reasoning_effort_updates", true)
                }
                // The mobile CLI has no standalone codex-code-mode-host. A
                // code_mode_only profile cannot fall back to direct tools.
                // Standard Responses puts the tool catalog in the top-level
                // tools array, which the mobile relay and Chat adapter both read.
                if (profile["tool_mode"] == JsonPrimitive("code_mode_only")) {
                    put("tool_mode", "direct")
                    put("use_responses_lite", false)
                }
            }
        }
            ?: buildJsonObject {
                put("slug", spec.slug)
                put("display_name", spec.displayName.ifBlank { spec.slug })
                put("visibility", "list")
                put("supported_in_api", true)
                put("priority", spec.priority)
                put("default_reasoning_level", default)
                put("supported_reasoning_levels", buildJsonArray {
                    for ((level, label) in options) add(buildJsonObject {
                        put("effort", level)
                        put("description", label)
                    })
                })
                // Match the CLI's unknown-slug fallback instead of borrowing a GPT profile.
                // CLI 0.180 accepts only freeform. The Chat adapter translates the
                // declared custom tool into a single input parameter.
                val patch = spec.chatCompletions && !spec.nativeResponses && !isUtility
                if (patch) put("apply_patch_tool_type", "freeform")
                val basePrompt = metadata.prompt(readAsset)
                // Keep the CLI's own plan guidance only when the desktop can display it.
                val desktop = interactive && !isUtility
                val prompt = if (!desktop && spec.chatCompletions && !spec.nativeResponses)
                    mobileChatGuidance(basePrompt) else basePrompt
                put("model_messages", buildJsonObject {
                    put("instructions_template", if (!patch) prompt else prompt.lineSequence().joinToString("\n") {
                        if (it.startsWith("- Use the `apply_patch` tool") && it.contains("\"command\""))
                            "- Use `apply_patch` to edit files. Pass the full patch as the input string."
                        else it
                    })
                })
                put("shell_type", "unified_exec")
                put("supports_parallel_tool_calls", true)
                put(
                    "supports_reasoning_effort_updates",
                    if (providerLevels.isNotEmpty()) providerLevels.size > 1 else canAdjustEffort,
                )
                if (modalities != null) {
                    put("input_modalities", JsonArray(modalities.map(::JsonPrimitive)))
                } else if (SolAnyModelMasterEngine.isKnownVisionModel(model)) {
                    put("input_modalities", buildJsonArray { add(JsonPrimitive("text")); add(JsonPrimitive("image")) })
                }
                put("include_apps_usage_instructions", false)
                put("supports_reasoning_summary_parameter", canAdjustEffort)
                put("default_reasoning_summary", "none")
                put("support_verbosity", false)
                put("context_window", contextWindowFor(model))
                spec.modelMetadata?.contextWindow?.takeIf { it > 0 }?.let {
                    put("context_window", it)
                    put("max_context_window", it)
                }
                spec.modelMetadata?.maxOutputTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
                put("truncation_policy", buildJsonObject { put("mode", "bytes"); put("limit", 10_000) })
                // The CLI registers structured async questions per model, independently of
                // the default-mode switch for blocking questions. Leave native profiles intact.
                put("experimental_supported_tools", buildJsonArray {
                    if (desktop) add(JsonPrimitive("request_user_input_async"))
                })
            }
        // Bundled CLI templates describe OpenAI's own service, not a compatible gateway.
        // Only a fresh, model-specific offer can authorize the Fast control on a BYOK route.
        val safe = entry.toMutableMap()
        safe.remove("default_service_tier")
        safe.remove("service_tiers")
        safe.remove("additional_speed_tiers")
        if (spec.modelMetadata?.supportsPriority == true && (spec.nativeResponses || spec.chatCompletions) && !isUtility) {
            safe["service_tiers"] = buildJsonArray {
                add(buildJsonObject {
                    put("id", "priority")
                    put("name", "Fast")
                    put("description", "Priority processing. Extra charges may apply.")
                })
            }
            safe["additional_speed_tiers"] = JsonArray(listOf(JsonPrimitive("fast")))
            safe["default_service_tier"] = JsonNull
        }
        if (provider == null && upstream != null) {
            val levels = safe["supported_reasoning_levels"] as? JsonArray
            if (levels != null) {
                safe["supported_reasoning_levels"] = JsonArray(levels.filterNot {
                    it.jsonObject["effort"] == JsonPrimitive("ultra")
                })
            }
        }
        return BuiltEntry(
            json = JsonObject(safe),
            defaultEffort = default,
            supportsReasoning = when {
                providerLevels.isNotEmpty() -> true
                explicitlySupportsReasoning == false -> false
                else -> upstream != null || canAdjustEffort
            },
        )
    }

    private fun writeCatalog(home: File, entries: List<JsonObject>): File {
        val document = buildJsonObject { put("models", JsonArray(entries)) }.toString()
        val file = File(home, "solnext-models.json")
        check(file.canonicalFile == file)
        if (!file.isFile || file.readText() != document) {
            val tmp = File.createTempFile(".solnext-models-", ".tmp", home)
            try {
                tmp.writeText(document)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { tmp.delete() }
        }
        return file
    }
}
