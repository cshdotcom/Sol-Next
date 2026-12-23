/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.calls

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolShellCallAudio
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Probing audio and changing Telecom registration are independent operations. */
internal enum class CallRefresh { STATUS, PROBE_AUDIO, PREPARE_AND_PROBE }

internal fun callRefresh(
    mobile: Boolean, connected: Boolean, requestedProbe: Boolean, canPrepare: Boolean,
): CallRefresh = when {
    !connected || !requestedProbe -> CallRefresh.STATUS
    !mobile && canPrepare -> CallRefresh.PREPARE_AND_PROBE
    else -> CallRefresh.PROBE_AUDIO
}

data class SolCallAudioProbe(
    val ready: Boolean = false,
    val direct: Boolean = false,
    val redirect: Boolean = false,
    val telephonyRx: Boolean = false,
    val telephonyTx: Boolean = false,
    val reason: String = "未检测（连接无线调试 Shell 助手后自动探测高清通道）",
)

data class SolCallRuntimeState(
    val config: CallConfig = CallConfig(),
    val phonePermissionsGranted: Boolean = false,
    val telecomSupported: Boolean = false,
    val telecomReady: Boolean = false,
    val helperConnected: Boolean = false,
    val audioProbe: SolCallAudioProbe = SolCallAudioProbe(),
    val sims: List<CallSim> = emptyList(),
    val phase: CallPhase = CallPhase.IDLE,
    val activeCallId: String? = null,
    val activeNumber: String? = null,
    val activeDirection: CallDirection? = null,
    val activeStartedAtMs: Long = 0L,
    val aiActive: Boolean = false,
    val speakerOn: Boolean = false,
    val autoAnswerStage: CallAutoAnswerStage = CallAutoAnswerStage.OFF,
    val autoAnswerBlockedReason: String? = null,
    val countdownSeconds: Int? = null,
    val liveTranscript: List<CallTranscriptLine> = emptyList(),
    val activeTask: CallTaskBrief? = null,
    val dtmfBusy: Boolean = false,
    val voiceTestBusy: Boolean = false,
    val voiceTestStatus: String? = null,
    val setupBusy: Boolean = false,
    val lastMessage: String? = null,
    val standbyRunning: Boolean = false,
    val scamAlert: String? = null,
    val activeContactName: String? = null,
    val neuralFallbackReady: Boolean = true,
    val voiceEngineLabel: String = "内置端侧实时语音 · 四级神经引擎",
)

/**
 * On-Device Real-Time Scam & Fraud Shield (On-Device Deterministic Scam & Fraud Detection Engine).
 * Evaluates live caller speech locally in `< 0.1ms` with zero cloud round-trips.
 */
object SolCallScamShield {
    // Legitimate bank / carrier IVRs frequently warn "请勿向任何人提供验证码" or "绝不会索要密码".
    // Suppress false alarms on clear anti-fraud disclaimers while still catching coercion ("不要挂断，把验证码发给我").
    private val ANTI_SCAM_DISCLAIMER_REGEX = Regex(
        """(?:切勿|请勿|切记不要|千万不要|不要向(?:任何人|他人|陌生人)|绝对?不会(?:向您?|跟您?)?(?:索要|要求|询问)|谨防(?:电信)?诈骗)""",
    )

    // Require coercion / exfiltration intent verbs paired with OTP/verification code so legitimate
    // delivery pickup-code notifications ("您的快递取件码/验证码已发到短信") never false-alarm!
    private val OTP_COERCION_REGEX = Regex(
        """((?:发给我|告诉我|转给我|转发给我|念给我|报给我|发一下|说一下|给一下|报一下|读一下|念一下|提供|核对|输入).{0,14}(?:验证码|短信码|动态口令|动态密码|校验码|验证短信)|(?:验证码|短信码|动态口令|动态密码|校验码|验证短信).{0,14}(?:发给我|告诉我|转给我|转发给我|念给我|报给我|发一下|说一下|给一下|报一下|读一下|念一下|提供|核对|输入))""",
        RegexOption.IGNORE_CASE,
    )

    // Remote meeting apps (Zoom / 腾讯会议 / 向日葵 / 云视讯) are legitimate for work or normal chat;
    // only trigger when paired with screen-sharing, remote-control, or refund/deduction scam context.
    private val REMOTE_CONTROL_REGEX = Regex(
        """(?:屏幕共享|共享屏幕|远程协助|远程控制|todesk|teamviewer|anydesk|(?:下载|安装|打开|开启|加入).{0,10}(?:zoom|腾讯会议|向日葵|云视讯).{0,16}(?:共享|屏幕|远程|控制|协助|识别码|客服|关闭|取消|理赔|退款|扣费|验证码)|(?:zoom|腾讯会议|向日葵|云视讯).{0,12}(?:屏幕共享|共享屏幕|远程控制|远程协助|识别码|取消扣费|关闭扣费|理赔|退款))""",
        RegexOption.IGNORE_CASE,
    )

    private val SCAM_RULES: List<Pair<Regex, String>> = listOf(
        REMOTE_CONTROL_REGEX to
            "高危诈骗预警：对方要求开启「屏幕共享/远程控制」，极可能是电信诈骗，请立即挂断！",
        Regex("""(支付密码|银行卡密码|取款密码|交易密码|网银密码|手机银行密码|安全码|cvv|银行卡号.{0,12}(?:密码|验证码|有效期))""", RegexOption.IGNORE_CASE) to
            "高危诈骗预警：对方索要「支付/银行卡密码」，AI 已自动拒答，严禁透露！",
        OTP_COERCION_REGEX to
            "高危诈骗预警：对方索要「验证码/动态口令」，AI 已自动拒答，严禁透露！",
        Regex("""(安全账户|涉嫌洗钱|公安机关|公安局.{0,10}(?:涉嫌|配合|冻结|清查|核查)|法院传票|逮捕令|通缉令|资金清查|配合.{0,6}资金核查|冻结.{0,6}(?:账户|银行卡|资产)|征信受影响|影响.{0,4}征信|消除.{0,6}征信|注销.{0,8}(?:校园贷|网贷|白条|金条|借呗))""") to
            "高危诈骗预警：疑似冒充公检法/征信恐吓诈骗，请勿轻信并立即挂断！",
        Regex("""(百万保障|百万医疗|微信保障|抖音免密|每月扣费|扣费.{0,6}关闭|关闭.{0,8}(?:免密支付|自动扣费|自动扣款|会员扣费)|取消.{0,6}(?:扣费|自动扣款)|保险自动续费|微粒贷.{0,8}(?:关闭|注销|降息))""") to
            "高危诈骗预警：疑似「百万保障/自动扣费」客服诈骗，建议直接挂断！",
        Regex("""(刷单|兼职返利|内部渠道|稳赚不赔|下载.{0,8}app.{0,8}退款|转账到指定|转到指定账户|汇款到指定|解冻费|保证金.{0,8}(?:解冻|提现)|理赔链接|点.{0,4}链接.{0,8}(?:退款|理赔))""", RegexOption.IGNORE_CASE) to
            "高危诈骗预警：疑似刷单/虚假退款诱导转账，请立即拦截！",
    )

    fun detectWarning(callerText: String): String? {
        val clean = callerText.trim()
        if (clean.length < 3) return null
        if (ANTI_SCAM_DISCLAIMER_REGEX.containsMatchIn(clean)) return null
        return SCAM_RULES.firstOrNull { (rx, _) -> rx.containsMatchIn(clean) }?.second
    }

    /** Evaluates both the latest caller utterance and a rolling 2-utterance window to catch split-sentence scams. */
    fun detectWarningInWindow(recentUtterances: List<String>): String? {
        val cleaned = recentUtterances.map(String::trim).filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        detectWarning(cleaned.last())?.let { return it }
        if (cleaned.size >= 2) {
            val combined = cleaned.takeLast(2).joinToString("，")
            detectWarning(combined)?.let { return it }
        }
        return null
    }
}

/**
 * Full AI Phone Call Answering & Dialing Runtime for Sol Next.
 *
 * Bridges:
 * - [SolInCallService] + [SolCallTelecomAccess] (non-UI companion, native dialer untouched)
 * - [SolShellCallAudio] via `uid=2000` Shell or `uid=0` Root helper (AUTO -> Direct / Redirect PCM pipes)
 * - [VolcRealtimeClient] (Volcengine Seeduplex 3.0 bundled Sol credentials OR custom OpenAI GA Realtime)
 * - [SolCallPcmBridge] (parallel fast pickup, barge-in flush, DTMF IVR tool, natural farewell hangup)
 * - [SolCallNotifications] (live ringing/active controls + post-call summary notices)
 * - [SolCallHistory] + [SolCallSummaryGenerator] (DeepSeek-Flash structured summary + retry)
 */
