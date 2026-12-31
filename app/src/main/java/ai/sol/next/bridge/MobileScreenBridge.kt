// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.bg.MobileScreenOwner
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.mobileGuidanceRejection
import ai.sol.next.session.SolSessionHub.TurnOutcome
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun pinnedStartRejection(subscription: Boolean): String? =
    if (subscription) "使用 ChatGPT 订阅时，请在普通对话中发起虚拟屏任务，或先切换到 API 模型。" else null

/** CLI and the on-screen task composer use the same isolated display jobs and manual controls. */
internal class MobileScreenBridge(private val app: SolNextApp) {
    private val pool get() = app.vscreenPool
    private fun owner() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
    private data class Binding(val slotId: String, val key: String, val previousEpoch: Long, val job: Job, val steps: MobileScreenSteps)
    private val active = ConcurrentHashMap<String, Binding>()
    private val allocation = Mutex()
    private val journal by lazy { MobileRunJournal(app.noBackupFilesDir) }
    private val outcomes = MutableSharedFlow<TurnOutcome>(extraBufferCapacity = 32)
    private val runs by lazy {
        // Only subscribe while a caller is actually waiting. Wake all waiters on
        // state changes, then re-read each one's own bound worker, never the UI focus.
        val updates = combine(pool.snapshot, app.bgHelper.connected, app.auth.account,
            app.conversations.activeThreadId) { _, _, _, _ -> Unit }
            .conflate().shareIn(app.appScope, SharingStarted.WhileSubscribed(), replay = 1)
        MobileScreenRuns(app.appScope, outcomes, ::owner, ::progress, updates = updates,
            connected = { app.bgHelper.connected.value }, sessionChanges = app.auth.account,
            // The display may already belong to another worker or conversation.
            // Only the exact job captured at dispatch is ours to cancel.
            abandon = { turn -> active.remove(turn)?.job?.cancel() }, journal = journal)
    }

    private fun steps(account: String, id: String, thread: String?, timing: MobileScreenTiming = MobileScreenTiming()) = MobileScreenSteps(
        account, id, thread, beforeAction = { number ->
            check(owner() == account)
            journal.beforeAction(account, id, number)
            check(owner() == account)
        }, changed = { if (thread != null) runs.frameChanged() }, timing = timing,
    )

    private fun progress(turn: String): MobileScreenProgress? {
        // The completion callback unbinds just before emitting its receipt.
        val binding = active[turn] ?: return null
        val slot = pool.snapshot.value.slots.find { it.id == binding.slotId }
        // onBound is synchronous and precedes publication of the new job.
        if (slot != null && slot.controlEpoch <= binding.previousEpoch) return null
        if (slot == null || pool.controlKey(slot.id) != binding.key) {
            if (active[turn] !== binding) return null
            return MobileScreenProgress("等待原任务回执", MobileScreenBlock.RECEIPT)
        }
        if (!slot.taskActive) return null
        val connected = app.bgHelper.connected.value
        val blocker = slot.waitBlocker(connected)
        val step = if (blocker == null) slot.lastStep.take(150).takeIf { it.isNotBlank() } else null
        return MobileScreenProgress(describe(slot, connected), blocker, step, binding.steps.ready && binding.steps.thread != null)
    }

    private fun describe(slot: SlotView, connected: Boolean = app.bgHelper.connected.value): String = buildString {
        append("screen=").append(slot.id).append(" index=").append(slot.index).append(" status=").append(slot.status)
        append(" available=").append(slot.mobileBlocker() == null && connected)
        if (slot.displayId <= 0 || !connected) append(" disconnected")
        if (slot.isSecureProtected) append(" protected")
        if (slot.humanTakeover) append(" 等待人工交回")
        if (slot.waitingForConfirmation) append(" 等待用户确认或回复")
        if (connected && slot.taskActive && slot.status == "running" && slot.acceptsGuidance &&
            !slot.humanTakeover && !slot.isSecureProtected && !slot.waitingForConfirmation) append(" can_steer=true")
        if (slot.appPkg.isNotBlank()) append(" app=").append(slot.appPkg.take(96))
        if (!slot.isSecureProtected) append(' ').append(slot.lastStep.take(150).replace('\n', ' ').replace('\r', ' '))
    }

