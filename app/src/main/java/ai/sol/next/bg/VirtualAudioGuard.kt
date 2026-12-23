// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** PLAY_AUDIO is package-wide. Only confirmed playback and focus modes can be leased. */
internal class VirtualAudioGuard(private val ops: Operations) {
    data class Target(val pkg: String, val uid: Int)
    data class Candidate(val target: Target, val game: Boolean)
    enum class State(val notice: String = "") {
        IDLE, READY, QUIET, AUDIBLE, PROTECTED("protected"), SHARED("shared"), FAILED("failed")
    }
    enum class Action { SYNC, MUTE, PLAY }
    enum class Op { PLAY_AUDIO, TAKE_AUDIO_FOCUS }
    data class Lease(val target: Target, val focusMode: String?) {
        val record get() = "${target.uid}:${target.pkg}:" + when (focusMode) {
            "allow" -> "1"
            "foreground" -> "2"
            else -> "0"
        }
        companion object {
            fun parse(raw: String): Lease? {
                val parts = raw.split(':')
                if (parts.size != 3 || !packageName.matches(parts[1]) || parts[2] !in setOf("0", "1", "2")) return null
                val uid = parts[0].toIntOrNull()?.takeIf { it >= 10_000 } ?: return null
                return Lease(Target(parts[1], uid), when (parts[2]) {
                    "1" -> "allow"
                    "2" -> "foreground"
                    else -> null
                })
            }
        }
    }
    data class Reply(val state: State, val lease: Lease? = null)

    interface Operations {
        fun read(target: Target, op: Op): String?
        fun write(target: Target, op: Op, mode: String): Boolean
        /** Revalidate the live display and phone immediately before and after applying. */
        fun safe(display: Int, target: Target): Boolean
    }

    private val held = mutableMapOf<Int, Lease>()
    private val refreshed = mutableMapOf<Int, Long>()
    private val overrides = mutableMapOf<Int, Pair<Target, Action>>()
    private val pending = mutableSetOf<Lease>()
    private val released = mutableSetOf<Lease>()
    private val retryAfter = mutableMapOf<Int, Pair<Target, Long>>()
    private val verifiedAt = mutableMapOf<Lease, Long>()

    @Synchronized
    fun drainReleased(): List<Lease> = released.toList().also { released.clear() }

    @Synchronized
    fun sync(
        display: Int, candidate: Candidate?, action: Action, now: Long,
        commit: Lease? = null,
    ): Reply {
        if (display <= 0) return Reply(State.PROTECTED)
        val target = candidate?.target
        if (retryAfter[display]?.first != target || action != Action.SYNC) retryAfter.remove(display)
        if (target != null && overrides[display]?.first != target) overrides.remove(display)
        if (held[display]?.target != target && !release(display)) return Reply(State.FAILED)
        if (target == null) return Reply(State.PROTECTED)
        if (action != Action.SYNC) overrides[display] = target to action
        val choice = overrides[display]?.second
        if (choice == Action.PLAY || candidate.game && choice != Action.MUTE) {
            if (!release(display)) return Reply(State.FAILED)
            if (held.values.any { it.target == target }) return Reply(State.SHARED)
            return Reply(if (choice == Action.PLAY) State.AUDIBLE else State.PROTECTED)
        }
        val live = held.values.firstOrNull { it.target == target }
        if (live != null) {
            // Never overwrite a user's later change. Only the exact modes we set are restorable.
            if (now - (verifiedAt[live] ?: 0L) >= 15_000L) {
                if (ops.read(target, Op.PLAY_AUDIO) != "ignore" ||
                    live.focusMode != null && ops.read(target, Op.TAKE_AUDIO_FOCUS) != "ignore") {
                    held.filterValues { it == live }.keys.toList().forEach { id ->
                        overrides[id] = target to Action.PLAY
                        release(id)
                    }
                    return Reply(State.FAILED)
                }
                verifiedAt[live] = now
            }
            held[display] = live
            refreshed[display] = now
            return Reply(State.QUIET, live)
        }
        if (overrides.any { (id, pref) -> id != display && pref == (target to Action.PLAY) }) {
            return Reply(State.SHARED)
        }
        if (pending.any { it.target == target }) return Reply(State.FAILED)
        // Only lease allow -> ignore. A restrictive, unknown, default or UID-wide policy is left intact.
        if ((retryAfter[display]?.second ?: 0L) > now) return Reply(State.PROTECTED)
        if (ops.read(target, Op.PLAY_AUDIO) != "allow") {
            retryAfter[display] = target to now + 30_000L
            return Reply(State.PROTECTED)
        }
        val focusMode = ops.read(target, Op.TAKE_AUDIO_FOCUS)?.takeIf { it == "allow" || it == "foreground" }
        val lease = Lease(target, focusMode)
        if (commit == null) return Reply(State.READY, lease)
        if (commit != lease || !ops.safe(display, target)) return Reply(State.PROTECTED)
        released.remove(lease)
        held[display] = lease
        val applied = (lease.focusMode == null || setVerified(target, Op.TAKE_AUDIO_FOCUS, "ignore")) &&
            ops.safe(display, target) && setVerified(target, Op.PLAY_AUDIO, "ignore") && ops.safe(display, target)
        if (!applied) {
            retryAfter[display] = target to now + 30_000L
            release(display)
            return Reply(State.FAILED)
        }
        verifiedAt[lease] = now
        refreshed[display] = now
        return Reply(State.QUIET, lease)
    }

