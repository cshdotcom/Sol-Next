// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveFeedback.Update
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SkydiveLiveReceiptTest {
    private val field = UiItem(1, "input", "明早出发", "写消息", "editor", "EditText",
        12, 840, 540, 920, 383, 880, 16, 840, 750, 920,
        clickable = true, editable = true, checkable = false, checked = false,
        scrollable = false, focused = true, isPassword = false, isWebView = false)
    private val send = UiItem(2, "btn", "发送", "", "send", "Button",
        560, 850, 710, 920, 880, 885, 777, 850, 986, 920,
        clickable = true, editable = false, checkable = false, checked = false,
        scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val page = ScreenRead(7, "sample.chat", 720, 1000, listOf(field, send),
        false, sparse = true, formattedTree = "", shellWindowId = 38)
    private val read = send.copy(id = 4, label = "Read", role = "txt", clickable = false)
    private val cleared = field.copy(label = "")
    private val bubble = read.copy(label = field.label)

    @Test fun singleRepaintDuringTreeReadWakesOnceWithoutWaitingForAnotherFrame() = runTest {
        val frames = MutableStateFlow(40L)
        val seen = frames.value
        repeat(12) { frames.value++ }
        SkydiveFeedback.awaitNextFrame(frames, 600L, seen)
        assertEquals(7L, testScheduler.currentTime)
        SkydiveFeedback.awaitNextFrame(frames, 600L, frames.value)
        assertEquals(55L, testScheduler.currentTime)
        SkydiveFeedback.awaitNextFrame(frames, 3L, frames.value)
        assertEquals(58L, testScheduler.currentTime)
    }

    @Test fun changedSurfaceCannotProvideReceiptOrReleaseAQueuedTouch() {
        assertTrue(SkydiveFeedback.sameMessageSurface(page, page, ""))
        val native = page.copy(shellWindowId = null)
        assertTrue(SkydiveFeedback.sameMessageSurface(native, native, "38.1"))
        assertFalse(SkydiveFeedback.sameMessageSurface(native, native, ""))
        for (other in listOf(page.copy(displayId = 8), page.copy(shellWindowId = 39),
            page.copy(shellWindowId = null), page.copy(translatedRoot = true),
            page.copy(width = 701), page.copy(height = 950), page.copy(pkg = "other"))) {
            assertFalse(SkydiveFeedback.sameMessageSurface(page, other, ""))
            assertFalse(SkydiveFeedback.sameSendTarget(page, other, "", send, 620, 875))
        }
    }

    @Test fun lateChangesBeforeClaimBlockInputAndNeverRedirectCoordinates() {
        fun canSend(vararg items: UiItem) =
            SkydiveFeedback.sameSendTarget(page, page.copy(items = items.toList()), "", send, 620, 875)
        assertTrue(canSend(field.copy(focused = false), send.copy(id = 5)))
        assertFalse(canSend(field.copy(label = "今晚出发"), send))
        assertFalse(canSend(field, send.copy(leftPx = 580)))
        assertFalse(canSend(field, send.copy(enabled = false)))
        assertFalse(canSend(field, send.copy(clickable = false)))
        assertFalse(canSend(field, send.copy(label = "发送商品")))
        assertFalse(canSend(field, send, send.copy(id = 6, label = "取消")))
        assertFalse(canSend(field, send, send.copy(id = 6, checkable = true, clickable = false, label = "")))
        assertFalse(canSend(cleared, send))
        assertFalse(canSend(send))
        assertFalse(SkydiveFeedback.sameSendTarget(page, page, "", send, 710, 880))
    }

    @Test fun unrelatedStatusOrUnchangedDraftCannotLiftDuplicateSendGuard() {
        val receipt = SkydiveFeedback.Message(page.items)
        val progress = SkydiveTapProgress.Session(5L)
        val key = SkydiveTapProgress.sendKey(page, "")
        progress.dispatched(key, 0)
        for (items in listOf(listOf(field, read), listOf(field, bubble), listOf(read),
            listOf(cleared, read.copy(clickable = true)), listOf(cleared.copy(resId = "other"), read),
            listOf(cleared.copy(label = "新草稿"), read), listOf(cleared, field, read))) {
            val result = receipt.update(items)
            assertEquals(Update.PENDING, result)
            progress.observed(result)
            assertTrue(progress.blocksSend(key, 600L))
        }
        assertEquals(Update.VISIBLE, receipt.update(listOf(cleared, bubble)))
        assertEquals(Update.VISIBLE, receipt.update(listOf(cleared, read)))
        assertEquals(Update.VISIBLE, receipt.update(listOf(bubble)))
        assertEquals(Update.FAILED, receipt.update(listOf(field, read.copy(label = "发送失败"))))
    }

    @Test fun receiptLossStopsWithoutTryingAnotherBackend() {
        var calls = 0
        fun attempt(valid: Boolean, accepted: Boolean) =
            SkydiveFeedback.terminalTapResult(CliSingleInput.send({ valid }) {
                calls++
                accepted
            })
        assertEquals("stale_screen_hit", attempt(false, true)?.mode)
        assertEquals(0, calls)
        val uncertain = requireNotNull(attempt(true, false))
        assertFalse(uncertain.changed)
        assertEquals("tap_dispatched", uncertain.mode)
        assertEquals(1, calls)
        assertNull(attempt(true, true)) // normal post-action verification is still mandatory
        assertEquals(2, calls)
        assertNull(SkydiveFeedback.terminalTapResult(null))
    }

    @Test fun repaintCannotMoveThePinnedButtonToAnotherListItem() {
        val button = send.copy(label = "查看", resId = "view")
        val description = field.copy(editable = false, focused = false, clickable = false,
            role = "txt", label = "北门", resId = "title")
        val before = page.copy(items = listOf(description, button))
        fun permits(vararg items: UiItem) = SkydiveFeedback.sameTapTarget(
            before, before.copy(items = items.toList()), button, 620, 875)
        assertTrue(permits(description, button.copy(id = 5)))
        assertFalse(permits(description.copy(label = "南门"), button))
        assertFalse(permits(description, button.copy(enabled = false)))
        assertFalse(permits(description, button.copy(leftPx = 562)))
        assertFalse(permits(description, button, button.copy(id = 7, label = "关闭")))
        assertFalse(permits(description, button, read.copy(isPassword = true)))
        assertTrue(SkydiveFeedback.sameTapTarget(page, page, field, 180, 875))
        assertFalse(SkydiveFeedback.sameTapTarget(page,
            page.copy(items = listOf(field.copy(focused = false), send)), field, 180, 875))
    }
}
