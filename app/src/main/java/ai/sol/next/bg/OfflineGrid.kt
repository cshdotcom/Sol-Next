// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI
import kotlin.math.roundToInt
import ai.sol.next.bg.SkydiveVisualGrid.Kind
import ai.sol.next.bg.SkydiveVisualGrid.Target

/** A two-colour rectangular position in standard FEN orientation.
 * Rules, initial positions and legal moves are provided by the selected UCI engine.
 * No guessed move, promotion or compound gesture is sent to the display. */
internal data class GridPosition(val width: Int, val pieces: String, val first: Boolean) {
    val height = pieces.length / width
    val sides = pieces.map { if (it == '.') '.' else if (it.isUpperCase()) 'A' else 'B' }.joinToString("")
    data class Move(val code: String, val from: Int, val to: Int)

    fun move(code: String): Move? {
        val m = coordinate.matchEntire(code)?.groupValues ?: return null
        fun square(i: Int): Int? {
            val x = m[i].single() - 'a'
            val y = height - m[i+1].toInt()
            return if (x in 0 until width && y in 0 until height) y * width + x else null
        }
        val from = square(1) ?: return null
        val to = square(3) ?: return null
        if (sides[from] != (if (first) 'A' else 'B') || sides[to] == sides[from]) return null
        return Move(code, from, to)
    }

    fun after(m: Move): String = String(sides.toCharArray().also {
        it[m.to] = it[m.from]
        it[m.from] = '.'
    })

    // Never resolve an ambiguous observation by picking the first candidate.
    fun match(observed: String, legal: Set<String>): Move? =
        legal.mapNotNull(::move).singleOrNull { after(it) == observed }

    companion object {
        private val coordinate = Regex("([a-z])([1-9][0-9]?)([a-z])([1-9][0-9]?)")
        fun parse(fen: String): GridPosition? {
            if (fen.length !in 5..2048) return null
            val fields = fen.split(' ')
            if (fields.getOrNull(1) !in listOf("w","b")) return null
            val rows = fields.first().removeSuffix("[]").split('/')
            if (rows.size !in 3..24) return null
            val flat = StringBuilder()
            var width = 0
            for (row in rows) {
                val start = flat.length
                var i = 0
                while (i < row.length) {
                    val c = row[i++]
                    if (c in 'a'..'z' || c in 'A'..'Z') flat.append(c)
                    else {
                        if (c !in '1'..'9') return null
                        var n = c - '0'
                        if (i < row.length && row[i] in '0'..'9') n = n*10 + (row[i++] - '0')
                        if (n !in 1..26 || (i<row.length && row[i].isDigit())) return null
                        repeat(n) { flat.append('.') }
                    }
                    if (flat.length - start > 26) return null
                }
                if (start == 0) width = flat.length
                if (width < 3 || flat.length - start != width) return null
            }
            if (flat.length > 300 || flat.none(Char::isUpperCase) || flat.none(Char::isLowerCase)) return null
            return GridPosition(width, flat.toString(), fields[1]=="w")
        }
    }
}

internal class GridImage(val w: Int, val h: Int, val pixels: IntArray) {
    init { require(w in 64..16384 && h in 64..16384 && w*h == pixels.size && pixels.size <= 5_000_000) }
    fun tone(x: Int, y: Int): Int = toneAt(y*w+x)
    fun toneAt(index: Int): Int {
        val c = pixels[index]
        return ((c ushr 16 and 255)*3 + (c ushr 8 and 255)*6 + (c and 255))/10
    }
    fun ink(t: Target) = SkydiveVisualGrid.ink(t, w,h,pixels)
    fun targets() = SkydiveVisualGrid.detect(w,h,pixels)
}

/** Surface calibration from the actual visible controls. Retains the calibrated
 * lattice when rows or columns become empty. Every change still needs a unique
 * legal explanation, matching both sides and every vacated cell. */
