// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CliScreenPlanTest {
    private val goal = "打开淘宝，搜索蓝牙耳机，比较前三款价格，不要下单。"
    private fun select(vararg steps: String) = CliScreenPlan.parse(goal, JsonArray(steps.map { JsonPrimitive(it) }))

    @Test fun onlyOrderedOriginalClausesBecomePendingChecks() {
        val plan = select("搜索蓝牙耳机","比较前三款价格","不要下单")!!
        assertEquals(listOf("核对「搜索蓝牙耳机」","核对「比较前三款价格」","核对「不要下单」"),
            SolWorkbenchCliEngine.extractCodexBlueprintMilestones(plan.briefing))
        assertTrue(plan.briefing.contains("未验证"))
        assertNull(select("比较前三款价格","搜索蓝牙耳机"))
        assertNull(select("打开淘宝","下单"))
        assertNull(select("打开淘宝","免密支付"))
        assertNull(select("搜索蓝牙耳机","搜索蓝牙耳机"))
        assertNull(select("打开淘宝","搜索蓝牙"))
    }

    @Test fun noExtraWorkForSimpleCallsOrBadAdvice() {
        assertNull(CliScreenPlan.parse(goal, null))
        assertNull(select("打开淘宝"))
        assertNull(CliScreenPlan.parse(goal, Json.parseToJsonElement("""["打开淘宝",false]""")))
        assertNull(CliScreenPlan.parse(goal, JsonArray(List(9) { JsonPrimitive("打开淘宝") })))
        val ordered = Json.parseToJsonElement("""["Open Maps","find a hotel"]""")
        assertNotNull(CliScreenPlan.parse("Open Maps, find a hotel.", ordered))
    }

    @Test fun bothMcpDispatchPathsSupportTheSameOptionalCheckpoints() {
        val tools = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }
        for (tool in listOf("sol_vscreen_exec", "sol_task_bridge")) {
            val schema = tools.single { it.getValue("name").jsonPrimitive.content == tool }.getValue("inputSchema").jsonObject
            assertEquals(CliScreenPlan.schema(), schema.getValue("properties").jsonObject["checkpoints"])
            assertFalse(schema["required"].toString().contains("checkpoints"))
        }
    }
}
