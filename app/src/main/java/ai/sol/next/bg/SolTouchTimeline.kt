package ai.sol.next.bg

/** Pointer coordinates are input-display pixels, not the dimensions of the preview bitmap. */
internal object SolTouchTimeline {
    const val MAGIC = -0x534f4c36
    const val TICK = 7L
    const val MAX_DURATION_MS = 12_000L
    const val MAX_POINTS = 1024
    // MotionEvent uses integer uptime milliseconds. Round absolute sample
    // indices so 144 Hz uses both 6 and 7 ms gaps without accumulating drift.
    class Cadence(hz: Int) {
        val rate = hz.coerceIn(1, 144)
        val minGapMs = (500L / rate).coerceAtLeast(1L)
        private fun deadline(frame: Long) = (frame * 1000L + rate / 2) / rate

        fun nextAfter(elapsedMs: Long): Long {
            val frame = elapsedMs.coerceAtLeast(0L) * rate / 1000L + 1L
            val next = deadline(frame)
            return if (next > elapsedMs) next else deadline(frame + 1)
        }
    }

    fun refreshHz(actual: Float): Int =
        if (actual.isFinite() && actual >= 1f) (actual + 0.5f).toInt().coerceIn(1, 144) else 60

    data class Point(val x: Float, val y: Float, val time: Long)
    data class Path(val points: List<Point>) {
        val start get() = points.first().time
        val end get() = points.last().time
        fun at(time: Long, smooth: Boolean = false): Point {
            if (time <= start) return points.first()
            if (time >= end) return points.last()
            val index = points.binarySearchBy(time) { it.time }
            if (index >= 0) return points[index]
            val next = -index - 1
            val a = points[next - 1]
            val b = points[next]
            val t = (time - a.time).toFloat() / (b.time - a.time)
            val u = if (smooth) t * t * t * (10f + t * (-15f + 6f * t)) else t
            return Point(a.x + (b.x - a.x) * u, a.y + (b.y - a.y) * u, time)
        }
    }
    data class Plan(val rotation: Int, val paths: List<Path>)
    data class Finger(val id: Int, val point: Point)
    enum class Kind { DOWN, MOVE, UP, CANCEL }
    data class Event(val kind: Kind, val index: Int, val fingers: List<Finger>, val at: Long)

    private fun valid(path: Path): Boolean = path.points.size in 2..MAX_POINTS &&
        path.points.all { it.time in 0L..MAX_DURATION_MS && it.x in 0f..65535f && it.y in 0f..65535f } &&
        path.points.zipWithNext().all { (a,b) -> a.time < b.time }

    fun encode(plan: Plan): IntArray? {
        if (plan.rotation !in 0..3 || plan.paths.size !in 1..5 || !plan.paths.all(::valid)) return null
        val wire = IntArray(3 + plan.paths.sumOf { 1 + it.points.size * 3 })
        wire[0] = MAGIC
        wire[1] = plan.rotation
        wire[2] = plan.paths.size
        var pos = 3
        for (path in plan.paths) {
            wire[pos++] = path.points.size
            for (point in path.points) {
                wire[pos++] = point.x.toBits()
                wire[pos++] = point.y.toBits()
                wire[pos++] = point.time.toInt()
            }
        }
        return wire
    }

