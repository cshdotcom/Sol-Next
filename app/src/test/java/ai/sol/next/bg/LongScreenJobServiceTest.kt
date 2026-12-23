// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongScreenJobServiceTest {
    private val plan = LongScreenJobPlan()
    private val watchdog = LongScreenJobPlan.WATCHDOG
    private val next = LongScreenJobPlan.NEXT
    private val requests = mutableListOf<Pair<Int, Long?>>()
    private fun record(id: Int, at: Long?): Boolean = requests.add(id to at)

    @Test fun cannotClaimOldRoutinesOrDuplicateOsDelivery() {
        assertFalse(plan.begin(0x501950))
        assertTrue(plan.begin(watchdog))
        assertFalse(plan.begin(watchdog))
        assertTrue(plan.begin(next))
        assertFalse(plan.end(watchdog))
        assertTrue(plan.begin(watchdog))
    }

    @Test fun reschedulingDuringRunOnlyReplacesTheWakeAfterFinishing() {
        assertTrue(plan.begin(next))
        assertTrue(plan.update(100L, ::record))
        assertTrue(plan.update(300L, ::record))
        assertEquals(listOf(watchdog to 100L, watchdog to 300L), requests)
        assertTrue(plan.end(next))
        plan.flush(next, ::record)
        plan.flush(next, ::record)
        assertEquals(3, requests.size)
        assertEquals(next to 300L, requests.last())
    }

    @Test fun cancelDuringBothJobsIsAppliedOncePerFinishedJob() {
        plan.begin(next)
        plan.begin(watchdog)
        plan.update(200L, ::record)
        plan.update(null, ::record)
        assertTrue(requests.isEmpty())
        assertTrue(plan.end(watchdog))
        plan.flush(watchdog, ::record)
        plan.flush(next, ::record)
        assertEquals(listOf(watchdog to null), requests)
        assertTrue(plan.end(next))
        plan.flush(next, ::record)
        assertEquals(listOf(watchdog to null, next to null), requests)
    }

    @Test fun newerScheduleWinsAgainstDelayedCancellation() {
        plan.begin(next)
        plan.update(null, ::record)
        assertTrue(plan.end(next))
        plan.update(999L, ::record)
        plan.flush(next, ::record)
        assertEquals(next to 999L, requests.last())
    }

    @Test fun stillSubmitsTheOtherJobWhenTheFirstFails() {
        assertFalse(plan.update(1_000L) { id, at ->
            record(id, at)
            id != watchdog
        })
        assertEquals(listOf(watchdog to 1_000L, next to 1_000L), requests)
    }
}