    // A task without a parent conversation uses an isolated CLI. It cannot
    // borrow a desktop login or silently charge a previously configured API.
    fun composerStartRejection(): String? {
        val uid = app.auth.account.value?.uid ?: return "请先登录"
        return pinnedStartRejection(app.settings.usesCodexSubscription(uid))
    }

    // Register composer and CLI actions with the same job listener, before a
    // fast worker can finish. Only synchronous pool acceptance clears a draft.
    suspend fun submitFromComposer(expected: SlotView, text: String, id: String,
        onBoundKey: ((String) -> Unit)? = null): Boolean {
        val account = owner() ?: return false
        if (composerStartRejection() != null || app.workbenchRuntime.resolveActiveChatCliRoute() == null) return false
        var accepted = false
        runs.dispatch(account, text, "ui-$id", 0, expected.id) { assign, reject ->
            if (owner() == account && app.bgHelper.connected.value && !expected.isSecureProtected) {
                accepted = claim(expected, text, assign, account, effort = null,
                    steps = steps(account, "ui-$id", null), onBoundKey = onBoundKey)
            }
            if (!accepted) reject("", "屏幕、连接或任务已变化，未执行。")
        }
        return accepted
    }

    private fun claim(
        selected: SlotView, goal: String, assign: (String) -> Unit, account: String, effort: String?,
        steps: MobileScreenSteps, automatic: Boolean = false, allowParallel: Boolean = false,
        plan: CliScreenPlan? = null, onBoundKey: ((String) -> Unit)? = null,
    ): Boolean {
        val turn = selected.id + "-" + UUID.randomUUID()
        return pool.dispatchCliTask(selected, goal, account = account, effort = effort,
            automatic = automatic, allowParallel = allowParallel, plan = CliScreenPlan.forDispatch(goal, plan), steps = steps, onBound = { key, job ->
            val binding = Binding(selected.id, key, selected.controlEpoch, job, steps)
            // onBound runs under the pool lock after job assignment, before the
            // worker starts and before the externally visible snapshot is updated.
            val initial = pool.snapshotStates().find { it.id == selected.id }
                ?.frameGeneration(app.bgHelper.currentShell(), app.bgHelper.connected.value)
            steps.bindGeneration(initial) {
                if (owner() != account || active[turn] !== binding || !job.isActive) null
                else {
                    val helper = app.bgHelper.currentShell()
                    val slot = pool.snapshotStates().find { it.id == binding.slotId }
                    if (slot == null || slot.controlEpoch <= binding.previousEpoch ||
                        pool.controlKey(slot.id) != key || active[turn] !== binding ||
                        !job.isActive || owner() != account || app.bgHelper.currentShell() !== helper) null
                    else slot.frameGeneration(helper, app.bgHelper.connected.value)
                }
            }
            active[turn] = binding
            onBoundKey?.invoke(key)
            assign(turn)
        }, onFinished = { state, summary ->
            // An expired admission or login has already released this binding.
            if (active.remove(turn) == null) return@dispatchCliTask
            val out = mobileScreenOutcome(turn, state, summary)
            if (!outcomes.tryEmit(out)) app.appScope.launch { outcomes.emit(out) }
        })
    }

