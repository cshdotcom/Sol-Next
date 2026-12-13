package ai.sol.next.canvas

import ai.sol.next.ui.theme.SolTheme
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive

private class PointerGesture(event: SolPointerEvents.Gesture) {
    val strokes = Array(event.paths.size) { SolPointerStroke(event.paths[it]) }
    val maxX = (event.width - 1).coerceAtLeast(1).toFloat()
    val maxY = (event.height - 1).coerceAtLeast(1).toFloat()
}

/** Share one thermal callback across screen tiles. All access is on the UI thread. */
private object PointerThermal {
    private var observers = 0
    private var registered: PowerManager? = null
    var status = PowerManager.THERMAL_STATUS_NONE
        private set
    private val listener = PowerManager.OnThermalStatusChangedListener { status = it }

    fun attach(view: View) {
        if (++observers != 1) return
        registered = runCatching {
            view.context.applicationContext.getSystemService(PowerManager::class.java)
                ?.also { it.addThermalStatusListener(listener) }
        }.getOrNull()
    }

    fun detach() {
        if (--observers != 0) return
        runCatching { registered?.removeThermalStatusListener(listener) }
        registered = null
        status = PowerManager.THERMAL_STATUS_NONE
    }
}

private fun View.pointerVisible() = isAttachedToWindow && isShown && windowVisibility == View.VISIBLE && alpha > 0f

/**
 * A transparent sibling inside the fitted input rectangle. No input modifier or accessibility
 * action. Only the draw phase observes the animation clock. Hidden tiles unsubscribe entirely.
 */
