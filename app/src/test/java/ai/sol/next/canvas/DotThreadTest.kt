// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.personal.DotAlert
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DotThreadTest {
    private val a = DotItem("one","Review 安卓","Two steps","answered",1200)
    private val b = DotItem("two","Go","Finished","done",1300)
    private val c = DotItem("three","Review","", "pending",1100)
    private val all = listOf(c,b,a)

    @Test fun alertsAreDistinctAndStayInTimeOrder() {
        val e = DotThread.events(all,listOf(DotAlert("one","local","test",1250)))
        assertEquals(listOf("item/two","alert/one","item/one","item/three"),e.map { it.id })
        assertEquals("1969-12-31",e.first().day(ZoneId.of("America/Los_Angeles")).toString())
        assertEquals("1970-01-01",e.first().day(ZoneId.of("Asia/Shanghai")).toString())
    }

    @Test fun searchChecksBothPromptAndReply() {
        assertEquals(listOf(a), DotThread.filter(all,"  review  STEPS 安卓 ",DotFilter.ALL,null))
        assertEquals(listOf(b), DotThread.filter(all,"",DotFilter.DONE,null))
        assertEquals(listOf(a,c), DotThread.filter(all,"",DotFilter.OPEN,null))
        assertTrue(DotThread.filter(all,"[.*",DotFilter.ALL,null).isEmpty())
    }

    @Test fun schedulesNeverBringBackClosedTasks() {
        assertEquals(listOf(c), DotThread.filter(all,"",DotFilter.DONE,setOf(b.id,c.id)))
        assertTrue(DotThread.filter(all,"",DotFilter.ALL,emptySet()).isEmpty())
    }

    @Test fun quoteHasUnicodeSafeBoundaryAndUsesOriginalIfThereIsNoReply() {
        val tiny = "🙂".repeat(380)
        val note = a.copy(answer=tiny+"…rest")
        assertEquals("> "+tiny+"…",DotThread.quote(note))
        assertEquals("> Review",DotThread.quote(c))
        assertEquals("> x\n> y",DotThread.quote(a.copy(answer="x\ny")))
    }

    @Test fun interruptedSendRestoresTheUserDraftAndAnyNewTyping() {
        assertEquals("  unchanged ", DotThread.restore("  unchanged ", ""))
        assertEquals("first\n\nsecond",DotThread.restore("first","second"))
        assertEquals("a\n\nb",DotThread.append("a","b"))
    }

    @Test fun strictTextOnly() {
        assertEquals("a\n中",DotThread.text("\uFEFFa\r\n中\n".toByteArray()))
        assertEquals(16384,DotThread.text("x".repeat(16384).toByteArray()).length)
        for (bytes in listOf("x".repeat(16385).toByteArray(),byteArrayOf(-1), "a\u0000b".toByteArray(),
            byteArrayOf(),"\t \n".toByteArray())) assertTrue(runCatching { DotThread.text(bytes) }.isFailure)
    }

    @Test fun suggestionsOnlyPrefillAUserReviewedTime() {
        assertEquals(DotFollowUp(true,9,0), DotFollowUp.suggest("每个工作日早上九点提醒我看看海报"))
        assertEquals(DotFollowUp(false,14,30), DotFollowUp.suggest("每天下午两点半提醒我"))
        assertEquals(DotFollowUp(true,21,15), DotFollowUp.suggest("工作日 21：15 提醒检查"))
        assertEquals(DotFollowUp(true,8,30), DotFollowUp.suggest("Remind me every weekday at 8:30am"))
        assertEquals(DotFollowUp(false,20,0), DotFollowUp.suggest("Remind me every day at 8 pm"))
        assertEquals(DotFollowUp(false,0,0), DotFollowUp.suggest("daily reminder at 12 AM"))
    }

    @Test fun ambiguousOrUnsupportedTimesDoNotSuggest() {
        for (t in listOf("工作日 29:30 提醒我","每天 07:60 提醒","提醒我每天提交","每天下午两点评论",
            "暂停每天九点的提醒","> 每天九点提醒我","每天提醒我9:00和10:00","明天提醒我","每天提醒我下午18点",
            "Don't remind me every day at 8pm")) assertNull(t,DotFollowUp.suggest(t))
    }

    @Test fun selectedExportContainsOnlyOneTurnAndNoTaskId() {
        val text=dotTranscript(a,"Dot","Me",ZoneId.of("UTC"))
        assertTrue(text.contains("Me\nReview 安卓\n\nDot\nTwo steps"))
        assertFalse(text.contains(a.id))
        assertFalse(text.contains(b.answer))
        assertFalse(dotTranscript(c,"Dot","Me",ZoneId.of("UTC")).contains("Dot"))
    }

    @Test fun pausePreservesTheExistingStyleAndLaunchChoice() {
        val previous=DotAppearance.decode("1/DROP/CORAL/1")
        assertTrue(previous.home)
        assertFalse(previous.paused)
        val paused=previous.copy(paused=true)
        assertEquals(paused,DotAppearance.decode(paused.encode()))
        assertEquals(previous,DotAppearance.decode(paused.copy(paused=false).encode()))
        assertEquals(DotAppearance(),DotAppearance.decode("2/DROP/BLUE/1/0"))
    }
}
