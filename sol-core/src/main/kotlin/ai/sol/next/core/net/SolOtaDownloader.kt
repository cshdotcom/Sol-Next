/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sol Next v9.3.0 **Hyper-OTA v2 High-Speed Resumable APK Downloader**:
 *  1. **True Non-Blocking Throughput Mirror Racing (`call.cancel()` + 64 KB Throughput Sample)**:
 *     - Cancels losing HTTP probes IMMEDIATELY on coroutine cancellation.
 *     - Samples real transfer throughput (`bytes=0-65535`, falling back cleanly on small test files)
 *       so a fast-header / throttled proxy NEVER beats a high-speed CDN!
 *  2. **6-Stream Fastest-Winner Parallel Range Chunking + Strict `Content-Range` Verification**:
 *     - Assigns ALL concurrent streams to the **#1 fastest verified mirror**, validates exact
 *       `Content-Range` start/total offsets on every 206 chunk, and fails over cleanly to backup mirrors.
 *  3. **Resumable Single-Stream Range Download + SHA-256 Verification + Corrupted Partial Cleanup**:
 *     - Resumes valid partial `.part` files via `Range: bytes=<offset>-`, handles HTTP 206/200/416,
 *       detects truncated transfers, verifies optional SHA-256 across mirrors, and deletes corrupted partial files.
 *
 * Pure JVM / OkHttp so it is 100% unit-testable with MockWebServer.
 */
object SolOtaDownloader {