internal class OfflineGrid private constructor(
    val w:Int, val h:Int, val cells:List<Target>, private val inkA:String, private val inkB:String,
) {
    private data class Reading(val sides: String, val raised: Int)
    private val radius = cells.first().radius
    private val stride = maxOf(1, radius / 12)
    private val upper = radius * 4 / 3 + 1
    // Precompute radial probes once per board. Each candidate is tested in
    // all quadrants. Straight edges, crossing rules and small destination dots
    // cannot supply the same circular edge at the calibrated scale.
    private val rings = Array(upper + stride + 1) { r -> IntArray(32) { i ->
        val angle = PI * i / 16
        (cos(angle) * r).roundToInt() + (sin(angle) * r).roundToInt() * w
    } }
    private lateinit var background: IntArray

    private fun edge(f: GridImage, mid: Int, r: Int): Int {
        val inner = rings[r - stride]
        val rim = rings[r]
        val outer = rings[r + stride]
        var support = 0
        var dark = 0
        var light = 0
        var strength = 0
        var sector = 0
        for (i in 0..31) {
            val a = f.toneAt(mid + inner[i])
            val b = f.toneAt(mid + rim[i])
            val c = f.toneAt(mid + outer[i])
            val contrast = maxOf(a, b, c) - minOf(a, b, c)
            if (contrast >= 24) {
                support++
                sector++
                strength += minOf(110, contrast)
                if (a - b >= 22 || b - c >= 22 || a - c >= 22) dark++
                if (b - a >= 22 || c - b >= 22 || c - a >= 22) light++
            }
            if (i % 8 == 7) {
                if (sector < 5) return 0
                sector = 0
            }
        }
        if (support < 26 || maxOf(dark, light) < 18) return 0
        return support * 180 + maxOf(dark, light) * 30 + strength
    }

    private fun disc(f: GridImage, cell: Target, expanded: Boolean): Target? {
        val step = maxOf(1, radius / 13)
        val reach = if (expanded) radius * 9 / 20 else maxOf(2, radius / 7)
        var best = 0
        var found: Target? = null
        for (dy in -reach..reach step step) for (dx in -reach..reach step step) {
            val x = cell.x + dx
            val y = cell.y + dy
            val offset = maxOf(abs(dx), abs(dy))
            val limit = minOf(upper, minOf(x, w - x - 1, y, h - y - 1) - stride)
            for (r in maxOf(5, radius - stride)..limit) {
                val score = edge(f, y*w+x, r) - offset * 22
                if (score <= best) continue
                best = score
                val raised = r * 100 > radius * 113 || (r > radius && offset * 4 > radius)
                found = cell.copy(x=x, y=y, radius=r, kind=if (raised) Kind.HIGHLIGHT else Kind.ICON)
            }
        }
        // A raised disc still overlaps its old centre. Its inner strokes can
        // form a smaller, weaker arc at the edge of the narrow search. In
        // that case compare all plausible centres before accepting the hit.
        if (!expanded && found != null && (found.radius < radius ||
                maxOf(abs(found.x - cell.x), abs(found.y - cell.y)) >= reach)) {
            return disc(f, cell, true)
        }
        return found
    }

    // Classify vacancies by the board colour seen between controls at fit
    // time. Missing shape evidence alone never means an empty cell.
    private fun backdrop(f: GridImage, cell: Target): Int {
        val points = rings[radius * 3 / 4]
        val mid = cell.y * w + cell.x
        val samples = IntArray(points.size)
        var rgb = 0
        for (shift in 0..16 step 8) {
            for (i in points.indices) samples[i] = f.pixels[mid + points[i]] ushr shift and 255
            samples.sort()
            rgb = rgb or (samples[points.size/2] shl shift)
        }
        return rgb
    }
    private fun near(a: Int, b: Int, tolerance: Int): Boolean {
        for (shift in 0..16 step 8) if (abs((a ushr shift and 255) - (b ushr shift and 255)) > tolerance) return false
        return true
    }
    private fun vacant(f: GridImage, cell: Target): Boolean {
        val color = backdrop(f, cell)
        if (background.none { near(color, it, 38) }) return false
        val mid = cell.y * w + cell.x
        var clear = 0
        for (r in intArrayOf(radius * 2 / 3, radius * 5 / 6, radius)) {
            for (p in rings[r]) if (near(f.pixels[mid + p], color, 44)) clear++
        }
        return clear >= 62
    }

    private fun observe(frame: GridImage, before: GridImage? = null): Reading? {
        if (frame.w != w || frame.h != h) return null
        val result = CharArray(cells.size) { '.' }
        var raised = -1
        for ((i, cell) in cells.withIndex()) {
            // Recheck every changed patch, including potential competing
            // highlights. The requested source must not bias recognition.
            val expanded = before != null && changed(before, frame, cell)
            var hit = disc(frame, cell, expanded)
            if (hit == null) {
                if (vacant(frame, cell)) continue
                if (expanded) return null
                hit = disc(frame, cell, true) ?: return null
            }
            if (hit.kind == Kind.HIGHLIGHT) {
                if (raised >= 0) return null
                raised = i
            } else if (maxOf(abs(hit.x - cell.x), abs(hit.y - cell.y)) * 5 > radius) return null
            result[i] = when (frame.ink(hit)) {
                inkA -> 'A'
                inkB -> 'B'
                else -> return null
            }
        }
        if (result.none { it != '.' }) return null
        return Reading(String(result), raised)
    }
    fun read(frame: GridImage): String? = observe(frame)?.sides

    /** Compact patch evidence, including the original and destination cells.
     * This is checked again in the final single-dispatch claim. */
    fun patch(f: GridImage, index:Int):IntArray {
        val t=cells[index]
        return IntArray(169) {
            f.tone(t.x+(it%13-6)*t.radius/6, t.y+(it/13-6)*t.radius/6)
        }
    }
    fun same(a:GridImage,b:GridImage,focus:Int=-1):Boolean {
        if (a.w!=w || b.w!=w || a.h!=h || b.h!=h) return false
        for ((i,t) in cells.withIndex()) {
            var changes=0
            val steps=if (i==focus) 6 else 3
            for (dy in -steps..steps) for (dx in -steps..steps) {
                val x=t.x+dx*t.radius/steps
                val y=t.y+dy*t.radius/steps
                if (abs(a.tone(x,y)-b.tone(x,y))>14 && ++changes>=3) return false
            }
        }
        return true
    }
    private fun changed(base: GridImage, live: GridImage, cell: Target): Boolean {
        var different = 0
        for (dy in -6..6) for (dx in -6..6) {
            val x = cell.x + dx * cell.radius / 6
            val y = cell.y + dy * cell.radius / 6
            if (abs(base.tone(x, y) - live.tone(x, y)) > 30 && ++different >= 16) return true
        }
        return false
    }

    fun selected(base: GridImage, live: GridImage, source: Int, expected: String):Boolean {
        if (base.w!=w || base.h!=h || live.w!=w || live.h!=h || source !in cells.indices) return false
        if (!changed(base, live, cells[source])) return false
        val initial = observe(base) ?: return false
        if (initial.sides != expected || initial.raised == source) return false
        val seen = observe(live, base) ?: return false
        return seen.raised == source && seen.sides == expected && expected[source] != '.'
    }

    companion object {
        fun fit(f:GridImage, start:GridPosition, firstSideInk:String, secondSideInk:String, flip:Boolean):OfflineGrid? {
            if (firstSideInk.isBlank() || secondSideInk.isBlank() || firstSideInk==secondSideInk) return null
            val detected=f.targets().filter { it.kind!=Kind.MARKER }
            if (detected.size < 9 || detected.any { it.kind!=Kind.ICON } ||
                detected.maxOf { it.row }+1!=start.height || detected.maxOf { it.column }+1!=start.width) return null
            val radius=detected.map { it.radius }.sorted()[detected.size/2]
            fun axis(horizontal:Boolean, count:Int):List<Int>? {
                val mid=detected.groupBy { if(horizontal) it.column else it.row }
                    .mapValues { (_,v) -> v.map { if(horizontal) it.x else it.y }.average() }
                val first=mid[0] ?: return null
                val pitch=((mid[count-1] ?: return null)-first)/(count-1)
                if (pitch<radius*1.85 || pitch>radius*5.0 || mid.any { (i,v)->abs(v-first-i*pitch)>radius*0.23 }) return null
                return List(count) { (first+it*pitch).roundToInt() }
            }
            val rows=axis(false,start.height)?:return null
            val cols=axis(true,start.width)?:return null
            if (rows.first()<=radius || cols.first()<=radius || rows.last()+radius>=f.h || cols.last()+radius>=f.w) return null
            val map=List(start.pieces.length) { i ->
                val k=if(flip) start.pieces.lastIndex-i else i
                val r=k/start.width
                val c=k%start.width
                Target(cols[c], rows[r], radius, r, c, Kind.ICON)
            }
            val grid = OfflineGrid(f.w, f.h, map, firstSideInk, secondSideInk)
            val occupied = detected.mapTo(mutableSetOf()) { it.row * start.width + it.column }
            val empty = map.filter { it.row * start.width + it.column !in occupied }
            if (empty.isEmpty()) return null
            grid.background = empty.map { grid.backdrop(f, it) }.distinct().toIntArray()
            return grid
        }
    }
}
