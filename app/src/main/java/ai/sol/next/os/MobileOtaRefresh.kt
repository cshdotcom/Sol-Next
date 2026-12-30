// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.delay

/** Only foreground polling is accelerated. The existing background interval stays unchanged. */
internal object MobileOtaRefresh {
    const val FOREGROUND_TICK_MS = 30_000L
    private const val FOREGROUND_INTERVAL_MS = 120_000L

    fun due(
        now: Long, completedAt: Long?, failed: Boolean, hasApk: Boolean,
        resumed: Boolean = false, reconnected: Boolean = false,
    ): Boolean {
        if (completedAt == null) return true
        if (failed && reconnected) return true
        val elapsed = now - completedAt
        if (failed) return elapsed >= FOREGROUND_TICK_MS
        // Avoid hashing a large, already verified APK on each foreground tick.
        if (hasApk) return elapsed >= 10 * 60_000L
        return elapsed >= if (resumed) FOREGROUND_TICK_MS else FOREGROUND_INTERVAL_MS
    }

    /** Called only while the prompt is eligible. Composition owns cancellation. */
    suspend fun awaitIdle(probe: suspend () -> Boolean) {
        var waitMs = 1_000L
        while (!probe()) {
            delay(waitMs)
            waitMs = (waitMs * 2).coerceAtMost(5_000L)
        }
    }
}
