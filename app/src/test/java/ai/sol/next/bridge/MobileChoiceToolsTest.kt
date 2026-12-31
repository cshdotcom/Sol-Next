// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MobileChoiceToolsTest {
    private val order = "打开文件队列，按分类选择文档、图片、音频，直到进度200。"
    private val exec = """{"type":"function","name":"sol_vscreen_exec","defer_loading":true,"parameters":{"type":"object","properties":{"goal":{"type":"string"},"screen":{"type":"string"}}}}"""
    private val flat = exec.replace("sol_vscreen_exec","mcp__sol_bridge__sol_vscreen_exec")
    private val other = """{"type":"function","name":"exec_command"}"""
    private val group = """{"type":"namespace","name":"mcp__sol_bridge","tools":[$exec,$other]}"""
    private fun request(tools: String = group, role: String = "user") = Json.parseToJsonElement(
        """{"instructions":"keep","input":[{"role":"$role","content":"$order"}],"tools":[$other,$tools],"tool_choice":"auto"}"""
    ).jsonObject

    @Test fun scopeOnlyTheRegisteredToolForAnExplicitSingleOrder() {
        for (registered in listOf(flat,group)) {
            val base = request(registered)
            val routed = MobileChoiceTools.forOrder(base,order)
            assertEquals(base - "tools", routed - "tools")
            val advertised = SolEmbeddedAgentRuntime.toolCatalog(routed)
            assertEquals(setOf("mcp__sol_bridge__sol_vscreen_exec"),advertised.keys)
            assertFalse(routed.toString().contains("defer_loading"))
            val params = advertised.values.single().schema.getValue("parameters").jsonObject
            assertEquals(setOf("goal"),params.getValue("properties").jsonObject.keys)
            assertEquals(JsonPrimitive(false),params["additionalProperties"])
            val selector = params.getValue("properties").jsonObject.getValue("goal").jsonObject
            assertEquals(JsonArray(listOf(JsonPrimitive("打开文件队列"))), selector["enum"])
        }
    }

    @Test fun preserveUnrelatedCallsAndNeverConstructMissingTools() {
        val request = request()
        for (otherGoal in listOf(null,"继续任务","请解释"+order,order.replace("图片","付款")))
            assertSame(request, MobileChoiceTools.forOrder(request,otherGoal))
        for (untouched in listOf(request("$flat,$group"), request(other), request(role="assistant"),
            request(group.replace("mcp__sol_bridge","mcp__other")),
            JsonObject(request + ("tool_choice" to JsonPrimitive("none")))))
            assertSame(untouched, MobileChoiceTools.forOrder(untouched,order))
    }

    @Test fun anUnrelatedGoalCannotExposeOrControlThePreviousScreen() {
        fun check(goal: String, name: String = "sol_vscreen_exec", external: Boolean = false,
                  extra: Pair<String,JsonElement>? = null): Boolean {
            val args = buildJsonObject { put("goal", goal); extra?.let { put(it.first,it.second) } }
            return MobileChoiceTools.allowed(name, args, order, external)
        }
        assertTrue(check(order))
        assertTrue(check("打开文件队列"))
        assertTrue(check("帮我打开文件队列"))
        assertFalse(check("检查当前工作区结构"))
        assertFalse(check("打开其他队列"))
        assertFalse(check("打开文件队列，删除全部项目"))
        assertFalse(check(order.replace("200","201")))
        assertFalse(check(order, external = true))
        for (tool in listOf("sol_vscreen_skydive", "sol_task_bridge", "sol_device_shell", "act"))
            assertFalse(check(order, name = tool))
        for (key in listOf("screen","request_id","op"))
            assertFalse(check(order, extra = key to JsonPrimitive("v1")))
        assertFalse(check(order, extra = "await_result" to JsonPrimitive(false)))
        assertFalse(MobileChoiceTools.allowed("sol_vscreen_exec", null, order, false))
        assertTrue(MobileChoiceTools.allowed("stop", buildJsonObject {}, order, true))
    }

    @Test fun onlyTheOriginalTurnAndCallMayPublishADeviceReceipt() {
        val link = MobileMatchSummary()
        val next = Json.parseToJsonElement("""{"stream":true,"input":[{"type":"function_call_output","call_id":"call1","output":"wrong"}]}""").jsonObject
        assertNull(link.receipt(next,"a","t","1",order))
        link.record("a","t","1",order,"call1",true to "已核对 200 步")
        assertNull(link.receipt(next,"a","t","2",order))
        assertNull(link.receipt(next,"a","t2","1",order))
        assertEquals("已核对 200 步",link.receipt(next,"a","t","1",order))
        assertNull(link.receipt(next,"a","t","1",order+"取消"))
    }
}
