// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test

/** Real loopback sockets, fixed in-process handlers. No model, DNS or external requests. */
class LoopbackGatewayTest {
    private class Fixture(
        workers: Int = 16, capacity: Int = 128, queueMs: Long = 10_000L,
        writeTimeoutMs: Long = 30_000L,
        val onModel: ((LoopbackReply) -> Unit)? = null,
    ) : Closeable {
        private val ipv4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val listener = ServerSocket(0, 160, ipv4)
        private val clients = mutableListOf<Socket>()
        val owner = AtomicReference(Any())
        val blocked = CountDownLatch(workers)
        val release = CountDownLatch(1)
        val entered = ConcurrentHashMap.newKeySet<String>()
        val duplicates = AtomicInteger()
        val gateway = LoopbackGateway(
            owner = { owner.get() },
            authorize = { _, auth -> auth == "Bearer fixture" },
            modelPath = { it == "/v1/responses" },
            reject = { output, status -> output.write("rejected:$status".toByteArray()) },
            handle = request@{ _, req, metadata, out ->
                val id = req.body.decodeToString()
                if (!entered.add(id)) duplicates.incrementAndGet()
                if (req.path == "/v1/responses") {
                    if (onModel != null) return@request onModel.invoke(out as LoopbackReply)
                    blocked.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                out.write("$id/$metadata".toByteArray())
                out.flush()
                if (id == "tool-failure") throw java.io.IOException("disconnected after dispatch")
            },
            modelWorkers = workers, modelCapacity = capacity, queueMs = queueMs,
            writeTimeoutMs = writeTimeoutMs,
        )
        fun request(
            id: String, path: String = "/v1/responses", credential: String = "fixture",
            smallWindow: Boolean = false,
        ): Socket {
            val client = Socket()
            if (smallWindow) client.receiveBufferSize = 4096
            client.connect(InetSocketAddress(ipv4, listener.localPort))
            clients.add(client)
            client.soTimeout = 5_000
            val wire = "POST $path HTTP/1.1\r\nAuthorization: Bearer $credential\r\n" +
                "X-Codex-Turn-Metadata: turn-$id\r\nContent-Length: ${id.length}\r\n\r\n$id"
            client.getOutputStream().write(wire.toByteArray())
            val peer = listener.accept()
            if (smallWindow) peer.sendBufferSize = 4096
            gateway.accept(peer)
            return client
        }
        override fun close() {
            release.countDown()
            gateway.close()
            clients.forEach { it.close() }
            listener.close()
        }
    }

    private fun Socket.reply() = use { it.getInputStream().readBytes().decodeToString() }

    @Test fun inferenceAndGapsBetweenFramesMayOutlastTheWriteTimeout() {
        val entered = CountDownLatch(1)
        Fixture(workers = 1, writeTimeoutMs = 100) { out ->
            entered.countDown()
            Thread.sleep(300)
            out.write("first".toByteArray())
            out.flush()
            Thread.sleep(300)
            out.write("last".toByteArray())
            out.flush()
        }.use { f ->
            val client = f.request("idle")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            client.shutdownOutput() // Request fully accepted. Its response is still wanted.
            assertEquals("firstlast", client.reply())
            assertEquals(0, f.duplicates.get())
        }
    }

    @Test fun blockedFlushIsReleasedWithoutTakingTheWriterLockOrAppendingAnError() {
        val closed = CountDownLatch(1)
        val sink = object : java.io.ByteArrayOutputStream() {
            override fun flush() {
                check(closed.await(3, TimeUnit.SECONDS))
                throw java.io.IOException("closed")
            }
        }
        val socket = object : Socket() {
            override fun getOutputStream() = sink
            override fun close() = closed.countDown()
        }
        val reply = LoopbackReply(socket, "".byteInputStream().buffered(), writeTimeoutMs = 100)
        reply.startStream("header".toByteArray(), "resp_fixture") {}
        assertThrows(java.io.IOException::class.java) { reply.flush() }
        reply.finishStream()
        assertEquals("header", sink.toString("UTF-8"))
    }

    @Test fun stalledReadersReleaseAllModelWorkersWithoutClosingOtherClientsOrReplaying() {
        val starts = AtomicInteger()
        val writing = CountDownLatch(2)
        val failed = CountDownLatch(2)
        val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }
        Fixture(workers = 2, writeTimeoutMs = 350) { out ->
            val ordinal = starts.incrementAndGet()
            if (ordinal <= 2) {
                writing.countDown()
                try {
                    // One large direct write path and many buffered writes must
                    // both be bounded even if neither client drains its socket.
                    if (ordinal == 1) repeat(256) { out.write(chunk) }
                    else repeat(2048) {
                        out.write(chunk, 0, 8192)
                        out.flush()
                    }
                } catch (error: java.io.IOException) {
                    failed.countDown()
                    throw error
                }
            } else {
                out.write("done".toByteArray())
                out.flush()
            }
        }.use { f ->
            repeat(2) { f.request("stalled-$it", smallWindow = true) }
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            val waiting = (1..8).map { f.request("waiting-$it") }
            assertEquals("tool/turn-tool", f.request("tool", "/mcp").reply())
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            waiting.forEach { assertEquals("done", it.reply()) }
            assertEquals(10, starts.get())
            assertEquals(0, f.duplicates.get())
        }
    }

