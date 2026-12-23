// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/**
 * The pool can run without the main virtual display. A combined screen list needs
 * its initial null immediately in that case. An already active display must never
 * be replaced with a temporary null when the Activity is recreated.
 *
 * Wait only on first attachment. Existing observers need all later transitions,
 * including deactivation, to turn off capture and drop the previous source.
 */
internal suspend fun awaitMobilePreviewActivation(
    active: StateFlow<Boolean>,
    onIdle: suspend () -> Unit = {},
) {
    if (active.value) return
    onIdle()
    active.first { it }
}

internal fun mobileMainDisplayIds(
    active: StateFlow<Boolean>,
    observe: suspend () -> Flow<Int?>,
): Flow<Int?> = flow<Int?> {
    awaitMobilePreviewActivation(active) { emit(null) }
    emitAll(observe())
}.distinctUntilChanged()
