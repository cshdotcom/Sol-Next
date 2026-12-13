package ai.sol.next.bg

import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import kotlin.math.abs
import kotlin.math.roundToInt

/** The display's transient status never replaces progress recorded by its worker. */
internal object SlotPreviewPolicy {
    fun step(state: DisplayContentState?, displayId: Int, progress: String): String = when (state) {
        DisplayContentState.SECURE_CONTENT -> "🔒 受安全保护（如验证码/支付页），请移至主屏操作"
        DisplayContentState.FRAME_UNAVAILABLE -> "画面加载/切换中，正在重试捕获…"
        DisplayContentState.TASK_MOVED_OR_EMPTY -> "应用已移出此虚拟屏 · 屏ID #$displayId 待命"
        else -> progress
    }

    fun ready(state: DisplayContentState?) = state == DisplayContentState.ACTIVE

    /** Upright previews are downsampled, so tolerate rounding of the shorter edge. */
    fun matches(width: Int, height: Int, expectedWidth: Int, expectedHeight: Int): Boolean {
        if (minOf(width, height, expectedWidth, expectedHeight) <= 0) return false
        return abs(width.toLong() * expectedHeight - height.toLong() * expectedWidth) <=
            2L * maxOf(expectedWidth, expectedHeight)
    }

    fun fit(width: Int, height: Int, maxEdge: Int, minEdge: Int = 1): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxEdge >= minEdge && minEdge > 0)
        val ratio = maxEdge.toDouble() / maxOf(width, height)
        return (width * ratio).roundToInt().coerceIn(minEdge, maxEdge) to
            (height * ratio).roundToInt().coerceIn(minEdge, maxEdge)
    }
}
