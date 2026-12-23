package ai.sol.next.voice

import ai.sol.next.calls.VolcRealtimeException
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SolLiveVoiceEngineTest {
    @Test fun gameBrowserAndChatUseTheSameIntentAsTheComposer() {
        for(command in listOf("玩一把问道","你给我打开抖音，然后随机刷三条抖音","打开微信玩一把斗地主","打开淘宝搜索5090")) {
            assertEquals(command,SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK,
                SolLiveVoiceEngine.classifyUtterance(command,false))
        }
        for(question in listOf("教我怎么玩问道","请不要打开微信","这句话是什么意思","打开淘宝搜索5090是什么意思")) {
            assertEquals(question,SolLiveVoiceEngine.UtteranceRoute.CHAT,
                SolLiveVoiceEngine.classifyUtterance(question,false))
        }
    }


    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun baseUrl() = server.url("/v1").toString().trimEnd('/')

    // ------------------------------------------------------------------ WAV encoding

    @Test
    fun wavHeaderIsCanonical16kMonoPcm16() {
        val pcm = ByteArray(3200) { (it % 256).toByte() } // 100 ms
        val wav = encodePcm16ToWav(pcm)
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1, bb.getShort(20).toInt()) // PCM
        assertEquals(1, bb.getShort(22).toInt()) // mono
        assertEquals(16_000, bb.getInt(24))
        assertEquals(32_000, bb.getInt(28)) // byte rate
        assertEquals(2, bb.getShort(32).toInt()) // block align
        assertEquals(16, bb.getShort(34).toInt()) // bits
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(pcm.size, bb.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun wavDropsTrailingOddByteAndSupportsOtherRates() {
        val wav = encodePcm16ToWav(ByteArray(5), sampleRate = 24_000)
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48, wav.size)
        assertEquals(4, bb.getInt(40))
        assertEquals(24_000, bb.getInt(24))
        assertEquals(48_000, bb.getInt(28))
        assertEquals(44, encodePcm16ToWav(ByteArray(0)).size)
    }

    @Test
    fun pcmRmsMeasuresEnergy() {
        assertEquals(0f, pcm16Rms(ByteArray(640)), 0f)
        val loud = ByteArray(640)
        for (i in 0 until 320) {
            val v = if (i % 2 == 0) Short.MAX_VALUE.toInt() else Short.MIN_VALUE.toInt()
            loud[i * 2] = (v and 0xFF).toByte()
            loud[i * 2 + 1] = (v shr 8).toByte()
        }
        assertTrue(pcm16Rms(loud) > 0.99f)
        assertEquals(1f, rmsToAmplitude(pcm16Rms(loud)), 0f)
        assertEquals(0f, pcm16Rms(ByteArray(1)), 0f)
    }

    // ------------------------------------------------------------------ Energy VAD

    @Test
    fun vadCommitsAfter1300msOfSilenceFollowingSpeech() {
        val vad = SolEnergyVad()
        repeat(50) { assertFalse(vad.accept(0.003f)) }
        assertFalse(vad.speechDetected)
        repeat(25) { vad.accept(0.12f) }
        assertTrue(vad.speechDetected)
        assertEquals(50, vad.speechStartFrame)
        repeat(64) { assertFalse("committed too early at silence frame $it", vad.accept(0.003f)) }
        assertTrue(vad.accept(0.003f)) // 65 * 20 ms = 1300 ms
        assertTrue(vad.shouldCommit)
        assertEquals(1_300, vad.trailingSilenceMs)
    }

    @Test
    fun vadNeverCommitsWithoutSpeechAndIgnoresClicks() {
        val vad = SolEnergyVad()
        repeat(20) { vad.accept(0.002f) }
        repeat(5) { vad.accept(0.3f) } // 100 ms click < 160 ms minimum speech
        repeat(600) { vad.accept(0.002f) }
        assertFalse(vad.speechDetected)
        assertFalse(vad.shouldCommit)
        assertEquals(625 * 20, vad.elapsedMs)
    }

    @Test
    fun vadPauseInsideSentenceResetsSilenceTimer() {
        val vad = SolEnergyVad()
        repeat(10) { vad.accept(0.004f) }
        repeat(20) { vad.accept(0.1f) }
        repeat(40) { vad.accept(0.004f) } // 800 ms thinking pause
        repeat(10) { vad.accept(0.1f) }
        assertEquals(0, vad.trailingSilenceMs)
        repeat(64) { vad.accept(0.004f) }
        assertFalse(vad.shouldCommit)
        assertTrue(vad.accept(0.004f))
    }

    @Test
    fun vadAdaptsToNoisyRoomAndStillDetectsSpeech() {
        val vad = SolEnergyVad()
        repeat(120) { vad.accept(0.025f) } // café background
        assertFalse("steady background must not be speech", vad.speechDetected)
        assertTrue(vad.noiseFloor > 0.02f)
        repeat(20) { vad.accept(0.2f) }
        assertTrue(vad.speechDetected)
        repeat(65) { vad.accept(0.025f) } // back to background (< 2x floor)
        assertTrue(vad.shouldCommit)
    }

    @Test
    fun vadRecoversFromRisingAmbientNoiseAfterSpeech() {
        val vad = SolEnergyVad()
        repeat(20) { vad.accept(0.003f) } // quiet initial room (floor = 0.003)
        repeat(25) { vad.accept(0.16f) } // user finishes speaking
        assertTrue(vad.speechDetected)
        // Sudden AC / street noise rise to 0.018 (above initial silenceThreshold 0.010):
        // previously trapped recording for 30 s; now floor adapts and commits well under 5 s.
        var committedAt = -1
        for (f in 1..250) {
            if (vad.accept(0.018f)) {
                committedAt = f
                break
            }
        }
        assertTrue("expected commit within 5s despite rising noise, got $committedAt", committedAt in 65..220)
    }

    @Test
    fun vadSoftCommitsLongUtteranceOnDip() {
        val vad = SolEnergyVad(softMaxUtteranceMs = 4_000)
        repeat(10) { vad.accept(0.003f) }
        repeat(210) { vad.accept(0.18f) } // 4.2 s of loud speech
        assertTrue(vad.speechDetected)
        assertFalse(vad.shouldCommit)
        var committed = false
        repeat(30) { // 600 ms dip below 35% of peak (0.063)
            if (vad.accept(0.04f)) committed = true
        }
        assertTrue("expected soft commit after prolonged utterance dip", committed)
    }

    // ------------------------------------------------------------------ Zero-key preflight, tiers & locale cascade

    @Test
    fun zeroKeyPreflightBlocksUnconfiguredPublicApkImmediately() {
        assertTrue(SolVoiceTiers.shouldBlockZeroKeyPreflight(hasRealtimeTarget = false, hasConfiguredModelApi = false))
        assertFalse(SolVoiceTiers.shouldBlockZeroKeyPreflight(hasRealtimeTarget = true, hasConfiguredModelApi = false))
        assertFalse(SolVoiceTiers.shouldBlockZeroKeyPreflight(hasRealtimeTarget = false, hasConfiguredModelApi = true))
        assertFalse(SolVoiceTiers.shouldBlockZeroKeyPreflight(hasRealtimeTarget = true, hasConfiguredModelApi = true))
        assertTrue(SolVoiceTiers.ZERO_KEY_PROMPT.contains("API Key"))
        assertTrue(SolVoiceTiers.ZERO_KEY_MESSAGE.contains("去配置 API"))
    }

    @Test
    fun tier3LocaleCascadeDeduplicatesAndEndsWithOmit() {
        assertEquals(listOf("zh-CN", "en-US", null), SolVoiceTiers.recognizerLocaleCascade("zh-CN"))
        assertEquals(listOf("zh-CN", "en-US", null), SolVoiceTiers.recognizerLocaleCascade("en-US"))
        assertEquals(listOf("zh-CN", "ja-JP", "en-US", null), SolVoiceTiers.recognizerLocaleCascade("ja-JP"))
        assertEquals(listOf("zh-CN", "en-US", null), SolVoiceTiers.recognizerLocaleCascade("und"))
        assertTrue(SolVoiceTiers.isLocaleRecognizerError(12))
        assertTrue(SolVoiceTiers.isLocaleRecognizerError(13))
        assertFalse(SolVoiceTiers.isLocaleRecognizerError(7))
    }

    @Test
    fun staleVoiceSheetGuardBlocksBackgroundAndDelayedLaunches() {
        assertTrue(SolVoiceTiers.canAutoLaunchVoiceSheet(active = true, inForeground = true, elapsedSinceStartMs = 400L))
        assertFalse(SolVoiceTiers.canAutoLaunchVoiceSheet(active = false, inForeground = true, elapsedSinceStartMs = 100L))
        assertFalse(SolVoiceTiers.canAutoLaunchVoiceSheet(active = true, inForeground = false, elapsedSinceStartMs = 100L))
        assertFalse(SolVoiceTiers.canAutoLaunchVoiceSheet(active = true, inForeground = true, elapsedSinceStartMs = 4_500L))
        assertFalse(SolVoiceTiers.canAutoLaunchVoiceSheet(active = true, inForeground = true, elapsedSinceStartMs = -10L))
    }

    @Test
    fun tierPlanCascadesAndAlwaysEndsWithSystemRecognizer() {
        // Text-only LLM (DeepSeek / Claude / Kimi / GLM) with ZERO voice API key -> LOCAL_NEURAL_ASR first!
        assertEquals(
            listOf(SolVoiceTier.LOCAL_NEURAL_ASR, SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(
                hasRealtimeCredentials = false,
                openAiRealtimeEligible = false,
                hasCloudApiKey = false,
                hasLocalNeuralAsr = true,
            ),
        )
        // Dedicated asrPrefs or allowlisted audio host -> CLOUD_ASR preferred, LOCAL_NEURAL_ASR fallback before SYSTEM
        assertEquals(
            listOf(SolVoiceTier.CLOUD_ASR, SolVoiceTier.LOCAL_NEURAL_ASR, SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(
                hasRealtimeCredentials = false,
                openAiRealtimeEligible = false,
                hasCloudApiKey = true,
                hasLocalNeuralAsr = true,
            ),
        )
        // Full 4-tier cascade when Realtime S2S + Cloud ASR + Local Neural are all available
        assertEquals(
            listOf(
                SolVoiceTier.REALTIME_S2S,
                SolVoiceTier.CLOUD_ASR,
                SolVoiceTier.LOCAL_NEURAL_ASR,
                SolVoiceTier.SYSTEM_RECOGNIZER,
            ),
            SolVoiceTiers.plan(
                hasRealtimeCredentials = true,
                openAiRealtimeEligible = false,
                hasCloudApiKey = true,
                hasLocalNeuralAsr = true,
            ),
        )
        // OpenAI Realtime + Local Neural fallback
        assertEquals(
            listOf(SolVoiceTier.REALTIME_S2S, SolVoiceTier.LOCAL_NEURAL_ASR, SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(
                hasRealtimeCredentials = false,
                openAiRealtimeEligible = true,
                hasCloudApiKey = false,
                hasLocalNeuralAsr = true,
            ),
        )
        // Fallback when on-device neural assets are absent (hasLocalNeuralAsr = false)
        assertEquals(
            listOf(SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(false, false, false, hasLocalNeuralAsr = false),
        )
        assertEquals(
            listOf(SolVoiceTier.CLOUD_ASR, SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(false, false, true, hasLocalNeuralAsr = false),
        )
        assertEquals(
            listOf(SolVoiceTier.REALTIME_S2S, SolVoiceTier.SYSTEM_RECOGNIZER),
            SolVoiceTiers.plan(false, true, false, hasLocalNeuralAsr = false),
        )
        assertEquals(listOf(1, 2, 3, 4), SolVoiceTier.entries.map { it.level })
    }

    @Test
    fun textOnlyByokDeepSeekAndClaudeRouteDirectlyToLocalNeuralAsr() {
        val deepseekSupportsCloud = SolCloudAsrClient.supportsCloudAsr(
            "https://api.deepseek.com/v1",
            "deepseek-chat",
            isDedicatedAsr = false,
        )
        val claudeSupportsCloud = SolCloudAsrClient.supportsCloudAsr(
            "https://api.anthropic.com/v1",
            "claude-sonnet-4-20250514",
            isDedicatedAsr = false,
        )
        assertFalse(deepseekSupportsCloud)
        assertFalse(claudeSupportsCloud)

        val deepseekPlan = SolVoiceTiers.plan(
            hasRealtimeCredentials = false,
            openAiRealtimeEligible = SolVoiceTiers.isOpenAiRealtimeEligible("https://api.deepseek.com/v1", "sk-" + "a".repeat(32)),
            hasCloudApiKey = deepseekSupportsCloud,
            hasLocalNeuralAsr = true,
        )
        assertEquals(SolVoiceTier.LOCAL_NEURAL_ASR, deepseekPlan.first())
        assertEquals(listOf(SolVoiceTier.LOCAL_NEURAL_ASR, SolVoiceTier.SYSTEM_RECOGNIZER), deepseekPlan)

        // When user adds a dedicated SiliconFlow ASR key alongside DeepSeek, CLOUD_ASR is preferred over LOCAL_NEURAL_ASR
        val dedicatedAsrSupportsCloud = SolCloudAsrClient.supportsCloudAsr(
            "https://api.siliconflow.cn/v1",
            "FunAudioLLM/SenseVoiceSmall",
            isDedicatedAsr = true,
        )
        assertTrue(dedicatedAsrSupportsCloud)
        val withDedicatedAsrPlan = SolVoiceTiers.plan(
            hasRealtimeCredentials = false,
            openAiRealtimeEligible = false,
            hasCloudApiKey = dedicatedAsrSupportsCloud,
            hasLocalNeuralAsr = true,
        )
        assertEquals(SolVoiceTier.CLOUD_ASR, withDedicatedAsrPlan.first())
        assertEquals(
            listOf(SolVoiceTier.CLOUD_ASR, SolVoiceTier.LOCAL_NEURAL_ASR, SolVoiceTier.SYSTEM_RECOGNIZER),
            withDedicatedAsrPlan,
        )
    }

    @Test
    fun localNeuralWavParserAndFloatPcmConversionWorkCleanly() {
        // Round-trip 16kHz mono PCM16 WAV
        val rawShorts = ShortArray(320) { i -> ((i - 160) * 100).toShort() }
        val rawBytes = ByteArray(rawShorts.size * 2)
        for (i in rawShorts.indices) {
            val v = rawShorts[i].toInt()
            rawBytes[i * 2] = (v and 0xFF).toByte()
            rawBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val wav = encodePcm16ToWav(rawBytes, sampleRate = 16_000, channels = 1)
        val parsed = SolLocalNeuralAsr.parseWavPcm16Mono16k(wav)
        assertArrayEquals(rawShorts, parsed)
        assertEquals(pcm16Rms(rawBytes), pcm16Rms(rawShorts), 1e-5f)

        // Resampling from 8kHz -> 16kHz doubles sample count
        val wav8k = encodePcm16ToWav(rawBytes, sampleRate = 8_000, channels = 1)
        val parsed8k = SolLocalNeuralAsr.parseWavPcm16Mono16k(wav8k)
        assertEquals(rawShorts.size * 2, parsed8k.size)

        // Invalid WAV returns empty array cleanly
        assertEquals(0, SolLocalNeuralAsr.parseWavPcm16Mono16k(ByteArray(12)).size)

        // Float PCM -> PCM16 clamping
        val converted = SolLocalNeuralTts.floatPcmToPcm16(floatArrayOf(-2.0f, -1.0f, 0.0f, 0.5f, 1.0f, 1.8f))
        assertEquals((-32767).toShort(), converted[0])
        assertEquals((-32767).toShort(), converted[1])
        assertEquals(0.toShort(), converted[2])
        assertTrue(converted[3] in 16380..16385)
        assertEquals(32767.toShort(), converted[4])
        assertEquals(32767.toShort(), converted[5])
    }

    @Test
    fun openAiRealtimeAutoDetectionOnlyForOfficialOpenAiKeys() {
        val key = "sk-proj-" + "a".repeat(40)
        assertTrue(SolVoiceTiers.isOpenAiRealtimeEligible("https://api.openai.com/v1", key))
        assertTrue(SolVoiceTiers.isOpenAiRealtimeEligible("https://api.openai.com/v1/chat/completions/", key))
        assertFalse(SolVoiceTiers.isOpenAiRealtimeEligible("https://api.deepseek.com/v1", key))
        assertFalse(SolVoiceTiers.isOpenAiRealtimeEligible("https://openrouter.ai/api/v1", key))
        assertFalse(SolVoiceTiers.isOpenAiRealtimeEligible("https://api.openai.com/v1", "sk-short"))
        assertFalse(SolVoiceTiers.isOpenAiRealtimeEligible("https://api.openai.com/v1", ""))
    }

    @Test
    fun providerCapabilityMapSkipsAllTextOnlyProvidersAndAllowlistsAudioHosts() {
        // Known text-only providers NEVER get WAV uploads
        val textOnly = listOf(
            "https://api.deepseek.com/v1" to "deepseek-chat",
            "https://api.anthropic.com/v1" to "claude-sonnet-4-20250514",
            "https://api.moonshot.cn/v1" to "kimi-k2",
            "https://open.bigmodel.cn/api/paas/v4" to "glm-4-plus",
            "https://ark.cn-beijing.volces.com/api/v3" to "doubao-pro-32k",
            "https://api.x.ai/v1" to "grok-3",
            "https://api.mistral.ai/v1" to "mistral-large-latest",
            "https://openrouter.ai/api/v1" to "deepseek/deepseek-chat",
        )
        for ((url, model) in textOnly) {
            assertFalse("BYOK auto-probe must skip $url", SolCloudAsrClient.supportsCloudAsr(url, model))
            assertTrue("transcriptionModelsFor must be empty for $url", SolCloudAsrClient.transcriptionModelsFor(url).isEmpty())
            assertEquals("audioChatModelFor must be blank for $url", "", SolCloudAsrClient.audioChatModelFor(url, model))
        }

        // Unknown arbitrary LLM relay is NOT auto-probed, but IS allowed when explicitly set as dedicated ASR
        assertFalse(SolCloudAsrClient.supportsCloudAsr("https://my-llm.example.com/v1", "llama-3", isDedicatedAsr = false))
        assertTrue(SolCloudAsrClient.supportsCloudAsr("https://my-whisper.example.com/v1", "whisper-1", isDedicatedAsr = true))

        // Audio-capable allowlisted hosts
        assertTrue(SolCloudAsrClient.supportsCloudAsr("https://api.openai.com/v1", "gpt-4o"))
        assertTrue(SolCloudAsrClient.supportsCloudAsr("https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3"))
        assertTrue(SolCloudAsrClient.supportsCloudAsr("https://api.groq.com/openai/v1", "llama-3.3-70b"))
        assertEquals("FunAudioLLM/SenseVoiceSmall", SolCloudAsrClient.transcriptionModelsFor("https://api.siliconflow.cn/v1").first())
        assertEquals("gpt-4o-mini-transcribe", SolCloudAsrClient.transcriptionModelsFor("https://api.openai.com/v1").first())
        assertEquals("whisper-large-v3-turbo", SolCloudAsrClient.transcriptionModelsFor("https://api.groq.com/openai/v1").first())

        val gemini = "https://generativelanguage.googleapis.com/v1beta/openai"
        assertTrue(SolCloudAsrClient.transcriptionModelsFor(gemini).isEmpty())
        assertEquals("gemini-2.5-flash", SolCloudAsrClient.audioChatModelFor(gemini, "deepseek-chat"))
        assertEquals("gemini-2.0-flash", SolCloudAsrClient.audioChatModelFor(gemini, "gemini-2.0-flash"))
        assertTrue(SolCloudAsrClient.supportsCloudAsr(gemini, ""))
        assertTrue(SolCloudAsrClient.supportsCloudAsr("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-max"))
        assertEquals("qwen-omni-turbo", SolCloudAsrClient.audioChatModelFor("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-max"))
        assertEquals("https://x.io/v1", SolCloudAsrClient.normalizeBaseUrl(" https://x.io/v1/chat/completions/ "))
        assertEquals("api.openai.com", SolCloudAsrClient.hostOf("https://API.openai.com/v1"))
    }

    @Test
    fun httpsEnforcedForDedicatedAsrUrlExceptLoopbackAndLan() {
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("https://api.siliconflow.cn/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("https://api.openai.com/v1/audio/transcriptions"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://localhost:8000/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://127.0.0.1:9000/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://192.168.15.123:8080/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://10.0.0.5:8080/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://172.16.4.2:8080/v1"))
        assertTrue(SolCloudAsrClient.isAllowedAsrUrl("http://172.31.255.1:8080/v1"))

        assertFalse(SolCloudAsrClient.isAllowedAsrUrl("http://api.openai.com/v1"))
        assertFalse(SolCloudAsrClient.isAllowedAsrUrl("http://evil.example.com/v1"))
        assertFalse(SolCloudAsrClient.isAllowedAsrUrl("http://172.32.0.1/v1"))
        assertFalse(SolCloudAsrClient.isAllowedAsrUrl("ftp://api.openai.com/v1"))
        assertFalse(SolCloudAsrClient.isAllowedAsrUrl("javascript:alert(1)"))
        assertFalse(SolCloudAsrClient.isAllowedAsrUrl(""))
    }

    // ------------------------------------------------------------------ TTS init race & locale support

    @Test
    fun ttsInitGateNeverOrphansCallbackUnderConcurrentInitAndSpeak() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(200) { iter ->
                val gate = TtsInitGate()
                assertTrue(gate.beginWarmUp())
                val start = CountDownLatch(1)
                val doneCount = AtomicInteger(0)
                val speakFuture = pool.submit {
                    start.await()
                    when (gate.enqueueOrDispatch("测试语音 $iter") { doneCount.incrementAndGet() }) {
                        TtsInitGate.SpeakDecision.SpeakSystem, TtsInitGate.SpeakDecision.SpeakCloud -> {
                            doneCount.incrementAndGet()
                        }
                        is TtsInitGate.SpeakDecision.StartWarmUp, is TtsInitGate.SpeakDecision.Queued -> {
                            // Will be dispatched by completeInit below.
                        }
                    }
                }
                val initFuture = pool.submit {
                    start.await()
                    val queued = gate.completeInit(ready = iter % 2 == 0)
                    queued?.second?.invoke()
                }
                start.countDown()
                speakFuture.get(2, TimeUnit.SECONDS)
                initFuture.get(2, TimeUnit.SECONDS)
                assertEquals("iteration $iter orphaned or double-fired onDone", 1, doneCount.get())
                assertNull(gate.takePending())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun ttsLocaleSupportMarksUnavailableWhenAllLocalesMissingData() {
        // TextToSpeech.LANG_MISSING_DATA = -1, LANG_NOT_SUPPORTED = -2, LANG_AVAILABLE = 0, LANG_COUNTRY_AVAILABLE = 1
        val allMissing = SolVoiceTts.evaluateLocaleSupport(-1, -2, -1)
        assertFalse(allMissing.usable)
        assertFalse(allMissing.hasChinese)

        val enOnly = SolVoiceTts.evaluateLocaleSupport(-1, -2, 0)
        assertTrue(enOnly.usable)
        assertFalse(enOnly.hasChinese)

        val zhReady = SolVoiceTts.evaluateLocaleSupport(1, -2, -2)
        assertTrue(zhReady.usable)
        assertTrue(zhReady.hasChinese)
    }

    // ------------------------------------------------------------------ Cloud ASR over HTTP

    @Test
    fun transcriptionEndpointUploadsMultipartWavAndParsesText() {
        server.enqueue(MockResponse().setBody("""{"text":"打开微信"}"""))
        val wav = encodePcm16ToWav(ByteArray(6400))
        val result = SolCloudAsrClient(http).transcribe(wav, baseUrl(), "sk-test")
        assertEquals(SolAsrResult.Text("打开微信", "audio/transcriptions:whisper-1"), result)
        val req = server.takeRequest()
        assertEquals("/v1/audio/transcriptions", req.path)
        assertEquals("Bearer sk-test", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("name=\"file\"; filename=\"voice.wav\""))
        assertTrue(body.contains("RIFF"))
        assertTrue(body.contains("name=\"model\""))
        assertTrue(body.contains("whisper-1"))
    }

    @Test
    fun preferredModelIsTriedFirst() {
        server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
        val r = SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl(), "k", preferredModel = "FunAudioLLM/SenseVoiceSmall")
        assertEquals("audio/transcriptions:FunAudioLLM/SenseVoiceSmall", (r as SolAsrResult.Text).via)
    }

    @Test
    fun missingTranscriptionEndpointFallsBackToMultimodalChatAudio() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"“帮我查一下电量”"}}]}"""))
        val result = SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl() + "/chat/completions", "k", chatModel = "omni-x")
        assertEquals(SolAsrResult.Text("帮我查一下电量", "chat/input_audio:omni-x"), result)
        assertEquals(2, server.requestCount)
        assertEquals("/v1/audio/transcriptions", server.takeRequest().path)
        val chat = server.takeRequest()
        assertEquals("/v1/chat/completions", chat.path)
        val body = chat.body.readUtf8()
        assertTrue(body.contains("\"type\":\"input_audio\""))
        assertTrue(body.contains("\"format\":\"wav\""))
        assertTrue(body.contains("\"model\":\"omni-x\""))
        assertTrue(body.contains("UklGR")) // base64("RIFF...")
    }

    @Test
    fun authFailureStopsImmediatelyWithoutLeakingToOtherPaths() {
        server.enqueue(MockResponse().setResponseCode(401))
        val result = SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl(), "bad", chatModel = "omni-x")
        assertEquals(SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "http_401"), result)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun textOnlyProviderReportsUnsupportedSoEngineCascades() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"model does not support audio"}}"""))
        val result = SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl(), "k", chatModel = "claude-text")
        assertTrue(result is SolAsrResult.Failure)
        assertEquals(SolAsrResult.Kind.UNSUPPORTED, (result as SolAsrResult.Failure).kind)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun emptyTranscriptAndRateLimitAreDistinguished() {
        server.enqueue(MockResponse().setBody("""{"text":"  "}"""))
        assertEquals(SolAsrResult.Kind.EMPTY, (SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl(), "k") as SolAsrResult.Failure).kind)
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(SolAsrResult.Kind.RATE_LIMITED, (SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), baseUrl(), "k") as SolAsrResult.Failure).kind)
        assertEquals(SolAsrResult.Kind.AUTH, (SolCloudAsrClient(http).transcribe(ByteArray(0), baseUrl(), " ") as SolAsrResult.Failure).kind)
    }

    @Test
    fun networkFailureIsReportedAsNetwork() {
        val dead = "http://127.0.0.1:1/v1"
        val r = SolCloudAsrClient(http).transcribe(encodePcm16ToWav(ByteArray(640)), dead, "k")
        assertEquals(SolAsrResult.Kind.NETWORK, (r as SolAsrResult.Failure).kind)
    }

    @Test
    fun chatParsingHandlesSseArraysAndSenseVoiceTags() {
        val client = SolCloudAsrClient(http)
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"打开\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"抖音\"}}]}\n\ndata: [DONE]\n"
        assertEquals("打开抖音", client.parseChatText(sse))
        assertNull(client.parseChatText("data: {\"choices\":[{\"delta\":{\"content\":\"打开\"}}]}\n"))
        assertEquals("你好", client.parseChatText("""{"choices":[{"message":{"content":[{"type":"text","text":"你好"}]}}]}"""))
        assertEquals("纯文本", client.parseTranscriptionText("纯文本"))
        assertEquals("嵌套", client.parseTranscriptionText("""{"data":{"text":"嵌套"}}"""))
        assertEquals("打开设置", SolCloudAsrClient.cleanTranscript("<|zh|><|NEUTRAL|><|Speech|>打开设置"))
        assertEquals("关闭蓝牙", SolCloudAsrClient.cleanTranscript("转写结果：关闭蓝牙"))
    }

    @Test
    fun cloudAsrRetriesTransientServerFailureOnce() {
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"打开设置"}"""))
        val client = SolCloudAsrClient(http)

        val result = client.transcribeViaAudioApi(
            wav = encodePcm16ToWav(ByteArray(640)),
            base = baseUrl(),
            key = "test-key",
            model = "whisper-test",
        )

        assertEquals(SolAsrResult.Text("打开设置", "audio/transcriptions:whisper-test"), result)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun realtimeHandshakeRetryIsLimitedToOneNetworkOrTimeoutAttempt() {
        assertTrue(SolLiveVoiceEngine.shouldRetryRealtimeConnect(VolcRealtimeException.Kind.NETWORK, 0))
        assertTrue(SolLiveVoiceEngine.shouldRetryRealtimeConnect(VolcRealtimeException.Kind.TIMEOUT, 0))
        assertFalse(SolLiveVoiceEngine.shouldRetryRealtimeConnect(VolcRealtimeException.Kind.NETWORK, 1))
        assertFalse(SolLiveVoiceEngine.shouldRetryRealtimeConnect(VolcRealtimeException.Kind.AUTH, 0))
        assertFalse(SolLiveVoiceEngine.shouldRetryRealtimeConnect(VolcRealtimeException.Kind.PROTOCOL, 0))
    }

    // ------------------------------------------------------------------ Normalization & routing

    @Test
    fun asrHomophonesFillersAndHallucinationsAreCleaned() {
        assertEquals("打开微信给张三发消息", SolLiveVoiceEngine.normalizeVoiceUtterance("嗯，打开卫信给张三发消息"))
        assertEquals("打开设置开启深色模式", SolLiveVoiceEngine.normalizeVoiceUtterance("那个 打开设制开启深色魔式"))
        assertEquals("打开支付宝", SolLiveVoiceEngine.normalizeVoiceUtterance("额，打开支付包。"))
        assertEquals("打开抖音", SolLiveVoiceEngine.normalizeVoiceUtterance("<|zh|>打开抖因"))
        assertEquals("关闭蓝牙", SolLiveVoiceEngine.normalizeVoiceUtterance("呃 关闭蓝芽"))
        assertEquals("帮我玩金铲铲之战", SolLiveVoiceEngine.normalizeVoiceUtterance("嗯 帮我玩金产产之战"))
        assertEquals("打开王者荣耀", SolLiveVoiceEngine.normalizeVoiceUtterance("打开王着荣耀"))
        assertEquals("", SolLiveVoiceEngine.normalizeVoiceUtterance("谢谢观看"))
        assertEquals("", SolLiveVoiceEngine.normalizeVoiceUtterance("Thank you for watching."))
        assertEquals("", SolLiveVoiceEngine.normalizeVoiceUtterance("   "))
        assertEquals("今天天气怎么样", SolLiveVoiceEngine.normalizeVoiceUtterance("[音乐] 今天天气怎么样"))
    }

    @Test
    fun actionableVsConversationalAndGameRouting() {
        val r = SolLiveVoiceEngine.Companion
        // Core device tasks
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("打开微信给妈妈发消息", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我查一下当前电量和剩余存储空间", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("给妈妈打个电话", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("截取当前屏幕并翻译", taskRunning = false))

        // 金铲铲之战 & universal real-time gaming
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我玩金铲铲之战", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("打开金铲铲", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("金铲铲帮我搜牌", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我选强化符文", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我打一把王者荣耀", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("进入原神自动战斗", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我打一局斗地主", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.DEVICE_TASK, r.classifyUtterance("帮我推图通关", taskRunning = false))

        // Casual questions & conceptual queries -> CHAT (even when mentioning app/feature/game names!)
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("微信为什么打不开", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("什么是蓝牙", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("解释一下什么是wifi", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("为什么手机电量掉得这么快", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("金铲铲怎么出装", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("给我讲个关于宇宙的冷知识", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.CHAT, r.classifyUtterance("你好呀，今天心情怎么样", taskRunning = false))

        // Running-task stop & steer
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.STOP_TASK, r.classifyUtterance("停", taskRunning = true))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.STOP_TASK, r.classifyUtterance("取消任务。", taskRunning = true))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.STEER_TASK, r.classifyUtterance("改成发给李四", taskRunning = true))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.IGNORE, r.classifyUtterance("停", taskRunning = false))
        assertEquals(SolLiveVoiceEngine.UtteranceRoute.IGNORE, r.classifyUtterance("", taskRunning = false))
    }

    // ------------------------------------------------------------------ Error clarity

    @Test
    fun errorStatesAreActionableAndNeverTheIdlePrompt() {
        val idlePrompt = SolLiveVoiceEngine.VoiceState().statusPrompt
        for (f in SolVoiceTiers.Failure.entries) {
            for (hasKey in listOf(true, false)) {
                val c = SolVoiceTiers.errorCopy(f, hasKey, "api.deepseek.com", "detail")
                assertNotEquals(idlePrompt, c.statusPrompt)
                assertTrue(c.errorMessage.isNotBlank())
            }
        }
        val noKey = SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.NO_RECOGNIZER, hasCloudApiKey = false)
        assertTrue(noKey.needsApiKeyConfig)
        assertTrue(noKey.errorMessage.contains("API Key"))
        val deepseek = SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.NO_RECOGNIZER, hasCloudApiKey = true, providerHost = "api.deepseek.com")
        assertTrue(deepseek.needsApiKeyConfig)
        assertTrue(deepseek.errorMessage.contains("api.deepseek.com"))
        assertTrue(SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.ASR_AUTH, true).needsApiKeyConfig)
        assertFalse(SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.ASR_RATE_LIMITED, true).needsApiKeyConfig)
        assertFalse(SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.NETWORK, true).needsApiKeyConfig)
        assertTrue(SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.NETWORK, false).needsApiKeyConfig)
        assertFalse(SolVoiceTiers.errorCopy(SolVoiceTiers.Failure.MIC_UNAVAILABLE, false).needsApiKeyConfig)
    }

    @Test
    fun recognizerErrorsMapToHumanCopy() {
        assertTrue(SolVoiceTiers.isBenignRecognizerError(7))
        assertTrue(SolVoiceTiers.isBenignRecognizerError(6))
        assertFalse(SolVoiceTiers.isBenignRecognizerError(2))
        assertTrue(SolVoiceTiers.describeRecognizerError(12).contains("中文"))
        assertTrue(SolVoiceTiers.describeRecognizerError(9).contains("权限"))
        assertTrue(SolVoiceTiers.describeRecognizerError(99).contains("99"))
    }

    @Test
    fun voiceStateDefaultsStayBackwardsCompatible() {
        val s = SolLiveVoiceEngine.VoiceState()
        assertEquals(SolLiveVoiceEngine.VoicePhase.IDLE, s.phase)
        assertFalse(s.needsApiKeyConfig)
        assertFalse(s.canCommitRecording)
        assertEquals(0, s.recordingSeconds)
        assertEquals(0, s.tier)
        assertEquals(0L, s.systemVoiceSheetRequest)
    }

    @Test
    fun speechTextIsSanitizedForTts() {
        assertEquals("结果 已完成", SolLiveVoiceEngine.sanitizeForSpeech("**结果** ✓ 已完成"))
        assertEquals(180, SolLiveVoiceEngine.sanitizeForSpeech("长".repeat(500)).length)
        assertEquals("看这里 好的", SolVoiceTts.sanitize("[看这里](https://x.io) 好的 https://y.io/a"))
        assertTrue(SolVoiceTts.estimateMaxSpeechMs("你好") >= 4_000L)
    }

    // ------------------------------------------------------------------ v9.5.0 Semantic EOT & Stream Stitching

    @Test
    fun semanticTurnDetectorHoldsBareAppLeadInsAndDanglingClausesWhileKeepingAtomicCommandsSnappy() {
        // 1. Atomic terminal commands & hardware toggles commit snappily (520ms)
        for (cmd in listOf("停止", "打开手电筒", "关闭蓝牙", "现在几点了", "返回桌面", "查一下电量", "今天北京天气怎么样")) {
            assertEquals(
                "Expected COMPLETE_ATOMIC for '$cmd'",
                SolSemanticTurnDetector.TurnTier.COMPLETE_ATOMIC,
                SolSemanticTurnDetector.classify(cmd),
            )
            val snap = SolSemanticTurnDetector.evaluate(
                fullText = cmd,
                continuousSilenceMs = 560,
                quietSinceLastCharMs = 260,
                speechActiveNow = false,
            )
            assertTrue("Expected snappy commit for '$cmd'", snap.shouldCommit)
        }

        // 2. Bare app lead-ins ("打开抖音", "帮我打开淘宝", "去小红书", "打开设置") MUST hold past 800ms pause!
        for (lead in listOf("打开抖音", "帮我打开淘宝", "先去小红书", "进微信", "打开设置", "打开计算器")) {
            assertEquals(
                "Expected INCOMPLETE_LEAD_IN for '$lead'",
                SolSemanticTurnDetector.TurnTier.INCOMPLETE_LEAD_IN,
                SolSemanticTurnDetector.classify(lead),
            )
            val earlyPause = SolSemanticTurnDetector.evaluate(
                fullText = lead,
                continuousSilenceMs = 900,
                quietSinceLastCharMs = 900,
                speechActiveNow = false,
            )
            assertFalse("Must NOT prematurely commit '$lead' during a 900ms pause", earlyPause.shouldCommit)
            assertTrue(earlyPause.statusHint.contains("继续说"))

            val fullSilence = SolSemanticTurnDetector.evaluate(
                fullText = lead,
                continuousSilenceMs = 1_600,
                quietSinceLastCharMs = 1_600,
                speechActiveNow = false,
            )
            assertTrue("Should commit standalone '$lead' after 1.6s silence", fullSilence.shouldCommit)
        }

        // 3. Dangling unfinished clauses ("打开抖音帮我", "打开抖音搜一下", "给张三", "然后") hold up to 1.85s
        for (dangling in listOf("打开抖音帮我", "打开抖音搜一下", "给张三", "在淘宝上", "帮我", "打开微信，", "搜一下")) {
            assertEquals(
                "Expected INCOMPLETE_DANGLING for '$dangling'",
                SolSemanticTurnDetector.TurnTier.INCOMPLETE_DANGLING,
                SolSemanticTurnDetector.classify(dangling),
            )
            assertFalse(
                SolSemanticTurnDetector.evaluate(dangling, continuousSilenceMs = 1_400, quietSinceLastCharMs = 1_400, speechActiveNow = false).shouldCommit,
            )
            assertTrue(
                SolSemanticTurnDetector.evaluate(dangling, continuousSilenceMs = 1_900, quietSinceLastCharMs = 1_900, speechActiveNow = false).shouldCommit,
            )
        }

        // 4. Complete compound instructions commit smoothly at standard window (820ms) — NOT held as bare lead-in!
        for (full in listOf("打开抖音搜雷军", "打开抖音帮我搜一下雷军", "去淘宝买一个手机壳", "打开微信给妈妈发消息说晚上回家")) {
            assertEquals(
                "Expected COMPLETE_STANDARD for '$full'",
                SolSemanticTurnDetector.TurnTier.COMPLETE_STANDARD,
                SolSemanticTurnDetector.classify(full),
            )
            assertTrue(
                SolSemanticTurnDetector.evaluate(full, continuousSilenceMs = 860, quietSinceLastCharMs = 300, speechActiveNow = false).shouldCommit,
            )
        }

        // 5. Force manual tap commits immediately even on incomplete lead-in
        assertTrue(
            SolSemanticTurnDetector.evaluate("打开抖音", continuousSilenceMs = 0, quietSinceLastCharMs = 0, speechActiveNow = true, forceCommit = true).shouldCommit,
        )
    }

    @Test
    fun semanticTurnStitcherMergesPausedSegmentsCleansFillersAndDedupsOverlap() {
        assertEquals(
            "打开抖音帮我搜一下雷军",
            SolSemanticTurnDetector.stitchSegments(listOf("打开抖音"), "嗯，帮我搜一下雷军"),
        )
        assertEquals(
            "打开抖音搜雷军",
            SolSemanticTurnDetector.stitchSegments(listOf("打开抖音"), "抖音搜雷军"),
        )
        assertEquals(
            "去淘宝找一个卖5090显卡的商家",
            SolSemanticTurnDetector.stitchSegments(listOf("去淘宝", "呃，找一个"), "卖5090显卡的商家"),
        )
        assertEquals(
            "open Chrome search Sol Next",
            SolSemanticTurnDetector.stitchSegments(listOf("open Chrome"), "search Sol Next"),
        )
        assertEquals("打开抖音搜一下雷军", SolLiveVoiceEngine.normalizeVoiceUtterance("打开豆音搜一下雷军"))
        assertEquals("打开支付宝和饿了么", SolLiveVoiceEngine.normalizeVoiceUtterance("打开支负宝和鹅了么"))
    }

    // ------------------------------------------------------------------ v9.5.0 Wake-Word, Custom Realtime API & Starling Pet

    @Test
    fun wakeWordMatcherDetectsHiAbibiVariantsAndOneShotCommandsCleanly() {
        val m1 = SolWakeWordMatcher.match("Hi, 阿比比")
        assertTrue(m1.matched)
        assertEquals("", m1.followUpCommand)

        val m2 = SolWakeWordMatcher.match("嗨阿比比，打开抖音帮我搜一下雷军")
        assertTrue(m2.matched)
        assertEquals("打开抖音帮我搜一下雷军", m2.followUpCommand)

        val m3 = SolWakeWordMatcher.match("海啊比比查一下电量")
        assertTrue(m3.matched)
        assertEquals("查一下电量", m3.followUpCommand)

        val m4 = SolWakeWordMatcher.match("hi abibi open calendar")
        assertTrue(m4.matched)
        assertEquals("open calendar", m4.followUpCommand)

        // Custom user wake phrase works cleanly
        val custom = SolWakeWordMatcher.match("你好星宝，今天天气怎么样", customPhrase = "你好星宝")
        assertTrue(custom.matched)
        assertEquals("今天天气怎么样", custom.followUpCommand)

        // Unrelated speech must NOT falsely wake
        assertFalse(SolWakeWordMatcher.match("今天下午去超市买苹果").matched)
        assertFalse(SolWakeWordMatcher.match("打开淘宝对比一下价格").matched)
    }

    @Test
    fun customRealtimeVoiceEndpointValidationAndUrlBuilderEnforceSecurity() {
        assertTrue(SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl("wss://api.openai.com/v1/realtime"))
        assertTrue(SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl("wss://dashscope.aliyuncs.com/api-ws/v1/realtime"))
        assertTrue(SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl("ws://192.168.1.50:8080/v1/realtime"))
        assertFalse(SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl("ws://evil.example.com/realtime"))
        assertFalse(SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl("javascript:alert(1)"))

        val built = ai.sol.next.calls.VolcRealtimeClient.buildOpenAiRealtimeUrl(
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
            "qwen-omni-turbo-realtime",
        )
        assertEquals("https://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen-omni-turbo-realtime", built.toString())
    }

    @Test
    fun starPetZeroTokenCommandParserHandlesCareWardrobeAndRename() {
        assertEquals(ai.sol.next.pet.SolStarPetCommandParser.PetCommand.PetHead, ai.sol.next.pet.SolStarPetCommandParser.parse("摸摸阿比比"))
        assertEquals(ai.sol.next.pet.SolStarPetCommandParser.PetCommand.FeedStardust, ai.sol.next.pet.SolStarPetCommandParser.parse("喂阿比比吃星尘"))
        assertEquals(
            ai.sol.next.pet.SolStarPetCommandParser.PetCommand.ChangeSkin(ai.sol.next.pet.StarPetSkin.AURORA_VIOLET),
            ai.sol.next.pet.SolStarPetCommandParser.parse("把小星人换成极光紫"),
        )
        assertEquals(
            ai.sol.next.pet.SolStarPetCommandParser.PetCommand.ChangeAccessory(ai.sol.next.pet.StarPetAccessory.GEEK_HEADSET),
            ai.sol.next.pet.SolStarPetCommandParser.parse("给阿比比戴上耳机"),
        )
        assertEquals(
            ai.sol.next.pet.SolStarPetCommandParser.PetCommand.Rename("小星宝"),
            ai.sol.next.pet.SolStarPetCommandParser.parse("把小星人改名叫小星宝"),
        )
        assertNull(ai.sol.next.pet.SolStarPetCommandParser.parse("打开淘宝买一个耳机"))
    }

    // ------------------------------------------------------------------ Zero-ONNX SOTA Cloud BYOK ASR Engine & Acoustic VAD

    @Test
    fun cloudAsrEngineSupportsGroqOpenAiAliyunDeepgramCustomAndSystemFallback() {
        val engine = SolCloudAsrEngine(http)
        val pcm16 = ShortArray(320) { i -> (kotlin.math.sin(2.0 * kotlin.math.PI * 500.0 * i / 16_000.0) * 8_000.0).toInt().toShort() }
        val wav = pcm16ToWavBytes(pcm16, sampleRate = 16_000)
        assertEquals(44 + pcm16.size * 2, wav.size)

        // 1. Groq Whisper v3 Turbo (multipart/form-data + Bearer token)
        server.enqueue(MockResponse().setBody("""{"text":"打开抖音搜雷军"}"""))
        val groqCfg = VoiceAsrConfig(
            baseUrl = server.url("/openai/v1/audio/transcriptions").toString(),
            apiKey = "gsk_test_key_1234",
            model = "whisper-large-v3-turbo",
            provider = SolAsrProvider.GROQ_WHISPER_TURBO,
            language = "zh",
        )
        val groqOutcome = engine.transcribeAuto(pcm16, config = groqCfg)
        assertFalse(groqOutcome.shouldFallbackToSystem)
        assertEquals(SolAsrResult.Text("打开抖音搜雷军", "groq:whisper-large-v3-turbo"), groqOutcome.result)
        val groqReq = server.takeRequest()
        assertEquals("/openai/v1/audio/transcriptions", groqReq.path)
        assertEquals("Bearer gsk_test_key_1234", groqReq.getHeader("Authorization"))
        assertTrue(groqReq.body.readUtf8().contains("whisper-large-v3-turbo"))

        // 2. OpenAI GPT-4o Transcribe with automatic fallback to whisper-1 on 400
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"model unavailable"}"""))
        server.enqueue(MockResponse().setBody("""{"text":"帮我定明天八点闹钟"}"""))
        val openAiCfg = VoiceAsrConfig(
            baseUrl = server.url("/v1/audio/transcriptions").toString(),
            apiKey = "sk-openai-test-1234",
            model = "gpt-4o-transcribe",
            provider = SolAsrProvider.OPENAI_GPT4O_TRANSCRIBE,
            language = "zh",
        )
        val openAiOutcome = engine.transcribeAuto(pcm16, config = openAiCfg)
        assertFalse(openAiOutcome.shouldFallbackToSystem)
        assertEquals(SolAsrResult.Text("帮我定明天八点闹钟", "openai:whisper-1"), openAiOutcome.result)
        assertTrue(server.takeRequest().body.readUtf8().contains("gpt-4o-transcribe"))
        assertTrue(server.takeRequest().body.readUtf8().contains("whisper-1"))

        // 3. Aliyun FunASR / Paraformer
        server.enqueue(MockResponse().setBody("""{"text":"查一下手机剩余电量"}"""))
        val aliyunCfg = VoiceAsrConfig(
            baseUrl = server.url("/compatible-mode/v1/audio/transcriptions").toString(),
            apiKey = "sk-dashscope-test",
            model = "paraformer-v2",
            provider = SolAsrProvider.ALIYUN_FUNASR,
        )
        val aliyunOutcome = engine.transcribeAuto(pcm16, config = aliyunCfg)
        assertEquals(SolAsrResult.Text("查一下手机剩余电量", "aliyun:paraformer-v2"), aliyunOutcome.result)
        assertEquals("/compatible-mode/v1/audio/transcriptions", server.takeRequest().path)

        // 4. Deepgram Nova-3 (binary audio/wav + Token auth + nested JSON results)
        server.enqueue(
            MockResponse().setBody(
                """{"results":{"channels":[{"alternatives":[{"transcript":"Hello Sol Next, open calendar."}]}]}}""",
            ),
        )
        val dgCfg = VoiceAsrConfig(
            baseUrl = server.url("/v1/listen?model=nova-3&smart_format=true&detect_language=true").toString(),
            apiKey = "dg_secret_key",
            model = "nova-3",
            provider = SolAsrProvider.DEEPGRAM_NOVA3,
            language = "auto",
        )
        val dgOutcome = engine.transcribeAuto(pcm16, config = dgCfg)
        assertFalse(dgOutcome.shouldFallbackToSystem)
        assertEquals(SolAsrResult.Text("Hello Sol Next, open calendar.", "deepgram:nova-3"), dgOutcome.result)
        val dgReq = server.takeRequest()
        assertEquals("Token dg_secret_key", dgReq.getHeader("Authorization"))
        assertTrue(dgReq.getHeader("Content-Type")!!.startsWith("audio/wav"))
        assertTrue(dgReq.path!!.contains("model=nova-3"))
        assertTrue(dgReq.path!!.contains("detect_language=true"))

        // 5. Custom OpenAI-Compatible (SiliconFlow SenseVoiceSmall)
        server.enqueue(MockResponse().setBody("""{"text":"<|zh|><|NEUTRAL|>打开高德地图"}"""))
        val customCfg = VoiceAsrConfig(
            baseUrl = server.url("/v1").toString(),
            apiKey = "sk-sf-test",
            model = "FunAudioLLM/SenseVoiceSmall",
            provider = SolAsrProvider.CUSTOM_OPENAI_COMPAT,
        )
        val customOutcome = engine.transcribeAuto(pcm16, config = customCfg)
        assertEquals(SolAsrResult.Text("打开高德地图", "custom:FunAudioLLM/SenseVoiceSmall"), customOutcome.result)
        assertEquals("/v1/audio/transcriptions", server.takeRequest().path)

        // 6. Zero-Key SYSTEM_NATIVE automatically signals Android built-in SpeechRecognizer fallback
        val systemOutcome = engine.transcribeAuto(pcm16, config = VoiceAsrConfig(provider = SolAsrProvider.SYSTEM_NATIVE))
        assertEquals(SolAsrProvider.SYSTEM_NATIVE, systemOutcome.provider)
        assertTrue(systemOutcome.shouldFallbackToSystem)
    }

    @Test
    fun builtInTtsSentenceChunkingAndOptionalCloudTtsConfigWorkCleanly() {
        val chunks = SolVoiceTts.splitIntoSentences("你好！我已经帮你查到今天的天气了。北京晴，二十五度；记得多喝水\n还有什么需要吗？")
        assertEquals(5, chunks.size)
        assertEquals("你好！", chunks[0])
        assertEquals("我已经帮你查到今天的天气了。", chunks[1])
        assertEquals("北京晴，二十五度；", chunks[2])
        assertEquals("记得多喝水", chunks[3])
        assertEquals("还有什么需要吗？", chunks[4])

        val defaultCfg = SolRealtimeVoiceConfig()
        assertFalse(defaultCfg.cloudTtsEnabled)
        assertEquals(SolTtsProvider.SYSTEM_BUILTIN, defaultCfg.cloudTtsProvider)
        assertFalse(defaultCfg.hasCloudTtsConfigured)

        val enabledCloudTts = defaultCfg.copy(
            cloudTtsEnabled = true,
            cloudTtsProvider = SolTtsProvider.OPENAI_COMPAT_TTS,
            cloudTtsBaseUrl = "https://api.openai.com/v1",
            cloudTtsApiKey = "sk-test-tts-key",
            cloudTtsModel = "gpt-4o-mini-tts",
            cloudTtsVoice = "nova",
        )
        assertTrue(enabledCloudTts.hasCloudTtsConfigured)
        val body = SolVoiceTts.buildCloudTtsRequestJson("gpt-4o-mini-tts", "nova", "测试")
        assertTrue(body.contains("\"model\":\"gpt-4o-mini-tts\""))
        assertTrue(body.contains("\"voice\":\"nova\""))
        assertTrue(body.contains("\"response_format\":\"mp3\""))
    }
}
