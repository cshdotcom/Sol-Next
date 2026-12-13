/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.sol.next.kernel.SolNativeKernel
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Rich multimodal output produced by [SolSenseVoiceOnDeviceEngine].
 *
 * Includes post-CTC hotword-corrected [text], pre-hotword SentencePiece [rawText],
 * detected [language] (`zh`/`en`/`yue`/`ja`/`ko`), paralinguistic [emotion]
 * (`HAPPY`/`SAD`/`ANGRY`/`NEUTRAL`/`FEARFUL`/`DISGUSTED`/`SURPRISED`),
 * acoustic [audioEvent] (`Speech`/`BGM`/`Laughter`/`Applause`/`Crying`),
 * and real-time latency telemetry ([inferMs], [audioDurationMs], [rtf]).
 */
data class SenseVoiceResult(
    val text: String,
    val rawText: String,
    val language: String,
    val emotion: String,
    val audioEvent: String,
    val inferMs: Long,
    val audioDurationMs: Long,
    val rtf: Float,
) {
    val isEmpty: Boolean get() = text.isBlank()
}

/** Lifecycle status emitted by [SolSenseVoiceModelManager.status] for on-demand model downloads. */
sealed class SenseVoiceModelStatus {
    data object NOT_INSTALLED : SenseVoiceModelStatus()
    data class DOWNLOADING(
        val progress: Float,
        val downloadedMb: Float,
        val totalMb: Float,
        val speedMbps: Float,
        val activeMirror: String,
    ) : SenseVoiceModelStatus()
    data object VERIFYING : SenseVoiceModelStatus()
    data object READY : SenseVoiceModelStatus()
    data class ERROR(val message: String) : SenseVoiceModelStatus()
}

/** Exact file manifest specification for a SenseVoice-Small INT8 on-device artifact. */
data class SenseVoiceArtifactSpec(
    val fileName: String,
    val expectedBytes: Long,
    val expectedSha256: String,
)

/**
 * Supercharge #5: Resumable HTTP Range + SHA-256 Verified On-Demand Model Manager.
 *
 * Downloads the verified SenseVoice-Small INT8 ONNX model and token table into
 * `File(context.filesDir, "sol_asr_models/sensevoice_small_int8")` using:
 * - Primary China High-Speed VPS CDN with automatic fallback to `hf-mirror.com`.
 * - Persistent `.part` files with HTTP `Range: bytes=<offset>-` resume across network drops or cancellations.
 * - Full streaming SHA-256 verification before atomic rename to final destination files.
 */
object SolSenseVoiceModelManager {
    private const val TAG = "SolSenseVoiceModelMgr"

    const val STORAGE_SUBDIR = "sol_asr_models/sensevoice_small_int8"

    const val MODEL_FILE_NAME = "model.int8.onnx"
    const val MODEL_EXPECTED_BYTES = 239_233_841L
    const val MODEL_EXPECTED_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"

    const val TOKENS_FILE_NAME = "tokens.txt"
    const val TOKENS_EXPECTED_BYTES = 315_894L
    const val TOKENS_EXPECTED_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"

    const val TOTAL_EXPECTED_BYTES = MODEL_EXPECTED_BYTES + TOKENS_EXPECTED_BYTES

    const val PRIMARY_CDN_BASE =
        "https://webui.67-230-181-51.sslip.io/assets/sol-updates/models/sensevoice-small-int8/"
    const val FALLBACK_MIRROR_BASE =
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/"

    val TOKENS_ARTIFACT = SenseVoiceArtifactSpec(
        fileName = TOKENS_FILE_NAME,
        expectedBytes = TOKENS_EXPECTED_BYTES,
        expectedSha256 = TOKENS_EXPECTED_SHA256,
    )
    val MODEL_ARTIFACT = SenseVoiceArtifactSpec(
        fileName = MODEL_FILE_NAME,
        expectedBytes = MODEL_EXPECTED_BYTES,
        expectedSha256 = MODEL_EXPECTED_SHA256,
    )

    /** Download tokens first (315 KB fast mirror probe), then the 239 MB INT8 ONNX model. */
    val MANIFEST: List<SenseVoiceArtifactSpec> = listOf(TOKENS_ARTIFACT, MODEL_ARTIFACT)

    val MIRRORS: List<Pair<String, String>> = listOf(
        "China High-Speed CDN" to PRIMARY_CDN_BASE,
        "HF-Mirror" to FALLBACK_MIRROR_BASE,
    )

    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_EMIT_INTERVAL_MS = 120L
    private const val BYTES_PER_MB = 1024f * 1024f

    private enum class MirrorAttemptOutcome {
        DONE,
        RETRY_SAME_MIRROR,
        NEXT_MIRROR,
        CANCELLED,
    }

    private val _status = MutableStateFlow<SenseVoiceModelStatus>(SenseVoiceModelStatus.NOT_INSTALLED)
    val status: StateFlow<SenseVoiceModelStatus> = _status.asStateFlow()

    private val downloadRunning = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun modelDir(context: Context): File =
        File(context.applicationContext.filesDir, STORAGE_SUBDIR)

    fun modelFile(context: Context): File =
        File(modelDir(context), MODEL_FILE_NAME)

    fun tokensFile(context: Context): File =
        File(modelDir(context), TOKENS_FILE_NAME)

    /** Fast existence & exact-byte-length check for both SenseVoice model artifacts. */
    fun isReady(context: Context): Boolean {
        val mFile = modelFile(context)
        val tFile = tokensFile(context)
        return mFile.isFile && mFile.length() == MODEL_EXPECTED_BYTES &&
            tFile.isFile && tFile.length() == TOKENS_EXPECTED_BYTES
    }

    /** Full cryptographic SHA-256 verification of installed model artifacts on disk. */
    fun verifyInstalledIntegrity(context: Context): Boolean {
        if (!isReady(context)) return false
        return sha256Hex(tokensFile(context)).equals(TOKENS_EXPECTED_SHA256, ignoreCase = true) &&
            sha256Hex(modelFile(context)).equals(MODEL_EXPECTED_SHA256, ignoreCase = true)
    }

    /** Refreshes [status] against files on disk when no download is currently active. */
    fun refreshStatus(context: Context): SenseVoiceModelStatus {
        if (downloadRunning.get()) return _status.value
        val resolved = if (isReady(context)) SenseVoiceModelStatus.READY else SenseVoiceModelStatus.NOT_INSTALLED
        _status.value = resolved
        return resolved
    }

