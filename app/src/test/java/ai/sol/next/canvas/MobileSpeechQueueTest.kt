// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MobileSpeechQueueTest {
    @Test fun localRelayGetsOnlyOnePartPerRequestAndNeverReceivesTheThirdAfterFailure() = runBlocking {
        MockWebServer().use { server ->
            val route = checkNotNull(DockVoiceRoute.from(ProviderProfile(
                id = "voice", name = "test", kind = "custom", voiceModel = "tts-1",
                baseUrl = server.url("/v1").toString(), apiKey = "",
            )))
            server.enqueue(MockResponse().setBody("clip"))
            server.enqueue(MockResponse().setResponseCode(503))
            val played = mutableListOf<String>()
            val failure = runCatching {
                MobileSpeechQueue.read(listOf("a", "b", "private"), { true }, route::synthesize) { audio, nearEnd ->
                    played += audio.decodeToString()
                    nearEnd?.invoke()
                    nearEnd?.invoke()
                    true
                }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(listOf("clip"), played)
            assertEquals(2, server.requestCount)
            for (part in listOf("a", "b")) {
                val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("/v1/audio/speech", request.path)
                assertEquals(part, JSONObject(request.body.readUtf8()).getString("input"))
            }
        }
    }

    @Test fun onlyOneNextPartIsPreparedAndAnOldPlayerCannotTriggerMoreWork() = runTest {
        val parts = listOf("第一句", "🙂", "第一句")
        val requests = mutableListOf<Pair<String, Long>>()
        val playback = mutableListOf<Pair<String, Long>>()
        var previous: (() -> Unit)? = null
        val ok = MobileSpeechQueue.read(parts, { true }, { part ->
            requests += part to testScheduler.currentTime
            delay(400)
            part.encodeToByteArray()
        }) { audio, nearEnd ->
            val start = testScheduler.currentTime
            playback += audio.decodeToString() to start
            previous?.invoke()
            assertEquals(playback.size, requests.size)
            if (nearEnd != null) {
                assertTrue(MobileSpeechQueue.awaitTail(5000) { (testScheduler.currentTime - start).toInt() })
                nearEnd()
                nearEnd()
                previous = nearEnd
            }
            delay(start + 5000 - testScheduler.currentTime)
            true
        }
        previous?.invoke()
        assertTrue(ok)
        assertEquals(parts.zip(listOf(0L, 4650L, 9650L)), requests)
        assertEquals(parts.zip(listOf(400L, 5400L, 10400L)), playback)
    }

    @Test fun noSpeculationOnUnknownStalledPausedOrFinishedAudio() = runTest {
        for (duration in listOf(-1, 0, 1)) {
            assertFalse(MobileSpeechQueue.awaitTail(duration) { error("no duration") })
        }
        for (position in listOf(null, -1, 0, 4000, 5000, 5001)) {
            assertFalse(MobileSpeechQueue.awaitTail(5000) { position })
        }
        assertEquals(800L, MobileSpeechQueue.tailDelayMs(1000, 0))
        val start = testScheduler.currentTime
        assertTrue(MobileSpeechQueue.awaitTail(5000) { (testScheduler.currentTime - start - 85).toInt() })
        assertEquals(4359L, testScheduler.currentTime - start)
    }

    @Test fun policyChangeStopsUploadsAndDiscardsAudioAlreadyInFlight() = runTest {
        for (whenRevoked in 0..3) {
            var allowed = whenRevoked > 0
            val requests = mutableListOf<String>()
            val played = mutableListOf<String>()
            val ok = MobileSpeechQueue.read(listOf("a", "b", "c"), { allowed }, { part ->
                requests += part
                if (part == "b" && whenRevoked == 2) allowed = false
                part.encodeToByteArray()
            }) { audio, nearEnd ->
                played += audio.decodeToString()
                if (whenRevoked == 1) allowed = false
                nearEnd?.invoke()
                delay(10)
                if (whenRevoked == 3) allowed = false
                true
            }
            assertFalse(ok)
            assertEquals(listOf("a", "b").take(whenRevoked), requests)
            assertEquals(listOf("a").take(whenRevoked), played)
        }
    }

    @Test fun interruptionAndPlaybackFailureBothCancelPendingSynthesis() = runTest {
        for (interrupt in listOf(true, false)) {
            val started = CompletableDeferred<Unit>()
            var cancelled = false
            val requests = mutableListOf<String>()
            val job = launch {
                val ok = MobileSpeechQueue.read(listOf("a", "b", "c"), { true }, { part ->
                    requests += part
                    if (part == "a") byteArrayOf(1) else {
                        started.complete(Unit)
                        try { awaitCancellation() } finally { cancelled = true }
                    }
                }) { _, nearEnd ->
                    checkNotNull(nearEnd)()
                    started.await()
                    if (interrupt) awaitCancellation() else false
                }
                assertFalse(ok)
            }
            started.await()
            if (interrupt) job.cancelAndJoin() else job.join()
            assertTrue(cancelled)
            assertEquals(listOf("a", "b"), requests)
        }
    }

    @Test fun failedNextReadNeverReplaysOrTruncatesAnAudiblePart() = runTest {
        val events = mutableListOf<String>()
        val failure = runCatching {
            MobileSpeechQueue.read(listOf("a", "b", "c"), { true }, { part ->
                events += "get $part"
                if (part == "b") throw IOException()
                part.encodeToByteArray()
            }) { audio, nearEnd ->
                events += "play " + audio.decodeToString()
                nearEnd?.invoke()
                delay(100)
                events += "done"
                true
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf("get a", "play a", "get b", "done"), events)
    }
}
