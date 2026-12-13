package ai.sol.next.bg

/** Pointer coordinates are input-display pixels, not the dimensions of the preview bitmap. */
internal object SolTouchTimeline {
    const val MAGIC = -0x534f4c36
    const val TICK = 7L
    const val MAX_DURATION_MS = 12_000L
    const val MAX_POINTS = 1024
    data class Point(val x: Float, val y: Float, val time: Long)
    data class Path(val points: List<Point>) {
        val start get() = points.first().time
        val end get() = points.last().time
        fun at(time: Long): Point {
            if (time <= start) return points.first()
            if (time >= end) return points.last()
            val index = points.binarySearchBy(time) { it.time }
            if (index >= 0) return points[index]
            val next = -index - 1
            val a = points[next - 1]
            val b = points[next]
            val u = (time - a.time).toFloat() / (b.time - a.time)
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

    /** Absolute deadlines avoid drift. Skip only stale interpolated samples, never an explicit point. */
    fun play(plan: Plan, now: () -> Long, wait: (Long) -> Unit, owns: () -> Boolean, dispatch: (Event) -> Boolean): Boolean {
        if (plan.paths.size !in 1..5 || !plan.paths.all(::valid)) return false
        val paths = plan.paths
        val anchors = paths.flatMap { path -> path.points.map { it.time } }.toSortedSet()
        val deadlines = anchors.toMutableSet()
        paths.forEach { path ->
            path.points.zipWithNext().forEach { (a,b) ->
                if (a.x != b.x || a.y != b.y) for (t in a.time + TICK until b.time step TICK) deadlines += t
            }
        }
        val active = ArrayList<Int>(5)
        var origin = now()
        var last = 0L
        fun emit(kind: Kind, index: Int, time: Long) =
            dispatch(Event(kind,index,active.map { id -> Finger(id,paths[id].at(time)) },time))
        return try {
            for (time in deadlines.sorted()) {
                if (!owns()) return false
                var remaining = origin + time - now()
                while (remaining > 0) {
                    wait(minOf(remaining, TICK))
                    if (!owns()) return false
                    remaining = origin + time - now()
                }
                if (time !in anchors && remaining <= -TICK) continue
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
                    val late=now()-(origin+time)
                    if(late>0)origin+=late
                    active += id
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
