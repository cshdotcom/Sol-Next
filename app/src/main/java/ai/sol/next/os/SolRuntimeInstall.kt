// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bridge.CommandSupervisor
import ai.sol.next.bridge.MobileDesktopBundle
import ai.sol.next.bridge.SolTermuxEnvironment
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Aurora prepares its packaged tools offline. Lite accepts only a pinned, same-signer Android split. */
class SolRuntimeInstall(private val app: SolNextApp) {
    companion object {
        val bundled = (BuildConfig.SOL_CODEX_MOBILE || BuildConfig.APPLICATION_ID == "ai.sol.next.aurora") && BuildConfig.SOL_RUNTIME_SHA.isEmpty()
        val enabled = bundled || BuildConfig.SOL_RUNTIME_SHA.isNotEmpty()
    }
    enum class Step { HIDDEN, CONNECT, WAIT, BUSY, READY, RETRY }
    data class Status(val step: Step, val text: String = "")
    val status = MutableStateFlow(Status(Step.HIDDEN))
    private val desktop by lazy {
        val asset = "codex-mobile/desktop.zip"
        val digest = app.assets.open("codex-mobile/desktop.sha256").bufferedReader().use { it.readText().trim() }
        val bytes = app.assets.openFd(asset).use { it.length }
        MobileDesktopBundle(File(app.noBackupFilesDir, "codex-mobile"), digest, bytes) { app.assets.open(asset) }
    }
    private val startup = BundledStartup(
        status, if (BuildConfig.SOL_CODEX_MOBILE) ::prepareDesktop else null, ::probeBundledTools,
    )

    private suspend fun prepareDesktop(): String? {
        return try {
            desktop.ensure { bytes ->
                status.value = Status(Step.BUSY, "正在准备本机工作台 · ${bytes / 1048576} MiB")
            }
            app.appScope.launch(Dispatchers.IO) { desktop.prunePreviousVersions() }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            e.message ?: "本机资源准备失败，请重试"
        } catch (_: Exception) {
            "本机资源准备失败，请检查存储空间后重试"
        }
    }

    internal suspend fun desktopRoot(): File {
        check(BuildConfig.SOL_CODEX_MOBILE && ensureBundledReady()) {
            status.value.text.ifBlank { "本机工作台未就绪，请重试" }
        }
        return desktop.ensure()
    }