    /**
     * Downloads and SHA-256 verifies all SenseVoice-Small INT8 artifacts with automatic HTTP Range resume
     * and China High-Speed CDN -> `hf-mirror.com` fallback.
     */
    suspend fun downloadModel(
        context: Context,
        forceRedownload: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!forceRedownload && isReady(context) && verifyInstalledIntegrity(context)) {
            _status.value = SenseVoiceModelStatus.READY
            return@withContext true
        }
        if (!downloadRunning.compareAndSet(false, true)) {
            return@withContext isReady(context)
        }
        cancelRequested.set(false)
        try {
            val dir = modelDir(context)
            val ok = downloadArtifactsToDir(
                targetDir = dir,
                artifacts = MANIFEST,
                mirrors = MIRRORS,
                client = sharedHttpClient,
                forceRedownload = forceRedownload,
                cancelFlag = cancelRequested,
                activeCallRef = activeCall,
                onStatus = { _status.value = it },
            )
            if (!ok && cancelRequested.get()) {
                _status.value = if (isReady(context)) SenseVoiceModelStatus.READY else SenseVoiceModelStatus.NOT_INSTALLED
            }
            ok
        } finally {
            activeCall.set(null)
            downloadRunning.set(false)
        }
    }

    /**
     * Cancels any in-flight download immediately while preserving `.part` files on disk
     * so the next [downloadModel] call resumes seamlessly via HTTP `Range`.
     */
    fun cancelDownload() {
        cancelRequested.set(true)
        activeCall.getAndSet(null)?.cancel()
    }

    /** Cancels any active download and deletes all installed model files and `.part` caches. */
    fun deleteModel(context: Context): Boolean {
        cancelDownload()
        SolSenseVoiceOnDeviceEngine.releaseSharedSession()
        val dir = modelDir(context)
        var allDeleted = true
        val targets = listOf(
            File(dir, MODEL_FILE_NAME),
            File(dir, "$MODEL_FILE_NAME.part"),
            File(dir, TOKENS_FILE_NAME),
            File(dir, "$TOKENS_FILE_NAME.part"),
        )
        for (f in targets) {
            if (f.exists() && !f.delete()) {
                allDeleted = false
            }
        }
        _status.value = SenseVoiceModelStatus.NOT_INSTALLED
        return allDeleted
    }

    /**
     * Pure-JVM testable resumable downloader supporting HTTP `206 Partial Content`, `200 OK`,
     * `416 Range Not Satisfiable`, mirror failover, streaming SHA-256 verification, and atomic rename.
     */
    internal suspend fun downloadArtifactsToDir(
        targetDir: File,
        artifacts: List<SenseVoiceArtifactSpec>,
        mirrors: List<Pair<String, String>>,
        client: OkHttpClient,
        forceRedownload: Boolean = false,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        activeCallRef: AtomicReference<Call?> = AtomicReference(null),
        onStatus: (SenseVoiceModelStatus) -> Unit = {},
    ): Boolean {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            onStatus(SenseVoiceModelStatus.ERROR("无法创建模型存储目录: ${targetDir.absolutePath}"))
            return false
        }

        val totalBytes = artifacts.sumOf { it.expectedBytes }.coerceAtLeast(1L)
        val totalMb = totalBytes / BYTES_PER_MB
        var committedBytes = 0L

        for (spec in artifacts) {
            if (cancelFlag.get() || !currentCoroutineContext().isActive) return false

            val finalFile = File(targetDir, spec.fileName)
            val partFile = File(targetDir, "${spec.fileName}.part")

            if (forceRedownload) {
                if (finalFile.exists()) finalFile.delete()
                if (partFile.exists()) partFile.delete()
            } else if (finalFile.isFile && finalFile.length() == spec.expectedBytes) {
                onStatus(SenseVoiceModelStatus.VERIFYING)
                if (sha256Hex(finalFile).equals(spec.expectedSha256, ignoreCase = true)) {
                    committedBytes += spec.expectedBytes
                    continue
                } else {
                    safeLogW("Existing ${spec.fileName} failed SHA-256 verification; re-downloading.")
                    finalFile.delete()
                }
            }

            // If an existing .part file is oversized, discard it; if exact size, try verifying immediately.
            if (partFile.isFile) {
                val partLen = partFile.length()
                if (partLen > spec.expectedBytes) {
                    partFile.delete()
                } else if (partLen == spec.expectedBytes) {
                    onStatus(SenseVoiceModelStatus.VERIFYING)
                    if (sha256Hex(partFile).equals(spec.expectedSha256, ignoreCase = true)) {
                        if (renameAtomically(partFile, finalFile)) {
                            committedBytes += spec.expectedBytes
                            continue
                        }
                    }
                    partFile.delete()
                }
            }

            var artifactDone = false
            var lastError = "模型下载失败"

            for ((mirrorName, baseUrl) in mirrors) {
                if (cancelFlag.get() || !currentCoroutineContext().isActive) return false
                val normalizedBase = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
                val url = normalizedBase + spec.fileName
                var attempt = 0
                while (attempt < 2 && !artifactDone) {
                    attempt++
                    if (cancelFlag.get() || !currentCoroutineContext().isActive) return false

                    var existingBytes = partFile.takeIf { it.isFile }?.length() ?: 0L
                    if (existingBytes > spec.expectedBytes) {
                        partFile.delete()
                        existingBytes = 0L
                    }

                    val reqBuilder = Request.Builder()
                        .url(url)
                        .header("User-Agent", "SolNext/9.5 (Android; SenseVoice-Pro)")
                    if (existingBytes > 0L) {
                        reqBuilder.header("Range", "bytes=$existingBytes-")
                    }

                    val call = client.newCall(reqBuilder.build())
                    activeCallRef.set(call)

                    val outcome: MirrorAttemptOutcome = try {
                        call.execute().use { response ->
                            val code = response.code
                            if (code == 416) {
                                // Requested range not satisfiable: either complete already or stale offset.
                                if (partFile.isFile && partFile.length() == spec.expectedBytes) {
                                    onStatus(SenseVoiceModelStatus.VERIFYING)
                                    if (sha256Hex(partFile).equals(spec.expectedSha256, ignoreCase = true) &&
                                        renameAtomically(partFile, finalFile)
                                    ) {
                                        committedBytes += spec.expectedBytes
                                        return@use MirrorAttemptOutcome.DONE
                                    }
                                }
                                partFile.delete()
                                return@use MirrorAttemptOutcome.RETRY_SAME_MIRROR
                            }

                            if (code != 200 && code != 206) {
                                lastError = "$mirrorName HTTP $code (${spec.fileName})"
                                safeLogW("Download failed on $mirrorName: HTTP $code for ${spec.fileName}")
                                return@use MirrorAttemptOutcome.NEXT_MIRROR
                            }

                            val appendMode = (code == 206 && existingBytes > 0L)
                            var fileWritten = if (appendMode) existingBytes else 0L
                            val body = response.body
                            if (body == null) {
                                lastError = "$mirrorName 返回空响应体 (${spec.fileName})"
                                return@use MirrorAttemptOutcome.NEXT_MIRROR
                            }

                            val buf = ByteArray(STREAM_BUFFER_BYTES)
                            var lastEmitMs = 0L
                            var lastSampleMs = System.nanoTime() / 1_000_000L
                            var lastSampleBytes = committedBytes + fileWritten
                            var smoothedMbps = 0f

                            fun emitProgress(force: Boolean) {
                                val nowMs = System.nanoTime() / 1_000_000L
                                if (!force && nowMs - lastEmitMs < PROGRESS_EMIT_INTERVAL_MS) return
                                val totalDown = committedBytes + fileWritten
                                val dtMs = (nowMs - lastSampleMs).coerceAtLeast(1L)
                                if (dtMs >= 100L || force) {
                                    val deltaBytes = (totalDown - lastSampleBytes).coerceAtLeast(0L)
                                    val instantMbps = (deltaBytes.toDouble() * 8.0 / (dtMs.toDouble() * 1000.0)).toFloat()
                                    smoothedMbps = if (smoothedMbps <= 0.01f) {
                                        instantMbps
                                    } else {
                                        smoothedMbps * 0.65f + instantMbps * 0.35f
                                    }
                                    lastSampleMs = nowMs
                                    lastSampleBytes = totalDown
                                }
                                lastEmitMs = nowMs
                                onStatus(
                                    SenseVoiceModelStatus.DOWNLOADING(
                                        progress = (totalDown.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f),
                                        downloadedMb = totalDown / BYTES_PER_MB,
                                        totalMb = totalMb,
                                        speedMbps = smoothedMbps.coerceAtLeast(0f),
                                        activeMirror = mirrorName,
                                    ),
                                )
                            }

                            emitProgress(force = true)

                            var abortedByCancel = false
                            body.byteStream().use { input ->
                                FileOutputStream(partFile, appendMode).use { fos ->
                                    while (true) {
                                        if (cancelFlag.get() || !currentCoroutineContext().isActive) {
                                            fos.flush()
                                            abortedByCancel = true
                                            break
                                        }
                                        val read = input.read(buf)
                                        if (read == -1) break
                                        if (read == 0) continue
                                        val remainingAllowed = spec.expectedBytes - fileWritten
                                        if (remainingAllowed <= 0L) {
                                            throw IOException("Server exceeded expected byte size (${spec.expectedBytes})")
                                        }
                                        val toWrite = min(read.toLong(), remainingAllowed).toInt()
                                        fos.write(buf, 0, toWrite)
                                        fileWritten += toWrite
                                        emitProgress(force = false)
                                    }
                                    fos.flush()
                                }
                            }
                            if (abortedByCancel) {
                                return@use MirrorAttemptOutcome.CANCELLED
                            }
                            emitProgress(force = true)

                            if (partFile.length() != spec.expectedBytes) {
                                lastError = "$mirrorName 下载不完整 (${partFile.length()}/${spec.expectedBytes} B)"
                                safeLogW(lastError)
                                // Keep partial .part bytes so retry/fallback mirror resumes seamlessly!
                                return@use MirrorAttemptOutcome.RETRY_SAME_MIRROR
                            }

                            onStatus(SenseVoiceModelStatus.VERIFYING)
                            val actualSha = sha256Hex(partFile)
                            if (!actualSha.equals(spec.expectedSha256, ignoreCase = true)) {
                                lastError = "$mirrorName SHA-256 校验失败 (${spec.fileName})"
                                safeLogW("$lastError: expected=${spec.expectedSha256}, actual=$actualSha")
                                partFile.delete()
                                return@use MirrorAttemptOutcome.NEXT_MIRROR
                            }

                            if (!renameAtomically(partFile, finalFile)) {
                                lastError = "模型文件写入失败: ${finalFile.name}"
                                return@use MirrorAttemptOutcome.NEXT_MIRROR
                            }

                            committedBytes += spec.expectedBytes
                            safeLogI("Verified & installed ${spec.fileName} (${spec.expectedBytes} B) via $mirrorName")
                            MirrorAttemptOutcome.DONE
                        }
                    } catch (e: IOException) {
                        if (cancelFlag.get() || !currentCoroutineContext().isActive) {
                            MirrorAttemptOutcome.CANCELLED
                        } else {
                            lastError = "$mirrorName 网络中断: ${e.message ?: e.javaClass.simpleName}"
                            safeLogW("$lastError (${spec.fileName}, attempt=$attempt)")
                            MirrorAttemptOutcome.RETRY_SAME_MIRROR
                        }
                    } finally {
                        activeCallRef.compareAndSet(call, null)
                    }

                    when (outcome) {
                        MirrorAttemptOutcome.DONE -> {
                            artifactDone = true
                            break
                        }
                        MirrorAttemptOutcome.RETRY_SAME_MIRROR -> continue
                        MirrorAttemptOutcome.NEXT_MIRROR -> break
                        MirrorAttemptOutcome.CANCELLED -> return false
                    }
                }
                if (artifactDone) break
            }

            if (!artifactDone) {
                onStatus(SenseVoiceModelStatus.ERROR(lastError))
                return false
            }
        }

        onStatus(SenseVoiceModelStatus.READY)
        return true
    }

    /** Computes lowercase 64-char SHA-256 hex digest of a file using streaming 64 KB reads. */
    fun sha256Hex(file: File): String {
        if (!file.isFile) return ""
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return bytesToHexLower(md.digest())
    }

    /** Computes lowercase 64-char SHA-256 hex digest of an in-memory byte array. */
    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return bytesToHexLower(md.digest(bytes))
    }

    private fun renameAtomically(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        if (dst.exists() && dst.delete() && src.renameTo(dst)) return true
        return false
    }

    private fun bytesToHexLower(digest: ByteArray): String {
        val hexChars = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }
}

