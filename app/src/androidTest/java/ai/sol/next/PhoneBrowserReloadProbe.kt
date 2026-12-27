// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bridge.CodexMobileHost
import ai.sol.next.canvas.PhoneBrowser
import ai.sol.next.canvas.PhonePort
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

// Each main document gets a distinct ID. No production runtime, account or
// filesystem route is mounted. Only this loopback test page can answer the ping.
private fun ServerSocket.serveTestPage() = thread(name = "phone-reload-fixture", isDaemon = true) {
    while (!isClosed) {
        try {
            accept().use { socket ->
                socket.soTimeout = 2000
                val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                val main = input.readLine()?.startsWith("GET / HTTP/") == true
                while (!input.readLine().isNullOrEmpty()) { /* consume HTTP headers */ }
                val html = if (!main) "" else """
                    <!doctype html><meta name="viewport" content="width=device-width">
                    <main><textarea></textarea></main>
                    <div id="viewport" style="position:fixed;visibility:hidden;height:100vh"></div>
                    <div id="picker" style="--limit:min(100vh - 16px,100dvh - 24px);height:min(96px,var(--limit));overflow:hidden">
                      <div role="menuitem">Reasoning</div>
                    </div>
                    <script>
                    const doc = "${UUID.randomUUID()}";
                    addEventListener("message", e => {
                      if (e.data !== "codex.mobile/1" || e.ports.length !== 1) return;
                      const port = e.ports[0];
                      port.onmessage = ({data}) => {
                        const msg = JSON.parse(data);
                        if (msg.type === "ping")
                          port.postMessage(JSON.stringify({type:"pong", doc, token:msg.token}));
                      };
                      port.postMessage(JSON.stringify({type:"ready", doc, inner:innerHeight,
                        vh:document.getElementById("viewport").offsetHeight,
                        menu:document.getElementById("picker").offsetHeight}));
                    });
                    </script>
                """.trimIndent()
                val bytes = html.toByteArray()
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        "Cache-Control: no-store\r\nContent-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray())
                    write(bytes)
                    flush()
                }
            }
        } catch (_: IOException) {
            // A speculative WebView connection may be abandoned without a request.
        }
    }
}

internal fun Instrumentation.verifyPhoneBrowserReload(activity: Activity, result: Bundle) {
    check((activity.application as SolNextApp).auth.account.value == null)
    val events = LinkedBlockingQueue<JSONObject>()
    val interactive = LinkedBlockingQueue<Int>()
    var channel: PhonePort? = null
    var browser: WebView? = null
    var documents = 0
    var resets = 0
    var dialog: ComponentDialog? = null
    fun <T> onUi(block: () -> T): T {
        var answer: Result<T>? = null
        runOnMainSync { answer = runCatching(block) }
        return checkNotNull(answer).getOrThrow()
    }
    fun receive(type: String): JSONObject {
        val event = events.poll(15, TimeUnit.SECONDS) ?: error("No $type from document $documents")
        check(event.optString("type") == type) { "Expected $type, got ${event.optString("type")}" }
        return event
    }
    fun handshake(expected: Int): String {
        val ready = receive("ready")
        val id = ready.getString("doc")
        check(interactive.poll(10, TimeUnit.SECONDS) == expected) { "Editor not ready on document $expected" }
        val inner = ready.getInt("inner")
        val vh = ready.getInt("vh")
        val menu = ready.getInt("menu")
        result.putString("viewport$expected", "inner=$inner vh=$vh menu=$menu")
        check(inner > 120 && kotlin.math.abs(inner - vh) <= 2 && menu == 96) {
            "Viewport units collapsed on document $expected (inner=$inner vh=$vh menu=$menu)"
        }
        val token = UUID.randomUUID().toString()
        onUi {
            check(documents == expected && channel?.acknowledged == true)
            checkNotNull(channel).post(JSONObject().put("type", "ping").put("token", token))
        }
        val reply = receive("pong")
        check(reply.getString("doc") == id && reply.getString("token") == token)
        return id
    }
    ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
        val fixture = server.serveTestPage()
        val target = CodexMobileHost.Endpoint(server.localPort, "0".repeat(64), "fixture",
            File(activity.cacheDir, "browser-test-${UUID.randomUUID()}"), ByteArray(0))
        try {
            onUi {
                val host = ComposeView(activity)
                host.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                dialog = ComponentDialog(activity).apply {
                    setContentView(host)
                    show()
                    window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                host.setContent {
                    PhoneBrowser(activity.application as SolNextApp, target,
                        composerBounds = androidx.compose.runtime.remember {
                            androidx.compose.runtime.mutableStateOf(ai.sol.next.canvas.ComposerSpace())
                        }, visible = true, dark = false, resumePath = "/",
                        onView = { browser = it },
                        onInteractive = { interactive.offer(documents) },
                        onFailure = { events.offer(JSONObject().put("type", "failure")) },
                        onChannel = {
                            if (it == null && channel?.acknowledged == false) resets++
                            channel = it
                        },
                        onLink = { events.offer(JSONObject().put("type", "unexpected-link")) },
                        onEvent = { events.offer(it) },
                        onDocument = { documents++ })
                }
            }
            val first = handshake(1)
            result.putString("initialHandshake", "OK")
            // The PhonePort wrapper is reused. Observe the original platform port
            // directly without adding any production-only accessors or commands.
            val old = onUi {
                val field = PhonePort::class.java.getDeclaredField("port").apply { isAccessible = true }
                val raw = field.get(checkNotNull(channel)) as WebMessagePort
                val view = checkNotNull(browser)
                view.reload()
                view to raw
            }
            check(handshake(2) != first) { "Reload kept the original document" }
            result.putString("reloadHandshake", "OK")
            onUi {
                check(browser === old.first && resets == 1)
                val failure = runCatching { old.second.postMessage(WebMessage("{}")) }.exceptionOrNull()
                check(failure is IllegalStateException) { "Original MessagePort still accepts posts" }
            }
            result.putString("oldPortClosed", "OK")
        } finally {
            onUi { dialog?.dismiss() }
            server.close()
            fixture.join(2500)
        }
    }
}
