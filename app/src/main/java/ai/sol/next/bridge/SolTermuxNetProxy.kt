/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.core.net.SolSharedHttp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Authenticated loopback HTTP + HTTPS `CONNECT` proxy for Sol Next's embedded Termux environment.
 *
 * Static musl Linux binaries (`curl`, `git`, `python3`, `pip`, `bun`, `npm`) on Android cannot
 * query Android's netd DNS directly because `/etc/resolv.conf` does not exist. Exposing this
 * per-process authenticated proxy on `127.0.0.1:<ephemeral>` via `HTTP_PROXY` / `HTTPS_PROXY`
 * lets every Termux CLI tool inherit Android's live Wi-Fi/5G DNS and VPN routing seamlessly while
 * blocking SSRF to cloud metadata endpoints.
 */
class SolTermuxNetProxy : Closeable {
    private val listener = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val authHeader = "Basic " + Base64.getEncoder().encodeToString("sol:$token".toByteArray(Charsets.UTF_8))
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean(false)

    val port: Int get() = listener.localPort
    val address: String get() = "http://sol:$token@127.0.0.1:${listener.localPort}"

    fun redact(text: String): String =
        text.replace(token, "[proxy-token]").replace(authHeader, "[proxy-auth]")

    init {
        thread(name = "sol-termux-proxy", isDaemon = true) {
            while (!closed.get() && !listener.isClosed) {
                val client = try {
                    listener.accept()
                } catch (_: Throwable) {
                    break
                }
                sockets += client
                thread(name = "sol-termux-tunnel", isDaemon = true) {
                    handleClient(client)
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                runCatching { sock.tcpNoDelay = true }
                sock.soTimeout = 180_000
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val reqLine = readLine(input) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 3) {
                    writeStatus(out, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val target = parts[1]
                val version = parts[2]

                val headers = mutableListOf<Pair<String, String>>()
                var proxyAuth = ""
                var count = 0
                while (true) {
                    val row = readLine(input) ?: return
                    if (row.isEmpty()) break
                    if (++count > 100) {
                        writeStatus(out, 431, "Request Header Fields Too Large")
                        return
                    }
                    val idx = row.indexOf(':')
                    if (idx > 0) {
                        val k = row.substring(0, idx).trim()
                        val v = row.substring(idx + 1).trim()
                        if (k.equals("Proxy-Authorization", ignoreCase = true)) {
                            proxyAuth = v
                        } else if (!k.equals("Proxy-Connection", ignoreCase = true)) {
                            headers += k to v
                        }
                    }
                }

                if (!MessageDigest.isEqual(authHeader.toByteArray(Charsets.UTF_8), proxyAuth.toByteArray(Charsets.UTF_8))) {
                    out.write(
                        "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"SolTermux\"\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    out.flush()
                    return
                }

                if (method == "CONNECT") {
                    val (host, port) = parseAuthority(target, defaultPort = 443) ?: run {
                        writeStatus(out, 400, "Bad Request")
                        return
                    }
                    if (!isAllowedHost(host, port)) {
                        writeStatus(out, 403, "Forbidden")
                        return
                    }
                    connectUpstream(host, port, 180_000).use { upstream ->
                        sockets += upstream
                        try {
                            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            val upOut = upstream.getOutputStream()
                            val sender = thread(name = "sol-termux-up", isDaemon = true) {
                                runCatching { input.copyTo(upOut, 65_536) }
                                runCatching { upstream.shutdownOutput() }
                            }
                            runCatching { upstream.getInputStream().copyTo(out, 65_536) }
                            runCatching { sock.shutdownOutput() }
                            sender.join(1500)
                        } finally {
                            sockets -= upstream
                        }
                    }
                } else {
                    val uri = runCatching { URI(target) }.getOrNull()
                    val host = uri?.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT).orEmpty()
                    val port = uri?.port?.takeIf { it > 0 } ?: 80
                    if (host.isBlank() || !isAllowedHost(host, port)) {
                        writeStatus(out, 403, "Forbidden")
                        return
                    }
                    val pathAndQuery = buildString {
                        append(uri?.rawPath?.ifEmpty { "/" } ?: "/")
                        uri?.rawQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
                    }
                    var contentLength: Long? = null
                    var contentLengthSeen = false
                    val transferCodings = headers.asSequence()
                        .filter { it.first.equals("Transfer-Encoding", ignoreCase = true) }
                        .flatMap { it.second.split(',').asSequence() }
                        .map { it.trim().lowercase(Locale.ROOT) }
                        .filter { it.isNotEmpty() }
                        .toList()
                    for ((name, value) in headers) {
                        if (!name.equals("Content-Length", ignoreCase = true)) continue
                        val parsed = value.toLongOrNull()
                        if (contentLengthSeen || parsed == null || parsed < 0L) {
                            writeStatus(out, 400, "Bad Request")
                            return
                        }
                        contentLengthSeen = true
                        contentLength = parsed
                    }
                    val chunkedBody = transferCodings.isNotEmpty() && transferCodings.last() == "chunked"
                    if ((transferCodings.isNotEmpty() && !chunkedBody) || (chunkedBody && contentLengthSeen)) {
                        writeStatus(out, 400, "Bad Request")
                        return
                    }
                    connectUpstream(host, port, 120_000).use { upstream ->
                        sockets += upstream
                        try {
                            val upOut = upstream.getOutputStream()
                            val reqBuf = StringBuilder()
                            reqBuf.append(method).append(' ').append(pathAndQuery).append(' ').append(version).append("\r\n")
                            var hasHost = false
                            for ((k, v) in withIdentityForEventStream(headers)) {
                                if (k.equals("Host", ignoreCase = true)) hasHost = true
                                if (k.equals("Connection", ignoreCase = true)) continue
                                reqBuf.append(k).append(": ").append(v).append("\r\n")
                            }
                            if (!hasHost) {
                                reqBuf.append("Host: ").append(if (port == 80) host else "$host:$port").append("\r\n")
                            }
                            reqBuf.append("Connection: close\r\n\r\n")
                            upOut.write(reqBuf.toString().toByteArray(Charsets.ISO_8859_1))
                            when {
                                chunkedBody -> copyChunkedBody(input, upOut)
                                contentLength != null && contentLength > 0L -> copyBounded(input, upOut, contentLength)
                            }
                            upOut.flush()
                            runCatching { upstream.shutdownOutput() }
                            runCatching { upstream.getInputStream().copyTo(out, 65_536) }
                            out.flush()
                        } finally {
                            sockets -= upstream
                        }
                    }
                }
            } catch (_: Throwable) {
                // Closing an active tunnel when a child process exits is expected.
            } finally {
                sockets -= sock
            }
        }
    }

    private fun connectUpstream(host: String, port: Int, soTimeoutMs: Int): Socket {
        val addrs = runCatching { SolSharedHttp.resilientDns.lookup(host) }
            .getOrDefault(emptyList())
            .ifEmpty { InetAddress.getAllByName(host).toList() }
        var lastError: Throwable? = null
        val perAddrTimeout = if (addrs.size > 1) 6_000 else 15_000
        for (addr in addrs) {
            val s = Socket()
            SolSharedHttp.tuneLowLatencySocket(s)
            val t0 = System.nanoTime()
            try {
                s.soTimeout = soTimeoutMs
                s.connect(InetSocketAddress(addr, port), perAddrTimeout)
                SolSharedHttp.tuneLowLatencySocket(s)
                SolSharedHttp.recordConnectSuccess(addr, ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L))
                return s
            } catch (t: Throwable) {
                SolSharedHttp.recordConnectFailure(addr)
                runCatching { s.close() }
                lastError = t
            }
        }
        throw (lastError as? java.io.IOException) ?: java.io.IOException("Failed to connect to $host:$port", lastError)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }

    companion object {
        internal fun parseAuthority(raw: String, defaultPort: Int): Pair<String, Int>? {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || cleaned.contains('/') || cleaned.contains('@')) return null
            val uri = runCatching { URI("https://$cleaned") }.getOrNull() ?: return null
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT).orEmpty()
            if (host.isBlank()) return null
            val port = uri.port.takeIf { it in 1..65535 } ?: defaultPort
            return host to port
        }

