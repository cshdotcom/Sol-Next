// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.vision

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** FIFO admission only. Release never needs the lock held by a suspended waiter. */
internal class VisionQueue(private val capacity: () -> Int) {
    private val admission = Mutex()
    private val active = MutableStateFlow(0)

    suspend fun <T> withPermit(block: suspend () -> T): T {
        admission.withLock {
            active.first { it < capacity().coerceAtLeast(1) }
            active.update { it + 1 }
        }
        try {
            return block()
        } finally {
            release()
        }
    }

    /** Speculative work never queues or takes the only available lane. */
    fun tryPrewarm(): Boolean {
        if (!admission.tryLock()) return false
        try {
            return capacity() > 1 && active.compareAndSet(0, 1)
        } finally {
            admission.unlock()
        }
    }

    fun release() = active.update { it - 1 }
}
