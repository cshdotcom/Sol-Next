package ai.sol.next.canvas

import ai.sol.next.bg.SolTouchTimeline.Path
import ai.sol.next.bg.SolTouchTimeline.Point
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * One conflated mailbox per visible display. Input never waits for a draw, a frame
 * callback or a path conversion. Only the preview owns the visual representation.
 */
internal object SolPointerEvents {
    class Gesture(val startMs: Long, val width: Int, val height: Int, val paths: List<Path>)

    // Identity matters here. The result of a late Binder call belongs to one dispatch.
    class Request(
        val startMs: Long, val width: Int, val height: Int,
        val paths: () -> List<Path>,
    )

    class Feed {
        internal var viewers = 0
        internal val latest = MutableStateFlow<Request?>(null)
        private val sequence = java.util.concurrent.atomic.AtomicLong()
        fun reserveTap(): Long = sequence.incrementAndGet()
        @Synchronized fun publishTap(ticket: Long, request: Request) {
            if (ticket == sequence.get()) latest.value = request
        }
        @Synchronized fun submit(request: Request) {
            sequence.incrementAndGet()
            latest.value = request
        }
        @Synchronized fun reset() {
            sequence.incrementAndGet()
            latest.value = null
        }
        fun reject(request: Request) { latest.compareAndSet(request, null) }
    }

    private val feeds = ConcurrentHashMap<Int, Feed>()
    val visibleDisplays: Int get() = feeds.size
    fun forDisplay(id: Int): Feed? = feeds[id]
    fun clear(id: Int) { feeds[id]?.reset() }

    fun events(displayId: Int): Flow<Gesture> = flow {
        if (displayId <= 0) return@flow
        // Register before the first dispatch can observe a new mailbox. A second
        // viewer must not replay a request published before its subscription.
        var initial: Request? = null
        val feed = feeds.compute(displayId) { _, old ->
            (old ?: Feed()).also { initial = it.latest.value; it.viewers++ }
        }!!
        try {
            var entering = true
            feed.latest.collect { request ->
                if (entering) {
                    entering = false
                    val skip = request === initial
                    initial = null
                    if (skip) return@collect
                }
                if (request == null) {
                    emit(Gesture(0, 0, 0, emptyList()))
                } else {
                    val paths = withContext(Dispatchers.Default) {
                        if (feed.latest.value !== request) emptyList()
                        else runCatching { request.paths() }.getOrDefault(emptyList())
                    }
                    if (feed.latest.value === request)
                        emit(Gesture(request.startMs, request.width, request.height, paths))
                }
            }
        } finally {
            feeds.computeIfPresent(displayId) { _, current ->
                if (current !== feed) current
                else { current.viewers--; current.takeIf { it.viewers > 0 } }
            }
        }
    }

    fun tap(x: Int, y: Int): List<Path> {
        val down = Point(x.toFloat(), y.toFloat(), 0L)
        return listOf(Path(listOf(down, down.copy(time = 28L))))
    }

    /** Matches the shell's diagonal axis, span limits and minimum-jerk timing. */
    fun pinch(cx: Int, cy: Int, startHalf: Int, endHalf: Int, duration: Long): List<Path> {
        val steps = (duration / 16L).toInt().coerceIn(8, 36)
        val from = startHalf.coerceIn(24, 900).toFloat()
        val to = endHalf.coerceIn(24, 900).toFloat()
        return List(2) { index ->
            val sign = if (index == 0) -1f else 1f
            fun at(span: Float, ms: Long) = Point(
                (cx + sign * .72f * span).coerceAtLeast(2f),
                (cy + sign * .69f * span).coerceAtLeast(2f), ms)
            Path(buildList {
                if (index == 0) add(at(from, 0L))
                add(at(from, 12L))
                for (i in 1..steps) {
                    val u = i.toFloat() / steps
                    val smooth = u * u * u * (10f + u * (-15f + 6f * u))
                    add(at(from + (to - from) * smooth, 12L + (duration * u).toLong()))
                }
                add(at(to, duration + if (index == 0) 46L else 36L))
            })
        }
    }
}
