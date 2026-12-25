/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.os

/** Compare the planned network transfer, not the size of a reconstructed APK. */
data class MeteredOtaPlan(
    val releaseSha: String,
    val bytes: Long,
    val patch: Boolean,
) {
    companion object {
        const val CONFIRM_BYTES = 50L * 1024 * 1024
    }

    fun requiresChoice(
        unmetered: Boolean,
        alwaysAllow: Boolean,
        once: MeteredOtaPlan?,
        waitForUnmeteredSha: String?,
    ): Boolean {
        if (unmetered) return false
        if (once != null && once.releaseSha == releaseSha && once.patch == patch && once.bytes >= bytes) return false
        if (releaseSha == waitForUnmeteredSha) return true
        return !alwaysAllow && bytes >= CONFIRM_BYTES
    }
}
