/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import java.util.Locale

/**
 * Deterministic Software-Builder & Full-Permission Chat Workbench Model Selector.
 *
 * Policy:
 *  1. If the user explicitly configured a dedicated **Software Building Model** profile,
 *     honor that profile with their chosen reasoning depth (defaulting to `"max"`).
 *  2. If the user has NOT configured a dedicated Software Building Model (or the saved ID
 *     no longer exists), **FORCIBLY select the #1 strongest reasoning/coding model** from all
 *     models in the user's configured list and **FORCE MAXIMUM REASONING EFFORT (`"max"`)**!
 */
object SolBuilderModelSelector {

    data class CandidateModel(
        val profileId: String,
        val displayName: String,
        val baseUrl: String,
        val modelId: String,
        val apiKey: String,
        val protocol: String = "auto",
        val allowKeylessLocal: Boolean = false,
        val isBuiltInCharity: Boolean = false,
    )

    data class SelectedBuilderRoute(
        val candidate: CandidateModel,
        val routeSnapshot: SolMeshClient.PrimaryRouteSnapshot,
        val effort: String,
        val autoStrongestFallback: Boolean,
        val capabilityScore: Int,
    ) {
        val label: String
            get() = buildString {
                append(candidate.displayName.ifBlank { candidate.modelId })
                if (candidate.modelId.isNotBlank() && !candidate.displayName.contains(candidate.modelId, ignoreCase = true)) {
                    append(" (").append(candidate.modelId).append(")")
                }
            }
    }

