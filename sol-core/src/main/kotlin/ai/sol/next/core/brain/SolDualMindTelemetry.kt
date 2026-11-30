/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DualMindMode {
    IDLE,
    SYSTEM0_SKILL,
    CONCURRENT_DUAL_MIND,
    FAST_VLA,
    SLOW_DEEPSEEK,
    SAFETY_VETO,
    MICRO_HEAL,
}

data class SolBrainSnapshot(
    val mode: DualMindMode = DualMindMode.IDLE,
    val activeApp: String = "",
    val lastDecision: String = "",
    val system1FastActive: Boolean = false,
    val system2SlowActive: Boolean = false,
    val fastMotorAction: String = "",
    val slowThoughtFocus: String = "",
    val parallelOverlaps: Long = 0L,
    val fastAutonomousSteps: Long = 0L,
    val vlaFastHits: Long = 0L,
    val popupsDismissed: Long = 0L,
    val safetyVetoes: Long = 0L,
    val parallelMsSaved: Long = 0L,
    val totalSteps: Long = 0L,
    val successfulSteps: Long = 0L,
    val activeLobe: BrainLobe = BrainLobe.PREFRONTAL,
    val lobeActivations: Map<BrainLobe, Float> = emptyMap(),
    val activeEngines: List<String> = emptyList(),
    val backgroundDisplayActive: Boolean = false,
    val updatedAtMs: Long = 0L,
) {
    val concurrentOverlapActive: Boolean
        get() = system1FastActive && system2SlowActive

    val stepAccuracyPct: Int
        get() = if (totalSteps <= 0L) 100 else ((successfulSteps * 100L) / totalSteps).toInt().coerceIn(0, 100)
}

/**
 * Real-time live telemetry hub for Sol-Next's Simultaneous Fast/Slow Dual-Mind Engine.
 * Collect [snapshot] in Compose UI (`SolBrainCockpitScreen`, `SolVirtualPhonePip`, `SolCapsuleOverlay`).
 */
