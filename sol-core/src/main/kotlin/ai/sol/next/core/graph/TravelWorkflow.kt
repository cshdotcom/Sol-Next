package ai.sol.next.core.graph

import java.time.LocalDate
import java.time.LocalTime

/** Inputs (including repeat visits) retain their ordinal. The same app never drives two screens. */
class TravelWorkflow(val plan: ItineraryPlan) {
    enum class Kind(val title:String,val fields:String) {
        TICKET("城际","出发站全名|到达站全名|车次或航班号|出发时刻HH:mm|当天到达时刻HH:mm|含币种价格"),
        HOTEL("住宿","酒店名称|每晚价格（含币种）"),
        EAT("用餐","店名|人均价（含币种）"),
        ROUTE("市内","交通方式及线路|全程时长原文（含小时、分钟单位）"),
        CHANGE("换乘","交通方式及线路|全程时长原文（含小时、分钟单位）")
    }
    data class Task(val id:String,val lane:String,val kind:Kind,val index:Int,val title:String,val deps:List<String> = emptyList())
    val tasks=buildList<Task> {
        for ((i,leg) in plan.legs.withIndex()) {
            val prev=plan.legs.getOrNull(i-1)
            val transfer=prev!=null && prev.day==leg.day
            val sameDay=if(transfer) listOf("T$i") else emptyList()
            val n=i+1
            add(Task("T$n",plan.intercityApp,Kind.TICKET,i,"${leg.day} ${leg.from}→${leg.to}",sameDay))
            if(transfer) add(Task("C$n",plan.localApp,Kind.CHANGE,i,"${leg.from}中转",listOf("T$i","T$n")))
            if(leg.nights>0 && plan.needsHotel) add(Task("H$n",plan.intercityApp,Kind.HOTEL,i,
                "${leg.to} ${leg.attraction.ifBlank { "市中心" }}附近 ${leg.day}入住 ${leg.day.plusDays(leg.nights.toLong())}离店 ${leg.nights}晚"))
        }
        for((i,leg) in plan.legs.withIndex()) {
            val n=i+1
            val spot=leg.attraction
            if(leg.nights==0 && spot.isBlank()) continue
            val stay=if(leg.nights>0 && plan.needsHotel) listOf("H$n") else emptyList()
            if(plan.needsMeals) {
                for(day in 0..leg.nights) {
                    val meals=when {
                        leg.nights==0 -> listOf("午餐")
                        day==0 -> listOf("午餐","晚餐")
                        day==leg.nights -> listOf("早餐")
                        else -> listOf("早餐","午餐","晚餐")
                    }
                    // Without a named landmark the hotel is the only local search anchor.
                    val anchor = spot.ifBlank { "住处" }
                    for(meal in meals) add(Task("F$n-$day$meal",plan.localApp,Kind.EAT,i,
                        "${leg.to} ${anchor}附近 ${leg.day.plusDays(day.toLong())} $meal",
                        if (spot.isBlank()) stay else emptyList()))
                }
            }
            val via=if(stay.isEmpty()) "景点" else "住处"
            add(Task("A$n",plan.localApp,Kind.ROUTE,i,"到达站→$via",listOf("T$n")+stay))
            if(spot.isNotBlank() && stay.isNotEmpty()) {
                add(Task("P$n",plan.localApp,Kind.ROUTE,i,"住处→$spot",stay))
                add(Task("R$n",plan.localApp,Kind.ROUTE,i,"$spot→住处",stay))
            }
            if(i<plan.legs.lastIndex) add(Task("B$n",plan.localApp,Kind.ROUTE,i,"$via→离开站",stay+"T${n+1}"))
        }
    }
    val byId=tasks.associateBy { it.id }
    // Keep the checklist available for clarification. Unresolved services are never launch targets.
    private val clarification = plan.clarifications.firstOrNull() ?:
        if (tasks.any { it.lane.isBlank() }) "需要明确使用的 App" else null
    val graph=WorkGraph<List<String>>(tasks.map {
        WorkGraph.Node(it.id,it.lane.ifBlank { "待指定应用" },it.deps.toSet())
    }).also { graph ->
        if (clarification != null) graph.nodes.map { it.lane }.distinct().forEach { graph.closeLane(it, clarification) }
    }
    val lanes=if (clarification == null) tasks.map { it.lane }.distinct() else emptyList()
    var reused:Set<String> = emptySet()
        private set
    private var missedConnections: Map<String,List<String>> = emptyMap()
    /** Revise the stop identified by ordinal, even when several visits share a city. */
    fun revise(legIndex:Int,nights:Int,attraction:String,now:Long=System.currentTimeMillis()):TravelWorkflow {
        val current=plan.legs[legIndex]
        require(nights in 0..30 && attraction.length<=80 && !attraction.contains(Regex("[\\r\\n]")))
        val delta=(nights-current.nights).toLong()
        val changed=plan.legs.mapIndexed { n,leg ->when {
            n<legIndex->leg
            n==legIndex->leg.copy(nights=nights,attraction=attraction.trim())
            else->leg.copy(day=leg.day.plusDays(delta))
        } }
        val next=TravelWorkflow(plan.copy(legs=changed))
        val safe=next.tasks.filter { item ->
            val former=byId[item.id]
            val before=plan.legs[item.index]
            val after=changed[item.index]
            former==item && (before==after || (item.kind==Kind.TICKET && before.day==after.day &&
                before.from==after.from && before.to==after.to))
        }.mapTo(mutableSetOf()){it.id}
        return carryOver(next, safe, now)
    }

