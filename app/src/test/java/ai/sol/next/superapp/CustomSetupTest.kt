// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolProviderGateway as Gateway
import org.junit.Assert.*
import org.junit.Test

class CustomSetupTest {
    private val relay = "https://relay.test/vendor/v1"
    private val fixture = "test-" + "sample_42".repeat(2)

    @Test fun customOriginAndSecretAreExtractedLocallyWithoutChangingThePrefix() {
        for (input in listOf(
            "$relay $fixture", "$fixture\n$relay", "BASE_URL=$relay\nAPI_KEY='$fixture'",
            "export OPENAI_BASE_URL=\"$relay/\"\nexport OPENAI_API_KEY=\"$fixture\"",
            "接口地址：$relay，密钥：$fixture", "API URL: $relay\nAuthorization: Bearer $fixture",
            """{"baseUrl":"$relay","apiKey":"$fixture"}""",
        )) {
            val d = checkNotNull(CustomSetup.parse(input))
            assertEquals(relay, d.baseUrl)
            assertEquals(Gateway.PROTO_AUTO, d.protocol)
            assertTrue(d.key == fixture)
            assertEquals("", d.model)
            assertFalse(d.toString().contains(fixture))
        }
        val bare = checkNotNull(CustomSetup.parse("https://relay.test"))
        assertEquals("https://relay.test/v1", bare.baseUrl)
        assertTrue(bare.key.isEmpty())
        assertEquals("http://127.0.0.1:8080/v1", CustomSetup.parse("http://127.0.0.1:8080")?.baseUrl)
        assertNull(CustomSetup.parse(fixture))
    }

    @Test fun endpointPathsAreHintsAndLegacyWireFieldsDoNotDisableNegotiation() {
        for ((suffix, wire) in listOf(
            "/chat/completions" to Gateway.PROTO_AUTO_CHAT,
            "/responses" to Gateway.PROTO_AUTO_RESPONSES,
            "/messages" to Gateway.PROTO_ANTHROPIC,
            "/models/demo:generateContent" to Gateway.PROTO_GEMINI,
            "/models/demo:streamGenerateContent" to Gateway.PROTO_GEMINI,
        )) {
            val d = checkNotNull(CustomSetup.parse("$relay$suffix\nKEY=$fixture\n模型：demo\n速度优先"))
            assertEquals(wire, d.protocol)
            assertEquals(relay, d.baseUrl)
            assertEquals("demo", d.model)
            assertEquals("fast", d.preference)
        }
        val json = """{"base_url":"$relay","api_key":"$fixture","model":"org/my.model:trial","wire_api":"responses"}"""
        val explicit = checkNotNull(CustomSetup.parse(json))
        assertEquals(Gateway.PROTO_AUTO, explicit.protocol)
        assertEquals("org/my.model:trial", explicit.model)
        assertEquals("demo", CustomSetup.parse("$relay/models/demo:generateContent")?.model)
    }

    @Test fun ambiguousOrUnsafeEndpointsCannotBecomeCustomRequests() {
        for (input in listOf(
            "relay.test $fixture", "https://another.test $relay $fixture", "$relay $fixture other-token-42",
            "$relay KEY=$fixture token=$fixture", "http://relay.test $fixture", "$relay?key=$fixture",
            "$relay#token", "https://account:pass@relay.test $fixture", "https://relay.test/%2E%2E/service",
            "https://relay.test/../vendor", "https://api.openai.com/v1", "https://api.openai.com.evil.test",
            "https://generativelanguage.googleapis.com/v1beta", "https://relay.test:0/v1", "https://relay.test/$fixture $fixture",
            "$relay KEY=YOUR_API_KEY", "$relay KEY=sk-xxxxx", "$relay KEY=sk-proj-$fixture", "$relay KEY=AQ.$fixture",
            "$relay/responses protocol=gemini", "$relay protocol=unknown", "$relay/models/demo:generateContent model=other",
            """{"baseUrl":"$relay","apiKey":"$fixture","apiKey":"something-else"}""",
            """{"baseUrl":"$relay","endpoint":"https://second.test","apiKey":"$fixture"}""",
        )) assertNull(CustomSetup.parse(input))
    }

    @Test fun arbitraryChatAliasesAreRetainedButUnusableAndNonChatEntriesAreNotTested() {
        val models = listOf("user/pos-8b:trial", "custom-alias", "org/fast:free", "v2.5-XL-Instruct",
            "org/model-tts", "org/text-embedding-3", "custom-hidden", "org/my-pro", "video-v2",
            "../bad", "bad?token", "x//y", "deepseek-chat", "org/fast:free")
        val facts = listOf(
            Gateway.ModelMetadata("custom-hidden", outputModalities = listOf("image")),
            Gateway.ModelMetadata("custom-alias", inputModalities = listOf("text", "image")),
        )
        fun ranked(pref: String) = CustomSetup.rank(relay, models, facts, pref)
        assertEquals(setOf("user/pos-8b:trial", "custom-alias", "org/fast:free", "v2.5-XL-Instruct", "org/my-pro", "deepseek-chat"),
            ranked("balanced").toSet())
        assertEquals(listOf("org/fast:free"), ranked("free"))
        assertEquals(listOf("custom-alias"), ranked("vision"))
        assertEquals("org/my-pro", ranked("quality").first())
        assertEquals("org/fast:free", ranked("fast").first())
        assertTrue(CustomSetup.rank("http://relay.test", models, facts, "balanced").isEmpty())
    }
}
