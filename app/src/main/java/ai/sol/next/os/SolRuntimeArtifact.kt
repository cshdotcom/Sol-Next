// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import java.io.File
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/** A partial download is never installable. An HTTP server can ignore Range and return a full 200. */
internal class SolRuntimeArtifact(directory: File, private val expected: String) {
    init { require(expected.matches(Regex("[0-9a-f]{64}"))) }
    private val partial = File(directory, "$expected.part")
    val ready = File(directory, "$expected.apk")
    private val limit = 512L * 1024 * 1024

    internal class Transient(message: String, val retryAfter: String? = null) : IOException(message)

    /** Only the foreground, automatic split path opts in. Never retry installation,
     * a user import, bad credentials, a bad digest or an invalid byte range. */
    suspend fun fetchOnOpen(
        client: OkHttpClient,
        request: () -> Request,
        allowed: () -> Boolean,
        progress: (Long) -> Unit,
        backoff: suspend (Long) -> Unit,
    ): Boolean {
        if (valid()) return true
        if (partial.length() > 0 && valid(partial)) {
            publish()
            return true
        }
        var retry = 0
        while (allowed()) {
            try {
                val context = currentCoroutineContext()
                context.ensureActive()
                val next = request()
                // Fetching metadata can itself take time. Recheck before starting the body.
                context.ensureActive()
                if (!allowed()) return false
                fetch(client, next) { mb ->
                    context.ensureActive()
                    progress(mb)
                }
                return true
            } catch (failure: IOException) {
                val temporary = failure is Transient || failure is java.net.SocketTimeoutException ||
                    failure is java.net.SocketException || failure is java.net.UnknownHostException ||
                    failure is java.io.EOFException ||
                    (failure is java.net.ProtocolException && failure.message == "unexpected end of stream") ||
                    // OkHttp wraps an EOF before response headers on a stale HTTP/1 connection.
                    (failure.cause is java.io.EOFException &&
                        failure.message.orEmpty().startsWith("unexpected end of stream on "))
                if (!temporary) throw failure
                if (retry >= 3 || !allowed()) return false
                val requested = (failure as? Transient)?.retryAfter
                val pause = if (requested == null) 0L else {
                    // Never retry earlier than a server's backoff. Leave long or
                    // date-valued Retry-After responses to a later foreground open.
                    val seconds = requested.trim().toLongOrNull()?.takeIf { it in 0L..30L } ?: return false
                    seconds * 1000L
                }
                backoff(maxOf(pause, 750L shl retry))
                retry++
            }
        }
        return false
    }

    fun fetch(client: OkHttpClient, request: Request, progress: (Long) -> Unit) {
        val offset = partial.length()
        val next = request.newBuilder().header("Accept-Encoding", "identity").apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build()
        client.newCall(next).execute().use { response ->
            if (response.code == 416 && offset > 0) {
                if (valid(partial)) { publish(); return }
                partial.delete()
                throw IOException("Invalid range")
            }
            if (response.code in listOf(408, 429, 500, 502, 503, 504)) {
                throw Transient("HTTP ${response.code}", response.header("Retry-After"))
            }
            val append = response.code == 206
            if (append) {
                val parts = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+|[*])""", RegexOption.IGNORE_CASE)
                    .matchEntire(response.header("Content-Range").orEmpty())?.groupValues
                val end = parts?.get(2)?.toLongOrNull()
                val size = parts?.get(3)?.let { if (it == "*") null else it.toLongOrNull() ?: -1L }
                val length = response.body?.contentLength() ?: -1L
                if (parts?.get(1)?.toLongOrNull() != offset || end == null || end !in offset until limit ||
                    (size != null && size != end + 1) || (length >= 0 && length != end - offset + 1)) {
                    partial.delete()
                    throw IOException("Unexpected offset")
                }
            } else if (response.code != 200) throw IOException("HTTP ${response.code}")
            val body = checkNotNull(response.body)
            require(body.contentLength() <= limit - if (append) offset else 0)
            copy(body.byteStream(), append, progress)
        }
    }

    fun importFile(input: InputStream, progress: (Long) -> Unit) {
        try { copy(input, false, progress) } finally { partial.delete() }
    }

    private fun copy(input: InputStream, append: Boolean, progress: (Long) -> Unit) {
        var bytes = if (append) partial.length() else 0L
        var last = -1L
        val buffer = ByteArray(128 * 1024)
        java.io.FileOutputStream(partial, append).use { out ->
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                bytes += n
                require(bytes <= limit)
                out.write(buffer, 0, n)
                if (bytes / 1048576 != last) {
                    last = bytes / 1048576
                    progress(last)
                }
            }
        }
        if (!valid(partial)) {
            partial.delete()
            throw SecurityException("Component digest mismatch")
        }
        publish()
    }

    private fun publish() { check(partial.renameTo(ready)) }

    fun valid(file: File = ready): Boolean {
        if (!file.isFile || file.length() !in 1..limit) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use {
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = it.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == expected
    }
}
