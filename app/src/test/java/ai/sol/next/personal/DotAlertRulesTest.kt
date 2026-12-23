// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import ai.sol.next.personal.DotAlertRules.DateHint
import ai.sol.next.personal.DotAlertRules.Fact
import ai.sol.next.personal.DotAlertRules.Kind
import ai.sol.next.personal.DotAlertRules.Record
import ai.sol.next.personal.DotAlertRules.Source
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class DotAlertRulesTest {
    private val today = LocalDate.of(2026, 12, 16)
    private val now = 1_800_000_000_000L
    private fun read(title: String, text: String, source: Source = Source.GMAIL): Fact? =
        DotAlertRules.detect(source, title, { text }, { null }, today)

    @Test fun strictAppListAndConsentSessionProfilePermissionFreshness() {
        assertEquals(Source.GMAIL, DotAlertRules.source("com.google.android.gm"))
        assertEquals(Source.CALENDAR, DotAlertRules.source("com.google.android.calendar"))
        assertEquals(Source.OUTLOOK, DotAlertRules.source("com.microsoft.office.outlook"))
        for (app in listOf("com.google.android.gm.fake", "com.android.email", "org.example", ""))
            assertNull(DotAlertRules.source(app))
        fun eligible(grant: String? = "A", user: String? = "A", since: Long = now - 100,
                     connected: Long = now - 50, posted: Long = now, profile: Boolean = true, system: Boolean = true) =
            DotAlertRules.eligible(grant, user, since, connected, posted, now, profile, system)
        assertTrue(eligible())
        assertFalse(eligible(grant = null))
        assertFalse(eligible(user = null))
        assertFalse(eligible(grant = "", user = ""))
        assertFalse(eligible(user = "B"))
        assertFalse(eligible(profile = false))
        assertFalse(eligible(system = false))
        assertFalse(eligible(connected = 0))
        assertFalse(eligible(posted = now - 51))
        assertFalse(eligible(since = now + 1))
        assertFalse(eligible(posted = now + 1))
        assertFalse(eligible(since = now - 190_000, connected = now - 170_000, posted = now - 130_000))
    }

    @Test fun dynadotUsesOnlyThisNoticeAndNeverConfirmsDomainOrCompletion() {
        val fact = read("Dynadot", "请在 12 月 18 日前验证联系人信息。涉及 example.invalid，请查看 user@example.invalid")!!
        assertEquals(Fact(Source.GMAIL, Kind.DYNADOT, DateHint(0, 12, 18), true), fact)
        val row = Record(fact, now)
        val zh = row.display(true)
        assertEquals("Gmail", zh.source)
        assertTrue(zh.text.contains("12 月 18 日前"))
        assertTrue(zh.text.contains("还不能确认是否已验证"))
        assertTrue(zh.text.contains("无法确定涉及哪个域名"))
        assertTrue(zh.text.contains("gTLD Verified"))
        assertTrue(row.display(false).text.contains("December 18"))
        assertFalse(zh.text.contains("2026"))
        val stored = row.encode() + zh.text + row.display(false).text
        assertFalse(stored.contains("example.invalid"))
        assertFalse(stored.contains("user@"))
        assertNull(read("Dynadot", "example.invalid"))
        assertEquals(Kind.CONTACT, read("联系人验证", "请在12月18日前核对")?.kind)
        assertNull(read("Dynadot", "联系人验证已完成验证，无需操作"))
        assertNull(read("Dynadot", "Contact verification already verified"))
    }

    @Test fun explicitDueDatesInChineseAndEnglishAndNoInferredDeadline() {
        for (body in listOf("Due December 18th, 2026", "Deadline: 18 Dec 2026",
            "Due date: 2026-12-18", "截止日期为2026年12月18日", "截止时间：2026/12/18")) {
            assertEquals(body, DateHint(2026, 12, 18), read("Project", body)?.date)
        }
        val expected = Fact(Source.GMAIL, Kind.DYNADOT, DateHint(0, 12, 18), true)
        assertEquals(expected, read("Dynadot", "Contact verification required before Dec 18"))
        assertEquals(DateHint(2026, 12, 17), read("Reminder", "Due tomorrow")?.date)
        assertEquals(DateHint(2026, 12, 16), read("事项", "今天截止")?.date)
        assertNull(read("Statement", "Date: December 18, 2026"))
        assertNull(read("Project", "Due February 30"))
        assertNull(read("Project", "Due 03/04"))
        assertNull(read("Project", "Due 2026-02-29"))
        assertNull(read("Project", "Due December 18. Also due December 25."))
        val undated = read("Dynadot", "Contact verification notice sent December 12, 2026")!!
        assertNull(undated.date)
        assertTrue(undated.message(true).contains("未看到明确的截止日期"))
    }

    @Test fun meetingChangesAreNotInferredFromAnInvitationAlone() {
        val calendar = read("会议改期", "时间 12月18日", Source.CALENDAR)!!
        assertEquals(Kind.RESCHEDULE, calendar.kind)
        assertEquals("Google 日历", Record(calendar, now).display(true).source)
        assertEquals("Google Calendar", Record(calendar, now).display(false).source)
        val outlook = read("Cancelled meeting", "on 17 December", Source.OUTLOOK)!!
        assertEquals(Kind.CANCEL, outlook.kind)
        assertEquals("Outlook", Record(outlook, now).display(false).source)
        assertNull(read("会议邀请", "12月18日", Source.CALENDAR))
        assertNull(read("Meeting rescheduled", "from Dec 18 to Dec 20")!!.date)
    }

    @Test fun blocksSensitiveSubjectsBeforeReadingBodyAndSensitiveBriefBeforeExpandedText() {
        for (title in listOf("信用卡账单", "银行", "登录密码", "验证码", "OTP", "Passcode", "Payment",
            "Your security code", "One-time code", "G-123456", "123 456", "１２０４９６", "取件码")) {
            assertNull(title, DotAlertRules.detect(Source.GMAIL, title,
                { error("forbidden body") }, { error("forbidden expanded body") }, today))
        }
        assertNull(DotAlertRules.detect(Source.GMAIL, "Dynadot", { "验证码，12月18日前" },
            { error("forbidden expanded body") }, today))
        assertNull(read("Dynadot", "Contact verification by Dec 18. PIN 8265"))
        assertNull(read("Meeting changed", "wire transfer due tomorrow"))
        assertNull(read("Dynadot", "a".repeat(800) + " verify your contact"))
        assertNull(read("Reminder", "See https://example.invalid/path?deadline=2026-12-18"))
    }

    @Test fun persistenceContainsOnlyEnumsDatesAndLocalBookkeeping() {
        val record = Record(read("Private Subject", "Budget meeting updated on Dec 18", Source.OUTLOOK)!!, now)
        val saved = record.encode()
        assertFalse(saved.contains("Subject"))
        assertFalse(saved.contains("Budget"))
        assertEquals(listOf(record), DotAlertRules.decode(saved + "\ninvalid", now))
        assertTrue(DotAlertRules.decode("", now).isEmpty())
        assertTrue(DotAlertRules.decode(saved, now + 7 * DotAlertRules.DAY).isEmpty())
        assertTrue(DotAlertRules.decode(saved, now - 1).isEmpty())
        assertTrue(DotAlertRules.decode(record.copy(dismissed = true).encode(), now + DotAlertRules.DAY).isEmpty())
    }

    @Test fun duplicateAndDismissedRecordsStayQuietAndRateIsBounded() {
        val fact = Fact(Source.GMAIL, Kind.DEADLINE, DateHint(0, 12, 18))
        val once = DotAlertRules.accept(emptyList(), fact, now)!!
        assertNull(DotAlertRules.accept(once, fact, now + 1))
        assertNull(DotAlertRules.accept(once.map { it.copy(dismissed = true) }, fact, now + 2))
        assertNotNull(DotAlertRules.accept(once, fact, now + DotAlertRules.DAY))
        val six = (1..6).map { Record(fact.copy(date = DateHint(0, 12, it)), now) }
        assertNull(DotAlertRules.accept(six, fact, now + 10))
        val older = (1..20).map { Record(fact.copy(date = DateHint(0, 12, it)), now - DotAlertRules.DAY) }
        assertEquals(20, DotAlertRules.accept(older, fact, now)!!.size)
    }
}
