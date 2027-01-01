// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupAdvisor.Provider
import ai.sol.next.superapp.ModelSetupProbe.Failure
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ModelSetupProbeTest {
    private val key = "test-only-credential"
    private val gems = listOf("gemini-2.5-flash", "gemini-3.1-pro-preview")
    private fun text(value: String) = """{"candidates":[{"content":{"parts":[{"thought":true,"text":"1"},{"text":${JsonPrimitive(value)}}]},"finishReason":"STOP"}]}"""

    // Synthetic interceptor always terminates locally. No network path or real credentials.
    private suspend fun simulate(
        raw: String, code: Int = 200, provider: Provider = Provider.GOOGLE,
        options: List<String> = gems, goal: String = "fast",
        modelMetadata: Gateway.ModelMetadata? = null,
        inspect: (Request, String) -> Unit = { _, _ -> },
    ): ModelSetupProbe.Result {
        var sent = 0
        var recorded: Request? = null
        val client = ModelSetupProbe.client.newBuilder().addInterceptor { chain ->
            recorded = chain.request()
            sent++
            if (code == 0) throw IOException("offline")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("test").body(raw.toResponseBody())
                .header("Location", "https://untrusted.invalid/").build()
        }.build()
        val result = ModelSetupProbe.probe(provider, key, options, goal, client, modelMetadata)
        assertEquals(1, sent)
        val request = checkNotNull(recorded)
        assertTrue(request.url.isHttps)
        assertFalse(key in request.url.toString())
        val body = checkNotNull(request.body)
        assertTrue(body.isOneShot())
        val data = Buffer().also { body.writeTo(it) }.readUtf8()
        assertFalse(key in data)
        assertTrue(data.length < 1800)
        inspect(request, data)
        return result
    }

    @Test fun googleUsesOnlyPublicModelIdsAndSafePreferenceWithNoRetries() = runBlocking {
        val client = ModelSetupProbe.client
        assertFalse(client.followRedirects || client.followSslRedirects || client.retryOnConnectionFailure)
        assertTrue(client.callTimeoutMillis in 1..20_000)
        val result = simulate(text(" 2 "), options = gems + (3..8).map { "gemini-test-$it" }, goal = "arbitrary notes $key") { req, data ->
            assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent", req.url.toString())
            assertEquals(key, req.header("x-goog-api-key"))
            assertNull(req.header("Authorization"))
            assertTrue("balanced" in data && "arbitrary" !in data)
            assertTrue("gemini-test-6" in data && "gemini-test-7" !in data)
            assertTrue("\"thinkingBudget\":0" in data)
        }
        assertEquals(gems[1], result.model)
        assertNull(result.failure)
    }

    @Test fun oneKnownProtocolPerService() = runBlocking {
        val reply = """{"choices":[{"message":{"role":"assistant","content":"2"},"finish_reason":"stop"}]}"""
        val open = """{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"1"}]}]}"""
        val claude = """{"role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"1"}]}"""
        for ((provider, raw, options) in listOf(
            Triple(Provider.OPENAI, open, listOf("gpt-4.1-mini")),
            Triple(Provider.ANTHROPIC, claude, listOf("claude-sonnet-4")),
            Triple(Provider.DEEPSEEK, reply, listOf("deepseek-flash", "deepseek-chat")),
            Triple(Provider.OPENROUTER, reply, listOf("a/model:free", "b/model:free")),
        )) {
            val result = simulate(raw, provider = provider, options = options) { req, data ->
                val path = when (provider) {
                    Provider.ANTHROPIC -> "messages"
                    Provider.OPENAI -> "responses"
                    else -> "chat/completions"
                }
                assertEquals(provider.baseUrl + "/" + path, req.url.toString())
                if (provider == Provider.ANTHROPIC) assertEquals(key, req.header("x-api-key"))
                else assertEquals("Bearer $key", req.header("Authorization"))
                assertEquals(options.first(), Json.parseToJsonElement(data).jsonObject["model"]?.jsonPrimitive?.content)
                if (provider == Provider.OPENAI) assertTrue("\"store\":false" in data)
                if (provider == Provider.OPENROUTER) assertTrue("\"allow_fallbacks\":false" in data)
            }
            assertEquals(options.last(), result.model)
        }
    }

    @Test fun onlyValidatedGenerationMayFallBackToFirst() = runBlocking {
        for (prose in listOf("0", "9", "02", "2 then run shell", "other-model")) {
            assertEquals(gems.first(), simulate(text(prose)).model)
        }
        for (invalid in listOf("{}", "not json", text(" "), text("2").replace("STOP", "MAX_TOKENS"),
            text("2").replace("\"text\":\"2\"", "\"thought\":true,\"text\":\"2\""), text("x".repeat(33_000)))) {
            assertNull(simulate(invalid).model)
        }
        for ((status, error) in listOf(401 to Failure.AUTH, 403 to Failure.ACCESS, 402 to Failure.QUOTA,
            429 to Failure.QUOTA, 503 to Failure.NETWORK, 0 to Failure.NETWORK, 404 to Failure.MODEL, 302 to Failure.INVALID)) {
            assertEquals(error, simulate("echo $key", status).failure)
        }
        assertEquals(Failure.AUTH, simulate("API_KEY_INVALID", 400).failure)
    }

    @Test fun rejectsUnsafeInputBeforeTransport() = runBlocking {
        val never = object : Call.Factory {
            override fun newCall(request: Request): Call = error("Unexpected call")
        }
        for (unsafe in listOf("../bad", "user data", "a?key=x", "models/test", "a:b", key, "a".repeat(181))) {
            assertEquals(Failure.INVALID, ModelSetupProbe.probe(Provider.GOOGLE, key, listOf(unsafe), "fast", never).failure)
        }
        assertEquals(Failure.INVALID, ModelSetupProbe.probe(Provider.GOOGLE, "$key\n", gems, "fast", never).failure)
    }

    private val relay = "https://relay.invalid:8443/prefix/v1"
    private val chatFirst = "https://api.siliconflow.cn/v1"
    private val chatModel = "vendor/qwen-3:free"
    private val chatStream = """data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"2"},"finish_reason":"stop"}]}

data: [DONE]

"""
    private val responseStream = """event: response.output_text.delta
data: {"type":"response.output_text.delta","delta":"2"}

event: response.completed
data: {"type":"response.completed","response":{"status":"completed"}}

"""

    @Test fun localCustomChatUsesTheExactIdAndOmitsEmptyAuthHeaders() = runBlocking {
        val calls = mutableListOf<Request>()
        val client = ModelSetupProbe.client.newBuilder().addInterceptor { chain ->
            calls.add(chain.request())
            val body = """{"choices":[{"message":{"role":"assistant","content":"1"},"finish_reason":"stop"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body(body.toResponseBody("application/json".toMediaType()))
                .header("Content-Type", "application/json").build()
        }.build()
        val id = "team/Model-7B:trial"
        suspend fun test(url: String) = ModelSetupProbe.probeCustom(url, Gateway.PROTO_AUTO_CHAT, "",
            listOf(id), "balanced", client, { true })
        assertEquals(Failure.INVALID, test("https://relay.test/v1").failure)
        assertEquals(id, test("http://127.0.0.1:3425/v1").model)
        val req = calls.single()
        assertEquals("/v1/chat/completions", req.url.encodedPath)
        assertNull(req.header("Authorization"))
        assertNull(req.header("x-api-key"))
        val sent = Buffer().also { checkNotNull(req.body).writeTo(it) }.readUtf8()
        assertEquals(id, Json.parseToJsonElement(sent).jsonObject["model"]?.jsonPrimitive?.content)
    }

    private suspend fun custom(
        replies: List<Pair<Int, String>>, mode: String = Gateway.PROTO_AUTO,
        base: String = relay, model: String = chatModel,
        current: () -> Boolean = { true },
        modelMetadata: Gateway.ModelMetadata? = null,
        inspect: (List<Request>) -> Unit = {},
    ): ModelSetupProbe.Result {
        val sent = mutableListOf<Request>()
        val stub = ModelSetupProbe.client.newBuilder().addInterceptor { chain ->
            sent.add(chain.request())
            val (code, payload) = replies.getOrElse(sent.lastIndex) { 500 to "unexpected" }
            val mime = if (payload.startsWith("{")) "application/json" else "text/plain"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("test").body(payload.toResponseBody(mime.toMediaType()))
                .header("Content-Type", mime)
                .header("Location", "https://third-party.invalid/").build()
        }.build()
        val result = ModelSetupProbe.probeCustom(base, mode, key, listOf(model, "second"), "fast", stub, current, modelMetadata)
        assertEquals(replies.size, sent.size)
        sent.forEach { req ->
            assertTrue(checkNotNull(req.body).isOneShot())
            assertFalse(key in req.url.toString())
            assertFalse(key in Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        }
        inspect(sent)
        return result
    }

    @Test fun recommendationAndSelectedModelEachUseTheirOwnDeclaredWireOnTheFirstCall() = runBlocking {
        val chat = Gateway.ModelMetadata(chatModel, advertisedWire = Gateway.PROTO_OPENAI)
        val responses = Gateway.ModelMetadata("second", advertisedWire = Gateway.PROTO_OPENAI_RESPONSES)
        val first = custom(listOf(200 to chatStream), Gateway.PROTO_NEWAPI, modelMetadata = chat) { sent ->
            assertEquals("$relay/chat/completions", sent.single().url.toString())
        }
        assertEquals("second", first.model)
        val next = custom(listOf(200 to responseStream), Gateway.PROTO_NEWAPI, model = "second", modelMetadata = responses) { sent ->
            assertEquals("$relay/responses", sent.single().url.toString())
        }
        assertEquals("second", next.model)
        custom(listOf(200 to responseStream), base = chatFirst, modelMetadata = responses.copy(id = chatModel)) { sent ->
            assertEquals("$chatFirst/responses", sent.single().url.toString())
        }
        custom(listOf(200 to responseStream), model = "other", modelMetadata = chat) { sent ->
            assertEquals("$relay/responses", sent.single().url.toString())
        }
        val reply = """{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"1"}]}]}"""
        val router = simulate(reply, provider = Provider.OPENROUTER, options = listOf(chatModel),
            modelMetadata = responses.copy(id = chatModel)) { sent, data ->
            assertEquals(Provider.OPENROUTER.baseUrl + "/responses", sent.url.toString())
            assertTrue("\"allow_fallbacks\":false" in data)
        }
        assertEquals(chatModel, router.model)
    }

    @Test fun customChatAcceptsNativeStreamAndReturnsResolvedProtocol() = runBlocking {
        val result = custom(listOf(200 to chatStream), Gateway.PROTO_AUTO_CHAT) { requests ->
            assertEquals("$relay/chat/completions", requests.single().url.toString())
            assertEquals("Bearer $key", requests.single().header("Authorization"))
        }
        assertEquals(ModelSetupProbe.Result("second", protocol = Gateway.PROTO_OPENAI), result)
    }

    @Test fun autoNegotiatesOnlyOneRejectedPathWithoutLeavingTheOrigin() = runBlocking {
        for (miss in listOf(404 to """{"error":{"code":"route_not_found"}}""", 405 to "Method Not Allowed",
            501 to "Not implemented", 404 to "Cannot POST /v1/chat/completions")) {
            val result = custom(listOf(miss, 200 to responseStream), base = chatFirst) { requests ->
                assertEquals(listOf("$chatFirst/chat/completions", "$chatFirst/responses"), requests.map { it.url.toString() })
                assertTrue(requests.all { it.header("Authorization") == "Bearer $key" })
            }
            assertEquals(ModelSetupProbe.Result("second", protocol = Gateway.PROTO_OPENAI_RESPONSES), result)
        }
        val missing = 404 to "404 page not found"
        assertNull(custom(listOf(missing, missing)).model)
        assertNull(custom(listOf(missing, missing), Gateway.PROTO_OPENAI).model)
    }

    private val relayModes = listOf(Gateway.PROTO_AUTO, Gateway.PROTO_NEWAPI, Gateway.PROTO_SUB2API,
        Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES, Gateway.PROTO_AUTO_RESPONSES)
    private val rejected = """{"error":{"code":"unsupported_endpoint","message":"Responses API is not supported"}}"""

    @Test fun automaticProbeRequiresProofOfNonDispatchForEitherForbiddenMethod() = runBlocking {
        val chat = """{"error":{"code":"unsupported_protocol","message":"Chat Completions API is not supported","submitted":false}}"""
        val responses = chat.replace("Chat Completions", "Responses")
        for (chatFirst in listOf(true, false)) {
            val mode = if (chatFirst) Gateway.PROTO_AUTO_CHAT else Gateway.PROTO_AUTO_RESPONSES
            val proof = if (chatFirst) chat else responses
            val wrongPath = if (chatFirst) responses else chat
            val expected = if (chatFirst) Gateway.PROTO_OPENAI_RESPONSES else Gateway.PROTO_OPENAI
            val paths = listOf("$relay/chat/completions", "$relay/responses")
            val answer = if (chatFirst) responseStream else chatStream
            val result = custom(listOf(403 to proof, 200 to answer), mode) { sent ->
                assertEquals(if (chatFirst) paths else paths.reversed(), sent.map { it.url.toString() })
                assertTrue(sent.all { it.header("Authorization") == "Bearer $key" })
            }
            assertEquals(ModelSetupProbe.Result("second", protocol = expected), result)
            for (refusal in listOf(wrongPath, proof.replace("false", "true"), proof.replace("submitted", "accepted"),
                proof.replace("unsupported_protocol", "invalid_api_key"), proof.replace("unsupported_protocol", "insufficient_quota"))) {
                val expectedFailure = when {
                    "invalid_api_key" in refusal -> Failure.AUTH
                    "insufficient_quota" in refusal -> Failure.QUOTA
                    else -> Failure.ACCESS
                }
                assertEquals(expectedFailure, custom(listOf(403 to refusal), mode).failure)
            }
            assertNull(custom(listOf(403 to proof, 403 to wrongPath), mode).model)
        }
        var checks = 0
        assertNull(custom(listOf(403 to chat), Gateway.PROTO_AUTO_CHAT, current = { ++checks == 1 }).model)
        assertEquals(2, checks)
    }

    @Test fun relayChecksUseCodexRouteAndKeepTheModelAlias() = runBlocking {
        for (mode in relayModes) {
            val alias = "ywd/z-ai/glm-5.3-flash"
            val result = custom(listOf(200 to responseStream), mode, model = alias) { sent ->
                val req = sent.single()
                assertEquals("$relay/responses", req.url.toString())
                val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                assertEquals(alias, Json.parseToJsonElement(body).jsonObject["model"]?.jsonPrimitive?.content)
            }
            assertEquals(Gateway.PROTO_OPENAI_RESPONSES, result.protocol)
            // A full /responses URL is origin-specific. A different bare service gets no such hint.
            if (mode == Gateway.PROTO_AUTO_RESPONSES) {
                val explicit = custom(listOf(200 to responseStream), mode, chatFirst) { sent ->
                    assertEquals("$chatFirst/responses", sent.single().url.toString())
                }
                assertEquals(Gateway.PROTO_OPENAI_RESPONSES, explicit.protocol)
                continue
            }
            val chat = custom(listOf(200 to chatStream), mode, chatFirst) { sent ->
                assertEquals("$chatFirst/chat/completions", sent.single().url.toString())
            }
            assertEquals(Gateway.PROTO_OPENAI, chat.protocol)
            val native = custom(listOf(200 to text("2")), mode, "https://relay.invalid/prefix/v1beta",
                "gemini-2.5-flash") { sent ->
                assertEquals("/prefix/v1beta/models/gemini-2.5-flash:generateContent", sent.single().url.encodedPath)
            }
            assertEquals(Gateway.PROTO_GEMINI, native.protocol)
        }
    }

    @Test fun relayNegotiatesOneExplicitlyMissingResponsesPathOnTheSameOrigin() = runBlocking {
        for (mode in relayModes) {
            for (status in listOf(404, 500, 502, 503)) {
                val result = custom(listOf(status to rejected, 200 to chatStream), mode) { sent ->
                    assertEquals(listOf("$relay/responses", "$relay/chat/completions"), sent.map { it.url.toString() })
                    assertTrue(sent.all { it.header("Authorization") == "Bearer $key" })
                }
                assertEquals(ModelSetupProbe.Result("second", protocol = Gateway.PROTO_OPENAI), result)
            }
            assertNull(custom(listOf(500 to rejected, 500 to rejected), mode).model)
        }
    }

    @Test fun relayNeverReplaysAmbiguousFailuresOrPartialResults() = runBlocking {
        for (mode in relayModes) {
            for (failure in listOf(500 to "high demand", 502 to "upstream unavailable", 503 to "busy",
                500 to """{"error":{"code":"model_not_found"}}""",
                500 to """{"usage":{},"error":{"code":"unsupported_endpoint"}}""",
                401 to rejected, 429 to rejected, 200 to responseStream.substringBefore("event: response.completed"))) {
                assertNull(custom(listOf(failure), mode).model)
            }
        }
        assertNull(custom(listOf(500 to rejected), Gateway.PROTO_AUTO_CHAT).model)
    }

    @Test fun officialOpenAiNeverNegotiatesAnAlternatePathForRelayErrors() = runBlocking {
        for (status in listOf(500, 502, 503)) {
            val result = simulate(rejected, status, Provider.OPENAI, listOf("gpt-4.1-mini")) { req, _ ->
                assertEquals(Provider.OPENAI.baseUrl + "/responses", req.url.toString())
            }
            assertEquals(Failure.NETWORK, result.failure)
        }
        for (mode in relayModes) {
            assertEquals(Failure.INVALID, custom(emptyList(), mode, Provider.OPENAI.baseUrl).failure)
        }
    }

    @Test fun staleConfigurationStopsNegotiationBeforeTheSecondPost() = runBlocking {
        var checks = 0
        val result = custom(listOf(500 to rejected), Gateway.PROTO_NEWAPI, current = { ++checks == 1 })
        assertNull(result.model)
        assertEquals(2, checks)
    }

    @Test fun rejectsDirtyEndpointsBeforeSendingAndNeverReplaysFailuresOrTruncation() = runBlocking {
        for (bad in listOf("http://remote.invalid", "https://u:p@relay.invalid/v1", "$relay?q=1",
            "$relay#fragment", "$relay/../other", "$relay/%2e", "$relay/$key")) {
            assertEquals(Failure.INVALID, custom(emptyList(), base = bad).failure)
        }
        for (err in listOf(404 to """{"error":{"code":"model_not_found","message":"endpoint not found"}}""",
            404 to "Not Found", 429 to "quota", 503 to "offline", 302 to "other", 401 to "auth",
            404 to """{"usage":{},"error":{"code":"route_not_found"}}""",
            200 to chatStream.substringBefore("stop"), 200 to "data: [DONE]\n\n")) {
            assertNull(custom(listOf(err)).model)
        }
        assertNull(custom(listOf(200 to responseStream.substringBefore("event: response.completed")), Gateway.PROTO_OPENAI_RESPONSES).model)
    }

    @Test fun customNativePathsUseTheChosenGatewayAndLocalLoopbackOnly() = runBlocking {
        val gemini = custom(listOf(200 to "data: " + text("2") + "\n\n"), base = "https://relay.invalid/agent/v1beta",
            model = "gemini-2.5-flash") { requests ->
            assertEquals("https://relay.invalid/agent/v1beta/models/gemini-2.5-flash:generateContent", requests.single().url.toString())
            assertEquals(key, requests.single().header("x-goog-api-key"))
        }
        assertEquals(Gateway.PROTO_GEMINI, gemini.protocol)
        val message = """{"role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"2"}]}"""
        val claude = custom(listOf(200 to message), Gateway.PROTO_ANTHROPIC, "http://127.0.0.1:8000/v1") { requests ->
            assertEquals("http://127.0.0.1:8000/v1/messages", requests.single().url.toString())
            assertEquals(key, requests.single().header("x-api-key"))
        }
        assertEquals(Gateway.PROTO_ANTHROPIC, claude.protocol)
    }

    @Test fun recommendationVerifiedOnFreshConnectionEvenForSilentHttp10Close() = runBlocking {
        val local = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0, 2, local).use { server ->
            server.soTimeout = 5000
            val service = async(Dispatchers.IO) {
                for (answer in listOf("2", "1")) server.accept().use { peer ->
                    peer.soTimeout = 5000
                    val source = peer.getInputStream().bufferedReader(Charsets.US_ASCII)
                    assertEquals("POST /v1/chat/completions HTTP/1.1", source.readLine())
                    val lines = generateSequence { source.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val size = lines.first { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                    val payload = buildString { repeat(size) { append(source.read().toChar()) } }
                    val request = Json.parseToJsonElement(payload).jsonObject
                    assertEquals(if (answer == "2") "qa-fast-mini" else "qa-plus-pro", request.getValue("model").jsonPrimitive.content)
                    val json = """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$answer"}}]}"""
                    peer.getOutputStream().write(("HTTP/1.0 200 OK\r\nContent-Length: " + json.length + "\r\n\r\n" + json).toByteArray())
                }
            }
            val base = "http://127.0.0.1:" + server.localPort + "/v1"
            for (ids in listOf(listOf("qa-fast-mini", "qa-plus-pro"), listOf("qa-plus-pro"))) {
                val result = ModelSetupProbe.checkCustom(base, Gateway.PROTO_AUTO_CHAT, key, ids, "balanced")
                assertEquals("qa-plus-pro", result.model)
                assertNull(result.failure)
            }
            service.await()
        }
        Unit
    }

    @Test fun cancellationCancelsTheOnlyCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val stalled = ModelSetupProbe.client.newBuilder().addInterceptor { chain ->
            started.complete(chain.call())
            while (!chain.call().isCanceled()) Thread.sleep(2)
            throw IOException("cancelled")
        }.build()
        val job = launch { ModelSetupProbe.probe(Provider.GOOGLE, key, gems, "vision", stalled) }
        val call = withTimeout(3000) { started.await() }
        job.cancelAndJoin()
        assertTrue(call.isCanceled())
    }
}
