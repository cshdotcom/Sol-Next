/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveActionPolicy.Write
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveActionRecoveryTest {
    @Test fun unknownOrForeignObservationCannotAuthorizeInputEvenForTheSameApp() {
        val obs = NocaObservationLedger.Observation("s4", 4, "app", "id12", "buttons", 123L,
            ByteArray(64), 720, 1600, 9L)
        fun fresh(display: Int, state: String, window: String = "id12") =
            NocaObservationLedger.evaluateFreshness(obs, latestStateId = "s4", expectedStateId = state,
                livePkg = "app", liveWindowSig = window, liveStructureSig = "buttons",
                liveLumaGrid = ByteArray(64) { 125 }, liveDisplayId = display).fresh
        assertTrue(fresh(4, "s4"))
        assertFalse(fresh(4, "s4", "modal"))
        assertFalse(fresh(7, "s4"))
        assertFalse(fresh(4, "s3"))
        assertFalse(NocaObservationLedger.evaluateFreshness(null, expectedStateId = "expired").fresh)
        assertFalse(SkydiveActionPolicy.sameScreen("a", "w", "a", ""))
        assertFalse(SkydiveActionPolicy.sameScreen("a", "w", "b", "w"))
    }

    @Test fun shellTreeUnderstandsNormalizedCentersBoundsAndLegacyGroupMarkers() {
        val cols = listOf("android.widget.EditText", "上海", "", "目的地", "app:id/search", "1", "1", "0",
            "0", "0", "0", "1", "0", "500", "250", "32000")
        fun parse(row: List<String>) = SkydiveVirtualCore.parseShellItem(row, 1000, 1000, 5)
        val item = requireNotNull(parse(cols + "b=300,210,700,290,1"))
        assertEquals("上海", item.label)
        assertEquals("目的地", item.hint)
        assertEquals("search", item.resId)
        assertEquals(500, item.nx)
        assertEquals(250, item.ny)
        assertEquals(300, item.leftPx)
        assertEquals(290, item.bottomPx)
        assertTrue(item.focused && item.clickable && item.editable)
        assertTrue(SkydiveActionPolicy.matchesTargetEditor(item, item, 500, 250))
        assertFalse(SkydiveActionPolicy.matchesTargetEditor(item.copy(resId = "message"), item, 500, 250))
        assertFalse(SkydiveActionPolicy.matchesTargetEditor(item, null, 900, 100))
        assertFalse(SkydiveActionPolicy.matchesTargetEditor(item.copy(isPassword = true), item, 500, 250))
        assertEquals(500, parse(cols)?.leftPx)
        assertEquals(501, parse(cols + "p=7")?.rightPx)
        assertNull(parse(cols.toMutableList().apply { this[11] = "0" }))
        assertNull(parse(cols.toMutableList().apply { this[13] = "1000" }))
        val password = requireNotNull(parse(cols.toMutableList().apply { this[12] = "1" }))
        assertTrue(password.isPassword && password.hint.isEmpty() && !password.label.contains("上海"))
    }

    @Test fun noSnappingToEquidistantSiblingsAndNoSyntheticCanvasClick() {
        val parent = SolTapSnap.Box(0, 0, 180, 80)
        val left = SolTapSnap.Box(20, 10, 61, 50)
        val right = SolTapSnap.Box(100, 10, 141, 50)
        val controls = listOf(parent, left, right)
        assertNull(SolTapSnap.snap(80, 20, controls, 32))
        assertEquals(left.center(), SolTapSnap.snap(65, 20, controls, 32))
        assertNull(SolTapSnap.snap(30, 30, controls, 32))
        listOf("Cocos2dxGLSurfaceView", "FlutterView", "android.webkit.WebView", "GameView", "TextureView").forEach {
            assertTrue(SolTapSnap.isSparseSurfaceClass(it))
        }
    }

    @Test fun overlappingUnrelatedControlsAreAmbiguousEvenWhenOneIsSmaller() {
        fun candidate(bounds: SolTapSnap.Box) = SkydiveVirtualCore.AccessibilityClickCandidate(bounds,
            "Button", clickable = true, longClickable = true, checkable = false, enabled = true, visible = true)
        val hits = listOf(candidate(SolTapSnap.Box(0, 0, 80, 40)), candidate(SolTapSnap.Box(30, 20, 92, 100)))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(hits, 35, 25, 10_000L))
        assertNull(SkydiveVirtualCore.selectUnambiguousAccessibilityClickLeaf(hits, 35, 25, 10_000L, longPress = true))
    }

    @Test fun escalationNeverTargetsTheMainDisplayOrAnIrreversibleControl() {
        fun command(id: Int, px: Int, hold: Long = 0L) = SkydiveActionPolicy.shellTapCommand(id, 720, 1600, px, 43, hold)
        assertNull(command(0, 0))
        assertNull(command(7, 720))
        assertEquals("/system/bin/input -d 7 tap 719 43", command(7, 719))
        assertEquals("/system/bin/input -d 7 swipe 2 43 2 43 750", command(7, 2, 750L))
        assertTrue(SkydiveActionPolicy.allowsReplay("搜索", false, false))
        assertFalse(SkydiveActionPolicy.allowsReplay("搜索", false, false, longPress = true))
        assertFalse(SkydiveActionPolicy.allowsReplay("搜索", false, false, clicks = 2))
        assertFalse(SkydiveActionPolicy.allowsReplay("", false, false, clicks = 3))
        for (label in listOf("付款", "删除", "发送", "确认订单", "7", "Submit")) {
            assertFalse(label, SkydiveActionPolicy.allowsReplay(label, false, false))
        }
        assertFalse(SkydiveActionPolicy.allowsReplay("通知", true, false))
        assertFalse(SkydiveActionPolicy.allowsReplay("", false, true))
    }

    @Test fun cjkAppendFallsThroughAllMethodsUntilAnActualReadbackMatches() = runBlocking {
        val methods = mutableListOf<Write>()
        var value = "之前的内容"
        val outcome = SkydiveActionPolicy.verifyText("上海🧳", false, { value }) { method, original, expected ->
            methods += method
            assertEquals("之前的内容", original)
            if (method == Write.INJECT) value = expected
            method == Write.INJECT
        }
        assertEquals(Write.entries.toList(), methods)
        assertEquals("之前的内容上海🧳", value)
        assertTrue(outcome.changed)
        assertEquals("inject", outcome.mode)
    }

    @Test fun delayedSuccessfulPasteIsNeverAppendedTwice() = runBlocking {
        val methods = mutableListOf<Write>()
        var remaining = 9
        val result = SkydiveActionPolicy.verifyText("广州", true, { if (--remaining <= 0) "广州" else "上海" }) { m, _, _ ->
            methods += m
            if (m == Write.PASTE) remaining = 3
            m == Write.PASTE
        }
        assertEquals(listOf(Write.SET_TEXT, Write.PASTE), methods)
        assertTrue(result.changed)
    }

    @Test fun partialEditOrFocusLossStopsFallbackWithoutReportingSuccess() = runBlocking {
        for (unexpected in listOf("部分", null)) {
            var attempts = 0
            val result = SkydiveActionPolicy.verifyText("部分内容", true, { if (attempts == 0) "" else unexpected }) { _, _, _ ->
                attempts++
                true
            }
            assertFalse(result.changed)
            assertEquals(1, attempts)
        }
        assertFalse(SkydiveActionPolicy.verifyText("X", true, { null }) { _, _, _ -> error("unverified editor") }.changed)
    }

    @Test fun reportedSuccessAloneIsInsufficientAndExistingTextIsNotRewritten() = runBlocking {
        val failed = SkydiveActionPolicy.verifyText("目标", true, { "" }) { method, _, _ -> method == Write.SET_TEXT }
        assertFalse(failed.changed)
        assertEquals("type_text_readback_failed", failed.mode)
        val already = SkydiveActionPolicy.verifyText("café", true, { "cafe\u0301" }) { _, _, _ -> error("already matched") }
        assertTrue(already.changed)
        assertEquals("already_present", already.mode)
        assertFalse(SkydiveVirtualCore.matchesEnteredText("目标", "目标 "))
        // Post-write readback accepts CJK full-width paragraph auto-indent (\u3000) while strictly preserving
        // ASCII spacing, code indentation, newlines, and rejecting truncated/partial pastes!
        val chapter = "晚上七点零六分，陆燃的手机在茶几上连续震动了三下。\n他没有立刻去拿，而是盯着窗外被霓虹灯染成橘红色的雨幕看了一会儿，直到第四声震动打破屋里的寂静，才伸手把屏幕按亮。"
        val indented = "\u3000\u3000" + chapter.replace("\n", "\n\n\u3000\u3000")
        assertTrue(SkydiveVirtualCore.matchesEnteredText(indented, chapter, allowEditorParagraphIndent = true))
        // Pre-write check MUST stay strict even for surrounding whitespace, CJK indent, or double trailing newline appends
        assertFalse(SkydiveVirtualCore.matchesEnteredText("  目标  ", "目标", allowEditorParagraphIndent = false))
        assertFalse(SkydiveVirtualCore.matchesEnteredText(indented, chapter, allowEditorParagraphIndent = false))
        assertFalse(SkydiveVirtualCore.matchesEnteredText(chapter, "$chapter\n", allowEditorParagraphIndent = true))
        assertFalse(SkydiveVirtualCore.matchesEnteredText("$chapter\n", "$chapter\n\n", allowEditorParagraphIndent = true))
        val codeSample = "fun main() {\n    val x = 1\n    println(x)\n}\n".repeat(4)
        assertFalse(SkydiveVirtualCore.matchesEnteredText(codeSample.replace("    ", ""), codeSample, allowEditorParagraphIndent = true))
        val longChapter = chapter.repeat(6)
        assertFalse(SkydiveVirtualCore.matchesEnteredText(longChapter.take(320), longChapter, allowEditorParagraphIndent = true))
        assertFalse(SkydiveVirtualCore.matchesEnteredText("完全不同的另一段内容".repeat(12), chapter, allowEditorParagraphIndent = true))
        // Appending a newline or paragraph onto an existing 300+ char draft must never be treated as text_unchanged
        var appended = false
        val existingLong = chapter.repeat(4)
        val appendSuffix = "\n"
        val appendRes = SkydiveActionPolicy.verifyText(
            text = appendSuffix,
            clear = false,
            read = { if (appended) existingLong + appendSuffix else existingLong },
        ) { _, _, _ ->
            appended = true
            true
        }
        assertTrue(appendRes.changed)
        assertTrue(appended)
    }
}
