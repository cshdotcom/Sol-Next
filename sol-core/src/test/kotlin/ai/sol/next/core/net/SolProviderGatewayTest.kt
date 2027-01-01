package ai.sol.next.core.net

import ai.sol.next.core.v2.SolAnyModelMasterEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Base64

class SolProviderGatewayTest {
    @Test fun automaticProfilesKeepEndpointSemanticsWhenStoredAndReloaded() {
        val g = SolProviderGateway
        val relay = "https://gateway.invalid/team/v1"
        for ((url, wire) in listOf(
            "$relay/chat/completions" to g.PROTO_OPENAI,
            "$relay/responses" to g.PROTO_OPENAI_RESPONSES,
            "$relay/messages" to g.PROTO_ANTHROPIC,
            "$relay/models/demo:streamGenerateContent" to g.PROTO_GEMINI,
            "https://api.deepseek.com/anthropic/v1" to g.PROTO_ANTHROPIC,
            "https://api.openai.com/v1" to g.PROTO_OPENAI_RESPONSES,
            "https://generativelanguage.googleapis.com/v1beta/openai" to g.PROTO_OPENAI,
            "https://generativelanguage.googleapis.com/v1beta" to g.PROTO_GEMINI,
            "https://api.groq.com" to g.PROTO_OPENAI,
            "https://api.cloudflare.com/client/v4/accounts/demo/ai/v1" to g.PROTO_OPENAI,
        )) {
            val mode = g.automaticProtocol(url, "openai_responses", "demo")
            val normalized = g.normalizeGatewayBaseUrl(url)
            assertEquals(url, mode, g.automaticProtocol(normalized, mode, "demo"))
            assertEquals(url, wire, g.resolveCodexWireProtocol(normalized, mode, "demo"))
        }
        for (legacy in listOf("openai", "openai_responses", "chat", "responses")) {
            assertEquals(g.PROTO_AUTO, g.automaticProtocol(relay, legacy, "custom"))
        }
        for (relayType in listOf("newapi", "sub2api")) assertEquals(relayType, g.automaticProtocol(relay, relayType))
    }
    private val studio = "https://generativelanguage.googleapis.com/v1beta"
    private fun reply(request: Request, body: String, status: Int = 200) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .body(body.toResponseBody()).build()

    @Test fun magpieKeepsFlashRoutesDistinctThroughDiscoverySelectionAndValidation() {
        val gateway = SolProviderGateway
        val base = "http://127.0.0.1:3425/v1"
        val raccoon = "raccoon/sn-deepseek-v4-1-flash-1214"
        val workbuddy = "workbuddy/deepseek-v4-1-flash-1214"
        val request = Request.Builder().url("$base/models").build()
        val catalog = gateway.readCatalog(request, base) {
            reply(it, """{"data":[{"id":"$workbuddy"},{"id":"gpt-4o"},
                {"id":"$raccoon","context_length":65536},{"id":"$raccoon"},
                {"id":"raccoon/sn-deepseek-v4-1-pro-1214"}]}""")
        }
        assertTrue(catalog.ok)
        assertEquals(listOf(raccoon, workbuddy, "gpt-4o", "raccoon/sn-deepseek-v4-1-pro-1214"), catalog.models)
        assertTrue(catalog.modelMetadata.any { it.id == raccoon })
        for (id in listOf(raccoon, workbuddy)) {
            assertTrue(gateway.selectableModel(id, base, catalog.models))
            assertEquals(id, gateway.enforceDeepSeekV41Flash(id, base))
        }
        assertFalse(gateway.selectableModel(raccoon, base, listOf(workbuddy)))
        assertEquals(SolAnyModelMasterEngine.ModelFamily.DEEPSEEK,
            SolAnyModelMasterEngine.detectFamily(base, raccoon))
        assertEquals(SolAnyModelMasterEngine.normalizeBareModelId(workbuddy),
            SolAnyModelMasterEngine.normalizeBareModelId(raccoon))
        val leaf = raccoon.substringAfter('/')
        assertTrue(gateway.allowedModelReport(raccoon, raccoon))
        assertTrue(gateway.allowedModelReport(raccoon, leaf))
        assertFalse(gateway.allowedModelReport(workbuddy, leaf))
        assertFalse(gateway.allowedModelReport(raccoon, leaf.replace("1214", "1215")))
        assertFalse(gateway.allowedModelReport(raccoon, leaf.replace("flash", "pro")))
        assertFalse(gateway.allowedModelReport(raccoon, "gpt-4o"))
        for (id in listOf("$raccoon:pro", "$raccoon-extra", "other/sn-deepseek-v4-1-flash-1214",
            "raccoon/sn-deepseek-r1", "raccoon/sn-deepseek-v4-1-flash-1214/other")) {
            assertFalse(gateway.isDeepSeekV41Flash(id))
            assertFalse(gateway.isAllowedDeepSeekModel(id, base, isBuiltInCharity = true))
            assertFalse(gateway.allowedModelReport(raccoon, id))
        }
    }

