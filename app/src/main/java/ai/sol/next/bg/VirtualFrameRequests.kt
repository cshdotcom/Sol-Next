// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One asynchronous blit and reader drain per display, plus one trailing request.
 * Finish only after the drain. A request racing the final decrement either owns
 * the next dispatch or leaves a tail for the completing thread to dispatch.
 */
internal class VirtualFrameRequests(private val dispatch: (done: () -> Unit) -> Unit) {
    private val outstanding = AtomicInteger(0)

    fun request() {
        if (outstanding.getAndUpdate { minOf(2, it + 1) } == 0) start()
    }

    private fun start() {
        // A rejected post can invoke its callback inline. A subsequent exception
        // or stale callback must never complete a newer request.
        val finished = AtomicBoolean(false)
        val done: () -> Unit = {
            if (finished.compareAndSet(false, true) && outstanding.decrementAndGet() > 0) start()
        }
        try {
            dispatch(done)
        } catch (failure: Throwable) {
            done()
            throw failure
        }
    }
}
