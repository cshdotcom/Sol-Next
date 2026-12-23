// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import ai.sol.next.core.graph.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate

class TaskContinuityTest {
    @Test fun threeAppLoopStopsAfterTwoCyclesButNewEvidenceResetsIt() {
        val guard=AppSwitchGuard()
        for(i in 0..5) {
            assertEquals(i==5,guard.observe(snap("app"+i%3,i),snap("app"+(i+1)%3,i+1),false))
        }
        guard.reset()
        for(i in 0..5) {
            val after=snap("app"+(i+1)%3,i+1)
            assertFalse(guard.observe(snap("app"+i%3,i),after,false))
            if(i==2)guard.receipt("观察到票价 ¥350",after.copy(elements=listOf(
                UiElement(1,"text","票价 ¥350",bounds=UiBounds(2,3,100,200)))))
        }
    }

    @Test fun animatedBackAndForthIsDistinctFromPagingThroughNewItems() {
        val guard=AppSwitchGuard()
        fun page(i:Int,label:String)=snap("catalog",i).copy(elements=listOf(
            UiElement(i,"text",label,bounds=UiBounds(10,90,500,180)),
            UiElement(i+1,"text","12:0"+i%10,bounds=UiBounds(20,10,60,50))))
        for(i in 0..3) {
            val detail=i%2==0
            val value=guard.afterAction(page(i,if(detail)"列表" else "详情"),
                page(i+1,if(detail)"详情" else "列表"),if(detail)"ui_click" else "ui_navigate",
                if(detail)"ui_click:商品" else "ui_navigate:back",true)
            assertEquals(i==3,value!=null)
        }
        guard.reset()
        for(i in 1..24) {
            assertNull(guard.afterAction(page(i,"商品$i"),page(i+1,"商品"+(i+1)),"ui_click","下一页",true))
        }
    }

    @Test fun standaloneViewingIsNotAnItineraryCorrection() {
        assertTrue(UnifiedInput.standaloneFeed("打开抖音刷三个视频，每个视频刷三秒钟"))
        assertTrue(UnifiedInput.standaloneFeed("用快手看三条，每条3秒"))
        for (text in listOf("下一条","继续上次行程","改成三秒","另外打开抖音刷3条","别打开抖音刷三条",
            "怎么打开抖音刷三条","打开抖音刷三条再回去哪儿")) assertFalse(text,UnifiedInput.standaloneFeed(text))
    }

    private fun snap(pkg:String,n:Int,display:Int=7) = UiSnapshot(n.toLong(),display,
        pkg=pkg,structuralHash="card$n",frameDHash="animation$n")

    @Test fun rotatingVideoFramesCannotHideABounce() {
        val guard=AppSwitchGuard()
        val frames=(0..5).map { snap(if(it%2==0)"com.Qunar" else "com.ss.android.ugc.aweme",it) }
        for(i in 1..4) {
            assertEquals(i==4,guard.observe(frames[i-1],frames[i],false))
            if(i<4) assertFalse(guard.observe(frames[i],frames[i],false))
        }
        guard.reset()
        assertFalse(guard.observe(frames[4],frames[5],false))
    }

    @Test fun productiveComparisonsAndDifferentDisplaysDoNotTripTheGuard() {
        val guard=AppSwitchGuard()
        for (i in 0..7) {
            val a=snap(if(i%2==0)"ticket" else "map",i)
            val b=snap(if(i%2==0)"map" else "ticket",i+1)
            assertFalse(guard.observe(a,b,false))
            assertFalse(guard.observe(b,b.copy(structuralHash="new result $i"),true))
            assertFalse(guard.observe(b,a.copy(displayId=8),false))
        }
    }

