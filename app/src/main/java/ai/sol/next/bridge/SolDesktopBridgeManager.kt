/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Desktop CLI Remote Bridge Manager)
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.bridge.DesktopCliKind
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class PairedDesktopRecord(
    val machineId: String,
    val machineName: String,
    val relayUrl: String,
    val lanUrl: String,
    val roomId: String,
    val keyEnc: String,
    val defaultWorkspace: String = "",
    val preferredCliId: String = DesktopCliKind.CLAUDE_CODE.id,
)

data class PendingCliApproval(
    val id: String,
    val runId: String,
    val cliId: String,
    val prompt: String,
)

data class DesktopConsoleLine(
    val id: Long,
    val stream: String, // "user" | "stdout" | "stderr" | "system" | "git"
    val text: String,
    val tsMs: Long = System.currentTimeMillis(),
)

data class DesktopBridgeUiState(
    val pairedMachines: List<PairedDesktopRecord> = emptyList(),
    val activeMachineId: String = "",
    val online: Boolean = false,
    val busy: Boolean = false,
    val transportLabel: String = "未连接",
    val platform: String = "",
    val cwd: String = "",
    val installedClis: List<String> = listOf("claude", "codex", "gemini", "opencode", "aider", "cursor", "qwen", "shell"),
    val selectedCli: DesktopCliKind = DesktopCliKind.CLAUDE_CODE,
    val activeRunId: String = "",
    val pendingApproval: PendingCliApproval? = null,
    val gitSummary: String = "",
    val lines: List<DesktopConsoleLine> = emptyList(),
    val lastError: String? = null,
) {
    val activeMachine: PairedDesktopRecord?
        get() = pairedMachines.firstOrNull { it.machineId == activeMachineId } ?: pairedMachines.firstOrNull()
}

internal const val DESKTOP_RELAY = "E2EE 加密中继"

/** When a write can only be attempted once, start on the current route. */
internal fun DesktopBridgeUiState.hasActiveRelay(machineId: String): Boolean =
    online && transportLabel == DESKTOP_RELAY && activeMachine?.let {
        it.machineId == machineId && it.relayUrl.isNotBlank()
    } == true

/** A different computer must not inherit the prior terminal, worktree or run state. */
internal fun desktopMachineSelection(
    machines: List<PairedDesktopRecord>, machineId: String,
): DesktopBridgeUiState {
    val target = machines.firstOrNull { it.machineId == machineId } ?: machines.firstOrNull()
    return DesktopBridgeUiState(
        pairedMachines = machines,
        activeMachineId = target?.machineId.orEmpty(),
        cwd = target?.defaultWorkspace.orEmpty(),
        selectedCli = DesktopCliKind.fromId(target?.preferredCliId),
        transportLabel = if (target == null) "未连接" else "连接中…",
    )
}

/**
 * Sol Next Native Zero-Knowledge E2EE Desktop CLI Orchestrator for Android.
 *
 * Connects seamlessly to macOS / Linux / Windows developer terminals and local coding CLIs
 * via LAN direct OR zero-config encrypted relay, with streaming output, Git inspection,
 * remote Ctrl+C, interactive approval cards, Android push notifications, and Voice-to-Code control.
 */
