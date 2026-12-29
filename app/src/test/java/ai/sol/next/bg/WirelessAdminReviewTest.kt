// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class WirelessAdminReviewTest {
    @Test fun needsNewPairAndLiveConnectionAndIsConsumedBeforeOpeningSettings() {
        val review = WirelessAdminReview()
        review.connected(1)
        assertNull(review.ready.value)
        review.paired(2)
        assertNull(review.ready.value)
        review.connected(3)
        assertEquals(2L, review.ready.value)
        assertTrue(review.take(2, 4))
        review.connected(5)
        assertFalse(review.take(2, 6))
        assertNull(review.ready.value)
    }

    @Test fun oldCallbacksCannotConsumeNewRequestAndExpiryOrRevocationCancels() {
        val review = WirelessAdminReview()
        review.paired(1)
        review.connected(2)
        review.paired(3)
        review.connected(4)
        assertFalse(review.take(1, 5))
        assertTrue(review.take(3, 6))
        review.paired(7)
        review.connected(8)
        review.clear()
        assertFalse(review.take(7, 9))
        review.paired(11)
        review.connected(300_012)
        assertNull(review.ready.value)
        review.paired(310_000)
        review.connected(310_001)
        assertFalse(review.take(310_000, 610_001))
    }
}
