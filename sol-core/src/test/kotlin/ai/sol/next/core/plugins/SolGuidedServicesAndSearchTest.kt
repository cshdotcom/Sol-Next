/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.plugins

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.settings.SolSettingsSearchIndex
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolGuidedServicesAndSearchTest {

    @Test
    fun cloudflareWorkersAiPresetAndUrlBuilderWorkCleanly() {
        val preset = SolProviderGateway.PRESETS.firstOrNull { it.id == "cloudflare_workers_ai" }
        assertTrue("Cloudflare Workers AI preset must exist", preset != null)
        assertEquals("@cf/meta/llama-3.3-70b-instruct-fp8-fast", preset!!.defaultModel)

        val builtFromId = SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl("abc123def4567890")
        assertEquals("https://api.cloudflare.com/client/v4/accounts/abc123def4567890/ai/v1", builtFromId)

        val builtFromFullUrl = SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl(
            "https://api.cloudflare.com/client/v4/accounts/abc123/ai/v1/chat/completions",
        )
        assertEquals("https://api.cloudflare.com/client/v4/accounts/abc123/ai/v1", builtFromFullUrl)

        val normalized = SolProviderGateway.normalizeGatewayBaseUrl(
            "https://api.cloudflare.com/client/v4/accounts/abc123/ai",
        )
        assertEquals("https://api.cloudflare.com/client/v4/accounts/abc123/ai/v1", normalized)
    }

    @Test
    fun remoteMcpOAuth21DiscoveryDcrPkceAndTokenExchangeWorkEndToEnd() = runBlocking {
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val base = srv.url("").toString().trimEnd('/')
                return when {
                    path == "/mcp" -> MockResponse()
                        .setResponseCode(401)
                        .addHeader("WWW-Authenticate", """Bearer resource_metadata="$base/.well-known/oauth-protected-resource"""")
                    path == "/.well-known/oauth-protected-resource" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"resource":"$base/mcp","authorization_servers":["$base"]}""")
                    path == "/.well-known/oauth-authorization-server" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """{
                                "issuer":"$base",
                                "authorization_endpoint":"$base/oauth/authorize",
                                "token_endpoint":"$base/oauth/token",
                                "registration_endpoint":"$base/oauth/register"
                            }""".trimIndent(),
                        )
                    path == "/oauth/register" -> MockResponse()
                        .setResponseCode(201)
                        .setBody("""{"client_id":"sol_dcr_client_01"}""")
                    path == "/oauth/token" -> {
                        val body = request.body.readUtf8()
                        assertTrue("Token exchange must include PKCE code_verifier", body.contains("code_verifier="))
                        assertTrue("Token exchange must include client_id", body.contains("client_id=sol_dcr_client_01"))
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"access_token":"mcp_live_token_xyz","token_type":"Bearer"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val mcpUrl = srv.url("/mcp").toString()
            val mockService = SolGuidedServiceCatalog.findById("notion_mcp")!!.copy(endpointUrl = mcpUrl)
            val client = OkHttpClient()

            val start = SolRemoteMcpOAuthClient.discoverAndPrepareAuthorization(mockService, client = client)
            assertTrue("OAuth discovery + DCR should succeed: ${start.message}", start.ok)
            assertTrue(start.authorizationUrl.contains("client_id=sol_dcr_client_01"))
            assertTrue(start.authorizationUrl.contains("code_challenge_method=S256"))
            assertTrue(start.state.isNotBlank())

            val callback = SolRemoteMcpOAuthClient.exchangeAuthorizationCode(
                code = "auth_code_999",
                state = start.state,
                client = client,
            )
            assertTrue("Token exchange must succeed: ${callback.message}", callback.ok)
            assertEquals("mcp_live_token_xyz", callback.accessToken)
            assertEquals("Notion", callback.serviceName)

            // Replay protection: reusing the same state must be rejected!
            val replay = SolRemoteMcpOAuthClient.exchangeAuthorizationCode(
                code = "auth_code_999",
                state = start.state,
                client = client,
            )
            assertFalse("Single-use OAuth state must reject replay", replay.ok)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun settingsSearchIndexFindsConcreteItemsAcrossAllPages() {
        val cfHits = SolSettingsSearchIndex.search("Cloudflare")
        assertTrue(cfHits.any { it.id == "cloudflare_workers_ai" && it.targetSheet == "guided_services" && it.targetSubHighlightId == "cloudflare_workers_ai" })

        val notionHits = SolSettingsSearchIndex.search("Notion")
        assertTrue(notionHits.any { it.id == "guided_notion" && it.targetSheet == "guided_services" && it.targetSubHighlightId == "notion_mcp" })

        val sentryHits = SolSettingsSearchIndex.search("Sentry")
        assertTrue(sentryHits.any { it.id == "guided_sentry" && it.targetSubHighlightId == "sentry_mcp" })

        val otaHits = SolSettingsSearchIndex.search("自动更新")
        assertTrue(otaHits.any { it.id == "appearance_ota_update" && it.targetSheet == "appearance" && it.targetSubHighlightId == "sub_ota_update" })

        val imeHits = SolSettingsSearchIndex.search("豆包")
        assertTrue(imeHits.any { it.id == "execution_vdisplay" && it.targetSheet == "execution" })

        val langHits = SolSettingsSearchIndex.search("多语言")
        assertTrue(langHits.any { it.id == "appearance_language" && it.targetSubHighlightId == "sub_language" })

        assertTrue(SolSettingsSearchIndex.search("   ").isEmpty())
    }
}
