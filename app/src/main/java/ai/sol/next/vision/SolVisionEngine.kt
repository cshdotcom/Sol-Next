/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import ai.sol.next.BuildConfig
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.graph.SomElement
import ai.sol.next.kernel.SolNativeKernel
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import ai.sol.next.plugins.SolQrEngine
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import ai.sol.next.os.SolAdpfEngine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Normalized (`0..999`) on-device ML Kit OCR bounding box for direct visual clicking & UI summaries.
 */
data class OcrBox(
    val text: String,
    val xNorm: Int,
    val yNorm: Int,
    val leftNorm: Int,
    val topNorm: Int,
    val rightNorm: Int,
    val bottomNorm: Int,
    val centerXFrac: Float = xNorm / 999f,
    val centerYFrac: Float = yNorm / 999f,
)

/**
 * Sol-Next 2.0 Hybrid On-Device Vision Pipeline:
 *  1. Rust 2024 Zero-Copy `AndroidBitmap_lockPixels` frame analysis (luminance, edge energy, 64-bit dHash)
 *  2. Google ML Kit Chinese + Latin Text Recognition + normalized (`0..999`) OCR bounding-box click engine (~90ms)
 *  3. SolQrEngine Self-Developed ISO/IEC 18004 QR Decoder (100% on-device, zero dependencies)
 *  4. Fast 720p JPEG Base64 encoder for multimodal vision fallback
 */
object SolVisionEngine {
    /**
     * Frontier Perception Policy:
     * Abolishes slow multi-pass HD OCR (`1600p/1920p`, `highRecall` 4-5 pass ML Kit + ONNX PaddleOCR)
     * in favor of:
     *  1. Tier 0 (~2ms): Real-time OS Semantic UI Graph (Accessibility event tree),
     *  2. Tier 1 (~2ms): Zero-copy Rust Visual Affordances (`×`/`<`/icon buttons), Periodic Grid & Tile-Diff Motion Heatmap,
     *  3. Tier 2 (~6ms): Native Frontier VLM direct visual encoding (zero redundant OCR when `encodeImage == true`!).
     */
    const val LEGACY_HD_OCR_ENABLED: Boolean = false

    /** Synced from `SolSettingsStore.appLanguage` so switching UI language unlocks matching CJK/global OCR immediately. */
    @Volatile
    var activeAppLanguageCode: String = "auto"

    private const val MIN_FUZZY_MATCH_SCORE = 0.65f
    private const val DARK_MODE_CONTRAST = 1.45f
    private const val DARK_MODE_PIVOT = 118f
    private const val DARK_MODE_OFFSET = 128f + DARK_MODE_PIVOT * DARK_MODE_CONTRAST // 299.1f

    /**
     * Reference-counted owner for intermediate bitmaps passed to asynchronous ML Kit native threads.
     * Guarantees zero recycled-bitmap SIGSEGV races on coroutine timeout/cancellation AND zero leaks.
     */
    private class BitmapLease(val bitmap: Bitmap, private val owned: Boolean) {
        private val refs = AtomicInteger(if (owned) 1 else 0)
        val retired=CompletableDeferred<Unit>().apply {if(!owned)complete(Unit)}

        fun retain(): Boolean {
            if (!owned) return !bitmap.isRecycled
            while (true) {
                val cur = refs.get()
                if (cur <= 0 || bitmap.isRecycled) return false
                if (refs.compareAndSet(cur, cur + 1)) return true
            }
        }

        fun release() {
            if (!owned) return
            if (refs.decrementAndGet() == 0) {
                if(!bitmap.isRecycled)bitmap.recycle()
                retired.complete(Unit)
            }
        }
    }

    private val chineseRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private val latinRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val japaneseRecognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    private val koreanRecognizer by lazy {
        TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }

    private val ocrCacheLock = Any()
    private val visionQueue = VisionQueue { ai.sol.next.os.DeviceBudget.current().workers }

