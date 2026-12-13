package ai.sol.next.superapp

import ai.sol.next.core.graph.ItineraryPlan
import ai.sol.next.core.graph.ItineraryPlanner
import ai.sol.next.core.graph.TravelWorkflow
import java.time.LocalDate
import java.time.temporal.ChronoUnit

object TripRevision {
    /** Explicit input formats only. Ambiguous numeric slash dates require clarification. */
    fun parseDate(text:String):LocalDate {
        val clean=text.trim()
        val formats=listOf(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE,
            java.time.format.DateTimeFormatter.ofPattern("d.M.uuuu",java.util.Locale.ROOT))+
            listOf(java.util.Locale.ENGLISH,java.util.Locale.forLanguageTag("ru")).flatMap { locale ->
                listOf("d MMMM uuuu","d MMM uuuu","MMMM d, uuuu","MMM d, uuuu").map { pattern ->
                    java.time.format.DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern)
                        .toFormatter(locale)
                }
            }
        for(format in formats) try {
            return LocalDate.parse(clean,format.withResolverStyle(java.time.format.ResolverStyle.STRICT))
        } catch(_:java.time.format.DateTimeParseException) { }
        throw IllegalArgumentException("日期格式无法明确识别，请使用 YYYY-MM-DD")
    }
    private fun normalizeDeparturePrefix(text:String):String {
        val end=Regex("从|由").find(text)?.range?.first ?: return text
        val prefix=text.take(end)
        val relatives=Regex("(?i)\\b(day after tomorrow|tomorrow|today|послезавтра|завтра|сегодня)\\b")
        val normalized=relatives.replace(prefix) { match -> when(match.value.lowercase(java.util.Locale.ROOT)) {
            "tomorrow","завтра"->"明天";"today","сегодня"->"今天";else->"后天"
        } }
        val explicit=runCatching { parseDate(normalized.trim()) }.getOrNull()
        return (explicit?.let { "$it " } ?: normalized)+text.drop(end)
    }
    data class Preview(val before:ItineraryPlan,val after:ItineraryPlan,val query:String,val report:String)
    fun preview(original:String,originalToday:LocalDate,newDeparture:LocalDate):Preview {
        val source=normalizeDeparturePrefix(original)
        val plan=ItineraryPlanner.parse(source,originalToday) ?: error("尚未识别完整往返行程，请保留出发地、各段目的地与过夜要求")
        require(plan.legs.isNotEmpty())
        val delta=ChronoUnit.DAYS.between(plan.legs.first().day,newDeparture)
        val after=plan.copy(legs=plan.legs.map { it.copy(day=it.day.plusDays(delta)) })
        val first=Regex("从|由").find(source)?.range?.first ?: error("需要明确出发地")
        val prefix=source.take(first)
        val dates=Regex("(?<!\\d)\\d{4}[-年/]\\d{1,2}[-月/]\\d{1,2}日?|大后天|后天|明天|今天")
        require(dates.findAll(prefix).count()<=1) { "开头存在多个日期，请先明确原始出发日期" }
        val newPrefix=if(dates.containsMatchIn(prefix)) dates.replaceFirst(prefix,newDeparture.toString()) else "$prefix${newDeparture} "
        val changed=newPrefix+source.drop(first)
        val check=ItineraryPlanner.parse(changed,originalToday) ?: error("修改后的行程仍需澄清，请先检查原文")
        require(check.legs==after.legs) { "修改结果与预览不一致，请先明确各段日期" }
        val query=changed+"\n仅查询并展示新方案，不预订、不下单、不取消或修改已有订单。旧报价与可用性需要重新核验。"
        val oldFlow=TravelWorkflow(plan);val newFlow=TravelWorkflow(after)
        val report=buildString {
            appendLine("行程改期对照");appendLine("出发日 ${plan.legs.first().day} → $newDeparture")
            appendLine("共 ${plan.legs.size} 段交通，${plan.legs.sumOf { it.nights }} 晚住宿")
            appendLine("大交通 ${plan.intercityApp.ifBlank { "待指定" }} · 市内交通 ${plan.localApp.ifBlank { "待指定" }}")
            plan.legs.zip(after.legs).forEachIndexed { i,(old,next) ->
                appendLine();appendLine("${i+1}. ${old.from} → ${old.to} · ${old.day} → ${next.day}")
                if(old.attraction.isNotBlank())appendLine("景点 ${old.attraction}")
                repeat(old.nights) { day -> appendLine("住宿第 ${day+1} 晚 ${old.day.plusDays(day.toLong())} → ${next.day.plusDays(day.toLong())}") }
                if(old.nights>0)appendLine("退房日 ${old.day.plusDays(old.nights.toLong())} → ${next.day.plusDays(next.nights.toLong())}")
                oldFlow.tasks.filter { it.index==i && it.kind in setOf(TravelWorkflow.Kind.ROUTE,TravelWorkflow.Kind.CHANGE) }.forEach {
                    appendLine("接驳待重新核验 · ${it.title}")
                }
            }
            appendLine();appendLine("需重新核验的清单 ${newFlow.tasks.size} 项")
            (plan.clarifications+plan.assumptions).distinct().forEach{appendLine("• $it")}
            appendLine("日期按需求中的停留时长顺移。车次、航班、房价、余量和实际接驳尚未查询；跨日交通可能需要再次调整日期。")
            appendLine();appendLine("原始需求");appendLine(original)
            appendLine();appendLine("确认后交回助手的查询");append(query)
        }
        return Preview(plan,after,query,report)
    }
}
