/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.os

import ai.sol.next.bg.SolShellUiTree
import ai.sol.next.skydive.SkydiveInput
import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import org.json.JSONObject

/**
 * Android 13+ (API 33+) Accessibility `InputMethod` direct text & key-action injector.
 *
 * Uses [AccessibilityService.getInputMethod] (`InputConnection.commitText`,
 * `performEditorAction`, `sendKeyEvent`) to write Unicode/CJK/Emoji text and trigger
 * IME Search/Send/Go/Done actions directly into focused editors — including WebView,
 * Flutter, and custom Canvas inputs that do not expose an Accessibility node tree —
 * without ever touching the system clipboard.
 *
 * Strict security guard: refuses password, visible-password, web-password, and
 * numeric-password fields (`isPassword` or sensitive `inputType`).
 */
object SolA11yImeInjector {

    /** Tracks an active Android 13+ Accessibility IME binding on a focused window. */
    data class Binding(val windowId: Int, val packageName: String) {
        fun matches(id: Int, pkg: String?, inputType: Int): Boolean =
            windowId == id &&
                packageName.isNotBlank() &&
                packageName == pkg &&
                (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
                !isSensitiveInputType(inputType)
    }

    /** Returns true for password / PIN / web-password / visible-password fields. */
    fun isSensitiveInputType(inputType: Int): Boolean =
        when (inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,        // 0x81
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,// 0x91
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,    // 0xe1
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,    // 0x12
            -> true
            else -> false
        }

