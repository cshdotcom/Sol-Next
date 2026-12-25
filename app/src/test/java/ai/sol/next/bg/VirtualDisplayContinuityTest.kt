// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayContinuityTest {
    private data class Screen(val id: Int)

    @Test fun backOnlyClearsAnEmptyScreenAfterTheSameNavigation() {
        for (state in DisplayContentState.entries) {
            for (home in listOf(false, true)) {
                assertFalse(navigationCleared(home, false, state, ""))
                assertFalse(navigationCleared(home, true, state, null))
                assertFalse(navigationCleared(home, true, state, "com.android.settings"))
            }
            assertEquals(state == DisplayContentState.ACTIVE || state == DisplayContentState.FRAME_UNAVAILABLE,
                navigationCleared(false, true, state, ""))
        }
    }

    @Test fun platformLookupFailureIsDistinctFromAnAbsentDisplay() {
        var calls = 0
        val shell = { calls++; true }
        assertEquals(DisplayPresence.UNKNOWN, DisplayPresence.probe({ error("system busy") }, shell))
        assertEquals(DisplayPresence.LOST, DisplayPresence.probe({ false }, shell))
        assertEquals(0, calls)
        assertEquals(DisplayPresence.LIVE, DisplayPresence.probe({ true }, shell))
        assertEquals(1, calls)
    }

    @Test fun unverifiedShellReplyDoesNotMeanTheScreenWasRemoved() {
        assertEquals(DisplayPresence.UNKNOWN, DisplayPresence.probe({ true }, { null }))
        assertEquals(DisplayPresence.UNKNOWN, DisplayPresence.probe({ true }, { error("IPC interrupted") }))
        assertEquals(DisplayPresence.LOST, DisplayPresence.probe({ true }, { false }))
        assertEquals(DisplayPresence.LIVE, DisplayPresence.probe({ true }, { true }))
    }

    @Test fun bothHealthCommandsKeepOwnershipOnProbeFailureAndResumeNormally() {
        for (detailed in listOf(false, true)) {
            var cleanups = 0
            val expected = if (detailed) "OK:alive=1;state=2;group=4;paused=0;surf=1;pkg=app"
                else "ALIVE:720:1600:0:2:app"
            fun query(readState: () -> Int?, failMetadata: Boolean = false) =
                SolBgShellService.displayHealthReply(detailed, true, readState, { cleanups++ }) { state ->
                    if (failMetadata) error("Display metadata temporarily unavailable")
                    assertEquals(2, state)
                    expected
                }
            for (error in listOf(query({ error("DisplayManager busy") }), query({ 2 }, true))) {
                assertEquals("ERR:1:display_probe_unavailable", error)
                // Older clients treat any occurrence of this field as a detailed response.
                assertFalse(error.contains("alive="))
            }
            assertEquals(expected, query({ 2 }))
            assertEquals(0, cleanups)
        }
    }

    @Test fun bothHealthCommandsRetireOnlyConfirmedMissingOwnedDisplays() {
        for (detailed in listOf(false, true)) {
            val expected = if (detailed) "OK:alive=0;state=1;group=0;paused=0;surf=0;pkg=" else "DEAD"
            var cleanups = 0
            var probes = 0
            fun query(owned: Boolean) = SolBgShellService.displayHealthReply(
                detailed, owned, readState = { probes++; null }, cleanup = { cleanups++ },
            ) { error("Missing display must not provide a live response") }
            assertEquals(expected, query(false))
            assertEquals(0, probes)
            assertEquals(0, cleanups)
            assertEquals(expected, query(true))
            assertEquals(1, probes)
            assertEquals(1, cleanups)
        }
    }

    @Test fun temporaryLossBlocksBothInputAndFallbackUntilTheSameScreenRecovers() {
        val binding = DriverDisplayBinding<Screen>(isolated = false)
        val original = Screen(7)
        assertFalse(binding.required)
        binding.current = original
        for ((connected, verified) in listOf(true to false, false to true, false to false)) {
            assertFalse(binding.accepts(original, connected, verified))
            assertTrue(binding.required)
            assertSame(original, binding.current)
        }
        assertTrue(binding.accepts(original, connected = true, verified = true))
    }

    @Test fun delayedCleanupCannotReleaseAnotherInstanceEvenIfItsIdWasReused() {
        val binding = DriverDisplayBinding<Screen>(isolated = false)
        val old = Screen(9)
        binding.current = old
        assertTrue(binding.canRelease(old))
        val replacement = Screen(9)
        binding.current = replacement
        assertFalse(binding.canRelease(old))
        assertFalse(binding.accepts(old, connected = true, verified = true))
        assertTrue(binding.canRelease(replacement))
        assertTrue(binding.canRelease(null)) // Explicit release.
    }

    @Test fun anIsolatedSlotStillCannotFallbackWhenItHasNoScreen() {
        val binding = DriverDisplayBinding<Screen>(isolated = true)
        assertTrue(binding.required)
        assertFalse(binding.accepts(Screen(11), connected = true, verified = true))
    }
}
