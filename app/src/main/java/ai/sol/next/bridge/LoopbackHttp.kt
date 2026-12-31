// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import okio.Buffer

/** One request per socket. Never dispatch a valid JSON prefix of an incomplete HTTP body. */
internal object LoopbackHttp {
    private const val MAX_HEADERS = 64 * 1024
    private const val MAX_BODY = 16 * 1024 * 1024
    private val singletons = setOf("authorization", "host", "content-length", "transfer-encoding")

    class Request(val method: String, val path: String, val body: ByteArray)
    class Failure(val status: Int) : IOException("HTTP $status")

    // Share across sessions. Charge in KiB before allocating. Small requests have
    // their own allowance so large attachments cannot starve control traffic.
    internal class BodyBudget(private val capacityKiB: Int, private val waitMs: Long = 0L) {
        private val slots = Semaphore(capacityKiB, true)
        inner class Lease : java.io.Closeable {
            private var held = 0
            fun reserve(bytes: Int) {
                val needed = ((bytes - 64 * 1024).coerceAtLeast(0) + 1023) / 1024
                if (needed <= held) return
                // Only the first reservation can wait. Waiting while holding partial
                // chunked bodies would deadlock concurrent requests growing together.
                if (needed > capacityKiB || !slots.tryAcquire(
                        needed - held, if (held == 0) waitMs else 0L, TimeUnit.MILLISECONDS,
                    )) throw Failure(429)
                held = needed
            }
            override fun close() {
                slots.release(held)
                held = 0
            }
        }
    }
    private val incoming = BodyBudget((Runtime.getRuntime().maxMemory() / (16 * 1024))
        .coerceIn(16L * 1024, 64L * 1024).toInt(), waitMs = 4_000L)
    fun lease() = incoming.Lease()

    fun read(input: BufferedInputStream, lease: BodyBudget.Lease? = null,
             authorize: (Map<String, String>) -> Boolean): Request? {
        val head = readHead(input, authorize) ?: return null
        return readBody(input, head, lease)
    }

    // Keep queued requests on their sockets. Only the eventual handler acquires a
    // body lease. Authentication and framing checks still precede all body reads.
    class Head(val method: String, val path: String, val bytes: Int?)
    fun readHead(input: BufferedInputStream, authorize: (Map<String, String>) -> Boolean): Head? {
        val start = input.line(MAX_HEADERS, allowEmptySocket = true) ?: return null
        val parts = start.split(' ', limit = 3)
        if (parts.size != 3 || !isToken(parts[0]) || !parts[1].startsWith('/') ||
            parts[1].contains('\t') || (parts[2] != "HTTP/1.1" && parts[2] != "HTTP/1.0")) throw Failure(400)
        val headers = input.fields(MAX_HEADERS - start.length - 2)
        if (!authorize(headers)) throw Failure(401)
        val length = headers["content-length"]
        val transfer = headers["transfer-encoding"]
        val bytes = when {
            transfer != null -> {
                if (length != null || !transfer.equals("chunked", true) || parts[2] != "HTTP/1.1") throw Failure(400)
                null
            }
            length != null -> size(length, 10, MAX_BODY)
            else -> 0
        }
        return Head(parts[0], parts[1], bytes)
    }

    fun readBody(input: BufferedInputStream, head: Head, lease: BodyBudget.Lease?): Request {
        val body = try {
            val count = head.bytes
            if (count == null) input.chunks(lease)
            else {
                lease?.reserve(count)
                ByteArray(count).also { DataInputStream(input).readFully(it) }
            }
        } catch (_: EOFException) {
            throw Failure(400)
        }
        return Request(head.method, head.path, body)
    }

    private fun isToken(s: String) = s.isNotEmpty() && s.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~"
    }

    private fun BufferedInputStream.fields(limit: Int, trailers: Boolean = false): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var remaining = limit
        while (true) {
            val row = line(remaining) ?: throw Failure(400)
            if (row.isEmpty()) return result
            remaining -= row.length + 2
            val colon = row.indexOf(':')
            if (colon <= 0) throw Failure(400)
            val key = row.substring(0, colon).lowercase(Locale.ROOT)
            if (!isToken(key) || key in singletons && (trailers || key in result)) throw Failure(400)
            if (!trailers) result[key] = row.substring(colon + 1).trim(' ', '\t')
        }
    }

    // One ISO-8859-1 character per byte so the limit also covers CRLF and non-ASCII values.
    private fun BufferedInputStream.line(limit: Int, allowEmptySocket: Boolean = false): String? {
        val row = StringBuilder()
        while (row.length + 2 <= limit) {
            val b = read()
            if (b == -1 && allowEmptySocket && row.isEmpty()) return null
            if (b == 13) {
                if (read() != 10) throw Failure(400)
                return row.toString()
            }
            if (b < 32 && b != 9 || b == 127) throw Failure(400)
            row.append(b.toChar())
        }
        throw Failure(431)
    }

    private fun size(value: String, radix: Int, available: Int): Int {
        if (value.isEmpty()) throw Failure(400)
        var n = 0
        for (c in value) {
            val d = c.digitToIntOrNull(radix) ?: throw Failure(400)
            // n is at most 16 MiB before multiplication, including on very long inputs.
            n = n * radix + d
            if (n > available) throw Failure(413)
        }
        return n
    }

    private fun BufferedInputStream.chunks(lease: BodyBudget.Lease?): ByteArray {
        // Okio reads directly into pooled segments. No chunk-sized temporary arrays.
        val body = Buffer()
        while (true) {
            val row = line(MAX_HEADERS) ?: throw Failure(400)
            val count = size(row.substringBefore(';').trimEnd(' ', '\t'), 16, MAX_BODY - body.size.toInt())
            if (count == 0) {
                fields(MAX_HEADERS, trailers = true)
                return body.readByteArray()
            }
            lease?.reserve(body.size.toInt() + count)
            body.readFrom(this, count.toLong())
            if (read() != 13 || read() != 10) throw Failure(400)
        }
    }
}
