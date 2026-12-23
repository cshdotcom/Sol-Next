// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.calls

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * One read at a time, plus a fresh read for changes arriving while a read runs.
 * Only idempotent status queries use this. Audio probes and user actions stay independent.
 */
internal class MobileStatusRefresh(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val read: suspend () -> Unit,
) {
    private var running = false
    private var pending = false

    fun request() {
        val start = synchronized(this) {
            if (running) {
                pending = true
                false
            } else {
                running = true
                true
            }
        }
        if (start) launchRead()
    }

    private fun launchRead() {
        scope.launch(dispatcher) {
            synchronized(this@MobileStatusRefresh) { pending = false }
            read()
        }.invokeOnCompletion {
            val again = synchronized(this) {
                running = pending
                pending = false
                running
            }
            if (again) launchRead()
        }
    }
}
