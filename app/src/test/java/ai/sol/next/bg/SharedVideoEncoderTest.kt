// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SharedVideoEncoder.FrameGate
import ai.sol.next.bg.SharedVideoEncoder.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedVideoEncoderTest {
    @Test fun native144AcceptsDistinctBuffersAcrossSchedulerBursts() {
        val gate = FrameGate(144, 144)
        for (stamp in listOf(1L, 11_000_000L, 13_888_889L, 20_833_334L)) {
            assertTrue(gate.accept(stamp))
            assertFalse(gate.accept(stamp))
        }
    }

    @Test fun jitterNearNativeCadenceDoesNotHalveRate() {
        for (hz in listOf(60, 90, 120, 144)) {
            val gate = FrameGate(hz)
            repeat(hz * 30) { frame ->
                val stamp = 1_000_000_000L + frame * 1_000_000_000L / hz +
                    if (frame % 2 == 1) 500_000 else -500_000
                assertTrue(gate.accept(stamp))
                assertFalse(gate.accept(stamp))
            }
        }
    }

    @Test fun dropsExcessFramesWithoutRepeatingOrCatchingUpAfterPause() {
        val gate = FrameGate(60)
        val accepted = (0 until 144 * 10).count { gate.accept(it * 1_000_000_000L / 144) }
        assertEquals(600, accepted)
        assertFalse(gate.accept(1))
        assertTrue(gate.accept(30_000_000_000L))
        assertFalse(gate.accept(30_000_001_000L))
        assertTrue(gate.accept(30_017_000_000L))
    }

    @Test fun aSlowProducerNeverGetsPaddedTo144() {
        val gate = FrameGate(144)
        val frames = (0 until 5).flatMap { listOf(it * 200_000_000L, it * 200_000_000L) }
        assertEquals(5, frames.count(gate::accept))
    }

    @Test fun exactDimensionsOrRejectTheCodec() {
        val targets = SharedVideoEncoder.targets(1080, 2400, 165, 8, 16)
        assertEquals(Target(1080, 2400, 144), targets.first())
        assertTrue(targets.all { it.width == 1080 && it.height == 2400 && it.fps <= 144 })
        assertTrue(SharedVideoEncoder.targets(1080, 2400, 144, 16, 8).isEmpty())
        assertTrue(SharedVideoEncoder.targets(2400, 1080, 144, 8, 16).isEmpty())
        assertTrue(SharedVideoEncoder.targets(1081, 2400, 144, 1, 1).isEmpty())
        assertTrue(targets.zipWithNext().all { (a, b) -> a.fps >= b.fps })
        assertTrue(SharedVideoEncoder.targets(0, 1200, 60, 2, 2).isEmpty())
        assertTrue(SharedVideoEncoder.targets(1, 1, 120, 2, 2).isEmpty())
    }

    @Test fun rejectingHighRatesStillLeavesLowerRateProfiles() {
        val profiles = SharedVideoEncoder.targets(2400, 1080, 144, 2, 2)
        val plan = SharedVideoEncoder.probePlan(profiles)
        assertEquals(Target(2400, 1080, 144), plan.first())
        assertEquals(Target(2400, 1080, 120), plan[1])
        assertTrue(plan.all { it.width == 2400 && it.height == 1080 })
        assertTrue(plan.contains(Target(2400, 1080, 60)))
        assertTrue(plan.any { it.fps == 30 })
        assertEquals(listOf(Target(320, 240, 10)),
            SharedVideoEncoder.probePlan(SharedVideoEncoder.targets(320, 240, 10, 2, 2)))
    }

    @Test fun fallbackNeverSneaksInSmallerFrames() {
        val plan = SharedVideoEncoder.probePlan(listOf(
            Target(1080, 2400, 120), Target(1072, 2400, 144), Target(720, 1600, 144),
            Target(1080, 2400, 72), Target(1080, 2400, 72), Target(1080, 2400, 60),
        ))
        assertEquals(listOf(120, 72, 60), plan.map { it.fps })
        assertEquals(Target(1080, 2400, 72), SharedVideoEncoder.targets(1080, 2400, 72, 2, 2).first())
    }

    @Test fun rejectCroppedOrRenegotiatedFormat() {
        fun matches(w: Int = 1080, h: Int = 2400, left: Int = 0, top: Int = 0,
                    right: Int = 1079, bottom: Int = 2399) =
            SharedVideoEncoder.exactGeometry(1080, 2400, w, h, left, top, right, bottom)
        assertTrue(matches())
        assertFalse(matches(w = 2400, h = 1080))
        assertFalse(matches(w = 1088))
        assertFalse(matches(w = 1072))
        assertFalse(matches(top = 2))
        assertFalse(matches(left = 1))
        assertFalse(matches(right = 1078))
        assertFalse(matches(bottom = 2398))
    }
}
