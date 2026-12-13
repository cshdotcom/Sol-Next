package ai.sol.next.core.graph

import java.time.LocalDate

/** Dates are earliest possible departure days. Live transport results must validate feasibility. */
data class TravelLeg(
    val from: String,
    val to: String,
    val day: LocalDate,
    val nights: Int,
    val attraction: String,
)

data class ItineraryPlan(
    val legs: List<TravelLeg>,
    val appOnly: Boolean,
    val intercityApp: String,
    val localApp: String,
    val needsHotel: Boolean,
    val needsMeals: Boolean,
    val assumptions: List<String> = emptyList(),
    val clarifications: List<String> = emptyList(),
    val sourceRequest: String = "",
)

/** Extracts explicit route and service constraints. No city catalogue or generated travel facts. */
object ItineraryPlanner {
    private const val place = "([\\p{L}\\p{N}· ]{1,32}?)"
    private const val end = "(?=$|[，,。；;、！!？?\\n]|然后|接着|随后|最后|再(?:从|由|去|到|回|往)|住|留宿|玩|游玩|游览|去|并|每到|每个|到一个|帮我|请规划)"
    private const val movement = "(?:前往|返回|回到|去|往|回|到)"
    private val relative = Regex("大后天|后天|明天|明日|明早|明晚|今天|今日")
    private val explicit = Regex("(?:从|由)\\s*$place\\s*(?:(?:${relative.pattern})?出发\\s*[，,]?)?\\s*(?:再)?$movement\\s*$place$end")
    private val datedDeparture = Regex("(?:${relative.pattern})\\s*$place\\s*出发\\s*[，,]?\\s*$movement\\s*$place$end")
    private val continued = Regex("(?:(?:然后|接着|随后|最后|次日|第二天)(?:再)?|再|(?<=[，,。；;\\n])(?=回|返回))$movement\\s*$place$end")
    private val nights = Regex("(?:住|住宿|留宿|留)(?:上|下|一共|共)?([一二两三四五六七八九十\\d]+)(?:个)?(?:晚上|晚|夜)")
    private val globalNights = Regex("(?:每到(?:一个)?|每(?:个|一个)?|到一个新)(?:新)?(?:地方|地点|城市|目的地|站)[^，,。；;\\n]{0,12}?${nights.pattern}")
    private val clauseBreak = Regex("[，,。；;、！!？?\\n]+|然后|接着|随后|最后|玩的话|(?=帮我|请规划)")
    private val visit = Regex("^(?:我(?:们)?想|想|打算|准备|接下来)?(?:再)?(?:去|游览|游玩|参观|逛逛|逛|在(?=.+(?:玩|游览)$))")
    private val visitEnd = Regex("(?:游玩|游览|参观|玩一玩|玩)$")
    private val placeName = Regex(place)
    private val travelCue = Regex("旅行|旅游|行程|交通|住宿|酒店|住.{0,3}晚|留.{0,3}晚")
    private val metaBoundary = Regex("[\\n。](?:类似复杂任务|进一步提高|优化内核|类似任务的执行)")
    private data class Event(val from: String?, val to: String, val span: IntRange)

