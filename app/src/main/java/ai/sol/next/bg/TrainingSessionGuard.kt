// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** A training run observes the moving scene locally. It never accepts external tap targets. */
internal object TrainingSessionGuard {
    private const val VIEWPORT_TIMEOUT_MS = 3_000L
    // The virtual-screen operation ticket is 120s. Leave time for startup,
    // the final observation and the tool reply without renewing a stale ticket.
    const val MAX_DURATION_MS = 90_000
    const val HUD_VALID_MS = 850L

    // A brief OCR miss can recover with fresh evidence. After prolonged loss
    // end the session instead of resuming unexpectedly later in a long run.
    fun lostControlStream(lastCommit: Long, now: Long): Boolean =
        lastCommit >= 0L && now - lastCommit > 1_500L

    // Both acquisition and the first full HUD check are part of the user's time budget.
    fun probePauseMs(start: Long, deadline: Long, now: Long): Long =
        minOf(16L, deadline - now, VIEWPORT_TIMEOUT_MS - (now - start)).coerceAtLeast(0L)

    fun scanBudgetMs(deadline: Long, now: Long): Long = (deadline - now).coerceIn(0L, HUD_VALID_MS)

    fun stalledContact(held: Boolean, lastFrame: Long, now: Long): Boolean =
        held && lastFrame >= 0L && now - lastFrame > 150L

    // Wake at the first invalid millisecond instead of waiting another full 30 ms tick.
    fun watchdogDelayMs(held: Boolean, lastFrame: Long, now: Long, deadline: Long): Long {
        val checkIn = if (held && lastFrame >= 0L) 151L - (now - lastFrame) else 30L
        return minOf(30L, checkIn, deadline - now).coerceAtLeast(0L)
    }

    // A visible combat control alone is common to ordinary matches and practice.
    fun allowsControls(hud: SolVisualServoEngine.HudSnapshot, actionLabel: Boolean, iconLayout: Boolean): Boolean =
        MobaTouchPlanner.allowsIconLayout(hud, actionLabel || iconLayout)

    // Never infer completion from human-readable text or from the subsequent screen read.
    data class Result(val report: String, val completed: Boolean)

    fun completed(reason: String, commits: Int, ownsControl: Boolean, deadlineReached: Boolean): Boolean =
        reason == "BUDGET_COMPLETE" && commits > 0 && ownsControl && deadlineReached

    fun admits(
        observed: NocaObservationLedger.Observation?, state: String, expectedPackage: String, display: Int,
        top: String, window: String, width: Int, height: Int, now: Long, game: Boolean, duration: Int,
    ): Boolean = game && duration in 2500..MAX_DURATION_MS && display > 0 && top.isNotBlank() && top == expectedPackage &&
        window.isNotBlank() && height > 1 && width > height && observed != null &&
        state.isNotBlank() && state == observed.stateId && observed.displayId == display && observed.pkg == top &&
        observed.windowSig == window && observed.width == width && observed.height == height &&
        now - observed.capturedAtMs in 0L..15_000L
}
