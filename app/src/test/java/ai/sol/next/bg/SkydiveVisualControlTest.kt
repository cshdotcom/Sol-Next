// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.SkydiveVisualControl.Box
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

class SkydiveVisualControlTest {
    private val caption = Box(90, 74, 232, 86)

    private fun locate(scale: Int = 1, pixel: (Int, Int) -> Int): Box? =
        SkydiveVisualControl.beside(320 * scale, 160 * scale,
            Box(90 * scale, 74 * scale, 232 * scale, 86 * scale)
        ) { x, y ->
            check(x in 0 until 320 * scale && y in 0 until 160 * scale)
            pixel(x / scale, y / scale)
        }

    private fun assertCentered(box: Box?, x: Int, y: Int, tolerance: Int = 1) {
        val b = requireNotNull(box)
        assertTrue(abs((b.left + b.right) / 2 - x) <= tolerance)
        assertTrue(abs((b.top + b.bottom) / 2 - y) <= tolerance)
    }

    @Test fun leftAndRightFilledOrOutlinedAtDifferentScales() {
        for (scale in listOf(1, 2, 4, 8)) {
            val left = locate(scale) { x, y ->
                val d = (x * 13 + y * 3) % 7
                d + if (x in 64..83 && y in 73..92) 100 else 131
            }
            assertCentered(left, 74 * scale, 83 * scale, scale)
            val right = locate(scale) { x, y ->
                val edge = max(abs(x - 248), abs(y - 80))
                if (edge in 8..10) 180 else 42
            }
            assertCentered(right, 248 * scale, 80 * scale, scale)
        }
    }

    @Test fun doesNotInventAControlOrResolveAmbiguousRows() {
        assertNull(locate { _, _ -> 128 })
        assertNull(locate { x, _ -> if (x % 4 == 0) 210 else 140 })
        assertNull(locate { x, y -> if (x in 60..85 && y in 74..84) 210 else 140 })
        assertNull(locate { x, y -> if (x in 64..83 && y in 73..92) 130 else 140 })
        assertNull(locate { x, y -> if ((x in 64..83 || x in 238..257) && y in 73..92) 210 else 140 })
        for (radius in 5..10) {
            assertNull(locate { x, y ->
                val dx = x - 78
                val dy = y - 80
                if (dx * dx + dy * dy <= radius * radius) 210 else 140
            })
        }
    }

    @Test fun noTargetIfOutsideTheImageOrTooFarFromCaption() {
        for (bad in listOf(caption.copy(top = -1), caption.copy(right = 325),
            caption.copy(bottom = 74), caption.copy(left = 235))) {
            assertNull(SkydiveVisualControl.beside(320,160,bad) { _, _ -> error("invalid read") })
        }
        assertNull(locate { x, y -> if (x in 43..62 && y in 68..87) 210 else 140 })
        assertNull(locate { x, y -> if (x in 64..83 && y in 44..63) 210 else 140 })
    }

    private fun line(id: Int, left: Int, top: Int, right: Int, bottom: Int): UiItem {
        fun x(v: Int) = (v * 999 + 159) / 319
        fun y(v: Int) = (v * 999 + 79) / 159
        return UiItem(id, "ocr", "line$id", "", "", "OCR", left, top, right, bottom,
            x((left + right) / 2), y((top + bottom) / 2), x(left), y(top), x(right - 1), y(bottom - 1),
            clickable = false, editable = false, checkable = false, checked = false, scrollable = false,
            focused = false, isPassword = false, isWebView = false)
    }

    @Test fun wrappedCaptionHasOneVerifiedControlAndBothLinesMustStayCurrent() {
        val upper = line(1, 90, 70, 232, 79)
        val lower = line(2, 91, 81, 231, 90)
        for (left in listOf(68, 236)) {
            val luma = { x: Int, y: Int ->
                val local = (x * 13 + y * 5) % 5
                local + if (x in left until left + 18 && y in 71..88) 98 else 128
            }
            for (items in listOf(listOf(upper, lower), listOf(lower, upper))) {
                val targets = SkydiveCanvasTargets.attach(items, "s1", 320, 160, 640, 320, luma)
                val target = targets.single { it.visual != null }
                assertEquals("line1 line2", target.label)
                assertTrue(upper in targets && lower in targets)
                assertFalse(target.checked || target.checkable)
                assertTrue(abs((target.leftPx + target.rightPx) / 2 - 2 * (left + 9)) <= 2)
                val proof = requireNotNull(target.visual)
                assertTrue(proof.current("s1", 320, 160, luma))
                for (row in listOf(70..78, 81..89)) {
                    assertFalse(proof.current("s1", 320, 160) { x, y ->
                        if (x in 100..200 && y in row) 30 else luma(x, y)
                    })
                }
                assertFalse(proof.current("s1", 320, 160) { x, y ->
                    if (x == left + 9 && y == 80) 240 else luma(x, y)
                })
            }
        }
    }

