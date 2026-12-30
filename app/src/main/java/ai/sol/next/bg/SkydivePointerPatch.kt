// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs

/** A short-lived visual veto for move -> click on the same virtual display.
 * This can reject a click, never authorize it or move its coordinates. */
internal class SkydivePointerPatch private constructor(
    val frame: Long,
    val point: Point,
    private val cells: IntArray,
) {
    data class Point(
        val nx: Int, val ny: Int, val width: Int, val height: Int, val rotation: Int,
        val x: Int, val y: Int, val left: Int, val top: Int,
    )

    fun changed(other: SkydivePointerPatch?): Boolean {
        if (other == null || point != other.point || frame > other.frame) return true
        if (frame == other.frame) return false
        var hits = 0
        var central = 0
        var rows = 0
        var columns = 0
        val cx = (point.x - point.left) / CELL
        val cy = (point.y - point.top) / CELL
        for (i in cells.indices) {
            val a = cells[i]
            val b = other.cells[i]
            val brightness = abs((a and 255) - (b and 255))
            val texture = abs(((a ushr 8) and 511) - ((b ushr 8) and 511)) +
                abs((a ushr 17) - (b ushr 17))
            if (brightness < 42 && texture < 72) continue
            val row = i / COUNT
            val col = i % COUNT
            if (abs(row - cy) <= 3 && abs(col - cx) <= 3) central++
            rows = rows or (1 shl row)
            columns = columns or (1 shl col)
            hits++
        }
        // A narrow caret or animation confined to an outer corner is insufficient.
        return hits >= 12 && central >= 4 && Integer.bitCount(rows) >= 3 && Integer.bitCount(columns) >= 3
    }

    companion object {
        const val SIDE = 48
        private const val CELL = 4
        private const val COUNT = SIDE / CELL

        /** width and height exclude padded columns. Use the same rotation as the renderer. */
        fun locate(nx: Int, ny: Int, width: Int, height: Int, rotation: Int): Point? {
            if (nx !in 0..999 || ny !in 0..999 || width < SIDE || height < SIDE || rotation !in 0..3) return null
            val u = when (rotation) { 1 -> 999 - ny; 2 -> 999 - nx; 3 -> ny; else -> nx }
            val v = when (rotation) { 1 -> nx; 2 -> 999 - ny; 3 -> 999 - nx; else -> ny }
            val x = (u * (width - 1) + 499) / 999
            val y = (v * (height - 1) + 499) / 999
            return Point(nx, ny, width, height, rotation, x, y,
                (x - SIDE / 2).coerceIn(0, width - SIDE), (y - SIDE / 2).coerceIn(0, height - SIDE))
        }

        /** Mean and signed horizontal / vertical contrast preserve text changes at equal mean. */
        fun sample(point: Point, frame: Long, pixels: IntArray): SkydivePointerPatch {
            val cells = IntArray(COUNT * COUNT)
            for (i in cells.indices) {
                val start = (i / COUNT * SIDE + i % COUNT) * CELL
                var sum = 0
                var horizontal = 0
                var vertical = 0
                for (y in 0 until CELL) for (x in 0 until CELL) {
                    val color = pixels[start + y * SIDE + x]
                    val luma = (3 * ((color ushr 16) and 255) + 6 * ((color ushr 8) and 255) + (color and 255)) / 10
                    sum += luma
                    horizontal += if (x < CELL / 2) -luma else luma
                    vertical += if (y < CELL / 2) -luma else luma
                }
                cells[i] = (sum / 16) or ((horizontal / 8 + 255) shl 8) or ((vertical / 8 + 255) shl 17)
            }
            return SkydivePointerPatch(frame, point, cells)
        }
    }
}
