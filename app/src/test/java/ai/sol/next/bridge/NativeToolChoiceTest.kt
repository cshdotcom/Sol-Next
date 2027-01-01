// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class NativeToolChoiceTest {
    private val tools = """[
        {"type":"namespace","name":"one","tools":[{"type":"function","name":"read"},{"type":"function","name":"find"}]},
        {"type":"namespace","name":"two","tools":[{"type":"function","name":"read"}]},
        {"type":"function","name":"mcp__calendar__inspect"},
        {"type":"custom","name":"write","format":{"type":"grammar","syntax":"regex","definition":".+"}},
        {"type":"web_search"}
    ]"""
    private val read = """{"type":"function","namespace":"one","name":"read"}"""
    private val find = """{"type":"function","name":"one__find"}"""
    private val custom = """{"type":"custom","name":"write"}"""
    private val write = """{"type":"custom_tool_call","call_id":"a","name":"write","input":"记事"}"""
    private fun request(choice: String, catalog: String = tools) =
        Json.parseToJsonElement("""{"stream":true,"tools":$catalog,"tool_choice":$choice}""").jsonObject
    private fun allowed(vararg entries: String) =
        """{"type":"allowed_tools","mode":"auto","tools":[${entries.joinToString()}]}"""
    private fun call(name: String, group: String? = null, id: String = "a") = buildJsonObject {
        put("type", "function_call")
        put("call_id", id)
        put("name", name)
        put("arguments", "{}")
        if (group != null) put("namespace", group)
    }.toString()
    private fun doc(items: String) = """{"id":"r1","status":"completed","output":[$items]}"""
    private fun buffered(req: JsonObject, items: String) =
        checkNotNull(NativeJsonResponse.adapt(Buffer().writeUtf8(doc(items)), req)).readUtf8()
    private fun event(item: String, phase: String = "done") =
        "data: {\"type\":\"response.output_item.$phase\",\"item\":$item}\n\n"
    private fun end(items: String = "") =
        "data: {\"type\":\"response.completed\",\"response\":${doc(items)}}\n\n"
    private fun forward(req: JsonObject, input: String, terminal: Boolean = true): String {
        val out = ByteArrayOutputStream()
        var completed = false
        NativeScreenResponse.forStream(req).forward(Buffer().writeUtf8(input), out, terminal) { completed = true }
        val result = out.toString("UTF-8")
        assertEquals(terminal && "response.completed" in result, completed)
        return result
    }
    private fun blocked(wire: String) {
        assertTrue("response.failed" in wire && "invalid_tool_choice" in wire)
        assertFalse("response.output_item" in wire || "response.completed" in wire)
    }
    private fun denied(req: JsonObject, item: String) {
        assertTrue(runCatching { buffered(req, item) }.isFailure)
        for (phase in listOf("added", "done")) blocked(forward(req, event(item, phase) + end()))
        blocked(forward(req, end(item).trimEnd()))
    }
    private fun accepted(req: JsonObject, raw: String, expected: String = raw) {
        assertTrue(expected in buffered(req, raw))
        assertEquals(event(expected) + end(expected), forward(req, event(raw) + end(raw)))
    }

    @Test fun noneCoversLocalToolsEvenWithoutAliasesOrDeclarations() {
        val req = request("\"none\"")
        for (item in listOf(call("find"), call("one__find"), call("find", "one"), call("inspect"), write)) {
            denied(req, item)
        }
        denied(request("\"none\"", "[]"), call("find"))
        denied(request("\"none\"", "[$custom]"), write)
    }

    @Test fun choiceIsAppliedAfterUnambiguousResolutionAcrossTheEntireCatalog() {
        for (choice in listOf(read, allowed(read))) {
            val req = request(choice)
            accepted(req, call("read", "one"))
            accepted(req, call("one__read"), call("read", "one"))
            denied(req, call("read"))
            denied(req, call("read", "two"))
            denied(req, call("two__read"))
            denied(req, call("find"))
            denied(req, write)
        }
        accepted(request(find), call("find"), call("find", "one"))
        denied(request(allowed("""{"type":"function","name":"read"}""")), call("read", "one"))
        denied(request(allowed(read, read)), call("read", "one"))
        denied(request(allowed(read).replace("auto", "none")), call("read", "one"))
        denied(request(allowed(read).dropLast(1) + ",\"extra\":true}"), call("read", "one"))
    }

    @Test fun aRestrictedShortNameCannotSelectAnUnrelatedServer() {
        val spec = """{"type":"function","name":"exec_command"}"""
        val plugin = """[{"type":"namespace","name":"other","tools":[$spec]}]"""
        denied(request(allowed(spec), plugin), call("other__exec_command"))
        accepted(request(allowed(spec.replace("exec_command", "other__exec_command")), plugin),
            call("other__exec_command"), call("exec_command", "other"))
    }

    @Test fun directNamesCustomGrammarsAndCliDefaultNamespaceStayDistinct() {
        val flat = """{"type":"function","name":"mcp__calendar__inspect"}"""
        val req = request(allowed(flat, custom, """{"type":"web_search"}"""))
        accepted(req, call("inspect"), call("mcp__calendar__inspect"))
        accepted(req, call("mcp__calendar__inspect", "functions"))
        accepted(req, write)
        denied(req, call("write"))
        denied(req, call("find"))
        val direct = """{"type":"function","name":"find"}"""
        val withDirect = tools.dropLast(1) + ",$direct]"
        accepted(request(direct, withDirect), call("find"))
        denied(request(find, withDirect), call("find"))
        accepted(request(find, withDirect), call("one__find"), call("find", "one"))
    }

    @Test fun restrictedStreamsCheckEscapedMislabeledAndLargeEventsBeforeForwarding() {
        val req = request("\"none\"")
        val frame = event(call("find"))
        for (input in listOf(frame.replace("function_call", "\\u0066unction_call"),
                "event: response.output_text.delta\n$frame", ": " + "a".repeat(270_000) + "\n" + frame)) {
            for (terminal in listOf(true, false)) blocked(forward(req, input + end(), terminal))
        }
    }

    @Test fun hostedEventsAndNonFunctionContentKeepTheirBytes() {
        val items = listOf(
            """{"type":"web_search_call","id":"web","status":"completed"}""",
            """{"type":"reasoning","summary":[]}""",
            """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"function_call"}]}""",
        )
        val input = items.joinToString("") { event(it) } + end(items.joinToString())
        for (choice in listOf("\"auto\"", "\"none\"", """{"type":"web_search"}""")) {
            assertEquals(input, forward(request(choice), input))
        }
    }

    @Test fun bufferedResponseFailsBeforePublishingAnyPartOfAMixedBatch() {
        val items = call("find") + "," + call("read", "one", "b")
        assertTrue(runCatching { buffered(request(find), items) }.isFailure)
        val serial = JsonObject(request(allowed(find, read)) + ("parallel_tool_calls" to JsonPrimitive(false)))
        assertTrue(runCatching { buffered(serial, items) }.isFailure)
    }
}
