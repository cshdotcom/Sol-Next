/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.kernel.SolNativeKernel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean VT100/ANSI terminal scrollback buffer for Sol Next's built-in interactive Termux terminal.
 *
 * Handles standard carriage returns (`\r`), newlines (`\n`), backspace (`\b`), tabs, clear-screen
 * (`ESC[2J` / `ESC[3J`), clear-line (`ESC[K`), cursor home (`ESC[H`), and strips OSC/CSI control
 * sequences cleanly so interactive shells (`bash`, `python3`, `bun`, `git`, `codex`) render crisply.
 */
class SolAnsiTerminalBuffer(
    private val maxLines: Int = 1200,
) {
    private val lines = ArrayDeque<StringBuilder>().apply { addLast(StringBuilder()) }
    private var cursorCol = 0

    private enum class ParseState { TEXT, ESC, CSI, OSC }
    private var state = ParseState.TEXT
    private val csiBuf = StringBuilder()

    @Synchronized
    fun append(chunk: String) {
        for (ch in chunk) {
            when (state) {
                ParseState.TEXT -> {
                    when (ch) {
                        '\u001B' -> state = ParseState.ESC
                        '\r' -> cursorCol = 0
                        '\n' -> {
                            lines.addLast(StringBuilder())
                            while (lines.size > maxLines) lines.removeFirst()
                            cursorCol = 0
                        }
                        '\b' -> if (cursorCol > 0) cursorCol--
                        '\t' -> {
                            val spaces = 4 - (cursorCol % 4)
                            repeat(spaces) { putChar(' ') }
                        }
                        '\u0007' -> Unit // BEL
                        else -> if (ch >= ' ') putChar(ch)
                    }
                }
                ParseState.ESC -> {
                    when (ch) {
                        '[' -> {
                            csiBuf.setLength(0)
                            state = ParseState.CSI
                        }
                        ']' -> state = ParseState.OSC
                        else -> state = ParseState.TEXT
                    }
                }
                ParseState.CSI -> {
                    if (ch in '@'..'~') {
                        handleCsi(csiBuf.toString(), ch)
                        state = ParseState.TEXT
                    } else if (csiBuf.length < 64) {
                        csiBuf.append(ch)
                    }
                }
                ParseState.OSC -> {
                    if (ch == '\u0007' || ch == '\\') {
                        state = ParseState.TEXT
                    }
                }
            }
        }
    }

    private fun putChar(ch: Char) {
        val cur = lines.last()
        while (cur.length < cursorCol) cur.append(' ')
        if (cursorCol < cur.length) {
            cur.setCharAt(cursorCol, ch)
        } else if (cur.length < 4096) {
            cur.append(ch)
        }
        cursorCol++
    }

    private fun handleCsi(params: String, finalChar: Char) {
        when (finalChar) {
            'J' -> {
                if (params == "2" || params == "3") {
                    lines.clear()
                    lines.addLast(StringBuilder())
                    cursorCol = 0
                }
            }
            'K' -> {
                val cur = lines.last()
                when (params) {
                    "", "0" -> if (cursorCol < cur.length) cur.setLength(cursorCol)
                    "1" -> for (i in 0 until minOf(cursorCol, cur.length)) cur.setCharAt(i, ' ')
                    "2" -> {
                        cur.setLength(0)
                        cursorCol = 0
                    }
                }
            }
            'H', 'f' -> {
                if (params.isEmpty() || params == "1;1") {
                    cursorCol = 0
                }
            }
            'D' -> {
                val n = params.toIntOrNull() ?: 1
                cursorCol = (cursorCol - n).coerceAtLeast(0)
            }
            'C' -> {
                val n = params.toIntOrNull() ?: 1
                cursorCol += n
            }
            'G' -> {
                val col = (params.toIntOrNull() ?: 1) - 1
                cursorCol = col.coerceAtLeast(0)
            }
        }
    }

    @Synchronized
    fun clear() {
        lines.clear()
        lines.addLast(StringBuilder())
        cursorCol = 0
        state = ParseState.TEXT
    }

    @Synchronized
    fun snapshotText(): String = lines.joinToString("\n") { it.toString() }
}

