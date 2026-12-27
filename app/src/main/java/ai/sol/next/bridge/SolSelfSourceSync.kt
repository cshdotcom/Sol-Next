/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.BuildConfig
import android.content.Context
import android.os.Environment
import android.system.Os
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

/**
 * Synchronizes a complete, git-ready, self-compilable copy of the Codex Go source tree onto the
 * device immediately after installation or upgrade so Codex CLI can inspect, optimize, test, and
 * recompile itself directly on the phone.
 *
 * Layout:
 * - Canonical POSIX buildable repo: `<app.filesDir>/codex-go-source/` (fast internal ext4/f2fs
 *   with full `chmod +x` support for `./gradlew` and `scripts/self-build-on-device.sh`).
 * - Convenient symlinks exposed inside `$HOME/codex-go-source` and `<workspace>/codex-go-source`.
 * - Best-effort single-file `.tar.gz` mirror + `README.txt` inside `/sdcard/CodexGo/` when shared
 *   storage is writable, so users can also browse or export the source from any file manager.
 * - Upgrade protection: skips extraction if the synced SHA-256 already matches (never clobbering
 *   in-progress self-optimizations), and backs up any previous version to `codex-go-source-prev/`
 *   before refreshing on an app upgrade.
 */
class SolSelfSourceSync(
    private val context: Context,
) {
    private val syncing = AtomicBoolean(false)

    data class SyncStatus(
        val ready: Boolean,
        val sourceDir: File,
        val sha256: String = "",
        val extractedNow: Boolean = false,
        val sdcardArchive: File? = null,
        val note: String = "",
    )

    fun sourceDir(): File = File(context.filesDir, SOURCE_DIR_NAME)

    fun backupDir(): File = File(context.filesDir, "${SOURCE_DIR_NAME}-prev")

    fun isSyncedForCurrentApk(): Boolean {
        val bundledSha = readBundledSha256() ?: return false
        val stamp = File(sourceDir(), STAMP_FILE_NAME)
        return stamp.isFile && runCatching { stamp.readText().trim() == bundledSha }.getOrDefault(false)
    }

    /**
     * Synchronizes the bundled source archive to internal POSIX storage and links it into the
     * active workspace/home. Safe to call repeatedly from IO threads.
     */
    fun syncIfNeeded(termuxEnv: SolTermuxEnvironment? = null): SyncStatus {
        val dir = sourceDir()
        val bundledSha = readBundledSha256()
        if (bundledSha.isNullOrBlank()) {
            return SyncStatus(
                ready = dir.isDirectory && File(dir, "settings.gradle.kts").isFile,
                sourceDir = dir,
                note = "no bundled source archive in this build",
            )
        }

        if (!syncing.compareAndSet(false, true)) {
            return SyncStatus(
                ready = isSyncedForCurrentApk(),
                sourceDir = dir,
                sha256 = bundledSha,
                note = "sync already in progress",
            )
        }

        try {
            val existingStamp = File(dir, STAMP_FILE_NAME)
            val alreadySynced = existingStamp.isFile &&
                runCatching { existingStamp.readText().trim() == bundledSha }.getOrDefault(false) &&
                File(dir, "settings.gradle.kts").isFile

            var extractedNow = false
            if (!alreadySynced) {
                val parent = dir.parentFile ?: context.filesDir
                parent.mkdirs()
                val stage = File(parent, ".${SOURCE_DIR_NAME}-stage-${System.currentTimeMillis()}")
                runCatching { stage.deleteRecursively() }
                stage.mkdirs()
                try {
                    context.assets.open(ASSET_ARCHIVE_PATH).use { raw ->
                        extractTarGz(raw, stage)
                    }
                    rehydrateLargeAssetsFromInstalledApk(stage)
                    writeDeviceEnvFiles(stage, dir, bundledSha)
                    ensureExecutableBits(stage)
                    File(stage, STAMP_FILE_NAME).writeText("$bundledSha\n")

                    // Preserve any previous self-edited source tree in a single rolling backup.
                    if (dir.exists()) {
                        val backup = backupDir()
                        runCatching { backup.deleteRecursively() }
                        if (!dir.renameTo(backup)) {
                            runCatching { dir.deleteRecursively() }
                        }
                    }
                    check(stage.renameTo(dir)) { "Failed to promote staged self-source into ${dir.absolutePath}" }
                    extractedNow = true
                    Log.i(TAG, "Synced self-source tree (${bundledSha.take(12)}) to ${dir.absolutePath}")
                } catch (t: Throwable) {
                    runCatching { stage.deleteRecursively() }
                    throw t
                }
            } else {
                // Keep .sol-device-env.sh updated in case APK path shifted after OS/ART dexopt.
                runCatching { writeDeviceEnvFiles(dir, dir, bundledSha) }
            }

            // Initialize local git repository once so Codex CLI can diff/commit/revert its own edits.
            if (extractedNow && termuxEnv != null && !File(dir, ".git").exists()) {
                runCatching { initializeBaselineGitRepo(dir, termuxEnv) }
            }

            // Best-effort single-file archive mirror to /sdcard/CodexGo/ for easy user access.
            val sdcardArchive = runCatching { syncSdcardArchiveMirror(dir, bundledSha) }.getOrNull()

            // Link into default workspace and home so Codex sees `codex-go-source/` immediately.
            val defaultWorkspace = File(context.filesDir, "sol_workbench").apply { mkdirs() }
            linkIntoWorkspace(defaultWorkspace, termuxEnv?.homeDir)

            return SyncStatus(
                ready = true,
                sourceDir = dir,
                sha256 = bundledSha,
                extractedNow = extractedNow,
                sdcardArchive = sdcardArchive,
                note = if (extractedNow) "synced" else "up-to-date",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Self-source sync failed: ${t.message}", t)
            return SyncStatus(
                ready = dir.isDirectory && File(dir, "settings.gradle.kts").isFile,
                sourceDir = dir,
                sha256 = bundledSha,
                note = t.message.orEmpty(),
            )
        } finally {
            syncing.set(false)
        }
    }

    /** Creates non-destructive symlinks `<workspace>/codex-go-source` and `<home>/codex-go-source`. */
    fun linkIntoWorkspace(workspaceDir: File?, homeDir: File? = null) {
        val target = sourceDir()
        if (!target.isDirectory) return
        listOfNotNull(workspaceDir, homeDir).distinctBy { it.absolutePath }.forEach { parent ->
            if (!parent.isDirectory) return@forEach
            val link = File(parent, SOURCE_DIR_NAME)
            if (link.canonicalFile == target.canonicalFile) return@forEach
            if (!link.exists()) {
                runCatching { Os.symlink(target.absolutePath, link.absolutePath) }
            }
        }
    }

    private fun readBundledSha256(): String? = runCatching {
        context.assets.open(ASSET_SHA_PATH).bufferedReader().use { it.readText().trim() }
            .takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
    }.getOrNull()

    private fun writeDeviceEnvFiles(targetStageDir: File, finalSourceDir: File, sha256: String) {
        val apkPath = context.applicationInfo?.sourceDir.orEmpty()
        val envFile = File(targetStageDir, ".sol-device-env.sh")
        envFile.writeText(
            buildString {
                appendLine("# Auto-generated by Codex Go on install/upgrade. Do not commit secrets here.")
                appendLine("export SOL_SOURCE_DIR=\"${escapeShellDoubleQuoted(finalSourceDir.absolutePath)}\"")
                appendLine("export SOL_INSTALLED_APK=\"${escapeShellDoubleQuoted(apkPath)}\"")
                appendLine("export SOL_APP_ID=\"${escapeShellDoubleQuoted(context.packageName)}\"")
                appendLine("export SOL_VERSION_NAME=\"${escapeShellDoubleQuoted(BuildConfig.VERSION_NAME)}\"")
                appendLine("export SOL_VERSION_CODE=\"${BuildConfig.VERSION_CODE}\"")
                appendLine("export SOL_SOURCE_SHA256=\"$sha256\"")
            },
        )
        File(targetStageDir, ".sol-source-meta.json").writeText(
            buildString {
                appendLine("{")
                appendLine("  \"appId\": \"${escapeJson(context.packageName)}\",")
                appendLine("  \"versionName\": \"${escapeJson(BuildConfig.VERSION_NAME)}\",")
                appendLine("  \"versionCode\": ${BuildConfig.VERSION_CODE},")
                appendLine("  \"sourceSha256\": \"$sha256\",")
                appendLine("  \"sourceDir\": \"${escapeJson(finalSourceDir.absolutePath)}\",")
                appendLine("  \"installedApk\": \"${escapeJson(apkPath)}\",")
                appendLine("  \"syncedAtMs\": ${System.currentTimeMillis()}")
                appendLine("}")
            },
        )
    }

    private fun rehydrateLargeAssetsFromInstalledApk(stageDir: File) {
        val apkPath = context.applicationInfo?.sourceDir.orEmpty()
        check(apkPath.isNotBlank()) { "Missing installed APK path for tokenizer resources" }
        val optionalAssets = mapOf(
            "assets/tinyclip.onnx" to "app/src/main/assets/tinyclip.onnx",
            "assets/termux/python312_ensurepip.tar" to "app/src/codexMobile/assets/termux/python312_ensurepip.tar",
        )
        ZipFile(apkPath).use { zip ->
            // Fail before writing the sync stamp or replacing an existing editable source tree.
            for (name in listOf("solusage/cl100k_base.ranks", "solusage/o200k_base.ranks")) {
                val entry = checkNotNull(zip.getEntry(name)) { "Missing tokenizer resource in APK: $name" }
                val dst = File(stageDir, "sol-core/src/main/resources/$name")
                dst.parentFile?.mkdirs()
                val crc = CRC32()
                val bytes = CheckedInputStream(zip.getInputStream(entry), crc).use { input ->
                    dst.outputStream().use { out -> input.copyTo(out, 65536) }
                }
                check(bytes > 0 && bytes == entry.size && crc.value == entry.crc) {
                    "Invalid tokenizer resource in APK: $name"
                }
            }
            for ((entryName, relDest) in optionalAssets) {
                val entry = zip.getEntry(entryName) ?: continue
                runCatching {
                    val dst = File(stageDir, relDest)
                    dst.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(dst).use { out -> input.copyTo(out, 65536) }
                    }
                }
            }
        }
    }

    private fun ensureExecutableBits(root: File) {
        val gradlew = File(root, "gradlew")
        if (gradlew.isFile) gradlew.setExecutable(true, false)
        val scriptsDir = File(root, "scripts")
        if (scriptsDir.isDirectory) {
            scriptsDir.walkTopDown().filter { it.isFile && it.name.endsWith(".sh") }.forEach {
                it.setExecutable(true, false)
            }
        }
    }

    private fun initializeBaselineGitRepo(dir: File, termuxEnv: SolTermuxEnvironment) {
        val caps = termuxEnv.inspectCapabilities()
        if (!caps.hasGit) return
        val env = termuxEnv.buildProcessEnvironment(includeNetProxy = false)
        val gitBin = File(termuxEnv.binDir, "git").takeIf { it.exists() }?.absolutePath ?: "git"
        fun runGit(vararg args: String): Int {
            val pb = ProcessBuilder(listOf(gitBin) + args).directory(dir)
            pb.environment().putAll(env)
            pb.environment()["GIT_AUTHOR_NAME"] = "Codex Go"
            pb.environment()["GIT_AUTHOR_EMAIL"] = "codex-go@local.device"
            pb.environment()["GIT_COMMITTER_NAME"] = "Codex Go"
            pb.environment()["GIT_COMMITTER_EMAIL"] = "codex-go@local.device"
            pb.redirectErrorStream(true)
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { it.readText() }
            return proc.waitFor()
        }
        if (runGit("init", "-q", "-b", "main") == 0 || runGit("init", "-q") == 0) {
            runGit("config", "user.name", "Codex Go")
            runGit("config", "user.email", "codex-go@local.device")
            runGit("add", "-A")
            runGit("commit", "-q", "-m", "Codex Go v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) baseline")
        }
    }

    private fun syncSdcardArchiveMirror(sourceDir: File, sha256: String): File? {
        val extRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull() ?: return null
        if (!extRoot.isDirectory || !extRoot.canWrite()) return null
        val publicDir = File(extRoot, "CodexGo")
        if (!publicDir.isDirectory && !publicDir.mkdirs()) return null
        val archiveName = "codex-go-source-v${BuildConfig.VERSION_NAME}-build.${BuildConfig.VERSION_CODE}.tar.gz"
        val archiveDst = File(publicDir, archiveName)
        val shaMarker = File(publicDir, ".source-sha256")
        val alreadyMirrored = archiveDst.isFile &&
            shaMarker.isFile &&
            runCatching { shaMarker.readText().trim() == sha256 }.getOrDefault(false)
        if (!alreadyMirrored) {
            val tmp = File(publicDir, ".$archiveName.tmp")
            context.assets.open(ASSET_ARCHIVE_PATH).use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out, 65536) }
            }
            if (!tmp.renameTo(archiveDst)) {
                tmp.copyTo(archiveDst, overwrite = true)
                tmp.delete()
            }
            // Remove stale previous-version tarballs so /sdcard/CodexGo/ stays clean across upgrades.
            publicDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != archiveName &&
                    f.name.startsWith("codex-go-source-") && f.name.endsWith(".tar.gz")
                ) {
                    runCatching { f.delete() }
                }
            }
            shaMarker.writeText("$sha256\n")
        }
        File(publicDir, "README-SOURCE.txt").writeText(
            buildString {
                appendLine("Codex Go On-Device Source Code (v${BuildConfig.VERSION_NAME}, Build ${BuildConfig.VERSION_CODE})")
                appendLine("================================================================")
                appendLine("1. Live editable & compilable POSIX repo (with git + chmod +x):")
                appendLine("   ${sourceDir.absolutePath}")
                appendLine("   (Also symlinked as `codex-go-source/` inside Codex workspace and \$HOME)")
                appendLine()
                appendLine("2. Compressed source snapshot (this folder):")
                appendLine("   ${archiveDst.absolutePath}")
                appendLine("   To restore tokenizer tables and runtime assets after unpacking, run")
                appendLine("   SOL_INSTALLED_APK=/path/to/codex-go.apk bash scripts/self-build-on-device.sh --rehydrate-assets")
                appendLine()
                appendLine("3. Self-optimization & self-compilation commands (inside Codex Go):")
                appendLine("   cd \"\$SOL_SOURCE_DIR\"")
                appendLine("   bash scripts/self-build-on-device.sh --status")
                appendLine("   bash scripts/self-build-on-device.sh --test-web")
                appendLine("   bash scripts/self-build-on-device.sh --bootstrap-sdk")
                appendLine("   bash scripts/self-build-on-device.sh --build-apk --debug")
            },
        )
        return archiveDst
    }

    companion object {
        private const val TAG = "SolSelfSourceSync"
        const val SOURCE_DIR_NAME = "codex-go-source"
        const val ASSET_ARCHIVE_PATH = "codex-go-source/source.tgz"
        const val ASSET_SHA_PATH = "codex-go-source/source.sha256"
        const val STAMP_FILE_NAME = ".sol-source-sha256"

        /** Rejects absolute paths, drive letters, NUL bytes, and parent-directory traversal. */
        internal fun isSafeRelativeEntryPath(rawPath: String): Boolean {
            var clean = rawPath.replace('\\', '/')
            while (clean.startsWith("./")) clean = clean.removePrefix("./")
            if (clean.isEmpty() || clean.startsWith("/") || clean.contains('\u0000')) return false
            val parts = clean.split('/')
            if (parts.any { it == ".." }) return false
            return true
        }

        /**
         * Pure-Kotlin USTAR/PAX/GNU-LongName `.tar.gz` extractor with strict zip-slip protection
         * and POSIX executable bit preservation.
         */
        internal fun extractTarGz(gzipInput: InputStream, destDir: File): Int {
            destDir.mkdirs()
            val canonicalRoot = destDir.canonicalFile
            var extractedFiles = 0
            GZIPInputStream(BufferedInputStream(gzipInput, 65536)).use { tar ->
                val header = ByteArray(512)
                var nextPaxPath: String? = null
                var nextGnuLongName: String? = null
                var nextPaxSize: Long? = null

                while (true) {
                    val read = readFully(tar, header, 0, 512)
                    if (read == 0 || isAllZero(header)) break
                    if (read < 512) break

                    val typeFlag = header[156].toInt().toChar()
                    val octalSize = parseOctal(header, 124, 12)
                    val entrySize = nextPaxSize ?: octalSize
                    val mode = parseOctal(header, 100, 8).toInt()
                    val headerName = readTarName(header)

                    if (typeFlag == 'x' || typeFlag == 'g') {
                        val paxBytes = readExactBytes(tar, entrySize)
                        skipPadding(tar, entrySize)
                        if (typeFlag == 'x') {
                            val pax = parsePaxHeaders(paxBytes)
                            nextPaxPath = pax["path"]
                            nextPaxSize = pax["size"]?.toLongOrNull()
                        }
                        continue
                    }
                    if (typeFlag == 'L') {
                        val longBytes = readExactBytes(tar, entrySize)
                        skipPadding(tar, entrySize)
                        nextGnuLongName = longBytes.toString(Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
                        continue
                    }

                    val rawPath = (nextPaxPath ?: nextGnuLongName ?: headerName).removePrefix("./")
                    nextPaxPath = null
                    nextGnuLongName = null
                    nextPaxSize = null

                    if (rawPath.isBlank() || !isSafeRelativeEntryPath(rawPath)) {
                        skipBytesAndPadding(tar, entrySize)
                        continue
                    }

                    val outFile = File(canonicalRoot, rawPath).canonicalFile
                    if (outFile != canonicalRoot &&
                        !outFile.path.startsWith(canonicalRoot.path + File.separator)
                    ) {
                        skipBytesAndPadding(tar, entrySize)
                        continue
                    }

                    when (typeFlag) {
                        '5' -> {
                            outFile.mkdirs()
                            skipBytesAndPadding(tar, entrySize)
                        }
                        '0', '\u0000' -> {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                copyExact(tar, fos, entrySize)
                            }
                            skipPadding(tar, entrySize)
                            if ((mode and 0b001001001) != 0) {
                                outFile.setExecutable(true, false)
                            }
                            extractedFiles++
                        }
                        else -> {
                            // Skip symlinks/hardlinks/special nodes safely to prevent symlink escapes.
                            skipBytesAndPadding(tar, entrySize)
                        }
                    }
                }
            }
            return extractedFiles
        }

        private fun readTarName(header: ByteArray): String {
            val name = readNullTerminatedAscii(header, 0, 100)
            val prefix = readNullTerminatedAscii(header, 345, 155)
            return if (prefix.isNotEmpty()) "$prefix/$name" else name
        }

        private fun readNullTerminatedAscii(buf: ByteArray, offset: Int, length: Int): String {
            var end = offset
            val limit = offset + length
            while (end < limit && buf[end].toInt() != 0) end++
            return String(buf, offset, end - offset, Charsets.UTF_8)
        }

        private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
            var value = 0L
            var started = false
            val limit = offset + length
            for (i in offset until limit) {
                val b = buf[i].toInt()
                if (b == 0) break
                if (b == ' '.code) {
                    if (started) break else continue
                }
                if (b in '0'.code..'7'.code) {
                    started = true
                    value = (value shl 3) or (b - '0'.code).toLong()
                }
            }
            return value
        }

        private fun parsePaxHeaders(bytes: ByteArray): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            var pos = 0
            while (pos < bytes.size) {
                var sp = pos
                while (sp < bytes.size && bytes[sp].toInt() != ' '.code) sp++
                if (sp <= pos || sp >= bytes.size) break
                val len = String(bytes, pos, sp - pos, Charsets.US_ASCII).toIntOrNull() ?: break
                if (len <= sp - pos + 1) break
                val end = (pos + len).coerceAtMost(bytes.size)
                val record = String(bytes, sp + 1, end - (sp + 1), Charsets.UTF_8).trimEnd('\n')
                val eq = record.indexOf('=')
                if (eq > 0) {
                    map[record.substring(0, eq)] = record.substring(eq + 1)
                }
                pos = end
            }
            return map
        }

        private fun isAllZero(buf: ByteArray): Boolean {
            for (b in buf) if (b.toInt() != 0) return false
            return true
        }

        private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Int {
            var total = 0
            while (total < len) {
                val n = input.read(buf, off + total, len - total)
                if (n < 0) break
                total += n
            }
            return total
        }

        private fun readExactBytes(input: InputStream, size: Long): ByteArray {
            if (size <= 0L) return ByteArray(0)
            val out = ByteArray(size.toInt())
            readFully(input, out, 0, out.size)
            return out
        }

        private fun copyExact(input: InputStream, out: FileOutputStream, size: Long) {
            var remaining = size
            val buf = ByteArray(32768)
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n.toLong()
            }
        }

        private fun skipPadding(input: InputStream, size: Long) {
            val rem = (size % 512L).toInt()
            if (rem != 0) {
                skipExact(input, (512 - rem).toLong())
            }
        }

        private fun skipBytesAndPadding(input: InputStream, size: Long) {
            skipExact(input, size)
            skipPadding(input, size)
        }

        private fun skipExact(input: InputStream, count: Long) {
            var remaining = count
            val buf = ByteArray(8192)
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                remaining -= n.toLong()
            }
        }

        private fun escapeShellDoubleQuoted(raw: String): String =
            raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`")

        private fun escapeJson(raw: String): String =
            raw.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
