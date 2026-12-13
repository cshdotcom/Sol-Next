package ai.sol.next.core.graph

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

internal const val spokenRoundTrips = "我明天从南通出发去北京，去北京天安门玩，然后在那住一晚，然后从北京回南通，然后再从南通去上海，然后再从上海回到南通，然后再从南通去无锡，然后再从无锡回到南通，然后再从南通到南京，然后再从南京再到南通，每到一个地方都要住一晚上，然后玩的话，无锡到太湖，南京到夫子庙。帮我规划大交通、小交通，然后帮我规划住宿、吃饭，小交通用高德 App，大交通用去哪儿 App，到一个新地方都要留一晚上，不是当天就来回，只用app规划"

class ItineraryPlannerTest {
    private val today = LocalDate.of(2026, 12, 12)
    private val request = "明天从苏州出发去杭州，去杭州灵隐寺玩，然后在那住一晚，然后从杭州回苏州，然后再从苏州去合肥，然后再从合肥回到苏州，然后再从苏州去扬州，然后再从扬州回到苏州，然后再从苏州到宁波，然后再从宁波再到苏州，每个城市住一晚，然后玩的话，扬州到瘦西湖，宁波到天一阁。请规划大交通、小交通、住宿和用餐，小交通用高德 App，大交通用去哪儿 App，只用 App 规划"

    @Test fun eightLegsAndFourNightsPreserveAllReturnVisitsAndAppRequirements() {
        val plan = requireNotNull(ItineraryPlanner.parse(request, today))
        assertEquals(listOf("苏州", "杭州", "苏州", "合肥", "苏州", "扬州", "苏州", "宁波"), plan.legs.map { it.from })
        assertEquals(listOf("杭州", "苏州", "合肥", "苏州", "扬州", "苏州", "宁波", "苏州"), plan.legs.map { it.to })
        assertEquals(listOf(1,0,1,0,1,0,1,0), plan.legs.map { it.nights })
        assertEquals(listOf(13,14,14,15,15,16,16,17), plan.legs.map { it.day.dayOfMonth })
        assertEquals(listOf("灵隐寺", "", "", "", "瘦西湖", "", "天一阁", ""), plan.legs.map { it.attraction })
        assertEquals("高德", plan.localApp)
        assertEquals("去哪儿", plan.intercityApp)
        assertTrue(plan.appOnly && plan.needsHotel && plan.needsMeals)
        assertTrue(plan.assumptions.any { "中转" in it })
        assertTrue(plan.assumptions.any { "核验" in it })
        assertTrue(plan.clarifications.isEmpty())
    }

    @Test fun repeatedDestinationAndUnknownCitiesDoNotDependOnAPlaceCatalogue() {
        val plan=requireNotNull(ItineraryPlanner.parse("明天从石河子去阿勒泰，再从阿勒泰回石河子，再从石河子去阿勒泰，再从阿勒泰回石河子，每个城市住两晚，规划住宿和吃饭",today))
        assertEquals(listOf("阿勒泰","石河子","阿勒泰","石河子"),plan.legs.map{it.to})
        assertEquals(listOf(2,0,2,0),plan.legs.map{it.nights})
        assertEquals(today.plusDays(5),plan.legs.last().day)
    }

    @Test fun dateCrossesYearAndPerCityStayOverridesGeneralRule() {
        val plan=requireNotNull(ItineraryPlanner.parse("2026-12-31从杭州去广州，在那住两晚，然后从广州回杭州，再从杭州去厦门，再从厦门回杭州，每个城市住一晚，帮我规划酒店",today))
        assertEquals(LocalDate.of(2027,1,2),plan.legs[1].day)
        assertEquals(LocalDate.of(2027,1,3),plan.legs.last().day)
        assertEquals(2,plan.legs.first().nights)
    }

