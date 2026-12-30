// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Choose one transport before dispatch. A failed verification cannot authorize another start. */
internal object VirtualLaunchIsolation {
    const val HOME = ai.sol.next.skydive.SolSkydiveHomeActivity.COMPONENT_NAME
    const val HOME_PACKAGE = "ai.sol.next"

    /** Only the dedicated explicit-component path may request this exception.
     * A plain package, implicit intent or generic same-package activity cannot. */
    data class Home(val display: Int, val user: Int, val component: String?, val mainTask: Int) {
        fun permits(target: String?, foreground: String?) = display > 0 && user >= 0 &&
            mainTask > 0 && !foreground.isNullOrBlank() && target == HOME_PACKAGE && component == HOME

        fun matches(actualDisplay: Int, actualUser: Int, actualComponent: String?, actualTask: Int) =
            display > 0 && display == actualDisplay && user >= 0 && user == actualUser &&
                component == HOME && actualComponent == HOME && actualTask > 0 && actualTask != mainTask
    }

    fun allows(target: String?, foreground: String?, isolated: Boolean): Boolean {
        if (target.isNullOrBlank() || foreground.isNullOrBlank()) return !isolated
        return !target.equals(foreground, ignoreCase = true)
    }

    inline fun launch(
        target: String?, foreground: String?, isolated: Boolean, owned: () -> Boolean,
        binderAvailable: Boolean, binder: () -> Boolean, command: () -> Boolean, verify: () -> Boolean,
        home: Home? = null,
    ): Boolean {
        val permitted = home?.permits(target, foreground) ?: allows(target, foreground, isolated)
        if (!permitted || !owned()) return false
        val submitted = if (binderAvailable) binder() else command()
        return submitted && owned() && verify() && owned()
    }

    fun matchesTop(
        display: Int, user: Int, target: String,
        actualDisplay: Int, actualUser: Int, actualPackage: String?,
    ): Boolean = display > 0 && display == actualDisplay && user >= 0 && user == actualUser &&
        target.isNotBlank() && target == actualPackage
}
