// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ManagedMediaSelection
import ai.sol.next.auth.activeManagedMedia
import ai.sol.next.auth.managedMediaRequest
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolCloudAsrEngine
import ai.sol.next.voice.SolVoiceEngineMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.OutputStream

/** A paid generation is submitted exactly once. Only an existing video job may be polled. */
internal object ManagedMediaWire {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val taskId = Regex("[A-Za-z0-9_-]{1,160}")

    private fun json(model: String, fields: JsonObjectBuilder.() -> Unit): RequestBody =
        buildJsonObject {
            put("model", model)
            fields()
        }.toString().toRequestBody(jsonType)

    fun image(model: String, prompt: String, size: String) = json(model) {
        require(prompt.isNotBlank())
        put("prompt", prompt)
        put("size", size)
        put("n", 1)
    }

    fun video(model: String, prompt: String, duration: Int, aspect: String) = json(model) {
        require(prompt.isNotBlank())
        put("prompt", prompt)
        put("duration", duration.coerceIn(3, 15))
        if (aspect.isNotBlank()) put("aspect_ratio", aspect)
    }

    fun transcription(model: String, wav: ByteArray, language: String): MultipartBody {
        require(wav.size > 44 && wav.decodeToString(0, 4) == "RIFF" && wav.decodeToString(8, 12) == "WAVE")
        val lang = SolCloudAsrEngine.normalizeLanguageCode(language)
        return MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .apply { if (lang.isNotBlank() && lang != "auto") addFormDataPart("language", lang) }
            .addFormDataPart("file", "voice.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
    }

    fun speech(model: String, text: String) = json(model) {
        require(text.isNotBlank())
        put("input", text)
        put("response_format", "mp3")
    }

    private fun ResponseBody.bounded(limit: Long): ByteArray {
        require(contentLength() <= limit)
        val source = source()
        require(!source.request(limit + 1L))
        return source.readByteArray()
    }

    fun response(body: ResponseBody, model: String, image: Boolean = false): JsonObject {
        val bytes = body.bounded(if (image) 44L * 1024 * 1024 else 128L * 1024)
        val result = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
        require(result["error"] == null || result["error"] == JsonNull)
        require("model" !in result || result["model"] == JsonPrimitive(model))
        return result
    }

    fun transcript(body: ResponseBody, model: String): String {
        val value = response(body, model).getValue("text").jsonPrimitive
        require(value.isString && value.content.length <= 12_000)
        return SolCloudAsrClient.cleanTranscript(value.content)
    }

    fun audio(body: ResponseBody): ByteArray {
        val type = body.contentType()?.let { it.type + "/" + it.subtype }
        require(type in setOf("audio/mpeg", "audio/mp3", "application/octet-stream"))
        val data = body.bounded(8L * 1024 * 1024)
        require(data.size > 4 && (data.decodeToString(0, 3) == "ID3" ||
            data[0] == 0xff.toByte() && (data[1].toInt() and 0xe0) == 0xe0))
        return data
    }

    fun publicUrl(raw: String): String {
        val url = raw.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
        return raw
    }

    sealed interface VideoAsset {
        data class Content(val id: String) : VideoAsset
        data class Public(val url: String) : VideoAsset
    }

    fun copyVideo(body: ResponseBody, output: OutputStream, limit: Long, current: () -> Boolean) {
        val mime = body.contentType()
        require(mime?.type == "video" && mime.subtype == "mp4")
        require(body.contentLength() <= limit)
        val source = body.source()
        require(source.request(12L) && source.peek().apply { skip(4L) }.readUtf8(4L) == "ftyp")
        val buffer = ByteArray(32 * 1024)
        var size = 0L
        var nextCheck = 0L
        while (true) {
            if (size >= nextCheck) {
                check(current())
                nextCheck = size + 1024L * 1024L
            }
            val read = source.read(buffer)
            if (read == -1) break
            size += read
            require(size <= limit)
            output.write(buffer, 0, read)
        }
        require(body.contentLength() < 0 || body.contentLength() == size)
        check(current())
    }

    suspend fun videoAsset(
        initial: JsonObject,
        current: () -> Boolean,
        poll: suspend (String) -> JsonObject,
    ): VideoAsset {
        var result = initial
        var id: String? = null
        repeat(121) { index ->
            currentCoroutineContext().ensureActive()
            check(current())
            val receivedId = SolMediaGenEngine.extractTaskIdFromJson(result)
            require(receivedId == null || taskId.matches(receivedId) && (id == null || receivedId == id))
            val status = (result["status"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            val url = SolMediaGenEngine.extractVideoUrlFromJson(result)
            when (status) {
                "completed", "succeeded", "done", "success" -> {
                    if (result["content"] == JsonPrimitive(true)) return VideoAsset.Content(checkNotNull(id ?: receivedId))
                    return VideoAsset.Public(publicUrl(checkNotNull(url)))
                }
                null -> if (url != null) return VideoAsset.Public(publicUrl(url))
                "pending", "queued", "in_progress", "processing", "running", "submitted" -> Unit
                else -> error("Video generation failed")
            }
            check(index < 120)
            val pinned = checkNotNull(id ?: receivedId)
            id = pinned
            delay(3_000)
            check(current())
            result = poll(pinned)
        }
        error("Video timed out")
    }
}

internal fun SolNextApp.managedVoice(capability: String): ManagedMediaSelection? {
    val config = realtimeVoicePrefs.state.value
    if (config.engineMode != SolVoiceEngineMode.AUTO || ccSwitch.state.value.managedMedia == null) return null
    if (capability == "transcription" && config.hasCloudAsrConfigured ||
        capability == "speech" && config.hasCloudTtsConfigured) return null
    return activeManagedMedia(capability)
}

internal suspend fun ManagedMediaSelection.transcribeAudio(app: SolNextApp, wav: ByteArray): String {
    val config = app.realtimeVoicePrefs.state.value
    check(config.engineMode == SolVoiceEngineMode.AUTO && !config.hasCloudAsrConfigured && model.capability == "transcription")
    val request = ManagedMediaWire.transcription(model.id, wav, config.asrLanguage)
    return app.managedMediaRequest(this, request) { ManagedMediaWire.transcript(it, model.id) }
}

internal suspend fun ManagedMediaSelection.synthesizeAudio(app: SolNextApp, text: String): ByteArray {
    val config = app.realtimeVoicePrefs.state.value
    check(config.engineMode == SolVoiceEngineMode.AUTO && !config.hasCloudTtsConfigured && model.capability == "speech")
    return app.managedMediaRequest(this, ManagedMediaWire.speech(model.id, text)) { ManagedMediaWire.audio(it) }
}
