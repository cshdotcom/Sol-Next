// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.canvas.orbit.PendingImeRequest
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolVoiceEngineMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MobileVoiceCaptureTest {
    @Test fun localOnlyExcludesConfiguredCloudAndUnverifiedSystemSpeechEvenAfterApproval() {
        for (approved in listOf(true, false)) {
            fun select(sense: Boolean, device: Boolean) = MobileLiveTalk.selectBackend(
                hasRealtime = true, hasCloudAsr = true, hasSenseVoice = sense, hasSystemSpeech = true,
                phoneApproved = approved, localOnly = true, hasOnDeviceSpeech = device)
            assertNull(select(false, false))
            assertEquals(MobileVoiceBackend.SYSTEM_SPEECH, select(false, true))
            assertEquals(MobileVoiceBackend.LOCAL_SENSEVOICE, select(true, false))
            assertEquals(MobileVoiceBackend.LOCAL_SENSEVOICE, select(true, true))
        }
    }

    @Test fun switchesInvalidateQueuedAudioAndPlaybackEvenIfTheOldModeIsRestored() = runTest {
        val prefs = MutableStateFlow(SolRealtimeVoiceConfig())
        val version = MutableStateFlow(0L)
        val initial = MobileVoicePolicy(prefs, version)
        assertTrue(initial.permitsCloud())
        assertFalse(MobileVoicePolicy(prefs, version, onlyDevice = true).permitsCloud())
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { initial.awaitChange() }
        prefs.value = prefs.value.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY)
        assertFalse(initial.permitsCloud())
        version.value++
        val localTurn = MobileVoicePolicy(prefs, version)
        assertTrue(localTurn.current())
        assertFalse(localTurn.permitsCloud())
        prefs.value = prefs.value.copy(engineMode = SolVoiceEngineMode.AUTO)
        version.value++
        watcher.join()
        assertFalse(localTurn.permitsCloud())
        assertFalse(initial.current())
        assertFalse(initial.permitsCloud())
        assertTrue(MobileVoicePolicy(prefs, version).permitsCloud())
    }

    @Test fun speechAtTheIdleBoundaryGetsTimeToFinishButNeverExtendsTheHardLimit() {
        val timer = MobileVoiceTimeout(0L)
        assertFalse(timer.expired(59_999L))
        assertTrue(timer.expired(60_000L))
        timer.activity(58_000L) // Voice onset
        assertFalse(timer.expired(60_000L))
        timer.activity(78_000L) // End of the longest clip
        assertFalse(timer.expired(110_000L))
        timer.activity(110_000L) // Empty ASR, invite another utterance
        assertFalse(timer.expired(169_999L))
        assertTrue(timer.expired(170_000L))
        timer.activity(599_000L)
        assertTrue(timer.expired(600_000L))
    }

    @Test fun chatPausesBeforeRecognitionAndOnlyAnEmptyResultCanResumeCapture() = runTest {
        val clips = MobileVoiceClips(singleTurn = true, capacity = 1)
        val events = mutableListOf<String>()
        val capture = launch(start = CoroutineStart.UNDISPATCHED) {
            for (i in 1..3) clips.submit(byteArrayOf(i.toByte()),
                pause = { events += "pause" }, resume = { events += "resume" })
        }
        assertArrayEquals(byteArrayOf(1), clips.audio.receive())
        assertEquals(listOf("pause"), events)
        assertTrue(clips.audio.tryReceive().isFailure)
        clips.missed()
        assertArrayEquals(byteArrayOf(2), clips.audio.receive())
        capture.cancelAndJoin() // A successful submission or explicit Stop closes the session.
        assertEquals(listOf("pause", "resume", "pause"), events)
        assertTrue(clips.audio.tryReceive().isFailure)
    }

    @Test fun continuousCapturePausesAtCapacityAndDeliversEachClipOnceInOrder() = runTest {
        val clips = MobileVoiceClips(singleTurn = false, capacity = 1)
        val events = mutableListOf<String>()
        val capture = launch(start = CoroutineStart.UNDISPATCHED) {
            for (i in 1..2) clips.submit(byteArrayOf(i.toByte()),
                pause = { events += "pause" }, resume = { events += "resume" })
        }
        assertEquals(listOf("pause"), events)
        assertArrayEquals(byteArrayOf(1), clips.audio.receive())
        capture.join()
        assertEquals(listOf("pause", "resume"), events)
        assertArrayEquals(byteArrayOf(2), clips.audio.receive())
        assertTrue(clips.audio.tryReceive().isFailure)
    }

    @Test fun voiceCancelsWindowRecoveryAndPendingRetriesWithoutBlockingTheNextTap() {
        val request = PendingImeRequest<Any>()
        val web = Any()
        val old = requireNotNull(request.begin(web, 1_000L, true))
        assertNull(request.begin(web, 1_010L, true))
        assertSame(web, request.recover(1_020L))
        request.cancel(web)
        assertNull(request.recover(1_030L))
        assertFalse(old())
        val fresh = requireNotNull(request.begin(web, 1_040L, true))
        request.cancel(Any())
        assertFalse(old())
        assertTrue(fresh())
        assertSame(web, request.recover(3_540L))
        assertNull(request.recover(3_541L))
    }
}
