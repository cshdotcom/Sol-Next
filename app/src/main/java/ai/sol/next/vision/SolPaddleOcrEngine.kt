/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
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

    private const val DET_MAX_SIDE = 960
    private const val DET_PROB_THRESHOLD = 0.30f
    private const val DET_BOX_SCORE_MIN = 0.45f
    private const val REC_HEIGHT = 48
    private const val REC_MAX_WIDTH = 640
    private const val MAX_DET_BOXES = 48

    internal val inferenceLock = ReentrantLock()
    @Volatile private var initializedDir: String? = null
    @Volatile private var detSession: OrtSession? = null
    @Volatile private var recSession: OrtSession? = null
    @Volatile private var dictionary: List<String> = emptyList()
    @Volatile private var appContextRef: Context? = null

    fun attachContext(context: Context) {
        appContextRef = context.applicationContext
    }

    fun modelDir(context: Context): File = File(File(context.applicationContext.filesDir, "models"), MODEL_DIR_NAME)

    fun isReady(context: Context? = appContextRef): Boolean {
        val ctx = context ?: return false
        if (ai.sol.next.BuildConfig.SOL_TINY_OCR) return true
        val dir = modelDir(ctx)
        return File(dir, DET_FILE).let { it.isFile && it.length() > 64_000L } &&
            File(dir, REC_FILE).let { it.isFile && it.length() > 64_000L } &&
            File(dir, DICT_FILE).let { it.isFile && it.length() > 256L }
    }

    private fun ensureSessionsLoaded(context: Context): Boolean {
        val dir = modelDir(context)
        if (!isReady(context)) return false
        val tiny = ai.sol.next.BuildConfig.SOL_TINY_OCR
        val key = if (tiny) "ppocr6-tiny" else dir.absolutePath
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
                fun sessions(accelerate:Boolean):Pair<OrtSession,OrtSession> =
                    OrtSession.SessionOptions().use { opts ->
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        opts.setInterOpNumThreads(1)
                        opts.setIntraOpNumThreads(if(accelerate)1 else budget.ocrThreads)
                        opts.addConfigEntry("session.intra_op.allow_spinning","0")
                        if(accelerate) opts.addXnnpack(mapOf("intra_op_num_threads" to budget.ocrThreads.toString()))
                        fun load(name:String)=if(tiny) context.assets.open("ppocr6/$name").use {
                            env.createSession(it.readBytes(),opts)
                        } else env.createSession(File(dir,name).absolutePath,opts)
                        val detector=load(DET_FILE)
                        try { detector to load(REC_FILE) } catch(t:Throwable) { detector.close(); throw t }
                    }
                val (det,rec)=if(budget.preferXnnpack) {
                    try { sessions(true) } catch(_:Exception) { sessions(false) }
                } else sessions(false)
                val dictLines = if (tiny) {
                    val chars = rec.metadata.customMetadata["character"]?.split('\n')
                    if (chars?.size != 6904) { det.close(); rec.close(); return@withLock false }
                    chars
                } else File(dir, DICT_FILE)
                    .readLines(Charsets.UTF_8)
                    .map { it.trimEnd('\r', '\n') }
                // PP-OCR CTC index 0 = blank, 1..N = dict chars, N+1 = space
                val fullDict = ArrayList<String>(dictLines.size + 2).apply {
                    add("") // 0 = CTC blank
                    addAll(dictLines)
                    add(" ")
                }
                detSession?.close()
                recSession?.close()
                detSession = det
                recSession = rec
                dictionary = fullDict
                initializedDir = key
                true
            }.getOrDefault(false)
        }
    }

    /** Waiting for another native inference does not pin a worker or survive cancellation. */
    private suspend fun <T> withInferencePermit(block:()->T):T {
        while(!inferenceLock.tryLock()) {coroutineContext.ensureActive();delay(8L)}
        try {coroutineContext.ensureActive();return block()} finally {inferenceLock.unlock()}
    }

    suspend fun recognizeIfReady(
        source: Bitmap,
        context: Context? = appContextRef,
    ): List<OcrBox> = withContext(Dispatchers.Default) {
        val ctx = context ?: return@withContext emptyList()
        if (source.isRecycled || source.width < 16 || source.height < 16) return@withContext emptyList()
        val task=coroutineContext
        task.ensureActive()
        withInferencePermit {
            task.ensureActive()
            if (source.isRecycled || source.width < 16 || source.height < 16) return@withInferencePermit emptyList()
            if (!ensureSessionsLoaded(ctx)) return@withInferencePermit emptyList()
            val det = detSession ?: return@withInferencePermit emptyList()
            val rec = recSession ?: return@withInferencePermit emptyList()
            val dict = dictionary
            if (dict.size < 4) return@withInferencePermit emptyList()

            try {
                val env = OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }
                val boxesPx = detectTextRects(env, det, source)
                if (boxesPx.isEmpty()) return@withInferencePermit emptyList()
                val out = ArrayList<OcrBox>(boxesPx.size)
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
                    val text = try {
                        recognizeLineCrop(env, rec, dict, crop)
                    } catch (_: OutOfMemoryError) {
                        break
                    } finally {
                        if (crop !== source && !crop.isRecycled) crop.recycle()
                    }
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

    private fun detectTextRects(env: OrtEnvironment, det: OrtSession, src: Bitmap): List<Rect> {
        val longest = max(src.width, src.height)
        val scale = if (longest > DET_MAX_SIDE) DET_MAX_SIDE.toFloat() / longest.toFloat() else 1f
        val targetW = max(32, ((src.width * scale) / 32f).roundToInt() * 32)
        val targetH = max(32, ((src.height * scale) / 32f).roundToInt() * 32)
        val resized = try {
            Bitmap.createScaledBitmap(src, targetW, targetH, true)
        } catch (_: OutOfMemoryError) {
            return emptyList()
        }
        val pixels = try {
            IntArray(targetW * targetH).also {
                resized.getPixels(it, 0, targetW, 0, 0, targetW, targetH)
            }
        } catch (_: OutOfMemoryError) {
            return emptyList()
        } finally {
            if (resized !== src && !resized.isRecycled) resized.recycle()
        }

        // ImageNet CHW float tensor (BGR/RGB normalized with standard PP-OCR mean/std)
        val planeSize = targetW * targetH
        val tensorData = try {
            FloatArray(3 * planeSize)
        } catch (_: OutOfMemoryError) {
            return emptyList()
        }
        val inv255 = 1f / 255f
        val meanR = 0.485f; val meanG = 0.456f; val meanB = 0.406f
        val stdR = 0.229f; val stdG = 0.224f; val stdB = 0.225f
        for (i in 0 until planeSize) {
            val p = pixels[i]
            val r = ((p ushr 16) and 0xFF) * inv255
            val g = ((p ushr 8) and 0xFF) * inv255
            val b = (p and 0xFF) * inv255
            tensorData[i] = (r - meanR) / stdR
            tensorData[planeSize + i] = (g - meanG) / stdG
            tensorData[2 * planeSize + i] = (b - meanB) / stdB
        }

        val inputName = det.inputNames.firstOrNull() ?: return emptyList()
        val shape = longArrayOf(1L, 3L, targetH.toLong(), targetW.toLong())
        val probMap: FloatArray
        val outH: Int
        val outW: Int
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensorData), shape).use { inputTensor ->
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
        val visited = BooleanArray(mapW * mapH)
        val queue = IntArray(mapW * mapH)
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

    private fun recognizeLineCrop(
        env: OrtEnvironment,
        rec: OrtSession,
        dict: List<String>,
        crop: Bitmap,
    ): String {
        val ratio = crop.width.toFloat() / max(1, crop.height).toFloat()
        val resizedW = (ceil(REC_HEIGHT * ratio / 8).toInt() * 8).coerceIn(32, REC_MAX_WIDTH)
        val scaled = try {
            Bitmap.createScaledBitmap(crop, resizedW, REC_HEIGHT, true)
        } catch (_: OutOfMemoryError) {
            return ""
        }
        val pixels = try {
            IntArray(resizedW * REC_HEIGHT).also {
                scaled.getPixels(it, 0, resizedW, 0, 0, resizedW, REC_HEIGHT)
            }
        } catch (_: OutOfMemoryError) {
            return ""
        } finally {
            if (scaled !== crop && !scaled.isRecycled) scaled.recycle()
        }

        val plane = resizedW * REC_HEIGHT
        val data = try {
            FloatArray(3 * plane)
        } catch (_: OutOfMemoryError) {
            return ""
        }
        for (i in 0 until plane) {
            val p = pixels[i]
            val r = (((p ushr 16) and 0xFF) / 255f - 0.5f) / 0.5f
            val g = (((p ushr 8) and 0xFF) / 255f - 0.5f) / 0.5f
            val b = ((p and 0xFF) / 255f - 0.5f) / 0.5f
            data[i] = b
            data[plane + i] = g
            data[2 * plane + i] = r
        }

        val inputName = rec.inputNames.firstOrNull() ?: return ""
        val shape = longArrayOf(1L, 3L, REC_HEIGHT.toLong(), resizedW.toLong())
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { inputTensor ->
            rec.run(mapOf(inputName to inputTensor)).use { results ->
                val out = results[0] as? OnnxTensor ?: return ""
                val outShape = out.info.shape
                if (outShape.size < 3) return ""
                val steps = outShape[1].toInt()
                val vocab = outShape[2].toInt()
                if (vocab != dict.size) return ""
                val logits = out.floatBuffer
                val sb = StringBuilder(steps)
                var lastIdx = 0
                for (t in 0 until steps) {
                    var bestIdx = 0
                    var bestVal = Float.NEGATIVE_INFINITY
                    val base = t * vocab
                    for (c in 0 until vocab) {
                        val v = logits.get(base + c)
                        if (v > bestVal) {
                            bestVal = v
                            bestIdx = c
                        }
                    }
                    if (bestIdx != 0 && bestIdx != lastIdx && bestIdx < dict.size) {
                        sb.append(dict[bestIdx])
                    }
                    lastIdx = bestIdx
                }
                sb.toString().trim()
            }
        }
    }

    fun close() {
        inferenceLock.withLock {
            runCatching { detSession?.close() }
            runCatching { recSession?.close() }
            detSession = null
            recSession = null
            initializedDir = null
        }
    }
}
