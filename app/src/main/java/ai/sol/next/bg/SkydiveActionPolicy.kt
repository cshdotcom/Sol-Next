/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.bg

import ai.sol.next.os.GroundedClickSafety
import kotlinx.coroutines.delay

/** Evidence for one operation. Dispatch acceptance alone cannot establish a UI change. */
internal data class SkydiveActionOutcome(
    val changed: Boolean,
    val mode: String,
    val elapsedMs: Long = 0L,
    val diffCells: Int = 0,
    val messageUpdate: SkydiveFeedback.Update? = null,
)

internal object SkydiveActionPolicy {
    enum class Write { SET_TEXT, PASTE, IME, INJECT }

    fun allowsReplay(
        label: String, toggle: Boolean, password: Boolean, longPress: Boolean = false, clicks: Int = 1,
    ): Boolean = clicks == 1 && !password &&
        GroundedClickSafety.shouldEscalateSilentClick(label, toggle, longPress = longPress, changed = false)

    fun sameScreen(pkg: String, window: String, livePkg: String, liveWindow: String): Boolean =
        (pkg.isBlank() || pkg == livePkg) && (window.isBlank() || window == liveWindow)

    /** The editor must contain the requested point, or have moved with a stable resource ID. */
    fun matchesTargetEditor(
        editor: SkydiveVirtualCore.UiItem,
        target: SkydiveVirtualCore.UiItem?,
        nx: Int,
        ny: Int,
    ): Boolean {
        if (!editor.editable || editor.isPassword) return false
        val id = target?.takeIf { it.editable }?.resId.orEmpty()
        if (id.isNotBlank() && editor.resId.isNotBlank() && editor.resId != id) return false
        if (nx in editor.nl..editor.nr && ny in editor.nt..editor.nb) return true
        return id.isNotBlank() && id == editor.resId && editor.focused && target?.className == editor.className
    }

    /** Retries require positive evidence that the same editor still contains the original value.
     * Never clear the user's text or append twice on an accepted but delayed write. */
    suspend fun verifyText(
        text: String,
        clear: Boolean,
        read: () -> String?,
        write: (method: Write, original: String, expected: String) -> Boolean,
    ): SkydiveActionOutcome {
        val original = read() ?: return SkydiveActionOutcome(false, "editable_field_unverified")
        val expected = if (clear) text else original + text
        if (text.isEmpty()) return SkydiveActionOutcome(false, "empty_text")
        if (SkydiveVirtualCore.matchesEnteredText(original, expected, allowEditorParagraphIndent = false)) {
            return SkydiveActionOutcome(clear, if (clear) "already_present" else "text_unchanged")
        }
        for (method in Write.entries) {
            if (read() != original) break
            val accepted = write(method, original, expected)
            // Android editors (especially long-form novel/document editors) can report success
            // before layout & accessibility text snapshots finish updating.
            val isLong = expected.length >= 200
            val attempts = if (!accepted) 1 else if (isLong) 6 else 4
            val stepMs = if (isLong) 35L else 20L
            repeat(attempts) { index ->
                if (index > 0) delay(stepMs * index)
                val actual = read() ?: return SkydiveActionOutcome(false, "editor_lost")
                if (SkydiveVirtualCore.matchesEnteredText(actual, expected, allowEditorParagraphIndent = true)) {
                    return SkydiveActionOutcome(true, method.name.lowercase())
                }
                if (actual != original) return SkydiveActionOutcome(false, "text_changed_unexpectedly")
            }
        }
        return SkydiveActionOutcome(false, "type_text_readback_failed")
    }

    fun shellTapCommand(
        displayId: Int, width: Int, height: Int, px: Int, py: Int, holdMs: Long,
    ): String? {
        if (displayId <= 0 || width < 2 || height < 2 || px !in 0 until width || py !in 0 until height) return null
        val gesture = if (holdMs > 0L) "swipe $px $py $px $py ${holdMs.coerceIn(450L, 3_000L)}" else "tap $px $py"
        return "/system/bin/input -d $displayId $gesture"
    }
}
