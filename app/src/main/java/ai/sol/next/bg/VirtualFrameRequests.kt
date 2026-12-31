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

/**
 * Per-display reader queue. Join only after the caller's own GPU blit,
 * and only until the handler starts to read. Joining an in-flight read
 * could satisfy a post-action request with a pre-action frame.
 */
internal class VirtualFrameDrains(
    private val post: (Runnable) -> Boolean,
    private val drain: () -> Boolean,
) {
    private class Batch(val first: (Boolean) -> Unit) {
        var rest: MutableList<(Boolean) -> Unit>? = null

        fun complete(success: Boolean) {
            val more = rest ?: return first(success)
            // A failed trailing dispatch must not strand an unrelated waiter.
            var failure: Throwable? = null
            for (i in -1 until more.size) {
                try {
                    (if (i < 0) first else more[i])(success)
                } catch (t: Throwable) {
                    if (failure == null) failure = t
                }
            }
            failure?.let { throw it }
        }
    }
    private var pending: Batch? = null
    private var closed = false

    fun request(done: (Boolean) -> Unit) {
        val batch = synchronized(this) {
            if (closed) null else {
                val queued = pending
                if (queued != null) {
                    val rest = queued.rest ?: ArrayList<(Boolean) -> Unit>().also { queued.rest = it }
                    rest.add(done)
                    return
                }
                Batch(done).also { pending = it }
            }
        } ?: return done(false)

        var posted = false
        try {
            posted = post(Runnable {
                if (!claim(batch)) return@Runnable
                var success = false
                try {
                    success = drain()
                } catch (_: Exception) {
                    // A failed reader must not report a completed acquisition.
                } finally {
                    batch.complete(success)
                }
            })
        } finally {
            if (!posted && claim(batch)) batch.complete(false)
        }
    }

    @Synchronized private fun claim(batch: Batch): Boolean {
        if (pending !== batch) return false
        pending = null
        return true
    }

    fun close() {
        val batch = synchronized(this) {
            closed = true
            pending.also { pending = null }
        }
        batch?.complete(false)
    }
}