    @Test fun customDeepSeekRoutesKeepTheirNamespaceAndRejectDifferentReceipts() {
        val ids = listOf("deepseek-chat", "deepseek-reasoner", "deepseek-r1:8b",
            "org/DeepSeek-V3.2:free", "cluster/west/deepseek-pro", "raccoon/sn-deepseek-v4-1-pro-1214")
        val base = "http://127.0.0.1:11434/v1"
        assertEquals(ids, SolProviderGateway.filterAllowedModels(ids + listOf(" ", ids.first(), "deepseek-\nextra"), base))
        for (id in ids) {
            assertEquals(id, SolProviderGateway.enforceDeepSeekV41Flash(" $id ", base))
            assertTrue(SolProviderGateway.selectableModel(id, base, ids))
            assertTrue(SolProviderGateway.allowedModelReport(id, id))
            assertTrue(SolProviderGateway.allowedModelReport(id, id.substringAfterLast('/')))
            assertFalse(SolProviderGateway.allowedModelReport(id, "deepseek-flash"))
            assertFalse(SolProviderGateway.allowedModelReport(id, "other/${id.substringAfterLast('/')}"))
            assertFalse(SolProviderGateway.isDeepSeekV41Flash(id))
            assertFalse(SolProviderGateway.isAllowedDeepSeekModel(id, base, isBuiltInCharity = true))
        }
        assertFalse(SolProviderGateway.allowedModelReport("deepseek-r1:8b", "deepseek-r1:70b"))
        assertTrue(SolProviderGateway.allowedModelReport("deepseek-flash", "deepseek-v4.1-flash-1214"))
        assertFalse(SolProviderGateway.allowedModelReport("deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1215"))
    }

    @Test fun studioCatalogUsesTheSelectedWireAndPaginatesOnTheSameOrigin() {
        val gateway = SolProviderGateway
        val first = gateway.catalogRequest("$studio/openai/models".toHttpUrl(), "fixture", "gemini")
        val openAi = gateway.catalogRequest("$studio/models".toHttpUrl(), "fixture", "openai")
        assertEquals("$studio/openai/models", openAi.url.toString())
        assertEquals("Bearer fixture", openAi.header("Authorization"))
        for (path in listOf("/v1/openai/models", "/openai/models")) {
            val alias = studio.toHttpUrl().newBuilder().encodedPath(path).build()
            assertEquals(openAi.url, gateway.catalogRequest(alias, "fixture", "auto").url)
        }
        val urls = mutableListOf<String>()
        val result = gateway.readCatalog(first, "$studio/openai") { request ->
            urls += request.url.toString()
            assertEquals("fixture", request.header("x-goog-api-key"))
            assertEquals(null, request.header("Authorization"))
            assertEquals("1000", request.url.queryParameter("pageSize"))
            assertEquals("generativelanguage.googleapis.com", request.url.host)
            assertEquals("/v1beta/models", request.url.encodedPath)
            if (urls.size == 1) reply(request, """{"models":[{"name":"models/gemini-other",
                "supportedGenerationMethods":["embedContent"]}],"nextPageToken":"a+/=&x=7"}""")
            else {
                assertEquals("a+/=&x=7", request.url.queryParameter("pageToken"))
                assertEquals(setOf("pageSize", "pageToken"), request.url.queryParameterNames)
                reply(request, """{"models":[{"name":"models/gemini-3-flash","inputTokenLimit":4096,
                  "outputTokenLimit":512,"supportedGenerationMethods":["generateContent"]}]}""")
            }
        }
        assertTrue(result.ok)
        assertEquals(2, urls.size)
        assertEquals(setOf("gemini-other", "gemini-3-flash"), result.models.toSet())
        val details = result.modelMetadata.associateBy { it.id }
        assertEquals(false, details.getValue("gemini-other").supportsGenerateContent)
        assertEquals(true, details.getValue("gemini-3-flash").supportsGenerateContent)
        assertEquals(512L, details.getValue("gemini-3-flash").maxOutputTokens)
    }

    @Test fun studioCatalogNeverPublishesPartialOrRepeatedPages() {
        val first = SolProviderGateway.catalogRequest("$studio/models".toHttpUrl(), "fixture", "auto")
        for (mode in listOf("loop", "limit", "error", "broken")) {
            var calls = 0
            val result = SolProviderGateway.readCatalog(first, studio) { request ->
                calls++
                assertTrue(calls <= 6)
                val token = if (mode == "limit") "next$calls" else "same"
                when {
                    calls > 1 && mode == "error" -> reply(request, "{}", 429)
                    calls > 1 && mode == "broken" -> reply(request, "{")
                    else -> reply(request, """{"models":[{"name":"models/a"}],"nextPageToken":"$token"}""")
                }
            }
            assertFalse(result.ok)
            assertFalse(result.catalogReceived)
            assertTrue(result.models.isEmpty())
            assertEquals(if (mode == "limit") 6 else 2, calls)
            if (mode == "error") assertTrue(result.message.contains("HTTP 429"))
        }
    }

    @Test fun customCatalogDoesNotAdoptGooglePathsOrPagination() {
        val base = "https://relay.example/v1beta/openai"
        val first = SolProviderGateway.catalogRequest("$base/models".toHttpUrl(), "fixture", "gemini")
        assertEquals("$base/models", first.url.toString())
        var calls = 0
        val result = SolProviderGateway.readCatalog(first, base) {
            calls++
            reply(it, """{"models":[{"name":"models/test","supportedGenerationMethods":["batch"]}],
                "nextPageToken":"ignored"}""")
        }
        assertEquals(1, calls)
        assertEquals(listOf("models/test"), result.models)
        assertTrue(result.modelMetadata.isEmpty())
    }

    @Test fun modelIdsAndMetadataStripResourcePrefixesOnlyForGoogleCatalogs() {
        val body = """{"models":[
            {"id":"models/custom","context_length":8192},
            {"name":"models/vision","input_modalities":["image"]},
            "models/other"
        ]}"""
        val google = "https://generativelanguage.googleapis.com/v1beta"
        for (base in listOf(google, "$google/openai", "https://relay.example/v1", "")) {
            val prefix = if (base == google || base == "$google/openai") "" else "models/"
            assertEquals(setOf(prefix + "custom", prefix + "vision", prefix + "other"),
                SolProviderGateway.parseModelsResponse(body, base).toSet())
            val metadata = SolProviderGateway.parseModelMetadataResponse(body, base).associateBy { it.id }
            assertEquals(8192L, metadata.getValue(prefix + "custom").contextWindow)
            assertEquals(listOf("image"), metadata.getValue(prefix + "vision").inputModalities)
        }
    }

