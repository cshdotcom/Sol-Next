// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SkydiveEditorSafetyTest {
    private val draft = SkydiveVirtualCore.UiItem(
        1, "input", "原稿", "", "draft", "EditText", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = true, editable = true, checkable = false, checked = false,
        scrollable = false, focused = true, isPassword = false, isWebView = false,
    )

    @Test fun coordinateFocusCanSkipOnlyAProvenAlreadyFocusedEditor() {
        fun focused(field: SkydiveVirtualCore.UiItem) =
            SkydiveFeedback.focusedHit(listOf(field), listOf(field), null, 50, 20)
        assertTrue(focused(draft))
        assertFalse(focused(draft.copy(focused = false)))
        assertFalse(focused(draft.copy(enabled = false)))
        assertFalse(focused(draft.copy(isPassword = true)))
        assertFalse(focused(draft.copy(role = "ocr")))
        val send = draft.copy(id = 2, label = "发送", editable = false, focused = false)
        assertFalse(SkydiveFeedback.focusedHit(listOf(draft, send), listOf(draft, send), null, 50, 20))
        val second = draft.copy(id = 2, resId = "another", nt = 400, nb = 440)
        assertFalse(SkydiveFeedback.focusedHit(listOf(draft, second), listOf(draft), null, 50, 20))
    }

    @Test fun repeatedResourceIdCannotRedirectFocusToAnotherRow() {
        val moved = draft.copy(id = 2, nt = 400, nb = 440, ny = 420)
        val old = draft.copy(focused = false)
        fun resolve(vararg fields: SkydiveVirtualCore.UiItem) =
            SkydiveFeedback.resolveEditor(fields.toList(), old, 50, 20, allowDirect = true)
        assertSame(moved, resolve(moved))
        assertNull(resolve(old, moved))
        assertNull(resolve(old.copy(resId = "other"), moved))
        assertNull(resolve(old.copy(nt = 140, nb = 180), moved))
        assertNull(resolve(moved.copy(enabled = false)))
        assertNull(resolve(draft, old.copy(id = 3)))
        assertSame(old, resolve(old, moved.copy(focused = false, resId = "other")))
    }

    @Test fun whitespaceOnlyEditMustChangeTheActualValueBeforeSubmit() = runTest {
        val paragraph = "一段内容".repeat(24)
        for ((old, target) in listOf("  内容 " to "内容", "　　$paragraph" to paragraph)) {
            for (after in listOf(old, target)) {
                var writes = 0
                val result = SkydiveActionPolicy.verifyText(target, clear = true, read = {
                    if (writes == 0) old else after
                }) { _, _, _ -> writes++; true }
                assertEquals(after == target, result.changed)
                assertEquals(1, writes)
            }
        }
    }

    @Test fun onlyOneReadOnlyRecoveryAfterAcceptedWriteAndMissingNode() = runTest {
        for (after in listOf("原稿新字", "原稿新", " 原稿新字 ", null)) {
            var writes = 0
            var recoveries = 0
            val start = testScheduler.currentTime
            val result = SkydiveActionPolicy.verifyText("新字", clear = false,
                read = { if (writes == 0) "原稿" else null },
                recoverBoundRead = { expected ->
                    assertEquals("原稿新字", expected)
                    recoveries++
                    delay(8)
                    after
                },
            ) { _, _, _ -> writes++; true }
            assertEquals(after == "原稿新字", result.changed)
            assertEquals(1, writes)
            assertEquals(1, recoveries)
            assertEquals(8L, testScheduler.currentTime - start)
        }
    }

    @Test fun noRecoveryOnRejectedDispatchOrObservedPartialEdit() = runTest {
        for (accepted in listOf(true, false)) {
            var writes = 0
            val result = SkydiveActionPolicy.verifyText("内容", clear = true,
                read = { if (writes == 0) "" else if (accepted) "内" else null },
                recoverBoundRead = { error("no receipt allowed") },
            ) { _, _, _ -> writes++; accepted }
            assertFalse(result.changed)
            assertEquals(1, writes)
        }
    }
}