    /**
     * Resolves non-destructive field navigation actions (`tab`, `enter`/`return`) when an
     * editor has no Accessibility node tree. Never triggers Send/Go/Done on `Tab`.
     */
    fun resolveNavigationAction(key: String, imeOptions: Int): Int? {
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || (imeOptions and EditorInfo.IME_FLAG_NAVIGATE_NEXT) != 0
            }
            "enter", "return" -> action.takeIf {
                (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    /** Resolves an explicit submit/action request (`search`, `send`, `go`, `done`, `next`, `enter`). */
    fun resolveExplicitImeAction(actionName: String, imeOptions: Int): Int? {
        val masked = imeOptions and EditorInfo.IME_MASK_ACTION
        return when (actionName.trim().lowercase()) {
            "search" -> EditorInfo.IME_ACTION_SEARCH
            "send" -> EditorInfo.IME_ACTION_SEND
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            "next" -> EditorInfo.IME_ACTION_NEXT
            "previous", "prev" -> EditorInfo.IME_ACTION_PREVIOUS
            "enter", "return", "submit", "" ->
                if (masked in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) masked else null
            else -> null
        }
    }

    /** Maps a normalized key name to an Android [KeyEvent] keycode, or null if unsupported. */
    fun resolveKeyCode(key: String): Int? = when (key.substringAfterLast('+').lowercase()) {
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end" -> KeyEvent.KEYCODE_MOVE_END
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        else -> null
    }

    /** Only dispatch an editor action against the checked window. A lost IME binding must
     * never route a keystroke to a newly focused window, even in the same application. */
    internal fun pressSkydiveKey(
        service: SolOsAccessibilityService, windowId: Int, pkg: String, binding: Binding?, key: String,
    ): Boolean {
        if (pkg.isBlank() || windowId < 0) return false
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return try {
            if (node != null && (!node.refresh() || node.windowId != windowId ||
                    node.packageName?.toString() != pkg || SolShellUiTree.focusedEditorKey(0, node) == null)
            ) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && binding != null) {
                val ime = service.inputMethod ?: return false
                val info = ime.currentInputEditorInfo ?: return false
                if (!ime.currentInputStarted || !binding.matches(windowId, pkg, info.inputType) ||
                    info.packageName != pkg || service.currentImeBinding() != binding
                ) return false
                val conn = ime.currentInputConnection ?: return false
                if (key == "clear") {
                    // Never issue DEL after an unverified select-all.
                    if (node == null) return false
                    return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                    })
                }
                val action = resolveExplicitImeAction(key, info.imeOptions)
                    ?: resolveNavigationAction(key, info.imeOptions)
                if (action != null) {
                    conn.performEditorAction(action)
                    return true
                }
                val stroke = SkydiveInput.stroke(key) ?: return false
                val now = SystemClock.uptimeMillis()
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, stroke.code, 0, stroke.meta))
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, stroke.code, 0, stroke.meta))
                true
            } else {
                if (node == null) return false
                performNodeShortcut(node, key) ?: false
            }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                node?.recycle()
            }
        }
    }

    /** null indicates an unsupported action. A failed action may have already affected the editor. */
    internal fun performNodeShortcut(node: AccessibilityNodeInfo, key: String): Boolean? {
        val id = when (key) {
            "select_all" -> AccessibilityNodeInfo.ACTION_SET_SELECTION
            "copy" -> AccessibilityNodeInfo.ACTION_COPY
            "cut" -> AccessibilityNodeInfo.ACTION_CUT
            "paste" -> AccessibilityNodeInfo.ACTION_PASTE
            "clear" -> AccessibilityNodeInfo.ACTION_SET_TEXT
            "enter", "search", "send", "go", "done" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id else return null
            else -> return null
        }
        if (node.actionList.none { it.id == id }) return null
        val args = when (key) {
            "select_all" -> Bundle().apply {
                val length = node.text?.length ?: return false
                if (node.isShowingHintText || length == 0) return false
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
            }
            "clear" -> Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            else -> null
        }
        return node.performAction(id, args)
    }

    /**
     * Commits [text] directly through Android 13+'s Accessibility [android.accessibilityservice.InputMethod].
     *
     * Returns `true` only when a verified non-sensitive active [android.accessibilityservice.InputMethod.AccessibilityInputConnection]
     * accepted the edit. Callers fall back to `ACTION_SET_TEXT` on Android 10–12 or virtual displays.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun commitTextDirect(
        service: AccessibilityService,
        binding: Binding?,
        text: String,
        clearFirst: Boolean = false,
        submitAfter: Boolean = false,
        expectedPackage: String? = null,
    ): Boolean {
        if (text.isEmpty() || text.length > 8192) return false
        val ime = service.inputMethod ?: return false
        if (!ime.currentInputStarted) return false
        val info = ime.currentInputEditorInfo ?: return false
        if (isSensitiveInputType(info.inputType)) return false
        if (expectedPackage != null && info.packageName != expectedPackage) return false

        // Cross-check focused accessibility node when available to never write into passwords.
        val focusedNode = runCatching { service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        try {
            if (focusedNode != null) {
                if (focusedNode.isPassword || isSensitiveInputType(focusedNode.inputType)) return false
                val nodePkg = focusedNode.packageName?.toString()
                if (!nodePkg.isNullOrBlank() && info.packageName != null && nodePkg != info.packageName) {
                    return false
                }
            } else if (binding != null && !binding.matches(binding.windowId, info.packageName, info.inputType)) {
                return false
            }
        } finally {
            runCatching { focusedNode?.recycle() }
        }

        val conn = ime.currentInputConnection ?: return false
        if (clearFirst) {
            runCatching {
                conn.performContextMenuAction(android.R.id.selectAll)
                val now = SystemClock.uptimeMillis()
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 0, 0))
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, 0, 0))
            }
        }
        conn.commitText(text, 1, null)
        if (submitAfter) {
            val action = resolveExplicitImeAction("enter", info.imeOptions)
            if (action != null) {
                conn.performEditorAction(action)
            } else {
                val now = SystemClock.uptimeMillis()
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0))
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0))
            }
        }
        return true
    }

    /** Triggers an explicit IME editor action (`search`, `send`, `go`, `done`, `next`, `enter`) on Android 13+. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun performImeActionDirect(
        service: AccessibilityService,
        actionName: String = "enter",
    ): Boolean {
        val ime = service.inputMethod ?: return false
        if (!ime.currentInputStarted) return false
        val info = ime.currentInputEditorInfo ?: return false
        if (isSensitiveInputType(info.inputType)) return false
        val conn = ime.currentInputConnection ?: return false
        val action = resolveExplicitImeAction(actionName, info.imeOptions)
        if (action != null) {
            conn.performEditorAction(action)
            return true
        }
        if (actionName.equals("enter", ignoreCase = true) || actionName.equals("return", ignoreCase = true)) {
            val now = SystemClock.uptimeMillis()
            conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0))
            conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0))
            return true
        }
        return false
    }

    /**
     * Full Skydive-compatible edit/chord dispatcher (used by Official Skydive real-time mode and
     * advanced keyboard navigation). Never uses the clipboard or retries uncertain edits.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun applySkydiveEdit(
        service: AccessibilityService,
        windowId: Int,
        keyboardOnlyBinding: Binding?,
        params: JSONObject,
        text: String?,
    ): Boolean {
        if (text != null && (text.isEmpty() || text.length > 8192)) return false
        if (keyboardOnlyBinding != null) {
            if (params.optBoolean("require_selection")) return false
            val ime = service.inputMethod ?: return false
            val conn = ime.currentInputConnection ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (isSensitiveInputType(info.inputType)) return false
            if (text != null) {
                conn.commitText(text, 1, null)
            } else {
                val action = resolveNavigationAction(params.getString("key"), info.imeOptions) ?: return false
                conn.performEditorAction(action)
            }
            return true
        }
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (!node.refresh() || node.windowId != windowId || !node.isEnabled || !node.isFocused ||
                !node.isEditable || node.isPassword || isSensitiveInputType(node.inputType)
            ) return false
            val ime = service.inputMethod
            val info = ime?.currentInputEditorInfo
            if (info != null && (info.packageName != node.packageName?.toString() || isSensitiveInputType(info.inputType))) {
                return false
            }
            val conn = if (info != null && ime.currentInputStarted) ime.currentInputConnection else null
            val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
            val start = minOf(node.textSelectionStart, node.textSelectionEnd)
            val end = maxOf(node.textSelectionStart, node.textSelectionEnd)
            if (params.optBoolean("require_selection")) {
                if (params.optBoolean("after_delete")) {
                    if (existing.isNotEmpty()) return false
                } else if (existing.isEmpty() || start != 0 || end != existing.length) {
                    return false
                }
            }
            if (text != null) {
                if (conn != null) {
                    conn.commitText(text, 1, null)
                    return true
                }
                if (start < 0 || end > existing.length || (node.text == null && end != 0)) return false
                val result = existing.replaceRange(start, end, text)
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
                })
                if (ok && end < existing.length) {
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
                    })
                }
                return ok
            }
            val chord = params.getString("key")
            if (chord == "ctrl+a") {
                if (existing.isEmpty()) return false
                if (conn != null) {
                    conn.performContextMenuAction(android.R.id.selectAll)
                    return true
                }
                return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
                })
            }
            if (conn == null || info == null) return false
            if (chord.equals("tab", ignoreCase = true)) {
                val action = resolveNavigationAction(chord, info.imeOptions) ?: return false
                conn.performEditorAction(action)
                return true
            }
            val keyLower = chord.substringAfterLast('+').lowercase()
            if (keyLower == "enter" || keyLower == "return") {
                val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
                if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                    conn.performEditorAction(action)
                    return true
                }
            }
            val code = resolveKeyCode(chord) ?: run {
                if (!chord.matches(Regex("[a-zA-Z0-9]"))) return false
                conn.commitText(chord, 1, null)
                return true
            }
            val meta = (if ("ctrl+" in chord.lowercase()) KeyEvent.META_CTRL_ON else 0) or
                (if ("shift+" in chord.lowercase()) KeyEvent.META_SHIFT_ON else 0)
            val now = SystemClock.uptimeMillis()
            conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
            conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta))
            return true
        } finally {
            runCatching { node.recycle() }
        }
    }
}
