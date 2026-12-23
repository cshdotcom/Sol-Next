// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** One Back attempt. A transition can be brief, so never query again after observing it. */
internal class CliBackTransition(private val probe: () -> Boolean) {
    private var observed = false

    fun changed(): Boolean {
        if (!observed) observed = probe()
        return observed
    }

    suspend fun await(
        event: suspend () -> Unit,
        settle: (suspend () -> Boolean)? = null,
    ): Boolean {
        if (changed()) return true
        event()
        if (changed()) return true
        if (settle == null) return false
        if (settle()) observed = true
        return changed()
    }

    companion object {
        const val PENDING = "虚拟屏已受理返回，画面变化仍待核对，请勿重复返回。"
        const val UNCERTAIN = "虚拟屏返回回执未确认，请核对当前画面，勿重复返回。"

        // A negative Binder response can mean a lost reply after the key was delivered.
        fun stopAfterKey(accepted: Boolean, isolated: Boolean) = accepted || isolated
    }
}
