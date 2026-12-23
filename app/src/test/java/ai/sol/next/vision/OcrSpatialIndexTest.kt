package ai.sol.next.vision

import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class OcrSpatialIndexTest {
    private fun box(text: String, x: Int, y: Int, w: Int = 3, h: Int = 3) =
        OcrBox(text, x, y, x - w, y - h, x + w, y + h)

    private val filler = List(128) { box("item$it", 8 + it % 16 * 62, 610 + it / 16 * 40) }

    private fun compare(a: List<OcrBox>, b: List<OcrBox>): List<OcrBox> {
        val expected = linear(a, b)
        val actual = SolVisionEngine.fuseOcrBoxes(a, b)
        assertEquals(expected.size, actual.size)
        expected.indices.forEach { assertSame(expected[it], actual[it]) }
        return actual
    }

    @Test fun firstMatchReindexesReplacementAndKeepsAdjacentLabels() {
        val a = listOf(box("a", 63, 31), box("a", 81, 45)) + filler
        val b = listOf(
            box("Alfa", 81, 45), box("AlfaBravo", 99, 59),
            box("AlfaBravo", 118, 59), box("AlfaBravo", 99, 74),
            box("alfaBRAVO", 118, 59), box(" ", 45, 79),
        ) + filler
        assertNotNull(OcrSpatialIndex.create(a, b))
        val actual = compare(a, b)
        assertSame(b[1], actual[0])
        assertSame(a[1], actual[1])
        assertEquals(b.slice(2..3), actual.takeLast(2))
    }

    @Test fun halfIoUWithRoundedCenterAtGridBoundaryAndCornerPoints() {
        val a = listOf(
            OcrBox("a", 63, 31, 0, 0, 128, 62),
            box("边", 0, 0, 0, 0), box("角", 999, 999, 0, 0),
        ) + filler
        val b = listOf(
            OcrBox("长标题", 96, 31, 64, 0, 128, 62),
            box("边缘", 18, 14), box("右下角", 981, 985),
        ) + filler
        assertNotNull(OcrSpatialIndex.create(a, b))
        assertEquals(b.take(3), compare(a, b).take(3))
    }

    @Test fun tinyAndMalformedInputsUseTheOriginalScan() {
        val small = filler.take(4)
        assertNull(OcrSpatialIndex.create(small, small))
        compare(small, small)
        assertNull(OcrSpatialIndex.create(filler, filler.take(31)))
        assertNotNull(OcrSpatialIndex.create(filler, filler.take(32)))
        assertNull(OcrSpatialIndex.create(filler + filler, small))
        assertSame(small, SolVisionEngine.fuseOcrBoxes(small, emptyList()))
        assertSame(small, SolVisionEngine.fuseOcrBoxes(emptyList(), small))
        for (bad in listOf(
            box("a", 0, 0), box("b", 999, 999), box("c", 45, 12).copy(xNorm = 43),
            box("d", 88, 64).copy(bottomNorm = 0), box("e", Int.MIN_VALUE, 55),
        )) {
            assertNull(OcrSpatialIndex.create(filler + bad, filler))
            assertNull(OcrSpatialIndex.create(filler, filler + bad))
            compare(filler + bad, listOf(bad) + filler)
        }
    }

    @Test fun seededMultiPassMatchesLinearByIdentityAndOrder() {
        val texts = listOf(" ", "A", " a ", "Aa", "B", "停止", "停止中", "画面", "닫기", "1")
        repeat(128) { seed ->
            val r = Random(seed)
            fun candidate(): OcrBox {
                val w = r.nextInt(0, if (seed % 7 == 0) 450 else 95)
                val h = r.nextInt(0, if (seed % 7 == 0) 390 else 22)
                return box(texts.random(r), r.nextInt(w, 1000 - w), r.nextInt(h, 1000 - h), w, h)
            }
            val a = List(r.nextInt(1, 266)) { candidate() }
            val b = List(r.nextInt(160, 350)) {
                when (r.nextInt(3)) {
                    0 -> candidate()
                    1 -> a.random(r).copy(text = texts.random(r))
                    else -> a.random(r).let { prev ->
                        val x = (prev.xNorm + r.nextInt(-20, 21)).coerceIn(3, 996)
                        val y = (prev.yNorm + r.nextInt(-16, 17)).coerceIn(3, 996)
                        box(prev.text + texts.random(r), x, y)
                    }
                }
            }
            assertNotNull(OcrSpatialIndex.create(a, b))
            compare(a, b)
        }
    }

    // Frozen pre-index implementation, independent of the production predicate.
    private fun linear(primary: List<OcrBox>, secondary: List<OcrBox>): List<OcrBox> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val merged = ArrayList<OcrBox>(primary.size + secondary.size)
        merged.addAll(primary)

        fun textQuality(t: String): Int {
            val clean = t.trim()
            val cjk = clean.count { it.code in 0x4E00..0x9FFF }
            val alnum = clean.count { it.isLetterOrDigit() }
            return cjk * 3 + alnum * 2 + clean.length
        }

        fun boxIoU(a: OcrBox, b: OcrBox): Float {
            val ix1 = max(a.leftNorm, b.leftNorm)
            val iy1 = max(a.topNorm, b.topNorm)
            val ix2 = min(a.rightNorm, b.rightNorm)
            val iy2 = min(a.bottomNorm, b.bottomNorm)
            val iw = (ix2 - ix1).coerceAtLeast(0)
            val ih = (iy2 - iy1).coerceAtLeast(0)
            val inter = iw * ih
            if (inter <= 0) return 0f
            val areaA = (a.rightNorm - a.leftNorm).coerceAtLeast(1) * (a.bottomNorm - a.topNorm).coerceAtLeast(1)
            val areaB = (b.rightNorm - b.leftNorm).coerceAtLeast(1) * (b.bottomNorm - b.topNorm).coerceAtLeast(1)
            return inter.toFloat() / (areaA + areaB - inter).coerceAtLeast(1).toFloat()
        }

        for (cand in secondary) {
            val ct = cand.text.trim()
            if (ct.isEmpty()) continue
            var dupIdx = -1
            for (i in merged.indices) {
                val ex = merged[i]
                val iou = boxIoU(ex, cand)
                val closeSame = kotlin.math.abs(ex.xNorm - cand.xNorm) <= 18 &&
                    kotlin.math.abs(ex.yNorm - cand.yNorm) <= 14 &&
                    (ex.text.equals(ct, ignoreCase = true) ||
                        ex.text.contains(ct, ignoreCase = true) ||
                        ct.contains(ex.text, ignoreCase = true))
                if (iou >= 0.50f || closeSame) {
                    dupIdx = i
                    break
                }
            }
            if (dupIdx < 0) {
                merged += cand
            } else {
                val ex = merged[dupIdx]
                if (textQuality(ct) > textQuality(ex.text) + 2) {
                    merged[dupIdx] = cand
                }
            }
        }
        return merged
    }
}
