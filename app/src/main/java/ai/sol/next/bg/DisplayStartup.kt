// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** The parent does not own the resource until the next construction stage succeeds. */
internal inline fun <T> displayStage(rollback: () -> Unit, start: () -> T): T =
    try {
        start()
    } catch (failure: Throwable) {
        runCatching { rollback() }
        throw failure
    }

/** Serialized by lifecycleLock. Each start has its own identity, even on a reused Service. */
internal class ProjectionOwner {
    private var key: Any? = null
    private var stop: (() -> Unit)? = null

    fun bind(ticket: Any, release: () -> Unit) {
        check(key == null)
        key = ticket
        stop = release
    }

    fun owns(ticket: Any) = key === ticket

    fun clear(stopService: Boolean) {
        val release = stop
        key = null
        stop = null
        if (stopService) runCatching { release?.invoke() }
    }
}
