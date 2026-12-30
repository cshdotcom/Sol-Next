// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobileCameraDraftTest {
    @Test fun cameraOnlyForJpegCapablePickers() {
        for (type in listOf("", "*/*", ".jpg", "image/*", " image/JPEG ", "image/png,.jpeg"))
            assertTrue(MobileCameraDraft.accepts(listOf(type)))
        for (type in listOf("image/png", "application/pdf", "video/*", ".txt", "image/jpegx"))
            assertFalse(MobileCameraDraft.accepts(listOf(type)))
        assertTrue(MobileCameraDraft.accepts(emptyList()))
    }

    @Test fun cameraNeverMovesAcrossConversationsOrDocuments() {
        assertTrue(MobileCameraDraft.sameDestination("/thread/a", "/thread/a", 2, 2))
        assertFalse(MobileCameraDraft.sameDestination("/thread/a", "/thread/b", 2, 2))
        assertFalse(MobileCameraDraft.sameDestination("/thread/a", "/thread/a", 2, 3))
        assertFalse(MobileCameraDraft.sameDestination("", "", 2, 2))
        assertFalse(MobileCameraDraft.sameDestination("/", null, 2, 2))
    }
}
