// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DeferredPreviewTest {
    private class Loop {
        var now = 0L
        var accepts = true
        val jobs = mutableListOf<Pair<Long, Runnable>>()
        val frames = mutableListOf<Long>()
        val preview = DeferredPreview({ now }, { cb, at ->
            if (accepts) jobs += at to cb
            accepts
        }, remove = { cb -> jobs.removeAll { it.second === cb } }) { frames += it }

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

    @Test fun leaseAtFirstWakeCanBeRetriedWithoutAnotherProducerFrame() {
        val loop = Loop()
        loop.preview.defer(14L, 80L)
        loop.wake()
        loop.preview.retry(14L, 100L)
        loop.preview.retry(14L, 130L)
        assertEquals(1, loop.jobs.size)
        loop.wake()
        assertEquals(100L, loop.now)
        assertEquals(listOf(14L, 14L), loop.frames)
        loop.preview.published()
        loop.preview.retry(14L, 180L)
        assertTrue(loop.jobs.isEmpty())
    }

    @Test fun retriesStopAfterThreeAndNewerFramesGetTheirOwnBudget() {
        val loop = Loop()
        loop.preview.defer(4L, 8L)
        repeat(4) {
            loop.wake()
            loop.preview.retry(4L, loop.now)
        }
        assertEquals(32L, loop.now)
        assertTrue(loop.jobs.isEmpty())
        loop.preview.defer(5L, 40L)
        loop.wake()
        loop.preview.retry(4L, 41L)
        assertTrue(loop.jobs.isEmpty())
        loop.preview.retry(5L, 50L)
        loop.wake()
        assertEquals(5L, loop.frames.last())
    }

    @Test fun hotReadOvertakesHiddenTimerAndOldRetryCannotReplaceIt() {
        val loop = Loop()
        loop.preview.defer(10L, 65L)
        loop.wake()
        loop.preview.retry(10L, 450L)
        loop.preview.defer(11L, 90L)
        loop.preview.retry(10L, 110L)
        assertEquals(1, loop.jobs.size)
        loop.wake()
        assertEquals(90L, loop.now)
        assertEquals(listOf(10L, 11L), loop.frames)
        assertTrue(loop.jobs.isEmpty())
    }

    @Test fun callbackBacklogOnlyAcceleratesHotReadbacks() {
        assertEquals(33L, SolVirtualDisplay.queuedReadInterval(33L, 1))
        assertEquals(16L, SolVirtualDisplay.queuedReadInterval(33L, 2))
        assertEquals(16L, SolVirtualDisplay.queuedReadInterval(22L, 3))
        assertEquals(8L, SolVirtualDisplay.queuedReadInterval(8L, 2))
        assertEquals(66L, SolVirtualDisplay.queuedReadInterval(66L, 2))
        assertEquals(450L, SolVirtualDisplay.queuedReadInterval(450L, 3))
    }

    @Test fun edgeChangeWakesReaderWithoutRelyingOnPaddingAlphaOrByteOrder() {
        val width = 320
        val height = 480
        val stride = width * 4 + 16
        val offset = 8
        val plane = ByteBuffer.allocateDirect(stride * height + offset)
        plane.position(offset)
        fun coarse() = SolDisplayGeometry.computeRawRgbaPixelHash(plane, width, height, stride, 4)
        fun sample() = mobileWakeHash(plane, width, height, stride, 4, coarse())
        val seed = coarse()
        val initial = sample()
        val edge = offset + stride * 455 + 315 * 4
        plane.put(edge + 3, 127.toByte())
        plane.put(edge, 7.toByte())
        plane.put(offset + stride * 455 + width * 4, 120.toByte())
        assertEquals(initial, sample())
        plane.put(edge, 48.toByte())
        assertEquals(seed, coarse())
        val changed = sample()
        assertNotEquals(initial, changed)
        plane.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(changed, sample())
        assertEquals(offset, plane.position())
        plane.limit(offset + stride * 410)
        assertEquals(seed, mobileWakeHash(plane, width, height, stride, 4, seed))
        assertEquals(0L, mobileWakeHash(plane, width, height, stride, 4, 0L))
    }
}