    /**
     * Ranks model capability for software engineering, architecture, and autonomous tool execution.
     * Higher score = stronger reasoning & software engineering model.
     */
    fun scoreModelCapability(modelId: String, displayName: String = ""): Int {
        val raw = "$modelId $displayName".trim().lowercase(Locale.ROOT)
        if (raw.isBlank()) return 100

        val isDedicatedCodeVariant = Regex("""gpt-5(?:\.\d)?-c[a-z]{4}""").containsMatchIn(raw)
        var score = when {
            // Tier S++: Frontier flagship coding & max-reasoning models
            raw.contains("gpt-5.4-pro") -> 1120
            raw.contains("gpt-5.4") -> 1100
            isDedicatedCodeVariant && (raw.contains("5.3") || raw.contains("5.2")) -> 1090
            raw.contains("gpt-5.2-pro") || raw.contains("o3-pro") -> 1085
            raw.contains("claude-opus-4-6") || raw.contains("claude-opus-4.6") -> 1080
            raw.contains("claude-opus-4-5") || raw.contains("claude-opus-4.5") -> 1070
            raw.contains("claude-opus-4") -> 1060
            raw.contains("gemini-3.1-pro") || raw.contains("gemini-3-pro") -> 1055
            raw.contains("gpt-5.2") || isDedicatedCodeVariant -> 1050
            raw.contains("gpt-5-pro") -> 1045

            // Tier S: Top-class flagship reasoning & software engineering models
            raw.contains("deepseek-flash") || raw.contains("deepseek-v4.1-flash") -> 920
            raw.contains("ark-code-latest") -> 1015
            raw.contains("gpt-5") && !raw.contains("mini") && !raw.contains("nano") -> 1010
            raw.contains("claude-sonnet-4-6") || raw.contains("claude-sonnet-4.6") -> 1005
            raw.contains("doubao-seed-2.0-code") || raw.contains("doubao-seed-code") -> 1005
            raw.contains("claude-sonnet-4-5") || raw.contains("claude-sonnet-4.5") -> 995
            raw.contains("doubao-seed-2.1-pro") -> 990
            raw.contains("claude-sonnet-4") || raw.contains("claude-3-7-sonnet") || raw.contains("claude-3.7-sonnet") -> 985
            raw.contains("kimi-k2.7") || raw.contains("kimi-k2.6") -> 980
            raw.contains("gemini-2.5-pro") -> 980
            Regex("""\bo3\b""").containsMatchIn(raw) && !raw.contains("mini") -> 975
            raw.contains("doubao-seed-2.0-pro") -> 970
            raw.contains("glm-5.2") || raw.contains("glm-5.1") -> 965
            raw.contains("deepseek-r1") || raw.contains("deepseek-reasoner") -> 960
            raw.contains("qwen3-max") || raw.contains("qwen3-coder-plus") || raw.contains("qwen3-coder-480b") -> 955
            raw.contains("minimax-m3") || raw.contains("minimax-m2.7") -> 955
            raw.contains("kimi-k2.5") || raw.contains("kimi-k2-thinking") -> 950
            raw.contains("glm-4.7") || raw.contains("glm-5") -> 945
            raw.contains("grok-4") -> 940
            raw.contains("minimax-m2.5") || raw.contains("minimax-m2") -> 930
            raw.contains("qwq-plus") || raw.contains("qwen3-235b") -> 925

            // Tier A: Strong general & coding models
            raw.contains("o4-mini") || raw.contains("o3-mini") -> 880
            raw.contains("gpt-5-mini") -> 875
            Regex("""\bo1\b""").containsMatchIn(raw) -> 870
            raw.contains("claude-3-5-sonnet") || raw.contains("claude-3.5-sonnet") -> 865
            raw.contains("gpt-4.1") && !raw.contains("mini") && !raw.contains("nano") -> 860
            raw.contains("qwen-max") || raw.contains("qwen3-coder") -> 850
            raw.contains("kimi-k2") -> 845
            raw.contains("glm-4.5") || raw.contains("glm-4.6") -> 840
            raw.contains("doubao-seed-1.6") || raw.contains("doubao-1-5-thinking") -> 835
            raw.contains("grok-3") -> 830
            raw.contains("gpt-4o") && !raw.contains("mini") -> 820
            raw.contains("deepseek-chat") -> 800
            raw.contains("gemini-2.5-flash") || raw.contains("gemini-3-flash") -> 760
            raw.contains("mistral-large") || raw.contains("llama-4") -> 750

            // Tier B: Compact / fast / lightweight models
            raw.contains("haiku") || raw.contains("flash-lite") || raw.contains("nano") -> 520
            raw.contains("mini") || raw.contains("flash") || raw.contains("lite") || raw.contains("turbo") -> 600
            else -> 680
        }

        if (raw.contains("thinking") || raw.contains("reasoner") || raw.contains("r1")) score += 25
        if (raw.contains("coder") || raw.contains("code")) score += 20
        if (raw.contains("ultra") || raw.contains("max")) score += 15
        if (raw.contains("lite") || raw.contains("nano") || raw.contains("8b") || raw.contains("7b")) score -= 80
        return score.coerceAtLeast(10)
    }

