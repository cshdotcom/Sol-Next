package ai.sol.next.core.graph

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * One writer per app/display. Inputs are edges, not a global barrier. A waiting question
 * only parks its own node. Other ready nodes may run even on the same worker.
 */
class WorkGraph<T:Any>(val nodes: List<Node>) {
    data class Node(val id:String, val lane:String, val requires:Set<String> = emptySet())
    enum class State { READY, RUNNING, WAITING_INPUT, DONE, BLOCKED }
    data class Row<T>(val state:State, val result:T?=null, val reason:String="",val answer:String="",val observedAtMs:Long=0)
    private val table=nodes.associate { it.id to Row<T>(State.READY) }.toMutableMap()
    private val revision=MutableStateFlow(0L)
    init {
        require(nodes.size==table.size && nodes.all { it.id.isNotBlank() && it.lane.isNotBlank() })
        val order=nodes.mapIndexed { i,v -> v.id to i }.toMap()
        require(nodes.withIndex().all { (i,n)-> n.requires.all { (order[it] ?: Int.MAX_VALUE)<i } })
    }
    @Synchronized fun snapshot():Map<String,Row<T>> = table.toMap()
    @Synchronized fun row(id:String)=table.getValue(id)
    private fun update(id:String,r:Row<T>) {
        table[id]=r
        // Nodes are topologically ordered. A failure can invalidate a whole branch in one pass.
        if (r.state==State.BLOCKED) for(n in nodes) {
            if (row(n.id).state!=State.READY) continue
            val cause=n.requires.firstOrNull { row(it).state==State.BLOCKED } ?: continue
            table[n.id]=Row(State.BLOCKED,reason="依赖项 $cause 尚未核验")
        }
        revision.value++
    }
    @Synchronized private fun claim(lane:String):Node? {
        if(nodes.any { it.lane==lane && row(it.id).state==State.RUNNING }) return null
        val n=nodes.firstOrNull { it.lane==lane && row(it.id).state==State.READY &&
            it.requires.all { parent -> row(parent).state==State.DONE } } ?: return null
        update(n.id,row(n.id).copy(state=State.RUNNING))
        return n
    }
    suspend fun take(lane:String):Node? {
        while(true) {
            val seen=revision.value
            claim(lane)?.let { return it }
            if(nodes.none { it.lane==lane && row(it.id).state in setOf(State.READY,State.WAITING_INPUT,State.RUNNING) }) return null
            revision.first { it!=seen }
        }
    }
    /** Non-blocking claim for one physical worker shared by several app lanes.
     * A queued dependency never prevents a ready node in another lane from running.
     */
    @Synchronized fun claimReady(lanes:Set<String>, preferredLane:String?=null):Node? {
        if (nodes.any { it.lane in lanes && row(it.id).state==State.RUNNING }) return null
        val ready=nodes.filter { it.lane in lanes && row(it.id).state==State.READY &&
            it.requires.all { parent -> row(parent).state==State.DONE } }
        val next=ready.firstOrNull { it.lane==preferredLane } ?: ready.firstOrNull() ?: return null
        update(next.id,row(next.id).copy(state=State.RUNNING))
        return next
    }
    /** Suspends only after checking every allowed lane. User replies wake the same worker. */
    suspend fun takeReady(lanes:Set<String>, preferredLane:String?=null):Node? {
        while(true) {
            val seen=revision.value
            claimReady(lanes,preferredLane)?.let { return it }
            if (nodes.none { it.lane in lanes && row(it.id).state in setOf(State.READY,State.WAITING_INPUT,State.RUNNING) }) return null
            revision.first { it!=seen }
        }
    }
    /** A serial agent may observe a ready item before claiming a worker. Never
     * overwrite an existing result, a running worker, or an unmet dependency. */
    @Synchronized internal fun finishObserved(id:String,result:T):Boolean {
        val node=nodes.firstOrNull { it.id==id } ?: return false
        if (row(id).state!=State.READY || node.requires.any { row(it).state!=State.DONE }) return false
        update(id,Row(State.DONE,result,observedAtMs=System.currentTimeMillis()))
        return true
    }
    @Synchronized fun finish(id:String,result:T) {
        check(row(id).state==State.RUNNING)
        update(id,Row(State.DONE,result,observedAtMs=System.currentTimeMillis()))
    }
    /** Seed an unstarted revision only from completed observations on identical lanes and dependency paths.
     * A copied result retains its original observation time across any number of revisions. */
    @Synchronized internal fun inherit(previous:Map<String,Row<T>>,priorNodes:List<Node>,unchanged:Set<String>,
        now:Long,maxAgeMs:Long):Set<String> {
        check(table.values.all { it.state==State.READY && it.answer.isBlank() })
        val prior=priorNodes.associateBy{it.id}
        val kept=linkedSetOf<String>()
        for(node in nodes) {
            val old=previous[node.id] ?: continue
            if(node.id !in unchanged || node!=prior[node.id] || old.state!=State.DONE || old.result==null ||
                old.observedAtMs<=0 || now-old.observedAtMs !in 0L..maxAgeMs || !kept.containsAll(node.requires))continue
            update(node.id,old.copy(answer="",reason=""))
            kept+=node.id
        }
        return kept
    }
    @Synchronized fun park(id:String,question:String) {
        check(row(id).state==State.RUNNING)
        update(id,Row(State.WAITING_INPUT,reason=question))
    }
    @Synchronized fun answer(id:String,text:String):Boolean {
        if(row(id).state!=State.WAITING_INPUT || text.isBlank()) return false
        update(id,Row(State.READY,answer=text.trim().take(240)))
        return true
    }
    @Synchronized fun block(id:String,reason:String) {
        if(row(id).state !in setOf(State.DONE,State.BLOCKED)) update(id,Row(State.BLOCKED,reason=reason.take(128)))
    }
    @Synchronized fun closeLane(lane:String,reason:String) {
        nodes.filter { it.lane==lane }.forEach { block(it.id,reason) }
    }
}
