/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

/**
 * Interactive Built-in Browser Controller with **Antigravity-Speed DOM Element-Ref Control**:
 * - Instant structured DOM ref snapshot (`[1]..[60]` clickable/input nodes + readable page excerpt) in <25ms.
 * - Multi-action batch primitives (`openAndWait`, `typeRef` with React/Vue setter + Enter submit,
 *   `clickRef` with glowing Vermilion click ripple, `clickByText` / `first_result`, `scrollBy`,
 *   `waitForPageSettle`, `extractReadableText`, `captureScreenshotToFiles` -> **Sol File Assistant**).
 * - Live Black-Lacquer + Gilt Autonomous Agent HUD (`setAgentHud`) with 1-tap `接管` instant takeover.
 */
class SolInteractiveBrowserController {
    data class BrowserState(
        val visible: Boolean = false,
        val url: String = "https://www.bing.com",
        val title: String = "内置浏览器",
        val loadingProgress: Int = 0,
        val refOverlayOn: Boolean = false,
        val lastSnapshot: String = "",
        val agentRunning: Boolean = false,
        val agentStatus: String = "",
        val agentStepLabel: String = "",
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

    @Volatile
    internal var activeWebView: WebView? = null

    @Volatile
    private var pendingPageLoad: CompletableDeferred<Unit>? = null

    @Volatile
    var agentCancelRequested: Boolean = false

    private val agentRunGen = java.util.concurrent.atomic.AtomicLong(0L)

    fun beginAgentRunGeneration(): Long {
        agentCancelRequested = false
        return agentRunGen.incrementAndGet()
    }

    fun currentAgentRunGeneration(): Long = agentRunGen.get()

    fun isAgentRunCurrent(generation: Long): Boolean =
        generation > 0L && !agentCancelRequested && agentRunGen.get() == generation

    fun open(url: String = "") {
        val candidate = normalizeUrl(url.ifBlank { _state.value.url })
        val target = if (isUrlAllowed(candidate)) candidate else "https://www.bing.com"
        _state.value = _state.value.copy(visible = true, url = target, loadingProgress = 5)
        activeWebView?.post { activeWebView?.loadUrl(target) }
    }

    fun close() {
        agentCancelRequested = true
        agentRunGen.incrementAndGet()
        activeWebView?.post {
            runCatching {
                activeWebView?.onPause()
                activeWebView?.stopLoading()
                activeWebView?.loadUrl("about:blank")
            }
        }
        _state.value = _state.value.copy(visible = false, agentRunning = false, agentStatus = "", agentStepLabel = "")
    }

    fun setAgentHud(running: Boolean, status: String = "", stepLabel: String = "") {
        _state.value = _state.value.copy(
            agentRunning = running,
            agentStatus = status,
            agentStepLabel = stepLabel,
        )
    }

    fun requestAgentTakeover() {
        agentCancelRequested = true
        agentRunGen.incrementAndGet()
        _state.value = _state.value.copy(
            agentRunning = false,
            agentStatus = "",
            agentStepLabel = "",
        )
    }

    internal fun onMetaUpdate(url: String, title: String, progress: Int) {
        _state.value = _state.value.copy(
            url = url.ifBlank { _state.value.url },
            title = title.ifBlank { _state.value.title },
            loadingProgress = progress,
        )
        if (progress >= 95) {
            pendingPageLoad?.complete(Unit)
        }
    }

    internal fun onPageLoadDone(url: String, title: String) {
        onMetaUpdate(url, title, 100)
        pendingPageLoad?.complete(Unit)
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
        val target = normalizeUrl(url)
        if (!isUrlAllowed(target)) return false
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        _state.value = _state.value.copy(visible = true, url = target, loadingProgress = 5)
        if (!waitForWebViewReady(2500L)) return false
        withContext(Dispatchers.Main) {
            val wv = activeWebView ?: return@withContext
            val cur = wv.url.orEmpty()
            if (cur != target) {
                wv.loadUrl(target)
            } else if (_state.value.loadingProgress >= 95) {
                loadGate.complete(Unit)
            }
        }
        withTimeoutOrNull(timeoutMs) { loadGate.await() }
        delay(160L) // Brief DOM settle for JS frameworks
        return true
    }

    /** Waits briefly if a click/submit triggered navigation, otherwise resolves in ~140ms. */
    suspend fun waitForPageSettle(timeoutMs: Long = 2600L) {
        delay(140L)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (_state.value.loadingProgress in 1..92 && System.currentTimeMillis() < deadline) {
            delay(80L)
        }
        delay(120L)
    }

    suspend fun evaluateJs(script: String): String = withContext(Dispatchers.Main) {
        val wv = activeWebView ?: return@withContext ""
        val def = CompletableDeferred<String>()
        wv.evaluateJavascript(script) { value -> def.complete(value ?: "") }
        withTimeoutOrNull(6_000L) { def.await() }.orEmpty()
    }

    /** Properly unquotes Android WebView evaluateJavascript JSON string literals. */
    private fun unquoteJsResult(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return ""
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching { domJson.decodeFromString<String>(trimmed) }.getOrDefault(trimmed)
        }
        return trimmed
    }

