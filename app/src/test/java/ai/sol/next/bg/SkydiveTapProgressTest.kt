// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveTapProgressTest {
    private val button = UiItem(
        3, "btn", "更多", "", "id/more", "Button", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = true, editable = false, checkable = false, checked = false, scrollable = false,
        focused = false, isPassword = false, isWebView = false,
    )
    private val page = ScreenRead(7, "demo", 720, 1600, listOf(button, button.copy(id = 4, label = "记录 31")),
        hasWebView = false, sparse = false, formattedTree = "")
    private val history = SkydiveTapProgress()
    private val feed = VirtualScreenFeed()
    private val session = history.session(feed, 1L)
    private fun key(screen: ScreenRead = page, window: String = "1", visual: Long = 10L) =
        SkydiveTapProgress.tapKey(screen, window, listOf(button), visual)
    private val pending = SkydiveActionOutcome(false, "tap_dispatched")

    private fun twoQuietAttempts() {
        assertFalse(session.blocksTap(key(), 0L))
        session.record(key(), pending, 30L)
        assertFalse(session.blocksTap(key(), 60L))
        session.record(key(), pending, 100L)
        assertTrue(session.blocksTap(key(), 130L))
    }

    @Test fun quietLoopStopsAndBlockedCallsDoNotExtendItsLifetime() {
        twoQuietAttempts()
        assertTrue(session.blocksTap(key(), 8_099L))
        assertFalse(session.blocksTap(key(), 8_100L))
        session.record(key(), pending, 8_101L)
        assertFalse(session.blocksTap(key(), 8_103L))
    }

    @Test fun observationDoesNotClearHistoryButOwnerAndDisplayChangesDo() {
        twoQuietAttempts()
        assertTrue(history.session(feed, 1L).blocksTap(key(page.copy(stateId = "next")), 250L))
        assertFalse(history.session(VirtualScreenFeed(), 1L).blocksTap(key(), 250L))
        assertFalse(history.session(feed, 2L).blocksTap(key(), 250L))
    }

    @Test fun switchingWindowsPagesCountersOrPixelsRestoresProgress() {
        val next = page.copy(items = listOf(button, page.items.last().copy(label = "记录 32")))
        for (other in listOf(key(next), key(window = "dialog"), key(visual = 20L),
            key(page.copy(displayId = 8)), key(page.copy(pkg = "other")))) {
            twoQuietAttempts()
            assertFalse(session.blocksTap(other, 170L))
            assertFalse(session.blocksTap(key(), 180L))
        }
    }

    @Test fun repeatedNavigationNeverConsumesQuietBudget() {
        repeat(100) { i ->
            val now = i * 350L
            val tab = button.copy(label = if (i % 2 == 0) "Clock" else "Stopwatch")
            val target = SkydiveTapProgress.tapKey(page, "1", listOf(tab), 0L)
            assertFalse(session.blocksTap(target, now))
            session.record(target, SkydiveActionOutcome(true, "precision"), now + 75)
        }
        twoQuietAttempts()
        // Explicit tap series, batch and continuous surfaces do not bind a quiet key.
        assertFalse(session.blocksTap(null, 200L))
        assertFalse(session.blocksTap(key(), 220L))
    }

    @Test fun gamesCanvasWebAndNonButtonsNeverEnterQuietCache() {
        assertNull(key(page.copy(hasCanvasSurface = true)))
        assertNull(key(page.copy(hasWebView = true)))
        assertNull(key(page.copy(sparse = true)))
        for (item in listOf(button.copy(isPassword = true), button.copy(editable = true),
            button.copy(role = "ocr"), button.copy(label = "发送"), button.copy(checkable = true),
            button.copy(label = "7"), button.copy(enabled = false))) {
            assertNull(SkydiveTapProgress.tapKey(page, "1", listOf(item), 0L))
        }
        assertNull(SkydiveTapProgress.tapKey(page, "1", listOf(button, button), 0L))
    }

    @Test fun pendingSendIgnoresKeyboardAndFocusChangesButBindsDraftAndSession() {
        val editor = button.copy(editable = true, label = "你好")
        fun send(node: UiItem) = SkydiveTapProgress.sendKey(page.copy(items = listOf(node)), "1")
        val sent = send(editor)
        session.dispatched(sent, 10L)
        session.observed(SkydiveFeedback.Update.PENDING)
        session.resetTaps()
        assertTrue(session.blocksSend(send(editor.copy(focused = true, ny = 123)), 500L))
        assertFalse(session.blocksSend(send(editor.copy(label = "另一条")), 500L))
        assertFalse(history.session(VirtualScreenFeed(), 1L).blocksSend(sent, 500L))
        session.observed(SkydiveFeedback.Update.INTERRUPTED)
        assertTrue(session.blocksSend(sent, 15_009L))
        assertFalse(session.blocksSend(sent, 15_010L))
        session.dispatched(sent, 16_000L)
        session.observed(SkydiveFeedback.Update.VISIBLE)
        assertFalse(session.blocksSend(sent, 16_100L))
    }
}
