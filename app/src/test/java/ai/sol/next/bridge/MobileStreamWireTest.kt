// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.IOException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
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

    @Test fun incorrectRelayMediaTypeDoesNotWaitForEofOrConsumeTheFirstFrame() {
        val prefix = Buffer().writeUtf8("data:")
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                check(!prefix.exhausted()) { "The first token has not arrived yet" }
                return prefix.read(sink, 1L)
            }
        }.buffer()
        var sends = 0
        MobileStreamWire.open(::request, { req ->
            sends++
            reply(req, 200, "").newBuilder().body(source.asResponseBody()).build()
        }).use { response ->
            assertTrue(MobileStreamWire.isEventStream(response))
            assertTrue(MobileStreamWire.isEventStream(response))
            assertEquals("data:", response.body!!.source().readUtf8(5L))
        }
        assertEquals(1, sends)
    }

    @Test fun sniffOnlyTheLeadingSseFieldAndNeverInterpretJsonContentOrErrorBodies() {
        val payload = "\uFEFF\r\nevent: message\r\ndata: {}\r\n\r\n"
        for (mime in listOf("text/plain", "application/json; charset=utf-8", "")) {
            val original = reply(request(true), 200, payload, mime)
            val response = if (mime.isEmpty()) original.newBuilder().removeHeader("Content-Type").build() else original
            response.use {
                assertTrue(MobileStreamWire.isEventStream(it))
                assertEquals(payload, it.body!!.source().readUtf8())
            }
        }
        val json = """{"message":"data: [DONE]"}"""
        for (response in listOf(reply(request(true), 200, json), reply(request(true), 502, payload),
            reply(request(true), 200, payload, "text/html"))) {
            response.use { assertFalse(MobileStreamWire.isEventStream(it)) }
        }
    }

    @Test fun timeoutDuringPartialPrefixClosesTheOriginalBodyAndDoesNotRetry() {
        var sends = 0
        var closed = false
        val source = object : Source {
            var first = true
            override fun timeout() = Timeout.NONE
            override fun close() { closed = true }
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!first) throw java.net.SocketTimeoutException("interrupted")
                first = false
                sink.writeUtf8("dat")
                return 3L
            }
        }.buffer()
        val response = MobileStreamWire.open(::request, { req ->
            sends++
            reply(req, 200, "").newBuilder().body(source.asResponseBody()).build()
        })
        assertThrows(java.net.SocketTimeoutException::class.java) { MobileStreamWire.isEventStream(response) }
        assertTrue(closed)
        assertEquals(1, sends)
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
