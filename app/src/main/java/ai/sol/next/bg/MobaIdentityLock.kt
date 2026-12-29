// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One lock per training session. Positions and radii are measured in units of viewport height. */
internal class MobaIdentityLock {
    private companion object {
        const val LIMIT = 12
        const val HISTORY = 48
        const val LOST_MS = 650L
    }

    private class Body {
        var x = 0f
        var y = 0f
        var area = 0f
        var width = 0f
        var height = 0f
        var tint = 0
        var strip = false
        var assigned = false
        var merged = false
    }

    private class Track {
        var active = false
        var last = 0L
        var seen = 0
        var area = 0f
        var red = 0f
        var anchor = 0
        var green = 0f
        var blue = 0f
        var strip = false
        var px = 0f
        var py = 0f
        var vx = 0f
        var vy = 0f
        var match = -1
        var missed = 0
        var checkedAt = -1L
        var matches = 0
        val times = LongArray(HISTORY)
        val xs = FloatArray(HISTORY)
        val ys = FloatArray(HISTORY)

        fun predict(time: Long) {
            val dt = time - last
            val i = (seen - 1) % HISTORY
            px = xs[i] + vx * dt
            py = ys[i] + vy * dt
            match = -1
        }

        fun start(b: Body, time: Long) {
            seen = 0
            vx = 0f
            vy = 0f
            active = true
            strip = b.strip
            checkedAt = -1L
            matches = 0
            anchor = b.tint
            observe(b, time)
        }

        fun observe(b: Body, time: Long) {
            val gain = if (seen == 0) 1f else 0.16f
            area += (b.area - area) * gain
            red += ((b.tint ushr 16 and 255) - red) * gain
            green += ((b.tint ushr 8 and 255) - green) * gain
            blue += ((b.tint and 255) - blue) * gain
            missed = 0
            last = time
            val i = seen++ % HISTORY
            times[i] = time
            xs[i] = b.x
            ys[i] = b.y
            // Least squares on a spatial baseline: at 144Hz, two consecutive
            // samples frequently fall on the same pixel grid. Skip merged frames.
            var st = 0f
            var stt = 0f
            var sx = 0f
            var sy = 0f
            var sxt = 0f
            var syt = 0f
            for (age in 1 until min(seen, HISTORY)) {
                val j = (seen - 1 - age) % HISTORY
                val dt = (time - times[j]).toFloat()
                val dx = b.x - xs[j]
                val dy = b.y - ys[j]
                st += dt
                stt += dt * dt
                sx += dx
                sy += dy
                sxt += dx * dt
                syt += dy * dt
                val count = age + 1
                if (age == min(seen, HISTORY) - 1 || age >= 4 &&
                    (dx * dx + dy * dy >= 0.0064f || dt >= 250f)) {
                    val d = count * stt - st * st
                    if (d > 0f) {
                        vx = ((count * sxt - sx * st) / d).coerceIn(-0.003f, 0.003f)
                        vy = ((count * syt - sy * st) / d).coerceIn(-0.003f, 0.003f)
                    }
                    break
                }
            }
        }
    }

    private val bodies = Array(LIMIT) { Body() }
    private val tracks = Array(LIMIT) { Track() }
    private val costs = FloatArray(LIMIT * LIMIT)
    private var count = 0
    private var focus = -1
    private var time = -1L
    private var empty = false
    var x = 0f
        private set
    var y = 0f
        private set
    var confirmed = false
        private set
    // Tracking can continue while firing is unsafe. Never use a predicted
    // point, a health strip by itself or a merged centre to authorize a cast.
    var reliable = false
        private set
    private var stableAt = -1L
    private var stableFrom = -1L
    private var stableLock = -1L
    private var uncertainUntil = -1L
    private var limited = false
    private var nextProbe = 0
    private var mismatches = 0
    private var inspectedAt = -1L
    private var inspectedLock = -1L
    var tint = 0
        private set
    private var similarAt = -1L
    val contested get() = similarAt >= 0L && time - similarAt in 0L..900L
    var generation = 0L
        private set

    fun clear() {
        for (t in tracks) t.active = false
        focus = -1
        empty = false
        count = 0
        time = -1L
        reliable = false
        stableAt = -1L
        uncertainUntil = -1L
        similarAt = -1L
        inspectedAt = -1L
        confirmed = false
    }

