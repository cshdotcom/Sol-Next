// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class TrainingSessionGuardTest {
    @Test fun startupUsesOnlyTheRemainingTrainingBudget() {
        // 2.5 s is shorter than the nominal 3 s viewport acquisition window.
        assertEquals(16L, TrainingSessionGuard.probePauseMs(100L, 2600L, 100L))
        assertEquals(4L, TrainingSessionGuard.probePauseMs(100L, 2600L, 2596L))
        assertEquals(0L, TrainingSessionGuard.probePauseMs(100L, 2600L, 2600L))
        assertEquals(0L, TrainingSessionGuard.probePauseMs(100L, 15_100L, 3100L))
        assertEquals(850L, TrainingSessionGuard.scanBudgetMs(2600L, 100L))
        assertEquals(4L, TrainingSessionGuard.scanBudgetMs(2600L, 2596L))
        assertEquals(0L, TrainingSessionGuard.scanBudgetMs(2600L, 2700L))
    }

    @Test fun firstTouchWaitsForBothWorkersAndFreshData() {
        fun ready(hud: Long, window: Long, now: Long = 200L) =
            MobaTouchPlanner.permitted("game", "game", hud, window, now)
        assertFalse(ready(190L, -1L))
        assertFalse(ready(-1L, 190L))
        assertTrue(ready(190L, 190L))
        assertFalse(ready(190L, 1060L, 1060L))
        assertFalse(ready(1060L, 190L, 1060L))
    }

    @Test fun watchdogCountsOnlyOutstandingContactsAfterTheFrameHorizon() {
        assertFalse(TrainingSessionGuard.stalledContact(true, -1L, 500L))
        assertFalse(TrainingSessionGuard.stalledContact(true, 100L, 250L))
        assertTrue(TrainingSessionGuard.stalledContact(true, 100L, 251L))
        assertFalse(TrainingSessionGuard.stalledContact(false, 100L, 252L))
        assertEquals(30L, TrainingSessionGuard.watchdogDelayMs(false, 100L, 250L, 1000L))
        assertEquals(1L, TrainingSessionGuard.watchdogDelayMs(true, 100L, 250L, 1000L))
        assertEquals(0L, TrainingSessionGuard.watchdogDelayMs(true, 100L, 251L, 1000L))
        assertEquals(3L, TrainingSessionGuard.watchdogDelayMs(true, 100L, 120L, 123L))
    }

    @Test fun requiresPracticeEvidenceEvenWhenCombatLabelsAreVisible() {
        fun allowed(text: String, label: Boolean = true, icons: Boolean = false) =
            TrainingSessionGuard.allowsControls(SolVisualServoEngine.HudSnapshot(rawText = text), label, icons)

        assertFalse(allowed("攻击 | 回城 | 治疗"))
        assertFalse(allowed("Skills | Attack", label = false, icons = true))
        assertFalse(allowed("Training mode", label = false))
        assertFalse(allowed("训练场 | 暂停", icons = true))
        assertTrue(allowed("Training mode | Attack"))
        assertTrue(allowed("单人训练", label = false, icons = true))
    }

    @Test fun requiresCompletedBudgetAndActualInputWithAnIntactLease() {
        fun finished(reason: String = "BUDGET_COMPLETE", commits: Int = 1,
                     owned: Boolean = true, elapsed: Boolean = true) =
            TrainingSessionGuard.completed(reason, commits, owned, elapsed)
        assertTrue(finished())
        assertFalse(finished(commits = 0))
        assertFalse(finished(owned = false))
        assertFalse(finished(elapsed = false))
        for (reason in listOf("NO_CONFIRMED_HUD", "INPUT_REJECTED", "NO_LIVE_FRAMES",
                              "CONTROL_LOST", "PAUSED", "ERROR:IOException", "STOP_TEXT_MATCHED:end"))
            assertFalse(finished(reason))
    }

    private val frame = NocaObservationLedger.Observation(
        "s32", 4, "org.example.arena", "42.1", frameHash = 3L, lumaGrid = null,
        width = 2400, height = 1080, capturedAtMs = 100L,
    )
    private fun ok(obs: NocaObservationLedger.Observation? = frame, game: Boolean = true, duration: Int = 5000) =
        TrainingSessionGuard.admits(obs, "s32", "org.example.arena", 4, "org.example.arena", "42.1",
            2400, 1080, 10_000L, game, duration)

    @Test fun acceptsMovingGameWithFreshWindowIdentityOnly() {
        assertTrue(ok())
        assertTrue(ok(frame.copy(frameHash = 5L)))
        assertFalse(ok(null))
        assertFalse(ok(game = false))
        assertTrue(ok(duration = 60_000))
        assertTrue(ok(duration = 90_000))
        assertFalse(ok(duration = 90_001))
        assertFalse(ok(duration = 0))
        assertFalse(ok(frame.copy(stateId = "s31")))
        assertFalse(ok(frame.copy(displayId = 0)))
        assertFalse(ok(frame.copy(pkg = "another.app")))
        assertFalse(ok(frame.copy(windowSig = "42.2")))
        assertFalse(ok(frame.copy(width = 1080, height = 2400)))
        assertFalse(ok(frame.copy(capturedAtMs = -5001)))
        assertFalse(ok(frame.copy(capturedAtMs = 10001)))
    }

    @Test fun prolongedLossEndsLongRunsAndShortGapsCanReacquire() {
        assertFalse(TrainingSessionGuard.lostControlStream(-1, 5000))
        assertFalse(TrainingSessionGuard.lostControlStream(4000, 5500))
        assertTrue(TrainingSessionGuard.lostControlStream(4000, 5501))
    }
}
