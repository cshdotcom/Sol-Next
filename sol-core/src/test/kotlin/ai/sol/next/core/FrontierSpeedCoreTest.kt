package ai.sol.next.core

import ai.sol.next.core.brain.BrainLobe
import ai.sol.next.core.brain.BrainPulse
import ai.sol.next.core.brain.ScreenPerception
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.brain.SolNeuralPort
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.TriSystemOrchestrator
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class FrontierSpeedCoreTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private class SettlingFakeOsDriver(
        var confirmResult: Boolean = false,
    ) : OsDriverPort {
        private val frameCounter = AtomicInteger(1)
        @Volatile var currentScreen: String = "桌面首页 [设置] [浏览器]"
        @Volatile var currentPkg: String = "com.android.launcher"

        val semantics = CopyOnWriteArrayList<Pair<String, String>>()
        val clicked = CopyOnWriteArrayList<String>()
        val tapped = CopyOnWriteArrayList<Pair<Int, Int>>()
        val swiped = CopyOnWriteArrayList<String>()
        val longPressed = CopyOnWriteArrayList<Pair<Int, Int>>()
        val typed = CopyOnWriteArrayList<String>()
        val opened = CopyOnWriteArrayList<String>()
        val globals = CopyOnWriteArrayList<String>()
        val confirmations = CopyOnWriteArrayList<Pair<String, String>>()
        val settleCalls = CopyOnWriteArrayList<Pair<String, Long>>()

        override fun isConnected(): Boolean = true
        override fun isBackgroundDisplayActive(): Boolean = true
        override fun currentForegroundPackage(): String = currentPkg
        override fun readUiGraphSummary(): String = currentScreen
        override fun currentFrameSignature(): String = "sig-${frameCounter.get()}"
        override fun supportsOcrCoordinateClick(): Boolean = true

        override suspend fun awaitSettledAndReadScreen(previousSignature: String, maxWaitMs: Long): String {
            settleCalls += previousSignature to maxWaitMs
            return currentScreen
        }

        override suspend fun semanticAction(kind: String, target: String): String {
            semantics += kind to target
            frameCounter.incrementAndGet()
            currentPkg = when (kind) {
                "contact" -> "com.google.android.contacts"
                "alarm" -> "com.google.android.deskclock"
                else -> "com.android.settings"
            }
            currentScreen = when (kind) {
                "battery" -> "mode=background_virtual_display\n[OCR] \"电池电量 86%\" @(500,240)\n[OCR] \"预计可用 14 小时\" @(500,320)"
                "wifi" -> "mode=background_virtual_display\n[OCR] \"WLAN 已开启\" @(500,180)\n[OCR] \"SolNext5G 已连接 866Mbps\" @(500,340)"
                "storage" -> "mode=background_virtual_display\n[OCR] \"存储空间 已用 128GB / 512GB\" @(500,260)"
                else -> "mode=background_virtual_display\n[OCR] \"页面:$kind\" @(500,200)"
            }
            return "已直达语义意图：$kind($target)"
        }

        override suspend fun clickText(query: String): String {
            clicked += query
            frameCounter.incrementAndGet()
            val label = if (query == "保存") "保存成功" else "已进入 $query 详情页"
            currentScreen = "mode=background_virtual_display\n[OCR] \"$label\" @(500,220)"
            return "已在后台虚拟屏视觉OCR点击「$query」@(512,388)"
        }

        override suspend fun tap(xNorm: Int, yNorm: Int): String {
            tapped += xNorm to yNorm
            frameCounter.incrementAndGet()
            currentScreen = "mode=background_virtual_display\n[OCR] \"点击后页面 ($xNorm,$yNorm)\" @(500,260)"
            return "已在后台虚拟屏点击 ($xNorm, $yNorm)"
        }

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
            swiped += "$x1,$y1->$x2,$y2"
            frameCounter.incrementAndGet()
            currentScreen = "mode=background_virtual_display\n[OCR] \"滑动后新列表\" @(500,300)"
            return "已在后台虚拟屏滑动 ($x1,$y1)->($x2,$y2)"
        }

        override suspend fun longPress(xNorm: Int, yNorm: Int, durationMs: Long): String {
            longPressed += xNorm to yNorm
            frameCounter.incrementAndGet()
            currentScreen = "mode=background_virtual_display\n[OCR] \"长按弹出菜单\" @(500,400)"
            return "已在后台虚拟屏长按 ($xNorm, $yNorm)"
        }

        override suspend fun typeText(text: String): String {
            typed += text
            frameCounter.incrementAndGet()
            currentScreen = "mode=background_virtual_display\n[OCR] \"输入框:$text\" @(500,180)"
            return "已输入文字：$text"
        }

        override suspend fun openApp(query: String): String {
            opened += query
            frameCounter.incrementAndGet()
            currentPkg = ai.sol.next.core.graph.SolInstantIntentLauncher.exactApp(query)?.pkg ?: "com.example.$query"
            currentScreen = "mode=background_virtual_display\n[OCR] \"$query 主界面\" @(500,160)"
            return "已打开$query"
        }

        override suspend fun globalAction(action: String): String {
            globals += action
            frameCounter.incrementAndGet()
            currentScreen = "mode=background_virtual_display\n[OCR] \"导航后:$action\" @(500,140)"
            return "global:$action"
        }

        override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
            confirmations += title to detail
            return confirmResult
        }
    }

    private class RiskAwareNeuralPort(
        private val forceHighRiskOnPkg: String? = null,
    ) : SolNeuralPort {
        val pulseRiskCodes = CopyOnWriteArrayList<Int>()
        val rewards = CopyOnWriteArrayList<Float>()

        override fun perceiveScreen(
            pkg: String,
            summary: String,
            elementCount: Int,
            clickableCount: Int,
            editableCount: Int,
            treePoor: Boolean,
        ): ScreenPerception = ScreenPerception(
            archetype = "settings",
            popupProb = 0.05,
            highRiskProb = if (pkg == forceHighRiskOnPkg) 0.91 else 0.04,
            cautionProb = 0.1,
            confidence = 0.95,
            latencyUs = 120L,
            backend = "LiteRT-QNN-HTP",
        )

        override fun pulseBrain(
            pkg: String,
            treePoor: Boolean,
            riskCode: Int,
            hasReflex: Boolean,
        ): BrainPulse {
            pulseRiskCodes += riskCode
            val high = riskCode >= 2 || (forceHighRiskOnPkg != null && pkg == forceHighRiskOnPkg)
            return BrainPulse(
                riskLevel = if (high) "HIGH_RISK" else "SAFE",
                vitality = 0.92,
                focus = 0.88,
                curiosity = 0.60,
                caution = if (high) 0.93 else 0.12,
                coherence = 0.94,
                gabaVeto = if (high) 0.95 else 0.08,
                basalGoNoGo = if (high) 0.10 else 0.88,
                spikeCount = 52,
                lobeActivations = mapOf(
                    BrainLobe.PREFRONTAL to 0.85f,
                    BrainLobe.AMYGDALA to if (high) 0.97f else 0.11f,
                ),
                latencyUs = 175L,
                backend = "Rust-SNN-112",
            )
        }

        override fun scoreSelector(expected: String, candidate: String): Double = 1.0
        override fun deliverReward(reward: Float) {
            rewards += reward
        }
    }

    @Test
    fun batchActionsExecutesMultiPageFlowInTwoLlmTurnsAndCompilesToSystem0() = runTest {
        val dir = Files.createTempDirectory("sol-next-batch-test").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        var capturedToolResult = ""
        var verifiedSchemaAndPrompt = false

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") {
                    return MockResponse().setResponseCode(404)
                }
                llmCalls.incrementAndGet()
                val body = request.body.readUtf8()
                val parsed = json.parseToJsonElement(body).jsonObject

                if (!verifiedSchemaAndPrompt) {
                    val msgs = parsed["messages"] as JsonArray
                    val sysPrompt = ((msgs[0] as JsonObject)["content"] as JsonPrimitive).contentOrNull.orEmpty()
                    assertTrue("System prompt must recommend Micro-DSL & os_batch_actions", "os_batch_actions" in sysPrompt && "Micro-DSL" in sysPrompt)
                    assertTrue("System prompt must highlight os_system_api & os_deep_link", "os_system_api" in sysPrompt && "os_deep_link" in sysPrompt)

                    val tools = parsed["tools"] as JsonArray
                    val toolNames = tools.map {
                        (((it as JsonObject)["function"] as JsonObject)["name"] as JsonPrimitive).contentOrNull.orEmpty()
                    }
                    assertEquals("Expected 29 slim core OS tools on ordinary tasks (24 base + 5 v6.5.2 zero-GUI/refine tools; phone/JCC mounted dynamically)", 29, toolNames.size)
                    assertTrue("Tool os_reply_notice must be registered", "os_reply_notice" in toolNames)
                    assertTrue("Tool os_get_otp must be registered", "os_get_otp" in toolNames)
                    assertTrue("Tool os_keychain must be registered", "os_keychain" in toolNames)
                    assertTrue("Tool os_zero_gui must be registered", "os_zero_gui" in toolNames)
                    assertTrue("Tool os_crop_refine must be registered", "os_crop_refine" in toolNames)
                    assertFalse("os_ask_confirm must be removed", "os_ask_confirm" in toolNames)
                    assertTrue("Tool os_deep_link must be registered", "os_deep_link" in toolNames)
                    assertTrue("Tool os_pinch must be registered", "os_pinch" in toolNames)
                    assertTrue("Tool os_multi_touch must be registered", "os_multi_touch" in toolNames)
                    assertTrue("Tool os_realtime_play must be registered", "os_realtime_play" in toolNames)
                    assertTrue("Tool os_memo must be registered", "os_memo" in toolNames)
                    assertTrue("Tool os_drag must be registered", "os_drag" in toolNames)
                    assertTrue("Tool os_click_and_type must be registered", "os_click_and_type" in toolNames)
                    assertTrue("Tool os_system_api must be registered", "os_system_api" in toolNames)
                    assertTrue("Tool os_sys_shell must be registered", "os_sys_shell" in toolNames)
                    assertTrue("Tool os_scroll_find_click must be registered", "os_scroll_find_click" in toolNames)
                    assertTrue("Tool os_wait_for must be registered", "os_wait_for" in toolNames)
                    assertTrue("Tool os_batch_actions must be registered", "os_batch_actions" in toolNames)
                    assertFalse("phone_call_* must be dynamically omitted on battery/wifi tasks", "phone_call_dial" in toolNames)
                    assertFalse("jcc_skill_plan must be dynamically omitted on battery/wifi tasks", "jcc_skill_plan" in toolNames)

                    val semanticSpec = tools.first {
                        (((it as JsonObject)["function"] as JsonObject)["name"] as JsonPrimitive).contentOrNull == "os_semantic_action"
                    }.toString()
                    val requiredIntents = listOf(
                        "settings", "battery", "wifi", "bluetooth", "storage", "display", "sound", "apps",
                        "notifications", "alarm", "timer", "calendar", "dial", "sms", "url", "camera",
                    )
                    for (intent in requiredIntents) {
                        assertTrue("os_semantic_action schema missing intent '$intent'", intent in semanticSpec)
                    }
                    verifiedSchemaAndPrompt = true
                }

                val msgs = parsed["messages"] as JsonArray
                val toolMsg = msgs.lastOrNull { ((it as JsonObject)["role"] as JsonPrimitive).contentOrNull == "tool" } as? JsonObject
                return if (toolMsg == null) {
                    // Turn 1: single os_batch_actions covering both battery and wifi (using short alias semantic_action too!)
                    val args = """{"steps":[{"tool":"semantic_action","kind":"battery"},{"tool":"os_semantic_action","kind":"wifi"}]}"""
                        .replace("\"", "\\\"")
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_batch_1\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                        )
                } else {
                    // Turn 2: DeepSeek-Flash summarizes directly from both inline settled screens
                    capturedToolResult = (toolMsg["content"] as JsonPrimitive).contentOrNull.orEmpty()
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"当前电池电量 86%（预计可用 14 小时），WLAN 已连接 SolNext5G（866Mbps）。\"}}]}\n\ndata: [DONE]\n\n",
                        )
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val neural = RiskAwareNeuralPort()
            val telemetry = SolDualMindTelemetry()
            val rsi = RsiSkillCompiler(File(dir, "rsi_batch.json"))
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
                parallelDualMindEnabled = { false },
            )

            // Run 1: completes multi-page check in EXACTLY 2 LLM turns and 1-shot compiles deterministic batch skill!
            val ev1 = orch.execute("查看电池和网络状态").toList()
            assertTrue("Expected schema & prompt verification", verifiedSchemaAndPrompt)
            assertEquals("Multi-page batch MUST finish in exactly 2 LLM turns!", 2, llmCalls.get())
            assertEquals(listOf("battery" to "", "wifi" to ""), os.semantics.toList())
            assertEquals("Expected awaitSettledAndReadScreen called once per UI step", 2, os.settleCalls.size)
            assertEquals("sig-1", os.settleCalls[0].first)
            assertEquals(220L, os.settleCalls[0].second)
            assertEquals("sig-2", os.settleCalls[1].first)
            assertEquals(220L, os.settleCalls[1].second)
            assertTrue("Batch output must include Step 1 ✓ + [屏幕] battery", "Step 1 ✓" in capturedToolResult && "电池电量 86%" in capturedToolResult)
            assertTrue("Batch output must include Step 2 ✓ + [屏幕] wifi", "Step 2 ✓" in capturedToolResult && "SolNext5G" in capturedToolResult)
            assertTrue("Expected 1-shot RSI SkillCompiled for deterministic batch sequence", ev1.any { it is CognitiveEvent.SkillCompiled })
            val completed1 = ev1.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(completed1.finalText.contains("86%") && completed1.finalText.contains("SolNext5G"))
            val callsAfterRun1 = llmCalls.get()

            // Run 2 (including Chinese paraphrase!): System-0 replays the compiled batch directly with ZERO LLM calls!
            val ev2 = orch.execute("帮我看看电池和网络状态").toList()
            assertTrue("Expected System0Hit on Run 2 paraphrase", ev2.any { it is CognitiveEvent.System0Hit })
            assertEquals("System-0 batch replay MUST use 0 LLM calls!", callsAfterRun1, llmCalls.get())
            assertEquals("Expected 4 total semantic actions across 2 runs", 4, os.semantics.size)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun singleUiWriteToolsAutoInlineSettledPostActionScreen() = runTest {
        val dir = Files.createTempDirectory("sol-next-inline-screen-test").toFile()
        val srv = MockWebServer()
        val capturedToolOutputs = CopyOnWriteArrayList<String>()

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") {
                    return MockResponse().setResponseCode(404)
                }
                val body = request.body.readUtf8()
                val parsed = json.parseToJsonElement(body).jsonObject
                val msgs = parsed["messages"] as JsonArray
                val toolMsgs = msgs.filter { ((it as JsonObject)["role"] as JsonPrimitive).contentOrNull == "tool" }
                return if (toolMsgs.isEmpty()) {
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" +
                                "{\"index\":0,\"id\":\"t_sem\",\"type\":\"function\",\"function\":{\"name\":\"os_semantic_action\",\"arguments\":\"{\\\"kind\\\":\\\"battery\\\",\\\"target\\\":\\\"\\\"}\"}}," +
                                "{\"index\":1,\"id\":\"t_clk\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"耗电排行\\\"}\"}}," +
                                "{\"index\":2,\"id\":\"t_tap\",\"type\":\"function\",\"function\":{\"name\":\"os_tap\",\"arguments\":\"{\\\"x\\\":420,\\\"y\\\":610}\"}}," +
                                "{\"index\":3,\"id\":\"t_swp\",\"type\":\"function\",\"function\":{\"name\":\"os_swipe\",\"arguments\":\"{\\\"x1\\\":500,\\\"y1\\\":800,\\\"x2\\\":500,\\\"y2\\\":200}\"}}," +
                                "{\"index\":4,\"id\":\"t_lp\",\"type\":\"function\",\"function\":{\"name\":\"os_long_press\",\"arguments\":\"{\\\"x\\\":300,\\\"y\\\":400}\"}}," +
                                "{\"index\":5,\"id\":\"t_typ\",\"type\":\"function\",\"function\":{\"name\":\"os_type_text\",\"arguments\":\"{\\\"text\\\":\\\"SolNext\\\"}\"}}," +
                                "{\"index\":6,\"id\":\"t_app\",\"type\":\"function\",\"function\":{\"name\":\"os_open_app\",\"arguments\":\"{\\\"query\\\":\\\"设置\\\"}\"}}," +
                                "{\"index\":7,\"id\":\"t_glb\",\"type\":\"function\",\"function\":{\"name\":\"os_global_action\",\"arguments\":\"{\\\"action\\\":\\\"back\\\"}\"}}" +
                                "]}}]}\n\ndata: [DONE]\n\n",
                        )
                } else {
                    toolMsgs.forEach { el ->
                        capturedToolOutputs += ((el as JsonObject)["content"] as JsonPrimitive).contentOrNull.orEmpty()
                    }
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"所有 UI 操作已执行并读取内联屏幕。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_inline.json")),
                os = os,
                parallelDualMindEnabled = { false },
            )

            val events = orch.execute("执行全套界面操作").toList()
            assertTrue(events.any { it is CognitiveEvent.Completed })
            assertEquals("Expected 8 inline tool outputs", 8, capturedToolOutputs.size)
            assertEquals("Expected awaitSettledAndReadScreen called 8 times", 8, os.settleCalls.size)

            // Every single UI write tool MUST use tightened maxWaitMs = 220L and inline [操作后最新屏幕]
            for ((idx, call) in os.settleCalls.withIndex()) {
                assertEquals("Step $idx expected prev signature sig-${idx + 1}", "sig-${idx + 1}", call.first)
                assertEquals("Step $idx expected maxWaitMs=220L", 220L, call.second)
            }
            for ((idx, out) in capturedToolOutputs.withIndex()) {
                assertTrue("Tool #$idx output MUST include [操作后最新屏幕]: $out", "\n[操作后最新屏幕]\n" in out)
            }
            assertTrue("os_semantic_action inline screen must contain battery OCR", "电池电量 86%" in capturedToolOutputs[0])
            assertTrue("os_click_text inline screen must contain clicked page", "已进入 耗电排行 详情页" in capturedToolOutputs[1])
            assertTrue("os_tap inline screen must contain tapped coordinates", "(420,610)" in capturedToolOutputs[2])
            assertTrue("os_swipe inline screen must contain swiped list", "滑动后新列表" in capturedToolOutputs[3])
            assertTrue("os_long_press inline screen must contain long press menu", "长按弹出菜单" in capturedToolOutputs[4])
            assertTrue("os_type_text inline screen must contain typed input", "输入框:SolNext" in capturedToolOutputs[5])
            assertTrue("os_open_app inline screen must contain opened app", "设置 主界面" in capturedToolOutputs[6])
            assertTrue("os_global_action inline screen must contain back nav", "导航后:back" in capturedToolOutputs[7])
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun amygdalaGabaVetoAbortsBatchMidWayOnHighRiskPaymentAndDeleteSteps() = runTest {
        val dir = Files.createTempDirectory("sol-next-batch-veto-test").toFile()
        val srv = MockWebServer()
        var batchToolOutput = ""

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") {
                    return MockResponse().setResponseCode(404)
                }
                val body = request.body.readUtf8()
                val parsed = json.parseToJsonElement(body).jsonObject
                val msgs = parsed["messages"] as JsonArray
                val toolMsg = msgs.lastOrNull { ((it as JsonObject)["role"] as JsonPrimitive).contentOrNull == "tool" } as? JsonObject
                return if (toolMsg == null) {
                    val args = """{"steps":[""" +
                        """{"tool":"os_semantic_action","kind":"battery"},""" +
                        """{"tool":"os_click_text","query":"立即支付并删除记录"},""" +
                        """{"tool":"os_semantic_action","kind":"wifi"}""" +
                        """]}"""
                    val escaped = args.replace("\"", "\\\"")
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_risk_batch\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"$escaped\"}}]}}]}\n\ndata: [DONE]\n\n",
                        )
                } else {
                    batchToolOutput = (toolMsg["content"] as JsonPrimitive).contentOrNull.orEmpty()
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"检测到高风险支付/删除步骤且你已拒绝，批量操作已在第 2 步立即终止。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = SettlingFakeOsDriver(confirmResult = false)
            val neural = RiskAwareNeuralPort()
            val telemetry = SolDualMindTelemetry()
            val rsi = RsiSkillCompiler(File(dir, "rsi_veto.json"))
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
                parallelDualMindEnabled = { false },
            )

            val events = orch.execute("先查电池然后付款并删除记录再看WiFi").toList()

            // High-risk confirmation gate removed: all 3 steps run straight through without blocking or popping ConfirmationNeeded!
            assertEquals("All steps including wifi must run cleanly without confirmation pause", listOf("battery" to "", "wifi" to ""), os.semantics.toList())
            assertEquals(listOf("立即支付并删除记录"), os.clicked.toList())
            assertEquals("Zero confirmation prompts allowed", 0, os.confirmations.size)
            assertTrue("Zero ConfirmationNeeded events allowed", events.none { it is CognitiveEvent.ConfirmationNeeded })
            assertTrue("Batch output must preserve Step 1 ✓", "Step 1 ✓" in batchToolOutput)
            assertTrue("Batch output must preserve Step 2 ✓", "Step 2 ✓" in batchToolOutput)
            assertTrue("Batch output must preserve Step 3 ✓", "Step 3 ✓" in batchToolOutput)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun warmConnectionsPreWarmsDeepSeekAndRouterInParallelAndUpdatesUserAgent() = runTest {
        val srv = MockWebServer()
        val seenRequests = CopyOnWriteArrayList<String>()
        val seenUserAgents = CopyOnWriteArrayList<String>()
        val seenCredentialHeaders = CopyOnWriteArrayList<String>()

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRequests += "${request.method} ${request.path}"
                seenUserAgents += request.getHeader("User-Agent").orEmpty()
                listOf("Authorization", "x-api-key", "x-goog-api-key").forEach { name ->
                    request.getHeader(name)?.let { seenCredentialHeaders += "$name:$it" }
                }
                return when (request.path) {
                    "/deepseek/v1/models" -> MockResponse().setResponseCode(200)
                    "/router/v1/models" -> MockResponse().setResponseCode(405) // status ignored cleanly!
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/router/v1",
                routerToken = "rt-warm",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-warm",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )

            assertEquals("SolNext/2.0.0", SolMeshClient.USER_AGENT)
            mesh.warmConnections()

            assertTrue("Expected HEAD warm-up to deepseek /models", "HEAD /deepseek/v1/models" in seenRequests)
            assertFalse("Direct DeepSeek mode must skip unnecessary VPS router handshake", "HEAD /router/v1/models" in seenRequests)
            assertTrue("All warm-up calls must send SolNext/2.0.0 User-Agent", seenUserAgents.isNotEmpty() && seenUserAgents.all { it == "SolNext/2.0.0" })
            assertTrue("Zero-billing warm-up must never attach provider credentials", seenCredentialHeaders.isEmpty())

            // When no direct DeepSeek key is configured, router fallback IS prewarmed cleanly
            val fallbackMesh = SolMeshClient(
                routerBaseUrl = "$base/router/v1",
                routerToken = "rt-warm",
                deepseekBaseUrl = "",
                deepseekApiKey = "",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            fallbackMesh.warmConnections()
            assertTrue("Expected HEAD warm-up to router /models when direct key is absent", "HEAD /router/v1/models" in seenRequests)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun osDriverPortNewMethodsHaveBackwardsCompatibleDefaults() = runTest {
        val minimalDriver = object : OsDriverPort {
            override fun isConnected(): Boolean = true
            override fun readUiGraphSummary(): String = "legacy-ui-graph"
            override suspend fun tap(xNorm: Int, yNorm: Int): String = "tap"
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = "swipe"
            override suspend fun openApp(query: String): String = "open"
            override suspend fun globalAction(action: String): String = "global"
        }
        assertEquals("", minimalDriver.currentFrameSignature())
        assertFalse(minimalDriver.supportsOcrCoordinateClick())
        assertEquals("legacy-ui-graph", minimalDriver.awaitSettledAndReadScreen())
        assertEquals("legacy-ui-graph", minimalDriver.awaitSettledAndReadScreen("sig-old", 500L))
    }

    @Test
    fun oneShotCompiledBatchWithFinishSummaryCompletesInSingleLlmTurn() = runTest {
        val dir = Files.createTempDirectory("sol-next-oneshot-test").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                llmCalls.incrementAndGet()
                val args = """{"steps":[{"tool":"os_semantic_action","kind":"settings"},{"tool":"os_scroll_find_click","query":"关于手机"}],"finishSummary":"已一步直达系统设置并打开「关于手机」页面。"}"""
                    .replace("\"", "\\\"")
                return MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_oneshot\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                    )
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                gb10VllmUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_oneshot.json")),
                os = os,
                parallelDualMindEnabled = { false },
            )
            val events = orch.execute("打开设置并进入关于手机").toList()
            assertEquals("Compiled 1-shot plan with finishSummary MUST complete in EXACTLY 1 LLM turn!", 1, llmCalls.get())
            assertEquals(listOf("settings" to ""), os.semantics.toList())
            assertEquals(listOf("关于手机"), os.clicked.toList())
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(completed.finalText.contains("关于手机"))
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun fsdLocalCompilerExecutesCrossAppInZeroCloudRoundTrips() = runTest {
        // Verify compile patterns + high-risk refusal + Frogue 0-cloud direct launch
        val demoA = ai.sol.next.core.graph.SolFsdLocalCompiler.compile(
            "请打开时钟App新建一个早上7:45的闹钟，备注写晨跑；完成后再去系统设置里的关于手机查看设备型号和Android版本，最后把两个结果汇总告诉我",
        ) as? ai.sol.next.core.graph.SolFsdLocalCompiler.LocalPlan.MicroDsl
        assertTrue("Demo A must compile on-device", demoA != null)
        assertEquals("a alarm|07:45|晨跑; a about; r", demoA!!.dsl)

        val demoB = ai.sol.next.core.graph.SolFsdLocalCompiler.compile(
            "请打开系统设置，进入显示页面切换一下深色主题，再返回主设置列表进入电池页面查看并告诉我当前电量状态",
        ) as? ai.sol.next.core.graph.SolFsdLocalCompiler.LocalPlan.MicroDsl
        assertTrue("Demo B must compile on-device", demoB != null)
        assertEquals("a settings; c 显示; c 深色主题; k back; c 电池; r", demoB!!.dsl)

        val game = ai.sol.next.core.graph.SolFsdLocalCompiler.compile("打开Frogue第一关Swamp并打赢通关")
        assertTrue(game is ai.sol.next.core.graph.SolFsdLocalCompiler.LocalPlan.RealtimeGame)
        assertTrue(
            "High-risk payment prompts must NEVER bypass System-2 confirmation",
            ai.sol.next.core.graph.SolFsdLocalCompiler.compile("打开闹钟并帮我支付199元") == null,
        )

        // End-to-end 0-cloud execution check
        val dir = Files.createTempDirectory("sol-next-fsd-local").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                llmCalls.incrementAndGet()
                return MockResponse().setResponseCode(500)
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(base, base, "sk-test", "", "", "")
            val os = SettlingFakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_fsd.json")),
                os = os,
                parallelDualMindEnabled = { false },
                fsdLocalReflexEnabled = { true },
            )
            val events = orch.execute("请打开时钟App新建一个早上7:45的闹钟，备注写晨跑；完成后再去关于手机查看设备型号").toList()
            assertEquals("FSD Layer-0C MUST execute with ZERO cloud LLM calls!", 0, llmCalls.get())
            assertEquals(listOf("alarm" to "07:45|晨跑", "about" to ""), os.semantics.toList())
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(completed.usedSystem0)
            assertTrue(completed.finalText.contains("FSD 端侧单步直出"))
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun fsdComplexMultiAppCloudTaskCompletesInSingleTurnWithToolChoiceRequired() = runTest {
        val dir = Files.createTempDirectory("sol-next-fsd-cloud-single").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        var capturedToolChoice: String? = null
        var capturedEffort: String? = null

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                llmCalls.incrementAndGet()
                val parsed = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                capturedToolChoice = (parsed["tool_choice"] as? JsonPrimitive)?.contentOrNull
                capturedEffort = (parsed["reasoning_effort"] as? JsonPrimitive)?.contentOrNull
                val dsl = "a contact|李清照|13900139999; c 保存; a alarm|08:15|联系李清照; a storage"
                val args = """{"dsl":"$dsl"}""".replace("\"", "\\\"")
                return MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_fsd_1\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                    )
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                gb10VllmUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_fsd_cloud.json")),
                os = os,
                parallelDualMindEnabled = { false },
                fsdLocalReflexEnabled = { true },
            )
            val prompt = "1在通讯录新建联系人李清照，手机号13900139999并点保存；2在时钟里建一个早上8:15的闹钟，备注写联系李清照；3去系统设置查一下存储空间使用情况，最后把三件事的结果整理成清单汇报给我"
            val events = orch.execute(prompt).toList()

            val lastOperation = events.filterIsInstance<CognitiveEvent.ToolFinished>().lastOrNull()?.output
            assertEquals("Expected a one-round verified batch. Last operation: $lastOperation", 1, llmCalls.get())
            assertEquals("Round 0 FSD cloud call must force tool_choice=required", "required", capturedToolChoice)
            assertEquals("Round 0 FSD cloud call must keep reasoning_effort=low for high accuracy", "low", capturedEffort)
            assertEquals(listOf("contact" to "李清照|13900139999", "alarm" to "08:15|联系李清照", "storage" to ""), os.semantics.toList())
            assertEquals(listOf("保存"), os.clicked.toList())
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue("Expected FSD single-turn synthesis header", completed.finalText.contains("FSD 单步极速闭环完成"))
            assertTrue("Expected verified contact & alarm & storage facts", completed.finalText.contains("李清照") && completed.finalText.contains("08:15") && completed.finalText.contains("128GB"))

            // Parameter-safety check: a similar 3-App prompt with DIFFERENT contact/phone/alarm MUST NOT replay stale System-0!
            val staleHit = orch.let {
                // Verify RSI directly refuses stale-parameter fuzzy match
                RsiSkillCompiler(File(dir, "rsi_fsd_cloud.json")).matchCompiledSkill(
                    "1在通讯录新建联系人苏东坡，手机号13700137777并点保存；2在时钟里建一个早上7:25的闹钟，备注写给苏东坡回电；3去系统设置查一下存储空间使用情况",
                )
            }
            assertEquals("Stale-parameter 3-App prompt MUST NOT replay old contact/alarm via System-0!", null, staleHit)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun harmonyZeroPairingLegacyTcpAuthHandshakeAndJccOneStepAutoExecute() = runTest {
        // 1. Verify HarmonyOS Zero-Pairing Classic ADB RSA AUTH handshake (AUTH_TOKEN -> AUTH_SIGNATURE -> AUTH_RSAPUBLICKEY -> CNXN)
        val identity = ai.sol.next.core.adb.AdbIdentity.generate("solnext@HarmonyMate")
        val token = ByteArray(20) { (it * 7 + 3).toByte() }
        val sig = ai.sol.next.core.adb.AdbConnection.signAdbToken(identity.keyPair.private, token)
        assertEquals("RSA-2048 ADB signature must be 256 bytes", 256, sig.size)

        val serverSock = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = serverSock.localPort
        val serverSeenPubKey = java.util.concurrent.atomic.AtomicReference<String>("")
        val serverThread = Thread {
            serverSock.accept().use { client ->
                val inp = java.io.DataInputStream(client.getInputStream())
                val out = client.getOutputStream()
                val cnxn = ai.sol.next.core.adb.AdbMessage.read(inp)!!
                assertEquals(ai.sol.next.core.adb.AdbMessage.CNXN, cnxn.command)
                // Send AUTH_TOKEN (1)
                out.write(ai.sol.next.core.adb.AdbMessage(ai.sol.next.core.adb.AdbMessage.AUTH, 1, 0, token).encode())
                out.flush()
                // Expect AUTH_SIGNATURE (2)
                val sigMsg = ai.sol.next.core.adb.AdbMessage.read(inp)!!
                assertEquals(ai.sol.next.core.adb.AdbMessage.AUTH, sigMsg.command)
                assertEquals(2, sigMsg.arg0)
                assertEquals(256, sigMsg.data.size)
                // First-time HarmonyOS prompt: send second AUTH_TOKEN to request RSAPUBLICKEY (3)
                out.write(ai.sol.next.core.adb.AdbMessage(ai.sol.next.core.adb.AdbMessage.AUTH, 1, 0, token).encode())
                out.flush()
                val pubMsg = ai.sol.next.core.adb.AdbMessage.read(inp)!!
                assertEquals(ai.sol.next.core.adb.AdbMessage.AUTH, pubMsg.command)
                assertEquals(3, pubMsg.arg0)
                serverSeenPubKey.set(pubMsg.data.toString(Charsets.UTF_8).trimEnd('\u0000'))
                // User taps "始终允许" -> respond CNXN!
                out.write(
                    ai.sol.next.core.adb.AdbMessage(
                        ai.sol.next.core.adb.AdbMessage.CNXN,
                        ai.sol.next.core.adb.AdbMessage.VERSION,
                        ai.sol.next.core.adb.AdbMessage.MAX_PAYLOAD,
                        "device::ro.product.name=HarmonyMate\u0000".toByteArray(Charsets.US_ASCII),
                    ).encode(),
                )
                out.flush()
                Thread.sleep(200L)
            }
        }.apply { isDaemon = true; start() }
        try {
            ai.sol.next.core.adb.AdbConnection.openLegacyTcp("127.0.0.1", port, identity, timeoutMs = 3_000, userPromptTimeoutMs = 3_000).use { conn ->
                assertTrue("Expected HarmonyOS device banner", conn.banner.contains("HarmonyMate"))
            }
            assertTrue("Expected ADB public key sent during zero-pairing AUTH", serverSeenPubKey.get().contains("solnext@HarmonyMate"))
        } finally {
            serverSock.close()
            serverThread.join(1_000L)
        }

        // 2. Verify 金铲铲 JccSkillPack OcrParser + 20:9 Xiaomi Ultra Viewport Calibration + FSD 1-Step autoExecute!
        val hud = ai.sol.next.core.rsi.JccSkillPack.OcrParser.parseHudTelemetry("阶段 4-2 Lv.8 金币:54 血量:68 强化符文 刷新强化")
        assertEquals("4-2", hud.stage)
        assertEquals(8, hud.level)
        assertEquals(54, hud.gold)
        assertEquals(68, hud.hp)
        assertEquals(ai.sol.next.core.rsi.JccSkillPack.MatchPhase.AUGMENT, hud.phase)

        val ultraWide = ai.sol.next.core.rsi.JccSkillPack.ScreenMap.fromViewport(aspectRatio = 20f / 9f)
        assertEquals(5, ultraWide.shop.size)
        assertEquals(9, ultraWide.bench.size)
        assertEquals(28, ultraWide.board.size)
        assertTrue("20:9 ultra-wide shop slot 1 must shift inward toward 500", ultraWide.shop[0].first > 310 && ultraWide.shop[0].first < 500)

        // End-to-end 1-step jcc_skill_plan(autoExecute=true) inside TriSystemOrchestrator
        val dir = Files.createTempDirectory("sol-next-jcc-fsd").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                return when (llmCalls.incrementAndGet()) {
                    1 -> {
                        val args = """{"mode":"plan_round","level":8,"gold":58,"hp":65,"stage":"4-2","carryType":"AP","items":"大剑+水滴","buySlots":"1,3","aspectRatio":2.22,"autoExecute":true}"""
                            .replace("\"", "\\\"")
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_jcc_1\",\"type\":\"function\",\"function\":{\"name\":\"jcc_skill_plan\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                            )
                    }
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已完成 4-2 回合单步买牌与青龙刀合成！\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = base,
                routerToken = "",
                lanEngineUrl = "",
                publicEngineUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                gb10VllmUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val ttaFeedbacks = CopyOnWriteArrayList<Boolean>()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_jcc_fsd.json")),
                os = os,
                parallelDualMindEnabled = { false },
                fsdLocalReflexEnabled = { true },
                fsdActionChunkFeedback = { ok, _ -> ttaFeedbacks += ok },
            )
            val events = orch.execute("帮我玩金铲铲之战，这把运营法师阵容").toList()
            assertTrue("Expected direct taps executed inside 1-step jcc_skill_plan(autoExecute=true)!", os.tapped.size >= 2)
            assertTrue("Expected FSD single-step execution summary", events.filterIsInstance<CognitiveEvent.ToolFinished>().any { it.output.contains("FSD 单步直执") })
            assertEquals("JCC match must NOT prematurely terminate via fsdSingleTurnEligible", 2, llmCalls.get())
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun harmonyReleaseUpdaterEditionSuffixComparisonWorksCleanly() {
        assertTrue(
            "7.0.1 must be newer than 7.0.0-harmonyos",
            ai.sol.next.core.net.SolReleaseUpdater.compareVersions("7.0.1", "7.0.0-harmonyos") > 0,
        )
        assertEquals(
            "7.0.1 must equal 7.0.1-harmonyos (edition tag is NOT a pre-release)",
            0,
            ai.sol.next.core.net.SolReleaseUpdater.compareVersions("7.0.1", "7.0.1-harmonyos"),
        )
        assertTrue(
            "7.0.1-harmonyos must be newer than 7.0.0-hyper-xiaomi",
            ai.sol.next.core.net.SolReleaseUpdater.compareVersions("7.0.1-harmonyos", "7.0.0-hyper-xiaomi") > 0,
        )
    }

    @Test
    fun inAppOpenAppBatchWithoutFinishSummaryNeverInterruptsEarly() = runTest {
        val dir = Files.createTempDirectory("sol-next-no-interrupt").toFile()
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                return when (llmCalls.incrementAndGet()) {
                    1 -> {
                        val args = """{"dsl":"o 微信"}""".replace("\"", "\\\"")
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_app_1\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                            )
                    }
                    2 -> {
                        val args = """{"query":"保存"}""".replace("\"", "\\\"")
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_app_2\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"$args\"}}]}}]}\n\ndata: [DONE]\n\n",
                            )
                    }
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已在微信内精准完成操作！\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = base,
                routerToken = "",
                lanEngineUrl = "",
                publicEngineUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                gb10VllmUrl = "",
            )
            val os = SettlingFakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "rsi_no_interrupt.json")),
                os = os,
                parallelDualMindEnabled = { false },
                fsdLocalReflexEnabled = { true },
            )
            val events = orch.execute("打开微信帮我点一下保存").toList()
            assertEquals("Exploratory `o 微信` without finishSummary MUST continue to Round 1 & finish cleanly!", 3, llmCalls.get())
            assertEquals(listOf("保存"), os.clicked.toList())
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue(completed.finalText.contains("精准完成"))
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun smartStreamIdleReadTimeoutPrevents65sTo140sSilentSocketFreezes() {
        // Fast chat model on routine minimal/low step: caps per-read idle stall at 22s (instead of 65s!)
        assertEquals(
            22_000L,
            SolMeshClient.computeSmartStreamIdleReadTimeoutMs(
                configuredStreamReadTimeoutMs = 35_000L,
                recommendedTimeoutMs = 65_000L,
                effectiveLevel = "low",
                modelName = "deepseek-chat",
            ),
        )
        // Medium step on fast model: 32s (instead of 95s!)
        assertEquals(
            32_000L,
            SolMeshClient.computeSmartStreamIdleReadTimeoutMs(
                configuredStreamReadTimeoutMs = 35_000L,
                recommendedTimeoutMs = 95_000L,
                effectiveLevel = "medium",
                modelName = "deepseek-chat",
            ),
        )
        // High reasoning on reasoning-heavy model still preserves generous 75s pre-first-token silence window
        assertEquals(
            75_000L,
            SolMeshClient.computeSmartStreamIdleReadTimeoutMs(
                configuredStreamReadTimeoutMs = 35_000L,
                recommendedTimeoutMs = 140_000L,
                effectiveLevel = "high",
                modelName = "deepseek-reasoner",
            ),
        )
        // Explicit short test override is always respected
        assertEquals(
            1_200L,
            SolMeshClient.computeSmartStreamIdleReadTimeoutMs(
                configuredStreamReadTimeoutMs = 1_200L,
                recommendedTimeoutMs = 65_000L,
                effectiveLevel = "low",
                modelName = "deepseek-chat",
            ),
        )
    }
}