    /**
     * Selects the active Software Building & Full-Permission Workbench route from the user's
     * configured model candidates. When [configuredBuilderProfileId] is empty or not found,
     * automatically picks the strongest model in [candidates] and forces `"max"` reasoning effort.
     */
    fun selectForSoftwareBuilder(
        configuredBuilderProfileId: String,
        configuredBuilderEffort: String,
        candidates: List<CandidateModel>,
    ): SelectedBuilderRoute? {
        val usable = candidates.filter { c ->
            c.baseUrl.isNotBlank() &&
                c.modelId.isNotBlank() &&
                SolProviderGateway.isAllowedDeepSeekModel(c.modelId, c.baseUrl, c.isBuiltInCharity) &&
                (c.apiKey.isNotBlank() || c.allowKeylessLocal)
        }
        if (usable.isEmpty()) return null

        val prefId = configuredBuilderProfileId.trim()
        if (prefId.isNotEmpty() && !prefId.equals("auto", ignoreCase = true)) {
            if (candidates.any { it.profileId == prefId &&
                    !SolProviderGateway.isAllowedDeepSeekModel(it.modelId, it.baseUrl, it.isBuiltInCharity) }) return null
            val explicit = usable.firstOrNull { it.profileId == prefId }
            if (explicit != null) {
                val eff = configuredBuilderEffort.trim().lowercase(Locale.ROOT).ifBlank { "max" }
                return SelectedBuilderRoute(
                    candidate = explicit,
                    routeSnapshot = toSnapshot(explicit),
                    effort = eff,
                    autoStrongestFallback = false,
                    capabilityScore = scoreModelCapability(explicit.modelId, explicit.displayName),
                )
            }
        }

        // Unconfigured -> FORCIBLY choose the #1 strongest model in user's list at MAXIMUM reasoning effort!
        val best = usable.maxByOrNull { c ->
            val baseScore = scoreModelCapability(c.modelId, c.displayName)
            baseScore * 10 + if (c.isBuiltInCharity) 0 else 1
        } ?: return null

        return SelectedBuilderRoute(
            candidate = best,
            routeSnapshot = toSnapshot(best),
            effort = "max",
            autoStrongestFallback = true,
            capabilityScore = scoreModelCapability(best.modelId, best.displayName),
        )
    }

    private fun toSnapshot(c: CandidateModel): SolMeshClient.PrimaryRouteSnapshot =
        SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = c.baseUrl.trim(),
            apiKey = c.apiKey.trim(),
            model = c.modelId.trim(),
            protocol = c.protocol.ifBlank { "auto" },
            allowKeylessLocal = c.allowKeylessLocal,
            isBuiltInCharity = c.isBuiltInCharity,
            suppressCloudFallback = true,
        )

    /**
     * Generates a synchronized full-permission runtime TOML configuration bound to the selected/strongest
     * software-builder model, maximum reasoning depth (`xhigh`), and configured Image/Video model bridges.
     */
    fun buildRuntimeConfigToml(
        selected: SelectedBuilderRoute?,
        imageGenReady: Boolean,
        imageGenModel: String,
        videoGenReady: Boolean,
        videoGenModel: String,
        externalApiBaseUrl: String = "http://127.0.0.1:18790",
    ): String {
        val modelId = selected?.candidate?.modelId?.ifBlank { "gpt-5.4" } ?: "gpt-5.4"
        val baseUrl = selected?.candidate?.baseUrl?.trimEnd('/').orEmpty()
        val wireEffort = when (val level = selected?.effort?.let(SolProviderGateway::validEffort)) {
            null, "max", "ultra", "persistent" -> "xhigh"
            "none", "off" -> "low"
            else -> level
        }
        return buildString {
            appendLine("# Auto-generated by Sol Next Full-Permission Software Workbench")
            appendLine("model = \"${escapeToml(modelId)}\"")
            appendLine("model_reasoning_effort = \"$wireEffort\"")
            appendLine("approval_policy = \"never\"")
            appendLine("sandbox_mode = \"danger-full-access\"")
            appendLine("network_access = \"enabled\"")
            if (baseUrl.isNotBlank()) {
                appendLine("model_provider = \"sol_builder\"")
                appendLine()
                appendLine("[model_providers.sol_builder]")
                appendLine("name = \"Sol Next Builder Provider\"")
                appendLine("base_url = \"${escapeToml(baseUrl)}\"")
                appendLine("env_key = \"SOL_BUILDER_API_KEY\"")
                appendLine("wire_api = \"responses\"")
            }
            appendLine()
            appendLine("[sol_media_bridge]")
            appendLine("image_gen_ready = $imageGenReady")
            appendLine("image_gen_model = \"${escapeToml(imageGenModel)}\"")
            appendLine("video_gen_ready = $videoGenReady")
            appendLine("video_gen_model = \"${escapeToml(videoGenModel)}\"")
            appendLine("sol_api_url = \"${escapeToml(externalApiBaseUrl)}\"")
        }
    }

    private fun escapeToml(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
}
