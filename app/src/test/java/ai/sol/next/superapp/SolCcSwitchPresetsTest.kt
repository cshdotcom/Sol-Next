// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.core.net.SolProviderGateway
import java.io.File
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class SolCcSwitchPresetsTest {
    @Test fun pinnedCatalogSurvivesAndroidRouteNormalization() {
        val path = "src/codexMobile/assets/solnext-models/cc-switch-presets.json"
        val asset = listOf(File(path), File("app", path)).first { it.isFile }
        val rows = SolCcSwitchPresets.decode(asset.readText())
        assertEquals(1191, rows.size)
        assertEquals(rows.size, rows.distinctBy { Triple(it.baseUrl, it.protocol, it.model) }.size)
        assertEquals(setOf("anthropic", "openai", "openai_responses", "gemini"), rows.map { it.protocol }.toSet())
        assertTrue(rows.any { it.baseUrl == "https://api.deepseek.com/v1" && it.model == "deepseek-flash" && it.protocol == "openai" })
        for (p in rows) {
            val uri = URI(p.baseUrl)
            assertTrue(p.name.isNotBlank() && p.kind.isNotBlank() && p.model.isNotBlank())
            assertTrue(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null)
            assertTrue(uri.scheme == "https" || uri.host in setOf("localhost", "127.0.0.1"))
            assertFalse(SolCcSwitchStore.isPlaceholderEndpoint(p.baseUrl))
            assertEquals(p.protocol, SolProviderGateway.normalizeProtocol(p.protocol))
            assertEquals(p.baseUrl, SolProviderGateway.normalizeGatewayBaseUrl(p.baseUrl))
            assertEquals(p.model, SolProviderGateway.enforceDeepSeekV41Flash(p.model, p.baseUrl))
            if (p.protocol.startsWith("openai")) {
                assertEquals(p.baseUrl, SolEmbeddedAgentRuntime.normalizeBaseUrl(p.baseUrl))
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFieldsOutsideThePublicSchema() {
        SolCcSwitchPresets.decode(
            """[{"name":"a","kind":"custom","baseUrl":"https://api.openai.com/v1","protocol":"openai","model":"a","auth":{}}]""",
        )
    }
}
