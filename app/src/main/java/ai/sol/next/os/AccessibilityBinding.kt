// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Android serializes lifecycle callbacks on Main. A reconnect can reuse the same Service. */
internal class AccessibilityBinding<T : Any> {
    class Session<T : Any>(val service: T)
    private val active = MutableStateFlow<Session<T>?>(null)
    private val ready = MutableStateFlow(false)
    val connected = ready.asStateFlow()
    val service: T? get() = active.value?.service

    fun bind(owner: T) {
        active.value = Session(owner)
        ready.value = true
    }

    fun unbind(owner: T): Boolean {
        if (service !== owner) return false
        active.value = null
        ready.value = false
        return true
    }

    fun ticket(owner: T) = active.value?.takeIf { it.service === owner }
    fun current(ticket: Session<T>) = active.value === ticket

    suspend fun await(timeoutMs: Long): T? {
        service?.let { return it }
        return withTimeoutOrNull(timeoutMs) {
            active.first { it != null }
            // A late unbind may already have invalidated the wake-up.
            service
        }
    }
}

/** Negative display ids are unknown. Keep the pre-33 fallback lazy, especially for IME input. */
internal inline fun onPhoneDisplay(reported: Int, virtualOnly: () -> Boolean): Boolean =
    if (reported >= 0) reported == 0 else !virtualOnly()
