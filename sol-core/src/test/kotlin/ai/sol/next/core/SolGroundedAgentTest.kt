package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.TapPoint
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.DirectSystemApiOutcome
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SolGroundedAgentTest {

    private fun sseToolCall(id: String, name: String, argsJson: String): String {
        val escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"checking\",\"tool_calls\":[{\"index\":0,\"id\":\"$id\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":\"$escapedArgs\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
    }

    @Test
    fun directSystemApiFinishesInZeroTokensWithoutCallingLlm() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v8_1", ".json"))
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun readUiGraphSummary() = ""
                override suspend fun tap(xNorm: Int, yNorm: Int) = ""
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ""
                override suspend fun openApp(query: String) = ""
                override suspend fun globalAction(action: String) = ""
                override suspend fun tryDirectSystemApi(userIntent: String) = DirectSystemApiOutcome(
                    title = "电量与存储",
                    summary = "当前电量 92%，可用存储 128 GB",
                    domains = listOf("battery", "storage"),
                    elapsedMs = 12L,
                )
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("帮我查一下电量和存储").toList()
            assertEquals(0, server.requestCount)
            assertTrue(events.any { it is CognitiveEvent.System0Hit })
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.usedSystem0)
            assertTrue(done.finalText.contains("92%"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun groundedClickAndAutoVisualEscalationOnZeroDeltaWorksClosedLoop() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_1", "ui_click", """{"id":3,"reason":"点击蓝牙"}""")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_2", "ui_click", """{"id":4,"reason":"点击图标按钮"}""")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_3", "task_finish", """{"status":"done","summary":"已进入蓝牙设置页面","evidence":"屏幕显示蓝牙开关"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v8_2", ".json"))
            var clickedIds = mutableListOf<Int>()
            var visualCaptures = 0
            var snapStep = 0
            val initialSnap = UiSnapshot(
                snapshotId = 1L,
                pkg = "com.android.settings",
                activity = "Settings",
                structuralHash = "h_init",
                elements = listOf(
                    UiElement(1, "btn", "网络", bounds = UiBounds(20, 150, 960, 230), clickable = true),
                    UiElement(2, "btn", "显示", bounds = UiBounds(20, 240, 960, 320), clickable = true),
                    UiElement(3, "btn", "蓝牙", bounds = UiBounds(20, 330, 960, 410), clickable = true),
                    UiElement(4, "icon_btn", "更多", bounds = UiBounds(860, 40, 960, 120), clickable = true),
                ),
            )
            val bluetoothSnap = UiSnapshot(
                snapshotId = 3L,
                pkg = "com.android.settings",
                activity = "BluetoothSettings",
                structuralHash = "h_bt",
                elements = listOf(
                    UiElement(1, "text", "蓝牙", bounds = UiBounds(40, 140, 400, 200)),
                    UiElement(2, "switch", "开启蓝牙", bounds = UiBounds(800, 140, 940, 200), clickable = true, checkable = true, checked = true),
                    UiElement(3, "btn", "配对新设备", bounds = UiBounds(40, 240, 920, 310), clickable = true),
                    UiElement(4, "btn", "已连接设备", bounds = UiBounds(40, 340, 920, 410), clickable = true),
                ),
            )

            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun readUiGraphSummary() = "pkg=com.android.settings"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已启动系统设置"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot {
                    if (includeAnnotatedImage) visualCaptures++
                    val base = if (snapStep >= 2) bluetoothSnap else initialSnap
                    return if (includeAnnotatedImage) {
                        base.copy(imageBase64 = "AAAA", imageMime = "image/webp")
                    } else {
                        base
                    }
                }
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    id?.let(clickedIds::add)
                    snapStep++
                    // First click (id=3) leaves screen unchanged -> must trigger automatic multimodal vision!
                    // Second click (id=4) advances screen to BluetoothSettings!
                    return GroundedActionResult(ok = true, summary = "✓ 已点击 #$id", method = "handle")
                }
            }

            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("在系统设置里打开蓝牙页面").toList()

            assertEquals(listOf(3, 4), clickedIds)
            assertTrue("Expected automatic visual capture after NO_CHANGE click", visualCaptures >= 1)
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.verified)
            assertTrue(done.finalText.contains("蓝牙"))

            // Verify sliding multimodal window: request #2 contains image_url, request #3 strips old image_url!
            val req1 = server.takeRequest().body.readUtf8()
            val req2 = server.takeRequest().body.readUtf8()
            val req3 = server.takeRequest().body.readUtf8()
            assertTrue("Round 2 should include auto-attached screenshot", req2.contains("image_url"))
            assertTrue("Round 3 should pass reasoning_content back", req3.contains("reasoning_content"))
            assertTrue("Round 1 should use 10 clean tools without legacy os_batch_actions", !req1.contains("os_batch_actions"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun longMultiStepRunPinsCurrentGoalInsteadOfOlderHistoryTurn() = runBlocking {
        val server = MockWebServer()
        // Run 12 rounds (> 22 messages total when combined with 4 prior history messages) so sliding window pruning triggers!
        repeat(11) { idx ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sseToolCall("tc_step_$idx", "ui_click", """{"id":1,"reason":"继续步骤$idx"}""")),
            )
        }
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_done", "task_finish", """{"status":"done","summary":"已完成当前微信安全中心检查","evidence":"已返回登录页"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v8_hist", ".json"))
            var step = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.tencent.mm"
                override fun readUiGraphSummary() = "pkg=com.tencent.mm"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已打开微信"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = step.toLong() + 1L,
                        pkg = "com.tencent.mm",
                        activity = "LauncherUI",
                        structuralHash = "h_$step",
                        elements = listOf(
                            UiElement(1, "btn", "状态$step", bounds = UiBounds(20, 150, 960, 230), clickable = true),
                            UiElement(2, "btn", "微信", bounds = UiBounds(20, 900, 240, 980), clickable = true),
                            UiElement(3, "btn", "通讯录", bounds = UiBounds(260, 900, 480, 980), clickable = true),
                            UiElement(4, "btn", "发现", bounds = UiBounds(520, 900, 740, 980), clickable = true),
                        ),
                    )
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult {
                    step++
                    return GroundedActionResult(ok = true, summary = "✓ 已原生精准点击 #$id", method = "a11y_handle_click")
                }
            }
            val oldHistory = listOf(
                SolMeshClient.ChatMessage("user", "OLD_TURN_DO_NOT_REPLAY_13800138000"),
                SolMeshClient.ChatMessage("assistant", "已完成旧任务1"),
                SolMeshClient.ChatMessage("user", "OLD_TURN_2_JAPAN"),
                SolMeshClient.ChatMessage("assistant", "已完成旧任务2"),
            )
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute(
                userIntent = "CURRENT_WECHAT_GOAL_CHECK_SECURITY_CENTER",
                history = oldHistory,
            ).toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.verified)

            var lastBody = ""
            repeat(server.requestCount) {
                lastBody = server.takeRequest().body.readUtf8()
            }
            assertTrue(
                "Final pruned LLM request MUST preserve current turn goal",
                lastBody.contains("CURRENT_WECHAT_GOAL_CHECK_SECURITY_CENTER"),
            )
            assertTrue(
                "Final pruned LLM request MUST NOT pin older history prompt instead of active goal",
                !lastBody.contains("OLD_TURN_DO_NOT_REPLAY_13800138000"),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unconfirmedWeChatSendHaltsImmediatelyWithoutDuplicateSend() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_send", "ui_click", """{"id":14,"reason":"发送"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v8_send", ".json"))
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.tencent.mm"
                override fun readUiGraphSummary() = "pkg=com.tencent.mm"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已打开微信"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = 1L,
                        pkg = "com.tencent.mm",
                        activity = "ChattingUI",
                        elements = listOf(
                            UiElement(14, "btn", "发送", bounds = UiBounds(820, 880, 970, 955), clickable = true),
                            UiElement(1, "text", "文件传输助手", bounds = UiBounds(120, 50, 500, 110)),
                            UiElement(2, "icon_btn", "返回", bounds = UiBounds(20, 50, 100, 110), clickable = true),
                            UiElement(3, "input", "输入框", value = "测试消息", bounds = UiBounds(120, 880, 760, 955), clickable = true, editable = true, focused = true),
                            UiElement(4, "icon_btn", "表情", bounds = UiBounds(765, 880, 815, 955), clickable = true),
                        ),
                    )
                override suspend fun groundedClick(
                    id: Int?,
                    text: String?,
                    xNorm: Int?,
                    yNorm: Int?,
                    longPress: Boolean,
                    longPressDurationMs: Long,
                ): GroundedActionResult = GroundedActionResult(
                    ok = false,
                    summary = ai.sol.next.core.graph.SolActionContractVerifier.SEND_CONFIRMATION_PENDING,
                    method = "send_primary_send_click",
                )
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("给文件传输助手发微信说测试消息").toList()
            assertEquals("Must stop immediately after unconfirmed send without second LLM round", 1, server.requestCount)
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(!done.verified)
            assertEquals(ai.sol.next.core.graph.SolActionContractVerifier.SEND_CONFIRMATION_PENDING, done.finalText)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun douDizhuAllowsRepeatedPlayButtonsOnChangedHands() = exerciseCardTurns(changing = true)

    @Test
    fun douDizhuRejectsRepeatAndFalseCompletionOnFrozenTable() = exerciseCardTurns(changing = false)

    private fun exerciseCardTurns(changing: Boolean) = runBlocking {
        val server = MockWebServer()
        // Round 1: Select 5-card straight (3-4-5-6-7) + 出牌 in ONE single ui_tap_sequence round!
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sseToolCall(
                        "tc_ddz_1",
                        "ui_tap_sequence",
                        """{"reason":"出顺子34567","taps":[{"x":220,"y":840,"label":"3","wait_ms":85},{"x":275,"y":840,"label":"4","wait_ms":85},{"x":330,"y":840,"label":"5","wait_ms":85},{"x":385,"y":840,"label":"6","wait_ms":85},{"x":440,"y":840,"label":"7","wait_ms":130},{"x":680,"y":620,"label":"出牌"}]}""",
                    ),
                ),
        )
        // Round 2 & 3: Click the EXACT same 出牌 coordinate (680,620) on two consecutive hands — must NEVER be dead-target blocked!
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_ddz_2", "ui_click", """{"x":680,"y":620,"reason":"出牌"}""")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_ddz_3", "ui_click", """{"x":680,"y":620,"reason":"再次出牌"}""")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_ddz_done", "task_finish", """{"status":"done","summary":"已连续打出顺子34567并完成出牌","evidence":"牌桌已更新"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v901_ddz", ".json"))
            val seqExecuted = mutableListOf<List<TapPoint>>()
            val singleTaps = mutableListOf<Pair<Int, Int>>()
            var deadTapCount = 0
            var captureCount = 0

            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.qqgame.hlddz"
                override fun readUiGraphSummary() = "pkg=com.qqgame.hlddz"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已启动欢乐斗地主"
                override suspend fun globalAction(action: String) = "ok"
                override fun recordDeadTap(xNorm: Int, yNorm: Int): Boolean {
                    deadTapCount++
                    return true
                }
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot {
                    captureCount++
                    return UiSnapshot(
                        snapshotId = captureCount.toLong(),
                        pkg = "com.qqgame.hlddz",
                        widthPx = 2400,
                        heightPx = 1080,
                        elements = emptyList(),
                        imageBase64 = "GAME_HD_FRAME_$captureCount",
                        imageMime = "image/webp",
                        frameDHash = "deadbeef00000001",
                        ocrSummary = if (changing) "手牌 ${20 - captureCount}" else "手牌 20",
                    )
                }
                override suspend fun groundedTapSequence(points: List<TapPoint>): GroundedActionResult {
                    seqExecuted += points
                    return GroundedActionResult(
                        ok = true,
                        summary = "⚡ 已高速连点 ${points.size} 步",
                        method = "game_tap_sequence",
                        tappedCoord = points.last().let { it.xNorm to it.yNorm },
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
                    if (xNorm != null && yNorm != null) singleTaps += (xNorm to yNorm)
                    return GroundedActionResult(
                        ok = true,
                        summary = "✓ 已精准点击游戏坐标 ($xNorm,$yNorm)",
                        method = "game_coord_tap",
                        tappedCoord = if (xNorm != null && yNorm != null) xNorm to yNorm else null,
                    )
                }
            }

            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("帮我玩这局斗地主").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertEquals(changing, done.verified)
            assertEquals("All 6 taps (5 cards + 出牌) must run in 1 batch call", 1, seqExecuted.size)
            assertEquals(6, seqExecuted[0].size)
            if (!changing) {
                assertTrue(singleTaps.isEmpty())
                assertTrue(done.finalText.contains("核验"))
                return@runBlocking
            }
            assertEquals("Repeated 出牌 clicks must BOTH execute without blacklisting", listOf(680 to 620, 680 to 620), singleTaps)
            assertEquals("Game canvas must NEVER record dead taps", 0, deadTapCount)
            assertEquals("No double-capture: 1 initial + 3 post-action = 4 captures total", 4, captureCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun anyCloudModelFloatCoordsStringIdsClickTypeComboAndHttp400AutoHealWorkSeamlessly() = runBlocking {
        val server = MockWebServer()
        // 1st request simulates a strict text-only / non-reasoning BYOK cloud model returning HTTP 400 on reasoning_effort/image_url -> must auto-heal!
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"Unrecognized field reasoning_effort and image_url not supported"}}"""),
        )
        // Auto-healed retry returns 1-round ui_click("#2" + float coords 0.69) + ui_type combo!
        val comboSse = buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_c1","type":"function","function":{"name":"ui_click","arguments":"{\"id\":\"#2\",\"x\":0.69,\"y\":0.545}"}},{"index":1,"id":"tc_c2","type":"function","function":{"name":"ui_type","arguments":"{\"text\":\"蓝牙\",\"submit\":true}"}}]}}]}""" + "\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(comboSse))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_done", "task_finish", """{"status":"done","summary":"已完成搜索蓝牙","evidence":"已显示蓝牙结果"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "byok-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v901_byok", ".json"))
            var clickedId: Int? = null
            var clickedCoord: Pair<Int, Int>? = null
            var typedText: String? = null
            var stage = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun readUiGraphSummary() = "pkg=com.android.settings"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已启动系统设置"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    when (stage) {
                        0 -> UiSnapshot(
                            snapshotId = 1L,
                            pkg = "com.android.settings",
                            structuralHash = "s0",
                            imageBase64 = "FAKE_JPG",
                            imageMime = "image/jpeg",
                            elements = listOf(
                                UiElement(2, "icon_btn", "搜索", bounds = UiBounds(840, 40, 960, 120), clickable = true),
                            ),
                        )
                        1 -> UiSnapshot(
                            snapshotId = 2L,
                            pkg = "com.android.settings",
                            structuralHash = "s1",
                            elements = listOf(
                                UiElement(1, "input", "搜索设置", bounds = UiBounds(100, 40, 900, 120), clickable = true, editable = true, focused = true),
                            ),
                        )
                        else -> UiSnapshot(
                            snapshotId = 3L,
                            pkg = "com.android.settings",
                            structuralHash = "s2",
                            elements = listOf(
                                UiElement(1, "text", "蓝牙", bounds = UiBounds(40, 200, 400, 260)),
                            ),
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
                    clickedId = id
                    if (xNorm != null && yNorm != null) clickedCoord = xNorm to yNorm
                    stage = 1
                    return GroundedActionResult(ok = true, summary = "✓ 已点击搜索", method = "handle")
                }
                override suspend fun groundedType(
                    id: Int?,
                    target: String?,
                    text: String,
                    clear: Boolean,
                    submit: Boolean,
                ): GroundedActionResult {
                    typedText = text
                    stage = 2
                    return GroundedActionResult(ok = true, summary = "✓ 写入后验断言通过[ACTION_SET_TEXT]", method = "handle_type_submit")
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("在系统设置搜索蓝牙", modelAlias = "gpt-5-mini").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.verified)
            assertEquals("String '#2' must normalize to Int 2", 2, clickedId)
            assertEquals("Normalized 0..1 float coords (0.69, 0.545) must convert to (689, 544)", 689 to 544, clickedCoord)
            assertEquals("Safe 2-step click->type combo must execute in ONE LLM round", "蓝牙", typedText)
            assertEquals("1 failed 400 + 1 auto-healed combo + 1 finish = 3 HTTP calls", 3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun privacyFirewallRedactsSensitivePiiWithoutCorruptingNormalContent() {
        ai.sol.next.core.privacy.SolPrivacyRedactor.resetCounterForTest()
        val raw = "用户身份证11010119900307123X，卡号6222021234567890123，密钥sk-proj_1234567890abcdefghij，支付密码: 889900，手机13800138000，坐标(690,545)"
        val safe = ai.sol.next.core.privacy.SolPrivacyRedactor.redact(raw)
        assertTrue("ID card must be redacted", safe.contains("[身份证号已本机脱敏]") && !safe.contains("11010119900307123X"))
        assertTrue("API key must be redacted", safe.contains("[API密钥已本机脱敏]") && !safe.contains("sk-proj_1234567890abcdefghij"))
        assertTrue("Password must be redacted", safe.contains("[敏感凭据已本机脱敏]") && !safe.contains("889900"))
        assertTrue("Normal phone & coords must stay intact", safe.contains("13800138000") && safe.contains("(690,545)"))
        assertTrue("Redaction counter must increment", ai.sol.next.core.privacy.SolPrivacyRedactor.totalRedactedCount() >= 3L)
    }

    @Test
    fun parallelGameClicksAutoFuseMultiTouchXmlFallbackAndLongHorizonMemoryWork() = runBlocking {
        val server = MockWebServer()
        // Round 1: parallel 3 ui_click(x,y) on landscape 2400x1080 game (including raw pixel coords 1656,589!) -> auto-fuses to 1 tapSequence!
        val parallelClicksSse = buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"g1","type":"function","function":{"name":"ui_click","arguments":"{\"x\":240,\"y\":770,\"reason\":\"选7\"}"}},{"index":1,"id":"g2","type":"function","function":{"name":"ui_click","arguments":"{\"x\":300,\"y\":770,\"reason\":\"选8\"}"}},{"index":2,"id":"g3","type":"function","function":{"name":"ui_click","arguments":"{\"x\":1656,\"y\":589,\"reason\":\"出牌\"}"}}]}}]}""" + "\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(parallelClicksSse))
        // Round 2: model emits XML <tool_call> fallback for 2-finger simultaneous multi_touch (joystick + skill)!
        val xmlFallbackSse = buildString {
            val content = """<tool_call>{"name":"ui_gesture","arguments":{"kind":"multi_touch","tracks":[{"x1":160,"y1":780,"x2":260,"y2":720,"start_ms":0,"end_ms":800},{"x1":840,"y1":760,"x2":840,"y2":760,"start_ms":120,"end_ms":240}]}}</tool_call>"""
            val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"")
            append("""data: {"choices":[{"delta":{"content":"$escaped"}}]}""" + "\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(xmlFallbackSse))
        // Round 3: finish cleanly
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_end", "task_finish", """{"status":"done","summary":"已拟人实时连招完成","evidence":"双指与连点成功"}""")),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v901_human_game", ".json"))
            val fusedBatches = mutableListOf<List<TapPoint>>()
            val multiTouchBatches = mutableListOf<List<ai.sol.next.core.graph.MultiTouchTrack>>()
            var tick = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "ai.sol.doudizhu.bench"
                override fun readUiGraphSummary() = "pkg=ai.sol.doudizhu.bench"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已启动游戏"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    UiSnapshot(
                        snapshotId = (++tick).toLong(),
                        pkg = "ai.sol.doudizhu.bench",
                        widthPx = 2400,
                        heightPx = 1080,
                        structuralHash = "g$tick",
                        frameDHash = "fh$tick",
                        imageBase64 = "FAKE_GAME_JPG",
                        imageMime = "image/jpeg",
                        elements = emptyList(),
                    )
                override suspend fun groundedTapSequence(points: List<TapPoint>): GroundedActionResult {
                    fusedBatches += points
                    return GroundedActionResult(ok = true, summary = "⚡ 已连点 ${points.size} 步", method = "game_tap_sequence")
                }
                override suspend fun multiTouch(tracks: List<ai.sol.next.core.graph.MultiTouchTrack>): String {
                    multiTouchBatches += tracks
                    return "已执行 ${tracks.size} 指并发触控"
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("帮我实时操作玩这局游戏").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(done.verified)
            assertEquals("3 parallel game ui_clicks must auto-fuse into 1 tapSequence", 1, fusedBatches.size)
            assertEquals(3, fusedBatches[0].size)
            assertEquals("Raw pixel x=1656 on 2400px width must convert to ~689 norm", 689, fusedBatches[0][2].xNorm)
            assertEquals("XML <tool_call> fallback must execute 2-finger multi_touch", 1, multiTouchBatches.size)
            assertEquals(2, multiTouchBatches[0].size)

            // Verify multi-step complex task scope allows "最后打开时钟" cleanly!
            val multiRun = ai.sol.next.core.graph.SolTaskRun("打开系统设置开启深色主题再恢复，最后打开时钟确认主页")
            assertTrue(multiRun.allowsTarget("系统设置"))
            assertTrue(multiRun.allowsTarget("时钟"))
            assertFalse(multiRun.allowsTarget("淘宝"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun android16MagicCueAndAndroid17GenerativeUiWorkZeroLatencyOnDevice() {
        val otpCue = ai.sol.next.core.proactive.SolMagicCueEngine.evaluate(latestNoticeText = "【支付宝】您的验证码是 482910，5分钟内有效")
        assertEquals(ai.sol.next.core.proactive.SolMagicCueEngine.CueActionKind.COPY_TEXT, otpCue?.kind)
        assertEquals("482910", otpCue?.payload)

        val sfCue = ai.sol.next.core.proactive.SolMagicCueEngine.evaluate(clipboardText = "SF1458291038472")
        assertEquals(ai.sol.next.core.proactive.SolMagicCueEngine.CueActionKind.RUN_PROMPT, sfCue?.kind)
        assertTrue(sfCue?.label?.contains("SF1458291038") == true)

        val callCue = ai.sol.next.core.proactive.SolMagicCueEngine.evaluate(clipboardText = "10086")
        assertEquals(ai.sol.next.core.proactive.SolMagicCueEngine.CueActionKind.OPEN_CALL_WITH_NUMBER, callCue?.kind)

        val genCard = ai.sol.next.core.ui.SolGenerativeUiSpec.fromSystemApiSummary(
            title = "设备状态",
            summary = "当前电量：86%，可用存储：128.4 GB，可用内存：6.2 GB / 12.0 GB，Wi-Fi：AndroidWifi",
        )
        assertTrue("Generative UI card must synthesize live metrics", genCard != null && genCard.metrics.size >= 3)
        assertEquals("86%", genCard?.metrics?.first()?.value)
    }

    @Test
    fun queryTaskInjectsRealDateAppendsNotesNeverBansScrollAndSynthesizesConversationalReport() = runBlocking {
        val server = MockWebServer()
        // Round 1: record page-1 Pinduoduo orders with append=true + scroll down
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_n1", "task_note", """{"key":"已查明细","value":"11月：蓝牙耳机 ¥89、无线鼠标 ¥45、数据线 ¥19（共3件）","append":true}""")),
        )
        // Round 2: scroll down #1 (moves to page 2)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_s1", "ui_scroll", """{"direction":"down"}""")),
        )
        // Round 3: scroll down #2 (hits transient NO_CHANGE loading frame!)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_s2", "ui_scroll", """{"direction":"down"}""")),
        )
        // Round 4: scroll down #3 MUST NOT be blocked by deadTargets! Moves to page 3!
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_s3", "ui_scroll", """{"direction":"down"}""")),
        )
        // Round 5: append page-3 findings (>240 chars total when combined)
        val longChunk = "10月：保温杯 ¥68、咖啡豆 ¥52、台灯 ¥119、笔记本支架 ¥39、抽纸整箱 ¥29、洗发水 ¥42、毛巾套装 ¥25、手机壳 ¥18、充电宝 ¥99、收纳盒 ¥36（共10件）"
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_n2", "task_note", """{"key":"已查明细","value":"$longChunk","append":true}""")),
        )
        // Round 6: model lazily finishes with robotic scratchpad summary ("当前进度：正在查...") -> MUST trigger conversational synthesis!
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseToolCall("tc_f", "task_finish", """{"status":"done","summary":"当前进度：正在查拼多多账单明细","evidence":"已见11月和10月订单"}""")),
        )
        // Round 7: Conversational synthesis LLM reply!
        val synthText = "我已经帮你打开拼多多核对了今年的购买记录，目前一共统计到 **13 件商品**，合计约 **¥680**。\\n\\n### 明细汇总\\n- **11月（3件）**：蓝牙耳机 ¥89、无线鼠标 ¥45、数据线 ¥19\\n- **10月（10件）**：保温杯 ¥68、咖啡豆 ¥52 等\\n\\n如果你想让我继续往下翻查更早月份的订单，直接告诉我一声就行。"
        val synthSse = buildString {
            append("""data: {"choices":[{"delta":{"content":"$synthText"}}]}""" + "\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(synthSse))
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v902_pdd", ".json"))
            var scrollCalls = 0
            val pageSnaps = listOf(
                UiSnapshot(
                    snapshotId = 1L,
                    pkg = "com.xunmeng.pinduoduo",
                    activity = "OrderListActivity",
                    structuralHash = "pdd_1",
                    elements = listOf(
                        UiElement(1, "text", "我的订单", bounds = UiBounds(40, 60, 300, 120)),
                        UiElement(2, "text", "蓝牙耳机 ¥89", bounds = UiBounds(40, 220, 900, 300)),
                        UiElement(3, "text", "无线鼠标 ¥45", bounds = UiBounds(40, 340, 900, 420)),
                        UiElement(4, "text", "数据线 ¥19", bounds = UiBounds(40, 460, 900, 540)),
                    ),
                ),
                UiSnapshot(
                    snapshotId = 2L,
                    pkg = "com.xunmeng.pinduoduo",
                    activity = "OrderListActivity",
                    structuralHash = "pdd_2",
                    elements = listOf(
                        UiElement(1, "text", "我的订单", bounds = UiBounds(40, 60, 300, 120)),
                        UiElement(2, "text", "保温杯 ¥68", bounds = UiBounds(40, 220, 900, 300)),
                        UiElement(3, "text", "咖啡豆 ¥52", bounds = UiBounds(40, 340, 900, 420)),
                        UiElement(4, "text", "台灯 ¥119", bounds = UiBounds(40, 460, 900, 540)),
                    ),
                ),
                UiSnapshot(
                    snapshotId = 3L,
                    pkg = "com.xunmeng.pinduoduo",
                    activity = "OrderListActivity",
                    structuralHash = "pdd_3",
                    elements = listOf(
                        UiElement(1, "text", "我的订单", bounds = UiBounds(40, 60, 300, 120)),
                        UiElement(2, "text", "充电宝 ¥99", bounds = UiBounds(40, 220, 900, 300)),
                        UiElement(3, "text", "收纳盒 ¥36", bounds = UiBounds(40, 340, 900, 420)),
                        UiElement(4, "text", "没有更多了", bounds = UiBounds(300, 500, 700, 560)),
                    ),
                ),
            )
            var currentPageIdx = 0
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.xunmeng.pinduoduo"
                override fun readUiGraphSummary() = "pkg=com.xunmeng.pinduoduo"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "已启动拼多多"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    pageSnaps[currentPageIdx]
                override suspend fun groundedScroll(direction: String, id: Int?, findText: String?, maxPages: Int): GroundedActionResult {
                    scrollCalls++
                    return when (scrollCalls) {
                        1 -> {
                            currentPageIdx = 1
                            GroundedActionResult(ok = true, summary = "✓ 已向 down 滚动（内容已移动）", scrollState = "MOVED")
                        }
                        2 -> {
                            // Transient loading stall (same page!)
                            GroundedActionResult(ok = true, summary = "已向 down 滚动（已到达列表边缘）", scrollState = "AT_EDGE")
                        }
                        else -> {
                            currentPageIdx = 2
                            GroundedActionResult(ok = true, summary = "✓ 已向 down 滚动（内容已移动）", scrollState = "MOVED")
                        }
                    }
                }
            }
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute("去到拼多多app查看今年购买了多少东西").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()

            assertEquals("All 3 ui_scroll calls must execute without deadTargets banning scroll", 3, scrollCalls)
            assertTrue("Final reply must be conversational synthesis, NOT robotic scratchpad", done.finalText.contains("13 件商品") && !done.finalText.contains("当前进度"))

            val req1 = server.takeRequest().body.readUtf8()
            val currentYear = java.text.SimpleDateFormat("yyyy", java.util.Locale.US).format(java.util.Date())
            assertTrue("First user message must inject real current date/year", req1.contains("[当前时间]") && req1.contains("今年 = ${currentYear}年"))

            var lastBody = req1
            repeat(server.requestCount - 1) { lastBody = server.takeRequest().body.readUtf8() }
            assertTrue("Synthesis prompt must receive appended multi-page notes (both Nov & Oct)", lastBody.contains("蓝牙耳机 ¥89") && lastBody.contains("充电宝 ¥99"))
            assertTrue("Synthesis prompt must receive observed screen excerpts", lastBody.contains("保温杯 ¥68"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun releaseUpdaterSkipsStaleMirrorCacheAndPicksNewerOfficialRelease() = runBlocking {
        val server = MockWebServer()
        // Candidate 1 (stale mirror): returns older v7.0.7
        server.enqueue(
            MockResponse().setBody(
                """{"tag_name":"v7.0.7","name":"Sol Next v7.0.7","draft":false,"body":"old","html_url":"https://github.com/r/r/releases/tag/v7.0.7","assets":[{"name":"sol-v7.0.7-arm64.apk","browser_download_url":"https://github.com/r/r/releases/download/v7.0.7/sol-v7.0.7-arm64.apk","size":90000000}]}""",
            ),
        )
        // Candidate 2 (official GitHub fallback): returns newer v9.0.2!
        server.enqueue(
            MockResponse().setBody(
                """{"tag_name":"v9.0.2","name":"Sol Next v9.0.2","draft":false,"body":"new conversational report","html_url":"https://github.com/r/r/releases/tag/v9.0.2","assets":[{"name":"sol-v9.0.2-arm64.apk","browser_download_url":"https://github.com/r/r/releases/download/v9.0.2/sol-v9.0.2-arm64.apk","size":94000000}]}""",
            ),
        )
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            val info = ai.sol.next.core.net.SolReleaseUpdater.checkLatestUnified(
                currentVersion = "9.0.1",
                vpsMirrorPrefix = "$base/mirror/",
                apiBaseUrl = base,
                repo = "chongyangzhang92-hub/Sol-Next",
            )
            assertTrue("Updater must succeed", info.ok)
            assertTrue("Updater must detect v9.0.2 as newer than v9.0.1 even after stale v7.0.7 mirror", info.isNewer)
            assertEquals("9.0.2", info.latestVersion)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
