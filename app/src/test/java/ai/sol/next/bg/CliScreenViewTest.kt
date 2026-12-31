// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.bridge.ScreenCondition
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CliScreenViewTest {
    private val button = UiElement(7, "button", "查看", bounds = UiBounds(100, 50, 250, 120), clickable = true)
    private val title = UiElement(1, "text", "第一项", bounds = UiBounds(10, 63, 95, 133))

    private fun view(vararg nodes: UiElement) = CliScreenView(
        UiSnapshot(1, displayId = 7, pkg = "app.example", elements = nodes.toList()), false, UiElement::label,
    )

    @Test fun handleOnlyToolKeepsGeometryLocalAndLabelsTheSelectableId() {
        for (ocr in listOf(false, true)) {
            val control = button.copy(fromOcr = ocr)
            val data = view(control).render(emptyList(), false, null, "")
            assertTrue("id=7 " in data.body && "zone=top-left" in data.body)
            assertFalse("100,50" in data.body || "250,120" in data.body)
            assertTrue(data.shown.elements.single() == control)
            val disabled = view(control.copy(enabled = false)).render(emptyList(), false, null, "")
            assertFalse("id=7 " in disabled.body)
        }
    }

    @Test fun alternativeWitnessesPrecedeDuplicatesAndRespectTheSameState() {
        val repetitive = (1..130).map { button.copy(id = it) }
        val other = title.copy(id = 131, label = "资料".repeat(70) + "暂无结果")
        val disabled = title.copy(id = 132, label = "查看", enabled = false)
        val screen = view(*(repetitive + other + disabled).toTypedArray())
        val condition = ScreenCondition(anyText = listOf("查看", "暂无结果"), state = "enabled")
        val ids = screen.matches(condition)
        assertTrue(ids.size == 131 && ids.take(2) == listOf(1, 131) && 132 !in ids)
        val rendered = screen.render(ids, true, null, "", anyText = condition.anyText)
        assertTrue(rendered.body.length <= 6500 && "truncated=true" in rendered.body)
        val second = rendered.body.lineSequence().single { it.startsWith("#131 ") }
        assertTrue("matched_any=2" in second && "暂无结果" in second)
        assertTrue(rendered.shown.elements.any { it.id == 131 })
    }

    @Test fun overlappingAndDistantMatchesAreQuotedOncePerControl() {
        val condition = ScreenCondition(anyText = listOf("关闭", "完成", "未完成"))
        val screen = view(title.copy(label = "关闭" + "查询".repeat(60) + "未完成"))
        val ids = screen.matches(condition)
        assertTrue(ids == listOf(1))
        val body = screen.render(ids, false, null, "", anyText = condition.anyText).body
        assertTrue(body, "matched_any=1,2,3" in body && "关闭" in body && "未完成" in body)
    }

    @Test fun offsetTitleCanVetoARecycledButtonButCannotProveAResult() {
        val prior = view(title, button)
        val changed = view(title.copy(label = "第二项"), button)
        assertTrue(changed.sameRow(prior, button))
        assertFalse(changed.sameActionRow(prior, button))
        assertTrue(view(button, title).sameActionRow(prior, button))
        assertFalse(view(button).sameActionRow(prior, button))
        assertFalse(prior.sameActionRow(view(button), button))
    }

    @Test fun adjacentRowsAndTallContainersDoNotBecomeExtraPeers() {
        for (other in listOf(
            title.copy(bounds = UiBounds(10, 114, 95, 175)),
            title.copy(bounds = UiBounds(0, 0, 1000, 1000), scrollable = true),
            title.copy(bounds = UiBounds(10, 0, 95, 220)),
        )) {
            assertTrue(view(other.copy(label = "其他"), button).sameActionRow(view(other, button), button))
        }
    }

    @Test fun strictPeersAndTheTargetItselfStillHaveToMatch() {
        val narrow = title.copy(bounds = UiBounds(10, 84, 95, 86))
        val prior = view(narrow, button)
        assertFalse(view(narrow.copy(label = "替换"), button).sameActionRow(prior, button))
        assertFalse(view(narrow, button.copy(enabled = false)).sameActionRow(prior, button))
        assertFalse(view(narrow, button, button).sameActionRow(prior, button))
    }
}
