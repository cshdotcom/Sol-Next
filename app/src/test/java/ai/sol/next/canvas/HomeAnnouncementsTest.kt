// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class HomeAnnouncementsTest {
    private val row = """{"id":"first","title":"通知 · Notice","zh":"已修复","en":"Restored","start":"2026-12-26T16:04:23Z","end":"2027-01-02T16:00:00Z"}"""
    private fun feed(rows: String) = AnnouncementFeed.parse("""{"schema":1,"notices":[$rows]}""")
    private val start = OffsetDateTime.parse("2026-12-27T00:04:23+08:00").toInstant().toEpochMilli()
    private val end = OffsetDateTime.parse("2027-01-03T00:00:00+08:00").toInstant().toEpochMilli()

    @Test fun boundariesAcrossTimeZones() {
        val f = feed(row)
        assertNull(f.next(start - 1) { false })
        assertEquals("已修复", f.next(start) { false }?.zh)
        assertEquals("Restored", f.next(end - 1) { false }?.en)
        assertNull(f.next(end) { false })
    }

    @Test fun acknowledgeByIdEvenAfterTextChange() {
        assertNull(feed(row.replace("Restored", "Fixed")).next(start) { it == "first" })
        val both = feed(row + "," + row.replace("first", "second"))
        assertEquals("second", both.next(start) { it == "first" }?.id)
        assertNull(both.next(start) { true })
    }

    @Test fun restoredServiceMessageStaysWithdrawnAcrossUpgradesAndRefreshes() {
        val stale = row.replace("first", "model_recovery_20261226")
        assertNull(feed(stale).next(start) { false })
        val refreshed = feed(stale.replace("Restored", "Updated") + "," + row)
        assertEquals("first", refreshed.next(start) { false }?.id)
        assertNull(refreshed.next(start) { it == "first" })
    }

    @Test fun withdrawalIsAValidEmptyFeed() {
        assertNull(feed("").next(start) { false })
    }

    @Test fun rejectMalformedOrOversizedNotices() {
        for (v in listOf("$row,$row", row.replace("first", " "), row.replace("已修复", ""),
            row.replace("Restored", "x".repeat(2001)), row.replace("2027", "2025"),
            row.replace("first", "a/b"), row.dropLast(1) + ""","url":"https://example.org"}""")) {
            assertTrue(runCatching { feed(v) }.isFailure)
        }
        assertTrue(runCatching { feed(" ".repeat(16385)) }.isFailure)
        assertTrue(runCatching { AnnouncementFeed.parse("""{"schema":2,"notices":[]}""") }.isFailure)
    }
}
