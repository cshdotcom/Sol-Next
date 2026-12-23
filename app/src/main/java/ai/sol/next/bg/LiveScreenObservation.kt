// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/** One input, one display. A signal may wake a reader, never prove the effect of an action. */
internal class LiveScreenObservation(
    val atMs: Long,
    private val epoch: Long,
    private val pixels: Long,
) {
    fun pendingFor(input: LiveScreenObservation?, nowMs: Long): Boolean =
        this === input && nowMs - atMs in 0L..900L

    fun changed(active: Boolean, generation: Long, hash: Long): Long =
        if (active && generation > epoch && pixels != 0L && hash != 0L && pixels != hash) hash else 0L

    /** A newly launched display can start without any pixels. A first frame
     * may wake a loading-page re-read, but is never a post-input delta. */
    fun loadingFrame(active: Boolean, generation: Long, hash: Long): Long =
        if (active && generation > epoch && hash != 0L && pixels != hash) hash else 0L

    /** Observe the latest state even when a frame arrived inside input Binder IPC.
     * Coalesce animations. Do not copy pixels, run OCR or issue Binder queries per frame. */
    suspend fun awaitQuietChange(sequence: StateFlow<Long>, quietMs: Long, sample: () -> Long) {
        // Keep the newest distinct content, including a change back to the
        // original image. Identical redraws must not reset the quiet window.
        // Sampling is an atomic counter/hash read, never a pixel copy.
        val quiet = quietMs.coerceAtLeast(1L)
        var candidate = sample()
        while (true) {
            if (candidate == 0L) {
                sequence.first {
                    candidate = sample()
                    candidate != 0L
                }
            }
            val previous = candidate
            val changed = withTimeoutOrNull(quiet) {
                sequence.first {
                    candidate = sample()
                    candidate != previous
                }
            }
            if (changed == null) {
                candidate = sample()
                if (candidate == previous) return
            }
        }
    }

    /** Keep the existing event/timeout path. The loser must release its subscription before returning. */
    suspend fun awaitRead(
        sequence: StateFlow<Long>, quietMs: Long, sample: () -> Long, ordinary: suspend () -> Unit,
    ) = coroutineScope {
        val pixelsReady = async(start = CoroutineStart.UNDISPATCHED) { awaitQuietChange(sequence, quietMs, sample) }
        val other = async { ordinary() }
        try {
            select<Unit> {
                pixelsReady.onAwait { }
                other.onAwait { }
            }
        } finally {
            pixelsReady.cancel()
            other.cancel()
        }
    }
}