    /** Retry only unfinished or stale work, preserving original observation times and dependencies. */
    fun retryPending(now: Long = System.currentTimeMillis()): TravelWorkflow =
        carryOver(TravelWorkflow(plan), byId.keys, now)

    private fun carryOver(next: TravelWorkflow, safe: Set<String>, now: Long): TravelWorkflow {
        if (clarification != null || next.clarification != null) return next
        val rows = graph.snapshot()
        // An impossible connection requires a different departure. Repeating the map query alone
        // would just reuse both incompatible tickets. An unavailable map does not invalidate tickets.
        val incompatible = tasks.filter { task ->
            val row = rows.getValue(task.id)
            task.kind == Kind.CHANGE && row.state == WorkGraph.State.BLOCKED &&
                (row.reason.contains("中转时间不足") || row.reason.contains("同站换乘预留少于"))
        }.map { it.deps.last() }.toSet()
        next.reused = next.graph.inherit(rows, graph.nodes, safe - incompatible, now, 5*60_000L)
        // A new worker has no evidence that an earlier accepted tap failed.
        for ((id,row) in rows) {
            if (id in safe && row.state == WorkGraph.State.BLOCKED && row.reason.startsWith("上次点击尚未核验")) {
                next.graph.block(id, "上次点击尚未核验，请先在应用内确认结果，未自动补点")
            }
        }
        // A retained arrival fixes the transfer window. Don't select the very same failed departure.
        next.missedConnections = (missedConnections + incompatible.mapNotNull { id ->
            rows[id]?.result?.let { id to it }
        }).filter { (id, _) ->
            id in safe && id !in next.reused && next.byId[id]?.deps?.singleOrNull() in next.reused
        }
        return next
    }
    private fun result(id:String)=graph.row(id).result.orEmpty()
    private val clock=Regex("""(?:[01]\d|2[0-3]):[0-5]\d""")
    private val price=Regex("""(?:[¥￥]\s*\d{1,6}(?:\.\d{1,2})?|\d{1,6}(?:\.\d{1,2})?\s*元)""")
    private val moneyToken=Regex("""(?<![\d.])${price.pattern}(?![\d.])""")
    private val service=Regex("""[A-Za-z\d]{1,3}\d{1,6}""")
    private val dateToken = Regex("""(?<![\d.])(?:(\d{4})[年./-])?(0?[1-9]|1[0-2])[月./-](0?[1-9]|[12]\d|3[01])日?(?![\d.]|\s*(?:公里|千米|米|km|号线|折|分|星))""", RegexOption.IGNORE_CASE)
    private val duration = Regex("""(?<![\d.])(?:(\d{1,2})\s*(?:小时|时)(?:\s*(\d{1,2})\s*(?:分钟|分))?|(\d{1,3})\s*(?:分钟|分|min))(?!\d)""")
    private val hours = Regex("""(?<!\d)([01]?\d|2[0-3]):([0-5]\d)\s*[-~至–—]\s*([01]?\d|2[0-4]):([0-5]\d)(?!\d)""")
    fun endpoints(t:Task):Pair<String,String>? {
        val n=t.index+1
        val stop=plan.legs[t.index].attraction
        val hotel=if("H$n" in byId) result("H$n").firstOrNull() else stop
        return when(t.id.first()) {
            'A' -> (result("T$n").getOrNull(1) ?: return null) to (hotel ?: return null)
            'B' -> (hotel ?: return null) to (result("T${n+1}").firstOrNull() ?: return null)
            'P' -> (hotel ?: return null) to stop
            'R' -> stop to (hotel ?: return null)
            'C' -> (result("T${n-1}").getOrNull(1) ?: return null) to (result("T$n").firstOrNull() ?: return null)
            else -> null
        }
    }
    fun instructions(t:Task):String = buildString {
        val leg=plan.legs[t.index]
        append("${t.kind.title} ${t.title}。")
        val link=endpoints(t)
        if(link!=null) {
            append("${routeCity(t)} ${routeDay(t)}，${link.first} 到 ${link.second}，公交或地铁优先。")
            if (t.id.startsWith("A") || t.kind == Kind.CHANGE)
                result(t.deps.first()).getOrNull(4)?.let { append("到站时间 $it。") }
            if (t.id.startsWith("B") || t.kind == Kind.CHANGE)
                result(t.deps.last()).getOrNull(3)?.let { append("离站时间 $it，核对接驳时间。") }
        }
        if(t.kind==Kind.TICKET && t.deps.isNotEmpty()) append("上一段 ${result(t.deps[0]).joinToString(" ")}，除换站用时外至少留 60 分钟。")
        missedConnections[t.id]?.let { append("上次选择的${it.take(4).joinToString(" ")}无法衔接，请另选。") }
        if(t.kind==Kind.EAT) {
            t.deps.firstOrNull()?.let { result(it).firstOrNull() }?.let { append("住处为$it。") }
            append("查附近餐馆，选中结果须含餐别或覆盖${mealHour(t)}:00的营业时间。")
        }
        append("仅在${t.lane}内查看，按以下字段原文提取同一条结果：${t.kind.fields}。")
        if(t.kind==Kind.TICKET) append("注意核对日期 ${leg.day} 和完整站名，跨日到达需另行复核。")
    }

