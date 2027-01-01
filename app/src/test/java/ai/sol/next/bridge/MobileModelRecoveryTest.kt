// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class MobileModelRecoveryTest {
    private val json = "application/json".toMediaType()
    private val refused = """{"error":{"code":"not_sent","submitted":false}}"""
    private val prompt = """{"model":"local","stream":true,"messages":[{"role":"user","content":"Hello"}],"tools":[{"type":"function","function":{"name":"read"}}]}"""
    private val request = Request.Builder().url("http://127.0.0.1:3425/v1/chat/completions")
        .post(SolEmbeddedAgentRuntime.modelRequestBody(prompt, oneShot = true)).build()
    private val command = """{"id":"call_1","type":"function","function":{"name":"exec_command","arguments":"{\"cmd\":\"pwd\"}"}}"""
    private val receipt = """{"role":"tool","tool_call_id":"call_1","name":"exec_command","content":"exit 0"}"""
    private val exchange = """{"role":"assistant","content":null,"reasoning_content":"","tool_calls":[$command]},$receipt"""
    private val continuation = """{"model":"deepseek-chat","stream":true,"stream_options":{"include_usage":true},
        "tools":[{"type":"function","function":{"name":"exec_command","parameters":{"type":"object"}}}],
        "tool_choice":"auto","parallel_tool_calls":true,
        "messages":[{"role":"user","content":"check"},$exchange]}"""
    private fun followup(payload: String = continuation) = request.newBuilder()
        .post(SolEmbeddedAgentRuntime.modelRequestBody(payload, oneShot = true)).build()
    private val events = mutableListOf<String>()
    private fun record(type: String, code: Int, retries: Int) { events += "$type:$code:$retries" }
    private fun reply(
        req: Request, status: Int, body: String = refused, after: String? = null, type: String = "application/json",
    ) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("redacted")
        .apply { if (after != null) header("Retry-After", after) }
        .body(body.toResponseBody(type.toMediaType())).build()

    @Test fun explicitRejectionRetriesSamePayloadAndKeepsSuccessBytesIntact() {
        var calls = 0
        var paused = 0L
        val stream = "data: one\n\ndata: [DONE]\n\n"
        MobileModelRecovery.sendWithDelay(request, { true }, ::record, { paused += it }) { req ->
            assertSame(request, req)
            if (++calls == 1) reply(req, 503, after = "1")
            else reply(req, 200, stream, type = "text/event-stream")
        }.use { assertEquals(stream, it.body!!.string()) }
        assertEquals(2, calls)
        assertEquals(1000L, paused)
        assertEquals(listOf("model_http:503:0", "retry:503:1", "recovered:200:1"), events)
    }

    @Test fun slowErrorUsesOneDeadlineAcrossRecoveryAndRoutingWithoutReplaying() {
        val post = request.newBuilder().url("https://relay.invalid/v1/responses")
            .post("""{"input":"hello"}""".toRequestBody(json)).build()
        for (status in listOf(429, 502, 503, 504, 524)) {
            for (req in listOf(post, request, followup())) {
                val deadline = Timeout()
                var calls = 0
                var reads = 0
                var closed = false
                val stalled = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reads++
                        assertTrue(deadline.hasDeadline())
                        assertTrue(deadline.deadlineNanoTime() - System.nanoTime() <= 2_000_000_000L)
                        throw InterruptedIOException("stalled error body")
                    }
                    override fun timeout() = deadline
                    override fun close() { closed = true }
                }
                MobileModelRecovery.sendWithDelay(req, { true }, ::record, { fail("unexpected retry") }) {
                    calls++
                    reply(it, status).newBuilder().body(stalled.buffer().asResponseBody(json, 128L)).build()
                }.use {
                    assertEquals(status, it.code)
                    assertEquals(ResponsesRelayPolicy.Decision.KEEP, ResponsesRelayPolicy.classify(it))
                    assertNull(ResponsesRelayPolicy.refusal(it))
                    assertFalse(closed)
                    assertFalse(deadline.hasDeadline())
                }
                assertTrue(closed)
                assertEquals(1, calls)
                assertEquals(if (status == 524) 0 else 1, reads)
            }
        }
    }

    @Test fun onlyTwoRetriesAndCallerOwnsFinalRejection() {
        for (code in listOf(429, 502, 503, 504)) {
            var calls = 0
            MobileModelRecovery.sendWithDelay(request, { true }, ::record, {}) {
                calls++
                reply(it, code, after = "0")
            }.use {
                assertEquals(code, it.code)
                assertEquals(refused, it.body!!.string())
            }
            assertEquals(3, calls)
        }
    }

    private fun noRetry(req: Request, response: Response) {
        var calls = 0
        MobileModelRecovery.sendWithDelay(req, { true }, ::record, { fail("unexpected retry") }) {
            calls++
            response
        }.use { assertSame(response, it) }
        assertEquals(1, calls)
    }

    @Test fun ambiguousPromptRejectionsNeverRetryOrMoveToAnotherProfile() {
        for (status in listOf(429, 502, 503, 504)) {
            val valid = if (status == 429) refused.replace("not_sent", "rate_limit_exceeded") else refused
            fun keep(text: String = valid, response: Response = reply(request, status, text)) {
                var calls = 0
                val result = MobileModelRecovery.sendWithDelay(request, { true }, ::record, { fail("retry") }) {
                    calls++
                    response
                }
                CcSwitchChatFailover.checkRejection(result, true).use {
                    assertEquals(status, it.code)
                    assertEquals(text, it.body!!.string())
                }
                assertEquals(1, calls)
            }
            for (raw in listOf(
                "", "{}", """{"error":{"accepted":false}}""", """{"error":{"code":"not_sent"}}""",
                """{"error":{"code":"overloaded_error","metadata":{"charged":true}}}""",
                """{"error":{"code":"invalid_api_key","submitted":false}}""",
                valid.replace("false", """false,"retryable":"false""""),
                valid.replace("false", """false,"metadata":{"charged":true}"""),
                valid.replace("false", """true,"submitted":false"""),
                valid.replace("false", """false,"accepted":true"""),
                valid.replace("false", """false,"charged":true"""),
                valid.replace("false", """false,"type":"authentication_error""""),
                valid.replace("false", """false,"message":"already processed""""),
                """{"usage":{},""" + valid.drop(1),
            )) keep(raw)
            for ((key, value) in listOf("X-Submitted" to "true", "X-Request-ID" to "known",
                "X-Charged" to "true", "Content-Length" to "999", "Content-Type" to "text/event-stream",
                "Transfer-Encoding" to "chunked", "Content-Encoding" to "gzip")) {
                keep(response = reply(request, status, valid).newBuilder().header(key, value).build())
            }
            keep(response = reply(request, status, valid).newBuilder()
                .addHeader("X-Should-Retry", "false").addHeader("X-Should-Retry", "true").build())
        }
    }

    @Test fun rateLimitRequiresIndependentProofAndStopsAtConflictingSecondAttempt() {
        val limit = """{"error":{"code":"rate_limit_exceeded","type":"rate_limit_exceeded","submitted":false}}"""
        val conflict = limit.replace("false", """false,"usage":{}""")
        var calls = 0
        val response = MobileModelRecovery.sendWithDelay(request, { true }, ::record, {}) {
            reply(it, 429, if (++calls == 1) limit else conflict)
        }
        CcSwitchChatFailover.checkRejection(response, true).use { assertEquals(conflict, it.body!!.string()) }
        assertEquals(2, calls)
    }

    @Test fun completedLocalCallsPermitOnlyTheSameInferencePostAfterProvenNonDispatch() {
        val payload = continuation.replace(exchange, "$exchange," + exchange.replace("call_1", "call_2"))
        val post = followup(payload)
        for ((status, error) in listOf(
            502 to refused,
            503 to """{"sent":false,"error":{"code":"rejected_before_dispatch","type":"server_error"}}""",
            504 to """{"code":"upstream_not_connected","dispatched":false,"charged":false}""",
        )) {
            events.clear()
            var calls = 0
            MobileModelRecovery.sendWithDelay(post, { true }, ::record, {}) { attempt ->
                assertSame(post, attempt)
                val bytes = Buffer()
                attempt.body!!.writeTo(bytes)
                assertEquals(payload, bytes.readUtf8())
                if (++calls == 1) reply(attempt, status, error)
                else reply(attempt, 200, "data: [DONE]\n\n", type = "text/event-stream")
            }.use { assertEquals("data: [DONE]\n\n", it.body!!.string()) }
            assertEquals(2, calls)
            assertEquals(listOf("model_http:$status:0", "retry:$status:1", "recovered:200:1"), events)
        }
    }

    @Test fun continuationRequiresTwoIndependentSignalsWithoutConflictingEvidence() {
        val post = followup()
        for (status in listOf(403, 429, 500, 501)) noRetry(post, reply(post, status))
        for (body in listOf(
            "", "Bad Gateway", refused.dropLast(1), """{"error":{"code":"not_sent"}}""",
            """{"error":{"type":"not_sent","sent":false}}""",
            """{"error":{"code":"not_sent","accepted":false}}""",
            """{"error":{"code":"not_sent","sent":"false"}}""",
            """{"error":{"code":"rate_limit_error","submitted":false}}""",
            """{"error":{"code":"overloaded_error","submitted":false}}""",
            """{"error":{"code":"not_sent","sent":true,"sent":false}}""",
            """{"code":"not_sent","submitted":false,"error":{"code":"rejected_before_dispatch"}}""",
        )) noRetry(post, reply(post, 503, body))
        for (conflict in listOf(
            """"accepted":true""", """"sent":true""", """"charged":true""", """"charge":0""",
            """"billing":{}""", """"usage":{}""", """"id":"started"""", """"request_id":"known"""",
            """"partial":true""", """"output":[]""", """"retryable":false""", """"metadata":{"cost":1}""",
            """"message":"already submitted"""", """"type":"rate_limit_error"""",
        )) {
            noRetry(post, reply(post, 503, "{$conflict," + refused.drop(1)))
            noRetry(post, reply(post, 503, refused.dropLast(2) + ",$conflict}}"))
        }
        for (type in listOf("text/event-stream", "text/plain")) noRetry(post, reply(post, 503, type = type))
        for ((key, value) in listOf("X-Should-Retry" to "false", "X-Request-Id" to "started",
            "Content-Length" to "999", "Transfer-Encoding" to "chunked", "Retry-After" to "30")) {
            noRetry(post, reply(post, 503).newBuilder().header(key, value).build())
        }
    }

    @Test fun continuationNeedsSequentialDeclaredLocalCallsAndExactResults() {
        val second = command.replace("call_1", "call_2")
        val secondResult = receipt.replace("call_1", "call_2")
        val parallel = exchange.replace(command, "$command,$second") + ",$secondResult"
        for (history in listOf(
            receipt, exchange.removeSuffix(",$receipt"), "$exchange,$receipt", "$exchange,$exchange", parallel,
            exchange.replace(receipt, secondResult), exchange.replace(receipt, receipt.replace("exec_command", "other")),
            exchange.replace("exit 0", ""), exchange.replace("call_1", "bad id"),
            exchange.replace("exec_command", "undeclared"), exchange.replace("function", "web_search"),
            exchange.replace("""\"pwd\"}""", """\"pwd\""""),
            exchange.replace(receipt, """{"role":"user","content":"again"},$receipt"""),
            """$exchange,{"role":"assistant","content":"done"}""",
        )) {
            val post = followup(continuation.replace(exchange, history))
            noRetry(post, reply(post, 503))
        }
        for (payload in listOf(
            continuation.replace(""""user"""", """"system""""),
            continuation.replace(""""tools":[""", """"tools":[{"type":"web_search"},"""),
            continuation.replace(""""tool_choice":"auto"""", """"tool_choice":"required""""),
            continuation.replace(""""stream":true""", """"store":true"""),
            continuation.replace(""""stream":true""", """"previous_response_id":"old""""),
            continuation.replace(""""stream":true""", """"mcp_servers":[]"""),
            continuation.replace(""""stream":true""", """"n":2"""),
        )) {
            val post = followup(payload)
            noRetry(post, reply(post, 503))
        }
        for (path in listOf("messages", "responses", "chat/completions?mode=hosted")) {
            val post = followup().newBuilder().url("https://relay.invalid/v1/$path").build()
            noRetry(post, reply(post, 503))
        }
    }

    @Test fun continuationStopsOnCancellationLossOrUnclearSecondAttempt() {
        val post = followup()
        var current = true
        var calls = 0
        try {
            MobileModelRecovery.sendWithDelay(post, { current }, ::record, { current = false }) {
                calls++
                reply(it, 503)
            }
            fail("cancelled")
        } catch (_: InterruptedIOException) {}
        assertEquals(1, calls)
        assertFalse(events.any { it.startsWith("retry:") })
        val lost = IOException("lost POST")
        calls = 0
        try {
            MobileModelRecovery.sendWithDelay(post, { true }, ::record, {}) {
                calls++
                throw lost
            }
            fail("lost POST")
        } catch (error: IOException) { assertSame(lost, error) }
        assertEquals(1, calls)
        calls = 0
        MobileModelRecovery.sendWithDelay(post, { true }, ::record, {}) {
            if (++calls == 1) reply(it, 502) else reply(it, 503, """{"error":{"code":"not_sent"}}""")
        }.use { assertEquals(503, it.code) }
        assertEquals(2, calls)
        calls = 0
        MobileModelRecovery.sendWithDelay(post, { true }, ::record, {}) {
            calls++
            reply(it, 502)
        }.use { assertEquals(refused, it.body!!.string()) }
        assertEquals(3, calls)
    }

    @Test fun neverReplaysAStreamAnAmbiguousGatewayOrACharge() {
        for (code in listOf(200, 202, 400, 401, 402, 403, 404, 422, 500)) noRetry(request, reply(request, code))
        for (text in listOf(
            "", "Bad Gateway", "data: [DONE]", """{"error":{"code":"upstream_error"}}""",
            """{"usage":{},"error":{"code":"not_sent"}}""",
            """{"id":"already-started","error":{"submitted":false}}""",
            """{"error":{"type":"rate_limit_error","code":"insufficient_quota"}}""",
            """{"error":{"type":"rate_limit_error","charged":true}}""",
            """{"accepted":true,"error":{"submitted":false}}""",
            """{"retryable":false,"error":{"code":"not_sent"}}""",
        )) noRetry(request, reply(request, 502, text))
        noRetry(request, reply(request, 503, type = "text/event-stream"))
        for (after in listOf("-1", "unknown", "12", "Wed, 21 Oct 2037 07:28:00 GMT"))
            noRetry(request, reply(request, 429, after = after))
    }

    @Test fun skipsOtherRoutesToolProgressHostedToolsAndUnrepeatableBodies() {
        for (url in listOf("https://models.invalid/payment", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions")) {
            val req = request.newBuilder().url(url).build()
            noRetry(req, reply(req, 503))
        }
        for (payload in listOf(
            prompt.replace("\"function\"", "\"web_search\""),
            prompt.replace("\"user\"", "\"tool\""),
            prompt.replace("\"stream\":true", "\"previous_response_id\":\"old\""),
            prompt.replace("\"stream\":true", "\"store\":true"),
            """{"input":[{"type":"function_call_output","output":"ok"}]}""",
        )) {
            val req = request.newBuilder().post(payload.toRequestBody(json)).build()
            noRetry(req, reply(req, 503))
        }
        val once = object : RequestBody() {
            override fun contentType() = json
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = fail("body consumed twice")
        }
        val req = request.newBuilder().post(once).build()
        noRetry(req, reply(req, 503))
    }

    @Test fun cancellationStopsBeforeTransportAndDuringCooldown() {
        for (start in listOf(false, true)) {
            var current = start
            var calls = 0
            try {
                MobileModelRecovery.sendWithDelay(request, { current }, ::record, { current = false }) {
                    calls++
                    reply(it, 503)
                }
                fail("cancelled")
            } catch (_: InterruptedIOException) {}
            assertEquals(if (start) 1 else 0, calls)
            assertFalse(events.any { it.startsWith("retry:") })
        }
    }

    @Test fun aLostPostIsNeverRetriedOrLoggedAsText() {
        val error = IOException("secret")
        var calls = 0
        try {
            MobileModelRecovery.send(request, { true }, ::record) { calls++; throw error }
            fail("transport error swallowed")
        } catch (caught: IOException) { assertSame(error, caught) }
        assertEquals(1, calls)
        assertEquals(listOf("model_network:0:0"), events)
    }
}
