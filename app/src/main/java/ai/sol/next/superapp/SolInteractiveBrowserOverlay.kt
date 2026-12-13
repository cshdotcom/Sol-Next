/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Message
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Mature 120Hz Hardware-Accelerated Built-in Interactive Browser Controller:
 * - **Desktop / Mobile UA Toggle** (`UaMode.MOBILE` ↔ `UaMode.DESKTOP`) with instant reload & smart `m.` normalization.
 * - **Multi-Tab Live WebView Pool** (up to 6 hardware-composited tabs inside a single `FrameLayout`, `<2ms` tab switch,
 *   full `target="_blank"` / `window.open` handling, shared persistent `CookieManager`).
 * - **True Seamless AI ↔ Human Alternating Takeover**:
 *   - Touching the WebView while AI is running automatically pauses AI into `humanTakeover = true` (WITHOUT killing the task!)
 *     and strips DOM ref badges for clean 120Hz manual browsing/login/CAPTCHA solving.
 *   - Tapping `▶ 交回 AI 续跑` (with optional handoff note) immediately wakes the live AI loop with a fresh post-human
 *     DOM + URL + Cookie context delta — supporting unlimited AI → Human → AI alternations in ONE continuous session!
 * - **Antigravity-Grade DOM Automation**: up to 90 numbered interactive refs (including `contenteditable`, ARIA roles,
 *   and open Shadow DOM), React/Radix pointer+mouse `clickRef`, `contenteditable`-safe `typeRef`, `selectRef`, `pressKey`,
 *   `hoverRef`, `extractLinks`, `extractTables`, and GPU-composited zero-recomposition loading progress bar.
 */
class SolInteractiveBrowserController {
    enum class UaMode(val shortLabel: String, val displayLabel: String) {
        MOBILE("手机", "手机版"),
        DESKTOP("电脑", "电脑版"),
    }

    data class BrowserTabMeta(
        val id: String,
        val url: String = DEFAULT_HOME_URL,
        val title: String = "新标签页",
    )

    data class BrowserState(
        val visible: Boolean = false,
        val url: String = DEFAULT_HOME_URL,
        val title: String = "内置浏览器",
        val loadingProgress: Int = 0,
        val refOverlayOn: Boolean = false,
        val lastSnapshot: String = "",
        val agentRunning: Boolean = false,
        val agentStatus: String = "",
        val agentStepLabel: String = "",
        val uaMode: UaMode = UaMode.MOBILE,
        val humanTakeover: Boolean = false,
        val takeoverReason: String = "",
        val tabs: List<BrowserTabMeta> = listOf(BrowserTabMeta("tab_1", DEFAULT_HOME_URL, "内置浏览器")),
        val activeTabId: String = "tab_1",
        val canGoBack: Boolean = false,
        val canGoForward: Boolean = false,
    )

    @Serializable
    data class DomRefItem(
        val ref: Int = 0,
        val tag: String = "",
        val type: String = "",
        val label: String = "",
        val href: String = "",
        val value: String = "",
    )

    @Serializable
    data class FastDomContext(
        val revision: String = "",
        val url: String = "",
        val title: String = "",
        val scrollY: Int = 0,
        val scrollHeight: Int = 0,
        val viewportHeight: Int = 0,
        val count: Int = 0,
        val items: List<DomRefItem> = emptyList(),
        val excerpt: String = "",
    )

    private val domJson = Json { ignoreUnknownKeys = true; isLenient = true }
    private val _state = MutableStateFlow(BrowserState())
    val state: StateFlow<BrowserState> = _state.asStateFlow()

    /** Isolated high-frequency progress flow so 120Hz progress bar GPU-scales with ZERO overlay recomposition! */
    private val _progressFlow = MutableStateFlow(0)
    val progressFlow: StateFlow<Int> = _progressFlow.asStateFlow()

    private val _humanTakeoverFlow = MutableStateFlow(false)
    private val pendingHandoffNote = AtomicReference<String?>(null)
    private val tabSeq = AtomicInteger(1)

    @Volatile
    internal var activeWebView: WebView? = null

    @Volatile
    internal var hostContainer: FrameLayout? = null

    @Volatile
    internal var notifyCallback: ((String) -> Unit)? = null

    private val tabWebViews = LinkedHashMap<String, WebView>()

    @Volatile
    private var pendingPageLoad: CompletableDeferred<Unit>? = null

    @Volatile
    var agentCancelRequested: Boolean = false

    private val agentRunGen = AtomicLong(0L)

    fun beginAgentRunGeneration(): Long {
        agentCancelRequested = false
        _humanTakeoverFlow.value = false
        pendingHandoffNote.set(null)
        _state.value = _state.value.copy(humanTakeover = false, takeoverReason = "")
        return agentRunGen.incrementAndGet()
    }

    fun currentAgentRunGeneration(): Long = agentRunGen.get()

    fun isAgentRunCurrent(generation: Long): Boolean =
        generation > 0L && !agentCancelRequested && agentRunGen.get() == generation

    /**
     * Pauses the live AI browser loop cleanly for Human Takeover WITHOUT cancelling the task!
     * Strips intrusive red `[ref]` badges asynchronously so manual touch/typing stays 120Hz crisp.
     */
    fun pauseForHumanTakeover(reason: String = "") {
        val cur = _state.value
        val cleanReason = reason.trim().ifBlank { "已由你接管页面，完成操作后点「交回 AI 续跑」" }
        _humanTakeoverFlow.value = true
        _state.value = cur.copy(
            humanTakeover = true,
            takeoverReason = cleanReason,
            refOverlayOn = false,
            agentStatus = if (cur.agentRunning) "✋ 人工接管中（AI 已暂停）" else cur.agentStatus,
            agentStepLabel = cleanReason,
        )
        clearRefBadgesAsync()
    }

    /**
     * Hands control seamlessly back from Human to the paused AI browser loop with an optional user note,
     * waking [awaitIfHumanTakeover] immediately so AI re-reads the fresh post-human DOM & cookies!
     */
    fun handBackToAgent(note: String = "") {
        val cur = _state.value
        val cleanNote = note.trim()
        val delta = buildString {
            append("✋ 人类接管操作已完成（当前页面：「${cur.title.ifBlank { "网页" }}」 | URL=${cur.url} | UA=${cur.uaMode.displayLabel}）")
            if (cleanNote.isNotBlank()) append("，用户补充指令：「$cleanNote」")
            append("。请立刻基于最新实时 DOM 与已登录 Cookie 继续完成目标，绝不重复用户已完成操作！")
        }
        pendingHandoffNote.set(delta)
        _humanTakeoverFlow.value = false
        _state.value = cur.copy(
            humanTakeover = false,
            takeoverReason = "",
            agentStatus = if (cur.agentRunning) "▶ 已交回 Sol，正在同步最新页面…" else cur.agentStatus,
            agentStepLabel = if (cleanNote.isNotBlank()) "新指令：${cleanNote.take(28)}" else "读取接管后页面状态…",
        )
    }

    /** Consumes and clears the latest human-to-AI handoff summary delta, if any. */
    fun consumeHandoffDelta(): String? = pendingHandoffNote.getAndSet(null)

    /**
     * Suspends cleanly while [humanTakeover] is active and the run generation is still current.
     * Returns `true` when AI should continue running, or `false` if cancelled/timed out.
     */
    suspend fun awaitIfHumanTakeover(generation: Long, maxWaitMs: Long = 300_000L): Boolean {
        if (!isAgentRunCurrent(generation)) return false
        if (!_humanTakeoverFlow.value) return true
        val resumed = withTimeoutOrNull(maxWaitMs) {
            _humanTakeoverFlow.first { paused -> !paused || !isAgentRunCurrent(generation) }
            true
        } == true
        return resumed && isAgentRunCurrent(generation)
    }

    private fun clearRefBadgesAsync() {
        val wv = activeWebView ?: return
        wv.post {
            runCatching {
                wv.evaluateJavascript(
                    "delete window.__solView; document.querySelectorAll('.sol-ref-badge').forEach(function(n){n.remove();});",
                    null,
                )
            }
        }
    }

    fun open(url: String = "") {
        val candidate = normalizeUrl(url.ifBlank { _state.value.url })
        val target = if (isUrlAllowed(candidate)) candidate else DEFAULT_HOME_URL
        _progressFlow.value = 8
        _state.value = _state.value.copy(visible = true, url = target, loadingProgress = 8)
        activeWebView?.post { activeWebView?.loadUrl(target) }
    }

    fun close() {
        agentCancelRequested = true
        agentRunGen.incrementAndGet()
        _humanTakeoverFlow.value = false
        pendingHandoffNote.set(null)
        _progressFlow.value = 0
        runCatching { CookieManager.getInstance().flush() }
        val viewsToClear = synchronized(tabWebViews) { tabWebViews.values.toList() }
        viewsToClear.forEach { wv ->
            wv.post {
                runCatching {
                    wv.onPause()
                    wv.stopLoading()
                }
            }
        }
        _state.value = _state.value.copy(
            visible = false,
            agentRunning = false,
            humanTakeover = false,
            takeoverReason = "",
            agentStatus = "",
            agentStepLabel = "",
            loadingProgress = 0,
        )
    }

    fun setAgentHud(running: Boolean, status: String = "", stepLabel: String = "") {
        val cur = _state.value
        if (!running) {
            _humanTakeoverFlow.value = false
        }
        _state.value = cur.copy(
            agentRunning = running,
            humanTakeover = if (running) cur.humanTakeover else false,
            takeoverReason = if (running) cur.takeoverReason else "",
            agentStatus = status,
            agentStepLabel = stepLabel,
        )
    }

    /** Hard-stops any active AI browser run and hands full control back to the user. */
    fun requestAgentTakeover() {
        agentCancelRequested = true
        agentRunGen.incrementAndGet()
        _humanTakeoverFlow.value = false
        pendingHandoffNote.set(null)
        clearRefBadgesAsync()
        _state.value = _state.value.copy(
            agentRunning = false,
            humanTakeover = false,
            takeoverReason = "",
            refOverlayOn = false,
            agentStatus = "",
            agentStepLabel = "",
        )
    }

