// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.ScreenCondition
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import kotlinx.serialization.json.JsonPrimitive

/** One local index per sampled page. Only exported controls can become action handles. */
internal class CliScreenView(
    val page: UiSnapshot,
    qqLevel: Boolean,
    label: (UiElement) -> String,
) {
    private val entries = ArrayList<UiElement>()
    private val controls = LinkedHashMap<Int, UiElement>()
    private val labels = buildMap(page.elements.size) {
        // Most driver IDs are 1..N. A sparse or OCR ID must not size an array.
        // Count even invalid and hidden nodes so an ambiguous handle stays unusable.
        val counts = IntArray(page.elements.size + 1)
        val sparse = HashMap<Int, Int>()
        for (node in page.elements) {
            val id = node.id
            if (id <= 0) continue
            if (id < counts.size) counts[id]++ else sparse[id] = (sparse[id] ?: 0) + 1
        }
        for (node in page.elements) {
            val id = node.id
            if (id <= 0 || !node.bounds.isValid) continue
            if ((if (id < counts.size) counts[id] else sparse[id]) != 1) continue
            val caption = label(node)
            if (caption.isBlank() && (qqLevel || !node.editable && !node.scrollable)) continue
            put(id, caption)
            this@CliScreenView.entries.add(node)
            controls[id] = node
        }
    }
    private val duplicates by lazy {
        val seen = HashSet<String>(labels.size)
        val repeated = HashSet<String>()
        for (caption in labels.values) if (!seen.add(caption)) repeated.add(caption)
        repeated
    }
    private val rows by lazy { entries.groupBy { it.bounds.centerY } }
    private val groups by lazy { (page.elements as? CliTreeElements)?.groups(controls, labels).orEmpty() }
    // Only build this index if a long, already-redacted label is rendered.
    // Equal heads and tails are common in catalogues and order lists.
    private val distinguishingOffsets by lazy {
        val buckets = labels.values.asSequence().filter { it.length > 80 }.distinct()
            .groupBy { it.take(52) to it.takeLast(27) }
        buildMap {
            for (bucket in buckets.values) {
                if (bucket.size < 2) continue
                val sorted = bucket.sorted()
                var prior = 0
                for (i in sorted.indices) {
                    val next = if (i == sorted.lastIndex) 0 else sorted[i].commonPrefixWith(sorted[i + 1]).length
                    put(sorted[i], maxOf(prior, next))
                    prior = next
                }
            }
        }
    }

    /** IDs are local to this observation. A flat row is never proof of a card. */
    fun groupIds(id: Int): List<Int> = groups[id].orEmpty()

    /** Read-only continuity when an action is replaced by its passive result.
     * Never used by click validation, rendering or delta authorization. */
    private val observedGroups by lazy {
        (page.elements as? CliTreeElements)?.observedGroups(controls, labels).orEmpty()
    }

    fun resultGroup(id: Int): List<Int> = groups[id] ?: observedGroups[id].orEmpty()

    // Keep only local numbers. Re-establish identity using consecutive, validated
    // observations. A receipt can never be used as an action handle.
    class CardReceipt(
        val ids: List<Int>, val anchors: List<Int>, val button: Int, val action: CliFrameEvidence.Change,
    ) {
        companion object {
            // Never assume that the first label is the only identifier in a row.
            // A static badge can precede a recycled product name.
            val status = Regex("可操作|未完成|待完成|未收藏|未签到|未打卡|未保存|未领取|未加购|可领取|可签到|可收藏|" +
                "处理中|提交中|保存中|加载中|同步中|待确认|pending|processing|loading|available|not saved|not claimed",
                RegexOption.IGNORE_CASE)
        }
    }

    fun cardReceipt(ids: List<Int>, anchor: Int?, button: Int, action: CliFrameEvidence.Change): CardReceipt? {
        val anchors = ids.filter { controls[it]?.isInteractive == false &&
            (it == anchor || !CardReceipt.status.matches(labels[it].orEmpty())) }
        if (anchors.isEmpty() || anchor != null && anchor !in anchors || page.activity.isBlank() ||
            page.imeVisible || page.focusedInput != null || page.hasContinuousFrameFlux ||
            anchors.any { !uniqueTitle(it) }) return null
        return CardReceipt(ids, anchors, button, action)
    }

    private fun uniqueTitle(title: Int): Boolean {
        val key = labels[title] ?: return false
        return key.isNotBlank() && controls[title]?.focused == false &&
            labels.none { (id, value) -> id != title && value.equals(key, true) }
    }

    fun keepsReceipt(before: CliScreenView, receipt: CardReceipt): Boolean {
        val a = before.page
        if (page.pkg != a.pkg || page.displayId != a.displayId || page.activity != a.activity ||
            page.mode != a.mode || page.widthPx != a.widthPx || page.heightPx != a.heightPx ||
            page.imeVisible || page.focusedInput != null || page.hasContinuousFrameFlux ||
            resultGroup(receipt.button) != receipt.ids || receipt.anchors.any {
                controls[it] != before.controls[it] || labels[it] != before.labels[it] || !uniqueTitle(it)
            })
            return false
        return receipt.ids.all { id ->
            val old = before.controls[id] ?: return false
            val now = controls[id] ?: return false
            if (id != receipt.button && old != now) {
                val was = before.labels[id] ?: return false
                val next = labels[id] ?: return false
                if (!CardReceipt.status.matches(was) ||
                    !(CardReceipt.status.matches(next) || receipt.action.receipt.matches(next))) return false
            }
            old.bounds == now.bounds && old.resourceId == now.resourceId && old.role == now.role &&
                old.className == now.className && (!now.clickable || old.clickable) &&
                old.checkable == now.checkable && !now.focused
        }
    }

    private fun separateCards(id: Int, other: Int): Boolean {
        val a = groups[id] ?: return false
        val b = groups[other] ?: return false
        if (a === b) return false
        // Only exclude a different card from the old geometric veto if the
        // two regions are physically disjoint. Overlays still veto a click.
        fun leftOf(l: List<Int>, r: List<Int>) =
            l.maxOf { controls.getValue(it).bounds.right } <= r.minOf { controls.getValue(it).bounds.left }
        return leftOf(a, b) || leftOf(b, a)
    }

    private fun stableGroup(before: CliScreenView, id: Int): Boolean {
        val group = groupIds(id)
        return group == before.groupIds(id) && group.all {
            it == id || controls[it] == before.controls[it] && labels[it] == before.labels[it]
        }
    }

    // Only reuse the sanitized string for an identical immutable control. Fresh
    // bounds, privacy checks, action proofs and numbering always come from the new page.
    fun hasExactControl(node: UiElement): Boolean = controls[node.id] == node

    fun priorCaption(node: UiElement): String? = if (hasExactControl(node)) labels[node.id] else null

    private fun peers(node: UiElement) = sequence {
        val center = node.bounds.centerY
        for (y in center - 12..center + 12) {
            for (peer in rows[y].orEmpty()) if (peer.id != node.id &&
                (groups.isEmpty() || !separateCards(node.id, peer.id))) yield(peer)
        }
    }

    // Per render, keep the first five in stable left order. After excluding
    // the target this supplies the same four labels as a full peer sort.
    // Action checks always compare the complete row independently.
    private data class CardRef(val start: Int, val end: Int, val ids: List<Int>)

    private inner class RowContext {
        private val byCenter = HashMap<Int, List<UiElement>>()
        private val ambiguous = hashSetOf<Int>()
        val references = mutableListOf<CardRef>()
        fun ambiguous(node: UiElement) = node.bounds.centerY in ambiguous && groups[node.id] == null

        fun neighbours(node: UiElement): List<UiElement> {
            groups[node.id]?.let { ids -> return ids.mapNotNull { if (it != node.id) controls[it] else null } }
            val center = node.bounds.centerY
            val best = byCenter.getOrPut(center) {
                val candidates = ArrayList<UiElement>(5)
                var leftmostEnd = Int.MAX_VALUE
                var rightmostStart = Int.MIN_VALUE
                var passive = false
                var repeatedAction = false
                var seenAction: String? = null
                var moreActions: MutableSet<String>? = null
                for (y in center - 12..center + 12) {
                    for (peer in rows[y].orEmpty()) {
                        if (groups.isNotEmpty() && peer.id in groups) continue
                        if (peer.isInteractive) {
                            leftmostEnd = minOf(leftmostEnd, peer.bounds.right)
                            rightmostStart = maxOf(rightmostStart, peer.bounds.left)
                            // A repeated action on a different row is normal. Only
                            // multiple copies on THIS line can imply two columns.
                            if (!repeatedAction) {
                                val name = labels.getValue(peer.id)
                                if (name.isNotBlank() && name in duplicates) {
                                    if (seenAction == null) seenAction = name
                                    else if (name == seenAction) repeatedAction = true
                                    else if (moreActions == null) moreActions = hashSetOf(name)
                                    else if (!moreActions.add(name)) repeatedAction = true
                                }
                            }
                        } else passive = true
                        val x = peer.bounds.left
                        if (candidates.size == 5 && candidates.last().bounds.left <= x) continue
                        if (labels.getValue(peer.id).isBlank()) continue
                        if (candidates.size == 5) candidates.removeAt(4)
                        var index = candidates.size
                        while (index > 0 && candidates[index - 1].bounds.left > x) index--
                        candidates.add(index, peer)
                    }
                }
                // Geometry can suppress misleading hints but can never certify
                // membership. A row of text alone cannot label an action either.
                if ((passive || repeatedAction) && rightmostStart >= leftmostEnd ||
                    passive && leftmostEnd == Int.MAX_VALUE) {
                    ambiguous.add(center)
                    emptyList()
                } else candidates
            }
            val result = ArrayList<UiElement>(4)
            for (peer in best) {
                if (peer.id != node.id) result.add(peer)
                if (result.size == 4) break
            }
            return result
        }
    }

    fun find(text: String): List<Int> {
        val query = text.trim()
        return labels.mapNotNull { (id, label) -> id.takeIf { label.contains(query, ignoreCase = true) } }
    }

    /** Never let a recycled list item satisfy a condition on the old item's ID. */
    fun sameTarget(before: CliScreenView, id: Int): Boolean {
        val target = before.controls[id] ?: return false
        val now = controls[id] ?: return false
        if (before.page.activity != page.activity || before.page.widthPx != page.widthPx ||
            before.page.heightPx != page.heightPx) return false
        return target.copy(enabled = now.enabled, checked = now.checked, focused = now.focused,
            selected = now.selected) == now && sameRow(before, target) && offsetTitlesStable(before, target)
    }

    fun sameRow(before: CliScreenView, target: UiElement): Boolean =
        stableGroup(before, target.id) && before.peers(target).toList() == peers(target).toList()

    // Flat snapshots cannot establish a card. A changed, nearby passive
    // label can only invalidate a stale repeated action, never authorize it.
    private fun offsetTitlesStable(before: CliScreenView, target: UiElement): Boolean {
        if (groups.containsKey(target.id) || !target.isInteractive || target.bounds.height > 200) return true
        val title = before.labels[target.id] ?: return true
        if (title !in before.duplicates && title !in duplicates) return true
        val box = target.bounds
        // Dense grids can have very short buttons with titles several lines
        // above them. Do not infer the title distance from the button height.
        val range = 48
        fun unchanged(from: CliScreenView, to: CliScreenView): Boolean {
            for (y in box.centerY - range..box.centerY + range) {
                if (kotlin.math.abs(y - box.centerY) <= 12) continue
                for (peer in from.rows[y].orEmpty()) {
                    if (peer.isInteractive || peer.bounds.height > 200 ||
                        peer.bounds.left < box.right && peer.bounds.right > box.left) continue
                    if (to.controls[peer.id] != peer) return false
                }
            }
            return true
        }
        return unchanged(before, this) && unchanged(this, before)
    }

    /** A recycled button can keep its ID and bounds while a slightly offset title changes.
     * Extra neighbours may veto an action only. They never supply evidence for finish. */
    fun sameActionRow(before: CliScreenView, target: UiElement): Boolean {
        if (before.controls[target.id] != target || controls[target.id] != target ||
            !sameRow(before, target) || !offsetTitlesStable(before, target)) return false
        val box = target.bounds
        // Bounds use 0..1000. Do not extend matching through a tall panel or list.
        if (box.height > 200) return true
        fun unchanged(from: CliScreenView, to: CliScreenView): Boolean = from.entries.all { peer ->
            val other = peer.bounds
            if (peer.id == target.id || other.height > 200) return@all true
            val overlap = minOf(box.bottom, other.bottom) - maxOf(box.top, other.top)
            // Ignore incidental overlap at row boundaries and nested list containers.
            if (overlap * 2 < minOf(box.height, other.height) ||
                overlap * 3 < maxOf(box.height, other.height)) return@all true
            to.controls[peer.id] == peer || from.separateCards(target.id, peer.id)
        }
        return unchanged(before, this) && unchanged(this, before)
    }

    fun matches(condition: ScreenCondition): List<Int> {
        if (condition.anyText.isEmpty()) {
            val candidates = condition.id?.let { listOf(it) } ?: find(condition.text)
            return candidates.filter { id -> controls[id]?.let(condition::accepts) == true }
        }
        // One sample and one shared predicate for all branches. Surface a witness
        // for each branch before a long list of duplicates can exhaust the page.
        val first = IntArray(condition.anyText.size)
        val matched = linkedSetOf<Int>()
        for ((id, label) in labels) {
            if (!condition.accepts(controls.getValue(id)) || "[已隐藏]" in label || "已本机脱敏" in label) continue
            for ((index, term) in condition.anyText.withIndex()) {
                if (!label.contains(term, ignoreCase = true)) continue
                if (first[index] == 0) first[index] = id
                matched += id
            }
        }
        return (first.filter { it > 0 } + matched).distinct()
    }

    private fun excerpt(caption: String, query: String): String {
        if (caption.length <= 80) return caption
        // Keep the disambiguating suffix of similarly named items. Split only
        // the filtered display label, and never split a UTF-16 surrogate pair.
        fun left(i: Int) = if (i > 0 && caption[i - 1].isHighSurrogate()) i - 1 else i
        fun right(i: Int) = if (caption[i].isLowSurrogate()) i + 1 else i
        val match = if (query.isEmpty()) -1 else caption.indexOf(query, ignoreCase = true)
        val hit = if (match >= 0) match else distinguishingOffsets[caption] ?: -1
        if (hit < 0) return caption.take(left(52)) + "…" + caption.substring(right(caption.length - 27))
        val start = right((hit - (78 - query.length.coerceAtMost(78)) / 2).coerceIn(0, caption.length - 78))
        val end = left((start + 78).coerceAtMost(caption.length))
        return (if (start > 0) "…" else "") + caption.substring(start, end) +
            (if (end < caption.length) "…" else "")
    }

    private fun line(node: UiElement, context: RowContext?, query: String, anyText: List<String>,
        offset: Int = -1): String = buildString {
        val caption = labels.getValue(node.id)
        append("\n#").append(node.id)
        if (node.editable) append(" input")
        if (node.focused) append(" focused")
        if (node.clickable) append(" click")
        if (node.scrollable) append(" scroll")
        if (!node.enabled) append(" disabled")
        if (node.checkable) append(if (node.checked) " checked" else " unchecked")
        if (node.selected) append(" selected")
        if (node.fromOcr) append(" OCR")
        // This tool accepts handles only. A second set of numbers next to
        // a control can be mistaken for its ID. Keep exact geometry local.
        if (node.enabled && (node.isInteractive || node.fromOcr)) append(" id=").append(node.id)
        val bounds = node.bounds
        if (bounds.isValid) {
            append(" zone=")
            append(when (bounds.centerY) { in 0..332 -> "top"; in 333..666 -> "middle"; else -> "bottom" })
            append(when (bounds.centerX) { in 0..332 -> "-left"; in 333..666 -> "-center"; else -> "-right" })
        }
        if (caption.isNotBlank() && anyText.isEmpty()) append(' ').append(JsonPrimitive(excerpt(caption, query)))
        else if (caption.isNotBlank()) {
            val hits = anyText.indices.filter { caption.contains(anyText[it], ignoreCase = true) }
            // The ordinal refers to the caller's array. Quote only what was
            // actually visible, including disjoint hits on one long label.
            if (hits.isNotEmpty()) append(hits.joinToString(",", " matched_any=") { (it + 1).toString() })
            val evidence = excerpt(caption, hits.firstOrNull()?.let { anyText[it] } ?: query)
            append(' ').append(JsonPrimitive(evidence))
            for (index in hits) {
                val term = anyText[index]
                if (!evidence.contains(term, ignoreCase = true))
                    append(' ').append(JsonPrimitive(excerpt(caption, term)))
            }
        }
        if (caption.length > 80 && (query.isNotBlank() || anyText.isNotEmpty()) &&
            caption in distinguishingOffsets) {
            val unique = excerpt(caption, "")
            val primary = anyText.firstOrNull { caption.contains(it, ignoreCase = true) } ?: query
            if (unique != excerpt(caption, primary)) append(" detail=").append(JsonPrimitive(unique))
        }
        if (context != null) {
            val ids = groupIds(node.id)
            if (ids.isNotEmpty() && (node.clickable || node.checkable)) {
                val start = length
                ids.joinTo(this, ",", " card=[", "]")
                if (offset >= 0) context.references.add(CardRef(offset + start, offset + length, ids))
            }
            val names = context.neighbours(node).map { labels.getValue(it.id) }.filter { it != caption }.distinct()
            if (node.isInteractive && context.ambiguous(node)) append(" row_ambiguous=true")
            if (names.isNotEmpty()) append(names.joinToString(",", " row=[", "]") { JsonPrimitive(excerpt(it, "")).toString() })
        }
    }

    // Independent of the order used for find/diff and volatile snapshot IDs.
    // No raw editor values, OCR buffer, private rows or credentials leave the view.
    fun sameSearchPage(other: CliScreenView): Boolean =
        page.activity == other.page.activity && page.pkg == other.page.pkg && page.displayId == other.page.displayId &&
            page.widthPx == other.page.widthPx && page.heightPx == other.page.heightPx &&
            labels == other.labels && groups == other.groups && entries.size == other.entries.size && entries.indices.all { i ->
                val now = entries[i]
                val prior = other.entries[i]
                now.id == prior.id && now.bounds == prior.bounds && now.enabled == prior.enabled &&
                    now.clickable == prior.clickable && now.editable == prior.editable && now.focused == prior.focused &&
                    now.selected == prior.selected && now.checked == prior.checked && now.checkable == prior.checkable &&
                    now.scrollable == prior.scrollable && now.fromOcr == prior.fromOcr
            }

    fun publicShape(): Long {
        var h = 17L
        fun mix(value: Int) { h = h * 1000003L + value }
        mix(page.activity.hashCode())
        mix(page.widthPx)
        mix(page.heightPx)
        for (item in entries) {
            mix(labels.getValue(item.id).hashCode())
            mix(item.bounds.hashCode())
            mix(item.clickable.hashCode())
            mix(item.editable.hashCode())
            mix(item.focused.hashCode())
            mix(item.enabled.hashCode())
            mix(item.selected.hashCode())
            mix(item.checked.hashCode())
            mix(item.scrollable.hashCode())
        }
        return h
    }

    data class Rendered(val body: String, val shown: UiSnapshot)

    /** Whole, confirmed card only. No fallback to row neighbours or off-card handles. */
    fun compactCard(ids: Set<Int>): Rendered? {
        val grouped = groupIds(ids.firstOrNull() ?: return null)
        if (grouped.size != ids.size || !ids.containsAll(grouped)) return null
        val context = RowContext()
        val shown = ArrayList<UiElement>(grouped.size)
        val body = StringBuilder()
        for (id in grouped) {
            val item = controls[id] ?: return null
            val label = labels[id] ?: return null
            if (label.length > 80 || "[已隐藏]" in label || "已本机脱敏" in label) return null
            val part = line(item, context, "", emptyList())
            if (body.length + part.length > 6200 || shown.size >= 96) return null
            body.append(part)
            shown += item
        }
        return Rendered(body.toString(), page.copy(elements = shown, focusedInput = null,
            scrollableIds = emptyList(), imageBase64 = null, qrCodes = emptyList(), ocrSummary = ""))
    }

    fun render(priority: List<Int>, diff: Boolean, prior: CliScreenView?, query: String,
               seen: Set<Int> = emptySet(), anyText: List<String> = emptyList()): Rendered {
        val body = StringBuilder()
        val shown = mutableListOf<UiElement>()
        val order = linkedSetOf<Int>()
        order.addAll(priority)
        val matches = if (anyText.isEmpty()) emptySet() else order.toSet()
        if (diff && prior != null) {
            // Compare only public fields. In particular an editor's value never
            // changes the reported diff or counts.
            val added = controls.keys - prior.controls.keys
            val removed = prior.controls.keys - controls.keys
            val changed = controls.keys.filter { id ->
                val old = prior.controls[id] ?: return@filter false
                val now = controls.getValue(id)
                labels[id] != prior.labels[id] || groupIds(id) != prior.groupIds(id) || old.bounds != now.bounds ||
                    old.enabled != now.enabled || old.checkable != now.checkable || old.checked != now.checked ||
                    old.selected != now.selected || old.focused != now.focused || old.editable != now.editable ||
                    old.scrollable != now.scrollable || old.clickable != now.clickable || old.fromOcr != now.fromOcr
            }
            val window = page.activity != prior.page.activity || page.widthPx != prior.page.widthPx ||
                page.heightPx != prior.page.heightPx
            body.append("\ndiff window_changed=$window")
            fun ids(kind: String, list: Collection<Int>) {
                body.append(" $kind=").append(list.size)
                if (list.isNotEmpty()) body.append(list.take(10).joinToString(",", "[", "]"))
            }
            ids("added", added)
            ids("changed", changed)
            ids("removed", removed)
            order.addAll(added)
            order.addAll(changed)
        }
        val preferred = order.toSet()
        val context = RowContext()
        // Add nearby labels as actual handles too, including after the normal display cutoff.
        for (id in priority.take(32)) controls[id]?.let { node ->
            for (peer in context.neighbours(node)) order.add(peer.id)
        }
        // The tail can be thousands of controls long. Keep its original order
        // without copying all its keys just to emit at most 96 visible rows.
        val ordered = order.asSequence() + controls.keys.asSequence().filterNot { it in order }
        for (id in ordered) {
            if (id in seen) continue
            val node = controls[id] ?: continue
            if (shown.size >= 96) {
                body.append("\ntruncated=true 可用 find 在当前页继续定位。")
                break
            }
            val caption = labels.getValue(id)
            val row = id in preferred || caption.isNotEmpty() && caption in duplicates ||
                node.isInteractive && groups.containsKey(id)
            val part = line(node, if (row) context else null, query, if (id in matches) anyText else emptyList(),
                body.length)
            if (body.length + part.length > 6200) {
                if (context.references.lastOrNull()?.start?.let { it >= body.length } == true)
                    context.references.removeAt(context.references.lastIndex)
                body.append("\ntruncated=true 可用 find 在当前页继续定位。")
                break
            }
            shown += node
            body.append(part)
        }
        // A truncated or continued page must never advertise an unavailable
        // handle. Positions refer to generated metadata, never user strings.
        if (shown.size < entries.size && context.references.isNotEmpty()) {
            val visible = shown.mapTo(hashSetOf()) { it.id }
            for (ref in context.references.asReversed()) {
                if (!visible.containsAll(ref.ids)) body.delete(ref.start, ref.end)
            }
        }
        if (shown.isEmpty()) body.append("\n未取得可用控件，请等待或重新观察。")
        return Rendered(body.toString(), page.copy(elements = shown, ocrSummary = ""))
    }
}
