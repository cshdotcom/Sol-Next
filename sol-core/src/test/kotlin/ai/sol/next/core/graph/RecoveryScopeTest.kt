package ai.sol.next.core.graph

import ai.sol.next.core.agent.LocalScreenAgent
import org.junit.Assert.*
import org.junit.Test

class RecoveryScopeTest {
    private fun entry(goal:String, state:String="incomplete") =
        TeamEntry("t","batch",goal,goal,20,state)

    @Test fun sharedPageReadRequiresReadingBeforeReportingSuccess() {
        val verbs=listOf(LocalScreenAgent.Verb.OPEN,LocalScreenAgent.Verb.READ)
        for(goal in SharedLookup(listOf("设置","Chrome"),"查看","页面").tasks())
            assertEquals(verbs,LocalScreenAgent.parse(goal)?.steps?.map { it.verb })
        assertFalse(LocalScreenAgent.parse("打开设置查看页面中的音量")?.steps?.last()?.verb==LocalScreenAgent.Verb.READ)
    }

    @Test fun onlyIndependentUnfinishedReadsCanRunAgain() {
        val eligible=listOf(entry("看一下天气，查询降雨","error"),entry("Open com.android.settings; read screen","interrupted"))
        val excluded=listOf(entry("打开时钟","done"),entry("查询日期","cancelled"),
            entry("查看账单并支付"),entry("Search then send reply"),entry("打开列表，点击按钮"),
            entry("查询商品").copy(corrections=listOf("更改规格")),
            entry("查看价格").copy(progress="place_order"),entry("比价").copy(independent=false))
        val batch=excluded+eligible
        assertEquals(eligible, ResumePlan.recover(batch,"t",batch.map { it.goal },30))
        assertFalse(ResumePlan.canResume(entry("读取通讯录","running")))
    }

    @Test fun resumeNeverPicksAnOlderFailureOrCrossesBatches() {
        val old=listOf(entry("打开设置"),entry("打开地图"))
        val done=old.map { it.copy(at=21,batch="new",state="done") }
        val goals=old.map { it.goal }
        assertTrue(ResumePlan.recover(old+done,"t",goals,22).isEmpty())
        assertTrue(ResumePlan.recover(old.take(1)+done.drop(1),"t",goals,22).isEmpty())
        assertTrue(ResumePlan.recover(old,"t",goals+goals,22).isEmpty())
    }
}
