package ai.sol.next.bridge

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlin.concurrent.thread

class CodexLoopbackProxyTest {
    private fun headers(s:Socket):String {
        val bytes=ArrayList<Byte>()
        while(bytes.size<8192) {
            val n=s.getInputStream().read()
            check(n>=0);bytes+=n.toByte()
            if(bytes.size>=4 && bytes.takeLast(4)==listOf<Byte>(13,10,13,10))break
        }
        return bytes.toByteArray().decodeToString()
    }
    private fun connect(proxy:CodexLoopbackProxy,target:String,authorized:Boolean):Pair<Socket,String> {
        val url=proxy.address.toHttpUrl()
        val auth=if(authorized)"Proxy-Authorization: Basic "+Base64.getEncoder().encodeToString("${url.username}:${url.password}".toByteArray())+"\r\n" else ""
        val socket=Socket("127.0.0.1",url.port).apply {soTimeout=3000}
        socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n$auth\r\n".toByteArray())
        return socket to headers(socket)
    }
    @Test fun authenticatedOwnedTunnelForwardsBytesOnlyToTheAuthorizedTarget() {
        ServerSocket(0).use { upstream ->
            val peer=thread {
                upstream.accept().use { socket ->
                    val data=ByteArray(4)
                    check(socket.getInputStream().read(data)==4)
                    socket.getOutputStream().write(data)
                }
            }
            CodexLoopbackProxy(setOf("127.0.0.1:${upstream.localPort}")).use { proxy ->
                val (client,response)=connect(proxy,"127.0.0.1:${upstream.localPort}",true)
                client.use {
                    assertTrue(response.startsWith("HTTP/1.1 200"))
                    it.getOutputStream().write("PING".toByteArray())
                    val got=ByteArray(4)
                    assertEquals(4,it.getInputStream().read(got))
                    assertEquals("PING",got.decodeToString())
                }
            }
            peer.join(3000);assertFalse(peer.isAlive)
        }
    }
    @Test fun otherAppsAndUndeclaredTargetsAreRejectedWithoutForwarding() {
        CodexLoopbackProxy(setOf("example.org:443")).use { proxy ->
            val (unauthorized,a)=connect(proxy,"example.org:443",false)
            unauthorized.close();assertTrue(a.startsWith("HTTP/1.1 407"))
            val (blocked,b)=connect(proxy,"not-approved.invalid:443",true)
            blocked.close();assertTrue(b.startsWith("HTTP/1.1 403"))
            assertEquals(setOf("not-approved.invalid"),proxy.denied)
        }
    }
}
