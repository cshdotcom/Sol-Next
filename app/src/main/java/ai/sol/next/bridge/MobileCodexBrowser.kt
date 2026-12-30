// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.net.URI
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal typealias MobileBrowserAction =
    suspend (String, String, String, String, () -> Boolean) -> Pair<Boolean, String>

/** A request belongs to one signed-in renderer. It is never queued for a future port. */
internal object MobileCodexBrowser {
    private val tabs = MobileBrowserRequests()

    suspend fun serve(owner: String, action: MobileBrowserAction, send: (JSONObject) -> Unit) {
        tabs.serve(owner, action) { id, url ->
            send(JSONObject().put("type", "codex-tab-open").put("requestId", id).put("url", url))
        }
    }

    fun receive(owner: String, event: JSONObject) {
        if (event.optString("type") != "codex-tab-result") return
        tabs.receive(owner, event.optString("requestId"), event.opt("ok") == true,
            event.optString("url"), event.optString("title"), event.optString("error"), event.optString("mobileTabId"))
    }

    suspend fun act(owner: String, thread: String?, op: String, target: String, value: String, current: () -> Boolean) =
        tabs.act(owner, thread, op, target, value, current)

    suspend fun open(owner: String, url: String, thread: String? = null, current: () -> Boolean): Pair<Boolean, String> =
        tabs.open(owner, current, thread) {
            SolExternalApiBridge.validateSafeOutboundUrl(url)?.first?.toString()
        }
}

internal class MobileBrowserRequests(private val resolver: CoroutineDispatcher = Dispatchers.IO) {
    private class Request {
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<Pair<Boolean, String>>()
        var sent = false
        var tabId: String? = null
    }

    private class Port(val owner: String, val scope: CoroutineScope, val action: MobileBrowserAction?, val send: (String, String) -> Unit) {
        var pending: Request? = null
        var binding: Pair<String, String>? = null
        var acting = false
    }

    private val lock = Any()
    private var active: Port? = null
    private val offline = false to "当前账户的浏览器标签页连接不可用，请返回对话查看已有标签页。"

    suspend fun serve(owner: String, action: MobileBrowserAction? = null, send: (String, String) -> Unit) {
        if (owner.isBlank()) return
        val port = Port(owner, CoroutineScope(currentCoroutineContext()), action, send)
        synchronized(lock) {
            port.scope.coroutineContext.ensureActive()
            val previous = active
            active = port
            previous?.pending?.result?.complete(offline)
        }
        try {
            awaitCancellation()
        } finally {
            synchronized(lock) {
                if (active === port) active = null
                port.pending?.result?.complete(offline)
            }
        }
    }

    // A model can control only the tab whose committed navigation this thread
    // requested. A renderer change, a new open or a user takeover revokes it.
    suspend fun act(
        owner: String, thread: String?, op: String, target: String, value: String, current: () -> Boolean,
    ): Pair<Boolean, String> {
        val denied = false to "当前对话没有可操作的浏览器标签页，或标签页已被接管。请检查页面，勿重复操作。"
        val (port, tab) = synchronized(lock) {
            val port = active ?: return denied
            val binding = port.binding ?: return denied
            if (thread.isNullOrBlank() || thread != binding.first || port.owner != owner ||
                port.acting || port.pending != null || !port.scope.isActive || !current()) return denied
            port.acting = true
            port to binding.second
        }
        try {
            val action = port.action ?: return denied
            val dispatcher = port.scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext
            return withTimeoutOrNull(15_000L) {
                withContext(dispatcher) {
                    val job = currentCoroutineContext()[Job]
                    fun valid() = job?.isActive != false && port.scope.isActive && current() &&
                        synchronized(lock) { active === port && port.binding?.second == tab }
                    if (!valid()) return@withContext denied
                    val result = action(tab, op, target, value, ::valid)
                    if (valid()) result else denied
                }
            } ?: (false to "未确认浏览器结果，请先检查页面，不要重复操作。")
        } finally {
            synchronized(lock) { port.acting = false }
        }
    }

    suspend fun open(
        owner: String, current: () -> Boolean, thread: String? = null, resolve: suspend () -> String?,
    ): Pair<Boolean, String> {
        val request = Request()
        val port = synchronized(lock) {
            val live = active?.takeIf { it.owner == owner && it.scope.isActive && current() } ?: return offline
            if (live.pending != null || live.acting) return false to "正在打开另一个标签页，请等候确认，勿重复提交。"
            live.binding = null
            live.pending = request
            live
        }
        try {
            return withTimeoutOrNull(26_000L) {
                // DNS can block. Cancellation must prevent a late resolution from navigating.
                val check = port.scope.async(resolver) {
                    try { resolve() }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                val url = try {
                    select<String?> {
                        request.result.onAwait { null }
                        check.onAwait { it }
                    }
                } finally {
                    check.cancel()
                }
                if (!port.scope.isActive || !current() || request.result.isCompleted) return@withTimeoutOrNull offline
                if (url == null) return@withTimeoutOrNull false to "仅支持可访问的公开 HTTPS 网站。"
                // WebMessagePort is confined to its UI thread. Keep the caller's timeout job.
                val dispatcher = port.scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext
                withContext(dispatcher) {
                    val job = currentCoroutineContext()[Job]
                    synchronized(lock) {
                        job?.ensureActive()
                        if (active !== port || !port.scope.isActive || !current()) return@withContext
                        request.sent = true
                        port.send(request.id, url)
                    }
                }
                if (!request.sent) return@withTimeoutOrNull offline
                val response = request.result.await()
                synchronized(lock) {
                    if (current() && port.scope.isActive && active === port) {
                        val id = request.tabId
                        if (response.first && !thread.isNullOrBlank() && id != null) port.binding = thread to id
                        response
                    } else offline
                }
            } ?: (false to "未能在 26 秒内确认网页加载，请检查现有标签页，勿重复打开。")
        } catch (e: kotlinx.coroutines.CancellationException) {
            currentCoroutineContext().ensureActive()
            return offline
        } catch (_: Exception) {
            return offline
        } finally {
            synchronized(lock) { if (port.pending === request) port.pending = null }
        }
    }

    fun receive(owner: String, id: String, ok: Boolean, url: String, title: String, error: String, tabId: String = "") {
        val request = synchronized(lock) {
            val port = active?.takeIf { it.owner == owner && it.scope.isActive } ?: return
            port.pending?.takeIf { it.sent && it.id == id && !it.result.isCompleted } ?: return
        }
        // Do not pass redirect query strings, fragments or credentials back to the model.
        val host = runCatching { URI(url).takeIf {
            it.scheme.equals("https", true) && it.rawUserInfo == null
        }?.host }.getOrNull()
        val result = if (!ok || host.isNullOrBlank() || error.isNotBlank()) {
            false to error.take(180).ifBlank { "未能确认 HTTPS 页面加载成功，请检查标签页。" }
        } else {
            true to "已在内置标签页加载 $host。页面标题：${title.lineSequence().first().take(180)}"
        }
        synchronized(lock) {
            if (request.result.isCompleted || active?.pending !== request) return
            request.tabId = tabId.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) }
            request.result.complete(result)
        }
    }
}
