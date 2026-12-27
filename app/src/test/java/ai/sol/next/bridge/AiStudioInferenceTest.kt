// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException

class AiStudioInferenceTest {
    private val base = "https://generativelanguage.googleapis.com/v1beta"
    private val compat = "$base/openai/chat/completions"
    private val native = "$base/models/gemini-helium:streamGenerateContent?alt=sse"
    private fun post(url: String) = Request.Builder().url(url).post("{}".toRequestBody()).build()
    private fun reply(req: Request, code: Int, after: String? = null) = Response.Builder()
        .request(req).protocol(Protocol.HTTP_1_1).code(code).message("provider")
        .apply { if (after != null) header("Retry-After", after) }.body("".toResponseBody()).build()

    @Test fun studioRoutesUseTheSelectedModelAndCorrectApi() {
        assertEquals(SolProviderGateway.PROTO_OPENAI, SolProviderGateway.resolveCodexWireProtocol(
            "$base/openai", SolProviderGateway.PROTO_AUTO, "gemini-helium"))
        assertEquals(base, AiStudioInference.nativeBase("$base/openai/"))
        assertEquals("https://relay.invalid/v1/openai", AiStudioInference.nativeBase("https://relay.invalid/v1/openai"))
        assertFalse(SolEmbeddedAgentRuntime.matchesWebModel("gemini-helium", "gemini-4-helium", setOf("other")))
        assertTrue(SolEmbeddedAgentRuntime.matchesWebModel("gemini-helium", "other", setOf("gemini-helium")))
    }

    @Test fun retryBudgetSharedByChatAndNativeOnlyForExplicit503() {
        val studio = AiStudioInference()
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val req = post(compat)
        studio.send(req, { true }, { sleeps.add(it) }) {
            assertSame(req, it)
            reply(it, if (++calls == 1) 503 else 200, "1")
        }.use { assertEquals(200, it.code) }
        studio.send(post(native), { true }, { sleeps.add(it) }) {
            calls++
            reply(it, 503)
        }.use { assertEquals(503, it.code) }
        assertEquals(listOf(1000L, 1600L), sleeps)
        assertEquals(4, calls)
        assertEquals(2, studio.retries)
    }

    @Test fun noReplayForRedirectsOtherHostsLongWaitsOrAmbiguousErrors() {
        for ((url, code, after) in listOf(
            Triple(compat, 429, null), Triple(compat, 404, null), Triple(compat, 307, null),
            Triple(native, 503, "4"), Triple(native, 503, "Wed, 21 Oct 2037 07:28:00 GMT"),
            Triple("$base/openai/responses", 503, null), Triple("$base/openai/models", 503, null),
            Triple(compat.replace("https:", "http:"), 503, null),
            Triple(compat.replace(".com", ".com.invalid"), 503, null),
            Triple(compat.replace(".com", ".com:8443"), 503, null),
        )) {
            AiStudioInference().send(post(url), { true }, { fail("replayed $url") }) {
                reply(it, code, after)
            }.use { assertEquals(code, it.code) }
        }
        var calls = 0
        val failure = runCatching {
            AiStudioInference().send(post(native), { true }, { fail() }) { calls++; throw IOException() }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(1, calls)
    }

    @Test fun changingRouteWhileWaitingStopsBeforeRetry() {
        var calls = 0
        var current = true
        val failure = runCatching {
            AiStudioInference().send(post(native), { current }, { current = false }) {
                calls++
                reply(it, 503)
            }
        }.exceptionOrNull()
        assertTrue(failure is InterruptedIOException)
        assertEquals(1, calls)
    }

    @Test fun mobileOneShotBodyIsNeverReplayedAfterGatewayError() {
        var calls = 0
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: okio.BufferedSink) = Unit
            override fun isOneShot() = true
        }
        val req = Request.Builder().url(native).post(body).build()
        AiStudioInference().send(req, { true }, { fail("one-shot body was replayed") }) {
            calls++
            reply(it, 503)
        }.use { assertEquals(503, it.code) }
        assertEquals(1, calls)
    }

    @Test fun localFailureDoesNotImplyAnUpstreamHttpError() {
        val snap = OfficialCodex.subscription().routeSnapshot.copy(
            baseUrl = "$base/openai", model = "models/gemini-helium", apiKey = "fixture-private")
        for ((failure, reason) in listOf(
            java.net.SocketTimeoutException("fixture-private") to "超时",
            IOException("fixture-private") to "连接中断",
            java.net.UnknownHostException("fixture-private") to "无法解析",
        )) {
            val out = ByteArrayOutputStream()
            SolEmbeddedAgentRuntime.writeInferenceFailure(out, failure, snap, 1)
            val body = out.toString("UTF-8").substringAfter("\r\n\r\n")
            for (expected in listOf("Google AI Studio", "gemini-helium", reason, "重试 1 次")) assertTrue(body.contains(expected))
            for (unexpected in listOf("Google 暂时无法处理", "HTTP 502", "HTTP 504", "fixture-private", "本次请求未自动重发"))
                assertFalse(body.contains(unexpected))
        }
    }

    @Test fun safeErrorShowsProviderActualModelAndRetryCount() {
        val snap = OfficialCodex.subscription().routeSnapshot.copy(
            baseUrl = "$base/openai", model = "models/gemini-helium", apiKey = "fixture-private")
        val out = ByteArrayOutputStream()
        SolEmbeddedAgentRuntime.writeInferenceFailure(out, SolEmbeddedAgentRuntime.UpstreamStatus(503), snap, 2)
        val body = out.toString("UTF-8")
        for (expected in listOf("Google AI Studio", "gemini-helium", "HTTP 503", "重试 2 次")) assertTrue(body.contains(expected))
        assertFalse(body.contains("fixture-private"))
        val disconnected = AiStudioInference.message("gemini-test", null, 1, "连接中断，本次请求未自动重发。")
        assertTrue(disconnected.contains("已重试 1 次"))
        assertFalse(disconnected.contains("本次请求未自动重发"))
        assertFalse(AiStudioInference.message("gemini-a?key=fixture-private", 404, 0, "").contains("fixture-private"))
    }
}
