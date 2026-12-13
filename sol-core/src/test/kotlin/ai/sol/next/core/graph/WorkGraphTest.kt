package ai.sol.next.core.graph

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkGraphTest {
    @Test fun parkedInputReleasesTheSameAppAndAnswerResumesWithoutAnotherContinue() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("hotel","去哪儿"),
            WorkGraph.Node("tickets","去哪儿"),
            WorkGraph.Node("meal","高德"),
            WorkGraph.Node("hotelRoute","高德",setOf("hotel"))))
        assertEquals("hotel",graph.take("去哪儿")?.id)
        graph.park("hotel","预算是多少")
        assertEquals("tickets",graph.take("去哪儿")?.id)
        graph.finish("tickets","已找到车次")
        val resumes=async { graph.take("去哪儿") }
        runCurrent()
        assertFalse(resumes.isCompleted)
        assertEquals("meal",graph.take("高德")?.id)
        graph.finish("meal","餐馆")
        assertFalse(graph.answer("hotel","  "))
        assertFalse(resumes.isCompleted)
        assertTrue(graph.answer("hotel","  每晚300元  "))
        assertEquals("hotel",resumes.await()?.id)
        assertEquals("每晚300元",graph.row("hotel").answer)
        assertFalse(graph.answer("hotel","重复答复"))
        graph.finish("hotel","旅店")
        assertEquals("hotelRoute",graph.take("高德")?.id)
        graph.finish("hotelRoute","地铁")
        assertNull(graph.take("去哪儿"));assertNull(graph.take("高德"))
        println("WORK_GRAPH_WAIT sameAppContinued=true otherAppContinued=true answerResumed=true extraContinue=false")
    }

    @Test fun twoAppsCanWaitAndResumeInEitherReplyOrder() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("a","app1"),WorkGraph.Node("b","app2"),
            WorkGraph.Node("aIndependent","app1"),WorkGraph.Node("bIndependent","app2"),
            WorkGraph.Node("join","app1",setOf("a","b"))))
        graph.take("app1");graph.park("a","出行日期")
        graph.take("app2");graph.park("b","餐饮偏好")
        assertEquals("aIndependent",graph.take("app1")?.id);graph.finish("aIndependent","done")
        assertEquals("bIndependent",graph.take("app2")?.id);graph.finish("bIndependent","done")
        val first=async { graph.take("app1") }
        val second=async { graph.take("app2") }
        runCurrent();assertFalse(first.isCompleted);assertFalse(second.isCompleted)
        assertTrue(graph.answer("b","不吃辣"))
        assertEquals("b",second.await()?.id)
        graph.finish("b","清淡餐厅")
        assertFalse(first.isCompleted)
        assertTrue(graph.answer("a","12月13日"))
        assertEquals("a",first.await()?.id)
        graph.finish("a","车次")
        assertEquals("join",graph.take("app1")?.id)
        graph.finish("join","完整规划")
        assertTrue(graph.snapshot().values.all { it.state==WorkGraph.State.DONE })
    }

    @Test fun twoConsumersOfOneAppCannotOperateConcurrently() = runTest {
        val graph=WorkGraph<String>(listOf(WorkGraph.Node("a","app"),WorkGraph.Node("b","app")))
        assertEquals("a",graph.take("app")?.id)
        val second=async { graph.take("app") }
        runCurrent()
        assertFalse("Another consumer must wait while this app has a running node",second.isCompleted)
        graph.park("a","input")
        assertEquals("b",second.await()?.id)
        graph.finish("b","done")
        graph.block("a","cancelled")
        assertNull(graph.take("app"))
    }

    @Test fun closingOneLaneCascadesDependenciesWithoutInventingDoneResults() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("ticket","qunar"),WorkGraph.Node("meal","amap"),
            WorkGraph.Node("route","amap",setOf("ticket")),
            WorkGraph.Node("summary","summary",setOf("route","meal"))))
        graph.take("qunar");graph.park("ticket","请选择车次")
        val waiting=async { graph.take("qunar") };runCurrent()
        graph.closeLane("qunar","用户取消")
        assertNull(waiting.await())
        assertFalse(graph.answer("ticket","迟来的回复"))
        assertEquals(WorkGraph.State.BLOCKED,graph.row("route").state)
        assertEquals(WorkGraph.State.BLOCKED,graph.row("summary").state)
        assertNull(graph.row("summary").result)
        assertEquals("meal",graph.take("amap")?.id)
        graph.finish("meal","餐馆已核验")
        assertEquals(WorkGraph.State.DONE,graph.row("meal").state)
        assertNull(graph.take("summary"))
        assertThrows(IllegalStateException::class.java) { graph.finish("route","late") }
    }

    @Test fun missingParentsCyclesAndDuplicateIdsCannotEnterExecution() {
        assertThrows(IllegalArgumentException::class.java) { WorkGraph<String>(listOf(WorkGraph.Node("a","app",setOf("missing")))) }
        assertThrows(IllegalArgumentException::class.java) { WorkGraph<String>(listOf(WorkGraph.Node("a","app",setOf("b")),WorkGraph.Node("b","app",setOf("a")))) }
        assertThrows(IllegalArgumentException::class.java) { WorkGraph<String>(listOf(WorkGraph.Node("a","app"),WorkGraph.Node("a","app"))) }
    }
}
