package ai.sol.next.personal
import org.junit.Assert.*
import org.junit.Test
class EventRegionTest {
    @Test fun aRegionMustBeLeftBeforeReturningAndDriftDoesNotRetrigger() {
        assertNull(SolEventRules.region(null,300f))
        assertEquals(true,SolEventRules.region(true,310f))
        assertEquals(false,SolEventRules.region(false,310f))
        assertEquals(false,SolEventRules.region(true,480f))
        assertEquals(true,SolEventRules.region(false,170f))
    }
}
