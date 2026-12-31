// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class CliVisualTargetsTest {
    private val caption = UiElement(4, "game_ocr", "|我已阅读《规则》",
        bounds = UiBounds(200, 300, 650, 320), clickable = true, fromOcr = true)
    private val action = caption.copy(id = 1, label = "返回", bounds = UiBounds(250, 100, 330, 140))
    private val fragment = caption.copy(id = 5, label = "规则", bounds = UiBounds(375, 305, 420, 317))
    private val icon = caption.copy(id = 6, role = "icon_btn", label = "图标按钮",
        bounds = UiBounds(220, 290, 269, 330))
    private val items = listOf(action, caption, fragment, icon)

    private fun refine(rows: List<UiElement>, checked: Boolean = false, both: Boolean = false) =
        CliVisualTargets.refine(rows, 1000, 1000) { x, y ->
            when {
                x in 163..194 && y in 296..327 -> if (checked && x in 170..185 && y in 310..313) 230 else 50
                both && x in 656..687 && y in 296..327 -> 50
                else -> 220
            }
        }

    @Test fun preservesLabelsWithoutClickableFragments() {
        val picked = refine(items)
        assertEquals(listOf(1, 4, 7), picked.map { it.id })
        assertSame(action, picked.first())
        assertEquals(caption.copy(clickable = false, enabled = false), picked[1])
        val target = picked.last()
        assertTrue(target.fromOcr && target.clickable && !target.checkable && target.label.contains(caption.label))
        assertTrue(target.bounds.centerX in 177..181)
        assertEquals(target, refine(items).last())
        assertNotEquals(target, refine(items, checked = true).last())
    }

    private fun visual(rows: List<UiElement>, ink: Int, tick: Boolean): List<UiElement> {
        fun color(x: Int, y: Int): Int {
            if (x !in 155..194 || y !in 290..329) return 0xDCDCDC
            val u = (x - 155) / 2
            val v = (y - 290) / 2
            val mid = if (u < 8) 7 + u else 23 - u
            val stroke = if (tick) abs(v - mid) <= 1 else v in 8..10
            return if (u in 3..16 && stroke) ink else 0x604B39
        }
        return CliVisualTargets.refine(rows, 1000, 1000, ::color) { x, y ->
            val c = color(x, y)
            ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        }
    }

    @Test fun aVisibleTickIsReadOnlyAndNeverCreatesAnActionHandleOrNativeConsent() {
        val overlap = icon.copy(bounds = UiBounds(155, 290, 194, 329))
        for (ink in listOf(0xFFFFFF, 0x29C84C)) for (role in listOf("game_ocr", "ocr")) {
            val rows = listOf(action, caption.copy(role = role), fragment, overlap)
            val page = visual(rows, ink, tick = true)
            assertEquals(listOf(1, 4, 7), page.map { it.id })
            val tick = page.last()
            assertFalse(tick.clickable || tick.enabled || tick.checked || tick.checkable)
            assertTrue(tick.label.contains("可见勾选标记"))
            val body = CliScreenView(UiSnapshot(1, displayId = 7, pkg = "demo", elements = page),
                false, UiElement::label).render(emptyList(), false, null, "").body
            assertFalse("id=7 " in body)
            assertTrue("id=1 " in body && "可见勾选标记" in body)
        }
    }

    @Test fun aBarOrAnEmptySquareNeverAppearsConfirmed() {
        for (ink in listOf(0xFFFFFF, 0x604B39)) {
            val target = visual(items, ink, tick = false).last()
            assertTrue(target.enabled && target.clickable && target.label.contains("状态未知"))
            assertFalse(target.checked || target.checkable)
        }
    }

    @Test fun missingOrAmbiguousEvidenceOffersNoFallback() {
        val expected = listOf(action, caption.copy(clickable = false, enabled = false))
        assertEquals(expected, refine(items, both = true))
        assertEquals(expected, CliVisualTargets.refine(items, 1000, 1000) { _, _ -> 120 })
        assertSame(items.first(), refine(listOf(action)).single())
    }

    @Test fun nativeControlWinsAndDisabledCaptionCannotGrantAClick() {
        val native = action.copy(id = 9, role = "checkbox", fromOcr = false, bounds = UiBounds(160, 291, 196, 335))
        assertEquals(listOf(1, 4, 9), refine(items + native).map { it.id })
        assertFalse(refine(listOf(caption.copy(enabled = false))).single().enabled)
    }

    @Test fun ambiguousOwnerIsRejectedEvenWhenOutlineIsUnique() {
        val shared = caption.copy(id = 8, label = "请勾选下列条目")
        assertFalse(refine(listOf(caption, shared)).any { it.clickable })
    }
}
