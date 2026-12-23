// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.adb

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Test

class WirelessTransportTest {
    private fun checkRefusal(response: AdbMessage) {
        val id = AdbIdentity.generate("test@local")
        val tls = AdbTls(id, KeyingMaterialExporter { _, _, _ -> error("unexpected export") })
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val reply = FutureTask {
                server.accept().use { peer ->
                    peer.soTimeout = 3000
                    val source = DataInputStream(peer.getInputStream())
                    assertEquals(AdbMessage.CNXN, AdbMessage.read(source)?.command)
                    peer.getOutputStream().write(response.encode())
                    source.read()
                }
            }
            thread(isDaemon = true) { reply.run() }
            val failure = runCatching {
                AdbConnection.open("127.0.0.1", server.localPort, tls, 2000, id, requireTls = true).close()
            }.exceptionOrNull()
            assertEquals(AdbConnectionException.Reason.TLS_FAILED, (failure as? AdbConnectionException)?.reason)
            assertEquals(-1, reply.get(4, TimeUnit.SECONDS))
        }
    }

    @Test fun wirelessIgnoresPlaintextBanner() =
        checkRefusal(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, 4096))

    @Test fun wirelessRefusesLegacyAuthenticationBeforeSendingAnyIdentity() =
        checkRefusal(AdbMessage(AdbMessage.AUTH, 1, 0, ByteArray(20)))
}