    suspend fun execute(
        account: String, goal: String, requestId: String, waitMs: Long, screen: String,
        effort: String? = null, plan: CliScreenPlan? = null, thread: String? = null,
    ): Pair<Boolean, String> {
        if (thread.isNullOrBlank()) return false to "无法确认发起请求的 CLI 会话，未派发。"
        if (owner() != account) return false to "登录会话已切换"
        val conversation = MobileScreenOwner(account, thread)
        val initial = pool.snapshot.value.slots
        val target = mobileScreenId(initial, screen)
        // Pin an explicit creation to the number available at admission. A concurrent
        // UI action must not turn a new-screen request into a claim on its surface.
        val missing = target.isNotBlank() && initial.none { it.id == target }
        val explicitNextIndex = if (missing) pool.nextStandbyIndex() else null
        val key = requestId.ifEmpty { UUID.randomUUID().toString() }
        val receipt = runs.dispatch(account, goal, key, waitMs, target, awaitFirstFrame = waitMs > 0, thread = thread) { assign, reject ->
            // Reject only when no job was sent. Exceptions during claim are
            // uncertain and must reach the receipt listener to prevent replay.
            if (!app.bgHelper.connected.value) {
                reject("", "虚拟屏助手未连接，请在「权限与连接」中恢复连接。")
                return@dispatch
            }
            withContext(Dispatchers.IO) {
                val timing = MobileScreenTiming()
                timing.queued()
                try {
                    allocation.withLock {
                        timing.acquired()
                        if (owner() != account) {
                            reject("", "登录会话已切换")
                            return@withLock
                        }
                        val allSlots = if (missing) initial else pool.snapshot.value.slots
                        // Never map an explicit occupied number to another surface. For
                        // automatic dispatch, preserve the original display across turns.
                        val preferred = if (target.isBlank()) pool.preferredConversationSlot(conversation) else null
                        val requested = preferred ?: target
                        if (requested.isNotEmpty() && !missing && !pool.availableToConversation(requested, conversation)) {
                            reject("", "这块虚拟屏正在另一个对话中使用，未执行。")
                            return@withLock
                        }
                        val liveSlots = allSlots.filter { pool.availableToConversation(it.id, conversation) }
                        val foreignOnly = liveSlots.isEmpty() && allSlots.isNotEmpty()
                        // Calls from the CLI can arrive concurrently. Compute an automatic
                        // creation index while holding this mutex so accepted calls receive
                        // different slots and never race into the same new display.
                        val nextIndex = explicitNextIndex ?: if (target.isBlank()) pool.nextStandbyIndex() else null
                        val choice = if (foreignOnly && requested.isBlank()) {
                            nextIndex?.let { MobileScreenSelection.CreateNext(it) }
                                ?: MobileScreenSelection.Refused("当前虚拟屏都在使用中，未操作其他对话。")
                        } else selectMobileScreenForTask(
                            liveSlots, requested, app.bgHelper.connected.value, nextIndex, allowParallel = true,
                        ) { lost ->
                            if (pool.restoreSelected(lost) && owner() == account && app.bgHelper.connected.value)
                                pool.snapshotStates() else null
                        }
                        val selected = when (choice) {
                            MobileScreenSelection.CreateFirst -> pool.createStandbySlot(requireDisplay = true, onlyIfEmpty = true)
                            is MobileScreenSelection.CreateNext -> pool.createStandbySlot(
                                requireDisplay = true, expectedIndex = choice.index,
                            )
                            is MobileScreenSelection.Use -> choice.slot
                            is MobileScreenSelection.Refused -> {
                                reject("", choice.reason)
                                return@withLock
                            }
                        }
                        when {
                            owner() != account -> reject("", "登录会话已切换")
                            !app.bgHelper.connected.value -> reject("", "虚拟屏助手连接已断开，请先恢复连接。")
                            selected == null -> reject("", "独立屏创建失败，请检查虚拟屏助手与可用资源。")
                            requested.isNotBlank() && selected.id != requested -> reject("", "屏号已变化，未执行。请核对原任务。")
                            selected.mobileBlocker() != null -> reject("", "独立屏暂不可用，请先 inspect 核对状态。")
                            !claim(selected, goal, assign, account, effort,
                                steps = steps(account, key, thread, timing),
                                automatic = target.isBlank(), allowParallel = true, plan = plan) -> reject("", "屏幕或任务已变化，请先 inspect 核对状态。")
                        }
                    }
                } finally {
                    timing.allocated()
                }
            }
        }
        // A concurrent equivalent goal may have been coalesced into its original job.
        // The canonical ID comes only from the receipt header. The original thread still owns its frame.
        val original = receipt.second.substringBefore(' ').takeIf { it.startsWith("request_id=") }
            ?.removePrefix("request_id=") ?: key
        return withFrame(account, original, thread, receipt)
    }

    private fun binding(account: String, id: String, thread: String?): Binding? {
        if (thread.isNullOrBlank() || owner() != account) return null
        val turn = runs.currentTurn(account, id) ?: return null
        return active[turn]?.takeIf { it.job.isActive && it.steps.belongsTo(account, id, thread) }
    }

