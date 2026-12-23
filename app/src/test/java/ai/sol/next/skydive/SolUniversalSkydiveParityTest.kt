// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.skydive.SolSpatialScreenMap.Source
import ai.sol.next.skydive.SolSpatialScreenMap.SpatialElement
import ai.sol.next.skydive.SolUniversalSkydiveEngine as Engine
import ai.sol.next.vision.OcrBox
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolUniversalSkydiveParityTest {
    // Deliberately stale cx/cy. The bounds and numeric ID must win over order or cached hints.
    private val search = SpatialElement(
        "3", "搜索", "edit", 502, 510, 100, 35, 651, 128, true, true, false, null, false, Source.UI_TREE,
    )
    private val other = search.copy(id = "1", text = "收件人", top = 710, bottom = 790, focused = true)
    private fun page(vararg items: SpatialElement) =
        SolSpatialScreenMap.buildSnapshot("example.page", 1080, 2340, items.toList(), false, false)

    private fun parseAction(json: String): Engine.ActionInstruction {
        val partial = """{"action":$json"""
        val action = checkNotNull(Engine.parseDecision("$partial}")) { json }.action
        assertEquals(json, action, Engine.extractCompletedStreamingAction(partial)?.action)
        return action
    }

    private fun rejectAction(json: String) {
        val raw = """{"action":$json}"""
        assertNull(json, Engine.parseDecision(raw))
        assertNull(json, Engine.extractCompletedStreamingAction(raw))
    }

    @Test fun numericSelectorsAndExactLabelsGroundActionsAndInkAtTheSameBoxCenter() {
        val screen = page(other, search)
        assertTrue("[3] \"搜索\" @(375,81)" in screen.promptText)
        for (target in listOf(""""element":3""", """"element_id":"3"""", """"id":3""", """"index":3""", """"target":"搜索"""")) {
            val ink = checkNotNull(Engine.parseDecision(
                """{"ink":{"kind":"circle",$target},"action":{"type":"done"}}""",
            )?.ink)
            val grounded = Engine.groundInk(ink, screen)
            assertTrue(grounded.hasCoords)
            assertEquals(375 to 81, grounded.x to grounded.y)
            for (type in listOf("click", "double_click", "long_press", "type_text", "zoom", "scroll", "pinch")) {
                val action = parseAction("""{"type":"$type","text":"地图",$target}""")
                assertFalse(action.hasCoords)
                val resolved = Engine.groundAction(action, screen)
                assertTrue(resolved.hasCoords)
                assertEquals(375 to 81, resolved.x to resolved.y)
                if (type == "type_text") assertEquals(search, SkydiveActionGuard.editorForInput(resolved, screen))
            }
        }
    }

    @Test fun scrollStartsAtTheGroundedPaneAndStaysWithinDisplayBounds() {
        val screen = page(search)
        val scroll = parseAction("""{"type":"scroll","direction":"down","element":3}""")
        val grounded = Engine.groundAction(scroll, screen)
        assertEquals(listOf(500, 760, 500, 280), Engine.scrollPath(Engine.ActionInstruction("scroll")))
        assertEquals(listOf(375, 81, 375, 0), Engine.scrollPath(grounded))
        assertEquals(listOf(375, 81, 375, 521), Engine.scrollPath(grounded.copy(direction = "up")))
        assertEquals(listOf(375, 81, 0, 81), Engine.scrollPath(grounded.copy(direction = "left")))
        assertEquals(listOf(375, 81, 975, 81), Engine.scrollPath(grounded.copy(direction = "right")))
        assertEquals(listOf(375, 40, 375, 0), Engine.scrollPath(grounded.copy(y = 0)))
        assertEquals(listOf(959, 81, 999, 81), Engine.scrollPath(grounded.copy(direction = "right", x = 1000)))
    }

    @Test fun onlyClosedTopLevelInkCanBeGroundedBeforeTheActionArrives() {
        val prefix = """<think>{"ink":{"kind":"clear"}}</think>
```json
{"say":"\"ink\":{\"kind\":\"clear\"}","debug":{"ink":{"kind":"clear"}},"ink":"""
        val screen = page(other, search)
        for (selector in listOf(""""element":3""", """"target":"搜索"""")) {
            val ink = """{"kind":"caption",$selector,"text":"图,}
说明",}"""
            val live = StringBuilder()
            for (c in (prefix + ink).dropLast(1)) {
                live.append(c)
                assertNull(Engine.extractCompletedStreamingInk(live))
            }
            live.append('}')
            val early = checkNotNull(Engine.extractCompletedStreamingInk(live))
            assertEquals("图,}\n说明", early.text)
            val resolved = Engine.groundInk(early, screen)
            assertTrue(resolved.hasCoords)
            assertEquals(375 to 81, resolved.x to resolved.y)
            live.append(""","action":{"type":"done"}}```""")
            assertEquals(early, Engine.parseDecision(live.toString())?.ink)
            assertEquals(early, Engine.extractCompletedStreamingInk(live))
        }
        for (bad in listOf("null", "[]", """{"kind":"unknown"}""", """{"kind":"circle","element":"wrong"}""",
            """{"kind":"circle","x":1}""", """{"kind":"circle","x":"NaN","y":15}""")) {
            assertNull(Engine.extractCompletedStreamingInk(prefix + bad))
            assertNull(Engine.parseDecision(prefix + bad + ""","action":{"type":"done"}}""")?.ink)
        }
    }

    @Test fun elementWinsOverCoordinateButLabelDoesNotOverrideCoordinates() {
        val screen = page(other, search)
        val drag = parseAction("""{"type":"drag","x":700,"y":800,"to_x":12,"to_y":34,"element":3}""")
        assertEquals(drag.copy(x = 375, y = 81), Engine.groundAction(drag, screen))
        val label = drag.copy(elementId = null, targetLabel = "搜索")
        assertEquals(label, Engine.groundAction(label, screen))
        val ink = Engine.InkInstruction("arrow", x = 20, y = 40, x2 = 50, y2 = 70, hasCoords = true, elementId = 3)
        assertEquals(ink.copy(x = 375, y = 81), Engine.groundInk(ink, screen))
    }

    @Test fun duplicateMissingAndProtectedTargetsNeverFallBackToTheFocusedEditorOrCenter() {
        val type = parseAction("""{"type":"type_text","target":"搜索","text":"地图"}""")
        for (screen in listOf(
            page(other), page(other, search.copy(text = "搜索商品")), page(other, search, other.copy(text = "搜索")),
            page(other, search.copy(role = "pwd")), page(other, search, search.copy(id = "7", text = "确认支付")),
        )) {
            val blocked = Engine.groundAction(type, screen)
            assertFalse(blocked.hasCoords)
            assertFalse(SkydiveActionGuard.allows(blocked, screen, "输入地图", false))
            val ink = Engine.groundInk(Engine.InkInstruction("circle", targetLabel = "搜索"), screen)
            assertFalse(ink.hasCoords)
            assertTrue(Engine.toOverlayInkPayloads(ink, 540, 1200).isEmpty())
        }
        val addressed = type.copy(elementId = 3, hasCoords = true, x = 200, y = 735)
        for (screen in listOf(page(other), page(search, other.copy(id = "3")), page(search.copy(text = "删除")))) {
            assertFalse(Engine.groundAction(addressed, screen).hasCoords)
        }
        rejectAction("""{"type":"click","element":3,"index":1}""")
        rejectAction("""{"type":"type_text","id":1.2,"text":"地图"}""")
        rejectAction("""{"type":"click","x":3,"y":4,"element":"bad"}""")
    }

    @Test fun ocrAndTreeIdsAreDisjointAndPasswordContentsDoNotEnterTheMap() {
        val tree = listOf(search, other.copy(role = "pwd", text = "[password]"))
        val fused = SolSpatialScreenMap.fuseOcrBoxes(tree, listOf(
            OcrBox("无法展示", 340, 750, 200, 715, 480, 785),
            OcrBox("下一页", 895, 888, 800, 870, 990, 906),
        ))
        val screen = page(*fused.toTypedArray())
        val ocr = screen.elements.single { it.source == Source.OCR_VISUAL }
        assertFalse("无法展示" in screen.promptText)
        assertTrue("[${ocr.elementId}] [O1] \"下一页\"" in screen.promptText)
        assertEquals(screen.elements.size, screen.elements.mapNotNull { it.elementId }.distinct().size)
        for (value in listOf("${ocr.elementId}", "\"O1\"")) {
            val action = Engine.groundAction(parseAction("""{"type":"click","element":$value}"""), screen)
            assertTrue(action.hasCoords)
            assertEquals(895 to 888, action.x to action.y)
        }
    }

    @Test fun recheckOcrAndNonClickableLabelsEvenWhenTheSameParentCoversThePoint() {
        val parent = search.copy(id = "1", role = "btn", text = "浏览", editable = false, left = 0, right = 900)
        for (child in listOf(
            search.copy(role = "text", clickable = false, editable = false),
            search.copy(id = "O1", role = "visual", editable = false, source = Source.OCR_VISUAL),
        )) {
            val before = page(parent, child)
            val action = Engine.groundAction(Engine.ActionInstruction("click", elementId = child.elementId), before)
            assertEquals(child.source == Source.OCR_VISUAL, SkydiveActionGuard.requiresOcr(action, before))
            assertTrue(SkydiveActionGuard.targetStillMatches(action, before, page(parent, child.copy(id = "8"))))
            assertFalse(SkydiveActionGuard.targetStillMatches(action, before, page(parent)))
            assertFalse(SkydiveActionGuard.targetStillMatches(action, before, page(parent, child.copy(text = "购买"))))
            assertFalse(SkydiveActionGuard.targetStillMatches(action, before, page(parent, child.copy(left = 450))))
            if (child.source == Source.OCR_VISUAL) {
                val drag = Engine.ActionInstruction("drag", 600, 600, true, action.x, action.y)
                assertTrue(SkydiveActionGuard.requiresOcr(drag, before))
                assertFalse(SkydiveActionGuard.targetStillMatches(drag, before, page(parent)))
            }
        }
    }

    @Test fun zoomMapsCropOcrBackToTheFullScreenAndRejectsSensitiveOrMissingTargets() {
        val item = search.copy(top = 420, bottom = 580)
        val screen = page(item)
        val command = parseAction("""{"type":"zoom","element":3}""")
        assertFalse(SkydiveActionGuard.allows(command, screen, "看清楚", false))
        val zoom = Engine.groundAction(command, screen)
        assertTrue(SkydiveActionGuard.allows(zoom, screen, "看清楚", false))
        val area = checkNotNull(SkydiveActionGuard.zoomRegion(zoom, screen))
        assertEquals(SolSpatialScreenMap.ZoomRegion(235, 380, 515, 620), area)
        val note = area.describe(listOf(
            OcrBox("左上", 0, 0, 0, 0, 1, 1), OcrBox("右下", 999, 999, 998, 998, 999, 999),
            OcrBox("中心", 500, 500, 490, 490, 510, 510),
        ))
        for (target in listOf("@(235,380)", "@(515,620)", "@(375,500)")) assertTrue(target in note)
        for (bad in listOf(other.copy(role = "pwd"), other.copy(text = "确认支付"))) {
            val overlap = page(item, bad.copy(top = 610, bottom = 800))
            assertFalse(SkydiveActionGuard.allows(zoom, overlap, "看清楚", false))
            assertNull(SkydiveActionGuard.zoomRegion(zoom, overlap))
        }
        val edge = parseAction("""{"type":"zoom","x":90,"y":10}""")
        assertEquals(SolSpatialScreenMap.ZoomRegion(0, 0, 230, 130), SkydiveActionGuard.zoomRegion(edge, screen))
        val bounds = parseAction("""{"type":"zoom","x":10,"y":15,"to_x":860,"to_y":910}""")
        assertEquals(SolSpatialScreenMap.ZoomRegion(10, 15, 860, 910), SkydiveActionGuard.zoomRegion(bounds, screen))
    }

    @Test fun eachStreamingSplitSkipsReasoningAndFencesAndRepairsOnlyJsonSyntax() {
        val fake = """{"say":"不播。","label":"不可见","action":{"type":"home"}}"""
        val candidate = """{"type":"type_text","element":3,"text":"原文,} ,]
下一行 \"ok\"",}"""
        val answer = """{"say":"开始。
我来输入","label":"输入","steps":[$candidate,{"type":"done",},],}"""
        for (prefix in listOf(
            "<ThInK>$fake</ThInK>\n",
            "<think><think>内部</think>$fake</think>\n",
            "<reasoning>$fake</reasoning>\n",
            "Analysis: $fake\nFinal answer:\n",
            "One possible answer was $fake. Here is the final output:\n",
            "<|start|>assistant<|channel|>analysis<|message|>$fake<|end|><|start|>assistant<|channel|>final<|message|>",
            "我将根据屏幕信息 {这里是说明} 回答。\n",
        )) {
            val raw = "${prefix}```json\n$answer\n```"
            val parsed = checkNotNull(Engine.parseDecision(raw))
            assertEquals("开始。\n我来输入", parsed.say)
            assertEquals("原文,} ,]\n下一行 \"ok\"", parsed.action.text)
            assertEquals(2, parsed.steps.size)
            assertEquals(3, parsed.action.elementId)
            val stream = Engine.StreamingSay()
            val speech = mutableListOf<String>()
            val live = StringBuilder()
            for (c in raw) {
                live.append(c)
                stream.push(live, speech::add)
                Engine.extractStreamingLabel(live)?.let { assertEquals("输入", it) }
                Engine.extractStreamingFields(live).say?.let { assertEquals(parsed.say, it) }
                Engine.extractCompletedStreamingAction(live)?.let {
                    assertTrue(it.fromSteps)
                    assertEquals(parsed.action, it.action)
                }
            }
            assertEquals("开始。", Engine.extractEarlySay(raw))
            assertEquals(listOf("开始。"), speech)
            stream.finish(parsed.say, speech::add)
            assertEquals(parsed.say, speech.joinToString(""))
        }
    }

    @Test fun noThinkingInSpokenFieldsAndNoActionCompletedFromAnUnclosedObject() {
        val raw = """{"say":"你好。","action":{"type":"done"}}"""
        for (prelude in listOf("<think>别念。</think>", "分析：别念。\n最终回答：", "**Analysis:** Draft.\n**Final answer:** ")) {
            val reply = """{"say":"${prelude}你好。","label":"${prelude}问候","action":{"type":"done"}}"""
            assertEquals("你好。", Engine.parseDecision(reply)?.say)
            assertEquals("问候", Engine.extractStreamingLabel(reply))
            val speech = mutableListOf<String>()
            val cursor = Engine.StreamingSay()
            for (i in reply.indices) cursor.push(reply.take(i + 1), speech::add)
            assertTrue(speech.isEmpty())
            cursor.finish(Engine.parseDecision(reply)!!.say, speech::add)
            assertEquals(listOf("你好。"), speech)
        }
        for (bad in listOf("<think>$raw", """{"action":{"type":"click","element":3,"text":"}""")) {
            assertNull(Engine.parseDecision(bad))
            assertNull(Engine.extractCompletedStreamingAction(bad))
            assertNull(Engine.extractEarlySay(bad))
        }
    }

    @Test fun officialKeysAndAliasesAreRecognizedByBothParsers() {
        val screen = page(search.copy(focused = true))
        val password = page(search.copy(focused = true, role = "pwd"))
        val keys = listOf("select_all", "copy", "cut", "paste", "undo", "redo", "enter", "search", "send",
            "backspace", "clear", "tab", "up", "down", "left", "right", "back", "home", "spotlight", "recents")
        for (key in keys) {
            assertTrue(key in Engine.SYSTEM_PROMPT)
            val action = parseAction("""{"type":"press_key","key":"$key"}""")
            assertEquals(key, action.key)
            for (streaming in listOf(true, false)) {
                assertTrue(key, SkydiveActionGuard.allows(action, screen, "浏览", streaming))
                assertFalse(key, SkydiveActionGuard.allows(action, password, "浏览", streaming))
            }
        }
        for ((alias, canonical) in mapOf("delete" to "backspace", "esc" to "back", "arrowup" to "up", "return" to "enter")) {
            assertEquals(canonical, parseAction("""{"type":"press_key","key":"$alias"}""").key)
        }
        rejectAction("""{"type":"press_key","key":"power"}""")
        rejectAction("""{"type":"press_key"}""")
    }

    @Test fun webUrlsAndTwoFingerZoomInBothDirectionsValidateBeforeStreamingDispatch() {
        val screen = page(search)
        for (field in listOf("url", "text")) {
            for (url in listOf("https://example.org/a?q=x%20y", "http://example.test")) {
                val action = parseAction("""{"type":"open_url","$field":"$url"}""")
                assertEquals(url, action.text)
                for (streaming in listOf(true, false)) {
                    assertTrue(SkydiveActionGuard.allows(action, screen, "浏览", streaming))
                    assertFalse(SkydiveActionGuard.allows(action.copy(text = "file:///path"), screen, "浏览", streaming))
                }
            }
            for (url in listOf("javascript:alert(1)", "file:///path", "https:///path", "intent://host",
                "https://example.org\nfile:///path", "http://")) {
                rejectAction(JSONObject().put("type", "open_url").put(field, url).toString())
            }
        }
        rejectAction("""{"type":"open_url","text":"https://example.org","url":"file:///path"}""")
        for (scale in listOf(0.55f, 2.1f)) {
            val pinch = parseAction("""{"type":"pinch","target":"搜索","scale":$scale}""")
            assertEquals(scale, pinch.scale, 0f)
            val grounded = Engine.groundAction(pinch, screen)
            assertTrue(grounded.hasCoords)
            for (streaming in listOf(true, false)) {
                assertTrue(SkydiveActionGuard.allows(grounded, screen, "浏览", streaming))
                assertFalse(SkydiveActionGuard.allows(grounded.copy(scale = Float.NaN), screen, "浏览", streaming))
            }
        }
        for (scale in listOf("0", "-1", "1", "\"oops\"")) rejectAction("""{"type":"pinch","scale":$scale}""")
    }
}
