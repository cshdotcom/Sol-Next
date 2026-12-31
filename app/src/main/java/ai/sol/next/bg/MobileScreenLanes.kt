// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialize commands from one conversation (including its model changes), not
 * the entire phone. The pool independently validates the owner under its lock
 * before granting a display. Anonymous clients stay on one legacy lane.
 */
internal class MobileScreenLanes {
    private class Lane(val lock: Mutex = Mutex(), var users: Int = 0)
    private val lanes = HashMap<MobileScreenOwner?, Lane>()

    suspend fun <T> withLock(owner: MobileScreenOwner?, work: suspend () -> T): T {
        // Count queued waiters too. A cancelled waiter must not unlink a busy mutex.
        val lane = synchronized(lanes) { lanes.getOrPut(owner) { Lane() }.also { it.users++ } }
        try {
            return lane.lock.withLock {
                currentCoroutineContext().ensureActive()
                work()
            }
        } finally {
            synchronized(lanes) {
                if (--lane.users == 0) lanes.remove(owner)
            }
        }
    }
}
