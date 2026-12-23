// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class CliProgressHintsTest {
    @Test fun distinguishesOrdinaryBackNavigationFromRepeatedSwitching() {
        val h = CliProgressHints()
        for (x in listOf(1L, 2L, 1L)) assertEquals("", h.record(x))
        assertTrue("view_hint=cycle" in h.record(2L))
        assertEquals("", h.record(3L))
        h.clear()
        assertEquals("", h.record(3L))
    }
    @Test fun advanceAndTakeoverInvalidateRepetition() {
        val h = CliProgressHints()
        assertEquals("", h.record(0))
        assertTrue("unchanged" in h.record(0))
        assertTrue("repeats=2" in h.record(0))
        assertEquals("", h.record(1))
        assertFalse("repeats=2" in h.record(1))
        h.clear()
        assertEquals("", h.record(1))
    }
}