    /** Single <25ms JS pass: tags visible interactive elements `[1]..[60]` AND extracts clean main text excerpt. */
    suspend fun captureFastDomContext(showVisualBadges: Boolean = true): FastDomContext {
        _state.value = _state.value.copy(refOverlayOn = showVisualBadges)
        val raw = evaluateJs(buildRefTaggerJs(showVisualBadges))
        val unquoted = unquoteJsResult(raw)
        _state.value = _state.value.copy(lastSnapshot = unquoted)
        return runCatching {
            domJson.decodeFromString(FastDomContext.serializer(), unquoted)
        }.getOrElse {
            FastDomContext(url = _state.value.url, title = _state.value.title)
        }
    }

    /** Tags every visible clickable/input element with `[1]..[N]` badges and returns structured snapshot JSON. */
    suspend fun captureAntigravitySnapshot(showVisualBadges: Boolean = true): String {
        _state.value = _state.value.copy(refOverlayOn = showVisualBadges)
        val raw = evaluateJs(buildRefTaggerJs(showVisualBadges))
        val clean = unquoteJsResult(raw)
        _state.value = _state.value.copy(lastSnapshot = clean)
        return clean
    }

    suspend fun clickRef(refIndex: Int): Boolean {
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        val out = evaluateJs(
            """(function(){
              var el = document.querySelector('[data-sol-ref="$refIndex"]');
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              var r = el.getBoundingClientRect();
              var pulse = document.createElement('div');
              pulse.style.cssText = 'position:fixed;left:'+(r.left+r.width/2-18)+'px;top:'+(r.top+r.height/2-18)+'px;width:36px;height:36px;border-radius:999px;border:3px solid #FF4B33;background:rgba(255,75,51,.22);z-index:2147483647;pointer-events:none;transition:transform .38s ease,opacity .38s ease;';
              document.body.appendChild(pulse);
              requestAnimationFrame(function(){ pulse.style.transform='scale(1.65)'; pulse.style.opacity='0'; });
              setTimeout(function(){ pulse.remove(); }, 420);
              el.click();
              return true;
            })();""",
        )
        return out.contains("true")
    }

    /** React/Vue-safe native setter typing + optional Enter/form submit. */
    suspend fun typeRef(refIndex: Int, text: String, submit: Boolean = false): Boolean {
        val safe = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", "\\n")
        val out = evaluateJs(
            """(function(){
              var el = document.querySelector('[data-sol-ref="$refIndex"]');
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              el.focus();
              var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
              var desc = Object.getOwnPropertyDescriptor(proto, 'value');
              if(desc && desc.set) { desc.set.call(el, "$safe"); } else { el.value = "$safe"; }
              el.dispatchEvent(new Event('input', {bubbles:true}));
              el.dispatchEvent(new Event('change', {bubbles:true}));
              if(${if (submit) "true" else "false"}){
                var kd = new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true});
                var ku = new KeyboardEvent('keyup', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true});
                el.dispatchEvent(kd);
                el.dispatchEvent(ku);
                if(el.form){
                  if(typeof el.form.requestSubmit === 'function') { try{ el.form.requestSubmit(); }catch(e){ el.form.submit(); } }
                  else { el.form.submit(); }
                } else {
                  var btn = document.querySelector('button[type="submit"],input[type="submit"],button[aria-label*="Search"],button[aria-label*="搜索"]');
                  if(btn) btn.click();
                }
              }
              return true;
            })();""",
        )
        return out.contains("true")
    }

