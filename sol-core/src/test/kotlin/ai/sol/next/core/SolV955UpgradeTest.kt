/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core

import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolLongHorizonLedger
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.SolDeepLinkCatalog
import ai.sol.next.core.hyper.SolAppPlaybookAtlas
import ai.sol.next.core.hyper.SolLearnedAppPlaybookStore
import ai.sol.next.core.hyper.SolSwarmCoreEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SolV955UpgradeTest {

    @Test
    fun swarmMultiCoreParallelBatchAcceleratesAndPreservesExactOrder() = runBlocking {
        SolSwarmCoreEngine.resetTelemetryForTest()
        val inputs = listOf("task_1", "task_2", "task_3", "task_4")
        val outcome = SolSwarmCoreEngine.executeParallelBatch(
            inputs = inputs,
            idOf = { it },
            labelOf = { it },
            maxConcurrency = 4,
            onPreemptedResult = { "preempted" },
            onErrorResult = { _, e -> "err:${e.message}" },
            executor = { item ->
                delay(120L)
                "done:$item"
            },
        )
        assertEquals(listOf("done:task_1", "done:task_2", "done:task_3", "done:task_4"), outcome.items.map { it.result })
        assertTrue("Expected real parallel speedup (serial=${outcome.serialSumMs}ms, wall=${outcome.wallMs}ms)", outcome.serialSumMs > outcome.wallMs)
        assertTrue("Expected savedMs > 100ms, got ${outcome.savedMs}", outcome.savedMs >= 100L)
        assertTrue(SolSwarmCoreEngine.telemetry().totalWallTimeSavedMs >= outcome.savedMs)
    }

    @Test
    fun swarmFanOutFusesResultsIntoBlackboard() = runBlocking {
        val bb = SolSwarmCoreEngine.SwarmBlackboard()
        val tasks = listOf(
            SolSwarmCoreEngine.SwarmSubTask("t1", "compute", "预算求和", expr = "1200 + 350 * 4"),
            SolSwarmCoreEngine.SwarmSubTask("t2", "app_playbook", "淘宝攻略", target = "淘宝", query = "降噪耳机"),
            SolSwarmCoreEngine.SwarmSubTask("t3", "app_playbook", "京东攻略", target = "京东", query = "降噪耳机"),
        )
        val out = SolSwarmCoreEngine.executeSwarmFanOut(
            tasks = tasks,
            blackboard = bb,
            maxWorkers = 3,
            runner = { sub ->
                delay(40L)
                true to "result_for_${sub.label}"
            },
        )
        assertEquals(3, out.results.size)
        assertTrue(out.results.all { it.ok })
        assertEquals(3, bb.snapshot().size)
        assertTrue(out.formatReport().contains("Swarm 蜂群并行核"))
    }

    @Test
    fun longHorizonLedgerPreventsShallowProcurementFinishAndCheckpointsWithoutAmnesia() {
        val dir = Files.createTempDirectory("sol_ledger_v955").toFile()
        try {
            val ckpt = File(dir, "ledger.json")
            val ledger = SolLongHorizonLedger(
                rootGoal = "像公司采购员一样在淘宝京东1688全面比价采购办公人体工学椅，多看商家并和商家客服沟通确认开票和现货交期",
                checkpointFile = ckpt,
            )
            assertTrue(ledger.profile.isThoroughProfessionalTask)
            assertTrue(ledger.profile.requiresMultiCandidateBreadth)
            assertTrue(ledger.profile.requiresCounterpartCommunication)
            assertTrue(ledger.formatProfessionalDirectiveBlock().contains("绝不浅尝辄止"))

            // Checking only 2 items without detail checks or vendor communication MUST be intercepted!
            ledger.recordNote("工作台账", "- 商家A | ¥899\n- 商家B | ¥950")
            val blocked = ledger.evaluatePrematureShallowFinish("对比了商家A(899)和商家B(950)，推荐商家A。", forbidsSendingMessages = false)
            assertNotNull("Shallow 2-vendor finish without chat/details must be intercepted", blocked)
            assertTrue(blocked!!.contains("专业级完整度核验拦截"))

            // After thorough 5+ candidates, detail verification, and 3+ vendor inquiries, finish is approved!
            ledger.recordNote(
                "采购比价明细",
                """
                - 永艺官方旗舰店 | ¥899包邮 | 保修5年 | 客服确认现货次日发且开专票
                - 西昊京东自营 | ¥949包邮 | 保修3年 | 客服确认可开专票且7天无理由
                - 网易严选旗舰店 | ¥879包邮 | 保修3年 | 客服确认批量5把立减300元现货
                - 黑白调旗舰店 | ¥920包邮 | 保修5年 | 详情核查网布材质与差评率1.2%
                - 1688源头工厂店 | ¥680不含运费 | 质保2年 | 客服确认含税专票加6个点3天发货
                """.trimIndent(),
            )
            repeat(5) { i ->
                ledger.recordStep("ui_click", "查看商家#${i + 1}详情参数与售后评价", "com.taobao.taobao")
            }
            val approved = ledger.evaluatePrematureShallowFinish(
                """
                | 商家 | 到手价 | 保修售后 | 发货时效 | 发票资质 |
                | --- | --- | --- | --- | --- |
                | 永艺官方旗舰店 | ¥899包邮 | 保修5年 | 现货次日达 | 可开专票 |
                | 西昊京东自营 | ¥949包邮 | 保修3年 | 现货次日达 | 可开专票 |
                | 网易严选旗舰店 | ¥879包邮 | 保修3年 | 现货发货 | 可开专票 |
                | 黑白调旗舰店 | ¥920包邮 | 保修5年 | 48小时发 | 可开普票 |
                | 1688源头工厂 | ¥720含税 | 质保2年 | 3天交期 | 专票+6% |
                """.trimIndent(),
                forbidsSendingMessages = false,
            )
            assertNull("Thorough 5-vendor + detail + 3-chat ledger must be approved, got: $approved", approved)
            assertTrue("Checkpoint file must be persisted on disk", ckpt.isFile && ckpt.length() > 80L)
            assertTrue("Pinned ledger must never forget earlier recorded quotes", ledger.formatPinnedLedgerBlock().contains("永艺官方旗舰店"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gameSurfaceDetectionCoversNativeMiniProgramAndWebH5Games() {
        val nativeGame = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.tencent.tmgp.sgame",
            widthPx = 2400,
            heightPx = 1080,
            elements = emptyList(),
        )
        assertEquals(UiSnapshot.GameSurfaceKind.NATIVE_APP_GAME, nativeGame.gameSurfaceKind)
        assertTrue(nativeGame.isGameOrCanvas)

        // WeChat Mini-Program Game: host exposes top-right capsule ("更多"/"关闭"), canvas viewport is empty!
        val miniProgramGame = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            widthPx = 1080,
            heightPx = 2400,
            elements = listOf(
                UiElement(1, "icon_btn", "更多", bounds = UiBounds(790, 48, 880, 110), clickable = true),
                UiElement(2, "icon_btn", "关闭", bounds = UiBounds(890, 48, 975, 110), clickable = true),
            ),
        )
        assertEquals(UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME, miniProgramGame.gameSurfaceKind)
        assertTrue(miniProgramGame.isGameOrCanvas)

        // Web / H5 Game inside Chrome: browser address bar on top + sparse canvas viewport + game OCR cues!
        val webH5Game = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.android.chrome",
            activity = "ChromeTabbedActivity",
            widthPx = 1080,
            heightPx = 2400,
            ocrSummary = "开始游戏 Score: 1280 Level 4",
            elements = listOf(
                UiElement(1, "input", "h5game.example.com", bounds = UiBounds(120, 40, 800, 120), clickable = true),
                UiElement(2, "icon_btn", "更多", bounds = UiBounds(900, 40, 980, 120), clickable = true),
            ),
        )
        assertEquals(UiSnapshot.GameSurfaceKind.WEB_H5_GAME, webH5Game.gameSurfaceKind)
        assertTrue(webH5Game.isGameOrCanvas)
    }

    @Test
    fun appPlaybookAtlasCovers400PlusAppsAndResolvesDirectSearchDeepLinks() {
        assertTrue(
            "Expected 400+ parsed mainstream apps, got ${SolAppPlaybookAtlas.totalCoveredAppsCount}",
            SolAppPlaybookAtlas.totalCoveredAppsCount >= 400,
        )
        val deepLink = SolDeepLinkCatalog.resolve("酷安", "鸿蒙")
        assertNotNull("Expected atlas fallback deep-link for newly parsed app 酷安", deepLink)
        assertTrue(deepLink!!.uri.contains("coolmarket://"))

        val dir = Files.createTempDirectory("sol_learned_atlas").toFile()
        try {
            val file = File(dir, "learned.json")
            val store = SolLearnedAppPlaybookStore(file)
            store.recordSuccessTip(packageName = "com.sankuai.meituan", appName = "美团", tip = "先关神券弹窗再点顶栏搜索")
            store.recordPitfall(packageName = "com.sankuai.meituan", appName = "美团", pitfall = "避开空白容器盲点 → 改用OCR坐标")
            val reloaded = SolLearnedAppPlaybookStore(file)
            val prompt = reloaded.formatLearnedTipsFor("com.sankuai.meituan")
            assertTrue("Expected persisted winning tip: $prompt", prompt.contains("先关神券弹窗"))
            assertTrue("Expected persisted pitfall warning: $prompt", prompt.contains("避坑：避开空白容器盲点"))

            // Turn-0 skill book invoked from Sol Next Home (`ai.sol.next`) MUST still resolve Meituan's learned memory!
            val sb = ai.sol.next.core.hyper.SolSkillBookEngine(backingFile = File(dir, "custom_skills.json"))
            sb.learnedAppPlaybooks.recordSuccessTip("com.sankuai.meituan", "顶栏直搜附近咖啡", "美团")
            sb.learnedAppPlaybooks.recordPitfall("com.sankuai.meituan", "避开红包遮挡 → 先点右上角×", "美团")
            val turn0 = sb.formatMatchedPlaybookBlock(intent = "打开美团帮我找附近咖啡", currentPkg = "ai.sol.next")
            assertTrue("Expected Turn-0 target-app learned tip from Sol Home: $turn0", turn0.contains("顶栏直搜附近咖啡"))
            assertTrue("Expected Turn-0 target-app pitfall from Sol Home: $turn0", turn0.contains("避坑：避开红包遮挡"))

            // Coin-farming / reward routine skill activates automatically
            val coinSkills = sb.matchSkillsForIntent("去抖音极速版撸金币看广告签到")
            assertTrue("Expected reward_coin_routine skill activated", coinSkills.any { it.id == "reward_coin_routine" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anyModelArgCanonicalizerRepairsCommonHeterogeneousAliases() {
        val dummyOs = object : ai.sol.next.core.graph.OsDriverPort {
            override fun isConnected() = false
            override fun readUiGraphSummary() = ""
            override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
            override suspend fun openApp(query: String) = "ok"
            override suspend fun globalAction(action: String) = "ok"
        }
        val agent = SolGroundedAgent(
            mesh = ai.sol.next.core.net.SolMeshClient(routerBaseUrl = "", worldDirectUrl = "", worldPublicUrl = ""),
            rsi = ai.sol.next.core.rsi.RsiSkillCompiler(File.createTempFile("rsi_canon", ".json")),
            rawOs = dummyOs,
        )
        val rawClick = buildJsonObject {
            put("element_id", "#12")
            put("px", 512)
            put("py", 640)
        }
        val fixedClick = agent.canonicalizeToolArgs("ui_click", rawClick)
        assertEquals(12, fixedClick["id"]?.jsonPrimitive?.intOrNull)
        assertEquals(512, fixedClick["x"]?.jsonPrimitive?.intOrNull)
        assertEquals(640, fixedClick["y"]?.jsonPrimitive?.intOrNull)

        val rawType = buildJsonObject {
            put("query", "人体工学椅")
            put("enter", true)
        }
        val fixedType = agent.canonicalizeToolArgs("ui_type", rawType)
        assertEquals("人体工学椅", fixedType["text"]?.jsonPrimitive?.content)
        assertEquals("true", fixedType["submit"]?.jsonPrimitive?.content)
    }

    @Test
    fun zeroExtraTokenMultiModelShardingDistributesWorkInParallelWithExact1xCalls() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val tasks = listOf("sub_A", "sub_B", "sub_C", "sub_D")
        val sharded = SolSwarmCoreEngine.dispatchShardedAcrossModels(
            inputs = tasks,
            availableModels = listOf("deepseek-v4-flash", "qwen-turbo"),
            maxConcurrency = 4,
        ) { task, assignedModel ->
            calls.incrementAndGet()
            delay(100L)
            "$assignedModel->$task"
        }
        assertEquals("Zero extra token rule: total model calls MUST equal task count!", tasks.size, calls.get())
        assertEquals(tasks.size, sharded.totalModelCalls)
        assertEquals(listOf("deepseek-v4-flash", "qwen-turbo", "deepseek-v4-flash", "qwen-turbo"), sharded.items.map { it.assignedModel })
        assertTrue("Expected real parallel speedup (serial=${sharded.serialSumMs}ms, wall=${sharded.wallMs}ms)", sharded.serialSumMs > sharded.wallMs)
    }

    @Test
    fun telegramAndWhatsappConnectorsSupportDirectPushAndBlockSsrf() = runBlocking {
        val client = ai.sol.next.core.plugins.SolConnectorPluginClient()
        // 1. SSRF rejection for non-official hosts
        val badTg = client.sendTelegramMessage(
            botToken = "123:abc",
            chatId = "456",
            title = "Test",
            content = "Hi",
            apiBaseUrl = "https://evil.example.com",
        )
        assertFalse(badTg.ok)
        assertTrue(badTg.message.contains("api.telegram.org"))

        val badWa = client.sendWhatsappMessage(
            phoneNumberId = "10001",
            accessToken = "tok",
            recipientPhone = "8613800138000",
            title = "Test",
            content = "Hi",
            apiBaseUrl = "https://evil.example.com",
        )
        assertFalse(badWa.ok)
        assertTrue(badWa.message.contains("graph.facebook.com"))

        // 2. End-to-end local MockWebServer verification for Telegram & WhatsApp Cloud API
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("""{"ok":true,"result":{"message_id":42}}"""))
            val tgRes = client.sendTelegramMessage(
                botToken = "123:token",
                chatId = "999888",
                title = "Sol Next v9.5.5",
                content = "Love & Peace report",
                apiBaseUrl = base,
                allowLocalTestHost = true,
            )
            assertTrue("Telegram push failed: ${tgRes.message}", tgRes.ok)
            val tgReq = server.takeRequest()
            assertEquals("/bot123:token/sendMessage", tgReq.path)
            assertTrue(tgReq.body.readUtf8().contains("999888"))

            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("""{"messaging_product":"whatsapp","messages":[{"id":"wamid.1"}]}"""))
            val waRes = client.sendWhatsappMessage(
                phoneNumberId = "5551234",
                accessToken = "wa_token_xyz",
                recipientPhone = "+14155550199",
                title = "Sol Next v9.5.5",
                content = "Hello WhatsApp",
                apiBaseUrl = base,
                allowLocalTestHost = true,
            )
            assertTrue("WhatsApp push failed: ${waRes.message}", waRes.ok)
            val waReq = server.takeRequest()
            assertEquals("/v21.0/5551234/messages", waReq.path)
            assertEquals("Bearer wa_token_xyz", waReq.getHeader("Authorization"))
            assertTrue(waReq.body.readUtf8().contains("14155550199"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun modelTierRouterForcesLowestThinkingIntensityForTasks() {
        val taskDecision = ai.sol.next.core.hyper.SolModelTierRouter.selectForStep(
            primaryModelAlias = "deepseek-chat",
            baseEffort = "high",
            noChangeStreak = 2,
            forceLowestTaskThinking = true,
        )
        assertEquals("minimal", taskDecision.reasoningEffort)
    }

    @Test
    fun workbenchCliEngineProvidesIsolatedSandboxZeroLatencyBriefingAndMiniAppCreation() = runBlocking {
        val dir = Files.createTempDirectory("sol_workbench_v955").toFile()
        try {
            val engine = ai.sol.next.core.hyper.SolWorkbenchCliEngine(
                workspaceRoot = dir,
                meshProvider = { ai.sol.next.core.net.SolMeshClient(routerBaseUrl = "", worldDirectUrl = "", worldPublicUrl = "") },
            )
            // Verify zero-latency (< 50ms even cold, 0 network) task mode briefing
            val t0 = System.nanoTime()
            val brief = engine.buildZeroLatencyTaskBriefing("整理今天的工作计划并生成报告", "DeepSeek Flash", remoteBridgeOnline = false)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Task mode briefing must be sub-50ms local CPU, took ${elapsedMs}ms", elapsedMs < 50L)
            assertTrue(brief.contains("零延迟调度核"))
            assertFalse("Must keep indigenous Sol branding without third-party CLI names", brief.lowercase().contains("codex"))

            // Verify sandbox directories exist cleanly
            assertTrue(engine.sandboxEnv.projectsDir.isDirectory)
            assertTrue(engine.sandboxEnv.artifactsDir.isDirectory)
            assertTrue(engine.sandboxEnv.tmpDir.isDirectory)
            assertTrue(ai.sol.next.core.hyper.SolWorkbenchCliEngine.shouldEnableWorkbenchTools("帮我做一个番茄钟小应用"))
            assertFalse(ai.sol.next.core.hyper.SolWorkbenchCliEngine.shouldEnableWorkbenchTools("你好"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
