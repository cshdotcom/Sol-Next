/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Unified cross-process atomic lockfile coordinator shared between Kotlin and TypeScript
 * (`mobile-config.ts` / `mobile-transport.ts`).
 *
 * Protocol on sibling `.<filename>.sollock`:
 *  - Created atomically via `CREATE_NEW | WRITE` (POSIX `O_CREAT | O_EXCL`, rejecting symlinks).
 *  - Payload (UTF-8):
 *    ```
 *    pid=<pid>
 *    ts=<epochMs>
 *    token=<randomUuid>
 *    ```
 *  - Retry with bounded backoff (15..80ms, up to 5s total).
 *  - Live-lock mtime heartbeat every 5s while held; never reaps a lock owned by a live PID
 *    regardless of age. Reaps only a confirmed dead PID after 250ms grace, or an empty/corrupt
 *    lockfile (no valid PID) after 15s stale threshold.
 *  - Token- and fileKey-verified unlink in `finally` so no leftover lockfile remains on disk.
 */
object SolTomlFileLock {
    internal const val DEFAULT_LOCK_TIMEOUT_MS = 5_000L
    internal const val STALE_LOCK_MS = 15_000L
    internal const val DEAD_PID_GRACE_MS = 250L
    private const val BACKOFF_INITIAL_MS = 15L
    private const val BACKOFF_MAX_MS = 80L
    private const val HEARTBEAT_INTERVAL_MS = 5_000L
    private const val MAX_LOCK_PREFIX_BYTES = 4_096
    private val LEGACY_LOCK_LINE_REGEX = Regex("^(\\d+):(\\d+):([^\\r\\n]+)$")

    internal data class LockMetadata(
        val pid: Long,
        val ts: Long,
        val token: String,
    )

