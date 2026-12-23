// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.CliSingleInput
import ai.sol.next.bg.editorFingerprint
import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class SkydiveInputTest {
    @Test fun onlyOfficialEditingChordsProduceControlEvents() {
        val keys = mapOf("select_all" to KeyEvent.KEYCODE_A, "copy" to KeyEvent.KEYCODE_C,
            "cut" to KeyEvent.KEYCODE_X, "paste" to KeyEvent.KEYCODE_V,
            "undo" to KeyEvent.KEYCODE_Z, "redo" to KeyEvent.KEYCODE_Z)
        for ((name, code) in keys) {
            val meta = KeyEvent.META_CTRL_ON or (if (name == "redo") KeyEvent.META_SHIFT_ON else 0)
            assertEquals(name, SkydiveInput.Stroke(code, meta), SkydiveInput.shortcut(name))
            assertEquals(SkydiveInput.shortcut(name), SkydiveInput.stroke(name))
        }
        for (raw in listOf("ctrl+w", "ctrl+alt+delete", "ctrl+shift+v", "ctrl+", "volume_up", "power", "")) {
            assertNull(raw, SkydiveInput.key(raw))
            assertNull(raw, SkydiveInput.shortcut(raw))
        }
    }

    @Test fun navigationAndSubmitNeverCarryAnEditingModifier() {
        val codes = mapOf("enter" to KeyEvent.KEYCODE_ENTER, "search" to KeyEvent.KEYCODE_ENTER,
            "send" to KeyEvent.KEYCODE_ENTER, "backspace" to KeyEvent.KEYCODE_DEL,
            "delete" to KeyEvent.KEYCODE_DEL, "forward_delete" to KeyEvent.KEYCODE_FORWARD_DEL,
            "tab" to KeyEvent.KEYCODE_TAB, "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT, "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN)
        for ((name, code) in codes) {
            val key = requireNotNull(SkydiveInput.key(name))
            assertEquals(name, SkydiveInput.Stroke(code), SkydiveInput.stroke(key))
            assertNull(SkydiveInput.shortcut(key))
        }
    }

    @Test fun browserIntentKeepsTheWholeResourceAndRejectsAmbiguousAuthorities() {
        val resource = "example.org/path?q=hello%20world&lang=zh#part"
        assertEquals("https://" + resource, SkydiveInput.safeUrl(" HTTPS://" + resource + " "))
        for (invalid in listOf("javascript:alert(1)", "file:///tmp/x", "data:text/html,hello", "//example.org",
            "http:host", "https:///bad", "https://no:99999", "http://x:xx", "https://@x", "https://u:p@host/",
            "https://x\\bad", "https://host\nmore", "https://x%2fy", "https://x/" + "a".repeat(2048))) {
            assertNull(invalid, SkydiveInput.safeUrl(invalid))
        }
    }

    @Test fun localEditorFingerprintSupportsDisplayZeroWithoutEnablingCliWritesThere() {
        fun fingerprint(display: Int, text: String = "draft") =
            editorFingerprint(display, "app", 7, "1 2 3 4", "Editor", "field", text)
        assertNull(CliSingleInput.editorKey(0, "app", 7, "1 2 3 4", "Editor", "field", "draft"))
        val local = requireNotNull(fingerprint(0))
        assertFalse(local.contains("draft"))
        assertNotEquals(local, fingerprint(0, "changed"))
        assertNotEquals(local, fingerprint(2))
        assertNull(fingerprint(-1))
    }
}
