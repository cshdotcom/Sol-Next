// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Per-display ownership. The UI only revokes and enqueues. Binder IO is serialized off the UI. */
internal class ServoInputEpoch(private val cancelPointers: () -> Unit) {
    private val ownership = Any()
    private val io = Any()
    @Volatile private var generation = 0L
    private var owner: Lease? = null

    fun start(): Lease? = synchronized(ownership) {
        if (owner != null) return null
        Lease(++generation).also { owner = it }
    }

    // Called before publishing manual ownership. The same FIFO carries the following manual DOWN.
    fun handoff(enqueue: (() -> Unit) -> Boolean): Boolean = synchronized(ownership) {
        val old = owner ?: return true
        if (!old.valid()) return true
        generation++
        if (enqueue { old.drain() }) return true
        generation--
        false
    }

    inner class Lease(private val epoch: Long) {
        private var touched = false
        private var closed = false
        private var drained = false
        fun valid() = generation == epoch

        fun send(action: () -> Boolean): Boolean = synchronized(io) {
            if (!valid()) return false
            touched = true
            action()
        }

        private fun release() {
            if (touched) {
                touched = false
                cancelPointers()
            }
        }

        fun cancel() = synchronized(io) { if (valid()) release() }

        internal fun drain() = synchronized(io) {
            release()
            synchronized(ownership) {
                drained = true
                if (closed && owner === this) owner = null
            }
        }

        fun close() = synchronized(io) {
            if (valid()) release()
            synchronized(ownership) {
                closed = true
                if (valid()) {
                    generation++
                    owner = null
                } else if (drained && owner === this) owner = null
            }
        }
    }
}
