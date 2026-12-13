package ai.sol.next.core.graph

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable enum class StepEffect { READ_ONLY, MAY_WRITE }
@Serializable enum class StepStatus { PENDING, RUNNING, DISPATCHED, WAITING_INPUT, WAITING_APPROVAL, VERIFIED, NEEDS_REVIEW, FAILED }
@Serializable enum class StepEvidenceKind { OBSERVED_RESULT, DISPATCH_ACKNOWLEDGEMENT }
@Serializable data class StepDefinition(val id:String,val instruction:String,val expectation:String="",
    val effect:StepEffect=StepEffect.MAY_WRITE,val dependsOn:List<String> = emptyList(),val confirmationRequired:Boolean=false)
@Serializable data class StepEvidence(val id:String,val source:String,val summary:String,val observedAt:Long,
    val verified:Boolean,val kind:StepEvidenceKind=StepEvidenceKind.OBSERVED_RESULT,val validUntil:Long?=null)
@Serializable data class StepRecord(val definition:StepDefinition,val status:StepStatus=StepStatus.PENDING,
    val evidence:StepEvidence?=null,val message:String="",val answer:String="",val approved:Boolean=false,val attempts:Int=0)
@Serializable data class StepExecutionState(val id:String,val owner:String,val goal:String,val steps:List<StepRecord>,val revision:Int=1)

sealed interface StepOutcome {
    data class Completed(val evidence:StepEvidence):StepOutcome
    /** The executor has not dispatched an action. The input-dependent step can be released to resume. */
    data class Waiting(val question:String):StepOutcome
    data class Failed(val reason:String,val definitelyNotDispatched:Boolean=false):StepOutcome
}

