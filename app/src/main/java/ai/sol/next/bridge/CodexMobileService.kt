// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgTaskService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex

internal data class CodexMobileServiceState(
    val owner: String? = null,
    val endpoint: CodexMobileHost.Endpoint? = null,
    val notice: String = "正在准备 codex go",
    val failure: String? = null,
    val busy: Boolean = false,
)

/** One app-owned host per login. UI collectors never own a CLI process or its foreground token. */
internal class CodexMobileService(
    private val scope: CoroutineScope,
    private val currentOwner: () -> String?,
    private val foreground: (String, Boolean) -> Unit,
    private val runHost: suspend ((String) -> Unit, (CodexMobileHost.Endpoint) -> Unit, (Boolean) -> Unit) -> Unit,
) {
    constructor(app: SolNextApp) : this(
        CoroutineScope(app.appScope.coroutineContext + Dispatchers.IO),
        { app.auth.account.value?.takeIf { it.uid.isNotBlank() }?.let { "${it.uid}@${it.loggedInAtMs}" } },
        { key, busy ->
            if (busy) SolBgTaskService.start(app, key, "Codex CLI 正在执行", "切换应用后继续处理当前任务")
            else SolBgTaskService.stop(app, key)
        },
        { status, ready, busy -> CodexMobileHost.run(app, status, ready, busy) },
    )

    private val mutableState = MutableStateFlow(CodexMobileServiceState())
    val state = mutableState.asStateFlow()
    private val execution = Mutex()
    private var worker: Job? = null
    private var expiry: Job? = null
    private var generation = 0L
    private var clients = 0

    @Synchronized fun attach(owner: String) {
        if (owner != currentOwner()) return
        if (owner != state.value.owner) clients = 0
        clients++
        expiry?.cancel()
        start(owner, false)
    }

    @Synchronized fun detach(owner: String) {
        if (owner != state.value.owner || clients == 0) return
        clients--
        scheduleExpiry()
    }

    // A short window also covers a turn/started arriving just after the last Activity closes.
    private fun scheduleExpiry() {
        expiry?.cancel()
        if (clients != 0 || state.value.busy || worker?.isActive != true) return
        val expected = generation
        expiry = scope.launch {
            delay(15_000)
            synchronized(this@CodexMobileService) {
                if (generation == expected && clients == 0 && !state.value.busy) retire(null)
            }
        }
    }

    @Synchronized fun reconnect(owner: String): Boolean {
        if (clients == 0 || owner != currentOwner() || state.value.owner != owner || state.value.busy) return false
        start(owner, true)
        return true
    }

    private fun start(owner: String, replace: Boolean) {
        if (!replace && state.value.owner == owner && worker?.isActive == true) return
        worker?.cancel()
        val id = ++generation
        val token = "codex-web-turn:$id"
        mutableState.value = CodexMobileServiceState(owner)
        worker = scope.launch(start = CoroutineStart.LAZY) {
            // Don't overlap the old server's teardown with a fresh process in the same home.
            execution.lock()
            var holding = false
            fun publish(update: (CodexMobileServiceState) -> CodexMobileServiceState) {
                synchronized(this@CodexMobileService) {
                    if (generation == id && owner == currentOwner()) mutableState.value = update(state.value)
                }
            }
            var failure: String? = null
            try {
                ensureActive()
                if (currentOwner() != owner) return@launch
                runHost(
                    { text -> publish { it.copy(notice = text) } },
                    { endpoint -> publish { it.copy(endpoint = endpoint) } },
                    { active ->
                        // Only the host's reader changes its token. Final cleanup follows reader shutdown.
                        val accepted = synchronized(this@CodexMobileService) {
                            if (generation != id || currentOwner() != owner || holding == active) false
                            else {
                                holding = active
                                mutableState.value = state.value.copy(busy = active)
                                scheduleExpiry()
                                true
                            }
                        }
                        if (accepted) foreground(token, active)
                    },
                )
                failure = "本机服务已断开，请重新连接"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = (e as? IllegalStateException)?.message?.take(100) ?: "本机服务启动失败，请检查存储和运行组件"
            } finally {
                synchronized(this@CodexMobileService) {
                    if (id == generation) {
                        ++generation
                        worker = null
                        mutableState.value = if (owner == currentOwner())
                            CodexMobileServiceState(owner, failure = failure ?: "本机服务已停止，请重新连接")
                        else CodexMobileServiceState()
                    }
                }
                try {
                    if (holding) foreground(token, false)
                } finally {
                    execution.unlock()
                }
            }
        }.also { it.start() }
    }

    @Synchronized fun stop() {
        if (state.value.busy) retire("本机任务已停止，请重新连接后继续")
    }

    private fun retire(message: String?) {
        ++generation
        worker?.cancel()
        mutableState.value = CodexMobileServiceState(state.value.owner, failure = message)
    }
}
