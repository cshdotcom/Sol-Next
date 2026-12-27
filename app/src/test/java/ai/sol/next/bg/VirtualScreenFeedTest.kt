// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class VirtualScreenFeedTest {
    @Test fun liveTextCarriesLatestRegionEvenWithoutImage() {
        val feed = VirtualScreenFeed()
        val token = feed.open("thread", 20L, 10)
        val grid = ByteArray(64)
        feed.sample(20, 10, grid)
        grid[0] = 90
        grid[1] = 90
        feed.sample(400, 11, grid)
        feed.sample(401, 10, ByteArray(64))
        val text = checkNotNull(feed.report(token, 500, 11, 400, false))
        assertTrue("image=none" in text && "age_ms=100" in text)
        assertTrue(text, "last_visual_change=11" in text && "[0,0..250,125]" in text)
        assertTrue("watch_ms" in SkydiveVirtualCore.mcpSchema())
        assertNull(feed.report(token, 510, 10, 400, true))
    }

    @Test fun accountSwitchTakeoverAndExpiryEndPreviousObservation() {
        val feed = VirtualScreenFeed()
        val a = feed.open("a", 1, 2)
        feed.sample(2, 2, ByteArray(64))
        assertEquals(a, feed.open("a", 2000, 2))
        val b = feed.open("b", 2001, 2)
        assertNull(feed.report(a, 2001, 2, 0, true))
        assertFalse("delta=" in feed.report(b, 2001, 2, 0, false)!!)
        feed.clear()
        assertNull(feed.report(b, 2002, 2, 0, true))
        val c = feed.open("b", 3000, 3)
        assertNull(feed.report(c, 18000, 3, 0, true))
    }

    @Test fun twelveLongStepsOutliveTheObservationWindowAndReturnToShortRetention() {
        val feed = VirtualScreenFeed()
        val ticket = feed.open("thread", 0, 1, operation = true)
        assertEquals(ticket, feed.open("thread", 1_000, 1))
        assertTrue(feed.active(16_000))
        for (i in 1L..12L) {
            val now = i * 16_000
            assertTrue(feed.nextStep(ticket, now))
            feed.sample(now, i, ByteArray(64) { (i * 15).toByte() })
        }
        val text = checkNotNull(feed.report(ticket, 192_005, 12, 192_000, true))
        assertTrue(text, "frame=12 age_ms=5 image=attached" in text && "last_visual_change=12" in text)
        feed.finish(ticket, 192_005)
        assertTrue(feed.valid(ticket, 207_004))
        assertFalse(feed.valid(ticket, 207_005))
    }

    @Test fun lateContinuationCannotReviveAnExpiredOrHandedOffBatch() {
        val feed = VirtualScreenFeed()
        val a = feed.open("a", 10, 1, operation = true)
        assertTrue(feed.valid(a, 120_009))
        assertFalse(feed.nextStep(a, 120_010))
        assertNull(feed.report(a, 120_010, 2, 120_000, true))
        val b = feed.open("a", 120_011, 2, operation = true)
        feed.clear()
        val c = feed.open("a", 120_012, 2, operation = true)
        assertFalse(feed.nextStep(b, 120_013))
        feed.finish(b, 120_014)
        assertTrue(feed.valid(c, 140_000))
        val observer = feed.open("other", 140_000, 2)
        assertFalse(feed.nextStep(c, 140_001))
        assertNull(feed.report(c, 140_002, 2, 140_001, true))
        assertFalse(feed.valid(observer, 155_000))
    }

    @Test fun frameResetBeforeFirstSampleAlsoRevokesTheOldTicket() {
        val feed = VirtualScreenFeed()
        val old = feed.open("a", 1, 200, operation = true)
        val new = feed.open("a", 2, 1)
        assertFalse(feed.nextStep(old, 3))
        assertNotNull(feed.report(new, 4, 1, 2, false))
        assertFalse(feed.valid(new, 15_002))
    }

    @Test fun displaySelectionCannotFallBackToUnrelatedScreen() {
        val screens = listOf("a" to 1, "b" to 2)
        assertNull(VirtualScreenFeed.select("3", "b", screens))
        assertNull(VirtualScreenFeed.select("", null, screens))
        assertNull(VirtualScreenFeed.select("", "gone", screens.take(1)))
        assertEquals("b", VirtualScreenFeed.select("2", "a", screens))
        assertEquals("a", VirtualScreenFeed.select("", "a", screens))
        assertEquals("a", VirtualScreenFeed.select("", null, screens.take(1)))
    }

    @Test fun rapidUpdatesAreBoundedAndPreserveNewest() {
        val feed = VirtualScreenFeed()
        val a = feed.open("session", 1, 1)
        for (i in 1L..360L) feed.sample(i * 33, i, ByteArray(64) { ((i % 2) * 100).toByte() })
        val text = feed.report(a, 11900, 360, 11880, true)!!
        assertTrue(text, "image=attached" in text && "last_visual_change=360" in text)
        assertEquals(4, text.lines().count { " delta=" in it })
    }
}