    @Synchronized
    fun forget(display: Int): Boolean {
        retryAfter.remove(display)
        overrides.remove(display)
        return release(display)
    }

    @Synchronized
    fun transfer(from: Int, to: Int) {
        if (from == to || from <= 0 || to <= 0) return
        forget(to)
        held.remove(from)?.let { held[to] = it }
        refreshed.remove(from)?.let { refreshed[to] = it }
        overrides.remove(from)?.let { overrides[to] = it }
    }

    @Synchronized
    fun clear() {
        held.keys.toList().forEach(::forget)
        overrides.clear()
        retryAfter.clear()
        retryPending()
    }

    @Synchronized
    fun expire(now: Long) {
        refreshed.filterValues { now - it >= 12_000L }.keys.toList().forEach(::forget)
    }

    @Synchronized
    fun needsWatch() = held.isNotEmpty() || pending.isNotEmpty()

    @Synchronized
    fun retryPending() = pending.toList().forEach { recover(it) }

    @Synchronized
    fun recover(lease: Lease): Boolean {
        if (held.values.any { it.target == lease.target }) return false
        if (lease in released) return true
        val play = restore(lease.target, Op.PLAY_AUDIO)
        val focus = lease.focusMode == null || restore(lease.target, Op.TAKE_AUDIO_FOCUS, lease.focusMode)
        if (play && focus) {
            pending.remove(lease)
            released.add(lease)
            return true
        }
        pending.add(lease)
        return false
    }

    private fun release(display: Int): Boolean {
        refreshed.remove(display)
        val lease = held.remove(display) ?: return true
        if (lease in held.values) return true
        verifiedAt.remove(lease)
        return recover(lease)
    }

    private fun restore(target: Target, op: Op, original: String = "allow"): Boolean = when (ops.read(target, op)) {
        "ignore" -> setVerified(target, op, original)
        null -> false
        else -> true // changed outside the lease or package removed/reinstalled
    }

    private fun setVerified(target: Target, op: Op, mode: String): Boolean =
        ops.write(target, op, mode) && ops.read(target, op) == mode

    companion object {
        const val PREFIX = "__sol_audio_v2__:"
        private val packageName = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")
        private val mode = Regex("^(?:PLAY_AUDIO|TAKE_AUDIO_FOCUS): (allow|ignore|deny|default|foreground|errored)(?:[; ].*)?$")
        fun parseMode(text: String, op: Op): String? {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.any { it.startsWith("Uid mode:", ignoreCase = true) }) return null
            if (lines == listOf("No operations.", "Default mode: allow")) return "allow"
            if (lines == listOf("No operations.", "Default mode: foreground")) return "foreground"
            val raw = lines.singleOrNull { it.startsWith("${op.name}: ") } ?: return null
            return mode.matchEntire(raw)?.groupValues?.get(1)
        }
        fun eligible(
            target: Target, selfUid: Int, visiblePackages: Set<String>?, uidPackages: List<String>?,
            normalAudio: Boolean, protectedApp: Boolean,
        ): Boolean = packageName.matches(target.pkg) && target.uid != selfUid &&
            target.uid / 100_000 == selfUid / 100_000 && target.uid % 100_000 in 10_000..19_999 &&
            normalAudio && !protectedApp && !visiblePackages.isNullOrEmpty() && target.pkg !in visiblePackages &&
            uidPackages?.singleOrNull() == target.pkg
    }
}
