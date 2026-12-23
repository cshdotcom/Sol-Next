// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.session

/** Per-turn UI snapshots only. Raw token consumers bypass this buffer. Single producer. */
internal class StreamRenderBuffer(refreshHz: Float) {
    private val frameNs = frameDuration(refreshHz)
    private val value = StringBuilder()
    private var published = 0
    private var lastNs = 0L

    fun append(chunk: String, nowNs: Long): String? {
        if (chunk.isEmpty()) return null
        value.append(chunk)
        // Large Markdown documents cost more to lay out. Limit copies while they are growing.
        val budget = if (value.length > 8192) maxOf(frameNs, 32_000_000L) else frameNs
        return if (published == 0 || nowNs - lastNs >= budget) flush(nowNs) else null
    }

    fun flush(nowNs: Long): String? {
        if (published == value.length) return null
        published = value.length
        lastNs = nowNs
        return value.toString()
    }

    override fun toString() = value.toString()

    /** A bounded projection over the speech engine's own cumulative buffer. No second transcript. */
    class VoicePreview(refreshHz: Float) {
        private val frameNs = frameDuration(refreshHz)
        private var lastNs = 0L
        private var visible = 0

        fun snapshot(text: CharSequence, nowNs: Long, final: Boolean = false): String? {
            val end = minOf(text.length, 260)
            if (end <= visible || !final && end < 260 && visible != 0 && nowNs - lastNs < frameNs) return null
            lastNs = nowNs
            visible = end
            return text.substring(0, if (text[end - 1].isHighSurrogate()) end - 1 else end)
        }

        fun reset() { visible = 0 }
    }

    companion object {
        private fun frameDuration(hz: Float) = (1_000_000_000.0 / if (hz.isFinite()) hz.coerceIn(60f, 120f) else 60f).toLong()

        fun displayHz(context: android.content.Context): Float = runCatching {
            context.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate
        }.getOrNull() ?: 60f
    }
}
