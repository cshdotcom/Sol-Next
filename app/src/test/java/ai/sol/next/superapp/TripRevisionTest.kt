package ai.sol.next.superapp

import ai.sol.next.core.graph.ItineraryPlanner
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class TripRevisionTest {
    private val today=LocalDate.of(2026,12,12)
    private val source="明天从苏州去杭州，在那住两晚，然后从杭州回苏州，再从苏州去合肥住一晚，再从合肥回苏州，帮我规划住宿吃饭，大交通用去哪儿App，小交通用高德App，只用app规划"
    @Test fun shiftsEveryLegAndPreservesNightsAppsAndReturnJourneys() {
        val p=TripRevision.preview(source,today,LocalDate.of(2027,1,2))
        assertEquals(listOf(2,4,4,5),p.after.legs.map{it.day.dayOfMonth})
        assertEquals(p.before.legs.map{it.nights},p.after.legs.map{it.nights})
        assertEquals(p.before.legs.map{it.from to it.to},p.after.legs.map{it.from to it.to})
        assertEquals(p.after.legs,ItineraryPlanner.parse(p.query,today)?.legs)
        assertTrue(p.query.contains("不预订、不下单"))
        assertTrue(p.report.contains("住宿第 2 晚"))
        assertTrue(p.report.contains("接驳待重新核验"))
        assertEquals("去哪儿",p.after.intercityApp)
        assertEquals("高德",p.after.localApp)
    }
    @Test fun originalDateContextSurvivesLaterLoadingAndAbsoluteDatesAreReplaced() {
        val original=source.replace("明天","2026-12-13")
        val p=TripRevision.preview(original,LocalDate.of(2027,2,20),LocalDate.of(2027,3,1))
        assertEquals(LocalDate.of(2026,12,13),p.before.legs.first().day)
        assertEquals(LocalDate.of(2027,3,1),p.after.legs.first().day)
        assertFalse(p.query.startsWith("2026-12-13"))
        assertEquals(p.after.legs,ItineraryPlanner.parse(p.query,today)?.legs)
    }
    @Test fun russianAndEnglishDatesAreStrictAndYearSafe() {
        assertEquals(LocalDate.of(2027,1,2),TripRevision.parseDate("2 января 2027"))
        assertEquals(LocalDate.of(2027,1,2),TripRevision.parseDate("January 2, 2027"))
        assertEquals(LocalDate.of(2026,12,31),TripRevision.parseDate("31.12.2026"))
        assertThrows(IllegalArgumentException::class.java){TripRevision.parseDate("29.02.2027")}
        assertThrows(IllegalArgumentException::class.java){TripRevision.parseDate("01/02/2027")}
        val revised=TripRevision.preview(source.replace("明天","Tomorrow "),today,LocalDate.of(2027,1,2))
        assertEquals(today.plusDays(1),revised.before.legs.first().day)
        assertEquals(LocalDate.of(2027,1,2),revised.after.legs.first().day)
    }

    @Test fun incompleteOrAmbiguousRequestsDoNotCreateFakePlans() {
        assertThrows(IllegalStateException::class.java){TripRevision.preview("帮我改机票",today,today.plusDays(1))}
        assertThrows(IllegalStateException::class.java){TripRevision.preview(source.replace("明天","2026-12-13或2026-12-14"),today,today.plusDays(1))}
    }
}
