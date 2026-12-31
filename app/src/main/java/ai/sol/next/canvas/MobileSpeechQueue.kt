// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope

/** One ordered read of already approved text. All callbacks run on the playback dispatcher. */
internal object MobileSpeechQueue {
    // Never dispatch just because playback was requested: require progress
    // through at least 80% of this part and at most 750 ms remaining.
    fun tailDelayMs(duration: Int, position: Int): Long? {
        if (duration < 5 || position !in 0 until duration) return null
        return (duration - position - minOf(750, duration / 5)).coerceAtLeast(0).toLong()
    }

    /** One wake-up plus at most one correction for decoder start-up latency. */
    suspend fun awaitTail(duration: Int, playingPosition: () -> Int?): Boolean {
        var wait = tailDelayMs(duration, 0) ?: return false
        repeat(2) {
            delay(wait)
            val position = playingPosition() ?: return false
            val remaining = tailDelayMs(duration, position) ?: return false
            if (remaining == 0L) return true
            if (position == 0 || remaining > 750) return false
            wait = remaining + 24L
        }
        return false
    }

    suspend fun read(
        parts: List<String>,
        allowed: () -> Boolean,
        synthesize: suspend (String) -> ByteArray,
        play: suspend (ByteArray, (() -> Unit)?) -> Boolean,
    ): Boolean = supervisorScope {
        var ahead: Deferred<ByteArray>? = null
        try {
            for (index in parts.indices) {
                ensureActive()
                if (!allowed()) return@supervisorScope false
                // Never request an already submitted part again, even on failure.
                val bytes = ahead?.await() ?: synthesize(parts[index])
                ahead = null
                ensureActive()
                if (bytes.isEmpty() || !allowed()) return@supervisorScope false
                val next = parts.getOrNull(index + 1)
                var open = true
                val nearEnd: (() -> Unit)? = if (next == null) null else ({
                    if (open && isActive && ahead == null && allowed()) {
                        // A failed request must not cut off the current audio.
                        ahead = async {
                            if (allowed()) synthesize(next) else byteArrayOf()
                        }
                    }
                })
                val played = try { play(bytes, nearEnd) } finally { open = false }
                if (!played || !allowed()) return@supervisorScope false
            }
            true
        } finally {
            ahead?.cancel()
        }
    }
}
