package ai.sol.next.bridge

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
                            Socket().use { upstream ->
                                sockets+=upstream
                                upstream.soTimeout=600_000
                                upstream.connect(InetSocketAddress(host,port),15000)
                                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                                val sender=thread(name="sol-codex-tunnel-send",isDaemon=true) {
                                    runCatching {input.copyTo(upstream.getOutputStream())}
                                    runCatching {upstream.shutdownOutput()}
                                }
                                runCatching {upstream.getInputStream().copyTo(client.getOutputStream())}
                                runCatching {client.shutdownOutput()}
                                upstream.close();sender.join(1000)
                                sockets-=upstream
                            }
                        } catch(_:Exception) { /* Closing an owned process also closes its tunnels. */ }
                        finally {sockets-=client}
                    }
                }
            }
        }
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
