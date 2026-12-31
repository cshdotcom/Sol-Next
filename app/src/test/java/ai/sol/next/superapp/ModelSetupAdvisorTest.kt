// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolProviderGateway.ModelMetadata
import ai.sol.next.superapp.ModelSetupAdvisor.Provider
import org.junit.Assert.*
import org.junit.Test

class ModelSetupAdvisorTest {
    private val advisor = ModelSetupAdvisor
    private val sample = "fixture_".repeat(5)
    private val generic = "sk-" + sample
    private val google = "AQ." + sample

    @Test fun advertisedToolsAndRealReasoningLevelsGuideAutomaticSetup() {
        val base = "https://relay.invalid/v1"
        val ids = listOf("chat-flash", "code-mini", "team/engine", "team/better", "audio-model")
        val facts = listOf(
            ModelMetadata(ids[0], supportsTools = false, supportsReasoning = false),
            ModelMetadata(ids[2], supportsTools = true),
            ModelMetadata(ids[3], supportsTools = true, supportsReasoning = true,
                reasoningEfforts = listOf("none", "low", "deep", "max")),
            ModelMetadata(ids[4], supportsTools = true, outputModalities = listOf("audio")),
        )
        assertEquals(listOf(ids[3], ids[2], ids[1], ids[0]), CustomSetup.rankCatalog(base, ids, facts))
        assertEquals("deep", advisor.recommendedEffort(base, ids[3], facts))
        assertEquals("low", advisor.recommendedEffort(base, ids[3], facts, "fast"))
        assertEquals("max", advisor.recommendedEffort(base, ids[3], facts, "quality"))
        assertEquals("none", advisor.recommendedEffort(base, ids[0], facts))
        assertEquals("auto", advisor.recommendedEffort(base, "unknown-model", facts))
    }

    @Test fun vendorKeysAndEnvAssignmentsAreLocalAndDoNotLeakThroughLogsOrPreferences() {
        for ((provider, key) in listOf(
            Provider.GOOGLE to "AIza" + sample, Provider.GOOGLE to google,
            Provider.OPENAI to "sk-proj-" + sample, Provider.ANTHROPIC to "sk-ant-" + sample,
            Provider.OPENROUTER to "sk-or-v1-" + sample,
        )) {
            for (input in listOf(key, "KEY='$key'", "请自动配置 $key，速度优先")) {
                val d = advisor.parse(input)
                assertFalse(d.conflict)
                assertEquals(provider, d.provider)
                assertTrue(key == d.key)
                assertFalse(d.toString().contains(sample))
                assertFalse(d.preference.contains(sample))
            }
        }
        val d = advisor.parse("export GEMINI_API_KEY=\"$google\"\n读屏优先")
        assertEquals(Provider.GOOGLE, d.provider)
        assertEquals("vision", d.preference)
        assertEquals("quality", advisor.parse("模型能力优先 $google").preference)
        assertEquals("fast", advisor.parse("想要响应快 $google").preference)
        assertEquals("balanced", advisor.parse("sk-proj-" + sample + "-free-fast").preference)
    }

    @Test fun ambiguousKeysNeedAnExplicitProvider() {
        val unknown = advisor.parse(generic)
        assertFalse(unknown.conflict)
        assertTrue(unknown.key == generic)
        assertNull(unknown.provider)
        for (input in listOf("DEEPSEEK_API_KEY=$generic", "deepseek $generic", "深度求索：$generic",
            "https://api.deepseek.com/v1/chat/completions\nKEY=$generic")) {
            val draft = advisor.parse(input)
            assertFalse(draft.conflict)
            assertEquals(Provider.DEEPSEEK, draft.provider)
        }
        assertEquals(Provider.GOOGLE, advisor.parse("https://generativelanguage.googleapis.com/v1beta/openai $google").provider)
        assertEquals(Provider.ANTHROPIC, advisor.parse("用 Claude").provider)
        assertTrue(advisor.parse("给我配一个便宜的模型").key.isEmpty())
    }

    @Test fun conflictingKeysLabelsAndUntrustedOriginsCannotBeProbed() {
        for (input in listOf(
            "$google\n$generic", "OpenAI $google", "OpenAI DeepSeek $generic", "OPENAI_API_KEY=$google",
            "https://api.openai.com.example/v1 $generic", "https://attacker@api.openai.com $generic",
            "https://api.openai.com:8443/v1 $generic", "http://api.openai.com/v1 $generic",
            "https://untrusted.example/v1 $google", "OTHER_API_KEY=$google", "127.0.0.1:9000 $google",
            "https://api.openai.com/v1?key=$generic", "x".repeat(8200) + google,
        )) {
            val d = advisor.parse(input)
            assertTrue(d.conflict)
            assertTrue(d.key.isEmpty())
            assertNull(d.provider)
        }
    }

    @Test fun onlyActualChatCandidatesAreRankedAndSpecialistsStayOut() {
        val models = listOf("models/gemini-2.5-flash-image", "gemini-live-flash", "gemini-embedding-001",
            "gemini-3-flash-preview-tts", "models/gemini-3-pro", "gemini-2.5-flash", "gemini-3-pro",
            "gemini-other", "gemini-4-invalid#x", "gemini-4/../../other", "gpt-5")
        val facts = listOf(ModelMetadata("gemini-other", supportsGenerateContent = false),
            ModelMetadata("gemini-2.5-flash", inputModalities = listOf("text")),
            ModelMetadata("models/gemini-3-pro", inputModalities = listOf("text", "image")))
        fun rank(hint: String) = advisor.rank(Provider.GOOGLE, models, facts, hint)
        assertEquals(listOf("gemini-2.5-flash", "gemini-3-pro"), rank("fast"))
        assertEquals("gemini-3-pro", rank("quality").first())
        assertEquals(listOf("gemini-3-pro"), rank("vision"))
        assertTrue(rank("免费").isEmpty())
    }

    @Test fun routingPolicyAndFreePreferenceKeepTheEnteredAccountBoundary() {
        val choices = listOf("openai/gpt-5", "google/gemini-2.5-flash:free", "unknown/embed-text:free")
        assertEquals(listOf("google/gemini-2.5-flash:free"), advisor.rank(Provider.OPENROUTER, choices, emptyList(), "free"))
        assertEquals(listOf("deepseek-flash", "deepseek-chat", "deepseek-reasoner"), advisor.rank(Provider.DEEPSEEK,
            listOf("deepseek-chat", "deepseek-reasoner", "deepseek-flash"), emptyList(), "balanced"))
        assertEquals(listOf("gpt-5-mini", "gpt-5"), advisor.rank(Provider.OPENAI,
            listOf("gpt-5", "gpt-image-1", "gpt-5-mini", "gpt-4o-realtime-preview"), emptyList(), "fast"))
        assertEquals("claude-opus-4-6", advisor.rank(Provider.ANTHROPIC,
            listOf("claude-opus-4-6", "claude-haiku-4-5"), emptyList(), "quality").first())
    }
}
