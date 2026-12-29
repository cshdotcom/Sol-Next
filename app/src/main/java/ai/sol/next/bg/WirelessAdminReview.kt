// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One foreground review per new pairing. Reconnects never re-arm a declined request. */
internal class WirelessAdminReview {
    private var pairedAt: Long? = null
    private val pending = MutableStateFlow<Long?>(null)
    val ready = pending.asStateFlow()

    @Synchronized fun paired(now: Long) {
        pending.value = null
        pairedAt = now
    }

    @Synchronized fun connected(now: Long) {
        val at = pairedAt ?: return
        pairedAt = null
        if (now - at in 0L..300_000L) pending.value = at
    }

    @Synchronized fun clear() {
        pending.value = null
        pairedAt = null
    }

    @Synchronized fun take(ticket: Long, now: Long): Boolean {
        if (pending.value != ticket) return false
        pending.value = null
        return now - ticket in 0L..300_000L
    }
}
