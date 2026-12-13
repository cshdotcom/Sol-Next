package ai.sol.next.core.graph

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ItineraryRevisionTest {
    private fun complete():TravelWorkflow {
        val d=LocalDate.of(2027,6,1)
        val flow=TravelWorkflow(ItineraryPlan(listOf(TravelLeg("A","B",d,1,"museum"),
            TravelLeg("B","A",d.plusDays(1),0,""),TravelLeg("A","B",d.plusDays(1),1,"park")),
            true,"rail","maps",true,true))
        while(true) {
            val task=flow.graph.claimReady(flow.lanes.toSet()) ?: break
            flow.graph.finish(task.id,listOf("sample "+task.id))
        }
        assertTrue(flow.graph.snapshot().values.all { it.state==WorkGraph.State.DONE })
        return flow
    }
    @Test fun repeatedCityRetainsTheOtherVisitAndTransport() {
        val old=complete()
        val revised=old.revise(2,1,"garden")
        assertTrue(revised.reused.containsAll(listOf("T1","T2","T3","H1","A1")))
        assertFalse("H3" in revised.reused)
        assertFalse("A3" in revised.reused)
        assertTrue(old.graph.row("A3").state==WorkGraph.State.DONE)
        assertTrue("garden" in revised.report())
    }
    @Test fun newNightInvalidatesAllLaterDatesAndDependentTransfers() {
        val rev=complete().revise(0,2,"museum")
        assertEquals(setOf("T1"),rev.reused)
        assertEquals(LocalDate.of(2027,6,3),rev.plan.legs.last().day)
        assertTrue(rev.graph.row("C3").state==WorkGraph.State.READY)
    }
    @Test fun multipleEditsDoNotExtendQuoteValidity() {
        val old=complete()
        val time=old.graph.row("T1").observedAtMs
        val revision=old.revise(2,1,"shop",time+250_000)
        assertEquals(time,revision.graph.row("T1").observedAtMs)
        assertTrue(revision.revise(2,1,"gallery",time+310_000).reused.isEmpty())
        assertTrue(old.revise(2,1,"gallery",time-120_000).reused.isEmpty())
    }
    @Test fun parentChangesInvalidateAnOtherwiseIdenticalChild() {
        val nodes=listOf(WorkGraph.Node("a","one"),WorkGraph.Node("b","two",setOf("a")))
        val target=WorkGraph<String>(nodes)
        val previous=nodes.associate { it.id to WorkGraph.Row(WorkGraph.State.DONE,"answer",observedAtMs=100) }
        assertTrue(target.inherit(previous,nodes,setOf("b"),150,600).isEmpty())
    }
}
