// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class CliDisplayScopeTest {
    private val current = UiSnapshot(1L, displayId = 7, pkg = "app.example")

    @Test fun onlyIdenticalValidatedFieldsCanSkipDuplicateScanWithinSameRead() {
        val scope = CliDisplayScope(7, current.pkg, false, inspect = { CliDisplayScope.Read.NATIVE })
        val nodes = mutableListOf(ai.sol.next.core.agent.UiElement(1, "text", "入口",
            bounds = ai.sol.next.core.agent.UiBounds(1, 1, 99, 99)))
        val page = current.copy(elements = nodes)
        assertFalse(scope.sameNative(page))
        scope.inspectNative(page)
        assertTrue(scope.sameNative(page.copy(frameDHash = "abcdef")))
        assertFalse(scope.sameNative(page.copy(snapshotId = 2L)))
        assertFalse(scope.sameNative(page.copy(ocrSummary = "验证码")))
        assertFalse(scope.sameNative(page.copy(activity = "Login")))
        assertFalse(scope.sameNative(page.copy(displayId = 0)))
        nodes[0] = nodes[0].copy(value = "密码")
        assertFalse(scope.sameNative(page))
        nodes[0] = nodes[0].copy(value = "")
        scope.blockRead()
        assertFalse(scope.sameNative(page))
    }

    @Test fun missingTreeStillAllowsOneScopedVisualRead() {
        val scope = CliDisplayScope(7, current.pkg, false, inspect = { CliDisplayScope.Read.VISUAL })
        assertTrue(scope.acceptsTree(null))
        assertNull(scope.read)
        assertEquals(CliDisplayScope.Read.VISUAL, scope.inspectNative(current))
        assertTrue(scope.acceptsTree(current.copy(snapshotId = 2L)))
    }

    @Test fun foreignOrRefusedTreeCannotBeClassifiedOrRetried() {
        for (page in listOf(
            current.copy(snapshotId = 0L),
            current.copy(pkg = "other.example"),
            current.copy(displayId = 0),
            current.copy(displayId = 8),
        )) {
            val scope = CliDisplayScope(7, current.pkg, true, inspect = { error("unexpected OCR request") })
            assertFalse(scope.acceptsTree(page))
            assertEquals(CliDisplayScope.Read.BLOCKED, scope.inspectNative(page))
            assertEquals(CliDisplayScope.Read.BLOCKED, scope.inspectNative(current))
            assertFalse(scope.acceptsTree(null))
            assertFalse(scope.accepts(true, 7, false))
        }
    }

    @Test fun rejectionAfterNativeInspectionCancelsVisualReadAndClick() {
        val scope = CliDisplayScope(7, current.pkg, true,
            inspect = { CliDisplayScope.Read.VISUAL }, authorizeClick = { error("unexpected dispatch") })
        assertEquals(CliDisplayScope.Read.VISUAL, scope.inspectNative(current))
        scope.blockRead()
        scope.blockRead()
        assertEquals(CliDisplayScope.Read.BLOCKED, scope.read)
        assertFalse(scope.acceptsTree(current))
        assertFalse(scope.claimClick())
        assertFalse(scope.claimClick())
    }

    @Test fun rejectionWithoutClassifierDoesNotPoisonAnotherAcquisition() {
        val blocked = CliDisplayScope(7, current.pkg, false)
        blocked.blockRead()
        assertEquals(CliDisplayScope.Read.BLOCKED, blocked.inspectNative(current))
        val other = CliDisplayScope(7, current.pkg, false)
        assertNull(other.inspectNative(current))
        assertTrue(other.acceptsTree(current))
    }
}
