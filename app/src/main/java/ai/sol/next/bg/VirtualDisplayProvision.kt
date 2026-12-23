// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One producer and one owner. A timeout transfers cleanup to the producer even at shutdown. */
internal class VirtualDisplayProvision<T : Any>(private val release: (T) -> Unit) {
    private val handoff = CompletableFuture<T?>()

    fun produce(create: () -> T?) {
        if (handoff.isDone) return
        val value = try { create() } catch (_: Exception) { null }
        if (!handoff.complete(value) && value != null) release(value)
    }

    fun take(waitNs: Long): T? = try {
        handoff.get(waitNs.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
    } catch (e: Exception) {
        if (!handoff.complete(null)) handoff.getNow(null)?.let(release)
        if (e is InterruptedException) Thread.currentThread().interrupt()
        null
    }
}