    @Test fun outerCancellationAfterStreamingDoesNotLeaveBareEofOrReplayWork() {
        Fixture(workers = 1) { out ->
            val delivery = ManagedResponsesStream.Delivery()
            ManagedResponsesStream.forwardNative(out, "fixture", buildJsonObject {}, delivery, null) { turn ->
                turn.text("first")
                turn.toolStart("call_1", "send")
                turn.toolArguments(0, """{"order":"private"}""")
                delivery.claimError() // the caller returned before the provider's callback
            }
        }.use { f ->
            val wire = f.request("one").reply()
            assertTrue(wire.startsWith("HTTP/1.1 200 OK"))
            assertTrue(wire.contains("event: response.created"))
            assertEquals(1, wire.lines().count { it == "event: response.failed" })
            assertTrue(wire.endsWith("\n\n"))
            assertTrue(wire.contains("stream_context_changed"))
            assertFalse(wire.contains("response.completed"))
            assertFalse(wire.contains("private"))
            assertFalse(wire.contains("function_call"))
            assertEquals(0, f.duplicates.get())
        }
    }

    @Test fun finalizationNeverAddsFailureToSuccessfulOrFailedReply() {
        for (success in listOf(false, true)) {
            Fixture(workers = 1) { out ->
                val delivery = ManagedResponsesStream.Delivery()
                ManagedResponsesStream.forwardNative(out, "fixture", buildJsonObject {}, delivery, null) { turn ->
                    turn.text("内容".repeat(16000))
                    if (success) turn.finish(1, 1, null, null) else throw java.io.EOFException()
                }
            }.use { f ->
                val wire = f.request("one").reply()
                assertEquals(if (success) 1 else 0, wire.lines().count { it == "event: response.completed" })
                assertEquals(if (success) 0 else 1, wire.lines().count { it == "event: response.failed" })
                assertFalse(wire.contains("stream_context_changed"))
                assertTrue(wire.endsWith("\n\n"))
                wire.lineSequence().filter { it.startsWith("data: ") }.forEach {
                    kotlinx.serialization.json.Json.parseToJsonElement(it.removePrefix("data: "))
                }
            }
        }
    }

    @Test fun revokingStreamDiscardsOnlyCompleteUnsentFramesAndRejectsLateWriters() {
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n"
        val large = "data: " + "中文".repeat(15000) + "\n\n"
        for (spill in listOf(true, false)) {
            val blocked = CountDownLatch(1)
            Fixture(workers = 1) { out ->
                out.startStream(header.toByteArray(), "resp_fixture") {}
                if (spill) out.writeStreamEvent(okio.Buffer().writeUtf8(large), false)
                out.writeStreamEvent(okio.Buffer().writeUtf8("data: private\n\n"), false)
                out.finishStream()
                try {
                    out.writeStreamEvent(okio.Buffer().writeUtf8("data: late\n\n"), true)
                } catch (_: IllegalStateException) {
                    blocked.countDown()
                }
            }.use { f ->
                val wire = f.request("one").reply()
                assertTrue(blocked.await(1, TimeUnit.SECONDS))
                val prefix = header + (if (spill) large else "")
                assertTrue(wire.startsWith(prefix + "event: response.failed\n"))
                assertEquals(1, wire.lines().count { it == "event: response.failed" })
                assertFalse(wire.contains("private"))
                assertFalse(wire.contains("late"))
                assertTrue(wire.endsWith("\n\n"))
            }
        }
    }

    @Test fun explicitStopOfManagedStreamDoesNotInjectAnError() {
        val actions = MobileTurnActions()
        val stopped = CountDownLatch(1)
        Fixture(workers = 1) { out ->
            actions.claim("one", "turn").use { lease ->
                out.inference = lease
                val delivery = ManagedResponsesStream.Delivery()
                ManagedResponsesStream.forwardNative(out, "fixture", buildJsonObject {}, delivery, null) { turn ->
                    turn.text("visible")
                    actions.receive("SOL_ACTION interrupt " + actions.key("one", "turn"))
                    delivery.claimError()
                    stopped.countDown()
                }
            }
        }.use { f ->
            val client = f.request("one")
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            client.shutdownOutput()
            val wire = client.reply()
            assertTrue(wire.contains("event: response.created"))
            assertFalse(wire.contains("response.failed"))
            assertFalse(wire.contains("response.completed"))
        }
    }

