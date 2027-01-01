// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okio.AsyncTimeout

private const val WRITE_TIMEOUT_MS = 30_000L

// Arm Okio's shared watchdog only below the response buffer, while a socket
// write is in progress. It must not take LoopbackReply's lock to release a
// blocked writer. A large response gets a fresh deadline as each chunk drains.
private class LoopbackSocketOutput(private val socket: Socket, timeoutMs: Long) : OutputStream() {
    private val output = socket.getOutputStream()
    private val deadline = object : AsyncTimeout() {
        override fun timedOut() {
            runCatching { socket.close() }
        }
    }.apply { timeout(timeoutMs, TimeUnit.MILLISECONDS) }

    override fun write(b: Int) = deadline.withTimeout { output.write(b) }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var start = off
        var remaining = len
        do {
            val size = minOf(remaining, 64 * 1024)
            deadline.withTimeout { output.write(b, start, size) }
            start += size
            remaining -= size
        } while (remaining > 0)
    }

    override fun flush() = deadline.withTimeout { output.flush() }
    override fun close() = output.close()
}

// A per-lease callback also runs immediately if the interrupt raced registration.
// A lease completing normally must not cancel an already delivered response.
internal fun MobileTurnActions.Lease.onInferenceInterrupt(cancel: () -> Unit) {
    job.invokeOnCompletion { failure ->
        if (failure != null) runCatching(cancel)
    }
}

/**
 * boot.cjs revokes tool and model leases before writing turn/interrupt to stdio.
 * Cancel upstream immediately, but do not race the CLI's cancellation with our
 * HTTP error or EOF. The request body is consumed and the CLI keeps this socket
 * duplex until it drops its HTTP request. Wait only for this exact turn, once.
 * If the CLI stays connected, preserve the original HTTP error or incomplete
 * SSE. Never synthesize response.completed, discard a real error or replay work.
 */
internal class LoopbackReply(
    private val socket: Socket,
    private val input: BufferedInputStream,
    writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) : BufferedOutputStream(LoopbackSocketOutput(socket, writeTimeoutMs), 32 * 1024) {
    @Volatile var inference: MobileTurnActions.Lease? = null
    private var waited = false

    fun awaitClientStop() {
        if (inference?.userInterrupted != true) return
        synchronized(this) {
            if (waited) return
            waited = true
            try {
                socket.soTimeout = 500
                input.read() // FIN, reset or timeout. No further requests on this socket.
            } catch (_: java.io.IOException) {
                // A timeout falls through to the same unmodified error/EOF.
            }
        }
    }

    // Cancellation can return the handler to the gateway before the provider
    // callback unwinds. Keep HTTP commitment and frame boundaries on this socket.
    private var openResponse: String? = null
    private var pendingHeader: ByteArray? = null

    @Synchronized fun startStream(header: ByteArray, id: String, commit: () -> Unit) {
        commit()
        write(header)
        openResponse = id
        pendingHeader = header
    }

    @Synchronized fun writeStreamEvent(event: okio.Buffer, terminal: Boolean) {
        check(openResponse != null && inference?.job?.isCancelled != true)
        try {
            // Okio writes in segments. Do not strand a partial frame in the
            // discardable buffer if a large event crossed the socket boundary.
            val spill = event.size > buf.size - count
            if (spill) flush()
            event.writeTo(this)
            if (terminal || spill) flush()
            if (terminal) openResponse = null
        } catch (failure: Exception) {
            openResponse = null // a broken downstream cannot accept a second envelope
            throw failure
        }
    }

    @Synchronized fun finishStream() {
        val id = openResponse ?: return
        openResponse = null
        count = 0 // discard any unsent text or tools belonging to the revoked grant
        if (inference?.userInterrupted == true) return
        pendingHeader?.let { write(it) }
        write(ManagedResponsesStream.contextChanged(id))
        flush()
    }

    @Synchronized override fun flush() {
        awaitClientStop()
        try {
            super.flush()
            pendingHeader = null
        } catch (failure: java.io.IOException) {
            openResponse = null
            throw failure
        }
    }
}

/**
 * One instance per listening socket. Keep a burst of 128 agents plus the coordinator
 * bounded without creating 128 Android worker threads. A slow inference can never
 * consume a control worker. Neither queued work nor its credentials survive a restart.
 */