        internal fun isAllowedHost(host: String, port: Int): Boolean {
            if (port !in 1..65535) return false
            val h = host.trim().lowercase(Locale.ROOT)
            if (h.isBlank()) return false
            if (h == "169.254.169.254" || h == "metadata.google.internal" || h == "metadata.goog") return false
            if (h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "0.0.0.0") return false
            return true
        }

        internal fun withIdentityForEventStream(headers: List<Pair<String, String>>): List<Pair<String, String>> {
            val streams = headers.any { (name, value) ->
                name.equals("Accept", ignoreCase = true) && value.split(',').any { mediaType ->
                    mediaType.substringBefore(';').trim().equals("text/event-stream", ignoreCase = true)
                }
            }
            if (!streams) return headers
            return headers.filterNot { (name, _) -> name.equals("Accept-Encoding", ignoreCase = true) } +
                ("Accept-Encoding" to "identity")
        }

        internal fun copyChunkedBody(input: BufferedInputStream, out: java.io.OutputStream) {
            while (true) {
                val header = readLine(input) ?: throw EOFException("Missing chunk header")
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                val size = header.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw java.io.IOException("Invalid chunk size")
                if (size < 0L) throw java.io.IOException("Invalid chunk size")
                if (size == 0L) {
                    while (true) {
                        val trailer = readLine(input) ?: throw EOFException("Truncated chunk trailers")
                        out.write(trailer.toByteArray(Charsets.ISO_8859_1))
                        out.write("\r\n".toByteArray(Charsets.US_ASCII))
                        if (trailer.isEmpty()) return
                    }
                }
                copyBounded(input, out, size)
                if (input.read() != '\r'.code || input.read() != '\n'.code) {
                    throw java.io.IOException("Invalid chunk terminator")
                }
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val buf = ByteArrayOutputStream()
            while (buf.size() < 16384) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString("ISO-8859-1")
        }

        private fun copyBounded(input: BufferedInputStream, out: java.io.OutputStream, total: Long) {
            var remaining = total
            val buf = ByteArray(65_536)
            while (remaining > 0L) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) throw EOFException("Request body ended before Content-Length")
                out.write(buf, 0, n)
                remaining -= n
            }
        }

        private fun writeStatus(out: java.io.OutputStream, code: Int, reason: String) {
            runCatching {
                out.write("HTTP/1.1 $code $reason\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        }
    }
}
