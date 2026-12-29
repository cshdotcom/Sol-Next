// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatScreenshotAttachmentsTest {
    // Synthetic JPEG framing for wire tests. No captured phone pixels.
    private val jpeg = byteArrayOf(-1, -40, -1, -32, 0, 16, 74, 70, 73, 70, 0, 1, -1, -39)
    private val data = Base64.getEncoder().encodeToString(jpeg)
    private val url = "data:image/jpeg;base64,$data"
    private val frame = """{"type":"image","mimeType":"image/jpeg","data":"$data"}"""
    private val native = """{"type":"computer_screenshot","image_url":"$url","detail":"original"}"""
    private val receipt = """{"type":"text","text":"frame=17 image=attached"}"""
    private val call = """{"type":"function_call","name":"computer","call_id":"c1","arguments":"{}"}"""

    private fun send(
        output: String,
        managed: Boolean = false,
        model: String = "deepseek-v4.1-flash",
        history: Boolean = false,
        linked: Boolean = true,
    ): JsonArray {
        val request = Json.parseToJsonElement("""
            {"input":[{"role":"user","content":"查看虚拟屏"},
              ${if (linked) "$call," else ""}
              {"type":"function_call_output","call_id":"c1","output":$output}
              ${if (history) """,{"role":"user","content":"继续"}""" else ""}
            ]}
        """).jsonObject
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(
            request, model, "high", managed = managed,
        ).getValue("messages").jsonArray
    }

    @Test fun approvedMcpFrameSurvivesAsAnImageAtEveryEnvelopeBoundary() {
        val request = """{"method":"tools/call","id":2,"params":{"name":"sol_vscreen_observe",
            "_meta":{"threadId":"a","sessionId":"b","callId":"c","x-codex-turn-metadata":{
            "thread_id":"a","session_id":"b","turn_id":"t"}},"arguments":{"screen":"v1"}}}"""
        val raw = SolEmbeddedAgentRuntime.scopedMcpJsonRpc(request, Json, null, observe = { jpeg }) { _, _, _, _ ->
            error("unexpected alternate tool")
        }
        val rpc = Json.parseToJsonElement(checkNotNull(raw)).jsonObject
        val result = rpc.getValue("result").jsonObject
        val blocks = result.getValue("content")
        for (managed in listOf(true, false)) {
            for (payload in listOf(rpc, result, blocks)) {
                val message = send(payload.toString(), managed).last().jsonObject
                assertEquals(JsonPrimitive("tool"), message["role"])
                assertEquals(JsonPrimitive("c1"), message["tool_call_id"])
                val parts = message.getValue("content").jsonArray
                assertTrue("Screen v1" in parts.first().toString())
                val image = parts.last().jsonObject.getValue("image_url").jsonObject
                assertEquals(JsonPrimitive(url), image["url"])
                assertEquals(JsonPrimitive("high"), image["detail"])
                assertFalse("mimeType" in message.toString())
            }
        }
    }

    @Test fun textOnlyAndHistoricalMessagesKeepReceiptsWithoutBinaryDataOrMetadata() {
        val wrapped = """{"content":[$receipt,$frame],"_meta":{"id":"private"},"isError":false}"""
        for (output in listOf(wrapped, "[$receipt,$native]")) {
            val plain = send(output, model = "deepseek-chat").last().toString()
            val old = send(output, history = true)[2].toString()
            assertTrue("frame=17 image=omitted" in plain)
            assertTrue("frame=17 image=expired" in old)
            for (text in listOf(plain, old)) {
                assertFalse(data in text || "private" in text || "image=attached" in text)
            }
            assertThrows(IllegalStateException::class.java) { send(output, linked = false) }
            assertEquals(2, send(output, history = true, linked = false).size)
        }
    }

    @Test fun damagedUnsupportedOrRemoteFramesNeverReachEitherRoute() {
        for (bad in listOf(
            frame.replace("image/jpeg", "image/png"),
            frame.replace("image/jpeg", "image/svg+xml"),
            frame.replace(data, data.take(8) + "!!!!" + data.drop(12)),
            frame.replace(data, data.dropLast(4) + "AAAA"),
            native.replace(url, "https://example.invalid/private"),
            native.replace(url, "file:///private"),
        )) {
            for (managed in listOf(true, false)) {
                val result = send("[$receipt,$bad]", managed).last().jsonObject.getValue("content").jsonPrimitive.content
                assertTrue("frame=17 image=omitted" in result)
                assertFalse("private" in result || "base64" in result || "mimeType" in result || "/9j/" in result)
            }
        }
    }

    @Test fun allScreenshotFormatsShareASingleNewestFirstBudget() {
        val frames = listOf(frame, native, """{"type":"input_image","image_url":"$url"}""")
        val batch = (0..17).joinToString(",") { index ->
            receipt.replace("frame=17", "frame=$index") + "," + frames[index % frames.size]
        }
        for (managed in listOf(true, false)) {
            val limit = if (managed) 6 else 16
            val parts = send("[$batch]", managed).last().jsonObject.getValue("content").jsonArray
            assertEquals(limit, parts.count { url in it.toString() })
            for (index in 0..17) {
                val expected = if (index < 18 - limit) "omitted" else "attached"
                assertEquals(JsonPrimitive("frame=$index image=$expected"), parts[index * 2].jsonObject["text"])
            }
        }
    }

    @Test fun managedByteBudgetCanExpireBeforeTheLastImageSlot() {
        // Five 131,623-character URIs leave under 4 KiB of the 660,000-character budget.
        val large = ByteArray(98_700).also {
            jpeg.copyInto(it)
            it[it.lastIndex - 1] = -1
            it[it.lastIndex] = -39
        }
        val image = frame.replace(data, Base64.getEncoder().encodeToString(large))
        val batch = (0..5).joinToString(",") { index ->
            receipt.replace("frame=17", "frame=$index") + "," + image
        }
        val parts = send("[$batch]", managed = true).last().jsonObject.getValue("content").jsonArray
        assertEquals(5, parts.count { it.jsonObject["type"] == JsonPrimitive("image_url") })
        assertEquals(JsonPrimitive("frame=0 image=omitted"), parts.first().jsonObject["text"])
        assertEquals(JsonPrimitive("frame=5 image=attached"), parts[10].jsonObject["text"])
    }
}
