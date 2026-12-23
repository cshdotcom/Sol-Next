// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.flow.StateFlow

/** A single, read-only hint for a condition that has not matched yet.
 * Bound before the tree is read, used at most once and never across steps.
 * It may wake an observer, never establish success or authorize input. */
internal class CliFrameWake(private val display: Int) {
    private var next: (suspend (suspend () -> Unit) -> Unit)? = null

    fun arm(
        source: Int, sequence: StateFlow<Long>, origin: LiveScreenObservation,
        quietMs: Long, sample: () -> Long,
    ) {
        next = if (display <= 0 || source != display) null else { ordinary ->
            origin.awaitRead(sequence, quietMs, sample, ordinary)
        }
    }

    suspend fun await(ordinary: suspend () -> Unit) {
        val listener = next
        next = null
        if (listener == null) ordinary() else listener(ordinary)
    }
}