    @Test fun unrelatedCaptionsAndAmbiguousCandidatesStayPassive() {
        val top = line(1, 90, 70, 232, 79)
        val next = line(2, 90, 81, 232, 90)
        val square = { x: Int, y: Int -> if (x in 68..85 && y in 71..88) 95 else 145 }
        val opposite = line(3, 8, 81, 64, 90)
        val fragment = line(4, 90, 81, 108, 90)
        for (line in listOf(top, next, opposite, fragment)) {
            assertEquals(1, SkydiveCanvasTargets.attach(listOf(line), "s", 320, 160, 320, 160, square)
                .count { it.visual != null })
        }
        for (items in listOf(listOf(top, opposite), listOf(top, fragment), listOf(top, next, opposite),
            listOf(top, next, next.copy(id = 5)))) {
            assertTrue(SkydiveCanvasTargets.attach(items, "s", 320, 160, 320, 160, square)
                .none { it.visual != null })
        }
        assertTrue(SkydiveCanvasTargets.attach(listOf(top, next), "s", 320, 160, 320, 160) { x, y ->
            if (x in 236..253 && y in 71..88) 200 else square(x, y)
        }.none { it.visual != null })
    }

    @Test fun onlyVerifiedCornerMotionMayChangeBetweenFrames() {
        val rows = listOf(line(1, 90, 70, 232, 79), line(2, 90, 81, 232, 90))
        fun frame(start: Int, shade: Int = 230) = { x: Int, y: Int ->
            when {
                x in start..88 && y in 83..95 -> shade
                x in 68..85 && y in 71..88 -> 63
                else -> 158
            }
        }
        val image = frame(80)
        val target = SkydiveCanvasTargets.attach(rows, "s", 320, 160, 320, 160, image)
            .single { it.visual != null }
        val proof = requireNotNull(target.visual)
        assertTrue(proof.current("s", 320, 160, frame(81)))
        assertFalse(proof.current("s", 320, 160, frame(80, 158)))
        assertFalse(proof.current("s", 320, 160) { x, y ->
            if (x in 75..77 && y in 78..80) 240 else image(x, y)
        })
        assertFalse(proof.current("s", 320, 160) { x, y ->
            if (x == 84 && y == 81) 220 else image(x, y)
        })
        // A cut-out, a second occlusion or a bright spot confined to the
        // interior does not explain two interrupted edges.
        for ((index, invalid) in listOf(frame(80, 158),
            { x: Int, y: Int -> if (x in 64..73 && y in 65..76) 230 else image(x, y) },
            { x: Int, y: Int -> if (x >= 86 || y >= 89) 158 else image(x, y) }).withIndex()) {
            assertTrue("Invalid case $index", SkydiveCanvasTargets.attach(rows, "s", 320, 160, 320, 160, invalid)
                .none { it.visual != null })
        }
    }

    @Test fun tickIsAdvisoryAndNeedsBothStrokes() {
        for (size in listOf(20, 40, 60)) {
            val box = Box(0, 0, size, size)
            for (ink in listOf(0xFFFFFF, 0x29C84C)) {
                val read = { x: Int, y: Int ->
                    val u = x * 20 / size
                    val v = y * 20 / size
                    val mid = if (u < 8) 7 + u else 23 - u
                    if (u in 3..16 && abs(v - mid) <= 1) ink else 0x604B39
                }
                assertTrue(SkydiveVisualControl.hasCheckMark(box, read))
                assertFalse(SkydiveVisualControl.hasCheckMark(box.copy(coveredCorner = 3)) { _, _ ->
                    error("covered square")
                })
            }
        }
    }

    @Test fun solidCrossOrBrokenStrokeDoesNotImplyCheck() {
        val box = Box(0, 0, 20, 20)
        assertFalse(SkydiveVisualControl.hasCheckMark(box) { _, _ -> 0x32CC40 })
        assertFalse(SkydiveVisualControl.hasCheckMark(box) { x, y ->
            if (abs(x - y) <= 1 || abs(x + y - 19) <= 1) 0xFFFFFF else 0
        })
        assertFalse(SkydiveVisualControl.hasCheckMark(box) { x, y ->
            if (x !in 8..10 && abs(y - (if (x < 8) 7 + x else 23 - x)) <= 1) 0xFFFFFF else 0
        })
    }
}
