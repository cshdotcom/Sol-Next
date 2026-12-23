package ai.sol.next.swarm

import ai.sol.next.SolNextApp
import ai.sol.next.core.swarm.Assignment
import ai.sol.next.core.swarm.Limits
import ai.sol.next.core.swarm.Phase
import ai.sol.next.core.swarm.Role
import ai.sol.next.core.swarm.SwarmPlan
import ai.sol.next.core.swarm.SwarmRunner
import ai.sol.next.core.swarm.Work
import ai.sol.next.os.DeviceBudget
import ai.sol.next.personal.SolLocalCipher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** The controller lives outside composition. Reopening a sheet never dispatches work. */
internal class SwarmController private constructor(private val app: SolNextApp, private val owner: String) {
    companion object {
        private val controllers = ConcurrentHashMap<String, SwarmController>()
        private fun scope(app: SolNextApp) =
            app.auth.account.value?.uid.orEmpty() + "/" + app.conversations.activeThreadId.value
        fun bind(app: SolNextApp) = controllers.computeIfAbsent(scope(app)) { SwarmController(app, it) }
    }

    private val vault = SolLocalCipher("sol_swarm_work_v1")
    private val folder = File(app.noBackupFilesDir, "swarm")
    private val file = File(folder, MessageDigest.getInstance("SHA-256")
        .digest(owner.toByteArray()).joinToString("") { "%02x".format(it) } + ".bin")
    private val io = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun current() = scope(app) == owner
    private val engines = SwarmEngines(app, ::current)
    private var operation: Job? = null
    private val versions = File(folder, file.name + ".drafts")
    private val drafts = MutableStateFlow<List<String>>(emptyList())
    val history = drafts.asStateFlow()
    private val saved = MutableStateFlow<Work?>(null)
    val work = saved.asStateFlow()
    val busy = MutableStateFlow(false)
    val running = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    val notice = MutableStateFlow("")
    val ready = MutableStateFlow(false)
    val phoneTurn = engines.turn.asStateFlow()

    init { load() }

    fun load() = submit {
        val state = if (file.exists()) {
            io.decodeFromString<Work>(vault.decrypt(file.readBytes()).decodeToString())
        } else null
        saved.value = if (state != null && state.active > 0) state.interrupted() else state
        drafts.value = if (state != null && versions.exists())
            io.decodeFromString<List<String>>(vault.decrypt(versions.readBytes()).decodeToString())
        else emptyList()
        ready.value = true
    }

    private fun persist(state: Work) {
        val bytes = vault.encrypt(io.encodeToString(state).encodeToByteArray())
        SolLocalCipher.writeBytesAtomically(file, bytes)
        saved.value = state
    }

    @Synchronized
    private fun submit(execution: Boolean = false, body: suspend () -> Unit) {
        if (operation?.isCompleted == false || !current()) return
        notice.value = ""
        busy.value = true
        running.value = execution
        val job = app.appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                if (current()) body()
            } catch (cancel: CancellationException) {
                notice.value = "执行已中断，请核对未完成项。"
                throw cancel
            } catch (_: Exception) {
                // In particular, never mutate or replace an unreadable encrypted file.
                ready.value = false
                notice.value = "无法核对本机记录，请检查可用空间或解锁设备后重新读取。"
            }
        }
        operation = job
        job.invokeOnCompletion {
            synchronized(this@SwarmController) {
                if (operation === job) {
                    operation = null
                    paused.value = false
                    running.value = false
                    busy.value = false
                }
            }
        }
        job.start()
    }

    /** Compare object identity to prevent double-tap, stale approval and stale review. */
    private fun valid(expected: Work?) = ready.value && current() && saved.value === expected

    fun plan(expected: Work?, input: String, limits: Limits) = submit {
        if (!valid(expected)) return@submit
        val draft = try {
            expected?.revise(input, limits) ?: SwarmPlan.draft(input, limits)
        } catch (error: IllegalArgumentException) {
            notice.value = error.message ?: "检查任务和预算。"
            return@submit
        }
        if (expected != null && expected.input != draft.input) {
            val previous = (listOf(expected.input) + drafts.value).distinct().take(12)
            SolLocalCipher.writeBytesAtomically(versions, vault.encrypt(io.encodeToString(previous).encodeToByteArray()))
            drafts.value = previous
        }
        persist(draft)
    }

    fun clear(expected: Work) = submit {
        if (!valid(expected)) return@submit
        check(!versions.exists() || versions.delete())
        drafts.value = emptyList()
        check(!file.exists() || file.delete())
        saved.value = null
    }

    fun review(expected: Work, id: Int, accept: Boolean) = submit {
        if (valid(expected)) persist(expected.review(id, accept))
    }

    fun retry(expected: Work, id: Int) = submit {
        if (valid(expected)) persist(expected.retry(id))
    }

    fun start(expected: Work) = submit(execution = true) {
        if (!valid(expected) || !expected.canRun || expected.delivered) return@submit
        if (expected.reserved + expected.requiredCalls > expected.limits.requests) {
            notice.value = "模型步骤超出预算，请调整请求次数后重新预演。"
            return@submit
        }
        val approved = expected.copy(approved = true, stopped = false)
        val route = if (approved.requiredCalls > 0 && app.hasConfiguredModelApi())
            app.resolvePrimaryRouteSnapshot().copy(suppressCloudFallback = true) else null
        coroutineScope {
            val run = currentCoroutineContext().job
            val monitor = launch(start = CoroutineStart.UNDISPATCHED) {
                combine(app.auth.account, app.conversations.activeThreadId) { account, thread ->
                    account?.uid.orEmpty() + "/" + thread
                }.first { it != owner }
                run.cancel()
            }
            try {
                SwarmRunner(paused, ::current, { DeviceBudget.current().workers }, ::persist) { task, parents ->
                    when (task.role) {
                        Role.PHONE -> engines.phone(task, paused)
                        else -> engines.model(task, parents, approved.limits.outputTokens, route)
                    }
                }.run(approved)
            } finally {
                monitor.cancel()
            }
        }
    }

    @Synchronized fun pause(value: Boolean) {
        if (!running.value || !current()) return
        paused.value = value
        engines.pause(value)
    }

    @Synchronized fun stop() {
        if (!running.value || !current()) return
        notice.value = "正在停止，等待任务退出。"
        operation?.cancel()
    }

    fun archive(expected: Work) = submit {
        if (!valid(expected) || !expected.complete || expected.delivered || expected.archiving) return@submit
        val text = expected.copy(delivered = true).report()
        val bytes = text.toByteArray()
        if (bytes.size > 2_000_000) {
            notice.value = "报告超过 2 MB，请先精简任务。"
            return@submit
        }
        // Guard an ambiguous file write across process loss as well as double taps.
        persist(expected.copy(archiving = true))
        val name = try {
            val files = app.fileAssistant
            check(current())
            val entry = files.saveBytes("docs", "Sol-Team-v${expected.revision}", "md", bytes,
                "text/markdown", "Sol · 协作工作区", false)
            check(files.resultText(entry.id) == text && current())
            val revision = files.checkpointResult(entry.id, "Sol · 协作工作区", accept = true)
            check(files.resultHistory.verify(revision.id).accepted)
            entry.name
        } catch (_: Exception) {
            notice.value = "未能核对写入结果。请到成果中心核实，未自动重写。"
            return@submit
        }
        persist(expected.copy(delivered = true, archive = name))
    }
}