    fun parse(text: String, today: LocalDate): ItineraryPlan? {
        if (text.length !in 12..16000) return null
        val source = metaBoundary.find(text)?.let { text.substring(0, it.range.first) } ?: text
        if (!travelCue.containsMatchIn(source)) return null
        val direct = explicit.findAll(source).map {
            Event(it.groupValues[1].trim(), it.groupValues[2].trim(), it.range)
        }.toMutableList()
        // “明天某地出发” carries an origin even when the speaker omits 从.
        datedDeparture.find(source)?.let { m ->
            if (m.range.first < (direct.firstOrNull()?.span?.first ?: Int.MAX_VALUE) &&
                direct.none { it.span.overlaps(m.range) }) {
                direct.add(0, Event(m.groupValues[1].trim(), m.groupValues[2].trim(),
                    m.groups[1]!!.range.first..m.range.last))
            }
        }
        if (direct.isEmpty()) return null
        // An unsupported later route clause must not disappear from an apparently complete plan.
        val departureStarts = Regex("(?:从|由)(?=[\\p{L}])").findAll(source).toList()
        if (departureStarts.any { start -> direct.none { start.range.first in it.span } }) return null
        val implicit = continued.findAll(source).filter { m -> direct.none { it.span.overlaps(m.range) } }
            .map { Event(null, it.groupValues[1].trim(), it.range) }.toList()
        // A visit to a landmark in the just-reached city does not start an intercity leg.
        val events = mutableListOf<Event>()
        for (candidate in (direct + implicit).sortedBy { it.span.first }) {
            val previous = events.lastOrNull()?.to
            if (candidate.from == null && previous != null &&
                (candidate.to.startsWith(previous) && candidate.to != previous ||
                    source.startsWith("玩", candidate.span.last + 1) &&
                    direct.firstOrNull { it.span.first > candidate.span.last }?.from == previous)) continue
            events += candidate
        }
        if (events.size !in 2..48 || events.first().from == null) return null
        val known = direct.mapNotNull { it.from }.toSet()
        fun splitPlace(raw: String): Pair<String, String> {
            val city = known.filter { raw.startsWith(it) }.maxByOrNull { it.length } ?: raw
            return city to raw.removePrefix(city).trim()
        }
        val origin = events.first().from!!
        val overnightAll = globalNights.findAll(source).toList().map { number(it.groupValues[1]) ?: return null }.distinct()
        if (overnightAll.size > 1) return null
        val overnightHome = Regex("(?:回到?|返回)$origin[^，,。；;\\n]{0,8}(?:也|同样|每次)[^，,。；;\\n]{0,5}(?:住|留)").containsMatchIn(source)
        val targets = events.map { splitPlace(it.to).first }
        val destinations = targets.toSet()
        if ((destinations + origin).any { !validPlace(it) }) return null
        val questions = mutableListOf<String>()
        val after = events.mapIndexed { i, event ->
            source.substring(event.span.last + 1, events.getOrNull(i + 1)?.span?.first ?: source.length)
        }
        val prefix = source.take(events.first().span.first)
        val attractions = visits(prefix, after, targets, questions)
        val departureText = source.take(events.first().span.last + 1)
        val absolute = Regex("(?<!\\d)(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})日?").findAll(departureText).toList()
        if (absolute.size > 1) return null
        val relativeDates = relative.findAll(departureText).map { match -> when (match.value) {
            "大后天" -> today.plusDays(3)
            "后天" -> today.plusDays(2)
            "明天", "明日", "明早", "明晚" -> today.plusDays(1)
            else -> today
        } }.distinct().toList()
        val date = if (absolute.isNotEmpty()) {
            val m = absolute.single()
            runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull() ?: return null
        } else relativeDates.firstOrNull() ?: today
        if (relativeDates.any { it != date }) questions += "出现多个出发日期，需要确认具体日期"
        if (absolute.isEmpty() && relativeDates.isEmpty()) questions += "出发日期尚未指定"
        val legs = mutableListOf<TravelLeg>()
        var current = origin
        var day = date
        for ((index, event) in events.withIndex()) {
            if (event.from != null && event.from != current) return null
            val (target, inlineAttraction) = splitPlace(event.to)
            if (target == current) return null
            val following = after[index]
            // Global constraints near the last leg must not assign a stay to the final return.
            val localAfter = globalNights.find(following)?.let { following.substring(0, it.range.first) } ?: following
            val explicitStays = nights.findAll(localAfter).filter { match ->
                // Unqualified stays belong to the just-arrived stop. Named cities are resolved below,
                // even when the user adds their accommodation constraints after the final return leg.
                val clause=localAfter.substring(0,match.range.first).split(clauseBreak).last().trim()
                Regex("^(?:然后|接着|再|并且|并|我(?:们)?|就|在(?:那里|那|这里|当地|此地)?|那里|这里|当地|都|要|也|会|打算|准备|计划|当晚|晚上|至少|只|共|一共|\\s)*$").matches(clause)
            }.toList().map { number(it.groupValues[1]) ?: return null }
            // The city in “去某地住两晚” belongs to the leg, not every visit to that city.
            val cityStays = Regex("${Regex.escape(target)}(?:都|也)?${nights.pattern}")
                .findAll(source).filter { m -> events.none { m.range.first in it.span } }
                .toList().map { number(it.groupValues[1]) ?: return null }
            val stays = (explicitStays + cityStays).distinct()
            if (stays.size > 1) questions += "第 ${index+1} 段到达$target 后的住宿晚数不一致"
            val stay = stays.firstOrNull() ?: if (target != origin || overnightHome) overnightAll.singleOrNull() ?: 0 else 0
            val spots = (attractions[index] + inlineAttraction.takeIf { it.isNotBlank() }).filterNotNull().distinct()
            if (spots.size > 1) questions += "请确认第 ${index+1} 段在$target 的景点顺序和接驳安排"
            legs += TravelLeg(current, target, day, stay, spots.joinToString("、"))
            day = day.plusDays(stay.toLong())
            current = target
        }
        if (legs.none { it.nights > 0 } && Regex("住|过夜|留宿").containsMatchIn(source)) questions += "需要确认每站住宿晚数"
        val intercity = app(source, "大交通|城际交通|跨城交通") ?: ""
        val local = app(source, "小交通|市内交通|当地交通") ?: ""
        val only = Regex("(?:只用|仅用|只通过|只能用|全程用)[^，,。；;\\n]{0,30}?(?:App|应用|APP)(?:规划|操作|查询)?",RegexOption.IGNORE_CASE).containsMatchIn(source)
        if (intercity.isBlank()) questions += "需要指定大交通使用的 App"
        if (local.isBlank() && (only || legs.any { it.nights > 0 || it.attraction.isNotBlank() } ||
                legs.zipWithNext().any { (a, b) -> a.day == b.day })) questions += "需要指定小交通使用的 App"
        val assumptions = mutableListOf("各段日期按最早可能出发日排列，须以 App 内实际车次、航班和衔接时间核验")
        if (legs.dropLast(1).any { it.to == origin && it.nights == 0 }) assumptions += "返回出发地的中转未增加住宿晚数"
        return ItineraryPlan(legs, only, intercity, local,
            Regex("住宿|酒店|旅馆").containsMatchIn(source) || legs.any { it.nights > 0 },
            Regex("吃饭|用餐|餐饮|美食|饭店|餐厅").containsMatchIn(source), assumptions, questions, source)
    }

