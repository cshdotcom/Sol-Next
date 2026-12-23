// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.voice

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class SolVoiceContinuityTest {
    @Test fun cloudSpeechCanBeCancelledBeforeNetworkExecutionAndSendsTheEntireText() {
        MockWebServer().use { server ->
            val cfg = SolRealtimeVoiceConfig(
                cloudTtsBaseUrl = server.url("/v1").toString(), cloudTtsApiKey = "test",
            )
            val text = "好".repeat(500) + "最后一句"
            var cancelled = false
            assertEquals(null, SolVoiceTts.fetchCloudTtsAudioBytes(text, cfg, sid = 3, onCall = {
                it.cancel()
                cancelled = it.isCanceled()
            }))
            assertTrue(cancelled)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setBody("x".repeat(100)))
            assertEquals(100, SolVoiceTts.fetchCloudTtsAudioBytes(text, cfg, sid = 3)?.size)
            assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8().contains(text))
        }
    }

    @Test fun openQueueNotifiesAfterDrainAndIgnoresStaleOrFinalNotifications() {
        var empty = 0
        val signal = SolVoiceTts.StreamDrainSignal { empty++ }
        signal.admit()
        signal.admit()
        assertEquals(null, signal.consumed(all = false))
        val stale = requireNotNull(signal.consumed(all = false))
        signal.admit()
        stale()
        assertEquals(0, empty)
        requireNotNull(signal.consumed(all = true)).invoke()
        assertEquals(1, empty)
        assertEquals(null, signal.consumed(all = true))
        signal.admit()
        val afterClose = requireNotNull(signal.consumed(all = true))
        signal.close()
        afterClose()
        assertEquals(1, empty)
    }

    @Test fun interruptedVoiceFramesSurviveRingWrapAndMuteClearsThem() {
        val roll = LiveVoicePreRoll()
        val scratch = ShortArray(320)
        repeat(18) { index ->
            scratch.fill(index.toShort())
            roll.push(scratch)
        }
        scratch.fill(0)
        for (expected in 6..17) {
            assertTrue(roll.read(scratch))
            assertTrue(scratch.all { it.toInt() == expected })
        }
        assertFalse(roll.read(scratch))
        roll.push(scratch)
        roll.clear()
        assertFalse(roll.read(scratch))
    }

    @Test fun calibratedVoiceVadDoesNotLearnFirstSpokenFramesAsSilence() {
        val vad = SolAcousticVad(initialNoiseFloor = 0.012f)
        val speech = ShortArray(320) { (12_000 * kotlin.math.sin(2 * Math.PI * 400 * it / 16_000)).toInt().toShort() }
        repeat(5) { vad.processFrame(speech) }
        assertTrue(vad.inSpeech)
        assertEquals(0, vad.speechStartFrame)
        vad.reset()
        assertEquals(0.012f, vad.noiseFloor, 0f)
        val energy = SolEnergyVad(initialNoiseFloor = vad.noiseFloor)
        repeat(25) { energy.accept(0.015f) }
        assertFalse(energy.speechDetected)
        repeat(8) { energy.accept(0.15f) }
        assertTrue(energy.speechDetected)
        assertEquals(25, energy.speechStartFrame)
    }

    @Test fun sessionDrainWaitsForDispatchedAndPendingClauses() {
        val session = SolVoiceTts.SystemStreamSession(1) {}
        assertTrue(session.admit("早上好，"))
        assertTrue(session.admit("准备出发。"))
        session.finished = true
        assertFalse(session.admit("duplicate"))
        session.dispatching = true
        assertEquals("早上好，", session.pendingClauses.removeFirst())
        assertFalse(session.drained())
        assertEquals("准备出发。", session.pendingClauses.removeFirst())
        assertFalse(session.drained())
        session.inFlightIds.add("last")
        session.dispatching = false
        assertFalse(session.drained())
        session.inFlightIds.clear()
        assertTrue(session.drained())
    }

    @Test fun sanitizeSplitLinksCodeAndNestedToolObjectsWithoutLosingSpokenTail() {
        val filter = SpokenTextFilter()
        assertEquals("看这里", filter.clean("**[看这里](https://example."))
        assertEquals("请稍等，", filter.clean("org/doc) 请稍等，"))
        assertEquals("", filter.clean("```kotlin println(1)"))
        assertEquals("好了。", filter.clean("```好了。"))
        assertEquals("", filter.clean("""{"action":{"text":"xyz}"},"""))
        assertEquals("已完成", filter.clean(""""steps":[1,2]}已完成"""))
        assertEquals("完".repeat(500), SolVoiceTts.sanitize("完".repeat(500)))
    }

    @Test fun terminalOnlyContentIsSpokenExactlyOnce() {
        assertEquals("还有一条。", SolLiveVoiceEngine.remainingSpeech("完成。还有", "还有", "完成。还有一条。"))
        assertEquals("", SolLiveVoiceEngine.remainingSpeech("完成。", "", "完成。"))
        assertEquals("尾", SolLiveVoiceEngine.remainingSpeech("开头尾", "尾", "不同的结束"))
    }

    @Test fun voiceInputBuffersAndSignedOfflinePcmAreCorrect() {
        val recovery = SolLiveVoiceEngine.AudioReadRecovery()
        val frame = recovery.inputFrame(960)
        assertSame(frame, recovery.inputFrame(960))
        assertEquals(882, recovery.inputFrame(882).size)
        assertArrayEquals(shortArrayOf(32767, -32768, -1, 0),
            SolLiveVoiceEngine.voicePcm16(byteArrayOf(-1, 127, 0, -128, -1, -1, 0, 0)))
    }

    @Test fun headsetStatusFollowsSelectedOutputOnly() {
        assertTrue(SolVoiceAudioRouter.isHeadsetRoute(SolVoiceAudioRouter.routeName(26)))
        assertTrue(SolVoiceAudioRouter.isHeadsetRoute("bt_sco_legacy"))
        assertTrue(SolVoiceAudioRouter.isHeadsetRoute("headset_legacy"))
        for (route in listOf("speaker", "speaker_legacy", "earpiece", "carrier_in_call", SolVoiceAudioRouter.routeName(27))) {
            assertFalse(SolVoiceAudioRouter.isHeadsetRoute(route))
        }
    }

    @Test fun oneRetryForEofOrTimeoutButNeverAuthOrRateLimit() {
        for (cause in listOf(EOFException(), SocketTimeoutException())) {
            var attempts = 0
            val result = retryVoiceAsr {
                if (++attempts == 1) throw cause
                SolAsrResult.Text("你好", "test")
            }
            assertEquals(SolAsrResult.Text("你好", "test"), result)
            assertEquals(2, attempts)
        }
        for (kind in listOf(SolAsrResult.Kind.AUTH, SolAsrResult.Kind.RATE_LIMITED, SolAsrResult.Kind.EMPTY)) {
            var attempts = 0
            retryVoiceAsr { attempts++; SolAsrResult.Failure(kind) }
            assertEquals(1, attempts)
        }
    }

    @Test fun two503sDoNotMultiplyAcrossProviderFallbackModels() {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0")) }
            server.enqueue(MockResponse().setBody("""{"text":"must never run"}"""))
            val cfg = VoiceAsrConfig(provider = SolAsrProvider.GROQ_WHISPER_TURBO,
                baseUrl = server.url("/v1").toString(), apiKey = "test", model = "whisper-large-v3-turbo")
            val result = SolCloudAsrEngine().transcribeAuto(ShortArray(320), config = cfg)
            assertEquals(SolAsrResult.Kind.NETWORK, (result.result as SolAsrResult.Failure).kind)
            assertEquals(2, server.requestCount)
            assertTrue(result.shouldFallbackToSystem)
        }
    }

    @Test fun incompleteSseTurnRetriesWithFreshTranscriptAndHidesReasoning() {
        MockWebServer().use { server ->
            val partial = """data: {"choices":[{"delta":{"content":"丢弃"}}]}""" + "\n"
            val success = """data: {"choices":[{"delta":{"reasoning_content":"不播报"}}]}""" + "\n" +
                """data: {"choices":[{"delta":{"content":"打开"}}]}""" + "\n" +
                """data: {"choices":[{"delta":{"content":"设置"}}]}""" + "\ndata: [DONE]\n"
            for (body in listOf(partial, success)) server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
            val client = SolCloudAsrClient(OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build())
            val result = client.transcribeViaChatAudio(encodePcm16ToWav(ByteArray(640)), server.url("/v1").toString(), "test", "omni")
            assertEquals("打开设置", (result as SolAsrResult.Text).text)
            assertEquals(2, server.requestCount)
        }
    }
}