/** Persists dispatch intent before invoking an executor. Uses occurrence IDs, never text de-duplication. */
class StepExecution private constructor(initial:StepExecutionState,
    private val persist:suspend (StepExecutionState)->Unit,
    private val currentOwner:()->String,
    private val now:()->Long,
) {
    private val mutex=Mutex()
    private val mutable=MutableStateFlow(initial)
    val progress=mutable.asStateFlow()
    private suspend fun commit(next:StepExecutionState) { persist(next);mutable.value=next }
    private fun requireOwner() { check(currentOwner()==mutable.value.owner) { "Task owner changed" } }
    private fun replace(state:StepExecutionState,id:String,change:(StepRecord)->StepRecord)=state.copy(
        steps=state.steps.map { if(it.definition.id==id)change(it) else it })
    private fun valid(e:StepEvidence?)=e!=null && e.verified && e.kind==StepEvidenceKind.OBSERVED_RESULT &&
        e.id.isNotBlank() && e.source.isNotBlank() && e.summary.isNotBlank() && e.observedAt<=now() &&
        (e.validUntil==null || e.validUntil>now())

    private fun nextReady(state:StepExecutionState,reviewed:Boolean)=state.steps.firstOrNull { row ->
        (row.status==StepStatus.PENDING || reviewed && row.status==StepStatus.WAITING_APPROVAL) &&
            row.definition.dependsOn.all { id -> state.steps.single { it.definition.id==id }.status==StepStatus.VERIFIED }
    }
    /** Advances one ready occurrence. A waiting or failed independent branch does not stop other ready steps. */
    suspend fun runNext(execute:suspend (StepDefinition,String)->StepOutcome):Boolean = runNext(null,execute)
    private suspend fun runNext(reviewedRevision:Int?,execute:suspend (StepDefinition,String)->StepOutcome):Boolean {
        val claimed=mutex.withLock {
            requireOwner()
            val state=mutable.value
            // An edit may have landed while we were waiting for the display.
            if(reviewedRevision!=null && state.revision!=reviewedRevision)return false
            val next=nextReady(state,reviewedRevision!=null) ?: return false
            val id=next.definition.id
            if(next.definition.confirmationRequired && !next.approved && reviewedRevision==null) {
                commit(replace(state,id){ it.copy(status=StepStatus.WAITING_APPROVAL,message="需要确认此步骤") })
                return true
            }
            val mark=if(next.definition.effect==StepEffect.MAY_WRITE)StepStatus.DISPATCHED else StepStatus.RUNNING
            commit(replace(state,id){ it.copy(status=mark,attempts=it.attempts+1,message="",
                approved=it.approved || reviewedRevision!=null && it.definition.confirmationRequired) })
            mutable.value.steps.single { it.definition.id==id }
        }
        val id=claimed.definition.id
        val outcome=try { requireOwner();execute(claimed.definition,claimed.answer) }
        catch(cancel:CancellationException) {
            withContext(NonCancellable) { mutex.withLock {
                try { commit(replace(mutable.value,id){ it.copy(status=if(it.definition.effect==StepEffect.READ_ONLY)StepStatus.PENDING else StepStatus.NEEDS_REVIEW,
                    message="执行被中断，请核对实际结果") }) }
                catch(storage:Exception) {
                    mutable.value=replace(mutable.value,id){it.copy(status=StepStatus.NEEDS_REVIEW,message="执行中断，持久记录需核对")}
                    cancel.addSuppressed(storage)
                }
            } }
            throw cancel
        } catch(error:Exception) { StepOutcome.Failed(error.message.orEmpty().take(240)) }
        mutex.withLock {
            if(currentOwner()!=mutable.value.owner) {
                mutable.value=replace(mutable.value,id){it.copy(status=StepStatus.NEEDS_REVIEW,message="账号或会话已变化，结果待核验")}
                error("Task owner changed")
            }
            val next=when(outcome) {
                is StepOutcome.Completed -> if(valid(outcome.evidence)) claimed.copy(status=StepStatus.VERIFIED,evidence=outcome.evidence,message="")
                    else claimed.copy(status=StepStatus.NEEDS_REVIEW,message="执行回执尚无实际结果证据")
                is StepOutcome.Waiting -> claimed.copy(status=StepStatus.WAITING_INPUT,message=outcome.question.take(500))
                is StepOutcome.Failed -> claimed.copy(status=if(outcome.definitelyNotDispatched || claimed.definition.effect==StepEffect.READ_ONLY)StepStatus.FAILED else StepStatus.NEEDS_REVIEW,
                    message=outcome.reason.take(500))
            }
            commit(replace(mutable.value,id){ next })
        }
        return true
    }
    suspend fun runReady(execute:suspend (StepDefinition,String)->StepOutcome) { while(runNext(execute)) currentCoroutineContext().ensureActive() }
    /** Waiting inputs wake this coroutine directly. No additional user resume action is required. */
    suspend fun runContinuously(execute:suspend (StepDefinition,String)->StepOutcome) = runLoop(null,{},execute)
    /** One review authorizes only that revision. Finish an in-flight action before stopping for a new review. */
    suspend fun runReviewed(revision:Int,awaitSlot:suspend ()->Unit,execute:suspend (StepDefinition,String)->StepOutcome) =
        runLoop(revision,awaitSlot,execute)
    private suspend fun runLoop(reviewedRevision:Int?,awaitSlot:suspend ()->Unit,execute:suspend (StepDefinition,String)->StepOutcome) {
        while(currentCoroutineContext().isActive) {
            val seen=mutable.value
            requireOwner()
            if(reviewedRevision!=null && seen.revision!=reviewedRevision)return
            if(nextReady(seen,reviewedRevision!=null)!=null) {
                // A queued step has no dispatch intent yet, even if cancelled or the app exits here.
                awaitSlot()
                currentCoroutineContext().ensureActive()
                if(runNext(reviewedRevision,execute))continue
            }
            if(seen!==mutable.value)continue
            if(seen.steps.none { it.status in setOf(StepStatus.WAITING_INPUT,StepStatus.WAITING_APPROVAL,StepStatus.RUNNING,StepStatus.DISPATCHED) })return
            progress.first { it!==seen }
        }
    }
    /** Modify one unstarted occurrence in place. Never replay the verified prefix or overwrite an in-flight dispatch. */
    suspend fun amendPending(id:String,revision:Int,instruction:String):Boolean = mutex.withLock {
        requireOwner()
        val state=mutable.value
        val row=state.steps.singleOrNull { it.definition.id==id } ?: return false
        if(revision!=state.revision || row.status !in setOf(StepStatus.PENDING,StepStatus.WAITING_APPROVAL,StepStatus.FAILED)
            || instruction.isBlank() || row.definition.instruction==instruction.trim())return false
        if(state.steps.any { it.definition.dependsOn.contains(id) && it.status!=StepStatus.PENDING })return false
        val updated=replace(state,id){it.copy(definition=it.definition.copy(instruction=instruction.trim(),confirmationRequired=true),
            status=StepStatus.PENDING,approved=false,message="",answer="",evidence=null)}
        commit(updated.copy(revision=state.revision+1))
        true
    }
    suspend fun retry(id:String):Boolean = mutex.withLock {
        requireOwner();val row=mutable.value.steps.firstOrNull { it.definition.id==id } ?: return false
        if(row.status!=StepStatus.FAILED)return false
        commit(replace(mutable.value,id){it.copy(status=StepStatus.PENDING,message="")});true
    }
    suspend fun answer(id:String,text:String):Boolean = mutex.withLock {
        requireOwner();val row=mutable.value.steps.firstOrNull { it.definition.id==id } ?: return false
        if(row.status!=StepStatus.WAITING_INPUT || text.isBlank())return false
        commit(replace(mutable.value,id){ it.copy(status=StepStatus.PENDING,answer=text.trim().take(1000),message="") });true
    }
    suspend fun approve(id:String,revision:Int):Boolean = mutex.withLock {
        requireOwner();val state=mutable.value
        val row=state.steps.firstOrNull { it.definition.id==id } ?: return false
        if(state.revision!=revision || row.status!=StepStatus.WAITING_APPROVAL)return false
        commit(replace(state,id){it.copy(status=StepStatus.PENDING,approved=true,message="")});true
    }
    /** Reconcile an uncertain action by observation, without replaying it. */
    suspend fun reconcile(id:String,evidence:StepEvidence):Boolean = mutex.withLock {
        requireOwner();val row=mutable.value.steps.firstOrNull { it.definition.id==id } ?: return false
        if(row.status!=StepStatus.NEEDS_REVIEW || !valid(evidence))return false
        commit(replace(mutable.value,id){it.copy(status=StepStatus.VERIFIED,evidence=evidence,message="")});true
    }
    companion object {
        suspend fun open(state:StepExecutionState,persist:suspend(StepExecutionState)->Unit,
            currentOwner:()->String,now:()->Long=System::currentTimeMillis):StepExecution {
            require(state.id.isNotBlank() && state.owner==currentOwner())
            require(state.steps.map { it.definition.id }.distinct().size==state.steps.size)
            val ids=state.steps.map { it.definition.id }
            require(state.steps.withIndex().all { (i,r)->r.definition.id.isNotBlank() && r.definition.instruction.isNotBlank() && r.definition.dependsOn.all { it in ids.take(i) } })
            val recovered=state.copy(steps=state.steps.map { row ->
                val proof=row.evidence
                val expired=proof?.validUntil?.let { it<=now() }==true
                val unproven=proof==null || !proof.verified || proof.kind!=StepEvidenceKind.OBSERVED_RESULT ||
                    proof.id.isBlank() || proof.source.isBlank() || proof.summary.isBlank() || proof.observedAt>now()
                when {
                    row.status in setOf(StepStatus.RUNNING,StepStatus.DISPATCHED) || row.status==StepStatus.VERIFIED && (expired || unproven) ->
                        row.copy(status=if(row.definition.effect==StepEffect.READ_ONLY)StepStatus.PENDING else StepStatus.NEEDS_REVIEW,
                            message="从持久记录恢复，需核对实际结果")
                    else -> row
                }
            })
            persist(recovered)
            return StepExecution(recovered,persist,currentOwner,now)
        }
        fun create(id:String,owner:String,goal:String,steps:List<StepDefinition>)=StepExecutionState(id,owner,goal,steps.map(::StepRecord))
        fun label(state:StepExecutionState,language:String="zh"):String {
            val count=state.steps.count { it.status==StepStatus.VERIFIED }
            val next=state.steps.indexOfFirst { it.status!=StepStatus.VERIFIED }.let { if(it<0)state.steps.size else it+1 }
            val waiting=state.steps.count { it.status in setOf(StepStatus.WAITING_INPUT,StepStatus.WAITING_APPROVAL,StepStatus.NEEDS_REVIEW) }
            return when(language.substringBefore('-').lowercase()) {
                "ru" -> "Шаг $next/${state.steps.size} · проверено $count · ожидает $waiting"
                "en" -> "Step $next/${state.steps.size} · verified $count · waiting $waiting"
                else -> "第 $next/${state.steps.size} 步 · 已核验 $count · 待处理 $waiting"
            }
        }
    }
}