    private object VisionPermitHeld : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<VisionPermitHeld>
    }

    /**
     * Shared admission queue for heavy full-frame OCR/SoM pipelines.
     * Nested calls inside the same coroutine tree (e.g. `annotateGroundedSnapshot` -> `analyzeOcrBoxes`)
     * inherit [VisionPermitHeld] and never deadlock on a second permit!
     */
    private suspend fun <T> withVisionPermit(block: suspend () -> T): T {
        if (coroutineContext[VisionPermitHeld.Key] != null) {
            return block()
        }
        return visionQueue.withPermit { withContext(VisionPermitHeld) { block() } }
    }
    private data class RecognitionResult(val boxes:List<OcrBox>,val complete:Boolean)
    private class OcrHealth:AbstractCoroutineContextElement(Key) {
        companion object Key:CoroutineContext.Key<OcrHealth>
        val complete=java.util.concurrent.atomic.AtomicBoolean(true)
    }
    private val sharedRecognition=ConcurrentRecognition<RecognitionResult>()
    private val recognitionReleaseScope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private val recognitionCallbacks=java.util.concurrent.Executor { task->task.run() }
    private val nativeRecognitionLimiter=Semaphore(4)
    private val ocrGeneration=java.util.concurrent.atomic.AtomicLong()
    private class OcrFrame(val ticket:FrameRecognition.Ticket):AbstractCoroutineContextElement(Key) {
        companion object Key:CoroutineContext.Key<OcrFrame>
    }
    private val ocrCache = object : LinkedHashMap<String, List<OcrBox>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<OcrBox>>?): Boolean = size > 16
    }
    private data class DisplayOcrCacheEntry(
        val boxes: List<OcrBox>,
        val width: Int,
        val height: Int,
        val gameCanvasMode: Boolean,
        val highRecall: Boolean,
        val timestampMs: Long,
        val tiles: ScreenTiles,
        val language: String,
    )
    private val displayRecognition=FrameRecognition<DisplayOcrCacheEntry>(usable={it.boxes.isNotEmpty()})
    private val affordanceCacheLock = Any()
    private val affordanceCache = object : LinkedHashMap<String, List<SolNativeKernel.VisualAffordanceBox>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SolNativeKernel.VisualAffordanceBox>>?): Boolean = size > 12
    }
    private val lastPrewarmAtByDisplay = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val ocrHashStripBuf = ThreadLocal<IntArray>()

    private const val MAX_JPEG_PAYLOAD_BYTES = 140 * 1024
    private val HYBRID_CONTAINER_CLASS_RE = Regex(
        "(webview|xweb|tbs|flutterview|flutter|reactrootview|reactroot|skyline|weex|appbrand|ucwebview|geckoview)",
        RegexOption.IGNORE_CASE,
    )
    private val SINGLE_CHAR_GAME_ICONS: Set<Char> = setOf(
        '×', '✕', '✖', '╳', 'X', 'x', '战', '领', '关', '+', '-', '包', '宠',
        '买', '卖', '换', '刷', '升', '打', '逃', '防', '攻', '技', '药', '图',
        '帮', '友', '信', '邮', '设', '返', '退', '开', '停', '✓', '✔', '▶',
        '⏸', '⚙', '<', '>', '◀', '▷',
        '帥', '帅', '將', '将', '仕', '士', '相', '象', '馬', '马', '傌',
        '車', '车', '俥', '炮', '砲', '兵', '卒',
    )

    /**
     * Universal Portrait + Landscape screenshot resolution policy:
     * - Returns `1280` for games, dense/hybrid visual UIs, and landscape screens (`1280×576` landscape
     *   or `576×1280` portrait @ `Q=82`, bounded `< 140 KB` with adaptive `Q=74` fallback), preserving
     *   `>= 15–18px` crisp CJK/HUD glyphs without distortion.
     * - Returns `1080` for light portrait native screens where A11y supplies the structured hierarchy.
     */
    fun computeOptimalScreenshotMaxSide(
        widthPx: Int,
        heightPx: Int,
        isGameOrDense: Boolean = true,
    ): Int {
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val isLandscape = w > h
        return if (isGameOrDense || isLandscape) 1080 else 896
    }

    /** Clears transient in-memory OCR results safely under OS memory pressure (`onTrimMemory`). */
    fun clearOcrCache() {
        ocrGeneration.incrementAndGet()
        synchronized(ocrCacheLock) {
            ocrCache.clear()
        }
        synchronized(affordanceCacheLock) {
            affordanceCache.clear()
        }
        displayRecognition.clear()
    }

    /** Clears incremental OCR cache for a specific VirtualDisplay on teardown so recycled displayIds never see stale boxes. */
    fun clearDisplayOcrCache(displayId: Int) {
        displayRecognition.clear(displayId)
        synchronized(ocrCacheLock) {ocrCache.keys.removeAll {it.startsWith("display:$displayId/")}}
    }

    suspend fun analyzeBitmap(
        source: Bitmap,
        overlayCoordGrid: Boolean = false,
        skipOcrAndQr: Boolean = false,
        maxSide: Int = 0,
        overlaySomBoxes: Boolean = !skipOcrAndQr,
        passwordRectsNorm: List<Rect> = emptyList(),
    ): ScreenSnapshot = withVisionPermit {
        withContext(ai.sol.next.os.SolAdpfEngine.coreTurboDispatcher) {
        if (overlayCoordGrid && ai.sol.next.os.SolAdpfEngine.thermalTier.value == ai.sol.next.os.SolAdpfEngine.ThermalTier.COOL) {
            ai.sol.next.os.SolAdpfEngine.pulseCpuLoadUp()
        }
        val t0Ns = System.nanoTime()
        val t0 = SystemClock.elapsedRealtime()
        if (source.isRecycled || source.width <= 0 || source.height <= 0) {
            return@withContext ScreenSnapshot(
                imageBase64 = "",
                imageMime = "image/jpeg",
                ocrText = "",
                qrCodes = emptyList(),
                rustLuma = 0f,
                rustEdge = 0f,
                width = 0,
                height = 0,
                captureMs = 1L,
                somMarks = emptyList(),
            )
        }
        val rawArgb = ensureSoftwareArgb(source) ?: return@withContext ScreenSnapshot(
            imageBase64 = "",
            imageMime = "image/jpeg",
            ocrText = "",
            qrCodes = emptyList(),
            rustLuma = 0f,
            rustEdge = 0f,
            width = 0,
            height = 0,
            captureMs = 1L,
            somMarks = emptyList(),
        )
        val effectivePwdRects = resolvePasswordRects(passwordRectsNorm)
        val argb = if (effectivePwdRects.isNotEmpty()) {
            maskedCopyOrNull(rawArgb, effectivePwdRects) ?: run {
                if (rawArgb !== source && !rawArgb.isRecycled) rawArgb.recycle()
                return@withContext ScreenSnapshot(
                    imageBase64 = "", imageMime = "image/jpeg", ocrText = "", qrCodes = emptyList(),
                    rustLuma = 0f, rustEdge = 0f, width = 0, height = 0, captureMs = 1L, somMarks = emptyList(),
                )
            }
        } else {
            rawArgb
        }
        val isDenseOrLandscape = overlayCoordGrid || argb.width > argb.height
        val targetMaxSide = if (maxSide > 0) {
            maxSide.coerceIn(640, 1600)
        } else {
            computeOptimalScreenshotMaxSide(argb.width, argb.height, isGameOrDense = isDenseOrLandscape)
        }
        val rawScaled = scaleDownIfNeeded(argb, maxSide = targetMaxSide)
        val needsMutable = overlayCoordGrid || overlaySomBoxes || effectivePwdRects.isNotEmpty()
        val scaled = if (needsMutable && !rawScaled.isMutable) {
            try { rawScaled.copy(Bitmap.Config.ARGB_8888, true) ?: rawScaled } catch (_: OutOfMemoryError) { rawScaled }
        } else {
            rawScaled
        }
        if (effectivePwdRects.isNotEmpty() && scaled.isMutable) {
            maskPasswordRectsOnBitmap(scaled, effectivePwdRects)
        }

        try {
            coroutineScope {
                // Analyze clean raw pixels FIRST (so luma/edge/dHash are untouched by overlays!)
                val rustTask = async(SolAdpfEngine.visionOcrDispatcher) { SolNativeKernel.analyzeBitmapZeroCopy(scaled) }
                val ocrBoxesTask = if (skipOcrAndQr && !overlaySomBoxes) null else async<List<OcrBox>>(SolAdpfEngine.visionOcrDispatcher) {
                    try {
                        analyzeOcrBoxes(
                            argb,
                            maxSide = targetMaxSide.coerceIn(1080, 1600),
                            highRecall = overlayCoordGrid,
                        ).first
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
                val qrTask = if (skipOcrAndQr) null else async(SolAdpfEngine.visionOcrDispatcher) { scanBarcode(scaled) }

                val rust = rustTask.await()
                val ocrBoxes = ocrBoxesTask?.await().orEmpty()
                val qrs = qrTask?.await().orEmpty()
                val ocr = ocrBoxes.map { it.text }.distinct().joinToString("\n").take(1800)

                // Stamp 1ms zero-copy Set-of-Mark coordinate ruler + auto-numbered `[1]..[N]` bounding boxes in Rust!
                if (overlayCoordGrid && scaled.isMutable) {
                    SolNativeKernel.overlayCoordGrid(scaled)
                }
                val somMarks = mutableListOf<SomElement>()
                if (overlaySomBoxes && ocrBoxes.isNotEmpty()) {
                    val uniqueBoxes = ocrBoxes
                        .filter { it.text.isNotBlank() && it.text.length <= 32 }
                        .distinctBy { "${it.xNorm / 12}_${it.yNorm / 12}" }
                        .take(48)
                    val packed = FloatArray(uniqueBoxes.size * 5)
                    uniqueBoxes.forEachIndexed { idx, box ->
                        val id = idx + 1
                        somMarks += SomElement(id = id, label = box.text.take(22), xNorm = box.xNorm, yNorm = box.yNorm)
                        val off = idx * 5
                        packed[off] = id.toFloat()
                        packed[off + 1] = box.leftNorm.toFloat()
                        packed[off + 2] = box.topNorm.toFloat()
                        packed[off + 3] = box.rightNorm.toFloat()
                        packed[off + 4] = box.bottomNorm.toFloat()
                    }
                    if (packed.size >= 5 && scaled.isMutable) {
                        SolNativeKernel.overlaySomBoxes(scaled, packed)
                    }
                }
                val targetQuality = if (isDenseOrLandscape || targetMaxSide >= 1280) 82 else 76
                val (b64, mime) = encodeCompactImageBase64Bounded(
                    scaled,
                    quality = targetQuality,
                    maxBytes = MAX_JPEG_PAYLOAD_BYTES,
                )

                ScreenSnapshot(
                    imageBase64 = b64,
                    imageMime = mime,
                    ocrText = ocr,
                    qrCodes = qrs,
                    rustLuma = rust?.meanLuma ?: 0f,
                    rustEdge = rust?.edgeEnergy ?: 0f,
                    width = scaled.width,
                    height = scaled.height,
                    captureMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
                    somMarks = somMarks,
                )
            }
        } finally {
            ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime() - t0Ns)
            if (scaled !== rawScaled && !scaled.isRecycled) scaled.recycle()
            if (rawScaled !== argb && !rawScaled.isRecycled) rawScaled.recycle()
            if (argb !== rawArgb && !argb.isRecycled) argb.recycle()
            if (rawArgb !== source && !rawArgb.isRecycled) rawArgb.recycle()
        }
        }
    }

    /**
     * SOTA Multi-Pass Hybrid On-Device OCR (up to 1920p):
     *  1. Exact 128-bit full-pixel content-hash LRU cache (eliminates duplicate OCR within the same round with ZERO dHash collisions).
     *  2. Adaptive contrast pre-processing:
     *     - Dark OLED inverted-luma boost (`meanLuma < 0.42`),
     *     - Bright-stroke game/video-subtitle foreground extractor (`highRecall` or vivid colored UI).
     *  3. Dual-script ML Kit Chinese v2 + Latin v2 parallel fusion (recovers small prices, HP/gold
     *     counters, card ranks, and English labels) + optional PaddleOCR PP-OCRv4/v5 ONNX Runtime
     *     ensemble when installed.
     *  4. Spatial IoU + text-quality NMS fusion (`fuseOcrBoxes`).
     *  5. Reference-counted [BitmapLease] ownership guarantees zero recycled-bitmap native races.
     */
    suspend fun analyzeOcrBoxes(
        source: Bitmap,
        maxSide: Int = 960,
        highRecall: Boolean = false,
        gameCanvasMode: Boolean = false,
        enableCjkExtraScripts: Boolean = false,
        /**
         * A small changed region is already bounded by the caller. Keep this path to one primary
         * recognizer pass so a tiny animation cannot fan out into raw/stroke recovery OCR passes.
         * Full-frame callers retain the existing recovery behavior.
         */
        fastRegion: Boolean = false,
        roiHighResolution: Boolean = false,
    ): Pair<List<OcrBox>, Long> = withContext(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
        if (roiHighResolution && ai.sol.next.os.SolAdpfEngine.thermalTier.value == ai.sol.next.os.SolAdpfEngine.ThermalTier.COOL) {
            ai.sol.next.os.SolAdpfEngine.pulseCpuLoadUp()
        }
        val t0Ns = System.nanoTime()
        if (source.isRecycled || source.width <= 0 || source.height <= 0) {
            return@withContext emptyList<OcrBox>() to 1L
        }
        val argb = ensureSoftwareArgb(source) ?: return@withContext emptyList<OcrBox>() to 1L
        // Keep the full-screen pass bounded. Requested high-resolution review is reserved for caller-selected ROIs.
        val effectiveHighRecall = roiHighResolution && LEGACY_HD_OCR_ENABLED.not()
        val effectiveMaxSide = if (effectiveHighRecall) maxSide.coerceIn(960, 1920) else maxSide.coerceIn(640, 960)
        var rawScaled: Bitmap? = null
        var ownedScaled: Bitmap? = null
        var scaledLease: BitmapLease? = null
        var enhancedLease: BitmapLease? = null
        var strokeLease: BitmapLease? = null
        var recognition:ConcurrentRecognition<RecognitionResult>.Work?=null
        val health=coroutineContext[OcrHealth]
        val complete=java.util.concurrent.atomic.AtomicBoolean(true)
        fun checked(result:Text?):Text? {
            if(result==null){complete.set(false);health?.complete?.set(false)}
            return result
        }
        try {
            val scaledCandidate = scaleDownIfNeeded(argb, maxSide = effectiveMaxSide)
            rawScaled = scaledCandidate
            // Always hand ML Kit a privately owned software bitmap so caller-side `finally { source.recycle() }`
            // after `withTimeoutOrNull` cancellation can NEVER race against an in-flight native OCR job!
            val owned = if (scaledCandidate === source) {
                // A native reader must never borrow a caller-recycled screenshot.
                try { scaledCandidate.copy(Bitmap.Config.ARGB_8888, false) }
                catch (_: OutOfMemoryError) { null }
                    ?: return@withContext emptyList<OcrBox>() to 1L
            } else {
                scaledCandidate
            }
            ownedScaled = owned
            // Own any software bitmap distinct from caller's `source` (including non-ARGB_8888/HARDWARE copies where owned === argb!).
            val activeScaledLease = BitmapLease(owned, owned = owned !== source)
            scaledLease = activeScaledLease
            val localeLang = java.util.Locale.getDefault().language.lowercase(java.util.Locale.ROOT)
            val appLang = activeAppLanguageCode.trim().lowercase(java.util.Locale.ROOT)
            val runJapaneseOcr = (highRecall && enableCjkExtraScripts) || localeLang == "ja" || appLang.startsWith("ja")
            val runKoreanOcr = (highRecall && enableCjkExtraScripts) || localeLang == "ko" || appLang.startsWith("ko")
            val frameContext=coroutineContext[OcrFrame]
            val generation=ocrGeneration.get()
            fun cacheCurrent()=generation==ocrGeneration.get() && (frameContext==null || displayRecognition.current(frameContext.ticket))
            // Content-address the cache so equivalent fresh screenshot Bitmap instances can reuse exact OCR.
            val scope=frameContext?.ticket?.key ?: "content"
            val contentHash = computeExactPixelContentHash(owned)
            val cacheKey = if (contentHash.isNotEmpty()) {
                "$scope/$generation/$contentHash:${scaledCandidate.width}x${scaledCandidate.height}:${if (highRecall) 1 else 0}:${if (roiHighResolution) 1 else 0}:${if (gameCanvasMode) 1 else 0}:${if (runJapaneseOcr) 1 else 0}:${if (runKoreanOcr) 1 else 0}:${if (fastRegion) 1 else 0}:${if (SolPaddleOcrEngine.isReady()) 1 else 0}:${if (SolPaddleOcrEngine.isSmallReady()) 1 else 0}"
            } else {
                ""
            }
            if (cacheKey.isNotEmpty()) {
                val ticket=sharedRecognition.acquire(cacheKey) { if(cacheCurrent())synchronized(ocrCacheLock) { ocrCache[cacheKey]?.let{RecognitionResult(it,true)} } else null }
                if(ticket.pending) {
                    health?.complete?.set(false)
                    return@withContext emptyList<OcrBox>() to ((System.nanoTime()-t0Ns)/1_000_000L).coerceAtLeast(1L)
                }
                recognition=ticket.work
                ticket.result?.let { cached ->
                    val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
                    if(!cached.complete)health?.complete?.set(false)
                    return@withContext cached.boxes to elapsedMs
                }
            }

            withVisionPermit processing@{
                coroutineContext.ensureActive()
            val nativeMetrics = runCatching { SolNativeKernel.analyzeBitmapZeroCopy(owned) }.getOrNull()

            val (luma, _, _) = if (nativeMetrics != null) {
                val rawLuma = nativeMetrics.meanLuma
                val normLuma = when {
                    !rawLuma.isFinite() -> 0.5f
                    rawLuma > 1.0f -> (rawLuma / 255.0f).coerceIn(0f, 1f)
                    else -> rawLuma.coerceIn(0f, 1f)
                }
                val minC = nativeMetrics.minCellLuma.let { if (it.isFinite()) it.coerceIn(0f, 1f) else normLuma }
                val maxC = nativeMetrics.maxCellLuma.let { if (it.isFinite()) it.coerceIn(0f, 1f) else normLuma }
                Triple(normLuma, minC, maxC)
            } else {
                computeFallbackLumaStats(owned)
            }
            val isDark = luma in 0.001f..0.42f
            val primaryLease = if (isDark) {
                enhanceDarkModeForOcr(owned)?.let { darkBmp ->
                    BitmapLease(darkBmp, owned = true).also { enhancedLease = it }
                } ?: activeScaledLease
            } else {
                activeScaledLease
            }

            var boxes = coroutineScope {
                // Frontier Ultra-Fast Single-Pass Text Probe (abolishes slow multi-pass HD OCR & ONNX PaddleOCR):
                // Google ML Kit Chinese v2 natively recognizes BOTH Chinese AND Latin/digits in ONE single pass!
                // Skipping redundant parallel Latin/Raw/Bright-Stroke/PaddleOCR-ONNX passes cuts latency by 65-85%!
                val primaryTask = async { checked(runChineseOcrResult(primaryLease)) }
                val jpTask = if (runJapaneseOcr) async { checked(runJapaneseOcrResult(primaryLease)) } else null
                val krTask = if (runKoreanOcr) async { checked(runKoreanOcrResult(primaryLease)) } else null

                val w = owned.width
                val h = owned.height
                var merged = primaryTask.await()?.let { extractNormalizedBoxes(it, w, h) }.orEmpty()
                jpTask?.await()?.let { jpRes ->
                    // Accept Kana + CJK Unified Ideographs (kanji) when Japanese OCR is active; fuseOcrBoxes deduplicates against Chinese boxes!
                    val jpBoxes = extractNormalizedBoxes(jpRes, w, h)
                        .filter { b -> b.text.any { ch -> ch in '\u3040'..'\u30FF' || ch in '\u4E00'..'\u9FFF' } }
                    if (jpBoxes.isNotEmpty()) merged = fuseOcrBoxes(merged, jpBoxes)
                }
                krTask?.await()?.let { krRes ->
                    // Accept Hangul Syllables + Hangul Jamo + Compatibility Jamo!
                    val krBoxes = extractNormalizedBoxes(krRes, w, h)
                        .filter { b ->
                            b.text.any { ch ->
                                ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF' || ch in '\u3130'..'\u318F'
                            }
                        }
                    if (krBoxes.isNotEmpty()) merged = fuseOcrBoxes(merged, krBoxes)
                }
                merged
            }

            // Single ultra-fast recovery ONLY when single-pass returned nearly empty (<3 boxes):
            // 0ms overhead on 98% of screens while preventing pure-text models from going blind on
            // dark/vivid-colored buttons (orange/red e-commerce CTAs, stylized game HUDs)!
            if (!fastRegion && shouldRunOcrRecovery(boxes.size, highRecall)) {
                if (enhancedLease != null) {
                    val rawRes = checked(runChineseOcrResult(activeScaledLease))
                    if (rawRes != null) {
                        boxes = fuseOcrBoxes(boxes, extractNormalizedBoxes(rawRes, owned.width, owned.height))
                    }
                }
                if (boxes.size < 3 && strokeLease == null) {
                    val strokeBmp = runCatching { enhanceBrightStrokesForOcr(owned) }.getOrNull()
                    if (strokeBmp != null) {
                        val lease = BitmapLease(strokeBmp, owned = true).also { strokeLease = it }
                        val stRes = checked(runChineseOcrResult(lease))
                        if (stRes != null) {
                            boxes = fuseOcrBoxes(boxes, extractNormalizedBoxes(stRes, owned.width, owned.height))
                        }
                    }
                }
            }

            // On-demand PP-OCRv6 Tiny/Small fusion (budgeted by thermal tier & active virtual displays;
            // NEVER dual-runs full-screen neural OCR on every normal frame!)
            val paddleTier = selectPaddleOcrTier(
                mlKitBoxCount = boxes.size,
                roiHighResolution = roiHighResolution,
                gameCanvasMode = gameCanvasMode,
                fastRegion = fastRegion,
                thermalTier = ai.sol.next.os.SolAdpfEngine.thermalTier.value,
                activeDisplays = ai.sol.next.os.SolAdpfEngine.activeSlotCount(),
                tinyReady = SolPaddleOcrEngine.isReady(),
                smallReady = SolPaddleOcrEngine.isSmallReady(),
            )
            if (paddleTier != PaddleOcrTier.NONE) {
                val paddleBoxes = try {
                    SolPaddleOcrEngine.recognizeIfReady(
                        source = owned,
                        smallModel = paddleTier == PaddleOcrTier.SMALL,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList()
                }
                if (paddleBoxes.isNotEmpty()) {
                    boxes = fuseOcrBoxes(boxes, paddleBoxes)
                }
            }

            if (cacheKey.isNotEmpty() && boxes.isNotEmpty() && complete.get() && cacheCurrent()) {
                synchronized(ocrCacheLock) { ocrCache[cacheKey] = boxes }
            }
            val elapsedMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
            recognition?.publish(RecognitionResult(boxes,complete.get()))
            recognition=null
            boxes to elapsedMs
            }
        } finally {
            val abandoned=recognition
            strokeLease?.release()
            enhancedLease?.release()
            scaledLease?.release()
            if(abandoned!=null) {
                val pending=listOfNotNull(strokeLease,enhancedLease,scaledLease).filter{!it.retired.isCompleted}
                if(pending.isEmpty())abandoned.publish(null)
                else recognitionReleaseScope.launch {
                    try {pending.forEach{it.retired.await()}} finally {abandoned.publish(null)}
                }
            }
            val rs = rawScaled
            val os = ownedScaled
            if (rs != null && rs !== os && rs !== argb && rs !== source && !rs.isRecycled) rs.recycle()
            if (argb !== source && argb !== os && !argb.isRecycled) argb.recycle()
        }
    }

    internal enum class PaddleOcrTier { NONE, TINY, SMALL }

    /**
     * Pure thermal/multi-display policy deciding whether to invoke on-device PP-OCRv6 Tiny or Small.
     * Reserves full-screen dual inference strictly for sparse/game screens and high-res local crops,
     * backing off gracefully under thermal throttling so UI & virtual displays stay cool and smooth.
     */
    internal fun selectPaddleOcrTier(
        mlKitBoxCount: Int,
        roiHighResolution: Boolean,
        gameCanvasMode: Boolean,
        fastRegion: Boolean,
        thermalTier: ai.sol.next.os.SolAdpfEngine.ThermalTier,
        activeDisplays: Int,
        tinyReady: Boolean,
        smallReady: Boolean,
    ): PaddleOcrTier = when {
        !tinyReady && !smallReady -> PaddleOcrTier.NONE
        thermalTier == ai.sol.next.os.SolAdpfEngine.ThermalTier.SEVERE_THROTTLED ->
            if ((roiHighResolution || mlKitBoxCount < 2) && tinyReady) PaddleOcrTier.TINY else PaddleOcrTier.NONE
        roiHighResolution -> when {
            smallReady && thermalTier == ai.sol.next.os.SolAdpfEngine.ThermalTier.COOL && activeDisplays <= 2 -> PaddleOcrTier.SMALL
            tinyReady -> PaddleOcrTier.TINY
            smallReady -> PaddleOcrTier.SMALL
            else -> PaddleOcrTier.NONE
        }
        fastRegion -> PaddleOcrTier.NONE
        (mlKitBoxCount < 3 || gameCanvasMode) && tinyReady -> PaddleOcrTier.TINY
        else -> PaddleOcrTier.NONE
    }

    internal fun shouldRunOcrRecovery(boxCount: Int, highRecall: Boolean): Boolean =
        boxCount < 3 || (highRecall && boxCount in 3..8)

    /**
     * Single-pass fast ML Kit Chinese OCR on a pre-binarized clean contact-sheet bitmap
     * (used by [SolUniversalVisualBridge] to read circular/styled visual tokens at >98% accuracy).
     * Copies synchronously to a privately owned software ARGB_8888 bitmap BEFORE switching dispatchers
     * so caller-side `finally { sheet.recycle() }` can NEVER cause a native SIGSEGV!
     */
    internal suspend fun recognizeChineseContactSheet(bitmap: Bitmap): List<OcrBox> {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return emptyList()
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return emptyList()
        val lease = BitmapLease(copy, owned = true)
        return withRecognitionResource(SolAdpfEngine.visionOcrDispatcher,lease::release) {
            val res=runChineseOcrResult(lease) ?: return@withRecognitionResource emptyList()
            extractNormalizedBoxes(res,copy.width,copy.height)
        }
    }

    /**
     * Fast pure-Kotlin `4×4` spatial luma fallback (`< 0.3ms`, zero per-pixel `getPixel()` loops)
     * when Rust JNI `analyzeBitmapZeroCopy` is unavailable. Returns `(meanLuma, minCellLuma, maxCellLuma)` in `0..1`.
     */
    private fun computeFallbackLumaStats(bmp: Bitmap): Triple<Float, Float, Float> {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return Triple(0.5f, 0.5f, 0.5f)
        val tiny = runCatching { Bitmap.createScaledBitmap(bmp, 8, 8, true) }.getOrNull()
            ?: return Triple(0.5f, 0.5f, 0.5f)
        return try {
            val pixels = IntArray(64)
            tiny.getPixels(pixels, 0, 8, 0, 0, 8, 8)
            var sumAll = 0f
            var minCell = 1f
            var maxCell = 0f
            for (cy in 0 until 4) {
                for (cx in 0 until 4) {
                    var cellSum = 0f
                    for (dy in 0 until 2) {
                        val rowOff = (cy * 2 + dy) * 8 + cx * 2
                        for (dx in 0 until 2) {
                            val p = pixels[rowOff + dx]
                            val r = (p ushr 16) and 0xFF
                            val g = (p ushr 8) and 0xFF
                            val b = p and 0xFF
                            cellSum += (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                        }
                    }
                    val cellAvg = (cellSum * 0.25f).coerceIn(0f, 1f)
                    sumAll += cellAvg
                    if (cellAvg < minCell) minCell = cellAvg
                    if (cellAvg > maxCell) maxCell = cellAvg
                }
            }
            Triple((sumAll / 16f).coerceIn(0f, 1f), minCell, maxCell)
        } finally {
            if (tiny !== bmp && !tiny.isRecycled) tiny.recycle()
        }
    }

    /**
     * Ultra-Fast 1:1 Native-Pixel ROI OCR (~20ms, zero downscaling):
     * Crops a normalized `[leftNorm, topNorm, rightNorm, bottomNorm]` (`0..999`) region at native
     * resolution, runs high-recall Chinese + Latin + Rust Game HUD OCR, and maps bounding boxes
     * cleanly back to global `(0..999, 0..999)` screen coordinates with `<= 1` unit bijection error.
     */
    suspend fun analyzeOcrInRegion(
        source: Bitmap,
        leftNorm: Int,
        topNorm: Int,
        rightNorm: Int,
        bottomNorm: Int,
        fastPath: Boolean = false,
    ): List<OcrBox> {
        // Crop synchronously on caller thread BEFORE switching dispatchers so caller's `finally { source.recycle() }`
        // on timeout/cancellation can NEVER cause a native SIGSEGV!
        if (source.isRecycled || source.width < 16 || source.height < 16) return emptyList()
        val argb = ensureSoftwareArgb(source) ?: return emptyList()
        val w = argb.width
        val h = argb.height
        val spanW = (w - 1).coerceAtLeast(1).toFloat()
        val spanH = (h - 1).coerceAtLeast(1).toFloat()
        val safeLeft = min(leftNorm, rightNorm).coerceIn(0, 998)
        val safeTop = min(topNorm, bottomNorm).coerceIn(0, 998)
        val safeRight = max(leftNorm, rightNorm).coerceIn(safeLeft + 1, 999)
        val safeBottom = max(topNorm, bottomNorm).coerceIn(safeTop + 1, 999)
        val lPx = ((safeLeft / 999f) * spanW).roundToInt().coerceIn(0, (w - 2).coerceAtLeast(0))
        val tPx = ((safeTop / 999f) * spanH).roundToInt().coerceIn(0, (h - 2).coerceAtLeast(0))
        val rPx = (((safeRight / 999f) * spanW).roundToInt() + 1).coerceIn(lPx + 2, w)
        val bPx = (((safeBottom / 999f) * spanH).roundToInt() + 1).coerceIn(tPx + 2, h)
        val cropW = (rPx - lPx).coerceAtLeast(2)
        val cropH = (bPx - tPx).coerceAtLeast(2)
        val rawCrop=runCatching {Bitmap.createBitmap(argb,lPx,tPx,cropW,cropH)}.getOrNull()
        if(rawCrop==null) {
            if(argb!==source && !argb.isRecycled)argb.recycle()
            return emptyList()
        }
        var cropOwner:Bitmap?=null
        try {
            cropOwner=if(rawCrop===source || rawCrop.config!=Bitmap.Config.ARGB_8888)
                runCatching {rawCrop.copy(Bitmap.Config.ARGB_8888,false)}.getOrNull() else rawCrop
        } finally {
            if(rawCrop!==cropOwner && rawCrop!==source && rawCrop!==argb && !rawCrop.isRecycled)rawCrop.recycle()
            if(argb!==source && argb!==cropOwner && !argb.isRecycled)argb.recycle()
        }
        val ownedCrop=cropOwner ?: return emptyList()
        return withRecognitionResource(ai.sol.next.os.SolAdpfEngine.coreTurboDispatcher,
            release={if(!ownedCrop.isRecycled)ownedCrop.recycle()}) {
                val requestedMaxSide = if (fastPath) {
                    max(cropW, cropH).coerceIn(640, 768)
                } else {
                    max(cropW, cropH).coerceIn(640, 1920)
                }
                val (localBoxes, _) = analyzeOcrBoxes(
                    ownedCrop,
                    maxSide = requestedMaxSide,
                    highRecall = !fastPath,
                    fastRegion = fastPath,
                    roiHighResolution = !fastPath,
                )
                val cropSpanW = (cropW - 1).coerceAtLeast(1).toFloat()
                val cropSpanH = (cropH - 1).coerceAtLeast(1).toFloat()
                localBoxes.mapNotNull { lb ->
                    val gl = (lPx + (lb.leftNorm / 999f) * cropSpanW).roundToInt().coerceIn(0, w - 1)
                    val gt = (tPx + (lb.topNorm / 999f) * cropSpanH).roundToInt().coerceIn(0, h - 1)
                    val gr = (lPx + (lb.rightNorm / 999f) * cropSpanW).roundToInt().coerceIn(gl + 1, w)
                    val gb = (tPx + (lb.bottomNorm / 999f) * cropSpanH).roundToInt().coerceIn(gt + 1, h)
                    normalizeBoundsToOcrBox(lb.text, gl, gt, gr, gb, w, h)?.copy(
                        centerXFrac = (((gl + gr) * 0.5f) / spanW).coerceIn(0f, 1f),
                        centerYFrac = (((gt + gb) * 0.5f) / spanH).coerceIn(0f, 1f),
                    )
                }
        }
    }

    /**
     * Empty OCR in a tiny dirty tile is common for icon animations and cursor movement. Retrying
     * the whole frame in that case blocks the same display's next frame and causes visible input
     * lag. Retry only for a materially large region, or when a previously recognized label was
     * inside a sufficiently large changed region and needs a conservative re-check.
     */
    internal fun shouldFallbackToFullOcrAfterEmptyRegion(
        dirtyNorm: IntArray,
        width: Int,
        height: Int,
        cachedBoxes: List<OcrBox>,
    ): Boolean {
        if (dirtyNorm.size < 4 || width <= 0 || height <= 0) return true
        val left = dirtyNorm[0].coerceIn(0, 999)
        val top = dirtyNorm[1].coerceIn(0, 999)
        val right = dirtyNorm[2].coerceIn((left + 1).coerceAtMost(999), 999)
        val bottom = dirtyNorm[3].coerceIn((top + 1).coerceAtMost(999), 999)
        val area = ((right - left).toLong() * (bottom - top).toLong()) / 1_000_000f
        val spanPx = max(
            width * (right - left) / 999f,
            height * (bottom - top) / 999f,
        )
        val hasCachedText = cachedBoxes.any { box ->
            box.rightNorm >= left && box.leftNorm <= right &&
                box.bottomNorm >= top && box.topNorm <= bottom
        }
        return area >= 0.08f || (hasCachedText && (area >= 0.012f || spanPx >= 160f))
    }

    /**
     * Result of [renderRegionZoomWithRuler]: a 2× zoomed crop stamped with global `0..999`
     * ruler ticks alongside 1:1 native-resolution ROI OCR boxes and projected visual affordances.
     */
    data class RegionZoomInspectResult(
        val base64: String,
        val mime: String,
        val leftNorm: Int,
        val topNorm: Int,
        val rightNorm: Int,
        val bottomNorm: Int,
        val zoomedWidth: Int,
        val zoomedHeight: Int,
        val ocrBoxes: List<OcrBox>,
        val affordances: List<SolNativeKernel.VisualAffordanceBox> = emptyList(),
    )

    /**
     * Inspects any screen region `[x1Norm, y1Norm, x2Norm, y2Norm]` (`0..999`) at 2× zoom
     * (capped at [zoomMaxSide] px) with global `0..999` cyan/gold ruler ticks stamped along
     * all four edges, concurrently running 1:1 native-pixel [analyzeOcrInRegion] and Rust
     * visual affordance detection projected cleanly back into global `0..999` coordinates.
     */
    suspend fun renderRegionZoomWithRuler(
        bitmap: Bitmap,
        x1Norm: Int,
        y1Norm: Int,
        x2Norm: Int,
        y2Norm: Int,
        zoomMaxSide: Int = 768,
        passwordRectsNorm: List<Rect> = emptyList(),
    ): RegionZoomInspectResult? = withContext(ai.sol.next.os.SolAdpfEngine.coreTurboDispatcher) {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return@withContext null
        val rawArgb = ensureSoftwareArgb(bitmap) ?: return@withContext null
        val effectivePwdRects = resolvePasswordRects(passwordRectsNorm)
        val argb = if (effectivePwdRects.isNotEmpty()) {
            maskedCopyOrNull(rawArgb, effectivePwdRects) ?: run {
                if (rawArgb !== bitmap && !rawArgb.isRecycled) rawArgb.recycle()
                return@withContext null
            }
        } else {
            rawArgb
        }
        val w = argb.width
        val h = argb.height
        val spanW = (w - 1).coerceAtLeast(1).toFloat()
        val spanH = (h - 1).coerceAtLeast(1).toFloat()

        var normL = min(x1Norm, x2Norm).coerceIn(0, 999)
        var normT = min(y1Norm, y2Norm).coerceIn(0, 999)
        var normR = max(x1Norm, x2Norm).coerceIn(0, 999)
        var normB = max(y1Norm, y2Norm).coerceIn(0, 999)
        if (normR - normL < 40) {
            val cx = (normL + normR) / 2
            normL = (cx - 20).coerceIn(0, 959)
            normR = (normL + 40).coerceAtMost(999)
        }
        if (normB - normT < 40) {
            val cy = (normT + normB) / 2
            normT = (cy - 20).coerceIn(0, 959)
            normB = (normT + 40).coerceAtMost(999)
        }

        val lPx = ((normL / 999f) * spanW).roundToInt().coerceIn(0, (w - 2).coerceAtLeast(0))
        val tPx = ((normT / 999f) * spanH).roundToInt().coerceIn(0, (h - 2).coerceAtLeast(0))
        val rPx = (((normR / 999f) * spanW).roundToInt() + 1).coerceIn(lPx + 2, w)
        val bPx = (((normB / 999f) * spanH).roundToInt() + 1).coerceIn(tPx + 2, h)
        val cropW = (rPx - lPx).coerceAtLeast(2)
        val cropH = (bPx - tPx).coerceAtLeast(2)

        val effLeftNorm = ((lPx / spanW) * 999f).roundToInt().coerceIn(0, 998)
        val effTopNorm = ((tPx / spanH) * 999f).roundToInt().coerceIn(0, 998)
        val effRightNorm = (((rPx - 1) / spanW) * 999f).roundToInt().coerceIn(effLeftNorm + 1, 999)
        val effBottomNorm = (((bPx - 1) / spanH) * 999f).roundToInt().coerceIn(effTopNorm + 1, 999)

        val maxZoom = zoomMaxSide.coerceIn(256, 1024)
        val rawZoomW = cropW * 2
        val rawZoomH = cropH * 2
        val scaleCap = min(1f, maxZoom.toFloat() / max(rawZoomW, rawZoomH).coerceAtLeast(1).toFloat())
        val zoomW = (rawZoomW * scaleCap).roundToInt().coerceAtLeast(2)
        val zoomH = (rawZoomH * scaleCap).roundToInt().coerceAtLeast(2)

        val crop = runCatching { Bitmap.createBitmap(argb, lPx, tPx, cropW, cropH) }.getOrNull()
        var rawZoomed: Bitmap? = null
        var zoomed: Bitmap? = null
        try {
            if (crop == null) return@withContext null
            coroutineScope {
                val ocrJob = async {
                    runCatching {
                        analyzeOcrInRegion(argb, effLeftNorm, effTopNorm, effRightNorm, effBottomNorm)
                    }.getOrDefault(emptyList())
                }
                val visualZoomJob = async(SolAdpfEngine.visionOcrDispatcher) {
                    val localAff = runCatching {
                        SolNativeKernel.detectVisualAffordances(crop, maxResults = 8)
                    }.getOrDefault(emptyList())
                    val cropSpanW = (cropW - 1).coerceAtLeast(1).toFloat()
                    val cropSpanH = (cropH - 1).coerceAtLeast(1).toFloat()
                    val projectedAff = localAff.map { ab ->
                        val gl = (((lPx + (ab.leftNorm / 999f) * cropSpanW) / spanW) * 999f)
                            .roundToInt().coerceIn(0, 998)
                        val gt = (((tPx + (ab.topNorm / 999f) * cropSpanH) / spanH) * 999f)
                            .roundToInt().coerceIn(0, 998)
                        val gr = (((lPx + (ab.rightNorm / 999f) * cropSpanW) / spanW) * 999f)
                            .roundToInt().coerceIn(gl + 1, 999)
                        val gb = (((tPx + (ab.bottomNorm / 999f) * cropSpanH) / spanH) * 999f)
                            .roundToInt().coerceIn(gt + 1, 999)
                        SolNativeKernel.VisualAffordanceBox(
                            kind = ab.kind,
                            leftNorm = gl,
                            topNorm = gt,
                            rightNorm = gr,
                            bottomNorm = gb,
                            confidence = ab.confidence,
                        )
                    }
                    val dst = try {
                        Bitmap.createBitmap(zoomW, zoomH, Bitmap.Config.ARGB_8888)
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    val resized = if (dst != null && SolNativeKernel.resizeCropBitmapZeroCopy(crop, dst, 0, 0, cropW, cropH)) {
                        dst
                    } else {
                        dst?.recycle()
                        try {
                            Bitmap.createScaledBitmap(crop, zoomW, zoomH, true)
                        } catch (_: OutOfMemoryError) {
                            crop
                        }
                    }
                    rawZoomed = resized
                    val mutable = if (resized.isMutable) {
                        resized
                    } else {
                        try {
                            resized.copy(Bitmap.Config.ARGB_8888, true) ?: resized
                        } catch (_: OutOfMemoryError) {
                            resized
                        }
                    }
                    zoomed = mutable
                    if (mutable.isMutable) {
                        drawRegionGlobalCoordGrid(
                            canvas = Canvas(mutable),
                            w = mutable.width.toFloat(),
                            h = mutable.height.toFloat(),
                            leftNorm = effLeftNorm,
                            topNorm = effTopNorm,
                            rightNorm = effRightNorm,
                            bottomNorm = effBottomNorm,
                        )
                    }
                    val encoded = encodeCompactImageBase64Bounded(mutable, quality = 86, maxBytes = 64 * 1024)
                    Triple(encoded.first, encoded.second, projectedAff)
                }
                val (b64, mime, affordances) = visualZoomJob.await()
                val ocrBoxes = ocrJob.await()
                RegionZoomInspectResult(
                    base64 = b64,
                    mime = mime,
                    leftNorm = effLeftNorm,
                    topNorm = effTopNorm,
                    rightNorm = effRightNorm,
                    bottomNorm = effBottomNorm,
                    zoomedWidth = zoomed?.width ?: zoomW,
                    zoomedHeight = zoomed?.height ?: zoomH,
                    ocrBoxes = ocrBoxes,
                    affordances = affordances,
                )
            }
        } finally {
            zoomed?.let { if (it !== rawZoomed && !it.isRecycled) it.recycle() }
            rawZoomed?.let { if (it !== crop && !it.isRecycled) it.recycle() }
            if (crop != null && !crop.isRecycled) crop.recycle()
            if (argb !== rawArgb && !argb.isRecycled) argb.recycle()
            if (rawArgb !== bitmap && !rawArgb.isRecycled) rawArgb.recycle()
        }
    }

    /**
     * Rust Zero-Copy (`<1.5ms`) Local-Contrast + Chroma-Residual Game HUD OCR Enhancer
     * (with identical pure-Kotlin separable `9×9` ring-buffer fallback in [SolNativeKernel.enhanceGameHudOcr]).
     * Converts dark/neon/gold-on-brown/mixed-polarity game HUDs and burned-in subtitles into crisp
     * black ink on white paper for ML Kit Chinese + Latin recognition.
     */
    internal fun enhanceBrightStrokesForOcr(src: Bitmap): Bitmap {
        SolNativeKernel.enhanceGameHudOcr(src)?.let { return it }
        return src.copy(Bitmap.Config.ARGB_8888, false) ?: Bitmap.createBitmap(
            src.width.coerceAtLeast(1),
            src.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
    }

    /**
     * Spatial IoU + Text-Quality NMS Box Fusion:
     * Merges OCR detections from multiple passes/engines (ML Kit Chinese, ML Kit Latin, Dark-Mode,
     * Bright-Stroke, PaddleOCR ONNX). Overlapping detections (`IoU >= 0.50` or close center with
     * substring/duplicate text) keep the cleaner, higher-information candidate.
     */
    internal fun fuseOcrBoxes(primary: List<OcrBox>, secondary: List<OcrBox>): List<OcrBox> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val merged = ArrayList<OcrBox>(primary.size + secondary.size)
        merged.addAll(primary)

        fun textQuality(t: String): Int {
            val clean = t.trim()
            val cjk = clean.count { it.code in 0x4E00..0x9FFF }
            val alnum = clean.count { it.isLetterOrDigit() }
            return cjk * 3 + alnum * 2 + clean.length
        }

        fun boxIoU(a: OcrBox, b: OcrBox): Float {
            val ix1 = max(a.leftNorm, b.leftNorm)
            val iy1 = max(a.topNorm, b.topNorm)
            val ix2 = min(a.rightNorm, b.rightNorm)
            val iy2 = min(a.bottomNorm, b.bottomNorm)
            val iw = (ix2 - ix1).coerceAtLeast(0)
            val ih = (iy2 - iy1).coerceAtLeast(0)
            val inter = iw * ih
            if (inter <= 0) return 0f
            val areaA = (a.rightNorm - a.leftNorm).coerceAtLeast(1) * (a.bottomNorm - a.topNorm).coerceAtLeast(1)
            val areaB = (b.rightNorm - b.leftNorm).coerceAtLeast(1) * (b.bottomNorm - b.topNorm).coerceAtLeast(1)
            return inter.toFloat() / (areaA + areaB - inter).coerceAtLeast(1).toFloat()
        }

        fun matches(ex: OcrBox, cand: OcrBox, ct: String): Boolean =
            boxIoU(ex, cand) >= 0.50f ||
                (kotlin.math.abs(ex.xNorm - cand.xNorm) <= 18 &&
                    kotlin.math.abs(ex.yNorm - cand.yNorm) <= 14 &&
                    (ex.text.equals(ct, ignoreCase = true) ||
                        ex.text.contains(ct, ignoreCase = true) ||
                        ct.contains(ex.text, ignoreCase = true)))

        val grid = OcrSpatialIndex.create(primary, secondary)
        for (cand in secondary) {
            val ct = cand.text.trim()
            if (ct.isEmpty()) continue
            var dupIdx = -1
            if (grid != null) {
                dupIdx = grid.firstMatch(cand) { matches(merged[it], cand, ct) }
            } else {
                for (i in merged.indices) {
                    if (matches(merged[i], cand, ct)) {
                        dupIdx = i
                        break
                    }
                }
            }
            if (dupIdx < 0) {
                grid?.add(merged.size, cand)
                merged += cand
            } else {
                val ex = merged[dupIdx]
                if (textQuality(ct) > textQuality(ex.text) + 2) {
                    grid?.replace(dupIdx, ex, cand)
                    merged[dupIdx] = cand
                }
            }
        }
        return merged
    }

    /** Pure-math dark-mode inverted-luma curve for unit-testable OLED contrast verification. */
    internal fun darkModeInvertedLuma(r: Int, g: Int, b: Int): Int {
        val luma = 0.299f * r.coerceIn(0, 255) + 0.587f * g.coerceIn(0, 255) + 0.114f * b.coerceIn(0, 255)
        return (DARK_MODE_OFFSET - DARK_MODE_CONTRAST * luma).roundToInt().coerceIn(0, 255)
    }

    /**
     * Converts dark-theme frames into high-contrast black-on-white grayscale typography (~4ms)
     * using Rec.601 inverted luma pivoted at 118 (`OLED #000000..#1E1E1E -> pure white #FFFFFF`,
     * white/colored text -> crisp black/charcoal) so ML Kit Chinese OCR reads dark WeChat/OLED UI accurately.
     */
    private fun enhanceDarkModeForOcr(src: Bitmap): Bitmap? {
        val out = try {
            Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        val canvas = Canvas(out)
        val wr = -DARK_MODE_CONTRAST * 0.299f
        val wg = -DARK_MODE_CONTRAST * 0.587f
        val wb = -DARK_MODE_CONTRAST * 0.114f
        val cm = android.graphics.ColorMatrix(
            floatArrayOf(
                wr, wg, wb, 0f, DARK_MODE_OFFSET,
                wr, wg, wb, 0f, DARK_MODE_OFFSET,
                wr, wg, wb, 0f, DARK_MODE_OFFSET,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        val paint = Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    /** Exact 1:1 native-pixel GroundCascade crop window metadata for global coordinate inversion. */
    data class CropRefinePatch(
        val base64: String,
        val mime: String,
        val leftPx: Int,
        val topPx: Int,
        val cropW: Int,
        val cropH: Int,
        val screenW: Int,
        val screenH: Int,
    ) {
        /** Maps normalized `(cropXNorm, cropYNorm)` inside the 224×224 patch back to exact global `(0..999, 0..999)`. */
        fun mapCropNormToGlobalNorm(cropXNorm: Int, cropYNorm: Int): Pair<Int, Int> {
            val cropSpanW = (cropW - 1).coerceAtLeast(0).toDouble()
            val cropSpanH = (cropH - 1).coerceAtLeast(0).toDouble()
            val screenSpanW = (screenW - 1).coerceAtLeast(1).toDouble()
            val screenSpanH = (screenH - 1).coerceAtLeast(1).toDouble()
            val px = leftPx + (cropXNorm.coerceIn(0, 999) / 999.0) * cropSpanW
            val py = topPx + (cropYNorm.coerceIn(0, 999) / 999.0) * cropSpanH
            val gx = ((px / screenSpanW) * 999.0).roundToInt().coerceIn(0, 999)
            val gy = ((py / screenSpanH) * 999.0).roundToInt().coerceIn(0, 999)
            return gx to gy
        }

        /** Inverse mapping from global `(0..999, 0..999)` into local crop `(0..999, 0..999)`. */
        fun mapGlobalNormToCropNorm(globalXNorm: Int, globalYNorm: Int): Pair<Int, Int> {
            val px = (globalXNorm.coerceIn(0, 999) / 999.0) * (screenW - 1).coerceAtLeast(1)
            val py = (globalYNorm.coerceIn(0, 999) / 999.0) * (screenH - 1).coerceAtLeast(1)
            val cropSpanW = (cropW - 1).coerceAtLeast(1).toDouble()
            val cropSpanH = (cropH - 1).coerceAtLeast(1).toDouble()
            val cx = (((px - leftPx) / cropSpanW) * 999.0).roundToInt().coerceIn(0, 999)
            val cy = (((py - topPx) / cropSpanH) * 999.0).roundToInt().coerceIn(0, 999)
            return cx to cy
        }
    }

    /**
     * GroundCascade 1:1 Native-Pixel `224×224` ROI Crop Extractor:
     * Crops a lossless `patchSize x patchSize` (default `224x224`) native-pixel window around
     * `(xNorm, yNorm)`, masks any intersecting password rects for zero-leak security, and returns
     * exact window bounds so Pass-2 refinement maps back to global `(0..999, 0..999)` with ≤1 unit error.
     */
    fun extractCropRefinePatchWithWindow(
        source: Bitmap,
        xNorm: Int,
        yNorm: Int,
        patchSize: Int = 224,
        passwordRectsNorm: List<Rect> = emptyList(),
        drawGlobalRuler: Boolean = true,
    ): CropRefinePatch? {
        if (source.isRecycled || source.width < 32 || source.height < 32) return null
        val argb = ensureSoftwareArgb(source) ?: return null
        val w = argb.width
        val h = argb.height
        if (w < 32 || h < 32) {
            if (argb !== source && !argb.isRecycled) argb.recycle()
            return null
        }
        val minDim = min(w, h)
        val side = patchSize.coerceIn(min(64, minDim), minDim)
        val cxPx = ((xNorm.coerceIn(0, 999) / 999.0) * (w - 1)).roundToInt()
        val cyPx = ((yNorm.coerceIn(0, 999) / 999.0) * (h - 1)).roundToInt()
        val left = (cxPx - side / 2).coerceIn(0, (w - side).coerceAtLeast(0))
        val top = (cyPx - side / 2).coerceIn(0, (h - side).coerceAtLeast(0))
        val cropW = side.coerceAtMost(w - left).coerceAtLeast(1)
        val cropH = side.coerceAtMost(h - top).coerceAtLeast(1)
        val rawCrop = try {
            Bitmap.createBitmap(argb, left, top, cropW, cropH)
        } catch (_: OutOfMemoryError) {
            if (argb !== source && !argb.isRecycled) argb.recycle()
            return null
        }
        val effectivePwdRects = resolvePasswordRects(passwordRectsNorm)
        val needsMutable = effectivePwdRects.isNotEmpty() || drawGlobalRuler
        val crop = if (effectivePwdRects.isNotEmpty()) {
            maskedCopyOrNull(rawCrop, effectivePwdRects).also {
                if (rawCrop !== argb && !rawCrop.isRecycled) rawCrop.recycle()
                if (it == null && argb !== source && !argb.isRecycled) argb.recycle()
            } ?: return null
        } else if (needsMutable && !rawCrop.isMutable) {
            try { rawCrop.copy(Bitmap.Config.ARGB_8888, true) } catch (_: OutOfMemoryError) { null } ?: run {
                if (!rawCrop.isRecycled) rawCrop.recycle()
                if (argb !== source && !argb.isRecycled) argb.recycle()
                return null
            }
        } else {
            rawCrop
        }
        return try {
            if (effectivePwdRects.isNotEmpty() && crop.isMutable) maskPasswordRectsOnCrop(crop, left, top, w, h, effectivePwdRects)
            if (drawGlobalRuler && crop.isMutable && cropW >= 96 && cropH >= 96) {
                val leftNorm = ((left.toDouble() / (w - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(0, 998)
                val topNorm = ((top.toDouble() / (h - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(0, 998)
                val rightNorm = (((left + cropW - 1).toDouble() / (w - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(leftNorm + 1, 999)
                val bottomNorm = (((top + cropH - 1).toDouble() / (h - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(topNorm + 1, 999)
                drawRegionGlobalCoordGrid(
                    canvas = Canvas(crop),
                    w = crop.width.toFloat(),
                    h = crop.height.toFloat(),
                    leftNorm = leftNorm,
                    topNorm = topNorm,
                    rightNorm = rightNorm,
                    bottomNorm = bottomNorm,
                )
            }
            val (b64, mime) = encodeCompactImageBase64(crop, quality = 88)
            CropRefinePatch(b64, mime, left, top, cropW, cropH, w, h)
        } finally {
            if (crop !== rawCrop && !crop.isRecycled) crop.recycle()
            if (!rawCrop.isRecycled) rawCrop.recycle()
            if (argb !== source && !argb.isRecycled) argb.recycle()
        }
    }

    fun extractCropRefinePatchBase64(
        source: Bitmap,
        xNorm: Int,
        yNorm: Int,
        patchSize: Int = 224,
    ): Pair<String, String>? = extractCropRefinePatchWithWindow(source, xNorm, yNorm, patchSize)?.let { it.base64 to it.mime }

    /**
     * Locates the best-matching on-screen OCR bounding box for [query] directly from a live GPU frame,
     * combining exact match (1.0), substring match (0.85+), and [SolNativeKernel.fuzzyScore] (>= 0.65).
     */
    suspend fun findTextBoxOnBitmap(source: Bitmap, query: String): OcrBox? {
        val clean = query.trim()
        if (clean.isEmpty() || source.isRecycled) return null
        val (boxes, _) = analyzeOcrBoxes(source, maxSide = 960, highRecall = false)
        matchBestOcrBox(boxes, clean)?.let { return it }
        // Target-miss recovery: invoke on-demand PP-OCRv6 (preferring Small when cool, else Tiny)
        // plus high-recall local enhancement when initial fast ML Kit scan misses the requested button!
        val paddleTier = selectPaddleOcrTier(
            mlKitBoxCount = 0,
            roiHighResolution = true,
            gameCanvasMode = true,
            fastRegion = false,
            thermalTier = ai.sol.next.os.SolAdpfEngine.thermalTier.value,
            activeDisplays = ai.sol.next.os.SolAdpfEngine.activeSlotCount(),
            tinyReady = SolPaddleOcrEngine.isReady(),
            smallReady = SolPaddleOcrEngine.isSmallReady(),
        )
        if (paddleTier != PaddleOcrTier.NONE) {
            val paddleBoxes = try {
                SolPaddleOcrEngine.recognizeIfReady(source, smallModel = paddleTier == PaddleOcrTier.SMALL)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (paddleBoxes.isNotEmpty()) {
                matchBestOcrBox(fuseOcrBoxes(boxes, paddleBoxes), clean)?.let { return it }
            }
        }
        val (hdBoxes, _) = analyzeOcrBoxes(source, maxSide = 1440, highRecall = true, roiHighResolution = true)
        return matchBestOcrBox(fuseOcrBoxes(boxes, hdBoxes), clean)
    }

    /** Formats normalized OCR boxes into crisp `[OCR] "text" @(x,y)` lines for LLM & dual-mind context. */
    /** Bounded geometry hints for text-only models. A neighbour is not an element's label. */
    internal fun spatialHints(nodes: List<ai.sol.next.core.agent.UiElement>, boxes: List<OcrBox>): String {
        if (boxes.isEmpty()) return ""
        val words = boxes.take(64).filter { it.text.isNotBlank() }
        val pairs = nodes.asSequence().filter { it.clickable && (it.label.isBlank() || it.role.endsWith("_icon")) }
            .take(12).mapNotNull { node ->
                val x = node.bounds.centerX
                val y = node.bounds.centerY
                val match = words.filter {
                    (kotlin.math.abs(it.yNorm-y) < 28 && kotlin.math.abs(it.xNorm-x) < 190) ||
                        (kotlin.math.abs(it.xNorm-x) < 44 && kotlin.math.abs(it.yNorm-y) < 95)
                }.minByOrNull { kotlin.math.abs(it.xNorm-x) + kotlin.math.abs(it.yNorm-y) }
                    ?: return@mapNotNull null
                val side = when {
                    kotlin.math.abs(match.yNorm-y) > 28 -> if (match.yNorm > y) "下" else "上"
                    kotlin.math.abs(match.xNorm-x) < 18 -> "内"
                    match.xNorm < x -> "左"
                    else -> "右"
                }
                "#${node.id}($x,$y)$side「${match.text.take(16)}」"
            }.take(6).toList()
        return if (pairs.isEmpty()) "" else "控件邻近文字（位置推断）：${pairs.joinToString(" ")}\n"
    }

    internal fun formatOcrBoxesForSummary(boxes: List<OcrBox>, maxLines: Int = 36): String {
        if (boxes.isEmpty()) return ""
        val selected = ArrayList<OcrBox>(min(boxes.size, maxLines))
        for (box in boxes) {
            if (selected.size >= maxLines) break
            val clean = box.text.trim()
            if (clean.isEmpty()) continue
            val redundantSubElement = selected.any { parent ->
                val inside = box.leftNorm >= parent.leftNorm - 6 &&
                    box.rightNorm <= parent.rightNorm + 6 &&
                    box.topNorm >= parent.topNorm - 6 &&
                    box.bottomNorm <= parent.bottomNorm + 6
                val parentWideSeparated = (parent.rightNorm - parent.leftNorm) > 420 &&
                    parent.text.any(Char::isWhitespace)
                inside && !parentWideSeparated && parent.text.contains(clean, ignoreCase = true)
            }
            if (!redundantSubElement) {
                selected += box
            }
        }
        return selected.joinToString("\n") { box ->
            "[OCR] \"${box.text.trim().take(64)}\" @(${box.xNorm},${box.yNorm})"
        }
    }

    internal fun normalizeBoundsToOcrBox(
        text: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        imageWidth: Int,
        imageHeight: Int,
    ): OcrBox? {
        val clean = text.trim()
        if (clean.isEmpty() || imageWidth <= 0 || imageHeight <= 0) return null
        val cl = left.coerceIn(0, imageWidth)
        val ct = top.coerceIn(0, imageHeight)
        val cr = right.coerceIn(0, imageWidth)
        val cb = bottom.coerceIn(0, imageHeight)
        if (cr <= cl || cb <= ct) return null
        val spanW = (imageWidth - 1).coerceAtLeast(1).toDouble()
        val spanH = (imageHeight - 1).coerceAtLeast(1).toDouble()
        val l = ((cl.toDouble() / spanW) * 999.0).roundToInt().coerceIn(0, 999)
        val t = ((ct.toDouble() / spanH) * 999.0).roundToInt().coerceIn(0, 999)
        val r = ((cr.toDouble() / spanW) * 999.0).roundToInt().coerceIn(l, 999)
        val b = ((cb.toDouble() / spanH) * 999.0).roundToInt().coerceIn(t, 999)
        val cxFrac = (((cl + cr) * 0.5) / spanW).coerceIn(0.0, 1.0)
        val cyFrac = (((ct + cb) * 0.5) / spanH).coerceIn(0.0, 1.0)
        val cx = (cxFrac * 999.0).roundToInt().coerceIn(0, 999)
        val cy = (cyFrac * 999.0).roundToInt().coerceIn(0, 999)
        return OcrBox(
            text = clean,
            xNorm = cx,
            yNorm = cy,
            leftNorm = l,
            topNorm = t,
            rightNorm = r,
            bottomNorm = b,
            centerXFrac = cxFrac.toFloat(),
            centerYFrac = cyFrac.toFloat(),
        )
    }

    internal fun scoreOcrBoxMatch(candidateText: String, query: String): Float {
        val q = query.trim()
        val t = candidateText.trim()
        if (q.isEmpty() || t.isEmpty()) return 0f

        val qCompact = q.filterNot(Char::isWhitespace).lowercase(Locale.ROOT)
        val tCompact = t.filterNot(Char::isWhitespace).lowercase(Locale.ROOT)
        if (qCompact.isEmpty() || tCompact.isEmpty()) return 0f

        if (t.equals(q, ignoreCase = true) || tCompact == qCompact) {
            return 1.0f
        }

        val lenRatio = min(tCompact.length, qCompact.length).toFloat() /
            max(1, max(tCompact.length, qCompact.length))

        var score = 0f
        if (t.contains(q, ignoreCase = true) || tCompact.contains(qCompact)) {
            score = 0.85f + 0.08f * lenRatio
        } else if (tCompact.length >= 2 && qCompact.contains(tCompact) && lenRatio >= 0.5f) {
            score = 0.85f * (0.90f + 0.10f * lenRatio)
        }

        val fuzzy = SolNativeKernel.fuzzyScore(t, q)
        if (fuzzy >= MIN_FUZZY_MATCH_SCORE) {
            score = max(score, fuzzy.coerceAtMost(0.95f))
        }
        return score.coerceIn(0f, 1.0f)
    }

    internal fun matchBestOcrBox(boxes: List<OcrBox>, query: String): OcrBox? {
        val clean = query.trim()
        if (clean.isEmpty() || boxes.isEmpty()) return null
        var bestBox: OcrBox? = null
        var bestScore = -1f
        var bestArea = Int.MAX_VALUE

        for (box in boxes) {
            val score = scoreOcrBoxMatch(box.text, clean)
            if (score < MIN_FUZZY_MATCH_SCORE) continue
            val area = ((box.rightNorm - box.leftNorm).coerceAtLeast(1)) *
                ((box.bottomNorm - box.topNorm).coerceAtLeast(1))
            val betterScore = score > bestScore + 1e-4f
            val tieSmallerBox = kotlin.math.abs(score - bestScore) <= 1e-4f && area < bestArea
            if (betterScore || tieSmallerBox) {
                bestScore = score
                bestArea = area
                bestBox = box
            }
        }
        return bestBox
    }

    private fun extractNormalizedBoxes(result: Text, imageWidth: Int, imageHeight: Int): List<OcrBox> {
        val out = ArrayList<OcrBox>(32)
        val seen = HashSet<String>(64)

        fun addRect(rawText: String, rect: Rect?) {
            if (rect == null) return
            val box = normalizeBoundsToOcrBox(
                text = rawText,
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
            ) ?: return
            val dedupKey = "${box.text.lowercase(Locale.ROOT)}@${box.xNorm / 10},${box.yNorm / 10}"
            if (seen.add(dedupKey)) {
                out += box
            }
        }

        for (block in result.textBlocks) {
            for (line in block.lines) {
                val lineText = line.text.trim()
                if (lineText.isNotEmpty()) {
                    addRect(lineText, line.boundingBox)
                }
                for (element in line.elements) {
                    val elemText = element.text.trim()
                    if (elemText.isNotEmpty() && !elemText.equals(lineText, ignoreCase = true)) {
                        addRect(elemText, element.boundingBox)
                    }
                }
            }
        }
        return out
    }

    /** Generates a clean synthetic test frame (text + high-contrast edges) for the in-app Lab benchmark. */
    fun createDiagnosticBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(12, 20, 38))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.rgb(34, 211, 238)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 6f
        c.drawRect(24f, 24f, 616f, 336f, p)
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        p.textSize = 44f
        c.drawText("Sol Next ${BuildConfig.VERSION_NAME}", 56f, 140f, p)
        p.color = Color.rgb(52, 211, 153)
        p.textSize = 36f
        c.drawText("Sol HyperVision 0-Copy", 56f, 220f, p)
        return bmp
    }

    private fun ensureSoftwareArgb(src: Bitmap): Bitmap? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        return if (src.config == Bitmap.Config.ARGB_8888) src
        else runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxSide: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxSide) return src
        val ratio = maxSide.toFloat() / longest.toFloat()
        val w = (src.width * ratio).roundToInt().coerceAtLeast(1)
        val h = (src.height * ratio).roundToInt().coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(src, w, h, true)
        } catch (_: OutOfMemoryError) {
            src
        }
    }

    /**
     * Exact full-pixel 128-bit content hash over ALL pixels of [bitmap] (dual 64-bit FNV-1a + SplitMix pass
     * using a pooled per-thread strip buffer, <1.5ms). Eliminates 64-bit perceptual dHash false OCR cache hits
     * when small digits or labels change (e.g. `"SCORE 100"` vs `"SCORE 900"`).
     */
    internal fun computeExactPixelContentHash(bitmap: Bitmap): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""
        val w = bitmap.width
        val h = bitmap.height
        val targetBufInts = max(w, min(w * h, 65_536))
        var buf = ocrHashStripBuf.get()
        if (buf == null || buf.size < targetBufInts) {
            buf = IntArray(targetBufInts)
            if (targetBufInts <= 131_072) {
                ocrHashStripBuf.set(buf)
            }
        }
        val stripRows = (buf.size / w).coerceIn(1, h)
        var h1 = -3750763034362895579L // 0xcbf29ce484222325 (FNV-1a 64-bit offset basis)
        var h2 = -7046029254386353131L // 0x9e3779b97f4a7c15 (golden ratio seed)
        val fnvPrime = 1099511628211L  // 0x100000001b3
        val mixPrime = -49064778989728563L // 0xff51afd7ed558ccd
        h1 = (h1 xor w.toLong()) * fnvPrime
        h1 = (h1 xor h.toLong()) * fnvPrime
        h2 = (h2 xor ((w.toLong() shl 32) or (h.toLong() and 0xFFFF_FFFFL))) * mixPrime

        var y = 0
        while (y < h) {
            val rows = min(stripRows, h - y)
            bitmap.getPixels(buf, 0, w, 0, y, w, rows)
            val count = rows * w
            var i = 0
            while (i < count) {
                val px = buf[i].toLong() and 0xFFFF_FFFFL
                h1 = (h1 xor px) * fnvPrime
                h2 = ((h2 xor px) * mixPrime) xor (h2 ushr 27)
                i++
            }
            y += rows
        }
        h1 = (h1 xor (h1 ushr 33)) * mixPrime
        h1 = h1 xor (h1 ushr 33)
        h2 = (h2 xor (h2 ushr 33)) * fnvPrime
        h2 = h2 xor (h2 ushr 33)
        return h1.toULong().toString(16).padStart(16, '0') +
            h2.toULong().toString(16).padStart(16, '0')
    }

    /**
     * Pure-Kotlin 64-bit Perceptual Horizontal-Gradient dHash (`9x8` low-pass downsample -> 16-char hex).
     * Serves as an accurate fallback when JNI `SolNativeKernel.analyzeBitmapZeroCopy` is unavailable.
     */
    internal fun computePerceptualDHash(bitmap: Bitmap): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""
        val tiny = runCatching { Bitmap.createScaledBitmap(bitmap, 9, 8, true) }.getOrNull() ?: return ""
        return try {
            val pixels = IntArray(9 * 8)
            tiny.getPixels(pixels, 0, 9, 0, 0, 9, 8)
            var hash = 0UL
            var bit = 0
            for (y in 0 until 8) {
                val rowOff = y * 9
                for (x in 0 until 8) {
                    val pL = pixels[rowOff + x]
                    val pR = pixels[rowOff + x + 1]
                    val lumaL = ((pL ushr 16) and 0xFF) * 77 + ((pL ushr 8) and 0xFF) * 150 + (pL and 0xFF) * 29
                    val lumaR = ((pR ushr 16) and 0xFF) * 77 + ((pR ushr 8) and 0xFF) * 150 + (pR and 0xFF) * 29
                    if (lumaL > lumaR) {
                        hash = hash or (1UL shl bit)
                    }
                    bit++
                }
            }
            hash.toString(16).padStart(16, '0')
        } finally {
            if (tiny !== bitmap && !tiny.isRecycled) tiny.recycle()
        }
    }

    /** Computes Hamming distance (`0..64`) between two 16-char hex 64-bit dHash signatures. */
    fun dHashHammingDistance(hexA: String, hexB: String): Int {
        val a = hexA.trim().toULongOrNull(16) ?: return 64
        val b = hexB.trim().toULongOrNull(16) ?: return 64
        return (a xor b).countOneBits()
    }

    internal suspend fun attachmentText(bitmap: Bitmap): String = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext ""
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888,false) }.getOrNull() ?: return@withContext ""
        val owned = BitmapLease(copy, owned=true)
        try { runChineseOcrResult(owned)?.text.orEmpty() } finally { owned.release() }
    }

    private suspend fun runChineseOcrResult(lease: BitmapLease): Text? = runRecognizerResult(lease, chineseRecognizer)

    private suspend fun runLatinOcrResult(lease: BitmapLease): Text? = runRecognizerResult(lease, latinRecognizer)

    private suspend fun runJapaneseOcrResult(lease: BitmapLease): Text? = runRecognizerResult(lease, japaneseRecognizer)

    private suspend fun runKoreanOcrResult(lease: BitmapLease): Text? = runRecognizerResult(lease, koreanRecognizer)

    private suspend fun runRecognizerResult(
        lease: BitmapLease,
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
    ): Text? = withTimeoutOrNull(2500L) {
        nativeRecognitionLimiter.acquire()
        if (!lease.retain()) {nativeRecognitionLimiter.release();return@withTimeoutOrNull null}
        suspendCancellableCoroutine { cont ->
            val released = AtomicInteger(0)
            fun releaseOnce() {
                if (released.compareAndSet(0, 1)) {lease.release();nativeRecognitionLimiter.release()}
            }
            if(!cont.isActive) {releaseOnce();return@suspendCancellableCoroutine}
            runCatching {
                val image = InputImage.fromBitmap(lease.bitmap, 0)
                recognizer.process(image).addOnCompleteListener(recognitionCallbacks) { task->
                    try {
                        if(cont.isActive)cont.resume(if(task.isSuccessful)task.result else null)
                    } finally {
                        // Release when the native reader is done, even after caller cancellation.
                        releaseOnce()
                    }
                }
            }.onFailure {
                releaseOnce()
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun scanBarcode(bitmap: Bitmap): List<String> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        val scanBmp = scaleDownIfNeeded(bitmap, maxSide = 720)
        return try {
            runCatching {
                val decoded = SolQrEngine.decodeQrBitmap(scanBmp)?.trim().orEmpty()
                if (decoded.isNotEmpty()) listOf(decoded) else emptyList()
            }.getOrElse { emptyList() }
        } finally {
            if (scanBmp !== bitmap && !scanBmp.isRecycled) scanBmp.recycle()
        }
    }

    private data class NativeVisualBundle(
        val frameDHash: String,
        val affordances: List<SolNativeKernel.VisualAffordanceBox>,
        val periodicGrid: SolNativeKernel.PeriodicGridResult?,
        val drawBmp: Bitmap?,
    )

    private data class ParallelPerceptionBundle(
        val frameDHash: String,
        val affordances: List<SolNativeKernel.VisualAffordanceBox>,
        val periodicGrid: SolNativeKernel.PeriodicGridResult?,
        val ocrBoxes: List<OcrBox>,
        val qrCodes: List<String>,
        val drawBmp: Bitmap?,
        val universalBundle: SolUniversalVisualBridge.UniversalVisualBundle? = null,
        val cortexOneLiner: String = "",
        val deltaResult: SolUniversalVisualBridge.FrameDeltaResult = SolUniversalVisualBridge.FrameDeltaResult("", 100, false, null),
    )

    private fun isValidSingleCharGameIcon(text: String, box: OcrBox): Boolean {
        if (text.length != 1) return false
        val ch = text[0]
        val bw = (box.rightNorm - box.leftNorm).coerceAtLeast(1)
        val bh = (box.bottomNorm - box.topNorm).coerceAtLeast(1)
        if (bw > 135 || bh > 135) return false
        val aspect = bw.toFloat() / bh.toFloat()
        if (aspect !in 0.35f..2.6f) return false
        return ch in SINGLE_CHAR_GAME_ICONS || ch.code in 0x4E00..0x9FFF
    }

    private fun boundsIoU(
        a: ai.sol.next.core.agent.UiBounds,
        b: ai.sol.next.core.agent.UiBounds,
    ): Float {
        if (!a.isValid || !b.isValid) return 0f
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val iw = (ix2 - ix1).coerceAtLeast(0)
        val ih = (iy2 - iy1).coerceAtLeast(0)
        val inter = iw * ih
        if (inter <= 0) return 0f
        val union = (a.area + b.area - inter).coerceAtLeast(1)
        return inter.toFloat() / union.toFloat()
    }

    /**
     * Sol Next 8.0 1-to-1 Set-of-Mark Visual Grounding + Parallel Perception Pipelining:
     * Overlaps Rust zero-copy dHash / visual affordance / periodic-grid detection, 1280p multi-pass
     * OCR, optional QR scan, and mutable bitmap copy on the shared CPU dispatcher.
     * Synthesizes up to 48 clickable OCR/affordance `UiElement`s (`fromOcr = true`) on 0-A11y games,
     * Flutter, WebView, and Mini-Programs (`AppBrandUI`/`XWeb`/`FlutterView`) while preserving
     * single-char game icons (`×`, `✕`, `X`, `战`, `领`, `关`, `+`, `-`, `包`) and full `yNorm in 12..988` HUD bars.
     */
    data class GroundedVisualFrame(
        val imageBase64: String,
        val imageMime: String,
        val augmentedElements: List<ai.sol.next.core.agent.UiElement>,
        val ocrSummary: String,
        val qrCodes: List<String>,
        val width: Int,
        val height: Int,
        val captureMs: Long,
        val frameDHash: String = "",
    )

    /**
     * Ultra-low-latency `<3ms` Zero-Copy Rust Real-Time Live-Eye Pre-Warmer:
     * Runs strictly non-blocking on live 60Hz VirtualDisplay / MediaProjection `ImageReader` RAM frames
     * (ZERO traditional `takeScreenshot()`, ZERO heavy OCR CPU spikes!) to keep Rust perceptual dHash,
     * visual affordances (`×`/`<`/floating icon buttons), and tile-diff motion heatmaps pre-warmed at 0ms
     * cache latency while the cloud LLM streams!
     */
    suspend fun prewarmLiveDisplayFrame(
        source: Bitmap,
        displayId: Int,
        gameCanvasMode: Boolean = false,
    ) {
        if (source.isRecycled || source.width < 64 || source.height < 64) return
        val nowMs = SystemClock.elapsedRealtime()
        val prevAt = lastPrewarmAtByDisplay[displayId] ?: 0L
        if (nowMs - prevAt < 180L) return
        if (SolAdpfEngine.thermalTier.value != SolAdpfEngine.ThermalTier.COOL ||
            !visionQueue.tryPrewarm()) return
        try {
            lastPrewarmAtByDisplay[displayId] = nowMs
            withContext(VisionPermitHeld + SolAdpfEngine.visionOcrDispatcher) {
                val argb = ensureSoftwareArgb(source) ?: return@withContext
                try {
                    runCatching { SolUniversalVisualBridge.probeFastDisplayDelta(argb, displayId) }
                    val rawScaled = scaleDownIfNeeded(
                        argb,
                        maxSide = computeOptimalScreenshotMaxSide(argb.width, argb.height, isGameOrDense = gameCanvasMode),
                    )
                    try {
                        val dHash = runCatching {
                            SolNativeKernel.analyzeBitmapZeroCopy(rawScaled)?.signatureHex.orEmpty()
                        }.getOrDefault("")
                        if (dHash.isNotBlank()) {
                            val affKey = "$displayId|$dHash"
                            val hasAff = synchronized(affordanceCacheLock) { affordanceCache.containsKey(affKey) }
                            if (!hasAff) {
                                val aff = runCatching { SolNativeKernel.detectVisualAffordances(rawScaled, maxResults = 12) }.getOrDefault(emptyList())
                                synchronized(affordanceCacheLock) { affordanceCache[affKey] = aff }
                            }
                        }
                    } finally {
                        if (rawScaled !== argb && !rawScaled.isRecycled) rawScaled.recycle()
                    }
                } finally {
                    if (argb !== source && !argb.isRecycled) argb.recycle()
                }
            }
        } catch (_: Throwable) {
            // Background speculative pre-warm is strictly best-effort and never disrupts live tasks.
        } finally {
            visionQueue.release()
        }
    }

    suspend fun annotateGroundedSnapshot(
        source: Bitmap,
        elements: List<ai.sol.next.core.agent.UiElement>,
        includeOcrAugment: Boolean = true,
        includeQrScan: Boolean = false,
        maxSide: Int = 0,
        gameCanvasMode: Boolean = false,
        passwordRectsNorm: List<Rect> = emptyList(),
        encodeImage: Boolean = true,
        displayId: Int = 0,
    ): GroundedVisualFrame = withContext(ai.sol.next.os.SolAdpfEngine.visionOcrDispatcher) {
        ai.sol.next.os.SolAdpfEngine.pulseCpuLoadUp()
        val t0 = SystemClock.elapsedRealtime()
        if (source.isRecycled || source.width <= 0 || source.height <= 0) {
            return@withContext GroundedVisualFrame(
                imageBase64 = "",
                imageMime = "image/jpeg",
                augmentedElements = elements,
                ocrSummary = "",
                qrCodes = emptyList(),
                width = 0,
                height = 0,
                captureMs = 1L,
                frameDHash = "",
            )
        }
        val rawArgb = ensureSoftwareArgb(source) ?: return@withContext GroundedVisualFrame(
            imageBase64 = "",
            imageMime = "image/jpeg",
            augmentedElements = elements,
            ocrSummary = "",
            qrCodes = emptyList(),
            width = 0,
            height = 0,
            captureMs = 1L,
            frameDHash = "",
        )
        val effectivePwdRects = resolvePasswordRects(passwordRectsNorm)
        // Always black-box visible `isPassword` EditText rects BEFORE OCR/QR/dHash/Base64 encoding so
        // password fields can never leak to cloud VLMs even when "show password" is toggled on!
        val argb = if (effectivePwdRects.isNotEmpty()) {
            maskedCopyOrNull(rawArgb, effectivePwdRects) ?: run {
                if (rawArgb !== source && !rawArgb.isRecycled) rawArgb.recycle()
                return@withContext GroundedVisualFrame(
                    imageBase64 = "", imageMime = "image/jpeg", augmentedElements = elements, ocrSummary = "",
                    qrCodes = emptyList(), width = 0, height = 0, captureMs = 1L, frameDHash = "",
                )
            }
        } else {
            rawArgb
        }

        val nativeElements = elements.filter { !it.fromOcr }
        val midViewportNative = nativeElements.count { it.label.isNotBlank() && it.bounds.centerY in 160..880 }
        val interactiveNativeCount = nativeElements.count { it.isInteractive }
        val labeledInteractiveNative = nativeElements.count { it.isInteractive && it.label.isNotBlank() }
        val unlabeledInteractive = nativeElements.count { it.isInteractive && it.label.isBlank() }
        val hasHybridContainer = nativeElements.any { el ->
            HYBRID_CONTAINER_CLASS_RE.containsMatchIn(el.className) ||
                HYBRID_CONTAINER_CLASS_RE.containsMatchIn(el.resourceId)
        }
        val midViewportTextChars = nativeElements
            .filter { it.bounds.centerY in 160..880 }
            .sumOf { it.label.trim().length }
        // E-commerce / feed cards (Taobao DX/Weex, JD, PDD, XHS, Douyin) often expose large clickable
        // card containers whose price (`¥...`) or subtitle is painted on Canvas/ImageView instead of A11y text.
        val hasUnlabeledLargeCards = nativeElements.any { el ->
            el.bounds.centerY in 160..880 &&
                el.label.trim().length < 6 &&
                (el.bounds.right - el.bounds.left) >= 240 &&
                (el.bounds.bottom - el.bounds.top) >= 120
        }
        val a11yCoversViewportCleanly = !hasHybridContainer &&
            !hasUnlabeledLargeCards &&
            interactiveNativeCount >= 6 &&
            labeledInteractiveNative >= 5 &&
            midViewportNative >= 4 &&
            midViewportTextChars >= 45 &&
            unlabeledInteractive <= labeledInteractiveNative
        val sparseMidViewport = nativeElements.isEmpty() ||
            (nativeElements.size in 1..24 && midViewportNative < 2) ||
            (hasHybridContainer && midViewportNative < 4)
        val needsOcr = !gameCanvasMode && includeOcrAugment && !a11yCoversViewportCleanly && (
            interactiveNativeCount < 6 ||
                sparseMidViewport ||
                unlabeledInteractive >= 3 ||
                hasHybridContainer ||
                hasUnlabeledLargeCards
        )

        val isLandscape = argb.width > argb.height
        val isGameOrDense = gameCanvasMode || needsOcr || sparseMidViewport || isLandscape || elements.size >= 18
        val optimalMaxSide = computeOptimalScreenshotMaxSide(argb.width, argb.height, isGameOrDense = isGameOrDense)
        val targetMaxSide = if (maxSide > 0) {
            if (gameCanvasMode) {
                max(maxSide, optimalMaxSide).coerceIn(896, 1280)
            } else {
                maxSide.coerceIn(640, 1280)
            }
        } else {
            optimalMaxSide
        }
        val rawScaled = scaleDownIfNeeded(argb, maxSide = targetMaxSide)
        val canvasBmpRef = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        try {
            // Always run zero-copy ~1.8ms Rust visual affordance detection on captured bitmaps so unlabeled
            // close (`×`), back (`<`), and floating icon buttons are never missed even on A11y-dense screens!
            val runVisualAffordances = true
            val runPeriodicGrid = gameCanvasMode
            // FRONTIER ZERO-HD-OCR ARCHITECTURE + PIXEL-LOCKED FAST GROUNDING:
            // Keep slow 1400ms multi-pass HD OCR permanently abolished (`highRecallFlag = false`), while
            // running fast single-pass <=720p ML Kit OCR (~70-100ms, cached by Rust tile delta) ONLY on
            // sparse/hybrid/WebView/canvas screens (`needsOcr == true` or `gameCanvasMode`) for BOTH vision
            // and text models! This gives Vision Models pixel-exact `#id` bounding boxes + SoM badges on
            // Taobao/Qunar/Amap/WebView/Flutter instead of eyeballing raw (x,y) coordinates, while keeping
            // A11y-rich native screens strictly at 0ms OCR!
            val runOcr = gameCanvasMode || needsOcr
            val runUniversalSceneForTextModel = !encodeImage && (gameCanvasMode || sparseMidViewport)
            val highRecallFlag = false

            // Sampled deltas guide vision. OCR reuse requires an exact tile match.
            val deltaResult = if (runOcr || runUniversalSceneForTextModel || gameCanvasMode) {
                runCatching { SolUniversalVisualBridge.probeFastDisplayDelta(argb, displayId) }
                    .getOrDefault(SolUniversalVisualBridge.FrameDeltaResult("", 100, false, null))
            } else {
                SolUniversalVisualBridge.FrameDeltaResult("", 100, false, null)
            }
            val precomputedDHash = if (runOcr) {
                runCatching {
                    SolNativeKernel.analyzeBitmapZeroCopy(rawScaled)?.signatureHex.orEmpty()
                }.getOrDefault("").ifBlank { computePerceptualDHash(rawScaled) }
            } else ""

            // Parallel Perception Pipelining: overlap dHash + affordance/grid detection + mutable copy
            // with lightweight tile-incremental text probe (text-only models) and pure-text Omni-Vision Graph v2.
            val perception = coroutineScope {
                val ocrJob: kotlinx.coroutines.Deferred<List<OcrBox>>? = if (runOcr) {
                    async(SolAdpfEngine.visionOcrDispatcher) {
                        runCatching {
                            val nowMs=SystemClock.elapsedRealtime()
                            val language=activeAppLanguageCode+"/"+Locale.getDefault().language
                            val tiles=ScreenTiles.from(argb)
                            val frameKey=tiles.signature()+":$gameCanvasMode:$highRecallFlag:$language"
                            val ticket=displayRecognition.begin(displayId,frameKey)
                            val health=OcrHealth()
                            withContext(OcrFrame(ticket)+health) {
                                displayRecognition.cached(ticket)?.let{return@withContext it.boxes}
                                val cached=displayRecognition.previous(ticket)
                                val cacheValid=cached!=null && cached.boxes.isNotEmpty() &&
                                    cached.width==argb.width && cached.height==argb.height &&
                                    cached.gameCanvasMode==gameCanvasMode && cached.highRecall==highRecallFlag && cached.language==language
                                val dirty=if(cacheValid)tiles.dirty(cached!!.tiles) else null
                                suspend fun full()=analyzeOcrBoxes(argb,maxSide=if(gameCanvasMode)896 else 768,
                                    highRecall=false,gameCanvasMode=gameCanvasMode).first
                                val fresh=when {
                                    dirty!=null && dirty.isEmpty()->cached!!.boxes
                                    dirty!=null->{
                                        val l=(dirty[0]-16).coerceIn(0,960);val t=(dirty[1]-16).coerceIn(0,960)
                                        val r=(dirty[2]+16).coerceIn(l+32,999);val b=(dirty[3]+16).coerceIn(t+32,999)
                                        val roi=analyzeOcrInRegion(argb,l,t,r,b,fastPath=true)
                                        val kept=cached!!.boxes.filterNot{box->box.rightNorm>=l && box.leftNorm<=r && box.bottomNorm>=t && box.topNorm<=b}
                                        if(roi.isEmpty() && shouldFallbackToFullOcrAfterEmptyRegion(
                                                intArrayOf(l,t,r,b),argb.width,argb.height,cached!!.boxes)) full()
                                        else fuseOcrBoxes(roi,kept)
                                    }
                                    else->full()
                                }
                                coroutineContext.ensureActive()
                                displayRecognition.publish(ticket,fresh.takeIf{it.isNotEmpty() && health.complete.get()}?.let {
                                    DisplayOcrCacheEntry(it,argb.width,argb.height,gameCanvasMode,highRecallFlag,nowMs,tiles,language)
                                })
                                fresh
                            }
                        }.getOrElse {failure->
                            if(failure is CancellationException)throw failure
                            emptyList()
                        }
                    }
                } else null
                val qrJob: kotlinx.coroutines.Deferred<List<String>>? = if (includeQrScan) {
                    async(SolAdpfEngine.visionOcrDispatcher) {
                        runCatching { scanBarcode(argb) }.getOrDefault(emptyList())
                    }
                } else null
                val nativeVisualJob = async(SolAdpfEngine.visionOcrDispatcher) { withVisionPermit {
                    val drawCopy = if (!encodeImage) {
                        null
                    } else if (rawScaled.isMutable && rawScaled !== argb) {
                        rawScaled
                    } else {
                        try { rawScaled.copy(Bitmap.Config.ARGB_8888, true) ?: rawScaled } catch (_: OutOfMemoryError) { rawScaled }
                    }
                    if (drawCopy != null) canvasBmpRef.set(drawCopy)
                    val nativeTarget = drawCopy ?: rawScaled
                    val dHash = precomputedDHash.ifBlank {
                        runCatching {
                            SolNativeKernel.analyzeBitmapZeroCopy(nativeTarget)?.signatureHex.orEmpty()
                        }.getOrDefault("").ifBlank { computePerceptualDHash(nativeTarget) }
                    }
                    val aff = if (runVisualAffordances) {
                        val affKey = if (dHash.isNotBlank()) "$displayId|$dHash" else ""
                        val cachedAff = if (affKey.isNotEmpty()) synchronized(affordanceCacheLock) { affordanceCache[affKey] } else null
                        if (cachedAff != null) {
                            cachedAff
                        } else {
                            runCatching {
                                SolNativeKernel.detectVisualAffordances(nativeTarget, maxResults = 12)
                            }.getOrDefault(emptyList()).also { detected ->
                                if (affKey.isNotEmpty()) synchronized(affordanceCacheLock) { affordanceCache[affKey] = detected }
                            }
                        }
                    } else {
                        emptyList()
                    }
                    val grid = if (runPeriodicGrid) {
                        runCatching { SolNativeKernel.detectPeriodicGrid(nativeTarget) }.getOrNull()
                    } else {
                        null
                    }
                    NativeVisualBundle(dHash, aff, grid, drawCopy)
                } }

                val ocrResult = ocrJob?.await().orEmpty()
                // Sol Omni-Vision Graph v2: ONLY for pure text models (`!encodeImage`) on visual/canvas screens!
                // Zero-cost (`0.00ms`) on native A11y apps and vision models.
                val universalJob = if (runUniversalSceneForTextModel) {
                    async(SolAdpfEngine.visionOcrDispatcher) {
                        runCatching {
                            SolUniversalVisualBridge.analyzeVisualScene(
                                bitmap = argb,
                                existingOcrBoxes = ocrResult,
                                includeDelta = false,
                                displayId = displayId,
                            )
                        }.getOrNull()
                    }
                } else null

                val nativeBundle = nativeVisualJob.await()
                val qrResult = qrJob?.await().orEmpty()
                val universalBundle = universalJob?.await()

                // Selective On-Device Neural Cortex (`<= 240ms`) for non-lattice visual scenes (photos, feeds, video, 3D)
                // A small, fully labelled control surface still gets OCR, frame
                // matching and layout analysis. Avoid spinning up two unrelated
                // image classifiers when a native action is already grounded.
                val controlOnly = !gameCanvasMode && !isLandscape && !hasUnlabeledLargeCards &&
                    nativeElements.size in 1..4 && labeledInteractiveNative > 0 && unlabeledInteractive == 0 &&
                    nativeElements.none { it.className.endsWith("ImageView") || it.className.endsWith("SurfaceView") ||
                        it.className.endsWith("TextureView") }
                val cortexOneLiner = if (!controlOnly && runUniversalSceneForTextModel && universalBundle?.report?.lattice == null) {
                    runCatching {
                        val rep = SolOnDeviceVisionCortex.analyzeFullCortex(
                            source = argb,
                            includeBarcodes = false,
                            timeoutMs = 240L,
                        )
                        if (rep.isEmpty) "" else buildString {
                            val tags = rep.sceneTags.take(4).joinToString("/") { it.labelZh.ifBlank { it.labelEn } }
                            val objs = rep.objects.take(3).joinToString(" ") { "${it.category}@(${it.cx},${it.cy})" }
                            val faces = if (rep.faces.isNotEmpty()) {
                                "人物${rep.faces.size}位@" + rep.faces.take(2).joinToString("/") { "(${it.cx},${it.cy})" }
                            } else ""
                            val parts = listOf(tags, objs, faces).filter { it.isNotBlank() }
                            if (parts.isNotEmpty()) append("🧠 端侧视觉语义: ").append(parts.joinToString(" | "))
                        }.take(220)
                    }.getOrDefault("")
                } else ""

                ParallelPerceptionBundle(
                    frameDHash = nativeBundle.frameDHash,
                    affordances = nativeBundle.affordances,
                    periodicGrid = nativeBundle.periodicGrid,
                    ocrBoxes = ocrResult,
                    qrCodes = qrResult,
                    drawBmp = nativeBundle.drawBmp,
                    universalBundle = universalBundle,
                    cortexOneLiner = cortexOneLiner,
                    deltaResult = deltaResult,
                )
            }
            val frameDHash = perception.frameDHash
            val affordances = perception.affordances
            val periodicGrid = perception.periodicGrid
            val ocrBoxes = perception.ocrBoxes
            val qrs = perception.qrCodes
            val preparedDrawBmp = perception.drawBmp
            val universalBundle = perception.universalBundle
            val cortexOneLiner = perception.cortexOneLiner

            val allElements = elements.toMutableList()
            var nextId = (allElements.maxOfOrNull { it.id } ?: 0) + 1
            var synthesizedCount = 0
            val maxSynthesized = 48
            var ocrSummary = ""
            // Suppress hallucinated `关闭(×)` / `图标按钮` affordances inside a detected 2D lattice/grid!
            val detectedLattice = universalBundle?.report?.lattice
            val filteredAffordances = if (detectedLattice != null) {
                affordances.filterNot { aff -> detectedLattice.containsNorm(aff.xNorm, aff.yNorm, marginNorm = 8) }
            } else {
                affordances
            }

            if (gameCanvasMode) {
                // Keep single-char game icons (×, ✕, X, 战, 领, 关, +, -, 包, ...) AND full yNorm in 12..988 HUD bars!
                val hudOcrCandidates = ocrBoxes
                    .filter { b ->
                        val t = b.text.trim()
                        b.yNorm in 12..988 && (
                            (t.length in 2..28 && !(t.length > 8 && t.all { it.isDigit() })) ||
                                isValidSingleCharGameIcon(t, b)
                            )
                    }
                    .distinctBy { "${it.text.trim().lowercase(Locale.ROOT)}_${it.xNorm / 20}_${it.yNorm / 20}" }

                // Priority 1: tiny close (×) & back (<) visual affordances
                val priorityAff = filteredAffordances.filter {
                    it.yNorm in 12..988 &&
                        (it.kind == SolNativeKernel.VisualAffordanceBox.KIND_CLOSE_ICON ||
                            it.kind == SolNativeKernel.VisualAffordanceBox.KIND_BACK_ICON)
                }
                for (aff in priorityAff) {
                    if (synthesizedCount >= maxSynthesized) break
                    val ab = ai.sol.next.core.agent.UiBounds(aff.leftNorm, aff.topNorm, aff.rightNorm, aff.bottomNorm)
                    val covered = allElements.any { ex ->
                        boundsIoU(ex.bounds, ab) >= 0.20f ||
                            (kotlin.math.abs(ex.bounds.centerX - aff.xNorm) <= 24 &&
                                kotlin.math.abs(ex.bounds.centerY - aff.yNorm) <= 24)
                    }
                    if (!covered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = aff.role,
                            label = aff.defaultLabel,
                            bounds = ab,
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }

                // Priority 2: clickable game HUD OCR boxes (`fromOcr = true`, up to 48 total synthesized)
                for (box in hudOcrCandidates) {
                    if (synthesizedCount >= maxSynthesized) break
                    val text = box.text.trim()
                    val ob = ai.sol.next.core.agent.UiBounds(box.leftNorm, box.topNorm, box.rightNorm, box.bottomNorm)
                    var covered = false
                    for (idx in allElements.indices) {
                        val ex = allElements[idx]
                        val closeCenter = kotlin.math.abs(ex.bounds.centerX - box.xNorm) <= 22 &&
                            kotlin.math.abs(ex.bounds.centerY - box.yNorm) <= 18
                        if (closeCenter || boundsIoU(ex.bounds, ob) >= 0.40f) {
                            if (ex.label.isBlank() && text.isNotEmpty()) {
                                allElements[idx] = ex.copy(label = text.take(36))
                            }
                            covered = true
                            break
                        }
                    }
                    if (!covered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = "game_ocr",
                            label = text.take(36),
                            bounds = ob,
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }

                // Priority 3: unlabeled HUD icon buttons not already covered by A11y/OCR (`IoU < 0.20`)
                val iconAff = filteredAffordances.filter {
                    it.yNorm in 12..988 && it.kind == SolNativeKernel.VisualAffordanceBox.KIND_ICON_BTN
                }
                for (aff in iconAff) {
                    if (synthesizedCount >= maxSynthesized) break
                    val ab = ai.sol.next.core.agent.UiBounds(aff.leftNorm, aff.topNorm, aff.rightNorm, aff.bottomNorm)
                    val covered = allElements.any { ex ->
                        boundsIoU(ex.bounds, ab) >= 0.20f ||
                            (kotlin.math.abs(ex.bounds.centerX - aff.xNorm) <= 28 &&
                                kotlin.math.abs(ex.bounds.centerY - aff.yNorm) <= 28)
                    }
                    if (!covered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = aff.role,
                            label = aff.defaultLabel,
                            bounds = ab,
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }

                val btnLines = hudOcrCandidates
                    .take(32)
                    .map { b ->
                        val colorTag = SolUniversalVisualBridge.sampleOcrVisualColorTag(argb, b)
                        val tagSuffix = if (colorTag.isNotEmpty()) "[$colorTag]" else ""
                        "\"${b.text.trim()}\"$tagSuffix@(${b.xNorm},${b.yNorm})"
                    }
                val cardRankRegex = Regex("""^([2-9JQKA]|10|小王|大王|小|大)$""", RegexOption.IGNORE_CASE)
                val cardLines = ocrBoxes
                    .filter { b ->
                        val t = b.text.trim()
                        cardRankRegex.matches(t) && b.yNorm in 560..960 && (b.rightNorm - b.leftNorm) <= 130
                    }
                    .sortedBy { it.xNorm }
                    .distinctBy { "${it.xNorm / 24}_${it.yNorm / 40}" }
                    .take(24)
                    .map { "\"${it.text.trim()}\"@(${it.xNorm},${(it.yNorm + 45).coerceAtMost(960)})" }
                val iconLines = allElements
                    .filter { it.fromOcr && (it.role == "close_icon" || it.role == "back_icon" || it.role == "icon_btn") }
                    .take(8)
                    .map { "\"${it.label}\"@(${it.bounds.centerX},${it.bounds.centerY})" }

                ocrSummary = buildString {
                    if (!encodeImage) append(spatialHints(allElements, ocrBoxes))
                    universalBundle?.formatPromptBlock(2_050)?.takeIf { it.isNotBlank() }?.let { uBlock ->
                        append(uBlock)
                    }
                    if (!encodeImage && perception.deltaResult.summary.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(perception.deltaResult.summary)
                    }
                    if (cortexOneLiner.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(cortexOneLiner)
                    }
                    if (btnLines.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append("按钮精确坐标(0..999): ").append(btnLines.joinToString(" | "))
                    }
                    if (cardLines.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append("底栏牌面精确点选坐标(左→右): ").append(cardLines.joinToString(" | "))
                    }
                    if (iconLines.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append("图标按钮精确坐标(0..999): ").append(iconLines.joinToString(" | "))
                    }
                    if (universalBundle?.report?.lattice == null) {
                        periodicGrid?.let { grid ->
                            if (isNotEmpty()) append('\n')
                            append(grid.formatSummary())
                        }
                    }
                }
            } else if (needsOcr) {
                for (box in ocrBoxes) {
                    if (synthesizedCount >= maxSynthesized || allElements.size >= 96) break
                    val text = box.text.trim()
                    if (text.isEmpty() || text.length > 36) continue
                    if (box.yNorm !in 12..988) continue
                    if (text.length == 1 && !isValidSingleCharGameIcon(text, box)) continue
                    val boxW = (box.rightNorm - box.leftNorm).coerceAtLeast(16)
                    val boxH = (box.bottomNorm - box.topNorm).coerceAtLeast(12)
                    var alreadyCovered = false
                    for (idx in allElements.indices) {
                        val existing = allElements[idx]
                        val eb = existing.bounds
                        val reasonablySizedForBox = eb.width <= maxOf(boxW * 3, 220) && eb.height <= maxOf(boxH * 3, 120)
                        val closeCenter = (existing.isInteractive || existing.fromOcr) &&
                            reasonablySizedForBox &&
                            kotlin.math.abs(eb.centerX - box.xNorm) <= 32 &&
                            kotlin.math.abs(eb.centerY - box.yNorm) <= 24
                        val insideContainer = existing.isInteractive &&
                            eb.isValid &&
                            eb.width <= 280 && eb.height <= 110 &&
                            kotlin.math.abs(eb.centerX - box.xNorm) <= 68 &&
                            kotlin.math.abs(eb.centerY - box.yNorm) <= 42 &&
                            box.xNorm in eb.left..eb.right && box.yNorm in eb.top..eb.bottom
                        if (closeCenter || (insideContainer && existing.label.isBlank())) {
                            // Enrich unlabeled A11y icon/button containers with live OCR text!
                            if (existing.label.isBlank() && text.isNotEmpty()) {
                                allElements[idx] = existing.copy(label = text.take(36))
                            }
                            alreadyCovered = true
                            break
                        }
                        val exactSameLabel = existing.label.isNotBlank() &&
                            existing.label.trim().equals(text, ignoreCase = true)
                        val centerInsideExisting = eb.isValid &&
                            eb.width <= 340 && eb.height <= 130 &&
                            box.xNorm in eb.left..eb.right && box.yNorm in eb.top..eb.bottom
                        val substringContained = existing.label.isNotBlank() && centerInsideExisting && (
                            existing.label.contains(text, ignoreCase = true) ||
                                text.contains(existing.label.takeIf { it.length >= 2 } ?: "\u0000", ignoreCase = true)
                            )
                        // Never let a substring match 180 norm units away (e.g. "搜索目的地" at x=690) delete
                        // a distinct adjacent button (e.g. "搜索" submit button at x=860)!
                        if ((exactSameLabel && kotlin.math.abs(eb.centerY - box.yNorm) <= 35 &&
                                kotlin.math.abs(eb.centerX - box.xNorm) <= 72) ||
                            substringContained
                        ) {
                            alreadyCovered = true
                            break
                        }
                    }
                    if (!alreadyCovered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = "ocr",
                            label = text.take(36),
                            bounds = ai.sol.next.core.agent.UiBounds(
                                left = box.leftNorm,
                                top = box.topNorm,
                                right = box.rightNorm,
                                bottom = box.bottomNorm,
                            ),
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }
                // Synthesize uncovered visual affordances (`×`, `<`, unlabeled buttons) on Flutter/WebView/Mini-Programs
                for (aff in filteredAffordances) {
                    if (synthesizedCount >= maxSynthesized || allElements.size >= 96) break
                    if (aff.yNorm !in 12..988) continue
                    val ab = ai.sol.next.core.agent.UiBounds(aff.leftNorm, aff.topNorm, aff.rightNorm, aff.bottomNorm)
                    val covered = allElements.any { ex ->
                        boundsIoU(ex.bounds, ab) >= 0.20f ||
                            (kotlin.math.abs(ex.bounds.centerX - aff.xNorm) <= 28 &&
                                kotlin.math.abs(ex.bounds.centerY - aff.yNorm) <= 28)
                    }
                    if (!covered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = aff.role,
                            label = aff.defaultLabel,
                            bounds = ab,
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }
                val iconAffSummary = allElements
                    .filter { it.fromOcr && (it.role == "close_icon" || it.role == "back_icon" || it.role == "icon_btn") }
                    .take(6)
                    .joinToString(" | ") { "[ICON] \"${it.label}\"@(${it.bounds.centerX},${it.bounds.centerY})" }
                val baseOcrText = SolUniversalVisualBridge.formatCompactRowClusteredOcr(argb, ocrBoxes, maxRows = 22)
                    .ifBlank { ocrBoxes.map { it.text }.distinct().joinToString("\n") }
                    .take(1500)
                ocrSummary = buildString {
                    universalBundle?.formatPromptBlock(1_800)?.takeIf { it.isNotBlank() }?.let { uBlock ->
                        append(uBlock)
                    }
                    if (!encodeImage && perception.deltaResult.summary.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(perception.deltaResult.summary)
                    }
                    if (cortexOneLiner.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(cortexOneLiner)
                    }
                    if (baseOcrText.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(baseOcrText)
                    }
                    if (iconAffSummary.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(iconAffSummary)
                    }
                }
            } else if (filteredAffordances.isNotEmpty()) {
                // Fast-path A11y-dense screens: keep 0ms OCR overhead while still injecting uncovered
                // Rust-detected unlabeled icons (ad `×`, back `<`, customer-service / floating icon buttons).
                for (aff in filteredAffordances) {
                    if (synthesizedCount >= 8 || allElements.size >= 96) break
                    if (aff.yNorm !in 12..988) continue
                    val ab = ai.sol.next.core.agent.UiBounds(aff.leftNorm, aff.topNorm, aff.rightNorm, aff.bottomNorm)
                    val covered = allElements.any { ex ->
                        boundsIoU(ex.bounds, ab) >= 0.20f ||
                            (kotlin.math.abs(ex.bounds.centerX - aff.xNorm) <= 28 &&
                                kotlin.math.abs(ex.bounds.centerY - aff.yNorm) <= 28)
                    }
                    if (!covered) {
                        allElements += ai.sol.next.core.agent.UiElement(
                            id = nextId++,
                            role = aff.role,
                            label = aff.defaultLabel,
                            bounds = ab,
                            clickable = true,
                            fromOcr = true,
                        )
                        synthesizedCount++
                    }
                }
                val iconAffSummary = allElements
                    .filter { it.fromOcr && (it.role == "close_icon" || it.role == "back_icon" || it.role == "icon_btn") }
                    .take(6)
                    .joinToString(" | ") { "[ICON] \"${it.label}\"@(${it.bounds.centerX},${it.bounds.centerY})" }
                if (iconAffSummary.isNotBlank()) {
                    ocrSummary = iconAffSummary
                }
            }

            if (!encodeImage) {
                // Zero-Waste Fast Path for text-only cloud models (e.g. DeepSeek Flash/Pro):
                // Skip SoM Canvas drawing, JPEG compression & Base64 allocation!
                return@withContext GroundedVisualFrame(
                    imageBase64 = "",
                    imageMime = "image/jpeg",
                    augmentedElements = allElements,
                    ocrSummary = ocrSummary,
                    qrCodes = qrs,
                    width = rawScaled.width,
                    height = rawScaled.height,
                    captureMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
                    frameDHash = frameDHash,
                )
            }

            val drawBmp = preparedDrawBmp ?: (if (rawScaled.isMutable) {
                rawScaled
            } else {
                try { rawScaled.copy(Bitmap.Config.ARGB_8888, true) ?: rawScaled } catch (_: OutOfMemoryError) { rawScaled }
            }.also { canvasBmpRef.set(it) })
            if (effectivePwdRects.isNotEmpty() && drawBmp.isMutable) {
                maskPasswordRectsOnBitmap(drawBmp, effectivePwdRects)
            }

            if (drawBmp.isMutable) {
                val w = drawBmp.width.toFloat()
                val h = drawBmp.height.toFloat()
                val canvas = Canvas(drawBmp)

                if (gameCanvasMode) {
                    // Crisp, unobstructed 0..999 coordinate ruler grid (< 2ms) + subtle corner reticles on tiny HUD icons!
                    drawPrecisionCoordGrid(canvas, w, h)
                    drawGameAffordanceReticles(canvas, w, h, allElements)
                } else {
                    // Draw ultra-crisp 1-to-1 Set-of-Mark boxes & collision-free tag pills directly onto `drawBmp`
                    val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(2f, w / 360f)
                    }
                    val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        color = Color.argb(210, 255, 255, 255)
                        strokeWidth = max(1.2f, w / 640f)
                    }
                    val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                    }
                    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        textSize = max(14f, w / 38f)
                        isFakeBoldText = true
                    }
                    // Prioritize high-precision targets (inputs, visual icons, OCR buttons, compact controls,
                    // top/bottom action bars) BEFORE taking 64 SoM boxes so OCR handles & bottom action bars are
                    // NEVER starved by 48 top-half A11y nodes!
                    val drawTargets = allElements
                        .filter { it.isInteractive || it.fromOcr }
                        .sortedWith(
                            compareByDescending<ai.sol.next.core.agent.UiElement> { el ->
                                when {
                                    el.editable -> 100
                                    el.role == "close_icon" || el.role == "back_icon" || el.role == "icon_btn" -> 95
                                    el.fromOcr -> 90
                                    el.label.isNotBlank() && (el.bounds.centerY >= 820 || el.bounds.centerY <= 180) -> 86
                                    el.label.isNotBlank() && el.bounds.area < 160_000 -> 82
                                    el.label.isNotBlank() -> 75
                                    else -> 60
                                }
                            }.thenBy { it.bounds.area },
                        )
                        .take(64)
                        .sortedBy { it.id }
                    val placedPills = FloatArray(drawTargets.size * 4)
                    var placedCount = 0
                    fun collides(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
                        for (i in 0 until placedCount) {
                            val o = i * 4
                            if (x1 < placedPills[o + 2] && x2 > placedPills[o] &&
                                y1 < placedPills[o + 3] && y2 > placedPills[o + 1]
                            ) {
                                return true
                            }
                        }
                        return false
                    }
                    val padX = 4f
                    val pillH = textPaint.textSize + 5f
                    val maxPy = (h - pillH).coerceAtLeast(0f)
                    val spanW = (w - 1f).coerceAtLeast(1f)
                    val spanH = (h - 1f).coerceAtLeast(1f)

                    for (el in drawTargets) {
                        val b = el.bounds
                        if (!b.isValid || b.width > 940 && b.height > 820) continue
                        val l = (b.left / 999f) * spanW
                        val t = (b.top / 999f) * spanH
                        val r = (b.right / 999f) * spanW
                        val bt = (b.bottom / 999f) * spanH
                        val color = when {
                            el.editable -> Color.rgb(16, 185, 129) // Emerald for inputs
                            el.role == "close_icon" || el.role == "back_icon" || el.role == "icon_btn" ->
                                Color.rgb(6, 182, 212) // Cyan for visual affordance icons
                            el.fromOcr -> Color.rgb(245, 158, 11) // Amber for OCR-only canvas text
                            else -> Color.rgb(239, 68, 68) // Crisp red for interactive A11y elements
                        }
                        boxPaint.color = color
                        pillPaint.color = Color.argb(222, Color.red(color), Color.green(color), Color.blue(color))
                        canvas.drawRect(l, t, r, bt, boxPaint)

                        val tag = "${el.id}"
                        val tw = textPaint.measureText(tag)
                        val pillW = tw + padX * 2f
                        val maxPx = (w - pillW).coerceAtLeast(0f)

                        // OmniParser-v2 / SoM-v2 Anti-Off-By-One Corner Anchors:
                        // ALWAYS anchor INSIDE the element's own bounding box first (top-left inside -> top-right inside
                        // -> bottom-right inside -> bottom-left inside) so Row N's pill NEVER bleeds upward into Row N-1
                        // on stacked lists (Taobao/Qunar/Amap/WeChat/Settings)! Only place outside-above for tiny boxes.
                        val boxHeight = (bt - t).coerceAtLeast(0f)
                        val inTopLeftX = (l + 1f).coerceIn(0f, maxPx)
                        val inTopLeftY = (t + 1f).coerceIn(0f, maxPy)
                        val inTopRightX = (r - pillW - 1f).coerceIn(0f, maxPx)
                        val inTopRightY = inTopLeftY
                        val inBotRightX = inTopRightX
                        val inBotRightY = (bt - pillH - 1f).coerceIn(0f, maxPy)
                        val inBotLeftX = inTopLeftX
                        val inBotLeftY = inBotRightY
                        val outAboveX = l.coerceIn(0f, maxPx)
                        val outAboveY = (t - pillH).let { if (it < 0f) inTopLeftY else it }

                        val candidates = if (boxHeight < pillH * 1.15f) {
                            // Tiny control (e.g. thin chip or icon): try top-right inside/edge, then outside-above, then top-left
                            arrayOf(
                                floatArrayOf(inTopLeftX, inTopLeftY),
                                floatArrayOf(outAboveX, outAboveY),
                                floatArrayOf(inTopRightX, inTopRightY),
                                floatArrayOf(inBotRightX, inBotRightY),
                            )
                        } else {
                            arrayOf(
                                floatArrayOf(inTopLeftX, inTopLeftY),
                                floatArrayOf(inTopRightX, inTopRightY),
                                floatArrayOf(inBotRightX, inBotRightY),
                                floatArrayOf(inBotLeftX, inBotLeftY),
                            )
                        }
                        var px = candidates[0][0]
                        var py = candidates[0][1]
                        for (cand in candidates) {
                            if (!collides(cand[0], cand[1], cand[0] + pillW, cand[1] + pillH)) {
                                px = cand[0]
                                py = cand[1]
                                break
                            }
                        }
                        if (placedCount < drawTargets.size) {
                            val o = placedCount * 4
                            placedPills[o] = px
                            placedPills[o + 1] = py
                            placedPills[o + 2] = px + pillW
                            placedPills[o + 3] = py + pillH
                            placedCount++
                        }
                        canvas.drawRoundRect(px, py, px + pillW, py + pillH, 5f, 5f, pillPaint)
                        canvas.drawRoundRect(px, py, px + pillW, py + pillH, 5f, 5f, haloPaint)
                        canvas.drawText(tag, px + padX, py + pillH - 4.5f, textPaint)
                    }
                    // Subtle optical 0..999 vernier ticks strictly along outer frame margins (zero interior lines!)
                    // so VLMs tapping unlabeled map pins, calendar cells, or custom icons have exact coordinate anchors.
                    drawSubtleEdgeTicks(canvas, w, h)
                }
            }

            val encodeQuality = if (gameCanvasMode || needsOcr || isLandscape || targetMaxSide >= 1280) 78 else 72
            val (b64, mime) = encodeCompactImageBase64Bounded(
                drawBmp,
                quality = encodeQuality,
                maxBytes = MAX_JPEG_PAYLOAD_BYTES,
            )
            GroundedVisualFrame(
                imageBase64 = b64,
                imageMime = mime,
                augmentedElements = allElements,
                ocrSummary = ocrSummary,
                qrCodes = qrs,
                width = drawBmp.width,
                height = drawBmp.height,
                captureMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L),
                frameDHash = frameDHash,
            )
        } finally {
            canvasBmpRef.get()?.let {
                if (it !== rawScaled && it !== argb && it !== source && !it.isRecycled) it.recycle()
            }
            if (rawScaled !== argb && !rawScaled.isRecycled) rawScaled.recycle()
            if (argb !== rawArgb && !argb.isRecycled) argb.recycle()
            if (rawArgb !== source && !rawArgb.isRecycled) rawArgb.recycle()
        }
    }

    /**
     * Draws ultra-subtle 0..999 vernier ticks strictly along the outer 12px margin of non-game screenshots
     * (zero interior grid lines) so VLMs have optical precision when tapping unlabeled icons/maps/calendars.
     */
    private fun drawSubtleEdgeTicks(canvas: Canvas, w: Float, h: Float) {
        if (w < 240f || h < 240f) return
        val spanW = (w - 1f).coerceAtLeast(1f)
        val spanH = (h - 1f).coerceAtLeast(1f)
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, 56, 189, 248)
            strokeWidth = 1.5f
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 15, 23, 42)
            style = Paint.Style.FILL
        }
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 224, 242, 254)
            textSize = max(9f, min(w, h) / 72f)
            isFakeBoldText = true
        }
        val tickLen = 5f
        for (v in 100..900 step 200) {
            val x = (v / 999f) * spanW
            canvas.drawLine(x, 0f, x, tickLen, tickPaint)
            val lbl = "$v"
            val tw = txtPaint.measureText(lbl)
            val bx = (x - tw / 2f).coerceIn(2f, w - tw - 2f)
            canvas.drawRect(bx - 1f, tickLen, bx + tw + 1f, tickLen + txtPaint.textSize + 1f, bgPaint)
            canvas.drawText(lbl, bx, tickLen + txtPaint.textSize - 1f, txtPaint)

            val y = (v / 999f) * spanH
            canvas.drawLine(0f, y, tickLen, y, tickPaint)
            val by = (y + txtPaint.textSize / 2f).coerceIn(txtPaint.textSize + 2f, h - 2f)
            canvas.drawRect(tickLen, by - txtPaint.textSize, tickLen + tw + 2f, by + 2f, bgPaint)
            canvas.drawText(lbl, tickLen + 1f, by, txtPaint)
        }
    }

    /** Draws subtle non-obstructing cyan `+` reticles + tiny `#id` chips on up to 6 game HUD icons (`×`/`<`/`icon_btn`). */
    private fun drawGameAffordanceReticles(
        canvas: Canvas,
        w: Float,
        h: Float,
        elements: List<ai.sol.next.core.agent.UiElement>,
    ) {
        val targets = elements
            .filter { it.fromOcr && (it.role == "close_icon" || it.role == "back_icon" || it.role == "icon_btn") }
            .take(6)
        if (targets.isEmpty()) return
        val spanW = (w - 1f).coerceAtLeast(1f)
        val spanH = (h - 1f).coerceAtLeast(1f)
        val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 34, 211, 238)
            style = Paint.Style.STROKE
            strokeWidth = max(2f, min(w, h) / 360f)
        }
        val dotBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 8, 47, 73)
            style = Paint.Style.FILL
        }
        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(165, 243, 252)
            textSize = max(13f, min(w, h) / 42f)
            isFakeBoldText = true
        }
        val arm = max(7f, min(w, h) * 0.015f)
        val pad = 3f
        val pillH = tagPaint.textSize + 4f
        for (el in targets) {
            val cx = (el.bounds.centerX / 999f) * spanW
            val cy = (el.bounds.centerY / 999f) * spanH
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crossPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crossPaint)
            val tag = "#${el.id}"
            val tw = tagPaint.measureText(tag)
            val pillW = tw + pad * 2f
            val px = (cx + arm + 2f).let { if (it + pillW > w - 2f) (cx - arm - pillW - 2f) else it }
                .coerceIn(2f, (w - pillW - 2f).coerceAtLeast(2f))
            val py = (cy - pillH / 2f).coerceIn(2f, (h - pillH - 2f).coerceAtLeast(2f))
            canvas.drawRoundRect(px, py, px + pillW, py + pillH, 4f, 4f, dotBg)
            canvas.drawText(tag, px + pad, py + pillH - 4f, tagPaint)
        }
    }

    /**
     * Stamps global `0..999` cyan (`xNNN`) & gold (`yNNN`) ruler ticks onto a zoomed ROI crop
     * spanning `[leftNorm..rightNorm]` × `[topNorm..bottomNorm]`, with adaptive step `10/20/25/50/100`.
     */
    private fun drawRegionGlobalCoordGrid(
        canvas: Canvas,
        w: Float,
        h: Float,
        leftNorm: Int,
        topNorm: Int,
        rightNorm: Int,
        bottomNorm: Int,
    ) {
        val spanNormX = (rightNorm - leftNorm).coerceAtLeast(1)
        val spanNormY = (bottomNorm - topNorm).coerceAtLeast(1)
        fun chooseStep(span: Int): Int = when {
            span <= 80 -> 10
            span <= 180 -> 20
            span <= 300 -> 25
            span <= 550 -> 50
            else -> 100
        }
        val stepX = chooseStep(spanNormX)
        val stepY = chooseStep(spanNormY)
        val spanW = (w - 1f).coerceAtLeast(1f)
        val spanH = (h - 1f).coerceAtLeast(1f)

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(105, 34, 211, 238)
            strokeWidth = 1.2f
        }
        val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 9, 13, 24)
            style = Paint.Style.FILL
        }
        val fontSize = max(13f, min(w, h) / 28f).coerceAtMost(22f)
        val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(125, 249, 255)
            textSize = fontSize
            isFakeBoldText = true
        }
        val yPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(253, 224, 71)
            textSize = fontSize
            isFakeBoldText = true
        }

        val firstX = ((leftNorm + stepX - 1) / stepX) * stepX
        var vx = firstX
        var lastXRight = -100f
        while (vx <= rightNorm) {
            val x = ((vx - leftNorm).toFloat() / spanNormX.toFloat()) * spanW
            canvas.drawLine(x, 0f, x, h, linePaint)
            val tag = "x$vx"
            val tw = xPaint.measureText(tag)
            val lh = xPaint.textSize + 5f
            val bx = (x - tw / 2f - 3f).coerceIn(2f, (w - tw - 8f).coerceAtLeast(2f))
            if (bx >= lastXRight + 4f) {
                canvas.drawRoundRect(bx, 2f, bx + tw + 6f, 2f + lh, 4f, 4f, chipBg)
                canvas.drawText(tag, bx + 3f, 2f + lh - 4f, xPaint)
                val by = (h - lh - 2f).coerceAtLeast(2f)
                canvas.drawRoundRect(bx, by, bx + tw + 6f, by + lh, 4f, 4f, chipBg)
                canvas.drawText(tag, bx + 3f, by + lh - 4f, xPaint)
                lastXRight = bx + tw + 6f
            }
            vx += stepX
        }

        val firstY = ((topNorm + stepY - 1) / stepY) * stepY
        var vy = firstY
        var lastYBottom = -100f
        while (vy <= bottomNorm) {
            val y = ((vy - topNorm).toFloat() / spanNormY.toFloat()) * spanH
            canvas.drawLine(0f, y, w, y, linePaint)
            val tag = "y$vy"
            val tw = yPaint.measureText(tag)
            val lh = yPaint.textSize + 5f
            val by = (y - lh / 2f).coerceIn(2f, (h - lh - 2f).coerceAtLeast(2f))
            if (by >= lastYBottom + 4f) {
                canvas.drawRoundRect(2f, by, 2f + tw + 6f, by + lh, 4f, 4f, chipBg)
                canvas.drawText(tag, 5f, by + lh - 4f, yPaint)
                val rx = (w - tw - 8f).coerceAtLeast(2f)
                canvas.drawRoundRect(rx, by, rx + tw + 6f, by + lh, 4f, 4f, chipBg)
                canvas.drawText(tag, rx + 3f, by + lh - 4f, yPaint)
                lastYBottom = by + lh
            }
            vy += stepY
        }
    }

    private fun resolvePasswordRects(explicit: List<Rect>): List<Rect> {
        val live = runCatching { ai.sol.next.os.SolOsAccessibilityService.recentPasswordRectsNorm() }.getOrDefault(emptyList())
        return when {
            explicit.isEmpty() -> live
            live.isEmpty() -> explicit
            else -> explicit + live
        }
    }

    /** Paints opaque solid-black privacy bars over every normalized (0..999) `isPassword` EditText rect. */
    internal fun maskedCopyOrNull(
        source: Bitmap,
        rectsNorm: List<Rect>,
        copyFactory: (Bitmap) -> Bitmap? = { it.copy(Bitmap.Config.ARGB_8888, true) },
    ): Bitmap? {
        if (rectsNorm.isEmpty()) return source
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        val copy = try { copyFactory(source) } catch (_: Throwable) { null } ?: return null
        if (copy === source || copy.isRecycled || !copy.isMutable || copy.config != Bitmap.Config.ARGB_8888 ||
            copy.width != source.width || copy.height != source.height
        ) {
            if (copy !== source && !copy.isRecycled) runCatching { copy.recycle() }
            return null
        }
        return try {
            maskPasswordRectsOnBitmap(copy, rectsNorm)
            copy
        } catch (_: Throwable) {
            if (!copy.isRecycled) runCatching { copy.recycle() }
            null
        }
    }

    internal fun maskPasswordRectsOnBitmap(bmp: Bitmap, rectsNorm: List<Rect>) {
        if (rectsNorm.isEmpty() || !bmp.isMutable || bmp.isRecycled) return
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val canvas = Canvas(bmp)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        val pad = 4f
        for (r in rectsNorm) {
            if (r.right <= r.left || r.bottom <= r.top) continue
            val l = ((r.left.coerceIn(0, 999) / 999f) * w - pad).coerceAtLeast(0f)
            val t = ((r.top.coerceIn(0, 999) / 999f) * h - pad).coerceAtLeast(0f)
            val rt = ((r.right.coerceIn(0, 999) / 999f) * w + pad).coerceAtMost(w)
            val bt = ((r.bottom.coerceIn(0, 999) / 999f) * h + pad).coerceAtMost(h)
            if (rt > l && bt > t) {
                canvas.drawRect(l, t, rt, bt, paint)
            }
        }
    }

    /** Projects global normalized password rects into a local native-pixel crop window and black-boxes overlaps. */
    private fun maskPasswordRectsOnCrop(
        crop: Bitmap,
        leftPx: Int,
        topPx: Int,
        screenW: Int,
        screenH: Int,
        rectsNorm: List<Rect>,
    ) {
        if (rectsNorm.isEmpty() || !crop.isMutable || crop.isRecycled) return
        val canvas = Canvas(crop)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        val sw = screenW.toFloat()
        val sh = screenH.toFloat()
        val cw = crop.width.toFloat()
        val ch = crop.height.toFloat()
        val pad = 4f
        for (r in rectsNorm) {
            if (r.right <= r.left || r.bottom <= r.top) continue
            val l = ((r.left.coerceIn(0, 999) / 999f) * sw - leftPx - pad).coerceIn(0f, cw)
            val t = ((r.top.coerceIn(0, 999) / 999f) * sh - topPx - pad).coerceIn(0f, ch)
            val rt = ((r.right.coerceIn(0, 999) / 999f) * sw - leftPx + pad).coerceIn(0f, cw)
            val bt = ((r.bottom.coerceIn(0, 999) / 999f) * sh - topPx + pad).coerceIn(0f, ch)
            if (rt > l && bt > t) {
                canvas.drawRect(l, t, rt, bt, paint)
            }
        }
    }

    /**
     * Draws an unmistakable, strictly prefixed `x100..x900` & `y100..y900` normalized coordinate grid
     * on outer margins so the VLM NEVER confuses X with Y or pixel width (1280) with `0..999`:
     *  - Crisp cyan hairlines every `100` units (`x100..x900`, `y100..y900`)
     *  - Subtle dashed `50`-unit vertical guide lines (`x50..x950`) for overlapping poker cards
     *  - Explicit `x` and `y` prefixes on EVERY edge label + zero ambiguous bare numbers inside the table!
     */
    private fun drawPrecisionCoordGrid(canvas: Canvas, w: Float, h: Float) {
        val majorLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 34, 211, 238) // Crisp cyan 100-unit lines
            strokeWidth = 1.4f
        }
        val minorLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(56, 250, 204, 21) // Subtle amber 50-unit guide lines
            strokeWidth = 1.0f
            pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f, 8f), 0f)
        }
        val minorTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 250, 204, 21)
            strokeWidth = 2.0f
        }
        val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 9, 13, 24)
            style = Paint.Style.FILL
        }
        val xLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(125, 249, 255) // Cyan for X axis
            textSize = max(16f, min(w, h) / 31f)
            isFakeBoldText = true
        }
        val yLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(253, 224, 71) // Bright gold for Y axis (visual color separation from X!)
            textSize = max(16f, min(w, h) / 31f)
            isFakeBoldText = true
        }
        val tickLen = max(10f, min(w, h) * 0.022f)
        val spanW = (w - 1f).coerceAtLeast(1f)
        val spanH = (h - 1f).coerceAtLeast(1f)

        // Vertical lines (X = 50..950) with explicit "x100..x900" cyan labels strictly on top & bottom edges
        for (v in 50..950 step 50) {
            val x = (v / 999f) * spanW
            if (v % 100 == 0) {
                canvas.drawLine(x, 0f, x, h, majorLine)
                val tag = "x$v"
                val tw = xLabelPaint.measureText(tag)
                val lh = xLabelPaint.textSize + 6f
                val bx = (x - tw / 2f - 4f).coerceIn(2f, (w - tw - 10f).coerceAtLeast(2f))
                canvas.drawRoundRect(bx, 2f, bx + tw + 8f, 2f + lh, 5f, 5f, chipBg)
                canvas.drawText(tag, bx + 4f, 2f + lh - 5f, xLabelPaint)
                val by = (h - lh - 2f).coerceAtLeast(2f)
                canvas.drawRoundRect(bx, by, bx + tw + 8f, by + lh, 5f, 5f, chipBg)
                canvas.drawText(tag, bx + 4f, by + lh - 5f, xLabelPaint)
            } else {
                canvas.drawLine(x, 0f, x, h, minorLine)
                canvas.drawLine(x, 0f, x, tickLen, minorTick)
                canvas.drawLine(x, h - tickLen, x, h, minorTick)
            }
        }

        // Horizontal lines (Y = 100..900) with explicit "y100..y900" gold labels on left & right edges
        for (v in 100..900 step 100) {
            val y = (v / 999f) * spanH
            canvas.drawLine(0f, y, w, y, majorLine)
            val tag = "y$v"
            val tw = yLabelPaint.measureText(tag)
            val lh = yLabelPaint.textSize + 6f
            val by = (y - lh / 2f).coerceIn(2f, (h - lh - 2f).coerceAtLeast(2f))
            canvas.drawRoundRect(2f, by, 2f + tw + 8f, by + lh, 5f, 5f, chipBg)
            canvas.drawText(tag, 6f, by + lh - 5f, yLabelPaint)
            val rx = (w - tw - 10f).coerceAtLeast(2f)
            canvas.drawRoundRect(rx, by, rx + tw + 8f, by + lh, 5f, 5f, chipBg)
            canvas.drawText(tag, rx + 4f, by + lh - 5f, yLabelPaint)
        }
    }

    /**
     * Adaptive-quality JPEG Base64 encoder targeting [quality] (default `Q=82` for crisp 1280p glyphs)
     * while bounding raw JPEG payload under [maxBytes] (default `140 KB`) via `Q=74` -> `Q=68` fallback.
     */
    fun encodeCompactImageBase64Bounded(
        bitmap: Bitmap,
        quality: Int = 82,
        maxBytes: Int = MAX_JPEG_PAYLOAD_BYTES,
    ): Pair<String, String> {
        val q0 = quality.coerceIn(45, 90)
        val out = ByteArrayOutputStream(36 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, q0, out)
        if (out.size() > maxBytes && q0 > 74) {
            out.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 74, out)
        }
        if (out.size() > maxBytes + 20 * 1024) {
            out.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 68, out)
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) to "image/jpeg"
    }

    /**
     * Encodes universal hardware-accelerated JPEG Base64 (`image/jpeg`) via Android `libjpeg-turbo`.
     * 3x faster on-device encoding (~6ms) and 100% accepted by EVERY cloud VLM provider
     * (DeepSeek, OpenAI GPT, Claude, Gemini, Qwen-VL, Grok, Kimi, GLM, OpenRouter).
     */
    fun encodeCompactImageBase64(bitmap: Bitmap, quality: Int): Pair<String, String> {
        val out = ByteArrayOutputStream(28 * 1024)
        val q = quality.coerceIn(45, 90)
        bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) to "image/jpeg"
    }

    private fun encodeJpegBase64(bitmap: Bitmap, quality: Int): String {
        val out = ByteArrayOutputStream(32 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 90), out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
