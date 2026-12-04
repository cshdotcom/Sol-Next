package ai.sol.next.core

import ai.sol.next.core.graph.SolHorizonLookaheadPlanner
import ai.sol.next.core.graph.SolHorizonLookaheadPlanner.HorizonStep
import ai.sol.next.core.graph.SolHorizonLookaheadPlanner.ReplanReason
import ai.sol.next.core.graph.SolHorizonLookaheadPlanner.StepTier
import ai.sol.next.core.rsi.RsiSkillCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SolHorizonLookaheadAndRsiTest {

    @Test
    fun horizonPlannerHandles200StepsSpeculativeBatchingLocalizedReplanAndZeroHubFalseOscillation() {
        val rawSteps = (0 until 200).map { i ->
            HorizonStep(
                index = i,
                phaseId = "phase_${i / 25}",
                tier = if (i == 100) StepTier.PRECISION_L3 else StepTier.MICRO_MACRO_L2,
                appKey = if (i < 120) "taobao" else "notion",
                actionSummary = if (i == 199) "确认支付 ¥199.00" else "处理第 ${i + 1} 条记录",
                preconditionScreenHint = "商品列表",
                expectedPostcondition = "下一状态",
                dependsOn = if (i == 0) emptyList() else listOf(i - 1),
                requiresPaymentGate = false, // Auto-tagged by SolSensitiveGuard!
            )
        }
        val planner = SolHorizonLookaheadPlanner.fromActionPlan(
            goal = "200步批量比价并整理到Notion",
            hardConstraints = listOf("仅付款需询问用户"),
            rawSteps = rawSteps,
        )
        assertEquals(200, planner.totalSteps())
        // Step 199 ("确认支付 ¥199.00") MUST be auto-tagged with requiresPaymentGate = true!
        assertTrue(planner.snapshotSteps()[199].requiresPaymentGate)
        assertFalse(planner.snapshotSteps()[0].requiresPaymentGate)

        // Speculative window batches 6 contiguous deterministic same-app steps
        val d0 = planner.nextSpeculativeBatch(6)
        assertEquals(ReplanReason.ON_TRACK, d0.reason)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), d0.speculativeBatch)

        // Advance steps 0..97 revisiting the EXACT SAME hub screen hash 0x1111 every other step:
        // MUST NEVER false-positive OscillationLoopDetected when postconditionMatched == true!
        for (i in 0 until 98) {
            val hubHash = if (i % 2 == 0) 0x1111L else (0x2000L + i)
            val dec = planner.recordStepOutcome(i, hubHash, postconditionMatched = true)
            assertEquals("Step $i should remain ON_TRACK", ReplanReason.ON_TRACK, dec.reason)
        }

        // Speculative window stops cleanly BEFORE L3 precision barrier at step 100!
        val beforeL3 = planner.nextSpeculativeBatch(6)
        assertEquals(listOf(98, 99), beforeL3.speculativeBatch)

        // Surgical localized replan replacing step 98 with 2 modal-dismiss recovery steps
        // preserves ALL downstream steps and remaps step 100->101 & payment gate 199->200!
        val replanDec = planner.spliceLocalizedReplan(
            replaceStart = 98,
            replaceEndExclusive = 99,
            replacement = listOf(
                HorizonStep(98, "recovery", StepTier.MICRO_MACRO_L2, "taobao", "关闭广告弹窗", dependsOn = listOf(97)),
                HorizonStep(99, "recovery", StepTier.MICRO_MACRO_L2, "taobao", "重做第99条记录", dependsOn = listOf(98)),
            ),
        )
        assertEquals(201, planner.totalSteps())
        assertEquals(ReplanReason.ON_TRACK, replanDec.reason)
        assertEquals(listOf(98, 99, 100), replanDec.speculativeBatch)
        assertEquals(StepTier.PRECISION_L3, planner.snapshotSteps()[101].tier)
        assertEquals(listOf(100), planner.snapshotSteps()[101].dependsOn)
        assertTrue(planner.snapshotSteps()[200].requiresPaymentGate)

        // Advance to step 199 -> step 200 triggers PAYMENT_GATE_PAUSE!
        for (i in 98 until 200) {
            planner.recordStepOutcome(i, 0x5000L + i, postconditionMatched = true)
        }
        val payGate = planner.nextSpeculativeBatch(6)
        assertEquals(ReplanReason.PAYMENT_GATE_PAUSE, payGate.reason)
        assertEquals(listOf(200), payGate.speculativeBatch)

        // Real A->B->A->B failure oscillation IS detected immediately!
        planner.recordStepOutcome(200, 0xAAAAL, postconditionMatched = false)
        planner.recordStepOutcome(200, 0xBBBBL, postconditionMatched = false)
        planner.recordStepOutcome(200, 0xAAAAL, postconditionMatched = false)
        val osc = planner.recordStepOutcome(200, 0xBBBBL, postconditionMatched = false)
        assertEquals(ReplanReason.OSCILLATION_LOOP_DETECTED, osc.reason)

        // Failed prerequisite with remaining pending steps MUST report BLOCKED_BY_DEPENDENCY (never HORIZON_COMPLETED)
        val blockedPlanner = SolHorizonLookaheadPlanner(
            goal = "2-step dep test",
            initialSteps = listOf(
                HorizonStep(0, actionSummary = "step0"),
                HorizonStep(1, actionSummary = "step1", dependsOn = listOf(0)),
            ),
        )
        blockedPlanner.recordStepOutcome(0, 0x99L, postconditionMatched = false)
        val blockedDec = blockedPlanner.nextSpeculativeBatch(6)
        assertEquals(ReplanReason.BLOCKED_BY_DEPENDENCY, blockedDec.reason)
        assertEquals(1, blockedDec.remainingSteps)
    }

    @Test
    fun rsiCriticAndDistillRejectHiddenPaymentStepsEvenWithInnocentIntentAndForcePromote() {
        val dir = Files.createTempDirectory("sol-rsi-pay-gate").toFile()
        try {
            val rsi = RsiSkillCompiler(dir.resolve("rsi.json"))
            val sneakyPaymentSteps = listOf(
                RsiSkillCompiler.SkillStep("os_click_text", """{"query":"去结算"}""", expectedActivity = "CartActivity"),
                RsiSkillCompiler.SkillStep("os_click_text", """{"query":"确认支付 ¥199.00"}""", expectedActivity = "CashierActivity"),
            )
            val verdict = rsi.criticAuditSkillCandidate("帮我完成每日福利领取", sneakyPaymentSteps)
            assertFalse("Hidden payment step must be rejected by RRSI Critic", verdict.approved)

            val forced = rsi.distillTrajectory("帮我完成每日福利领取", sneakyPaymentSteps, forcePromote = true)
            assertNull("Even forcePromote must fail-closed on payment steps", forced)
        } finally {
            dir.deleteRecursively()
        }
    }
}
