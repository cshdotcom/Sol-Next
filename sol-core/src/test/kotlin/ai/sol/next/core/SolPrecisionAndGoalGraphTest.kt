package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGoalGraphEngine
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.SolPrecisionGroundingEngine
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolOtaDownloader
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.rsi.RsiSkillCompiler
import ai.sol.next.core.ui.SolGenerativeUiSpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SolPrecisionAndGoalGraphTest {

    private fun sseToolCall(id: String, name: String, argsJson: String): String {
        val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"precision\",\"tool_calls\":[{\"index\":0,\"id\":\"$id\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":\"$escapedArgs\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
    }

    @Test
    fun safeTapPointAvoidsOccludingChildSwitchAndFloatingBadge() {
        val row = SolPrecisionGroundingEngine.IntBox(0, 400, 1000, 560)
        // Smaller clickable occluder sitting squarely over the geometric center of the row!
        val centerOverlay = SolPrecisionGroundingEngine.IntBox(430, 420, 570, 540)
        val safe = SolPrecisionGroundingEngine.computeSafeTapPoint(
            target = row,
            occluders = listOf(centerOverlay),
            screenW = 1000,
            screenH = 2000,
        )
        assertTrue("Expected solver to relocate away from center occluder", safe.avoidedOcclusion)
        assertFalse(
            "Safe tap (${safe.x},${safe.y}) must NOT land inside occluder",
            centerOverlay.contains(safe.x, safe.y),
        )
        assertTrue(
            "Safe tap (${safe.x},${safe.y}) must remain strictly inside target row",
            row.contains(safe.x, safe.y),
        )
        assertTrue("Expected positive clearance from occluder", safe.clearance > 20)
    }

    @Test
    fun magneticSnapFixesVlmJitterOnUiAndLeavesGamesUntouched() {
        val uiSnap = UiSnapshot(
            snapshotId = 10L,
            pkg = "com.android.settings",
            activity = "Settings",
            structuralHash = "h_ui",
            elements = listOf(
                UiElement(1, "btn", "搜索设置", bounds = UiBounds(80, 100, 920, 180), clickable = true),
                UiElement(2, "btn", "蓝牙", bounds = UiBounds(40, 300, 440, 380), clickable = true),
            ),
        )
        // VLM emitted (455, 340), slightly 15 norm units outside right edge of #2 "蓝牙"
        val snapped = SolPrecisionGroundingEngine.magneticSnapCoordinate(
            rawX = 455,
            rawY = 340,
            snapshot = uiSnap,
            reasonHint = "点击蓝牙",
        )
        assertTrue("Expected magnetic snap to catch near-miss", snapped.snapped)
        assertEquals(2, snapped.element?.id)
        assertTrue("Snapped x=${snapped.xNorm} must land inside #2", snapped.xNorm in 40..440)
        assertTrue("Snapped y=${snapped.yNorm} must land inside #2", snapped.yNorm in 300..380)

        // On games/canvas, raw coordinates must NEVER be modified!
        val gameSnap = uiSnap.copy(pkg = "com.tencent.jkchess")
        val rawGame = SolPrecisionGroundingEngine.magneticSnapCoordinate(455, 340, gameSnap, reasonHint = "蓝牙")
        assertFalse(rawGame.snapped)
        assertEquals(455, rawGame.xNorm)
        assertEquals(340, rawGame.yNorm)

        // Explicit VLM tap inside a large unmatched card wrapper must NOT be warped to the card's distant center!
        val cardSnap = UiSnapshot(
            snapshotId = 11L,
            pkg = "com.example.shop",
            activity = "Feed",
            structuralHash = "h_card",
            elements = listOf(
                UiElement(1, "btn", "商品卡片", bounds = UiBounds(50, 200, 500, 400), clickable = true), // area=90000
            ),
        )
        val cornerTap = SolPrecisionGroundingEngine.magneticSnapCoordinate(
            rawX = 460,
            rawY = 370,
            snapshot = cardSnap,
            reasonHint = "点击右下角收藏图标",
        )
        assertFalse("Unmatched large card must not hijack explicit corner tap", cornerTap.snapped)
        assertEquals(460, cornerTap.xNorm)
        assertEquals(370, cornerTap.yNorm)
    }

    @Test
    fun zeroTokenPopupReflexDetectsSafeAdsAndPermissionsAndStrictlyRefusesPaymentScreens() {
        val splashSnap = UiSnapshot(
            snapshotId = 1L,
            pkg = "com.taobao.taobao",
            activity = "SplashActivity",
            elements = listOf(
                UiElement(1, "text", "双十一大促广告", bounds = UiBounds(100, 200, 900, 800)),
                UiElement(2, "btn", "跳过广告 3s", bounds = UiBounds(780, 60, 950, 130), clickable = true),
            ),
        )
        val hit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(splashSnap)
        assertNotNull(hit)
        assertEquals(2, hit!!.element.id)

        val permSnap = UiSnapshot(
            snapshotId = 2L,
            pkg = "com.google.android.permissioncontroller",
            activity = "GrantPermissionsActivity",
            elements = listOf(
                UiElement(1, "text", "允许应用访问位置信息？", bounds = UiBounds(80, 400, 920, 500)),
                UiElement(2, "btn", "仅在使用中允许", bounds = UiBounds(100, 600, 900, 680), clickable = true),
            ),
        )
        val permHit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(permSnap)
        assertNotNull(permHit)
        assertEquals(2, permHit!!.element.id)

        // Payment / checkout screen MUST strictly veto auto-dismiss even if a "跳过" or "我知道了" appears!
        val paySnap = UiSnapshot(
            snapshotId = 3L,
            pkg = "com.eg.android.AlipayGphone",
            activity = "CashierActivity",
            elements = listOf(
                UiElement(1, "text", "收银台 确认支付 ¥199.00", bounds = UiBounds(80, 200, 920, 320)),
                UiElement(2, "btn", "我知道了", bounds = UiBounds(100, 700, 900, 780), clickable = true),
            ),
        )
        assertNull(SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(paySnap))
    }

    @Test
    fun goalGraphTracksMultiStepMilestonesAndEnforcesCriticGate() {
        val graph = SolGoalGraphEngine(
            rootGoal = "先打开设置查看电池电量，再把结果推到飞书",
            clauses = listOf("先打开设置查看电池电量", "把结果推到飞书"),
        )
        assertTrue(graph.isMultiMilestone())
        assertEquals(0, graph.completedCount())

        // Complete milestone #1
        val done1 = graph.observeProgress(
            toolName = "sys_action",
            toolArgs = "query:battery",
            toolOutput = "当前电池电量 88%",
            toolOk = true,
            currentPkg = "com.android.settings",
            screenText = "电池 88%",
            notesText = "",
        )
        assertEquals(1, done1.size)
        assertEquals(1, graph.completedCount())

        // Critic Gate MUST catch incomplete delivery milestone #2!
        val unverified = graph.findFirstUnverifiedMilestone(
            finalSummary = "电量 88%",
            finalEvidence = "电池页面显示 88%",
            notesText = "",
        )
        assertNotNull("Expected Critic Gate to catch unverified Feishu delivery milestone", unverified)
        assertEquals(2, unverified!!.index)

        // Complete milestone #2 via connector_plugin
        val done2 = graph.observeProgress(
            toolName = "connector_plugin",
            toolArgs = "飞书 · 电量简报",
            toolOutput = "✓ 已成功推送飞书卡片",
            toolOk = true,
            currentPkg = "com.android.settings",
            screenText = "",
            notesText = "",
        )
        assertEquals(1, done2.size)
        assertEquals(2, graph.completedCount())
        assertNull(graph.findFirstUnverifiedMilestone("已查电量 88% 并推送飞书", "✓ 已推送", ""))
    }

    @Test
    fun actionChainExecutesVerifiedStepsAndMicroAbortsOnPreconditionMismatch() = runBlocking {
        val server = MockWebServer()
        // Round 1: 3-step verified action chain; step 3 expects "绝不存在的弹窗" so it must micro-abort cleanly after step 2!
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall(
                    "tc_chain",
                    "ui_action_chain",
                    """{"reason":"搜索蓝牙并验证","steps":[{"op":"click","id":1},{"op":"type","text":"蓝牙","submit":true,"expect_text":"搜索框"},{"op":"click","text":"配对","expect_text":"绝不存在的页面文字"}]}""",
                ),
            ),
        )
        // Round 2: LLM receives micro-abort feedback + fresh diff and finishes cleanly
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_done", "task_finish", """{"status":"done","summary":"已完成搜索并安全熔断未匹配页面","evidence":"已搜索蓝牙"}"""),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_chain", ".json"))
            val clicked = mutableListOf<String>()
            val typed = mutableListOf<String>()
            var stage = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun readUiGraphSummary() = "pkg=com.android.settings"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    when (stage) {
                        0 -> UiSnapshot(
                            snapshotId = 1L,
                            pkg = "com.android.settings",
                            activity = "Home",
                            structuralHash = "h0",
                            elements = listOf(UiElement(1, "btn", "搜索入口", bounds = UiBounds(50, 50, 900, 120), clickable = true)),
                        )
                        1 -> UiSnapshot(
                            snapshotId = 2L,
                            pkg = "com.android.settings",
                            activity = "Search",
                            structuralHash = "h1",
                            elements = listOf(UiElement(1, "input", "搜索框", bounds = UiBounds(50, 50, 900, 120), clickable = true, editable = true)),
                        )
                        else -> UiSnapshot(
                            snapshotId = 3L,
                            pkg = "com.android.settings",
                            activity = "Results",
                            structuralHash = "h2",
                            elements = listOf(UiElement(1, "btn", "蓝牙结果", bounds = UiBounds(50, 200, 900, 280), clickable = true)),
                        )
                    }

                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    clicked += "id=$id,text=$text"
                    stage = 1
                    return GroundedActionResult(ok = true, summary = "✓ 点击成功")
                }

                override suspend fun groundedType(
                    id: Int?,
                    target: String?,
                    text: String,
                    clear: Boolean,
                    submit: Boolean,
                ): GroundedActionResult {
                    typed += text
                    stage = 2
                    return GroundedActionResult(ok = true, summary = "✓ 输入 $text")
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("在设置里搜一下蓝牙").toList()
            assertEquals("Only step 1 click should execute; step 3 MUST abort before clicking!", 1, clicked.size)
            assertEquals(listOf("蓝牙"), typed)
            val chainFinish = events.filterIsInstance<CognitiveEvent.ToolFinished>().first { it.name == "ui_action_chain" }
            assertTrue("Expected precondition micro-abort report", chainFinish.output.contains("前置熔断"))
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(completed.verified)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun newFrontierToolsScheduleMiniAppAndClipboardWorkEndToEnd() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_sched", "schedule_automation", """{"op":"create","title":"晨间简报","prompt":"查天气","hour":8,"minute":30}"""),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_mini", "generate_mini_app", """{"idea":"极简房贷计算器"}"""),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_clip", "device_clipboard_file", """{"op":"save_file","title":"总结","content":"# OK","filename":"summary.md"}"""),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_end", "task_finish", """{"status":"done","summary":"已全部完成定时任务、小应用生成与文件保存","evidence":"3项均成功"}"""),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_tools", ".json"))
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = false
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = ""
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ""
                override suspend fun openApp(query: String) = ""
                override suspend fun globalAction(action: String) = ""
            }
            var savedFile = ""
            val agent = SolGroundedAgent(
                mesh = mesh,
                rsi = rsi,
                rawOs = fakeOs,
                scheduleAutomationProvider = { op, title, _, hour, minute, _, _, _ ->
                    "✓ 已创建($op) $title @ $hour:$minute"
                },
                miniAppToolProvider = { idea, _ ->
                    "✓ 已生成小应用「$idea」" to SolGenerativeUiSpec(title = idea, badge = "小应用")
                },
                clipboardFileToolProvider = { op, _, _, filename ->
                    savedFile = "$op:$filename"
                    "✓ 已导出 $filename"
                },
            )
            val events = agent.execute("帮我建一个晨间定时任务，生成一个房贷小应用并保存文件").toList()
            assertEquals("save_file:summary.md", savedFile)
            assertTrue("Expected mini-app GenerativeUiCard event", events.any { it is CognitiveEvent.GenerativeUiCard })
            assertTrue(events.filterIsInstance<CognitiveEvent.Completed>().single().verified)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun hyperOtaV2RanksFastMirrorAboveSlowMirrorAndUsesZeroStragglerParallelStreams() = runBlocking {
        // Verify updated fast China accelerator CDN list omits dead proxies
        val urls = SolReleaseUpdater.buildDownloadMirrors(
            rawUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v9.1.0-public/Sol-Next-v9.1.0-arm64.apk",
            vpsMirrorPrefix = "https://webui.67-230-181-51.sslip.io/assets/sol-updates/",
        )
        assertTrue(urls.any { it.contains("cdn.gh-proxy.org") })
        assertFalse("Dead gh-proxy.com must be removed", urls.any { it.contains("://gh-proxy.com/") })
        assertFalse("Dead mirror.ghproxy.com must be removed", urls.any { it.contains("mirror.ghproxy.com") })

        val payload = ByteArray(256 * 1024) { (it * 31 + 7).toByte() }
        val fastHits = AtomicInteger(0)
        val slowHits = AtomicInteger(0)

        val fastServer = MockWebServer()
        val slowServer = MockWebServer()
        fun rangeDispatcher(counter: AtomicInteger, bodyDelayMs: Long): Dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                counter.incrementAndGet()
                val range = request.getHeader("Range") ?: "bytes=0-${payload.lastIndex}"
                val m = Regex("""bytes=(\d+)-(\d*)""").find(range)
                val start = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val end = (m?.groupValues?.get(2)?.toIntOrNull() ?: payload.lastIndex).coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setHeader("Content-Length", slice.size)
                    .setBodyDelay(bodyDelayMs, TimeUnit.MILLISECONDS)
                    .setBody(Buffer().write(slice))
            }
        }
        fastServer.dispatcher = rangeDispatcher(fastHits, bodyDelayMs = 0L)
        slowServer.dispatcher = rangeDispatcher(slowHits, bodyDelayMs = 600L)
        fastServer.start()
        slowServer.start()
        try {
            val outFile = File.createTempFile("sol_ota_v2_", ".apk.part")
            val res = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf(slowServer.url("/app.apk").toString(), fastServer.url("/app.apk").toString()),
                partFile = outFile,
                client = OkHttpClient(),
                minBytes = 1024L,
                maxStreams = 4,
                parallelThresholdBytes = 64 * 1024L,
                allowLocalhostForTest = true,
            )
            assertTrue("Expected Hyper-OTA v2 download success: ${res.error}", res.ok)
            assertEquals(payload.size.toLong(), res.totalBytes)
            assertEquals(payload.toList(), outFile.readBytes().toList())
            assertTrue("Fast mirror should serve parallel chunks (hits=${fastHits.get()})", fastHits.get() >= 4)
            assertTrue("Slow mirror must NOT receive straggler chunks (hits=${slowHits.get()})", slowHits.get() <= 1)
        } finally {
            fastServer.shutdown()
            slowServer.shutdown()
        }
    }
}
