// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class MobileStreamWireTest {
    private fun request(stream: Boolean) = Request.Builder().url("http://127.0.0.1/v1/test?stream=$stream").build()
    private fun reply(req: Request, code: Int, data: String, mime: String = "application/json") =
        Response.Builder().request(req).code(code).protocol(Protocol.HTTP_1_1).message("test")
            .header("Content-Type", mime).body(data.toResponseBody()).build()

    @Test fun jsonOnlyProvidersGetOneFallbackOnExplicitStreamRejection() {
        val calls = mutableListOf<String>()
        val refused = """{"error":{"param":"stream","code":"unsupported_parameter"}}"""
        val response = MobileStreamWire.open(::request, { req ->
            calls.add(req.url.queryParameter("stream")!!)
            reply(req, 400, refused)
        })
        response.use { assertEquals(refused, it.body!!.string()) }
        assertEquals(listOf("true", "false"), calls)
        assertTrue(MobileStreamWire.unsupported(422, """{"message":"Stream must be false."}"""))
        assertTrue(MobileStreamWire.unsupported(404,
            """{"error":{"message":"Method not found: streamGenerateContent"}}""", gemini = true))
    }

    @Test fun unfinishedStreamsAreNeverRetriedEvenIfBodyContainsAnErrorMessage() {
        var calls = 0
        val partial = """data: {"error":{"message":"stream not supported"}}"""
        MobileStreamWire.open(::request, { req ->
            calls++
            reply(req, 200, partial, "Text/Event-Stream; charset=utf-8")
        }).use {
            assertTrue(MobileStreamWire.isEventStream(it))
            assertEquals(partial, it.body!!.string())
        }
        assertEquals(1, calls)
    }

    @Test fun disconnectAuthenticationOverloadAndParameterMixupsDoNotTriggerResend() {
        val rejection = """{"error":{"message":"stream not supported"}}"""
        for (status in listOf(200, 401, 403, 404, 405, 408, 429, 500, 502, 503, 504)) {
            var calls = 0
            MobileStreamWire.open(::request, { req ->
                calls++
                reply(req, status, rejection)
            }).use {
                assertFalse(MobileStreamWire.isEventStream(it))
                assertEquals(rejection, it.body!!.string())
            }
            assertEquals(1, calls)
        }
        var sends = 0
        val failure = runCatching {
            MobileStreamWire.open(::request, { sends++; throw IOException("closed") })
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, sends)
        assertFalse(MobileStreamWire.unsupported(400, """{"error":{"message":"streaming quota exceeded"}}"""))
        assertFalse(MobileStreamWire.unsupported(422, """{"input":"stream not supported"}"""))
        assertFalse(MobileStreamWire.unsupported(400, """{"error":{"param":"messages","code":"unsupported_value"}}"""))
        assertFalse(MobileStreamWire.unsupported(400, "stream not supported"))
    }
}