    /**
     * Switches between **Desktop (`电脑版`)** and **Mobile (`手机版`)** User-Agent across ALL live tabs
     * and smoothly reloads the active tab with smart `m.` ↔ `www.` host normalization!
     */
    fun setUaMode(mode: UaMode, reload: Boolean = true): Boolean {
        val prev = _state.value.uaMode
        val curUrl = _state.value.url
        val normalizedUrl = normalizeUrlForUa(curUrl, mode)
        _state.value = _state.value.copy(
            uaMode = mode,
            url = if (reload && normalizedUrl.isNotBlank()) normalizedUrl else curUrl,
        )
        val views = synchronized(tabWebViews) { tabWebViews.values.toList() }
        val curActive = activeWebView
        views.forEach { wv ->
            wv.post {
                runCatching {
                    applyUaToWebView(wv, mode)
                    if (reload && wv === curActive) {
                        val liveUrl = wv.url.orEmpty().ifBlank { curUrl }
                        val target = normalizeUrlForUa(liveUrl, mode)
                        if (target.isNotBlank() && target != "about:blank" && isUrlAllowed(target)) {
                            if (target != liveUrl) wv.loadUrl(target) else wv.reload()
                        }
                    }
                }
            }
        }
        return prev != mode
    }

    fun toggleUaMode(): UaMode {
        val next = if (_state.value.uaMode == UaMode.DESKTOP) UaMode.MOBILE else UaMode.DESKTOP
        setUaMode(next, reload = true)
        return next
    }

    internal fun attachHostContainer(container: FrameLayout, initialUrl: String) {
        hostContainer = container
        val activeId = _state.value.activeTabId.ifBlank { "tab_1" }
        val wv = synchronized(tabWebViews) { tabWebViews[activeId] }
            ?: createAndAttachTabWebView(container, activeId, initialUrl)
        showOnlyTabWebView(activeId, wv)
    }

