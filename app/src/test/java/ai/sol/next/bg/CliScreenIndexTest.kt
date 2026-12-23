// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class CliScreenIndexTest {
    private fun node(id: Int, title: String = "项目$id") =
        UiElement(id, "button", title, bounds = UiBounds(10, 40, 120, 70), clickable = true)

    private fun indexed(nodes: List<UiElement>) = CliScreenView(
        UiSnapshot(9, displayId = 7, pkg = "example", elements = nodes), false, UiElement::label,
    )

    @Test fun duplicatesAreRejectedEvenWhenTheOtherControlIsInvalidOrRedacted() {
        val badBounds = UiBounds(1, 2, 1, 2)
        val sample = listOf(node(0), node(-1), node(1), node(3), node(1, ""),
            node(3).copy(bounds = badBounds), node(Int.MAX_VALUE), node(5000), node(5000, ""), node(2))
        val current = indexed(sample)
        assertEquals(listOf(Int.MAX_VALUE, 2), current.find("项目"))
        assertFalse(current.hasExactControl(node(3)))
        assertFalse(current.hasExactControl(node(5000)))
        val rendered = current.render(listOf(1, 3, 5000, 2), false, null, "项目")
        assertEquals(listOf(2, Int.MAX_VALUE), rendered.shown.elements.map { it.id })
    }

    @Test fun searchPriorityAndContinuationNeverDuplicateHandlesOrMoveNeighbours() {
        val nodes = (1..250).map { node(it).copy(bounds = UiBounds(0, it * 3, 100, it * 3 + 2)) }
        val current = indexed(nodes)
        val first = current.render(listOf(250, 249, 250), false, null, "")
        val ids = first.shown.elements.map { it.id }
        assertTrue("truncated=true" in first.body)
        assertEquals(listOf(250, 249, 246, 247, 248, 245, 1), ids.take(7))
        assertEquals(ids.distinct(), ids)
        val next = current.render(listOf(249, 250), false, null, "", seen = ids.toSet())
        assertTrue(next.shown.elements.none { it.id in ids })
        assertEquals((1..250).first { it !in ids }, next.shown.elements.first().id)
    }

    @Test fun denseRowsKeepStableOrderExcludeSelfAndStillCheckUnshownNeighbours() {
        val nodes = (1..2000).map { n ->
            node(n, if (n < 7) "条目$n" else "打开").copy(bounds = UiBounds(10, 40, 120, 70))
        }
        val page = indexed(nodes)
        val result = page.render(listOf(1, 1999), false, null, "")
        assertEquals(listOf(1, 1999, 2, 3, 4, 5), result.shown.elements.take(6).map { it.id })
        assertTrue(result.body.lines()[1].endsWith("""row=["条目2","条目3","条目4","条目5"]"""))
        assertTrue(result.body.lines()[2].endsWith("""row=["条目1","条目2","条目3","条目4"]"""))
        val next = indexed(nodes.dropLast(1) + node(2000, "已替换"))
        assertFalse(next.sameActionRow(page, nodes.first()))
    }

    @Test fun rowMatchesStableReferenceAcrossOffsetsSparseIdsAndBlankLabels() {
        val nodes = (1..1000).map { n ->
            val x = n * 13 % 60
            val y = n * 17 % 50
            node(if (n == 1) Int.MAX_VALUE else n, if (n % 11 == 0) "" else "选项$n")
                .copy(bounds = UiBounds(x, y, x + 30, y + 10), editable = n % 11 == 0)
        }
        val view = indexed(nodes)
        for (target in nodes.take(50)) {
            val peers = nodes.filter { it.id != target.id && it.label.isNotBlank() &&
                kotlin.math.abs(it.bounds.centerY - target.bounds.centerY) <= 12 }
                .sortedBy { it.bounds.centerY }.sortedBy { it.bounds.left }.take(4)
            val rendered = view.render(listOf(target.id), false, null, "")
            assertEquals(listOf(target.id) + peers.map { it.id }, rendered.shown.elements.take(5).map { it.id })
        }
    }
}
