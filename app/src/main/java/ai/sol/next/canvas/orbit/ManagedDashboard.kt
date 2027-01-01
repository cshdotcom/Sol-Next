// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.i18n.solTr
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.MotionEvent
import android.view.View
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.delay

internal object DashboardPolicy {
    private const val ORIGIN = "https://api.solnext.app"
    private val launch = Regex("""https://api\.solnext\.app/go/launch#[a-f0-9]{64}""")
    fun validLaunch(url: String) = launch.matches(url)

    // Check spelling, not a normalized host. Never accept userinfo, odd ports, encoded hosts or
    // backslashes that an Android URI parser and Chromium could interpret differently.
    fun allows(url: String): Boolean {
        if (!url.startsWith("$ORIGIN/") || '\\' in url || url.any { it.isISOControl() }) return false
        return runCatching {
            val parsed = URI(url)
            parsed.rawAuthority == "api.solnext.app" && parsed.rawPath.split('/').none { it == ".." || it == "." }
        }.getOrDefault(false)
    }

    fun canReturnTo(url: String?): Boolean =
        url != null && allows(url) && !url.startsWith("$ORIGIN/go/launch")
}

private enum class DashboardIssue { UNAVAILABLE, LOAD, EXPIRED, BLOCKED }

// ProfileStore holds profiles across restarts. Only touch our own random, non-reusable names.
// If Chromium still holds a deleted view, the next process also sweeps orphaned profiles.
private object DashboardProfiles {
    private const val PREFIX = "codexgo_sub2_"
    private val ours = Regex(PREFIX + "[0-9a-f-]{36}")
    private val active = mutableSetOf<String>()

    fun open(view: WebView): String {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) error("Isolated profile unavailable")
        val store = ProfileStore.getInstance()
        store.allProfileNames.filter { ours.matches(it) && it !in active }
            .forEach { runCatching { store.deleteProfile(it) } }
        val id = PREFIX + UUID.randomUUID()
        WebViewCompat.setProfile(view, id)
        active.add(id)
        return id
    }

    fun close(id: String) {
        if (!active.remove(id) || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        runCatching {
            val store = ProfileStore.getInstance()
            val profile = store.getProfile(id) ?: return@runCatching
            if (profile.name != id) return@runCatching
            profile.cookieManager.removeAllCookies(null)
            profile.webStorage.deleteAllData()
            store.deleteProfile(id)
        }
    }
}

// Only the initial static GET can be replayed. The fragment is local to the
// document, and the one-use code is exchanged later by the confirmation flow.
internal class DashboardLaunch(private val initial: String) {
    private var eligible = DashboardPolicy.validLaunch(initial)
    var pending = false
        private set

    private fun same(url: String) = url == initial || url == initial.substringBefore('#')

    fun started(url: String) {
        if (!same(url)) stop()
    }

    fun stop() {
        eligible = false
        pending = false
    }

    fun retry(url: String, method: String, code: Int): Boolean {
        if (!eligible || !same(url) || method != "GET") return false
        when (code) {
            WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_CONNECT,
            WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_IO -> Unit
            else -> return false
        }
        eligible = false
        pending = true
        return true
    }

    fun take(): String? {
        if (!pending) return null
        pending = false
        return initial
    }
}

private class DashboardSession(initial: String) {
    private val launch = DashboardLaunch(initial)
    var issue by mutableStateOf<DashboardIssue?>(null)
    var loading by mutableStateOf(true)
    var pull by mutableFloatStateOf(0f)
    private var browser: WebView? = null
    private var profileId: String? = null
    private var closed = false

    fun close() {
        if (closed) return
        closed = true
        launch.stop()
        browser?.let { view ->
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
        }
        browser = null
        profileId?.let(DashboardProfiles::close)
        profileId = null
    }

    fun fail(reason: DashboardIssue) {
        if (!closed && issue == null) issue = reason
    }

    fun back(exit: () -> Unit) {
        val view = browser
        if (view != null && issue == null && !closed && view.canGoBack()) {
            val history = view.copyBackForwardList()
            if (DashboardPolicy.canReturnTo(history.getItemAtIndex(history.currentIndex - 1)?.url)) {
                view.goBack()
                return
            }
        }
        exit()
    }