@Composable
internal fun SolActionPointer(displayId: Int, modifier: Modifier = Modifier) {
    val view = LocalView.current
    val reduced = SolTheme.reduceMotion
    val ink = remember { PointerInk() }
    var onScreen by remember(view) { mutableStateOf(false) }
    var hostVisible by remember(view) { mutableStateOf(false) }

    DisposableEffect(view) {
        val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
        fun checkVisibility() {
            hostVisible = view.pointerVisible() && lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false
        }
        val observer = LifecycleEventObserver { _, _ -> checkVisibility() }
        val layout = ViewTreeObserver.OnGlobalLayoutListener { checkVisibility() }
        val tree = view.viewTreeObserver
        val window = if (Build.VERSION.SDK_INT >= 34) {
            ViewTreeObserver.OnWindowVisibilityChangeListener { checkVisibility() }
                .also { tree.addOnWindowVisibilityChangeListener(it) }
        } else null
        lifecycle?.addObserver(observer)
        tree.addOnGlobalLayoutListener(layout)
        checkVisibility()
        onDispose {
            lifecycle?.removeObserver(observer)
            if (tree.isAlive) {
                tree.removeOnGlobalLayoutListener(layout)
                if (Build.VERSION.SDK_INT >= 34 && window != null) tree.removeOnWindowVisibilityChangeListener(window)
            }
        }
    }

    var gesture by remember(displayId, view, reduced) { mutableStateOf<PointerGesture?>(null) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var detail by remember { mutableStateOf(PointerDetail.FULL) }

    LaunchedEffect(displayId, view, reduced) {
        // Observe outside composition so ON_STOP can release the feed even while frames are paused.
        snapshotFlow { onScreen && hostVisible }.collectLatest { visible ->
            if (!visible) return@collectLatest
            val policy = PointerRenderPolicy(view.display?.refreshRate ?: 60f)
            val onFrame = policy::frame
            if (!reduced) PointerThermal.attach(view)
            try {
                SolPointerEvents.events(displayId).collectLatest action@ { event ->
                    if (!view.pointerVisible() || event.width <= 0 || event.height <= 0 ||
                        event.paths.size !in 1..5 || event.paths.any { it.points.isEmpty() }
                    ) return@action
                    val start = event.startMs
                    if (SystemClock.uptimeMillis() - start >= event.paths.maxOf { it.end } + SolPointerStroke.TAIL) {
                        return@action
                    }
                    val point = event.paths.singleOrNull()
                    val rapid = policy.rapidTap(start, point != null && point.points.size == 2 &&
                        point.end - point.start <= 50L && point.points.first().x == point.points.last().x &&
                        point.points.first().y == point.points.last().y)
                    val active = PointerGesture(event)
                    policy.beginGesture()
                    try {
                        while (currentCoroutineContext().isActive && view.pointerVisible()) {
                            val t = SystemClock.uptimeMillis() - start
                            val level = if (reduced || rapid) PointerDetail.TIP else policy.detail(
                                SolPointerEvents.visibleDisplays, active.strokes.size, PointerThermal.status,
                            )
                            val wait = active.strokes.minOf { it.nextWake(t, reduced, level) }
                            if (wait == Long.MAX_VALUE) break
                            detail = level
                            elapsed = t
                            if (gesture !== active) gesture = active
                            if (wait > 0L) {
                                policy.pause()
                                delay(wait)
                            } else withFrameNanos(onFrame)
                        }
                    } finally {
                        gesture = null
                    }
                }
            } finally {
                if (!reduced) PointerThermal.detach()
            }
        }
    }

    Canvas(
        modifier.fillMaxSize().clipToBounds().onGloballyPositioned { coordinates ->
            onScreen = coordinates.isAttached && !coordinates.boundsInWindow().isEmpty
        },
    ) {
        val active = gesture ?: return@Canvas
        if (!onScreen || !hostVisible || size.minDimension < 2f) return@Canvas
        val t = elapsed
        val level = detail
        val tracks = active.strokes
        val arrow = minOf(25.dp.toPx(), size.minDimension * .15f)
        val sx = (size.width - 1f) / active.maxX
        val sy = (size.height - 1f) / active.maxY
        ink.prepare(arrow)
        // Paths go below every pointer so crossing fingers retain their identities.
        for (i in tracks.indices) {
            val stroke = tracks[i]
            val alpha = stroke.opacity(t, level == PointerDetail.TIP)
            ink.alphas[i] = alpha
            if (alpha <= 0f) continue
            val time = if (reduced && t < stroke.end) stroke.start else t
            val index = stroke.indexAt(time)
            val point = stroke.tipAt(time, index)
            val tip = Offset(point.x * sx, point.y * sy)
            ink.heads[i * 2] = tip.x
            ink.heads[i * 2 + 1] = tip.y
            if (level.trailSegments > 0) ink.trail(this, stroke, i, index, tip, alpha, sx, sy, level)
        }
        for (i in tracks.lastIndex downTo 0) {
            val alpha = ink.alphas[i]
            if (alpha <= 0f) continue
            val stroke = tracks[i]
            val tip = Offset(ink.heads[i * 2], ink.heads[i * 2 + 1])
            if (level == PointerDetail.FULL) {
                val first = stroke.points.first()
                ink.pulse(this, Offset(first.x * sx, first.y * sy), i, t - stroke.start, arrow)
                if (t >= stroke.end) ink.pulse(this, tip, i, t - stroke.end, arrow)
            }
            ink.pointer(this, tip, i, arrow, alpha, level)
        }
    }
}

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

    fun trail(
        scope: DrawScope, stroke: SolPointerStroke, finger: Int, index: Int,
        tip: Offset, alpha: Float, sx: Float, sy: Float, level: PointerDetail,
    ) = with(scope) {
        val from = (index + 1 - level.trailSegments).coerceAtLeast(0)
        val first = stroke.points[from]
        if (from == index && first.x * sx == tip.x && first.y * sy == tip.y) return@with
        trace.reset()
        trace.moveTo(first.x * sx, first.y * sy)
        for (i in from + 1..index) {
            val point = stroke.points[i]
            trace.lineTo(point.x * sx, point.y * sy)
        }
        trace.lineTo(tip.x, tip.y)
        if (level == PointerDetail.FULL) drawPath(trace, Color.White, alpha * .74f, traceOutline)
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

    fun pointer(scope: DrawScope, tip: Offset, finger: Int, unit: Float, alpha: Float, level: PointerDetail) = with(scope) {
        val color = palette[finger]
        if (finger > 0) {
            if (level == PointerDetail.FULL) drawCircle(shadow, unit * .31f, tip, alpha * .34f)
            drawCircle(Color.White, unit * .27f, tip, alpha)
            drawCircle(color, unit * .20f, tip, alpha)
            if (level == PointerDetail.FULL) drawCircle(Color.White, unit * .062f, tip, alpha)
        } else {
            // Mirror the tail at a boundary. The point itself is never shifted off the actual target.
            val sx = if (tip.x + unit > size.width) -1f else 1f
            val sy = if (tip.y + unit * 1.1f > size.height) -1f else 1f
            withTransform({
                translate(tip.x, tip.y)
                scale(sx * unit / 24f, sy * unit / 24f, pivot = Offset.Zero)
            }) {
                if (level == PointerDetail.FULL) drawPath(arrow, shadow, alpha * .32f, outline)
                drawPath(arrow, Color.White, alpha, edge)
                drawPath(arrow, color, alpha)
                if (level == PointerDetail.FULL) drawPath(facet, Color.White, alpha * .23f)
            }
        }
    }
}
