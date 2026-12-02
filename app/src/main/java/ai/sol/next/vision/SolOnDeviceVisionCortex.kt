/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import ai.sol.next.os.SolAdpfEngine
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * **Sol Next v9.5.5 — Bundled Multi-Core On-Device Neural Visual Cortex**
 *
 * Empowers ANY **pure text-only LLM** (DeepSeek, Qwen-Text, GLM, Llama, local Ollama) with
 * genuine 100% on-device neural vision running **concurrently across multi-core ADPF threads**
 * (zero cloud VLM dependency, zero Play Services download):
 *  1. **400-Class Neural Image Labeling** — semantic scene/content/activity understanding (food, pets,
 *     gaming, fashion, travel, electronics, indoor/outdoor, vehicles, sports, etc.) with bilingual labels.
 *  2. **Neural Multi-Object Detection & Localization** — exact normalized `0..999` bounding boxes and
 *     center click coordinates for up to 5 foreground subjects/products/characters.
 *  3. **Neural Face & Portrait Detection** — exact head bounding boxes, expanded upper-body portrait
 *     crop boxes, smile/eyes-open emotion cues, and head pose (frontal/profile) for Douyin/video
 *     understanding and pixel-perfect portrait screenshot cropping.
 *  4. **Bundled Multi-Format Barcode / QR Decoder** — QR, Code128, EAN, UPC, DataMatrix.
 */
object SolOnDeviceVisionCortex {

    data class SceneTag(
        val labelEn: String,
        val labelZh: String,
        val confidencePct: Int,
    )

    data class DetectedVisualObject(
        val category: String,
        val confidencePct: Int,
        val cx: Int,
        val cy: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    )

    data class DetectedPortraitFace(
        val cx: Int,
        val cy: Int,
        val headBox: IntArray,     // [x1, y1, x2, y2] in 0..999
        val portraitBox: IntArray, // Expanded head+shoulders box in 0..999
        val smilingPct: Int,
        val headPoseZh: String,
    )

    data class VisualCortexReport(
        val sceneTags: List<SceneTag>,
        val objects: List<DetectedVisualObject>,
        val faces: List<DetectedPortraitFace>,
        val barcodes: List<String>,
        val elapsedMs: Long,
    ) {
        val isEmpty: Boolean
            get() = sceneTags.isEmpty() && objects.isEmpty() && faces.isEmpty() && barcodes.isEmpty()

        fun formatForTextModel(): String = buildString {
            if (sceneTags.isNotEmpty()) {
                val tagLine = sceneTags.take(10).joinToString(" · ") { t ->
                    if (t.labelZh.isNotBlank() && t.labelZh != t.labelEn) "${t.labelZh}(${t.labelEn} ${t.confidencePct}%)"
                    else "${t.labelEn}(${t.confidencePct}%)"
                }
                appendLine("【端侧神经视觉语义 (400类)】$tagLine")
            }
            if (faces.isNotEmpty()) {
                appendLine("【端侧人物与表情精确定位 (0..999)】")
                faces.take(4).forEachIndexed { idx, f ->
                    val expr = when {
                        f.smilingPct >= 65 -> "微笑(${f.smilingPct}%)"
                        f.smilingPct >= 30 -> "微表情"
                        else -> "自然/专注"
                    }
                    appendLine("  人物#${idx + 1}: 中心@(${f.cx},${f.cy}) 人脸框[${f.headBox.joinToString(",")}] 半身框[${f.portraitBox.joinToString(",")}] ${f.headPoseZh}·$expr")
                }
            }
            if (objects.isNotEmpty()) {
                appendLine("【端侧多主体目标框定位 (0..999)】")
                objects.take(5).forEachIndexed { idx, o ->
                    appendLine("  主体#${idx + 1}[${o.category} ${o.confidencePct}%]: 点击中心@(${o.cx},${o.cy}) 框[${o.left},${o.top},${o.right},${o.bottom}]")
                }
            }
            if (barcodes.isNotEmpty()) {
                appendLine("【端侧高精度二维码/条码】${barcodes.take(3).joinToString(" | ")}")
            }
        }.trim()
    }

