package ai.sol.next.core.graph

import org.junit.Assert.*
import org.junit.Test

class SolOrderedTaskSplitTest {
    @Test fun aLaunchListPreservesTheFirstVerbAndEveryQueuedGoal() {
        val launches = listOf("打开行程样例", "打开晴朗样例", "打开时钟", "打开通讯录", "打开设置")
        val text = "同时" + launches.joinToString("、")
        val jobs = SolMultiTaskSplitter.concurrentLaunches(text)
        assertEquals(launches, jobs)
        val offer = ScreenChoice.offer(text, jobs, available = 4)!!
        assertEquals(4, offer.count)
        assertTrue("打开设置" in offer.question)
        val firstWave = BatchProgress.from(jobs.size, List(4) { "done" })
        assertFalse(firstWave.complete)
        assertEquals(1, firstWave.pending)
        assertEquals("部分完成 · 已核验 4/5 项", firstWave.label())
    }

    @Test fun requestedScreenCountIsACeilingEvenWhenFourDisplaysAreAvailable() {
        val jobs = listOf("打开设置", "打开通讯录", "打开日历", "打开时钟", "打开浏览器")
        for (header in listOf("打开两个虚拟屏，", "用双屏并行", "使用2块虚拟屏，分别")) {
            val input = header + jobs.joinToString("、")
            assertEquals(input, jobs, SolMultiTaskSplitter.concurrentLaunches(input))
            val offer = ScreenChoice.offer(input, jobs, available = 4)!!
            assertEquals(input, 2, offer.count)
            assertTrue("其余 3 项" in offer.question)
            assertTrue("打开浏览器" in offer.question)
        }
        assertEquals(listOf("打开淘宝","打开京东"),
            SolMultiTaskSplitter.concurrentLaunches("打开两个虚拟屏，一个打开淘宝，另一个打开京东"))
        val english = "Use two virtual screens to open Clock, open Settings, open Chrome"
        val requests = SolMultiTaskSplitter.concurrentLaunches(english)
        assertEquals(listOf("open Clock","open Settings","open Chrome"), requests)
        assertEquals(2, ScreenChoice.offer(english, requests, available = 4)!!.count)
        assertTrue(SolMultiTaskSplitter.concurrentLaunches("打开2号屏，打开淘宝和京东").isEmpty())
    }

    @Test fun explicitlyConcurrentLaunchesKeepEveryAppsReadAndCheckStepsAttached() {
        for ((text, jobs) in listOf(
            "同时打开设置、打开时钟" to listOf("打开设置", "打开时钟"),
            "请同时打开设置和时钟" to listOf("打开设置", "打开时钟"),
            "多屏并行，打开星砂图鉴读取页面，同时打开雾海谱库确认显示不存在的条目98736" to
                listOf("打开星砂图鉴读取页面", "打开雾海谱库确认显示不存在的条目98736"),
            "Open com.android.settings; read screen，同时Open com.google.android.deskclock; read screen" to
                listOf("Open com.android.settings; read screen", "Open com.google.android.deskclock; read screen"),
            "打开星砂图鉴，读取页面，同时打开雾海谱库，读取页面" to
                listOf("打开星砂图鉴，读取页面", "打开雾海谱库，读取页面"),
            "Simultaneously launch Settings and open Clock" to listOf("launch Settings", "open Clock"),
        )) {
            assertEquals(text, jobs, SolMultiTaskSplitter.concurrentLaunches(text))
            assertEquals(text, jobs, SolMultiTaskSplitter.splitParallelTasksOrdered(text))
        }
        val labels = setOf("星砂图鉴", "雾海谱库")
        assertEquals(listOf("启动星砂图鉴", "启动雾海谱库"),
            SolMultiTaskSplitter.concurrentLaunches("同时启动星砂图鉴和雾海谱库", labels))
    }

    @Test fun ordinarySequentialAndDependentRequestsAreNotConcurrentLaunches() {
        listOf(
            "打开设置、打开时钟",
            "单屏执行，同时打开设置、打开时钟",
            "请问如何同时打开设置和时钟？",
            "同时打开淘宝搜索耳机和音响",
            "同时打开设置，读取页面，然后打开时钟，读取页面",
            "同时打开设置；打开时钟；预算100元",
            "同时打开设置，打开时钟，然后把结果发给微信",
            "打开时钟，读取页面，同时打开设置，提交订单",
            "先打开设置再打开时钟",
        ).forEach { assertTrue(it, SolMultiTaskSplitter.concurrentLaunches(it).isEmpty()) }
    }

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
