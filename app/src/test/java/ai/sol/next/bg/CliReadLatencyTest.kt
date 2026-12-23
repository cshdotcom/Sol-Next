// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CliReadLatencyTest {
    @Test fun launchFrameMayWakeANewReadButCannotConfirmAnInput() = runTest {
        val origin = LiveScreenObservation(1L, 11L, 0L)
        val seq = MutableStateFlow(11L)
        launch { delay(40L); seq.value = 12L }
        origin.awaitRead(seq, 28L, { origin.loadingFrame(true, seq.value, 67L) }) { delay(320L) }
        assertEquals(68L, testScheduler.currentTime)
        assertEquals(0L, origin.changed(true, seq.value, 67L))
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun missingFirstFrameSamePixelsAndSecureScreensKeepOriginalTimeout() = runTest {
        val seq = MutableStateFlow(12L)
        val origin = LiveScreenObservation(1L, 11L, 34L)
        for (hash in listOf(origin.loadingFrame(false, 12L, 67L), origin.loadingFrame(true, 12L, 0L),
            origin.loadingFrame(true, 12L, 34L), origin.loadingFrame(true, 11L, 67L))) {
            val start = testScheduler.currentTime
            origin.awaitRead(seq, 16L, { hash }) { delay(180L) }
            assertEquals(180L, testScheduler.currentTime - start)
            assertEquals(0, seq.subscriptionCount.value)
        }
    }

    @Test fun ordinaryEventMayWinWhileAnimationIsStillRunning() = runTest {
        val origin = LiveScreenObservation(1L, 11L, 34L)
        val seq = MutableStateFlow(12L)
        launch { delay(8L); seq.value = 13L }
        origin.awaitRead(seq, 16L, { origin.loadingFrame(true, seq.value, seq.value) }) { delay(12L) }
        assertEquals(12L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun staleAndSupersededActionsDoNotMaskNewReadOnlyWake() {
        val action = LiveScreenObservation(1L, 11L, 34L)
        assertTrue(action.pendingFor(action, 901L))
        assertFalse(action.pendingFor(action, 902L))
        assertFalse(action.pendingFor(action, 0L))
        assertFalse(action.pendingFor(null, 1L))
        assertFalse(action.pendingFor(LiveScreenObservation(1L, 11L, 34L), 2L))
    }

    @Test fun firstGestureReusesOnlyMeasuredQuietTimeAndStillChecksTwice() = runTest {
        for ((quietMs, expectedMs) in listOf(0L to 95L, 50L to 45L, 150L to 17L)) {
            val start = testScheduler.currentTime
            var samples = 0
            val seq = MutableStateFlow(1L)
            assertTrue(SolVirtualDisplay.awaitSignatureSettled("", 190L, seq, { samples++; "launch" },
                stableWindowMs = 95L, nowMs = { testScheduler.currentTime },
                initialQuietMs = { quietMs + testScheduler.currentTime - start }))
            assertTrue(samples >= 4)
            assertEquals(expectedMs, testScheduler.currentTime - start)
            assertEquals(0, seq.subscriptionCount.value)
        }
    }

    @Test fun pendingBufferCancelsCreditEvenWithoutSignatureChange() = runTest {
        val seq = MutableStateFlow(1L)
        assertTrue(SolVirtualDisplay.awaitSignatureSettled("", 190L, seq, { "same" },
            stableWindowMs = 95L, nowMs = { testScheduler.currentTime },
            initialQuietMs = { if (testScheduler.currentTime == 0L) 120L else 0L }))
        assertEquals(95L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun animationResetsEntireFirstGestureWindow() = runTest {
        val seq = MutableStateFlow(1L)
        launch { delay(8L); seq.value = 2L }
        assertTrue(SolVirtualDisplay.awaitSignatureSettled("", 190L, seq, { seq.value.toString() },
            stableWindowMs = 95L, nowMs = { testScheduler.currentTime }, initialQuietMs = { 95L }))
        assertEquals(103L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun ordinaryTransitionCannotInheritLaunchTime() = runTest {
        val seq = MutableStateFlow(1L)
        assertTrue(SolVirtualDisplay.awaitSignatureSettled("before", 190L, seq, { "after" },
            stableWindowMs = 95L, nowMs = { testScheduler.currentTime }, initialQuietMs = { error("foreign time") }))
        assertEquals(95L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }
}
