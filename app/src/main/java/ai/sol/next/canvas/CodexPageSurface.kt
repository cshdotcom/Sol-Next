// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bridge.SolExternalApiBridge
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.io.ByteArrayInputStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private val publicSuffix = Regex("[a-z]{2,63}|xn--[a-z0-9-]+")

// Deliberately accept domain names only. Never turn arbitrary input into a search query.
internal fun externalPage(raw: String?, typed: Boolean = false): HttpUrl? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.any { it.isISOControl() || it == '\\' }) return null
    val target = when {
        value.startsWith("https://", ignoreCase = true) -> value
        typed && ':' !in value.substringBefore('/') -> "https://$value"
        else -> return null
    }
    val url = target.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val host = url.host.trimEnd('.')
    val suffix = host.substringAfterLast('.')
    if ('.' !in host || !publicSuffix.matches(suffix) ||
        suffix in setOf("localhost", "local", "internal", "lan", "home", "arpa", "onion")) return null
    return url
}

internal data class CodexPageCommand(val id: String, val action: String, val url: String, val serial: Int)

private const val BLOCKED = "仅支持公开的 HTTPS 网站"

/** Compose owns the container. The platform may invalidate its child between two frames. */
@Composable
internal fun MobileRendererHost(
    renderer: MobileRenderer<WebView>,
    configure: WebView.() -> Unit,
    refresh: (WebView) -> Unit,
) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            FrameLayout(ctx).also { holder ->
                renderer.mount({
                    object : WebView(ctx) {
                        // Handle the few desktop shortcuts before a software IME can
                        // turn Ctrl+P into a composer edit. Leave all other keys alone.
                        override fun dispatchKeyEventPreIme(event: android.view.KeyEvent): Boolean {
                            val shortcut = (ctx as? SolCanvasActivity)?.desktopKeyHandler
                            return shortcut?.invoke(event) == true || super.dispatchKeyEventPreIme(event)
                        }
                    }
                }) { view ->
                    view.configure()
                    if (renderer.owns(view)) holder.addView(view)
                }
            }
        },
        update = { renderer.update(refresh) },
        onRelease = { renderer.release() },
    )
}

internal fun destroyMobileWebView(view: WebView, healthy: Boolean) {
    if (healthy) webCall { view.stopLoading() }
    webCall { (view.parent as? ViewGroup)?.removeView(view) }
    webCall { view.destroy() }
}

