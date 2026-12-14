/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class OneEuroTouchFilterTest {

    @Test
    fun downPassesThroughWithZeroLatency() {
        val filter = OneEuroTouchFilter(density = 3f)
        val start = Offset(123.5f, 456.25f)
        assertEquals(start, filter.down(1L, start, 1000L))
    }

    @Test
    fun stationaryTremorIsStronglyDamped() {
        val filter = OneEuroTouchFilter(density = 3f)
        filter.down(1L, Offset(200f, 300f), 0L)
        var maxDeviation = 0.0
        for (i in 1..20) {
            val jitterX = if (i % 2 == 0) 6f else -6f
            val jitterY = if (i % 2 == 0) -5f else 5f
            val out = filter.move(1L, Offset(200f + jitterX, 300f + jitterY), i * 8L)
            maxDeviation = maxOf(maxDeviation, hypot((out.x - 200f).toDouble(), (out.y - 300f).toDouble()))
        }
        // Raw jitter magnitude is ~7.8px; filtered output stays tightly centered
        assertTrue("Expected tremor damping (< 2.5px), got $maxDeviation", maxDeviation < 2.5)
    }

    @Test
    fun fastSwipeTracksCloselyWithoutHeavyLag() {
        val filter = OneEuroTouchFilter(density = 3f)
        filter.down(1L, Offset(100f, 400f), 0L)
        var last = Offset(100f, 400f)
        for (i in 1..15) {
            val targetX = 100f + i * 36f // 4500 px/s = 1500 dp/s fast flick
            last = filter.move(1L, Offset(targetX, 400f), i * 8L)
        }
        val finalTarget = 100f + 15 * 36f
        assertTrue("Fast swipe lag too large: target=$finalTarget actual=${last.x}", abs(finalTarget - last.x) < 12f)
    }

    @Test
    fun stationaryTapUpIgnoresCapacitiveLiftRoll() {
        val filter = OneEuroTouchFilter(density = 3f)
        val anchor = Offset(240f, 520f)
        filter.down(1L, anchor, 0L)
        filter.move(1L, Offset(241f, 520.5f), 16L)
        // Final lift-off frame rolls fingertip 18px away on glass
        val released = filter.up(1L, Offset(258f, 534f), 32L)
        assertTrue(
            "Lift roll should be suppressed for stationary tap: released=$released",
            hypot((released.x - anchor.x).toDouble(), (released.y - anchor.y).toDouble()) < 2.0,
        )
    }

    @Test
    fun fiveIndependentPointersAndInvalidInputsAreSafe() {
        val filter = OneEuroTouchFilter(density = 2f)
        for (id in 0L..4L) {
            val p = Offset(50f + id * 80f, 100f + id * 40f)
            assertEquals(p, filter.down(id, p, 100L))
        }
        // Backward or equal timestamp stays finite and stable
        val same = filter.move(2L, Offset(220f, 190f), 100L)
        assertEquals(Offset(210f, 180f), same)
        // NaN input never corrupts state
        val nan = filter.move(2L, Offset(Float.NaN, 10f), 116L)
        assertTrue(nan.x.isNaN())
        val after = filter.up(2L, Offset(211f, 181f), 132L)
        assertTrue(after.x.isFinite() && after.y.isFinite())
        filter.clear()
    }
}
