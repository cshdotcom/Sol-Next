// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.json.SseTextDeltaDecoder
import ai.sol.next.core.json.SseTextDeltaDecoder.Protocol
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixed inputs, deterministic content and sink counts. Timings are informational, since CI CPUs
 * and GC pauses vary. Frames are client-side SSE events, not generated model tokens.
 */
class SseStreamingThroughputBenchmarkTest {
    private class Fixture(val protocol: Protocol, val visible: String, val hidden: String) {
        val frames = arrayOf(visible, hidden, visible.replace("hello world", "你好\\n\\u4e16界"), visible)
        val wire = buildString {
            repeat(COUNT) { i ->
                if (i % 128 == 0) append(": keep-alive\r\n\r\n")
                append("data: ").append(frames[i % frames.size]).append(if (i % 2 == 0) "\r\n\r\n" else "\n\n")
            }
        }.toByteArray()
    }

    private val fixtures = listOf(
        Fixture(Protocol.RESPONSES,
            """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"hello world","sequence_number":12}""",
            """{"type":"response.reasoning_summary_text.delta","item_id":"rs_1","output_index":0,"summary_index":0,"delta":"private","sequence_number":11}"""),
        Fixture(Protocol.CHAT,
            """{"id":"chatcmpl_1","object":"chat.completion.chunk","model":"deepseek-flash","choices":[{"index":0,"delta":{"content":"hello world"},"finish_reason":null}],"usage":null}""",
            """{"id":"chatcmpl_1","object":"chat.completion.chunk","model":"deepseek-flash","choices":[{"index":0,"delta":{"reasoning_content":"private"},"finish_reason":null}]}"""),
        Fixture(Protocol.ANTHROPIC,
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"hello world"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"private"}}"""),
        Fixture(Protocol.GEMINI,
            """{"candidates":[{"content":{"parts":[{"text":"hello world"}],"role":"model"},"index":0}],"modelVersion":"gemini","responseId":"response_1"}""",
            """{"candidates":[{"content":{"parts":[{"text":"private","thought":true}],"role":"model"},"index":0}],"modelVersion":"gemini","responseId":"response_1"}"""),
    )

    private class Sink {
        val visible = StringBuilder()
        val hidden = StringBuilder()
        var count = 0
        fun accept(text: String?, thought: String?) {
            text?.let(visible::append)
            thought?.let(hidden::append)
            count++
        }
    }

    // No path splitting, reflection or artificial work in the reference parser.
    private fun reference(protocol: Protocol, raw: String, sink: Sink) {
        val root = Json.parseToJsonElement(raw).jsonObject
        when (protocol) {
            Protocol.RESPONSES -> {
                val delta = root.getValue("delta").jsonPrimitive.content
                if (root.getValue("type").jsonPrimitive.content == "response.output_text.delta") sink.accept(delta, null)
                else sink.accept(null, delta)
            }
            Protocol.CHAT -> {
                val delta = root.getValue("choices").jsonArray[0].jsonObject.getValue("delta").jsonObject
                sink.accept(delta["content"]?.jsonPrimitive?.content, delta["reasoning_content"]?.jsonPrimitive?.content)
            }
            Protocol.ANTHROPIC -> {
                val delta = root.getValue("delta").jsonObject
                sink.accept(delta["text"]?.jsonPrimitive?.content, delta["thinking"]?.jsonPrimitive?.content)
            }
            Protocol.GEMINI -> {
                val part = root.getValue("candidates").jsonArray[0].jsonObject.getValue("content").jsonObject
                    .getValue("parts").jsonArray[0].jsonObject
                val text = part.getValue("text").jsonPrimitive.content
                if (part["thought"]?.jsonPrimitive?.boolean == true) sink.accept(null, text) else sink.accept(text, null)
            }
        }
    }

    private fun runBatch(fixture: Fixture, pipeline: Boolean, fast: Boolean): Long {
        val decoder = SseTextDeltaDecoder(fixture.protocol)
        val sink = Sink()
        fun accept(raw: String, from: Int) {
            if (fast) {
                check(decoder.decode(raw, from)) { "Unexpected slow path for "+fixture.protocol }
                sink.accept(decoder.text, decoder.reasoning)
            } else reference(fixture.protocol, raw.substring(from), sink)
        }
        val start = System.nanoTime()
        if (pipeline) {
            // Same UTF-8 framing, data prefix scan, decoder and sinks as the mesh stream.
            BufferedReader(InputStreamReader(fixture.wire.inputStream(), Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val from = SseTextDeltaDecoder.dataStart(line)
                    if (from >= 0) accept(line, from)
                }
            }
        } else {
            repeat(COUNT) { i -> accept(fixture.frames[i % fixture.frames.size], 0) }
        }
        val elapsed = (System.nanoTime() - start).coerceAtLeast(1)
        assertEquals(COUNT, sink.count)
        assertEquals("hello world你好\n世界hello world".repeat(COUNT / 4), sink.visible.toString())
        assertEquals("private".repeat(COUNT / 4), sink.hidden.toString())
        return elapsed
    }

    private fun benchmark(pipeline: Boolean) {
        for (fixture in fixtures) {
            val fast = LongArray(ROUNDS)
            val ast = LongArray(ROUNDS)
            repeat(2) {
                runBatch(fixture, pipeline, true)
                runBatch(fixture, pipeline, false)
            }
            // Alternate order to reduce systematic warm-up and collection bias.
            repeat(ROUNDS) { i ->
                val fastFirst = i % 2 == 0
                val first = runBatch(fixture, pipeline, fastFirst)
                val second = runBatch(fixture, pipeline, !fastFirst)
                fast[i] = if (fastFirst) first else second
                ast[i] = if (fastFirst) second else first
            }
            val fastNs = fast.sorted()[ROUNDS / 2]
            val astNs = ast.sorted()[ROUNDS / 2]
            println(String.format(Locale.US,
                "jvm-sse mode=%s provider=%s frames=%d rounds=%d medianFastFramesPerSec=%.0f medianAstFramesPerSec=%.0f speedup=%.2fx",
                if (pipeline) "pipeline" else "parser", fixture.protocol.name, COUNT, ROUNDS,
                COUNT * 1e9 / fastNs, COUNT * 1e9 / astNs, astNs.toDouble() / fastNs))
        }
    }

    @Test fun reportsFastPathAndAstFixtureThroughputForAllFourProtocols() = benchmark(pipeline = false)
    @Test fun measuresSseReaderThroughDeltaSinkAcrossAllFourProtocols() = benchmark(pipeline = true)

    @Test fun structuredFramesAndReceiptsStayWithFullProviderParser() {
        val extras = listOf("\"usage\":{\"output_tokens\":3}", "\"error\":{}", "\"usageMetadata\":{}")
        for (fixture in fixtures) {
            val decoder = SseTextDeltaDecoder(fixture.protocol)
            assertTrue(decoder.decode(fixture.visible))
            assertEquals("hello world", decoder.text)
            for (extra in extras) {
                assertFalse(decoder.decode(fixture.visible.dropLast(1) + "," + extra + "}"))
                assertEquals(null, decoder.text)
                assertEquals(null, decoder.reasoning)
            }
            assertTrue(decoder.decode(fixture.hidden))
            assertEquals(null, decoder.text)
            assertEquals("private", decoder.reasoning)
        }
    }

    companion object {
        const val COUNT = 12_000
        const val ROUNDS = 7
    }
}
