// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.SolNextApp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okio.Buffer

/** Build only a fixed-origin operation. No caller-supplied URLs, credentials or request headers. */
internal object ManagedMediaRequest {
    fun request(model: ManagedMediaModel, body: RequestBody?, videoId: String?, videoContent: Boolean = false): Request {
        if (!model.available || !SolModelServiceProtocol.validIdentity(model.id, model.displayName) ||
            (videoId == null) != (body != null)) throw ModelServiceDenied()
        val builder = Request.Builder().url(SolModelServiceProtocol.mediaUrl(model.capability, videoId, videoContent))
            .tag(ManagedMediaModel::class.java, model).header("Cache-Control", "no-store")
        if (videoContent) builder.header("Accept", "video/mp4")
        if (body != null) builder.post(checkedBody(model, body))
        return builder.build()
    }

    private fun checkedBody(model: ManagedMediaModel, body: RequestBody): RequestBody {
        if (model.capability == "transcription") {
            if (body !is MultipartBody || body.type != MultipartBody.FORM) throw ModelServiceDenied()
            val part = body.parts.singleOrNull {
                it.headers?.get("Content-Disposition") == "form-data; name=\"model\""
            }?.body ?: throw ModelServiceDenied()
            if (part.contentLength() !in 1L..96L || Buffer().apply { part.writeTo(this) }.readUtf8() != model.id)
                throw ModelServiceDenied()
            return body
        }
        val mime = body.contentType()
        if (mime?.type != "application" || mime.subtype != "json" || body.contentLength() !in 1L..1_048_576L)
            throw ModelServiceDenied()
        val payload = Buffer().apply { body.writeTo(this) }.readUtf8()
        val json = try { Json.parseToJsonElement(payload).jsonObject } catch (_: Exception) { throw ModelServiceDenied() }
        if (json["model"] != JsonPrimitive(model.id)) throw ModelServiceDenied()
        return json.toString().toRequestBody(mime)
    }
}

internal suspend fun <T> SolNextApp.managedMediaRequest(
    selection: ManagedMediaSelection, body: RequestBody?, videoId: String? = null,
    videoContent: Boolean = false, consume: (ResponseBody) -> T,
): T = coroutineScope {
    val app = this@managedMediaRequest
    val owner = app.auth.account.value ?: throw ModelServiceDenied()
    if (!selection.isCurrent(app)) throw ModelServiceDenied()
    val job = coroutineContext.job
    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
        combine(app.auth.account, app.ccSwitch.state, app.realtimeVoicePrefs.state) { account, _, _ ->
            account === owner && selection.isCurrent(app)
        }.first { !it }
        job.cancel()
    }
    try {
        SolModelServiceClient(app, owner).use { it.media(selection, body, videoId, videoContent, consume) }
    } finally {
        observer.cancel()
    }
}
