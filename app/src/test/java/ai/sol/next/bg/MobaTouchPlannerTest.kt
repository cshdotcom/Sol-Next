// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.MobaServoObservation
import ai.sol.next.kernel.SolNativeKernel.ViewportRect
import org.junit.Assert.*
import org.junit.Test

class MobaTouchPlannerTest {
    private fun planner(move: Boolean = true, attack: Boolean = true) = MobaTouchPlanner(
        SolVisualServoEngine.MobaLayout(
            ViewportRect(0f, 0f, 999f, 999f), 140f, 740f, 83f, 160f,
            890f, 800f, mutableListOf(730f to 850f), 640f, 860f, 570f, 860f,
        ), move, attack,
    )
    private val right = MobaServoObservation(0.8f, 0f, 4f, 0f, 0f, 0f, 0f)

    @Test fun continuousSteeringAndDirectionalCastsAtDifferentRefreshRates() {
        for (interval in listOf(7L, 16L, 33L, 110L)) {
            val p = planner()
            var down = false
            var skill = false
            var lastX = 0f
            var lastY = 0f
            var casts = 0
            var attacks = 0
            for (ms in 0L..3500L step interval) {
                assertTrue(p.step(ms, right, 2f))
                assertEquals(0, p.ids[0])
                assertEquals(if (ms == 0L) 0 else 1, p.states[0])
                if (ms == 0L) {
                    assertEquals(140f, p.xs[0], 0.01f)
                    assertEquals(740f, p.ys[0], 0.01f)
                }
                assertFalse(p.healing)
                if (p.count > 1) {
                    assertEquals(1, p.ids[1])
                    when (p.states[1]) {
                        MobaTouchPlanner.DOWN -> {
                            assertFalse(down)
                            down = true
                            skill = p.xs[1] == 730f
                            if (!skill) attacks++
                        }
                        MobaTouchPlanner.MOVE -> assertTrue(down)
                        MobaTouchPlanner.UP -> {
                            assertTrue(down)
                            down = false
                            assertEquals(lastX, p.xs[1], 0.01f)
                            assertEquals(lastY, p.ys[1], 0.01f)
                            if (skill) {
                                assertTrue(p.cast)
                                assertTrue(lastX > 760f)
                                casts++
                            }
                        }
                    }
                    lastX = p.xs[1]
                    lastY = p.ys[1]
                }
            }
            assertTrue(casts >= 2)
            assertTrue(attacks >= 1)
        }
    }

    @Test fun evadeLeftWhileAimingRightAndKeepAuxReleasePosition() {
        val p = planner()
        val danger = right.copy(hazardX = 0.1f, hazardScore = 3f)
        for (ms in 0L..190L step 10) {
            assertTrue(p.step(ms, danger, 2f))
            if (ms == 70L) {
                assertEquals(2, p.ids[2])
                assertEquals(MobaTouchPlanner.UP, p.states[2])
                assertEquals(640f, p.xs[2], 0.01f)
            }
        }
        assertTrue(p.xs[0] < 140f)
        assertTrue(p.xs[1] > 730f)
    }

    @Test fun compensatesReleaseLagAtDifferentFrameRates() {
        for (hz in listOf(30, 60, 90, 120, 144)) {
            val p = planner(move = false)
            var released = false
            for (f in 0..hz) {
                val t = f * 1000L / hz
                val angle = t * .004
                val obs = right.copy(enemyWeightedX = kotlin.math.cos(angle).toFloat(),
                    enemyWeightedY = kotlin.math.sin(angle).toFloat())
                assertTrue(p.step(t, obs, 1f))
                if (p.cast) {
                    val actual = kotlin.math.atan2(p.ys[0] - 850f, p.xs[0] - 730f)
                    assertEquals("release heading at $hz Hz", angle, actual.toDouble(), 0.075)
                    released = true
                    break
                }
            }
            assertTrue(released)
        }
    }

    @Test fun turningAwayAtReleaseAndLosingTargetDuringAttackRequireCancellation() {
        val p = planner()
        for (t in 0L..200L step 10L) assertTrue(p.step(t, right, 1f))
        assertFalse(p.step(210, right.copy(enemyWeightedX = -0.8f), 1f))
        assertFalse(p.cast)
        p.cancel()
        assertFalse(p.touching)
        val q = planner()
        for (t in 0L..270L step 10L) assertTrue(q.step(t, right, 1f))
        assertEquals(MobaTouchPlanner.DOWN, q.states[1])
        assertFalse(q.step(280, right.copy(enemyWeight = 0f), 1f))
        q.cancel()
        assertFalse(q.touching)
    }