    internal fun detachHostContainer() {
        val views = synchronized(tabWebViews) {
            val copy = tabWebViews.values.toList()
            tabWebViews.clear()
            copy
        }
        activeWebView = null
        hostContainer = null
        views.forEach { wv ->
            runCatching {
                wv.onPause()
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
        }
    }

    /** Opens a new live hardware-accelerated tab (max 6 tabs, instant 120Hz switch!). */
    fun openNewTab(url: String = DEFAULT_HOME_URL): String {
        val candidate = normalizeUrl(url)
        val target = if (isUrlAllowed(candidate)) candidate else DEFAULT_HOME_URL
        val newId = "tab_${tabSeq.incrementAndGet()}"
        val curTabs = _state.value.tabs.toMutableList()
        if (curTabs.size >= MAX_TABS) {
            val evict = curTabs.firstOrNull { it.id != _state.value.activeTabId } ?: curTabs.first()
            closeTabInternal(evict.id)
        }
        val updatedTabs = _state.value.tabs + BrowserTabMeta(id = newId, url = target, title = "加载中…")
        _state.value = _state.value.copy(
            visible = true,
            tabs = updatedTabs,
            activeTabId = newId,
            url = target,
            title = "加载中…",
            loadingProgress = 5,
        )
        _progressFlow.value = 5
        val container = hostContainer
        if (container != null) {
            container.post {
                val wv = createAndAttachTabWebView(container, newId, target)
                showOnlyTabWebView(newId, wv)
            }
        }
        return newId
    }

    fun switchTab(tabId: String): Boolean {
        val meta = _state.value.tabs.firstOrNull { it.id == tabId } ?: return false
        val wv = synchronized(tabWebViews) { tabWebViews[tabId] }
        if (wv != null) {
            wv.post { showOnlyTabWebView(tabId, wv) }
            _state.value = _state.value.copy(
                activeTabId = tabId,
                url = meta.url,
                title = meta.title,
                canGoBack = runCatching { wv.canGoBack() }.getOrDefault(false),
                canGoForward = runCatching { wv.canGoForward() }.getOrDefault(false),
            )
            return true
        }
        val container = hostContainer ?: return false
        _state.value = _state.value.copy(activeTabId = tabId, url = meta.url, title = meta.title)
        container.post {
            val created = createAndAttachTabWebView(container, tabId, meta.url)
            showOnlyTabWebView(tabId, created)
        }
        return true
    }

    fun closeTab(tabId: String) {
        if (_state.value.tabs.size <= 1) {
            close()
            return
        }
        closeTabInternal(tabId)
    }

    private fun closeTabInternal(tabId: String) {
        val removedWv = synchronized(tabWebViews) { tabWebViews.remove(tabId) }
        removedWv?.post {
            runCatching {
                removedWv.onPause()
                removedWv.stopLoading()
                (removedWv.parent as? ViewGroup)?.removeView(removedWv)
                removedWv.destroy()
            }
        }
        val remaining = _state.value.tabs.filterNot { it.id == tabId }
        if (remaining.isEmpty()) return
        val nextActive = if (_state.value.activeTabId == tabId) remaining.last() else {
            remaining.firstOrNull { it.id == _state.value.activeTabId } ?: remaining.last()
        }
        _state.value = _state.value.copy(
            tabs = remaining,
            activeTabId = nextActive.id,
            url = nextActive.url,
            title = nextActive.title,
        )
        val nextWv = synchronized(tabWebViews) { tabWebViews[nextActive.id] }
        if (nextWv != null) {
            nextWv.post { showOnlyTabWebView(nextActive.id, nextWv) }
        }
    }

    private fun showOnlyTabWebView(activeId: String, activeView: WebView) {
        val all = synchronized(tabWebViews) { tabWebViews.entries.toList() }
        all.forEach { (id, view) ->
            if (id == activeId) {
                view.visibility = View.VISIBLE
                view.onResume()
            } else {
                view.visibility = View.GONE
                view.onPause()
            }
        }
        activeWebView = activeView
        _state.value = _state.value.copy(
            activeTabId = activeId,
            url = activeView.url.orEmpty().ifBlank { _state.value.url },
            title = activeView.title.orEmpty().ifBlank { _state.value.title },
            canGoBack = activeView.canGoBack(),
            canGoForward = activeView.canGoForward(),
        )
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createAndAttachTabWebView(container: FrameLayout, tabId: String, initialUrl: String): WebView {
        val ctx: Context = container.context
        val wv = WebView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 120Hz Hardware-Accelerated GPU Compositing Surface
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_ALWAYS
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            setBackgroundColor(android.graphics.Color.parseColor("#FFF8EC"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            applyUaToWebView(this, _state.value.uaMode)
            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }
            // Seamless Auto-Takeover on Human Touch: touching the page while AI runs pauses AI cleanly!
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    val cur = _state.value
                    if (cur.agentRunning && !cur.humanTakeover) {
                        pauseForHumanTakeover("你已触控网页，Sol 已自动暂停 · 操作完点「交回 AI 续跑」")
                        notifyCallback?.invoke("✋ 已由你接管网页（Sol 已暂停）")
                    }
                }
                false
            }
            setDownloadListener { dlUrl, _, _, mime, _ ->
                if (dlUrl.isNotBlank()) {
                    notifyCallback?.invoke("检测到下载链接（${mime.ifBlank { "文件" }}）：可在浏览器中继续处理")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (_state.value.activeTabId == tabId) {
                        _progressFlow.value = newProgress
                    }
                    onTabMetaUpdate(
                        tabId = tabId,
                        url = view?.url.orEmpty(),
                        title = view?.title.orEmpty(),
                        progress = newProgress,
                        canBack = view?.canGoBack() == true,
                        canFwd = view?.canGoForward() == true,
                    )
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    val hitUrl = view?.hitTestResult?.extra.orEmpty().trim()
                    if (hitUrl.isNotBlank() && isUrlAllowed(hitUrl)) {
                        openNewTab(hitUrl)
                        return false
                    }
                    // Capture dynamic window.open target via lightweight ephemeral trampoline WebView
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val temp = WebView(ctx).apply {
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                                val u = req?.url?.toString().orEmpty()
                                if (u.isNotBlank() && isUrlAllowed(u)) {
                                    openNewTab(u)
                                }
                                runCatching { v?.destroy() }
                                return true
                            }
                        }
                    }
                    transport.webView = temp
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    notifyCallback?.invoke(message?.take(80).orEmpty().ifBlank { "网页提示" })
                    result?.confirm()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    // Fail-safe: auto-cancel unexpected JS confirm dialogs during autonomous AI runs
                    if (_state.value.agentRunning && !_state.value.humanTakeover) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsConfirm(view, url, message, result)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    if (target.isNotBlank() && !isUrlAllowed(target)) {
                        notifyCallback?.invoke("已拦截受限协议或内网地址访问")
                        return true
                    }
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    runCatching { CookieManager.getInstance().flush() }
                    onTabPageLoadDone(
                        tabId = tabId,
                        url = url.orEmpty(),
                        title = view?.title.orEmpty(),
                        canBack = view?.canGoBack() == true,
                        canFwd = view?.canGoForward() == true,
                    )
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) {
                        val desc = error?.description?.toString().orEmpty().take(60)
                        if (desc.isNotBlank()) {
                            notifyCallback?.invoke("网页加载异常：$desc")
                        }
                    }
                }
            }
        }
        synchronized(tabWebViews) { tabWebViews[tabId] = wv }
        container.addView(wv)
        val safeUrl = initialUrl.takeIf { isUrlAllowed(it) } ?: DEFAULT_HOME_URL
        wv.loadUrl(safeUrl)
        return wv
    }

    internal fun onMetaUpdate(url: String, title: String, progress: Int) {
        onTabMetaUpdate(_state.value.activeTabId, url, title, progress, _state.value.canGoBack, _state.value.canGoForward)
    }

    internal fun onPageLoadDone(url: String, title: String) {
        onTabPageLoadDone(_state.value.activeTabId, url, title, _state.value.canGoBack, _state.value.canGoForward)
    }

    private fun onTabMetaUpdate(
        tabId: String,
        url: String,
        title: String,
        progress: Int,
        canBack: Boolean,
        canFwd: Boolean,
    ) {
        val cur = _state.value
        val updatedTabs = cur.tabs.map { tab ->
            if (tab.id == tabId) {
                tab.copy(
                    url = url.ifBlank { tab.url },
                    title = title.ifBlank { tab.title },
                )
            } else {
                tab
            }
        }
        if (cur.activeTabId == tabId) {
            val nextUrl = url.ifBlank { cur.url }
            val nextTitle = title.ifBlank { cur.title }
            val bucketChanged = (progress >= 95 && cur.loadingProgress < 95) ||
                (progress < 95 && cur.loadingProgress >= 95) ||
                nextUrl != cur.url ||
                nextTitle != cur.title ||
                canBack != cur.canGoBack ||
                canFwd != cur.canGoForward
            if (bucketChanged) {
                _state.value = cur.copy(
                    url = nextUrl,
                    title = nextTitle,
                    loadingProgress = progress,
                    tabs = updatedTabs,
                    canGoBack = canBack,
                    canGoForward = canFwd,
                )
            }
            if (progress >= 95) {
                pendingPageLoad?.complete(Unit)
            }
        } else if (updatedTabs != cur.tabs) {
            _state.value = cur.copy(tabs = updatedTabs)
        }
    }

    private fun onTabPageLoadDone(
        tabId: String,
        url: String,
        title: String,
        canBack: Boolean,
        canFwd: Boolean,
    ) {
        if (_state.value.activeTabId == tabId) {
            _progressFlow.value = 100
        }
        onTabMetaUpdate(tabId, url, title, 100, canBack, canFwd)
        if (_state.value.activeTabId == tabId) {
            pendingPageLoad?.complete(Unit)
        }
    }

    suspend fun waitForWebViewReady(timeoutMs: Long = 2800L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (activeWebView == null && System.currentTimeMillis() < deadline) {
            delay(35L)
        }
        return activeWebView != null
    }

    /** Opens the visible browser on [url] and waits smartly until DOM is interactive/complete (no blind sleep!). */
    suspend fun openAndWait(url: String, timeoutMs: Long = 5200L): Boolean {
        val target = normalizeUrlForUa(normalizeUrl(url), _state.value.uaMode)
        if (!isUrlAllowed(target)) return false
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        _progressFlow.value = 8
        _state.value = _state.value.copy(visible = true, url = target, loadingProgress = 8)
        if (!waitForWebViewReady(2500L)) return false
        withContext(Dispatchers.Main) {
            val wv = activeWebView ?: return@withContext
            val cur = wv.url.orEmpty()
            if (cur != target) {
                wv.loadUrl(target)
            } else if (wv.progress >= 95) {
                _progressFlow.value = wv.progress
                loadGate.complete(Unit)
            }
        }
        val loaded = withTimeoutOrNull(timeoutMs) { loadGate.await(); true } ?: false
        if (!loaded) return false
        return evaluateJs("document.readyState !== 'loading' && !!document.body") == "true"
    }

    suspend fun waitForPageSettle(timeoutMs: Long = 2600L) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var previous = ""
        do {
            delay(64L)
            if (_humanTakeoverFlow.value) return
            if (_progressFlow.value in 1..92) { previous = ""; continue }
            val sample = evaluateJs("""(function(){
                if(document.readyState==='loading'||!document.body) return '';
                return [location.href,document.body.childElementCount,document.body.scrollHeight,
                  document.body.innerText.slice(0,280)].join('|');
            })()""")
            if (sample.length > 2 && sample == previous) return
            previous = sample
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
    }

    suspend fun evaluateJs(script: String): String = withContext(Dispatchers.Main) {
        val wv = activeWebView ?: return@withContext ""
        val def = CompletableDeferred<String>()
        wv.evaluateJavascript(script) { value -> def.complete(value ?: "") }
        withTimeoutOrNull(6_000L) { def.await() }.orEmpty()
    }

    private fun unquoteJsResult(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return ""
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching { domJson.decodeFromString<String>(trimmed) }.getOrDefault(trimmed)
        }
        return trimmed
    }

    /** Single <25ms JS pass: tags up to 90 visible interactive elements (incl. contenteditable & ARIA) + clean excerpt. */
    suspend fun matchesSnapshot(dom: FastDomContext): Boolean =
        dom.revision.isNotBlank() && !_humanTakeoverFlow.value &&
            evaluateJs("!!window.__solView && window.__solView.rev === '${dom.revision.filter { it.isDigit() }}' && window.__solView.url === location.href") == "true"

    suspend fun captureFastDomContext(showVisualBadges: Boolean = true): FastDomContext {
        val effectiveBadges = showVisualBadges && !_humanTakeoverFlow.value
        _state.value = _state.value.copy(refOverlayOn = effectiveBadges)
        val raw = evaluateJs(buildRefTaggerJs(effectiveBadges))
        val unquoted = unquoteJsResult(raw)
        _state.value = _state.value.copy(lastSnapshot = unquoted)
        return runCatching {
            domJson.decodeFromString(FastDomContext.serializer(), unquoted)
        }.getOrElse {
            FastDomContext(url = _state.value.url, title = _state.value.title)
        }
    }

    suspend fun captureAntigravitySnapshot(showVisualBadges: Boolean = true): String {
        val effectiveBadges = showVisualBadges && !_humanTakeoverFlow.value
        _state.value = _state.value.copy(refOverlayOn = effectiveBadges)
        val raw = evaluateJs(buildRefTaggerJs(effectiveBadges))
        val clean = unquoteJsResult(raw)
        _state.value = _state.value.copy(lastSnapshot = clean)
        return clean
    }

    private fun revisionGuard(revision:String?,failure:String="false"):String {
        if(revision==null)return ""
        if(revision.isEmpty() || !revision.all {it in '0'..'9'})return "return $failure;"
        return "if(!window.__solView || window.__solView.rev!=='$revision' || window.__solView.url!==location.href)return $failure;"
    }

    /** Re-check the node after scrolling. Use the page's real hit test, including open shadow trees. */
    private val hitTestScript = """
        function hitTarget(node) {
          if(!node || !node.isConnected || node.disabled || node.matches(':disabled,[aria-disabled=true],[inert]') ||
             node.closest('[inert],[aria-hidden=true]'))return false;
          var style=getComputedStyle(node);
          if(style.visibility!=='visible' || style.pointerEvents==='none' || +style.opacity===0)return false;
          var b=node.getBoundingClientRect();
          var x=(Math.max(0,b.left)+Math.min(innerWidth,b.right))/2;
          var y=(Math.max(0,b.top)+Math.min(innerHeight,b.bottom))/2;
          if(!(b.width>0 && b.height>0 && x>=0 && y>=0 && x<innerWidth && y<innerHeight))return false;
          var front=document.elementFromPoint(x,y);
          for(var i=0;i<10 && front && front.shadowRoot && front.shadowRoot.elementFromPoint;i++){
              var child=front.shadowRoot.elementFromPoint(x,y);if(!child || child===front)break;front=child;
          }
          if(!front || !node.contains(front))return false;
          var inner=front.closest('button,a[href],[role=button],input,select,textarea');
          return !inner || inner===node || !node.contains(inner);
        }
    """.trimIndent()

    suspend fun clickRef(refIndex: Int, revision:String?=null): Boolean {
        if (_humanTakeoverFlow.value || refIndex<=0)return false
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              $hitTestScript
              var view=window.__solView,el=view && view.resolve($refIndex);
              if(!el)return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              if(view!==window.__solView || view.resolve($refIndex)!==el || !hitTarget(el))return false;
              var r=el.getBoundingClientRect(),cx=r.left+r.width/2,cy=r.top+r.height/2;
              // Native controls receive exactly one activation. Custom controls may need pointer events.
              if(!el.matches('button,a[href],input,select,textarea,label,summary')){
                var opts={bubbles:true,cancelable:true,view:window,clientX:cx,clientY:cy};
                for(const type of ['pointerdown','mousedown','pointerup','mouseup']){
                    var e=type.startsWith('pointer')?new PointerEvent(type,opts):new MouseEvent(type,opts);
                    if(!el.dispatchEvent(e) || view!==window.__solView || view.resolve($refIndex)!==el || !hitTarget(el))return false;
                }
              }
              el.click();
              return true;
            })();""",
        )
        if(out!="true" && pendingPageLoad===loadGate)pendingPageLoad=null
        return out=="true"
    }

    /** React/Vue + contenteditable rich-editor safe typing with optional Enter/form submit. */
    suspend fun typeRef(refIndex: Int, text: String, submit: Boolean = false, revision:String?=null): Boolean {
        if(_humanTakeoverFlow.value)return false
        val safe = escapeJsString(text)
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              var el = window.__solView && window.__solView.resolve($refIndex);
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              $hitTestScript
              ${revisionGuard(revision)}
              if($refIndex>0 && (!window.__solView || window.__solView.resolve($refIndex)!==el || !hitTarget(el)))return false;
              if(el.readOnly || (!el.isContentEditable && !el.matches('textarea,input:not([type=password]):not([type=hidden])')))return false;
              el.focus();
              if(!window.__solView || window.__solView.resolve($refIndex)!==el || el.getRootNode().activeElement!==el || !hitTarget(el))return false;
              ${revisionGuard(revision)}
              if(el.isContentEditable || el.getAttribute('contenteditable') === 'true'){
                try {
                  document.execCommand('selectAll', false, null);
                  if(!document.execCommand('insertText', false, "$safe")){
                    el.innerText = "$safe";
                  }
                } catch(e) { el.innerText = "$safe"; }
                el.dispatchEvent(new Event('input', {bubbles:true}));
                el.dispatchEvent(new Event('change', {bubbles:true}));
              } else {
                var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                if(desc && desc.set) { desc.set.call(el, "$safe"); } else { el.value = "$safe"; }
                el.dispatchEvent(new Event('input', {bubbles:true}));
                el.dispatchEvent(new Event('change', {bubbles:true}));
              }
              if (!el.isContentEditable && el.value !== "$safe") return false;
              if(${if (submit) "true" else "false"}){
                ${revisionGuard(revision)}
                if (!el.isConnected || !window.__solView || window.__solView.resolve($refIndex)!==el ||
                    el.getRootNode().activeElement!==el || !hitTarget(el) || (el.isContentEditable && el.innerText.trim()!=="$safe".trim()))return false;
                if(el.form){
                  if(!el.form.checkValidity() || !el.form.requestSubmit) return false;
                  el.form.requestSubmit();
                } else {
                  el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true,cancelable:true}));
                  el.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,bubbles:true}));
                }
              }
              return true;
            })();""",
        )
        return out == "true"
    }

    /** Selects an `<option>` inside a `<select>` dropdown by value or visible label. */
    suspend fun selectRef(refIndex: Int, valueOrLabel: String, revision:String?=null): Boolean {
        if(_humanTakeoverFlow.value)return false
        val safe = escapeJsString(valueOrLabel.trim())
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              var el = window.__solView && window.__solView.resolve($refIndex);
              if(!el || el.tagName !== 'SELECT') return false;
              var q = "$safe".toLowerCase();
              var opts = Array.from(el.options || []);
              if(!q)return false;
              var exact=opts.filter(o=>!o.disabled && ((o.value||'').toLowerCase()===q || (o.text||'').trim().toLowerCase()===q));
              var matches=exact.length?exact:opts.filter(o=>!o.disabled && (o.text||'').toLowerCase().includes(q));
              if(matches.length!==1)return false;
              var hit=matches[0];
              el.value = hit.value;
              el.dispatchEvent(new Event('input', {bubbles:true}));
              el.dispatchEvent(new Event('change', {bubbles:true}));
              return true;
            })();""",
        )
        return out == "true"
    }

    /** Dispatches Enter/Escape/Tab/ArrowDown/Backspace on the active or targeted element. */
    suspend fun pressKey(keyName: String, refIndex: Int = 0, revision:String?=null): Boolean {
        if(_humanTakeoverFlow.value)return false
        val key = keyName.trim().ifBlank { return false }
        val safe = escapeJsString(key)
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              var el = ${if (refIndex > 0) "window.__solView && window.__solView.resolve($refIndex)" else "document.activeElement || document.body"};
              if(!el) return false;
              var k = "$safe";
              var code = k === 'Enter' ? 13 : (k === 'Escape' ? 27 : (k === 'Tab' ? 9 : (k === 'Backspace' ? 8 : 0)));
              el.dispatchEvent(new KeyboardEvent('keydown', {key:k, code:k, keyCode:code, which:code, bubbles:true}));
              el.dispatchEvent(new KeyboardEvent('keyup', {key:k, code:k, keyCode:code, which:code, bubbles:true}));
              return true;
            })();""",
        )
        return out == "true"
    }

    /** Triggers hover/mouseenter/mouseover for dropdown menus & tooltips. */
    suspend fun hoverRef(refIndex: Int, revision:String?=null): Boolean {
        if(_humanTakeoverFlow.value)return false
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              var el = window.__solView && window.__solView.resolve($refIndex);
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              $hitTestScript
              ${revisionGuard(revision)}
              if($refIndex>0 && (!window.__solView || window.__solView.resolve($refIndex)!==el || !hitTarget(el)))return false;
              var opts = {bubbles:true,cancelable:true,view:window};
              el.dispatchEvent(new MouseEvent('mouseover', opts));
              el.dispatchEvent(new MouseEvent('mouseenter', opts));
              try{ el.dispatchEvent(new PointerEvent('pointerover', opts)); }catch(e){}
              return true;
            })();""",
        )
        return out == "true"
    }

    suspend fun submitRef(refIndex: Int, revision:String?=null): Boolean {
        if(_humanTakeoverFlow.value)return false
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        val out = evaluateJs(
            """(function(){
              ${revisionGuard(revision)}
              var el = ${if (refIndex > 0) "window.__solView && window.__solView.resolve($refIndex)" else "document.activeElement"};
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              $hitTestScript
              ${revisionGuard(revision)}
              if($refIndex>0 && (!window.__solView || window.__solView.resolve($refIndex)!==el || !hitTarget(el)))return false;
              if(el.tagName === 'BUTTON' || (el.tagName === 'INPUT' && (el.type === 'submit' || el.type === 'button'))){
                el.click();
                return true;
              }
              el.focus();
              if (!el.form || !el.form.checkValidity() || !el.form.requestSubmit) return false;
              el.form.requestSubmit();
              return true;
            })();""",
        )
        return out == "true"
    }

    suspend fun clickByText(query: String, revision:String?=null): String {
        if(query.isBlank() || _humanTakeoverFlow.value)return ""
        val safe=escapeJsString(query.trim())
        return unquoteJsResult(evaluateJs("""(function(){
            ${revisionGuard(revision,"''")}
            $hitTestScript
            const q="$safe".trim().replace(/\s+/g,' ').toLowerCase();
            const label=e=>(e.innerText||e.getAttribute('aria-label')||'').trim().replace(/\s+/g,' ');
            const url=location.href,view=window.__solView;
            function resolve(){
              const first=q==='first_result';
              const selector=first?'main h2 a,main h3 a,#b_results h2 a,.b_algo h2 a,#content_left h3 a,article h2 a,article h3 a,h2 a[href],h3 a[href]':
                'a[href],button,[role="button"],[role="tab"],[role="menuitem"]';
              const rows=Array.from(document.querySelectorAll(selector)).filter(e=>{
                const r=e.getBoundingClientRect(),s=getComputedStyle(e);
                return !e.disabled && !e.closest('[inert],[aria-hidden=true],[aria-disabled=true]') &&
                 r.width>=16 && r.height>=12 && r.bottom>0 && r.top<innerHeight*1.6 &&
                 s.visibility==='visible' && s.pointerEvents!=='none' && +s.opacity!==0 && !/^javascript:/i.test(e.href||'');
              });
              if(first)return rows.find(e=>label(e).length>=4);
              const exact=rows.filter(e=>label(e).toLowerCase()===q);
              const matches=exact.length?exact:rows.filter(e=>label(e).toLowerCase().includes(q));
              return matches.length===1?matches[0]:null;
            }
            const pick=resolve();if(!pick)return '';
            const before=label(pick),dest=pick.href;
            pick.scrollIntoView({block:'center',behavior:'instant'});
            ${revisionGuard(revision,"''")}
            if(location.href!==url || view!==window.__solView || !hitTarget(pick) || pick!==resolve() ||
               label(pick)!==before || dest!==pick.href)return '';
            pick.click();
            return before.slice(0,64);
        })();"""))
    }

    suspend fun extractReadableText(maxChars: Int = 3400): String {
        val raw = evaluateJs(
            """(function(){
              var root = document.querySelector('main, article, #b_results, #content_left, [role="main"]') || document.body;
              if(!root) return '';
              var clone = root.cloneNode(true);
              clone.querySelectorAll('script,style,noscript,svg,nav,footer,.sol-ref-badge').forEach(function(n){ n.remove(); });
              var txt = (clone.innerText || '').replace(/[ \t]+/g, ' ').replace(/\n{3,}/g, '\n\n').trim();
              return txt.slice(0, $maxChars);
            })();""",
        )
        return unquoteJsResult(raw)
    }

    suspend fun extractLinks(maxItems: Int = 25): String {
        val raw = evaluateJs(
            """(function(){
              var out = [];
              var seen = {};
              Array.from(document.querySelectorAll('a[href]')).forEach(function(a){
                if(out.length >= $maxItems) return;
                var href = a.href || '';
                if(!/^https?:\/\//i.test(href) || seen[href]) return;
                var txt = (a.innerText || a.getAttribute('aria-label') || a.title || '').trim().replace(/\s+/g,' ').slice(0,60);
                if(txt.length < 2) return;
                seen[href] = 1;
                out.push('- ' + txt + ' -> ' + href);
              });
              return out.join('\n');
            })();""",
        )
        return unquoteJsResult(raw)
    }

    internal suspend fun captureComparisonPage():WebPageComparison.Page = withContext(Dispatchers.Main) {
        val meta=state.value.tabs.first {it.id==state.value.activeTabId}
        captureResearchTab(meta,checkNotNull(activeWebView))
    }

    /** Reads only the explicitly confirmed set of already-open tabs; no navigation or network request. */
    internal suspend fun captureResearchTabs(tabIds:List<String>):WebPageComparison.Research = withContext(Dispatchers.Main) {
        check(state.value.visible && !state.value.agentRunning)
        val requested=tabIds.distinct().take(6)
        val targets=state.value.tabs.filter {it.id in requested}
        val missing=requested.filter {id->targets.none {it.id==id}}.map {id->WebPageComparison.Failure("unavailable",id.take(40),System.currentTimeMillis(),"tab_closed")}
        val captured=coroutineScope { targets.map {meta->async {
            try {
                val view=synchronized(tabWebViews){tabWebViews[meta.id]} ?: error("missing")
                captureResearchTab(meta,view) to null
            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(_:Exception){null to WebPageComparison.Failure(
                ai.sol.next.core.graph.SolDeskTools.origin(meta.url) ?: "unsupported",
                ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(meta.title).take(160),System.currentTimeMillis(),"capture_unverified")}
        }}.awaitAll() }
        WebPageComparison.Research(captured.mapNotNull {it.first},captured.mapNotNull {it.second}+missing)
    }

    private suspend fun captureResearchTab(meta:BrowserTabMeta,view:WebView):WebPageComparison.Page {
        check(state.value.visible && !state.value.agentRunning && view.url==meta.url && view.progress==100)
        val source=ai.sol.next.core.graph.SolDeskTools.origin(meta.url) ?: error("unsupported")
        val reply=CompletableDeferred<String>()
        view.evaluateJavascript("""(function(){
          if(document.readyState!=='complete' || document.querySelector('input[type="password"]'))return '';
          var root=document.querySelector('main,article,[role="main"]')||document.body;
          if(!root)return '';
          var rows=[], walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT),node,visited=0;
          while((node=walker.nextNode()) && rows.length<1200 && ++visited<20000){
            var p=node.parentElement;
            if(!p || p.closest('table,input,textarea,select,form,script,style,noscript,[contenteditable],[role="textbox"],[hidden],[aria-hidden="true"],[data-private],[data-sensitive],.sol-ref-badge'))continue;
            var style=getComputedStyle(p);if(!p.getClientRects().length || style.visibility==='hidden' || style.display==='none' || style.opacity==='0' || (p.checkVisibility && !p.checkVisibility({checkOpacity:true,checkVisibilityCSS:true})))continue;
            var text=(node.textContent||'').trim();if(text)rows.push(text);
          }
          Array.from(root.querySelectorAll('table tr')).slice(0,300).forEach(function(row){
            if(!row.getClientRects().length || (row.checkVisibility && !row.checkVisibility({checkOpacity:true,checkVisibilityCSS:true})) || row.closest('form,[hidden],[aria-hidden="true"],[data-private],[data-sensitive]') || row.querySelector('input,textarea,select,[contenteditable],[data-private],[data-sensitive]'))return;
            var cells=Array.from(row.cells||[]).slice(0,36).map(c=>(c.innerText||'').trim().slice(0,512));if(cells.length)rows.push(cells.join(' '));
          });
          return JSON.stringify({url:location.href,title:document.title,text:rows.join('\n').slice(0,24000)});
        })()""") {reply.complete(it ?: "")}
        val raw=withTimeoutOrNull(4000){reply.await()} ?: error("timeout")
        val data=org.json.JSONObject(unquoteJsResult(raw))
        check(state.value.visible && !state.value.agentRunning && view.url==meta.url && view.progress==100 &&
            state.value.tabs.any {it.id==meta.id && it.url==meta.url} && synchronized(tabWebViews){tabWebViews[meta.id]}===view && data.optString("url")==meta.url)
        val clean=withContext(Dispatchers.Default){ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(data.optString("text"))}
        check(clean.isNotBlank())
        val title=ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(data.optString("title")).take(160)
        val fingerprint=java.security.MessageDigest.getInstance("SHA-256").digest(meta.url.toByteArray()).take(6).joinToString(""){"%02x".format(it)}
        return WebPageComparison.Page("$source · #$fingerprint",title,System.currentTimeMillis(),clean)
    }

    suspend fun saveResearchPage(fileAssistant:SolFileAssistantManager,table:Boolean):String {
        val initial=state.value
        if (!initial.visible || initial.agentRunning || initial.loadingProgress in 1..99)
            return "请等网页加载完成或先接管页面。"
        val source=ai.sol.next.core.graph.SolDeskTools.origin(initial.url) ?: return "请选择普通网页。"
        val at=System.currentTimeMillis()
        val data=if(table) {
            val raw=unquoteJsResult(evaluateJs("""(function(){
              var t=Array.from(document.querySelectorAll('table')).find(function(el){return el.getClientRects().length>0 && el.rows.length>0;});
              if(!t)return '[]';
              return JSON.stringify(Array.from(t.rows).filter(r=>r.getClientRects().length>0).slice(0,300).map(function(row){
                  return Array.from(row.cells).slice(0,36).map(e=>e.getClientRects().length ? (e.innerText||'').trim().slice(0,512) : '');
              }));
            })()"""))
            val rows=domJson.decodeFromString<List<List<String>>>(raw)
            if(rows.isEmpty()) return "当前页没有可见表格"
            withContext(Dispatchers.Default) {
                ai.sol.next.core.graph.SolDeskTools.table(source,initial.title,at,rows)
            }
        } else {
            val text=extractReadableText(12000)
            if(text.isBlank()) return "没有可读取的正文"
            ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(
                "${initial.title.take(160)}\n$source\n${java.time.Instant.ofEpochMilli(at)}\n\n$text")
        }
        val now=state.value
        if(!now.visible || now.activeTabId!=initial.activeTabId || now.url!=initial.url || now.agentRunning)
            return "页面发生变化，未保存。请重新核对页面。"
        val file=withContext(Dispatchers.IO) {
            fileAssistant.saveBytes("docs",if(table)"网页表格" else "网页摘录",if(table)"csv" else "txt",
                data.toByteArray(),if(table)"text/csv" else "text/plain","$source · ${java.time.Instant.ofEpochMilli(at)}",false)
        }
        return "已存到成果中心 · ${file.name}"
    }

    suspend fun extractTables(maxRows: Int = 20): String {
        val raw = evaluateJs(
            """(function(){
              var tables = Array.from(document.querySelectorAll('table'));
              if(!tables.length) return '';
              var lines = [];
              tables.slice(0, 3).forEach(function(t, ti){
                lines.push('Table #' + (ti+1) + ':');
                Array.from(t.querySelectorAll('tr')).slice(0, $maxRows).forEach(function(tr){
                  var cells = Array.from(tr.querySelectorAll('th,td')).map(function(c){ return (c.innerText||'').trim().replace(/\s+/g,' ').slice(0,40); });
                  if(cells.some(Boolean)) lines.push('| ' + cells.join(' | ') + ' |');
                });
              });
              return lines.join('\n').slice(0, 2600);
            })();""",
        )
        return unquoteJsResult(raw)
    }

    suspend fun scrollBy(dyPx: Int) {
        evaluateJs("window.scrollBy({top:$dyPx,behavior:'smooth'});")
        delay(220L)
    }

    suspend fun goBack() {
        withContext(Dispatchers.Main) {
            if (activeWebView?.canGoBack() == true) activeWebView?.goBack()
        }
        waitForPageSettle(1800L)
    }

    suspend fun goForward() {
        withContext(Dispatchers.Main) {
            if (activeWebView?.canGoForward() == true) activeWebView?.goForward()
        }
        waitForPageSettle(1800L)
    }

    suspend fun reload() {
        withContext(Dispatchers.Main) {
            activeWebView?.reload()
        }
    }

    suspend fun captureScreenshotToFiles(fileAssistant: SolFileAssistantManager): SolFileAssistantManager.SolFileEntry? {
        delay(320L)
        return withContext(Dispatchers.Main) {
            val wv = activeWebView ?: return@withContext null
            val w = wv.width.coerceAtLeast(1)
            val h = wv.height.coerceAtLeast(1)
            wv.invalidate()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            wv.draw(canvas)
            val bytes = ByteArrayOutputStream().use { bos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, bos)
                bos.toByteArray()
            }
            bmp.recycle()
            withContext(Dispatchers.IO) {
                fileAssistant.saveBytes(
                    folder = "images",
                    prefix = "browser_shot",
                    ext = "png",
                    bytes = bytes,
                    mime = "image/png",
                    caption = "浏览器截图 · ${_state.value.title}",
                    autoSaveToGallery = true,
                )
            }
        }
    }

    companion object {
        const val DEFAULT_HOME_URL = "https://www.bing.com"
        const val MAX_TABS = 6

        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; SM-W9026) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        fun userAgentFor(mode: UaMode): String =
            if (mode == UaMode.DESKTOP) DESKTOP_USER_AGENT else MOBILE_USER_AGENT

        fun applyUaToWebView(wv: WebView, mode: UaMode) {
            wv.settings.apply {
                userAgentString = userAgentFor(mode)
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
            }
            if (mode == UaMode.DESKTOP) {
                wv.setInitialScale(0)
            } else {
                wv.setInitialScale(0)
            }
        }

        /** Normalizes mobile/desktop subdomains cleanly when switching UA mode (e.g. `m.bilibili.com` <-> `www.bilibili.com`). */
        fun normalizeUrlForUa(rawUrl: String, mode: UaMode): String {
            val clean = rawUrl.trim()
            if (clean.isBlank() || clean.equals("about:blank", ignoreCase = true)) return clean
            if (mode == UaMode.DESKTOP) {
                return clean
                    .replace(Regex("""^(https?://)m\.bilibili\.com\b""", RegexOption.IGNORE_CASE), "$1www.bilibili.com")
                    .replace(Regex("""^(https?://)m\.youtube\.com\b""", RegexOption.IGNORE_CASE), "$1www.youtube.com")
                    .replace(Regex("""^(https?://)m\.weibo\.cn\b""", RegexOption.IGNORE_CASE), "$1weibo.com")
                    .replace(Regex("""^(https?://)m\.zhihu\.com\b""", RegexOption.IGNORE_CASE), "$1www.zhihu.com")
                    .replace(Regex("""^(https?://)([a-z]{2})\.m\.wikipedia\.org\b""", RegexOption.IGNORE_CASE), "$1$2.wikipedia.org")
            }
            return clean
        }

        fun normalizeUrl(raw: String): String {
            val t = raw.trim()
            if (t.isBlank()) return DEFAULT_HOME_URL
            if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) return t
            if (t.contains(".") && !t.contains(" ") && !t.contains("://")) return "https://$t"
            return "https://www.bing.com/search?q=" + java.net.URLEncoder.encode(t, "UTF-8")
        }

        /**
         * Fail-closed URL policy for the interactive WebView: blocks file://, content://, javascript:, data:,
         * and loopback / private / link-local IPv4 & IPv6 SSRF hosts (including [::1] and [::ffff:127.0.0.1]).
         */
        fun isUrlAllowed(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.equals("about:blank", ignoreCase = true)) return true
            val uri = runCatching { android.net.Uri.parse(trimmed) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "http" && scheme != "https") return false
            val rawHost = uri.host?.lowercase(Locale.ROOT).orEmpty()
                .removePrefix("[").removeSuffix("]")
            if (rawHost.isBlank()) return false
            if (rawHost == "localhost" || rawHost.endsWith(".localhost") || rawHost.endsWith(".local")) return false
            if (rawHost == "0.0.0.0" || rawHost == "::" || rawHost == "::1" || rawHost == "0:0:0:0:0:0:0:1") return false
            if (rawHost.startsWith("fe80:") || rawHost.startsWith("fc") || rawHost.startsWith("fd")) return false
            if (rawHost.startsWith("::ffff:")) {
                val mapped = rawHost.removePrefix("::ffff:")
                if (isPrivateOrLoopbackIpv4(mapped)) return false
            }
            if (isPrivateOrLoopbackIpv4(rawHost)) return false
            return true
        }

        private fun isPrivateOrLoopbackIpv4(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            return a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        }

        private fun escapeJsString(text: String): String = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", "\\n")

        private fun buildRefTaggerJs(showBadges: Boolean): String = """
            (function(){
              document.querySelectorAll('.sol-ref-badge').forEach(function(n){ n.remove(); });
              const rev = '${System.nanoTime().toString().removePrefix("-")}';
              const bindings = new Map(), url = location.href;
              function fingerprint(el) {
                return [el.tagName,el.type,el.getAttribute('aria-label'),el.getAttribute('role'),
                  el.getAttribute('placeholder'),el.getAttribute('title'),el.href,el.name,el.id,
                  el.isContentEditable ? '' : (el.innerText||'').trim().slice(0,180)].join('|');
              }
              window.__solView = {rev:rev,url:url,resolve:function(id){
                const pair = bindings.get(id);
                if(!pair || location.href!==url) return null;
                const el = pair[0];
                if(!el.isConnected || el.disabled || el.matches(':disabled,[aria-disabled=true],[inert]') ||
                  el.closest('[inert],[aria-hidden=true]') || fingerprint(el)!==pair[1]) return null;
                const s=getComputedStyle(el),r=el.getBoundingClientRect();
                if(!r.width || !r.height || s.visibility!=='visible' || s.pointerEvents==='none' || +s.opacity===0) return null;
                return el;
              }};
              document.querySelectorAll('[data-sol-ref]').forEach(function(n){ n.removeAttribute('data-sol-ref'); });
              function isFixedAncestor(el){
                var cur = el;
                while(cur && cur.nodeType === 1 && cur !== document.body && cur !== document.documentElement){
                  var pos = window.getComputedStyle(cur).position;
                  if(pos === 'fixed' || pos === 'sticky') return true;
                  cur = cur.parentElement;
                }
                return false;
              }
              var selector = 'a[href],button,input,textarea,select,[contenteditable="true"],[role="button"],[role="textbox"],[role="combobox"],[role="tab"],[role="menuitem"],[role="checkbox"],[role="switch"],[role="option"],label[for],[onclick]';
              var nodes = Array.from(document.querySelectorAll(selector));
              // Also collect 1-level open Shadow DOM interactive elements (modern Web Components / Polymer / Lit)
              Array.from(document.querySelectorAll('*')).forEach(function(host){
                if(host.shadowRoot && nodes.length < 180){
                  try { nodes = nodes.concat(Array.from(host.shadowRoot.querySelectorAll(selector))); } catch(e){}
                }
              });
              var items = [];
              var idx = 0;
              var seen = new Set();
              nodes.forEach(function(el){
                if(idx>=90 || seen.has(el) || el.type === 'hidden' || el.type === 'password' ||
                  /password|one-time-code|cc-number|cc-csc|otp/i.test([el.autocomplete,el.name,el.id].join(' '))) return;
                seen.add(el);
                var st = window.getComputedStyle(el);
                if(st.visibility === 'hidden' || st.display === 'none' || st.opacity === '0') return;
                var r = el.getBoundingClientRect();
                if(r.width < 10 || r.height < 10 || r.bottom < 0 || r.top > window.innerHeight * 1.45) return;
                idx++;
                if(idx > 90) return;
                bindings.set(idx,[el,fingerprint(el)]);
                el.setAttribute('data-sol-ref', String(idx));
                var role = el.getAttribute('role') || '';
                var tag = el.tagName.toLowerCase();
                var label = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || role || tag).trim().replace(/\s+/g,' ').slice(0,56);
                var val = (el.tagName==='INPUT'||el.tagName==='TEXTAREA'||el.tagName==='SELECT') ? String(el.value||'').slice(0,48) : (el.isContentEditable ? String(el.innerText||'').slice(0,48) : '');
                items.push({
                  ref: idx,
                  tag: tag + (role ? '['+role+']' : ''),
                  type: (el.type || (el.isContentEditable ? 'contenteditable' : '')).toLowerCase(),
                  label: label,
                  href: (el.href || '').slice(0,140),
                  value: val
                });
                if(${if (showBadges) "true" else "false"}){
                  var b = document.createElement('span');
                  b.className = 'sol-ref-badge';
                  b.textContent = String(idx);
                  var fixed = isFixedAncestor(el);
                  var leftPx = fixed ? Math.max(2, Math.round(r.left)) : Math.max(2, Math.round(r.left + (window.scrollX || 0)));
                  var topPx = fixed ? Math.max(2, Math.round(r.top)) : Math.max(2, Math.round(r.top + (window.scrollY || 0)));
                  b.style.cssText = 'position:'+(fixed?'fixed':'absolute')+';left:'+leftPx+'px;top:'+topPx+'px;z-index:2147483647;background:#FF4B33;color:#FFF8EC;font:700 10px/1 sans-serif;padding:2px 5px;border-radius:999px;border:1px solid #17141F;pointer-events:none;will-change:transform;transform:translate3d(0,0,0);box-shadow:1px 2px 0 rgba(0,0,0,.32);';
                  document.body.appendChild(b);
                }
              });
              var root = document.querySelector('main, article, #b_results, #content_left, [role="main"]') || document.body;
              var excerpt = '';
              if(root){
                var cl = root.cloneNode(true);
                cl.querySelectorAll('script,style,noscript,svg,.sol-ref-badge').forEach(function(n){ n.remove(); });
                excerpt = (cl.innerText || '').replace(/[ \t]+/g,' ').replace(/\n{3,}/g,'\n\n').trim().slice(0, 2400);
              }
              return JSON.stringify({
                revision: rev,
                title: document.title || '',
                url: location.href || '',
                scrollY: Math.round(window.scrollY || 0),
                scrollHeight: Math.round(document.documentElement.scrollHeight || 0),
                viewportHeight: Math.round(window.innerHeight || 0),
                count: items.length,
                items: items,
                excerpt: excerpt
              });
            })();
        """.trimIndent()
    }
}

