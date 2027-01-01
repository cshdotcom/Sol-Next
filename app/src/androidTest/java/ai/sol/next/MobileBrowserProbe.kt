// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.canvas.MobileTabs
import ai.sol.next.canvas.SolCanvasActivity
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Component test only. No sign-in, permission grants, agent requests or form submission. */
class MobileBrowserProbe : Instrumentation() {
    private var enabled = false
    private var dockOverlay = false
    private var dockIme = false
    private var fpsOptions: Bundle? = null
    private var computerUse = false
    private var ccSwitchPhase: String? = null
    private var reloadOnly = false
    private var localProxy: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        dockIme = arguments?.getString("dockOverlay") == "ime"
        dockOverlay = dockIme || arguments?.getString("dockOverlay") == "true"
        if (dockOverlay) { start(); return }
        if (arguments?.getString("sharedFps") == "true") {
            fpsOptions = Bundle(arguments)
            start()
            return
        }
        reloadOnly = arguments?.getString("browserReload") == "true"
        localProxy = arguments?.getString("testProxyPort")
        ccSwitchPhase = arguments?.getString("ccSwitchUpgrade")
        computerUse = arguments?.getString("computerUse") == "true"
        enabled = computerUse || ccSwitchPhase != null || reloadOnly || arguments?.getString("browser") == "true"
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val test = runCatching {
            if (dockOverlay) {
                check(BuildConfig.SOL_CODEX_MOBILE && BuildConfig.DEBUG)
                check(Build.MODEL.startsWith("sdk_gphone") && targetContext.packageName == "ai.sol.next.aurora")
                check((targetContext.applicationContext as SolNextApp).auth.account.value == null)
                verifyDockOverlay(result, dockIme)
                return@runCatching
            }
            fpsOptions?.let {
                check(BuildConfig.SOL_CODEX_MOBILE && BuildConfig.DEBUG)
                check(targetContext.packageName == "ai.sol.next.aurora")
                verifySharedFps(it, result)
                return@runCatching
            }
            check(enabled && BuildConfig.SOL_CODEX_MOBILE && BuildConfig.DEBUG)
            check(Build.MODEL.startsWith("sdk_gphone") && targetContext.packageName == "ai.sol.next.aurora")
            val app = targetContext.applicationContext as SolNextApp
            check(app.auth.account.value == null) { "Use a signed-out test emulator" }
            if (computerUse) {
                verifyAndroidComputerUse(app, context.assets, result)
                return@runCatching
            }
            ccSwitchPhase?.let {
                verifyCcSwitchUpgrade(app, it, result)
                return@runCatching
            }
            // Optional loopback CONNECT relay for this test process only. Never change the
            // device proxy or trust store. The production browser still verifies TLS.
            val proxy = localProxy?.let {
                val port = it.toInt()
                require(!reloadOnly && port in 1024..65535)
                check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
                ProxyConfig.Builder().addProxyRule("http://127.0.0.1:$port").build()
            }
            val activity = startActivitySync(Intent(app, SolCanvasActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (reloadOnly) {
                try {
                    verifyPhoneBrowserReload(activity, result)
                } finally {
                    runOnMainSync { activity.finish() }
                }
                return@runCatching
            }
            val events = LinkedBlockingQueue<JSONObject>()
            var dialogShown = false
            val tabs = MobileTabs()
            lateinit var dialog: ComponentDialog
            fun send(action: String, url: String = "", id: String = "test-tab") {
                tabs.accept(JSONObject().put("id", id).put("action", action).put("url", url))
            }
            fun layout(id: String = "test-tab", visible: Boolean = true, y: Double = 0.15) {
                tabs.accept(JSONObject().put("id", id).put("action", "layout").put("visible", visible)
                    .put("x", 0).put("right", 1).put("y", y).put("bottom", 0.9))
            }
            fun settle() {
                val frame = java.util.concurrent.CountDownLatch(1)
                runOnMainSync {
                    val root = checkNotNull(dialog.window).decorView
                    root.postOnAnimation { root.postOnAnimation { frame.countDown() } }
                }
                check(frame.await(3, TimeUnit.SECONDS))
                waitForIdleSync()
            }
            fun browsers(): List<WebView> {
                val all = mutableListOf<WebView>()
                fun visit(node: android.view.View) {
                    if (node is WebView) all.add(node)
                    else if (node is ViewGroup) for (i in 0 until node.childCount) visit(node.getChildAt(i))
                }
                visit(checkNotNull(dialog.window).decorView)
                return all
            }
            var lateFailedPageEvents = 0
            fun waitFor(previousFailureUrl:String? = null, state: (JSONObject) -> Boolean): JSONObject {
                var last = ""
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
                while (System.nanoTime() < until) {
                    val msg = events.poll(300, TimeUnit.MILLISECONDS) ?: continue
                    last = msg.optString("title").take(60) + "/" + msg.optInt("progress")
                    if (state(msg)) return msg
                    if (previousFailureUrl != null && msg.has("error") && msg.optString("url")==previousFailureUrl) {
                        lateFailedPageEvents++
                        continue
                    }
                    check(!msg.has("error")) { msg.optString("error")+" url="+msg.optString("url").take(100) }
                }
                error("Timed out waiting for browser event, last=$last")
            }
            try {
                if (proxy != null) {
                    val done = CountDownLatch(1)
                    runOnMainSync { ProxyController.getInstance().setProxyOverride(proxy, activity.mainExecutor) { done.countDown() } }
                    check(done.await(5, TimeUnit.SECONDS))
                    result.putString("network", "test relay")
                }
                runOnMainSync {
                    check(app.auth.account.value == null)
                    dialog = ComponentDialog(activity)
                    val host = ComposeView(activity)
                    host.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                    dialog.setContentView(host)
                    dialog.show()
                    dialogShown = true
                    dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    host.setContent { tabs.Render(true) { events.offer(it) } }
                    send("navigate","http://localhost/")
                    layout()
                }
                check(waitFor { it.has("error") }.optString("error").contains("HTTPS"))
                result.putString("blocked", "local URL")
                val first = "https://www.selenium.dev/selenium/web/web-form.html"
                runOnMainSync { send("navigate", first) }
                fun pageLoaded(): Boolean {
                    val msg = waitFor { !it.optBoolean("loading") && it.optString("title") == "Web form" }
                    return msg.optString("url") == first
                }
                check(pageLoaded())
                result.putString("page", "Web form")
                runOnMainSync { events.clear(); send("reload") }
                waitFor { it.optBoolean("loading") }
                check(pageLoaded())
                result.putString("reload", "OK")
                settle()
                lateinit var original: WebView
                runOnMainSync {
                    original = browsers().single()
                    check(original.isShown)
                    events.clear()
                    layout(visible = false)
                    send("navigate", "http://localhost/", "other")
                    layout("other")
                }
                waitFor { it.optString("id") == "other" && it.has("error") }
                settle()
                runOnMainSync {
                    check(browsers().size == 2 && !original.isShown && !original.isEnabled)
                    send("close", id = "other")
                    layout(y = 0.0)
                }
                settle()
                runOnMainSync {
                    check(browsers().single() === original && original.isShown && original.isEnabled)
                    check(original.url == first)
                    events.clear()
                    send("navigate", "http://localhost/")
                }
                result.putString("switch", "OK")
                check(waitFor { it.has("error") }.optBoolean("returnToPage"))
                settle()
                runOnMainSync { events.clear(); dialog.onBackPressedDispatcher.onBackPressed() }
                waitFor { !it.has("error") && it.optString("url") == first && !it.optBoolean("loading") }
                result.putString("blockedBack", "OK")
                val second = "$first?page=2"
                runOnMainSync { events.clear(); send("navigate", second) }
                waitFor { !it.optBoolean("loading") && it.optString("url") == second && it.optBoolean("back") }
                settle()
                runOnMainSync { events.clear(); dialog.onBackPressedDispatcher.onBackPressed() }
                waitFor { !it.optBoolean("loading") && it.optString("url") == first && it.optBoolean("forward") }
                runOnMainSync { events.clear(); send("forward") }
                waitFor { !it.optBoolean("loading") && it.optString("url") == second && it.optBoolean("back") }
                result.putString("history", "OK")
                // Simulate a network failure on just this view. Never change system connectivity.
                val offlineUrl = "$first?offline=" + System.nanoTime()
                runOnMainSync {
                    events.clear()
                    original.settings.blockNetworkLoads = true
                    send("navigate",offlineUrl)
                }
                try {
                    val failure=waitFor { it.optString("url")==offlineUrl && it.has("error") }
                    check(!failure.optBoolean("loading") && failure.optString("error").contains("网络"))
                    result.putString("networkError","OK")
                } finally {
                    runOnMainSync { original.settings.blockNetworkLoads = false }
                }
                // A progress callback may still report the failed page before Compose
                // dispatches the next command. Enforce the next navigation boundary.
                runOnMainSync { events.clear(); send("navigate",first) }
                waitFor(offlineUrl) { it.optString("url")==first && it.optBoolean("loading") && !it.has("error") }
                result.putInt("lateFailedPageEvents", lateFailedPageEvents)
                check(pageLoaded())
                settle()
                runOnMainSync { check(original.isShown && original.isEnabled && original.url == first) }
                result.putString("networkRecovery","OK")
                runOnMainSync {
                    events.clear()
                    send("close")
                    send("navigate", "http://localhost/")
                    layout()
                }
                val fresh = waitFor { it.has("error") }
                check(!fresh.optBoolean("back") && fresh.optString("url").isBlank())
                settle()
                runOnMainSync { check(browsers().single() !== original); send("close") }
                result.putString("reopen", "OK")
                settle()
                runOnMainSync { check(browsers().isEmpty()) }
                result.putString("close", "OK")
            } finally {
                val done = CountDownLatch(1)
                runOnMainSync {
                    if (proxy != null) ProxyController.getInstance().clearProxyOverride(activity.mainExecutor) { done.countDown() }
                    if (dialogShown) dialog.dismiss()
                    activity.finish()
                }
                if (proxy != null) check(done.await(5, TimeUnit.SECONDS))
            }
        }
        test.exceptionOrNull()?.let { result.putString("failed", it.toString().take(200) + " at " + it.stackTrace.take(4).joinToString()) }
        finish(if (test.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
