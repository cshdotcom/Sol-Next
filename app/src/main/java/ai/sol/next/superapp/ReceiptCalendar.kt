package ai.sol.next.superapp

import java.time.*
import java.time.format.DateTimeFormatter

internal object ReceiptCalendar {
    data class Event(val title:String,val start:Instant?=null,val end:Instant?=null,val first:LocalDate?=null,val until:LocalDate?=null) {
        fun on(date:LocalDate,zone:ZoneId):Boolean {
            if(first!=null)return date>=first && date<(until ?: first.plusDays(1))
            val begin=start ?: return false
            val stop=end ?: begin
            val dayStart=date.atStartOfDay(zone).toInstant();val dayEnd=date.plusDays(1).atStartOfDay(zone).toInstant()
            return if(stop==begin)begin>=dayStart && begin<dayEnd else begin<dayEnd && stop>dayStart
        }
    }
    data class Capture(val source:String,val at:Instant=Instant.now(),val events:List<Event>,val gaps:List<String> = emptyList(),val from:LocalDate?=null,val until:LocalDate?=null)
    private fun value(raw:String)=raw.replace("\\n"," ").replace("\\N"," ").replace("\\,",",").replace("\\;",";").replace("\\\\","\\").take(300)
    fun parseIcs(text:String,source:String,zone:ZoneId):Capture {
        require(text.length<=2_000_000 && text.contains("BEGIN:VCALENDAR")) {"Invalid ICS / 无效 ICS / Некорректный ICS"}
        val lines=text.replace("\r\n","\n").replace("\r","\n").replace(Regex("\n[ \\t]"),"").lines()
        val events=mutableListOf<Event>();val gaps=mutableListOf<String>();var fields=mutableListOf<Pair<String,String>>();var inside=false;var nested=0;var count=0
        fun decode(key:String,v:String):Pair<LocalDate?,Instant?> {
            if(key.contains("VALUE=DATE",true) && !key.contains("VALUE=DATE-TIME",true) || Regex("[0-9]{8}").matches(v))return LocalDate.parse(v,DateTimeFormatter.BASIC_ISO_DATE) to null
            if(v.endsWith("Z"))return null to LocalDateTime.parse(v.dropLast(1),DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")).toInstant(ZoneOffset.UTC)
            val tz=Regex("(?:^|;)TZID=([^;]+)",RegexOption.IGNORE_CASE).find(key)?.groupValues?.get(1)?.trim('"')
            val actual=if(tz==null){gaps+="FLOATING_TIME";zone}else ZoneId.of(tz)
            val time=LocalDateTime.parse(v,DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss"))
            require(actual.rules.getValidOffsets(time).size==1) {"Ambiguous or missing local time"}
            return null to time.atZone(actual).toInstant()
        }
        fun finish() {
            count++;if(count>1000){gaps+="LIMIT";return}
            fun field(name:String)=fields.firstOrNull {it.first.substringBefore(';').equals(name,true)}
            if(field("STATUS")?.second.equals("CANCELLED",true))return
            if(fields.any {it.first.substringBefore(';').uppercase() in setOf("RRULE","RDATE","EXDATE","RECURRENCE-ID")}){gaps+="RECURRENCE";return}
            try {
                val begin=field("DTSTART") ?: error("Missing DTSTART")
                val a=decode(begin.first,begin.second)
                val end=field("DTEND")?.let {decode(it.first,it.second)}
                val duration=field("DURATION")?.second?.let(Duration::parse)
                val title=value(field("SUMMARY")?.second.orEmpty()).ifBlank {"(event)"}
                if(a.first!=null){
                    require(end==null || end.first!=null)
                    require(duration==null || duration.seconds%86400L==0L)
                    val stop=end?.first ?: a.first!!.plusDays(duration?.toDays() ?: 1)
                    require(stop>a.first);events+=Event(title,first=a.first,until=stop)
                } else {
                    require(end==null || end.second!=null)
                    val stop=end?.second ?: a.second!!.plus(duration ?: Duration.ZERO)
                    require(stop>=a.second);events+=Event(title,start=a.second,end=stop)
                }
            } catch(_:Exception){gaps+="UNREAD_EVENT"}
        }
        for(line in lines){
            if(line.equals("BEGIN:VEVENT",true)){inside=true;nested=0;fields=mutableListOf();continue}
            if(line.equals("END:VEVENT",true)){if(inside)finish();inside=false;continue}
            if(!inside)continue
            if(line.startsWith("BEGIN:",true)){nested++;continue}
            if(line.startsWith("END:",true)){nested--;continue}
            if(nested!=0)continue
            val split=line.indexOf(':');if(split>0)fields+=line.substring(0,split) to line.substring(split+1)
        }
        if(inside)gaps+="UNREAD_EVENT"
        return Capture(source=source,events=events,gaps=gaps.distinct())
    }
    fun report(rows:List<ReceiptReview.Row>,capture:Capture,zone:ZoneId,language:String):String {
        fun tr(zh:String,en:String,ru:String)=when(language){"en"->en;"ru"->ru;else->zh}
        return buildString {
            appendLine(tr("票据与日历核对","Receipt and calendar review","Сверка чеков с календарем"))
            appendLine("${capture.source}\n${capture.at}\n${zone.id}")
            appendLine(tr("只列日期重叠候选，不能证明支出目的、真实性或报销资格。没有候选也不能断言没有行程。",
                "Candidates overlap dates only. They do not prove expense purpose, authenticity or eligibility. No match does not mean no trip.",
                "Показаны только совпадения дат. Они не доказывают цель, подлинность или допустимость расходов. Отсутствие совпадений не означает отсутствие поездки."))
            for(gap in capture.gaps)appendLine("• "+when(gap){
                "RECURRENCE"->tr("重复事件及例外尚未展开，相关日期可能缺项。","Recurring events and exceptions were not expanded; dates may be incomplete.","Повторяющиеся события и исключения не раскрыты. Данные могут быть неполными.")
                "FLOATING_TIME"->tr("无时区时间按本次选择的时区解释。","Floating times use the selected timezone.","Время без зоны трактуется в выбранном часовом поясе.")
                "LIMIT"->tr("超过 1000 条的日历记录未读取。","Calendar records beyond 1,000 were not read.","Записи свыше 1000 не прочитаны.")
                "UNAUTHORIZED"->tr("系统日历未授权或不可用，可选择 ICS 文件。","System calendar unavailable or not authorized. Choose an ICS file.","Системный календарь недоступен или нет разрешения. Выберите ICS.")
                else->tr("部分事件无法明确解析，存在缺口。","Some events could not be parsed unambiguously.","Некоторые события не удалось однозначно разобрать.")
            })
            rows.filterNot {it.excluded}.forEach {row->
                appendLine("\n${row.source} · ${row.page} · ${row.date} · ${row.amount} ${row.currency}")
                val day=runCatching {LocalDate.parse(row.date.trim())}.getOrNull()
                if(day==null){appendLine(tr("票据日期待核对","Receipt date needs review","Проверьте дату чека"));return@forEach}
                if(capture.from!=null && (day<capture.from || day>=capture.until!!))appendLine(tr("日期超出已读取范围，请重新读取。","Date outside the captured range; read again.","Дата вне прочитанного диапазона. Прочитайте снова."))
                val matches=capture.events.filter {it.on(day,zone)}
                if(matches.isEmpty())appendLine(tr("当前资料未找到候选，日历覆盖可能不完整。","No candidate in the captured data; calendar coverage may be incomplete.","В полученных данных нет совпадений. Календарь может быть неполным."))
                matches.take(30).forEach {appendLine("• ${it.title} · "+if(it.first!=null) "${it.first} → ${it.until} "+tr("结束日不含当天","end date exclusive","конечная дата не включена") else "${it.start?.atZone(zone)} → ${it.end?.atZone(zone)}")}
                if(matches.size>30)appendLine(tr("仅显示前 30 个候选。","Only the first 30 candidates are shown.","Показаны первые 30 кандидатов."))
            }
        }
    }
}
