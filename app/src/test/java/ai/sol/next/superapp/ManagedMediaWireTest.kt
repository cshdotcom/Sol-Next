// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.voice.encodePcm16ToWav
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ManagedMediaWireTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun RequestBody.text() = Buffer().also { writeTo(it) }.readUtf8()

    @Test fun submissionsUseOnlyTheSelectedModelAndFieldsForThatOperation() {
        val image = ManagedMediaWire.image("go-img", "a forest", "1024x1024")
        val video = ManagedMediaWire.video("go-movie", "a river", 5, "9:16")
        val speech = ManagedMediaWire.speech("go-tts", "你好")
        for (body in listOf(image, video, speech)) assertEquals("application/json", body.contentType().toString().substringBefore(';'))
        assertEquals(json("""{"model":"go-img","prompt":"a forest","size":"1024x1024","n":1}"""), json(image.text()))
        assertEquals(json("""{"model":"go-movie","prompt":"a river","duration":5,"aspect_ratio":"9:16"}"""), json(video.text()))
        assertEquals(json("""{"model":"go-tts","input":"你好","response_format":"mp3"}"""), json(speech.text()))
        assertThrows(IllegalArgumentException::class.java) { ManagedMediaWire.speech("go-tts", " ") }
    }

    @Test fun transcriptionUsesOneModelOneWavAndNormalizesLanguageHints() {
        val wav = encodePcm16ToWav(ByteArray(80))
        val parts = ManagedMediaWire.transcription("go-stt", wav, "zh-CN").parts
        assertEquals(3, parts.size)
        assertEquals("go-stt", parts.single { it.headers?.get("Content-Disposition") == "form-data; name=\"model\"" }.body.text())
        assertEquals("zh", parts.single { it.headers?.get("Content-Disposition") == "form-data; name=\"language\"" }.body.text())
        val file = parts.single { it.headers?.get("Content-Disposition") == "form-data; name=\"file\"; filename=\"voice.wav\"" }
        assertEquals("audio/wav", file.body.contentType().toString())
        assertArrayEquals(wav, Buffer().also { file.body.writeTo(it) }.readByteArray())
        assertEquals(2, ManagedMediaWire.transcription("go-stt", wav, "auto").parts.size)
        assertThrows(IllegalArgumentException::class.java) { ManagedMediaWire.transcription("go-stt", ByteArray(80), "auto") }
    }

    @Test fun speechAndRecognitionRejectUnexpectedPayloads() {
        val mp3 = byteArrayOf(-1, -5, 1, 2, 3, 4)
        assertArrayEquals(mp3, ManagedMediaWire.audio(mp3.toResponseBody("audio/mpeg".toMediaType())))
        assertThrows(IllegalArgumentException::class.java) {
            ManagedMediaWire.audio("""{"error":"denied"}""".toResponseBody("audio/mpeg".toMediaType()))
        }
        assertEquals("你好", ManagedMediaWire.transcript("""{"model":"go-stt","text":" 你好 "}""".toResponseBody(), "go-stt"))
        for (body in listOf("""{"model":"go-other","text":"wrong"}""", """{"error":"denied","text":"wrong"}""",
                """{"text":false}""", "a".repeat(128 * 1024 + 1))) {
            assertThrows(IllegalArgumentException::class.java) { ManagedMediaWire.transcript(body.toResponseBody(), "go-stt") }
        }
    }

    @Test fun pollsOnlyThePinnedVideoAndPrefersAuthenticatedContent() = runTest {
        val polls = mutableListOf<String>()
        val asset = ManagedMediaWire.videoAsset(json("""{"id":"job_23-a","status":"queued"}"""), { true }) { id ->
            polls.add(id)
            if (polls.size == 1) json("""{"status":"processing"}""")
            else json("""{"id":"job_23-a","status":"completed","content":true,"url":"https://cdn.example/test"}""")
        }
        assertEquals(listOf("job_23-a", "job_23-a"), polls)
        assertEquals(ManagedMediaWire.VideoAsset.Content("job_23-a"), asset)
        assertEquals(ManagedMediaWire.VideoAsset.Public("https://cdn.example/test"),
            ManagedMediaWire.videoAsset(json("""{"url":"https://cdn.example/test"}"""), { true }) { error("unexpected GET") })
    }

    @Test fun invalidVideoJobsAndWithdrawnConsentCannotTriggerAnotherRequest() = runTest {
        var polls = 0
        val initial = json("""{"status":"queued","id":"pinned"}""")
        for (body in listOf("""{"status":"failed","id":"wrong"}""", """{"status":"queued","id":"../other"}""",
                """{"status":"completed","content":true}""", """{"url":"http://cdn.example/test"}""",
                """{"url":"https://user@cdn.example/test"}""", """{"url":"/v1/videos/job/content"}""")) {
            assertTrue(runCatching { ManagedMediaWire.videoAsset(json(body), { true }) { polls++; initial } }.isFailure)
        }
        var granted = true
        assertTrue(runCatching {
            ManagedMediaWire.videoAsset(initial, { granted.also { granted = false } }) { polls++; initial }
        }.isFailure)
        assertEquals(0, polls)
        assertTrue(runCatching {
            ManagedMediaWire.videoAsset(initial, { true }) {
                polls++
                json("""{"status":"completed","content":true,"id":"different"}""")
            }
        }.isFailure)
        assertEquals(1, polls)
    }

    @Test fun authenticatedContentMustBeBoundedMp4AndStillAuthorized() {
        val mp4 = byteArrayOf(0, 0, 0, 16) + "ftypisom0000".encodeToByteArray()
        val mime = "video/mp4".toMediaType()
        val saved = ByteArrayOutputStream()
        ManagedMediaWire.copyVideo(mp4.toResponseBody(mime), saved, 16L) { true }
        assertArrayEquals(mp4, saved.toByteArray())
        assertThrows(IllegalArgumentException::class.java) {
            ManagedMediaWire.copyVideo(mp4.toResponseBody(mime), saved, 15L) { true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManagedMediaWire.copyVideo("""{"error":"denied"}""".toResponseBody(mime), saved, 100L) { true }
        }
        assertThrows(IllegalStateException::class.java) {
            ManagedMediaWire.copyVideo(mp4.toResponseBody(mime), saved, 16L) { false }
        }
        assertEquals(16, saved.size())
    }
}
