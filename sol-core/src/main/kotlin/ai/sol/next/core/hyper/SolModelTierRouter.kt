/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

import java.util.Locale

/**
 * **Sol Next v9.5.0 — Fast/Slow Adaptive Model Tier Router**
 *
 * Dual-tier speed & intelligence architecture:
 *  - Smooth forward-progress routine taps stay in `FAST_FLASH` (`"minimal"` / `"none"` / `"low"`)
 *    for minimum TTFT and zero 20s CoT delays on clicks.
 *  - Binary-toggle CoT chat models (`deepseek-chat`, `glm-4.5+`, `kimi-k2.5`, `qwen3`, `doubao-seed`)
 *    NEVER silently flip into slow 20s CoT on transient `noChangeStreak == 1..2`; they only raise
 *    to `"medium"` on genuinely hard multi-step stalls (`stallStreak >= 3`, oscillation, synthesis,
 *    or explicit user steer).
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

    private fun isBinaryCoTChatModel(modelAlias: String): Boolean {
        val bare = modelAlias.trim().lowercase(Locale.ROOT).substringAfterLast('/').substringBefore(':')
        return bare == "deepseek-chat" ||
            bare.startsWith("deepseek-v3") ||
            bare.startsWith("glm-4.5") ||
            bare.startsWith("glm-4.6") ||
            bare.startsWith("glm-4.7") ||
            bare.startsWith("glm-5") ||
            bare.startsWith("kimi-k2.5") ||
            bare.startsWith("qwen3") ||
            bare.startsWith("doubao-seed")
    }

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
        explicitUserSteer: Boolean = false,
    ): RoutingDecision {
        val cleanBase = baseEffort.trim().lowercase(Locale.ROOT).ifEmpty { "low" }
        val binaryCoT = isBinaryCoTChatModel(primaryModelAlias) && strongModelAlias.isBlank()

        // Binary-toggle CoT models (e.g. deepseek-chat): NEVER flip into slow 20s CoT on a transient
        // noChangeStreak == 1..2! Only escalate gently to "medium" on genuinely hard multi-step stalls
        // (stallStreak >= 3, oscillation, synthesis) or explicit user steer.
        if (binaryCoT) {
            val hardStall = isMultiAgentSynthesis ||
                explicitUserSteer ||
                oscillationDetected ||
                stallFuseStreak >= 3 ||
                gameStallStreak >= 3 ||
                noChangeStreak >= 3
            if (forceLowestTaskThinking && !isGameMode && !(allowStallEscalation && hardStall)) {
                return RoutingDecision(
                    tier = Tier.FAST_FLASH,
                    modelAlias = primaryModelAlias,
                    reasoningEffort = "minimal",
                    reason = "task_forced_lowest_thinking",
                )
            }
            if (hardStall) {
                val chosenEffort = when (cleanBase) {
                    "high", "deep" -> "high"
                    "max", "xhigh", "ultra" -> "max"
                    else -> "medium"
                }
                val reason = when {
                    isMultiAgentSynthesis -> "multi_agent_synthesis"
                    explicitUserSteer -> "explicit_user_steer"
                    gameStallStreak >= 3 -> "game_stall_escalation"
                    oscillationDetected -> "oscillation_recovery"
                    stallFuseStreak >= 3 -> "stall_escalation"
                    else -> "hard_no_change_recovery"
                }
                return RoutingDecision(Tier.DEEP_PRO, primaryModelAlias, chosenEffort, reason)
            }
            val fastEffort = when {
                isGameMode && cleanBase in setOf("none", "off", "0", "minimal") -> "low"
                cleanBase in setOf("off", "0", "disabled") -> "none"
                else -> cleanBase
            }
            return RoutingDecision(
                tier = Tier.FAST_FLASH,
                modelAlias = primaryModelAlias,
                reasoningEffort = fastEffort,
                reason = if (isGameMode) "game_fast_tactical_lane" else "fast_progress_lane",
            )
        }

        val needsDeep = isMultiAgentSynthesis ||
            explicitUserSteer ||
            noChangeStreak >= 1 ||
            stallFuseStreak >= 2 ||
            gameStallStreak >= 2 ||
            oscillationDetected ||
            verifyNudges > 0
        val severeStallEscalation = isMultiAgentSynthesis ||
            explicitUserSteer ||
            gameStallStreak >= 2 ||
            oscillationDetected ||
            stallFuseStreak >= 2 ||
            verifyNudges > 0 ||
            (allowStallEscalation && noChangeStreak >= 3)

        // Routine forward-progress taps stay at peak sub-second speed ("minimal"), while active
        // games use a tactical "low" baseline and genuine stalls/oscillation escalate cleanly!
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
                explicitUserSteer -> "explicit_user_steer"
                gameStallStreak >= 2 -> "game_stall_escalation"
                oscillationDetected -> "oscillation_recovery"
                noChangeStreak >= 1 -> "no_change_recovery"
                stallFuseStreak >= 2 -> "stall_escalation"
                else -> "goal_verification"
            }
            return RoutingDecision(Tier.DEEP_PRO, chosenModel, chosenEffort, reason)
        }

        val fastEffort = when {
            isGameMode && cleanBase in setOf("none", "off", "0", "minimal") -> "low"
            cleanBase in setOf("off", "0", "disabled") -> "none"
            else -> cleanBase
        }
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
