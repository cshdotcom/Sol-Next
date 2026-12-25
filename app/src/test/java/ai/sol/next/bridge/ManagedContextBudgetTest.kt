// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ManagedContextBudgetTest {
    private fun message(role: String, value: String) = buildJsonObject {
        put("role", role)
        put("content", value)
    }
    private fun call(id: String, args: String = "{}") = buildJsonObject {
        put("type", "function_call")
        put("call_id", id)
        put("name", "sol_vscreen_skydive")
        put("arguments", args)
    }
    private fun result(id: String, value: JsonElement) = buildJsonObject {
        put("type", "function_call_output")
        put("call_id", id)
        put("output", value)
    }
    private fun frame(id: String): JsonObject = buildJsonObject {
        put("type", "input_image")
        put("image_url", "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lmHkAAAAASUVORK5CYII=")
        put("detail", id)
    }
    private fun request(input: List<JsonElement>) = buildJsonObject {
        put("instructions", "禁止重复提交，状态不明先检查")
        put("input", JsonArray(input))
        put("tools", buildJsonArray {
            add(buildJsonObject {
                put("type", "function")
                put("name", "sol_vscreen_skydive")
                put("parameters", buildJsonObject { put("type", "object") })
            })
        })
    }
    private fun send(input: List<JsonElement>): List<JsonObject> {
        val wire = ManagedChatRoute.payload(request(input), "high")
        val bytes = wire.toString().toByteArray()
        assertTrue(bytes.size <= 1_048_576)
        assertEquals(wire, Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)))
        assertEquals(JsonPrimitive("go-assistant"), wire["model"])
        assertEquals(JsonPrimitive(true), wire["stream"])
        assertTrue(wire.getValue("tools").jsonArray.isNotEmpty())
        return wire.getValue("messages").jsonArray.map { it.jsonObject }
    }

    @Test fun repeatedContinueKeepsTheTaskCorrectionsAndLastReceiptWithoutChangingThread() {
        val input = mutableListOf(
            message("user", "把调查组的章节续写到草稿"),
            message("assistant", "甲😀乙\n\\\"".repeat(110_000)),
            message("user", "只追加，别改前文"),
            call("done"),
            result("done", JsonPrimitive("verified=false, 已写入第3段，需复核")),
        )
        val original = input[1].getValue("content").jsonPrimitive.content
        for (turn in listOf("继续", "分批写入", "想想办法")) {
            input += message("user", turn)
            val sent = send(input)
            val encoded = sent.toString()
            assertTrue(encoded.contains("禁止重复提交"))
            assertTrue(encoded.contains("调查组的章节"))
            assertTrue(encoded.contains("只追加"))
            assertTrue(encoded.contains("verified=false"))
            assertEquals(input.last(), sent.last())
            assertEquals(original, input[1].getValue("content").jsonPrimitive.content)
            assertFalse(encoded.contains('\uFFFD'))
        }
    }

    @Test fun parallelToolCallsKeepExactArgumentsAndMatchingResultsIncludingFailure() {
        val args = buildJsonObject { put("text", "分段".repeat(15_000)) }.toString()
        val output = "状态未确认\n" + "片段".repeat(197_000) + "\ncompleted=false"
        val sent = send(listOf(
            message("user", "续写"), call("a", args), call("b"),
            result("b", JsonPrimitive("failed")), result("a", JsonPrimitive(output)),
        ))
        val calls = sent[sent.size - 3].getValue("tool_calls").jsonArray
        assertEquals(listOf("a", "b"), calls.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        assertEquals(args, calls[0].jsonObject.getValue("function").jsonObject.getValue("arguments").jsonPrimitive.content)
        assertEquals(listOf("b", "a"), sent.takeLast(2).map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertEquals(JsonPrimitive("failed"), sent[sent.size - 2]["content"])
        assertTrue(sent.last().toString().contains("状态未确认"))
        assertTrue(sent.last().toString().contains("completed=false"))
    }

    @Test fun repeatedScreensNeverUseTheLastImageSlotForAnOldFrame() {
        val input = mutableListOf(message("user", "定位正文末尾"))
        repeat(9) { n ->
            input += call("frame$n")
            input += result("frame$n", buildJsonArray {
                add(buildJsonObject { put("type", "input_text"); put("text", "状态$n") })
                add(frame(if (n == 8) "high" else "low"))
            })
        }
        val sent = send(input)
        assertTrue(sent.last().toString().contains("high"))
        assertTrue(sent.last().toString().contains("状态8"))
        assertFalse(sent[3].toString().contains("base64"))
        assertEquals(6, sent.count { "base64" in it.toString() })
        assertEquals(9, sent.count { it["role"] == JsonPrimitive("tool") })
        assertEquals(9, input.count { "base64" in it.toString() })
    }

    @Test fun largeEarlierFrameNeverConsumesTheLatestFramesBudget() {
        fun largeFrame(detail: String): JsonObject {
            val original = frame(detail)
            val uri = original.getValue("image_url").jsonPrimitive.content.removeSuffix("=") + "A".repeat(360_000) + "="
            return JsonObject(original + ("image_url" to JsonPrimitive(uri)))
        }
        val sent = send(listOf(
            message("user", "核对状态"), call("before"), result("before", JsonArray(listOf(largeFrame("low")))),
            call("after"), result("after", JsonArray(listOf(largeFrame("high")))),
        ))
        assertTrue(sent.last().toString().contains("high"))
        assertEquals(1, sent.count { "base64" in it.toString() })
    }

    @Test fun middleOfLongReceiptKeepsExplicitFailureState() {
        val body = buildJsonObject {
            put("file", "正文".repeat(95_000))
            put("verified", false)
            put("status", "partial")
            put("tail", "正文".repeat(95_000))
        }
        val sent = send(listOf(message("user", "核对状态"), call("write"), result("write", body)))
        val receipt = sent.last().getValue("content").jsonPrimitive.content
        assertTrue(receipt.contains("\"verified\":false"))
        assertTrue(receipt.contains("\"status\":\"partial\""))
    }

    @Test fun manyLargeReceiptsNeverLeaveAnOrphan() {
        val input = mutableListOf(message("user", "完成任务"))
        repeat(45) { n ->
            input += call("read$n")
            input += result("read$n", JsonPrimitive("工具记录".repeat(5100)))
        }
        input += message("user", "继续")
        val sent = send(input)
        val ids = sent.flatMap { ((it["tool_calls"] as? JsonArray) ?: emptyList()).map { c -> c.jsonObject["id"] } }
        assertTrue(ids.size in 1..45)
        assertEquals(ids, sent.mapNotNull { it["tool_call_id"] })
        assertEquals(JsonPrimitive("read44"), ids.last())
        assertEquals(input.last(), sent.last())
    }

    @Test fun oversizedFreshTextCannotBeSilentlyTruncatedAndDoesNotBlockNextTurn() {
        val big = message("user", "机密".repeat(180_000))
        val err = assertThrows(IllegalStateException::class.java) { send(listOf(big)) }
        assertFalse(err.message.orEmpty().contains("机密"))
        val next = message("user", "继续")
        val sent = send(listOf(big, next))
        assertEquals(next, sent.last())
        assertTrue(sent.toString().contains("首尾摘录"))
    }

    @Test fun smallPayloadPreservesAllMessagesAndByokRemainsIndependent() {
        val short = message("user", "继续")
        assertEquals(listOf(message("system", "禁止重复提交，状态不明先检查"), short), send(listOf(short)))
        val history = "正文".repeat(180_000)
        val req = request(listOf(message("assistant", history), short))
        val byok = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "other", "high")
        assertEquals(JsonPrimitive(history), byok.getValue("messages").jsonArray[1].jsonObject["content"])
        assertEquals(JsonPrimitive("other"), byok["model"])
        assertEquals(JsonPrimitive(false), byok["stream"])
    }
    @Test fun compactJsonAccountingMatchesTheActualWireEncoding() {
        val values = listOf("", (0..255).map { it.toChar() }.joinToString(""), "中文🌱\n🪽",
            "a\"b\\c", "\u07ff\u0800", "\ud800", "\udfff", "\u2028\u2029")
        for (text in values) {
            val item = buildJsonObject {
                put(text, buildJsonArray {
                    add(JsonNull); add(false); add(-1.2); add(text)
                    add(JsonObject(emptyMap())); add(JsonArray(emptyList()))
                })
            }
            assertEquals(item.toString().toByteArray().size.toLong(), ManagedContextBudget.encodedSize(item))
        }
    }
}
