// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bg.SharedFrameStream
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.bridge.CliScreenPush
import ai.sol.next.bridge.VisualChangePair
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.util.UUID

/** Synthetic VD only. Measure through visual differencing and payload creation.
 * The receiver here replaces the app-server and never contacts a provider. */
internal class SharedSignalProbe {
    private val prepared = mutableListOf<Long>()
    private var offered = 0
    private var last = -1

    suspend fun run(display: SolVirtualDisplay, feed: SharedFrameStream) = coroutineScope {
        val signals = Channel<String>(Channel.CONFLATED)
        val pipe = CliScreenPush(UUID.randomUUID().toString(), this, { signals.trySend(it).isSuccess })
        check(pipe.arm("test", "Describe motion", false))
        val receiver = launch {
            for (line in signals) {
                val nonce = JSONObject(line).optString("signal")
                val ticket = pipe.claim(nonce) ?: continue
                check(ticket.change.seq > last)
                last = ticket.change.seq
                check(ticket.snapshot("instrumentation").containsKey("input"))
                prepared += SystemClock.uptimeMillis() - ticket.change.at
                pipe.feedback("DONE", nonce)
            }
        }
        // Reuse both arrays. Sample a bounded preview to match the visual
        // comparison's maximum dimensions, independent of the source rate.
        val w = minOf(display.bufferWidth, 432)
        val h = w * display.bufferHeight / display.bufferWidth
        var previous = IntArray(w*h)
        var current = IntArray(w*h)
        var epoch = 0L
        var initial = true
        try {
            while (isActive) {
                if (!feed.awaitUpdate(epoch, feed.lastUiUptimeMs, 300)) continue
                val at = display.withTimedFrameSnapshot { bitmap, seq, stamp ->
                    epoch = seq
                    val resized = Bitmap.createScaledBitmap(bitmap, w, h, true)
                    try { resized.getPixels(current, 0, w, 0, 0, w, h) }
                    finally { if (resized !== bitmap) resized.recycle() }
                    stamp
                }
                if (at != null) {
                    if (!initial) VisualChangePair.encode(previous, current, w, h)?.let { jpeg ->
                        pipe.offer(CliScreenPush.Change(++offered, emptyList(), jpeg, at))
                    }
                    initial = false
                    previous = current.also { current = previous }
                }
                delay(42L)
            }
        } finally {
            pipe.close()
            receiver.cancel()
            signals.close()
        }
    }

    fun report(result: Bundle) {
        val n = prepared.size
        check(n >= 2) { "No continuous visual notifications. Offered=$offered ready=$n" }
        prepared.sort()
        result.putString("payloadReady", "offered=$offered ready=$n p50_ms=${prepared[(n-1)/2]} " +
            "p95_ms=${prepared[(n*95-1)/100]} max_ms=${prepared.last()}")
    }
}
