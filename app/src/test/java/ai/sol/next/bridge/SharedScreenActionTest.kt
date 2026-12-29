// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.view.KeyEvent
import ai.sol.next.core.graph.MultiTouchPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SharedScreenActionTest {
    private val tap = """{"type":"click","x":50,"y":200,"button":"left"}"""
    private val double = tap.replace("click", "double_click")
    private val wait = """{"type":"wait","ms":6000}"""
    private fun parse(raw: String, w: Int = 101, h: Int = 201) =
        SharedScreenAction.parse(Json.parseToJsonElement(raw).jsonObject, w, h)

    @Test fun explicitDragDurationIsAnIntegerAndNeverSilentlyClipped() {
        fun drag(ms: String) = """{"type":"drag","duration_ms":$ms,"path":[{"x":0,"y":0},{"x":100,"y":200}]}"""
        for (duration in listOf(100L, 370L, 1_200L)) {
            assertEquals(duration, parse(drag(duration.toString()))?.single()?.durationMs)
        }
        for (bad in listOf("99", "1201", "null", "123.4", "\"450\"", "false")) {
            assertNull(parse("""{"actions":[$tap,${drag(bad)}]}"""))
        }
    }

    private fun gesture(vararg paths: String) = """{"type":"gesture","tracks":[${paths.joinToString(",")}]}"""
    private fun track(vararg ms: Int) = ms.joinToString(",", "[", "]") { """{"x":50,"y":100,"ms":$it}""" }

    @Test fun timedFingersPreservePositionsPausesAndOrderAsOneAction() {
        val curved = """[{"x":0,"y":200,"ms":0},{"x":50,"y":100,"ms":60},{"x":100,"y":0,"ms":400}]"""
        val raw = gesture(track(50, 80, 1200), curved)
        val action = parse(raw)!!.single()
        assertEquals("gesture", action.action)
        assertEquals(1_200L, action.durationMs)
        assertEquals(listOf(50L, 0L), action.tracks.map { it.startMs })
        assertEquals(listOf(1_200L, 400L), action.tracks.map { it.endMs })
        assertEquals(listOf(MultiTouchPoint(0, 999, 0), MultiTouchPoint(500, 500, 60),
            MultiTouchPoint(999, 0, 400)), action.tracks[1].timedPoints())
        assertEquals(3, action.tracks.first().timedPoints().size)
        assertEquals(action, parse("""{"actions":[$raw,$tap]}""")!!.first())
        assertEquals(action, parse("""{"action":$raw}""")!!.single())
        assertEquals(5, parse(gesture(*Array(5) { track(*IntArray(64) { it }) }))!!.single().tracks.size)
    }

    @Test fun invalidTrackRejectsWholeBatchBeforeItsFirstInput() {
        val valid = gesture(track(0, 40))
        for (bad in listOf(
            gesture(), gesture("null"), gesture("[]"), gesture(track(0)), gesture(track(1, 50)),
            gesture(track(-1, 1)), gesture(track(0, 1201)), gesture(track(0, 80, 80)), gesture(track(0, 80, 79)),
            gesture(track(0, 60), track(60, 80)), gesture(track(0, 50), track(100, 200)),
            gesture(track(0, 40), track(20, 80), track(50, 90)),
            gesture(*Array(6) { track(0, 40) }), gesture(track(*IntArray(65) { it })),
            valid.replace("50", "101"), valid.replace("100", "201"), valid.replace("40", "\"40\""),
            valid.replace("40", "40.5"), valid.replace("40", "40,\"extra\":0"),
            valid.replace("40", "null"), valid.replace("tracks", "path"),
        )) {
            assertNull(bad, parse("""{"actions":[$tap,$bad]}"""))
        }
    }

    @Test fun normalizesScreenPixelsAndSupportsAllWrappers() {
        val expected = listOf(SharedScreenAction("tap", 0.5f, 1f))
        assertEquals(expected, parse(tap))
        assertEquals(expected, parse("""{"action":$tap}"""))
        assertEquals(expected, parse("""{"actions":[$tap]}"""))
        assertEquals(expected + expected, parse(double))
        assertNull(parse(tap, w = 1))
        assertNull(parse(tap, h = 1))
        for (badX in listOf("-1", "100.000001", "101", "\"100\"", "null", "true", "1e999")) {
            assertNull(badX, parse(tap.replace("50", badX)))
        }
        assertNull(parse(tap.replace("left", "right")))
        assertNull(parse("""{"action":$tap,"actions":[$tap]}"""))
        assertNull(parse(tap.dropLast(1) + ""","action":"type"}"""))
    }

    @Test fun validatesEveryActionAndTotalBudgetBeforeExecution() {
        assertEquals(4, parse("""{"actions":[$double,$double]}""")?.size)
        assertNull(parse("""{"actions":[$double,$double,$tap]}"""))
        assertNull(parse("""{"actions":[$tap,$wait,$wait]}"""))
        assertNull(parse("""{"actions":[$tap,{"type":"launch","package":"other"}]}"""))
        assertNull(parse(wait.replace("6000", "500.000001")))
        assertEquals(500L, parse("""{"type":"wait"}""")?.single()?.durationMs)
        assertEquals(10000L, parse(wait.replace("6000", "10000"))?.single()?.durationMs)
        assertNull(parse(wait.replace("6000", "10001")))
    }

    @Test fun rejectsDegenerateGesturesAndReversesScrollForTouch() {
        val scroll = """{"type":"scroll","x":50,"y":100,"scroll_x":-75,"scroll_y":50}"""
        assertEquals(SharedScreenAction("swipe", .5f, .5f, 1f, .25f, durationMs = 260L), parse(scroll)?.single())
        assertNull(parse("""{"type":"scroll","x":0,"y":0,"scroll_x":0,"scroll_y":50}"""))
        assertNull(parse("""{"type":"scroll","x":5,"y":5,"scroll_x":0.1,"scroll_y":0}"""))
        val drag = """{"type":"drag","path":[{"x":0,"y":0},{"x":50,"y":100},{"x":100,"y":200}]}"""
        val vertices = listOf(0 to 0, 500 to 500, 999 to 999)
        assertEquals(SharedScreenAction("drag", durationMs = 600L, path = vertices), parse(drag)?.single())
        val loop = drag.replace("100,\"y\":200", "0,\"y\":0")
        assertEquals(listOf(0 to 0, 500 to 500, 0 to 0), parse(loop)?.single()?.path)
        assertNull(parse(drag.replace("50", "101")))
        assertNull(parse("""{"type":"drag","path":[{"x":20,"y":20},{"x":20,"y":20}]}"""))
    }

    private fun scroll(x: Int, y: Int, dx: Int, dy: Int) =
        """{"type":"scroll","x":$x,"y":$y,"scroll_x":$dx,"scroll_y":$dy}"""

    @Test fun clippingCannotTurnScrollingIntoAHoldOrSidewaysGesture() {
        for (bad in listOf(
            scroll(540, 1, 0, 900), scroll(540, 2398, 0, -900),
            scroll(1, 1200, 500, 0), scroll(1078, 1200, -500, 0),
            scroll(540, 1, 125, 900), scroll(1, 1200, 500, 200),
            scroll(540, 1200, 0, 1), scroll(540, 1200, 0, 0),
        )) {
            assertNull(bad, parse(bad, 1080, 2400))
            assertNull(bad, parse("""{"actions":[$tap,$bad]}""", 1080, 2400))
        }
    }

    @Test fun swipesPreserveDirectionAndDurationAcrossScaleAndOrientation() {
        val down = parse(scroll(270, 900, 0, 600), 541, 1201)?.single()
        assertEquals(SharedScreenAction("swipe", .5f, .75f, .5f, .25f, durationMs = 260L), down)
        assertEquals(down, parse(scroll(540, 1800, 0, 1200), 1081, 2401)?.single())
        assertEquals(SharedScreenAction("swipe", .5f, .25f, .5f, .75f, durationMs = 260L),
            parse(scroll(270, 300, 0, -600), 541, 1201)?.single())
        assertEquals(SharedScreenAction("swipe", .75f, .5f, .25f, .5f, durationMs = 260L),
            parse(scroll(900, 270, 600, 0), 1201, 541)?.single())
        assertEquals(SharedScreenAction("swipe", .25f, .5f, .75f, .5f, durationMs = 260L),
            parse(scroll(300, 270, -600, 0), 1201, 541)?.single())
    }

    @Test fun scrollTimingReflectsActualTravelAndHasABoundedMaximum() {
        fun swipe(start: Int, delta: Int) = parse(scroll(270, start, 0, delta), 541, 1201)!!.single()
        val clipped = swipe(120, 900)
        assertEquals(swipe(120, 120), clipped)
        assertTrue(clipped.durationMs in 160L until swipe(900, 900).durationMs)
        assertEquals(360L, swipe(1200, 15000).durationMs)
        assertNull(parse(scroll(270, 600, 0, 20), 541, 1201))
        assertNull(parse(scroll(540, 1200, 0, 40), 1081, 2401))
    }

    @Test fun acceptsOneSafeKeyAndBoundsNodeAndTextInput() {
        fun key(keys: String) = parse("""{"type":"keypress","keys":[$keys]}""")
        assertEquals(KeyEvent.KEYCODE_ENTER, key("\"Enter\"")?.single()?.keyCode)
        assertNull(key("\"Power\""))
        assertNull(key("\"Ctrl\",\"A\""))
        assertEquals(1, parse("""{"type":"click_node","node_id":1}""")?.single()?.nodeId)
        assertNull(parse("""{"type":"click_node","node_id":0}"""))
        assertNull(parse("""{"type":"long_click_node","node_id":1201}"""))
        val text = "x".repeat(2000)
        assertEquals(text, parse("""{"type":"type","text":"$text"}""")?.single()?.text)
        assertNull(parse("""{"type":"type","text":"x$text"}"""))
    }
}
