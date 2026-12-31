// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiElement

/**
 * One read-only page with ephemeral container evidence. No platform node,
 * user text or globally reusable ID is kept here. Ordinary copies, OCR mergers
 * and old shell helpers degrade to plain lists with no grouping privileges.
 */
internal class CliTreeElements private constructor(
    private val items: List<UiElement>,
    private val parents: IntArray,
) : AbstractList<UiElement>(), RandomAccess {
    override val size get() = items.size
    override fun get(index: Int) = items[index]

    /** The caller provides only the public controls of this exact observation. */
    fun groups(controls: Map<Int, UiElement>, labels: Map<Int, String>): Map<Int, List<Int>> =
        verifiedGroups(controls, labels, includePassive = false)

    /** Read-only evidence for a task whose button has become a passive completion label. */
    fun observedGroups(controls: Map<Int, UiElement>, labels: Map<Int, String>): Map<Int, List<Int>> =
        verifiedGroups(controls, labels, includePassive = true)

    private fun verifiedGroups(controls: Map<Int, UiElement>, labels: Map<Int, String>,
        includePassive: Boolean): Map<Int, List<Int>> {
        val candidates = HashMap<Int, MutableList<UiElement>>()
        for (i in items.indices) if (parents[i] > 0) {
            candidates.getOrPut(parents[i]) { ArrayList(3) }.add(items[i])
        }
        val result = HashMap<Int, List<Int>>()
        for (group in candidates.values) {
            if (group.size !in 2..5 || group.any {
                    controls[it.id] !== it || it.fromOcr || it.scrollable || it.editable ||
                        it.bounds.height > 200 || labels[it.id]?.let { caption ->
                            caption.isBlank() || "[已隐藏]" in caption || "已本机脱敏" in caption
                        } != false
                }) continue
            val action = group.singleOrNull { it.isInteractive }
            if (action == null) {
                if (!includePassive || group.any { it.isInteractive } ||
                    group.all { labels[it.id] == labels[group.first().id] }) continue
            } else {
                if (!action.clickable && !action.checkable) continue
                if (group.none { !it.isInteractive && labels[it.id] != labels[action.id] }) continue
            }
            if (group.maxOf { it.bounds.bottom } - group.minOf { it.bounds.top } > 260) continue
            val ids = group.sortedWith(compareBy<UiElement> { it.bounds.left }.thenBy { it.bounds.top }).map { it.id }
            ids.forEach { result[it] = ids }
        }
        return result
    }

    companion object {
        // Only leaf nodes from a small non-root container are linked. The
        // observed number of children must survive lookup, pruning and redaction.
        fun marker(position: Int, children: Int, height: Int, viewport: Int): Int =
            if (position in 1..1200 && children in 2..5 && viewport > 0 && height > 0 &&
                height * 100L <= viewport * 26L) position * 8 + children else 0

        // A negative token is private to the traversal queue. It permits just
        // one visible, passive, anonymous single-child wrapper, never a chain.
        fun throughWrapper(parent: Int, children: Int, height: Int, viewport: Int, unnamed: Boolean): Int =
            if (children == 1 && unnamed && parent > 0 &&
                marker(parent / 8, parent % 8, height, viewport) == parent) -parent else 0

        fun leafMarker(parent: Int): Int = kotlin.math.abs(parent)

        // The Rust pruner clips by code point, the JVM fallback by UTF-16 unit.
        // Reject fuzzy matches and any normalization we cannot prove here.
        fun matchesPrunedField(source: String, shown: String, cap: Int): Boolean {
            if (source == shown) return true
            if (shown.length < cap || source.length <= shown.length || !source.startsWith(shown) ||
                shown.last().isHighSurrogate()) return false
            return shown.length == cap || shown.codePointCount(0, shown.length) == cap
        }

        private val leafBounds = Regex("""b=[0-9]{1,6},[0-9]{1,6},[0-9]{1,6},[0-9]{1,6},[01]""")

        fun shellMarker(fields: List<String>): Int {
            if (fields.size == 19 && fields[18].startsWith("a=") &&
                fields[18].drop(2).toIntOrNull()?.let { it in 1..720 } == true)
                return shellMarker(fields.subList(0, 18))
            if (fields.size !in 17..18 || !fields[16].startsWith("p=")) return 0
            if (fields.size == 18 && !leafBounds.matches(fields[17])) return 0
            val token = fields[16].substring(2).toIntOrNull() ?: return 0
            return if (token / 8 in 1..720 && token % 8 in 2..5) token else 0
        }

        fun complete(items: List<UiElement>, markers: List<Int>): List<UiElement> {
            if (markers.size != items.size || markers.none { it > 0 }) return items
            val counts = HashMap<Int, Int>()
            for (code in markers) if (code > 0) counts[code] = (counts[code] ?: 0) + 1
            return attach(items, markers.map { code ->
                if (code / 8 in 1..1200 && code % 8 in 2..5 && counts[code] == code % 8) code else 0
            })
        }

        fun attach(items: List<UiElement>, parents: List<Int>): List<UiElement> =
            if (items.size != parents.size || parents.none { it > 0 }) items
            else CliTreeElements(items.toList(), parents.toIntArray())
    }
}
