package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class ShortTaskContextTest {
    @Test fun sameThreadOnlyAndCurrentAttachmentHasPriority() {
        val context=listOf("帮我整理这些发票，只保留交通费")
        val result=checkNotNull(ShortTaskContext.bind("整理一下",context,false,false))
        assertEquals(ShortTaskContext.Source.RECENT_TURN,result.source)
        assertTrue(result.limits.any { "交通费" in it })
        assertEquals(ShortTaskContext.Source.ATTACHMENT,ShortTaskContext.bind("整理一下",context,true,false)?.source)
        assertEquals(ShortTaskContext.Source.SCREEN,ShortTaskContext.bind("这个也要",context,false,true)?.source)
        assertEquals(ShortTaskContext.Source.ASK,ShortTaskContext.bind("继续查",emptyList(),false,false)?.source)
    }
    @Test fun shortInputsDoNotAuthorizeMutationOrReplay() {
        val lookup="去京东查询耳机的价格"
        assertTrue(ShortTaskContext.deviceFollowUp("继续查",lookup,1200))
        assertFalse(ShortTaskContext.deviceFollowUp("继续查",lookup,3600000))
        assertFalse(ShortTaskContext.deviceFollowUp("继续查","去京东查询并购买耳机",1200))
        assertFalse(ShortTaskContext.deviceFollowUp("好的",lookup,1200))
        assertNull(ShortTaskContext.bind("你好",emptyList(),false,false))
    }
    @Test fun mostRecentLimitIsKeptAndTimeSensitiveFactsRequireFreshEvidence() {
        val result=checkNotNull(ShortTaskContext.bind("换成明天，只要高铁",listOf("帮忙看下车票，预算五百元"),false,false))
        assertTrue(result.needsCurrentData)
        assertTrue(result.limits.any { "高铁" in it })
    }
}
