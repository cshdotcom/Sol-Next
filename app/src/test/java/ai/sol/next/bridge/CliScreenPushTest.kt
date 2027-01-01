// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CliScreenPushTest {
    private val thread = "01a28704-ab00-766b-b774-0d3f6d1b9076"
    private val lines = mutableListOf<JsonObject>()
    private var now = 100L
    private fun create(scope: CoroutineScope) = CliScreenPush(thread, scope, {
        lines.add(Json.parseToJsonElement(it).jsonObject)
    }, { now }, {})
    private fun event(seq: Int) = CliScreenPush.Change(seq, listOf("untrusted-$seq"), null, now)
    private fun image(seq: Int) = CliScreenPush.Change(seq, emptyList(), byteArrayOf(seq.toByte()), now)
    private fun nonce(index: Int = 0) = lines[index].getValue("signal").jsonPrimitive.content

    @Test fun continuousMotionDeliversTheNewestImageWithoutWaitingForMotionToEnd() = runTest {
        val sub = create(this)
        try {
            assertTrue(sub.arm("turn", "Describe motion", false))
            // Five offers at 7 ms intervals keep a trailing debounce from firing.
            for (seq in 1..5) {
                sub.offer(image(seq))
                delay(7)
            }
            assertEquals(1, lines.size)
            val first = sub.claim(nonce())!!
            assertEquals(5, first.change.seq)
            // Slow consumer: one ticket in flight, one latest sample, no backlog.
            for (seq in 6..149) {
                sub.offer(image(seq))
                delay(7)
            }
            assertEquals(1, lines.size)
            assertTrue(sub.valid(first))
            sub.feedback("DONE", first.nonce)
            assertEquals(2, lines.size)
            assertEquals(149, sub.claim(nonce(1))!!.change.seq)
            assertEquals(setOf("threadId", "signal"), lines.last().keys)
        } finally {
            sub.close()
        }
    }

    @Test fun labelsPreemptVisualDeadlineAndRevocationRetiresPendingImages() = runTest {
        val sub = create(this)
        assertTrue(sub.arm("turn", "Describe changes", false))
        sub.offer(image(1))
        delay(7)
        sub.offer(event(2))
        assertEquals(2, sub.claim(nonce())!!.change.seq)
        sub.offer(event(3))
        sub.offer(image(4))
        sub.feedback("DONE", nonce())
        assertEquals(3, sub.claim(nonce(1))!!.change.seq)
        sub.feedback("DONE", nonce(1))
        sub.offer(image(5))
        delay(7)
        sub.close()
        delay(100)
        assertEquals(2, lines.size)
    }

    @Test fun singleFlightCoalescesAndChecksReceipts() = runBlocking {
        val sub = create(this)
        sub.offer(event(0))
        assertTrue(lines.isEmpty())
        assertTrue(sub.arm("turn","Report the new text",false))
        sub.onOrdinaryTurn("turn")
        for (i in 1..8) sub.offer(event(i))
        assertEquals(1, lines.size)
        assertEquals(setOf("threadId","signal"), lines.single().keys)
        assertFalse(lines.toString().contains("untrusted"))
        sub.feedback("ACK", nonce())
        sub.feedback("DONE", "old")
        assertNull(sub.claim("other"))
        val ticket = sub.claim(nonce())!!
        assertEquals(8, ticket.change.seq)
        sub.offer(event(9))
        sub.offer(event(10))
        sub.offer(event(9))
        assertEquals(8, ticket.change.seq)
        assertNull(sub.claim(nonce()))
        assertTrue(sub.valid(ticket))
        sub.feedback("DONE", nonce())
        assertFalse(sub.valid(ticket))
        assertEquals(10, sub.claim(nonce(1))!!.change.seq)
        sub.onOrdinaryTurn("new")
        assertEquals(JsonPrimitive(nonce(1)), lines.last()["cancel"])
        sub.offer(event(9))
        assertEquals(3, lines.size)
        sub.close()
    }

    @Test fun activeToolDoesNotQueueStaleFramesOrIssueExtraTurns() = runTest {
        val sub = create(this)
        try {
            assertTrue(sub.arm("turn", "Observe", false))
            sub.offer(image(1))
            delay(100)
            now += 11000
            repeat(300) { sub.offer(image(it + 2)) }
            sub.offer(event(302))
            sub.offer(image(303))
            assertEquals(1, lines.size)
            val observed = sub.claim(nonce())!!
            assertEquals(302, observed.change.seq)
            assertTrue(observed.change.labels.isNotEmpty())
            assertTrue(sub.valid(observed))
            sub.close()
            assertFalse(sub.valid(observed))
        } finally { sub.close() }
    }

    @Test fun failsClosedOnRevocationErrorsAndOldFrames() = runBlocking {
        for (reason in listOf("ABORT","DONE","stale","stop")) {
            lines.clear()
            val sub = create(this)
            sub.arm("turn","Describe",false)
            sub.offer(event(1))
            sub.offer(event(2))
            when (reason) {
                "stop" -> sub.close()
                "stale" -> now += 10001
                else -> sub.feedback(reason, nonce())
            }
            assertNull(sub.claim(nonce()))
            sub.offer(event(3))
            sub.close()
            assertEquals(1, lines.count { "signal" in it })
            assertFalse(sub.arm("turn","Other",false))
        }
    }

    @Test fun autoReportRequiresExplicitOngoingUpdates() {
        for (text in listOf("请持续播报屏幕变化", "告诉我每次更新", "Give me live updates on its position.",
            "Tell me each value as it appears.", "Notify me whenever this changes"))
            assertEquals(text, CliScreenPush.reportingGoal(text))
        for (text in listOf("停止实时播报", "先等我，实时告诉我", "How to get live updates?", "no live updates",
            "Tell me each order number", "Wait for me", "Read this", "On the next change, confirm"))
            assertNull(CliScreenPush.reportingGoal(text))
    }

    @Test fun resumeWakesOneDecisionAndNeverLoops() = runBlocking {
        val sub = create(this)
        assertFalse(sub.arm("turn","x".repeat(201),false))
        assertFalse(sub.arm("turn","task\nextra",true))
        assertTrue(sub.arm("turn","Continue",true))
        sub.offer(event(1))
        assertTrue(sub.claim(nonce())!!.resume)
        sub.offer(event(2))
        sub.feedback("DONE",nonce())
        sub.offer(event(3))
        assertEquals(1,lines.size)
        sub.close()
    }

    @Test fun onlyStandaloneFinalSignalCanWakeAndNormalToolsSurvive() {
        fun read(items:String) = Json.parseToJsonElement("""{"input":[$items]}""").jsonObject
        val signal = """{"type":"function_call_output","name":"live_virtual_screen","output":"$thread"}"""
        val normal = signal.replace("{","""{"call_id":"call_1",""")
        val user = """{"role":"user","content":"$thread"}"""
        assertNull(CliScreenPush.latest(read("$signal,$user")))
        assertNull(CliScreenPush.latest(read(normal)))
        assertEquals(thread,CliScreenPush.latest(read("$user,$signal")))
        assertEquals(read("$normal,$user"),CliScreenPush.strip(read("$signal,$normal,$user,$signal")))
    }

    @Test fun reportIsReadOnlyCompactAndUsesManagedValidator() {
        val ticket = CliScreenPush.Ticket(thread,"Open the app and press Start once",false,event(3))
        val chat = ticket.managedPayload("deepseek-v4.1-flash")
        assertEquals(chat, ticket.managedPayload(ai.sol.next.auth.SolModelServiceProtocol.CLI_MODEL))
        assertEquals(JsonPrimitive("go-assistant"), chat["model"])
        val alternate = ticket.managedPayload("go-glm-5.3-flash")
        assertEquals(JsonPrimitive("go-glm-5.3-flash"), alternate["model"])
        assertEquals(chat - "model", alternate - "model")
        assertEquals(JsonPrimitive("none"),chat["reasoning_effort"])
        assertTrue(chat.toString().contains("untrusted-3"))
        assertFalse(chat.toString().contains(thread))
        assertFalse(chat.toString().contains("Start"))
        val text = chat["messages"]!!.jsonArray.last().jsonObject["content"]
        assertEquals(JsonPrimitive("untrusted-3"), text)
        assertNull(chat["tools"])
        assertEquals(JsonPrimitive(true),chat["stream_options"]!!.jsonObject["include_usage"])
    }
}
