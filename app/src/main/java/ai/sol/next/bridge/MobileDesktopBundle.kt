// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Account-independent, read-only runtime. Personal files live outside this directory. */
internal class MobileDesktopBundle(
    private val base: File,
    private val digest: String,
    private val archiveBytes: Long,
    private val open: () -> InputStream,
) {
    private val installing = Mutex()
    private val hex = Regex("[0-9a-f]{64}")
    private val dir = File(base, digest)
    private val required = listOf(
        "web.pack", "web.index.json", "boot.cjs", "access.cjs", "pty.cjs", "sqlite.cjs",
        "src/server/main.ts", "src/server/mobile-config.ts", "src/server/electron/index.ts",
        "node_modules/electron/index.js", "skills.sha256", "marketplace/.agents/plugins/marketplace.json",
    ) + listOf("index.html", "assets/preload.js", "session.js", "i18n.js", "boot-connection.js", "mobile.js",
        "identity.js", "phone.js", "personal.js", "native-browser.js", "phone.css", "identity.css",
        "mobile.css").map { "scratch/asar/webview/$it" }

    init { require(hex.matches(digest)) }

    // Avoid reading the 250+ MiB renderer on every reconnect. These are cache invalidation
    // hints only; the trusted digest is always checked against the complete APK stream.
    private fun stamp(root: File): String? {
        if (!File(root, "skills").isDirectory) return null
        return buildString {
            appendLine(digest)
            for (name in required) {
                val file = File(root, name)
                val size = file.length()
                if (!file.isFile || size <= 0) return null
                appendLine("$name $size ${file.lastModified()}")
            }
        }
    }

    private fun valid(): Boolean {
        val marker = File(dir, ".ready")
        if (!marker.isFile || marker.length() !in 1..8192L) return false
        return try { marker.readText() == stamp(dir) } catch (_: java.io.IOException) { false }
    }

    private fun remove(tree: File) {
        // File.deleteRecursively follows links. Never descend into a linked workspace.
        if (!tree.exists() && !Files.isSymbolicLink(tree.toPath())) return
        Files.walkFileTree(tree.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                java.nio.file.FileVisitResult.CONTINUE.also { Files.delete(file) }
            override fun postVisitDirectory(dir: java.nio.file.Path, exc: java.io.IOException?) =
                java.nio.file.FileVisitResult.CONTINUE.also { if (exc != null) throw exc else Files.delete(dir) }
        })
    }

    suspend fun ensure(progress: (Long) -> Unit = {}): File = installing.withLock {
        if (valid()) return@withLock dir
        val tmp = File(base, "unpacking")
        remove(tmp)
        check(tmp.mkdirs()) { "无法准备本机资源，请检查手机存储空间" }
        try {
            val free = base.usableSpace
            check(free <= 0L || free >= archiveBytes) {
                "手机存储空间不足，请至少腾出 ${(archiveBytes - free + 1048575) / 1048576} MiB 后重试"
            }
            val sum = MessageDigest.getInstance("SHA-256")
            val prefix = tmp.canonicalPath + "/"
            var written = 0L
            var next = 0L
            open().use { input ->
                val stream = DigestInputStream(input.buffered(256 * 1024), sum)
                ZipInputStream(stream).use { zip ->
                    val scratch = ByteArray(128 * 1024)
                    // Entries are grouped by directory. Verify canonical containment once per unique
                    // directory (and always on any suspicious segment) instead of calling realpath()
                    // thousands of times across 8,800+ unpacked entries.
                    var lastDirectory: File? = tmp
                    val verifiedDirs = HashSet<String>(512)
                    verifiedDirs.add(tmp.path)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zip.nextEntry ?: break
                        val name = entry.name
                        check(name.isNotEmpty() && !name.startsWith("/") && !name.contains('\\') && !name.contains('\u0000')) {
                            "本机资源路径异常"
                        }
                        val file = File(tmp, name)
                        val directory = if (entry.isDirectory) file else file.parentFile!!
                        if (directory != lastDirectory) {
                            val dirKey = directory.path
                            if (!verifiedDirs.contains(dirKey)) {
                                check(file.canonicalPath.startsWith(prefix)) { "本机资源路径异常" }
                                check(directory.mkdirs() || directory.isDirectory) { "无法创建本机资源目录" }
                                check((directory.canonicalPath + "/").startsWith(prefix)) { "本机资源路径异常" }
                                verifiedDirs.add(dirKey)
                            } else {
                                check(name.indexOf("..") < 0 && !Files.isSymbolicLink(file.toPath())) { "本机资源路径异常" }
                            }
                            lastDirectory = directory
                        } else if (name.indexOf("..") >= 0 || Files.isSymbolicLink(file.toPath())) {
                            check(file.canonicalPath.startsWith(prefix)) { "本机资源路径异常" }
                        }
                        if (!entry.isDirectory) {
                            file.outputStream().use { out ->
                                // Deflated entries often yield short reads. Reuse the same block
                                // across files, flushing each tail before leaving its entry.
                                var pending = 0
                                while (true) {
                                    val count = zip.read(scratch, pending, scratch.size - pending)
                                    if (count > 0) pending += count
                                    if (pending == scratch.size || (count < 0 && pending > 0)) {
                                        out.write(scratch, 0, pending)
                                        written += pending
                                        pending = 0
                                        if (written >= next) {
                                            progress(written)
                                            next = written + 8L * 1024 * 1024
                                        }
                                    }
                                    currentCoroutineContext().ensureActive()
                                    if (count < 0) break
                                }
                            }
                        }
                        zip.closeEntry()
                    }
                    // Include the central directory when verifying the signed APK asset.
                    while (stream.read(scratch) >= 0) currentCoroutineContext().ensureActive()
                }
            }
            check(sum.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == digest) {
                "本机资源校验失败，请重新安装完整包"
            }
            File(tmp, ".ready").writeText(checkNotNull(stamp(tmp)) { "本机资源不完整，请重新安装完整包" })
            currentCoroutineContext().ensureActive()
            remove(dir)
            check(tmp.renameTo(dir)) { "无法启用本机资源，请重试" }
            dir
        } finally { remove(tmp) }
    }

    // Deleting the previous bundle can mean thousands of files. Keep that work
    // outside the installation lock, including when finishing an interrupted prune.
    @Synchronized
    fun prunePreviousVersions() {
        if (!valid()) return
        base.listFiles()?.forEach {
            if (it != dir && hex.matches(it.name)) {
                try { remove(it) } catch (_: java.io.IOException) { /* old cache only */ }
            }
        }
    }
}
