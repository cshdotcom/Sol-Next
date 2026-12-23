// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.VirtualAudioGuard.*
import android.content.Context
import android.media.AudioManager
import android.os.Build
import ai.sol.next.os.SolOsAccessibilityService
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop

/** A single controller per real helper display, shared by the CLI, the wall and PiP. */
internal class VirtualScreenAudio(
    private val screen: SolVirtualDisplay,
    private val shell: ISolBgShell,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow(State.IDLE)
    private var gameWatch: Job? = null
    @Volatile private var context: Context? = null

    @Volatile private var launchingUntil = 0L
    fun refresh() { wake.trySend(Unit) }
    fun launching() {
        // Some helpers wait for several rendered frames before returning a launch result.
        // Probe during that window, but never mute a package from an unverified launch hint.
        launchingUntil = SystemClock.elapsedRealtime() + 650L
        refresh()
    }

    fun observe(scope: CoroutineScope, app: Context, onChanged: (State) -> Unit) {
        if (screen.measurementOnly) return
        context = app.applicationContext
        scope.launch { state.collect { onChanged(it) } }
        // Existing foreground events accelerate release. Polling remains the fallback without accessibility.
        scope.launch {
            SolOsAccessibilityService.foregroundPkg.drop(1).collect {
                if (state.value == State.QUIET) refresh()
            }
        }
        if (Build.VERSION.SDK_INT >= 31) scope.launch(Dispatchers.IO) {
            val manager = app.getSystemService(AudioManager::class.java) ?: return@launch
            val listener = AudioManager.OnModeChangedListener { refresh() }
            if (runCatching { manager.addOnModeChangedListener(app.mainExecutor, listener) }.isFailure) return@launch
            try { awaitCancellation() }
            finally { runCatching { manager.removeOnModeChangedListener(listener) } }
        }
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                update(app, Action.SYNC)
                // Conflated launch wakeups; no work on frame, input, accessibility or UI threads.
                val interval = when {
                    SystemClock.elapsedRealtime() < launchingUntil -> 85L
                    state.value == State.QUIET -> 650L
                    else -> 1_400L
                }
                withTimeoutOrNull(interval) { wake.receive() }
            }
        }
    }

    fun toggle(app: Context, scope: CoroutineScope, mute: Boolean): Pair<Boolean, String> {
        val pkg = runCatching { screen.topPackage() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return false to "当前虚拟屏没有可控制声音的应用"
        val result = update(app, if (mute) Action.MUTE else Action.PLAY, pkg)
        gameWatch?.cancel()
        if (result == State.QUIET && mute && isGame(app, pkg)) {
            val frame = screen.frameSequence.value
            gameWatch = scope.launch(Dispatchers.IO) {
                delay(2_500L)
                if (screen.frameSequence.value == frame && state.value == State.QUIET &&
                    screen.topPackage() == pkg) update(app, Action.PLAY, pkg)
            }
        }
        return when (result) {
            State.QUIET -> true to "已对虚拟屏应用启用静音"
            State.AUDIBLE -> true to "已解除虚拟屏应用静音"
            State.PROTECTED -> false to "暂不能单独控制此应用的声音，已优先保护手机播放和通话"
            State.SHARED -> false to "同一应用还在其他虚拟屏使用，声音无法按屏分开"
            else -> false to "未能确认声音设置，请检查虚拟屏助手并重试"
        }
    }

    fun closed() {
        gameWatch?.cancel()
        val app = context ?: return
        synchronized(journalLock) { runCatching { send(app, shell, "drain") } }
    }

    private fun isGame(app: Context, pkg: String) = pkg.isNotBlank() &&
        SolGameRuntimeClassifier.isDisplayRunningGame(app, screen.displayId, pkg,
            isContinuousRenderSurface = screen.isContinuousRenderSurface())

    private fun update(app: Context, action: Action, expected: String = ""): State = synchronized(journalLock) {
        val next = runCatching {
            if (screen.measurementOnly || !screen.aliveCached) return@runCatching State.IDLE
            recoverLocked(app, shell)
            val cached = screen.cachedTopPackage()
            val veto = cached.takeIf { isGame(app, cached) }.orEmpty()
            val request = "${screen.displayId}:$action:$expected:$veto:"
            val prepared = send(app, shell, request)
            val lease = prepared.lease
            if (prepared.state != State.READY || lease == null) return@runCatching prepared.state
            // Write-ahead recovery survives simultaneous loss of both the app and its paired helper.
            val store = app.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE)
            if (!store.edit().putBoolean(lease.record, true).commit()) {
                store.edit().remove(lease.record).apply()
                return@runCatching State.FAILED
            }
            val result = send(app, shell, request + lease.record)
            if (result.state == State.PROTECTED || result.state == State.SHARED || result.state == State.AUDIBLE) {
                store.edit().remove(lease.record).commit()
            }
            result.state
        }.getOrDefault(State.FAILED)
        state.value = next
        next
    }

    companion object {
        private const val JOURNAL = "virtual_audio_recovery_v2"
        private val journalLock = Any()
        private var connected: ISolBgShell? = null
        private var nextRetry = 0L

        /** On reconnect first settle any outstanding verified lease, never reset an entire package. */
        fun reconnect(app: Context, shell: ISolBgShell?) {
            if (shell == null) return
            synchronized(journalLock) { runCatching { recoverLocked(app, shell) } }
        }

        private fun recoverLocked(app: Context, shell: ISolBgShell) {
            val now = SystemClock.elapsedRealtime()
            if (connected === shell && now < nextRetry) return
            val store = app.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE)
            var retry = false
            for (record in store.all.keys) {
                if (!store.contains(record) || Lease.parse(record) == null) continue
                if (send(app, shell, "recover:$record").state != State.IDLE) retry = true
            }
            connected = shell
            nextRetry = if (retry) now + 10_000L else Long.MAX_VALUE
        }

        private fun send(app: Context, shell: ISolBgShell, command: String): Reply {
            val raw = shell.runShellCommand(VirtualAudioGuard.PREFIX + command).orEmpty()
            check(raw.startsWith("OK:audio2:"))
            val parts = raw.removePrefix("OK:audio2:").split('|', limit = 2)
            val result = parts[0]
            val cleared = parts[1].split(',').filter { Lease.parse(it) != null }
            if (cleared.isNotEmpty()) {
                val editor = app.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE).edit()
                cleared.forEach { editor.remove(it) }
                editor.commit()
            }
            return Reply(State.valueOf(result.substringBefore(':')), Lease.parse(result.substringAfter(':')))
        }
    }
}