    private val running = AtomicBoolean()
    private val started = AtomicBoolean()
    private val directory by lazy { File(app.cacheDir, "runtime-split").apply { mkdirs() } }
    private val artifact by lazy { SolRuntimeArtifact(directory, BuildConfig.SOL_RUNTIME_SHA) }
    private val client by lazy {
        OkHttpClient.Builder().followSslRedirects(false).readTimeout(40, TimeUnit.SECONDS).build()
    }
    private val network by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private val power by lazy { app.getSystemService(PowerManager::class.java) }
    private val github get() = BuildConfig.SOL_RUNTIME_URL.toHttpUrl().host == "github.com"
    @Volatile private var visible = false
    @Volatile private var pendingPermission = false
    @Volatile private var installed = false
    @Volatile private var listening = false
    private var thermalListening = false
    private var powerListening = false
    // Capability updates can fire repeatedly on a single connection. Once a
    // retry budget runs out, wait for a real reconnect or a new foreground entry.
    @Volatile private var exhaustedNetwork: Network? = null
    private fun resumeIfReady() {
        if (exhaustedNetwork?.let { it == network.activeNetwork } == true) return
        if (visible && !installed && status.value.step == Step.WAIT && !constrained()) prepare()
    }
    private val thermal = PowerManager.OnThermalStatusChangedListener { resumeIfReady() }
    private val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = resumeIfReady()
    }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) resumeIfReady()
        }
    }
    fun resume() {
        if (bundled) {
            if (started.compareAndSet(false, true)) app.appScope.launch {
                if (BuildConfig.SOL_CODEX_MOBILE) {
                    // An explicit open can win the race with the delayed warmup on any
                    // supported Android release. A late probe must not replay its failure.
                    withContext(Dispatchers.IO) { startup.warmUp(app::allowBundledWarmup) }
                } else {
                    ensureBundledReady()
                }
            }
            return
        }
        if (BuildConfig.SOL_RUNTIME_SHA.isEmpty() || installed) return
        if (!visible) exhaustedNetwork = null
        visible = true
        if (pendingPermission) {
            pendingPermission = false
            if (app.packageManager.canRequestPackageInstalls()) install()
            return
        }
        if (started.compareAndSet(false, true)) {
            app.appScope.launch(Dispatchers.IO) {
                val libs = File(app.applicationInfo.nativeLibraryDir)
                installed = listOf("libsol_agent_rt.so","libsol_t_bash.so","libsol_t_bun.so").all { File(libs, it).canExecute() }
                directory.listFiles()?.filter { installed || !it.name.startsWith(BuildConfig.SOL_RUNTIME_SHA) }
                    ?.forEach { it.delete() }
                if (installed) return@launch
                app.appScope.launch(Dispatchers.Main) { if (visible) listen() }
                if (github) {
                    app.githubHub.state.map { it.connected }.distinctUntilChanged().collect { connected ->
                        if (visible && (connected || status.value.step == Step.HIDDEN)) prepare()
                    }
                } else prepare()
            }
        } else {
            listen()
            if (status.value.step in setOf(Step.HIDDEN, Step.WAIT, Step.CONNECT)) prepare()
        }
    }

    private fun listen() {
        if (installed) return
        if (!listening) listening = runCatching { network.registerDefaultNetworkCallback(callback) }.isSuccess
        if (!thermalListening) thermalListening = runCatching { power.addThermalStatusListener(thermal) }.isSuccess
        if (!powerListening) powerListening = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(app, saver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
    }

    fun pause() {
        visible = false
        if (listening) runCatching { network.unregisterNetworkCallback(callback) }
        listening = false
        if (thermalListening) runCatching { power.removeThermalStatusListener(thermal) }
        thermalListening = false
        if (powerListening) runCatching { app.unregisterReceiver(saver) }
        powerListening = false
    }

    private fun ready(message: String = "${ai.sol.next.agentDisplayName} + Termux 已校验") {
        status.value = Status(Step.READY, message)
    }

    private fun work(task: suspend () -> Unit) {
        if (installed || !running.compareAndSet(false, true)) return
        app.appScope.launch(Dispatchers.IO) {
            try { task() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: SecurityException) { status.value = Status(Step.RETRY, "组件校验或权限检查失败") }
            catch (_: Exception) { status.value = Status(Step.RETRY, "组件未就绪，请检查网络、仓库权限或存储") }
            finally { running.set(false) }
        }
    }

    private fun constrained() = network.isActiveNetworkMetered || power.isPowerSaveMode ||
        power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE

    /** The first Web launch can join the warm-up. Never requests install permission on the full APK. */
    suspend fun ensureBundledReady(): Boolean = bundled && withContext(Dispatchers.IO) { startup.ensure() }

    private fun buildProbeFingerprint(terminal: SolTermuxEnvironment, dispatcher: File): String {
        val nativeDir = terminal.nativeLibDirFile()
        val pkgUpdateTime = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val codexLib = File(nativeDir, "libsol_agent_rt.so")
        val bunLib = File(nativeDir, SolTermuxEnvironment.LIB_BUN)
        return listOf(
            "v1",
            BuildConfig.VERSION_CODE.toString(),
            pkgUpdateTime.toString(),
            dispatcher.absolutePath,
            dispatcher.length().toString(),
            dispatcher.lastModified().toString(),
            codexLib.length().toString(),
            codexLib.lastModified().toString(),
            bunLib.length().toString(),
            bunLib.lastModified().toString(),
        ).joinToString("|")
    }

    private suspend fun probeBundledTools(repair: Boolean): String? {
        val terminal = app.termuxEnv
        val caps = terminal.ensureBootstrapped(force = repair)
        if (!caps.hasCodex || !caps.hasBunNode || !caps.hasBash || !caps.hasExecDispatcher)
            return "缺少 ${ai.sol.next.agentDisplayName} 运行组件，请安装完整版本"
        if (!caps.bootstrapped || !caps.hasCaBundle || !caps.hasPython3 || !caps.hasGit)
            return "工具目录未就绪，请检查可用存储空间"

        val dispatcher = File(terminal.nativeLibDirFile(), SolTermuxEnvironment.LIB_EXEC).canonicalFile
        for (tool in listOf("codex", "bun")) {
            val executable = File(terminal.binDir, tool)
            if (executable.canonicalFile != dispatcher) return "$tool 运行目录异常，请重试"
        }

        // Fast-path: skip spawning the 297 MiB codex + 100 MiB bun ELF binaries on every cold launch
        // when the installed APK, native libs, and dispatcher symlinks are byte-identical to the last verified probe.
        val probeStamp = File(app.noBackupFilesDir, "runtime-probe-verified.v1")
        val fingerprint = buildProbeFingerprint(terminal, dispatcher)
        if (!repair && probeStamp.isFile && runCatching { probeStamp.readText().trim() }.getOrNull() == fingerprint) {
            return null
        }

        // No model, account, startup scripts or network are needed for these probes.
        // Run both tool probes in parallel on first run / upgrade / repair.
        val scratch = File(app.cacheDir, "runtime-probe").apply { mkdirs() }
        val env = terminal.buildProcessEnvironment(
            includeNetProxy = false, overrideHome = scratch,
            extra = mapOf("CODEX_HOME" to File(scratch, ".codex").apply { mkdirs() }.absolutePath),
        )
        val failures = coroutineScope {
            listOf("codex", "bun").map { tool ->
                async(Dispatchers.IO) {
                    val executable = File(terminal.binDir, tool)
                    val builder = ProcessBuilder(executable.absolutePath, "--version").directory(scratch)
                    builder.environment().apply { clear(); putAll(env) }
                    val check = CommandSupervisor.run(builder, 8_000L, { it }, {})
                    if (check.timedOut || check.code != 0 || check.stdout.isBlank()) "$tool 启动失败，请重试" else null
                }
            }.awaitAll()
        }
        failures.firstOrNull { it != null }?.let { return it }
        runCatching { probeStamp.writeText(fingerprint) }
        return null
    }

    fun prepare(manual: Boolean = false, source: Uri? = null) {
        if (bundled) {
            app.appScope.launch { ensureBundledReady() }
        } else if (BuildConfig.SOL_RUNTIME_SHA.isNotEmpty()) {
            prepareSplit(manual, source)
        }
    }

    private fun prepareSplit(manual: Boolean, source: Uri?) = work {
        if (artifact.ready.exists()) {
            if (artifact.valid()) return@work ready()
            artifact.ready.delete()
        }
        val progress: (Long) -> Unit = { mb ->
            if (source == null && !manual && (!visible || constrained())) {
                status.value = Status(Step.WAIT, "等候免费网络或设备降温")
                throw Paused()
            }
            if (source == null && github && !app.githubHub.state.value.connected) throw IOException()
            status.value = Status(Step.BUSY, "${ai.sol.next.agentDisplayName} + Termux · $mb MiB")
        }
        if (source != null) {
            require(source.scheme == "content")
            status.value = Status(Step.BUSY, "正在导入组件")
            checkNotNull(app.contentResolver.openInputStream(source)).use { artifact.importFile(it, progress) }
        } else {
            if (github && !app.githubHub.state.value.connected) {
                status.value = Status(Step.CONNECT, "私有组件 · ${ai.sol.next.agentDisplayName} + Termux")
                return@work
            }
            if (!manual && (!visible || constrained())) {
                status.value = Status(Step.WAIT, "等候免费网络或设备降温")
                return@work
            }
            status.value = Status(Step.BUSY, "正在获取 ${ai.sol.next.agentDisplayName} + Termux")
            try {
                if (manual) {
                    artifact.fetch(client, request(), progress)
                } else {
                    fun allowed() = visible && !installed && !constrained() &&
                        (!github || app.githubHub.state.value.connected)
                    exhaustedNetwork = null
                    val complete = artifact.fetchOnOpen(client, ::request, ::allowed, progress) { wait ->
                        status.value = Status(Step.BUSY, "网络暂时中断，正在自动恢复")
                        kotlinx.coroutines.delay(wait)
                    }
                    if (!complete) {
                        if (allowed()) exhaustedNetwork = network.activeNetwork
                        status.value = if (github && !app.githubHub.state.value.connected) {
                            Status(Step.CONNECT, "请连接已授权的账号")
                        } else Status(Step.WAIT, "进度已保留，网络恢复或再次进入时自动继续")
                        return@work
                    }
                }
            } catch (_: Paused) { return@work }
        }
        ready()
    }

    private class Paused : IOException()

    private fun request(): Request {
        val url = BuildConfig.SOL_RUNTIME_URL.toHttpUrl()
        require(url.isHttps)
        if (!github) return Request.Builder().url(url).build()
        val parts = url.pathSegments
        require(parts.size == 6 && parts[2] == "releases" && parts[3] == "download")
        val token = app.githubHub.currentTokenForPrivateOta()
        require(token.isNotEmpty())
        val api = "https://api.github.com/repos/${parts[0]}/${parts[1]}/releases"
        fun authenticated(path: String) = Request.Builder().url("$api/$path").header("Authorization", "Bearer $token")
        val metadata = authenticated("tags/${parts[4]}").build()
        val id = client.newCall(metadata).execute().use {
            if (it.code in listOf(408, 429, 500, 502, 503, 504)) {
                throw SolRuntimeArtifact.Transient("HTTP ${it.code}", it.header("Retry-After"))
            }
            check(it.isSuccessful)
            val assets = JSONObject(checkNotNull(it.body).string()).getJSONArray("assets")
            (0 until assets.length()).map { i -> assets.getJSONObject(i) }
                .single { a -> a.getString("name") == parts.last() }.getLong("id")
        }
        return authenticated("assets/$id").header("Accept","application/octet-stream").build()
    }

    fun requestInstall(context: Context) {
        if (BuildConfig.SOL_RUNTIME_SHA.isEmpty()) return
        if (app.packageManager.canRequestPackageInstalls()) return install()
        pendingPermission = true
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
        }.onFailure { pendingPermission = false; ready("请在系统设置允许安装应用") }
    }

    private fun install() = work {
        status.value = Status(Step.BUSY, "正在提交给 Android 安装程序")
        if (!artifact.valid()) {
            artifact.ready.delete()
            throw SecurityException()
        }
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_INHERIT_EXISTING).apply {
            setAppPackageName(app.packageName)
            setSize(artifact.ready.length())
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("split_config.solruntime.apk", 0, artifact.ready.length()).use { out ->
                    artifact.ready.inputStream().use { it.copyTo(out, 128 * 1024) }
                    session.fsync(out)
                }
                val result = Intent(app, SolRuntimeReceiver::class.java).setAction("${app.packageName}.INSTALL_RUNTIME")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(app, id, result, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    fun result(intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                ready("等待 Android 确认安装")
                if (visible && confirm != null) runCatching {
                    app.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                installed = true
                pause()
                status.value = Status(Step.HIDDEN)
                app.appScope.launch(Dispatchers.IO) { artifact.ready.delete() }
            }
            else -> ready("组件未安装，可重试")
        }
    }
}

