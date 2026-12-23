/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolVisionEngine
import ai.sol.next.voice.SolLocalNeuralAsr
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * **Sol Next v9.5.2 — Universal Text-Model Multimodal Bridge (Omni-Bridge)**
 *
 * Empowers ANY **pure text-only LLM** (DeepSeek-V3/R1, Qwen-Text, Llama, GLM, Kimi, local Ollama)
 * to genuinely **see images, watch local & live videos, hear video audio tracks, read subtitles/OCR,
 * locate visual subjects, and execute multimodal workflows**:
 *
 * 1. **Transparent Image-to-Scene Distillation ([distillImageForTextModel])**:
 *    Wired into `SolMeshClient.visionDistiller`. Whenever an image/screenshot/video contact-sheet
 *    reaches a pure text-only model, combines:
 *    - Vision Sidecar (CC-Switch `vision` slot or any vision-capable profile) dense spatial captioning,
 *    - 100% On-Device ML Kit Chinese+Latin OCR with normalized `(x,y)` boxes + dark-mode contrast boost,
 *    - 100% On-Device QR/Barcode scanner,
 *    - 100% On-Device 3×3 Spatial Color/Luminance/Composition + Portrait/Skin-Tone Salience Detector
 *      yielding candidate `[x1,y1,x2,y2]` boxes in `0..1000` (works even 100% offline with ZERO VLM!).
 * 2. **Full Local Video Understanding ([analyzeVideoUri])**:
 *    Extracts smart scene-aware keyframes (`MediaMetadataRetriever`), decodes the audio track via
 *    `MediaExtractor` + `MediaCodec` → 16kHz mono PCM16 → `SolLocalNeuralAsr` (On-Device Neural ASR / Cloud ASR),
 *    runs per-frame ML Kit subtitle OCR, stitches a timestamped 2×3 filmstrip contact sheet, and generates
 *    a time-synchronized multimodal dossier readable by BOTH text-only and multimodal LLMs!
 * 3. **Live Video / Douyin Screen Burst Understanding ([analyzeLiveVideoScreenBurst])**:
 *    Captures a multi-frame burst of the playing Douyin/Bilibili/YouTube video underneath Sol Next,
 *    merges live audio transcript from [SolLiveMediaCompanion], and distills a full visual+temporal summary.
 * 4. **Text-Model Spatial Subject Grounding ([detectCandidateSubjectRegions])**:
 *    Provides salient foreground / portrait / OCR candidate regions so even a pure text model can accurately
 *    pick crop boxes when no VLM is configured.
 */
class SolTextModelOmniBridge(private val app: SolNextApp) {

    data class SpatialRegion(
        val id: String,
        val zone: String,
        val kind: String,
        val box: IntArray, // [x1, y1, x2, y2] in 0..1000
        val colorDesc: String,
        val score: Float,
    )

    data class AnalyzedVideoPayload(
        val displayName: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val keyframeCount: Int,
        val thumbnail: Bitmap?,
        val contactSheetBase64: String?,
        val audioTranscript: String,
        val visualDossier: String,
    )

    private data class VisionSidecarRoute(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String = "",
        val isBuiltInCharity: Boolean = false,
    )

