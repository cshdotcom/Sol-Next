// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class VirtualTaskReasoningTest {
    private fun VirtualTaskReasoning.route(
        round: Int, milestone: Int = 0, nudge: Int = 0, stalled: Boolean = false,
        steer: Boolean = false, preference: String = "low", normal: String = "low",
    ) = choose(preference, normal, round, milestone, nudge, stalled, steer)

    @Test fun planOnceThenReturnToFastActionsUntilANewMilestone() {
        val policy = VirtualTaskReasoning("依次完成两个应用中的子任务", true)
        assertEquals("high", policy.route(1))
        assertEquals("low", policy.route(2))
        assertEquals("high", policy.route(3, 1))
        assertEquals("low", policy.route(4, 1))
        assertEquals("high", policy.route(5, 1, nudge = 1))
        assertEquals("low", policy.route(6, 1, nudge = 1))
    }

    @Test fun goalAndRecoverySelectTheAppropriateDepthWithoutNewModelCalls() {
        val basic = VirtualTaskReasoning("查找设置", false)
        val complex = VirtualTaskReasoning("对比三家店的实际价格和运费", false)
        assertEquals("low", basic.route(1))
        assertEquals("high", complex.route(1))
        assertEquals("high", basic.route(2, stalled = true))
        assertEquals("low", basic.route(3))
        assertEquals("max", basic.route(4, steer = true, preference = "xhigh"))
        assertEquals("high", complex.route(5, stalled = true))
        assertEquals("low", complex.route(6))
    }

    @Test fun disabledAndMinimalAreRespectedDuringReplanningAndReview() {
        val task = VirtualTaskReasoning("Compare all routes", true)
        for ((setting, expected) in mapOf("off" to "none", "none" to "none", "minimal" to "minimal")) {
            assertEquals(expected, task.route(1, stalled = true, steer = true, preference = setting, normal = "high"))
            assertEquals(expected, VirtualTaskReasoning.synthesis(setting, "对比方案", 8))
        }
    }

    @Test fun synthesisUsesOnlyTaskRequirementsAndEvidenceCount() {
        assertEquals("high", VirtualTaskReasoning.synthesis("low", "对比两种方案", 1))
        assertEquals("low", VirtualTaskReasoning.synthesis("low", "读取当前页", 1))
        assertEquals("high", VirtualTaskReasoning.synthesis("medium", "统计各页面内容", 7))
        assertEquals("max", VirtualTaskReasoning.synthesis("xhigh", "比较", 7))
    }
}
