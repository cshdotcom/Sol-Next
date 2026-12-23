// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.os.SolOsAccessibilityService
import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/** The parser, live guard and both display implementations share the same allowlist. */
internal object SkydiveInput {
    fun key(raw: String): String? = when (val k = raw.trim().lowercase()) {
        "ctrl+a", "cmd+a", "select_all" -> "select_all"
        "ctrl+c", "cmd+c", "copy" -> "copy"
        "ctrl+x", "cmd+x", "cut" -> "cut"
        "ctrl+v", "cmd+v", "paste" -> "paste"
        "ctrl+z", "cmd+z", "undo" -> "undo"
        "ctrl+shift+z", "cmd+shift+z", "ctrl+y", "cmd+y", "redo" -> "redo"
        "esc", "escape", "browser_back", "browserback", "alt+left", "back" -> "back"
        "app_switch", "recents" -> "recents"
        "return", "enter" -> "enter"
        "delete" -> if (raw.trim() == "Delete") "forward_delete" else "backspace"
        "forward_delete", "forwarddelete" -> "forward_delete"
        "arrowup", "arrowdown", "arrowleft", "arrowright" -> k.removePrefix("arrow")
        "home", "spotlight", "search", "send", "go", "done", "backspace", "clear",
        "tab", "up", "down", "left", "right", "space" -> k
        else -> null
    }

    /** Reject opaque, relative and ambiguous browser intents before either launch path. */
    fun safeUrl(raw: String): String? {
        if (raw.length > 2048 || raw.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return null
        val value = raw.trim()
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return null
        val authority = uri.rawAuthority ?: return null
        if (authority.isBlank() || '@' in authority || '%' in authority || authority.endsWith(':')) return null
        if (value.toHttpUrlOrNull() == null) return null
        return scheme + value.substring(uri.scheme.length)
    }

    data class Stroke(val code: Int, val meta: Int = 0)

    /** Only the six exact combinations below are accepted by the virtual display helper. */
    fun shortcut(key: String): Stroke? = when (key) {
        "select_all" -> Stroke(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
        "copy" -> Stroke(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
        "cut" -> Stroke(KeyEvent.KEYCODE_X, KeyEvent.META_CTRL_ON)
        "paste" -> Stroke(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON)
        "undo" -> Stroke(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        "redo" -> Stroke(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
        else -> null
    }

    fun stroke(key: String): Stroke? = when (key) {
        "enter", "search", "send", "go", "done" -> Stroke(KeyEvent.KEYCODE_ENTER)
        "backspace" -> Stroke(KeyEvent.KEYCODE_DEL)
        "forward_delete" -> Stroke(KeyEvent.KEYCODE_FORWARD_DEL)
        "tab" -> Stroke(KeyEvent.KEYCODE_TAB)
        "space" -> Stroke(KeyEvent.KEYCODE_SPACE)
        "up" -> Stroke(KeyEvent.KEYCODE_DPAD_UP)
        "down" -> Stroke(KeyEvent.KEYCODE_DPAD_DOWN)
        "left" -> Stroke(KeyEvent.KEYCODE_DPAD_LEFT)
        "right" -> Stroke(KeyEvent.KEYCODE_DPAD_RIGHT)
        else -> shortcut(key)
    }

    suspend fun pressVirtual(vd: SolVirtualDisplay, raw: String, canAct: () -> Boolean): Boolean {
        val key = key(raw) ?: return false
        fun current() = canAct() && vd.displayId > 0 && vd.aliveCached && !vd.isSecureProtected
        if (!current()) return false
        return when (key) {
            "back" -> vd.injectBack()
            "home", "spotlight" -> vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                (current() && vd.injectHome())
            "recents" -> vd.injectKey(KeyEvent.KEYCODE_APP_SWITCH)
            else -> vd.withSkydiveInputFocus {
                if (!current()) return@withSkydiveInputFocus false
                if (key == "clear" || shortcut(key) != null) {
                    vd.performEditingShortcut(key)
                } else {
                    val code = stroke(key)?.code ?: return@withSkydiveInputFocus false
                    vd.injectKey(code)
                }
            }
        }
    }

    fun pressDefault(
        access: SolOsAccessibilityService, raw: String, windowId: Int, pkg: String,
        binding: SolA11yImeInjector.Binding?, openAppDrawer: () -> Boolean,
    ): Boolean {
        val key = key(raw) ?: return false
        return when (key) {
            "back" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "spotlight" -> openAppDrawer()
            "recents" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            else -> SolA11yImeInjector.pressSkydiveKey(access, windowId, pkg, binding, key)
        }
    }
}
