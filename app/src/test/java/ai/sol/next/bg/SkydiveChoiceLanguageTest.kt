// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydiveChoiceLanguageTest {
    private val goal = "帮我打开文件队列，根据分类，文档选白色，图片选蓝色，音频选橙色，做到已处理 900。"
    private val routing = "打开记录，按状态把离线归到灰色、正常归到绿色，直到已处理300。"

    @Test fun acceptsCompleteMappingsWithoutASeparateVerb() {
        val task = requireNotNull(SkydiveChoice.parse(goal))
        assertEquals("文件队列", task.app)
        assertEquals("分类", task.field)
        assertEquals(mapOf("文档" to "白色", "图片" to "蓝色", "音频" to "橙色"), task.mapping)
        assertEquals("已处理 900", task.until)
        assertTrue(SkydiveSequenceHint.singleOrder(goal, goal, setOf("goal")))
        assertFalse(SkydiveSequenceHint.singleOrder(goal, "打开记录", setOf("goal")))
    }

    @Test fun supportsRoutingAndLiteralProgressLabels() {
        for (text in listOf(routing, routing.replace("按状态把", "按照状态，将").replace("归到", "分到"),
            routing.replace("按状态把", "根据状态：").replace("归到", "对应"),
            routing.replace("归到", "归入"), routing.replace("归到", "选择"))) {
            val task = requireNotNull(SkydiveChoice.parse(text)) { text }
            assertEquals("状态", task.field)
            assertEquals(mapOf("离线" to "灰色", "正常" to "绿色"), task.mapping)
            assertEquals("已处理300", task.until)
        }
    }

    @Test fun aBareListStillRequiresAnExplicitSelectionVerb() {
        val plain = "打开记录，按分类选择点心、茶水、甜点，直到进度 20。"
        assertEquals(listOf("点心","茶水","甜点"), SkydiveChoice.parse(plain)?.targets)
        assertNull(SkydiveChoice.parse(plain.replace("选择","，")))
        assertNull(SkydiveChoice.parse(plain.replace("选择","把")))
        assertNull(SkydiveChoice.parse(plain.replace("茶水","茶水选蓝色")))
    }

    @Test fun rejectsConflictingOrIncompleteMappingsAndUnsafeOperations() {
        for (text in listOf("不要$goal", "请解释$goal", goal.dropLast(1)+"吗", goal.dropLast(1)+"？",
            goal.replace("文档选","文档不选"), goal.replace("文档选白色","文档"),
            goal.replace("音频选橙色","图片选橙色"), goal.replace("白色","白色选黑色"),
            goal.replace("橙色","发送"), goal.replace("蓝色","付款"), goal.replace("白色","登录"),
            routing.replace("归到灰色","归到灰色或白色"), routing.replace("离线","正常"),
            routing.replace("绿色","灰色"), routing.replace("300","0"), routing.replace("已处理",""),
            routing.replace("300","300或400"), routing.substringBefore("，直到"),
            routing.replace("300","300后再打开日历"), routing.replace("按状态","按状态，顺便打开邮件"))) {
            assertNull(text, SkydiveChoice.parse(text))
        }
    }
}
