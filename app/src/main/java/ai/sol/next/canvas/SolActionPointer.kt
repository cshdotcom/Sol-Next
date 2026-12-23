package ai.sol.next.canvas

import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.ui.theme.SolTheme
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive

/** All times refer to the actual dispatch clock, including staggered fingers and holds. */
internal class SolPointerStroke(val track: MultiTouchTrack) {
    val points: List<MultiTouchPoint> = track.timedPoints()
    val moves = points.any { it.x != track.x1 || it.y != track.y1 }

    fun opacity(t: Long, reduced: Boolean): Float = when {
        t < track.startMs || t >= track.endMs + TAIL -> 0f
        reduced -> 1f
        else -> ((track.endMs + TAIL - t) / 230f).coerceIn(0f, 1f)
    }

    /** Zero asks for a vsync, positive delays skip static intervals, MAX means fully expired. */
    fun nextWake(t: Long, reduced: Boolean): Long {
        if (t < track.startMs) return track.startMs - t
        if (t >= track.endMs + TAIL) return Long.MAX_VALUE
        if (reduced) return if (t < track.endMs) track.endMs - t else track.endMs + TAIL - t
        if (t < track.startMs + PULSE || t >= track.endMs) return 0L
        for (i in 1 until points.size) {
            val b = points[i]
            if (b.atMs <= t) continue
            val a = points[i - 1]
            if (a.x != b.x || a.y != b.y) return (a.atMs - t).coerceAtLeast(0L)
        }
        return track.endMs - t
    }

    companion object {
        const val PULSE = 255L
        const val TAIL = 390L
    }
}

/**
 * A transparent drawing sibling in the fitted input rectangle. There is deliberately no
 * input modifier or accessibility action here. Only drawing reads the animation clock.
 */
@Composable
internal fun SolActionPointer(displayId: Int, modifier: Modifier = Modifier) {
    val view = LocalView.current
    val reduced = SolTheme.reduceMotion
    val ink = remember { PointerInk() }
    var onScreen by remember { mutableStateOf(false) }
    var tracks by remember(displayId, reduced) { mutableStateOf(emptyList<SolPointerStroke>()) }
    var elapsed by remember(displayId, reduced) { mutableLongStateOf(0L) }

    LaunchedEffect(displayId, view, reduced) {
        fun visible() = onScreen && view.isAttachedToWindow && view.isShown &&
            view.windowVisibility == View.VISIBLE && view.alpha > 0f
        SolPointerEvents.events.filter { it.displayId == displayId }.conflate().collectLatest { gesture ->
            tracks = emptyList()
            if (!visible() || gesture.tracks.isEmpty() || ai.sol.next.bg.SkydiveVirtualHud.hasActiveAnimations(displayId)) return@collectLatest
            val active = gesture.tracks.take(5).map(::SolPointerStroke)
            val start = gesture.startMs
            try {
                while (currentCoroutineContext().isActive && visible()) {
                    val t = SystemClock.uptimeMillis() - start
                    val wait = active.minOf { it.nextWake(t, reduced) }
                    if (wait == Long.MAX_VALUE) break
                    if (tracks !== active) tracks = active
                    elapsed = t
                    if (wait > 0L) delay(wait) else withFrameNanos { }
                }
            } finally {
                tracks = emptyList()
            }
        }
    }

    Canvas(
        modifier.fillMaxSize().clipToBounds().onGloballyPositioned { coordinates ->
            onScreen = coordinates.isAttached && !coordinates.boundsInWindow().isEmpty
        },
    ) {
        if (!onScreen || tracks.isEmpty() || size.minDimension < 2f || ai.sol.next.bg.SkydiveVirtualHud.hasActiveAnimations(displayId)) return@Canvas
        val t = elapsed
        val arrow = minOf(25.dp.toPx(), size.minDimension * .15f)
        // Paths go below every pointer so crossing fingers retain their identities.
        ink.prepare(arrow)
        for (i in tracks.indices) {
            val stroke = tracks[i]
            val alpha = stroke.opacity(t, reduced)
            ink.alphas[i] = alpha
            if (alpha <= 0f) continue
            val track = stroke.track
            val time = if (reduced && t < track.endMs) track.startMs else t
            val tip = if (stroke.moves) {
                val (x, y) = track.sampleAt(time)
                screenPoint(x, y)
            } else screenPoint(track.x1.toFloat(), track.y1.toFloat())
            ink.heads[i * 2] = tip.x
            ink.heads[i * 2 + 1] = tip.y
            if (!reduced && stroke.moves) ink.trail(this, stroke, i, t, tip, alpha)
        }
        for (i in tracks.lastIndex downTo 0) {
            val alpha = ink.alphas[i]
            if (alpha <= 0f) continue
            val track = tracks[i].track
            val tip = Offset(ink.heads[i * 2], ink.heads[i * 2 + 1])
            if (!reduced) {
                ink.pulse(this, screenPoint(track.x1.toFloat(), track.y1.toFloat()), i, t - track.startMs, arrow)
                if (t >= track.endMs) ink.pulse(this, tip, i, t - track.endMs, arrow)
            }
            ink.pointer(this, tip, i, arrow, alpha)
        }
    }
}