internal class LoopbackGateway<T : Any>(
    private val owner: () -> T?,
    private val authorize: (T, String) -> Boolean,
    private val modelPath: (String) -> Boolean,
    private val reject: (OutputStream, Int) -> Unit,
    private val handle: (T, LoopbackHttp.Request, String, OutputStream) -> Unit,
    modelWorkers: Int = 16,
    modelCapacity: Int = 128,
    private val queueMs: Long = 150_000L,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) : Closeable {
    private val closed = AtomicBoolean()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private fun threads(name: String) = ThreadFactory { r ->
        Thread(r, "sol-rt-$name").apply { isDaemon = true }
    }
    private fun lane(name: String, workers: Int, queued: Int) =
        ThreadPoolExecutor(workers, workers, 45, TimeUnit.SECONDS,
            ArrayBlockingQueue(queued), threads(name)).apply { allowCoreThreadTimeOut(true) }

    private val headers = lane("header", 4, 160)
    private val models = lane("model", modelWorkers, modelCapacity)
    private val tools = lane("tool", 12, 32)
    private val timer = ScheduledThreadPoolExecutor(1, threads("expiry")).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }

    internal val outstanding get() = sockets.size

    private fun finish(socket: Socket) {
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    private fun refuse(socket: Socket, status: Int) {
        try {
            if (!closed.get()) runCatching { reject(LoopbackSocketOutput(socket, writeTimeoutMs), status) }
        } finally {
            finish(socket)
        }
    }

    // Removal from a lane is the only way a timer owns a socket. Once dequeued,
    // only the handler may respond. Never race an error with a started SSE stream.
    private fun submit(socket: Socket, lane: ThreadPoolExecutor, timeoutMs: Long, run: () -> Unit) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val job = object : Runnable {
            lateinit var alarm: ScheduledFuture<*>
            override fun run() {
                alarm.cancel(false)
                if (closed.get()) return finish(socket)
                if (System.nanoTime() - deadline >= 0) return refuse(socket, 429)
                try {
                    run.invoke()
                } catch (e: LoopbackHttp.Failure) {
                    refuse(socket, e.status)
                } catch (_: Exception) {
                    finish(socket)
                }
            }
        }
        try {
            job.alarm = timer.schedule({
                if (lane.remove(job)) refuse(socket, 429)
            }, timeoutMs, TimeUnit.MILLISECONDS)
            try {
                lane.execute(job)
            } catch (e: RejectedExecutionException) {
                job.alarm.cancel(false)
                throw e
            }
        } catch (_: RejectedExecutionException) {
            refuse(socket, 429)
        }
    }

    // The local CLI keeps the duplex connection open until its response arrives.
    // A queued body may already be entirely buffered when the CLI cancels the turn.
    // Check for a trailing FIN/reset only on the slow path, never poll a live stream.
    private fun abandoned(socket: Socket, input: BufferedInputStream): Boolean {
        socket.soTimeout = 2
        return try {
            input.read() == -1
        } catch (_: SocketTimeoutException) {
            false
        } finally {
            socket.soTimeout = 180_000
        }
    }

    fun accept(socket: Socket) {
        val acceptedAt = System.nanoTime()
        sockets.add(socket)
        if (closed.get()) return finish(socket)
        val expected = owner() ?: return refuse(socket, 401)
        submit(socket, headers, 15_000L) head@{
            socket.tcpNoDelay = true
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream(), 8 * 1024)
            var metadata = ""
            var auth = ""
            fun valid() = !closed.get() && owner() === expected && authorize(expected, auth)
            val header = LoopbackHttp.readHead(input) { fields ->
                auth = fields["authorization"].orEmpty()
                metadata = fields["x-codex-turn-metadata"].orEmpty().take(16 * 1024)
                valid()
            } ?: return@head finish(socket)
            val model = modelPath(header.path.substringBefore('?'))
            submit(socket, if (model) models else tools, if (model) queueMs else 8_000L) body@{
                if (!valid()) return@body refuse(socket, 401)
                socket.soTimeout = 180_000
                LoopbackHttp.lease().use { lease ->
                    val request = LoopbackHttp.readBody(input, header, lease)
                    if (System.nanoTime() - acceptedAt >= 10_000_000L && abandoned(socket, input))
                        return@body finish(socket)
                    if (!valid()) return@body refuse(socket, 401)
                    // A handler may already have delivered output or executed tools.
                    // A lost downstream socket is never a reason to try dispatch again.
                    val reply = LoopbackReply(socket, input, writeTimeoutMs)
                    try {
                        handle(expected, request, metadata, reply)
                    } finally {
                        try {
                            reply.finishStream()
                            reply.awaitClientStop()
                        } finally {
                            finish(socket)
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        timer.shutdownNow()
        headers.shutdownNow()
        models.shutdownNow()
        tools.shutdownNow()
        sockets.forEach { finish(it) }
    }
}
