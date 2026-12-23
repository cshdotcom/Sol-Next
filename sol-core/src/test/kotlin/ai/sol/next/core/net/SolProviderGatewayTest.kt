package ai.sol.next.core.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SolProviderGatewayTest {
    @Test fun codexNegotiationRespectsExplicitWireModesAndNativeVendorPaths() {
        val gateway = SolProviderGateway
        val relay = "https://relay.example/v1"
        for (mode in listOf("", "auto", "sub2", "sub2api", "new-api", "oneapi")) {
            for (model in listOf("6.3 Astra", "gpt-5.5", "vendor/custom", "deepseek-flash")) {
                assertEquals(gateway.PROTO_OPENAI_RESPONSES, gateway.resolveCodexWireProtocol(relay, mode, model))
            }
            assertEquals(gateway.PROTO_ANTHROPIC, gateway.resolveCodexWireProtocol("https://example.test/antigravity/v1", mode))
            assertEquals(gateway.PROTO_GEMINI, gateway.resolveCodexWireProtocol("https://generativelanguage.googleapis.com", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://api.deepseek.com", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://api.siliconflow.cn/v1", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://api.moonshot.cn/v1", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://open.bigmodel.cn/api/paas/v4", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://dashscope.aliyuncs.com/compatible-mode/v1", mode))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://generativelanguage.googleapis.com/v1beta/openai", mode))
        }
        for (mode in listOf("openai", "openai-chat", "chat_completions", "chat")) {
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveCodexWireProtocol("https://api.openai.com", mode))
        }
        for (mode in listOf("openai_responses", "openai-responses", "responses", "codex")) {
            assertEquals(gateway.PROTO_OPENAI_RESPONSES, gateway.resolveCodexWireProtocol(relay, mode))
        }
        assertEquals(gateway.PROTO_ANTHROPIC, gateway.resolveCodexWireProtocol(relay, "messages"))
        assertEquals(gateway.PROTO_GEMINI, gateway.resolveCodexWireProtocol(relay, "gemini"))
    }

    @Test fun astraUsesResponsesOnSub2WithoutTakingOverExplicitChatOrOtherModels() {
        val gateway = SolProviderGateway
        val relay = "https://example.test/v1"
        for (name in listOf("gpt-6.3-astra", "GPT 6.3 Astra", "6.3 Astra", "openai/gpt-6.3-astra:latest")) {
            assertEquals("gpt-6.3-astra", gateway.canonicalAstraModelId(name))
            assertEquals(gateway.PROTO_OPENAI_RESPONSES, gateway.resolveWireProtocol(relay, "sub2api", name))
            for (proto in listOf("openai", "newapi", "auto"))
                assertEquals(gateway.PROTO_OPENAI, gateway.resolveWireProtocol(relay, proto, name))
        }
        for (name in listOf("astra", "xgpt-6.3-astra", "gpt-6.3-astra-image", "claude", "gpt-6.3-astra/other"))
            assertEquals(gateway.PROTO_OPENAI, gateway.resolveWireProtocol(relay, "sub2api", name))
    }

    @Test fun ccSwitchV1ReadsProviderFormatAndOnlyFirstEndpoint() {
        val link = "ccswitch://v1/import?resource=provider&app=claude&name=Studio&apiFormat=openai_chat" +
            "&endpoint=https%3A%2F%2Ffirst.test%2Fv1%2Chttps%3A%2F%2Fother.test&sonnetModel=model-a&apiKey=test%2Bvalue"
        val route = requireNotNull(SolProviderGateway.parseCcSwitchImport(link))
        assertEquals("https://first.test/v1", route.baseUrl)
        assertEquals("model-a", route.modelId)
        assertEquals("test+value", route.apiKey)
        assertEquals(SolProviderGateway.PROTO_OPENAI, route.protocol)
        assertEquals(null, SolProviderGateway.parseCcSwitchImport(link.replace("resource=provider", "resource=mcp")))
        assertEquals(null, SolProviderGateway.parseCcSwitchImport(link.replace("v1/import", "v1/other")))
    }

    @Test fun importProtocolWinsOverProviderNameAndHostUnlessApiFormatIsSet() {
        val gateway = SolProviderGateway
        val link = "ccswitch://v1/import?endpoint=https%3A%2F%2Fsub2.test%2Fv1&app=claude"
        fun protocol(fields: String) = requireNotNull(gateway.parseCcSwitchImport(link + fields)).protocol
        assertEquals(gateway.PROTO_SUB2API, protocol(""))
        assertEquals(gateway.PROTO_OPENAI, protocol("&protocol=openai"))
        assertEquals(gateway.PROTO_OPENAI_RESPONSES, protocol("&protocol=openai_responses"))
        assertEquals(gateway.PROTO_GEMINI, protocol("&apiFormat=unknown&protocol=gemini"))
        assertEquals(gateway.PROTO_OPENAI, protocol("&apiFormat=openai-chat&protocol=responses"))
        assertEquals(gateway.PROTO_AUTO, protocol("&protocol=auto"))
        val json = """{"baseUrl":"https://sub2.test","protocol":"openai","apiFormat":"responses"}"""
        assertEquals(gateway.PROTO_OPENAI_RESPONSES, gateway.parseCcSwitchImport(json)?.protocol)
    }

    @Test fun packedProtocolCanBeOverriddenWithoutChangingEndpointOrModelSelection() {
        val gateway = SolProviderGateway
        val json = """{"baseUrl":"https://sub2.test","protocol":"gemini","model":"vendor/model","apiKey":"test"}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        for (field in listOf("config", "data", "payload")) {
            val link = "ccswitch://v1/import?$field=$encoded&app=claude" +
                "&endpoint=https%3A%2F%2Fcustom.test%2Fproxy%2Fv1%2Chttps%3A%2F%2Fother.test"
            fun parse(fields: String) = requireNotNull(gateway.parseCcSwitchImport(link + fields))
            assertEquals(gateway.PROTO_GEMINI, parse("&protocol=unknown").protocol)
            assertEquals(gateway.PROTO_OPENAI_RESPONSES, parse("&protocol=responses").protocol)
            val selected = parse("&protocol=responses&apiFormat=openai_chat")
            assertEquals(gateway.PROTO_OPENAI, selected.protocol)
            assertEquals("https://custom.test/proxy/v1", selected.baseUrl)
            assertEquals("vendor/model", selected.modelId)
            assertEquals("test", selected.apiKey)
        }
    }

    @Test
    fun normalizeGatewayBaseUrlHandlesSub2ApiNewApiAndEndpointSuffixes() {
        assertEquals(
            "https://my-newapi.example.com/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://my-newapi.example.com"),
        )
        assertEquals(
            "https://sub2.example.com/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("sub2.example.com/v1/chat/completions"),
        )
        assertEquals(
            "https://sub2.example.com/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://sub2.example.com/v1/responses"),
        )
        assertEquals(
            "https://sub2.example.com/antigravity/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://sub2.example.com/antigravity/v1/messages"),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            SolProviderGateway.normalizeGatewayBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1/models"),
        )
    }

    @Test
    fun resolveWireProtocolSupportsSub2ApiNewApiResponsesAndAnthropic() {
        assertEquals(
            SolProviderGateway.PROTO_ANTHROPIC,
            SolProviderGateway.resolveWireProtocol("https://relay.example.com/v1", SolProviderGateway.PROTO_ANTHROPIC),
        )
        assertEquals(
            SolProviderGateway.PROTO_OPENAI_RESPONSES,
            SolProviderGateway.resolveWireProtocol("https://sub2.example.com/v1", SolProviderGateway.PROTO_SUB2API, "gpt-5.3-codex"),
        )
        assertEquals(
            SolProviderGateway.PROTO_OPENAI,
            SolProviderGateway.resolveWireProtocol("https://sub2.example.com/v1", SolProviderGateway.PROTO_SUB2API, "claude-sonnet-4-6"),
        )
        assertEquals(
            SolProviderGateway.PROTO_ANTHROPIC,
            SolProviderGateway.resolveWireProtocol("https://sub2.example.com/antigravity/v1", SolProviderGateway.PROTO_AUTO),
        )
    }

    @Test
    fun parseCcSwitchImportParsesDeepLinkBase64ConfigAndJson() {
        val link = "ccswitch://v1/import?name=MySub2&endpoint=https%3A%2F%2Fsub2.demo.dev%2Fv1&apiKey=test_key_123&model=claude-sonnet-4-6&type=sub2api"
        val parsed = SolProviderGateway.parseCcSwitchImport(link)
        assertNotNull(parsed)
        assertEquals("MySub2", parsed!!.displayName)
        assertEquals("https://sub2.demo.dev/v1", parsed.baseUrl)
        assertEquals("test_key_123", parsed.apiKey)
        assertEquals("claude-sonnet-4-6", parsed.modelId)
        assertEquals(SolProviderGateway.PROTO_SUB2API, parsed.protocol)

        val jsonCfg = """{"name":"MyNewApi","baseUrl":"https://api.new.test","apiKey":"tok_999","model":"deepseek-chat","protocol":"newapi"}"""
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonCfg.toByteArray(Charsets.UTF_8))
        val packedLink = "solnext://v1/import?config=$b64"
        val parsedPacked = SolProviderGateway.parseCcSwitchImport(packedLink)
        assertNotNull(parsedPacked)
        assertEquals("MyNewApi", parsedPacked!!.displayName)
        assertEquals("https://api.new.test/v1", parsedPacked.baseUrl)
        assertEquals(SolProviderGateway.PROTO_NEWAPI, parsedPacked.protocol)
    }

    @Test
    fun parseModelsResponseHandlesOpenAiNewApiAndOllamaShapes() {
        val openAiJson = """{"object":"list","data":[{"id":"gpt-4o"},{"id":"claude-sonnet-4-6"},{"id":"deepseek-chat"}]}"""
        val models = SolProviderGateway.parseModelsResponse(openAiJson)
        assertEquals(3, models.size)
        assertEquals("claude-sonnet-4-6", models.first())

        val ollamaJson = """{"models":[{"name":"qwen3:8b"},{"name":"deepseek-r1:8b"}]}"""
        val ollamaModels = SolProviderGateway.parseModelsResponse(ollamaJson)
        assertTrue(ollamaModels.contains("qwen3:8b"))
        assertTrue(ollamaModels.contains("deepseek-r1:8b"))
    }

    @Test
    fun meshClientSupportsResponsesApiStreamingFallbackAndAnthropicRelayDualHeaders() = runBlocking {
        MockWebServer().use { server ->
            // 1. OpenAI Responses API SSE stream
            val sse = listOf(
                """data: {"type":"response.output_text.delta","delta":"你好"}""",
                """data: {"type":"response.output_text.delta","delta":"世界"}""",
                """data: {"type":"response.completed","response":{"output_text":"你好世界","usage":{"input_tokens":12,"output_tokens":4}}}""",
                "",
            ).joinToString("\n")
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sse),
            )
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val respClient = SolMeshClient(
                routerBaseUrl = "",
                deepseekApiKey = "",
                primaryBaseUrlProvider = { baseUrl },
                primaryModelProvider = { "gpt-5.3-codex" },
                primaryApiKeyProvider = { "demo_tok" },
                primaryProtocolProvider = { SolProviderGateway.PROTO_OPENAI_RESPONSES },
            )
            val streamed = StringBuilder()
            val comp = respClient.streamChat(
                messages = listOf(SolMeshClient.ChatMessage(role = "user", content = "hi")),
                onToken = { streamed.append(it) },
            )
            assertEquals("你好世界", comp.text)
            assertEquals("你好世界", streamed.toString())
            val req1 = server.takeRequest()
            assertEquals("/v1/responses", req1.path)

            // 2. Responses API 404 transparently falls back to /v1/chat/completions
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"choices":[{"message":{"role":"assistant","content":"回退成功"},"finish_reason":"stop"}]}"""),
            )
            val compFallback = respClient.streamChat(
                messages = listOf(SolMeshClient.ChatMessage(role = "user", content = "hi")),
            )
            assertEquals("回退成功", compFallback.text)
            assertEquals("/v1/responses", server.takeRequest().path)
            assertEquals("/v1/chat/completions", server.takeRequest().path)

            // 3. Anthropic relay receives BOTH x-api-key and Authorization: Bearer
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"content":[{"type":"text","text":"Claude OK"}],"usage":{"input_tokens":5,"output_tokens":2}}"""),
            )
            val claudeRelayClient = SolMeshClient(
                routerBaseUrl = "",
                deepseekApiKey = "",
                primaryBaseUrlProvider = { baseUrl },
                primaryModelProvider = { "claude-sonnet-4-6" },
                primaryApiKeyProvider = { "relay_secret" },
                primaryProtocolProvider = { SolProviderGateway.PROTO_ANTHROPIC },
            )
            val compClaude = claudeRelayClient.streamChat(
                messages = listOf(SolMeshClient.ChatMessage(role = "user", content = "hi")),
            )
            assertEquals("Claude OK", compClaude.text)
            val reqClaude = server.takeRequest()
            assertEquals("/v1/messages", reqClaude.path)
            assertEquals("relay_secret", reqClaude.getHeader("x-api-key"))
            assertEquals("Bearer relay_secret", reqClaude.getHeader("Authorization"))
        }
    }

    @Test
    fun autoProtocolDetectsGeminiRelayOnV1BetaPath() {
        assertEquals(
            SolProviderGateway.PROTO_GEMINI,
            SolProviderGateway.resolveWireProtocol("https://api.88api.net/v1beta", SolProviderGateway.PROTO_AUTO, "gemini-2.5-pro"),
        )
        assertEquals(
            SolProviderGateway.PROTO_GEMINI,
            SolProviderGateway.resolveCodexWireProtocol("https://api.88api.net/v1beta", SolProviderGateway.PROTO_AUTO, "gemini-2.5-flash"),
        )
        assertEquals(
            SolProviderGateway.PROTO_OPENAI,
            SolProviderGateway.resolveWireProtocol("https://generativelanguage.googleapis.com/v1beta/openai", SolProviderGateway.PROTO_AUTO, "gemini-2.5-flash"),
        )
    }
}
