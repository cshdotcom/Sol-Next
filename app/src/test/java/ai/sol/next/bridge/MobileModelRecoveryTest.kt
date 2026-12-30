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
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import org.junit.Assert.*
import org.junit.Test

class MobileModelRecoveryTest {
    private val json = "application/json".toMediaType()
    private val refused = """{"error":{"code":"not_sent","submitted":false}}"""
    private val prompt = """{"model":"local","stream":true,"messages":[{"role":"user","content":"Hello"}],"tools":[{"type":"function","function":{"name":"read"}}]}"""
    private val request = Request.Builder().url("http://127.0.0.1:3425/v1/chat/completions")
        .post(SolEmbeddedAgentRuntime.modelRequestBody(prompt, oneShot = true)).build()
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
