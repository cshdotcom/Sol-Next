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
    private const val end = "(?=$|[，,。；;\\n]|然后|接着|再(?:从|由|去|到|回|往)|住|留宿|玩|游玩|游览|并|每到|到一个)"
    private val explicit = Regex("(?:从|由)\\s*$place\\s*(?:出发)?\\s*(?:再)?(?:前往|返回|回到|去|往|回|到)\\s*$place$end")
    private val continued = Regex("(?:(?:然后|接着)(?:再)?|再)(?:前往|返回|回到|去|往|回|到)\\s*$place$end")
    private val nights = Regex("(?:住|住宿|留宿|留)(?:上|下|一共|共)?([一二两三四五六七八九十\\d]+)(?:个)?(?:晚上|晚|夜)")
    private val globalNights = Regex("(?:每到(?:一个)?|每(?:个|一个)|到一个新)(?:新)?(?:地方|城市|目的地)[^，,。；;\\n]{0,12}?(?:住|住宿|留宿|留)([一二两三四五六七八九十\\d]+)(?:个)?(?:晚上|晚|夜)")
    private val travelCue = Regex("旅行|旅游|行程|交通|住宿|酒店|住.{0,3}晚|留.{0,3}晚")
    private val metaBoundary = Regex("[\\n。](?:类似复杂任务|进一步提高|优化内核|类似任务的执行)")
    private data class Event(val from: String?, val to: String, val span: IntRange)

    fun parse(text: String, today: LocalDate): ItineraryPlan? {
        if (text.length !in 12..16000) return null
        val source = metaBoundary.find(text)?.let { text.substring(0, it.range.first) } ?: text
        if (!travelCue.containsMatchIn(source)) return null
        val direct = explicit.findAll(source).map {
            Event(it.groupValues[1].trim(), it.groupValues[2].trim(), it.range)
        }.toList()
        if (direct.isEmpty()) return null
        // An unsupported later route clause must not disappear from an apparently complete plan.
        val departureStarts = Regex("(?:从|由)(?=[\\p{L}])").findAll(source).toList()
        if (departureStarts.any { start -> direct.none { start.range.first in it.span } }) return null
        val implicit = continued.findAll(source).filter { m -> direct.none { it.span.overlaps(m.range) } }
            .map { Event(null, it.groupValues[1].trim(), it.range) }.toList()
        val events = (direct + implicit).sortedBy { it.span.first }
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
        val destinations = events.map { splitPlace(it.to).first }.toSet()
        if ((destinations + origin).any { !validPlace(it) }) return null
        val attractions = mutableMapOf<String, MutableList<String>>()
        for (city in destinations) {
            // Visit clauses can occur before or after the route. Ignore route clauses themselves.
            val refs = Regex("${Regex.escape(city)}(?:的|到|去)?([\\p{L}\\p{N}· ]{1,28}?)(?:游玩|游览|玩)(?=$|[，,。；;\\n])")
            val tailRefs = Regex("${Regex.escape(city)}(?:到|去)([\\p{L}\\p{N}· ]{1,28})(?=$|[，,。；;\\n])")
            for (m in (refs.findAll(source) + tailRefs.findAll(source))) {
                if (events.any { it.span.overlaps(m.range) }) continue
                val spot = m.groupValues[1].trim().removeSuffix("游玩").removeSuffix("游览").removeSuffix("玩")
                if (spot.isNotEmpty() && spot !in destinations && validPlace(spot)) attractions.getOrPut(city) { mutableListOf() }.add(spot)
            }
        }
        val absolute = Regex("(?<!\\d)(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})日?").findAll(source.take(events.first().span.last + 1)).toList()
        if (absolute.size > 1) return null
        val date = if (absolute.isNotEmpty()) {
            val m = absolute.single()
            runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull() ?: return null
        } else when {
            "大后天" in source.take(events.first().span.first) -> today.plusDays(3)
            "后天" in source.take(events.first().span.first) -> today.plusDays(2)
            "明天" in source.take(events.first().span.first) -> today.plusDays(1)
            else -> today
        }
        val questions = mutableListOf<String>()
        if (absolute.isEmpty() && !Regex("今天|明天|后天").containsMatchIn(source.take(events.first().span.first))) questions += "出发日期尚未指定"
        val legs = mutableListOf<TravelLeg>()
        var current = origin
        var day = date
        for ((index, event) in events.withIndex()) {
            if (event.from != null && event.from != current) return null
            val (target, inlineAttraction) = splitPlace(event.to)
            if (target == current) return null
            val after = source.substring(event.span.last + 1, events.getOrNull(index + 1)?.span?.first ?: source.length)
            // Global constraints near the last leg must not assign a stay to the final return.
            val localAfter = globalNights.find(after)?.let { after.substring(0, it.range.first) } ?: after
            val explicitStay = nights.findAll(localAfter).firstOrNull { match ->
                // Unqualified stays belong to the just-arrived stop. Named cities are resolved below,
                // even when the user adds their accommodation constraints after the final return leg.
                val clause=localAfter.substring(0,match.range.first).split(Regex("[，,。；;\\n]")).last().trim()
                Regex("^(?:然后|接着|再|并且|并|我(?:们)?|就|在(?:那里|那|这里|当地|此地)?|那里|这里|当地|都|要|也|会|打算|准备|计划|当晚|晚上|至少|只|共|一共|\\s)*$").matches(clause)
            }?.let { number(it.groupValues[1]) ?: return null }
            val cityStay = Regex("${Regex.escape(target)}(?:都|也)?(?:住|留宿|住宿|留)([一二两三四五六七八九十\\d]+)(?:个)?(?:晚上|晚|夜)")
                .find(source)?.let { number(it.groupValues[1]) ?: return null }
            val stay = explicitStay ?: cityStay ?: if (target != origin || overnightHome) overnightAll.singleOrNull() ?: 0 else 0
            val spots = (attractions[target].orEmpty() + inlineAttraction.takeIf { it.isNotBlank() }).filterNotNull().distinct()
            legs += TravelLeg(current, target, day, stay, spots.joinToString("、"))
            day = day.plusDays(stay.toLong())
            current = target
        }
        if (legs.none { it.nights > 0 } && Regex("住|过夜|留宿").containsMatchIn(source)) questions += "需要确认每站住宿晚数"
        val intercity = app(source, "大交通|城际交通|跨城交通") ?: ""
        val local = app(source, "小交通|市内交通|当地交通") ?: ""
        val only = Regex("(?:只用|仅用|只通过|只能用|全程用)[^，,。；;\\n]{0,30}?(?:App|应用|APP)(?:规划|操作|查询)?",RegexOption.IGNORE_CASE).containsMatchIn(source)
        if ((only || Regex("大交通|城际交通|跨城交通").containsMatchIn(source)) && intercity.isBlank()) questions += "需要指定大交通使用的 App"
        if ((only || Regex("小交通|市内交通|当地交通").containsMatchIn(source)) && local.isBlank()) questions += "需要指定小交通使用的 App"
        val assumptions = mutableListOf("各段日期按最早可能出发日排列，须以 App 内实际车次、航班和衔接时间核验")
        if (legs.dropLast(1).any { it.to == origin && it.nights == 0 }) assumptions += "返回出发地的中转未增加住宿晚数"
        return ItineraryPlan(legs, only, intercity, local,
            Regex("住宿|酒店|旅馆").containsMatchIn(source) || legs.any { it.nights > 0 },
            Regex("吃饭|用餐|餐饮|美食|饭店|餐厅").containsMatchIn(source), assumptions, questions, source)
    }

    private fun app(text: String, service: String): String? {
        val matches = Regex("(?:$service)\\s*(?:使用|用|通过|使用的是)\\s*([\\p{L}\\p{N}· ]{1,24}?)(?:\\s*[Aa][Pp][Pp]|应用|(?=[，,。；;\\n]|$))").findAll(text)
            .map { it.groupValues[1].trim() }.distinct().toList()
        return matches.singleOrNull()
    }
    private fun IntRange.overlaps(other: IntRange) = first <= other.last && other.first <= last
    private fun validPlace(value: String) = value.length in 2..32 && !Regex("从|然后|交通|规划|内核|任务|速度|准确度|地方|那里|那边|回到|住宿|住一|[Aa][Pp][Pp]").containsMatchIn(value)
    private fun number(value: String): Int? = (value.toIntOrNull() ?: mapOf("一" to 1,"二" to 2,"两" to 2,"三" to 3,"四" to 4,"五" to 5,"六" to 6,"七" to 7,"八" to 8,"九" to 9,"十" to 10)[value])?.takeIf { it in 0..365 }
}
