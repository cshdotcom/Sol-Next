package ai.sol.next.vision

import kotlin.math.abs

/** Per-fusion bucket lists. Entries refer to stable output offsets even after a replacement. */
internal class OcrSpatialIndex private constructor(capacity: Int) {
    private val heads = IntArray(16 * 32) { -1 }
    private val next = IntArray(capacity)
    private val previous = IntArray(capacity)

    private fun cell(box: OcrBox) = (box.yNorm shr 5) * 16 + (box.xNorm shr 6)

    fun add(index: Int, box: OcrBox) {
        val key = cell(box)
        val head = heads[key]
        previous[index] = -1
        next[index] = head
        if (head >= 0) previous[head] = index
        heads[key] = index
    }

    fun replace(index: Int, old: OcrBox, updated: OcrBox) {
        val key = cell(old)
        if (key == cell(updated)) return
        val before = previous[index]
        val after = next[index]
        if (before < 0) heads[key] = after else next[before] = after
        if (after >= 0) previous[after] = before
        add(index, updated)
    }

    inline fun firstMatch(box: OcrBox, matches: (Int) -> Boolean): Int {
        // IoU >= 1/2 covers at least half of the existing box along each axis. Its
        // midpoint must therefore lie in the query rectangle (allow rounding by one).
        // Include the independent near-text window even for disjoint rectangles.
        // 16 columns of 64 and 32 rows of 32 also cover the largest halo (999 + 18).
        val x0 = minOf(box.leftNorm - 1, box.xNorm - 18).coerceAtLeast(0) shr 6
        val x1 = maxOf(box.rightNorm + 1, box.xNorm + 18) shr 6
        val y0 = minOf(box.topNorm - 1, box.yNorm - 14).coerceAtLeast(0) shr 5
        val y1 = maxOf(box.bottomNorm + 1, box.yNorm + 14) shr 5
        var best = Int.MAX_VALUE
        for (y in y0..y1) for (x in x0..x1) {
            var i = heads[y * 16 + x]
            while (i >= 0) {
                if (i < best && matches(i)) {
                    if (i == 0) return 0
                    best = i
                }
                i = next[i]
            }
        }
        return if (best == Int.MAX_VALUE) -1 else best
    }

    companion object {
        private fun valid(b: OcrBox): Boolean =
            b.leftNorm in 0..999 && b.rightNorm in b.leftNorm..999 &&
                b.topNorm in 0..999 && b.bottomNorm in b.topNorm..999 &&
                b.xNorm in b.leftNorm..b.rightNorm && b.yNorm in b.topNorm..b.bottomNorm &&
                abs(b.xNorm * 2 - b.leftNorm - b.rightNorm) <= 2 &&
                abs(b.yNorm * 2 - b.topNorm - b.bottomNorm) <= 2

        fun create(primary: List<OcrBox>, secondary: List<OcrBox>): OcrSpatialIndex? {
            val size = primary.size + secondary.size
            // Bound scratch space and avoid building a grid for a handful of queries.
            if (size !in 160..32768 || secondary.size < 24 ||
                !primary.all(::valid) || !secondary.all(::valid)) return null
            val grid = OcrSpatialIndex(size)
            primary.forEachIndexed { i, box -> grid.add(i, box) }
            return grid
        }
    }
}
