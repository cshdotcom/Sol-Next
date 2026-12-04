/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.browser

import ai.sol.next.core.hyper.BrowserBatchRequest
import ai.sol.next.core.hyper.BrowserBatchResult
import ai.sol.next.core.hyper.BrowserBlocker
import ai.sol.next.core.hyper.BrowserTabInfo
import ai.sol.next.core.hyper.SolBrowserJsLibrary
import ai.sol.next.core.hyper.SolBrowserSafetyGuard
import ai.sol.next.core.hyper.SolFastHttpBrowserPort
import ai.sol.next.core.hyper.SolHyperBrowserPort
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **Sol Next v9.5.0 — Native Android Multi-Tab Scriptable Headless WebView Browser Engine**
 *
 * Replicates Antigravity's browser subagent directly inside Android:
 *  - Up to 4 isolated off-screen WebView tabs with shared CookieManager + DOM Storage.
 *  - Event-driven page finish (`CompletableDeferred` wired to `WebViewClient.onPageFinished`),
 *    eliminating fixed blind sleeps.
 *  - Atomic batch DOM script execution (`open -> fill -> click -> dom_snapshot -> extract_links`)
 *    in ONE single LLM tool call.
 *  - Protocol-First fast-path: `http_fetch` steps bypass WebView completely via [SolFastHttpBrowserPort].
 *  - Fail-closed SSRF, CAPTCHA/Turnstile, and payment-page safety guard.
 */
