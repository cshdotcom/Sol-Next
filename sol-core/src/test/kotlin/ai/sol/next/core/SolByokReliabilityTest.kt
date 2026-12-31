package ai.sol.next.core

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Public Zero-Key APK + BYOK reliability contract:
 *  - no key -> clear permanent MissingApiKeyException (never a misleading router/GB10 error, never retried)
 *  - a key/baseUrl/model saved at runtime is used by the very next request (no restart)
 *  - text-only models never receive image parts (and never an empty user turn)
 *  - provider errors map to short actionable Chinese sentences
 */
class SolByokReliabilityTest {

    private class LiveConfig {
        @Volatile var key: String = ""
        @Volatile var base: String = ""
        @Volatile var model: String = ""
    }

    private fun publicEditionMesh(cfg: LiveConfig, builtIn: Boolean = false) = SolMeshClient(
        routerBaseUrl = "",
        routerToken = "",
        lanEngineUrl = "",
        publicEngineUrl = "",
        deepseekBaseUrl = "https://api.deepseek.com/v1",
        deepseekApiKey = "",
        worldDirectUrl = "",
        worldPublicUrl = "",
        gb10VllmUrl = "",
        primaryBaseUrlProvider = { if (cfg.key.isNotBlank()) cfg.base else "https://api.deepseek.com/v1" },
        primaryApiKeyProvider = { cfg.key },
        primaryModelProvider = { cfg.model.ifBlank { SolMeshClient.DEFAULT_MODEL } },
        isUsingBuiltInDeepSeekKeyProvider = { builtIn },
    )

    private fun okJson(text: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":"$text"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2}}""")

    @Test
    fun publicEditionWithoutKeyFailsFastWithActionableMissingKeyError() = runBlocking {
        val mesh = publicEditionMesh(LiveConfig())
        assertFalse(mesh.hasUsableChatEndpoint())
        try {
            mesh.quickChat("sys", "你好")
            fail("expected MissingApiKeyException")
        } catch (e: SolMeshClient.MissingApiKeyException) {
            assertTrue(SolMeshClient.isPermanentRequestFailure(e))
            assertTrue(SolMeshClient.isMissingApiKey(e))
            assertEquals(SolMeshClient.MISSING_API_KEY_MESSAGE, SolMeshClient.friendlyErrorMessage(e))
            assertTrue(SolMeshClient.isPermanentFailureMessage(e.message.orEmpty()))
        }
    }

