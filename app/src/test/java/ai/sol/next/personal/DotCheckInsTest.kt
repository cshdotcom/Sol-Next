// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import ai.sol.next.personal.DotCheckIns.Schedule
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DotCheckInsTest {
    private val id = "fa528a27-cc94-4faf-98ef-b887ffdb26dc"
    private val other = "e97f817c-32a7-45a5-b591-15015c0f37d8"
    private val zone = ZoneId.of("Asia/Shanghai")
    private val hour = DotCheckInRules.HOUR
    private val elapsed = 20 * hour
    private fun at(text: String, here: ZoneId = zone) =
        LocalDateTime.parse(text).atZone(here).toInstant().toEpochMilli()
    private fun item(schedule: Schedule, date: String, here: ZoneId = zone) =
        DotCheckInRules.create(id, schedule, at(date, here), elapsed, here)

    @Test fun rejectsInvalidOrUntrustedIdsAndSerializesNoTaskContent() {
        for (bad in listOf("", id.uppercase(), id + " ", id.replace("-", ""), "example@example.invalid")) {
            assertFalse(DotCheckInRules.valid(bad))
            assertThrows(IllegalArgumentException::class.java) {
                DotCheckInRules.create(bad, Schedule.DAILY, 5000, 5000, zone)
            }
        }
        val once = item(Schedule.IN_ONE_HOUR, "2026-12-16T10:10")
        val data = once.encode()
        assertEquals(listOf(once), DotCheckInRules.decode("$data\nbad\n$data"))
        assertTrue(DotCheckInRules.decode(data.replace("IN_ONE_HOUR", "OFF")).isEmpty())
        assertTrue(DotCheckInRules.decode(data.replace(id, "bad")).isEmpty())
        assertEquals(5, data.split('|').size)
    }

    @Test fun oneHourUsesElapsedTimeAndFiresExactlyOnce() {
        val once = item(Schedule.IN_ONE_HOUR, "2026-12-16T10:10")
        assertEquals(at("2026-12-16T11:10"), once.at)
        val early = DotCheckInRules.advance(listOf(once), once.at - 1, elapsed + hour - 1, zone)
        assertFalse(early.notify)
        val due = DotCheckInRules.advance(early.items, once.at + 30_000, elapsed + hour + 30_000, zone)
        assertTrue(due.notify)
        assertTrue(due.items.isEmpty())
        assertFalse(DotCheckInRules.advance(due.items, once.at + hour, elapsed + 2 * hour, zone).notify)
    }

    @Test fun manualClockChangeDoesNotAdvanceOneHourAlarm() {
        val once = item(Schedule.IN_ONE_HOUR, "2026-12-16T10:10")
        val moved = DotCheckInRules.advance(listOf(once), at("2026-12-16T18:40"),
            elapsed + hour / 2, zone, adjusted = true)
        assertFalse(moved.notify)
        assertEquals(at("2026-12-16T19:10"), moved.items.single().at)
    }

    @Test fun rebootRebasesElapsedTimeAndAvoidsStaleReplays() {
        val once = item(Schedule.IN_ONE_HOUR, "2026-12-16T10:10")
        val boot = DotCheckInRules.advance(listOf(once), once.at - 120_000, 5000, zone, rebooted = true)
        assertEquals(125_000, boot.items.single().elapsedAt)
        assertFalse(boot.notify)
        assertTrue(DotCheckInRules.advance(boot.items, once.at + 1, 125_001, zone).notify)
        val late = DotCheckInRules.advance(listOf(once), once.at + 25 * hour, 1, zone, rebooted = true)
        assertFalse(late.notify)
        assertTrue(late.items.isEmpty())
        assertEquals(listOf(120_000L, 600_000L, 1_800_000L), (0..2).map(DotCheckInRules::retry))
        assertNull(DotCheckInRules.retry(3))
    }

    @Test fun missingLoginOnlyWaitsForBoundedRetriesAndOtherLoginsCannotReceiveAnything() {
        for (attempt in 0..2) assertEquals(DotCheckInRules.Access.WAIT,
            DotCheckInRules.account("login-A", null, attempt))
        assertEquals(DotCheckInRules.Access.CLEAR, DotCheckInRules.account("login-A", null, 3))
        assertEquals(DotCheckInRules.Access.CLEAR, DotCheckInRules.account("login-A", "login-B", 0))
        assertEquals(DotCheckInRules.Access.CLEAR, DotCheckInRules.account("", "", 0))
        assertEquals(DotCheckInRules.Access.MATCH, DotCheckInRules.account("login-A", "login-A", 2))
    }

    @Test fun dailyTargetsNextLocalNineAndDoesNotRepeatAfterClockRollback() {
        val morning = item(Schedule.DAILY, "2026-12-16T08:59")
        assertEquals(at("2026-12-16T09:00"), morning.at)
        val tomorrow = at("2026-12-17T09:00")
        assertEquals(tomorrow, item(Schedule.DAILY, "2026-12-16T09:00").at)
        val delivered = DotCheckInRules.advance(listOf(morning), morning.at + 600_000, elapsed, zone)
        assertTrue(delivered.notify)
        assertEquals(tomorrow, delivered.items.single().at)
        val back = DotCheckInRules.advance(delivered.items, morning.at - hour, elapsed, zone, adjusted = true)
        assertFalse(back.notify)
        assertEquals(tomorrow, back.items.single().at)
    }

    @Test fun weekdaysSkipSaturdayAndSundayEvenWhenWakeIsLate() {
        val friday = item(Schedule.WEEKDAYS, "2026-12-18T08:00")
        val monday = at("2026-12-21T09:00")
        assertEquals(monday, item(Schedule.WEEKDAYS, "2026-12-18T09:01").at)
        assertEquals(monday, item(Schedule.WEEKDAYS, "2026-12-19T07:30").at)
        assertEquals(monday, item(Schedule.WEEKDAYS, "2026-12-20T10:00").at)
        val weekend = DotCheckInRules.advance(listOf(friday), at("2026-12-19T12:00"), elapsed, zone, rebooted = true)
        assertFalse(weekend.notify)
        assertEquals(monday, weekend.items.single().at)
        assertTrue(DotCheckInRules.advance(weekend.items, monday + 1, elapsed, zone).notify)
    }

    @Test fun springForwardAndFallBackUseWallClockInsteadOfTwentyFourHours() {
        val ny = ZoneId.of("America/New_York")
        for ((before, after, delta) in listOf(Triple("2026-03-07T08:30", "2026-03-08T09:00", 23),
            Triple("2026-10-31T08:30", "2026-11-01T09:00", 25))) {
            val row = item(Schedule.DAILY, before, ny)
            val update = DotCheckInRules.advance(listOf(row), row.at + 1, elapsed, ny)
            assertEquals(at(after, ny), update.items.single().at)
            assertEquals(delta * hour, update.items.single().at - row.at)
        }
    }

    @Test fun timezoneChangeRecomputesNineWithoutDeliveringOldLocalTime() {
        val shanghai = item(Schedule.DAILY, "2026-12-16T08:00")
        val tokyo = ZoneId.of("Asia/Tokyo")
        val moved = DotCheckInRules.advance(listOf(shanghai), at("2026-12-16T09:15", tokyo),
            elapsed, tokyo, adjusted = true)
        assertFalse(moved.notify)
        assertEquals(at("2026-12-17T09:00", tokyo), moved.items.single().at)
    }

    @Test fun coalescesMultipleTasksAndCancelsFinishedOrMissingTasksOnFullSnapshot() {
        val daily = item(Schedule.DAILY, "2026-12-16T08:00")
        val records = listOf(daily, daily.copy(id = other))
        val due = DotCheckInRules.advance(records, daily.at, elapsed, zone)
        assertTrue(due.notify)
        assertEquals(2, due.items.size)
        assertEquals(listOf(daily), DotCheckInRules.reconcile(records, setOf(id), setOf(id, other)))
        assertEquals(listOf(daily), DotCheckInRules.reconcile(records, setOf(id), setOf(id)))
        assertEquals(emptyList<CheckIn>(), DotCheckInRules.reconcile(records, emptySet(), emptySet()))
        assertNull(DotCheckInRules.reconcile(records, setOf(id, other), setOf(other)))
        assertNull(DotCheckInRules.reconcile(records, emptySet(), setOf("untrusted")))
    }

    @Test fun originalFiveFieldRecordsRemainLocalAtNineAndExposeOnlyScheduleMetadata() {
        val t = at("2026-12-16T09:00")
        val old = "$id|DAILY|$t|0|"
        val row = DotCheckInRules.decode(old).single()
        assertEquals(old, row.encode())
        val info = row.reminder()
        assertEquals(Schedule.DAILY, info.schedule)
        assertFalse(info.paused)
        assertEquals(9, info.hour)
        assertEquals(0, info.minute)
        assertNull(info.zoneId)
        assertEquals(t, info.nextAtMs)
        assertEquals(t, DotCheckInRules.nextAlarm(listOf(row)))
    }

    @Test fun customTimeRoundTripsAndWeekdaysSkipWeekendWithoutChangingMinute() {
        val now = at("2026-12-18T18:06")
        val row = DotCheckInRules.create(id, Schedule.WEEKDAYS, now, elapsed, zone, 18, 7)
        assertEquals(at("2026-12-18T18:07"), row.at)
        assertEquals(18, row.reminder().hour)
        assertEquals(7, row.reminder().minute)
        assertEquals(listOf(row), DotCheckInRules.decode(row.encode()))
        val update = DotCheckInRules.advance(listOf(row), row.at + 8_000L, elapsed, zone)
        assertTrue(update.notify)
        assertEquals(at("2026-12-21T18:07"), update.items.single().at)
        assertFalse(DotCheckInRules.advance(update.items, row.at + 30_000L, elapsed, zone).notify)
    }

    @Test fun pausingOnceFreezesOnlyItsRemainingDurationAcrossRestartAndClockChanges() {
        val now = at("2026-12-16T12:00")
        val once = DotCheckInRules.create(id, Schedule.IN_ONE_HOUR, now, elapsed, zone)
        val pause = DotCheckInRules.pause(once, true, now + hour * 8, elapsed + hour / 4, zone)
        assertEquals(3 * hour / 4, pause.reminder().remainingMs)
        assertTrue(pause.reminder().paused)
        assertNull(pause.reminder().nextAtMs)
        assertNull(DotCheckInRules.nextAlarm(listOf(pause)))
        assertEquals(listOf(pause), DotCheckInRules.decode(pause.encode()))
        val restart = DotCheckInRules.advance(listOf(pause), now + hour * 40, 5000, zone, rebooted = true)
        assertFalse(restart.notify)
        assertEquals(pause, restart.items.single())
        val resumeAt = now + hour * 100
        val resumed = DotCheckInRules.pause(pause, false, resumeAt, 60_000, zone)
        assertEquals(resumeAt + 3 * hour / 4, resumed.at)
        assertEquals(60_000 + 3 * hour / 4, resumed.elapsedAt)
        assertNull(resumed.remainingMs)
        assertEquals(resumed, DotCheckInRules.pause(resumed, false, resumeAt + 8000, 68_000, zone))
        val due = DotCheckInRules.advance(listOf(resumed), resumed.at, resumed.elapsedAt, zone)
        assertTrue(due.notify)
        assertTrue(due.items.isEmpty())
    }

    @Test fun pausedAndActiveTasksAreIndependentAndOnlyActiveAlarmsAreArmed() {
        val now = at("2026-12-16T10:00")
        val before = DotCheckInRules.create(id, Schedule.DAILY, now, elapsed, zone, 10, 20)
        val otherTask = DotCheckInRules.create(other, Schedule.DAILY, now, elapsed, zone, 13, 40)
        val paused = DotCheckInRules.pause(before, true, now, elapsed, zone)
        val rows = listOf(paused, otherTask)
        assertEquals(otherTask.at, DotCheckInRules.nextAlarm(rows))
        val early = DotCheckInRules.advance(rows, before.at, elapsed, zone)
        assertFalse(early.notify)
        assertEquals(rows, early.items)
        val late = DotCheckInRules.advance(rows, otherTask.at, elapsed, zone)
        assertTrue(late.notify)
        assertEquals(paused, late.items.first())
        assertEquals(listOf(otherTask), DotCheckInRules.reconcile(rows, setOf(other), setOf(id, other)))
        assertEquals(emptyList<CheckIn>(), DotCheckInRules.reconcile(rows, emptySet(), emptySet()))
    }

    @Test fun weeklyResumeSkipsMissedTimesAndUsesOriginalZoneAcrossTravel() {
        val ny = ZoneId.of("America/New_York")
        val now = at("2026-12-17T04:20", ny)
        val initial = DotCheckInRules.create(id, Schedule.WEEKDAYS, now, elapsed, zone, 16, 37, ny.id)
        val paused = DotCheckInRules.pause(initial, true, now, elapsed, zone)
        assertEquals(ny.id, paused.reminder().zoneId)
        val loaded = DotCheckInRules.decode(paused.encode()).single()
        val weekend = at("2026-12-19T08:30", ny)
        val next = DotCheckInRules.pause(loaded, false, weekend, elapsed, ZoneId.of("Europe/Berlin"))
        assertEquals(at("2026-12-21T16:37", ny), next.at)
        assertFalse(DotCheckInRules.advance(listOf(next), weekend, elapsed, zone).notify)
    }

    @Test fun fixedAndFollowingZonesDivergeAfterPhoneZoneChanges() {
        val now = at("2026-12-16T10:00")
        val variable = DotCheckInRules.create(id, Schedule.DAILY, now, elapsed, zone, 17, 45)
        val fixed = DotCheckInRules.create(other, Schedule.DAILY, now, elapsed, zone, 17, 45, zone.id)
        val tokyo = ZoneId.of("Asia/Tokyo")
        val rescheduled = DotCheckInRules.advance(listOf(variable, fixed), now, elapsed, tokyo, zoneChanged = true)
        assertFalse(rescheduled.notify)
        assertEquals(at("2026-12-16T17:45", tokyo), rescheduled.items[0].at)
        assertEquals(fixed, rescheduled.items[1])
    }

    @Test fun customSpringGapAndAutumnOverlapStillNotifyAtMostOncePerDay() {
        val ny = ZoneId.of("America/New_York")
        val spring = DotCheckInRules.create(id, Schedule.DAILY, at("2026-03-07T18:00", ny),
            elapsed, zone, 2, 30, ny.id)
        assertEquals(at("2026-03-08T03:30", ny), spring.at)
        val springNext = DotCheckInRules.advance(listOf(spring), spring.at, elapsed, zone)
        assertTrue(springNext.notify)
        assertEquals(at("2026-03-09T02:30", ny), springNext.items.single().at)
        val fall = DotCheckInRules.create(id, Schedule.DAILY, at("2026-10-31T18:00", ny),
            elapsed, zone, 1, 30, ny.id)
        val first = DotCheckInRules.advance(listOf(fall), fall.at, elapsed, zone)
        assertTrue(first.notify)
        val second = DotCheckInRules.advance(first.items, fall.at + hour, elapsed, zone)
        assertFalse(second.notify)
        assertEquals(at("2026-11-02T01:30", ny), second.items.single().at)
    }

    @Test fun editingPausedReminderNeverSilentlyRestartsIt() {
        val now = at("2026-12-18T07:40")
        val original = DotCheckInRules.create(id, Schedule.DAILY, now, elapsed, zone, 0, 0)
        val paused = DotCheckInRules.pause(original, true, now, elapsed, zone)
        val edited = DotCheckInRules.create(id, Schedule.WEEKDAYS, now, elapsed, zone, 23, 59, zone.id, paused)
        assertTrue(edited.paused)
        assertNull(edited.reminder().nextAtMs)
        assertNull(DotCheckInRules.nextAlarm(listOf(edited)))
        val resumed = DotCheckInRules.pause(edited, false, now, elapsed, zone)
        assertEquals(at("2026-12-18T23:59"), resumed.at)
    }

    @Test fun invalidReminderFieldsAreRejectedRatherThanScheduledAtDefaults() {
        val now = at("2026-12-18T07:40")
        for ((h, m) in listOf(-1 to 0, 24 to 0, 12 to 60, 0 to -1)) {
            assertThrows(IllegalArgumentException::class.java) {
                DotCheckInRules.create(id, Schedule.DAILY, now, elapsed, zone, h, m)
            }
        }
        for (end in listOf("1440|0||", "-1|1||", "5|2||", "5|1|123|", "5|1||Europe/NotReal", "0|0|")) {
            assertTrue(DotCheckInRules.decode("$id|DAILY|$now|0||$end").isEmpty())
        }
        for (end in listOf("540|1||", "540|0|300|", "540|1|3600001|", "540|1|30|Asia/Shanghai")) {
            assertTrue(DotCheckInRules.decode("$id|IN_ONE_HOUR|$now|$elapsed||$end").isEmpty())
        }
    }

    @Test fun midnightDelayCountsAgainstTheOriginalDayWithoutSkippingTonight() {
        val previous = at("2026-12-16T23:59")
        val daily = DotCheckInRules.create(id, Schedule.DAILY, previous - 60_000L, elapsed, zone, 23, 59)
        val now = at("2026-12-17T00:06")
        val update = DotCheckInRules.advance(listOf(daily), now, elapsed, zone)
        assertTrue(update.notify)
        val tonight = at("2026-12-17T23:59")
        assertEquals(tonight, update.items.single().at)
        assertFalse(DotCheckInRules.advance(update.items, now + 1, elapsed, zone).notify)
        assertTrue(DotCheckInRules.advance(update.items, tonight, elapsed, zone).notify)
        assertFalse(DotCheckInRules.advance(listOf(daily), now, elapsed, zone, adjusted = true).notify)
        val friday = DotCheckInRules.create(id, Schedule.WEEKDAYS, at("2026-12-18T23:40"), elapsed, zone, 23, 59)
        assertFalse(DotCheckInRules.advance(listOf(friday), at("2026-12-19T00:03"), elapsed, zone).notify)
    }

    @Test fun anUptimeResetBeforeTheBootBroadcastCannotDelayAnAlarmByAnExtraHour() {
        val row = item(Schedule.IN_ONE_HOUR, "2026-12-16T10:10")
        val now = row.at - 30_000
        val paused = DotCheckInRules.pause(row, true, now, 1_000, zone)
        assertEquals(30_000L, paused.remainingMs)
        val next = DotCheckInRules.advance(listOf(row), now, 1_000, zone)
        assertEquals(row.at, next.items.single().at)
        assertEquals(31_000L, next.items.single().elapsedAt)
        assertTrue(DotCheckInRules.advance(listOf(row), row.at + 1, 1_000, zone).notify)
    }
}