    private fun routeCity(t: Task) = plan.legs[t.index].let { if (t.kind == Kind.CHANGE) it.from else it.to }
    private fun routeDay(t: Task) = plan.legs[if (t.id.startsWith("B")) t.index+1 else t.index].day
    private fun dates(text: String) = dateToken.findAll(moneyToken.replace(text, " "))
    private fun MatchResult.isDay(day: LocalDate): Boolean =
        (groupValues[1].isEmpty() || groupValues[1].toInt() == day.year) &&
            groupValues[2].toInt() == day.monthValue && groupValues[3].toInt() == day.dayOfMonth

    private fun fullStation(row: String, name: String, city: String): Boolean {
        if (name == city || city !in name) return false
        // A truncated station name could turn a cross-town transfer into a same-station connection.
        return Regex(Regex.escape(name) + """(?![\p{L}\p{N}])""").containsMatchIn(row)
    }

    private fun durationMinutes(text: String, field: String): Int? {
        // Never extract the trailing 20 from “1小时20分钟”, or splice a walking leg into a total.
        val token = duration.findAll(text).singleOrNull() ?: return null
        val (hour, minute, onlyMinutes) = token.destructured
        if (field.replace(" ", "") != token.value.replace(" ", "") && field != onlyMinutes) return null
        if (onlyMinutes.isNotEmpty()) return onlyMinutes.toInt()
        val remainder = minute.toIntOrNull() ?: 0
        if (remainder >= 60) return null
        return hour.toInt() * 60 + remainder
    }

    private fun mealHour(t: Task) = when (t.title.substringAfterLast(' ')) {
        "早餐" -> 8
        "午餐" -> 12
        else -> 18
    }

