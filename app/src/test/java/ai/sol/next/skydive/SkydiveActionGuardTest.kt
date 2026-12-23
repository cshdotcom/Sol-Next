// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.skydive.SolSpatialScreenMap.SpatialElement
import ai.sol.next.skydive.SolUniversalSkydiveEngine.ActionInstruction
import org.junit.Assert.*
import org.junit.Test

class SkydiveActionGuardTest {
    private fun item(text: String, x: Int, y: Int, role: String = "btn", focused: Boolean = false) =
        SpatialElement("$x-$y", text, role, x, y, x - 45, y - 25, x + 45, y + 25, role == "btn",
            role == "edit" || role == "pwd", false, null, focused, SolSpatialScreenMap.Source.UI_TREE)
    private fun screen(vararg elements: SpatialElement) = SolSpatialScreenMap.buildSnapshot(
        "com.example.feed", 1000, 1000, elements.toList(), false, false,
    )
    private val editor = item("搜索商品", 200, 120, "edit", true)
    private val skip = item("跳过 5s", 910, 70)
    private val tap = ActionInstruction("click", x = 910, y = 70, hasCoords = true)
    private val type = ActionInstruction("type_text", text = "蓝牙耳机", clear = true, submit = true)

    @Test fun allSevenEligibleStreamingActionsAreAcceptedOnAGroundedCleanScreen() {
        val page = screen(skip, editor)
        val actions = listOf(tap, type, ActionInstruction("back"), ActionInstruction("home"),
            ActionInstruction("scroll"), ActionInstruction("open_app", text = "抖音"),
            ActionInstruction("drag", 500, 790, true, 500, 250))
        for (a in actions) assertTrue(a.type, SkydiveActionGuard.allows(a, page, "浏览商品", true))
        assertFalse(SkydiveActionGuard.allows(tap.copy(type = "long_press"), page, "浏览", true))
        assertFalse(SkydiveActionGuard.allows(tap.copy(x = 20), page, "浏览", true))
    }

    @Test fun paymentPasswordPermissionAndDestructiveActionsCannotBypassTheFinalGuard() {
        for (early in listOf(true, false)) {
            for (label in listOf("确认支付", "删除", "允许", "支付密码", "验证码", "Delete", "Checkout")) {
                assertFalse(SkydiveActionGuard.allows(tap, screen(skip.copy(text = label)), "点它", early))
                assertFalse(SkydiveActionGuard.allows(tap, screen(skip), label, early))
                assertFalse(SkydiveActionGuard.allows(type, screen(editor, item(label, 400, 600)), "确认", early))
            }
            val pwd = item("", 910, 70, "pwd", true)
            assertFalse(SkydiveActionGuard.allows(type, screen(editor, pwd), "填一下", early))
            assertFalse(SkydiveActionGuard.allows(tap.copy(type = "drag", x = 140, toX = 910, toY = 70), screen(pwd), "拖动", early))
        }
    }

    @Test fun countdownAndAnimatedBackgroundRetainTargetButChangedPackageOrModalInvalidateIt() {
        val before = screen(skip, item("视频一", 500, 800, "text"))
        val moving = screen(skip.copy(text = "跳过 4s"), item("视频二", 500, 790, "text"))
        assertTrue(SkydiveActionGuard.targetStillMatches(tap, before, moving))
        assertFalse(SkydiveActionGuard.targetStillMatches(tap, before, moving.copy(packageName = "other.app")))
        assertFalse(SkydiveActionGuard.targetStillMatches(tap, before, screen(skip.copy(text = "同意"))))
        assertFalse(SkydiveActionGuard.targetStillMatches(tap, before, screen()))
    }

