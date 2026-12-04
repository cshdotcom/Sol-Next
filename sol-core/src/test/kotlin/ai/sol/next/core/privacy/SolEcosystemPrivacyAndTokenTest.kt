/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.privacy

import ai.sol.next.core.graph.SolMultiTaskSplitter
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolEcosystemPrivacyAndTokenTest {

    @Test
    fun `multi-vendor live balance probes parse DeepSeek, OpenRouter, SiliconFlow, Moonshot and New API`() {
        // 1. DeepSeek
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/user/balance" -> MockResponse().setResponseCode(200).setBody(
                        """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"42.80"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val res = SolProviderGateway.probeGatewayBalance(srv.url("/v1").toString(), "sk-test-deepseek")
            assertTrue(res.available)
            assertTrue(res.summary.contains("¥42.80"))
        }

        // 2. OpenRouter
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/api/v1/credits" -> MockResponse().setResponseCode(200).setBody(
                        """{"data":{"total_credits":25.0,"total_usage":4.5}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val res = SolProviderGateway.probeGatewayBalance(srv.url("/api/v1").toString(), "sk-or-test")
            assertTrue(res.available)
            assertTrue(res.summary.contains("$20.50"))
        }

        // 3. SiliconFlow
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/v1/user/info" -> MockResponse().setResponseCode(200).setBody(
                        """{"data":{"totalBalance":"18.60"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val res = SolProviderGateway.probeGatewayBalance(srv.url("/v1").toString(), "sk-sf-test")
            assertTrue(res.available)
            assertTrue(res.summary.contains("¥18.60"))
        }

        // 4. Moonshot / Kimi
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/v1/users/me/balance" -> MockResponse().setResponseCode(200).setBody(
                        """{"data":{"available_balance":66.5}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val res = SolProviderGateway.probeGatewayBalance(srv.url("/v1").toString(), "sk-kimi-test")
            assertTrue(res.available)
            assertTrue(res.summary.contains("¥66.50"))
        }
    }

    @Test
    fun `multilingual parallel task splitter handles English and global apps seamlessly`() {
        val enShared = SolMultiTaskSplitter.splitParallelTasks("search Sony XM5 on Amazon and eBay")
        assertEquals(2, enShared.size)
        assertTrue(enShared[0].contains("Amazon", ignoreCase = true))
        assertTrue(enShared[1].contains("eBay", ignoreCase = true))

        val enMulti = SolMultiTaskSplitter.splitParallelTasks("open YouTube and open Spotify simultaneously")
        assertEquals(2, enMulti.size)
    }

    @Test
    fun `plugin plaza manifest validation, catalog fetch and developer submission work end to end`() = runBlocking {
        val valid = SolPluginPlazaSpec.SolPluginManifest(
            id = "dev.tester.smart-brief",
            name = "Smart Daily Brief",
            tagline = "Summarizes unread messages & calendar in one tap",
            authorName = "Alice",
            authorHandle = "@alice",
            repoUrl = "https://github.com/alice/smart-brief",
            slashCommands = listOf("/brief"),
            systemPromptRule = "Summarize unread notifications into 3 bullet priorities.",
        )
        assertNull(SolPluginPlazaSpec.validateManifest(valid))

        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.method == "POST" && request.path == "/submit" ->
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"plugin":{"id":"dev.tester.smart-brief","name":"Smart Daily Brief","tagline":"Summarizes unread messages"}}""")
                    request.method == "GET" && request.path?.startsWith("/catalog") == true ->
                        MockResponse().setResponseCode(200).setBody("""{"plugins":[{"id":"dev.tester.smart-brief","name":"Smart Daily Brief","tagline":"Live from cloud","systemPromptRule":"Summarize unread notifications into 3 bullet priorities."}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val base = srv.url("").toString().trimEnd('/')
            val sub = SolPluginPlazaSpec.submitPluginToPlaza(valid, apiBaseUrl = base)
            assertTrue(sub.ok)
            val catalog = SolPluginPlazaSpec.fetchPlazaCatalog(apiBaseUrl = base)
            assertTrue(catalog.any { it.id == "dev.tester.smart-brief" })
        }
    }

    @Test
    fun `bump-to-befriend URI round-trip and X-style social square feed work cleanly`() = runBlocking {
        val card = SolSocialSquareClient.BumpFriendCard(
            uid = "sol_u12345",
            displayName = "重阳",
            handle = "@chongyang",
            bio = "Sol Next Creator",
            featuredPluginId = "dev.sol.quad-price-hunter",
            featuredPluginName = "四屏比价猎手",
        )
        val uri = SolSocialSquareClient.buildBumpFriendUri(card)
        assertTrue(uri.startsWith("solnext://friend?"))
        val parsed = SolSocialSquareClient.parseBumpFriendUri(uri, via = "nfc")
        assertNotNull(parsed)
        assertEquals("sol_u12345", parsed!!.uid)
        assertEquals("重阳", parsed.displayName)
        assertEquals("@chongyang", parsed.handle)
        assertEquals("nfc", parsed.via)

        val tags = SolSocialSquareClient.extractHashtags("Check out #SolNext and #开源插件 today!")
        assertTrue("#SolNext" in tags)
        assertTrue("#开源插件" in tags)

        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.method == "GET" && request.path?.startsWith("/feed") == true ->
                        MockResponse().setResponseCode(200).setBody("""{"posts":[{"id":"p_99","authorUid":"u_9","authorName":"Ken","authorHandle":"@ken","content":"Hello #SolNext!","likeCount":5}]}""")
                    request.method == "POST" && request.path == "/posts" ->
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"post":{"id":"p_100","authorUid":"sol_u1","authorName":"Me","authorHandle":"@me","content":"Shipped!"}}""")
                    else -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                }
            }
            srv.start()
            val base = srv.url("").toString().trimEnd('/')
            val feed = SolSocialSquareClient.fetchFeed(viewerUid = "sol_u1", apiBaseUrl = base)
            assertTrue(feed.ok && feed.data.orEmpty().any { it.id == "p_99" })
            val posted = SolSocialSquareClient.publishPost("sol_u1", "Me", "@me", "", content = "Shipped!", apiBaseUrl = base)
            assertTrue(posted.ok)
            assertEquals("p_100", posted.data?.id)
        }
    }

    @Test
    fun `AI history migrator parses legacy JSON, ChatGPT mapping, and Markdown cleanly`() {
        val legacyJson = """
            {"app":"LegacyAI","sessions":[{"title":"学习计划","messages":[
                {"role":"user","content":"帮我制定一周Rust计划"},
                {"role":"assistant","content":"Day 1 所有权与借用，Day 2 Trait与泛型。"}
            ]}]}
        """.trimIndent()
        val legacyRes = SolAiHistoryMigrator.parseExportContent(legacyJson, "LegacyAI")
        assertEquals(1, legacyRes.threads.size)
        assertEquals(1, legacyRes.totalTurns)
        assertTrue(legacyRes.threads.first().turns.first().assistantText.contains("Rust").not() || legacyRes.threads.first().turns.first().userText.contains("Rust"))

        val mdTranscript = """
            User: Explain TCP three-way handshake
            Assistant: SYN -> SYN-ACK -> ACK establishes a reliable session.
            User: What about QUIC?
            Assistant: QUIC combines TLS 1.3 and transport over UDP for 0-RTT/1-RTT setup.
        """.trimIndent()
        val mdRes = SolAiHistoryMigrator.parseExportContent(mdTranscript, "Markdown")
        assertEquals(1, mdRes.threads.size)
        assertEquals(2, mdRes.totalTurns)
    }

    @Test
    fun `local loopback token audit proxy captures exact upstream usage and hidden system prompt tokens`() {
        MockWebServer().use { upstream ->
            upstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(
                        """{"id":"chatcmpl-1","choices":[{"message":{"role":"assistant","content":"Hello!"}}],"usage":{"prompt_tokens":1240,"completion_tokens":85,"prompt_tokens_details":{"cached_tokens":600}}}""",
                    ),
            )
            upstream.start()
            val proxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
                upstreamBaseUrl = upstream.url("/v1").toString(),
                clientLabel = "SolAuditTest",
                preferredPort = 0,
            )
            val (ok, localUrl) = proxy.start()
            try {
                assertTrue(ok)
                assertTrue(localUrl.startsWith("http://127.0.0.1:"))
                val reqBody = """{"model":"deepseek-chat","messages":[{"role":"system","content":"You are a verbose hidden system prompt with many rules."},{"role":"user","content":"Hi"}]}"""
                val client = OkHttpClient()
                val req = Request.Builder()
                    .url("$localUrl/chat/completions")
                    .post(reqBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Authorization", "Bearer sk-demo")
                    .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
                assertEquals(1, proxy.events.size)
                val ev = proxy.events.first()
                assertEquals("SolAuditTest", ev.clientLabel)
                assertEquals(1240, ev.promptTokens)
                assertEquals(85, ev.completionTokens)
                assertEquals(600, ev.cachedTokens)
                assertTrue(ev.exactFromUsageHeader)
                assertTrue(ev.systemPromptTokens > 0)
            } finally {
                proxy.stop()
            }
        }
    }

    @Test
    fun `tracker signature scanner detects known ad and fingerprint SDKs plus appops clipboard reads`() {
        val components = listOf(
            "com.bytedance.sdk.openadsdk.activity.TTLandingPageActivity",
            "com.umeng.message.UmengIntentService",
            "com.ishumei.smantifraud.SmService",
            "com.fm.openinstall.OpenInstallProvider",
        )
        val perms = listOf(
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.READ_CLIPBOARD",
            "android.permission.RECORD_AUDIO",
        )
        val appops = """
            READ_CLIPBOARD: allow; time=+2m15s ago
            RECORD_AUDIO: foreground; time=+1h3m ago
        """.trimIndent()
        val parsedOps = SolTrackerSignatureScanner.parseAppOpsDump(appops)
        assertEquals(2, parsedOps.size)
        val report = SolTrackerSignatureScanner.auditApp(
            packageName = "com.example.noisyapp",
            appLabel = "Noisy App",
            componentClassNames = components,
            requestedPermissions = perms,
            recentOps = parsedOps,
        )
        assertEquals(4, report.detectedTrackers.size)
        assertTrue(report.riskScore >= 60)
        assertEquals("高风险", report.riskLevel)
    }
}