private class MobilePageClient(
    private val id: String,
    private val onState: (JSONObject) -> Unit,
    private val files: MobileWebFiles? = null,
    private val current: (WebView) -> Boolean = { true },
    private val onCrash: (WebView) -> Unit,
) : WebViewClient() {
    var serial: Int? = null
    private var page: HttpUrl? = null
    private var committed: HttpUrl? = null
    private var title = ""
    private var loading = false
    private var progress = 0
    private var error: String? = null
    private var returnToPage = false
    private var redirects = 0
    private var back = false
    private var forward = false
    private var lastEvent = ""
    var pageRevision = 0L
        private set

    fun canCapture(view: WebView): Boolean =
        current(view) && !loading && error == null && progress == 100 && committed != null &&
            page == committed && view.isShown && page == externalPage(view.url)

    fun emit() {
        val state = JSONObject().put("type", "browser-state").put("id", id)
            .put("url", page?.toString().orEmpty()).put("title", title)
            .put("loading", loading).put("progress", progress).put("back", back || returnToPage).put("forward", forward)
        state.put("committed", !loading && error == null && page != null && page == committed && progress == 100)
        if (returnToPage) state.put("returnToPage", true)
        error?.let { state.put("error", it) }
        val next = state.toString()
        if (lastEvent != next) {
            lastEvent = next
            onState(state)
        }
    }

    fun dispatch(view: WebView, command: CodexPageCommand) {
        if (!current(view) || serial == command.serial) return
        serial = command.serial
        redirects = 0
        when (command.action) {
            "navigate", "reload" -> {
                val raw = if (command.action == "reload") page?.toString() ?: command.url else command.url
                if (raw.isBlank()) {
                    emit()
                    return
                }
                val next = externalPage(raw, typed = true) ?: return blockNavigation()
                error = null
                returnToPage = false
                loading = true
                progress = 0
                if (next != page) title = ""
                page = next
                if (command.action == "reload" && view.url == next.toString()) view.reload()
                else view.loadUrl(next.toString())
            }
            "back" -> if (returnToPage) {
                // A refused link never reached WebView history. Reveal the original
                // document without reloading it or losing any text the user entered.
                returnToPage = false
                error = null
            } else if (view.canGoBack()) view.goBack()
            "forward" -> if (view.canGoForward()) view.goForward()
            "stop" -> {
                view.stopLoading()
                loading = false
            }
        }
        emit()
    }

    private fun blockNavigation() {
        returnToPage = returnToPage || (page != null && !loading && error == null)
        fail(BLOCKED)
    }

    private fun fail(message: String) {
        error = message
        loading = false
        emit()
    }

    private fun sync(view: WebView) {
        back = view.canGoBack()
        forward = view.canGoForward()
        externalPage(view.url)?.let { page = it }
        emit()
    }

    fun download(view: WebView, url: String, disposition: String?, type: String?) {
        // An attachment does not replace the page that initiated it.
        loading = false
        committed?.let { page = it }
        emit()
        files?.download(view, committed, url, disposition, type)
    }

    val chrome = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, value: String?) {
            if (!current(view)) return
            title = value.orEmpty().lineSequence().first().trim().take(160)
            emit()
        }
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (!current(view)) return
            progress = newProgress
            emit()
        }
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        override fun onShowFileChooser(
            view: WebView, result: ValueCallback<Array<Uri>>, options: FileChooserParams,
        ): Boolean = current(view) && files?.choose(view, result, options) == true
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (!current(view)) return true
        if (request.isForMainFrame && request.hasGesture() && request.url.scheme in listOf("blob", "data")) {
            files?.download(view, committed, request.url.toString(), null, null)
            return true
        }
        val next = externalPage(request.url.toString())
        if (next == null) {
            if (request.isForMainFrame) blockNavigation()
            return true
        }
        if (request.hasGesture()) redirects = 0
        // WebView normally skips shouldInterceptRequest on redirect targets. Re-enter the
        // checked navigation path on cross-host GET redirects, with a bounded redirect chain.
        if (request.isForMainFrame && request.isRedirect && request.method == "GET" && next.host != page?.host) {
            if (++redirects > 12) fail("网页重定向次数过多") else view.loadUrl(next.toString())
            return true
        }
        return false
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        // DNS checks run on WebView's request worker. Only the host is needed for address validation.
        val next = externalPage(request.url.toString())
        if (next != null && SolExternalApiBridge.isSafeOutboundUrl("https://${next.host}/")) return null
        return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(byteArrayOf()))
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (!current(view)) return
        pageRevision++
        files?.navigating()
        val previous = page
        page = externalPage(url)
        if (page == null) {
            view.stopLoading()
            fail(BLOCKED)
            return
        }
        error = null
        returnToPage = false
        // WebView does not repeat onReceivedTitle when a reload has the same title.
        if (page != previous) title = ""
        loading = true
        progress = 0
        emit()
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        if (!current(view)) return
        val current = externalPage(url) ?: return
        if (current != externalPage(view.url) || (loading && current != page)) return
        sync(view)
    }

    override fun onPageCommitVisible(view: WebView, url: String) {
        if (!current(view)) return
        val shown = externalPage(url) ?: return
        if (shown == page && shown == externalPage(view.url) && error == null) committed = shown
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (!current(view)) return
        // Chromium can finish a cancelled request after a new navigation starts.
        // A late completion must not stop the new spinner or replace its URL.
        val finished = externalPage(url) ?: return
        if (finished != page || finished != externalPage(view.url)) return
        if (error == null) {
            progress = 100
            committed = finished
            view.title?.lineSequence()?.firstOrNull()?.trim()?.take(160)?.takeIf { it.isNotEmpty() }
                ?.let { title = it }
        }
        loading = false
        sync(view)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (!current(view)) return
        if (request.isForMainFrame && externalPage(request.url.toString()) == page && this.error == null)
            fail("网页加载失败，请检查网址或网络")
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (!current(view)) return
        if (request.isForMainFrame && externalPage(request.url.toString()) == page)
            fail("网页不可用，HTTP ${response.statusCode}")
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        if (!current(view)) return
        if (externalPage(error.url) == page) fail("无法验证网站证书")
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        if (current(view)) onCrash(view)
        return true
    }

    fun rendererFailed(reason: RendererFault) {
        committed = null
        back = false
        forward = false
        returnToPage = false
        fail(if (reason == RendererFault.PROVIDER) "无法启动网页，请检查 Android 系统 WebView 后重新加载"
            else "网页进程已停止，请重新加载")
    }
}