    @Test fun localMatchRequiresUniqueVisibleButtonsAndGenuineSearchEditors() {
        val page = screen(skip, editor, item("关闭", 330, 440), item("下一个", 500, 560))
        for (command in listOf("跳过", "点跳过", "下一个", "关闭")) {
            assertEquals(command, "click", SolUniversalSkydiveEngine.matchScreenAwareReflex(command, page)?.action?.type)
        }
        assertEquals("猫咪", SolUniversalSkydiveEngine.matchScreenAwareReflex("搜索猫咪", page)?.action?.text)
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("搜索猫咪", screen(editor.copy(text = "发送消息"))))
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("点关闭", screen(item("关闭", 400, 400), item("关闭", 800, 800))))
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("点确认付款", screen(item("确认付款", 450, 450))))
        assertNull(SolUniversalSkydiveEngine.matchScreenAwareReflex("输入地址", screen(editor, item("", 210, 800, "pwd", true))))
        val n = 4_000
        val start = System.nanoTime()
        var matched = 0
        repeat(n) { if (SolUniversalSkydiveEngine.matchScreenAwareReflex("搜索猫咪", page) != null) matched++ }
        val meanNs = (System.nanoTime() - start) / n
        assertEquals(n, matched)
        assertTrue(meanNs < 35_000_000L)
        println("jvm-screen-reflex meanNs=$meanNs matches=$matched")
    }

    @Test fun shellRowsRetainCoordinatesAndRolesWithoutExposingPasswordText() {
        val rows = listOf("#PKG=app.live",
            "Button\t关闭\t\t\tclose\t1\t0\t0\t0\t0\t0\t1\t0\t905\t88\t1",
            "EditText\tprivate-content\t\t\tpwd\t1\t1\t0\t0\t0\t0\t1\t1\t310\t300\t1\tb=80,270,540,330,1")
        val page = SolSpatialScreenMap.fromShellUiTreeTsv(rows.joinToString("\n"), "", 1000, 1000)
        assertEquals("app.live", page.packageName)
        assertEquals(905, page.elements.single { it.text == "关闭" }.cx)
        assertTrue(page.elements.single { it.role == "pwd" }.focused)
        assertFalse(page.promptText.contains("private-content"))
    }

    @Test fun malformedCoordinatesNestedAndThinkingActionsAreRejected() {
        for (json in listOf("""{"type":"drag","from_x":330,"from_y":440}""",
            """{"type":"click","x":-1,"y":2}""", """{"type":"click","x":"oops","y":32}""")) {
            assertNull(SolUniversalSkydiveEngine.extractCompletedStreamingAction("""{"action":$json}"""))
        }
        val nested = """{"ink":{"action":{"type":"home"}},"say":"x"}"""
        assertNull(SolUniversalSkydiveEngine.extractCompletedStreamingAction(nested))
        assertNull(SolUniversalSkydiveEngine.parseDecision("""<think>{"action":{"type":"back"}}"""))
        assertNull(SolUniversalSkydiveEngine.parseDecision("""{"action":{"type":"home"},"steps":[{"type":"back"},{"type":"home"}]}"""))
        assertNull(SolUniversalSkydiveEngine.parseDecision("""{"steps":[{"type":"home"},{"type":"malformed"},{"type":"back"}]}"""))
    }

    @Test fun explicitlyAddressedTypingCannotUseADifferentFocusedFieldOrAnAmbiguousTarget() {
        val edit = type.copy(x = 440, y = 220, hasCoords = true)
        val other = item("搜索商店", 440, 220, "edit", false)
        assertNull(SkydiveActionGuard.editorForInput(edit, screen(editor)))
        assertEquals(other, SkydiveActionGuard.editorForInput(edit, screen(editor, other)))
        assertEquals(editor, SkydiveActionGuard.editorForInput(type, screen(editor, other)))
        val ambiguous = screen(editor, other, other.copy(id = "overlay"))
        assertNull(SkydiveActionGuard.editorForInput(edit, ambiguous))
        assertFalse(SkydiveActionGuard.allows(edit, ambiguous, "搜索商品", true))
        assertNull(SkydiveActionGuard.editorForInput(edit, screen(other, other.copy(role = "pwd"))))
    }

    @Test fun sessionMemoryRetainsLatestTenAttributedOutcomes() {
        val prompt = SolUniversalSkydiveEngine.buildUserPrompt("点第二个", screen(skip), emptyList(), 1, 10,
            false, (1..12).map { "turn[$it] · app · click ok" })
        assertFalse(prompt.contains("turn[2]"))
        assertTrue(prompt.contains("turn[3]"))
        assertTrue(prompt.contains("turn[12] · app · click ok"))
    }
}
