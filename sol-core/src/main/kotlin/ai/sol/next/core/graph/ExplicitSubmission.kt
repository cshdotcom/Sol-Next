package ai.sol.next.core.graph

/** A classifier can recommend Task mode. Only the user's mode or their explicit
 * choice can authorize a new task. In-flight controls always refer to this thread. */
object ExplicitSubmission {
    enum class Action { TALK, OFFER_TASK, START, ADD, STEER, STOP, PAUSE, RESUME }
    private val stop = setOf("停止","停止任务","结束任务","取消任务","停止执行","stop task","stop","cancel task","останови задачу")
    private val pause = setOf("暂停","暂停任务","暂停执行","pause task","pause","приостанови задачу")
    private val resume = setOf("继续","继续任务","恢复任务","继续执行","resume","resume task","продолжи задачу")
    private val retry = setOf("只重试未完成项","只补做未完成项","继续未完成的行程","继续上次行程","补做未完成行程",
        "重试未完成的行程","retry unfinished items","resume the trip","resume itinerary","продолжить маршрут")
    fun retryRequested(text:String) = text.trim().lowercase() in retry

    fun control(text:String, sameThread:Boolean, paused:Boolean):Action? {
        if (!sameThread) return null
        val q = text.trim().lowercase()
        return when {
            q in stop -> Action.STOP
            q in pause -> Action.PAUSE
            paused && q in resume -> Action.RESUME
            UnifiedInput.progress(q) || q in setOf("切回单屏","剩下改单屏","剩余任务单屏执行","改为单屏",
                "switch to one screen","use one screen for the rest") -> Action.STEER
            else -> null
        }
    }

    private val noExecution = Regex("""(?i)不要操作|别操作|无需操作|不需要操作|不要执行|请勿执行|只解释|只聊天|只讨论|仅说明|只问|do not (?:execute|operate)|не выполняй""")
    // Keep the whole input for execution. Scan the otherwise unsampled middle of long
    // requests only when a recommendation is needed, never to start an operation.
    private fun middleContainsAction(text:String, installed:Set<String>):Boolean {
        if (text.length<=2048 || text.startsWith("“") || text.startsWith("「")) return false
        var start=0
        while (start<text.length) {
            val end=minOf(text.length,start+512)
            val fragment=text.substring(start,end)
            if (UnifiedInput.requestsDevice(fragment,installed) ||
                CodexCapability.route(fragment)==CodexCapability.Lane.PHONE) return true
            if (end==text.length) break
            start+=416
        }
        return false
    }

    fun classify(text:String, sameThread:Boolean, installed:Set<String>, followUp:Boolean=false):UnifiedInput.Route {
        val q=text.trim()
        if (q.isEmpty() || noExecution.containsMatchIn(q)) return UnifiedInput.Route.CHAT
        val explicitAppPlan=TravelWorkflow.matches(q) &&
            !q.startsWith("“") && !q.startsWith("「") &&
            !q.startsWith("请解释") && !q.startsWith("为什么")
        if (retryRequested(q) || explicitAppPlan || followUp && !UnifiedInput.explanation(q))
            return if(sameThread && !followUp) UnifiedInput.Route.ADD else UnifiedInput.Route.TASK
        val local=UnifiedInput.route(q,sameThread,installed)
        if ((local==UnifiedInput.Route.CHAT || local==UnifiedInput.Route.STEER) &&
            !UnifiedInput.explanation(q) && middleContainsAction(q,installed))
            return if(sameThread) UnifiedInput.Route.ADD else UnifiedInput.Route.TASK
        return local
    }

    fun decide(taskMode:Boolean, running:Boolean, sameThread:Boolean,
               classification:UnifiedInput.Route, explicitCorrection:Boolean=false):Action {
        if (!taskMode) {
            return when {
                classification==UnifiedInput.Route.TASK || classification==UnifiedInput.Route.ADD -> Action.OFFER_TASK
                sameThread && classification==UnifiedInput.Route.STEER && explicitCorrection -> Action.OFFER_TASK
                else -> Action.TALK
            }
        }
        if (!running) return Action.START
        if (!sameThread || classification==UnifiedInput.Route.ADD) return Action.ADD
        return Action.STEER
    }
}
