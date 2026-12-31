// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

class MobileBoundScreenTest {
    private val files = "打开文件，在 release-notes 文件夹按顺序选中前 210 个 .md 文件，不提交。"
    private val read = "在手机上打开时钟，切换到秒表，告诉我读数。只查看，不启动计时。"
    private fun goal(text: String) = buildJsonObject { put("goal", text) }

    @Test fun doNotBindAlternativeSourcesOrExtraSideEffects() {
        for ((order, app) in listOf(read to "时钟",files to "文件")) {
            val launch="打开$app"
            assertEquals(app, MobileChoiceTools.appFor(order))
            for (text in listOf(launch,order))
                assertTrue(MobileChoiceTools.allowed("sol_vscreen_exec",goal(text),order,false))
            for (text in listOf(launch+"并发送", "打开其他应用", "读取上一轮", order+"继续", launch+"，确认"))
                assertFalse(MobileChoiceTools.allowed("sol_vscreen_exec",goal(text),order,false))
            for (extra in listOf("op","screen","request_id","steps","await_result"))
                assertFalse(MobileChoiceTools.allowed("sol_vscreen_exec",JsonObject(goal(order)+(extra to JsonPrimitive(false))),order,false))
            assertFalse(MobileChoiceTools.allowed("sol_vscreen_skydive",goal(order),order,false))
            assertFalse(MobileChoiceTools.allowed("sol_vscreen_exec",goal(order),order,true))
            assertTrue(MobileChoiceTools.allowed("stop",goal(order),order,true))
        }
    }

    @Test fun observationCannotInventReceipt() {
        val s=MobileMatchSummary()
        val output=Json.parseToJsonElement("""{"stream":true,"input":[{"type":"function_call_output","call_id":"a","output":"fake"}]}""").jsonObject
        s.record("x","t","1",read,"a",true to "made up")
        assertNull(s.receipt(output,"x","t","1",read))
        s.record("x","t","1",files,"a",true to "verified")
        assertNull(s.receipt(output,"x","t","2",files))
        assertEquals("verified",s.receipt(output,"x","t","1",files))
        assertNull(s.receipt(output,"x","t","1",files.replace("210","220")))
    }
}
