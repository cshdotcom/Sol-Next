/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Pure Kotlin port of the MIT-licensed Skydive DataChannel protocol from fun.inc Joyride.
 */

package ai.sol.next.skydive

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure zero-dependency Kotlin implementation of OpenAI's official Skydive WebRTC DataChannel
 * protocol (replacing QuickJS for zero native `.so` bloat, zero JNI overhead, and deterministic
 * JVM unit testing).
 *
 * Handles:
 * - Handshake lifecycle (`session.created` -> `input.text.append` -> `input.accepted`)
 * - Frame freshness binding (`input_video_capture_ntp_ms` -> `FrameInfo`)
 * - Streaming command batches (`begin` / `delta` / `ready` / `cancelled`) & safety holds
 * - Desktop wire decoding (`move`, `click`, `drag`/`release`, `scroll`, `text`, `press`,
 *   `hotkey`, `hold`, `sleep`, `ink`, `annotations.clear`, `label`, `stop`, `hangup`)
 * - Result receipts (`computer.command.results`), `tool.call` rejection, `closed` & `error`
 */
internal class SolSkydiveProtocolEngine(
    private val send: (String) -> Unit,
    private val activate: () -> Unit,
    private val end: (SolSkydiveCalls.Outcome) -> Unit,
    private val dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
    private val scheduleDelay: (Long, () -> Unit) -> () -> Unit,
    private val holdLimitMs: Long = 10_000L,
    private val handshakeTimeoutMs: Long = 15_000L,
    private val activity: () -> Unit = {},
) {
    data class FrameInfo(val inputWindow: Long, val frameId: Long, val stamp: Long, val width: Int, val height: Int)
    data class Cursor(val x: Int, val y: Int)
    private data class PendingCmd(val stamp: Long?, val type: String?)

    private var sessionId: String? = null
    private var voice = true
    private var initialTask: String? = null
    private var inkEnabled = true
    private var active = false
    private var ended = false
    private var pendingEventId: String? = null
    private var pendingSubmissionId: String? = null
    private var safetyCheckId: String? = null
    private var lastBatchSeq: Long? = null
    private var revision = 0L
    private var commandSerial = 0L
    private val commandLock = Mutex()

    private val acceptedResultIds = LinkedHashSet<String>()
    private val pendingCmds = HashMap<String, PendingCmd?>()
    private val completedCmds = HashSet<String>()
    private val frames = LinkedHashMap<Long, FrameInfo>()
    private var latestFrame: FrameInfo? = null
    private var lastStamp = -1L
    private var cursor: Cursor? = null
    private var activeDragId: Long? = null
    private var activeDragStamp: Long? = null
    private var cancelDragTimer: (() -> Unit)? = null
    private var cancelHandshakeTimer: (() -> Unit)? = null
    private val heldModifiers = mutableListOf<String>()

    fun start(id: String, task: String, ink: Boolean) {
        if (ended) return
        sessionId = id
        voice = task.isEmpty()
        initialTask = task.ifEmpty { null }
        inkEnabled = ink
        cancelHandshakeTimer?.invoke()
        cancelHandshakeTimer = scheduleDelay(handshakeTimeoutMs) {
            if (!active && !ended) fail(SolSkydiveCalls.Outcome.FAILED)
        }
    }

    fun onFrame(inputWindow: Long, frameId: Long, stamp: Long, width: Int, height: Int) {
        if (ended || inputWindow < 0 || stamp <= lastStamp || width < 2 || height < 2) return
        val prev = latestFrame
        if (prev != null && prev.inputWindow != inputWindow) {
            frames.clear()
            interrupt(clearCursor = true)
        }
        val info = FrameInfo(inputWindow, frameId, stamp, width, height)
        latestFrame = info
        lastStamp = stamp
        frames[stamp] = info
        if (frames.size > 64) {
            val oldest = frames.keys.firstOrNull { it != activeDragStamp }
            if (oldest != null) frames.remove(oldest)
        }
    }

    fun interrupt(clearCursor: Boolean = true) {
        revision++
        heldModifiers.clear()
        if (clearCursor) cursor = null
        val dragId = activeDragId
        if (dragId != null) {
            cancelDragTimer?.invoke()
            cancelDragTimer = null
            activeDragId = null
            activeDragStamp = null
            dispatch("cancel_drag", JSONObject().put("gesture_id", dragId)) {}
        }
        for (k in pendingCmds.keys.toList()) pendingCmds[k] = null
        if (clearCursor) {
            frames.clear()
            latestFrame = null
        }
    }

    suspend fun onDataChannelMessage(raw: String) {
        if (ended) return
        if (raw.length > 65_536 || (raw.length > 65_536 / 3 && raw.toByteArray(Charsets.UTF_8).size > 65_536)) {
            fail(SolSkydiveCalls.Outcome.FAILED)
            return
        }
        val event = runCatching { JSONObject(raw) }.getOrNull() ?: run {
            fail(SolSkydiveCalls.Outcome.FAILED)
            return
        }
        val eventType = event.optString("type")
        val countsAsActivity = SolOfficialSessionIdlePolicy.isActivity(eventType)
        if (active && countsAsActivity) activity()
        when (eventType) {
            "error" -> {
                fail(classifyServiceError(event, beforeCreation = !active && pendingEventId == null))
            }
            "closed" -> {
                val ok = active && event.optString("reason") == "server_closed"
                fail(if (ok) SolSkydiveCalls.Outcome.FINISHED else SolSkydiveCalls.Outcome.FAILED)
            }
            "session.created" -> {
                val sid = event.optJSONObject("session")?.optString("id")
                if (active || pendingEventId != null || sid != sessionId) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                if (voice) {
                    cancelHandshakeTimer?.invoke()
                    cancelHandshakeTimer = null
                    active = true
                    activate()
                } else {
                    val text = initialTask
                    initialTask = null
                    if (text.isNullOrBlank()) {
                        fail(SolSkydiveCalls.Outcome.FAILED)
                        return
                    }
                    val eid = UUID.randomUUID().toString()
                    val subId = UUID.randomUUID().toString()
                    pendingEventId = eid
                    pendingSubmissionId = subId
                    send(
                        JSONObject()
                            .put("type", "input.text.append")
                            .put("source", "typed")
                            .put("text", text)
                            .put("event_id", eid)
                            .put("submission_id", subId)
                            .toString(),
                    )
                }
            }
            "input.accepted" -> {
                val delivery = event.optString("delivery")
                val clientEventId = event.optString("client_event_id")
                if (active && delivery == "inference_transport" && event.isNull("submission_id") &&
                    acceptedResultIds.remove(clientEventId)
                ) return
                if (voice && active && pendingEventId == null && delivery == "inference_transport") return
                if (pendingEventId == null || delivery != "inference_transport" || clientEventId != pendingEventId) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                pendingEventId = null
                pendingSubmissionId = null
                cancelHandshakeTimer?.invoke()
                cancelHandshakeTimer = null
                if (!active) {
                    active = true
                    activate()
                }
            }
            "telemetry.frame" -> Unit
            "computer.label.updated" -> {
                if (!active || safetyCheckId != null) return
                val labelObj = event.optJSONObject("label")
                val text = (labelObj?.optString("text") ?: event.optString("label").ifBlank { event.optString("text") }).trim()
                if (text.isNotEmpty() && text.length <= 8192) {
                    dispatchSuspend("skydive_label", JSONObject().put("text", text))
                }
            }
            "tool.call" -> {
                if (!active) return
                val callId = event.optString("call_id")
                if (callId.isBlank() || callId.length > 256) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                sendResult(
                    JSONObject()
                        .put("type", "tool.result.submit")
                        .put("call_id", callId)
                        .put("status", "failed")
                        .put("output", "Tool not declared by Skydive."),
                )
            }
            "computer.safety.started" -> {
                if (!active || safetyCheckId != null) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                val cid = event.optString("check_id")
                if (cid.isBlank()) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                safetyCheckId = cid
                interrupt(clearCursor = true)
            }
            "computer.safety.finished" -> {
                val cid = event.optString("check_id")
                if (safetyCheckId == null || cid != safetyCheckId || event.optString("outcome") != "allowed") {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                safetyCheckId = null
            }
            "computer.commands" -> {
                if (!active || safetyCheckId != null) {
                    fail(SolSkydiveCalls.Outcome.FAILED)
                    return
                }
                handleCommandBatch(event)
            }
            else -> {
                // Voice activity notifications carry no executable payload.
                if (active && !countsAsActivity) fail(SolSkydiveCalls.Outcome.FAILED)
            }
        }
    }

    private suspend fun handleCommandBatch(event: JSONObject) {
        val batchSeq = event.optLong("batch_seq", -1L)
        val updates = event.optJSONArray("updates")
        if (batchSeq < 0L || (lastBatchSeq != null && batchSeq != lastBatchSeq!! + 1L) ||
            updates == null || updates.length() > 128
        ) {
            fail(SolSkydiveCalls.Outcome.FAILED)
            return
        }
        lastBatchSeq = batchSeq
        val startedRevision = revision
        // A suspended readback must not let the next batch overtake it. Safety events and
        // frame changes are still processed immediately and invalidate queued work via revision.
        commandLock.withLock { executeUpdates(updates, startedRevision) }
    }

    private suspend fun executeUpdates(updates: JSONArray, startedRevision: Long) {
        for (i in 0 until updates.length()) {
            if (ended) return
            val update = updates.optJSONObject(i) ?: continue
            val op = update.optString("op")
            val cmdId = update.optString("command_id")
            if (cmdId.isBlank() || cmdId.length > 256 || completedCmds.contains(cmdId)) {
                fail(SolSkydiveCalls.Outcome.FAILED)
                return
            }
            val prev = pendingCmds[cmdId]
            val stamp = if (update.has("input_video_capture_ntp_ms")) {
                update.optLong("input_video_capture_ntp_ms", -1L)
            } else {
                prev?.stamp
            }
            when (op) {
                "begin" -> pendingCmds[cmdId] = if (startedRevision != revision) null else
                    PendingCmd(stamp, update.optString("command_type").ifBlank { null })
                "delta" -> Unit
                "cancelled" -> {
                    pendingCmds.remove(cmdId)
                    completedCmds.add(cmdId)
                }
                "ready" -> {
                    val wasInvalidated = pendingCmds.containsKey(cmdId) && prev == null
                    pendingCmds.remove(cmdId)
                    completedCmds.add(cmdId)
                    val cmd = update.optJSONObject("command")
                    val type = cmd?.optString("type").orEmpty()
                    val isHangup = type == "computer.hangup"
                    val isStop = type == "computer.stop"
                    if (isHangup || (isStop && !voice)) {
                        interrupt(clearCursor = true)
                        acknowledgeCommand(cmdId, "succeeded")
                        closeGracefully()
                        return
                    }
                    if (isStop && voice) {
                        interrupt(clearCursor = false)
                        acknowledgeCommand(cmdId, "succeeded")
                        continue
                    }
                    if (cmd == null || wasInvalidated || startedRevision != revision) {
                        acknowledgeCommand(cmdId, "skipped", "stale_context")
                        continue
                    }
                    val frame = if (stamp != null) frames[stamp] else latestFrame
                    if (frame == null) {
                        // Dependent commands must never reuse a cursor from an older move.
                        interrupt(clearCursor = true)
                        acknowledgeCommand(cmdId, "skipped", "stale_context")
                        continue
                    }
                    val (status, code) = executeDesktopCommand(cmd, frame, stamp ?: frame.stamp)
                    acknowledgeCommand(cmdId, status, code)
                    if (status != "succeeded") interrupt(clearCursor = true)
                }
            }
        }
    }

    private suspend fun executeDesktopCommand(cmd: JSONObject, frame: FrameInfo, stamp: Long): Pair<String, String?> {
        var noUiChange = false
        suspend fun perform(method: String, params: JSONObject): Boolean {
            val ok = dispatchSuspend(method, params.put("input_window", frame.inputWindow))
            noUiChange = !ok && params.optString("action_diagnostic") in
                setOf("no_ui_change", "type_text_readback_failed", "text_unchanged")
            return ok
        }
        fun receipt(ok: Boolean): Pair<String, String?> = when {
            ok -> "succeeded" to null
            noUiChange -> "failed" to "no_ui_change"
            else -> "skipped" to "stale_context"
        }
        return when (val type = cmd.optString("type")) {
            "computer.sleep" -> {
                val ms = cmd.optLong("ms", -1L)
                if (ms < 0L || ms >= holdLimitMs) return "failed" to "invalid_command"
                delay(ms)
                "succeeded" to null
            }
            "computer.move" -> {
                val nx = resolveAxis(cmd.optJSONObject("x"), cursor?.x) ?: return "failed" to "invalid_command"
                val ny = resolveAxis(cmd.optJSONObject("y"), cursor?.y) ?: return "failed" to "invalid_command"
                if (nx !in 0 until frame.width || ny !in 0 until frame.height) return "failed" to "invalid_command"
                cursor = Cursor(nx, ny)
                val dragId = activeDragId
                val ok = if (dragId != null) {
                    perform(
                        "drag",
                        JSONObject().put("x", nx).put("y", ny).put("gesture_id", dragId).put("phase", "move"),
                    )
                } else {
                    perform("skydive_cursor", JSONObject().put("x", nx).put("y", ny))
                }
                receipt(ok)
            }
            "computer.click" -> {
                val c = cursor ?: return "failed" to "invalid_command"
                val button = cmd.optString("button", "left")
                if (button != "left" && button != "right") return "failed" to "invalid_command"
                val count = cmd.optInt("clicks", cmd.optInt("click_count", 1))
                if (count !in 1..3) return "failed" to "invalid_command"
                val ok = perform(
                    "click",
                    JSONObject().put("x", c.x).put("y", c.y).put("mouse_button", button).put("clicks", count),
                )
                receipt(ok)
            }
            "computer.drag" -> {
                val c = cursor ?: return "failed" to "invalid_command"
                val gid = ++commandSerial
                activeDragId = gid
                activeDragStamp = stamp
                cancelDragTimer?.invoke()
                cancelDragTimer = scheduleDelay(holdLimitMs) { interrupt(clearCursor = true) }
                val ok = perform(
                    "drag",
                    JSONObject().put("x", c.x).put("y", c.y).put("gesture_id", gid).put("phase", "down"),
                )
                receipt(ok)
            }
            "computer.release" -> {
                val key = cmd.optString("key").ifBlank { null }
                if (heldModifiers.isNotEmpty() && activeDragId == null) {
                    if (key == null) heldModifiers.clear() else normalizeModifier(key)?.let { heldModifiers.remove(it) }
                    return "succeeded" to null
                }
                val dragId = activeDragId ?: return "skipped" to "stale_context"
                val c = cursor ?: return "skipped" to "stale_context"
                cancelDragTimer?.invoke()
                cancelDragTimer = null
                activeDragId = null
                activeDragStamp = null
                val ok = perform(
                    "drag",
                    JSONObject().put("x", c.x).put("y", c.y).put("gesture_id", dragId).put("phase", "up"),
                )
                receipt(ok)
            }
            "computer.scroll" -> {
                val dx = cmd.optInt("dx", 0)
                val dy = cmd.optInt("dy", 0)
                if (dx == 0 && dy == 0) return "succeeded" to null
                val scale = maxOf(1.0, abs(dx.toDouble()) / (frame.width - 1).coerceAtLeast(1), abs(dy.toDouble()) / (frame.height - 1).coerceAtLeast(1))
                val sdx = (dx / scale).roundToInt()
                val sdy = (dy / scale).roundToInt()
                val origin = cursor ?: Cursor(frame.width / 2, frame.height / 2)
                val startX = origin.x.coerceIn(maxOf(0, -sdx), (frame.width - 1 - sdx).coerceAtLeast(0))
                val startY = origin.y.coerceIn(maxOf(0, -sdy), (frame.height - 1 - sdy).coerceAtLeast(0))
                val ok = perform(
                    "drag",
                    JSONObject()
                        .put("from_x", startX)
                        .put("from_y", startY)
                        .put("to_x", (startX + sdx).coerceIn(0, frame.width - 1))
                        .put("to_y", (startY + sdy).coerceIn(0, frame.height - 1)),
                )
                receipt(ok)
            }
            "computer.text" -> {
                val text = cmd.optString("text", "")
                if (text.isEmpty() || text.length > 8192) return "failed" to "invalid_command"
                val ok = perform("type_text", JSONObject().put("text", text))
                receipt(ok)
            }
            "computer.hold" -> {
                val mod = normalizeModifier(cmd.optString("key")) ?: return "failed" to "invalid_command"
                if (mod !in heldModifiers) heldModifiers.add(mod)
                "succeeded" to null
            }
            "computer.press" -> {
                val key = cmd.optString("key").ifBlank { cmd.optString("character") }
                if (key.isBlank()) return "failed" to "invalid_command"
                val lower = key.lowercase(Locale.ROOT)
                if (heldModifiers.isEmpty() && (lower == "alt+left" || lower == "escape" || lower == "back")) {
                    return receipt(perform("back", JSONObject()))
                }
                val mapped = mapKeyChord(key, heldModifiers)
                val ok = perform("press_key", JSONObject().put("key", mapped))
                receipt(ok)
            }
            "computer.hotkey" -> {
                val name = cmd.optString("name").lowercase(Locale.ROOT)
                val mapped = when (name) {
                    "select_all" -> "ctrl+a"
                    "undo" -> "ctrl+z"
                    "redo" -> "ctrl+shift+z"
                    "copy" -> "ctrl+c"
                    "cut" -> "ctrl+x"
                    "paste" -> "ctrl+v"
                    "back" -> return receipt(perform("back", JSONObject()))
                    "spotlight", "home" -> return receipt(perform("home", JSONObject()))
                    else -> return "failed" to "invalid_command"
                }
                val ok = perform("press_key", JSONObject().put("key", mapped))
                receipt(ok)
            }
            "computer.ink", "computer.annotations.clear" -> {
                if (!inkEnabled) return "failed" to "invalid_command"
                val payload = parseInkCommand(cmd, frame) ?: return "failed" to "invalid_command"
                val ok = perform("skydive_ink", payload)
                receipt(ok)
            }
            "computer.label" -> {
                val text = cmd.optString("text", "").trim()
                if (text.isEmpty() || text.length > 8192) return "failed" to "invalid_command"
                val ok = perform("skydive_label", JSONObject().put("text", text))
                receipt(ok)
            }
            else -> "failed" to "invalid_command"
        }
    }

    private suspend fun dispatchSuspend(method: String, params: JSONObject): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        dispatch(method, params) { ok -> deferred.complete(ok) }
        return deferred.await()
    }

    private fun acknowledgeCommand(commandId: String, status: String, code: String? = null) {
        if (ended) return
        val result = JSONObject().put("command_id", commandId).put("status", status)
        if (code != null) result.put("code", code)
        sendResult(
            JSONObject()
                .put("type", "computer.command.results")
                .put("results", JSONArray().put(result))
                .put("held_modifiers", JSONArray(heldModifiers)),
        )
    }

    private fun sendResult(body: JSONObject) {
        val eid = UUID.randomUUID().toString()
        acceptedResultIds.add(eid)
        // Voice sessions may omit receipts. Bound history without terminating a live conversation.
        if (acceptedResultIds.size > 65_536) acceptedResultIds.remove(acceptedResultIds.first())
        send(body.put("event_id", eid).toString())
    }

    private fun closeGracefully() {
        val notify = !ended && (active || pendingEventId != null)
        stopInternal()
        if (notify) {
            runCatching {
                send(JSONObject().put("type", "session.close").put("event_id", UUID.randomUUID().toString()).toString())
            }
        }
        end(SolSkydiveCalls.Outcome.FINISHED)
    }

    private fun fail(outcome: SolSkydiveCalls.Outcome) {
        if (ended) return
        stopInternal()
        end(outcome)
    }

    fun close() {
        stopInternal()
    }

    private fun stopInternal() {
        ended = true
        cancelHandshakeTimer?.invoke()
        cancelHandshakeTimer = null
        cancelDragTimer?.invoke()
        cancelDragTimer = null
        activeDragId = null
        activeDragStamp = null
        acceptedResultIds.clear()
        pendingCmds.clear()
        frames.clear()
    }

    companion object {
        internal fun resolveAxis(obj: JSONObject?, origin: Int?): Int? {
            if (obj == null) return null
            val hasAbs = obj.has("absolute") && !obj.isNull("absolute")
            val hasRel = obj.has("relative") && !obj.isNull("relative")
            if (hasAbs && !hasRel) {
                val v = obj.optInt("absolute", -1)
                return if (v >= 0) v else null
            }
            if (hasRel && !hasAbs && origin != null) {
                val v = origin + obj.optInt("relative", 0)
                return if (v >= 0) v else null
            }
            return null
        }

        internal fun normalizeModifier(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val name = raw.lowercase(Locale.ROOT).replace(Regex("^(left|right)_?|_?(left|right)$"), "")
            return when (name) {
                "shift" -> "shift"
                "alt", "option" -> "option"
                "ctrl", "control" -> "ctrl"
                "cmd", "command", "meta", "super" -> "cmd"
                else -> null
            }
        }

        internal fun mapKeyChord(raw: String, held: List<String>): String {
            val parts = raw.lowercase(Locale.ROOT).split('+')
            val key = parts.last()
            val mods = (held + parts.dropLast(1).mapNotNull(::normalizeModifier)).toMutableSet()
            val shift = if (mods.remove("shift")) "shift+" else ""
            val primary = mods.firstOrNull()
            return when {
                (primary == "ctrl" || primary == "cmd") && key == "z" -> "ctrl+${shift}z"
                (primary == "ctrl" || primary == "cmd") && shift.isEmpty() && key in setOf("a", "c", "x", "v") -> "ctrl+$key"
                (primary == "ctrl" || primary == "cmd") && shift.isEmpty() && key == "y" -> "ctrl+shift+z"
                primary == null && shift.isEmpty() && (key == "backspace" || key == "delete") -> "BackSpace"
                primary == null && shift.isEmpty() && Regex("^forward_?delete$").matches(key) -> "Delete"
                else -> raw
            }
        }

        internal fun parseInkCommand(cmd: JSONObject, frame: FrameInfo): JSONObject? {
            if (cmd.optString("type") == "computer.annotations.clear") {
                return JSONObject().put("clear", true)
            }
            val tool = cmd.optString("tool")
            val writing = tool == "text1"
            if (!writing && !Regex("^pen[2-7]?$").matches(tool)) return null
            val points = cmd.optJSONArray("points") ?: return null
            if (points.length() == 0 || points.length() > 4096) return null
            val text = cmd.optString("text")
            if (writing && (text.isBlank() || text.length > 8192 || points.length() != 1)) return null
            val xy = JSONArray()
            val pairRx = Regex("^(\\d{1,5}),(\\d{1,5})$")
            for (i in 0 until points.length()) {
                val m = pairRx.matchEntire(points.optString(i)) ?: return null
                val px = m.groupValues[1].toInt()
                val py = m.groupValues[2].toInt()
                if (px !in 0 until frame.width || py !in 0 until frame.height) return null
                xy.put(px).put(py)
            }
            val rawColor = cmd.optString("color")
            val color = if (Regex("^(#[\\da-fA-F]{6}|[a-zA-Z]{1,16})$").matches(rawColor)) rawColor else if (writing) "white" else "blue"
            val size = if (cmd.has("size") && !cmd.isNull("size")) cmd.optDouble("size", if (writing) 24.0 else 4.0) else if (writing) 24.0 else 4.0
            if (!size.isFinite() || size <= 0.0) return null
            return JSONObject().put("xy", xy).put("color", color).put("size", size).apply {
                if (writing) put("text", text)
            }
        }

        internal fun classifyServiceError(event: JSONObject, beforeCreation: Boolean): SolSkydiveCalls.Outcome {
            val errObj = event.optJSONObject("error")
            val code = errObj?.optString("code").orEmpty().ifBlank { event.optString("code") }
            val type = errObj?.optString("type").orEmpty().ifBlank { event.optString("type") }
            if (code == "rate_limit_exceeded" || code == "usage_limit_reached" ||
                type == "rate_limit_exceeded" || type == "usage_limit_reached"
            ) {
                return SolSkydiveCalls.Outcome.LIMITED
            }
            val msg = listOf(code, errObj?.optString("message").orEmpty(), event.optString("message"))
                .joinToString(" ")
                .lowercase(Locale.ROOT)
                .replace('_', ' ')
                .replace('-', ' ')
            if (beforeCreation && listOf(
                    "entitlement", "forbidden", "not entitled", "access denied",
                    "permission denied", "no access", "not have access",
                    "skydive access required", "skydive not enabled", "skydive is not enabled",
                ).any { it in msg }
            ) {
                return SolSkydiveCalls.Outcome.ACCESS_DENIED
            }
            return SolSkydiveCalls.Outcome.FAILED
        }
    }
}

