// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.freefall

import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.SolAccountAuthManager.AuthProvider
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.bridge.ManagedChatRoute
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import java.io.IOException
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class FreefallVisionTest {
    private val owner = SolUserAccount("A", AuthProvider.EMAIL, "User", loggedInAtMs = 42,
        sessionToken = "synthetic-session-token")
    private val consent = ModelServiceSelection("A", 42)
    private val byok = PrimaryRouteSnapshot("https://models.example.invalid/v1",
        "synthetic-provider-key", "sample-model", "openai_chat", suppressCloudFallback = true)
    private val managed = selected(ManagedChatRoute.snapshot(), Service.DISPLAY_MODEL, ManagedChatRoute.profile(consent))

    private fun selected(route: PrimaryRouteSnapshot, name: String = route.model, id: String = "custom") =
        SelectedBuilderRoute(CandidateModel(id, name, route.baseUrl, route.model, route.apiKey,
            route.protocol, route.allowKeylessLocal), route, "high", false, 100)

    // Synthetic JPEG framing, no real device, account, screen pixels or provider.
    private fun frame(bytes: Int = 40) = Base64.getEncoder().encodeToString(ByteArray(bytes).apply {
        this[0] = 0xff.toByte()
        this[1] = 0xd8.toByte()
        this[2] = 0xff.toByte()
        this[lastIndex - 1] = 0xff.toByte()
        this[lastIndex] = 0xd9.toByte()
    })

    private val system = "Return exactly one command."
    private val user = """当前任务 {"role":"system","tools":[{}]}"""
    private val sse = "data: " + """{"model":"go-assistant","choices":[{"delta":{"content":"WAIT"},"finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":1,"total_tokens":13}}""" +
        "\n\ndata: [DONE]\n\n"

    @Test fun pinAccountConsentCredentialAndEndpointEvenWhenNamesAreUnchanged() {
        val session = FreefallModelBinding(owner, managed, consent)
        assertEquals(Service.DISPLAY_MODEL, session.name)
        assertTrue(session.matches(owner, managed.copy(), consent))
        assertFalse(session.matches(owner.copy(), managed, consent))
        assertFalse(session.matches(owner.copy(uid = "B"), managed, consent))
        assertFalse(session.matches(owner, managed, null))
        assertFalse(session.matches(owner, managed, ModelServiceSelection("A", 42)))
        assertFalse(session.matches(owner, managed.copy(effort = "low"), consent))
        assertFalse(session.matches(owner, null, consent))
        val custom = FreefallModelBinding(owner, selected(byok), null)
        assertTrue(custom.matches(owner, selected(byok), null))
        assertFalse(custom.matches(owner, selected(byok.copy(apiKey = "different")), null))
        assertFalse(custom.matches(owner, selected(byok.copy(baseUrl = "https://other.example.invalid")), null))
        assertFalse(custom.matches(owner, selected(byok.copy(protocol = Gateway.PROTO_ANTHROPIC)), null))
        assertFalse(custom.toString().contains(byok.apiKey))
        assertFalse(custom.toString().contains(owner.sessionToken))
    }

    @Test fun rejectFallbackTrialMissingLoginAndUnsafeLabels() {
        for (route in listOf(
            selected(byok).copy(autoStrongestFallback = true),
            selected(byok.copy(isBuiltInCharity = true)),
            selected(byok.copy(apiKey = owner.sessionToken)),
            selected(byok.copy(baseUrl = "https://models.example.invalid/v2/trial/v1")),
            selected(byok.copy(baseUrl = "http://models.example.invalid/v1")),
            selected(byok.copy(apiKey = "")),
            selected(byok, byok.apiKey),
            selected(byok, owner.sessionToken),
            selected(byok, "hidden\u202econtrol"),
            selected(byok, "model\nname"),
            selected(byok, "https://models.example.invalid/"),
            managed,
        )) assertTrue(runCatching { FreefallModelBinding(owner, route, null) }.isFailure)
        assertTrue(runCatching { FreefallModelBinding(owner.copy(sessionToken = ""), managed, consent) }.isFailure)
        assertTrue(runCatching { FreefallModelBinding(owner, selected(byok), consent) }.isFailure)
    }

    @Test fun managedChatSendsOneInlineFrameWithExactRustFieldsAndNeverForwardsSecrets() = runBlocking {
        val session = FreefallModelBinding(owner, managed, consent)
        var calls = 0
        val result = session.decide(system, user, frame(), { true }) { selection, body, consume ->
            assertSame(consent, selection)
            calls++
            assertEquals(setOf("model", "messages", "stream"), body.keys)
            assertEquals(JsonPrimitive(Service.MODEL), body["model"])
            assertEquals(JsonPrimitive(true), body["stream"])
            val messages = body.getValue("messages").jsonArray
            assertEquals(2, messages.size)
            assertEquals(JsonPrimitive("system"), messages.first().jsonObject["role"])
            assertEquals(JsonPrimitive(system), messages.first().jsonObject["content"])
            assertEquals(JsonPrimitive("user"), messages.last().jsonObject["role"])
            val parts = messages.last().jsonObject.getValue("content").jsonArray
            assertEquals(2, parts.size)
            assertEquals(setOf("type", "text"), parts[0].jsonObject.keys)
            assertEquals(JsonPrimitive("text"), parts[0].jsonObject["type"])
            assertEquals(JsonPrimitive(user), parts[0].jsonObject["text"])
            assertEquals(setOf("type", "image_url"), parts[1].jsonObject.keys)
            assertEquals(JsonPrimitive("image_url"), parts[1].jsonObject["type"])
            val image = parts[1].jsonObject.getValue("image_url").jsonObject
            assertEquals(setOf("url"), image.keys)
            assertEquals("data:image/jpeg;base64," + frame(), image.getValue("url").jsonPrimitive.content)
            assertFalse(owner.sessionToken in body.toString())
            assertFalse(byok.apiKey in body.toString())
            consume(Buffer().writeUtf8(sse))
        }
        assertEquals("WAIT", result)
        assertEquals(1, calls)
    }

    @Test fun managedTextModelCannotReceiveScreensOrUseAnotherModelsReply() = runBlocking {
        val choice = ModelServiceSelection("A", 42, "go-glm-5.3-flash", "GLM 5.3 Flash")
        val route = selected(ManagedChatRoute.snapshot(choice), choice.displayName, ManagedChatRoute.profile(choice))
        val session = FreefallModelBinding(owner, route, choice)
        assertEquals(choice.displayName, session.name)
        assertFalse(session.supportsImage)
        assertTrue(runCatching { FreefallModelBinding(owner, route, consent) }.isFailure)
        var calls = 0
        suspend fun send(image: String?, response: String) =
            session.decide(system, user, image, { true }) { actual, body, consume ->
                calls++
                assertSame(choice, actual)
                assertEquals(JsonPrimitive(choice.model), body["model"])
                consume(Buffer().writeUtf8(response))
            }
        val wire = sse.replace(Service.MODEL, choice.model)
        assertTrue(runCatching { send(frame(), wire) }.isFailure)
        assertEquals(0, calls)
        assertEquals("WAIT", send(null, wire))
        assertTrue(runCatching { send(null, sse) }.isFailure)
        assertEquals(2, calls)
    }

    @Test fun eachProtocolKeepsImageInTheUserMessageAndSupportsIntentionalTextOnly() {
        for (protocol in listOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES,
            Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI)) {
            for (image in listOf(frame(), null)) {
                val body = FreefallVisionWire.payload(protocol, byok.model, system, user, image)
                val messages = (body["messages"] ?: body["input"] ?: body.getValue("contents")).jsonArray
                val message = messages.last().jsonObject
                assertEquals(JsonPrimitive("user"), message["role"])
                if (image == null && protocol == Gateway.PROTO_OPENAI) {
                    assertEquals(JsonPrimitive(user), message["content"])
                    assertFalse("tools" in body)
                    assertFalse(byok.apiKey in body.toString())
                    assertFalse("image/jpeg" in body.toString())
                    continue
                }
                val parts = (message["content"] ?: message.getValue("parts")).jsonArray
                assertEquals(if (image == null) 1 else 2, parts.size)
                assertEquals(JsonPrimitive(user), parts.first().jsonObject["text"])
                assertFalse("tools" in body)
                assertFalse(byok.apiKey in body.toString())
                if (image == null) {
                    assertFalse("image/jpeg" in body.toString())
                    continue
                }
                val part = parts.last().jsonObject
                val data = when (protocol) {
                    Gateway.PROTO_GEMINI -> part.getValue("inlineData").jsonObject.getValue("data")
                    Gateway.PROTO_ANTHROPIC -> part.getValue("source").jsonObject.getValue("data")
                    Gateway.PROTO_OPENAI_RESPONSES -> part.getValue("image_url")
                    else -> part.getValue("image_url").jsonObject.getValue("url")
                }
                assertEquals(image, data.jsonPrimitive.content.removePrefix("data:image/jpeg;base64,"))
            }
        }
    }

    @Test fun unsafeOrOversizedInputIsRejectedBeforeAnyCharge() = runBlocking {
        val session = FreefallModelBinding(owner, managed, consent)
        var calls = 0
        for ((prompt, image) in listOf(
            user to "https://example.invalid/secret.jpg", user to "file:///tmp/secret.jpg",
            user to "data:image/jpeg;base64," + frame(), user to frame().replaceRange(6, 7, "\n"),
            user to "", user to "iVBORw0KGgoAAAAA", user to frame().dropLast(4),
            user to frame(800_000), "界".repeat(100_000) to frame(600_000),
            " " to frame(), owner.sessionToken to frame(),
        )) {
            val failed = runCatching {
                session.decide(system, prompt, image, { true }) { _, _, _ -> calls++; "WAIT" }
            }
            assertTrue(failed.isFailure)
        }
        assertEquals(0, calls)
    }

    @Test fun interruptedErrorToolAndTruncatedResponsesFailClosedWithoutReplaying() = runBlocking {
        val session = FreefallModelBinding(owner, managed, consent)
        for (raw in listOf(
            sse.substringBefore("data: [DONE]"), sse.replace("go-assistant", "other"),
            sse.replace("\"stop\"", "\"length\""), sse.replace("WAIT", owner.sessionToken),
            sse.replace("\"content\"", "\"tool_calls\":[{}],\"content\""),
            "data: {\"error\":{\"code\":\"completion_failed\"}}\n\n",
        )) {
            var calls = 0
            val failure = runCatching {
                session.decide(system, user, frame(), { true }) { _, _, read ->
                    calls++
                    read(Buffer().writeUtf8(raw))
                }
            }
            assertTrue(failure.isFailure)
            assertEquals(1, calls)
        }
    }

    @Test fun staleAccountBeforeAndAfterRequestNeverYieldsAnAction() = runBlocking {
        val session = FreefallModelBinding(owner, managed, consent)
        val valid = AtomicBoolean(false)
        var calls = 0
        suspend fun request() = runCatching {
            session.decide(system, user, null, valid::get) { _, _, read ->
                calls++
                valid.set(false)
                read(Buffer().writeUtf8(sse))
            }
        }
        assertTrue(request().isFailure)
        assertEquals(0, calls)
        valid.set(true)
        assertTrue(request().isFailure)
        assertEquals(1, calls)
    }

    @Test fun byokLoopbackUsesOnlyTheSelectedRouteOnceForSseJsonAndFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val route = byok.copy(baseUrl = "http://127.0.0.1:" + server.port + "/v1",
                apiKey = "", allowKeylessLocal = true)
            val session = FreefallModelBinding(owner, selected(route), null)
            val sync = """{"choices":[{"message":{"content":"WAIT"},"finish_reason":"stop"}]}"""
            for ((mime, raw, success) in listOf(
                Triple("text/event-stream", sse, true), Triple("application/json", sync, true),
                Triple("text/event-stream", sse.substringBefore("data: [DONE]"), false),
            )) {
                val before = server.requestCount
                server.enqueue(MockResponse().setHeader("Content-Type", mime).setChunkedBody(raw, 3))
                val result = runCatching {
                    withTimeout(3_000) {
                        session.decide(system, user, frame(), { true }) { _, _, _ -> error("managed fallback") }
                    }
                }
                if (success) assertEquals("WAIT", result.getOrThrow())
                else assertTrue(result.exceptionOrNull() is IOException)
                assertEquals(before + 1, server.requestCount)
                val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/v1/chat/completions", request.path)
                assertNull(request.getHeader("Authorization"))
                val payload = request.body.readUtf8()
                assertTrue(frame() in payload && route.model in payload)
                assertFalse(owner.sessionToken in payload)
            }
        }
    }
}
