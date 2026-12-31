// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.SolEmbeddedAgentRuntime.ResponsesSession.RouteKey
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One live CLI session. A failed POST is never the payload of a speculative trial. */
internal class RelayChatPreference(private val clock: () -> Long) {
    private enum class Mode { NEXT, TRYING, VERIFIED }
    private class Entry(val key: RouteKey, val mode: Mode, val since: Long, val failedTurn: String? = null)
    @Volatile private var entry: Entry? = null

    private fun expired(value: Entry) = clock() - value.since >= when (value.mode) {
        Mode.VERIFIED -> TimeUnit.MINUTES.toNanos(5)
        Mode.NEXT -> TimeUnit.SECONDS.toNanos(60)
        Mode.TRYING -> TimeUnit.MINUTES.toNanos(2)
    }

    @Synchronized
    fun forget(key: RouteKey, verifiedOnly: Boolean = false) {
        if (entry?.key == key && (!verifiedOnly || entry?.mode == Mode.VERIFIED)) entry = null
    }

    @Synchronized
    fun suggestNext(key: RouteKey, turnId: String?) {
        if (turnId.isNullOrBlank()) return
        val old = entry
        if (old != null && key == old.key && !expired(old)) return
        entry = Entry(key, Mode.NEXT, clock(), turnId)
    }

    /** Only the matching writer may confirm this trial. Errors never extend a preference. */
    @Synchronized
    fun begin(key: RouteKey): (Boolean) -> Unit {
        val trial = Entry(key, Mode.TRYING, clock())
        entry = trial
        return { completed ->
            synchronized(this) {
                if (entry === trial) entry = if (completed) Entry(key, Mode.VERIFIED, clock()) else null
            }
        }
    }

    fun preferChat(
        key: RouteKey, turnId: String?, request: JsonObject, register: ((Boolean) -> Unit) -> Unit,
    ): Boolean {
        val value = entry ?: return false
        if (value.key != key || expired(value)) return false
        if (value.mode == Mode.VERIFIED) {
            register { ok -> if (!ok) synchronized(this) { if (entry === value) entry = null } }
            return true
        }
        if (value.mode != Mode.NEXT || turnId.isNullOrBlank() || turnId == value.failedTurn ||
            !freshUserInput(request)) return false
        val finish = synchronized(this) {
            if (entry !== value) return false
            begin(key)
        }
        register(finish)
        return true
    }

    private fun freshUserInput(request: JsonObject): Boolean {
        val input = request["input"]
        if (input is JsonPrimitive) return input.isString && input.content.isNotBlank()
        val last = (input as? JsonArray)?.lastOrNull() as? JsonObject ?: return false
        return last["role"] == JsonPrimitive("user") &&
            ("type" !in last || last["type"] == JsonPrimitive("message"))
    }
}
