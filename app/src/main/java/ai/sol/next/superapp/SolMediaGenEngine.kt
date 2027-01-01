/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ManagedMediaSelection
import ai.sol.next.auth.activeManagedMedia
import ai.sol.next.auth.managedMediaRequest
import ai.sol.next.core.net.SolSharedHttp
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Multi-Protocol Native Image & Video Generation Engine for Sol Next Android.
 *
 * Supports EVERY mainstream Image & Video generation backend out-of-the-box:
 * - **Image Gen**:
 *   1. OpenAI-Compatible `/images/generations` (GPT-Image-1, DALL-E 3, Flux, SiliconFlow Kolors,
 *      Volcengine Ark Seedream, New API, Sub2API, One-API, OpenRouter)
 *   2. Google Gemini Native (`gemini-2.5-flash-image` / `gemini-3-pro-image-preview` `:generateContent`
 *      with `responseModalities: ["IMAGE","TEXT"]`, plus `imagen-*` `:predict`)
 *   3. Alibaba DashScope Native Wanx (`wanx*` / `wan2*` async `image-synthesis` + `/tasks/{id}` polling)
 *   4. Chat-Completion Image Fallback (for relays exposing image models over `/chat/completions`)
 * - **Video Gen**:
 *   1. OpenAI Sora 2 & Relays (`/videos/generations`, `/videos`, `/video/generations`, async polling,
 *      AND OpenAI Sora 2 binary download `GET /videos/{id}/content`!)
 *   2. Google Gemini Veo (`veo-*` `:predictLongRunning` + operation polling + `x-goog-api-key` download)
 *   3. Alibaba DashScope Wan Video (`wan2*`/`wanx*` async `video-synthesis` + `/tasks/{id}` polling)
 *   4. Zhipu BigModel CogVideoX (`cogvideox*` `/async/videos/generations` + `/async-result/{id}`)
 *   5. Volcengine Ark Seedance (`doubao-seedance*` `/contents/generations/tasks`)
 *
 * Every generated image & video is automatically persisted to **Sol File Assistant**
 * ([SolFileAssistantManager]) AND mirrored to Android Gallery (`Pictures/SolNext`, `Movies/SolNext`)
 * with fresh timestamps so Xiaohongshu & Douyin gallery pickers show it at #1 immediately.
 */
