package ai.sol.next.core.graph

import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.travel.HotelQuoteEvidence
import java.time.LocalDate
import java.time.LocalTime

/** Inputs (including repeat visits) retain their ordinal. The same app never drives two screens. */
class TravelWorkflow(val plan: ItineraryPlan) {
    enum class Kind(val title:String,val fields:String) {
        TICKET("城际","出发站全名|到达站全名|车次或航班号|出发时刻HH:mm|当天到达时刻HH:mm|含币种价格"),
        HOTEL("住宿","酒店名称|每晚价格（含币种）|入住人数|房间数|房型|税费/早餐/取消政策"),
        EAT("用餐","店名|人均价（含币种）"),
        ROUTE("市内","交通方式及线路|总分钟数（整数）"),
        CHANGE("换乘","交通方式及线路|总分钟数（整数）")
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
                    for(meal in meals) add(Task("F$n-$day$meal",plan.localApp,Kind.EAT,i,
                        "${leg.to} $spot ${leg.day.plusDays(day.toLong())} $meal"))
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
    val graph=WorkGraph<List<String>>(tasks.map { WorkGraph.Node(it.id,it.lane,it.deps.toSet()) })
    val lanes=tasks.map { it.lane }.distinct()
    var reused:Set<String> = emptySet()
        private set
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
        if(plan.clarifications.isEmpty()) next.reused=next.graph.inherit(graph.snapshot(),graph.nodes,safe,now,5*60_000L)
        return next
    }
    private fun result(id:String)=graph.row(id).result.orEmpty()
    private val clock=Regex("""(?:[01]\d|2[0-3]):[0-5]\d""")
    private val service=Regex("""[A-Za-z\d]{1,3}\d{1,6}""")
    private val occupancy=Regex("""\d{1,2}\s*(?:位(?:成人)?|人|成人|guests?)""",RegexOption.IGNORE_CASE)
    private val roomCount=Regex("""\d{1,2}\s*(?:间(?:房|客房)?|rooms?)""",RegexOption.IGNORE_CASE)
    private val propertyMarker=Regex("""酒店|旅店|宾馆|旅馆|饭店|客栈|民宿|度假村|\b(?:hotel|motel|inn|hostel|resort)\b""",RegexOption.IGNORE_CASE)
    private val roomType=Regex("""大床|双床|单床|家庭房|套房|标准房|高级房|豪华房|行政房|海景房|山景房|景观房|\b(?:king|queen|twin|suite|deluxe|standard)\b""",RegexOption.IGNORE_CASE)
    private val taxIncluded=Regex("""含税|税费已含|tax(?:es)? included""",RegexOption.IGNORE_CASE)
    private val taxExcluded=Regex("""不含税|税费另(?:计|付|收)|另付税费|tax(?:es)? not included|tax(?:es)? excluded""",RegexOption.IGNORE_CASE)
    private val breakfastIncluded=Regex("""含早餐|含早|早餐已含|breakfast included""",RegexOption.IGNORE_CASE)
    private val breakfastExcluded=Regex("""不含早餐|不含早|早餐另计|早餐收费|breakfast not included|no breakfast""",RegexOption.IGNORE_CASE)
    private val cancellationIncluded=Regex("""免费取消|限时免费取消|free cancellation""",RegexOption.IGNORE_CASE)
    private val cancellationExcluded=Regex("""不可取消|不支持取消|不可退款|不退款|non-refundable|nonrefundable|no refund|not cancellable""",RegexOption.IGNORE_CASE)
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
        if(link!=null) append("${link.first} 到 ${link.second}，公交或地铁优先。")
        if(t.kind==Kind.TICKET && t.deps.isNotEmpty()) append("上一段 ${result(t.deps[0]).joinToString(" ")}，留出充足换乘时间。")
        if(t.kind==Kind.EAT) append("优先景点或住宿周边营业餐馆。")
        append("仅在${t.lane}内查看，按以下字段原文提取同一条结果：${t.kind.fields}。")
        if(t.kind==Kind.TICKET) append("注意核对日期 ${leg.day}，跨日到达需另行复核。")
        if(t.kind==Kind.HOTEL) append("入住人数、房间数、房型以及税费、早餐、取消政策必须从同一条可见报价提取；任何一项缺失或政策不明确都只能标为待核验，不得声称已核验。")
    }
    private fun hasDate(s:String,d:LocalDate):Boolean {
        val re=Regex("""(?<!\d)(?:(\d{4})[年./-])?0?${d.monthValue}[月./-]0?${d.dayOfMonth}日?(?!\d)""")
        return re.findAll(s).any { it.groupValues[1].let { year -> year.isEmpty() || year==d.year.toString() } }
    }
    /** 0 = explicit positive, 1 = explicit negative, -1 = absent or conflicting. */
    private fun policyState(text:String,positive:Regex,negative:Regex):Int {
        val hasNegative=negative.containsMatchIn(text)
        val positiveText=negative.replace(text," ")
        val hasPositive=positive.containsMatchIn(positiveText)
        return when {
            hasPositive==hasNegative -> -1
            hasPositive -> 0
            else -> 1
        }
    }
    // Claims are admitted only when their selected nodes occur together in the current app.
    fun validate(t:Task,fields:List<String>,screen:String,selected:String,hotelQuoteText:String=selected):String? {
        val leg=plan.legs[t.index]
        val compact=screen.replace(" ","")
        val group=selected.replace(" ","")
        val allowDerivedDuration = t.kind == Kind.ROUTE || t.kind == Kind.CHANGE
        if(t.kind==Kind.HOTEL && fields.size==6) {
            when {
                fields[2].isBlank() -> return "入住人数未显示，住宿待补全"
                fields[3].isBlank() -> return "房间数未显示，住宿待补全"
                fields[4].isBlank() -> return "房型未显示，住宿待补全"
                fields[5].isBlank() -> return "税费、早餐或取消政策未明确显示，住宿价格政策待核验"
            }
        }
        if(fields.size!=t.kind.fields.count { it=='|' }+1) return "字段必须来自同一个可见结果"
        for((idx,value) in fields.withIndex()) {
            if(t.kind==Kind.HOTEL && ('\n' in value || '\r' in value)) return "住宿字段跨行，无法确认来自同一条报价"
            if(value.isBlank() || value.length>64 || SolTeamJournal.clean(value,64)!=value)
                return "字段必须来自同一个可见结果"
            if(allowDerivedDuration && idx==fields.lastIndex || t.kind==Kind.HOTEL && idx==5) continue
            if(value.replace(" ","") !in group) return when {
                t.kind==Kind.HOTEL && idx==1 -> "酒店价格未出现在同一条报价中"
                t.kind==Kind.HOTEL && idx==2 -> "入住人数必须与报价出现在同一处可见内容"
                t.kind==Kind.HOTEL && idx==3 -> "房间数必须与报价出现在同一处可见内容"
                t.kind==Kind.HOTEL && idx==4 -> "房型必须与报价出现在同一处可见内容"
                else -> "字段必须来自同一个可见结果"
            }
        }
        if(selected.isBlank() || selected !in screen) return "引用行已变化"
        if(t.kind==Kind.TICKET) {
            val codes=Regex("""(?<![A-Za-z0-9])(?:[A-Za-z][A-Za-z0-9]?|[0-9][A-Za-z])\d{1,6}(?![A-Za-z0-9])""").findAll(selected).toList()
            if(codes.size>1) return "混入其他车次"
            val codeText=HotelQuoteEvidence.extract(selected).prices.fold(selected) { text, token ->
                text.replace(token," ")
            }.replace(Regex("""\d{4}[年./-]\d{1,2}[月./-]\d{1,2}日?""")," ")
            val numericCodes=Regex("""(?<![¥￥\w.:])\d{4}(?![\d.:年月/-]|\s*元)""").findAll(codeText).toList()
            if(numericCodes.size>1 || codes.isNotEmpty() && numericCodes.isNotEmpty()) return "混入其他车次"
        }
        if(Regex("售罄|已售完|停运|已停业|暂无余票|订满|不可订|无房|已关店|休息中").containsMatchIn(selected)) return "该选项不可用"
        fun amount(value:String):Boolean {
            val valuePrice=HotelQuoteEvidence.extract(value).prices.singleOrNull() ?: return false
            val normalized=valuePrice.replace(" ","")
            return HotelQuoteEvidence.extract(selected).prices.any { it.replace(" ","")==normalized }
        }
        val quote=if(t.kind==Kind.HOTEL) HotelQuoteEvidence.extract(hotelQuoteText) else null
        if(t.kind==Kind.HOTEL && quote!=null) {
            val classified=quote.startingPrices+quote.nightlyPrices+quote.totalPrices
            // Adjacent cards can share the same rate or show a price on just one card.
            // Remove the claimed names once so a compound room name stays intact.
            val remainder=selected.replaceFirst(fields[0]," ").replaceFirst(fields[4]," ")
            if(quote.nightlyPrices.distinct().size>1 || quote.prices.any { it !in classified } ||
                propertyMarker.containsMatchIn(remainder) || roomType.containsMatchIn(remainder))
                return "同一界面区域含多条未能唯一对应的报价，住宿待核验"
        }
        fun isExplicitNightlyPrice(value:String):Boolean {
            val normalized=value.replace(" ","")
            return quote?.nightlyPrices.orEmpty()
                .any { it.replace(" ","")==normalized }
        }
        fun isStartingPrice(value:String):Boolean {
            val token=HotelQuoteEvidence.extract(selected).prices.firstOrNull {
                it.replace(" ","")==value.replace(" ","")
            } ?: return true
            return quote?.startingPrices.orEmpty().any { it.replace(" ","")==token.replace(" ","") }
        }
        return when(t.kind) {
            Kind.TICKET -> {
                val (from,to,train,depart,arrive)=fields
                when {
                    !hasDate(screen,leg.day) -> "未看到目标出发日期"
                    Regex("""(?<!\d)\d{4}[年./-]\d{1,2}[月./-]\d{1,2}日?(?!\d)""").findAll(selected)
                        .any { !hasDate(it.value,leg.day) } -> "所选车次日期不符"
                    !from.contains(leg.from) || !to.contains(leg.to) || group.indexOf(from)>=group.indexOf(to) -> "站点或方向不匹配"
                    !service.matches(train) || !Regex("(?<![A-Za-z0-9])"+Regex.escape(train)+"(?![A-Za-z0-9])").containsMatchIn(selected) -> "需核对车次或航班"
                    !amount(fields.last()) -> "金额未核验"
                    !clock.matches(depart) || !clock.matches(arrive) ||
                        listOf(depart,arrive).any { !Regex("(?<![0-9])"+Regex.escape(it)+"(?![0-9])").containsMatchIn(selected) } || arrive<=depart || group.indexOf(depart)>=group.indexOf(arrive) ||
                        Regex("次日|翌日|\\+1天").containsMatchIn(group) -> "需核对跨日或到达时间"
                    t.deps.isNotEmpty() && result(t.deps.first()).getOrNull(4).orEmpty()>=depart -> "上一段到达晚于本段出发或无换乘时间"
                    else -> null
                }
            }
            Kind.HOTEL -> when {
                leg.to !in group || !hasDate(selected,leg.day) || !hasDate(selected,leg.day.plusDays(leg.nights.toLong())) -> "城市或入住、退房日未核验"
                fields.first().length<2 || !amount(fields[1]) -> "需核对酒店名与价格"
                quote?.isBlocked==true -> "报价页面受限，住宿待核验"
                isStartingPrice(fields[1]) -> "仅看到酒店起价，目标日期的可订价格待核验"
                !isExplicitNightlyPrice(fields[1]) -> "每晚价格标记未显示，无法区分单晚价与住宿总价"
                !occupancy.containsMatchIn(fields[2]) -> "入住人数未显示，住宿待补全"
                !roomCount.containsMatchIn(fields[3]) -> "房间数未显示，住宿待补全"
                !roomType.containsMatchIn(fields[4]) -> "房型未显示，住宿待补全"
                policyState(fields[5],taxIncluded,taxExcluded)<0 ||
                    policyState(fields[5],taxIncluded,taxExcluded)!=policyState(group,taxIncluded,taxExcluded) ->
                    "税费政策未明确显示，住宿价格政策待核验"
                policyState(fields[5],breakfastIncluded,breakfastExcluded)<0 ||
                    policyState(fields[5],breakfastIncluded,breakfastExcluded)!=policyState(group,breakfastIncluded,breakfastExcluded) ->
                    "早餐政策未明确显示，住宿价格政策待核验"
                policyState(fields[5],cancellationIncluded,cancellationExcluded)<0 ||
                    policyState(fields[5],cancellationIncluded,cancellationExcluded)!=policyState(group,cancellationIncluded,cancellationExcluded) ->
                    "取消政策未明确显示，住宿价格政策待核验"
                else -> null
            }
            Kind.EAT -> if(leg.to !in compact || fields.first().length<2 || !amount(fields.last())) "需核对城市、店名和人均价" else null
            Kind.ROUTE, Kind.CHANGE -> {
                val (from,to)=endpoints(t) ?: return "缺少起终点"
                val durMatch = Regex("""(?<![\d.])(?:(\d{1,2})\s*(?:小时|时)(?:\s*(\d{1,2})\s*(?:分钟|分))?|(\d{1,3})\s*(?:分钟|分|min))(?!\d)""").findAll(selected).singleOrNull()
                val parsedTotalMins = durMatch?.let { m ->
                    val (h, rem, only) = m.destructured
                    if (only.isNotEmpty()) only.toIntOrNull()
                    else {
                        val r = rem.toIntOrNull() ?: 0
                        if (r >= 60) null else h.toInt() * 60 + r
                    }
                }
                val mins = fields.last().toIntOrNull() ?: if (durMatch != null && fields.last().replace(" ", "") == durMatch.value.replace(" ", "")) parsedTotalMins else null
                if (mins == null) return "时长未核验"
                val durationMatches = parsedTotalMins != null && mins == parsedTotalMins
                val fromOk = from in compact || (from.length >= 6 && from.take(4) in compact)
                val toOk = to in compact || (to.length >= 6 && to.take(4) in compact)
                val fromIdx = if (from in compact) compact.indexOf(from) else compact.indexOf(from.take(4))
                val toIdx = if (to in compact) compact.indexOf(to) else compact.indexOf(to.take(4))
                when {
                    !fromOk || !toOk || fromIdx > toIdx -> "路线方向不符"
                    !durationMatches || mins !in 1..720 -> "需核对全程时长"
                    t.kind==Kind.CHANGE && !connectionFits(t,mins) -> "中转时间不足，需另选车次"
                    else -> null
                }
            }
        }
    }
    fun connectionFits(t:Task,minutes:Int):Boolean {
        val a=result(t.deps.first()).getOrNull(4) ?: return false
        val b=result(t.deps.last()).getOrNull(3) ?: return false
        return java.time.Duration.between(LocalTime.parse(a),LocalTime.parse(b)).toMinutes() >= minutes+60L
    }
    /**
     * Builds a structured, horizon-ready execution brief for the full multimodal [ai.sol.next.core.agent.SolGroundedAgent]
     * so complex multi-city app-only itineraries execute reliably on EITHER Virtual Display OR Main Display
     * with full vision, OCR, popup dismissal, and zero blind-loop dead-ends.
     */
    /** Only a dated, visible result can retire a ticket from the serial agent's list.
     * Notes may contain plans and guesses. Never use the note itself as screen proof. */
    internal fun observeTicket(key:String,value:String,pkg:String,labels:List<String>):Boolean {
        val ticket=byId[key]?.takeIf { it.kind==Kind.TICKET } ?: return false
        if (pkg.isBlank() || pkg!=SolInstantIntentLauncher.resolvePackageName(ticket.lane)) return false
        val fields=value.split('|').map { it.trim() }
        val screen=labels.joinToString("\n")
        val day=plan.legs[ticket.index].day
        // Do not infer the selected day from a date carousel.
        val dates=Regex("""(?<!\d)(?:\d{4}[年./-])?\d{1,2}[月./-]\d{1,2}日?(?!\d)""").findAll(screen)
        if (dates.any { !hasDate(it.value,day) }) return false
        if (labels.none { validate(ticket,fields,screen,it)==null } &&
            validate(ticket,fields,screen,screen)!=null) return false
        return graph.finishObserved(key,fields)
    }

    fun buildAgentExecutionBrief(): String = buildString {
        appendLine("【多城多阶段纯App行程规划执行蓝图（共 ${plan.legs.size} 段 · ${plan.legs.sumOf { it.nights }} 晚）】")
        appendLine("硬性约束：")
        if (plan.appOnly) appendLine("- 严格只用手机 App 真实查询核验，严禁打开网页或凭空编造车次/价格/酒店/餐馆。")
        if (plan.intercityApp.isNotBlank()) appendLine("- 大交通（高铁/航班）及住宿查询：仅使用「${plan.intercityApp}」App。")
        if (plan.localApp.isNotBlank()) appendLine("- 小交通（市内公交/地铁/接驳路线）及周边餐饮查询：仅使用「${plan.localApp}」App。")
        appendLine("- 每个过夜目的地须留宿并核对入住/退房日期，不得排成当天来回；返程中转须保证衔接时间合理（预留至少 60 分钟）。")
        appendLine("- 若指定 App 未安装或无法打开，不要声称已自动安装或继续查询；将该 App 对应事项标为待处理，并告知用户手动安装后重新提交原行程，或改用本机已安装的 App。")
        appendLine("- 住宿只在同一条可见报价内核对酒店、日期、每晚价格、入住人数、房间数、房型和价格政策；税费、早餐、取消政策须有明确原文，未知项保留待核验。")
        appendLine("分阶段核验清单（先集中打开「${plan.intercityApp}」逐段查完大交通与住宿，再集中打开「${plan.localApp}」逐城查完小交通与餐饮，减少来回切换 App 耗时）：")
        appendLine("在有日期和车次的结果页用 task_note 记录，key 为段号 T1、T2 等，value 严格按原文填写：${Kind.TICKET.fields}。已核验车票不重复查，住宿和市内事项分别核对。")
        for ((i, leg) in plan.legs.withIndex()) {
            val stayPart = if (leg.nights > 0) "，住 ${leg.nights} 晚（${leg.day}入住/${leg.day.plusDays(leg.nights.toLong())}退房）" else "（返程中转/结束）"
            val spotPart = if (leg.attraction.isNotBlank()) "，游玩：${leg.attraction}" else ""
            val mealPart = if (plan.needsMeals && (leg.nights > 0 || leg.attraction.isNotBlank())) "，并查附近餐饮" else ""
            val id="T${i+1}"
            val verified=result(id).takeIf { it.isNotEmpty() }?.joinToString(" ")
            val status=if (verified==null) "车票待核验" else "车票已核验，沿用 $verified"
            appendLine("$id. ${leg.day} ${leg.from}→${leg.to} [$status]$stayPart$spotPart$mealPart")
        }
        if (plan.clarifications.isNotEmpty()) appendLine("补充待确认项（若影响查询再询问用户）：" + plan.clarifications.joinToString("；"))
        append("执行完上述真实 App 查询后，请按日期顺序列出完整、可直接照走的行程方案（含真实查到的车次/航班与时刻价格、酒店名称、每晚价格、入住人数、房间数、房型、已核实的税费/早餐/取消政策、高德市内路线与时长、推荐餐馆及人均）。未知或未显示的政策必须标为待核验。")
    }.trim()

    fun report():String=buildString {
        val rows=graph.snapshot()
        val count=rows.values.count { it.state==WorkGraph.State.DONE }
        appendLine("**行程核对 $count/${tasks.size} 项** · ${plan.legs.size} 段 · ${plan.legs.sumOf { it.nights }} 晚")
        appendLine("大交通及住宿用${plan.intercityApp}，小交通及餐饮用${plan.localApp}。换乘预留 60 分钟为规划假设。")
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
        /** Require one unique complete offer within a compact visible proximity group. */
        fun validateHotelObservation(
            workflow:TravelWorkflow,
            task:Task,
            fields:List<String>,
            screen:String,
            elements:List<UiElement>,
        ):String? {
            require(task.kind==Kind.HOTEL)
            val candidates=hotelProximityCandidates(elements)
            if(candidates.isEmpty()) return "当前界面字段过多或无法分组，住宿待核验"
            val checks=candidates.map { candidate ->
                val selected=candidate.joinToString("\n") { it.label.trim() }
                workflow.validate(task,fields,screen,selected,hotelQuoteText=hotelVisualLines(candidate))
            }
            val valid=checks.count { it==null }
            return when {
                valid==1 -> null
                valid>1 -> "多条住宿报价同时匹配，无法确认唯一酒店与价格政策"
                else -> checks.firstOrNull { it!=null } ?: "住宿字段分散或跨度过大，无法确认来自同一条可见报价"
            }
        }

        /** Geometry-only proximity groups. UiElement has no parent/card identity. */
        fun hotelProximityCandidates(elements:List<UiElement>):List<List<UiElement>> {
            val maxSpan=280
            val maxGap=72
            val maxInlineCandidates=96
            val candidates=elements.filter { it.bounds.isValid && it.bounds.height<=maxSpan && !it.editable }
            if(candidates.isEmpty()) return emptyList()
            val parent=IntArray(candidates.size) { it }
            fun root(index:Int):Int {
                var current=index
                while(parent[current]!=current) {
                    parent[current]=parent[parent[current]]
                    current=parent[current]
                }
                return current
            }
            if(candidates.size<=maxInlineCandidates) {
                for(i in candidates.indices) for(j in i+1 until candidates.size) {
                    val a=candidates[i].bounds
                    val b=candidates[j].bounds
                    val xGap=maxOf(0,maxOf(a.left,b.left)-minOf(a.right,b.right))
                    val yGap=maxOf(0,maxOf(a.top,b.top)-minOf(a.bottom,b.bottom))
                    val connected=(xGap==0 && yGap<=maxGap) || (yGap==0 && xGap<=maxGap)
                    if(connected) {
                        val left=root(i)
                        val right=root(j)
                        if(left!=right) parent[right]=left
                    }
                }
            } else return emptyList()
            val grouped=candidates.indices.groupBy(::root).values.map { indexes -> indexes.map(candidates::get) }
            // A cluster spanning most of the display is likely merged content from
            // separate cards or a screen container, so it cannot act as quote evidence.
            return grouped.filter { group ->
                group.maxOf { it.bounds.bottom }-group.minOf { it.bounds.top }<=maxSpan &&
                group.maxOf { it.bounds.right }-group.minOf { it.bounds.left }<=840
            }
        }

        /** Join horizontally adjacent labels so a split `per night` marker stays with its amount. */
        private fun hotelVisualLines(elements:List<UiElement>):String {
            val rows=mutableListOf<MutableList<UiElement>>()
            for(element in elements.sortedWith(compareBy<UiElement> { it.bounds.centerY }.thenBy { it.bounds.left })) {
                val row=rows.firstOrNull { group ->
                    group.any { other ->
                        minOf(element.bounds.bottom,other.bounds.bottom)>maxOf(element.bounds.top,other.bounds.top)
                    }
                }
                if(row==null) rows+=mutableListOf(element) else row+=element
            }
            return rows.sortedBy { group -> group.minOf { it.bounds.centerY } }
                .joinToString("\n") { row -> row.sortedBy { it.bounds.left }.joinToString(" ") { it.label.trim() } }
        }

        fun unavailableAppGuidance(appName:String):String =
            "本机未安装或无法打开「$appName」。请先手动安装后重新提交原行程，或改用本机已安装的支持 App；该 App 对应事项尚未核验。"

        fun matches(s:String):Boolean = s.length in 12..16000 && ("从" in s || "由" in s) &&
            Regex("大交通|小交通|城际交通|市内交通|只用.{0,18}(?i:app|应用)").containsMatchIn(s) &&
            Regex("规划|安排行程|做行程|交通.{0,6}用").containsMatchIn(s) &&
            !s.trimStart().startsWith("如何") && !s.trimStart().startsWith("怎么")
    }
}
