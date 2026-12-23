package ai.sol.next.core

import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolActionContractVerifier
import ai.sol.next.core.graph.SolNegativeSampleStore
import ai.sol.next.core.graph.SolUiAnchorCache
import ai.sol.next.core.graph.TriSystemOrchestrator
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolTokenCostLedger
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SolCeilingContractAndJitTest {

    @Test
    fun typeContractEscalatesWithin50msAndRemembersBrokenTierInNegativeStore() = runTest {
        val tmp = Files.createTempDirectory("sol-type-contract").toFile()
        try {
            val clock = AtomicLong(10_000L)
            val negFile = File(tmp, "neg.json")
            val neg = SolNegativeSampleStore(backingFile = negFile, nowMsProvider = { clock.get() })
            val verifier = SolActionContractVerifier(neg, nowMsProvider = { clock.get() })
            val ctx = SolActionContractVerifier.ActionContext(
                pkg = "com.tencent.mm",
                activity = "LauncherUI",
                screenBucket = "w9x20_FOLDED_d0",
                targetKey = "chat_input",
            )

            val setTextCalls = AtomicInteger(0)
            val imeCalls = AtomicInteger(0)
            val clipCalls = AtomicInteger(0)
            var currentText = ""

            val exec = object : SolActionContractVerifier.TypeExecutors {
                override fun isSolImeAvailable(): Boolean = true
                override suspend fun writeViaActionSetText(text: String, clearFirst: Boolean): Boolean {
                    setTextCalls.incrementAndGet()
                    clock.addAndGet(5L)
                    currentText = "" // Fake-success bug: returns true without writing Chinese!
                    return true
                }
                override suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean): Boolean {
                    imeCalls.incrementAndGet()
                    clock.addAndGet(2L)
                    currentText = text
                    return true
                }
                override suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean): Boolean {
                    clipCalls.incrementAndGet()
                    currentText = text
                    return true
                }
                override suspend fun readFocusedNode(): SolActionContractVerifier.FocusedNodeReadback =
                    SolActionContractVerifier.FocusedNodeReadback(available = true, text = currentText)
            }

            // Run 1: ACTION_SET_TEXT returns true but readback fails -> immediately escalates to SOL_IME!
            val r1 = verifier.verifyAndHealType("你好，晚上8点见！🚀", clearFirst = true, ctx = ctx, exec = exec, tierSettleMs = 0L)
            assertTrue("Must verify via SolIME escalation: ${r1.detail}", r1.verified)
            assertEquals(SolActionContractVerifier.METHOD_SOL_IME, r1.winningMethod)
            assertEquals(1, setTextCalls.get())
            assertEquals(1, imeCalls.get())
            assertEquals(0, clipCalls.get())
            assertTrue("Elapsed must stay well under 50ms", r1.elapsedMs < 50L)

            // Run 2 (even after disk reload!): ACTION_SET_TEXT is skipped immediately ("同一坑只踩一次")!
            val reloadedNeg = SolNegativeSampleStore(backingFile = negFile, nowMsProvider = { clock.get() })
            val verifier2 = SolActionContractVerifier(reloadedNeg, nowMsProvider = { clock.get() })
            currentText = ""
            val r2 = verifier2.verifyAndHealType("第二条中文消息", clearFirst = true, ctx = ctx, exec = exec, tierSettleMs = 0L)
            assertTrue(r2.verified)
            assertEquals(SolActionContractVerifier.METHOD_SOL_IME, r2.winningMethod)
            assertEquals("Broken ACTION_SET_TEXT MUST be skipped on second run", 1, setTextCalls.get())
            assertEquals(2, imeCalls.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun typeContractSkipsSolImeForUnityAndEscalatesToClipboardWithoutSilentFailure() = runTest {
        val neg = SolNegativeSampleStore()
        val verifier = SolActionContractVerifier(neg)
        val ctx = SolActionContractVerifier.ActionContext(pkg = "com.unity.game", screenBucket = "w18x15_FLAT_d0")
        var currentText = ""
        val exec = object : SolActionContractVerifier.TypeExecutors {
            override fun isSolImeAvailable(): Boolean = false // Unity has no standard InputConnection
            override suspend fun writeViaActionSetText(text: String, clearFirst: Boolean): Boolean = false
            override suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean): Boolean {
                throw AssertionError("SolIME must NOT be called when unavailable (Unity)")
            }
            override suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean): Boolean {
                currentText = text
                return true
            }
            override suspend fun readFocusedNode() = SolActionContractVerifier.FocusedNodeReadback(true, currentText)
        }
        val res = verifier.verifyAndHealType("玩家昵称", clearFirst = true, ctx = ctx, exec = exec, tierSettleMs = 0L)
        assertTrue(res.verified)
        assertEquals(SolActionContractVerifier.METHOD_CLIPBOARD_PASTE, res.winningMethod)
    }

    @Test
    fun sendClickContractRequiresBothInputClearedAndNewRightBubble() = runTest {
        val neg = SolNegativeSampleStore()
        val verifier = SolActionContractVerifier(neg)
        val ctx = SolActionContractVerifier.ActionContext(pkg = "com.tencent.mm", activity = "ChattingUI", screenBucket = "w9x20_FOLDED_d0")

        var inputBox = "明天上午十点开会"
        var rightCount = 3
        var latestRight = "好的"
        val imeSendCalls = AtomicInteger(0)

        val exec = object : SolActionContractVerifier.SendExecutors {
            override fun isSolImeAvailable(): Boolean = true
            override suspend fun clickSendPrimary(): Boolean = false // No compatible button was dispatched.
            override suspend fun submitViaSolImeSend(): Boolean {
                imeSendCalls.incrementAndGet()
                inputBox = ""
                rightCount = 4
                latestRight = "明天上午十点开会"
                return true
            }
            override suspend fun submitViaImeEnter(): Boolean = false
            override suspend fun clickSendVisualFallback(): Boolean = false
            override suspend fun readFocusedInputText(): String = inputBox
            override suspend fun snapshotRightBubbles() = SolActionContractVerifier.ChatBubbleSnapshot(rightCount, latestRight)
        }

        val out = verifier.verifyAndHealSendClick(
            preInputText = "明天上午十点开会",
            preBubbles = SolActionContractVerifier.ChatBubbleSnapshot(3, "好的"),
            ctx = ctx,
            exec = exec,
            settleMs = 0L,
        )
        assertTrue("Must escalate to SOL_IME_SEND and verify cleared+bubble: ${out.detail}", out.verified)
        assertEquals(SolActionContractVerifier.METHOD_SOL_IME_SEND, out.winningMethod)
        assertEquals(1, imeSendCalls.get())
    }

    @Test
    fun tapContractTriggersHardBreakawayAfterTwoZeroDHashStepsAndBlacklistsCoord() = runTest {
        val tmp = Files.createTempDirectory("sol-tap-contract").toFile()
        try {
            val neg = SolNegativeSampleStore(backingFile = File(tmp, "neg_tap.json"))
            val verifier = SolActionContractVerifier(neg)
            val ctx = SolActionContractVerifier.ActionContext(pkg = "com.taobao.taobao", activity = "MainActivity", screenBucket = "w18x15_FLAT_d0")

            val regroundCalls = AtomicInteger(0)
            val scrollCalls = AtomicInteger(0)
            val tapCalls = AtomicInteger(0)
            val exec = object : SolActionContractVerifier.TapExecutors {
                override suspend fun performTap(xNorm: Int, yNorm: Int): Boolean {
                    tapCalls.incrementAndGet()
                    return true
                }
                override suspend fun readFrameDHashHex(): String = "0123456789abcdef" // Zero pixel delta!
                override suspend fun readTreeSignature(): String = "tree_unchanged"
                override suspend fun forceVisualReground(): String {
                    regroundCalls.incrementAndGet()
                    return "[视觉融合补全 Local-1600p-SoM·+2目标]\n[#V1][ocr]\"关闭\"@900,120"
                }
                override suspend fun tryDismissModal(): Boolean = false
                override suspend fun tryScrollForward(): Boolean {
                    scrollCalls.incrementAndGet()
                    return true
                }
                override suspend fun tryNavigateBack(): Boolean = false
                override suspend fun tryDeepLinkReroute(): String? = null
            }

            // Step 1: 1st zero-delta tap -> warning, not blacklisted yet
            val step1 = verifier.verifyTapAndBreakDeadlock(500, 500, priorZeroDeltaStreak = 0, ctx = ctx, exec = exec, settleMs = 0L)
            assertFalse(step1.verified)
            assertFalse(step1.blacklisted)
            assertEquals(1, tapCalls.get())

            // Step 2: 2nd consecutive zero-delta tap -> HARD BREAKAWAY (blacklist + visual reground + auto scroll)
            val step2 = verifier.verifyTapAndBreakDeadlock(505, 502, priorZeroDeltaStreak = 1, ctx = ctx, exec = exec, settleMs = 0L)
            assertFalse(step2.verified)
            assertTrue("2nd zero-delta tap must blacklist coordinate", step2.blacklisted)
            assertEquals("HARD_BREAKAWAY", step2.winningMethod)
            assertEquals(1, regroundCalls.get())
            assertEquals(1, scrollCalls.get())
            assertTrue(step2.recoveryScreen.contains("[#V1]"))

            // Step 3: Retrying nearby blacklisted coord MUST be blocked BEFORE dispatching any physical tap!
            val step3 = verifier.verifyTapAndBreakDeadlock(503, 498, priorZeroDeltaStreak = 0, ctx = ctx, exec = exec, settleMs = 0L)
            assertEquals("BLACKLIST_BLOCK", step3.winningMethod)
            assertEquals("Physical tap must NOT be dispatched on blacklisted coordinate", 2, tapCalls.get())
            assertTrue(neg.isTapBlacklisted("com.taobao.taobao", "MainActivity", "w18x15_FLAT_d0", 500, 500))
            // Different foldState (outer screen) must remain isolated!
            assertFalse(neg.isTapBlacklisted("com.taobao.taobao", "MainActivity", "w9x20_FOLDED_d0", 500, 500))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun foldable3DBucketAndGroundCascadeTwoPassConsensusWork() {
        val cache = SolUiAnchorCache()
        val w26Outer = cache.screenBucketOf(1080, 2316, displayId = 0, foldState = "FOLDED")
        val w26Inner = cache.screenBucketOf(2156, 1812, displayId = 0, foldState = "FLAT")
        val w26Tent = cache.screenBucketOf(2156, 1812, displayId = 0, foldState = "HALF_OPENED")
        assertTrue(w26Outer != w26Inner)
        assertTrue("Same width with different foldState must still isolate", w26Inner != w26Tent)

        val agreed = SolActionContractVerifier.evaluateGroundCascadeConsensus(480, 620, 492, 610)
        assertTrue(agreed.agreed)
        assertEquals(492, agreed.finalX)
        assertEquals(610, agreed.finalY)

        val diverged = SolActionContractVerifier.evaluateGroundCascadeConsensus(480, 620, 540, 620)
        assertFalse("Drift > 22 norm units must reject blind click", diverged.agreed)
    }

    @Test
    fun threeWayHedgedRaceWinsOnFastestArmTripsSlowTtftAndLogs3xCost() = runTest {
        val slowPrimary = MockWebServer()
        val fastArm2 = MockWebServer()
        val slowArm3 = MockWebServer()
        val tmp = Files.createTempDirectory("sol-hedge-3way").toFile()

        slowPrimary.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(900L, TimeUnit.MILLISECONDS) // Exceeds 350ms test breaker
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"slow1\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        }
        fastArm2.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(30L, TimeUnit.MILLISECONDS)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"极速第二路胜出\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":200,\"completion_tokens\":12}}\n\n" +
                            "data: [DONE]\n\n",
                    )
        }
        slowArm3.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(900L, TimeUnit.MILLISECONDS)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"slow3\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        }
        slowPrimary.start()
        fastArm2.start()
        slowArm3.start()
        try {
            val ledger = SolTokenCostLedger(File(tmp, "ledger.json"))
            val mesh = SolMeshClient(
                routerBaseUrl = fastArm2.url("/v1").toString().trimEnd('/'),
                routerToken = "tok-2",
                deepseekBaseUrl = slowPrimary.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-1",
                worldDirectUrl = "",
                worldPublicUrl = "",
                extraHedgeEndpointsProvider = {
                    listOf(Triple(slowArm3.url("/v1").toString().trimEnd('/'), "sk-3", "deepseek-flash"))
                },
                hedgedRacingEnabledProvider = { true },
                ttftBreakerTimeoutMs = 350L,
                tokenCostLedger = ledger,
            )

            val comp = mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = listOf(SolMeshClient.ChatMessage("user", "测试三路并发竞速")),
            )
            assertEquals("极速第二路胜出", comp.text)
            assertTrue("Must mark hedged=true", comp.hedged)
            val snap = ledger.snapshot()
            assertEquals(1L, snap.hedgedRaceCount)
            assertEquals(1L, snap.hedgedWins)
            assertEquals(200L, snap.primaryPromptTokens)
            assertEquals("3-way race MUST account for 2x extra hedged prompt tokens (total 3.0x)", 400L, snap.hedgedExtraPromptTokens)
            assertEquals(3.0, snap.inputCostMultiplier, 0.01)
            assertTrue(ledger.formatTelemetryLine().contains("3.00x"))
        } finally {
            slowPrimary.shutdown()
            fastArm2.shutdown()
            slowArm3.shutdown()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun orchestratorGroundCascade224ConsensusAndZeroGuiDirect() = runTest {
        val tmp = Files.createTempDirectory("sol-groundcascade-e2e").toFile()
        val srv = MockWebServer()
        val turn = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = turn.incrementAndGet()
                val body = when (n) {
                    1 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"os_zero_gui","arguments":"{\"kind\":\"contacts\",\"query\":\"张三\"}"}}]}}]}""" +
                        "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                    2 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c2","type":"function","function":{"name":"os_crop_refine","arguments":"{\"x\":400,\"y\":600}"}}]}}]}""" +
                        "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                    // Divergent Pass-2 (maps to 490, 680 -> > 22 away from 400, 600 -> MUST NOT tap!)
                    3 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c3","type":"function","function":{"name":"os_crop_refine","arguments":"{\"x\":400,\"y\":600,\"cropX\":950,\"cropY\":950}"}}]}}]}""" +
                        "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                    // Agreed Pass-2 (maps to 405, 606 -> <= 22 away from 400, 600 -> MUST tap!)
                    4 -> """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c4","type":"function","function":{"name":"os_crop_refine","arguments":"{\"x\":400,\"y\":600,\"cropX\":520,\"cropY\":530}"}}]}}]}""" +
                        "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                    else -> """data: {"choices":[{"delta":{"content":"已直读通讯录并完成两次一致精校点击。"},"finish_reason":"stop"}]}""" +
                        "\n\ndata: [DONE]\n\n"
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(body)
            }
        }
        srv.start()
        try {
            val tappedCoords = mutableListOf<Pair<Int, Int>>()
            val zeroGuiCalls = mutableListOf<String>()
            val fakeOs = object : OsDriverPort {
                override fun isConnected(): Boolean = true
                override fun readUiGraphSummary(): String = "[1]C\"密集图标页\""
                override suspend fun tap(xNorm: Int, yNorm: Int): String {
                    tappedCoords += xNorm to yNorm
                    return "已点击 ($xNorm,$yNorm)"
                }
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = "ok"
                override suspend fun openApp(query: String): String = "ok"
                override suspend fun globalAction(action: String): String = "ok"
                override suspend fun zeroGuiAction(kind: String, query: String, extra: String): String {
                    zeroGuiCalls += "$kind:$query"
                    return "通讯录命中: 张三 13800138000"
                }
                override suspend fun captureCropRefinePatch(xNorm: Int, yNorm: Int, patchSize: Int): Pair<String, String> =
                    "ZmFrZTIyNA==" to "image/jpeg"
                override fun invertLastCropRefineCoord(cropXNorm: Int, cropYNorm: Int): Pair<Int, Int> =
                    if (cropXNorm > 900) 490 to 680 else 405 to 606
            }

            val mesh = SolMeshClient(
                routerBaseUrl = "",
                routerToken = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                hedgedRacingEnabledProvider = { false },
            )
            val rsi = RsiSkillCompiler(File(tmp, "rsi.json"))
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = fakeOs,
                parallelDualMindEnabled = { false },
                vlaConvergenceEnabled = { false },
                speculativeLookaheadEnabled = { false },
                causalShieldEnabled = { false },
            )

            val events = orch.execute("查通讯录张三并精校点击图标").toList()
            assertEquals(listOf("contacts:张三"), zeroGuiCalls)
            assertEquals("Divergent Pass-2 must NOT tap; only agreed Pass-2 taps once", listOf(405 to 606), tappedCoords)
            val toolOutputs = events.filterIsInstance<CognitiveEvent.ToolFinished>().map { it.output }
            assertTrue("Divergent Pass-2 should report divergence and re-crop", toolOutputs.any { it.contains("双通分歧") })
            assertTrue("Agreed Pass-2 should report GroundCascade consensus", toolOutputs.any { it.contains("GroundCascade") && it.contains("(405,606)") })
        } finally {
            srv.shutdown()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun orchestratorSystem0DriftDegradesToLlmAndHotUpdatesSkillVersion() = runTest {
        val tmp = Files.createTempDirectory("sol-jit-drift-e2e").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = llmCalls.incrementAndGet()
                val body = if (n == 1) {
                    """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"u1","type":"function","function":{"name":"os_click_text","arguments":"{\"query\":\"新版清理缓存\"}"}}]}}]}""" +
                        "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                } else {
                    """data: {"choices":[{"delta":{"content":"已在新版设置页完成清理缓存。"},"finish_reason":"stop"}]}""" +
                        "\n\ndata: [DONE]\n\n"
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(body)
            }
        }
        srv.start()
        try {
            val rsi = RsiSkillCompiler(File(tmp, "rsi.json"))
            val bucket = "w9x20_FOLDED_d0"
            val oldStep = RsiSkillCompiler.SkillStep(
                tool = "os_click_text",
                argsJson = """{"query":"旧版清理缓存"}""",
                expectedActivity = "OldStorageActivity",
                expectedHierarchyHash = "1111222233334444",
            )
            // Compile v1 skill into System-0
            repeat(2) {
                rsi.recordExecution("帮我清理微信存储缓存", "direct", "deepseek-flash", 200L, true, false, listOf(oldStep), screenBucket = bucket)
            }
            val v1 = rsi.snapshot.value.skills.first()
            assertEquals(1, v1.version)

            val clickedTargets = mutableListOf<String>()
            val fakeOs = object : OsDriverPort {
                override fun isConnected(): Boolean = true
                override fun currentFoldableScreenBucket(): String = bucket
                override fun currentForegroundPackage(): String = "com.tencent.mm"
                override fun readActivityAndHierarchyHash(): Triple<String, String, String> =
                    Triple("com.tencent.mm", "NewStorageV2Activity", "aaaa999988887777")
                override fun readUiGraphSummary(): String = "[1]C\"新版清理缓存\""
                override suspend fun clickText(query: String): String {
                    clickedTargets += query
                    return "已点击「$query」"
                }
                override suspend fun tap(xNorm: Int, yNorm: Int): String = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = "ok"
                override suspend fun openApp(query: String): String = "ok"
                override suspend fun globalAction(action: String): String = "ok"
            }

            val mesh = SolMeshClient(
                routerBaseUrl = "",
                routerToken = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                hedgedRacingEnabledProvider = { false },
            )
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = fakeOs,
                parallelDualMindEnabled = { false },
                vlaConvergenceEnabled = { false },
                speculativeLookaheadEnabled = { false },
                causalShieldEnabled = { false },
            )

            // Run 1: System-0 detects state-machine hash/activity drift -> seamlessly degrades to LLM -> hot-updates to v2!
            val run1Events = orch.execute("帮我清理微信存储缓存").toList()
            val run1Done = run1Events.filterIsInstance<CognitiveEvent.Completed>().last()
            assertFalse("Run 1 must degrade to LLM when App redesigned", run1Done.usedSystem0)
            assertTrue("LLM must have been invoked during drift recovery", llmCalls.get() >= 1)
            val v2 = rsi.snapshot.value.skills.first { it.id == v1.id }
            assertEquals("Skill must be hot-updated in-place to version 2", 2, v2.version)
            assertEquals("NewStorageV2Activity", v2.steps.first().expectedActivity)
            assertEquals("aaaa999988887777", v2.steps.first().expectedHierarchyHash)

            // Run 2: Hot-replay on updated v2 skill executes with ZERO LLM calls!
            val llmCountBeforeHotRun = llmCalls.get()
            val run2Events = orch.execute("帮我清理微信存储缓存").toList()
            val run2Done = run2Events.filterIsInstance<CognitiveEvent.Completed>().last()
            assertTrue("Run 2 must succeed via System-0 hot-replay", run2Done.usedSystem0)
            assertEquals("Hot-replay must invoke ZERO LLM calls", llmCountBeforeHotRun, llmCalls.get())
        } finally {
            srv.shutdown()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun fsdLocalCompilerNeverSwallowsFreeFormMultiStepInputInSettings() {
        val pureSettings = ai.sol.next.core.graph.SolFsdLocalCompiler.compile("打开系统设置")
        assertTrue("Pure '打开系统设置' still compiles locally in <1ms", pureSettings != null)
        val multiStepWithInput = ai.sol.next.core.graph.SolFsdLocalCompiler.compile("打开系统设置并在搜索框输入中文测试三个字")
        assertEquals("Multi-step settings + Chinese search input MUST NOT be swallowed as single-step open_settings", null, multiStepWithInput)
    }

    @Test
    fun jitCompilerExtractsParameterSlotFromSemicolonSeparatedMicroDsl() {
        val tmp = Files.createTempDirectory("sol-dsl-slot").toFile()
        try {
            val rsi = RsiSkillCompiler(File(tmp, "rsi.json"))
            val dslStep = RsiSkillCompiler.SkillStep(
                tool = "os_batch_actions",
                argsJson = """{"dsl":"a settings; ct Search Settings|中文测试|1|clear"}""",
            )
            val compiled = rsi.recordExecution(
                rawIntent = "打开系统设置并在搜索框输入中文测试",
                lane = "direct",
                routedModel = "deepseek-flash",
                latencyMs = 450L,
                success = true,
                usedSystem0Skill = false,
                steps = listOf(dslStep),
                screenBucket = "w9x20_FOLDED_d0",
            )
            assertTrue("Micro-DSL os_batch_actions should compile in 1 shot", compiled != null)
            assertTrue("Must lift '中文测试' into a parameter slot", compiled!!.paramSlots.isNotEmpty())
            val matched = rsi.matchCompiledSkillWithBindings("打开系统设置并在搜索框输入蓝牙配对", "w9x20_FOLDED_d0")
            assertTrue("Must match new Chinese payload via JIT_PARAM_TEMPLATE", matched != null && matched.matchKind == "JIT_PARAM_TEMPLATE")
            assertTrue("Bound Micro-DSL must substitute '蓝牙配对'", matched!!.boundSteps.first().argsJson.contains("蓝牙配对"))
            assertFalse("Bound Micro-DSL must NOT retain old '中文测试'", matched.boundSteps.first().argsJson.contains("中文测试"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun staggeredHeterogeneousHedgeKeepsPrimaryDeepSeekAt1xWhenFast() = runTest {
        val tmp = Files.createTempDirectory("sol-stagger-hedge").toFile()
        val primarySrv = MockWebServer()
        val backupSrv = MockWebServer()
        val backupHits = AtomicInteger(0)
        primarySrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(60L, TimeUnit.MILLISECONDS)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"主路DeepSeek零劫持\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":300,\"completion_tokens\":10}}\n\n" +
                            "data: [DONE]\n\n",
                    )
        }
        backupSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                backupHits.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"异构副路\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }
        primarySrv.start()
        backupSrv.start()
        try {
            val ledger = SolTokenCostLedger(File(tmp, "ledger.json"))
            val mesh = SolMeshClient(
                routerBaseUrl = backupSrv.url("/v1").toString().trimEnd('/'),
                routerToken = "tok-backup",
                deepseekBaseUrl = primarySrv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-primary",
                worldDirectUrl = "",
                worldPublicUrl = "",
                hedgedRacingEnabledProvider = { true },
                ttftBreakerTimeoutMs = 400L,
                staggerHeterogeneousBackupMs = 400L,
                tokenCostLedger = ledger,
            )
            val comp = mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = listOf(SolMeshClient.ChatMessage("user", "测试主路零劫持")),
            )
            assertEquals("主路DeepSeek零劫持", comp.text)
            assertEquals("Fast primary must NOT even launch heterogeneous backup (0 hijacks, 1.0x cost!)", 0, backupHits.get())
            assertEquals(1.0, ledger.snapshot().inputCostMultiplier, 0.01)
        } finally {
            primarySrv.shutdown()
            backupSrv.shutdown()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun sendClickNeverDoubleSendsOnceInputBoxAlreadyCleared() = runTest {
        val neg = SolNegativeSampleStore()
        val verifier = SolActionContractVerifier(neg)
        val ctx = SolActionContractVerifier.ActionContext(pkg = "com.tencent.mm", activity = "ChattingUI", screenBucket = "w9x20_FOLDED_d0")
        val imeSendCalls = AtomicInteger(0)
        val visualTapCalls = AtomicInteger(0)
        var boxText = "很长很长的中文消息"
        val exec = object : SolActionContractVerifier.SendExecutors {
            override fun isSolImeAvailable(): Boolean = true
            override suspend fun clickSendPrimary(): Boolean {
                boxText = "" // Already cleared by primary send click!
                return true
            }
            override suspend fun submitViaSolImeSend(): Boolean { imeSendCalls.incrementAndGet(); return true }
            override suspend fun submitViaImeEnter(): Boolean { imeSendCalls.incrementAndGet(); return true }
            override suspend fun clickSendVisualFallback(): Boolean { visualTapCalls.incrementAndGet(); return true }
            override suspend fun readFocusedInputText(): String = boxText
            override suspend fun snapshotRightBubbles() = SolActionContractVerifier.ChatBubbleSnapshot(3, "上一条")
        }
        val res = verifier.verifyAndHealSendClick(
            preInputText = "很长很长的中文消息",
            preBubbles = SolActionContractVerifier.ChatBubbleSnapshot(3, "上一条"),
            ctx = ctx,
            exec = exec,
            settleMs = 0L,
        )
        assertFalse("A cleared draft by itself does not prove delivery", res.verified)
        assertEquals("Must NEVER re-fire IME/Enter once input box is already cleared", 0, imeSendCalls.get())
        assertEquals("Must NEVER fire visual OCR tap once input box is already cleared", 0, visualTapCalls.get())
    }

    @Test
    fun instantSearchStaysLocalButWeChatWaitsForExplicitToolCall() = runTest {
        val tmp = Files.createTempDirectory("sol-instant-t0").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        val callsWhenOpened = AtomicInteger(-1)
        var capturedUserMsg = ""
        var capturedEffort = ""
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = llmCalls.incrementAndGet()
                val body = request.body.readUtf8()
                if (n == 1) {
                    capturedUserMsg = body
                    capturedEffort = Regex("\"reasoning_effort\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
                    return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"open","type":"function","function":{"name":"os_open_app","arguments":"{\"query\":\"微信\"}"}}]}}]}

data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

data: [DONE]

""")
                }
                if (n == 2) {
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"wx1\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"{\\\"dsl\\\":\\\"c 张三; ct 输入框|晚上吃饭|1\\\",\\\"finishSummary\\\":\\\"已发送晚上吃饭给张三\\\"}\"}}]}}]}\n\n" +
                                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                        )
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已发送晚上吃饭给张三。\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }
        srv.start()
        try {
            val openedApps = mutableListOf<String>()
            val deepLinks = mutableListOf<Pair<String, String>>()
            val clicked = mutableListOf<String>()
            var foreground = ""
            var visible = ""
            val fakeOs = object : OsDriverPort {
                override fun isConnected(): Boolean = true
                override fun currentForegroundPackage() = foreground
                override fun readUiGraphSummary(): String = visible
                override suspend fun awaitSettledAndReadScreen(previousSignature: String, maxWaitMs: Long) = visible
                override suspend fun openApp(query: String): String {
                    callsWhenOpened.set(llmCalls.get())
                    openedApps += query
                    foreground = "com.tencent.mm"
                    visible = "[1]C\"搜索\"@850,90\n[2]C\"张三\"@320,260"
                    return "已打开「$query」"
                }
                override suspend fun openDeepLink(target: String, query: String): String {
                    deepLinks += target to query
                    foreground = "com.taobao.taobao"
                    visible = "[1]E\"$query\"@850,90\n[2]C\"综合排序\"@320,260"
                    return "已瞬移直达「$target」搜索「$query」"
                }
                override suspend fun clickText(query: String): String {
                    clicked += query
                    return "已点击「$query」"
                }
                override suspend fun clickAndType(query: String, text: String, submit: Boolean, clearFirst: Boolean): String {
                    clicked += "$query=>$text"
                    if (submit) visible = "[1]T\"张三\"@440,90\n[2]T\"$text\"@630,900\n[3]E\"输入框\"@320,1200"
                    return "已输入并发送「$text」"
                }
                override suspend fun tap(xNorm: Int, yNorm: Int): String = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = "ok"
                override suspend fun globalAction(action: String): String = "ok"
            }

            val mesh = SolMeshClient(
                routerBaseUrl = "",
                routerToken = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                hedgedRacingEnabledProvider = { false },
            )
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(tmp, "rsi.json")),
                os = fakeOs,
                parallelDualMindEnabled = { false },
                fsdLocalReflexEnabled = { true },
            )

            // 1. Pure Deep-Link search -> 0 LLM calls, instant t=0ms execution!
            val ev1 = orch.execute("在淘宝搜蓝牙耳机").toList()
            assertEquals(listOf("淘宝" to "蓝牙耳机"), deepLinks)
            assertEquals("Pure search Deep-Link must use 0 LLM calls", 0, llmCalls.get())
            assertTrue(ev1.filterIsInstance<CognitiveEvent.Completed>().single().usedSystem0)

            // 2. Notification reply without '打开' must NOT hijack into opening WeChat!
            assertEquals(null, ai.sol.next.core.graph.SolInstantIntentLauncher.plan("回复微信张三的消息说马上到"))

            // The mock planner must request app_open before interacting with WeChat.
            val ev2 = orch.execute("打开微信给张三发消息说晚上吃饭").toList()
            assertEquals(listOf("微信"), openedApps)
            assertTrue(capturedUserMsg.contains("张三"))
            assertFalse(capturedUserMsg.contains("已先打开"))
            assertEquals("Complex 3rd-party WeChat Round-0 must use reasoning_effort=low for high accuracy", "low", capturedEffort)
            assertEquals(1, callsWhenOpened.get())
            assertEquals(listOf("张三", "输入框=>晚上吃饭"), clicked)
            assertEquals(3, llmCalls.get())
            // The mock shows the draft text, but supplies no receipt from the recipient.
            val terminal = ev2.filterIsInstance<CognitiveEvent.Completed>().single()
            assertFalse(terminal.verified)
            assertFalse(terminal.finalText.startsWith("已发送"))
        } finally {
            srv.shutdown()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun localReadAndSearchPlansCoverTheWholeExplicitRequest() {
        val read = ai.sol.next.core.graph.SolSystemReadIntent
        assertEquals(listOf("battery", "storage"), read.parse("查看电量和存储空间"))
        assertEquals(listOf("battery", "weekday"), read.parse("Check battery and tell me the day of the week"))
        assertEquals(null, read.parse("查电量并打开淘宝"))
        assertEquals(null, read.parse("不要查询电量"))
        assertEquals(null, read.parse("查一下淘宝的存储空间"))

        val launcher = ai.sol.next.core.graph.SolInstantIntentLauncher
        assertEquals(null, launcher.plan("不要在淘宝搜蓝牙耳机"))
        assertEquals(null, launcher.plan("在截图里提到了淘宝搜蓝牙耳机"))
        assertEquals(null, launcher.plan("打开微信然后打开淘宝"))
        assertTrue(launcher.plan("在淘宝搜蓝牙耳机并按销量排序") is
            ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm)
        assertFalse(launcher.hasSearchReadback("[1]C\"蓝牙耳机\"", "蓝牙耳机"))
        assertFalse(launcher.hasSearchReadback("[1]C\"综合排序\" [2]E\"有线耳机\"", "蓝牙耳机"))
        assertTrue(launcher.hasSearchReadback("[1]C\"综合排序\" [2]E\"蓝牙耳机\"", "蓝牙耳机"))

        val settings = ai.sol.next.core.graph.SolFsdLocalCompiler
        val typed = settings.compile("打开系统设置并在搜索框输入中文测试") as
            ai.sol.next.core.graph.SolFsdLocalCompiler.LocalPlan.MicroDsl
        assertEquals("a settings; ct 搜索设置|中文测试|0|clear", typed.dsl)
        assertEquals(null, settings.compile("不要打开系统设置并在搜索框输入中文测试"))
    }

    @Test
    fun mainstream100AppsDeepLinkAndInstantActionsWorkEndToEnd() {
        val catalog = ai.sol.next.core.graph.SolDeepLinkCatalog
        val launcher = ai.sol.next.core.graph.SolInstantIntentLauncher

        // 1. Direct Shortcuts & Utilities
        val wxScan = catalog.matchInstantIntent("打开微信扫一扫")
        assertNotNull(wxScan)
        assertEquals("weixin://scanqrcode", wxScan?.uri)

        val alipayPay = catalog.matchInstantIntent("出示支付宝付款码")
        assertNotNull(alipayPay)
        assertTrue(alipayPay!!.uri.contains("appId=20000056"))

        val alipayTransit = catalog.matchInstantIntent("打开支付宝乘车码")
        assertNotNull(alipayTransit)
        assertTrue(alipayTransit!!.uri.contains("appId=200011235"))

        val tbCart = catalog.matchInstantIntent("打开淘宝购物车")
        assertNotNull(tbCart)
        assertEquals("taobao://cart", tbCart?.uri)

        val jdOrder = catalog.matchInstantIntent("查看京东我的订单")
        assertNotNull(jdOrder)
        assertTrue(jdOrder!!.uri.contains("orderList"))

        val weiboHot = catalog.matchInstantIntent("看微博热搜")
        assertNotNull(weiboHot)
        assertEquals("sinaweibo://hotsearch", weiboHot?.uri)

        val douyinHot = catalog.matchInstantIntent("抖音热搜")
        assertNotNull(douyinHot)
        assertEquals("snssdk1128://hotsearch", douyinHot?.uri)

        val cloudMusicRec = catalog.matchInstantIntent("网易云每日推荐")
        assertNotNull(cloudMusicRec)
        assertEquals("orpheus://daily_recommend", cloudMusicRec?.uri)

        val amapTraffic = catalog.matchInstantIntent("高德实时路况")
        assertNotNull(amapTraffic)
        assertEquals("amapuri://openFeature?featureName=Traffic", amapTraffic?.uri)

        // 2. Direct Search Instant Intents Across Categories
        val pdd = catalog.matchInstantIntent("在拼多多搜抽纸")
        assertNotNull(pdd)
        assertTrue(pdd!!.uri.contains("search_key=%E6%8A%BD%E7%BA%B8"))

        val kwai = catalog.matchInstantIntent("在快手搜金铲铲")
        assertNotNull(kwai)
        assertEquals("kwai://search?keyword=%E9%87%91%E9%93%B2%E9%93%B2", kwai?.uri)

        val iqiyi = catalog.matchInstantIntent("在爱奇艺搜狂飙")
        assertNotNull(iqiyi)
        assertEquals("iqiyi://mobile/search?key=%E7%8B%82%E9%A3%99", iqiyi?.uri)

        val music = catalog.matchInstantIntent("在网易云听周杰伦")
        assertNotNull(music)
        assertEquals("orpheus://search?keyword=%E5%91%A8%E6%9D%B0%E4%BC%A6", music?.uri)

        val auto = catalog.matchInstantIntent("在懂车帝搜问界M9")
        assertNotNull(auto)
        assertEquals("snssdk36://search?keyword=%E9%97%AE%E7%95%8CM9", auto?.uri)

        val house = catalog.matchInstantIntent("在贝壳找房搜陆家嘴")
        assertNotNull(house)
        assertEquals("bk://search?keyword=%E9%99%86%E5%AE%B6%E5%98%B4", house?.uri)

        // 3. Followup Plan pre-launches Deep-Link straight to search results before Round 0 LLM
        val prelaunchSearch = launcher.plan("在小红书搜降噪耳机并告诉我前两个评价") as?
            ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertNotNull(prelaunchSearch)
        assertEquals("小红书", prelaunchSearch?.app)
        assertEquals("降噪耳机", prelaunchSearch?.searchDeepLinkQuery)

        val prelaunchBili = launcher.plan("在B站搜金铲铲并按播放量排序") as?
            ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertNotNull(prelaunchBili)
        assertEquals("哔哩哔哩", prelaunchBili?.app)
        assertEquals("金铲铲", prelaunchBili?.searchDeepLinkQuery)

        // 4. Verb-optional instant prelaunch & foreground in-app follow-up search teleport!
        val verbOptWx = launcher.plan("微信给张三发消息说晚上吃饭") as?
            ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertNotNull(verbOptWx)
        assertEquals("微信", verbOptWx?.app)

        val fgContDirect = launcher.plan("继续搜索 RTX 5080 显卡", currentForegroundPkg = "com.taobao.taobao") as?
            ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.DirectDeepLinkFinish
        assertNotNull(fgContDirect)
        assertEquals("淘宝", fgContDirect?.app)
        assertEquals("RTX 5080 显卡", fgContDirect?.query)

        val fgContFollowup = launcher.plan(
            "继续搜索 RTX 5080 显卡，停在搜索结果页，只查看，不下单",
            currentForegroundPkg = "com.taobao.taobao",
        ) as? ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertNotNull(fgContFollowup)
        assertEquals("淘宝", fgContFollowup?.app)
        assertEquals("RTX 5080 显卡", fgContFollowup?.searchDeepLinkQuery)

        // 5. DeepSeek reasoning_content passback & permanent HTTP 4xx classification
        val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "https://api.deepseek.com/v1", deepseekApiKey = "sk-test")
        val serialized = mesh.serializeMessagesJson(
            listOf(SolMeshClient.ChatMessage(role = "assistant", content = "ok", reasoningContent = "")),
            reasoningPassback = true,
        ).toString()
        assertTrue("DeepSeek assistant message must serialize reasoning_content field", serialized.contains("\"reasoning_content\""))
        assertTrue(SolMeshClient.isPermanentRequestFailure(SolMeshClient.HttpFailure(400, "bad request")))
        assertFalse(SolMeshClient.isPermanentRequestFailure(SolMeshClient.HttpFailure(429, "rate limit")))
        assertFalse(SolMeshClient.isPermanentRequestFailure(SolMeshClient.HttpFailure(502, "bad gateway")))
    }
    @Test
    fun acceptedTextWriteWithoutFocusedReadbackNeverClaimsSuccessOrRepeats() = runTest {
        val calls = AtomicInteger()
        val verifier = SolActionContractVerifier(SolNegativeSampleStore())
        val result = verifier.verifyAndHealType(
            expectedText = "输入中文",
            clearFirst = true,
            ctx = SolActionContractVerifier.ActionContext(pkg = "com.example.form"),
            tierSettleMs = 0L,
            exec = object : SolActionContractVerifier.TypeExecutors {
                override fun isSolImeAvailable() = true
                override suspend fun writeViaActionSetText(text: String, clearFirst: Boolean): Boolean {
                    calls.incrementAndGet()
                    return true
                }
                override suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean) =
                    error("A write already happened")
                override suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean) =
                    error("A write already happened")
                override suspend fun readFocusedNode() = SolActionContractVerifier.FocusedNodeReadback(false)
            },
        )
        assertFalse(result.verified)
        assertEquals(1, calls.get())
    }
}
