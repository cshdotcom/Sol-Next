// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.os.MobileStartupRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A warm Activity reuses the process read. A paused Activity must never resume an installer. */
internal class MobileActivityStartup(val stores: MobileStartupRead) {
    private var resumedWork: Job? = null

    fun preload(scope: CoroutineScope) {
        if (!stores.ready) scope.launch(Dispatchers.IO) { load() }
    }

    private suspend fun load(): Boolean = try {
        stores.awaitReady()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // mobileReadReady owns the retry UI. A failed read is never cached by MobileStartupRead.
        false
    }

    fun resume(scope: CoroutineScope, ready: () -> Unit) {
        pause()
        if (stores.ready) ready()
        else resumedWork = scope.launch {
            if (load()) ready()
        }
    }

    fun pause() {
        resumedWork?.cancel()
        resumedWork = null
    }
}

/** The viewport and its collapsing header must use the same IME edge. */
internal fun useLoginImeTarget(mobile: Boolean, sdk: Int) = mobile && sdk >= 30

internal fun loginGutterDp(widthDp: Float) = if (widthDp < 365f) 18 else 26

internal fun showLoginDialCode(identifier: String): Boolean =
    !identifier.trimStart().startsWith('+') && identifier.none { it == '@' || it.isLetter() }
