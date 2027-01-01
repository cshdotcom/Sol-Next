// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MobileChatGuidanceTest {
    @Test fun managedHintsOnlyReferToThisRequestsDeclaredPhoneTools() {
        val request = Json.parseToJsonElement("""{
          "instructions":"Keep this instruction.",
          "input":"Check the screen.",
          "tools":[
            {"type":"namespace","name":"mcp__android_computer_use","tools":[{"type":"function","name":"act"}]},
            {"type":"function","name":"mcp__sol_bridge__sol_vscreen_skydive"},
            {"type":"function","name":"mcp__other__watch"}
          ]
        }""").jsonObject
        fun instructions(managed: Boolean) = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(
            request, if (managed) "go-glm-5.3-flash" else "deepseek-chat", "high", managed = managed
        ).getValue("messages").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
        assertEquals("Keep this instruction.", instructions(false))
        val hints = instructions(true)
        assertTrue(hints.startsWith("Keep this instruction."))
        assertTrue(hints.contains("mcp__android_computer_use__act"))
        assertTrue(hints.contains("mcp__sol_bridge__sol_vscreen_skydive"))
        assertTrue(hints.contains("actions[0].type"))
        assertFalse(hints.contains("mcp__other"))
        assertFalse(hints.contains("__observe"))
        assertEquals("", managedPhoneToolHints(setOf("act", "mcp__third__act", "mcp__sol_bridge__bogus")))
    }

    @Test fun realMobileCatalogDoesNotDescribeUnavailablePlanningCalls() {
        val original = File("src/codexMobile/assets/solnext-models/prompt.md").readText()
        val result = mobileChatGuidance(original)
        assertFalse(result.contains("update_plan"))
        assertTrue(result.contains("## Task execution"))
        assertTrue(result.contains("apply_patch"))
        assertTrue(result.contains("small complete patches"))
        assertEquals(result, mobileChatGuidance(result))
        val custom = "custom ## Planning with update_plan"
        assertEquals(custom, mobileChatGuidance(custom))
    }
}
