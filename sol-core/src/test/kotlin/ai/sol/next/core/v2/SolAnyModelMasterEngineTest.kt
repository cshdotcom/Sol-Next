/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import ai.sol.next.core.net.SolUniversalModelAdapter
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolAnyModelMasterEngineTest {

    @Test
    fun visionCapabilityIsConsistentAcrossProviderAliasesAndTextOnlySiblings() {
        val visionModels = listOf(
            "deepseek-flash",
            "deepseek-v4.1-flash-1214",
            "vendor/deepseek-v4.1-flash:free",
            "deepseek-v41-flash-20261222",
            "qwen3-vl-8b",
            "claude-sonnet-4-5",
            "gpt-4o",
            "gemini-2.5-pro",
        )
        for (model in visionModels) {
            assertTrue("Expected image support for $model", SolAnyModelMasterEngine.isKnownVisionModel(model))
            assertFalse("Vision model cannot be classified text-only: $model",
                SolAnyModelMasterEngine.isKnownTextOnlyModel(model))
        }
        val textOnlyModels = listOf("deepseek-r1", "deepseek-v3.2", "o1-mini", "o3-mini", "glm-4-flash")
        for (model in textOnlyModels) {
            assertFalse("Expected text-only capability for $model", SolAnyModelMasterEngine.isKnownVisionModel(model))
            assertTrue("Expected text-only classification for $model",
                SolAnyModelMasterEngine.isKnownTextOnlyModel(model))
        }
    }

    @Test
    fun normalizesEveryModelFamilyAndThinkingIntensitySafely() {
        // 1. Anthropic Claude with high thinking: sets thinking budget, ensures max_tokens > budget, disables temperature
        val claudeHigh = SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = "https://api.anthropic.com/v1",
            model = "claude-sonnet-4-5",
            userThinkingIntensity = "high",
            turnIndex = 0,
        )
        assertEquals(SolAnyModelMasterEngine.ModelFamily.ANTHROPIC, claudeHigh.family)
        assertEquals(6144, claudeHigh.anthropicThinkingBudget)
        assertTrue(claudeHigh.anthropicMinMaxTokens > 6144)
        assertFalse(claudeHigh.allowTemperature)

        // Claude fast continuation caps thinking cleanly for speed
        val claudeCont = SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = "https://api.anthropic.com/v1",
            model = "claude-sonnet-4-5",
            userThinkingIntensity = "high",
            turnIndex = 2,
        )
        assertEquals(2048, claudeCont.anthropicThinkingBudget)
        assertEquals("fast_continue", claudeCont.effectivePhase)

        // 2. OpenAI o3/o4/gpt-5 NEVER receives invalid "none" or temperature
        val o4None = SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = "https://api.openai.com/v1",
            model = "o4-mini",
            userThinkingIntensity = "none",
            turnIndex = 0,
        )
        assertEquals(SolAnyModelMasterEngine.ModelFamily.OPENAI_REASONING, o4None.family)
        assertEquals("low", o4None.openAiReasoningEffort)
        assertFalse(o4None.allowTemperature)

        // 3. Local Ollama / Qwen never sends unsupported reasoning_effort
        val ollamaHigh = SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "qwen3:14b",
            userThinkingIntensity = "high",
            turnIndex = 0,
        )
        assertNull(ollamaHigh.openAiReasoningEffort)

        // 4. DeepSeek auto escalates to high on recovery after stall
        val dsRecovery = SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
            userThinkingIntensity = "auto",
            turnIndex = 3,
            consecutiveFailures = 1,
        )
        assertEquals("high", dsRecovery.openAiReasoningEffort)
        assertEquals("recovery", dsRecovery.effectivePhase)
    }

    @Test
    fun validToolDataRemainsOpaqueAcrossNormalizationAndTextRecovery() {
        val raw = """{ "id":"#12","from_id":"#2","to_id":"#3","text":"<think>literal</think>,] ,}",
            "items":[{"node_id":"#004","element_id":"#9","text":"</think>"}] }"""
        val expected = Json.parseToJsonElement(raw)
        assertEquals(raw, SolUniversalModelAdapter.repairToolArgsJson(raw))
        assertEquals(raw, SolUniversalModelAdapter.repairToolArgsJson(raw, "lookup"))
        for (wrapped in listOf(JsonPrimitive(raw).toString(), "```json\n$raw\n```")) {
            val fixed = SolUniversalModelAdapter.repairToolArgsJson(wrapped, "lookup")
            assertEquals(expected, Json.parseToJsonElement(fixed))
        }
        assertEquals("lookup" to raw, SolAnyModelMasterEngine.normalizeGroundedToolName("functions.lookup", raw))
        val envelope = """{"name":"lookup","arguments":$expected}"""
        val hidden = """<think>{"name":"hidden","arguments":{}}</think>"""
        for (wire in listOf(
            "$hidden<tool_call>$envelope</tool_call>",
            "[$envelope]",
            """{"name":"lookup","arguments":${JsonPrimitive(raw)}}""",
            "<function=lookup>$expected</function>",
        )) {
            val action = SolAnyModelMasterEngine.recoverActionsFromText(wire).single()
            assertEquals("lookup", action.name)
            assertEquals(expected, Json.parseToJsonElement(action.argumentsJson))
        }
    }

    @Test
    fun onlyUiHandleFieldsAndKnownChainStepsConvertHashNumbers() {
        fun normalize(name: String, raw: String) = Json.parseToJsonElement(
            SolAnyModelMasterEngine.normalizeGroundedToolName(name, raw).second,
        ).jsonObject
        val click = normalize("functions.tap", """{"element_id":"#12","data":{"id":"#6"}}""")
        assertEquals(JsonPrimitive(12), click["id"])
        assertEquals(JsonPrimitive("#6"), click.getValue("data").jsonObject["id"])
        val gesture = normalize("ui_gesture", """{"kind":"drag","from_id":"#1","to_id":"#02","text":"#3"}""")
        assertEquals(JsonPrimitive(1), gesture["from_id"])
        assertEquals(JsonPrimitive(2), gesture["to_id"])
        assertEquals(JsonPrimitive("#3"), gesture["text"])
        val steps = normalize("ui_action_chain", """{"steps":[
            {"op":"type","id":"#7","text":"<think>literal</think>"},
            {"op":"lookup","id":"#8"}]}""").getValue("steps").jsonArray
        assertEquals(JsonPrimitive(7), steps[0].jsonObject["id"])
        assertEquals(JsonPrimitive("<think>literal</think>"), steps[0].jsonObject["text"])
        assertEquals(JsonPrimitive("#8"), steps[1].jsonObject["id"])
        val malformed = """{id: '#12', active: True,}"""
        assertEquals(JsonPrimitive("#12"), normalize("lookup", malformed)["id"])
        assertEquals(JsonPrimitive(12), normalize("ui_click", malformed)["id"])
    }

    @Test
    fun recoversToolCallsAcrossAllFallbackFormatsAfterStrippingThinkTags() {
        // XML <tool_call> after <think> block (Qwen / Ollama / DeepSeek-R1)
        val xmlOut = """
            <think>Let me analyze the screen carefully and choose the Search button.</think>
            <tool_call>{"name": "os_tap", "arguments": {"id": "#12",}}</tool_call>
        """.trimIndent()
        val xmlActions = SolAnyModelMasterEngine.recoverActionsFromText(xmlOut)
        assertEquals(1, xmlActions.size)
        assertEquals("os_tap", xmlActions[0].name)
        assertEquals("xml_tag", xmlActions[0].sourceFormat)
        assertTrue(xmlActions[0].argumentsJson.contains("12"))

        // Compact NDJSON multi-step output
        val ndjsonOut = """
            <think>I will open Settings then scroll down.</think>
            {"op":"open","target":"Settings"}
            {"op":"scroll","target":"down"}
        """.trimIndent()
        val ndActions = SolAnyModelMasterEngine.recoverActionsFromText(ndjsonOut)
        assertEquals(2, ndActions.size)
        assertEquals("open", ndActions[0].name)
        assertEquals("scroll", ndActions[1].name)
        assertNotNull(ndActions[1].argumentsJson)

        // Fenced markdown JSON with trailing comma
        val fencedOut = """
            Sure, I'll tap Continue now:
            ```json
            {"tool": "tap", "target": "Continue",}
            ```
        """.trimIndent()
        val fencedActions = SolAnyModelMasterEngine.recoverActionsFromText(fencedOut)
        assertEquals(1, fencedActions.size)
        assertEquals("tap", fencedActions[0].name)
        assertEquals("fenced_json", fencedActions[0].sourceFormat)
    }
}