    /** Explicitly submits the form/input at [refIndex] (or triggers Enter / form submit). */
    suspend fun submitRef(refIndex: Int): Boolean {
        val loadGate = CompletableDeferred<Unit>()
        pendingPageLoad = loadGate
        val out = evaluateJs(
            """(function(){
              var el = ${if (refIndex > 0) "document.querySelector('[data-sol-ref=\"$refIndex\"]')" else "document.activeElement"};
              if(!el) return false;
              el.scrollIntoView({block:'center',behavior:'instant'});
              if(el.tagName === 'BUTTON' || (el.tagName === 'INPUT' && (el.type === 'submit' || el.type === 'button'))){
                el.click();
                return true;
              }
              el.focus();
              var kd = new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true});
              var ku = new KeyboardEvent('keyup', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true});
              el.dispatchEvent(kd);
              el.dispatchEvent(ku);
              if(el.form){
                if(typeof el.form.requestSubmit === 'function') { try{ el.form.requestSubmit(); }catch(e){ el.form.submit(); } }
                else { el.form.submit(); }
                return true;
              }
              var btn = document.querySelector('button[type="submit"],input[type="submit"],button[aria-label*="Search"],button[aria-label*="搜索"]');
              if(btn){ btn.click(); return true; }
              return true;
            })();""",
        )
        return out.contains("true")
    }

    /** Clicks the best visible link/button matching [query], or smart first main result when `query == "first_result"`. */
    suspend fun clickByText(query: String): String {
        val safe = query.trim().replace("\\", "\\\\").replace("\"", "\\\"")
        val raw = evaluateJs(
            """(function(){
              var q = "$safe".toLowerCase();
              var cands = Array.from(document.querySelectorAll('a[href],button,[role="button"],h2 a,h3 a'));
              function vis(el){ var r=el.getBoundingClientRect(); return r.width>=16 && r.height>=12 && r.bottom>0 && r.top<window.innerHeight*1.6; }
              var pick = null;
              if(q === 'first_result'){
                var res = Array.from(document.querySelectorAll('main h2 a, main h3 a, #b_results h2 a, .b_algo h2 a, #content_left h3 a, article a[href], h2 a[href], h3 a[href]')).filter(vis);
                pick = res.find(function(a){ return (a.innerText||'').trim().length >= 4 && !/^javascript:/i.test(a.href||''); }) || cands.find(function(a){ return vis(a) && (a.innerText||'').trim().length >= 12 && (a.href||'').indexOf('http')===0; });
              } else {
                pick = cands.find(function(el){ return vis(el) && ((el.innerText||el.getAttribute('aria-label')||'').toLowerCase().indexOf(q) >= 0); });
              }
              if(!pick) return '';
              pick.scrollIntoView({block:'center',behavior:'instant'});
              var lbl = (pick.innerText || pick.getAttribute('aria-label') || pick.href || '').trim().replace(/\s+/g,' ').slice(0,64);
              pick.click();
              return lbl;
            })();""",
        )
        return unquoteJsResult(raw)
    }

    /** Extracts crisp readable text + top result titles/links directly from DOM in <15ms. */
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

