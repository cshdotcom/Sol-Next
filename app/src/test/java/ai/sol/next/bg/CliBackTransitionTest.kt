// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CliBackTransitionTest {
    @Test fun transitionDuringInputIsLatchedWithoutWaitingOrProbingTwice() = runBlocking {
        var reads = 0
        val transition = CliBackTransition { ++reads == 1 }
        assertTrue(transition.await({ error("unexpected event wait") }, { error("unexpected frame wait") }))
        assertTrue(transition.changed())
        assertEquals(1, reads)
    }

    @Test fun eventTransitionSkipsSettleAndCannotBeUndoneByAnotherProbe() = runBlocking {
        var reads = 0
        var waits = 0
        val transition = CliBackTransition { ++reads == 2 }
        assertTrue(transition.await({ waits++ }, { error("already changed") }))
        assertTrue(transition.changed())
        assertEquals(2, reads)
        assertEquals(1, waits)
    }

    @Test fun stableChangedFrameDoesNotRequireAnotherTreeScan() = runBlocking {
        var reads = 0
        val transition = CliBackTransition { reads++; false }
        assertTrue(transition.await({}, { true }))
        assertTrue(transition.changed())
        assertEquals(2, reads)
    }

    @Test fun unchangedOrLateFrameRequiresEveryWaitAndFinalCheck() = runBlocking {
        for (late in listOf(true, false)) {
            val calls = mutableListOf<String>()
            val transition = CliBackTransition {
                calls += "read"
                late && calls.size == 5
            }
            assertEquals(late, transition.await({ calls += "event" }, { calls += "settle"; false }))
            assertEquals(listOf("read", "event", "read", "settle", "read"), calls)
        }
    }

    @Test fun noFrameSignatureKeepsTheEventRecheck() = runBlocking {
        var reads = 0
        var waits = 0
        assertFalse(CliBackTransition { reads++; false }.await({ waits++ }))
        assertEquals(2, reads)
        assertEquals(1, waits)
    }

    @Test fun ambiguousIsolatedKeyOrAcceptedKeyNeverFallsThroughToAnotherGesture() {
        assertTrue(CliBackTransition.stopAfterKey(accepted = false, isolated = true))
        assertTrue(CliBackTransition.stopAfterKey(accepted = true, isolated = true))
        assertTrue(CliBackTransition.stopAfterKey(accepted = true, isolated = false))
        assertFalse(CliBackTransition.stopAfterKey(accepted = false, isolated = false))
    }

    @Test fun cancellationDuringEventWaitDoesNotProbeOrDispatchAgain() {
        var reads = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                CliBackTransition { reads++; false }.await({ throw CancellationException() }, { error("cancelled") })
            }
        }
        assertEquals(1, reads)
    }
}
