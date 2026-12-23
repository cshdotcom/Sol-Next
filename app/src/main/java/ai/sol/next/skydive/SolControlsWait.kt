/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

/**
 * Deterministic 5-second Accessibility reconnect state machine (1-to-1 parity with Joyride's
 * `ControlsWait`). One Start tap resumes at most once even if Android delivers multiple callbacks.
 */
internal class SolControlsWait(var deadline: Long = 0L) {
    enum class Result { IDLE, ENABLE, WAIT, READY, TIMEOUT }

    fun begin(now: Long) {
        deadline = now + RECONNECT_MS
    }

    fun advance(now: Long, connected: Boolean, enabled: Boolean): Result {
        val result = when {
            deadline == 0L -> Result.IDLE
            !enabled -> Result.ENABLE
            now >= deadline -> Result.TIMEOUT
            connected -> Result.READY
            else -> Result.WAIT
        }
        if (result != Result.WAIT) deadline = 0L
        return result
    }

    companion object {
        const val RECONNECT_MS = 5_000L
    }
}
