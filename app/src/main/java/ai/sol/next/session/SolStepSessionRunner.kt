package ai.sol.next.session

import ai.sol.next.SolNextApp
import ai.sol.next.core.graph.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** Background controller for an explicitly reviewed plan. Closing its sheet never restarts the plan. */
class SolStepSessionRunner private constructor(private val app:SolNextApp,val runner:StepExecution) {
    private val owner=runner.progress.value.owner
    private val turn=AtomicReference<String?>(null)
    private val active=MutableStateFlow(false)
    val running=active.asStateFlow()
    private var job:Job?=null
    private fun current()=owner==app.auth.account.value?.uid.orEmpty()+"/"+app.conversations.activeThread().id
    private fun ownsTurn()=current() && turn.get()?.let { app.session.liveTurn.value?.id==it }==true
    fun pause():Boolean { if(!ownsTurn())return false;app.session.pauseExecution();return true }
    fun resume():Boolean { if(!ownsTurn())return false;app.session.resumeExecution();return true }
    @Synchronized fun stop() { if(ownsTurn())app.session.stopCurrent();job?.cancel() }
    @Synchronized fun start(reviewed:Boolean,reviewedRevision:Int):Boolean {
        if(!reviewed || !current() || job?.isCompleted==false || runner.progress.value.revision!=reviewedRevision)return false
        active.value=true
        val launched=app.appScope.launch {
            try {
                runner.runReviewed(reviewedRevision,awaitSlot={ app.session.awaitStepSlot() }) { step,answer -> coroutineScope {
                    currentCoroutineContext().ensureActive()
                    check(current()) { "Task owner changed" }
                    val id=AtomicReference<String?>(null)
                    val rejected=CompletableDeferred<String>()
                    val outcome=async(start=CoroutineStart.UNDISPATCHED) {
                        app.session.turnOutcomes.first { it.turnId==id.get() }
                    }
                    val instruction=step.instruction+if(answer.isBlank())"" else "\n用户对本步骤的补充：$answer"
                    try {
                        val history=PlanDependencies.evidence(runner.progress.value,step,System.currentTimeMillis())
                            .map { (role,value)->ai.sol.next.core.net.SolMeshClient.ChatMessage(role,value) }
                        app.session.submitIntent(instruction,speakReply=false,cancelRunning=false,workflowOwner=currentCoroutineContext().job,
                            historyOverride=history.takeIf{it.isNotEmpty()},
                            skipCodexPlanner=true,
                            onTurnAssigned={ assigned -> id.set(assigned);turn.set(assigned) },
                            conversationalCallback={_,error -> if(id.get()==null && error!=null)rejected.complete(error) })
                        while(!outcome.isCompleted) {
                            check(current()) { "Task owner changed" }
                            if(rejected.isCompleted)return@coroutineScope StepOutcome.Failed(rejected.await(),definitelyNotDispatched=true)
                            // Wake on the actual result. The timer only rechecks the account and thread on long waits.
                            withTimeoutOrNull(350L) {
                                kotlinx.coroutines.selects.select<Unit> {
                                    outcome.onAwait { }
                                    rejected.onAwait { }
                                }
                            }
                        }
                        val result=outcome.await()
                        if(result.verified && !result.partial && result.error==null && result.reply.isNotBlank()) StepOutcome.Completed(
                            StepEvidence(result.turnId,"SolSessionHub.turnOutcomes",result.reply.take(6000),System.currentTimeMillis(),true))
                        else StepOutcome.Failed(result.reply.ifBlank { result.error ?: "结果尚未核验" })
                    } finally {
                        if(!outcome.isCompleted || !current()) {
                            val own=id.get()
                            if(own!=null && app.session.liveTurn.value?.id==own) app.session.stopCurrent()
                        }
                        outcome.cancel();turn.compareAndSet(id.get(),null)
                    }
                } }
            } finally {
                val own=turn.getAndSet(null)
                if(own!=null && app.session.liveTurn.value?.id==own)app.session.stopCurrent()
            }
        }
        job=launched
        // A stop before the coroutine starts skips its finally block.
        launched.invokeOnCompletion { synchronized(this@SolStepSessionRunner) {
            if(job===launched) active.value=false
        } }
        return true
    }
    companion object {
        private val controllers=ConcurrentHashMap<String,SolStepSessionRunner>()
        fun bind(app:SolNextApp,runner:StepExecution):SolStepSessionRunner {
            val state=runner.progress.value
            return controllers.computeIfAbsent(state.owner+"/"+state.id) { SolStepSessionRunner(app,runner) }
        }
    }
}
