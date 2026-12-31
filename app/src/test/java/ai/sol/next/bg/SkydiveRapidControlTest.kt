// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SkydiveRapidControlTest {
    private val field = SkydiveVirtualCore.UiItem(
        2, "input", "原文", "输入", "draft", "EditText", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = true, editable = true, checkable = false, checked = false,
        scrollable = false, focused = true, isPassword = false, isWebView = false)
    private val before = SkydiveVirtualCore.ScreenRead(3, "test", 720, 1600, listOf(field),
        false, sparse = true, formattedTree = "")

    @Test fun onlyAnExactUniqueNativeEditCanShortenTheWait() {
        val receipt = checkNotNull(SkydiveReceipt.edit(before, field, "下一句", false))
        val typed = field.copy(label = "原文下一句")
        val after = before.copy(items = listOf(typed))
        assertTrue(receipt.observed(after))
        for (changed in listOf(typed.copy(label = "下一句"), typed.copy(resId = "other"),
            typed.copy(focused = false), typed.copy(label = "原文下一句！"), typed.copy(isPassword = true),
            typed.copy(nx = 62), typed.copy(isWebView = true), typed.copy(role = "ocr"),
            typed.copy(enabled = false), typed.copy(hint = typed.label))) {
            assertFalse(receipt.observed(after.copy(items = listOf(changed))))
        }
        for (moved in listOf(after.copy(displayId = 5), after.copy(pkg = "elsewhere"),
            after.copy(width = 690), after.copy(hasCanvasSurface = true), after.copy(hasWebView = true),
            after.copy(translatedRoot = true), after.copy(items = listOf(typed, typed)),
            after.copy(items = listOf(typed, typed.copy(resId = "other"))))) assertFalse(receipt.observed(moved))
        for (text in listOf("原文", "输入", "", " ", "a\nb", "x".repeat(96))) {
            assertNull(SkydiveReceipt.edit(before, field, text, true))
        }
        assertNull(SkydiveReceipt.edit(before, null, "a", false))
        assertNull(SkydiveReceipt.edit(before, field.copy(isPassword = true), "a", true))
        assertNull(SkydiveReceipt.edit(before.copy(items = listOf(field, field)), field, "a", true))
    }

    @Test fun paintDuringInputRequiresFreshProofAndTheSameWindow() = runTest {
        val seq = MutableStateFlow(100L)
        val receipt = checkNotNull(SkydiveReceipt.edit(before, field, "新值", true))
        val after = before.copy(items = listOf(field.copy(label = "新值")))
        suspend fun probe(window: String, seen: Long, result: SkydiveVirtualCore.ScreenRead) =
            SkydiveFrameGrid.awaitSettle(7L, ByteArray(64), "main", 16, 55, 280, seq,
                { 7L to ByteArray(64) }, { window }, nowMs = { testScheduler.currentTime },
                expectedTransition = { receipt.observed(result) }, sequenceBeforeDispatch = seen)
        val good = probe("main", 99, after)
        assertTrue(good.changed)
        assertEquals(16L, good.elapsedMs)
        assertFalse(probe("main", 100, after).changed)
        assertFalse(probe("main", 99, before).changed)
        assertTrue(probe("overlay", 99, after).windowChanged)
        assertFalse(probe("", 99, after).changed)
    }

    @Test fun frameAndEventWakeupsDoNotDependOnNextRepaint() = runTest {
        val seq = MutableStateFlow(3L)
        val events = MutableSharedFlow<String>()
        suspend fun attempt(seen: Long, enabled: Boolean): Pair<Boolean, Long> {
            val start = testScheduler.currentTime
            val byFrame = SkydiveFeedback.awaitContentHint(seq, seen, 500, enabled, events,
                { testScheduler.currentTime - start }) { it == "current" }
            return byFrame to (testScheduler.currentTime - start)
        }
        assertEquals(true to 20L, attempt(2, true))
        launch { delay(9); events.emit("wrong"); delay(24); events.emit("current") }
        assertEquals(false to 33L, attempt(3, true))
        launch { delay(9); seq.value++ }
        assertEquals(false to 120L, attempt(3, false))
        assertEquals(0, events.subscriptionCount.value)
        val waiting = async { attempt(4, true) }
        testScheduler.runCurrent()
        waiting.cancelAndJoin()
        assertEquals(0, events.subscriptionCount.value)
    }

    @Test fun firstMessageReadDoesNotWaitForAnotherFrameOrConfirmAnOldBubble() = runTest {
        val seq = MutableStateFlow(2L)
        val bubble = field.copy(editable = false, focused = false, role = "txt")
        val message = SkydiveFeedback.Message(listOf(field, bubble))
        SkydiveFeedback.waitForPulse(seq, 1L, 70L, 8L)
        assertEquals(8L, testScheduler.currentTime)
        assertEquals(SkydiveFeedback.Update.PENDING, message.update(listOf(bubble)))
        SkydiveFeedback.waitForPulse(seq, 2L, 70L, 28L)
        assertEquals(78L, testScheduler.currentTime)
        assertEquals(SkydiveFeedback.Update.VISIBLE, message.update(listOf(bubble, bubble)))
    }

    @Test fun sampledScrollPreservesEndpointsDeceleratesAndHoldsBeforeUp() {
        for (span in listOf(260, 400, 420, 440, 480, 520, 600)) for (sign in listOf(-1, 1)) {
            val start = 500 + sign * span / 2
            val end = 500 - sign * span / 2
            val anchors = SolAntiFlingSwipe.buildDeceleratedPathNorm(500, start, 500, end)
            val move = SolAntiFlingSwipe.scrollDurationMs(span)
            val tail = SolAntiFlingSwipe.SCROLL_TAIL_MS
            val stroke = checkNotNull(DragPath.plan(anchors, 0, move, tail, evenIntervals = true))
            assertEquals(start, stroke.ys.first())
            assertEquals(end, stroke.ys.last())
            assertEquals(move + tail, stroke.times.last())
            assertTrue(move + tail < SolAntiFlingSwipe.computeDurationMs(500,start,500,end) +
                SolAntiFlingSwipe.TERMINAL_SETTLE_MS)
            assertTrue(stroke.times.toList().zipWithNext().all { it.first < it.second })
            assertTrue(stroke.ys.toList().zipWithNext().all { (a,b) -> (a - b) * sign >= 0 })
            assertTrue(stroke.times.indices.filter { stroke.times[it] >= move }.all { stroke.ys[it] == end })
            assertTrue(stroke.times.count { it >= move } >= 8)
            assertTrue(stroke.times[1] < move / 5)
            assertTrue(kotlin.math.abs(stroke.ys[1] - start) > span / 5)
        }
    }
}