    fun decode(wire: IntArray): Plan? {
        if (wire.size < 6) return null
        if (wire[0] != MAGIC) {
            if (wire.size % 6 != 0 || wire.size / 6 !in 1..5) return null
            val paths = (wire.indices step 6).map { b ->
                val start = wire[b+4].toLong()
                val rawEnd = wire[b+5].toLong()
                if (start < 0 || rawEnd < start || start >= MAX_DURATION_MS || rawEnd > MAX_DURATION_MS) return null
                val end = maxOf(start+1,rawEnd)
                Path(listOf(Point(wire[b].toFloat(),wire[b+1].toFloat(),start),
                    Point(wire[b+2].toFloat(),wire[b+3].toFloat(),end)))
            }
            return Plan(-1, paths).takeIf { paths.all(::valid) }
        }
        if (wire[1] !in 0..3 || wire[2] !in 1..5) return null
        var pos = 3
        val paths = ArrayList<Path>(wire[2])
        repeat(wire[2]) {
            if (pos >= wire.size) return null
            val count = wire[pos++]
            if (count !in 2..MAX_POINTS || pos + count * 3 > wire.size) return null
            val path = Path(List(count) {
                Point(Float.fromBits(wire[pos++]), Float.fromBits(wire[pos++]), wire[pos++].toLong())
            })
            if (!valid(path)) return null
            paths += path
        }
        return if (pos == wire.size) Plan(wire[1], paths) else null
    }

    /** Retain a legacy single stroke's exact hold, movement and release deadlines. */
    fun stroke(xs: IntArray, ys: IntArray, times: LongArray): Plan? {
        val n=times.size
        if(n !in 2..MAX_POINTS || xs.size!=n || ys.size!=n || times.first()!=0L)return null
        val points=ArrayList<Point>(n)
        for(i in times.indices) {
            val point=Point(xs[i].toFloat(),ys[i].toFloat(),times[i])
            val previous=points.lastOrNull()
            if(previous!=null && previous.time==point.time) {
                if(previous.x!=point.x || previous.y!=point.y)return null
                continue
            }
            points+=point
        }
        val path=Path(points)
        return Plan(-1,listOf(path)).takeIf {valid(path)}
    }

    /** Use the monotonic clock at nanosecond resolution. No spin waits.
     * Interruption belongs to cancellation, including while parked. */
    fun playRealtime(
        plan: Plan, owns: () -> Boolean, hz: Int, smooth: Boolean = false, phase: () -> Long = { 0L }, dispatch: (Event) -> Boolean,
    ): Boolean = playTimed(
        plan, System::nanoTime, { java.util.concurrent.locks.LockSupport.parkNanos(it) },
        { !Thread.currentThread().isInterrupted && owns() }, hz, smooth, true, phase, dispatch,
    )

    /** Retain the millisecond clock entry point for deterministic simulations. */
    fun play(
        plan: Plan, now: () -> Long, wait: (Long) -> Unit, owns: () -> Boolean,
        hz: Int = 144, smooth: Boolean = false, dispatch: (Event) -> Boolean,
    ): Boolean = playTimed(plan, { now() * NS }, { wait(it / NS) }, owns, hz, smooth, false, { 0L }, dispatch)

    private const val NS = 1_000_000L