    @Test fun explicitStopCancelsUpstreamImmediatelyButNeverRacesTheCliWithEofOr409() {
        for (streaming in listOf(true, false)) {
            val actions = MobileTurnActions()
            val key = actions.key("one", "turn")
            val cancelled = CountDownLatch(1)
            Fixture(workers = 1) { out ->
                actions.claim("one", "turn").use { lease ->
                    out.inference = lease
                    lease.onInferenceInterrupt { cancelled.countDown() }
                    if (streaming) {
                        out.write('x'.code)
                        out.flush()
                    }
                    actions.receive("SOL_ACTION interrupt $key")
                    if (!streaming) {
                        out.write("409".toByteArray())
                        out.flush()
                    }
                }
            }.use { f ->
                val client = f.request("one")
                assertTrue(cancelled.await(3, TimeUnit.SECONDS))
                if (streaming) assertEquals('x'.code, client.getInputStream().read())
                client.soTimeout = 70
                assertThrows(java.net.SocketTimeoutException::class.java) { client.getInputStream().read() }
                client.shutdownOutput() // CLI has now processed its interrupt
                client.soTimeout = 300
                assertEquals(if (streaming) "" else "409", client.reply())
                assertEquals(setOf("one"), f.entered)
            }
        }
    }

    @Test fun genuineDisconnectWrongTurnSteerAndShutdownKeepTheOriginalError() {
        for (reason in listOf("disconnect", "wrong", "steer", "shutdown", "unacknowledged")) {
            val actions = MobileTurnActions()
            val ready = CountDownLatch(1)
            Fixture(workers = 1) { out ->
                actions.claim("one", "turn").use { lease ->
                    out.inference = lease
                    val key = actions.key("one", "turn")
                    when (reason) {
                        "wrong" -> actions.receive("SOL_ACTION interrupt ${actions.key("other", "turn")}")
                        "steer" -> actions.receive("SOL_ACTION steer $key")
                        "shutdown" -> actions.close()
                        "unacknowledged" -> actions.receive("SOL_ACTION interrupt $key")
                    }
                    ready.countDown()
                    out.write("response.failed".toByteArray())
                    out.flush()
                }
            }.use { f ->
                val client = f.request("one")
                assertTrue(ready.await(3, TimeUnit.SECONDS))
                client.soTimeout = if (reason == "unacknowledged") 2000 else 300
                assertEquals("response.failed", client.reply())
                assertEquals(setOf("one"), f.entered)
            }
        }
    }

    @Test fun coordinatorAnd128AgentsLeaveToolsResponsiveAndDoNotMixRequests() {
        Fixture().use { f ->
            val pending = (0..128).map { f.request("id-$it") }
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            assertEquals(16, f.entered.size)
            assertEquals("tool-failure/turn-tool-failure", f.request("tool-failure", "/mcp").reply())
            assertEquals("control/turn-control", f.request("control", "/mcp").reply())
            assertEquals("rejected:401", f.request("wrong", credential = "invalid").reply())
            f.release.countDown()
            pending.forEachIndexed { i, socket -> assertEquals("id-$i/turn-id-$i", socket.reply()) }
            assertEquals(131, f.entered.size)
            assertEquals(0, f.duplicates.get())
            f.gateway.close()
            assertEquals(0, f.gateway.outstanding)
        }
    }

    @Test fun expiredRequestsAreNeverDeliveredAfterTheLaneDrains() {
        Fixture(workers = 1, queueMs = 200).use { f ->
            val first = f.request("first")
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            assertEquals("rejected:429", f.request("expired").reply())
            f.release.countDown()
            assertEquals("first/turn-first", first.reply())
            assertEquals("new/turn-new", f.request("new").reply())
            assertEquals(setOf("first", "new"), f.entered)
        }
    }

    @Test fun cancellationWithAFullyBufferedBodyCannotLaunchALateRequest() {
        Fixture(workers = 1).use { f ->
            val first = f.request("first")
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            f.request("abandoned").close()
            Thread.sleep(50) // Simulate the queue being occupied when the client exits.
            f.release.countDown()
            assertEquals("first/turn-first", first.reply())
            assertEquals("new/turn-new", f.request("new").reply())
            assertEquals(setOf("first", "new"), f.entered)
        }
    }

