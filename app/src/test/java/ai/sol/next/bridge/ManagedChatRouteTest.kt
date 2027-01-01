// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.auth.ModelServiceSelection
import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolProviderGateway
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ManagedChatRouteTest {
    private fun session() = SolEmbeddedAgentRuntime.WebSession(
        emptyMap(), emptyList(), Service.CLI_MODEL, File("."),
    ) {}

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun warmTicketOnceInBackgroundWithBoundedLifetime() = runTest {
        val session = session()
        var calls = 0
        var cancelled = false
        repeat(2) {
            session.warmTicket(this) {
                calls++
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        assertEquals(0, calls)
        testScheduler.runCurrent()
        assertEquals(1, calls)
        testScheduler.advanceTimeBy(1_999)
        assertFalse(cancelled)
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertTrue(cancelled)
        session.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun closeCancelsWarmupAndFailureNeverTriggersReplay() = runTest {
        var calls = 0
        var stopped = false
        val active = session()
        active.warmTicket(this) {
            calls++
            try { awaitCancellation() } finally { stopped = true }
        }
        testScheduler.runCurrent()
        active.close()
        testScheduler.runCurrent()
        assertTrue(stopped)
        val closed = session()
        closed.close()
        closed.warmTicket(this) { calls++ }
        val failed = session()
        failed.warmTicket(this) { calls++; throw IOException() }
        testScheduler.advanceUntilIdle()
        assertEquals(2, calls)
        failed.close()
    }

    @Test fun serviceRouteNeverUsesByokAndDoesNotProbeResponses() {
        val route = ManagedChatRoute.snapshot()
        assertTrue(route.suppressCloudFallback && route.apiKey.isEmpty())
        assertFalse(route.allowKeylessLocal)
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        assertEquals("deepseek-v4.1-flash-1214", route.model)
        assertTrue(SolProviderGateway.isDeepSeekV41Flash(route.model))
        assertFalse(SolProviderGateway.isAllowedDeepSeekModel("deepseek-v4-pro", isBuiltInCharity = true))
        assertTrue(SolProviderGateway.isAllowedDeepSeekModel("deepseek-v4-pro"))
        assertEquals(Service.chatUrl.toString(), route.baseUrl + "/chat/completions")
    }

    @Test fun identityAndPricesAreNeverTakenFromAPrompt() {
        val base = Json.parseToJsonElement("""{"model":"stale","token":"discard","base_url":"https://example.invalid/","input":"hello"}""").jsonObject
        val p = ManagedChatRoute.payload(base,"high")
        assertEquals(JsonPrimitive("go-assistant"), p["model"])
        assertEquals(JsonPrimitive(true), p["stream"])
        assertEquals(JsonPrimitive("high"), p["reasoning_effort"])
        assertFalse("base_url" in p || "token" in p)
        assertTrue("messages" in p)
        for (effort in listOf("low","medium","high")) {
            val r = JsonObject(base + ("reasoning" to buildJsonObject { put("effort",effort) }))
            assertEquals(JsonPrimitive(effort),ManagedChatRoute.payload(r,"high")["reasoning_effort"])
        }
    }

    @Test fun selectedAliasPinsTheRouteAndRetainsTextToolsWithoutAcceptingModelOverrides() {
        val choice = ModelServiceSelection("A", 42, "go-glm-5.3-flash", "GLM 5.3 Flash")
        val snapshot = ManagedChatRoute.snapshot(choice)
        assertEquals(choice.model, snapshot.model)
        assertTrue(snapshot.suppressCloudFallback && snapshot.apiKey.isEmpty() && !snapshot.allowKeylessLocal)
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(snapshot))
        val candidate = CandidateModel(ManagedChatRoute.profile(choice), choice.displayName,
            snapshot.baseUrl, snapshot.model, snapshot.apiKey, snapshot.protocol)
        val route = SelectedBuilderRoute(candidate, snapshot, "high", false, 100)
        assertTrue(ManagedChatRoute.matches(route, choice))
        assertFalse(ManagedChatRoute.matches(route, ModelServiceSelection("A", 42)))
        assertFalse(ManagedChatRoute.isManaged(route.copy(routeSnapshot = snapshot.copy(baseUrl = "https://example.invalid"))))
        assertFalse(ManagedChatRoute.matches(route.copy(
            candidate = candidate.copy(modelId = Service.CLI_MODEL), routeSnapshot = ManagedChatRoute.snapshot(),
        ), choice))
        assertEquals(choice.displayName, MobileComputerUseShare.LiveConsent(route).label)
        assertTrue(SharedScreenReaction.supported(route))
        assertFalse(SharedScreenReaction.supportsImages(route))
        assertEquals("glm-5.3-flash", ManagedChatRoute.capabilityModel(route))
        val request = Json.parseToJsonElement("""
            {"model":"go-assistant","input":"hello","reasoning":{"effort":"none"},
             "tools":[{"type":"function","name":"inspect","parameters":{"type":"object"}}]}
        """).jsonObject
        val wire = ManagedChatRoute.payload(request, "high", choice.cliModel)
        assertEquals(JsonPrimitive(choice.model), wire["model"])
        assertEquals(JsonPrimitive("none"), wire["reasoning_effort"])
        assertEquals(JsonPrimitive(true), wire["stream"])
        assertEquals(JsonPrimitive("inspect"), wire.getValue("tools").jsonArray.single()
            .jsonObject.getValue("function").jsonObject["name"])
        assertThrows(IllegalArgumentException::class.java) {
            ManagedChatRoute.payload(request, "high", "unrelated-provider")
        }
    }
}
