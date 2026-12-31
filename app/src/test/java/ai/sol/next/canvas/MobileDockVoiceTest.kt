// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.voice.encodePcm16ToWav
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class MobileDockVoiceTest {
    private val profile = ProviderProfile(
        id = "voice", name = "Test", kind = "custom", baseUrl = "https://voice.test/v1",
        apiKey = "test-only", chatModel = "whisper-1", voiceModel = "gpt-4o-mini-transcribe",
    )

    @Test fun onlyExplicitPhoneApprovalAllowsFallbackRecognition() {
        val tts = checkNotNull(DockVoiceRoute.from(profile.copy(voiceModel = "tts-1")))
        val missing = DockVoiceRoute.from(null)
        assertFalse(tts.canListen(phoneApproved = false))
        assertFalse(missing.canListen(phoneApproved = false))
        assertTrue(missing.canListen(phoneApproved = true))
        assertTrue(DockVoiceRoute.from(profile).canListen(phoneApproved = false))
    }

    @Test fun relayAndOnDeviceReadinessDoNotImplyPhoneApproval() {
        val missing = DockVoiceRoute.from(null)
        assertTrue(missing.canListen(phoneApproved = false, relayReady = true))
        assertTrue(missing.canListen(phoneApproved = false, onDeviceReady = true))
        assertFalse(missing.canListen(phoneApproved = false, onDeviceReady = false, relayReady = false))
        for (message in listOf(MobileDockVoice.DOWNLOAD_ASR, MobileDockVoice.DOWNLOAD_TTS)) {
            assertTrue(message.contains("暂不可用"))
            assertFalse(listOf("下载", "本地", "免费", "手机语音").any(message::contains))
        }
    }

    @Test fun noVoiceSlotOrAmbiguousCapabilityCannotChooseAnEngine() {
        assertNull(DockVoiceRoute.from(null))
        for (model in listOf("", "   ", "deepseek-flash", "whisper-1-chat", "unknown-tts", "tts-1/preview")) {
            assertNull(DockVoiceRoute.from(profile.copy(voiceModel = model)))
        }
        assertNull(DockVoiceRoute.from(profile.copy(protocol = "anthropic")))
        assertNull(DockVoiceRoute.from(profile.copy(baseUrl = "https://api.deepseek.com/v1")))
        assertNull(DockVoiceRoute.from(profile.copy(baseUrl = "https://voice.test/audio/speech")))
        assertNull(DockVoiceRoute.from(profile.copy(baseUrl = "https://voice.test/audio/transcriptions", voiceModel = "tts-1")))
    }

    @Test fun endpointAndCredentialChecksCannotRerouteAnInFlightRecording() {
        for (url in listOf("http://voice.test/v1", "https://user@voice.test", "https://voice.test?key=test",
            "https://voice.test/v1#ignored", "http://192.168.example.test")) {
            assertNull(DockVoiceRoute.from(profile.copy(baseUrl = url)))
        }
        assertNull(DockVoiceRoute.from(profile.copy(apiKey = "")))
        assertNull(DockVoiceRoute.from(profile.copy(apiKey = "bad\nheader")))
        val route = checkNotNull(DockVoiceRoute.from(profile))
        assertTrue(route.unchanged(profile.copy(chatModel = "unused")))
        assertFalse(route.unchanged(null))
        assertFalse(route.unchanged(profile.copy(id = "new")))
        assertFalse(route.unchanged(profile.copy(apiKey = "replacement")))
        assertFalse(route.unchanged(profile.copy(baseUrl = "https://other.test")))
        assertFalse(route.unchanged(profile.copy(voiceModel = "whisper-1")))
    }

    @Test fun microphonePermissionIsNotTransferredToANewVoiceProfile() {
        val request = DockVoiceRequest(DockVoiceMode.DICTATE, 1, 2, 0, 4, profile)
        assertTrue(request.current(DockState(), 1, 2, 0, 4, profile))
        assertFalse(request.current(DockState(), 1, 2, 0, 4, null))
        assertFalse(request.current(DockState(), 1, 2, 0, 4, profile.copy(baseUrl = "https://other.test")))
    }

    @Test fun modelCapabilitiesAreSeparateAndDoNotSubstituteChatOrDefaultModels() {
        val voice = checkNotNull(DockVoiceRoute.from(profile.copy(voiceModel = "tts-1-hd")))
        assertFalse(voice.recognizes)
        assertTrue(runCatching { voice.transcription(ByteArray(1)) }.isFailure)
        val request = voice.speech("你好")
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("/v1/audio/speech", request.url.encodedPath)
        assertTrue(body.contains("\"model\":\"tts-1-hd\""))
        assertTrue(body.contains("你好"))
        assertFalse(body.contains("whisper"))
        val asr = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = "http://127.0.0.1/audio/transcriptions", apiKey = "")))
        assertTrue(asr.recognizes)
        assertTrue(runCatching { asr.speech("never") }.isFailure)
        val local = asr.transcription(byteArrayOf(1))
        assertEquals("/audio/transcriptions", local.url.encodedPath)
        assertNull(local.header("Authorization"))
    }

    @Test fun liveRetriesOnceOnTransientFailuresButDoesNotResubmitOnSilenceAuthOrRouteChange() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val route = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = server.url("/v1").toString())))
            val wav = encodePcm16ToWav(ByteArray(160))
            for (code in listOf(502, 503)) {
                val before = server.requestCount
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "0"))
                server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
                assertEquals("你好", route.transcribeLive(wav) { true })
                assertEquals(before + 2, server.requestCount)
            }
            for (reply in listOf(MockResponse().setResponseCode(401), MockResponse().setResponseCode(429),
                MockResponse().setBody("""{"text":""}"""))) {
                val before = server.requestCount
                server.enqueue(reply)
                assertNull(route.transcribeLive(wav) { true })
                assertEquals(before + 1, server.requestCount)
            }
            val before = server.requestCount
            server.enqueue(MockResponse().setResponseCode(503))
            assertNull(route.transcribeLive(wav) { server.requestCount == before })
            assertEquals(before + 1, server.requestCount)
        }
    }

    @Test fun aValidEmptyClipKeepsListeningWithoutResendingOrChangingManualDictation() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val route = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = server.url("/v1").toString())))
            val wav = encodePcm16ToWav(ByteArray(160))
            for (reply in listOf("""{"text":""}""", """{"data":{"text":"   "}}""", """{"text":"<|zh|><|NEUTRAL|>"}""")) {
                server.enqueue(MockResponse().setBody(reply))
                assertEquals("", withTimeoutOrNull(9_000L) { route.transcribeClip(wav) })
            }
            server.enqueue(MockResponse().setBody("""{"text":"继续检查"}"""))
            assertEquals("继续检查", route.transcribeClip(wav))
            server.enqueue(MockResponse().setBody("""{"text":""}"""))
            assertNull(route.transcribe(wav))
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun emptyAudioResultIsDistinctFromTimeoutInvalidResponseAndNetworkFailure() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val route = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = server.url("/v1").toString())))
            val wav = encodePcm16ToWav(ByteArray(160))
            for (reply in listOf(MockResponse().setBody(""), MockResponse().setBody("{}"),
                MockResponse().setResponseCode(503))) {
                server.enqueue(reply)
                assertTrue(runCatching { route.transcribeClip(wav) }.isFailure)
            }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            assertNull(withTimeoutOrNull(1_000L) { route.transcribeClip(wav) })
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun singleAttemptOnlyAndNoRedirectsForPrivateAudio() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            val route = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = server.url("/v1").toString())))
            val wav = encodePcm16ToWav(ByteArray(160))
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            assertEquals("你好", route.transcribe(wav))
            val upload = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/audio/transcriptions", upload.path)
            val body = upload.body.readUtf8()
            assertTrue(body.contains("RIFF"))
            assertTrue(body.contains(profile.voiceModel))
            assertFalse(body.contains(profile.chatModel))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("<html>not an utterance</html>"))
            repeat(3) { assertTrue(runCatching { route.transcribe(wav) }.isFailure) }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun foregroundAsrRecoversByClipAndNeverRetriesLoginErrorsOrOldTurns() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val route = checkNotNull(DockVoiceRoute.from(profile.copy(baseUrl = server.url("/v1").toString())))
            val wav = encodePcm16ToWav(ByteArray(160))
            val turns = MobileChatUtterances()
            var time = 100L
            val asr = ConversationAsr { time }
            suspend fun recognize(changeTurn: Boolean = false): String? {
                val stamp = turns.generation
                return asr.recognize({ turns.current(stamp) }) {
                    try { route.transcribeClip(wav, conversation = true) }
                    finally { if (changeTurn) turns.finishTurn() }
                }
            }
            fun reply() = MockResponse().setBody("""{"text":"下一句"}""")
            server.enqueue(reply())
            assertEquals("下一句", recognize())
            turns.finishTurn()
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(reply())
            assertEquals("下一句", recognize())
            assertEquals(3, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(502))
            server.enqueue(MockResponse().setResponseCode(504))
            assertNull(recognize())
            server.enqueue(reply())
            assertEquals("下一句", recognize())
            assertEquals(6, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(503))
            assertNull(recognize(true))
            assertEquals(7, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(429))
            assertNull(recognize())
            time += 4000L
            assertNull(recognize())
            assertEquals(8, server.requestCount)
            time += 1000L
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(401, (runCatching { recognize() }.exceptionOrNull() as SpeechServiceError).status)
            assertEquals(9, server.requestCount)
        }
    }

    @Test fun relayDoesNotRetryCancelledStaleOrEmptySpeech() = runBlocking<Unit> {
        val asr = ConversationAsr { 0L }
        var count = 0
        assertEquals("", asr.recognize({ true }) { count++; "" })
        assertNull(asr.recognize({ false }) { count++; "late" })
        assertTrue(runCatching {
            asr.recognize({ true }) { count++; throw kotlinx.coroutines.CancellationException("end") }
        }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(2, count)
    }
}