    fun begin(now: Long) {
        if (time >= 0 && now - time !in 0L..150L) clear()
        if (!confirmed) stableAt = -1L
        count = 0
        limited = false
        reliable = false
        confirmed = false
        time = now
    }

    fun add(x: Float, y: Float, width: Float, height: Float, area: Int, tint: Int, strip: Boolean) {
        if (count >= LIMIT) {
            limited = true
            return
        }
        val b = bodies[count++]
        b.x = x
        b.y = y
        b.width = width
        b.height = height
        b.area = area.toFloat()
        b.tint = tint
        b.strip = strip
        b.assigned = false
        b.merged = false
    }

    private fun cost(t: Track, b: Body): Float {
        if (t.strip != b.strip || b.merged) return Float.POSITIVE_INFINITY
        val dx = b.x - t.px
        val dy = b.y - t.py
        val distance = dx * dx + dy * dy
        val speed = kotlin.math.sqrt(t.vx * t.vx + t.vy * t.vy)
        val radius = min(0.32f, 0.078f + max(0.00065f, speed * 1.45f) * (time - t.last))
        if (distance > radius * radius) return Float.POSITIVE_INFINITY
        val scale = abs(t.area - b.area) / max(t.area, b.area)
        val dr = (b.tint ushr 16 and 255) - t.red
        val dg = (b.tint ushr 8 and 255) - t.green
        val db = (b.tint and 255) - t.blue
        if (t.seen >= 4 && !t.strip) {
            // A sliver at the boundary of a merge is not a new bearing.
            if (t.missed > 0 && b.area * 2 < t.area) return Float.POSITIVE_INFINITY
            val sr = (t.anchor ushr 16 and 255) - (b.tint ushr 16 and 255)
            val sg = (t.anchor ushr 8 and 255) - (b.tint ushr 8 and 255)
            val sb = (t.anchor and 255) - (b.tint and 255)
            if (sr * sr + sg * sg + sb * sb > 1050 && dr * dr + dg * dg + db * db > 675)
                return Float.POSITIVE_INFINITY
        }
        val color = min(1f, (dr * dr + dg * dg + db * db) / 1500f)
        // After an occlusion the bearing may have changed. Penalise a
        // reversal more than a turn, but do not blindly extrapolate a shot.
        val i = (t.seen - 1) % HISTORY
        val dot = t.vx * (b.x - t.xs[i]) + t.vy * (b.y - t.ys[i])
        val reverse = if (t.missed > 0 && dot < 0f) min(0.05f, -dot * 750f) else 0f
        return distance + 0.003f * scale * scale + 0.046f * color + reverse
    }

    private fun mergedBody(b: Body): Boolean {
        var nearby = 0
        var largest = 0f
        for (t in tracks) {
            if (!t.active || t.strip != b.strip || t.seen < 3 || t.missed > 0 && t.seen < 6) continue
            if (abs(t.px - b.x) > b.width * 0.5f + 0.03f ||
                abs(t.py - b.y) > b.height * 0.5f + 0.03f) continue
            nearby++
            largest = max(largest, t.area)
        }
        // A blob replacing two moving bodies has no reliable measured centre.
        // Freeze both histories, even when perfectly overlapping sprites shrink.
        return nearby >= 2 && (b.area > largest * 1.25f || !hasSeparateNeighbour(b))
    }

    private fun hasSeparateNeighbour(body: Body): Boolean {
        for (i in 0 until count) {
            val b = bodies[i]
            if (b === body || b.strip != body.strip) continue
            val dx = b.x - body.x
            val dy = b.y - body.y
            if (dx * dx + dy * dy < 0.0225f) return true
        }
        return false
    }

