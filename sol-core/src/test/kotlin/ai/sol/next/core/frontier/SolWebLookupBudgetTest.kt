package ai.sol.next.core.frontier

import org.junit.Assert.assertEquals
import org.junit.Test

class SolWebLookupBudgetTest {
    @Test
    fun priorAutomaticSearchLeavesOnlyTwoDistinctFollowUps() {
        val budget = SolWebLookupBudget(
            initialSearchAlreadyDone = true,
            initialSearchQuery = "Hotel Chongqing 2026-12-26",
        )

        assertEquals(SolWebLookupBudget.Claim.DUPLICATE, budget.claimSearch("hotel-chongqing 2026 12 26"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("佳宇英皇 OTA 报价"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("hotel official availability"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimSearch("携程 同程 实时房价"))
    }

    @Test
    fun failedInitialSearchStillConsumesOneSearchCall() {
        val budget = SolWebLookupBudget(initialSearchAlreadyDone = true)

        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("different OTA query"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimSearch("official hotel rates"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimSearch("third follow-up"))
    }

    @Test
    fun expiredTurnRejectsSearchAndFetchImmediately() {
        val budget = SolWebLookupBudget(maxDurationMs = 0L)

        assertEquals(SolWebLookupBudget.Claim.TIME_LIMIT_REACHED, budget.claimSearch("hotel rates"))
        assertEquals(SolWebLookupBudget.Claim.TIME_LIMIT_REACHED, budget.claimFetch("https://example.com/room"))
        assertEquals(0L, budget.remainingMillis())
    }

    @Test
    fun pageReadsAreDeduplicatedAndCapped() {
        val budget = SolWebLookupBudget(maxFetchCalls = 2)

        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimFetch("https://example.com/room?date=2026-12-26&utm_source=search"))
        assertEquals(SolWebLookupBudget.Claim.DUPLICATE, budget.claimFetch("http://www.EXAMPLE.com/room/?utm_campaign=travel&date=2026-12-26#details"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, budget.claimFetch("https://example.com/terms"))
        assertEquals(SolWebLookupBudget.Claim.LIMIT_REACHED, budget.claimFetch("https://example.com/reviews"))
    }
}