    suspend fun captureScreenshotToFiles(fileAssistant: SolFileAssistantManager): SolFileAssistantManager.SolFileEntry? {
        // Give Chromium compositor a brief frame after navigation so we never capture an un-painted blank surface
        delay(380L)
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
        fun normalizeUrl(raw: String): String {
            val t = raw.trim()
            if (t.isBlank()) return "https://www.bing.com"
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
            val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (scheme != "http" && scheme != "https") return false
            val rawHost = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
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

        private fun buildRefTaggerJs(showBadges: Boolean): String = """
            (function(){
              document.querySelectorAll('.sol-ref-badge').forEach(function(n){ n.remove(); });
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
              var nodes = Array.from(document.querySelectorAll('a[href],button,input,textarea,select,[role="button"],[onclick]'));
              var items = [];
              var idx = 0;
              nodes.forEach(function(el){
                if(el.type === 'hidden') return;
                var r = el.getBoundingClientRect();
                if(r.width < 10 || r.height < 10 || r.bottom < 0 || r.top > window.innerHeight * 1.45) return;
                idx++;
                if(idx > 60) return;
                el.setAttribute('data-sol-ref', String(idx));
                var label = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || el.value || el.tagName).trim().replace(/\s+/g,' ').slice(0,56);
                items.push({
                  ref: idx,
                  tag: el.tagName.toLowerCase(),
                  type: (el.type || '').toLowerCase(),
                  label: label,
                  href: (el.href || '').slice(0,140),
                  value: (el.tagName==='INPUT'||el.tagName==='TEXTAREA') ? String(el.value||'').slice(0,48) : ''
                });
                if(${if (showBadges) "true" else "false"}){
                  var b = document.createElement('span');
                  b.className = 'sol-ref-badge';
                  b.textContent = String(idx);
                  var fixed = isFixedAncestor(el);
                  var leftPx = fixed ? Math.max(2, Math.round(r.left)) : Math.max(2, Math.round(r.left + (window.scrollX || 0)));
                  var topPx = fixed ? Math.max(2, Math.round(r.top)) : Math.max(2, Math.round(r.top + (window.scrollY || 0)));
                  b.style.cssText = 'position:'+(fixed?'fixed':'absolute')+';left:'+leftPx+'px;top:'+topPx+'px;z-index:2147483647;background:#FF4B33;color:#FFF8EC;font:700 10px/1 sans-serif;padding:2px 5px;border-radius:999px;border:1px solid #17141F;pointer-events:none;box-shadow:1px 2px 0 rgba(0,0,0,.32);';
                  document.body.appendChild(b);
                }
              });
              var root = document.querySelector('main, article, #b_results, #content_left, [role="main"]') || document.body;
              var excerpt = '';
              if(root){
                var cl = root.cloneNode(true);
                cl.querySelectorAll('script,style,noscript,svg,.sol-ref-badge').forEach(function(n){ n.remove(); });
                excerpt = (cl.innerText || '').replace(/[ \t]+/g,' ').replace(/\n{3,}/g,'\n\n').trim().slice(0, 2200);
              }
              return JSON.stringify({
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

/**
 * Full-screen French-Editorial Interactive Built-in Browser Overlay (Cream `#FFF8EC`, Ink `#17141F`,
 * Vermilion `#FF4B33` ref-control toggle, Mint `#16B39E` screenshot -> Sol File Assistant,
 * and Black Lacquer `#0B0B12` + Gilt `#FFC83D` live Autonomous Agent HUD).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SolInteractiveBrowserOverlay(
    controller: SolInteractiveBrowserController,
    fileAssistant: SolFileAssistantManager,
    onAskAgentOnPage: (url: String, title: String) -> Unit,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val st = remember { mutableStateOf(controller.state.value) }
    LaunchedEffect(controller) {
        controller.state.collect { st.value = it }
    }
    if (!st.value.visible) return

    val scope = rememberCoroutineScope()
    var urlDraft by remember { mutableStateOf(st.value.url) }
    var urlFieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(st.value.url, urlFieldFocused) {
        if (!urlFieldFocused) {
            urlDraft = st.value.url
        }
    }
    var progress by remember { mutableIntStateOf(0) }
    var wvRef by remember { mutableStateOf<WebView?>(null) }

    val cream = Color(0xFFFFF8EC)
    val ink = Color(0xFF17141F)
    val lacquer = Color(0xFF0B0B12)
    val gilt = Color(0xFFFFC83D)
    val vermilion = Color(0xFFFF4B33)
    val mint = Color(0xFF16B39E)

    BackHandler(enabled = st.value.visible) {
        if (st.value.agentRunning) {
            controller.requestAgentTakeover()
            onNotify("已暂停 Sol 自动操控，现在由你接管")
        } else if (wvRef?.canGoBack() == true) {
            wvRef?.goBack()
        } else {
            controller.close()
        }
    }

    Surface(
        color = cream,
        modifier = modifier.fillMaxSize().zIndex(20f),
    ) {
        Column(modifier = Modifier.fillMaxSize().background(cream).statusBarsPadding().navigationBarsPadding()) {
            // Top French-editorial browser address & action bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cream)
                    .zIndex(2f)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BrowserPill("✕", bg = Color.White, fg = ink) { controller.close() }
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.5.dp, ink),
                    modifier = Modifier.weight(1f).height(40.dp),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicTextField(
                            value = urlDraft,
                            onValueChange = { urlDraft = it },
                            singleLine = true,
                            textStyle = TextStyle(color = ink, fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                            cursorBrush = SolidColor(vermilion),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                val next = SolInteractiveBrowserController.normalizeUrl(urlDraft)
                                if (SolInteractiveBrowserController.isUrlAllowed(next)) {
                                    wvRef?.loadUrl(next)
                                } else {
                                    onNotify("已拦截不安全的协议或内网地址")
                                }
                            }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { urlFieldFocused = it.isFocused },
                        )
                    }
                }
                BrowserPill("GO", bg = ink, fg = cream) {
                    val next = SolInteractiveBrowserController.normalizeUrl(urlDraft)
                    if (SolInteractiveBrowserController.isUrlAllowed(next)) {
                        wvRef?.loadUrl(next)
                    } else {
                        onNotify("已拦截不安全的协议或内网地址")
                    }
                }
            }

            if (progress in 1..99) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress / 100f)
                        .height(3.dp)
                        .background(vermilion),
                )
            }

            // Live Black-Lacquer + Gilt Autonomous Agent HUD when Sol is operating the browser
            if (st.value.agentRunning) {
                Surface(
                    color = lacquer,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, gilt.copy(alpha = 0.72f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .zIndex(3f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(mint),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = st.value.agentStatus.ifBlank { "⚡ Sol 正在极速操作浏览器" },
                                color = cream,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (st.value.agentStepLabel.isNotBlank()) {
                                Text(
                                    text = st.value.agentStepLabel,
                                    color = gilt,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Surface(
                            color = vermilion,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable {
                                    controller.requestAgentTakeover()
                                    onNotify("已交还给你亲自操作")
                                },
                        ) {
                            Text(
                                text = "接管",
                                color = ink,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            // Live WebView Canvas (strictly clipped inside weight(1f) bounds so it never overlaps top bar)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds(),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            setBackgroundColor(android.graphics.Color.parseColor("#FFF8EC"))
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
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
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                    controller.onMetaUpdate(view?.url.orEmpty(), view?.title.orEmpty(), newProgress)
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val target = request?.url?.toString().orEmpty()
                                    if (target.isNotBlank() && !SolInteractiveBrowserController.isUrlAllowed(target)) {
                                        onNotify("已拦截受限协议或内网地址访问")
                                        return true
                                    }
                                    return false
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    controller.onPageLoadDone(url.orEmpty(), view?.title.orEmpty())
                                    if (!urlFieldFocused && !url.isNullOrBlank() && url != "about:blank") {
                                        urlDraft = url
                                    }
                                }
                            }
                            controller.activeWebView = this
                            wvRef = this
                            val initialUrl = st.value.url.takeIf { SolInteractiveBrowserController.isUrlAllowed(it) }
                                ?: "https://www.bing.com"
                            loadUrl(initialUrl)
                        }
                    },
                )
            }

            DisposableEffect(Unit) {
                onDispose {
                    val wv = wvRef ?: controller.activeWebView
                    controller.activeWebView = null
                    wvRef = null
                    runCatching {
                        wv?.onPause()
                        wv?.stopLoading()
                        wv?.loadUrl("about:blank")
                        wv?.clearHistory()
                        (wv?.parent as? ViewGroup)?.removeView(wv)
                        wv?.destroy()
                    }
                }
            }

            // Bottom Antigravity-style Control Bar (compact spacing so "交给 Sol" never clips on 360dp screens)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cream)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrowserPill("←", bg = Color.White, fg = ink, horizontalPadding = 8.dp) { if (wvRef?.canGoBack() == true) wvRef?.goBack() }
                BrowserPill("→", bg = Color.White, fg = ink, horizontalPadding = 8.dp) { if (wvRef?.canGoForward() == true) wvRef?.goForward() }
                BrowserPill("↻", bg = Color.White, fg = ink, horizontalPadding = 8.dp) { wvRef?.reload() }
                BrowserPill(
                    label = if (st.value.refOverlayOn) "编号开" else "编号",
                    bg = if (st.value.refOverlayOn) vermilion else Color.White,
                    fg = ink,
                    horizontalPadding = 9.dp,
                ) {
                    scope.launch {
                        val next = !st.value.refOverlayOn
                        controller.captureAntigravitySnapshot(showVisualBadges = next)
                        onNotify(if (next) "已标出页面可操作元素编号" else "已隐藏元素编号")
                    }
                }
                BrowserPill("截图", bg = mint, fg = ink, horizontalPadding = 9.dp) {
                    scope.launch {
                        val saved = controller.captureScreenshotToFiles(fileAssistant)
                        onNotify(saved?.let { "已保存到 ${it.displayLocation}" } ?: "截图失败")
                    }
                }
                BrowserPill("交给 Sol", bg = ink, fg = cream, horizontalPadding = 10.dp, modifier = Modifier.weight(1f)) {
                    val u = wvRef?.url.orEmpty().ifBlank { st.value.url }
                    val t = wvRef?.title.orEmpty().ifBlank { st.value.title }
                    onAskAgentOnPage(u, t)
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
            .height(36.dp)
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
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
