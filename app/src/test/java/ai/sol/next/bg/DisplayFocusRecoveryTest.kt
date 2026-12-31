// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class DisplayFocusRecoveryTest {
    @Test fun blockedRequestRunsOnceAfterLastInputReleases() {
        val state = DisplayFocusRecovery()
        assertFalse(state.request(10, true))
        assertFalse(state.request(50, true))
        assertFalse(state.take(60, true))
        assertNull(state.schedule())
        assertTrue(state.take(70, false))
        assertFalse(state.take(71, false))
    }

    @Test fun staleCancelledOrSupersededRequestCannotRestore() {
        val state = DisplayFocusRecovery()
        state.request(5, true)
        assertFalse(state.take(756, false))
        state.request(760, true)
        state.cancel()
        assertFalse(state.take(770, false))
        state.request(800, true)
        assertTrue(state.request(810, false))
        assertFalse(state.take(820, false))
    }

    @Test fun oneConfirmationAcrossBurstAndNoReplayOfOldTicket() {
        val state = DisplayFocusRecovery()
        val old = checkNotNull(state.schedule())
        repeat(128) { assertNull(state.schedule()) }
        state.cancel()
        val next = checkNotNull(state.schedule())
        assertFalse(state.consume(old))
        assertTrue(state.consume(next))
        assertFalse(state.consume(next))
    }
}
