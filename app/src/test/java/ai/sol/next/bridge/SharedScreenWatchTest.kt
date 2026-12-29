// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SharedFrameStream
import ai.sol.next.bg.SharedScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedScreenWatchTest {
    private val initial = SharedScreen("ready", null, 32, 32, 1L, 32, 32, 32, 32, emptyMap(), 100L, 123L, "")

    @Test fun boundedMotionPatchUsesInclusiveCoordinatesAcrossTheLastPartialStrip() {
        val box = MotionBounds.locate(12, 19) { y, rows, old, new ->
            old.fill(0)
            new.fill(0x121212)
            if (y == 0) old[6] = 0x880000
            else new[(rows - 1) * 12 + 11] = 0x0000ff
        }
        assertEquals(MotionBounds.Box(6, 0, 11, 18), box)
        assertNull(MotionBounds.locate(1, 1) { _, _, _, new -> new[0] = 0x101010 })
    }

    @Test fun motionDoesNotMistakeTreeOnlyChangesForNewPixels() = runBlocking {
        val result = SharedScreenWatch("motion", 1000L).waitFor(initial, { 100L }, { _, _, _, _ -> false }) {
            initial.copy(nodes = "changed")
        }
        assertFalse(result.matched)
    }

    @Test fun movingPixelsCannotMaskOrPretendToBeALabelChange() = runBlocking {
        var clock = 100L
        var frames = 0
        val result = SharedScreenWatch("ui", 1000L).waitFor(initial, { clock }, { epoch, captured, remaining, uiOnly ->
            assertTrue(uiOnly)
            assertEquals(frames + 1L, epoch)
            assertEquals(clock, captured)
            assertEquals(1000L - frames * 30L, remaining)
            true
        }) {
            clock += 30L
            frames++
            initial.copy(frameEpoch = 1L + frames, capturedAtUptimeMs = clock, visualSignature = 124L + frames,
                nodes = if (frames < 3) "ready" else "green")
        }
        assertTrue(result.ui && result.visual && result.matched)
        assertEquals(3, result.checks)
        assertEquals(90L, result.waitMs)
    }

    @Test fun identicalRepaintsDoNotCountAndWaitBudgetIsNotReset() = runBlocking {
        var clock = 0L
        val result = SharedScreenWatch("any", 200L).waitFor(initial, { clock }, { _, _, _, _ -> true }) {
            clock += 50L
            initial.copy(frameEpoch = clock, capturedAtUptimeMs = clock)
        }
        assertEquals(4, result.checks)
        assertFalse(result.ui || result.visual || result.matched)
    }

    @Test fun silentScreenStillNeedsFinalVerifiedRead() = runBlocking {
        val result = SharedScreenWatch("visual", 1000L).waitFor(initial, { 100L }, { _, _, _, _ -> false }) {
            initial.copy(nodes = "blue")
        }
        assertTrue(result.ui)
        assertFalse(result.matched)
        assertEquals(1, result.checks)
    }

    @Test fun revokedReadNeverReturnsPreviousFrame() = runBlocking {
        var denied = false
        try {
            SharedScreenWatch("any", 1000L).waitFor(initial, { 100L }, { _, _, _, _ -> true }) {
                throw IllegalStateException("revoked")
            }
        } catch (e: IllegalStateException) { denied = e.message == "revoked" }
        assertTrue(denied)
    }

    @Test fun exactPublicationCountDoesNotInterpolateOrReplayEpochs() {
        val timings = SharedFrameStream.SharedFrameTimings()
        timings.publish(1, 1000)
        timings.publish(1, 1015)
        timings.publish(8, 1050)
        val window = timings.drain()
        assertEquals(2L, window.count)
        assertArrayEquals(longArrayOf(1000L, 1050L), window.times)
        timings.publish(8, 2010)
        assertEquals(0L, timings.drain().count)
        repeat(300) { timings.publish(9L + it, 3000L + it) }
        val delayed = timings.drain()
        assertEquals(300L, delayed.count)
        assertEquals(256, delayed.times.size)
    }
}
