// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.auth.SolModelServiceProtocol as Service
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class ManagedResponsesStreamTest {
    private val usage = """data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":7,"total_tokens":19,"prompt_tokens_details":{"cached_tokens":4},"completion_tokens_details":{"reasoning_tokens":3}}}""" +
        "\n\ndata: [DONE]\n\n"
    private val role = chunk("""{"role":"assistant"}""")
    private val done = "data: [DONE]\n\n"
    private val chatRequest = Json.parseToJsonElement("""
        {"tools":[{"type":"namespace","name":"mcp__sol_bridge","tools":[
            {"type":"function","name":"sol_vscreen_step"}
        ]},{"type":"function","name":"inspect"}]}
    """).jsonObject

    private fun chat(input: String, replay: ToolReasoningCache.Route? = null, request: JsonObject = chatRequest): String {
        val out = ByteArrayOutputStream()
        ManagedResponsesStream.forwardChat(Buffer().writeUtf8(input), out, "local-model", request,
            ManagedResponsesStream.Delivery(), replay)
        return out.toString("UTF-8")
    }

    private fun replayed(route: ToolReasoningCache.Route, id: String) =
        route.restore(listOf(Json.parseToJsonElement("""
            {"role":"assistant","content":null,"tool_calls":[{"id":"$id"}]}
        """).jsonObject)).single().jsonObject["reasoning_content"]

    private fun chunk(delta: String, reason: String? = null): String {
        val finish = reason?.let { JsonPrimitive(it).toString() } ?: "null"
        return """data: {"object":"chat.completion.chunk","model":"go-assistant","id":"private-source","choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}""" + "\r\n\r\n"
    }

    private fun call(index: Int, id: String?, name: String?, args: String) = chunk(
        buildJsonObject {
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("index", index)
                    if (id != null) {
                        put("id", id)
                        put("type", "function")
                    }
                    put("function", buildJsonObject {
                        if (name != null) put("name", name)
                        put("arguments", args)
                    })
                })
            })
        }.toString(),
    )

    private fun forward(input: String, request: JsonObject? = null, model: String = Service.CLI_MODEL): String {
        val out = ByteArrayOutputStream()
        ManagedResponsesStream.forward(Buffer().writeUtf8(input), out, model, request)
        return out.toString("UTF-8")
    }

    private fun events(wire: String) = wire.lineSequence()
        .filter { it.startsWith("data: ") }
        .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
        .toList()

    private fun JsonObject.type() = getValue("type").jsonPrimitive.content

    @Test fun escapedUnicodeDeltasAndCompletionStayByteCompatibleAcrossAdapters() {
        val text = "首🚀e\u0301/\"\\中文" + (0..31).joinToString("") { it.toChar().toString() } + "尾"
        val parts = listOf("开始", text.repeat(200), "下一行\n", text, "结束")
        val expected = parts.joinToString("")
        val chatWire = chat(parts.joinToString("") {
            chunk(buildJsonObject { put("content", it) }.toString())
        } + chunk("{}", "stop") + done)
        val nativeOut = ByteArrayOutputStream()
        ManagedResponsesStream.forwardNative(nativeOut, "local", chatRequest, ManagedResponsesStream.Delivery(), null) { turn ->
            parts.forEach { turn.text(it); turn.drainBufferedText() }
            turn.finish(42, 88, null, null)
        }
        val fallback = SolEmbeddedAgentRuntime.buildResponsesSse(expected, emptyList(), 42, 88)
        for (wire in listOf(chatWire, nativeOut.toString("UTF-8"), fallback)) {
            for (line in wire.lineSequence().filter { it.startsWith("data: ") }) {
                val body = line.removePrefix("data: ")
                assertEquals(Json.parseToJsonElement(body).toString(), body)
            }
            val stream = events(wire)
            assertEquals(expected, stream.filter { it.type() == "response.output_text.delta" }
                .joinToString("") { it.getValue("delta").jsonPrimitive.content })
            assertEquals(JsonPrimitive(expected), stream.single { it.type() == "response.output_text.done" }["text"])
            assertEquals("response.completed", stream.last().type())
        }
    }

    @Test fun chatFlushesFirstCharacterBeforeMoreDataWithoutInventingUsageOrLeakingReasoning() {
        val first = Buffer().writeUtf8((chunk("""{"reasoning_content":"private-value"}""") +
            chunk("""{"content":"首","reasoning":"private-value"}""")).replace("go-assistant", "private-alias"))
        val tail = Buffer().writeUtf8(chunk("""{"content":"🌟"}""", "stop")
            .replace("go-assistant", "private-alias").replace("\"choices\":", "\"usage\":null,\"choices\":") + done)
        val out = object : ByteArrayOutputStream() {
            var flushed = ""
            override fun flush() { flushed = toString("UTF-8") }
        }
        val upstream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first.exhausted()) return first.read(sink, 1L)
                assertTrue("response.output_text.delta" in out.flushed && "首" in out.flushed)
                assertFalse("response.completed" in out.flushed)
                return tail.read(sink, 1L)
            }
        }.buffer()
        ManagedResponsesStream.forwardChat(upstream, out, "local-model", chatRequest, ManagedResponsesStream.Delivery())
        val wire = out.toString("UTF-8")
        assertFalse("private" in wire || "reasoning" in wire)
        val stream = events(wire)
        assertEquals("response.completed", stream.last().type())
        assertEquals(JsonPrimitive("首🌟"), stream.single { it.type() == "response.output_text.done" }["text"])
        val response = stream.last().getValue("response").jsonObject
        assertEquals(JsonPrimitive("local-model"), response["model"])
        assertFalse("usage" in response)
    }

    @Test fun coalescesCompleteBufferedTextFramesAndFlushesBeforeWaitingOnPartialSseEvent() {
        val prefix = Buffer().writeUtf8(
            chunk("""{"content":"A"}""") +
                chunk("""{"content":"B"}""") +
                chunk("""{"content":"C"}""") +
                "data:",
        )
        val tail = Buffer().writeUtf8(" " + chunk("{}", "stop").removePrefix("data: ") + done)
        val out = object : ByteArrayOutputStream() {
            val snapshots = mutableListOf<String>()
            override fun flush() { snapshots += toString("UTF-8") }
        }
        var sentPrefix = false
        var snapshotBeforeWaiting: String? = null
        val upstream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!sentPrefix) {
                    sentPrefix = true
                    return prefix.read(sink, byteCount)
                }
                assertTrue("Buffered text must flush before waiting for the partial next SSE event",
                    out.snapshots.last().contains("B") && out.snapshots.last().contains("C"))
                snapshotBeforeWaiting = out.snapshots.last()
                return tail.read(sink, byteCount)
            }
        }.buffer()

        ManagedResponsesStream.forwardChat(upstream, out, "local-model", chatRequest,
            ManagedResponsesStream.Delivery())

        val deltasAtWait = events(checkNotNull(snapshotBeforeWaiting)).filter { it.type() == "response.output_text.delta" }
        assertEquals("first token and one coalesced B/C delta are visible before waiting", 2, deltasAtWait.size)
        assertEquals(JsonPrimitive("BC"), deltasAtWait.last()["delta"])
        val deltas = events(out.toString("UTF-8")).filter { it.type() == "response.output_text.delta" }
        assertEquals(2, deltas.size)
        assertTrue(out.toString("UTF-8").contains("ABC"))
    }

    @Test fun chatKeepsFinalProviderCountsOnlyAndManagedStillRequiresUsage() {
        val partial = chunk("""{"content":"首"}""").replace("\"choices\":",
            "\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":1},\"choices\":")
        val last = chunk("""{"content":"字"}""", "stop")
        val wire = chat(partial + last + usage)
        val counts = events(wire).last().getValue("response").jsonObject.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(12), counts["input_tokens"])
        assertEquals(JsonPrimitive(7), counts["output_tokens"])
        assertEquals(JsonPrimitive(4), counts.getValue("input_tokens_details").jsonObject["cached_tokens"])
        assertEquals(JsonPrimitive(3), counts.getValue("output_tokens_details").jsonObject["reasoning_tokens"])
        assertFalse("usage" in chat(partial + last + done))
        for (missing in listOf("null", "{}")) {
            val trailer = "data: {\"choices\":[],\"usage\":$missing}\n\n"
            val result = chat(last + trailer + done)
            assertTrue("response.completed" in result && "usage" !in result)
            assertFailed(forward(last + trailer + done))
        }
        assertFailed(forward(last + done))
        assertFailed(forward(role + partial + last + usage))
    }

    @Test fun chatHoldsInterleavedCallsAndReasoningUntilDoneAndRestoresVirtualStepNamespace() {
        val route = ToolReasoningCache().Route("owner", "https://relay.example.org/v1", "ordinary-model")
        val first = Buffer().writeUtf8(chunk("""{"reasoning_content":"  private-"}""") +
            call(0, "a1", "sol_vscreen_", "{\"op\":") +
            call(1, "a2", "inspect", "{}") +
            chunk("""{"reasoning_content":"value\n终 "}""") +
            call(0, "a1", "step", "\"observe\"}") + chunk("{}", "tool_calls"))
        val tail = Buffer().writeUtf8(done)
        val out = ByteArrayOutputStream()
        val upstream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first.exhausted()) return first.read(sink, byteCount)
                assertFalse("function_call" in out.toString("UTF-8"))
                assertNull(replayed(route, "a1"))
                return tail.read(sink, byteCount)
            }
        }.buffer()
        ManagedResponsesStream.forwardChat(upstream, out, "local-model", chatRequest,
            ManagedResponsesStream.Delivery(), route)
        val wire = out.toString("UTF-8")
        assertFalse("private" in wire || "reasoning_content" in wire)
        val stream = events(wire)
        assertEquals("response.completed", stream.last().type())
        val items = stream.last().getValue("response").jsonObject.getValue("output").jsonArray
        assertEquals(2, items.size)
        assertEquals(JsonPrimitive("mcp__sol_bridge"), items[0].jsonObject["namespace"])
        assertEquals(JsonPrimitive("sol_vscreen_step"), items[0].jsonObject["name"])
        assertEquals(JsonPrimitive("""{"op":"observe"}"""), items[0].jsonObject["arguments"])
        assertEquals(JsonPrimitive("inspect"), items[1].jsonObject["name"])
        for (id in listOf("a1", "a2")) assertEquals(JsonPrimitive("  private-value\n终 "), replayed(route, id))
        val next = call(0, "a1", "mcp__sol_bridge__sol_vscreen_step", "{}") + chunk("{}", "tool_calls") + done
        assertTrue("response.completed" in chat(next, route))
        assertNull(replayed(route, "a1"))
    }

    @Test fun toolConstraintsRejectTheWholeStreamedBatchBeforePublishingOrCaching() {
        val route = ToolReasoningCache().Route("owner", "https://relay.example.org/v1", "ordinary-model")
        route.remember(listOf("a1"), JsonPrimitive("earlier"))
        val text = chunk("""{"content":"首","reasoning_content":"private-value"}""")
        val first = call(0, "a1", "inspect", "{}")
        val other = "mcp__sol_bridge__sol_vscreen_step"
        val pair = first + call(1, "a2", other, "{}")
        val finish = chunk("{}", "tool_calls") + done
        fun options(json: String) = JsonObject(chatRequest + Json.parseToJsonElement(json).jsonObject)
        val disabled = options("""{"tool_choice":"none"}""")
        val required = options("""{"tool_choice":"required"}""")
        val serial = options("""{"parallel_tool_calls":false}""")
        val inspect = options("""{"tool_choice":{"type":"function","name":"inspect"}}""")
        val single = options("""{"tool_choice":{"type":"function","name":"$other"}}""")
        for ((request, input) in listOf(
            disabled to first + finish,
            required to chunk("{}", "stop") + done,
            serial to pair + finish,
            inspect to pair + finish,
            single to first + finish,
        )) {
            val wire = chat(text + input, route, request)
            assertFailed(wire)
            assertTrue("首" in wire)
            assertEquals(JsonPrimitive("earlier"), replayed(route, "a1"))
        }
        for ((request, input) in listOf(
            disabled to chunk("{}", "stop") + done,
            required to pair + finish,
            serial to first + finish,
            inspect to first + finish,
            single to call(0, "a1", other, "{}") + finish,
            chatRequest to pair + finish,
        )) assertTrue("response.completed" in chat(text + input, request = request))
    }

    @Test fun namedChoiceIsUnambiguousAcrossNamespacesAndHashedTools() {
        val name = "render_" + "x".repeat(70)
        fun parse(text: String) = Json.parseToJsonElement(text).jsonObject
        val declared = parse("""{"tools":[
            {"type":"namespace","name":"one","tools":[{"type":"function","name":"$name"}]},
            {"type":"namespace","name":"two","tools":[{"type":"function","name":"$name"}]}
        ]}""")
        val named = parse("""{"type":"function","name":"$name","namespace":"two"}""")
        val request = JsonObject(declared + ("tool_choice" to named))
        val catalog = SolEmbeddedAgentRuntime.toolCatalog(request)
        val selected = ChatToolConstraints.namedWire(named, catalog)
        assertEquals("two", catalog.getValue(selected).group)
        assertThrows(IllegalArgumentException::class.java) {
            ChatToolConstraints.namedWire(JsonObject(named - "namespace"), catalog)
        }
        val finish = chunk("{}", "tool_calls") + done
        val other = catalog.keys.single { it != selected }
        assertFailed(chat(call(0, "a1", other, "{}") + finish, request = request))
        val ok = chat(call(0, "a1", selected, "{}") + finish, request = request)
        assertTrue("response.completed" in ok)
        assertTrue(""""namespace":"two"""" in ok)
    }

    @Test fun chatDisconnectOrInvalidBatchCannotReleaseToolsOrReplaceCachedReasoning() {
        val route = ToolReasoningCache().Route("owner", "https://relay.example.org/v1", "ordinary-model")
        route.remember(listOf("a1"), JsonPrimitive("earlier"))
        val start = chunk("""{"content":"首","reasoning_content":"private-value"}""") +
            call(0, "a1", "sol_vscreen_step", "{}")
        val finish = chunk("{}", "tool_calls")
        for (suffix in listOf(
            "", done, finish, finish + "data: [DONE]\n",
            chunk("{}", "stop") + done, chunk("{}", "length") + done,
            call(1, "a2", "inspect", "{") + finish + done,
            call(1, "a2", "undeclared_tool", "{}") + finish + done,
            call(0, "different_id", null, "") + finish + done,
            finish + usage.replace("\"total_tokens\":19", "\"total_tokens\":3"),
            finish + "data: {\"error\":{\"message\":\"private-value\"}}\n\n" + done,
        )) {
            val wire = chat(start + suffix, route)
            assertTrue("首" in wire)
            assertFailed(wire)
            assertEquals(JsonPrimitive("earlier"), replayed(route, "a1"))
        }
    }

    @Test fun desktopMessagesReflectValidatedToolsAndRetainQuestionNamespace() {
        val ns = """{"type":"namespace","name":"message_user","tools":[{"type":"function","name":"request_user_input"}]}"""
        val plan = """{"type":"function","name":"update_plan"}"""
        val request = Json.parseToJsonElement("""{"tools":[$plan,$ns]}""").jsonObject
        val question = call(0, "q1", "request_user_input", """{"questions":[]}""")
        val start = chunk("""{"content":"Which one?"}""")
        val wire = start + question + chunk("{}", "tool_calls") + done
        val output = events(chat(wire, request = request)).last().getValue("response").jsonObject.getValue("output").jsonArray
        assertEquals(JsonPrimitive("commentary"), output.first().jsonObject["phase"])
        assertEquals(JsonPrimitive("message_user"), output.last().jsonObject["namespace"])
        val other = ns.replace("message_user", "mcp__third_party")
        assertFailed(chat(wire, request = Json.parseToJsonElement("""{"tools":[$plan,$ns,$other]}""").jsonObject))
        val finalWire = start + chunk("{}", "stop") + done
        val complete = events(chat(finalWire, request = request)).single { it.type() == "response.output_item.done" }
        assertEquals(JsonPrimitive("final_answer"), complete.getValue("item").jsonObject["phase"])
        assertFalse(chat(finalWire).contains("\"phase\""))
        val buffered = SolEmbeddedAgentRuntime.translatedSse(
            "Final", emptyList(), JsonObject(emptyMap()), request = request,
        )
        val message = events(buffered).single { it.type() == "response.output_item.done" }.getValue("item").jsonObject
        assertEquals(JsonPrimitive("final_answer"), message["phase"])
    }

    @Test fun restoresOnlyDeclaredAndUnambiguousAgentNames() {
        for (group in listOf("multi_agent_v1", "collaboration")) {
            val leaf = """{"type":"function","name":"spawn_agent","parameters":{"type":"object","required":["message"]}}"""
            val ns = """{"type":"namespace","name":"$group","tools":[$leaf]}"""
            fun runCall(name: String, tools: String = ns, args: String = """{"message":"read"}""") = chat(
                call(0, "a1", name, args) + chunk("{}", "tool_calls") + done,
                request = Json.parseToJsonElement("""{"tools":[$tools]}""").jsonObject,
            )
            val other = ns.replace(group, "mcp__other")
            for (name in listOf("spawn_agent", "${group}__spawn_agent")) {
                val stream = events(runCall(name))
                assertEquals("response.completed", stream.last().type())
                val item = stream.single { it.type() == "response.output_item.done" }.getValue("item").jsonObject
                assertEquals(JsonPrimitive(group), item["namespace"])
                assertEquals(JsonPrimitive("spawn_agent"), item["name"])
                assertEquals(JsonPrimitive("a1"), item["call_id"])
                assertEquals(JsonPrimitive("""{"message":"read"}"""), item["arguments"])
            }
            assertFailed(runCall("spawn_agent", args = "{}"))
            assertFailed(runCall("spawn_agent", other))
            assertFailed(runCall("spawn_agent", "$ns,$other"))
            assertFailed(runCall("wait_agent"))
            assertFailed(runCall("maybe_spawn_agent"))
            val exact = events(runCall("spawn_agent", "$ns,$leaf"))
                .single { it.type() == "response.output_item.done" }.getValue("item").jsonObject
            assertFalse("namespace" in exact)
        }
    }

    @Test fun chatRejectsAmbiguousShortNamesAndHidesUncommittedFailures() {
        val ambiguous = Json.parseToJsonElement("""
            {"tools":[{"type":"namespace","name":"mcp__sol_bridge","tools":[{"type":"function","name":"sol_vscreen_step"}]},
            {"type":"namespace","name":"mcp__other","tools":[{"type":"function","name":"sol_vscreen_step"}]}]}
        """).jsonObject
        assertFailed(chat(call(0, "a1", "sol_vscreen_step", "{}") + chunk("{}", "tool_calls") + done,
            request = ambiguous))
        val out = ByteArrayOutputStream()
        val delivery = ManagedResponsesStream.Delivery()
        val failure = assertThrows(IOException::class.java) {
            ManagedResponsesStream.forwardChat(Buffer().writeUtf8(chunk("""{"reasoning_content":"private-value"}""") +
                "data: {\"error\":\"private-message\"}\n\n"), out, "local-model", chatRequest, delivery)
        }
        assertTrue(delivery.claimError())
        assertEquals(0, out.size())
        assertNull(failure.cause)
        assertFalse("private" in failure.message.orEmpty())
    }

    @Test fun firstTextFlushedBeforeReadingUsageEvenWithSplitUtf8() {
        val first = Buffer().writeUtf8("\uFEFF: keepalive\r\n\r\n" +
            chunk("""{"content":"首字","reasoning_content":"private-thought"}"""))
        val tail = Buffer().writeUtf8(chunk("""{"content":"🌟"}""", "stop") + usage)
        val out = object : ByteArrayOutputStream() {
            var flushed = ""
            override fun flush() { flushed = toString("UTF-8") }
        }
        val upstream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first.exhausted()) return first.read(sink, 1L)
                assertTrue("response.output_text.delta" in out.flushed && "首字" in out.flushed)
                assertFalse("response.completed" in out.flushed)
                return tail.read(sink, byteCount)
            }
        }.buffer()
        ManagedResponsesStream.forward(upstream, out, Service.CLI_MODEL)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream"))
        assertFalse("private-" in wire)
        val stream = events(wire)
        assertEquals(listOf("response.created", "response.output_item.added",
            "response.output_text.delta", "response.output_text.delta", "response.output_text.done",
            "response.output_item.done", "response.completed"), stream.map { it.type() })
        assertEquals(JsonPrimitive("首字🌟"), stream[4]["text"])
        val response = stream.last().getValue("response").jsonObject
        assertEquals(JsonPrimitive(Service.CLI_MODEL), response["model"])
        assertEquals(stream.first().getValue("response").jsonObject["id"], response["id"])
        val counts = response.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(12), counts["input_tokens"])
        assertEquals(JsonPrimitive(7), counts["output_tokens"])
        assertEquals(JsonPrimitive(19), counts["total_tokens"])
        assertEquals(JsonPrimitive(4), counts.getValue("input_tokens_details").jsonObject["cached_tokens"])
        assertEquals(JsonPrimitive(3), counts.getValue("output_tokens_details").jsonObject["reasoning_tokens"])
    }

    @Test fun bufferedTextDeltasAreEscapedAndCoalescedAfterImmediateFirstToken() {
        val input = chunk("""{"content":"首"}""") +
            chunk("""{"content":"二\n\"字"}""") +
            chunk("""{"content":"尾"}""") + chunk("{}", "stop") + done
        val out = object : ByteArrayOutputStream() {
            var flushes = 0
            override fun flush() { flushes++ }
        }
        ManagedResponsesStream.forwardChat(Buffer().writeUtf8(input), out, "local-model", chatRequest,
            ManagedResponsesStream.Delivery())
        val wire = out.toString("UTF-8")
        val stream = events(wire)
        val deltas = stream.filter { it.type() == "response.output_text.delta" }
        assertEquals(2, deltas.size)
        assertEquals(JsonPrimitive("首"), deltas[0]["delta"])
        assertEquals(JsonPrimitive("二\n\"字尾"), deltas[1]["delta"])
        assertTrue("first token, coalesced drain, and terminal flushes", out.flushes <= 4)
    }

    @Test fun sameFrameReversedCallsKeepTheirOwnFragmentsAndRejectIndexGaps() {
        val first = chunk("""{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"ins","arguments":"{\"b\":"}},{"index":0,"id":"call_a","function":{"name":"inspect","arguments":"{\"a\":"}}]}""")
        val last = chunk("""{"tool_calls":[{"index":1,"function":{"name":"pect","arguments":"2"}},{"index":0,"function":{"arguments":"1}"}},{"index":1,"function":{"arguments":"}"}}]}""", "tool_calls")
        for (wire in listOf(forward(role + first + last + usage, chatRequest), chat(role + first + last + done))) {
            val stream = events(wire)
            assertEquals("response.completed", stream.last().type())
            val calls = stream.last().getValue("response").jsonObject.getValue("output").jsonArray
            assertEquals(listOf(JsonPrimitive("call_a"), JsonPrimitive("call_b")), calls.map { it.jsonObject["call_id"] })
            assertEquals(listOf(JsonPrimitive("""{"a":1}"""), JsonPrimitive("""{"b":2}""")), calls.map { it.jsonObject["arguments"] })
            assertEquals(2, stream.count { it.type() == "response.function_call_arguments.done" })
        }
        assertFailed(chat(role + first + last))
        for (bad in listOf(first.replace("\"index\":1", "\"index\":2"), first.replace("call_b", "call_a"))) {
            val wire = forward(role + bad + last + usage, chatRequest)
            assertFailed(wire)
            assertTrue(wire.contains("invalid_tool_batch"))
            assertFailed(chat(role + bad + last + done))
        }
    }

    @Test fun managedIncompleteTurnsExplainTheFailureWithoutReleasingTools() {
        val text = role + chunk("""{"content":"partial"}""", "stop")
        val tools = role + call(0, "call_a", "inspect", "{}")
        val end = chunk("{}", "tool_calls")
        for ((input, code) in listOf(
            text + usage.removeSuffix(done) to "completion_truncated",
            tools + end + usage.trimEnd() to "completion_truncated",
            text + done to "missing_usage",
            tools + call(1, "call_b", "inspect", "{") + end + usage to "invalid_tool_batch"
        )) {
            val wire = forward(input, chatRequest)
            assertFailed(wire)
            assertTrue(wire, wire.contains(code))
            assertFalse(wire.contains("模型响应未完成"))
        }
    }

    @Test fun interleavedCallsPreserveSyntheticIdsAndNamespacesExactlyOnce() {
        val request = Json.parseToJsonElement("""{"tools":[{"type":"namespace","name":"mcp__sol_bridge","tools":[{"type":"function","name":"sol_vscreen_exec"}]},{"type":"function","name":"inspect"}]}""").jsonObject
        val input = role + chunk("""{"content":"准备"}""") +
            call(0, "call_a", "mcp__sol_bridge__", "{\"goal\":") +
            call(1, "call_b", "inspect", "{}") +
            call(0, null, "sol_vscreen_exec", "\"打开时钟\"}") +
            chunk("{}", "tool_calls") + usage
        val stream = events(forward(input + input, request))
        assertEquals("response.completed", stream.last().type())
        val items = stream.last().getValue("response").jsonObject.getValue("output").jsonArray
        assertEquals(3, items.size)
        assertEquals(items.toList(), stream.filter { it.type() == "response.output_item.done" }.map { it["item"] })
        val first = items[1].jsonObject
        assertEquals(JsonPrimitive("call_a"), first["call_id"])
        assertEquals(JsonPrimitive("mcp__sol_bridge"), first["namespace"])
        assertEquals(JsonPrimitive("sol_vscreen_exec"), first["name"])
        assertEquals(JsonPrimitive("""{"goal":"打开时钟"}"""), first["arguments"])
        assertEquals(JsonPrimitive("call_b"), items[2].jsonObject["call_id"])
        assertEquals(JsonPrimitive("inspect"), items[2].jsonObject["name"])
        assertFalse("namespace" in items[2].jsonObject)
        val deltas = stream.filter { it.type() == "response.function_call_arguments.delta" }
        assertEquals(listOf(first["arguments"], JsonPrimitive("{}")), deltas.map { it["delta"] })
        assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(2)), deltas.map { it["output_index"] })
        assertEquals(1, stream.count { it.type() == "response.completed" })
    }

    @Test fun hashedNamespaceRoundTripsThroughTheRequestCatalog() {
        val group = "very_long_namespace_".repeat(4)
        val request = Json.parseToJsonElement("""{"tools":[{"type":"namespace","name":"$group","tools":[{"type":"function","name":"run"}]}]}""").jsonObject
        val key = SolEmbeddedAgentRuntime.toolCatalog(request).keys.single()
        val input = call(0, "call_hash", key, "{}") + chunk("{}", "tool_calls") + usage
        val item = events(forward(input, request)).last().getValue("response").jsonObject
            .getValue("output").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(group), item["namespace"])
        assertEquals(JsonPrimitive("run"), item["name"])
        assertEquals(JsonPrimitive("call_hash"), item["call_id"])
        assertFailed(forward(input, JsonObject(emptyMap())))
    }

    @Test fun noHeadersOrInputDetailsOnEarlyFailure() {
        for (input in listOf("", "data: [DONE]\n\n", "data: {private-data}\n\n",
            "data: {\"error\":{\"message\":\"private-data\"}}\n\n",
            chunk("""{"role":"user"}"""), role.replace("go-assistant", "private-data"))) {
            val out = ByteArrayOutputStream()
            try {
                ManagedResponsesStream.forward(Buffer().writeUtf8(input), out, Service.CLI_MODEL)
                fail("Expected failure before response headers")
            } catch (e: IOException) {
                assertFalse(e.message.orEmpty().contains("private"))
                assertNull(e.cause)
                assertEquals(0, out.size())
            }
        }
    }

    @Test fun duplicateToolArgumentDoesNotReleaseAnyCallInTheBatch() {
        val calls = call(0, "a", "inspect", "{}") +
            call(1, "b", "inspect", """{"target":{"x":1,""") +
            call(1, null, null, """"\u0078":2}}""") + chunk("{}", "tool_calls")
        assertFailed(chat(calls + done))
        assertFailed(forward(calls + usage, chatRequest))
    }

    @Test fun toolFragmentErrorsDoNotReleaseEarlierCalls() {
        val first = call(0, "a", "inspect", "{}")
        val function = """"name":"inspect","arguments":"{}""""
        for (field in listOf(""""error":{"message":"private"}""",
                """"incomplete_details":{"reason":"length"}""", """"status":"failed"""")) {
            for (part in listOf("""$field,"function":{$function}""", """"function":{$function,$field}""")) {
                val calls = first + chunk("""{"tool_calls":[{"index":1,"id":"b","type":"function",$part}]}""", "tool_calls")
                assertFailed(chat(calls + done))
                assertFailed(forward(calls + usage, chatRequest))
            }
        }
    }

    private fun assertFailed(wire: String) {
        assertEquals(1, wire.split("HTTP/1.1").size - 1)
        val stream = events(wire)
        assertEquals(1, stream.count { it.type() == "response.failed" })
        assertEquals("response.failed", stream.last().type())
        assertFalse("response.completed" in wire)
        assertFalse("response.function_call_arguments" in wire)
        assertFalse("custom_tool_call" in wire)
        assertFalse("\"type\":\"function_call\"" in wire)
        assertFalse("private" in wire)
    }

    @Test fun selectedManagedAliasGuardsFastTextAndToolCompletion() {
        val alias = "go-glm-5.3-flash"
        fun alternate(part: String) = part.replace(Service.MODEL, alias)
        val text = chunk("""{"content":"hello"}""")
        val tools = call(0, "call_a", "inspect", "{}") + chunk("{}", "tool_calls")
        val legacy = forward(text + tools + usage, chatRequest, "deepseek-v4.1-flash")
        assertEquals("response.completed", events(legacy).last().type())
        val good = forward(alternate(text + tools) + usage, chatRequest, alias)
        val success = events(good)
        assertEquals("response.completed", success.last().type())
        assertEquals(JsonPrimitive(alias), success.last().getValue("response").jsonObject["model"])
        assertEquals(1, success.count { it.type() == "response.function_call_arguments.done" })
        assertThrows(IOException::class.java) { forward(text + usage, chatRequest, alias) }
        assertThrows(IOException::class.java) { forward(alternate(text) + usage, chatRequest) }
        assertFailed(forward(alternate(role) + text + alternate(tools) + usage, chatRequest, alias))
        assertFailed(forward(alternate(text) + tools + usage, chatRequest, alias))
        val legacyUsage = usage.replace("\"choices\":", "\"model\":\"go-assistant\",\"choices\":")
        assertFailed(forward(alternate(text + tools) + legacyUsage, chatRequest, alias))
        assertFailed(forward((text + tools).replace("\"model\":\"go-assistant\",", "") + usage, chatRequest, alias))
    }

    @Test fun incompleteOrInvalidBatchNeverReleasesAnyTool() {
        val first = call(0, "call_a", "inspect", "{}")
        val finish = chunk("{}", "tool_calls")
        for (suffix in listOf("", finish, finish + usage.substringBefore("[DONE]"),
            finish + "data: [DONE]\n\n", chunk("{}", "stop") + usage,
            call(1, "call_b", "inspect", "{") + finish + usage,
            call(1, "call_a", "inspect", "{}") + finish + usage,
            call(2, "call_c", "inspect", "{}") + finish + usage,
            finish + usage.replace("cached_tokens\":4", "cached_tokens\":13"),
            finish + usage.replace("reasoning_tokens\":3", "reasoning_tokens\":8"),
            finish + usage.replace("total_tokens\":19", "total_tokens\":5"),
            "data: {\"error\":{\"message\":\"private-error\"}}\n\n",
            "event: error\ndata: private-error\n\n")) {
            assertFailed(forward(role + first + suffix))
        }
    }

    @Test fun multilineFramesHandleCacheHitAlternativeAndDoNotHideTruncation() {
        val text = chunk("""{"content":"ok"}""", "stop").replace("\"choices\":", "\r\ndata: \"choices\":")
        val wire = forward(text + usage.replace("\"prompt_tokens_details\":{\"cached_tokens\":4}", "\"prompt_cache_hit_tokens\":4"))
        assertEquals("response.completed", events(wire).last().type())
        assertTrue("\"cached_tokens\":4" in wire)
        assertFailed(forward(text + usage.replace("\"usage\":{", "\"usage\":{\"prompt_cache_hit_tokens\":5,")))
        assertFailed(forward(text))
    }

    @Test fun brokenOutputNeverThrowsToOuterHttpFallback() {
        val broken = object : OutputStream() {
            override fun write(b: Int) { throw IOException("private-error") }
        }
        ManagedResponsesStream.forward(Buffer().writeUtf8(role), broken, Service.CLI_MODEL)
    }

    @Test fun errorWinsBeforeAnyValidFrameAndLateCallbackCannotWrite() {
        val out = ByteArrayOutputStream()
        val delivery = ManagedResponsesStream.Delivery()
        fun send(input: String) = ManagedResponsesStream.forward(
            Buffer().writeUtf8(input), out, Service.CLI_MODEL, null, delivery)
        assertThrows(IOException::class.java) { send("data: {bad}\n\n") }
        assertTrue(delivery.claimError())
        out.write("HTTP/1.1 503 Service Unavailable\r\n\r\n".toByteArray())
        assertThrows(IOException::class.java) { send(role + chunk("""{"content":"late"}""","stop") + usage) }
        assertFalse(delivery.claimError())
        assertEquals("HTTP/1.1 503 Service Unavailable\r\n\r\n",out.toString("UTF-8"))
    }

    @Test fun byokChatToleratesVendorCallIdsMissingIndexEmptyContinuationFieldsAndZeroArgTools() {
        val route = Json.parseToJsonElement(
            """{"tools":[{"type":"function","name":"ping"},{"type":"function","name":"echo"}]}""",
        ).jsonObject
        val stream =
            // Vendor callId with colon & dot, missing `index`, zero-arg blank arguments
            """data: {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"fc:vendor.1/a@b","type":"function","function":{"name":"ping","arguments":""}}]}}]}""" + "\n\n" +
            // Continuation chunk with empty `id: ""` and `type: ""` plus a second call whose first chunk omits `function`
            """data: {"id":"c1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"","type":"","function":{"arguments":""}}]}}]}""" + "\n\n" +
            """data: {"id":"c1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call:2","type":"function"}]}}]}""" + "\n\n" +
            """data: {"id":"c1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"","type":"","function":{"name":"echo","arguments":"{\"v\":1}"}}]}}]}""" + "\n\n" +
            // Extra choice entry with index != 0 ignored safely; terminates with `event: done`
            """data: {"id":"c1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"},{"index":1,"delta":{"content":"ignored"}}]}""" + "\n\n" +
            "event: done\ndata: [DONE]\n\n"
        val wire = chat(stream, request = route)
        val parsed = events(wire)
        assertEquals("response.completed", parsed.last().type())
        val items = parsed.last().getValue("response").jsonObject.getValue("output").jsonArray
        assertEquals(2, items.size)
        assertEquals(JsonPrimitive("fc:vendor.1/a@b"), items[0].jsonObject["call_id"])
        assertEquals(JsonPrimitive("{}"), items[0].jsonObject["arguments"])
        assertEquals(JsonPrimitive("call:2"), items[1].jsonObject["call_id"])
        assertEquals(JsonPrimitive("""{"v":1}"""), items[1].jsonObject["arguments"])

        // Uncommitted schema errors throw StreamFormatException (subclass of IOException, cause == null).
        val out = ByteArrayOutputStream()
        val ex = assertThrows(ManagedResponsesStream.StreamFormatException::class.java) {
            ManagedResponsesStream.forwardChat(Buffer().writeUtf8("data: {malformed}\n\n"), out, "m", route, ManagedResponsesStream.Delivery())
        }
        assertNull(ex.cause)
        assertEquals(0, out.size())
    }

    @Test fun cancellationWhileFirstHeaderIsInFlightCannotAppendErrorOrTools() {
        val delivery = ManagedResponsesStream.Delivery()
        val headerStarted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val out = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                headerStarted.countDown()
                assertTrue(resume.await(3, TimeUnit.SECONDS))
                super.write(bytes, offset, length)
            }
        }
        val input = role + call(0,"call_a","inspect","{}") + chunk("{}", "tool_calls") + usage
        val callback = FutureTask {
            ManagedResponsesStream.forward(Buffer().writeUtf8(input),out,Service.CLI_MODEL,null,delivery)
        }
        Thread(callback, "mock-response").apply { isDaemon = true; start() }
        try {
            assertTrue(headerStarted.await(3, TimeUnit.SECONDS))
            assertFalse(delivery.claimError())
        } finally {
            resume.countDown()
        }
        callback.get(3, TimeUnit.SECONDS)
        val wire = out.toString("UTF-8")
        assertTrue(wire.startsWith("HTTP/1.1 200"))
        assertFalse(wire.contains("event:"))
        assertFalse(wire.contains("function_call"))
    }

    @Test fun staleConsentBetweenTextAndDoneCannotReleaseQueuedCalls() {
        var live = true
        val delivery = ManagedResponsesStream.Delivery { live }
        val first = Buffer().writeUtf8(chunk("""{"content":"hello"}""") + call(0,"call_a","inspect","{}"))
        val rest = Buffer().writeUtf8(chunk("{}", "tool_calls") + usage)
        val out = ByteArrayOutputStream()
        val upstream = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first.exhausted()) return first.read(sink,byteCount)
                live = false
                return rest.read(sink,byteCount)
            }
        }.buffer()
        ManagedResponsesStream.forward(upstream,out,Service.CLI_MODEL,null,delivery)
        val wire = out.toString("UTF-8")
        assertTrue(wire.contains("hello"))
        assertFalse(wire.contains("function_call"))
        assertFalse(wire.contains("response.completed"))
        assertEquals(1, wire.split("event: response.failed").size - 1)
        assertTrue("stream_context_changed" in wire)
        assertFalse("private-source" in wire)
        assertFalse(delivery.claimError())
    }

    @Test fun longReasoningAndHeartbeatFramesProduceOnlyBoundedPublicProgress() {
        val out = ByteArrayOutputStream()
        var clock = 0L
        val delivery = ManagedResponsesStream.Delivery({ clock }, { true })
        val hidden = chunk("""{"reasoning_content":"private-value"}""")
        val pieces = listOf(hidden, ": private-comment\n\n", hidden,
            "event: ping\ndata: {\"type\":\"ping\"}\n\n",
            chunk("""{"content":"answer"}""", "stop") + usage)
        var step = 0
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (step == pieces.size) return -1L
                clock = TimeUnit.SECONDS.toNanos(listOf(1L, 16L, 18L, 32L, 33L)[step])
                return Buffer().writeUtf8(pieces[step++]).read(sink, byteCount)
            }
        }.buffer()
        ManagedResponsesStream.forward(source, out, Service.CLI_MODEL, null, delivery)
        val wire = out.toString("UTF-8")
        assertFalse("private" in wire)
        val stream = events(wire)
        assertEquals(1, stream.count { it.type() == "response.created" })
        assertEquals(1, stream.count { it.type() == "response.in_progress" })
        assertEquals("response.completed", stream.last().type())
        assertEquals(JsonPrimitive("answer"), stream.single { it.type() == "response.output_text.done" }["text"])
    }

    @Test fun longPrivateReasoningCanExceedEightMiBWithoutBeingEmittedOrClippedForReplay() {
        val route = ToolReasoningCache().Route("owner", "https://relay.example.org/v1", "ordinary-model")
        route.remember(listOf("a1"), JsonPrimitive("earlier"))
        val source = Buffer()
        val large = chunk(buildJsonObject { put("reasoning_content", "private-".repeat(8192)) }.toString())
        repeat(130) { source.writeUtf8(large) }
        source.writeUtf8(call(0, "a1", "inspect", "{}") + chunk("{}", "tool_calls") + done)
        assertTrue(source.size > 8 * 1024 * 1024)
        val out = ByteArrayOutputStream()
        ManagedResponsesStream.forwardChat(source, out, "m", chatRequest, ManagedResponsesStream.Delivery(), route)
        val wire = out.toString("UTF-8")
        assertFalse("private" in wire)
        assertEquals("response.completed", events(wire).last().type())
        assertNull(replayed(route, "a1"))
    }

    @Test fun splitCrLfBareCrAndCleanTextEndAreAcceptedWithoutRelaxingToolTermination() {
        val text = chunk("""{"content":"完🌟"}""", "stop")
        val body = "\uFEFF: hello\r\revent: message\r" + text.replace("\r\n", "\r") +
            usage.replace("\n", "\r").trimEnd()
        val input = Buffer().writeUtf8(body)
        val out = ByteArrayOutputStream()
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long) = input.read(sink, 1)
        }.buffer()
        ManagedResponsesStream.forward(source, out, Service.CLI_MODEL)
        val wire = out.toString("UTF-8")
        assertEquals("response.completed", events(wire).last().type())
        assertTrue("完🌟" in wire)
        assertTrue("response.completed" in chat(text.trimEnd()))
        assertFailed(forward(text + usage.removeSuffix(done)))
        assertFailed(forward(text + usage.dropLast(5)))
        assertFailed(chat(text + "data: [DO"))
        assertFailed(chat(text + "data: {"))
        assertFailed(forward(call(0, "a1", "inspect", "{}") + chunk("{}", "tool_calls") + usage.trimEnd()))
        assertFailed(chat(call(0, "a1", "inspect", "{}") + chunk("{}", "tool_calls") + done.trimEnd()))
    }

    @Test fun aiStudioKeepsSeparateThinkingUsageWithoutWeakeningOtherRoutesOrAcceptingMissingFinish() {
        val route = ToolReasoningCache().Route("owner", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro")
        val prefix = chunk("""{"content":"answer"}""")
        val end = chunk("{}", "stop")
        val counts = """data: {"choices":[],"usage":{"prompt_tokens":758,"completion_tokens":102,"total_tokens":1725}}""" + "\n\n"
        val leading = """data: {"choices":[],"usage":{"prompt_tokens":758}}""" + "\n\n"
        val response = events(chat(leading + prefix + end + counts + done, route)).last()
        assertEquals("response.completed", response.type())
        val tokens = response.getValue("response").jsonObject.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(967), tokens["output_tokens"])
        assertEquals(JsonPrimitive(1725), tokens["total_tokens"])
        assertFalse("output_tokens_details" in tokens)
        val split = counts.replace("\"total_tokens\"", "\"completion_tokens_details\":{\"reasoning_tokens\":865},\"total_tokens\"")
        val detailed = events(chat(prefix + end + split, route)).last().getValue("response").jsonObject.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(967), detailed["output_tokens"])
        assertEquals(JsonPrimitive(865), detailed.getValue("output_tokens_details").jsonObject["reasoning_tokens"])
        assertFailed(chat(prefix + counts + done, route))
        assertFailed(chat(prefix + end + counts.replace("1725", "859") + done, route))
        assertFailed(chat(prefix + end + counts + done))
        assertFailed(forward(prefix + end + counts + done))
    }

    @Test fun aiStudioLowercaseStopAfterToolsStillNeedsDoneAndAValidatedBatch() {
        val route = ToolReasoningCache().Route("owner", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3-flash-preview")
        val tool = chunk("""{"role":"assistant","tool_calls":[{"extra_content":{"google":{"thought_signature":"private-sig"}},"function":{"arguments":"{}","name":"inspect"},"id":"call_1","type":"function"}]}""")
        val stop = chunk("""{"role":"assistant"}""", "stop")
        assertFailed(chat(tool + stop, route))
        assertFailed(chat(tool + stop + done))
        assertFailed(chat(tool + call(1, "call_2", "unknown", "{}") + stop + done, route))
        assertNull(route.geminiSignature("call_1"))
        val result = chat(tool + stop + done, route)
        assertEquals("response.completed", events(result).last().type())
        assertEquals(1, events(result).count { it.type() == "response.function_call_arguments.done" })
        assertFalse("private" in result)
        assertEquals("private-sig", route.geminiSignature("call_1"))
    }

    @Test fun aiStudioStreamsSignaturesOnlyToTheirCallsAfterValidToolCompletion() {
        val route = ToolReasoningCache().Route("owner", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3-flash-preview")
        val first = call(0, "a1", "inspect", "{")
        val second = call(1, "a2", "inspect", "{}")
        val signed = chunk("""{"tool_calls":[{"index":0,"extra_content":{"google":{"thought_signature":"private-sig"}}}]}""")
        val tail = call(0, null, null, "}") + chunk("{}", "tool_calls")
        assertFailed(chat(first + signed + second + tail, route))
        assertNull(route.geminiSignature("a1"))
        assertFailed(chat(first + signed + signed.replace("private-sig", "other") + tail + done, route))
        assertNull(route.geminiSignature("a1"))
        val result = chat(first + second + signed + tail + done, route)
        assertEquals("response.completed", events(result).last().type())
        assertFalse("private" in result)
        assertEquals("private-sig", route.geminiSignature("a1"))
        assertNull(route.geminiSignature("a2"))
    }

    @Test fun geminiRelayStopOnlyCompletesTextAndNeverReleasesAnInvalidToolBatch() {
        fun relay(input: String): String {
            val out = ByteArrayOutputStream()
            ManagedResponsesStream.forwardChat(Buffer().writeUtf8(input), out, "gemini-2.5",
                chatRequest, ManagedResponsesStream.Delivery())
            return out.toString("UTF-8")
        }
        val partial = chunk("""{"content":"hello"}""", "FINISH_REASON_UNSPECIFIED")
        val stop = chunk("{}", "STOP")
        assertTrue("response.completed" in relay(partial + stop + done))
        assertFailed(relay(partial + done))
        assertFailed(relay(partial + chunk("{}", "MAX_TOKENS") + done))
        assertFailed(relay(call(0, "call_a", "inspect", "{}") + stop + done))
        assertFailed(forward(role + stop + usage))
    }

    @Test fun repeatedEquivalentUsageDoesNotDoubleBillAndConflictsStayFatal() {
        val text = chunk("""{"content":"answer"}""", "stop")
        val trailer = usage.removeSuffix(done)
        val wire = forward(text + trailer + usage)
        assertEquals("response.completed", events(wire).last().type())
        assertEquals(1, events(wire).count { it["response"]?.jsonObject?.containsKey("usage") == true })
        assertFailed(forward(text + trailer + usage.replace("cached_tokens\":4", "cached_tokens\":3")))
        assertFailed(forward(text + trailer + usage.replace("\"choices\":", "\"id\":\"other\",\"choices\":")))
        assertFailed(forward(text + trailer + usage.replace("\"choices\":", "\"model\":\"other\",\"choices\":")))
        assertFailed(forward(text + "event: ping\ndata: {\"error\":\"private\"}\n\n" + usage))
    }

    @Test fun managedEarlyFailuresSurviveTransportWithoutProviderDetails() {
        for (code in listOf("completion_timeout", "completion_truncated", "completion_failed")) {
            val error = assertThrows(IOException::class.java) {
                forward("data: " + """{"error":{"code":"$code","message":"private"}}""" + "\n\n")
            }
            val mapped = ai.sol.next.auth.ModelServiceUnavailable.stream(error)
            val failure = ai.sol.next.auth.managedFailure(mapped)
            assertEquals(code, failure.type)
            assertFalse(failure.message.contains("private"))
            assertFalse(mapped.transientStream)
            assertFalse(mapped.rejectedPayload)
        }
    }

    @Test fun managedFailureCategoriesPreserveProgressWithoutForwardingRawMessages() {
        val prefix = chunk("""{"content":"partial"}""")
        for (code in listOf("completion_timeout", "completion_truncated", "completion_failed")) {
            val wire = forward(prefix + "data: " + """{"error":{"code":"$code","message":"private"}}""" + "\n\n")
            assertFailed(wire)
            assertTrue(wire.contains(code))
            assertTrue(wire.contains("partial"))
        }
        val limited = forward(prefix + chunk("{}", "length") + usage)
        assertFailed(limited)
        assertTrue(limited.contains("output_limit"))
    }

    @Test fun truncationAndFilteredOutputAreNeverSuccessfulEvenWithUsageAndDone() {
        for (reason in listOf("length", "content_filter")) {
            val body = chunk("""{"content":"partial"}""") + chunk("{}", reason)
            assertFailed(chat(body + done))
            assertFailed(chat(body))
            assertFailed(forward(body + usage))
        }
        val text = chunk("""{"content":"partial"}""", "stop")
        val badDelta = """[{"index":0,"delta":{"error":"private"}}]"""
        assertFailed(chat(text + usage.replace("[]", badDelta)))
        assertFailed(chat(text + usage.replace("[]", """[{"finish_reason":"length"}]""")))
    }

    @Test fun repeatedUnindexedIdsRouteToOneCallAndAmbiguousOrMissingArgumentsFailClosed() {
        val first = call(0, "a1", "inspect", "{").replace("\"index\":0,", "")
        val second = call(1, "a2", "inspect", "{}")
        val end = chunk("{}", "tool_calls") + done
        val rest = call(0, "a1", null, "}").replace("\"index\":0,", "")
        val wire = chat(first + second + rest + end)
        val stream = events(wire)
        assertEquals("response.completed", stream.last().type())
        assertEquals(2, stream.count { it.type() == "response.function_call_arguments.done" })
        assertFailed(chat(first + second + call(0, null, null, "}").replace("\"index\":0,", "") + end))
        val request = Json.parseToJsonElement("""
            {"tools":[{"type":"function","name":"inspect","parameters":{"type":"object",
            "properties":{"path":{"type":"string"}},"required":["path"]}}]}
        """).jsonObject
        for (args in listOf("", "{}", """{"x":1}""", "{")) {
            assertFailed(chat(call(0, "a1", "inspect", args) + end, request = request))
        }
    }

    @Test fun byokChatToleratesRealWorldRelayQuirksWithoutBreakingManagedStrictness() {
        val quirky = buildString {
            append("event: ping\n\n")
            append("""data: {"id":"","object":"","model":"","choices":[]}""" + "\n\n")
            append("""data: {"id":"chunk-1","object":"chat.completion","model":"deepseek-flash","choices":[{"index":0,"delta":{"role":"","content":"你好"},"finish_reason":""}]}""" + "\n\n")
            append("""data: {"id":"chunk-2","object":"chat.completion.chunk","model":"deepseek-v4.1-flash","choices":[{"index":0,"delta":{"content":"！"},"finish_reason":"stop"}]}""" + "\n\n")
            append("""data: {"id":"chunk-3","choices":[{"index":0,"delta":null,"finish_reason":null}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}""" + "\n\n")
        }
        // Notice: even without trailing `data: [DONE]`, clean EOF after text-only stop completes cleanly for BYOK.
        val wire = chat(quirky)
        val stream = events(wire)
        assertEquals("response.completed", stream.last().type())
        assertEquals(JsonPrimitive("你好！"), stream.single { it.type() == "response.output_text.done" }["text"])
        val counts = stream.last().getValue("response").jsonObject.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(8), counts["total_tokens"])
    }

    private val patchReq = Json.parseToJsonElement("""
        {"tools":[{"type":"custom","name":"apply_patch","format":{"type":"grammar","syntax":"lark"}}],"input":"edit"}
    """).jsonObject
    private val patch = "*** Begin Patch\n*** Add File: a.txt\n+ok: \"value\"\n*** End Patch"
    private val patchArgs = buildJsonObject { put("input", patch) }.toString()

    @Test fun customPatchSurvivesChatRoundTripAndBothResponsesPaths() {
        val stream = role + call(0, "call_a", "apply_patch", patchArgs.take(9)) +
            call(0, null, null, patchArgs.drop(9)) + chunk("{}", "tool_calls") + usage
        val buffered = Json.parseToJsonElement("""
            {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
                {"id":"call_a","type":"function","function":{"name":"apply_patch","arguments":${JsonPrimitive(patchArgs)}}}
            ]}}]}
        """).jsonObject
        for (wire in listOf(forward(stream, patchReq), chat(stream, request = patchReq),
            SolEmbeddedAgentRuntime.buildResponsesSseFromChat(buffered, patchReq))) {
            val events = events(wire)
            assertEquals("response.completed", events.last().type())
            assertEquals(JsonPrimitive(patch), events.single { it.type() == "response.custom_tool_call_input.delta" }["delta"])
            assertEquals(JsonPrimitive(patch), events.single { it.type() == "response.custom_tool_call_input.done" }["input"])
            val item = events.single { it.type() == "response.output_item.done" }.getValue("item").jsonObject
            assertEquals("custom_tool_call", item.type())
            assertEquals(JsonPrimitive(patch), item["input"])
            assertFalse("arguments" in item)
            val history = JsonObject(patchReq + ("input" to buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "edit") })
                add(item)
                add(buildJsonObject { put("type", "custom_tool_call_output"); put("call_id", "call_a"); put("output", "ok") })
            }))
            val translated = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(history, "deepseek-flash", "high")
            val fn = translated.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject
            assertEquals(JsonPrimitive("apply_patch"), fn["name"])
            assertEquals(JsonPrimitive(false), fn.getValue("parameters").jsonObject["additionalProperties"])
            val messages = translated.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), messages.map { it.getValue("role").jsonPrimitive.content })
            val prev = messages[1].getValue("tool_calls").jsonArray.single().jsonObject.getValue("function").jsonObject
            assertEquals(JsonPrimitive(patchArgs), prev["arguments"])
            assertEquals(JsonPrimitive("call_a"), messages.last()["tool_call_id"])
            assertFailed(forward(stream, history))
        }
    }

    @Test fun patchRequiresAnExplicitDeclarationAndExactlyOneCompleteStringInput() {
        fun send(args: String, req: JsonObject? = patchReq) =
            forward(role + call(0, "call_a", "apply_patch", args) + chunk("{}", "tool_calls") + usage, req)
        assertFailed(send(patchArgs, null))
        assertFailed(send(patchArgs, chatRequest))
        for (args in listOf("""{"input":false}""", """{"command":["apply_patch"]}""",
            patchArgs.replace("*** End Patch", ""), patchArgs.replace("*** Begin Patch", "echo"),
            patchArgs.dropLast(1) + ""","command":"echo"}""", """{"input":"other",${patchArgs.drop(1)}""")) {
            assertFailed(send(args))
        }
        assertFailed(forward(role + call(0, "call_a", "apply_patch", patchArgs), patchReq))
    }

    @Test fun lookaheadUnderstandsCrAndDoesNotConsumeOrWaitForMoreBytes() {
        for (eol in listOf("\n", "\r", "\r\n")) {
            for (suffix in listOf("", "data: hello", "data: hello" + eol, "event: ping" + eol + "data: x" + eol)) {
                val source = Buffer().writeUtf8(suffix)
                assertFalse(ManagedResponsesStream.hasCompleteBufferedEvent(source))
                assertEquals(suffix, source.readUtf8())
            }
            val sequence = ("event: message" + eol + "data: 正文" + eol + eol).repeat(2048)
            val buffer = Buffer().writeUtf8(sequence)
            assertTrue(ManagedResponsesStream.hasCompleteBufferedEvent(buffer))
            assertEquals(sequence, buffer.readUtf8())
        }
    }
}
