// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class ConversationPreviewTest {
    private val mine = MobileScreen(12, "v1", false)
    private val other = MobileScreen(13, "v2", true)
    private val free = MobileScreen(14, "v3", false)
    private val screens = listOf(other, free, mine)

    @Test fun foreignRevealAndSavedSelectionDoNotDisplaceBoundScreen() {
        val visible = conversationPreview(screens, "v1", "v2", null, null, 7L to "v2") { it != "v2" }
        assertEquals(listOf(free, mine), visible.screens)
        assertNull(visible.reveal)
        assertEquals(mine, conversationPreviewTarget(visible.screens, other.key, visible.preferred))
        assertEquals(free, conversationPreviewTarget(visible.screens, free.key, visible.preferred))
    }

    @Test fun threadlessPreviewCannotOfferAnOccupiedScreen() {
        val visible = conversationPreview(screens, null, "v1", null, null, 8L to "v2") { it == "v3" }
        assertEquals(listOf(free), visible.screens)
        assertNull(visible.preferred)
        assertNull(visible.reveal)
    }

    @Test fun sessionAliasStillChecksPoolOwnership() {
        val session = other.copy(slotId = null)
        val independent = MobileScreen(88, null, false)
        val visible = conversationPreview(listOf(session, independent), null, null, null, null, null,
            slotForDisplay = { if (it == other.displayId) other.slotId else null }) { it != "v2" }
        assertEquals(listOf(independent), visible.screens)
    }

    @Test fun sameScreenBindingCanArriveAfterTheReveal() {
        val event = 9L to "v1"
        val before = conversationPreview(screens, null, null, null, null, event) { true }
        val after = conversationPreview(screens, "v1", null, null, null, event) { true }
        assertNull(before.reveal)
        assertEquals(event, after.reveal)
        assertEquals(mine, conversationPreviewTarget(after.screens, null, after.preferred))
    }

    @Test fun missingDisplayNeverFallsBackToAnotherApp() {
        val pending = conversationPreview(listOf(other, free), "v1", null, null, null, 9L to "v1") { true }
        assertTrue(pending.screens.isEmpty())
        assertNull(pending.reveal)
    }

    @Test fun voiceAndSharedScreenKeepTheirOwnTarget() {
        val voice = conversationPreview(screens, "v1", null, "v3", null, 10L to "v3") { it != "v2" }
        assertEquals(free, conversationPreviewTarget(voice.screens, null, voice.preferred))
        assertEquals(10L to "v3", voice.reveal)
        val shared = conversationPreview(screens, "v1", null, null, "v3", 11L to "v1") { it != "v2" }
        assertEquals("v3", shared.preferred)
        assertNull(shared.reveal)
    }
}
