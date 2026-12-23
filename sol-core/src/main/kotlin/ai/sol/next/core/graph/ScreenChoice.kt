package ai.sol.next.core.graph

import ai.sol.next.core.agent.LocalScreenAgent

/** A choice belongs to one run. The pool treats the chosen limit as a ceiling, not a target. */
/** Lowering concurrency never revokes an in-flight action. Only the next admissions change. */
class BatchScreenControl {
    @Volatile var single = false
        private set
    fun requestSingle() { single=true }
}

object ScreenChoice {
    enum class Mode { SINGLE, PARALLEL, CANCEL }
    data class Offer(val count: Int, val question: String, val options: List<String>) {
        fun choice(text: String, cancelled: Boolean, timeout: Boolean): Mode = when {
            timeout -> Mode.SINGLE
            cancelled -> Mode.CANCEL
            text.trim() == options[1] -> Mode.PARALLEL
            text.trim() == options[0] -> Mode.SINGLE
            else -> Mode.CANCEL
        }
    }
    private val single = Regex("""(?:不要|别|不必|不用|禁止|关闭|不要开启|不要开|别开|不允许)(?:使用|开启|开|用)?(?:多屏|多窗口|并行|分屏)|单屏|只用(?:一个|一块|1个|1块|一|1)(?:虚拟)?屏|(?:只用|仅用)?主屏(?:操作|执行)|不要分身|single[- ]screen|one screen|no parallel|do not split""",RegexOption.IGNORE_CASE)
    private val explicitMultiScreen = Regex("""(?:开启|打开|启用|用|使用|走)?(?:多(?:块|个)?虚拟屏|多屏(?:并行|协同|协作|同时|执行)?|分屏(?:并行|同时|执行)?|并行(?:多屏|虚拟屏|双屏|三屏|四屏)|双屏|三屏|四屏|同时开(?:多|两|三|四|\d+)(?:个|块)?(?:虚拟)?屏)|(?:multi[- ]?screen|multiple\s+(?:virtual\s+)?screens?|parallel\s+screens?|split[- ]?screen)""",RegexOption.IGNORE_CASE)
    private val order = Regex("""依次|按顺序|逐一|逐个|先后|串行|顺序执行|先.{1,60}再|one at a time|sequentially|in order""",RegexOption.IGNORE_CASE)
    private val prefix = Regex("""^(?:请|帮我|请帮我)?(?:单屏(?:执行|操作)?|不要多屏|不要并行|只用一个屏幕|只用一块屏幕|single screen)\s*[，,。：:；;]\s*""",RegexOption.IGNORE_CASE)
    private val explicitPackage=Regex("""(?i)\b[a-z][\w]*(?:\.[\w]+){1,}\b""")
    fun singleOnly(text:String) = single.containsMatchIn(text) || order.containsMatchIn(text)
    /**
     * Returns true ONLY when the user explicitly requests multi-screen / parallel virtual display execution.
     * Mentioning multiple apps in a normal task (e.g. "用高德和去哪儿规划行程" or "在淘宝和京东比价")
     * returns false so multi-app tasks execute reliably on a single screen without error-prone auto-splitting.
     */
    fun explicitlyRequestsMultiScreen(text:String):Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || single.containsMatchIn(clean)) return false
        return explicitMultiScreen.containsMatchIn(clean)
    }
    fun withoutMode(text:String)=text.replaceFirst(prefix,"").trim()

    /** A count limits simultaneous work, never the number of user goals. */
    private val countedScreens = Regex(
        """^(?:(?:请帮我|请|帮我)?(?:同时)?(?:使用|用|打开|开启|新建|创建|启动|开)?\s*([一两二三四双多1234])\s*(?:个|块)?(?:空白|独立|并行)?(?:虚拟)?屏(?:幕)?|(?:please\s+)?(?:use|open|create|launch|start)\s+(one|two|three|four|multiple|[1-4])\s+(?:blank\s+|parallel\s+)?(?:virtual\s+)?screens?\b(?:\s+in\s+parallel)?(?:\s+for\s+work)?)""",
        RegexOption.IGNORE_CASE,
    )
    private fun MatchResult.screenNumber() = groupValues[1].ifEmpty { groupValues[2] }
    private fun capacity(match: MatchResult): Int? {
        return when (match.screenNumber().lowercase()) {
            "一", "1", "one" -> 1
            "两", "二", "2", "two", "双" -> 2
            "三", "3", "three" -> 3
            "四", "4", "four" -> 4
            else -> null
        }
    }

    /** A request for empty displays authorizes no app launches, searches or other tasks. */
    fun standbyCount(text: String): Int? {
        val command = text.trim().trimEnd('。', '.', '!', '！')
        val match = countedScreens.matchEntire(command) ?: return null
        if ("虚拟" !in command && !command.contains("virtual", true)) return null
        if (command.startsWith(match.screenNumber())) return null
        return capacity(match) ?: 2
    }

    /** Strip only a leading mode instruction. "打开2号屏" is an address, not a count. */
    internal fun screenPrefix(text: String): String? = countedScreens.find(text)?.value

    /** A search target on the page isn't an app. Count repeated visits once for capacity only. */
    private fun appKey(goal: String): String {
        val app = LocalScreenAgent.parse(goal)?.steps?.firstOrNull()
            ?.takeIf { it.verb == LocalScreenAgent.Verb.OPEN }?.target
        val target = app ?: goal
        return explicitPackage.find(target)?.value ?: SolMultiTaskSplitter.extractTargetAppKey(target) ?:
            app?.let { SolInstantIntentLauncher.resolvePackageName(it) } ?: target
    }

    fun standbyOffer(count: Int, chinese: Boolean): Offer {
        require(count in 2..4)
        return if (chinese) Offer(count,
            "为你准备 $count 块空白虚拟屏，暂不启动应用。30 秒未选择时只开一块。",
            listOf("只开一块","打开 $count 块","取消"))
        else Offer(count,
            "Prepare $count empty virtual screens without launching apps? After 30 seconds only one will open.",
            listOf("Open one","Open $count","Cancel"))
    }

    fun offer(
        intent:String, goals:List<String>, available:Int, relay:Boolean=false, plan:AssignmentPlan?=null,
        lookup:SharedLookup?=null, travel:Boolean=false, additional:Boolean=false, chinese:Boolean=true
    ):Offer? {
        if(goals.isEmpty() || relay || single.containsMatchIn(intent) || (!travel && order.containsMatchIn(intent))) return null
        val labels=goals.map { SolTeamJournal.clean(it,30).ifBlank { if(chinese) "独立任务" else "Independent task" } }
        val keys=goals.mapIndexed { i,g ->
            plan?.tasks?.getOrNull(i)?.pkg ?: lookup?.apps?.getOrNull(i) ?: appKey(g)
        }
        val distinct=keys.indices.distinctBy { keys[it].lowercase() }
        val candidates=if(plan!=null && plan.tasks.size==goals.size) {
            val depths=IntArray(goals.size)
            plan.tasks.forEachIndexed { i,item ->
                if(item.dependsOn.any { it !in 0 until i }) return null
                depths[i]=(item.dependsOn.maxOfOrNull { depths[it] } ?: -1)+1
            }
            goals.indices.groupBy { depths[it] }.values.map { group -> group.distinctBy { keys[it] } }.maxByOrNull { it.size }.orEmpty()
        } else distinct
        val requested = countedScreens.find(intent.trim())?.let(::capacity) ?: 4
        val count=minOf(available.coerceIn(0,requested),candidates.size)
        if(count < (if(additional) 1 else 2)) return null
        val firstWave=candidates.take(count)
        val remaining=goals.indices.filterNot { it in firstWave }
        val options=when {
            additional && chinese -> listOf("排队依次执行","另开屏执行","取消新增任务")
            additional -> listOf("Queue for later","Use extra screen","Cancel new task")
            chinese -> listOf("单屏依次执行","多屏并行执行","取消本次任务")
            else -> listOf("Use one screen","Use multiple screens","Cancel this task")
        }
        val prompt=buildString {
            if(chinese) {
                appendLine(when {
                    additional -> "当前任务正在进行。新任务不依赖它，建议另用 $count 块虚拟屏，避免打断当前操作。"
                    travel -> "城际与市内信息可以分开查，建议用 $count 块虚拟屏减少等待。涉及接驳的步骤会等站点确认后再做。"
                    lookup!=null -> "可在${lookup.apps.joinToString("、").take(55)}分别${lookup.action}同一对象，互不依赖。建议用 $count 块虚拟屏同时查询，减少等待。"
                    else -> "以下步骤可以独立执行，建议用 $count 块虚拟屏同时处理，减少等待。"
                })
                appendLine("建议分工")
                firstWave.forEachIndexed { i,j -> appendLine("屏 ${i+1} · ${labels[j]}") }
                if(goals.size>count) appendLine("其余 ${goals.size-count} 项会按依赖和空闲情况接续。")
                if(remaining.isNotEmpty()) appendLine(remaining.joinToString("、",prefix="后续 · ",limit=3) { labels[it] })
                append(if(additional) "不另开屏也能排队执行。30 秒未选择时排队。" else "单屏也会保留所有步骤。30 秒未选择时按单屏执行。")
            } else {
                appendLine(if(additional) "The new request can run independently on $count extra screen(s) without interrupting the current task." else
                    "These steps can run independently. Using $count screens can reduce waiting.")
                firstWave.forEachIndexed { i,j -> appendLine("${i+1} · ${labels[j]}") }
                if(goals.size>count) appendLine("${goals.size-count} more steps will follow when ready.")
                if(remaining.isNotEmpty()) appendLine(remaining.joinToString(", ",prefix="Later · ",limit=3) { labels[it] })
                append(if(additional) "No reply in 30 seconds queues this task." else "All steps are kept. One screen is used after 30 seconds without a reply.")
            }
        }
        return Offer(count,prompt,options)
    }
}

data class BatchProgress(val expected:Int,val done:Int,val cancelled:Int,val pending:Int) {
    val complete get()=expected>0 && done==expected && pending==0 && cancelled==0
    val partial get()=done>0 && !complete
    val retryableCount get()=pending.coerceAtLeast(0)
    fun label(zh:Boolean=true):String = if(zh) when {
        complete -> "已完成 $done/$expected 项"
        partial && done==expected -> "已核验 $done 项，新增要求待核对"
        partial -> "部分完成 · 已核验 $done/$expected 项"
        expected>0 && cancelled==expected -> "已取消"
        else -> "待核验 · $done/$expected 项"
    } else when {
        complete -> "Completed $done/$expected"
        partial -> "Partially completed · $done/$expected verified"
        expected>0 && cancelled==expected -> "Cancelled"
        else -> "Pending verification · $done/$expected"
    }
    companion object {
        fun from(expected:Int,states:List<String>,unresolved:Boolean=false):BatchProgress {
            val total=maxOf(expected,states.size)
            val done=states.count { it=="done" }
            val cancelled=states.count { it=="cancelled" }
            return BatchProgress(total,done,cancelled,if(unresolved && done==total) 1 else total-done-cancelled)
        }
    }
}
