// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/** Scoped to one account's live composition. No draft text in preferences, logs or saved state. */
internal class MobileDraft {
    var path = "/"
        private set
    var text = ""
        private set
    var revision = 0L
        private set
    var truncated = false
        private set

    fun update(
        route: String,
        value: String,
        rev: Long = 0L,
        isTruncated: Boolean = false,
    ): Boolean {
        if (route != "/" && !thread.matches(route)) return false
        if (value.length > MAX_CHARS) return false
        if (rev > 0L && revision > 0L && rev < revision && route == path) return false
        path = route
        truncated = isTruncated
        text = if (isTruncated) "" else value.takeUnless { it.isBlank() }.orEmpty()
        revision = if (rev > 0L) rev else revision + 1L
        return true
    }

    companion object {
        const val MAX_CHARS = 24_000
        // JSON can escape each UTF-16 code unit as six ASCII characters.
        const val MAX_FRAME = MAX_CHARS * 6 + 512
        private val thread = Regex("/thread/[A-Za-z0-9_-]{1,160}")
    }
}
