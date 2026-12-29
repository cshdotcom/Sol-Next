// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.view.KeyEvent
import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class SharedScreenAction(
    val action: String,
    val x: Float = 0f,
    val y: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val text: String = "",
    val keyCode: Int = -1,
    val nodeId: Int = -1,
    val durationMs: Long = 320L,
    val path: List<Pair<Int, Int>> = emptyList(),
    val tracks: List<MultiTouchTrack> = emptyList(),
) {
    companion object {
        const val GUIDE: String = "Send {\"actions\":[...]} or one action object. Use fresh accessibility node IDs for click_node/long_click_node {node_id} when available. Coordinates are screen pixels: click/double_click {x,y}; drag {path:[{x,y},...]} with optional duration_ms 100..1200; gesture {tracks:[[{x,y,ms},...],...]} for 1..5 overlapping fingers, 2..64 points each, increasing ms 0..1200 starting at 0; scroll {x,y,scroll_x,scroll_y}; type {text}; keypress one safe key such as ENTER, TAB, DEL, BACKSPACE, DELETE, ESC, SPACE, UP, DOWN, LEFT, RIGHT, PAGEUP, PAGEDOWN, END, BACK, or HOME; wait {ms} (ms optional); screenshot."

        const val MAX_ACTIONS = 4
        const val DEFAULT_WAIT_MS = 500L
        const val MAX_WAIT_MS = 10_000L
        const val MAX_GESTURE_MS = 1_200L
        const val MIN_DRAG_MS = 100L
        const val MAX_FINGERS = 5
        const val MAX_POINTS = 64
        private const val MAX_TEXT_LENGTH = 2_000
        private const val SCROLL_MIN_MS = 160L
        private const val SCROLL_MAX_MS = 360L

        /** Parses a computer-use action list or one model-produced action into normalized input. */
        fun parse(raw: JsonObject, width: Int, height: Int): List<SharedScreenAction>? {
            if (width <= 1 || height <= 1) return null

            val entries: List<JsonObject> = when {
                raw.containsKey("actions") -> {
                    if (!raw.keys.all { it == "actions" }) return null
                    val actions = raw["actions"] as? JsonArray ?: return null
                    if (actions.isEmpty() || actions.size > MAX_ACTIONS) return null
                    actions.map { it as? JsonObject ?: return null }
                }
                raw["action"] is JsonObject -> {
                    if (raw.keys != setOf("action")) return null
                    listOf(raw["action"] as JsonObject)
                }
                else -> listOf(raw)
            }

            val out = ArrayList<SharedScreenAction>(entries.size)
            var waitMs = 0L
            for (entry in entries) {
                if (entry.containsKey("type") && entry.containsKey("action") && entry["type"] != entry["action"]) return null
                val typeValue = entry["type"] ?: entry["action"] ?: return null
                val type = (typeValue as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.lowercase(Locale.ROOT) ?: return null
                val parsed = parseOne(type, entry, width, height) ?: return null
                // The dispatcher has a single deadline for the whole batch. Reject excessive
                // delays before it executes a preceding tap or text input.
                if (type == "wait") {
                    waitMs += parsed.single().durationMs
                    if (waitMs > MAX_WAIT_MS) return null
                }
                out += parsed
                if (out.size > MAX_ACTIONS) return null
            }
            return out.takeIf { it.isNotEmpty() }
        }

        private fun parseOne(type: String, obj: JsonObject, width: Int, height: Int): List<SharedScreenAction>? {
            return when (type) {
                "click" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "button")) return null
                    if (!leftButtonOnly(obj)) return null
                    val (x, y) = point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("tap", x = x, y = y))
                }
                "double_click" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "button")) return null
                    if (!leftButtonOnly(obj)) return null
                    val (x, y) = point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("tap", x = x, y = y), SharedScreenAction("tap", x = x, y = y))
                }
                "click_node", "long_click_node" -> {
                    if (!onlyKeys(obj, "type", "action", "node_id")) return null
                    val id = integer(obj["node_id"]) ?: return null
                    if (id !in 1..1_200) return null
                    listOf(SharedScreenAction(if (type == "click_node") "node_click" else "node_long_click", nodeId = id))
                }
                "scroll" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "scroll_x", "scroll_y")) return null
                    val (startPixelX, startPixelY) = pixelPoint(obj, width, height) ?: return null
                    val dx = number(obj["scroll_x"]) ?: return null
                    val dy = number(obj["scroll_y"]) ?: return null
                    scroll(startPixelX, startPixelY, dx, dy, width, height)
                }
                "drag" -> {
                    if (!onlyKeys(obj, "type", "action", "path", "duration_ms")) return null
                    val duration = obj["duration_ms"]?.let { integer(it)?.toLong() ?: return null } ?: 600L
                    if (duration !in MIN_DRAG_MS..MAX_GESTURE_MS) return null
                    val path = obj["path"] as? JsonArray ?: return null
                    if (path.size !in 2..MAX_POINTS) return null
                    val points = path.map {
                        val pointObj = it as? JsonObject ?: return null
                        if (!onlyKeys(pointObj, "x", "y")) return null
                        pixelPoint(pointObj, width, height) ?: return null
                    }
                    // Preserve all waypoints, including paths returning to their origin.
                    val normalized = points.map { (x, y) ->
                        (999.0 * x / (width - 1)).roundToInt() to (999.0 * y / (height - 1)).roundToInt()
                    }
                    if (normalized.all { it == normalized.first() } || points.all { (x, y) ->
                            kotlin.math.abs(x - points.first().first) < 1 &&
                                kotlin.math.abs(y - points.first().second) < 1
                        }) return null
                    listOf(SharedScreenAction("drag", durationMs = duration, path = normalized))
                }
                "gesture" -> {
                    if (!onlyKeys(obj, "type", "action", "tracks")) return null
                    val raw = obj["tracks"] as? JsonArray ?: return null
                    if (raw.size !in 1..MAX_FINGERS) return null
                    val tracks = raw.map { parseTrack(it, width, height) ?: return null }
                    // Preserve delayed fingers and stationary holds. Disjoint strokes would
                    // generate independent taps, even if one ends when the next starts.
                    if (tracks.none { it.startMs == 0L } || tracks.maxOf { it.startMs } >= tracks.minOf { it.endMs }) return null
                    listOf(SharedScreenAction("gesture", durationMs = tracks.maxOf { it.endMs }, tracks = tracks))
                }
                "type" -> {
                    if (!onlyKeys(obj, "type", "action", "text")) return null
                    val text = string(obj["text"]) ?: return null
                    if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return null
                    listOf(SharedScreenAction("type", text = text))
                }
                "keypress" -> {
                    if (!onlyKeys(obj, "type", "action", "keys")) return null
                    val keys = obj["keys"] as? JsonArray ?: return null
                    if (keys.size != 1) return null
                    val key = string(keys.single())?.uppercase(Locale.ROOT) ?: return null
                    val code = when (key) {
                        "BACK" -> KeyEvent.KEYCODE_BACK
                        "HOME" -> KeyEvent.KEYCODE_HOME
                        "ENTER" -> KeyEvent.KEYCODE_ENTER
                        "TAB" -> KeyEvent.KEYCODE_TAB
                        "DEL", "BACKSPACE" -> KeyEvent.KEYCODE_DEL
                        "DELETE" -> KeyEvent.KEYCODE_FORWARD_DEL
                        "ESCAPE", "ESC" -> KeyEvent.KEYCODE_ESCAPE
                        "SPACE" -> KeyEvent.KEYCODE_SPACE
                        "UP", "ARROWUP" -> KeyEvent.KEYCODE_DPAD_UP
                        "DOWN", "ARROWDOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                        "LEFT", "ARROWLEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                        "RIGHT", "ARROWRIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                        "PAGEUP", "PAGE_UP" -> KeyEvent.KEYCODE_PAGE_UP
                        "PAGEDOWN", "PAGE_DOWN" -> KeyEvent.KEYCODE_PAGE_DOWN
                        "END" -> KeyEvent.KEYCODE_MOVE_END
                        else -> return null
                    }
                    listOf(SharedScreenAction("key", keyCode = code))
                }
                "wait" -> {
                    if (!onlyKeys(obj, "type", "action", "ms")) return null
                    val ms = obj["ms"]?.let { integer(it)?.toLong() ?: return null } ?: DEFAULT_WAIT_MS
                    if (ms !in 0L..MAX_WAIT_MS) return null
                    listOf(SharedScreenAction("wait", durationMs = ms))
                }
                "screenshot" -> {
                    if (!onlyKeys(obj, "type", "action")) return null
                    listOf(SharedScreenAction("screenshot"))
                }
                // Android touch displays have no persistent mouse pointer. A move is a fresh
                // observation boundary so the model can inspect the current screen again.
                "move" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y")) return null
                    point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("screenshot"))
                }
                else -> null
            }
        }

        private fun onlyKeys(obj: JsonObject, vararg allowed: String): Boolean = obj.keys.all { it in allowed }

        private fun leftButtonOnly(obj: JsonObject): Boolean {
            val button = obj["button"] ?: return true
            return string(button)?.lowercase(Locale.ROOT) == "left"
        }

        private fun point(obj: JsonObject, width: Int, height: Int): Pair<Float, Float>? {
            val (px, py) = pixelPoint(obj, width, height) ?: return null
            return (px / (width - 1)).toFloat() to (py / (height - 1)).toFloat()
        }

        private fun scroll(
            x: Double, y: Double, dx: Double, dy: Double, width: Int, height: Int,
        ): List<SharedScreenAction>? {
            val maxX = (width - 1).toDouble()
            val maxY = (height - 1).toDouble()
            val endX = (x - dx).coerceIn(0.0, maxX)
            val endY = (y - dy).coerceIn(0.0, maxY)
            val travelX = abs(x - endX)
            val travelY = abs(y - endY)
            // A clipped swipe may become a tap or move only the wrong axis. Measure the
            // intended axis after clipping. Keep the start inside the requested control.
            // Observations can be downscaled, so scale the guard with the shorter side.
            val minTravel = maxOf(12.0, minOf(maxX, maxY) / 24.0)
            if (abs(dx) >= abs(dy) && travelX < minTravel ||
                abs(dy) >= abs(dx) && travelY < minTravel) return null
            val fraction = maxOf(travelX / maxX, travelY / maxY)
            return listOf(SharedScreenAction(
                "swipe", (x / maxX).toFloat(), (y / maxY).toFloat(),
                (endX / maxX).toFloat(), (endY / maxY).toFloat(),
                durationMs = SCROLL_MIN_MS + ((SCROLL_MAX_MS - SCROLL_MIN_MS) * fraction).roundToLong(),
            ))
        }

        private fun parseTrack(value: JsonElement, width: Int, height: Int): MultiTouchTrack? {
            val raw = value as? JsonArray ?: return null
            if (raw.size !in 2..MAX_POINTS) return null
            val points = ArrayList<MultiTouchPoint>(raw.size)
            for (item in raw) {
                val point = item as? JsonObject ?: return null
                if (!onlyKeys(point, "x", "y", "ms")) return null
                val (x, y) = pixelPoint(point, width, height) ?: return null
                val time = integer(point["ms"])?.toLong() ?: return null
                if (time !in 0L..MAX_GESTURE_MS || time <= (points.lastOrNull()?.atMs ?: -1L)) return null
                points += MultiTouchPoint(
                    (999.0 * x / (width - 1)).roundToInt(), (999.0 * y / (height - 1)).roundToInt(), time,
                )
            }
            val first = points.first()
            val last = points.last()
            return MultiTouchTrack(first.x, first.y, last.x, last.y, first.atMs, last.atMs, points)
        }

        private fun pixelPoint(obj: JsonObject, width: Int, height: Int): Pair<Double, Double>? {
            val px = number(obj["x"]) ?: return null
            val py = number(obj["y"]) ?: return null
            if (px !in 0.0..(width - 1).toDouble() || py !in 0.0..(height - 1).toDouble()) return null
            return px to py
        }

        private fun number(value: JsonElement?): Double? {
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString || primitive.booleanOrNull != null) return null
            return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
        }

        private fun string(value: JsonElement?): String? {
            val primitive = value as? JsonPrimitive ?: return null
            return primitive.content.takeIf { primitive.isString }
        }

        private fun integer(value: JsonElement?): Int? {
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString || primitive.booleanOrNull != null) return null
            return primitive.content.toIntOrNull()
        }
    }
}
