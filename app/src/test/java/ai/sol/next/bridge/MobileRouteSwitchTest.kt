// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.CodexMobileHost.RouteChange
import ai.sol.next.bridge.CodexMobileHost.routeChange
import ai.sol.next.bridge.SolAndroidWorkbenchRuntime.ConfiguredChatRoute
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MobileRouteSwitchTest {
    private fun route(
        model: String, primary: Boolean = false, key: String = "initial", id: String = model,
        base: String = "https://example.invalid/v1", protocol: String = "openai_chat",
    ): ConfiguredChatRoute {
        val card = if (primary) "active" else "cc:$id"
        val selected = SelectedBuilderRoute(
            CandidateModel(card, model, base, model, key, protocol),
            PrimaryRouteSnapshot(base, key, model, protocol, suppressCloudFallback = primary),
            "high", false, 100,
        )
        return ConfiguredChatRoute(card, model, model, selected, primary, false)
    }

    private fun target(model: String = "b", key: String = "initial"): MobileRouteSwitch.Candidate {
        val row = route(model, true, key)
        return MobileRouteSwitch.Candidate(
            MobileRouteSwitch.Identity(model, byteArrayOf(3), byteArrayOf(4)),
            row.selected, mapOf(model to row), "cc:$model", "high",
        )
    }

    @Test fun promotionAndCredentialRotationKeepStableBindings() {
        val loaded = MobileRouteSwitch.bindings(mapOf("a" to route("a", true), "b" to route("b")), "cc:a")
        assertNotNull(loaded)
        assertEquals(loaded, MobileRouteSwitch.bindings(mapOf(
            "b" to route("b", true, "rotated"), "a" to route("a")), "cc:b"))
        assertEquals(loaded, MobileRouteSwitch.bindings(mapOf(
            "a" to route("a", true, "rotated"), "b" to route("b")), "cc:a"))
        val incoming = route("b", true)
        for (changed in listOf(
            route("b", true, base = "https://other.invalid"),
            route("b", true, protocol = "anthropic"),
            incoming.copy(modelMetadata = ModelMetadata("b", inputModalities = listOf("image"))),
            incoming.copy(selected = incoming.selected.copy(effort = "low")),
            incoming.copy(isManaged = true),
        )) assertNotEquals(loaded, MobileRouteSwitch.bindings(mapOf("a" to route("a"), "b" to changed), "cc:b"))
        assertNotEquals(loaded, MobileRouteSwitch.bindings(mapOf("a" to route("a"), "b" to incoming), "cc:other"))
        assertNotEquals(loaded, MobileRouteSwitch.bindings(mapOf("b" to incoming), "cc:b"))
    }

    @Test fun aliasesCannotChangeProviderWhenPrimaryMoves() {
        val old = MobileRouteSwitch.bindings(mapOf(
            "a" to route("a", true),
            "a@2" to route("a", id = "other").copy(catalogSlug = "a@2"),
        ), "cc:first")
        assertNotNull(old)
        assertNull(MobileRouteSwitch.bindings(mapOf("a" to route("a", true)),
            "cc:" + ai.sol.next.auth.SolTrialGatewayClient.TRIAL_PROFILE_ID))
        assertNotEquals(old, MobileRouteSwitch.bindings(mapOf(
            "a" to route("a", true),
            "a@2" to route("a", id = "first").copy(catalogSlug = "a@2"),
        ), "cc:other"))
        assertNull(MobileRouteSwitch.bindings(mapOf("a" to route("a", true),
            "b" to route("b", id = "first")), "cc:first"))
        assertNull(MobileRouteSwitch.bindings(mapOf("a" to route("a", true,
            base = "https://api.openai.com/v1", protocol = "openai")), "cc:first"))
    }

    @Test fun onlyExplicitlyAdvertisedCliLevelsCanBeProposed() {
        fun entry(model: String, level: String, offered: String) = """
            {"slug":"$model","default_reasoning_level":"$level","supported_reasoning_levels":[{"effort":"$offered"}]}
        """
        val rows = listOf(entry("a","xhigh","xhigh"), entry("b","off","off"), entry("c","high","none"),
            entry("d","none","none"), entry("e","super","super"), entry("astra","max","max"),
            entry("unsupported","max","xhigh"), entry("speed","fast","fast"),
            entry("priority","priority","priority"), entry("agent","ultra","ultra"),
            entry("durable","persistent","persistent"))
        val defaults = MobileRouteSwitch.defaultEfforts("""{"models":[${rows.joinToString(",")}]}""")
        assertEquals(mapOf("a" to "xhigh", "d" to "none", "astra" to "max"), defaults)
    }

    @Test fun onlyLatestRendererAcknowledgementCanCommitAndUpdateTheSameEndpoint() {
        var published = 0
        val gate = MobileRouteSwitch({ true }, { target() }, { published++; true })
        val endpoint = CodexMobileHost.Endpoint(1234, "unique", "a", File("."),
            byteArrayOf(2), selectionFingerprint = byteArrayOf(1), switch = gate)
        assertEquals(RouteChange.NONE, endpoint.routeChange(byteArrayOf(1), byteArrayOf(2)))
        assertEquals("b", gate.prepare())
        val stale = requireNotNull(endpoint.pendingSwitchId)
        assertEquals("b", gate.prepare())
        val id = requireNotNull(endpoint.pendingSwitchId)
        assertNotEquals(stale, id)
        assertEquals("a", endpoint.model)
        assertEquals("high", endpoint.pendingEffort)
        assertFalse(gate.commit("b", stale))
        assertFalse(gate.commit("a", id))
        assertTrue(gate.blocked)
        assertEquals(RouteChange.REQUIRED, endpoint.routeChange(byteArrayOf(1), byteArrayOf(2)))
        assertTrue(gate.commit("b", id))
        assertFalse(gate.commit("b", id))
        assertFalse(gate.blocked)
        assertEquals(1, published)
        assertEquals("b", endpoint.model)
        assertEquals("http://127.0.0.1:1234/#session=unique", endpoint.entry)
        assertNull(endpoint.pendingSwitchId)
        assertNull(endpoint.pendingEffort)
        assertEquals(RouteChange.NONE, endpoint.routeChange(byteArrayOf(3), byteArrayOf(4)))
        assertEquals(RouteChange.OPTIONAL, endpoint.routeChange(byteArrayOf(3), byteArrayOf(2)))
        assertEquals(RouteChange.REQUIRED, endpoint.routeChange(byteArrayOf(1), byteArrayOf(2)))
    }

    @Test fun configurationChangesOrBusyWorkBetweenPhasesPreventPublishing() {
        var current: MobileRouteSwitch.Candidate? = target()
        var idle = false
        val gate = MobileRouteSwitch({ idle }, { current }, { fail("must not publish"); false })
        assertNull(gate.prepare())
        assertFalse(gate.blocked)
        idle = true
        for (replacement in listOf(target(key = "different"), target("c"), null)) {
            current = target()
            assertEquals("b", gate.prepare())
            val id = requireNotNull(gate.pendingId)
            current = replacement
            assertFalse(gate.commit("b", id))
            assertTrue(gate.blocked)
            current = target()
            assertFalse(gate.commit("b", id))
        }
        assertEquals("b", gate.prepare())
        idle = false
        assertFalse(gate.commit("b", requireNotNull(gate.pendingId)))
        assertTrue(gate.blocked)
        assertNull(gate.applied)
    }

    @Test fun stoppedTurnCanDrainWithoutRestartOrPrematurePublication() = runBlocking {
        var outstanding = 1
        var count = 0
        val gate = MobileRouteSwitch({ outstanding == 0 }, { target() }, { count++; true },
            draining = { outstanding > 0 })
        val work = async(start = CoroutineStart.UNDISPATCHED) {
            if (gate.awaitDrain { true }) gate.prepare() else null
        }
        assertFalse(work.isCompleted)
        assertFalse(gate.blocked)
        assertNull(gate.pendingId)
        outstanding = 0
        assertEquals("b", withTimeout(2_000) { work.await() })
        assertEquals(0, count)
        assertTrue(gate.commit("b", requireNotNull(gate.pendingId)))
        assertEquals(1, count)
    }

    @Test fun changedOwnerAndCancelledDrainCannotStageAProposal() = runBlocking {
        var sameOwner = true
        var busy = true
        val gate = MobileRouteSwitch({ !busy }, { target() }, { fail("must not publish"); false },
            draining = { busy })
        val first = async(start = CoroutineStart.UNDISPATCHED) { gate.awaitDrain { sameOwner } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { gate.awaitDrain { true } }
        second.cancelAndJoin()
        sameOwner = false
        busy = false
        assertFalse(withTimeout(2_000) { first.await() })
        assertTrue(second.isCancelled)
        assertFalse(gate.blocked)
        assertNull(gate.pendingId)
    }

    @Test fun failedAtomicSwapCannotReopenAdmission() {
        val gate = MobileRouteSwitch({ true }, { target() }, { false })
        gate.prepare()
        assertFalse(gate.commit("b", requireNotNull(gate.pendingId)))
        assertTrue(gate.blocked)
        assertNull(gate.applied)
    }
}
