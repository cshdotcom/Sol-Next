// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LiveChatBridgeTest {
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lmHkAAAAASUVORK5CYII="
    private val image = """{"type":"input_image","image_url":"$png"}"""
    private val start = """{"role":"user","content":[{"type":"input_text","text":"看一下当前虚拟屏"},$image]}"""
    private fun shot(id: Int, media: String = image) = """
        {"type":"function_call","call_id":"c$id","name":"sol_vscreen_skydive","arguments":"{}"},
        {"type":"function_call_output","call_id":"c$id","output":[{"type":"input_text","text":"OCR状态$id image=attached"},$media]}"""
    private fun send(input: String, managed: Boolean = false, model: String = "deepseek-v4.1-flash"): JsonArray {
        val req = Json.parseToJsonElement("""{"input":[$input]}""").jsonObject
        return SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, model, "high", managed = managed)["messages"]!!.jsonArray
    }

    private fun liveShot(id: Int) = shot(id).replace("OCR状态$id", "VIRTUAL_SCREEN frame=$id age_ms=1")
        .replace("sol_vscreen_skydive", "mcp__sol_bridge__sol_vscreen_skydive")

    @Test fun retiringLiveFramesDoesNotInvalidateThePrefixOnEveryStep() {
        for ((managed, capacity, keep) in listOf(Triple(false, 16, 4), Triple(true, 6, 2))) {
            fun wire(n: Int) = send(start + "," + (1..n).joinToString(",") { liveShot(it) }, managed)
            val first = wire(capacity)
            val next = wire(capacity + 1)
            assertTrue(png in first.first().toString())
            assertEquals(first.toList(), next.take(first.size))
            val results = next.filter { it.jsonObject["role"] == JsonPrimitive("tool") }
            assertEquals(capacity + 1, results.size)
            for ((i,r) in results.withIndex()) {
                val content = r.toString()
                assertTrue("frame=${i+1} " in content)
                assertEquals(i >= capacity - keep, png in content)
                assertEquals(png in content, "image=attached" in content)
                assertEquals(png !in content, "image=expired" in content)
            }
            assertTrue(png in wire(64).last().toString())
        }
    }

    @Test fun unrelatedToolsAndMultiImageOutputsDoNotJoinLiveFrameEviction() {
        val unrelated = liveShot(1).replace("sol_vscreen_skydive", "image_editor")
        val batch = liveShot(2).replace(image, "$image,$image")
        val input = start + "," + unrelated + "," + batch + "," +
            (3..18).joinToString(",") { liveShot(it) }
        val sent = send(input)
        assertTrue(png in sent[2].toString())
        assertEquals(2, sent[4].jsonObject["content"]!!.jsonArray.count { png in it.toString() })
        assertTrue(png in sent.last().toString())
        assertFalse("image=attached" in send(input, model = "deepseek-chat").toString())
    }

    @Test fun latestOfFortyFramesPreservesCurrentUploadEveryReceiptAndToolOrder() {
        val input = start + "," + (1..40).joinToString(",") { shot(it) }
        for (managed in listOf(false, true)) {
            val wire = send(input, managed)
            assertTrue(png in wire.first().toString())
            val results = wire.filter { it.jsonObject["role"] == JsonPrimitive("tool") }
            assertEquals(40, results.size)
            for ((i, item) in results.withIndex()) {
                assertEquals(JsonPrimitive("c${i+1}"), item.jsonObject["tool_call_id"])
                assertTrue("OCR状态${i+1}" in item.toString())
                assertEquals(i >= 40 - (if (managed) 5 else 15), png in item.toString())
                assertEquals(png in item.toString(), "image=attached" in item.toString())
            }
        }
    }

    @Test fun workerAndEnvironmentNoticesDoNotRetireImagesButRealUserTurnsDo() {
        val input = start + "," + shot(1)
        for (tag in listOf("subagent_notification", "agent_message_board_notification", "environment_context", "current_time_reminder")) {
            val notice = """{"role":"user","content":[{"type":"input_text","text":"<$tag>context</$tag>"}]}"""
            val sent = send("$input,$notice")
            assertTrue(png in sent[2].toString())
            val next = send("$input,$notice," + """{"role":"user","content":"别再截屏"}""")
            assertFalse(png in next[2].toString())
            assertTrue("已过期" in next[2].toString())
            assertFalse("image=attached" in next[2].toString())
            assertFalse(png in send(input + "," + notice.replace("context</$tag>", "context</$tag>stop"))[2].toString())
        }
    }

    @Test fun latestFrameInsideOneReplyWinsAndOriginalTextOrderIsIntact() {
        val batch = List(20) { if (it == 19) image.dropLast(1) + ""","detail":"high"}""" else image }.joinToString(",")
        val sent = send(start + "," + shot(1, batch), true)
        val parts = sent.last().jsonObject["content"]!!.jsonArray
        assertTrue("OCR状态1" in parts.first().toString())
        assertTrue("high" in parts.last().toString())
        assertEquals(5, parts.count { png in it.toString() })
    }

    @Test fun textOnlyStillGetsRealEvidenceAndDoesNotReceiveToolPixels() {
        val input = """{"role":"user","content":"当前页面"},""" + shot(2)
        for (wire in listOf(send(input, model = "deepseek-chat"), send(input, true, "go-glm-5.3-flash"))) {
            assertFalse(png in wire.toString())
            assertTrue("OCR状态2" in wire.toString())
            assertTrue("image=omitted" in wire.toString())
        }
        assertFalse(ChatAttachments.supportsToolImages("deepseek-chat", protocolDefault = true))
    }

    @Test fun managedByteLimitDoesNotReportAnOmittedScreenshotAsAttached() {
        val overflow = "A".repeat(1_048_576)
        val wire = Json.parseToJsonElement("""
            {"messages":[{"role":"user","content":"read the screen"},
            {"role":"assistant","tool_calls":[{"id":"frame"}]},
            {"role":"tool","tool_call_id":"frame","content":[
            {"type":"text","text":"VIRTUAL_SCREEN frame=88 image=attached"},
            {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,$overflow"}}]}]}
        """).jsonObject
        val compact = checkNotNull(ManagedContextBudget.fit(wire))
        val tool = compact.getValue("messages").jsonArray.last().jsonObject
        assertTrue("frame=88 image=omitted" in tool.toString())
        assertFalse("image=attached" in tool.toString())
        assertFalse("image_url" in tool.toString())
        assertTrue(ManagedContextBudget.encodedSize(compact) <= ManagedContextBudget.MAX_BYTES)
    }

    @Test fun repeatedUploadsKeepEveryReferenceAndMakeRoomForTheLatestScreen() {
        val media = List(7) { image }.joinToString(",")
        val input = """{"role":"user","content":[$media]},""" + shot(1)
        val sent = send(input, true)
        val parts = sent.first().jsonObject.getValue("content").jsonArray
        assertEquals(1, parts.count { png in it.toString() })
        assertEquals(7, parts.count { "此处附件对应第 1 组第 1 张" in it.toString() })
        assertTrue(png in sent.last().toString())
        assertTrue("image=attached" in sent.last().toString())
    }

    @Test fun uploadsBeyondTheBoundedPanelBudgetAreRejectedAsAWhole() {
        val media = (1..25).joinToString(",") { n ->
            val data = java.util.Base64.getDecoder().decode(png.substringAfter(','))
            image.replace(png, "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(data + n.toByte()))
        }
        val error = assertThrows(IllegalStateException::class.java) {
            send("""{"role":"user","content":[$media]}""", true)
        }
        assertTrue("分批" in error.message.orEmpty())
        assertFalse(png in error.message.orEmpty())
    }

    @Test fun concurrentAgentMetadataDoesNotBorrowTheLastModel() {
        fun metadata(id: String, model: String) = Json.parseToJsonElement("""
        {"_meta":{"threadId":"$id","sessionId":"s","callId":"c$id","x-codex-turn-metadata":{
        "thread_id":"$id","turn_id":"turn$id","session_id":"s","model":"$model"}}}
        """).jsonObject
        val parent = metadata("p", "deepseek-v4.1-flash")
        val child = metadata("c", "deepseek-chat")
        repeat(50) {
            assertEquals("deepseek-chat", SolEmbeddedAgentRuntime.mcpModel(child))
            assertEquals("deepseek-v4.1-flash", SolEmbeddedAgentRuntime.mcpModel(parent))
        }
        assertNull(SolEmbeddedAgentRuntime.mcpModel(buildJsonObject { put("arguments", child) }))
        val mismatch = child["_meta"]!!.jsonObject + ("threadId" to JsonPrimitive("p"))
        assertNull(SolEmbeddedAgentRuntime.mcpModel(buildJsonObject { put("_meta", JsonObject(mismatch)) }))
    }

    @Test fun shellCannotActAsAScreenFallback() {
        for (cmd in listOf("screencap -d 15", "adb exec-out screencap -p", "sh -c '/system/bin/input tap 12 5'",
            "echo x && screenrecord /sdcard/a.mp4", "cmd input -d 15 tap 123 456")) {
            assertFalse(cmd, SolDeviceShellGuard.evaluate(cmd).allowed)
        }
        assertTrue(SolDeviceShellGuard.evaluate("ls /sdcard/input").allowed)
    }
}