    // A third body can enter a two-way merge and claim the emerging target.
    // Recover a lost lock only when one *measured* trajectory continues the
    // approach, its appearance still matches and the alternatives disagree.
    private fun reconnect() {
        if (focus < 0) return
        val old = tracks[focus]
        if (old.match >= 0 || old.seen < 6 || old.strip || old.missed < 3) return
        val i = (old.seen - 1) % HISTORY
        var j = i
        for (age in 1 until min(old.seen, HISTORY)) {
            j = (old.seen - 1 - age) % HISTORY
            if (old.last - old.times[j] >= 500L) break
        }
        val dx = old.xs[i] - old.xs[j]
        val dy = old.ys[i] - old.ys[j]
        val length = kotlin.math.sqrt(dx * dx + dy * dy)
        val dt = old.last - old.times[j]
        if (length < 0.045f || dt <= 0L) return
        val travel = length * (time - old.last) / dt
        var pick = -1
        for (k in tracks.indices) {
            val t = tracks[k]
            if (!t.active || t.match < 0 || t.strip || t.seen < 4) continue
            val b = bodies[t.match]
            if (b.area !in old.area * 0.56f..old.area * 1.48f) continue
            val ax = b.x - old.xs[i]
            val ay = b.y - old.ys[i]
            val forward = (dx * ax + dy * ay) / length
            val sideways = abs(dx * ay - dy * ax) / length
            if (forward !in travel * 0.50f..travel * 1.85f + 0.055f ||
                sideways > min(0.26f, 0.12f + travel * 0.8f)) continue
            val prior = (t.seen - min(t.seen, 5)) % HISTORY
            if (t.times[prior] <= old.last) continue
            val ux = b.x - t.xs[prior]
            val uy = b.y - t.ys[prior]
            if (dx * ux + dy * uy < length * 0.008f) continue
            if (abs(old.red - t.red) + abs(old.green - t.green) + abs(old.blue - t.blue) > 30f) continue
            if (pick >= 0) return
            pick = k
        }
        if (pick >= 0) {
            old.active = false
            focus = pick
            generation++
        }
    }

    interface AreaProbe {
        fun area(x: Float, y: Float, tint: Int): Int
    }

    // Validate an established lock against a small, rotating set of measured
    // alternatives. One contradictory frame or two equally good witnesses
    // cannot trigger a handoff. This method runs only for lookalike targets.
    fun reconsider(reference: Float, color: Int, measured: Int, budget: Int, probe: AreaProbe): Boolean {
        if (!confirmed || focus < 0 || !contested || limited || reference < 80f || budget < 1) return false
        if (time - inspectedAt !in 1L..75L || inspectedLock != generation || inspectedAt < 0) mismatches = 0
        inspectedAt = time
        inspectedLock = generation
        val error = abs(measured - reference)
        if (error <= reference * .024f) {
            mismatches = 0
            return false
        }
        mismatches++
        var remaining = budget
        var scanned = 0
        var winner = -1
        var alternatives = 0
        while (scanned++ < LIMIT) {
            val k = nextProbe
            nextProbe = (k + 1) % LIMIT
            val t = tracks[k]
            if (k == focus || !t.active || t.match < 0 || t.seen < 3 || t.strip) continue
            val b = bodies[t.match]
            if (b.merged || hasSeparateNeighbour(b)) continue
            val dr = (color ushr 16 and 255) - (b.tint ushr 16 and 255)
            val dg = (color ushr 8 and 255) - (b.tint ushr 8 and 255)
            val db = (color and 255) - (b.tint and 255)
            if (dr*dr + dg*dg + db*db > 400) continue
            val size = probe.area(b.x, b.y, b.tint)
            val fresh = t.checkedAt >= 0 && time - t.checkedAt in 1L..100L
            t.checkedAt = time
            if (size > 0 && abs(size - reference) < reference * .015f) {
                t.matches = if (fresh) t.matches + 1 else 1
                if (t.matches >= 2) winner = k
            } else t.matches = 0
            if (--remaining == 0) break
        }
        if (winner < 0 || mismatches < 3) return false
        for (k in tracks.indices) {
            val t = tracks[k]
            if (k != focus && t.active && t.matches > 0 && time - t.checkedAt in 0L..100L) alternatives++
        }
        if (alternatives != 1) return false
        val found = bodies[tracks[winner].match]
        focus = winner
        generation++
        x = found.x
        y = found.y
        tint = found.tint
        reliable = false
        stableAt = -1L
        mismatches = 0
        return true
    }

