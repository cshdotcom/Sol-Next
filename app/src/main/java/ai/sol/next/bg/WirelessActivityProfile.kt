// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The developer option "Don't keep activities" discards the workspace on an
 * app switch. Touch this diagnostic bit only on initial setup. A later change
 * belongs to the user. Never change runtime permissions, animations, USB, the
 * debugging lifetime, or background limits for unrelated apps.
 */
internal class WirelessActivityProfile(
    initial: Mode,
    private val store: (Mode) -> Boolean,
) {
    enum class Mode { AUTO, READY, SAVED, APPLIED, USER, OFF, RESTORE }
    private val current = MutableStateFlow(initial)
    val mode = current.asStateFlow()
    private val failed = MutableStateFlow(false)
    val failure = failed.asStateFlow()

    private fun record(value: Mode): Boolean {
        if (current.value == value) return true
        if (!store(value)) { failed.value = true; return false }
        current.value = value
        return true
    }

    // Serialized on IO. The saved state is a write-ahead record: only 1 -> 0
    // is eligible, so the previous value is known even across process death.
    @Synchronized
    fun reconcile(
        enable: Boolean? = null,
        freshPairing: Boolean = false,
        run: ((String) -> Pair<Int, String>?)? = null,
    ) {
        failed.value = false
        val old = current.value
        if (enable == false) {
            if (!record(if (old in setOf(Mode.SAVED, Mode.APPLIED, Mode.RESTORE)) Mode.RESTORE else Mode.OFF)) return
        } else if (enable == true && old !in setOf(Mode.APPLIED, Mode.SAVED, Mode.RESTORE)) {
            if (!record(Mode.AUTO)) return
        }
        if (run == null || current.value == Mode.OFF) return
        fun read(): String? = run("settings get global always_finish_activities")
            ?.takeIf { it.first == 0 }?.second?.trim()?.takeIf { it == "null" || it == "0" || it == "1" }
        val before = read()
        if (before == null) { failed.value = true; return }
        val restore = current.value == Mode.RESTORE
        if (restore) {
            if (before != "0") { record(Mode.OFF); return }
        } else if (before != "1") {
            record(if (before == "0" && current.value in setOf(Mode.SAVED, Mode.APPLIED)) Mode.APPLIED else Mode.READY)
            return
        } else {
            if (enable != true && !(freshPairing && current.value == Mode.AUTO)) {
                record(Mode.USER)
                return
            }
            if (!record(Mode.SAVED)) return
        }
        val target = if (restore) "1" else "0"
        // Recheck immediately before writing. A lost binder leaves the journal
        // intact; the next connection verifies it rather than repeating a grant.
        if (read() != before) { failed.value = true; return }
        val exit = run("settings put global always_finish_activities $target")?.first
        val actual = read()
        if (actual != target || exit != 0) {
            if (!restore && actual == "1") record(Mode.USER)
            failed.value = true
            return
        }
        record(if (restore) Mode.OFF else Mode.APPLIED)
    }
}
