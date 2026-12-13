package ai.sol.next.superapp
import org.junit.Assert.*
import org.junit.Test
import java.time.*
class ReceiptCalendarTest {
    private fun parse(body:String,zone:String="Asia/Shanghai")=ReceiptCalendar.parseIcs("BEGIN:VCALENDAR\nBEGIN:VEVENT\n$body\nEND:VEVENT\nEND:VCALENDAR","selected.ics",ZoneId.of(zone))
    @Test fun allDayUsesExclusiveEndAcrossTimezones() {
        val e=parse("DTSTART;VALUE=DATE:20261213\nDTEND;VALUE=DATE:20261215\nSUMMARY:Trip").events.single()
        assertTrue(e.on(LocalDate.parse("2026-12-14"),ZoneId.of("America/Los_Angeles")))
        assertFalse(e.on(LocalDate.parse("2026-12-15"),ZoneId.of("Asia/Shanghai")))
        assertTrue(parse("DTSTART;VALUE=DATE:20261213\nDURATION:PT1H").events.isEmpty())
    }
    @Test fun utcAndZonedOvernightAreMatchedInReceiptZone() {
        val e=parse("DTSTART:20261212T180000Z\nDTEND:20261213T180000Z").events.single()
        assertTrue(e.on(LocalDate.parse("2026-12-14"),ZoneId.of("Asia/Shanghai")))
        assertFalse(e.on(LocalDate.parse("2026-12-15"),ZoneId.of("Asia/Shanghai")))
        assertEquals(Instant.parse("2026-12-13T01:00:00Z"),parse("DTSTART;TZID=Asia/Shanghai:20261213T090000").events.single().start)
    }
    @Test fun recurrenceAndDstAmbiguityBecomeGaps() {
        assertEquals(listOf("RECURRENCE"),parse("DTSTART:20261213T090000Z\nRRULE:FREQ=DAILY").gaps)
        assertTrue(parse("DTSTART;TZID=America/New_York:20261101T013000").events.isEmpty())
        assertTrue(parse("DTSTART;TZID=Unknown/Zone:20261213T090000").gaps.contains("UNREAD_EVENT"))
    }
    @Test fun foldedTitlesAndNoMatchNeverAssertNoTrip() {
        val capture=parse("DTSTART;VALUE=DATE:20261213\nSUMMARY:Conf\n erence")
        assertEquals("Conference",capture.events.single().title)
        val row=ReceiptReview.Row(source="receipt",date="2026-12-20")
        assertTrue(ReceiptCalendar.report(listOf(row),capture,ZoneId.of("UTC"),"en").contains("does not mean no trip"))
    }
}
