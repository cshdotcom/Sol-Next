// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Captured before Binder dispatch. A static page may never draw twice. */
internal data class VirtualLaunchFrames(
    val startedMs: Long,
    val producer: Long,
    val canReuse: Boolean,
) {
    fun needsFrame(active: Boolean, lastCopiedProducer: Long): Boolean =
        !active || (!canReuse && lastCopiedProducer <= producer)

    companion object {
        fun begin(nowMs: Long, producer: Long, currentPackage: String, requestedPackage: String?, active: Boolean) =
            VirtualLaunchFrames(nowMs, producer, active && (
                requestedPackage.isNullOrBlank() || requestedPackage.equals(currentPackage, ignoreCase = true)
            ))
    }
}

/**
 * The GL thread can advance while an older ImageReader buffer awaits CPU processing.
 * Tag each AI blit with its actual producer, including repeated blits of one texture.
 * 16 slots exceed the four ImageReader buffers and avoid allocations on the frame path.
 */
internal class AiFrameProducers {
    private val stamps = LongArray(16)
    private val producers = LongArray(stamps.size)
    private var cursor = 0

    @Synchronized fun record(ptsNs: Long, producer: Long): Long {
        val stamp = maxOf(ptsNs, stamps[cursor] + 1L)
        cursor = (cursor + 1) % stamps.size
        stamps[cursor] = stamp
        producers[cursor] = producer
        return stamp
    }

    @Synchronized fun source(stamp: Long): Long {
        if (stamp > 0L) {
            for (offset in stamps.indices) {
                val index = (cursor + stamps.size - offset) % stamps.size
                if (stamps[index] == stamp) return producers[index]
            }
        }
        // Some OEMs replace EGL timestamps. The latest submitted AI blit is still
        // a better bound than the latest preview, which may not have reached AI.
        return producers[cursor]
    }
}