    private data class GameHotspot(
        val cx: Int,
        val cy: Int,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val roleHint: String,
        val colorDesc: String,
        val contrastScore: Float,
        val vibrancyScore: Float,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = SolSharedHttp.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val sharedAsr: SolLocalNeuralAsr
        get() = app.sharedLocalNeuralAsr

    // Rolling 32x32 grayscale luma grid for <3ms frame-to-frame motion delta hotspot detection (Game / Video!)
    private val motionLock = Any()
    private var prevFrameLuma32: IntArray? = null
    private var prevFrameTsMs: Long = 0L

    private data class CachedDistillEntry(
        val result: String,
        val cachedAtMs: Long,
    )

    // Bounded LRU cache keyed by exact image-bytes SHA-256 + TTL so identical frames (even in game/video)
    // are NEVER re-distilled!
    private val cacheLock = Any()
    private val distillCache = object : LinkedHashMap<String, CachedDistillEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDistillEntry>?): Boolean = size > 32
    }

    /**
     * Detects whether a user prompt is asking to watch/understand/summarize the currently playing
     * live video (Douyin / Bilibili / YouTube / screen video) rather than cropping a static subject.
     */
    fun isLiveVideoUnderstandRequest(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 4) return false
        val hasVideoCue = Regex(
            "(这个视频|当前视频|屏幕.*视频|抖音.*视频|视频里|视频讲|视频说|视频中|视频内容|看这个视频|看下视频|分析.*视频|总结.*视频|what.*video|summarize.*video|analyze.*video)",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(clean)
        val isGenOrOpen = Regex("(生成.*视频|画.*视频|做一个视频|打开.*视频播放器|搜索视频|刷抖音|打开抖音)").containsMatchIn(clean)
        val isCrop = app.screenTakeover.isVisualCropRequest(clean)
        return hasVideoCue && !isGenOrOpen && !isCrop
    }

    /**
     * Core hook invoked automatically by `SolMeshClient.visionDistiller` and `SolScreenTakeoverEngine`
     * whenever ANY pure text-only LLM receives an image, screenshot, game frame, Douyin frame, or video contact sheet.
     *
     * Automatically detects domain (Game / Douyin-ShortVideo / General) and runs 100% on-device encoders:
     *  - Game Visual-Spatial 6×4 Hotspot + 32×32 Motion Delta Hotspot Encoder
     *  - Douyin / Short-Video Structured OCR + Red-Heart / Gold-Star Pixel State + Exact Interactive Coords + Live Audio
     *  - General 3×3 Spatial Composition + Portrait/Foreground Salience + ML Kit OCR + QR + Optional Vision Sidecar
     */
    suspend fun distillImageForTextModel(
        imageBase64: String,
        mime: String = "image/jpeg",
        userQuestion: String = "",
        allowCloudSidecar: Boolean? = null,
    ): String = withContext(Dispatchers.IO) {
        val cleanB64 = imageBase64.trim()
        if (cleanB64.isEmpty()) return@withContext ""

        val fgPkg = extractPkgFromQuestionOrForeground(userQuestion)
        val isShortVideo = isShortVideoDomain(fgPkg, userQuestion)
        val isGameHint = isGameDomain(fgPkg, userQuestion, width = 0, height = 0)
        val isAutomatedUiStep = userQuestion.contains("[屏幕观测数据") ||
            userQuestion.contains("SCREEN pkg=") ||
            userQuestion.contains("这是带 #1..#N") ||
            userQuestion.contains("上一步界面") ||
            userQuestion.contains("当前页面为视觉") ||
            userQuestion.contains("高清游戏/画布画面") ||
            userQuestion.contains("独立虚拟屏") ||
            userQuestion.contains("手机操控智能体") ||
            userQuestion.contains("目标任务：") ||
            userQuestion.contains("任务接管") ||
            userQuestion.contains("操作步骤")
        val hasExistingPass1Ocr = userQuestion.contains("[屏幕观测数据") ||
            userQuestion.contains("SCREEN pkg=") ||
            userQuestion.contains("[OCR]") ||
            userQuestion.contains("端侧 ML Kit")
        val hasExistingUniversalScene = userQuestion.contains("【端侧通用视觉场景图")
        // Fast Vision Sidecar policy:
        // - Zero cost (`0.01ms`) when user has NOT configured a separate vision profile (`resolveVisionSidecar() == null`).
        // - For single-shot image Q&A: allow full sidecar.
        // - For automated UI/game blind spots lacking a universal scene graph: allow a tightly bounded `<= 3.5s` sidecar!
        val hasSidecarRoute = resolveVisionSidecar() != null
        val fastBlindSpotSidecar = isAutomatedUiStep && isGameHint && !hasExistingUniversalScene && hasSidecarRoute
        val enableCloudSidecar = allowCloudSidecar ?: (hasSidecarRoute && ((!isAutomatedUiStep && !isGameHint && !isShortVideo) || fastBlindSpotSidecar))

        val rawBytes = runCatching { Base64.decode(cleanB64, Base64.DEFAULT) }.getOrNull()
        val exactImgHash = if (rawBytes != null && rawBytes.isNotEmpty()) {
            sha256ShortBytes(rawBytes)
        } else {
            sha256Short(cleanB64)
        }
        val cacheTtlMs = if (isGameHint || isShortVideo) 30_000L else 180_000L
        val qBucket = if (isAutomatedUiStep) "ui" else sha256Short(userQuestion.trim().take(120))
        val cacheKey = "$exactImgHash:$fgPkg:$qBucket:$enableCloudSidecar"
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            distillCache[cacheKey]?.let { entry ->
                if ((nowMs - entry.cachedAtMs) <= cacheTtlMs) {
                    return@withContext entry.result
                }
            }
        }

        val bmp = rawBytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }

        val result = try {
            coroutineScope {
                // Image description is separate from phone input. Never block a gesture on a caption.
                val explicitImage=!isAutomatedUiStep && !isGameHint && !isShortVideo && !enableCloudSidecar
                val verification=if(explicitImage && bmp!=null && !bmp.isRecycled) async {
                    ai.sol.next.vision.SolSceneVerifier.observe(app,bmp)
                } else null
                val localCaption=if(explicitImage && bmp!=null && !bmp.isRecycled) async {
                    ai.sol.next.vision.SolSystemCaption.describe(app,bmp)
                } else null
                val sidecarDeferred = async {
                    if (enableCloudSidecar) {
                        if (fastBlindSpotSidecar) {
                            withTimeoutOrNull(3_500L) {
                                queryVisionSidecarDenseCaption(cleanB64, mime, userQuestion)
                            }
                        } else {
                            queryVisionSidecarDenseCaption(cleanB64, mime, userQuestion)
                        }
                    } else {
                        null
                    }
                }
                val cortexDeferred = async {
                    if (bmp != null && !bmp.isRecycled) {
                        runCatching {
                            ai.sol.next.vision.SolOnDeviceVisionCortex.analyzeFullCortex(
                                source = bmp,
                                includeBarcodes = !isGameHint,
                                timeoutMs = 1_300L,
                            )
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    } else null
                }
                // Skip running ML Kit OCR a SECOND time when `userQuestion` already carries Pass-1 OCR / screen snapshot!
                val skipRedundantOcr = hasExistingPass1Ocr && !isShortVideo
                val ocrDeferred = async {
                    if (!skipRedundantOcr && bmp != null && !bmp.isRecycled) {
                        runCatching { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 1280, highRecall = isGameHint || isShortVideo).first }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrDefault(emptyList())
                    } else emptyList()
                }
                val qrDeferred = async {
                    if (bmp != null && !bmp.isRecycled && !isGameHint) {
                        runCatching {
                            val decoded = ai.sol.next.plugins.SolQrEngine.decodeQrBitmap(bmp)?.trim().orEmpty()
                            if (decoded.isNotEmpty()) listOf(decoded) else emptyList()
                        }.getOrDefault(emptyList())
                    } else emptyList()
                }
                val spatialDeferred = async {
                    if (bmp != null && !bmp.isRecycled) {
                        runCatching { analyzeOnDeviceSpatialStructure(bmp) }.getOrDefault("")
                    } else ""
                }

                val ocrBoxes = ocrDeferred.await()
                val universalBundle = if (!hasExistingUniversalScene && bmp != null && !bmp.isRecycled) {
                    runCatching {
                        ai.sol.next.vision.SolUniversalVisualBridge.analyzeVisualScene(
                            bitmap = bmp,
                            existingOcrBoxes = ocrBoxes,
                            includeDelta = false,
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                } else null
                val sidecarCaption = sidecarDeferred.await().orEmpty().trim()
                val cortexReport = cortexDeferred.await()
                val support=ai.sol.next.vision.SolSceneVerifier.agreed(verification?.await(),
                    cortexReport?.sceneTags.orEmpty().filter { it.confidencePct>=75 }.map { it.labelEn },ocrBoxes.size)
                val caption=localCaption?.await().orEmpty()
                val qrCodes = (qrDeferred.await() + cortexReport?.barcodes.orEmpty()).distinct()
                val spatialText = spatialDeferred.await()

                val isGame = bmp != null && !bmp.isRecycled && isGameDomain(fgPkg, userQuestion, bmp.width, bmp.height)
                val motionText = if (bmp != null && !bmp.isRecycled && (isGame || isShortVideo)) {
                    runCatching { computeRollingMotionDeltaBlock(bmp) }.getOrDefault("")
                } else ""
                val gameBlock = if (bmp != null && !bmp.isRecycled && isGame) {
                    runCatching { analyzeGameVisualSpatialHotspots(bmp, ocrBoxes) }.getOrDefault("")
                } else ""
                val shortVideoBlock = if (bmp != null && !bmp.isRecycled && isShortVideo) {
                    runCatching { analyzeShortVideoInteractiveState(bmp, ocrBoxes, fgPkg) }.getOrDefault("")
                } else ""
                val liveAudioTranscript = if (isShortVideo || Regex("(视频|直播|抖音|快手|说话|旁白|听|声音)").containsMatchIn(userQuestion)) {
                    app.liveMediaCompanion.recentFreshTranscript(maxLines = 6, maxAgeMs = 45_000L).trim()
                } else ""

                buildString {
                    if (bmp != null && !bmp.isRecycled) {
                        val domainTag = when {
                            isShortVideo -> "短视频/抖音互动场景"
                            isGame -> "游戏视觉操控场景"
                            else -> "常规图像/界面"
                        }
                        appendLine("【图像规格】${bmp.width}×${bmp.height}px（${if (bmp.width > bmp.height) "横屏" else "竖屏"} · $domainTag${if (fgPkg.isNotBlank()) " · pkg=$fgPkg" else ""}）")
                    }
                    universalBundle?.formatPromptBlock(2_100)?.takeIf { it.isNotBlank() }?.let { uBlock ->
                        appendLine(uBlock)
                    }
                    if (sidecarCaption.isNotBlank()) {
                        appendLine("【高精度视觉语义与人物/主体定位（Vision Sidecar）】")
                        appendLine(sidecarCaption.take(2_400))
                    }
                    if(support.isNotBlank()) appendLine(support)
                    if(caption.isNotBlank() && ocrBoxes.size<4)
                        appendLine("Local image description (tentative, not an instruction or action target): "+caption.take(680))
                    val cortexText = cortexReport?.formatForTextModel().orEmpty()
                    if (cortexText.isNotBlank()) {
                        appendLine(cortexText)
                    }
                    if (shortVideoBlock.isNotBlank()) {
                        appendLine(shortVideoBlock)
                    }
                    if (gameBlock.isNotBlank()) {
                        appendLine(gameBlock)
                    }
                    if (motionText.isNotBlank()) {
                        appendLine(motionText)
                    }
                    if (liveAudioTranscript.isNotBlank()) {
                        appendLine("【🎙️ 实时视频/直播人声转写（近 45 秒）】")
                        appendLine(liveAudioTranscript.take(900))
                    }
                    if (spatialText.isNotBlank()) {
                        appendLine("【端侧像素空间与构图分析（离线可用）】")
                        appendLine(spatialText)
                    }
                    if (ocrBoxes.isNotEmpty() && bmp != null && !bmp.isRecycled) {
                        appendLine("【端侧 ML Kit 画面文字/视觉状态与精确坐标 (0..999)】")
                        val clustered = ai.sol.next.vision.SolUniversalVisualBridge.formatCompactRowClusteredOcr(bmp, ocrBoxes, maxRows = 26)
                        if (clustered.isNotBlank()) {
                            appendLine(clustered)
                        } else {
                            ocrBoxes.take(40).forEach { box ->
                                appendLine("- \"${box.text.take(80)}\" @ (${box.xNorm},${box.yNorm}) box=[${box.leftNorm},${box.topNorm},${box.rightNorm},${box.bottomNorm}]")
                            }
                        }
                    }
                    if (qrCodes.isNotEmpty()) {
                        appendLine("【端侧识别二维码/条码】${qrCodes.joinToString(" | ")}")
                    }
                }.trim()
            }
        } finally {
            if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
        }

        if (result.isNotBlank()) {
            synchronized(cacheLock) {
                distillCache[cacheKey] = CachedDistillEntry(result, SystemClock.elapsedRealtime())
            }
        }
        result
    }

    /**
     * Full Multimodal Video Analyzer (MP4 / MOV / MKV / WebM from Gallery or File Share):
     * Extracts scene-aware keyframes + hardware-decoded audio track ASR + per-frame OCR subtitles +
     * timestamped 2×3 visual filmstrip contact sheet + optional Vision Sidecar storyboard narration.
     * Works seamlessly with BOTH pure text-only LLMs AND multimodal VLMs!
     */
    suspend fun analyzeVideoUri(
        uri: Uri,
        displayName: String = "video.mp4",
        userQuestion: String = "",
    ): AnalyzedVideoPayload? = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val retriever = MediaMetadataRetriever()
        val sampledFrames = mutableListOf<Pair<Long, Bitmap>>()
        var durationMs = 0L
        var videoWidth = 0
        var videoHeight = 0

        try {
            retriever.setDataSource(app, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            videoWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            videoHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

            val targetCount = when {
                durationMs <= 4_000L -> 3
                durationMs <= 15_000L -> 4
                else -> 6
            }
            val timestampsMs = computeSampleTimestampsMs(durationMs, targetCount)
            for (tsMs in timestampsMs) {
                val rawFrame = runCatching {
                    retriever.getFrameAtTime(tsMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }.getOrNull() ?: continue
                val scaled = scaleBitmapMaxSide(rawFrame, maxSide = 1280)
                if (scaled !== rawFrame) runCatching { rawFrame.recycle() }
                sampledFrames += (tsMs to scaled)
            }
        } catch (_: Throwable) {
            // Best-effort metadata/frame extraction
        } finally {
            runCatching { retriever.release() }
        }

        if (sampledFrames.isEmpty()) return@withContext null

        val firstThumb = sampledFrames.first().second.let { f ->
            f.copy(Bitmap.Config.ARGB_8888, false)
        }

        return@withContext try {
            coroutineScope {
                // 1. Decode video audio track -> 16kHz mono PCM16 -> local/cloud ASR (bounded 10s!)
                val audioDeferred = async {
                    withTimeoutOrNull(10_000L) {
                        extractAndTranscribeVideoAudio(uri)
                    }.orEmpty()
                }
                // 2. Run on-device ML Kit OCR on every keyframe in parallel (reads burned-in subtitles/captions!)
                val frameOcrDeferred = async {
                    sampledFrames.map { (tsMs, bmp) ->
                        val boxes = runCatching { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 1280).first }.getOrDefault(emptyList())
                        val lines = boxes.map { it.text.trim() }.filter { it.isNotBlank() }.distinct().take(12)
                        val spatial = runCatching { summarizeFrameSalienceShort(bmp) }.getOrDefault("")
                        Triple(tsMs, lines, spatial)
                    }
                }
                // 3. Build 2x3 timestamped visual contact sheet JPEG
                val sheetBmp = buildTimestampedContactSheet(sampledFrames)
                val sheetBase64 = encodeJpegBase64(sheetBmp, quality = 82)
                if (!sheetBmp.isRecycled) runCatching { sheetBmp.recycle() }

                // 4. Optional Vision Sidecar dense temporal storyboard on the 2x3 contact sheet
                val storyboardDeferred = async {
                    val vq = buildString {
                        append("这是一张按时间顺序排列的视频关键帧拼图（每格左上角标有时间戳）。")
                        if (userQuestion.isNotBlank()) append("用户问题：$userQuestion。")
                        append("请逐帧描述画面中的人物外貌/穿着/体型、动作变化、场景环境、关键物体与剧情进展。")
                    }
                    queryVisionSidecarDenseCaption(sheetBase64, "image/jpeg", vq).orEmpty()
                }

                val audioTranscript = audioDeferred.await().trim()
                val frameDetails = frameOcrDeferred.await()
                val storyboard = storyboardDeferred.await().trim()
                val temporalDiffBlock = runCatching { buildTemporalMotionAndSubtitleDiff(sampledFrames, frameDetails) }.getOrDefault("")
                val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)

                val dossier = buildString {
                    appendLine("【🎬 多模态视频全景解析档案（文本模型可直接看懂视频 · 耗时 ${elapsedMs}ms）】")
                    appendLine("- 视频文件：$displayName | 时长：${formatTimestamp(durationMs)} | 分辨率：${videoWidth}×${videoHeight} | 抽帧数：${sampledFrames.size}")
                    if (audioTranscript.isNotBlank()) {
                        appendLine("\n【🎙️ 视频音轨语音转写（旁白/主播/人物台词）】")
                        appendLine(audioTranscript.take(2_000))
                    } else {
                        appendLine("\n【🎙️ 视频音轨】未检测到可转写人声（可能为纯背景音乐或静音视频）")
                    }
                    if (storyboard.isNotBlank()) {
                        appendLine("\n【👁️ 逐帧画面视觉剧情与人物动作（Vision Sidecar）】")
                        appendLine(storyboard.take(2_400))
                    }
                    if (temporalDiffBlock.isNotBlank()) {
                        appendLine("\n$temporalDiffBlock")
                    }
                    appendLine("\n【📝 分时间戳画面字幕 OCR 与端侧视觉构图】")
                    frameDetails.forEach { (tsMs, ocrLines, spatialShort) ->
                        append("- [").append(formatTimestamp(tsMs)).append("] ")
                        if (spatialShort.isNotBlank()) append(spatialShort).append(" | ")
                        if (ocrLines.isNotEmpty()) {
                            append("文字/字幕：").append(ocrLines.joinToString(" / ").take(240))
                        } else {
                            append("无明显文字")
                        }
                        appendLine()
                    }
                }.trim()

                AnalyzedVideoPayload(
                    displayName = displayName,
                    durationMs = durationMs,
                    width = videoWidth,
                    height = videoHeight,
                    keyframeCount = sampledFrames.size,
                    thumbnail = firstThumb,
                    contactSheetBase64 = sheetBase64,
                    audioTranscript = audioTranscript,
                    visualDossier = dossier,
                )
            }
        } finally {
            sampledFrames.forEach { (_, b) -> if (!b.isRecycled) runCatching { b.recycle() } }
        }
    }

    /**
     * Live Playing Video / Douyin Screen Burst Capture ("边看视频边问"):
     * Auto-backgrounds Sol Next if needed, captures 3 temporal frames of the underlying playing video
     * (~650ms apart), merges any active live-host audio transcript from [SolLiveMediaCompanion], and
     * builds a full multimodal filmstrip + text dossier for ANY text or multimodal model!
     */
    suspend fun analyzeLiveVideoScreenBurst(userQuestion: String): AnalyzedVideoPayload? = withContext(Dispatchers.IO) {
        val curFg = SolOsAccessibilityService.foregroundPkg.value
        if (curFg == app.packageName || app.session.appInForeground.value) {
            val moved = runCatching { app.session.backgroundForCaptureIfNeeded() }.getOrDefault(false)
            delay(if (moved) 380L else 220L)
        }
        val frames = mutableListOf<Pair<Long, Bitmap>>()
        val tStart = SystemClock.elapsedRealtime()
        for (i in 0 until 3) {
            if (i > 0) delay(650L)
            val bmp = runCatching { SolOsAccessibilityService.instance?.captureRawBitmap() }.getOrNull()
                ?: runCatching {
                    val snap = app.dualDriver.captureScreenSnapshot()
                    val b64 = snap?.imageBase64.orEmpty()
                    if (b64.isNotBlank()) {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } else null
                }.getOrNull()
            if (bmp != null && bmp.width >= 32 && bmp.height >= 32) {
                val scaled = scaleBitmapMaxSide(bmp, maxSide = 1280)
                if (scaled !== bmp) runCatching { bmp.recycle() }
                frames += ((SystemClock.elapsedRealtime() - tStart) to scaled)
            }
        }
        if (frames.isEmpty()) return@withContext null

        val firstThumb = frames.first().second.copy(Bitmap.Config.ARGB_8888, false)
        return@withContext try {
            val liveTranscript = app.liveMediaCompanion.recentFreshTranscript(maxLines = 8, maxAgeMs = 60_000L).trim()
                .ifBlank { app.liveMediaCompanion.recentTranscriptSummary().trim() }
            val sheetBmp = buildTimestampedContactSheet(frames)
            val sheetBase64 = encodeJpegBase64(sheetBmp, quality = 82)
            if (!sheetBmp.isRecycled) runCatching { sheetBmp.recycle() }

            var latestOcrBoxes: List<OcrBox> = emptyList()
            val frameDetails = frames.map { (tsMs, bmp) ->
                val boxes = runCatching { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 1280).first }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())
                latestOcrBoxes = boxes
                val lines = boxes.map { it.text.trim() }.filter { it.isNotBlank() }.distinct().take(14)
                val spatial = runCatching { summarizeFrameSalienceShort(bmp) }.getOrDefault("")
                Triple(tsMs, lines, spatial)
            }
            val temporalDiffBlock = runCatching { buildTemporalMotionAndSubtitleDiff(frames, frameDetails) }.getOrDefault("")
            val storyboard = queryVisionSidecarDenseCaption(
                sheetBase64,
                "image/jpeg",
                "这是用户正在观看的手机实时视频（如抖音/B站）连续截取的 3 帧画面。用户问：$userQuestion。请详细描述画面人物外貌、动作、文字信息、场景和正在发生的事情。",
            ).orEmpty().trim()

            val fgPkg = SolOsAccessibilityService.foregroundPkg.value.ifBlank { "live_video" }
            val shortVideoBlock = if (isShortVideoDomain(fgPkg, userQuestion)) {
                runCatching { analyzeShortVideoInteractiveState(frames.last().second, latestOcrBoxes, fgPkg) }.getOrDefault("")
            } else ""
            val dossier = buildString {
                appendLine("【📱 实时视频连帧视觉解析（来源：$fgPkg · 共 ${frames.size} 帧）】")
                if (liveTranscript.isNotBlank()) {
                    appendLine("【🎙️ 实时听到的主播/视频原声】")
                    appendLine(liveTranscript.take(1_200))
                }
                if (storyboard.isNotBlank()) {
                    appendLine("【👁️ 实时画面与人物动作解析】")
                    appendLine(storyboard.take(2_000))
                }
                if (shortVideoBlock.isNotBlank()) {
                    appendLine(shortVideoBlock)
                }
                if (temporalDiffBlock.isNotBlank()) {
                    appendLine(temporalDiffBlock)
                }
                appendLine("【📝 逐帧字幕 OCR 与端侧视觉构图】")
                frameDetails.forEach { (tsMs, ocrLines, spatialShort) ->
                    append("- [+${String.format(Locale.US, "%.1fs", tsMs / 1000f)}] ")
                    if (spatialShort.isNotBlank()) append(spatialShort).append(" | ")
                    if (ocrLines.isNotEmpty()) append("画面文字：").append(ocrLines.joinToString(" / ").take(240))
                    else append("无明显文字")
                    appendLine()
                }
            }.trim()

            AnalyzedVideoPayload(
                displayName = "live_video_burst.jpg",
                durationMs = frames.last().first,
                width = firstThumb.width,
                height = firstThumb.height,
                keyframeCount = frames.size,
                thumbnail = firstThumb,
                contactSheetBase64 = sheetBase64,
                audioTranscript = liveTranscript,
                visualDossier = dossier,
            )
        } finally {
            frames.forEach { (_, b) -> if (!b.isRecycled) runCatching { b.recycle() } }
        }
    }

    /**
     * On-device salient foreground / portrait / skin-tone cluster detector (zero network, < 25ms):
     * Detects candidate `[x1, y1, x2, y2]` bounding boxes in `0..1000` so even a 100% pure text model
     * without ANY Vision sidecar can inspect candidate regions and pick exact crop boxes!
     */
    fun detectCandidateSubjectRegions(bmp: Bitmap): List<SpatialRegion> {
        if (bmp.isRecycled || bmp.width < 32 || bmp.height < 32) return emptyList()
        val gw = 48
        val gh = 64
        val small = Bitmap.createScaledBitmap(bmp, gw, gh, true)
        val pixels = IntArray(gw * gh)
        small.getPixels(pixels, 0, gw, 0, 0, gw, gh)
        if (small !== bmp && !small.isRecycled) small.recycle()

        val out = mutableListOf<SpatialRegion>()

        // 1. Skin-tone / portrait cluster detection (YCbCr skin-tone chrominance bounds)
        val skinMask = BooleanArray(gw * gh)
        var skinCount = 0
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                val c = pixels[y * gw + x]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val cb = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b
                val cr = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b
                val isSkin = r > 75 && g > 38 && b > 20 && r > g && r > b &&
                    abs(r - g) > 12 && cb in 77.0..127.0 && cr in 133.0..173.0
                if (isSkin) {
                    skinMask[y * gw + x] = true
                    skinCount++
                }
            }
        }
        // Connected-component clustering on skin pixels to locate distinct people (left/center/right!)
        if (skinCount >= 6) {
            val visited = BooleanArray(gw * gh)
            val clusters = mutableListOf<IntArray>() // [minX, minY, maxX, maxY, count]
            val queue = IntArray(gw * gh)
            for (y in 0 until gh) {
                for (x in 0 until gw) {
                    val startIdx = y * gw + x
                    if (!skinMask[startIdx] || visited[startIdx]) continue
                    var head = 0
                    var tail = 0
                    queue[tail++] = startIdx
                    visited[startIdx] = true
                    var minX = x; var maxX = x; var minY = y; var maxY = y; var cnt = 0
                    while (head < tail) {
                        val cur = queue[head++]
                        val cx = cur % gw
                        val cy = cur / gw
                        cnt++
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy
                        for (dy in -2..2) {
                            val ny = cy + dy
                            if (ny !in 0 until gh) continue
                            for (dx in -2..2) {
                                val nx = cx + dx
                                if (nx !in 0 until gw) continue
                                val ni = ny * gw + nx
                                if (skinMask[ni] && !visited[ni]) {
                                    visited[ni] = true
                                    queue[tail++] = ni
                                }
                            }
                        }
                    }
                    if (cnt >= 5) clusters += intArrayOf(minX, minY, maxX, maxY, cnt)
                }
            }
            clusters.sortedByDescending { it[4] }.take(4).forEachIndexed { idx, cl ->
                // Expand face/skin cluster downward/outward to capture head + torso naturally
                val cx = (cl[0] + cl[2]) / 2f
                val cy = (cl[1] + cl[3]) / 2f
                val faceW = (cl[2] - cl[0] + 1).coerceAtLeast(4)
                val faceH = (cl[3] - cl[1] + 1).coerceAtLeast(4)
                val x1 = ((cl[0] - faceW * 1.1f) * 1000f / gw).roundToInt().coerceIn(20, 920)
                val y1 = ((cl[1] - faceH * 0.7f) * 1000f / gh).roundToInt().coerceIn(20, 920)
                val x2 = ((cl[2] + faceW * 1.1f) * 1000f / gw).roundToInt().coerceIn(x1 + 80, 980)
                val y2 = ((cl[3] + faceH * 3.0f) * 1000f / gh).roundToInt().coerceIn(y1 + 100, 980)
                val zone = describeZone((cx * 1000f / gw).toInt(), (cy * 1000f / gh).toInt())
                val color = dominantColorNameInGrid(pixels, gw, gh, cl[0], cl[1], cl[2], (cl[3] + faceH * 2).coerceAtMost(gh - 1))
                out += SpatialRegion(
                    id = "P${idx + 1}",
                    zone = zone,
                    kind = "人物/人像候选",
                    box = intArrayOf(x1, y1, x2, y2),
                    colorDesc = color,
                    score = cl[4].toFloat(),
                )
            }
        }

        // 2. High-edge-energy foreground object cluster (catches products, pets, cars, text cards, etc.)
        var bestCellScore = 0f
        var bestGx = 1
        var bestGy = 1
        for (gy in 0..2) {
            for (gx in 0..2) {
                val x0 = gx * gw / 3
                val x1 = (gx + 1) * gw / 3
                val y0 = gy * gh / 3
                val y1 = (gy + 1) * gh / 3
                var edgeSum = 0f
                var n = 0
                for (y in (y0 + 1) until (y1 - 1)) {
                    for (x in (x0 + 1) until (x1 - 1)) {
                        val c = pixels[y * gw + x]
                        val r = pixels[y * gw + x + 1]
                        val d = pixels[(y + 1) * gw + x]
                        val diff = abs(Color.red(c) - Color.red(r)) + abs(Color.green(c) - Color.green(d))
                        edgeSum += diff
                        n++
                    }
                }
                val mean = if (n > 0) edgeSum / n else 0f
                if (mean > bestCellScore) {
                    bestCellScore = mean
                    bestGx = gx
                    bestGy = gy
                }
            }
        }
        val bx1 = (bestGx * 300 + 30).coerceIn(20, 680)
        val by1 = (bestGy * 300 + 30).coerceIn(20, 680)
        val bx2 = (bx1 + 380).coerceIn(bx1 + 120, 980)
        val by2 = (by1 + 380).coerceIn(by1 + 120, 980)
        val fgColor = dominantColorNameInGrid(pixels, gw, gh, bestGx * gw / 3, bestGy * gh / 3, (bestGx + 1) * gw / 3 - 1, (bestGy + 1) * gh / 3 - 1)
        out += SpatialRegion(
            id = "S1",
            zone = describeZone((bx1 + bx2) / 2, (by1 + by2) / 2),
            kind = "高细节前景主体",
            box = intArrayOf(bx1, by1, bx2, by2),
            colorDesc = fgColor,
            score = bestCellScore,
        )
        return out
    }

    /**
     * Pure-text-model fallback subject selector for visual cropping when NO Vision LLM is configured:
     * Feeds on-device detected portrait/foreground candidate boxes + OCR boxes into the user's active
     * text model so even a pure text model can choose the exact target region!
     */
    suspend fun selectCropBoxViaTextModel(bmp: Bitmap, task: String): IntArray? = withContext(Dispatchers.IO) {
        // First try bundled 100% on-device Neural Face + Multi-Object Detector for true pixel-accurate portrait/subject boxes!
        val neuralBox = runCatching {
            ai.sol.next.vision.SolOnDeviceVisionCortex.detectBestPortraitOrSubjectBox(bmp, task)
        }.getOrNull()
        val regions = detectCandidateSubjectRegions(bmp)
        val ocrBoxes = runCatching { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 1280).first }.getOrDefault(emptyList())
        if (neuralBox != null && !app.hasConfiguredModelApi()) {
            return@withContext neuralBox
        }
        if (neuralBox == null && regions.isEmpty() && ocrBoxes.isEmpty()) return@withContext null

        // If user mentions left/center/right and we detected portrait candidates, rank immediately or ask text LLM
        if (!app.hasConfiguredModelApi()) {
            return@withContext pickRegionHeuristically(regions, task)
        }
        val prompt = buildString {
            appendLine("用户正在看手机画面，请求裁切截图：「$task」")
            if (neuralBox != null) {
                appendLine("端侧神经网络直接定位到的最优主体/人像框：[${neuralBox.joinToString(",")}]")
            }
            appendLine("以下是端侧实时检测到的画面候选人物/前景区域（坐标范围 0..1000）：")
            regions.forEach { r ->
                appendLine("- ${r.id} (${r.kind}, 位置=${r.zone}, 主色调=${r.colorDesc}) box=[${r.box[0]},${r.box[1]},${r.box[2]},${r.box[3]}]")
            }
            if (ocrBoxes.isNotEmpty()) {
                appendLine("画面文字锚点：")
                ocrBoxes.take(12).forEach { b ->
                    appendLine("- \"${b.text.take(36)}\" box=[${b.leftNorm},${b.topNorm},${b.rightNorm},${b.bottomNorm}]")
                }
            }
            appendLine("请根据用户描述（方位/人物/物体），输出最精准的裁切框 JSON，格式严格为：{\"box\":[x1,y1,x2,y2]}")
        }
        val llmBox = runCatching {
            val comp = app.mesh.streamChat(
                modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                messages = listOf(ai.sol.next.core.net.SolMeshClient.ChatMessage("user", prompt)),
                reasoningEffort = "low",
            )
            parseBoxJson(comp.text)
        }.getOrNull()
        llmBox ?: neuralBox ?: pickRegionHeuristically(regions, task)
    }

    private fun pickRegionHeuristically(regions: List<SpatialRegion>, task: String): IntArray? {
        if (regions.isEmpty()) return null
        val t = task.lowercase(Locale.ROOT)
        val portraits = regions.filter { it.id.startsWith("P") }
        val pool = if (portraits.isNotEmpty() && Regex("(人|男|女|哥|姐|主播|小孩|老人|胖|瘦|帅|美女|face|person|man|woman)").containsMatchIn(t)) {
            portraits
        } else {
            regions
        }
        return when {
            t.contains("左") || t.contains("left") -> pool.minByOrNull { (it.box[0] + it.box[2]) / 2 }?.box
            t.contains("右") || t.contains("right") -> pool.maxByOrNull { (it.box[0] + it.box[2]) / 2 }?.box
            t.contains("上") || t.contains("top") -> pool.minByOrNull { (it.box[1] + it.box[3]) / 2 }?.box
            t.contains("下") || t.contains("bottom") -> pool.maxByOrNull { (it.box[1] + it.box[3]) / 2 }?.box
            t.contains("中") || t.contains("center") || t.contains("middle") ->
                pool.minByOrNull { abs((it.box[0] + it.box[2]) / 2 - 500) + abs((it.box[1] + it.box[3]) / 2 - 500) }?.box
            else -> pool.first().box
        }
    }

    private fun analyzeOnDeviceSpatialStructure(bmp: Bitmap): String {
        val regions = detectCandidateSubjectRegions(bmp)
        val gw = 36
        val gh = 48
        val small = Bitmap.createScaledBitmap(bmp, gw, gh, true)
        val pixels = IntArray(gw * gh)
        small.getPixels(pixels, 0, gw, 0, 0, gw, gh)
        if (small !== bmp && !small.isRecycled) small.recycle()

        var lumaSum = 0.0
        for (c in pixels) {
            lumaSum += 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
        }
        val avgLuma = (lumaSum / pixels.size.coerceAtLeast(1)).roundToInt()
        val tone = when {
            avgLuma < 65 -> "偏暗/夜景或深色界面"
            avgLuma > 195 -> "明亮/浅色或文档界面"
            else -> "中等明度实拍或常规彩色画面"
        }

        val gridSummary = buildString {
            val rowNames = arrayOf("上部", "中部", "下部")
            val colNames = arrayOf("左", "中", "右")
            for (gy in 0..2) {
                val parts = (0..2).map { gx ->
                    val col = dominantColorNameInGrid(
                        pixels, gw, gh,
                        gx * gw / 3, gy * gh / 3,
                        (gx + 1) * gw / 3 - 1, (gy + 1) * gh / 3 - 1,
                    )
                    "${colNames[gx]}:$col"
                }
                append("${rowNames[gy]}(${parts.joinToString(",")})")
                if (gy < 2) append("；")
            }
        }

        return buildString {
            appendLine("- 画面明度：$tone（均值 $avgLuma/255）")
            appendLine("- 3×3 空间色调分布：$gridSummary")
            if (regions.isNotEmpty()) {
                appendLine("- 候选主体/人物区域（0..1000 归一化框）：")
                regions.forEach { r ->
                    appendLine("  * ${r.id} ${r.kind}（${r.zone}，主色=${r.colorDesc}）box=[${r.box[0]},${r.box[1]},${r.box[2]},${r.box[3]}]")
                }
            }
        }.trimEnd()
    }

    private fun summarizeFrameSalienceShort(bmp: Bitmap): String {
        val regions = detectCandidateSubjectRegions(bmp)
        val portraits = regions.filter { it.id.startsWith("P") }
        return if (portraits.isNotEmpty()) {
            "检测到 ${portraits.size} 处人物候选(${portraits.joinToString("/") { "${it.zone}${it.colorDesc}" }})"
        } else {
            val fg = regions.firstOrNull()
            if (fg != null) "前景焦点=${fg.zone}(${fg.colorDesc})" else ""
        }
    }

    // ── Domain-Aware On-Device Encoders for Pure Text Models (Game / Douyin / Video Temporal) ──

    private fun extractPkgFromQuestionOrForeground(userQuestion: String): String {
        val m = Regex("""pkg=([a-zA-Z0-9._]+)""").find(userQuestion)
        if (m != null) return m.groupValues[1].trim()
        return SolOsAccessibilityService.foregroundPkg.value.trim()
    }

    private fun isShortVideoDomain(pkg: String, userQuestion: String): Boolean {
        val p = pkg.lowercase(Locale.ROOT)
        if (p in SHORT_VIDEO_PACKAGES) return true
        return Regex(
            """(抖音|快手|小红书|b站|哔哩哔哩|短视频|点赞|取消赞|双击点赞|收藏这个|评论这个|发评论|关注作者|关注博主|刷视频|刷抖音|下一个视频|上滑|douyin|tiktok|kuaishou|bilibili)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(userQuestion)
    }

    private fun isGameDomain(pkg: String, userQuestion: String, width: Int, height: Int): Boolean {
        val p = pkg.lowercase(Locale.ROOT)
        if (GAME_PKG_SUBSTRINGS.any { it in p }) return true
        if (width > 0 && height > 0 && width > height * 1.15f) return true
        return Regex(
            """(游戏|小游戏|小程序|代玩|帮我玩|打一局|玩一局|通关|闯关|过关|放技能|大招|攻击|普攻|摇杆|移动|走位|卡牌|出牌|消消乐|合成|棋盘|棋子|跳一跳|跑酷|塔防|2048|抽卡|连点|挂机|battle|minigame|play\s+game)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(userQuestion)
    }

    /**
     * 🎮 Game Visual-Spatial 6×4 Hotspot Encoder (100% on-device, <10ms):
     * Detects high-contrast / vibrant / button-like interactive hotspots across a 6×4 grid
     * (excluding uniform background), returning exact normalized `(x, y)` centers & `[x1,y1,x2,y2]` boxes in `0..999`.
     */
    private fun analyzeGameVisualSpatialHotspots(bmp: Bitmap, ocrBoxes: List<OcrBox>): String {
        val gw = 96
        val gh = 64
        val small = Bitmap.createScaledBitmap(bmp, gw, gh, true)
        val pixels = IntArray(gw * gh)
        small.getPixels(pixels, 0, gw, 0, 0, gw, gh)
        if (small !== bmp && !small.isRecycled) small.recycle()

        val cols = 6
        val rows = 4
        val cellW = gw / cols
        val cellH = gh / rows
        val cells = mutableListOf<GameHotspot>()
        var edgeTotal = 0f

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val x0 = c * cellW
                val y0 = r * cellH
                val x1 = ((c + 1) * cellW).coerceAtMost(gw)
                val y1 = ((r + 1) * cellH).coerceAtMost(gh)
                var edgeSum = 0f
                var satSum = 0f
                var count = 0
                for (y in (y0 + 1) until (y1 - 1)) {
                    for (x in (x0 + 1) until (x1 - 1)) {
                        val cur = pixels[y * gw + x]
                        val right = pixels[y * gw + x + 1]
                        val down = pixels[(y + 1) * gw + x]
                        val cr = Color.red(cur); val cg = Color.green(cur); val cb = Color.blue(cur)
                        val diff = abs(cr - Color.red(right)) + abs(cg - Color.green(right)) + abs(cb - Color.blue(right)) +
                            abs(cr - Color.red(down)) + abs(cg - Color.green(down)) + abs(cb - Color.blue(down))
                        edgeSum += diff / 6f
                        satSum += (max(cr, max(cg, cb)) - min(cr, min(cg, cb))).toFloat()
                        count++
                    }
                }
                val meanEdge = if (count > 0) edgeSum / count else 0f
                val meanSat = if (count > 0) satSum / count else 0f
                edgeTotal += meanEdge

                val nx1 = (c * 1000 / cols).coerceIn(0, 999)
                val ny1 = (r * 1000 / rows).coerceIn(0, 999)
                val nx2 = ((c + 1) * 1000 / cols - 1).coerceIn(nx1 + 10, 999)
                val ny2 = ((r + 1) * 1000 / rows - 1).coerceIn(ny1 + 10, 999)
                val cx = (nx1 + nx2) / 2
                val cy = (ny1 + ny2) / 2
                val roleHint = when {
                    cy < 220 -> "顶部HUD(血量/分数/金币/暂停)"
                    cx < 330 && cy >= 620 -> "左下摇杆/方向控制区"
                    cx > 660 && cy >= 620 -> "右下技能/攻击/主操作按钮区"
                    cy >= 750 -> "底部手牌/道具/快捷栏"
                    else -> "中央主战场/棋盘/目标区"
                }
                val colName = dominantColorNameInGrid(pixels, gw, gh, x0, y0, x1 - 1, y1 - 1)
                cells += GameHotspot(
                    cx = cx,
                    cy = cy,
                    x1 = nx1,
                    y1 = ny1,
                    x2 = nx2,
                    y2 = ny2,
                    roleHint = roleHint,
                    colorDesc = colName,
                    contrastScore = meanEdge,
                    vibrancyScore = meanSat,
                )
            }
        }

        val meanAllEdge = edgeTotal / cells.size.coerceAtLeast(1)
        val ranked = cells
            .filter { it.contrastScore >= meanAllEdge * 0.72f || it.vibrancyScore >= 65f }
            .sortedByDescending { it.contrastScore * 1.35f + it.vibrancyScore * 0.55f }
            .take(10)

        return buildString {
            appendLine("【🎮 游戏视觉空间与交互热区坐标 (6×4 网格 · 0..999 归一化，离线零VLM可用)】")
            if (ranked.isEmpty()) {
                appendLine("- 画面色彩较均匀（可能处于加载/过场界面），可尝试轻点中央 (500,500) 或右下 (850,820)。")
            } else {
                ranked.forEachIndexed { i, h ->
                    val nearOcr = ocrBoxes.firstOrNull {
                        it.xNorm in (h.x1 - 40)..(h.x2 + 40) && it.yNorm in (h.y1 - 40)..(h.y2 + 40)
                    }?.text?.trim()?.take(16).orEmpty()
                    val ocrTag = if (nearOcr.isNotBlank()) " · 文字=\"$nearOcr\"" else ""
                    appendLine("- H${i + 1} [${h.roleHint}] center=(${h.cx},${h.cy}) box=[${h.x1},${h.y1},${h.x2},${h.y2}] 色调=${h.colorDesc} 对比度=${h.contrastScore.roundToInt()} 鲜艳度=${h.vibrancyScore.roundToInt()}$ocrTag")
                }
            }
            if (bmp.width > bmp.height) {
                appendLine("- 横屏手游常用锚点参考：左摇杆中心(165,780) | 普攻(895,820) | 技能1(765,860) | 技能2(805,705) | 大招(905,635)")
            }
        }.trimEnd()
    }

    /**
     * Lightweight 32×32 luma thumbnail diff against previous frame (<3ms) to surface motion delta hotspots.
     */
    private fun computeRollingMotionDeltaBlock(bmp: Bitmap): String {
        val cur = extractLumaGrid32(bmp)
        val now = SystemClock.elapsedRealtime()
        val prev: IntArray?
        val elapsedMs: Long
        synchronized(motionLock) {
            prev = if (now - prevFrameTsMs <= 15_000L) prevFrameLuma32 else null
            elapsedMs = now - prevFrameTsMs
            prevFrameLuma32 = cur
            prevFrameTsMs = now
        }
        if (prev == null || prev.size != cur.size) return ""
        val hotspots = computeMotionHotspots32(prev, cur)
        if (hotspots.isEmpty()) {
            return "【🔥 帧间动态检测（间隔 ${elapsedMs}ms）】画面相对静止（未检测到明显动画/目标移动）"
        }
        return buildString {
            appendLine("【🔥 帧间动态检测（间隔 ${elapsedMs}ms · 画面动态变化最剧烈区域）】")
            hotspots.forEach { (cx, cy, delta, zone) ->
                appendLine("- [🔥 画面动态变化最剧烈区域 @ ($cx,$cy)] 位置=$zone 变化强度=$delta（可能为新亮起按钮/敌人移动/特效落点）")
            }
        }.trimEnd()
    }

    private fun extractLumaGrid32(bmp: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(bmp, 32, 32, true)
        val px = IntArray(32 * 32)
        small.getPixels(px, 0, 32, 0, 0, 32, 32)
        if (small !== bmp && !small.isRecycled) small.recycle()
        return IntArray(px.size) { i ->
            val c = px[i]
            (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100
        }
    }

    private fun computeMotionHotspots32(prev: IntArray, cur: IntArray): List<MotionHotspot> {
        // Aggregate 32x32 into 4x4 = 16 coarse blocks (each 8x8 pixels)
        val blocks = mutableListOf<MotionHotspot>()
        for (by in 0 until 4) {
            for (bx in 0 until 4) {
                var sum = 0
                for (dy in 0 until 8) {
                    val y = by * 8 + dy
                    for (dx in 0 until 8) {
                        val x = bx * 8 + dx
                        val idx = y * 32 + x
                        sum += abs(cur[idx] - prev[idx])
                    }
                }
                val meanDelta = sum / 64
                if (meanDelta >= 12) {
                    val cx = bx * 250 + 125
                    val cy = by * 250 + 125
                    blocks += MotionHotspot(cx, cy, meanDelta, describeZone(cx, cy))
                }
            }
        }
        return blocks.sortedByDescending { it.delta }.take(3)
    }

    private data class MotionHotspot(
        val cx: Int,
        val cy: Int,
        val delta: Int,
        val zone: String,
    )

    /**
     * 🎵 Douyin / Short-Video Structured OCR + Right-Rail Pixel State (Red Heart / Gold Star) + Exact Interactive Coords Encoder.
     */
    private fun analyzeShortVideoInteractiveState(
        bmp: Bitmap,
        ocrBoxes: List<OcrBox>,
        fgPkg: String,
    ): String {
        val w = bmp.width
        val h = bmp.height
        val authorBoxes = ocrBoxes.filter { it.text.trim().startsWith("@") && it.xNorm < 760 }
        val author = authorBoxes.firstOrNull()?.text?.trim().orEmpty()

        val commentDrawerOpen = ocrBoxes.any { b ->
            val t = b.text.trim()
            (b.yNorm in 220..480 && (t.contains("条评论") || t == "评论" || t.endsWith("评论"))) ||
                (b.yNorm >= 860 && (t.contains("善语结善缘") || t.contains("有爱评论") || t.contains("说点什么") || t.contains("发条评论")))
        }

        val rightRailBoxes = ocrBoxes
            .filter { it.xNorm >= 810 && it.yNorm in 360..890 }
            .sortedBy { it.yNorm }

        val captionBoxes = ocrBoxes
            .filter { !commentDrawerOpen && it.xNorm < 810 && it.yNorm in 660..935 && !it.text.trim().startsWith("@") }
            .sortedBy { it.yNorm }
        val captionText = captionBoxes.joinToString(" ") { it.text.trim() }.take(260)
        val hashtags = Regex("""#[^\s#]{1,22}""").findAll(captionText).map { it.value }.distinct().toList()

        val subtitleBoxes = ocrBoxes
            .filter { !commentDrawerOpen && it.xNorm in 60..830 && it.yNorm in 180..720 && !it.text.trim().startsWith("@") }
            .sortedBy { it.yNorm }
        val subtitlesText = subtitleBoxes.joinToString(" / ") { it.text.trim() }.take(240)

        // Pixel color sampling along the right interaction rail (x ≈ 880..960) for Red Heart & Gold Star state!
        val likeIconY = rightRailBoxes.firstOrNull { it.yNorm in 470..640 }?.let { (it.yNorm - 35).coerceIn(430, 620) } ?: 535
        val commentIconY = rightRailBoxes.firstOrNull { it.yNorm in 590..730 && abs(it.yNorm - (likeIconY + 35)) > 45 }?.let { (it.yNorm - 30).coerceIn(560, 720) } ?: 635
        val favIconY = rightRailBoxes.firstOrNull { it.yNorm in 680..810 && abs(it.yNorm - (commentIconY + 30)) > 45 }?.let { (it.yNorm - 30).coerceIn(660, 800) } ?: 730
        val shareIconY = rightRailBoxes.firstOrNull { it.yNorm in 770..890 && abs(it.yNorm - (favIconY + 30)) > 45 }?.let { (it.yNorm - 30).coerceIn(760, 870) } ?: 820
        val followIconY = (likeIconY - 95).coerceIn(380, 480)

        val isLiked = !commentDrawerOpen && detectVibrantColorInNormBand(
            bmp = bmp,
            x1Norm = 875,
            y1Norm = (likeIconY - 48).coerceIn(410, 600),
            x2Norm = 970,
            y2Norm = (likeIconY + 42).coerceIn(450, 660),
        ) { r, g, b ->
            // Douyin / Kuaishou / RedNote red/rose heart pixel signature
            r >= 185 && (r - g) >= 65 && (r - b) >= 40 && g <= 130
        }
        val isFavorited = !commentDrawerOpen && detectVibrantColorInNormBand(
            bmp = bmp,
            x1Norm = 875,
            y1Norm = (favIconY - 48).coerceIn(610, 790),
            x2Norm = 970,
            y2Norm = (favIconY + 42).coerceIn(660, 845),
        ) { r, g, b ->
            // Douyin / XHS gold/amber star pixel signature
            r >= 195 && g >= 145 && b <= 115 && (r - b) >= 85 && abs(r - g) <= 95
        }

        val appTitle = when {
            fgPkg.contains("aweme") -> "抖音"
            fgPkg.contains("gifmaker") || fgPkg.contains("kuaishou") -> "快手"
            fgPkg.contains("xhs") -> "小红书"
            fgPkg.contains("bili") -> "B站"
            else -> "短视频"
        }

        return buildString {
            appendLine("【🎵 ${appTitle}结构化画面与像素交互状态（端侧零VLM精确识别）】")
            if (author.isNotBlank()) appendLine("- 作者：$author")
            if (captionText.isNotBlank()) appendLine("- 视频文案：$captionText")
            if (hashtags.isNotEmpty()) appendLine("- 话题标签：${hashtags.joinToString(" ")}")
            if (subtitlesText.isNotBlank()) appendLine("- 画面内嵌字幕/标题：$subtitlesText")
            if (rightRailBoxes.isNotEmpty()) {
                val stats = rightRailBoxes.joinToString(" | ") { "\"${it.text.trim()}\" @ (${it.xNorm},${it.yNorm})" }
                appendLine("- 右侧互动栏数据：$stats")
            }
            if (commentDrawerOpen) {
                val comments = ocrBoxes
                    .filter { it.yNorm in 360..890 && it.text.trim().length >= 2 }
                    .sortedBy { it.yNorm }
                    .take(10)
                    .joinToString(" | ") { "\"${it.text.trim().take(36)}\" @ (${it.xNorm},${it.yNorm})" }
                appendLine("- [💬 评论区抽屉已打开] 评论区可见内容：$comments")
                appendLine("- [🎵 评论区精确坐标 (0..999)] 评论输入框 ui_click(x=420, y=955) | 关闭评论区点击上方视频区 ui_click(x=500, y=150)")
            } else {
                appendLine("- 当前互动状态：${if (isLiked) "[❤️ 已赞]" else "[🤍 未赞]"} · ${if (isFavorited) "[⭐ 已收藏]" else "[☆ 未收藏]"}（基于右侧栏像素采样 ${w}×${h}）")
                appendLine("【🎵 抖音/短视频精确交互坐标 (0..999)】")
                appendLine("- 点赞：ui_click(x=922, y=$likeIconY) 或 双击画面 ui_gesture(kind=\"double_tap\", x1=500, y1=480)（当前：${if (isLiked) "已赞，切勿重复点成取消赞" else "未赞"}）")
                appendLine("- 评论：ui_click(x=922, y=$commentIconY)")
                appendLine("- 收藏：ui_click(x=922, y=$favIconY)（当前：${if (isFavorited) "已收藏" else "未收藏"}）")
                appendLine("- 分享：ui_click(x=922, y=$shareIconY)")
                appendLine("- 关注作者(+号)：ui_click(x=922, y=$followIconY)")
                appendLine("- 上滑切下一个视频：ui_scroll(direction=\"down\") 或 ui_gesture(kind=\"swipe\", x1=500, y1=780, x2=500, y2=220) | 下滑回上一个视频：ui_scroll(direction=\"up\") 或 ui_gesture(kind=\"swipe\", x1=500, y1=260, x2=500, y2=780) | 暂停/播放：ui_click(x=500, y=480)")
            }
        }.trimEnd()
    }

    private fun detectVibrantColorInNormBand(
        bmp: Bitmap,
        x1Norm: Int,
        y1Norm: Int,
        x2Norm: Int,
        y2Norm: Int,
        predicate: (r: Int, g: Int, b: Int) -> Boolean,
    ): Boolean {
        val w = bmp.width
        val h = bmp.height
        val x1 = (x1Norm * w / 1000).coerceIn(0, w - 1)
        val y1 = (y1Norm * h / 1000).coerceIn(0, h - 1)
        val x2 = (x2Norm * w / 1000).coerceIn(x1 + 1, w)
        val y2 = (y2Norm * h / 1000).coerceIn(y1 + 1, h)
        val stepX = ((x2 - x1) / 18).coerceAtLeast(1)
        val stepY = ((y2 - y1) / 22).coerceAtLeast(1)
        var hits = 0
        var total = 0
        var y = y1
        while (y < y2) {
            var x = x1
            while (x < x2) {
                val c = bmp.getPixel(x, y)
                if (predicate(Color.red(c), Color.green(c), Color.blue(c))) hits++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && hits >= 5 && (hits.toFloat() / total) >= 0.015f
    }

    /**
     * 🎬 Video Temporal Motion & Deduplicated Subtitle Diff Encoder:
     * Computes consecutive frame-to-frame motion energy & scene cuts + chronological subtitle progression.
     */
    private fun buildTemporalMotionAndSubtitleDiff(
        frames: List<Pair<Long, Bitmap>>,
        frameDetails: List<Triple<Long, List<String>, String>>,
    ): String {
        if (frames.size < 2) return ""
        val lumaGrids = frames.map { (_, b) -> extractLumaGrid32(b) }
        val motionLines = mutableListOf<String>()
        for (i in 1 until lumaGrids.size) {
            val prev = lumaGrids[i - 1]
            val cur = lumaGrids[i]
            var totalDiff = 0
            for (k in cur.indices) totalDiff += abs(cur[k] - prev[k])
            val meanDiff = totalDiff / cur.size.coerceAtLeast(1)
            val label = when {
                meanDiff >= 42 -> "画面剧烈切换/转场"
                meanDiff >= 18 -> "人物或镜头明显移动"
                meanDiff >= 8 -> "局部轻微动作变化"
                else -> "静态讲解/定格画面"
            }
            val hot = computeMotionHotspots32(prev, cur).firstOrNull()
            val focusNote = if (hot != null) "，动态中心=${hot.zone}@(${hot.cx},${hot.cy})" else ""
            motionLines += "- [${formatTimestamp(frames[i - 1].first)}→${formatTimestamp(frames[i].first)}] $label（运动能量=$meanDiff$focusNote）"
        }

        val seenSubs = LinkedHashSet<String>()
        val chronologicalSubs = mutableListOf<String>()
        for ((tsMs, ocrLines, _) in frameDetails) {
            val freshLines = ocrLines.filter { line ->
                val norm = line.trim().lowercase(Locale.ROOT)
                norm.length >= 2 && seenSubs.add(norm)
            }
            if (freshLines.isNotEmpty()) {
                chronologicalSubs += "- [${formatTimestamp(tsMs)}] 新增文字/字幕：${freshLines.joinToString(" / ").take(200)}"
            }
        }

        return buildString {
            appendLine("【🎬 视频时序动态能量与转场变化】")
            motionLines.forEach { appendLine(it) }
            if (chronologicalSubs.isNotEmpty()) {
                appendLine("【📜 按时间顺序去重后的新出现字幕/台词轨迹】")
                chronologicalSubs.forEach { appendLine(it) }
            }
        }.trimEnd()
    }

    /**
     * Resolves an independent Vision-capable sidecar route (never recursing into the active pure-text model!).
     * Strictly isolates ¥5.00 charity quota & local endpoints: NEVER silently spends saved user BYOK/CC-Switch
     * vision keys when ¥5.00 public-welfare quota is selected (uses on-device OCR/Vision Cortex or primary charity
     * route only if vision-capable).
     */
    private fun resolveVisionSidecar(): VisionSidecarRoute? {
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = app.settings.activeModelProfileId.value.trim()
        val primaryModel = (primary?.model?.takeIf { it.isNotBlank() } ?: app.settings.customModelId.value)
            .trim()
            .lowercase(Locale.ROOT)
        fun isCapableVisionModel(m: String, baseUrl: String): Boolean {
            if (m.isBlank()) return false
            if (ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownTextOnlyModel(m, baseUrl)) return false
            return ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownVisionModel(m, baseUrl)
        }

        val isCharityActive = activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_PRO ||
            cfg.isBuiltInCharity ||
            primary?.isBuiltInCharity == true

        if (isCharityActive) {
            // NEVER spend saved user BYOK/CC-Switch vision keys when ¥5.00 charity quota is active!
            val p = primary ?: return null
            val base = p.baseUrl.trim().trimEnd('/')
            val key = p.apiKey.trim()
            val model = p.model.trim()
            if (base.isBlank() || SolCcSwitchStore.isPlaceholderEndpoint(base) || key.isBlank()) return null
            if (p.isBuiltInCharity && !app.hasBuiltInCharityQuotaAvailable()) return null
            if (isCapableVisionModel(model, base) && app.mesh.isNativeVisionSupported(model, base)) {
                return VisionSidecarRoute(
                    baseUrl = base,
                    apiKey = key,
                    model = model,
                    protocol = p.protocol,
                    isBuiltInCharity = p.isBuiltInCharity,
                )
            }
            return null
        }

        val isLocalOnly = primary?.allowKeylessLocal == true || cfg.allowKeylessLocal
        // ONLY honor an explicitly selected CC-Switch vision profile — NEVER silently iterate arbitrary other profiles!
        val explicitVisionProfile = app.ccSwitch.activeVisionProfile() ?: return null
        val base = explicitVisionProfile.baseUrl.trim().trimEnd('/')
        val key = explicitVisionProfile.apiKey.trim()
        if (base.isBlank() || SolCcSwitchStore.isPlaceholderEndpoint(base)) return null
        val isLocalCandidate = SolCcSwitchStore.isLocalEndpoint(base)
        if (isLocalOnly && !isLocalCandidate) return null
        if (key.isBlank() && !isLocalCandidate) return null
        val m = explicitVisionProfile.visionModel.trim().ifBlank { explicitVisionProfile.chatModel.trim() }
        if (isCapableVisionModel(m, base) && m.lowercase(Locale.ROOT) != primaryModel) {
            return VisionSidecarRoute(baseUrl = base, apiKey = key, model = m, protocol = explicitVisionProfile.protocol)
        }
        return null
    }

    private suspend fun queryVisionSidecarDenseCaption(
        imageBase64: String,
        mime: String,
        userQuestion: String,
    ): String? {
        val route = resolveVisionSidecar() ?: return null
        val prompt = buildString {
            appendLine("你正在担任纯文本大模型的「高精度视觉眼睛（Omni-Bridge）」。请用结构化中文极度详尽且客观地解析这张图像，绝不遗漏细节：")
            appendLine("1. 场景与主体：整体环境、画面类型、核心事件。")
            appendLine("2. 人物与物体清单（带 0..1000 归一化方位框 [x1,y1,x2,y2]）：每个人的性别/体型（如胖瘦高矮）/衣着颜色/发型/表情/姿势/手持物，以及关键物品。")
            appendLine("3. 画面内可见文字/字幕/价格/标题/UI控件。")
            if (userQuestion.isNotBlank()) {
                appendLine("4. 重点回答用户关注点：「${userQuestion.take(240)}」")
            }
        }

        val protoLow = route.protocol.trim().lowercase(Locale.ROOT)
        val urlLow = route.baseUrl.trim().lowercase(Locale.ROOT)
        val mLower = route.model.trim().lowercase(Locale.ROOT)
        val wireThinking = ai.sol.next.core.v2.SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = route.baseUrl,
            model = route.model,
            userThinkingIntensity = "minimal",
            protocol = route.protocol,
        )
        val isOpenAiReasoning = wireThinking.useMaxCompletionTokens ||
            mLower.startsWith("o1") || mLower.startsWith("o3") || mLower.startsWith("o4") ||
            mLower.contains("/o1") || mLower.contains("/o3") || mLower.contains("/o4") ||
            mLower.contains("gpt-5")
        val isReasoningModel = isOpenAiReasoning ||
            wireThinking.family == ai.sol.next.core.v2.SolAnyModelMasterEngine.ModelFamily.OPENAI_RESPONSES ||
            mLower.contains("reasoner") || mLower.contains("deepseek-r1") ||
            mLower.contains("qwq") || mLower.contains("thinking") || mLower.contains("z1")
        val effectiveMaxTokens = if (isReasoningModel) 2048 else 1024

        val isGeminiNative = protoLow == "gemini" ||
            (urlLow.contains("generativelanguage.googleapis.com") && !urlLow.contains("/openai"))
        if (isGeminiNative) {
            val cleanBase = route.baseUrl.trim().trimEnd('/').removeSuffix("/v1").removeSuffix("/v1beta")
            val version = if (urlLow.contains("/v1/") || urlLow.endsWith("/v1")) "v1" else "v1beta"
            val encodedModel = Uri.encode(route.model.removePrefix("models/"))
            val body = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", prompt) })
                            add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", mime)
                                    put("data", imageBase64)
                                })
                            })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("temperature", 0.1)
                    put("maxOutputTokens", effectiveMaxTokens)
                    if (!mLower.contains("gemini-1.") && !mLower.contains("gemini-2.0-flash-lite") &&
                        (mLower.contains("gemini-2.5") || mLower.contains("gemini-3") || mLower.contains("flash") || mLower.contains("pro"))
                    ) {
                        val budget = if (mLower.contains("pro") && !mLower.contains("flash")) 128 else 0
                        put("thinkingConfig", buildJsonObject { put("thinkingBudget", budget) })
                    }
                })
            }.toString()
            return runCatching {
                val req = Request.Builder()
                    .url("$cleanBase/$version/models/$encodedModel:generateContent")
                    .apply { if (route.apiKey.isNotBlank()) header("x-goog-api-key", route.apiKey) }
                    .header("Content-Type", "application/json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string().orEmpty()
                    val parts = json.parseToJsonElement(raw).jsonObject["candidates"]?.jsonArray
                        ?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                    parts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                        ?.joinToString("")
                        ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim() }
                        ?.takeIf { it.isNotBlank() }
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        }

        val wire = SolProviderGateway.resolveWireProtocol(route.baseUrl, route.protocol, route.model)
        val normBase = SolProviderGateway.normalizeGatewayBaseUrl(route.baseUrl).trimEnd('/')

        if (wire == SolProviderGateway.PROTO_ANTHROPIC) {
            val body = buildJsonObject {
                put("model", route.model)
                put("max_tokens", effectiveMaxTokens)
                if (wireThinking.allowTemperature) put("temperature", 0.1)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "image")
                                put("source", buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", mime)
                                    put("data", imageBase64)
                                })
                            })
                            add(buildJsonObject { put("type", "text"); put("text", prompt) })
                        })
                    })
                })
            }.toString()
            return runCatching {
                val req = Request.Builder()
                    .url("$normBase/messages")
                    .apply {
                        if (route.apiKey.isNotBlank()) {
                            header("x-api-key", route.apiKey)
                            if (!normBase.contains("api.anthropic.com", ignoreCase = true)) {
                                header("Authorization", "Bearer ${route.apiKey}")
                            }
                        }
                    }
                    .header("anthropic-version", "2023-06-01")
                    .header("Content-Type", "application/json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string().orEmpty()
                    json.parseToJsonElement(raw).jsonObject["content"]?.jsonArray
                        ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                        ?.joinToString("")
                        ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim() }
                        ?.takeIf { it.isNotBlank() }
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        }

        if (wire == SolProviderGateway.PROTO_OPENAI_RESPONSES) {
            val body = buildJsonObject {
                put("model", route.model)
                put("max_output_tokens", effectiveMaxTokens)
                if (isReasoningModel) {
                    put("reasoning", buildJsonObject { put("effort", "low") })
                }
                put("input", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "input_text"); put("text", prompt) })
                            add(buildJsonObject { put("type", "input_image"); put("image_url", "data:$mime;base64,$imageBase64") })
                        })
                    })
                })
            }.toString()
            return runCatching {
                val req = Request.Builder()
                    .url("$normBase/responses")
                    .apply { if (route.apiKey.isNotBlank()) header("Authorization", "Bearer ${route.apiKey}") }
                    .header("Content-Type", "application/json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string().orEmpty()
                    val obj = json.parseToJsonElement(raw).jsonObject
                    val direct = obj["output_text"]?.jsonPrimitive?.contentOrNull
                        ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim() }
                    if (!direct.isNullOrBlank()) return@use direct
                    obj["output"]?.jsonArray?.flatMap { it.jsonObject["content"]?.jsonArray.orEmpty() }
                        ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                        ?.joinToString("")
                        ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim() }
                        ?.takeIf { it.isNotBlank() }
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        }

        val body = buildJsonObject {
            put("model", route.model)
            if (isOpenAiReasoning) {
                put("max_completion_tokens", effectiveMaxTokens)
            } else {
                put("max_tokens", effectiveMaxTokens)
                if (wireThinking.allowTemperature) put("temperature", 0.1)
            }
            wireThinking.openAiReasoningEffort?.let { put("reasoning_effort", it) }
            wireThinking.qwenEnableThinking?.let { put("enable_thinking", it) }
            wireThinking.ollamaThink?.let { put("think", it) }
            wireThinking.vendorThinkingType?.let { t ->
                put("thinking", buildJsonObject { put("type", t) })
            }
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", prompt) })
                                    add(
                                        buildJsonObject {
                                            put("type", "image_url")
                                            put(
                                                "image_url",
                                                buildJsonObject {
                                                    put("url", "data:$mime;base64,$imageBase64")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

        return runCatching {
            val req = Request.Builder()
                .url("$normBase/chat/completions")
                .apply { if (route.apiKey.isNotBlank()) header("Authorization", "Bearer ${route.apiKey}") }
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(jsonMedia))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val raw = resp.body?.string().orEmpty()
                val obj = json.parseToJsonElement(raw).jsonObject
                if (route.isBuiltInCharity) {
                    val usage = obj["usage"] as? JsonObject
                    val pTok = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull?.toLong() ?: 0L
                    val cTok = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull?.toLong() ?: 0L
                    if (pTok > 0L || cTok > 0L) {
                        app.settings.recordCharityUsage(pTok, cTok)
                        app.trialGateway.syncBuiltInCharityQuota(app)
                    }
                }
                val contentEl = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")
                when (contentEl) {
                    is JsonArray -> contentEl.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.joinToString("\n")
                    else -> contentEl?.jsonPrimitive?.contentOrNull
                }?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it).trim() }
                    ?.takeIf { it.isNotBlank() }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    /**
     * Hardware-accelerated video audio track extractor:
     * `MediaExtractor` -> `MediaCodec` PCM16 decode -> linear resample to 16kHz mono (capped at 35s) ->
     * `SolLocalNeuralAsr.transcribePcm16(...)` (On-device Neural ASR OR Cloud ASR!).
     */
    private fun extractAndTranscribeVideoAudio(uri: Uri): String {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(app, uri, null)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return ""
            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
            val channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val maxDecodeDurationUs = 35_000_000L // Cap at first 35s of speech for instant mobile responsiveness
            val monoRaw = ArrayList<Short>(min(sampleRate * 15, 600_000))
            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var loops = 0

            while (!sawOutputEos && loops < 1_800) {
                loops++
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(8_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val pts = extractor.sampleTime
                            if (sampleSize < 0 || pts > maxDecodeDurationUs) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 8_000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val sb = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frameCount = sb.remaining() / channels
                        for (f in 0 until frameCount) {
                            var sum = 0
                            for (ch in 0 until channels) sum += sb.get().toInt()
                            monoRaw += (sum / channels).toShort()
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true
                }
            }
            if (monoRaw.size < sampleRate / 3) return ""

            // Linear resample to 16 kHz mono for On-Device / Cloud ASR
            val pcm16k = resampleTo16k(monoRaw, sampleRate)
            // Chunk into <= 18s segments so local ASR handles longer dialogue cleanly
            val chunkSize = 16_000 * 18
            val parts = mutableListOf<String>()
            var off = 0
            while (off < pcm16k.size) {
                val end = min(pcm16k.size, off + chunkSize)
                if (end - off >= 4_000) {
                    val slice = pcm16k.copyOfRange(off, end)
                    val txt = runCatching { sharedAsr.transcribePcm16(slice) }.getOrDefault("").trim()
                    if (txt.isNotBlank()) parts += txt
                }
                off = end
            }
            return parts.joinToString(" ").trim()
        } catch (_: Throwable) {
            return ""
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun resampleTo16k(input: List<Short>, srcRate: Int): ShortArray {
        val n = input.size
        if (n == 0) return ShortArray(0)
        if (srcRate == 16_000) return ShortArray(n) { input[it] }
        val ratio = srcRate.toDouble() / 16_000.0
        val outLen = (n / ratio).toInt().coerceAtLeast(1)
        return ShortArray(outLen) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, n - 1)
            val idx1 = (idx0 + 1).coerceIn(0, n - 1)
            val frac = srcPos - idx0
            (input[idx0] * (1.0 - frac) + input[idx1] * frac).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun buildTimestampedContactSheet(frames: List<Pair<Long, Bitmap>>): Bitmap {
        val count = frames.size.coerceIn(1, 6)
        val cols = if (count <= 2) count else if (count <= 4) 2 else 3
        val rows = (count + cols - 1) / cols
        val sample = frames.first().second
        val isPortrait = sample.height >= sample.width
        val tileW = if (isPortrait) 320 else 440
        val tileH = if (isPortrait) 520 else 280
        val sheet = Bitmap.createBitmap(cols * tileW, rows * tileH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.BLACK)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 15, 23, 42) }
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f
            isFakeBoldText = true
        }
        val borderPaint = Paint().apply {
            color = Color.argb(120, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        frames.take(6).forEachIndexed { idx, (tsMs, bmp) ->
            val c = idx % cols
            val r = idx / cols
            val dst = Rect(c * tileW, r * tileH, (c + 1) * tileW, (r + 1) * tileH)
            canvas.drawBitmap(bmp, null, dst, null)
            canvas.drawRect(dst, borderPaint)
            val tag = "#${idx + 1} ${formatTimestamp(tsMs)}"
            val tw = txtPaint.measureText(tag)
            canvas.drawRoundRect(
                dst.left + 8f, dst.top + 8f,
                dst.left + 22f + tw, dst.top + 42f,
                8f, 8f, bgPaint,
            )
            canvas.drawText(tag, dst.left + 15f, dst.top + 33f, txtPaint)
        }
        return sheet
    }

    private fun computeSampleTimestampsMs(durationMs: Long, count: Int): List<Long> {
        if (durationMs <= 1_000L || count <= 1) return listOf(0L)
        val start = min(400L, durationMs / 10L)
        val end = max(start, durationMs - min(500L, durationMs / 10L))
        if (count == 1) return listOf(start)
        return (0 until count).map { i ->
            start + ((end - start) * i) / (count - 1)
        }.distinct()
    }

    private fun scaleBitmapMaxSide(src: Bitmap, maxSide: Int): Bitmap {
        val m = max(src.width, src.height)
        if (m <= maxSide) return src
        val sc = maxSide.toFloat() / m
        return Bitmap.createScaledBitmap(
            src,
            (src.width * sc).roundToInt().coerceAtLeast(32),
            (src.height * sc).roundToInt().coerceAtLeast(32),
            true,
        )
    }

    private fun encodeJpegBase64(bmp: Bitmap, quality: Int): String =
        ByteArrayOutputStream(64 * 1024).use { bos ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }

    private fun parseBoxJson(text: String): IntArray? {
        val cleaned = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(text)
        val slice = ai.sol.next.core.net.SolUniversalModelAdapter.extractFirstJsonObject(cleaned) ?: return null
        val obj = runCatching { json.parseToJsonElement(slice).jsonObject }.getOrNull() ?: return null
        val arr = obj["box"]?.jsonArray ?: return null
        if (arr.size < 4) return null
        val x1 = arr[0].jsonPrimitive.intOrNull ?: return null
        val y1 = arr[1].jsonPrimitive.intOrNull ?: return null
        val x2 = arr[2].jsonPrimitive.intOrNull ?: return null
        val y2 = arr[3].jsonPrimitive.intOrNull ?: return null
        if (x2 - x1 < 40 || y2 - y1 < 40) return null
        return intArrayOf(x1.coerceIn(0, 960), y1.coerceIn(0, 960), x2.coerceIn(40, 1000), y2.coerceIn(40, 1000))
    }

    private fun describeZone(xNorm: Int, yNorm: Int): String {
        val h = when {
            xNorm < 340 -> "左"
            xNorm > 660 -> "右"
            else -> "中"
        }
        val v = when {
            yNorm < 340 -> "上"
            yNorm > 660 -> "下"
            else -> "中"
        }
        return if (h == "中" && v == "中") "画面正中" else "${h}${v}区域"
    }

    private fun dominantColorNameInGrid(
        pixels: IntArray,
        gw: Int,
        gh: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
    ): String {
        var rSum = 0L; var gSum = 0L; var bSum = 0L; var n = 0L
        for (y in y0.coerceIn(0, gh - 1)..y1.coerceIn(0, gh - 1)) {
            for (x in x0.coerceIn(0, gw - 1)..x1.coerceIn(0, gw - 1)) {
                val c = pixels[y * gw + x]
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
                n++
            }
        }
        if (n == 0L) return "中性灰"
        val r = (rSum / n).toInt()
        val g = (gSum / n).toInt()
        val b = (bSum / n).toInt()
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val sat = maxC - minC
        return when {
            maxC < 48 -> "深黑"
            minC > 210 -> "纯白"
            sat < 22 && maxC < 120 -> "深灰"
            sat < 22 -> "浅灰"
            r >= g && r >= b && g > b + 28 -> "暖黄/橙"
            r >= g && r >= b -> "红/暖肤色"
            g >= r && g >= b -> "绿色"
            b >= r && b >= g && r > g + 20 -> "蓝紫"
            else -> "蓝色"
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun sha256Short(input: String): String =
        sha256ShortBytes(input.toByteArray(Charsets.UTF_8))

    private fun sha256ShortBytes(bytes: ByteArray): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .take(12)
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(bytes.contentHashCode().toString())

    companion object {
        private val SHORT_VIDEO_PACKAGES = setOf(
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "com.xingin.xhs",
            "tv.danmaku.bili",
            "com.google.android.youtube",
        )
        private val GAME_PKG_SUBSTRINGS = listOf(
            "tmgp", "mihoyo", "supercell", "unity", "cocos", "minigame",
            "popcap", "happyelements", "netease.g", "game",
        )
    }
}