/**
 * Sol Next On-Device SenseVoice-Small Pro ASR Engine (100% Self-Developed Rust Acoustic Frontend + Standard ONNX Runtime).
 *
 * Architecture:
 * - **Acoustic Frontend**: 100% self-developed Rust 2024 Kaldi 80-bin Log-Mel + LFR(m=7, n=6) + CMVN
 *   via [SolNativeKernel.extractSenseVoiceLfr560].
 * - **Neural Inference**: Standard Microsoft ONNX Runtime (`ai.onnxruntime`, `onnxruntime-android:1.20.0`)
 *   running INT8 quantized SenseVoice-Small (`[1, T_lfr, 560]` -> `[1, T_out, 25055]`).
 * - **5 Acoustic & Decoding Supercharges**:
 *   1. Pre-ASR 75 Hz high-pass rumble/DC filter + soft speech AGC (-18 dBFS target, 8x max gain, tanh ceiling).
 *   2. Multi-core ONNX Runtime session (`ALL_OPT` + memory pattern opt) + zero-GC flat `FloatBuffer` argmax.
 *   3. Multimodal Language (`zh`/`en`/`yue`/`ja`/`ko`), Emotion (`HAPPY`/`SAD`/`ANGRY`/...), and Acoustic Event
 *      (`Speech`/`BGM`/`Laughter`/`Applause`/`Crying`) extraction + SentencePiece & [SolAsrHotwordCorrector].
 *   4. Pseudo-streaming live partial transcription (`transcribePartial`, 8s trailing window, ~600ms throttle)
 *      paired with full-utterance ITN final pass (`transcribe`).
 *   5. Resumable SHA-256 verified China High-Speed CDN + HF-Mirror downloader ([SolSenseVoiceModelManager]).
 */
