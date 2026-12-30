// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** One wake-up and the newest epoch. No bitmaps, coordinates or user data wait here. */
internal class LiveFrameQueue<T : Any> {
    data class Tick<T>(val owner: T, val epoch: Long, val cells: Int, val major: Boolean, val lease: Long)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var head: Tick<T>? = null
    @Volatile private var lease = 0L

    @Synchronized fun offer(owner: T, epoch: Long, cells: Int, major: Boolean) {
        if (epoch <= 0) return
        val old = head?.takeIf { it.owner === owner }
        if (old != null && epoch <= old.epoch) return
        head = Tick(owner, epoch, maxOf(cells, old?.cells ?: 0), major || old?.major == true, lease)
        if (old == null || major && !old.major) wake.trySend(Unit)
    }

    // The socket may fill while encoding. Recover the change, never the JPEG.
    // A concurrent newer tick keeps its epoch, and a takeover invalidates both.
    @Synchronized fun defer(tick: Tick<T>): Boolean {
        if (!valid(tick)) return false
        val newer = head
        if (newer != null && newer.owner !== tick.owner) return false
        head = if (newer == null) tick else newer.copy(
            epoch = maxOf(tick.epoch, newer.epoch),
            cells = maxOf(tick.cells, newer.cells),
            major = tick.major || newer.major,
        )
        if (newer == null || tick.major && !newer.major) wake.trySend(Unit)
        return true
    }

    @Synchronized fun clear() {
        val hadPending = head != null
        head = null
        lease++
        if (hadPending) wake.trySend(Unit)
    }

    fun pending() = head != null
    fun valid(tick: Tick<T>): Boolean = lease == tick.lease
    suspend fun await() = wake.receive()
    suspend fun awaitPriorityChange(maxWaitMs: Long) {
        withTimeoutOrNull(maxWaitMs) { await() }
    }
    @Synchronized fun peek() = head

    // The next offer will wake the worker even while the JPEG is encoding.
    @Synchronized fun take(expected: Tick<T>): Boolean {
        if (head !== expected) return false
        head = null
        return true
    }
}
