/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.freefall.*
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.v2.ApprovalFact
import ai.sol.next.core.v2.ApprovalView
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.SolSentinelGate
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolTouchGuardOverlay
import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** A found editor can still reject ACTION_SET_TEXT. Do not echo its value or retry blindly. */
internal fun exclusiveInputReceipt(found: Boolean, verified: Boolean): Pair<Boolean, String> = when {
    !found -> false to "未找到可编辑的输入框，请检查当前页面。"
    !verified -> false to "未能核验输入内容，已停止后续操作。请检查输入框。"
    else -> true to "已填写输入框并核验内容。"
}

/**
 * **Sol Next Real-Time Current-Screen Takeover Engine (`Display 0` Grounded Closed-Loop)**
 *
 * Designed for fast, reliable takeover of whatever Android app is currently on screen:
 *  - **Default Lowest Thinking Effort (`low`)** so every observe → act cycle finishes rapidly.
 *  - **Tier-0 Zero-Key Instant Screen Actions (< 120ms)**: tap text, long-press, type into current
 *    field, scroll, back, home, open app, or extract current-screen schedule / pickup codes offline.
 *  - **Tier-1 Batched Multi-Step LLM Takeover**: observes live grounded UI handles `#1..#70`,
 *    dispatches up to 3 chained actions per LLM turn via `SolTouchGuardOverlay.passThroughForGesture`,
 *    verifies structural UI diff after every step, auto-dismisses obstructing popups when stuck,
 *    and enforces the hard **Manual Slide-to-Confirm Gate** before any payment / transfer / delete!
 */
class SolScreenTakeoverEngine(private val app: SolNextApp) {

    /**
     * Live Display-0 Takeover State observed by [SolTouchGuardOverlay] and [SolCapsuleOverlay].
     * Guarantees an unmistakable visual aura while AI controls Display 0 AND automatic, immediate
     * handback to the user with a non-blocking confirmation toast the instant takeover ends.
     */
    data class TakeoverLiveState(
        val active: Boolean = false,
        val appLabel: String = "",
        val stepLabel: String = "",
        val handbackNotice: String = "",
        val handbackSeq: Long = 0L,
    )

    private val _takeoverState = MutableStateFlow(TakeoverLiveState())
    val takeoverState: StateFlow<TakeoverLiveState> = _takeoverState.asStateFlow()
    private val handbackRequested = AtomicBoolean(false)
    private val handbackCounter = AtomicLong(0L)
    private val takeoverRunSeq = AtomicLong(0L)
    private val activeTakeoverRunId = AtomicLong(0L)
    private val activeTakeoverJob = AtomicReference<Job?>(null)
    private val ownershipLock = Any()
    @Volatile private var exclusiveRunId = 0L

    /** A mobile overlay may neither preempt another task nor be replaced without handback. */
    internal interface ExclusiveController : SolLocalFrontendPort.RunController {
        val freefallTarget: String? get() = null
        fun claimed(runId: Long): Boolean
    }

    /** Returns the currently active takeover run ID (`0L` when idle). */
    fun currentTakeoverRunId(): Long = activeTakeoverRunId.get()

    private fun isTakeoverOwned(runId: Long): Boolean =
        runId > 0L && !handbackRequested.get() && activeTakeoverRunId.get() == runId &&
            activeTakeoverJob.get()?.isActive == true

    /**
     * Cancels ONLY the owned takeover coroutine (never an unrelated global session!) and returns
     * 100% Display-0 touch control to the user. When [onlyRunId] is provided, acts only if that
     * specific run still owns the takeover.
     */
    fun handbackToUser(onlyRunId: Long? = null) {
        val ownedJob = synchronized(ownershipLock) {
            if (onlyRunId != null) {
                if (onlyRunId <= 0L || !activeTakeoverRunId.compareAndSet(onlyRunId, 0L)) return
            } else {
                val prev = activeTakeoverRunId.getAndSet(0L)
                if (prev == 0L && !_takeoverState.value.active && activeTakeoverJob.get() == null) return
            }
            handbackRequested.set(true)
            val job = activeTakeoverJob.getAndSet(null)
            _takeoverState.value = TakeoverLiveState(
                handbackNotice = "已立即把屏幕控制权交还给你",
                handbackSeq = handbackCounter.incrementAndGet(),
            )
            job
        }
        ownedJob?.cancel()
    }

    /** Immediately cancels an active Display-0 takeover and returns 100% touch control to the user. */
    fun requestImmediateHandback() {
        handbackToUser(onlyRunId = null)
    }

    private fun updateTakeoverProgress(appLabel: String, stepLabel: String, runId: Long = activeTakeoverRunId.get()): Unit = synchronized(ownershipLock) {
        if (isTakeoverOwned(runId) && _takeoverState.value.active) {
            _takeoverState.value = _takeoverState.value.copy(
                appLabel = appLabel.ifBlank { _takeoverState.value.appLabel },
                stepLabel = stepLabel,
            )
        }
    }

    internal enum class GameSurfaceKind(val labelZh: String) {
        STANDARD_UI("应用界面"),
        MINI_PROGRAM_GAME("小程序游戏"),
        WEB_GAME("网页游戏"),
        NATIVE_GAME("手游画面"),
    }

    @Serializable
    private data class TakeoverAction(
        val op: String = "", // tap_id | tap_text | tap_xy | multi_tap_xy | long_press_id | long_press_xy | swipe_xy | drag_xy | type_id | type_current | scroll_down | scroll_up | back | home | open_app | wait | done | ask_user
        val id: Int = 0,
        val x: Int = -1,
        val y: Int = -1,
        val x2: Int = -1,
        val y2: Int = -1,
        val durationMs: Long = 260L,
        val repeat: Int = 1,
        val text: String = "",
        val clearFirst: Boolean = false,
        val app: String = "",
        val reason: String = "",
    )

