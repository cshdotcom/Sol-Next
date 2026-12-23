// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Share a process-scoped store initialization between the IO observer and the UI.
 * Cache only completion. All account and model values still come from live flows.
 */
internal class MobileStartupRead(initialize: () -> Unit) {
    private val read = lazy(initialize)
    val ready: Boolean get() = read.isInitialized()

    suspend fun awaitReady() {
        if (!ready) withContext(Dispatchers.IO) { read.value }
    }
}
