// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.util.concurrent.atomic.AtomicLong

/** Main-looper only. Close invalidates the sender immediately, even before Compose sees the next list. */
internal class MobileTabRegistry<T>(
    private val enqueue: (Runnable) -> Unit,
    private val publish: (List<Entry<T>>) -> Unit,
) {
    class Entry<T>(val id: String, val generation: Long, val page: T)

    private val open = linkedMapOf<String, Entry<T>>()
    private var pending = false
    private var disposed = false
    private val commit = Runnable {
        pending = false
        if (!disposed) publish(open.values.toList())
    }

    operator fun get(id: String) = open[id]
    fun owns(entry: Entry<T>) = open[entry.id] === entry

    fun add(id: String, page: T) {
        if (disposed || id in open) return
        open[id] = Entry(id, nextGeneration.incrementAndGet(), page)
        invalidate()
    }

    fun close(id: String) {
        if (open.remove(id) != null) invalidate()
    }

    fun dispose() {
        disposed = true
        open.clear()
    }

    private fun invalidate() {
        if (pending) return
        pending = true
        enqueue(commit)
    }

    private companion object {
        // Navigation serials and renderer ids can both repeat after a document reload.
        val nextGeneration = AtomicLong()
    }
}

/** CSS coordinates are physical left/top fractions, independent of Android's layout direction. */
internal data class MobileTabBounds(val x: Float, val y: Float, val right: Float, val bottom: Float) {
    companion object {
        fun visible(x: Double, y: Double, right: Double, bottom: Double): MobileTabBounds? {
            fun fraction(n: Double) = n.coerceIn(0.0, 1.0).toFloat()
            if (!x.isFinite() || !y.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
            val rect = MobileTabBounds(fraction(x), fraction(y), fraction(right), fraction(bottom))
            return rect.takeIf { it.right > it.x && it.bottom > it.y }
        }
    }
}
