// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

internal fun interface PhoneLayoutSink {
    fun layout(dark: Boolean, available: Boolean, x: Float, right: Float, y: Float, bottom: Float)
}

private const val PREFIX = "{\"type\":\"layout\",\"dark\":"

/**
 * During IME and viewport animations phone.js can post geometry on every frame.
 * Read its fixed JSON.stringify shape without building a JSONObject and boxed
 * numbers on the UI thread. Any variation goes to the existing JSON handler.
 * Never publish a partial frame or dispatch through a second queue.
 */
internal fun dispatchPhoneLayout(raw: String, sink: PhoneLayoutSink): Boolean {
    if (!raw.startsWith(PREFIX)) return false
    val frame = LayoutReader(raw)
    val dark = frame.flag() ?: return false
    if (!frame.consume(",\"available\":")) return false
    val available = frame.flag() ?: return false
    val x = frame.ratio(",\"x\":")
    val right = frame.ratio(",\"right\":")
    val y = frame.ratio(",\"y\":")
    val bottom = frame.ratio(",\"bottom\":")
    if (x < 0f || right < 0f || y < 0f || bottom < 0f || !frame.finished()) return false
    sink.layout(dark, available, x, right, y, bottom)
    return true
}

private class LayoutReader(private val raw: String) {
    private var cursor = PREFIX.length

    fun consume(token: String): Boolean {
        if (!raw.startsWith(token, cursor)) return false
        cursor += token.length
        return true
    }

    fun finished() = cursor == raw.lastIndex && raw[cursor] == '}'

    fun flag(): Boolean? = when {
        consume("true") -> true
        consume("false") -> false
        else -> null
    }

    // phone.js rounds to 1/10000 and clamps to [0, 1]. Keep the same
    // decimal -> Double -> Float conversion as JSONObject.optDouble.
    fun ratio(field: String): Float {
        if (!consume(field)) return -1f
        if (consume("1")) return 1f
        if (!consume("0")) return -1f
        if (!consume(".")) return 0f
        var value = 0
        var scale = 1
        while (cursor < raw.length && raw[cursor] in '0'..'9') {
            if (scale == 10_000) return -1f
            value = value * 10 + (raw[cursor++] - '0')
            scale *= 10
        }
        return if (scale == 1) -1f else (value.toDouble() / scale).toFloat()
    }
}
