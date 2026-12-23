// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiSnapshot

/** Optional wire format only. Never infer unchanged controls from an incomplete
 * observation or authorize handles from a previous frame. */
internal fun CliScreenView.changedCard(
    prior: CliScreenView, shown: UiSnapshot,
): CliScreenView.Rendered? {
    val old = prior.page
    fun usable(p: UiSnapshot) = p.elements is CliTreeElements && p.elements.size in 4..96 &&
        p.displayId > 0 && p.snapshotId > 0 && p.activity.isNotBlank() && p.pkg.isNotBlank() &&
        p.focusedInput == null && !p.imeVisible && !p.hasContinuousFrameFlux && !p.osDeclaredGame &&
        p.ocrSummary.isEmpty() && p.elements.none { it.fromOcr || it.focused || it.editable }
    if (!usable(page) || !usable(old) || old.snapshotId == page.snapshotId ||
        old.snapshotId != shown.snapshotId || old.elements != shown.elements ||
        old.displayId != page.displayId || old.pkg != page.pkg || old.activity != page.activity ||
        old.mode != page.mode || old.widthPx != page.widthPx || old.heightPx != page.heightPx ||
        old.elements.size != page.elements.size || old.rawNodeCount != page.rawNodeCount ||
        old.scrollableIds != page.scrollableIds) return null

    val changed = mutableListOf<Int>()
    var card: List<Int>? = null
    for (i in page.elements.indices) {
        val before = old.elements[i]
        val now = page.elements[i]
        val group = groupIds(now.id)
        if (before.id != now.id || group != prior.groupIds(now.id) ||
            !hasExactControl(now) || !prior.hasExactControl(before)) return null
        if (before == now) continue
        if (group.isEmpty() || card != null && group != card) return null
        // Only changes to explicitly rendered fields are eligible. No focus,
        // layout, backing value, action, resource or role changes.
        if (before.copy(label = now.label, enabled = now.enabled, selected = now.selected,
                checked = now.checked) != now ||
            before.label != now.label && prior.priorCaption(before) == priorCaption(now)) return null
        card = group
        changed += now.id
    }
    val ids = card?.toSet() ?: return null
    if (ids.size >= page.elements.size || prior.compactCard(ids) == null) return null
    val members = page.elements.filter { it.id in ids }
    val left = members.minOf { it.bounds.left }
    val top = members.minOf { it.bounds.top }
    val right = members.maxOf { it.bounds.right }
    val bottom = members.maxOf { it.bounds.bottom }
    if (page.elements.any { it.id !in ids && it.bounds.left < right && it.bounds.right > left &&
            it.bounds.top < bottom && it.bounds.bottom > top }) return null
    val result = compactCard(ids) ?: return null
    val header = "\ndiff window_changed=false added=0 changed=${changed.size}[${changed.joinToString(",")}] " +
        "removed=0 card_only=true 仅下列编号可用，observe 可恢复全页。"
    return if (header.length + result.body.length <= 6200) result.copy(body = header + result.body) else null
}
