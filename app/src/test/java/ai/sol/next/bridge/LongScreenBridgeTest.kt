// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LongScreenBridgeTest {
    @Test fun schedulesComeFromTheActualConversationAndNeverFromArguments() {
        fun scope(outer: String, inner: String): String? {
            val request = """{"jsonrpc":"2.0","method":"tools/call","id":1,"params":{
              "name":"sol_task_bridge","_meta":{"threadId":"$outer","sessionId":"app","callId":"c",
              "x-codex-turn-metadata":{"thread_id":"$inner","session_id":"app","turn_id":"turn"}},
              "arguments":{"op":"schedules","threadId":"spoof"}}}"""
            var called = false
            var selected: String? = null
            SolEmbeddedAgentRuntime.scopedMcpJsonRpc(request, Json, null) { _, _, _, thread ->
                called = true
                selected = thread
                true to "ok"
            }
            assertTrue(called)
            return selected
        }
        assertEquals("real", scope("real", "real"))
        assertNull(scope("real", "other"))
        assertNull(scope("", ""))
    }

    @Test fun scheduleHasASeparateSchemaAndRejectsInvalidIntervalsAndTimestamps() {
        fun validate(interval: String, extra: String = "") =
            SolEmbeddedAgentRuntime.scheduleArgumentError("schedule", Json.parseToJsonElement(
                """{"op":"schedule","text":"打开日历，读取页面","request_id":"my-plan","interval_minutes":$interval$extra}"""
            ).jsonObject)
        assertNull(validate("15"))
        assertNull(validate("1440", ""","until_ms":2127440694000"""))
        for (value in listOf("14","0","-1","15.0","null","true","2147483648","\"15\""))
            assertNotNull(value,validate(value))
        assertNotNull(validate("1440", ""","screen":"2""""))
        assertNotNull(validate("1440", ""","start_at_ms":"tomorrow""""))
        assertNotNull(validate("1440", ""","until_ms":-1"""))
        assertNotNull(validate("1440", ""","thread":"other""""))
    }

    @Test fun mobileToolSchemaAdvertisesTheCompleteLifecycle() {
        val tool = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }.single {
            it.getValue("name").jsonPrimitive.content == "sol_task_bridge"
        }
        val props = tool.getValue("inputSchema").jsonObject.getValue("properties").jsonObject
        val ops = props.getValue("op").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(ops.containsAll(listOf("schedule","schedules","pause_schedule","resume_schedule","cancel_schedule")))
        assertEquals(15, props.getValue("interval_minutes").jsonObject.getValue("minimum").jsonPrimitive.int)
        assertTrue(props.containsKey("until_ms"))
    }
}
