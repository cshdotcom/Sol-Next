// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

/** Repair only the APK-owned ensurepip files; never replace a user's Python installation. */
internal object OfflinePython {
    private const val VERSION = "3.12.13"
    private const val MARKER = ".solnext-mobile"
    private const val SHA256 = "9b5c2c01b3bbf8042bdb763244d9c250d59740a599bf57370fcc2f028a621ad0"
    private val files = listOf("LICENSE.txt", "__init__.py", "__main__.py", "_uninstall.py",
        "_bundled/pip-26.1.2-py3-none-any.whl")

    private fun intact(module: File): Boolean {
        val sum = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32768)
        for (name in files) {
            val file = File(module, name)
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1L..2097152L) return false
            file.inputStream().use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    sum.update(buffer, 0, n)
                }
            }
        }
        return sum.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == SHA256
    }

    fun ensure(lib: File, open: () -> InputStream) {
        val target = File(lib, "ensurepip")
        val exists = Files.exists(target.toPath(), NOFOLLOW_LINKS)
        val wheels = File(target, "_bundled")
        if (exists) {
            val marker = File(target, MARKER)
            if (!Files.isDirectory(target.toPath(), NOFOLLOW_LINKS) ||
                !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
                marker.length() != VERSION.length.toLong() || marker.readText() != VERSION) return
            // Never write through a user supplied link, even when the link points
            // to a directory and the final wheel file itself is a regular file.
            if (Files.isSymbolicLink(wheels.toPath())) return
            if (Files.exists(wheels.toPath(), NOFOLLOW_LINKS) && !Files.isDirectory(wheels.toPath(), NOFOLLOW_LINKS)) return
            if (intact(target)) return
        }
        val staging = Files.createTempDirectory(lib.toPath(), ".ensurepip-").toFile()
        try {
            open().buffered().use { SolTermuxEnvironment.extractTarStream(it, staging) }
            val module = File(staging, "ensurepip")
            check(intact(module)) { "Offline Python archive is incomplete" }
            if (!exists) {
                File(module, MARKER).writeText(VERSION)
                Files.move(module.toPath(), target.toPath())
            } else {
                // Validate before replacing any files. A killed process can retry on the next boot.
                if (!wheels.exists()) check(wheels.mkdir())
                for (name in files) {
                    Files.move(File(module, name).toPath(), File(target, name).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                }
            }
        } finally {
            staging.deleteRecursively()
        }
    }
}
