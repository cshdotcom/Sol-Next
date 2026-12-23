// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** One latch per virtual display. A fast handback before await is never lost.
 * The pool revalidates the worker after every suspension and before dispatch. */
internal class VirtualTaskPause(initial: Boolean = false) {
    private val takeover = MutableStateFlow(initial)
    var manual: Boolean
        get() = takeover.value
        set(value) { takeover.value = value }

    suspend fun awaitHandback() {
        if (manual) takeover.first { !it }
    }
}
