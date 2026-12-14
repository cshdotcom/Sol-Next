package ai.sol.next.core.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SolGroundedAgentEffortTest {
    private fun pick(
        model: String = "deepseek-flash",
        strong: String = "",
        configured: String = "low",
        round: Int = 2,
        isPureQa: Boolean = false,
        isGame: Boolean = false,
        gameStall: Int = 0,
        noChange: Int = 0,
        stallFuse: Int = 0,
        oscillation: Boolean = false,
        verifyNudges: Int = 0,
        steer: Boolean = false,
    ) = SolGroundedAgent.resolveTaskStepEffort(
        effectiveModel = model,
        strongModelAlias = strong,
        configuredEffortRaw = configured,
        round = round,
        isPureQa = isPureQa,
        isGameModeOrCanvas = isGame,
        gameStallStreak = gameStall,
        noChangeStreak = noChange,
        stallFuseStreak = stallFuse,
        oscillationDetected = oscillation,
        verifyNudges = verifyNudges,
        justConsumedSteerInRound = steer,
    )

    @Test
    fun fastModeStaysLowAndEscalatesEarlierOnStallOrSteer() {
        assertEquals("low", pick(configured = "low", round = 1).second)
        assertEquals("low", pick(configured = "low", round = 3).second)
        assertEquals("medium", pick(configured = "low", stallFuse = 2).second)
        assertEquals("high", pick(configured = "low", oscillation = true).second)
        assertEquals("high", pick(configured = "low", steer = true).second)
    }

    @Test
    fun balancedAndDeepModesUseFullDepthOnRoundOneAndRecoveryWhileKeepingRoutineStepsFast() {
        // Round 1 strategic planning honors full configured effort
        assertEquals("medium", pick(model = "deepseek-chat", configured = "medium", round = 1).second)
        assertEquals("high", pick(model = "deepseek-chat", configured = "high", round = 1).second)
        assertEquals("max", pick(model = "gpt-5", configured = "max", round = 1).second)
        // Smooth routine mid-task steps scale down to eliminate 5-20s/step thinking stalls
        assertEquals("low", pick(model = "deepseek-flash", configured = "medium", round = 4).second)
        assertEquals("low", pick(model = "deepseek-flash", configured = "high", round = 4).second)
        assertEquals("medium", pick(model = "gpt-5", configured = "max", round = 2).second)
        // Any stall, no-change miss, verify nudge, game, or pure Q&A immediately restores full/escalated depth
        assertEquals("high", pick(model = "deepseek-flash", configured = "medium", stallFuse = 2).second)
        assertEquals("high", pick(model = "deepseek-flash", configured = "high", noChange = 1, round = 4).second)
        assertEquals("max", pick(model = "gpt-5", configured = "max", isPureQa = true, round = 2).second)
    }

    @Test
    fun synthesisEffortMatchesConfiguredMode() {
        assertEquals("low", SolGroundedAgent.resolveSynthesisEffort("low"))
        assertEquals("low", SolGroundedAgent.resolveSynthesisEffort("none"))
        assertEquals("medium", SolGroundedAgent.resolveSynthesisEffort("medium"))
        assertEquals("high", SolGroundedAgent.resolveSynthesisEffort("high"))
        assertEquals("max", SolGroundedAgent.resolveSynthesisEffort("max"))
    }

    @Test
    fun rotatingSearchBarAliasAndSearchBarFinderAvoidFalseSemanticMismatch() {
        val taobaoSnap = UiSnapshot(
            snapshotId = 101L,
            pkg = "com.taobao.taobao",
            activity = "MainActivity",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(
                    id = 5,
                    role = "button",
                    label = "大家都在搜：春季连衣裙",
                    resourceId = "com.taobao.taobao:id/home_search_bar",
                    bounds = UiBounds(80, 100, 860, 190),
                    clickable = true,
                    enabled = true,
                ),
                UiElement(
                    id = 6,
                    role = "button",
                    label = "我的淘宝",
                    bounds = UiBounds(800, 920, 960, 980),
                    clickable = true,
                    enabled = true,
                ),
            ),
        )
        // Clicking the rotating search bar with text="搜索" must NOT be falsely rejected as SEMANTIC_MISMATCH
        val verdict = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject {
                put("id", 5)
                put("text", "搜索")
            },
            snapshot = taobaoSnap,
        )
        assertTrue("Expected Approved for rotating search bar, got $verdict", verdict is SolGroundedActionValidator.Verdict.Approved)

        // Clicking an unrelated element (#6 "我的淘宝") with text="刷新" must still be rejected
        val bad = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject {
                put("id", 6)
                put("text", "刷新")
            },
            snapshot = taobaoSnap,
        )
        assertTrue("Expected Rejected for genuine semantic mismatch, got $bad", bad is SolGroundedActionValidator.Verdict.Rejected)

        // Search bar finder locates the resourceId-tagged rotating search bar cleanly
        val found = SolGroundedAgent.findBestSearchBarCandidate(taobaoSnap)
        assertEquals(5, found?.id)
    }

    @Test
    fun duplicateListExplicitIdToleratesVlmJitterWhileRejectingOtherMatchingButton() {
        val rows = UiSnapshot(
            snapshotId = 202L,
            pkg = "com.Qunar",
            activity = "TrainListActivity",
            elements = listOf(
                UiElement(1, "text", "G102 南通→北京", bounds = UiBounds(40, 100, 500, 160)),
                UiElement(2, "button", "预订", bounds = UiBounds(720, 100, 920, 160), clickable = true),
                UiElement(3, "text", "G106 南通→北京", bounds = UiBounds(40, 600, 500, 660)),
                UiElement(4, "button", "预订", bounds = UiBounds(720, 600, 920, 660), clickable = true),
            ),
        )
        // Slight ±18 norm-unit VLM jitter near #2's border MUST NOT falsely reject explicit #2
        val jittered = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject {
                put("id", 2)
                put("text", "预订")
                put("x", 820)
                put("y", 178)
            },
            snapshot = rows,
        )
        assertTrue("Expected Approved for slightly jittered coord near explicit #2, got $jittered", jittered is SolGroundedActionValidator.Verdict.Approved)

        // Coordinate landing inside OTHER button #4 MUST still be strictly rejected!
        val conflicting = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject {
                put("id", 2)
                put("text", "预订")
                put("x", 820)
                put("y", 630)
            },
            snapshot = rows,
        )
        assertTrue("Expected Rejected when coord lands inside different matching button #4, got $conflicting", conflicting is SolGroundedActionValidator.Verdict.Rejected)
    }

    @Test
    fun taskRunAcceptsAndroidChooserAndOemPermissionDialogsWithoutScopeBlock() {
        val run = ai.sol.next.core.graph.SolTaskRun("打开淘宝搜索工厂搬运机器人找个商家询询价")
        assertTrue(run.acceptsForeground("com.taobao.taobao"))
        assertTrue(run.acceptsForeground("android"))
        assertTrue(run.acceptsForeground("com.oplus.safecenter"))
        assertTrue(run.acceptsForeground("com.vivo.permissionmanager"))
        assertTrue(run.acceptsForeground("com.huawei.systemmanager"))
        assertTrue(run.acceptsForeground("com.miui.permcenter"))
        assertTrue(run.acceptsForeground("com.iqoo.secure"))
        assertTrue(!run.acceptsForeground("com.ss.android.ugc.aweme"))
    }
}
