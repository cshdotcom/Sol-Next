package ai.sol.next.canvas

import ai.sol.next.core.net.LiveStats
import org.junit.Assert.*
import org.junit.Test

class TurnUsageBreakdownTest {
    private val labels=TurnUsageText("zh-CN")
    private val stats=LiveStats(1,0,1,false,1200,60,1260,720,0,60.0,0,null,null,200,10.0)
    @Test fun cacheReadsAndHistoryCompressionAreNotAddedToOrSubtractedFromTheReceipt() {
        assertEquals(480L,labels.uncachedInput(stats))
        assertEquals("1260",labels.cells(stats)[2].second)
        assertTrue(labels.primary(stats).contains("1260"))
        assertEquals("480",labels.details(stats).toMap()["未命中缓存的输入"])
        assertEquals(1200L,labels.uncachedInput(stats.copy(cacheRead=0L)))
        assertEquals(0L,labels.uncachedInput(stats.copy(cacheRead=1200L)))
    }
    @Test fun unknownIncompleteOrInconsistentCountersDoNotInventBillableUsage() {
        for(s in listOf(stats.copy(active=1),stats.copy(cacheRead=null),stats.copy(cacheRead=1201),
            stats.copy(input=null),stats.copy(incomplete=true),stats.copy(requests=2))) {
            assertNull(labels.uncachedInput(s))
        }
    }
}
