// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.*
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class MobileProviderStreamTest {
    private val request = Json.parseToJsonElement(
        """{"tools":[{"type":"namespace","name":"mcp__sol_bridge","tools":[{"type":"function","name":"inspect"}]},{"type":"function","name":"clock"}]}""",
    ).jsonObject

    private fun event(type: String, fields: String = "") =
        "event: $type\r\ndata: {\"type\":\"$type\"$fields}\r\n\r\n"

    private val start = event("message_start", ""","message":{"role":"assistant","usage":{"input_tokens":7,"output_tokens":1,"cache_read_input_tokens":4,"cache_creation_input_tokens":2}}""")
    private val stop = event("message_stop")
    private fun block(index: Int, part: String) =
        event("content_block_start", ""","index":$index,"content_block":$part""")
    private fun delta(index: Int, part: String) =
        event("content_block_delta", ""","index":$index,"delta":$part""")
    private fun end(index: Int) = event("content_block_stop", ""","index":$index""")
    private fun reason(value: String) =
        event("message_delta", ""","delta":{"stop_reason":"$value"},"usage":{"output_tokens":6}""")
    private fun args(index: Int, fragment: String) =
        delta(index, """{"type":"input_json_delta","partial_json":${JsonPrimitive(fragment)}}""")
    private val firstTool = """{"type":"tool_use","name":"mcp__sol_bridge__inspect","id":"tool_a","input":{}}"""

    private fun gem(parts: String, finish: String = "", usage: String = ""): String {
        val reason = if (finish.isEmpty()) "" else ""","finishReason":"$finish""""
        val counts = if (usage.isEmpty()) "" else ""","usageMetadata":$usage"""
        return """data: {"responseId":"private-id","candidates":[{"index":0,"content":{"role":"model","parts":[$parts]}$reason}]$counts}""" + "\n\n"
    }

    private fun forward(gemini: Boolean, body: String): String {
        val out = ByteArrayOutputStream()
        MobileProviderStream.forward(gemini, Buffer().writeUtf8(body), out, "alias", request, ManagedResponsesStream.Delivery())
        return out.toString("UTF-8")
    }

    // The tail is unavailable until a complete text delta has actually been flushed to the CLI.
    private fun staged(gemini: Boolean, prefix: String, tail: String): JsonObject {
        val first = Buffer().writeUtf8("\uFEFF: keepalive\r\n\r\n" + prefix)
        val last = Buffer().writeUtf8(tail)
        val out = object : ByteArrayOutputStream() {
            var flushed = ""
            override fun flush() { flushed = toString("UTF-8") }
        }
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = fail("Adapter closed the HTTP source")
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first.exhausted()) return first.read(sink, 1L)
                assertTrue("response.output_text.delta" in out.flushed && "开始🌟" in out.flushed)
                assertFalse("function_call" in out.toString("UTF-8"))
                assertFalse("response.completed" in out.flushed)
                assertFalse("Reading beyond terminal event", last.exhausted())
                return last.read(sink, byteCount)
            }
        }.buffer()
        MobileProviderStream.forward(gemini, source, out, "alias", request, ManagedResponsesStream.Delivery())
        assertTrue(last.exhausted())
        assertFalse("private" in out.flushed)
        val frames = out.flushed.lineSequence().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
        val response = frames.single { it["type"] == JsonPrimitive("response.completed") }.getValue("response").jsonObject
        assertEquals(JsonPrimitive("alias"), response["model"])
        val output = response.getValue("output").jsonArray
        assertEquals(output.toList(), frames.filter { it["type"] == JsonPrimitive("response.output_item.done") }.map { it["item"] })
        return response
    }

    @Test fun anthropicFlushesTextAndDefersFragmentedAndEmptyToolsUntilMessageStop() {
        val prefix = start + event("ping") +
            block(0, """{"type":"thinking","thinking":""}""") +
            delta(0, """{"type":"thinking_delta","thinking":"private-thought"}""") +
            delta(0, """{"type":"signature_delta","signature":"private-signature"}""") + end(0) +
            block(1, """{"type":"redacted_thinking","data":"private-redacted"}""") + end(1) +
            block(2, """{"type":"text","text":""}""") +
            delta(2, """{"type":"text_delta","text":"开始🌟"}""") + end(2) +
            block(3, firstTool) + args(3, "") + args(3, "{\"x\":") + args(3, "\"检查\"}") + end(3) +
            block(4, """{"type":"tool_use","name":"clock","id":"tool_b","input":{}}""") + end(4) +
            reason("tool_use")
        val response = staged(false, prefix, stop)
        val items = response.getValue("output").jsonArray
        assertEquals(3, items.size)
        val first = items[1].jsonObject
        assertEquals(JsonPrimitive("mcp__sol_bridge"), first["namespace"])
        assertEquals(JsonPrimitive("inspect"), first["name"])
        assertEquals(JsonPrimitive("tool_a"), first["call_id"])
        assertEquals(JsonPrimitive("""{"x":"检查"}"""), first["arguments"])
        assertEquals(JsonPrimitive("tool_b"), items[2].jsonObject["call_id"])
        assertEquals(JsonPrimitive("{}"), items[2].jsonObject["arguments"])
        val counts = response.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(13), counts["input_tokens"])
        assertEquals(JsonPrimitive(6), counts["output_tokens"])
        assertEquals(JsonPrimitive(19), counts["total_tokens"])
        assertEquals(JsonPrimitive(4), counts.getValue("input_tokens_details").jsonObject["cached_tokens"])
    }

    @Test fun geminiFlushesTextAndDefersToolsUntilStopWithoutLeakingThoughts() {
        val prefix = gem("""{"thought":true,"text":"private-thought"},{"text":"开始🌟","thoughtSignature":"private-signature"}""")
            .replace("\"candidates\":", "\ndata: \"candidates\":") +
            gem("""{"functionCall":{"name":"clock","args":{}}},{"functionCall":{"id":"call_b","name":"mcp__sol_bridge__inspect","args":{"x":2}}}""")
        val response = staged(true, prefix, gem("""{"text":"完成"}""", "STOP",
            """{"promptTokenCount":8,"toolUsePromptTokenCount":5,"candidatesTokenCount":6,"thoughtsTokenCount":3,"cachedContentTokenCount":2}"""))
        val items = response.getValue("output").jsonArray
        assertEquals(3, items.size)
        assertEquals(JsonPrimitive("开始🌟完成"), items[0].jsonObject.getValue("content").jsonArray.single().jsonObject["text"])
        assertTrue(items[1].jsonObject.getValue("call_id").jsonPrimitive.content.startsWith("call_"))
        assertEquals(JsonPrimitive("clock"), items[1].jsonObject["name"])
        assertEquals(JsonPrimitive("call_b"), items[2].jsonObject["call_id"])
        assertEquals(JsonPrimitive("mcp__sol_bridge"), items[2].jsonObject["namespace"])
        assertEquals(JsonPrimitive("""{"x":2}"""), items[2].jsonObject["arguments"])
        val counts = response.getValue("usage").jsonObject
        assertEquals(JsonPrimitive(13), counts["input_tokens"])
        assertEquals(JsonPrimitive(9), counts["output_tokens"])
        assertEquals(JsonPrimitive(22), counts["total_tokens"])
        assertEquals(JsonPrimitive(2), counts.getValue("input_tokens_details").jsonObject["cached_tokens"])
        assertEquals(JsonPrimitive(3), counts.getValue("output_tokens_details").jsonObject["reasoning_tokens"])
    }

    @Test fun geminiNativeKeepsEachParallelSignatureOnItsOriginalPartOnly() {
        val route = ToolReasoningCache().Route("owner", "https://generativelanguage.googleapis.com/v1beta", "gemini-3-flash-preview")
        val first = gem("""{"thoughtSignature":"private-first","functionCall":{"name":"clock","id":"a","args":{}}}""")
        val second = gem("""{"functionCall":{"name":"clock","id":"b","args":{}}}""")
        val end = gem("", "STOP")
        fun run(body: String): String {
            val out = ByteArrayOutputStream()
            MobileProviderStream.forward(true, Buffer().writeUtf8(body), out, "gemini", request, ManagedResponsesStream.Delivery(), route)
            return out.toString("UTF-8")
        }
        failed(run(first + second))
        assertNull(route.geminiSignature("a"))
        val wire = run(first + second + end)
        assertTrue("response.completed" in wire)
        assertFalse("private" in wire)
        assertEquals("private-first", route.geminiSignature("a"))
        assertNull(route.geminiSignature("b"))
        val textSig = gem("""{"text":"answer","thoughtSignature":"private-text"}""")
        assertTrue("response.completed" in run(textSig + second + end))
        assertNull(route.geminiSignature("b"))
    }

    @Test fun geminiUsageOnlyFrameNeedsStopAndIsDiscardedWhenGenerationContinues() {
        val text = gem("""{"text":"view"}""")
        val usage = """data: {"usageMetadata":{"promptTokenCount":8,"candidatesTokenCount":6,"thoughtsTokenCount":3}}""" + "\n\n"
        val stop = gem("", "STOP")
        failed(forward(true, text + usage))
        val wire = forward(true, text + usage + stop.trimEnd())
        assertTrue("response.completed" in wire && "\"total_tokens\":17" in wire)
        assertFalse("\"usage\"" in forward(true, text + usage + text + stop))
    }

    @Test fun textOnlyStreamsCanFinishWithoutUsage() {
        val input = start + block(0, """{"type":"text","text":"hello"}""") + end(0) +
            event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + stop
        for (wire in listOf(forward(false, input), forward(true, gem("""{"text":"hello"}""", "STOP")))) {
            assertTrue("response.completed" in wire && "hello" in wire)
            assertFalse("\"usage\"" in wire)
        }
    }

    @Test fun geminiCleanFinalStopCanEndAtEofButNoMissingStopOrUnterminatedTool() {
        val prefix = gem("""{"text":"first"}""")
        val end = gem("""{"text":"终"}""", "STOP")
        for (last in listOf(end, end.dropLast(1), end.trimEnd())) {
            val wire = forward(true, (prefix + last).replace("\n", "\r"))
            assertTrue("first终" in wire)
            assertEquals(1, wire.split("event: response.completed").size - 1)
        }
        val unspecified = gem("""{"text":"middle"}""", "FINISH_REASON_UNSPECIFIED")
        assertTrue("firstmiddle终" in forward(true, prefix + unspecified + end))
        for (bad in listOf(end.trimEnd().dropLast(1), unspecified.trimEnd(), gem("""{"text":"x"}""").trimEnd(),
            gem("""{"functionCall":{"name":"clock","args":{}}}""", "STOP").trimEnd())) {
            failed(forward(true, prefix + bad))
        }
        val limited = forward(true, prefix + gem("""{"text":"limit"}""", "MAX_TOKENS"))
        failed(limited)
        assertTrue("output_limit" in limited)
    }

    @Test fun geminiPrivateThinkingAndPingsRefreshOnlyOnUpstreamActivity() {
        var now = 0L
        val out = ByteArrayOutputStream()
        val events = listOf(gem("""{"text":"private","thought":true}"""), ": private\n\n",
            gem("""{"text":"final"}""", "STOP"))
        var step = 0
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (step >= events.size) return -1
                now += 16_000_000_000L
                return Buffer().writeUtf8(events[step++]).read(sink, byteCount)
            }
        }.buffer()
        MobileProviderStream.forward(true, source, out, "gemini", request, ManagedResponsesStream.Delivery({ now }) { true })
        val wire = out.toString("UTF-8")
        assertTrue("final" in wire && "response.completed" in wire)
        assertEquals(1, wire.split("event: response.in_progress").size - 1)
        assertFalse("private" in wire)
    }

    @Test fun longGeminiReasoningEnvelopeDoesNotAbortAtEightMiB() {
        val body = Buffer()
        val thought = gem(buildJsonObject { put("thought", true); put("text", "private".repeat(10_000)) }.toString())
        repeat(124) { body.writeUtf8(thought) }
        assertTrue(body.size > 8L * 1024 * 1024)
        body.writeUtf8(gem("""{"text":"end"}""", "STOP"))
        val out = ByteArrayOutputStream()
        MobileProviderStream.forward(true, body, out, "gemini", request, ManagedResponsesStream.Delivery())
        val wire = out.toString("UTF-8")
        assertTrue("response.completed" in wire)
        assertFalse("private" in wire)
    }

    @Test fun actualTimeoutNeverCompletesAPendingToolAndDoesNotExposeNetworkDetails() {
        fun timeout(prefix: String, out: ByteArrayOutputStream) {
            val bytes = Buffer().writeUtf8(prefix)
            val source = object : Source {
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (bytes.exhausted()) throw java.net.SocketTimeoutException("private URL")
                    return bytes.read(sink, byteCount)
                }
            }.buffer()
            MobileProviderStream.forward(true, source, out, "gemini", request, ManagedResponsesStream.Delivery())
        }
        val before = ByteArrayOutputStream()
        val e = assertThrows(java.net.SocketTimeoutException::class.java) { timeout("", before) }
        assertFalse(e.message.orEmpty().contains("private"))
        assertEquals(0, before.size())
        val after = ByteArrayOutputStream()
        timeout(gem("""{"text":"saved"}""") + gem("""{"functionCall":{"name":"clock","args":{}}}"""), after)
        val wire = after.toString("UTF-8")
        failed(wire)
        assertTrue("upstream_timeout" in wire && "saved" in wire)
    }

    @Test fun geminiNonStreamingFallbackEnforcesTheSameToolAndStopBoundary() {
        fun json(body: String): String {
            val out = ByteArrayOutputStream()
            val payload = Json.parseToJsonElement(body.removePrefix("data: ")).jsonObject
            MobileProviderStream.forwardGeminiJson(payload, out, "gemini", request, ManagedResponsesStream.Delivery())
            return out.toString("UTF-8")
        }
        val tool = """{"functionCall":{"name":"clock","args":{}}}"""
        val success = json(gem(tool, "STOP"))
        assertTrue("response.completed" in success && "function_call" in success)
        for (bad in listOf(gem(tool), gem(tool, "MAX_TOKENS"), gem(tool, "SAFETY"),
            gem("""{"functionCall":{"name":"unknown","args":{}}}""", "STOP"))) failed(json(bad))
    }

    @Test fun anthropicReusesEventBufferAcrossManySmallDeltas() {
        val fragments = 512
        val input = start + block(0, """{"type":"text","text":""}""") +
            (1..fragments).joinToString("") { delta(0, """{"type":"text_delta","text":"x"}""") } +
            end(0) + reason("end_turn") + stop
        val wire = forward(false, input)
        val frames = wire.lineSequence().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }.toList()
        val completed = frames.single { it["type"] == JsonPrimitive("response.completed") }
            .getValue("response").jsonObject
        val text = completed.getValue("output").jsonArray.single().jsonObject
            .getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        assertEquals("x".repeat(fragments), text)
    }

    private fun failed(wire: String) {
        assertEquals(1, wire.split("HTTP/1.1").size - 1)
        assertEquals(1, wire.split("event: response.failed").size - 1)
        assertFalse("response.completed" in wire)
        assertFalse("function_call" in wire)
        assertFalse("private" in wire)
    }

    @Test fun anthropicReusedIdChangesReplayOnlyAfterSuccessfulMessageStop() {
        val replay = ToolReasoningCache().Route("owner", "https://example.invalid", "claude")
        fun stream(body: String): String {
            val out = ByteArrayOutputStream()
            MobileProviderStream.forward(false, Buffer().writeUtf8(body), out, "claude", request,
                ManagedResponsesStream.Delivery(), replay)
            return out.toString("UTF-8")
        }
        val thought = """{"type":"thinking","thinking":"private-note","signature":"private-old"}"""
        val previous = listOf(Json.parseToJsonElement(thought).jsonObject)
        val sibling = """{"type":"tool_use","name":"clock","id":"tool_b","input":{}}"""
        val signed = start + block(0, thought) + end(0) + block(1, firstTool) + end(1) +
            block(2, sibling) + end(2) + reason("tool_use") + stop
        val initial = stream(signed)
        assertTrue("response.completed" in initial && "private-" !in initial)
        assertEquals(previous, replay.restoreAnthropicThinking(listOf("tool_a")))

        val pending = start + block(0, firstTool) + end(0) + reason("tool_use")
        failed(stream(pending))
        failed(stream(pending.replace("mcp__sol_bridge__inspect", "unknown") + stop))
        failed(stream(signed.replace("private-old", "private-new").replace("clock", "unknown")))
        assertEquals(previous, replay.restoreAnthropicThinking(listOf("tool_a")))
        assertEquals(previous, replay.restoreAnthropicThinking(listOf("tool_b")))

        assertTrue("response.completed" in stream(pending + stop))
        assertNull(replay.restoreAnthropicThinking(listOf("tool_a")))
        assertEquals(previous, replay.restoreAnthropicThinking(listOf("tool_b")))
    }

    @Test fun anthropicTruncationErrorsAndInvalidArgumentsNeverReleaseTools() {
        val prefix = start + block(0, firstTool)
        val finish = reason("tool_use") + stop
        for (suffix in listOf(
            "", end(0), end(0) + stop, end(0) + reason("tool_use"), end(0) + finish.dropLast(1),
            args(0, "{") + end(0) + finish, args(0, "[]") + end(0) + finish,
            args(1, "{}") + end(0) + finish, finish, end(0) + reason("end_turn") + stop,
            end(0) + reason("max_tokens") + stop, event("error", ""","error":{"message":"private-error"}"""),
            end(0) + block(1, firstTool) + end(1) + finish,
        )) failed(forward(false, prefix + suffix))
    }

    @Test fun geminiStreamingAndBufferedCallsAcceptExplicitEmptyDefaults() {
        val body = gem("""{"functionCall":{"name":"clock","id":null,"args":{},"partialArgs":[],"willContinue":false}},
            {"functionCall":{"name":"clock","id":"","args":{},"willContinue":false}},
            {"functionCall":{"name":"clock","id":"known:3","args":{},"partialArgs":[]}}""".replace("\n", ""), "STOP")
        val out = ByteArrayOutputStream()
        MobileProviderStream.forwardGeminiJson(Json.parseToJsonElement(body.removePrefix("data: ")).jsonObject,
            out, "gemini", request, ManagedResponsesStream.Delivery())
        for (wire in listOf(out.toString("UTF-8"), forward(true, body))) {
            val done = wire.lineSequence().filter { it.startsWith("data: ") }
                .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
                .single { it["type"] == JsonPrimitive("response.completed") }.getValue("response").jsonObject
            val ids = done.getValue("output").jsonArray.map { it.jsonObject.getValue("call_id").jsonPrimitive.content }
            assertEquals(3, ids.size)
            assertEquals(3, ids.distinct().size)
            assertTrue(ids.take(2).all { it.startsWith("call_") })
            assertEquals("known:3", ids.last())
        }
    }

    @Test fun geminiErrorsTruncationOrSecondInvalidToolRejectEntireBatch() {
        val prefix = gem("""{"functionCall":{"name":"clock","args":{}}}""")
        for (suffix in listOf(
            "", "data: [DONE]\n\n", gem("", "MAX_TOKENS"), gem("", "SAFETY"), gem("", "STOP").dropLast(1),
            "data: {\"error\":{\"message\":\"private-error\"}}\n\n",
            "data: {\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}\n\n",
            gem("""{"functionCall":{"name":"unknown","args":{}}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","args":"private"}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","partialArgs":[],"willContinue":true}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","args":{},"partialArgs":[{}],"willContinue":false}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","args":{},"id":"bad id"}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","args":{},"id":1}}""", "STOP"),
            gem("""{"functionCall":{"name":"clock","args":{},"id":"a"}},{"functionCall":{"name":"clock","args":{},"id":"a"}}""", "STOP"),
            gem("", "STOP", """{"promptTokenCount":2147483647,"candidatesTokenCount":2}"""),
            gem("", "STOP").replace("private-id", "other"),
        )) failed(forward(true, prefix + suffix))
    }

    @Test fun upstreamErrorBeforeTextIsSanitizedWithoutCommittingHttpHeaders() {
        for (gemini in listOf(true, false)) {
            val out = ByteArrayOutputStream()
            val source = Buffer().writeUtf8("data: {\"error\":{\"message\":\"private-error\"}}\n\n")
            try {
                MobileProviderStream.forward(gemini, source, out, "alias", request, ManagedResponsesStream.Delivery())
                fail("Expected upstream error")
            } catch (e: IOException) {
                assertFalse("private" in e.message.orEmpty())
                assertNull(e.cause)
                assertEquals(0, out.size())
            }
        }
    }

    @Test fun anthropicZeroArgToolOmittingInitialInputFieldCompletesCleanly() {
        val body = start +
            block(0, """{"type":"tool_use","name":"clock","id":"tool_zero"}""") +
            end(0) +
            reason("tool_use") +
            stop
        val wire = forward(false, body)
        assertTrue("response.completed" in wire)
        assertTrue("\"call_id\":\"tool_zero\"" in wire)
        assertTrue("\"arguments\":\"{}\"" in wire)
    }
}
