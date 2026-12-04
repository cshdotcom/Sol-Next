/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import ai.sol.next.core.agent.SolSensitiveGuard
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * **200-Step Hierarchical Receding-Horizon Lookahead Planner (MPC)** for `sol-core`.
 *
 * Mirrors the compiled Rust `sol-grounding::horizon_planner::HorizonPlanGraph` architecture:
 *  - **Macro Horizon (up to 256 steps)**: Persistent externalized DAG of typed [HorizonStep]s
 *    kept outside the LLM's sliding context window so long 50..200-step workflows NEVER suffer
 *    context amnesia.
 *  - **Meso Speculative Window (4..8 steps)**: Extracts contiguous same-app L0/L1/L2 steps for
 *    sub-100ms/step execution while stopping cleanly before any payment confirmation gate,
 *    L3 precision barrier, unresolved dependency, or fallback target.
 *  - **Micro Deviation & Oscillation Recovery**: Detects true failure oscillation (`A->B->A->B`
 *    or repeated failures on the same step/screen) in O(1) without false-positiving on normal
 *    repeated list/hub revisits during 200-step batch loops, and performs surgical localized
 *    subtree replanning ([spliceLocalizedReplan]) preserving all downstream steps.
 */
class SolHorizonLookaheadPlanner(
    val goal: String,
    val hardConstraints: List<String> = emptyList(),
    initialSteps: List<HorizonStep>,
) {
    companion object {
        const val MAX_HORIZON_STEPS = 256
        const val DEFAULT_SPECULATIVE_WINDOW = 6

        /**
         * Builds a deterministic multi-phase horizon plan directly from structured macro phases
         * or bullet steps (supports up to 256 steps) and automatically tags payment-gated steps
         * via [SolSensitiveGuard] Deny-First inspection.
         */
        fun fromActionPlan(
            goal: String,
            hardConstraints: List<String>,
            rawSteps: List<HorizonStep>,
        ): SolHorizonLookaheadPlanner {
            val policy = SolSensitiveGuard.SensitivePolicy.paymentOnly()
            val sanitized = rawSteps.take(MAX_HORIZON_STEPS).mapIndexed { idx, st ->
                val payHit = SolSensitiveGuard.evaluateAction(
                    toolName = "ui_click",
                    actionText = st.actionSummary,
                    screenText = "${st.preconditionScreenHint} ${st.expectedPostcondition}",
                    policy = policy,
                )
                val needsPayment = st.requiresPaymentGate ||
                    (payHit != null && payHit.category == SolSensitiveGuard.SensitiveCategory.PAYMENT)
                st.copy(
                    index = idx,
                    requiresPaymentGate = needsPayment,
                )
            }
            return SolHorizonLookaheadPlanner(goal, hardConstraints, sanitized)
        }
    }

    @Serializable
    enum class StepTier {
        @SerialName("fast_path_l0") FAST_PATH_L0,
        @SerialName("playbook_l1") PLAYBOOK_L1,
        @SerialName("micro_macro_l2") MICRO_MACRO_L2,
        @SerialName("precision_l3") PRECISION_L3,
    }

    @Serializable
    enum class StepStatus {
        @SerialName("pending") PENDING,
        @SerialName("active") ACTIVE,
        @SerialName("verified") VERIFIED,
        @SerialName("failed") FAILED,
        @SerialName("skipped") SKIPPED,
        @SerialName("replanned") REPLANNED,
    }

    @Serializable
    enum class ReplanReason {
        @SerialName("on_track") ON_TRACK,
        @SerialName("postcondition_mismatch") POSTCONDITION_MISMATCH,
        @SerialName("unexpected_modal_or_drift") UNEXPECTED_MODAL_OR_DRIFT,
        @SerialName("oscillation_loop_detected") OSCILLATION_LOOP_DETECTED,
        @SerialName("payment_gate_pause") PAYMENT_GATE_PAUSE,
        @SerialName("blocked_by_dependency") BLOCKED_BY_DEPENDENCY,
        @SerialName("horizon_completed") HORIZON_COMPLETED,
    }

    @Serializable
    data class HorizonStep(
        val index: Int,
        @SerialName("phase_id") val phaseId: String = "p0",
        val tier: StepTier = StepTier.MICRO_MACRO_L2,
        @SerialName("app_key") val appKey: String = "android",
        @SerialName("action_summary") val actionSummary: String,
        @SerialName("precondition_screen_hint") val preconditionScreenHint: String = "",
        @SerialName("expected_postcondition") val expectedPostcondition: String = "",
        @SerialName("fallback_step_index") val fallbackStepIndex: Int? = null,
        @SerialName("depends_on") val dependsOn: List<Int> = emptyList(),
        @SerialName("requires_payment_gate") val requiresPaymentGate: Boolean = false,
        val status: StepStatus = StepStatus.PENDING,
        val attempts: Int = 0,
    )

    @Serializable
    data class LookaheadDecision(
        val reason: ReplanReason,
        val cursor: Int,
        @SerialName("remaining_steps") val remainingSteps: Int,
        @SerialName("speculative_batch") val speculativeBatch: List<Int>,
        @SerialName("fallback_target") val fallbackTarget: Int?,
    )

    private val steps = ArrayList<HorizonStep>(initialSteps.size.coerceAtMost(MAX_HORIZON_STEPS))
    private val failureFingerprints = ArrayDeque<Pair<Long, Int>>(24)
    private val failureStepScreenCounts = HashMap<Pair<Int, Long>, Int>()

    var cursor: Int = 0
        private set

    init {
        val capped = initialSteps.take(MAX_HORIZON_STEPS)
        val total = capped.size
        capped.forEachIndexed { idx, s ->
            val cleanDeps = s.dependsOn.filter { it in 0 until total && it < idx }.distinct()
            val cleanFb = s.fallbackStepIndex?.takeIf { it in 0 until total && it != idx }
            steps += s.copy(index = idx, dependsOn = cleanDeps, fallbackStepIndex = cleanFb)
        }
        cursor = nextPendingIndex() ?: steps.size
    }

    fun totalSteps(): Int = steps.size

    fun snapshotSteps(): List<HorizonStep> = steps.toList()

    fun remainingSteps(): Int = steps.count { it.status == StepStatus.PENDING || it.status == StepStatus.ACTIVE }

    fun verifiedSteps(): Int = steps.count { it.status == StepStatus.VERIFIED }

    /**
     * Computes the next contiguous speculative micro-macro batch (up to [windowSize] steps),
     * stopping cleanly before any payment gate, L3 precision step, cross-app switch, unresolved
     * dependency, or fallback target of an earlier step in the same batch.
     */
    fun nextSpeculativeBatch(windowSize: Int = DEFAULT_SPECULATIVE_WINDOW): LookaheadDecision {
        val cap = windowSize.coerceIn(1, 12)
        val rem = remainingSteps()
        val firstIdx = nextPendingIndex()
        if (firstIdx == null) {
            return if (rem == 0) {
                LookaheadDecision(ReplanReason.HORIZON_COMPLETED, steps.size, 0, emptyList(), null)
            } else {
                LookaheadDecision(ReplanReason.BLOCKED_BY_DEPENDENCY, cursor, rem, emptyList(), null)
            }
        }

        val first = steps[firstIdx]
        if (first.requiresPaymentGate) {
            return LookaheadDecision(ReplanReason.PAYMENT_GATE_PAUSE, firstIdx, rem, listOf(firstIdx), null)
        }

        val batch = ArrayList<Int>(cap).apply { add(firstIdx) }
        val reservedFallbacks = HashSet<Int>().apply { first.fallbackStepIndex?.let(::add) }
        val baseApp = first.appKey

        if (first.tier != StepTier.PRECISION_L3) {
            for (idx in (firstIdx + 1) until steps.size) {
                if (batch.size >= cap) break
                val st = steps[idx]
                if (st.status != StepStatus.PENDING) continue
                if (idx in reservedFallbacks) break
                if (st.requiresPaymentGate || st.tier == StepTier.PRECISION_L3 || st.appKey != baseApp) break
                val depsOk = st.dependsOn.all { d ->
                    d in steps.indices && (steps[d].status == StepStatus.VERIFIED || d in batch)
                }
                if (!depsOk) break
                batch += idx
                st.fallbackStepIndex?.let(reservedFallbacks::add)
            }
        }

        return LookaheadDecision(
            reason = ReplanReason.ON_TRACK,
            cursor = firstIdx,
            remainingSteps = rem,
            speculativeBatch = batch,
            fallbackTarget = first.fallbackStepIndex,
        )
    }

    /**
     * Records observed post-step screen hash and postcondition outcome.
     * Tracks oscillation ONLY on failed/stalled observations (and per-step `(stepIndex, hash)` counts)
     * so returning to a hub/list screen dozens of times across a 200-step batch job NEVER false-positives!
     */
    fun recordStepOutcome(
        stepIndex: Int,
        postScreenHash: Long,
        postconditionMatched: Boolean,
    ): LookaheadDecision {
        if (stepIndex !in steps.indices) return nextSpeculativeBatch()
        val prev = steps[stepIndex]
        val nextAttempts = (prev.attempts + 1).coerceAtMost(255)

        if (postconditionMatched) {
            steps[stepIndex] = prev.copy(status = StepStatus.VERIFIED, attempts = nextAttempts)
            failureFingerprints.clear()
            cursor = nextPendingIndex() ?: steps.size
            return nextSpeculativeBatch()
        }

        val key = stepIndex to postScreenHash
        val failCnt = (failureStepScreenCounts[key] ?: 0) + 1
        failureStepScreenCounts[key] = failCnt
        if (failureFingerprints.size >= 24) failureFingerprints.removeFirst()
        failureFingerprints.addLast(postScreenHash to stepIndex)

        steps[stepIndex] = prev.copy(status = StepStatus.FAILED, attempts = nextAttempts)
        val oscillating = failCnt >= 4 || hasAbFailureOscillation()
        val reason = if (oscillating) {
            ReplanReason.OSCILLATION_LOOP_DETECTED
        } else {
            ReplanReason.POSTCONDITION_MISMATCH
        }
        return LookaheadDecision(
            reason = reason,
            cursor = stepIndex,
            remainingSteps = remainingSteps(),
            speculativeBatch = emptyList(),
            fallbackTarget = prev.fallbackStepIndex,
        )
    }

    /**
     * Surgical localized replanning: replaces ONLY `[replaceStart, replaceEndExclusive)` while
     * preserving all verified history and all remaining downstream steps up to step 200+, cleanly
     * remapping ALL `dependsOn` and `fallbackStepIndex` indices across the entire DAG.
     */
    fun spliceLocalizedReplan(
        replaceStart: Int,
        replaceEndExclusive: Int,
        replacement: List<HorizonStep>,
    ): LookaheadDecision {
        val s = replaceStart.coerceIn(0, steps.size)
        val e = replaceEndExclusive.coerceIn(s, steps.size)
        val oldLen = e - s
        val maxInsert = (MAX_HORIZON_STEPS - (steps.size - oldLen)).coerceAtLeast(0)
        val trimmedReplacement = replacement.take(maxInsert)
        val newLen = trimmedReplacement.size
        val delta = newLen - oldLen

        val lastVerifiedBefore = (0 until s).lastOrNull { steps[it].status == StepStatus.VERIFIED }

        val updated = ArrayList<HorizonStep>((steps.size + delta).coerceAtMost(MAX_HORIZON_STEPS))
        for (i in 0 until s) updated += steps[i]
        for (r in trimmedReplacement) updated += r
        for (i in e until steps.size) updated += steps[i]

        val total = updated.size
        fun remapIndex(oldIdx: Int, insideReplacementTarget: Int?): Int? = when {
            oldIdx >= e -> (oldIdx + delta).takeIf { it in 0 until total }
            oldIdx >= s -> insideReplacementTarget?.takeIf { it in 0 until total }
            else -> oldIdx.takeIf { it in 0 until total }
        }

        val downstreamRewire = if (newLen > 0) s + newLen - 1 else lastVerifiedBefore

        steps.clear()
        updated.forEachIndexed { idx, st ->
            val mappedDeps = when {
                idx >= s + newLen -> st.dependsOn.mapNotNull { remapIndex(it, downstreamRewire) }
                    .filter { it != idx }.distinct()
                idx in s until (s + newLen) -> st.dependsOn.filter { it in 0 until idx }.distinct()
                else -> st.dependsOn.filter { it in 0 until total && it != idx }.distinct()
            }
            val mappedFb = st.fallbackStepIndex?.let { remapIndex(it, null) }?.takeIf { it != idx }
            steps += st.copy(index = idx, dependsOn = mappedDeps, fallbackStepIndex = mappedFb)
        }

        failureFingerprints.clear()
        failureStepScreenCounts.clear()
        cursor = nextPendingIndex() ?: steps.size
        return nextSpeculativeBatch()
    }

    /**
     * Compact `<= 240`-char prompt digest injected into LLM context so long 50..200-step tasks
     * always know exact macro progress, active speculative window, and remaining payment gates
     * without blowing up the token window.
     */
    fun formatCompactPromptDigest(maxChars: Int = 240): String {
        val dec = nextSpeculativeBatch()
        val done = verifiedSteps()
        val total = totalSteps()
        val activeSummary = dec.speculativeBatch
            .take(3)
            .mapNotNull { idx -> steps.getOrNull(idx)?.let { "#${idx + 1}:${it.actionSummary.take(20)}" } }
            .joinToString(" -> ")
        val constraints = if (hardConstraints.isEmpty()) "" else " | 约束:${hardConstraints.joinToString(";").take(48)}"
        return "[MPC远视规划 $done/$total | ${dec.reason.name} | 窗口:$activeSummary$constraints]".take(maxChars)
    }

    private fun nextPendingIndex(): Int? = steps.indices.firstOrNull { idx ->
        val st = steps[idx]
        (st.status == StepStatus.PENDING || st.status == StepStatus.ACTIVE) &&
            st.dependsOn.all { d -> d in steps.indices && steps[d].status == StepStatus.VERIFIED }
    }

    private fun hasAbFailureOscillation(): Boolean {
        val n = failureFingerprints.size
        if (n < 4) return false
        val a1 = failureFingerprints[n - 4].first
        val b1 = failureFingerprints[n - 3].first
        val a2 = failureFingerprints[n - 2].first
        val b2 = failureFingerprints[n - 1].first
        return a1 == a2 && b1 == b2 && a1 != b1
    }
}
