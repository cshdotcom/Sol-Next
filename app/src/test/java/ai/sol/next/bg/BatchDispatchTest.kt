package ai.sol.next.bg

import ai.sol.next.core.graph.Assignment
import org.junit.Assert.*
import org.junit.Test

class BatchDispatchTest {
    @Test fun failureToCreateOneScreenLeavesThoseJobsQueuedAndOrdered() {
        val jobs=(1..9).map { Assignment("task $it","package.$it") }
        val queue=BatchDispatch(jobs) { null }
        val initial=queue.ready(emptyList()).take(4)
        val names=initial.map { jobs[it].goal }
        val started=BatchDispatch.admittedIndices(names,names.toSet(),4) { it==1 || it==3 }
        assertEquals(listOf(1,3),started)
        started.forEach(queue::admit)
        assertEquals(listOf(0,2,4,5,6,7,8),queue.ready(started))
        val remaining=mutableListOf<Int>()
        while(queue.pending.isNotEmpty()) {
            val next=queue.ready(emptyList()).first()
            queue.admit(next)
            remaining+=next
        }
        assertEquals(jobs.indices.toList(),(started+remaining).sorted())
    }

    @Test fun noDisplayNeverCreatesPhantomDeviceWorkers() {
        val tasks=listOf("first","second","background")
        assertEquals(listOf(2),BatchDispatch.admittedIndices(tasks,tasks.take(2).toSet(),3) { false })
        assertTrue(BatchDispatch.admittedIndices(tasks,tasks.toSet(),3) { false }.isEmpty())
        assertTrue(BatchDispatch.admittedIndices(tasks,tasks.toSet(),0) { true }.isEmpty())
        assertEquals(listOf(1),BatchDispatch.admittedIndices(tasks,tasks.toSet(),1) { it>0 })
    }

    @Test fun failedPrerequisitesDoNotDrainIndependentWorkOrReplayUncertainActions() {
        val jobs=listOf(Assignment("A","app.one"),Assignment("B","app.two",listOf(0)),
            Assignment("C","app.three",listOf(1)),Assignment("D","app.four"),
            Assignment("E","app.five",listOf(3)))
        val outcomes=mutableMapOf<Int,String>()
        val queue=BatchDispatch(jobs,outcomes::get)
        assertEquals(listOf(0,3),queue.ready(emptyList()))
        queue.admit(0)
        outcomes[0]="incomplete"
        assertTrue(queue.blockDependants { outcomes[it]="incomplete" })
        assertEquals(setOf(0,1,2),outcomes.keys)
        assertEquals(listOf(3),queue.ready(emptyList()))
        queue.admit(3)
        assertTrue(queue.ready(listOf(3)).isEmpty())
        outcomes[3]="done"
        assertEquals(listOf(4),queue.ready(emptyList()))
    }

    @Test fun samePackageAndIdenticalGoalsNeverHaveConcurrentWriters() {
        val queue=BatchDispatch(listOf(Assignment("A","one"),Assignment("B","one"),
            Assignment(" A ","two"),Assignment("C","three"))) { null }
        assertEquals(listOf(0,3),queue.ready(emptyList()))
        queue.admit(0)
        assertEquals(listOf(3),queue.ready(listOf(0)))
        assertEquals(listOf(1,2,3),queue.ready(emptyList()))
    }
}
