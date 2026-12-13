package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class SolTeamTest {
    @Test fun currencyAndValueMustBeObserved() {
        assertTrue(TaskEvidence.quoteSupported("报价 12000元", "现价￥12,000.00"))
        assertFalse(TaskEvidence.quoteSupported("报价 12000元", "12000 美元"))
        assertFalse(TaskEvidence.quoteSupported("报价 12000元", "12001 元"))
        assertFalse(TaskEvidence.quoteSupported("已提交询价", "已登录"))
    }

    @Test fun sharedGoalIsIndependentOfProductAndPlatform() {
        assertEquals(listOf("打开淘宝询价5090", "打开京东询价5090"), SolMultiTaskSplitter.splitParallelTasks("去淘宝和京东询价5090"))
        assertEquals(listOf("打开飞鱼查询上海天气", "打开云图查询上海天气", "打开小鸟查询上海天气"),
            SolMultiTaskSplitter.splitParallelTasks("分别在飞鱼、云图和小鸟查询上海天气"))
        assertEquals(4, SolMultiTaskSplitter.splitParallelTasks("同时去甲站、乙站、丙站和丁站调研电池寿命").size)
    }
    @Test fun noTruncationOrDependentActions() {
        listOf("去淘宝和京东询价5090然后发给老板","同时在天猫和天猫查询售后","分别去甲站、乙站、丙站、丁站和戊站查天气",
            "分别在淘宝和京东查询价格再去支付", "音乐和电影看哪个好").forEach {
            assertTrue(it, SolMultiTaskSplitter.splitParallelTasks(it).isEmpty())
        }
    }
    @Test fun noFalseComplete() {
        assertFalse(SolTeamJournal.verified(2, listOf("done","error")))
        assertFalse(SolTeamJournal.verified(2, listOf("done")))
        assertFalse(SolTeamJournal.verified(0, emptyList()))
        assertTrue(SolTeamJournal.verified(2, listOf("done","done")))
        assertEquals("incomplete", SolTeamJournal.agentState(false, false, ""))
        assertEquals("incomplete", SolTeamJournal.agentState(true, true, ""))
        assertEquals("error", SolTeamJournal.agentState(true, false, "network"))
    }
    @Test fun historyIsScopedAndExpires() {
        val sample = TeamEntry("t","b","w","打开淘宝查询 RTX 5090",2,"done",result="fixture")
        fun read(entry: TeamEntry, now: Long = 3) = SolTeamJournal.recall(listOf(entry), "t","new","查询 RTX 5090",now)
        assertTrue(read(sample).contains("fixture"))
        assertEquals("", read(sample.copy(thread="another")))
        assertEquals("", read(sample.copy(batch="new")))
        assertEquals("", read(sample.copy(state="incomplete")))
        assertEquals("", read(sample, SolTeamJournal.TTL + 4))
        assertEquals("", SolTeamJournal.clean("验证码 000000", 64))
    }
    @Test fun longRunRemainsBounded() {
        var list = emptyList<TeamEntry>()
        repeat(10_000) { i ->
            list = SolTeamJournal.merge(list, TeamEntry("t","batch-${i/100}","w","task",i.toLong(),step=i))
        }
        assertEquals(48,list.size)
        assertEquals(9999,list.first().step)
    }
}
