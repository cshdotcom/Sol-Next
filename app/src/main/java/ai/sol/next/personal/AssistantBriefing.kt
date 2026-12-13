package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

/** Read-only projection over existing local records. No model, network or task dispatch. */
object AssistantBriefing {
    enum class Kind { TODAY, TOMORROW, UPCOMING, UNFINISHED }
    data class Task(val id:String,val title:String,val state:String,val at:Long)
    private data class Row(val at:Long,val title:String,val status:String,val upcoming:Boolean)
    private val time=DateTimeFormatter.ofPattern("HH:mm")
    private val date=DateTimeFormatter.ofPattern("MM-dd")
    fun kind(text:String):Kind? {
        val clean=text.trim().lowercase(Locale.ROOT).replace(Regex("[\\s，,。？?！!]+"),"")
            .replace(Regex("^(?:请帮我|帮我|请|查看|看看|告诉我)+"),"")
        return when(clean) {
            "今天有什么安排","今天有哪些安排","今天的安排","今日安排","今天日程","今天的日程","今天有什么日程","today'sschedule","myscheduletoday" -> Kind.TODAY
            "明天有什么安排","明天有哪些安排","明天的安排","明天日程","明天的日程","明天有什么日程","tomorrow'sschedule","myscheduletomorrow" -> Kind.TOMORROW
            "最近有什么待办","最近有哪些待办","我的待办","待办事项","哪些任务没完成","未完成任务","任务进展","任务状态","unfinishedtasks","pendingtasks" -> Kind.UNFINISHED
            "我的日程","我的安排","日程概览","安排概览","myschedule" -> Kind.UPCOMING
            else -> null
        }
    }
    fun reply(app:SolNextApp,text:String):String? {
        if(kind(text)==null) return null
        val now=System.currentTimeMillis()
        val thread=app.conversations.activeThread().id
        val tasks=mutableListOf<Task>()
        app.session.liveTurn.value?.takeIf { it.threadId==thread && !it.conversational && kind(it.intentText)==null }?.let {
            tasks+=Task("session/"+it.id,it.intentText,
                if(it.active) "running" else if(it.errorMsg!=null) "error" else "recorded",now)
        }
        app.parallelTasks.tasks.value.forEach {
            tasks+=Task("parallel/"+it.id,it.title,it.status.name.lowercase(Locale.ROOT),it.startedAtMs)
        }
        val memory=app.vscreenPool.teamMemory
        val accountThread=memory.scopeId(thread)
        memory.entries.value.filter { it.thread==accountThread }.forEach {
            tasks+=Task("team/"+it.batch+"/"+it.worker,it.goal,it.state,it.at)
        }
        val followUps=if(kind(text)==Kind.UNFINISHED) AssistantFollowUps.briefing(app,now) else ""
        val base=render(text,app.routineStore.routines.value,tasks,now,ZoneId.systemDefault(),app.routineStore.loadFailed)
        val reminders=AssistantMemory.briefing(app)
        if(followUps.isBlank() && reminders.isBlank()) return base
        return listOfNotNull(base?.removeSuffix("现有记录中没有未完成任务。")?.trimEnd(),
            followUps.takeIf { it.isNotBlank() },
            reminders.takeIf { it.isNotBlank() }?.let { "个人提醒与待办\n"+it }).joinToString("\n\n")
    }

