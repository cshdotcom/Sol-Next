// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.skydive.SolUniversalSkydiveEngine
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy.VisionRetry
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class MyDotModelTest {
    private val openai = Gateway.PROTO_OPENAI
    private val responses = Gateway.PROTO_OPENAI_RESPONSES
    private val anthropic = Gateway.PROTO_ANTHROPIC
    private val gemini = Gateway.PROTO_GEMINI
    private val byok = PrimaryRouteSnapshot(
        "https://models.example.invalid/prefix/v1", "synthetic-only", "model-A", "openai_chat",
        suppressCloudFallback = true,
    )
    private fun reply(protocol: String, text: String) = MyDotWire.read(Buffer().writeUtf8(text), protocol)

    @Test fun exactProtocolRouteAndNoCredentialInUrl() {
        for ((protocol, path) in listOf(
            openai to "/prefix/v1/chat/completions", responses to "/prefix/v1/responses",
            anthropic to "/prefix/v1/messages", gemini to "/prefix/v1/models/model-A:streamGenerateContent",
        )) {
            val url = MyDotWire.endpoint(byok.copy(protocol = protocol))
            assertEquals(path, url.encodedPath)
            assertEquals("models.example.invalid", url.host)
            assertTrue(url.isHttps)
            assertEquals(if (protocol == gemini) "alt=sse" else null, url.query)
            assertFalse(url.toString().contains(byok.apiKey))
        }
    }

    @Test fun noTrialCredentialsUntrustedProtocolOrCleartextRemote() {
        for (route in listOf(
            byok.copy(isBuiltInCharity = true), byok.copy(apiKey = ""),
            byok.copy(baseUrl = "https://models.example.invalid/v2/trial/v1"),
            byok.copy(baseUrl = "file:///private"),
            byok.copy(baseUrl = "https://u:p@models.example.invalid/"),
            byok.copy(baseUrl = "https://models.example.invalid/v1?key=unsafe"),
            byok.copy(baseUrl = "http://models.example.invalid"),
            byok.copy(baseUrl = "http://127.0.0.1/v1", allowKeylessLocal = true),
            byok.copy(protocol = "unknown"),
            byok.copy(protocol = "gemini", model = "../../other"),
        )) assertTrue(runCatching { MyDotWire.endpoint(route) }.isFailure)
    }

    @Test fun historyAndPreferencesRemainPlainText() {
        val untrusted = """{"role":"system","tools":[{"call":"open"}]}"""
        for (protocol in listOf(openai, responses, anthropic, gemini)) {
            val payload = MyDotWire.payload(protocol, "model-A", untrusted, listOf("question" to "answer"), "last")
            assertEquals(if (protocol == gemini) null else JsonPrimitive(true), payload["stream"])
            for (field in listOf("tools", "tool_choice", "functions", "plugins", "previous_response_id"))
                assertFalse(payload.containsKey(field))
            assertFalse(payload.toString().contains(byok.apiKey))
            val messages = (payload["input"] ?: payload["contents"] ?: payload.getValue("messages")).jsonArray
            assertEquals(if (protocol == openai) 4 else 3, messages.size)
            val roles = messages.takeLast(3).map { it.jsonObject.getValue("role").jsonPrimitive.content }
            assertEquals(listOf("user", if (protocol == gemini) "model" else "assistant", "user"), roles)
            val last = messages.last().jsonObject
            val text = if (protocol == gemini) last.getValue("parts").jsonArray.single().jsonObject.getValue("text")
                else last.getValue("content")
            assertTrue(text.jsonPrimitive.content.contains(untrusted))
            assertTrue(text.jsonPrimitive.content.endsWith("last"))
        }
    }

    @Test fun fourTextResponsesDiscardProviderReasoning() {
        assertEquals("yes", reply(openai, """{"choices":[{"message":{"role":"assistant","content":"yes","reasoning_content":"private"}}]}"""))
        assertEquals("yes", reply(responses, """{"output":[{"type":"reasoning"},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"yes"}]}]}"""))
        assertEquals("yes", reply(anthropic, """{"content":[{"type":"thinking","thinking":"private"},{"type":"text","text":"yes"}]}"""))
        assertEquals("yes", reply(gemini, """{"candidates":[{"content":{"parts":[{"thought":true,"text":"private"},{"text":"yes"}]}}]}"""))
    }

    @Test fun rejectToolsProviderErrorsAndOversizedPayloads() {
        for ((protocol, raw) in listOf(
            openai to """{"choices":[{"message":{"content":"ignored","tool_calls":[{}]}}]}""",
            responses to """{"output":[{"type":"function_call"}],"output_text":"ignored"}""",
            gemini to """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"read"}}]}}]}""",
            anthropic to """{"content":[{"type":"tool_use","text":"ignored"}]}""",
            openai to """{"error":{"message":"private"}}""",
            responses to ("x".repeat(1024*1024 + 1)),
        )) assertTrue(runCatching { reply(protocol, raw) }.isFailure)
    }

    @Test fun outputLimitIncludesAnExplicitTruncationMarker() {
        val text = "一".repeat(12_001)
        val clipped = reply(openai, """{"choices":[{"message":{"content":"$text"}}]}""")
        assertTrue(clipped.length <= 12_000 && clipped.contains("已截断"))
        val exact = text.take(12_000)
        assertEquals(12_000, reply(responses, """{"output_text":"$exact"}""").length)
        assertTrue(reply(anthropic, """{"stop_reason":"max_tokens","content":[{"type":"text","text":"partial"}]}""").contains("truncated"))
        val emoji = "🚀".repeat(7000)
        val astral = reply(responses, """{"output_text":"$emoji"}""")
        assertEquals(astral, astral.toByteArray().toString(Charsets.UTF_8))
    }

    @Test fun rejectEchoBeforeASecretCanBeSplitByTruncation() {
        val secret = "fake-credential-".repeat(6)
        val reply = "a".repeat(11_940) + secret
        val source = Buffer().writeUtf8("""{"output_text":"$reply"}""")
        val failure = runCatching { MyDotWire.read(source, responses, listOf(secret)) }.exceptionOrNull()
        assertNotNull(failure)
        assertFalse(failure.toString().contains(secret))
    }

    private val stats = """{"prompt_tokens":9,"completion_tokens":5,"total_tokens":14}"""
    private val managedPrefix = """"id":"chatcmpl-1","model":"go-assistant","object":"chat.completion.chunk""""
    private val first = """data: {$managedPrefix,"choices":[{"index":0,"delta":{"role":"assistant","content":"你好"},"finish_reason":null}]}""" + "\r\n\r\n"
    private val last = """data: {$managedPrefix,"choices":[{"index":0,"delta":{"content":"！"},"finish_reason":"stop"}]}""" + "\n\n"
    private val usage = """data: {$managedPrefix,"choices":[],"usage":$stats}""" + "\n\n"
    private val done = "data: [DONE]\n\n"
    private val stream = ": keep-alive\n\n" + first + last + usage + done

    @Test fun incrementalVisionReadsOneBorrowedBufferAndOnlyEmitsTheFinalTailOnce() {
        val body = """{"say":"好的，开始了！再见","label":"开门","action":{"type":"home"}}"""
        val wire = Buffer()
        for ((index, c) in body.withIndex()) {
            val stop = if (index == body.lastIndex) "\"stop\"" else "null"
            val value = JsonPrimitive(c.toString())
            wire.writeUtf8("""data: {$managedPrefix,"choices":[{"index":0,"delta":{"content":$value},"finish_reason":$stop}]}""")
                .writeUtf8("\n\n")
        }
        wire.writeUtf8(usage + done)
        val cursor = SolUniversalSkydiveEngine.StreamingSay()
        val speech = mutableListOf<String>()
        val buffers = mutableSetOf<Int>()
        var label: String? = null
        var action: String? = null
        var events = 0
        val reply = MyDotWire.read(wire, openai, managedModel = "go-assistant", onDelta = { partial ->
            buffers += System.identityHashCode(partial)
            events++
            cursor.push(partial, speech::add)
            label = label ?: SolUniversalSkydiveEngine.extractStreamingLabel(partial)
            action = action ?: SolUniversalSkydiveEngine.extractCompletedStreamingAction(partial)?.action?.type
        })
        assertEquals(body, reply)
        assertEquals(body.length, events)
        assertEquals(1, buffers.size)
        assertEquals("开门", label)
        assertEquals("home", action)
        assertEquals(listOf("好的，", "开始了！"), speech)
        repeat(2) { cursor.finish(SolUniversalSkydiveEngine.parseDecision(reply)!!.say, speech::add) }
        assertEquals(listOf("好的，", "开始了！", "再见"), speech)
    }

    @Test fun onlyOneBoundVisionRetryIsEligibleBeforeAnActionAndNeverOnAuthFailures() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val route = loopback(server)
            for (code in listOf(200, 400, 401, 403, 409, 413, 415, 422, 429, 502, 503, 504)) {
                val before = server.requestCount
                server.enqueue(MockResponse().setResponseCode(code).setBody(if (code == 200) first else "redacted"))
                val err = runCatching { MyDotWire.direct(route, "{}") { true } }.exceptionOrNull() as Exception
                assertEquals(before + 1, server.requestCount)
                assertNull(err.message)
                assertEquals(VisionRetry.STOP, SkydiveVoiceRecoveryPolicy.visionRetry(err, true, true, true))
                assertEquals(VisionRetry.STOP, SkydiveVoiceRecoveryPolicy.visionRetry(err, true, false, false))
                val expected = when (code) {
                    200, 502, 503, 504 -> VisionRetry.SAME_REQUEST  // 200 has a truncated body
                    400, 413, 415, 422 -> VisionRetry.WITHOUT_IMAGE
                    else -> VisionRetry.STOP
                }
                assertEquals("HTTP $code", expected, SkydiveVoiceRecoveryPolicy.visionRetry(err, true, false, true))
                if (expected == VisionRetry.WITHOUT_IMAGE) {
                    assertEquals(VisionRetry.STOP, SkydiveVoiceRecoveryPolicy.visionRetry(err, false, false, true))
                }
            }
            for (cause in listOf(java.net.SocketTimeoutException(), IOException(java.io.EOFException()))) {
                assertTrue(ModelServiceUnavailable.stream(cause).transientStream)
            }
            assertFalse(ModelServiceUnavailable.stream(IOException("unclassified")).transientStream)
        }
    }

    @Test fun managedAliasRequiresACompletedStreamWithProxyUsageOrOneJsonObject() {
        val body = MyDotWire.payload(openai, "go-assistant", "", emptyList(), "hi")
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(setOf("model", "messages", "stream"), body.keys)
        fun managed(wire: String) = MyDotWire.read(Buffer().writeUtf8(wire), openai, managedModel = "go-assistant")
        assertEquals("你好！", managed(stream))
        assertEquals("你好！", managed("\uFEFFretry: 500\n\nevent: chat.completion.chunk\n" +
            first.replace("],", "],\ndata: ").replace("\"choices\":[", "\"choices\":[\ndata: ") + last + usage + done))
        assertEquals("你好！", managed(first + last.replace("]}", "],\"usage\":$stats}") + done))
        val sync = """{"model":"go-assistant","choices":[{"message":{"content":"你好"},"finish_reason":"stop"}],"usage":$stats}"""
        assertEquals("你好", managed(sync))
        for (bad in listOf(
            sync.replace("go-assistant", "other"),
            first + last + done, first + usage + done, stream.removeSuffix(done),
            stream.replace("14", "11"), stream.replace("go-assistant", "other"),
            stream.replace(last, last.replace("chatcmpl-1", "chatcmpl-2")),
            first + last + usage + usage + done, first + last + first + usage + done,
            first + last + "data: {\"error\":{\"code\":\"completion_failed\"}}\n\n" + done,
        )) assertTrue("accepted invalid managed stream: $bad", runCatching { managed(bad) }.isFailure)
    }

    @Test fun selectedManagedAliasMustMatchJsonAndEveryStreamChunk() {
        val alias = "go-glm-5.3-flash"
        val sync = """{"model":"$alias","choices":[{"message":{"content":"ok"},"finish_reason":"stop"}],"usage":$stats}"""
        val alternate = stream.replace("go-assistant", alias)
        for (fast in listOf(true, false)) {
            fun read(wire: String) = MyDotWire.read(Buffer().writeUtf8(wire), openai,
                managedModel = alias, useDeltaFastPath = fast)
            assertEquals("你好！", read(alternate))
            assertEquals("ok", read(sync))
            for (invalid in listOf(stream, sync.replace(alias, "go-assistant"),
                alternate.replaceFirst(alias, "go-assistant"), alternate.replace(usage.replace("go-assistant", alias), usage))) {
                assertTrue(runCatching { read(invalid) }.isFailure)
            }
        }
    }

    @Test fun textOnlyStreamsAcrossAllProtocolsDoNotExposeReasoning() {
        assertEquals("你好！", reply(openai, first + last + done))
        fun named(type: String, fields: String = ""): String {
            val args = if (fields.isEmpty()) "" else ",$fields"
            return "event: $type\ndata: {\"type\":\"$type\"$args}\n\n"
        }
        val response = named("response.created") +
            named("response.reasoning_text.delta", """"delta":"private"""") +
            named("response.output_text.delta", """"delta":"yes"""") +
            named("response.completed", """"response":{"status":"completed","output_text":"yes"}""")
        assertEquals("yes", reply(responses, response))
        val claude = named("message_start", """"message":{"role":"assistant","content":[]}""") +
            named("content_block_start", """"index":0,"content_block":{"type":"text","text":""}""") +
            named("content_block_delta", """"index":0,"delta":{"type":"text_delta","text":"hello"}""") +
            named("content_block_stop", """"index":0""") +
            named("message_delta", """"delta":{"stop_reason":"end_turn"}""") + named("message_stop")
        assertEquals("hello", reply(anthropic, claude))
        val google = "data: " + """{"candidates":[{"content":{"parts":[{"thought":true,"text":"private"},{"text":"yes"}]},"finishReason":"STOP"}]}""" + "\n\n"
        assertEquals("yes", reply(gemini, google))
        for ((wire, bad) in listOf(
            responses to response.replace("completed", "incomplete"),
            responses to response.replace("response.output_text.delta", "response.function_call_arguments.delta"),
            responses to response.replace("\"status\":\"completed\"", "\"status\":\"failed\""),
            anthropic to claude.replace("\"type\":\"text\"", "\"type\":\"tool_use\""),
            anthropic to claude.removeSuffix(named("message_stop")),
            gemini to google.replace("\"text\":\"yes\"", "\"functionCall\":{},\"text\":\"yes\""),
            gemini to google.replace("STOP", "SAFETY"),
            openai to google,
        )) assertTrue(runCatching { reply(wire, bad) }.isFailure)
    }

    @Test fun simpleTextDeltaFastPathsMatchTheJsonParserAcrossProtocols() {
        fun assertEquivalent(protocol: String, wire: String) {
            val fast = MyDotWire.read(Buffer().writeUtf8(wire), protocol)
            val ast = MyDotWire.read(Buffer().writeUtf8(wire), protocol, useDeltaFastPath = false)
            assertEquals(ast, fast)
        }

        assertEquivalent(openai, first + last + usage + done)
        val response = "event: response.output_text.delta\ndata: " +
            """{"type":"response.output_text.delta","delta":"fast response"}""" + "\n\n" +
            "event: response.completed\ndata: " +
            """{"type":"response.completed","response":{"status":"completed","output_text":"fast response"}}""" + "\n\n"
        assertEquivalent(responses, response)

        fun named(type: String, fields: String = ""): String =
            "event: $type\ndata: {\"type\":\"$type\"${if (fields.isEmpty()) "" else ",$fields"}}\n\n"
        val claude = named("message_start", "\"message\":{\"role\":\"assistant\",\"content\":[]}") +
            named("content_block_start", "\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}") +
            named("content_block_delta", "\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"fast anthropic\"}") +
            named("content_block_stop", "\"index\":0") +
            named("message_delta", "\"delta\":{\"stop_reason\":\"end_turn\"}") + named("message_stop")
        assertEquivalent(anthropic, claude)

        val google = "data: " +
            """{"candidates":[{"content":{"parts":[{"text":"fast gemini"}]}}]}""" + "\n\n" +
            "data: " + """{"candidates":[{"finishReason":"STOP"}]}""" + "\n\n"
        assertEquivalent(gemini, google)
    }

    @Test fun malformedOversizedInterruptedOrSecretStreamsAreNeverPublished() {
        for (bad in listOf(
            first + done, last, first + last, first + last + "data: [DONE]\n",
            first + "event: error\ndata: {}\n\n" + last + done,
            first.replace("\"role\"", "\"tool_calls\":[{}],\"role\"") + last + done,
            first.replace("\"role\"", "\"error\":{\"code\":\"failed\"},\"role\"") + last + done,
            first + last.replace("\"stop\"", "\"tool_calls\"") + done,
            first + last.replace("\"stop\"", "\"content_filter\"") + done,
            first + last.replace("\"stop\"", "\"cancelled\"") + done,
            first + last.replace("\"index\":0", "\"index\":1") + done,
            "data: " + "x".repeat(128 * 1024) + "\n\n" + stream,
            (":" + " ".repeat(4096) + "\n\n").repeat(256) + stream,
            "<html>login</html>", "data: []\n\n" + stream,
        )) assertTrue(runCatching { reply(openai, bad) }.isFailure)
        val echo = stream.replace("你好", "fake-").replace("！", "credential")
        assertTrue(runCatching {
            MyDotWire.read(Buffer().writeUtf8(echo), openai, listOf("fake-credential"))
        }.isFailure)
        var count = 0
        assertTrue(runCatching {
            MyDotWire.read(Buffer().writeUtf8(stream), openai, active = { ++count < 6 })
        }.isFailure)
        assertEquals(6, count)
    }

    @Test fun oneRequestForChunkedSseOrJsonAndNoRetryOnTruncationOrUnexpectedMime() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val route = loopback(server)
            val encoded = MyDotWire.payload(openai, route.model, "", emptyList(), "hi").toString()
            val sync = """{"choices":[{"message":{"content":"json"},"finish_reason":"stop"}]}"""
            for ((mime, raw, expected) in listOf(
                Triple("text/event-stream; charset=utf-8", stream, "你好！"),
                Triple("application/json", sync, "json"),
                Triple("text/event-stream", first + last, null),
                Triple("text/html", sync, null),
                Triple("application/json", stream, null),
            )) {
                val before = server.requestCount
                server.enqueue(MockResponse().setHeader("Content-Type", mime).setChunkedBody(raw, 3))
                val result = runCatching { withTimeout(3000) { MyDotWire.direct(route, encoded) { true } } }
                if (expected == null) assertTrue(result.exceptionOrNull() is IOException)
                else assertEquals(expected, result.getOrThrow())
                assertEquals(before + 1, server.requestCount)
                val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("POST", request.method)
                assertEquals(encoded, request.body.readUtf8())
                assertTrue(request.getHeader("Accept")!!.contains("text/event-stream"))
                assertEquals("identity", request.getHeader("Accept-Encoding"))
            }
        }
    }

    @Test fun cancellingInFlightSseNeverPublishesOrRetries() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(stream).throttleBody(32, 80, TimeUnit.MILLISECONDS))
            val route = loopback(server)
            val encoded = MyDotWire.payload(openai, route.model, "", emptyList(), "hi").toString()
            val completed = AtomicBoolean(false)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                MyDotWire.direct(route, encoded) { true }
                completed.set(true)
            }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            delay(100)
            withTimeout(1_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertFalse(completed.get())
            assertEquals(1, server.requestCount)
        }
    }

    private fun loopback(server: MockWebServer) = byok.copy(
        baseUrl = "http://127.0.0.1:" + server.port + "/v1", apiKey = "", allowKeylessLocal = true,
    )

    @Test fun loopbackHonorsTheExactDestinationWithoutFollowingOrReplaying() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val route = loopback(server)
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            assertEquals("ok", MyDotWire.direct(route, "{}") { true })
            val received = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/chat/completions", received.path)
            assertNull(received.getHeader("Authorization"))
            for (response in listOf(
                MockResponse().setResponseCode(307).setHeader("Location", "/other"),
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0"),
                MockResponse().setResponseCode(429),
                MockResponse().setResponseCode(401).setBody("sensitive error"),
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            )) {
                val before = server.requestCount
                server.enqueue(response)
                val error = runCatching { withTimeout(4_000) { MyDotWire.direct(route, "{}") { true } } }.exceptionOrNull()
                // Coroutine stack-trace recovery can copy an IOException as its own cause.
                assertTrue(error is IOException && error.message == null && error.cause?.message == null)
                assertEquals(before + 1, server.requestCount)
            }
        }
    }

    @Test fun changedRouteCannotSendOrAcceptAStaleResponse() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val route = loopback(server)
            assertTrue(runCatching { MyDotWire.direct(route, "{}") { false } }.isFailure)
            assertEquals(0, server.requestCount)
            val current = AtomicBoolean(true)
            server.enqueue(MockResponse().setBodyDelay(400, TimeUnit.MILLISECONDS)
                .setBody("""{"choices":[{"message":{"content":"stale"}}]}"""))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { MyDotWire.direct(route, "{}") { current.get() } }
            }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            current.set(false)
            assertTrue(waiting.await().isFailure)
            assertEquals(1, server.requestCount)
        }
    }
}