    data class DownloadProgress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val percent: Int,
        val speedBytesPerSec: Long,
        val activeStreams: Int,
        val activeMirrorHost: String,
    )

    data class DownloadResult(
        val ok: Boolean,
        val file: File? = null,
        val totalBytes: Long = 0L,
        val mirrorHost: String = "",
        val streamsUsed: Int = 1,
        val elapsedMs: Long = 0L,
        val error: String? = null,
    )

    internal data class MirrorProbe(
        val url: String,
        val host: String,
        val supportsRange: Boolean,
        val totalBytes: Long,
        val probeMs: Long,
        val throughputBps: Long = 0L,
    )

    internal data class ContentRangeBounds(
        val start: Long,
        val end: Long,
        val total: Long,
    )

    private const val BUFFER_BYTES = 256 * 1024
    private const val PROBE_SAMPLE_LAST_BYTE = 65_535 // 64 KB real throughput sample!
    private const val DEFAULT_STREAMS = 6
    private const val DEFAULT_PARALLEL_THRESHOLD = 4L * 1024L * 1024L

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private val SHA256_HEX_RE = Regex("^[0-9a-f]{64}$")

    /**
     * Fail-closed SHA-256 verification: rejects empty, non-64-char, or non-hex digests!
     */
    fun verifyFileSha256(file: File, expectedSha256: String): Boolean {
        val cleanExpected = expectedSha256.trim().lowercase()
        if (!SHA256_HEX_RE.matches(cleanExpected)) return false
        if (!file.isFile) return false
        val actual = runCatching { sha256Hex(file) }.getOrNull().orEmpty()
        return actual.equals(cleanExpected, ignoreCase = true)
    }

    suspend fun downloadAccelerated(
        mirrors: List<String>,
        partFile: File,
        client: OkHttpClient,
        minBytes: Long = 1_000_000L,
        maxStreams: Int = DEFAULT_STREAMS,
        parallelThresholdBytes: Long = DEFAULT_PARALLEL_THRESHOLD,
        allowLocalhostForTest: Boolean = false,
        expectedSha256: String = "",
        resumeExisting: Boolean = true,
        onProgress: (DownloadProgress) -> Unit = {},
    ): DownloadResult = withContext(Dispatchers.IO) {
        val validMirrors = mirrors
            .map { it.trim() }
            .filter { isAllowedUrl(it, allowLocalhostForTest) }
            .distinct()
        if (validMirrors.isEmpty()) {
            return@withContext DownloadResult(ok = false, error = "更新链接非 HTTPS 安全协议，已拦截下载")
        }

        val rawSha = expectedSha256.trim().lowercase()
        if (rawSha.isNotEmpty() && !SHA256_HEX_RE.matches(rawSha)) {
            return@withContext DownloadResult(ok = false, error = "更新包 SHA-256 校验值格式无效，已拒绝下载")
        }
        val cleanSha = rawSha
        val startedMs = System.nanoTime() / 1_000_000L

        // Instant zero-byte resume win if existing partFile already matches expected SHA-256!
        if (resumeExisting && cleanSha.isNotEmpty() && partFile.isFile && partFile.length() >= minBytes) {
            if (verifyFileSha256(partFile, cleanSha)) {
                val len = partFile.length()
                val host = hostOf(validMirrors.first())
                onProgress(DownloadProgress(len, len, 100, 0L, 1, host))
                return@withContext DownloadResult(
                    ok = true,
                    file = partFile,
                    totalBytes = len,
                    mirrorHost = host,
                    streamsUsed = 1,
                    elapsedMs = 1L,
                )
            }
        }

        // Harden HTTP client against HTTPS -> HTTP redirect downgrades!
        val safeClient = client.newBuilder()
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val reqUrl = chain.request().url.toString()
                if (!isAllowedUrl(reqUrl, allowLocalhostForTest)) {
                    throw IOException("Blocked insecure redirect target (HTTPS required): $reqUrl")
                }
                val resp = chain.proceed(chain.request())
                if (resp.isRedirect) {
                    val loc = resp.header("Location")?.trim().orEmpty()
                    val resolved = if (loc.isNotEmpty()) chain.request().url.resolve(loc)?.toString() else null
                    if (resolved != null && !isAllowedUrl(resolved, allowLocalhostForTest)) {
                        resp.close()
                        throw IOException("Blocked HTTPS->HTTP redirect downgrade: $resolved")
                    }
                }
                resp
            }
            .build()

        val probeClient = safeClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()

        // Step 1: Non-blocking throughput race across candidate mirrors!
        val healthyMirrors = raceHealthyMirrors(validMirrors, probeClient, minBytes)
        val primary = healthyMirrors.firstOrNull()
        val orderedFallbackUrls = buildList {
            healthyMirrors.forEach { add(it.url) }
            validMirrors.forEach { if (it !in this) add(it) }
        }
        val probeByUrl = healthyMirrors.associateBy { it.url }

        // If an existing partial file is valid (strictly smaller than known total) and resumeExisting is enabled,
        // prefer resumable single-stream Range resume so we never throw away already-downloaded megabytes!
        val hasResumablePartial = resumeExisting &&
            partFile.isFile &&
            partFile.length() > 0L &&
            (primary == null || (primary.supportsRange && partFile.length() < primary.totalBytes))

        val streamCount = maxStreams.coerceIn(1, 8)
        if (!hasResumablePartial && primary != null && primary.supportsRange && primary.totalBytes >= parallelThresholdBytes && streamCount > 1) {
            val rangeMirrors = healthyMirrors.filter { it.supportsRange && it.totalBytes == primary.totalBytes }
                .map { it.url }
                .ifEmpty { listOf(primary.url) }
            val parallelRes = runCatching {
                downloadParallelRanges(
                    urls = rangeMirrors,
                    totalBytes = primary.totalBytes,
                    partFile = partFile,
                    client = safeClient,
                    streams = streamCount,
                    startedMs = startedMs,
                    onProgress = onProgress,
                )
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                DownloadResult(ok = false, error = err.message ?: "并行下载异常")
            }
            if (parallelRes.ok) {
                if (cleanSha.isEmpty() || verifyFileSha256(partFile, cleanSha)) {
                    return@withContext parallelRes
                }
                // Corrupted download -> wipe partial file and fail over to single-stream verification!
                runCatching { if (partFile.exists()) partFile.delete() }
            } else {
                runCatching { if (partFile.exists()) partFile.delete() }
            }
        }

        // Step 2: Fast 256 KB-buffered resumable single-stream fallback across ordered mirrors
        var lastError = "下载失败"
        var sawCorruption = false
        for (url in orderedFallbackUrls) {
            val expectedTotal = probeByUrl[url]?.totalBytes ?: -1L
            val singleRes = runCatching {
                downloadSingleStream(
                    url = url,
                    partFile = partFile,
                    client = safeClient,
                    minBytes = minBytes,
                    expectedTotalBytes = expectedTotal,
                    resumeExisting = resumeExisting,
                    startedMs = startedMs,
                    onProgress = onProgress,
                )
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                DownloadResult(ok = false, error = err.message ?: "网络异常")
            }
            if (singleRes.ok) {
                if (cleanSha.isEmpty() || verifyFileSha256(partFile, cleanSha)) {
                    return@withContext singleRes
                }
                // Mirror delivered corrupted bytes (bad SHA-256) -> wipe partial file and fail over!
                sawCorruption = true
                runCatching { if (partFile.exists()) partFile.delete() }
                lastError = "更新包 SHA-256 校验失败，已清理损坏文件"
                continue
            }
            lastError = singleRes.error ?: lastError
        }
        // Preserve valid partial `.part` files on transient network interruptions when `resumeExisting == true`
        // so Wi-Fi ↔ 5G handoffs resume instantly from byte N! Always wipe corrupted or 0-byte files.
        runCatching {
            val shouldDelete = sawCorruption || !resumeExisting || partFile.length() <= 0L
            if (partFile.exists() && shouldDelete) {
                partFile.delete()
            }
        }
        DownloadResult(ok = false, error = lastError)
    }

    private data class ProbeOutcome(val probe: MirrorProbe?)

    internal suspend fun raceHealthyMirrors(
        urls: List<String>,
        probeClient: OkHttpClient,
        minBytes: Long,
    ): List<MirrorProbe> = coroutineScope {
        if (urls.size == 1) {
            val probed = try {
                probeSingleMirrorSuspend(urls.first(), probeClient, minBytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            return@coroutineScope listOfNotNull(probed)
        }
        val ch = Channel<ProbeOutcome>(capacity = urls.size)
        val jobs = urls.map { url ->
            launch(Dispatchers.IO) {
                val probed = try {
                    probeSingleMirrorSuspend(url, probeClient, minBytes)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                ch.trySend(ProbeOutcome(probed))
            }
        }
        val healthy = mutableListOf<MirrorProbe>()
        var completed = 0
        // Wait for the fastest healthy mirror plus a tight 260ms grace window; losing HTTP calls are
        // cancelled INSTANTLY via Call.cancel() so dead mirrors NEVER stall coroutineScope!
        val deadlineMs = System.nanoTime() / 1_000_000L + 5_000L
        var graceUntilMs: Long? = null
        while (completed < urls.size) {
            val now = System.nanoTime() / 1_000_000L
            val waitUntil = graceUntilMs?.let { minOf(it, deadlineMs) } ?: deadlineMs
            val rem = waitUntil - now
            if (rem <= 0L) break
            val outcome = kotlinx.coroutines.withTimeoutOrNull(rem) { ch.receive() } ?: break
            completed++
            val probe = outcome.probe
            if (probe != null) {
                healthy += probe
                if (graceUntilMs == null) {
                    graceUntilMs = System.nanoTime() / 1_000_000L + 260L
                }
            }
        }
        jobs.forEach { it.cancel() }
        ch.close()
        // Rank primarily by measured throughput (higher is better), tie-breaking by lowest probeMs!
        healthy.sortedWith(
            compareByDescending<MirrorProbe> { it.throughputBps }
                .thenBy { it.probeMs },
        )
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { runCatching { response.close() } }
                        } else {
                            runCatching { response.close() }
                        }
                    }
                },
            )
        }

    private suspend fun probeSingleMirrorSuspend(
        url: String,
        probeClient: OkHttpClient,
        minBytes: Long,
    ): MirrorProbe? {
        val t0 = System.nanoTime()
        val sampleEnd = if (minBytes <= 1024L) 0 else PROBE_SAMPLE_LAST_BYTE
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=0-$sampleEnd")
            .header("Accept-Encoding", "identity")
            .build()
        executeCancellable(probeClient, req).use { resp ->
            val code = resp.code
            if (code != 206 && code != 200) return null
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("text/html") || contentType.contains("application/json")) return null
            val total = when (code) {
                206 -> parseContentRangeTotal(resp.header("Content-Range"))
                else -> resp.body?.contentLength() ?: -1L
            }
            if (total < minBytes) return null
            // Read up to 64 KB of body so we measure REAL throughput (not just 1-byte header TTFB!)
            var sampledBytes = 0L
            val body = resp.body
            if (body != null && code == 206) {
                val buf = ByteArray(16 * 1024)
                body.byteStream().use { inp ->
                    while (sampledBytes < 65_536L) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        sampledBytes += n
                    }
                }
            }
            val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1_000_000L)
            val probeMs = (elapsedNs / 1_000_000L).coerceAtLeast(1L)
            val throughputBps = if (sampledBytes >= 4_096L) {
                (sampledBytes * 1_000_000_000L) / elapsedNs
            } else {
                // Fallback score when server returned 200 or 1-byte test probe: inverse latency
                (1_000_000L / probeMs).coerceAtLeast(1L)
            }
            val supportsRange = code == 206 ||
                resp.header("Accept-Ranges").orEmpty().equals("bytes", ignoreCase = true)
            return MirrorProbe(
                url = url,
                host = hostOf(url),
                supportsRange = supportsRange,
                totalBytes = total,
                probeMs = probeMs,
                throughputBps = throughputBps,
            )
        }
    }

    private suspend fun downloadParallelRanges(
        urls: List<String>,
        totalBytes: Long,
        partFile: File,
        client: OkHttpClient,
        streams: Int,
        startedMs: Long,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadResult = coroutineScope {
        partFile.parentFile?.mkdirs()
        if (partFile.exists()) partFile.delete()
        RandomAccessFile(partFile, "rw").use { raf ->
            raf.setLength(totalBytes)
        }

        val ranges = splitByteRanges(totalBytes, streams)
        val totalDownloaded = AtomicLong(0L)
        val lastReportMs = AtomicLong(0L)
        val lastReportBytes = AtomicLong(0L)
        val speedSmooth = AtomicLong(0L)
        val primaryHost = hostOf(urls.first())

        fun emitProgress(force: Boolean = false) {
            val now = System.nanoTime() / 1_000_000L
            val prevMs = lastReportMs.get()
            if (!force && now - prevMs < 200L) return
            if (!force && !lastReportMs.compareAndSet(prevMs, now)) return
            if (force) lastReportMs.set(now)
            val done = totalDownloaded.get().coerceAtMost(totalBytes)
            val prevBytes = lastReportBytes.getAndSet(done)
            val dtMs = (now - if (prevMs == 0L) startedMs else prevMs).coerceAtLeast(1L)
            val instantBps = ((done - prevBytes).coerceAtLeast(0L) * 1000L) / dtMs
            val prevSmooth = speedSmooth.get()
            val smoothBps = if (prevSmooth <= 0L) instantBps else (prevSmooth * 3L + instantBps * 2L) / 5L
            speedSmooth.set(smoothBps)
            val pct = ((done * 100L) / totalBytes).toInt().coerceIn(0, 100)
            onProgress(
                DownloadProgress(
                    downloadedBytes = done,
                    totalBytes = totalBytes,
                    percent = pct,
                    speedBytesPerSec = smoothBps,
                    activeStreams = ranges.size,
                    activeMirrorHost = primaryHost,
                ),
            )
        }

        // Tight 25s per-chunk read timeout so stalled 4G/5G NAT sockets fail over swiftly to backup mirrors!
        val chunkClient = client.newBuilder()
            .readTimeout(25, TimeUnit.SECONDS)
            .build()

        // ZERO-STRAGGLER SCHEDULING: ALL streams start on urls[0] (the #1 throughput winner!).
        // Secondary mirrors are ONLY engaged if a chunk errors/stalls, eliminating slow-proxy stalls!
        val chunkJobs = ranges.map { (rangeStart, rangeEnd) ->
            async(Dispatchers.IO) {
                downloadChunkWithRetry(
                    urls = urls,
                    preferredMirrorIdx = 0,
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    totalBytes = totalBytes,
                    partFile = partFile,
                    client = chunkClient,
                    totalDownloaded = totalDownloaded,
                    onTick = { emitProgress(force = false) },
                )
            }
        }
        chunkJobs.awaitAll()
        emitProgress(force = true)

        if (partFile.length() != totalBytes || totalDownloaded.get() != totalBytes) {
            return@coroutineScope DownloadResult(ok = false, error = "分片下载不完整")
        }
        val elapsedMs = ((System.nanoTime() / 1_000_000L) - startedMs).coerceAtLeast(1L)
        DownloadResult(
            ok = true,
            file = partFile,
            totalBytes = totalBytes,
            mirrorHost = primaryHost,
            streamsUsed = ranges.size,
            elapsedMs = elapsedMs,
        )
    }

    private suspend fun downloadChunkWithRetry(
        urls: List<String>,
        preferredMirrorIdx: Int,
        rangeStart: Long,
        rangeEnd: Long,
        totalBytes: Long,
        partFile: File,
        client: OkHttpClient,
        totalDownloaded: AtomicLong,
        onTick: () -> Unit,
    ) {
        val expectedLen = (rangeEnd - rangeStart) + 1L
        var written = 0L
        var lastError: Throwable? = null
        val maxAttempts = (urls.size * 2).coerceIn(3, 6)
        for (attempt in 0 until maxAttempts) {
            val url = urls[(preferredMirrorIdx + attempt) % urls.size]
            val curStart = rangeStart + written
            if (curStart > rangeEnd) return
            try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Range", "bytes=$curStart-$rangeEnd")
                    .header("Accept-Encoding", "identity")
                    .build()
                executeCancellable(client, req).use { resp ->
                    if (resp.code != 206) {
                        throw IllegalStateException("Mirror returned HTTP ${resp.code} for byte range")
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("text/html") || contentType.contains("application/json")) {
                        throw IllegalStateException("Mirror returned non-APK content-type: $contentType")
                    }
                    val bounds = parseContentRangeBounds(resp.header("Content-Range"))
                    if (bounds == null || bounds.start != curStart || bounds.total != totalBytes) {
                        throw IllegalStateException("Missing or mismatched Content-Range (${bounds?.start}/${bounds?.total} vs expected $curStart/$totalBytes)")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty chunk body")
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(curStart)
                        val buf = ByteArray(BUFFER_BYTES)
                        body.byteStream().use { input ->
                            while (written < expectedLen) {
                                val maxRead = minOf(buf.size.toLong(), expectedLen - written).toInt()
                                val n = input.read(buf, 0, maxRead)
                                if (n <= 0) break
                                raf.write(buf, 0, n)
                                written += n
                                totalDownloaded.addAndGet(n.toLong())
                                onTick()
                            }
                        }
                    }
                }
                if (written == expectedLen) return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException(lastError?.message ?: "分片下载失败 ($written/$expectedLen)")
    }

    private suspend fun downloadSingleStream(
        url: String,
        partFile: File,
        client: OkHttpClient,
        minBytes: Long,
        expectedTotalBytes: Long = -1L,
        resumeExisting: Boolean = true,
        startedMs: Long,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadResult {
        partFile.parentFile?.mkdirs()
        if (!resumeExisting && partFile.exists()) {
            partFile.delete()
        }
        val host = hostOf(url)
        var lastEmitMs = startedMs
        var lastEmitBytes = if (resumeExisting && partFile.isFile) partFile.length() else 0L
        var smoothBps = 0L

        // Up to 3 attempts on the same mirror so a mid-transfer socket drop cleanly resumes via Range!
        for (attempt in 0 until 3) {
            var existingLen = if (resumeExisting && partFile.isFile) partFile.length() else 0L
            if (expectedTotalBytes > 0L && existingLen > expectedTotalBytes) {
                // Corrupted oversized partial file -> wipe and restart cleanly from byte 0
                partFile.delete()
                existingLen = 0L
            }
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("Accept-Encoding", "identity")
            if (existingLen > 0L) {
                reqBuilder.header("Range", "bytes=$existingLen-")
            }
            try {
                executeCancellable(client, reqBuilder.build()).use { resp ->
                    if (resp.code == 416) {
                        // Partial file offset invalid/corrupted -> wipe and restart cleanly from byte 0
                        runCatching { if (partFile.exists()) partFile.delete() }
                        if (existingLen > 0L) return@use // continue loop from byte 0
                        return DownloadResult(ok = false, error = "HTTP 416 Range 无效")
                    }
                    if (!resp.isSuccessful) {
                        return DownloadResult(ok = false, error = "HTTP ${resp.code}")
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("text/html") || contentType.contains("application/json")) {
                        runCatching { if (partFile.exists()) partFile.delete() }
                        return DownloadResult(ok = false, error = "镜像返回异常页面")
                    }
                    val body = resp.body ?: return DownloadResult(ok = false, error = "空响应体")

                    val isPartialResume: Boolean
                    val targetTotal: Long
                    if (resp.code == 206) {
                        val bounds = parseContentRangeBounds(resp.header("Content-Range"))
                        if (existingLen > 0L) {
                            if (bounds != null && bounds.start == existingLen && (expectedTotalBytes <= 0L || bounds.total == expectedTotalBytes)) {
                                isPartialResume = true
                                targetTotal = bounds.total
                            } else {
                                // Server returned missing/mismatched Content-Range -> wipe corrupt partial and restart from 0
                                runCatching { if (partFile.exists()) partFile.delete() }
                                if (attempt < 2) return@use
                                return DownloadResult(ok = false, error = "HTTP 206 Content-Range 缺失或异常")
                            }
                        } else {
                            if (bounds == null || bounds.start != 0L || (expectedTotalBytes > 0L && bounds.total != expectedTotalBytes)) {
                                return DownloadResult(ok = false, error = "HTTP 206 Content-Range 缺失或偏移异常")
                            }
                            isPartialResume = false
                            targetTotal = bounds.total
                        }
                    } else if (resp.code == 200) {
                        isPartialResume = false
                        val cl = body.contentLength()
                        targetTotal = if (cl > 0L) cl else expectedTotalBytes
                    } else {
                        return DownloadResult(ok = false, error = "HTTP ${resp.code}")
                    }

                    var copied = if (isPartialResume) existingLen else 0L
                    val beforeLen = copied
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, isPartialResume).use { fos ->
                            val buf = ByteArray(BUFFER_BYTES)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                                copied += n
                                val now = System.nanoTime() / 1_000_000L
                                if (now - lastEmitMs >= 200L || (targetTotal > 0L && copied >= targetTotal)) {
                                    val dt = (now - lastEmitMs).coerceAtLeast(1L)
                                    val bps = ((copied - lastEmitBytes).coerceAtLeast(0L) * 1000L) / dt
                                    smoothBps = if (smoothBps <= 0L) bps else (smoothBps * 3L + bps * 2L) / 5L
                                    lastEmitMs = now
                                    lastEmitBytes = copied
                                    val pct = if (targetTotal > 0L) ((copied * 100L) / targetTotal).toInt().coerceIn(0, 100) else 0
                                    onProgress(
                                        DownloadProgress(
                                            downloadedBytes = copied,
                                            totalBytes = targetTotal.coerceAtLeast(0L),
                                            percent = pct,
                                            speedBytesPerSec = smoothBps,
                                            activeStreams = 1,
                                            activeMirrorHost = host,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    if (targetTotal > 0L && copied < targetTotal) {
                        // Premature EOF / truncated transfer: retry via Range resume if we made progress!
                        if (copied > beforeLen && attempt < 2) {
                            return@use
                        }
                        runCatching { if (partFile.exists()) partFile.delete() }
                        return DownloadResult(ok = false, error = "更新包下载不完整 ($copied/$targetTotal)")
                    }
                    if (copied < minBytes) {
                        runCatching { if (partFile.exists()) partFile.delete() }
                        return DownloadResult(ok = false, error = "更新包体积异常")
                    }
                    val elapsedMs = ((System.nanoTime() / 1_000_000L) - startedMs).coerceAtLeast(1L)
                    return DownloadResult(
                        ok = true,
                        file = partFile,
                        totalBytes = copied,
                        mirrorHost = host,
                        streamsUsed = 1,
                        elapsedMs = elapsedMs,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                // If we already wrote partial bytes and can still resume, retry once more before failing over
                val curLen = if (partFile.isFile) partFile.length() else 0L
                if (resumeExisting && curLen > existingLen && attempt < 2) {
                    continue
                }
                return DownloadResult(ok = false, error = io.message ?: "网络中断")
            }
        }
        return DownloadResult(ok = false, error = "单流断点续传未完成")
    }

    internal fun splitByteRanges(totalBytes: Long, streams: Int): List<Pair<Long, Long>> {
        if (totalBytes <= 0L) return emptyList()
        val n = streams.coerceIn(1, 8).coerceAtMost(totalBytes.toInt().coerceAtLeast(1))
        val chunkSize = totalBytes / n
        val ranges = ArrayList<Pair<Long, Long>>(n)
        var start = 0L
        for (i in 0 until n) {
            val end = if (i == n - 1) totalBytes - 1L else (start + chunkSize - 1L)
            ranges += start to end
            start = end + 1L
        }
        return ranges
    }

    internal fun parseContentRangeBounds(header: String?): ContentRangeBounds? {
        if (header.isNullOrBlank()) return null
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE).find(header.trim()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: return null
        if (start < 0L || end < start || total <= end) return null
        return ContentRangeBounds(start = start, end = end, total = total)
    }

    internal fun parseContentRangeTotal(header: String?): Long =
        parseContentRangeBounds(header)?.total ?: -1L

    private fun isAllowedUrl(url: String, allowLocalhostForTest: Boolean): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        if (parsed.scheme.equals("https", ignoreCase = true)) return true
        if (allowLocalhostForTest && parsed.scheme.equals("http", ignoreCase = true)) {
            val host = parsed.host.trim().removePrefix("[").removeSuffix("]").lowercase()
            return host == "localhost" || host == "127.0.0.1" || host == "::1"
        }
        return false
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault("")
}
