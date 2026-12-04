/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Isolated In-Process App-Private Mobile Sandbox (`filesDir/sol_sandbox/`).
 *
 * Security-hardened workspace confined strictly to `filesDir/sol_sandbox/` (`pkg/`, `work/`, `tmp/`):
 *  - ZERO `/system/bin/sh` or arbitrary host subprocess execution.
 *  - ZERO arbitrary remote script/code download-and-execute via URLs.
 *  - Safe, allowlisted in-process workspace operations (`ls`, `cat`, `head`, `tail`, `wc`, `grep`,
 *    `write`, `append`, `mkdir`, `rm`, `cp`, `mv`, `echo`, `pwd`, `date`, `env`, `help`, `pkg`)
 *    plus verified built-in Kotlin catalog utilities (`sysinfo`, `md-note`, `json-fmt`, `csv-summary`,
 *    `text-stats`) with canonical-path symlink containment and bounded read/write limits.
 */
class SolMobileSandbox(
    context: Context,
    private val fileAssistant: SolFileAssistantManager,
) {
    @Serializable
    data class InstalledPackage(
        val id: String,
        val name: String,
        val version: String,
        val kind: String, // script | url_tool | catalog | custom
        val entryPath: String,
        val description: String,
        val installedAtMs: Long,
    )

    @Serializable
    data class CommandResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val elapsedMs: Long,
        val command: String,
    )

    @Serializable
    data class SandboxFileItem(
        val name: String,
        val relPath: String,
        val sizeBytes: Long,
        val isDir: Boolean,
        val modifiedMs: Long,
    )

    @Serializable
    data class SandboxSnapshot(
        val rootPath: String,
        val packages: List<InstalledPackage>,
        val catalog: List<CatalogPackage>,
        val files: List<SandboxFileItem>,
        val recentOutputs: List<CommandResult>,
    )

    @Serializable
    data class CatalogPackage(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val installed: Boolean = false,
    )

    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, "sol_sandbox").apply { mkdirs() }
    private val binDir = File(rootDir, "bin").apply { mkdirs() }
    private val pkgDir = File(rootDir, "pkg").apply { mkdirs() }
    private val workDir = File(rootDir, "work").apply { mkdirs() }
    private val tmpDir = File(rootDir, "tmp").apply { mkdirs() }
    private val manifestFile = File(rootDir, "packages_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prettyJson = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val lock = Any()
    private val recentOutputs = ArrayDeque<CommandResult>()

    init {
        ensureBaseDirs()
    }

    private fun ensureBaseDirs() {
        rootDir.mkdirs()
        binDir.mkdirs()
        pkgDir.mkdirs()
        workDir.mkdirs()
        tmpDir.mkdirs()
    }

    fun listPackages(): List<InstalledPackage> = synchronized(lock) {
        runCatching {
            if (manifestFile.exists() && manifestFile.length() <= MAX_MANIFEST_BYTES) {
                json.decodeFromString<List<InstalledPackage>>(manifestFile.readText(Charsets.UTF_8))
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun savePackages(list: List<InstalledPackage>) = synchronized(lock) {
        runCatching {
            ensureBaseDirs()
            manifestFile.writeText(json.encodeToString(list), Charsets.UTF_8)
        }
    }

    private fun recordResult(res: CommandResult): CommandResult {
        synchronized(lock) {
            recentOutputs.addFirst(res)
            while (recentOutputs.size > 20) recentOutputs.removeLast()
        }
        return res
    }

    /**
     * Resolves [rawPath] strictly inside [baseDir] (defaulting to [workDir], or [rootDir] when prefixed
     * with `work/`, `pkg/`, `tmp/`). Rejects `..`, absolute host paths, and symlink escapes outside [rootDir].
     */
    private fun resolveConfinedFile(rawPath: String, allowRootSubdirs: Boolean = true): File? {
        val cleaned = rawPath.trim().replace('\\', '/')
        if (cleaned.isEmpty() || cleaned.contains('\u0000')) return null
        if (cleaned.startsWith("/") || cleaned.startsWith("~")) return null
        val segments = cleaned.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." && segments.size > 1 }) return null

        val candidate = if (allowRootSubdirs && segments.firstOrNull() in setOf("work", "pkg", "tmp", "bin")) {
            File(rootDir, segments.joinToString("/"))
        } else if (cleaned == "." || segments.isEmpty()) {
            workDir
        } else {
            File(workDir, segments.joinToString("/"))
        }

        val canonicalRoot = runCatching { rootDir.canonicalPath }.getOrNull() ?: return null
        val canonicalTarget = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        if (canonicalTarget != canonicalRoot && !canonicalTarget.startsWith(canonicalRoot + File.separator)) {
            return null
        }
        return candidate
    }

    private fun resolveWritableWorkFile(rawPath: String): File? {
        val target = resolveConfinedFile(rawPath, allowRootSubdirs = false) ?: return null
        val canonicalWork = runCatching { workDir.canonicalPath }.getOrNull() ?: return null
        val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!canonicalTarget.startsWith(canonicalWork + File.separator)) {
            return null
        }
        return target
    }

    private fun readBoundedFileText(file: File): Pair<String?, String?> {
        if (!file.exists()) return null to "文件不存在：${file.name}"
        if (!file.isFile) return null to "目标不是普通文件：${file.name}"
        if (file.length() > MAX_FILE_READ_BYTES) {
            return null to "文件大小超过沙箱单次读取上限（${MAX_FILE_READ_BYTES / 1024} KB）"
        }
        return runCatching {
            file.readText(Charsets.UTF_8) to null
        }.getOrElse { e ->
            null to "读取失败：${e.message}"
        }
    }

    private fun tokenizeSafeCommand(cmd: String): Pair<List<String>?, String?> {
        // Reject shell chaining, pipes, redirections, command substitution, and escape constructs
        var inSingle = false
        var inDouble = false
        var i = 0
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var tokenStarted = false

        while (i < cmd.length) {
            val ch = cmd[i]
            when {
                inSingle -> {
                    if (ch == '\'') {
                        inSingle = false
                    } else {
                        cur.append(ch)
                    }
                }
                inDouble -> {
                    if (ch == '"') {
                        inDouble = false
                    } else if (ch == '\\' && i + 1 < cmd.length) {
                        val next = cmd[i + 1]
                        when (next) {
                            'n' -> { cur.append('\n'); i++ }
                            't' -> { cur.append('\t'); i++ }
                            '"', '\\' -> { cur.append(next); i++ }
                            else -> cur.append(ch)
                        }
                    } else if (ch == '`' || (ch == '$' && i + 1 < cmd.length && cmd[i + 1] == '(')) {
                        return null to "安全策略已拦截 Shell 命令替换语法（不允许执行任意 Shell）"
                    } else {
                        cur.append(ch)
                    }
                }
                else -> {
                    when (ch) {
                        '\'' -> { inSingle = true; tokenStarted = true }
                        '"' -> { inDouble = true; tokenStarted = true }
                        ';', '|', '&', '`', '>', '<', '\n', '\r' -> {
                            return null to "安全策略仅允许单条进程内受控工作区命令，已拦截 Shell 元字符 `$ch`"
                        }
                        '$' -> {
                            if (i + 1 < cmd.length && cmd[i + 1] == '(') {
                                return null to "安全策略已拦截 Shell 子命令替换 `$(...)`"
                            }
                            cur.append(ch)
                            tokenStarted = true
                        }
                        ' ', '\t' -> {
                            if (tokenStarted) {
                                tokens += cur.toString()
                                cur.setLength(0)
                                tokenStarted = false
                            }
                        }
                        else -> {
                            cur.append(ch)
                            tokenStarted = true
                        }
                    }
                }
            }
            i++
        }
        if (inSingle || inDouble) {
            return null to "命令中存在未闭合的引号"
        }
        if (tokenStarted) {
            tokens += cur.toString()
        }
        return tokens to null
    }

    /**
     * Executes a safe, allowlisted in-process workspace operation strictly inside `sol_sandbox/`.
     * NEVER invokes `/system/bin/sh` or arbitrary host binaries.
     */
    suspend fun runCommand(command: String, timeoutSec: Long = 25L): CommandResult = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val cmd = command.trim()
        if (cmd.isBlank()) {
            return@withContext CommandResult(false, -1, "", "命令不能为空", 0L, cmd)
        }
        if (cmd.length > MAX_COMMAND_CHARS) {
            return@withContext recordResult(
                CommandResult(false, 1, "", "命令长度超过安全上限（$MAX_COMMAND_CHARS 字符）", 1L, cmd.take(120)),
            )
        }
        val t0 = System.nanoTime()
        val (tokens, parseErr) = tokenizeSafeCommand(cmd)
        if (parseErr != null || tokens.isNullOrEmpty()) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            return@withContext recordResult(
                CommandResult(false, 126, "", parseErr ?: "命令为空", ms, cmd),
            )
        }
        val exe = tokens.first()
        val args = tokens.drop(1)
        return@withContext executeAllowlistedOp(exe, args, cmd, t0)
    }

    private fun executeAllowlistedOp(
        rawExe: String,
        args: List<String>,
        cmdLabel: String,
        t0: Long,
    ): CommandResult {
        val exe = rawExe.trim().lowercase(Locale.ROOT)
        fun ok(out: String): CommandResult {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val bounded = if (out.length > MAX_OUTPUT_CHARS) {
                out.take(MAX_OUTPUT_CHARS) + "\n…(输出已截断至前 ${MAX_OUTPUT_CHARS / 1000}KB)"
            } else {
                out
            }
            return recordResult(CommandResult(true, 0, bounded.trimEnd(), "", ms, cmdLabel))
        }
        fun fail(err: String, code: Int = 1): CommandResult {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            return recordResult(CommandResult(false, code, "", err, ms, cmdLabel))
        }

        if (exe.contains('/') || exe.contains('\\') || exe.contains("..")) {
            return fail("安全拦截：沙箱禁止通过路径执行外部二进制（$rawExe），仅支持受控工作区内置命令。", 126)
        }

        return when (exe) {
            "help" -> ok(
                buildString {
                    appendLine("=== Sol In-Process Safe Workspace Sandbox ===")
                    appendLine("文件与目录: pwd, ls [path], cat <file>, head [-n N] <file>, tail [-n N] <file>, wc <file>, grep <text> <file>")
                    appendLine("写入与管理: write <file> <content>, append <file> <content>, mkdir <dir>, cp <src> <dst>, mv <src> <dst>, rm <file>")
                    appendLine("内置安全工具: sysinfo, md-note <title> <body>, json-fmt <file>, csv-summary <file>, text-stats <file>, pkg list, date, echo, env")
                },
            )

            "pwd" -> ok(workDir.absolutePath)

            "date" -> ok(SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date()))

            "echo" -> ok(args.joinToString(" "))

            "env" -> ok(
                "SOL_SANDBOX=${rootDir.absolutePath}\nSOL_WORK=${workDir.absolutePath}\nSOL_PKG=${pkgDir.absolutePath}\nSANDBOX_MODE=in_process_allowlist",
            )

            "ls" -> {
                val targetArg = args.firstOrNull { !it.startsWith("-") } ?: "."
                val target = resolveConfinedFile(targetArg)
                    ?: return fail("路径越界拦截：仅允许访问沙箱目录内路径")
                if (!target.exists()) return fail("路径不存在：$targetArg")
                if (target.isFile) {
                    return ok("${target.name}\t${target.length()} B")
                }
                val children = target.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
                if (children.isEmpty()) return ok("(空目录)")
                val lines = children.take(200).map { f ->
                    if (f.isDirectory) "${f.name}/" else "${f.name}\t(${f.length()} B)"
                }
                ok(lines.joinToString("\n"))
            }

            "cat", "read" -> {
                val pathArg = args.firstOrNull() ?: return fail("用法: cat <path>")
                val target = resolveConfinedFile(pathArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) fail(err) else ok(text.orEmpty())
            }

            "head", "tail" -> {
                var count = 10
                var pathArg: String? = null
                var idx = 0
                while (idx < args.size) {
                    val a = args[idx]
                    if (a == "-n" && idx + 1 < args.size) {
                        count = (args[idx + 1].toIntOrNull() ?: 10).coerceIn(1, 500)
                        idx += 2
                    } else if (a.startsWith("-n") && a.length > 2) {
                        count = (a.substring(2).toIntOrNull() ?: 10).coerceIn(1, 500)
                        idx++
                    } else if (!a.startsWith("-")) {
                        pathArg = a
                        idx++
                    } else {
                        idx++
                    }
                }
                val fileArg = pathArg ?: return fail("用法: $exe [-n 10] <path>")
                val target = resolveConfinedFile(fileArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val allLines = text.orEmpty().lines()
                val slice = if (exe == "head") allLines.take(count) else allLines.takeLast(count)
                ok(slice.joinToString("\n"))
            }

            "wc" -> {
                val pathArg = args.lastOrNull { !it.startsWith("-") } ?: return fail("用法: wc <path>")
                val target = resolveConfinedFile(pathArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val content = text.orEmpty()
                val lineCount = if (content.isEmpty()) 0 else content.lines().size
                val wordCount = content.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.size ?: 0
                ok("lines=$lineCount words=$wordCount bytes=${target.length()} file=${target.name}")
            }

            "grep" -> {
                val cleanArgs = args.filterNot { it.startsWith("-") }
                if (cleanArgs.size < 2) return fail("用法: grep <keyword> <path>")
                val needle = cleanArgs[0]
                val ignoreCase = args.any { it == "-i" }
                val target = resolveConfinedFile(cleanArgs[1])
                    ?: return fail("路径越界拦截：仅允许检索沙箱内文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val matches = text.orEmpty().lines().mapIndexedNotNull { i, line ->
                    if (line.contains(needle, ignoreCase = ignoreCase)) "${i + 1}: $line" else null
                }.take(200)
                ok(if (matches.isEmpty()) "(无匹配行)" else matches.joinToString("\n"))
            }

            "write", "append" -> {
                if (args.size < 2) return fail("用法: $exe <rel_path> <content>")
                val target = resolveWritableWorkFile(args[0])
                    ?: return fail("路径越界拦截：仅允许写入沙箱 work/ 目录内文件")
                val body = args.drop(1).joinToString(" ")
                val bodyBytes = body.toByteArray(Charsets.UTF_8)
                val existingLen = if (exe == "append" && target.isFile) target.length() else 0L
                if (existingLen + bodyBytes.size > MAX_FILE_WRITE_BYTES) {
                    return fail("写入内容超过沙箱单文件大小上限（${MAX_FILE_WRITE_BYTES / 1024} KB）")
                }
                runCatching {
                    target.parentFile?.mkdirs()
                    if (exe == "append") target.appendText(body, Charsets.UTF_8)
                    else target.writeText(body, Charsets.UTF_8)
                }.getOrElse { e -> return fail("写入失败：${e.message}") }
                ok("Saved: ${target.name} (${target.length()} B)")
            }

            "mkdir" -> {
                val dirArg = args.firstOrNull { !it.startsWith("-") } ?: return fail("用法: mkdir <dir>")
                val target = resolveWritableWorkFile(dirArg)
                    ?: return fail("路径越界拦截：仅允许在沙箱 work/ 目录内创建目录")
                if (target.exists() && target.isDirectory) return ok("目录已存在：${target.name}")
                if (target.mkdirs()) ok("已创建目录：${target.name}") else fail("创建目录失败：${target.name}")
            }

            "rm" -> {
                val pathArg = args.firstOrNull { !it.startsWith("-") } ?: return fail("用法: rm <file>")
                val target = resolveWritableWorkFile(pathArg)
                    ?: return fail("路径越界拦截：仅允许删除沙箱 work/ 目录内文件")
                if (!target.exists()) return fail("文件不存在：$pathArg")
                if (target.isDirectory && target.listFiles()?.isNotEmpty() == true) {
                    return fail("拒绝删除非空目录：$pathArg")
                }
                if (target.delete()) ok("已删除：${target.name}") else fail("删除失败：${target.name}")
            }

            "cp", "mv" -> {
                if (args.size < 2) return fail("用法: $exe <src> <dst>")
                val src = resolveConfinedFile(args[0])
                    ?: return fail("源路径越界拦截")
                val dst = resolveWritableWorkFile(args[1])
                    ?: return fail("目标路径越界拦截：仅允许写入 work/ 目录")
                if (!src.isFile) return fail("源文件不存在或不是普通文件：${args[0]}")
                if (src.length() > MAX_FILE_WRITE_BYTES) {
                    return fail("文件超过沙箱大小上限（${MAX_FILE_WRITE_BYTES / 1024} KB）")
                }
                runCatching {
                    dst.parentFile?.mkdirs()
                    src.copyTo(dst, overwrite = true)
                    if (exe == "mv") {
                        val canonicalWork = workDir.canonicalPath + File.separator
                        if (src.canonicalPath.startsWith(canonicalWork)) {
                            src.delete()
                        }
                    }
                }.getOrElse { e -> return fail("操作失败：${e.message}") }
                ok("${if (exe == "mv") "Moved" else "Copied"}: ${src.name} -> ${dst.name}")
            }

            "pkg" -> {
                val list = listPackages()
                if (list.isEmpty()) ok("当前尚未安装沙箱内置工具包，可安装：${BUILTIN_CATALOG_SPECS.keys.joinToString(", ")}")
                else ok(list.joinToString("\n") { "${it.id} (${it.version}) - ${it.description}" })
            }

            // ---- Verified Built-In In-Process Catalog Tools (ZERO shell execution) ----
            "sysinfo" -> {
                val workCount = workDir.listFiles()?.size ?: 0
                val freeMb = rootDir.usableSpace / (1024L * 1024L)
                ok(
                    buildString {
                        appendLine("=== Sol In-Process Mobile Sandbox ===")
                        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
                        appendLine("Sandbox Root: ${rootDir.absolutePath}")
                        appendLine("Available Storage: ${freeMb} MB")
                        appendLine("Work Files: $workCount")
                    },
                )
            }

            "md-note" -> {
                val rawTitle = args.getOrNull(0)?.trim().orEmpty().ifBlank { "note" }
                val safeTitle = rawTitle.replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]"), "_").take(48).ifBlank { "note" }
                val body = args.drop(1).joinToString(" ").ifBlank { "Created in Sol Sandbox" }
                val outFile = resolveWritableWorkFile("$safeTitle.md")
                    ?: return fail("无效的笔记文件名")
                val md = "# $rawTitle\n\n$body\n"
                if (md.toByteArray(Charsets.UTF_8).size > MAX_FILE_WRITE_BYTES) {
                    return fail("文档内容超过沙箱大小上限")
                }
                runCatching { outFile.writeText(md, Charsets.UTF_8) }
                    .getOrElse { e -> return fail("保存笔记失败：${e.message}") }
                ok("Saved: ${outFile.absolutePath}")
            }

            "json-fmt" -> {
                val fileArg = args.firstOrNull() ?: return fail("用法: json-fmt <file>")
                val target = resolveConfinedFile(fileArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内 JSON 文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val formatted = runCatching {
                    val parsed = prettyJson.parseToJsonElement(text.orEmpty())
                    prettyJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), parsed)
                }.getOrElse { e -> return fail("JSON 格式解析失败：${e.message}") }
                ok(formatted)
            }

            "csv-summary" -> {
                val fileArg = args.firstOrNull() ?: return fail("用法: csv-summary <file.csv>")
                val target = resolveConfinedFile(fileArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内 CSV 文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val lines = text.orEmpty().lines().filter { it.isNotEmpty() }
                val cols = lines.firstOrNull()?.split(',')?.size ?: 0
                ok("Lines: ${lines.size}, Columns: $cols\n" + lines.take(10).joinToString("\n"))
            }

            "text-stats" -> {
                val fileArg = args.firstOrNull() ?: return fail("用法: text-stats <file>")
                val target = resolveConfinedFile(fileArg)
                    ?: return fail("路径越界拦截：仅允许读取沙箱内文件")
                val (text, err) = readBoundedFileText(target)
                if (err != null) return fail(err)
                val raw = text.orEmpty()
                val sha = MessageDigest.getInstance("SHA-256")
                    .digest(raw.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                ok("file=${target.name}\nchars=${raw.length}\nlines=${raw.lines().size}\nbytes=${target.length()}\nsha256=${sha.take(32)}…")
            }

            "net-check" -> {
                ok("网络底层 Shell 探测（ping/sh）已在安全沙箱中禁用；请使用内置浏览器或网络诊断面板。")
            }

            else -> fail(
                "安全拦截：命令 `$rawExe` 不在受控进程内沙箱白名单中（已禁用 `/system/bin/sh` 任意命令执行）。输入 `help` 查看支持的工作区命令。",
                126,
            )
        }
    }

    /**
     * Installs a verified built-in catalog utility or saves a non-executable text template inside the sandbox.
     * Arbitrary remote code/script download & execution via [sourceUrl] is strictly blocked.
     */
    suspend fun installPackage(
        nameOrId: String,
        sourceUrl: String = "",
        inlineContent: String = "",
        description: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val key = nameOrId.trim().ifBlank { "tool_${System.currentTimeMillis() % 10000}" }
        val safeId = key.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]"), "_").take(32).ifBlank { "tool" }

        if (sourceUrl.isNotBlank()) {
            return@withContext false to "安全拦截：禁止从远端 URL 下载并安装任意可执行脚本或代码（已禁用远程代码执行）。仅支持内置安全工具目录：${BUILTIN_CATALOG_SPECS.keys.joinToString(", ")}。"
        }

        val builtinDesc = BUILTIN_CATALOG_SPECS[safeId]
        val finalDoc: String
        val kind: String
        val desc: String

        when {
            builtinDesc != null -> {
                finalDoc = "# Built-in In-Process Tool: $safeId\n$builtinDesc\n"
                kind = "catalog"
                desc = description.ifBlank { builtinDesc }
            }
            inlineContent.isNotBlank() -> {
                if (inlineContent.toByteArray(Charsets.UTF_8).size > MAX_FILE_WRITE_BYTES) {
                    return@withContext false to "内容大小超过沙箱单文件上限（${MAX_FILE_WRITE_BYTES / 1024} KB）"
                }
                finalDoc = inlineContent
                kind = "custom"
                desc = description.ifBlank { "用户沙箱纯文本模板（非可执行）" }
            }
            else -> {
                return@withContext false to "未找到内置工具「$safeId」；支持的安全工具目录：${BUILTIN_CATALOG_SPECS.keys.joinToString(", ")}"
            }
        }

        val targetPkg = File(pkgDir, "$safeId.txt")
        runCatching {
            targetPkg.writeText(finalDoc, Charsets.UTF_8)
        }.getOrElse { e ->
            return@withContext false to "写入沙箱失败：${e.message}"
        }

        val entry = InstalledPackage(
            id = safeId,
            name = key,
            version = "1.0.0",
            kind = kind,
            entryPath = targetPkg.absolutePath,
            description = desc,
            installedAtMs = System.currentTimeMillis(),
        )
        val next = listOf(entry) + listPackages().filterNot { it.id == safeId }
        savePackages(next)
        true to "✓ 已登记「$key」到进程内安全沙箱（输入 `$safeId` 或 `help` 使用受控工作区命令）"
    }

    /**
     * Executes an allowlisted in-process sandbox utility directly without spawning `/system/bin/sh`.
     */
    suspend fun runExecutableArgs(
        executableName: String,
        args: List<String>,
        timeoutSec: Long = 25L,
    ): CommandResult = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val cleanExe = executableName.trim()
        val cmdLabel = (listOf(cleanExe) + args).joinToString(" ")
        val t0 = System.nanoTime()
        if (cleanExe.isBlank() || cleanExe.contains("..") || cleanExe.contains("/") || cleanExe.contains("\\")) {
            return@withContext recordResult(CommandResult(false, 126, "", "无效的可执行工具名", 1L, cleanExe))
        }
        return@withContext executeAllowlistedOp(cleanExe, args, cmdLabel, t0)
    }

    fun uninstallPackage(id: String): Boolean {
        val clean = id.trim()
        if (clean.isEmpty() || clean.contains("..") || clean.contains("/") || clean.contains("\\") ||
            !clean.matches(Regex("^[A-Za-z0-9._-]{1,64}$"))
        ) {
            return false
        }
        val binRoot = runCatching { binDir.canonicalPath + File.separator }.getOrNull() ?: return false
        val pkgRoot = runCatching { pkgDir.canonicalPath + File.separator }.getOrNull() ?: return false
        val binTarget = File(binDir, clean)
        val pkgTargetSh = File(pkgDir, "$clean.sh")
        val pkgTargetTxt = File(pkgDir, "$clean.txt")
        runCatching {
            if (binTarget.exists() && binTarget.canonicalPath.startsWith(binRoot)) binTarget.delete()
        }
        runCatching {
            if (pkgTargetSh.exists() && pkgTargetSh.canonicalPath.startsWith(pkgRoot)) pkgTargetSh.delete()
        }
        runCatching {
            if (pkgTargetTxt.exists() && pkgTargetTxt.canonicalPath.startsWith(pkgRoot)) pkgTargetTxt.delete()
        }
        val next = listPackages().filterNot { it.id == clean }
        savePackages(next)
        return true
    }

    fun exportSandboxFileToAssistant(relPath: String): Pair<Boolean, String> {
        val clean = relPath.trim().trimStart('/')
        if (clean.isEmpty() || clean.contains("..") || clean.contains("\\")) return false to "无效路径"
        val src = File(rootDir, clean)
        val canonicalRoot = runCatching { rootDir.canonicalPath + File.separator }.getOrNull()
            ?: return false to "沙箱路径不可用"
        val canonicalSrc = runCatching { src.canonicalPath }.getOrNull()
            ?: return false to "无效文件路径"
        // Block symlink escape outside sandboxRoot (e.g. symlink to shared_prefs)!
        if (!canonicalSrc.startsWith(canonicalRoot)) {
            return false to "安全拦截：禁止导出沙箱目录之外的文件或软链接"
        }
        if (!src.isFile || !src.exists()) return false to "未找到该沙箱文件"
        val saved = fileAssistant.importExistingFile(src, folder = "sandbox", caption = "来自手机沙箱：$clean")
            ?: return false to "导出失败"
        return true to "✓ 已保存到「${saved.displayLocation}」"
    }

    fun resetSandbox(): Pair<Boolean, String> {
        synchronized(lock) {
            runCatching { rootDir.deleteRecursively() }
            recentOutputs.clear()
            ensureBaseDirs()
        }
        return true to "✓ 手机沙箱已重置清空"
    }

    fun snapshotJson(): String {
        ensureBaseDirs()
        val installed = listPackages()
        val installedIds = installed.map { it.id }.toSet()
        val catalog = BUILTIN_CATALOG_SPECS.entries.map { (id, desc) ->
            CatalogPackage(
                id = id,
                name = id,
                version = "1.0.0",
                description = desc,
                installed = id in installedIds,
            )
        }
        val files = buildList {
            listOf("work" to workDir, "pkg" to pkgDir).forEach { (prefix, dir) ->
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.take(30)?.forEach { f ->
                    add(
                        SandboxFileItem(
                            name = f.name,
                            relPath = "$prefix/${f.name}",
                            sizeBytes = if (f.isFile) f.length() else 0L,
                            isDir = f.isDirectory,
                            modifiedMs = f.lastModified(),
                        ),
                    )
                }
            }
        }
        val outs = synchronized(lock) { recentOutputs.toList() }
        return json.encodeToString(
            SandboxSnapshot(
                rootPath = rootDir.absolutePath,
                packages = installed,
                catalog = catalog,
                files = files,
                recentOutputs = outs.take(8),
            ),
        )
    }

    companion object {
        private const val MAX_FILE_READ_BYTES = 256 * 1024L
        private const val MAX_FILE_WRITE_BYTES = 512 * 1024
        private const val MAX_MANIFEST_BYTES = 256 * 1024L
        private const val MAX_OUTPUT_CHARS = 32_000
        private const val MAX_COMMAND_CHARS = 8_192

        private val BUILTIN_CATALOG_SPECS: Map<String, String> = linkedMapOf(
            "sysinfo" to "设备环境与沙箱工作区空间速查（进程内安全实现）",
            "md-note" to "快速生成 Markdown 文档并输出到沙箱工作区",
            "json-fmt" to "轻量 JSON 格式校验与美化工具",
            "csv-summary" to "表格 CSV 行列统计与前 10 行预览工具",
            "text-stats" to "沙箱文本字数/行数统计与 SHA-256 摘要工具",
        )
    }
}
