// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveReadNavigationTest {
    private val timer = "在手机上打开时钟，切换到秒表，告诉我读数。只查看，不启动计时。"
    private val power = "在手机上打开设置，点进电池详情页，告诉我电量百分比和里面有哪些选项。只查看，不改设置。"
    private fun parse(text: String) = requireNotNull(SkydiveReadNavigation.parse(text))
    private fun node(id: Int, label: String, x: Int, y: Int, width: Int, height: Int, button: Boolean = false) =
        UiItem(id, if (button) "btn" else "txt", label, "", "",
            if (button) "android.view.View" else "android.widget.TextView",
            x-width, y-height, x+width, y+height, x, y, x-width, y-height, x+width, y+height,
            button, false, false, false, false, false, false, false)
    private fun screen(vararg nodes: UiItem) = ScreenRead(3, "sample", 1000, 1000,
        nodes.toList(), false, sparse = false, formattedTree = "")

    @Test fun originalSingleReadOnlyRequestAndUniqueLauncherRequired() {
        assertEquals("时钟", parse(timer).app)
        assertEquals("设置", parse(power).app)
        assertEquals("设置", parse("在手机上打开设置，查看电池页面，告诉我当前电量百分比。只查看，不改设置。").app)
        assertEquals("值班表", parse("在虚拟屏上打开值班表，切换到周视图，告诉我今天值班的是谁。只查看。").app)
        assertEquals("My Tools", parse("Open My Tools, switch to the Stopwatch tab, tell me the reading. View only.").app)
        assertEquals("a", parse(timer).installedTarget(listOf("a" to "时钟", "b" to "时钟工具"))?.first)
        assertEquals("a", parse(timer).installedTarget(listOf("a" to "Clock", "b" to "Alarm Clock"))?.first)
        assertEquals("s", parse(power).installedTarget(listOf("s" to "Settings", "t" to "Quick Settings"))?.first)
        assertNull(parse(timer).installedTarget(listOf("a" to "Clock", "b" to "时钟")))
        assertNull(parse(power).installedTarget(listOf("s" to "Settings", "t" to "SETTINGS")))
        assertEquals("tools.settings", parse(power.replace("打开设置", "打开tools.settings"))
            .installedTarget(listOf("tools.settings" to "自定义", "t" to "Settings"))?.first)
        assertNull(parse(timer).installedTarget(listOf("a" to "时钟", "b" to "时钟")))
        assertNull(parse(timer).installedTarget(listOf("a" to "时钟工具")))
        for (text in listOf("请解释$timer", timer.replace("只查看，", ""), timer.replace("不启动", "并启动"),
            timer + "然后打开笔记", timer.replace("秒表", "秒表并开始"), power.replace("电池详情页", "删除"),
            power.replace("设置，", "设置或时钟，"), "Open Tools, switch to Timer, click start. View only.")) {
            assertNull(text, SkydiveReadNavigation.parse(text))
        }
    }

    @Test fun duplicatePassiveTabCaptionIsNotAnotherClickableTarget() {
        val original = node(1, "Alarm", 120, 40, 80, 20)
        val parent = node(2, "Stopwatch", 700, 950, 90, 47, true)
        val child = node(3, "Stopwatch", 700, 975, 72, 15)
        val nav = parse(timer)
        val page = screen(original, parent, child)
        assertEquals(parent, nav.target(page))
        assertFalse(nav.arrived(page))
        assertNull(nav.target(screen(original, parent, child.copy(leftPx = 100))))
        assertNull(nav.target(screen(original, parent, child.copy(clickable = true))))
        assertNull(nav.target(screen(original, parent, child, node(4,"秒表",250,400,100,20,true))))
        assertNull(nav.target(page.copy(hasWebView = true)))
        assertNull(nav.target(page.copy(translatedRoot = true)))
        assertNull(nav.target(page.copy(hasCanvasSurface = true)))
        for (changed in listOf(parent.copy(checkable = true), parent.copy(selected = true),
            parent.copy(editable = true), parent.copy(enabled = false),
            parent.copy(role = "ocr"), parent.copy(isPassword = true), parent.copy(resId = "start_timer"))) {
            assertNull(nav.target(screen(original, changed, child)))
        }
        val active = screen(original.copy(label = "Stopwatch"), parent.copy(role = "txt", clickable = false),
            child, node(4, "00:00",500,450,120,60))
        assertTrue(nav.arrived(active))
        assertNull(nav.target(active))
        assertFalse(nav.arrived(screen(original.copy(label = "Stopwatch"), parent, child)))
    }

    @Test fun declaredLanguageDoesNotDependOnTheAppOrScreenCoordinates() {
        val nav = parse("Open Tools, view Battery, read only.")
        val wrapper = node(1, "", 400, 500, 370, 50, true).copy(className = "android.widget.LinearLayout")
        val label = node(2, "电池", 200, 480, 100, 12)
        val value = node(3, "100%", 200, 520, 100, 12)
        val raw = screen(wrapper, label, value)
        assertEquals(wrapper.copy(label = "电池"), nav.target(raw))
        assertEquals("Battery · 100%", parse(power).target(screen(wrapper.copy(label = "Battery · 100%")))?.label)
        assertNull(nav.target(screen(wrapper, label, value.copy(label = "确认"))))
        assertNull(nav.target(screen(wrapper, label, value, node(4,"",620,500,50,28,true).copy(checkable = true))))
        assertNull(nav.target(screen(wrapper.copy(label = "电池优化"))))
        assertFalse(nav.arrived(raw))
        assertFalse(nav.arrived(screen(node(5, "电池", 250, 430, 100, 20), value)))
        assertTrue(nav.arrived(screen(node(5, "电池", 250, 160, 100, 20), value)))
    }

    @Test fun normalAppRequestsNeedNoModeOrSpecialSuffix() {
        for (text in listOf("打开时钟切到秒表", "打开时钟的秒表", "帮我打开时钟，切换到秒表，告诉我读数"))
            assertEquals(text, "时钟", parse(text).app)
        assertEquals("设置",parse("打开设置里的存储空间").app)
        assertEquals("My Tasks",parse("Open My Tasks, go to overview").app)
        for (text in listOf("说一下怎么打开时钟的秒表", "打开时钟的秒表并开始", "打开设置，查看电池，然后修改设置",
            "打开另一个App付款", "打开时钟，切到秒表，告诉我读数并把消息发出去"))
            assertNull(text, SkydiveReadNavigation.parse(text))
    }

    @Test fun directLaunchAndShortcutsStopBeforeAnySecondaryAction() {
        val shortcut = parse("打开个秒表")
        assertEquals("时钟", shortcut.app)
        assertEquals("已打开秒表。", shortcut.receipt)
        assertFalse(shortcut.launchOnly)
        assertNull(shortcut.installedTarget(listOf("clock" to "Clock", "other" to "秒表")))
        assertEquals("clock", shortcut.installedTarget(listOf("clock" to "Clock"))?.first)
        assertEquals("设置", parse("打开存储空间").app)
        val launch = parse("帮我在手机上打开阅读助手")
        assertTrue(launch.launchOnly)
        assertEquals("已打开阅读助手。", launch.receipt)
        assertNull(launch.installedTarget(listOf("1" to "阅读助手", "2" to "阅读助手")))
        assertNull(launch.installedTarget(listOf("1" to "阅读助手极速版")))
        assertNull(parse(timer).receipt)
        assertNull(parse(power).receipt)
        for (input in listOf("打开个秒表开始计时", "打开个秒表，启动", "在手机上打开支付宝付款",
            "在手机上打开设置然后授权", "打开README.md", "在手机上打开阅读助手并删除"))
            assertNull(input, SkydiveReadNavigation.parse(input))
    }
}
