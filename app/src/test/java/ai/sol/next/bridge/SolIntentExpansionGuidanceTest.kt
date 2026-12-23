// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolIntentExpansionGuidanceTest {
    @Test fun policyCoversBroadGoalsWithoutRequestingPrivateReasoning() {
        val policy = SolIntentExpansionGuidance.INSTRUCTION
        assertTrue(policy.contains("2-4 viable approaches"))
        assertTrue(policy.contains("battery/thermal/RAM"))
        assertTrue(policy.contains("screen-off and background execution"))
        assertTrue(policy.contains("upgrade and rollback"))
        assertTrue(policy.contains("Do not reveal chain-of-thought"))
        assertTrue(policy.contains("Never claim a result that was not observed"))
        assertTrue(policy.contains("native virtual-screen path"))
    }

    @Test fun appendIsIdempotentAndPreservesExistingPrompt() {
        val original = "Keep the response in Chinese."
        val once = SolIntentExpansionGuidance.appendTo(original)
        val twice = SolIntentExpansionGuidance.appendTo(once)
        assertTrue(once.startsWith(original))
        assertEquals(once, twice)
        val marker = "[Sol Next broad-intent operating policy]"
        assertFalse(once.substringAfter(marker).contains(marker))
    }

    @Test fun nativeAndWebCodexEntrypointsReceiveGuidanceWithoutLosingExistingRules() {
        val native = SolEmbeddedAgentRuntime.buildDeveloperInstructions(
            systemPrompt = "Keep original phone constraints.",
            mediaStatus = "",
            liveTaskSummary = "",
        )
        val webArgs = SolEmbeddedAgentRuntime.webOverrides(
            "deepseek-flash", "high", 34567,
            java.io.File("/data/user/0/ai.sol.next.aurora/files/sol_workbench"),
        )
        val web = webArgs.chunked(2).single { it[1].startsWith("developer_instructions=") }[1]
        for (prompt in listOf(native, web)) {
            assertTrue(prompt.contains("[Sol Next broad-intent operating policy]"))
            assertTrue(prompt.contains("2-4 viable approaches"))
            assertTrue(prompt.contains("For phone work"))
            assertTrue(prompt.contains("user's request is aspirational"))
        }
        assertTrue(native.contains("Keep original phone constraints."))
        assertTrue(web.contains("sol_vscreen_exec"))
        assertTrue(web.contains("sol_task_bridge"))
    }

    @Test fun chineseAndEnglishWishScenariosGuideTradeoffsAndLowEndDeviceChecks() {
        val policy = SolIntentExpansionGuidance.INSTRUCTION
        assertTrue(policy.contains("极致"))
        assertTrue(policy.contains("wish"))
        assertTrue(policy.contains("2-4 viable approaches"))
        assertTrue(policy.contains("low-end devices"))
        assertTrue(policy.contains("battery/thermal/RAM pressure"))
        assertTrue(policy.contains("Ask one focused question only when"))
        assertTrue(policy.contains("Keep user-facing replies concise"))
    }
}
