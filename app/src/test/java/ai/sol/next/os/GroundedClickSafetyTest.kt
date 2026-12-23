package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class GroundedClickSafetyTest {
    @Test fun rejectsCoordinatesRatherThanMovingThemToAnEdge() {
        assertTrue(GroundedClickSafety.validPoint(null,null))
        assertTrue(GroundedClickSafety.validPoint(0,999))
        assertFalse(GroundedClickSafety.validPoint(-1,10))
        assertFalse(GroundedClickSafety.validPoint(2,1000))
        assertFalse(GroundedClickSafety.validPoint(20,null))
    }

    @Test fun sameResourceIdCannotMaskRecycledContentOrAnotherWindow() {
        assertFalse(GroundedClickSafety.sameIdentity("Alpha","Beta","row","row",false,"TextView","TextView"))
        assertFalse(GroundedClickSafety.sameIdentity("OK","OK","old","new",false,"Button","Button"))
        assertTrue(GroundedClickSafety.sameIdentity("a","ab","box","box",true,"EditText","EditText"))
        assertFalse(GroundedClickSafety.sameWindow("one","two",5,5))
        assertFalse(GroundedClickSafety.sameWindow("one","one",5,8))
        assertTrue(GroundedClickSafety.sameWindow("one","one",5,5))
    }

    @Test fun unobservedOrIdenticalStateDoesNotCountAsConfirmation() {
        assertFalse(GroundedClickSafety.changed("",""))
        assertFalse(GroundedClickSafety.changed("x",""))
        assertFalse(GroundedClickSafety.changed("x","x"))
        assertFalse(GroundedClickSafety.changed("app|empty","active"))
        assertTrue(GroundedClickSafety.changed("before","after"))
    }

    @Test fun freshnessWindowAndFrameHammingTolerateThinkingLatencyAndTinyAnimationNoise() {
        assertTrue(GroundedClickSafety.SNAPSHOT_FRESH_WINDOW_MS >= 45_000L)
        assertTrue(GroundedClickSafety.frameStillMatches("1080x2400|0000000000000000", "1080x2400|0000000000000007", maxHamming = 3))
        assertFalse(GroundedClickSafety.frameStillMatches("1080x2400|0000000000000000", "1080x2400|000000000000000f", maxHamming = 3))
        assertFalse(GroundedClickSafety.frameStillMatches("1080x2400|0000000000000000", "2400x1080|0000000000000000", maxHamming = 3))
    }

    @Test fun silentClickEscalationIsAuthorizedForSafeNavControlsAndBlockedForSensitiveOrToggleControls() {
        assertTrue(GroundedClickSafety.shouldEscalateSilentClick("搜索", isToggle = false, longPress = false, changed = false))
        assertTrue(GroundedClickSafety.shouldEscalateSilentClick("工业搬运机器人厂家", isToggle = false, longPress = false, changed = false))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("搜索", isToggle = false, longPress = false, changed = true))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("自动续费开关", isToggle = true, longPress = false, changed = false))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("搜索", isToggle = false, longPress = true, changed = false))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("立即支付 ¥520", isToggle = false, longPress = false, changed = false))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("发送消息", isToggle = false, longPress = false, changed = false))
        assertFalse(GroundedClickSafety.shouldEscalateSilentClick("确认删除", isToggle = false, longPress = false, changed = false))
    }

    @Test fun acceptedDigitsAndOperatorsWaitForReadbackInsteadOfAnImmediateSecondTap() {
        for (label in ('0'..'9').map { it.toString() } + ('０'..'９').map { it.toString() } + listOf(
            "00", "０００", "七", " 数字 3 ", "數字鍵８", "Digit 7", "Eight", "3, button",
            "+", "＋", "-", "−", "－", "*", "＊", "×", "÷", "/", "／", "=", "＝", "%", "％",
            ".", "．", "±", "+/-", "＋／－", "乘以", "除以", "減", "加", "加号", "減號", "等于", "等於", "小數點",
            "PLUS", "Minus", "Multiply", "Divide", "Equals", "Decimal point", "Percent",
        )) assertFalse(label, GroundedClickSafety.shouldEscalateSilentClick(label, false, false, false))
    }

    @Test fun backspaceWaitsForReadbackWhileOrdinaryNavigationStillAllowsRecovery() {
        for (label in listOf("⌫", "⌦", "退格", "退格键", "退格鍵", "退位", "刪除", "Backspace", "Back space key", "DEL")) {
            assertFalse(label, GroundedClickSafety.shouldEscalateSilentClick(label, false, false, false))
        }
        for (label in listOf("返回", "Back", "Next", "下一页", "第 3 页", "2026", "3 条消息", "1+1", "加入收藏", "Plus plan", "Key settings")) {
            assertTrue(label, GroundedClickSafety.shouldEscalateSilentClick(label, false, false, false))
        }
    }

    @Test fun pageScopedDeadTapKeyAndContainerImeSafeScrollSegmentWork() {
        val k1 = GroundedClickSafety.pageScopedActivityKey("MainActivity", "hashA")
        val k2 = GroundedClickSafety.pageScopedActivityKey("MainActivity", "hashB")
        assertNotEquals(k1, k2)

        // Left sidebar container [0, 120, 260, 880] must stay strictly inside x=0..260
        val sidebar = GroundedClickSafety.computeScrollDragSegment("down", intArrayOf(0, 120, 260, 880), imeVisible = false)
        assertTrue("Sidebar drag x=${sidebar[0]} must stay inside left pane", sidebar[0] in 20..250 && sidebar[2] in 20..250)
        assertTrue("Down scroll must drag bottom->top", sidebar[1] > sidebar[3])

        // Bottom sheet [0, 560, 999, 960] must stay strictly inside y>=560 so modal is never dismissed
        val sheet = GroundedClickSafety.computeScrollDragSegment("down", intArrayOf(0, 560, 999, 960), imeVisible = false)
        assertTrue("Bottom sheet drag must stay inside sheet (y1=${sheet[1]}, y2=${sheet[3]})", sheet[1] in 580..950 && sheet[3] in 580..950)

        // Open keyboard at y=580 must keep scroll strictly above y<=552
        val imeSafe = GroundedClickSafety.computeScrollDragSegment("down", null, imeVisible = true, imeTopNorm = 580)
        assertTrue("IME-safe scroll must stay above keyboard (y1=${imeSafe[1]}, y2=${imeSafe[3]})", imeSafe[1] <= 552 && imeSafe[3] <= 552)
        assertFalse("Adaptive calibration must be permanently disabled for 1:1 native touch", TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED)
        assertFalse("Slow multi-pass HD OCR must be abolished in favor of frontier zero-copy live vision", ai.sol.next.vision.SolVisionEngine.LEGACY_HD_OCR_ENABLED)

        // Pure 1:1 sub-pixel complex touch densification: preserves exact endpoints, monotonic clock, and smooth <=48px steps
        val dense = ComplexTouchGeometry.densifyAndCalibrateTimedPath(
            rawPoints = listOf(
                ComplexTouchGeometry.TimedPoint(100f, 1800f, 0L),
                ComplexTouchGeometry.TimedPoint(900f, 400f, 360L),
            ),
            maxSegmentPx = 48f,
            maxPoints = 256,
        )
        assertTrue("Long gesture must densify into smooth sub-pixel steps (got ${dense.size})", dense.size >= 10)
        assertEquals(100f, dense.first().x, 0.001f)
        assertEquals(1800f, dense.first().y, 0.001f)
        assertEquals(900f, dense.last().x, 0.001f)
        assertEquals(400f, dense.last().y, 0.001f)
        assertTrue("Timestamps must stay strictly monotonic", dense.zipWithNext().all { (a, b) -> b.atMs > a.atMs })
    }
}