    private data class LockHandle(
        val lockPath: Path,
        val token: String,
        val fileKey: Any?,
    )

    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val heartbeatExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "SolTomlLockHeartbeat").apply { isDaemon = true }
        }
    }

    fun <T> withLock(file: File, block: () -> T): T =
        withLock(file = file, timeoutMs = DEFAULT_LOCK_TIMEOUT_MS, block = block)

    internal fun <T> withLock(file: File, timeoutMs: Long = DEFAULT_LOCK_TIMEOUT_MS, block: () -> T): T {
        val absFile = file.absoluteFile
        val rawParent = absFile.parentFile ?: File(".")
        if (!rawParent.exists()) {
            rawParent.mkdirs()
        }
        val canonicalParent = runCatching { rawParent.canonicalFile }.getOrElse { rawParent.absoluteFile }
        val canonicalTarget = File(canonicalParent, absFile.name)
        val key = canonicalTarget.path
        val lock = locks.computeIfAbsent(key) { ReentrantLock() }
        return lock.withLock {
            // Reentrant calls on the same thread already hold the cross-process lockfile from the outer frame.
            if (lock.holdCount > 1) {
                return@withLock block()
            }
            val lockPath = File(canonicalParent, ".${canonicalTarget.name}.sollock").toPath()
            val handle = acquireCrossProcessLock(lockPath, timeoutMs.coerceAtLeast(1L))
            val releaseGuard = Any()
            var released = false
            val heartbeat: ScheduledFuture<*>? = runCatching {
                heartbeatExecutor.scheduleWithFixedDelay(
                    {
                        synchronized(releaseGuard) {
                            if (!released) {
                                refreshHeartbeatLocked(handle)
                            }
                        }
                    },
                    HEARTBEAT_INTERVAL_MS,
                    HEARTBEAT_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
            try {
                block()
            } finally {
                heartbeat?.cancel(false)
                synchronized(releaseGuard) {
                    released = true
                    releaseCrossProcessLock(handle)
                }
            }
        }
    }

    private fun acquireCrossProcessLock(lockPath: Path, timeoutMs: Long): LockHandle {
        val deadline = System.currentTimeMillis() + timeoutMs
        var backoffMs = BACKOFF_INITIAL_MS
        while (true) {
            val acquired = tryAcquireOnce(lockPath)
            if (acquired != null) return acquired
            if (tryCleanupStaleLock(lockPath)) continue
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) {
                throw IllegalStateException("TOML lock timeout: $lockPath")
            }
            try {
                Thread.sleep(minOf(backoffMs, remaining))
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("TOML lock interrupted: $lockPath", ie)
            }
            backoffMs = minOf(backoffMs * 2L, BACKOFF_MAX_MS)
        }
    }

    private fun tryAcquireOnce(lockPath: Path): LockHandle? {
        if (Files.isSymbolicLink(lockPath)) {
            throw IllegalStateException("Invalid lock file (symlink): $lockPath")
        }
        val token = UUID.randomUUID().toString()
        val payload = "pid=${currentPid()}\nts=${System.currentTimeMillis()}\ntoken=$token\n"
            .toByteArray(Charsets.UTF_8)
        val channel = try {
            Files.newByteChannel(
                lockPath,
                EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
            )
        } catch (_: FileAlreadyExistsException) {
            return null
        }
        try {
            channel.use { ch ->
                val buf = ByteBuffer.wrap(payload)
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(lockPath) }
            throw t
        }
        val attrs = runCatching {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        return LockHandle(
            lockPath = lockPath,
            token = token,
            fileKey = attrs?.fileKey(),
        )
    }

    private fun tryCleanupStaleLock(lockPath: Path): Boolean {
        val attrs = try {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return true
        }
        if (attrs.isSymbolicLink || !attrs.isRegularFile) {
            throw IllegalStateException("Invalid lock file: $lockPath")
        }
        val expectedKey = attrs.fileKey() ?: return false
        val mtimeMs = attrs.lastModifiedTime().toMillis()
        val ageMs = System.currentTimeMillis() - mtimeMs
        if (ageMs < DEAD_PID_GRACE_MS) {
            return false
        }
        // Always read and parse a bounded raw-byte prefix of the lockfile payload BEFORE deciding whether to reap,
        // even for oversized lockfiles (> 512 bytes).
        val initialBytes = readRegularLockBytes(lockPath, expectedKey) ?: return false
        val meta = parseLockMetadata(String(initialBytes, Charsets.UTF_8))
        val shouldReap = if (meta.pid > 0L) {
            // Never reap a lock owned by a live PID (including EPERM), regardless of age or file size.
            !isProcessAlive(meta.pid)
        } else {
            // Empty, corrupt, or unparseable payload (no valid PID): reap only once aged >= STALE_LOCK_MS.
            ageMs >= STALE_LOCK_MS
        }
        if (!shouldReap) {
            return false
        }
        return deleteIfUnchanged(lockPath, attrs, initialBytes, meta)
    }

    internal fun deleteIfUnchanged(
        lockPath: Path,
        expected: BasicFileAttributes,
        initialBytes: ByteArray,
        expectedMeta: LockMetadata,
    ): Boolean {
        val expectedKey = expected.fileKey()
        val recheck = try {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return true
        }
        if (recheck.isSymbolicLink || !recheck.isRegularFile) {
            throw IllegalStateException("Invalid lock file: $lockPath")
        }
        if (expectedKey == null ||
            recheck.fileKey() != expectedKey ||
            recheck.lastModifiedTime() != expected.lastModifiedTime() ||
            recheck.size() != expected.size()
        ) {
            return false
        }
        val recheckBytes = readRegularLockBytes(lockPath, expectedKey) ?: return false
        if (!recheckBytes.contentEquals(initialBytes)) {
            return false
        }
        val recheckMeta = parseLockMetadata(String(recheckBytes, Charsets.UTF_8))
        if (recheckMeta.pid != expectedMeta.pid ||
            recheckMeta.ts != expectedMeta.ts ||
            recheckMeta.token != expectedMeta.token
        ) {
            return false
        }
        val finalAttrs = try {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return true
        }
        if (finalAttrs.isSymbolicLink || !finalAttrs.isRegularFile) {
            throw IllegalStateException("Invalid lock file: $lockPath")
        }
        if (finalAttrs.fileKey() == expectedKey &&
            finalAttrs.lastModifiedTime() == expected.lastModifiedTime() &&
            finalAttrs.size() == expected.size()
        ) {
            return runCatching { Files.deleteIfExists(lockPath) }.getOrDefault(false)
        }
        return false
    }

    internal fun readRegularLockBytes(lockPath: Path, expectedFileKey: Any?): ByteArray? = runCatching {
        val before = Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (before.isSymbolicLink || !before.isRegularFile) {
            return@runCatching null
        }
        val key = before.fileKey() ?: return@runCatching null
        if (expectedFileKey != null && key != expectedFileKey) {
            return@runCatching null
        }
        val bytes = FileChannel.open(lockPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
            val fileSize = ch.size()
            val targetLen = if (fileSize > 0L) {
                minOf(fileSize, MAX_LOCK_PREFIX_BYTES.toLong()).toInt()
            } else {
                MAX_LOCK_PREFIX_BYTES
            }
            val buf = ByteBuffer.allocate(targetLen)
            while (buf.hasRemaining()) {
                val n = ch.read(buf)
                if (n <= 0) break
            }
            val readLen = buf.position()
            if (readLen == buf.capacity()) buf.array() else buf.array().copyOf(readLen)
        }
        val after = Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (after.isSymbolicLink || !after.isRegularFile) return@runCatching null
        val afterKey = after.fileKey() ?: return@runCatching null
        if (afterKey != key) return@runCatching null
        if (expectedFileKey != null && afterKey != expectedFileKey) return@runCatching null
        bytes
    }.getOrNull()

    private fun verifyOwnership(handle: LockHandle): Boolean {
        val expectedKey = handle.fileKey ?: return false
        val rawBytes = readRegularLockBytes(handle.lockPath, expectedKey) ?: return false
        return parseLockMetadata(String(rawBytes, Charsets.UTF_8)).token == handle.token
    }

    private fun refreshHeartbeatLocked(handle: LockHandle) {
        runCatching {
            if (verifyOwnership(handle)) {
                Files.setLastModifiedTime(handle.lockPath, FileTime.fromMillis(System.currentTimeMillis()))
            }
        }
    }

    private fun releaseCrossProcessLock(handle: LockHandle) {
        runCatching {
            val expectedKey = handle.fileKey ?: return
            if (!verifyOwnership(handle)) return
            val attrs = Files.readAttributes(handle.lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isSymbolicLink && attrs.isRegularFile && attrs.fileKey() == expectedKey) {
                Files.deleteIfExists(handle.lockPath)
            }
        }
    }

    internal fun parseLockMetadata(raw: String): LockMetadata {
        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isNotEmpty()) {
            val legacy = LEGACY_LOCK_LINE_REGEX.matchEntire(lines.first())
            if (legacy != null) {
                val legacyPid = legacy.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: 0L
                if (legacyPid > 0L) {
                    val legacyTs = legacy.groupValues[2].toLongOrNull()?.takeIf { it > 0L } ?: 0L
                    val legacyToken = legacy.groupValues[3].trim()
                    return LockMetadata(pid = legacyPid, ts = legacyTs, token = legacyToken)
                }
            }
        }
        var pid = 0L
        var ts = 0L
        var token = ""
        for (line in lines) {
            when {
                line.startsWith("pid=") -> {
                    if (pid == 0L) {
                        pid = line.removePrefix("pid=").trim().toLongOrNull()?.takeIf { it > 0L } ?: 0L
                    }
                }
                line.startsWith("ts=") -> {
                    if (ts == 0L) {
                        ts = line.removePrefix("ts=").trim().toLongOrNull()?.takeIf { it > 0L } ?: 0L
                    }
                }
                line.startsWith("token=") -> {
                    if (token.isEmpty()) {
                        token = line.removePrefix("token=").trim()
                    }
                }
            }
        }
        return LockMetadata(pid = pid, ts = ts, token = token)
    }

    internal fun currentPid(): Long {
        val androidPid = runCatching { android.os.Process.myPid().toLong() }.getOrDefault(0L)
        if (androidPid > 0L) return androidPid
        val handlePid = runCatching {
            val cls = Class.forName("java.lang.ProcessHandle")
            val current = cls.getMethod("current").invoke(null)
            (cls.getMethod("pid").invoke(current) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
        if (handlePid > 0L) return handlePid
        return runCatching {
            val mf = Class.forName("java.lang.management.ManagementFactory")
            val mx = mf.getMethod("getRuntimeMXBean").invoke(null)
            val name = mx.javaClass.getMethod("getName").invoke(mx) as? String
            name?.substringBefore('@')?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    internal fun isProcessAlive(pid: Long): Boolean = pid > 0L && !isProcessDefinitelyDead(pid)

    internal fun isProcessDefinitelyDead(pid: Long): Boolean {
        if (pid <= 0L) return false
        val selfPid = currentPid()
        if (selfPid > 0L && pid == selfPid) return false

        // 1. Prefer Java 9+ ProcessHandle via reflection (JVM unit tests on macOS/Linux & newer runtimes).
        val handleCls = runCatching { Class.forName("java.lang.ProcessHandle") }.getOrNull()
        if (handleCls != null) {
            val opt = runCatching {
                handleCls.getMethod("of", Long::class.javaPrimitiveType).invoke(null, pid) as? java.util.Optional<*>
            }.getOrNull()
            if (opt != null) {
                if (opt.isEmpty) return true
                val handle = opt.get()
                val alive = runCatching {
                    handleCls.getMethod("isAlive").invoke(handle) as? Boolean
                }.getOrNull()
                if (alive != null) return !alive
            }
        }

        // 2. On Android ART (API 29+), query POSIX kill(pid, 0) via android.system.Os.
        val runningOnAndroid = runCatching { android.os.Process.myPid() > 0 }.getOrDefault(false)
        if (runningOnAndroid && pid <= Int.MAX_VALUE.toLong()) {
            return try {
                android.system.Os.kill(pid.toInt(), 0)
                false
            } catch (err: android.system.ErrnoException) {
                err.errno == android.system.OsConstants.ESRCH
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }
}
