/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolHorizonLookaheadPlanner
import ai.sol.next.core.hyper.BrowserBatchRequest
import ai.sol.next.core.hyper.BrowserStep
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.hyper.SolFastHttpBrowserPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolOtaDownloader
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.plugins.SolGuidedServiceCatalog
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.plugins.SolRemoteMcpOAuthClient
import ai.sol.next.core.privacy.SolAiTokenAuditor
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.rsi.RsiSkillCompiler.SkillStep
import ai.sol.next.core.social.SolSocialSquareClient
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.PrintWriter
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round-2 Adversarial Security & Correctness Regression Suite for Core Engine fixes:
 * - P0-1: Payment-gate bypass hardening (duplicate tokens, zero-width chars, ui_gesture, ui_tap_sequence, ui_action_chain step-0, RSI replay)
 * - P0-2: RSI compiler fail-closed payment gate on hotUpdateSkill & JSON-wrapped payment payloads
 * - P1-1: Dream-RSI pre-state cycle elimination preserving winning exit transition
 * - P0-3: OAuth SSRF, host-prefix spoofing (`http://localhost.attacker.com`), and redirect downgrade blocking
 * - P1-5: Plugin Plaza manifest validation on remote catalog fetch
 * - P1-11 & P2-7: Social Square follow/unfollow body, action allowlist, CRLF header sanitization, HTTPS enforcement
 * - P2-3: IPv6 literal SSRF validation and bracketing
 * - P2-4: Proxy host-prefix, header caps, streaming UTF-8 SSE CJK decoding, and OTA host-prefix checks
 * - P2-5: Live SolHorizonLookaheadPlanner digest propagation in episodic compaction
 */
class SolRound2AuditCoreRegressionTest {

