// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.freefall

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolTermuxEnvironment
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okio.BufferedSource
import okio.buffer
import okio.source

/** One process per confirmed takeover. There is no shell, network or command executor here. */
internal class FreefallCommands(private val app: SolNextApp) : Closeable {
    private val parser = FreefallCommandSession {
        val env = app.termuxEnv
        val caps = env.ensureBootstrapped()
        check(caps.hasPython3 && caps.pythonStdlibReady)
        val native = env.nativeLibDirFile()
        val loader = File(native, SolTermuxEnvironment.LIB_LDMUSL)
        val python = File(native, SolTermuxEnvironment.LIB_PYTHON3)
        val apk = File(app.applicationInfo.sourceDir)
        check(loader.canExecute() && python.canExecute() && apk.isFile)
        // Match sol_t_exec.rs's musl dispatch, but never inherit a terminal's
        // environment, network proxy, workspace imports, pip or site-packages.
        val argv = listOf(loader.absolutePath, "--argv0", File(env.binDir, "python3").absolutePath,
            "--library-path", env.libDir.absolutePath + ":" + native.absolutePath, python.absolutePath)
        FreefallCommandSession.builder(argv, apk).apply {
            directory(native)
            environment()["PYTHONHOME"] = env.prefixDir.absolutePath
            environment()["PYTHONPATH"] = env.pythonLibDir.absolutePath + ":" + env.pythonDynloadDir.absolutePath
        }.start()
    }

    suspend fun open(): Boolean = parser.open()
    suspend fun parse(raw: String): FreefallStep? = parser.parse(raw)
    override fun close() = parser.close()
}

internal class FreefallCommandSession(private val start: () -> Process) : Closeable {
    private val process = AtomicReference<Process?>()
    private val closed = AtomicBoolean()
    private val running = AtomicBoolean()
    private var source: BufferedSource? = null
    private var sequence = 0

    suspend fun open(): Boolean = timed(6_000L) {
        val previous = process.get()
        if (previous != null) {
            check(previous.isAlive && source != null)
        } else {
            val child = start()
            process.set(child)
            if (closed.get()) {
                terminate()
                return@timed false
            }
            val stdout = child.inputStream.source().buffer()
            check(stdout.readUtf8LineStrict(64) == "freefall-ready-v1" && child.isAlive)
            source = stdout
        }
        true
    } == true

    suspend fun parse(raw: String): FreefallStep? {
        // Never submit rejected multiline, unsafe or desktop-only commands. A
        // sensitive type request mapped to ask_user is not forwarded either.
        val step = FreefallPlan.parse(raw) ?: return null
        if (step.op == "ask_user" && !raw.trimStart().startsWith("say", true)) return null
        return timed(1_500L) {
            val child = checkNotNull(process.get())
            check(child.isAlive)
            val id = ++sequence
            val request = buildJsonArray { add(id); add(raw) }.toString() + "\n"
            val bytes = request.toByteArray(Charsets.UTF_8)
            check(bytes.size <= 16_384)
            child.outputStream.apply { write(bytes); flush() }
            val response = checkNotNull(source).readUtf8LineStrict(16_384)
            check(child.isAlive && Json.parseToJsonElement(response) == expected(id, step, raw))
            step
        }
    }

    // Blocking process streams do not respond to a coroutine timeout alone.
    // Destroy the child on timeout/cancel, including races during bootstrapping.
    private suspend fun <T : Any> timed(timeout: Long, block: () -> T): T? {
        currentCoroutineContext().ensureActive()
        if (closed.get() || !running.compareAndSet(false, true)) return null
        return try {
            val result = withTimeoutOrNull(timeout) {
                suspendCancellableCoroutine<T?> { continuation ->
                    continuation.invokeOnCancellation { close() }
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        val value = try {
                            if (closed.get() || !continuation.isActive) null else block()
                        } catch (_: Exception) {
                            close()
                            null
                        }
                        continuation.resume(if (closed.get()) null else value)
                    }
                }
            }
            if (result == null) close()
            result.takeUnless { closed.get() }
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } finally {
            running.set(false)
        }
    }

    override fun close() {
        closed.set(true)
        terminate()
    }

    private fun terminate() {
        val child = process.getAndSet(null) ?: return
        runCatching { child.destroyForcibly() }
        runCatching { child.outputStream.close() }
        runCatching { child.inputStream.close() }
        runCatching { child.errorStream.close() }
    }

    companion object {
        // The APK path and this fixed program are the only -c arguments. A model
        // response is JSON data on stdin, never code, an import name or argv.
        private const val SCRIPT = """
import sys, json, zipimport, signal
apk = sys.argv[1]
base = apk + "/assets/freefall_py"
sys.path.insert(0, base)
from freefall import commands
if not isinstance(commands.__loader__, zipimport.zipimporter) or commands.__loader__.archive != apk:
    raise SystemExit(1)
def parse(line):
    command = commands.parse_line(line, width=1000, height=1000)
    if not isinstance(command, commands.Command):
        raise ValueError()
    return [command.verb, command.args]
if parse("click 0 999") != ["click", {"x":0,"y":999,"button":"left","count":1}]:
    raise SystemExit(1)
signal.alarm(600)
print("freefall-ready-v1")
while True:
    payload = sys.stdin.buffer.readline(16385)
    if not payload:
        break
    if len(payload) > 16384 or not payload.endswith(b"\n"):
        raise SystemExit(1)
    seq, line = json.loads(payload.decode("utf-8"))
    print(json.dumps([seq, *parse(line)], ensure_ascii=False, separators=(",", ":")))
"""

        internal fun builder(interpreter: List<String>, apk: File): ProcessBuilder =
            ProcessBuilder(interpreter + listOf("-P", "-s", "-B", "-S", "-u", "-c", SCRIPT, apk.absolutePath))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).apply {
                    environment().apply {
                        clear()
                        put("PYTHONUTF8", "1")
                        put("LC_ALL", "C.UTF-8")
                    }
                }

        // Compare the complete upstream command, including keys, click count,
        // exact text and every coordinate. No rounding, coercion or defaults.
        internal fun expected(id: Int, step: FreefallStep, raw: String): JsonArray {
            val verb = when (step.op) {
                "tap_xy" -> "click"
                "drag_xy" -> "drag"
                "scroll_down", "scroll_up" -> "scroll"
                "type_current" -> "type"
                "ask_user" -> "say"
                "done", "wait" -> step.op
                "back", "home" -> "press"
                else -> throw IllegalArgumentException()
            }
            val args = buildJsonObject {
                when (verb) {
                    "click" -> {
                        put("x", step.x)
                        put("y", step.y)
                        put("button", "left")
                        put("count", 1)
                    }
                    "drag" -> {
                        put("x1", step.x)
                        put("y1", step.y)
                        put("x2", step.x2)
                        put("y2", step.y2)
                    }
                    "scroll" -> {
                        val dy = raw.trimEnd().removeSuffix(")").trimEnd()
                            .substringAfterLast(' ').substringAfterLast(',').toInt()
                        require(dy != 0 && dy in -1000..1000 && (dy > 0) == (step.op == "scroll_down"))
                        put("x", step.x)
                        put("y", step.y)
                        put("dx", 0)
                        put("dy", dy)
                    }
                    "press" -> put("keys", buildJsonArray { add(if (step.op == "home") "home" else "escape") })
                    "wait" -> put("ms", step.durationMs)
                    else -> put("text", step.text)
                }
            }
            return buildJsonArray { add(id); add(verb); add(args) }
        }
    }
}