/** One retained instance per tab. No JS bridge, file access or app IPC is exposed to the page. */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
internal fun CodexPageSurface(
    command: CodexPageCommand,
    visible: Boolean,
    onState: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
    automation: MobileTabAutomation,
    capture: String? = null,
    onCapture: (String, String?) -> Unit = { _, _ -> },
) {
    if (command.action == "close") return
    val publish by rememberUpdatedState(onState)
    if (command.action == "navigate" && command.url.isBlank()) {
        LaunchedEffect(command.id, command.serial) { MobilePageClient(command.id, publish) {}.emit() }
        return
    }
    key(command.id) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val lifecycleState by lifecycle.currentStateAsState()
        var browser by remember { mutableStateOf<WebView?>(null) }
        var owner by remember { mutableStateOf<MobileRenderer<WebView>?>(null) }
        var incarnation by remember { mutableIntStateOf(0) }
        var failedSerial by remember { mutableStateOf<Int?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        val latest by rememberUpdatedState(command)
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val tabVisible by rememberUpdatedState(visible)
        val files = remember {
            MobileWebFiles(context, scope) {
                // The system chooser can hide the host document, temporarily removing the
                // tab's layout rectangle. Android delivers its result before onResume.
                failure == null && failedSerial == null &&
                    (tabVisible || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            files.finish(it.resultCode, it.data)
        }
        SideEffect {
            files.launch = { picker.launch(it) }
            // A system file chooser pauses the Activity. Only a real tab change cancels its result.
            if (failure != null || failedSerial != null ||
                (!visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) files.cancelPicker()
        }
        val client = remember {
            MobilePageClient(command.id, {
                failure = it.optString("error").takeIf { reason -> reason.isNotBlank() }
                publish(it)
            }, files, current = { browser === it }) { view -> owner?.gone(view) }
        }
        // AndroidView can set browser during applyChanges, before effects run.
        // Attach exactly the instance read for the key. Otherwise disposal of
        // the initial null key detaches the new view as if a human took over.
        val viewForAutomation = browser
        DisposableEffect(viewForAutomation, automation) {
            val view = viewForAutomation
            if (view != null) automation.attach(view, { client.pageRevision }, { client.canCapture(view) }) {
                tabVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    failure == null && failedSerial == null && browser === view && client.serial == latest.serial
            }
            onDispose { if (view != null) automation.detach(view) }
        }

        // Only the local renderer can request one visible frame. The untrusted
        // page never receives a bridge, selection script or access to the draft.
        LaunchedEffect(capture) {
            val request = capture ?: return@LaunchedEffect
            val view = browser
            val revision = client.pageRevision
            fun eligible() = tabVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                view != null && client.pageRevision == revision && client.canCapture(view)
            val image = if (view != null && eligible()) captureMobilePage(view) else null
            onCapture(request, image?.takeIf { eligible() })
        }
        Box(if (visible) modifier.clipToBounds() else Modifier.requiredSize(0.dp).clipToBounds(),
            contentAlignment = Alignment.Center) {
            if (mayOpenRenderer(failedSerial, command.serial, command.action)) key(incarnation) {
                val renderer = remember {
                    MobileRenderer<WebView>(
                        disconnect = { view ->
                            if (browser === view) {
                                owner = null
                                browser = null
                                webCall { files.cancelPicker() }
                                webCall { files.dispose() }
                            }
                        },
                        destroy = ::destroyMobileWebView,
                        failed = { reason ->
                            failedSerial = latest.serial
                            incarnation++
                            client.rendererFailed(reason)
                        },
                    )
                }
                MobileRendererHost(
                    renderer = renderer,
                    configure = {
                        // Keep CSS viewport units relative to the visible browser pane.
                        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowFileAccess = false
                            allowContentAccess = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            setGeolocationEnabled(false)
                        }
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        webChromeClient = client.chrome
                        webViewClient = client
                        setOnTouchListener { _, event ->
                            if (event.actionMasked == MotionEvent.ACTION_DOWN) automation.takeOver()
                            if (event.actionMasked == MotionEvent.ACTION_UP) files.touched()
                            false
                        }
                        setOnKeyListener { _, key, event ->
                            if (event.action == KeyEvent.ACTION_DOWN) automation.takeOver()
                            if (event.action == KeyEvent.ACTION_UP && (key == KeyEvent.KEYCODE_ENTER ||
                                key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_SPACE)) files.touched()
                            false
                        }
                        setDownloadListener { url, _, disposition, type, _ ->
                            if (browser === this) client.download(this, url, disposition, type)
                        }
                        owner = renderer
                        browser = this
                        failedSerial = null
                    },
                    refresh = { view ->
                        val active = visible && failure == null && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
                        if (active != (view.visibility == View.VISIBLE)) {
                            if (active) view.onResume() else view.onPause()
                        }
                        view.isEnabled = active
                        view.isFocusableInTouchMode = active
                        view.visibility = if (active) View.VISIBLE else View.INVISIBLE
                        view.importantForAccessibility = if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        if (!active && view.hasFocus()) view.clearFocus()
                    },
                )
                LaunchedEffect(browser, command.serial) {
                    browser?.let { view -> renderer.use(view) { client.dispatch(it, command) } }
                }
            }
            if (visible) failure?.let {
                Text(it, Modifier.background(Color(0xFF303030), RoundedCornerShape(12.dp)).padding(14.dp),
                    color = Color.White, fontSize = 14.sp)
            }
        }
    }
}