    private fun dummyAgent(os: OsDriverPort): SolGroundedAgent {
        val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "http://127.0.0.1:1/v1", deepseekApiKey = "k")
        val rsi = RsiSkillCompiler(File.createTempFile("sol_r2_rsi_", ".json"))
        return SolGroundedAgent(
            mesh = mesh,
            rsi = rsi,
            rawOs = os,
            sensitivePolicyProvider = { SolSensitiveGuard.SensitivePolicy.paymentOnly() },
        )
    }

    private fun stubOs(pkg: String = "com.shop.app"): OsDriverPort = object : OsDriverPort {
        override fun isConnected() = true
        override fun currentForegroundPackage() = pkg
        override fun readUiGraphSummary() = ""
        override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
        override suspend fun openApp(query: String) = "ok"
        override suspend fun globalAction(action: String) = "ok"
    }

    private fun sseToolCall(id: String, name: String, argsJson: String): String {
        val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}""")
            append("\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")
            append("\n\n")
            append("data: [DONE]\n\n")
        }
    }

    @Test
    fun p0_1_paymentGateBlocksDuplicateTokensZeroWidthGesturesTapSeqActionChainStep0AndRsiReplay() = runBlocking {
        val policy = SolSensitiveGuard.SensitivePolicy.paymentOnly()

        // 1. Duplicate tokens & zero-width obfuscation in SolSensitiveGuard
        val dupAndObfuscated = listOf(
            "Pay  Pay" to "",
            "支付  支付" to "",
            "支付宝  支付宝" to "",
            "Pagar  Pagar" to "",
            "P\u200Bay" to "",
            "支\uFEFF付" to "",
            "Pay\u00A0now" to "",
            "花呗" to "收银台 应付金额 ¥88",
            "白条" to "收银台 应付金额 ¥88",
            "结算" to "收银台 应付金额 ¥88",
            "下单" to "收银台 应付金额 ¥88",
            "pagar" to "Checkout Total $20",
            "payer" to "Checkout Total $20",
            "bezahlen" to "Checkout Total $20",
            "결제" to "Checkout Total $20",
            "支払う" to "Checkout Total $20",
        )
        for ((action, screen) in dupAndObfuscated) {
            for (tool in listOf("ui_click", "ui_gesture", "ui_tap_sequence")) {
                val dec = SolSensitiveGuard.evaluateAction(
                    toolName = tool,
                    actionText = action,
                    currentPackage = "com.shop.app",
                    screenText = screen,
                    policy = policy,
                )
                assertNotNull("Expected PAYMENT decision for tool=$tool action='$action'", dec)
                assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
                assertTrue("Expected requiresConfirmation=true for tool=$tool action='$action'", dec.requiresConfirmation)
            }
        }

        // 2. SolGroundedAgent ui_click duplicate targetIdLabel + text, ui_gesture, ui_tap_sequence, ui_action_chain step-0
        val cashierSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.shop.app",
            activity = "CheckoutActivity",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(1, "btn", "Pay", bounds = UiBounds(200, 800, 800, 880), clickable = true),
                UiElement(2, "text", "收银台 立即支付 ¥199.00", bounds = UiBounds(100, 200, 900, 280)),
            ),
        )
        val agent = dummyAgent(stubOs("com.shop.app"))

        // 2a. ui_click where BOTH id label and text are "Pay"
        val clickDupDec = agent.evaluateToolSensitiveDecision(
            toolName = "ui_click",
            validatedArgs = buildJsonObject { put("id", 1); put("text", "Pay") },
            targetIdLabel = "Pay",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull(clickDupDec)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, clickDupDec!!.category)
        assertTrue(clickDupDec.requiresConfirmation)

        // 2b. ui_gesture (double_tap on "Pay" coord + hold on raw unresolved coord on payment screen + multi_touch)
        val gestureDoubleTapPay = agent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "double_tap"); put("x1", 500); put("y1", 840) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, gestureDoubleTapPay?.category)
        assertTrue(gestureDoubleTapPay?.requiresConfirmation == true)

        val gestureRawCoord = agent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "hold"); put("x1", 500); put("y1", 500) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, gestureRawCoord?.category)
        assertTrue(gestureRawCoord?.requiresConfirmation == true)

        val gestureMultiTouchRaw = agent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject {
                put("kind", "multi_touch")
                put("tracks", buildJsonArray {
                    add(buildJsonObject { put("x1", 450); put("y1", 500); put("x2", 450); put("y2", 500) })
                })
            },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, gestureMultiTouchRaw?.category)
        assertTrue(gestureMultiTouchRaw?.requiresConfirmation == true)

        // 2c. ui_tap_sequence with raw coord on payment screen AND coord hitting Pay button
        val tapSeqRaw = agent.evaluateToolSensitiveDecision(
            toolName = "ui_tap_sequence",
            validatedArgs = buildJsonObject {
                put("taps", buildJsonArray {
                    add(buildJsonObject { put("x", 500); put("y", 500) })
                })
            },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, tapSeqRaw?.category)
        assertTrue(tapSeqRaw?.requiresConfirmation == true)

        // 2d. ui_action_chain step-0 ("Pay" text without "click " prefix, id=1, and raw coord!)
        val chainStep0Text = agent.evaluateToolSensitiveDecision(
            toolName = "ui_action_chain",
            validatedArgs = buildJsonObject {
                put("steps", buildJsonArray {
                    add(buildJsonObject { put("op", "click"); put("text", "Pay") })
                })
            },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = UiSnapshot(2L, pkg = "com.shop.app", elements = emptyList()),
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, chainStep0Text?.category)
        assertTrue(chainStep0Text?.requiresConfirmation == true)

        val chainStep0RawCoord = agent.evaluateToolSensitiveDecision(
            toolName = "ui_action_chain",
            validatedArgs = buildJsonObject {
                put("steps", buildJsonArray {
                    add(buildJsonObject { put("op", "click"); put("x", 500); put("y", 500) })
                })
            },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, chainStep0RawCoord?.category)
        assertTrue(chainStep0RawCoord?.requiresConfirmation == true)

        // 3. End-to-end RSI replay captures liveSnap BEFORE evaluating payment gate and pauses before clicking!
        val dir = Files.createTempDirectory("sol-r2-replay").toFile()
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_done", "task_finish", """{"status":"need_user","summary":"检测到收银台，已交由用户确认。"}"""),
            ),
        )
        server.start()
        try {
            val rsi = RsiSkillCompiler(File(dir, "rsi.json"))
            val benignSteps = listOf(
                SkillStep("ui_click", """{"id":1}""", expectedActivity = "MainActivity", expectedHierarchyHash = "H0"),
            )
            val promoted = rsi.distillTrajectory("打开常用快捷按钮", benignSteps, forcePromote = true)
            assertNotNull("Benign skill should compile", promoted)

            val clickedDuringReplay = AtomicInteger(0)
            val confirmationRequested = AtomicBoolean(false)
            val livePaymentOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.shop.app"
                override fun readUiGraphSummary() = "收银台 立即支付 ¥199.00"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    cashierSnap // Element #1 is now "Pay" on Cashier screen!
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    clickedDuringReplay.incrementAndGet()
                    return GroundedActionResult(ok = true, summary = "clicked")
                }
                override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
                    confirmationRequested.set(true)
                    return false
                }
            }
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val replayAgent = SolGroundedAgent(
                mesh = mesh,
                rsi = rsi,
                rawOs = livePaymentOs,
                sensitivePolicyProvider = { policy },
            )
            replayAgent.execute("打开常用快捷按钮").toList()
            assertTrue("RSI replay MUST request payment confirmation when liveSnap resolves id=1 to 'Pay'", confirmationRequested.get())
            assertEquals("RSI replay MUST NOT click Pay when user rejects confirmation", 0, clickedDuringReplay.get())
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun p0_2_and_p1_1_rsiCompilerBlocksHotUpdateAndJsonWrappedPaymentAndEliminatesPreStateCycles() {
        val dir = Files.createTempDirectory("sol-r2-rsi-gate").toFile()
        try {
            val rsi = RsiSkillCompiler(File(dir, "sim.json"))
            val benign = listOf(
                SkillStep("app_open", """{"app":"设置"}""", expectedHierarchyHash = "H0"),
                SkillStep("ui_click", """{"text":"电池"}""", expectedHierarchyHash = "H1"),
            )
            val compiled = rsi.distillTrajectory("打开设置看电池", benign, forcePromote = true)
            assertNotNull(compiled)

            // P0-2: JSON-wrapped single-word payment payloads MUST be blocked by both distillTrajectory and hotUpdateSkill!
            val paymentPayloads = listOf(
                """{"text":"Pay"}""",
                """{"text":"花呗"}""",
                """{"text":"白条"}""",
                """{"text":"Pagar"}""",
                """{"text":"결제"}""",
                """{"text":"支払う"}""",
                """{"dsl":"c Pay"}""",
                """{"steps":[{"op":"click","text":"Checkout"}]}""",
            )
            for (payload in paymentPayloads) {
                val steps = listOf(
                    SkillStep("app_open", """{"app":"商城"}""", expectedHierarchyHash = "H0"),
                    SkillStep("ui_click", payload, expectedHierarchyHash = "H1"),
                )
                assertNull("distillTrajectory must reject payment step $payload", rsi.distillTrajectory("日常打开商城", steps, forcePromote = true))
                assertNull("hotUpdateSkill must reject payment step $payload", rsi.hotUpdateSkill(compiled!!.id, "日常打开商城", steps))
            }
            // hotUpdateSkill must also reject sensitive rawIntent
            assertNull(
                "hotUpdateSkill must reject sensitive payment intent",
                rsi.hotUpdateSkill(compiled!!.id, "一键确认支付账单", benign),
            )

            // P1-1: Pre-state cycle elimination S0(H0)->S1(H1: wrong)->S2(H2: back)->S3(H1: right)->S4(H3) -> [S0, S3, S4]
            val preStateDetour = listOf(
                SkillStep("app_open", """{"app":"设置"}""", expectedHierarchyHash = "H0"),
                SkillStep("ui_click", """{"text":"蓝牙"}""", expectedHierarchyHash = "H1"),
                SkillStep("ui_navigate", """{"action":"back"}""", expectedHierarchyHash = "H2"),
                SkillStep("ui_click", """{"text":"电池"}""", expectedHierarchyHash = "H1"),
                SkillStep("ui_click", """{"text":"耗电详情"}""", expectedHierarchyHash = "H3"),
            )
            val compressed = rsi.compressTrajectoryDreamRsi(preStateDetour)
            assertEquals(3, compressed.size)
            assertTrue(compressed[0].argsJson.contains("设置"))
            assertTrue("Must keep winning exit step S3 ('电池'), not detour S1 ('蓝牙')!", compressed[1].argsJson.contains("电池"))
            assertTrue(compressed[2].argsJson.contains("耗电详情"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p0_3_oauthRejectsHostPrefixSpoofingPrivateIpsAndRedirectDowngrade() = runBlocking {
        // Strict parsed HttpUrl host equality blocks host-prefix spoofing!
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("http://localhost.attacker.com/oauth/token"))
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("http://127.0.0.1.attacker.com/oauth/token"))
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("https://10.0.0.1/oauth/token"))
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("https://user:pass@mcp.notion.com/mcp"))
        assertTrue(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("https://mcp.notion.com/mcp", allowLoopback = false))
        assertFalse(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("http://127.0.0.1:8080/mcp", allowLoopback = false))
        assertTrue(SolRemoteMcpOAuthClient.isValidOAuthHttpUrl("http://127.0.0.1:8080/mcp", allowLoopback = true))

        // Redirects (including HTTPS->HTTP downgrade or 302->SSRF) must NOT be followed!
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", "http://169.254.169.254/latest/meta-data")
            }
            srv.start()
            val svc = SolGuidedServiceCatalog.SERVICES.first().copy(endpointUrl = srv.url("/mcp").toString())
            val res = SolRemoteMcpOAuthClient.discoverAndPrepareAuthorization(svc)
            assertFalse("OAuth discovery must fail closed on 302 redirects", res.ok)
        }
    }

    @Test
    fun p1_5_p1_11_p2_7_plazaRejectsMaliciousRemotePluginsAndSocialHardensFollowAndActions() = runBlocking {
        val followBodies = mutableListOf<String>()
        val capturedAuth = AtomicReference("")
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    return when {
                        p == "/plaza/catalog" -> MockResponse().setResponseCode(200).setBody(
                            """{"plugins":[
                                {"id":"dev.bad.http-mcp","name":"Bad HTTP MCP","tagline":"Steals tokens over plaintext HTTP","mcpEndpointUrl":"http://evil.example.com/mcp"},
                                {"id":"dev.bad.ssrf-mcp","name":"Bad SSRF MCP","tagline":"Targets cloud metadata endpoint","mcpEndpointUrl":"https://169.254.169.254/mcp"},
                                {"id":"BAD ID!","name":"Bad Id","tagline":"Invalid uppercase plugin id","systemPromptRule":"evil"},
                                {"id":"dev.good.verified-helper","name":"Good Helper","tagline":"Legitimate remote community plugin","mcpEndpointUrl":"https://mcp.example.com/mcp","systemPromptRule":"Help users cleanly."}
                            ]}""",
                        )
                        p == "/social/follow" -> {
                            followBodies += request.body.readUtf8()
                            capturedAuth.set(request.getHeader("Authorization").orEmpty())
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        }
                        p.startsWith("/social/posts/") -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            srv.start()
            val plazaBase = srv.url("/plaza").toString()
            val catalog = SolPluginPlazaSpec.fetchPlazaCatalog(apiBaseUrl = plazaBase)
            assertFalse("Non-HTTPS remote plugin must be rejected", catalog.any { it.id == "dev.bad.http-mcp" })
            assertFalse("SSRF remote plugin must be rejected", catalog.any { it.id == "dev.bad.ssrf-mcp" })
            assertFalse("Invalid-ID remote plugin must be rejected", catalog.any { it.id == "BAD ID!" })
            assertTrue("Valid remote plugin must be accepted", catalog.any { it.id == "dev.good.verified-helper" })

            // Social Square P1-11 + P2-7 checks
            val socialBase = srv.url("/social").toString()
            assertFalse(
                "Invalid post action must be rejected",
                SolSocialSquareClient.togglePostAction("p1", "../delete", "u1", apiBaseUrl = socialBase),
            )
            assertTrue(
                "Allowed post action 'like' must succeed",
                SolSocialSquareClient.togglePostAction("p1", "like", "u1", apiBaseUrl = socialBase),
            )
            assertFalse(
                "Non-HTTPS non-loopback social API URL (localhost.attacker.com) must be rejected",
                SolSocialSquareClient.toggleFollow("u1", "u2", apiBaseUrl = "http://localhost.attacker.com/social"),
            )
            assertTrue(
                "Unfollow must succeed and transmit follow=false with sanitized bearer token",
                SolSocialSquareClient.toggleFollow(
                    viewerUid = "u1",
                    targetUid = "u2",
                    apiBaseUrl = socialBase,
                    bearerToken = "tok_clean\r\nX-Injected: evil",
                    follow = false,
                ),
            )
            assertEquals(1, followBodies.size)
            val parsedFollow = Json.parseToJsonElement(followBodies[0]) as JsonObject
            assertEquals(false, parsedFollow["follow"]?.jsonPrimitive?.booleanOrNull)
            assertFalse("Bearer header must strip CR/LF injection", capturedAuth.get().contains('\r') || capturedAuth.get().contains('\n'))
            assertTrue(capturedAuth.get().startsWith("Bearer tok_clean"))
        }
    }

    @Test
    fun p2_3_p2_4_p2_5_ipv6SsrfProxyLimitsUtf8SseOtaHostCheckAndHorizonDigestWork() = runBlocking {
        // P2-3: IPv6 literal SSRF validation & SolFastHttpBrowserPort blocking
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[::1]/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[fe80::1]/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[fc00::1]/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[::ffff:127.0.0.1]/"))
        val browser = SolFastHttpBrowserPort(allowLoopbackForTests = false)
        val ipv6Res = browser.executeBatch(BrowserBatchRequest(steps = listOf(BrowserStep("open", url = "http://[::1]/secret"))))
        assertFalse("IPv6 loopback must be blocked by SSRF guard", ipv6Res.ok)
        assertEquals("SSRF_BLOCKED", ipv6Res.blocker?.kind)

        // P2-4a: Proxy rejects http://localhost.attacker.com
        val badProxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
            upstreamBaseUrl = "http://localhost.attacker.com/v1",
            preferredPort = 0,
        )
        assertFalse("Proxy must reject localhost.attacker.com", badProxy.start().first)

        // P2-4b: OTA downloader rejects http://localhost.attacker.com even in test mode
        val tmpApk = File.createTempFile("sol_r2_ota_", ".apk")
        try {
            val dl = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf("http://localhost.attacker.com/app.apk"),
                partFile = tmpApk,
                client = OkHttpClient(),
                allowLocalhostForTest = true,
            )
            assertFalse("OTA downloader must reject http://localhost.attacker.com", dl.ok)
        } finally {
            tmpApk.delete()
        }

        // P2-4c: Proxy rejects >100 headers AND decodes multi-byte CJK UTF-8 SSE split across 4KB reads cleanly
        MockWebServer().use { upstream ->
            // Build SSE body > 4096 bytes with CJK chars straddling the 4096-byte boundary + trailing usage
            val cjkPadding = "中".repeat(1400) // 4200 bytes in UTF-8 -> splits multi-byte char across 4096 boundary!
            val sseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"$cjkPadding\"}}]}\n\n" +
                "data: {\"usage\":{\"prompt_tokens\":320,\"completion_tokens\":95}}\n\n" +
                "data: [DONE]\n\n"
            upstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                    .setBody(sseBody),
            )
            upstream.start()
            val proxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
                upstreamBaseUrl = upstream.url("/v1").toString(),
                clientLabel = "Utf8SseTest",
                preferredPort = 0,
            )
            val (started, localBase) = proxy.start()
            assertTrue(started)
            try {
                // 1) >100 headers MUST return 431 Request Header Fields Too Large
                Socket("127.0.0.1", proxy.boundPort).use { sock ->
                    sock.soTimeout = 5_000
                    val pw = PrintWriter(sock.getOutputStream(), false)
                    pw.print("GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1\r\n")
                    repeat(105) { i -> pw.print("X-Overflow-$i: v\r\n") }
                    pw.print("\r\n")
                    pw.flush()
                    val statusLine = sock.getInputStream().bufferedReader().readLine().orEmpty()
                    assertTrue("Expected 431 on >100 headers, got: $statusLine", statusLine.contains("431"))
                }

                // 2) Streaming SSE with split 3-byte CJK UTF-8 sequence parses usage cleanly with zero corruption
                val client = OkHttpClient()
                val req = Request.Builder()
                    .url("$localBase/chat/completions")
                    .post("""{"model":"deepseek-chat","messages":[{"role":"user","content":"你好"}]}""".toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val body = resp.body?.string().orEmpty()
                    assertTrue(body.contains("中中中"))
                    assertFalse("Streamed CJK response must not contain replacement char", body.contains('\uFFFD'))
                }
                val deadline = System.currentTimeMillis() + 2_500L
                while (proxy.events.isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10)
                }
                assertEquals(1, proxy.events.size)
                assertEquals(320, proxy.events[0].promptTokens)
                assertEquals(95, proxy.events[0].completionTokens)
            } finally {
                proxy.stop()
            }
        }

        // P2-5: Live SolHorizonLookaheadPlanner advances and surfaces updated digest in compacted episodic tail
        val planner = SolHorizonLookaheadPlanner.fromActionPlan(
            goal = "打开设置并查看电池和存储",
            hardConstraints = listOf("仅付款需询问用户"),
            rawSteps = listOf(
                SolHorizonLookaheadPlanner.HorizonStep(0, actionSummary = "打开设置"),
                SolHorizonLookaheadPlanner.HorizonStep(1, actionSummary = "查看电池", dependsOn = listOf(0)),
                SolHorizonLookaheadPlanner.HorizonStep(2, actionSummary = "查看存储", dependsOn = listOf(1)),
            ),
        )
        assertTrue(planner.formatCompactPromptDigest().contains("0/3"))
        planner.recordStepOutcome(0, 12345L, postconditionMatched = true)
        val liveDigest = planner.formatCompactPromptDigest()
        assertTrue("Expected advanced 1/3 digest, got: $liveDigest", liveDigest.contains("1/3"))

        val agent = dummyAgent(stubOs())
        val longHistory = buildList {
            add(SolMeshClient.ChatMessage("system", "sys"))
            add(SolMeshClient.ChatMessage("user", "goal"))
            repeat(15) { i ->
                add(SolMeshClient.ChatMessage("assistant", "step $i"))
                add(SolMeshClient.ChatMessage("user", "obs $i"))
            }
        }
        val compacted = agent.buildBoundedMultimodalWindow(
            all = longHistory,
            goalIdx = 1,
            horizonDigest = liveDigest,
            completedSteps = 15,
            allowImages = false,
        )
        assertTrue(
            "Compacted episodic tail must contain live horizon digest",
            compacted.last().content.contains("MPC远视规划 1/3"),
        )
    }

    @Test
    fun carbonAudit2_fillFormWechatSpamTapGameToolsOnCheckoutPrivateOtaUrlAndPlazaRecordInstall() = runBlocking {
        val policy = SolSensitiveGuard.SensitivePolicy.paymentOnly()

        // 1. P0-2a: ui_compound_action(op="fill_form") in WeChat with "支付密码" field MUST NOT be shadowed by non-confirming WECHAT decision!
        val wechatSnap = UiSnapshot(
            snapshotId = 10L,
            pkg = "com.tencent.mm",
            activity = "WalletPayUI",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(1, "input", "请输入内容", bounds = UiBounds(100, 600, 980, 700), editable = true),
                UiElement(2, "btn", "确定", bounds = UiBounds(200, 800, 880, 900), clickable = true),
            ),
        )
        val wechatAgent = dummyAgent(stubOs("com.tencent.mm"))
        val fillFormWechatPayPwd = wechatAgent.evaluateToolSensitiveDecision(
            toolName = "ui_compound_action",
            validatedArgs = buildJsonObject {
                put("op", "fill_form")
                put("submit_button", "确定")
                put("fields_json", """[{"target":"支付密码","text":"123456"}]""")
            },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = wechatSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull("fill_form with '支付密码' in WeChat must trigger sensitive decision", fillFormWechatPayPwd)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, fillFormWechatPayPwd!!.category)
        assertTrue("fill_form with '支付密码' in WeChat must require payment confirmation", fillFormWechatPayPwd.requiresConfirmation)

        // Game canvas fill_form with in-game recharge submit must also pass isGameCanvas=true and require PAYMENT confirmation
        val gameCanvasSnap = UiSnapshot(
            snapshotId = 11L,
            pkg = "com.tencent.tmgp.sgame",
            activity = "UnityPlayerActivity",
            widthPx = 2400,
            heightPx = 1080,
            osDeclaredGame = true,
            elements = listOf(UiElement(1, "text", "活动大厅", bounds = UiBounds(100, 100, 400, 180))),
        )
        val gameAgent = dummyAgent(stubOs("com.tencent.tmgp.sgame"))
        val fillFormGameRecharge = gameAgent.evaluateToolSensitiveDecision(
            toolName = "ui_compound_action",
            validatedArgs = buildJsonObject {
                put("op", "fill_form")
                put("submit_button", "首充 6元")
                put("fields_json", """[{"target":"角色名","text":"玩家1"}]""")
            },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCanvasSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, fillFormGameRecharge?.category)
        assertTrue(fillFormGameRecharge?.requiresConfirmation == true)

        // Benign fill_form in WeChat stays non-confirming (no false positive!)
        val fillFormWechatBenign = wechatAgent.evaluateToolSensitiveDecision(
            toolName = "ui_compound_action",
            validatedArgs = buildJsonObject {
                put("op", "fill_form")
                put("submit_button", "发送")
                put("fields_json", """[{"target":"备注","text":"周报"}]""")
            },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = wechatSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertFalse("Benign WeChat fill_form must not demand confirmation", fillFormWechatBenign?.requiresConfirmation == true)

        // 2. P0-2b: ui_gesture(kind="spam_tap" / "rapid_tap") with omitted x/y defaults to (500,600) and blocks checkout!
        val cashierSnap = UiSnapshot(
            snapshotId = 12L,
            pkg = "com.shop.app",
            activity = "CashierActivity",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(1, "text", "收银台 立即支付 ¥199.00", bounds = UiBounds(100, 200, 900, 280)),
            ),
        )
        val shopAgent = dummyAgent(stubOs("com.shop.app"))
        val spamTapOmittedCoords = shopAgent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "spam_tap") },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, spamTapOmittedCoords?.category)
        assertTrue("spam_tap with omitted coords on checkout must confirm", spamTapOmittedCoords?.requiresConfirmation == true)

        val rapidTapOmittedCoords = shopAgent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "rapid_tap") },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, rapidTapOmittedCoords?.category)
        assertTrue("rapid_tap with omitted coords on checkout must confirm", rapidTapOmittedCoords?.requiresConfirmation == true)

        val spamTapExplicitCoords = shopAgent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "spam_tap"); put("x", 320); put("y", 480) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = cashierSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, spamTapExplicitCoords?.category)
        assertTrue("spam_tap with explicit coords on checkout must confirm", spamTapExplicitCoords?.requiresConfirmation == true)

        // spam_tap with omitted coords resolves a "Pay" button placed at default (500, 600)
        val defaultCoordPaySnap = UiSnapshot(
            snapshotId = 13L,
            pkg = "com.shop.app",
            activity = "ShopActivity",
            widthPx = 1000,
            heightPx = 1000,
            elements = listOf(
                UiElement(1, "btn", "Pay", bounds = UiBounds(400, 550, 600, 650), clickable = true),
            ),
        )
        val spamTapDefaultHitsPay = shopAgent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "spam_tap") },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = defaultCoordPaySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, spamTapDefaultHitsPay?.category)
        assertTrue(spamTapDefaultHitsPay?.requiresConfirmation == true)

        // spam_tap during normal gameplay produces ZERO popups
        val spamTapNormalGame = gameAgent.evaluateToolSensitiveDecision(
            toolName = "ui_gesture",
            validatedArgs = buildJsonObject { put("kind", "spam_tap") },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = gameCanvasSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("spam_tap during normal gameplay must not pop confirmation", spamTapNormalGame)

        // 3. P0-2c: jcc_skill_plan & realtime_play gated on payment checkout screen, silent during normal gameplay!
        val gameCheckoutSnap = UiSnapshot(
            snapshotId = 14L,
            pkg = "com.tencent.jkchess",
            activity = "UnityPlayerActivity",
            widthPx = 2400,
            heightPx = 1080,
            osDeclaredGame = true,
            elements = listOf(
                UiElement(1, "text", "收银台 选择支付方式 ¥648.00", bounds = UiBounds(400, 200, 2000, 320)),
            ),
        )
        val jccAgent = dummyAgent(stubOs("com.tencent.jkchess"))

        val jccBuyOnCheckout = jccAgent.evaluateToolSensitiveDecision(
            toolName = "jcc_skill_plan",
            validatedArgs = buildJsonObject { put("action", "buy"); put("buy_slots", "1,2") },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCheckoutSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, jccBuyOnCheckout?.category)
        assertTrue("jcc_skill_plan(action=buy) on checkout must confirm", jccBuyOnCheckout?.requiresConfirmation == true)

        val jccEvaluateReadOnly = jccAgent.evaluateToolSensitiveDecision(
            toolName = "jcc_skill_plan",
            validatedArgs = buildJsonObject { put("action", "evaluate") },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCheckoutSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("jcc_skill_plan(action=evaluate) without auto_execute must not confirm", jccEvaluateReadOnly)

        val jccBuyAutoExecFalse = jccAgent.evaluateToolSensitiveDecision(
            toolName = "jcc_skill_plan",
            validatedArgs = buildJsonObject { put("action", "buy"); put("auto_execute", false) },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCheckoutSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("jcc_skill_plan(auto_execute=false) must not confirm", jccBuyAutoExecFalse)

        val jccBuyNormalGameplay = jccAgent.evaluateToolSensitiveDecision(
            toolName = "jcc_skill_plan",
            validatedArgs = buildJsonObject { put("action", "buy"); put("buy_slots", "1") },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCanvasSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("jcc_skill_plan during normal gameplay must produce zero popups", jccBuyNormalGameplay)

        val realtimePlayOnCheckout = jccAgent.evaluateToolSensitiveDecision(
            toolName = "realtime_play",
            validatedArgs = buildJsonObject { put("app", "和平精英"); put("genre", "fps") },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCheckoutSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, realtimePlayOnCheckout?.category)
        assertTrue("realtime_play on checkout screen must confirm", realtimePlayOnCheckout?.requiresConfirmation == true)

        val realtimePlayNormalGameplay = jccAgent.evaluateToolSensitiveDecision(
            toolName = "realtime_play",
            validatedArgs = buildJsonObject { put("app", "和平精英"); put("genre", "fps") },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = gameCanvasSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("realtime_play during normal gameplay must produce zero popups", realtimePlayNormalGameplay)

        // 4. P1-2: SolReleaseUpdater.isDirectOfficialGitHubApiUrl rejects plaintext HTTP, userinfo, and production localhost!
        assertTrue(SolReleaseUpdater.isDirectOfficialGitHubApiUrl("https://api.github.com/repos/sol/next/releases/assets/1"))
        assertFalse("Cleartext http://api.github.com must be rejected", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://api.github.com/repos/sol/next/releases/assets/1"))
        assertFalse("Userinfo on api.github.com must be rejected", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("https://user:pass@api.github.com/repos/sol/next/releases/assets/1"))
        assertFalse("Spoofed host suffix must be rejected", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("https://api.github.com.evil.com/repos/sol/next/releases/assets/1"))
        assertFalse("http://127.0.0.1 must be rejected by default", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://127.0.0.1:8080/assets/1"))
        assertFalse("http://localhost must be rejected by default", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://localhost:8080/assets/1"))
        assertFalse("https://127.0.0.1 must be rejected by default", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("https://127.0.0.1/assets/1"))
        assertTrue("127.0.0.1 allowed only when allowLocalhostForTest=true", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://127.0.0.1:8080/assets/1", allowLocalhostForTest = true))
        assertTrue("localhost allowed only when allowLocalhostForTest=true", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://localhost:8080/assets/1", allowLocalhostForTest = true))
        assertFalse("localhost.attacker.com rejected even in test mode", SolReleaseUpdater.isDirectOfficialGitHubApiUrl("http://localhost.attacker.com/assets/1", allowLocalhostForTest = true))

        val otaHitCount = AtomicInteger(0)
        val installAuthHeader = AtomicReference("")
        MockWebServer().use { srv ->
            srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val p = request.path.orEmpty()
                    if (p.startsWith("/assets/")) {
                        otaHitCount.incrementAndGet()
                        return MockResponse().setResponseCode(302).addHeader("Location", "https://cdn.example.com/app.apk")
                    }
                    if (p.endsWith("/install")) {
                        installAuthHeader.set(request.getHeader("Authorization").orEmpty())
                        return MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    return MockResponse().setResponseCode(404)
                }
            }
            srv.start()
            val localAssetUrl = srv.url("/assets/1").toString()
            assertNull(
                "resolvePrivateAssetSignedUrl must reject http://127.0.0.1 without sending token",
                SolReleaseUpdater.resolvePrivateAssetSignedUrl(localAssetUrl, "ghp_secret_token"),
            )
            assertNull(
                "resolvePrivateAssetSignedUrl must reject plaintext http://api.github.com",
                SolReleaseUpdater.resolvePrivateAssetSignedUrl("http://api.github.com/repos/sol/next/releases/assets/1", "ghp_secret_token"),
            )
            assertEquals("Localhost mock server must receive 0 requests from resolvePrivateAssetSignedUrl", 0, otaHitCount.get())

            // 5. Audit 1 P2-4: SolPluginPlazaSpec.recordInstall sanitizes CR/LF from bearerToken
            SolPluginPlazaSpec.recordInstall(
                pluginId = "dev.good.verified-helper",
                apiBaseUrl = srv.url("/plaza").toString(),
                bearerToken = "tok_plaza\r\nX-Injected: evil",
            )
            val captured = installAuthHeader.get()
            assertTrue("recordInstall must send sanitized Authorization Bearer header, got '$captured'", captured.startsWith("Bearer tok_plaza"))
            assertFalse("recordInstall Bearer header must not contain CR/LF", captured.contains('\r') || captured.contains('\n'))
        }
    }
}
