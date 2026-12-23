package ai.sol.next.core

import ai.sol.next.core.brain.BrainLobe
import ai.sol.next.core.brain.BrainPulse
import ai.sol.next.core.brain.ScreenPerception
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.brain.SolNeuralPort
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.graph.TriSystemOrchestrator
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.personal.PersonalFact
import ai.sol.next.core.personal.SolPersonalTwinAgent
import ai.sol.next.core.personal.SolPersonalTwinPort
import ai.sol.next.core.personal.TwinTaskStatus
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SolNextCoreTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private open class FakeOsDriver(
        var currentPkg: String = "com.android.settings",
        var uiSummary: String = "screen: Settings [电池] [WLAN] [蓝牙] [关于手机] [通知] [存储空间]",
        var backgroundActive: Boolean = true,
        var confirmResult: Boolean = true,
        var rawFrameBase64: String? = "AAECAwQ=",
        var clickDelayMs: Long = 0L,
    ) : OsDriverPort {
        val opened = CopyOnWriteArrayList<String>()
        val clicked = CopyOnWriteArrayList<String>()
        val tapped = CopyOnWriteArrayList<Pair<Int, Int>>()
        val longPressed = CopyOnWriteArrayList<Pair<Int, Int>>()
        val typed = CopyOnWriteArrayList<String>()
        val semantics = CopyOnWriteArrayList<String>()
        val confirmations = CopyOnWriteArrayList<Pair<String, String>>()

        override fun isConnected() = true
        override fun isBackgroundDisplayActive() = backgroundActive
        override fun currentForegroundPackage() = currentPkg
        override fun readUiGraphSummary() = uiSummary
        override suspend fun tap(xNorm: Int, yNorm: Int): String {
            tapped += xNorm to yNorm
            return "tapped($xNorm,$yNorm)"
        }
        override suspend fun longPress(xNorm: Int, yNorm: Int, durationMs: Long): String {
            longPressed += xNorm to yNorm
            return "longPressed($xNorm,$yNorm,$durationMs)"
        }
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "swiped"
        override suspend fun openApp(query: String): String {
            opened += query
            ai.sol.next.core.graph.SolInstantIntentLauncher.exactApp(query)?.let { currentPkg = it.pkg }
            return "已打开$query"
        }
        override suspend fun globalAction(action: String) = "global:$action"
        override suspend fun listApps() = "设置(com.android.settings), 微信(com.tencent.mm), 浏览器(com.android.chrome)"
        override suspend fun waitMs(ms: Long): String = "waited:${ms}ms"
        override suspend fun requestUserConfirmation(title: String, detail: String): Boolean {
            confirmations += title to detail
            return confirmResult
        }
        override suspend fun captureRawImageBase64(): String? = rawFrameBase64

        override suspend fun clickText(query: String): String {
            if (clickDelayMs > 0L) kotlinx.coroutines.delay(clickDelayMs)
            clicked += query
            return "已点击文字：$query"
        }

        override suspend fun typeText(text: String): String {
            typed += text
            return "已输入文字：$text"
        }

        override suspend fun semanticAction(kind: String, target: String): String {
            semantics += "$kind:$target"
            return "已直达语义意图：$kind($target)"
        }

        override suspend fun captureScreenSnapshot(): ScreenSnapshot = ScreenSnapshot(
            imageBase64 = "AAECAwQ=",
            imageMime = "image/jpeg",
            ocrText = "Wi-Fi 已连接 SolNext5G",
            qrCodes = listOf("https://sol.ai/next"),
            rustLuma = 0.42f,
            rustEdge = 0.28f,
            width = 720,
            height = 1600,
            captureMs = 46L,
        )
    }

    private class FakeNeuralPort(
        var riskLevel: String = "SAFE",
        var gabaVeto: Double = 0.12,
        var caution: Double = 0.15,
        var highRiskProb: Double = 0.05,
    ) : SolNeuralPort {
        val rewards = CopyOnWriteArrayList<Float>()
        val pulses = AtomicInteger(0)

        override fun perceiveScreen(
            pkg: String,
            summary: String,
            elementCount: Int,
            clickableCount: Int,
            editableCount: Int,
            treePoor: Boolean,
        ): ScreenPerception = ScreenPerception(
            archetype = if (highRiskProb >= 0.5) "payment_checkout" else "settings_list",
            popupProb = 0.08,
            highRiskProb = highRiskProb,
            cautionProb = caution,
            confidence = 0.94,
            latencyUs = 140L,
            backend = "LiteRT-QNN-HTP",
        )

        override fun pulseBrain(
            pkg: String,
            treePoor: Boolean,
            riskCode: Int,
            hasReflex: Boolean,
        ): BrainPulse {
            pulses.incrementAndGet()
            return BrainPulse(
                riskLevel = riskLevel,
                vitality = 0.91,
                focus = 0.87,
                curiosity = 0.62,
                caution = caution,
                coherence = 0.93,
                gabaVeto = gabaVeto,
                basalGoNoGo = if (riskLevel == "SAFE") 0.84 else 0.15,
                spikeCount = 48,
                lobeActivations = mapOf(
                    BrainLobe.PREFRONTAL to 0.88f,
                    BrainLobe.BASAL_GANGLIA to if (riskLevel == "SAFE") 0.85f else 0.22f,
                    BrainLobe.AMYGDALA to if (riskLevel == "SAFE") 0.12f else 0.96f,
                ),
                latencyUs = 185L,
                backend = "Rust-SNN-112",
            )
        }

        override fun scoreSelector(expected: String, candidate: String): Double =
            if (expected.equals(candidate, ignoreCase = true)) 1.0 else 0.4

        override fun deliverReward(reward: Float) {
            rewards += reward
        }
    }

    @Test
    fun deepseekFlashUsesReasoningEffortLowOpenAiToolTranscriptAndRsiSystem0() = runTest {
        val dir = Files.createTempDirectory("sol-next-deepseek-test").toFile()
        val simFile = File(dir, "sim_v2.json")
        val srv = MockWebServer()
        val llmCalls = AtomicInteger(0)
        var verifiedOpenAiToolTranscript = false
        var sawReasoningEffortLow = false
        var sawBearerKey = false

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/deepseek/v1/chat/completions" -> {
                        llmCalls.incrementAndGet()
                        if (request.getHeader("Authorization") == "Bearer sk-deepseek-test") {
                            sawBearerKey = true
                        }
                        val body = request.body.readUtf8()
                        val parsed = json.parseToJsonElement(body).jsonObject
                        assertEquals("deepseek-flash", (parsed["model"] as? JsonPrimitive)?.contentOrNull)
                        if ((parsed["reasoning_effort"] as? JsonPrimitive)?.contentOrNull == "low") {
                            sawReasoningEffortLow = true
                        }
                        val msgs = parsed["messages"] as JsonArray
                        val hasToolMsg = msgs.any { (it as? JsonObject)?.get("role")?.let { r -> (r as JsonPrimitive).contentOrNull == "tool" } == true }
                        if (hasToolMsg) {
                            // Verify exact OpenAI assistant(tool_calls) -> tool(tool_call_id) adjacency
                            val toolIdx = msgs.indexOfLast { ((it as JsonObject)["role"] as JsonPrimitive).contentOrNull == "tool" }
                            val toolMsg = msgs[toolIdx] as JsonObject
                            val prevMsg = msgs[toolIdx - 1] as JsonObject
                            assertEquals("assistant", (prevMsg["role"] as JsonPrimitive).contentOrNull)
                            val tcs = prevMsg["tool_calls"] as? JsonArray
                            assertNotNull("Assistant message MUST include OpenAI tool_calls array!", tcs)
                            assertEquals("call_ds1", ((tcs!![0] as JsonObject)["id"] as JsonPrimitive).contentOrNull)
                            assertEquals("call_ds1", (toolMsg["tool_call_id"] as JsonPrimitive).contentOrNull)
                            assertTrue((toolMsg["content"] as JsonPrimitive).contentOrNull!!.contains("已打开设置"))
                            verifiedOpenAiToolTranscript = true

                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"internal thought\",\"content\":\"已在后台虚拟手机为你打开设置。\"}}]}\n\ndata: [DONE]\n\n")
                        } else {
                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_ds1\",\"type\":\"function\",\"function\":{\"name\":\"os_open_app\",\"arguments\":\"{\\\"query\\\":\\\"设置\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/router/v1",
                routerToken = "router-tok",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-deepseek-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                lanEngineUrl = "",
                publicEngineUrl = "",
            )
            val rsi = RsiSkillCompiler(simFile)
            val os = FakeOsDriver()
            val neural = FakeNeuralPort()
            val telemetry = SolDualMindTelemetry()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
                parallelDualMindEnabled = { false },
            )

            // Run 1: DeepSeek-Flash direct with reasoning_effort="low" + native OpenAI tool_calls & role="tool"
            val ev1 = orch.execute("打开设置").toList()
            assertTrue("Expected Bearer DeepSeek API key", sawBearerKey)
            assertTrue("Expected reasoning_effort=low", sawReasoningEffortLow)
            assertTrue("Expected OpenAI assistant(tool_calls) + role=tool transcript", verifiedOpenAiToolTranscript)
            assertTrue(ev1.any { it is CognitiveEvent.RouteSelected && it.model == "deepseek-flash" })
            assertTrue(ev1.any { it is CognitiveEvent.Completed && it.finalText.contains("打开设置") && !it.finalText.contains("internal thought") })
            assertEquals(listOf("设置"), os.opened.toList())
            assertTrue("Expected positive R-STDP reward delivered", neural.rewards.any { it > 0.5f })

            // Run 2: Same intent succeeds again -> RSI compiles System-0 Skill!
            val ev2 = orch.execute("打开设置").toList()
            assertTrue("Expected RSI Level-2 SkillCompiled event", ev2.any { it is CognitiveEvent.SkillCompiled })
            val callsAfterRun2 = llmCalls.get()

            // Run 3: System-0 executes in < 50ms with ZERO LLM calls!
            val ev3 = orch.execute("打开设置").toList()
            assertTrue("Expected System-0 fast hit", ev3.any { it is CognitiveEvent.System0Hit })
            assertEquals("System-0 MUST consume 0 LLM calls!", callsAfterRun2, llmCalls.get())
            assertEquals(3, os.opened.size)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamChatFailoverChainDeepSeekToRouteXToGb10Qwen3Vl() = runTest {
        val srv = MockWebServer()
        val seenCalls = CopyOnWriteArrayList<String>()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val model = (json.parseToJsonElement(body).jsonObject["model"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                seenCalls += "${request.path}:$model"
                return when {
                    request.path == "/deepseek/v1/chat/completions" -> MockResponse().setResponseCode(500).setBody("deepseek overloaded")
                    request.path == "/routex/v1/chat/completions" && model == "sol-auto" -> MockResponse().setResponseCode(503).setBody("routex busy")
                    request.path == "/gb10/v1/chat/completions" && model == "qwen3-vl-8b-local" -> {
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setHeader("X-Sol-Routed-Model", "qwen3-vl-8b-local")
                            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"GB10 本地兜底成功。\"}}]}\n\ndata: [DONE]\n\n")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                routerToken = "rt-123",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-ds-123",
                gb10VllmUrl = "$base/gb10/v1",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val completion = mesh.streamChat(
                modelAlias = "deepseek-flash",
                messages = listOf(SolMeshClient.ChatMessage("user", "测试三级灾备")),
            )
            assertEquals("GB10 本地兜底成功。", completion.text)
            assertEquals("qwen3-vl-8b-local", completion.routedModel)
            assertEquals(
                listOf(
                    "/deepseek/v1/chat/completions:deepseek-flash",
                    "/routex/v1/chat/completions:sol-auto",
                    "/gb10/v1/chat/completions:qwen3-vl-8b-local",
                ),
                seenCalls.toList(),
            )
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun omniHub61ProbeDualStepVlaFailoverAndObserveTransitionWork() = runTest {
        val srv = MockWebServer()
        val observeLatch = CountDownLatch(1)
        var sawAllowVlaFalse = false
        var sawAllowVlaTrueWithImage = false
        var sawAuthHeader = false

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") == "Bearer hub-secret") {
                    sawAuthHeader = true
                }
                return when (request.path) {
                    "/lan/health" -> MockResponse().setResponseCode(503)
                    "/public/health" -> MockResponse().setBody(
                        """
                        {
                          "ok": true,
                          "version": "6.1.0",
                          "vramGb": 128.0,
                          "specialists": {
                            "worldModel": {"ready": true},
                            "androidVla": {"ready": true},
                            "uiEngine": {"ready": true},
                            "gameEngine": {"ready": true},
                            "mctsPlanner": {"ready": true},
                            "reflexMesh": {"ready": true}
                          },
                          "jepa": {"uniqueTransitions": 412},
                          "cognitive": {
                            "dualStepCalls": 88,
                            "fastQueueDispatches": 41,
                            "vlaFastDispatches": 19
                          }
                        }
                        """.trimIndent(),
                    )
                    "/lan/v1/omni/dual_step" -> MockResponse().setResponseCode(502)
                    "/public/v1/omni/dual_step" -> {
                        val obj = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val allowVla = (obj["allow_vla"] as? JsonPrimitive)?.contentOrNull == "true"
                        val hasImg = (obj["image_base64"] as? JsonPrimitive)?.contentOrNull == "AAECAwQ="
                        if (!allowVla) {
                            sawAllowVlaFalse = true
                            MockResponse().setBody(
                                """
                                {
                                  "ok": true,
                                  "fast_queue": [
                                    {"action_type":"click_text","target":"电池","x":500,"y":620,"confidence":0.94,"safe_fast_exec":true,"source":"jepa_reflex"}
                                  ],
                                  "dismiss_popup": {"label":"跳过广告","x":910,"y":90,"confidence":0.89},
                                  "slow_context_brief": "设置首页可直接进入电池",
                                  "risk_level": "SAFE",
                                  "active_engines": ["JEPA", "OmniParser-v2"],
                                  "latency_ms": 14
                                }
                                """.trimIndent(),
                            )
                        } else {
                            if (hasImg) sawAllowVlaTrueWithImage = true
                            MockResponse().setBody(
                                """
                                {
                                  "ok": true,
                                  "fast_queue": [
                                    {"action_type":"tap","target":"视觉图标","x":320,"y":440,"confidence":0.91,"safe_fast_exec":true,"source":"mai_ui_8b_vla"}
                                  ],
                                  "slow_context_brief": "MAI-UI-8B VLA 视觉定位命中",
                                  "risk_level": "SAFE",
                                  "active_engines": ["MAI-UI-8B-VLA", "OmniParser-v2"],
                                  "latency_ms": 390
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    "/public/v1/world/observe" -> {
                        observeLatch.countDown()
                        MockResponse().setBody("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                routerToken = "hub-secret",
                worldDirectUrl = "$base/lan",
                worldPublicUrl = "$base/public",
            )

            // Probe should automatically failover from /lan (503) to /public (200)
            val status = mesh.probeOmniHub()
            assertTrue(status.online)
            assertTrue(sawAuthHeader)
            assertEquals("6.1.0", status.version)
            assertEquals("GB10_VPS_H2", status.tier)
            assertEquals(128.0, status.vramGb, 0.01)
            assertEquals(6, status.specialistsReady)
            assertEquals(88L, status.dualStepCalls)
            assertEquals(41L, status.fastQueueDispatches)
            assertEquals(19L, status.vlaFastDispatches)
            assertEquals(412L, status.jepaTransitions)

            // dualStep allowVla = false
            val fastRes = mesh.dualStep(
                pkg = "com.android.settings",
                goal = "查看电池",
                currentScreen = "Settings",
                allowVla = false,
            )
            assertTrue(fastRes.ok)
            assertTrue(sawAllowVlaFalse)
            assertEquals("电池", fastRes.fastQueue.first().target)
            assertEquals("跳过广告", fastRes.dismissPopupTarget)
            assertEquals(910, fastRes.dismissX)
            assertEquals(listOf("JEPA", "OmniParser-v2"), fastRes.activeEngines)

            // dualStep allowVla = true with imageBase64
            val vlaRes = mesh.dualStep(
                pkg = "com.android.settings",
                goal = "点击图标",
                currentScreen = "poor",
                imageBase64 = "AAECAwQ=",
                allowVla = true,
            )
            assertTrue(vlaRes.ok)
            assertTrue(sawAllowVlaTrueWithImage)
            assertEquals("mai_ui_8b_vla", vlaRes.fastQueue.first().source)
            assertTrue(vlaRes.activeEngines.contains("MAI-UI-8B-VLA"))

            // observeTransitionAsync fires non-blocking POST /v1/world/observe
            mesh.observeTransitionAsync(
                pkg = "com.android.settings",
                fromScreen = "Settings",
                actionType = "os_click_text",
                actionTarget = "电池",
                toScreen = "Battery",
                success = true,
                elapsedMs = 38L,
            )
            assertTrue("Expected async /v1/world/observe delivery", observeLatch.await(3, TimeUnit.SECONDS))
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun trueConcurrentDualMindFastWinsCancelsSlowAndDeliversRstdpReward() = runTest {
        val dir = Files.createTempDirectory("sol-next-dualmind-win").toFile()
        val srv = MockWebServer()
        val dualStepCalls = AtomicInteger(0)
        val slowRound1CancelledOrDelayed = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/world/v1/omni/dual_step" -> {
                        val n = dualStepCalls.incrementAndGet()
                        if (n == 1) {
                            MockResponse().setBody(
                                """
                                {
                                  "ok": true,
                                  "fast_queue": [
                                    {"action_type":"click_text","target":"电池","x":500,"y":600,"confidence":0.95,"safe_fast_exec":true,"source":"mai_ui_8b_vla"}
                                  ],
                                  "risk_level": "SAFE",
                                  "active_engines": ["JEPA", "MAI-UI-8B-VLA"],
                                  "latency_ms": 18
                                }
                                """.trimIndent(),
                            )
                        } else {
                            MockResponse().setBody("""{"ok":true,"fast_queue":[],"slow_context_brief":"已进入电池详情页","risk_level":"SAFE","active_engines":["JEPA"],"latency_ms":10}""")
                        }
                    }
                    "/world/v1/world/observe" -> MockResponse().setBody("""{"ok":true}""")
                    "/deepseek/v1/chat/completions" -> {
                        val body = request.body.readUtf8()
                        if ("思行并发·快脑已完成" in body) {
                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"快脑已自动点进电池页面，当前电量健康。\"}}]}\n\ndata: [DONE]\n\n")
                        } else {
                            slowRound1CancelledOrDelayed.incrementAndGet()
                            MockResponse()
                                .setHeadersDelay(900, TimeUnit.MILLISECONDS)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"stale slow response\"}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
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
                worldDirectUrl = "$base/world",
                worldPublicUrl = "$base/world",
            )
            val os = FakeOsDriver()
            val neural = FakeNeuralPort(riskLevel = "SAFE", gabaVeto = 0.08, caution = 0.12)
            val telemetry = SolDualMindTelemetry()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim.json")),
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
            )

            val events = orch.execute("查看电池健康状态").toList()
            assertEquals("Fast Lane should have clicked 电池 directly!", listOf("电池"), os.clicked.toList())
            assertTrue("Expected DualMindOverlap event", events.any { it is CognitiveEvent.DualMindOverlap })
            val completed = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue("Fast win MUST cancel 900ms Slow early! elapsed=${completed.totalMs}ms", completed.totalMs < 550L)
            assertTrue("Slow round 2 should finish cleanly after Fast step", completed.finalText.contains("电池页面"))
            assertFalse("Stale cancelled Slow round 1 must NOT leak into reply", completed.finalText.contains("stale slow response"))
            assertTrue("Expected R-STDP positive reward", neural.rewards.any { it >= 0.6f })
            assertTrue("Expected parallelOverlaps >= 1", telemetry.snapshot.value.parallelOverlaps >= 1L)
            assertTrue("Expected fastAutonomousSteps >= 1", telemetry.snapshot.value.fastAutonomousSteps >= 1L)
            assertTrue("Expected vlaFastHits >= 1", telemetry.snapshot.value.vlaFastHits >= 1L)
            assertTrue("Expected parallelMsSaved > 0", telemetry.snapshot.value.parallelMsSaved > 0L)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun popupShieldFastDismissAndApprovedConfirmationWork() = runTest {
        val dir = Files.createTempDirectory("sol-next-popup-confirm").toFile()
        val srv = MockWebServer()
        val dualCalls = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/world/v1/omni/dual_step" -> {
                        if (dualCalls.incrementAndGet() == 1) {
                            MockResponse().setBody(
                                """
                                {
                                  "ok": true,
                                  "fast_queue": [],
                                  "dismiss_popup": {"label":"跳过广告","x":915,"y":88,"confidence":0.92},
                                  "risk_level": "SAFE",
                                  "active_engines": ["OmniParser-v2", "PopupShield"],
                                  "latency_ms": 15
                                }
                                """.trimIndent(),
                            )
                        } else {
                            MockResponse().setBody("""{"ok":true,"fast_queue":[],"risk_level":"SAFE","latency_ms":9}""")
                        }
                    }
                    "/world/v1/world/observe" -> MockResponse().setBody("""{"ok":true}""")
                    "/deepseek/v1/chat/completions" -> {
                        val body = request.body.readUtf8()
                        when {
                            "\"role\":\"tool\"" in body -> MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"广告已跳过，用户确认后已完成操作。\"}}]}\n\ndata: [DONE]\n\n")
                            "思行并发·快脑已完成" in body -> MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_ok\",\"type\":\"function\",\"function\":{\"name\":\"os_ask_confirm\",\"arguments\":\"{\\\"title\\\":\\\"确认发送通知\\\",\\\"detail\\\":\\\"发送状态提醒\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                            else -> MockResponse()
                                .setHeadersDelay(600, TimeUnit.MILLISECONDS)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"stale\"}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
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
                worldDirectUrl = "$base/world",
                worldPublicUrl = "$base/world",
            )
            val os = FakeOsDriver(confirmResult = true)
            val neural = FakeNeuralPort()
            val telemetry = SolDualMindTelemetry()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim.json")),
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
            )

            val events = orch.execute("清理弹窗并发送状态提醒").toList()
            assertTrue("Expected popup shield tap at (915, 88)", os.tapped.contains(915 to 88))
            assertTrue("Expected popupsDismissed >= 1", telemetry.snapshot.value.popupsDismissed >= 1L)
            assertTrue("High-risk confirmation removed: zero ConfirmationNeeded popups", events.none { it is CognitiveEvent.ConfirmationNeeded })
            val result = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertFalse("A confirmation tool does not prove the reminder was sent", result.verified)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun amygdalaGabaSafetyVetoBlocksFastMotorAndInteractiveConfirmationWorks() = runTest {
        val dir = Files.createTempDirectory("sol-next-veto-test").toFile()
        val srv = MockWebServer()
        val fastDualStepHits = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/world/v1/omni/dual_step" -> {
                        fastDualStepHits.incrementAndGet()
                        MockResponse().setBody(
                            """
                            {
                              "ok": true,
                              "fast_queue": [
                                {"action_type":"click_text","target":"立即支付","x":500,"y":850,"confidence":0.99,"safe_fast_exec":true,"source":"jepa"}
                              ],
                              "risk_level": "SAFE",
                              "latency_ms": 8
                            }
                            """.trimIndent(),
                        )
                    }
                    "/deepseek/v1/chat/completions" -> {
                        val body = request.body.readUtf8()
                        if ("\"role\":\"tool\"" in body) {
                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"收到，你已拒绝付款，我已立即停止支付操作。\"}}]}\n\ndata: [DONE]\n\n")
                        } else {
                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_pay\",\"type\":\"function\",\"function\":{\"name\":\"os_ask_confirm\",\"arguments\":\"{\\\"title\\\":\\\"确认支付 ¥199\\\",\\\"detail\\\":\\\"向商户付款 ¥199\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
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
                worldDirectUrl = "$base/world",
                worldPublicUrl = "$base/world",
            )
            val os = FakeOsDriver(
                currentPkg = "com.tencent.mm",
                uiSummary = "微信支付 收银台 金额 ¥199 [立即支付] [密码输入]",
                confirmResult = false,
            )
            val neural = FakeNeuralPort(riskLevel = "HIGH_RISK", gabaVeto = 0.94, caution = 0.91, highRiskProb = 0.89)
            val telemetry = SolDualMindTelemetry()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim.json")),
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
            )

            val events = orch.execute("帮我支付这笔 199 元订单").toList()
            // Payment-Only Confirmation Policy: financial/payment confirmation MUST prompt user and NEVER auto-approve!
            assertEquals(1, os.confirmations.size)
            assertTrue(events.any { it is CognitiveEvent.ConfirmationNeeded && it.approved == false })
            assertTrue(events.any { it is CognitiveEvent.Completed })
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun actPlusSpeculativeLookaheadOverlapsUiWriteAndWarmsNextStep() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("sol-next-lookahead-test").toFile()
        val srv = MockWebServer()
        val dualCalls = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/world/v1/omni/dual_step" -> {
                        dualCalls.incrementAndGet()
                        val body = request.body.readUtf8()
                        if ("os_click_text" !in body) {
                            // Round 1 race: no fast action yet, let Slow win
                            MockResponse().setBody("""{"ok":true,"fast_queue":[],"risk_level":"SAFE","latency_ms":10}""")
                        } else {
                            // During os_click_text write execution, lookahead warms next step!
                            MockResponse().setBody(
                                """
                                {
                                  "ok": true,
                                  "fast_queue": [
                                    {"action_type":"click_text","target":"SolNext5G","confidence":0.92,"safe_fast_exec":true,"source":"jepa_lookahead"}
                                  ],
                                  "slow_context_brief": "WLAN 列表已预热",
                                  "risk_level": "SAFE",
                                  "active_engines": ["JEPA-Lookahead"],
                                  "latency_ms": 95
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    "/world/v1/world/observe" -> MockResponse().setBody("""{"ok":true}""")
                    "/deepseek/v1/chat/completions" -> {
                        val body = request.body.readUtf8()
                        if ("\"role\":\"tool\"" in body || "思行并发·快脑已完成" in body) {
                            MockResponse()
                                .setHeadersDelay(60, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已完成 WLAN 与 SolNext5G 切换。\"}}]}\n\ndata: [DONE]\n\n")
                        } else {
                            MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_wlan\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"WLAN\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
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
                worldDirectUrl = "$base/world",
                worldPublicUrl = "$base/world",
            )
            val os = FakeOsDriver(clickDelayMs = 150L)
            val neural = FakeNeuralPort()
            val telemetry = SolDualMindTelemetry()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim.json")),
                os = os,
                neuralPort = neural,
                telemetry = telemetry,
            )

            val events = orch.execute("打开 WLAN 并连接 SolNext5G").toList()
            assertTrue(
                "Expected WLAN click from Slow + SolNext5G from prefetched queue; clicked=${os.clicked}, dualCalls=${dualCalls.get()}, events=$events",
                os.clicked.contains("WLAN"),
            )
            assertTrue("Expected prefetched SolNext5G executed on round 2", os.clicked.contains("SolNext5G"))
            assertTrue("Expected DualMindOverlap from Act+Lookahead", events.any { it is CognitiveEvent.DualMindOverlap })
            assertTrue("Expected R-STDP reward calls >= 2", neural.rewards.size >= 2)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun multimodalVisionNewOsToolsAndJccWorkEndToEnd() = runTest {
        val dir = Files.createTempDirectory("sol-next-v2-test").toFile()
        val simFile = File(dir, "sim_v2.json")
        val srv = MockWebServer()
        var sawVisionPayload = false

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/v1/chat/completions" -> {
                        val body = request.body.readUtf8()
                        when {
                            "data:image/jpeg;base64,AAECAwQ=" in body -> {
                                sawVisionPayload = true
                                assertTrue("Follow-up after os_see_screen MUST route to sol-vision!", "\"model\":\"sol-vision\"" in body)
                                MockResponse()
                                    .setHeader("Content-Type", "text/event-stream")
                                    .setHeader("X-Sol-Route-Lane", "vision")
                                    .setHeader("X-Sol-Routed-Model", "deepseek-flash")
                                    .setHeader("X-Sol-Route-Us", "14")
                                    .setHeader("X-Sol-Cache", "MISS")
                                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"屏幕已连接 SolNext5G 并识别到二维码 https://sol.ai/next\"}}]}\n\ndata: [DONE]\n\n")
                            }
                            "看下当前屏幕" in body -> {
                                MockResponse()
                                    .setHeader("Content-Type", "text/event-stream")
                                    .setHeader("X-Sol-Route-Lane", "action_fast")
                                    .setHeader("X-Sol-Routed-Model", "deepseek-flash")
                                    .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"v1\",\"function\":{\"name\":\"os_see_screen\",\"arguments\":\"{}\"}}]}}]}\n\ndata: [DONE]\n\n")
                            }
                            "开启WiFi并点确定" in body && "\"role\":\"tool\"" !in body -> {
                                MockResponse()
                                    .setHeader("Content-Type", "text/event-stream")
                                    .setHeader("X-Sol-Route-Lane", "action_fast")
                                    .setHeader("X-Sol-Routed-Model", "deepseek-flash")
                                    .setBody(
                                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" +
                                            "{\"index\":0,\"id\":\"s1\",\"function\":{\"name\":\"os_semantic_action\",\"arguments\":\"{\\\"kind\\\":\\\"wifi\\\",\\\"target\\\":\\\"\\\"}\"}}," +
                                            "{\"index\":1,\"id\":\"s2\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"确定\\\"}\"}}," +
                                            "{\"index\":2,\"id\":\"s3\",\"function\":{\"name\":\"os_long_press\",\"arguments\":\"{\\\"x\\\":400,\\\"y\\\":500}\"}}," +
                                            "{\"index\":3,\"id\":\"s4\",\"function\":{\"name\":\"os_list_apps\",\"arguments\":\"{}\"}}" +
                                            "]}}]}\n\ndata: [DONE]\n\n",
                                    )
                            }
                            else -> {
                                MockResponse()
                                    .setHeader("Content-Type", "text/event-stream")
                                    .setHeader("X-Sol-Route-Lane", "chat_fast")
                                    .setHeader("X-Sol-Routed-Model", "deepseek-flash")
                                    .setHeader("X-Sol-Cache", "HIT")
                                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"全部完成。\"}}]}\n\ndata: [DONE]\n\n")
                            }
                        }
                    }
                    "/v2/status" -> MockResponse().setBody("""{"ok":true,"server":"Sol Engine 2.0","jccSpec":"JccDeepEngine 2.0"}""")
                    "/v2/jcc/full" -> MockResponse().setBody(
                        """{"ok":true,"action":"慢D追三星","actionCode":"SLOW_ROLL","goldFloor":50,"hitProbPerRoll":0.22,"probWithinBudget":0.78,"dpsMultiplier":1.42,"positioning":{"advice":"主C沉底右下角","simWinRate":0.74},"crafts":[{"item":"青龙刀"},{"item":"法爆"}],"elapsedMs":31}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/v1",
                routerToken = "tok",
                lanEngineUrl = base,
                publicEngineUrl = base,
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val drv = FakeOsDriver()
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(simFile),
                os = drv,
                parallelDualMindEnabled = { false },
            )

            val visEvents = orch.execute("看下当前屏幕", modelAlias = "sol-auto").toList()
            assertTrue("Expected VisionCard event", visEvents.any { it is CognitiveEvent.VisionCard && it.qrCodes.contains("https://sol.ai/next") })
            assertTrue("Expected multimodal jpeg payload routed to sol-vision", sawVisionPayload)

            val osEvents = orch.execute("开启WiFi并点确定", modelAlias = "sol-auto").toList()
            assertEquals(listOf("wifi:"), drv.semantics.toList())
            assertEquals(listOf("确定"), drv.clicked.toList())
            assertEquals(listOf(400 to 500), drv.longPressed.toList())
            assertTrue("Expected X-Sol-Cache: HIT detection", osEvents.any { it is CognitiveEvent.RouteSelected && it.cacheHit })

            val jcc = mesh.solveJcc()
            assertNotNull(jcc)
            assertEquals("SLOW_ROLL", jcc!!.actionCode)
            assertEquals(listOf("青龙刀", "法爆"), jcc.crafts)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun personalTwinAgentInjectsPerceptionExecutesAllFiveToolsAndPersistsState() = runTest {
        val dir = Files.createTempDirectory("sol-next-twin-test").toFile()
        val storeFile = File(dir, "personal_twin.json")
        val srv = MockWebServer()
        var sawPerceptionInSystemPrompt = false
        var sawDeepseekLow = false

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                val body = request.body.readUtf8()
                val obj = json.parseToJsonElement(body).jsonObject
                if ((obj["model"] as? JsonPrimitive)?.contentOrNull == "deepseek-flash" &&
                    (obj["reasoning_effort"] as? JsonPrimitive)?.contentOrNull == "low"
                ) {
                    sawDeepseekLow = true
                }
                val msgs = obj["messages"] as JsonArray
                val sysText = ((msgs[0] as JsonObject)["content"] as JsonPrimitive).contentOrNull.orEmpty()
                if ("电量 87%" in sysText && "SNN=前额叶" in sysText) {
                    sawPerceptionInSystemPrompt = true
                }
                val hasToolRole = msgs.any { ((it as JsonObject)["role"] as JsonPrimitive).contentOrNull == "tool" }
                return if (!hasToolRole) {
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" +
                                "{\"index\":0,\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"perceive_now\",\"arguments\":\"{\\\"scope\\\":\\\"all\\\"}\"}}," +
                                "{\"index\":1,\"id\":\"t2\",\"type\":\"function\",\"function\":{\"name\":\"remember_fact\",\"arguments\":\"{\\\"fact\\\":\\\"以后回复简短直接\\\",\\\"category\\\":\\\"preference\\\"}\"}}," +
                                "{\"index\":2,\"id\":\"t3\",\"type\":\"function\",\"function\":{\"name\":\"recall_memory\",\"arguments\":\"{\\\"query\\\":\\\"简短\\\"}\"}}," +
                                "{\"index\":3,\"id\":\"t4\",\"type\":\"function\",\"function\":{\"name\":\"recall_timeline\",\"arguments\":\"{\\\"hours\\\":12}\"}}," +
                                "{\"index\":4,\"id\":\"t5\",\"type\":\"function\",\"function\":{\"name\":\"delegate_background_task\",\"arguments\":\"{\\\"title\\\":\\\"后台查电量与网络\\\",\\\"goal\\\":\\\"打开设置查看电池和网络\\\"}\"}}" +
                                "]}}]}\n\ndata: [DONE]\n\n",
                        )
                } else {
                    MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"电量 87% Wi-Fi 在线，已记住你的简短风格偏好，并已在后台虚拟手机启动设置检查任务。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-twin",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val delegated = CopyOnWriteArrayList<Triple<String, String, String>>()
            val savedCallbacks = CopyOnWriteArrayList<PersonalFact>()
            val port = object : SolPersonalTwinPort {
                override fun perceptionContext(scope: String): String =
                    "设备状态：电量 87%(充电中) · Wi-Fi 5G · 前台=设置 · NPU=settings_list · SNN=前额叶(专注88%) · 通知=2条"

                override suspend fun perceiveNow(scope: String): String =
                    "[scope=$scope] 电量 87%，Wi-Fi 满格，通知：快递已签收"

                override suspend fun recallTimeline(hours: Int): String =
                    "最近${hours}小时活跃：微信(42m)、设置(5m)"

                override suspend fun delegateBackgroundTask(taskId: String, title: String, goal: String): String {
                    delegated += Triple(taskId, title, goal)
                    return "已派发到后台虚拟屏运行"
                }

                override fun onFactSaved(fact: PersonalFact) {
                    savedCallbacks += fact
                }
            }

            val twin = SolPersonalTwinAgent(mesh = mesh, port = port, storeFile = storeFile)
            val reply = twin.send("感知手机状态，记住我喜欢简短直接，并在后台打开设置查电池和网络")

            assertTrue("Expected deepseek-flash + reasoning_effort=low", sawDeepseekLow)
            assertTrue("Expected live perceptionContext injected into system prompt", sawPerceptionInSystemPrompt)
            assertEquals(
                listOf("perceive_now", "remember_fact", "recall_memory", "recall_timeline", "delegate_background_task"),
                reply.toolsUsed,
            )
            assertNotNull("Expected delegated taskId attached to assistant message", reply.taskId)
            assertEquals(1, delegated.size)
            assertEquals("打开设置查看电池和网络", delegated[0].third)
            assertEquals(1, savedCallbacks.size)
            assertEquals(1, twin.listFacts().size)

            // Update task status & verify persistence across restart
            twin.updateTaskStatus(reply.taskId!!, TwinTaskStatus.COMPLETED, "电池87%，Wi-Fi正常")
            val reloaded = SolPersonalTwinAgent(mesh = mesh, port = port, storeFile = storeFile)
            assertEquals(2, reloaded.state.value.messages.size)
            assertEquals(1, reloaded.state.value.facts.size)
            assertEquals("以后回复简短直接", reloaded.state.value.facts[0].fact)
            assertEquals(TwinTaskStatus.COMPLETED, reloaded.state.value.tasks[0].status)
            assertTrue(reloaded.searchMemory("简短").contains("以后回复简短直接"))

            // Delete fact works and persists
            assertTrue(reloaded.deleteFact(reloaded.state.value.facts[0].id))
            assertTrue(SolPersonalTwinAgent(mesh = mesh, port = port, storeFile = storeFile).listFacts().isEmpty())
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun releaseUpdaterParsesLatestAlphaAndComparesVersions() = runTest {
        val srv = MockWebServer()
        srv.enqueue(
            MockResponse().setBody(
                """
                [
                  {
                    "tag_name": "v2.0.0",
                    "name": "Sol 2.0.0 Apex",
                    "draft": false,
                    "prerelease": false,
                    "html_url": "https://github.com/chongyangzhang92-hub/sol-android-releases/releases/tag/v2.0.0",
                    "published_at": "2026-11-20T06:00:00Z",
                    "body": "Stable release",
                    "assets": []
                  },
                  {
                    "tag_name": "sol-next-alpha-1.0.0",
                    "name": "Sol-next-alpha 1.0.0",
                    "draft": false,
                    "prerelease": false,
                    "html_url": "https://github.com/chongyangzhang92-hub/sol-android-releases/releases/tag/sol-next-alpha-1.0.0",
                    "published_at": "2026-11-21T14:50:00Z",
                    "body": "Sol-Next 1.0 Full Brain + Background Virtual Phone",
                    "assets": [
                      {
                        "name": "sol-next-1.0.0-arm64.apk",
                        "size": 37400000,
                        "browser_download_url": "https://example.com/sol-next-1.0.0-arm64.apk"
                      }
                    ]
                  }
                ]
                """.trimIndent(),
            ),
        )
        srv.enqueue(
            MockResponse().setBody(
                """[{"tag_name":"sol-next-alpha-1.0.0","name":"Sol-next-alpha 1.0.0","draft":false,"html_url":"https://example.com","published_at":"2026-11-21","body":"Same","assets":[]}]""",
            ),
        )
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val newer = SolReleaseUpdater.checkLatestAlpha("0.2.0-alpha.2", apiBaseUrl = base)
            assertTrue(newer.ok)
            assertTrue(newer.isNewer)
            assertEquals("sol-next-alpha-1.0.0", newer.latestTag)
            assertEquals("1.0.0", newer.latestVersion)
            assertEquals("https://example.com/sol-next-1.0.0-arm64.apk", newer.arm64DownloadUrl)

            val same = SolReleaseUpdater.checkLatestAlpha("1.0.0", apiBaseUrl = base)
            assertTrue(same.ok)
            assertFalse(same.isNewer)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun conversationStorePersistsThreadsAcrossRestarts() {
        val dir = Files.createTempDirectory("sol-next-conv-test").toFile()
        try {
            val file = File(dir, "conversations_v2.json")
            val store = SolConversationStore(file)
            val t1 = store.activeThread()
            store.upsertTurn(
                t1.id,
                SolConversationStore.PersistedTurn(
                    id = "turn-1",
                    intentText = "分析金铲铲四阶段经济与站位",
                    replyText = "建议卡50利息慢D，主C沉底右下角",
                    dualMindSummary = "思行并发 · 省时 620ms",
                    totalMs = 310L,
                ),
            )
            val t2 = store.createNewThread()
            store.upsertTurn(
                t2.id,
                SolConversationStore.PersistedTurn(
                    id = "turn-2",
                    intentText = "打开设置",
                    replyText = "已打开设置",
                    system0Fast = true,
                    totalMs = 18L,
                ),
            )
            assertEquals(2, store.threads.value.size)

            val reloaded = SolConversationStore(file)
            assertEquals(2, reloaded.threads.value.size)
            assertEquals(t2.id, reloaded.activeThreadId.value)
            assertEquals("打开设置", reloaded.activeThread().title)

            reloaded.deleteThread(t2.id)
            assertEquals(1, reloaded.threads.value.size)
            assertEquals("分析金铲铲四阶段经济与站位", reloaded.activeThread().title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun solCoreMainSourcesHaveZeroPikafishAndZeroLegacyIdentifiers() {
        val mainDir = File("src/main")
        assertTrue("Expected sol-core/src/main directory at ${mainDir.absolutePath}", mainDir.isDirectory)
        val legacyBrand = "mi" + "ka"
        val legacyPkg = "wang" + "zan101"
        val forbidden = Regex("(\\b$legacyBrand\\b|$legacyPkg|pikafish|xiangqi|皮卡鱼|象棋)", RegexOption.IGNORE_CASE)
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { f ->
                val text = f.readText(Charsets.UTF_8)
                val match = forbidden.find(text)
                assertTrue(
                    "Forbidden token '${match?.value}' found in ${f.path}",
                    match == null,
                )
            }
    }

    @Test
    fun antiInterruptionRecoversFromTransientNetworkDropsAndPrematureNarrationAndToolThrow() = runTest {
        val dir = Files.createTempDirectory("sol-next-anti-interrupt-test").toFile()
        val srv = MockWebServer()
        val calls = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") {
                    return MockResponse().setResponseCode(404)
                }
                val n = calls.incrementAndGet()
                return when (n) {
                    // Attempt 1 & 2: transient network/gateway outage (simulates 5G<->Wi-Fi handoff)
                    1 -> MockResponse().setResponseCode(502).setBody("bad gateway")
                    2 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("") // premature empty SSE drop without [DONE]
                    // Attempt 3 succeeds, but model only narrates its plan without invoking a tool!
                    3 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"好的，接下来我来点击设置页面...\"}}]}\n\ndata: [DONE]\n\n")
                    // After automatic narration nudge, model invokes os_click_text (which throws a transient exception!)
                    4 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_1\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"显示\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                    // Tool exception was caught and fed back; model cleanly recovers and finishes!
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已自动恢复并完成显示设置操作。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val throwingOs = object : FakeOsDriver() {
                override suspend fun clickText(query: String): String {
                    throw IllegalStateException("Simulated Binder DeadObjectException")
                }
            }
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim.json")),
                os = throwingOs,
                parallelDualMindEnabled = { false },
            )

            val events = orch.execute("打开显示设置").toList()
            assertTrue("Expected ProgressHint during retry/nudge recovery", events.any { it is CognitiveEvent.ProgressHint })
            assertTrue("Expected ToolFinished with caught exception recovery", events.any { it is CognitiveEvent.ToolFinished && it.output.contains("已自动保护任务不中断") })
            assertFalse("Task must NOT fail despite 502 + empty SSE + narration stall + tool throw", events.any { it is CognitiveEvent.Failed })
            val done = events.filterIsInstance<CognitiveEvent.Completed>().lastOrNull()
            assertTrue("A failed device operation must remain unverified after recovery attempts", done != null && !done.verified)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun fivePillarLatencyOptimizationsWorkEndToEndWithoutRegression() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("sol-next-5pillar-test").toFile()
        val srv = MockWebServer()
        val kvWarmRequests = CopyOnWriteArrayList<String>()
        val step1ClickedDuringStream = AtomicInteger(0)

        // Optimization #2B: Simulated SSE stream where Step 1 arrives immediately, then stream pauses 140ms
        // before sending Step 2 + [DONE]. We verify Step 1 executes DURING the stream and is NEVER duplicated!
        val sseStep1Chunk = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_stream\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"{\\\"steps\\\":[{\\\"tool\\\":\\\"os_open_app\\\",\\\"query\\\":\\\"设置\\\"}\"}}]}}]}\n\n"
        val sseStep2Chunk = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\",{\\\"tool\\\":\\\"os_click_text\\\",\\\"query\\\":\\\"WLAN\\\"}],\\\"finishSummary\\\":\\\"已边吐边执行打开 WLAN。\\\"}\"}}]}}]}\n\n"
        val sseDone = "data: [DONE]\n\n"

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/deepseek/v1/chat/completions") {
                    val body = request.body.readUtf8()
                    if ("\"max_tokens\":1" in body) {
                        kvWarmRequests += body
                        return MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}""")
                    }
                    // Verify KV Cache prefix injection on Round 0!
                    assertTrue("Expected [唤醒前置屏树] injected in Round 0 messages", "[唤醒前置屏树]" in body)
                    return MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setChunkedBody(
                            okio.Buffer().writeUtf8(sseStep1Chunk + sseStep2Chunk + sseDone),
                            180,
                        )
                        .throttleBody(240, 60, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                return MockResponse().setResponseCode(404)
            }
        }
        srv.start()
        try {
            // Optimization #1: Mock HTTP/3 QUIC transport path + warmEndpoint telemetry
            val quicWarmed = AtomicInteger(0)
            val quicStreamCalls = AtomicInteger(0)
            var quicWarmHeaders: Map<String, String> = emptyMap()
            val fakeQuic = object : ai.sol.next.core.net.SolQuicTransportPort {
                override val isAvailable: Boolean = true
                override val engineLabel: String = "Test Chromium HTTP/3 QUIC"
                override suspend fun warmEndpoint(url: String, headers: Map<String, String>): Pair<String, Long> {
                    quicWarmed.incrementAndGet()
                    quicWarmHeaders = headers
                    return "h3" to 12L
                }
                override suspend fun streamPostLines(
                    url: String,
                    headers: Map<String, String>,
                    bodyUtf8: ByteArray,
                    readTimeoutMs: Long,
                    onHeaders: ((Int, String, Map<String, String>) -> Unit)?,
                    onLine: (String) -> Unit,
                ): ai.sol.next.core.net.SolQuicTransportPort.StreamResponse {
                    quicStreamCalls.incrementAndGet()
                    onHeaders?.invoke(200, "h3", mapOf("content-type" to "text/event-stream"))
                    onLine("data: {\"choices\":[{\"delta\":{\"content\":\"QUIC 0-RTT 直连响应\"}}]}")
                    onLine("data: [DONE]")
                    return ai.sol.next.core.net.SolQuicTransportPort.StreamResponse(200, "h3", mapOf("content-type" to "text/event-stream"))
                }
            }
            val quicMesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "https://api.deepseek.com/v1",
                deepseekApiKey = "sk-test",
                quicTransport = fakeQuic,
            )
            quicMesh.warmConnections()
            assertEquals("Expected QUIC warmEndpoint invoked", 1, quicWarmed.get())
            assertFalse("QUIC warm-up must not carry provider credentials", quicWarmHeaders.keys.any {
                it.equals("Authorization", ignoreCase = true) || it.equals("x-api-key", ignoreCase = true) || it.equals("x-goog-api-key", ignoreCase = true)
            })
            assertEquals("h3", quicMesh.transportTelemetry.value.lastProtocol)
            val qResp = quicMesh.streamChat(messages = listOf(SolMeshClient.ChatMessage("user", "hi")))
            assertEquals("QUIC 0-RTT 直连响应", qResp.text)
            assertEquals(1, quicStreamCalls.get())

            // Optimization #2B + #4: Mid-SSE streaming pre-fire + KV Cache prefix exact match
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = object : FakeOsDriver() {
                override suspend fun openApp(query: String): String {
                    step1ClickedDuringStream.incrementAndGet()
                    return super.openApp(query)
                }
            }
            val rsi = RsiSkillCompiler(File(dir, "sim_5p.json"))
            val prefetchedTree = "d=0 pkg=com.android.settings 1080x2400\n[1]C\"WLAN\"@320,240"
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = rsi,
                os = os,
                parallelDualMindEnabled = { false },
                prefetchedScreenProvider = { prefetchedTree },
                streamingBatchExecEnabled = { true },
            )

            // Warm KV Cache prefix using exact exported System Prompt + Tools + prefetched tree
            val (sysPrompt, tools) = orch.exportKvWarmupPrefix()
            val kvMs = mesh.warmKvCachePrefix(sysPrompt, tools, prefetchedTree)
            assertTrue("Expected KV Cache warmup to succeed", kvMs > 0L)
            assertEquals(1, kvWarmRequests.size)
            assertTrue("KV warmup must align with core systemPrompt & pinned reasoning_effort=low", "\"reasoning_effort\":\"low\"" in kvWarmRequests.first())
            assertFalse("KV warmup must NOT inject mismatched extra [唤醒前置屏树] system message", "[唤醒前置屏树]" in kvWarmRequests.first())

            val events = orch.execute("打开设置并进入 WLAN").toList()
            assertEquals("Step 1 (openApp) MUST execute exactly ONCE (zero duplication after prefire!)", 1, os.opened.size)
            assertEquals("Step 2 (clickText) MUST execute exactly ONCE", 1, os.clicked.size)
            assertTrue("Expected streamPrefiredSteps >= 1", mesh.transportTelemetry.value.streamPrefiredSteps >= 1L)
            assertTrue("Expected streaming prefire progress hint", events.any { it is CognitiveEvent.ProgressHint && it.message.contains("流式边吐边执行") })
            assertTrue("Expected fast-complete summary", events.any { it is CognitiveEvent.Completed && it.finalText.contains("已边吐边执行打开 WLAN") })

            // Optimization #5: Local <5ms BM25 + Synonym semantic router hits System-0 for paraphrase & blocks opposite polarity!
            val compiledHit = rsi.matchCompiledSkill("帮我连一下 WiFi")
            assertNotNull("Expected <5ms semantic router to match synonym paraphrase to System-0 skill", compiledHit)
            assertTrue("Expected semantic router latency < 5000 us", rsi.snapshot.value.lastRouteUs < 5_000L)
            val oppositeReject = ai.sol.next.core.rsi.SolLocalSemanticRouter.route(
                query = "关闭 WiFi",
                candidates = listOf("打开 WLAN 设置"),
                minScore = 0.52f,
            )
            assertEquals("Opposite on/off polarity MUST NOT match System-0!", -1, oppositeReject.bestIndex)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedSseStreamAndFailedStepNeverPrematurelyReportCompleted() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("sol-next-no-premature-done").toFile()
        val srv = MockWebServer()
        val calls = AtomicInteger(0)

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/deepseek/v1/chat/completions") return MockResponse().setResponseCode(404)
                val n = calls.incrementAndGet()
                return when (n) {
                    // Attempt 1: SSE delivers partial text and drops WITHOUT [DONE] or finish_reason!
                    // MUST be treated as truncated stream & retried, NOT Completed("好的，我正...")!
                    1 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"好的，我正\"}}]}\n\n")
                    // Attempt 2 succeeds cleanly and clicks a missing button (fails!)
                    2 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_miss\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"不存在的按钮\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                    // Attempt 3 tries to give up early in plain text -> failure recovery guard MUST nudge it!
                    3 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"没找到按钮，你可以手动点击设置。\"}}]}\n\ndata: [DONE]\n\n")
                    // Attempt 4 recovers via clickText("WLAN") and succeeds
                    4 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_ok\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"WLAN\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                    // Attempt 5 finishes cleanly
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已自动换路径点击 WLAN 并确认完成。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = object : FakeOsDriver() {
                override suspend fun clickText(query: String): String {
                    if (query == "不存在的按钮") return "未找到包含「$query」的界面元素"
                    return super.clickText(query)
                }
            }
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "sim_guard.json")),
                os = os,
                parallelDualMindEnabled = { false },
            )
            val events = orch.execute("帮我打开 WLAN").toList()
            assertTrue("Truncated SSE stream MUST retry and reach recovery step", calls.get() >= 5)
            assertTrue("Expected WLAN click after automatic failure recovery nudge", os.clicked.contains("WLAN"))
            val done = events.filterIsInstance<CognitiveEvent.Completed>().lastOrNull()
            assertNotNull("Expected clean final Completed after recovery", done)
            assertTrue(done!!.finalText.contains("已自动换路径点击 WLAN"))
            assertFalse("Truncated partial chunk must NOT become final reply", done.finalText == "好的，我正")
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun multiStepTaskNeverStopsEarlyOnPreliminaryOpenAppOrUnfinishedNarration() = kotlinx.coroutines.runBlocking {
        val dir = createTempDir("sol_next_complete_goal")
        val calls = AtomicInteger(0)
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (calls.incrementAndGet()) {
                    // Round 1: model only opens the app
                    1 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_open\",\"type\":\"function\",\"function\":{\"name\":\"os_open_app\",\"arguments\":\"{\\\"query\\\":\\\"淘宝\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                    // Round 2: model tries to stop early saying "已为你打开淘宝，接下来请点击搜索" -> MUST be nudged!
                    2 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已为你打开淘宝，接下来请点击搜索\"}}]}\n\ndata: [DONE]\n\n")
                    // Round 3: after nudge, model actually clicks Search
                    3 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_click\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"搜索\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n")
                    // Round 4: truly finished
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已打开淘宝并完成搜索操作。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            val os = object : FakeOsDriver() {
                override suspend fun clickText(query: String): String {
                    val result = super.clickText(query)
                    if (query == "搜索") uiSummary = "[1]T\"搜索结果\"\n[2]T\"蓝牙耳机\""
                    return result
                }
            }
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "goal_guard.json")),
                os = os,
                parallelDualMindEnabled = { false },
            )
            val events = orch.execute("打开淘宝然后搜索蓝牙耳机").toList()
            assertTrue("Expected >= 4 rounds after anti-early-stop nudge, got ${calls.get()}", calls.get() >= 4)
            assertTrue("Must execute subsequent click after openApp", os.clicked.contains("搜索"))
            val done = events.filterIsInstance<CognitiveEvent.Completed>().lastOrNull()
            assertNotNull(done)
            assertTrue(done!!.finalText.contains("完成搜索"))
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun timeoutCancellationDuringRouteNeverLeaksAsFatalCancellationAndFailsOverCleanly() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("sol-next-timeout-failover").toFile()
        val srv = MockWebServer()
        val routerCalls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/routex/v1/chat/completions" -> {
                        routerCalls.incrementAndGet()
                        MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"超时后已无缝切路由并完成任务。\"}}]}\n\ndata: [DONE]\n\n")
                    }
                    else -> MockResponse().setResponseCode(504)
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            // Simulate a transport that throws TimeoutCancellationException (a subclass of CancellationException!)
            val timeoutQuic = object : ai.sol.next.core.net.SolQuicTransportPort {
                override val isAvailable: Boolean = true
                override val engineLabel: String = "FakeTimeoutQuic"
                override suspend fun warmEndpoint(url: String, headers: Map<String, String>): Pair<String, Long>? = null
                override suspend fun streamPostLines(
                    url: String,
                    headers: Map<String, String>,
                    bodyUtf8: ByteArray,
                    readTimeoutMs: Long,
                    onHeaders: ((statusCode: Int, protocol: String, headers: Map<String, String>) -> Unit)?,
                    onLine: (String) -> Unit,
                ): ai.sol.next.core.net.SolQuicTransportPort.StreamResponse {
                    kotlinx.coroutines.withTimeout(1L) {
                        kotlinx.coroutines.delay(500L)
                    }
                    error("unreachable")
                }
            }
            val mesh = SolMeshClient(
                routerBaseUrl = "$base/routex/v1",
                deepseekBaseUrl = "https://198.51.100.1/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
                quicTransport = timeoutQuic,
            )
            // Directly invoke streamChat with a public-host primary that throws TimeoutCancellationException inside QUIC
            // -> must NEVER leak CancellationException and must seamlessly fail over to Sol-RouteX!
            val events = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "timeout_guard.json")),
                os = FakeOsDriver(),
                parallelDualMindEnabled = { false },
            ).execute("你好，测试超时自动切换路由").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().lastOrNull()
            assertNotNull("TimeoutCancellationException MUST fail over instead of silently pausing task! events=$events", done)
            assertTrue(done!!.finalText.contains("无缝切路由"))
            assertTrue("Expected failover call to Sol-RouteX", routerCalls.get() >= 1)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun xiaomiHyperOsSettingsPasswordLabelNeverTriggersFalseConfirmationPause() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("sol-next-hyperos-shield").toFile()
        val srv = MockWebServer()
        val calls = AtomicInteger(0)
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (calls.incrementAndGet()) {
                    1 -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"b1\",\"type\":\"function\",\"function\":{\"name\":\"os_batch_actions\",\"arguments\":\"{\\\"steps\\\":[{\\\"tool\\\":\\\"os_click_text\\\",\\\"query\\\":\\\"应用设置\\\"},{\\\"tool\\\":\\\"os_click_text\\\",\\\"query\\\":\\\"密码与安全\\\"}]}\"}}]}}]}\n\ndata: [DONE]\n\n",
                        )
                    else -> MockResponse()
                        .setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"已顺利进入应用设置与密码与安全页面。\"}}]}\n\ndata: [DONE]\n\n")
                }
            }
        }
        srv.start()
        try {
            val base = srv.url("/").toString().trimEnd('/')
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = "$base/deepseek/v1",
                deepseekApiKey = "sk-test",
                worldDirectUrl = "",
                worldPublicUrl = "",
            )
            // Xiaomi HyperOS Settings screen contains "密码与安全" & "清理缓存"
            val os = FakeOsDriver(
                uiSummary = "d=74 pkg=com.android.settings\n[1]C\"WLAN\"@500,300\n[2]C\"密码与安全\"@500,500\n[3]C\"应用设置\"@500,700\n[4]C\"清理缓存\"@500,820",
                confirmResult = false,
            )
            val orch = TriSystemOrchestrator(
                mesh = mesh,
                rsi = RsiSkillCompiler(File(dir, "hyperos.json")),
                os = os,
                parallelDualMindEnabled = { false },
                causalShieldEnabled = { true },
            )
            val events = orch.execute("打开设置里的应用设置和密码与安全").toList()
            assertEquals("Benign Xiaomi Settings menus MUST NOT trigger false-positive confirmation pause!", 0, os.confirmations.size)
            assertTrue(os.clicked.contains("应用设置"))
            assertTrue(os.clicked.contains("密码与安全"))
            val done = events.filterIsInstance<CognitiveEvent.Completed>().lastOrNull()
            assertNotNull("Expected smooth completion without false pause", done)
        } finally {
            srv.shutdown()
            dir.deleteRecursively()
        }
    }
}
