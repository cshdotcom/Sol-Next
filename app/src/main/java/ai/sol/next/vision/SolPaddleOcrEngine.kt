/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device PaddleOCR via ONNX Runtime. Supports bundled PP-OCRv6 tiny and installed
 * mobile models in `filesDir/models/ppocr/`. Snapdragon devices request XNNPACK when
 * supported by their profile and use the default CPU provider otherwise. Runs:
 *  1. DBNet text detection (multiple-of-32 resize + ImageNet normalization + connected-component
 *     bounding-box extraction with adaptive unclip padding),
 *  2. Aspect-preserving 48px-height CRNN CTC greedy decoding over the Chinese/English dictionary.
 *
 * Seamlessly fuses with [SolVisionEngine]'s multi-pass ML Kit Chinese + Latin + Game-Stroke OCR
 * when installed, and degrades cleanly with zero overhead when not downloaded.
 */
object SolPaddleOcrEngine {

    private const val MODEL_DIR_NAME = "ppocr"
    private const val DET_FILE = "det.onnx"
    private const val REC_FILE = "rec.onnx"
    private const val DICT_FILE = "ppocr_keys_v1.txt"

    private const val DET_MAX_SIDE_TINY = 960
    private const val DET_MAX_SIDE_SMALL = 960
    private const val DET_PROB_THRESHOLD = 0.20f
    private const val DET_BOX_SCORE_MIN = 0.40f
    private const val REC_HEIGHT = 48
    private const val REC_MAX_WIDTH = 640
    private const val MAX_DET_BOXES = 48
    private const val IDLE_RELEASE_MS = 30_000L

    internal val inferenceLock = ReentrantLock()
    private val idleScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastUsedAtMs: Long = 0L
    @Volatile private var idleReaper: kotlinx.coroutines.Job? = null
    @Volatile private var initializedDir: String? = null
    @Volatile private var detSession: OrtSession? = null
    @Volatile private var recSession: OrtSession? = null
    @Volatile private var dictionary: List<String> = emptyList()
    @Volatile private var recInputShape: LongArray = longArrayOf(1L, 3L, REC_HEIGHT.toLong(), -1L)
    @Volatile private var lastModelDiagnostic: String = ""
    @Volatile private var appContextRef: Context? = null

    /** Buffers are only touched while [inferenceLock] is held. */
    private class ReusableBuffers {
        var pixels = IntArray(0)
        var floats = FloatArray(0)
        var visited = BooleanArray(0)
        var queue = IntArray(0)
        var recognitionFloats = FloatArray(0)

        fun ints(size: Int): IntArray {
            if (pixels.size < size) pixels = IntArray(size)
            return pixels
        }

        fun floats(size: Int): FloatArray {
            if (floats.size < size) floats = FloatArray(size)
            return floats
        }

        fun recognition(size: Int): FloatArray {
            if (recognitionFloats.size < size) recognitionFloats = FloatArray(size)
            return recognitionFloats
        }

        fun graph(size: Int) {
            if (visited.size < size) visited = BooleanArray(size)
            if (queue.size < size) queue = IntArray(size)
        }

        fun clearGraph(size: Int) {
            java.util.Arrays.fill(visited, 0, size, false)
        }
    }

    private val buffers = ReusableBuffers()

    /** Exposed for diagnostics and JVM contract tests. */
    internal fun modelDiagnostic(): String = lastModelDiagnostic

    fun attachContext(context: Context) {
        appContextRef = context.applicationContext
    }

    fun modelDir(context: Context): File = File(File(context.applicationContext.filesDir, "models"), MODEL_DIR_NAME)

    private fun smallModelDir(context: Context): File =
        File(File(context.applicationContext.filesDir, "models"), "ppocr-small")

    private fun hasModelPair(dir: File): Boolean =
        File(dir, DET_FILE).let { it.isFile && it.length() > 64_000L } &&
            File(dir, REC_FILE).let { it.isFile && it.length() > 64_000L }

    fun isReady(context: Context? = appContextRef): Boolean {
        val ctx = context ?: return false
        if (ai.sol.next.BuildConfig.SOL_TINY_OCR) return true
        val dir = modelDir(ctx)
        return hasModelPair(dir) && (File(dir, DICT_FILE).isFile || runCatching { context.assets.list("ppocr6")?.contains(DICT_FILE) == true }.getOrDefault(false))
    }

    fun isSmallReady(context: Context? = appContextRef): Boolean =
        context?.let {
            val dir = smallModelDir(it)
            hasModelPair(dir) && File(dir, DICT_FILE).isFile
        } == true

