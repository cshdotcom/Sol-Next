// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveScreenObservationTest {
    private val action = LiveScreenObservation(1, 11, 80)
    @Test fun oneNewFrameArrivingDuringBinderCanWakeTheFirstRead() = runTest {
        val seq=MutableStateFlow(4L)
        var released=false
        action.awaitRead(seq,16,{action.changed(true,12,81)}) {
            try { delay(750) } finally { released=true }
        }
        assertEquals(16L,testScheduler.currentTime)
        assertTrue(released)
        assertEquals(0,seq.subscriptionCount.value)
    }

    @Test fun animationAndSameImageReblitsDoNotPassUntilQuiet() = runTest {
        val seq=MutableStateFlow(0L)
        launch {
            delay(10);seq.value=1
            delay(10);seq.value=2
            delay(8);seq.value=3
        }
        action.awaitRead(seq,16,{
            action.changed(true, 11+seq.value, if (seq.value<=1) 80 else 80+seq.value)
        }) { delay(500) }
        // The last distinct frame arrived at 28 ms. Count from that event.
        assertEquals(44L,testScheduler.currentTime)
        assertEquals(0,seq.subscriptionCount.value)
    }

    @Test fun transientReturnToOriginRestartsQuietTimeAndSameRedrawsDoNot() = runTest {
        val seq = MutableStateFlow(1L)
        launch {
            delay(4); seq.value = 2L
            delay(4); seq.value = 3L
            delay(6); seq.value = 4L
            delay(5); seq.value = 5L
        }
        action.awaitRead(seq, 16, {
            action.changed(true, 11 + seq.value, if (seq.value == 2L) 80L else 81L)
        }) { delay(120L) }
        assertEquals(24L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun invalidationWhileWaitingDoesNotReturnAnOldCandidate() = runTest {
        val seq = MutableStateFlow(1L)
        launch { delay(8); seq.value = 2L }
        action.awaitRead(seq, 16, { action.changed(seq.value == 1L, 12L, 81L) }) { delay(72L) }
        assertEquals(72L, testScheduler.currentTime)
        assertEquals(0, seq.subscriptionCount.value)
    }

    @Test fun unavailableUnchangedOrReassignedFramesKeepOrdinaryFallback() = runTest {
        for (hash in listOf(action.changed(false,12,90),action.changed(true,11,90),
            action.changed(true,12,0),action.changed(true,12,80),
            LiveScreenObservation(1,11,0).changed(true,12,90))) {
            assertEquals(0L,hash)
            val seq=MutableStateFlow(0L)
            val start=testScheduler.currentTime
            action.awaitRead(seq,16,{hash}) { delay(120) }
            assertEquals(120L,testScheduler.currentTime-start)
            assertEquals(0,seq.subscriptionCount.value)
        }
    }

    @Test fun fasterAccessibilityAndCancellationUnsubscribeBothReaders() = runTest {
        val seq=MutableStateFlow(1L)
        action.awaitRead(seq,28,{22L}) { delay(3) }
        assertEquals(3L,testScheduler.currentTime)
        val worker=launch { action.awaitRead(seq,28,{0L}) { delay(500) } }
        delay(1)
        assertEquals(1,seq.subscriptionCount.value)
        worker.cancelAndJoin()
        assertEquals(0,seq.subscriptionCount.value)
        assertEquals(4L,testScheduler.currentTime)
    }
}
