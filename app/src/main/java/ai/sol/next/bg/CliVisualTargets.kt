// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVisualControl.Box
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import kotlin.math.roundToInt

/** Keep instructions readable without offering their midpoint or constituent words as buttons. */
internal object CliVisualTargets {
    private fun UiBounds.intersects(b: UiBounds) =
        left < b.right && right > b.left && top < b.bottom && bottom > b.top

    private fun UiBounds.fragmentOf(line: UiBounds): Boolean {
        val x = minOf(right, line.right) - maxOf(left, line.left)
        val y = minOf(bottom, line.bottom) - maxOf(top, line.top)
        return x > 0 && y > 0 && x * 4 >= width * 3 && y * 2 >= minOf(height, line.height)
    }

    // The CLI compares the entire UiElement on a second, independent capture.
    // An unchanged outline alone cannot tell whether its interior changed.
    private fun fingerprint(box: Box, luma: (Int, Int) -> Int): String {
        var hash = 1L
        val step = maxOf(1, (box.right - box.left) / 32)
        for (y in box.top until box.bottom step step) for (x in box.left until box.right step step) {
            hash = hash * 257 + luma(x, y)
        }
        return "visual-" + hash.toString(16)
    }

    fun refine(
        items: List<UiElement>, width: Int, height: Int,
        argb: ((Int, Int) -> Int)? = null, luma: (Int, Int) -> Int,
    ): List<UiElement> {
        val captions = items.filter {
            it.fromOcr && (it.role == "ocr" || it.role == "game_ocr") && it.bounds.isValid &&
                it.label.isNotBlank() && !SkydiveFeedback.ocrTapCandidate(
                    it.label.trimStart { c -> c.isWhitespace() || c in "|｜丨" })
        }
        if (captions.isEmpty()) return items
        val lines = captions.filter { c ->
            captions.none { other -> other.bounds.width > c.bounds.width && c.bounds.fragmentOf(other.bounds) }
        }
        val result = items.mapNotNull { item ->
            when {
                !item.fromOcr -> item
                item in lines -> item.copy(enabled = false, clickable = false)
                lines.any { item.bounds.fragmentOf(it.bounds) ||
                    item.role == "icon_btn" && item.bounds.intersects(it.bounds) } -> null
                else -> item
            }
        }
        if (width !in 64..32768 || height !in 64..32768 || lines.size > 6) return result
        fun pixel(n: Int, span: Int) = (n * (span - 1) / 999.0).roundToInt()
        fun norm(p: Int, span: Int) = (999.0 * p / (span - 1)).roundToInt()
        var id = items.maxOf { it.id }
        if (id > Int.MAX_VALUE - lines.size) return result
        val targets = ArrayList<UiElement>()
        for (line in lines) {
            if (!line.enabled || !line.clickable) continue
            val box = with(line.bounds) {
                Box(pixel(left, width), pixel(top, height), pixel(right, width) + 1, pixel(bottom, height) + 1)
            }
            val square = SkydiveVisualControl.beside(width, height, box, luma) ?: continue
            val bounds = UiBounds(norm(square.left, width), norm(square.top, height),
                norm(square.right - 1, width), norm(square.bottom - 1, height))
            if (!bounds.isValid || result.any {
                    !(it.fromOcr && it.role == "icon_btn") && bounds.intersects(it.bounds)
                }) continue
            // A visible tick is evidence for withholding the toggle, never proof
            // of consent. The step protocol has no explicit uncheck operation.
            val marked = argb != null && SkydiveVisualControl.hasCheckMark(square, argb)
            val caption = if (marked) "方框（可见勾选标记，请勿重复点击） " else "方框（状态未知） "
            targets += UiElement(++id, "ocr", caption + line.label,
                className = "VisualSquare", resourceId = fingerprint(square, luma),
                bounds = bounds, enabled = !marked, clickable = !marked, fromOcr = true)
        }
        if (targets.isEmpty()) return result
        // Reject conflicting associations. Never leave an anonymous icon as a fallback.
        return result.filterNot { item -> item.fromOcr && item.role == "icon_btn" &&
            targets.any { item.bounds.intersects(it.bounds) }
        } + targets.filter { a -> targets.none { b -> a !== b && a.bounds.intersects(b.bounds) } }
    }
}
