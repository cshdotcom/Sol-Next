/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class SolUniversalVisualCoreTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun fillRect(px: IntArray, w: Int, h: Int, x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        val sx = x1.coerceIn(0, w - 1)
        val ex = x2.coerceIn(0, w - 1)
        val sy = y1.coerceIn(0, h - 1)
        val ey = y2.coerceIn(0, h - 1)
        for (y in sy..ey) {
            val row = y * w
            for (x in sx..ex) px[row + x] = color
        }
    }

    private fun drawDiscWithStroke(
        px: IntArray,
        w: Int,
        h: Int,
        cx: Int,
        cy: Int,
        r: Int,
        discColor: Int,
        ringColor: Int,
        inkColor: Int,
    ) {
        val r2 = r * r
        val inner2 = (r - 2) * (r - 2)
        for (dy in -r..r) {
            val y = cy + dy
            if (y !in 0 until h) continue
            val row = y * w
            for (dx in -r..r) {
                val x = cx + dx
                if (x !in 0 until w) continue
                val d2 = dx * dx + dy * dy
                if (d2 <= r2) {
                    px[row + x] = if (d2 >= inner2) ringColor else discColor
                }
            }
        }
        // Synthetic glyph strokes inside core
        fillRect(px, w, h, cx - r / 3, cy - 2, cx + r / 3, cy + 1, inkColor)
        fillRect(px, w, h, cx - 2, cy - r / 3, cx + 1, cy + r / 3, inkColor)
    }

    @Test
    fun detects9x10LinedBoardWithCenterGapAnd32Pieces() {
        val w = 360
        val h = 720
        val px = IntArray(w * h) { rgb(30, 34, 42) }
        val boardBg = rgb(222, 184, 130)
        val lineCol = rgb(48, 32, 18)
        fillRect(px, w, h, 20, 140, 340, 560, boardBg)

        val x0 = 40f
        val dx = 35f
        val y0 = 175f
        val dy = 38f
        // Draw 9 vertical lines (with middle river gap between row 4 and 5 for cols 1..7)
        for (c in 0 until 9) {
            val x = (x0 + c * dx).roundToInt()
            for (y in y0.roundToInt()..(y0 + 9 * dy).roundToInt()) {
                val inGap = c in 1..7 && y > (y0 + 4 * dy).roundToInt() && y < (y0 + 5 * dy).roundToInt()
                if (!inGap) {
                    px[y * w + x] = lineCol
                    px[y * w + (x + 1).coerceAtMost(w - 1)] = lineCol
                }
            }
        }
        // Draw 10 horizontal lines
        for (r in 0 until 10) {
            val y = (y0 + r * dy).roundToInt()
            for (x in x0.roundToInt()..(x0 + 8 * dx).roundToInt()) {
                px[y * w + x] = lineCol
                px[(y + 1).coerceAtMost(h - 1) * w + x] = lineCol
            }
        }
        // Place 18 top dark-ink tokens + 14 bottom red-ink tokens
        val discCol = rgb(248, 236, 210)
        val ringCol = rgb(135, 92, 48)
        val blackInk = rgb(25, 25, 25)
        val redInk = rgb(205, 28, 28)
        for (c in 0 until 9) {
            drawDiscWithStroke(px, w, h, (x0 + c * dx).roundToInt(), y0.roundToInt(), 13, discCol, ringCol, blackInk)
            drawDiscWithStroke(px, w, h, (x0 + c * dx).roundToInt(), (y0 + 9 * dy).roundToInt(), 13, discCol, ringCol, redInk)
        }
        for (c in listOf(0, 2, 4, 6, 8)) {
            drawDiscWithStroke(px, w, h, (x0 + c * dx).roundToInt(), (y0 + 3 * dy).roundToInt(), 13, discCol, ringCol, blackInk)
            drawDiscWithStroke(px, w, h, (x0 + c * dx).roundToInt(), (y0 + 6 * dy).roundToInt(), 13, discCol, ringCol, redInk)
        }

        val report = SolUniversalVisualCore.extractRawVisualScene(px, w, h)
        assertNotNull("Expected 9x10 lined lattice to be discovered", report.lattice)
        val lat = report.lattice!!
        assertEquals(9, lat.cols)
        assertEquals(10, lat.rows)
        assertTrue("Expected at least 24 tokens detected, got ${report.tokens.size}", report.tokens.size >= 24)
        assertTrue("Expected red-ink tokens detected", report.tokens.any { it.hasRedInk })
        val prompt = report.formatForTextModel(maxChars = 2_100)
        assertTrue(prompt.contains("【端侧通用视觉场景图"))
        assertTrue(prompt.length <= 2_100)
    }

    @Test
    fun detects8x8DarkGridAndRespectsFlatUiZeroFalsePositive() {
        // 1. Flat UI screen (no grid, no tokens) -> must produce empty report / no false lattice!
        val flatW = 360
        val flatH = 640
        val flatPx = IntArray(flatW * flatH) { rgb(246, 248, 252) }
        fillRect(flatPx, flatW, flatH, 0, 0, flatW - 1, 72, rgb(255, 255, 255))
        fillRect(flatPx, flatW, flatH, 24, 100, flatW - 25, 190, rgb(235, 240, 250))
        val flatReport = SolUniversalVisualCore.extractRawVisualScene(flatPx, flatW, flatH)
        assertNull("Flat native UI must NOT trigger a false-positive visual lattice", flatReport.lattice)

        // 2. 8x8 lined dark-theme grid -> must detect lattice cleanly!
        val w = 400
        val h = 640
        val px = IntArray(w * h) { rgb(18, 22, 30) }
        val gridLine = rgb(165, 185, 210)
        val x0 = 40f
        val dx = 44f
        val y0 = 120f
        val dy = 44f
        for (c in 0 until 8) {
            val x = (x0 + c * dx).roundToInt()
            for (y in y0.roundToInt()..(y0 + 7 * dy).roundToInt()) {
                px[y * w + x] = gridLine
            }
        }
        for (r in 0 until 8) {
            val y = (y0 + r * dy).roundToInt()
            for (x in x0.roundToInt()..(x0 + 7 * dx).roundToInt()) {
                px[y * w + x] = gridLine
            }
        }
        val darkReport = SolUniversalVisualCore.extractRawVisualScene(px, w, h)
        assertNotNull("Expected 8x8 dark-mode lined lattice to be discovered", darkReport.lattice)
        assertFalse(darkReport.isEmpty)
        assertEquals(8, darkReport.lattice!!.cols)
        assertEquals(8, darkReport.lattice!!.rows)
    }

    @Test
    fun colorClassificationLabelsCoreUiPaletteAccurately() {
        assertEquals("绿", SolUniversalVisualCore.classifyColorZh(24, 185, 92))
        assertEquals("红", SolUniversalVisualCore.classifyColorZh(225, 42, 42))
        assertEquals("蓝", SolUniversalVisualCore.classifyColorZh(36, 118, 240))
        assertEquals("浅灰", SolUniversalVisualCore.classifyColorZh(168, 170, 172))
        assertEquals("灰", SolUniversalVisualCore.classifyColorZh(115, 117, 120))
    }
}
