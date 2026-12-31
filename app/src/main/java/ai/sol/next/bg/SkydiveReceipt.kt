// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead

/**
 * A bound text tap can finish waiting for animation on an exact, observed label
 * replacement. This is only a latency hint. It cannot authorize a tap or replay,
 * and buildActionReply still performs the independent expectation check.
 */
internal class SkydiveReceipt private constructor(
    private val before: ScreenRead,
    private val old: String,
    private val next: String,
) {
    fun observed(after: ScreenRead): Boolean =
        before.displayId == after.displayId && before.pkg == after.pkg &&
            before.width == after.width && before.height == after.height &&
            showsOnly(after, next, old)

    /** Bound to one short, native, non-secret edit. Does not survive this action. */
    class Edit internal constructor(
        private val before: ScreenRead,
        private val target: SkydiveVirtualCore.UiItem,
        private val expected: String,
    ) {
        fun observed(after: ScreenRead): Boolean {
            if (after.displayId != before.displayId || after.pkg != before.pkg ||
                after.width != before.width || after.height != before.height ||
                after.shellWindowId != before.shellWindowId || after.translatedRoot ||
                after.hasWebView || after.hasCanvasSurface) return false
            val field = after.items.singleOrNull { it.resId == target.resId } ?: return false
            return nativeField(field) && field.focused && field.className == target.className &&
                field.label == expected && field.hint != expected && field.hint == target.hint &&
                field.nx == target.nx && field.ny == target.ny &&
                after.items.none { it !== field && it.editable && it.focused }
        }
    }

    companion object {
        private fun nativeField(field: SkydiveVirtualCore.UiItem) =
            field.enabled && field.editable && !field.isPassword && !field.isWebView &&
                field.role != "ocr" && field.resId.isNotBlank() && field.className.isNotBlank() &&
                field.leftPx < field.rightPx && field.topPx < field.bottomPx

        fun edit(before: ScreenRead, target: SkydiveVirtualCore.UiItem?, text: String, clear: Boolean): Edit? {
            if (before.displayId <= 0 || before.pkg.isBlank() || before.hasWebView ||
                before.hasCanvasSurface || before.translatedRoot || text.length !in 1..95 ||
                target == null || !nativeField(target) || !target.focused) return null
            val old = before.items.singleOrNull { it.resId == target.resId } ?: return null
            if (!nativeField(old) || old.className != target.className ||
                old.label != target.label || old.nx != target.nx || old.ny != target.ny ||
                before.items.any { it !== old && it.editable && it.focused }) return null
            val expected = if (clear) text else old.label + text
            // Labels may be trimmed, collapsed with hints or cut off by the accessibility bridge.
            if (expected.length >= 96 || expected.isBlank() || expected != expected.trim() ||
                expected == old.label || expected == old.hint || '\n' in expected || '\r' in expected) return null
            return Edit(before, target, expected)
        }

        // Only a previously unfocused, uniquely identified native editor can
        // establish focus. Never infer which field owns input from a repaint.
        fun gainedFocus(before: ScreenRead, after: ScreenRead, target: SkydiveVirtualCore.UiItem): Boolean {
            if (before.displayId <= 0 || before.displayId != after.displayId || before.pkg.isBlank() ||
                before.pkg != after.pkg || before.width != after.width || before.height != after.height ||
                before.hasWebView || after.hasWebView || before.hasCanvasSurface || after.hasCanvasSurface ||
                !target.editable || target.resId.isBlank() || target.isPassword || target.role == "ocr") return false
            val old = before.items.singleOrNull { it.resId == target.resId } ?: return false
            val field = after.items.singleOrNull { it.resId == target.resId } ?: return false
            return old.enabled && old.editable && !old.focused && !old.isPassword && old.role != "ocr" &&
                field.enabled && field.editable && field.focused && !field.isPassword && field.role != "ocr" &&
                old.className == target.className && field.className == old.className &&
                old.nx == target.nx && old.ny == target.ny &&
                after.items.none { it !== field && it.editable && it.focused }
        }

        fun prepare(before: ScreenRead, spec: NocaStepExpectation.Spec?): SkydiveReceipt? {
            if (spec == null || spec.changed != true || spec.pkg.isBlank() || spec.pkg != before.pkg ||
                spec.regionChanged != null || spec.focused != null || spec.anyText.isNotEmpty() ||
                spec.text.isBlank() || spec.gone.isBlank() ||
                spec.text.contains(spec.gone, ignoreCase = true) || spec.gone.contains(spec.text, ignoreCase = true) ||
                !showsOnly(before, spec.gone, spec.text)) return null
            return SkydiveReceipt(before, spec.gone, spec.text)
        }

        private fun showsOnly(screen: ScreenRead, wanted: String, absent: String): Boolean {
            if (screen.displayId <= 0 || screen.hasWebView || screen.hasCanvasSurface) return false
            var found = false
            for (item in screen.items) {
                if (item.isWebView || item.role == "ocr" || item.isPassword ||
                    item.label.contains(absent, ignoreCase = true) || item.hint.contains(absent, ignoreCase = true) ||
                    item.hint.contains(wanted, ignoreCase = true)) return false
                if (!item.label.contains(wanted, ignoreCase = true)) continue
                if (found || item.label != wanted || item.role != "txt" || item.editable || item.clickable ||
                    item.checkable || item.scrollable || !item.enabled ||
                    item.leftPx >= item.rightPx || item.topPx >= item.bottomPx) return false
                found = true
            }
            return found
        }
    }
}
