// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccessibilityPairingEventsTest {
    @Test fun burstKeepsOnlyLastReadAndDoesNotPostponeIt() = runTest {
        val events = AccessibilityPairingEvents(StandardTestDispatcher(testScheduler))
        val reads = mutableListOf<Int>()
        events.submit(this) {
            reads += 0
            events.submit(this) { reads += 1 }
        }
        runCurrent()
        repeat(100) { i -> events.submit(this) { reads += i + 2 } }
        advanceTimeBy(299L)
        assertEquals(listOf(0), reads)
        events.submit(this) { reads += 102 }
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(0, 102), reads)
        advanceUntilIdle()
        events.submit(this) { reads += 103 }
        runCurrent()
        assertEquals(listOf(0, 102, 103), reads)
    }

    @Test fun clearBeforeDispatchOrDuringCooldownNeverReplaysOldSession() = runTest {
        val events = AccessibilityPairingEvents(StandardTestDispatcher(testScheduler))
        val reads = mutableListOf<Int>()
        events.submit(this) { fail("cleared before dispatch") }
        events.clear()
        events.submit(this) { reads += 1 }
        runCurrent()
        events.submit(this) { fail("cleared during cooldown") }
        events.clear()
        events.submit(this) { reads += 2 }
        runCurrent()
        assertEquals(listOf(1, 2), reads)
        advanceUntilIdle()
        assertEquals(listOf(1, 2), reads)
    }

    @Test fun cancelledOwnerCannotStrandOrOverwriteAnActiveOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = AccessibilityPairingEvents(dispatcher)
        val cancelled = CoroutineScope(dispatcher + Job())
        events.submit(cancelled) { fail("cancelled worker") }
        cancelled.cancel()
        var reads = 0
        events.submit(this) { reads++ }
        events.submit(cancelled) { fail("already cancelled") }
        advanceUntilIdle()
        assertEquals(1, reads)
    }

    @Test fun cancellationDuringWaitRetainsWakeupForReplacementOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = AccessibilityPairingEvents(dispatcher)
        val old = CoroutineScope(dispatcher + Job())
        val reads = mutableListOf<Int>()
        events.submit(old) { reads += 1 }
        runCurrent()
        events.submit(old) { fail("stale tail") }
        events.submit(this) { reads += 2 }
        old.cancel()
        advanceUntilIdle()
        assertEquals(listOf(1, 2), reads)
    }

    @Test fun disappearingWindowAndCancelledReadDoNotPoisonQueue() = runTest {
        val events = AccessibilityPairingEvents(StandardTestDispatcher(testScheduler))
        var reads = 0
        events.submit(this) {
            events.submit(this) {
                events.submit(this) { reads++ }
                throw CancellationException("window closed")
            }
            throw IllegalStateException("window no longer exists")
        }
        advanceUntilIdle()
        assertEquals(1, reads)
    }

    @Test fun onlyFocusedPhoneSettingsApplicationCanStartARead() {
        val trusted = setOf("com.android.settings")
        fun root(display: Int = 0, focused: Boolean = true, id: Int = 4, rootId: Int = id,
                 pkg: String? = "com.android.settings") =
            PairingWindow.trusted(display, focused, id, rootId, pkg, trusted)
        assertNotNull(root())
        assertNull(root(display = 3))
        assertNull(root(display = -1))
        assertNull(root(focused = false))
        assertNull(root(id = -1))
        assertNull(root(rootId = 7))
        assertNull(root(pkg = null))
        assertNull(root(pkg = "com.android.settings.fake"))
        assertNull(root(pkg = "com.android.systemui"))
        assertNotEquals(root(), root(id = 7))
    }

    @Test fun rejectsCrossWindowOrPrivateNodes() {
        val window = PairingWindow(4, "com.android.settings")
        assertTrue(window.accepts(4, window.pkg, true, false))
        assertFalse(window.accepts(5, window.pkg, true, false))
        assertFalse(window.accepts(4, null, true, false))
        assertFalse(window.accepts(4, "other", true, false))
        assertFalse(window.accepts(4, window.pkg, false, false))
        assertFalse(window.accepts(4, window.pkg, true, true))
    }
}