private fun DrawScope.screenPoint(x: Float, y: Float) = Offset(
    x.coerceIn(0f, 999f) / 999f * (size.width - 1f),
    y.coerceIn(0f, 999f) / 999f * (size.height - 1f),
)

/** Paths and colors belong to this canvas, not to the input producer. */
private class PointerInk {
    val heads = FloatArray(10)
    val alphas = FloatArray(5)
    private var cachedUnit = -1f
    private lateinit var traceOutline: Stroke
    private lateinit var traceInk: Stroke
    private lateinit var pulseOutline: Stroke
    private lateinit var pulseInk: Stroke

    fun prepare(unit: Float) {
        if (cachedUnit == unit) return
        cachedUnit = unit
        val width = (unit * .085f).coerceAtLeast(1f)
        traceOutline = Stroke(width * 1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        traceInk = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        pulseOutline = Stroke(unit * .13f)
        pulseInk = Stroke(unit * .075f)
    }
    private val palette = arrayOf(
        Color(0xFF2264E9), Color(0xFF009C88), Color(0xFFDA710E),
        Color(0xFF8751E1), Color(0xFFD03F73),
    )
    private val shadow = Color(0xFF102349)
    private val trace = Path()
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(19.6f, 12.5f)
        lineTo(12.3f, 13.8f)
        lineTo(16.5f, 21.4f)
        lineTo(11.8f, 24f)
        lineTo(7.6f, 16.2f)
        lineTo(2.5f, 21.3f)
        close()
    }
    private val facet = Path().apply {
        moveTo(2.2f, 3.0f)
        lineTo(16.6f, 12.1f)
        lineTo(10.4f, 13.0f)
        close()
    }
    private val edge = Stroke(width = 2.65f, join = StrokeJoin.Round)
    private val outline = Stroke(width = 4.4f, join = StrokeJoin.Round)

    fun trail(scope: DrawScope, stroke: SolPointerStroke, finger: Int, t: Long, tip: Offset, alpha: Float) = with(scope) {
        val first = stroke.points.first()
        val origin = screenPoint(first.x.toFloat(), first.y.toFloat())
        trace.reset()
        trace.moveTo(origin.x, origin.y)
        for (i in 1 until stroke.points.size) {
            val point = stroke.points[i]
            if (point.atMs > t) break
            val p = screenPoint(point.x.toFloat(), point.y.toFloat())
            trace.lineTo(p.x, p.y)
        }
        trace.lineTo(tip.x, tip.y)
        drawPath(trace, Color.White, alpha * .74f, traceOutline)
        drawPath(trace, palette[finger], alpha * .85f, traceInk)
    }

    fun pulse(scope: DrawScope, at: Offset, finger: Int, age: Long, unit: Float) = with(scope) {
        if (age !in 0 until SolPointerStroke.PULSE) return@with
        val remaining = 1f - age / SolPointerStroke.PULSE.toFloat()
        val r = unit * (.22f + .7f * (1f - remaining * remaining))
        drawCircle(palette[finger], r, at, .14f * remaining)
        drawCircle(Color.White, r, at, .76f * remaining, pulseOutline)
        drawCircle(palette[finger], r, at, remaining, pulseInk)
    }

    fun pointer(scope: DrawScope, tip: Offset, finger: Int, unit: Float, alpha: Float) = with(scope) {
        val color = palette[finger]
        if (finger > 0) {
            drawCircle(shadow, unit * .31f, tip, alpha * .34f)
            drawCircle(Color.White, unit * .27f, tip, alpha)
            drawCircle(color, unit * .20f, tip, alpha)
            drawCircle(Color.White, unit * .062f, tip, alpha)
        } else {
            // Mirror the tail at a boundary. The point itself is never shifted off the actual target.
            val sx = if (tip.x + unit > size.width) -1f else 1f
            val sy = if (tip.y + unit * 1.1f > size.height) -1f else 1f
            withTransform({
                translate(tip.x, tip.y)
                scale(sx * unit / 24f, sy * unit / 24f, pivot = Offset.Zero)
            }) {
                drawPath(arrow, shadow, alpha * .32f, outline)
                drawPath(arrow, Color.White, alpha, edge)
                drawPath(arrow, color, alpha)
                drawPath(facet, Color.White, alpha * .23f)
            }
        }
    }
}
