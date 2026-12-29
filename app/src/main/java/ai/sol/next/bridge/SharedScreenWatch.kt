// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SharedScreen
import kotlinx.serialization.json.*

/** A wakeup is only a hint. Neither pixels nor labels are read from the event itself. */
internal data class SharedScreenWatch(val mode: String, val timeoutMs: Long) {
    companion object {
        private val modes = listOf("ui", "visual", "motion", "any")
        val properties = buildJsonObject {
            put("mode", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(modes.map(::JsonPrimitive)))
                put("description", "ui for control updates, visual for pixel changes, any for either (default). For motion set include_image=true and mode=motion to compare two fresh frames locally in a single call.")
            })
            put("timeout_ms", buildJsonObject {
                put("type", "integer")
                put("minimum", 50)
                put("maximum", 10000)
                put("description", "Local wait budget, default 4000 ms. The last protected read may take extra time.")
            })
            put("include_image", buildJsonObject {
                put("type", "boolean")
                put("description", "Attach the verified screenshot if supported. Defaults to false. Motion requires true and returns a pair if changed.")
            })
        }

        fun parse(args: JsonObject): SharedScreenWatch? {
            if (!properties.keys.containsAll(args.keys)) return null
            val mode = args["mode"] ?: JsonPrimitive("any")
            val timeout = args["timeout_ms"] ?: JsonPrimitive(4000)
            val image = args["include_image"] ?: JsonPrimitive(false)
            if (mode !is JsonPrimitive || !mode.isString || mode.content !in modes ||
                timeout !is JsonPrimitive || timeout.isString || image !is JsonPrimitive ||
                image.isString || image.booleanOrNull == null) return null
            if (mode.content == "motion" && image.booleanOrNull != true) return null
            return SharedScreenWatch(mode.content, timeout.longOrNull?.takeIf { it in 50L..10000L } ?: return null)
        }
    }

    data class Result(
        val screen: SharedScreen, val ui: Boolean, val visual: Boolean, val matched: Boolean,
        val waitMs: Long, val checks: Int,
    )

    /** Only hold the validated baseline and newest observation. No polling of the model. */
    suspend fun waitFor(
        baseline: SharedScreen,
        now: () -> Long,
        awaitSignal: suspend (Long, Long, Long, Boolean) -> Boolean,
        read: suspend () -> SharedScreen,
    ): Result {
        val start = now()
        var last = baseline
        var checks = 0
        while (true) {
            val remaining = (timeoutMs - (now() - start)).coerceAtLeast(0L)
            val signal = remaining > 0L && awaitSignal(last.frameEpoch, last.capturedAtUptimeMs, remaining, mode == "ui")
            last = read()
            checks++
            val ui = last.nodes != baseline.nodes
            val visual = last.visualSignature != baseline.visualSignature
            val matched = when (mode) {
                "ui" -> ui
                "visual", "motion" -> visual
                else -> ui || visual
            }
            val elapsed = now() - start
            if (matched || !signal || elapsed >= timeoutMs) {
                return Result(last, ui, visual, matched, elapsed, checks)
            }
        }
    }
}

/** A bounded summary of already cleared JPEGs, never a substitute for input validation. */
internal object MotionBounds {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        override fun toString() = "[$left,$top,$right,$bottom]"
    }

    fun from(first: SharedScreen, last: SharedScreen): Box? {
        if (first.width != last.width || first.height != last.height ||
            first.width !in 1..1280 || first.height !in 1..1280) return null
        fun decode(screen: SharedScreen) = screen.jpeg?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
        val a = decode(first) ?: return null
        try {
            val b = decode(last) ?: return null
            try {
                if (a.width != first.width || a.height != first.height || b.width != a.width || b.height != a.height) return null
                return locate(a.width, a.height) { y, rows, old, new ->
                    a.getPixels(old, 0, a.width, 0, y, a.width, rows)
                    b.getPixels(new, 0, b.width, 0, y, b.width, rows)
                }
            } finally { b.recycle() }
        } finally { a.recycle() }
    }

    /** Ignore small JPEG quantization differences. Coordinates use the exact tool image scale. */
    internal fun locate(width: Int, height: Int, fill: (Int, Int, IntArray, IntArray) -> Unit): Box? {
        require(width in 1..1280 && height in 1..1280)
        val a = IntArray(width * 16)
        val b = IntArray(a.size)
        var left = width
        var right = -1
        var top = height
        var bottom = -1
        for (y in 0 until height step 16) {
            val count = minOf(16, height - y)
            fill(y, count, a, b)
            for (i in 0 until count * width) {
                val p = a[i]
                val q = b[i]
                if (p == q) continue
                if (kotlin.math.abs((p and 255) - (q and 255)) < 40 &&
                    kotlin.math.abs(((p ushr 8) and 255) - ((q ushr 8) and 255)) < 40 &&
                    kotlin.math.abs(((p ushr 16) and 255) - ((q ushr 16) and 255)) < 40) continue
                val x = i % width
                val row = y + i / width
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, row)
                bottom = maxOf(bottom, row)
            }
        }
        return if (right < 0) null else Box(left, top, right, bottom)
    }
}
