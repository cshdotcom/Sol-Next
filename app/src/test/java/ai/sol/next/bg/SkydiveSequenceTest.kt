// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SkydiveSequenceTest {
    private val args = Json.parseToJsonElement("""
        {"op":"run_sequence","expected_pkg":"org.example","expected_state":"s27",
         "targets":["向左","向左","向右"],"count":8,"counter":"已处理 9 项","invariants":["异常 0","就绪"]}
    """).jsonObject
    private val plan = requireNotNull(SkydiveSequence.parse(args))

    private fun parse(vararg changes: Pair<String, JsonElement>) =
        SkydiveSequence.parse(JsonObject(args + changes))

    private val counter = UiItem(
        1, "txt", "已处理 9 项", "", "", "TextView", 0, 0, 140, 40, 70, 20, 0, 0, 140, 40,
        clickable = false, editable = false, checkable = false, checked = false,
        scrollable = false, focused = false, isPassword = false, isWebView = false)
    private val next = counter.copy(label = "已处理 10 项")
    private val errors = counter.copy(id = 2, label = "异常 0", topPx = 50, bottomPx = 90)
    private val ready = counter.copy(id = 3, label = "就绪", topPx = 100, bottomPx = 140)
    private fun screen(vararg items: UiItem) =
        ScreenRead(3, "org.example", 720, 1280, items.toList(), false, sparse = false, formattedTree = "")

    @Test fun countIsTotalAndConsecutiveIdenticalTargetsNeedTheirOwnReceipts() {
        assertEquals(listOf("向左","向左","向右","向左","向左","向右","向左","向左"),
            (0 until plan.count).map(plan::label))
        val before = screen(counter, errors, ready)
        val after = screen(next.copy(id = 4), errors, ready)
        assertTrue(plan.canWait(before, 0))
        assertFalse(plan.check(before, 1))
        assertTrue(plan.check(after, 1))
        assertFalse(plan.canWait(after, 0))
        assertTrue(plan.canWait(after, 1))
        assertFalse(plan.check(after, 2))
        assertFalse(plan.canWait(before, 1))
        assertFalse(plan.check(before, -1))
        val end = screen(counter.copy(label = "已处理 17 项"), errors, ready)
        assertTrue(plan.check(end, 8))
        assertFalse(plan.canWait(end, 8))
        assertFalse(plan.check(end, 9))
        assertThrows(IllegalArgumentException::class.java) { plan.label(plan.count) }
    }

    @Test fun zeroPaddingAndWidthChangesAreExact() {
        val padded = requireNotNull(parse("counter" to JsonPrimitive("第0998页")))
        assertEquals("第0999页", padded.counterAt(1))
        assertEquals("第1000页", padded.counterAt(2))
        assertTrue(padded.check(screen(counter.copy(label = "第0999页"), errors, ready), 1))
        assertFalse(padded.check(screen(counter.copy(label = "第999页"), errors, ready), 1))
        val single = requireNotNull(SkydiveSequence.parse(JsonObject(args - "invariants")))
        assertTrue(single.check(screen(next), 1))
    }

    @Test fun noWaitingThroughSkippedProgressDuplicateLabelsOrChangedGuards() {
        for (bad in listOf(
            screen(), screen(next), screen(errors, ready),
            screen(next, next, errors, ready), screen(counter, next, errors, ready),
            screen(next, errors, ready, errors.copy(label = "异常 1")),
            screen(next, errors, ready, ready), screen(counter, errors.copy(label = "异常 1"), ready),
            screen(counter, errors, ready.copy(label = "尚未就绪")),
            screen(next.copy(label = "已处理 100 项"), errors, ready),
            screen(next.copy(label = "已处理 10 项！"), errors, ready),
            screen(next.copy(label = "已处理 11 项"), errors, ready),
            screen(next.copy(label = "已处理 8 项"), errors, ready),
            screen(next, errors, ready.copy(hint = counter.label)),
        )) {
            assertFalse(plan.check(bad, 1))
            assertFalse(plan.canWait(bad, 0))
        }
    }

    @Test fun rejectsMissingOrUntrustedNativeEvidence() {
        val good = screen(next, errors, ready)
        for (bad in listOf(good.copy(pkg = "org.example.other"), good.copy(displayId = 0),
            good.copy(width = 0), good.copy(hasWebView = true), good.copy(hasCanvasSurface = true))) {
            assertFalse(plan.check(bad, 1))
        }
        for (bad in listOf(next.copy(role = "ocr"), next.copy(isWebView = true),
            next.copy(isPassword = true), next.copy(enabled = false), next.copy(editable = true),
            next.copy(scrollable = true), next.copy(clickable = true), next.copy(checkable = true),
            next.copy(rightPx = 0), next.copy(topPx = -1), next.copy(bottomPx = 1290))) {
            assertFalse(plan.check(screen(bad, errors, ready), 1))
        }
    }

    @Test fun rejectsMalformedOrUnboundedPlansBeforeAnyInput() {
        for (key in listOf("op", "expected_pkg", "expected_state", "targets", "counter", "count")) {
            assertNull(SkydiveSequence.parse(JsonObject(args - key)))
        }
        for (value in listOf("n/a", "1/2", "-1", "1.5", " 8", "9223372036854775807", "0".repeat(96))) {
            assertNull(parse("counter" to JsonPrimitive(value)))
        }
        for (value in listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(301), JsonPrimitive(1.5),
            JsonPrimitive("10"), JsonPrimitive(true), JsonNull)) assertNull(parse("count" to value))
        assertNotNull(parse("count" to JsonPrimitive(300)))
        assertNull(parse("op" to JsonPrimitive("do_steps")))
        assertNull(parse("nx" to JsonPrimitive(5)))
        assertNull(parse("screen" to JsonNull))
        assertNull(parse("include_image" to JsonPrimitive("false")))
        assertNull(parse("targets" to JsonArray(emptyList())))
        assertNull(parse("targets" to JsonArray(List(33) { JsonPrimitive("向右") }), "count" to JsonPrimitive(50)))
        for (bad in listOf("删除", "Send", "支付", "向右\n", "", "已处理 11 项", "就绪")) {
            assertNull(parse("targets" to JsonArray(listOf(JsonPrimitive("向右"), JsonPrimitive(bad)))))
        }
        for (bad in listOf(JsonNull, JsonPrimitive("就绪"), JsonArray(listOf(JsonPrimitive(1))),
            JsonArray(listOf(JsonPrimitive("已处理 99 项"))), JsonArray(List(2) { JsonPrimitive("就绪") }),
            JsonArray(List(9) { JsonPrimitive("项目${it}") }))) assertNull(parse("invariants" to bad))
    }
}
