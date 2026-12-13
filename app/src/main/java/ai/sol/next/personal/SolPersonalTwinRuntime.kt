/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallDirection
import ai.sol.next.core.personal.PersonalFact
import ai.sol.next.core.personal.SolPersonalTwinAgent
import ai.sol.next.core.personal.SolPersonalTwinPort
import ai.sol.next.core.personal.TwinMessage
import ai.sol.next.core.personal.TwinState
import ai.sol.next.core.personal.TwinTaskStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Android Runtime for the Sol Next Personal Assistant (`个人助理`).
 *
 * Owns [SolPersonalTwinAgent] (`deepseek-flash`), syncs saved facts into the Android KeyStore
 * AES-GCM encrypted [SolPersonalFactsStore], injects live [SolPersonalPerception] context on
 * every turn, runs [SolPersonalProactiveEngine] to proactively send messages & Android system
 * notifications, and bridges `delegate_background_task` directly to [ai.sol.next.session.SolSessionHub].
 */
class SolPersonalTwinRuntime(private val app: SolNextApp) {
    val encryptedFactsStore: SolPersonalFactsStore = SolPersonalFactsStore(app)

    val proactive: SolPersonalProactiveEngine = SolPersonalProactiveEngine(
        app = app,
        postMessage = { text, kind, taskId ->
            agent.postProactiveMessage(
                text = text,
                kind = kind,
                taskId = taskId,
                incrementUnread = true,
            )
        },
    )

