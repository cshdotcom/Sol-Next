// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobileCommunityCountsTest {
    private val now = 1_799_000_000_000L
    private fun parse(n: String, time: Long = now) =
        MobileCommunityCounts.parse("""{"downloads":$n,"updatedAt":$time}""", now)

    @Test fun displaysExactTotalWithRepeatDownloads() {
        assertEquals(6462L, parse("6462")?.downloads)
        assertEquals(0L, parse("0")?.downloads)
    }
    @Test fun rejectsInvalidOrStaleCounters() {
        for (n in listOf("-1", "0.5", "null", "true", "9007199254740992")) assertNull(parse(n))
        assertNull(parse("44", now - 901_000))
        assertNull(parse("23", now + 301_000))
        assertNull(MobileCommunityCounts.parse("x".repeat(513), now))
    }
}