/** Isolated GPU-scaled 120Hz progress strip so loading ticks cause ZERO parent overlay recompositions. */
@Composable
private fun BrowserGpuProgressStrip(
    progressFlow: StateFlow<Int>,
    accentColor: Color,
) {
    val progress by progressFlow.collectAsState()
    if (progress in 1..99) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .graphicsLayer {
                    scaleX = (progress / 100f).coerceIn(0.02f, 1f)
                    transformOrigin = TransformOrigin(0f, 0.5f)
                }
                .background(accentColor),
        )
    }
}

/**
 * Full-screen 120Hz Mature Interactive Built-in Browser Overlay:
 * - Hardware-accelerated multi-tab WebView host (`FrameLayout` cache, <2ms 120Hz tab switching)
 * - 1-tap **Desktop / Mobile UA Switcher** (`💻 电脑` ↔ `📱 手机`)
 * - Seamless **AI ↔ Human Alternating Takeover** (auto-pause on touch + `✋ 接管` + `▶ 交回 AI 续跑` + inline prompt bar)
 * - NEVER closes or destroys the live WebView when handing a task to Sol!
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SolInteractiveBrowserOverlay(
    controller: SolInteractiveBrowserController,
    fileAssistant: SolFileAssistantManager,
    onAskAgentOnPage: (url: String, title: String) -> Unit,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier,
    onRunCommandOnPage: ((command: String, url: String, title: String) -> Unit)? = null,
) {
    val st by controller.state.collectAsState()
    if (!st.visible) return

    val scope = rememberCoroutineScope()
    val compareApp=androidx.compose.ui.platform.LocalContext.current.applicationContext as? ai.sol.next.SolNextApp
    val compareAccount=compareApp?.auth?.account?.collectAsState()?.value?.uid
    val compareThread=compareApp?.conversations?.activeThreadId?.collectAsState()?.value
    val compareLanguage=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun compareTr(zh:String,en:String,ru:String)=when(compareLanguage){"ru"->ru;"en"->en;else->zh}
    fun sameComparisonOwner()=compareApp!=null && compareApp.auth.account.value?.uid==compareAccount && compareApp.conversations.activeThread().id==compareThread
    var comparePages by remember(compareAccount,compareThread) {mutableStateOf<List<WebPageComparison.Page>>(emptyList())}
    var compareFailures by remember(compareAccount,compareThread) {mutableStateOf<List<WebPageComparison.Failure>>(emptyList())}
    var compareReport by remember(compareAccount,compareThread) {mutableStateOf("")}
    var compareOpen by remember(compareAccount,compareThread) {mutableStateOf(false)}
    var compareBusy by remember {mutableStateOf(false)}
    var publicConfirmed by remember(compareOpen,compareAccount,compareThread) {mutableStateOf(false)}
    fun collectResearch(allTabs:Boolean) {
        if(!sameComparisonOwner() || !publicConfirmed || compareBusy)return
        val selected=if(allTabs)st.tabs.map {it.id} else listOf(st.activeTabId)
        compareBusy=true
        scope.launch {
            try {
                val captured=controller.captureResearchTabs(selected);check(sameComparisonOwner())
                val pages=(comparePages+captured.pages).asReversed().distinctBy {it.source}.asReversed().takeLast(12)
                val failures=(compareFailures+captured.failures).takeLast(12)
                val report=withContext(Dispatchers.Default){WebPageComparison.researchReport(WebPageComparison.Research(pages,failures),compareLanguage)}
                check(sameComparisonOwner());comparePages=pages;compareFailures=failures;compareReport=report
                if(captured.pages.isEmpty())onNotify(compareTr("未获取到新页面，请核对失败项后重试","No new pages captured. Review the failures and retry.","Новые страницы не получены. Проверьте ошибки и повторите."))
                else if(!allTabs){compareOpen=false;onNotify(compareTr("已加入研究，可继续打开另一页","Added. You can collect another page.","Добавлено. Можно собрать другую страницу."))}
            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(_:Exception){onNotify(compareTr("研究已中断，请重新核对页面","Research interrupted; check the pages.","Исследование прервано. Проверьте страницы."))}
            finally{compareBusy=false}
        }
    }
    if(compareOpen) androidx.compose.material3.AlertDialog(
        onDismissRequest={if(!compareBusy)compareOpen=false},
        title={Text(compareTr("多页面研究","Multi-page research","Исследование страниц"))},
        text={Column(Modifier.height(360.dp).verticalScroll(rememberScrollState())) {
            Text(compareTr("只在本机读取你已打开的标签，不访问新链接、不调用模型。排除表单、密码页和已标记私密区域；请先关闭私人页面。",
                "Reads existing tabs locally, without opening links or using a model. Forms, password pages and marked private areas are excluded. Close private pages first.",
                "Читает открытые вкладки локально, без новых ссылок и модели. Формы, страницы с паролем и отмеченные личные области исключены. Сначала закройте личные страницы."))
            st.tabs.forEach {Text(ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(it.title).take(120))}
            Row {androidx.compose.material3.Checkbox(publicConfirmed,{publicConfirmed=it},enabled=!compareBusy);Text(compareTr("这些标签都是可研究的公开内容","These tabs contain public research material","Эти вкладки содержат общедоступные материалы"))}
            Text(compareTr("已采集 ${comparePages.size} 页 · 失败 ${compareFailures.size} 项","Captured ${comparePages.size} · Failed ${compareFailures.size}","Собрано ${comparePages.size} · Ошибок ${compareFailures.size}"))
            androidx.compose.material3.TextButton({collectResearch(false)},enabled=!compareBusy && publicConfirmed) {Text(compareTr("只收集当前页，继续浏览","Collect this page and keep browsing","Собрать текущую страницу и продолжить"))}
            if(compareReport.isNotBlank())Text(compareReport)
            androidx.compose.material3.TextButton({comparePages=emptyList();compareFailures=emptyList();compareReport=""},enabled=!compareBusy) {Text(compareTr("清除研究摘录","Clear research","Очистить исследование"))}
        }},
        confirmButton={androidx.compose.material3.TextButton(enabled=!compareBusy && publicConfirmed,onClick={collectResearch(true)}) {Text(compareTr("研究已打开的 ${st.tabs.size} 页","Research ${st.tabs.size} open tabs","Исследовать ${st.tabs.size} вкладок"))}},
        dismissButton={androidx.compose.material3.TextButton(enabled=!compareBusy && compareReport.isNotBlank(),onClick={
            if(sameComparisonOwner()) {val report=compareReport;compareBusy=true;scope.launch {
                try {val file=withContext(Dispatchers.IO){check(sameComparisonOwner());fileAssistant.saveBytes("docs",compareTr("多页面研究","Page research","Исследование страниц"),"txt",report.toByteArray(),"text/plain","User-confirmed open pages; local comparison",false)}
                    if(sameComparisonOwner())onNotify(compareTr("已保存到成果中心","Saved to results","Сохранено в результатах")+" · "+file.name)
                } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                catch(_:Exception){onNotify(compareTr("保存失败","Save failed","Ошибка сохранения"))}
                finally{compareBusy=false}
            }}
        }){Text(compareTr("保存研究报告","Save research report","Сохранить отчет"))}}
    )
    var urlDraft by remember { mutableStateOf(st.url) }
    var urlFieldFocused by remember { mutableStateOf(false) }
    var commandBarOpen by remember { mutableStateOf(false) }
    var commandDraft by remember { mutableStateOf("") }
    var tabStripVisible by remember { mutableStateOf(false) }

    LaunchedEffect(st.url, urlFieldFocused) {
        if (!urlFieldFocused) {
            urlDraft = st.url
        }
    }
    LaunchedEffect(st.tabs.size) {
        if (st.tabs.size > 1) tabStripVisible = true
    }
    LaunchedEffect(controller, onNotify) {
        controller.notifyCallback = onNotify
    }

    val cream = Color(0xFFFFF8EC)
    val ink = Color(0xFF17141F)
    val lacquer = Color(0xFF0B0B12)
    val gilt = Color(0xFFFFC83D)
    val amber = Color(0xFFF59E0B)
    val vermilion = Color(0xFFFF4B33)
    val mint = Color(0xFF16B39E)

    BackHandler(enabled = st.visible) {
        when {
            st.agentRunning && !st.humanTakeover -> {
                controller.pauseForHumanTakeover("已暂停 Sol 自动操控，现在由你接管")
                onNotify(ai.sol.next.i18n.SolLabels.show("✋ 已暂停 Sol 自动操控，操作完点「交回 AI 续跑」"))
            }
            commandBarOpen -> commandBarOpen = false
            controller.activeWebView?.canGoBack() == true -> controller.activeWebView?.goBack()
            else -> controller.close()
        }
    }

    Surface(
        color = cream,
        modifier = modifier.fillMaxSize().zIndex(20f),
    ) {
        Column(modifier = Modifier.fillMaxSize().background(cream).statusBarsPadding().navigationBarsPadding()) {
            // 1. Top address & Desktop/Mobile UA switch bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cream)
                    .zIndex(2f)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BrowserPill("✕", bg = Color.White, fg = ink, horizontalPadding = 9.dp) { controller.close() }
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.3.dp, ink),
                    modifier = Modifier.weight(1f).height(38.dp),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicTextField(
                            value = urlDraft,
                            onValueChange = { urlDraft = it },
                            singleLine = true,
                            textStyle = TextStyle(color = ink, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            cursorBrush = SolidColor(vermilion),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                val next = SolInteractiveBrowserController.normalizeUrlForUa(
                                    SolInteractiveBrowserController.normalizeUrl(urlDraft),
                                    st.uaMode,
                                )
                                if (SolInteractiveBrowserController.isUrlAllowed(next)) {
                                    controller.activeWebView?.loadUrl(next)
                                } else {
                                    onNotify(ai.sol.next.i18n.SolLabels.show("已拦截不安全的协议或内网地址"))
                                }
                            }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { urlFieldFocused = it.isFocused },
                        )
                    }
                }
                // 1-tap Desktop / Mobile User-Agent Switcher!
                BrowserPill(
                    label = if (st.uaMode == SolInteractiveBrowserController.UaMode.DESKTOP) "💻电脑" else "📱手机",
                    bg = if (st.uaMode == SolInteractiveBrowserController.UaMode.DESKTOP) ink else Color.White,
                    fg = if (st.uaMode == SolInteractiveBrowserController.UaMode.DESKTOP) gilt else ink,
                    horizontalPadding = 8.dp,
                ) {
                    val nextMode = controller.toggleUaMode()
                    onNotify("已切换为「${nextMode.displayLabel} UA」并刷新页面")
                }
                BrowserPill("GO", bg = ink, fg = cream, horizontalPadding = 9.dp) {
                    val next = SolInteractiveBrowserController.normalizeUrlForUa(
                        SolInteractiveBrowserController.normalizeUrl(urlDraft),
                        st.uaMode,
                    )
                    if (SolInteractiveBrowserController.isUrlAllowed(next)) {
                        controller.activeWebView?.loadUrl(next)
                    } else {
                        onNotify(ai.sol.next.i18n.SolLabels.show("已拦截不安全的协议或内网地址"))
                    }
                }
            }

            // 2. Multi-Tab Strip (shown automatically with 2+ tabs or when toggled)
            if (tabStripVisible || st.tabs.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFF6EFE0))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    st.tabs.forEach { tab ->
                        val active = tab.id == st.activeTabId
                        Surface(
                            color = if (active) ink else Color.White,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, if (active) ink else ink.copy(alpha = 0.25f)),
                            modifier = Modifier
                                .height(28.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { controller.switchTab(tab.id) },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = tab.title.ifBlank { tab.url.substringAfter("://").take(14) },
                                    color = if (active) cream else ink,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 112.dp),
                                )
                                if (st.tabs.size > 1) {
                                    Text(
                                        text = "×",
                                        color = if (active) gilt else ink.copy(alpha = 0.65f),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier
                                            .clickable { controller.closeTab(tab.id) }
                                            .padding(horizontal = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (st.tabs.size < SolInteractiveBrowserController.MAX_TABS) {
                        Surface(
                            color = Color.White,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, ink.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable { controller.openNewTab(SolInteractiveBrowserController.DEFAULT_HOME_URL) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("+", color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // 3. Zero-Recomposition 120Hz GPU Progress Strip
            BrowserGpuProgressStrip(progressFlow = controller.progressFlow, accentColor = vermilion)

            // 4. Live AI / Human Alternating Takeover HUD
            if (st.agentRunning) {
                val isTakeover = st.humanTakeover
                Surface(
                    color = if (isTakeover) Color(0xFF1F1606) else lacquer,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.2.dp, if (isTakeover) amber else gilt.copy(alpha = 0.72f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .zIndex(3f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (isTakeover) amber else mint),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = st.agentStatus.ifBlank {
                                    if (isTakeover) "✋ 人工接管中（AI 已暂停）" else "⚡ Sol 正在极速操作浏览器"
                                },
                                color = cream,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (st.agentStepLabel.isNotBlank()) {
                                Text(
                                    text = st.agentStepLabel,
                                    color = if (isTakeover) Color(0xFFFDE68A) else gilt,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (isTakeover) {
                            Surface(
                                color = mint,
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable {
                                        val note = commandDraft.trim()
                                        commandDraft = ""
                                        commandBarOpen = false
                                        controller.handBackToAgent(note)
                                        onNotify(ai.sol.next.i18n.SolLabels.show("▶ 已交回 Sol，基于最新页面状态无缝续跑"))
                                    },
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("▶ 交回 AI"),
                                    color = ink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        } else {
                            Surface(
                                color = amber,
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable {
                                        controller.pauseForHumanTakeover("你已暂停 AI，现在可亲自操作页面")
                                        onNotify(ai.sol.next.i18n.SolLabels.show("✋ 已接管页面，完成后点「▶ 交回 AI」即可续跑"))
                                    },
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("✋ 接管"),
                                    color = ink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        Surface(
                            color = vermilion.copy(alpha = 0.9f),
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable {
                                    controller.requestAgentTakeover()
                                    onNotify(ai.sol.next.i18n.SolLabels.show("已停止 Sol 自动任务"))
                                },
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("停"),
                                color = cream,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            // 5. Live 120Hz Hardware-Accelerated Multi-Tab WebView Host
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds(),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            setBackgroundColor(android.graphics.Color.parseColor("#FFF8EC"))
                            controller.attachHostContainer(this, st.url)
                        }
                    },
                )
            }

            DisposableEffect(Unit) {
                onDispose {
                    controller.notifyCallback = null
                    controller.detachHostContainer()
                }
            }

            // 6. Inline AI Command / Post-Takeover Handoff Steering Bar (NEVER destroys live WebView!)
            if (commandBarOpen || (st.agentRunning && st.humanTakeover)) {
                Surface(
                    color = Color(0xFFF6EFE0),
                    border = BorderStroke(1.dp, ink.copy(alpha = 0.2f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (!st.agentRunning) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                androidx.compose.material3.OutlinedButton({compareOpen=true}) {Text(compareTr("多页研究","Research pages","Исследовать страницы"))}
                                listOf("存正文摘录" to false,"存首张表格 CSV" to true).forEach { (label,isTable) ->
                                    androidx.compose.material3.OutlinedButton({
                                        scope.launch {
                                            try { onNotify(controller.saveResearchPage(fileAssistant,isTable)) }
                                            catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
                                            catch(_:Exception) { onNotify(ai.sol.next.i18n.SolLabels.show("保存失败，请核对页面内容和可用空间")) }
                                        }
                                    }) { Text(label) }
                                }
                                listOf(
                                    "总结本页" to "在当前网页总结核心要点并列出关键信息",
                                    "提取链接" to "提取当前网页所有主要链接并整理给我",
                                    "提取表格" to "提取当前网页中的表格数据并整理",
                                    "切电脑版分析" to "切换到电脑版并分析当前页面核心内容",
                                ).forEach { (chipLabel, promptText) ->
                                    Surface(
                                        color = Color.White,
                                        shape = RoundedCornerShape(999.dp),
                                        border = BorderStroke(1.dp, ink.copy(alpha = 0.35f)),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .clickable {
                                                commandBarOpen = false
                                                val u = controller.activeWebView?.url.orEmpty().ifBlank { st.url }
                                                val t = controller.activeWebView?.title.orEmpty().ifBlank { st.title }
                                                if (onRunCommandOnPage != null) {
                                                    onRunCommandOnPage(promptText, u, t)
                                                } else {
                                                    onAskAgentOnPage(u, t)
                                                }
                                            },
                                    ) {
                                        Text(
                                            text = chipLabel,
                                            color = ink,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                color = Color.White,
                                shape = RoundedCornerShape(999.dp),
                                border = BorderStroke(1.2.dp, ink),
                                modifier = Modifier.weight(1f).height(36.dp),
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (commandDraft.isEmpty()) {
                                        Text(
                                            text = if (st.humanTakeover) {
                                                "可选补充交回指令（如：已登录，继续点击发布）…"
                                            } else {
                                                "让 Sol 在当前网页做什么？（不关闭页面）"
                                            },
                                            color = ink.copy(alpha = 0.45f),
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BasicTextField(
                                        value = commandDraft,
                                        onValueChange = { commandDraft = it },
                                        singleLine = true,
                                        textStyle = TextStyle(color = ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        cursorBrush = SolidColor(vermilion),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(onSend = {
                                            val cmd = commandDraft.trim()
                                            commandDraft = ""
                                            commandBarOpen = false
                                            if (st.agentRunning && st.humanTakeover) {
                                                controller.handBackToAgent(cmd)
                                                onNotify(ai.sol.next.i18n.SolLabels.show("▶ 已交回 Sol 继续执行"))
                                            } else {
                                                val u = controller.activeWebView?.url.orEmpty().ifBlank { st.url }
                                                val t = controller.activeWebView?.title.orEmpty().ifBlank { st.title }
                                                val effective = cmd.ifBlank { "总结当前页面「${t.ifBlank { u }}」核心内容" }
                                                if (onRunCommandOnPage != null) {
                                                    onRunCommandOnPage(effective, u, t)
                                                } else {
                                                    onAskAgentOnPage(u, t)
                                                }
                                            }
                                        }),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                            BrowserPill(
                                label = if (st.agentRunning && st.humanTakeover) "交回续跑" else "执行",
                                bg = if (st.agentRunning && st.humanTakeover) mint else ink,
                                fg = if (st.agentRunning && st.humanTakeover) ink else cream,
                                horizontalPadding = 11.dp,
                            ) {
                                val cmd = commandDraft.trim()
                                commandDraft = ""
                                commandBarOpen = false
                                if (st.agentRunning && st.humanTakeover) {
                                    controller.handBackToAgent(cmd)
                                    onNotify(ai.sol.next.i18n.SolLabels.show("▶ 已交回 Sol 继续执行"))
                                } else {
                                    val u = controller.activeWebView?.url.orEmpty().ifBlank { st.url }
                                    val t = controller.activeWebView?.title.orEmpty().ifBlank { st.title }
                                    val effective = cmd.ifBlank { "总结当前页面「${t.ifBlank { u }}」核心内容" }
                                    if (onRunCommandOnPage != null) {
                                        onRunCommandOnPage(effective, u, t)
                                    } else {
                                        onAskAgentOnPage(u, t)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 7. Bottom Mature Control Bar (Back/Fwd/Reload/Tabs/Refs/Shot/AI Handoff)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cream)
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrowserPill("←", bg = Color.White, fg = if (st.canGoBack) ink else ink.copy(alpha = 0.35f), horizontalPadding = 8.dp) {
                    if (controller.activeWebView?.canGoBack() == true) controller.activeWebView?.goBack()
                }
                BrowserPill("→", bg = Color.White, fg = if (st.canGoForward) ink else ink.copy(alpha = 0.35f), horizontalPadding = 8.dp) {
                    if (controller.activeWebView?.canGoForward() == true) controller.activeWebView?.goForward()
                }
                BrowserPill("↻", bg = Color.White, fg = ink, horizontalPadding = 8.dp) {
                    controller.activeWebView?.reload()
                }
                BrowserPill(
                    label = "页${st.tabs.size}",
                    bg = if (tabStripVisible) gilt.copy(alpha = 0.35f) else Color.White,
                    fg = ink,
                    horizontalPadding = 8.dp,
                ) {
                    tabStripVisible = !tabStripVisible
                }
                BrowserPill(
                    label = if (st.refOverlayOn) "编号开" else "编号",
                    bg = if (st.refOverlayOn) vermilion else Color.White,
                    fg = ink,
                    horizontalPadding = 8.dp,
                ) {
                    scope.launch {
                        val next = !st.refOverlayOn
                        controller.captureAntigravitySnapshot(showVisualBadges = next)
                        onNotify(if (next) "已标出页面可操作元素编号" else "已隐藏元素编号")
                    }
                }
                BrowserPill("截图", bg = mint, fg = ink, horizontalPadding = 8.dp) {
                    scope.launch {
                        val saved = controller.captureScreenshotToFiles(fileAssistant)
                        onNotify(saved?.let { "已保存到 ${it.displayLocation}" } ?: "截图失败")
                    }
                }
                BrowserPill(
                    label = when {
                        st.agentRunning && st.humanTakeover -> "▶ 交回"
                        st.agentRunning -> "✋ 接管"
                        commandBarOpen -> "收起"
                        else -> "交给 Sol"
                    },
                    bg = when {
                        st.agentRunning && st.humanTakeover -> mint
                        st.agentRunning -> amber
                        else -> ink
                    },
                    fg = if (st.agentRunning) ink else cream,
                    horizontalPadding = 9.dp,
                    modifier = Modifier.weight(1f),
                ) {
                    when {
                        st.agentRunning && st.humanTakeover -> {
                            val note = commandDraft.trim()
                            commandDraft = ""
                            commandBarOpen = false
                            controller.handBackToAgent(note)
                            onNotify(ai.sol.next.i18n.SolLabels.show("▶ 已交回 Sol 无缝续跑"))
                        }
                        st.agentRunning -> {
                            controller.pauseForHumanTakeover("你已暂停 AI，现在可亲自操作页面")
                            onNotify(ai.sol.next.i18n.SolLabels.show("✋ 已接管网页，操作完点「▶ 交回」续跑"))
                        }
                        else -> {
                            commandBarOpen = !commandBarOpen
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserPill(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    horizontalPadding: androidx.compose.ui.unit.Dp = 11.dp,
    onClick: () -> Unit,
) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.2.dp, Color(0xFF17141F)),
        modifier = modifier
            .height(35.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable { onClick() },
    ) {
        Box(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = fg,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
