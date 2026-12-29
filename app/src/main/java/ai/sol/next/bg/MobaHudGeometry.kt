// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Estimate controls, never authorization. Only inspect the two lower HUD regions. */
internal object MobaHudGeometry {
    data class Point(val x: Float, val y: Float)
    data class Layout(val joystick: Point, val attack: Point, val skills: List<Point>)
    private data class Ring(val x: Int, val y: Int, val r: Int, val fit: Int)

    private const val EDGE = 112 // luminance scaled by four
    private const val N = 24
    // Visit cardinals and diagonals before the interleaved rays, for early rejection.
    private val vx = FloatArray(N) { cos((it % 8 * 3 + it / 8) * (2 * Math.PI / N)).toFloat() }
    private val vy = FloatArray(N) { sin((it % 8 * 3 + it / 8) * (2 * Math.PI / N)).toFloat() }
    private fun luma(c: Int) = (c ushr 16 and 255) + (c ushr 7 and 510) + (c and 255)

    private fun fit(p: IntArray, w: Int, cx: Int, cy: Int, r: Int, sign: Int): Int {
        var score = 0
        var misses = 0
        for (i in 0 until N) {
            val x = (cx + .5f + vx[i] * r).toInt()
            val y = (cy + .5f + vy[i] * r).toInt()
            val at = y * w + x
            val step = if (abs(vx[i]) >= abs(vy[i])) {
                if (vx[i] > 0) 1 else -1
            } else if (vy[i] > 0) w else -w
            // Consistent edge polarity around the full circle, with one pixel of
            // rasterisation tolerance. Weight exact matches to refine the centre.
            val exact = sign * (luma(p[at - step]) - luma(p[at + step]))
            if (exact >= EDGE) score += 3
            else {
                val mid = luma(p[at])
                if (sign * (luma(p[at - 2 * step]) - mid) >= EDGE ||
                    sign * (mid - luma(p[at + 2 * step])) >= EDGE) score++
                else if (++misses > 3 || (i < 4 && misses > 1)) return 0
            }
        }
        return if (score >= 39) score else 0
    }

    fun detect(argb: IntArray, width: Int, height: Int): Layout? {
        if (width !in 240..4096 || height !in 120 until width || argb.size != width * height) return null
        val unit = minOf(height, width * 5 / 8)
        val edges = IntArray(96)
        val rings = ArrayList<Ring>()
        fun scan(left: Boolean) {
            val lo = if (left) 2 else width / 2
            val hi = if (left) width * 2 / 5 else width - 3
            val minR = unit * (if (left) 9 else 5) / 100
            val maxR = unit * (if (left) 20 else 16) / 100
            for (y in height * (if (left) 56 else 43) / 100..height * 92 / 100) {
                val base = y * width
                var count = 0
                var previous = 0
                for (x in lo..hi) {
                    val e = luma(argb[base + x + 1]) - luma(argb[base + x - 1])
                    if (abs(e) >= EDGE) {
                        if (previous * e <= 0) {
                            if (count == edges.size) break
                            edges[count++] = if (e > 0) x else -x
                        } else if (abs(e) > abs(previous)) edges[count - 1] = if (e > 0) x else -x
                    }
                    previous = if (abs(e) >= EDGE) e else 0
                }
                if (count == edges.size) continue // high-frequency texture
                for (a in 0 until count) for (b in a + 1 until count) {
                    val r = (abs(edges[b]) - abs(edges[a]) + 1) / 2
                    if (r > maxR) break
                    if (r < minR || edges[a] * edges[b] >= 0) continue
                    val cx = (abs(edges[b]) + abs(edges[a])) / 2
                    if (cx < r + 2 || cx + r + 2 >= width || y < r + 2 || y + r + 2 >= height) continue
                    if (left && cx > width * .27f || !left && cx < width * .57f) continue
                    val fit = fit(argb, width, cx, y, r, if (edges[a] > 0) 1 else -1)
                    if (fit == 0) continue
                    val index = rings.indexOfFirst { abs(cx - it.x) < minR && abs(y - it.y) < minR }
                    if (index < 0) rings.add(Ring(cx, y, r, fit))
                    else if (fit > rings[index].fit) rings[index] = Ring(cx, y, r, fit)
                }
            }
        }
        scan(true)
        val joy = rings.maxByOrNull { it.r } ?: return null
        rings.clear()
        scan(false)
        fun Ring.point() = Point(x * 999f / (width - 1), y * 999f / (height - 1))
        for (attack in rings.sortedByDescending { it.r }) {
            if (attack.x < width * .76f || attack.y < height * .64f ||
                attack.r < unit * .079f || joy.r.toFloat() !in attack.r * .84f..attack.r * 1.95f) continue
            val skills = rings.filter {
                val dx = it.x - attack.x
                val dy = it.y - attack.y
                val sum = it.r + attack.r
                val d2 = dx * dx + dy * dy
                it.r.toFloat() in attack.r * .48f..attack.r * .87f && dx <= attack.r * .55f && dy <= attack.r * .85f &&
                    d2 >= sum * sum * .91f && d2 <= sum * sum * 4.6f
            }.sortedBy { it.x }
            if (skills.size !in 2..4 || skills.none { it.x < attack.x - attack.r } ||
                skills.none { it.y < attack.y - attack.r } ||
                skills.last().x - skills.first().x < attack.r * .55f ||
                skills.maxOf { it.y } - skills.minOf { it.y } < attack.r * .65f) continue
            return Layout(joy.point(), attack.point(), skills.map { it.point() })
        }
        return null
    }
}
