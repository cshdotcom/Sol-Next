// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SkydiveReadbackTest {
    @Test fun useTheFirstVerifiedValueAndKeepTheTimerForMissingEvidence() = runTest {
        val clock = testScheduler
        suspend fun sample(arrival: Long, signal: Long?): Pair<Long, List<Long>> {
            val start = clock.currentTime
            val reads = mutableListOf<Long>()
            val signals = SkydiveReadback(now = { clock.currentTime }) { budget ->
                delay(minOf(signal ?: budget, budget))
                signal != null && signal < budget
            }
            val found = signals.checkAfter(95) {
                val elapsed = clock.currentTime - start
                reads.add(elapsed)
                elapsed.takeIf { it >= arrival }
            }
            assertNotNull(found)
            return (clock.currentTime - start) to reads
        }
        assertEquals(8L to listOf(8L), sample(4, 1))
        assertEquals(21L to listOf(21L), sample(20, 21))
        assertEquals(95L to listOf(8L, 95L), sample(70, 1))
        assertEquals(95L to listOf(95L), sample(90, null))
        assertEquals(95L to listOf(95L), sample(90, 92))
    }

    @Test fun noisyFramesNeverCauseEarlyFallbackOrAnotherAcceptedEdit() = runTest {
        val events = SkydiveReadback(now = { testScheduler.currentTime }) { true }
        for ((n, duration) in listOf(4 to 120L, 216 to 525L)) {
            val start = testScheduler.currentTime
            var writes = 0
            val outcome = SkydiveActionPolicy.verifyText("字".repeat(n), false, { "原稿" }, events) { _,_,_ ->
                writes++
                true
            }
            assertFalse(outcome.changed)
            assertEquals(1, writes)
            assertEquals(duration, testScheduler.currentTime - start)
        }
    }

    @Test fun earlyEditorChecksStillRejectLossAndPartialWrites() = runTest {
        val events = SkydiveReadback(now = { testScheduler.currentTime }) { true }
        for (value in listOf("原稿请继续", "原稿请", null)) {
            val start = testScheduler.currentTime
            var writes = 0
            val result = SkydiveActionPolicy.verifyText("请继续", false, {
                if (testScheduler.currentTime == start) "原稿" else value
            }, events) { _,_,_ -> writes++; true }
            assertEquals(value == "原稿请继续", result.changed)
            assertEquals(1, writes)
            assertEquals(8L, testScheduler.currentTime - start)
        }
    }

    @Test fun cancelledWaitDoesNotRunAnotherRead() = runTest {
        val frames = MutableStateFlow(22L)
        val signals = SkydiveReadback.frames(frames)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            signals.checkAfter(120L) { error("late input check") }
        }
        waiting.cancelAndJoin()
        frames.value++
        assertTrue(waiting.isCancelled)
        val next = async { signals.checkAfter(60L) { "current" } }
        assertEquals("current", next.await())
    }

    @Test fun oneShotFrameDuringInjectionPermitsOnlyAnIndependentProof() = runTest {
        suspend fun sample(before: Long?, sameWindow: Boolean, matches: Boolean): Pair<Boolean,Int> {
            val frames = MutableStateFlow(11L)
            var checks = 0
            val grid = ByteArray(64)
            val result = SkydiveFrameGrid.awaitSettle(1L, grid, beforeWindowSig = "app",
                minWaitMs = 24, quietWindowMs = 38, maxWaitMs = 240,
                frameSequence = frames, sequenceBeforeDispatch = before,
                snapshotProvider = { 1L to grid }, nowMs = { testScheduler.currentTime },
                windowSigProvider = { if (sameWindow) "app" else "" },
                expectedTransition = { checks++; matches })
            if (result.changed) assertEquals(24L, result.elapsedMs)
            return result.changed to checks
        }
        assertEquals(true to 1, sample(10, true, true))
        assertEquals(false to 1, sample(10, true, false))
        assertEquals(false to 0, sample(11, true, true))
        assertEquals(false to 0, sample(null, true, true))
        assertEquals(false to 0, sample(10, false, true))
    }

    @Test fun focusRequiresOneNewlyFocusedEditorOnTheSameSurface() {
        val item = SkydiveVirtualCore.UiItem(1,"input","", "", "field","EditText",
            0,0,200,40,100,20,0,0,200,40,clickable=true, editable=true, checkable=false,
            checked=false, scrollable=false, focused=false, isPassword=false, isWebView=false)
        val before = SkydiveVirtualCore.ScreenRead(4,"sample",720,1280,listOf(item),false,
            sparse=false,formattedTree="")
        val active = item.copy(focused=true)
        val after = before.copy(items=listOf(active))
        assertTrue(SkydiveReceipt.gainedFocus(before, after, item))
        for (invalid in listOf(before,after.copy(pkg="another"),after.copy(displayId=7),
            after.copy(items=listOf(active,active.copy(resId="other"))), after.copy(items=listOf(active,item)),
            after.copy(items=listOf(active.copy(isPassword=true))),after.copy(items=listOf(active.copy(enabled=false))),
            after.copy(items=listOf(active.copy(role="ocr"))))) {
            assertFalse(SkydiveReceipt.gainedFocus(before, invalid, item))
        }
        assertFalse(SkydiveReceipt.gainedFocus(after, after, active))
    }
}
