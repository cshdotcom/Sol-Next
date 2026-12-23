/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SolFreeCloudVoiceTest {

    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun freeCloudAsrUploadsMultipartWithClientHeaderAndNoApiKeyRequired() {
        server.enqueue(MockResponse().setBody("""{"text":"<|zh|><|NEUTRAL|>打开微信发消息","language":"zh"}"""))
        val client = SolFreeCloudVoiceClient(
            baseUrl = server.url("/v1/voice").toString(),
            asrHttp = http,
            ttsHttp = http,
        )
        val pcm = ByteArray(3200) { (it % 127).toByte() }
        val res = client.transcribePcm16(pcm, language = "zh")
        assertEquals(SolAsrResult.Text("打开微信发消息", "sol_free_cloud"), res)

        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1/voice/audio/transcriptions", req.path)
        assertEquals(SolFreeCloudVoiceClient.CLIENT_HEADER_VALUE, req.getHeader(SolFreeCloudVoiceClient.CLIENT_HEADER_NAME))
        assertNull(req.getHeader("Authorization"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("sensevoice-small"))
        assertTrue(body.contains("voice.wav"))
    }

    @Test
    fun freeCloudTtsSynthesizesCachesShortPhrasesAndSupportsInstantCancellation() {
        val fakeMp3 = ByteArray(256) { (it and 0xFF).toByte() }
        server.enqueue(MockResponse().setBody(okio.Buffer().write(fakeMp3)))
        val client = SolFreeCloudVoiceClient(
            baseUrl = server.url("/v1/voice").toString(),
            asrHttp = http,
            ttsHttp = http,
        )

        val first = client.synthesizeSpeech("好的，正在打开微信。", sid = SolLocalNeuralTts.SID_ZH_MALE_CALM, speed = 1.1f)
        assertArrayEquals(fakeMp3, first)
        assertEquals(1, server.requestCount)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1/voice/audio/speech", req.path)
        assertEquals(SolFreeCloudVoiceClient.CLIENT_HEADER_VALUE, req.getHeader(SolFreeCloudVoiceClient.CLIENT_HEADER_NAME))
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"voice\":\"sid:58\""))
        assertTrue(body.contains("好的，正在打开微信。"))

        // Second identical short phrase hits in-memory client LRU cache (0 network calls!)
        val cached = client.synthesizeSpeech("好的，正在打开微信。", sid = SolLocalNeuralTts.SID_ZH_MALE_CALM, speed = 1.1f)
        assertArrayEquals(fakeMp3, cached)
        assertEquals(1, server.requestCount)

        // Pre-cancelled call must not hit the server and must NOT trip circuit breaker
        var cancelled = false
        val aborted = client.synthesizeSpeech("新的一句", sid = 3, onCall = { call ->
            call.cancel()
            cancelled = call.isCanceled()
        })
        assertTrue(cancelled)
        assertNull(aborted)
        assertEquals(1, server.requestCount)
        assertFalse(client.isTtsCoolingDown())
    }

    @Test
    fun independentAsrAndTtsCircuitBreakersTripCooldownAndRecoverAutomatically() {
        val clock = AtomicLong(1_000L)
        val client = SolFreeCloudVoiceClient(
            baseUrl = server.url("/v1/voice").toString(),
            asrHttp = http,
            ttsHttp = http,
            clockMs = { clock.get() },
        )

        // 2 consecutive TTS 503s trip ONLY TTS circuit breaker (not ASR!)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        assertNull(client.synthesizeSpeech("第一句"))
        assertFalse(client.isTtsCoolingDown())
        assertNull(client.synthesizeSpeech("第二句"))
        assertTrue(client.isTtsCoolingDown())
        assertFalse(client.isAsrCoolingDown())

        // While cooling down, TTS fails fast with 0 network requests
        val beforeCount = server.requestCount
        assertNull(client.synthesizeSpeech("冷却中"))
        assertEquals(beforeCount, server.requestCount)

        // Advance clock past 25s cooldown -> TTS recovers cleanly
        clock.addAndGet(30_000L)
        assertFalse(client.isTtsCoolingDown())
        val mp3 = ByteArray(200) { 7 }
        server.enqueue(MockResponse().setBody(okio.Buffer().write(mp3)))
        assertArrayEquals(mp3, client.synthesizeSpeech("恢复了"))
        assertFalse(client.isTtsCoolingDown())

        // 2 consecutive ASR 503 turns (each does 2 retry attempts = 4 responses) trip ASR breaker
        repeat(4) { server.enqueue(MockResponse().setResponseCode(503)) }
        val pcm = ByteArray(3200) { 1 }
        assertTrue(client.transcribePcm16(pcm) is SolAsrResult.Failure)
        assertFalse(client.isAsrCoolingDown())
        assertTrue(client.transcribePcm16(pcm) is SolAsrResult.Failure)
        assertTrue(client.isAsrCoolingDown())

        // Verify health probe only resets ASR breaker (and only when ok=true), keeping TTS breaker independent
        val clock2 = AtomicLong(100_000L)
        val server2 = MockWebServer()
        server2.start()
        try {
            val isolated = SolFreeCloudVoiceClient(
                baseUrl = server2.url("/v1/voice").toString(),
                asrHttp = http,
                ttsHttp = http,
                clockMs = { clock2.get() },
            )
            // Trip both ASR and TTS breakers at t=100s
            repeat(4) { server2.enqueue(MockResponse().setResponseCode(503)) }
            assertTrue(isolated.transcribePcm16(pcm) is SolAsrResult.Failure)
            assertTrue(isolated.transcribePcm16(pcm) is SolAsrResult.Failure)
            server2.enqueue(MockResponse().setResponseCode(503))
            server2.enqueue(MockResponse().setResponseCode(503))
            assertNull(isolated.synthesizeSpeech("tts失败A"))
            assertNull(isolated.synthesizeSpeech("tts失败B"))
            assertTrue(isolated.isAsrCoolingDown())
            assertTrue(isolated.isTtsCoolingDown())

            // Health response with ok=false must NOT reset ASR breaker
            server2.enqueue(MockResponse().setBody("""{"ok":false}"""))
            isolated.warmConnection()
            assertTrue(isolated.isAsrCoolingDown())
            assertTrue(isolated.isTtsCoolingDown())

            // Advance past warm interval (45s) & cooldown (25s), re-trip half-open breakers with 1 failure each,
            // then verify ok=true health resets ONLY ASR breaker while keeping TTS breaker independent
            clock2.addAndGet(46_000L)
            repeat(2) { server2.enqueue(MockResponse().setResponseCode(503)) }
            assertTrue(isolated.transcribePcm16(pcm) is SolAsrResult.Failure)
            server2.enqueue(MockResponse().setResponseCode(503))
            assertNull(isolated.synthesizeSpeech("tts失败C"))
            assertTrue(isolated.isAsrCoolingDown())
            assertTrue(isolated.isTtsCoolingDown())

            server2.enqueue(MockResponse().setBody("""{"ok":true}"""))
            isolated.warmConnection()
            assertFalse(isolated.isAsrCoolingDown())
            assertTrue(isolated.isTtsCoolingDown())

            // resetTtsBreaker clears TTS independently
            isolated.resetTtsBreaker()
            assertFalse(isolated.isTtsCoolingDown())
        } finally {
            server2.shutdown()
        }
    }

    @Test
    fun splitForSynthesisPreservesLongTextWithoutTruncationAndRespectsLimit() {
        val longText = buildString {
            repeat(45) { idx ->
                append("第${idx + 1}步已经完成，现在继续检查页面底部确认按钮。")
            }
        }
        assertTrue(longText.length > SolFreeCloudVoiceClient.MAX_TTS_INPUT_CHARS)
        val chunks = SolFreeCloudVoiceClient.splitForSynthesis(longText)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.isNotEmpty() && it.length <= SolFreeCloudVoiceClient.MAX_TTS_INPUT_CHARS })
        assertEquals(longText, chunks.joinToString(""))

        // Single unbroken 1,350-char token still splits cleanly <= 600 chars without dropping tail characters
        val unbroken = "a".repeat(1350)
        val unbrokenChunks = SolFreeCloudVoiceClient.splitForSynthesis(unbroken, maxChars = 600)
        assertTrue(unbrokenChunks.size >= 3)
        assertTrue(unbrokenChunks.all { it.isNotEmpty() && it.length <= 600 })
        assertEquals(unbroken, unbrokenChunks.joinToString(""))
    }

    @Test
    fun localOnlyVoiceModeStrictlyBlocksCloudTtsAndFreeCloudVoice() {
        val cloudConfigured = SolRealtimeVoiceConfig(
            engineMode = SolVoiceEngineMode.AUTO,
            freeCloudVoiceEnabled = true,
            cloudTtsEnabled = true,
            cloudTtsProvider = SolTtsProvider.OPENAI_COMPAT_TTS,
            cloudTtsBaseUrl = "https://api.openai.com/v1",
            cloudTtsApiKey = "sk-test-cloud-tts-key",
        )
        assertTrue(cloudConfigured.hasCloudTtsConfigured)
        assertTrue(cloudConfigured.useBuiltInFreeCloudVoice)

        val localOnly = cloudConfigured.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY)
        assertFalse(localOnly.hasCloudTtsConfigured)
        assertFalse(localOnly.useBuiltInFreeCloudVoice)
    }

    @Test
    fun cloudAsrEngineSupportsSolFreeCloudAndSiliconFlowFreeWhilePreservingDefaults() {
        val engine = SolCloudAsrEngine(http)
        val pcm16 = ShortArray(320) { 100 }

        // 1. SOL_FREE_CLOUD works with empty API key
        server.enqueue(MockResponse().setBody("""{"text":"帮我点开小红书"}"""))
        val freeCfg = VoiceAsrConfig(
            baseUrl = server.url("/v1/voice/audio/transcriptions").toString(),
            apiKey = "",
            model = "sensevoice-small",
            provider = SolAsrProvider.SOL_FREE_CLOUD,
        )
        assertTrue(freeCfg.configured)
        val freeOut = engine.transcribeAuto(pcm16, config = freeCfg)
        assertFalse(freeOut.shouldFallbackToSystem)
        assertEquals(SolAsrResult.Text("帮我点开小红书", "sol_free_cloud"), freeOut.result)

        // 2. SILICONFLOW_FREE preset works with API key
        server.enqueue(MockResponse().setBody("""{"text":"打开高德地图导航回家"}"""))
        val sfCfg = VoiceAsrConfig(
            baseUrl = server.url("/v1/audio/transcriptions").toString(),
            apiKey = "sk-siliconflow-free-test",
            model = "FunAudioLLM/SenseVoiceSmall",
            provider = SolAsrProvider.SILICONFLOW_FREE,
        )
        assertTrue(sfCfg.configured)
        val sfOut = engine.transcribeAuto(pcm16, config = sfCfg)
        assertFalse(sfOut.shouldFallbackToSystem)
        assertEquals(SolAsrResult.Text("打开高德地图导航回家", "siliconflow:FunAudioLLM/SenseVoiceSmall"), sfOut.result)

        // 3. SolRealtimeVoiceConfig defaults enable free cloud voice in AUTO mode, disabled in LOCAL_ONLY
        val defCfg = SolRealtimeVoiceConfig()
        assertTrue(defCfg.freeCloudVoiceEnabled)
        assertTrue(defCfg.useBuiltInFreeCloudVoice)
        assertFalse(defCfg.cloudTtsEnabled)
        assertFalse(defCfg.hasCloudTtsConfigured)
        assertFalse(defCfg.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY).useBuiltInFreeCloudVoice)
        assertFalse(defCfg.copy(freeCloudVoiceEnabled = false).useBuiltInFreeCloudVoice)

        // 4. URL inference recognizes both new providers
        assertEquals(SolAsrProvider.SOL_FREE_CLOUD, SolAsrProvider.inferFromUrl("https://api.solnext.app/v1/voice/audio/transcriptions"))
        assertEquals(SolAsrProvider.SILICONFLOW_FREE, SolAsrProvider.inferFromUrl("https://api.siliconflow.cn/v1/audio/transcriptions"))
    }
}
