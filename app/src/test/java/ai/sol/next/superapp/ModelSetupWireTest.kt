// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.VerifiedRelayRoutes
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelSetupWireTest {
    @get:Rule val temp = TemporaryFolder()
    private val route = PrimaryRouteSnapshot("https://relay.test/team/v1", "fixture-only", "vendor/Exact", "newapi")

    @Test fun learnsOnlyForTheAccountCardCredentialAndModelActuallyTested() {
        val cache = VerifiedRelayRoutes(temp.newFolder())
        val verified = ModelSetupWire(route.baseUrl, route.apiKey, route.model, Gateway.PROTO_OPENAI)
        verified.remember(cache, "owner", "card", route)
        assertEquals(Gateway.PROTO_OPENAI, cache.preference("5:ownercard", route))
        assertNull(cache.preference("5:othercard", route))
        assertNull(cache.preference("5:ownerother", route))
        assertFalse(verified.toString().contains(route.apiKey))
        for (other in listOf(route.copy(apiKey = "replacement"), route.copy(model = "vendor/exact"),
            route.copy(baseUrl = "https://relay.test/other/v1"), route.copy(protocol = Gateway.PROTO_ANTHROPIC),
            route.copy(protocol = Gateway.PROTO_GEMINI), route.copy(protocol = Gateway.PROTO_OPENAI_RESPONSES))) {
            assertFalse(verified.matches(other))
            verified.remember(cache, "owner", "card", other)
            assertNull(cache.preference("5:ownercard", other))
        }
    }

    @Test fun neverLearnsForManagedOrNativeEndpointsOrFromAnUnrelatedProtocol() {
        fun matches(route: PrimaryRouteSnapshot, wire: String = Gateway.PROTO_OPENAI) =
            ModelSetupWire(route.baseUrl, route.apiKey, route.model, wire).matches(route)
        assertFalse(matches(route.copy(isBuiltInCharity = true)))
        assertFalse(matches(route.copy(baseUrl = "https://api.openai.com/v1")))
        assertFalse(matches(route.copy(baseUrl = "https://api.solnext.app/v1/models-service/v1")))
        assertFalse(matches(route.copy(baseUrl = "https://relay.test/anthropic/v1")))
        assertFalse(matches(route, Gateway.PROTO_ANTHROPIC))
        assertTrue(matches(route.copy(protocol = Gateway.PROTO_AUTO_CHAT), Gateway.PROTO_OPENAI_RESPONSES))
    }
}