    fun render(text:String,routines:List<SolRoutine>,tasks:List<Task>,now:Long,zone:ZoneId,storeLocked:Boolean=false):String? {
        val view=kind(text) ?: return null
        val today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val first=if(view==Kind.TOMORROW) today.plusDays(1) else today
        val last=if(view==Kind.UPCOMING) first.plusDays(7) else first.plusDays(1)
        val start=first.atStartOfDay(zone).toInstant().toEpochMilli()
        val end=last.atStartOfDay(zone).toInstant().toEpochMilli()
        fun clean(s:String)=SolPrivacyRedactor.redact(s).replace('\n',' ').trim()
        fun format(ms:Long):String {
            val local=Instant.ofEpochMilli(ms).atZone(zone)
            return (if(view==Kind.UPCOMING) date.format(local)+" " else "")+time.format(local)
        }
        val rows=mutableListOf<Row>()
        val attention=mutableListOf<String>()
        for(r in routines) {
            val title=clean(r.title.ifBlank { r.prompt })
            val hasFailure=r.lastAttemptMs>r.lastSuccessMs && r.consecutiveFailures>0
            if(r.attemptId.isNotBlank() || hasFailure) {
                val state=when {
                    !r.enabled -> "已暂停，等待核对上轮结果"
                    r.attemptId.isNotBlank() -> "本轮尚未核验完成"
                    r.nextTriggerAtMs>now -> "上轮失败，下次安排 "+format(r.nextTriggerAtMs)
                    else -> "上轮失败，暂无已登记的下次执行时间"
                }
                attention+="$title · $state"
            }
            if(view==Kind.UNFINISHED) {
                if(r.enabled && !hasFailure && r.attemptId.isBlank()) {
                    val next=r.nextTriggerAtMs.takeIf { it>0L } ?:
                        SolRoutineScheduler.computeRoutineTriggerAtMs(r,now,false,TimeZone.getTimeZone(zone))
                    val whenLocal=Instant.ofEpochMilli(next).atZone(zone)
                    attention+="$title · "+date.format(whenLocal)+" "+time.format(whenLocal)+
                        if(next<now) " 已过计划时间，结果待核验" else " 待执行"
                }
                continue
            }
            if(!r.enabled) {
                if(r.lastSuccessMs in start until end && r.completedRuns>0)
                    rows+=Row(r.lastSuccessMs,title,"已核验完成",false)
                continue
            }
            if(r.intervalMinutes>0) {
                val earliest=maxOf(start,if(view==Kind.TODAY || view==Kind.UPCOMING) now else start)
                val planned=when {
                    r.nextTriggerAtMs>=earliest -> r.nextTriggerAtMs
                    else -> SolRoutineScheduler.computeRoutineTriggerAtMs(r,earliest-1,false,TimeZone.getTimeZone(zone))
                }
                if(planned in start until end) {
                    val period=r.intervalMinutes.coerceIn(15,1440)*60_000L
                    val count=1+(end-1-planned)/period
                    rows+=Row(planned,title,"每 ${r.intervalMinutes.coerceIn(15,1440)} 分钟，窗口内还有 $count 次计划",true)
                }
                continue
            }
            if(!r.repeatDaily && !r.isGoalMode) {
                val at=r.nextTriggerAtMs.takeIf { it>0 } ?: r.createdAtMs.takeIf { it>0 }?.let {
                    SolRoutineScheduler.computeNextTriggerAtMs(r.hour,r.minute,it,TimeZone.getTimeZone(zone))
                }
                if(at!=null && at in start until end)
                    rows+=Row(at,title,if(r.lastSuccessMs>=at) "已核验完成" else if(at<now) "已过计划时间，结果待核验" else "待执行",r.lastSuccessMs<at)
                continue
            }
            var day=first
            while(day<last) {
                val at=day.atTime(r.hour.coerceIn(0,23),r.minute.coerceIn(0,59)).atZone(zone).toInstant().toEpochMilli()
                if(r.createdAtMs<=at) {
                    val dayEnd=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val done=r.lastSuccessMs in at until dayEnd
                    rows+=Row(at,title,if(done) "已核验完成" else if(at<now) "已过计划时间，结果待核验" else "待执行",!done)
                }
                day=day.plusDays(1)
            }
        }
        val pending=tasks.distinctBy { it.id }.filter { it.state !in setOf("done","idle","recorded") && it.title.isNotBlank() }
        val body=buildString {
            appendLine(when(view) { Kind.TODAY -> "今天 ${first} 的安排"; Kind.TOMORROW -> "明天 ${first} 的安排"; Kind.UPCOMING -> "未来七天的安排"; Kind.UNFINISHED -> "尚未完成和需要关注的任务" })
            appendLine("本地时区 $zone。数据来自 Sol 已保存的计划和任务记录。")
            if(storeLocked) appendLine("计划库暂时无法解锁，以下计划清单不完整。")
            if(view!=Kind.UNFINISHED) {
                if(rows.isEmpty() && !storeLocked) appendLine("这个时间范围内没有已登记的 Sol 计划。")
                rows.sortedBy { it.at }.forEach { appendLine("• ${format(it.at)} · ${it.title} · ${it.status}") }
                rows.filter { it.upcoming }.groupBy { it.at/60_000L }.values.filter { it.size>1 }.forEach { conflict ->
                    appendLine("同一时间安排了 ${conflict.size} 项任务（${format(conflict.first().at)}），执行资源可能需要排队。")
                }
            }
            if(attention.isNotEmpty()) {
                appendLine("需关注的计划")
                attention.distinct().forEach { appendLine("• $it") }
            }
            if(view!=Kind.TOMORROW && pending.isNotEmpty()) {
                appendLine("当前待处理任务")
                pending.sortedByDescending { it.at }.forEach {
                    val state=when(it.state) {
                        "running" -> "执行中"; "error" -> "执行中断"; "stopped","cancelled" -> "已停止"
                        "interrupted" -> "重启后待恢复"; "human_takeover" -> "等待人工接管"
                        else -> "尚未核验完成"
                    }
                    appendLine("• ${clean(it.title)} · $state")
                }
            }
            if(view==Kind.UNFINISHED && attention.isEmpty() && pending.isEmpty() && !storeLocked)
                appendLine("现有记录中没有未完成任务。")
        }
        return body.trim()
    }
}