class SolDesktopBridgeManager(private val app: SolNextApp) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val pollClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(28, TimeUnit.SECONDS)
            .build()
    }
    private val fastClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(DesktopBridgeUiState())
    val state: StateFlow<DesktopBridgeUiState> = _state.asStateFlow()

    @Serializable
    internal data class ReplayWindow64State(
        val highestSeq: Long = 0L,
        val seenMask: Long = 0L,
    )

    @Serializable
    internal data class PersistedMachineSeqState(
        val outboundCmdSeq: Long = 0L,
        val inboundHighestSeq: Long = 0L,
        val inboundSeenMask: Long = 0L,
        val lastPcBootId: String = "",
        val bootWindows: Map<String, ReplayWindow64State> = emptyMap(),
    )

    private val pollLock = Any()
    private var pollJob: Job? = null
    private val initLock = Any()
    @Volatile private var hydrated: Boolean = false
    private val initialHydrationDone = CompletableDeferred<Unit>()
    private val seqLock = Any()
    private val seqStateFile = File(File(app.filesDir, "personal"), "desktop_bridge_seq_v1.enc")
    private val seqCipher = SolLocalCipher(SEQ_CIPHER_ALIAS)
    private val machineSeqStates = LinkedHashMap<String, PersistedMachineSeqState>()
    @Volatile private var seqStateLoadFailed: Boolean = false
    private val mobileBootId: String = "mob_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    @Volatile private var machinesLoadFailed: Boolean = false
    @Volatile private var lastSeqLan: Long = 0L
    @Volatile private var lastSeqRelay: Long = 0L
    @Volatile private var lastRelayBootId: String = ""
    @Volatile private var lastPcBootId: String = ""
    @Volatile private var lastHeartbeatMs: Long = 0L
    private val cryptoRng = SecureRandom()
    private val lineCounter = AtomicLong()
    private val sessionId = AtomicLong()
    private val receipts = DesktopCommandReceipts()
    private val cmdIdCounter = AtomicLong(0L)

    init {
        scope.launch {
            try {
                ensureHydratedSync(startPolling = true)
            } finally {
                if (!initialHydrationDone.isCompleted) {
                    initialHydrationDone.complete(Unit)
                }
            }
        }
    }

    /**
     * Synchronously hydrates persisted paired desktops and `ReplayWindow64` anti-replay state once.
     * Prevents cold-start deep-link pairings or mutations from racing async `init` and overwriting
     * previously paired machines or resetting persisted sequence windows.
     */
    private fun ensureHydratedSync(startPolling: Boolean = false) {
        if (hydrated) return
        var shouldStartPolling = false
        synchronized(initLock) {
            if (hydrated) return
            loadPersistedSeqStates()
            val saved = loadMachines()
            val active = prefs.getString(K_ACTIVE_ID, "").orEmpty()
            val chosen = saved.firstOrNull { it.machineId == active } ?: saved.firstOrNull()
            if (chosen != null) {
                synchronized(seqLock) {
                    lastPcBootId = machineSeqStates[chosen.machineId]?.lastPcBootId.orEmpty()
                }
            }
            _state.update {
                it.copy(
                    pairedMachines = saved,
                    activeMachineId = chosen?.machineId.orEmpty(),
                    cwd = chosen?.defaultWorkspace.orEmpty(),
                    selectedCli = DesktopCliKind.fromId(chosen?.preferredCliId),
                )
            }
            hydrated = true
            initialHydrationDone.complete(Unit)
            shouldStartPolling = startPolling && chosen != null
        }
        if (shouldStartPolling) {
            startPollingActive()
        }
    }

    fun oneLineInstallCommand(): String =
        "curl -fsSL https://webui.67-230-181-51.sslip.io/assets/sol-public/sol-bridge-linux-x86_64 -o sol-bridge && chmod +x sol-bridge && SOL_BRIDGE_SECRET_HEX=<64-hex> ./sol-bridge --relay https://webui.67-230-181-51.sslip.io/sol-world/v1/bridge --room <room_id>"

    fun pairFromUri(rawUri: String): Result<PairedDesktopRecord> {
        ensureHydratedSync()
        // Fail closed when prior paired machines failed to load so we never silently wipe saved devices.
        if (machinesLoadFailed) {
            val retried = loadMachines()
            if (machinesLoadFailed) {
                val msg = "本地已配对电脑存储读取异常，为防止覆盖既有设备已拦截保存；请重试或执行显式重置后再配对"
                _state.update { it.copy(lastError = msg) }
                return Result.failure(IllegalStateException(msg))
            }
            _state.update { it.copy(pairedMachines = retried) }
        }
        val parsed = parsePairingUriV2(rawUri).getOrElse { err ->
            val msg = err.message ?: "配对链接格式不正确，请使用电脑端输出的 solbridge://v2?... 完整链接"
            _state.update { it.copy(lastError = msg) }
            return Result.failure(err)
        }
        val sealedKey = runCatching { sealKeyStrict(parsed.keyBase64Url) }.getOrElse { err ->
            val msg = "Android Keystore 密钥加密失败：${err.message ?: "请检查系统锁屏安全模块"}"
            _state.update { it.copy(lastError = msg) }
            return Result.failure(IllegalStateException(msg, err))
        }
        val rec = PairedDesktopRecord(
            machineId = parsed.machineId,
            machineName = parsed.machineName,
            relayUrl = parsed.relayUrl,
            lanUrl = parsed.lanUrl,
            roomId = parsed.roomId,
            keyEnc = sealedKey,
            defaultWorkspace = parsed.defaultWorkspace,
        )
        val updated = (_state.value.pairedMachines.filterNot { it.machineId == rec.machineId } + rec).takeLast(8)
        saveMachines(updated, rec.machineId)
        resetSessionCursors()
        resetMachinePersistedSeqState(rec.machineId)
        _state.value = desktopMachineSelection(updated, rec.machineId)
        appendLine("system", "✓ 已配对电脑「${rec.machineName}」（AEAD v2 端到端加密），正在握手…")
        startPollingActive()
        requestStatusFor(rec.machineId)
        return Result.success(rec)
    }

    /** Explicitly clears corrupted paired-machine storage after user confirmation so pairing can resume cleanly. */
    fun resetCorruptedMachinesStorage() {
        ensureHydratedSync()
        synchronized(pollLock) {
            pollJob?.cancel()
            pollJob = null
        }
        prefs.edit().remove(K_MACHINES_JSON).remove(K_ACTIVE_ID).apply()
        machinesLoadFailed = false
        synchronized(seqLock) {
            machineSeqStates.clear()
            seqStateLoadFailed = false
            runCatching { if (seqStateFile.exists()) seqStateFile.delete() }
        }
        resetSessionCursors()
        _state.value = DesktopBridgeUiState()
    }

    private fun resetSessionCursors() {
        sessionId.incrementAndGet()
        synchronized(pollLock) {
            pollJob?.cancel()
            pollJob = null
        }
        receipts.reset()
        lastPcBootId = ""
        lastSeqLan = 0L
        lastSeqRelay = 0L
        lastRelayBootId = ""
        lastHeartbeatMs = 0L
    }

    private fun loadPersistedSeqStates() {
        synchronized(seqLock) {
            if (!seqStateFile.isFile) {
                seqStateLoadFailed = false
                return
            }
            runCatching {
                val plain = seqCipher.decrypt(seqStateFile.readBytes()).toString(Charsets.UTF_8)
                if (plain.isNotBlank()) {
                    val decoded = json.decodeFromString<Map<String, PersistedMachineSeqState>>(plain)
                    machineSeqStates.clear()
                    machineSeqStates.putAll(decoded)
                }
                seqStateLoadFailed = false
            }.onFailure {
                // Fail closed on transient decrypt error so persisted anti-replay / outbound seq are never wiped.
                seqStateLoadFailed = true
            }
        }
    }

    private fun persistSeqStatesLocked() {
        if (seqStateLoadFailed) return
        runCatching {
            val bytes = json.encodeToString(machineSeqStates.toMap()).toByteArray(Charsets.UTF_8)
            val encrypted = seqCipher.encrypt(bytes)
            SolLocalCipher.writeBytesAtomically(seqStateFile, encrypted)
        }
    }

    private fun resetMachinePersistedSeqState(machineId: String) {
        synchronized(seqLock) {
            machineSeqStates[machineId] = PersistedMachineSeqState()
            lastPcBootId = ""
            persistSeqStatesLocked()
        }
    }

    private fun removeMachinePersistedSeqState(machineId: String) {
        synchronized(seqLock) {
            if (machineSeqStates.remove(machineId) != null) {
                persistSeqStatesLocked()
            }
        }
    }

    private fun nextOutboundCmdSeq(machineId: String): Long = synchronized(seqLock) {
        val prev = machineSeqStates[machineId] ?: PersistedMachineSeqState()
        val next = (prev.outboundCmdSeq + 1L).coerceAtLeast(1L)
        machineSeqStates[machineId] = prev.copy(outboundCmdSeq = next)
        persistSeqStatesLocked()
        next
    }

    /**
     * Enforces a persisted 64-slot sliding anti-replay window (`ReplayWindow64State`) per paired machine
     * and authenticated `bootId`. Accepts concurrent out-of-order events within 64 slots, rejects replays,
     * and persists the updated `(inboundHighestSeq, inboundSeenMask, bootWindows)` atomically via [SolLocalCipher].
     */
    private fun acceptAuthenticatedPcEvent(machineId: String, bootId: String, aadSeq: Long?): Boolean = synchronized(seqLock) {
        val seq = aadSeq ?: return@synchronized false
        val cleanBoot = bootId.trim()
        val cur = machineSeqStates[machineId] ?: PersistedMachineSeqState()
        if (cleanBoot.isNotBlank()) {
            val windows = LinkedHashMap(cur.bootWindows)
            val existingWin = windows[cleanBoot] ?: ReplayWindow64State()
            val (accepted, updatedWin) = checkAndAcceptReplayWindow64(existingWin, seq)
            if (!accepted) return@synchronized false
            windows.remove(cleanBoot)
            windows[cleanBoot] = updatedWin
            while (windows.size > MAX_TRACKED_BOOT_IDS) {
                val oldest = windows.keys.firstOrNull { it != cleanBoot } ?: break
                windows.remove(oldest)
            }
            lastPcBootId = cleanBoot
            machineSeqStates[machineId] = cur.copy(
                inboundHighestSeq = updatedWin.highestSeq,
                inboundSeenMask = updatedWin.seenMask,
                lastPcBootId = cleanBoot,
                bootWindows = windows,
            )
            persistSeqStatesLocked()
            return@synchronized true
        }
        val activeWin = ReplayWindow64State(cur.inboundHighestSeq, cur.inboundSeenMask)
        val (accepted, updatedWin) = checkAndAcceptReplayWindow64(activeWin, seq)
        if (!accepted) return@synchronized false
        val windows = LinkedHashMap(cur.bootWindows)
        if (cur.lastPcBootId.isNotBlank()) {
            windows[cur.lastPcBootId] = updatedWin
        }
        machineSeqStates[machineId] = cur.copy(
            inboundHighestSeq = updatedWin.highestSeq,
            inboundSeenMask = updatedWin.seenMask,
            bootWindows = windows,
        )
        persistSeqStatesLocked()
        true
    }

    fun selectMachine(machineId: String) {
        ensureHydratedSync()
        val target = _state.value.pairedMachines.firstOrNull { it.machineId == machineId } ?: return
        prefs.edit().putString(K_ACTIVE_ID, machineId).apply()
        resetSessionCursors()
        synchronized(seqLock) {
            lastPcBootId = machineSeqStates[machineId]?.lastPcBootId.orEmpty()
        }
        _state.update { desktopMachineSelection(it.pairedMachines, machineId) }
        startPollingActive()
        requestStatusFor(target.machineId)
    }

    private fun requestStatusFor(machineId: String) {
        scope.launch {
            sendCommand(buildBridgeCmd(action = "status", cmdIdPrefix = "status"), expectedMachineId = machineId)
        }
    }

    fun removeMachine(machineId: String) {
        ensureHydratedSync()
        val current = _state.value
        val updated = current.pairedMachines.filterNot { it.machineId == machineId }
        if (updated.size == current.pairedMachines.size) return
        val active = current.activeMachine?.machineId == machineId
        val nextId = if (active) updated.firstOrNull()?.machineId.orEmpty() else current.activeMachineId
        saveMachines(updated, nextId)
        if (active) resetSessionCursors()
        removeMachinePersistedSeqState(machineId)
        if (!active) {
            _state.update { it.copy(pairedMachines = updated) }
            return
        }
        _state.value = desktopMachineSelection(updated, nextId)
        if (nextId.isNotEmpty()) {
            synchronized(seqLock) { lastPcBootId = machineSeqStates[nextId]?.lastPcBootId.orEmpty() }
            startPollingActive()
            requestStatusFor(nextId)
        }
    }

    fun selectCli(cli: DesktopCliKind) {
        ensureHydratedSync()
        val active = _state.value.activeMachine ?: return
        val updated = _state.value.pairedMachines.map {
            if (it.machineId == active.machineId) it.copy(preferredCliId = cli.id) else it
        }
        saveMachines(updated, active.machineId)
        _state.update {
            if (it.activeMachine?.machineId == active.machineId) it.copy(selectedCli = cli, pairedMachines = updated) else it
        }
    }

    fun clearConsole() {
        _state.update { it.copy(lines = emptyList()) }
    }

    fun launchPrompt(prompt: String, cli: DesktopCliKind = _state.value.selectedCli, workspace: String = "") {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        val machine = _state.value.activeMachine ?: return
        val owner = app.auth.account.value?.uid
        val session = sessionId.get()
        fun stillSelected() = session == sessionId.get() && app.auth.account.value?.uid == owner &&
            _state.value.activeMachine?.machineId == machine.machineId
        appendLine("user", "[${cli.label}] $clean")
        val args = buildCliRunCommandArgs(cli, clean)
        scope.launch {
            if (!stillSelected()) return@launch
            _state.update { it.copy(busy = true) }
            val ok = sendCommand(
                buildBridgeCmd(
                    action = "run_command",
                    args = args,
                    cwd = workspace.takeIf { it.isNotBlank() },
                    timeoutMs = DEFAULT_RUN_TIMEOUT_MS,
                    cmdIdPrefix = "run",
                ),
                expectedMachineId = machine.machineId,
                expectedOwnerUid = owner,
                allowRelayFallback = false,
            )
            if (!ok && stillSelected()) {
                _state.update { it.copy(online = false, busy = false, transportLabel = "已离线", lastError = "发送失败：电脑未在线或网络不可达") }
                appendLine("stderr", "未能确认送达，请在电脑核对任务状态后再决定是否重发。")
            }
        }
    }

    /** Explicitly confirmed handoff; one transport attempt, no automatic resubmission. */
    suspend fun sendTrackedPrompt(requestId:String, machineId:String, prompt:String, cli:DesktopCliKind, workspace:String):Boolean {
        require(requestId.matches(Regex("handoff_[a-f0-9-]{36}")))
        require(prompt.isNotBlank() && workspace.isNotBlank() && cli != DesktopCliKind.SHELL)
        val owner=app.auth.account.value?.uid.orEmpty()
        val journal=DesktopHandoffJournal(app)
        if(!journal.claim(requestId,machineId,workspace,cli.id,prompt)) return false
        return sendCommand(buildBridgeCmdJson(requestId,"run_command",buildCliRunCommandArgs(cli,prompt),workspace,DEFAULT_RUN_TIMEOUT_MS),
            expectedMachineId=machineId,allowRelayFallback=false,expectedOwnerUid=owner)
    }

    fun sendInterrupt() {
        // The Rust v2 protocol currently exposes status, not a remote signal.
        appendLine("system", "已请求刷新状态。请在电脑终端确认或停止当前任务。")
        refreshStatus()
    }

    fun requestGitDiff(workspace: String = "") {
        val machineId = _state.value.activeMachine?.machineId ?: return
        scope.launch {
            sendCommand(
                buildBridgeCmd(
                    action = "git_diff",
                    cwd = workspace.takeIf { it.isNotBlank() },
                    timeoutMs = DEFAULT_QUERY_TIMEOUT_MS,
                    cmdIdPrefix = "git_diff",
                ),
                expectedMachineId = machineId,
            )
        }
    }

    fun respondApproval(approvalId: String, allow: Boolean) {
        // No approval action in the Rust v2 schema. Keep the pending request visible.
        val pending = _state.value.pendingApproval
        if (pending == null || pending.id != approvalId) return
        val choice = if (allow) "批准" else "拒绝"
        appendLine("system", "当前连接无法提交审批，请在电脑端$choice。")
        refreshStatus()
    }

    fun refreshStatus() {
        _state.value.activeMachine?.let { requestStatusFor(it.machineId) }
    }

    /** Await the authenticated reply for exactly this request, including fast local responses. */
    private suspend fun queryDesktop(
        target: DesktopReviewTarget,
        action: String,
        args: List<String> = emptyList(),
        prefix: String = action,
        waitMs: Long = DEFAULT_QUERY_TIMEOUT_MS + 3_000,
    ): DesktopCommandReceipt? {
        val machineId = target.machine ?: return null
        val session = sessionId.get()
        fun stillSelected(): Boolean = sessionId.get() == session &&
            _state.value.activeMachine?.machineId == machineId && app.auth.account.value?.uid == target.account
        if (!stillSelected()) return null
        val id = "${prefix}_${UUID.randomUUID()}"
        val timeout = if (action == "run_command") DEFAULT_RUN_TIMEOUT_MS else DEFAULT_QUERY_TIMEOUT_MS
        val payload = buildBridgeCmdJson(id, action, args, target.workspace.ifBlank { null }, timeout)
        val reply = receipts.request(machineId, id, waitMs) {
            stillSelected() && sendCommand(
                payload, expectedMachineId = machineId, expectedOwnerUid = target.account,
                allowRelayFallback = action != "run_command" && action != "write_file",
            )
        }
        return reply?.takeIf { stillSelected() }
    }

    internal suspend fun queryGit(target: DesktopReviewTarget, action: String): DesktopCommandReceipt? {
        require(action == "git_status" || action == "git_diff")
        return queryDesktop(target, action)
    }

    suspend fun handleAgentToolCall(
        op: String,
        cli: String,
        prompt: String,
        workspace: String,
        approvalId: String,
        allow: Boolean?,
    ): String = withContext(Dispatchers.IO) {
        initialHydrationDone.await()
        val machine = _state.value.activeMachine
            ?: return@withContext "尚未配对任何电脑。请先在电脑运行 1 行命令启动 Sol 电脑中枢（sol-bridge），然后在手机「远程编程」粘贴配对链接。"
        val target = DesktopReviewTarget(app.auth.account.value?.uid, machine.machineId, workspace.trim())
        val missing = "未收到电脑「${machine.machineName}」本次请求的匹配回执，请核对连接和任务状态。"
        val action = op.lowercase(Locale.US)
        when (action) {
            "status", "ping" -> {
                val reply = queryDesktop(target, "status", prefix = action) ?: return@withContext missing
                "电脑「${machine.machineName}」\n" + reply.summary(1600, "电脑已回应，未提供状态详情。")
            }
            "git_status", "git_diff" -> queryGit(target, action)?.summary(
                32_000, if (action == "git_diff") "当前目录没有未暂存的差异。" else "未发现变更。",
            ) ?: missing
            "run", "run_command" -> {
                if (prompt.isBlank()) return@withContext "ERROR: prompt 不能为空"
                val kind = if (cli.isNotBlank()) DesktopCliKind.fromId(cli) else _state.value.selectedCli
                selectCli(kind)
                appendLine("user", "[${kind.label}] $prompt")
                // Long tasks continue in the terminal. Never attach a previous command's console tail.
                val reply = queryDesktop(target, "run_command", buildCliRunCommandArgs(kind, prompt.trim()),
                    prefix = "run", waitMs = 2_500)
                reply?.summary(1800, "电脑端命令已完成。") ?: "$missing 请查看远程终端，勿重复提交。"
            }
            "list_files" -> queryDesktop(target, action, listOfNotNull(prompt.trim().ifEmpty { null }))
                ?.summary(2400, "目录为空。") ?: missing
            "read_file" -> {
                if (prompt.isBlank()) return@withContext "ERROR: read_file 需要文件路径"
                queryDesktop(target, action, listOf(prompt.trim()))?.summary(3200, "文件为空。") ?: missing
            }
            "write_file" -> {
                val sep = prompt.indexOf('\n')
                if (sep <= 0) return@withContext "ERROR: write_file 需要第一行为相对路径、其余行为内容"
                val path = prompt.substring(0, sep).trim()
                if (path.isBlank()) return@withContext "ERROR: write_file 文件路径不能为空"
                queryDesktop(target, action, listOf(path, prompt.substring(sep + 1)))
                    ?.summary(1200, "电脑已确认写入。") ?: "$missing 请先核对文件，勿重复提交。"
            }
            "search_files" -> {
                if (prompt.isBlank()) return@withContext "ERROR: search_files 搜索关键词不能为空"
                val args = listOf("rg", "--line-number", "--max-count", "50", "--", prompt.trim(), ".")
                val reply = queryDesktop(target, "run_command", args, prefix = action) ?: return@withContext missing
                if (reply.exitCode == 1 && reply.stderr.isBlank()) "未找到匹配项。"
                else reply.summary(2400, "未找到匹配项。")
            }
            "approve" -> {
                val id = approvalId.ifBlank { _state.value.pendingApproval?.id.orEmpty() }
                respondApproval(id, allow ?: true)
                "当前连接不支持远程审批，请在电脑端处理。"
            }
            "interrupt" -> {
                sendInterrupt()
                "已请求刷新状态，当前连接无法确认中断。请在电脑终端处理。"
            }
            "logs" -> {
                val tail = _state.value.lines.takeLast(14).joinToString("\n") { "[${it.stream}] ${it.text}" }
                tail.ifBlank { "当前暂无终端输出记录。" }
            }
            else -> "不支持的 desktop_cli 操作：$op"
        }
    }

    private fun startPollingActive() {
        synchronized(pollLock) {
            pollJob?.cancel()
            val machine = _state.value.activeMachine ?: run {
                pollJob = null
                return
            }
            val session = sessionId.get()
            pollJob = scope.launch {
            var backoffMs = 500L
            var consecutiveFailures = 0
            var lastStatusPingMs = 0L
            while (isActive) {
                val cur = _state.value.activeMachine ?: break
                if (cur.machineId != machine.machineId || session != sessionId.get()) break
                val rawKey = unsealKey(cur.keyEnc)
                val secret32 = decodeSecret32(rawKey)
                if (secret32 == null) {
                    _state.update { it.copy(online = false, transportLabel = "密钥异常", lastError = "本地密钥读取失败，请重新配对") }
                    break
                }
                val roomAuthMac = deriveRoomAuthMac(secret32, cur.roomId)
                val polledLan = if (cur.lanUrl.isNotBlank()) {
                    pollLanEndpoint(
                        session = session,
                        machineId = cur.machineId,
                        lanBaseUrl = cur.lanUrl,
                        rawKey = rawKey,
                        secret32 = secret32,
                        roomId = cur.roomId,
                        roomAuthMac = roomAuthMac,
                    )
                } else false

                if (!isActive || session != sessionId.get()) break
                val polledRelay = if (!polledLan && cur.relayUrl.isNotBlank()) {
                    pollRelayEndpoint(
                        session = session,
                        machineId = cur.machineId,
                        relayBaseUrl = cur.relayUrl,
                        rawKey = rawKey,
                        secret32 = secret32,
                        roomId = cur.roomId,
                        roomAuthMac = roomAuthMac,
                    )
                } else false

                if (!isActive || session != sessionId.get()) break
                val nowMs = System.currentTimeMillis()
                if (polledLan) {
                    // Direct LAN /events HTTP 200 proves PC bridge process is alive right now!
                    lastHeartbeatMs = nowMs
                    consecutiveFailures = 0
                    backoffMs = 500L
                    _state.update { it.copy(online = true, transportLabel = "局域网直连", lastError = null) }
                    delay(900L)
                } else if (polledRelay) {
                    consecutiveFailures = 0
                    backoffMs = 500L
                    // Cloud relay being reachable does NOT prove PC is still powered on!
                    // Periodically ping PC via BridgeAction::Status and mark offline if no real PC event arrived within 45s.
                    if (nowMs - lastHeartbeatMs > 25_000L && nowMs - lastStatusPingMs > 20_000L) {
                        lastStatusPingMs = nowMs
                        runCatching { sendCommand(buildBridgeCmd(action = "status", cmdIdPrefix = "ping"),
                            expectedMachineId = machine.machineId) }
                    }
                    if (lastHeartbeatMs > 0L && nowMs - lastHeartbeatMs > 45_000L && _state.value.online) {
                        _state.update {
                            it.copy(
                                online = false,
                                busy = false,
                                transportLabel = "电脑已离线",
                                lastError = "超过 45 秒未收到电脑心跳，请确认电脑端 sol-bridge 仍在运行",
                            )
                        }
                    }
                    delay(350L)
                } else {
                    // Exponential backoff (500ms -> 10s cap) on failure / 5xx — ZERO 0ms CPU spin!
                    consecutiveFailures++
                    if (consecutiveFailures >= 2) {
                        _state.update {
                            it.copy(
                                online = false,
                                transportLabel = "连接中断",
                                lastError = "无法连接局域网或中继服务，将在 ${backoffMs / 1000.0}s 后自动重连",
                            )
                        }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
                }
            }
        }
        }
    }

    private fun buildPinnedClient(base: OkHttpClient, expectedHost: String, addrs: List<InetAddress>): OkHttpClient =
        base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        if (hostname.equals(expectedHost, ignoreCase = true)) {
                            addrs
                        } else {
                            throw java.net.UnknownHostException("Unexpected bridge redirect/host: $hostname")
                        }
                },
            )
            .build()

    private fun pollLanEndpoint(
        session: Long,
        machineId: String,
        lanBaseUrl: String,
        rawKey: String,
        secret32: ByteArray,
        roomId: String,
        roomAuthMac: String,
    ): Boolean {
        val validated = SolExternalApiBridge.validatePrivateLanUrl(lanBaseUrl) ?: return false
        val (baseHttpUrl, addrs) = validated
        val cleanBase = baseHttpUrl.toString().trimEnd('/')
        val url = "$cleanBase/events?room=${enc(roomId)}&since=$lastSeqLan"
        val client = buildPinnedClient(fastClient, baseHttpUrl.host, addrs)
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", roomAuthMac)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (session != sessionId.get()) return false
                if (!resp.isSuccessful) {
                    _state.update { it.copy(lastError = "局域网直连 返回 HTTP ${resp.code}") }
                    return false
                }
                val body = resp.body?.string().orEmpty()
                if (session != sessionId.get()) return false
                val obj = json.parseToJsonElement(body) as? JsonObject ?: return false
                val serverSeq = ((obj["current_seq"] ?: obj["currentSeq"]) as? JsonPrimitive)?.longOrNull
                val bootId = ((obj["boot_id"] ?: obj["bootId"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (bootId.isNotBlank() && lastPcBootId.isNotBlank() && bootId != lastPcBootId) {
                    lastSeqLan = 0L
                }
                if (serverSeq != null && serverSeq < lastSeqLan) {
                    lastSeqLan = 0L
                }
                val items = (obj["items"] as? JsonArray).orEmpty()
                for (el in items) {
                    if (session != sessionId.get()) return false
                    val item = el as? JsonObject ?: continue
                    val itemSeq = (item["seq"] as? JsonPrimitive)?.longOrNull ?: 0L
                    if (itemSeq > lastSeqLan) lastSeqLan = itemSeq
                    processIncomingEnvelopeItem(
                        machineId = machineId,
                        item = item,
                        secret32 = secret32,
                        rawKey = rawKey,
                        roomId = roomId,
                        transportLabel = "局域网直连",
                    )
                }
                true
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
        }.getOrDefault(false)
    }

    private fun pollRelayEndpoint(
        session: Long,
        machineId: String,
        relayBaseUrl: String,
        rawKey: String,
        secret32: ByteArray,
        roomId: String,
        roomAuthMac: String,
    ): Boolean {
        val validated = SolExternalApiBridge.validateSafeOutboundUrl(relayBaseUrl, allowLoopback = false)
        if (validated == null) {
            _state.update { it.copy(lastError = "中继地址未通过 SSRF 安全策略校验（仅允许公网 HTTPS）") }
            return false
        }
        val (baseHttpUrl, addrs) = validated
        val cleanBase = baseHttpUrl.toString().trimEnd('/')
        val url = "$cleanBase/poll?room_id=${enc(roomId)}&after_seq=$lastSeqRelay&dir=$DIR_DESKTOP_TO_MOBILE&wait=18"
        val client = buildPinnedClient(pollClient, baseHttpUrl.host, addrs)
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("X-Room-Auth", roomAuthMac)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (session != sessionId.get()) return false
                if (!resp.isSuccessful) {
                    val hint = if (resp.code == 401) "中继鉴权失败（room_auth_mac 不匹配，请重新配对）" else "E2EE 加密中继 返回 HTTP ${resp.code}"
                    _state.update { it.copy(lastError = hint) }
                    return false
                }
                val body = resp.body?.string().orEmpty()
                if (session != sessionId.get()) return false
                val obj = json.parseToJsonElement(body) as? JsonObject ?: return false
                if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull == false) return false

                // Detect relay restart via boot_id change or current_seq regression and resync cursor cleanly!
                val relayBootId = ((obj["boot_id"] ?: obj["bootId"]) as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                val serverSeq = ((obj["current_seq"] ?: obj["currentSeq"]) as? JsonPrimitive)?.longOrNull
                var bootIdChanged = false
                if (relayBootId.isNotBlank()) {
                    if (lastRelayBootId.isNotBlank() && relayBootId != lastRelayBootId) {
                        bootIdChanged = true
                        lastRelayBootId = relayBootId
                        lastSeqRelay = 0L
                    } else if (lastRelayBootId.isBlank()) {
                        lastRelayBootId = relayBootId
                    }
                }
                var seqRegressed = false
                if (serverSeq != null && serverSeq < lastSeqRelay) {
                    seqRegressed = true
                    lastSeqRelay = 0L
                }

                val items = (obj["items"] as? JsonArray).orEmpty()
                for (el in items) {
                    if (session != sessionId.get()) return false
                    val item = el as? JsonObject ?: continue
                    processIncomingEnvelopeItem(
                        machineId = machineId,
                        item = item,
                        secret32 = secret32,
                        rawKey = rawKey,
                        roomId = roomId,
                        transportLabel = DESKTOP_RELAY,
                    )
                }

                // Advance relay cursor using server's monotonic `current_seq` (unless we just reset for resync!).
                if (!bootIdChanged && !seqRegressed) {
                    if (serverSeq != null && serverSeq > lastSeqRelay) {
                        lastSeqRelay = serverSeq
                    }
                }
                true
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
        }.getOrDefault(false)
    }

    /**
     * Strictly opens AEAD v2 envelopes ONLY. Unconditionally rejects v1 downgrade envelopes
     * and wrong-direction reflection envelopes (`mobile_to_desktop` / `phone2pc`).
     */
    private fun processIncomingEnvelopeItem(
        machineId: String,
        item: JsonObject,
        secret32: ByteArray,
        rawKey: String,
        roomId: String,
        transportLabel: String,
    ) {
        val opened: Triple<String, Long, String> = runCatching {
            when {
                // Standard Rust `sol-proto` RelayEnvelopeV2 JSON object directly in `items[]`
                item.containsKey("nonce_b64") && item.containsKey("ct_b64") -> {
                    openRelayEnvelopeV2(
                        secret32 = secret32,
                        expectedRoomId = roomId,
                        expectedDir = DIR_DESKTOP_TO_MOBILE,
                        envObj = item,
                    )
                }
                // Wrapped RelayEnvelopeV2 JSON object under `"envelope": { ... }`
                item["envelope"] is JsonObject -> {
                    openRelayEnvelopeV2(
                        secret32 = secret32,
                        expectedRoomId = roomId,
                        expectedDir = DIR_DESKTOP_TO_MOBILE,
                        envObj = item["envelope"] as JsonObject,
                    )
                }
                // 5-part AEAD v2 string `"v2.pc2phone.<seq>.<iv>.<ct>"` (strictly NO v1 2-part fallback!)
                item["envelope"] is JsonPrimitive -> {
                    val envStr = (item["envelope"] as JsonPrimitive).contentOrNull.orEmpty()
                    val (seq, plain) = decryptEnvelopeV2StringStrict(
                        envelope = envStr,
                        keyBase64Url = rawKey,
                        roomId = roomId,
                        expectedDir = "pc2phone",
                    )
                    Triple("", seq, plain)
                }
                else -> return
            }
        }.getOrNull() ?: return

        val (envBootId, aadSeq, plain) = opened
        val evObj = runCatching { json.parseToJsonElement(plain) as? JsonObject }.getOrNull() ?: return
        val payloadBootId = ((evObj["boot_id"] ?: evObj["bootId"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
        val effectiveBootId = envBootId.ifBlank { payloadBootId }
        if (!acceptAuthenticatedPcEvent(machineId, effectiveBootId, aadSeq)) {
            return // Reject duplicate/replayed desktop_to_mobile event outside/seen in 64-slot window
        }
        lastHeartbeatMs = System.currentTimeMillis()
        val requestId=(evObj["cmd_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if(requestId.startsWith("handoff_") && evObj.containsKey("ok")) runCatching {
            DesktopHandoffJournal(app).receipt(requestId,machineId,
                (evObj["ok"] as? JsonPrimitive)?.booleanOrNull==true,
                (evObj["exit_code"] as? JsonPrimitive)?.intOrNull,
                (evObj["stdout"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (evObj["stderr"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                (evObj["truncated"] as? JsonPrimitive)?.booleanOrNull==true)
        }
        if (machineId != _state.value.activeMachine?.machineId) return
        ingestEvent(evObj, transportLabel)
        if (requestId.isNotBlank() && evObj.containsKey("ok")) {
            receipts.deliver(machineId, DesktopCommandReceipt(
                commandId = requestId,
                ok = (evObj["ok"] as? JsonPrimitive)?.booleanOrNull == true,
                exitCode = (evObj["exit_code"] as? JsonPrimitive)?.intOrNull,
                stdout = (evObj["stdout"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                stderr = (evObj["stderr"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                truncated = (evObj["truncated"] as? JsonPrimitive)?.booleanOrNull == true,
            ))
        }
    }

    private suspend fun sendCommand(payload: JsonObject, expectedMachineId:String? = null, allowRelayFallback:Boolean = true, expectedOwnerUid:String? = null): Boolean = withContext(Dispatchers.IO) {
        initialHydrationDone.await()
        val session = sessionId.get()
        val cur = _state.value.activeMachine ?: return@withContext false
        fun stillSelected() = session == sessionId.get() && _state.value.activeMachine?.machineId == cur.machineId &&
            (expectedOwnerUid == null || app.auth.account.value?.uid == expectedOwnerUid)
        if(expectedMachineId!=null && cur.machineId!=expectedMachineId) return@withContext false
        if(expectedOwnerUid!=null && app.auth.account.value?.uid!=expectedOwnerUid) return@withContext false
        val commandClient=if(allowRelayFallback) fastClient else fastClient.newBuilder().retryOnConnectionFailure(false).followRedirects(false).build()
        val rawKey = unsealKey(cur.keyEnc)
        val secret32 = decodeSecret32(rawKey)
        if (secret32 == null) {
            _state.update { it.copy(lastError = "本地配对密钥不可用，请重新配对") }
            return@withContext false
        }
        val cmdSeq = nextOutboundCmdSeq(cur.machineId)
        val roomAuthMac = deriveRoomAuthMac(secret32, cur.roomId)
        val plaintext = payload.toString()
        val envV2Obj = sealRelayEnvelopeV2(
            secret32 = secret32,
            roomId = cur.roomId,
            dir = DIR_MOBILE_TO_DESKTOP,
            seq = cmdSeq,
            bootId = mobileBootId,
            tsMs = System.currentTimeMillis(),
            plaintextUtf8 = plaintext,
            rng = cryptoRng,
        )

        // Try zero-latency LAN direct first (validated strictly as private RFC1918/loopback)
        val relayOnly = !allowRelayFallback && _state.value.hasActiveRelay(cur.machineId)
        if (!relayOnly && cur.lanUrl.isNotBlank()) {
            val validatedLan = SolExternalApiBridge.validatePrivateLanUrl(cur.lanUrl)
            if (validatedLan != null) {
                val (lanHttpUrl, lanAddrs) = validatedLan
                val lanClient = buildPinnedClient(commandClient, lanHttpUrl.host, lanAddrs)
                val lanBody = buildJsonObject {
                    put("room_id", cur.roomId)
                    put("room", cur.roomId)
                    put("room_auth_mac", roomAuthMac)
                    put("envelope", envV2Obj)
                }.toString().toRequestBody(JSON_MEDIA)
                if (!stillSelected()) return@withContext false
                val lanOk = runCatching {
                    val req = Request.Builder()
                        .url("${lanHttpUrl.toString().trimEnd('/')}/cmd")
                        .header("X-Room-Auth", roomAuthMac)
                        .post(lanBody)
                        .build()
                    lanClient.newCall(req).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                if (!stillSelected()) return@withContext false
                if (lanOk) {
                    lastHeartbeatMs = System.currentTimeMillis()
                    _state.update { it.copy(online = true, transportLabel = "局域网直连", lastError = null) }
                    return@withContext true
                }
                if(!allowRelayFallback) return@withContext false
            }
        }

        // Fallback seamlessly to SSRF-validated, room_auth_mac-authenticated AEAD v2 cloud relay
        if (cur.relayUrl.isNotBlank()) {
            val validatedRelay = SolExternalApiBridge.validateSafeOutboundUrl(cur.relayUrl, allowLoopback = false)
            if (validatedRelay == null) {
                _state.update { it.copy(online = false, lastError = "中继地址未通过 SSRF 安全策略校验（仅允许公网 HTTPS）") }
                return@withContext false
            }
            val (relayHttpUrl, relayAddrs) = validatedRelay
            val relayClient = buildPinnedClient(commandClient, relayHttpUrl.host, relayAddrs)
            val relayBody = buildJsonObject {
                put("room_id", cur.roomId)
                put("room_auth_mac", roomAuthMac)
                put("envelope", envV2Obj)
            }.toString().toRequestBody(JSON_MEDIA)
            if (!stillSelected()) return@withContext false
            val relayOk = runCatching {
                val req = Request.Builder()
                    .url("${relayHttpUrl.toString().trimEnd('/')}/push")
                    .header("X-Room-Auth", roomAuthMac)
                    .post(relayBody)
                    .build()
                relayClient.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (!stillSelected()) return@withContext false
            if (relayOk) {
                _state.update { it.copy(transportLabel = DESKTOP_RELAY, lastError = null) }
                return@withContext true
            }
        }
        _state.update { it.copy(online = false, lastError = "指令发送失败：局域网和中继均不可达") }
        false
    }

    private fun decryptEnvelopeV2StringStrict(
        envelope: String,
        keyBase64Url: String,
        roomId: String,
        expectedDir: String,
    ): Pair<Long, String> {
        val parts = envelope.trim().split('.')
        require(parts.size == 5 && parts[0] == "v2") { "Legacy v1 or malformed envelope rejected (AEAD v2 required)" }
        val dir = parts[1]
        require(dir == expectedDir) { "Envelope direction reflection rejected: $dir != $expectedDir" }
        val seq = parts[2].toLongOrNull()?.takeIf { it > 0L } ?: error("Invalid envelope sequence")
        val flags = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        val keyBytes = Base64.decode(keyBase64Url.trim(), flags)
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = Base64.decode(parts[3], flags)
        val ctWithTag = Base64.decode(parts[4], flags)
        require(iv.size == 12) { "Invalid GCM IV length" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$roomId|$dir|$seq".toByteArray(Charsets.UTF_8))
        return seq to String(cipher.doFinal(ctWithTag), Charsets.UTF_8)
    }

    private fun ingestEvent(ev: JsonObject, transportLabel: String) {
        val type = (ev["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        when (type) {
            "status" -> {
                val clis = (ev["installedClis"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                val cwd = (ev["cwd"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val platform = (ev["platform"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val busy = (ev["busy"] as? JsonPrimitive)?.booleanOrNull == true
                _state.update { cur ->
                    val effectiveClis = if (clis.isNotEmpty()) clis else cur.installedClis
                    val nextSelected = if (effectiveClis.isNotEmpty() && cur.selectedCli.id !in effectiveClis) {
                        DesktopCliKind.fromId(effectiveClis.first())
                    } else {
                        cur.selectedCli
                    }
                    cur.copy(
                        online = true,
                        transportLabel = transportLabel,
                        busy = busy,
                        platform = platform.ifBlank { cur.platform },
                        cwd = cwd.ifBlank { cur.cwd },
                        installedClis = effectiveClis,
                        selectedCli = nextSelected,
                        lastError = null,
                    )
                }
            }
            "run_started" -> {
                val runId = (ev["runId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val cli = (ev["cli"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val cwd = (ev["cwd"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                _state.update { it.copy(online = true, busy = true, activeRunId = runId, cwd = cwd.ifBlank { it.cwd }) }
                appendLine("system", "▶ 电脑端 ${DesktopCliKind.fromId(cli).label} 已启动执行…")
                app.starPet.setMood(ai.sol.next.pet.StarPetMood.WORKING, "正在和电脑协同写代码…")
            }
            "output" -> {
                val stream = (ev["stream"] as? JsonPrimitive)?.contentOrNull ?: "stdout"
                val text = (ev["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (text.isNotBlank()) appendLine(stream, text)
            }
            "approval_needed" -> {
                val apr = PendingCliApproval(
                    id = (ev["id"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    runId = (ev["runId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    cliId = (ev["cli"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    prompt = (ev["prompt"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                )
                _state.update { it.copy(pendingApproval = apr) }
                appendLine("system", "⚠ 电脑等待审批：${apr.prompt.take(120)}")
                app.starPet.setMood(ai.sol.next.pet.StarPetMood.WAITING, "电脑 CLI 等你审批确认哟")
                postRemoteNotification(
                    id = NOTIF_APPROVAL,
                    title = "电脑编程助手请求审批",
                    body = apr.prompt.take(110).ifBlank { "点击查看并决定是否允许继续执行" },
                )
            }
            "approval_resolved" -> {
                _state.update { it.copy(pendingApproval = null) }
            }
            "run_finished" -> {
                val code = (ev["exitCode"] as? JsonPrimitive)?.intOrNull ?: 0
                val summary = (ev["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                _state.update { it.copy(busy = false, pendingApproval = null) }
                appendLine("system", if (code == 0) "✓ $summary" else "✕ $summary")
                app.starPet.onTaskCompleted(success = code == 0, summary = summary.ifBlank { "电脑编程任务完成" })
                if (!app.session.appInForeground.value) {
                    postRemoteNotification(
                        id = NOTIF_DONE,
                        title = if (code == 0) "电脑编程任务已完成 ✓" else "电脑编程任务已结束",
                        body = summary.ifBlank { "点击查看代码输出与 Git 变更" },
                    )
                }
            }
            "git_report" -> {
                val status = (ev["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val diff = (ev["diff"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val log = (ev["log"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val text = buildString {
                    if (status.isNotBlank()) appendLine("【Git 状态】\n$status")
                    if (diff.isNotBlank()) appendLine("\n【变更统计】\n$diff")
                    if (log.isNotBlank()) appendLine("\n【最近提交】\n$log")
                }.trim()
                _state.update { it.copy(gitSummary = text) }
                if (text.isNotBlank()) appendLine("git", text)
            }
            else -> {
                // Native Rust `sol-bridge` typed BridgeEvent (`cmd_id`, `ok`, `exit_code`, `stdout`, `stderr`, `truncated`)
                if (ev.containsKey("cmd_id") && ev.containsKey("ok")) {
                    val cmdId = (ev["cmd_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val ok = (ev["ok"] as? JsonPrimitive)?.booleanOrNull == true
                    val stdout = (ev["stdout"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val stderr = (ev["stderr"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val isStatusReply = cmdId.startsWith("status_") || cmdId.startsWith("ping_")
                    val isGitReply = cmdId.startsWith("git_")
                    if (isStatusReply && ok && stdout.trimStart().startsWith("{")) {
                        val stObj = runCatching { json.parseToJsonElement(stdout) as? JsonObject }.getOrNull()
                        val cwdVal = (stObj?.get("cwd") as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val osVal = (stObj?.get("os") as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val archVal = (stObj?.get("arch") as? JsonPrimitive)?.contentOrNull.orEmpty()
                        val plat = listOf(osVal, archVal).filter { it.isNotBlank() }.joinToString("/")
                        _state.update { cur ->
                            cur.copy(
                                online = true,
                                transportLabel = transportLabel,
                                cwd = cwdVal.ifBlank { cur.cwd },
                                platform = plat.ifBlank { cur.platform },
                                lastError = null,
                            )
                        }
                        if (cmdId.startsWith("ping_")) return
                    } else {
                        _state.update {
                            val finished = cmdId.startsWith("run_") || cmdId.startsWith("handoff_")
                            it.copy(online = true, busy = it.busy && !finished, transportLabel = transportLabel, lastError = null)
                        }
                    }
                    if (isGitReply && ok) {
                        val summary = stdout.trimEnd().ifBlank { "(本次 Git 查询没有输出)" }
                        _state.update { it.copy(gitSummary = summary) }
                        appendLine("git", summary)
                        return
                    }
                    if (!isStatusReply) {
                        if (stdout.isNotBlank()) appendLine("stdout", stdout)
                        if (stderr.isNotBlank()) appendLine("stderr", stderr)
                        if (stdout.isBlank() && stderr.isBlank()) {
                            val exitCode = (ev["exit_code"] as? JsonPrimitive)?.intOrNull ?: if (ok) 0 else 1
                            appendLine("system", if (ok) "✓ 电脑端命令已完成（exit=$exitCode）" else "✕ 电脑端命令失败（exit=$exitCode）")
                        }
                    }
                }
            }
        }
    }

    private fun appendLine(stream: String, text: String) {
        val item = DesktopConsoleLine(lineCounter.incrementAndGet(), stream, text)
        _state.update { cur -> cur.copy(lines = (cur.lines + item).takeLast(140)) }
    }

    private fun postRemoteNotification(id: Int, title: String, body: String) {
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "电脑远程编程通知", NotificationManager.IMPORTANCE_HIGH),
                )
            }
            val intent = Intent(app, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(SolCanvasActivity.EXTRA_OPEN_DESKTOP_CLI, true)
            }
            val pi = PendingIntent.getActivity(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notif = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(id, notif)
        }
    }

    // ---- Android KeyStore AES-256-GCM Secret Storage ----
    private fun loadMachines(): List<PairedDesktopRecord> {
        val raw = prefs.getString(K_MACHINES_JSON, "").orEmpty()
        if (raw.isBlank()) {
            machinesLoadFailed = false
            return emptyList()
        }
        return runCatching {
            val parsed = json.decodeFromString<List<PairedDesktopRecord>>(raw)
            machinesLoadFailed = false
            parsed
        }.getOrElse {
            // Preserve persisted JSON intact on transient decode failure instead of overwriting with empty list.
            machinesLoadFailed = true
            emptyList()
        }
    }

    private fun saveMachines(list: List<PairedDesktopRecord>, activeId: String) {
        if (machinesLoadFailed) return
        prefs.edit()
            .putString(K_MACHINES_JSON, json.encodeToString(list))
            .putString(K_ACTIVE_ID, activeId)
            .apply()
    }

    private fun getOrCreateKeystoreKey(): SecretKey = synchronized(keystoreLock) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        gen.generateKey()
    }

    private fun sealKeyStrict(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        val sealed = "${Base64.encodeToString(c.iv, Base64.NO_WRAP)}.${Base64.encodeToString(ct, Base64.NO_WRAP)}"
        check(sealed.contains('.') && ct.isNotEmpty()) { "Keystore returned empty ciphertext" }
        return sealed
    }

    private fun unsealKey(sealed: String): String = runCatching {
        val parts = sealed.split('.')
        if (parts.size != 2) return ""
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct), Charsets.UTF_8)
    }.getOrDefault("")

    private fun buildBridgeCmd(
        action: String,
        args: List<String> = emptyList(),
        cwd: String? = null,
        timeoutMs: Long? = null,
        cmdIdPrefix: String = action,
    ): JsonObject = buildBridgeCmdJson(
        cmdId = "${cmdIdPrefix}_${System.currentTimeMillis()}_${cmdIdCounter.incrementAndGet()}",
        action = action,
        args = args,
        cwd = cwd,
        timeoutMs = timeoutMs,
    )

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    data class ParsedPairingV2(
        val machineId: String,
        val machineName: String,
        val relayUrl: String,
        val lanUrl: String,
        val roomId: String,
        val keyBase64Url: String,
        val defaultWorkspace: String = "",
    )

    companion object {
        private val keystoreLock = Any()
        private const val PREFS = "sol_desktop_bridge_v1"
        private const val K_MACHINES_JSON = "machines_json"
        private const val K_ACTIVE_ID = "active_id"
        private const val KEY_ALIAS = "sol_next_desktop_bridge_aes_v1"
        private const val SEQ_CIPHER_ALIAS = "sol_next_desktop_bridge_seq_v1"
        private const val CHANNEL_ID = "sol_desktop_cli_alerts"
        private const val NOTIF_APPROVAL = 9521
        private const val NOTIF_DONE = 9522
        private const val MAX_TRACKED_BOOT_IDS = 32
        private const val DEFAULT_QUERY_TIMEOUT_MS = 15_000L
        private const val DEFAULT_RUN_TIMEOUT_MS = 180_000L
        private const val PROTOCOL_VERSION_V2 = 2
        const val DIR_MOBILE_TO_DESKTOP = "mobile_to_desktop"
        const val DIR_DESKTOP_TO_MOBILE = "desktop_to_mobile"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val ROOM_ID_REGEX = Regex("^[A-Za-z0-9._-]{3,80}$")

        /**
         * Builds a typed Rust `sol-bridge` [`BridgeCmd`] JSON object (`cmd_id`, `action`, `args`, `cwd`, `timeout_ms`)
         * matching `rust/sol-bridge/src/protocol.rs` `BridgeAction` (`#[serde(rename_all = "snake_case")]`).
         */
        fun buildBridgeCmdJson(
            cmdId: String,
            action: String,
            args: List<String> = emptyList(),
            cwd: String? = null,
            timeoutMs: Long? = null,
        ): JsonObject {
            val normalizedAction = when (action.trim().lowercase(Locale.US)) {
                "status", "ping" -> "status"
                "git_status" -> "git_status"
                "git_diff" -> "git_diff"
                "list_files" -> "list_files"
                "read_file" -> "read_file"
                "write_file" -> "write_file"
                "run", "run_command", "search_files" -> "run_command"
                else -> "status"
            }
            return buildJsonObject {
                put("cmd_id", cmdId.trim().take(128).ifEmpty { "cmd_${System.currentTimeMillis()}" })
                put("action", normalizedAction)
                put("args", buildJsonArray { args.forEach { add(JsonPrimitive(it)) } })
                cwd?.trim()?.takeIf { it.isNotEmpty() }?.let { put("cwd", it) }
                timeoutMs?.takeIf { it > 0L }?.let { put("timeout_ms", it) }
            }
        }

        /** Maps a [DesktopCliKind] + prompt into `BridgeAction::RunCommand` argv (`args[0]` = executable). */
        internal fun buildCliRunCommandArgs(cli: DesktopCliKind, prompt: String): List<String> = when (cli) {
            DesktopCliKind.CLAUDE_CODE -> listOf("claude", "-p", prompt)
            DesktopCliKind.CODEX -> listOf("codex", "exec", prompt)
            DesktopCliKind.GEMINI_CLI -> listOf("gemini", "-p", prompt)
            DesktopCliKind.OPENCODE -> listOf("opencode", "run", prompt)
            DesktopCliKind.AIDER -> listOf("aider", "--yes-always", "--message", prompt)
            DesktopCliKind.CURSOR_CLI -> listOf("cursor-agent", "-p", prompt)
            DesktopCliKind.QWEN_CODE -> listOf("qwen", "-p", prompt)
            DesktopCliKind.SHELL -> listOf("sh", "-c", prompt)
        }

        /** Pure 64-slot sliding anti-replay window matching Rust `sol_proto::ReplayWindow64`. */
        internal fun checkAndAcceptReplayWindow64(
            current: ReplayWindow64State,
            seq: Long,
        ): Pair<Boolean, ReplayWindow64State> {
            if (seq <= 0L) return false to current
            if (current.highestSeq <= 0L) {
                return true to ReplayWindow64State(highestSeq = seq, seenMask = 1L)
            }
            if (seq > current.highestSeq) {
                val shift = seq - current.highestSeq
                val nextMask = if (shift >= 64L) 1L else (current.seenMask shl shift.toInt()) or 1L
                return true to ReplayWindow64State(highestSeq = seq, seenMask = nextMask)
            }
            val diff = current.highestSeq - seq
            if (diff >= 64L) return false to current
            val bit = 1L shl diff.toInt()
            if ((current.seenMask and bit) != 0L) return false to current
            return true to current.copy(seenMask = current.seenMask or bit)
        }

        /**
         * Parses and validates a v2 pairing URI (`solbridge://v2?relay=...&room=...&secret_hex=...` or `key=...`).
         * Rejects v1 downgrade links, invalid room IDs, invalid secrets, and SSRF relay/LAN URLs
         * without performing blocking DNS on the caller thread (full DNS SSRF validation + pinning runs on IO).
         */
        fun parsePairingUriV2(rawUri: String): Result<ParsedPairingV2> {
            val clean = rawUri.trim()
            if (clean.isEmpty()) {
                return Result.failure(IllegalArgumentException("配对链接不能为空"))
            }
            val uri = runCatching { URI(clean) }.getOrNull()
                ?: return Result.failure(IllegalArgumentException("配对链接格式不正确"))
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme != "solbridge") {
                return Result.failure(IllegalArgumentException("不支持的配对协议「$scheme」，仅支持 solbridge://v2?..."))
            }
            val versionHost = uri.host?.lowercase(Locale.US).orEmpty()
            if (versionHost != "v2") {
                return Result.failure(
                    IllegalArgumentException("已拒绝不安全的 $versionHost 配对链接（禁止降级到 v1），请使用 solbridge://v2?... 链接"),
                )
            }
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val roomId = (params["room"] ?: params["room_id"]).orEmpty().trim()
            if (!ROOM_ID_REGEX.matches(roomId) || roomId.contains("..")) {
                return Result.failure(IllegalArgumentException("房间号 room 无效（需 3-80 位字母/数字/._-）"))
            }
            val relayRaw = params["relay"].orEmpty().trim().trimEnd('/')
            val lanRaw = params["lan"].orEmpty().trim().trimEnd('/')
            if (relayRaw.isBlank() && lanRaw.isBlank()) {
                return Result.failure(IllegalArgumentException("配对链接缺少 relay 或 lan 地址"))
            }
            if (relayRaw.isNotBlank() && !isRelayUrlSyntaxSafe(relayRaw)) {
                return Result.failure(IllegalArgumentException("中继地址被安全策略拒绝：必须为公网 HTTPS 地址且不得指向内网或元数据服务"))
            }
            if (lanRaw.isNotBlank() && !isLanUrlSyntaxSafe(lanRaw)) {
                return Result.failure(IllegalArgumentException("局域网地址格式不安全或指向受限地址"))
            }
            val secretHex = (params["secret_hex"] ?: params["secret"]).orEmpty().trim()
            val secretB64 = params["key"].orEmpty().trim()
            val secretBytes = when {
                secretHex.isNotEmpty() -> decodeHex32(secretHex)
                    ?: return Result.failure(IllegalArgumentException("secret_hex 必须为 64 位十六进制（32 字节密钥）"))
                secretB64.isNotEmpty() -> decodeSecret32(secretB64)
                    ?: return Result.failure(IllegalArgumentException("key 必须为 32 字节 Base64URL 密钥"))
                else -> return Result.failure(IllegalArgumentException("配对链接缺少 secret_hex 或 key 参数"))
            }
            val canonicalB64Url = Base64.encodeToString(secretBytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val machineName = params["name"].orEmpty().trim().ifBlank { "我的电脑" }
            val defaultWorkspace = params["cwd"].orEmpty().trim()
            val machineId = params["id"].orEmpty().trim().ifBlank { "pc_${roomId.take(8)}" }
            return Result.success(
                ParsedPairingV2(
                    machineId = machineId,
                    machineName = machineName,
                    relayUrl = relayRaw,
                    lanUrl = lanRaw,
                    roomId = roomId,
                    keyBase64Url = canonicalB64Url,
                    defaultWorkspace = defaultWorkspace,
                ),
            )
        }

        /** Pure syntax + literal-IP SSRF pre-check (Main-thread safe; full DNS check + pinning runs on IO). */
        fun isRelayUrlSyntaxSafe(rawUrl: String): Boolean {
            val parsed = runCatching { rawUrl.trim().toHttpUrlOrNull() }.getOrNull() ?: return false
            if (!parsed.scheme.equals("https", ignoreCase = true)) return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            val host = parsed.host.trim().lowercase(Locale.US).trimEnd('.')
            if (host.isEmpty()) return false
            if (SolExternalApiBridge.isLoopbackAddress(host) ||
                host.endsWith(".localhost") ||
                host.endsWith(".local") ||
                host.endsWith(".internal") ||
                host.endsWith(".home.arpa") ||
                host == "metadata.google.internal" ||
                host == "metadata.goog" ||
                host == "instance-data"
            ) {
                return false
            }
            // Reject literal private/link-local/metadata/IPv6-mapped IPv4 addresses immediately
            if (looksLikeIpLiteral(host)) {
                return SolExternalApiBridge.isSafeOutboundUrl(rawUrl, allowLoopback = false)
            }
            return true
        }

        private fun isLanUrlSyntaxSafe(rawUrl: String): Boolean {
            val parsed = runCatching { rawUrl.trim().toHttpUrlOrNull() }.getOrNull() ?: return false
            if (parsed.scheme != "http" && parsed.scheme != "https") return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            val host = parsed.host.trim().lowercase(Locale.US).trimEnd('.')
            if (host.isEmpty() || host.contains("metadata") || host == "169.254.169.254") return false
            if (looksLikeIpLiteral(host)) {
                return SolExternalApiBridge.validatePrivateLanUrl(rawUrl) != null
            }
            return true
        }

        private fun looksLikeIpLiteral(host: String): Boolean {
            val h = host.removeSurrounding("[", "]")
            return h.contains(':') || h.all { it in '0'..'9' || it == '.' }
        }

        /** Domain-separated HMAC-SHA256 room authentication MAC (matches `sol_proto::derive_room_auth_token`). */
        fun deriveRoomAuthMac(secret32: ByteArray, roomId: String): String {
            require(secret32.size == 32) { "Shared secret must be 32 bytes" }
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret32, "HmacSHA256"))
            mac.update("sol-relay-room-auth-v2:".toByteArray(Charsets.UTF_8))
            mac.update(roomId.toByteArray(Charsets.UTF_8))
            return mac.doFinal().joinToString("") { "%02x".format(it) }
        }

        /** Domain-separated 256-bit AEAD key (matches `sol_proto::derive_e2ee_key`). */
        fun deriveE2eeKey(secret32: ByteArray, roomId: String): ByteArray {
            require(secret32.size == 32) { "Shared secret must be 32 bytes" }
            val md = MessageDigest.getInstance("SHA-256")
            md.update("sol-e2ee-aead-v2:".toByteArray(Charsets.UTF_8))
            md.update(secret32)
            md.update(":".toByteArray(Charsets.UTF_8))
            md.update(roomId.toByteArray(Charsets.UTF_8))
            return md.digest()
        }

        /** Canonical AEAD v2 AAD (matches `sol_proto::build_envelope_aad`). */
        fun buildEnvelopeAadV2(roomId: String, dir: String, seq: Long, bootId: String): ByteArray {
            val dirTag = when (dir) {
                DIR_MOBILE_TO_DESKTOP -> "m2d"
                DIR_DESKTOP_TO_MOBILE -> "d2m"
                else -> throw IllegalArgumentException("Invalid relay direction: $dir")
            }
            return "sol-v$PROTOCOL_VERSION_V2|$roomId|$dirTag|$seq|$bootId".toByteArray(Charsets.UTF_8)
        }

        /** Seals a plaintext payload into a Rust `sol-proto` `RelayEnvelopeV2` JSON object. */
        fun sealRelayEnvelopeV2(
            secret32: ByteArray,
            roomId: String,
            dir: String,
            seq: Long,
            bootId: String,
            tsMs: Long,
            plaintextUtf8: String,
            rng: SecureRandom = SecureRandom(),
        ): JsonObject {
            require(seq > 0L) { "Envelope seq must be positive" }
            val key = deriveE2eeKey(secret32, roomId)
            val nonce = ByteArray(12).also { rng.nextBytes(it) }
            val aad = buildEnvelopeAadV2(roomId, dir, seq, bootId)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val ctWithTag = cipher.doFinal(plaintextUtf8.toByteArray(Charsets.UTF_8))
            key.fill(0)
            return buildJsonObject {
                put("v", PROTOCOL_VERSION_V2)
                put("room_id", roomId)
                put("dir", dir)
                put("seq", seq)
                put("boot_id", bootId)
                put("nonce_b64", Base64.encodeToString(nonce, Base64.NO_WRAP))
                put("ct_b64", Base64.encodeToString(ctWithTag, Base64.NO_WRAP))
                put("ts_ms", tsMs)
            }
        }

        /**
         * Opens and authenticates a Rust `sol-proto` `RelayEnvelopeV2` JSON object.
         * Unconditionally rejects v1 downgrade (`v != 2`), room mismatch, direction reflection,
         * and tampered seq/boot_id/ciphertext.
         */
        fun openRelayEnvelopeV2(
            secret32: ByteArray,
            expectedRoomId: String,
            expectedDir: String,
            envObj: JsonObject,
        ): Triple<String, Long, String> {
            val version = (envObj["v"] as? JsonPrimitive)?.intOrNull ?: -1
            require(version == PROTOCOL_VERSION_V2) { "Protocol downgrade rejected: expected v2, got v$version" }
            val roomId = (envObj["room_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            require(roomId == expectedRoomId) { "Envelope room_id mismatch" }
            val dir = (envObj["dir"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            require(dir == expectedDir) { "Envelope reflection rejected: expected $expectedDir, got $dir" }
            val seq = (envObj["seq"] as? JsonPrimitive)?.longOrNull ?: 0L
            require(seq > 0L) { "Envelope seq must be positive" }
            val bootId = (envObj["boot_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val nonceB64 = (envObj["nonce_b64"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val ctB64 = (envObj["ct_b64"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val nonce = Base64.decode(nonceB64, Base64.DEFAULT)
            require(nonce.size == 12) { "Invalid AEAD v2 nonce length: ${nonce.size}" }
            val ctWithTag = Base64.decode(ctB64, Base64.DEFAULT)
            require(ctWithTag.size >= 16) { "Invalid AEAD v2 ciphertext length" }

            val key = deriveE2eeKey(secret32, expectedRoomId)
            val aad = buildEnvelopeAadV2(roomId, dir, seq, bootId)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val plain = try {
                String(cipher.doFinal(ctWithTag), Charsets.UTF_8)
            } finally {
                key.fill(0)
            }
            return Triple(bootId, seq, plain)
        }

        private fun decodeSecret32(rawKeyBase64Url: String): ByteArray? {
            val clean = rawKeyBase64Url.trim()
            if (clean.isEmpty()) return null
            if (clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return decodeHex32(clean)
            }
            return runCatching {
                val decoded = Base64.decode(clean, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                if (decoded.size == 32) decoded else null
            }.getOrNull()
        }

        private fun decodeHex32(hex: String): ByteArray? {
            val clean = hex.trim()
            if (clean.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun parseQueryParams(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                val idx = pair.indexOf('=')
                if (idx <= 0) continue
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                out[k] = v
            }
            return out
        }
    }
}
