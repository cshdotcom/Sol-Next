// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

/** Per-worker and per-run. Never infer a deeper goal from a screen, a tool reply or a peer. */
internal class VirtualTaskReasoning(goal: String, multiStep: Boolean) {
    private val complex = multiStep || needsAnalysis(goal)
    private var previousMilestone: Int? = null
    private var lastNudge = 0

    fun choose(
        configured: String, normal: String, round: Int, milestone: Int, verifyNudges: Int,
        recovery: Boolean, steer: Boolean,
    ): String {
        val newStage = previousMilestone != milestone
        val needsVerification = verifyNudges > lastNudge
        previousMilestone = milestone
        lastNudge = verifyNudges
        val preference = SolGroundedAgent.normalizeUserEffort(configured)
        return when {
            preference == "none" || preference == "minimal" -> preference
            recovery || steer || needsVerification || complex && (round <= 1 || newStage) ->
                if (preference == "max") "max" else "high"
            else -> normal
        }
    }

    companion object {
        private val analysis = Regex(
            """深度推理|深入分析|综合分析|对比|比较|比价|最优|性价比|规划|跨应用|交叉核对|逐一核对|排查|筛选出|汇总|统计|根据.+?再|\b(?:compare|analyse|analyze|diagnose|reconcile|aggregate|optimize|cross-check)\b""",
            RegexOption.IGNORE_CASE,
        )

        private fun needsAnalysis(goal: String) = analysis.containsMatchIn(goal.take(2048))

        fun synthesis(configured: String, goal: String, evidenceCount: Int): String {
            val preference = SolGroundedAgent.normalizeUserEffort(configured)
            return when {
                preference == "none" || preference == "minimal" || preference == "max" -> preference
                needsAnalysis(goal) || evidenceCount >= 3 -> "high"
                else -> SolGroundedAgent.resolveSynthesisEffort(configured)
            }
        }
    }
}
