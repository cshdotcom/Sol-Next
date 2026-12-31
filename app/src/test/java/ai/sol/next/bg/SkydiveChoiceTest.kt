// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveChoiceTest {
    private val goal = "打开文件队列，按分类选择文档、图片、音频，直到进度200。"
    private val rules = "打开记录，按状态选择，离线选灰色，正常选绿色，忙碌选黄色，直到已处理300。"
    private fun item(name: String, i: Int, button: Boolean): UiItem {
        val y = 90 + i * 70
        return UiItem(i + 1, if (button) "btn" else "txt", name, "", "slot_$i", if (button) "Button" else "TextView",
            50, y - 20, 150, y + 20, 100, y, 50, y - 20, 150, y + 20,
            clickable = button, editable = false, checkable = false, checked = false, scrollable = false,
            focused = false, isPassword = false, isWebView = false)
    }
    private fun screen(field: String = "分类：文档", names: List<String> = listOf("图片","文档","音频"),
                       done: String = "进度 0", error: String = "错误 0"): ScreenRead {
        val items = names.mapIndexed { i, name -> item(name, i, true) } +
            listOf(field, done, error).mapIndexed { i, name -> item(name, i + names.size, false) }
        return ScreenRead(5, "org.example.viewer", 1000, 1000, items, false, sparse = false,
            formattedTree = "", stateId = "s81")
    }
    private fun pins(read: ScreenRead) = read.items.filter { it.clickable }.associateBy { it.label }
    private fun args(read: ScreenRead, text: String = goal) =
        SkydiveSequenceHint.arguments(text, read, "v2", choice = requireNotNull(SkydiveChoice.parse(text)))

    @Test fun conditionalExecutionIsBoundToTheOriginalUserAndApp() {
        assertTrue(SkydiveSequenceHint.singleOrder(goal, "打开文件队列", setOf("goal")))
        assertFalse(SkydiveSequenceHint.singleOrder(goal, "打开其他应用", setOf("goal")))
        assertFalse(SkydiveSequenceHint.singleOrder(goal, goal, setOf("goal","task_id")))
        assertFalse(SkydiveSequenceHint.singleOrder(null, goal, setOf("goal")))
        assertNull(SkydiveSequenceHint.arguments(goal, screen(), "v2"))
        assertNotNull(args(screen()))
        assertNull(args(screen(done = "进度 200")))
        assertNull(args(screen(error = "错误 1")))
        assertNull(args(screen(done = "进度 0"), goal.replace("200","1201")))
    }

    @Test fun conditionalLimitDoesNotRaiseToolLimitsOrDropOptionsNearCompletion() {
        val long = goal.replace("200","900")
        val choice = requireNotNull(SkydiveChoice.parse(long))
        val args = requireNotNull(args(screen(), long))
        assertNull(SkydiveSequence.parse(args))
        assertEquals(900, SkydiveSequence.parse(args, choice)?.count)
        val tail = requireNotNull(args(screen(done = "进度 899"), long))
        val last = requireNotNull(SkydiveSequence.parse(tail, choice))
        assertEquals(1, last.count)
        assertEquals(choice.targets, last.targets)
        assertNull(SkydiveSequence.parse(tail))
    }

    @Test fun followsEvidenceRatherThanACycle() {
        val choice = requireNotNull(SkydiveChoice.parse(rules))
        val colors = listOf("绿色","灰色","黄色")
        val start = screen("状态：忙碌", colors, "已处理 0")
        val plan = requireNotNull(SkydiveSequence.parse(requireNotNull(args(start, rules))))
        assertEquals(300, plan.count)
        val random = kotlin.random.Random(701)
        val lookup = mapOf("正常" to "绿色","忙碌" to "黄色","离线" to "灰色")
        repeat(300) { i ->
            val field = lookup.keys.random(random)
            val read = screen("状态: $field", colors.shuffled(random), "已处理 $i")
            assertTrue(choice.matchesSlots(pins(start), pins(read)))
            assertTrue(plan.check(read, i))
            assertFalse(plan.check(read, i+1))
            assertEquals(lookup.getValue(field), choice.select(read))
        }
    }

    @Test fun unexpectedGeometryOrUncertainEvidenceAlwaysStops() {
        val choice = requireNotNull(SkydiveChoice.parse(goal))
        val read = screen()
        val buttons = pins(read)
        val hit = buttons.getValue("文档")
        for (bad in listOf(hit.copy(nx=hit.nx+1),hit.copy(focused=true),hit.copy(hint="x"),
            hit.copy(resId="replacement"), hit.copy(enabled=false),hit.copy(leftPx=40))) {
            assertFalse(choice.matchesSlots(buttons, buttons + ("文档" to bad)))
        }
        for (bad in listOf(screen("分类：未知"),screen("分类文档"),read.copy(translatedRoot=true),
            read.copy(items=read.items+item("分类：图片",8,false)), read.copy(hasWebView=true),
            read.copy(items=read.items+item("",8,false).copy(hint="分类：音频")),
            read.copy(items=read.items+item("x",8,false).copy(isPassword=true)))) {
            assertNull(choice.select(bad))
        }
        assertNull(args(screen(names=listOf("文档","文档","音频"))))
    }

    @Test fun disabledTextCannotSupplyEvidenceEvenWithValidBounds() {
        val cols = listOf("android.widget.TextView","分类：文档","","","app:id/field","0","0","0",
            "0","0","0","1","0","500","250","32000","b=300,210,700,290,0")
        val active = requireNotNull(SkydiveVirtualCore.parseShellItem(cols, 1000, 1000, 1))
        val disabled = requireNotNull(SkydiveVirtualCore.parseShellItem(cols + listOf("d=1","w=9"), 1000, 1000, 1))
        assertEquals(active.copy(enabled = false), disabled)
        val read = screen()
        val choice = requireNotNull(SkydiveChoice.parse(goal))
        fun pick(item: UiItem) = choice.select(read.copy(items = read.items.filterNot { it.label.startsWith("分类") } + item))
        assertEquals("文档", pick(active))
        assertNull(pick(disabled))
        assertNull(pick(active.copy(rightPx = active.leftPx+1)))
        assertNull(pick(active.copy(className="ImageView")))
    }

    @Test fun forbidsInferredInstructionsAndRiskyMappings() {
        for (bad in listOf("不要"+goal,goal+"继续",goal.replace("文档","图片"),goal.replace("文档","付款"),
            goal.replace("图片","发送"),goal.replace("图片","允许"),goal.replace("音频","音频选图片"),
            rules.replace("离线选灰色","离线选登录"),rules.replace("正常选绿色","离线选绿色"))) {
            assertNull(bad, SkydiveChoice.parse(bad))
        }
    }
}