    /** Resolve unqualified visits in their own leg. A trailing city reference must be unambiguous. */
    private fun visits(prefix: String, after: List<String>, targets: List<String>, questions: MutableList<String>): List<Set<String>> {
        val result = List(targets.size) { linkedSetOf<String>() }
        val cities = targets.distinct().sortedByDescending { it.length }
        val nextCity = Regex("(?=(?:${cities.joinToString("|") { Regex.escape(it) }})[到去：:])")
        for (index in -1..after.lastIndex) {
            val text = if (index < 0) prefix else after[index]
            val visitsSection = text.indexOf("玩的话")
            for (raw in text.split(clauseBreak).flatMap { it.split(nextCity) }) {
                val clause = raw.trim()
                val action = visit.containsMatchIn(clause) || visitEnd.containsMatchIn(clause)
                val name = clause.replaceFirst(visit, "").replace(visitEnd, "").trim()
                val city = cities.firstOrNull { name.startsWith(it) }
                val rest = city?.let { name.removePrefix(it).trim() } ?: name
                val named = city != null && (rest.firstOrNull() in setOf('到','去','：',':') ||
                    visitsSection >= 0 && text.indexOf(raw) >= visitsSection)
                if (!action && !named) continue
                val spot = rest.trimStart('到','去','的','：',':').trim()
                if (!validPlace(spot) || spot in cities || !placeName.matches(spot) || nights.containsMatchIn(spot)) continue
                val target = if (city == null || targets.getOrNull(index) == city) index
                    else targets.indices.singleOrNull { targets[it] == city }
                if (target == null || target < 0) questions += "请明确$spot 对应哪一段行程"
                else result[target] += spot
            }
        }
        return result
    }

    private fun app(text: String, service: String): String? {
        val matches = Regex("(?:$service)\\s*(?:只|仅)?(?:使用的是|使用|用|通过)\\s*([\\p{L}\\p{N}· ]{1,24}?)(?:\\s*[Aa][Pp][Pp]|应用|(?=[，,。；;、\\n]|$))").findAll(text).toList()
        if (matches.any { Regex("^\\s*(?:或|还是|[／/])").containsMatchIn(text.drop(it.range.last+1)) }) return null
        return matches.map { it.groupValues[1].trim() }.distinct().singleOrNull()
            ?.takeUnless { "或" in it || "还是" in it }
    }
    private fun IntRange.overlaps(other: IntRange) = first <= other.last && other.first <= last
    private fun validPlace(value: String) = value.length in 2..32 && !Regex("从|然后|交通|规划|内核|任务|速度|准确度|地方|那里|那边|回到|住宿|住一|[Aa][Pp][Pp]").containsMatchIn(value)
    private fun number(value: String): Int? = (value.toIntOrNull() ?: mapOf("一" to 1,"二" to 2,"两" to 2,"三" to 3,"四" to 4,"五" to 5,"六" to 6,"七" to 7,"八" to 8,"九" to 9,"十" to 10)[value])?.takeIf { it in 0..365 }
}
