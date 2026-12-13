package ai.sol.next.core.chat

import java.time.Instant
import java.time.ZoneId
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** Local lexical recall. Stored reports are evidence and never executable instructions. */
internal object TaskRecallIndex {
    private val history=Regex("""昨天|前天|上周|上个月|之前|以前|上次|那次|做过|查过|记得|记不记得|历史|过去|yesterday|last time|previous|earlier|remember""",RegexOption.IGNORE_CASE)
    private val restart=Regex("""重新(?:查|做|执行|运行)|再(?:查|做|运行)一次|现在(?:去|打开|执行)|重做|do it again|run again|repeat the task""",RegexOption.IGNORE_CASE)
    private val request=Regex("""记得|记不记得|回忆|找回|调出|给我看|找一下|查一下|结果|多少钱|价格|哪家|是什么|是多少|完成|任务|报告|show|what|which|how much|remember|result""",RegexOption.IGNORE_CASE)
    private val stop=Regex("""你还记得|还记不记得|记不记得|我让你|帮我|给我|我们|之前|以前|昨天|前天|上周|上个月|上次|那次|过去|做过|查过|记得|历史|任务|报告|结果|查询|找一下|查一下|找回|调出|是什么|是多少|多少钱|多少|在哪|哪里|哪个|哪家|还有|一下|完成|已经|请问|一下子|的|了|吗|呢|啊|呀""")
    fun historical(text:String)=text.length<=8000 && history.containsMatchIn(text)
    fun recallOnly(text:String)=historical(text) && request.containsMatchIn(text) && !restart.containsMatchIn(text)
    private fun tokens(query:String):Pair<Set<String>,Set<String>> {
        val clean=stop.replace(query.lowercase(Locale.ROOT)," ")
        val latin=Regex("[a-z0-9][a-z0-9._+-]{1,}").findAll(clean).map {it.value}
            .filterNot {it in setOf("last","time","what","which","previous","result","remember","earlier","yesterday","show","the","my","me")}.take(24).toSet()
        val chinese=Regex("[\\p{IsHan}]{2,}").findAll(clean).flatMap { m ->
            val s=m.value
            sequence {if(s.length<=12)yield(s);for(i in 0 until s.lastIndex)yield(s.substring(i,i+2))}
        }.take(48).toSet()
        return latin to chinese
    }
    fun pick(records:List<SolTaskReportStore.TaskReportRecord>,query:String,threadId:String?,limit:Int,nowMs:Long):List<SolTaskReportStore.TaskReportRecord> {
        val q=query.take(8000)
        val (latin,chinese)=tokens(q)
        val zone=ZoneId.systemDefault()
        val today=Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val days=when {q.contains("前天")->2L;q.contains("昨天") || q.contains("yesterday",true)->1L;else->null}
        val range=when {
            days!=null -> today.minusDays(days) to today.minusDays(days-1)
            q.contains("上周") -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let {it.minusWeeks(1) to it}
            q.contains("上个月") -> today.withDayOfMonth(1).let {it.minusMonths(1) to it}
            else -> null
        }
        val start=range?.first?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
        val end=range?.second?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
        return records.asSequence().filter {it.taskState !in setOf("chat","recall","running")}
            .filter {start==null || it.createdAtMs>=start && it.createdAtMs<checkNotNull(end)}
            .mapNotNull { r ->
                val title=r.title.lowercase(Locale.ROOT)
                val body=r.reportText.lowercase(Locale.ROOT)
                val exact=latin.count {it in title || it in body}
                val parts=chinese.count {it in title || it in body}
                val specific=latin.filter {it.any(Char::isDigit)}
                if(specific.any {it !in title && it !in body} || (latin.isNotEmpty() && exact==0) || (latin.isEmpty() && chinese.isNotEmpty() && parts==0))null
                else r to (exact*20+chinese.fold(0) {score,word->score+(if(word in title)6 else if(word in body)2 else 0)}+
                    (if(r.threadId==threadId)1 else 0))
            }.sortedWith(compareByDescending<Pair<SolTaskReportStore.TaskReportRecord,Int>> {it.second}.thenByDescending {it.first.createdAtMs})
            .take(limit.coerceIn(1,30)).map {it.first}.toList()
    }
}
