/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Complete on-device implementation of [SolFrontendPort] backed by:
 * - Real atomic [SolMarkdownMemoryStore] (`SOUL.md`, `USER.md`, `MEMORY.md`, `ROUTINES.md`)
 * - Deterministic [SolSentinelGate] + write-only [SolVaultStore]
 * - Pluggable [onExecuteTask] hook so Android `:app` wires real v0.2.0 background execution
 *   (VirtualDisplay, Accessibility, VisualServo, SenseVoice) while JVM tests & previews work out-of-the-box.
 * - Live cross-device [SolHubV1Client] bridge when paired with a Mac/Linux Go `sol.v1` Hub.
 */
class SolLocalFrontendPort(
    dataDir: File,
    private val deviceName: String = "This Android Phone",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onNativeTool: (NativeToolKind) -> Unit = {},
    private val onExecuteTask: (suspend (run: RunView, controller: RunController) -> Unit)? = null,
    private val onTestModelRemote: (suspend (ModelConfigView, String?) -> ModelTestResult)? = null,
    private val onCancelTask: ((runId: String) -> Unit)? = null,
    private val onSteerTask: ((runId: String, instruction: String) -> Unit)? = null,
    private val onRoutineChanged: ((action: String, routine: SolMarkdownMemoryStore.RoutineRecord) -> Unit)? = null,
) : SolFrontendPort {

    interface RunController {
        fun updateStep(step: RunStepView, totalEstimate: Int? = null)
        fun updateSummary(summary: LocalizedText) {}
        fun requestApproval(approval: ApprovalView)
        fun registerApprovalResume(onDecision: suspend (Boolean) -> Unit) {}
        fun finish(status: String, summary: LocalizedText)
        fun finishWithMedia(status: String, summary: LocalizedText, media: List<ThreadMediaView>) {
            finish(status, summary)
        }
    }

    val memoryStore = SolMarkdownMemoryStore(File(dataDir, "memory"))
    val vaultStore = SolVaultStore()

    private val modelApiKeys = ConcurrentHashMap<String, String>()
    private val deletedSkillsUndo = ConcurrentHashMap<String, Pair<SkillSummaryView, Long>>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val parkedResumes = ConcurrentHashMap<String, suspend (Boolean) -> Unit>()
    private var hubClient: SolHubV1Client? = null
    private var hubStreamJob: Job? = null
    private var pairedDeviceId: String = "this-phone"
    private val hubLinkFile: File = File(dataDir, "hub_link.json")
    private val stateCacheFile: File = File(dataDir, "sol_state_cache.json")
    private val stateCacheLock = Any()
    private val stateJson = kotlinx.serialization.json.Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @kotlinx.serialization.Serializable
    private data class PersistedMobileState(
        val runsRecent: List<RunView> = emptyList(),
        val thread: List<ThreadMessageView> = emptyList(),
        val policy: List<PolicyRuleView> = emptyList(),
        val skills: List<SkillSummaryView> = emptyList(),
    )

    private val _state = MutableStateFlow(
        run {
            val cached = runCatching {
                if (stateCacheFile.isFile) {
                    stateJson.decodeFromString(PersistedMobileState.serializer(), stateCacheFile.readText(Charsets.UTF_8))
                } else null
            }.getOrNull()
            SolUiState(
                link = HubLinkStatus(mode = "local", hubName = deviceName),
                runsRecent = cached?.runsRecent.orEmpty(),
                thread = cached?.thread.orEmpty(),
                skills = cached?.skills.orEmpty(),
                memoryFiles = memoryStore.listFiles(),
                memoryItems = memoryStore.listItems(),
                routines = memoryStore.listRoutines(),
                devices = listOf(
                    DeviceView(id = "this-phone", name = deviceName, kind = "phone", online = true),
                ),
                models = listOf(
                    ModelConfigView(
                        id = ai.sol.next.core.net.SolProviderGateway.DEEPSEEK_V41_FLASH_MODEL,
                        label = "DeepSeek V4.1 Flash",
                        baseUrl = "https://api.deepseek.com/v1",
                        protocol = "openai",
                        tier = "fast",
                        vision = false,
                        hasKey = false,
                        isDefaultFast = true,
                        isDefaultStrong = true,
                    ),
                ),
                policy = cached?.policy?.takeIf { it.isNotEmpty() } ?: defaultPolicyRules(),
                vault = vaultStore.listMeta(),
            )
        },
    )

    override val state: StateFlow<SolUiState> = _state.asStateFlow()

    override suspend fun sendMessage(text: String): Result<RunView?> {
        val clean = text.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Message must not be empty"))
        val running = _state.value.runsActive.firstOrNull { it.status == "running" || it.status == "paused" }
        if (running != null) {
            val low = clean.lowercase()
            val isStop = low in setOf("stop", "cancel", "停止", "停下", "取消", "算了", "别做了")
            if (isStop) {
                appendThread("user", clean, running.id)
                cancelRun(running.id)
                return Result.success(running)
            }
            // Immediate real-time mid-flight steering: follow the user's latest voice/text requirement right away!
            steerRun(running.id, clean)
            appendThread("assistant", "✓ 已按最新要求即时调整：$clean", running.id)
            persistStateCache()
            return Result.success(running)
        }
        appendThread("user", clean)
        val runResult = startRun(clean)
        return runResult.map { it }
    }

    override suspend fun startRun(task: String, targetDeviceId: String?): Result<RunView> {
        val clean = task.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Task must not be empty"))

        // If connected to remote Hub and user targets a non-phone remote device (e.g. "this-computer"),
        // delegate directly over sol.v1 so Mac/Windows executes natively and streams status back!
        val remote = hubClient
        if (remote != null && !targetDeviceId.isNullOrBlank() && targetDeviceId != "this-phone" && targetDeviceId != pairedDeviceId) {
            val res = remote.createRun(clean, targetDeviceId)
            if (res.isSuccess) {
                val created = res.getOrThrow()
                upsertRun(created)
                return Result.success(created)
            }
        }

        val now = System.currentTimeMillis()
        val id = "run_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val lastUser = _state.value.thread.lastOrNull()
        if (lastUser == null || lastUser.role != "user" || lastUser.text != clean || (now - lastUser.createdAt) > 2500L) {
            appendThread("user", clean, id)
        }
        val run = RunView(
            id = id,
            task = clean,
            title = LocalizedText.literal(if (clean.length > 44) clean.take(43) + "…" else clean),
            status = "running",
            targetDeviceId = targetDeviceId ?: "this-phone",
            where = "background",
            doneSteps = 0,
            totalSteps = 4,
            createdAt = now,
        )
        upsertRun(run)

        val controller = object : RunController {
            override fun updateStep(step: RunStepView, totalEstimate: Int?) {
                _state.update { s ->
                    val updated = s.runsActive.map { r ->
                        if (r.id != id) r
                        else {
                            val nextSteps = r.steps.filterNot { it.index == step.index } + step
                            r.copy(
                                steps = nextSteps.sortedBy { it.index },
                                doneSteps = nextSteps.count { it.state == "ok" },
                                totalSteps = totalEstimate ?: r.totalSteps,
                            )
                        }
                    }
                    s.copy(runsActive = updated)
                }
            }

            override fun updateSummary(summary: LocalizedText) {
                _state.update { s ->
                    s.copy(runsActive = s.runsActive.map { r -> if (r.id == id) r.copy(summary = summary) else r })
                }
            }

            override fun requestApproval(approval: ApprovalView) {
                _state.update { s ->
                    s.copy(
                        runsActive = s.runsActive.map { if (it.id == id) it.copy(status = "waiting_approval") else it },
                        approvalsPending = s.approvalsPending.filterNot { it.id == approval.id } + approval,
                    )
                }
            }

            override fun registerApprovalResume(onDecision: suspend (Boolean) -> Unit) {
                parkedResumes[id] = onDecision
            }

            override fun finish(status: String, summary: LocalizedText) {
                completeRun(id, status, summary)
            }

            override fun finishWithMedia(status: String, summary: LocalizedText, media: List<ThreadMediaView>) {
                completeRun(id, status, summary, media)
            }
        }

        val job = scope.launch(ai.sol.next.core.net.LiveUsage.scope(id)) {
            try {
                if (onExecuteTask != null) {
                    try {
                        onExecuteTask.invoke(run, controller)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        completeRun(id, "failed", LocalizedText.literal(e.message ?: "Execution failed"))
                    }
                } else {
                    executeBuiltInSentinelDemoOrPlan(run, controller)
                }
            } finally {
                activeJobs.remove(id)
            }
        }
        activeJobs[id] = job
        return Result.success(run)
    }

    override suspend fun pauseRun(runId: String): Result<Unit> {
        _state.update { s ->
            s.copy(runsActive = s.runsActive.map { if (it.id == runId) it.copy(status = "paused") else it })
        }
        return Result.success(Unit)
    }

    override suspend fun resumeRun(runId: String): Result<Unit> {
        _state.update { s ->
            s.copy(runsActive = s.runsActive.map { if (it.id == runId) it.copy(status = "running") else it })
        }
        return Result.success(Unit)
    }

    override suspend fun cancelRun(runId: String): Result<Unit> {
        runCatching { onCancelTask?.invoke(runId) }
        activeJobs.remove(runId)?.cancel()
        parkedResumes.remove(runId)
        completeRun(runId, "cancelled", LocalizedText.key("run.status.cancelled"))
        return Result.success(Unit)
    }

    override suspend fun steerRun(runId: String, instruction: String): Result<Unit> {
        val clean = instruction.trim()
        if (clean.isNotEmpty()) {
            appendThread("user", clean, runId)
            runCatching { onSteerTask?.invoke(runId, clean) }
        }
        return Result.success(Unit)
    }

    override suspend fun deleteRun(runId: String): Result<Unit> {
        activeJobs.remove(runId)?.cancel()
        _state.update { s ->
            s.copy(
                runsActive = s.runsActive.filterNot { it.id == runId },
                runsRecent = s.runsRecent.filterNot { it.id == runId },
                approvalsPending = s.approvalsPending.filterNot { it.runId == runId },
            )
        }
        return Result.success(Unit)
    }

    override suspend fun decideApproval(
        approvalId: String,
        approve: Boolean,
        digest: String,
        presence: String,
    ): Result<ApprovalView> {
        val existing = _state.value.approvalsPending.firstOrNull { it.id == approvalId }
            ?: return Result.failure(IllegalStateException("approval_stale"))

        if (approve && existing.requiresPresence && presence !in setOf("local_slide", "biometric", "device_credential")) {
            return Result.failure(SecurityException("presence_required"))
        }
        if (digest.isNotBlank() && existing.digest.isNotBlank() && digest != existing.digest) {
            return Result.failure(IllegalStateException("approval_digest_mismatch"))
        }

        // If this approval came from a connected remote Hub, forward decision to Hub
        val remote = hubClient
        if (remote != null && !parkedResumes.containsKey(existing.runId)) {
            val remoteRes = remote.decideApproval(approvalId, approve, digest.ifBlank { existing.digest }, presence)
            if (remoteRes.isSuccess) {
                val resolved = remoteRes.getOrThrow()
                _state.update { s -> s.copy(approvalsPending = s.approvalsPending.filterNot { it.id == approvalId }) }
                return Result.success(resolved)
            }
            return remoteRes
        }

        val resolved = existing.copy(status = if (approve) "approved" else "denied")
        _state.update { s ->
            s.copy(
                approvalsPending = s.approvalsPending.filterNot { it.id == approvalId },
                runsActive = s.runsActive.map { r ->
                    if (r.id == existing.runId) r.copy(status = if (approve) "running" else "denied") else r
                },
            )
        }

        val resume = parkedResumes.remove(existing.runId)
        if (resume != null) {
            scope.launch(ai.sol.next.core.net.LiveUsage.scope(existing.runId)) {
                try {
                    resume(approve)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    completeRun(existing.runId, "failed", LocalizedText.literal(e.message ?: "Approval resume failed"))
                }
            }
        } else {
            // No parked resume callback exists for this local approval: transition the run out of
            // runsActive cleanly so approving/denying an unparked local run never wedges it forever!
            activeJobs.remove(existing.runId)?.cancel()
            if (approve) {
                val label = existing.action.text ?: existing.action.code ?: existing.runId
                completeRun(existing.runId, "done", LocalizedText.literal("Approved: $label"))
            } else {
                completeRun(existing.runId, "denied", LocalizedText.key("run.status.denied"))
            }
        }
        return Result.success(resolved)
    }

    override suspend fun loadMemoryFile(name: String): Result<SolMarkdownMemoryStore.MemoryFile> =
        runCatching { memoryStore.getFile(name) }

    override suspend fun saveMemoryFile(
        name: String,
        content: String,
        etag: String,
    ): Result<SolMarkdownMemoryStore.MemoryFile> = runCatching {
        val saved = memoryStore.putFile(name, content, etag)
        refreshMemoryState()
        saved
    }

    override suspend fun addMemoryItem(
        text: String,
        topic: String,
        file: String,
    ): Result<SolMarkdownMemoryStore.MemoryItem> = runCatching {
        val item = memoryStore.addItem(text = text, topic = topic, file = file)
        refreshMemoryState()
        item
    }

    override suspend fun confirmMemoryItem(id: String): Result<SolMarkdownMemoryStore.MemoryItem> = runCatching {
        val patched = memoryStore.patchItem(id = id, newStatus = "active")
            ?: error("Memory item not found: $id")
        refreshMemoryState()
        patched
    }

    override suspend fun deleteMemoryItem(id: String): Result<SolMarkdownMemoryStore.UndoReceipt> = runCatching {
        val receipt = memoryStore.deleteItem(id) ?: error("Memory item not found: $id")
        refreshMemoryState()
        receipt
    }

    override suspend fun undoMemory(undoToken: String): Result<SolMarkdownMemoryStore.MemoryItem> = runCatching {
        val restored = memoryStore.undoDelete(undoToken) ?: error("Undo expired or invalid")
        refreshMemoryState()
        restored
    }

    override suspend fun createRoutine(
        title: String,
        task: String,
        scheduleText: String,
    ): Result<SolMarkdownMemoryStore.RoutineRecord> = runCatching {
        val rec = SolMarkdownMemoryStore.RoutineRecord(
            id = "rt_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            title = title.trim(),
            task = task.trim(),
            scheduleText = scheduleText.trim().ifBlank { "FREQ=DAILY;BYHOUR=8;BYMINUTE=0" },
            enabled = true,
        )
        memoryStore.upsertRoutine(rec)
        runCatching { onRoutineChanged?.invoke("upsert", rec) }
        refreshMemoryState()
        rec
    }

    override suspend fun toggleRoutine(id: String, enabled: Boolean): Result<Unit> = runCatching {
        val existing = memoryStore.listRoutines().firstOrNull { it.id == id } ?: error("Routine not found")
        val updated = existing.copy(enabled = enabled)
        memoryStore.upsertRoutine(updated)
        runCatching { onRoutineChanged?.invoke("toggle", updated) }
        refreshMemoryState()
    }

    override suspend fun runRoutineNow(id: String): Result<RunView> {
        val existing = memoryStore.listRoutines().firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Routine not found"))
        memoryStore.upsertRoutine(existing.copy(lastRunAt = System.currentTimeMillis()))
        refreshMemoryState()
        return startRun(existing.task)
    }

    override suspend fun deleteRoutine(id: String): Result<Unit> = runCatching {
        val existing = memoryStore.listRoutines().firstOrNull { it.id == id }
        memoryStore.deleteRoutine(id)
        if (existing != null) {
            runCatching { onRoutineChanged?.invoke("delete", existing) }
        }
        refreshMemoryState()
    }

    override suspend fun runSkillNow(id: String): Result<RunView> {
        val sk = _state.value.skills.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Skill not found"))
        val label = sk.title.text ?: sk.title.code ?: id
        return startRun(label)
    }

    override suspend fun toggleSkill(id: String, enabled: Boolean): Result<Unit> {
        _state.update { s -> s.copy(skills = s.skills.map { if (it.id == id) it.copy(enabled = enabled) else it }) }
        return Result.success(Unit)
    }

    override suspend fun deleteSkill(id: String): Result<SolMarkdownMemoryStore.UndoReceipt> {
        val target = _state.value.skills.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Skill not found"))
        val token = "undo_sk_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val expiresAt = System.currentTimeMillis() + SolMarkdownMemoryStore.UNDO_TTL_MS
        deletedSkillsUndo[token] = target to expiresAt
        _state.update { s -> s.copy(skills = s.skills.filterNot { it.id == id }) }
        return Result.success(SolMarkdownMemoryStore.UndoReceipt(token, expiresAt))
    }

    override suspend fun undoSkill(undoToken: String): Result<SkillSummaryView> {
        val pair = deletedSkillsUndo.remove(undoToken)
            ?: return Result.failure(IllegalStateException("Undo expired"))
        if (System.currentTimeMillis() > pair.second) {
            return Result.failure(IllegalStateException("Undo expired"))
        }
        _state.update { s -> s.copy(skills = s.skills + pair.first) }
        return Result.success(pair.first)
    }

    override suspend fun addModel(
        id: String,
        label: String,
        baseUrl: String,
        apiKey: String,
        protocol: String,
        tier: String,
        vision: Boolean,
    ): Result<ModelConfigView> = runCatching {
        val cleanId = id.trim()
        require(cleanId.isNotEmpty()) { "Model ID required" }
        if (apiKey.isNotBlank()) modelApiKeys[cleanId] = apiKey.trim()
        val entry = ModelConfigView(
            id = cleanId,
            label = label.trim().ifBlank { cleanId },
            baseUrl = baseUrl.trim(),
            protocol = protocol.trim().ifBlank { "openai" },
            tier = tier.trim().ifBlank { "fast" },
            vision = vision,
            hasKey = apiKey.isNotBlank(),
        )
        _state.update { s ->
            s.copy(models = s.models.filterNot { it.id == cleanId } + entry)
        }
        entry
    }

    override suspend fun deleteModel(id: String): Result<Unit> {
        modelApiKeys.remove(id)
        _state.update { s -> s.copy(models = s.models.filterNot { it.id == id }) }
        return Result.success(Unit)
    }

    override suspend fun testModel(id: String): Result<ModelTestResult> {
        val m = _state.value.models.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Model not found"))
        val res = if (onTestModelRemote != null) {
            onTestModelRemote.invoke(m, modelApiKeys[id])
        } else {
            ModelTestResult(ok = m.baseUrl.startsWith("http"), ttftMs = 140L, latencyMs = 210L)
        }
        if (res.ok) {
            _state.update { s ->
                s.copy(models = s.models.map { if (it.id == id) it.copy(lastTtftMs = res.ttftMs) else it })
            }
        }
        return Result.success(res)
    }

    override suspend fun setDefaultModels(fastId: String?, strongId: String?): Result<Unit> {
        _state.update { s ->
            s.copy(
                models = s.models.map { m ->
                    m.copy(
                        isDefaultFast = if (fastId != null) m.id == fastId else m.isDefaultFast,
                        isDefaultStrong = if (strongId != null) m.id == strongId else m.isDefaultStrong,
                    )
                },
            )
        }
        return Result.success(Unit)
    }

    override suspend fun updatePolicy(rules: List<PolicyRuleView>): Result<Unit> {
        _state.update { it.copy(policy = rules) }
        persistStateCache()
        return Result.success(Unit)
    }

    override suspend fun putVaultSecret(name: String, kind: String, secretValue: String): Result<SolVaultEntryMeta> =
        runCatching {
            val meta = vaultStore.put(name, kind, secretValue)
            _state.update { it.copy(vault = vaultStore.listMeta()) }
            meta
        }

    override suspend fun deleteVaultSecret(name: String): Result<Unit> = runCatching {
        vaultStore.delete(name)
        _state.update { it.copy(vault = vaultStore.listMeta()) }
    }

    override suspend fun updateSettings(
        language: String?,
        script: String?,
        thinkingIntensity: String?,
        hedgingEnabled: Boolean?,
        voiceHandsFree: Boolean?,
    ): Result<Unit> {
        _state.update { s ->
            s.copy(
                settings = s.settings.copy(
                    language = language ?: s.settings.language,
                    script = script ?: s.settings.script,
                    thinkingIntensity = thinkingIntensity ?: s.settings.thinkingIntensity,
                    hedgingEnabled = hedgingEnabled ?: s.settings.hedgingEnabled,
                    voiceHandsFree = voiceHandsFree ?: s.settings.voiceHandsFree,
                ),
            )
        }
        return Result.success(Unit)
    }

    override suspend fun connectHub(baseUrl: String, bearerToken: String): Result<Unit> =
        connectHubWithCode(baseUrl, bearerToken, pairCode = "")

    /**
     * Connects to a Mac/Windows Go `sol.v1` Hub with optional 6-character pair code confirmation,
     * persists the pairing locally across restarts, syncs full multi-device state, and handles
     * incoming `device.dispatch` commands from Desktop to execute natively on this phone!
     */
    suspend fun connectHubWithCode(
        baseUrl: String,
        bearerToken: String = "",
        pairCode: String = "",
    ): Result<Unit> {
        hubStreamJob?.cancel()
        val client = SolHubV1Client(baseUrl = baseUrl, bearerToken = bearerToken)
        val hello = client.hello().getOrElse { return Result.failure(it) }
        if (pairCode.isNotBlank()) {
            val stableId = "phone_${deviceName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(16).ifBlank { "android" }}"
            val paired = client.pairConfirm(code = pairCode.trim(), deviceId = stableId, name = deviceName)
            if (paired.isFailure) return Result.failure(paired.exceptionOrNull() ?: IllegalStateException("pair_failed"))
            pairedDeviceId = paired.getOrThrow().id
        }
        val (seq, snap) = client.fetchStateSnapshot().getOrElse { return Result.failure(it) }
        hubClient = client
        persistHubLink(client.baseUrl, bearerToken, pairedDeviceId)
        _state.update { cur ->
            cur.copy(
                link = HubLinkStatus(mode = "hub_live", hubName = hello.hubName, hubUrl = client.baseUrl),
                runsActive = (snap.runsActive + cur.runsActive).distinctBy { it.id },
                runsRecent = (snap.runsRecent + cur.runsRecent).distinctBy { it.id }.take(24),
                approvalsPending = (snap.approvalsPending + cur.approvalsPending).distinctBy { it.id },
                devices = (cur.devices.filter { it.id == "this-phone" } + snap.devices).distinctBy { it.id },
                skills = (snap.skills + cur.skills).distinctBy { it.id },
                routines = (snap.routines + cur.routines).distinctBy { it.id },
                settings = cur.settings.copy(hubUrl = client.baseUrl),
            )
        }
        if (pairedDeviceId != "this-phone") {
            try {
                client.sendHeartbeat(pairedDeviceId, deviceName)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort initial heartbeat; stream reconnect handles transient outages.
            }
        }
        hubStreamJob = client.startEventStream(
            scope = scope,
            initialSeq = seq,
            onEvent = { _, evName, data ->
                if (evName == "device.dispatch") {
                    val targetDev = data["target_device_id"]?.toString()?.trim('"').orEmpty()
                    val remoteRunId = data["run_id"]?.toString()?.trim('"').orEmpty()
                    val remoteTask = data["task"]?.toString()?.trim('"').orEmpty()
                    if (remoteRunId.isNotBlank() && remoteTask.isNotBlank() &&
                        (targetDev == pairedDeviceId || targetDev == "this-phone")
                    ) {
                        executeRemoteDispatchedTask(client, remoteRunId, remoteTask)
                        return@startEventStream
                    }
                }
                client.fetchStateSnapshot().getOrNull()?.second?.let { fresh ->
                    _state.update { cur ->
                        cur.copy(
                            runsActive = fresh.runsActive,
                            runsRecent = fresh.runsRecent,
                            approvalsPending = fresh.approvalsPending,
                            devices = (cur.devices.filter { it.id == "this-phone" } + fresh.devices).distinctBy { it.id },
                            skills = (fresh.skills + cur.skills).distinctBy { it.id },
                            routines = (fresh.routines + cur.routines).distinctBy { it.id },
                        )
                    }
                }
            },
            onResync = {
                val (nextSeq, fresh) = client.fetchStateSnapshot().getOrDefault(0L to _state.value)
                _state.update { cur ->
                    cur.copy(
                        runsActive = fresh.runsActive,
                        runsRecent = fresh.runsRecent,
                        approvalsPending = fresh.approvalsPending,
                        devices = (cur.devices.filter { it.id == "this-phone" } + fresh.devices).distinctBy { it.id },
                    )
                }
                nextSeq
            },
            onConnectionChanged = { ok, err ->
                _state.update { cur ->
                    cur.copy(
                        link = cur.link.copy(
                            mode = if (ok) "hub_live" else "reconnecting",
                            lastError = err,
                        ),
                    )
                }
            },
        )
        return Result.success(Unit)
    }

    private fun executeRemoteDispatchedTask(client: SolHubV1Client, remoteRunId: String, task: String) {
        if (activeJobs[remoteRunId]?.isActive == true) return
        val job = scope.launch(Dispatchers.IO + ai.sol.next.core.net.LiveUsage.scope(remoteRunId)) {
            try {
                val t0 = System.currentTimeMillis()
                val run = RunView(
                    id = remoteRunId,
                    task = task,
                    title = LocalizedText.literal(if (task.length > 44) task.take(43) + "…" else task),
                    status = "running",
                    targetDeviceId = pairedDeviceId,
                    where = "background",
                    doneSteps = 0,
                    totalSteps = 4,
                    createdAt = t0,
                )
                upsertRun(run)
                val remoteController = object : RunController {
                    override fun updateStep(step: RunStepView, totalEstimate: Int?) {
                        _state.update { s ->
                            val updated = s.runsActive.map { r ->
                                if (r.id != remoteRunId) r
                                else {
                                    val nextSteps = r.steps.filterNot { it.index == step.index } + step
                                    r.copy(
                                        steps = nextSteps.sortedBy { it.index },
                                        doneSteps = nextSteps.count { it.state == "ok" },
                                        totalSteps = totalEstimate ?: r.totalSteps,
                                    )
                                }
                            }
                            s.copy(runsActive = updated)
                        }
                        scope.launch(Dispatchers.IO) {
                            try {
                                client.reportRemoteRun(
                                    runId = remoteRunId,
                                    deviceId = pairedDeviceId,
                                    status = "running",
                                    stepOp = step.op,
                                    stepTarget = step.target,
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                // Best-effort hub telemetry
                            }
                        }
                    }

                    override fun updateSummary(summary: LocalizedText) {
                        _state.update { s -> s.copy(runsActive = s.runsActive.map { r -> if (r.id == remoteRunId) r.copy(summary = summary) else r }) }
                    }

                    override fun requestApproval(approval: ApprovalView) {
                        _state.update { s ->
                            s.copy(
                                runsActive = s.runsActive.map { if (it.id == remoteRunId) it.copy(status = "waiting_approval") else it },
                                approvalsPending = s.approvalsPending.filterNot { it.id == approval.id } + approval,
                            )
                        }
                    }

                    override fun registerApprovalResume(onDecision: suspend (Boolean) -> Unit) {
                        parkedResumes[remoteRunId] = onDecision
                    }

                    override fun finish(status: String, summary: LocalizedText) {
                        finishWithMedia(status, summary, emptyList())
                    }

                    override fun finishWithMedia(status: String, summary: LocalizedText, media: List<ThreadMediaView>) {
                        completeRun(remoteRunId, status, summary, media)
                        val dur = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                        scope.launch(Dispatchers.IO) {
                            try {
                                client.reportRemoteRun(
                                    runId = remoteRunId,
                                    deviceId = pairedDeviceId,
                                    status = status,
                                    summary = (summary.text ?: summary.code).orEmpty().ifBlank { status },
                                    durationMs = dur,
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                // Best-effort hub report
                            }
                        }
                    }
                }
                if (onExecuteTask != null) {
                    try {
                        onExecuteTask.invoke(run, remoteController)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        remoteController.finish("failed", LocalizedText.literal(e.message ?: "Remote execution failed"))
                    }
                } else {
                    executeBuiltInSentinelDemoOrPlan(run, remoteController)
                }
            } finally {
                activeJobs.remove(remoteRunId)
            }
        }
        activeJobs[remoteRunId] = job
    }

    private fun persistHubLink(url: String, token: String, devId: String) {
        runCatching {
            hubLinkFile.parentFile?.mkdirs()
            hubLinkFile.writeText("$url\n$token\n$devId", Charsets.UTF_8)
        }
    }

    override suspend fun disconnectHub(): Result<Unit> {
        hubStreamJob?.cancel()
        hubStreamJob = null
        hubClient = null
        pairedDeviceId = "this-phone"
        runCatching { hubLinkFile.delete() }
        _state.update { s ->
            s.copy(
                link = HubLinkStatus(mode = "local", hubName = deviceName),
                devices = s.devices.filter { it.id == "this-phone" },
            )
        }
        return Result.success(Unit)
    }

    override fun setVoiceListening(listening: Boolean, partialTranscript: String) {
        _state.update { it.copy(voiceListening = listening, voiceTranscript = partialTranscript) }
    }

    override fun openNativeTool(tool: NativeToolKind) {
        onNativeTool(tool)
    }

    private suspend fun executeBuiltInSentinelDemoOrPlan(run: RunView, controller: RunController) {
        val candidate = SolSentinelGate.ActionCandidate(
            op = "tap",
            target = run.task,
            screenTitle = "Background Space",
        )
        val decision = SolSentinelGate.evaluate(candidate)
        controller.updateStep(
            RunStepView(
                index = 0,
                state = "ok",
                op = "open",
                target = "Background Space",
                durationMs = 45,
            ),
            totalEstimate = if (decision.verdict == SolSentinelGate.Verdict.CONFIRM) 3 else 2,
        )
        delay(120)

        if (decision.verdict == SolSentinelGate.Verdict.DENY) {
            controller.finish("denied", LocalizedText.literal(decision.reason))
            return
        }

        if (decision.verdict == SolSentinelGate.Verdict.CONFIRM) {
            val digest = SolSentinelGate.computeScreenDigest("ai.sol.next", "Confirm", run.task, listOf(run.task))
            val approval = ApprovalView(
                id = "apr_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                runId = run.id,
                stepIndex = 1,
                kind = decision.kind?.name?.lowercase() ?: "payment",
                affordance = decision.affordance,
                action = LocalizedText.literal(run.task),
                facts = listOf(
                    ApprovalFact(LocalizedText.key("approval.fact.route"), run.task),
                ),
                digest = digest,
                rule = decision.rule,
                requiresPresence = decision.requiresPresence,
                createdAt = System.currentTimeMillis(),
                status = "pending",
            )
            parkedResumes[run.id] = { approved ->
                if (approved) {
                    controller.updateStep(RunStepView(index = 1, state = "ok", op = "confirm", target = run.task, durationMs = 80))
                    recordCompiledSkill(run)
                    controller.finish("done", LocalizedText.literal("Completed: ${run.task}"))
                } else {
                    controller.finish("denied", LocalizedText.key("run.status.denied"))
                }
            }
            controller.requestApproval(approval)
            return
        }

        controller.updateStep(RunStepView(index = 1, state = "ok", op = "done", target = run.task, durationMs = 95))
        recordCompiledSkill(run)
        controller.finish("done", LocalizedText.literal("Completed: ${run.task}"))
    }

    private fun recordCompiledSkill(run: RunView) {
        val skillId = "sk_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val skill = SkillSummaryView(
            id = skillId,
            title = run.title,
            stepCount = run.doneSteps.coerceAtLeast(2),
            enabled = true,
            gated = false,
            lastUsedAt = System.currentTimeMillis(),
        )
        _state.update { s ->
            if (s.skills.any { it.title.text == run.title.text }) s
            else s.copy(skills = listOf(skill) + s.skills)
        }
    }

    private fun upsertRun(run: RunView) {
        _state.update { s ->
            s.copy(runsActive = listOf(run) + s.runsActive.filterNot { it.id == run.id })
        }
    }

    fun appendAssistantMedia(text: String, media: List<ThreadMediaView>, runId: String? = null) {
        appendThread("assistant", text, runId, media)
        persistStateCache()
    }

    private fun completeRun(
        runId: String,
        status: String,
        summary: LocalizedText,
        media: List<ThreadMediaView> = emptyList(),
    ) {
        val now = System.currentTimeMillis()
        _state.update { s ->
            val current = s.runsActive.firstOrNull { it.id == runId } ?: return@update s
            val finished = current.copy(status = status, summary = summary, endedAt = now)
            s.copy(
                runsActive = s.runsActive.filterNot { it.id == runId },
                runsRecent = (listOf(finished) + s.runsRecent.filterNot { it.id == runId }).take(25),
                approvalsPending = s.approvalsPending.filterNot { it.runId == runId },
            )
        }
        appendThread("assistant", summary.text ?: summary.code ?: status, runId, media)
        persistStateCache()
    }

    private fun persistStateCache() {
        val s = _state.value
        val snap = PersistedMobileState(
            runsRecent = s.runsRecent.take(20),
            thread = s.thread.takeLast(40),
            policy = s.policy,
            skills = s.skills.take(30),
        )
        val payload = runCatching {
            stateJson.encodeToString(PersistedMobileState.serializer(), snap)
        }.getOrNull() ?: return
        synchronized(stateCacheLock) {
            runCatching {
                stateCacheFile.parentFile?.mkdirs()
                val tmp = File(stateCacheFile.parentFile, "${stateCacheFile.name}.tmp.${UUID.randomUUID()}")
                try {
                    tmp.writeText(payload, Charsets.UTF_8)
                    try {
                        Files.move(
                            tmp.toPath(),
                            stateCacheFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: Exception) {
                        Files.move(
                            tmp.toPath(),
                            stateCacheFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
            }
        }
    }

    private fun appendThread(
        role: String,
        text: String,
        runId: String? = null,
        media: List<ThreadMediaView> = emptyList(),
    ) {
        val msg = ThreadMessageView(
            id = "msg_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            role = role,
            text = text,
            runId = runId,
            createdAt = System.currentTimeMillis(),
            media = media,
        )
        _state.update { s -> s.copy(thread = (s.thread + msg).takeLast(100)) }
    }

    private fun refreshMemoryState() {
        _state.update {
            it.copy(
                memoryFiles = memoryStore.listFiles(),
                memoryItems = memoryStore.listItems(),
                routines = memoryStore.listRoutines(),
            )
        }
    }

    companion object {
        private fun defaultPolicyRules(): List<PolicyRuleView> = listOf(
            PolicyRuleView("pol_pay", "payment", "always_slide"),
            PolicyRuleView("pol_transfer", "transfer", "always_slide"),
            PolicyRuleView("pol_delete", "delete", "always_slide"),
            PolicyRuleView("pol_send", "send", "always_ask"),
            PolicyRuleView("pol_cred", "credential", "always_ask"),
            PolicyRuleView("pol_shell", "shell", "always_ask"),
        )
    }
}