class SolDualMindTelemetry(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _snapshot = MutableStateFlow(SolBrainSnapshot())
    val snapshot: StateFlow<SolBrainSnapshot> = _snapshot.asStateFlow()

    fun setFastLane(
        active: Boolean,
        action: String = "",
        activeApp: String = "",
        engines: List<String> = emptyList(),
        lobe: BrainLobe? = null,
    ) {
        val now = clock()
        _snapshot.update { cur ->
            val nextMode = when {
                active && cur.system2SlowActive -> DualMindMode.CONCURRENT_DUAL_MIND
                active -> DualMindMode.FAST_VLA
                cur.system2SlowActive -> DualMindMode.SLOW_DEEPSEEK
                cur.mode == DualMindMode.SAFETY_VETO || cur.mode == DualMindMode.SYSTEM0_SKILL -> cur.mode
                else -> DualMindMode.IDLE
            }
            val targetLobe = lobe ?: if (active) BrainLobe.BASAL_GANGLIA else cur.activeLobe
            cur.copy(
                mode = nextMode,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                system1FastActive = active,
                fastMotorAction = if (active) action.take(120) else "",
                activeLobe = targetLobe,
                lobeActivations = if (active) activateLobe(cur.lobeActivations, targetLobe, 0.88f) else cur.lobeActivations,
                activeEngines = if (engines.isNotEmpty()) engines else cur.activeEngines,
                updatedAtMs = now,
            )
        }
    }

    fun setSlowLane(
        active: Boolean,
        focus: String = "",
        activeApp: String = "",
        engines: List<String> = emptyList(),
        lobe: BrainLobe? = null,
    ) {
        val now = clock()
        _snapshot.update { cur ->
            val nextMode = when {
                active && cur.system1FastActive -> DualMindMode.CONCURRENT_DUAL_MIND
                active -> DualMindMode.SLOW_DEEPSEEK
                cur.system1FastActive -> DualMindMode.FAST_VLA
                cur.mode == DualMindMode.SAFETY_VETO || cur.mode == DualMindMode.SYSTEM0_SKILL -> cur.mode
                else -> DualMindMode.IDLE
            }
            val targetLobe = lobe ?: if (active) BrainLobe.PREFRONTAL else cur.activeLobe
            cur.copy(
                mode = nextMode,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                system2SlowActive = active,
                slowThoughtFocus = if (active) focus.take(120) else "",
                activeLobe = targetLobe,
                lobeActivations = if (active) activateLobe(cur.lobeActivations, targetLobe, 0.86f) else cur.lobeActivations,
                activeEngines = if (engines.isNotEmpty()) engines else cur.activeEngines,
                updatedAtMs = now,
            )
        }
    }

    fun recordParallelOverlap(
        fastAction: String,
        slowFocus: String,
        savedMs: Long,
        engines: List<String> = emptyList(),
        isVla: Boolean = false,
        isPopup: Boolean = false,
        activeApp: String = "",
        autonomousFastStep: Boolean = true,
    ) {
        val now = clock()
        val deltaMs = savedMs.coerceAtLeast(0L)
        _snapshot.update { cur ->
            val targetLobe = if (isPopup) BrainLobe.THALAMUS else if (isVla) BrainLobe.VISUAL_CORTEX else BrainLobe.BASAL_GANGLIA
            val mergedEngines = if (engines.isNotEmpty()) engines else cur.activeEngines
            cur.copy(
                mode = DualMindMode.CONCURRENT_DUAL_MIND,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                lastDecision = "思行并发 · $fastAction || $slowFocus".take(160),
                fastMotorAction = fastAction.take(120),
                slowThoughtFocus = slowFocus.take(120),
                parallelOverlaps = cur.parallelOverlaps + 1L,
                fastAutonomousSteps = cur.fastAutonomousSteps + if (autonomousFastStep) 1L else 0L,
                vlaFastHits = cur.vlaFastHits + if (isVla) 1L else 0L,
                popupsDismissed = cur.popupsDismissed + if (isPopup) 1L else 0L,
                parallelMsSaved = cur.parallelMsSaved + deltaMs,
                activeLobe = targetLobe,
                lobeActivations = activateLobe(
                    activateLobe(cur.lobeActivations, BrainLobe.PREFRONTAL, 0.82f),
                    targetLobe,
                    0.94f,
                ),
                activeEngines = mergedEngines,
                updatedAtMs = now,
            )
        }
    }

    fun recordVeto(
        reason: String,
        activeApp: String = "",
        lobeActivations: Map<BrainLobe, Float> = emptyMap(),
    ) {
        val now = clock()
        _snapshot.update { cur ->
            val mergedLobes = if (lobeActivations.isNotEmpty()) {
                mergeLobes(cur.lobeActivations, lobeActivations)
            } else {
                activateLobe(cur.lobeActivations, BrainLobe.AMYGDALA, 0.98f)
            }
            cur.copy(
                mode = DualMindMode.SAFETY_VETO,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                lastDecision = "杏仁核 GABA 拦截 · $reason".take(160),
                system1FastActive = false,
                fastMotorAction = "",
                safetyVetoes = cur.safetyVetoes + 1L,
                activeLobe = BrainLobe.AMYGDALA,
                lobeActivations = mergedLobes,
                updatedAtMs = now,
            )
        }
    }

    fun recordStep(
        decision: String,
        success: Boolean,
        mode: DualMindMode? = null,
        activeApp: String = "",
        engines: List<String> = emptyList(),
        lobe: BrainLobe? = null,
        lobeActivations: Map<BrainLobe, Float> = emptyMap(),
    ) {
        val now = clock()
        _snapshot.update { cur ->
            val nextMode = mode ?: cur.mode
            val targetLobe = lobe ?: lobeForMode(nextMode) ?: cur.activeLobe
            val nextLobes = when {
                lobeActivations.isNotEmpty() -> mergeLobes(cur.lobeActivations, lobeActivations)
                else -> activateLobe(cur.lobeActivations, targetLobe, if (success) 0.85f else 0.65f)
            }
            cur.copy(
                mode = nextMode,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                lastDecision = decision.take(160),
                totalSteps = cur.totalSteps + 1L,
                successfulSteps = cur.successfulSteps + if (success) 1L else 0L,
                activeLobe = targetLobe,
                lobeActivations = nextLobes,
                activeEngines = if (engines.isNotEmpty()) engines else cur.activeEngines,
                updatedAtMs = now,
            )
        }
    }

    fun recordPulse(
        pulse: BrainPulse,
        activeApp: String = "",
    ) {
        val now = clock()
        val dominant = pulse.lobeActivations.maxByOrNull { it.value }?.key
        _snapshot.update { cur ->
            cur.copy(
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                activeLobe = dominant ?: cur.activeLobe,
                lobeActivations = if (pulse.lobeActivations.isNotEmpty()) {
                    mergeLobes(cur.lobeActivations, pulse.lobeActivations)
                } else {
                    cur.lobeActivations
                },
                updatedAtMs = now,
            )
        }
    }

    fun setBackgroundDisplayActive(
        active: Boolean,
        activeApp: String = "",
    ) {
        val now = clock()
        _snapshot.update { cur ->
            cur.copy(
                backgroundDisplayActive = active,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                updatedAtMs = now,
            )
        }
    }

    fun resetRun(activeApp: String = "") {
        val now = clock()
        _snapshot.update { cur ->
            cur.copy(
                mode = DualMindMode.IDLE,
                activeApp = if (activeApp.isNotBlank()) activeApp else cur.activeApp,
                system1FastActive = false,
                system2SlowActive = false,
                fastMotorAction = "",
                slowThoughtFocus = "",
                updatedAtMs = now,
            )
        }
    }

    fun clearAll() {
        _snapshot.value = SolBrainSnapshot(updatedAtMs = clock())
    }

    private fun activateLobe(
        current: Map<BrainLobe, Float>,
        lobe: BrainLobe,
        intensity: Float,
    ): Map<BrainLobe, Float> {
        val clamped = if (intensity.isFinite()) intensity.coerceIn(0f, 1f) else 0f
        val updated = LinkedHashMap<BrainLobe, Float>(current.size + 1)
        for ((k, v) in current) {
            if (k != lobe) updated[k] = (v * 0.90f).coerceIn(0f, 1f)
        }
        updated[lobe] = clamped
        return updated
    }

    private fun mergeLobes(
        current: Map<BrainLobe, Float>,
        incoming: Map<BrainLobe, Float>,
    ): Map<BrainLobe, Float> {
        val updated = LinkedHashMap<BrainLobe, Float>(BrainLobe.entries.size)
        for ((k, v) in current) {
            updated[k] = (v * 0.85f).coerceIn(0f, 1f)
        }
        for ((k, v) in incoming) {
            updated[k] = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        }
        return updated
    }

    private fun lobeForMode(mode: DualMindMode): BrainLobe? = when (mode) {
        DualMindMode.IDLE -> null
        DualMindMode.SYSTEM0_SKILL -> BrainLobe.CEREBELLUM
        DualMindMode.CONCURRENT_DUAL_MIND -> BrainLobe.BASAL_GANGLIA
        DualMindMode.FAST_VLA -> BrainLobe.VISUAL_CORTEX
        DualMindMode.SLOW_DEEPSEEK -> BrainLobe.PREFRONTAL
        DualMindMode.SAFETY_VETO -> BrainLobe.AMYGDALA
        DualMindMode.MICRO_HEAL -> BrainLobe.HIPPOCAMPUS
    }

    companion object {
        val global = SolDualMindTelemetry()
    }
}