    @Test fun queuedFinCannotProveTheCliStillWantsToPayForAnInference() {
        Fixture(workers = 1).use { f ->
            val first = f.request("first")
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            // The Codex transport stays duplex. A TCP half-close is indistinguishable
            // from a cancelled, fully buffered turn, so never charge on a queued FIN.
            val stale = f.request("stale")
            stale.shutdownOutput()
            Thread.sleep(50)
            f.release.countDown()
            assertEquals("first/turn-first", first.reply())
            assertEquals("", stale.reply())
            assertEquals(setOf("first"), f.entered)
        }
    }

    @Test fun shutdownDetachesRequestsBeforeCallbacksAndRejectsConcurrentRegistrations() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = ConcurrentHashMap.newKeySet<Int>()
        val duplicate = AtomicInteger()
        lateinit var active: TurnRequests<Int>
        active = TurnRequests { id ->
            if (!cancelled.add(id)) duplicate.incrementAndGet()
            active.remove(id)
            if (id == 0) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                error("one failed cancellation must not lose other requests")
            }
        }
        active.add(-1)
        active.remove(-1)
        repeat(129) { active.add(it) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val closing = pool.submit { active.close() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit { active.add(129) }.get(2, TimeUnit.SECONDS)
            assertTrue(129 in cancelled)
            release.countDown()
            closing.get(5, TimeUnit.SECONDS)
            active.close()
            assertEquals((0..129).toSet(), cancelled)
            assertEquals(0, duplicate.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun turnInterruptCancelsOnlyItsOwnPendingAdmissionAndNeverStartsAnInference() {
        val actions = MobileTurnActions()
        val waiting = CountDownLatch(2)
        val grant = CompletableDeferred<Unit>()
        val sent = ConcurrentHashMap.newKeySet<String>()
        val pool = Executors.newFixedThreadPool(2)
        fun send(thread: String) = pool.submit<Boolean> {
            try {
                runManagedTurn(actions, thread, "t", null) {
                    waiting.countDown()
                    grant.await()
                    sent.add(thread)
                }
            } catch (_: CancellationException) {
                false
            }
        }
        try {
            val stopped = send("first")
            val other = send("second")
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            actions.receive("SOL_ACTION interrupt ${actions.key("first", "t")}")
            assertFalse(stopped.get(5, TimeUnit.SECONDS))
            grant.complete(Unit)
            assertTrue(other.get(5, TimeUnit.SECONDS))
            assertFalse(send("first").get(5, TimeUnit.SECONDS))
            assertEquals(setOf("second"), sent)
        } finally {
            actions.close()
            grant.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun interruptStopsOnlyMatchingInferenceIncludingRacingCallsAndQueuedRequests() {
        val actions = MobileTurnActions()
        val cancelled = mutableListOf<String>()
        val stopped = actions.claim("first", "t")
        val sibling = actions.claim("second", "t")
        val next = actions.claim("first", "next")
        stopped.onInferenceInterrupt { cancelled += "in-flight" }
        sibling.onInferenceInterrupt { cancelled += "sibling" }
        next.onInferenceInterrupt { cancelled += "other-turn" }
        actions.receive("SOL_ACTION interrupt ${actions.key("first", "t")}")
        stopped.onInferenceInterrupt { cancelled += "racing" }
        actions.claim("first", "t").use { it.onInferenceInterrupt { cancelled += "queued" } }
        assertTrue(stopped.job.isCancelled)
        assertTrue(sibling.job.isActive && next.job.isActive)
        stopped.close()
        sibling.close()
        next.close()
        actions.close()
        assertEquals(listOf("in-flight", "racing", "queued"), cancelled)
    }

    @Test fun queuedWorkNeverCrossesSessionBoundary() {
        Fixture(workers = 1).use { f ->
            val first = f.request("first")
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            val stale = f.request("stale")
            f.owner.set(Any())
            f.release.countDown()
            first.reply()
            assertEquals("rejected:401", stale.reply())
            assertEquals("new/turn-new", f.request("new").reply())
            assertFalse(f.entered.contains("stale"))
        }
    }

    @Test fun shutdownDrainsAllQueuedRequestsAndClosesAcceptedSockets() {
        Fixture(workers = 1).use { f ->
            f.request("first")
            assertTrue(f.blocked.await(5, TimeUnit.SECONDS))
            repeat(128) { f.request("late-$it") }
            f.gateway.close()
            f.gateway.close()
            assertEquals(0, f.gateway.outstanding)
            assertEquals(setOf("first"), f.entered)
        }
    }
}
