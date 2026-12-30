// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.util.concurrent.CancellationException

internal enum class RendererFault { PROVIDER, PROCESS, OPERATION }

/** Limit recovery per host. A broken conversation must not lock the app
 * in a renderer restart loop. No host or model requests are replayed. */
internal class MobileRendererRecovery {
    enum class Next { RESUME, HOME, PAUSE }
    private var firstAt: Long? = null
    private var count = 0

    fun next(reason: RendererFault, elapsedMs: Long, foreground: Boolean): Next {
        if (reason != RendererFault.PROCESS || !foreground) return Next.PAUSE
        val start = firstAt
        if (start == null || elapsedMs - start >= 90_000) {
            firstAt = elapsedMs
            count = 0
        }
        return when (++count) {
            1 -> Next.RESUME
            2 -> Next.HOME
            else -> Next.PAUSE
        }
    }
}

/** Catch recoverable provider faults only. Never swallow cancellation or VM failures. */
internal inline fun webCall(block: () -> Unit): Boolean {
    return try {
        block()
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        false
    } catch (_: LinkageError) {
        false
    }
}

/**
 * UI-thread owner of one renderer incarnation. A dead provider must never see another
 * WebView call except destruction. It cannot be revived by a late callback or recomposition.
 */
internal class MobileRenderer<T : Any>(
    private val disconnect: (T) -> Unit,
    private val destroy: (T, healthy: Boolean) -> Unit,
    private val failed: (RendererFault) -> Unit,
) {
    private var current: T? = null
    private var closed = false

    fun owns(candidate: T): Boolean = !closed && candidate === current

    fun mount(create: () -> T, configure: (T) -> Unit) {
        if (closed || current != null) return
        if (!webCall {
                val view = create()
                current = view
                configure(view)
            }) finish(RendererFault.PROVIDER)
    }

    fun use(candidate: T, operation: (T) -> Unit): Boolean {
        if (!owns(candidate)) return false
        if (!webCall { operation(candidate) }) finish(RendererFault.OPERATION)
        return owns(candidate)
    }

    fun update(operation: (T) -> Unit) {
        current?.let { use(it, operation) }
    }

    fun gone(candidate: T) {
        if (owns(candidate)) finish(RendererFault.PROCESS)
    }

    fun release() = finish(null)

    private fun finish(reason: RendererFault?) {
        if (closed) return
        closed = true
        val view = current
        current = null
        if (view != null) {
            try {
                disconnect(view)
            } finally {
                destroy(view, reason == null)
            }
        }
        if (reason != null) failed(reason)
    }
}

/** Layout, stop and history events must not restart a crashed tab. */
internal fun mayOpenRenderer(failed: Int?, serial: Int, action: String): Boolean =
    failed == null || (failed != serial && (action == "navigate" || action == "reload"))