    private fun ensureSessionsLoaded(context: Context, smallModel: Boolean = false): Boolean {
        val tiny = !smallModel && ai.sol.next.BuildConfig.SOL_TINY_OCR
        val dir = if (smallModel) smallModelDir(context) else modelDir(context)
        if (if (smallModel) !isSmallReady(context) else !isReady(context)) return false
        val key = if (tiny) "ppocr6-tiny" else dir.absolutePath + ":" +
            File(dir, DICT_FILE).lastModified() + ":" + File(dir, DET_FILE).lastModified() + ":" + File(dir, REC_FILE).lastModified()
        if (initializedDir == key && detSession != null && recSession != null && dictionary.isNotEmpty()) {
            return true
        }
        return inferenceLock.withLock {
            if (initializedDir == key && detSession != null && recSession != null && dictionary.isNotEmpty()) {
                return@withLock true
            }
            runCatching {
                val env = OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }
                val budget=ai.sol.next.os.DeviceBudget.current()
                val severeThermal = ai.sol.next.os.SolAdpfEngine.thermalTier.value ==
                    ai.sol.next.os.SolAdpfEngine.ThermalTier.SEVERE_THROTTLED
                val threads = (if (severeThermal) minOf(2, budget.ocrThreads) else budget.ocrThreads).coerceAtLeast(1)
                fun sessions(accelerate:Boolean):Pair<OrtSession,OrtSession> =
                    OrtSession.SessionOptions().use { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        opts.setInterOpNumThreads(1)
                        opts.setIntraOpNumThreads(if(accelerate)1 else threads)
                        opts.addConfigEntry("session.intra_op.allow_spinning","0")
                        if(accelerate) opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                        fun load(name:String)=if(tiny) context.assets.open("ppocr6/$name").use {
                            env.createSession(it.readBytes(),opts)
                        } else env.createSession(File(dir,name).absolutePath,opts)
                        val detector=load(DET_FILE)
                        try { detector to load(REC_FILE) } catch(t:Throwable) { detector.close(); throw t }
                    }
                val (det,rec)=if(budget.preferXnnpack) {
                    try { sessions(true) } catch(_:Exception) { sessions(false) }
                } else sessions(false)
                val sidecar = if (tiny) {
                    runCatching {
                        context.assets.open("ppocr6/$DICT_FILE").use { it.readBytes().toString(Charsets.UTF_8) }
                    }.getOrNull()
                } else {
                    File(dir, DICT_FILE).takeIf { it.isFile }?.readText(Charsets.UTF_8)
                }
                val fullDict = PaddleOcrModelSupport.dictionary(rec.metadata.customMetadata, sidecar)
                if (fullDict == null) {
                    lastModelDiagnostic = "dictionary-missing"
                    det.close()
                    rec.close()
                    return@withLock false
                }
                val outputShape = rec.outputInfo.values.firstOrNull()?.info as? TensorInfo
                val outputVocabulary = outputShape?.shape?.lastOrNull()?.takeIf { it > 1L }?.toInt()
                if (outputVocabulary != null &&
                    !PaddleOcrModelSupport.dictionaryMatchesVocabulary(fullDict, outputVocabulary)
                ) {
                    lastModelDiagnostic = "dictionary-vocabulary-mismatch:" +
                        fullDict.size + ":" + outputVocabulary
                    det.close()
                    rec.close()
                    return@withLock false
                }
                val inputShape = (rec.inputInfo.values.firstOrNull()?.info as? TensorInfo)?.shape
                    ?.copyOf()
                    ?.takeIf { it.size >= 4 }
                    ?: longArrayOf(1L, 3L, REC_HEIGHT.toLong(), -1L)
                detSession?.close()
                recSession?.close()
                detSession = det
                recSession = rec
                dictionary = fullDict
                recInputShape = inputShape
                initializedDir = key
                lastModelDiagnostic = "ready:vocab=" + fullDict.size +
                    ":input=" + inputShape.joinToString(",")
                true
            }.getOrDefault(false)
        }
    }

    private fun scheduleIdleRelease() {
        lastUsedAtMs = android.os.SystemClock.elapsedRealtime()
        idleReaper?.cancel()
        idleReaper = idleScope.launch {
            delay(IDLE_RELEASE_MS)
            val elapsed = android.os.SystemClock.elapsedRealtime() - lastUsedAtMs
            if (elapsed >= IDLE_RELEASE_MS && inferenceLock.tryLock()) {
                try {
                    if (android.os.SystemClock.elapsedRealtime() - lastUsedAtMs >= IDLE_RELEASE_MS) {
                        runCatching { detSession?.close() }
                        runCatching { recSession?.close() }
                        detSession = null
                        recSession = null
                        initializedDir = null
                    }
                } finally {
                    inferenceLock.unlock()
                }
            }
        }
    }

    /** Waiting for another native inference does not pin a worker or survive cancellation. */
    private suspend fun <T> withInferencePermit(block:()->T):T {
        while(!inferenceLock.tryLock()) {coroutineContext.ensureActive();delay(8L)}
        try {
            coroutineContext.ensureActive()
            return block()
        } finally {
            val loaded = detSession != null || recSession != null
            inferenceLock.unlock()
            if (loaded) scheduleIdleRelease()
        }
    }

    suspend fun recognizeIfReady(
        source: Bitmap,
        context: Context? = appContextRef,
        smallModel: Boolean = false,
    ): List<OcrBox> = withContext(Dispatchers.Default) {
        val ctx = context ?: return@withContext emptyList()
        if (source.isRecycled || source.width < 16 || source.height < 16) return@withContext emptyList()
        val task=coroutineContext
        task.ensureActive()
        withInferencePermit {
            task.ensureActive()
            if (source.isRecycled || source.width < 16 || source.height < 16) return@withInferencePermit emptyList()
            val loaded = ensureSessionsLoaded(ctx, smallModel = smallModel) ||
                (smallModel && ensureSessionsLoaded(ctx, smallModel = false))
            if (!loaded) return@withInferencePermit emptyList()
            val det = detSession ?: return@withInferencePermit emptyList()
            val rec = recSession ?: return@withInferencePermit emptyList()
            val dict = dictionary
            if (dict.size < 4) return@withInferencePermit emptyList()

            try {
                val env = OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }
                val detMaxSide = if (initializedDir == "ppocr6-tiny") DET_MAX_SIDE_TINY else DET_MAX_SIDE_SMALL
                val boxesPx = detectTextRects(env, det, source, detMaxSide)
                if (boxesPx.isEmpty()) return@withInferencePermit emptyList()
                val out = ArrayList<OcrBox>(boxesPx.size)
                val crops = ArrayList<Pair<Rect, Bitmap>>(boxesPx.size)
                try {
                    for (rect in boxesPx.take(MAX_DET_BOXES)) {
                        task.ensureActive()
                        if (source.isRecycled) break
                        val cropW = (rect.right - rect.left).coerceAtLeast(1)
                        val cropH = (rect.bottom - rect.top).coerceAtLeast(1)
                        if (cropW < 6 || cropH < 6) continue
                        val crop = try {
                            Bitmap.createBitmap(source, rect.left, rect.top, cropW, cropH)
                        } catch (_: OutOfMemoryError) {
                            break
                        } catch (_: Throwable) {
                            continue
                        }
                        crops += rect to crop
                    }
                    val widths = crops.map { (_, crop) -> recognitionWidth(crop.width, crop.height) }
                    val batches = PaddleOcrModelSupport.batchPlan(widths, recInputShape)
                    val decoded = arrayOfNulls<String>(crops.size)
                    for (batch in batches) {
                        task.ensureActive()
                        if (source.isRecycled) break
                        decodeRecognitionBatch(env, rec, dict, crops, batch, decoded)
                    }
                    crops.forEachIndexed { index, (rect, crop) ->
                        val text = decoded[index].orEmpty()
                        if (text.isNotBlank()) {
                            SolVisionEngine.normalizeBoundsToOcrBox(
                                text = text,
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                                imageWidth = source.width,
                                imageHeight = source.height,
                            )?.let { out += it }
                        }
                    }
                } finally {
                    crops.forEach { (_, crop) -> if (!crop.isRecycled) crop.recycle() }
                }
                out
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: OutOfMemoryError) {
                emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }

    private fun detectTextRects(env: OrtEnvironment, det: OrtSession, src: Bitmap, detMaxSide: Int = DET_MAX_SIDE_TINY): List<Rect> {
        val longest = max(src.width, src.height)
        val scale = if (longest > detMaxSide) detMaxSide.toFloat() / longest.toFloat() else 1f
        val targetW = max(32, ((src.width * scale) / 32f).roundToInt() * 32)
        val targetH = max(32, ((src.height * scale) / 32f).roundToInt() * 32)
        val resized = try {
            Bitmap.createScaledBitmap(src, targetW, targetH, true)
        } catch (_: OutOfMemoryError) {
            return emptyList()
        }
        val planeSize = targetW * targetH
        val pixels = try {
            buffers.ints(planeSize).also {
                resized.getPixels(it, 0, targetW, 0, 0, targetW, targetH)
            }
        } catch (_: OutOfMemoryError) {
            return emptyList()
        } finally {
            if (resized !== src && !resized.isRecycled) resized.recycle()
        }

        // PP-OCRv6 DBNet CHW float tensor (BGR order with ImageNet mean/std per official det.yml)
        val tensorCount = 3 * planeSize
        val tensorData = try {
            buffers.floats(tensorCount)
        } catch (_: OutOfMemoryError) {
            return emptyList()
        }
        val inv255 = 1f / 255f
        val mean0 = 0.485f; val mean1 = 0.456f; val mean2 = 0.406f
        val std0 = 0.229f; val std1 = 0.224f; val std2 = 0.225f
        for (i in 0 until planeSize) {
            val p = pixels[i]
            val r = ((p ushr 16) and 0xFF) * inv255
            val g = ((p ushr 8) and 0xFF) * inv255
            val b = (p and 0xFF) * inv255
            tensorData[i] = (b - mean0) / std0
            tensorData[planeSize + i] = (g - mean1) / std1
            tensorData[2 * planeSize + i] = (r - mean2) / std2
        }

        val inputName = det.inputNames.firstOrNull() ?: return emptyList()
        val shape = longArrayOf(1L, 3L, targetH.toLong(), targetW.toLong())
        val probMap: FloatArray
        val outH: Int
        val outW: Int
        val inputBuf = FloatBuffer.wrap(tensorData, 0, tensorCount).slice()
        OnnxTensor.createTensor(env, inputBuf, shape).use { inputTensor ->
            det.run(mapOf(inputName to inputTensor)).use { results ->
                val rawOut = results[0] as? OnnxTensor ?: return emptyList()
                val outShape = rawOut.info.shape
                outH = if (outShape.size >= 4) outShape[2].toInt() else targetH
                outW = if (outShape.size >= 4) outShape[3].toInt() else targetW
                val fb = rawOut.floatBuffer
                probMap = FloatArray(fb.remaining())
                fb.get(probMap)
            }
        }
        return extractConnectedBoxes(probMap, outW, outH, src.width, src.height)
    }

    /** Fast BFS connected-component extraction on DBNet probability map with unclip expansion. */
    private fun extractConnectedBoxes(
        probMap: FloatArray,
        mapW: Int,
        mapH: Int,
        srcW: Int,
        srcH: Int,
    ): List<Rect> {
        if (mapW <= 0 || mapH <= 0 || probMap.size < mapW * mapH) return emptyList()
        val graphSize = mapW * mapH
        buffers.graph(graphSize)
        buffers.clearGraph(graphSize)
        val visited = buffers.visited
        val queue = buffers.queue
        val boxes = ArrayList<Pair<Float, Rect>>(32)
        val scaleX = srcW.toFloat() / mapW.toFloat()
        val scaleY = srcH.toFloat() / mapH.toFloat()

        for (y in 0 until mapH) {
            val rowOff = y * mapW
            for (x in 0 until mapW) {
                val startIdx = rowOff + x
                if (visited[startIdx] || probMap[startIdx] < DET_PROB_THRESHOLD) continue
                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true
                var minX = x; var maxX = x; var minY = y; var maxY = y
                var probSum = 0f
                var count = 0
                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / mapW
                    val cx = cur - cy * mapW
                    probSum += probMap[cur]
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx > 0 && !visited[cur - 1] && probMap[cur - 1] >= DET_PROB_THRESHOLD) {
                        visited[cur - 1] = true; queue[tail++] = cur - 1
                    }
                    if (cx + 1 < mapW && !visited[cur + 1] && probMap[cur + 1] >= DET_PROB_THRESHOLD) {
                        visited[cur + 1] = true; queue[tail++] = cur + 1
                    }
                    if (cy > 0 && !visited[cur - mapW] && probMap[cur - mapW] >= DET_PROB_THRESHOLD) {
                        visited[cur - mapW] = true; queue[tail++] = cur - mapW
                    }
                    if (cy + 1 < mapH && !visited[cur + mapW] && probMap[cur + mapW] >= DET_PROB_THRESHOLD) {
                        visited[cur + mapW] = true; queue[tail++] = cur + mapW
                    }
                }
                if (count < 8) continue
                val meanScore = probSum / count
                if (meanScore < DET_BOX_SCORE_MIN) continue
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < 3 || bh < 3) continue
                // DBNet unclip approximation proportional to minor axis
                val pad = max(2f, min(bw, bh) * 0.35f)
                val left = ((minX - pad) * scaleX).roundToInt().coerceIn(0, srcW - 1)
                val top = ((minY - pad) * scaleY).roundToInt().coerceIn(0, srcH - 1)
                val right = ((maxX + 1 + pad) * scaleX).roundToInt().coerceIn(left + 1, srcW)
                val bottom = ((maxY + 1 + pad) * scaleY).roundToInt().coerceIn(top + 1, srcH)
                boxes += meanScore to Rect(left, top, right, bottom)
            }
        }
        return boxes.sortedByDescending { it.first }.map { it.second }
    }

    private fun recognitionWidth(cropWidth: Int, cropHeight: Int): Int {
        val fixedWidth = recInputShape.getOrNull(3)?.takeIf { it > 0L }?.toInt()
        if (fixedWidth != null) return fixedWidth.coerceIn(32, REC_MAX_WIDTH)
        val ratio = cropWidth.toFloat() / max(1, cropHeight).toFloat()
        return (ceil(REC_HEIGHT * ratio / 8).toInt() * 8).coerceIn(32, REC_MAX_WIDTH)
    }

    /** Runs one genuine batched tensor per equal-width bucket when the ONNX input supports it. */
    private fun decodeRecognitionBatch(
        env: OrtEnvironment,
        rec: OrtSession,
        dict: List<String>,
        crops: List<Pair<Rect, Bitmap>>,
        batch: PaddleOcrModelSupport.Batch,
        decoded: Array<String?>,
    ) {
        if (batch.indices.isEmpty() || batch.width !in 32..REC_MAX_WIDTH || batch.tensorRows < 1) return
        val plane = batch.width * REC_HEIGHT
        val rowSize = 3 * plane
        val elementCount = rowSize * batch.tensorRows
        val data = buffers.recognition(elementCount)
        val pixels = buffers.ints(plane)
        for (row in 0 until batch.tensorRows) {
            val cropIndex = batch.indices.getOrElse(row) { batch.indices.last() }
            val crop = crops[cropIndex].second
            val scaled = try {
                Bitmap.createScaledBitmap(crop, batch.width, REC_HEIGHT, true)
            } catch (_: OutOfMemoryError) {
                return
            }
            try {
                scaled.getPixels(pixels, 0, batch.width, 0, 0, batch.width, REC_HEIGHT)
            } finally {
                if (scaled !== crop && !scaled.isRecycled) scaled.recycle()
            }
            val base = row * rowSize
            for (i in 0 until plane) {
                val p = pixels[i]
                val r = (((p ushr 16) and 0xFF) / 255f - 0.5f) / 0.5f
                val g = (((p ushr 8) and 0xFF) / 255f - 0.5f) / 0.5f
                val b = ((p and 0xFF) / 255f - 0.5f) / 0.5f
                data[base + i] = b
                data[base + plane + i] = g
                data[base + 2 * plane + i] = r
            }
        }
        val inputName = rec.inputNames.firstOrNull() ?: return
        val shape = longArrayOf(batch.tensorRows.toLong(), 3L, REC_HEIGHT.toLong(), batch.width.toLong())
        val inputBuffer = FloatBuffer.wrap(data, 0, elementCount).slice()
        OnnxTensor.createTensor(env, inputBuffer, shape).use { inputTensor ->
            rec.run(mapOf(inputName to inputTensor)).use { results ->
                val out = results[0] as? OnnxTensor ?: return
                val outShape = out.info.shape
                if (outShape.size < 3) return
                val outputRows = outShape[0].toInt()
                val steps = outShape[1].toInt()
                val vocab = outShape[2].toInt()
                if (outputRows < batch.indices.size || steps < 1 ||
                    !PaddleOcrModelSupport.dictionaryMatchesVocabulary(dict, vocab)
                ) {
                    lastModelDiagnostic = "runtime-output-mismatch:" + outShape.joinToString(",") + ":dict=" + dict.size
                    return
                }
                val logits = out.floatBuffer
                val rowStride = steps * vocab
                batch.indices.forEachIndexed { row, cropIndex ->
                    decoded[cropIndex] = PaddleOcrModelSupport.ctcGreedyDecode(
                        logits = logits,
                        offset = row * rowStride,
                        steps = steps,
                        vocabularySize = vocab,
                        dictionary = dict,
                    )
                }
            }
        }
    }

    fun close() {
        idleReaper?.cancel()
        idleReaper = null
        inferenceLock.withLock {
            runCatching { detSession?.close() }
            runCatching { recSession?.close() }
            detSession = null
            recSession = null
            initializedDir = null
        }
    }
}
