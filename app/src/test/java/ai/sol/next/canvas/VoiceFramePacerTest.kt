// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VoiceFramePacerTest {
    @Test fun quietScreenDoesNotDelayTheFirstWordOrConsumeUploadBudget() {
        val pace = VoiceFramePacer()
        pace.checked(100L, 2L, sent = false)
        assertEquals(450L, pace.waitMs(100L))
        pace.speech(215L, 4_000L)
        assertEquals(0L, pace.waitMs(215L))
        pace.checked(220L, 3L, sent = false)
        assertEquals(120L, pace.waitMs(220L))
        assertEquals(0L, pace.waitMs(340L))
    }

    @Test fun repeatedSpeechDoesNotBypassTheImageBudgetOrBankUnusedUploads() {
        val pace = VoiceFramePacer()
        pace.checked(100L, 2L, sent = true)
        assertEquals(1_800L, pace.waitMs(100L))
        repeat(500) { pace.speech(100L + it, 4_000L) }
        assertEquals(1L, pace.waitMs(749L))
        assertEquals(0L, pace.waitMs(750L))
        pace.checked(10_000L, 4L, sent = true)
        assertEquals(1_800L, pace.waitMs(10_000L))
    }

    @Test fun slowCaptureAndTransportRefusalBackOffEvenOnSpeechAndRecover() {
        val pace = VoiceFramePacer()
        pace.checked(100L, 160L, sent = false)
        pace.speech(110L, 4_000L)
        assertEquals(630L, pace.waitMs(110L))
        var time = 740L
        for (expected in listOf(250L, 500L, 1_000L, 2_000L, 2_000L)) {
            pace.blocked(time)
            pace.speech(time, 4_000L)
            assertEquals(expected, pace.waitMs(time))
            time += expected
        }
        pace.checked(time, 4L, sent = false)
        assertEquals(120L, pace.waitMs(time))
        pace.blocked(time + 120L)
        assertEquals(250L, pace.waitMs(time + 120L))
    }

    @Test fun speechWakesImmediatelyWithoutAQueueAndCancellationRetiresWaiter() = runTest {
        val pace = VoiceFramePacer()
        var wakes = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            pace.await(1_800L)
            wakes++
        }
        delay(5L)
        pace.speech(5L, 4_000L)
        delay(1L)
        assertTrue(worker.isCompleted)
        repeat(100) { pace.speech(6L, 4_000L) }
        val next = launch(start = CoroutineStart.UNDISPATCHED) {
            repeat(2) {
                pace.await(1_800L)
                wakes++
            }
        }
        delay(1L)
        assertEquals(2, wakes)
        next.cancelAndJoin()
        pace.speech(7L, 4_000L)
        assertEquals(2, wakes)
    }
}
