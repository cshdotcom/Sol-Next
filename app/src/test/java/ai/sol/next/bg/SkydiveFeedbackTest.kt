// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveFeedback.Update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class SkydiveFeedbackTest {
    private fun node(text: String) = SkydiveVirtualCore.UiItem(
        1, "txt", text, "", "", "TextView", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = false, editable = false, checkable = false, checked = false,
        scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val editor = node("稍后再聊").copy(editable = true, focused = true)
    private val send = node("发送").copy(clickable = true)
    private val before = listOf(editor, send, node("已送达"), node("稍后再聊"))
    private val cleared = before.map { if (it.editable) it.copy(label = "") else it }
    private val message = SkydiveFeedback.Message(before)

    @Test fun replacedOrObstructedSenderIsNotTheOriginalTarget() {
        assertTrue(SkydiveFeedback.liveSend(listOf(send), send.copy(id = 301)))
        assertTrue(SkydiveFeedback.liveSend(listOf(send), null))
        assertFalse(SkydiveFeedback.liveSend(emptyList(), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(label = "取消")), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(enabled = false)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(resId = "other")), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send), editor))
        assertFalse(SkydiveFeedback.liveSend(listOf(send, send.copy(id = 21)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send, node("取消").copy(clickable = true)), send))
        assertFalse(SkydiveFeedback.liveSend(listOf(send.copy(role = "ocr")), send))
    }

    @Test fun focusNeverSubmitsTheOldDraftOrTypesIntoAnotherField() {
        val field = editor.copy(resId = "draft", focused = false)
        assertTrue(SkydiveFeedback.canFocus(listOf(field), field, 50, 20))
        assertTrue(SkydiveFeedback.canFocus(listOf(field), null, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field, send), null, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(send), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field.copy(resId = "recipient")), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field.copy(isPassword = true)), field, 50, 20))
        assertFalse(SkydiveFeedback.canFocus(listOf(field, editor), null, 50, 20))
    }

    @Test fun lostImeResponseCannotTriggerASecondEnter() {
        for (fail in listOf(false, true)) {
            var calls = 0
            val result = SkydiveFeedback.ime(true) {
                calls++
                if (fail) error("lost binder response")
                false
            }
            if (result == CliSingleInput.UNSUPPORTED) calls++
            assertEquals(1, calls)
            assertEquals(CliSingleInput.UNCERTAIN, result)
        }
        assertEquals(CliSingleInput.UNSUPPORTED, SkydiveFeedback.ime(false) { error("unsupported") })
        assertEquals(CliSingleInput.ACCEPTED, SkydiveFeedback.ime(true) { true })
    }

    @Test fun receiptFastPathKeepsVisualAndUncertainPagesOnNormalRead() {
        val screen = SkydiveVirtualCore.ScreenRead(2, "chat", 480, 960, listOf(node("已送达 42")),
            hasWebView = false, sparse = true, formattedTree = "已送达 42")
        assertTrue(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.PENDING, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.FAILED, screen))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(hasWebView = true)))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(hasCanvasSurface = true)))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(items = listOf(editor))))
        assertFalse(SkydiveFeedback.nativeReceipt(Update.VISIBLE, screen.copy(items = listOf(node("已读").copy(role = "ocr")))))
    }

    @Test fun clippedEditorIsNotAReadyConversation() {
        val row = listOf(node("Title").copy(nl = 410, nr = 995), editor.copy(nl = 415, nr = 999))
        assertTrue(SkydiveFeedback.slidingEditor(row))
        assertFalse(SkydiveFeedback.slidingEditor(row + send))
        assertFalse(SkydiveFeedback.slidingEditor(listOf(node("Title"), editor.copy(nl = 40, nr = 999))))
        assertFalse(SkydiveFeedback.slidingEditor(listOf(node("Title"), node("Text"))))
    }

    @Test fun freshListCannotRebindOldBatchNumber() {
        val a = send.copy(id = 5)
        val b = node("甲").copy(id = 2)
        val original = listOf(a, b)
        assertTrue(SkydiveFeedback.sameBatchTarget(original, listOf(a.copy(focused = true), b), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, listOf(a, b.copy(label = "乙")), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, listOf(a.copy(label = "删除"), b), 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, original + a, 5))
        assertFalse(SkydiveFeedback.sameBatchTarget(original, original, 6))
        assertFalse(SkydiveFeedback.sameBatchTarget(emptyList(), original, 5))
        val ocr = listOf(a.copy(role = "ocr"))
        assertFalse(SkydiveFeedback.sameBatchTarget(ocr, ocr, 5))
    }

    @Test fun tapRequiresOneUnchangedClickableAtThePoint() {
        val action = send.copy(label = "编辑")
        assertTrue(SkydiveFeedback.sameHit(action, listOf(action.copy(id = 20), node("说明"))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(label = "删除"))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action, send)))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(enabled = false))))
        assertFalse(SkydiveFeedback.sameHit(action, listOf(action.copy(leftPx = 40))))
    }

    @Test fun waitEventsAreScopedAndCannotComeFromAnEarlierRead() {
        assertTrue(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "one", 55))
        assertTrue(SkydiveFeedback.wakeForEvent(4, "", 55, 4, "two", 56))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 0, "one", 55))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "two", 55))
        assertFalse(SkydiveFeedback.wakeForEvent(4, "one", 55, 4, "one", 54))
    }

    @Test fun launchCannotClaimSuccessAfterRedirectOrLossOfOwnership() {
        assertTrue(SkydiveFeedback.launchMatches("abc", "abc", true, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "def", true, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "abc", false, true))
        assertFalse(SkydiveFeedback.launchMatches("abc", "abc", true, false))
        assertFalse(SkydiveFeedback.launchMatches("", "", true, true))
    }

    @Test fun finalLaunchReadDetectsNativeAndPaintedTargetsOutOfSync() {
        val normal = listOf(node("本地测试甲"), send, send.copy(label = "更换目标")).map {
            it.copy(nl = 332, nr = 999, nx = 666, ny = 378)
        }
        val painted = send.copy(role = "ocr", nx = 503, ny = 381)
        assertTrue(SkydiveFeedback.launchDisagreement(normal + painted))
        assertTrue(SkydiveFeedback.launchDisagreement(normal.map { it.copy(nl = 0, nr = 666, nx = 333) } + painted))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(nx = 664)))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(ny = 590)))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted.copy(label = "不同按钮")))
        assertFalse(SkydiveFeedback.launchDisagreement(normal))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + painted + painted))
        assertFalse(SkydiveFeedback.launchDisagreement(normal + node("左侧锚点") + painted))
    }

    @Test fun shiftedButtonColumnWaitsForStableGeometry() {
        val column = listOf(node("本地测试甲"), send, send.copy(label = "标记甲"))
        val moving = column.map { it.copy(nl = 465, nr = 999, nx = 732) }
        assertTrue(SkydiveFeedback.offsetControls(moving))
        assertTrue(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 119, nx = 559) }))
        assertFalse(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 69, nr = 931, nx = 500) }))
        assertFalse(SkydiveFeedback.offsetControls(column))
        assertFalse(SkydiveFeedback.offsetControls(column.map { it.copy(nl = 899, nr = 999, nx = 949) }))
        assertTrue(SkydiveFeedback.offsetControls(moving.map { it.copy(nl = 0, nr = 875, nx = 437) }))
        assertFalse(SkydiveFeedback.offsetControls(moving + node("左侧标题")))
        assertFalse(SkydiveFeedback.offsetControls(moving.take(2)))
    }

    @Test fun transientTabContentsRequireReadOnlyRecheck() {
        val selected = node("Clock").copy(role = "view", ny = 956)
        val target = selected.copy(clickable = true, role = "item")
        val other = target.copy(label = "Stopwatch")
        val stale = listOf(node("Stopwatch"), selected, other)
        assertTrue(SkydiveFeedback.conflictingTab(stale, target))
        val unchanged = listOf(node("Stopwatch"), target, other.copy(clickable = false))
        assertTrue(SkydiveFeedback.conflictingTab(unchanged, target))
        assertFalse(SkydiveFeedback.conflictingTab(unchanged.dropLast(1) + other.copy(role = "ocr"), target))
        assertFalse(SkydiveFeedback.conflictingTab(unchanged.dropLast(1) + other.copy(ny = 510), target))
        assertFalse(SkydiveFeedback.conflictingTab(listOf(node("Clock"), selected, other), target))
        assertFalse(SkydiveFeedback.conflictingTab(stale, target.copy(ny = 340)))
        assertFalse(SkydiveFeedback.conflictingTab(listOf(node("Stopwatch"), selected), target))
        assertFalse(SkydiveFeedback.conflictingTab(stale, target.copy(role = "ocr")))
    }

    @Test fun sendOnlyMatchesWholeControlNames() {
        for (name in listOf("发送", "发 送", " Send Message ", "SEND", "傳送")) {
            assertTrue(SkydiveFeedback.sendControl(node(name)))
        }
        assertTrue(SkydiveFeedback.sendControl(node("").copy(resId = "app:id/btn_send")))
        for (other in listOf("取消发送", "发送验证码", "Send money", "确认付款", "发送红包", "搜索")) {
            assertFalse(SkydiveFeedback.sendControl(node(other).copy(resId = "send")))
        }
        assertFalse(SkydiveFeedback.sendControl(send.copy(editable = true)))
    }

    @Test fun cursorRemovalOrOldBubblesDoNotVerifyAnotherSend() {
        assertEquals(Update.PENDING, message.update(cleared))
        assertEquals(Update.PENDING, message.update(cleared + node("已送达").copy(role = "ocr")))
        assertEquals(Update.PENDING, message.update(cleared + node("发送中")))
        assertEquals(Update.VISIBLE, message.update(cleared + node("稍后再聊")))
        assertEquals(Update.FAILED, message.update(cleared + node("稍后再聊") + node("发送失败，请重试")))
        val protected = SkydiveFeedback.Message(listOf(editor.copy(isPassword = true)))
        assertEquals(Update.PENDING, protected.update(listOf(node("稍后再聊"))))
    }

    @Test fun delayedReceiptNeedsOneBoundedReadLoop() = runBlocking {
        var now = 0L
        var reads = 0
        val result = SkydiveFeedback.awaitMessage(message, 780L, { now }, { true }, {
            reads++
            if (now < 350L) cleared else cleared + node("已送达 42")
        }, { now += minOf(350L - now, it) })
        assertEquals(Update.VISIBLE, result)
        assertEquals(350L, now)
        assertEquals(6, reads)
    }

    @Test fun missingOrReplacedScreenIsNotReportedAsSuccess() = runBlocking {
        var now = 0L
        var reads = 0
        assertEquals(Update.PENDING, SkydiveFeedback.awaitMessage(message, 780, { now }, { true },
            { reads++; cleared }, { now += it }))
        assertEquals(780L, now)
        assertEquals(13, reads)
        assertEquals(Update.INTERRUPTED, SkydiveFeedback.awaitMessage(message, 1000, { now }, { true },
            { null }, { error("must stop on screen change") }))
        assertEquals(Update.INTERRUPTED, SkydiveFeedback.awaitMessage(message, 1000, { now }, { false },
            { error("must stop on takeover") }, { error("must stop on takeover") }))
    }

    @Test fun newFrameIsNotANewDisplayButLostOwnershipOrWindowIs() {
        assertTrue(SkydiveFeedback.sameSurface(true, 101, 103, "a", "a"))
        assertTrue(SkydiveFeedback.sameSurface(true, 103, 103, "", ""))
        assertFalse(SkydiveFeedback.sameSurface(true, 103, 1, "a", "a"))
        assertFalse(SkydiveFeedback.sameSurface(false, 101, 103, "a", "a"))
        assertFalse(SkydiveFeedback.sameSurface(true, 101, 103, "a", "b"))
    }

    @Test fun launchAnimationCannotProvideUsableElementPositions() {
        val clipped = before.map { it.copy(nx = 993) }
        assertTrue(SkydiveFeedback.clippedLaunch(clipped))
        assertTrue(SkydiveFeedback.clippedLaunch(before.map { it.copy(nx = 5) }))
        assertFalse(SkydiveFeedback.clippedLaunch(clipped + editor.copy(nx = 325)))
        assertFalse(SkydiveFeedback.clippedLaunch(listOf(send.copy(nx = 990))))
    }

    @Test fun stableControlsIgnoreMovingBoundsAndFocus() {
        val old = listOf(node("秒表").copy(clickable = true))
        val live = old.map { it.copy(nx = 950, id = 123, focused = true) }
        assertFalse(SkydiveFeedback.controlsChanged(old, live))
        assertFalse(SkydiveFeedback.controlsChanged(old, emptyList()))
        assertTrue(SkydiveFeedback.controlsChanged(old, listOf(node("时钟").copy(clickable = true))))
    }

    @Test fun earlyAnimationExitNeedsNetVisualChangeAndNewControls() = runBlocking {
        suspend fun sample(difference: Boolean, changed: Boolean): Pair<Long, Int> {
            var time = -20L
            var probes = 0
            val frames = MutableStateFlow(0L)
            val result = SkydiveFrameGrid.awaitSettle(1, ByteArray(64), minWaitMs = 40L, quietWindowMs = 60L,
                maxWaitMs = 240L, frameSequence = frames, nowMs = { time += 20; time },
                snapshotProvider = { frames.value++; frames.value + 1 to ByteArray(64) { if (difference) 100 else 0 } },
                controlsChanged = { probes++; changed })
            return result.elapsedMs to probes
        }
        val quick = sample(true, true)
        assertTrue(quick.first < 150 && quick.second == 1)
        assertEquals(240L to 2, sample(true, false))
        assertEquals(0, sample(false, true).second)
    }
}
