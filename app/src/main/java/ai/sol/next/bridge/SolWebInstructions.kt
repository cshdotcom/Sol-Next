// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Installs the approved mobile-wide Codex guidance without replacing account-owned instructions. */
internal object SolWebInstructions {
    const val PARALLEL_AGENTS_INSTRUCTION =
        "发散思维，不要偷懒，始终主动寻找方法，在有益的情况下最多并行启动 128 个子代理，以更快地完成任务，无需等待明确请求，也不牺牲质量。"
    private val v2Instruction = PARALLEL_AGENTS_INSTRUCTION.removePrefix("发散思维，不要偷懒，")
    private val v1Instruction = v2Instruction.replace(" 128 ", "128")

    private const val MARKER_PREFIX = ".solnext-global-instructions-v"
    private const val LOCK_FILE = ".solnext-global-instructions.lock"
    private const val TAG = "SolWebInstructions"
    private const val MAX_FILE_BYTES = 1024 * 1024
    private val processLock = Any()

    private data class Snapshot(val path: Path, val bytes: ByteArray, val existed: Boolean)

    /**
     * Uses the CODEX_HOME of the session that will launch the CLI. When it is absent, Codex's
     * normal HOME/.codex location is used. Both locations must remain inside this account's home.
     * Returns true only when the rule was installed or upgraded. Refusals and no-op installs return
     * false. A per-target marker records the user's choice if they later remove the instruction.
     */
    fun install(env: Map<String, String>, accountHome: File): Boolean = synchronized(processLock) {
        try {
            installLocked(env, accountHome)
        } catch (failure: Exception) {
            runCatching { android.util.Log.w(TAG, "Instruction installation failed (" + failure.javaClass.simpleName + ")") }
            false
        }
    }

