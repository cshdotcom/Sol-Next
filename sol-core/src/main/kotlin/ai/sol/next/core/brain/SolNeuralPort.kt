/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.brain

/**
 * 7-lobe biological neuromorphic brain regions mapped to the on-device
 * 112-neuron Izhikevich SNN + LiteRT NPU cognitive organs.
 */
enum class BrainLobe {
    THALAMUS,
    VISUAL_CORTEX,
    AMYGDALA,
    HIPPOCAMPUS,
    BASAL_GANGLIA,
    PREFRONTAL,
    CEREBELLUM,
}

data class ScreenPerception(
    val archetype: String,
    val popupProb: Double,
    val highRiskProb: Double,
    val cautionProb: Double,
    val confidence: Double,
    val latencyUs: Long,
    val backend: String,
)

data class BrainPulse(
    val riskLevel: String,
    val vitality: Double,
    val focus: Double,
    val curiosity: Double,
    val caution: Double,
    val coherence: Double,
    val gabaVeto: Double,
    val basalGoNoGo: Double,
    val spikeCount: Int,
    val lobeActivations: Map<BrainLobe, Float>,
    val latencyUs: Long,
    val backend: String,
)

/**
 * Clean JVM-safe port implemented by the Android LiteRT NPU + Rust 112-neuron SNN organism.
 * Enables `< 300 us` Amygdala GABA veto gating and live Dopamine R-STDP reinforcement inside `sol-core`.
 */
interface SolNeuralPort {
    fun perceiveScreen(
        pkg: String,
        summary: String,
        elementCount: Int,
        clickableCount: Int,
        editableCount: Int,
        treePoor: Boolean,
    ): ScreenPerception?

    fun pulseBrain(
        pkg: String,
        treePoor: Boolean,
        riskCode: Int,
        hasReflex: Boolean,
    ): BrainPulse?

    fun scoreSelector(expected: String, candidate: String): Double?

    fun deliverReward(reward: Float) {}
}

/**
 * Process-wide volatile registry so on-device neural organs and JVM orchestrators can wire cleanly.
 */
object SolNeuralRegistry {
    @Volatile
    var port: SolNeuralPort? = null
}
