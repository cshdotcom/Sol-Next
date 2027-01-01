// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.auth.SolAccountAuthManager.AuthProvider
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.auth.SolTrialGatewayClient.TrialState
import ai.sol.next.bridge.ManagedChatRoute
import ai.sol.next.canvas.MyDotWire
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.ChatMessage
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.skydive.UniversalSkydiveModelSession.Selection
import ai.sol.next.skydive.UniversalSkydiveModelSession.Transport
import java.io.IOException
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.*
import org.junit.Test

class UniversalSkydiveModelSessionTest {
    private val owner = SolUserAccount("A", AuthProvider.EMAIL, "User", loggedInAtMs = 42,
        sessionToken = "synthetic-login-token")
    private val consent = ModelServiceSelection("A", 42)
    private val byok = PrimaryRouteSnapshot(
        "https://models.example.invalid/v1", "synthetic-provider-key", "sample-vision", Gateway.PROTO_OPENAI,
        suppressCloudFallback = true,
    )
    private val ollama = byok.copy(baseUrl = "http://127.0.0.1:11434/v1", apiKey = "",
        model = "llava:7b", allowKeylessLocal = true)
    private val managed = selected(ManagedChatRoute.snapshot(), ManagedChatRoute.profile(consent), Service.DISPLAY_MODEL)
    private val system = "Choose one action."
    private val screen = "Spatial Screen Map [3] 搜索 @(320,90)\nOCR 通讯录"
    private val jpeg = Base64.getEncoder().encodeToString(ByteArray(40).apply {
        this[0] = 0xff.toByte()
        this[1] = 0xd8.toByte()
        this[2] = 0xff.toByte()
        this[lastIndex - 1] = 0xff.toByte()
        this[lastIndex] = 0xd9.toByte()
    })

    private fun selected(route: PrimaryRouteSnapshot, id: String = "custom", name: String = route.model) =
        SelectedBuilderRoute(CandidateModel(id, name, route.baseUrl, route.model, route.apiKey,
            route.protocol, route.allowKeylessLocal, route.isBuiltInCharity), route, "max", false, 100)

