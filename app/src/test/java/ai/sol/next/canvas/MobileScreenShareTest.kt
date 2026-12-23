// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class MobileScreenShareTest {
    private val owner = "a" to 20L

    @Test fun onlyTheUnlockedOriginatingLoginAndTicketCanShare() {
        val consent = MobileShareConsent<String>(7, owner)
        assertTrue(consent.valid(7, owner, true))
        assertFalse(consent.valid(7, owner, true, controlling = true))
        assertFalse(consent.valid(8, owner, true))
        assertFalse(consent.valid(7, owner, false))
        assertFalse(consent.valid(7, null, true))
        assertFalse(consent.valid(7, "b" to 20L, true))
        assertFalse(consent.valid(7, "a" to 21L, true))
        assertFalse(MobileShareConsent<String>(0, owner).valid(0, owner, true))
    }

    @Test fun oneResultStartsExactlyOneProjectionAndCannotBeReplayed() {
        val consent = MobileShareConsent<String>(7, owner)
        assertNull(consent.consume())
        assertFalse(consent.publish())
        assertTrue(consent.approve("first"))
        assertFalse(consent.approve("other"))
        assertFalse(consent.publish())
        assertEquals("first", consent.consume())
        assertNull(consent.consume())
        assertTrue(consent.publish())
        assertFalse(consent.publish())
        assertFalse(consent.approve("replay"))
        assertTrue(consent.valid(7, owner, true))
        consent.close()
        assertFalse(consent.valid(7, owner, true))
    }

    @Test fun cancellationInvalidatesPendingAndInFlightGrants() {
        for (stage in 0..2) {
            val consent = MobileShareConsent<String>(7, owner)
            if (stage >= 1) consent.approve("permission")
            if (stage >= 2) consent.consume()
            consent.close()
            consent.close()
            assertNull(consent.consume())
            assertFalse(consent.publish())
            assertFalse(consent.approve("late result"))
            assertFalse(consent.valid(7, owner, true))
        }
    }

    @Test fun resizeUsesTheSelectedContentAspectAndNeverUpscales() {
        assertEquals(MobileShareSize(720, 1600), MobileShareSize.fit(1080, 2400))
        assertEquals(MobileShareSize(1600, 720), MobileShareSize.fit(2400, 1080))
        assertEquals(MobileShareSize(640, 480), MobileShareSize.fit(640, 480))
        assertTrue(runCatching { MobileShareSize.fit(0, 10) }.isFailure)
    }

    @Test fun rgbaRowPaddingAndBufferOffsetsStayOutOfTheImage() {
        // The last row does not have to contain padding. The sentinel bytes must never be copied.
        val source = ByteBuffer.wrap(byteArrayOf(99, 1, 2, 3, 4, 93, 94, 95, 96, 5, 6, 7, 8))
        source.position(1)
        val result = sharePixels(source, width = 1, height = 2, rowStride = 8)
        assertEquals(8, result.remaining())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), ByteArray(8).also { result.get(it) })
        assertEquals(1, source.position())
        assertTrue(runCatching { sharePixels(source, 1, 2, 3) }.isFailure)
        assertTrue(runCatching { sharePixels(source, 1, 2, 9) }.isFailure)
        assertTrue(runCatching { sharePixels(source, 1, 3, Int.MAX_VALUE) }.isFailure)
    }

    @Test fun tightlyPackedRgbaCanBeReadWithoutACopy() {
        val source = ByteBuffer.allocateDirect(12)
        source.position(4)
        val result = sharePixels(source, 2, 1, 8)
        assertTrue(result.isDirect)
        assertEquals(8, result.remaining())
        assertEquals(4, source.position())
    }

    @Test fun blackProtectionFramesStayUnavailableRegardlessOfAlphaAndTrailingData() {
        val data = ByteBuffer.wrap(byteArrayOf(0, 0, 0, -1, 0, 0, 0, 0, 99, 99, 99, 99))
        val pixels = sharePixels(data, 2, 1, 8)
        assertFalse(hasShareContent(pixels))
        pixels.put(6, 1.toByte())
        assertTrue(hasShareContent(pixels))
        assertEquals(0, pixels.position())
    }
}
