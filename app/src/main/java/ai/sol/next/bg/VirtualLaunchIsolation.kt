// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Choose one transport before dispatch. A failed verification cannot authorize another start. */
internal object VirtualLaunchIsolation {
    fun allows(target: String?, foreground: String?, isolated: Boolean): Boolean {
        if (target.isNullOrBlank() || foreground.isNullOrBlank()) return !isolated
        return !target.equals(foreground, ignoreCase = true)
    }

    inline fun launch(
        target: String?, foreground: String?, isolated: Boolean, owned: () -> Boolean,
        binderAvailable: Boolean, binder: () -> Boolean, command: () -> Boolean, verify: () -> Boolean,
    ): Boolean {
        if (!allows(target, foreground, isolated) || !owned()) return false
        val submitted = if (binderAvailable) binder() else command()
        return submitted && owned() && verify() && owned()
    }

    fun matchesTop(
        display: Int, user: Int, target: String,
        actualDisplay: Int, actualUser: Int, actualPackage: String?,
    ): Boolean = display > 0 && display == actualDisplay && user >= 0 && user == actualUser &&
        target.isNotBlank() && target == actualPackage
}