    @Test fun resumeKeepsExactLegWithoutPromotingNotesOrAnotherDate() {
        val legs=listOf("2026-12-15 上海到无锡","2026-12-16 无锡到上海","2026-12-17 上海到无锡")
        val query="在去哪儿旅行查询以下行程的车票和时刻信息，按日期排序："+legs.joinToString("，")
        val checkpoint=File.createTempFile("sol-resume-", ".json")
        try {
            val first=SolTaskScratchpad(query,checkpoint)
            first.seedPendingSubgoals(legs)
            first.observeToolStep(1,"ui_click","com.Qunar",true,listOf(legs.first()))
            first.recordFact("去哪儿","T2","待查")
            val resume=SolTaskScratchpad(query,checkpoint)
            val graph=SolGoalGraphEngine(query,legs)
            graph.restoreCompleted(resume.completedSubgoals)
            assertEquals(1,graph.completedCount())
            assertEquals(legs[1],graph.activeMilestone()?.description)
            assertEquals(legs.drop(1),resume.pendingSteps)
            assertTrue(SolTaskScratchpad(query.replace("12-15","12-19"),checkpoint).completedSubgoals.isEmpty())
            val ambiguous=SolGoalGraphEngine(query,listOf(legs.first(),legs.first()))
            ambiguous.restoreCompleted(resume.completedSubgoals)
            assertEquals(0,ambiguous.completedCount())
        } finally { checkpoint.delete() }
    }

    @Test fun onlyMatchingObservedTicketsSurviveAnAutomaticRetry() {
        val day=LocalDate.of(2026,12,15)
        val legs=listOf(TravelLeg("上海","无锡",day,1,""),TravelLeg("无锡","上海",day.plusDays(1),1,""),
            TravelLeg("上海","无锡",day.plusDays(2),0,""))
        val flow=TravelWorkflow(ItineraryPlan(legs,true,"去哪儿","高德",true,false))
        val value="上海虹桥|无锡东|G100|08:10|09:00|¥50"
        val row="上海虹桥 无锡东 G100 08:10 09:00 ¥50"
        val labels=listOf("2026-12-15",row)
        assertFalse(flow.observeTicket("T1",value,"other",labels))
        assertFalse(flow.observeTicket("T1","已规划 上海到无锡","com.Qunar",labels))
        assertFalse(flow.observeTicket("T1",value,"com.Qunar",labels + "12月17日"))
        assertFalse(flow.observeTicket("T1",value,"com.Qunar",listOf("2026-12-15",row+" 售罄")))
        assertFalse(flow.observeTicket("T2",value,"com.Qunar",listOf("2026-12-16",row)))
        assertFalse(flow.observeTicket("T3",value,"com.Qunar",labels))
        assertTrue(flow.observeTicket("T1",value,"com.Qunar",labels))
        assertFalse(flow.observeTicket("T1",value,"com.Qunar",labels))
        val resumed=flow.buildAgentExecutionBrief()
        assertTrue(resumed.contains("T1. 2026-12-15 上海→无锡 [车票已核验"))
        assertTrue(resumed.contains("T3. 2026-12-17 上海→无锡 [车票待核验"))
        assertEquals(WorkGraph.State.READY,flow.graph.row("H1").state)
        assertEquals(WorkGraph.State.READY,TravelWorkflow(flow.plan).graph.row("T1").state)
    }

    @Test fun planLabelsOutboundReturnAndLaterVisitSeparately() {
        val day=LocalDate.of(2026,12,15)
        val legs=listOf(TravelLeg("上海","无锡",day,1,""),TravelLeg("无锡","上海",day.plusDays(1),1,""),
            TravelLeg("上海","无锡",day.plusDays(2),0,""))
        val brief=TravelWorkflow(ItineraryPlan(legs,true,"去哪儿","高德",false,false)).buildAgentExecutionBrief()
        assertTrue(brief.contains("T1. 2026-12-15 上海→无锡"))
        assertTrue(brief.contains("T2. 2026-12-16 无锡→上海"))
        assertTrue(brief.contains("T3. 2026-12-17 上海→无锡"))
    }
}
