package ai.sol.next.bridge

import ai.sol.next.core.net.SolSharedHttp
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** CONNECT-only adapter lets the Linux CLI use Android DNS without exposing another app's network session. */
internal class CodexLoopbackProxy(private val targets:Set<String>):Closeable {
    private val listener=ServerSocket(0,16,InetAddress.getByName("127.0.0.1"))
    private val token=ByteArray(32).also {SecureRandom().nextBytes(it)}.joinToString(""){"%02x".format(it)}
    private val auth="Basic "+Base64.getEncoder().encodeToString("sol:$token".toByteArray())
    private val sockets=ConcurrentHashMap.newKeySet<Socket>()
    val denied=ConcurrentHashMap.newKeySet<String>()
    val address get()="http://sol:$token@127.0.0.1:${listener.localPort}"
    fun redact(s:String)=s.replace(token,"[proxy credential]").replace(auth,"[proxy credential]")
    init {
        thread(name="sol-codex-connect",isDaemon=true) {
            while(!listener.isClosed) {
                val socket=try {listener.accept()}catch(_:Exception){break}
                runCatching { socket.tcpNoDelay = true }
                sockets+=socket
                thread(name="sol-codex-tunnel",isDaemon=true) {
                    socket.use { client ->
                        try {
                            client.soTimeout=600_000
                            val input=BufferedInputStream(client.getInputStream())
                            val request=line(input).split(' ')
                            val headers=linkedMapOf<String,String>()
                            var count=0
                            while(true) {
                                val row=line(input)
                                if(row.isEmpty())break
                                check(++count<=80)
                                headers[row.substringBefore(':').lowercase()]=row.substringAfter(':',"").trim()
                            }
                            val given=headers["proxy-authorization"].orEmpty()
                            if(!MessageDigest.isEqual(auth.toByteArray(),given.toByteArray()) || request.firstOrNull()!="CONNECT") {
                                client.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\nConnection: close\r\n\r\n".toByteArray())
                                return@thread
                            }
                            val uri=URI("https://"+request.getOrNull(1).orEmpty())
                            val host=uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase().orEmpty()
                            val port=uri.port.takeIf {it>0} ?: 443
                            if("$host:$port" !in targets) {
                                denied+=host
                                client.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                                return@thread
                            }
                            val upstream = connectFast(host, port)
                            upstream.use { remote ->
                                sockets+=remote
                                remote.soTimeout=600_000
                                SolSharedHttp.tuneLowLatencySocket(remote)
                                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                                val sender=thread(name="sol-codex-tunnel-send",isDaemon=true) {
                                    runCatching {input.copyTo(remote.getOutputStream())}
                                    runCatching {remote.shutdownOutput()}
                                }
                                runCatching {remote.getInputStream().copyTo(client.getOutputStream())}
                                runCatching {client.shutdownOutput()}
                                remote.close();sender.join(1000)
                                sockets-=remote
                            }
                        } catch(_:Exception) { /* Closing an owned process also closes its tunnels. */ }
                        finally {sockets-=client}
                    }
                }
            }
        }
    }
    private fun connectFast(host: String, port: Int): Socket {
        val addrs = runCatching { ai.sol.next.core.net.SolSharedHttp.resilientDns.lookup(host) }
            .getOrDefault(emptyList())
        if (addrs.isEmpty()) {
            return Socket().apply {
                SolSharedHttp.tuneLowLatencySocket(this)
                connect(InetSocketAddress(host, port), 15_000)
                SolSharedHttp.tuneLowLatencySocket(this)
            }
        }
        var lastError: Exception? = null
        val perAttemptMs = if (addrs.size > 1) 6_000 else 15_000
        for (addr in addrs) {
            val s = Socket()
            try {
                SolSharedHttp.tuneLowLatencySocket(s)
                s.connect(InetSocketAddress(addr, port), perAttemptMs)
                SolSharedHttp.tuneLowLatencySocket(s)
                return s
            } catch (e: Exception) {
                runCatching { s.close() }
                lastError = e
            }
        }
        throw lastError ?: java.io.IOException("Failed to connect to $host:$port")
    }
    override fun close() {
        runCatching {listener.close()}
        sockets.forEach {runCatching {it.close()}}
        sockets.clear()
    }
    private fun line(input:BufferedInputStream):String {
        val out=StringBuilder()
        while(out.length<16384) {
            val b=input.read()
            check(b>=0)
            if(b==10)return out.toString().trimEnd('\r')
            out.append(b.toChar())
        }
        error("Proxy header too large")
    }
}