/** A failed unpack may leave a stamp behind. Repair only local assets and never replay a user task. */
internal class BundledStartup(
    private val status: MutableStateFlow<SolRuntimeInstall.Status>,
    private val prepareDesktop: (suspend () -> String?)? = null,
    private val probe: suspend (repair: Boolean) -> String?,
) {
    private val mutex = Mutex()
    @Volatile private var completed = 0
    private var ready = false

    /** The one automatic probe waits outside the mutex. Explicit opens never wait on exit
     * history, and a late callback cannot re-run an already failed manual attempt. */
    suspend fun warmUp(allowed: suspend () -> Boolean) {
        if (allowed()) ensure(observed = 0)
    }

    suspend fun ensure(): Boolean = ensure(observed = completed)

    private suspend fun ensure(observed: Int): Boolean {
        return mutex.withLock {
            if (!ready && observed == completed) {
                ready = prepare()
                completed++
            }
            ready
        }
    }

    private suspend fun prepare(): Boolean {
        try {
            status.value = SolRuntimeInstall.Status(SolRuntimeInstall.Step.BUSY,
                "正在准备本机 ${ai.sol.next.agentDisplayName}")
            // These APK assets live in separate directories. Overlap verification with
            // the tool probes, but drain the installer before publishing a final state.
            val failure = coroutineScope {
                val desktop = prepareDesktop?.let { install -> async { install() } }
                val tools = checkTools()
                if (tools != null) {
                    desktop?.cancel()
                    tools
                } else {
                    desktop?.await()
                }
            }
            status.value = if (failure == null) SolRuntimeInstall.Status(SolRuntimeInstall.Step.HIDDEN)
                else SolRuntimeInstall.Status(SolRuntimeInstall.Step.RETRY, failure)
            return failure == null
        } catch (e: CancellationException) {
            status.value = SolRuntimeInstall.Status(SolRuntimeInstall.Step.RETRY, "本机工具准备已中断")
            throw e
        }
    }

    // Only a tool failure warrants rebuilding the toolchain. A resource failure
    // leaves the verified tools available for the next explicit retry.
    private suspend fun checkTools(): String? {
        suspend fun check(repair: Boolean): String? {
            if (repair) status.value = SolRuntimeInstall.Status(SolRuntimeInstall.Step.BUSY, "正在修复本机工具")
            return try {
                probe(repair)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "本机工具初始化失败，请检查存储空间"
            }
        }
        return check(false)?.let { check(true) }
    }
}

class SolRuntimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "${context.packageName}.INSTALL_RUNTIME" && BuildConfig.SOL_RUNTIME_SHA.isNotEmpty())
            (context.applicationContext as SolNextApp).runtimeInstall.result(intent)
    }
}
