package ai.sol.next.bg

import ai.sol.next.core.graph.BatchScreenControl
import ai.sol.next.core.graph.WorkGraph
import ai.sol.next.core.graph.WorkGraph.Node
import ai.sol.next.core.graph.WorkGraph.State
import org.junit.Assert.*
import org.junit.Test

class TravelDispatchTest {
    private val graph = WorkGraph<String>(listOf(
        Node("transport", "tickets"), Node("food", "maps"),
        Node("connection", "maps", setOf("transport")),
        Node("hotel", "tickets", setOf("connection")),
        Node("later", "tickets"),
    ))
    private val control = BatchScreenControl()
    private val lanes = linkedMapOf("first" to setOf("tickets"), "second" to setOf("maps"))
    private val dispatch = TravelDispatch(graph, lanes, control)

    private fun run(worker: String, prefer: String? = null) =
        (dispatch.claim(worker, prefer) as TravelDispatch.Claim.Run).node.id

    @Test fun oneAvailableScreenTakesMissingAppAndItsCrossAppDependencies() {
        dispatch.release("first", "创建失败", true)
        val seen = mutableListOf<String>()
        while (true) {
            val claim = dispatch.claim("second", "maps")
            if (claim == TravelDispatch.Claim.End) break
            val node = (claim as TravelDispatch.Claim.Run).node
            assertTrue(node.requires.all { graph.row(it).state == State.DONE })
            seen += node.id
            graph.finish(node.id, "verified")
        }
        assertEquals(listOf("food", "transport", "connection", "hotel", "later"), seen)
        assertTrue(dispatch.single())
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("first", null))
    }

    @Test fun singleScreenInitialAppRefusalLeavesIndependentSecondAppAvailable() {
        val serial = TravelDispatch(graph, mapOf("only" to setOf("tickets", "maps")), null)
        assertEquals("transport", (serial.claim("only", null) as TravelDispatch.Claim.Run).node.id)
        graph.closeLane("tickets", "当前应用占用主屏")
        assertEquals("food", (serial.claim("only", null) as TravelDispatch.Claim.Run).node.id)
        assertEquals(State.BLOCKED, graph.row("connection").state)
        graph.finish("food", "verified")
        assertEquals(TravelDispatch.Claim.End, serial.claim("only", null))
    }

    @Test fun reductionDrainsInFlightWorkBeforeSwitchingAndPreservesAnswers() {
        assertEquals("transport", run("first"))
        assertEquals("food", run("second"))
        control.requestSingle()
        graph.finish("transport", "trip")
        assertEquals(TravelDispatch.Claim.Wait, dispatch.claim("first", null))
        graph.park("food", "specific preference")
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("second", null))
        dispatch.release("second", "切回单屏", true)
        assertEquals("connection", run("first"))
        graph.finish("connection", "metro")
        assertTrue(graph.answer("food", "vegetarian"))
        assertEquals("food", run("first"))
        assertEquals("vegetarian", graph.row("food").answer)
        assertEquals("trip", graph.row("transport").result)
        assertEquals(TravelDispatch.Claim.Wait, dispatch.claim("first", "tickets"))
    }

    @Test fun interruptedActionNeverReplaysAndOnlyItsDescendantsBlock() {
        assertEquals("food", run("second"))
        graph.finish("food", "verified")
        assertEquals("transport", run("first"))
        dispatch.release("first", "屏失效", true)
        assertEquals("verified", graph.row("food").result)
        assertEquals(State.BLOCKED, graph.row("transport").state)
        assertTrue(graph.row("transport").reason.contains("未重复"))
        assertEquals(State.BLOCKED, graph.row("connection").state)
        assertEquals(State.BLOCKED, graph.row("hotel").state)
        assertEquals("later", run("second"))
        graph.finish("later", "verified")
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("second", null))
    }

    @Test fun cancellingAWorkerNeverTransfersItsNewWork() {
        dispatch.release("first", "用户停止", false)
        assertEquals(State.BLOCKED, graph.row("later").state)
        assertEquals("food", run("second"))
        graph.finish("food", "verified")
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("second", null))
    }

    @Test fun allScreensMissingTerminatesEveryLaneWithoutAnyClaim() {
        dispatch.release("first", "无屏", true)
        dispatch.release("second", "无屏", true)
        assertTrue(graph.snapshot().values.all { it.state == State.BLOCKED })
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("second", null))
    }

    @Test fun requestedSingleBeforeWorkersStartAdmitsOnlyOneWriter() {
        control.requestSingle()
        assertEquals(TravelDispatch.Claim.End, dispatch.claim("second", null))
        assertEquals(TravelDispatch.Claim.Wait, dispatch.claim("first", null))
        dispatch.release("second", "单屏", true)
        assertEquals("transport", run("first"))
        assertEquals(TravelDispatch.Claim.Wait, dispatch.claim("first", "maps"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMultipleWritersForTheSameApp() {
        TravelDispatch(graph, mapOf("first" to setOf("tickets"), "other" to setOf("tickets")), null)
    }
}