    private val navigation = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (DashboardPolicy.allows(request.url.toString())) return false
            if (request.isForMainFrame) fail(DashboardIssue.BLOCKED)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (DashboardPolicy.allows(request.url.toString())) return null
            return WebResourceResponse("text/plain", "utf-8", 403, "Denied",
                mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            launch.started(url)
            if (!DashboardPolicy.allows(url)) {
                view.stopLoading()
                fail(DashboardIssue.BLOCKED)
            } else loading = true
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (closed || launch.pending) return
            launch.stop()
            loading = false
            if (!DashboardPolicy.canReturnTo(url)) return
            val history = view.copyBackForwardList()
            if ((0 until history.currentIndex).any {
                    !DashboardPolicy.canReturnTo(history.getItemAtIndex(it)?.url)
                }) view.clearHistory()
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            fail(DashboardIssue.LOAD)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame || closed || issue != null) return
            if (launch.retry(request.url.toString(), request.method, error.errorCode)) {
                view.postDelayed({
                    if (!closed && browser === view && issue == null) launch.take()?.let { view.loadUrl(it) }
                }, 600L)
            } else fail(DashboardIssue.LOAD)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!DashboardPolicy.allows(request.url.toString())) return
            if ((request.isForMainFrame || request.url.path?.startsWith("/go/") == true || request.url.path?.startsWith("/api/v1/") == true) &&
                response.statusCode in setOf(401, 403, 410)) fail(DashboardIssue.EXPIRED)
            else if (request.isForMainFrame) fail(DashboardIssue.LOAD)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            fail(DashboardIssue.LOAD)
            return true
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun create(context: Context, link: String, color: Int, dark: Boolean, renew: () -> Unit): View {
        if (!DashboardPolicy.validLaunch(link)) {
            fail(DashboardIssue.BLOCKED)
            return View(context)
        }
        return try {
            check(!closed && browser == null)
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) error("Isolated profile unavailable")
            WebView.setWebContentsDebuggingEnabled(false)
            val view = WebView(context)
            browser = view
            profileId = DashboardProfiles.open(view)
            val profile = WebViewCompat.getProfile(view)
            check(profile.name == profileId)
            profile.cookieManager.setAcceptThirdPartyCookies(view, false)
            profile.serviceWorkerController.serviceWorkerWebSettings.apply {
                blockNetworkLoads = true
                allowContentAccess = false
                allowFileAccess = false
            }
            view.apply {
                isSaveEnabled = false
                isSaveFromParentEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
                setBackgroundColor(color)
                settings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    setGeolocationEnabled(false)
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = false
                    mediaPlaybackRequiresUserGesture = true
                    safeBrowsingEnabled = true
                    domStorageEnabled = true
                    javaScriptEnabled = true
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, dark)
                }
                webViewClient = navigation
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage) = true
                    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                }
                setDownloadListener { _, _, _, _, _ -> fail(DashboardIssue.BLOCKED) }
                val distance = 96 * resources.displayMetrics.density
                var start: Float? = null
                setOnTouchListener { target, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> start = event.rawY.takeIf { !target.canScrollVertically(-1) && !loading }
                        MotionEvent.ACTION_MOVE -> start?.let {
                            pull = ((event.rawY - it) / distance).coerceIn(0f, 1f)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                            val refresh = event.actionMasked == MotionEvent.ACTION_UP && pull >= 1f
                            start = null
                            pull = 0f
                            if (refresh && !closed && issue == null) renew()
                        }
                    }
                    false
                }
                loadUrl(link)
            }
        } catch (_: Exception) {
            fail(DashboardIssue.UNAVAILABLE)
            close()
            View(context)
        }
    }
}

@Composable
internal fun ManagedDashboard(
    palette: OrbitPalette,
    link: String,
    onDismiss: () -> Unit,
    onRenew: () -> Unit,
) {
    val session = remember(link) { DashboardSession(link) }
    val dismiss by rememberUpdatedState(onDismiss)
    val renew by rememberUpdatedState(onRenew)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(session, session.loading) {
        if (session.loading) {
            delay(30_000)
            session.fail(DashboardIssue.LOAD)
        }
    }
    Dialog(
        onDismissRequest = { session.back(dismiss) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
    ) {
        Surface(Modifier.fillMaxSize(), color = palette.sheetBg) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val back = solTr("返回", "Back")
                    val refresh = solTr("刷新看板", "Refresh dashboard")
                    val close = solTr("关闭", "Close")
                    IconButton(onClick = { session.back(dismiss) }, modifier = Modifier.semantics { contentDescription = back }) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 19.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(solTr("Sub2 看板", "Sub2 dashboard"), color = palette.ink,
                            fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text("api.solnext.app", color = palette.ink2, fontSize = 11.sp)
                    }
                    IconButton(onClick = { renew() }, modifier = Modifier.semantics { contentDescription = refresh }) {
                        OrbitIcon(OrbitIconKind.REFRESH, palette.blue, 18.dp)
                    }
                    IconButton(onClick = { dismiss() }, modifier = Modifier.semantics { contentDescription = close }) {
                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink, 18.dp)
                    }
                }
                val problem = session.issue
                if (problem == null) {
                    if (session.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = palette.blue)
                    else if (session.pull > 0f) LinearProgressIndicator(
                        progress = { session.pull }, modifier = Modifier.fillMaxWidth(), color = palette.blue,
                    ) else HorizontalDivider(color = palette.hairline)
                    key(session) {
                        AndroidView(
                            factory = { context -> session.create(context, link, palette.sheetBg.toArgb(), palette.isDark) { renew() } },
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            onReset = null,
                            onRelease = { session.close() },
                        )
                    }
                } else {
                    Column(
                        Modifier.fillMaxWidth().weight(1f).padding(horizontal = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(when (problem) {
                            DashboardIssue.UNAVAILABLE -> solTr("当前系统不支持独立网页会话，请更新 Android 系统 WebView，或使用外部浏览器入口。",
                                "Update Android System WebView for isolated sessions, or use the external browser option.")
                            DashboardIssue.EXPIRED -> solTr("会话已过期，请重新打开看板。", "Session expired. Open the dashboard again.")
                            DashboardIssue.BLOCKED -> solTr("已阻止此链接。看板仅允许访问 api.solnext.app。", "Link blocked. Only api.solnext.app is allowed.")
                            DashboardIssue.LOAD -> solTr("看板加载失败，请检查网络后重试。", "Could not load the dashboard. Check your connection and retry.")
                        }, color = palette.ink2, lineHeight = 21.sp)
                        Button(onClick = { renew() }, shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue)) {
                            Text(solTr("重新打开", "Open again"))
                        }
                    }
                }
            }
        }
    }
}
