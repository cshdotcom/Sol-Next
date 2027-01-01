// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.auth.ModelServiceModel
import ai.sol.next.canvas.orbit.ManagedCapabilityTier.*
import ai.sol.next.canvas.orbit.ManagedModality.IMAGE
import ai.sol.next.canvas.orbit.ManagedModality.TEXT

/** Product groupings for the general chat picker. No benchmark scores are implied. */
internal enum class ManagedCapabilityTier { FLAGSHIP, ADVANCED, STANDARD, SPECIALIST, LIGHT, UNKNOWN }

internal enum class ManagedModality { TEXT, IMAGE, AUDIO, VIDEO }

/** Only verified routes are included. Missing modalities and a false tool flag mean unknown. */
internal data class ManagedCapabilities(
    val inputs: Set<ManagedModality> = emptySet(),
    val outputs: Set<ManagedModality> = emptySet(),
    val toolsVerified: Boolean = false,
)

private val unverified = ManagedCapabilities()
private val textAndTools = ManagedCapabilities(setOf(TEXT), setOf(TEXT), toolsVerified = true)

// Build 1129: only routes returning the expected colour sequence qualify for image input.
private val imageAndTools = textAndTools.copy(inputs = setOf(TEXT, IMAGE))

private data class ManagedProfile(
    val name: String,
    val tier: ManagedCapabilityTier,
    val position: Int,
    val capabilities: ManagedCapabilities,
)

// Build 1128 catalog.json + 上游型号与实测结果.csv: 38 exact chat routes completed both
// text streaming and tool calls through the gateway. The legacy assistant was outside that run.
// Keep aliases explicit. A family name, a provider spec or a media endpoint cannot certify a route.
private val managedProfiles = buildMap<String, ManagedProfile> {
    fun add(tier: ManagedCapabilityTier, id: String, name: String, verified: ManagedCapabilities) {
        put(id, ManagedProfile(name, tier, size, verified))
    }

    // Current top lines first. Within a tier use a fixed presentation order and newer
    // versions of each line first, independent of the price and the promotional flag.
    add(FLAGSHIP, "go-gpt-6.3-astra", "GPT-6.3 Astra", textAndTools)
    add(FLAGSHIP, "go-claude-opus-5-5", "Claude Opus 5.5", imageAndTools)
    add(FLAGSHIP, "go-claude-fable-5-1", "Claude Fable 5.1", imageAndTools)
    add(FLAGSHIP, "go-grok-4.7", "Grok 4.7", imageAndTools)
    add(FLAGSHIP, "go-grok-4.7-latest", "Grok 4.7 Latest", textAndTools)
    add(FLAGSHIP, "go-kimi-k3.1-pro", "Kimi K3.1 Pro", textAndTools)
    add(FLAGSHIP, "go-qwen4-max", "Qwen 4 Max", imageAndTools)
    add(FLAGSHIP, "go-glm-5.4", "GLM 5.4", textAndTools)
    add(FLAGSHIP, "go-minimax-m4", "MiniMax M4", imageAndTools)

    add(ADVANCED, "go-gpt-6.2-astra", "GPT-6.2 Astra", textAndTools)
    add(ADVANCED, "go-gpt-6.2-sol", "GPT-6.2 Sol", textAndTools)
    add(ADVANCED, "go-gpt-6-astra", "GPT-6 Astra", textAndTools)
    add(ADVANCED, "go-claude-opus-5", "Claude Opus 5", imageAndTools)
    add(ADVANCED, "go-claude-fable-5", "Claude Fable 5", imageAndTools)
    add(ADVANCED, "go-claude-sonnet-5-5", "Claude Sonnet 5.5", imageAndTools)
    add(ADVANCED, "go-grok-4.6", "Grok 4.6", imageAndTools)
    add(ADVANCED, "go-kimi-k3-1", "Kimi K3 1", imageAndTools)
    add(ADVANCED, "go-qwen3.8-max", "Qwen 3.8 Max", imageAndTools)

    add(STANDARD, "go-gpt-6.1-sol", "GPT-6.1 Sol", textAndTools)
    add(STANDARD, "go-gpt-6.1-terra", "GPT-6.1 Terra", imageAndTools)
    add(STANDARD, "go-gpt-6-sol", "GPT-6 Sol", textAndTools)
    add(STANDARD, "go-gpt-5.6-sol", "GPT-5.6 Sol", textAndTools)
    add(STANDARD, "go-gpt-5.6-terra", "GPT-5.6 Terra", textAndTools)
    add(STANDARD, "go-claude-opus-4-8", "Claude Opus 4.8", textAndTools)
    add(STANDARD, "go-claude-opus-4-7", "Claude Opus 4.7", textAndTools)
    add(STANDARD, "go-claude-opus-4-6", "Claude Opus 4.6", imageAndTools)
    add(STANDARD, "go-claude-sonnet-5", "Claude Sonnet 5", imageAndTools)
    add(STANDARD, "go-claude-sonnet-4-6", "Claude Sonnet 4.6", textAndTools)
    add(STANDARD, "go-grok-4.5", "Grok 4.5", imageAndTools)
    add(STANDARD, "go-grok-4.5-latest", "Grok 4.5 Latest", textAndTools)
    add(STANDARD, "go-grok-latest", "Grok Latest", textAndTools)
    add(STANDARD, "go-kimi-k3", "Kimi K3", imageAndTools)

    add(SPECIALIST, "go-grok-4.7-build-fast", "Grok 4.7 Build Fast", imageAndTools)
    add(SPECIALIST, "go-codex-auto-review", "Codex Auto Review", textAndTools)

    add(LIGHT, "go-claude-haiku-5-5", "Claude Haiku 5.5", imageAndTools)
    add(LIGHT, "go-glm-5.3-flashx", "GLM 5.3 Flashx", imageAndTools)
    add(LIGHT, "go-glm-5.3-flash", "GLM 5.3 Flash", textAndTools)
    add(LIGHT, "go-qwen3.8-flash", "Qwen 3.8 Flash", imageAndTools)
    add(LIGHT, "go-assistant", "DeepSeek V4.1 Flash 1214", unverified)
}

private val ModelServiceModel.profile: ManagedProfile?
    get() = managedProfiles[id]?.takeIf { displayName.equals(it.name, ignoreCase = true) }

internal val ModelServiceModel.capabilityTier: ManagedCapabilityTier
    get() = profile?.tier ?: UNKNOWN

internal fun ModelServiceModel.managedCapabilities(): ManagedCapabilities =
    if (canChoose) profile?.capabilities ?: unverified else unverified

/** Stable for unclassified rows. Never filter, auto-select, or reorder the server's own list in place. */
internal fun List<ModelServiceModel>.rankedByCapability(): List<ModelServiceModel> =
    sortedWith(compareByDescending<ModelServiceModel> { it.canChoose }
        .thenBy { it.capabilityTier }
        .thenBy { it.profile?.position ?: Int.MAX_VALUE })
