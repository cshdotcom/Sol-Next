package ai.sol.next.core.graph

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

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
}
