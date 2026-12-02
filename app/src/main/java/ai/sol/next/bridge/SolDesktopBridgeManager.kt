/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Desktop CLI Remote Bridge Manager)
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.bridge.DesktopCliKind
import ai.sol.next.core.bridge.SolDesktopE2eeCrypto
import ai.sol.next.core.net.SolSharedHttp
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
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
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(28, TimeUnit.SECONDS)
            .build()
    }
    private val fastClient by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(DesktopBridgeUiState())
    val state: StateFlow<DesktopBridgeUiState> = _state.asStateFlow()

    private var pollJob: Job? = null
    private val seqLock = Any()
    private val acceptedSeqByBootId = LinkedHashMap<String, Long>()
    @Volatile private var lastSeqLan: Long = 0L
    @Volatile private var lastSeqRelay: Long = 0L
    @Volatile private var lastPcBootId: String = ""
    @Volatile private var lastAcceptedPcEventSeq: Long = 0L
    @Volatile private var lastHeartbeatMs: Long = 0L
    private val outboundCmdSeq = AtomicLong(System.currentTimeMillis() * 1000L)
    private val cryptoRng = SecureRandom()
    @Volatile private var lineCounter: Long = 0L

    init {
        scope.launch {
            val saved = loadMachines()
            val active = prefs.getString(K_ACTIVE_ID, "").orEmpty()
            val chosen = saved.firstOrNull { it.machineId == active } ?: saved.firstOrNull()
            _state.update {
                it.copy(
                    pairedMachines = saved,
                    activeMachineId = chosen?.machineId.orEmpty(),
                    cwd = chosen?.defaultWorkspace.orEmpty(),
                    selectedCli = DesktopCliKind.fromId(chosen?.preferredCliId),
                )
            }
            if (chosen != null) startPollingActive()
        }
    }

    fun oneLineInstallCommand(): String =
        "curl -fsSL https://webui.67-230-181-51.sslip.io/sol-world/v1/bridge/sol-bridge.mjs -o sol-bridge.mjs && node sol-bridge.mjs"

    fun pairFromUri(rawUri: String): Result<PairedDesktopRecord> {
        val parsed = SolDesktopE2eeCrypto.parsePairingUri(rawUri)
            ?: return Result.failure(IllegalArgumentException("配对链接格式不正确，请粘贴电脑端输出的 solbridge://v1?... 完整链接"))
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
        _state.update {
            it.copy(
                pairedMachines = updated,
                activeMachineId = rec.machineId,
                cwd = rec.defaultWorkspace,
                online = false,
                transportLabel = "连接中…",
                lastError = null,
                lines = it.lines + DesktopConsoleLine(++lineCounter, "system", "✓ 已配对电脑「${rec.machineName}」（AES-256-GCM 端到端加密），正在握手…"),
            )
        }
        startPollingActive()
        scope.launch { sendCommand(buildJsonObject { put("op", "status") }) }
        return Result.success(rec)
    }

    private fun resetSessionCursors() {
        lastSeqLan = 0L
        lastSeqRelay = 0L
        synchronized(seqLock) {
            lastPcBootId = ""
            lastAcceptedPcEventSeq = 0L
            acceptedSeqByBootId.clear()
        }
        lastHeartbeatMs = 0L
    }

    /**
     * Scopes `lastAcceptedPcEventSeq` by the authenticated `bootId` carried inside the AES-256-GCM
     * decrypted `pc2phone` payload. When a paired PC bridge restarts with a new `bootId`, sequence
     * tracking resets cleanly for the new boot session while still rejecting replays of older boots.
     */
    private fun acceptAuthenticatedPcEvent(bootId: String, aadSeq: Long?): Boolean = synchronized(seqLock) {
        val cleanBoot = bootId.trim()
        if (cleanBoot.isNotBlank()) {
            val bootHighWater = acceptedSeqByBootId[cleanBoot] ?: 0L
            if (aadSeq != null && aadSeq <= bootHighWater) {
                return@synchronized false
            }
            if (lastPcBootId != cleanBoot) {
                lastPcBootId = cleanBoot
                lastAcceptedPcEventSeq = bootHighWater
            }
            if (aadSeq != null) {
                acceptedSeqByBootId[cleanBoot] = aadSeq
                lastAcceptedPcEventSeq = aadSeq
                while (acceptedSeqByBootId.size > MAX_TRACKED_BOOT_IDS) {
                    val oldest = acceptedSeqByBootId.keys.firstOrNull { it != cleanBoot } ?: break
                    acceptedSeqByBootId.remove(oldest)
                }
            }
            return@synchronized true
        }
        if (aadSeq != null && aadSeq <= lastAcceptedPcEventSeq) {
            return@synchronized false
        }
        if (aadSeq != null) {
            lastAcceptedPcEventSeq = aadSeq
            if (lastPcBootId.isNotBlank()) {
                acceptedSeqByBootId[lastPcBootId] = aadSeq
            }
        }
        true
    }

    fun selectMachine(machineId: String) {
        val target = _state.value.pairedMachines.firstOrNull { it.machineId == machineId } ?: return
        prefs.edit().putString(K_ACTIVE_ID, machineId).apply()
        resetSessionCursors()
        _state.update {
            it.copy(
                activeMachineId = machineId,
                cwd = target.defaultWorkspace,
                selectedCli = DesktopCliKind.fromId(target.preferredCliId),
                online = false,
                transportLabel = "连接中…",
                pendingApproval = null,
                lastError = null,
            )
        }
        startPollingActive()
        scope.launch { sendCommand(buildJsonObject { put("op", "status") }) }
    }

    fun removeMachine(machineId: String) {
        val updated = _state.value.pairedMachines.filterNot { it.machineId == machineId }
        val nextId = if (_state.value.activeMachineId == machineId) updated.firstOrNull()?.machineId.orEmpty() else _state.value.activeMachineId
        saveMachines(updated, nextId)
        _state.update {
            it.copy(
                pairedMachines = updated,
                activeMachineId = nextId,
                online = if (nextId.isEmpty()) false else it.online,
                pendingApproval = null,
            )
        }
        if (nextId.isEmpty()) {
            pollJob?.cancel()
            pollJob = null
        } else {
            startPollingActive()
        }
    }

    fun selectCli(cli: DesktopCliKind) {
        _state.update { it.copy(selectedCli = cli) }
        val active = _state.value.activeMachine ?: return
        val updated = _state.value.pairedMachines.map {
            if (it.machineId == active.machineId) it.copy(preferredCliId = cli.id) else it
        }
        saveMachines(updated, active.machineId)
    }

    fun clearConsole() {
        _state.update { it.copy(lines = emptyList()) }
    }

    fun launchPrompt(prompt: String, cli: DesktopCliKind = _state.value.selectedCli, workspace: String = "") {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        appendLine("user", "[${cli.label}] $clean")
        val effort = app.settings.deepseekEffort.value.trim().lowercase().takeIf { it in setOf("low", "medium", "high") }
        scope.launch {
            val ok = sendCommand(
                buildJsonObject {
                    put("op", "run")
                    put("cli", cli.id)
                    put("prompt", clean)
                    if (effort != null) put("effort", effort)
                    if (workspace.isNotBlank()) put("workspace", workspace)
                },
            )
            if (!ok) {
                _state.update { it.copy(online = false, transportLabel = "已离线", lastError = "发送失败：电脑未在线或网络不可达") }
                appendLine("stderr", "发送失败：未连接到电脑，请确认电脑端 sol-bridge.mjs 正在运行。")
            }
        }
    }

    fun sendInterrupt() {
        scope.launch { sendCommand(buildJsonObject { put("op", "interrupt") }) }
    }

    fun requestGitDiff(workspace: String = "") {
        scope.launch {
            sendCommand(
                buildJsonObject {
                    put("op", "git_diff")
                    if (workspace.isNotBlank()) put("workspace", workspace)
                },
            )
        }
    }

    fun respondApproval(approvalId: String, allow: Boolean) {
        _state.update { it.copy(pendingApproval = null) }
        appendLine("system", if (allow) "✓ 已远程授权电脑继续执行" else "✕ 已远程拒绝该操作")
        scope.launch {
            sendCommand(
                buildJsonObject {
                    put("op", "approve")
                    put("approvalId", approvalId)
                    put("allow", allow)
                },
            )
        }
    }

    fun refreshStatus() {
        scope.launch { sendCommand(buildJsonObject { put("op", "status") }) }
    }

    /** Executes `desktop_cli` agent tool calls cleanly from Voice or Chat! */
    suspend fun handleAgentToolCall(
        op: String,
        cli: String,
        prompt: String,
        workspace: String,
        approvalId: String,
        allow: Boolean?,
    ): String = withContext(Dispatchers.IO) {
        val machine = _state.value.activeMachine
            ?: return@withContext "尚未配对任何电脑。请先在电脑运行 1 行命令启动 Sol 电脑中枢，然后在手机「远程编程」粘贴配对链接。"
        when (op.lowercase()) {
            "status" -> {
                sendCommand(buildJsonObject { put("op", "status") })
                delay(450L)
                val s = _state.value
                "电脑：${machine.machineName}（${if (s.online) "在线 · ${s.transportLabel}" else "待连接"}）\n" +
                    "工作目录：${s.cwd.ifBlank { machine.defaultWorkspace }}\n" +
                    "可用 CLI：${s.installedClis.joinToString(", ")}\n" +
                    "当前状态：${if (s.busy) "正在执行 ${s.selectedCli.label}" else "空闲就绪"}"
            }
            "run" -> {
                if (prompt.isBlank()) return@withContext "ERROR: prompt 不能为空"
                val kind = if (cli.isNotBlank()) DesktopCliKind.fromId(cli) else _state.value.selectedCli
                selectCli(kind)
                appendLine("user", "[${kind.label}] $prompt")
                val ok = sendCommand(
                    buildJsonObject {
                        put("op", "run")
                        put("cli", kind.id)
                        put("prompt", prompt)
                        if (workspace.isNotBlank()) put("workspace", workspace)
                    },
                )
                if (!ok) return@withContext "执行失败：无法送达电脑「${machine.machineName}」，请检查电脑端 sol-bridge.mjs 是否在线。"
                // Wait briefly for initial streaming output so the user immediately hears/sees live progress
                delay(1_200L)
                val tail = _state.value.lines.takeLast(6).joinToString("\n") { it.text }.take(900)
                "已将任务加密下发给电脑「${machine.machineName}」的 ${kind.label}（${_state.value.transportLabel}）。\n" +
                    if (tail.isNotBlank()) "最新实时输出：\n$tail" else "正在后台执行中，完成或需审批时将立即通知你。"
            }
            "git_diff" -> {
                sendCommand(buildJsonObject { put("op", "git_diff"); if (workspace.isNotBlank()) put("workspace", workspace) })
                delay(900L)
                _state.value.gitSummary.ifBlank { "已请求电脑读取 Git 状态，请稍候在远程编程台查看。" }
            }
            "approve" -> {
                val id = approvalId.ifBlank { _state.value.pendingApproval?.id.orEmpty() }
                respondApproval(id, allow ?: true)
                if (allow != false) "已向电脑发送「允许执行」授权。" else "已向电脑发送「拒绝」指令。"
            }
            "interrupt" -> {
                sendInterrupt()
                "已向电脑发送 Ctrl+C 中断信号。"
            }
            "logs" -> {
                val tail = _state.value.lines.takeLast(14).joinToString("\n") { "[${it.stream}] ${it.text}" }
                tail.ifBlank { "当前暂无终端输出记录。" }
            }
            else -> "不支持的 desktop_cli 操作：$op"
        }
    }

    private fun startPollingActive() {
        pollJob?.cancel()
        val machine = _state.value.activeMachine ?: return
        pollJob = scope.launch {
            var backoffMs = 500L
            var consecutiveFailures = 0
            var lastStatusPingMs = 0L
            while (isActive) {
                val cur = _state.value.activeMachine ?: break
                if (cur.machineId != machine.machineId) break
                val rawKey = unsealKey(cur.keyEnc)
                if (rawKey.isBlank()) {
                    _state.update { it.copy(online = false, transportLabel = "密钥异常", lastError = "本地密钥读取失败，请重新配对") }
                    break
                }
                val polledLan = if (cur.lanUrl.isNotBlank()) {
                    pollEndpoint(
                        url = "${cur.lanUrl}/events?room=${enc(cur.roomId)}&since=$lastSeqLan",
                        rawKey = rawKey,
                        roomId = cur.roomId,
                        label = "局域网直连",
                        client = fastClient,
                        isLan = true,
                    )
                } else false

                val polledRelay = if (!polledLan && cur.relayUrl.isNotBlank()) {
                    pollEndpoint(
                        url = "${cur.relayUrl}/poll?room=${enc(cur.roomId)}&dir=pc2phone&since=$lastSeqRelay&wait=18",
                        rawKey = rawKey,
                        roomId = cur.roomId,
                        label = "E2EE 加密中继",
                        client = pollClient,
                        isLan = false,
                    )
                } else false

                val anyTransportOk = polledLan || polledRelay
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
                    // Periodically ping PC status and mark offline if no real PC event arrived within 45s.
                    if (nowMs - lastHeartbeatMs > 25_000L && nowMs - lastStatusPingMs > 20_000L) {
                        lastStatusPingMs = nowMs
                        runCatching { sendCommand(buildJsonObject { put("op", "ping") }) }
                    }
                    if (lastHeartbeatMs > 0L && nowMs - lastHeartbeatMs > 45_000L && _state.value.online) {
                        _state.update {
                            it.copy(
                                online = false,
                                busy = false,
                                transportLabel = "电脑已离线",
                                lastError = "超过 45 秒未收到电脑心跳，请确认电脑端 sol-bridge.mjs 仍在运行",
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

    private fun pollEndpoint(
        url: String,
        rawKey: String,
        roomId: String,
        label: String,
        client: okhttp3.OkHttpClient,
        isLan: Boolean,
    ): Boolean {
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    _state.update { it.copy(lastError = "$label 返回 HTTP ${resp.code}") }
                    return false
                }
                val body = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(body) as? JsonObject ?: return false
                // Detect PC restart on LAN transport: reset HTTP polling cursor if server restarted.
                val serverSeq = (obj["currentSeq"] as? JsonPrimitive)?.longOrNull
                val bootId = (obj["bootId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (isLan) {
                    if (bootId.isNotBlank() && lastPcBootId.isNotBlank() && bootId != lastPcBootId) {
                        lastSeqLan = 0L
                    }
                    if (serverSeq != null && serverSeq < lastSeqLan) {
                        lastSeqLan = 0L
                    }
                } else if (serverSeq != null && serverSeq < lastSeqRelay) {
                    lastSeqRelay = 0L
                }
                val items = (obj["items"] as? JsonArray).orEmpty()
                for (el in items) {
                    val item = el as? JsonObject ?: continue
                    val seq = (item["seq"] as? JsonPrimitive)?.longOrNull ?: 0L
                    if (isLan) {
                        if (seq > lastSeqLan) lastSeqLan = seq
                    } else {
                        if (seq > lastSeqRelay) lastSeqRelay = seq
                    }
                    val env = (item["envelope"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (env.isNotBlank()) {
                        runCatching {
                            val (aadSeq, plain) = decryptEnvelopeWithAad(env, rawKey, roomId, expectedDir = "pc2phone")
                            val evObj = json.parseToJsonElement(plain) as? JsonObject ?: return@runCatching
                            val evBootId = (evObj["bootId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (!acceptAuthenticatedPcEvent(evBootId, aadSeq)) {
                                return@runCatching // Drop duplicate/replayed pc2phone event for this bootId
                            }
                            lastHeartbeatMs = System.currentTimeMillis()
                            ingestEvent(evObj, label)
                        }
                    }
                }
                true
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
        }.getOrDefault(false)
    }

    private suspend fun sendCommand(payload: JsonObject): Boolean = withContext(Dispatchers.IO) {
        val cur = _state.value.activeMachine ?: return@withContext false
        val rawKey = unsealKey(cur.keyEnc)
        if (rawKey.isBlank()) {
            _state.update { it.copy(lastError = "本地配对密钥不可用，请重新配对") }
            return@withContext false
        }
        val cmdSeq = outboundCmdSeq.incrementAndGet()
        val env = encryptEnvelopeWithAad(
            plaintextUtf8 = payload.toString(),
            keyBase64Url = rawKey,
            roomId = cur.roomId,
            dir = "phone2pc",
            seq = cmdSeq,
        )
        val lanBody = buildJsonObject {
            put("room", cur.roomId)
            put("envelope", env)
        }.toString().toRequestBody(JSON_MEDIA)

        // Try zero-latency LAN direct first
        if (cur.lanUrl.isNotBlank()) {
            val lanOk = runCatching {
                fastClient.newCall(Request.Builder().url("${cur.lanUrl}/cmd").post(lanBody).build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (lanOk) {
                lastHeartbeatMs = System.currentTimeMillis()
                _state.update { it.copy(online = true, transportLabel = "局域网直连", lastError = null) }
                return@withContext true
            }
        }
        // Fallback seamlessly to zero-knowledge E2EE cloud relay
        if (cur.relayUrl.isNotBlank()) {
            val relayBody = buildJsonObject {
                put("room", cur.roomId)
                put("dir", "phone2pc")
                put("envelope", env)
            }.toString().toRequestBody(JSON_MEDIA)
            val relayOk = runCatching {
                fastClient.newCall(Request.Builder().url("${cur.relayUrl}/push").post(relayBody).build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (relayOk) {
                _state.update { it.copy(transportLabel = "E2EE 加密中继", lastError = null) }
                return@withContext true
            }
        }
        _state.update { it.copy(online = false, lastError = "指令发送失败：局域网和中继均不可达") }
        false
    }

    private fun encryptEnvelopeWithAad(
        plaintextUtf8: String,
        keyBase64Url: String,
        roomId: String,
        dir: String,
        seq: Long,
    ): String {
        val keyBytes = Base64.decode(keyBase64Url.trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = ByteArray(12).also { cryptoRng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$roomId|$dir|$seq".toByteArray(Charsets.UTF_8))
        val ctWithTag = cipher.doFinal(plaintextUtf8.toByteArray(Charsets.UTF_8))
        val flags = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        return "v2.$dir.$seq.${Base64.encodeToString(iv, flags)}.${Base64.encodeToString(ctWithTag, flags)}"
    }

    private fun decryptEnvelopeWithAad(
        envelope: String,
        keyBase64Url: String,
        roomId: String,
        expectedDir: String,
    ): Pair<Long?, String> {
        val parts = envelope.trim().split('.')
        if (parts.size == 5 && parts[0] == "v2") {
            val dir = parts[1]
            require(dir == expectedDir) { "Envelope direction mismatch: $dir != $expectedDir" }
            val seq = parts[2].toLongOrNull() ?: error("Invalid envelope sequence")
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
        // Backward-compatible legacy 2-part envelope fallback
        return null to SolDesktopE2eeCrypto.decrypt(envelope, keyBase64Url)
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
        }
    }

    private fun appendLine(stream: String, text: String) {
        val item = DesktopConsoleLine(++lineCounter, stream, text)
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
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<PairedDesktopRecord>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveMachines(list: List<PairedDesktopRecord>, activeId: String) {
        prefs.edit()
            .putString(K_MACHINES_JSON, json.encodeToString(list))
            .putString(K_ACTIVE_ID, activeId)
            .apply()
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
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

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private companion object {
        const val PREFS = "sol_desktop_bridge_v1"
        const val K_MACHINES_JSON = "machines_json"
        const val K_ACTIVE_ID = "active_id"
        const val KEY_ALIAS = "sol_next_desktop_bridge_aes_v1"
        const val CHANNEL_ID = "sol_desktop_cli_alerts"
        const val NOTIF_APPROVAL = 9521
        const val NOTIF_DONE = 9522
        const val MAX_TRACKED_BOOT_IDS = 32
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
