// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.ScreenCondition
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot

/** One in-place update, tied to a visible title. This never grants a click.
 * An intact card lets us examine only its labels, without expanded lookups
 * or OCR. A changed or missing binding cannot fall back to a global match. */
internal class CliCardWait private constructor(
    private val title: UiElement, private val members: List<UiElement>,
    private val condition: ScreenCondition,
) {
    val ids = members.map { it.id }
    private val left = members.minOf { it.bounds.left }
    private val right = members.maxOf { it.bounds.right }
    private val top = members.minOf { it.bounds.top }
    private val bottom = members.maxOf { it.bounds.bottom }

    /** null means the identity was lost. An empty list means keep waiting. */
    fun matches(before: CliScreenView, current: CliScreenView): List<Int>? {
        val a = before.page
        val b = current.page
        if (b.pkg != a.pkg || b.displayId != a.displayId || b.mode != a.mode ||
            b.activity != a.activity || b.widthPx != a.widthPx || b.heightPx != a.heightPx ||
            b.imeVisible || b.focusedInput != null || b.hasContinuousFrameFlux ||
            current.resultGroup(title.id) != ids || !current.hasExactControl(title)) return null
        val key = current.priorCaption(title) ?: return null
        val result = mutableListOf<Int>()
        for (node in b.elements) {
            if (node.id == title.id) continue
            if (current.priorCaption(node)?.equals(key, ignoreCase = true) == true) return null
            val old = members.firstOrNull { it.id == node.id }
            if (old == null) {
                val box = node.bounds
                if (box.left < right && box.right > left && box.top < bottom && box.bottom > top) return null
                continue
            }
            if (node.bounds != old.bounds || node.resourceId != old.resourceId || node.role != old.role ||
                node.className != old.className || node.clickable && !old.clickable ||
                node.checkable != old.checkable || node.focused || node.editable || node.fromOcr) return null
            val label = current.priorCaption(node) ?: return null
            if (label.length > 80 || "[已隐藏]" in label || "已本机脱敏" in label) return null
            if (condition.accepts(node) && condition.labels.any { it.equals(label, ignoreCase = true) })
                result += node.id
        }
        return result
    }

    companion object {
        fun bind(before: CliScreenView, shown: UiSnapshot, condition: ScreenCondition, click: Int?): CliCardWait? {
            val anchor = condition.cardId ?: return null
            val ids = before.groupIds(anchor)
            if (ids.isEmpty() || click != null && click !in ids ||
                before.page.activity.isBlank() || before.page.snapshotId != shown.snapshotId) return null
            val nodes = ids.map { id ->
                shown.elements.singleOrNull { it.id == id }?.takeIf { before.hasExactControl(it) } ?: return null
            }
            val title = nodes.singleOrNull { it.id == anchor && !it.isInteractive && !it.focused } ?: return null
            val key = before.priorCaption(title) ?: return null
            if (key.length !in 1..80 || "[已隐藏]" in key || "已本机脱敏" in key ||
                condition.labels.any { it.equals(key, ignoreCase = true) }) return null
            return CliCardWait(title, nodes, condition).takeIf { it.matches(before, before) != null }
        }
    }
}
