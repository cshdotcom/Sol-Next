// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayStartupTest {
    @Test fun lateSystemCallbackCannotStopTheNextProjection() {
        val owner = ProjectionOwner()
        val first = Any()
        val second = Any()
        val stopped = mutableListOf<String>()
        owner.bind(first) { stopped += "first" }
        val staleCallback = { if (owner.owns(first)) owner.clear(stopService = true) }
        owner.clear(stopService = false)
        owner.bind(second) { stopped += "second" }
        staleCallback()
        assertTrue(owner.owns(second))
        assertFalse(owner.owns(first))
        assertTrue(stopped.isEmpty())
        owner.clear(stopService = true)
        owner.clear(stopService = true)
        assertEquals(listOf("second"), stopped)
    }

    @Test fun ownerUsesIdentityAndIsClearedBeforeServiceTeardown() {
        val owner = ProjectionOwner()
        data class Ticket(val display: Int)
        val first = Ticket(7)
        val second = Ticket(7)
        var stillOwned = true
        owner.bind(first) { stillOwned = owner.owns(first); error("service gone") }
        assertFalse(owner.owns(second))
        owner.clear(stopService = true)
        assertFalse(stillOwned)
        owner.bind(second) {}
        assertTrue(owner.owns(second))
    }

    @Test fun destructionDoesNotIssueAnotherStopOrAffectAHeadlessReplacement() {
        val owner = ProjectionOwner()
        val first = Any()
        var stops = 0
        owner.bind(first) { stops++ }
        owner.clear(stopService = false)
        assertFalse(owner.owns(first))
        owner.clear(stopService = true)
        assertEquals(0, stops)
    }

    @Test fun acquisitionFailureUnwindsWorkerThenReaderEvenWhenQuitFails() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("looper unavailable")
        val actual = runCatching {
            displayStage({ calls += "closeReader" }) {
                displayStage({ calls += "quit"; error("already terminated") }) {
                    throw failure
                }
            }
        }.exceptionOrNull()
        assertSame(failure, actual)
        assertEquals(listOf("quit", "closeReader"), calls)
    }

    @Test fun successfulConstructionLeavesCleanupToTheDisplay() {
        var calls = 0
        val id = displayStage({ calls++ }) { 21 }
        assertEquals(21, id)
        assertEquals(0, calls)
    }

    @Test fun listenerFailureRollsBackAfterTheShellDisplayWasAllocated() {
        val closed = mutableListOf<Int>()
        val id = displayStage({ closed += -1 }) { 27 }
        val failure = IllegalArgumentException("cannot install capture listener")
        val thrown = runCatching { displayStage({ closed += id }) { throw failure } }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals(listOf(id), closed)
    }
}
