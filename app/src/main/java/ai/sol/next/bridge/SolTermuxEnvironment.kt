/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import android.content.Context
import android.os.Build
import android.system.Os
import ai.sol.next.BuildConfig
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * **Sol Embedded Termux Workstation (`SolTermuxEnvironment`)**
 *
 * Provides a real, self-contained Linux / Termux FHS working environment (`$PREFIX` + `$HOME` +
 * real GNU Bash, BusyBox 160+ utilities, Python 3.12 + pip, Bun/Node/TypeScript/npm, Git,
 * ripgrep, fd, jq, curl, sqlite3, and Codex CLI) inside Sol Next on unrooted Android 10–17
 * (`targetSdk = 36`, 16KB page-size compliant).
 *
 * W^X SELinux compliance (`targetSdk >= 29`):
 *  - Every ELF executable and shared library is packaged in `jniLibs/<abi>/libsol_t_<name>.so` /
 *    `libsol_py_<mod>.so` and extracted by PackageManager into `nativeLibraryDir` (`apk_data_file`).
 *  - `$PREFIX/bin`, `$PREFIX/lib`, and `$PREFIX/lib/python3.12/lib-dynload` expose them
 *    with standard UNIX names via POSIX symlinks pointing to `nativeLibraryDir`.
 *  - Pure-text assets (Python 3.12 stdlib + pip, CA certificate bundle exported from Android's
 *    `AndroidCAStore`, `.bashrc`, `.gitconfig`, `sol-pkg.py`) live in writable `filesDir/termux/`.
 *  - `SolTermuxNetProxy` supplies full Android DNS + HTTPS/HTTP networking to static musl tools.
 */