    private val port = object : SolPersonalTwinPort {
        override fun perceptionContext(scope: String): String {
            val snap = app.personalPerception.livePerception.value
            return if (snap.updatedAtMs == 0L) {
                app.personalPerception.refreshLivePerception(factStrings()).toPromptContext(scope)
            } else {
                snap.toPromptContext(scope)
            }
        }

        override suspend fun perceiveNow(scope: String): String = withContext(Dispatchers.Default) {
            app.personalPerception.refreshLivePerception(factStrings()).toPromptContext(scope)
        }

        override suspend fun recallTimeline(hours: Int): String = withContext(Dispatchers.IO) {
            app.personalPerception.summarizeTimeline(hours)
        }

        override suspend fun delegateBackgroundTask(taskId: String, title: String, goal: String): String {
            val assignedTurnId = AtomicReference<String?>(null)
            val watcherReady = CompletableDeferred<Unit>()
            val callbackResult = CompletableDeferred<Pair<String, String?>>()
            val immediateCallback = AtomicReference<Pair<String, String?>?>(null)
            val resolvedResult = CompletableDeferred<Pair<TwinTaskStatus, String>>()
            val wasBusy = app.session.liveTurn.value?.active == true

            // Subscribe to non-conflated `turnOutcomes` BEFORE calling `submitIntent` so fast emissions
            // cannot be missed, and bridge `conversationalCallback` so full-queue rejections or manual
            // stops finish cleanly without leaking coroutines.
            app.appScope.launch(Dispatchers.Default) {
                val outcomeJob = launch(Dispatchers.Default) {
                    val out = app.session.turnOutcomes
                        .onSubscription { watcherReady.complete(Unit) }
                        .firstOrNull { candidate ->
                            val tid = assignedTurnId.get()
                            tid != null && candidate.turnId == tid
                        }
                    if (out != null) {
                        val hasError = !out.error.isNullOrBlank()
                        val status = if(out.partial) TwinTaskStatus.PARTIAL else if (!hasError && out.verified) {
                            TwinTaskStatus.COMPLETED
                        } else {
                            TwinTaskStatus.FAILED
                        }
                        val summary = when {
                            out.partial -> out.reply.trim().take(240)
                            hasError -> out.error!!.trim()
                            !out.verified -> {
                                val detail = out.reply.trim().take(200)
                                if (detail.isNotBlank()) "未验证完成（需关注）：$detail"
                                else "任务未通过完成核验，请查看详情或重试"
                            }
                            else -> out.reply.take(240).ifBlank { "已完成" }
                        }
                        resolvedResult.complete(status to summary)
                    }
                }
                val callbackJob = launch(Dispatchers.Default) {
                    val (reply, err) = callbackResult.await()
                    val tid = assignedTurnId.get()
                    if (tid != null) {
                        // Give turnOutcomes a short window; also inspect current liveTurn snapshot if already finished.
                        delay(500L)
                        if (!resolvedResult.isCompleted) {
                            val snap = app.session.liveTurn.value
                            if (snap != null && snap.id == tid && !snap.active) {
                                resolvedResult.complete(resolveLiveTurnOutcome(snap, reply, err))
                            }
                        }
                    }
                    if (!resolvedResult.isCompleted) {
                        // Never report COMPLETED on unassigned/partial V030 paths or queue-full rejections:
                        // only verified `turnOutcomes` or verified `resolveLiveTurnOutcome` can complete a task.
                        val summary = when {
                            !err.isNullOrBlank() -> err.trim()
                            tid == null -> {
                                val detail = reply.trim().take(200)
                                if (detail.isNotBlank()) "任务未被执行中枢受理或未分配回合：$detail"
                                else "任务队列已满或未分配执行回合，请稍后重试"
                            }
                            else -> {
                                val detail = reply.trim().take(200)
                                if (detail.isNotBlank()) "未验证完成（需关注）：$detail"
                                else "任务未通过完成核验，请查看详情或重试"
                            }
                        }
                        resolvedResult.complete(TwinTaskStatus.FAILED to summary)
                    }
                }
                try {
                    val (status, summary) = withTimeoutOrNull(15L * 60_000L) {
                        resolvedResult.await()
                    } ?: run {
                        // Fallback inspect liveTurn once before declaring timeout
                        val tid = assignedTurnId.get()
                        val snap = app.session.liveTurn.value
                        if (tid != null && snap != null && snap.id == tid && !snap.active) {
                            resolveLiveTurnOutcome(snap)
                        } else {
                            TwinTaskStatus.FAILED to "后台任务等待超时（超过 15 分钟未收到完成回调）"
                        }
                    }
                    agent.updateTaskStatus(taskId, status, summary)
                    // Proactively message & notify the user when the delegated task finishes!
                    proactive.onDelegatedTaskFinished(taskId, title, status, summary)
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    outcomeJob.cancel()
                    callbackJob.cancel()
                }
            }

            // Guarantee the SharedFlow subscriber is active before submitting intent.
            withTimeoutOrNull(1_500L) { watcherReady.await() }

            try {
                app.session.submitIntent(
                    text = goal,
                    laneAlias = "deepseek-flash",
                    speakReply = false,
                    cancelRunning = false,
                    onTurnAssigned = { tid ->
                        assignedTurnId.set(tid)
                        // Guard against an already-finished liveTurn snapshot in ultra-fast paths
                        val snap = app.session.liveTurn.value
                        if (snap != null && snap.id == tid && !snap.active) {
                            resolvedResult.complete(resolveLiveTurnOutcome(snap))
                        }
                    },
                    conversationalCallback = { reply, err ->
                        immediateCallback.compareAndSet(null, reply to err)
                        callbackResult.complete(reply to err)
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                val errMsg = err.message?.take(120) ?: "提交后台任务失败"
                immediateCallback.compareAndSet(null, "" to errMsg)
                callbackResult.complete("" to errMsg)
                return "派发后台代办「$title」失败：$errMsg"
            }

            // Detect immediate full-queue rejection or unassigned early return so caller gets an honest error right away.
            val immediate = immediateCallback.get()
            if (assignedTurnId.get() == null && immediate != null) {
                val (reply, err) = immediate
                val reason = err?.trim()?.takeIf { it.isNotEmpty() }
                    ?: reply.trim().take(200).takeIf { it.isNotEmpty() }
                    ?: "任务队列已满或未分配执行回合"
                return "无法派发后台代办「$title」：$reason"
            }

            val bgMode = when {
                wasBusy -> "当前已有任务正在执行，已将代办加入顺序队列（绝不打断当前任务），完成后我将主动通知你"
                app.bgHelper.connected.value && app.settings.backgroundVirtualDisplay.value ->
                    "后台虚拟手机已接管执行，完成后我将主动发消息并通知你"
                else -> "已派发给手机执行中枢，完成后我将主动发消息并通知你"
            }
            return "$bgMode：$title"
        }

        override suspend fun pushNotification(title: String, body: String, urgent: Boolean): String {
            val result = proactive.pushSystemNotificationDetailed(title = title, body = body, urgent = urgent)
            return if (result.posted) {
                "已向手机通知栏推送通知：「$title」"
            } else {
                val reason = result.failureReason ?: "系统通知未送达"
                "已记录提醒，但未弹出系统通知（原因：$reason）"
            }
        }

        override fun onFactSaved(fact: PersonalFact) {
            encryptedFactsStore.addFact(
                fact = fact.fact,
                category = SolPersonalFactsStore.normalizeCategory(fact.category),
                explicitId = fact.id,
            )
        }

        override fun onFactDeleted(factId: String) {
            encryptedFactsStore.deleteFact(factId)
        }
    }

    private val twinStateCipher = SolLocalCipher("sol-next-personal-twin-aes")
    private val twinFileLock = Any()
    private val personalDir: File = File(app.filesDir, "personal")
    private val encryptedTwinFile: File = File(personalDir, "twin_state_v1.enc")
    private val legacyPlaintextTwinFile: File = File(personalDir, "twin_state_v1.json")

    @Volatile
    var twinStoreLoadFailed: Boolean = false
        private set

    private val _keyStoreLocked = kotlinx.coroutines.flow.MutableStateFlow(false)
    val keyStoreLocked: StateFlow<Boolean> = _keyStoreLocked

    private fun writeEncryptedTwinState(file: File, plainJson: String) = synchronized(twinFileLock) {
        if (twinStoreLoadFailed) {
            throw IllegalStateException("Personal twin encrypted vault is locked due to transient KeyStore error; refusing destructive overwrite")
        }
        val enc = twinStateCipher.encrypt(plainJson.toByteArray(Charsets.UTF_8))
        SolLocalCipher.writeBytesAtomically(file, enc)
        if (legacyPlaintextTwinFile.exists()) {
            runCatching { legacyPlaintextTwinFile.delete() }
        }
    }

    private fun readEncryptedTwinState(file: File): String? = synchronized(twinFileLock) {
        if (file.isFile) {
            val rawBytes = try {
                file.readBytes()
            } catch (_: Throwable) {
                twinStoreLoadFailed = true
                _keyStoreLocked.value = true
                return@synchronized null
            }
            if (rawBytes.isNotEmpty()) {
                val decrypted = runCatching { twinStateCipher.decrypt(rawBytes).toString(Charsets.UTF_8) }.getOrNull()
                if (decrypted != null) {
                    twinStoreLoadFailed = false
                    _keyStoreLocked.value = false
                    if (legacyPlaintextTwinFile.exists()) {
                        runCatching { legacyPlaintextTwinFile.delete() }
                    }
                    return@synchronized decrypted
                }
                // Existing non-empty encrypted twin state failed to decrypt — fail CLOSED and preserve file intact!
                twinStoreLoadFailed = true
                _keyStoreLocked.value = true
                return@synchronized null
            }
        }
        twinStoreLoadFailed = false
        _keyStoreLocked.value = false
        // Seamless one-way migration from legacy plaintext twin_state_v1.json -> KeyStore AES-256-GCM twin_state_v1.enc.
        if (legacyPlaintextTwinFile.isFile) {
            val legacy = runCatching { legacyPlaintextTwinFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!legacy.isNullOrBlank()) {
                runCatching { writeEncryptedTwinState(file, legacy) }
                return@synchronized legacy
            }
        }
        null
    }

    val agent: SolPersonalTwinAgent = SolPersonalTwinAgent(
        mesh = app.mesh,
        port = port,
        storeFile = encryptedTwinFile,
        reasoningEffortProvider = { app.settings.deepseekEffort.value },
        readStoreText = ::readEncryptedTwinState,
        writeStoreText = ::writeEncryptedTwinState,
    ).also { created ->
        if (!twinStoreLoadFailed && !encryptedFactsStore.loadFailed) {
            val existingTexts = created.listFacts().map { it.fact.lowercase() }.toSet()
            for (encFact in encryptedFactsStore.facts.value) {
                if (encFact.fact.lowercase() !in existingTexts) {
                    runCatching { created.addFact(encFact.fact, SolPersonalFactsStore.normalizeCategory(encFact.category)) }
                }
            }
            val encTexts = encryptedFactsStore.facts.value.map { it.fact.lowercase() }.toSet()
            for (twinFact in created.listFacts()) {
                if (twinFact.fact.lowercase() !in encTexts) {
                    runCatching {
                        encryptedFactsStore.addFact(
                            fact = twinFact.fact,
                            category = SolPersonalFactsStore.normalizeCategory(twinFact.category),
                            explicitId = twinFact.id,
                        )
                    }
                }
            }
        }
    }

    val state: StateFlow<TwinState> = agent.state

    private var activeSendJob: Job? = null

    fun startProactiveLoop() {
        proactive.start()
    }

    fun send(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        markProactiveRead()
        activeSendJob = app.appScope.launch {
            agent.send(clean)
        }
    }

    suspend fun sendAndAwait(text: String): TwinMessage = agent.send(text)

    suspend fun triggerProactiveCheckInNow(): String = proactive.triggerProactiveCheckInNow(manual = true)

    fun onUrgentNotificationCaptured(appLabel: String, detail: String) {
        proactive.onUrgentNotificationCaptured(appLabel, detail)
    }

    fun onAiCallFinished(
        number: String,
        direction: CallDirection,
        result: String,
        summary: String?,
        transcriptCount: Int,
    ) {
        proactive.onAiCallFinished(number, direction, result, summary, transcriptCount)
    }

    fun markProactiveRead() {
        agent.markProactiveRead()
    }

    fun addFact(fact: String, category: String = "偏好"): PersonalFact {
        val redacted = ai.sol.next.core.privacy.SolPrivacyRedactor.redact(fact.trim()).trim()
        val normCat = SolPersonalFactsStore.normalizeCategory(category)
        return agent.addFact(redacted, normCat)
    }

    /**
     * Adds a user-entered personal memory fact (scrubbed via [ai.sol.next.core.privacy.SolPrivacyRedactor.redact]),
     * keeping BOTH `twin_state_v1.enc` and `facts_v1.enc` 100% synchronized.
     */
    fun addUserFact(category: String, key: String, value: String): PersonalFact {
        val normCat = SolPersonalFactsStore.normalizeCategory(category)
        val formatted = SolPersonalFactsStore.formatAndRedactUserFact(key, value)
        require(formatted.isNotEmpty()) { "记忆内容不能为空" }
        return agent.addFact(formatted, normCat)
    }

    fun deleteFact(factId: String): Boolean {
        val existingTwin = agent.listFacts().firstOrNull { it.id == factId }
        val existingEnc = encryptedFactsStore.facts.value.firstOrNull { it.id == factId }
        var removed = agent.deleteFact(factId)
        val encRemoved = encryptedFactsStore.deleteFact(factId)
        val textToScrub = existingTwin?.fact ?: existingEnc?.fact
        if (textToScrub != null) {
            encryptedFactsStore.deleteByText(textToScrub)
            agent.listFacts()
                .filter { it.fact.equals(textToScrub, ignoreCase = true) }
                .forEach { if (agent.deleteFact(it.id)) removed = true }
        }
        return removed || encRemoved
    }

    /** Atomically clears all personal facts from BOTH `twin_state_v1.enc` and `facts_v1.enc`. */
    fun clearAllFacts() {
        val ids = agent.listFacts().map { it.id }
        for (id in ids) {
            agent.deleteFact(id)
        }
        encryptedFactsStore.clearAll()
    }

    fun factStrings(): List<String> = agent.listFacts().map { it.fact }

    fun clearConversation() {
        agent.clearConversation()
    }

    private fun resolveLiveTurnOutcome(
        snap: ai.sol.next.session.SolSessionHub.LiveTurn,
        callbackReply: String = "",
        callbackErr: String? = null,
    ): Pair<TwinTaskStatus, String> {
        if(snap.partial) return TwinTaskStatus.PARTIAL to snap.streamedReply.take(240)
        val errMsg = callbackErr?.ifBlank { null } ?: snap.errorMsg?.ifBlank { null }
        if (errMsg != null) {
            return TwinTaskStatus.FAILED to errMsg.trim()
        }
        val hint = snap.statusHint.trim()
        val verified = hint.startsWith("已完成") ||
            hint == "已回复" ||
            hint == "已创建定时任务" ||
            hint.startsWith("✓")
        val detail = callbackReply.trim().ifBlank { snap.streamedReply.trim() }.ifBlank { hint }
        return if (verified) {
            TwinTaskStatus.COMPLETED to detail.take(240).ifBlank { "已完成" }
        } else {
            val summary = if (detail.isNotBlank()) {
                "未验证完成（需关注）：${detail.take(200)}"
            } else {
                "任务未通过完成核验，请查看详情或重试"
            }
            TwinTaskStatus.FAILED to summary
        }
    }
}
