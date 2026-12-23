/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

class AdbConnectionException(val reason: Reason, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Reason {
        /** 目标不是本机自己的地址:建 Socket 前拒绝,不能按网络故障重试。 */
        NOT_LOCAL,
        CONNECT_FAILED,
        TLS_FAILED,
        /** 设备不认这把钥匙(没配对、被撤销或授权过期),要重新配对。 */
        UNAUTHORIZED,
        PROTOCOL,
    }
}

/**
 * 到 adbd 的一条连接。握手:发 CNXN → 设备回 STLS → 回 STLS 并以已配对的证书做 TLS 1.3 →
 * 设备在 TLS 上发 CNXN(横幅)。之后在其上多路复用流:OPEN → OKAY,WRTE 每包都要等对方 OKAY。
 * 不声明任何 feature(不用 delayed ack),OPEN 的 arg1 因此为 0。
 */
class AdbConnection private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
    /** 设备横幅,如 `device::ro.product.name=…;features=…`。 */
    val banner: String,
    private val peerVersion: Int,
    private val peerMaxData: Int,
    private val timeoutMs: Int,
) : Closeable {
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val nextId = AtomicInteger(1)
    @Volatile private var closed = false

    private val reader = thread(isDaemon = true, name = "adb-reader") { readLoop() }

    val isClosed: Boolean get() = closed

    /** 运行 `exec:` 服务:命令的原始标准输出(不经 pty),写入的数据进它的标准输入。 */
    fun exec(command: String): AdbStream = open("exec:$command")

    fun open(destination: String): AdbStream {
        if (closed) throw IOException("adb connection closed")
        val s = AdbStream(nextId.getAndIncrement())
        streams[s.localId] = s
        send(AdbMessage(AdbMessage.OPEN, s.localId, 0, (destination + "\u0000").toByteArray(Charsets.UTF_8)))
        val ok = try {
            s.opened.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            streams.remove(s.localId)
            throw IOException("open '$destination' timed out", e)
        }
        if (!ok) {
            streams.remove(s.localId)
            throw IOException("device refused '$destination'")
        }
        return s
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
        streams.values.forEach { it.remoteClosed() }
        streams.clear()
    }

    private fun send(m: AdbMessage) {
        val bytes = m.encode()
        synchronized(output) {
            output.write(bytes)
            output.flush()
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val m = AdbMessage.read(input, AdbMessage.MAX_PAYLOAD, peerVersion < AdbMessage.VERSION_SKIP_CHECKSUM) ?: break
                val s = streams[m.arg1]
                when (m.command) {
                    AdbMessage.OKAY -> if (s != null) {
                        if (s.remoteId == 0) {
                            s.remoteId = m.arg0
                            s.opened.complete(true)
                        } else {
                            s.acks.release()
                        }
                    }
                    AdbMessage.WRTE -> if (s != null) {
                        s.incoming.put(m.data)
                        send(AdbMessage(AdbMessage.OKAY, s.localId, s.remoteId))
                    }
                    AdbMessage.CLSE -> if (s != null) {
                        streams.remove(s.localId)
                        s.opened.complete(false)
                        s.remoteClosed()
                    }
                    else -> Unit // 连接建立后的 CNXN/AUTH 等不处理
                }
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    /** 一条流。[read] 阻塞到有数据,流结束返回 null。 */
    inner class AdbStream internal constructor(val localId: Int) : Closeable {
        @Volatile internal var remoteId = 0
        internal val opened = CompletableFuture<Boolean>()
        internal val acks = Semaphore(0)
        internal val incoming = LinkedBlockingQueue<ByteArray>()
        @Volatile private var remoteGone = false
        @Volatile private var localClosed = false

        fun read(): ByteArray? {
            val b = incoming.take()
            if (b === EOF) {
                incoming.put(EOF)
                return null
            }
            return b
        }

        /** 读到对方关闭为止。 */
        fun readAll(): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) out.write(read() ?: return out.toByteArray())
        }

        fun readText(): String = readAll().toString(Charsets.UTF_8)

        fun write(data: ByteArray) {
            var pos = 0
            while (pos < data.size) {
                if (remoteGone || localClosed) throw IOException("stream closed")
                val n = minOf(peerMaxData, data.size - pos)
                send(AdbMessage(AdbMessage.WRTE, localId, remoteId, data.copyOfRange(pos, pos + n)))
                if (!acks.tryAcquire(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) throw IOException("write not acknowledged")
                if (remoteGone) throw IOException("stream closed")
                pos += n
            }
        }

        val inputStream: InputStream get() = object : InputStream() {
            private var buf = ByteArray(0)
            private var off = 0
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, o: Int, len: Int): Int {
                if (len == 0) return 0
                while (off >= buf.size) {
                    buf = this@AdbStream.read() ?: return -1
                    off = 0
                }
                val n = minOf(len, buf.size - off)
                System.arraycopy(buf, off, b, o, n)
                off += n
                return n
            }
        }

        internal fun remoteClosed() {
            remoteGone = true
            opened.complete(false)
            acks.release()
            incoming.put(EOF)
        }

        override fun close() {
            if (localClosed) return
            localClosed = true
            if (!remoteGone && !closed) runCatching { send(AdbMessage(AdbMessage.CLSE, localId, remoteId)) }
            streams.remove(localId)
            remoteClosed()
        }
    }

    companion object {
        private val EOF = ByteArray(0)
        private val HOST_BANNER = "host::\u0000".toByteArray(Charsets.US_ASCII)
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        // DER DigestInfo prefix for SHA-1 (RFC 3447 §9.2) used by AOSP adbd RSA_verify(NID_sha1, token, 20, sig)
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        /** Signs a raw 20-byte ADB AUTH token using PKCS#1 v1.5 RSA (exact match for AOSP/HarmonyOS adbd). */
        internal fun signAdbToken(privateKey: java.security.PrivateKey, token: ByteArray): ByteArray {
            val payload = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
            System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, payload, 0, SHA1_DIGEST_INFO_PREFIX.size)
            System.arraycopy(token, 0, payload, SHA1_DIGEST_INFO_PREFIX.size, token.size)
            val cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, privateKey)
            return cipher.doFinal(payload)
        }

        /** 连上本机 [host]:[port] 的 adbd（支持 Android 11+ TLS 1.3 STLS 以及 鸿蒙/EMUI 无配对码经典 RSA AUTH）。 */
        fun open(
            host: String,
            port: Int,
            tls: AdbTls,
            timeoutMs: Int = 10_000,
            identity: AdbIdentity? = null,
            requireTls: Boolean = identity == null,
        ): AdbConnection {
            val target = AdbHosts.ownSocketAddress(host, port) ?: throw AdbConnectionException(
                AdbConnectionException.Reason.NOT_LOCAL,
                "refusing to connect to $host: adb is only reachable on this device",
            )
            val plain = Socket()
            try {
                plain.tcpNoDelay = true
                plain.connect(target, timeoutMs)
                plain.soTimeout = timeoutMs
            } catch (e: IOException) {
                plain.close()
                throw AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "cannot connect to $host:$port", e)
            }
            try {
                return handshake(plain, target, tls, identity, timeoutMs, requireTls)
            } catch (e: AdbConnectionException) {
                runCatching { plain.close() }
                throw e
            } catch (e: IOException) {
                runCatching { plain.close() }
                throw AdbConnectionException(
                    AdbConnectionException.Reason.PROTOCOL,
                    "ADB handshake I/O error on $host:$port: ${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            } catch (e: Throwable) {
                runCatching { plain.close() }
                throw e
            }
        }

        /**
         * 鸿蒙 HarmonyOS / EMUI 免配对码直连通道（如 `127.0.0.1:5555`）：
         * 直接走经典 ADB RSA `AUTH_TOKEN -> AUTH_SIGNATURE -> AUTH_RSAPUBLICKEY` 握手，无需 6 位配对码！
         */
        fun openLegacyTcp(
            host: String,
            port: Int,
            identity: AdbIdentity,
            timeoutMs: Int = 6_000,
            userPromptTimeoutMs: Int = 25_000,
        ): AdbConnection {
            val target = AdbHosts.ownSocketAddress(host, port) ?: throw AdbConnectionException(
                AdbConnectionException.Reason.NOT_LOCAL,
                "refusing to connect to $host: adb is only reachable on this device",
            )
            val plain = Socket()
            try {
                plain.tcpNoDelay = true
                plain.connect(target, timeoutMs)
                plain.soTimeout = timeoutMs
            } catch (e: IOException) {
                plain.close()
                throw AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "cannot connect to $host:$port", e)
            }
            try {
                return legacyAuthHandshake(plain, identity, timeoutMs, userPromptTimeoutMs)
            } catch (e: AdbConnectionException) {
                runCatching { plain.close() }
                throw e
            } catch (e: IOException) {
                runCatching { plain.close() }
                throw AdbConnectionException(
                    AdbConnectionException.Reason.PROTOCOL,
                    "ADB legacy handshake I/O error on $host:$port: ${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            } catch (e: Throwable) {
                runCatching { plain.close() }
                throw e
            }
        }

        private fun legacyAuthHandshake(
            plain: Socket,
            identity: AdbIdentity,
            timeoutMs: Int,
            userPromptTimeoutMs: Int,
        ): AdbConnection {
            val out = plain.getOutputStream()
            val input = DataInputStream(plain.getInputStream())
            out.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, HOST_BANNER).encode())
            out.flush()
            var msg = AdbMessage.read(input)
                ?: throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "device closed the connection")
            if (msg.command == AdbMessage.CNXN) {
                return finish(plain, input, out, msg, timeoutMs)
            }
            var triedSignature = false
            var sentPublicKey = false
            while (msg.command == AdbMessage.AUTH && msg.arg0 == AUTH_TOKEN) {
                if (!triedSignature) {
                    triedSignature = true
                    val sig = signAdbToken(identity.keyPair.private, msg.data)
                    out.write(AdbMessage(AdbMessage.AUTH, AUTH_SIGNATURE, 0, sig).encode())
                    out.flush()
                } else if (!sentPublicKey) {
                    sentPublicKey = true
                    // Give user time to tap "始终允许 USB 调试" dialog on HarmonyOS / EMUI!
                    plain.soTimeout = userPromptTimeoutMs
                    val pubBytes = (identity.adbPublicKey + "\u0000").toByteArray(Charsets.UTF_8)
                    out.write(AdbMessage(AdbMessage.AUTH, AUTH_RSAPUBLICKEY, 0, pubBytes).encode())
                    out.flush()
                } else {
                    throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device rejected legacy ADB RSA key")
                }
                msg = try {
                    AdbMessage.read(input)
                } catch (e: IOException) {
                    throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "waiting for ADB USB/TCP debug confirmation timed out or rejected", e)
                } ?: throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device closed connection during ADB AUTH")
            }
            if (msg.command == AdbMessage.CNXN) {
                plain.soTimeout = timeoutMs
                return finish(plain, input, out, msg, timeoutMs)
            }
            throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "expected CNXN after legacy AUTH, got $msg")
        }

        private fun handshake(
            plain: Socket,
            target: InetSocketAddress,
            tls: AdbTls,
            identity: AdbIdentity?,
            timeoutMs: Int,
            requireTls: Boolean,
        ): AdbConnection {
            val out = plain.getOutputStream()
            val inputStream = DataInputStream(plain.getInputStream())
            out.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, HOST_BANNER).encode())
            out.flush()
            val first = AdbMessage.read(inputStream)
                ?: throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "device closed the connection")
            // A stale, reused port must never downgrade wireless debugging or trigger RSA authorization.
            if (requireTls && first.command != AdbMessage.STLS) {
                throw AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "wireless debugging requires STLS")
            }
            return when (first.command) {
                AdbMessage.CNXN -> finish(plain, inputStream, out, first, timeoutMs)
                AdbMessage.AUTH -> {
                    val id = identity ?: throw AdbConnectionException(
                        AdbConnectionException.Reason.UNAUTHORIZED,
                        "device requested legacy ADB AUTH but no identity was provided",
                    )
                    var msg = first
                    var triedSig = false
                    var sentPub = false
                    while (msg.command == AdbMessage.AUTH && msg.arg0 == AUTH_TOKEN) {
                        if (!triedSig) {
                            triedSig = true
                            val sig = signAdbToken(id.keyPair.private, msg.data)
                            out.write(AdbMessage(AdbMessage.AUTH, AUTH_SIGNATURE, 0, sig).encode())
                            out.flush()
                        } else if (!sentPub) {
                            sentPub = true
                            plain.soTimeout = maxOf(timeoutMs, 25_000)
                            val pubBytes = (id.adbPublicKey + "\u0000").toByteArray(Charsets.UTF_8)
                            out.write(AdbMessage(AdbMessage.AUTH, AUTH_RSAPUBLICKEY, 0, pubBytes).encode())
                            out.flush()
                        } else {
                            throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device rejected ADB RSA key")
                        }
                        msg = AdbMessage.read(inputStream)
                            ?: throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device closed during ADB AUTH")
                    }
                    if (msg.command != AdbMessage.CNXN) {
                        throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "expected CNXN after AUTH, got $msg")
                    }
                    plain.soTimeout = timeoutMs
                    finish(plain, inputStream, out, msg, timeoutMs)
                }
                AdbMessage.STLS -> {
                    out.write(AdbMessage(AdbMessage.STLS, AdbMessage.STLS_VERSION, 0).encode())
                    out.flush()
                    val ssl = try {
                        tls.wrap(plain, target, client = true)
                    } catch (e: IOException) {
                        throw AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "TLS handshake failed", e)
                    }
                    val input = DataInputStream(ssl.inputStream)
                    // TLS 1.3 里设备拒绝客户端证书发生在握手之后,表现为读第一个包时出错或断开。
                    // 客户端分不清是 adbd 不认这把钥匙,还是另一个服务接住了这次握手,由调用方再试(见 AdbConnectPort)
                    val cnxn = try {
                        AdbMessage.read(input)
                    } catch (e: SSLException) {
                        throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "TLS rejected our certificate (key not paired, or another service took the handshake)", e)
                    } catch (e: IOException) {
                        if (e is java.net.SocketTimeoutException) throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "no CNXN from device", e)
                        null
                    } ?: throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device closed the connection after TLS (key not paired?)")
                    if (cnxn.command != AdbMessage.CNXN) throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "expected CNXN, got $cnxn")
                    finish(ssl, input, ssl.outputStream, cnxn, timeoutMs)
                }
                else -> throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "unexpected $first")
            }
        }

        private fun finish(socket: Socket, input: DataInputStream, out: OutputStream, cnxn: AdbMessage, timeoutMs: Int): AdbConnection {
            socket.soTimeout = 0
            val banner = cnxn.data.toString(Charsets.UTF_8).trimEnd('\u0000')
            val maxData = if (cnxn.arg1 in 1..AdbMessage.MAX_PAYLOAD) cnxn.arg1 else 4096
            return AdbConnection(socket, input, out, banner, cnxn.arg0, maxData, timeoutMs)
        }
    }
}
