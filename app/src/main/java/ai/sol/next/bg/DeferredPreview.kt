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
    private val deliver: (Long) -> Unit,
) : Runnable {
    private var pending = 0L
    private var deadline = 0L
    private var queued = false

    fun defer(sequence: Long, dueAt: Long) {
        if (sequence <= 0) return
        if (pending == 0L) deadline = dueAt
        pending = sequence
        if (!queued) queued = postAt(this, deadline)
        if (!queued) pending = 0L
    }

    fun published() {
        pending = 0L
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
        deliver(sequence)
    }
}
