/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.GameMotionState
import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGameBrainEngine
import ai.sol.next.core.agent.SolGameGenre
import ai.sol.next.core.agent.SolGroundedActionValidator
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolPreDoneTruthVerifier
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.SolTaskScratchpad
import ai.sol.next.core.agent.SolUiStateDiff
import ai.sol.next.core.agent.TapPoint
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolTaskRun
import ai.sol.next.core.hyper.SolModelTierRouter
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.rsi.RsiSkillCompiler
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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
import org.junit.Test

class SolUniversalGameAndTaskMasteryTest {

    private fun sseToolCalls(vararg calls: Triple<String, String, String>): String = buildString {
        val items = calls.mapIndexed { idx, (id, name, argsJson) ->
            val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
            """{"index":$idx,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}"""
        }.joinToString(",")
        append("""data: {"choices":[{"delta":{"tool_calls":[$items]}}]}""" + "\n\n")
        append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n")
        append("data: [DONE]\n\n")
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
        onAskUser: (suspend (String, List<String>, Boolean, Boolean) -> String?)? = null,
    ): SolGroundedAgent = SolGroundedAgent(
        mesh = mesh,
        rsi = RsiSkillCompiler(File.createTempFile("rsi_uni_", ".json")),
        rawOs = os,
        onAskUser = onAskUser,
    )

    // --------------------------------------------------------- 1. UiSurfaceKind & Compact TSV Pruning

    @Test
    fun uiSurfaceKindSeparatesBusinessMiniProgramsAndFlutterFromRealGamesAndCompactsTsv() {
        // 1. WeChat business Mini-Program (Meituan / Luckin) MUST be MINI_PROGRAM_APP (NOT a game!)
        val meituanMiniProgram = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            widthPx = 1080,
            heightPx = 2400,
            ocrSummary = "美团外卖 门店自提 购物车 订单",
            elements = listOf(
                UiElement(1, "icon_btn", "更多", bounds = UiBounds(790, 48, 880, 110), clickable = true),
                UiElement(2, "icon_btn", "关闭", bounds = UiBounds(890, 48, 975, 110), clickable = true),
            ),
        )
        assertEquals(UiSnapshot.UiSurfaceKind.MINI_PROGRAM_APP, meituanMiniProgram.surfaceKind)
        assertFalse("Business Mini-Program MUST NOT be misclassified as a game", meituanMiniProgram.isGameOrCanvas)
        assertTrue(meituanMiniProgram.needsHybridOcrGrounding)

