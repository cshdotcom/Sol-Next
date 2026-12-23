// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class DeferredPreviewTest {
    private class Loop {
        var now = 0L
        var accepts = true
        val jobs = mutableListOf<Pair<Long, Runnable>>()
        val frames = mutableListOf<Long>()
        val preview = DeferredPreview({ now }, { cb, at ->
            if (accepts) jobs += at to cb
            accepts
        }) { frames += it }

        fun wake() {
            val (due, cb) = jobs.removeAt(0)
            now = due
            cb.run()
        }
    }

    @Test fun finalFrameOfBurstIsDeliveredEvenIfTheApplicationStopsDrawing() {
        val loop = Loop()
        loop.preview.defer(28, 116)
        loop.preview.defer(29, 116)
        assertEquals(1, loop.jobs.size)
        loop.wake()
        assertEquals(116L, loop.now)
        assertEquals(listOf(29L), loop.frames)
        assertTrue(loop.jobs.isEmpty())
    }

    @Test fun saturatedRingDoesNotPostPerFrameOrStarveWhenMoreFramesArrive() {
        val loop = Loop()
        val deadline = SolVirtualDisplay.RING_REUSE_COOLDOWN_MS + 1
        for (i in 1L..120L) loop.preview.defer(i, deadline + i)
        assertEquals(1, loop.jobs.size)
        loop.wake()
        assertEquals(deadline + 1, loop.now)
        assertEquals(listOf(120L), loop.frames)
    }

    @Test fun realPublishSuppressesAnOldWakeup() {
        val loop = Loop()
        loop.preview.defer(1, 16)
        loop.preview.published()
        loop.wake()
        assertTrue(loop.frames.isEmpty())
        assertTrue(loop.jobs.isEmpty())
    }

    @Test fun olderTimerCannotPrematurelyConsumeANewerBurst() {
        val loop = Loop()
        loop.preview.defer(2, 16)
        loop.preview.published()
        loop.preview.defer(3, 28)
        loop.wake()
        assertTrue(loop.frames.isEmpty())
        loop.wake()
        assertEquals(28L, loop.now)
        assertEquals(listOf(3L), loop.frames)
    }

    @Test fun rejectedPostDoesNotPoisonLaterFrames() {
        val loop = Loop()
        loop.accepts = false
        loop.preview.defer(1, 10)
        loop.accepts = true
        loop.preview.defer(0, 15)
        loop.preview.defer(2, 20)
        loop.wake()
        assertEquals(20L, loop.now)
        assertEquals(listOf(2L), loop.frames)
    }
}