    private fun installLocked(env: Map<String, String>, accountHome: File): Boolean {
        val accountRoot = canonicalDirectory(accountHome.toPath()) ?: return false
        val codexHome = resolveCodexHome(env, accountRoot) ?: return false
        if (!ensureDirectoryTree(accountRoot, codexHome)) return false

        val lockPath = codexHome.resolve(LOCK_FILE)
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) && !isSafeRegularFile(lockPath)) return false
        val options = arrayOf<OpenOption>(
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        return FileChannel.open(lockPath, *options).use { channel ->
            val fileLock = channel.lock()
            try {
                installUnderLock(accountRoot, codexHome)
            } finally {
                fileLock.release()
            }
        }
    }

    private fun installUnderLock(accountRoot: Path, codexHome: Path): Boolean {
        val target = activeGlobalFile(codexHome) ?: return false
        val relative = codexHome.relativize(target.path).toString()
        val pathHash = sha256(relative.toByteArray(StandardCharsets.UTF_8)).take(16)
        fun markerFor(version: Int) = codexHome.resolve("$MARKER_PREFIX$version-$pathHash")
        val marker = markerFor(3)
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false

        // A v2 marker supersedes v1 even if only the older text remains after a user edit.
        val previous = when {
            Files.exists(markerFor(2), LinkOption.NOFOLLOW_LINKS) -> {
                if (!isSafeRegularFile(markerFor(2))) return false
                v2Instruction
            }
            Files.exists(markerFor(1), LinkOption.NOFOLLOW_LINKS) -> {
                if (!isSafeRegularFile(markerFor(1))) return false
                v1Instruction
            }
            else -> null
        }
        val text = decodeUtf8(target.bytes)
        val updated = when {
            PARALLEL_AGENTS_INSTRUCTION in text -> null
            previous != null -> upgradeUnmodifiedRule(text, previous)
            else -> appendInstruction(target.bytes)
        }
        if (updated == null) {
            // A deleted, customized, or ambiguous legacy rule must never be reinstalled.
            createMarker(marker)
            return false
        }
        if (updated.size > MAX_FILE_BYTES) return false

        // Re-read the active choice and target immediately before replacement. This avoids losing
        // edits made while the temporary file was being prepared.
        val current = activeGlobalFile(codexHome) ?: return false
        if (current.path != target.path || current.existed != target.existed || !current.bytes.contentEquals(target.bytes)) {
            return false
        }
        if (!isSafeTargetPath(accountRoot, codexHome, target.path)) return false

        if (!target.existed) {
            // Android restricts hard links for ordinary apps. CREATE_NEW publishes only into
            // an unoccupied name. Do not retry a failed write by replacing an existing file.
            if (activeGlobalFile(codexHome)?.let { it.path == target.path && !it.existed } != true ||
                canonicalDirectory(codexHome) != codexHome) return false
            createNewInstructions(target.path, updated)
        } else {
            val temp = Files.createTempFile(codexHome, ".instructions-", ".tmp")
            try {
                writeAndSync(temp, updated)
                preservePermissions(target.path, temp)
                val latest = activeGlobalFile(codexHome) ?: return false
                if (latest.path != target.path || !latest.existed ||
                    !latest.bytes.contentEquals(target.bytes) || !isSafeTargetPath(accountRoot, codexHome, target.path)) {
                    return false
                }
                Files.move(temp, target.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        val published = activeGlobalFile(codexHome) ?: return false
        if (published.path != target.path || !published.bytes.contentEquals(updated)) return false
        createMarker(marker)
        return true
    }

    internal fun createNewInstructions(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    /** The first non-empty global guidance file wins, matching Codex's override precedence. */
    private fun activeGlobalFile(codexHome: Path): Snapshot? {
        val override = readCandidate(codexHome.resolve("AGENTS.override.md")) ?: return null
        if (override.existed && isNonEmptyUtf8(override.bytes)) return override
        val regular = readCandidate(codexHome.resolve("AGENTS.md")) ?: return null
        if (regular.existed && isNonEmptyUtf8(regular.bytes)) return regular
        // With no non-empty file, create AGENTS.md. An empty override stays byte-for-byte intact.
        return regular
    }

    private fun readCandidate(path: Path): Snapshot? {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Snapshot(path, byteArrayOf(), false)
        if (!isSafeRegularFile(path)) return null
        val bytes = readRegularFile(path) ?: return null
        if (!isValidUtf8(bytes)) return null
        return Snapshot(path, bytes, true)
    }

    private fun readRegularFile(path: Path): ByteArray? {
        if (!isSafeRegularFile(path)) return null
        return try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if (size < 0 || size > MAX_FILE_BYTES) return null
                val buffer = ByteBuffer.allocate(size.toInt())
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) return null
                }
                if (channel.size() != size) return null
                buffer.array()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveCodexHome(env: Map<String, String>, accountRoot: Path): Path? {
        val configured = env["CODEX_HOME"]?.takeIf { it.isNotBlank() }
        val requested = if (configured != null) {
            val path = File(configured).toPath()
            if (!path.isAbsolute) return null
            path
        } else {
            val home = env["HOME"]?.takeIf { it.isNotBlank() }?.let { raw ->
                val path = File(raw).toPath()
                if (!path.isAbsolute) return null
                path
            } ?: accountRoot
            home.resolve(".codex")
        }.toAbsolutePath().normalize()

        if (requested != accountRoot && !requested.startsWith(accountRoot)) return null
        return requested
    }

    private fun canonicalDirectory(path: Path): Path? = try {
        val absolute = path.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(absolute) || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) null else {
            absolute.toRealPath().takeIf { it == absolute }
        }
    } catch (_: Exception) {
        null
    }

    private fun ensureDirectoryTree(root: Path, target: Path): Boolean {
        if (target != root && !target.startsWith(root)) return false
        var current = root
        for (part in root.relativize(target)) {
            current = current.resolve(part)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return false
            } else {
                try {
                    Files.createDirectory(current)
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    // Another session may have created the same account-owned directory.
                }
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return false
            }
        }
        return target.toFile().canonicalFile.toPath() == target
    }

    private fun isSafeTargetPath(root: Path, codexHome: Path, target: Path): Boolean {
        if (target.parent != codexHome || (target.fileName.toString() !in setOf("AGENTS.override.md", "AGENTS.md"))) return false
        if (codexHome != root && !codexHome.startsWith(root)) return false
        if (!Files.isDirectory(codexHome, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(codexHome)) return false
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return true
        return isSafeRegularFile(target)
    }

    private fun isSafeRegularFile(path: Path): Boolean {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        val size = runCatching { Files.size(path) }.getOrNull() ?: return false
        if (size > MAX_FILE_BYTES) return false
        val links = runCatching { Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as? Number }
            .getOrNull()
        return links == null || links.toLong() <= 1L
    }

    private fun isNonEmptyUtf8(bytes: ByteArray): Boolean = decodeUtf8(bytes).any { !it.isWhitespace() }

    private fun isValidUtf8(bytes: ByteArray): Boolean = runCatching { decodeUtf8(bytes) }.isSuccess

    private fun decodeUtf8(bytes: ByteArray): String = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

    private fun upgradeUnmodifiedRule(text: String, previous: String): ByteArray? {
        val start = text.indexOf(previous)
        if (start < 0 || text.indexOf(previous, start + 1) >= 0) return null
        val end = start + previous.length
        // Match only an entire unchanged line. Preserve surrounding text and mixed line endings.
        if (start > 0 && text[start - 1] != '\n') return null
        if (end != text.length && text[end] != '\n' && !text.startsWith("\r\n", end)) return null
        return text.replaceRange(start, end, PARALLEL_AGENTS_INSTRUCTION).toByteArray(StandardCharsets.UTF_8)
    }

    private fun appendInstruction(bytes: ByteArray): ByteArray {
        val newline = if (containsCrlf(bytes)) "\r\n" else "\n"
        val separator = when {
            bytes.isEmpty() -> ""
            bytes.last() == '\n'.code.toByte() -> newline
            else -> newline + newline
        }
        return bytes + (separator + PARALLEL_AGENTS_INSTRUCTION + newline).toByteArray(StandardCharsets.UTF_8)
    }

    private fun containsCrlf(bytes: ByteArray): Boolean {
        for (index in 0 until bytes.size - 1) {
            if (bytes[index] == '\r'.code.toByte() && bytes[index + 1] == '\n'.code.toByte()) return true
        }
        return false
    }

    private fun writeAndSync(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    private fun preservePermissions(source: Path, destination: Path) {
        val permissions = runCatching { Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
            ?: return
        Files.setPosixFilePermissions(destination, permissions)
    }

    private fun createMarker(marker: Path) {
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            check(isSafeRegularFile(marker))
            return
        }
        val bytes = "installed\n".toByteArray(StandardCharsets.US_ASCII)
        try {
            FileChannel.open(
                marker,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            check(isSafeRegularFile(marker))
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
