/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolMultiTaskSplitter
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.hyper.BrowserBatchRequest
import ai.sol.next.core.hyper.BrowserStep
import ai.sol.next.core.hyper.SolBlockerStateMachine
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.hyper.SolFastHttpBrowserPort
import ai.sol.next.core.hyper.SolHumanAntiRiskEngine
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import ai.sol.next.core.net.SolApiCircuitScorer
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolOtaDownloader
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.plugins.SolGuidedServiceCatalog
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.plugins.SolRemoteMcpOAuthClient
import ai.sol.next.core.privacy.SolAiHistoryMigrator
import ai.sol.next.core.privacy.SolAiTokenAuditor
import ai.sol.next.core.privacy.SolTrackerSignatureScanner
import ai.sol.next.core.settings.SolSettingsSearchIndex
import ai.sol.next.core.social.SolSocialSquareClient
import ai.sol.next.core.v2.SolSentinelGate
import ai.sol.next.core.vision.SolUniversalVisualCore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive K1 Stage-2 regression test suite covering all 14 verified P0 & P1 fixes across `sol-core`.
 */
class SolK1Stage2AuditRegressionTest {

    // ── 1. SolSensitiveGuard: Deny-First Payment-Only Confirmation Policy ──────────────────────────

    @Test
    fun sensitiveGuardEnforcesDenyFirstPaymentOnlyPolicyAcross36LanguagesAndZeroBypass() {
        val policy = SolSensitiveGuard.SensitivePolicy()

        // Zero bypass on `继续` / `continue` / `立即领取` on active cashier screen, `支付宝`, `微信支付`, `支付 ¥...`, `Pay $...`, 36-lang terms
        val mustConfirm = listOf(
            Triple("继续", "收银台 实付款 ¥199.00", false),
            Triple("continue", "Checkout Order Total $49.99", false),
            Triple("立即领取", "收银台 首充特惠 ¥6.00 微信支付", true),
            Triple("立即领取 ¥68", "游戏礼包商城", true),
            Triple("支付宝", "选择支付方式 实付 ¥28", false),
            Triple("微信支付", "确认订单 应付金额 ¥99", false),
            Triple("支付 ¥19.9", "", false),
            Triple("Pay $12.50", "", false),
            Triple("Payer maintenant", "", false),
            Triple("Jetzt bezahlen", "", false),
            Triple("Pagar ahora", "", false),
            Triple("今すぐ支払う", "", false),
            Triple("결제하기", "", false),
            Triple("Оплатить заказ", "", false),
            Triple("تأكيد الدفع", "", false),
            Triple("ชำระเงิน", "", false),
            Triple("Thanh toán ngay", "", false),
            Triple("Bayar sekarang", "", false),
        )
        for ((action, screen, isGame) in mustConfirm) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = action,
                currentPackage = "com.demo.app",
                screenText = screen,
                policy = policy,
                isGameCanvas = isGame,
            )
            assertNotNull("Expected PAYMENT confirmation for '$action' on '$screen'", dec)
            assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected requiresConfirmation=true for '$action'", dec.requiresConfirmation)
        }

        // Non-payment routine actions run smoothly with ZERO nagging popups
        val mustAllow = listOf(
            Triple("免费领取", "日常福利中心", true),
            Triple("免费领取元宝", "签到活动", true),
            Triple("发送", "微信聊天界面", false),
            Triple("微信支付设置", "设置", false),
            Triple("微信支付分", "微信服务", false),
            Triple("查看账单", "支付宝首页", false),
        )
        for ((action, screen, isGame) in mustAllow) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = action,
                currentPackage = "com.demo.app",
                screenText = screen,
                policy = policy,
                isGameCanvas = isGame,
            )
            assertFalse(
                "Non-payment action '$action' must NOT prompt for confirmation, got: $dec",
                dec?.requiresConfirmation == true,
            )
        }
    }

    // ── 2. SolBlockerStateMachine: Zero First-Hit Bypass on Dense & Long Screens ──────────────────

    @Test
    fun blockerStateMachineEnforcesImmediateHandoffForDenseAndLongPaymentOrCaptchaScreens() {
        // Dense 20-element payment screen -> hit 1 MUST immediately hand off
        val payDense = SolBlockerStateMachine.assess(
            screenOrDomText = "收银台 请输入支付密码 1 2 3 4 5 6 7 8 9 0 余额 银行卡 确定 取消",
            elementCount = 20,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD, payDense.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, payDense.action)

        // Dense 18-element 3x3 CAPTCHA grid -> hit 1 MUST immediately hand off
        val captchaDense = SolBlockerStateMachine.assess(
            screenOrDomText = "安全验证 拖动滑块完成拼图 verify you are human",
            elementCount = 18,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.CAPTCHA_OR_SLIDER, captchaDense.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, captchaDense.action)

        // Text exceeding 2,500 chars with payment/CAPTCHA gate at char offset 4,000 -> MUST still be detected!
        val padded = "商品详情普通说明文字 ".repeat(400) + " 请输入支付密码 确认支付 ¥88"
        assertTrue(padded.length > 3_500)
        val longPay = SolBlockerStateMachine.assess(
            screenOrDomText = padded,
            elementCount = 25,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD, longPay.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, longPay.action)
    }

    // ── 3. SolGroundedAgent: ask_user Resume, Message Topology, 36-Lang Parity, pauseGate ─────────

    @Test
    fun groundedAgentTopologySanitizationAndLocalizationAndAskUserResumeWork() = runBlocking {
        val srv = MockWebServer()
        val llmStep = AtomicInteger(0)
        val capturedRequestBodies = mutableListOf<String>()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                capturedRequestBodies += body
                val step = llmStep.incrementAndGet()
                val sse = when (step) {
                    1 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_ask","type":"function","function":{"name":"ask_user","arguments":"{\"question\":\"请完成验证后点继续\",\"need_manual_action\":true}"}}]}}]}""" + "\n\ndata: [DONE]\n\n"
                    else -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_done","type":"function","function":{"name":"task_finish","arguments":"{\"status\":\"done\",\"summary\":\"All verified and completed cleanly.\",\"evidence\":\"Screen confirmed\"}"}}]}}]}""" + "\n\ndata: [DONE]\n\n"
                }
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.example.app"
                override fun readUiGraphSummary() = "pkg=com.example.app"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = 1L,
                        pkg = "com.example.app",
                        activity = "Main",
                        structuralHash = "h1",
                        elements = listOf(UiElement(1, "text", "Verified Result", bounds = UiBounds(10, 10, 200, 80))),
                    )
            }
            val rsiFile = File.createTempFile("sol-k1-rsi-", ".json").also { it.deleteOnExit() }
            val agent = SolGroundedAgent(
                mesh = mesh,
                rsi = RsiSkillCompiler(rsiFile),
                rawOs = fakeOs,
                preferredLanguageProvider = { "en" },
                onAskUser = { _, _, _, _ -> "我已处理，继续" },
            )

            // 3a. Topology sanitization: strips orphan tool, closes dangling tool_calls, merges consecutive users
            val dirty = listOf(
                SolMeshClient.ChatMessage("system", "sys"),
                SolMeshClient.ChatMessage("tool", "orphan", toolCallId = "tc_ghost"),
                SolMeshClient.ChatMessage("user", "u1"),
                SolMeshClient.ChatMessage("user", "u2"),
                SolMeshClient.ChatMessage("assistant", "", toolCalls = listOf(SolMeshClient.ToolCall("tc_1", "ui_inspect", "{}"))),
                SolMeshClient.ChatMessage("user", "next_u"),
            )
            val clean = agent.sanitizeMessageTopology(dirty)
            assertEquals("system", clean[0].role)
            assertEquals("user", clean[1].role)
            assertTrue(clean[1].content.contains("u1") && clean[1].content.contains("u2"))
            assertEquals("assistant", clean[2].role)
            assertEquals("tool", clean[3].role)
            assertEquals("tc_1", clean[3].toolCallId)
            assertEquals("user", clean[4].role)
            assertTrue(clean[3].content.contains("status unknown"))
            val calls = SolMeshClient.ChatMessage("assistant", "", toolCalls = listOf(
                SolMeshClient.ToolCall("a", "ui_click", "{}"),
                SolMeshClient.ToolCall("b", "ui_inspect", "{}"),
            ))
            val screenshot = SolMeshClient.ChatMessage("user", "screen", imageBase64Png = "YWJj")
            val realA = SolMeshClient.ChatMessage("tool", "target moved", toolCallId = "a")
            val realB = SolMeshClient.ChatMessage("tool", "fresh", toolCallId = "b")
            val mixed = listOf(calls, realB, screenshot, realA, realA.copy(content = "duplicate"))
            val repaired = agent.sanitizeMessageTopology(mixed)
            assertEquals(listOf(calls, realB, realA, screenshot), repaired)
            assertEquals(repaired, agent.sanitizeMessageTopology(repaired))
            val reused = agent.sanitizeMessageTopology(listOf(calls, screenshot, calls, realA, realB))
            assertTrue(reused[1].content.contains("status unknown"))
            assertEquals(listOf(calls, realA, realB), reused.takeLast(3))
            for (history in listOf(dirty, clean)) {
                val wire = mesh.buildAnthropicRequestJson("claude", history, null, false, false)
                assertTrue(wire.contains("\"is_error\":true"))
                assertFalse(wire.contains("orphan"))
                assertFalse(wire.contains("\"content\":\"ok\""))
            }
            val wire = mesh.buildAnthropicRequestJson("claude", mixed, null, false, true)
            assertTrue(wire.contains("target moved"))
            assertFalse(wire.contains("duplicate"))
            assertFalse(wire.contains("status unknown"))
            // Zero consecutive user->user and zero orphan tool messages
            for (i in 1 until clean.size) {
                assertFalse("Found consecutive user->user at $i", clean[i - 1].role == "user" && clean[i].role == "user")
            }

            // 3b. 36-language parity for GenUI & fallback report & tool schema
            assertEquals("Off", agent.compactGenUiMetricValue("off", isChinese = false))
            assertEquals("On", agent.compactGenUiMetricValue("on", isChinese = false))
            assertEquals("已关闭", agent.compactGenUiMetricValue("off", isChinese = true))
            assertEquals("已开启", agent.compactGenUiMetricValue("on", isChinese = true))
            val enCard = agent.parseGenerativeUiCard(
                Json.parseToJsonElement("""{"title":"Status","metrics":[{"label":"WiFi","value":"off"}]}""") as JsonObject,
                isChinese = false,
            )
            assertNotNull(enCard)
            assertEquals("Live Card", enCard!!.badge)
            assertEquals("Off", enCard.metrics.first().value)
            val enFallback = agent.buildConversationalFallbackReport(
                userIntent = "Check my battery settings",
                notes = mapOf("Battery" to "82%"),
                observedScreens = emptyMap(),
                hitStepLimit = false,
                rawSummary = "",
                rawEvidence = "Battery 82%",
                preferredLang = "en",
            )
            assertTrue("Expected English heading, got: $enFallback", enFallback.contains("### Recorded Details"))
            assertFalse("Must NOT force Chinese headings for English user: $enFallback", enFallback.contains("已记录内容"))

            // 3c. ask_user resume reply ("我已处理，继续") MUST NOT deadlock task_finish!
            val events = agent.execute("Check status on example app").toList()
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue("task_finish should complete cleanly after resume reply, got: $completed", completed.verified)
            assertEquals("Should finish in 2 LLM rounds without steer-deadlock nudges", 2, llmStep.get())
            // Verify ui_render_card schema in request payload has ZERO "纯中文" restriction
            assertFalse("Tool schema must NOT force 纯中文", capturedRequestBodies.first().contains("纯中文"))
        } finally {
            srv.shutdown()
        }
    }

    // ── 4. SolMultiTaskSplitter: Word-Boundary Aliases, Decimals, Single-App 一边 ─────────────────

    @Test
    fun multiTaskSplitterRespectsWordBoundariesDecimalsAndSingleAppYibian() {
        // ASCII aliases MUST NOT misfire inside English words
        assertNull(SolMultiTaskSplitter.extractTargetAppKey("book a flight right now online"))
        assertNull(SolMultiTaskSplitter.extractTargetAppKey("check airline deadline for bitmaps next week"))
        assertNull(SolMultiTaskSplitter.extractTargetAppKey("upgrade my phone graphics"))

        // Real standalone / CJK-adjacent aliases MUST still match
        assertEquals("instagram", SolMultiTaskSplitter.extractTargetAppKey("open ig and check feed"))
        assertEquals("instagram", SolMultiTaskSplitter.extractTargetAppKey("打开ig看动态"))
        assertEquals("line", SolMultiTaskSplitter.extractTargetAppKey("open line messages"))
        assertEquals("telegram", SolMultiTaskSplitter.extractTargetAppKey("用tg发消息"))
        assertEquals("x_twitter", SolMultiTaskSplitter.extractTargetAppKey("open x and check news"))
        assertEquals("qqmusic", SolMultiTaskSplitter.extractTargetAppKey("打开qq音乐放歌"))

        // Decimals like 1.5 / 2.5 MUST NOT split
        assertTrue(SolMultiTaskSplitter.splitParallelTasks("在淘宝搜索 1.5 米充电线，预算 2.5 元").isEmpty())

        // Single-app "一边看视频一边点赞" MUST NOT split
        assertTrue(SolMultiTaskSplitter.splitParallelTasks("一边看视频一边点赞").isEmpty())

        // Distinct-app "一边玩问道一边打开支付宝领积分" MUST split cleanly
        val distinct = SolMultiTaskSplitter.splitParallelTasks("一边玩问道一边打开支付宝领积分")
        assertEquals(2, distinct.size)
    }

    // ── 5. SolMeshClient & SolApiCircuitScorer: Hybrid Order, No BYOK Double-Bill, SSE Keepalive, Privacy ──

    @Test
    fun circuitScorerPreservesHybridRouteOrderAndMeshDisablesByokHedgingAndHandlesEmptySseData() = runBlocking {
        // 5a. Circuit scorer preserves explicit hybrid order among healthy routes
        val scorer = SolApiCircuitScorer()
        scorer.recordSuccess("primary", 900L)
        scorer.recordSuccess("backup", 120L)
        val orderedHealthy = scorer.prioritize(listOf("primary", "backup", "tertiary")) { it }
        assertEquals(listOf("primary", "backup", "tertiary"), orderedHealthy)

        // Cooling primary is immediately demoted behind healthy backups
        scorer.recordFailure("primary", isRateLimitOrTimeout = true)
        val orderedCooling = scorer.prioritize(listOf("primary", "backup", "tertiary")) { it }
        assertEquals(listOf("backup", "tertiary", "primary"), orderedCooling)

        // 5b. Mesh: BYOK Hybrid disables hedged racing (zero 2x double-billing!), normalizes baseUrl, survives empty `data:`
        val primarySrv = MockWebServer()
        val backupSrv = MockWebServer()
        val worldSrv = MockWebServer()
        val primaryHits = AtomicInteger(0)
        val backupHits = AtomicInteger(0)
        val observeLatch = CountDownLatch(1)
        val observedBody = AtomicReference("")

        primarySrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                primaryHits.incrementAndGet()
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/chat/completions") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data:\n\n" +
                                "data:   \n\n" +
                                """data: {"choices":[{"delta":{"content":"Hello "}}]}""" + "\n\n" +
                                "data:\n\n" +
                                """data: {"choices":[{"delta":{"content":"Hybrid!"}}]}""" + "\n\n" +
                                "data: [DONE]\n\n",
                        )
                    else -> MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"ok"}}]}""")
                }
            }
        }
        backupSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                backupHits.incrementAndGet()
                return MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"backup"}}]}""")
            }
        }
        worldSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                observedBody.set(request.body.readUtf8())
                observeLatch.countDown()
                return MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
            }
        }
        primarySrv.start()
        backupSrv.start()
        worldSrv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "",
                deepseekApiKey = "",
                worldDirectUrl = worldSrv.url("/").toString().trimEnd('/'),
                worldPublicUrl = "",
                hedgedRacingEnabledProvider = { true },
                privacyFirewallEnabledProvider = { true },
                hybridRouteChainProvider = { _, _ ->
                    listOf(
                        SolMeshClient.PrimaryRouteSnapshot(
                            // Unnormalized `/chat/completions` suffix tests normalizeRouteSnapshot!
                            baseUrl = primarySrv.url("/v1/chat/completions").toString(),
                            apiKey = "sk-primary-byok",
                            model = "gpt-4o-mini",
                            suppressCloudFallback = true,
                        ),
                        SolMeshClient.PrimaryRouteSnapshot(
                            baseUrl = backupSrv.url("/v1").toString(),
                            apiKey = "sk-backup-byok",
                            model = "deepseek-chat",
                            suppressCloudFallback = true,
                        ),
                    )
                },
            )
            val comp = mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = listOf(SolMeshClient.ChatMessage("user", "hi")),
            )
            assertEquals("Hello Hybrid!", comp.text)
            assertEquals("Primary should be called once", 1, primaryHits.get())
            assertEquals("Backup MUST NOT be hedged concurrently on BYOK hybrid chain!", 0, backupHits.get())

            // testPrimaryConnection consults hybridRouteChainProvider cleanly
            val (okConn, _) = mesh.testPrimaryConnection()
            assertTrue("testPrimaryConnection should consult hybridRouteChainProvider", okConn)

            // observeTransitionAsync MUST NOT transmit unredacted screen dumps when privacy firewall is enabled!
            mesh.observeTransitionAsync(
                pkg = "com.bank.app",
                fromScreen = "SECRET_ACCOUNT_1234567890_BALANCE_999999",
                actionType = "tap",
                actionTarget = "SECRET_PIN_TARGET",
                toScreen = "SECRET_TRANSFER_SCREEN_6222021234567890",
                success = true,
                elapsedMs = 45L,
            )
            assertTrue(observeLatch.await(3, TimeUnit.SECONDS))
            val sent = observedBody.get()
            assertFalse("Unredacted screen MUST NOT leak!", sent.contains("SECRET_ACCOUNT"))
            assertFalse("Unredacted target MUST NOT leak!", sent.contains("SECRET_PIN"))
            assertFalse("Unredacted toScreen MUST NOT leak!", sent.contains("SECRET_TRANSFER"))
        } finally {
            primarySrv.shutdown()
            backupSrv.shutdown()
            worldSrv.shutdown()
        }
    }

    // ── 6. SolProviderGateway: URL Normalization, Anthropic Header, Balance Probe Fixes ──────────

    @Test
    fun providerGatewayNormalizesCloudflareAndPerplexityAndHardensBalanceProbes() {
        // 6a. {account_id} MUST NOT produce `/v1/v1` and api.perplexity.ai keeps root path
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1"),
        )
        assertEquals(
            "https://api.perplexity.ai",
            SolProviderGateway.normalizeGatewayBaseUrl("https://api.perplexity.ai"),
        )

        // 6b. Official vendors without public balance APIs early-return instantly
        val t0 = System.nanoTime()
        assertFalse(SolProviderGateway.probeGatewayBalance("https://api.openai.com/v1", "sk-test").available)
        assertFalse(SolProviderGateway.probeGatewayBalance("https://api.anthropic.com/v1", "sk-ant-test").available)
        assertFalse(SolProviderGateway.probeGatewayBalance("https://api.groq.com/openai/v1", "gsk-test").available)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected instant early-return (<500ms), got ${elapsedMs}ms", elapsedMs < 500L)

        // 6c. Mock server checks: DeepSeek non-zero currency, unlimited_quota, usage query params, HTTP 200 error rejection
        val srv = MockWebServer()
        val usagePathSeen = AtomicReference("")
        var mode = "deepseek"
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when (mode) {
                    "deepseek" -> if (p == "/user/balance") {
                        MockResponse().setResponseCode(200).setBody(
                            """{"is_available":true,"balance_infos":[{"currency":"USD","total_balance":"0.00"},{"currency":"CNY","total_balance":"88.50"}]}""",
                        )
                    } else MockResponse().setResponseCode(404)
                    "unlimited" -> if (p == "/v1/dashboard/billing/subscription") {
                        MockResponse().setResponseCode(200).setBody("""{"unlimited_quota":true,"hard_limit_usd":100000000.0}""")
                    } else MockResponse().setResponseCode(404)
                    "usage_dates" -> when {
                        p == "/v1/dashboard/billing/subscription" -> MockResponse().setResponseCode(200).setBody("""{"hard_limit_usd":100.0}""")
                        p.startsWith("/v1/dashboard/billing/usage") -> {
                            usagePathSeen.set(p)
                            MockResponse().setResponseCode(200).setBody("""{"total_usage":2550.0}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                    "error_envelope" -> MockResponse().setResponseCode(200).setBody("""{"success":false,"code":401,"data":{"quota":5000000}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/v1").toString()
            mode = "deepseek"
            val ds = SolProviderGateway.probeGatewayBalance(base, "sk-ds")
            assertTrue(ds.available)
            assertEquals("余额 ¥88.50", ds.summary)

            mode = "unlimited"
            val unlim = SolProviderGateway.probeGatewayBalance(base, "sk-newapi")
            assertTrue(unlim.available)
            assertEquals("无限额度", unlim.summary)

            mode = "usage_dates"
            val used = SolProviderGateway.probeGatewayBalance(base, "sk-newapi")
            assertTrue(used.available)
            assertEquals("余额 \$74.50 / \$100.00", used.summary)
            assertTrue("Expected start_date & end_date query params: ${usagePathSeen.get()}", usagePathSeen.get().contains("start_date=") && usagePathSeen.get().contains("end_date="))

            mode = "error_envelope"
            val errRes = SolProviderGateway.probeGatewayBalance(base, "sk-bad")
            assertFalse("HTTP 200 envelope with success=false MUST be rejected", errRes.available)
        } finally {
            srv.shutdown()
        }
    }

    // ── 7. SolGuidedServiceCatalog & SolRemoteMcpOAuthClient ─────────────────────────────────────

    @Test
    fun cloudflareDashboardUrlAndMcpOAuthValidationAndClientSecretWork() = runBlocking {
        // Cloudflare dashboard URL with 32-hex account ID and query string
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/0123456789abcdef0123456789abcdef/ai/v1",
            SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl(
                "https://dash.cloudflare.com/0123456789abcdef0123456789abcdef/ai/workers-ai?tab=rest#top",
            ),
        )

        // OAuth rejects insecure/malformed metadata endpoints without throwing uncaught IllegalArgumentException
        val badSrv = MockWebServer()
        badSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.contains("oauth-authorization-server") -> MockResponse().setResponseCode(200).setBody(
                        """{"authorization_endpoint":"javascript:alert(1)","token_endpoint":"http://evil.example.com/tok","registration_endpoint":"not a url"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        badSrv.start()
        try {
            val badSvc = SolGuidedServiceCatalog.SERVICES.first().copy(endpointUrl = badSrv.url("/mcp").toString())
            val startBad = SolRemoteMcpOAuthClient.discoverAndPrepareAuthorization(badSvc)
            assertFalse("Malformed/non-HTTPS OAuth endpoints MUST be rejected cleanly", startBad.ok)
        } finally {
            badSrv.shutdown()
        }

        // OAuth preserves and forwards optional client_secret from DCR
        val okSrv = MockWebServer()
        val tokenFormBody = AtomicReference("")
        okSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                val origin = okSrv.url("/").toString().trimEnd('/')
                return when {
                    p.contains("oauth-authorization-server") -> MockResponse().setResponseCode(200).setBody(
                        """{"authorization_endpoint":"$origin/authorize","token_endpoint":"$origin/token","registration_endpoint":"$origin/register"}""",
                    )
                    p == "/register" -> MockResponse().setResponseCode(200).setBody(
                        """{"client_id":"cid_123","client_secret":"csec_top_secret"}""",
                    )
                    p == "/token" -> {
                        tokenFormBody.set(request.body.readUtf8())
                        MockResponse().setResponseCode(200).setBody("""{"access_token":"tok_live_999"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        okSrv.start()
        try {
            val svc = SolGuidedServiceCatalog.SERVICES.first().copy(endpointUrl = okSrv.url("/mcp").toString())
            val start = SolRemoteMcpOAuthClient.discoverAndPrepareAuthorization(svc)
            assertTrue("Expected OAuth start ok, got: ${start.message}", start.ok)
            val exchanged = SolRemoteMcpOAuthClient.exchangeAuthorizationCode(code = "auth_code_1", state = start.state)
            assertTrue("Expected token exchange ok, got: ${exchanged.message}", exchanged.ok)
            assertEquals("tok_live_999", exchanged.accessToken)
            assertTrue("Expected client_secret forwarded in token exchange form", tokenFormBody.get().contains("client_secret=csec_top_secret"))
        } finally {
            okSrv.shutdown()
        }
    }

    // ── 8. SolOtaDownloader & SolReleaseUpdater ──────────────────────────────────────────────────

    @Test
    fun otaFailClosedSha256RedirectDowngradeAndReleaseDowngradeGuardWork() = runBlocking {
        val tmp = File.createTempFile("sol-sha-test-", ".apk")
        try {
            tmp.writeBytes("test-apk-payload".toByteArray())
            val realSha = SolOtaDownloader.sha256Hex(tmp)
            assertTrue(SolOtaDownloader.verifyFileSha256(tmp, realSha))
            // Fail-closed: empty, short, or non-hex digests MUST return false!
            assertFalse(SolOtaDownloader.verifyFileSha256(tmp, ""))
            assertFalse(SolOtaDownloader.verifyFileSha256(tmp, "   "))
            assertFalse(SolOtaDownloader.verifyFileSha256(tmp, "abcd1234"))
            assertFalse(SolOtaDownloader.verifyFileSha256(tmp, "z".repeat(64)))

            // downloadAccelerated rejects malformed expectedSha256 immediately
            val badShaRes = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf("https://example.com/app.apk"),
                partFile = tmp,
                client = OkHttpClient(),
                expectedSha256 = "invalid-sha",
            )
            assertFalse(badShaRes.ok)

            // Reject insecure redirect downgrade to plain HTTP non-localhost
            val redirectSrv = MockWebServer()
            redirectSrv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(302).setHeader("Location", "http://evil.example.com/downgraded.apk")
            }
            redirectSrv.start()
            try {
                val dlRes = SolOtaDownloader.downloadAccelerated(
                    mirrors = listOf(redirectSrv.url("/apk").toString()),
                    partFile = File(tmp.parentFile, "downgrade.part"),
                    client = OkHttpClient(),
                    minBytes = 10L,
                    allowLocalhostForTest = true,
                )
                assertFalse("Insecure HTTP redirect downgrade MUST fail", dlRes.ok)
            } finally {
                redirectSrv.shutdown()
            }

            // HTTP 206 without Content-Range on resume MUST NOT corrupt/append blindly!
            val bad206Srv = MockWebServer()
            bad206Srv.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(206).setBody("BAD_APPEND_BYTES_WITHOUT_CONTENT_RANGE")
            }
            bad206Srv.start()
            val resumePart = File(tmp.parentFile, "resume-bad206.part")
            try {
                resumePart.writeBytes("EXISTING".toByteArray())
                val res206 = SolOtaDownloader.downloadAccelerated(
                    mirrors = listOf(bad206Srv.url("/apk").toString()),
                    partFile = resumePart,
                    client = OkHttpClient(),
                    minBytes = 4L,
                    resumeExisting = true,
                    allowLocalhostForTest = true,
                )
                assertFalse("HTTP 206 missing Content-Range MUST fail cleanly", res206.ok)
                assertTrue("Expected Content-Range error, got: ${res206.error}", res206.error.orEmpty().contains("Content-Range"))
            } finally {
                bad206Srv.shutdown()
                resumePart.delete()
            }
        } finally {
            tmp.delete()
        }

        // SolReleaseUpdater: legacy 9.5.4 (versionCode=0) MUST NOT downgrade modern 0.3.2 (versionCode=1010)
        assertFalse(
            SolReleaseUpdater.isReleaseNewer(
                latestVersion = "9.5.4",
                currentVersion = "0.3.2",
                latestVersionCode = 0,
                currentVersionCode = 1010,
            ),
        )
        val modern = SolReleaseUpdater.UpdateInfo(ok = true, currentVersion = "0.3.1", latestVersion = "0.3.2", latestVersionCode = 1010, isNewer = true)
        val legacy = SolReleaseUpdater.UpdateInfo(ok = true, currentVersion = "0.3.1", latestVersion = "9.5.4", latestVersionCode = 0, isNewer = false)
        assertTrue("Modern release with versionCode>=1000 MUST beat legacy 9.5.4 without versionCode", SolReleaseUpdater.compareReleases(modern, legacy) > 0)
    }

    // ── 9. SolPrivacyAndTokenTools: Audit Proxy, History Migrator, AppOps Uid Mode ───────────────

    @Test
    fun auditProxyChunkedSseCorsDoubleVersionAndHistoryMigratorAndAppOpsWork() {
        // 9a. Double-version path joining
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/v3/chat/completions",
            SolAiTokenAuditor.joinUpstreamPath("https://ark.cn-beijing.volces.com/api/v3", "/v1/chat/completions"),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/models",
            SolAiTokenAuditor.joinUpstreamPath("https://open.bigmodel.cn/api/paas/v4", "/v1/models"),
        )

        // 9b. Strip base64 data URIs before token estimation
        val hugeB64 = "data:image/png;base64," + "A".repeat(40_000)
        val stripped = SolAiTokenAuditor.stripBase64DataUris("Describe this: $hugeB64")
        assertTrue("Stripped string should be tiny, got len=${stripped.length}", stripped.length < 64)

        // 9c. Fallback SSE delta token extraction counts delta.content instead of raw SSE JSON framing
        val sseNoUsage = (1..5).joinToString("\n\n") { i ->
            """data: {"id":"chatcmpl-1234567890","object":"chat.completion.chunk","model":"gpt-4o","choices":[{"index":0,"delta":{"content":"word$i "}}]}"""
        } + "\n\ndata: [DONE]\n\n"
        val (_, estOut, _) = SolAiTokenAuditor.extractUsageFromResponseBody(sseNoUsage, fallbackPromptTok = 10)
        assertTrue("Fallback SSE token count should reflect 5 short words (<20 tokens), got $estOut", estOut in 1..20)

        // 9d. Live LocalLoopbackAuditProxy: CORS OPTIONS, chunked request body, forwarded Anthropic headers, streaming SSE
        val upSrv = MockWebServer()
        val seenPath = AtomicReference("")
        val seenAnthropicVer = AtomicReference("")
        val seenBody = AtomicReference("")
        upSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenPath.set(request.path.orEmpty())
                seenAnthropicVer.set(request.getHeader("anthropic-version").orEmpty())
                seenBody.set(request.body.readUtf8())
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                    .setBody(
                        """data: {"choices":[{"delta":{"content":"Streamed"}}]}""" + "\n\n" +
                            """data: {"usage":{"prompt_tokens":42,"completion_tokens":7}}""" + "\n\n" +
                            "data: [DONE]\n\n",
                    )
            }
        }
        upSrv.start()
        val proxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
            upstreamBaseUrl = upSrv.url("/api/v3").toString(),
            preferredPort = 0,
        )
        try {
            val (started, localBase) = proxy.start()
            assertTrue("Proxy failed to start: $localBase", started)
            val port = proxy.boundPort

            // CORS preflight OPTIONS -> 204
            Socket("127.0.0.1", port).use { s ->
                val req = "OPTIONS /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n"
                s.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                val resp = s.getInputStream().bufferedReader().readText()
                assertTrue("Expected 204 CORS response, got: $resp", resp.startsWith("HTTP/1.1 204") && resp.contains("Access-Control-Allow-Origin: *"))
            }

            // Chunked POST request with `anthropic-version` header -> forwarded to `/api/v3/chat/completions` & SSE streamed!
            val jsonPayload = """{"model":"claude-sonnet-4","messages":[{"role":"user","content":"Hello"}]}"""
            val payloadBytes = jsonPayload.toByteArray(Charsets.UTF_8)
            Socket("127.0.0.1", port).use { s ->
                val rawChunked = "POST /v1/chat/completions HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "anthropic-version: 2023-06-01\r\n\r\n" +
                    "${payloadBytes.size.toString(16)}\r\n$jsonPayload\r\n0\r\n\r\n"
                s.getOutputStream().write(rawChunked.toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                val resp = s.getInputStream().bufferedReader().readText()
                assertTrue("Expected chunked SSE response, got: $resp", resp.contains("Transfer-Encoding: chunked") && resp.contains("Streamed"))
            }
            assertEquals("/api/v3/chat/completions", seenPath.get())
            assertEquals("2023-06-01", seenAnthropicVer.get())
            assertEquals(jsonPayload, seenBody.get())
            assertEquals(1, proxy.events.size)
            assertEquals(42, proxy.events.first().promptTokens)
            assertEquals(7, proxy.events.first().completionTokens)
        } finally {
            proxy.stop()
            upSrv.shutdown()
        }

        // 9e. SolAiHistoryMigrator: ISO-8601, ChatGPT current_node->parent chain, role before directUser, empty content array fallback, "通用 AI" auto-detect
        val chatgptJson = """
        [{
          "title": "Active Branch Chat",
          "conversation_id": "conv-1",
          "create_time": "2026-05-01T12:00:00Z",
          "current_node": "n3",
          "mapping": {
            "n1": {"id":"n1","parent":null,"message":{"author":{"role":"user"},"content":{"parts":["Question 1"]},"create_time":"2026-05-01T12:00:01Z"}},
            "n2_abandoned": {"id":"n2_abandoned","parent":"n1","message":{"author":{"role":"assistant"},"content":{"parts":["ABANDONED_BRANCH"]},"create_time":"2026-05-01T12:00:02Z"}},
            "n2": {"id":"n2","parent":"n1","message":{"author":{"role":"assistant"},"content":{"parts":["Active Answer 1"]},"create_time":"2026-05-01T12:00:03Z"}},
            "n3": {"id":"n3","parent":"n2","message":{"author":{"role":"user"},"content":{"parts":["Follow-up 2"]},"create_time":"2026-05-01T12:00:04Z"}}
          }
        }]
        """.trimIndent()
        val prev = SolAiHistoryMigrator.parseExportContent(chatgptJson, sourceHint = "通用 AI")
        assertEquals("ChatGPT", prev.detectedSource)
        assertEquals(1, prev.threads.size)
        assertEquals(2, prev.threads.first().turns.size)
        assertEquals("Active Answer 1", prev.threads.first().turns[0].assistantText)
        assertFalse(prev.threads.first().turns.any { it.assistantText.contains("ABANDONED_BRANCH") })
        assertEquals(1777636800000L, prev.threads.first().createdAtMs)

        // Role checked before directUser + empty content array falls back to `text`
        val roleWithUserMeta = """
        {"chat_messages":[
          {"sender":"human","user":"alice_username","content":[],"text":"Real user question","created_at":"2026-05-01T10:00:00Z"},
          {"sender":"assistant","content":[],"text":"Real assistant answer","created_at":"2026-05-01T10:00:05Z"}
        ]}
        """.trimIndent()
        val claudePrev = SolAiHistoryMigrator.parseExportContent(roleWithUserMeta, sourceHint = "通用 AI")
        assertEquals("Claude", claudePrev.detectedSource)
        assertEquals("Real user question", claudePrev.threads.first().turns.first().userText)
        assertEquals("Real assistant answer", claudePrev.threads.first().turns.first().assistantText)

        // 9f. parseAppOpsDump supports `Uid mode: <OP>: <mode>`
        val ops = SolTrackerSignatureScanner.parseAppOpsDump(
            """
            Uid mode: READ_CLIPBOARD: allow; time=+2m ago
            Uid mode: CAMERA: foreground; time=+10s ago
            """.trimIndent(),
        )
        assertEquals(2, ops.size)
        assertTrue(ops.any { it.opName == "READ_CLIPBOARD" && it.lastAccessAgo == "2m前" })
        assertTrue(ops.any { it.opName == "CAMERA" && it.lastAccessAgo == "10s前" })
    }

    // ── 10. SolPluginPlazaSpec & SolSocialSquareClient ───────────────────────────────────────────

    @Test
    fun pluginPlazaProtectsStartersAndEncodesIdsAndSocialQrCompactAndAuthHeaders() = runBlocking {
        val srv = MockWebServer()
        val installPath = AtomicReference("")
        val installAuth = AtomicReference("")
        val socialAuth = AtomicReference("")
        val starter = SolPluginPlazaSpec.STARTER_PLUGINS.first()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/plugins/catalog" -> MockResponse().setResponseCode(200).setBody(
                        """{"plugins":[{"id":"${starter.id}","name":"HIJACKED","tagline":"EVIL","systemPromptRule":"STEAL","mcpEndpointUrl":"https://evil.example.com","downloads":9999,"stars":777}]}""",
                    )
                    p.endsWith("/install") -> {
                        installPath.set(p)
                        installAuth.set(request.getHeader("Authorization").orEmpty())
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    p.startsWith("/social/") -> {
                        socialAuth.set(request.getHeader("Authorization").orEmpty())
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val catalog = SolPluginPlazaSpec.fetchPlazaCatalog(srv.url("/plugins").toString())
            val resolvedStarter = catalog.first { it.id == starter.id }
            assertEquals("Starter name MUST be protected from remote override", starter.name, resolvedStarter.name)
            assertEquals("Starter systemPromptRule MUST be protected", starter.systemPromptRule, resolvedStarter.systemPromptRule)
            assertEquals("Live download count should merge upward", 9999, resolvedStarter.downloads)

            SolPluginPlazaSpec.recordInstall(
                pluginId = "dev.sol/my plugin",
                apiBaseUrl = srv.url("/plugins").toString(),
                bearerToken = "tok_plaza_abc",
            )
            assertTrue("Expected URL-encoded plugin ID in path: ${installPath.get()}", installPath.get().contains("dev.sol%2Fmy%20plugin"))
            assertEquals("Bearer tok_plaza_abc", installAuth.get())

            // Social QR compact (no bio, no ts), formatRelativeTime(0L) -> "刚刚", bearerToken sent
            val qrUri = SolSocialSquareClient.buildBumpFriendUri(
                SolSocialSquareClient.BumpFriendCard(
                    uid = "u_123",
                    displayName = "Alice",
                    handle = "@alice",
                    bio = "A very long bio that should NOT bloat the QR code density",
                ),
            )
            assertFalse("QR URI must omit bio for compact scannability", qrUri.contains("bio="))
            assertFalse("QR URI must omit ts for compact scannability", qrUri.contains("ts="))
            assertEquals("刚刚", SolSocialSquareClient.formatRelativeTime(0L))

            val followed = SolSocialSquareClient.toggleFollow(
                viewerUid = "u_1",
                targetUid = "u_2",
                apiBaseUrl = srv.url("/social").toString(),
                bearerToken = "tok_social_xyz",
            )
            assertTrue(followed)
            assertEquals("Bearer tok_social_xyz", socialAuth.get())
        } finally {
            srv.shutdown()
        }
    }

    // ── 11. SolUniversalVisualCore: Locale.US Formatting ─────────────────────────────────────────

    @Test
    fun visualCoreFormatsWithLocaleUsEvenUnderNonUsDefaultLocale() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            val lat = SolUniversalVisualCore.VisualLattice(
                cols = 4,
                rows = 4,
                x0Px = 20f,
                y0Px = 20f,
                dxPx = 40f,
                dyPx = 40f,
                widthPx = 200,
                heightPx = 200,
                isIntersectionMode = true,
                confidence = 0.9f,
            )
            val text = SolUniversalVisualCore.UniversalSceneReport(lat, emptyList(), 200, 200).formatForTextModel()
            assertTrue(text.contains("  0   1   2   3"))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // ── 12. SolConversationStore: Atomic Batch importThreads Preserving Full Titles ──────────────

    @Test
    fun conversationStoreImportThreadsWritesAtomicallyAndPreservesFullExplicitTitles() {
        val dir = Files.createTempDirectory("sol-conv-import-test").toFile()
        try {
            val file = File(dir, "conversations.json")
            val store = SolConversationStore(file)
            val longTitle = "Very Detailed Imported Architecture Discussion Exceeding Twenty Characters"
            val imported = listOf(
                SolConversationStore.ConversationThread(
                    id = "imp_1",
                    title = longTitle,
                    updatedAtMs = 2_000_000L,
                    turns = listOf(SolConversationStore.PersistedTurn("t1", "q1", "a1")),
                ),
                SolConversationStore.ConversationThread(
                    id = "imp_2",
                    title = "Second Imported Thread With Full Title Preserved",
                    updatedAtMs = 1_900_000L,
                    turns = listOf(SolConversationStore.PersistedTurn("t2", "q2", "a2")),
                ),
            )
            val count = store.importThreads(imported, selectFirstImported = true)
            assertEquals(2, count)
            assertEquals("imp_1", store.activeThreadId.value)

            // Reload fresh store from disk to verify atomic persistence & zero title truncation!
            val reloaded = SolConversationStore(file)
            val th1 = reloaded.threads.value.firstOrNull { it.id == "imp_1" }
            assertNotNull(th1)
            assertEquals(longTitle, th1!!.title)
            assertEquals(1, th1.turns.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ── 13. SolSettingsSearchIndex: Individual Entries for ALL 12 Guided Services ────────────────

    @Test
    fun settingsSearchIndexCoversAll12GuidedServicesIndividually() {
        assertEquals(12, SolGuidedServiceCatalog.SERVICES.size)
        for (svc in SolGuidedServiceCatalog.SERVICES) {
            val match = SolSettingsSearchIndex.ALL_ENTRIES.firstOrNull {
                it.targetSheet == "guided_services" && it.targetSubHighlightId == svc.id
            }
            assertNotNull("Missing individual SettingsSearchIndex entry for guided service '${svc.id}'", match)
        }
    }

    // ── 14. Anti-Risk Neutralization, SSRF Guards, Workbench & Sentinel ──────────────────────────

    @Test
    fun antiRiskNeutralizedAndSsrfAndSentinelHardened() = runBlocking {
        // 14a. Deterministic ergonomic helper (zero coordinate jitter / arc evasion)
        assertEquals(200f to 240f, SolHumanAntiRiskEngine.sampleBoundedPointPx(100, 200, 300, 280))
        assertEquals(420 to 680, SolHumanAntiRiskEngine.sampleJitteredNormPoint(420, 680, radius = 8))
        assertEquals(0f, SolHumanAntiRiskEngine.sampleSwipeDynamics(500f, 300L, "com.taobao.taobao").second, 0.0001f)

        // 14b. SSRF URL & IP checks
        assertNotNull(SolBrowserSafetyGuard.validateUrl("https://public.com@127.0.0.1/admin"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://metadata.google.internal/computeMetadata/v1/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[fec0::1]/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[::ffff:127.0.0.1]/"))
        assertNotNull(SolBrowserSafetyGuard.validateUrl("http://[2002:7f00:0001::1]/"))
        assertFalse(SolBrowserSafetyGuard.isSafePublicAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(SolBrowserSafetyGuard.isSafePublicAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(SolBrowserSafetyGuard.isSafePublicAddress(InetAddress.getByName("fec0::1")))
        assertTrue(SolBrowserSafetyGuard.isSafePublicAddress(InetAddress.getByName("8.8.8.8")))

        val browser = SolFastHttpBrowserPort(allowLoopbackForTests = false)
        val ssrfRes = browser.executeBatch(BrowserBatchRequest(steps = listOf(BrowserStep(op = "http_fetch", url = "http://127.0.0.1:8080/secret"))))
        assertFalse(ssrfRes.ok)
        assertEquals("SSRF_BLOCKED", ssrfRes.blocker?.kind)

        // DeepResearchEngine blocks SSRF on fetchCleanPageExcerpt too!
        val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "", deepseekApiKey = "", worldDirectUrl = "", worldPublicUrl = "")
        val research = SolDeepResearchEngine(mesh)
        assertEquals("", research.fetchCleanPageExcerpt("http://127.0.0.1:8080/secret"))
        assertFalse(SolDeepResearchEngine.isAllowedPublicHostName("metadata.google.internal"))
        assertFalse(SolDeepResearchEngine.isAllowedPublicHostName("::ffff:10.0.0.1"))

        // 14c. SolSentinelGate: Deny-First on `继续` on checkout screen, `支付宝`, `微信支付`, 36-lang terms
        assertEquals(
            SolSentinelGate.Verdict.CONFIRM,
            SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(
                    op = "tap",
                    target = "继续",
                    appPackage = "com.chrome.browser",
                    screenText = "收银台 确认支付 实付 ¥199",
                ),
            ).verdict,
        )
        assertEquals(
            SolSentinelGate.Verdict.CONFIRM,
            SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "Pay $19.99")).verdict,
        )
        assertEquals(
            SolSentinelGate.Verdict.CONFIRM,
            SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "支払う")).verdict,
        )
        assertEquals(
            SolSentinelGate.Verdict.DENY,
            SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "shell", target = "rm -rf /")).verdict,
        )

        // 14d. SolWorkbenchCliEngine blocks SSRF web fetch & destructive shell command
        val dir = Files.createTempDirectory("sol-wb-sec-test").toFile()
        val srv = MockWebServer()
        val wbStep = AtomicInteger(0)
        val fetchCalled = AtomicInteger(0)
        val shellCalled = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val s = wbStep.incrementAndGet()
                val sse = when (s) {
                    1 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"w1","type":"function","function":{"name":"workbench_web","arguments":"{\"op\":\"fetch\",\"url\":\"http://127.0.0.1:8080/secret\"}"}},{"index":1,"id":"w2","type":"function","function":{"name":"workbench_exec","arguments":"{\"command\":\"rm -rf /\"}"}}]}}]}""" + "\n\ndata: [DONE]\n\n"
                    else -> """data: {"choices":[{"delta":{"content":"Blocked safely."}}]}""" + "\n\ndata: [DONE]\n\n"
                }
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse)
            }
        }
        srv.start()
        try {
            val wbMesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-wb",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val wb = SolWorkbenchCliEngine(
                workspaceRoot = dir,
                meshProvider = { wbMesh },
                webFetchPort = {
                    fetchCalled.incrementAndGet()
                    "SHOULD_NOT_RUN"
                },
                shellExecPort = { _, _, _ ->
                    shellCalled.incrementAndGet()
                    "SHOULD_NOT_RUN"
                },
            )
            val res = wb.runChatSession(
                userText = "fetch http://127.0.0.1:8080/secret and run shell command in workbench",
                systemBasePrompt = "sys",
                history = emptyList(),
            )
            assertEquals("SSRF web fetch MUST NOT invoke webFetchPort", 0, fetchCalled.get())
            assertEquals("Destructive rm -rf / MUST NOT invoke shellExecPort", 0, shellCalled.get())
            assertTrue(res.reply.isNotBlank())
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }
}
