// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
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
}
