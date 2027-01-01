// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.kernel

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.kernel.MobileExitPolicy.Cause
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

/** No network sink. All operations share one FIFO so clear also covers queued records. */
object MobileDiagnostics {
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mobile-diagnostics").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(io + SupervisorJob())
    private val started = AtomicBoolean()
    private val pending = AtomicInteger()
    private val journal = DiagnosticJournal()

    internal fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            delay(30_000)
            while (isActive) {
                safely(Unit) { journal.prune(app.noBackupFilesDir, app.cacheDir, System.currentTimeMillis()) }
                delay(6 * 60 * 60_000L)
            }
        }
    }

    fun record(context: Context, owner: String?, code: String, status: Int = 0, attempt: Int = 0) {
        enqueue(context, owner, code, status, attempt, null)
    }

    internal fun exit(context: Context, owner: String?, cause: Cause) {
        if (cause in DiagnosticJournal.abnormal) enqueue(context, owner, "app_exit", 0, 0, cause)
    }

    private fun enqueue(context: Context, owner: String?, code: String, status: Int, attempt: Int, cause: Cause?) {
        if (code.length > 24 || (owner?.length ?: 0) > 512) return
        val item = DiagnosticJournal.event(System.currentTimeMillis(), BuildConfig.VERSION_CODE,
            Build.VERSION.SDK_INT, code, status, attempt, cause) ?: return
        val app = context.applicationContext
        if (pending.incrementAndGet() > 64) {
            pending.decrementAndGet()
            return
        }
        scope.launch {
            try {
                safely(Unit) { journal.add(app.noBackupFilesDir, owner, item) }
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    suspend fun preview(context: Context, owner: String?): String = withContext(io) {
        safely("") {
            val app = context.applicationContext
            if (!current(app, owner)) return@safely ""
            journal.preview(app.noBackupFilesDir, owner, System.currentTimeMillis())
        }
    }

    suspend fun share(context: Context, owner: String?, preview: String): Intent? = withContext(io) {
        safely<Intent?>(null) {
            val app = context.applicationContext
            if (!current(app, owner)) return@safely null
            val file = journal.export(app.cacheDir, owner, preview, System.currentTimeMillis()) ?: return@safely null
            val uri = FileProvider.getUriForFile(app, app.packageName + ".updatefiles", file)
            if (!current(app, owner)) {
                file.delete()
                return@safely null
            }
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                clipData = ClipData.newRawUri("Codex Go", uri)
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, preview)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    suspend fun clear(context: Context, owner: String?) = withContext(io) {
        val app = context.applicationContext
        if (current(app, owner)) journal.clear(app.noBackupFilesDir, app.cacheDir, owner)
    }

    private fun current(app: Context, owner: String?): Boolean =
        (owner?.length ?: 0) <= 512 && (app !is SolNextApp || app.auth.account.value?.uid.orEmpty() == owner.orEmpty())

    private inline fun <T> safely(fallback: T, action: () -> T): T =
        try { action() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { fallback }
}

/** Only canonical, locally generated fields can leave the private directory. Disk input is untrusted. */
internal class DiagnosticJournal {
    companion object {
        private const val DAY = 86_400_000L
        private const val MAX_ROWS = 80
        private const val MAX_SIZE = 16_384
        private val codes = setOf("chat_interrupted", "chat_timeout", "chat_http", "chat_error", "model_http",
            "chat_refused", "chat_quota", "chat_rate_limit", "chat_auth", "chat_model", "chat_size",
            "chat_region", "chat_policy", "chat_channel",
            "model_network", "browser_error", "screen_error", "runtime_error", "voice_error", "app_exit", "retry", "recovered")
        val abnormal = setOf(Cause.JAVA_CRASH, Cause.NATIVE_CRASH, Cause.NOT_RESPONDING, Cause.LOW_MEMORY, Cause.MEMORY_LIMIT)

        fun event(at: Long, build: Int, sdk: Int, code: String, status: Int = 0, attempt: Int = 0,
                  cause: Cause? = null, count: Int = 1): Entry? {
            if (code !in codes || build <= 0 || sdk !in 1..100 || at <= 0 || count !in 1..9999) return null
            if (cause != null && (code != "app_exit" || cause !in abnormal)) return null
            return Entry(at, build, sdk, code, status.takeIf { it in 100..599 } ?: 0,
                attempt.takeIf { it in 1..99 } ?: 0, cause, count)
        }

        private fun digest(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

        private fun bucket(owner: String?) = digest(if (owner.isNullOrEmpty()) "guest" else "account:$owner")
        private val exportName = Regex("([a-f0-9-]{36})-([a-f0-9]{16})[.]txt")
    }

    internal data class Entry(val at: Long, val build: Int, val sdk: Int, val code: String, val status: Int,
                              val attempt: Int, val cause: Cause?, val count: Int) {
        fun line() = "$at $build $sdk $code $status $attempt ${cause?.name ?: "-"} $count"
    }

    private data class Snapshot(val bucket: String, val at: Long, val text: String)
    private var snapshot: Snapshot? = null

    private fun parse(line: String, now: Long): Entry? {
        val p = line.split(' ')
        if (p.size != 8) return null
        val entry = event(p[0].toLongOrNull() ?: return null, p[1].toIntOrNull() ?: return null,
            p[2].toIntOrNull() ?: return null, p[3], p[4].toIntOrNull() ?: return null,
            p[5].toIntOrNull() ?: return null, abnormal.find { it.name == p[6] }, p[7].toIntOrNull() ?: return null)
        return entry?.takeIf { it.line() == line && now - it.at in 0 until 7 * DAY }
    }

    private fun child(root: File, name: String): File = File(root, name).also {
        if (!it.mkdir()) check(Files.isDirectory(it.toPath(), NOFOLLOW_LINKS))
    }
    private fun files(root: File) = child(root, "mobile-diagnostics")
    private fun exports(cache: File) = files(child(cache, "exports"))
    private fun load(file: File, now: Long): List<Entry> {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > MAX_SIZE) return emptyList()
        return file.readLines().mapNotNull { parse(it, now) }.takeLast(MAX_ROWS)
    }

    private fun save(file: File, entries: List<Entry>) {
        if (entries.isEmpty()) {
            Files.deleteIfExists(file.toPath())
            return
        }
        val tmp = File.createTempFile("write", ".tmp", file.parentFile)
        try {
            tmp.writeText(entries.joinToString("\n") { it.line() })
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    fun add(root: File, owner: String?, item: Entry) {
        if (parse(item.line(), item.at) != item) return
        val file = File(files(root), bucket(owner))
        val rows = load(file, item.at).toMutableList()
        val index = rows.indexOfLast { item.at - it.at in 0..30_000 &&
            item.copy(at = it.at, count = it.count) == it }
        rows += if (index < 0) item else item.copy(count = (rows.removeAt(index).count + 1).coerceAtMost(9999))
        save(file, rows.takeLast(MAX_ROWS))
    }

    fun preview(root: File, owner: String?, now: Long): String {
        val id = bucket(owner)
        val rows = load(File(files(root), id), now)
        snapshot = null
        if (rows.isEmpty()) return ""
        val body = rows.asReversed().joinToString("\n", "Codex Go · UTC\n") {
            "${Instant.ofEpochMilli(it.at)} build=${it.build} sdk=${it.sdk} ${it.code}" +
                (if (it.status != 0) " http=${it.status}" else "") +
                (if (it.attempt != 0) " attempt=${it.attempt}" else "") +
                (it.cause?.let { cause -> " cause=${cause.name}" } ?: "") + " count=${it.count}"
        }
        check(body.toByteArray().size <= MAX_SIZE)
        snapshot = Snapshot(id, now, body)
        return body
    }

    fun export(cache: File, owner: String?, preview: String, now: Long): File? {
        val snap = snapshot ?: return null
        if (snap.bucket != bucket(owner) || now - snap.at !in 0..600_000L || snap.text != preview) return null
        val dir = exports(cache)
        trimExports(dir, now, 7)
        // Randomized export names do not reveal a stable account identifier to the receiving app.
        val nonce = UUID.randomUUID().toString()
        val file = File(dir, "$nonce-${digest(snap.bucket + nonce).take(16)}.txt")
        Files.write(file.toPath(), snap.text.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
        // Use the export decision's clock. Filesystem timestamps may be later
        // than the next queued request even when both use the same clock tick.
        file.setLastModified(now)
        return file
    }

    fun clear(root: File, cache: File, owner: String?) {
        val id = bucket(owner)
        if (snapshot?.bucket == id) snapshot = null
        Files.deleteIfExists(File(files(root), id).toPath())
        exports(cache).listFiles()?.forEach { file ->
            val match = exportName.matchEntire(file.name) ?: return@forEach
            if (digest(id + match.groupValues[1]).take(16) == match.groupValues[2]) Files.deleteIfExists(file.toPath())
        }
    }

    private fun trimExports(dir: File, now: Long, keep: Int) {
        dir.listFiles().orEmpty().filter { exportName.matches(it.name) }.sortedByDescending { it.lastModified() }
            .forEachIndexed { i, file -> if (i >= keep || now - file.lastModified() !in -5_000L until DAY) file.delete() }
    }

    fun prune(root: File, cache: File, now: Long) {
        if (now - (snapshot?.at ?: 0) !in 0..600_000L) snapshot = null
        files(root).listFiles()?.forEach { file ->
            if (file.name.endsWith(".tmp")) file.delete()
            else if (file.name.matches(Regex("[a-f0-9]{64}"))) {
                val rows = load(file, now)
                if (rows.isEmpty() || rows.size < MAX_ROWS || file.lastModified() < now - DAY) save(file, rows)
            }
        }
        trimExports(exports(cache), now, 8)
    }
}
