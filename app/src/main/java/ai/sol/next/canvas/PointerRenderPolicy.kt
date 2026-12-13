package ai.sol.next.canvas

import ai.sol.next.bg.SolTouchTimeline
import android.os.PowerManager
import androidx.compose.ui.geometry.Offset

/** Only decoration changes with load. A moving tip always follows the dispatch clock. */
internal enum class PointerDetail(val trailSegments: Int) {
    FULL(48), LIGHT(16), TIP(0),
}

internal class PointerRenderPolicy(refreshHz: Float) {
    private val hz = refreshHz.takeIf { it.isFinite() && it in 20f..360f } ?: 60f
    private val frameBudget = (1_000_000_000.0 / hz).toLong()
    private var previousFrame = 0L
    private var pressure = 0
    private var previousTap = -1L

    // Hysteresis avoids flashing the decorations on and off after one missed frame.
    fun frame(nanos: Long) {
        if (previousFrame > 0 && nanos > previousFrame) {
            val gap = nanos - previousFrame
            pressure = when {
                gap > 3 * frameBudget -> pressure + 18
                gap > frameBudget * 3 / 2 -> pressure + 7
                else -> pressure - 1
            }.coerceIn(0, 32)
        }
        previousFrame = nanos
    }

    // Intentional waits between gestures, during a hold or in a staggered path are not jank.
    fun pause() { previousFrame = 0L }

    /** Repeated taps should mark the target once, without scheduling overlapping pulse frames. */
    fun rapidTap(startMs: Long, stationaryTap: Boolean): Boolean {
        val rapid = stationaryTap && previousTap >= 0 && startMs - previousTap in 0L..150L
        previousTap = if (stationaryTap) startMs else -1L
        return rapid
    }

    fun beginGesture() {
        pause()
        // A stationary tap in TIP mode has no frame callbacks to recover the budget.
        pressure /= 2
    }

    fun detail(displays: Int, fingers: Int, thermal: Int): PointerDetail = when {
        thermal >= PowerManager.THERMAL_STATUS_SEVERE || pressure >= 12 -> PointerDetail.TIP
        displays >= 4 && (fingers > 1 || thermal >= PowerManager.THERMAL_STATUS_MODERATE) -> PointerDetail.TIP
        displays > 1 || fingers > 2 || pressure >= 4 || hz < 48f || (hz > 100f && fingers > 1) ||
            thermal >= PowerManager.THERMAL_STATUS_MODERATE -> PointerDetail.LIGHT
        else -> PointerDetail.FULL
    }
}

/** Times and corrected fractional pixels come directly from the input timeline. */
internal class SolPointerStroke(path: SolTouchTimeline.Path) {
    val points = path.points
    val start = path.start
    val end = path.end
    private var cursor = 0
    private var holdStart = -1L
    private var holdEnd = -1L

    /** Find the last reached anchor, jumping directly over stale samples after a missed frame. */
    fun indexAt(t: Long): Int {
        if (t <= start) return 0
        if (t >= end) return points.lastIndex
        if (points[cursor].time <= t && points[cursor + 1].time > t) return cursor
        var lo = 0
        var hi = points.lastIndex
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (points[mid].time <= t) lo = mid else hi = mid
        }
        cursor = lo
        return lo
    }

    /** Same interpolation as SolTouchTimeline.Path.at, with an unboxed Offset in the draw loop. */
    fun tipAt(t: Long, index: Int = indexAt(t)): Offset {
        val a = points[index]
        if (t <= a.time || index == points.lastIndex) return Offset(a.x, a.y)
        val b = points[index + 1]
        val u = (t - a.time).toFloat() / (b.time - a.time)
        return Offset(a.x + (b.x - a.x) * u, a.y + (b.y - a.y) * u)
    }

    fun opacity(t: Long, reduced: Boolean): Float = when {
        t < start || t >= end + TAIL -> 0f
        reduced -> 1f
        else -> ((end + TAIL - t) / FADE.toFloat()).coerceIn(0f, 1f)
    }

    /** Zero asks for a vsync, positive values skip static intervals, MAX means fully expired. */
    fun nextWake(t: Long, reduced: Boolean, detail: PointerDetail = PointerDetail.FULL): Long {
        if (t < start) return start - t
        if (t >= end + TAIL) return Long.MAX_VALUE
        if (reduced) return if (t < end) end - t else end + TAIL - t
        if (t >= end) return when (detail) {
            PointerDetail.TIP -> end + TAIL - t
            PointerDetail.LIGHT -> (end + TAIL - FADE - t).coerceAtLeast(0L)
            PointerDetail.FULL -> 0L
        }
        if (detail == PointerDetail.FULL && t < start + PULSE) return 0L
        if (t >= holdStart && t < holdEnd) return holdEnd - t
        var i = indexAt(t)
        val a = points[i]
        while (i < points.lastIndex) {
            val b = points[i + 1]
            if (a.x != b.x || a.y != b.y) break
            i++
        }
        holdStart = a.time
        holdEnd = points[i].time
        return (holdEnd - t).coerceAtLeast(0L)
    }

    companion object {
        const val PULSE = 255L
        const val TAIL = 390L
        private const val FADE = 230L
    }
}