class SolMediaGenEngine(
    private val ccSwitch: SolCcSwitchStore,
    private val fileAssistant: SolFileAssistantManager,
    private val app: SolNextApp? = null,
) {
    @Serializable
    data class MediaGenResult(
        val ok: Boolean,
        val kind: String, // image | video
        val file: SolFileAssistantManager.SolFileEntry? = null,
        val message: String = "",
        val modelUsed: String = "",
        val providerUsed: String = "",
    )

    private sealed interface DownloadedMedia {
        val ext: String
        val mime: String

        data class InMemory(
            val bytes: ByteArray,
            override val ext: String,
            override val mime: String,
        ) : DownloadedMedia

        data class TempFile(
            val file: File,
            override val ext: String,
            override val mime: String,
        ) : DownloadedMedia
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .build()
    }

    /** SSRF-hardened, no-auto-redirect client strictly for downloading generated media assets. */
    private val publicMediaDownloadHttp by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (isBlockedHostLiteral(hostname)) {
                        throw UnknownHostException("SSRF 安全策略已拦截媒体下载内网主机：$hostname")
                    }
                    val addrs = Dns.SYSTEM.lookup(hostname)
                    if (addrs.isEmpty() || addrs.any { isBlockedInetAddress(it) }) {
                        throw UnknownHostException("SSRF 安全策略已拦截解析到内网/环回段的媒体下载地址：$hostname")
                    }
                    return addrs
                }
            })
            .build()
    }

    private val localMediaDownloadHttp by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private suspend fun managedGeneration(
        selection: ManagedMediaSelection, prompt: String, body: okhttp3.RequestBody,
        onProgress: suspend (String) -> Unit,
    ): MediaGenResult {
        val owner = checkNotNull(app)
        val model = selection.model
        val image = model.capability == "image"
        val provider = "codex go"
        var temp: File? = null
        return try {
            onProgress("正在使用 ${model.displayName} 生成${if (image) "图片" else "视频"}…")
            val result = owner.managedMediaRequest(selection, body) {
                ManagedMediaWire.response(it, model.id, image)
            }
            val job = currentCoroutineContext()
            fun current(): Boolean {
                job.ensureActive()
                return selection.isCurrent(owner)
            }
            check(current())
            val media = if (image) {
                val first = (result["data"].asArr()?.singleOrNull()).asObj() ?: result
                val base64 = first["b64_json"].asStr()
                if (!base64.isNullOrBlank()) {
                    val decoded = checkNotNull(decodeBase64Image(base64))
                    val bytes = decoded.bytes
                    require(bytes.size in 12..MAX_IMAGE_DOWNLOAD_BYTES.toInt())
                    when {
                        bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() -> decoded.copy(ext = "jpg", mime = "image/jpeg")
                        bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" ->
                            decoded.copy(ext = "webp", mime = "image/webp")
                        bytes[0] == 0x89.toByte() && bytes.decodeToString(1, 4) == "PNG" -> decoded.copy(ext = "png", mime = "image/png")
                        else -> error("Invalid image format")
                    }
                } else {
                    val url = ManagedMediaWire.publicUrl(checkNotNull(first["url"].asStr()))
                    downloadMediaToTempFile(url, "image", "png", "image/png", managedCurrent = ::current)
                }
            } else {
                val asset = ManagedMediaWire.videoAsset(result, ::current) { id ->
                    owner.managedMediaRequest(selection, null, id) { ManagedMediaWire.response(it, model.id) }
                }
                when (asset) {
                    is ManagedMediaWire.VideoAsset.Public ->
                        downloadMediaToTempFile(asset.url, "video", "mp4", "video/mp4", managedCurrent = ::current)
                    is ManagedMediaWire.VideoAsset.Content -> {
                        val file = File.createTempFile(".tmp_sol_video_", ".part", fileAssistant.folderDir("videos"))
                        temp = file
                        owner.managedMediaRequest(selection, null, asset.id, videoContent = true) { response ->
                            file.outputStream().use { output ->
                                ManagedMediaWire.copyVideo(response, output, MAX_VIDEO_DOWNLOAD_BYTES, ::current)
                            }
                        }
                        DownloadedMedia.TempFile(file, "mp4", "video/mp4")
                    }
                }
            }
            temp = (media as? DownloadedMedia.TempFile)?.file
            check(current())
            if (image) saveImageMediaResult(media, prompt, model.displayName, provider)
            else saveVideoMediaResult(media as DownloadedMedia.TempFile, prompt, model.displayName, provider)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            MediaGenResult(false, model.capability, message = "未收到可用的生成结果，请核对模型服务和用量。本次没有自动重发。",
                modelUsed = model.displayName, providerUsed = provider)
        } finally {
            temp?.delete()
        }
    }

    suspend fun generateImage(
        prompt: String,
        size: String = "1024x1024",
        aspectRatioHint: String = "",
        onProgress: suspend (String) -> Unit = {},
    ): MediaGenResult = withContext(Dispatchers.IO) {
        app?.activeManagedMedia("image")?.let { selected ->
            if (prompt.isBlank()) return@withContext MediaGenResult(false, "image", message = "请输入图片描述。")
            return@withContext managedGeneration(selected, prompt, ManagedMediaWire.image(
                selected.model.id, prompt, resolveImageSize(size, aspectRatioHint)), onProgress)
        }
        val profile = ccSwitch.activeImageProfile()
        if (profile == null || (profile.apiKey.isBlank() && !SolCcSwitchStore.isLocalEndpoint(profile.baseUrl))) {
            return@withContext MediaGenResult(
                ok = false,
                kind = "image",
                message = "请先在「设置 → 生图与生视频模型配置」（或 CC-Switch 多模态槽位）中配置生图线路与 API Key。",
            )
        }
        val model = profile.imageModel.ifBlank { "gpt-image-1" }
        val base = profile.baseUrl.trimEnd('/')
        val resolvedSize = resolveImageSize(size, aspectRatioHint)
        onProgress("正在调用 ${profile.name}（$model）生成高清图片…")

        // Track primary native route error so fallback /images/generations 404 doesn't mask the real Gemini/Wanx failure!
        var nativeRouteError: String? = null

        // Route 1: Google Gemini Native Image (`gemini-*image*` / `imagen-*` on generativelanguage.googleapis.com)
        if (isGeminiEndpoint(base, profile.kind, profile.protocol) &&
            (model.contains("gemini", ignoreCase = true) || model.contains("imagen", ignoreCase = true))
        ) {
            val geminiRes = runCatching { generateImageGeminiNative(profile, model, prompt, aspectRatioHint) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    null to (e.message ?: "Gemini 生图异常")
                }
            if (geminiRes.first != null) {
                return@withContext saveImageMediaResult(geminiRes.first!!, prompt, model, profile.name)
            }
            if (geminiRes.second.isNotBlank()) {
                nativeRouteError = "Gemini Native: ${geminiRes.second}"
            }
        }

        // Route 2: Alibaba DashScope Native Wanx (`wanx*`/`wan2*` on dashscope.aliyuncs.com)
        if (isDashScopeEndpoint(base, profile.kind) &&
            (model.startsWith("wanx", ignoreCase = true) || model.startsWith("wan2", ignoreCase = true))
        ) {
            val wanRes = runCatching { generateImageDashScope(profile, model, prompt, resolvedSize, onProgress) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    null to (e.message ?: "通义万相生图异常")
                }
            if (wanRes.first != null) {
                return@withContext saveImageMediaResult(wanRes.first!!, prompt, model, profile.name)
            }
            if (wanRes.second.isNotBlank()) {
                nativeRouteError = "DashScope Wanx: ${wanRes.second}"
            }
        }

        // Route 3: OpenAI-Compatible `/images/generations` (supports size retry + multi-schema parsing)
        val endpoint = "$base/images/generations"
        val firstPayload = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("n", 1)
            put("size", resolvedSize)
        }.toString()

        val openAiAttempt = runCatching {
            val resp1 = executePostJson(endpoint, profile.apiKey, firstPayload)
            // Some relays / models (e.g. Flux / Seedream / New API) reject non-square sizes; retry with 1024x1024 or minimal payload!
            if (resp1.first in listOf(400, 422) && resolvedSize != "1024x1024") {
                val fallbackPayload = buildJsonObject {
                    put("model", model)
                    put("prompt", prompt)
                    put("n", 1)
                    put("size", "1024x1024")
                }.toString()
                executePostJson(endpoint, profile.apiKey, fallbackPayload)
            } else {
                resp1
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            -1 to (e.message ?: "网络异常")
        }

        val httpCode = openAiAttempt.first
        val rawBody = openAiAttempt.second
        if (httpCode in 200..299) {
            val extracted = extractImageMediaOrUrl(rawBody, profile.apiKey, allowedAuthOrigin = base)
            if (extracted != null) {
                return@withContext saveImageMediaResult(extracted, prompt, model, profile.name)
            }
        }

        // Route 4: Chat-Completion Image Fallback (for OpenRouter / Gemini / GPT-Image relays over /chat/completions)
        if (httpCode == 404 || httpCode == 405 || httpCode == 501 ||
            model.contains("gemini", ignoreCase = true) || model.contains("flash-image", ignoreCase = true)
        ) {
            onProgress("正在通过多模态对话接口尝试生图（$model）…")
            val chatImg = runCatching { generateImageViaChatCompletions(profile, model, prompt) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            if (chatImg != null) {
                return@withContext saveImageMediaResult(chatImg, prompt, model, profile.name)
            }
        }

        val openAiErr = if (httpCode > 0) parseErrorMessage(rawBody).ifBlank { "HTTP $httpCode" } else rawBody
        val errDetail = if (!nativeRouteError.isNullOrBlank() && (httpCode in listOf(-1, 404, 405, 501))) {
            nativeRouteError
        } else if (!nativeRouteError.isNullOrBlank()) {
            "$nativeRouteError；回退接口：$openAiErr"
        } else {
            openAiErr
        }
        MediaGenResult(
            ok = false,
            kind = "image",
            message = "生图失败（${profile.name} / $model）：$errDetail",
            modelUsed = model,
            providerUsed = profile.name,
        )
    }

    suspend fun generateVideo(
        prompt: String,
        durationSec: Int = 5,
        aspectRatioHint: String = "9:16",
        onProgress: suspend (String) -> Unit = {},
    ): MediaGenResult = withContext(Dispatchers.IO) {
        app?.activeManagedMedia("video")?.let { selected ->
            if (prompt.isBlank()) return@withContext MediaGenResult(false, "video", message = "请输入视频描述。")
            return@withContext managedGeneration(selected, prompt, ManagedMediaWire.video(
                selected.model.id, prompt, durationSec, aspectRatioHint), onProgress)
        }
        val profile = ccSwitch.activeVideoProfile()
        if (profile == null || (profile.apiKey.isBlank() && !SolCcSwitchStore.isLocalEndpoint(profile.baseUrl))) {
            return@withContext MediaGenResult(
                ok = false,
                kind = "video",
                message = "请先在「设置 → 生图与生视频模型配置」（或 CC-Switch 多模态槽位）中配置生视频线路与 API Key。",
            )
        }
        val model = profile.videoModel.ifBlank { "sora-2" }
        val base = profile.baseUrl.trimEnd('/')
        val dur = durationSec.coerceIn(3, 15)

        // Route 1: Google Gemini Veo (`veo-*` on generativelanguage.googleapis.com)
        if (isGeminiEndpoint(base, profile.kind, profile.protocol) && model.contains("veo", ignoreCase = true)) {
            val veoRes = generateVideoGeminiVeo(profile, model, prompt, aspectRatioHint, onProgress)
            if (veoRes != null) return@withContext veoRes
        }

        // Route 2: Alibaba DashScope Wan Video (`wan2*`/`wanx*` on dashscope)
        if (isDashScopeEndpoint(base, profile.kind) &&
            (model.startsWith("wanx", ignoreCase = true) || model.startsWith("wan2", ignoreCase = true))
        ) {
            val dashRes = generateVideoDashScope(profile, model, prompt, aspectRatioHint, onProgress)
            if (dashRes != null) return@withContext dashRes
        }

        // Route 3: Zhipu BigModel CogVideoX (`cogvideox*` or bigmodel.cn)
        if (base.contains("bigmodel.cn", ignoreCase = true) || model.contains("cogvideo", ignoreCase = true)) {
            val zhipuRes = generateVideoZhipu(profile, model, prompt, onProgress)
            if (zhipuRes != null) return@withContext zhipuRes
        }

        // Route 4: Volcengine Ark Seedance (`doubao-seedance*` or ark.*.volces.com)
        if (base.contains("volces.com", ignoreCase = true) || model.contains("seedance", ignoreCase = true)) {
            val arkRes = generateVideoVolcengineArk(profile, model, prompt, aspectRatioHint, dur, onProgress)
            if (arkRes != null) return@withContext arkRes
        }

        // Route 5: OpenAI Sora 2 + New API / Sub2API / SiliconFlow / Kling / Runway / Luma Relays
        val candidateEndpoints = listOf(
            "$base/videos/generations",
            "$base/videos",
            "$base/video/generations",
        )
        val payload = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("duration", dur)
            put("seconds", dur.toString())
            if (aspectRatioHint.isNotBlank()) {
                put("aspect_ratio", aspectRatioHint)
            }
        }.toString()

        var lastError = ""
        for (endpoint in candidateEndpoints) {
            onProgress("正在向 ${profile.name}（$model）提交视频生成任务…")
            val attempt = runCatching {
                val (code, raw) = executePostJson(endpoint, profile.apiKey, payload)
                when {
                    code == 404 || code == 405 -> Pair("TRY_NEXT", "HTTP $code")
                    code !in 200..299 -> Pair("ERR", parseErrorMessage(raw).ifBlank { "HTTP $code" })
                    else -> Pair("OK", raw)
                }
            }.getOrElse { e -> Pair("ERR", e.message ?: "网络异常") }

            if (attempt.first == "TRY_NEXT") {
                lastError = attempt.second
                continue
            }
            if (attempt.first != "OK") {
                return@withContext MediaGenResult(
                    ok = false,
                    kind = "video",
                    message = "生视频失败（${profile.name} / $model）：${attempt.second}",
                    modelUsed = model,
                    providerUsed = profile.name,
                )
            }

            val root = runCatching { json.parseToJsonElement(attempt.second) as? JsonObject }.getOrNull()
            val directUrl = extractVideoUrlFromJson(root)
            val taskId = extractTaskIdFromJson(root)
            val finalVideoUrl = when {
                !directUrl.isNullOrBlank() -> directUrl
                !taskId.isNullOrBlank() -> {
                    pollVideoTask(endpoint, base, taskId, profile.apiKey, onProgress)
                        ?: return@withContext MediaGenResult(
                            ok = false,
                            kind = "video",
                            message = "视频生成超时或被服务端中止（任务：$taskId）。",
                            modelUsed = model,
                            providerUsed = profile.name,
                        )
                }
                else -> {
                    return@withContext MediaGenResult(
                        ok = false,
                        kind = "video",
                        message = "接口未返回视频链接或任务编号。",
                        modelUsed = model,
                        providerUsed = profile.name,
                    )
                }
            }

            onProgress("视频已渲染完成，正在高速下载并同步至系统相册…")
            val downloaded = runCatching {
                downloadMediaToTempFile(
                    url = finalVideoUrl,
                    expectedKind = "video",
                    defaultExt = "mp4",
                    defaultMime = "video/mp4",
                    authKey = profile.apiKey,
                    allowedAuthOrigin = base,
                )
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                return@withContext MediaGenResult(
                    ok = false,
                    kind = "video",
                    message = "视频下载失败：${e.message}",
                    modelUsed = model,
                    providerUsed = profile.name,
                )
            }
            return@withContext saveVideoMediaResult(downloaded, prompt, model, profile.name)
        }

        MediaGenResult(
            ok = false,
            kind = "video",
            message = "当前线路暂不支持标准生视频端点（$lastError），请在「设置 → 生图与生视频模型配置」中切换支持生视频的线路（如 Sora 2 / Veo / 万相 / 可灵或兼容多协议接口）。",
            modelUsed = model,
            providerUsed = profile.name,
        )
    }

    // ── Dedicated Native Protocol Implementations ─────────────────────────

    private fun generateImageGeminiNative(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        aspectRatioHint: String,
    ): Pair<DownloadedMedia?, String> {
        val cleanModel = model.removePrefix("models/")
        val rootBase = "https://generativelanguage.googleapis.com/v1beta"
        if (cleanModel.startsWith("imagen", ignoreCase = true)) {
            val url = "$rootBase/models/$cleanModel:predict"
            val payload = buildJsonObject {
                put("instances", buildJsonArray {
                    add(buildJsonObject { put("prompt", prompt) })
                })
                put("parameters", buildJsonObject {
                    put("sampleCount", 1)
                    if (aspectRatioHint in setOf("1:1", "3:4", "4:3", "9:16", "16:9")) {
                        put("aspectRatio", aspectRatioHint)
                    }
                })
            }.toString()
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", profile.apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody(jsonMedia))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)
                if (!resp.isSuccessful) {
                    return null to parseErrorMessage(raw).ifBlank { "HTTP ${resp.code}" }
                }
                val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                    ?: return null to "响应不是有效的 JSON 对象"
                val pred = root["predictions"].asArr()?.firstOrNull().asObj()
                    ?: return null to "响应未包含 predictions 图片字段"
                val b64 = pred["bytesBase64Encoded"].asStr()
                    ?: return null to "响应未包含 bytesBase64Encoded 字段"
                val mime = pred["mimeType"].asStr() ?: "image/png"
                val ext = if (mime.contains("jpeg")) "jpg" else "png"
                val decoded = decodeBase64Image(b64, defaultExt = ext, defaultMime = mime)
                    ?: return null to "Imagen Base64 图像解码失败"
                return decoded to ""
            }
        }
        val url = "$rootBase/models/$cleanModel:generateContent"
        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("IMAGE"))
                    add(JsonPrimitive("TEXT"))
                })
            })
        }.toString()
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", profile.apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)
            if (!resp.isSuccessful) {
                return null to parseErrorMessage(raw).ifBlank { "HTTP ${resp.code}" }
            }
            val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return null to "响应不是有效的 JSON 对象"
            val parts = root["candidates"].asArr()?.firstOrNull().asObj()
                ?.get("content").asObj()?.get("parts").asArr()
                ?: return null to "Gemini 未返回候选内容（可能被安全策略拦截）"
            for (el in parts) {
                val partObj = el.asObj() ?: continue
                val inline = partObj["inlineData"].asObj() ?: partObj["inline_data"].asObj() ?: continue
                val data = inline["data"].asStr() ?: continue
                val mime = inline["mimeType"].asStr()
                    ?: inline["mime_type"].asStr()
                    ?: "image/png"
                if (mime.startsWith("image/")) {
                    val ext = when {
                        mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                        mime.contains("webp") -> "webp"
                        else -> "png"
                    }
                    val decoded = decodeBase64Image(data, defaultExt = ext, defaultMime = mime)
                    if (decoded != null) return decoded to ""
                }
            }
            val textHint = parts.firstNotNullOfOrNull { it.asObj()?.get("text").asStr() }
            return null to (textHint?.take(120) ?: "Gemini 返回内容未包含图片数据")
        }
    }

    private suspend fun generateImageDashScope(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        size: String,
        onProgress: suspend (String) -> Unit,
    ): Pair<DownloadedMedia?, String> {
        val dashSize = size.replace('x', '*')
        val submitUrl = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
        val payload = buildJsonObject {
            put("model", model)
            put("input", buildJsonObject { put("prompt", prompt) })
            put("parameters", buildJsonObject {
                put("size", dashSize)
                put("n", 1)
            })
        }.toString()
        val req = Request.Builder()
            .url(submitUrl)
            .header("Authorization", "Bearer ${profile.apiKey}")
            .header("X-DashScope-Async", "enable")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        val taskId = http.newCall(req).execute().use { resp ->
            val raw = readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)
            if (!resp.isSuccessful) {
                return null to parseErrorMessage(raw).ifBlank { "HTTP ${resp.code}" }
            }
            val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            root?.get("output").asObj()?.get("task_id").asStr().orEmpty()
        }
        if (taskId.isBlank()) return null to "missing task_id"
        for (i in 1..25) {
            delay(2_000L)
            onProgress("通义万相正在绘制图片（第 ${i * 2} 秒）…")
            val pollReq = Request.Builder()
                .url("https://dashscope.aliyuncs.com/api/v1/tasks/$taskId")
                .header("Authorization", "Bearer ${profile.apiKey}")
                .get()
                .build()
            val obj = runCatching {
                http.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                }
            }.getOrNull() ?: continue
            val out = obj["output"].asObj() ?: continue
            val st = out["task_status"].asStr().orEmpty().uppercase()
            if (st == "SUCCEEDED") {
                val url = out["results"].asArr()?.firstOrNull().asObj()?.get("url").asStr()
                if (!url.isNullOrBlank()) {
                    return downloadMediaToTempFile(url, expectedKind = "image", defaultExt = "png", defaultMime = "image/png") to ""
                }
            }
            if (st in setOf("FAILED", "CANCELED", "UNKNOWN")) {
                val detail = out["message"].asStr()
                    ?: out["code"].asStr()
                    ?: st
                return null to detail
            }
        }
        return null to "timeout"
    }

    private fun generateImageViaChatCompletions(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
    ): DownloadedMedia? {
        val endpoint = "${profile.baseUrl.trimEnd('/')}/chat/completions"
        val payload = buildJsonObject {
            put("model", model)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }.toString()
        val (code, raw) = executePostJson(endpoint, profile.apiKey, payload)
        if (code !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val msg = root["choices"].asArr()?.firstOrNull().asObj()?.get("message").asObj() ?: return null

        // Check OpenRouter-style `message.images[].image_url.url`
        msg["images"].asArr()?.firstOrNull().asObj()?.let { imgObj ->
            val u = imgObj["image_url"].asObj()?.get("url").asStr()
                ?: imgObj["url"].asStr()
            if (!u.isNullOrBlank()) return decodeDataUriOrDownload(u, profile.apiKey, allowedAuthOrigin = profile.baseUrl)
        }
        val content = msg["content"].asStr().orEmpty()
        if (content.isNotBlank()) {
            val dataMatch = Regex("""data:image/([a-zA-Z0-9+.-]+);base64,([A-Za-z0-9+/=\s_-]+)""").find(content)
            if (dataMatch != null) {
                val sub = dataMatch.groupValues[1].lowercase()
                val ext = if (sub == "jpeg") "jpg" else sub
                decodeBase64Image(dataMatch.groupValues[2], defaultExt = ext, defaultMime = "image/$sub")?.let { return it }
            }
            val mdUrl = Regex("""!\[[^\]]*]\((https?://[^)\s]+)\)""").find(content)?.groupValues?.get(1)
                ?: Regex("""https?://[^\s)"']+\.(?:png|jpg|jpeg|webp)(?:\?[^\s)"']*)?""", RegexOption.IGNORE_CASE).find(content)?.value
            if (!mdUrl.isNullOrBlank()) {
                return downloadMediaToTempFile(mdUrl, expectedKind = "image", defaultExt = "png", defaultMime = "image/png")
            }
        }
        return null
    }

    private suspend fun generateVideoGeminiVeo(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        aspectRatioHint: String,
        onProgress: suspend (String) -> Unit,
    ): MediaGenResult? {
        val cleanModel = model.removePrefix("models/")
        val rootBase = "https://generativelanguage.googleapis.com/v1beta"
        onProgress("正在向 Google Veo（$cleanModel）提交视频生成任务…")
        val payload = buildJsonObject {
            put("instances", buildJsonArray {
                add(buildJsonObject { put("prompt", prompt) })
            })
            put("parameters", buildJsonObject {
                if (aspectRatioHint in setOf("9:16", "16:9")) put("aspectRatio", aspectRatioHint)
            })
        }.toString()
        val req = Request.Builder()
            .url("$rootBase/models/$cleanModel:predictLongRunning")
            .header("x-goog-api-key", profile.apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        val opName = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                (json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject)?.get("name").asStr()
            }
        }.getOrNull() ?: return null

        for (i in 1..48) {
            delay(4_000L)
            onProgress("Google Veo 正在云端渲染视频（第 ${i * 4} 秒）…")
            val pollReq = Request.Builder()
                .url("$rootBase/${opName.trimStart('/')}")
                .header("x-goog-api-key", profile.apiKey)
                .get()
                .build()
            val obj = runCatching {
                http.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                }
            }.getOrNull() ?: continue
            val done = obj["done"].asStr() == "true"
            if (!done) continue
            val uri = obj["response"].asObj()
                ?.get("generateVideoResponse").asObj()
                ?.get("generatedSamples").asArr()?.firstOrNull().asObj()
                ?.get("video").asObj()?.get("uri").asStr()
                ?: return MediaGenResult(false, "video", message = "Veo 任务完成但未返回视频地址。", modelUsed = model, providerUsed = profile.name)
            onProgress("Veo 视频已生成，正在下载保存到相册…")
            val downloaded = runCatching {
                downloadMediaToTempFile(
                    url = uri,
                    expectedKind = "video",
                    defaultExt = "mp4",
                    defaultMime = "video/mp4",
                    extraHeaders = mapOf("x-goog-api-key" to profile.apiKey),
                    allowedAuthOrigin = rootBase,
                )
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                return MediaGenResult(false, "video", message = "Veo 视频下载失败：${e.message}", modelUsed = model, providerUsed = profile.name)
            }
            return saveVideoMediaResult(downloaded, prompt, model, profile.name)
        }
        return MediaGenResult(false, "video", message = "Veo 视频生成超时。", modelUsed = model, providerUsed = profile.name)
    }

    private suspend fun generateVideoDashScope(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        aspectRatioHint: String,
        onProgress: suspend (String) -> Unit,
    ): MediaGenResult? {
        onProgress("正在向阿里通义万相（$model）提交视频生成任务…")
        val dashSize = if (aspectRatioHint == "16:9") "1280*720" else "720*1280"
        val payload = buildJsonObject {
            put("model", model)
            put("input", buildJsonObject { put("prompt", prompt) })
            put("parameters", buildJsonObject { put("size", dashSize) })
        }.toString()
        val req = Request.Builder()
            .url("https://dashscope.aliyuncs.com/api/v1/services/aigc/video-generation/video-synthesis")
            .header("Authorization", "Bearer ${profile.apiKey}")
            .header("X-DashScope-Async", "enable")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        val taskId = runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                (json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject)
                    ?.get("output").asObj()?.get("task_id").asStr()
            }
        }.getOrNull() ?: return null

        for (i in 1..50) {
            delay(4_000L)
            onProgress("通义万相正在渲染视频（第 ${i * 4} 秒）…")
            val pollReq = Request.Builder()
                .url("https://dashscope.aliyuncs.com/api/v1/tasks/$taskId")
                .header("Authorization", "Bearer ${profile.apiKey}")
                .get()
                .build()
            val obj = runCatching {
                http.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                }
            }.getOrNull() ?: continue
            val out = obj["output"].asObj() ?: continue
            val st = out["task_status"].asStr().orEmpty().uppercase()
            if (st == "SUCCEEDED") {
                val url = out["video_url"].asStr() ?: return null
                onProgress("视频已渲染完成，正在下载保存…")
                val dl = runCatching {
                    downloadMediaToTempFile(url, expectedKind = "video", defaultExt = "mp4", defaultMime = "video/mp4")
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    return MediaGenResult(false, "video", message = "万相视频下载失败：${e.message}", modelUsed = model, providerUsed = profile.name)
                }
                return saveVideoMediaResult(dl, prompt, model, profile.name)
            }
            if (st in setOf("FAILED", "CANCELED")) {
                return MediaGenResult(false, "video", message = "通义万相生视频失败：$st", modelUsed = model, providerUsed = profile.name)
            }
        }
        return MediaGenResult(false, "video", message = "通义万相生视频超时。", modelUsed = model, providerUsed = profile.name)
    }

    private suspend fun generateVideoZhipu(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        onProgress: suspend (String) -> Unit,
    ): MediaGenResult? {
        val base = profile.baseUrl.trimEnd('/')
        onProgress("正在向智谱 CogVideoX（$model）提交视频任务…")
        val payload = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
        }.toString()
        val (code, raw) = runCatching { executePostJson("$base/videos/generations", profile.apiKey, payload) }.getOrDefault(-1 to "")
        if (code !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val taskId = extractTaskIdFromJson(root) ?: return null
        for (i in 1..45) {
            delay(3_000L)
            onProgress("CogVideoX 正在渲染视频（第 ${i * 3} 秒）…")
            val pollReq = Request.Builder()
                .url("$base/async-result/$taskId")
                .header("Authorization", "Bearer ${profile.apiKey}")
                .get()
                .build()
            val obj = runCatching {
                http.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                }
            }.getOrNull() ?: continue
            val url = obj["video_result"].asArr()?.firstOrNull().asObj()?.get("url").asStr()
                ?: extractVideoUrlFromJson(obj)
            if (!url.isNullOrBlank()) {
                val dl = runCatching {
                    downloadMediaToTempFile(url, expectedKind = "video", defaultExt = "mp4", defaultMime = "video/mp4")
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    return MediaGenResult(false, "video", message = "CogVideoX 视频下载失败：${e.message}", modelUsed = model, providerUsed = profile.name)
                }
                return saveVideoMediaResult(dl, prompt, model, profile.name)
            }
            val st = obj["task_status"].asStr().orEmpty().uppercase()
            if (st in setOf("FAIL", "FAILED")) return MediaGenResult(false, "video", message = "CogVideoX 生成失败。", modelUsed = model, providerUsed = profile.name)
        }
        return null
    }

    private suspend fun generateVideoVolcengineArk(
        profile: SolCcSwitchStore.ProviderProfile,
        model: String,
        prompt: String,
        aspectRatioHint: String,
        durationSec: Int,
        onProgress: suspend (String) -> Unit,
    ): MediaGenResult? {
        val base = profile.baseUrl.trimEnd('/')
        onProgress("正在向火山方舟 Seedance（$model）提交视频任务…")
        val ratioFlag = if (aspectRatioHint.isNotBlank()) " --ratio $aspectRatioHint --dur $durationSec" else ""
        val payload = buildJsonObject {
            put("model", model)
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", "$prompt$ratioFlag")
                })
            })
        }.toString()
        val (code, raw) = runCatching { executePostJson("$base/contents/generations/tasks", profile.apiKey, payload) }.getOrDefault(-1 to "")
        if (code !in 200..299) return null
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val taskId = extractTaskIdFromJson(root) ?: return null
        for (i in 1..48) {
            delay(3_500L)
            onProgress("火山方舟 Seedance 正在渲染视频（第 ${(i * 3.5).toInt()} 秒）…")
            val pollReq = Request.Builder()
                .url("$base/contents/generations/tasks/$taskId")
                .header("Authorization", "Bearer ${profile.apiKey}")
                .get()
                .build()
            val obj = runCatching {
                http.newCall(pollReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                }
            }.getOrNull() ?: continue
            val url = extractVideoUrlFromJson(obj)
            if (!url.isNullOrBlank()) {
                val dl = runCatching {
                    downloadMediaToTempFile(url, expectedKind = "video", defaultExt = "mp4", defaultMime = "video/mp4")
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    return MediaGenResult(false, "video", message = "火山方舟 Seedance 视频下载失败：${e.message}", modelUsed = model, providerUsed = profile.name)
                }
                return saveVideoMediaResult(dl, prompt, model, profile.name)
            }
            val st = obj["status"].asStr().orEmpty().lowercase()
            if (st in setOf("failed", "error", "cancelled")) {
                return MediaGenResult(false, "video", message = "火山方舟 Seedance 生成失败：$st", modelUsed = model, providerUsed = profile.name)
            }
        }
        return null
    }

    // ── Helpers & Parsers ────────────────────────────────────────────────

    private fun readBoundedText(resp: Response, maxBytes: Int): String {
        val body = resp.body ?: return ""
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun executePostJson(url: String, apiKey: String, bodyJson: String): Pair<Int, String> {
        val httpUrl = url.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("接口地址无效：$url")
        val rb = Request.Builder()
            .url(httpUrl)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(jsonMedia))
        if (apiKey.isNotBlank()) rb.header("Authorization", "Bearer $apiKey")
        http.newCall(rb.build()).execute().use { resp ->
            return resp.code to readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)
        }
    }

    private fun extractImageMediaOrUrl(
        raw: String,
        apiKey: String,
        allowedAuthOrigin: String = "",
    ): DownloadedMedia? {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val firstData = root["data"].asArr()?.firstOrNull().asObj() ?: root["data"].asObj()
        val firstImages = root["images"].asArr()?.firstOrNull().asObj()
        val b64 = firstData?.get("b64_json").asStr()
            ?: firstImages?.get("b64_json").asStr()
            ?: root["b64_json"].asStr()
        if (!b64.isNullOrBlank()) {
            decodeBase64Image(b64)?.let { return it }
        }
        val imgUrl = firstData?.get("url").asStr()
            ?: firstImages?.get("url").asStr()
            ?: root["output"].asArr()?.firstOrNull().asStr()
            ?: root["output"].asObj()?.get("url").asStr()
            ?: root["url"].asStr()
        if (!imgUrl.isNullOrBlank()) {
            return runCatching { decodeDataUriOrDownload(imgUrl, apiKey, allowedAuthOrigin) }.getOrNull()
        }
        return null
    }

    private fun decodeBase64Image(
        raw: String,
        defaultExt: String = "png",
        defaultMime: String = "image/png",
    ): DownloadedMedia.InMemory? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        var ext = defaultExt
        var mime = defaultMime
        var payload = trimmed
        val dataPrefix = Regex("""^data:image/([a-zA-Z0-9+.-]+);base64,(.*)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(trimmed)
        if (dataPrefix != null) {
            val sub = dataPrefix.groupValues[1].lowercase()
            ext = if (sub == "jpeg") "jpg" else sub
            mime = "image/$sub"
            payload = dataPrefix.groupValues[2]
        }
        val cleaned = payload.replace(Regex("""\s+"""), "")
        if (cleaned.isBlank()) return null
        val bytes = runCatching { Base64.decode(cleaned, Base64.DEFAULT) }
            .recoverCatching { Base64.decode(cleaned, Base64.URL_SAFE) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return DownloadedMedia.InMemory(bytes, ext, mime)
    }

    private fun decodeDataUriOrDownload(
        uriOrUrl: String,
        apiKey: String,
        allowedAuthOrigin: String = "",
    ): DownloadedMedia {
        val trimmed = uriOrUrl.trim()
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            return decodeBase64Image(trimmed)
                ?: throw IllegalArgumentException("无法解码 data:image Base64 数据")
        }
        return downloadMediaToTempFile(
            url = trimmed,
            expectedKind = "image",
            defaultExt = "png",
            defaultMime = "image/png",
            authKey = apiKey,
            allowedAuthOrigin = allowedAuthOrigin,
        )
    }

    private suspend fun persistTempMediaToAssistant(
        media: DownloadedMedia.TempFile,
        folder: String,
        prefix: String,
    ): SolFileAssistantManager.SolFileEntry {
        val dir = fileAssistant.folderDir(folder)
        val cleanExt = media.ext.trimStart('.').lowercase(Locale.ROOT).ifBlank { if (folder == "videos") "mp4" else "png" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortId = UUID.randomUUID().toString().replace("-", "").take(6)
        val fileName = "${prefix}_${stamp}_${shortId}.$cleanExt"
        val finalFile = File(dir, fileName)
        if (!media.file.renameTo(finalFile)) {
            try {
                media.file.inputStream().use { input ->
                    FileOutputStream(finalFile).use { out ->
                        input.copyTo(out, bufferSize = 32 * 1024)
                    }
                }
            } finally {
                runCatching { media.file.delete() }
            }
        }
        val indexed = fileAssistant.refreshIndex()
        val entry = indexed.firstOrNull { it.filePath == finalFile.absolutePath }
            ?: SolFileAssistantManager.SolFileEntry(
                id = "file_$shortId",
                name = fileName,
                folder = folder,
                mime = media.mime,
                sizeBytes = finalFile.length(),
                createdAtMs = System.currentTimeMillis(),
                localUrl = "https://sol.local/sol-files/$folder/$fileName",
                filePath = finalFile.absolutePath,
                displayLocation = "Sol 文件助手 / ${if (folder == "videos") "视频" else "图片"} / $fileName",
            )
        return fileAssistant.saveEntryToPhoneGallery(entry.id).getOrDefault(entry)
    }

    private suspend fun saveImageMediaResult(
        media: DownloadedMedia,
        prompt: String,
        model: String,
        providerName: String,
    ): MediaGenResult {
        val saved = when (media) {
            is DownloadedMedia.InMemory -> fileAssistant.saveBytes(
                folder = "images",
                prefix = "sol_img",
                ext = media.ext,
                bytes = media.bytes,
                mime = media.mime,
                caption = prompt,
                autoSaveToGallery = true,
            )
            is DownloadedMedia.TempFile -> persistTempMediaToAssistant(
                media = media,
                folder = "images",
                prefix = "sol_img",
            )
        }
        return MediaGenResult(
            ok = true,
            kind = "image",
            file = saved,
            message = "图片已由 **$model** 生成，已同步至手机相册最新位（Pictures/SolNext），可直接在下方查看或一键发小红书 / 抖音。",
            modelUsed = model,
            providerUsed = providerName,
        )
    }

    private suspend fun saveVideoMediaResult(
        media: DownloadedMedia.TempFile,
        prompt: String,
        model: String,
        providerName: String,
    ): MediaGenResult {
        val saved = persistTempMediaToAssistant(
            media = media,
            folder = "videos",
            prefix = "sol_vid",
        )
        return MediaGenResult(
            ok = true,
            kind = "video",
            file = saved,
            message = "视频已由 **$model** 生成，已同步至手机相册最新位（Movies/SolNext），可直接在下方点击播放或一键发抖音 / 小红书。",
            modelUsed = model,
            providerUsed = providerName,
        )
    }

    private suspend fun pollVideoTask(
        submitEndpoint: String,
        base: String,
        taskId: String,
        apiKey: String,
        onProgress: suspend (String) -> Unit,
    ): String? {
        val statusCandidates = listOf(
            "${submitEndpoint.trimEnd('/')}/$taskId",
            "${base.trimEnd('/')}/tasks/$taskId",
        ).distinct()
        for (i in 1..50) {
            delay(3_000L)
            onProgress("正在云端渲染视频（第 ${i * 3} 秒）…")
            var obj: JsonObject? = null
            var hitUrl = statusCandidates.first()
            for (cand in statusCandidates) {
                val parsed = runCatching {
                    val httpUrl = cand.toHttpUrlOrNull() ?: return@runCatching null
                    val rb = Request.Builder().url(httpUrl).get()
                    if (apiKey.isNotBlank()) rb.header("Authorization", "Bearer $apiKey")
                    http.newCall(rb.build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        json.parseToJsonElement(readBoundedText(resp, MAX_JSON_RESPONSE_BYTES)) as? JsonObject
                    }
                }.getOrNull()
                if (parsed != null) {
                    obj = parsed
                    hitUrl = cand
                    break
                }
            }
            if (obj == null) continue

            val found = extractVideoUrlFromJson(obj)
            if (!found.isNullOrBlank()) return found
            val st = (obj["status"].asStr()
                ?: obj["state"].asStr()
                ?: obj["data"].asObj()?.get("status").asStr()
                ?: "").lowercase()
            // OpenAI Sora 2 `/v1/videos/{id}` reports `status: "completed"` and serves MP4 at `GET /v1/videos/{id}/content`!
            if (st in setOf("completed", "succeeded", "success", "done")) {
                return "${hitUrl.trimEnd('/')}/content"
            }
            if (st in setOf("failed", "error", "cancelled", "rejected")) return null
        }
        return null
    }

    private fun validateMediaContentType(rawContentType: String, expectedKind: String) {
        val ct = rawContentType.lowercase(Locale.ROOT).trim()
        if (ct.isBlank() || ct == "application/octet-stream" || ct == "binary/octet-stream") {
            return
        }
        if (ct.startsWith("text/") ||
            ct.contains("html") ||
            ct.contains("json") ||
            ct.contains("xml")
        ) {
            throw IllegalStateException("服务端返回了非媒体内容（Content-Type: $ct）")
        }
        if (expectedKind == "image" && !ct.startsWith("image/")) {
            throw IllegalStateException("预期图片文件但服务端返回了 $ct")
        }
        if (expectedKind == "video" && !ct.startsWith("video/")) {
            throw IllegalStateException("预期视频文件但服务端返回了 $ct")
        }
    }

    private fun rejectHtmlOrJsonPayload(head: ByteArray, len: Int) {
        if (len <= 0) return
        val preview = String(head, 0, len, Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
        if (preview.startsWith("<!doctype") ||
            preview.startsWith("<html") ||
            preview.startsWith("<head") ||
            preview.startsWith("<?xml") ||
            preview.startsWith("{") ||
            preview.startsWith("[")
        ) {
            throw IllegalStateException("服务端返回了错误页面或 JSON 文本而非有效媒体文件")
        }
    }

    /**
     * Streams downloaded image/video payloads directly to a hidden temp file on disk with a strict
     * byte cap (32 MB image / 150 MB video), SSRF URL/DNS/redirect validation on every hop, and
     * strict same-origin auth scoping (NEVER leaks provider API keys to third-party CDNs or across redirects!).
     */
    private fun downloadMediaToTempFile(
        url: String,
        expectedKind: String,
        defaultExt: String,
        defaultMime: String,
        authKey: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        allowedAuthOrigin: String = "",
        managedCurrent: (() -> Boolean)? = null,
    ): DownloadedMedia.TempFile {
        val originHttpUrl = allowedAuthOrigin.trim().toHttpUrlOrNull()
        val allowConfiguredLocalOrigin = originHttpUrl != null && SolCcSwitchStore.isLocalEndpoint(allowedAuthOrigin)
        var currentUrl = url.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("媒体下载地址格式无效：$url")
        val maxBytes = if (expectedKind == "video") MAX_VIDEO_DOWNLOAD_BYTES else MAX_IMAGE_DOWNLOAD_BYTES
        val folder = if (expectedKind == "video") "videos" else "images"
        val targetDir = fileAssistant.folderDir(folder)
        val tmpFile = File(targetDir, ".tmp_sol_${expectedKind}_${UUID.randomUUID().toString().replace("-", "").take(10)}.part")
        try {
            for (hop in 0..MAX_DOWNLOAD_REDIRECTS) {
                if (managedCurrent != null) {
                    check(managedCurrent())
                    ManagedMediaWire.publicUrl(currentUrl.toString())
                }
                val scheme = currentUrl.scheme.lowercase(Locale.ROOT)
                if (scheme != "https" && scheme != "http") {
                    throw SecurityException("SSRF 安全策略已拦截非法下载协议：$scheme")
                }
                val matchesOrigin = isSameOrigin(currentUrl, originHttpUrl)
                val isPermittedLocalHop = matchesOrigin && allowConfiguredLocalOrigin
                if (!isPermittedLocalHop) {
                    val host = currentUrl.host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
                    if (host.isEmpty() || isBlockedHostLiteral(host)) {
                        throw SecurityException("SSRF 安全策略已拦截内网或本机媒体下载地址：$host")
                    }
                    val resolved = runCatching { InetAddress.getAllByName(host) }.getOrNull()
                    if (resolved == null || resolved.isEmpty()) {
                        throw SecurityException("无法解析媒体下载域名：$host")
                    }
                    if (resolved.any { isBlockedInetAddress(it) }) {
                        throw SecurityException("SSRF 安全策略已拦截解析到内网/环回段的媒体下载地址：$host")
                    }
                }

                // NEVER attach provider API keys when downloading from third-party CDNs or after a cross-origin redirect!
                // Also require HTTPS when transmitting credentials to any non-local origin.
                val canAttachAuth = matchesOrigin && (scheme == "https" || isPermittedLocalHop)
                val rb = Request.Builder().url(currentUrl).get()
                if (canAttachAuth) {
                    if (authKey.isNotBlank() && extraHeaders.isEmpty()) {
                        rb.header("Authorization", "Bearer $authKey")
                    }
                    for ((k, v) in extraHeaders) {
                        if (k.isNotBlank() && v.isNotBlank()) rb.header(k, v)
                    }
                }

                val client = if (isPermittedLocalHop) localMediaDownloadHttp else publicMediaDownloadHttp
                client.newCall(rb.build()).execute().use { resp ->
                    if (resp.code in 300..399) {
                        val loc = resp.header("Location")?.trim().orEmpty()
                        if (loc.isBlank() || hop >= MAX_DOWNLOAD_REDIRECTS) {
                            throw SecurityException("媒体下载重定向异常或次数超限，已拦截")
                        }
                        currentUrl = currentUrl.resolve(loc)
                            ?: throw SecurityException("SSRF 安全策略已拦截无效重定向目标")
                        return@use
                    }
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val rawCt = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    validateMediaContentType(rawCt, expectedKind)
                    val body = resp.body ?: throw IllegalStateException("空响应体")
                    val declaredLen = body.contentLength()
                    if (declaredLen > maxBytes) {
                        val capMb = maxBytes / (1024L * 1024L)
                        throw IllegalStateException("媒体体积超过 ${capMb}MB 安全上限")
                    }
                    var totalBytes = 0L
                    var nextCheck = 0L
                    val headSample = ByteArray(512)
                    var headLen = 0
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                if (managedCurrent != null && totalBytes >= nextCheck) {
                                    check(managedCurrent())
                                    nextCheck = totalBytes + 1024L * 1024L
                                }
                                val n = input.read(buf)
                                if (n <= 0) break
                                if (headLen < headSample.size) {
                                    val copy = minOf(n, headSample.size - headLen)
                                    System.arraycopy(buf, 0, headSample, headLen, copy)
                                    headLen += copy
                                }
                                totalBytes += n
                                if (totalBytes > maxBytes) {
                                    val capMb = maxBytes / (1024L * 1024L)
                                    throw IllegalStateException("媒体下载超过 ${capMb}MB 安全上限，已中止")
                                }
                                out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                    if (totalBytes <= 0L) throw IllegalStateException("空响应体")
                    if (rawCt.isBlank() || rawCt == "application/octet-stream" || rawCt == "binary/octet-stream") {
                        rejectHtmlOrJsonPayload(headSample, headLen)
                    }
                    val ct = if (rawCt.isBlank() || rawCt == "application/octet-stream" || rawCt == "binary/octet-stream") {
                        defaultMime
                    } else {
                        rawCt
                    }
                    val ext = when {
                        ct.contains("webp") -> "webp"
                        ct.contains("jpeg") || ct.contains("jpg") -> "jpg"
                        ct.contains("png") -> "png"
                        ct.contains("gif") -> "gif"
                        ct.contains("mp4") -> "mp4"
                        ct.contains("webm") -> "webm"
                        ct.contains("quicktime") || ct.contains("mov") -> "mov"
                        else -> defaultExt
                    }
                    return DownloadedMedia.TempFile(tmpFile, ext, ct)
                }
            }
            throw SecurityException("媒体下载重定向次数超过上限")
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun isSameOrigin(target: HttpUrl, origin: HttpUrl?): Boolean {
        if (origin == null) return false
        return target.scheme.equals(origin.scheme, ignoreCase = true) &&
            target.host.equals(origin.host, ignoreCase = true) &&
            target.port == origin.port
    }

    private fun parseErrorMessage(raw: String): String = runCatching {
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching raw.take(180)
        obj["error"].asObj()?.get("message").asStr()
            ?: obj["message"].asStr()
            ?: raw.take(180)
    }.getOrDefault(raw.take(180))

    companion object {
        private const val MAX_IMAGE_DOWNLOAD_BYTES = 32L * 1024L * 1024L
        private const val MAX_VIDEO_DOWNLOAD_BYTES = 150L * 1024L * 1024L
        private const val MAX_JSON_RESPONSE_BYTES = 32 * 1024 * 1024
        private const val MAX_DOWNLOAD_REDIRECTS = 5

        private fun isBlockedHostLiteral(host: String): Boolean {
            val h = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").substringBefore('%')
            if (h.isEmpty()) return true
            if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
            if (h == "0.0.0.0" || h == "::1" || h == "::" || h == "0:0:0:0:0:0:0:1") return true
            if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.") || h.startsWith("0.")) {
                return true
            }
            val ipv4 = h.split('.')
            if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
                val a = ipv4[0].toInt()
                val b = ipv4[1].toInt()
                if (a == 172 && b in 16..31) return true
                if (a == 100 && b in 64..127) return true
            }
            if (h.contains(':')) {
                if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80") ||
                    h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
                ) {
                    return true
                }
                if (h.startsWith("::ffff:")) {
                    val mapped = h.removePrefix("::ffff:")
                    if (isBlockedHostLiteral(mapped)) return true
                    val hexParts = mapped.split(':')
                    if (hexParts.size == 2) {
                        val hi = hexParts[0].toIntOrNull(16)
                        val lo = hexParts[1].toIntOrNull(16)
                        if (hi != null && lo != null) {
                            val o1 = (hi ushr 8) and 0xFF
                            val o2 = hi and 0xFF
                            val o3 = (lo ushr 8) and 0xFF
                            val o4 = lo and 0xFF
                            if (isBlockedHostLiteral("$o1.$o2.$o3.$o4")) return true
                        }
                    }
                }
            }
            return false
        }

        private fun isBlockedInetAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
                addr.isAnyLocalAddress || addr.isMulticastAddress
            ) {
                return true
            }
            when (addr) {
                is Inet4Address -> {
                    val b = addr.address
                    val o1 = b[0].toInt() and 0xFF
                    val o2 = b[1].toInt() and 0xFF
                    if (o1 == 0 || o1 == 10 || o1 == 127) return true
                    if (o1 == 169 && o2 == 254) return true
                    if (o1 == 192 && o2 == 168) return true
                    if (o1 == 172 && o2 in 16..31) return true
                    if (o1 == 100 && o2 in 64..127) return true
                }
                is Inet6Address -> {
                    val b = addr.address
                    val first = b[0].toInt() and 0xFF
                    if ((first and 0xFE) == 0xFC) return true
                    val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                        (b[10].toInt() and 0xFF) == 0xFF &&
                        (b[11].toInt() and 0xFF) == 0xFF
                    if (isV4Mapped) {
                        val o1 = b[12].toInt() and 0xFF
                        val o2 = b[13].toInt() and 0xFF
                        if (o1 == 0 || o1 == 10 || o1 == 127) return true
                        if (o1 == 169 && o2 == 254) return true
                        if (o1 == 192 && o2 == 168) return true
                        if (o1 == 172 && o2 in 16..31) return true
                        if (o1 == 100 && o2 in 64..127) return true
                    }
                }
            }
            return false
        }

        private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
        private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray
        private fun JsonElement?.asStr(): String? = (this as? JsonPrimitive)?.contentOrNull

        fun resolveImageSize(size: String, aspectRatioHint: String): String {
            if (size.isNotBlank() && size != "1024x1024") return size
            return when (aspectRatioHint.trim()) {
                "3:4", "portrait", "xiaohongshu", "xhs" -> "1024x1536"
                "9:16", "vertical", "douyin" -> "1024x1792"
                "16:9", "landscape" -> "1792x1024"
                else -> "1024x1024"
            }
        }

        fun isGeminiEndpoint(baseUrl: String, kind: String, protocol: String): Boolean =
            baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) ||
                kind.equals("gemini", ignoreCase = true) ||
                protocol.equals("gemini", ignoreCase = true)

        fun isDashScopeEndpoint(baseUrl: String, kind: String): Boolean =
            baseUrl.contains("dashscope.aliyuncs.com", ignoreCase = true) ||
                kind.equals("qwen", ignoreCase = true)

        fun extractTaskIdFromJson(obj: JsonObject?): String? {
            if (obj == null) return null
            return obj["id"].asStr()
                ?: obj["task_id"].asStr()
                ?: obj["data"].asObj()?.get("id").asStr()
                ?: obj["data"].asObj()?.get("task_id").asStr()
                ?: obj["output"].asObj()?.get("task_id").asStr()
        }

        fun extractVideoUrlFromJson(obj: JsonObject?): String? {
            if (obj == null) return null
            return obj["video_url"].asStr()
                ?: obj["url"].asStr()
                ?: obj["output_url"].asStr()
                ?: obj["data"].asArr()?.firstOrNull().asObj()?.get("url").asStr()
                ?: obj["data"].asObj()?.get("video_url").asStr()
                ?: obj["data"].asObj()?.get("url").asStr()
                ?: obj["content"].asObj()?.get("video_url").asStr()
                ?: obj["output"].asObj()?.get("video_url").asStr()
                ?: obj["video_result"].asArr()?.firstOrNull().asObj()?.get("url").asStr()
        }
    }
}
