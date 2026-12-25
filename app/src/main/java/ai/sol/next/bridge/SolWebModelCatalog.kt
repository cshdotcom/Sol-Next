// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.*

/** A sol_proxy process has exactly one upstream route. Advertise only that route. */
internal object SolWebModelCatalog {
    private val levels = linkedMapOf(
        "low" to "适合简单问题和快速回复",
        "medium" to "兼顾回复速度与推理深度",
        "high" to "适合复杂分析和多步骤任务",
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

    internal fun isGeminiThinkingModel(model: String): Boolean {
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
        return bare.startsWith("gemini-2.5") ||
            bare.startsWith("gemini-3") ||
            bare.startsWith("gemini-2.0-flash-thinking")
    }

    internal fun isNativeThinkingModel(model: String): Boolean =
        SolAnyModelMasterEngine.supportsAnthropicExtendedThinking(model) || isGeminiThinkingModel(model)

    private fun supportsEffort(model: String): Boolean {
        if (SolProviderGateway.isDeepSeekFamilyTarget(model)) return SolProviderGateway.isAllowedDeepSeekModel(model)
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(model)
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
        if (SolProviderGateway.isDeepSeekFamilyTarget(model) && SolProviderGateway.isAllowedDeepSeekModel(model)) {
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

    // Align with SolAnyModelMasterEngine.resolveWireThinking for Flash and OpenAI Chat.
    // An empty fallback is the explicit retry without a rejected parameter.
    fun chatEffort(request: JsonObject, model: String, fallback: String): String? {
        if (fallback.isBlank() || !supportsEffort(model)) return null
        val turn = ((request["reasoning"] as? JsonObject)?.get("effort") as? JsonPrimitive)?.contentOrNull
        return when ((turn ?: fallback).trim().lowercase()) {
            "low" -> "low"
            "medium" -> "medium"
            "high", "xhigh", "max", "ultra" -> "high"
            "persistent" -> "high".takeIf { SolProviderGateway.canonicalAstraModelId(model) == "gpt-6.3-astra" }
            else -> null
        }
    }

    // CLI serializes a selected "none" effort as well. Unknown Responses
    // backends should receive their own default, with no reasoning parameter.
    fun nativeRequest(request: JsonObject, model: String, supportsReasoning: Boolean): JsonObject {
        val body = if (supportsReasoning) request else request - "reasoning"
        return JsonObject(body + ("model" to JsonPrimitive(model)))
    }

    // Unmodified OpenAI Codex 0.181.0-alpha.15 models-manager/{models.json,prompt.md}
    // ship only in the mobile edition. Native Responses models retain their
    // actual templates. The proxy adapter supplies the custom-model capabilities.
    fun install(
        home: File, model: String, effort: String, nativeResponses: Boolean,
        chatCompletions: Boolean, metadata: BundledMetadata = BundledMetadata(),
        nativeThinking: Boolean = false, readAsset: (String) -> String,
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
        )
        val built = buildEntry(spec, metadata, readAsset, overridePriority = false)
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
        val built = specs.map { spec -> buildEntry(spec, metadata, readAsset, overridePriority = true) }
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
    ): BuiltEntry {
        require(spec.slug.isNotBlank() && spec.slug.none { it.isISOControl() })
        require(spec.upstreamModel.isNotBlank() && spec.upstreamModel.none { it.isISOControl() })
        val model = spec.upstreamModel
        val upstream = if (!spec.nativeResponses) null else {
            // Match capabilities by canonical ID, but never rewrite a provider's
            // actual route (namespace, alias, case and variant suffix included).
            val canonical = SolProviderGateway.canonicalAstraModelId(model)
                ?: SolAnyModelMasterEngine.normalizeBareModelId(model)
            metadata.profileFor(canonical, readAsset)
        }
        val options = if ((spec.chatCompletions || spec.nativeResponses || spec.nativeThinking) && supportsEffort(model)) levels
            else mapOf("none" to "使用模型默认设置")
        val preferred = when (val value = spec.effort.trim().lowercase()) {
            "", "auto" -> "high"
            else -> value
        }
        val default = if (upstream != null) {
            val allowed = upstream.getValue("supported_reasoning_levels").jsonArray.map {
                it.jsonObject.getValue("effort").jsonPrimitive.content
            }
            when {
                preferred in allowed -> preferred
                preferred in setOf("max", "ultra") && "xhigh" in allowed -> "xhigh"
                else -> upstream.getValue("default_reasoning_level").jsonPrimitive.content
            }
        } else chatEffort(JsonObject(emptyMap()), model, preferred)?.takeIf { it in options } ?: options.keys.first()
        val entry = upstream?.let { profile ->
            buildJsonObject {
                for ((key, value) in profile) put(key, value)
                put("slug", spec.slug)
                if (spec.displayName.isNotBlank()) put("display_name", spec.displayName)
                if (overridePriority) put("priority", spec.priority)
                put("default_reasoning_level", default)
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
                put("model_messages", buildJsonObject { put("instructions_template", metadata.prompt(readAsset)) })
                put("shell_type", "unified_exec")
                put("supports_parallel_tool_calls", true)
                put("supports_reasoning_effort_updates", default != "none")
                if (SolAnyModelMasterEngine.isKnownVisionModel(model)) {
                    put("input_modalities", buildJsonArray { add(JsonPrimitive("text")); add(JsonPrimitive("image")) })
                }
                put("include_apps_usage_instructions", false)
                put("supports_reasoning_summary_parameter", default != "none")
                put("default_reasoning_summary", "none")
                put("support_verbosity", false)
                put("context_window", contextWindowFor(model))
                put("truncation_policy", buildJsonObject { put("mode", "bytes"); put("limit", 10_000) })
                put("experimental_supported_tools", JsonArray(emptyList()))
            }
        return BuiltEntry(
            json = entry,
            defaultEffort = default,
            supportsReasoning = upstream != null || "none" !in options,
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
