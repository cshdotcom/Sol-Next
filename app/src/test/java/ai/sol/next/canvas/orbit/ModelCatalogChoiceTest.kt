// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelCatalogChoiceTest {
    private val base = "https://relay.test/v1"
    private val chat = "ywd/z-ai/glm-5.3-flash"

    @Test fun automaticChatPreservesProviderIdsAndFavorsTools() {
        val facts = listOf(
            ModelMetadata("first", supportsTools = false),
            ModelMetadata(chat, supportsTools = true, inputModalities = listOf("text", "image")),
            ModelMetadata("unavailable", supportsTools = true, supportsReasoning = true),
        )
        val models = listOf("text-embedding-3-small", "first", chat)
        assertEquals(chat, ModelCatalogChoice.choose(base, "chat", models, facts))
        assertEquals(chat, ModelCatalogChoice.choose(base, "agent", models, facts))
        assertEquals(chat, ModelCatalogChoice.choose(base, "vision", models, facts))
        assertNull(ModelCatalogChoice.choose(base, "agent", listOf("first"), facts))
        assertNull(ModelCatalogChoice.choose(base, "chat", emptyList(), facts))
    }

    @Test fun specialistOutputsNeverBecomeChatByBeingFirst() {
        val models = listOf("render", "narrate", "film", "words")
        val facts = models.zip(listOf("image", "audio", "video", "text")).map { (id, modality) ->
            ModelMetadata(id, outputModalities = listOf(modality))
        }
        assertEquals("words", ModelCatalogChoice.choose(base, "chat", models, facts))
        assertEquals("render", ModelCatalogChoice.choose(base, "image", models, facts))
        assertEquals("narrate", ModelCatalogChoice.choose(base, "voice", models, facts))
        assertEquals("film", ModelCatalogChoice.choose(base, "video", models, facts))
        assertNull(ModelCatalogChoice.choose(base, "chat", models.dropLast(1), facts))
    }

    @Test fun supportsOllamaTagsAndGoogleResourceNames() {
        assertEquals("qwen3:8b", ModelCatalogChoice.choose("http://127.0.0.1:11434/v1", "chat",
            listOf("nomic-embed-text", "qwen3:8b"), emptyList()))
        assertEquals("gemini-2.5-flash", ModelCatalogChoice.choose("https://generativelanguage.googleapis.com/v1beta",
            "chat", listOf("models/gemini-embedding-001", "models/gemini-2.5-flash"), emptyList()))
    }

    @Test fun catalogWireOverridesDomainDefaultsOnlyForTheExactTestedModel() {
        val info = ModelMetadata(chat, advertisedWire = Gateway.PROTO_OPENAI)
        assertEquals(listOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES),
            modelProbeWires(base, Gateway.PROTO_NEWAPI, chat, info))
        assertEquals(listOf(Gateway.PROTO_OPENAI_RESPONSES, Gateway.PROTO_OPENAI),
            modelProbeWires(base, Gateway.PROTO_NEWAPI, "other", info))
        assertEquals(listOf(Gateway.PROTO_OPENAI_RESPONSES),
            modelProbeWires("https://api.openai.com/v1", Gateway.PROTO_AUTO, chat, info))
    }

    @Test fun providerTypeSurvivesLegacyFormatsAndPrivatePathsStaySpecific() {
        assertEquals(Gateway.PROTO_NEWAPI, providerHint("newapi", Gateway.PROTO_OPENAI))
        assertEquals(Gateway.PROTO_SUB2API, providerHint("sub2api", Gateway.PROTO_AUTO))
        assertEquals(Gateway.PROTO_AUTO_CHAT, providerHint("newapi", Gateway.PROTO_AUTO_CHAT))
        val mode = Gateway.automaticProtocol("$base/chat/completions", Gateway.PROTO_OPENAI_RESPONSES, chat)
        assertEquals(listOf(Gateway.PROTO_OPENAI, Gateway.PROTO_OPENAI_RESPONSES), modelProbeWires(base, mode, chat))
        assertEquals(listOf(Gateway.PROTO_OPENAI_RESPONSES, Gateway.PROTO_OPENAI),
            modelProbeWires(base, Gateway.PROTO_NEWAPI, chat))
        assertEquals(listOf(Gateway.PROTO_ANTHROPIC), modelProbeWires(base, Gateway.PROTO_ANTHROPIC, "opaque"))
        assertEquals(listOf(Gateway.PROTO_OPENAI_RESPONSES),
            modelProbeWires("https://api.openai.com/v1", Gateway.PROTO_AUTO, "gpt-4o"))
    }

    @Test fun connectivityRetriesOnlyTheProvenMissingMethodOnAnAutomaticRoute() = runBlocking {
        val proof = """{"error":{"code":"unsupported_protocol","message":"Chat Completions API is not supported","submitted":false}}"""
        val replies = mutableListOf<String>()
        suspend fun check(mode: String, error: String, vararg paths: String) {
            replies.clear()
            val stub = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                replies.add(request.url.toString())
                val first = replies.size == 1
                val answer = if (request.url.encodedPath.endsWith("/responses"))
                    """{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"1"}]}]}"""
                else """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"1"}}]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
                    .code(if (first) 403 else 200)
                    .body((if (first) error else answer).toResponseBody("application/json".toMediaType())).build()
            }.build()
            val result = probeCustomModelConnectivity(base, chat, "fixture-only", mode, transport = stub)
            assertEquals(paths.map { "$base/$it" }, replies)
            assertEquals(paths.size == 2, result.first)
        }
        check(Gateway.PROTO_AUTO_CHAT, proof, "chat/completions", "responses")
        check(Gateway.PROTO_AUTO, proof.replace("Chat Completions", "Responses"), "responses", "chat/completions")
        check(Gateway.PROTO_AUTO_CHAT, proof.replace("false", "true"), "chat/completions")
        check(Gateway.PROTO_OPENAI, proof, "chat/completions")
    }

    @Test fun onlyACompleteAnswerOnAnAutomaticRouteCanTeachTheChatProtocol() = runBlocking {
        val rejected = """{"error":{"code":"unsupported_protocol","message":"Responses API is not supported","submitted":false}}"""
        val good = """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"hello"}}]}"""
        for (payload in listOf(good, "{}", """{"error":"denied"}""", "<html>login</html>", good.replace("stop", "length"))) {
            val verified = mutableListOf<String>()
            val stub = OkHttpClient.Builder().addInterceptor { chain ->
                val first = chain.request().url.encodedPath.endsWith("/responses")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("test")
                    .code(if (first) 403 else 200)
                    .body((if (first) rejected else payload).toResponseBody("application/json".toMediaType())).build()
            }.build()
            val result = probeCustomModelConnectivity(base, chat, "fixture-only", Gateway.PROTO_AUTO, transport = stub,
                onVerified = { verified.add(it) })
            assertEquals(payload == good, result.first)
            assertEquals(if (payload == good) listOf(Gateway.PROTO_OPENAI) else emptyList<String>(), verified)
        }
        assertEquals(true, selectableCustomChatModel("team/deepseek-private", base, listOf(chat)))
        assertEquals(false, selectableCustomChatModel("deepseek-private", "https://api.deepseek.com/v1", listOf(chat)))
    }
}
