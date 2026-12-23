// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DotProtocolTest {
    private val id = "7648721e-a3e5-4234-aaf8-8517925adc31"
    private fun row(identifier: String = id, state: String="pending")=buildJsonObject {
        put("id", identifier); put("created_ms", 1797412023000L); put("text","整理下周日程")
        put("answer", if (state=="answered") "请提供日程" else "")
        put("state",state)
    }
    private fun response(vararg rows:JsonObject) = buildJsonObject {
        put("name","我自己的助手"); put("instructions","首选中文")
        put("ok",true); put("tasks", JsonArray(rows.asList()))
    }
    @Test fun boardKeepsClientDataAndStableIds() {
        val reply=DotProtocol.board(DotProtocol.verify(response(row(state="answered"))))
        assertEquals("首选中文", reply.instructions)
        assertEquals(id,reply.tasks.single().id)
        assertEquals("请提供日程",reply.tasks.single().answer)
        assertTrue(DotProtocol.board(response()).tasks.isEmpty())
    }
    @Test fun rejectMalformedRowsOrAmbiguousState() {
        listOf(response(row("not-an-id")),response(row(),row()),response(row(state="missing"))).forEach {
            assertTrue(runCatching { DotProtocol.board(it) }.isFailure)
        }
    }
    private fun memory(vararg roles:String) = buildJsonObject {
        putJsonArray("context") {
            roles.forEach { role -> addJsonObject { put("content","文字"); put("role",role) } }
        }
    }
    @Test fun onlyThreeOrderedPairsNoSystemCanEnterMemory() {
        assertEquals(3, DotProtocol.context(memory("user","assistant","user","assistant","user","assistant")).size)
        for (bad in listOf(memory("system","assistant"), memory("user"), memory("assistant","user"),
            memory("user","assistant","user","assistant","user","assistant","user","assistant"))) {
            assertTrue(runCatching { DotProtocol.context(bad) }.isFailure)
        }
    }
    @Test fun rejectUnexpectedAndRedactInternalFailures() {
        for ((message, expected) in listOf("conflict" to "conflict","full" to "full","system error" to "offline")) {
            val err=runCatching { DotProtocol.verify(buildJsonObject { put("error",message); put("ok",false) }) }
                .exceptionOrNull()
            assertEquals(expected,(err as DotProblem).code)
            assertNull(err.unsaved)
        }
        assertTrue(runCatching{DotProtocol.verify(buildJsonObject { put("ok","true") })}.isFailure)
    }
}
