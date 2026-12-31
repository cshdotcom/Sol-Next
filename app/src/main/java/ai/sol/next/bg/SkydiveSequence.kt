// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** A bounded cycle of native taps. A receipt is an exact, unique visible label, never a
 * substring, image change or successful Binder call. Only the caller can issue an input. */
internal class SkydiveSequence private constructor(
    val expectedPkg: String,
    val expectedState: String,
    val targets: List<String>,
    val count: Int,
    private val counter: NumberedLabel,
    private val invariants: List<String>,
) {
    private val fixedCounters = invariants.map { NumberedLabel.parse(it) }

    fun label(index: Int): String {
        require(index in 0 until count)
        return targets[index % targets.size]
    }

    fun counterAt(completed: Int): String {
        require(completed in 0..count)
        return counter.at(completed)
    }

    /** The caller pins the actual display, window and epoch across reads. A refresh can
     * assign new node IDs, so only compare visible text on the agreed package here. */
    fun check(screen: ScreenRead, completed: Int): Boolean {
        if (completed !in 0..count || screen.displayId <= 0 || screen.pkg != expectedPkg ||
            screen.width < 2 || screen.height < 2 || screen.hasWebView || screen.hasCanvasSurface ||
            screen.items.isEmpty() || screen.items.any {
                it.isWebView || it.role == "ocr" || it.isPassword || it.visual != null
            }) return false
        if (!uniqueLabel(screen, counterAt(completed), counter)) return false
        return invariants.indices.all { uniqueLabel(screen, invariants[it], fixedCounters[it]) }
    }

    /** After a dispatch, completed is the number verified BEFORE the tap. Waiting only
     * permits another observation, never a second dispatch of the pending step. */
    fun canWait(screen: ScreenRead, completed: Int): Boolean =
        completed in 0 until count && check(screen, completed)

    private fun uniqueLabel(screen: ScreenRead, wanted: String, family: NumberedLabel?): Boolean {
        var found = false
        for (item in screen.items) {
            if (item.hint == wanted || family?.matches(item.hint) == true) return false
            if (item.label != wanted) {
                // Reject mixed snapshots containing a stale counter alongside the new one.
                if (family?.matches(item.label) == true) return false
                continue
            }
            if (found || !visibleText(item, screen)) return false
            found = true
        }
        return found
    }

    private fun visibleText(item: UiItem, screen: ScreenRead): Boolean =
        item.role == "txt" && item.enabled && !item.editable && !item.clickable &&
            !item.checkable && !item.scrollable && item.leftPx >= 0 && item.topPx >= 0 &&
            item.rightPx <= screen.width && item.bottomPx <= screen.height &&
            item.leftPx < item.rightPx && item.topPx < item.bottomPx

    /** The user-visible sample itself defines the prefix, suffix and minimum digit width.
     * The model supplies neither a regex nor executable code. */
    private class NumberedLabel(val start: Long, val width: Int, val prefix: String, val suffix: String) {
        fun at(delta: Int): String = prefix + (start + delta).toString().padStart(width, '0') + suffix

        fun matches(text: String): Boolean {
            val end = text.length - suffix.length
            if (end <= prefix.length || !text.startsWith(prefix) || !text.endsWith(suffix)) return false
            for (i in prefix.length until end) if (text[i] !in '0'..'9') return false
            return true
        }

        companion object {
            private val digits = Regex("[0-9]+")

            fun parse(sample: String): NumberedLabel? {
                val number = digits.findAll(sample).singleOrNull() ?: return null
                if (sample.any { it.isDigit() && it !in '0'..'9' }) return null
                val start = number.value.toLongOrNull() ?: return null
                val prefix = sample.substring(0, number.range.first)
                if (prefix.endsWith('-') || prefix.endsWith('−')) return null
                return NumberedLabel(start, number.value.length, prefix, sample.substring(number.range.last + 1))
            }
        }
    }

    companion object {
        const val MAX_COUNT = 300
        const val MAX_TARGETS = 32
        const val MAX_INVARIANTS = 8
        const val MAX_DURATION_MS = 90_000L
        const val STEP_TIMEOUT_MS = 1_200L
        private val allowed = setOf("op", "screen", "expected_pkg", "expected_state", "include_image",
            "targets", "count", "counter", "invariants")
        private val stateId = Regex("s[0-9]+")

        private fun text(value: Any?, limit: Int = 95): String? =
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { raw ->
                raw.length in 1..limit && raw == raw.trim() && raw.none { it.isISOControl() }
            }

        /** Validate the entire program before the first tap, including optional guards. */
        fun parse(args: JsonObject, choice: SkydiveChoice? = null): SkydiveSequence? {
            // Only an app-bound, one-shot order from the current user turn may
            // use a conditional horizon. JSON tools cannot raise their own cap.
            val maximum = if (choice == null) MAX_COUNT else SkydiveChoice.MAX_COUNT
            if (args.keys.any { it !in allowed } || text(args["op"]) != "run_sequence") return null
            val pkg = text(args["expected_pkg"], 255) ?: return null
            val state = text(args["expected_state"])?.takeIf(stateId::matches) ?: return null
            if ("screen" in args && text(args["screen"]) == null) return null
            if ("include_image" in args &&
                (args["include_image"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == null) return null
            val count = (args["count"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?.takeIf { it in 1..maximum } ?: return null
            val cycle = args["targets"] as? JsonArray ?: return null
            if (cycle.size !in 1..MAX_TARGETS || choice == null && cycle.size > count) return null
            val targets = cycle.map {
                val label = text(it) ?: return null
                if (!SkydiveActionPolicy.allowsReplay(label, false, false)) return null
                label
            }
            if (choice != null && targets != choice.targets) return null
            val counter = NumberedLabel.parse(text(args["counter"]) ?: return null) ?: return null
            if (counter.start > Long.MAX_VALUE - count || counter.at(count).length > 95) return null
            val fixed = if ("invariants" in args) args["invariants"] as? JsonArray ?: return null else emptyList()
            if (fixed.size > MAX_INVARIANTS) return null
            val invariants = fixed.map { text(it) ?: return null }
            if (invariants.distinct().size != invariants.size || invariants.any(counter::matches) ||
                targets.any { it in invariants || counter.matches(it) }) return null
            return SkydiveSequence(pkg, state, targets, count, counter, invariants)
        }
    }
}
