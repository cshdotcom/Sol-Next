// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** One writer for the pool's shared service token. A task handoff can skip an
 * intermediate zero, but an in-flight release must always finish before reacquisition. */
internal suspend fun maintainVirtualPoolLease(
    activeScreens: StateFlow<Int>,
    start: (Int) -> Unit,
    renew: () -> Unit,
    stop: () -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        activeScreens.first { it > 0 }
        val count = activeScreens.value
        if (count <= 0) continue
        start(count)
        try {
            while (activeScreens.value > 0) {
                val idle = withTimeoutOrNull(10 * 60_000L) { activeScreens.first { it == 0 } }
                if (idle == null && activeScreens.value > 0) renew()
            }
        } finally {
            // Pool shutdown can cancel this coroutine before a final idle snapshot is consumed.
            stop()
        }
    }
}