    @Test fun gatewayDiscoveryKeepsNamespacedAndBareModelsDistinct() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"data":[{"id":"models/custom","context_length":8192},{"id":"custom","context_length":4096}]}""",
            ))
            val result = SolProviderGateway.fetchGatewayModels(server.url("/v1").toString(), "fixture")
            assertTrue(result.ok)
            assertEquals(setOf("models/custom", "custom"), result.models.toSet())
            assertEquals(mapOf("models/custom" to 8192L, "custom" to 4096L),
                result.modelMetadata.associate { it.id to it.contextWindow })
        }
    }

    @Test fun codexUsesOnlyTheSelectedModelsDeclaredOperationsOnAutomaticOpenAiRoutes() {
        val g = SolProviderGateway
        val relay = "https://relay.invalid/team/v1"
        val chatFirst = "https://api.siliconflow.cn/v1"
        val model = "ywd/z-ai/glm-5.3-flash"
        val chat = SolProviderGateway.ModelMetadata(model, advertisedWire = g.PROTO_OPENAI)
        val native = chat.copy(advertisedWire = g.PROTO_OPENAI_RESPONSES)
        for (mode in listOf(g.PROTO_AUTO, g.PROTO_NEWAPI, g.PROTO_SUB2API)) {
            assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol(relay, mode, model, chat))
            assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(chatFirst, mode, model, native))
            assertEquals(g.resolveCodexWireProtocol(relay, mode, model),
                g.resolveCodexWireProtocol(relay, mode, model, null))
            for (other in listOf("other/z-ai/glm-5.3-flash", "glm-5.3-flash", model.uppercase(), "$model:free")) {
                assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(relay, mode, other, chat))
                assertEquals(null, g.catalogMetadata(relay, other, listOf(chat)))
            }
            assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(relay, mode, model,
                chat.copy(advertisedWire = "https://wrong.invalid/v1/chat/completions")))
            assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol("https://api.openai.com/v1", mode, model, chat))
            assertEquals(g.PROTO_ANTHROPIC, g.resolveCodexWireProtocol("$relay/anthropic/v1", mode, model, chat))
            assertEquals(g.PROTO_GEMINI, g.resolveCodexWireProtocol(studio, mode, model, chat))
            assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol("$studio/openai", mode, model, native))
            assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol("$relay/chat/completions", mode, model, native))
            assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol("$relay/responses", mode, model, chat))
            assertEquals(g.PROTO_ANTHROPIC, g.resolveCodexWireProtocol("$relay/messages", mode, model, native))
            assertEquals(g.PROTO_GEMINI, g.resolveCodexWireProtocol("$relay/models/demo:generateContent", mode, model, chat))
        }
        for (mode in listOf(g.PROTO_OPENAI, g.PROTO_AUTO_CHAT)) {
            assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol(relay, mode, model, native))
        }
        for (mode in listOf(g.PROTO_OPENAI_RESPONSES, g.PROTO_AUTO_RESPONSES)) {
            assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(chatFirst, mode, model, chat))
        }
        assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol("https://api.solnext.app/v1/models-service/v1",
            "openai_chat", model, native))
        assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol("https://api.solnext.app/v1/models-service/v1",
            g.PROTO_AUTO, model, native))
        assertEquals(g.PROTO_OPENAI, g.resolveCodexWireProtocol("$relay/v2/trial/v1", g.PROTO_AUTO, model, native))
        assertEquals(chat, g.catalogMetadata(relay, model, listOf(chat)))
        val studioEntry = chat.copy(id = "models/demo")
        assertEquals(studioEntry, g.catalogMetadata(studio, "demo", listOf(studioEntry)))
        assertEquals(null, g.catalogMetadata(relay, "demo", listOf(studioEntry)))
    }

    @Test fun advertisedOperationsPreferResponsesAndStayBoundToTheExactModelId() {
        val gateway = SolProviderGateway
        val base = "https://relay.invalid/team/v1"
        val result = gateway.readCatalog(Request.Builder().url("$base/models").build(), base) {
            reply(it, """{"data":[
                {"id":"alpha/shared","supported_endpoints":["/v1/chat/completions", "Responses"]},
                {"id":"beta/shared","supported_endpoint_types":["OPENAI","chat_completions"]},
                {"id":"both","supported_endpoint_types":["openai-response"],"endpoints":["chat/completions"]},
                {"id":"both2","supported_endpoints":["chat.completions"],"supported_apis":["openai_responses"]},
                {"id":"map","supported_apis":{"responses":false,"chat/completions":true}},
                {"id":"descriptor","endpoints":[{"type":"responses","enabled":false},{"path":"/v1/chat/completions"}]},
                {"id":"only","endpoints":"/v1/responses"},
                {"id":"native","supportedApis":[" OpenAI-Responses "],"supports_tools":false}
            ]}""")
        }
        assertTrue(result.ok)
        val byId = result.modelMetadata.associateBy { it.id }
        assertEquals(result.models.toSet(), byId.keys)
        for (id in listOf("alpha/shared", "both", "both2", "only", "native")) {
            assertEquals(id, gateway.PROTO_OPENAI_RESPONSES, byId.getValue(id).advertisedWire)
        }
        for (id in listOf("beta/shared", "map", "descriptor")) {
            assertEquals(id, gateway.PROTO_OPENAI, byId.getValue(id).advertisedWire)
        }
        assertEquals(false, byId.getValue("native").supportsTools)
    }

    @Test fun perModelOperationDescriptorsAndFlagsSelectTheFirstWireWithoutChangingAuth() {
        val g = SolProviderGateway
        val base = "https://gateway.invalid/v1"
        val result = g.readCatalog(Request.Builder().url("$base/models").build(), base) {
            reply(it, """{"data":[
                {"id":"a/x","capabilities":{"supported_protocols":["chat.completions.create"],"tools":true}},
                {"id":"b/x","supportedProtocols":[{"protocol":"openai_responses"}]},
                {"id":"post","endpoints":["POST /v1/chat/completions/"]},
                {"id":"method","endpoints":[{"method":"GET","path":"/v1/responses"},
                    {"httpMethod":"post","path":"/v1/chat/completions"}]},
                {"id":"flags","supportsResponsesApi":true,"supports_chat_completions":true},
                {"id":"map","capabilities":{"responses":{"enabled":false},"chat_completions":{"supported":true}}},
                {"id":"nested","capabilities":{"endpoints":{"/v1/responses":{"enabled":true}}}},
                {"id":"conflict","supported_endpoints":["responses","chat.completions"],
                    "capabilities":{"supports_responses":false}}
            ]}""")
        }
        assertTrue(result.ok)
        val byId = result.modelMetadata.associateBy { it.id }
        assertEquals(result.models.toSet(), byId.keys)
        for (id in listOf("a/x", "post", "method", "map", "conflict")) {
            assertEquals(id, g.PROTO_OPENAI, g.resolveCodexWireProtocol(base, g.PROTO_AUTO, id, byId.getValue(id)))
        }
        for (id in listOf("b/x", "flags", "nested")) {
            assertEquals(id, g.PROTO_OPENAI_RESPONSES, byId.getValue(id).advertisedWire)
        }
        val a = byId.getValue("a/x")
        assertEquals(true, a.supportsTools)
        assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(base, g.PROTO_AUTO, "b/x", a))
        assertEquals(g.PROTO_ANTHROPIC, g.resolveCodexWireProtocol("$base/messages", g.PROTO_AUTO, "a/x", a))
        assertEquals(g.PROTO_OPENAI_RESPONSES, g.resolveCodexWireProtocol(base, g.PROTO_AUTO_RESPONSES, "a/x", a))
    }

    @Test fun malformedDescriptorsAndNegativeFlagsDoNotEstablishAnOperation() {
        val metadata = SolProviderGateway.parseModelMetadataResponse("""
            {"models":[
                {"id":"get","endpoints":[{"method":"GET","path":"/v1/responses"}]},
                {"id":"mixed","endpoints":[{"type":"responses","path":"/v1/chat/completions"}]},
                {"id":"bad","endpoints":[{"http_method":null,"path":"/v1/chat/completions"}]},
                {"id":"map-get","endpoints":{"httpMethod":"GET","responses":true}},
                {"id":"inactive","capabilities":{"enabled":false,"supported_protocols":["chat_completions"]}},
                {"id":"foreign","endpoints":[{"type":"responses","url":"https://foreign.invalid/v1/responses"}]},
                {"id":"path","supported_protocols":["POST https://foreign.invalid/v1/chat/completions","GET /v1/responses"]},
                {"id":"names","capabilities":{"protocol":"openai","responses":"true","chat_completions":{"cost":1}}},
                {"id":"labels","supported_protocols":["openai","chat","anthropic","gemini"]},
                {"id":"disabled","supports_responses":false,"capabilities":{"endpoints":["responses"]}},
                {"id":"unknown","supports_chat_completions":"true","capabilities":{"supportsResponses":false}}
            ]}
        """.trimIndent())
        assertEquals(emptyList<SolProviderGateway.ModelMetadata>(), metadata)
    }

    @Test fun mixedGatewayUsesExactOperationsNotVendorNamesOrForeignPaths() {
        val g = SolProviderGateway
        val base = "https://relay.invalid/a/v1"
        val facts = g.parseModelMetadataResponse("""
            {"data":[
                {"id":"one","supported_endpoints":[{"method":"POST","path":"/v1/messages"}]},
                {"id":"two","supported_apis":["models.generateContent"]},
                {"id":"three","supported_endpoints":["messages.create","chat.completions","responses"]},
                {"id":"both","supported_apis":["models.generateContent","messages.create"]},
                {"id":"foreign","supported_endpoints":["https://wrong.invalid/v1/messages"]},
                {"id":"team/two","supported_protocols":["generateContent"]}
            ]}
        """.trimIndent(), base).associateBy { it.id }
        fun wire(model: String, mode: String = g.PROTO_AUTO, id: String = model, url: String = base) =
            g.resolveCodexWireProtocol(url, mode, model, facts[id])
        for (mode in listOf(g.PROTO_AUTO, g.PROTO_NEWAPI, g.PROTO_SUB2API)) {
            assertEquals(g.PROTO_ANTHROPIC, wire("one", mode))
            assertEquals(g.PROTO_GEMINI, wire("two", mode))
            for (key in listOf("three", "both", "foreign", "team/two"))
                assertEquals(g.PROTO_OPENAI_RESPONSES, wire(key, mode))
            assertEquals(g.PROTO_OPENAI_RESPONSES, wire("two", mode, id = "one"))
            assertEquals(g.PROTO_OPENAI_RESPONSES, wire("one", mode, url = "https://api.openai.com/v1"))
            assertEquals(g.PROTO_OPENAI, wire("two", mode, url = "https://api.solnext.app/v1/models-service/v1"))
        }
        assertEquals(g.PROTO_OPENAI, wire("one", g.PROTO_OPENAI))
        assertEquals(g.PROTO_OPENAI_RESPONSES, wire("two", g.PROTO_AUTO_RESPONSES))
    }

    @Test fun ambiguousCatalogHintsAndForeignUrlsNeverSelectOrPersistATransport() {
        val byId = SolProviderGateway.parseModelMetadataResponse("""
            {"models":[
                {"name":"openai-responses","supported_endpoints":["openai", "chat", "completions", "other-responses"]},
                {"name":"tools","supported_parameters":["tools","responses"],"supports_tools":true},
                {"name":"url","endpoints":["https://untrusted.invalid/v1/responses","/v1/responses?x=1",
                    "/v1/responses/compact","/other/chat/completions"],"context_length":8192},
                {"name":"model","supported_apis":[{"model":"responses","url":"/v1/responses"}]},
                {"name":"no","supported_endpoint_types":{"responses":false,"chat_completions":"true"}},
                {"name":"disabled","endpoints":[{"type":"responses","supported":false},1,null,[]]}
            ]}
        """.trimIndent()).associateBy { it.id }
        assertEquals(setOf("tools", "url"), byId.keys)
        assertTrue(byId.values.all { it.advertisedWire == null })
        assertEquals(true, byId.getValue("tools").supportsTools)
        val codec = SolProviderGateway.ModelMetadata.serializer()
        assertFalse(Json.encodeToString(codec, byId.getValue("url")).contains("untrusted"))
        val legacy = Json.decodeFromString(codec, """{"id":"before","contextWindow":4096}""")
        assertEquals(null, legacy.advertisedWire)
        val current = legacy.copy(advertisedWire = SolProviderGateway.PROTO_OPENAI_RESPONSES)
        assertEquals(current, Json.decodeFromString(codec, Json.encodeToString(codec, current)))
    }

    @Test fun modelMetadataDistinguishesReadingFromGenerationAndRetainsOutputOnlyRows() {
        val byId = SolProviderGateway.parseModelMetadataResponse("""
            {"data":[
              {"id":"read","architecture":{"modality":"text+image->text"},"supported_parameters":["tools"]},
              {"id":"draw","architecture":{"modality":"text->text","output_modalities":["IMAGE"]}},
              {"id":"clip","outputModalities":["video"]},
              {"id":"audio","output_modalities":["AUDIO","audio"]},
              {"id":"plain","supports_tools":false,"supported_parameters":["tools"]}
            ]}
        """.trimIndent()).associateBy { it.id }
        assertEquals(listOf("text", "image"), byId.getValue("read").inputModalities)
        assertEquals(listOf("text"), byId.getValue("read").outputModalities)
        assertEquals(true, byId.getValue("read").supportsTools)
        assertEquals(listOf("image"), byId.getValue("draw").outputModalities)
        assertEquals(listOf("video"), byId.getValue("clip").outputModalities)
        assertEquals(listOf("audio"), byId.getValue("audio").outputModalities)
        assertEquals(false, byId.getValue("plain").supportsTools)
    }

    @Test fun modelMetadataHonorsExplicitInputAndProviderEffortNames() {
        val parsed = SolProviderGateway.parseModelMetadataResponse(
            """{"data":[
              {"id":"text-only","input_modalities":["text"],"supports_vision":true,
               "supports_reasoning":false,"reasoning_efforts":["max","bad value"]},
              {"id":"vision-fallback","supports_vision":false,"modalities":["text","image"],
               "reasoning_efforts":["off","persistent","xhigh"]}
            ]}""",
        )
        val textOnly = parsed.first { it.id == "text-only" }
        assertEquals(listOf("text"), textOnly.inputModalities)
        assertFalse(textOnly.supportsReasoning == true)
        assertTrue(textOnly.reasoningEfforts.isEmpty())
        val vision = parsed.first { it.id == "vision-fallback" }
        assertEquals(listOf("text"), vision.inputModalities)
        assertEquals("off", vision.matchEffort("none"))
        assertEquals(null, vision.matchEffort("max"))
        assertEquals("persistent", vision.matchEffort("persistent"))
    }
    @Test fun priorityNeedsAnExplicitOfferNotAnAliasOrDefault() {
        val rows = SolProviderGateway.parseModelMetadataResponse("""{"models":[
            {"slug":"demo","service_tiers":[{"id":"priority","name":"Fast"}]},
            {"id":"chat","supported_service_tiers":["priority"]},
            {"id":"legacy","additional_speed_tiers":["fast"]},
            {"id":"off","supports_tools":true,"service_tiers":[{"id":"priority","available":false}]},
            {"id":"fast","default_service_tier":"priority","supported_parameters":["service_tier"]},
            {"id":"vendor","supportedReasoningEfforts":[{"reasoningEffort":"max"}]}
        ]}""").associateBy { it.id }
        for (id in listOf("demo","chat","legacy")) assertTrue(rows.getValue(id).supportsPriority)
        assertFalse(rows.getValue("off").supportsPriority)
        assertFalse(rows["fast"]?.supportsPriority == true)
        assertEquals(listOf("max"), rows.getValue("vendor").supportedLevels)
    }

    @Test fun officialCatalogUsesOnlyTheSelectedWireAuthentication() {
        fun headers(base: String) = SolProviderGateway.catalogRequest(
            ("https://" + base + "/models").toHttpUrl(), "fixture", "auto",
        ).headers
        for (base in listOf("api.openai.com/v1", "generativelanguage.googleapis.com/v1beta/openai")) {
            val result = headers(base)
            assertEquals("Bearer fixture", result["Authorization"])
            assertEquals(null, result["x-goog-api-key"])
            assertEquals(null, result["x-api-key"])
            assertEquals(null, result["anthropic-version"])
        }
        val native = headers("generativelanguage.googleapis.com/v1beta")
        assertEquals("fixture", native["x-goog-api-key"])
        assertEquals(null, native["Authorization"])
        assertEquals("fixture", headers("relay.example/v1")["x-api-key"])
    }

    @Test fun modelCatalogDoesNotSendVendorKeysToRedirectTargets() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/unexpected"))
            server.enqueue(MockResponse().setBody("{}"))
            val response = SolProviderGateway.fetchGatewayModels(server.url("/v1").toString(), "fixture")
            assertTrue(!response.ok && "HTTP 302" in response.message)
            assertEquals(1, server.requestCount)
        }
    }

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

    @Test fun ccSwitchProviderJsonKeepsNativeRecordAndExtractsModelRoles() {
        val raw = """{
          "id":"desktop-provider-17",
          "isCurrent":true,
          "name":"Desktop route",
          "appType":"claude",
          "settingsConfig":{
            "baseUrl":"https://first.test/v1,https://second.test/v1",
            "env":{
              "ANTHROPIC_AUTH_TOKEN":"fixture-token",
              "ANTHROPIC_DEFAULT_SONNET_MODEL":"sonnet-route",
              "ANTHROPIC_DEFAULT_OPUS_MODEL":"opus-route",
              "ANTHROPIC_DEFAULT_HAIKU_MODEL":"haiku-route",
              "CLAUDE_CODE_SUBAGENT_MODEL":"agent-route",
              "IMAGE_MODEL":"image-route",
              "VIDEO_MODEL":"video-route"
            },
            "visionModel":"vision-route",
            "voiceModel":"voice-route"
          },
          "meta":{
            "apiFormat":"openai_responses",
            "providerType":"byok",
            "custom_endpoints":{
              "https://backup.test/v1":{"url":"https://backup.test/v1","addedAt":100},
              "https://first.test/v1":{"url":"https://first.test/v1/","addedAt":101}
            }
          }
        }"""

        val parsed = requireNotNull(SolProviderGateway.parseCcSwitchImport(raw))
        assertEquals("claude", parsed.app)
        assertEquals("https://first.test/v1", parsed.baseUrl)
        assertEquals("fixture-token", parsed.apiKey)
        assertEquals("sonnet-route", parsed.modelId)
        assertEquals(SolProviderGateway.PROTO_OPENAI_RESPONSES, parsed.protocol)
        assertEquals("agent-route", parsed.agentModel)
        assertEquals("vision-route", parsed.visionModel)
        assertEquals("voice-route", parsed.voiceModel)
        assertEquals("image-route", parsed.imageModel)
        assertEquals("video-route", parsed.videoModel)
        assertEquals(listOf("https://second.test/v1", "https://backup.test/v1"), parsed.endpoints)
        assertEquals("desktop-provider-17", parsed.sourceId)
        assertTrue(parsed.isCurrent)
        assertTrue(parsed.nativeProviderJson.contains("opus-route"))
        assertTrue(parsed.nativeProviderJson.contains("haiku-route"))
        assertTrue(parsed.nativeProviderJson.contains("desktop-provider-17"))
    }

    @Test fun packedProviderDeepLinkPreservesNativeRecordOnSameOriginAndAppliesOuterOverrides() {
        val provider = """{"id":"provider-9","is_current":1,"name":"Packed","appType":"codex","settingsConfig":{"auth":{"OPENAI_API_KEY":"fixture"},"config":"model = \"codex-model\"\nbase_url = \"https://inner.test/v1\"\nwire_api = \"responses\""}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(provider.toByteArray())
        val link = "ccswitch://v1/import?resource=provider&config=$encoded" +
            "&endpoint=https%3A%2F%2Finner.test%3A443%2Fproxy%2Fv1%2Chttps%3A%2F%2Fouter-backup.test%2Fv1&agentModel=outer-agent"

        val parsed = requireNotNull(SolProviderGateway.parseCcSwitchImport(link))
        assertEquals("https://inner.test:443/proxy/v1", parsed.baseUrl)
        assertEquals("fixture", parsed.apiKey)
        assertTrue(parsed.isCurrent)
        assertFalse(requireNotNull(SolProviderGateway.parseCcSwitchImport("$link&isCurrent=0")).isCurrent)
        assertEquals(listOf("https://outer-backup.test/v1"), parsed.endpoints)
        assertEquals("codex", parsed.app)
        assertEquals("outer-agent", parsed.agentModel)
        assertEquals("provider-9", parsed.sourceId)
        assertEquals(SolProviderGateway.PROTO_OPENAI_RESPONSES, parsed.protocol)
        assertTrue(parsed.nativeProviderJson.contains("inner.test"))
        assertTrue(parsed.nativeProviderJson.contains("codex-model"))
    }

    @Test fun packedProviderCannotTransferInnerCredentialsToAnotherOrigin() {
        val provider = """{"id":"original","settingsConfig":{"baseUrl":"https://inner.test/v1,https://inner-backup.test/v1","apiKey":"inner-only","model":"chat"}}"""
        val packed = Base64.getUrlEncoder().withoutPadding().encodeToString(provider.toByteArray())
        for (replacement in listOf("https://outer.test/v1", "http://inner.test/v1", "https://inner.test:9443/v1")) {
            val link = "ccswitch://v1/import?mobileConfig=$packed&endpoint=$replacement,https://outer-backup.test/v1"
            val parsed = requireNotNull(SolProviderGateway.parseCcSwitchImport(link))
            assertEquals(replacement, parsed.baseUrl)
            assertEquals("", parsed.apiKey)
            assertEquals("", parsed.nativeProviderJson)
            assertEquals(listOf("https://outer-backup.test/v1"), parsed.endpoints)
            assertEquals("chat", parsed.modelId)
            assertEquals("outer-only", SolProviderGateway.parseCcSwitchImport("$link&apiKey=outer-only")?.apiKey)
        }
    }

    @Test fun desktopCurrentSelectionAcceptsBooleansAndIntegersOnly() {
        for ((flag, expected) in mapOf("true" to true, "false" to false, "0" to false, "1" to true,
                "2" to true, "\"1\"" to true, "\"false\"" to false, "null" to false, "\"invalid\"" to false)) {
            val raw = """{"is_current":$flag,"settingsConfig":{"baseUrl":"https://relay.test"}}"""
            assertEquals(flag, expected, requireNotNull(SolProviderGateway.parseCcSwitchImport(raw)).isCurrent)
        }
    }

    @Test fun ccSwitchDeepLinkReturnsPrimaryAndAlternateEndpointsInInputOrder() {
        val link = "ccswitch://v1/import?resource=provider&app=codex&name=Relay&apiKey=fixture" +
            "&endpoint=https%3A%2F%2Fprimary.test%2Fv1%2Chttps%3A%2F%2Fbackup.test%2Fv1%2Chttps%3A%2F%2Fthird.test%2Fv1"
        val parsed = requireNotNull(SolProviderGateway.parseCcSwitchImport(link))
        assertEquals("https://primary.test/v1", parsed.baseUrl)
        assertEquals(listOf("https://backup.test/v1", "https://third.test/v1"), parsed.endpoints)
    }

    @Test fun flatProviderPreservesAliasesAndNestedEndpointLists() {
        val raw = """{
            "id":"relay-1", "app_type":"agy", "is_current":1,
            "endpoint":null, "baseUrl":"https://primary.test/v1", "apiKey":"", "api_key":"fixture",
            "default_model":"chat", "agent_model":"agent", "image_model":"image",
            "endpoints":["https://second.test",{"baseURL":"https://third.test/"}],
            "meta":{"apiFormat":"openai_chat","customEndpoints":{"https://fourth.test":{},"a":{"url":"https://second.test/v1"}}}
        }"""
        val route = requireNotNull(SolProviderGateway.parseCcSwitchImport(raw))
        assertEquals("relay-1", route.sourceId)
        assertEquals("agy", route.app)
        assertTrue(route.isCurrent)
        assertEquals("https://primary.test/v1", route.baseUrl)
        assertEquals("fixture", route.apiKey)
        assertEquals("chat", route.modelId)
        assertEquals("agent", route.agentModel)
        assertEquals("image", route.imageModel)
        assertEquals(SolProviderGateway.PROTO_OPENAI, route.protocol)
        assertEquals(listOf("https://second.test/v1", "https://third.test/v1", "https://fourth.test/v1"), route.endpoints)
        val link = "ccswitch://v1/import?app=agy&endpoint=https://one.test&endpoint=https://two.test" +
            "&endpoints=https://three.test&endpoints=https://two.test&customEndpoints=https://four.test"
        val deepLink = requireNotNull(SolProviderGateway.parseCcSwitchImport(link))
        assertEquals("https://one.test/v1", deepLink.baseUrl)
        assertEquals(SolProviderGateway.PROTO_GEMINI, deepLink.protocol)
        assertEquals(listOf("https://two.test/v1", "https://three.test/v1", "https://four.test/v1"), deepLink.endpoints)
    }

    @Test fun embeddedSettingsUseAppDefaultsAndExplicitModelPrecedence() {
        fun parse(app: String, json: String, extra: String = ""): SolProviderGateway.ImportedProvider {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
            return requireNotNull(SolProviderGateway.parseCcSwitchImport("ccswitch://v1/import?app=$app&config=$encoded$extra"))
        }
        val agyJson = """{"env":{"GEMINI_API_KEY":"fixture","GOOGLE_GEMINI_BASE_URL":"https://gemini.test/v1beta","GEMINI_MODEL":"fallback"},"config":{"model":{"name":"selected"}}}"""
        val agy = parse("agy", agyJson)
        assertEquals("selected", agy.modelId)
        assertEquals("fixture", agy.apiKey)
        assertEquals("https://gemini.test/v1beta", agy.baseUrl)
        assertEquals(SolProviderGateway.PROTO_GEMINI, agy.protocol)
        assertEquals("outer", parse("agy", agyJson, "&model=outer").modelId)
        val gateway = parse("agy", """{"gateway":{"models":["first","second"],"defaultModel":"second"}}""",
            "&endpoint=https://gemini.test/v1beta&apiKey=outer")
        assertEquals("second", gateway.modelId)
        assertEquals("outer", gateway.apiKey)
        val claude = parse("claude", """{"env":{"ANTHROPIC_BASE_URL":"https://claude.test","ANTHROPIC_AUTH_TOKEN":"fixture","ANTHROPIC_DEFAULT_SONNET_MODEL":"primary"}}""")
        assertEquals(SolProviderGateway.PROTO_ANTHROPIC, claude.protocol)
        assertEquals("primary", claude.modelId)
        assertEquals("fixture", claude.apiKey)
        val codex = parse("codex", """{"auth":{"OPENAI_API_KEY":"fixture"},"config":"model = 'chat'\n[model_providers.custom]\nbase_url = 'https://codex.test'\nwire_api = 'chat'"}""")
        assertEquals(SolProviderGateway.PROTO_OPENAI, codex.protocol)
        assertEquals("https://codex.test/v1", codex.baseUrl)
        assertEquals("fixture", codex.apiKey)
        val copilot = parse("copilot", """{"provider":{"baseUrl":"https://relay.test","bearerToken":"fixture"},"models":[{"id":"chat"}]}""")
        assertEquals(SolProviderGateway.PROTO_OPENAI, copilot.protocol)
        assertEquals("chat", copilot.modelId)
        assertEquals("fixture", copilot.apiKey)
    }

    @Test fun tomlUsesOnlyTheSelectedProviderAndRejectsAmbiguousTables() {
        val toml = """
            model_provider = "selected"
            model = "chat"
            [model_providers.unrelated]
            base_url = "https://unrelated.test/v1"
            wire_api = "responses"
            experimental_bearer_token = "unrelated"
            [model_providers.selected]
            base_url = "https://selected.test/v1"
            wire_api = "chat"
            experimental_bearer_token = "selected-only"
            [agents]
            default_subagent_model = "agent"
        """.trimIndent()
        fun parse(config: String, app: String = "codex"): SolProviderGateway.ImportedProvider? {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(config.toByteArray())
            return SolProviderGateway.parseCcSwitchImport("ccswitch://v1/import?app=$app&configFormat=toml&config=$encoded")
        }
        val route = requireNotNull(parse(toml))
        assertEquals("https://selected.test/v1", route.baseUrl)
        assertEquals(SolProviderGateway.PROTO_OPENAI, route.protocol)
        assertEquals("chat", route.modelId)
        assertEquals("agent", route.agentModel)
        assertEquals("selected-only", route.apiKey)
        assertEquals(null, parse(toml.substringAfter('\n')))
        assertEquals(null, parse(toml.replaceFirst("\"selected\"", "\"missing\"")))
        val grok = requireNotNull(parse("[models]\ndefault = 'selected'\n[model.\"selected\"]\nmodel='chat'\nbase_url='https://grok.test'\napi_key='fixture'", "grokbuild"))
        assertEquals(SolProviderGateway.PROTO_OPENAI_RESPONSES, grok.protocol)
        assertEquals("chat", grok.modelId)
        assertEquals("fixture", grok.apiKey)
    }

    @Test fun rejectedDesktopCardsCannotFallBackToFlatKeys() {
        val invalid = listOf(
            """{"settingsConfig":"broken","baseUrl":"https://fallback.test","apiKey":"fallback"}""",
            """{"settingsConfig":{},"apiKey":"fallback"}""",
            """{"settingsConfig":{"baseUrl":"https://relay.test"},"meta":{"providerType":"codex_oauth"},"token":"fallback"}""",
            """{"settingsConfig":{"baseUrl":"https://relay.test","auth":{"auth_mode":"chatgpt","tokens":{}}}}""",
            """{"baseUrl":"https://relay.test","resource":"mcp"}""",
            "ccswitch://v1/import?config=broken&endpoint=https://fallback.test",
            "ccswitch://v1/import?endpoint=ftp://relay.test&apiKey=fixture",
            "ccswitch://v1/import?endpoint=https://primary.test,ftp://bad.test",
            "ccswitch://v1/import?endpoint=https://primary.test&endpoints=https://user:password@bad.test",
            """{"settingsConfig":{"baseUrl":"{env:RELAY}","apiKey":"fixture"}}""",
            "solnext://v1/other?endpoint=https://fallback.test",
        )
        invalid.forEach { assertEquals(null, SolProviderGateway.parseCcSwitchImport(it)) }
    }

    @Test fun ccSwitchAppNativeProtocolFieldsAndExplicitProtocolPrecedenceAreRecognized() {
        fun parse(json: String) = requireNotNull(SolProviderGateway.parseCcSwitchImport(json))

        val openCode = parse(
            """{"name":"OpenCode relay","appType":"opencode","settingsConfig":{"npm":"@ai-sdk/openai-compatible","options":{"baseURL":"https://open-code.test/v1","apiKey":"open-code-key"},"models":{"vendor/chat":{"name":"Chat"}}}}""",
        )
        assertEquals(SolProviderGateway.PROTO_OPENAI, openCode.protocol)
        assertEquals("https://open-code.test/v1", openCode.baseUrl)
        assertEquals("open-code-key", openCode.apiKey)
        assertEquals("vendor/chat", openCode.modelId)

        val native = parse(
            """{"name":"Claude card","appType":"claude","settingsConfig":{"api":"openai-completions","env":{"ANTHROPIC_AUTH_TOKEN":"key","ANTHROPIC_MODEL":"chat"}},"meta":{"apiFormat":"openai_responses"}}""",
        )
        assertEquals(SolProviderGateway.PROTO_OPENAI_RESPONSES, native.protocol)

        val invalidTopLevelFallsBackToMetadata = parse(
            """{"name":"Claude card","protocol":"future-mode","settingsConfig":{"env":{"ANTHROPIC_AUTH_TOKEN":"key","ANTHROPIC_MODEL":"chat"}},"meta":{"apiFormat":"anthropic"}}""",
        )
        assertEquals(SolProviderGateway.PROTO_ANTHROPIC, invalidTopLevelFallsBackToMetadata.protocol)

        val rootApiFormatWins = parse(
            """{"name":"Explicit format","protocol":"openai_chat","apiFormat":"openai_responses","settingsConfig":{"baseUrl":"https://relay.test/v1","apiKey":"key","model":"chat"},"meta":{"apiFormat":"anthropic"}}""",
        )
        assertEquals(SolProviderGateway.PROTO_OPENAI_RESPONSES, rootApiFormatWins.protocol)
    }

    @Test fun ccswitchProtocolAliasesCoverNativeAppValues() {
        val expected = mapOf(
            "openai-chat" to SolProviderGateway.PROTO_OPENAI,
            "openai-completions" to SolProviderGateway.PROTO_OPENAI,
            "@ai-sdk/openai-compatible" to SolProviderGateway.PROTO_OPENAI,
            "openai-responses" to SolProviderGateway.PROTO_OPENAI_RESPONSES,
            "codex_responses" to SolProviderGateway.PROTO_OPENAI_RESPONSES,
            "anthropic-messages" to SolProviderGateway.PROTO_ANTHROPIC,
            "google-generative-ai" to SolProviderGateway.PROTO_GEMINI,
            "google-genai" to SolProviderGateway.PROTO_GEMINI,
            "@ai-sdk/google" to SolProviderGateway.PROTO_GEMINI,
        )
        expected.forEach { (wire, protocol) ->
            val parsed = requireNotNull(SolProviderGateway.parseCcSwitchImport(
                "ccswitch://v1/import?resource=provider&endpoint=https%3A%2F%2Frelay.test%2Fv1&apiKey=key&protocol=$wire",
            ))
            assertEquals(wire, protocol, parsed.protocol)
        }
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
            assertEquals("", selected.apiKey)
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