        // 2. Portrait Flutter app without Semantics (0 native elements, no game cues/flux) -> HYBRID_SPARSE_APP
        val flutterApp = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.example.shopflutter",
            activity = "MainActivity",
            widthPx = 1080,
            heightPx = 2400,
            elements = emptyList(),
        )
        assertEquals(UiSnapshot.UiSurfaceKind.HYBRID_SPARSE_APP, flutterApp.surfaceKind)
        assertFalse("Portrait Flutter business app without game signals MUST NOT be a game", flutterApp.isGameOrCanvas)
        assertTrue(flutterApp.needsHybridOcrGrounding)

        // 3. Unlisted indie Android game detected via OS metadata & continuous frame flux!
        val indieGame = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.unknown.indiequest",
            activity = "UnityPlayerActivity",
            widthPx = 2400,
            heightPx = 1080,
            osDeclaredGame = true,
            hasContinuousFrameFlux = true,
            elements = listOf(
                UiElement(1, "text", "", className = "com.unity3d.player.UnityPlayer", bounds = UiBounds(0, 0, 999, 999)),
            ),
        )
        assertEquals(UiSnapshot.UiSurfaceKind.NATIVE_GAME, indieGame.surfaceKind)
        assertTrue(indieGame.isGameOrCanvas)
        val det = SolGameBrainEngine.detectGameSignals(indieGame)
        assertTrue(det.isGame)
        assertTrue("Expected S1 OS category signal", "S1_OS_CATEGORY_GAME" in det.matchedSignals)
        assertTrue("Expected S4 continuous frame flux signal", "S4_CONTINUOUS_FRAME_FLUX" in det.matchedSignals)

        // 4. Real portrait WeChat Mini-Game with live frame flux + game OCR cues -> MINI_PROGRAM_GAME
        val wechatMiniGame = UiSnapshot(
            snapshotId = 4L,
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            widthPx = 1080,
            heightPx = 2400,
            hasContinuousFrameFlux = true,
            ocrSummary = "出牌 不出 抢地主",
            elements = listOf(
                UiElement(1, "icon_btn", "更多", bounds = UiBounds(790, 48, 880, 110), clickable = true),
                UiElement(2, "icon_btn", "关闭", bounds = UiBounds(890, 48, 975, 110), clickable = true),
            ),
        )
        assertEquals(UiSnapshot.UiSurfaceKind.MINI_PROGRAM_GAME, wechatMiniGame.surfaceKind)
        assertTrue(wechatMiniGame.isGameOrCanvas)

        // 5. Compact TSV drops decorative nodes + subsumed child text & uses @(x,y) coords for major token savings!
        val verboseElements = listOf(
            UiElement(1, "item", "索尼 WH-1000XM5 降噪耳机 ¥1899 月销2000+", bounds = UiBounds(20, 160, 960, 380), clickable = true),
            UiElement(2, "text", "索尼 WH-1000XM5 降噪耳机", bounds = UiBounds(260, 180, 920, 240)),
            UiElement(3, "text", "¥1899", bounds = UiBounds(260, 260, 480, 310)),
            UiElement(4, "text", "月销2000+", bounds = UiBounds(500, 260, 760, 310)),
            UiElement(5, "text", "···", bounds = UiBounds(900, 180, 950, 220)),
            UiElement(6, "text", "", bounds = UiBounds(0, 390, 999, 400)),
            UiElement(7, "btn", "加入购物车", bounds = UiBounds(640, 880, 940, 950), clickable = true),
        )
        val denseCardSnap = UiSnapshot(snapshotId = 5L, pkg = "com.taobao.taobao", elements = verboseElements)
        val compact = denseCardSnap.formatCompactTsvForAgent()
        assertTrue("Compact TSV must preserve clickable parent card", compact.contains("#1 item"))
        assertTrue("Compact TSV must use compact @(x,y) coords", compact.contains("@(790,915)"))
        assertFalse("Subsumed child TextView #2 must be pruned", compact.contains("#2 "))
        assertFalse("Subsumed child price #3 must be pruned", compact.contains("#3 "))
        assertFalse("Decorative ellipsis #5 must be pruned", compact.contains("#5 "))
        assertFalse("Empty node #6 must be pruned", compact.contains("#6 "))
    }

    // --------------------------------------------------------- 2. 7-Genre Universal Game Brain

    @Test
    fun universalSevenGenreClassifierAndPlaybooksCoverAllGenresWithZeroBloat() {
        assertEquals(
            SolGameGenre.MMORPG_TURN_BASED,
            SolGameBrainEngine.classifyGenre("com.gbits.atm", "玩问道做师门任务"),
        )
        assertEquals(
            SolGameGenre.MOBA_ARENA,
            SolGameBrainEngine.classifyGenre("com.tencent.tmgp.sgame", "打一把王者荣耀"),
        )
        assertEquals(
            SolGameGenre.ARPG_3D_SANDBOX,
            SolGameBrainEngine.classifyGenre("com.miHoYo.Yuanshen", "做原神每日委托"),
        )
        assertEquals(
            SolGameGenre.FPS_SHOOTER,
            SolGameBrainEngine.classifyGenre("com.tencent.tmgp.pubgmhd", "和平精英跳伞吃鸡"),
        )
        assertEquals(
            SolGameGenre.AUTO_CHESS_CARD_SLG,
            SolGameBrainEngine.classifyGenre("com.tencent.jkchess", "金铲铲运营"),
        )
        assertEquals(
            SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM,
            SolGameBrainEngine.classifyGenre("com.happyelements.AndroidAnimal", "开心消消乐过关"),
        )
        assertEquals(
            SolGameGenre.MINI_PROGRAM_H5_GENERIC,
            SolGameBrainEngine.classifyGenre(
                pkg = "com.tencent.mm",
                surfaceKind = UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME,
            ),
        )
        // Dynamic mid-run genre promotion from live OCR inside an unknown mini-game!
        assertEquals(
            SolGameGenre.MMORPG_TURN_BASED,
            SolGameBrainEngine.classifyGenre(
                pkg = "com.tencent.mm",
                ocrSummary = "师门任务 自动寻路中 自动战斗",
                surfaceKind = UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME,
            ),
        )
        // Every genre playbook must stay ultra-compact (< 650 chars)
        for (genre in SolGameGenre.entries) {
            val pb = SolGameBrainEngine.buildGenrePlaybook(genre)
            assertTrue("Playbook for $genre must be non-empty", pb.isNotBlank())
            assertTrue("Playbook for $genre must be compact (<650 chars), got ${pb.length}", pb.length < 650)
        }
    }

    // --------------------------------------------------------- 3. 3-State Game Motion Classifier & VD Recovery

    @Test
    fun threeStateGameMotionClassifierToleratesCalmWaitAndTriggersVdRecoveryOnTrueFreeze() {
        assertEquals(-1, SolGameBrainEngine.dHashHamming("", ""))
        assertEquals(0, SolGameBrainEngine.dHashHamming("1122334455667788", "1122334455667788"))
        assertTrue(SolGameBrainEngine.dHashHamming("0000000000000000", "ffffffffffffffff") == 64)

        val snapA = UiSnapshot(1L, pkg = "com.gbits.atm", widthPx = 2400, heightPx = 1080, frameDHash = "1122334455667788", ocrSummary = "\"师门任务\"@(120,300)")
        val snapBMoving = snapA.copy(snapshotId = 2L, frameDHash = "aabbccddeeff0011")
        val diffMoving = SolUiStateDiff.compute(snapA, snapBMoving)

        // 1. Active battle/auto-pathing motion -> ACTIVE_MOTION + progress!
        val activeEval = SolGameBrainEngine.classifyMotion(
            before = snapA, after = snapBMoving, diff = diffMoving, execOk = true,
            isWaitTurn = false, consecutiveGameWaits = 0, consecutiveFrozenTurns = 2,
            distinctFrozenTapCount = 2, currentGameStallStreak = 2, surfaceRecoveriesInEpisode = 0,
        )
        assertEquals(GameMotionState.ACTIVE_MOTION, activeEval.state)
        assertTrue(activeEval.madeProgress)
        assertFalse(activeEval.incrementStallStreak)

        // 2. Deliberate calm wait (up to 3 turns) -> WAIT_SETTLING, zero stall penalty!
        val snapSame = snapA.copy(snapshotId = 3L)
        val diffSame = SolUiStateDiff.compute(snapA, snapSame)
        val calmWait = SolGameBrainEngine.classifyMotion(
            before = snapA, after = snapSame, diff = diffSame, execOk = true,
            isWaitTurn = true, consecutiveGameWaits = 2, consecutiveFrozenTurns = 0,
            distinctFrozenTapCount = 0, currentGameStallStreak = 0, surfaceRecoveriesInEpisode = 0,
        )
        assertEquals(GameMotionState.WAIT_SETTLING, calmWait.state)
        assertTrue("Calm wait must NOT stall-penalize", calmWait.madeProgress)
        assertFalse(calmWait.incrementStallStreak)

        // 3. True frozen surface (3 frozen turns across >= 2 distinct tap zones) -> TRUE_FROZEN_SURFACE + VD recovery!
        val frozenEval = SolGameBrainEngine.classifyMotion(
            before = snapA, after = snapSame, diff = diffSame, execOk = true,
            isWaitTurn = false, consecutiveGameWaits = 0, consecutiveFrozenTurns = 2,
            distinctFrozenTapCount = 2, currentGameStallStreak = 2, surfaceRecoveriesInEpisode = 0,
        )
        assertEquals(GameMotionState.TRUE_FROZEN_SURFACE, frozenEval.state)
        assertTrue("Frozen surface must trigger VirtualDisplay recovery", frozenEval.shouldRecoverVirtualDisplay)
        assertTrue("Frozen surface must trigger reasoning escalation", frozenEval.shouldEscalateReasoning)
    }

    @Test
    fun frozenVirtualDisplayGameSurfaceAutoTriggersRecoverVirtualDisplaySurface() = runBlocking {
        val server = MockWebServer()
        // 3 distinct taps on frozen game canvas -> turn 3 triggers os.recoverVirtualDisplaySurface()!
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("c1", "ui_click", """{"x":120,"y":300}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("c2", "ui_click", """{"x":500,"y":500}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("c3", "ui_click", """{"x":800,"y":700}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("c4", "task_finish", """{"status":"done","summary":"已自动唤醒虚拟屏并完成任务。","evidence":"画面已恢复"}"""))))
        server.start()
        try {
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'), deepseekApiKey = "k")
            val recoveries = AtomicInteger(0)
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.gbits.atm"
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = "✓ tap"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "✓ swipe"
                override suspend fun openApp(query: String) = "✓ open"
                override suspend fun globalAction(action: String) = "✓ nav"
                override suspend fun recoverVirtualDisplaySurface(): Boolean {
                    recoveries.incrementAndGet()
                    return true
                }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = 1L,
                        pkg = "com.gbits.atm",
                        widthPx = 2400,
                        heightPx = 1080,
                        frameDHash = if (recoveries.get() > 0) "fedcba9876543210" else "1111111111111111",
                        ocrSummary = if (recoveries.get() > 0) "\"任务完成\"@(500,500)" else "\"师门任务\"@(120,300)",
                        elements = emptyList(),
                    )
            }
            val agent = dummyAgent(mesh = mesh, os = fakeOs)
            agent.execute("在问道里继续做师门任务").toList()
            assertEquals("True frozen game canvas across 3 turns & >=2 distinct taps must fire recoverVirtualDisplaySurface once", 1, recoveries.get())
        } finally {
            server.shutdown()
        }
    }

    // --------------------------------------------------------- 4. Marathon Memory Hygiene & Sliding Window

    @Test
    fun marathonGameMemoryHygieneRetainsSlidingWindowAndStateLedgerWhileNonGameStaysAtOneImage() {
        val ledger = SolGameBrainEngine.SolGameStateLedger(SolGameGenre.MMORPG_TURN_BASED)
        val snap1 = UiSnapshot(1L, pkg = "com.gbits.atm", widthPx = 2400, heightPx = 1080, ocrSummary = "\"师门任务(3/20)\"@(120,300) \"自动战斗\"@(880,820)")
        repeat(40) { idx ->
            ledger.observeTurn(
                step = idx + 1,
                actionDesc = "ui_click(120,300)",
                tappedCoord = (100 + idx) to 300,
                tappedLabel = if (idx % 5 == 0) "关闭" else "师门任务_${idx % 15}",
                afterSnap = snap1,
                pixelHamming = 12,
            )
        }
        val block = ledger.formatPinnedBlock()
        assertTrue(block.contains("游戏持久战局台账"))
        assertTrue(block.contains("师门任务"))
        assertTrue("Ledger block must stay strictly under 850 chars", block.length <= 850)
        assertTrue("Dismissed popups capped at 8", ledger.lastDismissedPopups.size <= 8)
        assertTrue("LRU button coords capped at 12", ledger.lastSuccessfulButtonCoords.size <= 12)

        val agent = dummyAgent()
        val msgs = mutableListOf(
            SolMeshClient.ChatMessage("system", "SYS"),
            SolMeshClient.ChatMessage("user", "玩问道两小时"),
        )
        for (i in 1..20) {
            msgs += SolMeshClient.ChatMessage("assistant", "step_$i", toolCalls = listOf(SolMeshClient.ToolCall("id_$i", "ui_click", "{}")))
            msgs += SolMeshClient.ChatMessage("tool", "ok_$i", toolCallId = "id_$i")
            msgs += SolMeshClient.ChatMessage(
                role = "user",
                content = "最新高清画面\n[屏幕观测数据]\nSCREEN pkg=com.gbits.atm 2400x1080\n[OCR] \"师门任务$i\"@(120,300)\n" + "X".repeat(250),
                imageBase64Png = "B64_FRAME_$i",
            )
        }
        // Non-game default keeps <= 1 image (100% parity with SolTaskModePerfectionTest!)
        val nonGameWin = agent.buildBoundedMultimodalWindow(all = msgs, goalIdx = 1, allowImages = true)
        assertEquals(1, nonGameWin.count { it.imageBase64Png != null })

        // Active game mode retains 2 images (3 on stall!) and pins gameLedgerBlock + compresses pruned frames!
        val gameWin = agent.buildBoundedMultimodalWindow(
            all = msgs,
            goalIdx = 1,
            allowImages = true,
            maxRetainedImages = 2,
            gameLedgerBlock = block,
        )
        assertEquals(2, gameWin.count { it.imageBase64Png != null })
        assertTrue(gameWin.last().content.contains("游戏持久战局台账"))
        assertTrue(gameWin.any { it.imageBase64Png == null && it.content.startsWith("[历史帧已压缩]") })
    }

    // --------------------------------------------------------- 5. Ironclad Game Anti-Recharge & Zero False Pauses

    @Test
    fun ironcladGameAntiRechargeLockCatchesRawCanvasCoordsWithZeroFalsePauses() {
        val agent = dummyAgent()
        val policy = SolSensitiveGuard.SensitivePolicy.paymentOnly()
        val gameHudSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.gbits.atm",
            widthPx = 2400,
            heightPx = 1080,
            ocrSummary = """"首充¥6"@(820,420) "648元"@(500,600) "购买元宝"@(680,520) "免费领取"@(200,300) "师门任务"@(120,380) "确认出战"@(750,850) "装备"@(320,760) "卖出铜币"@(420,760) "关闭"@(930,90)""",
            elements = emptyList(),
        )
        assertEquals("首充¥6", SolGameBrainEngine.resolveGameOcrLabelAtCoord(825, 415, gameHudSnap))
        assertEquals("免费领取", SolGameBrainEngine.resolveGameOcrLabelAtCoord(195, 305, gameHudSnap))

        // 1. Raw canvas taps on recharge targets MUST pause for payment confirmation!
        for ((x, y) in listOf(820 to 420, 500 to 600, 680 to 520)) {
            val dec = agent.evaluateToolSensitiveDecision(
                toolName = "ui_click",
                validatedArgs = buildJsonObject { put("x", x); put("y", y) },
                targetIdLabel = "",
                isUiMutating = true,
                currentSnap = gameHudSnap,
                policy = policy,
                turnApprovedCategories = emptySet(),
            )
            assertNotNull("Expected recharge lock at ($x,$y)", dec)
            assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue(dec.requiresConfirmation)
        }

        // 2. Free in-game actions on the EXACT SAME HUD (even with "首充" visible in corner!) -> ZERO false pauses!
        for ((x, y) in listOf(200 to 300, 120 to 380, 750 to 850, 320 to 760, 420 to 760, 930 to 90)) {
            val dec = agent.evaluateToolSensitiveDecision(
                toolName = "ui_click",
                validatedArgs = buildJsonObject { put("x", x); put("y", y) },
                targetIdLabel = "",
                isUiMutating = true,
                currentSnap = gameHudSnap,
                policy = policy,
                turnApprovedCategories = emptySet(),
            )
            assertNull("Safe free game tap at ($x,$y) MUST NOT pause, got: $dec", dec)
        }

        // 3. Non-game precision: "领红包" allowed (no payment confirmation!); product detail page "确定" allowed; chat text/reason never falsely trips!
        val redPacketDec = SolSensitiveGuard.evaluateAction("ui_click", "领红包", "com.tencent.mm", "", policy)
        assertTrue(
            "领红包 must NOT pause for confirmation or classify as PAYMENT, got: $redPacketDec",
            redPacketDec == null || (!redPacketDec.requiresConfirmation && redPacketDec.category != SolSensitiveGuard.SensitiveCategory.PAYMENT),
        )
        assertFalse(SolSensitiveGuard.isPaymentScreen("商品详情 加入购物车 立即购买 实付款 ¥199"))
        assertNull(
            SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = "确定",
                currentPackage = "com.taobao.taobao",
                screenText = "商品详情 加入购物车 立即购买 实付款 ¥199",
                policy = policy,
            ),
        )
        val chatSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.tencent.mm",
            elements = listOf(UiElement(1, "input", "发送消息", bounds = UiBounds(80, 900, 780, 960), editable = true, focused = true)),
            focusedInput = FocusedInputSnapshot(elementId = 1, text = "", hint = "发送消息", isPassword = false),
        )
        val chatTypeDec = agent.evaluateToolSensitiveDecision(
            toolName = "ui_type",
            validatedArgs = buildJsonObject { put("text", "明天便宜点我就立即支付下单"); put("submit", false) },
            targetIdLabel = "",
            isUiMutating = true,
            currentSnap = chatSnap,
            policy = policy,
            turnApprovedCategories = emptySet(),
        )
        assertFalse(
            "Chat text must NEVER trigger payment confirmation: $chatTypeDec",
            chatTypeDec?.category == SolSensitiveGuard.SensitiveCategory.PAYMENT && chatTypeDec.requiresConfirmation,
        )
    }

    // --------------------------------------------------------- 6. Universal Game Primitives & Validator

    @Test
    fun universalGamePrimitivesAndValidatorCanonicalizeGestureRegionAndWaitDuration() = runBlocking {
        // 1. Validator canonicalizes x1/y1/x2/y2 floats & pixels on ui_gesture and ui_inspect(region)
        val snap = UiSnapshot(1L, pkg = "com.gbits.atm", widthPx = 2400, heightPx = 1080, elements = emptyList())
        val vFloat = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_gesture",
            args = buildJsonObject { put("kind", "hold_drag"); put("x1", 0.25); put("y1", 0.5); put("x2", 0.75); put("y2", 0.5) },
            snapshot = snap,
        ) as SolGroundedActionValidator.Verdict.Approved
        assertEquals(249, vFloat.args["x1"]?.jsonPrimitive?.intOrNull)
        assertEquals(499, vFloat.args["y1"]?.jsonPrimitive?.intOrNull)
        assertEquals(749, vFloat.args["x2"]?.jsonPrimitive?.intOrNull)

        val vPx = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_inspect",
            args = buildJsonObject { put("mode", "region"); put("x1", 1200); put("y1", 540); put("x2", 1800); put("y2", 810) },
            snapshot = snap,
        ) as SolGroundedActionValidator.Verdict.Approved
        assertEquals(500, vPx.args["x1"]?.jsonPrimitive?.intOrNull)
        assertEquals(749, vPx.args["x2"]?.jsonPrimitive?.intOrNull)

        // Landscape Mini-Program capsule guard allows x=820, y=100 (outside landscape capsule x>=875) and blocks x=900, y=100!
        val landMiniGame = UiSnapshot(
            2L, pkg = "com.tencent.mm", activity = "AppBrandUI", widthPx = 2400, heightPx = 1080, elements = emptyList(),
        )
        assertTrue(
            SolGroundedActionValidator.validateAndHeal("ui_click", buildJsonObject { put("x", 820); put("y", 100) }, landMiniGame)
                is SolGroundedActionValidator.Verdict.Approved,
        )
        assertTrue(
            SolGroundedActionValidator.validateAndHeal("ui_click", buildJsonObject { put("x", 900); put("y", 100) }, landMiniGame)
                is SolGroundedActionValidator.Verdict.Rejected,
        )

        // 2. End-to-end tool dispatch for wait(duration_ms), hold_drag, joystick_move, camera_pan, rapid_tap, region OCR!
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t1", "ui_navigate", """{"action":"wait","duration_ms":3200}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t2", "ui_gesture", """{"kind":"hold_drag","x1":200,"y1":500,"x2":700,"y2":500,"hold_ms":250}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t3", "ui_gesture", """{"kind":"joystick_move","x1":180,"y1":710,"direction":"right","duration_ms":1400}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t4", "ui_gesture", """{"kind":"rapid_tap","x1":500,"y1":600,"count":4,"interval_ms":80}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t5", "ui_inspect", """{"mode":"region","x1":100,"y1":100,"x2":400,"y2":220}"""))))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("t6", "task_finish", """{"status":"done","summary":"已验证全部通用游戏原语。","evidence":"全部成功"}"""))))
        server.start()
        try {
            var waitedMs = 0L
            var dragHoldMs = 0L
            var joystickHoldMs = 0L
            var rapidTapCount = 0
            var regionCalled = false
            var stepCounter = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.gbits.atm"
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = "✓ tap"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "✓ swipe"
                override suspend fun openApp(query: String) = "✓ open"
                override suspend fun globalAction(action: String) = "✓ nav"
                override suspend fun groundedNavigate(action: String, durationMs: Long): GroundedActionResult {
                    waitedMs = durationMs
                    return GroundedActionResult(true, "✓ wait ${durationMs}ms", "wait")
                }
                override suspend fun drag(
                    fromQuery: String, toQuery: String, x1: Int, y1: Int, x2: Int, y2: Int,
                    holdMs: Long, durationMs: Long, settleMs: Long, longPressFirst: Boolean,
                ): String {
                    dragHoldMs = holdMs
                    return "✓ drag hold=$holdMs"
                }
                override suspend fun multiTouch(tracks: List<ai.sol.next.core.graph.MultiTouchTrack>): String {
                    val stick=tracks.single()
                    val samples=stick.timedPoints()
                    assertEquals(180,stick.x1)
                    assertEquals(710,stick.y1)
                    assertTrue(stick.x2>stick.x1)
                    assertEquals(stick.y1,stick.y2)
                    assertEquals(stick.x2,samples[1].x)
                    assertEquals(stick.y2,samples[1].y)
                    assertTrue(samples[1].atMs in 1..110L)
                    assertEquals(0L,stick.startMs)
                    joystickHoldMs=stick.endMs
                    return "✓ joystick"
                }
                override suspend fun groundedTapSequence(points: List<TapPoint>): GroundedActionResult {
                    rapidTapCount = points.size
                    return GroundedActionResult(true, "✓ rapid ${points.size}", "tap_sequence")
                }
                override suspend fun inspectRegionOcr(x1: Int, y1: Int, x2: Int, y2: Int): String {
                    regionCalled = (x1 == 100 && y1 == 100 && x2 == 400 && y2 == 220)
                    return "HP 9800/10000"
                }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot {
                    stepCounter++
                    return UiSnapshot(
                        snapshotId = stepCounter.toLong(),
                        pkg = "com.gbits.atm",
                        widthPx = 2400,
                        heightPx = 1080,
                        frameDHash = "%016x".format(stepCounter * 0x12345L),
                        elements = emptyList(),
                    )
                }
            }
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'), deepseekApiKey = "k")
            val agent = dummyAgent(mesh = mesh, os = fakeOs)
            agent.execute("在问道里测试游戏操作").toList()
            assertEquals(3200L, waitedMs)
            assertEquals(250L, dragHoldMs)
            assertEquals(1400L, joystickHoldMs)
            assertEquals(4, rapidTapCount)
            assertTrue(regionCalled)
        } finally {
            server.shutdown()
        }
    }

    // --------------------------------------------------------- 7. Adaptive Model Tier Router Escalation

    @Test
    fun adaptiveModelTierRouterEscalatesGamesAndStallsWhileKeepingRoutineMinimal() {
        val routine = SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-flash",
            strongModelAlias = "deepseek-pro",
            baseEffort = "minimal",
            forceLowestTaskThinking = true,
            allowStallEscalation = true,
        )
        assertEquals("minimal", routine.reasoningEffort)
        assertEquals("deepseek-flash", routine.modelAlias)

        val activeGame = SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-flash",
            strongModelAlias = "deepseek-pro",
            baseEffort = "minimal",
            forceLowestTaskThinking = true,
            isGameMode = true,
            allowStallEscalation = true,
        )
        assertEquals("low", activeGame.reasoningEffort)

        val stalledGame = SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-flash",
            strongModelAlias = "deepseek-pro",
            baseEffort = "low",
            isGameMode = true,
            gameStallStreak = 2,
            allowStallEscalation = true,
        )
        assertEquals(SolModelTierRouter.Tier.DEEP_PRO, stalledGame.tier)
        assertEquals("high", stalledGame.reasoningEffort)
        assertEquals("deepseek-pro", stalledGame.modelAlias)

        val stalledTask = SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-flash",
            strongModelAlias = "deepseek-pro",
            baseEffort = "minimal",
            stallFuseStreak = 2,
            forceLowestTaskThinking = true,
            allowStallEscalation = true,
        )
        assertEquals(SolModelTierRouter.Tier.DEEP_PRO, stalledTask.tier)
        assertEquals("high", stalledTask.reasoningEffort)
    }

    // --------------------------------------------------------- 8. Multi-App Scope, DeepLink Tier-0, 7-Gate Anomaly & Round-1 CAPTCHA

    @Test
    fun crossAppTaskRunScopeDeepLinkCatalogTier0AndSevenGateMidChainAnomaly() = runBlocking {
        // 1. Multi-app scope ("在京东和拼多多比价蓝牙耳机，然后把结果发给微信里的张三，顺便定明早7点半闹钟")
        val multi = SolTaskRun("在京东和拼多多比价蓝牙耳机，然后把结果发给微信里的张三，顺便定明早7点半闹钟")
        assertTrue(multi.allowsTarget("京东"))
        assertTrue(multi.allowsTarget("拼多多"))
        assertTrue(multi.allowsTarget("微信"))
        assertTrue(multi.allowsTarget("时钟"))
        assertTrue(multi.allowsSystemNavigation("alarm"))
        assertTrue(multi.acceptsForeground("com.miui.clock"))
        assertTrue(multi.acceptsForeground("com.oplus.alarmclock"))
        assertFalse(multi.allowsTarget("抖音"))

        // 2. SolDeepLinkCatalog.matchInstantIntent wired into Tier-0 (0 LLM calls!)
        var launchedUri = ""
        val zeroLlmOs = object : OsDriverPort {
            override fun isConnected() = true
            override fun readUiGraphSummary() = ""
            override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
            override suspend fun openApp(query: String) = "ok"
            override suspend fun openDeepLink(target: String, query: String): String {
                launchedUri = target
                return "⚡ Deep-Link 直达 $target"
            }
            override suspend fun globalAction(action: String) = "ok"
        }
        val agentZero = dummyAgent(os = zeroLlmOs)
        val navEvents = agentZero.execute("打开高德导航去首都机场").toList()
        val navDone = navEvents.filterIsInstance<CognitiveEvent.Completed>().single()
        assertTrue("Expected 0-LLM System0 completion", navDone.usedSystem0 && navDone.verified)
        assertTrue("Expected amapuri route URI, got: $launchedUri", launchedUri.startsWith("amapuri://route/plan/"))

        // 3. 7-Gate Mid-Chain Anomaly Detector
        val prev = UiSnapshot(
            1L, pkg = "com.taobao.taobao", activity = "HomeActivity",
            elements = listOf(UiElement(1, "btn", "搜索", bounds = UiBounds(100, 60, 800, 120), clickable = true)),
        )
        // Gate 1: Unexpected package jump
        val pkgJump = prev.copy(snapshotId = 2L, pkg = "com.ad.spam", activity = "AdActivity")
        assertEquals(
            "UNEXPECTED_PACKAGE_CHANGE",
            agentZero.evaluateMidChainAnomaly(prev, pkgJump, "click", "type", buildJsonObject { put("op", "type"); put("text", "耳机") }, SolUiStateDiff.compute(prev, pkgJump))?.code,
        )
        // Gate 2: CAPTCHA popped up mid-chain
        val captchaLive = prev.copy(
            snapshotId = 3L,
            elements = listOf(UiElement(1, "text", "请拖动滑块完成安全验证", bounds = UiBounds(100, 300, 900, 420))),
        )
        assertTrue(
            agentZero.evaluateMidChainAnomaly(prev, captchaLive, "click", "type", buildJsonObject { put("op", "type"); put("text", "耳机") }, SolUiStateDiff.compute(prev, captchaLive))
                ?.code?.startsWith("MID_CHAIN_BLOCKER") == true,
        )
        // Gate 4: click -> type produced 0 change and no EditText
        assertEquals(
            "MISSING_INPUT_PREREQUISITE",
            agentZero.evaluateMidChainAnomaly(prev, prev.copy(snapshotId = 4L), "click", "type", buildJsonObject { put("op", "type"); put("text", "耳机") }, SolUiStateDiff.compute(prev, prev.copy(snapshotId = 4L)))?.code,
        )
        // Gate 5: Unanchored coordinate drift on Activity jump
        val drifted = UiSnapshot(
            5L, pkg = "com.taobao.taobao", activity = "PromoPopupActivity",
            elements = listOf(UiElement(1, "btn", "立即抽奖", bounds = UiBounds(100, 500, 900, 600), clickable = true)),
        )
        assertEquals(
            "COORD_LAYOUT_DRIFT",
            agentZero.evaluateMidChainAnomaly(prev, drifted, "click", "click", buildJsonObject { put("op", "click"); put("x", 500); put("y", 500) }, SolUiStateDiff.compute(prev, drifted))?.code,
        )

        // 4. Round-1 CAPTCHA triggers direct human handoff without clicking slider!
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseToolCalls(Triple("tc_cap", "ui_gesture", """{"kind":"drag","x1":200,"y1":500,"x2":800,"y2":500}"""))))
        server.start()
        try {
            var askedManual = false
            var dragged = false
            val capOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.demo.app"
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
                    dragged = true
                    return "ok"
                }
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean, encodeImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = 1L,
                        pkg = "com.demo.app",
                        elements = listOf(UiElement(1, "text", "请拖动滑块完成安全验证", bounds = UiBounds(100, 300, 900, 420))),
                    )
            }
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'), deepseekApiKey = "k")
            val capAgent = dummyAgent(
                mesh = mesh,
                os = capOs,
                onAskUser = { _, _, _, needManual ->
                    askedManual = needManual
                    "取消任务"
                },
            )
            capAgent.execute("在应用里登录查询订单").toList()
            assertTrue("Round-1 CAPTCHA must hand off directly to human user", askedManual)
            assertFalse("Agent must NEVER drag or attempt to solve CAPTCHA slider", dragged)
        } finally {
            server.shutdown()
        }
    }

    // --------------------------------------------------------- 9. Persisted Cross-App Scratchpad & Pre-Done Truth Verifier

    @Test
    fun persistedCrossAppScratchpadAndPreDoneTruthVerifierBlockHallucinatedDone() {
        val dir = Files.createTempDirectory("sol_scratchpad_test").toFile()
        try {
            val ckpt = File(dir, "turn_1_scratchpad.json")
            val sp = SolTaskScratchpad("在京东和拼多多比价索尼XM5并微信发给张三", ckpt)
            sp.seedPendingSubgoals(listOf("京东查价", "拼多多查价", "微信发送给张三"))
            sp.recordAppVisit("com.jingdong.app.mall")
            sp.recordFact("京东", "京东_索尼XM5", "¥1899 自营", 4)
            sp.markSubgoalCompleted("京东查价")
            sp.recordAppVisit("com.xunmeng.pinduoduo")
            sp.recordFact("拼多多", "拼多多_索尼XM5", "¥1749 百亿补贴", 11)
            sp.markSubgoalCompleted("拼多多查价")
            sp.saveCheckpoint()

            // Reload into a brand-new instance simulating 8-pass recovery restart!
            val reloaded = SolTaskScratchpad("在京东和拼多多比价索尼XM5并微信发给张三", ckpt)
            val block = reloaded.formatPinnedBlock()
            assertTrue(block.contains("¥1899"))
            assertTrue(block.contains("¥1749"))
            assertTrue(block.contains("[✓]京东查价"))
            assertTrue(block.contains("[ ]微信发送给张三"))

            // Pinned even when all.size <= 26!
            val agent = dummyAgent()
            val shortMsgs = listOf(
                SolMeshClient.ChatMessage("system", "SYS"),
                SolMeshClient.ChatMessage("user", "GOAL"),
                SolMeshClient.ChatMessage("assistant", "call", toolCalls = listOf(SolMeshClient.ToolCall("1", "ui_click", "{}"))),
                SolMeshClient.ChatMessage("tool", "ok", toolCallId = "1"),
            )
            val win = agent.buildBoundedMultimodalWindow(
                all = shortMsgs,
                goalIdx = 1,
                scratchpadBlock = block,
            )
            assertTrue("Scratchpad MUST stay pinned even below 26 messages", win.last().content.contains("¥1749"))
        } finally {
            dir.deleteRecursively()
        }

        // SolPreDoneTruthVerifier checks
        // 1. WeChat send task with unsent draft still sitting in focusedInput -> REJECT!
        val draftSnap = UiSnapshot(
            1L, pkg = "com.tencent.mm",
            focusedInput = FocusedInputSnapshot(elementId = 1, text = "晚上七点见"),
            elements = listOf(UiElement(1, "input", "晚上七点见", bounds = UiBounds(80, 900, 780, 960), editable = true, focused = true)),
        )
        val unsentVerdict = SolPreDoneTruthVerifier.verify(
            goal = "给微信里的张三发消息说晚上七点见",
            summary = "已发送消息给张三。",
            liveSnap = draftSnap,
            lastDiff = null,
            taskRun = SolTaskRun("给微信里的张三发消息说晚上七点见"),
            stepTimeline = listOf("S1:ui_type(晚上七点见)✓Δ@mm"),
            notes = emptyMap(),
        )
        assertFalse("Unsent draft in input MUST block hallucinated done", unsentVerdict.passed)

        // 2. Alarm task with zero AlarmClock / [ON] proof -> REJECT!
        val alarmNoProof = SolPreDoneTruthVerifier.verify(
            goal = "设明早7点半开会闹钟",
            summary = "已设好闹钟。",
            liveSnap = UiSnapshot(2L, pkg = "com.android.deskclock", elements = listOf(UiElement(1, "text", "世界时钟", bounds = UiBounds(20, 40, 300, 100)))),
            lastDiff = null,
            taskRun = SolTaskRun("设明早7点半开会闹钟"),
            stepTimeline = listOf("S1:app_open(时钟)✓Δ@deskclock"),
            notes = emptyMap(),
        )
        assertFalse("Alarm without [ON]/AlarmClock proof MUST be rejected", alarmNoProof.passed)

        // 3. Alarm with live [ON] switch -> PASS!
        val alarmVerified = SolPreDoneTruthVerifier.verify(
            goal = "设明早7点半开会闹钟",
            summary = "已成功创建明早 07:30 开会闹钟并开启。",
            liveSnap = UiSnapshot(
                3L, pkg = "com.android.deskclock",
                elements = listOf(UiElement(1, "switch", "07:30 开会", bounds = UiBounds(800, 200, 940, 280), checkable = true, checked = true)),
            ),
            lastDiff = null,
            taskRun = SolTaskRun("设明早7点半开会闹钟"),
            stepTimeline = listOf("S1:ui_click(保存)✓Δ@deskclock"),
            notes = emptyMap(),
        )
        assertTrue("Verified [ON] alarm must pass", alarmVerified.passed)

        // 4. Price query with vague summary containing zero numbers -> REJECT; with concrete price -> PASS!
        val vaguePrice = SolPreDoneTruthVerifier.verify(
            goal = "查一下索尼XM5耳机多少钱",
            summary = "已经帮你看过了，价格不错。",
            liveSnap = UiSnapshot(4L, pkg = "com.jd.app", elements = listOf(UiElement(1, "text", "销量", bounds = UiBounds(40, 120, 200, 180)))),
            lastDiff = null,
            taskRun = SolTaskRun("查一下索尼XM5耳机多少钱"),
            stepTimeline = listOf("S1:app_open(京东)✓Δ@jd"),
            notes = emptyMap(),
        )
        assertFalse("Price lookup without digits in summary/notes MUST be rejected", vaguePrice.passed)
        val concretePrice = SolPreDoneTruthVerifier.verify(
            goal = "查一下索尼XM5耳机多少钱",
            summary = "京东自营索尼 WH-1000XM5 当前到手价为 ¥1899。",
            liveSnap = UiSnapshot(4L, pkg = "com.jd.app", elements = listOf(UiElement(1, "text", "销量", bounds = UiBounds(40, 120, 200, 180)))),
            lastDiff = null,
            taskRun = SolTaskRun("查一下索尼XM5耳机多少钱"),
            stepTimeline = listOf("S1:app_open(京东)✓Δ@jd"),
            notes = emptyMap(),
        )
        assertTrue("Concrete price summary must pass", concretePrice.passed)
    }

    // --------------------------------------------------------- 10. Triad Audit Regressions (Game Currency, Weather, OTA)

    @Test
    fun freeGameCurrencyRewardsNeverTriggerPaymentWhileExplicitRechargeDoes() {
        val policy = SolSensitiveGuard.SensitivePolicy.paymentOnly()
        val agent = dummyAgent()

        // 1. Free in-game currency rewards MUST NOT trigger payment confirmation!
        for (freeAction in listOf("免费领取元宝", "每日签到领取100元宝", "领取点券奖励", "领取50仙玉", "免费领取灵玉")) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = freeAction,
                currentPackage = "com.gbits.atm",
                screenText = "首充¥6 每日签到 免费领取元宝",
                policy = policy,
                isGameCanvas = true,
            )
            assertTrue(
                "Free game currency reward '$freeAction' MUST NOT require confirmation, got: $dec",
                dec == null || !dec.requiresConfirmation,
            )
        }

        // 2. Explicit recharge / purchase / price / cashier targets MUST lock with PAYMENT + requiresConfirmation = true!
        for (paidAction in listOf("首充¥6元宝", "购买元宝", "买元宝", "充值元宝", "购买点券", "买点券", "购买仙玉", "购买灵玉", "充值648")) {
            val dec = SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = paidAction,
                currentPackage = "com.gbits.atm",
                screenText = "",
                policy = policy,
                isGameCanvas = true,
            )
            assertNotNull("Paid game target '$paidAction' MUST be intercepted", dec)
            assertEquals("Expected PAYMENT for '$paidAction'", SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue("Expected requiresConfirmation=true for '$paidAction'", dec.requiresConfirmation)
        }

        // 3. Raw canvas OCR coordinate resolution on the same game HUD separates free rewards from recharge buttons!
        val mixedHud = UiSnapshot(
            snapshotId = 10L,
            pkg = "com.gbits.atm",
            widthPx = 2400,
            heightPx = 1080,
            ocrSummary = """"免费领取元宝"@(180,300) "每日签到领取100元宝"@(380,300) "领取点券奖励"@(580,300) "首充¥6元宝"@(820,420) "购买元宝"@(680,520) "充值648"@(500,620)""",
            elements = emptyList(),
        )
        for ((x, y) in listOf(180 to 300, 380 to 300, 580 to 300)) {
            val dec = agent.evaluateToolSensitiveDecision(
                toolName = "ui_click",
                validatedArgs = buildJsonObject { put("x", x); put("y", y) },
                targetIdLabel = "",
                isUiMutating = true,
                currentSnap = mixedHud,
                policy = policy,
                turnApprovedCategories = emptySet(),
            )
            assertNull("Free currency reward tap at ($x,$y) MUST NOT pause, got: $dec", dec)
        }
        for ((x, y) in listOf(820 to 420, 680 to 520, 500 to 620)) {
            val dec = agent.evaluateToolSensitiveDecision(
                toolName = "ui_click",
                validatedArgs = buildJsonObject { put("x", x); put("y", y) },
                targetIdLabel = "",
                isUiMutating = true,
                currentSnap = mixedHud,
                policy = policy,
                turnApprovedCategories = emptySet(),
            )
            assertNotNull("Paid game target at ($x,$y) MUST pause", dec)
            assertEquals(SolSensitiveGuard.SensitiveCategory.PAYMENT, dec!!.category)
            assertTrue(dec.requiresConfirmation)
        }
    }

    @Test
    fun qualitativeWeatherPassesPreDoneVerifierWhileQuantitativeTemperatureRequiresDigits() {
        val weatherRainSnap = UiSnapshot(
            snapshotId = 20L,
            pkg = "com.miui.weather2",
            elements = listOf(
                UiElement(1, "text", "明天 全天小雨", bounds = UiBounds(40, 200, 600, 280)),
                UiElement(2, "text", "东北风", bounds = UiBounds(40, 300, 400, 360)),
            ),
        )
        // 1. Qualitative weather question ("是否下雨") answered cleanly with qualitative summary ("明天全天有雨") -> PASS!
        val qualRainPass = SolPreDoneTruthVerifier.verify(
            goal = "打开天气应用，告诉我明天是否下雨",
            summary = "明天全天有雨",
            liveSnap = weatherRainSnap,
            lastDiff = null,
            taskRun = SolTaskRun("打开天气应用，告诉我明天是否下雨"),
            stepTimeline = listOf("S1:app_open(天气)✓Δ@weather2"),
            notes = emptyMap(),
        )
        assertTrue("Qualitative weather answer '明天全天有雨' must pass verifier: ${qualRainPass.missingProof}", qualRainPass.passed)

        // 2. Qualitative weather question with vague summary lacking weather conclusion -> REJECT!
        val qualVagueFail = SolPreDoneTruthVerifier.verify(
            goal = "打开天气应用，告诉我明天是否下雨",
            summary = "已经帮你看过了，明天情况还行。",
            liveSnap = weatherRainSnap,
            lastDiff = null,
            taskRun = SolTaskRun("打开天气应用，告诉我明天是否下雨"),
            stepTimeline = listOf("S1:app_open(天气)✓Δ@weather2"),
            notes = emptyMap(),
        )
        assertFalse("Vague weather summary without qualitative condition must be rejected", qualVagueFail.passed)

        // 3. Hallucinated qualitative weather while still on unrelated launcher screen -> REJECT!
        val launcherSnap = UiSnapshot(
            snapshotId = 21L,
            pkg = "com.android.launcher",
            elements = listOf(UiElement(1, "text", "微信 支付宝 设置", bounds = UiBounds(40, 200, 600, 280))),
        )
        val unsupportedWeather = SolPreDoneTruthVerifier.verify(
            goal = "打开天气应用，告诉我明天是否下雨",
            summary = "明天全天有雨",
            liveSnap = launcherSnap,
            lastDiff = null,
            taskRun = SolTaskRun("打开天气应用，告诉我明天是否下雨"),
            stepTimeline = emptyList(),
            notes = emptyMap(),
        )
        assertFalse("Weather claim without weather screen support must be rejected", unsupportedWeather.passed)

        // 4. Quantitative temperature lookup ("北京今天多少度") without digits -> REJECT!
        val tempNoDigits = SolPreDoneTruthVerifier.verify(
            goal = "北京今天多少度",
            summary = "北京今天天气晴朗，比较暖和。",
            liveSnap = weatherRainSnap,
            lastDiff = null,
            taskRun = SolTaskRun("北京今天多少度"),
            stepTimeline = listOf("S1:app_open(天气)✓Δ@weather2"),
            notes = emptyMap(),
        )
        assertFalse("Quantitative temperature query without digits MUST be rejected", tempNoDigits.passed)

        // 5. Quantitative temperature lookup ("北京今天多少度") with digits -> PASS!
        val tempWithDigits = SolPreDoneTruthVerifier.verify(
            goal = "北京今天多少度",
            summary = "北京今天晴，气温 23°C。",
            liveSnap = weatherRainSnap,
            lastDiff = null,
            taskRun = SolTaskRun("北京今天多少度"),
            stepTimeline = listOf("S1:app_open(天气)✓Δ@weather2"),
            notes = emptyMap(),
        )
        assertTrue("Quantitative temperature query with numeric temperature must pass", tempWithDigits.passed)
    }

    @Test
    fun releaseUpdaterSkipsAssetlessReleaseForWorkingMirrorAndEnforcesStrictAbiCompatibility() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/repos/test/assetless/releases/latest") -> MockResponse().setBody(
                        """{"tag_name":"v9.5.0","name":"Sol Next v9.5.0","draft":false,"body":"Tag published before CI upload","html_url":"https://github.com/test/assetless/releases/tag/v9.5.0","assets":[]}""",
                    )
                    path.endsWith("/working-ota.json") -> MockResponse().setBody(
                        """{"versionCode":949,"versionName":"9.4.9","tag":"v9.4.9","arm64Url":"https://cdn.example.com/v9.4.9/Sol-Next-v9.4.9-arm64.apk","universalUrl":"https://cdn.example.com/v9.4.9/Sol-Next-v9.4.9-universal.apk","arm64Sha256":"1111111111111111111111111111111111111111111111111111111111111111","universalSha256":"2222222222222222222222222222222222222222222222222222222222222222","notes":"Working OTA mirror"}""",
                    )
                    path.endsWith("/arm64-only-ota.json") -> MockResponse().setBody(
                        """{"versionCode":950,"versionName":"9.5.0","tag":"v9.5.0","arm64Url":"https://cdn.example.com/v9.5.0/Sol-Next-v9.5.0-arm64.apk","notes":"ARM64 only mirror"}""",
                    )
                    path.contains("/repos/test/x86-split/releases/latest") -> MockResponse().setBody(
                        """{"tag_name":"v9.5.0","name":"Sol Next v9.5.0","draft":false,"body":"Multi-ABI release","assets":[
                          {"name":"Sol-Next-v9.5.0-arm64-v8a.apk","browser_download_url":"https://github.com/test/x86-split/releases/download/v9.5.0/Sol-Next-v9.5.0-arm64-v8a.apk","size":92000000},
                          {"name":"Sol-Next-v9.5.0-x86_64.apk","browser_download_url":"https://github.com/test/x86-split/releases/download/v9.5.0/Sol-Next-v9.5.0-x86_64.apk","size":96000000},
                          {"name":"Sol-Next-v9.5.0-universal.apk","browser_download_url":"https://github.com/test/x86-split/releases/download/v9.5.0/Sol-Next-v9.5.0-universal.apk","size":140000000}
                        ]}""",
                    )
                    path.contains("/repos/test/arm64-and-universal/releases/latest") -> MockResponse().setBody(
                        """{"tag_name":"v9.5.0","name":"Sol Next v9.5.0","draft":false,"body":"ARM64 + Universal","assets":[
                          {"name":"Sol-Next-v9.5.0-arm64.apk","browser_download_url":"https://github.com/test/arm64-and-universal/releases/download/v9.5.0/Sol-Next-v9.5.0-arm64.apk","size":92000000},
                          {"name":"Sol-Next-v9.5.0-universal.apk","browser_download_url":"https://github.com/test/arm64-and-universal/releases/download/v9.5.0/Sol-Next-v9.5.0-universal.apk","size":140000000}
                        ]}""",
                    )
                    path.contains("/repos/test/arm64-only/releases/latest") -> MockResponse().setBody(
                        """{"tag_name":"v9.5.0","name":"Sol Next v9.5.0","draft":false,"body":"ARM64 only","assets":[
                          {"name":"Sol-Next-v9.5.0-arm64.apk","browser_download_url":"https://github.com/test/arm64-only/releases/download/v9.5.0/Sol-Next-v9.5.0-arm64.apk","size":92000000}
                        ]}""",
                    )
                    path.contains("/repos/test/x86-only-asset/releases/latest") -> MockResponse().setBody(
                        """{"tag_name":"v9.5.0","name":"Sol Next v9.5.0","draft":false,"body":"x86_64 only","assets":[
                          {"name":"Sol-Next-v9.5.0-x86_64.apk","browser_download_url":"https://github.com/test/x86-only-asset/releases/download/v9.5.0/Sol-Next-v9.5.0-x86_64.apk","size":96000000}
                        ]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')

            // 1. Assetless GitHub release (v9.5.0, assets=[]) MUST NOT shadow working structured OTA mirror (v9.4.9)!
            val fallbackFromAssetless = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/assetless",
                isPublicEdition = true,
                preferredAbi = "arm64-v8a",
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
                legacyOtaJsonUrl = "$base/working-ota.json",
            )
            assertTrue("Must fall back cleanly to working structured mirror", fallbackFromAssetless.ok && fallbackFromAssetless.isNewer)
            assertEquals("9.4.9", fallbackFromAssetless.latestVersion)
            assertEquals("https://cdn.example.com/v9.4.9/Sol-Next-v9.4.9-arm64.apk", fallbackFromAssetless.arm64DownloadUrl)

            // 2. x86_64-only device picks exact -x86_64.apk split when available!
            val x86Split = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/x86-split",
                isPublicEdition = true,
                preferredAbi = "x86_64",
                supportedAbis = listOf("x86_64"),
            )
            assertTrue(x86Split.ok && x86Split.isNewer)
            assertEquals("x86_64", x86Split.selectedAbi)
            assertTrue("Expected x86_64 split APK, got: ${x86Split.arm64DownloadUrl}", x86Split.arm64DownloadUrl.endsWith("-x86_64.apk"))

            // 3. x86_64-only device falls back to -universal.apk when no -x86_64.apk exists!
            val x86Universal = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/arm64-and-universal",
                isPublicEdition = true,
                preferredAbi = "x86_64",
                supportedAbis = listOf("x86_64"),
            )
            assertTrue(x86Universal.ok && x86Universal.isNewer)
            assertEquals("universal", x86Universal.selectedAbi)
            assertTrue("Expected universal APK, got: ${x86Universal.arm64DownloadUrl}", x86Universal.arm64DownloadUrl.endsWith("-universal.apk"))

            // 4. x86_64-only device NEVER picks an ARM64-only APK (GitHub or structured JSON)!
            val x86NoCompatible = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/arm64-only",
                isPublicEdition = true,
                preferredAbi = "x86_64",
                supportedAbis = listOf("x86_64"),
                legacyOtaJsonUrl = "$base/arm64-only-ota.json",
            )
            assertFalse("x86_64-only device must NEVER receive an ARM64-only update", x86NoCompatible.ok)
            assertEquals("", x86NoCompatible.arm64DownloadUrl)

            // 5. x86_64-only device skips ARM64-only GitHub release and recovers via structured mirror's universalUrl!
            val x86MirrorRecovery = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/arm64-only",
                isPublicEdition = true,
                preferredAbi = "x86_64",
                supportedAbis = listOf("x86_64"),
                legacyOtaJsonUrl = "$base/working-ota.json",
            )
            assertTrue("x86_64 device should recover via structured mirror universal APK", x86MirrorRecovery.ok && x86MirrorRecovery.isNewer)
            assertEquals("universal", x86MirrorRecovery.selectedAbi)
            assertEquals("https://cdn.example.com/v9.4.9/Sol-Next-v9.4.9-universal.apk", x86MirrorRecovery.arm64DownloadUrl)

            // 6. arm64-only device NEVER picks an x86_64-only APK!
            val armNoCompatible = SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.4.0",
                vpsMirrorPrefix = "",
                apiBaseUrl = base,
                repo = "test/x86-only-asset",
                isPublicEdition = true,
                preferredAbi = "arm64-v8a",
                supportedAbis = listOf("arm64-v8a"),
            )
            assertFalse("arm64-only device must NEVER receive an x86_64-only update", armNoCompatible.ok)
            assertEquals("", armNoCompatible.arm64DownloadUrl)
        } finally {
            server.shutdown()
        }
    }
}
