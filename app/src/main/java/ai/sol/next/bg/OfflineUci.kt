// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One isolated analysis process per game. Callers own observation and input.
 * Only advance commits a verified move. No caller-supplied protocol or FEN. */
internal class OfflineUci(private val binary: File, private val variant: String) : Closeable {
    init {
        require(variant.matches(Regex("[a-z0-9][a-z0-9_-]{0,47}"))) { "Invalid variant name" }
    }

    private val closed = AtomicBoolean()
    private val process = AtomicReference<Process?>()
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "offline-uci").apply { isDaemon = true }
    }
    private var directory: File? = null
    private lateinit var input: BufferedReader
    private lateinit var output: BufferedWriter
    private var position: String? = null
    private val moves = ArrayList<String>()
    private var choices: Set<String>? = null

    // Bound the entire exchange, including startup, writing, and a missing final newline.
    private fun <T> exchange(timeoutMs: Long = 4_000, block: () -> T): T {
        check(!closed.get()) { "Engine is closed" }
        val task = try {
            worker.submit(Callable { check(!closed.get()); block() })
        } catch (e: RejectedExecutionException) {
            throw IllegalStateException("Engine is closed", e)
        }
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            close()
            throw IOException("Offline engine timed out", e)
        } catch (e: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            throw e
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            if (cause !is IllegalArgumentException) close()
            throw cause
        }
    }

    fun start(): String = exchange(7_000) {
        check(process.get() == null) { "Engine already started" }
        check(binary.isFile && binary.canExecute()) { "Engine unavailable" }
        // java.io.tmpdir is the app's cache on Android. Never write beside a packaged library.
        val dir = Files.createTempDirectory("offline-uci-").toFile()
        directory = dir
        val child = try {
            check(!closed.get())
            ProcessBuilder(binary.absolutePath).directory(dir).redirectErrorStream(true).apply {
                environment()["HOME"] = dir.path
                environment()["TMPDIR"] = dir.path
            }.start()
        } catch (e: Throwable) {
            dir.delete()
            throw e
        }
        process.set(child)
        if (closed.get()) {
            terminate()
            error("Engine is closed")
        }
        input = child.inputStream.bufferedReader()
        output = child.outputStream.bufferedWriter()
        send("uci")
        var supported = false
        until { line ->
            if (line.startsWith("option name UCI_Variant type combo ")) {
                supported = variant in line.split(" var ").drop(1)
            }
            line == "uciok"
        }
        check(supported) { "Unsupported engine variant" }
        send("setoption name UCI_Variant value $variant")
        send("ucinewgame")
        send("position startpos")
        readPosition().also { position = it }
    }

    private fun send(command: String) {
        check(!closed.get() && '\n' !in command && '\r' !in command)
        output.write(command)
        output.write(10)
        output.flush()
    }

    private fun readReply(): String {
        val line = StringBuilder()
        while (line.length < 32_768) {
            val c = input.read()
            if (c < 0) throw IOException("Engine disconnected")
            if (c == 10) return line.toString().trim()
            line.append(c.toChar())
        }
        throw IOException("Engine reply too long")
    }

    private inline fun until(matches: (String) -> Boolean) {
        repeat(16_384) {
            check(!closed.get())
            val line = readReply()
            check(!line.startsWith("Unknown command")) { "Invalid engine response" }
            if (matches(line)) return
        }
        throw IOException("Engine response exceeded limit")
    }

    private fun readPosition(): String {
        send("d")
        send("isready")
        var result: String? = null
        until { line ->
            if (line.startsWith("Fen: ")) {
                check(result == null)
                result = line.substringAfter("Fen: ").trim()
            }
            line == "readyok"
        }
        val fen = checkNotNull(result) { "Engine omitted position" }
        check(fen.length in 5..8192 && fen.split(' ').getOrNull(1) in setOf("w", "b")) { "Invalid position" }
        return fen
    }

    fun current(): String = exchange { checkNotNull(position) { "Engine not started" } }

    private fun options(): Set<String> {
        checkNotNull(position) { "Engine not started" }
        choices?.let { return it }
        send("go perft 1")
        val legal = linkedSetOf<String>()
        until { line ->
            when {
                line.startsWith("Nodes searched:") -> {
                    check(line.substringAfter(':').trim().toIntOrNull() == legal.size) { "Incomplete move list" }
                    true
                }
                else -> {
                    if (line.endsWith(": 1")) {
                        val move = line.dropLast(3)
                        check(validMove(move) && legal.add(move)) { "Invalid engine move" }
                    }
                    false
                }
            }
        }
        choices = legal
        return legal
    }

    fun legal(): Set<String> = exchange { options().toSet() }

    fun best(): String? = exchange {
        val legal = options()
        if (legal.isEmpty()) return@exchange null
        // With one legal continuation there is no decision to search.
        // Otherwise give the local engine room to see beyond a shallow
        // tactical exchange. The board is revalidated after search.
        if (legal.size == 1) return@exchange legal.single()
        send("go movetime 800")
        var chosen: String? = null
        until { line ->
            if (line.startsWith("bestmove ")) chosen = line.substringAfter("bestmove ").substringBefore(' ')
            chosen != null
        }
        check(chosen in legal) { "Unverified engine move" }
        chosen
    }

    fun advance(move: String): String {
        require(validMove(move)) { "Invalid move syntax" }
        return exchange {
            require(move in options()) { "Illegal move" }
            check(moves.size < 2048) { "Move limit reached" }
            val history = moves + move
            send("position startpos moves " + history.joinToString(" "))
            val next = readPosition()
            check(next != position) { "Engine did not advance" }
            moves.add(move)
            choices = null
            position = next
            next
        }
    }

    private fun terminate() {
        val child = process.getAndSet(null)
        if (child != null) {
            child.destroy()
            try {
                if (!child.waitFor(150, TimeUnit.MILLISECONDS)) {
                    child.destroyForcibly()
                    child.waitFor(150, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                child.destroyForcibly()
                Thread.currentThread().interrupt()
            }
        }
        directory?.delete()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            worker.shutdownNow()
            terminate()
        }
    }

    private companion object {
        private val coordinate = Regex("(?:[a-z][0-9]{1,2}|[a-zA-Z]@)[a-z][0-9]{1,2}[a-zA-Z+\\-]?")
        fun validMove(move: String) = move.length <= 7 && coordinate.matches(move)
    }
}