    @Test fun explicitReturnStayAndSequentialShorthandRemainOrdered() {
        val plan=requireNotNull(ItineraryPlanner.parse("明天从深圳去珠海住一晚，再回深圳，再去佛山住两晚，再回深圳，规划住宿，每次回深圳也住一晚",today))
        assertEquals(listOf("珠海","深圳","佛山","深圳"),plan.legs.map{it.to})
        assertEquals(listOf(1,1,2,1),plan.legs.map{it.nights})
        assertEquals(listOf(13,14,15,17),plan.legs.map{it.day.dayOfMonth})
    }

    @Test fun modelOptimizationTailIsNotAPlaceOrAConstraint() {
        val plan=requireNotNull(ItineraryPlanner.parse(request+"\n类似复杂任务的执行速度和能力，以及准确度提升，游戏操作提高",today))
        assertEquals(8,plan.legs.size)
        assertFalse(plan.sourceRequest.contains("执行速度"))
    }

    @Test fun incoherentRouteAndInvalidDateNeverProduceACompletePlan() {
        assertNull(ItineraryPlanner.parse("明天从杭州去广州住一晚，再从杭州回杭州，规划住宿",today))
        assertNull(ItineraryPlanner.parse("2027-02-30从杭州去广州住一晚，再从广州回杭州，规划住宿",today))
        assertNull(ItineraryPlanner.parse("明天从这里去那里住一晚，再从那里回这里，规划住宿",today))
        assertNull(ItineraryPlanner.parse("打开高德规划去宁波的路线，再打开去哪儿查价格",today))
    }

    @Test fun unsupportedLaterDepartureDoesNotSilentlyDropFromRoute() {
        assertNull(ItineraryPlanner.parse("明天从杭州去广州住一晚，再从广州回杭州，然后从杭州坐车前往未知的地方，规划住宿",today))
        val plan=requireNotNull(ItineraryPlanner.parse("明天从重庆去成都住一晚，然后从成都回重庆，大交通用去哪儿App，小交通用高德App，只用高德和去哪儿App规划",today))
        assertTrue(plan.appOnly)
    }

    @Test fun incompleteDatesAndMissingAppsAreExplicitQuestions() {
        val plan=requireNotNull(ItineraryPlanner.parse("从重庆去成都住一晚，然后从成都回重庆，规划住宿，小交通用高德App，只用app规划",today))
        assertTrue(plan.clarifications.any { "出发日期" in it })
        assertTrue(plan.clarifications.any { "大交通" in it })
        assertEquals("高德",plan.localApp)
        assertEquals("",plan.intercityApp)
    }

    @Test fun spokenRoundTripsKeepVisitsHomeAndRelativeDatesWithOrWithoutPunctuation() {
        val variants = listOf(
            spokenRoundTrips,
            spokenRoundTrips.replace("从南通出发","南通出发"),
            spokenRoundTrips.replace("明天从南通出发","从南通明天出发"),
            spokenRoundTrips.replace("去北京天安门玩","去天安门玩一玩").replace("无锡到太湖","无锡：太湖"),
            spokenRoundTrips.replace("南通出发去","南通出发，去").replace("去北京天安门玩","去天安门玩"),
            spokenRoundTrips.replace("去北京天安门玩","然后去北京天安门玩").replace("太湖，南京","太湖、南京"),
            spokenRoundTrips.replace("去北京天安门玩，", "").replace("玩的话，", "玩的话，北京天安门，"),
            spokenRoundTrips.replace(Regex("[，。、]"), ""),
            "单屏执行，$spokenRoundTrips",
            "多屏并行，$spokenRoundTrips"
        )
        val base = LocalDate.of(2026,12,29)
        for (raw in variants) {
            assertTrue(raw,TravelWorkflow.matches(raw))
            val plan = requireNotNull(ItineraryPlanner.parse(raw,base)) { raw }
            assertEquals(raw,plan.sourceRequest)
            assertEquals(listOf("南通","北京","南通","上海","南通","无锡","南通","南京","南通"),
                listOf(plan.legs.first().from) + plan.legs.map { it.to })
            assertEquals(listOf(1,0,1,0,1,0,1,0),plan.legs.map { it.nights })
            assertEquals(listOf(1L,2L,2L,3L,3L,4L,4L,5L).map(base::plusDays),plan.legs.map { it.day })
            assertEquals(raw,listOf("天安门","","","","太湖","","夫子庙",""),plan.legs.map { it.attraction })
            assertTrue(plan.appOnly && plan.needsHotel && plan.needsMeals)
            assertEquals("去哪儿",plan.intercityApp)
            assertEquals("高德",plan.localApp)
            assertTrue(plan.clarifications.toString(),plan.clarifications.isEmpty())
        }
    }

