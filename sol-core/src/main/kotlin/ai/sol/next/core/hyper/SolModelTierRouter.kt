/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

import java.util.Locale

/**
 * **Sol Next v9.5.0 — Fast/Slow Adaptive Model Tier Router**
 *
 * Dual-tier speed & intelligence architecture:
 *  - Smooth forward-progress turns stay in `FAST_FLASH` honoring the user's chosen speed lane
 *    for minimum TTFT and browser-like fluidity.
 *  - Dynamically escalates to `DEEP_PRO` (`high`/`max`, plus optional `strongModelAlias` if
 *    configured) ONLY when stalled, oscillating, recovering from a blocker, verifying goal completion,
 *    or synthesizing multi-agent results.
 *  - Auto-deescalates straight back to `FAST_FLASH` the instant forward progress resumes.
 */
object SolModelTierRouter {
    enum class Tier { FAST_FLASH, DEEP_PRO }

    data class RoutingDecision(
        val tier: Tier,
        val modelAlias: String,
        val reasoningEffort: String,
        val reason: String,
    )

    fun selectForStep(
        primaryModelAlias: String,
        strongModelAlias: String = "",
        baseEffort: String = "low",
        noChangeStreak: Int = 0,
        stallFuseStreak: Int = 0,
        oscillationDetected: Boolean = false,
        verifyNudges: Int = 0,
        isMultiAgentSynthesis: Boolean = false,
        forceLowestTaskThinking: Boolean = false,
        isGameMode: Boolean = false,
        gameStallStreak: Int = 0,
        allowStallEscalation: Boolean = false,
    ): RoutingDecision {
        val cleanBase = baseEffort.trim().lowercase(Locale.ROOT).ifEmpty { "low" }
        val needsDeep = isMultiAgentSynthesis ||
            noChangeStreak >= 1 ||
            stallFuseStreak >= 2 ||
            gameStallStreak >= 2 ||
            oscillationDetected ||
            verifyNudges > 0
        val severeStallEscalation = isMultiAgentSynthesis ||
            gameStallStreak >= 2 ||
            oscillationDetected ||
            stallFuseStreak >= 2 ||
            verifyNudges > 0 ||
            (allowStallEscalation && noChangeStreak >= 2)

        // Simple routine forward-progress turns stay at peak sub-second speed ("minimal"), while active
        // games use a tactical "low" baseline and genuine stalls/oscillation smoothly escalate to "high"!
        if (forceLowestTaskThinking && !isGameMode && !(allowStallEscalation && severeStallEscalation)) {
            return RoutingDecision(
                tier = Tier.FAST_FLASH,
                modelAlias = primaryModelAlias,
                reasoningEffort = "minimal",
                reason = "task_forced_lowest_thinking",
            )
        }

        if (needsDeep && (!isGameMode || severeStallEscalation)) {
            val chosenModel = strongModelAlias.trim().ifEmpty { primaryModelAlias }
            val chosenEffort = when (cleanBase) {
                "none", "off", "0", "minimal", "low", "fast", "auto" -> "high"
                "medium", "med", "balanced" -> "high"
                "max", "xhigh", "ultra" -> "max"
                else -> cleanBase
            }
            val reason = when {
                isMultiAgentSynthesis -> "multi_agent_synthesis"
                gameStallStreak >= 2 -> "game_stall_escalation"
                oscillationDetected -> "oscillation_recovery"
                noChangeStreak >= 1 -> "no_change_recovery"
                stallFuseStreak >= 2 -> "stall_escalation"
                else -> "goal_verification"
            }
            return RoutingDecision(Tier.DEEP_PRO, chosenModel, chosenEffort, reason)
        }

        val fastEffort = if (isGameMode && cleanBase in setOf("none", "off", "0", "minimal")) "low" else cleanBase
        return RoutingDecision(
            tier = Tier.FAST_FLASH,
            modelAlias = primaryModelAlias,
            reasoningEffort = fastEffort,
            reason = if (isGameMode) "game_fast_tactical_lane" else "fast_progress_lane",
        )
    }

    fun selectForSubagentWorker(primaryModelAlias: String): RoutingDecision =
        RoutingDecision(
            tier = Tier.FAST_FLASH,
            modelAlias = primaryModelAlias,
            reasoningEffort = "low",
            reason = "subagent_fast_worker",
        )
}
