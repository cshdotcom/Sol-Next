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
        assertTrue(rows.size > 1191)
        assertEquals(rows.size, rows.distinctBy { Triple(it.baseUrl, it.protocol, it.model) }.size)
        assertEquals(setOf("anthropic", "openai", "openai_responses", "gemini"), rows.map { it.protocol }.toSet())
        assertTrue(rows.any { it.baseUrl == "https://api.deepseek.com/v1" && it.model == "deepseek-flash" && it.protocol == "openai" })
        assertTrue(rows.any { it.baseUrl == "https://api.deepseek.com/anthropic/v1" && it.model == "deepseek-v4-pro" && it.protocol == "anthropic" })
        assertTrue(rows.any { it.model == "deepseek-ai/DeepSeek-V4.1-Flash-1017:baseten" })
        for (p in rows) {
            val uri = URI(p.baseUrl)
            assertTrue(p.name.isNotBlank() && p.kind.isNotBlank() && p.model.isNotBlank())
            assertTrue(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null)
            assertTrue(uri.scheme == "https" || uri.host in setOf("localhost", "127.0.0.1"))
            assertFalse(SolCcSwitchStore.isPlaceholderEndpoint(p.baseUrl))
            assertEquals(p.protocol, SolProviderGateway.normalizeProtocol(p.protocol))
            assertEquals(p.baseUrl, SolProviderGateway.normalizeGatewayBaseUrl(p.baseUrl))
            assertEquals(p.model, SolProviderGateway.enforceDeepSeekV41Flash(p.model, p.baseUrl))
            assertTrue(p.sourceClients.all { it in KNOWN_CLIENTS })
            assertTrue(p.searchAliases.all { it.isNotBlank() && it.length < 256 })
            assertTrue(p.modelAliases.all { it.isNotBlank() && it.length < 128 })
            assertTrue(p.modelMetadata.contextWindow == null || p.modelMetadata.contextWindow > 0)
            assertTrue(p.modelMetadata.maxOutputTokens == null || p.modelMetadata.maxOutputTokens > 0)
            if (p.protocol.startsWith("openai")) {
                assertEquals(p.baseUrl, SolEmbeddedAgentRuntime.normalizeBaseUrl(p.baseUrl))
            }
        }
        assertTrue(rows.all { it.sourceClients.isNotEmpty() })
        assertTrue(rows.any { "gemini" in it.sourceClients })
        for (client in listOf("dsh", "kimi", "omp", "qoder", "workbuddy")) {
            assertTrue(rows.any { client in it.sourceClients })
        }
        assertTrue(rows.any { it.searchAliases.any { alias -> "spark" in alias } })
        assertTrue(rows.any { it.modelMetadata.contextWindow != null && it.modelMetadata.inputModalities.isNotEmpty() })
    }

    @Test fun oldPresetRowsRemainReadableWithNewOptionalMetadata() {
        val rows = SolCcSwitchPresets.decode(
            """[{"name":"OpenAI","kind":"openai","baseUrl":"https://api.openai.com/v1","protocol":"openai","model":"gpt-example"}]""",
        )
        assertEquals(1, rows.size)
        assertTrue(rows.single().sourceClients.isEmpty())
        assertTrue(rows.single().searchAliases.isEmpty())
        assertEquals(SolCcSwitchPresets.ModelMetadata(), rows.single().modelMetadata)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFieldsOutsideThePublicSchema() {
        SolCcSwitchPresets.decode(
            """[{"name":"a","kind":"custom","baseUrl":"https://api.openai.com/v1","protocol":"openai","model":"a","auth":{}}]""",
        )
    }

    private companion object {
        val KNOWN_CLIENTS = setOf(
            "codex", "grok-build", "copilot", "pi", "workbuddy", "openclaw", "mcode",
            "hermes", "opencode", "zcode", "codebuddy", "claude", "claude-desktop", "gemini",
            "dsh", "kimi", "omp", "qoder",
        )
    }
}