    @Test fun lostTargetOrGapRequiresCancelAndRestartsAtOrigin() {
        val p = planner()
        assertTrue(p.step(0L, right, 1f))
        assertTrue(p.step(70L, right, 1f))
        assertFalse(p.step(80L, right.copy(enemyWeight = 0f), 1f))
        assertFalse(p.cast)
        p.cancel()
        assertFalse(p.touching)
        assertTrue(p.step(90L, right, 1f))
        assertEquals(MobaTouchPlanner.DOWN, p.states[0])
        assertEquals(140f, p.xs[0], 0.01f)
        assertFalse(p.step(300L, right, 1f))
        assertFalse(p.step(310L, right.copy(enemyWeightedY = Float.NaN), 1f))
    }

    @Test fun staleHudOrPackageAndMenuLabelsNeverAuthorizeTouch() {
        assertTrue(MobaTouchPlanner.permitted("pkg", "pkg", 100, 900, 950))
        assertFalse(MobaTouchPlanner.permitted("pkg", "other", 100, 100, 100))
        assertFalse(MobaTouchPlanner.permitted("", "", 100, 100, 100))
        assertFalse(MobaTouchPlanner.permitted("pkg", "pkg", -1, 100, 100))
        assertFalse(MobaTouchPlanner.permitted("pkg", "pkg", 100, 900, 951))
        assertFalse(MobaTouchPlanner.permitted("pkg", "pkg", 880, 100, 900))
        assertFalse(MobaTouchPlanner.actionLabel("Health", 0.9f, 0.8f))
        assertFalse(MobaTouchPlanner.actionLabel("确认", 0.9f, 0.8f))
        assertFalse(MobaTouchPlanner.actionLabel("技能", 0.1f, 0.1f))
        assertTrue(MobaTouchPlanner.actionLabel("普攻", 0.9f, 0.8f))
        assertTrue(MobaTouchPlanner.blocked(SolVisualServoEngine.HudSnapshot(pauseMenu = true)))
        assertTrue(MobaTouchPlanner.blocked(SolVisualServoEngine.HudSnapshot(rawText = "战斗结束 | 普攻")))
    }

    @Test fun iconOnlyKeysRequireBothACompleteLayoutAndVisiblePractice() {
        fun accepted(text: String, complete: Boolean = true) = MobaTouchPlanner.allowsIconLayout(
            SolVisualServoEngine.HudSnapshot(rawText = text), complete,
        )
        assertFalse(accepted("Training | mode", false))
        assertFalse(accepted("Match | Battle"))
        assertFalse(accepted("Training | paused"))
        assertFalse(accepted("训练模式 | 退出游戏"))
        assertTrue(accepted("训练营"))
        assertTrue(accepted("Training | mode"))
    }

    @Test fun trackingWithoutMovementDoesNotInjectAnything() {
        val p = planner(move = false, attack = false)
        for (ms in 0L..1800L step 16) {
            assertTrue(p.step(ms, right.copy(hazardX = 1f, hazardScore = 3f), 1f))
            assertEquals(0, p.count)
            assertFalse(p.touching)
        }
    }

    @Test fun changingIdentityOnTheSameRayCancelsPendingRelease() {
        val p = planner()
        for (t in 0L..200L step 10L) assertTrue(p.stepTracked(t, right, 2.2f, 1L))
        assertFalse(p.stepTracked(210L, right, 2.2f, 2L))
        assertFalse(p.cast)
        assertEquals(0, p.count)
        p.cancel()
        assertTrue(p.stepTracked(220L, right, 2.2f, 2L))
        assertFalse(p.locked)
        assertEquals(1, p.count)
    }

    @Test fun diagonalAimIsCircularInScreenPixels() {
        for (aspect in listOf(1.4f, 1.78f, 2.22f, 2.4f)) {
            val p = planner(move = false)
            val diagonal = right.copy(enemyWeightedX = 0.8f / aspect, enemyWeightedY = -0.8f)
            for (t in 0L..210L step 10L) assertTrue(p.stepTracked(t, diagonal, aspect, 1L))
            assertTrue(p.cast)
            assertEquals((p.xs[0] - 730f) * aspect, 850f - p.ys[0], .01f)
        }
    }
}
