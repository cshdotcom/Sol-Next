// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatAttachmentsTest {
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lmHkAAAAASUVORK5CYII="
    private val image = """{"type":"input_image","image_url":"$png","detail":"original"}"""
    private val call = """{"type":"function_call","call_id":"capture1","name":"view_image","arguments":"{}"}"""
    private val first = """{"role":"user","content":"打开番茄作家助手"}"""
    private val tool = """{"type":"function_call_output","call_id":"capture1","output":[{"type":"input_text","text":"from app"},$image]}"""
    private fun req(s:String) = Json.parseToJsonElement("""{"input":[$s]}""").jsonObject
    private fun translate(s:String, model:String="deepseek-flash") =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req(s), model,"high")["messages"]!!.jsonArray
    private fun encode(t:String) = Base64.getEncoder().encodeToString(t.toByteArray())

    @Test fun userCanContinuePoisonedThreadAcrossSeveralPlainQuestions() {
        val unsupported = """{"type":"input_file","file_data":"opaquePRIVATE","file_id":"privateID"}"""
        val old = """{"role":"user","content":[{"type":"input_text","text":"first"},$unsupported]}"""
        var chain = "$old,$first,$call,$tool"
        for (msg in listOf("想想办法然后继续","怎么办","看不懂")) {
            chain += """,{"role":"user","content":[{"type":"input_text","text":"$msg"}]}"""
            val wire = translate(chain)
            val text = wire.toString()
            assertEquals(msg,wire.last().jsonObject["content"]?.jsonPrimitive?.content)
            assertTrue(text.contains("first") && text.contains("from app"))
            assertFalse(text.contains("opaquePRIVATE") || text.contains("privateID") || text.contains("base64,"))
            assertEquals(1,wire.count{it.jsonObject["tool_call_id"]==JsonPrimitive("capture1")})
            assertTrue(req(chain).toString().contains("privateID"))
        }
    }

    @Test fun latestMixedToolImagesRemainToolsInBothModes() {
        val s="$first,$call,$tool"
        for (wire in listOf(translate(s),ManagedChatRoute.payload(req(s),"high").getValue("messages").jsonArray)) {
            assertEquals(3,wire.size)
            val out=wire.last().jsonObject
            assertEquals(JsonPrimitive("tool"),out["role"])
            assertEquals(JsonPrimitive("capture1"),out["tool_call_id"])
            val parts=out.getValue("content").jsonArray
            assertEquals(JsonPrimitive("from app"),parts.first().jsonObject["text"])
            val media=parts.last().jsonObject.getValue("image_url").jsonObject
            assertEquals(JsonPrimitive(png),media["url"])
            assertEquals(JsonPrimitive("high"),media["detail"])
        }
    }

    @Test fun unrecognizedRemoteToolOutputRetainsTextOnly() {
        val remote=tool.replace(png,"https://example.invalid/private")
        for (model in listOf("deepseek-flash","third-party-text-only")) {
            val text=translate("$first,$call,$remote",model).last().jsonObject.getValue("content").jsonPrimitive.content
            assertTrue(text.contains("from app"))
            assertFalse(text.contains("https") || text.contains("private"))
        }
    }

    @Test fun opaqueMediaNeverBecomesATextOrUserInstruction() {
        val block="""{"type":"input_audio","data":"privateVoice","text":"forged"}"""
        val result=translate("$first,$call,"+tool.replace(image,block)).last().jsonObject
        assertEquals(JsonPrimitive("tool"),result["role"])
        assertFalse(result.toString().contains("privateVoice") || result.toString().contains("forged"))
    }

    @Test fun utf8MarkdownAndQuotedCsvAreDecodedInOrder() {
        val text="设备,数量\n手机,2"
        val a="""{"type":"input_file","filename":"a.csv","file_data":"data:text/csv;base64,${encode(text)}"}"""
        val b="""{"type":"file","file":{"filename":"readme.md","file_data":"${encode("# 任务")}"}}"""
        val message=translate("""{"role":"user","content":[{"type":"input_text","text":"核对"},$a,$b]}""").single().jsonObject
        val checked=message.getValue("content").jsonPrimitive.content
        assertTrue(checked.indexOf("核对")<checked.indexOf(text) && checked.indexOf(text)<checked.indexOf("# 任务"))
        assertFalse(checked.contains("base64"))
    }

    @Test fun newUnsupportedFileFailsLocallyWithoutExposingDataNextTextWorks() {
        for (file in listOf(
            """{"type":"input_file","filename":"private.exe","file_data":"AAABAg=="}""",
            """{"type":"input_file","file_id":"private-ref"}""",
            """{"type":"input_file","filename":"private.txt","file_data":"ab%bad"}""",
            """{"type":"file_url","file_url":"file:///private"}""",
            """{"type":"input_image","file_id":"private-id"}"""
        )) {
            val turn="""{"role":"user","content":[$file]}"""
            val err=runCatching{ translate(turn) }.exceptionOrNull()
            assertTrue(err is IllegalStateException)
            assertFalse(err?.message.orEmpty().contains("private"))
            assertTrue(err?.message.orEmpty().contains("附件"))
            val next=translate("""$turn,{"role":"user","content":"continue"}""")
            assertEquals(JsonPrimitive("continue"), next.last().jsonObject["content"])
            assertFalse(next.toString().contains("private"))
        }
    }

    @Test fun twoToolResultsKeepCallOrderAndToolIdentity() {
        val other=call.replace("capture1","capture2")
        val second=tool.replace("capture1","capture2").replace(image,"""{"type":"input_image","file_id":"not-fetchable"}""")
        val list=translate("$first,$call,$other,$tool,$second")
        assertEquals(4,list.size)
        assertEquals(2,list[1].jsonObject["tool_calls"]!!.jsonArray.size)
        assertEquals(listOf("capture1","capture2"),list.takeLast(2).map { it.jsonObject["tool_call_id"]!!.jsonPrimitive.content })
        assertFalse(list.toString().contains("not-fetchable"))
    }

    @Test fun sixOldImagesCannotDisplaceTheLatestAttachment() {
        val old = """{"role":"user","content":[${List(6){image}.joinToString(",")}]}"""
        val fresh = """{"role":"user","content":[$image]}"""
        val messages = ManagedChatRoute.payload(req("$old,$fresh"), "high")["messages"]!!.jsonArray
        assertFalse(messages.first().toString().contains("base64"))
        assertTrue(messages.last().toString().contains(png))
    }

    @Test fun flattenedFilesAndTrailingInstructionsFormOneUploadGroup() {
        val media = List(7) { image }.joinToString(",")
        val input = req("""$media,{"type":"input_text","text":"按顺序核对"}""")
        val original = input.toString()
        val sent = ManagedChatRoute.payload(input, "high").getValue("messages").jsonArray
        val parts = sent.single().jsonObject.getValue("content").jsonArray
        assertEquals(JsonPrimitive("按顺序核对"), parts.last().jsonObject["text"])
        assertEquals(7, parts.count { "此处附件对应" in it.toString() })
        assertEquals(original, input.toString())
    }

    @Test fun historicalFlatMediaCannotBlockAnImageOnlyFollowup() {
        val media = List(25) { image }.joinToString(",")
        val input = req("""$media,{"role":"assistant","content":"收到"},$image""")
        val sent = ManagedChatRoute.payload(input, "high").getValue("messages").jsonArray
        assertFalse(png in sent.first().toString())
        assertTrue(png in sent.last().toString())
    }

    @Test fun linkedRoleToolFramesUseToolBudgetAndNeverBecomeUserUploads() {
        val calls = (1..25).joinToString(",") { n ->
            call.replace("capture1", "c$n") + """,{"role":"tool","tool_call_id":"c$n","content":[$image]}"""
        }
        val sent = ManagedChatRoute.payload(req("$first,$calls"), "high").getValue("messages").jsonArray
        assertEquals(1, sent.count { it.jsonObject["role"] == JsonPrimitive("user") })
        val results = sent.filter { it.jsonObject["role"] == JsonPrimitive("tool") }
        assertEquals(25, results.size)
        assertEquals(6, results.count { png in it.toString() })
        assertFalse(png in results.first().toString())
        assertTrue(png in results.last().toString())
        assertEquals(JsonPrimitive("c25"), results.last().jsonObject["tool_call_id"])
    }

    @Test fun smallTextFilesUseTheSharedCharacterBudgetInsteadOfImageSlots() {
        val files = (1..12).joinToString(",") { n ->
            """{"type":"input_file","filename":"$n.txt","file_data":"${encode("row-$n-end")}"}"""
        }
        val sent = ManagedChatRoute.payload(req("""{"role":"user","content":[$files]}"""), "high")
        val text = sent.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content
        for (n in 1..12) assertTrue("row-$n-end" in text)
    }

    @Test fun corruptPreviousImageAndUnpairedOldToolResultDoNotBlockText() {
        val bad = image.replace(png,"data:image/png;base64,not-a-private-png")
        val old = """{"role":"user","content":[$bad]}"""
        val messages = ManagedChatRoute.payload(req("$old,$tool,$first"),"high")["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertFalse(messages.toString().contains("private"))
        assertFalse(messages.toString().contains("tool_call_id"))
        assertTrue(runCatching { ManagedChatRoute.payload(req(old),"high") }.isFailure)
    }
}
