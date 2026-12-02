/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.core.net.SolSharedHttp
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Isolated App-Private Mobile Sandbox (`filesDir/sol_sandbox/`).
 *
 * Lets users and the Sol agent freely install scripts, CLI utilities, packages, and scratch tools
 * inside a self-contained workspace (`bin/`, `pkg/`, `scripts/`, `work/`, `tmp/`), execute sandboxed
 * shell/script commands with bounded timeouts, export artifacts into **Sol File Assistant**, and
 * reset the entire sandbox in one tap without touching app data or host system settings.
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
    private val lock = Any()
    private val recentOutputs = ArrayDeque<CommandResult>()

    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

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
            if (manifestFile.exists()) json.decodeFromString<List<InstalledPackage>>(manifestFile.readText())
            else emptyList()
        }.getOrDefault(emptyList())
    }

    private fun savePackages(list: List<InstalledPackage>) = synchronized(lock) {
        runCatching {
            ensureBaseDirs()
            manifestFile.writeText(json.encodeToString(list))
        }
    }

    /**
     * Builds a W^X-safe shell prelude for Android 10–17 where direct execve() of scripts inside
     * app data directories fails with `EACCES`. Wraps every installed tool in `binDir` via
     * `/system/bin/sh "$SOL_SANDBOX_BIN/<tool>" "$@"` (functions for POSIX identifiers and
     * aliases for hyphenated tool names like `md-note` / `json-fmt`).
     */
    private fun buildSandboxToolPrelude(): String {
        val tools = binDir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.filter { SAFE_TOOL_NAME_REGEX.matches(it) && it !in SHELL_RESERVED_WORDS }
            ?.sorted()
            ?.toList()
            .orEmpty()
        if (tools.isEmpty()) return ""
        val sb = StringBuilder()
        var hasAlias = false
        val body = StringBuilder()
        for (tool in tools) {
            if (POSIX_FUNC_NAME_REGEX.matches(tool)) {
                body.append(tool)
                    .append("() { /system/bin/sh \"\$SOL_SANDBOX_BIN/")
                    .append(tool)
                    .append("\" \"\$@\"; }\n")
            } else {
                hasAlias = true
                body.append("alias ")
                    .append(tool)
                    .append("='/system/bin/sh \"\$SOL_SANDBOX_BIN/")
                    .append(tool)
                    .append("\"'\n")
            }
        }
        if (hasAlias) {
            sb.append("if [ -n \"\${BASH_VERSION:-}\" ]; then shopt -s expand_aliases 2>/dev/null; fi\n")
        }
        sb.append(body)
        return sb.toString()
    }

    /** Executes a shell command inside `sol_sandbox/work` with sandboxed HOME/TMPDIR/PATH and a 25s timeout. */
    suspend fun runCommand(command: String, timeoutSec: Long = 25L): CommandResult = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val cmd = command.trim()
        if (cmd.isBlank()) {
            return@withContext CommandResult(false, -1, "", "命令不能为空", 0L, cmd)
        }
        val t0 = System.nanoTime()
        val res = runCatching {
            val effectiveCmd = buildSandboxToolPrelude() + cmd
            val pb = ProcessBuilder("/system/bin/sh", "-c", effectiveCmd)
            pb.directory(workDir)
            val env = pb.environment()
            env["HOME"] = rootDir.absolutePath
            env["SOL_SANDBOX"] = rootDir.absolutePath
            env["SOL_SANDBOX_BIN"] = binDir.absolutePath
            env["SOL_WORK"] = workDir.absolutePath
            env["SOL_PKG"] = pkgDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            val basePath = env["PATH"].orEmpty().ifBlank { "/system/bin:/system/xbin" }
            env["PATH"] = "${binDir.absolutePath}:$basePath"

            val proc = pb.start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            var outTruncated = false
            var errTruncated = false
            // Always drain stdout/stderr completely to EOF even after keeping the first 32KB/16KB,
            // preventing SIGPIPE from killing child processes that produce >64KB output!
            val tOut = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        var n: Int
                        while (r.read(buf).also { n = it } >= 0) {
                            val remaining = 32_000 - outBuf.length
                            if (remaining > 0) {
                                outBuf.append(buf, 0, minOf(n, remaining))
                            } else {
                                outTruncated = true
                            }
                        }
                    }
                }
            }.apply { start() }
            val tErr = Thread {
                runCatching {
                    proc.errorStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        var n: Int
                        while (r.read(buf).also { n = it } >= 0) {
                            val remaining = 16_000 - errBuf.length
                            if (remaining > 0) {
                                errBuf.append(buf, 0, minOf(n, remaining))
                            } else {
                                errTruncated = true
                            }
                        }
                    }
                }
            }.apply { start() }

            val finished = proc.waitFor(timeoutSec.coerceIn(3L, 60L), TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
            }
            tOut.join(1000L)
            tErr.join(1000L)
            val code = if (finished) proc.exitValue() else 124
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val outText = outBuf.toString().trim() + if (outTruncated) "\n…(输出已截断至前 32KB)" else ""
            val errText = errBuf.toString().trim() + if (errTruncated) "\n…(stderr 已截断至前 16KB)" else ""
            CommandResult(
                ok = finished && code == 0,
                exitCode = code,
                stdout = outText.trim(),
                stderr = if (!finished) "执行超时（已自动终止）\n$errText".trim() else errText.trim(),
                elapsedMs = ms,
                command = cmd,
            )
        }.getOrElse { e ->
            CommandResult(false, -1, "", e.message ?: "沙箱执行失败", (System.nanoTime() - t0) / 1_000_000L, cmd)
        }
        synchronized(lock) {
            recentOutputs.addFirst(res)
            while (recentOutputs.size > 20) recentOutputs.removeLast()
        }
        res
    }

    /** Installs a catalog tool, remote URL script/package, or inline custom script directly into the sandbox. */
    suspend fun installPackage(
        nameOrId: String,
        sourceUrl: String = "",
        inlineContent: String = "",
        description: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val key = nameOrId.trim().ifBlank { "tool_${System.currentTimeMillis() % 10000}" }
        val safeId = key.lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(32).ifBlank { "tool" }

        val builtinScript = BUILTIN_CATALOG_SCRIPTS[safeId]
        val finalScript: String
        val kind: String
        val desc: String

        when {
            inlineContent.isNotBlank() -> {
                finalScript = inlineContent
                kind = "custom"
                desc = description.ifBlank { "用户自定义沙箱工具" }
            }
            sourceUrl.isNotBlank() -> {
                val downloaded = runCatching {
                    val req = Request.Builder().url(sourceUrl.trim()).get().build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        resp.body?.string().orEmpty()
                    }
                }.getOrElse { e -> return@withContext false to "下载失败：${e.message}" }
                if (downloaded.isBlank()) return@withContext false to "远端内容为空"
                finalScript = downloaded
                kind = "url_tool"
                desc = description.ifBlank { "从 $sourceUrl 安装" }
            }
            builtinScript != null -> {
                finalScript = builtinScript.second
                kind = "catalog"
                desc = builtinScript.first
            }
            else -> {
                // Create a ready-to-edit sandbox package scaffold
                finalScript = "#!/system/bin/sh\necho \"Sol Sandbox Tool [$safeId] ready! args: \$*\"\n"
                kind = "script"
                desc = description.ifBlank { "沙箱脚本工具（位于 bin/$safeId）" }
            }
        }

        val targetBin = File(binDir, safeId)
        val targetPkg = File(pkgDir, "$safeId.sh")
        runCatching {
            targetBin.writeText(finalScript)
            targetBin.setExecutable(true, false)
            targetPkg.writeText(finalScript)
        }.getOrElse { e ->
            return@withContext false to "写入沙箱失败：${e.message}"
        }

        val entry = InstalledPackage(
            id = safeId,
            name = key,
            version = "1.0.0",
            kind = kind,
            entryPath = targetBin.absolutePath,
            description = desc,
            installedAtMs = System.currentTimeMillis(),
        )
        val next = listOf(entry) + listPackages().filterNot { it.id == safeId }
        savePackages(next)
        true to "✓ 已安装「$key」到手机沙箱（可在终端直接运行 `$safeId`）"
    }

    /**
     * Executes a sandboxed binary/script directly via [ProcessBuilder] argument array (ZERO `sh -c` shell
     * metacharacter injection) while draining stdout/stderr completely to EOF to avoid SIGPIPE.
     */
    suspend fun runExecutableArgs(
        executableName: String,
        args: List<String>,
        timeoutSec: Long = 25L,
    ): CommandResult = withContext(Dispatchers.IO) {
        ensureBaseDirs()
        val cleanExe = executableName.trim()
        if (cleanExe.isBlank() || cleanExe.contains("..") || cleanExe.contains("/") || cleanExe.contains("\\")) {
            return@withContext CommandResult(false, -1, "", "无效的可执行文件名", 0L, cleanExe)
        }
        val binFile = File(binDir, cleanExe)
        val canonicalBinRoot = binDir.canonicalPath + File.separator
        if (!binFile.isFile || !binFile.canonicalPath.startsWith(canonicalBinRoot)) {
            return@withContext CommandResult(false, -1, "", "沙箱中未找到可执行插件：$cleanExe", 0L, cleanExe)
        }
        val cmdLabel = (listOf(cleanExe) + args).joinToString(" ")
        val t0 = System.nanoTime()
        val res = runCatching {
            val pb = ProcessBuilder(listOf("/system/bin/sh", binFile.canonicalPath) + args)
            pb.directory(workDir)
            val env = pb.environment()
            env["HOME"] = rootDir.absolutePath
            env["SOL_SANDBOX"] = rootDir.absolutePath
            env["SOL_SANDBOX_BIN"] = binDir.absolutePath
            env["SOL_WORK"] = workDir.absolutePath
            env["SOL_PKG"] = pkgDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            val basePath = env["PATH"].orEmpty().ifBlank { "/system/bin:/system/xbin" }
            env["PATH"] = "${binDir.absolutePath}:$basePath"

            val proc = pb.start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            var outTruncated = false
            var errTruncated = false
            val tOut = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        var n: Int
                        while (r.read(buf).also { n = it } >= 0) {
                            val rem = 32_000 - outBuf.length
                            if (rem > 0) outBuf.append(buf, 0, minOf(n, rem)) else outTruncated = true
                        }
                    }
                }
            }.apply { start() }
            val tErr = Thread {
                runCatching {
                    proc.errorStream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        var n: Int
                        while (r.read(buf).also { n = it } >= 0) {
                            val rem = 16_000 - errBuf.length
                            if (rem > 0) errBuf.append(buf, 0, minOf(n, rem)) else errTruncated = true
                        }
                    }
                }
            }.apply { start() }
            val finished = proc.waitFor(timeoutSec.coerceIn(3L, 60L), TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            tOut.join(1000L)
            tErr.join(1000L)
            val code = if (finished) proc.exitValue() else 124
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val outText = outBuf.toString().trim() + if (outTruncated) "\n…(输出已截断至前 32KB)" else ""
            val errText = errBuf.toString().trim() + if (errTruncated) "\n…(stderr 已截断至前 16KB)" else ""
            CommandResult(
                ok = finished && code == 0,
                exitCode = code,
                stdout = outText.trim(),
                stderr = if (!finished) "执行超时（已自动终止）\n$errText".trim() else errText.trim(),
                elapsedMs = ms,
                command = cmdLabel,
            )
        }.getOrElse { e ->
            CommandResult(false, -1, "", e.message ?: "沙箱插件执行失败", (System.nanoTime() - t0) / 1_000_000L, cmdLabel)
        }
        synchronized(lock) {
            recentOutputs.addFirst(res)
            while (recentOutputs.size > 20) recentOutputs.removeLast()
        }
        res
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
        val pkgTarget = File(pkgDir, "$clean.sh")
        runCatching {
            if (binTarget.exists() && binTarget.canonicalPath.startsWith(binRoot)) binTarget.delete()
        }
        runCatching {
            if (pkgTarget.exists() && pkgTarget.canonicalPath.startsWith(pkgRoot)) pkgTarget.delete()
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
        val catalog = BUILTIN_CATALOG_SCRIPTS.entries.map { (id, pair) ->
            CatalogPackage(
                id = id,
                name = id,
                version = "1.0.0",
                description = pair.first,
                installed = id in installedIds,
            )
        }
        val files = buildList {
            listOf("work" to workDir, "bin" to binDir, "pkg" to pkgDir).forEach { (prefix, dir) ->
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
        private val SAFE_TOOL_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val POSIX_FUNC_NAME_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val SHELL_RESERVED_WORDS = setOf(
            "if", "then", "else", "elif", "fi", "do", "done", "case", "esac",
            "for", "while", "until", "in", "function", "select", "time",
            "alias", "unalias", "cd", "eval", "exec", "exit", "export",
            "local", "readonly", "return", "set", "shift", "trap", "unset",
            "true", "false", "test", "echo", "printf", "read",
        )

        private val BUILTIN_CATALOG_SCRIPTS: Map<String, Pair<String, String>> = linkedMapOf(
            "sysinfo" to (
                "设备环境、磁盘与内存速查工具" to
                    "#!/system/bin/sh\necho \"=== Sol Mobile Sandbox ===\"\nuname -a\ndf -h \"\$SOL_SANDBOX\" 2>/dev/null || true\nls -la \"\$SOL_WORK\"\n"
            ),
            "md-note" to (
                "快速生成 Markdown 文档并输出到沙箱工作区" to
                    "#!/system/bin/sh\nTITLE=\"\${1:-note}\"\nBODY=\"\${2:-Created in Sol Sandbox}\"\nOUT=\"\$SOL_WORK/\${TITLE}.md\"\nprintf '# %s\n\n%s\n' \"\$TITLE\" \"\$BODY\" > \"\$OUT\"\necho \"Saved: \$OUT\"\n"
            ),
            "json-fmt" to (
                "轻量 JSON 键值提取与检查工具" to
                    "#!/system/bin/sh\nif [ -z \"\$1\" ]; then echo \"Usage: json-fmt <file>\"; exit 1; fi\ncat \"\$1\" | tr ',' '\\n'\n"
            ),
            "csv-summary" to (
                "表格 CSV 行列统计与前 10 行预览工具" to
                    "#!/system/bin/sh\nif [ -z \"\$1\" ]; then echo \"Usage: csv-summary <file.csv>\"; exit 1; fi\necho \"Lines: \$(wc -l < \"\$1\")\"\nhead -n 10 \"\$1\"\n"
            ),
            "net-check" to (
                "网络连通性与 DNS/HTTP 延迟检测工具" to
                    "#!/system/bin/sh\nHOST=\"\${1:-1.1.1.1}\"\nping -c 2 -W 2 \"\$HOST\" 2>&1 || echo \"ping restricted in sandbox\"\n"
            ),
        )
    }
}