    private fun servesMeal(t: Task, selected: String): Boolean {
        val time = mealHour(t) * 60
        val ranges = hours.findAll(selected).toList()
        if (ranges.isEmpty()) return "24小时营业" in selected || t.title.substringAfterLast(' ') in selected
        return ranges.any {
            val (h1, m1, h2, m2) = it.destructured
            val start = h1.toInt() * 60 + m1.toInt()
            val end = h2.toInt() * 60 + m2.toInt()
            end <= 24*60 && if (end >= start) time in start until end else time >= start || time < end
        }
    }
    // Claims are admitted only when their selected nodes occur together in the current app.
    fun validate(t:Task,fields:List<String>,screen:String,selected:String):String? {
        val leg=plan.legs[t.index]
        val compact=screen.replace(" ","")
        val group=selected.replace(" ","")
        if(fields.size!=t.kind.fields.count { it=='|' }+1 || fields.any {
            it.isBlank() || it.length>64 || SolTeamJournal.clean(it,64)!=it || it.replace(" ","") !in group
        }) return "字段必须来自同一个可见结果"
        if(selected.isBlank() || selected !in screen) return "引用行已变化"
        if(t.kind==Kind.TICKET) {
            val codes=Regex("""(?<![A-Za-z0-9])(?:[A-Za-z][A-Za-z0-9]?|[0-9][A-Za-z])\d{1,6}(?![A-Za-z0-9])""").findAll(selected).toList()
            if(codes.size>1) return "混入其他车次"
            val codeText=moneyToken.replace(selected," ").replace(Regex("""\d{4}[年./-]\d{1,2}[月./-]\d{1,2}日?""")," ")
            val numericCodes=Regex("""(?<![¥￥\w.:])\d{4}(?![\d.:年月/-]|\s*元)""").findAll(codeText).toList()
            if(numericCodes.size>1 || codes.isNotEmpty() && numericCodes.isNotEmpty()) return "混入其他车次"
        }
        if(Regex("售罄|已售完|停运|已停业|暂无余票|订满|不可订|已关店|休息中").containsMatchIn(selected)) return "该选项不可用"
        fun amount(value:String):Boolean {
            if(!price.matches(value)) return false
            return moneyToken.findAll(selected).any { it.value.replace(" ","")==value.replace(" ","") }
        }
        return when(t.kind) {
            Kind.TICKET -> {
                val (from,to,train,depart,arrive)=fields
                when {
                    dates(screen).none { it.isDay(leg.day) } -> "未看到目标出发日期"
                    dates(selected).any { !it.isDay(leg.day) } -> "所选车次日期不符"
                    !fullStation(selected,from,leg.from) || !fullStation(selected,to,leg.to) ||
                        selected.indexOf(from)>=selected.indexOf(to) -> "需核对完整站名和方向"
                    !service.matches(train) || !Regex("(?<![A-Za-z0-9])"+Regex.escape(train)+"(?![A-Za-z0-9])").containsMatchIn(selected) -> "需核对车次或航班"
                    !amount(fields.last()) -> "金额未核验"
                    !clock.matches(depart) || !clock.matches(arrive) ||
                        listOf(depart,arrive).any { !Regex("(?<![0-9])"+Regex.escape(it)+"(?![0-9])").containsMatchIn(selected) } || arrive<=depart || group.indexOf(depart)>=group.indexOf(arrive) ||
                        Regex("次日|翌日|\\+1天").containsMatchIn(group) -> "需核对跨日或到达时间"
                    t.deps.isNotEmpty() && !hasTransferTime(t.deps.first(),depart,0) -> "中转时间不足，需另选车次"
                    missedConnections[t.id]?.take(4) == fields.take(4) -> "该班次已确认无法衔接，请另选"
                    else -> null
                }
            }
            Kind.HOTEL -> when {
                leg.to !in compact || dates(screen).none { it.isDay(leg.day) } ||
                    dates(screen).none { it.isDay(leg.day.plusDays(leg.nights.toLong())) } ||
                    dates(selected).any { !it.isDay(leg.day) && !it.isDay(leg.day.plusDays(leg.nights.toLong())) } -> "城市或入住、退房日未核验"
                fields.first().length<2 || !amount(fields.last()) || moneyToken.findAll(selected).count() != 1 -> "需核对酒店名与价格"
                else -> null
            }
            Kind.EAT -> when {
                leg.to !in compact || fields.first().length<2 || !amount(fields.last()) ||
                    moneyToken.findAll(selected).count() != 1 -> "需核对城市、店名和人均价"
                !servesMeal(t,selected) -> "需核对餐别或营业时段"
                else -> null
            }
            Kind.ROUTE, Kind.CHANGE -> {
                val (from,to)=endpoints(t) ?: return "缺少起终点"
                val mins=durationMinutes(selected,fields.last()) ?: return "需核对全程时长原文"
                val day=routeDay(t)
                when {
                    routeCity(t) !in compact -> "路线城市未核验"
                    dates(selected).any { !it.isDay(day) } || dates(screen).any() &&
                        dates(screen).none { it.isDay(day) } -> "路线日期不符"
                    from !in compact || to !in compact || compact.indexOf(from)>compact.indexOf(to) -> "路线方向不符"
                    mins !in 1..720 -> "需核对全程时长"
                    t.kind==Kind.CHANGE && !connectionFits(t,mins) -> "中转时间不足，需另选车次"
                    else -> null
                }
            }
        }
    }
    fun connectionFits(t:Task,minutes:Int):Boolean {
        if (t.kind != Kind.CHANGE || minutes < 0) return false
        val b=result(t.deps.last()).getOrNull(3) ?: return false
        return hasTransferTime(t.deps.first(), b, minutes)
    }
    private fun hasTransferTime(previous:String,b:String,minutes:Int):Boolean {
        val a=result(previous).getOrNull(4) ?: return false
        if (!clock.matches(a) || !clock.matches(b)) return false
        return java.time.Duration.between(LocalTime.parse(a),LocalTime.parse(b)).toMinutes() >= minutes+60L
    }
    fun report():String=buildString {
        val rows=graph.snapshot()
        val count=rows.values.count { it.state==WorkGraph.State.DONE }
        appendLine("**行程核对 $count/${tasks.size} 项** · ${plan.legs.size} 段 · ${plan.legs.sumOf { it.nights }} 晚")
        if (clarification != null) appendLine("待确认，以下日期和清单为暂排，尚未查询。")
        appendLine("大交通及住宿用${plan.intercityApp.ifBlank { "待指定应用" }}，小交通及餐饮用${plan.localApp.ifBlank { "待指定应用" }}。换乘预留 60 分钟为规划假设。")
        if (plan.needsMeals) appendLine("餐馆按餐别或早 8 点、午 12 点、晚 6 点的营业时间筛选，具体用餐时间需结合实际抵离安排。")
        if(reused.isNotEmpty())appendLine("沿用近期查到且条件未变的 ${reused.size} 项，按原查询时间计算，实际预订前请刷新。")
        (plan.assumptions+plan.clarifications).forEach { appendLine(it) }
        for((i,leg) in plan.legs.withIndex()) {
            appendLine()
            append("**${i+1}. ${leg.day} ${leg.from} → ${leg.to}**")
            if(leg.nights>0) append(" · 住 ${leg.nights} 晚，${leg.day.plusDays(leg.nights.toLong())} 退房")
            if(leg.attraction.isNotBlank()) append(" · ${leg.attraction}")
            appendLine()
            tasks.filter { it.index==i }.forEach { t ->
                val row=rows.getValue(t.id)
                val reason=if(row.reason.startsWith("依赖项 ")) {
                    val dep=byId[row.reason.substringAfter("依赖项 ").substringBefore(" ")]
                    if(dep==null) row.reason else "需先查到${dep.kind.title}（${dep.title}）"
                } else row.reason
                appendLine("- ${if(t.id in reused) "〔沿用〕" else ""}${t.kind.title} ${if(t.kind==Kind.TICKET) "" else t.title+" "}${row.result?.joinToString(" · ") ?: "待核验 "+reason}")
            }
        }
    }.trim()
    companion object {
        fun matches(s:String):Boolean = s.length in 12..16000 && ("从" in s || "由" in s || "出发" in s) &&
            Regex("大交通|小交通|城际交通|市内交通|跨城交通|当地交通|(?:只用|仅用|只通过|只能用|全程用).{0,18}(?i:app|应用)").containsMatchIn(s) &&
            Regex("规划|安排行程|做行程|交通.{0,6}用").containsMatchIn(s) &&
            !s.trimStart().startsWith("如何") && !s.trimStart().startsWith("怎么")
    }
}
