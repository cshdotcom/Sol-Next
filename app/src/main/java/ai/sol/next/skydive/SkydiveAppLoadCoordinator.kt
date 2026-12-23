// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Runs package discovery off the UI thread and only delivers the newest live request. */
internal class SkydiveAppLoadCoordinator<T>(
    private val worker: Executor,
    private val ui: Executor,
) {
    private val generation = AtomicInteger(0)
    private val active = AtomicBoolean(true)

    fun request(scan: () -> T, onLoaded: (T) -> Unit) {
        if (!active.get()) return
        val requestGeneration = generation.incrementAndGet()
        worker.execute {
            val result = runCatching(scan).getOrNull() ?: return@execute
            ui.execute {
                if (active.get() && generation.get() == requestGeneration) onLoaded(result)
            }
        }
    }

    fun close() {
        active.set(false)
        generation.incrementAndGet()
    }
}
