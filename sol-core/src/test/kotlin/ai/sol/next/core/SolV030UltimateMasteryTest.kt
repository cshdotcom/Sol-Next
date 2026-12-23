package ai.sol.next.core

import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolReleaseUpdater
import ai.sol.next.core.net.SolUniversalModelAdapter
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression suite locking in Sol Next v0.3.0 (Build 1006) ultimate mastery guarantees:
 * 1. Turn-2+ user goal preservation & immutable KV-cache prefix (zero amnesia).
 * 2. Pure-text model native UI path skips JPEG capture & image_url overhead.
 * 3. Multi-pass HTTP 400 capability self-healer (`max_completion_tokens` + Prompt-Guided JSON tools).
 * 4. Vendor gateway URL normalization + streaming `<think>` splitter.
 * 5. In-place `v0.3.0` (`versionCode` 1005 -> 1006) OTA update detection.
 */
class SolV030UltimateMasteryTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun sseToolCall(id: String, name: String, argsJson: String): String {
        val escaped = argsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escaped"}}]}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
    }

    @Test
    fun turnTwoPreservesOriginalUserGoalAndImmutableKvPrefix() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_1", "ui_click", """{"id":1}"""),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_2", "ui_click", """{"id":2}"""),
            ),
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                sseToolCall("tc_3", "task_finish", """{"status":"done","summary":"已进入系统设置并打开蓝牙开关页面","evidence":"蓝牙页已打开"}"""),
            ),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val rsi = RsiSkillCompiler(File.createTempFile("rsi_v030_kv", ".json"))
            var stage = 0
            val imageRequestedFlags = mutableListOf<Boolean>()
            val encodeRequestedFlags = mutableListOf<Boolean>()
            val fakeOs = object : OsDriverPort {
                override fun isConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun readUiGraphSummary() = "pkg=com.android.settings"
                override suspend fun tap(xNorm: Int, yNorm: Int) = "ok"
                override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
                override suspend fun openApp(query: String) = "ok"
                override suspend fun globalAction(action: String) = "ok"
                override suspend fun captureGroundedSnapshot(includeAnnotatedImage: Boolean): UiSnapshot =
                    captureGroundedSnapshot(includeAnnotatedImage, includeAnnotatedImage)

                override suspend fun captureGroundedSnapshot(
                    includeAnnotatedImage: Boolean,
                    encodeImage: Boolean,
                ): UiSnapshot {
                    imageRequestedFlags += includeAnnotatedImage
                    encodeRequestedFlags += encodeImage
                    return when (stage) {
                        0 -> UiSnapshot(
                            snapshotId = 1L,
                            pkg = "com.android.settings",
                            activity = "SettingsHome",
                            structuralHash = "h0",
                            elements = listOf(
                                UiElement(1, "btn", "连接与共享", bounds = UiBounds(40, 120, 900, 200), clickable = true),
                                UiElement(2, "btn", "WLAN", bounds = UiBounds(40, 220, 900, 300), clickable = true),
                                UiElement(3, "btn", "声音与振动", bounds = UiBounds(40, 320, 900, 400), clickable = true),
                                UiElement(4, "btn", "显示与亮度", bounds = UiBounds(40, 420, 900, 500), clickable = true),
                                UiElement(5, "btn", "电池与性能", bounds = UiBounds(40, 520, 900, 600), clickable = true),
                                UiElement(6, "btn", "存储空间", bounds = UiBounds(40, 620, 900, 700), clickable = true),
                            ),
                        )
                        1 -> UiSnapshot(
                            snapshotId = 2L,
                            pkg = "com.android.settings",
                            activity = "Connectivity",
                            structuralHash = "h1",
                            elements = listOf(
                                UiElement(1, "btn", "返回", bounds = UiBounds(20, 40, 120, 100), clickable = true),
                                UiElement(2, "btn", "蓝牙", bounds = UiBounds(40, 140, 900, 220), clickable = true),
                                UiElement(3, "btn", "NFC", bounds = UiBounds(40, 240, 900, 320), clickable = true),
                                UiElement(4, "btn", "投屏", bounds = UiBounds(40, 340, 900, 420), clickable = true),
                                UiElement(5, "btn", "打印", bounds = UiBounds(40, 440, 900, 520), clickable = true),
                                UiElement(6, "btn", "个人热点", bounds = UiBounds(40, 540, 900, 620), clickable = true),
                            ),
                        )
                        else -> UiSnapshot(
                            snapshotId = 3L,
                            pkg = "com.android.settings",
                            activity = "Bluetooth",
                            structuralHash = "h2",
                            elements = listOf(
                                UiElement(1, "btn", "返回", bounds = UiBounds(20, 40, 120, 100), clickable = true),
                                UiElement(2, "text", "蓝牙", bounds = UiBounds(140, 40, 400, 100)),
                                UiElement(3, "switch", "蓝牙已开启", bounds = UiBounds(40, 160, 900, 240), clickable = true, checked = true),
                                UiElement(4, "btn", "设备名称", bounds = UiBounds(40, 260, 900, 340), clickable = true),
                                UiElement(5, "btn", "配对新设备", bounds = UiBounds(40, 360, 900, 440), clickable = true),
                                UiElement(6, "btn", "高级设置", bounds = UiBounds(40, 460, 900, 540), clickable = true),
                            ),
                        )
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
                    stage++
                    return GroundedActionResult(ok = true, summary = "✓ 点击成功 #$id")
                }
            }

            val goal = "帮我打开设置里的蓝牙页面确认蓝牙开关"
            val agent = SolGroundedAgent(mesh, rsi, fakeOs)
            val events = agent.execute(goal, modelAlias = "moonshot-v1-8k").toList()
            val done = events.filterIsInstance<CognitiveEvent.Completed>().single()
            assertTrue("Task should finish verified", done.verified)
            assertEquals("Exactly 3 LLM rounds expected", 3, server.requestCount)

            // Inspect all 3 captured HTTP bodies: messages[0] (system) and messages[1] (initial goal) MUST stay immutable!
            val bodies = List(3) { json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject }
            val sys0 = bodies[0]["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
            val user0 = bodies[0]["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonPrimitive.content
            assertTrue("Turn 1 user message must contain original goal", user0.contains(goal))
            for (turnIdx in 1..2) {
                val msgs = bodies[turnIdx]["messages"]!!.jsonArray
                assertEquals("KV-cache system prompt must remain identical on Turn ${turnIdx + 1}", sys0, msgs[0].jsonObject["content"]!!.jsonPrimitive.content)
                assertEquals("Turn ${turnIdx + 1} must preserve Turn 1 user goal verbatim (no amnesia!)", user0, msgs[1].jsonObject["content"]!!.jsonPrimitive.content)
                assertFalse("Pure-text moonshot-v1-8k must not attach image_url on native UI", bodies[turnIdx].toString().contains("image_url"))
            }
            assertTrue("Pure-text moonshot-v1-8k must skip JPEG image capture on native UI", imageRequestedFlags.all { !it })
            assertTrue("Pure-text moonshot-v1-8k must skip base64 image encoding on native UI", encodeRequestedFlags.all { !it })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun http400FourPassSelfHealerFixesMaxCompletionTokensAndPromptGuidedTools() = runBlocking {
        val server = MockWebServer()
        // Pass 1 fails with OpenAI o-series/GPT-5 style max_tokens rejection -> must flip to max_completion_tokens
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead."}}"""),
        )
        // Pass 2 fails with tool-calling unsupported -> must disable native tools & inject Prompt-Guided JSON protocol
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"This model does not support tools or function calling."}}"""),
        )
        // Pass 3 succeeds returning a Prompt-Guided <tool_call> block wrapped in <think> reasoning
        val textReply = "<think>我先点击2号按钮</think><tool_call>{\"name\":\"ui_click\",\"arguments\":{\"id\":2}}</tool_call>"
        val escapedReply = textReply.replace("\\", "\\\\").replace("\"", "\\\"")
        val okSse = buildString {
            append("""data: {"choices":[{"delta":{"content":"$escapedReply"}}]}""" + "\n\n")
            append("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n")
            append("data: [DONE]\n\n")
        }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(okSse))
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "test-key",
            )
            val tools: JsonArray = buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", "ui_click")
                                put("description", "click element")
                                put("parameters", buildJsonObject { put("type", "object") })
                            },
                        )
                    },
                )
            }
            val visibleStream = StringBuilder()
            val res = mesh.streamChat(
                modelAlias = "custom-strict-model",
                messages = listOf(
                    SolMeshClient.ChatMessage("system", "You are an OS agent."),
                    SolMeshClient.ChatMessage("user", "Click #2"),
                ),
                toolsJson = tools,
                maxTokens = 1024,
                onToken = { visibleStream.append(it) },
            )
            assertEquals("Expected 3 HTTP attempts (2 healed 400s + 1 success)", 3, server.requestCount)
            val req1 = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val req2 = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val req3 = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

            assertTrue("Attempt 1 sends max_tokens", req1.containsKey("max_tokens"))
            assertTrue("Attempt 2 flipped to max_completion_tokens (not dropped!)", req2.containsKey("max_completion_tokens"))
            assertFalse("Attempt 2 no longer sends max_tokens", req2.containsKey("max_tokens"))
            assertFalse("Attempt 3 drops native tools field after tools-unsupported 400", req3.containsKey("tools"))
            assertTrue("Attempt 3 injects prompt-guided tool schema", req3.toString().contains("<tool_call>"))
            assertFalse("Streamed visible text must never leak <think> reasoning", visibleStream.toString().contains("我先点击2号按钮"))
            assertEquals("Prompt-guided <tool_call> must parse into native ToolCall", 1, res.toolCalls.size)
            assertEquals("ui_click", res.toolCalls[0].name)
            assertTrue("Tool arguments must preserve id=2", res.toolCalls[0].argumentsJson.contains("2"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun gatewayNormalizationAndThinkSplitterHandleVendorUrlsAndChunkedTags() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            SolProviderGateway.normalizeGatewayBaseUrl("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://dashscope.aliyuncs.com"),
        )
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/v3",
            SolProviderGateway.normalizeGatewayBaseUrl("https://ark.cn-beijing.volces.com"),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4",
            SolProviderGateway.normalizeGatewayBaseUrl("https://open.bigmodel.cn"),
        )

        val splitter = SolUniversalModelAdapter.ThinkTagStreamSplitter()
        val vis = StringBuilder()
        val th = StringBuilder()
        val chunks = listOf("前言<thi", "nk>这是内部", "思考步骤</th", "ink>最终结论！")
        for (c in chunks) {
            splitter.feed(c, onVisible = { vis.append(it) }, onThinking = { th.append(it) })
        }
        splitter.flush(onVisible = { vis.append(it) }, onThinking = { th.append(it) })
        assertEquals("前言最终结论！", vis.toString())
        assertEquals("这是内部思考步骤", th.toString())
    }

    @Test
    fun inPlaceV030Build1006OtaDetectionWorksAcrossJsonAndReleaseBody() {
        assertTrue(
            "Same versionName 0.3.0 with versionCode 1006 > 1005 MUST trigger in-place OTA",
            SolReleaseUpdater.isReleaseNewer("0.3.0", "0.3.0", latestVersionCode = 1006, currentVersionCode = 1005),
        )
        assertFalse(
            "Same versionName 0.3.0 with versionCode 1005 == 1005 must NOT re-trigger",
            SolReleaseUpdater.isReleaseNewer("0.3.0", "0.3.0", latestVersionCode = 1005, currentVersionCode = 1005),
        )
        val jsonObj = buildJsonObject { put("versionCode", 1006) }
        assertEquals(1006, SolReleaseUpdater.extractVersionCode(jsonObj))
        val emptyObj = JsonObject(emptyMap())
        val ghBody = "## Sol Next v0.3.0\n\n极致流畅升级。\n\n<!-- version_code: 1006 -->\n"
        assertEquals(1006, SolReleaseUpdater.extractVersionCode(emptyObj, ghBody))

        val ghBody1011 = "# Sol Next v0.3.1\n\n- 修复 GKD 规则导入后不生效的问题。\n\n<!-- versionCode: 1011 -->\n"
        assertEquals(1011, SolReleaseUpdater.extractVersionCode(emptyObj, ghBody1011))
        val formatted1011 = SolReleaseUpdater.formatReleaseNotes(ghBody1011)
        assertFalse("Hidden HTML versionCode comment must be stripped from visible notes", formatted1011.contains("1011"))

        val ghWithoutVc = SolReleaseUpdater.UpdateInfo(
            ok = true,
            currentVersion = "0.3.1",
            latestVersion = "0.3.1",
            isNewer = false,
            latestVersionCode = 0,
        )
        val vpsWithVc = SolReleaseUpdater.UpdateInfo(
            ok = true,
            currentVersion = "0.3.1",
            latestVersion = "0.3.1",
            isNewer = true,
            latestVersionCode = 1011,
        )
        assertTrue(
            "VPS latest.json carrying newer versionCode MUST beat GitHub API lacking versionCode on same versionName",
            SolReleaseUpdater.compareReleases(vpsWithVc, ghWithoutVc) > 0,
        )
    }
}
