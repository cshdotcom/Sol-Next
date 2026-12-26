// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class HotelChatRouteTest {
    private val question = "搜索今天晚上三鼎华悦大酒店套房多少钱"

    @Test fun routeOnlyCurrentPlainQuestion() {
        fun resolve(input: String, extra: String = "") = SolEmbeddedAgentRuntime.singleHotelQuestion(
            Json.parseToJsonElement("""{"stream":true,"input":$input$extra}""").jsonObject
        )
        val text = """{"type":"input_text","text":"$question"}"""
        val message = """{"type":"message","role":"user","content":[$text]}"""
        assertEquals(question, resolve("[$message]"))
        assertEquals(question, resolve("""[{"role":"developer","content":"environment"},$message]"""))
        assertEquals(question, resolve("\"$question\""))
        assertNull(resolve("""[$message,{"type":"function_call_output","output":"response"}]"""))
        assertNull(resolve("""[$message,{"role":"user","content":"比较其他酒店"}]"""))
        assertNull(resolve("""[{"role":"user","content":[$text,{"type":"input_image"}]}]"""))
        assertNull(resolve("[$message]", ""","text":{"format":{"type":"json_schema"}}"""))
        assertNull(resolve("[$message]", ",\"tool_choice\":\"none\""))
        assertNull(resolve("""[{"role":"assistant","content":"$question"}]"""))
        val wire = SolEmbeddedAgentRuntime.buildResponsesSse("含税 ¥507", emptyList(), 0, 0)
        assertTrue(wire.contains("event: response.completed"))
        assertTrue(wire.contains("含税 ¥507"))
        assertFalse(wire.contains("function_call"))
    }

    @Test fun concurrentRetransmissionAndNewTurnDoNotShareAnOldPrice() = runBlocking {
        val cache = SolEmbeddedAgentRuntime.HotelReplies()
        val gate = CompletableDeferred<Unit>()
        var requests = 0
        val first = List(3) { async { cache.get("a", question) {
            requests++
            gate.await()
            "first"
        } } }
        yield()
        assertEquals(1, requests)
        assertEquals("new", cache.get("b", question) { "new" })
        assertEquals("changed", cache.get("a", "other") { "changed" })
        gate.complete(Unit)
        assertEquals(listOf("first", "first", "first"), first.awaitAll())
        assertEquals("first", cache.get("a", question) { error("duplicate") })
        assertEquals("separate", SolEmbeddedAgentRuntime.HotelReplies().get("a", question) { "separate" })
    }
}