class SolCallRuntime(private val app: SolNextApp) {
    private class TrackedCall(
        val call: Call,
        val service: SolInCallService,
        val id: String,
        val direction: CallDirection,
        var number: String?,
        val createdAtMs: Long,
        var activeAtMs: Long = 0L,
        var task: CallTaskBrief? = null,
        var aiPendingOnActive: Boolean = false,
        var aiAutoAttempted: Boolean = false,
        var aiResumeAfterSystemHold: Boolean = false,
        var humanSuppressed: Boolean = false,
        var hadAi: Boolean = false,
        var autoAnswerTried: Boolean = false,
        var lastMeaningfulResult: String? = null,
        var phase: CallPhase = CallPhase.UNKNOWN,
        val transcriptLines: MutableList<CallTranscriptLine> = mutableListOf(),
        val recentCallerUtterances: ArrayDeque<String> = ArrayDeque(),
        var counters: CallMediaCounters? = null,
        var historyPersisted: Boolean = false,
        var scamWhisperSent: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = SolCallSettings(app)
    val history = SolCallHistory(app)
    private val telecomAccess = SolCallTelecomAccess(app)
    private val notifications = SolCallNotifications(app)
    private val prepareLock = Mutex()
    private val dialLock = Mutex()
    private val audioManager get() = app.getSystemService(AudioManager::class.java)
    private val telecomManager get() = app.getSystemService(TelecomManager::class.java)
    private val telephonyManager get() = app.getSystemService(TelephonyManager::class.java)

    private val _state = MutableStateFlow(SolCallRuntimeState(config = settings.state.value))
    val state: StateFlow<SolCallRuntimeState> = _state.asStateFlow()

    private val dtmfExecutor: CallDtmfExecutor = CallDtmfExecutor {
        _state.update { it.copy(dtmfBusy = isDtmfBusy()) }
    }

    private fun isDtmfBusy(): Boolean = dtmfExecutor.busy

    // Multi-call safe map & pending-outgoing state — ALL cross-thread reads/writes guarded by callStateLock!
    private val callStateLock = Any()
    private val trackedCalls = LinkedHashMap<Call, TrackedCall>()
    @Volatile private var activeCall: TrackedCall? = null
    private var pendingOutgoingNumber: String? = null
    private var pendingOutgoingTask: CallTaskBrief? = null
    private var pendingOutgoingToken: String? = null
    private var pendingOutgoingAiRequested: Boolean = false
    private var pendingOutgoingCreatedAtMs: Long = 0L
    private var pendingDialSignal: CompletableDeferred<Boolean>? = null

    @Volatile private var aiJob: Job? = null
    @Volatile private var drainingAiJob: Job? = null
    private var autoAnswerJob: Job? = null
    private val bridgeRunSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeBridgeRunId: Long = 0L
    @Volatile private var activeAudioOwner: IBinder? = null
    private var activeMuteLease: TelecomMuteLease? = null
    private var activeMuteLeaseRunId: Long = 0L
    @Volatile private var activeWakeLock: PowerManager.WakeLock? = null
    private val activeVoiceSession = java.util.concurrent.atomic.AtomicReference<CallRealtimeSession?>(null)
    private val localCallAsr: ai.sol.next.voice.SolLocalNeuralAsr get() = app.sharedLocalNeuralAsr
    private val localCallTts by lazy { ai.sol.next.voice.SolLocalNeuralTts(app) }
    private val localCallVad by lazy { ai.sol.next.voice.SolLocalNeuralVad(app) }
    private val localCallDenoiser by lazy { ai.sol.next.voice.SolLocalNeuralDenoiser(app) }
    private val transcriptLock = Any()
    private val simHandles = java.util.concurrent.atomic.AtomicReference<Map<String, PhoneAccountHandle>>(emptyMap())

    data class DialOutcome(
        val ok: Boolean,
        val message: String,
    )

    /**
     * True ONLY when a genuine on-device raw-PCM ASR model (downloaded SenseVoice-Small ONNX)
     * and local TTS are ready. Never returns true merely because Android's system SpeechRecognizer
     * exists, which cannot transcribe raw carrier PCM buffers and would bypass built-in Seeduplex 3.0.
     */
    private fun isLocalNeuralCallFallbackReady(): Boolean =
        runCatching {
            ai.sol.next.voice.SolSenseVoiceModelManager.isReady(app) &&
                ai.sol.next.voice.SolLocalNeuralTts.isAvailable(app)
        }.getOrDefault(false)

    private fun isCloudPcmAsrCallFallbackReady(): Boolean =
        runCatching {
            ai.sol.next.voice.SolCloudAsrEngine.hasCloudAsrConfigured(app) &&
                ai.sol.next.voice.SolLocalNeuralTts.isAvailable(app)
        }.getOrDefault(false)

    private fun hasExplicitCustomCloudVoice(cfg: CallConfig = settings.state.value): Boolean =
        cfg.credentialsConfigured && !cfg.usingBundledCredentials

    private fun hasVoiceBrain(cfg: CallConfig = settings.state.value): Boolean =
        isLocalNeuralCallFallbackReady() || cfg.credentialsConfigured || isCloudPcmAsrCallFallbackReady()

    // Probe once per refresh, outside StateFlow.update, which can retry its lambda.
    private data class VoiceAvailability(val local: Boolean, val cloudAsr: Boolean)

    private fun voiceAvailability(cfg: CallConfig): VoiceAvailability {
        val local = isLocalNeuralCallFallbackReady()
        return VoiceAvailability(local, !local && !cfg.credentialsConfigured && isCloudPcmAsrCallFallbackReady())
    }

    private fun resolveVoiceEngineLabel(cfg: CallConfig, available: VoiceAvailability): String = when {
        hasExplicitCustomCloudVoice(cfg) && cfg.voiceProtocol == CallVoiceProtocol.OPENAI_REALTIME -> "OpenAI Realtime 全双工"
        hasExplicitCustomCloudVoice(cfg) -> "自定义云端实时语音"
        available.local -> "端侧离线语音识别 + 声学 VAD + TTS"
        cfg.credentialsConfigured -> if (cfg.usingBundledCredentials) "豆包 Seeduplex 3.0（内置实时语音）" else "云端实时语音"
        available.cloudAsr -> "云端 BYOK ASR + 系统内置 TTS"
        else -> "未配置通话语音（需实时凭据或端侧离线语音识别模型）"
    }

    /** Attempts zero-click recovery of the `uid=2000` Shell Helper via Binder ping + paired Wireless ADB / Harmony TCP. */
    private suspend fun ensureShellHelperConnected(timeoutMs: Long = 5_500L): Boolean {
        if (app.bgHelper.connected.value) return true
        val pingOk = withContext(Dispatchers.IO) { runCatching { app.bgHelper.ping() }.getOrDefault(false) }
        if (pingOk || app.bgHelper.connected.value) return true
        if (app.isHarmonyEdition) {
            withTimeoutOrNull(2_000L) { app.wirelessAdb.connectHarmonyNoPairing(silent = true) }
            if (app.bgHelper.connected.value) return true
        }
        if (app.wirelessAdb.state.value.paired) {
            _state.update { it.copy(lastMessage = "正在通过无线调试自动拉起 Shell 助手…") }
            withTimeoutOrNull(timeoutMs) { app.wirelessAdb.connectAndLaunchHelper(silent = true) }
        }
        return app.bgHelper.connected.value
    }

    /** 1-tap connect Shell Helper + prepare Telecom Companion + probe Direct/Redirect carrier audio. */
    suspend fun quickConnectShellAndPrepare(): String {
        if (_state.value.setupBusy) return "正在连接 Shell 助手…"
        _state.update { it.copy(setupBusy = true, lastMessage = "正在连接无线调试 Shell 助手并准备高清通路…") }
        try {
            val connected = ensureShellHelperConnected(6_000L)
            if (!connected) {
                refreshReadiness(probeShellAudio = false)
                val msg = if (app.wirelessAdb.state.value.paired) {
                    "未能自动连上无线调试：请确认已连 Wi-Fi 且系统「无线调试」开关已打开"
                } else {
                    "尚未配对无线调试：请点击「一键无线调试配对」完成自动配对"
                }
                _state.update { it.copy(lastMessage = msg) }
                return msg
            }
            if (telecomAccess.supported && telecomAccess.hasPhonePermissions() && !telecomAccess.ready()) {
                prepareTelecom(silent = true)
            }
            val probe = probeAudio()
            refreshReadiness(probeShellAudio = false)
            val s = _state.value
            val msg = when {
                s.telecomReady && probe.ready -> "✓ Shell 高清内录已就绪（${if (probe.direct) "Direct直通" else "Redirect拦截"}）"
                !s.phonePermissionsGranted -> "Shell 助手已连接 · 请再授予系统电话权限"
                !s.telecomReady -> "Shell 助手已连接 · 电话伴侣配置中（${s.lastMessage.orEmpty()}）"
                else -> "Shell 助手已连接 · ${probe.reason}"
            }
            _state.update { it.copy(lastMessage = msg) }
            return msg
        } finally {
            _state.update { it.copy(setupBusy = false) }
        }
    }

    private val statusReads = MobileStatusRefresh(scope, Dispatchers.IO) {
        readReadiness(probeShellAudio = false)
    }

    init {
        scope.launch {
            history.load()
            refreshReadiness(probeShellAudio = false)
            // Resume any pending summaries interrupted across app restarts
            history.state.value.filter { it.summaryStatus == SummaryStatus.PENDING && it.transcript.isNotEmpty() }
                .take(3)
                .forEach { rec -> launch { retrySummary(rec.id) } }
        }
        scope.launch {
            settings.state.collect { cfg ->
                val available = withContext(Dispatchers.IO) { voiceAvailability(cfg) }
                val neuralReady = available.local
                val voiceBrainOk = cfg.credentialsConfigured || neuralReady
                _state.update { cur ->
                    val blocked = SolCallPolicy.autoAnswerBlockedReason(
                        config = cfg,
                        phonePermissionsGranted = cur.phonePermissionsGranted,
                        helperConnected = cur.helperConnected,
                        telecomReady = cur.telecomReady,
                        audioReady = cur.audioProbe.ready,
                        hasVoiceBrain = voiceBrainOk,
                    )
                    cur.copy(
                        config = cfg,
                        neuralFallbackReady = neuralReady,
                        voiceEngineLabel = resolveVoiceEngineLabel(cfg, available),
                        autoAnswerBlockedReason = blocked,
                        autoAnswerStage = computeAutoAnswerStage(cfg, cur.telecomReady, cur.helperConnected, cur.audioProbe.ready, cur.phase, voiceBrainOk),
                    )
                }
                syncStandbyService(cfg)
            }
        }
        scope.launch {
            app.bgHelper.connected.collect { connected ->
                _state.update { it.copy(helperConnected = connected) }
                // Pairing a virtual screen must not implicitly enable call control.
                refreshReadiness(probeShellAudio = connected && !ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)
            }
        }
    }

    private val voicePrewarmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Pre-warms verified on-device SenseVoice ONNX (if downloaded) + TTS sessions in parallel
     * so the very first AI phone call starts with minimal cold-start latency.
     */
    fun preWarmVoicePipelineAsync() {
        if (!voicePrewarmed.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                coroutineScope {
                    val asrJob = async {
                        if (ai.sol.next.voice.SolSenseVoiceModelManager.isReady(app)) {
                            runCatching { localCallAsr.warmUp() }
                        }
                    }
                    val ttsJob = async { runCatching { localCallTts.warmUp() } }
                    asrJob.await()
                    ttsJob.await()
                }
            }.onFailure {
                voicePrewarmed.set(false)
            }
        }
    }

