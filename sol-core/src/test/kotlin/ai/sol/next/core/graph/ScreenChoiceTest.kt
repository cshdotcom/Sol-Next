package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class ScreenChoiceTest {
    @Test fun creatingBlankScreensIsSeparateFromRunningAnyApplication() {
        assertEquals(2, ScreenChoice.standbyCount("请打开两个虚拟屏"))
        assertEquals(3, ScreenChoice.standbyCount("创建三块空白虚拟屏"))
        assertEquals(4, ScreenChoice.standbyCount("Open four virtual screens for work"))
        assertNull(ScreenChoice.standbyCount("打开两个虚拟屏，一个打开淘宝，一个打开京东"))
        assertNull(ScreenChoice.standbyCount("怎么打开两个虚拟屏？"))
        val offer = ScreenChoice.standbyOffer(3, true)
        assertEquals(ScreenChoice.Mode.CANCEL, offer.choice("取消", true, false))
        assertEquals(ScreenChoice.Mode.SINGLE, offer.choice("", false, true))
        assertEquals(ScreenChoice.Mode.PARALLEL, offer.choice("打开 3 块", false, false))
    }

    private val goals=listOf("打开淘宝查询价格","打开京东查询价格","打开拼多多查询价格")

    @Test fun explicitApprovalAndSingleScreenSelectionAreRunScopedChoices() {
        val offer=ScreenChoice.offer("分别查询价格",goals,available=3)!!
        assertEquals(ScreenChoice.Mode.PARALLEL,offer.choice(offer.options[1],false,false))
        assertEquals(ScreenChoice.Mode.SINGLE,offer.choice(offer.options[0],false,false))
        assertEquals(ScreenChoice.Mode.PARALLEL,offer.choice("  "+offer.options[1]+"  ",false,false))
        assertEquals(ScreenChoice.Mode.CANCEL,offer.choice(offer.options[2],false,false))
        assertEquals(ScreenChoice.Mode.CANCEL,offer.choice(offer.options[1],true,false))
    }

    @Test fun silenceUsesOneScreenAndUnrecognizedRepliesNeverAuthorizeParallelism() {
        val offer=ScreenChoice.offer("分别查询价格",goals,available=3)!!
        assertEquals(ScreenChoice.Mode.SINGLE,offer.choice("",false,true))
        assertEquals(ScreenChoice.Mode.SINGLE,offer.choice("",true,true))
        for(reply in listOf("","随便","可以吧","maybe","旧任务的回复"))
            assertEquals(reply,ScreenChoice.Mode.CANCEL,offer.choice(reply,false,false))
        assertEquals(3,offer.count)
    }

    @Test fun explicitSingleScreenChineseAndEnglishSuppressTheOffer() {
        val instructions=listOf(
            "单屏执行，打开淘宝和京东",
            "不要多屏，分别查询淘宝和京东",
            "只用一个屏幕查询",
            "只用一块虚拟屏",
            "不允许并行",
            "不要分身",
            "仅用主屏操作",
            "Use one screen for both tasks",
            "SINGLE-SCREEN execution",
            "no parallel please",
            "do not split these tasks",
        )
        for(intent in instructions) {
            assertTrue(intent,ScreenChoice.singleOnly(intent))
            assertNull(intent,ScreenChoice.offer(intent,goals,available=4))
        }
    }

    @Test fun explicitSequenceAndRelayKeepTheirOrderWithoutAnotherScreenQuestion() {
        for(intent in listOf("依次执行这些任务","按顺序操作","逐个处理","先打开淘宝再打开京东",
            "Do these one at a time","Run sequentially","Execute in order")) {
            assertTrue(intent,ScreenChoice.singleOnly(intent))
            assertNull(intent,ScreenChoice.offer(intent,goals,available=4))
        }
        assertNull(ScreenChoice.offer("查询这些价格",goals,available=4,relay=true))
        assertEquals("打开淘宝",ScreenChoice.withoutMode("单屏执行：打开淘宝"))
        assertEquals("open settings",ScreenChoice.withoutMode("single screen: open settings"))
        assertEquals("查询预算然后整理报告",ScreenChoice.withoutMode("查询预算然后整理报告"))
    }

    @Test fun capacityLimitsTheOfferWithoutDroppingTheRemainingTasks() {
        assertNull(ScreenChoice.offer("分别查询价格",emptyList(),available=4))
        for(capacity in listOf(-1,0,1))
            assertNull(ScreenChoice.offer("分别查询价格",goals,available=capacity))
        val offer=ScreenChoice.offer("分别查询价格",goals,available=2)!!
        assertEquals(2,offer.count)
        assertTrue("其余 1 项" in offer.question)
        assertTrue("单屏也会保留所有步骤" in offer.question)
        assertTrue("30 秒未选择时按单屏执行" in offer.question)
        val many=(1..9).map { "Open com.example.task$it" }
        assertEquals(4,ScreenChoice.offer("Run in parallel",many,available=99,chinese=false)!!.count)
    }

    @Test fun oneApplicationDoesNotOfferConcurrentScreensEvenWithDifferentGoals() {
        assertNull(ScreenChoice.offer("同时打开",listOf("打开时钟","Open Clock; read screen"),4))
        assertNull(ScreenChoice.offer("同时打开",listOf("打开星砂图鉴读取页面","打开星砂图鉴，确认显示京东"),4))
        assertNull(ScreenChoice.offer("分别查看",listOf("打开淘宝查看订单","打开淘宝查看购物车"),available=4))
        assertNull(ScreenChoice.offer("分别查询",listOf("查询a","查询b"),available=4,
            lookup=SharedLookup(listOf("淘宝","淘宝"),"查询","价格")))
        val sameApp=AssignmentPlan(listOf(
            Assignment("查看商品","com.taobao.taobao"),
            Assignment("查看订单","com.taobao.taobao")))
        assertNull(ScreenChoice.offer("分别查看",sameApp.tasks.map { it.goal },available=4,plan=sameApp))
    }

    @Test fun dependencyGraphOffersOnlyAnIndependentLayerAndExplainsAssignments() {
        val plan=AssignmentPlan(listOf(
            Assignment("查询车次","com.Qunar"),
            Assignment("查询餐厅","com.autonavi.minimap"),
            Assignment("按车站查询接驳","com.autonavi.minimap",listOf(0)),
            Assignment("整理结果","com.example.notes",listOf(1,2))))
        val offer=ScreenChoice.offer("处理各项",plan.tasks.map { it.goal },available=4,plan=plan)!!
        assertEquals(2,offer.count)
        assertTrue("查询车次" in offer.question)
        assertTrue("查询餐厅" in offer.question)
        assertTrue("其余 2 项" in offer.question)
        val chain=AssignmentPlan(listOf(
            Assignment("第一步","com.one"),
            Assignment("第二步","com.two",listOf(0)),
            Assignment("第三步","com.three",listOf(1))))
        assertNull(ScreenChoice.offer("处理步骤",chain.tasks.map { it.goal },4,plan=chain))
    }

    @Test fun invalidDependenciesDoNotProduceAnExecutableScreenOffer() {
        val invalid=listOf(
            AssignmentPlan(listOf(Assignment("a","com.a",listOf(1)),Assignment("b","com.b"))),
            AssignmentPlan(listOf(Assignment("a","com.a"),Assignment("b","com.b",listOf(1)))),
            AssignmentPlan(listOf(Assignment("a","com.a"),Assignment("b","com.b",listOf(8)))),
        )
        invalid.forEach { plan ->
            assertNull(ScreenChoice.offer("处理步骤",plan.tasks.map { it.goal },4,plan=plan))
        }
    }

    @Test fun lookupAndTravelExplainTheirPlanInUserTerms() {
        val lookup=SharedLookup(listOf("淘宝","京东"),"询价","耳机")
        val shopping=ScreenChoice.offer("分别询价",lookup.tasks(),4,lookup=lookup)!!
        assertTrue("淘宝、京东" in shopping.question)
        assertTrue("同一对象" in shopping.question)
        val travel=ScreenChoice.offer("先查车次再安排接驳",listOf("打开去哪儿","打开高德"),2,travel=true)!!
        assertEquals(2,travel.count)
        assertTrue("站点确认" in travel.question)
        assertNull(ScreenChoice.offer("不要多屏，查询行程",listOf("打开去哪儿","打开高德"),2,travel=true))
    }

    @Test fun additionalRequestCanOfferOneExtraScreenOrQueueWithoutInterruptingCurrentWork() {
        val one=listOf("打开京东查询价格")
        assertNull(ScreenChoice.offer("另外查询",one,available=1))
        val offer=ScreenChoice.offer("另外查询",one,available=1,additional=true)!!
        assertEquals(1,offer.count)
        assertTrue("当前任务正在进行" in offer.question)
        assertEquals(listOf("排队依次执行","另开屏执行","取消新增任务"),offer.options)
        assertEquals(ScreenChoice.Mode.SINGLE,offer.choice("",false,true))
        assertEquals(ScreenChoice.Mode.PARALLEL,offer.choice(offer.options[1],false,false))
        assertNull(ScreenChoice.offer("另外查询",one,available=0,additional=true))
        val english=ScreenChoice.offer("also check",one,1,additional=true,chinese=false)!!
        assertTrue("queues this task" in english.question)
        assertEquals("Use extra screen",english.options[1])
        assertEquals(ScreenChoice.Mode.CANCEL,english.choice("Cancel new task",false,false))
    }

    @Test fun batchProgressPreservesSuccessfulSiblingsWhenAnotherTaskFailsOrCancels() {
        val p=BatchProgress.from(4,listOf("done","error","cancelled","incomplete"))
        assertEquals(4,p.expected)
        assertEquals(1,p.done)
        assertEquals(1,p.cancelled)
        assertEquals(2,p.pending)
        assertEquals(2,p.retryableCount)
        assertTrue(p.partial)
        assertFalse(p.complete)
        assertTrue("部分完成" in p.label())
        assertTrue("Partially completed" in p.label(false))
        val oneCancelled=BatchProgress.from(2,listOf("done","cancelled"))
        assertTrue(oneCancelled.partial)
        assertFalse(oneCancelled.complete)
        assertEquals(0,oneCancelled.retryableCount)
    }

    @Test fun batchCompletionRequiresAllExpectedTasksAndNoUnresolvedResults() {
        val all=BatchProgress.from(3,listOf("done","done","done"))
        assertTrue(all.complete)
        assertFalse(all.partial)
        assertEquals("已完成 3/3 项",all.label())
        assertEquals("Completed 3/3",all.label(false))
        val missing=BatchProgress.from(3,listOf("done"))
        assertFalse(missing.complete)
        assertEquals(2,missing.pending)
        val unresolved=BatchProgress.from(2,listOf("done","done"),unresolved=true)
        assertFalse(unresolved.complete)
        assertTrue(unresolved.partial)
        assertEquals(1,unresolved.pending)
        val allCancelled=BatchProgress.from(2,listOf("cancelled","cancelled"))
        assertEquals("已取消",allCancelled.label())
        assertEquals("Cancelled",allCancelled.label(false))
        assertFalse(allCancelled.partial)
        assertFalse(BatchProgress.from(0,emptyList()).complete)
        val extra=BatchProgress.from(1,listOf("done","error"))
        assertEquals(2,extra.expected)
        assertFalse(extra.complete)
        assertEquals(1,extra.pending)
        val unknown=BatchProgress.from(2,listOf("running","waiting_user"))
        assertFalse(unknown.complete)
        assertEquals(2,unknown.retryableCount)
    }
}
