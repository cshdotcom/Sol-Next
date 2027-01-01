// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ChatToolSelectionTest {
    private fun doc(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val read = """{"type":"function","namespace":"one","name":"read"}"""
    private val flat = """{"type":"function","name":"mcp__phone__inspect"}"""
    private val memo = """{"type":"custom","namespace":"notes","name":"save"}"""
    private val patch = """{"type":"custom","name":"apply_patch"}"""
    private val tools = """[
        {"type":"namespace","name":"one","tools":[{"type":"function","name":"read"}]},
        {"type":"namespace","name":"two","tools":[{"type":"function","name":"read"}]},
        {"type":"namespace","name":"notes","tools":[
            {"type":"custom","name":"save","description":"Save text","format":{"type":"text"}}]},
        $flat,{"type":"custom","name":"apply_patch","format":{"type":"grammar","syntax":"lark"}},
        {"type":"custom","name":"unsupported","format":{"type":"grammar","syntax":"lark"}}
    ]"""
    private fun allowed(vararg entries: String, mode: String = "required") =
        """{"type":"allowed_tools","mode":"$mode","tools":[${entries.joinToString()}]}"""
    private fun request(choice: String) = doc("""{"tools":$tools,"tool_choice":$choice,"input":"test"}""")
    private fun translate(req: JsonObject) =
        SolEmbeddedAgentRuntime.translateResponsesRequestToChat(req, "deepseek-flash", "high")
    private fun functions(chat: JsonObject) = chat.getValue("tools").jsonArray.map {
        it.jsonObject.getValue("function").jsonObject
    }.associateBy { it.getValue("name").jsonPrimitive.content }
    private fun args(input: String) = buildJsonObject { put("input", input) }.toString()
    private fun call(name: String, raw: String = "{}", id: String = "a1") = buildJsonObject {
        put("id", id)
        put("type", "function")
        put("function", buildJsonObject { put("name", name); put("arguments", raw) })
    }

    private fun buffered(req: JsonObject, vararg calls: JsonObject): String {
        val reply = doc("""{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant",
            "tool_calls":${JsonArray(calls.toList())}}}]}""")
        ChatCompletionValidation.requireComplete(reply, req)
        return SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply, req)
    }

    private fun stream(req: JsonObject, vararg calls: JsonObject): String {
        fun chunk(delta: String, reason: String = "null") =
            """data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":$delta,"finish_reason":$reason}]}""" + "\n\n"
        val body = buildString {
            append(chunk("""{"content":"Checking"}"""))
            calls.forEachIndexed { i, call ->
                val indexed = JsonObject(call + ("index" to JsonPrimitive(i)))
                append(chunk("""{"tool_calls":[$indexed]}"""))
            }
            append(chunk("{}", if (calls.isEmpty()) "\"stop\"" else "\"tool_calls\""))
            append("data: [DONE]\n\n")
        }
        val out = ByteArrayOutputStream()
        ManagedResponsesStream.forwardChat(Buffer().writeUtf8(body), out, "local-model", req, ManagedResponsesStream.Delivery())
        return out.toString("UTF-8")
    }

    private fun output(wire: String): List<JsonObject> {
        val last = doc(wire.lineSequence().last { it.startsWith("data: ") }.removePrefix("data: "))
        assertEquals(JsonPrimitive("response.completed"), last["type"])
        return last.getValue("response").jsonObject.getValue("output").jsonArray.map { it.jsonObject }
            .filter { it["type"] != JsonPrimitive("message") }
    }

    private fun rejected(req: JsonObject, vararg calls: JsonObject) {
        assertTrue(runCatching { buffered(req, *calls) }.isFailure)
        val wire = stream(req, *calls)
        assertTrue("response.failed" in wire)
        assertFalse("response.completed" in wire || "function_call" in wire || "custom_tool_call" in wire)
    }

    @Test fun allowlistFiltersSchemasAndChecksEveryRestoredCallBeforePublishing() {
        val req = request(allowed(read, flat))
        val chat = translate(req)
        assertEquals(setOf("one__read", "mcp__phone__inspect"), functions(chat).keys)
        assertEquals(JsonPrimitive("required"), chat["tool_choice"])
        val first = call("one__read")
        val second = call("mcp__phone__inspect", id = "a2")
        for (wire in listOf(buffered(req, first, second), stream(req, first, second))) {
            val items = output(wire)
            assertEquals(2, items.size)
            assertEquals(JsonPrimitive("one"), items[0]["namespace"])
            assertEquals(JsonPrimitive("read"), items[0]["name"])
            assertEquals(JsonPrimitive("mcp__phone__inspect"), items[1]["name"])
            assertFalse("namespace" in items[1])
        }
        rejected(req, first, call("two__read", id = "a2"))
        rejected(req, call("read"))
        rejected(req, call("missing"))
        rejected(JsonObject(req + ("parallel_tool_calls" to JsonPrimitive(false))), first, second)
        assertTrue("response.failed" in stream(req))
        val auto = request(allowed(flat, mode = "auto"))
        assertEquals(JsonPrimitive("auto"), translate(auto)["tool_choice"])
        assertTrue(output(stream(auto)).isEmpty())
        rejected(auto, first)
    }

    @Test fun invalidOrAmbiguousSelectionsAreRejectedBeforeSending() {
        val alias = """{"type":"function","name":"one__read"}"""
        val ambiguous = """{"type":"function","name":"read"}"""
        val wrongKind = memo.replace("custom", "function")
        val unsupported = """{"type":"custom","name":"unsupported"}"""
        for (choice in listOf(ambiguous, wrongKind, unsupported, allowed(), allowed(read, alias),
                allowed(ambiguous), allowed(read, wrongKind), allowed(unsupported), allowed("null"),
                allowed(read, mode = "none"), allowed(read).dropLast(1) + ""","unexpected":true}""",
                allowed(read.replace("one", "missing")), allowed(flat.replace("function", "custom")))) {
            assertTrue(choice, runCatching { translate(request(choice)) }.isFailure)
        }
        val req = request(allowed(alias))
        assertEquals(setOf("one__read"), functions(translate(req)).keys)
        rejected(req, call("two__read"))
    }

    @Test fun namedCustomTextAndApplyPatchUseSeparateValidators() {
        val req = request(memo)
        val chat = translate(req)
        assertEquals(doc("""{"type":"function","function":{"name":"notes__save"}}"""), chat["tool_choice"])
        val schema = functions(chat).getValue("notes__save")
        assertEquals(JsonPrimitive("Save text"), schema["description"])
        assertEquals(ChatPatch.schema["parameters"], schema["parameters"])
        assertFalse("unsupported" in functions(chat))
        val text = "中文 \"quoted\"\n*** Begin Patch\nplain text"
        val save = call("notes__save", args(text))
        val edit = call("apply_patch", args("*** Begin Patch\n*** Add File: test.txt\n+ok\n*** End Patch"), "p1")
        for (wire in listOf(buffered(req, save), stream(req, save))) {
            val item = output(wire).single()
            assertEquals(JsonPrimitive("custom_tool_call"), item["type"])
            assertEquals(JsonPrimitive("notes"), item["namespace"])
            assertEquals(JsonPrimitive("save"), item["name"])
            assertEquals(JsonPrimitive(text), item["input"])
            assertFalse("arguments" in item)
        }
        rejected(req, edit)
        rejected(request(patch), save)
        rejected(request(patch), call("apply_patch", args(text)))
        val both = request(allowed(memo, patch))
        assertEquals(setOf("notes__save", "apply_patch"), functions(translate(both)).keys)
        for (wire in listOf(buffered(both, save, edit), stream(both, save, edit))) {
            val items = output(wire)
            assertEquals(listOf("save", "apply_patch"), items.map { it.getValue("name").jsonPrimitive.content })
            assertTrue(items.all { it["type"] == JsonPrimitive("custom_tool_call") })
        }
    }

    @Test fun invalidCustomInputRejectsTheWholeBatchIncludingAnEarlierValidCall() {
        val req = request(allowed(read, memo))
        for (invalid in listOf("{}", """{"input":false}""", """{"input":null}""", """{"input":["a"]}""",
                """{"input":"a","other":"b"}""", """{"input":"a","input":"b"}""", args("bad\u0000text"))) {
            rejected(req, call("one__read"), call("notes__save", invalid, "a2"))
        }
    }

    @Test fun aNewAllowlistPreservesEarlierReceiptsWithoutReplayingActions() {
        val text = "first\nsecond"
        val save = call("notes__save", args(text))
        val previous = output(buffered(request(memo), save)).single()
        val history = buildJsonArray {
            add(doc("""{"role":"user","content":"save"}"""))
            add(previous)
            add(doc("""{"type":"custom_tool_call_output","call_id":"a1","output":"saved"}"""))
            add(doc("""{"type":"custom_tool_call_output","call_id":"a1","output":"duplicate"}"""))
            add(doc("""{"type":"custom_tool_call_output","call_id":"orphan","output":"unrelated"}"""))
            add(doc("""{"role":"user","content":"read"}"""))
            add(doc("""{"type":"function_call","namespace":"two","name":"read","call_id":"r2","arguments":"{}"}"""))
            add(doc("""{"type":"function_call_output","call_id":"r2","output":"found"}"""))
        }
        val req = JsonObject(request(allowed(flat)) + ("input" to history))
        val chat = translate(req)
        assertEquals(setOf("mcp__phone__inspect"), functions(chat).keys)
        val messages = chat.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user","assistant","tool","user","assistant","tool"),
            messages.map { it.getValue("role").jsonPrimitive.content })
        val fn = messages[1].getValue("tool_calls").jsonArray.single().jsonObject.getValue("function").jsonObject
        assertEquals(JsonPrimitive(args(text)), fn["arguments"])
        assertEquals(JsonPrimitive("notes__save"), fn["name"])
        assertEquals(JsonPrimitive("a1"), messages[2]["tool_call_id"])
        assertEquals(JsonPrimitive("saved"), messages[2]["content"])
        assertEquals(JsonPrimitive("two__read"), messages[5]["name"])
        assertEquals(JsonPrimitive("r2"), messages[5]["tool_call_id"])
        assertEquals(JsonPrimitive("found"), messages[5]["content"])
        rejected(JsonObject(req + ("tool_choice" to doc(memo))), save)
    }
}