    fun refreshReadiness(probeShellAudio: Boolean = false) {
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && !probeShellAudio) {
            statusReads.request()
        } else {
            scope.launch(Dispatchers.IO) { readReadiness(probeShellAudio) }
        }
    }

    private suspend fun readReadiness(probeShellAudio: Boolean) {
        settings.reloadCredentialsState()
        val cfg = settings.state.value
        val hasPerm = telecomAccess.hasPhonePermissions()
        val supported = telecomAccess.supported
        val ready = telecomAccess.ready()
        val helperOk = app.bgHelper.connected.value
        val sims = discoverSims(hasPerm)
        val available = voiceAvailability(cfg)
        val neuralReady = available.local
        val voiceBrainOk = neuralReady || cfg.credentialsConfigured || available.cloudAsr
        _state.update { cur ->
            val probe = if (!helperOk) {
                SolCallAudioProbe(ready = false, reason = "尚未连接无线调试 Shell 助手（点上方「一键无线调试配对/连接」即可解锁高清内录）")
            } else {
                cur.audioProbe
            }
            val blocked = SolCallPolicy.autoAnswerBlockedReason(cfg, hasPerm, helperOk, ready, probe.ready, voiceBrainOk)
            cur.copy(
                config = cfg,
                phonePermissionsGranted = hasPerm,
                telecomSupported = supported,
                telecomReady = ready,
                helperConnected = helperOk,
                audioProbe = probe,
                sims = sims,
                neuralFallbackReady = neuralReady,
                voiceEngineLabel = resolveVoiceEngineLabel(cfg, available),
                autoAnswerBlockedReason = blocked,
                autoAnswerStage = computeAutoAnswerStage(cfg, ready, helperOk, probe.ready, cur.phase, voiceBrainOk),
            )
        }
        val action = callRefresh(ai.sol.next.BuildConfig.SOL_CODEX_MOBILE,
            helperOk, probeShellAudio, supported && hasPerm && !ready)
        if (action != CallRefresh.STATUS) {
            if (action == CallRefresh.PREPARE_AND_PROBE) {
                runCatching { prepareTelecom(silent = true) }
            }
            probeAudio()
        }
    }

    suspend fun prepareTelecom(silent: Boolean = false): String = prepareLock.withLock {
        val err = withContext(Dispatchers.IO) { telecomAccess.prepare(app.bgHelper) }
        refreshReadiness(probeShellAudio = false)
        val msg = err ?: "✓ 电话伴侣权限已配置就绪（保留原生系统拨号器）"
        if (!silent || err == null) {
            _state.update { it.copy(lastMessage = msg) }
        }
        msg
    }

    suspend fun rollbackTelecom(): String = prepareLock.withLock {
        val ok = withContext(Dispatchers.IO) { telecomAccess.rollback(app.bgHelper) }
        refreshReadiness(probeShellAudio = false)
        val msg = if (ok) "已还原电话伴侣与系统权限" else "部分权限还原失败，请连接后台助手后重试"
        _state.update { it.copy(lastMessage = msg) }
        msg
    }

    /** 1-tap full pipeline setup & diagnostics: helper -> Telecom companion -> AUTO audio probe -> live voice handshake. */
    suspend fun runFullSetupCheck(): String {
        if (_state.value.setupBusy) return "全链路体检进行中…"
        _state.update { it.copy(setupBusy = true, lastMessage = "正在执行 AI 电话全链路就绪体检…") }
        try {
            if (!telecomAccess.hasPhonePermissions()) {
                val msg = "缺少系统电话权限，请先点击「申请电话权限」"
                _state.update { it.copy(lastMessage = msg) }
                return msg
            }
            if (!app.bgHelper.connected.value) {
                ensureShellHelperConnected(5_500L)
            }
            val telecomMsg = if (app.bgHelper.connected.value) {
                prepareTelecom(silent = false)
            } else {
                "无线调试 Shell 助手未连接（请先点「一键无线调试配对」）"
            }
            val probe = if (app.bgHelper.connected.value) probeAudio() else _state.value.audioProbe
            val (voiceOk, voiceMsg) = testVoiceConnection()
            refreshReadiness(probeShellAudio = false)
            val s = _state.value
            val summary = buildString {
                if (s.telecomReady && probe.ready && voiceOk) {
                    append("✓ AI 电话全链路已完美就绪（电话伴侣 ✓ · 音频 ")
                    append(if (probe.direct && probe.redirect) "Direct+Redirect" else if (probe.direct) "Direct" else "Redirect")
                    append(" ✓ · 实时语音 ✓）")
                } else {
                    val gaps = buildList {
                        if (!s.helperConnected) add("后台助手未连接")
                        if (!s.telecomReady) add("电话伴侣未就绪($telecomMsg)")
                        if (!probe.ready) add("音频待探测(${probe.reason})")
                        if (!voiceOk) add("实时语音($voiceMsg)")
                    }
                    append("体检结果：${gaps.joinToString("；")}")
                }
            }
            _state.update { it.copy(lastMessage = summary) }
            return summary
        } finally {
            _state.update { it.copy(setupBusy = false) }
        }
    }

    /** Probes BOTH Direct and Redirect capabilities via `SolShellCallAudio.AUTO`, then evaluates selected mode. */
    suspend fun probeAudio(): SolCallAudioProbe {
        if (!app.bgHelper.connected.value) {
            val p = SolCallAudioProbe(ready = false, reason = "尚未连接无线调试 Shell 助手（点「一键连接/配对」即可探测高清通路）")
            _state.update { it.copy(audioProbe = p) }
            return p
        }
        val selectedMode = settings.state.value.audioMode
        val bundle = withContext(Dispatchers.IO) { app.bgHelper.probeCallAudio(SolShellCallAudio.AUTO) }
        val probe = if (bundle == null) {
            SolCallAudioProbe(ready = false, reason = "后台 Shell 助手暂未响应通话音频探测")
        } else {
            val direct = bundle.getBoolean("direct", false)
            val redirect = bundle.getBoolean("redirect", false)
            val rx = bundle.getBoolean("telephonyRx", false)
            val tx = bundle.getBoolean("telephonyTx", false)
            val modeReady = when (selectedMode) {
                CallAudioMode.AUTO -> direct || redirect
                CallAudioMode.DIRECT -> direct
                CallAudioMode.REDIRECT -> redirect
            }
            val rawReason = bundle.getString("reason").orEmpty()
            val reason = when {
                modeReady -> {
                    val modes = buildList {
                        if (direct) add("Direct直通")
                        if (redirect) add("Redirect拦截")
                    }.joinToString(" + ")
                    "就绪（支持 $modes · Telephony RX/TX=${if (rx && tx) "✓" else "部分"}）"
                }
                selectedMode == CallAudioMode.DIRECT && redirect ->
                    "当前机型不支持 Direct 直通，但支持 Redirect 拦截——建议切换为「智能自动」或「Redirect」"
                selectedMode == CallAudioMode.REDIRECT && direct ->
                    "当前机型不支持 Redirect 拦截，但支持 Direct 直通——建议切换为「智能自动」或「Direct」"
                rawReason.isNotBlank() -> rawReason
                else -> "当前设备未暴露运营商通话音频通路"
            }
            val verifiedModes = buildSet {
                if (direct) add(CallAudioMode.DIRECT)
                if (redirect) add(CallAudioMode.REDIRECT)
                if (direct || redirect) add(CallAudioMode.AUTO)
            }
            if (verifiedModes.isNotEmpty()) settings.markAudioVerifiedModes(verifiedModes, true)
            SolCallAudioProbe(modeReady, direct, redirect, rx, tx, reason)
        }
        _state.update { cur ->
            val cfg = settings.state.value
            val voiceBrainOk = hasVoiceBrain(cfg)
            val blocked = SolCallPolicy.autoAnswerBlockedReason(cfg, cur.phonePermissionsGranted, cur.helperConnected, cur.telecomReady, probe.ready, voiceBrainOk)
            cur.copy(
                config = cfg,
                audioProbe = probe,
                autoAnswerBlockedReason = blocked,
                autoAnswerStage = computeAutoAnswerStage(cfg, cur.telecomReady, cur.helperConnected, probe.ready, cur.phase, voiceBrainOk),
            )
        }
        return probe
    }

    /** Executes a real live WebSocket session handshake against Volcengine Seeduplex 3.0 or OpenAI Realtime, or verifies genuine on-device SenseVoice ONNX / BYOK PCM fallback. */
    suspend fun testVoiceConnection(): Pair<Boolean, String> {
        settings.reloadCredentialsState()
        val cfg = settings.state.value
        val creds = settings.resolveCredentials()
        // Only report local neural call pipeline ready when SenseVoice ONNX model is truly installed & loads cleanly.
        if (isLocalNeuralCallFallbackReady() && !hasExplicitCustomCloudVoice(cfg)) {
            _state.update { it.copy(voiceTestBusy = true, voiceTestStatus = "正在验证端侧离线语音识别与 TTS 组件…") }
            val (asrOk, ttsOk) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val a = async { runCatching { localCallAsr.warmUp() }.getOrDefault(false) }
                    val t = async { runCatching { localCallTts.warmUp() }.getOrDefault(false) }
                    a.await() to t.await()
                }
            }
            if (asrOk && ttsOk) {
                val msg = "✓ 端侧实时语音已就绪（端侧离线语音识别 + 声学降噪/VAD + 系统/神经 TTS）"
                _state.update { it.copy(voiceTestBusy = false, voiceTestStatus = msg, lastMessage = msg) }
                return true to msg
            }
            if (creds == null || !creds.valid) {
                val gaps = buildList {
                    if (!asrOk) add("端侧离线语音识别模型加载失败")
                    if (!ttsOk) add("系统 TTS 不可用")
                }.joinToString("、")
                val msg = "✗ 端侧语音自检未通过：$gaps"
                _state.update { it.copy(voiceTestBusy = false, voiceTestStatus = msg, lastMessage = msg) }
                return false to msg
            }
        }
        if (creds == null || !creds.valid) {
            if (isCloudPcmAsrCallFallbackReady()) {
                val asrCfg = ai.sol.next.voice.SolCloudAsrEngine.resolveActiveAsrConfig(app)
                val msg = "✓ 云端 BYOK ASR（${asrCfg.provider.id}）+ 系统 TTS 通话管线已配置（如需更低延迟可配置实时语音或下载端侧离线语音识别模型）"
                _state.update { it.copy(voiceTestBusy = false, voiceTestStatus = msg, lastMessage = msg) }
                return true to msg
            }
            val msg = "✗ 未检测到可用通话语音引擎：未配置实时语音凭据或云端 ASR Key，且未下载端侧离线语音识别模型"
            _state.update { it.copy(voiceTestBusy = false, voiceTestStatus = msg, lastMessage = msg) }
            return false to msg
        }
        _state.update { it.copy(voiceTestBusy = true, voiceTestStatus = "正在连接实时语音服务…") }
        val t0 = SystemClock.elapsedRealtime()
        val endpoint = if (cfg.voiceProtocol == CallVoiceProtocol.OPENAI_REALTIME) {
            OpenAiCallProtocol.ENDPOINT
        } else {
            VolcRealtimeProtocol.ENDPOINT
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val client = VolcRealtimeClient(endpoint)
                val session = client.connect(
                    credentials = creds,
                    config = VolcRealtimeConfig(
                        systemPrompt = "连通性测试，无需发言。",
                        speaker = cfg.speaker,
                        model = cfg.model,
                        enablePhoneDtmf = false,
                        protocol = cfg.voiceProtocol,
                    ),
                )
                session.close()
                withTimeoutOrNull(2_000L) { session.awaitClosed() }
                val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                val providerLabel = if (cfg.voiceProtocol == CallVoiceProtocol.OPENAI_REALTIME) {
                    "OpenAI Realtime (${cfg.model})"
                } else {
                    "豆包 Seeduplex 3.0 (${cfg.model}${if (cfg.usingBundledCredentials) " · Sol内置配置" else ""})"
                }
                true to "✓ $providerLabel 握手成功（${elapsed}ms）"
            }.getOrElse { err ->
                val detail = when (val ve = err as? VolcRealtimeException) {
                    null -> err.message ?: "连接失败"
                    else -> when (ve.kind) {
                        VolcRealtimeException.Kind.AUTH -> "鉴权失败（请检查语音 Key / AppId）"
                        VolcRealtimeException.Kind.RATE_LIMITED -> "服务限流或配额不足"
                        VolcRealtimeException.Kind.TIMEOUT -> "握手超时，请检查网络"
                        else -> ve.message ?: "实时语音连接失败"
                    }
                }
                false to "✗ $detail"
            }
        }
        _state.update { it.copy(voiceTestBusy = false, voiceTestStatus = result.second, lastMessage = result.second) }
        return result
    }

    /** Agent & UI state report string. */
    fun formatAgentState(): String {
        refreshReadiness(probeShellAudio = false)
        val s = _state.value
        return buildString {
            appendLine("AI 电话状态：phase=${s.phase.name} · aiActive=${s.aiActive} · speaker=${s.speakerOn}")
            if (s.activeCallId != null) {
                appendLine("当前通话：call_id=${s.activeCallId} · number=${s.activeNumber ?: "未知"} · direction=${s.activeDirection?.name ?: "未知"}")
            }
            appendLine("功能就绪：enabled=${s.config.enabled} · phonePerm=${s.phonePermissionsGranted} · telecomCompanion=${s.telecomReady} · helper=${s.helperConnected} · voiceCreds=${s.config.credentialsConfigured}(bundled=${s.config.usingBundledCredentials}) · audioProbe=${s.audioProbe.ready}(direct=${s.audioProbe.direct},redirect=${s.audioProbe.redirect})")
            s.autoAnswerBlockedReason?.let { appendLine("自动代接阻塞提示：$it") }
            if (s.sims.isNotEmpty()) {
                appendLine("可用 SIM：${s.sims.joinToString(" | ") { "${it.id}(${it.label}${if (it.isDefault) ",默认" else ""})" }}")
            } else {
                appendLine("可用 SIM：未检测到或缺少电话权限")
            }
            if (s.liveTranscript.isNotEmpty()) {
                appendLine("近期转写：")
                s.liveTranscript.takeLast(6).forEach {
                    appendLine("- ${if (it.role == "assistant") "AI" else "对方"}: ${it.text}")
                }
            }
        }.trim()
    }

    /** Searches local Contacts for quick autocomplete inside the AI Dial Dialog when READ_CONTACTS is granted. */
    fun searchContacts(query: String, limit: Int = 8): List<Pair<String, String>> {
        if (app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val clean = query.trim()
        val out = LinkedHashMap<String, String>()
        runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            val selection = if (clean.isNotEmpty()) {
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
            } else null
            val args = if (clean.isNotEmpty()) arrayOf("%$clean%", "%$clean%") else null
            val sort = "${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC, ${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            app.contentResolver.query(uri, projection, selection, args, sort)?.use { cursor ->
                while (cursor.moveToNext() && out.size < limit) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    val num = SolCallPolicy.outgoingNumber(cursor.getString(1)?.trim().orEmpty()) ?: continue
                    if (name.isNotBlank() && num !in out) {
                        out[num] = name
                    }
                }
            }
        }
        return out.entries.map { (num, name) -> name to num }
    }

    /** Resolves a phone number OR contact display name (when READ_CONTACTS is granted). */
    fun lookupContactNumber(nameOrNumber: String): Pair<String, String?>? {
        val raw = nameOrNumber.trim()
        if (raw.isEmpty()) return null
        SolCallPolicy.outgoingNumber(raw)?.let { return it to null }
        if (app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            app.contentResolver.query(
                uri,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$raw%"),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val displayName = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.trim().orEmpty()
                    val normalized = SolCallPolicy.outgoingNumber(num)
                    if (normalized != null) {
                        return@runCatching normalized to displayName.ifBlank { null }
                    }
                }
                null
            }
        }.getOrNull()
    }

    /**
     * Initiates an outgoing AI carrier call via TelecomManager.
     * - Supports 5–15 digit numbers (including 10086/10010/95588/95338/12306) AND contact names!
     * - Automatically enables module, reconnects paired helper, prepares Telecom companion, and probes AUTO audio.
     * - ALWAYS attaches AI on `CallPhase.ACTIVE` even if `taskBrief == null`!
     */
    suspend fun dial(
        number: String,
        simId: String? = null,
        taskBrief: CallTaskBrief? = null,
    ): String = dialWithOutcome(number, simId, taskBrief).message

    /** Structured variant of [dial] that explicitly reports whether Telecom `placeCall` succeeded. */
    suspend fun dialWithOutcome(
        number: String,
        simId: String? = null,
        taskBrief: CallTaskBrief? = null,
    ): DialOutcome {
        if (!dialLock.tryLock()) return DialOutcome(false, "拨号正在处理中，请稍候")
        try {
            return dialLocked(number, simId, taskBrief)
        } finally {
            dialLock.unlock()
        }
    }

    private suspend fun dialLocked(
        number: String,
        simId: String? = null,
        taskBrief: CallTaskBrief? = null,
    ): DialOutcome {
        refreshReadiness(probeShellAudio = false)
        val resolvedPair = lookupContactNumber(number)
        val normalized = resolvedPair?.first
            ?: if (app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED &&
                number.none { it.isDigit() }
            ) {
                return DialOutcome(false, "需要先授予读取通讯录权限，才能按联系人姓名拨打「$number」（也可直接说出号码）")
            } else return DialOutcome(false, "拨号失败：无法识别号码「$number」（支持 5–15 位普通号码/客服号如 10086，或通讯录联系人姓名；不支持紧急号/USSD）")
        val resolvedContactName = resolvedPair.second

        if (isEmergencyNumber(normalized)) {
            return DialOutcome(false, "拨号失败：安全限制禁止 AI 拨打紧急救援号码（$normalized）")
        }
        if (!telecomAccess.hasPhonePermissions()) {
            return DialOutcome(false, "需要先授予拨打电话权限（电话 / 读取手机状态），请在系统设置中允许后再试")
        }
        if (liveCalls().isNotEmpty()) {
            val activeId = synchronized(callStateLock) { activeCall?.id }
            return DialOutcome(false, "当前已有进行中的通话（call_id=$activeId），请先处理当前通话")
        }
        val validatedTask = try {
            taskBrief?.validatedSnapshot()
        } catch (e: IllegalArgumentException) {
            return DialOutcome(false, "拨号参数无效：${e.message}")
        }

        // Auto-enable AI call module so explicit user/agent AI dial never silently skips AI attachment!
        if (!settings.state.value.enabled) {
            settings.setEnabled(true)
        }
        val creds = settings.resolveCredentials()
        val canUsePcmPipeline = isLocalNeuralCallFallbackReady() || isCloudPcmAsrCallFallbackReady()
        if ((creds == null || !creds.valid) && !canUsePcmPipeline) {
            return DialOutcome(false, "拨号失败：未检测到可用实时语音引擎，请先配置实时语音凭据、云端 ASR Key，或在设置中下载端侧离线语音识别模型")
        }

        // Best route: strictly require `uid=2000` Shell Helper for carrier-grade Direct/Redirect PCM audio!
        // Auto-heal via Binder ping + Harmony TCP + paired Wireless ADB before asking the user to pair.
        if (!ensureShellHelperConnected(6_000L)) {
            refreshReadiness(probeShellAudio = false)
            val msg = if (app.wirelessAdb.state.value.paired) {
                "尚未连上无线调试 Shell 助手：请确认手机已连 Wi-Fi 且系统「无线调试」开关已打开，再点上方「一键连接 Shell 助手」"
            } else {
                "AI 高清通话需连接无线调试 Shell 助手（直通运营商双向高清音频）：请点击上方「一键无线调试配对」完成自动配对"
            }
            _state.update { it.copy(lastMessage = msg) }
            return DialOutcome(false, msg)
        }

        // Auto-prepare Telecom companion registration if not yet ready this boot
        if (!telecomAccess.ready()) {
            val prepErr = withContext(Dispatchers.IO) { telecomAccess.prepare(app.bgHelper) }
            refreshReadiness(probeShellAudio = false)
            if (prepErr != null || !telecomAccess.ready()) {
                return DialOutcome(false, "拨号失败：电话伴侣未就绪（${prepErr ?: "请重试配置"}）")
            }
        }

        // Auto-probe carrier audio path so we know immediately if audio routing is supported
        val probe = probeAudio()
        if (!probe.ready) {
            return DialOutcome(false, "拨号失败：运营商通话音频未就绪（${probe.reason}）")
        }

        val sims = discoverSims(hasPerm = true)
        _state.update { it.copy(sims = sims) }
        val chosenSim = SolCallPolicy.chooseOutgoingSim(sims, simId, settings.state.value.defaultOutgoingSimId)
        val token = "sol_out_${UUID.randomUUID().toString().take(12)}"
        val extras = Bundle().apply {
            val handle = chosenSim?.let { simHandles.get()[it.id] }
            if (handle != null) {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }
            putBundle(
                TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS,
                Bundle().apply { putString(EXTRA_OUTGOING_TOKEN, token) },
            )
        }

        val dialSignal = CompletableDeferred<Boolean>()
        val staleDialSignal = synchronized(callStateLock) {
            val prev = pendingDialSignal
            pendingOutgoingNumber = normalized
            pendingOutgoingTask = validatedTask
            pendingOutgoingToken = token
            pendingOutgoingAiRequested = true
            pendingOutgoingCreatedAtMs = SystemClock.elapsedRealtime()
            pendingDialSignal = dialSignal
            prev
        }
        staleDialSignal?.complete(false)

        val tm = telecomManager
        if (tm == null) {
            clearPendingOutgoing()
            return DialOutcome(false, "系统拨号服务不可用")
        }
        val placed = runCatching {
            @Suppress("MissingPermission")
            tm.placeCall(Uri.fromParts("tel", normalized, null), extras)
            true
        }.getOrElse { err ->
            clearPendingOutgoing()
            val msg = if (err is SecurityException) {
                "需要先授予拨打电话权限，请在系统设置中允许后再试"
            } else {
                "系统拨号请求失败：${err.message}"
            }
            return DialOutcome(false, msg)
        }
        if (!placed) {
            clearPendingOutgoing()
            return DialOutcome(false, "系统拨号服务不可用")
        }

        // Wait up to 8s for SolInCallService.onCallAdded confirmation so we verify Telecom actually bound our companion!
        val boundConfirmed = withTimeoutOrNull(8_000L) { dialSignal.await() } == true
        val displayTarget = if (resolvedContactName != null) "$resolvedContactName ($normalized)" else normalized
        val msg = buildString {
            if (boundConfirmed) {
                append("✓ 已发起 AI 拨打：$displayTarget")
            } else {
                append("已向系统提交拨号：$displayTarget（等待系统电话伴侣回调）")
            }
            if (chosenSim != null) append(" · ${chosenSim.label}")
            if (validatedTask != null) append(" · 接通后按目标「${validatedTask.goal}」沟通")
            else append(" · 接通后 AI 自动接入通话")
        }
        _state.update { it.copy(lastMessage = msg) }
        return DialOutcome(true, msg)
    }

    /** Answers an incoming ringing call directly as human (suppressing AI auto-answer). */
    fun answerIncomingCall(callId: String? = null): String {
        val target = liveCalls().singleOrNull() ?: return "当前没有可接听的来电"
        if (callId != null && target.id != callId) {
            return "通话编号不匹配（当前 call_id=${target.id}）"
        }
        @Suppress("DEPRECATION")
        if (target.call.state != Call.STATE_RINGING) {
            return if (target.call.state == Call.STATE_ACTIVE) {
                "通话已经接通"
            } else {
                "当前通话状态不是振铃中（${target.phase}）"
            }
        }
        autoAnswerJob?.cancel()
        synchronized(callStateLock) {
            target.humanSuppressed = true
            target.aiPendingOnActive = false
            target.aiAutoAttempted = false
            target.aiResumeAfterSystemHold = false
        }
        runCatching { target.call.answer(VideoProfile.STATE_AUDIO_ONLY) }
            .onFailure {
                return if (it is SecurityException) "需要先授予接听电话权限，请在系统设置中允许后再试"
                else "接听来电失败：${it.message}"
            }
        val msg = "已接听来电（本人通话）"
        _state.update { it.copy(countdownSeconds = null, lastMessage = msg) }
        return msg
    }

    /** Answers an incoming ringing call and connects Sol AI voice assistant, or attaches AI to an active call. */
    fun answerWithAi(callId: String? = null): String {
        val target = liveCalls().singleOrNull() ?: return "当前没有可接听的来电"
        if (callId != null && target.id != callId) {
            return "通话编号不匹配（当前 call_id=${target.id}）"
        }
        @Suppress("DEPRECATION")
        if (target.call.state != Call.STATE_RINGING) {
            return if (target.call.state == Call.STATE_ACTIVE) {
                attachAiToActiveCall()
            } else {
                val ph = synchronized(callStateLock) { target.phase }
                "当前通话状态不是振铃中（$ph）"
            }
        }
        autoAnswerJob?.cancel()
        synchronized(callStateLock) {
            target.humanSuppressed = false
            target.aiPendingOnActive = true
            target.aiAutoAttempted = false
            target.aiResumeAfterSystemHold = false
            target.hadAi = true
        }
        runCatching { target.call.answer(VideoProfile.STATE_AUDIO_ONLY) }
            .onFailure {
                synchronized(callStateLock) {
                    target.aiPendingOnActive = false
                    target.hadAi = false
                }
                return if (it is SecurityException) "需要先授予接听电话权限，请在系统设置中允许后再试"
                else "接听指令失败：${it.message}"
            }
        val msg = "已接听来电，正在接入 AI 实时语音…"
        _state.update { it.copy(countdownSeconds = null, lastMessage = msg) }
        return msg
    }

    /** Attaches AI voice assistant to an already-active carrier call. */
    fun attachAiToActiveCall(): String {
        val target = liveCalls().singleOrNull() ?: return "当前没有进行中的运营商通话"
        @Suppress("DEPRECATION")
        if (target.call.state != Call.STATE_ACTIVE) {
            val ph = synchronized(callStateLock) { target.phase }
            return "通话尚未接通（当前状态：$ph）"
        }
        if (aiJob?.isActive == true) return "AI 已在接管当前通话"
        synchronized(callStateLock) {
            target.humanSuppressed = false
            target.aiPendingOnActive = false
            target.aiAutoAttempted = true
            target.aiResumeAfterSystemHold = false
        }
        startAiBridgeForCall(target)
        return "AI 语音助手正在接入当前通话"
    }

    /** Hands active call back to human user cleanly (releases AI bridge, suppresses re-attach, unmutes handset mic immediately). */
    fun takeover(callId: String? = null): String {
        val (current, currentPhase, leaseSnapshot) = synchronized(callStateLock) {
            val cur = activeCall
            if (callId != null && cur != null && cur.id != callId) {
                return "通话编号不匹配（当前 call_id=${cur.id}）"
            }
            if (cur != null) {
                cur.humanSuppressed = true
                cur.aiPendingOnActive = false
                cur.aiResumeAfterSystemHold = false
                cur.lastMeaningfulResult = "已交还人工接管"
            }
            Triple(cur, cur?.phase, activeMuteLease)
        }
        autoAnswerJob?.cancel()
        val wasAi = aiJob?.isActive == true || _state.value.aiActive
        val wasCountdown = _state.value.countdownSeconds != null
        // Immediately restore handset microphone (idempotent via TelecomMuteLease.beginRelease)
        // instead of waiting for async Shell IPC teardown.
        if (current != null) {
            releaseMuteLease(current.service, current.call, leaseSnapshot)
        }
        stopAiBridge("已交还人工接管")
        _state.update { it.copy(countdownSeconds = null) }
        if (wasAi && current != null && currentPhase == CallPhase.ACTIVE) {
            notifications.showHandoff("已停止 AI 语音并恢复手机麦克风，请直接通话")
        } else if (wasCountdown) {
            notifications.clearLive()
        }
        val msg = when {
            wasAi -> "已立即停止 AI 语音并恢复手机麦克风，请直接通话"
            wasCountdown -> "已取消本次自动代接，来电继续响铃"
            else -> "当前已处于人工通话状态"
        }
        _state.update { it.copy(lastMessage = msg) }
        return msg
    }

    /** Hangs up or rejects the current call cleanly. */
    fun hangup(callId: String? = null): String {
        val target = liveCalls().singleOrNull() ?: return "当前没有进行中的通话"
        if (callId != null && target.id != callId) {
            return "通话编号不匹配（当前 call_id=${target.id}）"
        }
        autoAnswerJob?.cancel()
        dtmfExecutor.cancelPending()
        val wasRinging = synchronized(callStateLock) {
            target.humanSuppressed = true
            target.aiPendingOnActive = false
            target.aiResumeAfterSystemHold = false
            val ringing = target.phase == CallPhase.RINGING
            if (target.lastMeaningfulResult.isNullOrBlank()) {
                target.lastMeaningfulResult = if (ringing) "已拒接来电" else "已主动挂断通话"
            }
            ringing
        }
        stopAiBridge("已主动挂断通话")
        val ok = target.service.rejectOrDisconnect(target.call)
        if (!ok) return "挂断失败，请在系统电话界面操作"
        val msg = if (wasRinging) "已拒接来电" else "已发送挂断指令"
        _state.update { it.copy(countdownSeconds = null, lastMessage = msg) }
        return msg
    }

    /** Explicitly sets speakerphone on or off during an active call via Telecom InCallService (awaits confirmation). */
    @Suppress("DEPRECATION")
    suspend fun setSpeakerphone(enabled: Boolean): Boolean {
        val target = liveCalls().singleOrNull() ?: return false
        val callState = target.call.state
        val callCanRouteAudio = isTrackedCall(target.call, target) &&
            target.service.tracks(target.call) &&
            (callState == Call.STATE_ACTIVE ||
                callState == Call.STATE_DIALING ||
                callState == Call.STATE_CONNECTING ||
                callState == Call.STATE_HOLDING)
        if (!callCanRouteAudio) {
            _state.update { it.copy(lastMessage = "未能切换免提音频通路（当前通话未建立音频通路）") }
            return false
        }
        val audioState = runCatching { target.service.callAudioState }.getOrNull()
        val currentEndpoint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { target.service.currentCallEndpoint }.getOrNull()
        } else {
            null
        }
        if (audioState == null && currentEndpoint == null) {
            _state.update { it.copy(lastMessage = "未能切换免提音频通路（Telecom 音频路由不可用）") }
            return false
        }
        if (audioState != null) {
            val supportedMask = audioState.supportedRouteMask
            val desiredMask = if (enabled) {
                CallAudioState.ROUTE_SPEAKER
            } else {
                CallAudioState.ROUTE_EARPIECE or
                    CallAudioState.ROUTE_WIRED_HEADSET or
                    CallAudioState.ROUTE_BLUETOOTH
            }
            if (supportedMask == 0 || (supportedMask and desiredMask) == 0) {
                val actualSpeaker = (audioState.route and CallAudioState.ROUTE_SPEAKER) != 0
                _state.update {
                    it.copy(
                        speakerOn = actualSpeaker,
                        lastMessage = "未能切换免提音频通路（当前设备不支持目标通话音频路由）",
                    )
                }
                return false
            }
        }
        val confirmed = target.service.setSpeakerphone(enabled)
        val liveEndpoint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { target.service.currentCallEndpoint }.getOrNull()
        } else {
            null
        }
        val liveAudioState = runCatching { target.service.callAudioState }.getOrNull()
        val nowSpeakerOn = when {
            confirmed -> target.service.speakerOn
            liveEndpoint != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                liveEndpoint.endpointType == CallEndpoint.TYPE_SPEAKER
            liveAudioState != null -> (liveAudioState.route and CallAudioState.ROUTE_SPEAKER) != 0
            else -> target.service.speakerOn
        }
        val matched = confirmed && nowSpeakerOn == enabled
        _state.update {
            it.copy(
                speakerOn = nowSpeakerOn,
                lastMessage = if (matched) {
                    if (nowSpeakerOn) "已开启免提" else "已切回听筒"
                } else {
                    "未能切换免提音频通路"
                },
            )
        }
        return matched
    }

    /** Toggles speakerphone during an active call via Telecom InCallService (async for UI clicks). */
    fun toggleSpeakerphone(): Boolean {
        if (liveCalls().singleOrNull() == null) return false
        val desired = !_state.value.speakerOn
        scope.launch { setSpeakerphone(desired) }
        return true
    }

    fun pauseAutoAnswer(minutes: Int): String {
        val clamped = minutes.coerceIn(1, SolCallPolicy.MAX_AUTO_ANSWER_PAUSE_MINUTES)
        settings.setAutoAnswerPausedUntil(System.currentTimeMillis() + clamped * 60_000L)
        autoAnswerJob?.cancel()
        val msg = "已暂停来电自动代接 $clamped 分钟"
        _state.update { it.copy(countdownSeconds = null, lastMessage = msg) }
        return msg
    }

    fun resumeAutoAnswer(): String {
        settings.setAutoAnswerPausedUntil(null)
        val msg = "已恢复来电自动代接"
        _state.update { it.copy(lastMessage = msg) }
        return msg
    }

    suspend fun retrySummary(recordId: String): String {
        val rec = history.state.value.firstOrNull { it.id == recordId }
            ?: return "找不到这条通话记录"
        if (rec.transcript.isEmpty()) return "该通话没有可用于总结的转写内容"
        history.setSummary(recordId, null, SummaryStatus.PENDING)
        val summary = withContext(Dispatchers.IO) {
            SolCallSummaryGenerator.summarize(app.mesh, rec)
        }
        history.setSummary(
            recordId,
            summary,
            if (summary != null) SummaryStatus.READY else SummaryStatus.FAILED,
        )
        return if (summary != null) {
            notifications.showCompleted(rec.id, rec.number, rec.direction, summary, summaryPending = false)
            "✓ 通话摘要已重新生成"
        } else {
            "✗ 摘要生成失败，请检查网络后重试"
        }
    }

    /**
     * Real-Time Live Call Whisper (Real-Time 1-Tap Live Call Steering):
     * Lets the user silently instruct the AI mid-call ("放门口", "开会稍后回电", "婉拒推销") so the
     * AI speaks it immediately in the caller's ear without the user saying a word!
     */
    fun injectLiveWhisper(instruction: String): String {
        val clean = instruction.trim().take(200)
        if (clean.isEmpty()) return "请输入要转达的指令"
        val current = synchronized(callStateLock) {
            activeCall?.takeIf { it.phase == CallPhase.ACTIVE && !it.humanSuppressed }
        }
        val live = activeVoiceSession.get()
        if (current == null || aiJob?.isActive != true || live == null || !_state.value.aiActive) {
            return "当前没有进行中的 AI 实时语音通话"
        }
        val sent = runCatching { live.sendGreeting(clean) }.getOrDefault(false)
        if (sent) {
            appendTranscript(current, "assistant", "【机主暗语】$clean")
            _state.update { it.copy(lastMessage = "✓ 已实时传话给 AI：$clean") }
            return "✓ AI 正在立即转达"
        }
        return "传话发送失败，实时通道可能已断开"
    }

    /** Resolves a phone number to a Contacts display name locally when READ_CONTACTS is granted. */
    private fun resolveContactDisplayName(number: String?): String? {
        val clean = number?.trim().orEmpty()
        if (clean.length < 3) return null
        if (app.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val lookupUri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(clean))
            app.contentResolver.query(lookupUri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    /**
     * Sends DTMF keypad digits during an active live call and awaits completion.
     * Returns `false` immediately when there is no active live call or digits are invalid/rejected.
     */
    suspend fun sendDtmfDigits(digits: String): Boolean {
        val cleanDigits = digits.filter { it in '0'..'9' || it == '*' || it == '#' }
        if (cleanDigits.isEmpty()) return false
        val target = liveCalls().singleOrNull() ?: return false
        @Suppress("DEPRECATION")
        if (!isTrackedCall(target.call, target) ||
            !target.service.tracks(target.call) ||
            target.call.state != Call.STATE_ACTIVE
        ) {
            return false
        }
        val result = dtmfExecutor.send(
            digits = cleanDigits,
            stillOwned = {
                @Suppress("DEPRECATION")
                isTrackedCall(target.call, target) &&
                    target.service.tracks(target.call) &&
                    target.call.state == Call.STATE_ACTIVE
            },
            play = { ch -> target.call.playDtmfTone(ch) },
            stop = { target.call.stopDtmfTone() },
        )
        _state.update { it.copy(lastMessage = "按键 $cleanDigits -> ${result.status} (${result.sentDigits}/${result.requestedDigits})") }
        return result.status == "submitted" &&
            result.sentDigits == result.requestedDigits &&
            result.requestedDigits > 0
    }

    /** Sends manual DTMF keypad digits during an active call; returns `false` immediately when no active call exists. */
    fun sendManualDtmf(digits: String): Boolean {
        val cleanDigits = digits.filter { it in '0'..'9' || it == '*' || it == '#' }
        if (cleanDigits.isEmpty()) return false
        val target = liveCalls().singleOrNull() ?: return false
        @Suppress("DEPRECATION")
        if (!isTrackedCall(target.call, target) ||
            !target.service.tracks(target.call) ||
            target.call.state != Call.STATE_ACTIVE ||
            dtmfExecutor.busy
        ) {
            return false
        }
        scope.launch {
            sendDtmfDigits(cleanDigits)
        }
        return true
    }

    // -------------------------------------------------------------------------
    // Telecom InCallService callbacks (Main thread)
    // -------------------------------------------------------------------------

    internal fun onSpeakerStateChanged(on: Boolean) {
        _state.update { it.copy(speakerOn = on) }
    }

    internal fun onCallAdded(service: SolInCallService, call: Call) {
        val number = extractNumber(call)
        val direction = extractDirection(call)
        val callId = "call_${UUID.randomUUID().toString().take(8)}"
        val initialPhase = mapPhase(call)

        var signalToComplete: CompletableDeferred<Boolean>? = null
        val (entry, isMultiCall) = synchronized(callStateLock) {
            val matchesPending = direction == CallDirection.OUTGOING &&
                pendingOutgoingAiRequested &&
                (SystemClock.elapsedRealtime() - pendingOutgoingCreatedAtMs) in 0L..35_000L &&
                matchesPendingOutgoingLocked(call, number)

            val matchedTask = if (matchesPending) pendingOutgoingTask else null
            if (matchesPending) {
                signalToComplete = clearPendingOutgoingLocked()
            }

            val created = TrackedCall(
                call = call,
                service = service,
                id = callId,
                direction = direction,
                number = number,
                createdAtMs = System.currentTimeMillis(),
                task = matchedTask,
                aiPendingOnActive = matchesPending,
                hadAi = matchesPending,
                phase = initialPhase,
            )
            trackedCalls[call] = created

            val live = liveCallsLocked()
            if (live.size > 1) {
                trackedCalls.values.forEach { it.aiResumeAfterSystemHold = false }
                created to true
            } else {
                activeCall = created
                created to false
            }
        }
        signalToComplete?.complete(true)

        if (isMultiCall) {
            // Multi-call safety: hand back AI immediately so we never clobber Call #1 or cross-route audio!
            autoAnswerJob?.cancel()
            stopAiBridge("检测到多路通话，AI 已交还系统拨号器")
            notifications.showHandoff("检测到多路通话，已安全交还系统电话")
            publishActiveCallState()
            return
        }

        _state.update { it.copy(scamAlert = null, activeContactName = null) }
        if (!number.isNullOrBlank()) {
            // Offload Contacts ContentResolver IPC off Main thread (onCallAdded runs on Main).
            val callIdForLookup = entry.id
            scope.launch(Dispatchers.IO) {
                val contactName = resolveContactDisplayName(number)
                if (!contactName.isNullOrBlank()) {
                    _state.update { cur ->
                        if (cur.activeCallId == callIdForLookup) cur.copy(activeContactName = contactName) else cur
                    }
                }
            }
        }
        publishActiveCallState()
        evaluateCallLifecycle(entry)
    }

    internal fun onCallChanged(service: SolInCallService, call: Call) {
        val observedNumber = extractNumber(call)
        val newPhase = mapPhase(call)
        val (entry, isMultiCall, isPrimaryNow) = synchronized(callStateLock) {
            val e = trackedCalls[call]?.takeIf { it.service === service } ?: return
            e.number = observedNumber ?: e.number
            if (newPhase == CallPhase.ACTIVE && e.activeAtMs == 0L) {
                e.activeAtMs = System.currentTimeMillis()
            }
            e.phase = newPhase

            if (liveCallsLocked().size > 1) {
                trackedCalls.values.forEach { it.aiResumeAfterSystemHold = false }
                Triple(e, true, false)
            } else if (activeCall === e || activeCall == null) {
                activeCall = e
                Triple(e, false, true)
            } else {
                Triple(e, false, false)
            }
        }
        dtmfExecutor.invalidate()

        if (isMultiCall) {
            autoAnswerJob?.cancel()
            stopAiBridge("检测到多路通话，AI 已交还系统拨号器")
            publishActiveCallState()
            return
        }

        if (isPrimaryNow) {
            publishActiveCallState()
            evaluateCallLifecycle(entry)
        }
    }

    internal fun onCallRemoved(service: SolInCallService, call: Call) {
        val endedAt = System.currentTimeMillis()
        val removedSnapshot = synchronized(callStateLock) {
            val e = trackedCalls.remove(call)?.takeIf { it.service === service } ?: return
            e.aiResumeAfterSystemHold = false
            val wasPrimary = activeCall === e
            if (wasPrimary) {
                activeCall = liveCallsLocked().singleOrNull()
            }
            val startedAt = e.activeAtMs.takeIf { it > 0L } ?: e.createdAtMs
            val shouldCheckPersist = !e.historyPersisted
            RemovedCallSnapshot(
                entry = e,
                wasPrimary = wasPrimary,
                startedAt = startedAt,
                number = e.number,
                direction = e.direction,
                hadAi = e.hadAi,
                humanSuppressed = e.humanSuppressed,
                lastMeaningfulResult = e.lastMeaningfulResult,
                counters = e.counters,
                task = e.task,
                shouldCheckPersist = shouldCheckPersist,
            )
        }
        val entry = removedSnapshot.entry
        val finalTranscript = synchronized(transcriptLock) { entry.transcriptLines.toList() }
        val report = removedSnapshot.counters?.recordReport()
        val liveMsg = if (removedSnapshot.wasPrimary) {
            _state.value.lastMessage?.takeIf {
                it.isNotBlank() && it != "通话正在结束" && it != "通话已结束" && it != "AI 正在实时通话中…"
            }
        } else null
        val resultText = removedSnapshot.lastMeaningfulResult?.takeIf { it.isNotBlank() }
            ?: liveMsg
            ?: when {
                removedSnapshot.humanSuppressed -> "已交还人工接管后挂断"
                removedSnapshot.hadAi -> "AI 已完成通话"
                else -> "通话已结束"
            }

        if (removedSnapshot.wasPrimary) {
            autoAnswerJob?.cancel()
            dtmfExecutor.cancelPending()
            stopAiBridge("通话已结束")
            activeVoiceSession.set(null)
            _state.update { it.copy(scamAlert = null, activeContactName = null) }
            notifications.clearLive()
        }
        publishActiveCallState()

        val shouldPersistNow = removedSnapshot.shouldCheckPersist &&
            (removedSnapshot.hadAi || finalTranscript.isNotEmpty() || removedSnapshot.task != null) &&
            synchronized(callStateLock) {
                if (!entry.historyPersisted) {
                    entry.historyPersisted = true
                    true
                } else {
                    false
                }
            }
        // Always persist per-call history once, even if a second call superseded activeCall while Call #1 was disconnecting!
        if (shouldPersistNow) {
            val shouldSummarize = settings.state.value.summaryEnabled && finalTranscript.isNotEmpty()
            val record = CallRecord(
                id = entry.id,
                number = removedSnapshot.number,
                direction = removedSnapshot.direction,
                startedAtMs = removedSnapshot.startedAt,
                endedAtMs = endedAt,
                result = resultText,
                transcript = finalTranscript,
                handled = removedSnapshot.hadAi,
                task = removedSnapshot.task,
                audioReport = report,
                summaryStatus = if (shouldSummarize) SummaryStatus.PENDING else SummaryStatus.NOT_REQUESTED,
            )
            scope.launch {
                history.append(record)
                notifications.showCompleted(
                    callId = record.id,
                    number = record.number,
                    direction = record.direction,
                    summary = null,
                    summaryPending = shouldSummarize,
                    resultFallback = resultText,
                )
                var finalSummary: CallSummary? = null
                if (shouldSummarize) {
                    finalSummary = withContext(Dispatchers.IO) {
                        SolCallSummaryGenerator.summarize(app.mesh, record)
                    }
                    history.setSummary(
                        record.id,
                        finalSummary,
                        if (finalSummary != null) SummaryStatus.READY else SummaryStatus.FAILED,
                    )
                    notifications.showCompleted(
                        callId = record.id,
                        number = record.number,
                        direction = record.direction,
                        summary = finalSummary,
                        summaryPending = false,
                        resultFallback = resultText,
                    )
                }
                // Proactively notify Personal Assistant about finished AI call!
                runCatching {
                    app.personalTwin.onAiCallFinished(
                        number = record.number ?: "未知号码",
                        direction = record.direction,
                        result = resultText,
                        summary = finalSummary?.conclusion ?: finalSummary?.purpose,
                        transcriptCount = finalTranscript.size,
                    )
                }
            }
        }
    }

    private data class RemovedCallSnapshot(
        val entry: TrackedCall,
        val wasPrimary: Boolean,
        val startedAt: Long,
        val number: String?,
        val direction: CallDirection,
        val hadAi: Boolean,
        val humanSuppressed: Boolean,
        val lastMeaningfulResult: String?,
        val counters: CallMediaCounters?,
        val task: CallTaskBrief?,
        val shouldCheckPersist: Boolean,
    )

    internal fun onTelecomMuteChanged(service: SolInCallService, muted: Boolean) {
        val triggeredManualHandoff = synchronized(callStateLock) {
            val current = activeCall ?: return
            if (current.service !== service) return
            val lease = activeMuteLease ?: return
            if (lease.observeTelecomMute(muted)) {
                current.humanSuppressed = true
                current.aiPendingOnActive = false
                current.aiResumeAfterSystemHold = false
                current.lastMeaningfulResult = "机主手动接管通话"
                true
            } else {
                false
            }
        }
        if (triggeredManualHandoff) {
            stopAiBridge("您已手动解除静音，AI 已交还通话")
            notifications.showHandoff("检测到手动解除静音，AI 已将通话交还给您")
        }
    }

    // -------------------------------------------------------------------------
    // Internal AI Voice Bridge Orchestration
    // -------------------------------------------------------------------------

    private fun evaluateCallLifecycle(entry: TrackedCall) {
        val cfg = settings.state.value
        val (phase, number) = synchronized(callStateLock) { entry.phase to entry.number }
        when (phase) {
            CallPhase.RINGING -> {
                val shouldScheduleAuto = synchronized(callStateLock) {
                    if (entry.direction == CallDirection.INCOMING &&
                        !entry.humanSuppressed &&
                        !entry.autoAnswerTried &&
                        autoAnswerJob?.isActive != true &&
                        SolCallPolicy.callerAllowed(cfg, entry.number, hasVoiceBrain = hasVoiceBrain(cfg))
                    ) {
                        entry.autoAnswerTried = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldScheduleAuto) {
                    scheduleAutoAnswer(entry, cfg)
                } else if (entry.direction == CallDirection.INCOMING) {
                    notifications.showLive(
                        callId = entry.id,
                        title = "来电 · ${number ?: "未知号码"}",
                        message = "点击「AI 接听」可由 Sol 立即代接",
                        ringing = true,
                        aiActive = false,
                        countdownActive = false,
                    )
                }
            }
            CallPhase.ACTIVE -> {
                autoAnswerJob?.cancel()
                val shouldStartBridge = synchronized(callStateLock) {
                    val shouldInitialAttach = !entry.humanSuppressed &&
                        !entry.aiAutoAttempted &&
                        entry.aiPendingOnActive
                    val shouldResumeFromHold = !entry.humanSuppressed &&
                        entry.aiResumeAfterSystemHold
                    if ((shouldInitialAttach || shouldResumeFromHold) && aiJob?.isActive != true) {
                        entry.aiPendingOnActive = false
                        entry.aiAutoAttempted = true
                        entry.aiResumeAfterSystemHold = false
                        true
                    } else {
                        false
                    }
                }
                if (shouldStartBridge) {
                    startAiBridgeForCall(entry)
                }
            }
            CallPhase.HOLDING -> {
                if (aiJob?.isActive == true || _state.value.aiActive) {
                    synchronized(callStateLock) {
                        entry.aiResumeAfterSystemHold = !entry.humanSuppressed
                    }
                    stopAiBridge("通话已保持，AI 音频已暂停")
                }
            }
            CallPhase.DISCONNECTING -> {
                synchronized(callStateLock) {
                    entry.aiResumeAfterSystemHold = false
                }
                autoAnswerJob?.cancel()
                dtmfExecutor.cancelPending()
                stopAiBridge("通话正在结束")
                if (liveCalls().isEmpty()) notifications.clearLive()
            }
            else -> Unit
        }
    }

    private fun scheduleAutoAnswer(entry: TrackedCall, initialCfg: CallConfig) {
        autoAnswerJob?.cancel()
        autoAnswerJob = scope.launch {
            val delaySec = initialCfg.autoAnswerDelaySeconds
            for (rem in delaySec downTo 1) {
                val (stillRingingEligible, currentNumber) = synchronized(callStateLock) {
                    val eligible = activeCall === entry &&
                        !entry.humanSuppressed &&
                        entry.phase == CallPhase.RINGING
                    eligible to entry.number
                }
                if (!stillRingingEligible ||
                    !SolCallPolicy.callerAllowed(settings.state.value, currentNumber, hasVoiceBrain = hasVoiceBrain())
                ) {
                    _state.update { it.copy(countdownSeconds = null) }
                    return@launch
                }
                val msg = "来电 ${currentNumber ?: "未知号码"}，${rem} 秒后 AI 自动接听"
                _state.update {
                    it.copy(
                        autoAnswerStage = CallAutoAnswerStage.COUNTDOWN,
                        countdownSeconds = rem,
                        lastMessage = msg,
                    )
                }
                notifications.showLive(
                    callId = entry.id,
                    title = "Sol AI 自动代接倒计时",
                    message = msg,
                    ringing = true,
                    aiActive = false,
                    countdownActive = true,
                )
                delay(1_000L)
            }
            _state.update { it.copy(countdownSeconds = null, autoAnswerStage = CallAutoAnswerStage.ANSWERING) }
            val readyToAnswer = synchronized(callStateLock) {
                if (activeCall === entry &&
                    !entry.humanSuppressed &&
                    entry.phase == CallPhase.RINGING &&
                    SolCallPolicy.callerAllowed(settings.state.value, entry.number, hasVoiceBrain = hasVoiceBrain())
                ) {
                    entry.aiPendingOnActive = true
                    entry.aiAutoAttempted = false
                    entry.hadAi = true
                    true
                } else {
                    false
                }
            }
            if (readyToAnswer) {
                runCatching { entry.call.answer(VideoProfile.STATE_AUDIO_ONLY) }.onFailure { err ->
                    android.util.Log.w("SolCallRuntime", "scheduleAutoAnswer failed: ${err.message}", err)
                    synchronized(callStateLock) {
                        entry.aiPendingOnActive = false
                        entry.hadAi = false
                    }
                    val msg = if (err is SecurityException) {
                        "缺少接听电话权限（ANSWER_PHONE_CALLS），请在系统设置中授权后再试"
                    } else {
                        "自动接听失败：${err.message ?: err.javaClass.simpleName}"
                    }
                    _state.update { it.copy(lastMessage = msg) }
                }
            }
        }
    }

    private fun startAiBridgeForCall(entry: TrackedCall) {
        val cfg = settings.state.value
        val creds = settings.resolveCredentials()
        // Only engage on-device local neural PCM pipeline when a real local PCM ASR model
        // (SenseVoice ONNX) is downloaded, or as fallback to BYOK Cloud PCM ASR when no Realtime S2S creds exist.
        // Out of the box (no SenseVoice downloaded), built-in Seeduplex 3.0 Realtime S2S runs cleanly!
        val useLocalNeural = isLocalNeuralCallFallbackReady() && !hasExplicitCustomCloudVoice(cfg)
        val useCloudRealtime = !useLocalNeural && creds != null && creds.valid
        val useCloudPcmFallback = !useLocalNeural && !useCloudRealtime && isCloudPcmAsrCallFallbackReady()
        if (!useCloudRealtime && !useLocalNeural && !useCloudPcmFallback) {
            _state.update { it.copy(lastMessage = "暂无可用的通话语音引擎，请配置实时语音凭据、云端 ASR Key，或在设置中下载端侧离线语音识别模型") }
            return
        }

        val service = entry.service
        val call = entry.call
        val runId = bridgeRunSeq.incrementAndGet()
        val prevJob: Job? = synchronized(callStateLock) {
            entry.hadAi = true
            val prev = aiJob ?: drainingAiJob
            activeBridgeRunId = runId
            if (prev != null) {
                drainingAiJob = prev
            }
            prev
        }
        prevJob?.cancel()
        val launchedJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val myJob = currentCoroutineContext()[Job]
            // Serialize stop -> NonCancellable cleanup -> restart by awaiting the previous bridge job!
            if (prevJob != null && prevJob !== myJob) {
                runCatching { withTimeoutOrNull(3_000L) { prevJob.join() } }
                synchronized(callStateLock) {
                    if (drainingAiJob === prevJob) drainingAiJob = null
                }
            }
            val owner = Binder()
            val counters = CallMediaCounters()
            val stillValid = synchronized(callStateLock) {
                val ok = activeBridgeRunId == runId && activeCall === entry && !entry.humanSuppressed
                if (!ok) {
                    if (aiJob === myJob) aiJob = null
                } else {
                    activeAudioOwner = owner
                    entry.counters = counters
                }
                ok
            }
            @Suppress("DEPRECATION")
            if (!stillValid || !service.tracks(call) || call.state != Call.STATE_ACTIVE) {
                synchronized(callStateLock) {
                    if (activeAudioOwner === owner) activeAudioOwner = null
                    if (aiJob === myJob) aiJob = null
                    if (activeBridgeRunId == runId) activeBridgeRunId = 0L
                }
                return@launch
            }
            var lease: TelecomMuteLease? = null
            var session: CallRealtimeSession? = null
            var downlinkPfd: ParcelFileDescriptor? = null
            var uplinkPfd: ParcelFileDescriptor? = null
            val wakeLock = acquireCallWakeLock(cfg.maxCallSeconds)
            try {
                if (!ensureShellHelperConnected(3_500L)) {
                    throw CallMediaFailure("尚未连接无线调试 Shell 助手，无法直通运营商高清双向音频（请先配对连接无线调试）")
                }
                _state.update { it.copy(aiActive = true, lastMessage = "正在并发接入 Shell 运营商高清音频与 AI 语音…") }
                notifications.showLive(
                    callId = entry.id,
                    title = "Sol AI 通话中 · ${entry.number ?: "未知号码"}",
                    message = if (useCloudRealtime) "正在建立 Shell 高清内录与实时语音…" else "正在建立 Shell 高清内录与端侧神经语音…",
                    ringing = false,
                    aiActive = true,
                    countdownActive = false,
                )

                val endpoint = if (cfg.voiceProtocol == CallVoiceProtocol.OPENAI_REALTIME) {
                    OpenAiCallProtocol.ENDPOINT
                } else {
                    VolcRealtimeProtocol.ENDPOINT
                }
                val prompt = SolCallPolicy.prompt(
                    custom = cfg.systemPrompt,
                    direction = entry.direction,
                    task = entry.task,
                )

                // PARALLEL FAST PICKUP (~600-900ms faster first greeting!):
                // Connect Volcengine Seeduplex 3.0 / OpenAI Realtime OR Local Neural Call Session concurrently
                // while Telecom enters MODE_IN_CALL, mutes handset mic, and opens Shell carrier PCM pipes!
                coroutineScope {
                    val earlyVoiceSession = java.util.concurrent.atomic.AtomicReference<CallRealtimeSession?>(null)
                    val voiceTask = async(Dispatchers.IO) {
                        val connected: CallRealtimeSession = if (useCloudRealtime && creds != null) {
                            VolcRealtimeClient(endpoint).connect(
                                credentials = creds,
                                config = VolcRealtimeConfig(
                                    systemPrompt = prompt,
                                    speaker = cfg.speaker,
                                    model = cfg.model,
                                    enablePhoneDtmf = true,
                                    protocol = cfg.voiceProtocol,
                                ),
                            )
                        } else {
                            val local = SolLocalNeuralCallSession(
                                asr = localCallAsr,
                                tts = localCallTts,
                                mesh = app.mesh,
                                systemPrompt = prompt,
                                vadEngine = localCallVad,
                                denoiserEngine = localCallDenoiser,
                            )
                            if (!local.initialize()) {
                                local.close()
                                throw CallMediaFailure("实时语音引擎初始化失败")
                            }
                            local
                        }
                        earlyVoiceSession.set(connected)
                        connected.setMuted(true)
                        connected
                    }

                    try {
                        // 1. Await stable MODE_IN_CALL & mute baseline, then lease handset mute via Telecom
                        service.seedMuteFromAudioStateIfUnset()
                        lease = awaitTelecomMuteBaseline(
                            isCurrent = {
                                @Suppress("DEPRECATION")
                                val activeOk = synchronized(callStateLock) {
                                    activeCall === entry && !entry.humanSuppressed
                                }
                                activeOk && service.tracks(call) && call.state == Call.STATE_ACTIVE
                            },
                            nowMs = SystemClock::elapsedRealtime,
                            sample = {
                                TelecomMuteBaseline(
                                    cellularModeReady = audioManager?.mode == AudioManager.MODE_IN_CALL,
                                    telecomMuted = service.telecomMuted,
                                    hardwareMuted = audioManager?.isMicrophoneMute,
                                    observationRevision = service.muteObservationRevision,
                                )
                            },
                        )
                        synchronized(callStateLock) {
                            activeMuteLease = lease
                            activeMuteLeaseRunId = runId
                        }
                        if (lease!!.needsMuteRequest) {
                            lease!!.markMuteRequested()
                            check(service.requestMute(call, true)) { "Telecom 拒绝静音手机麦克风，AI 未接入音频" }
                            val muteOk = withTimeoutOrNull(1_800L) {
                                while (!lease!!.isConfirmed(service.telecomMuted, audioManager?.isMicrophoneMute)) {
                                    delay(25L)
                                }
                                true
                            } == true
                            check(muteOk) { "手机麦克风静音未生效，AI 未接入音频" }
                        }

                        // 2. Open carrier PCM pipes (AUTO tries Direct -> Redirect seamlessly; NonCancellable PFD adoption!)
                        val modeInt = when (cfg.audioMode) {
                            CallAudioMode.AUTO -> SolShellCallAudio.AUTO
                            CallAudioMode.DIRECT -> SolShellCallAudio.DIRECT
                            CallAudioMode.REDIRECT -> SolShellCallAudio.REDIRECT
                        }
                        val openDeadline = SystemClock.elapsedRealtime() + 2_500L
                        while (true) {
                            val res = withContext(NonCancellable + Dispatchers.IO) {
                                val r = app.bgHelper.openCallAudio(modeInt, owner)
                                if (r != null && r.getBoolean("ready", false)) {
                                    @Suppress("DEPRECATION")
                                    downlinkPfd = r.getParcelable("downlink")
                                    @Suppress("DEPRECATION")
                                    uplinkPfd = r.getParcelable("uplink")
                                }
                                r
                            }
                            if (res != null && res.getBoolean("ready", false)) break
                            val errCode = res?.getString("errorCode")
                            val remaining = openDeadline - SystemClock.elapsedRealtime()
                            if (errCode != "cellular_audio_not_ready" || remaining <= 0L) {
                                val reason = shellAudioStopDiagnostic(res?.getString("reason"))
                                    ?: res?.getString("reason")?.takeIf { it.isNotBlank() }
                                    ?: "无法打开运营商通话音频通路"
                                throw CallMediaFailure(reason)
                            }
                            delay(minOf(50L, remaining))
                        }
                        if (downlinkPfd == null || uplinkPfd == null) {
                            throw CallMediaFailure("运营商音频管道句柄缺失")
                        }

                        // 3. Await parallel WebSocket handshake completion
                        session = voiceTask.await()
                    } catch (e: Throwable) {
                        voiceTask.cancel()
                        runCatching { earlyVoiceSession.get()?.close() }
                        throw e
                    }
                }

                val liveSession = session ?: throw CallMediaFailure("实时语音连接未建立")
                activeVoiceSession.set(liveSession)
                val dl = downlinkPfd ?: throw CallMediaFailure("运营商下行管道缺失")
                val ul = uplinkPfd ?: throw CallMediaFailure("运营商上行管道缺失")

                val callerLabel = _state.value.activeContactName?.let { "$it (${entry.number ?: ""})" } ?: (entry.number ?: "未知号码")
                _state.update { it.copy(aiActive = true, lastMessage = "AI 正在实时通话中…") }
                notifications.showLive(
                    callId = entry.id,
                    title = "Sol AI 通话中 · $callerLabel",
                    message = "双向实时语音通话中 · 点「人工接管」可随时接手",
                    ringing = false,
                    aiActive = true,
                    countdownActive = false,
                )

                // 4. Run bidirectional PCM bridge + active shell audio health watchdog!
                val greeting = SolCallPolicy.spokenGreeting(cfg.greeting, hasTask = entry.task != null)
                val dtmfBudget = CallDtmfBudget()
                val bridge = SolCallPcmBridge(
                    capture = ParcelFileDescriptor.AutoCloseInputStream(dl),
                    playback = ParcelFileDescriptor.AutoCloseOutputStream(ul),
                    interruptPlayback = {
                        withContext(Dispatchers.IO) { app.bgHelper.flushCallAudio(owner) }
                    },
                    onForceClosePipes = {
                        // Immediately close the remote Shell pipe ends so blocked Linux pipe read(2) unblocks without deadlock!
                        scope.launch(Dispatchers.IO) { app.bgHelper.stopCallAudio(owner) }
                    },
                )

                val completedInBudget = withTimeoutOrNull(cfg.maxCallSeconds * 1_000L) {
                    coroutineScope {
                        val audioWatchdog = launch {
                            var lastDownBytes = -1L
                            var stalledTicks = 0
                            while (true) {
                                delay(1_200L)
                                val stats = withContext(Dispatchers.IO) { app.bgHelper.callAudioStats(owner) }
                                if (stats?.getBoolean("active", false) != true) {
                                    throw CallMediaFailure(
                                        shellAudioStopDiagnostic(stats?.getString("reason"))
                                            ?: "运营商双向音频已停止，已交还系统",
                                    )
                                }
                                val downBytes = stats.getLong("downBytes", 0L)
                                if (lastDownBytes >= 0L && downBytes == lastDownBytes) {
                                    stalledTicks++
                                    if (stalledTicks >= 3) {
                                        throw CallMediaFailure("运营商下行音频无进展，已交还系统")
                                    }
                                } else {
                                    stalledTicks = 0
                                }
                                lastDownBytes = downBytes
                            }
                        }
                        try {
                            bridge.run(
                                session = liveSession,
                                greeting = greeting,
                                counters = counters,
                                onTranscript = { role, text ->
                                    appendTranscript(entry, role, text)
                                    if (role == "caller") {
                                        val window = synchronized(transcriptLock) {
                                            entry.recentCallerUtterances.addLast(text.trim())
                                            while (entry.recentCallerUtterances.size > 4) entry.recentCallerUtterances.removeFirst()
                                            entry.recentCallerUtterances.toList()
                                        }
                                        val warn = SolCallScamShield.detectWarningInWindow(window)
                                        if (warn != null) {
                                            _state.update { it.copy(scamAlert = warn, lastMessage = warn) }
                                            notifications.showLive(
                                                callId = entry.id,
                                                title = "🚨 疑似诈骗来电拦截预警",
                                                message = warn,
                                                ringing = false,
                                                aiActive = true,
                                                countdownActive = false,
                                            )
                                            val shouldSendWhisper = synchronized(callStateLock) {
                                                if (!entry.scamWhisperSent) {
                                                    entry.scamWhisperSent = true
                                                    true
                                                } else {
                                                    false
                                                }
                                            }
                                            if (shouldSendWhisper) {
                                                runCatching {
                                                    liveSession.sendGreeting("抱歉，我们不会透露任何验证码、密码或开启屏幕共享，也不办理任何转账操作，再见。")
                                                }
                                            }
                                        }
                                    }
                                },
                                playedOutputFrames = {
                                    withContext(Dispatchers.IO) {
                                        val stats = app.bgHelper.callAudioStats(owner)
                                        if (stats?.getBoolean("upPlaybackHeadFresh") == true &&
                                            stats.getBoolean("upPlaybackRouteReady")
                                        ) {
                                            (stats.getLong("upPlaybackHeadFrames", 0L) - stats.getLong("upPlaybackPrimeFrames", 0L))
                                                .coerceIn(0L, stats.getLong("upPlaybackEpochDataBytes", 0L) / 2L)
                                        } else {
                                            0L
                                        }
                                    }
                                },
                                awaitFarewellDrain = { fence ->
                                    awaitFarewellPlaybackDrain(owner, fence)
                                },
                                commitFarewell = {
                                    runCatching { service.rejectOrDisconnect(call) }.getOrDefault(false)
                                },
                                sendDtmf = { digits ->
                                    dtmfExecutor.send(
                                        digits = digits,
                                        stillOwned = {
                                            @Suppress("DEPRECATION")
                                            val activeOk = synchronized(callStateLock) {
                                                activeCall === entry && !entry.humanSuppressed
                                            }
                                            activeOk && service.tracks(call) && call.state == Call.STATE_ACTIVE
                                        },
                                        play = { ch -> call.playDtmfTone(ch) },
                                        stop = { call.stopDtmfTone() },
                                        budget = dtmfBudget,
                                    )
                                },
                            )
                        } finally {
                            activeVoiceSession.compareAndSet(liveSession, null)
                            audioWatchdog.cancel()
                        }
                    }
                    true
                }
                if (completedInBudget == null) {
                    val timeoutMsg = "已达最长通话时长（${cfg.maxCallSeconds}秒），已交还系统"
                    synchronized(callStateLock) {
                        entry.lastMeaningfulResult = timeoutMsg
                    }
                    _state.update { it.copy(lastMessage = timeoutMsg) }
                    notifications.showHandoff("已达最长通话时长（${cfg.maxCallSeconds}秒），通话已交还人工")
                }
            } catch (ce: CancellationException) {
                // Normal hangup or human takeover — rethrow to preserve structured concurrency (cleanup runs in finally)
                throw ce
            } catch (e: Exception) {
                val statsReason = withContext(NonCancellable + Dispatchers.IO) {
                    app.bgHelper.callAudioStats(owner)?.getString("reason")
                }
                val rawMsg = e.message.orEmpty()
                val friendly = when {
                    "待播音频积压" in rawMsg -> "设备音频通道跟不上，已自动交还系统人工通话"
                    else -> shellAudioStopDiagnostic(statsReason) ?: rawMsg.ifBlank { "AI 通话连接中断，已交还系统" }
                }
                val isStillActive = synchronized(callStateLock) {
                    entry.lastMeaningfulResult = friendly
                    entry.phase == CallPhase.ACTIVE
                }
                _state.update { it.copy(lastMessage = friendly) }
                if (isStillActive) {
                    notifications.showHandoff(friendly)
                }
            } finally {
                withContext(NonCancellable) {
                    session?.let { s ->
                        activeVoiceSession.compareAndSet(s, null)
                        runCatching { s.close() }
                    }
                    runCatching { downlinkPfd?.close() }
                    runCatching { uplinkPfd?.close() }
                    withContext(Dispatchers.IO) {
                        val finalStats = app.bgHelper.callAudioStats(owner)
                        finalStats?.getLong("upBytes", -1L)?.takeIf { it >= 0L }?.let { counters.outputShellAccepted(it) }
                        app.bgHelper.stopCallAudio(owner)
                    }
                    val (stillCurrent, noActiveOwner) = synchronized(callStateLock) {
                        val cur = activeBridgeRunId == runId && (activeAudioOwner === owner || aiJob === myJob)
                        if (activeAudioOwner === owner) activeAudioOwner = null
                        if (aiJob === myJob) aiJob = null
                        if (drainingAiJob === myJob) drainingAiJob = null
                        if (activeBridgeRunId == runId) activeBridgeRunId = 0L
                        cur to (activeAudioOwner == null)
                    }
                    releaseMuteLease(service, call, lease, leaseRunId = runId)
                    releaseSpecificWakeLock(wakeLock)
                    if (stillCurrent || noActiveOwner) {
                        _state.update { it.copy(aiActive = false) }
                    }
                }
            }
        }
        val shouldStart = synchronized(callStateLock) {
            if (activeBridgeRunId == runId) {
                aiJob = launchedJob
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            launchedJob.start()
        } else {
            launchedJob.cancel()
        }
    }

    private suspend fun awaitFarewellPlaybackDrain(owner: IBinder, fence: CallFarewellFence): Boolean {
        return withTimeoutOrNull(10_000L) {
            suspend fun reached(): Boolean {
                val stats = withContext(Dispatchers.IO) { app.bgHelper.callAudioStats(owner) } ?: return false
                return stats.getBoolean("active", false) && fence.reached(
                    playedEpoch = stats.getLong("upPlaybackEpoch", -1L),
                    acceptedBytes = stats.getLong("upPlaybackEpochDataBytes", -1L),
                    primeFrames = stats.getLong("upPlaybackPrimeFrames", -1L),
                    playedFrames = stats.getLong("upPlaybackHeadFrames", -1L),
                    fresh = stats.getBoolean("upPlaybackHeadFresh", false),
                    routed = stats.getBoolean("upPlaybackRouteReady", false),
                )
            }
            while (!reached()) delay(80L)
            // Keep collector live through quiet tail so any follow-up from the caller cancels hangup cleanly!
            delay(if (fence.explicit) 1_000L else 3_000L)
            reached()
        } == true
    }

    private fun releaseMuteLease(
        service: SolInCallService,
        call: Call,
        lease: TelecomMuteLease?,
        leaseRunId: Long? = null,
    ) {
        val supersededByNewerBridge = leaseRunId != null &&
            activeBridgeRunId != 0L &&
            activeBridgeRunId != leaseRunId
        val sameCall = synchronized(callStateLock) {
            if (activeMuteLease === lease) {
                activeMuteLease = null
                activeMuteLeaseRunId = 0L
            }
            activeCall?.call === call
        } && service.tracks(call)
        if (lease == null) return
        if (supersededByNewerBridge) {
            // Newer bridge (e.g., hold -> unhold resume) now owns this call's mute lease; never unmute under it!
            lease.beginRelease(sameCall = false)
            return
        }
        val action = lease.beginRelease(sameCall)
        if (action == TelecomMuteLease.Release.REQUEST_UNMUTE) {
            runCatching { service.requestMute(call, false) }
        }
    }

    private fun stopAiBridge(message: String? = null) {
        val (prevJob, owner) = synchronized(callStateLock) {
            val j = aiJob
            val o = activeAudioOwner
            activeAudioOwner = null
            activeBridgeRunId = 0L
            if (j != null) {
                drainingAiJob = j
            }
            aiJob = null
            j to o
        }
        prevJob?.cancel()
        releaseCallWakeLock()
        if (owner != null) {
            scope.launch(Dispatchers.IO) { app.bgHelper.stopCallAudio(owner) }
        }
        _state.update { it.copy(aiActive = false, lastMessage = message ?: it.lastMessage) }
    }

    private fun acquireCallWakeLock(maxCallSeconds: Int): PowerManager.WakeLock? {
        releaseCallWakeLock()
        return runCatching {
            val pm = app.getSystemService(PowerManager::class.java) ?: return null
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SolNext:ActiveAiCall").apply {
                setReferenceCounted(false)
                acquire(((maxCallSeconds + 30) * 1_000L).coerceIn(60_000L, 15 * 60_000L))
            }
            val prev = synchronized(callStateLock) {
                val old = activeWakeLock
                activeWakeLock = wl
                old
            }
            if (prev != null && prev !== wl) {
                runCatching { if (prev.isHeld) prev.release() }
            }
            wl
        }.getOrNull()
    }

    private fun releaseSpecificWakeLock(wl: PowerManager.WakeLock?) {
        if (wl == null) return
        synchronized(callStateLock) {
            if (activeWakeLock === wl) activeWakeLock = null
        }
        runCatching { if (wl.isHeld) wl.release() }
    }

    private fun releaseCallWakeLock() {
        val wl = synchronized(callStateLock) {
            val prev = activeWakeLock
            activeWakeLock = null
            prev
        } ?: return
        runCatching { if (wl.isHeld) wl.release() }
    }

    private fun appendTranscript(entry: TrackedCall, role: String, text: String) {
        val clean = text.trim().take(SolCallHistory.MAX_LINE_LENGTH)
        if (clean.isEmpty()) return
        val line = CallTranscriptLine(role, clean)
        val snapshot = synchronized(transcriptLock) {
            if (entry.transcriptLines.lastOrNull() == line) return
            if (entry.transcriptLines.size >= SolCallHistory.MAX_LINES) {
                entry.transcriptLines.removeAt(0)
            }
            entry.transcriptLines.add(line)
            entry.transcriptLines.toList()
        }
        val isActive = synchronized(callStateLock) { activeCall === entry }
        if (isActive) {
            _state.update { it.copy(liveTranscript = snapshot) }
        }
    }

    private data class ActiveCallSnapshot(
        val entry: TrackedCall,
        val phase: CallPhase,
        val id: String,
        val number: String?,
        val direction: CallDirection,
        val startedAtMs: Long,
        val task: CallTaskBrief?,
        val service: SolInCallService,
    )

    private fun publishActiveCallState() {
        val snap = synchronized(callStateLock) {
            activeCall?.let { e ->
                ActiveCallSnapshot(
                    entry = e,
                    phase = e.phase,
                    id = e.id,
                    number = e.number,
                    direction = e.direction,
                    startedAtMs = e.activeAtMs.takeIf { it > 0L } ?: e.createdAtMs,
                    task = e.task,
                    service = e.service,
                )
            }
        }
        val transcriptSnapshot = if (snap == null) emptyList() else synchronized(transcriptLock) { snap.entry.transcriptLines.toList() }
        val speakerNow = snap?.service?.speakerOn ?: false
        _state.update { cur ->
            val phase = snap?.phase ?: CallPhase.IDLE
            cur.copy(
                phase = phase,
                activeCallId = snap?.id,
                activeNumber = snap?.number,
                activeDirection = snap?.direction,
                activeStartedAtMs = snap?.startedAtMs ?: 0L,
                activeTask = snap?.task,
                speakerOn = speakerNow,
                aiActive = if (snap == null) false else cur.aiActive,
                countdownSeconds = if (snap == null || phase != CallPhase.RINGING) null else cur.countdownSeconds,
                liveTranscript = transcriptSnapshot,
                autoAnswerStage = computeAutoAnswerStage(
                    cur.config,
                    cur.telecomReady,
                    cur.helperConnected,
                    cur.audioProbe.ready,
                    phase,
                    hasVoiceBrain(cur.config),
                ),
            )
        }
    }

    private fun isTrackedCall(call: Call, entry: TrackedCall): Boolean = synchronized(callStateLock) {
        trackedCalls[call] === entry
    }

    private fun liveCallsLocked(): List<TrackedCall> =
        trackedCalls.values.filter { it.phase != CallPhase.DISCONNECTING && mapPhase(it.call) != CallPhase.DISCONNECTING }

    private fun liveCalls(): List<TrackedCall> = synchronized(callStateLock) {
        liveCallsLocked()
    }

    private fun matchesPendingOutgoingLocked(call: Call, observedNumber: String?): Boolean {
        val token = pendingOutgoingToken
        val observedToken = runCatching {
            call.details?.intentExtras?.getString(EXTRA_OUTGOING_TOKEN)
                ?: call.details?.extras?.getString(EXTRA_OUTGOING_TOKEN)
        }.getOrNull()
        if (!token.isNullOrBlank() && observedToken == token) return true
        val reqNum = pendingOutgoingNumber ?: return false
        val obsNum = observedNumber ?: return true // Some ROMs populate handle slightly later in onDetailsChanged
        val reqKey = SolCallPolicy.incomingMatchKey(reqNum) ?: reqNum
        val obsKey = SolCallPolicy.incomingMatchKey(obsNum) ?: obsNum
        return reqKey == obsKey
    }

    private fun clearPendingOutgoingLocked(): CompletableDeferred<Boolean>? {
        pendingOutgoingNumber = null
        pendingOutgoingTask = null
        pendingOutgoingToken = null
        pendingOutgoingAiRequested = false
        pendingOutgoingCreatedAtMs = 0L
        val sig = pendingDialSignal
        pendingDialSignal = null
        return sig
    }

    private fun clearPendingOutgoing(confirmed: Boolean = false) {
        val sig = synchronized(callStateLock) { clearPendingOutgoingLocked() }
        sig?.complete(confirmed)
    }

    private fun isEmergencyNumber(number: String): Boolean {
        if (SolCallPolicy.isEmergencyNumberStatic(number)) return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { telephonyManager?.isEmergencyNumber(number) == true }.getOrDefault(false)
        } else {
            false
        }
    }

    private fun syncStandbyService(cfg: CallConfig) {
        val shouldRun = cfg.enabled && cfg.autoAnswer && cfg.backgroundStandbyEnabled
        val currently = _state.value.standbyRunning
        if (shouldRun && !currently) {
            val started = SolCallStandbyService.start(app)
            _state.update { it.copy(standbyRunning = started) }
        } else if (!shouldRun && currently) {
            SolCallStandbyService.stop(app)
            _state.update { it.copy(standbyRunning = false) }
        }
    }

    private fun computeAutoAnswerStage(
        cfg: CallConfig,
        telecomReady: Boolean,
        helperConnected: Boolean,
        audioReady: Boolean,
        phase: CallPhase,
        hasVoiceBrain: Boolean = cfg.credentialsConfigured,
    ): CallAutoAnswerStage = when {
        !cfg.enabled || !cfg.autoAnswer -> CallAutoAnswerStage.OFF
        SolCallPolicy.autoAnswerPauseRemainingMs(cfg, System.currentTimeMillis()) > 0L -> CallAutoAnswerStage.PAUSED
        !telecomReady || !helperConnected || !hasVoiceBrain || (!audioReady && !cfg.audioVerified) ->
            CallAutoAnswerStage.BLOCKED
        phase != CallPhase.IDLE -> CallAutoAnswerStage.BUSY
        else -> CallAutoAnswerStage.STANDBY
    }

    private fun discoverSims(hasPerm: Boolean): List<CallSim> {
        if (!hasPerm) {
            simHandles.set(emptyMap())
            return emptyList()
        }
        val tm = telecomManager ?: run {
            simHandles.set(emptyMap())
            return emptyList()
        }
        val defaultOut = runCatching {
            @Suppress("MissingPermission")
            tm.getDefaultOutgoingPhoneAccount("tel")
        }.getOrNull()
        val accounts = runCatching {
            @Suppress("MissingPermission")
            tm.callCapablePhoneAccounts
        }.getOrNull().orEmpty()
        val nextHandles = HashMap<String, PhoneAccountHandle>(accounts.size)
        val result = accounts.mapIndexed { idx, handle ->
            val id = "sim-${idx + 1}"
            nextHandles[id] = handle
            val acct = runCatching { tm.getPhoneAccount(handle) }.getOrNull()
            val label = acct?.label?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: "SIM ${idx + 1}"
            CallSim(id = id, label = label, isDefault = handle == defaultOut || accounts.size == 1)
        }
        simHandles.set(nextHandles)
        return result
    }

    private fun extractNumber(call: Call): String? = runCatching {
        call.details?.handle?.schemeSpecificPart?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun extractDirection(call: Call): CallDirection {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (call.details?.callDirection) {
                Call.Details.DIRECTION_INCOMING -> return CallDirection.INCOMING
                Call.Details.DIRECTION_OUTGOING -> return CallDirection.OUTGOING
            }
        }
        @Suppress("DEPRECATION")
        return if (call.state == Call.STATE_RINGING) CallDirection.INCOMING else CallDirection.OUTGOING
    }

    @Suppress("DEPRECATION")
    private fun mapPhase(call: Call): CallPhase = when (call.state) {
        Call.STATE_DIALING, Call.STATE_SELECT_PHONE_ACCOUNT -> CallPhase.DIALING
        Call.STATE_RINGING -> CallPhase.RINGING
        Call.STATE_CONNECTING -> CallPhase.CONNECTING
        Call.STATE_ACTIVE -> CallPhase.ACTIVE
        Call.STATE_HOLDING -> CallPhase.HOLDING
        Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> CallPhase.DISCONNECTING
        else -> CallPhase.UNKNOWN
    }

    companion object {
        private const val EXTRA_OUTGOING_TOKEN = "ai.sol.next.call.OUTGOING_TOKEN"
    }
}
