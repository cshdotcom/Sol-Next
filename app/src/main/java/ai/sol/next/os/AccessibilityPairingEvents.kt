// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One IO reader. Keep only the latest wakeup, never a window, an event or its text. */
internal class AccessibilityPairingEvents(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend () -> Unit = { delay(300L) },
) {
    private class Read(val owner: CoroutineScope, val action: () -> Unit)
    private var pending: Read? = null
    private var worker: Job? = null

    fun submit(scope: CoroutineScope, read: () -> Unit) {
        synchronized(this) {
            if (!scope.isActive) return
            pending = Read(scope, read)
            if (worker != null) return
            nextWorker()
        }?.start()
    }

    /** Called under the lock. Start outside it so even an immediate dispatcher cannot block submit. */
    private fun nextWorker(): Job? {
        val owner = pending?.owner ?: return null
        if (!owner.isActive) {
            pending = null
            return null
        }
        val job = owner.launch(dispatcher, start = CoroutineStart.LAZY) {
            while (isActive) {
                val read = synchronized(this@AccessibilityPairingEvents) {
                    pending?.takeIf { it.owner === owner }?.also { pending = null }
                } ?: break
                ensureActive()
                try {
                    read.action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The window may disappear during a Binder read. Keep the trailing wakeup.
                }
                pause()
            }
        }
        worker = job
        // Also runs if the parent was cancelled before launch, or a wakeup raced the last poll.
        job.invokeOnCompletion {
            synchronized(this) {
                worker = null
                nextWorker()
            }?.start()
        }
        return job
    }

    fun clear() {
        val active = synchronized(this) {
            pending = null
            worker
        }
        active?.cancel()
    }
}

/** Bind every accepted node to one visible, trusted Settings window on the phone. */
internal data class PairingWindow(val id: Int, val pkg: String) {
    fun accepts(windowId: Int, packageName: CharSequence?, visible: Boolean, password: Boolean): Boolean =
        visible && !password && id == windowId && pkg == packageName?.toString()

    companion object {
        fun trusted(
            displayId: Int, focusedApplication: Boolean, windowId: Int, rootWindowId: Int,
            rootPackage: String?, systemSettings: Set<String>,
        ): PairingWindow? {
            if (displayId != 0 || !focusedApplication || windowId < 0 || windowId != rootWindowId) return null
            if (rootPackage.isNullOrBlank() || rootPackage !in systemSettings) return null
            return PairingWindow(windowId, rootPackage)
        }
    }
}
