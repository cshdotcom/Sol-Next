// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveChoiceLayoutTest {
    private val choice = requireNotNull(SkydiveChoice.parse("打开面板，按分类选择图片、文档，直到进度800。"))
    private fun button(label: String, id: String, x: Int, w: Int = 100) = UiItem(
        1, "btn", label, "", id, "android.widget.Button", x, 60, x + w, 150, x + w / 2, 105,
        x, 60, x + w, 150, clickable = true, editable = false, checkable = false,
        checked = false, scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val a = button("图片", "left", 55)
    private val b = button("文档", "right", 210)
    private val left = button("文档", "left", 68, 98)
    private val right = button("图片", "right", 183, 116)
    private fun screen(vararg nodes: UiItem) = ScreenRead(3, "org.example", 1000, 1000, nodes.toList(),
        hasWebView = false, sparse = false, formattedTree = "")
    private fun map(vararg nodes: UiItem) = nodes.associateBy { it.label }
    private val layout = SkydiveChoiceLayout(choice, map(a, b), screen(a, b))
    private fun accepts(x: UiItem, y: UiItem) = layout.accepts(screen(x, y), map(x, y), true)

    @Test fun movementRequiresReceiptAndStableIdentity() {
        assertFalse(layout.accepts(screen(left, right), map(left, right), false))
        assertTrue(accepts(left, right))
        assertFalse(accepts(left.copy(resId = "new"), right))
        assertFalse(accepts(left.copy(resId = "right"), right))
        assertFalse(accepts(left.copy(enabled = false), right))
        assertFalse(accepts(left.copy(className = "android.widget.ImageButton"), right))
        assertFalse(layout.accepts(screen(left, right, left.copy(label = "提示")), map(left, right), true))
    }

    @Test fun weakIdentitiesStayOnTheStaticPath() {
        for (key in listOf("", "x".repeat(40), "right")) {
            val x = a.copy(resId = key)
            val p = SkydiveChoiceLayout(choice, map(x,b), screen(x,b))
            assertTrue(p.accepts(screen(x,b), map(x,b), true))
            val changed = left.copy(resId = key)
            assertFalse(p.accepts(screen(changed,right), map(changed,right), true))
        }
    }

    @Test fun movementIsBoundedByTheFirstObservationNotTheMostRecentOne() {
        assertTrue(accepts(button("文档","left",90), b.copy(label="图片")))
        assertFalse(accepts(button("文档","left",125), b.copy(label="图片")))
        assertFalse(accepts(button("文档","left",90), right))
        for (bad in listOf(left.copy(nx = left.nx + 2), left.copy(nb = 2), left.copy(topPx = -5),
            left.copy(rightPx = 1200), left.copy(focused = true), left.copy(hint = "隐藏"))) {
            assertFalse(accepts(bad, right))
        }
    }

    @Test fun preflightRechecksEveryVisibleNodeAndIgnoresOnlyIds() {
        val cue = a.copy(label = "分类：文档", role = "txt", clickable = false)
        val first = screen(cue,left,right)
        assertTrue(SkydiveChoiceLayout.sameCard(first,screen(cue.copy(id=2),left.copy(id=3),right.copy(id=4))))
        assertFalse(SkydiveChoiceLayout.sameCard(first,screen(cue.copy(label="分类：图片"),left,right)))
        assertFalse(SkydiveChoiceLayout.sameCard(first,screen(cue,left,right.copy(enabled=false))))
        assertFalse(SkydiveChoiceLayout.sameCard(first,screen(cue,left,right,right)))
    }
}