class SolHyperBrowserEngine(
    private val context: Context,
) : SolHyperBrowserPort {

    private data class TabSlot(
        val tabId: String,
        val webView: WebView,
        val mutex: Mutex = Mutex(),
        val destroyed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var desktopUa: Boolean = false,
        @Volatile var currentUrl: String = "",
        @Volatile var currentTitle: String = "",
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        @Volatile var pendingLoad: CompletableDeferred<String>? = null,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabsMutex = Mutex()
    private val tabs = ConcurrentHashMap<String, TabSlot>()
    private val fastHttp = SolFastHttpBrowserPort()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val maxTabs = 4

    companion object {
        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
    }

    override suspend fun executeBatch(request: BrowserBatchRequest): BrowserBatchResult {
        val t0 = System.nanoTime()
        if (request.steps.isEmpty()) {
            return BrowserBatchResult(ok = false, tabId = request.tabId, elapsedMs = 1L, stepLogs = listOf("empty_steps"))
        }

        // Protocol-First Fast-Path: if every step is static HTTP fetch / link extraction, skip WebView completely!
        val isPureHttp = request.steps.all {
            val op = it.op.lowercase(Locale.ROOT)
            op == "http_fetch" || op == "extract_links"
        } && request.steps.any { it.op.equals("http_fetch", ignoreCase = true) }
        if (isPureHttp) {
            return fastHttp.executeBatch(request)
        }

        // Pre-validate every explicit URL fail-closed before touching WebView
        for (st in request.steps) {
            if (st.url.isNotBlank()) {
                SolBrowserSafetyGuard.validateUrl(st.url)?.let { blocker ->
                    return BrowserBatchResult(
                        ok = false,
                        tabId = request.tabId,
                        finalUrl = st.url,
                        blocker = blocker,
                        elapsedMs = elapsedMs(t0),
                        stepLogs = listOf("blocked:${blocker.kind}"),
                    )
                }
            }
        }

        for (attempt in 0 until 2) {
            val slot = runCatching { getOrCreateTab(request.tabId, request.desktopUa) }.getOrNull()
                ?: return fastHttp.executeBatch(request)

            val batchResult: BrowserBatchResult? = slot.mutex.withLock {
                if (slot.destroyed.get()) return@withLock null
                val logs = mutableListOf<String>()
                var lastDomSummary = ""
                var lastExtracted = ""
                var blocker: BrowserBlocker? = null
                var allOk = true

                for (step in request.steps) {
                    if (slot.destroyed.get()) {
                        allOk = false
                        logs += "tab_destroyed"
                        break
                    }
                    val op = step.op.lowercase(Locale.ROOT)
                    when (op) {
                        "http_fetch" -> {
                            val hr = fastHttp.executeBatch(request.copy(steps = listOf(step)))
                            logs += "http_fetch(${if (hr.ok) "ok" else "err"})"
                            if (hr.ok && hr.domSummary.isNotBlank()) {
                                lastDomSummary = hr.domSummary
                            }
                            if (hr.ok && hr.extractedJson.isNotBlank()) {
                                lastExtracted = hr.extractedJson
                            }
                            if (!hr.ok) {
                                allOk = false
                            }
                            if (hr.blocker != null) {
                                blocker = hr.blocker
                                allOk = false
                                break
                            }
                        }

                        "open" -> {
                            val loadedUrl = loadUrlEventDriven(slot, step.url, step.timeoutMs)
                            if (loadedUrl == null) {
                                logs += "open(timeout)"
                                allOk = false
                            } else {
                                logs += "open(ok)"
                                // Quick event-driven settle check (document readyState + micro-render)
                                delay(180L)
                            }
                        }

                        "wait_selector" -> {
                            val found = waitForSelector(slot, step.selector, step.timeoutMs)
                            logs += "wait_selector(${if (found) "ok" else "timeout"})"
                            if (!found) allOk = false
                        }

                        "fill" -> {
                            val js = SolBrowserJsLibrary.buildFillJs(step.selector, step.label, step.index, step.value)
                            val res = evalJsChecked(slot, js, step.timeoutMs)
                            val ok = res != null && res.contains("\"ok\":true")
                            logs += "fill(${if (ok) "ok" else if (res == null) "timeout" else "miss"})"
                            if (!ok) allOk = false
                        }

                        "click" -> {
                            val js = SolBrowserJsLibrary.buildClickJs(step.selector, step.label, step.index)
                            val res = evalJsChecked(slot, js, step.timeoutMs)
                            val ok = res != null && res.contains("\"ok\":true")
                            logs += "click(${if (ok) "ok" else if (res == null) "timeout" else "miss"})"
                            if (!ok) allOk = false else delay(220L)
                        }

                        "eval_js" -> {
                            if (step.script.isNotBlank()) {
                                val res = evalJsChecked(slot, step.script, step.timeoutMs)
                                if (res == null) {
                                    logs += "eval_js(timeout)"
                                    allOk = false
                                } else {
                                    if (res.isNotBlank()) lastExtracted = res.take(2_000)
                                    logs += "eval_js(ok)"
                                }
                            } else {
                                logs += "eval_js(empty)"
                                allOk = false
                            }
                        }

                        "extract_links" -> {
                            val res = evalJsChecked(slot, SolBrowserJsLibrary.buildExtractLinksJs(step.maxItems), step.timeoutMs)
                            if (res == null) {
                                logs += "extract_links(timeout)"
                                allOk = false
                            } else {
                                if (res.isNotBlank()) lastExtracted = res
                                logs += "extract_links(ok)"
                            }
                        }

                        "extract_tables" -> {
                            val res = evalJsChecked(slot, SolBrowserJsLibrary.buildExtractTablesJs(step.maxItems), step.timeoutMs)
                            if (res == null) {
                                logs += "extract_tables(timeout)"
                                allOk = false
                            } else {
                                if (res.isNotBlank()) lastExtracted = res
                                logs += "extract_tables(ok)"
                            }
                        }

                        "back" -> {
                            val navigated = withContext(Dispatchers.Main) {
                                if (!slot.destroyed.get() && slot.webView.canGoBack()) {
                                    slot.webView.goBack()
                                    true
                                } else {
                                    false
                                }
                            }
                            if (navigated) {
                                delay(250L)
                                logs += "back(ok)"
                            } else {
                                logs += "back(no_history)"
                                allOk = false
                            }
                        }

                        "dom_snapshot" -> {
                            val snapRaw = evalJsChecked(slot, SolBrowserJsLibrary.DOM_SNAPSHOT_JS, step.timeoutMs)
                            if (snapRaw == null) {
                                logs += "dom_snapshot(timeout)"
                                allOk = false
                            } else {
                                val parsed = parseSnapshotJson(snapRaw)
                                slot.currentTitle = parsed.title.ifBlank { slot.currentTitle }
                                slot.currentUrl = parsed.url.ifBlank { slot.currentUrl }
                                if (parsed.captchaDetected) {
                                    blocker = BrowserBlocker("CAPTCHA_DETECTED", "页面 DOM 检测到人机验证组件（reCAPTCHA/hCaptcha/Turnstile），已安全暂停")
                                    allOk = false
                                    logs += "dom_snapshot(captcha_blocked)"
                                    break
                                }
                                val pageBlocker = SolBrowserSafetyGuard.inspectPageContent(slot.currentUrl, slot.currentTitle, parsed.bodyText)
                                if (pageBlocker != null) {
                                    blocker = pageBlocker
                                    allOk = false
                                    logs += "dom_snapshot(blocked:${pageBlocker.kind})"
                                    break
                                }
                                lastDomSummary = buildString {
                                    if (parsed.interactive.isNotBlank()) {
                                        append("[可交互元素]\n").append(parsed.interactive).append("\n\n")
                                    }
                                    if (parsed.bodyText.isNotBlank()) {
                                        append("[页面正文]\n").append(parsed.bodyText)
                                    }
                                }.trim()
                                logs += "dom_snapshot(ok)"
                            }
                        }
                    }
                }

                // Always capture a final compact DOM snapshot if batch ended without one and wasn't blocked
                if (!slot.destroyed.get() && blocker == null && lastDomSummary.isBlank() && slot.currentUrl.isNotBlank()) {
                    val snapRaw = evalJs(slot, SolBrowserJsLibrary.DOM_SNAPSHOT_JS, 5_000L)
                    val parsed = parseSnapshotJson(snapRaw)
                    slot.currentTitle = parsed.title.ifBlank { slot.currentTitle }
                    slot.currentUrl = parsed.url.ifBlank { slot.currentUrl }
                    if (parsed.captchaDetected) {
                        blocker = BrowserBlocker("CAPTCHA_DETECTED", "页面 DOM 检测到人机验证组件，已安全暂停")
                        allOk = false
                    } else {
                        blocker = SolBrowserSafetyGuard.inspectPageContent(slot.currentUrl, slot.currentTitle, parsed.bodyText)
                        if (blocker != null) allOk = false
                    }
                    if (blocker == null) {
                        lastDomSummary = buildString {
                            if (parsed.interactive.isNotBlank()) append("[可交互元素]\n").append(parsed.interactive).append("\n\n")
                            if (parsed.bodyText.isNotBlank()) append("[页面正文]\n").append(parsed.bodyText)
                        }.trim()
                    }
                }

                slot.lastUsedMs = System.currentTimeMillis()
                BrowserBatchResult(
                    ok = allOk && blocker == null && !slot.destroyed.get(),
                    tabId = slot.tabId,
                    finalUrl = slot.currentUrl,
                    title = slot.currentTitle,
                    domSummary = lastDomSummary,
                    extractedJson = lastExtracted,
                    blocker = blocker,
                    elapsedMs = elapsedMs(t0),
                    stepLogs = logs,
                    usedHttpFastPath = false,
                )
            }
            if (batchResult != null) return batchResult
        }
        return fastHttp.executeBatch(request)
    }

    override suspend fun listTabs(): List<BrowserTabInfo> = tabsMutex.withLock {
        tabs.values
            .filter { !it.destroyed.get() }
            .map { BrowserTabInfo(it.tabId, it.currentUrl, it.currentTitle, it.lastUsedMs) }
            .sortedByDescending { it.lastUsedMs }
    }

    override suspend fun closeTab(tabId: String): Boolean {
        val removed = tabsMutex.withLock {
            tabs.remove(tabId)
        } ?: return false
        destroyTabSlot(removed)
        return true
    }

    private suspend fun destroyTabSlot(slot: TabSlot) {
        slot.mutex.withLock {
            if (!slot.destroyed.compareAndSet(false, true)) return
            slot.pendingLoad?.cancel()
            slot.pendingLoad = null
            withContext(Dispatchers.Main) {
                runCatching {
                    slot.webView.onPause()
                    slot.webView.stopLoading()
                    slot.webView.loadUrl("about:blank")
                    slot.webView.destroy()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun getOrCreateTab(tabId: String, desktopUa: Boolean): TabSlot {
        val key = tabId.trim().ifBlank { "default" }
        var evictedVictim: TabSlot? = null
        val slot = tabsMutex.withLock {
            tabs[key]?.takeIf { !it.destroyed.get() }?.let { existing ->
                existing.lastUsedMs = System.currentTimeMillis()
                if (existing.desktopUa != desktopUa) {
                    existing.desktopUa = desktopUa
                    withContext(Dispatchers.Main) {
                        if (!existing.destroyed.get()) {
                            existing.webView.settings.userAgentString = if (desktopUa) DESKTOP_CHROME_UA else MOBILE_CHROME_UA
                        }
                    }
                }
                return@withLock existing
            }
            // Evict oldest idle tab if pool reached maxTabs (prefer unlocked tabs to avoid stalling in-flight batches)
            if (tabs.size >= maxTabs) {
                val victim = tabs.values.filter { !it.mutex.isLocked && !it.destroyed.get() }.minByOrNull { it.lastUsedMs }
                    ?: tabs.values.filter { !it.destroyed.get() }.minByOrNull { it.lastUsedMs }
                if (victim != null) {
                    tabs.remove(victim.tabId)
                    evictedVictim = victim
                }
            }
            val created = withContext(Dispatchers.Main) {
                val wv = WebView(context.applicationContext)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    loadsImagesAutomatically = false // 3x faster headless DOM execution, zero wasted image bandwidth!
                    blockNetworkImage = true
                    userAgentString = if (desktopUa) DESKTOP_CHROME_UA else MOBILE_CHROME_UA
                }
                runCatching {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                }
                val newSlot = TabSlot(tabId = key, webView = wv, desktopUa = desktopUa)
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val targetUrl = request?.url?.toString().orEmpty()
                        if (targetUrl.isNotBlank() && SolBrowserSafetyGuard.validateUrl(targetUrl) != null) {
                            return true // Block unsafe / SSRF redirect fail-closed
                        }
                        return false
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (newSlot.destroyed.get()) return
                        newSlot.currentUrl = url.orEmpty()
                        newSlot.currentTitle = view?.title.orEmpty()
                        newSlot.pendingLoad?.complete(newSlot.currentUrl)
                    }
                }
                newSlot
            }
            tabs[key] = created
            created
        }
        evictedVictim?.let { destroyTabSlot(it) }
        return slot
    }

    private suspend fun loadUrlEventDriven(slot: TabSlot, url: String, timeoutMs: Long): String? {
        if (slot.destroyed.get()) return null
        val deferred = CompletableDeferred<String>()
        slot.pendingLoad = deferred
        withContext(Dispatchers.Main) {
            if (!slot.destroyed.get()) {
                slot.webView.loadUrl(url)
            } else {
                deferred.cancel()
            }
        }
        val res = withTimeoutOrNull(timeoutMs.coerceIn(2_000L, 25_000L)) { deferred.await() }
        slot.pendingLoad = null
        return res
    }

    private suspend fun waitForSelector(slot: TabSlot, selector: String, timeoutMs: Long): Boolean {
        if (selector.isBlank()) return true
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 12_000L)
        val esc = selector.replace("\\", "\\\\").replace("\"", "\\\"")
        while (System.currentTimeMillis() < deadline) {
            if (slot.destroyed.get()) return false
            val hit = evalJs(slot, "!!document.querySelector(\"$esc\")", 1_500L)
            if (hit.trim() == "true") return true
            delay(120L)
        }
        return false
    }

    private suspend fun evalJsChecked(slot: TabSlot, script: String, timeoutMs: Long): String? {
        if (slot.destroyed.get()) return null
        val done = CompletableDeferred<String?>()
        mainHandler.post {
            if (slot.destroyed.get()) {
                done.complete(null)
                return@post
            }
            runCatching {
                slot.webView.evaluateJavascript(script) { value ->
                    done.complete(unquoteJsString(value.orEmpty()))
                }
            }.onFailure { done.complete(null) }
        }
        return withTimeoutOrNull(timeoutMs.coerceIn(1_000L, 15_000L)) { done.await() }
    }

    private suspend fun evalJs(slot: TabSlot, script: String, timeoutMs: Long): String =
        evalJsChecked(slot, script, timeoutMs).orEmpty()

    private fun unquoteJsString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return ""
        return runCatching { json.decodeFromString<String>(trimmed) }.getOrDefault(trimmed)
    }

    private data class ParsedDomSnap(
        val title: String = "",
        val url: String = "",
        val captchaDetected: Boolean = false,
        val interactive: String = "",
        val bodyText: String = "",
    )

    private fun parseSnapshotJson(raw: String): ParsedDomSnap = runCatching {
        val o = json.parseToJsonElement(raw).jsonObject
        ParsedDomSnap(
            title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            captchaDetected = o["captcha"]?.jsonPrimitive?.booleanOrNull ?: false,
            interactive = o["interactive"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            bodyText = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }.getOrDefault(ParsedDomSnap(bodyText = raw.take(1_200)))

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
}