class SolTermuxEnvironment(
    private val context: Context,
    private val workspaceRootProvider: () -> File,
) {
    data class Capabilities(
        val bootstrapped: Boolean,
        val prefixPath: String,
        val homePath: String,
        val workspacePath: String,
        val nativeLibDir: String,
        val abiArch: String,
        val hasBash: Boolean,
        val hasBusybox: Boolean,
        val hasPython3: Boolean,
        val hasBunNode: Boolean,
        val hasGit: Boolean,
        val hasRipgrep: Boolean,
        val hasFd: Boolean,
        val hasJq: Boolean,
        val hasCurl: Boolean,
        val hasSqlite3: Boolean,
        val hasCodex: Boolean,
        val hasExecDispatcher: Boolean,
        val hasPty: Boolean,
        val hasCaBundle: Boolean,
        val pythonStdlibReady: Boolean,
    ) {
        val availableTools: List<String>
            get() = buildList {
                if (hasBash) add("bash")
                if (hasBusybox) add("busybox(160+)")
                if (hasPython3) add("python3/pip")
                if (hasBunNode) add("bun/node/npm/ts")
                if (hasGit) add("git")
                if (hasRipgrep) add("rg")
                if (hasFd) add("fd")
                if (hasJq) add("jq")
                if (hasCurl) add("curl")
                if (hasSqlite3) add("sqlite3")
                if (hasCodex) add("codex")
            }

        val readyCount: Int get() = availableTools.size
        val isFullDesktopGrade: Boolean get() = hasBash && hasBusybox && (hasPython3 || hasBunNode)
    }

    data class ExecResult(
        val ok: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val elapsedMs: Long,
        val command: String,
        val timedOut: Boolean = false,
    )

    val termuxRoot: File by lazy { File(context.filesDir, "termux").apply { mkdirs() } }
    val prefixDir: File by lazy { File(termuxRoot, "usr").apply { mkdirs() } }
    val homeDir: File by lazy { File(termuxRoot, "home").apply { mkdirs() } }
    val binDir: File by lazy { File(prefixDir, "bin").apply { mkdirs() } }
    val libDir: File by lazy { File(prefixDir, "lib").apply { mkdirs() } }
    val bionicLibDir: File by lazy { File(prefixDir, "bionic-lib").apply { mkdirs() } }
    val etcDir: File by lazy { File(prefixDir, "etc").apply { mkdirs() } }
    val tlsDir: File by lazy { File(etcDir, "tls").apply { mkdirs() } }
    val caCertFile: File by lazy { File(tlsDir, "cert.pem") }
    val tmpDir: File by lazy { File(prefixDir, "tmp").apply { mkdirs() } }
    val varCacheDir: File by lazy { File(prefixDir, "var/cache").apply { mkdirs() } }
    val libexecDir: File by lazy { File(prefixDir, "libexec").apply { mkdirs() } }
    val gitCoreDir: File by lazy { File(libexecDir, "git-core").apply { mkdirs() } }
    val gitTemplatesDir: File by lazy { File(prefixDir, "share/git-core/templates").apply { mkdirs() } }
    val pythonLibDir: File by lazy { File(libDir, "python3.12").apply { mkdirs() } }
    val pythonDynloadDir: File by lazy { File(pythonLibDir, "lib-dynload").apply { mkdirs() } }
    val pythonSitePackagesDir: File by lazy { File(pythonLibDir, "site-packages").apply { mkdirs() } }

    private val bootstrapLock = Any()
    private val proxyRef = AtomicReference<SolTermuxNetProxy?>(null)

    @Volatile
    private var lastStampedNativeDir: String = ""

    fun nativeLibDirFile(): File = File(context.applicationInfo.nativeLibraryDir)

    fun detectLinuxArch(): String {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty().lowercase(Locale.ROOT)
        return when {
            abi.contains("x86_64") || abi.contains("amd64") -> "x86_64"
            else -> "aarch64"
        }
    }

    fun isBashAvailable(): Boolean =
        File(nativeLibDirFile(), LIB_BASH).let { it.isFile && it.canExecute() }

    fun ensureProxyAddress(): String? = runCatching {
        val existing = proxyRef.get()
        if (existing != null) return@runCatching existing.address
        synchronized(bootstrapLock) {
            val again = proxyRef.get()
            if (again != null) return@synchronized again.address
            val created = SolTermuxNetProxy()
            proxyRef.set(created)
            created.address
        }
    }.getOrNull()

    fun redactProxySecrets(text: String): String =
        proxyRef.get()?.redact(text) ?: text

    /**
     * Idempotently initializes the embedded Termux FHS directory layout, CA trust bundle,
     * `nativeLibraryDir` symlink trees, Python 3.12 stdlib, `.bashrc`, `.gitconfig`, and `pkg`.
     * Automatically re-links symlinks whenever Android changes `nativeLibraryDir` after an OTA update.
     */
    fun ensureBootstrapped(force: Boolean = false): Capabilities = synchronized(bootstrapLock) {
        val nativeDir = nativeLibDirFile()
        val nativePath = runCatching { nativeDir.canonicalPath }.getOrDefault(nativeDir.absolutePath)
        val stampFile = File(prefixDir, ".sol_termux_stamp_v$BOOTSTRAP_SCHEMA_VERSION")
        val currentStamp = "$BOOTSTRAP_SCHEMA_VERSION|$nativePath|${File(nativeDir, LIB_BASH).length()}"
        val needsFullSync = force ||
            (lastStampedNativeDir.isNotEmpty() && lastStampedNativeDir != currentStamp) ||
            !stampFile.isFile ||
            runCatching { stampFile.readText(Charsets.UTF_8).trim() }.getOrDefault("") != currentStamp ||
            !caCertFile.isFile || caCertFile.length() < 1024L

        ensureDirectoryTree()
        linkWorkspaceConvenienceDirs()

        if (needsFullSync) {
            exportAndroidCaBundle(caCertFile)
            syncNativeLibrarySymlinks(nativeDir)
            syncBinSymlinks(nativeDir)
            extractPythonStdlibIfNeeded()
            writeShellAndGitProfiles()
            writeSolPkgTool()
            runCatching { stampFile.writeText(currentStamp, Charsets.UTF_8) }
        }
        // This is a separate add-on: upgrading must not invalidate the existing
        // stdlib marker or reinstall over packages the user has added.
        if (BuildConfig.SOL_CODEX_MOBILE && (needsFullSync || lastStampedNativeDir.isEmpty())) {
            runCatching {
                OfflinePython.ensure(pythonLibDir) { context.assets.open("termux/python312_ensurepip.tar") }
            }.onFailure {
                android.util.Log.w("SolTermux", "Offline ensurepip unavailable: " + it.javaClass.simpleName)
            }
            if (!needsFullSync && missingBundledLinks(nativeDir)) syncBinSymlinks(nativeDir)
        }
        runCatching {
            (context.applicationContext as? ai.sol.next.SolNextApp)?.packManager?.syncInstalledBins(this)
        }
        lastStampedNativeDir = currentStamp

        inspectCapabilitiesLocked(nativeDir)
    }

    fun inspectCapabilities(): Capabilities = synchronized(bootstrapLock) {
        inspectCapabilitiesLocked(nativeLibDirFile())
    }

    private fun inspectCapabilitiesLocked(nativeDir: File): Capabilities {
        fun hasExe(libName: String): Boolean = File(nativeDir, libName).let { it.isFile && it.canExecute() }
        val hasExec = hasExe(LIB_EXEC)
        val hasLd = hasExe(LIB_LDMUSL)
        val pyStdlib = File(pythonLibDir, "encodings/__init__.py").isFile &&
            File(pythonLibDir, "os.py").isFile
        return Capabilities(
            bootstrapped = File(prefixDir, ".sol_termux_stamp_v$BOOTSTRAP_SCHEMA_VERSION").isFile,
            prefixPath = prefixDir.absolutePath,
            homePath = homeDir.absolutePath,
            workspacePath = workspaceRootProvider().apply { mkdirs() }.absolutePath,
            nativeLibDir = nativeDir.absolutePath,
            abiArch = detectLinuxArch(),
            hasBash = hasExe(LIB_BASH),
            hasBusybox = hasExe(LIB_BUSYBOX),
            hasPython3 = hasExec && hasLd && hasExe(LIB_PYTHON3) && pyStdlib,
            hasBunNode = hasExec && hasLd && hasExe(LIB_BUN),
            hasGit = hasExec && hasLd && hasExe(LIB_GIT),
            hasRipgrep = hasExe(LIB_RG),
            hasFd = hasExe(LIB_FD),
            hasJq = hasExec && hasLd && hasExe(LIB_JQ),
            hasCurl = hasExe(LIB_CURL),
            hasSqlite3 = hasExec && hasLd && hasExe(LIB_SQLITE3),
            hasCodex = hasExe(SolEmbeddedAgentRuntime.BINARY_NAME),
            hasExecDispatcher = hasExec,
            hasPty = ai.sol.next.kernel.SolNativeKernel.isNativeLoaded(),
            hasCaBundle = caCertFile.isFile && caCertFile.length() > 1024L,
            pythonStdlibReady = pyStdlib,
        )
    }

    /**
     * Builds the complete desktop-grade POSIX/Termux environment map shared by Codex CLI,
     * interactive PTY sessions, and non-interactive workbench shell executions.
     */
    fun buildProcessEnvironment(
        includeNetProxy: Boolean = true,
        overrideHome: File? = null,
        extra: Map<String, String> = emptyMap(),
    ): LinkedHashMap<String, String> {
        ensureBootstrapped()
        val nativeDir = nativeLibDirFile()
        val effectiveHome = (overrideHome ?: homeDir).apply { mkdirs() }
        val selfSourceDir = File(context.filesDir, SolSelfSourceSync.SOURCE_DIR_NAME)
        val workspaceDir = workspaceRootProvider().apply { mkdirs() }
        if (overrideHome != null) {
            // Always expose convenient phone-wide storage links in home so granting storage permission
            // takes effect immediately without requiring a process restart.
            for ((name, target) in mapOf("sdcard" to "/sdcard", "downloads" to "/sdcard/Download",
                    "documents" to "/sdcard/Documents", "dcim" to "/sdcard/DCIM", "tmp_local" to "/data/local/tmp")) {
                val link = File(effectiveHome, name)
                if (!link.exists()) runCatching { Os.symlink(target, link.absolutePath) }
            }
        }
        if (selfSourceDir.isDirectory) {
            for (parent in listOf(effectiveHome, workspaceDir)) {
                val link = File(parent, SolSelfSourceSync.SOURCE_DIR_NAME)
                if (!link.exists()) runCatching { Os.symlink(selfSourceDir.absolutePath, link.absolutePath) }
            }
        }
        val localBin = File(effectiveHome, ".local/bin").apply { mkdirs() }
        val bunGlobalBin = File(prefixDir, "bun/bin").apply { mkdirs() }
        val env = LinkedHashMap<String, String>()

        val pathEntries = listOf(
            binDir.absolutePath,
            localBin.absolutePath,
            bunGlobalBin.absolutePath,
            nativeDir.absolutePath,
            "/system/bin",
            "/system/xbin",
            "/vendor/bin",
        ).distinct()

        env["PREFIX"] = prefixDir.absolutePath
        env["SOL_TERMUX_PREFIX"] = prefixDir.absolutePath
        env["SOL_NATIVE_LIB_DIR"] = nativeDir.absolutePath
        env["SOL_WORKSPACE"] = workspaceDir.absolutePath
        env["SOL_SOURCE_DIR"] = selfSourceDir.absolutePath
        (context.applicationContext as? ai.sol.next.SolNextApp)?.let { app ->
            env["SOL_PACKS_ROOT"] = app.packManager.rootDir.absolutePath
        }
        context.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { env["SOL_INSTALLED_APK"] = it }
        env["HOME"] = effectiveHome.absolutePath
        env["SHELL"] = resolvePreferredShell().absolutePath
        env["PATH"] = pathEntries.joinToString(":")
        env["TMPDIR"] = tmpDir.absolutePath
        env["TMP"] = tmpDir.absolutePath
        env["TEMP"] = tmpDir.absolutePath
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["EDITOR"] = if (File(binDir, "vi").exists()) File(binDir, "vi").absolutePath else "vi"
        env["PAGER"] = "cat"

        // TLS root CA bundle exported from Android's trusted AndroidCAStore
        if (caCertFile.isFile && caCertFile.length() > 0L) {
            val ca = caCertFile.absolutePath
            env["SSL_CERT_FILE"] = ca
            env["CURL_CA_BUNDLE"] = ca
            env["REQUESTS_CA_BUNDLE"] = ca
            env["GIT_SSL_CAINFO"] = ca
            env["NODE_EXTRA_CA_CERTS"] = ca
        }

        // Python 3.12 + pip configuration
        env["PYTHONHOME"] = prefixDir.absolutePath
        env["PYTHONPATH"] = listOfNotNull(
            pythonLibDir.absolutePath,
            // site.py adds this itself except in an isolated virtual environment.
            pythonSitePackagesDir.absolutePath.takeUnless { BuildConfig.SOL_CODEX_MOBILE },
            pythonDynloadDir.absolutePath,
        ).joinToString(":")
        env["PYTHONUTF8"] = "1"
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PIP_CACHE_DIR"] = File(varCacheDir, "pip").apply { mkdirs() }.absolutePath
        env["PIP_DISABLE_PIP_VERSION_CHECK"] = "1"
        env["PIP_NO_WARN_SCRIPT_LOCATION"] = "1"
        env["PYTHONUSERBASE"] = File(effectiveHome, ".local").apply { mkdirs() }.absolutePath

        // Bun / Node / npm configuration
        env["BUN_INSTALL"] = File(prefixDir, "bun").apply { mkdirs() }.absolutePath
        env["BUN_INSTALL_CACHE_DIR"] = File(varCacheDir, "bun").apply { mkdirs() }.absolutePath
        env["NPM_CONFIG_CACHE"] = File(varCacheDir, "npm").apply { mkdirs() }.absolutePath
        env["NPM_CONFIG_PREFIX"] = File(prefixDir, "bun").absolutePath

        // Git paths
        env["GIT_EXEC_PATH"] = gitCoreDir.absolutePath
        env["GIT_TEMPLATE_DIR"] = gitTemplatesDir.absolutePath
        env["GIT_CONFIG_GLOBAL"] = File(homeDir, ".gitconfig").absolutePath
        env["GIT_TERMINAL_PROMPT"] = "0"

        // Android system variables needed by some system utilities
        env["ANDROID_ROOT"] = System.getenv("ANDROID_ROOT") ?: "/system"
        env["ANDROID_DATA"] = System.getenv("ANDROID_DATA") ?: "/data"

        if (includeNetProxy) {
            ensureProxyAddress()?.let { proxyUrl ->
                env["HTTP_PROXY"] = proxyUrl
                env["HTTPS_PROXY"] = proxyUrl
                env["ALL_PROXY"] = proxyUrl
                env["http_proxy"] = proxyUrl
                env["https_proxy"] = proxyUrl
                env["all_proxy"] = proxyUrl
            }
        }
        env["NO_PROXY"] = "127.0.0.1,localhost,::1"
        env["no_proxy"] = "127.0.0.1,localhost,::1"

        env.putAll(extra)
        return env
    }

    // Some Android kernels terminate packaged Bash during PATH lookup (exit 159).
    // Probe once with no user input or startup files, never retry a user's command.
    private val shellChoice by lazy {
        val bash = File(binDir, "bash").takeIf { it.exists() && isBashAvailable() }
            ?: File(nativeLibDirFile(), LIB_BASH).takeIf { it.isFile && it.canExecute() }
        if (bash != null && canResolveCommands(bash)) bash else File("/system/bin/sh")
    }

    private fun canResolveCommands(shell: File): Boolean = runCatching {
        val probe = ProcessBuilder(shell.absolutePath, "--noprofile", "--norc", "-c", "command -v sleep >/dev/null")
        probe.environment().apply {
            clear()
            put("PATH", binDir.absolutePath + ":/system/bin")
        }
        val process = probe.start()
        try {
            process.waitFor(600, java.util.concurrent.TimeUnit.MILLISECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }.getOrDefault(false)

    fun resolvePreferredShell(): File = shellChoice

    /**
     * Executes a full POSIX/GNU Bash command inside the embedded Termux workstation with live
     * output streaming, clean timeout enforcement, and secret redaction.
     */
    suspend fun execCommand(
        command: String,
        cwd: File = workspaceRootProvider().apply { mkdirs() },
        timeoutMs: Long = 60_000L,
        extraEnv: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {},
    ): ExecResult = withContext(Dispatchers.IO) {
        val cleanCmd = command.trim()
        if (cleanCmd.isEmpty()) {
            return@withContext ExecResult(false, 1, "", "命令不能为空", 0L, cleanCmd)
        }
        ensureBootstrapped()
        val t0 = System.nanoTime()
        val workDir = cwd.takeIf { it.isDirectory } ?: workspaceRootProvider().apply { mkdirs() }
        val shell = resolvePreferredShell()
        val isBash = shell.name.contains("bash", ignoreCase = true)
        val argv = if (isBash) {
            listOf(shell.absolutePath, "-lc", cleanCmd)
        } else {
            listOf(shell.absolutePath, "-c", cleanCmd)
        }

        val pb = ProcessBuilder(argv)
            .directory(workDir)
            .redirectErrorStream(false)
        val env = buildProcessEnvironment(includeNetProxy = true, extra = extraEnv)
        pb.environment().apply {
            clear()
            putAll(env)
        }

        val safeCommand = sanitizeOutput(cleanCmd)
        fun elapsed() = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        try {
            val result = CommandSupervisor.run(pb, timeoutMs.coerceIn(1_000L, 600_000L), ::sanitizeOutput, onLine)
            ExecResult(
                ok = result.code == 0,
                exitCode = result.code,
                stdout = result.stdout,
                stderr = result.stderr,
                elapsedMs = elapsed(),
                command = safeCommand,
                timedOut = result.timedOut,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            ExecResult(false, 125, "", sanitizeOutput(e.message ?: e.javaClass.simpleName), elapsed(), safeCommand)
        }
    }

    /**
     * Generates the live capability brief injected into Codex CLI developer instructions so Codex
     * treats the Android device as a complete desktop-class Linux workstation.
     */
    fun formatCodexCapabilityPrompt(): String {
        val caps = inspectCapabilities()
        return buildString {
            appendLine("## Built-in On-Device Full-Phone Linux / Termux Workstation (No Sandbox)")
            appendLine("- PREFIX: ${caps.prefixPath} | HOME: ${caps.homePath} | DEFAULT_WORKSPACE: ${caps.workspacePath}")
            appendLine("- Full-Phone Freedom: No workspace confinement and no sandbox — freely access default workspace, \$HOME, `/sdcard` (`\$HOME/sdcard`), `/storage/emulated/0`, Downloads, Documents, DCIM, `/data/local/tmp`, and device-wide `uid=2000` ADB/Shizuku shell via `sol_device_shell`.")
            val selfSourceDir = File(context.filesDir, SolSelfSourceSync.SOURCE_DIR_NAME)
            appendLine("- Self-Source & Self-Compilation: Your complete editable Codex Go source code (Kotlin, Compose, Rust, codex-mobile, Gradle) is synced on-device at `${selfSourceDir.absolutePath}` (`\$SOL_SOURCE_DIR`, also symlinked as `codex-go-source/` in workspace and `\$HOME`, with a snapshot mirror under `/sdcard/CodexGo/` when writable). Run `bash \"\$SOL_SOURCE_DIR/scripts/self-build-on-device.sh\" --status|--test-web|--rehydrate-assets|--bootstrap-sdk|--build-apk` to inspect, optimize, test, compile yourself, and install via `sol_device_shell` (`pm install -r`).")
            appendLine("- Architecture: linux-${caps.abiArch} | Available tools: ${caps.availableTools.joinToString(", ").ifBlank { "sh (system fallback)" }}")
            appendLine("- Active shell (`SHELL=${resolvePreferredShell().absolutePath}`): pipes, redirects, subshells, `awk`, `sed`, `grep`, `find`, `tar`, `gzip`, `unzip`, `diff`, `patch`, `base64`, `sha256sum`, `xxd`, `bc`, etc.")
            if (caps.hasPython3) {
                appendLine("- Real Python 3.12 (`python3` + `pip`) with OpenSSL, SQLite3, zlib/bz2/lzma, asyncio, ctypes, `http.server`, and writable `site-packages` (`pip install` for pure-Python packages works offline/online).")
            }
            if (caps.hasBunNode) {
                appendLine("- Bun with Node.js compatibility and TypeScript (`bun`, `node`, `npm`, `npx`, `bunx`) with native `.ts`/`.tsx` execution, built-in `bun:sqlite`, HTTP/WebSocket servers, bundler, and test runner.")
                appendLine("- Bundled node runs on Bun. Check process.versions.bun for compatibility. On failure inspect the first error and exit code, isolate the cause, and rerun after a relevant change. Preserve test assertions.")
            }
            if (caps.hasGit) {
                appendLine("- Real Git (`git init/status/diff/log/commit/branch/apply/clone/fetch`) with HTTPS CA trust & Android DNS proxy pre-configured.")
            }
            if (caps.hasCurl || caps.hasRipgrep || caps.hasFd || caps.hasJq || caps.hasSqlite3) {
                appendLine("- Developer CLI utilities ready on PATH: `rg`, `fd`, `jq`, `curl`, `sqlite3`, `pkg`, `sol-run`.")
            }
            runCatching {
                (context.applicationContext as? ai.sol.next.SolNextApp)?.packManager?.promptContextSummary()
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { summary ->
                appendLine("- Installed on-demand Codex Go extension packs: $summary.")
            }
            appendLine("- Android DNS + HTTPS/HTTP internet access and trusted root CA bundle (`SSL_CERT_FILE`) are pre-configured automatically via loopback proxy.")
            val sysAudit = runCatching { ai.sol.next.os.SolPermissionBootstrap.systemManagementAudit(context) }.getOrNull()
            if (sysAudit != null) {
                val allFiles = sysAudit.items.firstOrNull { it.id == "all_files" }?.granted == true
                val deviceAdmin = sysAudit.items.firstOrNull { it.id == "device_admin" }?.granted == true
                val writeSettings = sysAudit.items.firstOrNull { it.id == "write_settings" }?.granted == true
                val usageStats = sysAudit.items.firstOrNull { it.id == "usage_stats" }?.granted == true
                val dndPolicy = sysAudit.items.firstOrNull { it.id == "dnd_policy" }?.granted == true
                val grantedList = sysAudit.items.filter { it.granted }.map { it.id }
                appendLine("- Android System Management Permissions (${sysAudit.grantedCount}/${sysAudit.totalCount}): [${grantedList.joinToString(", ")}]")
                if (allFiles) {
                    appendLine("- Shared storage permission (`MANAGE_EXTERNAL_STORAGE`) is enabled. Android access rules apply to `/sdcard` (`\$HOME/sdcard`), Downloads (`\$HOME/downloads`), Documents (`\$HOME/documents`), and DCIM (`\$HOME/dcim`) — inspect, convert, compress, organize, or export user phone files directly!")
                }
                if (writeSettings || dndPolicy || deviceAdmin || usageStats) {
                    appendLine("- Low-level Android OS management active (via `sol_system_admin`): brightness/auto-rotate/screen-timeout=$writeSettings, DND=$dndPolicy, hardware-lock=$deviceAdmin, app-usage-telemetry=$usageStats.")
                }
            }
            appendLine("- Treat this phone like a full personal computer: proactively write & run real Python/JS/TS/Bash scripts, process CSV/Excel/JSON/PDF/SQLite/images/text, build & test complete apps, launch local HTTP servers (previewable via `sol_browser` or packaged via `sol_miniapp_save`), and verify every result before replying.")
        }.trim()
    }

    private fun sanitizeOutput(raw: String): String =
        SolPrivacyRedactor.redactStrict(redactProxySecrets(raw))

    private fun ensureDirectoryTree() {
        listOf(
            termuxRoot, prefixDir, homeDir, binDir, libDir, bionicLibDir, etcDir, tlsDir,
            tmpDir, varCacheDir, libexecDir, gitCoreDir, gitTemplatesDir,
            pythonLibDir, pythonDynloadDir, pythonSitePackagesDir,
            File(homeDir, ".local/bin"), File(homeDir, ".config"),
            File(varCacheDir, "pip"), File(varCacheDir, "npm"), File(varCacheDir, "bun"),
            File(prefixDir, "bun/bin"),
            File(workspaceRootProvider(), "projects"),
            File(workspaceRootProvider(), "artifacts"),
            File(workspaceRootProvider(), "tmp"),
        ).forEach { it.mkdirs() }
    }

    private fun linkWorkspaceConvenienceDirs() {
        val ws = workspaceRootProvider().apply { mkdirs() }
        safeSymlink(ws.absolutePath, File(homeDir, "workspace"))
        safeSymlink(File(ws, "projects").apply { mkdirs() }.absolutePath, File(homeDir, "projects"))
        safeSymlink(File(ws, "artifacts").apply { mkdirs() }.absolutePath, File(homeDir, "artifacts"))
        val storageDir = File(homeDir, "storage").apply { mkdirs() }
        safeSymlink("/sdcard", File(storageDir, "shared"))
        safeSymlink("/sdcard/Download", File(storageDir, "downloads"))
        safeSymlink("/sdcard/Documents", File(storageDir, "documents"))
        safeSymlink("/sdcard/DCIM", File(storageDir, "dcim"))
        safeSymlink("/sdcard", File(homeDir, "sdcard"))
        safeSymlink("/sdcard/Download", File(homeDir, "downloads"))
        safeSymlink("/sdcard/Documents", File(homeDir, "documents"))
        safeSymlink("/sdcard/DCIM", File(homeDir, "dcim"))
    }

    private fun exportAndroidCaBundle(dest: File) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null)
            val sb = StringBuilder(256 * 1024)
            val aliases = ks.aliases()
            val enc = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                sb.append("-----BEGIN CERTIFICATE-----\n")
                sb.append(enc.encodeToString(cert.encoded))
                sb.append("\n-----END CERTIFICATE-----\n")
            }
            if (sb.length > 1024) {
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                tmp.writeText(sb.toString(), Charsets.US_ASCII)
                tmp.renameTo(dest)
            }
        }
    }

    private fun syncNativeLibrarySymlinks(nativeDir: File) {
        val arch = detectLinuxArch()
        val ldTarget = File(nativeDir, LIB_LDMUSL)
        if (ldTarget.isFile) {
            safeSymlink(ldTarget.absolutePath, File(libDir, "ld-musl-$arch.so.1"))
            safeSymlink(ldTarget.absolutePath, File(libDir, "libc.musl-$arch.so.1"))
            safeSymlink(ldTarget.absolutePath, File(libDir, "libc.so"))
        }

        // Standard Alpine musl SONAME symlinks -> W^X-executable nativeLibraryDir .so files
        for ((soname, libName) in MUSL_SHARED_LIB_MAP) {
            val target = File(nativeDir, libName)
            if (target.isFile) {
                safeSymlink(target.absolutePath, File(libDir, soname))
            }
        }

        // Isolated Android Bionic shared libs for Termux BusyBox 1.38.0 (never mixed with musl $PREFIX/lib)
        for ((soname, libName) in BIONIC_SHARED_LIB_MAP) {
            val target = File(nativeDir, libName)
            if (target.isFile) {
                safeSymlink(target.absolutePath, File(bionicLibDir, soname))
            }
        }

        // Dynamic Python 3.12 C-extension modules (libsol_py_<mod>.so -> <mod>.cpython-312-<arch>-linux-musl.so)
        nativeDir.listFiles().orEmpty().forEach { f ->
            val name = f.name
            if (name.startsWith(PY_EXT_PREFIX) && name.endsWith(".so") && f.isFile) {
                val modName = name.removePrefix(PY_EXT_PREFIX).removeSuffix(".so")
                if (modName.isNotEmpty()) {
                    val cpythonName = "$modName.cpython-312-$arch-linux-musl.so"
                    safeSymlink(f.absolutePath, File(pythonDynloadDir, cpythonName))
                }
            }
        }
    }

    private fun syncBinSymlinks(nativeDir: File) {
        val execBin = File(nativeDir, LIB_EXEC)
        val busybox = File(nativeDir, LIB_BUSYBOX)
        if (busybox.isFile && execBin.isFile) {
            safeSymlink(execBin.absolutePath, File(binDir, "busybox"))
            for (applet in BUSYBOX_APPLETS) {
                safeSymlink(execBin.absolutePath, File(binDir, applet))
            }
        } else if (busybox.isFile) {
            safeSymlink(busybox.absolutePath, File(binDir, "busybox"))
            for (applet in BUSYBOX_APPLETS) {
                safeSymlink(busybox.absolutePath, File(binDir, applet))
            }
        }

        // Dedicated full static musl tools override any BusyBox applet of the same name.
        mapOf(
            "bash" to LIB_BASH,
            "rg" to LIB_RG,
            "fd" to LIB_FD,
            "curl" to LIB_CURL,
        ).forEach { (cmd, libName) ->
            val target = File(nativeDir, libName)
            if (target.isFile) {
                safeSymlink(target.absolutePath, File(binDir, cmd))
            }
        }

        // Symlinked through W^X-compliant native Rust dispatcher (`libsol_t_exec.so`).
        if (execBin.isFile) {
            val hasLd = File(nativeDir, LIB_LDMUSL).isFile
            if (hasLd && File(nativeDir, LIB_JQ).isFile) {
                safeSymlink(execBin.absolutePath, File(binDir, "jq"))
            }
            if (hasLd && File(nativeDir, LIB_PYTHON3).isFile) {
                listOf("python3", "python", "python3.12", "pip", "pip3", "pip3.12", "pkg").forEach {
                    safeSymlink(execBin.absolutePath, File(binDir, it))
                }
            }
            if (hasLd && File(nativeDir, LIB_BUN).isFile) {
                listOf("bun", "bunx", "node", "npm", "npx").forEach {
                    safeSymlink(execBin.absolutePath, File(binDir, it))
                }
            }
            if (hasLd && File(nativeDir, LIB_GIT).isFile) {
                safeSymlink(execBin.absolutePath, File(binDir, "git"))
                listOf("git-remote-http", "git-remote-https", "git-remote-ftp", "git-remote-ftps", "git-http-fetch").forEach {
                    safeSymlink(execBin.absolutePath, File(gitCoreDir, it))
                }
            }
            if (hasLd && File(nativeDir, LIB_SQLITE3).isFile) {
                safeSymlink(execBin.absolutePath, File(binDir, "sqlite3"))
            }
            if (File(nativeDir, SolEmbeddedAgentRuntime.BINARY_NAME).isFile) {
                safeSymlink(execBin.absolutePath, File(binDir, "codex"))
            }
            safeSymlink(execBin.absolutePath, File(binDir, "sol-run"))
        }
    }

    private fun extractPythonStdlibIfNeeded() {
        val marker = File(pythonLibDir, ".stdlib_ready_v$BOOTSTRAP_SCHEMA_VERSION")
        if (marker.isFile && File(pythonLibDir, "os.py").isFile &&
            File(pythonLibDir, "encodings/__init__.py").isFile) return
        val candidates = listOf(PYTHON_STDLIB_ASSET_TAR, PYTHON_STDLIB_ASSET_TGZ)
        for (assetPath in candidates) {
            val extracted = runCatching {
                context.assets.open(assetPath).use { raw ->
                    val bis = BufferedInputStream(raw, 32768)
                    bis.mark(4)
                    val b0 = bis.read()
                    val b1 = bis.read()
                    bis.reset()
                    val isGzip = (b0 == 0x1F && b1 == 0x8B)
                    if (isGzip) {
                        GZIPInputStream(bis, 32768).use { gz -> extractTarStream(gz, pythonLibDir) }
                    } else {
                        extractTarStream(bis, pythonLibDir)
                    }
                }
                File(pythonLibDir, "os.py").isFile
            }.getOrDefault(false)
            if (extracted) {
                runCatching { marker.writeText("ok", Charsets.UTF_8) }
                return
            }
        }
    }

    private fun missingBundledLinks(nativeDir: File): Boolean {
        val dispatcher = File(nativeDir, LIB_EXEC).absolutePath
        return listOf("bash", "curl", "rg", "fd", "codex", "bun", "node", "git", "python3", "pip", "jq", "sqlite3").any { tool ->
            val expected = when (tool) {
                "bash" -> File(nativeDir, LIB_BASH).absolutePath
                "curl" -> File(nativeDir, LIB_CURL).absolutePath
                "rg" -> File(nativeDir, LIB_RG).absolutePath
                "fd" -> File(nativeDir, LIB_FD).absolutePath
                else -> dispatcher
            }
            runCatching { Os.readlink(File(binDir, tool).absolutePath) }.getOrNull() != expected
        }
    }

    private fun writeShellAndGitProfiles() {
        val profileText = """
            export PREFIX="${prefixDir.absolutePath}"
            export SOL_TERMUX_PREFIX="${prefixDir.absolutePath}"
            export HOME="${homeDir.absolutePath}"
            export TMPDIR="${tmpDir.absolutePath}"
            export TERM="xterm-256color"
            export LANG="C.UTF-8"
            export LC_ALL="C.UTF-8"
            export PS1='\[\033[1;35m\]sol\[\033[0m\]@\[\033[1;36m\]android\[\033[0m\]:\[\033[1;33m\]\w\[\033[0m\]$ '
            alias ll='ls -la'
            alias la='ls -A'
            alias cls='clear'
            # W^X-safe runner for pip/npm/user #! scripts inside filesDir on Android 10-17
            command_not_found_handle() {
              local cmd="$1"; shift
              for dir in "${binDir.absolutePath}" "${homeDir.absolutePath}/.local/bin" "."; do
                if [ -f "${'$'}dir/${'$'}cmd" ] && head -c 2 "${'$'}dir/${'$'}cmd" 2>/dev/null | grep -q '^#!'; then
                  sol-run "${'$'}dir/${'$'}cmd" "${'$'}@"
                  return ${'$'}?
                fi
              done
              echo "bash: ${'$'}cmd: command not found" >&2
              return 127
            }
        """.trimIndent() + "\n"
        runCatching { File(etcDir, "profile").writeText(profileText, Charsets.UTF_8) }
        val bashrc = File(homeDir, ".bashrc")
        if (!bashrc.isFile) {
            runCatching {
                bashrc.writeText(
                    """
                    # Sol Next Built-in Termux Workstation
                    [ -f "${etcDir.absolutePath}/profile" ] && source "${etcDir.absolutePath}/profile"
                    """.trimIndent() + "\n",
                    Charsets.UTF_8,
                )
            }
        }
        val bashProfile = File(homeDir, ".bash_profile")
        if (!bashProfile.isFile) {
            runCatching {
                bashProfile.writeText("[ -f \"\$HOME/.bashrc\" ] && source \"\$HOME/.bashrc\"\n", Charsets.UTF_8)
            }
        }
        val gitConfig = File(homeDir, ".gitconfig")
        if (!gitConfig.isFile) {
            runCatching {
                gitConfig.writeText(
                    """
                    [user]
                        name = Sol Next
                        email = sol@local
                    [init]
                        defaultBranch = main
                    [safe]
                        directory = *
                    [http]
                        sslCAInfo = ${caCertFile.absolutePath}
                    """.trimIndent() + "\n",
                    Charsets.UTF_8,
                )
            }
        }
    }

    private fun writeSolPkgTool() {
        val pkgScript = File(libexecDir, "sol-pkg.py")
        val content = """
            import os, shutil, subprocess, sys

            PREFIX = os.environ.get("PREFIX", "${prefixDir.absolutePath}")
            HOME = os.environ.get("HOME", "${homeDir.absolutePath}")

            def doctor():
                tools = ["bash", "busybox", "python3", "pip", "bun", "node", "npm", "git", "rg", "fd", "jq", "curl", "sqlite3", "codex"]
                print(f"Sol Next Embedded Termux Workstation")
                print(f"PREFIX: {PREFIX}")
                print(f"HOME:   {HOME}")
                print(f"CWD:    {os.getcwd()}")
                print(f"PROXY:  {'configured' if os.environ.get('HTTPS_PROXY') else 'direct'}")
                print(f"CA:     {'ok' if os.path.isfile(os.environ.get('SSL_CERT_FILE', '')) else 'missing'}")
                print("--- Toolchain ---")
                for t in tools:
                    p = shutil.which(t)
                    mark = "OK" if p else "MISSING"
                    print(f"  [{mark:7s}] {t:10s} {p or ''}")

            def main():
                args = sys.argv[1:]
                if not args or args[0] in ("-h", "--help", "help"):
                    print("Sol Termux pkg manager:")
                    print("  pkg doctor              Check embedded Linux toolchain health")
                    print("  pkg list-installed      List Python & JS packages installed")
                    print("  pkg install <name...>   Install pure-Python packages via pip (or prefix js:<name> for bun)")
                    print("  pkg uninstall <name...> Remove installed Python/JS package")
                    return 0
                cmd = args[0]
                if cmd in ("doctor", "status", "env"):
                    doctor()
                    return 0
                if cmd in ("list-installed", "list"):
                    subprocess.call([sys.executable, "-m", "pip", "list"])
                    return 0
                if cmd in ("install", "i", "add"):
                    pkgs = [a for a in args[1:] if not a.startswith("-")]
                    if not pkgs:
                        print("Usage: pkg install <package...>")
                        return 1
                    js_pkgs = [p[3:] for p in pkgs if p.startswith("js:") or p.startswith("npm:")]
                    py_pkgs = [p for p in pkgs if not (p.startswith("js:") or p.startswith("npm:"))]
                    rc = 0
                    if py_pkgs:
                        rc = subprocess.call([sys.executable, "-m", "pip", "install", "--no-build-isolation", *py_pkgs])
                    if js_pkgs and rc == 0:
                        bun = shutil.which("bun")
                        if bun:
                            rc = subprocess.call([bun, "add", "-g", *js_pkgs])
                        else:
                            print("bun runtime not installed", file=sys.stderr)
                            rc = 1
                    return rc
                if cmd in ("uninstall", "remove", "rm"):
                    pkgs = [a for a in args[1:] if not a.startswith("-")]
                    if not pkgs:
                        return 1
                    return subprocess.call([sys.executable, "-m", "pip", "uninstall", "-y", *pkgs])
                print(f"Unknown pkg command: {cmd}", file=sys.stderr)
                return 2

            if __name__ == "__main__":
                sys.exit(main())
        """.trimIndent() + "\n"
        runCatching { pkgScript.writeText(content, Charsets.UTF_8) }
    }

    private fun safeSymlink(targetPath: String, linkFile: File) {
        runCatching {
            linkFile.parentFile?.mkdirs()
            val existing = runCatching { Os.readlink(linkFile.absolutePath) }.getOrNull()
            if (existing == targetPath) return
            // A pre-existing project file or directory may belong to the user. Only replace links.
            if (existing != null) Os.remove(linkFile.absolutePath)
            else if (linkFile.exists()) return
            Os.symlink(targetPath, linkFile.absolutePath)
        }
    }

    companion object {
        private const val BOOTSTRAP_SCHEMA_VERSION = 3
        private const val PYTHON_STDLIB_ASSET_TAR = "termux/python312_stdlib.tar"
        private const val PYTHON_STDLIB_ASSET_TGZ = "termux/python312_stdlib.tar.gz"

        const val LIB_EXEC = "libsol_t_exec.so"
        const val LIB_LDMUSL = "libsol_t_ldmusl.so"
        const val LIB_BUSYBOX = "libsol_t_busybox.so"
        const val LIB_BASH = "libsol_t_bash.so"
        const val LIB_RG = "libsol_t_rg.so"
        const val LIB_FD = "libsol_t_fd.so"
        const val LIB_JQ = "libsol_t_jq.so"
        const val LIB_CURL = "libsol_t_curl.so"
        const val LIB_PYTHON3 = "libsol_t_python3.so"
        const val LIB_BUN = "libsol_t_bun.so"
        const val LIB_GIT = "libsol_t_git.so"
        const val LIB_GIT_REMOTE_HTTP = "libsol_t_git_remote_http.so"
        const val LIB_GIT_HTTP_FETCH = "libsol_t_git_http_fetch.so"
        const val LIB_SQLITE3 = "libsol_t_sqlite3.so"
        const val PY_EXT_PREFIX = "libsol_py_"

        internal val MUSL_SHARED_LIB_MAP: Map<String, String> = linkedMapOf(
            "libstdc++.so.6" to "libsol_t_libstdcpp.so",
            "libgcc_s.so.1" to "libsol_t_libgcc.so",
            "libpcre2-8.so.0" to "libsol_t_libpcre2.so",
            "libz.so.1" to "libsol_t_libz.so",
            "libcurl.so.4" to "libsol_t_libcurl.so",
            "libssl.so.3" to "libsol_t_libssl.so",
            "libcrypto.so.3" to "libsol_t_libcrypto.so",
            "libbrotlidec.so.1" to "libsol_t_libbrotlidec.so",
            "libbrotlicommon.so.1" to "libsol_t_libbrotlicommon.so",
            "libcares.so.2" to "libsol_t_libcares.so",
            "libidn2.so.0" to "libsol_t_libidn2.so",
            "libpsl.so.5" to "libsol_t_libpsl.so",
            "libunistring.so.5" to "libsol_t_libunistring.so",
            "libnghttp2.so.14" to "libsol_t_libnghttp2.so",
            "libzstd.so.1" to "libsol_t_libzstd.so",
            "libsqlite3.so.0" to "libsol_t_libsqlite3.so",
            "libreadline.so.8" to "libsol_t_libreadline.so",
            "libncursesw.so.6" to "libsol_t_libncursesw.so",
            "libjq.so.1" to "libsol_t_libjq.so",
            "libonig.so.5" to "libsol_t_libonig.so",
        )

        internal val BIONIC_SHARED_LIB_MAP: Map<String, String> = linkedMapOf(
            "libbusybox.so.1.38.0" to "libsol_t_libbusybox.so",
            "libandroid-selinux.so" to "libsol_t_libandroid_selinux.so",
            "libpcre2-8.so" to "libsol_t_bionic_pcre2.so",
        )

        internal val BUSYBOX_APPLETS: List<String> = listOf(
            "sh", "ash", "awk", "sed", "grep", "egrep", "fgrep", "find", "xargs",
            "diff", "patch", "tar", "gzip", "gunzip", "zcat", "bzip2", "bunzip2", "xz", "unxz", "unzip",
            "sha256sum", "sha1sum", "sha512sum", "md5sum", "base64", "base32", "hexdump", "xxd", "od",
            "tr", "cut", "sort", "uniq", "wc", "head", "tail", "tee", "cat", "tac", "rev",
            "paste", "comm", "fold", "nl", "expand", "unexpand", "env", "printenv", "timeout",
            "realpath", "readlink", "dirname", "basename", "mktemp", "cp", "mv", "rm", "mkdir", "rmdir",
            "ln", "chmod", "touch", "stat", "du", "df", "ls", "pwd", "ps", "kill", "pkill", "pgrep",
            "sleep", "usleep", "date", "cal", "expr", "bc", "dc", "printf", "echo", "true", "false",
            "test", "[", "seq", "yes", "which", "whoami", "id", "uname", "hostname", "nproc", "free",
            "uptime", "vi", "less", "more", "clear", "reset", "stty", "tty", "nc", "wget", "httpd",
            "strings", "split", "cksum", "cmp", "dos2unix", "unix2dos", "chown", "dd", "sync",
            "install", "nohup", "nice", "time", "watch", "tree", "ping", "nslookup", "ifconfig", "ip",
        )

        /**
         * Minimal, zero-dependency POSIX/USTAR tar extractor with path-traversal confinement.
         */
        internal fun extractTarStream(input: InputStream, destRoot: File) {
            val canonicalDest = destRoot.apply { mkdirs() }.canonicalFile
            val header = ByteArray(512)
            val copyBuf = ByteArray(16384)
            var nextLongName: String? = null
            while (true) {
                val read = readFully(input, header, 512)
                if (read < 512) break
                if (header.all { it == 0.toByte() }) break
                val rawName = readTarString(header, 0, 100)
                val prefix = readTarString(header, 345, 155)
                val typeFlag = header[156].toInt().toChar()
                val size = parseTarOctal(header, 124, 12)
                val fullName = nextLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                nextLongName = null

                if (typeFlag == 'L') {
                    // GNU LongLink path entry
                    val nameBytes = ByteArray(size.toInt().coerceIn(0, 8192))
                    readFully(input, nameBytes, nameBytes.size)
                    skipPadding(input, size)
                    nextLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                if (typeFlag == 'x' || typeFlag == 'g') {
                    // PAX extended header — skip cleanly
                    skipBytesExact(input, size)
                    skipPadding(input, size)
                    continue
                }

                val cleanRel = fullName.trimStart('/').removePrefix("./")
                val target = if (cleanRel.isEmpty() || cleanRel.contains("..")) null else {
                    val f = File(canonicalDest, cleanRel).canonicalFile
                    if (f.path == canonicalDest.path || f.path.startsWith(canonicalDest.path + File.separator)) f else null
                }

                when (typeFlag) {
                    '5' -> {
                        target?.mkdirs()
                    }
                    '0', '\u0000' -> {
                        if (target != null) {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { fos ->
                                var rem = size
                                while (rem > 0L) {
                                    val n = input.read(copyBuf, 0, minOf(copyBuf.size.toLong(), rem).toInt())
                                    if (n <= 0) break
                                    fos.write(copyBuf, 0, n)
                                    rem -= n
                                }
                            }
                        } else {
                            skipBytesExact(input, size)
                        }
                        skipPadding(input, size)
                    }
                    else -> {
                        skipBytesExact(input, size)
                        skipPadding(input, size)
                    }
                }
            }
        }

        private fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
            var off = 0
            while (off < len) {
                val n = input.read(buf, off, len - off)
                if (n < 0) break
                off += n
            }
            return off
        }

        private fun skipBytesExact(input: InputStream, count: Long) {
            var rem = count
            val scratch = ByteArray(4096)
            while (rem > 0L) {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                if (n <= 0) break
                rem -= n
            }
        }

        private fun skipPadding(input: InputStream, size: Long) {
            val rem = (512L - (size % 512L)) % 512L
            if (rem > 0L) skipBytesExact(input, rem)
        }

        private fun readTarString(buf: ByteArray, off: Int, len: Int): String {
            var end = off
            val limit = off + len
            while (end < limit && buf[end] != 0.toByte()) end++
            return String(buf, off, end - off, Charsets.UTF_8)
        }

        private fun parseTarOctal(buf: ByteArray, off: Int, len: Int): Long {
            val s = readTarString(buf, off, len).trim()
            if (s.isEmpty()) return 0L
            return s.toLongOrNull(8) ?: 0L
        }
    }
}
