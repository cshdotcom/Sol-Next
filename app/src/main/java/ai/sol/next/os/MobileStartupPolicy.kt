// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** Main-thread lifecycle for speculative work only. Manual requests never join this job. */
internal class MobileStartupPolicy {
    private var warmed = false
    private var refreshPending = false
    private var waiter: Job? = null
    private var interaction = 0

    /** The first idle callback can fall between two events of the same gesture.
     * No allocation or rescheduling on the input path. */
    fun onInput() {
        if (!warmed) interaction++
    }

    fun onStart() { refreshPending = true }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun onResume(
        scope: CoroutineScope,
        awaitIdleAfterDraw: suspend () -> Unit,
        warmup: () -> Unit,
        refreshCalls: () -> Unit,
        workspaceReady: suspend () -> Flow<Boolean> = { flowOf(true) },
    ) {
        if (waiter?.isActive == true || (warmed && !refreshPending)) return
        waiter = scope.launch {
            awaitIdleAfterDraw()
            ensureActive()
            if (refreshPending) {
                refreshCalls()
                refreshPending = false
            }
            if (!warmed) {
                // Do not unpack the desktop, launch CLI probes or scan installed apps
                // on the sign-in screen. Signing out cancels a pending quiet interval.
                // Explicit opens use their own readiness paths, independent of this job.
                workspaceReady().distinctUntilChanged().transformLatest { ready ->
                    if (ready) {
                        do {
                            val observed = interaction
                            delay(300L)
                        } while (observed != interaction)
                        emit(Unit)
                    }
                }.first()
                ensureActive()
                warmup()
                warmed = true
            }
        }
    }

    fun onPause() {
        waiter?.cancel()
        waiter = null
    }
}
