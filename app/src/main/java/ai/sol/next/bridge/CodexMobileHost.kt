// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray

/** One phone session. Neither the desktop nor a LAN gateway has access to its listener. */
internal object CodexMobileHost {
    internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 255) }
    class Endpoint(
        val port: Int, val nonce: String, model: String, val workspace: File,
        internal val routeFingerprint: ByteArray,
        val codexHome: File = File(workspace.parentFile ?: workspace, ".codex"),
        internal val selectionFingerprint: ByteArray = byteArrayOf(),
        internal val switch: MobileRouteSwitch? = null,
    ) {
        private val originalModel = model
        val model get() = switch?.applied?.model ?: originalModel
        val pendingEffort get() = switch?.pendingEffort
        val pendingSwitchId get() = switch?.pendingId
        val origin = "http://127.0.0.1:$port"
        val entry get() = "$origin/#session=$nonce"
    }

    enum class RouteChange { NONE, OPTIONAL, REQUIRED }

    internal fun Endpoint.routeChange(selection: ByteArray, full: ByteArray): RouteChange {
        if (switch?.blocked == true) return RouteChange.REQUIRED
        val applied = switch?.applied
        return when {
            !MessageDigest.isEqual(applied?.selection ?: selectionFingerprint, selection) -> RouteChange.REQUIRED
            !MessageDigest.isEqual(applied?.full ?: routeFingerprint, full) -> RouteChange.OPTIONAL
            else -> RouteChange.NONE
        }
    }

    private fun current(app: SolNextApp, endpoint: Endpoint): Boolean {
        val state = app.codexMobileService.state.value
        val account = app.auth.account.value ?: return false
        return state.endpoint === endpoint && !state.busy && state.owner == "${account.uid}@${account.loggedInAtMs}"
    }

    suspend fun tryHotSwitch(app: SolNextApp, endpoint: Endpoint): String? {
        val gate = endpoint.switch ?: return null
        if (!gate.awaitDrain { current(app, endpoint) }) return null
        return runCatching { if (current(app, endpoint)) gate.prepare() else null }.getOrNull()
    }

    suspend fun commitHotSwitch(app: SolNextApp, endpoint: Endpoint, slug: String, switchId: String): Boolean {
        val gate = endpoint.switch ?: return false
        if (!gate.awaitDrain { gate.pendingId == switchId && current(app, endpoint) }) return false
        return runCatching { current(app, endpoint) && gate.commit(slug, switchId) }.getOrDefault(false)
    }

    fun routeChange(app: SolNextApp, endpoint: Endpoint): RouteChange {
        val uid = app.auth.account.value?.uid?.takeIf { it.isNotBlank() } ?: return RouteChange.REQUIRED
        val selected = app.workbenchRuntime.resolveDesktopRoute() ?: return RouteChange.REQUIRED
        val signature = app.workbenchRuntime.desktopSignature(selected)
        val selection = SolEmbeddedAgentRuntime.webRouteFingerprint(
            uid, selected.routeSnapshot, "", selected.candidate.profileId,
            if (OfficialCodex.webMode(selected) != null) signature else "",
        )
        val full = SolEmbeddedAgentRuntime.webRouteFingerprint(
            uid, selected.routeSnapshot, selected.effort, selected.candidate.profileId, signature,
            activePromptPreset = runCatching { app.ccSwitchExtras.activePromptContent() }.getOrNull().orEmpty(),
        )
        if (uid != app.auth.account.value?.uid) return RouteChange.REQUIRED
        return endpoint.routeChange(selection, full)
    }

    internal fun preferredLoopbackPort(packageName: String, uid: String): Int {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$packageName:$uid".toByteArray(Charsets.UTF_8))
        val raw = ((digest[0].toInt() and 0xff) shl 8) or (digest[1].toInt() and 0xff)
        return 49152 + (raw % 10848) // Deterministic high port in 49152..59999 for WebView V8 CodeCache reuse
    }

    suspend fun run(app:SolNextApp, status:(String)->Unit, ready:(Endpoint)->Unit, taskActive:(Boolean)->Unit = {}): Unit = withContext(Dispatchers.IO) {
        val owner = app.auth.account.value?.takeIf { it.uid.isNotBlank() }?.let { it.uid to it.loggedInAtMs }
            ?: error("请先登录，再打开 codex go")
        fun ownsSession() = app.auth.account.value?.let { it.uid == owner.first && it.loggedInAtMs == owner.second } == true
        status("正在校验本机组件")
        val root = app.runtimeInstall.desktopRoot()
        currentCoroutineContext().ensureActive()
        check(ownsSession()) { "登录状态已更改，请重新打开 codex go" }
        status("正在启动 codex go 本机服务")
        app.workbenchRuntime.embeddedRuntime.openWebSession(File(root, "skills")).use { session ->
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHex()
            val preferredPort = preferredLoopbackPort(app.packageName, owner.first)
            val pb = ProcessBuilder(File(app.termuxEnv.binDir,"bun").absolutePath, File(root,"boot.cjs").absolutePath)
                .directory(session.cwd).redirectErrorStream(true)
            pb.environment().apply {
                clear()
                putAll(session.env)
                // The embedded runtime can fall back to UTC even when the WebView
                // uses local time. Set the device zone before Bun initializes ICU.
                put("TZ", java.util.TimeZone.getDefault().id)
                put("CODEX_CLI_PATH", File(app.termuxEnv.binDir,"codex").absolutePath)
                put("SOL_WEB_PARENT", android.os.Process.myPid().toString())
                put("SOL_WEB_ARGS", JSONArray(session.args).toString())
                put("SOL_WEB_SESSION", nonce)
                session.actions?.let { put("SOL_WEB_ACTION_GUARD", it.secret) }
                put("SOL_WEB_PORT", preferredPort.toString())
                put("BUN_CONFIG_NO_INSTALL", "1")
            }
            // StateFlow may coalesce logout and re-login of the same uid. A profile
            // update preserves the login time, whereas a new session replaces it.
            val ownerChanged = launch(start = CoroutineStart.UNDISPATCHED) {
                app.auth.account.first { it?.uid != owner.first || it.loggedInAtMs != owner.second }
                session.close()
            }
            try {
                serve(session, nonce, ::ownsSession, ready, taskActive, app.computerUseShare, pb::start)
            } finally {
                ownerChanged.cancel()
            }
        }
    }

    internal suspend fun serve(
        session: SolEmbeddedAgentRuntime.WebSession,
        nonce: String,
        ownsSession: () -> Boolean,
        ready: (Endpoint) -> Unit,
        taskActive: (Boolean) -> Unit = {},
        share: MobileComputerUseShare? = null,
        start: () -> Process,
    ): Unit = coroutineScope {
        val started = CompletableDeferred<Endpoint>()
        val ended = CompletableDeferred<Unit>()
        var stage = "启动进程"
        session.onClose {
            // Do not wait for EOF here. A stuck child can keep stdout open
            // indefinitely and would otherwise prevent the forced shutdown.
            started.completeExceptionally(IllegalStateException("本机登录会话已关闭"))
            ended.complete(Unit)
        }
        ensureActive()
        check(!ended.isCompleted && ownsSession()) { "登录状态已更改，请重新打开 codex go" }
        val process = start()
        // Private one-way control channel. Only UUIDs cross the pipe, never screen contents.
        val pipe = kotlinx.coroutines.channels.Channel<String>(16)
        share?.pushPipe?.set(pipe)
        val writer = if (share == null) null else launch(Dispatchers.IO) {
            try {
                val sink = process.outputStream
                for (line in pipe) {
                    if (ended.isCompleted || !ownsSession()) break
                    sink.write((line + "\n").toByteArray(Charsets.US_ASCII))
                    sink.flush()
                }
            } catch (_: IOException) {
                // Never restart the CLI or redirect notifications to another process.
            } finally {
                share.pushPipe.compareAndSet(pipe, null)
                pipe.close()
            }
        }
        val reader=launch(Dispatchers.IO) {
            var port=0
            var window=false
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for(line in lines) {
                        when {
                            line.startsWith("SOL_LISTEN ") -> {
                                port=line.substringAfter(" ").trim().toIntOrNull() ?: 0
                                stage="连接本机服务"
                            }
                            line.startsWith("SOL_ACTION ") && !ended.isCompleted && ownsSession() &&
                                share?.pushPipe?.get() === pipe -> session.actions?.receive(line)
                            line.startsWith("SOL_SCREEN_") && share?.pushPipe?.get() === pipe ->
                                share?.pushFeedback(line)
                            line == "SOL_TURN_ACTIVE" -> taskActive(true)
                            line == "SOL_TURN_IDLE" -> taskActive(false)
                            line=="SOL_WINDOW_READY" -> { window=true; stage="初始化界面" }
                            line=="SOL_API_LOGIN_ERROR" -> {
                                val failure = IllegalStateException("Codex 无法初始化 API 登录，请检查模型配置后重试")
                                started.completeExceptionally(failure)
                                ended.completeExceptionally(failure)
                                return@useLines
                            }
                            line=="SOL_BOOT_ERROR" -> started.completeExceptionally(IllegalStateException("codex go 界面启动失败"))
                            line=="SOL_APP_SERVER" -> stage="连接 codex go 本机服务"
                        }
                        if (port in 1..65535 && window) {
                            started.complete(Endpoint(port, nonce, session.model, session.cwd, session.routeFingerprint,
                                session.codexHome, session.selectionFingerprint, session.switch))
                        }
                    }
                }
            } catch (_:IOException) { /* closing the session releases its stdout pipe */ }
            finally {
                started.completeExceptionally(IllegalStateException("本机服务在「$stage」时退出"))
                ended.complete(Unit)
            }
        }
        try {
            val endpoint = withTimeoutOrNull(30_000) { started.await() }
                ?: error("「$stage」超时，请重新启动")
            ensureActive()
            if (ended.isCompleted) {
                ended.await()
                error("本机登录会话已关闭")
            }
            check(ownsSession()) { "本机登录会话已关闭" }
            ready(endpoint)
            ended.await()
            error("本机 codex go 已断开，请重新连接")
        } finally {
            share?.pushPipe?.compareAndSet(pipe, null)
            pipe.close()
            writer?.cancel()
            session.close()
            withContext(NonCancellable + Dispatchers.IO) {
                process.destroy()
                if (!process.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly()
                runCatching { process.inputStream.close() }
                reader.cancelAndJoin()
                taskActive(false)
            }
        }
    }
}
