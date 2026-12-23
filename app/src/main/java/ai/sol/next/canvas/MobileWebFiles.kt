// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bridge.SolExternalApiBridge
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

private val mimePattern = Regex("""[a-z0-9!#$&^_.+-]+/(?:[a-z0-9!#$&^_.+-]+|\*)""")

internal fun webAcceptTypes(raw: Array<out String>, extension: (String) -> String?): List<String> {
    val result = linkedSetOf<String>()
    for (item in raw) for (part in item.split(',')) {
        val type = part.trim().lowercase()
        if (type.isBlank()) continue
        if (type == "*/*") return emptyList()
        val mime = if (type.startsWith(".")) extension(type.drop(1)) ?: return emptyList() else type
        if (mimePattern.matches(mime)) result.add(mime)
    }
    return result.toList()
}

internal fun webDownloadTarget(origin: HttpUrl, raw: String, previous: HttpUrl? = null): HttpUrl? {
    if (raw.isBlank() || raw.length > 8192 || raw.any { it.isISOControl() || it == '\\' }) return null
    val resolved = if (previous == null) raw else previous.resolve(raw)?.toString() ?: return null
    val next = externalPage(resolved) ?: return null
    if (!origin.isHttps || next.host != origin.host || next.port != origin.port) return null
    return next.newBuilder().fragment(null).build()
}

internal fun webFileName(input: String): String = input.substringAfterLast('/').substringAfterLast('\\')
    .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    .trim().trim('.').take(96).ifBlank { "download" }

/** Owned by one retained tab. A cancelled chooser keeps its launcher busy until the
 * matching result arrives, so it can never deliver an old URI to a new page. */
internal class MobileWebFiles(
    private val context: Context, private val scope: CoroutineScope, private val visible: () -> Boolean,
) {
    lateinit var launch: (Intent) -> Unit
    private var gesture: Long? = null
    private var pending = false
    private var upload: ValueCallback<Array<Uri>>? = null
    private var multiple = false
    private var destination: HttpUrl? = null
    private val activeCall = AtomicReference<Call?>()
    private var saving: Job? = null

    private fun note(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun touched() { gesture = SystemClock.elapsedRealtime() }
    fun navigating() {
        if (upload != null) cancelPicker()
    }
    private fun userAction(view: WebView): Boolean {
        val time = gesture ?: return false
        gesture = null
        return visible() && view.isShown && view.hasWindowFocus() &&
            SystemClock.elapsedRealtime() - time in 0L..5_000L
    }

    fun cancelPicker() {
        gesture = null
        destination = null
        val result = upload
        upload = null
        result?.onReceiveValue(null)
    }

    fun dispose() {
        cancelPicker()
        saving?.cancel()
        activeCall.getAndSet(null)?.cancel()
    }

    private fun start(intent: Intent) {
        pending = true
        try { launch(intent) } catch (_: Exception) {
            pending = false
            cancelPicker()
            note("无法打开系统文件选择器")
        }
    }

    fun choose(view: WebView, callback: ValueCallback<Array<Uri>>, options: FileChooserParams): Boolean {
        if (pending || !userAction(view) || externalPage(view.url) == null ||
            options.mode !in listOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE)) {
            callback.onReceiveValue(null)
            if (visible()) note("请在网页中点按上传按钮选择文件")
            return true
        }
        val types = webAcceptTypes(options.acceptTypes.orEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
        }
        multiple = options.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        upload = callback
        start(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        })
        return true
    }

    fun download(view: WebView, origin: HttpUrl?, raw: String, disposition: String?, mime: String?) {
        if (!visible()) return
        if (raw.startsWith("blob:", true) || raw.startsWith("data:", true)) {
            note("无法保存网页生成的临时文件，请使用 HTTPS 下载链接")
            return
        }
        val target = origin?.let { webDownloadTarget(it, raw) }
        if (target == null) { note("只支持当前网站的公开 HTTPS 下载"); return }
        if (pending || saving?.isActive == true) { note("请先完成当前文件操作"); return }
        if (!userAction(view)) { note("请在网页中点按下载链接"); return }
        val type = mime?.substringBefore(';')?.trim()?.lowercase()?.takeIf { mimePattern.matches(it) && '*' !in it }
            ?: "application/octet-stream"
        val name = runCatching { URLUtil.guessFileName(raw, disposition, type) }.getOrDefault("download")
        destination = target
        start(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            setType(type)
            putExtra(Intent.EXTRA_TITLE, webFileName(name))
        })
    }

    fun finish(code: Int, data: Intent?) {
        if (!pending) return
        pending = false
        val callback = upload
        upload = null
        val target = destination
        destination = null
        if (code != Activity.RESULT_OK || data == null || !visible()) {
            callback?.onReceiveValue(null)
            return
        }
        if (callback != null) {
            val chosen = buildSet<Uri> {
                data.data?.let { add(it) }
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) }
                }
            }
            if (chosen.isEmpty() || (!multiple && chosen.size != 1) || chosen.any { !validContent(it) }) {
                callback.onReceiveValue(null)
                note("请选择可读取的系统文件")
            } else callback.onReceiveValue(chosen.toTypedArray())
        } else if (target != null) {
            val uri = data.data?.takeIf(::validContent)
            if (uri == null) { note("保存位置无效"); return }
            note("正在下载文件…")
            saving = scope.launch {
                try {
                    withContext(Dispatchers.IO) { save(target, uri) }
                    note("文件已保存")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { note("下载失败，请检查链接、权限和保存位置") }
            }
        }
    }

    private fun validContent(uri: Uri) = uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
        !uri.authority.orEmpty().startsWith(context.packageName)

    private suspend fun save(origin: HttpUrl, destination: Uri) {
        val tmp = File.createTempFile("web-download-", ".part", context.cacheDir)
        try {
            fetch(origin, tmp)
            currentCoroutineContext().ensureActive()
            // ACTION_CREATE_DOCUMENT creates a new document. Never use a truncating open
            // or replace existing bytes even if a provider returns an unexpected URI.
            val fd = context.contentResolver.openFileDescriptor(destination, "rw") ?: throw IOException()
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
                if (fd.statSize != 0L) throw IOException()
                tmp.inputStream().use { it.copyTo(out) }
            }
        } finally { tmp.delete() }
    }

    private suspend fun fetch(origin: HttpUrl, tmp: File) {
        var url = origin
        repeat(6) {
            currentCoroutineContext().ensureActive()
            val host = url.host
            val addresses = SolExternalApiBridge.validateSafeOutboundUrl("https://$host/")?.second
                ?: throw IOException()
            // A separate pool per hop prevents an old connection bypassing fresh DNS validation.
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
                .followSslRedirects(false).callTimeout(2, TimeUnit.MINUTES)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname == host) addresses else throw UnknownHostException()
                }).build()
            val request = Request.Builder().url(url)
            CookieManager.getInstance().getCookie(url.toString())?.takeIf { it.isNotBlank() }
                ?.let { request.header("Cookie", it) }
            val call = client.newCall(request.build())
            activeCall.set(call)
            try {
                currentCoroutineContext().ensureActive()
                call.execute().use { response ->
                    if (response.isRedirect) {
                        url = webDownloadTarget(origin, response.header("Location").orEmpty(), url) ?: throw IOException()
                    } else {
                        if (response.code != 200) throw IOException()
                        val body = response.body ?: throw IOException()
                        val size = tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                        if (body.contentLength() >= 0 && size != body.contentLength()) throw IOException()
                        return
                    }
                }
            } finally {
                activeCall.compareAndSet(call, null)
                client.connectionPool.evictAll()
            }
        }
        throw IOException()
    }
}
