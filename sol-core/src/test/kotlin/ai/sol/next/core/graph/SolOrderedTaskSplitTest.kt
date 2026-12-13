package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class SolOrderedTaskSplitTest {
    @Test fun numberedTasksBeyondFourAreNeverMergedOrTruncated() {
        val original=(1..12).map { "打开应用$it 查询结果$it" }
        val request="并行执行以下任务：\n"+original.mapIndexed { i,t -> "${i+1}. $t" }.joinToString("\n")
        assertEquals(original,SolMultiTaskSplitter.splitParallelTasksOrdered(request))
        assertTrue(SolMultiTaskSplitter.splitParallelTasks(request).isEmpty())
        assertEquals(original,SolMultiTaskSplitter.splitParallelTasks(request,12))
        assertEquals(listOf(4,4,4),SolMultiTaskSplitter.splitParallelTasksOrdered(request).chunked(4).map { it.size })
    }

    @Test fun fivePlatformsShareTheWholeAction() {
        val request="分别去甲站、乙站、丙站、丁站和戊站查询天气"
        val all=SolMultiTaskSplitter.splitParallelTasksOrdered(request)
        assertEquals(listOf("打开甲站查询天气","打开乙站查询天气","打开丙站查询天气","打开丁站查询天气","打开戊站查询天气"),all)
        assertTrue(SolMultiTaskSplitter.splitParallelTasks(request).isEmpty())
    }

    @Test fun clauseListsPreserveEveryPlatformIncludingTheLast() {
        val tasks=listOf("打开淘宝搜索5090","打开京东搜索5090","打开拼多多搜索5090","打开闲鱼搜索5090","打开携程查询酒店")
        assertEquals(tasks,SolMultiTaskSplitter.splitParallelTasksOrdered("同时"+tasks.joinToString("；")))
        assertTrue(SolMultiTaskSplitter.splitParallelTasks("同时"+tasks.joinToString("；")).isEmpty())
    }

    @Test fun relayCanCarryLongSequentialPlansIncludingReturnTrips() {
        val steps=listOf("嘉兴到金华","金华住一晚","金华返回嘉兴","嘉兴到绍兴","绍兴住一晚","绍兴返回嘉兴",
            "嘉兴到台州","台州住一晚","台州返回嘉兴","嘉兴到湖州","湖州住一晚","湖州返回嘉兴")
        val original="接力："+steps.joinToString("；")
        assertEquals(steps,SolMultiTaskSplitter.splitRelayOrdered(original))
        assertTrue(SolMultiTaskSplitter.splitRelay(original).isEmpty())
        assertTrue(SolMultiTaskSplitter.splitParallelTasksOrdered(original).isEmpty())
    }

    @Test fun globalConstraintsMustNotBeDiscardedByClauseFiltering() {
        val prompts=listOf(
            "同时打开淘宝查价格；打开京东查价格；预算100元",
            "同时打开淘宝查价格；打开京东查价格；仅用app",
            "预算100元，同时执行\n1. 打开淘宝查价格\n2. 打开京东查价格",
            "并行\n1. 打开淘宝\n3. 打开京东",
            "查完淘宝价格然后把结果发给微信好友",
        )
        prompts.forEach { assertTrue(it,SolMultiTaskSplitter.splitParallelTasksOrdered(it).isEmpty()) }
    }

    @Test fun decimalMeasurementsAndTwoAppSearchStillWork() {
        assertTrue(SolMultiTaskSplitter.splitParallelTasksOrdered("淘宝搜索1.5米线材，预算2.5元").isEmpty())
        assertEquals(2,SolMultiTaskSplitter.splitParallelTasksOrdered("分别在淘宝和京东搜降噪耳机").size)
        assertEquals(2,SolMultiTaskSplitter.splitParallelTasksOrdered("search Sony XM5 on Amazon and eBay").size)
    }
}
