/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedActionValidator
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.chat.SolTaskReportStore
import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.frontier.SolGenMiniAppEngine
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolNegativeSampleStore
import ai.sol.next.core.hyper.SolBlockerStateMachine
import ai.sol.next.core.hyper.SolKnowledgeSkillCompiler
import ai.sol.next.core.hyper.SolSkillBookEngine
import ai.sol.next.core.hyper.SolSuperToolkitEngine
import ai.sol.next.core.memory.SolTitansMemory
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.v2.ApprovalView
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.SolMarkdownMemoryStore
import ai.sol.next.core.v2.SolSentinelGate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SolTeam3BlitzFixesTest {

    private fun sseToolCall(id: String, name: String, argsJson: String): String {
        val escaped = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"$id\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":\"$escaped\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
    }

    private fun dummyAgent(
        mesh: SolMeshClient = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "http://127.0.0.1:1", deepseekApiKey = "k"),
        os: OsDriverPort = object : OsDriverPort {
            override fun isConnected() = true
            override fun readUiGraphSummary() = ""
            override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
            override suspend fun openApp(query: String) = "ok"
            override suspend fun globalAction(action: String) = "ok"
        },
        skillBook: SolSkillBookEngine? = null,
    ): SolGroundedAgent = SolGroundedAgent(
        mesh = mesh,
        rsi = RsiSkillCompiler(File.createTempFile("rsi_t3_", ".json")),
        rawOs = os,
        skillBook = skillBook,
    )

    // --------------------------------------------------------- 1A. OOM Image Pruning (Neon #92)

    @Test
    fun pruneHistoricalImagesInPlacePreventsLongHorizonGameOomAndPreservesRound1Upload() {
        val agent = dummyAgent()
        val messages = mutableListOf(
            SolMeshClient.ChatMessage(role = "system", content = "sys"),
            SolMeshClient.ChatMessage(role = "user", content = "user upload", imageBase64Png = "USER_UPLOAD_B64"),
        )
        // Round 1: adding a new screenshot preserves the initial user-uploaded attachment at goalIdx=1
        agent.pruneHistoricalImagesInPlace(messages, preserveGoalIdx = 1, keepUserUploadedGoalAttachment = true)
        messages += SolMeshClient.ChatMessage(role = "user", content = "frame 1", imageBase64Png = "FRAME_1")
        assertEquals("USER_UPLOAD_B64", messages[1].imageBase64Png)
        assertEquals("FRAME_1", messages[2].imageBase64Png)

        // Rounds 2..40 (30-min 《问道》 session): every new screenshot clears ALL earlier screenshots in RAM!
        for (r in 2..40) {
            agent.pruneHistoricalImagesInPlace(messages, preserveGoalIdx = 1, keepUserUploadedGoalAttachment = false)
            messages += SolMeshClient.ChatMessage(role = "user", content = "frame $r", imageBase64Png = "FRAME_$r")
            val retainedImages = messages.count { it.imageBase64Png != null }
            assertEquals("Only the newest screenshot should remain in RAM at round $r", 1, retainedImages)
        }
        assertNull(messages[1].imageBase64Png)
        assertEquals("FRAME_40", messages.last().imageBase64Png)
    }

    // --------------------------------------------------------- 1B + 2. Blocker State Machine (Dense >14 & Game Canvas)

    @Test
    fun blockerStateMachineHandlesDense15ElementPaymentScreenAndPreventsGame1FrameFalseAbort() {
        // 1. Deny-First: dense 15-element payment password screen MUST immediately trigger HANDOFF_TO_USER on hit 1!
        val hit1 = SolBlockerStateMachine.assess(
            screenOrDomText = "收银台 请输入支付密码 1 2 3 4 5 6 7 8 9 0 忘记密码 余额 银行卡 取消 确定",
            elementCount = 15,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD, hit1.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, hit1.action)
        assertEquals(
            SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD,
            SolBlockerStateMachine.detectRawBlockerKind("收银台 请输入支付密码", isGameOrCanvas = false),
        )

        // Dense feed LOGIN_OR_AUTH (non-payment) still requires 2 consecutive hits before HANDOFF_TO_USER
        val loginHit1 = SolBlockerStateMachine.assess(
            screenOrDomText = "请先登录 首页 推荐 关注 热榜 视频 商城 我的 消息 搜索 发现 分类 附近 直播 收藏 设置",
            elementCount = 15,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.LOGIN_OR_AUTH, loginHit1.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.CONTINUE, loginHit1.action)

        val loginHit2 = SolBlockerStateMachine.assess(
            screenOrDomText = "请先登录 首页 推荐 关注 热榜 视频 商城 我的 消息 搜索 发现 分类 附近 直播 收藏 设置",
            elementCount = 15,
            consecutiveBlockerHits = 2,
            isGameOrCanvas = false,
        )
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, loginHit2.action)

        // 2. Game/Canvas surface (elements.size == 0): ordinary in-game OCR ("请先登录" / "操作过于频繁") NEVER aborts!
        val gameOcrNoise = SolBlockerStateMachine.assess(
            screenOrDomText = "问道 师门任务 请先登录领取奖励 操作过于频繁",
            elementCount = 0,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = true,
        )
        assertEquals(SolBlockerStateMachine.RecoveryAction.CONTINUE, gameOcrNoise.action)
        assertEquals(SolBlockerStateMachine.BlockerKind.NONE, SolBlockerStateMachine.detectRawBlockerKind("问道 请先登录", isGameOrCanvas = true))

        // Game/Canvas genuine payment/CAPTCHA MUST trigger immediate HANDOFF_TO_USER on hit 1 (zero first-hit bypass!)
        val gamePay1 = SolBlockerStateMachine.assess(
            screenOrDomText = "请输入支付密码 确认支付 ¥6",
            elementCount = 0,
            consecutiveBlockerHits = 1,
            isGameOrCanvas = true,
        )
        assertEquals(SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD, gamePay1.kind)
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, gamePay1.action)
    }

    // --------------------------------------------------------- 1C. Honest DONE Verification (6.1-sol #9 + 6.2-astra #2)

    @Test
    fun honestDoneVerificationMarksUnverifiedFalseAfterMaxVerifyNudgesAndDoesNotRecordLearnedSuccess() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        sseToolCall(
                            "tc_fake_done",
                            "task_finish",
                            """{"status":"done","summary":"由于步数限制尚未查完，先汇报到这里。","evidence":"fake"}""",
                        ),
                    )
        }
        server.start()
        val skillBookDir = Files.createTempDirectory("sb_honest_done").toFile()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test-honest",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val sb = SolSkillBookEngine(File(skillBookDir, "skills.json"))
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.taobao.taobao"
                override fun readUiGraphSummary() = "pkg=com.taobao.taobao"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = 1L,
                        pkg = "com.taobao.taobao",
                        activity = "OrderList",
                        structuralHash = "h_ord",
                        elements = listOf(UiElement(1, "text", "订单列表", bounds = UiBounds(20, 40, 400, 120))),
                    )
            }
            val agent = dummyAgent(mesh = mesh, os = fakeOs, skillBook = sb)
            val events = agent.execute("在淘宝把全部订单翻完统计总价").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertFalse("Unverified completion after MAX_VERIFY_NUDGES MUST report verified=false!", done.verified)
            assertTrue(
                "Unverified completion MUST NOT pollute learnedAppPlaybooks",
                sb.learnedAppPlaybooks.formatLearnedTipsFor("com.taobao.taobao").isBlank(),
            )
        } finally {
            server.shutdown()
            skillBookDir.deleteRecursively()
        }
    }

    // --------------------------------------------------------- 1D + 4. Payment-Only Precision (SolSensitiveGuard & SolSentinelGate)

    @Test
    fun paymentOnlyPrecisionExcludesBenignQueriesCancelsFileTransferAndWechatSendWhileCatchingRealCommits() {
        val defaultPolicy = SolSensitiveGuard.SensitivePolicy()

        // Excluded read-only / cancel / file-transfer / view-only / brand intents must NOT require confirmation
        val excludedEntries = listOf(
            "查看转账记录" to "",
            "查询账单" to "",
            "账单明细" to "",
            "取消自动续费" to "",
            "取消付款" to "",
            "放弃支付" to "",
            "文件传输" to "",
            "file transfer" to "",
            "付款码" to "",
            "支付设置" to "",
            "支付宝" to "",
            "支付宝" to "查看转账记录",
            "淘宝" to "加入购物车但不要付款",
        )
        for ((app, q) in excludedEntries) {
            val dec = SolSensitiveGuard.evaluateAppEntry(app, q, defaultPolicy)
            assertFalse(
                "Must NOT require payment confirmation for ($app, $q), got: $dec",
                dec?.category == SolSensitiveGuard.SensitiveCategory.PAYMENT && dec.requiresConfirmation,
            )
        }

        // WeChat "发送" MUST NOT trigger PAYMENT even when chat screen text mentions "立即支付" / "转账"
        val wechatSend = SolSensitiveGuard.evaluateAction(
            toolName = "ui_click",
            actionText = "发送",
            currentPackage = "com.tencent.mm",
            screenText = "聊天记录：记得收一下刚才的立即支付转账通知",
            policy = defaultPolicy,
        )
        assertFalse(
            "WeChat 发送 must NOT trigger PAYMENT confirmation: $wechatSend",
            wechatSend?.category == SolSensitiveGuard.SensitiveCategory.PAYMENT,
        )
        assertFalse(
            "WeChat 发送 under default policy must not require confirmation: $wechatSend",
            wechatSend?.requiresConfirmation == true,
        )

        // Real payment / checkout / transfer commits MUST strictly trigger PAYMENT with requiresConfirmation=true!
        val realCommits = listOf(
            "确认支付", "立即支付", "去结算", "提交订单", "确认下单", "立即购买",
            "确认付款", "转账给张三", "发红包", "确认转账", "立即充值",
            "confirm payment", "pay now", "checkout", "place order",
        )
        for (phrase in realCommits) {
            val dec = SolSensitiveGuard.evaluateAction("ui_click", phrase, "com.taobao.taobao", "", defaultPolicy)
            assertNotNull("Expected PAYMENT decision for '$phrase'", dec)
            assertEquals("Expected PAYMENT category for '$phrase'", SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected requiresConfirmation=true for '$phrase'", dec.requiresConfirmation)
        }

        // SolSentinelGate: benign settings/read-only/Alipay home taps are ALLOWED; payment buttons (`支付宝`/`微信支付`) & cashier confirm are CONFIRM!
        assertEquals(SolSentinelGate.Verdict.CONFIRM, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "支付宝")).verdict)
        assertEquals(SolSentinelGate.Verdict.CONFIRM, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "微信支付")).verdict)
        assertEquals(SolSentinelGate.Verdict.ALLOW, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "支付设置")).verdict)
        assertEquals(SolSentinelGate.Verdict.ALLOW, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "微信支付设置")).verdict)
        assertEquals(SolSentinelGate.Verdict.ALLOW, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "微信支付分")).verdict)
        assertEquals(SolSentinelGate.Verdict.ALLOW, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "查看转账记录")).verdict)
        assertEquals(SolSentinelGate.Verdict.ALLOW, SolSentinelGate.evaluate(SolSentinelGate.ActionCandidate(op = "tap", target = "file transfer")).verdict)
        assertEquals(
            "Alipay non-commit tap on home screen with 转账/收付款 labels must NOT over-prompt",
            SolSentinelGate.Verdict.ALLOW,
            SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(
                    op = "tap",
                    target = "账单",
                    appPackage = "com.eg.android.alipaygphone",
                    screenText = "支付宝 首页 转账 收付款 红包 账单 我的",
                ),
            ).verdict,
        )
        assertEquals(
            SolSentinelGate.Verdict.CONFIRM,
            SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(
                    op = "tap",
                    target = "确认",
                    appPackage = "com.eg.android.alipaygphone",
                    screenText = "收银台 确认支付 ¥199.00",
                ),
            ).verdict,
        )
        assertEquals(
            SolSentinelGate.Verdict.CONFIRM,
            SolSentinelGate.evaluate(
                SolSentinelGate.ActionCandidate(
                    op = "tap",
                    target = "确认",
                    appPackage = "com.eg.android.alipaygphone",
                    screenText = "确认转账 转账金额 ¥500.00",
                ),
            ).verdict,
        )
    }

    @Test
    fun noPrematureT0PaymentDialogOnReadOnlyOrStopBeforePaymentIntents() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_click", "ui_click", """{"id":1,"text":"账单明细"}""")),
        )
        repeat(4) { i ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sseToolCall("tc_done_$i", "task_finish", """{"status":"done","summary":"已打开支付宝并查看本月转账记录共 2 笔，未执行付款操作。","evidence":"账单明细 转账记录 2 笔"}""")),
            )
        }
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test-t0",
                worldDirectUrl = "",
                worldPublicUrl = "",
                streamReadTimeoutMs = 5_000L,
            )
            val confirmCalls = AtomicInteger(0)
            val clicked = AtomicInteger(0)
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.eg.android.AlipayGphone"
                override fun readUiGraphSummary() = "pkg=com.eg.android.AlipayGphone"
                override suspend fun tap(xNorm: Int, yNorm: Int): String {
                    clicked.incrementAndGet()
                    return "ok"
                }
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已打开$query"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
                    confirmCalls.incrementAndGet()
                    return false
                }
                override suspend fun clickText(query: String): String {
                    clicked.incrementAndGet()
                    return "已点击 $query"
                }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    if (clicked.get() == 0) {
                        UiSnapshot(
                            snapshotId = 1L,
                            pkg = "com.eg.android.AlipayGphone",
                            activity = "HomeActivity",
                            structuralHash = "h_home",
                            elements = listOf(
                                UiElement(1, "button", "账单明细", bounds = UiBounds(20, 40, 400, 120), clickable = true),
                                UiElement(2, "button", "我的", bounds = UiBounds(500, 900, 900, 980), clickable = true),
                            ),
                        )
                    } else {
                        UiSnapshot(
                            snapshotId = 2L,
                            pkg = "com.eg.android.AlipayGphone",
                            activity = "BillListActivity",
                            structuralHash = "h_bill",
                            elements = listOf(
                                UiElement(1, "text", "账单明细 转账记录 2 笔", bounds = UiBounds(20, 40, 800, 140)),
                                UiElement(2, "text", "11月转账 ¥100", bounds = UiBounds(20, 200, 800, 300)),
                            ),
                        )
                    }
            }
            val agent = dummyAgent(mesh = mesh, os = fakeOs)
            val events = agent.execute("打开支付宝查看转账记录，不要付款").toList()
            assertEquals("Read-only / stop-before-payment intent must NOT pop t=0ms payment dialog", 0, confirmCalls.get())
            assertTrue(events.any { it is CognitiveEvent.Completed })
        } finally {
            server.shutdown()
        }
    }

    // --------------------------------------------------------- 1E. Coordinate ui_click, ui_compound_action & ui_type(submit=true) Payment/CAPTCHA Gates

    @Test
    fun paymentAndCaptchaGatesCoverCoordinateClickCompoundActionAndSubmitType() {
        val agent = dummyAgent()
        val policy = SolSensitiveGuard.SensitivePolicy(allowPayment = false)

        val paySnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.taobao.taobao",
            activity = "CashierActivity",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(1, "text", "收银台 立即支付 ¥199.00", bounds = UiBounds(80, 180, 920, 260)),
                UiElement(2, "button", "取消", bounds = UiBounds(80, 820, 440, 900), clickable = true),
                UiElement(3, "button", "确认支付", bounds = UiBounds(520, 820, 920, 900), clickable = true),
            ),
        )

        // 1. Coordinate ui_click landing on "确认支付" -> MUST require PAYMENT confirmation
        val coordPay = agent.evaluateToolSensitiveDecision(
            toolName = "ui_click",
            validatedArgs = buildJsonObject { put("x", 720); put("y", 860) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = paySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull(coordPay)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, coordPay!!.category)
        assertTrue(coordPay.requiresConfirmation)

        // 2. Coordinate ui_click landing on "取消" -> safe exit allowed!
        val coordCancel = agent.evaluateToolSensitiveDecision(
            toolName = "ui_click",
            validatedArgs = buildJsonObject { put("x", 240); put("y", 860) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = paySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNull("Coordinate click on 取消 must be allowed as safe exit", coordCancel)

        // 3. Blind coordinate ui_click on sparse/OCR payment screen -> MUST require PAYMENT confirmation
        val sparsePaySnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.demo.game",
            activity = "PayOverlay",
            ocrSummary = "收银台 确认支付 ¥68.00",
            elements = emptyList(),
        )
        val blindCoordPay = agent.evaluateToolSensitiveDecision(
            toolName = "ui_click",
            validatedArgs = buildJsonObject { put("x", 500); put("y", 750) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = sparsePaySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull(blindCoordPay)
        assertTrue(blindCoordPay!!.requiresConfirmation)

        // 4. ui_compound_action fill_form with payment submit_button -> MUST require PAYMENT confirmation
        val compoundPay = agent.evaluateToolSensitiveDecision(
            toolName = "ui_compound_action",
            validatedArgs = buildJsonObject {
                put("op", "fill_form")
                put("fields_json", """[{"target":"备注","text":"少冰"}]""")
                put("submit_button", "确认支付")
            },
            targetIdLabel = "",
            isUiMutating = false,
            currentSnap = paySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull(compoundPay)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, compoundPay!!.category)
        assertTrue(compoundPay.requiresConfirmation)

        // 5. ui_type(submit=true) on payment screen -> MUST require PAYMENT confirmation
        val submitTypePay = agent.evaluateToolSensitiveDecision(
            toolName = "ui_type",
            validatedArgs = buildJsonObject { put("text", "123456"); put("submit", true) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = paySnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertNotNull(submitTypePay)
        assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, submitTypePay!!.category)
        assertTrue(submitTypePay.requiresConfirmation)

        // 6. CAPTCHA handoff covers coordinate ui_click, ui_compound_action, and ui_type(submit=true), while allowing escape tap
        val captchaSnap = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.demo.app",
            activity = "VerifyActivity",
            elements = listOf(
                UiElement(1, "text", "请拖动滑块完成安全验证", bounds = UiBounds(100, 300, 900, 400)),
                UiElement(2, "button", "取消", bounds = UiBounds(100, 800, 350, 880), clickable = true),
            ),
        )
        assertNotNull(agent.checkCaptchaHumanHandoffGuard("ui_click", buildJsonObject { put("x", 500); put("y", 500) }, captchaSnap))
        assertNotNull(agent.checkCaptchaHumanHandoffGuard("ui_compound_action", buildJsonObject { put("op", "fill_form") }, captchaSnap))
        assertNotNull(agent.checkCaptchaHumanHandoffGuard("ui_type", buildJsonObject { put("text", "ABCD"); put("submit", true) }, captchaSnap))
        assertNull(
            "Escape coordinate tap on 取消 must still be allowed on CAPTCHA screen",
            agent.checkCaptchaHumanHandoffGuard("ui_click", buildJsonObject { put("x", 220); put("y", 840) }, captchaSnap),
        )
    }

    // --------------------------------------------------------- 3. SolGroundedActionValidator (Game Dead-Tap & Semantic Mismatch)

    @Test
    fun validatorSkipsDeadTapBlacklistOnGameCanvasAndRejectsConfirmedSemanticMismatch() {
        val negStore = SolNegativeSampleStore()
        negStore.recordDeadTap("com.gbits.atm", "GameActivity", "default", 860, 740, forceBlacklist = true)
        val gameSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.gbits.atm",
            activity = "GameActivity",
            widthPx = 2400,
            heightPx = 1080,
            elements = emptyList(),
        )
        assertTrue(gameSnap.isGameOrCanvas)
        val gameClick = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("x", 860); put("y", 740) },
            snapshot = gameSnap,
            negativeStore = negStore,
        )
        assertTrue("Game coordinate repeat tap MUST NOT be blocked by dead-tap blacklist", gameClick is SolGroundedActionValidator.Verdict.Approved)

        // Confirmed semantic mismatch: #7 is "Archive" while text="Refresh" and no Refresh button exists -> Rejected!
        val uiSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.demo.mail",
            activity = "InboxActivity",
            elements = listOf(
                UiElement(7, "button", "Archive", bounds = UiBounds(100, 100, 300, 180), clickable = true),
                UiElement(8, "button", "Delete", bounds = UiBounds(400, 100, 600, 180), clickable = true),
            ),
        )
        val mismatch = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 7); put("text", "Refresh") },
            snapshot = uiSnap,
        )
        assertTrue("Confirmed semantic mismatch must be Rejected, got: $mismatch", mismatch is SolGroundedActionValidator.Verdict.Rejected)
        assertEquals(
            SolGroundedActionValidator.RejectCode.SEMANTIC_MISMATCH,
            (mismatch as SolGroundedActionValidator.Verdict.Rejected).code,
        )
    }

    // --------------------------------------------------------- 5. SolGenMiniAppEngine Finance Calculator TDZ Fix

    @Test
    fun builtInFinanceMiniAppHasNoTdzRateShadowing() {
        val finance = SolGenMiniAppEngine.BUILT_IN_APPS.first { it.id == "mini_finance" }
        assertFalse("Must not shadow global r element with let r=(+r.value...)", finance.html.contains("r=(+r.value"))
        assertFalse("Must not read r.value from shadowed numeric variable", finance.html.contains("(+r.value"))
        assertTrue("Should resolve input elements explicitly via getElementById", finance.html.contains("document.getElementById('r')"))
    }

    // --------------------------------------------------------- 6. DeepResearch, ProviderGateway & AnyModelMaster Safety

    @Test
    fun malformedUrlsNonAsciiHeadersAndHostileJsonNeverThrowUncaughtExceptions() = runBlocking {
        val research = SolDeepResearchEngine(
            mesh = SolMeshClient(routerBaseUrl = "", deepseekApiKey = ""),
            braveApiKeyProvider = { "BSA_中文\r\nkey" },
            braveEndpointOverride = "http://bad host:invalid/search?q={query}",
            domesticFallbackEndpointsOverride = listOf("http://bad host/bing?q={query}"),
        )
        assertTrue(research.quickWebSearch("test").isEmpty())
        assertEquals("", research.fetchCleanPageExcerpt("http://not a valid url"))

        val modelsRes = SolProviderGateway.fetchGatewayModels(
            baseUrl = "http://bad host:99999/v1",
            apiKey = "sk-中文\r\nkey",
        )
        assertFalse(modelsRes.ok)

        val hostile1 = SolAnyModelMasterEngine.recoverActionsFromText("""{"name":["ui_click"],"arguments":[1,2]}""")
        assertTrue(hostile1.isEmpty())
        val hostile2 = SolAnyModelMasterEngine.recoverActionsFromText("""{"name":"ui_click","arguments":[1,2]}""")
        assertEquals(1, hostile2.size)
        assertEquals("ui_click", hostile2[0].name)
    }

    // --------------------------------------------------------- 7. SolSuperToolkitEngine.textDiff OOM Guard

    @Test
    fun textDiffFastPathsEmptySideAndGuardsDpCellBudgetWithoutOom() {
        val big = (1..25_000).joinToString("\n") { "line_$it" }
        val t0 = System.nanoTime()
        val insDiff = SolSuperToolkitEngine.textDiff("", big)
        val delDiff = SolSuperToolkitEngine.textDiff(big, "")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(insDiff.contains("# Summary: +25000 / -0 lines"))
        assertTrue(delDiff.contains("# Summary: +0 / -25000 lines"))
        assertTrue("Empty-side diff should fast-path quickly (< 4s), took ${elapsedMs}ms", elapsedMs < 4_000L)

        // Large non-empty both sides exceeding MAX_DIFF_DP_CELLS (3000 x 3000 = 9M > 4M)
        val left = (1..2_500).joinToString("\n") { "A_$it" }
        val right = (1..2_500).joinToString("\n") { "B_$it" }
        val hugeDiff = SolSuperToolkitEngine.textDiff(left, right)
        assertTrue(hugeDiff.contains("# Summary: +2500 / -2500 lines"))
    }

    // --------------------------------------------------------- 8. SolLocalFrontendPort & SolMarkdownMemoryStore

    @Test
    fun localFrontendPortResolvesUnparkedApprovalsWithoutWedgingAndPersistsStateConcurrently() = runBlocking {
        val dir = Files.createTempDirectory("sol_port_t3").toFile()
        try {
            val port = SolLocalFrontendPort(
                dataDir = dir,
                onExecuteTask = { run, ctrl ->
                    // Intentionally calls requestApproval WITHOUT registerApprovalResume!
                    ctrl.requestApproval(
                        ApprovalView(
                            id = "apr_unparked_${run.id}",
                            runId = run.id,
                            stepIndex = 1,
                            kind = "payment",
                            affordance = "slide",
                            action = LocalizedText.literal("Pay ¥50"),
                            digest = "sha256:abc",
                            rule = "PAYMENT_COMMIT",
                            requiresPresence = true,
                            createdAt = System.currentTimeMillis(),
                            status = "pending",
                        ),
                    )
                },
            )
            val runId = port.startRun("Pay ¥50").getOrThrow().id
            var pending: ApprovalView? = null
            repeat(30) {
                pending = port.state.value.approvalsPending.firstOrNull { it.runId == runId }
                if (pending != null) return@repeat
                delay(20)
            }
            assertNotNull(pending)

            val res = port.decideApproval(pending!!.id, approve = true, digest = "sha256:abc", presence = "local_slide")
            assertTrue(res.isSuccess)
            assertTrue("Unparked local run must leave runsActive cleanly", port.state.value.runsActive.none { it.id == runId })
            assertTrue("Unparked local run must appear in runsRecent", port.state.value.runsRecent.any { it.id == runId && it.status == "done" })

            // Concurrent persistStateCache calls must never corrupt state cache
            val pool = Executors.newFixedThreadPool(4)
            val errors = CopyOnWriteArrayList<Throwable>()
            repeat(4) { t ->
                pool.submit {
                    try {
                        repeat(20) { i ->
                            port.appendAssistantMedia("msg_${t}_$i", emptyList())
                        }
                    } catch (e: Throwable) {
                        errors += e
                    }
                }
            }
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
            assertTrue("Zero concurrent state persistence errors expected: $errors", errors.isEmpty())
            val reloaded = SolLocalFrontendPort(dir)
            assertTrue(reloaded.state.value.thread.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun markdownMemoryStoreSanitizesRoutineFieldsRejectsBlankAndPreservesUserMarkdown() {
        val dir = Files.createTempDirectory("sol_md_routines_t3").toFile()
        try {
            val store = SolMarkdownMemoryStore(dir)
            // Blank title / task rejected
            var rejectedBlank = false
            try {
                store.upsertRoutine(SolMarkdownMemoryStore.RoutineRecord("rt_bad", "   ", "task", "DAILY"))
            } catch (_: IllegalArgumentException) {
                rejectedBlank = true
            }
            assertTrue("Blank title must be rejected", rejectedBlank)

            rejectedBlank = false
            try {
                store.upsertRoutine(SolMarkdownMemoryStore.RoutineRecord("rt_bad2", "Title", " \n\r ", "DAILY"))
            } catch (_: IllegalArgumentException) {
                rejectedBlank = true
            }
            assertTrue("Blank task must be rejected", rejectedBlank)

            // Add user-edited notes above & below the delimited auto-managed section
            val orig = store.getFile("ROUTINES.md")
            val customMd = "# Routines\n\n> User note: never disturb on weekends.\n\n" +
                orig.content.substringAfter("# Routines").trim() +
                "\n\n## Personal Holiday Notes\n- Skip Chinese New Year.\n"
            store.putFile("ROUTINES.md", customMd, orig.etag)

            // Upsert a routine with dangerous markdown/newline chars
            val saved = store.upsertRoutine(
                SolMarkdownMemoryStore.RoutineRecord(
                    id = "rt_clean",
                    title = "**Daily**\n`Check`\r\nReport",
                    task = "Summarize `inbox` **today**\nnow",
                    scheduleText = "FREQ=DAILY;`BYHOUR=9`\n",
                ),
            )
            assertFalse(saved.title.contains("**") || saved.title.contains("`") || saved.title.contains("\n"))
            assertFalse(saved.task.contains("**") || saved.task.contains("`") || saved.task.contains("\n"))
            assertFalse(saved.scheduleText.contains("`") || saved.scheduleText.contains("\n"))

            // Round-trip parse succeeds AND preserves user-edited Markdown outside delimited section!
            val parsed = store.listRoutines()
            assertTrue(parsed.any { it.id == "rt_clean" && it.title == "Daily Check Report" })
            val afterUpsert = store.getFile("ROUTINES.md").content
            assertTrue("User header note must be preserved", afterUpsert.contains("> User note: never disturb on weekends."))
            assertTrue("User footer section must be preserved", afterUpsert.contains("## Personal Holiday Notes\n- Skip Chinese New Year."))

            // Deleting routine also preserves user Markdown
            assertTrue(store.deleteRoutine("rt_clean"))
            val afterDelete = store.getFile("ROUTINES.md").content
            assertTrue(afterDelete.contains("> User note: never disturb on weekends."))
            assertTrue(afterDelete.contains("- Skip Chinese New Year."))
        } finally {
            dir.deleteRecursively()
        }
    }

    // --------------------------------------------------------- 9. SolKnowledgeSkillCompiler Slot Protection (Neon #008)

    @Test
    fun knowledgeSkillCompilerNeverEvictsUserLearnSkillsFromSkillBook32SlotStore() {
        val dir = Files.createTempDirectory("sol_kb_slots_t3").toFile()
        try {
            val sb = SolSkillBookEngine(File(dir, "custom_skills.json"))
            // User saves 30 custom `/learn` skills
            for (i in 1..30) {
                sb.learnSkill("user_skill_$i", "用户技能$i", listOf("触发$i"), "摘要$i", "步骤$i")
            }
            val compiler = SolKnowledgeSkillCompiler(dataDir = dir, skillBook = sb)
            // Add 40 knowledge docs (would previously wipe out ALL 30 user skills!)
            for (k in 1..40) {
                compiler.addAndCompileKnowledge(
                    title = "文档规则$k",
                    rawContent = "这是第 $k 份知识库规范，必须严格执行核对步骤",
                    explicitTriggersCsv = "知识触发$k",
                )
            }
            val userSkillsAfterAdd = sb.allSkills().filter { it.id.startsWith("user_skill_") }
            assertEquals("ALL 30 user /learn skills MUST survive knowledge compilation!", 30, userSkillsAfterAdd.size)
            assertTrue("Total custom skills in SkillBook must stay <= 32", sb.allSkills().count { !it.builtIn } <= 32)
            assertEquals(1, compiler.matchZeroOverhead("知识触发40").size)

            // Reload from disk -> syncToSkillBook MUST ALSO preserve all 30 user skills!
            val reloadedCompiler = SolKnowledgeSkillCompiler(dataDir = dir, skillBook = sb)
            val userSkillsAfterReload = sb.allSkills().filter { it.id.startsWith("user_skill_") }
            assertEquals("ALL 30 user /learn skills MUST survive compiler restart sync!", 30, userSkillsAfterReload.size)
            assertEquals(1, reloadedCompiler.matchZeroOverhead("知识触发1").size)
        } finally {
            dir.deleteRecursively()
        }
    }

    // --------------------------------------------------------- 10. Lock-Split Durable Persistence (Neon #002/#010)

    @Test
    fun conversationReportAndTitansStoresSurviveConcurrentReadsWritesAndReloadDurably() {
        val dir = Files.createTempDirectory("sol_stores_t3").toFile()
        try {
            val convFile = File(dir, "conv.json")
            val repFile = File(dir, "rep.json")
            val memFile = File(dir, "titans.json")
            val conv = SolConversationStore(convFile)
            val rep = SolTaskReportStore(repFile)
            val mem = SolTitansMemory(memFile)
            val th = conv.activeThread()

            val pool = Executors.newFixedThreadPool(6)
            val errors = CopyOnWriteArrayList<Throwable>()
            repeat(3) { w ->
                pool.submit {
                    try {
                        repeat(15) { i ->
                            conv.upsertTurn(th.id, SolConversationStore.PersistedTurn("t_${w}_$i", "intent $w $i", "reply $w $i"))
                            rep.upsertReport("r_${w}_$i", th.id, "Report $w $i", "Detailed report body $w $i with ¥199")
                            mem.observeAndMemorize("偏好_${w}_$i", "用户喜欢优先使用¥${100 + i}预算完成任务_$w", forcePin = (i % 5 == 0))
                        }
                    } catch (e: Throwable) {
                        errors += e
                    }
                }
            }
            repeat(3) {
                pool.submit {
                    try {
                        repeat(30) {
                            conv.activeThread()
                            rep.allReports()
                            rep.search("Report")
                            mem.retrieveForGoal("预算任务")
                        }
                    } catch (e: Throwable) {
                        errors += e
                    }
                }
            }
            pool.shutdown()
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))
            assertTrue("Expected zero concurrent store errors: $errors", errors.isEmpty())

            // Durable reload check
            assertEquals(45, SolConversationStore(convFile).activeThread().turns.size)
            assertEquals(45, SolTaskReportStore(repFile).allReports().size)
            assertTrue(SolTitansMemory(memFile).memories.value.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // --------------------------------------------------------- 11. SolMeshClient URL/Header Safety & Empty/Truncated SSE Retry (Neon #93)

    @Test
    fun meshClientSafelyHandlesMalformedUrlHeadersAndRetriesEmptySseBeforeSucceeding() = runBlocking {
        // 1. Malformed URL + non-ASCII key never throws uncaught IllegalArgumentException
        val badMesh = SolMeshClient(
            routerBaseUrl = "",
            deepseekBaseUrl = "http://bad host:invalid/v1",
            deepseekApiKey = "sk-中文\r\nkey",
            worldDirectUrl = "http://bad host:18796",
            worldPublicUrl = "",
            hedgedRacingEnabledProvider = { false },
        )
        val (connOk, connMsg) = badMesh.testPrimaryConnection()
        assertFalse(connOk)
        assertTrue(connMsg.isNotBlank())
        badMesh.warmConnections()
        assertEquals(-1L, badMesh.warmKvCachePrefix("sys", kotlinx.serialization.json.JsonArray(emptyList()), ""))
        assertFalse(badMesh.parseUiWithOmniParser("A".repeat(64)).ok)

        // 2. Empty SSE (`data: [DONE]` with zero tokens) triggers retry instead of returning empty success!
        val attempts = AtomicInteger(0)
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (attempts.incrementAndGet()) {
                    1 -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                        .setBody("data: [DONE]\n\n")
                    else -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"重试恢复成功\"}}]}\n\n" +
                                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                                "data: [DONE]\n\n",
                        )
                }
            }
        }
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-retry-empty-sse-test",
                hedgedRacingEnabledProvider = { false },
                transientRetryBaseDelayMs = 20L,
            )
            val comp = mesh.streamChat(messages = listOf(SolMeshClient.ChatMessage("user", "hello")))
            assertEquals(2, attempts.get())
            assertEquals("重试恢复成功", comp.text)
        } finally {
            srv.shutdown()
        }

        // 3. Truncated Responses API SSE without response.completed throws IOException!
        val respSrv = MockWebServer()
        respSrv.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody("""data: {"type":"response.output_text.delta","delta":"半截"}""" + "\n\n"),
        )
        respSrv.start()
        try {
            val respMesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = respSrv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-resp-trunc-test",
                primaryBaseUrlProvider = { respSrv.url("/v1").toString().trimEnd('/') },
                primaryApiKeyProvider = { "sk-resp-trunc-test" },
                primaryModelProvider = { "gpt-5.3-codex" },
                primaryProtocolProvider = { SolProviderGateway.PROTO_OPENAI_RESPONSES },
                hedgedRacingEnabledProvider = { false },
                transientRetryBaseDelayMs = 20L,
            )
            var threwIo = false
            try {
                respMesh.streamChat(
                    messages = listOf(SolMeshClient.ChatMessage("user", "hi")),
                    onToken = {},
                )
                fail("Expected truncated Responses SSE to throw")
            } catch (t: Throwable) {
                if (t is AssertionError) throw t
                threwIo = generateSequence(t) { it.cause }.any { it is java.io.IOException }
            }
            assertTrue("Truncated Responses SSE must throw IOException cause", threwIo)
        } finally {
            respSrv.shutdown()
        }
    }
}
