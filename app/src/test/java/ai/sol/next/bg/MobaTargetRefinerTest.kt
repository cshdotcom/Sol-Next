// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.MobaServoObservation
import ai.sol.next.kernel.SolNativeKernel.ViewportRect
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class MobaTargetRefinerTest {
    private val full = ViewportRect(0f, 0f, 999f, 999f)
    private val original = MobaServoObservation(0f, 0f, 0f, 0.3f, -0.1f, 0.8f, 0.7f)
    private val red = 0xffff3757.toInt()
    private val refiner = MobaTargetRefiner()

    @Test fun movingTargetWithHealthBarAtSixtySamplesPerSecond() {
        val w = 1067
        val h = 480
        for (frame in 0 until 3600) {
            val t = frame * 1000 / 60
            val tx = w * (0.635 + 0.076 * sin(t * 0.00112))
            val ty = h * (0.317 + 0.073 * sin(t * 0.00163))
            var rows = 0
            val result = refiner.refineRows(w, h, full, original) { _, y, width, buf ->
                rows++
                buf.fill(0, 0, width)
                val dy = (y + 0.5 - ty) / h
                if (dy in -0.109..-0.087) {
                    buf.fill(red, (tx - 0.12 * h).toInt(), (tx + 0.12 * h).toInt())
                } else if (dy in -0.078..0.078) {
                    for (px in (tx - 0.078 * h).toInt()..(tx + 0.078 * h).toInt()) {
                        val dx = (px + 0.5 - tx) / h
                        if (dx * dx + dy * dy in 0.038 * 0.038..0.078 * 0.078) buf[px] = red
                    }
                }
            }
            assertEquals(30, rows)
            assertTrue("missed frame $frame", result.enemyWeight >= 3.2f)
            val ex = result.enemyWeightedX / result.enemyWeight * w
            val ey = result.enemyWeightedY / result.enemyWeight * h
            val dx = tx - w / 2.0
            val dy = ty - h / 2.0
            assertTrue("centre error at $frame", hypot(ex - dx, ey - dy) <= h * 0.028)
            assertTrue("off axis at $frame", ex * dx + ey * dy > 0.95 * hypot(ex, ey) * hypot(dx, dy))
        }
    }

    @Test fun currentTargetWinsSmallSizeChangesButNeverSurvivesAMissingFrame() {
        fun sample(first: Boolean, second: Boolean) = refiner.refineRows(800, 480, full, original) { _, y, w, buf ->
            buf.fill(0, 0, w)
            if (y in 120..159) {
                if (first) buf.fill(red, 240, 280)
                if (second) buf.fill(red, 510, 565)
            }
        }
        assertTrue(sample(true, false).enemyWeightedX < 0f)
        assertTrue(sample(true, true).enemyWeightedX < 0f)
        assertSame(original, sample(false, false))
        assertTrue(sample(true, true).enemyWeightedX > 0f)
        assertTrue(sample(true, false).enemyWeightedX < 0f)
        refiner.reset()
        assertTrue(sample(true, true).enemyWeightedX > 0f)
    }

    @Test fun healthStripAloneRetainsHazardAndHealth() {
        val r = refiner.refineRows(1000, 500, full, original) { _, y, width, dst ->
            dst.fill(0, 0, width)
            if (y in 120..132) dst.fill(red, 650, 755)
        }
        assertTrue(r.enemyWeight >= 3.2f)
        assertEquals(0.20f, r.enemyWeightedX / r.enemyWeight, 0.02f)
        assertEquals(-0.25f, r.enemyWeightedY / r.enemyWeight, 0.02f)
        assertEquals(original, r.copy(enemyWeightedX = 0f, enemyWeightedY = 0f, enemyWeight = 0f))
    }

    @Test fun crossingBodiesPreferTheApproachDirectionAndResetOnBlank() {
        for (sign in listOf(-1, 1)) {
            refiner.reset()
            for (step in -18..20) {
                val dx = sign * step * 4
                val result = refiner.refineRows(800, 480, full, original) { _, y, w, buf ->
                    buf.fill(0, 0, w)
                    if (y in 130..165) {
                        buf.fill(red, 380 + dx, 420 + dx)
                        if (step > -12) buf.fill(red, 380 - dx, 420 - dx)
                    }
                }
                if (step >= 10) assertTrue("switch at $step, direction $sign", result.enemyWeightedX * sign > 0)
            }
            assertSame(original, refiner.refineRows(800, 480, full, original) { _, _, _, dst -> dst.fill(0) })
        }
    }

    @Test fun partlyOccludedTargetCannotTransferItsLockToADistantRival() {
        fun readFrame(visibleRows: Int, distractor: Boolean) =
            refiner.refineRows(800, 480, full, original) { _, y, w, buf ->
                buf.fill(0, 0, w)
                if (y in 140 until 140 + visibleRows * 10) buf.fill(red, 500, 528)
                if (distractor && y in 120 until 160) buf.fill(red, 205, 255)
            }
        assertTrue(readFrame(4, false).enemyWeightedX > 0)
        repeat(20) {
            assertTrue(readFrame(2, true).enemyWeightedX > 0)
            assertTrue(readFrame(4, true).enemyWeightedX > 0)
        }
        val lock = refiner.generation
        assertSame(original, readFrame(0, true))
        assertFalse(refiner.confirmed)
        assertTrue(readFrame(4, true).enemyWeightedX > 0f)
        assertEquals(lock, refiner.generation)
        repeat(90) { readFrame(0, true) }
        assertTrue(readFrame(0, true).enemyWeightedX < 0f)
        assertTrue(refiner.generation > lock)
        assertSame(original, readFrame(0, false))
    }

    @Test fun uiWarningsAndUncertainPixelsLeaveNativeObservationUntouched() {
        val native = original.copy(hazardScore = 4f, enemyWeight = 8f)
        val result = refiner.refineRows(1000, 500, full, native) { _, y, width, dst ->
            dst.fill(0, 0, width)
            dst.fill(red, 0, 40)
            if (y < 140 || y > 300) dst.fill(red, 50, 185)
            if (y > 265) dst.fill(red, 715, 950)
            if (y in 195..273) dst.fill(red, 430, 580)
            if (y in 112..122) dst.fill(red, 690, 693)
        }
        assertSame(native, result)
        assertSame(native, refiner.refineRows(1000, 500, full, native) { _, _, _, dst -> dst.fill(red) })
    }

    @Test fun resizedAndLetterboxedFramesNeverReuseOldTarget() {
        val vp = ViewportRect(100f, 200f, 899f, 799f)
        val first = refiner.refineRows(1000, 1000, vp, original) { x, y, width, dst ->
            assertEquals(100, x)
            assertEquals(800, width)
            assertTrue(y in 200..799)
            dst.fill(0)
            if (y in 340..360) dst.fill(red, 500, 645)
        }
        assertTrue(first.enemyWeight > 3f)
        assertSame(original, refiner.refineRows(800, 380, full, original) { _, _, _, dst -> dst.fill(0) })
        assertSame(original, refiner.refineRows(800, 380, vp.copy(right = Float.NaN), original) { _, _, _, _ -> fail() })
    }

    @Test fun threeMovingActorsResolveAfterOcclusionAtUnevenIntervals() {
        for (interval in listOf(7L, 11L, 16L, 33L)) {
            refiner.reset()
            var t = 0L
            while (t < 1700L) {
                val primary = 276 + t.toInt() / 4
                val decoy = 728 - t.toInt() / 4
                val obs = refiner.refineRows(1000, 500, full, original, t) { _, y, width, dst ->
                    dst.fill(0, 0, width)
                    if (y in 142..188) {
                        dst.fill(red, primary - 23, primary + 23)
                        if (t > 180) dst.fill(red, decoy - 23, decoy + 23)
                    }
                    if (t > 140 && y in 230..272) dst.fill(0xffe02f84.toInt(), 700 - t.toInt()/5, 747 - t.toInt()/5)
                }
                if (t >= 1220L) {
                    assertTrue("at $t / $interval", refiner.confirmed)
                    assertEquals(primary.toFloat(), (obs.enemyWeightedX / obs.enemyWeight + .5f) * 1000f, 10f)
                }
                t += interval + if ((t / interval) % 7L == 2L) 4L else 0L
            }
        }
    }

    @Test fun tintedRivalAndBriefDropoutDoNotCreatePhantomAttacks() {
        val id = MobaIdentityLock()
        fun frame(t: Long, primary: Boolean, rival: Boolean): Boolean {
            id.begin(t)
            if (rival) id.add(.19f, -.12f, .09f, .09f, 22, 0xffca477e.toInt(), false)
            if (primary) id.add(.14f, -.12f, .09f, .09f, 23, red, false)
            return id.select()
        }
        repeat(10) { assertTrue(frame(16L * it, true, it > 3)) }
        val lock = id.generation
        assertFalse(frame(170L, false, false))
        assertFalse(id.confirmed)
        assertTrue(frame(191L, true, true))
        assertEquals(.14f, id.x, .001f)
        assertEquals(lock, id.generation)
        assertTrue(frame(500L, false, true))
        assertTrue(id.generation > lock)
    }
}
