// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.json.SseJsonDeltaFastPath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SseJsonDeltaFastPathTest {
    private fun astFields(raw: String, paths: List<String>): List<SseJsonDeltaFastPath.Field> {
        val root = Json.parseToJsonElement(raw)
        return paths.map { path ->
            var current: JsonElement? = root
            for (part in path.split('.')) {
                current = when (val value = current) {
                    is JsonObject -> value[part]
                    is JsonArray -> part.toIntOrNull()?.let { index -> value.getOrNull(index) }
                    else -> null
                }
                if (current == null) break
            }
            val primitive = current as? JsonPrimitive
            SseJsonDeltaFastPath.Field(
                present = current != null,
                string = primitive?.takeIf { it.isString }?.content,
                scalar = primitive?.content,
                isString = primitive?.isString == true,
            )
        }
    }

    private fun percentile(samples: LongArray, fraction: Double): Long {
        samples.sort()
        return samples[((samples.size - 1) * fraction).toInt()]
    }

    @Test
    fun extractsEscapedAnthropicTextDeltaWithoutAst() {
        val raw = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"\u4f60\u597d\n"}}"""
        val fields = SseJsonDeltaFastPath.scan(
            raw,
            listOf("type", "index", "delta.type", "delta.text", "error", "delta.error"),
        )!!
        assertEquals("content_block_delta", fields[0].string)
        assertEquals("0", fields[1].scalar)
        assertEquals("text_delta", fields[2].string)
        assertEquals("你好\n", fields[3].string)
        assertTrue(!fields[4].present && !fields[5].present)
    }

    @Test
    fun extractsOnlyPlainGeminiTextAndRejectsComplexFrame() {
        val plain = """{"candidates":[{"content":{"parts":[{"text":"hello"}]}}]}"""
        val paths = listOf(
            "candidates.0.content.parts.0.text", "candidates.0.content.parts.1", "candidates.1",
            "candidates.0.finishReason", "candidates.0.content.parts.0.functionCall",
            "candidates.0.content.parts.0.thought", "usageMetadata", "error",
        )
        val fields = SseJsonDeltaFastPath.scan(plain, paths)!!
        assertEquals("hello", fields[0].string)
        assertTrue(fields.drop(1).none { it.present })

        val complex = """{"candidates":[{"content":{"parts":[{"text":"hello"}]},"finishReason":"STOP"}]}"""
        val complexFields = SseJsonDeltaFastPath.scan(complex, paths)!!
        assertTrue(complexFields[0].present)
        assertEquals("STOP", complexFields[3].string)
    }

    @Test
    fun malformedAndDuplicateTargetFramesFallBack() {
        assertNull(SseJsonDeltaFastPath.scan("{\"type\":\"content_block_delta\"", listOf("type")))
        assertNull(SseJsonDeltaFastPath.scan("{\"type\":1,\"type\":2}", listOf("type")))
    }

    @Test
    fun reportsDeterministicProviderFixtureThroughput() {
        val fixtures = linkedMapOf(
            "openai-responses" to """{"type":"response.output_text.delta","delta":"hello world"}""",
            "openai-chat" to """{"choices":[{"delta":{"content":"hello world"}}]}""",
            "anthropic" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello world"}}""",
            "gemini" to """{"candidates":[{"content":{"parts":[{"text":"hello world"}]}}]}""",
        )
        val paths = listOf(
            listOf("type", "delta"),
            listOf("choices.0.delta.content"),
            listOf("type", "index", "delta.type", "delta.text"),
            listOf("candidates.0.content.parts.0.text"),
        )
        val iterations = 10_000
        fixtures.entries.forEachIndexed { n, (name, raw) ->
            val selected = paths[n]
            val plan = SseJsonDeltaFastPath.compile(selected)
            val expected = astFields(raw, selected)
            assertEquals(expected, SseJsonDeltaFastPath.scan(raw, plan))
            repeat(1_000) { SseJsonDeltaFastPath.scan(raw, plan) }
            repeat(1_000) { astFields(raw, selected) }
            val fastSamples = LongArray(iterations)
            val fastStart = System.nanoTime()
            repeat(iterations) { i ->
                val chunkStart = System.nanoTime()
                checkNotNull(SseJsonDeltaFastPath.scan(raw, plan))
                fastSamples[i] = System.nanoTime() - chunkStart
            }
            val fastNanos = System.nanoTime() - fastStart
            val astSamples = LongArray(iterations)
            val astStart = System.nanoTime()
            repeat(iterations) { i ->
                val chunkStart = System.nanoTime()
                astFields(raw, selected)
                astSamples[i] = System.nanoTime() - chunkStart
            }
            val astNanos = System.nanoTime() - astStart
            val fastTokensPerSecond = iterations * 2.0 * 1_000_000_000.0 / fastNanos
            val astTokensPerSecond = iterations * 2.0 * 1_000_000_000.0 / astNanos
            println("stream-fastpath benchmark provider=$name iterations=$iterations fixtureTokensPerFrame=2 fastTokensPerSec=${"%.0f".format(fastTokensPerSecond)} astTokensPerSec=${"%.0f".format(astTokensPerSecond)} fastP50Ns=${percentile(fastSamples, 0.50)} fastP99Ns=${percentile(fastSamples, 0.99)} astP50Ns=${percentile(astSamples, 0.50)} astP99Ns=${percentile(astSamples, 0.99)}")
        }
    }
}
