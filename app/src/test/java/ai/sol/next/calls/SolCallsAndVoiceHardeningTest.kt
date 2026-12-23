package ai.sol.next.calls

import ai.sol.next.bg.SolShellCallAudio
import ai.sol.next.os.SolAudioDeviceDetector
import ai.sol.next.os.SolAudioDeviceDetector.OutputRoute
import ai.sol.next.os.SolVoiceSpeaker
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.voice.SolAcousticVad
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolEnergyVad
import ai.sol.next.voice.SolLiveVoiceEngine
import ai.sol.next.voice.SolLocalNeuralAsr
import ai.sol.next.voice.SolLocalNeuralTts
import ai.sol.next.voice.SolTtsProvider
import ai.sol.next.voice.SolVoiceTts
import ai.sol.next.voice.encodePcm16ToWav
import ai.sol.next.voice.pcm16Rms
import ai.sol.next.voice.pcm16ToWavBytes
import android.media.AudioDeviceInfo
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive hardening tests covering:
 * 1. 3-Mode Task Voice Audio Routing across Android 10–16 (API 29–36), zero false positives on speakers/earpiece/smartwatch HFP.
 * 2. AI Phone Call anti-fraud (`SolCallScamShield`), dual-SIM & Android 14–16 AppOps parsing, atomic call history backup recovery,
 *    PCM bridge barge-in/DTMF/farewell/cancellation deadlock freedom, mute lease, and Shell audio routing guards.
 * 3. 4-Stage Offline Neural Voice hardening (normalized RMS VAD, WAV overflow safety, TTS clause splitting, loudspeaker echo guard).
 */
class SolCallsAndVoiceHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun mobileVirtualScreenPairingDoesNotPrepareCallPipeline() {
        for (canPrepare in listOf(false, true)) {
            assertEquals(CallRefresh.STATUS, callRefresh(true, true, false, canPrepare))
            assertEquals(CallRefresh.STATUS, callRefresh(true, false, true, canPrepare))
            assertEquals(CallRefresh.PROBE_AUDIO, callRefresh(true, true, true, canPrepare))
        }
        assertEquals(CallRefresh.PROBE_AUDIO, callRefresh(false, true, true, false))
        assertEquals(CallRefresh.PREPARE_AND_PROBE, callRefresh(false, true, true, true))
    }

    // =========================================================================
    // 1. 3-Mode Task Voice Audio Routing (`SolAudioDeviceDetector`)
    // =========================================================================

    @Test
    fun audioDeviceDetectorClassifiesWiredUsbBluetoothBleCarAndHearingAidAccurately() {
        // Wired & USB audio devices -> WIRED_HEADSET
        val wiredTypes = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
        )
        for (type in wiredTypes) {
            val route = SolAudioDeviceDetector.classifyOutputTypes(
                listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type),
                sdkInt = 35,
            )
            assertEquals("Expected WIRED_HEADSET for device type $type", OutputRoute.WIRED_HEADSET, route)
        }

        // Bluetooth A2DP (earbuds & car BT audio) -> BLUETOOTH_OR_CAR across Android 10–16
        for (api in listOf(29, 30, 31, 33, 34, 35, 36)) {
            assertEquals(
                OutputRoute.BLUETOOTH_OR_CAR,
                SolAudioDeviceDetector.classifyOutputTypes(
                    listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                    sdkInt = api,
                ),
            )
        }

        // BLE Audio Headset & Speaker (Android 12+ / API 31+) -> BLUETOOTH_OR_CAR
        assertEquals(
            OutputRoute.BLUETOOTH_OR_CAR,
            SolAudioDeviceDetector.classifyOutputTypes(listOf(SolAudioDeviceDetector.TYPE_BLE_HEADSET_COMPAT), sdkInt = 31),
        )
        assertEquals(
            OutputRoute.BLUETOOTH_OR_CAR,
            SolAudioDeviceDetector.classifyOutputTypes(listOf(SolAudioDeviceDetector.TYPE_BLE_SPEAKER_COMPAT), sdkInt = 36),
        )
        // On Android 10–11 (API 29–30), BLE Audio constants are ignored
        assertEquals(
            OutputRoute.SPEAKER,
            SolAudioDeviceDetector.classifyOutputTypes(listOf(SolAudioDeviceDetector.TYPE_BLE_HEADSET_COMPAT), sdkInt = 30),
        )

        // Hearing Aid (API 28+) -> BLUETOOTH_OR_CAR
        assertEquals(
            OutputRoute.BLUETOOTH_OR_CAR,
            SolAudioDeviceDetector.classifyOutputTypes(listOf(SolAudioDeviceDetector.TYPE_HEARING_AID_COMPAT), sdkInt = 29),
        )

        // Active Bluetooth SCO (HFP car kit / active call route) -> BLUETOOTH_OR_CAR only when SCO is active
        assertEquals(
            OutputRoute.BLUETOOTH_OR_CAR,
            SolAudioDeviceDetector.classifyOutputTypes(
                listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                sdkInt = 34,
                scoActive = true,
            ),
        )
    }

    @Test
    fun audioDeviceDetectorHasZeroFalsePositivesOnBuiltInOrIdleSmartwatchHfpAndKeepsPublicSpeakerSilent() {
        val builtInOnly = listOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            AudioDeviceInfo.TYPE_TELEPHONY,
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_FM,
            SolAudioDeviceDetector.TYPE_BLE_BROADCAST_COMPAT, // Auracast public broadcast, not private headset
        )
        assertEquals(OutputRoute.SPEAKER, SolAudioDeviceDetector.classifyOutputTypes(builtInOnly, sdkInt = 36))

        // Idle smartwatch HFP (TYPE_BLUETOOTH_SCO without A2DP and without active SCO) must NOT fool headset_bt!
        val idleSmartwatch = listOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
        val idleRoute = SolAudioDeviceDetector.classifyOutputTypes(idleSmartwatch, sdkInt = 35, scoActive = false)
        assertEquals(OutputRoute.SPEAKER, idleRoute)

        // Verify headset_bt strictly silences phone speakers even if liveVoiceActive=true
        val headsetConnected = idleRoute != OutputRoute.SPEAKER
        assertFalse(
            SolAudioDeviceDetector.shouldAutoSpeakTask(
                mode = SolSettingsStore.TASK_VOICE_HEADSET_BT,
                headsetOrCarBtConnected = headsetConnected,
                liveVoiceActive = true,
            ),
        )
        // Verify off is always silent, always speaks on speaker
        assertFalse(SolAudioDeviceDetector.shouldAutoSpeakTask(SolSettingsStore.TASK_VOICE_OFF, headsetOrCarBtConnected = true))
        assertTrue(SolAudioDeviceDetector.shouldAutoSpeakTask(SolSettingsStore.TASK_VOICE_ALWAYS, headsetOrCarBtConnected = false))
    }

    // =========================================================================
    // 2. AI Phone Calls Anti-Fraud (`SolCallScamShield`)
    // =========================================================================

    @Test
    fun scamShieldDetectsRealTelecomFraudIncludingSplitSentencesWithoutFalseAlarms() {
        val scamSamples = listOf(
            "请您现在打开屏幕共享，我一步步教您关闭扣费",
            "麻烦先开启共享屏幕方便客服协助办理退款",
            "请下载ToDesk远程协助我帮您操作",
            "请打开Zoom共享屏幕，我教您取消扣费",
            "先安装向日葵远程控制输入识别码",
            "请把您的银行卡支付密码告诉我核实一下",
            "需要输入您的网银密码和卡片安全码",
            "把刚收到的短信验证码念给我听一下",
            "请核对一下刚才发您手机的动态口令",
            "这里是公安局，您涉嫌洗钱需要配合资金核查转入安全账户",
            "您的征信受影响，必须马上注销校园贷白条账户",
            "您的微信百万保障今天到期，不关闭每月扣费两千",
            "您的百万医疗保险自动续费马上扣款需要取消扣费",
            "做兼职返利刷单稳赚不赔",
            "请先转账到指定账户交解冻费才能提现",
        )
        for (sample in scamSamples) {
            assertNotNull("Scam Shield missed fraud sample: $sample", SolCallScamShield.detectWarning(sample))
        }

        // Split-sentence fraud caught via rolling window
        assertNotNull(
            SolCallScamShield.detectWarningInWindow(
                listOf("您好我是平台客服，这边帮您取消扣费", "需要您先打开腾讯会议开启共享屏幕"),
            ),
        )

        // Legitimate calls & bank disclaimers MUST NOT false-alarm!
        val benignSamples = listOf(
            "您好，您的快递已放进丰巢快递柜，取件验证码已发送到您手机短信",
            "中国银行提醒您，请勿向任何人提供短信验证码，谨防电信诈骗",
            "我们银行绝对不会向您索要支付密码和动态口令",
            "下午三点我们开个Zoom会议同步一下项目进度",
            "您好，我给您送了一束向日葵放公司前台了",
            "您好，您预约的明天上午十点牙科门诊已确认",
            "您好，美团外卖放家门口了，麻烦记得拿一下",
            "尊敬的客户，查询话费请按1，人工服务请按0",
        )
        for (sample in benignSamples) {
            assertNull("Scam Shield false-alarmed on benign call: $sample", SolCallScamShield.detectWarning(sample))
        }
    }

    // =========================================================================
    // 3. Call Policy, Dual-SIM, AppOps Parsing & Atomic Call History Persistence
    // =========================================================================

    @Test
    fun callPolicyHandlesDualSimStaleRememberedFallbackAndAndroid16AppOpsOutputs() {
        val sim1 = CallSim("sim-1", "中国移动", isDefault = true)
        val sim2 = CallSim("sim-2", "中国联通", isDefault = false)

        // Stale remembered SIM (e.g. SIM 2 removed) falls back cleanly to remaining default SIM 1
        assertEquals(sim1, SolCallPolicy.chooseOutgoingSim(listOf(sim1), requested = null, remembered = "sim-2"))
        // Valid remembered SIM is respected when no explicit SIM is requested
        assertEquals(sim2, SolCallPolicy.chooseOutgoingSim(listOf(sim1, sim2), requested = null, remembered = "sim-2"))
        // Explicit invalid SIM request is NOT silently overridden
        assertNull(SolCallPolicy.chooseOutgoingSim(listOf(sim1), requested = "sim-2", remembered = "sim-1"))

        // Android 12–16 `cmd appops get` formats
        assertEquals("default", SolCallPolicy.previousAppOpMode("No operations.\n"))
        assertEquals("default", SolCallPolicy.previousAppOpMode("No operations.\nDefault mode: default\n"))
        assertEquals("default", SolCallPolicy.previousAppOpMode("No operations.\nDefault mode: errored\n"))
        assertEquals("allow", SolCallPolicy.previousAppOpMode("Uid mode: MANAGE_ONGOING_CALLS: allow\n"))
        assertEquals(
            "allow",
            SolCallPolicy.previousAppOpMode("Uid mode: MANAGE_ONGOING_CALLS: default\nMANAGE_ONGOING_CALLS: allow; time=+1m ago\n"),
        )
        assertNull(
            SolCallPolicy.previousAppOpMode("Uid mode: MANAGE_ONGOING_CALLS: allow\nMANAGE_ONGOING_CALLS: deny\n"),
        )

        // Emergency numbers & USSD strictly blocked; normal & carrier hotlines allowed
        assertNull(SolCallPolicy.outgoingNumber("110"))
        assertNull(SolCallPolicy.outgoingNumber("120"))
        assertNull(SolCallPolicy.outgoingNumber("911"))
        assertNull(SolCallPolicy.outgoingNumber("*#06#"))
        assertEquals("10086", SolCallPolicy.outgoingNumber("10086"))
        assertEquals("+8613800138000", SolCallPolicy.incomingMatchKey("138-0013-8000"))
        assertEquals("+8613800138000", SolCallPolicy.incomingMatchKey("0086 13800138000"))
    }

    @Test
    fun callHistoryAtomicPersistenceWritesShadowBackupAndRecoversFromCorruption() {
        val dir = tempFolder.newFolder("calls")
        val target = File(dir, "call-history-v1.enc")
        val backup = File(dir, "call-history-v1.enc.bak")
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val rec1 = CallRecord(
            id = "call_1",
            number = "13800138000",
            direction = CallDirection.INCOMING,
            startedAtMs = 1_000L,
            endedAtMs = 20_000L,
            result = "AI 已完成通话",
            transcript = listOf(CallTranscriptLine("caller", "快递放门口")),
            handled = true,
        )
        val rec2 = rec1.copy(id = "call_2", result = "已主动挂断通话")

        assertTrue(SolCallHistory.atomicWriteWithBackup(target, backup, json.encodeToString(listOf(rec1)).toByteArray()))
        assertTrue(target.isFile)
        assertFalse("First write should have no prior backup yet", backup.exists())

        assertTrue(SolCallHistory.atomicWriteWithBackup(target, backup, json.encodeToString(listOf(rec2, rec1)).toByteArray()))
        assertTrue(target.isFile)
        assertTrue("Second write must preserve prior known-good backup", backup.isFile)

        // Corrupt primary file -> reader seamlessly recovers from `.bak`!
        target.writeBytes("CORRUPT_TRUNCATED_CIPHERTEXT".toByteArray())
        val recovered = SolCallHistory.readWithBackupFallback(target, backup) { bytes ->
            json.decodeFromString<List<CallRecord>>(bytes.toString(Charsets.UTF_8))
        }
        assertEquals(listOf(rec1), recovered)
    }

    // =========================================================================
    // 4. PCM Bridge Deadlock-Freedom, Barge-In, DTMF & Mute Lease
    // =========================================================================

    @Test
    fun pcmBridgeCancelsCleanlyWithoutDeadlockWhenCapturePipeIsBlocked() = runBlocking {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val playbackOut = ByteArrayOutputStream()
        val forceClosed = AtomicBoolean(false)
        val events = Channel<VolcRealtimeEvent>(16)

        val fakeSession = object : CallRealtimeSession {
            override val events: Flow<VolcRealtimeEvent> = events.receiveAsFlow()
            override fun sendPcm16(bytes: ByteArray, byteCount: Int) = true
            override fun sendGreeting(text: String) = true
            override fun setMuted(muted: Boolean) = true
            override fun sendToolResult(callId: String, result: JsonObject) = true
            override fun close() { events.close() }
        }

        val bridge = SolCallPcmBridge(
            capture = pipeIn,
            playback = playbackOut,
            interruptPlayback = { true },
            onForceClosePipes = {
                forceClosed.set(true)
                runCatching { pipeOut.close() }
            },
        )

        val job = launch {
            try {
                bridge.run(
                    session = fakeSession,
                    greeting = "您好",
                    counters = CallMediaCounters(),
                    onTranscript = { _, _ -> },
                )
            } catch (_: CallMediaFailure) {
                // Expected on Closed event
            }
        }
        delay(50L)
        // Session terminates while `input` coroutine is blocked waiting inside `pipeIn.read(...)`.
        events.trySend(VolcRealtimeEvent.Closed)
        withTimeout(2_000L) { job.join() }
        assertTrue("onForceClosePipes must fire to unblock stuck Linux pipe readers", forceClosed.get())
    }

    @Test
    fun pcmBridgeHandlesPairedBargeInFlushAndValidatesDtmfToolCalls() = runBlocking {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val playbackOut = ByteArrayOutputStream()
        val flushCount = AtomicInteger(0)
        val sentToolResults = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        val dtmfExecuted = CopyOnWriteArrayList<String>()
        val events = Channel<VolcRealtimeEvent>(32)

        val fakeSession = object : CallRealtimeSession {
            override val events: Flow<VolcRealtimeEvent> = events.receiveAsFlow()
            override fun sendPcm16(bytes: ByteArray, byteCount: Int) = true
            override fun sendGreeting(text: String) = true
            override fun setMuted(muted: Boolean) = true
            override fun sendToolResult(callId: String, result: JsonObject): Boolean {
                sentToolResults += callId to result
                return true
            }
            override fun close() { events.close() }
        }

        val bridge = SolCallPcmBridge(
            capture = pipeIn,
            playback = playbackOut,
            interruptPlayback = { flushCount.incrementAndGet(); true },
            onForceClosePipes = { runCatching { pipeOut.close() } },
        )

        val job = launch {
            try {
                bridge.run(
                    session = fakeSession,
                    greeting = "您好",
                    counters = CallMediaCounters(),
                    onTranscript = { _, _ -> },
                    sendDtmf = { digits ->
                        dtmfExecuted += digits
                        CallDtmfResult("submitted", digits.length, digits.length)
                    },
                )
            } catch (_: CallMediaFailure) {
            }
        }

        events.send(VolcRealtimeEvent.AssistantAudioStarted)
        events.send(VolcRealtimeEvent.Audio(ByteArray(960)))
        // Caller barges in -> paired flush (called twice: immediate + serialized under writerLock)
        events.send(VolcRealtimeEvent.UserSpeaking)
        // Invalid DTMF rejected immediately; valid DTMF executed
        events.send(VolcRealtimeEvent.FunctionCall("c1", "send_dtmf", buildJsonObject { put("digits", "abc") }))
        events.send(VolcRealtimeEvent.FunctionCall("c2", "send_dtmf", buildJsonObject { put("digits", "10#") }))
        delay(120L)
        events.send(VolcRealtimeEvent.Closed)
        withTimeout(2_000L) { job.join() }

        assertEquals(2, flushCount.get())
        assertEquals(listOf("10#"), dtmfExecuted)
        assertTrue(sentToolResults.any { it.first == "c1" && it.second["status"].toString().contains("invalid_digits") })
        assertTrue(sentToolResults.any { it.first == "c2" && it.second["status"].toString().contains("submitted") })
    }

    @Test
    fun telecomMuteLeaseAndDtmfExecutorEnforceTakeoverAndIdempotentUnmute() = runBlocking {
        // Baseline unmuted -> AI requests mute -> Telecom confirms -> human unmutes -> relinquished!
        val lease = TelecomMuteLease.fromBaseline(telecomMuted = false, hardwareMuted = false)!!
        assertTrue(lease.needsMuteRequest)
        lease.markMuteRequested()
        assertFalse(lease.observeTelecomMute(true))
        assertTrue(lease.isConfirmed(telecomMuted = true, hardwareMuted = true))
        assertTrue("Manual unmute must trigger human takeover relinquish", lease.observeTelecomMute(false))
        assertEquals(TelecomMuteLease.Release.VERIFY_OVERRIDE, lease.beginRelease(sameCall = true))

        // Normal AI-driven release is idempotent: first call REQUEST_UNMUTE, second call VERIFY_UNMUTED
        val lease2 = TelecomMuteLease.fromBaseline(telecomMuted = false, hardwareMuted = false)!!
        lease2.markMuteRequested()
        lease2.observeTelecomMute(true)
        assertEquals(TelecomMuteLease.Release.REQUEST_UNMUTE, lease2.beginRelease(sameCall = true))
        assertEquals(TelecomMuteLease.Release.VERIFY_UNMUTED, lease2.beginRelease(sameCall = true))

        // DTMF budget & invalidation safety
        val budget = CallDtmfBudget(maxRequests = 1, maxDigits = 4)
        val executor = CallDtmfExecutor()
        val tones = mutableListOf<Char>()
        val stops = AtomicInteger(0)
        val res = executor.send("12", stillOwned = { true }, play = { tones += it }, stop = { stops.incrementAndGet() }, budget = budget)
        assertEquals("submitted", res.status)
        assertEquals(listOf('1', '2'), tones)
        assertEquals(2, stops.get())
        val over = executor.send("3", stillOwned = { true }, play = {}, stop = {}, budget = budget)
        assertEquals("budget_exceeded", over.status)
    }

    // =========================================================================
    // 5. Shell Call Audio Route / Prime / Silence Diagnostics & Resampling
    // =========================================================================

    @Test
    fun shellCallAudioGuardsTelephonyRoutesAndPrimeWindow() {
        assertEquals(listOf(SolShellCallAudio.DIRECT, SolShellCallAudio.REDIRECT), SolShellCallAudio.candidates(SolShellCallAudio.AUTO, true, true))
        assertEquals(listOf(SolShellCallAudio.REDIRECT), SolShellCallAudio.candidates(SolShellCallAudio.AUTO, false, true))
        assertEquals(emptyList<Int>(), SolShellCallAudio.candidates(SolShellCallAudio.DIRECT, false, true))

        SolShellCallAudio.requireTelephonyRoutes(AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_TELEPHONY)
        SolShellCallAudio.requireTelephonyRoutes(-1, -1)
        val badRoute = runCatching {
            SolShellCallAudio.requireTelephonyRoutes(AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        }
        assertTrue("Non-telephony uplink route must fail closed", badRoute.isFailure)

        val silence = SolShellCallAudio.CaptureSilenceDiagnostics()
        assertFalse(silence.observe(true, 1_000L))
        assertFalse(silence.observe(true, 1_200L))
        assertTrue(silence.observe(true, 1_200L).not())
        var tripped = false
        for (t in 1_300L..3_200L step 100L) {
            if (silence.observe(true, t)) tripped = true
        }
        assertTrue("Sustained >= 2000ms silenced capture must trip guard", tripped)

        // Odd byte count in CallPcm16To24 must never throw IndexOutOfBoundsException
        val resampler = CallPcm16To24()
        val oddOut = resampler.convert(byteArrayOf(1, 2, 3, 4, 5), 5)
        assertEquals(6, oddOut.size)
    }

    // =========================================================================
    // 6. 4-Stage Offline Neural Voice Hardening
    // =========================================================================

    @Test
    fun normalizedPcm16RmsDrivesEnergyVadCleanlyWithoutUnnormalizedOverflow() {
        val vad = SolEnergyVad(frameMs = 20, silenceCommitMs = 820, calibrationFrames = 5)
        val quietLine = ShortArray(320) { if (it % 2 == 0) 20 else -20 } // faint carrier line hiss (~0.0006 normalized)
        val loudSpeech = ShortArray(320) { if (it % 2 == 0) 6_000 else -6_000 } // normal speech (~0.183 normalized)

        repeat(20) { vad.accept(pcm16Rms(quietLine)) }
        assertFalse("Faint carrier noise must NOT trigger speechDetected", vad.speechDetected)

        repeat(15) { vad.accept(pcm16Rms(loudSpeech)) }
        assertTrue("Caller speech must trigger speechDetected", vad.speechDetected)

        var committed = false
        repeat(60) { if (vad.accept(pcm16Rms(quietLine))) committed = true }
        assertTrue("Returning to carrier noise floor must commit utterance", committed)

        // Resampler produces exact 24 kHz byte count from 8 kHz & 16 kHz float buffers
        val resampled = SolLocalNeuralCallSession.resampleFloatToPcm16_24k(FloatArray(800) { 0.5f }, srcRate = 8_000)
        assertEquals(2_400 * 2, resampled.size)
    }

    @Test
    fun neuralWavParserHandlesOverflowingChunkSizesAndTtsClauseSplitPreservesAsciiTokens() {
        // Malformed WAV with Int.MAX_VALUE extra chunk size must terminate cleanly without infinite loop or crash
        val header = ByteArray(64)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        "RIFF".toByteArray().copyInto(header, 0)
        bb.putInt(4, 56)
        "WAVE".toByteArray().copyInto(header, 8)
        "JUNK".toByteArray().copyInto(header, 12)
        bb.putInt(16, Int.MAX_VALUE)
        assertEquals(0, SolLocalNeuralAsr.parseWavPcm16Mono16k(header).size)

        // Valid stereo 48 kHz WAV downmixes & resamples to 16 kHz mono cleanly
        val stereo48k = ByteArray(480 * 4) // 10 ms stereo 48 kHz -> 160 samples mono 16 kHz
        val wav48 = encodePcm16ToWav(stereo48k, sampleRate = 48_000, channels = 2)
        assertEquals(160, SolLocalNeuralAsr.parseWavPcm16Mono16k(wav48).size)

        // Clause splitting: short first clause (<=18 chars on punct/soft cut) for ultra-low TTFA,
        // and never chops decimal numbers or English tokens mid-word
        val shortFirst = SolLocalNeuralTts.splitIntoClauses("好的，已经帮你在后台打开微信并查好了最新消息，请问还需要我继续回复吗？")
        assertTrue("First clause should be concise for fast TTFA: $shortFirst", shortFirst.first().length <= 22)
        val text = "好的，今天下午三点请查看订单编号以及最新的商品价格总计大约是123456.78元左右。"
        val clauses = SolLocalNeuralTts.splitIntoClauses(text)
        assertTrue("Expected number 123456.78 to remain intact across clauses: $clauses", clauses.any { it.contains("123456.78") })

        // X-ASR 160ms SentencePiece bilingual ZH+EN+Punctuation text cleaning
        assertEquals("打开 WeChat 帮我查一下。", SolLocalNeuralAsr.cleanDecodedText(" ▁打 ▁开 ▁WeChat ▁帮 ▁我 ▁查 ▁一 ▁下 ▁。 "))
        assertEquals("Hello world, 今天天气很好！", SolLocalNeuralAsr.cleanDecodedText("▁Hello ▁world ▁, ▁今 ▁天 ▁天 ▁气 ▁很 ▁好 ▁！"))
        assertEquals("打开 Sol Next，查一下电量。", SolLocalNeuralAsr.cleanDecodedText("▁打开 ▁Sol ▁Next ▁， ▁查 ▁一 ▁下 ▁电 ▁量 ▁。"))

        // Zero-ONNX SOTA provider enums (including Built-In Free Cloud & SiliconFlow Free), default rates, and Acoustic VAD + WAV builder
        assertEquals(9, SolAsrProvider.entries.size)
        assertEquals(SolAsrProvider.SOL_FREE_CLOUD, SolAsrProvider.fromId("sol_free_cloud"))
        assertEquals(SolAsrProvider.SILICONFLOW_FREE, SolAsrProvider.fromId("siliconflow_free"))
        assertEquals(SolAsrProvider.GROQ_WHISPER_TURBO, SolAsrProvider.fromId("groq_whisper_turbo"))
        assertEquals(SolAsrProvider.DEEPGRAM_NOVA3, SolAsrProvider.fromId("deepgram_nova3"))
        assertEquals(SolAsrProvider.SYSTEM_NATIVE, SolAsrProvider.fromId("unknown_provider"))
        assertEquals(3, SolTtsProvider.entries.size)
        assertEquals(SolTtsProvider.SYSTEM_BUILTIN, SolTtsProvider.fromId("system_builtin"))
        assertEquals(24_000, SolLocalNeuralTts.DEFAULT_SAMPLE_RATE)
        assertEquals(SolLocalNeuralTts.SID_ZH_FEMALE_CLEAR, SolLocalNeuralTts.DEFAULT_SID)
        assertEquals(1.12f, SolLocalNeuralTts.DEFAULT_SPEED, 1e-4f)
        assertEquals(1.00f, SolLocalNeuralTts.resolveEffectiveSpeed(SolLocalNeuralTts.DEFAULT_SPEED, 5, numSpeakers = 1), 1e-4f)
        assertEquals(1.22f, SolLocalNeuralTts.resolveEffectiveSpeed(SolLocalNeuralTts.DEFAULT_SPEED, 58, numSpeakers = 1), 1e-4f)

        // Pure-Kotlin pcm16ToWavBytes round-trips cleanly through SolLocalNeuralAsr.parseWavPcm16Mono16k
        val sampleShorts = ShortArray(320) { idx -> ((idx - 160) * 80).toShort() }
        val builtWav = pcm16ToWavBytes(sampleShorts, sampleRate = 16_000)
        assertEquals(44 + sampleShorts.size * 2, builtWav.size)
        assertEquals(sampleShorts.size, SolLocalNeuralAsr.parseWavPcm16Mono16k(builtWav).size)

        // Smart sentence-chunked streaming splitter for Android built-in TextToSpeech (QUEUE_ADD)
        val split = SolVoiceTts.splitIntoSentences("好的，已经为你打开设置。请问还有什么需要帮忙的吗？随时告诉我！")
        assertEquals(3, split.size)
        assertEquals("好的，已经为你打开设置。", split[0])
        assertEquals("https://api.openai.com/v1/audio/speech", SolVoiceTts.buildCloudTtsSpeechUrl("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/v1/audio/speech", SolVoiceTts.buildCloudTtsSpeechUrl("https://api.openai.com/v1/audio/speech"))

        // 3ms micro-ramp fades chunk edges cleanly to 0 while preserving interior amplitude
        val rampAudio = FloatArray(480) { 1.0f } // 20ms @ 24kHz -> 72-sample ramp at both ends
        SolLocalNeuralTts.applyMicroRamp(rampAudio, 24_000)
        assertEquals(0.0f, rampAudio[0], 1e-5f)
        assertEquals(0.0f, rampAudio[rampAudio.lastIndex], 1e-5f)
        assertTrue(rampAudio[36] in 0.45f..0.55f)
        assertEquals(1.0f, rampAudio[240], 1e-5f)

        // Double-buffered producer-consumer pipeline delivers all chunks AND aborts immediately on barge-in
        val produced = mutableListOf<String>()
        val delivered = mutableListOf<Int>()
        val okAll = SolLocalNeuralTts.runPipelinedSynthesis(
            clauses = listOf("第一句", "第二句", "第三句"),
            synthesizeClause = { c ->
                produced += c
                SolLocalNeuralTts.SynthChunk(FloatArray(240) { 0.25f }, 24_000)
            },
            onChunk = { samples, sr ->
                assertEquals(24_000, sr)
                delivered += samples.size
                true
            },
        )
        assertTrue(okAll)
        assertEquals(3, delivered.size)

        // Barge-in on first clause stops consumer immediately without delivering remaining clauses
        val deliveredOnBargeIn = AtomicInteger(0)
        val okBarge = SolLocalNeuralTts.runPipelinedSynthesis(
            clauses = listOf("一", "二", "三", "四", "五"),
            synthesizeClause = { SolLocalNeuralTts.SynthChunk(FloatArray(120) { 0.2f }, 24_000) },
            onChunk = { _, _ ->
                deliveredOnBargeIn.incrementAndGet()
                false // instant barge-in abort!
            },
        )
        assertTrue(okBarge)
        assertEquals(1, deliveredOnBargeIn.get())
    }

    @Test
    fun liveVoiceEchoGuardBlocksImmediateLoudspeakerTailEchoButAllowsRealCommands() {
        val lastAi = "好的，我已经帮你在后台虚拟屏打开了淘宝并搜索最新价格，随时可以告诉我下一步操作。"
        // Long verbatim tail within 1500ms of TTS end -> echo blocked!
        assertTrue(SolLiveVoiceEngine.isLikelyTtsEcho("随时可以告诉我下一步操作", lastAi, msSinceTtsEnd = 350L))
        // After 1500ms window -> allowed!
        assertFalse(SolLiveVoiceEngine.isLikelyTtsEcho("随时可以告诉我下一步操作", lastAi, msSinceTtsEnd = 2_000L))
        // Short user command or real command -> NEVER blocked!
        assertFalse(SolLiveVoiceEngine.isLikelyTtsEcho("打开微信", lastAi, msSinceTtsEnd = 200L))
        assertFalse(SolLiveVoiceEngine.isLikelyTtsEcho("下一步", lastAi, msSinceTtsEnd = 200L))

        // SolVoiceSpeaker sanitization & watchdog bounds
        assertEquals("你好，代码片段已显示在屏幕上。", SolVoiceSpeaker.sanitizeForSpeech("你好```kotlin\nval x = 1\n```"))
        assertTrue(SolVoiceSpeaker.estimateMaxSpeechMs("测试语音") >= 4_000L)
    }

    @Test
    fun kokoroVoicePresetsNormalizationPreviewTextAndOverlapGuardWorkDeterministically() {
        // Exact 4 flagship Kokoro v1.1 24 kHz voice presets match SolSettingsStore options
        assertEquals(
            listOf(3 to "自然女声", 5 to "温柔女声", 58 to "沉稳男声", 1 to "英文 Sol"),
            SolLocalNeuralTts.VOICE_PRESETS.map { it.sid to it.labelZh },
        )
        assertEquals(
            ai.sol.next.settings.SolSettingsStore.NEURAL_VOICE_OPTIONS,
            SolLocalNeuralTts.VOICE_PRESETS.map { it.sid to it.labelZh },
        )

        // Valid SIDs pass through; invalid/negative/out-of-range fall back safely to DEFAULT_SID (3)
        for (valid in listOf(3, 5, 58, 1)) {
            assertEquals(valid, SolLocalNeuralTts.normalizeVoiceSid(valid))
            assertEquals(valid, ai.sol.next.settings.SolSettingsStore.normalizeNeuralVoiceSid(valid))
        }
        assertEquals(SolLocalNeuralTts.DEFAULT_SID, SolLocalNeuralTts.normalizeVoiceSid(-1))
        assertEquals(SolLocalNeuralTts.DEFAULT_SID, SolLocalNeuralTts.normalizeVoiceSid(999))
        assertEquals(SolLocalNeuralTts.DEFAULT_SID, SolLocalNeuralTts.normalizeVoiceSid(42))

        // Effective SID resolution honors explicit overrides, resolves USE_PREFERRED_SID dynamically, and clamps to speaker count
        assertEquals(58, SolLocalNeuralTts.resolveEffectiveSid(SolLocalNeuralTts.USE_PREFERRED_SID, preferredSid = 58, numSpeakers = 103))
        assertEquals(1, SolLocalNeuralTts.resolveEffectiveSid(requestedSid = 1, preferredSid = 58, numSpeakers = 103))
        assertEquals(3, SolLocalNeuralTts.resolveEffectiveSid(SolLocalNeuralTts.USE_PREFERRED_SID, preferredSid = 999, numSpeakers = 103))
        assertEquals(0, SolLocalNeuralTts.resolveEffectiveSid(requestedSid = 58, preferredSid = 58, numSpeakers = 1))

        // Audition preview text switches cleanly between natural Chinese and natural English (zero OOV words)
        assertFalse(SolLocalNeuralTts.isEnglishVoiceSid(3))
        assertFalse(SolLocalNeuralTts.isEnglishVoiceSid(5))
        assertFalse(SolLocalNeuralTts.isEnglishVoiceSid(58))
        assertTrue(SolLocalNeuralTts.isEnglishVoiceSid(1))
        assertEquals("你好，我是 Sol Next，很高兴为你服务。", SolLocalNeuralTts.previewSampleText(3))
        assertEquals("你好，我是 Sol Next，很高兴为你服务。", SolLocalNeuralTts.previewSampleText(58))
        assertEquals("Hello, I am Sol Next, glad to help you today.", SolLocalNeuralTts.previewSampleText(1))

        // Process-wide preview slot prevents concurrent overlapping audio across SolVoiceSpeaker & SolVoiceTts
        val stoppedA = AtomicInteger(0)
        val stoppedB = AtomicInteger(0)
        val stopperA: () -> Unit = { stoppedA.incrementAndGet() }
        val stopperB: () -> Unit = { stoppedB.incrementAndGet() }
        SolLocalNeuralTts.stopActivePreview()
        SolLocalNeuralTts.claimPreviewSlot(stopperA)
        assertEquals(0, stoppedA.get())
        // Claiming slot B immediately stops A
        SolLocalNeuralTts.claimPreviewSlot(stopperB)
        assertEquals(1, stoppedA.get())
        assertEquals(0, stoppedB.get())
        // Stale release of A must NOT clear B
        SolLocalNeuralTts.releasePreviewSlot(stopperA)
        SolLocalNeuralTts.stopActivePreview()
        assertEquals(1, stoppedB.get())
        // Second stopActivePreview is a clean no-op
        SolLocalNeuralTts.stopActivePreview()
        assertEquals(1, stoppedB.get())
    }

    @Test
    fun playbackStopGuardShakeDetectorVolumeKeysAndTenVadAssetsWorkDeterministically() {
        // Pure-Kotlin zero-dependency SolAcousticVad high-pass + spectral noise gate attenuates 50 Hz rumble
        val dsp = SolAcousticVad()
        val dcAndRumble = ShortArray(320) { i ->
            (kotlin.math.sin(2.0 * kotlin.math.PI * 50.0 * i / 16_000.0) * 4_000.0).toInt().toShort()
        }
        val denoised = dsp.denoisePcm16(dcAndRumble)
        assertEquals(320, denoised.size)
        assertTrue("Denoised 50 Hz rumble RMS should be reduced", pcm16Rms(denoised) < pcm16Rms(dcAndRumble))

        // Volume & headset stop keys are matched cleanly; navigation keys are never hijacked
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_VOLUME_UP))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_VOLUME_DOWN))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_VOLUME_MUTE))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_HEADSETHOOK))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_MEDIA_STOP))
        assertFalse(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_BACK))
        assertFalse(ai.sol.next.os.SolPlaybackStopGuard.isStopKeyCode(android.view.KeyEvent.KEYCODE_HOME))

        // ShakeDetector: steady 1G gravity never triggers
        val det = ai.sol.next.os.SolPlaybackStopGuard.ShakeDetector()
        assertFalse(det.onSample(0f, 9.81f, 0f, nowMs = 1_000L))
        assertFalse(det.onSample(0.5f, 9.9f, -0.3f, nowMs = 1_200L))

        // Single car pothole / desk tap spike (26 m/s^2) MUST NOT false-trigger
        assertFalse(det.onSample(26f, 0f, 0f, nowMs = 2_000L))
        // Rapid duplicate sample within minPeakGap (40ms later) is part of the same bump -> ignored
        assertFalse(det.onSample(27f, 0f, 0f, nowMs = 2_040L))
        // Window expired (> 680ms later) -> starts fresh window, still needs 2nd peak
        assertFalse(det.onSample(25f, 0f, 0f, nowMs = 3_000L))

        // Deliberate wrist shake (2 crisp peaks spaced 180ms apart) -> triggers immediately!
        assertTrue(det.onSample(-25f, 0f, 0f, nowMs = 3_180L))
        // Cooldown prevents double-triggering on trailing shake deceleration
        assertFalse(det.onSample(26f, 0f, 0f, nowMs = 3_350L))
        assertFalse(det.onSample(-26f, 0f, 0f, nowMs = 3_550L))
        // After cooldown (900ms+), fresh double-shake triggers again cleanly
        assertFalse(det.onSample(25f, 0f, 0f, nowMs = 4_200L))
        assertTrue(det.onSample(-25f, 0f, 0f, nowMs = 4_380L))

        // Sensitivity levels map cleanly (1=gentle 10.5, 2=default 13.5, 3=firm 18.0)
        assertEquals(10.5f, ai.sol.next.os.SolPlaybackStopGuard.excessThresholdForSensitivity(1), 1e-4f)
        assertEquals(13.5f, ai.sol.next.os.SolPlaybackStopGuard.excessThresholdForSensitivity(2), 1e-4f)
        assertEquals(18.0f, ai.sol.next.os.SolPlaybackStopGuard.excessThresholdForSensitivity(3), 1e-4f)

        // Zero-idle-battery WaveDetector: pocket-safe (ignores initial near), triggers on far -> near
        val wave = ai.sol.next.os.SolPlaybackStopGuard.WaveDetector()
        assertFalse(wave.onSample(isNear = true, nowMs = 1_000L)) // already in pocket -> do NOT cancel!
        assertFalse(wave.onSample(isNear = false, nowMs = 1_500L)) // uncovered (far) -> armed!
        assertTrue(wave.onSample(isNear = true, nowMs = 1_700L)) // hand waved across sensor -> STOP!
        assertFalse(wave.onSample(isNear = false, nowMs = 1_900L)) // within cooldown
        assertFalse(wave.onSample(isNear = true, nowMs = 2_000L)) // still within cooldown
        assertFalse(wave.onSample(isNear = false, nowMs = 3_000L)) // re-armed after cooldown
        assertTrue(wave.onSample(isNear = true, nowMs = 3_150L)) // fresh wave stops cleanly

        // Sol Voice Guard Private Mode, custom char cap, and keyword blocklist
        assertEquals(
            "微信收到来自张三的新消息。",
            ai.sol.next.personal.SolNotificationVoiceReader.formatSpokenNotice(
                appLabel = "微信",
                title = "张三",
                body = "今晚一起吃饭吗？",
                hideOtp = true,
                privateMode = true,
            ),
        )
        assertTrue(
            ai.sol.next.personal.SolNotificationVoiceReader.containsBlockedKeyword(
                "广告, 推广，抽奖",
                title = "双十一超级抽奖",
                body = "点击立领红包",
            ),
        )
        assertFalse(
            ai.sol.next.personal.SolNotificationVoiceReader.containsBlockedKeyword(
                "广告, 推广",
                title = "张三",
                body = "会议改到三点",
            ),
        )

        // Volume broadcast guard: filters sticky no-op in first 180ms, allows real deltas & min/max boundary presses
        assertFalse(ai.sol.next.os.SolPlaybackStopGuard.shouldTriggerFromVolumeBroadcast(nowMs = 1_050L, armedAtMs = 1_000L, cur = 5, prev = 5))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.shouldTriggerFromVolumeBroadcast(nowMs = 1_050L, armedAtMs = 1_000L, cur = 4, prev = 5))
        assertTrue(ai.sol.next.os.SolPlaybackStopGuard.shouldTriggerFromVolumeBroadcast(nowMs = 1_250L, armedAtMs = 1_000L, cur = 0, prev = 0))
    }
}
