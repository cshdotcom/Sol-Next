// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/**
 * One callback per producer thread, no retained image. A burst may end while
 * the next preview slot is still cooling down. Remember the newest sequence
 * without pushing its deadline out on every frame. A normal publish wins.
 */
internal class DeferredPreview(
    private val clock: () -> Long,
    private val postAt: (Runnable, Long) -> Boolean,
    private val remove: ((Runnable) -> Unit)? = null,
    private val deliver: (Long) -> Unit,
) : Runnable {
    private var pending = 0L
    private var deadline = 0L
    private var queued = false
    private var queuedAt = 0L
    private var delivered = 0L
    private var retries = 0

    fun defer(sequence: Long, dueAt: Long) {
        if (sequence <= 0) return
        deadline = if (pending == 0L) dueAt else minOf(deadline, dueAt)
        pending = sequence
        // A hot input burst can shorten a previously scheduled idle interval.
        if (queued && deadline < queuedAt && remove != null) {
            remove.invoke(this)
            queued = false
        }
        if (!queued) {
            queuedAt = deadline
            queued = postAt(this, deadline)
        }
        if (!queued) pending = 0L
    }

    /** A still-leased bitmap can miss the predicted reuse time. Never retry an
     * obsolete delivery or let permanent backpressure create an idle timer. */
    fun retry(sequence: Long, dueAt: Long) {
        if (sequence <= 0L || sequence != delivered || pending != 0L || retries >= 3) return
        retries++
        defer(sequence, maxOf(clock() + 8L, dueAt))
    }

    fun published() {
        pending = 0L
        delivered = 0L
        retries = 0
    }

    override fun run() {
        queued = false
        val sequence = pending
        if (sequence == 0L) return
        // A previous wake-up can arrive before the next burst's deadline.
        if (clock() < deadline) {
            defer(sequence, deadline)
            return
        }
        pending = 0L
        if (delivered != sequence) retries = 0
        delivered = sequence
        deliver(sequence)
    }
}