    private fun sse(protocol: String = Gateway.PROTO_OPENAI): String {
        fun data(body: String) = "data: $body\n\n"
        fun named(type: String, fields: String = "") =
            "event: $type\n" + data("{\"type\":\"$type\"$fields}")
        return when (protocol) {
            Gateway.PROTO_OPENAI_RESPONSES ->
                named("response.output_text.delta", ""","delta":"W"""") +
                named("response.output_text.delta", ""","delta":"AIT"""") +
                named("response.completed", ""","response":{"status":"completed","output_text":"WAIT"}""")
            Gateway.PROTO_ANTHROPIC ->
                named("message_start", ""","message":{"role":"assistant","content":[]}""") +
                named("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}""") +
                named("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"W"}""") +
                named("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"AIT"}""") +
                named("content_block_stop", ""","index":0""") +
                named("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + named("message_stop")
            Gateway.PROTO_GEMINI ->
                data("""{"candidates":[{"content":{"parts":[{"text":"W"}]}}]}""") +
                data("""{"candidates":[{"content":{"parts":[{"text":"AIT"}]},"finishReason":"STOP"}]}""")
            else ->
                data("""{"model":"go-assistant","choices":[{"index":0,"delta":{"content":"W"},"finish_reason":null}]}""") +
                data("""{"model":"go-assistant","choices":[{"index":0,"delta":{"content":"AIT"},"finish_reason":"stop"}]}""") +
                data("""{"model":"go-assistant","choices":[],"usage":{"prompt_tokens":8,"completion_tokens":2,"total_tokens":10}}""") +
                data("[DONE]")
        }
    }

    private fun assertClean(vararg values: Any?) {
        for (value in values) {
            assertFalse(byok.apiKey in value.toString())
            assertFalse(owner.sessionToken in value.toString())
        }
    }

    private fun assertPrompt(body: String, image: Boolean) {
        assertClean(body)
        assertTrue(system in body)
        assertTrue("Spatial Screen Map [3] 搜索 @(320,90)" in body)
        assertTrue("OCR 通讯录" in body)
        assertEquals(image, jpeg in body)
        assertEquals(image, "image/jpeg" in body)
    }

    private fun MockWebServer.enqueueSse(raw: String = sse()) {
        enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(raw, 5))
    }

    private fun MockWebServer.receivedBody(): String {
        val request = checkNotNull(takeRequest(1, TimeUnit.SECONDS))
        assertEquals("/v1/chat/completions", request.path)
        for (header in listOf("Authorization", "x-api-key", "x-goog-api-key")) assertNull(request.getHeader(header))
        return request.body.readUtf8()
    }

    // Exercise the production payload encoders and stream reader without connecting to a provider.
    private inner class Probe : Transport {
        val directRoutes = mutableListOf<PrimaryRouteSnapshot>()
        val bodies = mutableListOf<String>()
        val managedChoices = mutableListOf<ModelServiceSelection>()
        val meteredRoutes = mutableListOf<PrimaryRouteSnapshot>()
        val meteredMessages = mutableListOf<List<ChatMessage>>()
        var directWire: (String) -> String = { sse(it) }
        var managedWire = sse()
        var meteredTokens = listOf("W", "AIT")
        var loopback = false

        override suspend fun direct(route: PrimaryRouteSnapshot, encoded: String, secrets: List<String>,
            onDelta: ((CharSequence) -> Unit)?, current: () -> Boolean): String {
            directRoutes += route
            bodies += encoded
            if (loopback) {
                check(route.baseUrl.startsWith("http://127.0.0.1:") && route.apiKey.isEmpty())
                return super<Transport>.direct(route, encoded, secrets, onDelta, current)
            }
            val protocol = MyDotWire.protocol(route)
            return MyDotWire.read(Buffer().writeUtf8(directWire(protocol)), protocol, secrets,
                onDelta = onDelta, active = current)
        }

        override suspend fun managed(consent: ModelServiceSelection, body: JsonObject,
            consume: (BufferedSource) -> String): String {
            managedChoices += consent
            bodies += body.toString()
            return consume(Buffer().writeUtf8(managedWire))
        }

        override suspend fun metered(route: PrimaryRouteSnapshot, messages: List<ChatMessage>,
            onToken: (String) -> Unit): String {
            meteredRoutes += route
            meteredMessages += messages
            meteredTokens.forEach(onToken)
            return meteredTokens.joinToString("")
        }
    }

    private suspend fun assertStreams(session: UniversalSkydiveModelSession, image: String? = jpeg) {
        val deltas = mutableListOf<String>()
        val reply = session.decide(system, screen, image, onDelta = { deltas += it.toString() })
        assertEquals("WAIT", reply)
        assertEquals(listOf("W", "WAIT"), deltas)
        assertClean(session, reply, deltas)
    }

    @Test fun signedOutByokStreamsAllFourProtocolsWithNoManagedOrMeteredRequests() = runBlocking {
        for (protocol in listOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES,
            Gateway.PROTO_ANTHROPIC, Gateway.PROTO_GEMINI)) {
            val route = byok.copy(protocol = protocol)
            val active = Selection(selected(route))
            val probe = Probe()
            val session = UniversalSkydiveModelSession({ active }, probe)
            assertEquals(route.model, session.open())
            assertTrue(session.supportsImage)
            assertStreams(session)
            assertEquals(listOf(route), probe.directRoutes)
            assertTrue(probe.managedChoices.isEmpty() && probe.meteredRoutes.isEmpty())
            val body = probe.bodies.single()
            assertPrompt(body, true)
            val payload = Json.parseToJsonElement(body).jsonObject
            val endpoint = MyDotWire.endpointForSkydive(route)
            if (protocol == Gateway.PROTO_GEMINI) {
                assertTrue(endpoint.encodedPath.endsWith("/models/sample-vision:streamGenerateContent"))
                assertEquals("sse", endpoint.queryParameter("alt"))
            } else {
                assertEquals(JsonPrimitive(route.model), payload["model"])
                assertEquals(JsonPrimitive(true), payload["stream"])
            }
            assertClean(active, endpoint)
        }
    }

    @Test fun signedOutOllamaAndAutoStrongestResolveOnFirstOpenWithoutCrossSpending() = runBlocking {
        val auto = selected(byok).copy(autoStrongestFallback = true)
        for (active in listOf(
            Selection(selected(ollama)), Selection(null, primary = ollama.copy(allowKeylessLocal = false)),
            Selection(auto, primary = ollama), Selection(auto),
        )) {
            val probe = Probe()
            val session = UniversalSkydiveModelSession({ active }, probe)
            val route = if (active.selected == auto && active.primary == null) byok else ollama
            assertEquals(route.model, session.open())
            assertStreams(session)
            assertEquals(listOf(route), probe.directRoutes)
            assertTrue(probe.managedChoices.isEmpty() && probe.meteredRoutes.isEmpty())
        }
    }

    @Test fun knownTextOnlyModelsSkipTheVeryFirstImageAndUseTheRichScreenMap() = runBlocking {
        for (model in listOf("deepseek-r1", "glm-4-flash", "minimax-m2")) {
            val route = byok.copy(model = model)
            val probe = Probe()
            val session = UniversalSkydiveModelSession({ Selection(selected(route)) }, probe)
            assertNotNull(session.open())
            assertFalse(session.supportsImage)
            assertEquals("WAIT", session.decide(system, "visual prompt", jpeg, textOnlyUser = { screen }))
            assertEquals(listOf(route), probe.directRoutes)
            assertPrompt(probe.bodies.single(), false)
            assertFalse("visual prompt" in probe.bodies.single())
        }
    }

    @Test fun deepSeekFlashAliasesRemainVisionCapableUntilTheProviderRejectsImages() = runBlocking {
        for (model in listOf("deepseek-flash", "deepseek-v4.1-flash-1214", "deepseek-v41-flash")) {
            val route = byok.copy(model = model)
            val probe = Probe()
            val session = UniversalSkydiveModelSession({ Selection(selected(route)) }, probe)
            assertNotNull(session.open())
            assertTrue(session.supportsImage)
            assertEquals("WAIT", session.decide(system, screen, jpeg))
            assertPrompt(probe.bodies.single(), true)
        }
    }

    @Test fun externalAliasMatchesOnlyItsActiveSettingsOrCcSwitchProfile() {
        val snap = byok.copy(model = "deepseek-flash")
        val cfg = SolSettingsStore.AtomicPrimaryRouteConfig("custom", snap.baseUrl, snap.apiKey,
            "deepseek-r1", snap.protocol, false)
        val cc = ProviderProfile("cc", "Test", "openrouter", baseUrl = snap.baseUrl,
            apiKey = snap.apiKey, chatModel = "deepseek/deepseek-r1:free")
        val synced = cfg.copy(activeProfileId = SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID, model = snap.model)
        assertEquals(cfg.model, UniversalSkydiveModelSession.activeAlias(snap, cfg) { cc })
        assertEquals(cc.chatModel, UniversalSkydiveModelSession.activeAlias(snap, synced) { cc })
        for (other in listOf(cc.copy(apiKey = "different"), cc.copy(baseUrl = "https://elsewhere.invalid"))) {
            assertEquals(snap.model, UniversalSkydiveModelSession.activeAlias(snap, synced) { other })
        }
        assertEquals(snap.model, UniversalSkydiveModelSession.activeAlias(snap.copy(isBuiltInCharity = true), cfg) { cc })
    }

    @Test fun automaticCharityCannotResolveOntoByokOrCancelItselfOnFirstMeterUpdate() = runBlocking {
        val charity = byok.copy(apiKey = "synthetic-dedicated-meter", model = "deepseek-flash", isBuiltInCharity = true)
        val automatic = selected(charity).copy(autoStrongestFallback = true)
        var trial = TrialState()
        val probe = Probe()
        val session = UniversalSkydiveModelSession({
            Selection(automatic, primary = byok, trial = trial, spentYuan = trial.spentYuan.toDouble())
        }, probe)
        assertNotNull(session.open())
        assertStreams(session)
        assertTrue(probe.directRoutes.isEmpty())
        assertEquals(charity, probe.meteredRoutes.single())
        trial = trial.copy(channelMode = "account_charity", uid = "builtin_charity", signedIn = true,
            spentYuan = "0.01", remainingYuan = "4.99")
        assertTrue(session.current())
        trial = trial.copy(explicitlySignedOut = true)
        assertFalse(session.current())
        assertNull(session.open())
    }

    @Test fun managedRequiresTheMatchingLoginAndConsentAndChecksUsage() = runBlocking {
        var active = Selection(managed, owner, consent)
        val probe = Probe()
        val session = UniversalSkydiveModelSession({ active }, probe)
        assertEquals(Service.DISPLAY_MODEL, session.open())
        assertStreams(session)
        assertEquals(listOf(consent), probe.managedChoices)
        assertTrue(probe.directRoutes.isEmpty() && probe.meteredRoutes.isEmpty())
        val body = probe.bodies.single()
        assertEquals(JsonPrimitive(Service.MODEL), Json.parseToJsonElement(body).jsonObject["model"])
        assertPrompt(body, true)
        probe.managedWire = sse().replace("\"total_tokens\":10", "\"total_tokens\":11")
        assertTrue(runCatching { session.decide(system, screen, null) }.isFailure)
        for (invalid in listOf(
            Selection(managed), Selection(managed, owner), Selection(managed, null, consent),
            Selection(managed, owner.copy(sessionToken = ""), consent),
            Selection(managed, owner.copy(uid = "B"), consent),
            Selection(managed, owner.copy(loggedInAtMs = 43), consent),
            Selection(managed, owner, ModelServiceSelection("A", 42)),
            Selection(selected(byok), owner, consent),
        )) {
            active = invalid
            assertFalse(session.current())
            assertNull(session.open())
        }
    }

    @Test fun managedTextAliasSendsOnlyScreenTextAndStopsOnModelSwitch() = runBlocking {
        val choice = ModelServiceSelection("A", 42, "go-glm-5.3-flash", "GLM 5.3 Flash")
        val route = selected(ManagedChatRoute.snapshot(choice), ManagedChatRoute.profile(choice), choice.displayName)
        var active = Selection(route, owner, choice)
        val probe = Probe().apply { managedWire = sse().replace(Service.MODEL, choice.model) }
        val session = UniversalSkydiveModelSession({ active }, probe)
        assertEquals(choice.displayName, session.open())
        assertFalse(session.supportsImage)
        assertStreams(session)
        assertPrompt(probe.bodies.single(), false)
        assertEquals(JsonPrimitive(choice.model), Json.parseToJsonElement(probe.bodies.single()).jsonObject["model"])
        assertEquals(listOf(choice), probe.managedChoices)
        active = Selection(managed, owner, consent)
        assertFalse(session.current())
        assertTrue(runCatching { session.decide(system, screen, null) }.isFailure)
        assertEquals(1, probe.managedChoices.size)
        assertTrue(probe.directRoutes.isEmpty() && probe.meteredRoutes.isEmpty())
        assertEquals(Service.DISPLAY_MODEL, session.open())
        assertTrue(session.supportsImage)
    }

    @Test fun charityAndTrialMeterExclusivelyAndCannotFallThroughToByok() = runBlocking {
        val charity = byok.copy(baseUrl = "https://charity.example.invalid/v1", apiKey = "synthetic-charity-key",
            model = "deepseek-flash", isBuiltInCharity = true, suppressCloudFallback = false)
        val trial = TrialState(gatewayUrl = "https://trial.example.invalid", signedIn = true,
            uid = "A", sessionToken = "synthetic-trial-token", remainingYuan = "1.00")
        val gateway = charity.copy(baseUrl = trial.gatewayUrl + "/v2/trial/v1", apiKey = trial.sessionToken,
            isBuiltInCharity = false, suppressCloudFallback = true)
        var active = Selection(selected(charity), primary = byok)
        val probe = Probe()
        val session = UniversalSkydiveModelSession({ active }, probe)
        assertNotNull(session.open())
        assertTrue(session.supportsImage)
        assertStreams(session)
        active = Selection(selected(charity), primary = byok, spentYuan = SolNextApp.BUILTIN_CHARITY_GRANT_YUAN)
        assertFalse(session.current())
        assertNull(session.open())
        active = Selection(selected(byok), primary = byok, trial = trial, explicitCharity = true)
        assertNotNull(session.open())
        assertStreams(session)
        assertEquals(listOf(charity.copy(suppressCloudFallback = true), gateway), probe.meteredRoutes)
        for (messages in probe.meteredMessages) {
            assertEquals(
                listOf(ChatMessage("system", system), ChatMessage("user", screen, imageBase64Png = jpeg, imageMime = "image/jpeg")),
                messages,
            )
            assertClean(messages)
            assertFalse(charity.apiKey in messages.toString() || trial.sessionToken in messages.toString())
        }
        for (state in listOf(trial.copy(remainingYuan = "0.00"), trial.copy(shadowReviewPending = true),
            trial.copy(explicitlySignedOut = true), trial.copy(signedIn = false), null)) {
            active = Selection(selected(byok), primary = byok, trial = state, explicitCharity = true)
            assertFalse(session.current())
            assertNull(session.open())
        }
        active = Selection(selected(gateway.copy(apiKey = byok.apiKey)), trial = trial)
        assertNull(session.open())
        assertTrue(probe.directRoutes.isEmpty() && probe.managedChoices.isEmpty())
        assertEquals(2, probe.meteredRoutes.size)
    }

    @Test fun keylessHttpDowngradesOnceAndCachesOnlyTheRejectedEndpointAndModel() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val base = "http://127.0.0.1:" + server.port + "/v1"
            for (code in listOf(400, 415, 422, 200)) {
                val route = ollama.copy(baseUrl = base, model = "unknown-$code")
                val probe = Probe().apply { loopback = true }
                val rejection = """{"error":{"message":"This model does not support images"}}"""
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
                    .setBody(rejection))
                repeat(2) { server.enqueueSse() }
                var richPrompts = 0
                repeat(2) { turn ->
                    val session = UniversalSkydiveModelSession({ Selection(selected(route)) }, probe)
                    assertNotNull(session.open())
                    assertEquals(turn == 0, session.supportsImage)
                    val deltas = mutableListOf<String>()
                    val reply = withTimeout(5_000) {
                        session.decide(system, "visual prompt", jpeg, { deltas += it.toString() }) {
                            richPrompts++
                            screen
                        }
                    }
                    assertEquals("WAIT", reply)
                    assertEquals(listOf("W", "WAIT"), deltas)
                    assertFalse(session.supportsImage)
                }
                assertEquals(2, richPrompts)
                assertEquals(3, probe.directRoutes.size)
                val visual = server.receivedBody()
                assertTrue(jpeg in visual && "visual prompt" in visual)
                repeat(2) { assertPrompt(server.receivedBody(), false) }
                val other = UniversalSkydiveModelSession({ Selection(selected(ollama.copy(model = route.model,
                    baseUrl = "http://localhost:" + server.port + "/v1"))) }, probe)
                assertNotNull(other.open())
                assertTrue(other.supportsImage)
            }
        }
    }

    @Test fun noThirdAttemptNoReplayAfterStreamingAndNoRetryOnAccessOrQuotaErrors() = runBlocking {
        for (code in listOf(400, 401, 402, 403, 409, 429)) {
            val route = byok.copy(model = "denied-$code")
            val probe = Probe().apply { directWire = { throw ModelServiceUnavailable.http(code) } }
            val session = UniversalSkydiveModelSession({ Selection(selected(route)) }, probe)
            assertNotNull(session.open())
            assertTrue(runCatching { session.decide(system, screen, jpeg) }.isFailure)
            assertEquals(if (code == 400) 2 else 1, probe.directRoutes.size)
            assertEquals(code != 400, session.supportsImage)
        }
        val probe = Probe().apply {
            directWire = { sse().substringBefore("\n\n") + "\n\ndata: {\"error\":{\"code\":\"unsupported_image\"}}\n\n" }
        }
        val session = UniversalSkydiveModelSession({ Selection(selected(byok.copy(model = "partial"))) }, probe)
        assertNotNull(session.open())
        val deltas = mutableListOf<String>()
        assertTrue(runCatching { session.decide(system, screen, jpeg, { deltas += it.toString() }) }.isFailure)
        assertEquals(listOf("W"), deltas)
        assertEquals(1, probe.directRoutes.size)
        assertFalse(session.supportsImage)
        probe.directWire = { sse(it) }
        assertStreams(session)
        assertEquals(2, probe.directRoutes.size)
        assertPrompt(probe.bodies.last(), false)
    }

    @Test fun currentRejectsChangedLoginAndRouteAndRebindsWithoutReplayingInFlightRequests() = runBlocking {
        var active = Selection(selected(byok), owner)
        val probe = Probe()
        val session = UniversalSkydiveModelSession({ active }, probe)
        assertNotNull(session.open())
        active = Selection(selected(byok), owner.copy())
        assertFalse(session.current())
        assertTrue(runCatching { session.decide(system, screen, null) }.isFailure)
        assertTrue(probe.directRoutes.isEmpty())
        assertNotNull(session.open())
        val switched = byok.copy(baseUrl = "https://other.example.invalid/v1", apiKey = "synthetic-replacement")
        probe.directWire = {
            active = Selection(selected(switched))
            throw ModelServiceUnavailable.http(400)
        }
        assertTrue(runCatching { session.decide(system, screen, jpeg) }.isFailure)
        assertEquals(listOf(byok), probe.directRoutes)
        assertFalse(session.current())
        assertEquals(switched.model, session.open())
        probe.directWire = { sse(it) }
        assertStreams(session)
        assertEquals(listOf(byok, switched), probe.directRoutes)
    }

    @Test fun secretsCannotReachPromptsDeltasDisplayNamesOrErrors() = runBlocking {
        val active = Selection(selected(byok, name = byok.apiKey), owner)
        val probe = Probe()
        val session = UniversalSkydiveModelSession({ active }, probe)
        assertClean(checkNotNull(session.open()), active, session)
        for (secret in listOf(byok.apiKey, owner.sessionToken)) {
            val before = probe.directRoutes.size
            val requestFailure = runCatching { session.decide(system, screen + secret, null) }.exceptionOrNull()
            assertClean(checkNotNull(requestFailure).stackTraceToString())
            assertEquals(before, probe.directRoutes.size)
            probe.directWire = { sse().replace("\"W\"", "\"$secret\"") }
            val deltas = mutableListOf<String>()
            val echo = runCatching {
                session.decide(system, screen, null, { deltas += it.toString() })
            }.exceptionOrNull()
            assertClean(checkNotNull(echo).stackTraceToString())
            assertTrue(deltas.isEmpty())
            probe.directWire = { throw IOException("private error $secret") }
            val provider = checkNotNull(runCatching { session.decide(system, screen, null) }.exceptionOrNull())
            assertClean(provider.stackTraceToString())
            assertNull(provider.cause)
        }
        probe.bodies.forEach { assertPrompt(it, false) }
        val invalid = Selection(selected(byok.copy(apiKey = owner.sessionToken)), owner)
        assertNull(UniversalSkydiveModelSession({ invalid }, probe).open())
    }

    @Test fun changingTheLiveRouteCancelsAnIdleStreamAndRequiresFreshInput() = runBlocking {
        val selection = MutableStateFlow(Selection(selected(byok), owner))
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val probe = Probe()
        val transport = object : Transport by probe {
            override suspend fun direct(route: PrimaryRouteSnapshot, encoded: String, secrets: List<String>,
                onDelta: ((CharSequence) -> Unit)?, current: () -> Boolean): String {
                if (route == ollama) return probe.direct(route, encoded, secrets, onDelta, current)
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        val session = UniversalSkydiveModelSession({ selection.value }, transport, listOf(selection))
        assertEquals(byok.model, session.open())
        val request = async { runCatching { session.decide(system, screen, jpeg) } }
        withTimeout(5_000) {
            entered.await()
            selection.value = Selection(selected(ollama))
            stopped.await()
            assertTrue(request.await().isFailure)
        }
        assertFalse(session.current())
        assertTrue(probe.directRoutes.isEmpty())
        assertEquals(ollama.model, session.open())
        assertStreams(session)
        assertEquals(listOf(ollama), probe.directRoutes)
    }
}
