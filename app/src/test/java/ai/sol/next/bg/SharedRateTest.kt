// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SharedFrameStream.Pace
import ai.sol.next.bg.SharedFrameStream.Rate
import ai.sol.next.bg.SharedFrameStream.SharedFrameTimings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedRateTest {
    @Test fun correctPanelRoundingAndSufficientBuffersAtHighRates() {
        assertEquals(60, SolVirtualDisplay.sharedRefreshTarget(Float.NaN))
        assertEquals(144, SolVirtualDisplay.sharedRefreshTarget(144.00002f))
        assertEquals(144, SolVirtualDisplay.sharedRefreshTarget(165f))
        assertEquals(120, SolVirtualDisplay.sharedRefreshTarget(119.88f))
        for (hz in listOf(60, 72, 90, 120, 144)) {
            val limit = SolVirtualDisplay.sharedSlotLimit(300, 660, hz = hz)
            assertTrue(limit >= (hz + 4) / 5 + 2)
            val slots = LongArray(limit - 1)
            var previous = 0L
            repeat(hz * 8) { i ->
                val now = 1_000L + i * 1000L / hz
                assertEquals(now, SolVirtualDisplay.sharedPreviewDeadline(previous, now, false, true, hz))
                assertTrue(now - slots[i % slots.size] >= SolVirtualDisplay.RING_REUSE_COOLDOWN_MS)
                slots[i % slots.size] = now
                previous = now
            }
        }
    }

    @Test fun outputWindowCountsDistinctFramesAtNativeCadence() {
        val t = SharedFrameTimings()
        repeat(1440) { i ->
            val stamp = i * 1000L / 144 + 1
            t.arrive(stamp)
            t.publish(i.toLong(), stamp)
            t.publish(i.toLong(), stamp)
        }
        assertEquals(Rate(144, Pace.LIVE), t.rate(0, 10000, false))
        assertEquals(Rate(0, Pace.WAITING), t.rate(0, 11000, false))
    }

    @Test fun sparseAndStoppedProducersStayHonestAndCanResume() {
        val samples = SharedFrameTimings()
        assertEquals(Rate(0, Pace.STARTING), samples.rate(0, 999, false))
        repeat(5) { i ->
            val t = 200L * (i + 1)
            samples.arrive(t)
            samples.publish(i.toLong(), t)
            samples.publish(i.toLong(), t + 1)
        }
        assertEquals(Rate(5, Pace.LOW_INPUT), samples.rate(0, 1000, false))
        assertEquals(5L, samples.drain().count)
        assertEquals(Rate(4, Pace.LOW_INPUT), samples.rate(0, 1200, false))
        assertEquals(Rate(0, Pace.WAITING), samples.rate(0, 2000, false))
        repeat(60) {
            val t = 2001 + it * 1000L / 60
            samples.arrive(t)
            samples.publish(6L + it, t)
        }
        assertEquals(Rate(60, Pace.LIVE), samples.rate(0, 3000, false))
    }

    @Test fun delayedSamplerStillSeesOnlyTheMostRecentSecond() {
        val samples = SharedFrameTimings()
        repeat(360) {
            val t = it * 1000L / 60
            samples.arrive(t)
            if (it < 300 || it % 10 == 0) samples.publish(it.toLong(), t)
        }
        assertEquals(Rate(6, Pace.CAPTURE_SLOW), samples.rate(0, 5999, false))
        assertEquals(Rate(6, Pace.THERMAL), samples.rate(0, 5999, true))
        assertEquals(360L, samples.drain().buffers)
        assertEquals(Rate(6, Pace.CAPTURE_SLOW), samples.rate(0, 5999, false))
        samples.arrive(7000)
        assertEquals(Rate(0, Pace.CAPTURE_SLOW), samples.rate(0, 7000, false))
    }

    @Test fun sixtyHzFitsReuseFenceEvenWithOneSlotLeased() {
        val slots = SolVirtualDisplay.sharedSlotLimit(480, 1067)
        assertEquals(14, slots)
        assertEquals(6, SolVirtualDisplay.sharedSlotLimit(1080, 2400))
        assertTrue(SolVirtualDisplay.sharedSlotLimit(480, 1440) * 480 * 1440 * 4 <= 32 * 1024 * 1024)
        val lastUse = LongArray(slots - 1)
        var last = 0L
        repeat(600) { i ->
            val now = 1000 + i * 1000L / 60
            assertEquals(now, SolVirtualDisplay.sharedPreviewDeadline(last, now, false, true))
            assertEquals(now, SolVirtualDisplay.sharedPreviewDeadline(last, now, true, true))
            val slot = i % lastUse.size
            assertTrue(now - lastUse[slot] >= SolVirtualDisplay.RING_REUSE_COOLDOWN_MS)
            lastUse[slot] = now
            last = now
        }
        assertEquals(114L, SolVirtualDisplay.sharedPreviewDeadline(100, 107, false, true))
        assertEquals(140L, SolVirtualDisplay.sharedPreviewDeadline(100, 107, false))
    }
}