    @Serializable
    private data class TakeoverPlan(
        val focus: String = "",
        val done: Boolean = false,
        val summary: String = "",
        val actions: List<TakeoverAction> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Detects whether a user asks to crop/screenshot a specific person/object/region on screen (e.g. Douyin video). */
    fun isVisualCropRequest(task: String): Boolean {
        val t = task.trim().lowercase()
        if (t.isEmpty()) return false
        // Never hijack coding / text-processing / conceptual questions (e.g. "Python 截取字符串").
        val isCodeOrTextQuestion = Regex(
            """(python|java|kotlin|javascript|typescript|golang|rust|c\+\+|sql|bash|shell|字符串|子串|substring|slice|切片|数组|列表|正则|regex|代码|函数|方法|怎么写|如何写|原理|语法|教程|例题)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
        if (isCodeOrTextQuestion) return false
        val hasExplicitShot = Regex(
            """(截图|截下来|截出来|截一下|截个图|截屏|裁切画面|抠出|拍下来|把.{1,20}截(?:下来|出来|个图|一下)?|screenshot|crop\s+(?:this|the|screen|image|video))""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
        val hasGenericCapture = Regex("""(裁切|截取|crop)""", RegexOption.IGNORE_CASE).containsMatchIn(t)
        val hasVisualTarget = Regex(
            """(那个|这个|中间|左边|右边|左上|右上|左下|右下|上面|下面|男的|女的|胖|瘦|帅哥|美女|主播|人物|头像|画面|屏幕|抖音|视频|图片|照片|猫|狗|车|商品|价格|字幕|person|man|woman|middle|left|right|screen|video)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
        return (hasExplicitShot && (hasVisualTarget || Regex("""^(帮我)?(截个图|截一下图|截图|截屏)$""").matches(t))) ||
            (hasGenericCapture && hasVisualTarget)
    }

    /** Latest pre-captured underlying screen bitmap handed off from active screen sharing or overlay assist. */
    private val stagedFrameLock = Any()
    @Volatile
    private var stagedOverlayFrameBytes: ByteArray? = null
    @Volatile
    private var stagedOverlayFrameAtMs: Long = 0L
    @Volatile
    private var stagedOverlaySessionId: Long = 0L
    @Volatile
    private var activeOverlayShareSessionId: Long = 0L
    private val overlayShareSessionSeq = AtomicLong(0L)

    /** Latest cropped preview JPEG base64 so native 9.5.x chat cards display the cropped image inline! */
    @Volatile
    private var lastCroppedPreviewBase64: String? = null

    fun consumeLastCroppedPreviewBase64(): String? =
        lastCroppedPreviewBase64.also { lastCroppedPreviewBase64 = null }

    /** Starts a scoped live screen-sharing session and clears any prior staged frame. */
    fun beginOverlayShareSession(): Long {
        val sid = overlayShareSessionSeq.incrementAndGet()
        synchronized(stagedFrameLock) {
            activeOverlayShareSessionId = sid
            stagedOverlayFrameBytes = null
            stagedOverlayFrameAtMs = 0L
            stagedOverlaySessionId = 0L
        }
        return sid
    }

    /** Ends the active screen-sharing session (or matching [sessionId]) and clears staged frame + session snapshot. */
    fun endOverlayShareSession(sessionId: Long? = null) {
        val shouldClearSnapshot = synchronized(stagedFrameLock) {
            if (sessionId != null && sessionId != 0L &&
                activeOverlayShareSessionId != sessionId &&
                stagedOverlaySessionId != sessionId
            ) {
                false
            } else {
                if (sessionId == null || sessionId == 0L || activeOverlayShareSessionId == sessionId) {
                    activeOverlayShareSessionId = 0L
                }
                stagedOverlayFrameBytes = null
                stagedOverlayFrameAtMs = 0L
                stagedOverlaySessionId = 0L
                true
            }
        }
        if (shouldClearSnapshot) {
            runCatching { app.session.setPendingSnapshot(null) }
        }
    }

    /** Immediately clears any staged overlay screenshot bytes and the session pending snapshot. */
    fun clearStagedOverlayFrame() {
        synchronized(stagedFrameLock) {
            activeOverlayShareSessionId = 0L
            stagedOverlayFrameBytes = null
            stagedOverlayFrameAtMs = 0L
            stagedOverlaySessionId = 0L
        }
        runCatching { app.session.setPendingSnapshot(null) }
    }

    /**
     * Stages an overlay frame scoped to [sessionId], or CLEARS both staged frame state and
     * session pending snapshot whenever [bytes] is `null` or empty!
     */
    fun stageOverlayFrame(bytes: ByteArray?, sessionId: Long = 0L) {
        if (bytes == null || bytes.isEmpty()) {
            synchronized(stagedFrameLock) {
                if (sessionId == 0L ||
                    stagedOverlaySessionId == sessionId ||
                    activeOverlayShareSessionId == sessionId
                ) {
                    if (sessionId == 0L || activeOverlayShareSessionId == sessionId) {
                        activeOverlayShareSessionId = 0L
                    }
                    stagedOverlayFrameBytes = null
                    stagedOverlayFrameAtMs = 0L
                    stagedOverlaySessionId = 0L
                }
            }
            runCatching { app.session.setPendingSnapshot(null) }
            return
        }
        synchronized(stagedFrameLock) {
            // Reject stale frames from an already-stopped sharing session!
            if (sessionId != 0L && activeOverlayShareSessionId != sessionId) {
                return
            }
            stagedOverlayFrameBytes = bytes
            stagedOverlayFrameAtMs = SystemClock.uptimeMillis()
            stagedOverlaySessionId = sessionId
        }
    }

    /**
     * Vision-Grounded Subject / Region Screenshot Cropper:
     * Captures the live underlying screen (Douyin / video / any app), locates the described target's
     * bounding box `[x1, y1, x2, y2]` via multimodal Vision LLM (with `app.mesh` private-edition
     * fallback + instant spatial fallback if text-only/offline), crops cleanly with 5% breathing room,
     * saves to Gallery + Sol File Assistant, and returns the cropped image inline in chat + spoken reply!
     */
    suspend fun captureAndCropVisualTarget(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        controller.updateStep(
            RunStepView(index = 0, state = "active", op = "vision_crop", target = "正在捕捉当前画面并定位目标主体…"),
            totalEstimate = 3,
        )
        val staged: ByteArray? = synchronized(stagedFrameLock) {
            val bytes = stagedOverlayFrameBytes
            val atMs = stagedOverlayFrameAtMs
            val sid = stagedOverlaySessionId
            stagedOverlayFrameBytes = null
            stagedOverlayFrameAtMs = 0L
            stagedOverlaySessionId = 0L
            val ageMs = SystemClock.uptimeMillis() - atMs
            val validSession = if (sid != 0L) {
                activeOverlayShareSessionId != 0L && sid == activeOverlayShareSessionId
            } else {
                ageMs in 0L..12_000L
            }
            if (bytes != null && bytes.isNotEmpty() && validSession && ageMs in 0L..15_000L) {
                bytes
            } else {
                null
            }
        }
        val fullBmp: Bitmap? = when {
            staged != null -> runCatching { BitmapFactory.decodeByteArray(staged, 0, staged.size) }.getOrNull()
            else -> {
                // If Sol Next itself is in foreground (user typed/spoke inside Sol Next while watching Douyin/video behind it),
                // briefly background Sol Next so we capture the underlying Display 0 screen cleanly!
                val curFg = SolOsAccessibilityService.foregroundPkg.value
                if (curFg == app.packageName || app.session.appInForeground.value) {
                    val moved = runCatching { app.session.backgroundForCaptureIfNeeded() }.getOrDefault(false)
                    delay(if (moved) 380L else 220L)
                } else {
                    delay(200L)
                }
                // Display 0 ONLY: never fall back to a virtual display frame when cropping Display 0!
                SolOsAccessibilityService.instance?.let { captureTakeoverSnapshot(it) }
            }
        }

        if (fullBmp == null || fullBmp.width < 32 || fullBmp.height < 32) {
            controller.updateStep(
                RunStepView(index = 0, state = "failed", op = "vision_crop", target = "未能获取当前画面帧"),
                totalEstimate = 1,
            )
            controller.finish(
                "done",
                LocalizedText.literal("需要开启 **无障碍服务** 或在悬浮助理中授权屏幕共享，才能实时抓取抖音/当前视频画面并裁切截图。"),
            )
            return@withContext true
        }

        // Ask multimodal Vision LLM for exact [x1, y1, x2, y2] in 0..1000 (BYOK Vision or Private Edition mesh);
        // if running a pure text-only model, transparently cascade to On-Device Salience + Text-Model Spatial Selector!
        val llm = resolveTakeoverLlm()
        val visionBox = (if (llm != null) queryVisionBoundingBox(llm, fullBmp, task) else null)
            ?: queryVisionBoundingBoxViaMesh(fullBmp, task)
        val textSpatialBox = if (visionBox == null) {
            runCatching { app.omniBridge.selectCropBoxViaTextModel(fullBmp, task) }.getOrNull()
        } else null
        val (box, methodLabel) = when {
            visionBox != null -> visionBox to "视觉精准定位"
            textSpatialBox != null -> textSpatialBox to "跨模态文本+端侧人像精准定位"
            else -> inferSpatialFallbackBox(task) to "智能构图区域裁切"
        }

        controller.updateStep(
            RunStepView(index = 1, state = "ok", op = "vision_box", target = "✓ $methodLabel [${box[0]},${box[1]},${box[2]},${box[3]}]"),
            totalEstimate = 3,
        )

        // Apply 5% breathing margin so faces / shoulders aren't clipped tightly
        val w = fullBmp.width
        val h = fullBmp.height
        val padX = ((box[2] - box[0]) * 0.05).toInt()
        val padY = ((box[3] - box[1]) * 0.05).toInt()
        val left = (((box[0] - padX).coerceIn(0, 960)) * w / 1000).coerceIn(0, w - 16)
        val top = (((box[1] - padY).coerceIn(0, 960)) * h / 1000).coerceIn(0, h - 16)
        val right = (((box[2] + padX).coerceIn(40, 1000)) * w / 1000).coerceIn(left + 16, w)
        val bottom = (((box[3] + padY).coerceIn(40, 1000)) * h / 1000).coerceIn(top + 16, h)

        val cropped = runCatching { Bitmap.createBitmap(fullBmp, left, top, right - left, bottom - top) }.getOrDefault(fullBmp)
        val pngBytes = ByteArrayOutputStream(128 * 1024).use { bos ->
            cropped.compress(Bitmap.CompressFormat.PNG, 95, bos)
            bos.toByteArray()
        }
        // Also generate a lightweight JPEG preview for native 9.5.x inline chat card display
        lastCroppedPreviewBase64 = runCatching {
            val maxDim = 640f
            val sc = (maxDim / maxOf(cropped.width, cropped.height).coerceAtLeast(1)).coerceAtMost(1f)
            val thumb = if (sc < 1f) {
                Bitmap.createScaledBitmap(cropped, (cropped.width * sc).toInt().coerceAtLeast(32), (cropped.height * sc).toInt().coerceAtLeast(32), true)
            } else cropped
            ByteArrayOutputStream(48 * 1024).use { bos ->
                thumb.compress(Bitmap.CompressFormat.JPEG, 82, bos)
                if (thumb !== cropped) runCatching { thumb.recycle() }
                Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            }
        }.getOrNull()
        if (cropped !== fullBmp) runCatching { cropped.recycle() }
        runCatching { fullBmp.recycle() }

        val saved = app.fileAssistant.saveBytes(
            folder = "images",
            prefix = "visual_crop",
            ext = "png",
            bytes = pngBytes,
            mime = "image/png",
            caption = task.take(40),
            autoSaveToGallery = true,
        )
        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        controller.updateStep(
            RunStepView(index = 2, state = "ok", op = "save_crop", target = "✓ 已裁切并存入相册（${totalMs}ms）", durationMs = totalMs),
            totalEstimate = 3,
        )
        val media = ThreadMediaView(
            kind = "image",
            fileId = saved.id,
            url = saved.localUrl,
            title = "精准截图 · ${task.take(22)}",
            locationGuide = saved.displayLocation,
            savedToGallery = true,
        )
        controller.finishWithMedia(
            status = "done",
            summary = LocalizedText.literal("已通过 **$methodLabel** 把目标主体裁切截图下来，并自动存入系统相册和「Sol 文件助手」（耗时 ${totalMs}ms）。"),
            media = listOf(media),
        )
        true
    }

    /** Private-edition `app.mesh` VLM fallback so signed-in users without BYOK also get true Vision bounding-box crop! */
    private suspend fun queryVisionBoundingBoxViaMesh(bmp: Bitmap, task: String): IntArray? {
        if (!app.hasConfiguredModelApi()) return null
        val scale = (768f / maxOf(bmp.width, bmp.height).coerceAtLeast(1)).coerceAtMost(1f)
        val sw = (bmp.width * scale).toInt().coerceAtLeast(64)
        val sh = (bmp.height * scale).toInt().coerceAtLeast(64)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, sw, sh, true) else bmp
        val jpegB64 = ByteArrayOutputStream(48 * 1024).use { bos ->
            small.compress(Bitmap.CompressFormat.JPEG, 76, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        if (small !== bmp) runCatching { small.recycle() }
        val prompt = """Locate the exact region requested by the user in this phone screenshot: "$task".
Return ONLY strict JSON with normalized 0..1000 coordinates: {"box":[x1,y1,x2,y2],"label":"short label"}.
x1<x2 and y1<y2, tightly framing the full subject (head to torso/object)."""
        return runCatching {
            val comp = app.mesh.streamChat(
                modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                messages = listOf(
                    ai.sol.next.core.net.SolMeshClient.ChatMessage(
                        role = "user",
                        content = prompt,
                        imageBase64Png = jpegB64,
                        imageMime = "image/jpeg",
                    ),
                ),
                reasoningEffort = "minimal",
            )
            val cleaned = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(comp.text)
            val slice = ai.sol.next.core.net.SolUniversalModelAdapter.extractFirstJsonObject(cleaned)
                ?: return@runCatching null
            val obj = json.parseToJsonElement(slice).jsonObject
            val arr = obj["box"]?.jsonArray ?: return@runCatching null
            if (arr.size < 4) return@runCatching null
            val x1 = arr[0].jsonPrimitive.intOrNull ?: return@runCatching null
            val y1 = arr[1].jsonPrimitive.intOrNull ?: return@runCatching null
            val x2 = arr[2].jsonPrimitive.intOrNull ?: return@runCatching null
            val y2 = arr[3].jsonPrimitive.intOrNull ?: return@runCatching null
            if (x2 - x1 < 40 || y2 - y1 < 40) return@runCatching null
            intArrayOf(x1.coerceIn(0, 960), y1.coerceIn(0, 960), x2.coerceIn(40, 1000), y2.coerceIn(40, 1000))
        }.getOrNull()
    }

    private suspend fun queryVisionBoundingBox(llm: ActiveTakeoverLlm, bmp: Bitmap, task: String): IntArray? {
        // Resize preview to <= 768px long side for blazing fast multimodal upload (< 45KB JPEG)
        val scale = (768f / maxOf(bmp.width, bmp.height).coerceAtLeast(1)).coerceAtMost(1f)
        val sw = (bmp.width * scale).toInt().coerceAtLeast(64)
        val sh = (bmp.height * scale).toInt().coerceAtLeast(64)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, sw, sh, true) else bmp
        val jpegB64 = ByteArrayOutputStream(48 * 1024).use { bos ->
            small.compress(Bitmap.CompressFormat.JPEG, 76, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        if (small !== bmp) runCatching { small.recycle() }

        val prompt = """Locate the exact region requested by the user in this phone screenshot: "$task".
Return ONLY strict JSON with normalized 0..1000 coordinates: {"box":[x1,y1,x2,y2],"label":"short label"}.
x1<x2 and y1<y2, tightly framing the full subject (head to torso/object)."""
        val text = postMultimodalLlmText(
            llm = llm,
            sys = "",
            user = prompt,
            imageJpegB64 = jpegB64,
            maxTokens = 512,
            temperature = 0.1,
        ) ?: return null
        return runCatching {
            val cleaned = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(text)
            val slice = ai.sol.next.core.net.SolUniversalModelAdapter.extractFirstJsonObject(cleaned)
                ?: return@runCatching null
            val obj = json.parseToJsonElement(slice).jsonObject
            val arr = obj["box"]?.jsonArray ?: return@runCatching null
            if (arr.size < 4) return@runCatching null
            val x1 = arr[0].jsonPrimitive.intOrNull ?: return@runCatching null
            val y1 = arr[1].jsonPrimitive.intOrNull ?: return@runCatching null
            val x2 = arr[2].jsonPrimitive.intOrNull ?: return@runCatching null
            val y2 = arr[3].jsonPrimitive.intOrNull ?: return@runCatching null
            if (x2 - x1 < 40 || y2 - y1 < 40) return@runCatching null
            intArrayOf(x1.coerceIn(0, 960), y1.coerceIn(0, 960), x2.coerceIn(40, 1000), y2.coerceIn(40, 1000))
        }.getOrNull()
    }

    private fun inferSpatialFallbackBox(task: String): IntArray = when {
        task.contains("左上") -> intArrayOf(0, 0, 560, 560)
        task.contains("右上") -> intArrayOf(440, 0, 1000, 560)
        task.contains("左下") -> intArrayOf(0, 440, 560, 1000)
        task.contains("右下") -> intArrayOf(440, 440, 1000, 1000)
        task.contains("左") -> intArrayOf(0, 150, 580, 860)
        task.contains("右") -> intArrayOf(420, 150, 1000, 860)
        task.contains("上") || task.contains("顶") -> intArrayOf(80, 0, 920, 560)
        task.contains("下") || task.contains("底") -> intArrayOf(80, 440, 920, 1000)
        else -> intArrayOf(140, 170, 860, 820) // Centered portrait subject (ideal for Douyin / vertical video)
    }

    /** Detects whether a user instruction intends to take over or manipulate the current screen (including Mini-Program, Web, and Native Games). */
    fun isTakeoverRequest(task: String): Boolean {
        val t = task.trim().lowercase()
        return Regex(
            """(接管当前|接管屏幕|接管这个|接管小游戏|接管游戏|接管小程序|操作当前|帮我玩|代玩|托管.*游戏|玩这个|玩一下|玩完|打这个游戏|帮我过关|帮我闯关|自动玩|自动打|帮我刷抖音|刷抖音|帮我刷视频|点赞|双击点赞|收藏这个|评论这个|关注这个|帮我点|帮我按|点一下|点击|长按|帮我填|输入|填入|帮我选|帮我改|帮我关掉|帮我关闭|帮我开启|帮我回复|发给|往下滑|往上滑|下滑|上滑|翻页|滑到底|返回上一页|回到桌面|当前页|这个页面|这个界面|帮我处理这|继续帮我|take\s*over|play\s+this\s+game|this\s+screen|tap\s+|click\s+|scroll\s+|fill\s+)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
    }

    /** Detects whether the active foreground window / task is a Mini-Program Game, HTML5 Web Game, or Native Canvas Game. */
    internal fun detectGameSurface(
        pkg: String,
        activity: String,
        snap: UiSnapshot?,
        goal: String,
    ): GameSurfaceKind {
        val lowPkg = pkg.lowercase()
        val lowAct = activity.lowercase()
        val lowGoal = goal.lowercase()
        val sparseUi = snap == null || snap.elements.size <= 10
        val hasMiniGameGoal = GAME_INTENT_REGEX.containsMatchIn(lowGoal)
        val hasCapsuleChrome = snap != null && snap.elements.size <= 14 && snap.elements.any { el ->
            val n = el.displayName.trim()
            n == "更多" || n == "关闭" || n.contains("小程序") || n.contains("小游戏")
        }

        val isWeChatOrHostMiniApp = lowPkg == "com.tencent.mm" ||
            lowPkg == "com.eg.android.alipaygphone" ||
            lowPkg == "com.tencent.mobileqq" ||
            lowPkg == "com.ss.android.ugc.aweme" ||
            lowPkg == "com.ss.android.ugc.aweme.lite"
        if (isWeChatOrHostMiniApp && (
                lowAct.contains("appbrand") ||
                    lowAct.contains("minigame") ||
                    lowAct.contains("magicbrush") ||
                    lowAct.contains("miniprogram") ||
                    lowAct.contains("microapp") ||
                    (sparseUi && (hasCapsuleChrome || hasMiniGameGoal)) ||
                    lowGoal.contains("小程序") ||
                    lowGoal.contains("小游戏")
                )
        ) {
            return GameSurfaceKind.MINI_PROGRAM_GAME
        }

        val isBrowser = BROWSER_PKG_HINTS.any { it in lowPkg }
        if (isBrowser && (sparseUi || lowGoal.contains("网页游戏") || lowGoal.contains("h5") || hasMiniGameGoal)) {
            return GameSurfaceKind.WEB_GAME
        }

        val isGamePkg = GAME_PKG_HINTS.any { it in lowPkg } ||
            lowAct.contains("unityplayer") ||
            lowAct.contains("cocos") ||
            lowAct.contains("gameactivity") ||
            lowAct.contains("unreal") ||
            lowAct.contains("godot")
        if (isGamePkg || (sparseUi && hasMiniGameGoal) || hasMiniGameGoal) {
            return GameSurfaceKind.NATIVE_GAME
        }
        return GameSurfaceKind.STANDARD_UI
    }

    /** Captures a concise grounded text summary of Display 0 for instant screen inspection. */
    fun inspectCurrentScreenText(): Pair<String, String> {
        val svc = SolOsAccessibilityService.instance ?: return "" to ""
        val snap = svc.captureGroundedUiSnapshot(Display.DEFAULT_DISPLAY, "main_display") ?: return "" to ""
        val text = buildString {
            append("当前应用：").append(snap.pkg).append("\n")
            snap.elements.take(60).forEach { el ->
                val name = el.displayName.trim()
                if (name.isNotEmpty()) {
                    val flags = buildList {
                        if (el.editable) add("输入框")
                        if (el.clickable) add("可点")
                        if (el.checked) add("已选")
                    }.joinToString(",")
                    append("#").append(el.id).append(" [").append(el.role)
                    if (flags.isNotEmpty()) append("/").append(flags)
                    append("] ").append(name.take(64)).append("\n")
                }
            }
        }
        return snap.pkg to text
    }

    /**
     * Runs full real-time takeover on `Display 0`:
     *  1. Checks Accessibility availability.
     *  2. Tries Tier-0 instant local execution (< 120ms, 0 API key).
     *  3. Runs fast batched LLM grounded closed loop (lowest thinking intensity by default) with
     *     auto-popup dismissal & permanent Payment Slide-to-Confirm gate!
     */
    suspend fun runTakeover(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        targetAppHint: String = "",
        autoHandbackLabel: String = "",
        consumeSteering: () -> List<String> = { app.session.activeSteerDirectivesSnapshot() },
        frontendRunId: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        val svc = SolOsAccessibilityService.instance
        if (svc == null) {
            controller.updateStep(
                RunStepView(index = 0, state = "failed", op = "a11y", target = "未开启无障碍服务，无法接管屏幕"),
                totalEstimate = 1,
            )
            controller.finish(
                "need_user",
                LocalizedText.literal("需要开启 **无障碍辅助服务** 才能接管当前屏幕。请在「设置与权限 → 无障碍辅助服务」打开 Sol Next 开关后重试。"),
            )
            return@withContext true
        }

        val myRunId = takeoverRunSeq.incrementAndGet()
        val approvalRunId = frontendRunId.trim().ifBlank {
            app.flagshipBridge.port.state.value.runsActive.firstOrNull()?.id?.takeIf { it.isNotBlank() }
                ?: "takeover_$myRunId"
        }
        val myJob = checkNotNull(coroutineContext[Job])
        val exclusive = controller as? ExclusiveController
        val initialPkg = targetAppHint.ifBlank { svc.foregroundPackageOnDefaultDisplay().orEmpty() }
        val initialLabel = shortPkg(initialPkg).ifBlank { "当前屏幕" }
        var prevJob: Job? = null
        val claimed = synchronized(ownershipLock) {
            if (!myJob.isActive || exclusiveRunId != 0L || (exclusive != null &&
                    (activeTakeoverRunId.get() != 0L || activeTakeoverJob.get() != null))) {
                false
            } else {
                prevJob = activeTakeoverJob.getAndSet(myJob)
                activeTakeoverRunId.set(myRunId)
                if (exclusive != null) exclusiveRunId = myRunId
                handbackRequested.set(false)
                _takeoverState.value = TakeoverLiveState(
                    active = true,
                    appLabel = initialLabel,
                    stepLabel = "AI 正在接管「$initialLabel」…",
                    handbackSeq = _takeoverState.value.handbackSeq,
                )
                true
            }
        }
        if (!claimed) {
            controller.finish("need_user", LocalizedText.literal("当前屏幕已有任务或请求已取消，未接管。"))
            return@withContext true
        }
        prevJob?.takeUnless { it === myJob }?.cancel()

        var handbackMsg = autoHandbackLabel.ifBlank { "✓ 已处理完成，屏幕控制权已自动交还给你" }
        var zeroAnimLease = false
        suspend fun releaseZeroAnimForWait() {
            if (zeroAnimLease) {
                runCatching { app.dualDriver.releaseTaskZeroAnimationLease(true) }
                zeroAnimLease = false
            }
        }
        suspend fun reacquireZeroAnimAfterWait() {
            if (!zeroAnimLease && isTakeoverOwned(myRunId)) {
                zeroAnimLease = runCatching { app.dualDriver.acquireTaskZeroAnimationLease() }.getOrDefault(false)
            }
        }
        try {
            if (exclusive != null && (!isTakeoverOwned(myRunId) || !exclusive.claimed(myRunId))) {
                controller.finish("cancelled", LocalizedText.literal("接管条件已变化，未操作屏幕。"))
                return@withContext true
            }
            zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease()

            // Brief settle so any dismissing floating card finishes clearing Display 0
            delay(220L)

            if (!isTakeoverOwned(myRunId)) {
                handbackMsg = "已立即把屏幕控制权交还给你"
                controller.finish("cancelled", LocalizedText.literal("已按你的指令中断接管并交还屏幕控制权。"))
                return@withContext true
            }

            if (exclusive != null && (SolOsAccessibilityService.instance !== svc ||
                    svc.foregroundPackageOnDefaultDisplay() != initialPkg)) {
                controller.finish("need_user", LocalizedText.literal("前台应用已变化，未执行原来的操作。"))
                return@withContext true
            }
            // Freefall owns only the app the user selected. Never route its failure to
            // a fast path, another planner, a different display or a second model.
            if (exclusive?.freefallTarget != null) {
                val result=runFreefall(myRunId, svc, initialPkg, task, consumeSteering, exclusive)
                controller.finish(result.state, LocalizedText.literal(result.label))
                return@withContext true
            }
            // A correction during the initial overlay dismissal supersedes the instant action.
            val directResult = if (exclusive != null && consumeSteering().isNotEmpty()) null else tryTier0DirectScreenAction(
                svc = svc,
                task = task,
                controller = controller,
                t0 = t0,
                runId = myRunId,
                approvalRunId = approvalRunId,
                onBeforeWait = ::releaseZeroAnimForWait,
                onAfterWait = ::reacquireZeroAnimAfterWait,
            )
            if (!isTakeoverOwned(myRunId)) {
                handbackMsg = "已立即把屏幕控制权交还给你"
                controller.finish("cancelled", LocalizedText.literal("已按你的指令中断接管并交还屏幕控制权。"))
                return@withContext true
            }
            if (directResult != null) {
                val (directStatus, directText) = directResult
                controller.finish(directStatus, LocalizedText.literal("$directText\n\n*屏幕控制权已自动交还给你。*"))
                return@withContext true
            }

            // 2) Tier-1: Fast Grounded + Vision/OCR Canvas Multi-Step Takeover Loop (Supports Native Apps, Mini-Program Games, Web Games & Native Games!)
            val llm = resolveTakeoverLlm()
            val canUseMesh = llm == null && app.hasConfiguredModelApi()
            if (llm == null && !canUseMesh) {
                val (pkg, dump) = inspectCurrentScreenText()
                val snapExtract = app.snapActions.analyzeText(dump, "auto")
                val hasOfflineExtract = snapExtract.pickups.isNotEmpty() || snapExtract.calendarDraft != null
                val msg = if (hasOfflineExtract) {
                    buildString {
                        append("已读取当前屏幕（`$pkg`）：**${snapExtract.headline}**\n\n")
                        snapExtract.bullets.forEach { append("- $it\n") }
                    }
                } else {
                    "已连接当前屏幕（`${pkg.ifBlank { "Android" }}`）。单步指令（如「点一下 xxx」「输入 xxx」「往下滑」「返回」）可零密钥直接执行；多步自主接管与游戏代玩请先在「设置 → 模型与多路路由中心」配置任意模型。"
                }
                controller.finish(if (hasOfflineExtract) "done" else "need_user", LocalizedText.literal(msg))
                return@withContext true
            }

            val initialSnap = svc.captureGroundedUiSnapshot(Display.DEFAULT_DISPLAY, "main_display")
            val initialAct = SolOsAccessibilityService.foregroundActivity.value
            val initialSurface = detectGameSurface(
                pkg = initialSnap?.pkg.orEmpty().ifBlank { initialPkg },
                activity = initialAct,
                snap = initialSnap,
                goal = task,
            )
            // Bounded step & round safety cap to prevent runaway paid VLM/LLM API spend
            val takeoverLedger = ai.sol.next.core.agent.SolLongHorizonLedger(task)
            val history = mutableListOf<String>()
            var lastHash = ""
            var lastVisualHash = 0L
            var stuckCount = 0
            var stepIdx = 0
            var nullSnapStreak = 0
            var consecutivePlanFailures = 0
            var lastPlannedSteerCount = consumeSteering().size
            var round = 0

            while (round < MAX_TAKEOVER_ROUNDS && stepIdx < MAX_TAKEOVER_STEPS) {
                round++
                app.session.awaitIfPaused()
                if (!isTakeoverOwned(myRunId)) {
                    handbackMsg = "已立即把屏幕控制权交还给你"
                    controller.finish("cancelled", LocalizedText.literal("已按你的指示停止接管，屏幕控制权已交还。"))
                    return@withContext true
                }
                if (stuckCount >= 16) {
                    val reply = try {
                        releaseZeroAnimForWait()
                        ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                            context = app,
                            turnId = "takeover_$myRunId",
                            taskTitle = "接管屏幕需要你的协助",
                            question = "当前屏幕已连续多次操作无变化，可能需要您手动处理弹窗/登录/验证。完成后点「我已处理，继续」，我将接着第 $round 步继续执行！",
                            options = listOf("我已处理，继续", "交还屏幕控制权"),
                            needManualAction = true,
                            isAppInForeground = { app.session.appInForeground.value },
                        )
                    } finally {
                        reacquireZeroAnimAfterWait()
                    }
                    if (!isTakeoverOwned(myRunId)) {
                        handbackMsg = "已立即把屏幕控制权交还给你"
                        controller.finish("cancelled", LocalizedText.literal("已按你的指示停止接管，屏幕控制权已交还。"))
                        return@withContext true
                    }
                    if (reply.cancelled || reply.text.contains("交还") || reply.text.contains("停止") || reply.text.contains("取消")) {
                        controller.finish("need_user", LocalizedText.literal("已执行 ${history.size} 步接管操作并交还屏幕控制权，请人工继续处理。"))
                        return@withContext true
                    }
                    stuckCount = 0
                }
                val liveAct = SolOsAccessibilityService.foregroundActivity.value
                // Multi-Core Parallel Perception: overlap A11y tree capture AND Display-0-only screenshot concurrently!
                val (snap, parallelBmp) = ai.sol.next.core.hyper.SolSwarmCoreEngine.fuseParallel2(
                    core = ai.sol.next.core.hyper.SolSwarmCoreEngine.EngineeringCore.PERCEPTION_CORE,
                    dispatcherA = ai.sol.next.os.SolAdpfEngine.perceptionDispatcher,
                    dispatcherB = ai.sol.next.os.SolAdpfEngine.perceptionDispatcher,
                    blockA = { svc.captureGroundedUiSnapshot(Display.DEFAULT_DISPLAY, "main_display") },
                    blockB = { captureTakeoverSnapshot(svc) },
                )
                val livePkg = snap?.pkg.orEmpty().ifBlank { svc.foregroundPackageOnDefaultDisplay().orEmpty() }.ifBlank { initialPkg }
                val surfaceKind = detectGameSurface(livePkg, liveAct, snap, task)
                val isShortVideoApp = livePkg.lowercase() in SHORT_VIDEO_PKGS
                val isCanvasMode = surfaceKind != GameSurfaceKind.STANDARD_UI || snap == null || snap.elements.size <= 10
                val curLabel = when (surfaceKind) {
                    GameSurfaceKind.MINI_PROGRAM_GAME -> "微信/小程序游戏"
                    GameSurfaceKind.WEB_GAME -> "网页游戏"
                    GameSurfaceKind.NATIVE_GAME -> "${shortPkg(livePkg)} 游戏"
                    GameSurfaceKind.STANDARD_UI -> shortPkg(livePkg).ifBlank { initialLabel }
                }

                // Multi-Core Parallel Vision + Multi-OCR + Grid Encoding for Canvas / Game / Short-Video / Sparse UI
                var frameBmp: Bitmap? = parallelBmp
                var ocrBoxes: List<ai.sol.next.vision.OcrBox> = emptyList()
                var gridJpegB64: String? = null
                var rawJpegB64: String? = null
                var screenW = 1080
                var screenH = 2400

                if (isCanvasMode || isShortVideoApp) {
                    if (frameBmp == null || frameBmp.isRecycled) {
                        frameBmp = captureTakeoverSnapshot(svc)
                    }
                    val activeBmp = frameBmp
                    if (activeBmp != null && !activeBmp.isRecycled && activeBmp.width >= 32 && activeBmp.height >= 32) {
                        nullSnapStreak = 0
                        screenW = activeBmp.width
                        screenH = activeBmp.height
                        if (isCanvasMode) {
                            val visualHash = computeVisualHash(activeBmp)
                            if (visualHash != 0L && visualHash == lastVisualHash) {
                                stuckCount++
                            } else {
                                stuckCount = 0
                                lastVisualHash = visualHash
                            }
                        } else if (snap != null) {
                            if (snap.structuralHash.isNotBlank() && snap.structuralHash == lastHash) {
                                stuckCount++
                            } else {
                                stuckCount = 0
                                lastHash = snap.structuralHash
                            }
                        }
                        // Run Multi-OCR (Chinese+Latin+JP+KR+Bright-Stroke+PaddleOCR) + Raw JPEG + Grid JPEG IN PARALLEL!
                        coroutineScope {
                            val ocrTask = async(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
                                runCatching {
                                    ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(activeBmp, maxSide = 1280, highRecall = true).first
                                }.getOrDefault(emptyList())
                            }
                            val rawTask = async(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
                                encodeRawJpegBase64(activeBmp)
                            }
                            val gridTask = async(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
                                encodeGridAnnotatedJpegBase64(activeBmp)
                            }
                            ocrBoxes = ocrTask.await()
                            rawJpegB64 = rawTask.await()
                            gridJpegB64 = gridTask.await()
                        }
                    } else if (snap == null || snap.elements.isEmpty()) {
                        // Display 0 capture failed AND no usable accessibility elements -> human handoff!
                        nullSnapStreak++
                        if (nullSnapStreak >= 3) {
                            val handoffReply = try {
                                releaseZeroAnimForWait()
                                ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                                    context = app,
                                    turnId = "takeover_secure_$myRunId",
                                    taskTitle = "遇到安全保护页，等待你处理",
                                    question = "当前界面受系统防截屏保护（如密码/验证码/支付页）或暂无法采集主屏画面，请您亲自完成该步后点击「我已处理，继续」，接管任务将无缝续跑！",
                                    options = listOf("我已处理，继续", "结束接管"),
                                    needManualAction = true,
                                    isAppInForeground = { app.session.appInForeground.value },
                                )
                            } finally {
                                reacquireZeroAnimAfterWait()
                            }
                            if (!isTakeoverOwned(myRunId)) {
                                handbackMsg = "已立即把屏幕控制权交还给你"
                                controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                                return@withContext true
                            }
                            if (handoffReply.cancelled || handoffReply.text.contains("结束") || handoffReply.text.contains("取消")) {
                                controller.finish("need_user", LocalizedText.literal("当前界面受安全保护，屏幕控制权已交还给你。"))
                                return@withContext true
                            }
                            nullSnapStreak = 0
                            continue
                        }
                        delay(320L)
                        continue
                    } else {
                        // Display 0 screenshot failed, but live Display 0 accessibility tree is available -> tree-only operation!
                        nullSnapStreak = 0
                        if (snap.structuralHash.isNotBlank() && snap.structuralHash == lastHash) {
                            stuckCount++
                        } else {
                            stuckCount = 0
                            lastHash = snap.structuralHash
                        }
                    }
                } else {
                    // Recycle unused parallel frame immediately to keep RAM flat
                    frameBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                    frameBmp = null
                    nullSnapStreak = 0
                    if (snap.structuralHash.isNotBlank() && snap.structuralHash == lastHash) {
                        stuckCount++
                    } else {
                        stuckCount = 0
                        lastHash = snap.structuralHash
                    }
                }

                // Fail-closed CAPTCHA / human-verification handoff: NEVER auto-solve or click through CAPTCHAs!
                val captchaHit = detectScreenCaptchaHit(snap, ocrBoxes)
                if (captchaHit != null) {
                    frameBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                    frameBmp = null
                    updateTakeoverProgress(curLabel, "🛡️ 检测到人机验证，等待你亲自完成…", myRunId)
                    controller.updateStep(
                        RunStepView(
                            index = stepIdx++,
                            state = "ok",
                            op = "captcha_handoff",
                            target = "🛡️ 检测到人机验证「${captchaHit.take(24)}」，已暂停交由用户完成",
                        ),
                        totalEstimate = stepIdx + 1,
                    )
                    val captchaReply = try {
                        releaseZeroAnimForWait()
                        ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                            context = app,
                            turnId = "takeover_captcha_$myRunId",
                            taskTitle = "检测到人机验证，需要你亲自完成",
                            question = "当前界面出现人机验证/滑块门禁（「${captchaHit.take(32)}」）。请亲自完成验证后点击「我已验证，继续」，我将接着执行！",
                            options = listOf("我已验证，继续", "交还屏幕控制权"),
                            needManualAction = true,
                            isAppInForeground = { app.session.appInForeground.value },
                        )
                    } finally {
                        reacquireZeroAnimAfterWait()
                    }
                    if (!isTakeoverOwned(myRunId)) {
                        handbackMsg = "已立即把屏幕控制权交还给你"
                        controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                        return@withContext true
                    }
                    if (captchaReply.cancelled || captchaReply.text.contains("交还") || captchaReply.text.contains("停止") || captchaReply.text.contains("取消")) {
                        handbackMsg = "检测到人机验证 · 已交还屏幕控制权"
                        controller.finish(
                            "need_user",
                            LocalizedText.literal("当前界面出现人机验证（「${captchaHit.take(32)}」），屏幕控制权已交还给你完成验证。"),
                        )
                        return@withContext true
                    }
                    stuckCount = 0
                    delay(400L)
                    continue
                }

                // Safety-First Auto-Recovery Guard: check ownership AND sensitive prompts BEFORE any popup dismissal!
                val screenHasSensitivePrompt = isScreenSensitivePaymentOrDestructive(snap, ocrBoxes)
                if (stuckCount == 2 && !screenHasSensitivePrompt && isTakeoverOwned(myRunId)) {
                    val dismissed = tryDismissObstructingPopup(svc, snap, ocrBoxes, surfaceKind, myRunId)
                    if (!isTakeoverOwned(myRunId)) {
                        frameBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                        handbackMsg = "已立即把屏幕控制权交还给你"
                        controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                        return@withContext true
                    }
                    if (dismissed != null) {
                        frameBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                        history += "自动处理弹窗：$dismissed"
                        updateTakeoverProgress(curLabel, "自动处理：$dismissed", myRunId)
                        controller.updateStep(
                            RunStepView(index = stepIdx++, state = "ok", op = "recover", target = "⚡ 自动处理：$dismissed"),
                            totalEstimate = stepIdx + 2,
                        )
                        delay(if (isCanvasMode) 520L else 340L)
                        stuckCount = 0
                        continue
                    }
                }

                val observeSummary = if (isCanvasMode && gridJpegB64 != null) {
                    "接管「$curLabel」· 视觉画面 ${screenW}×${screenH} + ${ocrBoxes.size} 文字热区"
                } else {
                    "接管「$curLabel」· 识别 ${snap?.elements?.size ?: 0} 个控件"
                }
                updateTakeoverProgress(curLabel, observeSummary, myRunId)
                controller.updateStep(
                    RunStepView(index = stepIdx, state = "active", op = if (isCanvasMode && gridJpegB64 != null) "vision_game" else "observe", target = observeSummary),
                    totalEstimate = stepIdx + 2,
                )

                val currentSteers = consumeSteering()
                lastPlannedSteerCount = currentSteers.size
                val plan = queryTakeoverStep(
                    llm = llm,
                    useMeshFallback = canUseMesh,
                    goal = task,
                    targetAppHint = targetAppHint,
                    pkg = livePkg,
                    surfaceKind = surfaceKind,
                    snap = snap,
                    ocrBoxes = ocrBoxes,
                    gridJpegB64 = gridJpegB64,
                    rawJpegB64 = rawJpegB64,
                    screenW = screenW,
                    screenH = screenH,
                    history = buildList {
                        val ledgerHint = takeoverLedger.formatPinnedLedgerBlock(maxChars = 600)
                        if (ledgerHint.isNotBlank()) add(ledgerHint)
                        addAll(history.takeLast(12))
                    },
                    stuck = stuckCount >= 2,
                    round = round,
                    maxRounds = 999,
                    liveSteers = currentSteers,
                )
                frameBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }

                if (!isTakeoverOwned(myRunId)) {
                    handbackMsg = "已立即把屏幕控制权交还给你"
                    controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                    return@withContext true
                }

                // A response for a superseded plan cannot complete the new request.
                if (exclusive != null && consumeSteering().size > lastPlannedSteerCount) continue
                if (plan == null) {
                    consecutivePlanFailures++
                    if (consecutivePlanFailures >= 4) {
                        controller.finish(
                            "incomplete",
                            LocalizedText.literal("已执行 ${history.size} 步接管操作（模型连续多次未返回下一步，任务尚未确认完成），屏幕控制权已自动交还给你。\n" + history.takeLast(12).joinToString("\n") { "- $it" }),
                        )
                        return@withContext true
                    }
                    delay(500L * consecutivePlanFailures)
                    continue
                }
                consecutivePlanFailures = 0

                if (plan.done || plan.actions.isEmpty()) {
                    if (exclusive != null && !plan.done) {
                        controller.finish("incomplete", LocalizedText.literal(plan.summary.ifBlank { "未获得下一步操作或完成确认。" }))
                        return@withContext true
                    }
                    val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    controller.updateStep(
                        RunStepView(index = stepIdx, state = "ok", op = "done", target = "✓ 接管完成并交还控制权（${totalMs}ms）", durationMs = totalMs),
                        totalEstimate = stepIdx + 1,
                    )
                    val finalSummary = plan.summary.ifBlank {
                        if (history.isEmpty()) {
                            "已完成「$curLabel」接管处理，屏幕控制权已自动交还给你。"
                        } else {
                            "已完成「$curLabel」接管并自动交还控制权（共 ${history.size} 步）：\n" + history.takeLast(12).joinToString("\n") { "- $it" }
                        }
                    }
                    controller.finish(if (plan.done) "done" else "incomplete", LocalizedText.literal(finalSummary))
                    return@withContext true
                }

                // Execute up to 5 batched game combos (or 3 standard UI steps) per round for fluid, snappy interaction!
                val maxBatch = if (surfaceKind != GameSurfaceKind.STANDARD_UI) 5 else 3
                val allowExitGame = EXPLICIT_EXIT_REGEX.containsMatchIn(task)
                for (act in plan.actions.take(maxBatch)) {
                    app.session.awaitIfPaused()
                    if (!isTakeoverOwned(myRunId)) {
                        handbackMsg = "已立即把屏幕控制权交还给你"
                        controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                        return@withContext true
                    }
                    // Mid-batch live steering preemption: abort remaining stale combo steps and replan immediately!
                    val liveSteersNow = consumeSteering()
                    if (liveSteersNow.size > lastPlannedSteerCount) {
                        val newestSteer = liveSteersNow.lastOrNull().orEmpty()
                        history += "🧭 收到实时纠偏「${newestSteer.take(48)}」，立即中断旧批处理并重规划"
                        updateTakeoverProgress(curLabel, "🧭 按最新指令改道重规划…", myRunId)
                        break
                    }
                    val op = act.op.trim().lowercase()
                    if (op == "done") {
                        controller.finish("done", LocalizedText.literal(plan.summary.ifBlank { act.reason.ifBlank { "已完成「$curLabel」目标，屏幕控制权已自动交还给你。" } }))
                        return@withContext true
                    }
                    if (op == "ask_user" || op == "need_user") {
                        handbackMsg = "已交还控制权 · 请你在当前界面确认"
                        controller.finish("need_user", LocalizedText.literal(act.reason.ifBlank { "请你在当前界面确认下一步操作（控制权已交还）。" }))
                        return@withContext true
                    }

                    // In-Place Game Protection: NEVER exit/minimize a running Mini-Program / Web / Native Game unless explicitly asked!
                    if (surfaceKind != GameSurfaceKind.STANDARD_UI && !allowExitGame && (op == "open_app" || op == "home")) {
                        history += "已拦截误退出游戏操作($op)，保持在游戏内继续执行"
                        continue
                    }

                    // Deterministic User Prohibition Boundary Guard (e.g. "不要发送"/"别发"/"不要下单"/"别付款"/"不要删除")!
                    // For coordinate taps (and coordinate fallbacks), resolve the live hit node label at (x, y) BEFORE dispatching!
                    val isCoordTapOp = op in setOf("tap_xy", "multi_tap_xy", "double_tap_xy", "long_press_xy")
                    val handleLabel = resolveElementLabel(snap, act.id)
                    val liveHitLabel = if (act.x in 0..1000 && act.y in 0..1000 && (isCoordTapOp || handleLabel.isBlank())) {
                        resolveLiveHitNodeLabel(svc, snap, ocrBoxes, act.x, act.y)
                    } else {
                        ""
                    }
                    val isTextOp = op == "type_id" || op == "type_current"
                    val rawLabel = listOf(liveHitLabel, handleLabel, act.text, act.reason)
                        .firstOrNull { it.isNotBlank() }
                        .orEmpty()
                    val targetLabel = if (exclusive != null && isTextOp) "填写当前输入框" else rawLabel
                    val safetyLabel = listOf(liveHitLabel, handleLabel, act.text)
                        .filter { it.isNotBlank() }
                        .distinct()
                        .joinToString(" ")
                        .ifBlank { rawLabel }
                    val violatedBoundary = checkUserProhibitionBoundary(task, liveSteersNow, op, safetyLabel, act.reason)
                    if (violatedBoundary != null) {
                        handbackMsg = "已停在红线边界并交还控制权"
                        controller.updateStep(
                            RunStepView(index = stepIdx++, state = "ok", op = "need_user", target = "🛑 遵守红线：$violatedBoundary"),
                            totalEstimate = stepIdx,
                        )
                        controller.finish(
                            "need_user",
                            LocalizedText.literal("已严格遵守你的要求（$violatedBoundary），未点击「${targetLabel.ifBlank { op }}」，屏幕控制权已自动交还给你。"),
                        )
                        return@withContext true
                    }

                    // Payment-only confirmation lock (Deny-First: NEVER strip 支付宝/微信支付 or bypass on substring 取消!)
                    val isPureNavigationOp = op in PURE_NAVIGATION_OPS
                    val screenHasPaymentContext = !isPureNavigationOp && isScreenSensitivePaymentOrDestructive(snap, ocrBoxes)
                    var paymentApprovedThisStep = false
                    if (!isPureNavigationOp && isSensitivePaymentOrDestructive(safetyLabel, act.reason, onPaymentScreen = screenHasPaymentContext)) {
                        val approved = requestSlideConfirmation(
                            controller = controller,
                            approvalRunId = approvalRunId,
                            pkg = livePkg,
                            actionTitle = "确认执行：$targetLabel",
                            detail = "接管屏幕即将点击「$targetLabel」（$curLabel），请人工确认。",
                            stepIdx = stepIdx,
                            onBeforeWait = ::releaseZeroAnimForWait,
                            onAfterWait = ::reacquireZeroAnimAfterWait,
                        )
                        // Recheck ownership IMMEDIATELY after approval suspends!
                        if (!isTakeoverOwned(myRunId)) {
                            handbackMsg = "已立即把屏幕控制权交还给你"
                            controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                            return@withContext true
                        }
                        if (!approved) {
                            handbackMsg = "已取消敏感操作并交还控制权"
                            controller.finish("need_user", LocalizedText.literal("已按你的指示取消「$targetLabel」，屏幕控制权已自动交还。"))
                            return@withContext true
                        }
                        paymentApprovedThisStep = true
                    }

                    // Final ownership gate right before gesture dispatch
                    if (!isTakeoverOwned(myRunId)) {
                        handbackMsg = "已立即把屏幕控制权交还给你"
                        controller.finish("cancelled", LocalizedText.literal("已停止接管，屏幕控制权已交还。"))
                        return@withContext true
                    }

                    val progress = if (exclusive != null && isTextOp) "正在填写输入框…"
                        else plan.focus.ifBlank { "正在执行：${targetLabel.ifBlank { op }.take(22)}" }
                    updateTakeoverProgress(curLabel, progress, myRunId)
                    val stepT0 = System.nanoTime()
                    val exec = executeSingleAction(
                        svc = svc,
                        snap = snap,
                        ocrBoxes = ocrBoxes,
                        act = act,
                        pkg = livePkg,
                        surfaceKind = surfaceKind,
                        allowExitGame = allowExitGame,
                        runId = myRunId,
                        paymentApproved = paymentApprovedThisStep,
                    )
                    val stepMs = ((System.nanoTime() - stepT0) / 1_000_000L).coerceAtLeast(1L)
                    if (exclusive != null && isTextOp && !exec.ok) {
                        controller.finish("incomplete", LocalizedText.literal(exec.summary))
                        return@withContext true
                    }
                    if (exec.ok) {
                        history += exec.summary
                        takeoverLedger.recordStep(op, exec.summary, livePkg)
                    } else {
                        history += "[未执行] ${exec.summary}"
                    }
                    controller.updateStep(
                        RunStepView(
                            index = stepIdx++,
                            state = if (exec.ok) "ok" else "failed",
                            op = op,
                            target = exec.summary.take(88),
                            durationMs = stepMs,
                        ),
                        totalEstimate = stepIdx + 2,
                    )
                    // High-speed humanized anti-risk cadence: faster on safe screens, natural log-normal rhythm on risk-sensitive apps!
                    val cadenceMs = ai.sol.next.core.hyper.SolHumanAntiRiskEngine.sampleInterActionDelayMs(
                        pkg = livePkg,
                        isGameMode = surfaceKind != GameSurfaceKind.STANDARD_UI,
                        afterTextInput = isTextOp,
                    )
                    delay(cadenceMs)
                }

                // Event-friendly micro-gap between visual game rounds
                if (isCanvasMode) {
                    delay(
                        ai.sol.next.core.hyper.SolHumanAntiRiskEngine.sampleInterActionDelayMs(
                            pkg = livePkg,
                            isGameMode = true,
                            afterTextInput = false,
                        ),
                    )
                }
            }
            handbackMsg = "已达单次接管安全步数上限，控制权已自动交还"
            controller.finish(
                "need_user",
                LocalizedText.literal("已达到单次屏幕接管安全上限（$round 轮 / $stepIdx 步），为避免异常循环消耗已自动交还屏幕控制权；如需继续，请再次发送指令。"),
            )
            true
        } catch (ce: CancellationException) {
            if (handbackRequested.get()) {
                handbackMsg = "已立即把屏幕控制权交还给你"
                controller.finish("cancelled", LocalizedText.literal("已中断接管并交还屏幕控制权。"))
                return@withContext true
            }
            throw ce
        } finally {
            if (zeroAnimLease) {
                withContext(NonCancellable) {
                    runCatching { app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimLease) }
                }
            }
            synchronized(ownershipLock) {
                if (exclusiveRunId == myRunId) exclusiveRunId = 0L
                activeTakeoverJob.compareAndSet(myJob, null)
                if (activeTakeoverRunId.compareAndSet(myRunId, 0L) && _takeoverState.value.active) {
                    _takeoverState.value = TakeoverLiveState(
                        handbackNotice = handbackMsg,
                        handbackSeq = handbackCounter.incrementAndGet(),
                    )
                }
            }
        }
    }

    private fun isA11yGestureResultOk(result: String?): Boolean {
        val s = result?.trim().orEmpty()
        if (s.isEmpty()) return false
        return !s.contains("取消") && !s.contains("失败") && !s.contains("未连接") && !s.contains("未找到") && !s.contains("为空")
    }

    private suspend fun tryTier0DirectScreenAction(
        svc: SolOsAccessibilityService,
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        runId: Long,
        approvalRunId: String,
        onBeforeWait: suspend () -> Unit,
        onAfterWait: suspend () -> Unit,
    ): Pair<String, String>? {
        if (!isTakeoverOwned(runId)) return null
        val clean = task.trim()
            .replace(Regex("""^(?:接管当前屏幕|接管屏幕|接管当前|操作当前屏幕|操作屏幕)\s*[:：]\s*"""), "")
            .trim()
        val low = clean.lowercase()

        // 1) Direct Back / Home
        if (Regex("""^(返回|返回上一页|退回|后退|go\s+back|back)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            if (!isTakeoverOwned(runId)) return null
            val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "back", target = if (ok) "⚡ 返回上一页" else "返回失败", durationMs = ms),
                totalEstimate = 1,
            )
            return if (ok) "done" to "已返回上一页。" else "incomplete" to "系统拒绝了返回操作，请手动操作。"
        }
        if (Regex("""^(回桌面|回到桌面|返回桌面|go\s+home|home)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            if (!isTakeoverOwned(runId)) return null
            val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "home", target = if (ok) "⚡ 返回桌面" else "返回桌面失败", durationMs = ms),
                totalEstimate = 1,
            )
            return if (ok) "done" to "已返回桌面。" else "incomplete" to "系统拒绝了返回桌面操作，请手动操作。"
        }

        // 2) Direct Scroll Up / Down
        if (Regex("""^(往下滑|向下滑|往下翻|下翻一页|scroll\s+down)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val ok = withTouchPassThrough {
                if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
                svc.performGroundedScrollOnDisplay(Display.DEFAULT_DISPLAY, direction = "down") ||
                    isA11yGestureResultOk(svc.performSwipeNorm(500, 760, 500, 260, 260L, Display.DEFAULT_DISPLAY))
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "scroll", target = if (ok) "⚡ 向下翻页" else "向下翻页被系统取消", durationMs = ms),
                totalEstimate = 1,
            )
            return if (ok) "done" to "已向下滑动当前屏幕。" else "incomplete" to "向下滑动被系统拦截或取消。"
        }
        if (Regex("""^(往上滑|向上滑|往上翻|上翻一页|scroll\s+up)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val ok = withTouchPassThrough {
                if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
                svc.performGroundedScrollOnDisplay(Display.DEFAULT_DISPLAY, direction = "up") ||
                    isA11yGestureResultOk(svc.performSwipeNorm(500, 280, 500, 780, 260L, Display.DEFAULT_DISPLAY))
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            controller.updateStep(
                RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "scroll", target = if (ok) "⚡ 向上翻页" else "向上翻页被系统取消", durationMs = ms),
                totalEstimate = 1,
            )
            return if (ok) "done" to "已向上滑动当前屏幕。" else "incomplete" to "向上滑动被系统拦截或取消。"
        }

        // 3) Direct Tap Text (`点一下「xxx」` / `点击 xxx` / `帮我点 xxx`)
        val tapMatch = Regex("""^(?:帮我)?(?:点一下|点击|按下|点开|tap|click)\s*[「『"“']?([^「『"“'」』]{1,24})[」』"”']?$""", RegexOption.IGNORE_CASE).find(clean)
        if (tapMatch != null) {
            val target = tapMatch.groupValues[1].trim()
            if (isSensitivePaymentOrDestructive(target, clean, onPaymentScreen = exclusiveRunId == runId)) {
                val approved = requestSlideConfirmation(
                    controller = controller,
                    approvalRunId = approvalRunId,
                    pkg = svc.foregroundPackageOnDefaultDisplay().orEmpty(),
                    actionTitle = "确认点击「$target」",
                    detail = "即将点击敏感操作按钮「$target」，请人工滑动确认。",
                    stepIdx = 0,
                    onBeforeWait = onBeforeWait,
                    onAfterWait = onAfterWait,
                )
                if (!isTakeoverOwned(runId)) return null
                if (!approved) return "need_user" to "已取消点击「$target」。"
            }
            val hit = withTouchPassThrough {
                if (!isTakeoverOwned(runId)) return@withTouchPassThrough null
                svc.performClickTextOnDisplay(Display.DEFAULT_DISPLAY, target)
            }
            if (!hit.isNullOrBlank()) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "tap", target = "⚡ 已点击「$target」", durationMs = ms), totalEstimate = 1)
                return "done" to "已点击当前屏幕上的「$target」。"
            }
        }

        // 4) Direct Type into focused/visible editor (`输入 xxx` / `填入 xxx`)
        val typeMatch = Regex("""^(?:帮我)?(?:输入|填入|写上|打字|type)\s*[「『"“':：]?\s*(.+?)\s*[」』"”']?$""", RegexOption.IGNORE_CASE).find(clean)
        if (typeMatch != null && !clean.contains("并") && !clean.contains("然后")) {
            if (!isTakeoverOwned(runId)) return null
            val content = typeMatch.groupValues[1].trim()
            val out = svc.tryDirectSetTextOnDisplay(Display.DEFAULT_DISPLAY, content, clearFirst = false)
            if (exclusiveRunId == runId) {
                val (ok, receipt) = exclusiveInputReceipt(out.targetFoundEditable, out.verified)
                return (if (ok) "done" else "incomplete") to receipt
            }
            if (out.targetFoundEditable) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "type", target = "⚡ 已输入「${content.take(20)}」", durationMs = ms), totalEstimate = 1)
                return "done" to "已在当前输入框填入「$content」。"
            }
        }

        // 5) Direct Current-Screen Instant Extract (Calendar / Pickup Codes / Reply)
        if (Regex("""(一眼办妥|提取.*日程|提取.*取件码|存日历|找.*取件码)""").containsMatchIn(low)) {
            val (_, dump) = inspectCurrentScreenText()
            if (dump.isNotBlank()) {
                val res = app.snapActions.analyzeText(dump, "auto")
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "snap", target = "⚡ ${res.headline}", durationMs = ms), totalEstimate = 1)
                val cal = res.calendarDraft
                if (cal != null && low.contains("日历")) {
                    app.snapActions.openCalendarDraftIntent(
                        title = cal.title,
                        beginTimeMs = cal.beginTimeMs,
                        endTimeMs = cal.endTimeMs,
                        location = cal.location,
                        description = cal.sourceExcerpt,
                    )
                    return "done" to "已从当前屏幕提取日程「${cal.title}（${cal.timeLabel}）」，并打开系统日历草稿等待你确认保存。"
                }
                return "done" to buildString {
                    append("**${res.headline}**\n\n")
                    res.bullets.forEach { append("- $it\n") }
                }
            }
        }

        return null
    }

    private suspend fun runFreefall(
        runId: Long, svc: SolOsAccessibilityService, pkg: String, goal: String,
        steering: () -> List<String>, controller: ExclusiveController,
    ): FreefallResult {
        fun blocked(label: String) = FreefallResult("need_user",label)
        if (controller.freefallTarget != pkg || !FreefallBoundary.validTarget(pkg, app.packageName))
            return blocked("目标应用不符，未发送画面。")
        val model = FreefallVision(app)
        if (model.open()==null) return blocked("请先在聊天中选择支持图片的模型。")
        val frames = FreefallFrames()
        val lock=app.getSystemService(android.app.KeyguardManager::class.java)
        val power=app.getSystemService(android.os.PowerManager::class.java)
        fun active() = isTakeoverOwned(runId) && power?.isInteractive==true &&
            lock?.isKeyguardLocked==false && SolOsAccessibilityService.instance === svc &&
            svc.foregroundPackageOnDefaultDisplay()==pkg && model.current()
        fun live(): UiSnapshot? {
            if (!active()) return null
            val tree=svc.captureGroundedUiSnapshot(Display.DEFAULT_DISPLAY,"main_display") ?: return null
            return tree.takeIf { it.pkg==pkg && it.displayId==Display.DEFAULT_DISPLAY &&
                it.structuralHash.isNotBlank() && !isScreenSensitivePaymentOrDestructive(it,emptyList()) &&
                it.elements.none { el -> !FreefallBoundary.pageSafe(el.displayName+" "+el.hint+" "+el.resourceId) } }
        }
        var lastBoxes = emptyList<ai.sol.next.vision.OcrBox>()
        var index = 0
        fun revision(tree: UiSnapshot) = tree.structuralHash + "/" +
            tree.elements.firstOrNull { it.focused }?.id
        suspend fun read(): FreefallFrame? {
            val tree=live() ?: return null
            val shot=captureTakeoverSnapshot(svc) ?: return null
            try {
                if (shot.isRecycled || shot.width<48 || shot.height<48 || !active()) return null
                val change = frames.check(shot, android.os.SystemClock.elapsedRealtime())
                val boxes=withContext(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
                    ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(shot, maxSide=1024, highRecall=false).first
                }
                if (!active() || isScreenSensitivePaymentOrDestructive(tree,boxes) ||
                    boxes.any { !FreefallBoundary.pageSafe(it.text) }) return null
                lastBoxes=boxes
                val jpeg=encodeRawJpegBase64(shot) ?: return null
                if (revision(live() ?: return null) != revision(tree)) return null
                return FreefallFrame(jpeg,revision(tree),change.changed)
            } finally {
                if (!shot.isRecycled) shot.recycle()
            }
        }
        suspend fun apply(step:FreefallStep, expected:String, directions:List<String>):Boolean {
            val tree=live() ?: return false
            if (revision(tree)!=expected || steering()!=directions) return false
            val op=step.op
            if (op == "type_current" && tree.elements.none { it.focused && it.editable && it.enabled }) return false
            val coordinates = when (op) {
                "tap_xy" -> listOf(step.x to step.y)
                "drag_xy" -> listOf(step.x to step.y, step.x2 to step.y2)
                else -> emptyList()
            }
            val surface=detectGameSurface(pkg,SolOsAccessibilityService.foregroundActivity.value,tree,goal)
            val labels=mutableListOf<String>()
            for ((x,y) in coordinates) {
                if (x !in 10..990 || y !in 10..990 || isCoordinateBlockedByChromeGuard(x,y,pkg,surface,false)) return false
                val label=resolveLiveHitNodeLabel(svc,tree,lastBoxes,x,y)
                if (!FreefallBoundary.targetSafe(label) || isSensitivePaymentOrDestructive(label,"")) return false
                labels.add(label)
            }
            val target=labels.joinToString(" ")
            if (checkUserProhibitionBoundary(goal,directions,op,target,"")!=null) return false
            // Use the existing protected Android dispatcher. No raw shell, accessibility
            // outside display 0, implicit approval or remote RPC from a model response.
            val act=TakeoverAction(op=op,x=step.x,y=step.y,x2=step.x2,y2=step.y2,
                durationMs=step.durationMs,text=step.text)
            if (!active() || steering()!=directions || revision(live() ?: return false)!=expected) return false
            val result=executeSingleAction(svc,tree,lastBoxes,act,pkg,surface,false,runId)
            return result.ok && active()
        }
        return FreefallCommands(app).use { commands ->
            if (!commands.open()) return blocked("应用接管尚未就绪，未发送画面。")
            FreefallDriver(::active,steering,::read,{ system, user, image ->
                updateTakeoverProgress(shortPkg(pkg),"正在核对第 "+(++index)+" 步",runId)
                model.decide(system,user,image)
            },commands::parse,::apply).run(goal)
        }
    }

    private data class ActionExecResult(
        val ok: Boolean,
        val summary: String,
    )

    private suspend fun executeSingleAction(
        svc: SolOsAccessibilityService,
        snap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
        act: TakeoverAction,
        pkg: String,
        surfaceKind: GameSurfaceKind,
        allowExitGame: Boolean,
        runId: Long,
        paymentApproved: Boolean = false,
    ): ActionExecResult {
        if (!isTakeoverOwned(runId)) {
            return ActionExecResult(false, "接管已交还用户，取消执行")
        }
        fun checkedInput(out: SolOsAccessibilityService.DirectSetTextOutcome): ActionExecResult {
            val (ok, receipt) = exclusiveInputReceipt(out.targetFoundEditable, out.verified)
            return ActionExecResult(ok, receipt)
        }
        fun verifyLiveCoordNotUnapprovedPayment(nx: Int, ny: Int): String? {
            if (paymentApproved) return null
            val liveHit = resolveLiveHitNodeLabel(svc, snap, ocrBoxes, nx, ny)
            return if (liveHit.isNotBlank() && isSensitivePaymentOrDestructive(liveHit, "")) liveHit else null
        }
        return when (act.op.trim().lowercase()) {
            "tap_xy" -> {
                val nx = act.x.coerceIn(10, 990)
                val ny = act.y.coerceIn(10, 990)
                val sensitiveHit = verifyLiveCoordNotUnapprovedPayment(nx, ny)
                if (sensitiveHit != null) {
                    ActionExecResult(false, "已拦截未确认的支付/转账控件「$sensitiveHit」($nx,$ny)")
                } else if (isCoordinateBlockedByChromeGuard(nx, ny, pkg, surfaceKind, allowExitGame)) {
                    ActionExecResult(false, "已拦截保护区误点($nx,$ny)，避免误关闭游戏")
                } else {
                    // Do not add extra random jitter here; accessibility tap layer already applies humanized jitter.
                    val res = withTouchPassThrough {
                        if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                        svc.performTapNorm(nx, ny, Display.DEFAULT_DISPLAY)
                    }
                    val ok = isA11yGestureResultOk(res)
                    val lbl = act.reason.ifBlank { act.text }.take(20)
                    ActionExecResult(
                        ok,
                        if (ok) {
                            if (lbl.isNotBlank()) "点击「$lbl」($nx,$ny)" else "精准点击 ($nx,$ny)"
                        } else {
                            res.ifBlank { "点击被系统取消 ($nx,$ny)" }
                        },
                    )
                }
            }
            "multi_tap_xy" -> {
                val nx = act.x.coerceIn(10, 990)
                val ny = act.y.coerceIn(10, 990)
                val reps = act.repeat.coerceIn(2, 8)
                val sensitiveHit = verifyLiveCoordNotUnapprovedPayment(nx, ny)
                if (sensitiveHit != null) {
                    ActionExecResult(false, "已拦截未确认的支付/转账连点「$sensitiveHit」($nx,$ny)")
                } else if (isCoordinateBlockedByChromeGuard(nx, ny, pkg, surfaceKind, allowExitGame)) {
                    ActionExecResult(false, "已拦截保护区连点($nx,$ny)")
                } else {
                    var okCount = 0
                    var lastErr = ""
                    withTouchPassThrough {
                        for (idx in 0 until reps) {
                            if (!isTakeoverOwned(runId)) break
                            val res = svc.performTapNorm(nx, ny, Display.DEFAULT_DISPLAY)
                            if (isA11yGestureResultOk(res)) {
                                okCount++
                            } else {
                                lastErr = res
                            }
                            if (idx < reps - 1) delay(Random.nextLong(55L, 110L))
                        }
                    }
                    val ok = okCount == reps && isTakeoverOwned(runId)
                    ActionExecResult(
                        ok,
                        if (ok) "连点 ${reps}次 ($nx,$ny)"
                        else "连点未完成($okCount/$reps) ($nx,$ny)：${lastErr.ifBlank { "手势被系统取消" }}",
                    )
                }
            }
            "long_press_xy" -> {
                val nx = act.x.coerceIn(10, 990)
                val ny = act.y.coerceIn(10, 990)
                val dur = act.durationMs.coerceIn(140L, 3_500L)
                val sensitiveHit = verifyLiveCoordNotUnapprovedPayment(nx, ny)
                if (sensitiveHit != null) {
                    ActionExecResult(false, "已拦截未确认的支付/转账长按「$sensitiveHit」($nx,$ny)")
                } else if (isCoordinateBlockedByChromeGuard(nx, ny, pkg, surfaceKind, allowExitGame)) {
                    ActionExecResult(false, "已拦截保护区长按($nx,$ny)")
                } else {
                    val res = withTouchPassThrough {
                        if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                        svc.performLongPressNorm(nx, ny, dur, Display.DEFAULT_DISPLAY)
                    }
                    val ok = isA11yGestureResultOk(res)
                    ActionExecResult(
                        ok,
                        if (ok) "长按蓄力 ${dur}ms ($nx,$ny)" else res.ifBlank { "长按手势被系统取消 ($nx,$ny)" },
                    )
                }
            }
            "swipe_xy" -> {
                val x1 = act.x.coerceIn(10, 990)
                val y1 = act.y.coerceIn(10, 990)
                val x2 = act.x2.coerceIn(10, 990)
                val y2 = act.y2.coerceIn(10, 990)
                val dur = act.durationMs.coerceIn(140L, 900L)
                val res = withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                    svc.performSwipeNorm(x1, y1, x2, y2, dur, Display.DEFAULT_DISPLAY)
                }
                val ok = isA11yGestureResultOk(res)
                ActionExecResult(
                    ok,
                    if (ok) "滑动 ($x1,$y1)→($x2,$y2)" else res.ifBlank { "滑动被系统取消 ($x1,$y1)→($x2,$y2)" },
                )
            }
            "double_tap_xy" -> {
                val nx = act.x.coerceIn(10, 990)
                val ny = act.y.coerceIn(10, 990)
                val sensitiveHit = verifyLiveCoordNotUnapprovedPayment(nx, ny)
                if (sensitiveHit != null) {
                    ActionExecResult(false, "已拦截未确认的支付/转账双击「$sensitiveHit」($nx,$ny)")
                } else if (isCoordinateBlockedByChromeGuard(nx, ny, pkg, surfaceKind, allowExitGame)) {
                    ActionExecResult(false, "已拦截保护区双击($nx,$ny)")
                } else {
                    val res = withTouchPassThrough {
                        if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                        svc.performDoubleTapNorm(nx, ny, Display.DEFAULT_DISPLAY)
                    }
                    val ok = isA11yGestureResultOk(res)
                    ActionExecResult(
                        ok,
                        if (ok) "精准双击 ($nx,$ny)" else res.ifBlank { "双击被系统取消 ($nx,$ny)" },
                    )
                }
            }
            "pinch_xy" -> {
                val cx = act.x.coerceIn(50, 950)
                val cy = act.y.coerceIn(50, 950)
                val dur = act.durationMs.coerceIn(180L, 1_500L)
                val scale = if (act.repeat > 0) (act.repeat / 10f).coerceIn(0.3f, 3.0f) else 1.8f
                val res = withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                    svc.performPinchNorm(cx, cy, scale, dur, Display.DEFAULT_DISPLAY)
                }
                val ok = isA11yGestureResultOk(res)
                ActionExecResult(
                    ok,
                    if (ok) "双指缩放 ($cx,$cy) ${"%.1f".format(scale)}x" else res.ifBlank { "双指缩放被系统取消" },
                )
            }
            "drag_xy" -> {
                val x1 = act.x.coerceIn(10, 990)
                val y1 = act.y.coerceIn(10, 990)
                val x2 = act.x2.coerceIn(10, 990)
                val y2 = act.y2.coerceIn(10, 990)
                val dur = act.durationMs.coerceIn(280L, 1_400L)
                val res = withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ""
                    svc.performDragNorm(
                        x1 = x1,
                        y1 = y1,
                        x2 = x2,
                        y2 = y2,
                        holdMs = 80L,
                        moveMs = dur,
                        settleMs = 110L,
                        displayId = Display.DEFAULT_DISPLAY,
                    )
                }
                val ok = isA11yGestureResultOk(res)
                ActionExecResult(
                    ok,
                    if (ok) "精准拖拽 ($x1,$y1)→($x2,$y2)" else res.ifBlank { "拖拽被系统取消 ($x1,$y1)→($x2,$y2)" },
                )
            }
            "tap_id" -> {
                withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ActionExecResult(false, "接管已交还用户")
                    val attempt = svc.attemptGroundedHandleClick(Display.DEFAULT_DISPLAY, act.id, longPress = false)
                    if (attempt != null && attempt.dispatched) {
                        ActionExecResult(true, "点击 ${attempt.label}")
                    } else if (attempt?.centerPx != null) {
                        val (px, py) = attempt.centerPx
                        val ok = svc.performTapPx(px, py, Display.DEFAULT_DISPLAY)
                        ActionExecResult(ok, if (ok) "坐标点击 ${attempt.label}" else "坐标点击被系统取消 ${attempt.label}")
                    } else if (act.x in 0..1000 && act.y in 0..1000) {
                        val res = svc.performTapNorm(act.x, act.y, Display.DEFAULT_DISPLAY)
                        val ok = isA11yGestureResultOk(res)
                        ActionExecResult(ok, if (ok) "坐标点击 (${act.x},${act.y})" else res.ifBlank { "坐标点击被系统取消" })
                    } else if (act.text.isNotBlank()) {
                        svc.performClickTextOnDisplay(Display.DEFAULT_DISPLAY, act.text)
                            ?.let { ActionExecResult(true, "点击「${act.text}」") }
                            ?: ActionExecResult(false, "未命中 #${act.id}")
                    } else {
                        ActionExecResult(false, "未命中 #${act.id}")
                    }
                }
            }
            "long_press_id" -> {
                withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ActionExecResult(false, "接管已交还用户")
                    val attempt = svc.attemptGroundedHandleClick(Display.DEFAULT_DISPLAY, act.id, longPress = true)
                    if (attempt?.dispatched == true) ActionExecResult(true, "长按 ${attempt.label}")
                    else if (act.x in 0..1000 && act.y in 0..1000) {
                        val res = svc.performLongPressNorm(act.x, act.y, act.durationMs.coerceIn(450L, 3_000L), Display.DEFAULT_DISPLAY)
                        ActionExecResult(isA11yGestureResultOk(res), res)
                    } else if (act.text.isNotBlank()) {
                        svc.performLongClickTextOnDisplay(Display.DEFAULT_DISPLAY, act.text)
                            ?.let { ActionExecResult(true, it) }
                            ?: ActionExecResult(false, "长按失败")
                    } else {
                        ActionExecResult(false, "长按失败")
                    }
                }
            }
            "tap_text" -> {
                withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough ActionExecResult(false, "接管已交还用户")
                    svc.performClickTextOnDisplay(Display.DEFAULT_DISPLAY, act.text)
                        ?.let { ActionExecResult(true, "点击「${act.text}」") }
                        ?: if (act.x in 0..1000 && act.y in 0..1000) {
                            val res = svc.performTapNorm(act.x, act.y, Display.DEFAULT_DISPLAY)
                            val ok = isA11yGestureResultOk(res)
                            ActionExecResult(ok, if (ok) "坐标点击「${act.text}」(${act.x},${act.y})" else res.ifBlank { "坐标点击被系统取消" })
                        } else {
                            ActionExecResult(false, "未找到「${act.text}」")
                        }
                }
            }
            "type_id" -> {
                val out = svc.tryDirectSetTextOnDisplay(
                    displayId = Display.DEFAULT_DISPLAY,
                    text = act.text,
                    clearFirst = act.clearFirst,
                    preferredHandleId = act.id.takeIf { it > 0 },
                )
                if (exclusiveRunId == runId) {
                    checkedInput(out)
                } else if (out.targetFoundEditable) {
                    ActionExecResult(true, "在 ${out.label.ifBlank { "#${act.id}" }} 输入「${act.text.take(24)}」")
                } else {
                    withTouchPassThrough {
                        if (!isTakeoverOwned(runId)) return@withTouchPassThrough Unit
                        val attempt = svc.attemptGroundedHandleClick(Display.DEFAULT_DISPLAY, act.id, preferEditable = true)
                        if (attempt?.dispatched != true && attempt?.centerPx != null) {
                            svc.performTapPx(attempt.centerPx.first, attempt.centerPx.second, Display.DEFAULT_DISPLAY)
                        }
                        Unit
                    }
                    delay(220L)
                    if (!isTakeoverOwned(runId)) return ActionExecResult(false, "接管已交还用户")
                    val retry = svc.tryDirectSetTextOnDisplay(Display.DEFAULT_DISPLAY, act.text, clearFirst = act.clearFirst)
                    if (retry.targetFoundEditable) {
                        ActionExecResult(true, "聚焦并输入「${act.text.take(24)}」")
                    } else {
                        ActionExecResult(false, "未能聚焦输入框 #${act.id}")
                    }
                }
            }
            "type_current" -> {
                val out = svc.tryDirectSetTextOnDisplay(Display.DEFAULT_DISPLAY, act.text, clearFirst = act.clearFirst)
                if (exclusiveRunId == runId) {
                    checkedInput(out)
                } else if (out.targetFoundEditable) {
                    ActionExecResult(true, "当前输入框填入「${act.text.take(24)}」")
                } else {
                    ActionExecResult(false, "未找到可编辑输入框")
                }
            }
            "scroll_down" -> {
                val ok = withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
                    svc.performGroundedScrollOnDisplay(Display.DEFAULT_DISPLAY, direction = "down") ||
                        isA11yGestureResultOk(svc.performSwipeNorm(500, 760, 500, 260, 260L, Display.DEFAULT_DISPLAY))
                }
                ActionExecResult(ok, if (ok) "向下滑动" else "向下滑动被系统取消")
            }
            "scroll_up" -> {
                val ok = withTouchPassThrough {
                    if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
                    svc.performGroundedScrollOnDisplay(Display.DEFAULT_DISPLAY, direction = "up") ||
                        isA11yGestureResultOk(svc.performSwipeNorm(500, 280, 500, 780, 260L, Display.DEFAULT_DISPLAY))
                }
                ActionExecResult(ok, if (ok) "向上滑动" else "向上滑动被系统取消")
            }
            "back" -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ActionExecResult(ok, if (ok) "返回上一页" else "返回失败")
            }
            "home" -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                ActionExecResult(ok, if (ok) "返回桌面" else "返回桌面失败")
            }
            "open_app" -> {
                val q = act.app.ifBlank { act.text }
                val msg = SolOsAccessibilityService.openAppOnMain(app, q)
                val ok = msg.startsWith("已打开")
                ActionExecResult(ok, msg)
            }
            "wait" -> {
                delay(act.durationMs.coerceIn(300L, 2_000L))
                ActionExecResult(true, "等待画面响应")
            }
            else -> ActionExecResult(false, "跳过未知操作 ${act.op}")
        }
    }

    /** Protects WeChat Mini-Program close capsule & browser URL bar from accidental taps during game takeover. */
    internal fun isCoordinateBlockedByChromeGuard(
        xNorm: Int,
        yNorm: Int,
        pkg: String,
        surfaceKind: GameSurfaceKind,
        allowExitGame: Boolean,
    ): Boolean {
        if (allowExitGame) return false
        if (surfaceKind == GameSurfaceKind.MINI_PROGRAM_GAME && xNorm >= 835 && yNorm <= 115) {
            return true
        }
        if (surfaceKind == GameSurfaceKind.WEB_GAME && yNorm <= 78) {
            return true
        }
        return false
    }

    /**
     * Strictly captures Display 0 ONLY for main-screen takeover — NEVER falls back to any virtual
     * display snapshot when actions target `Display.DEFAULT_DISPLAY`.
     */
    private suspend fun captureTakeoverSnapshot(svc: SolOsAccessibilityService): Bitmap? {
        runCatching { svc.captureRawBitmap() }.getOrNull()?.let { if (!it.isRecycled) return it }
        return runCatching {
            val snap = svc.captureScreenSnapshot()
            val b64 = snap?.imageBase64.orEmpty()
            if (b64.isNotBlank()) {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                null
            }
        }.getOrNull()
    }

    /** Fast 64-bit grayscale average hash for visual frame diffing on Canvas/WebGL/Mini-Program games. */
    private fun computeVisualHash(bmp: Bitmap): Long = runCatching {
        val tiny = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        val pixels = IntArray(64)
        tiny.getPixels(pixels, 0, 8, 0, 0, 8, 8)
        if (tiny !== bmp) tiny.recycle()
        val luma = IntArray(64) { i ->
            val p = pixels[i]
            (((p shr 16) and 0xFF) * 30 + ((p shr 8) and 0xFF) * 59 + (p and 0xFF) * 11) / 100
        }
        val avg = luma.sum() / 64
        var h = 0L
        for (i in 0 until 64) {
            if (luma[i] >= avg) h = h or (1L shl i)
        }
        h
    }.getOrDefault(0L)

    private fun encodeRawJpegBase64(bmp: Bitmap): String? = runCatching {
        val scale = (768f / maxOf(bmp.width, bmp.height).coerceAtLeast(1)).coerceAtMost(1f)
        val sw = (bmp.width * scale).toInt().coerceAtLeast(64)
        val sh = (bmp.height * scale).toInt().coerceAtLeast(64)
        val scaled = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val b64 = ByteArrayOutputStream(48 * 1024).use { bos ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 76, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        if (scaled !== bmp) scaled.recycle()
        b64
    }.getOrNull()

    /**
     * Draws a crisp, lightweight 10×10 normalized coordinate grid (0..1000) onto the LLM-only JPEG
     * screenshot (NEVER visible on user's screen) so Vision models read exact game coordinates with 3× higher accuracy!
     */
    private fun encodeGridAnnotatedJpegBase64(bmp: Bitmap): String? = runCatching {
        val scale = (768f / maxOf(bmp.width, bmp.height).coerceAtLeast(1)).coerceAtMost(1f)
        val sw = (bmp.width * scale).toInt().coerceAtLeast(64)
        val sh = (bmp.height * scale).toInt().coerceAtLeast(64)
        val scaled = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val mutable = scaled.copy(Bitmap.Config.ARGB_8888, true)
        if (scaled !== bmp) scaled.recycle()
        val canvas = Canvas(mutable)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 0, 229, 255)
            strokeWidth = 1.2f
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 255, 235, 59)
            textSize = (minOf(sw, sh) * 0.026f).coerceIn(11f, 18f)
            isFakeBoldText = true
            setShadowLayer(2f, 1f, 1f, Color.argb(200, 0, 0, 0))
        }
        for (step in 1..9) {
            val norm = step * 100
            val gx = sw * norm / 1000f
            val gy = sh * norm / 1000f
            canvas.drawLine(gx, 0f, gx, sh.toFloat(), linePaint)
            canvas.drawLine(0f, gy, sw.toFloat(), gy, linePaint)
            canvas.drawText("$norm", gx + 2f, textPaint.textSize + 2f, textPaint)
            canvas.drawText("$norm", 3f, gy - 3f, textPaint)
        }
        val b64 = ByteArrayOutputStream(56 * 1024).use { bos ->
            mutable.compress(Bitmap.CompressFormat.JPEG, 74, bos)
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        }
        mutable.recycle()
        b64
    }.getOrNull()

    private suspend fun tryDismissObstructingPopup(
        svc: SolOsAccessibilityService,
        snap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
        surfaceKind: GameSurfaceKind,
        runId: Long,
    ): String? {
        if (!isTakeoverOwned(runId)) return null
        // Double-check safety before touching any popup candidate.
        if (isScreenSensitivePaymentOrDestructive(snap, ocrBoxes)) return null
        // Never include dangerous generic buttons ("确认", "确定", "领取", "Claim") in auto-dismiss candidates!
        val dismissLabels = if (surfaceKind != GameSurfaceKind.STANDARD_UI) {
            listOf("开始游戏", "继续游戏", "下一关", "跳过", "放弃复活", "关闭", "知道了", "我知道了", "再玩一次", "Skip", "Continue", "Next", "Close")
        } else {
            listOf("跳过", "暂不", "以后再说", "我知道了", "知道了", "关闭", "忽略", "Skip", "Not now", "Dismiss")
        }
        val a11yMatch = snap?.elements?.firstOrNull { el ->
            val label = el.displayName.trim()
            el.clickable &&
                label.isNotEmpty() &&
                !isSensitivePaymentOrDestructive(label, "") &&
                !(surfaceKind == GameSurfaceKind.MINI_PROGRAM_GAME && el.bounds.centerX >= 835 && el.bounds.centerY <= 115) &&
                dismissLabels.any { lbl -> label.equals(lbl, ignoreCase = true) }
        }
        if (a11yMatch != null) {
            val ok = withTouchPassThrough {
                if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
                val attempt = svc.attemptGroundedHandleClick(Display.DEFAULT_DISPLAY, a11yMatch.id)
                if (attempt?.dispatched == true) {
                    true
                } else if (attempt?.centerPx != null) {
                    svc.performTapPx(attempt.centerPx.first, attempt.centerPx.second, Display.DEFAULT_DISPLAY)
                } else {
                    false
                }
            }
            return if (ok) a11yMatch.displayName else null
        }
        // OCR fallback for Canvas / Mini-Program / Web Game dialogs & buttons (exact match only, never loose substring!).
        val ocrMatch = ocrBoxes.firstOrNull { box ->
            val txt = box.text.trim()
            txt.length <= 12 &&
                !isSensitivePaymentOrDestructive(txt, "") &&
                !(surfaceKind == GameSurfaceKind.MINI_PROGRAM_GAME && box.xNorm >= 835 && box.yNorm <= 115) &&
                dismissLabels.any { lbl -> txt.equals(lbl, ignoreCase = true) }
        } ?: return null
        val ok = withTouchPassThrough {
            if (!isTakeoverOwned(runId)) return@withTouchPassThrough false
            isA11yGestureResultOk(svc.performTapNorm(ocrMatch.xNorm, ocrMatch.yNorm, Display.DEFAULT_DISPLAY))
        }
        return if (ok) ocrMatch.text.trim() else null
    }

    private suspend fun <T> withTouchPassThrough(block: suspend () -> T): T =
        SolTouchGuardOverlay.withActivePassThrough(block)

    private fun resolveElementLabel(snap: UiSnapshot?, id: Int): String =
        if (snap != null && id > 0) snap.elements.firstOrNull { it.id == id }?.displayName.orEmpty() else ""

    /**
     * Resolves the live UI / OCR hit node label at normalized `(xNorm, yNorm)` (`0..1000`) on Display 0
     * so coordinate taps (`tap_xy` / `multi_tap_xy` / `double_tap_xy` / `long_press_xy`) can NEVER bypass
     * payment confirmation or user prohibition boundaries.
     */
    private fun resolveLiveHitNodeLabel(
        svc: SolOsAccessibilityService,
        fallbackSnap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
        xNorm: Int,
        yNorm: Int,
    ): String {
        val nx = xNorm.coerceIn(0, 999)
        val ny = yNorm.coerceIn(0, 999)
        val liveSnap = runCatching {
            svc.captureGroundedUiSnapshot(Display.DEFAULT_DISPLAY, "main_display")
        }.getOrNull() ?: fallbackSnap
        val pad = 8
        val hitElements = liveSnap?.elements
            ?.filter { el ->
                val b = el.bounds
                b.isValid &&
                    el.displayName.isNotBlank() &&
                    nx in (b.left - pad)..(b.right + pad) &&
                    ny in (b.top - pad)..(b.bottom + pad)
            }
            ?.sortedWith(compareBy<ai.sol.next.core.agent.UiElement> { it.bounds.area }.thenBy { abs(it.bounds.centerX - nx) + abs(it.bounds.centerY - ny) })
            .orEmpty()
        val a11yLabel = hitElements.take(2)
            .map { it.displayName.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        if (a11yLabel.isNotBlank()) return a11yLabel
        val ocrHit = ocrBoxes
            .filter { box ->
                box.text.isNotBlank() &&
                    abs(box.xNorm - nx) <= 45 &&
                    abs(box.yNorm - ny) <= 30
            }
            .minByOrNull { abs(it.xNorm - nx) + abs(it.yNorm - ny) }
            ?.text
            ?.trim()
            .orEmpty()
        return ocrHit
    }

    private fun detectScreenCaptchaHit(
        snap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
    ): String? {
        snap?.elements?.forEach { el ->
            val t = el.displayName.trim()
            if (t.isNotEmpty() && CAPTCHA_SCREEN_REGEX.containsMatchIn(t)) {
                return t
            }
        }
        ocrBoxes.forEach { box ->
            val t = box.text.trim()
            if (t.isNotEmpty() && CAPTCHA_SCREEN_REGEX.containsMatchIn(t)) {
                return t
            }
        }
        return null
    }

    private fun isScreenSensitivePaymentOrDestructive(
        snap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
    ): Boolean {
        if (detectScreenCaptchaHit(snap, ocrBoxes) != null) return true
        val a11yHit = snap?.elements?.any { el ->
            val t = el.displayName.trim()
            t.isNotEmpty() && isSensitivePaymentOrDestructive(t, "")
        } == true
        if (a11yHit) return true
        return ocrBoxes.any { box ->
            val t = box.text.trim()
            t.isNotEmpty() && isSensitivePaymentOrDestructive(t, "")
        }
    }

    private fun isSensitivePaymentOrDestructive(
        label: String,
        reason: String,
        onPaymentScreen: Boolean = false,
    ): Boolean {
        if (exclusiveRunId == 0L && app.settings.allowSensitivePayment.value) return false
        val cleanLabel = label.trim()
        // ONLY allow exact full-label safe-exit buttons (NEVER bypass on substring "取消" inside payment labels!)
        if (cleanLabel.isNotEmpty() && EXACT_SAFE_EXIT_LABEL_REGEX.matches(cleanLabel)) {
            return false
        }
        // Deny-First: explicit payment methods/triggers are NEVER stripped or bypassed!
        val rawCombined = "$label $reason".trim()
        if (rawCombined.isEmpty()) return false
        if (PAYMENT_ACTION_REGEX.containsMatchIn(rawCombined)) {
            val cleaned = rawCombined
                .replace(BENIGN_PAYMENT_PHRASES_REGEX, " ")
                .trim()
            if (PAYMENT_ACTION_REGEX.containsMatchIn(cleaned)) {
                return true
            }
        }
        // On a payment/checkout screen, even generic "继续"/"确认"/"确定"/"下一步" MUST trigger confirmation!
        if (onPaymentScreen && (cleanLabel.isEmpty() || PAYMENT_SCREEN_PROCEED_REGEX.containsMatchIn(cleanLabel))) {
            return true
        }
        return false
    }

    private suspend fun requestSlideConfirmation(
        controller: SolLocalFrontendPort.RunController,
        approvalRunId: String,
        pkg: String,
        actionTitle: String,
        detail: String,
        stepIdx: Int,
        onBeforeWait: suspend () -> Unit = {},
        onAfterWait: suspend () -> Unit = {},
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val resolvedRunId = approvalRunId.trim().ifBlank { "takeover_${System.currentTimeMillis()}" }
        val digest = SolSentinelGate.computeScreenDigest(pkg.ifBlank { "android" }, actionTitle, detail, listOf(actionTitle, detail))
        val apr = ApprovalView(
            id = "apr_takeover_${System.currentTimeMillis()}",
            runId = resolvedRunId,
            stepIndex = stepIdx,
            kind = "payment",
            affordance = "slide",
            action = LocalizedText.literal(actionTitle),
            facts = listOf(ApprovalFact(LocalizedText.literal("当前界面"), shortPkg(pkg))),
            digest = digest,
            rule = "safety.takeover_payment_lock",
            requiresPresence = true,
            createdAt = System.currentTimeMillis(),
            status = "pending",
        )
        controller.registerApprovalResume { ok -> deferred.complete(ok) }
        controller.requestApproval(apr)
        ai.sol.next.bg.SolBgTaskService.notifyConfirmationNeeded(app, actionTitle, detail)
        return try {
            onBeforeWait()
            withTimeoutOrNull(90_000L) { deferred.await() } == true
        } finally {
            ai.sol.next.bg.SolBgTaskService.clearConfirmationNotice(app)
            onAfterWait()
        }
    }

    private data class ActiveTakeoverLlm(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val protocol: String,
        val isBuiltInCharity: Boolean = false,
    )

    private fun resolveTakeoverLlm(): ActiveTakeoverLlm? {
        // Resolve via the single authoritative PrimaryRouteSnapshot FIRST so charity/custom/local
        // selection is strictly honored and NEVER cross-spends saved BYOK CC-Switch keys!
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        if (primary != null &&
            primary.baseUrl.isNotBlank() &&
            !SolCcSwitchStore.isPlaceholderEndpoint(primary.baseUrl) &&
            (primary.apiKey.isNotBlank() || primary.allowKeylessLocal)
        ) {
            return ActiveTakeoverLlm(
                baseUrl = primary.baseUrl,
                apiKey = primary.apiKey,
                model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(primary.model.ifBlank { "deepseek-flash" }, primary.baseUrl),
                protocol = primary.protocol,
                isBuiltInCharity = primary.isBuiltInCharity,
            )
        }
        val cfg = app.settings.primaryRouteConfig.value
        if (primary?.suppressCloudFallback == true ||
            primary?.isBuiltInCharity == true ||
            primary?.allowKeylessLocal == true ||
            cfg.isBuiltInCharity
        ) {
            return null
        }
        val visionCc = app.ccSwitch.activeVisionProfile()
        if (visionCc != null && app.ccSwitch.isProfileConfigured(visionCc)) {
            val mdl = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(visionCc.visionModel.ifBlank { visionCc.chatModel }.ifBlank { "deepseek-flash" }, visionCc.baseUrl)
            return ActiveTakeoverLlm(visionCc.baseUrl, visionCc.apiKey, mdl, visionCc.protocol)
        }
        val chatCc = app.ccSwitch.activeChatProfile()
        if (chatCc != null && app.ccSwitch.isProfileConfigured(chatCc)) {
            val mdl = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(chatCc.visionModel.ifBlank { chatCc.chatModel }.ifBlank { "deepseek-flash" }, chatCc.baseUrl)
            return ActiveTakeoverLlm(chatCc.baseUrl, chatCc.apiKey, mdl, chatCc.protocol)
        }
        return null
    }

    private fun isLikelyTextOnlyModel(model: String, baseUrl: String = ""): Boolean =
        ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownTextOnlyModel(model, baseUrl)

    private fun extractInstructionRedlines(goal: String, liveSteers: List<String>): String {
        val combined = buildList {
            add(goal)
            addAll(liveSteers)
        }
        val prohibitions = mutableListOf<String>()
        val exactConstraints = mutableListOf<String>()
        val prohibRegex = Regex("""((?:不要|别|切勿|禁止|严禁|勿|先别|暂不|停在)[^，。,;；！!\n]{1,28})""")
        val exactRegex = Regex("""((?:仅|只|必须|务必|严格按)[^，。,;；！!\n]{1,28}|[「『"“']([^「『"“'」』]{1,36})[」』"”'])""")
        for (src in combined) {
            prohibRegex.findAll(src).forEach { m -> prohibitions += m.groupValues[1].trim() }
            exactRegex.findAll(src).forEach { m -> exactConstraints += m.value.trim() }
        }
        return buildString {
            append("[📌 指令遵循红线]\n")
            append("- 严格按用户原话与最新纠偏执行；绝不违背「不要/仅/停在」边界；收到纠偏立即放弃旧计划改道；未完成全部要求前不要提前 done=true。\n")
            if (prohibitions.isNotEmpty()) {
                append("- 明确禁止/停止边界：").append(prohibitions.distinct().joinToString("；")).append("\n")
            }
            if (exactConstraints.isNotEmpty()) {
                append("- 必须严格保留的字面约束：").append(exactConstraints.distinct().take(8).joinToString("；")).append("\n")
            }
            if (liveSteers.isNotEmpty()) {
                append("- 【最高优先级实时纠偏（立即覆盖旧计划）】\n")
                liveSteers.forEachIndexed { idx, s -> append("  ").append(idx + 1).append(". ").append(s).append("\n") }
            }
        }
    }

    private fun checkUserProhibitionBoundary(
        goal: String,
        liveSteers: List<String>,
        op: String,
        targetLabel: String,
        reason: String,
    ): String? {
        if (op !in setOf("tap_id", "tap_text", "tap_xy", "multi_tap_xy", "long_press_id", "long_press_xy")) return null
        val userAll = (listOf(goal) + liveSteers).joinToString(" ").lowercase()
        val actionAll = "$targetLabel $reason".lowercase()
        if (Regex("""(不要发送|别发|不要发|先别发|切勿发送|禁止发送|仅草稿|只填不发|停在发送前|停在发布前)""").containsMatchIn(userAll) &&
            Regex("""(发送|发出去|发表|立即发布|发布笔记|发布作品|确认发布|send|post|publish)""", RegexOption.IGNORE_CASE).containsMatchIn(actionAll)
        ) {
            return "禁止自动发送/发布"
        }
        if (Regex("""(不要下单|别下单|不要付款|别付款|不要支付|别支付|不要购买|别买|停在结算前|停在支付前|停在下单前)""").containsMatchIn(userAll) &&
            Regex("""(下单|提交订单|去结算|结算|付款|支付|立即购买|确认购买|checkout|place\s+order|pay)""", RegexOption.IGNORE_CASE).containsMatchIn(actionAll)
        ) {
            return "禁止自动下单/付款"
        }
        if (Regex("""(不要删除|别删|不要删|切勿删除|禁止删除)""").containsMatchIn(userAll) &&
            Regex("""(删除|清空|移除|注销|delete|remove|clear\s+all)""", RegexOption.IGNORE_CASE).containsMatchIn(actionAll)
        ) {
            return "禁止自动删除"
        }
        if (Regex("""(不要提交|别提交|先别提交|切勿提交|停在提交前)""").containsMatchIn(userAll) &&
            Regex("""(提交|确认提交|立即提交|submit)""", RegexOption.IGNORE_CASE).containsMatchIn(actionAll)
        ) {
            return "禁止自动提交"
        }
        return null
    }

    private suspend fun queryTakeoverStep(
        llm: ActiveTakeoverLlm?,
        useMeshFallback: Boolean,
        goal: String,
        targetAppHint: String,
        pkg: String,
        surfaceKind: GameSurfaceKind,
        snap: UiSnapshot?,
        ocrBoxes: List<ai.sol.next.vision.OcrBox>,
        gridJpegB64: String?,
        rawJpegB64: String? = null,
        screenW: Int,
        screenH: Int,
        history: List<String>,
        stuck: Boolean,
        round: Int,
        maxRounds: Int,
        liveSteers: List<String> = emptyList(),
    ): TakeoverPlan? {
        val elementsText = buildString {
            snap?.elements?.take(60)?.forEach { el ->
                val lbl = el.displayName.trim()
                if (lbl.isNotEmpty() || el.editable || el.clickable) {
                    val tags = buildList {
                        if (el.editable) add("edit")
                        if (el.clickable) add("tap")
                        if (el.checked) add("checked")
                        if (el.focused) add("focus")
                    }.joinToString(",")
                    append("#").append(el.id)
                        .append("[").append(el.role)
                        .append(if (tags.isNotEmpty()) "/$tags" else "").append("]")
                        .append(" ").append(lbl.take(48))
                        .append(" (").append(el.bounds.centerX).append(",").append(el.bounds.centerY).append(")\n")
                }
            }
        }
        val ocrText = buildString {
            ocrBoxes.take(45).forEach { b ->
                append("- \"").append(b.text.trim().take(40)).append("\" @ (")
                    .append(b.xNorm).append(",").append(b.yNorm).append(")\n")
            }
        }
        val isGame = surfaceKind != GameSurfaceKind.STANDARD_UI
        val isShortVideo = pkg.lowercase() in SHORT_VIDEO_PKGS
        val orientation = if (screenW > screenH) "横屏 ${screenW}×${screenH}" else "竖屏 ${screenW}×${screenH}"
        val gameRules = when {
            isGame -> """
                【游戏接管专项模式：${surfaceKind.labelZh}（第 ${round + 1}/$maxRounds 轮 · $orientation）】
                - 游戏画面是 Canvas/WebGL，请优先使用精确归一化坐标(0..1000)：
                  * tap_xy(x,y): 点按按钮/卡牌/棋子/目标（可直接使用下方端侧检测的🎮游戏视觉热区或🔥动态变化热区坐标）；
                  * multi_tap_xy(x,y,repeat): 连点升级/攻击；
                  * long_press_xy(x,y,durationMs): 蓄力跳/长按技能；
                  * swipe_xy(x,y,x2,y2,durationMs): 消消乐交换/2048/跑酷/切水果/拉弓；
                  * drag_xy(x,y,x2,y2,durationMs): 零回弹精准拖拽（合成/塔防布阵/自走棋/卡牌拖放）。
                - 单轮可规划 1-5 个连贯游戏组合动作，持续推进直到本局通关/胜利/完成目标才设 done=true（切勿玩一两步就提前结束！）。
                - 绝不要点击右上角小程序关闭胶囊(x>=835,y<=115)，也不要调用 open_app 或 home 退出游戏！
                - 遇到广告复活/充值弹窗：不充值不付款，优先点「跳过」「放弃复活」「关闭」「×」或「领取免费奖励」继续游戏。
            """.trimIndent()
            isShortVideo -> """
                【抖音/短视频互动专项模式（第 ${round + 1}/$maxRounds 轮 · $orientation）】
                - 可直接依据下方【🎵 抖音/短视频精确交互坐标 (0..999)】与【无障碍控件】精确执行：
                  * 点赞前务必核对像素状态：[❤️ 已赞] 时切勿再次点击红心导致取消点赞！未赞时可用 tap_xy 点红心或 multi_tap_xy(500,480,repeat=2) 双击点赞；
                  * 收藏前核对 [⭐ 已收藏] vs [☆ 未收藏]；
                  * 评论时先点评论按钮打开评论抽屉 -> 点评论输入框 -> type_current/type_id 输入文案 -> 若用户未禁止发送再点发送；
                  * 刷下一个视频用 swipe_xy(500,780 -> 500,220)；返回上一个用 swipe_xy(500,260 -> 500,780)。
                - 如用户询问当前视频内容，请结合【画面文案/字幕/实时语音转写】直接在 done summary 中回答。
            """.trimIndent()
            else -> """
                规则：
                1. 优先用控件 #id（tap_id / type_id），若画面无控件或为画布则使用 tap_xy/swipe_xy/drag_xy(0..1000)。
                2. 单轮可串联 1-3 个连贯动作（如先 type_id 再 tap_id 发送）。
                3. 遇到支付/付款/转账/提交订单/删除账号，绝不直接确认。
                4. 若目标不在当前屏，先 scroll_down 寻找；若已卡住(stuck=true)，换思路或 back/scroll。
            """.trimIndent()
        }
        val redlines = extractInstructionRedlines(goal, liveSteers)
        val sys = """
            你是 Android 当前屏幕极速接管与游戏/短视频全自动操控引擎。即使在纯文本模型下，你也能根据端侧视觉热区、帧间动态坐标、红心/金星像素状态、OCR 与无障碍树精准完成玩游戏、看视频、抖音互动等全部操作！
            严格按用户原话与最新纠偏执行；绝不违背「不要/仅/停在」边界；收到纠偏立即放弃旧计划改道；未完成全部要求前不要提前 done=true。
            只输出严格 JSON（禁止 Markdown 代码块）：
            {"focus":"一句话当前动作","done":false,"summary":"仅 done=true 时填结果","actions":[{"op":"tap_id|tap_text|tap_xy|multi_tap_xy|long_press_id|long_press_xy|swipe_xy|drag_xy|type_id|type_current|scroll_down|scroll_up|back|home|open_app|wait|done|ask_user","id":0,"x":-1,"y":-1,"x2":-1,"y2":-1,"durationMs":260,"repeat":1,"text":"","clearFirst":false,"app":"","reason":""}]}
            $gameRules
        """.trimIndent()
        val baseUser = buildString {
            append("目标：").append(goal).append("\n")
            append(redlines)
            if (targetAppHint.isNotBlank()) append("目标应用提示：").append(targetAppHint).append("\n")
            append("当前前台包名：").append(pkg).append(" · 场景：").append(surfaceKind.labelZh).append(" · ").append(orientation).append("\n")
            val adaptiveRsiHint = ai.sol.next.core.rsi.SolUniversalRsiSkillAtlas.formatAdaptiveRsiBlock(goal, pkg, maxChars = 480)
            if (adaptiveRsiHint.isNotBlank()) append(adaptiveRsiHint).append("\n")
            if (stuck) append("警告：连续两轮画面无变化！请果断切换操作坐标、关闭遮挡弹窗或点击新目标。\n")
            if (history.isNotEmpty()) append("最近已执行：\n").append(history.joinToString("\n") { "- $it" }).append("\n")
            if (elementsText.isNotBlank()) append("无障碍控件：\n").append(elementsText)
            if (ocrText.isNotBlank()) append("画面 OCR 文字与坐标 (0..1000)：\n").append(ocrText)
        }
        val visionUser = if (gridJpegB64 != null) {
            baseUser + "附图已叠加 0..1000 蓝色坐标网格，请直接据此输出精确 (x,y)。\n"
        } else baseUser

        val distillSourceB64 = rawJpegB64 ?: gridJpegB64
        suspend fun buildTextEnrichedUser(): String {
            if (distillSourceB64.isNullOrBlank()) return baseUser
            val dossier = runCatching {
                app.omniBridge.distillImageForTextModel(
                    imageBase64 = distillSourceB64,
                    mime = "image/jpeg",
                    userQuestion = "$goal | pkg=$pkg",
                    allowCloudSidecar = false,
                )
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault("")
            return if (dossier.isNotBlank()) {
                buildString {
                    append(baseUser)
                    append("\n【👁️ 端侧多模态视觉蒸馏档案（供纯文本模型精准玩游戏/看视频/抖音互动）】\n")
                    append(dossier.take(3_600))
                    append("\n")
                }
            } else {
                baseUser
            }
        }

        // Fallback via Private Edition / Built-in `app.mesh` when no BYOK profile is set!
        if (llm == null && useMeshFallback) {
            val meshVisionOk = app.mesh.isNativeVisionSupported(ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL)
            val effectiveUser = if (!meshVisionOk) buildTextEnrichedUser() else visionUser
            val effectiveImg = if (meshVisionOk) gridJpegB64 else null
            return runCatching {
                val comp = app.mesh.streamChat(
                    modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                    messages = listOf(
                        ai.sol.next.core.net.SolMeshClient.ChatMessage(role = "system", content = sys),
                        ai.sol.next.core.net.SolMeshClient.ChatMessage(
                            role = "user",
                            content = effectiveUser,
                            imageBase64Png = effectiveImg,
                            imageMime = "image/jpeg",
                        ),
                    ),
                    reasoningEffort = "minimal",
                )
                parseTakeoverPlanJson(comp.text)
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        }
        val activeLlm = llm ?: return null

        val modelSupportsVision = !isLikelyTextOnlyModel(activeLlm.model, activeLlm.baseUrl) &&
            app.mesh.isNativeVisionSupported(activeLlm.model, activeLlm.baseUrl)
        val tryWithImage = gridJpegB64 != null && modelSupportsVision
        if (tryWithImage) {
            val visionPlan = postChatForPlan(activeLlm, sys, visionUser, gridJpegB64)
            if (visionPlan != null) return visionPlan
        }
        // Pure text-only model OR vision endpoint rejected image_url (e.g. HTTP 400):
        // Automatically distill Game Hotspots + Motion Delta + Douyin Controls & Pixel State + Audio + OCR into rich pure text!
        val enrichedTextUser = buildTextEnrichedUser()
        return postChatForPlan(activeLlm, sys, enrichedTextUser, imageJpegB64 = null)
    }

    private suspend fun postChatForPlan(
        llm: ActiveTakeoverLlm,
        sys: String,
        user: String,
        imageJpegB64: String?,
    ): TakeoverPlan? {
        val content = postMultimodalLlmText(
            llm = llm,
            sys = sys,
            user = user,
            imageJpegB64 = imageJpegB64,
            maxTokens = 1024,
            temperature = 0.12,
        ) ?: return null
        return parseTakeoverPlanJson(content)
    }

    private suspend fun executeCancellableRequest(request: Request): String? =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val raw = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.string().orEmpty()
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (cont.isActive) cont.resume(raw)
                }
            })
        }

    /**
     * Multi-protocol cancellable LLM caller honoring Anthropic Messages (`/messages`), Gemini Native (`:generateContent`),
     * OpenAI Responses (`/responses`), and OpenAI Chat Completions (`/chat/completions`).
     * Cancels the in-flight OkHttp call immediately on coroutine cancellation, and omits `temperature`/`max_tokens`
     * on OpenAI `o1`/`o3`/`o4`/`gpt-5` reasoning models!
     */
    private suspend fun postMultimodalLlmText(
        llm: ActiveTakeoverLlm,
        sys: String,
        user: String,
        imageJpegB64: String?,
        maxTokens: Int,
        temperature: Double,
    ): String? {
        val protoLow = llm.protocol.trim().lowercase()
        val urlLow = llm.baseUrl.trim().lowercase()
        val mLower = llm.model.trim().lowercase()
        val configuredEffort = app.settings.deepseekEffort.value.trim().lowercase().ifBlank { "low" }
        val wireThinking = ai.sol.next.core.v2.SolAnyModelMasterEngine.resolveWireThinking(
            baseUrl = llm.baseUrl,
            model = llm.model,
            userThinkingIntensity = configuredEffort,
            protocol = llm.protocol,
        )
        val isOpenAiReasoning = wireThinking.useMaxCompletionTokens ||
            mLower.startsWith("o1") || mLower.startsWith("o3") || mLower.startsWith("o4") ||
            mLower.contains("/o1") || mLower.contains("/o3") || mLower.contains("/o4") ||
            mLower.contains("gpt-5")
        val isReasoningModel = isOpenAiReasoning ||
            wireThinking.family == ai.sol.next.core.v2.SolAnyModelMasterEngine.ModelFamily.OPENAI_RESPONSES ||
            mLower.contains("reasoner") || mLower.contains("deepseek-r1") ||
            mLower.contains("qwq") || mLower.contains("thinking") || mLower.contains("z1")
        val effectiveMaxTokens = if (isReasoningModel) maxTokens.coerceAtLeast(2048) else maxTokens.coerceAtLeast(512)

        val isGeminiNative = (protoLow == "gemini" ||
            (urlLow.contains("generativelanguage.googleapis.com") && !urlLow.contains("/openai")))
        if (isGeminiNative) {
            val cleanBase = llm.baseUrl.trim().trimEnd('/').removeSuffix("/v1").removeSuffix("/v1beta")
            val version = if (urlLow.contains("/v1/") || urlLow.endsWith("/v1")) "v1" else "v1beta"
            val encodedModel = android.net.Uri.encode(llm.model.removePrefix("models/"))
            val endpoint = "$cleanBase/$version/models/$encodedModel:generateContent"
            val body = buildJsonObject {
                if (sys.isNotBlank()) {
                    put("systemInstruction", buildJsonObject {
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", sys) }) })
                    })
                }
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", user) })
                            if (imageJpegB64 != null) {
                                add(buildJsonObject {
                                    put("inlineData", buildJsonObject {
                                        put("mimeType", "image/jpeg")
                                        put("data", imageJpegB64)
                                    })
                                })
                            }
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("temperature", temperature)
                    put("maxOutputTokens", effectiveMaxTokens)
                    val isGeminiThinkingCapable = !mLower.contains("gemini-1.") &&
                        !mLower.contains("gemini-2.0-flash-lite") &&
                        (mLower.contains("gemini-2.5") || mLower.contains("gemini-3") ||
                            mLower.contains("flash") || mLower.contains("pro") || mLower.contains("thinking"))
                    if (isGeminiThinkingCapable) {
                        val budget = when (wireThinking.effectiveLevel) {
                            "max" -> 8192
                            "high" -> 4096
                            "medium" -> 1024
                            "none" -> if (mLower.contains("pro") && !mLower.contains("flash")) 128 else 0
                            else -> if (mLower.contains("pro") && !mLower.contains("flash")) 256 else 0
                        }
                        put("thinkingConfig", buildJsonObject { put("thinkingBudget", budget) })
                    }
                })
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON_MEDIA))
            if (llm.apiKey.isNotBlank()) reqBuilder.header("x-goog-api-key", llm.apiKey)
            val raw = executeCancellableRequest(reqBuilder.build()) ?: return null
            return runCatching {
                val parts = json.parseToJsonElement(raw).jsonObject["candidates"]?.jsonArray
                    ?.firstOrNull()?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                parts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")
                    ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it) }
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        val wire = SolProviderGateway.resolveWireProtocol(llm.baseUrl, llm.protocol, llm.model)
        val normBase = SolProviderGateway.normalizeGatewayBaseUrl(llm.baseUrl).trimEnd('/')

        if (wire == SolProviderGateway.PROTO_ANTHROPIC) {
            val endpoint = "$normBase/messages"
            val body = buildJsonObject {
                put("model", llm.model)
                put("max_tokens", effectiveMaxTokens)
                if (wireThinking.allowTemperature) put("temperature", temperature)
                if (sys.isNotBlank()) put("system", sys)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        if (imageJpegB64 != null) {
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "image")
                                    put("source", buildJsonObject {
                                        put("type", "base64")
                                        put("media_type", "image/jpeg")
                                        put("data", imageJpegB64)
                                    })
                                })
                                add(buildJsonObject { put("type", "text"); put("text", user) })
                            })
                        } else {
                            put("content", user)
                        }
                    })
                })
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("anthropic-version", "2023-06-01")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON_MEDIA))
            if (llm.apiKey.isNotBlank()) {
                reqBuilder.header("x-api-key", llm.apiKey)
                if (!normBase.contains("api.anthropic.com", ignoreCase = true)) {
                    reqBuilder.header("Authorization", "Bearer ${llm.apiKey}")
                }
            }
            val raw = executeCancellableRequest(reqBuilder.build()) ?: return null
            return runCatching {
                val blocks = json.parseToJsonElement(raw).jsonObject["content"]?.jsonArray
                blocks?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")
                    ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it) }
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        if (wire == SolProviderGateway.PROTO_OPENAI_RESPONSES) {
            val endpoint = "$normBase/responses"
            val body = buildJsonObject {
                put("model", llm.model)
                if (sys.isNotBlank()) put("instructions", sys)
                put("max_output_tokens", effectiveMaxTokens)
                if (isReasoningModel) {
                    val responsesEffort = wireThinking.responsesReasoningEffort
                        ?: wireThinking.effectiveLevel.takeUnless { it == "none" }
                        ?: "low"
                    put("reasoning", buildJsonObject { put("effort", responsesEffort) })
                }
                put("input", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "input_text"); put("text", user) })
                            if (imageJpegB64 != null) {
                                add(buildJsonObject {
                                    put("type", "input_image")
                                    put("image_url", "data:image/jpeg;base64,$imageJpegB64")
                                })
                            }
                        })
                    })
                })
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON_MEDIA))
            if (llm.apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${llm.apiKey}")
            val raw = executeCancellableRequest(reqBuilder.build()) ?: return null
            return runCatching {
                val obj = json.parseToJsonElement(raw).jsonObject
                val direct = obj["output_text"]?.jsonPrimitive?.contentOrNull
                    ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it) }
                if (!direct.isNullOrBlank()) return@runCatching direct
                obj["output"]?.jsonArray?.flatMap { item ->
                    item.jsonObject["content"]?.jsonArray.orEmpty()
                }?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")
                    ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it) }
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        val url = "$normBase/chat/completions"
        val body = buildJsonObject {
            put("model", llm.model)
            if (!isOpenAiReasoning && wireThinking.allowTemperature) {
                put("temperature", temperature)
            }
            if (isOpenAiReasoning) {
                put("max_completion_tokens", effectiveMaxTokens)
            } else {
                put("max_tokens", effectiveMaxTokens)
            }
            wireThinking.openAiReasoningEffort?.let { put("reasoning_effort", it) }
            wireThinking.qwenEnableThinking?.let { put("enable_thinking", it) }
            wireThinking.ollamaThink?.let { put("think", it) }
            wireThinking.vendorThinkingType?.let { t ->
                put("thinking", buildJsonObject { put("type", t) })
            }
            put("messages", buildJsonArray {
                if (sys.isNotBlank()) {
                    add(buildJsonObject { put("role", "system"); put("content", sys) })
                }
                add(buildJsonObject {
                    put("role", "user")
                    if (imageJpegB64 != null) {
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", user) })
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,$imageJpegB64") })
                            })
                        })
                    } else {
                        put("content", user)
                    }
                })
            })
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA))
        if (llm.apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${llm.apiKey}")
        val raw = executeCancellableRequest(reqBuilder.build()) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            if (llm.isBuiltInCharity) {
                val usage = root["usage"] as? kotlinx.serialization.json.JsonObject
                val pTok = (usage?.get("prompt_tokens") as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.toLong() ?: 0L
                val cTok = (usage?.get("completion_tokens") as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.toLong() ?: 0L
                if (pTok > 0L || cTok > 0L) {
                    app.settings.recordCharityUsage(pTok, cTok)
                    app.trialGateway.syncBuiltInCharityQuota(app)
                }
            }
            root["choices"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                ?.let { ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(it) }
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun parseTakeoverPlanJson(content: String): TakeoverPlan? {
        val stripped = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(content)
        val cleanJson = stripped.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val slice = ai.sol.next.core.net.SolUniversalModelAdapter.extractFirstJsonObject(cleanJson) ?: return null
        return runCatching { json.decodeFromString<TakeoverPlan>(slice) }.getOrNull()
    }

    private fun shortPkg(pkg: String): String =
        pkg.substringAfterLast('.').ifBlank { "当前屏幕" }

    companion object {
        private const val MAX_TAKEOVER_ROUNDS = 45
        private const val MAX_TAKEOVER_STEPS = 80
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val PURE_NAVIGATION_OPS = setOf(
            "back", "home", "scroll_down", "scroll_up", "wait", "open_app", "swipe_xy", "pinch_xy",
        )
        // Strict full-string match ONLY so substrings like "立即支付（超时自动取消）" can NEVER bypass confirmation!
        private val EXACT_SAFE_EXIT_LABEL_REGEX = Regex(
            """^(取消付款|取消支付|取消订单|放弃付款|放弃支付|暂不支付|不买了|返回|关闭|取消|cancel|back|close|dismiss)$""",
            RegexOption.IGNORE_CASE,
        )
        // NEVER strip 支付宝 or 微信支付 — only genuinely read-only settings/history labels!
        private val BENIGN_PAYMENT_PHRASES_REGEX = Regex(
            """(支付方式|支付设置|支付管理|支付保护|退款进度|账单明细|交易记录)""",
            RegexOption.IGNORE_CASE,
        )
        private val PAYMENT_ACTION_REGEX = Regex(
            """(支付宝|微信支付|alipay|wechat\s*pay|支付|付款|立即支付|确认付款|免密|转账|发红包|提交订单|去结算|立即购买|确认下单|充值|内购|pay\s*now|checkout|place\s+order|transfer)""",
            RegexOption.IGNORE_CASE,
        )
        private val PAYMENT_SCREEN_PROCEED_REGEX = Regex(
            """(继续|确认|确定|提交|下一步|同意并|pay|submit|confirm|continue|proceed|checkout|order|ok)""",
            RegexOption.IGNORE_CASE,
        )
        private val CAPTCHA_SCREEN_REGEX = Regex(
            """(请完成安全验证|滑动验证|拖动滑块|向右滑动完成拼图|人机验证|行为验证|图形验证码|点选验证码|旋转图片完成验证|请依次点击|recaptcha|hcaptcha|turnstile|geetest|verify\s+you\s+are\s+human|i'?m\s+not\s+a\s+robot|security\s+verification)""",
            RegexOption.IGNORE_CASE,
        )
        private val GAME_INTENT_REGEX = Regex(
            """(游戏|小游戏|小程序|网页游戏|h5|帮我玩|代玩|托管|玩一局|玩一下|玩完|打一局|过关|闯关|推图|刷本|消消乐|合成|打怪|下棋|连点|挂机|抽卡|跳一跳|2048|跑酷|塔防|斗地主|麻将|自走棋|金铲铲|羊了个羊|play\s+game|minigame)""",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_EXIT_REGEX = Regex("""(关闭小程序|退出游戏|退出小程序|关闭游戏|返回桌面|离开游戏|exit\s+game|close\s+game)""", RegexOption.IGNORE_CASE)
        private val BROWSER_PKG_HINTS = listOf(
            "chrome", "edge", "browser", "quark", "via", "ucmobile", "firefox", "opera", "brave", "vivaldi", "webview", "mtt",
        )
        private val GAME_PKG_HINTS = listOf(
            "tmgp", "mihoyo", "supercell", "unity", "cocos", "minigame", "popcap", "happyelements", "netease.g", "game",
        )
        private val SHORT_VIDEO_PKGS = setOf(
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "com.xingin.xhs",
            "tv.danmaku.bili",
            "com.google.android.youtube",
        )
    }
}
