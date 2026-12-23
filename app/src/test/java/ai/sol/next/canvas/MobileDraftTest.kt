// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobileDraftTest {
    @Test fun acceptsOnlyLocalRoutesAndExactLengthDrafts() {
        val draft = MobileDraft()
        val text = "\u0001".repeat(24_000)
        assertTrue(draft.update("/thread/one-A_b", text))
        assertFalse(draft.update("/thread/one-A_b", text + "x"))
        for (route in listOf("", "/thread/", "/thread/..", "/thread/one?x", "/thread/a/b", "https://example.org")) {
            assertFalse(draft.update(route, "wrong"))
        }
        assertEquals("/thread/one-A_b", draft.path)
        assertEquals(text, draft.text)
        assertTrue(MobileDraft.MAX_FRAME >= 6 * text.length + 256)
    }

    @Test fun draftsAreInMemoryAndClearedWhenSentOrSwitchingRoutes() {
        val a = MobileDraft()
        val b = MobileDraft()
        val message = "中文\nquoted \"text\" 👋"
        assertTrue(a.update("/thread/a", message))
        assertEquals("", b.text)
        assertEquals(message, a.text)
        assertTrue(a.update("/thread/a", "\n"))
        assertEquals("", a.text)
        assertTrue(a.update("/", "another"))
        assertTrue(a.update("/thread/b", ""))
        assertEquals("", a.text)
        assertEquals("/thread/b", a.path)
    }
}
