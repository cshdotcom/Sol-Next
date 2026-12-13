package ai.sol.next.core.graph

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SingleScreenTravelScheduleTest {
    private val lanes=setOf("tickets","maps")

    @Test fun oneScreenClaimsReadyWorkAcrossAppsWithoutWaitingOnTheWrongLane() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("train","tickets"),
            WorkGraph.Node("hotel","tickets"),
            WorkGraph.Node("restaurant","maps"),
            WorkGraph.Node("hotelRoute","maps",setOf("hotel")),
            WorkGraph.Node("arrivalRoute","maps",setOf("train")),
            WorkGraph.Node("reviewHotel","tickets",setOf("hotelRoute"))))
        val order=mutableListOf<String>()
        suspend fun next(prefer:String?)=graph.takeReady(lanes,prefer)!!.also { order+=it.id }
        assertEquals("train",next("tickets").id)
        graph.finish("train","train result")
        assertEquals("hotel",next("tickets").id)
        graph.park("hotel","budget")
        assertEquals("restaurant",next("tickets").id)
        graph.finish("restaurant","restaurant result")
        // hotelRoute appears first but its input is missing. An unrelated map result can proceed.
        assertEquals("arrivalRoute",next("maps").id)
        graph.finish("arrivalRoute","arrival result")
        val waiting=async { graph.takeReady(lanes,"maps") }
        runCurrent()
        assertFalse(waiting.isCompleted)
        assertTrue(graph.answer("hotel","300 yuan"))
        assertEquals("hotel",waiting.await()?.id)
        graph.finish("hotel","hotel result")
        assertEquals("hotelRoute",next("tickets").id)
        graph.finish("hotelRoute","metro result")
        assertEquals("reviewHotel",next("maps").id)
        graph.finish("reviewHotel","review result")
        assertNull(graph.takeReady(lanes))
        assertTrue(graph.snapshot().values.all { it.state==WorkGraph.State.DONE })
    }

    @Test fun anAppFailureDoesNotDiscardIndependentWorkOnTheSharedScreen() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("tickets","tickets"),
            WorkGraph.Node("hotel","tickets"),
            WorkGraph.Node("food","maps"),
            WorkGraph.Node("stationRoute","maps",setOf("tickets"))))
        assertEquals("tickets",graph.takeReady(lanes)?.id)
        graph.park("tickets","station")
        assertEquals("hotel",graph.takeReady(lanes)?.id)
        graph.closeLane("tickets","app unavailable")
        assertFalse(graph.answer("tickets","late answer"))
        assertEquals(WorkGraph.State.BLOCKED,graph.row("stationRoute").state)
        assertEquals("food",graph.takeReady(lanes,"tickets")?.id)
        graph.finish("food","food result")
        assertNull(graph.takeReady(lanes))
        assertEquals(WorkGraph.State.DONE,graph.row("food").state)
        assertNull(graph.row("stationRoute").result)
    }

    @Test fun sharedScreenNeverClaimsTwoAppNodesAtOnce() = runTest {
        val graph=WorkGraph<String>(listOf(WorkGraph.Node("a","tickets"),WorkGraph.Node("b","maps")))
        assertEquals("a",graph.claimReady(lanes)?.id)
        assertNull(graph.claimReady(lanes,"maps"))
        val next=async { graph.takeReady(lanes,"maps") }
        runCurrent()
        assertFalse(next.isCompleted)
        graph.finish("a","done")
        assertEquals("b",next.await()?.id)
        graph.finish("b","done")
        assertNull(graph.claimReady(lanes))
        assertNull(graph.takeReady(emptySet()))
    }

    @Test fun lanePreferenceOnlyUsesReadyNodesAndCancellationKeepsTheGraphIntact() = runTest {
        val graph=WorkGraph<String>(listOf(
            WorkGraph.Node("parent","maps"),
            WorkGraph.Node("dependent","tickets",setOf("parent")),
            WorkGraph.Node("ready","tickets")))
        assertEquals("ready",graph.claimReady(lanes,"tickets")?.id)
        graph.park("ready","question")
        assertEquals("parent",graph.claimReady(lanes,"tickets")?.id)
        graph.park("parent","second question")
        val wait=async { graph.takeReady(lanes) }
        runCurrent()
        wait.cancelAndJoin()
        assertEquals(WorkGraph.State.READY,graph.row("dependent").state)
        assertEquals(WorkGraph.State.WAITING_INPUT,graph.row("ready").state)
        graph.answer("parent","answer")
        assertEquals("parent",graph.claimReady(lanes)?.id)
        graph.finish("parent","done")
        assertEquals("dependent",graph.claimReady(lanes)?.id)
    }
}