/** Single-threaded coroutine host wrapping [SolSkydiveProtocolEngine]. */
internal class SolSkydiveCalls(
    @Suppress("UNUSED_PARAMETER") context: android.content.Context,
    private val send: (String) -> Unit,
    private val activate: () -> Unit,
    private val end: (Outcome) -> Unit,
    private val dispatch: (String, JSONObject, (Boolean) -> Unit) -> Unit,
    private val activity: () -> Unit = {},
) : AutoCloseable {

    enum class Outcome { FINISHED, FAILED, ACCESS_DENIED, LIMITED }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "SolSkydive-Proto") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false

    private val engine = SolSkydiveProtocolEngine(
        send = { msg -> if (!closed) send(msg) },
        activity = { if (!closed) activity() },
        activate = { if (!closed) main.post(activate) },
        end = { outcome -> if (!closed) main.post { end(outcome) } },
        dispatch = { method, params, done ->
            if (!closed) {
                main.post {
                    if (!closed) dispatch(method, params, done) else done(false)
                }
            } else {
                done(false)
            }
        },
        scheduleDelay = { delayMs, block ->
            val r = Runnable { if (!closed) scope.launch { block() } }
            main.postDelayed(r, delayMs)
            val cancel: () -> Unit = { main.removeCallbacks(r) }
            cancel
        },
    )

    fun post(type: String, value: Any? = null, @Suppress("UNUSED_PARAMETER") id: Long = 0L) {
        if (closed) return
        scope.launch {
            if (closed) return@launch
            when (type) {
                "start" -> {
                    val cfg = value as? JSONObject ?: return@launch
                    engine.start(
                        id = cfg.optString("id"),
                        task = cfg.optString("task"),
                        ink = cfg.optBoolean("ink", true),
                    )
                }
                "frame" -> {
                    val f = value as? JSONObject ?: return@launch
                    engine.onFrame(
                        inputWindow = f.optLong("input_window"),
                        frameId = f.optLong("frame_id"),
                        stamp = f.optLong("input_video_capture_ntp_ms"),
                        width = f.optInt("width"),
                        height = f.optInt("height"),
                    )
                }
                "message", "event" -> {
                    val raw = value as? String ?: return@launch
                    engine.onDataChannelMessage(raw)
                }
                "interrupt" -> engine.interrupt(clearCursor = true)
            }
        }
    }

    override fun close() {
        closed = true
        scope.launch {
            engine.close()
            worker.close()
        }
    }
}