class SolSenseVoiceOnDeviceEngine(context: Context) : AutoCloseable {

    private class LoadedSession(
        val session: OrtSession,
        val vocab: Array<String>,
        val negMean560: FloatArray?,
        val invStd560: FloatArray?,
        val intraOpThreads: Int,
        val modelPath: String,
        val modelLastModified: Long,
        val tokensLastModified: Long,
    )

    private val appContext = context.applicationContext

    private val partialInFlight = AtomicBoolean(false)
    private val lastPartialAtMs = AtomicLong(0L)
    @Volatile var lastPartialResult: SenseVoiceResult? = null
        private set

    val isModelDownloaded: Boolean
        get() = SolSenseVoiceModelManager.isReady(appContext)

    val isLoaded: Boolean
        get() = sharedLoadedSession != null

    /** Loads the ONNX Runtime session, CMVN metadata (`neg_mean`, `inv_stddev`), and `tokens.txt` on a background thread. */
    suspend fun warmUp(): Boolean = withContext(Dispatchers.Default) {
        ensureLoaded()
    }

    /** Thread-safe lazy initialization of the process-wide shared multi-core ONNX Runtime session & token vocabulary. */
    fun ensureLoaded(): Boolean {
        val modelFile = SolSenseVoiceModelManager.modelFile(appContext)
        val tokensFile = SolSenseVoiceModelManager.tokensFile(appContext)
        val existing = sharedLoadedSession
        if (existing != null &&
            existing.modelPath == modelFile.absolutePath &&
            existing.modelLastModified == modelFile.lastModified() &&
            existing.tokensLastModified == tokensFile.lastModified()
        ) {
            synchronized(sharedSessionLock) {
                if (sharedLoadedSession === existing) {
                    sharedSessionHolders.add(this)
                    return true
                }
            }
        }
        synchronized(sharedSessionLock) {
            if (!SolSenseVoiceModelManager.isReady(appContext)) {
                return false
            }
            val modelPath = modelFile.absolutePath
            val modelLastMod = modelFile.lastModified()
            val tokensLastMod = tokensFile.lastModified()
            val current = sharedLoadedSession
            if (current != null) {
                if (current.modelPath == modelPath &&
                    current.modelLastModified == modelLastMod &&
                    current.tokensLastModified == tokensLastMod
                ) {
                    sharedSessionHolders.add(this)
                    return true
                }
                // Model or tokens changed on disk — retire stale shared session cleanly before reloading.
                synchronized(sharedInferLock) {
                    val stale = sharedLoadedSession
                    sharedLoadedSession = null
                    if (stale != null) {
                        runCatching { stale.session.close() }
                    }
                }
            }
            val t0 = System.nanoTime()
            var createdSession: OrtSession? = null
            return try {
                val env = OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }
                val intraThreads = ai.sol.next.os.SolSocProfileEngine.current.onnxIntraThreads
                val opts = OrtSession.SessionOptions()
                createdSession = try {
                    ai.sol.next.os.SolSocProfileEngine.configureOrtSessionOptions(opts)
                    env.createSession(modelPath, opts)
                } finally {
                    runCatching { opts.close() }
                }

                val session = createdSession
                val customMeta = runCatching { session.metadata.customMetadata }.getOrDefault(emptyMap())
                val negMean = parseCmvnVector(customMeta[META_NEG_MEAN], LFR_DIM)
                val invStd = parseCmvnVector(customMeta[META_INV_STDDEV], LFR_DIM)
                val vocab = parseTokensTable(tokensFile.readText(Charsets.UTF_8), VOCAB_SIZE)

                sharedLoadedSession = LoadedSession(
                    session = session,
                    vocab = vocab,
                    negMean560 = negMean,
                    invStd560 = invStd,
                    intraOpThreads = intraThreads,
                    modelPath = modelPath,
                    modelLastModified = modelLastMod,
                    tokensLastModified = tokensLastMod,
                )
                createdSession = null
                sharedSessionHolders.add(this)
                val loadMs = (System.nanoTime() - t0) / 1_000_000L
                safeLogI(
                    "SenseVoice-Small Pro ONNX shared session loaded in ${loadMs}ms " +
                        "(threads=$intraThreads, vocab=${vocab.size}, cmvn=${negMean != null && invStd != null})",
                )
                true
            } catch (t: Throwable) {
                runCatching { createdSession?.close() }
                safeLogW("Failed to initialize SenseVoice ONNX session: ${t.message}")
                false
            }
        }
    }

    /**
     * Full-utterance high-accuracy transcription with ITN enabled by default (call on VAD endpoint).
     *
     * @param pcmF32 Mono 16 kHz PCM samples normalized in `-1f..1f`.
     * @param languageId SenseVoice language id (`0=auto, 3=zh, 4=en, 7=yue, 11=ja, 12=ko`).
     * @param withItn `true` enables inverse text normalization (`text_norm=14`), `false` disables it (`15`).
     * @param customHotwords Optional additional hotwords merged with user-persisted SharedPreferences hotwords.
     */
    fun transcribe(
        pcmF32: FloatArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = true,
        customHotwords: Collection<String> = emptyList(),
        applyHotwords: Boolean = true,
    ): SenseVoiceResult {
        val audioDurationMs = computeAudioDurationMs(pcmF32.size)
        if (pcmF32.size < MIN_AUDIO_SAMPLES) {
            return emptyResult(inferMs = 0L, audioDurationMs = audioDurationMs)
        }
        if (!ensureLoaded()) {
            return emptyResult(inferMs = 0L, audioDurationMs = audioDurationMs)
        }

        val mergedHotwords = if (applyHotwords) {
            val saved = runCatching { SolAsrHotwordCorrector.getHotwords(appContext) }.getOrDefault(emptyList())
            if (saved.isEmpty()) customHotwords else saved + customHotwords
        } else {
            emptyList()
        }

        return synchronized(sharedInferLock) {
            val current = sharedLoadedSession ?: return@synchronized emptyResult(0L, audioDurationMs)
            runInferenceLocked(
                loaded = current,
                pcmF32 = pcmF32,
                languageId = sanitizeLanguageId(languageId),
                textNormId = if (withItn) TEXT_NORM_WITH_ITN else TEXT_NORM_WITHOUT_ITN,
                applyHotwords = applyHotwords,
                customHotwords = mergedHotwords,
            )
        }
    }

    /** Convenience overload accepting 16-bit signed mono 16 kHz PCM samples. */
    fun transcribe(
        pcm16: ShortArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = true,
        customHotwords: Collection<String> = emptyList(),
        applyHotwords: Boolean = true,
    ): SenseVoiceResult = transcribe(
        pcmF32 = pcm16ToFloat(pcm16),
        languageId = languageId,
        withItn = withItn,
        customHotwords = customHotwords,
        applyHotwords = applyHotwords,
    )

    /** Coroutine-friendly full-utterance transcription on [Dispatchers.Default]. */
    suspend fun transcribeAsync(
        pcmF32: FloatArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = true,
        customHotwords: Collection<String> = emptyList(),
    ): SenseVoiceResult = withContext(Dispatchers.Default) {
        transcribe(pcmF32, languageId, withItn, customHotwords)
    }

    /** Coroutine-friendly PCM16 full-utterance transcription on [Dispatchers.Default]. */
    suspend fun transcribeAsync(
        pcm16: ShortArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = true,
        customHotwords: Collection<String> = emptyList(),
    ): SenseVoiceResult = withContext(Dispatchers.Default) {
        transcribe(pcm16, languageId, withItn, customHotwords)
    }

    /**
     * Supercharge #4: Pseudo-Streaming Live Partial Transcriber.
     *
     * Evaluates only the trailing speech window (up to [maxWindowSec] = 8s), throttled to
     * [minIntervalMs] (~600ms) so live captions stream smoothly onto the UI while the user speaks
     * without saturating mobile CPU/thermals. Follow with full-utterance [transcribe] (`withItn=true`)
     * on VAD endpoint for final ITN punctuation & formatting.
     *
     * Returns `null` when skipped due to throttling, concurrent execution, insufficient audio, or unloaded model.
     */
    fun transcribePartial(
        pcmF32: FloatArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = false,
        minIntervalMs: Long = PARTIAL_THROTTLE_MS,
        maxWindowSec: Float = PARTIAL_MAX_WINDOW_SEC,
        customHotwords: Collection<String> = emptyList(),
        force: Boolean = false,
    ): SenseVoiceResult? {
        if (pcmF32.size < MIN_PARTIAL_SAMPLES) return null
        val nowMs = System.nanoTime() / 1_000_000L
        if (!force && (nowMs - lastPartialAtMs.get()) < minIntervalMs.coerceAtLeast(0L)) {
            return null
        }
        if (!partialInFlight.compareAndSet(false, true)) {
            return null
        }
        return try {
            if (!ensureLoaded()) return null
            val maxSamples = (maxWindowSec.coerceIn(1f, 30f) * SAMPLE_RATE).toInt()
            val window = if (pcmF32.size > maxSamples) {
                pcmF32.copyOfRange(pcmF32.size - maxSamples, pcmF32.size)
            } else {
                pcmF32
            }
            val result = transcribe(
                pcmF32 = window,
                languageId = languageId,
                withItn = withItn,
                customHotwords = customHotwords,
                applyHotwords = true,
            )
            lastPartialAtMs.set(System.nanoTime() / 1_000_000L)
            lastPartialResult = result
            result
        } finally {
            partialInFlight.set(false)
        }
    }

    /** PCM16 convenience overload for [transcribePartial]. */
    fun transcribePartial(
        pcm16: ShortArray,
        languageId: Int = LANG_AUTO,
        withItn: Boolean = false,
        minIntervalMs: Long = PARTIAL_THROTTLE_MS,
        maxWindowSec: Float = PARTIAL_MAX_WINDOW_SEC,
        customHotwords: Collection<String> = emptyList(),
        force: Boolean = false,
    ): SenseVoiceResult? {
        if (pcm16.size < MIN_PARTIAL_SAMPLES) return null
        val maxSamples = (maxWindowSec.coerceIn(1f, 30f) * SAMPLE_RATE).toInt()
        val start = (pcm16.size - maxSamples).coerceAtLeast(0)
        val count = pcm16.size - start
        val windowF32 = FloatArray(count) { i -> pcm16[start + i] / 32768f }
        return transcribePartial(
            pcmF32 = windowF32,
            languageId = languageId,
            withItn = withItn,
            minIntervalMs = minIntervalMs,
            maxWindowSec = maxWindowSec,
            customHotwords = customHotwords,
            force = force,
        )
    }

    /** Resets pseudo-streaming partial throttle state when starting a new utterance. */
    fun resetPartialThrottle() {
        lastPartialAtMs.set(0L)
        lastPartialResult = null
    }

    fun shutdown() = close()

    override fun close() {
        lastPartialResult = null
        lastPartialAtMs.set(0L)
        synchronized(sharedSessionLock) {
            sharedSessionHolders.remove(this)
            if (sharedSessionHolders.isEmpty()) {
                synchronized(sharedInferLock) {
                    val active = sharedLoadedSession
                    sharedLoadedSession = null
                    if (active != null) {
                        runCatching { active.session.close() }
                    }
                }
            }
        }
    }

    private fun runInferenceLocked(
        loaded: LoadedSession,
        pcmF32: FloatArray,
        languageId: Int,
        textNormId: Int,
        applyHotwords: Boolean,
        customHotwords: Collection<String>,
    ): SenseVoiceResult {
        val audioDurationMs = computeAudioDurationMs(pcmF32.size)
        val t0 = System.nanoTime()

        // Supercharge #1: Pre-ASR 75 Hz high-pass filter + soft -18 dBFS speech AGC + tanh peak ceiling.
        val conditioned = conditionPcmForAsr(pcmF32)

        // Rust 2024 Kaldi 80-bin Log-Mel + LFR(m=7, n=6) + CMVN frontend.
        val lfr560 = SolNativeKernel.extractSenseVoiceLfr560(
            pcmF32 = conditioned,
            negMean560 = loaded.negMean560,
            invStd560 = loaded.invStd560,
        )
        if (lfr560.size < LFR_DIM || lfr560.size % LFR_DIM != 0) {
            return emptyResult(inferMs = elapsedMs(t0), audioDurationMs = audioDurationMs)
        }
        val tLfr = lfr560.size / LFR_DIM
        val env = OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }

        var xTensor: OnnxTensor? = null
        var xLenTensor: OnnxTensor? = null
        var langTensor: OnnxTensor? = null
        var textNormTensor: OnnxTensor? = null

        return try {
            xTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(lfr560),
                longArrayOf(1L, tLfr.toLong(), LFR_DIM.toLong()),
            )
            xLenTensor = OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(tLfr)),
                longArrayOf(1L),
            )
            langTensor = OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(languageId)),
                longArrayOf(1L),
            )
            textNormTensor = OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(textNormId)),
                longArrayOf(1L),
            )

            val inputs = mapOf(
                INPUT_X to xTensor,
                INPUT_X_LENGTH to xLenTensor,
                INPUT_LANGUAGE to langTensor,
                INPUT_TEXT_NORM to textNormTensor,
            )

            val ortResult = loaded.session.run(inputs)
            val argmaxIds = try {
                val logitsTensor = (ortResult.get(OUTPUT_LOGITS).orElse(null) as? OnnxTensor)
                    ?: (if (ortResult.size() > 0) ortResult.get(0) as? OnnxTensor else null)
                    ?: return emptyResult(inferMs = elapsedMs(t0), audioDurationMs = audioDurationMs)

                val shape = logitsTensor.info.shape
                val timeSteps: Int
                val vocabSize: Int
                if (shape.size >= 3) {
                    timeSteps = shape[1].toInt()
                    vocabSize = shape[2].toInt()
                } else if (shape.size == 2) {
                    timeSteps = shape[0].toInt()
                    vocabSize = shape[1].toInt()
                } else {
                    return emptyResult(inferMs = elapsedMs(t0), audioDurationMs = audioDurationMs)
                }
                if (timeSteps <= 0 || vocabSize <= 0) {
                    return emptyResult(inferMs = elapsedMs(t0), audioDurationMs = audioDurationMs)
                }

                // Supercharge #2: Zero-GC flat FloatBuffer argmax scan across [T_out, 25055].
                argmaxLogitsFlat(logitsTensor.floatBuffer, timeSteps, vocabSize)
            } finally {
                runCatching { ortResult.close() }
            }

            val inferMs = elapsedMs(t0)
            // Supercharge #3: CTC blank collapse + SentencePiece + Emotion/Language/Event + Hotword bias.
            decodeTokenIds(
                tokenIds = argmaxIds,
                vocab = loaded.vocab,
                blankId = BLANK_ID,
                applyHotwords = applyHotwords,
                customHotwords = customHotwords,
                inferMs = inferMs,
                audioDurationMs = audioDurationMs,
            )
        } catch (t: Throwable) {
            safeLogW("SenseVoice ONNX inference error: ${t.message}")
            emptyResult(inferMs = elapsedMs(t0), audioDurationMs = audioDurationMs)
        } finally {
            runCatching { xTensor?.close() }
            runCatching { xLenTensor?.close() }
            runCatching { langTensor?.close() }
            runCatching { textNormTensor?.close() }
        }
    }

    companion object {
        private const val TAG = "SolSenseVoiceEngine"

        const val SAMPLE_RATE = 16_000
        const val LFR_DIM = 560
        const val VOCAB_SIZE = 25_055
        const val BLANK_ID = 0

        // Exact verified SenseVoice-Small ONNX tensor & metadata names
        const val INPUT_X = "x"
        const val INPUT_X_LENGTH = "x_length"
        const val INPUT_LANGUAGE = "language"
        const val INPUT_TEXT_NORM = "text_norm"
        const val OUTPUT_LOGITS = "logits"
        const val META_NEG_MEAN = "neg_mean"
        const val META_INV_STDDEV = "inv_stddev"

        // Exact SenseVoice language IDs
        const val LANG_AUTO = 0
        const val LANG_ZH = 3
        const val LANG_EN = 4
        const val LANG_YUE = 7
        const val LANG_JA = 11
        const val LANG_KO = 12

        // Exact SenseVoice text_norm IDs
        const val TEXT_NORM_WITH_ITN = 14
        const val TEXT_NORM_WITHOUT_ITN = 15

        // Acoustic conditioning & streaming defaults
        const val HIGH_PASS_CUTOFF_HZ = 75.0f
        const val AGC_TARGET_DBFS = -18.0f
        const val AGC_MAX_GAIN = 8.0f
        const val AGC_MIN_GAIN = 0.20f
        const val SOFT_LIMIT_KNEE = 0.75f
        const val SOFT_LIMIT_HEADROOM = 0.24f // asymptotic ceiling = 0.99f <= 1.0f

        const val PARTIAL_THROTTLE_MS = 600L
        const val PARTIAL_MAX_WINDOW_SEC = 8.0f

        private const val MIN_AUDIO_SAMPLES = 400 // 25 ms minimum frame for LFR
        private const val MIN_PARTIAL_SAMPLES = SAMPLE_RATE / 4 // 250 ms
        private const val SILENCE_RMS_FLOOR = 0.0005f // ~ -66 dBFS

        private val SPECIAL_TOKEN_REGEX = Regex("""<\|([^|]+)\|>""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
        private val CJK_SPACE_CJK_REGEX = Regex("""([\u4E00-\u9FFF\u3400-\u4DBF])\s+(?=[\u4E00-\u9FFF\u3400-\u4DBF])""")

        private val LANGUAGE_TAGS: Map<String, String> = mapOf(
            "zh" to "zh",
            "en" to "en",
            "yue" to "yue",
            "ja" to "ja",
            "ko" to "ko",
            "nospeech" to "nospeech",
        )

        private val EMOTION_TAGS: Map<String, String> = mapOf(
            "HAPPY" to "HAPPY",
            "SAD" to "SAD",
            "ANGRY" to "ANGRY",
            "NEUTRAL" to "NEUTRAL",
            "FEARFUL" to "FEARFUL",
            "DISGUSTED" to "DISGUSTED",
            "SURPRISED" to "SURPRISED",
        )

        private val EVENT_TAGS: Map<String, String> = mapOf(
            "Speech" to "Speech",
            "BGM" to "BGM",
            "Laughter" to "Laughter",
            "Applause" to "Applause",
            "Crying" to "Crying",
            "Cough" to "Cough",
            "Sneeze" to "Sneeze",
        )

        private val IGNORED_SPECIAL_TOKENS: Set<String> = setOf(
            "<unk>", "<s>", "</s>", "<blank>", "<pad>", "<sos/eos>",
        )

        /** Maps an ISO/locale language code (`"auto"`, `"zh"`, `"en"`, `"yue"`, `"ja"`, `"ko"`) to its SenseVoice tensor ID. */
        fun languageIdForCode(code: String?): Int {
            val norm = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                norm.isEmpty() || norm == "auto" -> LANG_AUTO
                norm == "yue" || norm == "zh-hk" || norm == "cantonese" -> LANG_YUE
                norm.startsWith("zh") || norm == "cmn" -> LANG_ZH
                norm.startsWith("en") -> LANG_EN
                norm.startsWith("ja") || norm == "jp" -> LANG_JA
                norm.startsWith("ko") || norm == "kr" -> LANG_KO
                else -> LANG_AUTO
            }
        }

        /** Converts signed 16-bit PCM shorts into normalized FP32 samples (`-1f..1f`). */
        fun pcm16ToFloat(pcm16: ShortArray, count: Int = pcm16.size): FloatArray {
            val n = count.coerceIn(0, pcm16.size)
            return FloatArray(n) { i -> pcm16[i] / 32768f }
        }

        /**
         * Supercharge #1 — Pre-ASR Acoustic Signal Conditioning.
         *
         * 1. 1st-order RC high-pass filter (`fc = 75 Hz` at 16 kHz) removes DC bias, car engine rumble,
         *    wind buffeting, and microphone handling thumps while preserving speech formants.
         * 2. Soft speech Automatic Gain Control (AGC) targeting `-18 dBFS` active-speech RMS with
         *    `maxGain = 8x` lifts far-field whispers and tames loud close-mic speech into SenseVoice's
         *    optimal dynamic range while leaving pure digital silence unamplified.
         * 3. Smooth C1 soft-knee `tanh` peak safety ceiling guarantees `|sample| <= 1.0f` with zero hard clipping.
         */
        fun conditionPcmForAsr(
            pcmF32: FloatArray,
            sampleRate: Int = SAMPLE_RATE,
            highPassCutoffHz: Float = HIGH_PASS_CUTOFF_HZ,
            targetRmsDbfs: Float = AGC_TARGET_DBFS,
            maxGain: Float = AGC_MAX_GAIN,
        ): FloatArray {
            val n = pcmF32.size
            if (n == 0) return FloatArray(0)

            val sr = sampleRate.coerceAtLeast(1_000).toDouble()
            val fc = highPassCutoffHz.coerceIn(10f, 400f).toDouble()
            val rc = 1.0 / (2.0 * PI * fc)
            val dt = 1.0 / sr
            val alpha = rc / (rc + dt)

            val out = FloatArray(n)

            // Stage 1: 1st-order high-pass filter initialized at x[0] to prevent DC step transient.
            val firstSample = pcmF32[0].let { if (it.isFinite()) it.toDouble() else 0.0 }
            var prevX = firstSample
            var prevY = 0.0
            for (i in 0 until n) {
                val raw = pcmF32[i]
                val x = if (raw.isFinite()) raw.toDouble() else 0.0
                val y = alpha * (prevY + x - prevX)
                prevX = x
                prevY = y
                out[i] = y.toFloat()
            }

            // Stage 2: Active-speech frame RMS estimation (20 ms frames so leading/trailing silence does not skew AGC).
            val frameLen = (sr * 0.020).toInt().coerceIn(64, max(64, n))
            val frameCount = (n + frameLen - 1) / frameLen
            val frameRms = FloatArray(frameCount)
            var peakFrameRms = 0f
            for (f in 0 until frameCount) {
                val start = f * frameLen
                val end = min(start + frameLen, n)
                var sumSq = 0.0
                for (i in start until end) {
                    val v = out[i].toDouble()
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / (end - start).coerceAtLeast(1)).toFloat()
                frameRms[f] = rms
                if (rms > peakFrameRms) peakFrameRms = rms
            }

            val activeThreshold = max(SILENCE_RMS_FLOOR, peakFrameRms * 0.25f)
            var activeSumSq = 0.0
            var activeFrames = 0
            for (f in 0 until frameCount) {
                val r = frameRms[f]
                if (r >= activeThreshold) {
                    activeSumSq += r.toDouble() * r.toDouble()
                    activeFrames++
                }
            }
            val speechRms = if (activeFrames > 0) {
                sqrt(activeSumSq / activeFrames).toFloat()
            } else {
                peakFrameRms
            }

            val targetRms = 10.0.pow(targetRmsDbfs.toDouble() / 20.0).toFloat()
            val gain = if (speechRms < SILENCE_RMS_FLOOR) {
                1.0f
            } else {
                (targetRms / speechRms).coerceIn(AGC_MIN_GAIN, maxGain.coerceAtLeast(1.0f))
            }

            // Stage 3: Apply gain with C1-continuous soft-knee tanh peak safety ceiling (strictly <= 0.99f <= 1.0f).
            for (i in 0 until n) {
                val scaled = out[i] * gain
                val mag = abs(scaled)
                out[i] = if (mag <= SOFT_LIMIT_KNEE) {
                    scaled
                } else {
                    val excess = (mag - SOFT_LIMIT_KNEE).toDouble() / SOFT_LIMIT_HEADROOM.toDouble()
                    val limited = (SOFT_LIMIT_KNEE + SOFT_LIMIT_HEADROOM * tanh(excess)).toFloat()
                    if (scaled >= 0f) limited else -limited
                }
            }
            return out
        }

        /** PCM16 convenience overload for [conditionPcmForAsr]. */
        fun conditionPcm16ForAsr(pcm16: ShortArray, sampleRate: Int = SAMPLE_RATE): FloatArray =
            conditionPcmForAsr(pcm16ToFloat(pcm16), sampleRate = sampleRate)

        /** Parses a comma-separated ONNX metadata float vector (`neg_mean` or `inv_stddev`, expected length 560). */
        fun parseCmvnVector(raw: String?, expectedLen: Int = LFR_DIM): FloatArray? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
            val parts = trimmed.split(',')
            if (parts.size != expectedLen) return null
            val out = FloatArray(expectedLen)
            for (i in 0 until expectedLen) {
                val v = parts[i].trim().toFloatOrNull() ?: return null
                if (!v.isFinite()) return null
                out[i] = v
            }
            return out
        }

        /** Parses SenseVoice `tokens.txt` (`<token> <id>` per line) into a compact O(1)-lookup array. */
        fun parseTokensTable(content: String, minSize: Int = VOCAB_SIZE): Array<String> {
            val entries = ArrayList<Pair<Int, String>>(minSize)
            var maxId = minSize - 1
            for (rawLine in content.lineSequence()) {
                val line = rawLine.trimEnd('\r', '\n')
                if (line.isBlank()) continue
                val sepIdx = max(line.lastIndexOf(' '), line.lastIndexOf('\t'))
                if (sepIdx <= 0 || sepIdx >= line.length - 1) continue
                val id = line.substring(sepIdx + 1).trim().toIntOrNull() ?: continue
                if (id < 0) continue
                val token = line.substring(0, sepIdx)
                entries.add(id to token)
                if (id > maxId) maxId = id
            }
            val table = Array(maxId + 1) { "" }
            for ((id, token) in entries) {
                table[id] = token
            }
            return table
        }

        /**
         * Supercharge #2 helper: Zero-GC flat [FloatBuffer] argmax scan across `[timeSteps, vocabSize]`
         * in O(1) extra memory (no 3D nested Kotlin array allocations).
         */
        fun argmaxLogitsFlat(
            buffer: FloatBuffer,
            timeSteps: Int,
            vocabSize: Int,
        ): IntArray {
            if (timeSteps <= 0 || vocabSize <= 0) return IntArray(0)
            val startPos = buffer.position()
            val needed = timeSteps.toLong() * vocabSize.toLong()
            if (buffer.remaining().toLong() < needed) return IntArray(0)

            val result = IntArray(timeSteps)
            for (t in 0 until timeSteps) {
                val rowBase = startPos + t * vocabSize
                var bestIdx = BLANK_ID
                var bestVal = Float.NEGATIVE_INFINITY
                for (v in 0 until vocabSize) {
                    val score = buffer.get(rowBase + v)
                    if (score > bestVal) {
                        bestVal = score
                        bestIdx = v
                    }
                }
                result[t] = bestIdx
            }
            return result
        }

        /**
         * Supercharge #3 pure-Kotlin CTC decoder:
         * - Collapses CTC blanks (`blankId = 0`) and consecutive duplicate token IDs (preserving repeated
         *   tokens separated by a blank, e.g. `[A, A, 0, A]` -> `AA`).
         * - Extracts SenseVoice multimodal tags: Language (`<|zh|>`, `<|en|>`, `<|yue|>`, `<|ja|>`, `<|ko|>`),
         *   Emotion (`<|HAPPY|>`, `<|SAD|>`, `<|ANGRY|>`, `<|NEUTRAL|>`, `<|FEARFUL|>`, `<|DISGUSTED|>`, `<|SURPRISED|>`),
         *   and Acoustic Event (`<|Speech|>`, `<|BGM|>`, `<|Laughter|>`, `<|Applause|>`, `<|Crying|>`).
         * - Strips `<|...|>` tags, decodes SentencePiece `▁` (`\u2581`), and runs [SolAsrHotwordCorrector].
         */
        fun decodeTokenIds(
            tokenIds: IntArray,
            vocab: Array<String>,
            blankId: Int = BLANK_ID,
            applyHotwords: Boolean = true,
            customHotwords: Collection<String> = emptyList(),
            inferMs: Long = 0L,
            audioDurationMs: Long = 0L,
        ): SenseVoiceResult {
            var language = ""
            var emotion = ""
            var audioEvent = ""

            val rawBuilder = StringBuilder(tokenIds.size * 2)
            var prevId = -1

            fun consumeSpecialTag(tagContent: String) {
                LANGUAGE_TAGS[tagContent]?.let { lang ->
                    if (language.isEmpty() || language == "nospeech") {
                        language = lang
                    }
                    return
                }
                EMOTION_TAGS[tagContent]?.let { emo ->
                    if (emotion.isEmpty() || emotion == "NEUTRAL") {
                        emotion = emo
                    }
                    return
                }
                EVENT_TAGS[tagContent]?.let { evt ->
                    if (audioEvent.isEmpty() || audioEvent == "Speech") {
                        audioEvent = evt
                    }
                    return
                }
            }

            for (id in tokenIds) {
                if (id == prevId) continue
                prevId = id
                if (id == blankId || id !in vocab.indices) continue
                val tok = vocab[id]
                if (tok.isEmpty() || tok in IGNORED_SPECIAL_TOKENS) continue

                if (tok.startsWith("<|") && tok.endsWith("|>") && tok.length > 4) {
                    consumeSpecialTag(tok.substring(2, tok.length - 2))
                    continue
                }
                rawBuilder.append(tok)
            }

            // Defensively extract & strip any embedded <|...|> tags inside compound tokens.
            val stripped = SPECIAL_TOKEN_REGEX.replace(rawBuilder.toString()) { match ->
                consumeSpecialTag(match.groupValues[1])
                ""
            }

            val decodedRaw = decodeSentencePieceRaw(stripped)
            val finalText = if (applyHotwords) {
                SolAsrHotwordCorrector.correct(decodedRaw, customHotwords = customHotwords)
            } else {
                decodedRaw
            }
            val rtf = if (audioDurationMs > 0L) {
                inferMs.toFloat() / audioDurationMs.toFloat()
            } else {
                0f
            }

            return SenseVoiceResult(
                text = finalText,
                rawText = decodedRaw,
                language = language,
                emotion = emotion,
                audioEvent = audioEvent,
                inferMs = inferMs,
                audioDurationMs = audioDurationMs,
                rtf = rtf,
            )
        }

        fun emptyResult(inferMs: Long = 0L, audioDurationMs: Long = 0L): SenseVoiceResult =
            SenseVoiceResult(
                text = "",
                rawText = "",
                language = "",
                emotion = "",
                audioEvent = "",
                inferMs = inferMs,
                audioDurationMs = audioDurationMs,
                rtf = if (audioDurationMs > 0L) inferMs.toFloat() / audioDurationMs.toFloat() else 0f,
            )

        private fun decodeSentencePieceRaw(raw: String): String {
            if (raw.isBlank()) return ""
            var s = raw
                .replace('\u2581', ' ')
                .replace("\uFFFD", "")
            s = MULTI_SPACE_REGEX.replace(s, " ").trim()
            s = CJK_SPACE_CJK_REGEX.replace(s, "$1")
            return s.trim()
        }

        private fun sanitizeLanguageId(languageId: Int): Int = when (languageId) {
            LANG_AUTO, LANG_ZH, LANG_EN, LANG_YUE, LANG_JA, LANG_KO -> languageId
            else -> LANG_AUTO
        }

        private fun computeAudioDurationMs(sampleCount: Int): Long =
            ((sampleCount.toLong() * 1_000L) / SAMPLE_RATE.toLong()).coerceAtLeast(0L)

        private fun elapsedMs(startNano: Long): Long =
            ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(0L)

        private val sharedSessionLock = Any()
        private val sharedInferLock = Any()
        @Volatile private var sharedLoadedSession: LoadedSession? = null
        private val sharedSessionHolders: MutableSet<SolSenseVoiceOnDeviceEngine> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

        /** Releases the process-wide shared ONNX session immediately (e.g. before model deletion). */
        fun releaseSharedSession() {
            synchronized(sharedSessionLock) {
                sharedSessionHolders.clear()
                synchronized(sharedInferLock) {
                    val active = sharedLoadedSession
                    sharedLoadedSession = null
                    if (active != null) {
                        runCatching { active.session.close() }
                    }
                }
            }
        }

        private fun safeLogI(msg: String) {
            runCatching { Log.i(TAG, msg) }
        }

        private fun safeLogW(msg: String) {
            runCatching { Log.w(TAG, msg) }
        }
    }
}
