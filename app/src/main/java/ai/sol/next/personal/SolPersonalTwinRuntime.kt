/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
            val assignedTurnId = kotlinx.coroutines.CompletableDeferred<String>()
            val wasBusy = app.session.liveTurn.value?.active == true
            app.session.submitIntent(
                text = goal,
                laneAlias = "deepseek-flash",
                speakReply = false,
                cancelRunning = false,
                onTurnAssigned = { tid -> assignedTurnId.complete(tid) },
            )
            app.appScope.launch {
                val startedTurnId = assignedTurnId.await()
                val finished = app.session.liveTurn.first { turn ->
                    turn != null && turn.id == startedTurnId && !turn.active
                }
                if (finished != null) {
                    val status = if (finished.errorMsg.isNullOrBlank()) {
                        TwinTaskStatus.COMPLETED
                    } else {
                        TwinTaskStatus.FAILED
                    }
                    val summary = finished.errorMsg ?: finished.streamedReply.take(240).ifBlank { finished.statusHint }
                    agent.updateTaskStatus(taskId, status, summary)
                    // Proactively message & notify the user when the delegated task finishes!
                    proactive.onDelegatedTaskFinished(taskId, title, status, summary)
                }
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
            val ok = proactive.pushSystemNotification(title = title, body = body, urgent = urgent)
            return if (ok) "已向手机通知栏推送通知：「$title」" else "已记录提醒（请先允许 Sol Next 的系统通知权限以显示通知栏弹窗）"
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

    private fun writeEncryptedTwinState(file: File, plainJson: String) = synchronized(twinFileLock) {
        val enc = twinStateCipher.encrypt(plainJson.toByteArray(Charsets.UTF_8))
        SolLocalCipher.writeBytesAtomically(file, enc)
        if (legacyPlaintextTwinFile.exists()) {
            runCatching { legacyPlaintextTwinFile.delete() }
        }
    }

    private fun readEncryptedTwinState(file: File): String? = synchronized(twinFileLock) {
        if (file.isFile) {
            val decrypted = runCatching { twinStateCipher.decrypt(file.readBytes()).toString(Charsets.UTF_8) }.getOrNull()
            if (decrypted != null) {
                if (legacyPlaintextTwinFile.exists()) {
                    runCatching { legacyPlaintextTwinFile.delete() }
                }
                return@synchronized decrypted
            }
        }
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
}