    @Test fun repeatedDestinationsKeepSeparateAttractionsAndLocalNights() {
        val raw = "大后天从西安去成都，去成都宽窄巷子玩，住一晚，从成都回西安，再去成都，去成都熊猫基地玩，住两晚，再从成都回西安，规划吃饭和住宿，跨城交通用携程App，当地交通用百度地图App"
        assertTrue(TravelWorkflow.matches(raw))
        val plan = requireNotNull(ItineraryPlanner.parse(raw,today))
        assertEquals(listOf("宽窄巷子","","熊猫基地",""),plan.legs.map { it.attraction })
        assertEquals(listOf(1,0,2,0),plan.legs.map { it.nights })
        assertEquals(today.plusDays(6),plan.legs.last().day)
        assertTrue(plan.clarifications.isEmpty())
        val ambiguous = requireNotNull(ItineraryPlanner.parse("$raw，成都到人民公园",today))
        assertTrue(ambiguous.clarifications.any { "人民公园" in it })
    }

    @Test fun mixedLengthSequentialStopsKeepTheFinalReturnAndAppNames() {
        val raw="后天从厦门到泉州，去西街玩，住两晚，然后到福州，在三坊七巷游玩，住一晚，最后回厦门，帮我规划大交通、小交通和吃饭，小交通只用高德 App，大交通仅用携程 App"
        val plan = requireNotNull(ItineraryPlanner.parse(raw,today))
        assertEquals(listOf("泉州","福州","厦门"),plan.legs.map { it.to })
        assertEquals(listOf("西街","三坊七巷",""),plan.legs.map { it.attraction })
        assertEquals(listOf(2,1,0),plan.legs.map { it.nights })
        assertEquals(listOf(2L,4L,5L).map(today::plusDays),plan.legs.map { it.day })
        assertEquals(listOf("携程","高德"),TravelWorkflow(plan).lanes)
    }

    @Test fun unresolvedDatesNightsOrAppNamesNeverCreateRunnableWork() {
        for ((raw, expected) in listOf(
            spokenRoundTrips.replace("小交通用高德 App，","") to "小交通",
            spokenRoundTrips.replace("大交通用去哪儿 App，","") to "大交通",
            spokenRoundTrips.replace("小交通用高德 App","小交通用高德或百度 App") to "小交通",
            spokenRoundTrips.replace("大交通用去哪儿 App","大交通用去哪儿 App 或携程 App") to "大交通",
            spokenRoundTrips.replace("明天","明天或后天") to "出发日期",
            spokenRoundTrips.replace("然后在那住一晚","然后在那住一晚，住两晚") to "住宿晚数"
        )) {
            val plan = requireNotNull(ItineraryPlanner.parse(raw,today))
            assertTrue(plan.clarifications.any { expected in it })
            val flow = TravelWorkflow(plan)
            assertTrue(flow.lanes.isEmpty())
            assertTrue(flow.graph.snapshot().values.all { it.state == WorkGraph.State.BLOCKED && it.result == null })
            assertTrue(expected in flow.report())
            assertTrue(flow.retryPending().lanes.isEmpty())
        }
    }
}
