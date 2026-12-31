// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatCompletionValidationTest {
    private fun checkReply(raw: String) {
        ChatCompletionValidation.requireComplete(Json.parseToJsonElement(raw).jsonObject)
    }

    private fun reject(raw: String) = assertThrows(IllegalArgumentException::class.java) { checkReply(raw) }

    private fun reply(fields: String, finish: String? = "stop"): String {
        val reason = if (finish == null) "" else ""","finish_reason":"$finish""""
        return """{"choices":[{"message":{$fields}$reason}]}"""
    }

    private fun tool(id: String = "call_1", args: String = "{}"): String =
        """{"id":"$id","type":"function","function":{"name":"mcp__phone__read","arguments":${JsonPrimitive(args)}}}"""

    private fun calls(batch: String, finish: String? = "tool_calls") =
        reply(""""role":"assistant","content":null,"tool_calls":[$batch]""", finish)

    @Test fun acceptsVisibleTextAndRelayTextParts() {
        checkReply(reply(""""content":"hello"""", null))
        checkReply(reply(""""role":"assistant","content":"好","tool_calls":null,"refusal":null"""))
        checkReply(reply(""""content":[{"type":"text","text":"你好"},{"output_text":"世界"}]""", null))
        for (reason in listOf("STOP", "end_turn", "stop_sequence")) {
            checkReply(reply(""""content":[{"input_text":"yes"}],"tool_calls":[]""", reason))
        }
    }

    @Test fun rejectsHttpSuccessWithErrorsMissingChoicesOrWrongEnvelope() {
        val choice = """{"message":{"content":"visible"}}"""
        for (raw in listOf(
            "{}", """{"error":{"message":"busy"}}""", """{"choices":[]}""",
            """{"choices":[$choice,$choice]}""", """{"error":{},"choices":[$choice]}""",
            """{"status":"failed","choices":[$choice]}""", """{"incomplete_details":{},"choices":[$choice]}""",
            """{"object":"chat.completion.chunk","choices":[$choice]}""",
            """{"choices":[{"error":{},"message":{"content":"partial"}}]}""",
            """{"choices":[{"delta":{"content":"not a message"}}]}""",
            reply(""""role":"user","content":"echo""""), reply(""""error":{},"content":"partial""""),
        )) reject(raw)
    }

    @Test fun rejectsEmptyTruncatedFilteredAndHiddenOnlyContent() {
        for (reason in listOf("length", "MAX_TOKENS", "content_filter", "error", "tool_calls", "")) {
            reject(reply(""""content":"partial"""", reason))
        }
        for (fields in listOf(
            """"content":null""", """"content":"   """", """"content":true""", """"content":[]""",
            """"reasoning_content":"hidden"""", """"content":[{"type":"reasoning","text":"hidden"}]""",
            """"content":[{"text":"visible"},{"error":"bad"}]""", """"content":"text","tool_calls":{}""",
            """"function_call":{"name":"legacy"},"content":"text"""",
        )) reject(reply(fields))
    }

    @Test fun acceptsCompleteToolsWithNestedArgumentsAndRelayMetadata() {
        val args = """{"query":"time: \"now\"","rows":[{"n":-1.2e+3,"ok":false,"v":null}]}"""
        val first = tool("relay:call/1+a@b", args)
        val second = tool("call_2").replace(""""type":"function",""", "")
        checkReply(calls("$first,$second"))
        checkReply(reply(""""content":"checking","reasoning_content":"private","tool_calls":[$first]""", "tool_calls"))
    }

    @Test fun neverReleasesAnIncompleteOrAmbiguousToolBatch() {
        val good = tool()
        for (reason in listOf(null, "stop", "length", "content_filter", "error")) reject(calls(good, reason))
        for (bad in listOf(
            good, tool(""), tool("bad id"), "null", "{}", """{"id":"two"}""",
            tool("two").replace("mcp__phone__read", "invalid function"),
            tool("two").replace(""""type":"function"""", """"type":"computer""""),
            tool("two").replace(""""arguments":"{}"""", """"arguments":{}"""),
            tool("two").replace(""","arguments":"{}"""", ""),
        )) reject(calls("$good,$bad"))
        reject(calls(""))
    }

    @Test fun rejectsMalformedAndDuplicateArgumentsWithoutEchoingThem() {
        for (bad in listOf(
            "", "null", "[]", "true", """{"x":}""", """{"x":NaN}""", """{"x":invalid}""",
            """{"name":"private text","n":""", """{"x":1,"x":2}""",
            """{"data":[{"x":1,"\u0078":2}]}""", """{"data":[1,2]]}""",
        )) {
            val error = reject(calls(tool(args = bad)))
            assertFalse(error.message.orEmpty().contains("private text"))
        }
    }
}