/**
 * Interactive PTY-backed Termux session running GNU Bash (`$PREFIX/bin/bash -l`) inside Sol Next.
 * Shares the exact same `$PREFIX`, `$HOME`, workspace, and toolchain with Codex CLI.
 */
class SolTermuxTerminalSession(
    private val env: SolTermuxEnvironment,
    private val scope: CoroutineScope,
) {
    data class UiState(
        val running: Boolean = false,
        val usingNativePty: Boolean = false,
        val pid: Int = -1,
        val exitCode: Int? = null,
        val output: String = "",
        val cwdLabel: String = "~/workspace",
        val capabilities: SolTermuxEnvironment.Capabilities? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val buffer = SolAnsiTerminalBuffer()
    private val masterFd = AtomicInteger(-1)
    private val childPid = AtomicInteger(-1)
    private val active = AtomicBoolean(false)
    private var readerJob: Job? = null
    private var fallbackProcess: Process? = null
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun startIfNeeded(rows: Int = 28, cols: Int = 72) {
        if (active.get()) return
        startFresh(rows, cols)
    }

    @Synchronized
    fun startFresh(rows: Int = 28, cols: Int = 72) {
        stop()
        val caps = env.ensureBootstrapped()
        val shell = env.resolvePreferredShell()
        val startDir = File(caps.workspacePath).takeIf { it.isDirectory } ?: env.homeDir
        val envMap = env.buildProcessEnvironment(includeNetProxy = true)
        val envList = envMap.entries.map { (k, v) -> "$k=$v" }
        val isBash = shell.name.contains("bash", ignoreCase = true)
        val argv = if (isBash) {
            listOf(shell.absolutePath, "--rcfile", File(env.homeDir, ".bashrc").absolutePath, "-i")
        } else {
            listOf(shell.absolutePath, "-i")
        }

        buffer.clear()
        buffer.append("Sol Next Embedded Termux · ${caps.availableTools.joinToString(" · ").ifBlank { "sh" }}\r\n")

        val specJson = buildJsonObject {
            put("exec_path", shell.absolutePath)
            put("argv", buildJsonArray { argv.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("envp", buildJsonArray { envList.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("cwd", startDir.absolutePath)
            put("rows", rows)
            put("cols", cols)
        }.toString()

        val ptyResp = SolNativeKernel.ptySpawnJson(specJson)
        val parsed = ptyResp?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val ok = parsed?.get("ok")?.jsonPrimitive?.booleanOrNull == true
        val fd = parsed?.get("master_fd")?.jsonPrimitive?.intOrNull ?: -1
        val pid = parsed?.get("pid")?.jsonPrimitive?.intOrNull ?: -1

        if (ok && fd >= 0 && pid > 1) {
            masterFd.set(fd)
            childPid.set(pid)
            active.set(true)
            _state.value = UiState(
                running = true,
                usingNativePty = true,
                pid = pid,
                exitCode = null,
                output = buffer.snapshotText(),
                cwdLabel = "~/workspace",
                capabilities = caps,
            )
            readerJob = scope.launch(Dispatchers.IO) {
                try {
                    while (isActive && active.get()) {
                        val chunk = SolNativeKernel.ptyRead(fd, 8192, 120)
                        if (chunk == null) {
                            break
                        }
                        if (chunk.isNotEmpty()) {
                            val text = env.redactProxySecrets(String(chunk, Charsets.UTF_8))
                            buffer.append(text)
                            _state.value = _state.value.copy(output = buffer.snapshotText())
                        }
                    }
                } finally {
                    val code = SolNativeKernel.ptyWaitPid(pid, noHang = false)
                    active.set(false)
                    SolNativeKernel.ptyClose(fd)
                    masterFd.compareAndSet(fd, -1)
                    childPid.compareAndSet(pid, -1)
                    buffer.append("\r\n[Session exited: $code]\r\n")
                    _state.value = _state.value.copy(
                        running = false,
                        exitCode = code,
                        output = buffer.snapshotText(),
                    )
                }
            }
            return
        }

        // Pipe fallback if native PTY is unavailable (e.g., host JVM or restricted kernel)
        runCatching {
            val pb = ProcessBuilder(argv).directory(startDir).redirectErrorStream(true)
            pb.environment().apply { clear(); putAll(envMap) }
            val proc = pb.start()
            fallbackProcess = proc
            active.set(true)
            _state.value = UiState(
                running = true,
                usingNativePty = false,
                pid = -1,
                exitCode = null,
                output = buffer.snapshotText(),
                cwdLabel = "~/workspace",
                capabilities = caps,
            )
            readerJob = scope.launch(Dispatchers.IO) {
                try {
                    val buf = ByteArray(4096)
                    val ins = proc.inputStream
                    while (isActive && active.get()) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        buffer.append(env.redactProxySecrets(String(buf, 0, n, Charsets.UTF_8)))
                        _state.value = _state.value.copy(output = buffer.snapshotText())
                    }
                } finally {
                    val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                    active.set(false)
                    buffer.append("\r\n[Session exited: $code]\r\n")
                    _state.value = _state.value.copy(
                        running = false,
                        exitCode = code,
                        output = buffer.snapshotText(),
                    )
                }
            }
        }.onFailure { err ->
            buffer.append("Failed to start shell: ${err.message}\r\n")
            _state.value = _state.value.copy(
                running = false,
                output = buffer.snapshotText(),
                capabilities = caps,
            )
        }
    }

    /** Synchronous IO-thread write so callers know whether the PTY/pipe write actually succeeded. */
    fun sendInputBlocking(text: String): Boolean {
        if (!active.get()) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        val fd = masterFd.get()
        if (fd >= 0) {
            return runCatching { SolNativeKernel.ptyWrite(fd, bytes) >= bytes.size }.getOrDefault(false)
        }
        val proc = fallbackProcess ?: return false
        return runCatching {
            proc.outputStream.write(bytes)
            proc.outputStream.flush()
            true
        }.getOrDefault(false)
    }

    fun sendCommandLineBlocking(cmd: String): Boolean = sendInputBlocking(cmd.trimEnd('\r', '\n') + "\n")

    fun sendInput(text: String): Boolean {
        if (!active.get()) return false
        scope.launch(Dispatchers.IO) { sendInputBlocking(text) }
        return true
    }

    fun sendCommandLine(cmd: String): Boolean = sendInput(cmd.trimEnd('\r', '\n') + "\n")

    fun sendCtrlC() {
        val fd = masterFd.get()
        val pid = childPid.get()
        if (fd >= 0) {
            scope.launch(Dispatchers.IO) {
                SolNativeKernel.ptyWrite(fd, byteArrayOf(0x03))
                if (pid > 1) SolNativeKernel.ptyKillGroup(pid, 2)
            }
        } else {
            fallbackProcess?.destroy()
        }
    }

    fun resize(rows: Int, cols: Int) {
        val fd = masterFd.get()
        val pid = childPid.get()
        if (fd >= 0) {
            SolNativeKernel.ptyResize(fd, pid, rows, cols)
        }
    }

    fun clearScreen() {
        buffer.clear()
        _state.value = _state.value.copy(output = "")
    }

    @Synchronized
    fun stop() {
        active.set(false)
        readerJob?.cancel()
        readerJob = null
        val pid = childPid.getAndSet(-1)
        if (pid > 1) {
            SolNativeKernel.ptyKillGroup(pid, 15)
            SolNativeKernel.ptyKillGroup(pid, 9)
            SolNativeKernel.ptyWaitPid(pid, noHang = true)
        }
        val fd = masterFd.getAndSet(-1)
        if (fd >= 0) {
            SolNativeKernel.ptyClose(fd)
        }
        runCatching { fallbackProcess?.destroyForcibly() }
        fallbackProcess = null
    }
}