    private fun measureTrust(b: Body, t: Track): Boolean {
        // During overlap even the best assignment can be a plausible impostor.
        // Compare identity witnesses separately from the visual tracking score.
        val gap = time - stableAt
        val changed = stableLock != generation
        tint = b.tint
        for (j in 0 until count) {
            val other = bodies[j]
            if (other === b || other.strip || b.strip) continue
            val dr = (b.tint ushr 16 and 255) - (other.tint ushr 16 and 255)
            val dg = (b.tint ushr 8 and 255) - (other.tint ushr 8 and 255)
            val db = (b.tint and 255) - (other.tint and 255)
            if (dr * dr + dg * dg + db * db < 400) similarAt = time
        }
        val crowded = hasSeparateNeighbour(b)
        val suspect = t.seen > 1 && (b.area !in t.area * 0.58f..t.area * 1.42f ||
            abs(b.x - t.px) > 0.044f || abs(b.y - t.py) > 0.044f)
        if (limited || b.strip || b.merged || crowded || suspect) {
            stableAt = -1L
            if (suspect || crowded) uncertainUntil = time + 70L
            return false
        }
        if (changed || stableAt < 0L || gap !in 1L..65L) stableFrom = time
        stableAt = time
        stableLock = generation
        return t.seen >= 3 && time - stableFrom >= 32L && time >= uncertainUntil
    }

    /** Match each body at most once. Never substitute a predicted point for a visible one. */
    fun select(): Boolean {
        for (i in tracks.indices) {
            val t = tracks[i]
            if (!t.active) continue
            if (time - t.last > (if (i == focus) LOST_MS else 500L) || t.missed >= 98) {
                t.active = false
                if (focus == i) focus = -1
            } else t.predict(time)
        }
        // A blank followed by a wholly unrelated scene starts a fresh
        // acquisition. Keep a nearby occluded target's pre-blank velocity.
        if (empty && count > 0 && focus >= 0) {
            val t = tracks[focus]
            var near = false
            for (j in 0 until count) {
                val dx = bodies[j].x - t.px
                val dy = bodies[j].y - t.py
                if (dx * dx + dy * dy < 0.0225f && cost(t, bodies[j]).isFinite()) near = true
            }
            if (!near) {
                for (old in tracks) old.active = false
                focus = -1
            }
        }
        empty = count == 0
        var haveBody = false
        for (j in 0 until count) if (!bodies[j].strip) haveBody = true
        for (j in 0 until count) {
            val b = bodies[j]
            b.merged = (b.strip && haveBody) || mergedBody(b)
            for (i in tracks.indices) if (tracks[i].active) {
                costs[i * LIMIT + j] = cost(tracks[i], b)
            }
        }
        while (true) {
            var best = Float.POSITIVE_INFINITY
            var ti = -1
            var bi = -1
            for (i in tracks.indices) {
                val t = tracks[i]
                if (!t.active || t.match >= 0) continue
                for (j in 0 until count) {
                    val c = costs[i * LIMIT + j]
                    if (!bodies[j].assigned && c < best) {
                        best = c
                        ti = i
                        bi = j
                    }
                }
            }
            if (ti < 0) break
            tracks[ti].match = bi
            bodies[bi].assigned = true
        }
        for (t in tracks) if (t.active) {
            if (t.match >= 0) t.observe(bodies[t.match], time) else t.missed++
        }
        for (j in 0 until count) {
            val b = bodies[j]
            if (b.assigned || b.merged) continue
            var fragment = false
            for (t in tracks) {
                if (!t.active || t.strip != b.strip) continue
                val dx = b.x - t.xs[(t.seen - 1) % HISTORY]
                val dy = b.y - t.ys[(t.seen - 1) % HISTORY]
                if (dx * dx + dy * dy < 0.0049f) {
                    fragment = true
                    break
                }
            }
            if (fragment) continue
            if (focus >= 0 && !b.strip && tracks[focus].missed > 0 &&
                b.area < 0.5f * tracks[focus].area) continue
            val slot = tracks.indexOfFirst { !it.active }
            if (slot < 0) break
            tracks[slot].start(b, time)
            tracks[slot].match = j
        }
        reconnect()
        var chosen = if (focus < 0) -1 else tracks[focus].match
        if (chosen < 0) {
            var maxScore = 0f
            var pick = -1
            for (i in tracks.indices) {
                val t = tracks[i]
                if (!t.active || t.match < 0) continue
                val b = bodies[t.match]
                val score = b.area * (if (b.strip) 0.15f else 1f)
                if (score > maxScore) {
                    maxScore = score
                    pick = i
                }
            }
            if (pick < 0) return false
            // An established lock has a grace period even if another target is visible.
            if (focus >= 0 && tracks[focus].seen >= 3) return false
            focus = pick
            generation++
            chosen = tracks[pick].match
        }
        val b = bodies[chosen]
        x = b.x
        y = b.y
        reliable = measureTrust(b, tracks[focus])
        confirmed = true
        return true
    }
}
