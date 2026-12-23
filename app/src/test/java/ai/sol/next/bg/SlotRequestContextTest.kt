// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SlotRequestContextTest {
    @Test fun parallelTasksOwnTheirTurnSettingsAndUseOneSnapshotForTheLifetimeOfTheJob() {
        val a = SlotRequestContext("a@12", "xhigh", "low")
        val b = SlotRequestContext("a@12", "none", "high")
        val c = SlotRequestContext("b@3", null, "medium")
        val d = SlotRequestContext("a@12", "bogus", "high")
        assertEquals(listOf("max","none","medium","high"), listOf(a,b,c,d).map { it.effort })
        assertTrue(a.matches("a",12L))
        assertFalse(c.matches("a",12L))
    }

    @Test fun oldLoginMustNotAuthorizeNewWorkOrLateResponses() {
        val c = SlotRequestContext("u@20", "high", "low")
        assertFalse(c.matches("u",21L))
        assertFalse(c.matches(null,null))
        assertFalse(c.matches("other",20L))
        assertTrue(c.matches("u",20L))
    }
}
