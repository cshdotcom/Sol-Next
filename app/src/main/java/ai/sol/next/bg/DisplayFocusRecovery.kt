// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Caller holds the same lock as input begin and focus transfer. Never cache a task id. */
internal class DisplayFocusRecovery {
    private var deferredAt: Long? = null
    private var generation = 0L
    private var confirmation: Long? = null

    fun request(now: Long, busy: Boolean): Boolean {
        cancel()
        if (busy) deferredAt = now
        return !busy
    }

    fun take(now: Long, busy: Boolean): Boolean {
        val since = deferredAt ?: return false
        if (now - since !in 0L..750L) {
            deferredAt = null
            return false
        }
        if (busy) return false
        deferredAt = null
        return true
    }

    fun schedule(): Long? {
        if (confirmation != null || deferredAt != null) return null
        return (++generation).also { confirmation = it }
    }

    fun consume(ticket: Long): Boolean {
        if (confirmation != ticket) return false
        confirmation = null
        return true
    }

    fun cancel() {
        deferredAt = null
        confirmation = null
    }
}
