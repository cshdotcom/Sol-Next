// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.MobaServoObservation
import ai.sol.next.kernel.SolNativeKernel.ViewportRect
import org.junit.Assert.*
import org.junit.Test

class MobaReleaseTrustTest {
    private val full = ViewportRect(0f, 0f, 999f, 999f)
    private val red = 0xffff3757.toInt()
    private val right = MobaServoObservation(0.8f, 0f, 4f, 0f, 0f, 0f, 0f)
    private fun planner() = MobaTouchPlanner(
        SolVisualServoEngine.MobaLayout(
            full, 140f, 740f, 83f, 160f, 890f, 800f, mutableListOf(730f to 850f),
            640f, 860f, 570f, 860f,
        ), true, true,
    )

    @Test fun motionMayContinueButCloseTargetsLosePermissionToCast() {
        val r = MobaTargetRefiner()
        fun visible(t: Long, neighbour: Boolean = false, blank: Boolean = false): Boolean {
            r.refineRows(800, 480, full, right, t) { _, y, w, dst ->
                dst.fill(0, 0, w)
                if (!blank && y in 130..169) {
                    dst.fill(red, 340, 380)
                    if (neighbour) dst.fill(red, 400, 440)
                }
            }
            return r.reliable
        }
        assertFalse(visible(0))
        assertFalse(visible(16))
        assertTrue(visible(32))
        assertFalse(visible(48, neighbour = true))
        assertTrue(r.confirmed)
        assertFalse(visible(64))
        assertFalse(visible(80))
        for (t in 96L..112L step 16L) visible(t)
        assertTrue(visible(128))
        assertFalse(visible(144, blank = true))
        assertFalse(visible(160))
        assertFalse(visible(176))
        assertTrue(visible(192))
        assertFalse(visible(192))
        assertFalse(visible(270))
        r.reset()
        assertFalse(r.reliable)
    }

    @Test fun mergedAreaAndLargePositionInnovationResetConfidence() {
        val lock = MobaIdentityLock()
        fun sample(now: Long, x: Float, area: Int): Boolean {
            lock.begin(now)
            lock.add(x, -0.1f, .08f, .08f, area, red, false)
            assertTrue(lock.select())
            return lock.reliable
        }
        repeat(5) { sample(it * 16L, .1f, 20) }
        assertTrue(lock.reliable)
        assertFalse(sample(80, .1f, 40))
        repeat(8) { sample(96L + it * 16L, .1f, 20) }
        assertTrue(lock.reliable)
        assertFalse(sample(224, .155f, 20))
    }

    @Test fun stripOnlyAndOverflowAreNeverFirePermissions() {
        val lock = MobaIdentityLock()
        for (i in 0..10) {
            lock.begin(i * 16L)
            lock.add(.05f, -.1f, .2f, .02f, 12, red, true)
            assertTrue(lock.select())
            assertFalse(lock.reliable)
        }
        lock.clear()
        for (i in 0..10) {
            lock.begin(i * 16L)
            repeat(13) { lock.add(it * .25f - 1.5f, -.1f, .1f, .1f, 20, red, false) }
            assertTrue(lock.select())
            assertFalse(lock.reliable)
        }
    }

    @Test fun onTheReleaseFrameUncertainTargetCancelsAndNeverSendsUp() {
        val p = planner()
        for (time in 0L..192L step 16L) assertTrue(p.stepVisible(time, right, 1.8f, 1, true))
        assertTrue(p.touching)
        assertEquals(2, p.count)
        assertFalse(p.stepVisible(208, right, 1.8f, 1, false))
        assertFalse(p.cast)
        assertEquals(0, p.count)
        p.cancel()
        for (time in 224L..416L step 16L) {
            assertTrue(p.stepVisible(time, right, 1.8f, 1, false))
            assertEquals(1, p.count)
            assertEquals(0, p.ids[0])
            assertFalse(p.cast)
        }
        var resumed = false
        for (time in 432L..768L step 16L) {
            assertTrue(p.stepVisible(time, right, 1.8f, 1, true))
            resumed = resumed || p.cast
        }
        assertTrue(resumed)
    }

    @Test fun uncertaintyDisallowsAuxiliaryReleasesAndNeverInjectsNewActions() {
        val p = planner()
        val danger = right.copy(hazardScore = 5f, hazardX = .2f)
        assertTrue(p.stepVisible(0, danger, 1.8f, 1, true))
        assertEquals(2, p.ids[1])
        assertFalse(p.stepVisible(80, danger, 1.8f, 1, false))
        assertEquals(0, p.count)
        p.cancel()
        for (time in 100L..3100L step 20L) {
            assertTrue(p.stepVisible(time, danger, 1.8f, 1, false))
            assertTrue(p.dodge)
            assertEquals(1, p.count)
            assertEquals(0, p.ids[0])
        }
    }

    @Test fun preciseCandidateMustBeDistinctAndPersistAcrossFrames() {
        fun run(ambiguous: Boolean): Boolean {
            val lock = MobaIdentityLock()
            val probe = object : MobaIdentityLock.AreaProbe {
                var readCount = 0
                override fun area(x: Float, y: Float, tint: Int): Int {
                    readCount++
                    return if (x > .18f || ambiguous) 1000 else 1210
                }
            }
            fun visible(now: Long) {
                lock.begin(now)
                lock.add(-.29f, -.10f, .08f, .08f, 21, red, false)
                lock.add(.04f, -.10f, .08f, .08f, 20, red, false)
                lock.add(.30f, -.10f, .08f, .08f, 20, red, false)
                assertTrue(lock.select())
            }
            for (i in 0..6) visible(i * 16L)
            assertTrue(lock.contested)
            val old = lock.generation
            for (i in 7..12) {
                visible(i * 16L)
                probe.readCount = 0
                val changed = lock.reconsider(1000f, red, 1085, 1, probe)
                assertTrue(probe.readCount <= 1)
                if (changed) {
                    assertTrue(i >= 9)
                    assertTrue(lock.x > .18f)
                    assertFalse(lock.reliable)
                    assertTrue(lock.generation > old)
                    return true
                }
            }
            assertEquals(old, lock.generation)
            return false
        }
        assertTrue(run(false))
        assertFalse(run(true))
    }

    @Test fun conflictingEvidenceIsIgnoredWithNoTimeOrNoPixelBudget() {
        val lock = MobaIdentityLock()
        val probe = object : MobaIdentityLock.AreaProbe {
            override fun area(x: Float, y: Float, tint: Int): Int = error("Should not need a local mask")
        }
        for (i in 0..6) {
            lock.begin(i * 16L)
            lock.add(-.2f, -.1f, .08f, .08f, 20, red, false)
            lock.add(.2f, -.1f, .08f, .08f, 20, red, false)
            assertTrue(lock.select())
            assertFalse(lock.reconsider(1000f, red, 1180, 0, probe))
            assertFalse(lock.reconsider(1000f, red, 1000, 2, probe))
        }
    }
}