    private class RefCountedBitmap(val bitmap: Bitmap, private val owned: Boolean) {
        private val refs = AtomicInteger(if (owned) 1 else 0)
        fun retain(): Boolean {
            if (!owned) return !bitmap.isRecycled
            while (true) {
                val c = refs.get()
                if (c <= 0 || bitmap.isRecycled) return false
                if (refs.compareAndSet(c, c + 1)) return true
            }
        }
        fun release() {
            if (!owned) return
            if (refs.decrementAndGet() == 0 && !bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
        }
    }

    private val imageLabeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.52f)
                .build(),
        )
    }

    private val objectDetector by lazy {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build(),
        )
    }

    private val faceDetector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.08f)
                .build(),
        )
    }

    private val barcodeScanner by lazy { BarcodeScanning.getClient() }

    /**
     * Runs ALL 4 bundled ML Kit neural models **concurrently** across multi-core ADPF threads
     * on a privately-owned software ARGB bitmap (zero recycled-bitmap race conditions).
     * Each detector publishes into its own concurrent result slot so one slow detector
     * NEVER discards completed face, object, label, or barcode results at the deadline.
     */
    suspend fun analyzeFullCortex(
        source: Bitmap,
        includeBarcodes: Boolean = true,
        timeoutMs: Long = 1_400L,
    ): VisualCortexReport = runDetectorsBounded(
        source = source,
        includeLabels = true,
        includeObjects = true,
        includeFaces = true,
        includeBarcodes = includeBarcodes,
        timeoutMs = timeoutMs,
    )

    /**
     * Lean subject-crop path running ONLY face + object detection (skips unused image labeling
     * and barcode scanning) while preserving partial completed results at the deadline.
     */
    suspend fun analyzeForSubjectCrop(
        source: Bitmap,
        timeoutMs: Long = 1_100L,
    ): VisualCortexReport = runDetectorsBounded(
        source = source,
        includeLabels = false,
        includeObjects = true,
        includeFaces = true,
        includeBarcodes = false,
        timeoutMs = timeoutMs,
    )

    private suspend fun runDetectorsBounded(
        source: Bitmap,
        includeLabels: Boolean,
        includeObjects: Boolean,
        includeFaces: Boolean,
        includeBarcodes: Boolean,
        timeoutMs: Long,
    ): VisualCortexReport = withContext(SolAdpfEngine.visionOcrDispatcher) {
        SolAdpfEngine.pulseCpuLoadUp()
        val t0 = SystemClock.elapsedRealtime()
        if (source.isRecycled || source.width < 16 || source.height < 16) {
            return@withContext VisualCortexReport(emptyList(), emptyList(), emptyList(), emptyList(), 1L)
        }
        val prepared = prepareOwnedSoftwareBitmap(source, maxSide = 1280)
            ?: return@withContext VisualCortexReport(emptyList(), emptyList(), emptyList(), emptyList(), 1L)
        val lease = RefCountedBitmap(prepared, owned = true)
        val w = prepared.width.coerceAtLeast(1)
        val h = prepared.height.coerceAtLeast(1)
        val safeTimeoutMs = timeoutMs.coerceAtLeast(100L)
        val sceneTagsSlot = AtomicReference<List<SceneTag>>(emptyList())
        val objectsSlot = AtomicReference<List<DetectedVisualObject>>(emptyList())
        val facesSlot = AtomicReference<List<DetectedPortraitFace>>(emptyList())
        val barcodesSlot = AtomicReference<List<String>>(emptyList())
        try {
            withTimeoutOrNull(safeTimeoutMs) {
                coroutineScope {
                    val jobs = ArrayList<Job>(4)
                    if (includeLabels) {
                        jobs += launch {
                            val res = withTimeoutOrNull(safeTimeoutMs) { runImageLabeling(lease) }
                            if (!res.isNullOrEmpty()) sceneTagsSlot.set(res)
                        }
                    }
                    if (includeObjects) {
                        jobs += launch {
                            val res = withTimeoutOrNull(safeTimeoutMs) { runObjectDetection(lease, w, h) }
                            if (!res.isNullOrEmpty()) objectsSlot.set(res)
                        }
                    }
                    if (includeFaces) {
                        jobs += launch {
                            val res = withTimeoutOrNull(safeTimeoutMs) { runFaceDetection(lease, w, h) }
                            if (!res.isNullOrEmpty()) facesSlot.set(res)
                        }
                    }
                    if (includeBarcodes) {
                        jobs += launch {
                            val res = withTimeoutOrNull(safeTimeoutMs) { runBarcodeScan(lease) }
                            if (!res.isNullOrEmpty()) barcodesSlot.set(res)
                        }
                    }
                    jobs.forEach { it.join() }
                }
            }
            VisualCortexReport(
                sceneTags = sceneTagsSlot.get(),
                objects = objectsSlot.get(),
                faces = facesSlot.get(),
                barcodes = barcodesSlot.get(),
                elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
            )
        } finally {
            lease.release()
        }
    }

    /**
     * Returns a neural-grounded `[x1, y1, x2, y2]` (`0..1000`) crop box for portrait/subject screenshot requests
     * even when running a 100% pure-text model with ZERO Vision Sidecar configured!
     */
    suspend fun detectBestPortraitOrSubjectBox(source: Bitmap, hint: String): IntArray? {
        val report = analyzeForSubjectCrop(source, timeoutMs = 1_100L)
        val wantsPerson = Regex("(人|脸|自拍|头像|主播|小姐姐|小哥哥|美女|帅哥|人物|他|她|肖像|半身|person|face|portrait)", RegexOption.IGNORE_CASE)
            .containsMatchIn(hint)
        if (report.faces.isNotEmpty() && (wantsPerson || report.objects.isEmpty())) {
            val picked = when {
                hint.contains("左") -> report.faces.minByOrNull { it.cx }
                hint.contains("右") -> report.faces.maxByOrNull { it.cx }
                else -> report.faces.maxByOrNull { (it.headBox[2] - it.headBox[0]) * (it.headBox[3] - it.headBox[1]) }
            }
            if (picked != null) return picked.portraitBox
        }
        if (report.objects.isNotEmpty()) {
            val picked = when {
                hint.contains("左") -> report.objects.minByOrNull { it.cx }
                hint.contains("右") -> report.objects.maxByOrNull { it.cx }
                hint.contains("上") -> report.objects.minByOrNull { it.cy }
                hint.contains("下") -> report.objects.maxByOrNull { it.cy }
                else -> report.objects.maxByOrNull { (it.right - it.left) * (it.bottom - it.top) }
            }
            if (picked != null) {
                return intArrayOf(picked.left, picked.top, picked.right, picked.bottom)
            }
        }
        return report.faces.firstOrNull()?.portraitBox
    }

    private fun prepareOwnedSoftwareBitmap(source: Bitmap, maxSide: Int): Bitmap? = runCatching {
        val soft = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        }
        val longest = maxOf(soft.width, soft.height).coerceAtLeast(1)
        val result = if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest.toFloat()
            val nw = (soft.width * scale).roundToInt().coerceAtLeast(32)
            val nh = (soft.height * scale).roundToInt().coerceAtLeast(32)
            Bitmap.createScaledBitmap(soft, nw, nh, true)
        } else {
            soft.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (soft !== source && soft !== result && !soft.isRecycled) soft.recycle()
        result
    }.getOrNull()

    private suspend fun runImageLabeling(lease: RefCountedBitmap): List<SceneTag> {
        if (!lease.retain()) return emptyList()
        return suspendCancellableCoroutine { cont ->
            runCatching {
                val img = InputImage.fromBitmap(lease.bitmap, 0)
                imageLabeler.process(img)
                    .addOnSuccessListener { labels ->
                        val out = labels.sortedByDescending { it.confidence }.take(12).map { l ->
                            val en = l.text.trim()
                            SceneTag(
                                labelEn = en,
                                labelZh = translateLabelZh(en),
                                confidencePct = (l.confidence * 100f).roundToInt().coerceIn(1, 100),
                            )
                        }
                        if (cont.isActive) cont.resume(out)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                    .addOnCompleteListener { lease.release() }
            }.onFailure {
                lease.release()
                if (cont.isActive) cont.resume(emptyList())
            }
        }
    }

    private suspend fun runObjectDetection(lease: RefCountedBitmap, w: Int, h: Int): List<DetectedVisualObject> {
        if (!lease.retain()) return emptyList()
        return suspendCancellableCoroutine { cont ->
            runCatching {
                val img = InputImage.fromBitmap(lease.bitmap, 0)
                objectDetector.process(img)
                    .addOnSuccessListener { objs ->
                        val out = objs.mapNotNull { obj ->
                            val b = obj.boundingBox
                            if (b.right <= 0 || b.bottom <= 0 || b.left >= w || b.top >= h ||
                                b.right <= b.left || b.bottom <= b.top
                            ) {
                                return@mapNotNull null
                            }
                            val spanW = (w - 1).coerceAtLeast(1).toFloat()
                            val spanH = (h - 1).coerceAtLeast(1).toFloat()
                            val l = (b.left * 999f / spanW).roundToInt().coerceIn(0, 998)
                            val t = (b.top * 999f / spanH).roundToInt().coerceIn(0, 998)
                            val r = (b.right * 999f / spanW).roundToInt().coerceIn(l + 1, 999)
                            val bot = (b.bottom * 999f / spanH).roundToInt().coerceIn(t + 1, 999)
                            if (r - l < 25 || bot - t < 25) return@mapNotNull null
                            val topLabel = obj.labels.maxByOrNull { it.confidence }
                            val rawCat = topLabel?.text?.trim().orEmpty().ifBlank { "前景主体" }
                            val catZh = translateLabelZh(rawCat).ifBlank { rawCat }
                            val conf = ((topLabel?.confidence ?: 0.72f) * 100f).roundToInt().coerceIn(1, 100)
                            DetectedVisualObject(
                                category = catZh,
                                confidencePct = conf,
                                cx = (l + r) / 2,
                                cy = (t + bot) / 2,
                                left = l,
                                top = t,
                                right = r,
                                bottom = bot,
                            )
                        }.sortedByDescending { (it.right - it.left) * (it.bottom - it.top) }.take(6)
                        if (cont.isActive) cont.resume(out)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                    .addOnCompleteListener { lease.release() }
            }.onFailure {
                lease.release()
                if (cont.isActive) cont.resume(emptyList())
            }
        }
    }

    private suspend fun runFaceDetection(lease: RefCountedBitmap, w: Int, h: Int): List<DetectedPortraitFace> {
        if (!lease.retain()) return emptyList()
        return suspendCancellableCoroutine { cont ->
            runCatching {
                val img = InputImage.fromBitmap(lease.bitmap, 0)
                faceDetector.process(img)
                    .addOnSuccessListener { faces ->
                        val out = faces.mapNotNull { face ->
                            val b = face.boundingBox
                            if (b.right <= 0 || b.bottom <= 0 || b.left >= w || b.top >= h ||
                                b.right <= b.left || b.bottom <= b.top
                            ) {
                                return@mapNotNull null
                            }
                            val spanW = (w - 1).coerceAtLeast(1).toFloat()
                            val spanH = (h - 1).coerceAtLeast(1).toFloat()
                            val l = (b.left * 999f / spanW).roundToInt().coerceIn(0, 998)
                            val t = (b.top * 999f / spanH).roundToInt().coerceIn(0, 998)
                            val r = (b.right * 999f / spanW).roundToInt().coerceIn(l + 1, 999)
                            val bot = (b.bottom * 999f / spanH).roundToInt().coerceIn(t + 1, 999)
                            val fw = (r - l).coerceAtLeast(24)
                            val fh = (bot - t).coerceAtLeast(24)
                            // Expand head box into clean upper-body portrait frame (shoulders + headroom)
                            val pl = (l - (fw * 0.65f).roundToInt()).coerceIn(0, 959)
                            val pt = (t - (fh * 0.45f).roundToInt()).coerceIn(0, 959)
                            val pr = (r + (fw * 0.65f).roundToInt()).coerceIn(pl + 40, 999)
                            val pb = (bot + (fh * 1.45f).roundToInt()).coerceIn(pt + 40, 999)
                            val yaw = kotlin.math.abs(face.headEulerAngleY)
                            val pose = when {
                                yaw <= 14f -> "正面"
                                yaw <= 32f -> "微侧脸"
                                else -> "侧脸"
                            }
                            val smile = ((face.smilingProbability ?: -1f).coerceAtLeast(0f) * 100f).roundToInt()
                            DetectedPortraitFace(
                                cx = (l + r) / 2,
                                cy = (t + bot) / 2,
                                headBox = intArrayOf(l, t, r, bot),
                                portraitBox = intArrayOf(pl, pt, pr, pb),
                                smilingPct = smile,
                                headPoseZh = pose,
                            )
                        }.sortedByDescending { (it.headBox[2] - it.headBox[0]) * (it.headBox[3] - it.headBox[1]) }.take(5)
                        if (cont.isActive) cont.resume(out)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                    .addOnCompleteListener { lease.release() }
            }.onFailure {
                lease.release()
                if (cont.isActive) cont.resume(emptyList())
            }
        }
    }

    private suspend fun runBarcodeScan(lease: RefCountedBitmap): List<String> {
        if (!lease.retain()) return emptyList()
        return suspendCancellableCoroutine { cont ->
            runCatching {
                val img = InputImage.fromBitmap(lease.bitmap, 0)
                barcodeScanner.process(img)
                    .addOnSuccessListener { list ->
                        val out = list.mapNotNull { it.rawValue?.trim()?.takeIf(String::isNotEmpty) }.distinct().take(4)
                        if (cont.isActive) cont.resume(out)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
                    .addOnCompleteListener { lease.release() }
            }.onFailure {
                lease.release()
                if (cont.isActive) cont.resume(emptyList())
            }
        }
    }

    private val LABEL_ZH_MAP: Map<String, String> = mapOf(
        "food" to "美食", "cuisine" to "菜肴", "meal" to "餐食", "fast food" to "快餐", "dessert" to "甜品",
        "drink" to "饮品", "coffee" to "咖啡", "fruit" to "水果", "vegetable" to "蔬菜",
        "cat" to "猫咪", "dog" to "狗狗", "pet" to "宠物", "animal" to "动物", "bird" to "鸟类",
        "person" to "人物", "selfie" to "自拍人像", "smile" to "微笑", "crowd" to "人群", "portrait" to "肖像",
        "fashion good" to "服饰穿搭", "clothing" to "服装", "shoe" to "鞋履", "hat" to "帽子", "sunglasses" to "墨镜",
        "home good" to "家居好物", "furniture" to "家具", "room" to "室内房间", "kitchen" to "厨房",
        "electronic device" to "数码电子", "computer" to "电脑", "mobile phone" to "手机", "screen" to "屏幕",
        "video game" to "电子游戏", "game" to "游戏画面", "animation" to "动画/二次元", "cartoon" to "卡通动漫",
        "car" to "汽车", "vehicle" to "交通工具", "motorcycle" to "摩托车", "bicycle" to "自行车", "airplane" to "飞机",
        "sky" to "天空", "mountain" to "山景", "beach" to "海滩", "sea" to "大海", "forest" to "森林",
        "flower" to "花卉", "plant" to "绿植", "sunset" to "日落晚霞", "night" to "夜景", "city" to "城市建筑",
        "building" to "建筑", "street" to "街景", "sport" to "运动健身", "music" to "音乐演出", "musical instrument" to "乐器",
        "book" to "书籍文档", "text" to "文字页面", "screenshot" to "界面截图", "product" to "商品特写", "place" to "场景地点",
    )

    private fun translateLabelZh(en: String): String =
        LABEL_ZH_MAP[en.lowercase(Locale.ROOT)] ?: en
}
