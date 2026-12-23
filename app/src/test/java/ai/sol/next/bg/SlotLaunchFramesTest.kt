// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SlotLaunchFramesTest {
    @Test fun directGpuOnlyNeedsOneRealSurfaceReadAfterSplash() {
        val frames = SlotLaunchFrames(100L, false, 12L)
        assertEquals(8L, frames.splashRemaining(292L))
        assertEquals(0L, frames.splashRemaining(300L))
        var reads = 0
        fun poll(now: Long) = frames.ready(now, 13, 185, true, false, true,
            { error("GPU doesn't publish a thumbnail") }, { reads++; true })
        assertFalse(poll(205))
        assertEquals(0, reads)
        assertTrue(poll(300))
        assertTrue(poll(332))
        assertEquals(1, reads)
    }

    @Test fun idleHiddenAndThrottledSlotsCanLackThumbnailsButCannotReuseAnOldFrame() {
        val frames = SlotLaunchFrames(200L, false, 5L)
        var seen = 0
        fun poll(epoch: Long, stamp: Long, active: Boolean = true, secure: Boolean = false) =
            frames.ready(500, epoch, stamp, active, secure, false,
                { since -> assertEquals(200L, since); null }, { seen++; true })
        assertFalse(poll(6, 199))
        assertFalse(poll(5, 200))
        assertFalse(poll(7, 204, active = false))
        assertFalse(poll(7, 208, secure = true))
        assertEquals(0, seen)
        assertTrue(poll(7, 213))
        assertFalse(poll(7, 213, secure = true))
        assertEquals(1, seen)
    }

    @Test fun blankFramesNeverVerifyAndANewFrameCanRecover() {
        val frames = SlotLaunchFrames(100L, false, 3)
        assertFalse(frames.ready(301, 4, 200, true, false, false, { false }, { error("stale fallback") }))
        assertFalse(frames.ready(342, 4, 200, true, false, false, { error("same frame") }, { true }))
        assertTrue(frames.ready(351, 5, 350, true, false, false, { true }, { error("duplicate read") }))
    }

    @Test fun alreadyOpenAppCanVerifyWithoutASecondLaunchOrAnArtificialDelay() {
        val frames = SlotLaunchFrames(10_000L, true, 21)
        assertEquals(0L, frames.splashRemaining(10_000L))
        assertTrue(frames.ready(10_000, 21, 9_882, true, false, false, { assertEquals(0L, it); true }, { null }))
    }

    @Test fun stalledMoveReleasesWaitersAndLateCompletionCannotRebind() = runBlocking {
        val old = Any()
        val slot = SlotDisplayBinding(old)
        assertTrue(slot.begin(old))
        val signal = checkNotNull(slot.pendingMove)
        slot.interrupt(SlotDisplayBinding.MOVE_TIMEOUT)
        withTimeout(100) { signal.await() }
        slot.moved(Any(), "app")
        assertEquals(SlotDisplayBinding.MOVE_TIMEOUT, slot.failure)
        assertNull(slot.current)
        assertNull(slot.candidate)
        assertFalse(slot.moving)
    }
}
