package ai.sol.next.personal

import org.junit.Assert.*
import org.junit.Test

class SolDutyReplayTest {
    private fun rules(script: String) = SolDutyDesk.parseRules(script)

    @Test fun localizedExamplesShowTheSameOutcomesAsLiveMatching() {
        for (locale in listOf("zh", "en", "ru")) {
            val sample = SolDutyReplay.example(locale)
            val saved = rules(sample.before)
            val edited = rules(sample.after)
            val batch = SolDutyReplay.compare(saved, edited, sample.samples)
            assertEquals(6, batch.rows.size)
            assertEquals(3, batch.changed)
            assertEquals(3, batch.drafts)
            assertEquals(1, batch.conflicts)
            assertEquals(2, batch.human)
            assertEquals(1, batch.unmatched)
            batch.rows.forEachIndexed { index, row ->
                val raw = sample.samples.lines()[index]
                assertEquals(SolDutyDesk.preview(saved, raw), row.saved.preview)
                assertEquals(SolDutyDesk.preview(edited, raw), row.edited.preview)
                assertEquals(row.line, index + 1)
            }
            assertNull(batch.rows[4].sample)
            assertFalse(batch.rows[1].changed)
            assertEquals("draft", batch.rows[3].saved.preview.status)
            assertEquals("ambiguous", batch.rows[3].edited.preview.status)
            assertNull(batch.rows[3].edited.preview.draft)
            assertEquals(2, batch.rows[3].edited.keywords.size)
        }
    }

    @Test fun duplicateSamplesAndBlankLinesPreserveOriginalLineNumbers() {
        val batch = SolDutyReplay.compare(emptyList(), rules("hello => hi"), "\r\n  HeLLo  \r\n\r\nHELLO\r\n ")
        assertEquals(listOf(2,4), batch.rows.map { it.line })
        assertEquals(listOf("HeLLo","HELLO"), batch.rows.map { it.sample })
        assertEquals(2, batch.changed)
        assertTrue(batch.rows.all { it.saved.preview.status == "unmatched" && it.edited.preview.draft == "hi" })
    }

    @Test fun answerChangesAndLostCoverageAreCountedButReorderingIsNot() {
        val original = rules("a => one\nb => two")
        val events = "a\nb\na b"
        assertEquals(0, SolDutyReplay.compare(original, original.reversed(), events).changed)
        val revised = SolDutyReplay.compare(original, rules("a => changed"), events)
        assertEquals(3, revised.changed)
        assertEquals("one", revised.rows[0].saved.preview.draft)
        assertEquals("changed", revised.rows[0].edited.preview.draft)
        assertTrue(revised.rows[1].unmatched)
        assertEquals("ambiguous", revised.rows[2].saved.preview.status)
        assertFalse(revised.rows[2].human)
    }

    @Test fun duplicateKeywordsStayVisibleAndNeverYieldADraft() {
        val batch = SolDutyReplay.compare(rules("help => one"), rules("help => one\nhelp => two"), "HELP")
        assertEquals(1, batch.changed)
        assertEquals(1, batch.human)
        assertEquals(1, batch.conflicts)
        val result = batch.rows.single().edited
        assertEquals(listOf("help","help"), result.keywords)
        assertNull(result.preview.draft)
    }

    @Test fun sensitiveInputAndAnswersNeverAppearInReplayOutput() {
        val old = rules("hours => open")
        val new = rules("hours => my password is not safe")
        val batch = SolDutyReplay.compare(old, new, "hours\nhours verification code 098765\nhours 13800001234")
        assertEquals(3, batch.human)
        assertEquals(1, batch.changed)
        assertEquals(0, batch.drafts)
        assertEquals("hours", batch.rows.first().edited.keywords.single())
        assertTrue(batch.rows.drop(1).all { it.sample == null && it.edited.keywords.isEmpty() })
        for (secret in listOf("password","098765","13800001234")) assertFalse(secret in batch.toString())
    }

    @Test fun oversizedInputAndInvalidRuleSetsAreRejectedAsAWhole() {
        assertTrue(SolDutyReplay.fits("x\n".repeat(200)))
        assertFalse(SolDutyReplay.fits("x\n".repeat(201)))
        assertFalse(SolDutyReplay.fits("a".repeat(32_001)))
        assertTrue(SolDutyReplay.compare(emptyList(),emptyList(),"\n  ").rows.isEmpty())
        val bad = listOf(SolDutyDesk.Rule("hello","a".repeat(501)))
        assertFalse(SolDutyDesk.validRules(bad))
        assertFalse(SolDutyDesk.validRules(List(51) { SolDutyDesk.Rule("k$it","answer") }))
        assertTrue(runCatching { SolDutyReplay.compare(emptyList(),bad,"hello") }.isFailure)
    }

    @Test fun noAccountTargetOrExpiryIsNeededAndReviewCannotGrantAutoReply() {
        val old = SolDutyDesk.Config(rules = rules("hours => 9 to 5"))
        val new = old.copy(rules = rules("hours => 9 to 6"))
        val result = SolDutyReplay.compare(old.rules, new.rules, "hours")
        assertEquals("9 to 6", result.rows.single().edited.preview.draft)
        assertFalse(new.enabled)
        assertNull(new.target)
        assertEquals(0L, new.autoUntilMs)
        assertEquals("9 to 5", old.rules.single().answer)
    }
}
