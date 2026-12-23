// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.app.Application
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

// A model-import dialog can temporarily cover an unmounted permissions panel.
// A settings panel, when present, is opaque even underneath that dialog.
internal fun mobileWebCovered(nativePanel: Boolean, nativeDialog: Boolean, permissions: Boolean) =
    nativePanel || (permissions && !nativeDialog)

internal class MobileWebStartup(background: Executor) {
    private val requested = AtomicBoolean()
    // AndroidX resolves the installed provider on the executor. Older providers
    // can throw there before any callback runs. Isolate both stages of startup.
    private val executor = Executor { task -> background.execute { webCall { task.run() } } }

    fun request(start: (Executor) -> Unit) {
        if (!requested.compareAndSet(false, true)) return
        webCall { executor.execute { start(executor) } }
    }
}

private val processStartup = MobileWebStartup(Dispatchers.IO.asExecutor())

/** Only the real page creates a WebView, as soon as the local host is ready. */
internal fun prepareMobileWebView(app: Application) {
    processStartup.request { executor ->
        WebViewCompat.startUpWebView(
            app,
            WebViewStartUpConfig.Builder(executor).build(),
            object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                // Neither outcome gates the page. MobileRenderer handles actual creation failures.
                override fun onResult(result: WebViewStartUpResult) = Unit
                override fun onError(error: WebViewStartupException) = Unit
            },
        )
    }
}
