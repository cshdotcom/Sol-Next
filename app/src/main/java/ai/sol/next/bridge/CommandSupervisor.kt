package ai.sol.next.bridge

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A pipe may stay silent or fill up on either stream. Neither reader owns the deadline. */
internal object CommandSupervisor {
    const val LIMIT = 48_000
    data class Result(val code: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

    private class Output(val sanitize: (String) -> String, val onLine: (String) -> Unit) {
        private val text = StringBuffer()
        @Volatile private var truncated = false

        fun snapshot(): String {
            val suffix = if (truncated) "\n[输出已截断]" else ""
            return text.toString().take(LIMIT - suffix.length).trimEnd() + suffix
        }

        fun drain(stream: InputStream) {
            val line = StringBuilder()
            fun publish() {
                val remaining = LIMIT - text.length
                if (remaining <= 0) {
                    truncated = true
                    return
                }
                val safe = sanitize(line.toString().removeSuffix("\r"))
                line.setLength(0)
                if (safe.length + 1 > remaining) truncated = true
                text.append((safe + "\n").take(remaining))
                onLine(safe.take(remaining))
            }
            stream.reader(Charsets.UTF_8).use { reader ->
                val block = CharArray(4096)
                while (true) {
                    val n = reader.read(block)
                    if (n < 0) break
                    if (truncated) continue
                    for (i in 0 until n) {
                        if (block[i] == '\n') publish()
                        else if (line.length < LIMIT) line.append(block[i])
                        else {
                            // Do not publish a partially read credential at the boundary.
                            truncated = true
                            line.setLength(0)
                        }
                        if (truncated) break
                    }
                }
                if (line.isNotEmpty() && !truncated) publish()
            }
        }
    }

    private fun pump(name: String, read: () -> Unit): FutureTask<Unit> {
        val task = FutureTask<Unit> { read() }
        Thread(task, name).apply { isDaemon = true; start() }
        return task
    }

    suspend fun run(
        builder: ProcessBuilder,
        timeoutMs: Long,
        sanitize: (String) -> String,
        onLine: (String) -> Unit,
    ): Result = withContext(Dispatchers.IO) {
        val out = Output(sanitize, onLine)
        val err = Output(sanitize, onLine)
        val isolated = File("/system/bin/setsid").canExecute()
        if (isolated) {
            // Android Process has no public pid(). Only the session leader sends the PID,
            // before exec. No command output is ever interpreted as a process identifier.
            val init = """printf '%s\n' "${'$'}${'$'}"; read -r ack || exit 125; exec "${'$'}@""""
            builder.command(listOf("/system/bin/setsid", "/system/bin/sh", "-c", init, "sol") + builder.command())
        }
        currentCoroutineContext().ensureActive()
        val child = builder.start()
        val group = java.util.concurrent.atomic.AtomicInteger(0)
        var finished = false
        try {
            val stdout = pump("sol-termux-out") {
                if (isolated) {
                    val pid = StringBuilder()
                    while (true) {
                        val b = child.inputStream.read()
                        if (b == 10) break
                        check(b in 48..57 && pid.length < 10) { "无法确认命令进程组" }
                        pid.append(b.toChar())
                    }
                    group.set(pid.toString().toInt().also { check(it > 1) })
                    child.outputStream.write(10)
                    child.outputStream.flush()
                }
                child.outputStream.close()
                out.drain(child.inputStream)
            }
            val stderr = pump("sol-termux-err") { err.drain(child.errorStream) }
            val code = withTimeoutOrNull(timeoutMs) {
                while (child.isAlive || !stdout.isDone || !stderr.isDone) {
                    if (stdout.isDone) stdout.get()
                    if (stderr.isDone) stderr.get()
                    delay(10)
                }
                stdout.get()
                stderr.get()
                child.exitValue()
            }
            finished = code != null
            if (code == null) Result(124, out.snapshot(), "命令超时（${timeoutMs}ms）\n${err.snapshot()}".trimEnd(), true)
            else Result(code, out.snapshot(), err.snapshot(), false)
        } finally {
            if (!finished) {
                val pid = group.get()
                if (pid > 1) runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
                runCatching { child.destroyForcibly() }
                runCatching { child.waitFor(250, TimeUnit.MILLISECONDS) }
            }
            runCatching { child.outputStream.close() }
            runCatching { child.inputStream.close() }
            runCatching { child.errorStream.close() }
        }
    }
}
