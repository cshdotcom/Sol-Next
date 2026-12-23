// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenConditionTest {
    private fun parse(body: String) = ScreenCondition.parse(Json.parseToJsonElement(body).jsonObject)

    @Test fun arrayHasOneSharedTimeoutAndOneState() {
        val labels = listOf("已到达", "无结果", "改签", "关闭", "维护中", "Ready")
        assertEquals(ScreenCondition(anyText = labels, state = "enabled", timeoutMs = 5000),
            parse("""{"any_text":[" 已到达 ","无结果","改签","关闭","维护中","Ready"],"state":"enabled","timeout_ms":5000}"""))
        val schema = MobileScreenSteps.schema()
        val top = schema.getValue("any_text").jsonObject
        assertEquals(top, schema.getValue("wait_for").jsonObject.getValue("properties").jsonObject["any_text"])
        assertEquals(JsonPrimitive(2), top["minItems"])
        assertEquals(JsonPrimitive(6), top["maxItems"])
        assertEquals(JsonPrimitive(80), top.getValue("items").jsonObject["maxLength"])
        assertEquals(JsonPrimitive(true), top["uniqueItems"])
    }

    @Test fun alternativesExcludeSingleSelectorsWindowChangesAndExecutableContent() {
        for (extra in listOf(""""text":""""", """"id":2""", """"state":"window_changed"""",
            """"timeout_ms":5001""", """"op":"click"""", """"wait_for":{"text":"nested"}"""))
            assertNull(extra, parse("""{"any_text":["完成","取消"],$extra}"""))
        for (value in listOf("null", "false", "[]", """["a"]""", """["A"," a "]""",
            """["a","b","c","d","e","f","g"]""", """["a",{"op":"click"}]""", """["a",12]""",
            """["a"," "]""", """["a","[已隐藏]"]""", """["a","b\n"]""", """["a","b\u200B"]""",
            """["a","contact@example.org"]""", """["a","xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"]"""))
            assertNull(value, parse("""{"any_text":$value}"""))
    }
}
