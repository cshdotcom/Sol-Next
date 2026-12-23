// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import java.io.File
import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request

/** A partial download is never installable. An HTTP server can ignore Range and return a full 200. */
internal class SolRuntimeArtifact(directory: File, private val expected: String) {
    init { require(expected.matches(Regex("[0-9a-f]{64}"))) }
    private val partial = File(directory, "$expected.part")
    val ready = File(directory, "$expected.apk")
    private val limit = 512L * 1024 * 1024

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
            val append = response.code == 206
            if (append) {
                if (response.header("Content-Range")?.startsWith("bytes $offset-") != true) {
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
