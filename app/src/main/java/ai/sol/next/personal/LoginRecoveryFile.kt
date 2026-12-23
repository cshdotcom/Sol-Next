// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.personal

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * A single encrypted, replace-only file per login generation and feature. All record access is
 * off the UI thread. The lock file stays in place when the encrypted file is atomically renamed.
 * Missing keys, partial files and owner mismatches are errors, never an empty journal.
 */
internal class LoginRecoveryFile(root: File, name: String) {
    private val directory = File(root, "login-recovery/$name")
    private val cipher = SolLocalCipher("sol_recovery_$name")
    private val purpose = name
    private var lastSweep = 0L
    internal class Record(var text: String?)

    suspend fun <T> edit(login: String, change: Record.() -> T): T = withContext(Dispatchers.IO) {
        require(login.isNotBlank())
        val key = digest("$purpose\u0000$login")
        val file = File(directory, "$key.enc")
        synchronized(processLock) {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            RandomAccessFile(File(directory, "journal.lock"), "rw").use { lock ->
                lock.channel.lock().use {
                    ensureActive()
                    val now = System.currentTimeMillis()
                    if (lastSweep == 0L || now - lastSweep >= DAY) {
                        directory.listFiles()?.forEach { old ->
                            if (old.extension == "tmp" ||
                                (old.extension == "enc" && old != file && now - old.lastModified() > RETENTION))
                                old.delete()
                        }
                        lastSweep = now
                    }
                    val before = if (Files.notExists(file.toPath())) null else {
                        check(file.isFile && file.length() in 1L..MAX_SIZE)
                        val bytes = cipher.decrypt(file.readBytes()).decodeToString(throwOnInvalidSequence = true)
                        check(bytes.startsWith("$key\n"))
                        bytes.substring(key.length + 1)
                    }
                    val record = Record(before)
                    val value = record.change()
                    val after = record.text
                    ensureActive()
                    if (after != before) {
                        if (after == null) Files.delete(file.toPath()) else {
                            val blob = cipher.encrypt("$key\n$after".encodeToByteArray())
                            check(blob.size.toLong() <= MAX_SIZE)
                            val tmp = File.createTempFile("state", ".tmp", directory)
                            try {
                                FileOutputStream(tmp).use { output ->
                                    output.write(blob)
                                    output.fd.sync()
                                }
                                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE)
                            } finally {
                                tmp.delete()
                            }
                        }
                    }
                    value
                }
            }
        }
    }

    companion object {
        private val processLock = Any()
        private const val MAX_SIZE = 2_097_152L
        private const val DAY = 86_400_000L
        const val RETENTION = 7L * DAY
        fun digest(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
    }
}