    private fun withFrame(account: String, id: String, thread: String?, receipt: Pair<Boolean, String>): Pair<Boolean, String> {
        if (!receipt.first) return receipt
        val owner = binding(account, id, thread) ?: return receipt
        val slot = pool.snapshot.value.slots.find { it.id == owner.slotId } ?: return receipt
        if (!slot.taskActive || slot.controlEpoch <= owner.previousEpoch ||
            slot.waitBlocker(app.bgHelper.connected.value) != null || pool.controlKey(slot.id) != owner.key) return receipt
        return owner.steps.forDelivery(thread)?.let { true to it } ?: receipt
    }

    suspend fun step(account: String, thread: String?, args: JsonObject): Pair<Boolean, String> {
        val id = (args["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val binding = binding(account, id, thread) ?: return false to "未找到本会话的活动任务。请查询原任务，勿重放。"
        val slot = pool.snapshot.value.slots.find { it.id == binding.slotId }
        if (slot == null || !slot.taskActive || slot.controlEpoch <= binding.previousEpoch ||
            pool.controlKey(slot.id) != binding.key)
            return false to MobileScreenBlock.RECEIPT.message
        slot.waitBlocker(app.bgHelper.connected.value)?.let { return false to it.message }
        val result = binding.steps.submit(args, thread)
        if (owner() != account) return false to "登录会话已切换"
        if (result.first && result.second == "request_id=$id state=closing verified=false")
            return runs.query(account, id, 3_000)
        return result
    }

    suspend fun control(
        account: String, op: String, id: String, text: String, waitMs: Long, screen: String,
        ids: List<String> = emptyList(), effort: String? = null, plan: CliScreenPlan? = null, thread: String? = null,
    ): Pair<Boolean, String> {
        if (account != owner()) return false to "登录会话已切换"
        if (op == "wait_any" || op == "wait_all") {
            if (id.isNotBlank() || screen.isNotBlank()) return false to "批量等待请仅指定 request_ids 和 timeout_sec。"
            return runs.group(account, ids, waitMs, all = op == "wait_all") { key, turn ->
                val current = binding(account, key, thread) ?: return@group null
                if (active[turn] !== current) return@group null
                val slot = pool.snapshot.value.slots.find { it.id == current.slotId } ?: return@group null
                if (!slot.taskActive || slot.controlEpoch <= current.previousEpoch ||
                    slot.waitBlocker(app.bgHelper.connected.value) != null ||
                    pool.controlKey(slot.id) != current.key) return@group null
                current.steps.batchFrame(thread)?.takeIf {
                    active[turn] === current && current.job.isActive && owner() == account
                }
            }
        }
        if (ids.isNotEmpty()) return false to "只有 wait_any 和 wait_all 接受 request_ids。"
        when (op) {
            "inspect", "wait", "handoff_result" -> {
                if (id.isNotEmpty()) return withFrame(account, id, thread,
                    runs.query(account, id, if (op == "wait") waitMs else 0L))
                if (screen.isNotBlank()) return false to "请按 request_id 查询，不要仅凭屏号匹配任务。"
                if (op != "inspect") return false to "请先 inspect 获取 request_id，再按编号读取结果。"
                val list = runs.list(account)
                val conversation = thread?.let { MobileScreenOwner(account, it) }
                val screens = pool.snapshot.value.slots.filter { pool.availableToConversation(it.id, conversation) }
                    .joinToString("\n") { describe(it) }
                val status = when {
                    !app.bgHelper.connected.value -> "虚拟屏助手未连接，请在「权限与连接」中恢复连接。"
                    screens.isEmpty() -> "当前没有独立屏，省略 screen 可创建第一块。"
                    else -> ""
                }
                if (account != owner()) return false to "登录会话已切换"
                val next = if (app.bgHelper.connected.value) pool.nextStandbyIndex()?.let {
                    "next_screen=$it 可在用户委托的独立任务需要新屏时省略 screen 自动创建，也可指定 screen=$it。"
                }.orEmpty() else ""
                return true to listOf(list, screens, status, next).filter(String::isNotBlank).joinToString("\n")
            }
            "dispatch_parallel" -> {
                return execute(account, text, id, 0, screen, effort = effort, plan = plan, thread = thread)
            }
            "steer", "pause_takeover", "resume_handback", "stop" -> {
                val target = binding(account, id, thread)
                    ?: return false to "请从发起任务的会话控制该任务，任务卡请在原卡片操作。"
                val slots = pool.snapshot.value.slots
                if (screen.isNotEmpty() && mobileScreenId(slots, screen) != target.slotId)
                    return false to "屏幕编号与原任务不符。"
                val slot = slots.find { it.id == target.slotId && it.taskActive && it.controlEpoch > target.previousEpoch }
                    ?: return false to "任务已变化。"
                val applied = when (op) {
                    "stop" -> pool.controlStop(slot.id, target.key, slot)
                    "steer" -> {
                        slot.mobileGuidanceRejection(text)?.let { return false to "$it。请等待原任务回执，不要重复派发。" }
                        pool.controlSteer(slot.id, target.key, text.trim(), slot)
                    }
                    "pause_takeover" -> !slot.humanTakeover && pool.controlTakeover(slot.id, target.key, true, slot)
                    else -> slot.humanTakeover && !slot.waitingForConfirmation && !slot.isSecureProtected &&
                        slot.waitBlocker(app.bgHelper.connected.value) == MobileScreenBlock.PAUSED &&
                        pool.controlTakeover(slot.id, target.key, false, slot)
                }
                if (!applied) return false to "本次控制未生效，请检查原任务进度。"
                val receipt = "request_id=$id control=$op accepted=true verified=false"
                if (op == "steer" || op == "resume_handback") {
                    fun stillMine(): Boolean {
                        val live = pool.snapshot.value.slots.find { it.id == target.slotId } ?: return false
                        return live.taskActive && live.displayId == slot.displayId &&
                            live.controlEpoch == slot.controlEpoch + (if (op == "steer") 0L else 1L) &&
                            live.waitBlocker(app.bgHelper.connected.value) == null &&
                            pool.controlKey(live.id) == target.key && binding(account, id, thread) === target
                    }
                    if (stillMine()) {
                        val view = target.steps.refreshAfterControl(account, id, thread)
                        if (view != null && stillMine()) return true to "$receipt\n$view"
                    }
                }
                return true to receipt
            }
            else -> return false to "不支持的任务操作"
        }
    }
}

internal data class MobileScreenProgress(
    val text: String,
    val blocker: MobileScreenBlock? = null,
    val step: String? = null,
    val awaitingStep: Boolean = false,
)

internal enum class MobileScreenBlock(val state: String, reason: String) {
    PAUSED("paused", "用户已接管或暂停。等待用户明确交回，勿自动恢复。"),
    CONFIRMATION("awaiting_confirmation", "请提醒用户在手机上确认或回复任务提示，勿代替用户操作。"),
    DISCONNECTED("disconnected", "虚拟屏连接已断开，请提醒用户检查「权限与连接」。"),
    PROTECTED("protected", "页面受保护，请用户自行处理，勿尝试绕过保护。"),
    RECEIPT("awaiting_receipt", "原屏幕或会话已变化，无法核实原任务进度。");

    val message = reason + "任务尚未核验。不要重复派发或轮询，处理后用原 request_id 查询。"
}

internal fun SlotView.waitBlocker(connected: Boolean): MobileScreenBlock? = when {
    !connected || displayId <= 0 || backendMode != "shell_vd" -> MobileScreenBlock.DISCONNECTED
    humanTakeover || status == "human_takeover" || status == "paused" -> MobileScreenBlock.PAUSED
    waitingForConfirmation -> MobileScreenBlock.CONFIRMATION
    isSecureProtected -> MobileScreenBlock.PROTECTED
    else -> null
}

internal fun SlotView.frameGeneration(helper: Any?, connected: Boolean): MobileScreenSteps.Generation? =
    if (helper == null || !taskActive || waitBlocker(connected) != null) null
    else MobileScreenSteps.Generation(displayId, previewEpoch, controlEpoch, helper)

internal fun mobileScreenOutcome(turn: String, state: String, summary: String): TurnOutcome {
    val verified = state == "done" && summary.isNotBlank()
    return TurnOutcome(turn, "", summary.take(4000), verified,
        error = when (state) {
            "cancelled" -> "任务已停止"
            "error" -> "虚拟屏执行失败"
            else -> null
        }, partial = state == "incomplete")
}
