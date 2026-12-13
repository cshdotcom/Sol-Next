package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class CapsuleControlStateTest {
    private val chat=CapsuleDraftTarget("user/thread",null,null,null,"turn")
    private val one=CapsuleDraftTarget("user/thread","one","keyA",null)
    private val two=CapsuleDraftTarget("user/thread","two","keyB",null)

    @Test fun switchAndRestoreByExactQuestionAndWorker() {
        val d=CapsuleInputDrafts()
        val q=chat.copy(question="q1")
        assertEquals("",d.select(chat,""))
        assertEquals("",d.select(one,"chat"))
        assertEquals("",d.select(two,"first"))
        assertEquals("",d.select(q,"second"))
        assertEquals("first",d.select(one,"answer"))
        assertEquals("second",d.select(two,"first new"))
        assertEquals("answer",d.select(q,"second"))
        assertEquals("chat",d.select(chat,"answer"))
        assertEquals("first new",d.select(one,"chat"))
    }

    @Test fun switchingIdentityClearsDraftsAndStaleRoutesCannotSend() {
        val d=CapsuleInputDrafts()
        d.select(one,"")
        assertTrue(d.canSend(one,mapOf("one" to "keyA"),emptySet()))
        assertFalse(d.canSend(one,mapOf("one" to "reused"),emptySet()))
        assertEquals("",d.select(one.copy(key="reused"),"old"))
        assertEquals("",d.select(chat.copy(owner="user/other"),"new"))
        assertEquals("",d.select(one,"elsewhere"))
        val q=chat.copy(question="q1")
        d.select(q,"")
        assertFalse(d.canSend(q,emptyMap(),setOf("q2")))
        assertFalse(d.canSend(chat,emptyMap(),setOf("q1")))
        assertTrue(d.canSend(q,emptyMap(),setOf("q1")))
    }

    @Test fun pendingTakesPriorityAndNoUnverifiedStepCanLookCompleted() {
        assertEquals("2 项待答", CapsuleSummary.label("zh",2,3,1,4,true,3,true,1))
        assertEquals("#2 · Paused", CapsuleSummary.label("en",0,2,1,3,true,1,true,2))
        assertEquals("Шаг 7", CapsuleSummary.label("ru",0,0,0,0,false,7,true,null))
        assertEquals("2 active · 1 verified", CapsuleSummary.label("en",0,2,1,4,false,7,true,null))
    }
}
