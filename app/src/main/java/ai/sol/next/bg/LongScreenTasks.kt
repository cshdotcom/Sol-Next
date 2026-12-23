// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.MobileScreenSelection
import ai.sol.next.bridge.selectMobileScreenForTask
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.graph.LongScreenPlan
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.personal.SolLocalCipher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** No prompts, credentials or page text in JobScheduler extras. Every due attempt is durably claimed first. */
internal class LongScreenTasks(private val app: SolNextApp) {
    class Consent(val owner: String, val description: String, val approve: CompletableDeferred<Boolean> = CompletableDeferred())
    @Serializable private data class Item(val plan: LongScreenPlan, val pkg: String)
    private val _consent = MutableStateFlow<Consent?>(null)
    val consent = _consent.asStateFlow()
    private val serial = Mutex()
    private val draining = Mutex()
    private val cipher by lazy { SolLocalCipher("sol_screen_plans_v1") }
    private val path get() = File(app.noBackupFilesDir, "screen-plans-v1.bin")
    private var records: List<Item>? = null
    private val active = mutableMapOf<String, Job>()
    private fun owner() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
    private fun format(at: Long) = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(at))

    private fun load(): List<Item> {
        records?.let { return it }
        val saved = if (path.exists()) Json.decodeFromString<List<Item>>(cipher.decrypt(path.readBytes()).decodeToString())
            else emptyList()
        // On a cold restart no in-memory owner exists. Never replay a claimed occurrence.
        val restored = saved.map { it.copy(plan = it.plan.interrupted()) }
        if (saved != restored) save(restored) else records = restored
        return restored
    }

    private fun save(rows: List<Item>) {
        val bytes = cipher.encrypt(Json.encodeToString(rows).encodeToByteArray())
        SolLocalCipher.writeBytesAtomically(path, bytes)
        records = rows
    }

    private fun wake(rows: List<Item>, now: Long, defer: Boolean = false): Boolean {
        val account = owner()
        val next = rows.asSequence().map { it.plan }.filter { it.owner == account && it.state in setOf("active", "running") }
            .minOfOrNull { maxOf(it.nextAt, it.lastAt) }
        return LongScreenJobService.schedule(app, if (defer) next?.coerceAtLeast(now + if (app.bgHelper.connected.value) 90_000L else 15L * 60_000L) else next)
    }

    /** A failed unlock/read leaves the encrypted bytes intact. Re-arm after the next login/app launch. */
    fun refresh() {
        app.appScope.launch(Dispatchers.IO) {
            if (!path.exists()) return@launch
            try { serial.withLock { wake(load(), System.currentTimeMillis()) } }
            catch (e: CancellationException) { throw e } catch (_: Exception) { /* inspect reports storage failure */ }
        }
    }

    private fun target(goal: String): String? {
        val appName = LongScreenPlan.readOnlyPlan(goal)?.steps?.first()?.target ?: return null
        val pkg = SolOsAccessibilityService.resolveInstalledPackage(app, appName, allowPartial = false)?.first ?: return null
        if (pkg.isBlank() || pkg.startsWith("ai.sol.next") || pkg == "com.android.systemui" ||
            SolSensitiveGuard.isFinancePackageOrName(pkg) || SolSensitiveGuard.isWechatPackageOrName(pkg) ||
            SolSensitiveGuard.evaluateAppEntry(appName, policy = app.settings.currentSensitivePolicy())?.requiresConfirmation == true) return null
        return pkg
    }

    private fun describe(plan: LongScreenPlan): String = buildString {
        append("request_id=${plan.id} state=${plan.state} verified_runs=${plan.runs} interval_minutes=${plan.intervalMinutes}")
        if (plan.state == "active") append(" next=${format(plan.nextAt)}")
        if (plan.until > 0L) append(" until=${format(plan.until)}")
        append("\n目标  ${plan.goal}")
        if (plan.runs > 0) append("\n上次已核验  ${format(plan.lastAt)}  ${plan.result.ifBlank { "已核验，内容未留存" }}")
        if (plan.failure.isNotBlank()) append("\n待核对  ${plan.failure}")
    }

    suspend fun control(
        account: String, thread: String, op: String, id: String, goal: String,
        minutes: Int?, start: Long?, until: Long?,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (thread.isBlank() || owner() != account) return@withContext false to "登录或会话已变化。"
        if (op != "schedules" && !Regex("[a-zA-Z0-9_-]{1,80}").matches(id))
            return@withContext false to "请提供独立的定期任务编号 request_id。"
        fun matches(item: Item) = item.plan.let { it.owner == account && it.thread == thread && it.id == id }
        try {
            val old = serial.withLock { load().singleOrNull(::matches) }
            if (op == "schedules") {
                val list = serial.withLock { load().map { it.plan }.filter {
                    it.owner == account && it.thread == thread && (id.isBlank() || id == it.id)
                }.joinToString("\n\n", transform = ::describe) }
                return@withContext if (owner() == account) true to list.ifEmpty { "本会话没有定期任务。" }
                    else false to "登录已变化。"
            }
            val now = System.currentTimeMillis()
            val proposal = when (op) {
                "schedule" -> {
                    val pkg = target(goal) ?: return@withContext false to
                        "定期任务仅支持明确应用内的只读检查，例如“打开日历，读取页面”。请核对已安装的应用。"
                    if (minutes == null || minutes < 15 || (start != null && start < now) ||
                        (until != null && until <= (start ?: now)))
                        return@withContext false to "间隔最少 15 分钟。显式起止时间须为未来的毫秒时间戳。"
                    if (old != null) return@withContext if (old.pkg == pkg && old.plan.goal == goal &&
                        old.plan.intervalMinutes == minutes && old.plan.until == (until ?: 0L) && owner() == account)
                        true to describe(old.plan) else false to "编号已使用，请先查看原计划。"
                    Item(LongScreenPlan(account, thread, id, goal, minutes, start ?: now, until ?: 0L), pkg)
                }
                "resume_schedule" -> {
                    if (old == null || old.plan.state !in setOf("paused","needs_review") || target(old.plan.goal) != old.pkg)
                        return@withContext false to "找不到可恢复的计划，或目标应用已变化。"
                    old.copy(plan = old.plan.resume(now))
                }
                "pause_schedule", "cancel_schedule" -> old ?: return@withContext false to "本会话未找到该计划。"
                else -> return@withContext false to "未知定期操作。"
            }
            if (op == "schedule" || op == "resume_schedule") {
                val p = proposal.plan
                if (p.state != "active") return@withContext false to "计划已到期。"
                val end = if (p.until == 0L) "直到你取消" else "截至 ${format(p.until)}"
                val ask = Consent(account, "${p.goal}\n${proposal.pkg}\n\n首次 ${format(p.nextAt)}，之后每 ${p.intervalMinutes} 分钟，$end。\n仅在虚拟屏读取。最近一次核验摘要会加密保存在本机。可在当前对话中暂停或取消。")
                if (!_consent.compareAndSet(null, ask)) return@withContext false to "已有计划待确认。"
                val approved = try { withTimeoutOrNull(90_000L) { ask.approve.await() } == true }
                    finally { _consent.compareAndSet(ask, null) }
                if (!approved) return@withContext false to "未获确认，计划不变。"
            }
            serial.withLock {
                val current = load()
                if (account != owner() || current.singleOrNull(::matches) != old)
                    return@withLock false to "账号或计划已变化，请重新检查。"
                val changed = when (op) {
                    "cancel_schedule" -> null
                    "pause_schedule" -> proposal.copy(plan = proposal.plan.pause())
                    else -> proposal
                }
                val rows = current.filterNot(::matches) + listOfNotNull(changed)
                if (old == null && rows.count { it.plan.owner == account } > 32)
                    return@withLock false to "定期任务已满，请先取消不再需要的计划。"
                save(rows)
                old?.plan?.attempt?.let { active.remove(it)?.cancel() }
                val scheduled = runCatching { wake(rows, System.currentTimeMillis()) }.getOrDefault(false)
                if (!scheduled && (op == "schedule" || op == "resume_schedule")) {
                    save(current)
                    wake(current, System.currentTimeMillis())
                    return@withLock false to "系统未接受定时唤醒，计划未启用。"
                }
                true to (changed?.plan?.let(::describe) ?: "已取消定期任务 $id。")
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false to "定期任务存储或系统调度暂不可用，请先检查原计划。" }
    }

    suspend fun runDue() = withContext(Dispatchers.IO) {
        if (!draining.tryLock()) return@withContext
        try {
            // One display at a time. If none is idle, leave the occurrence unclaimed.
            val due = serial.withLock {
                val now = System.currentTimeMillis()
                val before = load()
                val rows = before.map { item ->
                    val p = item.plan
                    if (p.state == "active" && p.until > 0 && now > p.until) item.copy(plan = p.copy(state = "expired")) else item
                }
                if (before != rows) save(rows)
                rows.filter { it.plan.owner == owner() && it.plan.state == "active" && it.plan.nextAt <= now }
                    .sortedBy { it.plan.nextAt }
            }
            for (item in due) {
                ensureActive()
                if (owner() != item.plan.owner || !app.bgHelper.connected.value) break
                val pool = app.vscreenPool
                val pick = selectMobileScreenForTask(pool.snapshot.value.slots, "", app.bgHelper.connected.value) { lost ->
                    if (pool.restoreSelected(lost) && owner() == item.plan.owner && app.bgHelper.connected.value)
                        pool.snapshotStates() else null
                }
                val chosen = when (pick) {
                    MobileScreenSelection.CreateFirst -> pool.createStandbySlot(requireDisplay = true, onlyIfEmpty = true)
                    is MobileScreenSelection.Use -> pick.slot
                    is MobileScreenSelection.CreateNext, is MobileScreenSelection.Refused -> null
                } ?: break
                val token = UUID.randomUUID().toString()
                val reply = CompletableDeferred<Pair<Boolean,String>>()
                val claimed = serial.withLock {
                    val rows = load()
                    if (owner() != item.plan.owner || item !in rows || !app.bgHelper.connected.value) return@withLock null
                    val ticket = item.plan.claim(System.currentTimeMillis(), token) ?: return@withLock null
                    val row = item.copy(plan = ticket)
                    save(rows - item + row)
                    row
                } ?: continue
                var outcome = false to "本轮已中断，请核对虚拟屏。"
                try {
                    val worker = serial.withLock {
                        if (claimed !in load() || owner() != claimed.plan.owner || target(claimed.plan.goal) != claimed.pkg)
                            return@withLock null
                        pool.dispatchScheduledRead(chosen, claimed.plan.goal, claimed.plan.owner, claimed.pkg) { ok, text ->
                            reply.complete(ok to text)
                        }?.also { active[token] = it }
                    }
                    outcome = if (worker == null) false to "应用或屏幕已变化，未执行。"
                        else withTimeoutOrNull(90_000L) { reply.await() } ?: (false to "本次只读检查超时，未重试。")
                } finally {
                    withContext(NonCancellable) {
                        serial.withLock {
                            active.remove(token)?.cancel()
                            val rows = load()
                            if (claimed in rows) {
                                val finished = claimed.plan.finish(token, System.currentTimeMillis(), outcome.first, outcome.second)
                                save(rows - claimed + claimed.copy(plan = finished))
                            }
                        }
                    }
                }
            }
        } finally {
            try { withContext(NonCancellable) { serial.withLock { wake(load(), System.currentTimeMillis(), defer = true) } } }
            finally { draining.unlock() }
        }
    }
}
