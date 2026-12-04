/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolMultiTaskSplitterTest {

    @Test
    fun splitsCompoundMultiAppPromptsIntoParallelSubtasks() {
        val tasks1 = SolMultiTaskSplitter.splitParallelTasks("同时帮我打开淘宝搜5090、打开京东搜5090、再去支付宝领积分")
        assertEquals(3, tasks1.size)
        assertTrue(tasks1[0].contains("淘宝"))
        assertTrue(tasks1[1].contains("京东"))
        assertTrue(tasks1[2].contains("支付宝"))

        val tasks2 = SolMultiTaskSplitter.splitParallelTasks("一边玩问道一边打开支付宝领积分")
        assertEquals(2, tasks2.size)
        assertTrue(tasks2[0].contains("问道"))
        assertTrue(tasks2[1].contains("支付宝"))

        val tasks3 = SolMultiTaskSplitter.splitParallelTasks("分别在淘宝和京东搜降噪耳机")
        assertEquals(2, tasks3.size)
        assertEquals("打开淘宝搜降噪耳机", tasks3[0])
        assertEquals("打开京东搜降噪耳机", tasks3[1])
    }

    @Test
    fun preservesSequentialCrossAppDataFlowWithoutParallelizing() {
        val seq1 = SolMultiTaskSplitter.splitParallelTasks("先复制微信里的地址然后把地址粘贴到高德地图导航")
        assertTrue("Sequential data dependency must NOT be parallelized", seq1.isEmpty())

        val seq2 = SolMultiTaskSplitter.splitParallelTasks("查完拼多多订单发给妈妈")
        assertTrue("查完发给 chain must remain sequential", seq2.isEmpty())
    }

    @Test
    fun distinguishesConcurrentNewTaskFromLiveSteer() {
        assertTrue(
            SolMultiTaskSplitter.shouldRunConcurrentlyWithActiveTask(
                newInput = "顺便帮我打开支付宝领积分",
                activeIntent = "打开淘宝搜索 RTX 5090",
                activeAppPkg = "com.taobao.taobao",
            ),
        )
        assertTrue(
            SolMultiTaskSplitter.shouldRunConcurrentlyWithActiveTask(
                newInput = "打开京东搜索 RTX 5090",
                activeIntent = "打开淘宝搜索 RTX 5090",
                activeAppPkg = "com.taobao.taobao",
            ),
        )
        assertFalse(
            SolMultiTaskSplitter.shouldRunConcurrentlyWithActiveTask(
                newInput = "点第二个商品看看评价",
                activeIntent = "打开淘宝搜索 RTX 5090",
                activeAppPkg = "com.taobao.taobao",
            ),
        )
        assertFalse(
            SolMultiTaskSplitter.shouldRunConcurrentlyWithActiveTask(
                newInput = "停一下，换个关键词",
                activeIntent = "打开淘宝搜索 RTX 5090",
                activeAppPkg = "com.taobao.taobao",
            ),
        )
    }
}