    /** Absolute deadlines avoid drift. Skip only stale interpolated samples, never an explicit point. */
    internal fun playTimed(
        plan: Plan, now: () -> Long, wait: (Long) -> Unit, owns: () -> Boolean,
        hz: Int, smooth: Boolean, fractional: Boolean, phase: () -> Long, dispatch: (Event) -> Boolean,
    ): Boolean {
        if (plan.paths.size !in 1..5 || !plan.paths.all(::valid)) return false
        val paths = plan.paths
        val anchors = paths.flatMapTo(java.util.TreeSet<Long>()) { path -> path.points.map { it.time } }
        val deadlines = anchors.toMutableSet()
        val cadence = Cadence(hz)
        paths.forEach { path ->
            path.points.zipWithNext().forEach { (a,b) ->
                if (a.x != b.x || a.y != b.y) {
                    var t = cadence.nextAfter(a.time)
                    while (t < b.time) {
                        // A single global grid for all fingers, even for staggered DOWNs.
                        if (t - a.time >= cadence.minGapMs && b.time - t >= cadence.minGapMs) deadlines += t
                        t = cadence.nextAfter(t)
                    }
                }
            }
        }
        val active = ArrayList<Int>(5)
        val ordered = deadlines.sorted()
        val step = cadence.minGapMs * NS
        // Android event times and explicit waypoints stay in milliseconds.
        // Only the wake-up instant for interpolated moves uses fractional vsync.
        var bias = 0L
        var fixed = false
        val period = 1_000_000_000L / cadence.rate
        fun offset(ms: Long): Long {
            if (!fixed || ms in anchors) return ms * NS
            val frame = (ms * cadence.rate + 500L) / 1000L
            val target = frame * 1_000_000_000L / cadence.rate + bias
            // Even a half-frame phase shift must never overtake another finger's
            // DOWN, UP or explicit waypoint. Drop stale interpolation below.
            val before = anchors.lower(ms) ?: return ms * NS
            val after = anchors.higher(ms) ?: return ms * NS
            return target.coerceIn((before + 1L) * NS, (after - 1L) * NS)
        }
        var origin = now()
        var last = 0L
        var sentAt = origin - step
        fun emit(kind: Kind, index: Int, time: Long) =
            dispatch(Event(kind,index,active.map { id -> Finger(id,paths[id].at(time, smooth)) },time))
        return try {
            for (time in ordered) {
                if (!owns()) return false
                if (fractional && !fixed && time !in anchors) {
                    val phaseAt = phase()
                    if (phaseAt > 0 && now() - phaseAt in 0L..100_000_000L) {
                        // Send after this frame's input collection, leaving most
                        // of a period for the next dispatch and app redraw.
                        val target = phaseAt + period / 3
                        val diff = (target - origin) % period
                        val shift = if (diff > period / 2) diff - period
                            else if (diff < -period / 2) diff + period else diff
                        // Phase only affects interpolated positions.
                        bias = shift.coerceIn(-period / 2, period / 2)
                        fixed = true
                    }
                }
                val deadline = origin + offset(time)
                var remaining = deadline - now()
                while (remaining > 0) {
                    wait(minOf(remaining, TICK * NS))
                    if (!owns()) return false
                    remaining = deadline - now()
                }
                if (time !in anchors) {
                    // Ownership may involve a display query. Read the clock after it,
                    // so a slow check cannot send an obsolete pre-check position.
                    if (!owns()) return false
                    val actual = now()
                    val nextFrame = cadence.nextAfter(time)
                    val nextAnchor = anchors.higher(time) ?: continue
                    // Another finger's DOWN, corner or UP can come before the next
                    // frame. That event already carries every held finger's position.
                    if (actual - sentAt < step || actual >= origin + offset(nextFrame) ||
                        origin + nextAnchor * NS - actual < step) continue
                    // Catch up within this frame without shifting future deadlines or
                    // replaying missed frames. Exclude the intentional vsync bias.
                    last = minOf(time + (actual - deadline) / NS, nextFrame - 1L, nextAnchor - 1L)
                    sentAt = actual
                    if (active.isNotEmpty() && !emit(Kind.MOVE, -1, last)) return false
                    continue
                }
                sentAt = now()
                last = time
                var transitioned = false
                for (idx in active.indices.reversed()) {
                    if (paths[active[idx]].end != time) continue
                    if (!owns() || !emit(Kind.UP, idx, time)) return false
                    active.removeAt(idx)
                    transitioned = true
                }
                for (id in paths.indices) {
                    if (paths[id].start != time) continue
                    if (!owns()) return false
                    // A preceding Binder call may have delayed this DOWN. Keep the full
                    // requested hold/drag after its actual arrival instead of releasing early.
                    val late = now() - (origin + time * NS)
                    if (late > 0) origin += late
                    active += id
                    sentAt = now()
                    if (!emit(Kind.DOWN, active.lastIndex, time)) return false
                    transitioned = true
                }
                if (!transitioned && active.isNotEmpty() && (!owns() || !emit(Kind.MOVE, -1, time))) return false
            }
            active.isEmpty()
        } finally {
            if (active.isNotEmpty()) runCatching { emit(Kind.CANCEL, -1, last) }
        }
    }
}
