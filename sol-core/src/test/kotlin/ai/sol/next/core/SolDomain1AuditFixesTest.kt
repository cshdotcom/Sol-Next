package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedActionValidator
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.chat.SolTaskReportStore
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolActionContractVerifier
import ai.sol.next.core.graph.SolNegativeSampleStore
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.hyper.SolKnowledgeSkillCompiler
import ai.sol.next.core.hyper.SolSkillBookEngine
import ai.sol.next.core.hyper.SolSuperToolkitEngine
import ai.sol.next.core.hyper.SolTokenSaverEngine
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import ai.sol.next.core.v2.SolEffectLevel
import ai.sol.next.core.v2.SolGuardEdge
import ai.sol.next.core.v2.SolMarkdownMemoryStore
import ai.sol.next.core.v2.SolSelectorEClass
import ai.sol.next.core.v2.SolTraceJitVm
import ai.sol.next.core.v2.SolUiElement
import ai.sol.next.core.v2.SolUiScreen
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SolDomain1AuditFixesTest {

    // --------------------------------------------------------- 1. SolPrivacyRedactor (Pass 1 #47)

    @Test
    fun privacyRedactorRedactsQuotedJsonAndYamlSecretsPreservingQuotes() {
        val jsonSample = """{"password": "MySuperSecret123!", "api_key": "tok_live_987654", "token": null, "secret": false}"""
        val redacted = SolPrivacyRedactor.redact(jsonSample)
        assertFalse("Secret password leaked: $redacted", redacted.contains("MySuperSecret123!"))
        assertFalse("API key leaked: $redacted", redacted.contains("tok_live_987654"))
        assertTrue("Expected valid JSON quotes preserved: $redacted", redacted.contains("\"password\": \"[敏感凭据已本机脱敏]\""))
        assertTrue("Expected null literal untouched: $redacted", redacted.contains("\"token\": null"))
        assertTrue("Expected false literal untouched: $redacted", redacted.contains("\"secret\": false"))

        val yamlSample = "auth_token: 'xyz987654321'"
        val redactedYaml = SolPrivacyRedactor.redact(yamlSample)
        assertFalse(redactedYaml.contains("xyz987654321"))
        assertTrue(redactedYaml.contains("'[敏感凭据已本机脱敏]'"))
    }

    // --------------------------------------------------------- 2. SolBrowserSafetyGuard SSRF (Pass 1 #48)

    @Test
    fun browserSafetyGuardBlocksIpv6AndObfuscatedLoopbackAndAllowsPublicUrls() {
        val blockedUrls = listOf(
            "http://[::1]:8080/admin",
            "http://[::ffff:127.0.0.1]/secret",
            "http://[::ffff:10.0.0.1]/internal",
            "http://[fc00::1]/ula",
            "http://[fd12:3456:789a::1]/ula",
            "http://[fe80::1]/linklocal",
            "http://2130706433/decimal-loopback",
            "http://0x7f000001/hex-loopback",
            "http://169.254.169.254/latest/meta-data/",
            "file:///etc/passwd",
        )
        for (u in blockedUrls) {
            val blocker = SolBrowserSafetyGuard.validateUrl(u)
            assertNotNull("Expected SSRF blocker for $u", blocker)
            assertEquals("SSRF_BLOCKED", blocker?.kind)
        }
        assertNull(SolBrowserSafetyGuard.validateUrl("https://example.com/articles/1"))
    }

    // --------------------------------------------------------- 3. SolTokenSaverEngine (Pass 1 #68, Pass 2 #67)

    @Test
    fun tokenSaverDoesNotEvaluateDatesOrPhoneNumbersAndPreservesAtomicToolCallPairs() {
        val saver = SolTokenSaverEngine()
        assertNull("ISO date must not be subtracted", saver.tryZeroTokenAnswer("2026-12-01"))
        assertNull("Slash date must not be divided", saver.tryZeroTokenAnswer("2026/12/01"))
        assertNull("Hotline must not be subtracted", saver.tryZeroTokenAnswer("400-800-8888"))
        assertNull("Zero-padded code must not be subtracted", saver.tryZeroTokenAnswer("09-25"))

        val math = saver.tryZeroTokenAnswer("(128 + 36) * 1.15")
        assertNotNull(math)
        assertTrue("Expected 188.6 in $math", math!!.contains("188.6"))

        val messages = mutableListOf(
            SolMeshClient.ChatMessage(role = "system", content = "System prompt"),
            SolMeshClient.ChatMessage(role = "user", content = "Root goal"),
        )
        for (i in 1..14) {
            val pad = "x".repeat(1_200)
            messages += SolMeshClient.ChatMessage(
                role = "assistant",
                content = "",
                toolCalls = listOf(SolMeshClient.ToolCall(id = "tc_$i", name = "ui_click", argumentsJson = """{"id":$i}""")),
            )
            messages += SolMeshClient.ChatMessage(
                role = "tool",
                toolCallId = "tc_$i",
                content = "step $i ok $pad",
            )
        }
        val outcome = saver.compactMessagesToBudget(messages, contextWindow = 4_096, goalMessageIndex = 1, keepTailCount = 3)
        assertTrue("Expected compaction to trigger (before=${outcome.tokensBefore}, after=${outcome.tokensAfter})", outcome.compacted)
        // Verify ZERO orphan role="tool" messages exist without their preceding assistant(tool_calls)!
        val declaredCallIds = HashSet<String>()
        for (m in outcome.messages) {
            if (m.role == "assistant") {
                m.toolCalls.forEach { declaredCallIds += it.id }
            }
            if (m.role == "tool") {
                assertTrue("Orphan tool response ${m.toolCallId} found after compaction!", m.toolCallId in declaredCallIds)
            }
        }
    }

    // --------------------------------------------------------- 4. SolGroundedActionValidator (Pass 2 #68)

    @Test
    fun coordinateCanonicalizerHandlesPixelsIntegerOneUnitFloatsAndScreenBucket() {
        // Pixel coordinates > 1000 scale proportionally using snapshot dimensions instead of clamping to 999
        val pxArgs = buildJsonObject { put("x", 540); put("y", 1800) }
        val scaled = SolGroundedActionValidator.canonicalizeCoordinates(pxArgs, screenWidthPx = 1080, screenHeightPx = 2400)
        assertEquals(500, scaled["x"]?.jsonPrimitive?.intOrNull)
        assertEquals(749, scaled["y"]?.jsonPrimitive?.intOrNull)

        // Integer x=1 in 0..999 space must NOT be corrupted into 999
        val intOne = buildJsonObject { put("x", 1); put("y", 500) }
        val kept = SolGroundedActionValidator.canonicalizeCoordinates(intOne, screenWidthPx = 1080, screenHeightPx = 2400)
        assertEquals(1, kept["x"]?.jsonPrimitive?.intOrNull)
        assertEquals(500, kept["y"]?.jsonPrimitive?.intOrNull)

        // Unit float [0.0..1.0] still scales cleanly to 0..999
        val unitFloat = buildJsonObject { put("x", 0.5); put("y", 1.0) }
        val scaledUnit = SolGroundedActionValidator.canonicalizeCoordinates(unitFloat)
        assertEquals(499, scaledUnit["x"]?.jsonPrimitive?.intOrNull)
        assertEquals(999, scaledUnit["y"]?.jsonPrimitive?.intOrNull)

        // Dead-tap blacklist respects foldable screenBucket
        val negStore = SolNegativeSampleStore()
        negStore.recordDeadTap("com.demo.app", "Main", "unfolded", 300, 400, forceBlacklist = true)
        val snap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.demo.app",
            activity = "Main",
            widthPx = 1080,
            heightPx = 2400,
            structuralHash = "h1",
            elements = listOf(
                UiElement(1, "btn", "首页", bounds = UiBounds(20, 40, 200, 120), clickable = true),
                UiElement(2, "btn", "设置", bounds = UiBounds(600, 40, 900, 120), clickable = true),
            ),
        )
        val unfoldedVerdict = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("x", 300); put("y", 400) },
            snapshot = snap,
            negativeStore = negStore,
            screenBucket = "unfolded",
        )
        val foldedVerdict = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("x", 300); put("y", 400) },
            snapshot = snap,
            negativeStore = negStore,
            screenBucket = "folded",
        )
        assertTrue(unfoldedVerdict is SolGroundedActionValidator.Verdict.Rejected)
        assertTrue(foldedVerdict is SolGroundedActionValidator.Verdict.Approved)
    }

    // --------------------------------------------------------- 5. SolTaskReportStore (Pass 2 #67)

    @Test
    fun taskReportRecallRejectsNormalSportsFinanceMedicalTopics() {
        assertFalse(SolTaskReportStore.isDirectReportRecallIntent("欧冠第1轮结果怎么样"))
        assertFalse(SolTaskReportStore.isDirectReportRecallIntent("上一轮牛市是什么时候"))
        assertFalse(SolTaskReportStore.isDirectReportRecallIntent("查一下体检报告注意事项"))
        assertFalse(SolTaskReportStore.isDirectReportRecallIntent("看看苹果最新财报"))

        assertTrue(SolTaskReportStore.isDirectReportRecallIntent("把第1轮的报告查给我看"))
        assertTrue(SolTaskReportStore.isDirectReportRecallIntent("看看历史报告"))
    }

    // --------------------------------------------------------- 6. Instruction Following Upgrade (User Req #1)

    @Test
    fun instructionContractExtractsProhibitionsLiteralsSteerOverridesAndBlocksViolations() {
        val contract = SolGroundedAgent.extractInstructionContract(
            goalText = "给张三写一条消息「明早9点开会」，只输入不要发送，也别删除旧记录",
            steers = emptyList(),
        )
        assertTrue(contract.hasConstraints)
        assertTrue(contract.forbidSend)
        assertTrue(contract.forbidDelete)
        assertFalse(contract.forbidOrderOrPay)
        assertTrue(contract.exactLiterals.any { it.contains("明早9点开会") })

        // ui_type(submit=true) is deterministically downgraded to submit=false
        val typeGuard = SolGroundedAgent.checkHardProhibitionGuard(
            toolName = "ui_type",
            args = buildJsonObject { put("text", "明早9点开会"); put("submit", true) },
            targetLabel = "输入框",
            contract = contract,
        )
        assertFalse(typeGuard.blocked)
        assertNotNull(typeGuard.downgradedArgs)
        assertEquals(false, typeGuard.downgradedArgs?.get("submit")?.jsonPrimitive?.booleanOrNull)

        // ui_click on 发送 is deterministically blocked
        val clickSendGuard = SolGroundedAgent.checkHardProhibitionGuard(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 5) },
            targetLabel = "发送",
            contract = contract,
        )
        assertTrue(clickSendGuard.blocked)

        // ui_action_chain containing a click by #id on a "发送" button is deterministically blocked
        val snap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.tencent.mm",
            activity = "ChatUI",
            structuralHash = "h_chat",
            elements = listOf(
                UiElement(5, "btn", "发送", bounds = UiBounds(820, 900, 980, 960), clickable = true),
            ),
        )
        val chainGuard = SolGroundedAgent.checkHardProhibitionGuard(
            toolName = "ui_action_chain",
            args = buildJsonObject {
                put("steps", buildJsonArray {
                    add(buildJsonObject { put("op", "type"); put("text", "明早9点开会") })
                    add(buildJsonObject { put("op", "click"); put("id", 5) })
                })
            },
            targetLabel = "",
            contract = contract,
            snapshot = snap,
        )
        assertTrue(chainGuard.blocked)

        // Order/pay prohibition blocks clicking 提交订单
        val shopContract = SolGroundedAgent.extractInstructionContract("帮我加入购物车，停在结算页不要下单")
        assertTrue(shopContract.forbidOrderOrPay)
        val payGuard = SolGroundedAgent.checkHardProhibitionGuard(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 9) },
            targetLabel = "提交订单",
            contract = shopContract,
        )
        assertTrue(payGuard.blocked)

        // Latest user steer can explicitly override a prior send prohibition
        val overridden = SolGroundedAgent.extractInstructionContract(
            goalText = "给张三输入「收到」，先别发送",
            steers = listOf("确认没问题，现在帮我发送吧"),
        )
        assertFalse("Latest steer should lift forbidSend", overridden.forbidSend)
        assertEquals(1, overridden.activeSteers.size)

        // Instruction contract survives >26 message compaction in buildBoundedMultimodalWindow!
        val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "http://127.0.0.1:1", deepseekApiKey = "k")
        val rsi = RsiSkillCompiler(File.createTempFile("rsi_ic", ".json"))
        val dummyOs = object : OsDriverPort {
            override fun isConnected() = true
            override fun readUiGraphSummary() = ""
            override suspend fun tap(xNorm: Int, yNorm: Int) = ""
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ""
            override suspend fun openApp(query: String) = ""
            override suspend fun globalAction(action: String) = ""
        }
        val agent = SolGroundedAgent(mesh, rsi, dummyOs)
        val longMsgs = mutableListOf(
            SolMeshClient.ChatMessage(role = "system", content = "sys"),
            SolMeshClient.ChatMessage(role = "user", content = "goal"),
        )
        repeat(18) { idx ->
            longMsgs += SolMeshClient.ChatMessage(
                role = "assistant",
                content = "",
                toolCalls = listOf(SolMeshClient.ToolCall("c$idx", "ui_click", """{"id":1}""")),
            )
            longMsgs += SolMeshClient.ChatMessage(role = "tool", toolCallId = "c$idx", content = "ok $idx")
        }
        val contractText = contract.formatPromptBlock()
        val bounded = agent.buildBoundedMultimodalWindow(
            all = longMsgs,
            goalIdx = 1,
            completedSteps = 18,
            instructionContract = contractText,
        )
        assertTrue(
            "Instruction contract must never be pruned after compaction",
            bounded.any { it.content.contains("严格指令遵循契约") && it.content.contains("明早9点开会") },
        )
    }

    @Test
    fun midBatchUserSteerPreemptsRemainingToolCallsAndForcesHighReasoning() = runBlocking {
        val server = MockWebServer()
        // Round 1 returns TWO tool calls; during tool call 1, user injects a live steer -> tool call 2 MUST be preempted!
        val round1Sse = buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_a","type":"function","function":{"name":"ui_click","arguments":"{\"id\":1}"}},{"index":1,"id":"tc_b","type":"function","function":{"name":"ui_click","arguments":"{\"id\":2}"}}]}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
        val round2Sse = buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_done","type":"function","function":{"name":"task_finish","arguments":"{\"status\":\"done\",\"summary\":\"已严格遵从您的中途纠偏指令，立即停止点击后续按钮并为您汇报：当前界面已停留在「商品A」详情页，未触发提交订单。\\n\\n### 当前状态\\n- 已完成：打开并停留在商品A页面\\n- 已拦截：跳过提交订单操作，等待您的下一步指示\"}"}}]}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
        val polishFallbackSse = buildString {
            append("""data: {"choices":[{"delta":{"content":"已按用户最新纠偏指令停止后续操作并汇报当前商品详情。"}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
        val reqBodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        val callCount = java.util.concurrent.atomic.AtomicInteger(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                reqBodies += request.body.readUtf8()
                return when (callCount.incrementAndGet()) {
                    1 -> MockResponse().setHeader("Content-Type", "text/event-stream").setBody(round1Sse)
                    2 -> MockResponse().setHeader("Content-Type", "text/event-stream").setBody(round2Sse)
                    else -> MockResponse().setHeader("Content-Type", "text/event-stream").setBody(polishFallbackSse)
                }
            }
        }
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_steer", ".json"))
            val steerBus = LiveSteerBus(rootGoal = "点击商品A查看详情")
            val clickedIds = mutableListOf<Int>()
            val snap1 = UiSnapshot(
                snapshotId = 1L,
                pkg = "com.demo.shop",
                activity = "Home",
                structuralHash = "h_shop_1",
                elements = listOf(
                    UiElement(1, "btn", "商品A", bounds = UiBounds(20, 120, 480, 260), clickable = true),
                    UiElement(2, "btn", "提交订单", bounds = UiBounds(520, 880, 960, 960), clickable = true),
                ),
            )
            val snap2 = snap1.copy(snapshotId = 2L, structuralHash = "h_shop_2")
            var snapCalls = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
                    snapCalls++
                    return if (snapCalls <= 1) snap1 else snap2
                }
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    val targetId = id ?: 0
                    clickedIds += targetId
                    if (targetId == 1) {
                        // User sends a mid-batch steering directive right after step 1!
                        steerBus.enqueue("停下不要点了，直接汇报当前商品")
                    }
                    return GroundedActionResult(ok = true, method = "node", summary = "clicked #$targetId")
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("点击商品A查看详情", steerBus = steerBus).toList()
            assertEquals("Tool call #2 must be preempted by mid-batch user steer!", listOf(1), clickedIds)
            assertTrue(events.any { it is CognitiveEvent.Completed })

            assertTrue("Expected at least 2 LLM requests, got ${reqBodies.size}", reqBodies.size >= 2)
            val req2Body = reqBodies[1]
            assertTrue("Expected preemption tool response in round 2", req2Body.contains("检测到用户中途新指令"))
            assertTrue("Expected instruction contract in round 2", req2Body.contains("严格指令遵循契约"))
        } finally {
            server.shutdown()
        }
    }

    // --------------------------------------------------------- 7. Text-Model Multimodal Upgrade (User Req #2)

    @Test
    fun textModelVisionDistillerForwardsGoalAndScreenContextAndActivatesMultimodalPlaybook() = runBlocking {
        val capturedQuestions = mutableListOf<String>()
        val mesh = SolMeshClient(
            routerBaseUrl = "",
            deepseekBaseUrl = "http://127.0.0.1:1",
            deepseekApiKey = "test-key",
        )
        mesh.visionDistiller = { _, _, q ->
            capturedQuestions += q
            "[🎵 抖音/短视频互动控制面板] 红心(920,620)[未赞] 评论(920,720)"
        }

        val msgs = listOf(
            SolMeshClient.ChatMessage(role = "system", content = "sys"),
            SolMeshClient.ChatMessage(role = "user", content = "刷抖音找美食视频并点赞评论"),
            SolMeshClient.ChatMessage(role = "tool", toolCallId = "tc_1", content = "已打开抖音首页"),
            SolMeshClient.ChatMessage(
                role = "user",
                content = "",
                imageBase64Png = "iVBORw0KGgo=",
                imageMime = "image/jpeg",
            ),
        )
        val distilled = mesh.distillImagesForTextModel(msgs)
        assertEquals(1, capturedQuestions.size)
        assertTrue("Expected root goal forwarded to distiller: ${capturedQuestions[0]}", capturedQuestions[0].contains("刷抖音找美食视频"))
        assertTrue("Expected recent tool context forwarded: ${capturedQuestions[0]}", capturedQuestions[0].contains("已打开抖音首页"))
        assertNull("Image payload must be stripped for text-only model", distilled.last().imageBase64Png)
        assertTrue("Distilled description must be injected", distilled.last().content.contains("[🧠 跨模态视觉解析"))
        assertTrue("Distilled controls must be preserved", distilled.last().content.contains("红心(920,620)[未赞]"))

        // Playbook activation matrix
        assertTrue(
            SolGroundedAgent.shouldInjectTextModelMultimodalPlaybook(
                nativeVisionCapable = false,
                hasVisionDistiller = true,
                intent = "帮我刷抖音点赞并评论",
            ),
        )
        assertTrue(
            SolGroundedAgent.shouldInjectTextModelMultimodalPlaybook(
                nativeVisionCapable = false,
                hasVisionDistiller = true,
                intent = "看这个视频总结一下讲了什么",
                currentPkg = "tv.danmaku.bili",
            ),
        )
        assertTrue(
            SolGroundedAgent.shouldInjectTextModelMultimodalPlaybook(
                nativeVisionCapable = false,
                hasVisionDistiller = true,
                intent = "帮我玩一局王者荣耀",
            ),
        )
        assertFalse(
            "Native vision models should not receive text-only proxy playbook",
            SolGroundedAgent.shouldInjectTextModelMultimodalPlaybook(
                nativeVisionCapable = true,
                hasVisionDistiller = true,
                intent = "帮我刷抖音点赞",
            ),
        )
        assertFalse(
            "Plain non-media tasks should not inject game/video playbook",
            SolGroundedAgent.shouldInjectTextModelMultimodalPlaybook(
                nativeVisionCapable = false,
                hasVisionDistiller = true,
                intent = "打开系统设置关闭蓝牙",
                currentPkg = "com.android.settings",
            ),
        )
    }

    // --------------------------------------------------------- 8. Engines & Stores Fixes (Pass 1 #53/#68, Pass 2 #71/#74/#75/#78)

    @Test
    fun enginesAndStoresFixesHoldUnderEdgeCasesAndConcurrency() = runBlocking {
        // Tool namespace prefix stripping (Pass 2 #71)
        assertEquals("ui_click", SolAnyModelMasterEngine.normalizeGroundedToolName("default_api:ui_click", "{}").first)
        assertEquals("ui_click", SolAnyModelMasterEngine.normalizeGroundedToolName("functions.click", """{"x":100,"y":200}""").first)
        assertEquals("task_finish", SolAnyModelMasterEngine.normalizeGroundedToolName("tools.task_finish", "{}").first)

        // SuperToolkit ReDoS guard + arg fallback (Pass 1 #68, Pass 2 #71)
        val t0 = System.nanoTime()
        val redosOut = SolSuperToolkitEngine.regexTest("a".repeat(30) + "!", "(a+)+$")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected ReDoS guard error, got: $redosOut", redosOut.startsWith("✗"))
        assertTrue("ReDoS guard took too long: ${elapsedMs}ms", elapsedMs < 2_000L)

        val unitOut = SolSuperToolkitEngine.execute("unit_convert", "100 km", arg1 = "mi")
        assertFalse("Unit conversion should succeed: $unitOut", unitOut.startsWith("✗"))
        assertTrue(unitOut.contains("62.13"))

        // Private release mirror policy (Pass 1 #53)
        val privateMirrors = SolReleaseUpdater.buildDownloadMirrors(
            rawUrl = "https://github.com/org/private-repo/releases/download/v1/app.apk",
            allowPublicProxies = false,
        )
        assertTrue(privateMirrors.none { it.contains("gh-proxy") || it.contains("ghfast") || it.contains("ghproxy") })

        // SolMarkdownMemoryStore edits/deletes plain bullets without <!-- id:... --> (Pass 2 #74)
        val memDir = Files.createTempDirectory("sol_mem_fix").toFile()
        try {
            val store = SolMarkdownMemoryStore(memDir)
            val memFile = store.getFile("MEMORY.md")
            store.putFile("MEMORY.md", "# Memory\n\n## General\n- Plain bullet without metadata\n", memFile.etag)
            val plainItem = store.listItems().first { it.text == "Plain bullet without metadata" }
            val patched = store.patchItem(plainItem.id, newText = "Updated plain bullet")
            assertNotNull(patched)
            assertTrue(store.listItems().any { it.text == "Updated plain bullet" })
            val receipt = store.deleteItem(plainItem.id)
            assertNotNull(receipt)
            assertFalse(store.listItems().any { it.text == "Updated plain bullet" })
            val restored = store.undoDelete(receipt!!.undoToken)
            assertNotNull(restored)
            assertEquals(1, store.listItems().count { it.text == "Updated plain bullet" })
        } finally {
            memDir.deleteRecursively()
        }

        // SolKnowledgeSkillCompiler.toggleEnabled syncs with SolSkillBookEngine (Pass 2 #75)
        val kbDir = Files.createTempDirectory("sol_kb_fix").toFile()
        try {
            val skillBook = SolSkillBookEngine()
            val compiler = SolKnowledgeSkillCompiler(dataDir = kbDir, skillBook = skillBook)
            val compiled = compiler.addAndCompileKnowledge(
                title = "报销规范",
                rawContent = "所有差旅发票需在周五前提交财务系统",
                explicitTriggersCsv = "报销,发票",
            )
            assertNotNull(skillBook.getSkill(compiled.id))
            compiler.toggleEnabled(compiled.id, false)
            assertNull("Disabling knowledge skill must remove it from SkillBook", skillBook.getSkill(compiled.id))
            compiler.toggleEnabled(compiled.id, true)
            assertNotNull("Re-enabling knowledge skill must re-register it in SkillBook", skillBook.getSkill(compiled.id))
        } finally {
            kbDir.deleteRecursively()
        }

        // SolActionContractVerifier honors submit=true (Pass 2 #78)
        var submittedCalled = false
        val verifier = SolActionContractVerifier(SolNegativeSampleStore())
        val typeOutcome = verifier.verifyAndHealType(
            expectedText = "hello",
            clearFirst = true,
            submit = true,
            ctx = SolActionContractVerifier.ActionContext(pkg = "com.demo.chat"),
            exec = object : SolActionContractVerifier.TypeExecutors {
                override fun isSolImeAvailable() = false
                override suspend fun writeViaActionSetText(text: String, clearFirst: Boolean) = true
                override suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean) = false
                override suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean) = false
                override suspend fun readFocusedNode() = SolActionContractVerifier.FocusedNodeReadback(
                    available = true,
                    text = "hello",
                    isEditable = true,
                )
                override suspend fun submitAction(): Boolean {
                    submittedCalled = true
                    return true
                }
            },
            tierSettleMs = 0L,
        )
        assertTrue(typeOutcome.verified)
        assertTrue("Expected submitAction() invoked when submit=true", submittedCalled)

        // SolTraceJitVm concurrent E-Graph & sideExits thread safety (Pass 1 #68)
        val vm = SolTraceJitVm()
        val edge = SolGuardEdge(
            fromScreen = "App/Main",
            op = "tap",
            selector = SolSelectorEClass(canonical = "OldBtn", role = "button", ordinal = 0, effect = SolEffectLevel.E2_STAGED),
        )
        val pool = Executors.newFixedThreadPool(4)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        repeat(4) { t ->
            pool.submit {
                try {
                    repeat(100) { iter ->
                        val scr = SolUiScreen("App", "Main", listOf(SolUiElement("button", "Alias_${t}_$iter")))
                        vm.resolveSelectorWithEGraph(scr, edge, "OldBtn")
                        val modal = SolUiScreen("App", "Modal_$iter", listOf(SolUiElement("button", "Dismiss")))
                        vm.detectBenignPopupDismiss(modal, edge)
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertTrue("Expected zero concurrency errors, got: $errors", errors.isEmpty())
    }
}