    @Test
    fun byokConfigSavedAtRuntimeIsUsedByTheVeryNextRequestWithoutRestart() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        val auths = CopyOnWriteArrayList<String>()
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                auths += request.getHeader("Authorization").orEmpty()
                return okJson("收到")
            }
        }
        srv.start()
        try {
            val cfg = LiveConfig()
            val mesh = publicEditionMesh(cfg)
            assertFalse(mesh.hasUsableChatEndpoint())

            // The selected ID, including the provider namespace or local tag, must reach the wire.
            cfg.key = "sk-user-first-key-0000000000"
            cfg.base = srv.url("/v1").toString().trimEnd('/')
            for (id in listOf("deepseek-chat", "deepseek-reasoner", "deepseek-r1:8b", "org/DeepSeek-V3:free")) {
                cfg.model = id
                assertTrue(mesh.hasUsableChatEndpoint())
                assertEquals("收到", mesh.quickChat("sys", "test $id"))
                assertTrue(bodies.last().contains("\"model\":\"$id\""))
            }
            assertEquals(4, srv.requestCount)
            cfg.model = "deepseek-flash"
            assertTrue(mesh.hasUsableChatEndpoint())
            assertEquals("收到", mesh.quickChat("sys", "你好呀"))
            assertTrue(bodies.last().contains("\"model\":\"deepseek-flash\""))
            assertEquals("Bearer sk-user-first-key-0000000000", auths.last())

            // Switch provider/model/key again -> next call follows immediately.
            cfg.key = "sk-user-second-key-111111111"
            cfg.model = "claude-3-5-haiku-latest"
            assertEquals("收到", mesh.quickChat("sys", "再来一次"))
            assertTrue(bodies.last().contains("\"model\":\"claude-3-5-haiku-latest\""))
            assertEquals("Bearer sk-user-second-key-111111111", auths.last())
            // Non-DeepSeek models never receive DeepSeek-only reasoning_effort.
            assertFalse(bodies.last().contains("reasoning_effort"))
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun builtInKeyCannotBeUsedToSendACustomDeepSeekRequest() = runBlocking {
        val server = MockWebServer()
        server.enqueue(okJson("unexpected"))
        server.start()
        try {
            val config = LiveConfig().apply {
                base = server.url("/v1").toString().trimEnd('/')
                key = "test"
                model = "deepseek-v4-pro"
            }
            val mesh = publicEditionMesh(config, builtIn = true)
            assertFalse(mesh.hasUsableChatEndpoint())
            val failure = runCatching { mesh.quickChat("sys", "test") }.exceptionOrNull()
            assertTrue(failure is SolMeshClient.ModelPolicyException)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mismatchedDeepSeekReceiptNeverEmitsTextOrRetries() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"model":"deepseek-pro","choices":[{"message":{"role":"assistant","content":"discard"},"finish_reason":"stop"}]}"""
        ))
        server.start()
        try {
            val config = LiveConfig().apply {
                base = server.url("/v1").toString().trimEnd('/')
                key = "test"
                model = "deepseek-flash"
            }
            val tokens = mutableListOf<String>()
            val failure = runCatching {
                publicEditionMesh(config).quickChat("sys", "test", onToken = { tokens += it })
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is SolMeshClient.ModelPolicyException)
            assertTrue(tokens.isEmpty())
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun textOnlyModelNeverReceivesImagesNorEmptyUserTurns() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                return okJson("好的")
            }
        }
        srv.start()
        try {
            val cfg = LiveConfig().apply {
                key = "sk-text-only-model-key-000000"
                base = srv.url("/v1").toString().trimEnd('/')
                model = "moonshot-v1-8k"
            }
            val mesh = publicEditionMesh(cfg)
            assertFalse(mesh.isVisionSupported())
            mesh.streamChat(
                messages = listOf(
                    SolMeshClient.ChatMessage("system", "sys"),
                    SolMeshClient.ChatMessage("user", "", imageBase64Png = "iVBORw0KGgo="),
                ),
            )
            val body = bodies.last()
            assertFalse("text-only model must not get image parts", body.contains("image_url"))
            assertTrue("blank screenshot-only turn must get a text placeholder", body.contains("已省略截图"))
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun providerErrorsMapToShortActionableMessagesAndAreNotRetried() = runBlocking {
        val srv = MockWebServer()
        val hits = CopyOnWriteArrayList<String>()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hits += request.path.orEmpty()
                return MockResponse().setResponseCode(401)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}""")
            }
        }
        srv.start()
        try {
            val cfg = LiveConfig().apply {
                key = "sk-wrong-key-00000000000000"
                base = srv.url("/v1").toString().trimEnd('/')
                model = "gpt-4o-mini"
            }
            val mesh = publicEditionMesh(cfg)
            try {
                mesh.quickChat("sys", "你好")
                fail("expected HTTP 401 failure")
            } catch (t: Throwable) {
                assertTrue(SolMeshClient.isPermanentRequestFailure(t))
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                assertTrue(friendly, friendly.contains("API Key 无效"))
                assertFalse("never leak raw key", friendly.contains("sk-wrong"))
            }
            assertEquals(1, hits.size)
        } finally {
            srv.shutdown()
        }
        assertTrue(SolMeshClient.friendlyErrorMessage("byok-direct HTTP 404: model not found").contains("HTTP 404"))
        assertTrue(SolMeshClient.friendlyErrorMessage("byok-direct HTTP 402: Insufficient Balance").contains("余额"))
        assertTrue(SolMeshClient.isPermanentFailureMessage("全部 LLM 路由失败 -> byok-direct(x): byok-direct HTTP 403: no"))
        assertFalse(SolMeshClient.isPermanentFailureMessage("全部 LLM 路由超时 -> timeout"))
    }

    @Test
    fun privacyRedactorMasksBearerTokensAndGenericPasswordsButKeepsNormalText() {
        val out = SolPrivacyRedactor.redact("curl -H 'Authorization: Bearer abcDEF1234567890xyzTOKEN' 密码：hunter22 打给13800138000")
        assertFalse(out.contains("abcDEF1234567890xyzTOKEN"))
        assertFalse(out.contains("hunter22"))
        assertTrue(out.contains("13800138000"))

        val vaultLeak = SolPrivacyRedactor.redact("账号=alice 密码/密钥=VaultSecret99 密钥=k999 token=tok_abc123 api_key=key_xyz987")
        assertFalse(vaultLeak.contains("VaultSecret99"))
        assertFalse(vaultLeak.contains("k999"))
        assertFalse(vaultLeak.contains("tok_abc123"))
        assertFalse(vaultLeak.contains("key_xyz987"))

        // Short strings (< 8 chars) MUST NOT bypass redaction!
        val shortPin = SolPrivacyRedactor.redact("pin=1234")
        assertFalse(shortPin.contains("1234"))

        val plain = "帮我打开微信给张三发消息说晚上七点见"
        assertEquals(plain, SolPrivacyRedactor.redact(plain))
    }

    @Test
    fun anthropicNativeMessagesAdapterHandlesSseToolsAndConnectionTest() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val apiKeys = CopyOnWriteArrayList<String>()
        val versions = CopyOnWriteArrayList<String>()
        val authHeaders = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.path.orEmpty()
                apiKeys += request.getHeader("x-api-key").orEmpty()
                versions += request.getHeader("anthropic-version").orEmpty()
                authHeaders += request.getHeader("Authorization").orEmpty()
                val reqBody = request.body.readUtf8()
                bodies += reqBody
                if (reqBody.contains("\"stream\":false")) {
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"text","text":"pong"}],"usage":{"input_tokens":4,"output_tokens":1}}""")
                }
                val sse = buildString {
                    appendLine("event: message_start")
                    appendLine("""data: {"type":"message_start","message":{"usage":{"input_tokens":18}}}""")
                    appendLine("event: content_block_delta")
                    appendLine("""data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好的，"}}""")
                    appendLine("event: content_block_start")
                    appendLine("""data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_01","name":"app_open","input":{}}}""")
                    appendLine("event: content_block_delta")
                    appendLine("""data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"app\":\"微信\"}"}}""")
                    appendLine("event: message_delta")
                    appendLine("""data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}""")
                    appendLine("event: message_stop")
                    appendLine("""data: {"type":"message_stop"}""")
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                    .setBody(sse)
            }
        }
        srv.start()
        try {
            val cfg = LiveConfig().apply {
                key = "sk-ant-api03-testkey00000"
                base = srv.url("/anthropic/v1").toString().trimEnd('/')
                model = "claude-3-5-haiku-latest"
            }
            val mesh = publicEditionMesh(cfg)
            assertTrue(mesh.isAnthropicNativeEndpoint("https://api.anthropic.com/v1"))
            val (ok, msg) = mesh.testPrimaryConnection()
            assertTrue(msg, ok)
            assertTrue(msg.contains("Anthropic"))
            assertEquals("/anthropic/v1/messages", paths.last())
            assertEquals("sk-ant-api03-testkey00000", apiKeys.last())
            assertEquals(SolMeshClient.ANTHROPIC_API_VERSION, versions.last())
            assertEquals("", authHeaders.last())

            val tools = kotlinx.serialization.json.buildJsonArray {
                add(
                    kotlinx.serialization.json.buildJsonObject {
                        put("type", kotlinx.serialization.json.JsonPrimitive("function"))
                        put(
                            "function",
                            kotlinx.serialization.json.buildJsonObject {
                                put("name", kotlinx.serialization.json.JsonPrimitive("app_open"))
                                put("description", kotlinx.serialization.json.JsonPrimitive("打开应用"))
                                put(
                                    "parameters",
                                    kotlinx.serialization.json.buildJsonObject {
                                        put("type", kotlinx.serialization.json.JsonPrimitive("object"))
                                    },
                                )
                            },
                        )
                    },
                )
            }
            val comp = mesh.streamChat(
                messages = listOf(
                    SolMeshClient.ChatMessage("system", "你是助手"),
                    SolMeshClient.ChatMessage("user", "打开微信"),
                ),
                toolsJson = tools,
            )
            assertEquals("anthropic_native", comp.lane)
            assertEquals("好的，", comp.text)
            assertEquals(1, comp.toolCalls.size)
            assertEquals("toolu_01", comp.toolCalls[0].id)
            assertEquals("app_open", comp.toolCalls[0].name)
            assertEquals("""{"app":"微信"}""", comp.toolCalls[0].argumentsJson)
            assertEquals(18L, comp.promptTokens)
            assertEquals(9L, comp.completionTokens)
            assertTrue("Must convert OpenAI tools to Anthropic input_schema", bodies.last().contains("\"input_schema\""))
            assertTrue("Must lift system prompt to top-level system field", bodies.last().contains("\"system\":\"你是助手\""))
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun otaReleaseVersionSanitizationAndSha256ExtractionAndGenUiSubtitle() {
        assertEquals("9.0.1", ai.sol.next.core.net.SolReleaseUpdater.sanitizeVersionForFilename("9.0.1"))
        val traversal = ai.sol.next.core.net.SolReleaseUpdater.sanitizeVersionForFilename("../../etc/passwd")
        assertFalse(traversal.contains("/"))
        assertFalse(traversal.contains(".."))

        val hex = "a".repeat(64)
        assertEquals(
            hex,
            ai.sol.next.core.net.SolReleaseUpdater.extractSha256(
                assetObj = kotlinx.serialization.json.buildJsonObject {
                    put("digest", kotlinx.serialization.json.JsonPrimitive("sha256:$hex"))
                },
                releaseBody = "",
                assetName = "sol-next-arm64.apk",
            ),
        )
        assertEquals(
            hex,
            ai.sol.next.core.net.SolReleaseUpdater.extractSha256(
                assetObj = null,
                releaseBody = "SHA256: $hex",
                assetName = "sol-next-arm64.apk",
            ),
        )

        val card = ai.sol.next.core.ui.SolGenerativeUiSpec.fromSystemApiSummary("设备状态", "电量：82%")
        assertEquals("本机实时采集 · 无需联网", card?.subtitle)
    }
}
