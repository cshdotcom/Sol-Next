// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import java.io.File
import java.io.FileDescriptor
import java.io.OutputStream
import java.util.UUID
import kotlin.math.min
import kotlin.math.sqrt

/** Call from a worker thread. No URI handling, link following or persistent files. */
internal object ChatPdfAttachment {
    private const val INPUT_BYTES = 5 * 1024 * 1024
    private const val OUTPUT_BYTES = 350 * 1024
    private const val MAX_PAGES = 3
    private const val MAX_CHARS = 12_000
    private const val MAX_PIXELS = 1_350_000
    private const val JPEG = "data:image/jpeg;base64,"
    private val magic = "%PDF-".toByteArray(Charsets.US_ASCII)

    fun extract(bytes: ByteArray, vision: Boolean): List<String> {
        if (bytes.size !in 8..INPUT_BYTES || magic.indices.any { bytes[it] != magic[it] }) return emptyList()
        if (!vision && Build.VERSION.SDK_INT < 35) return emptyList()
        return try {
            descriptor(bytes).use { source ->
                // PdfRenderer owns source on success. The outer use also covers constructor failure.
                PdfRenderer(source).use { renderer -> readPages(renderer, vision) }
            }
        } catch (_: Exception) {
            // Invalid, encrypted, unsupported, or denied by the local filesystem.
            emptyList()
        } catch (_: OutOfMemoryError) {
            // A small compressed PDF can contain a very large native text layer.
            emptyList()
        }
    }

    private fun descriptor(bytes: ByteArray): ParcelFileDescriptor {
        val fd = if (Build.VERSION.SDK_INT >= 30) {
            try {
                Os.memfd_create("chat-pdf", OsConstants.MFD_CLOEXEC)
            } catch (_: ErrnoException) {
                privateFile()
            }
        } else privateFile()
        try {
            // Positional writes leave the seekable descriptor at offset zero.
            var written = 0
            while (written < bytes.size) {
                val count = Os.pwrite(fd, bytes, written, bytes.size - written, written.toLong())
                check(count > 0)
                written += count
            }
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }

    private fun privateFile(): FileDescriptor {
        val dir = File(checkNotNull(System.getProperty("java.io.tmpdir"))).canonicalFile
        val stat = Os.stat(dir.path)
        check(dir.name == "cache" && (dir.path.startsWith("/data/") || dir.path.startsWith("/mnt/expand/")))
        check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid())
        check((stat.st_mode and OsConstants.S_IWOTH) == 0)
        val path = File(dir, ".pdf-${UUID.randomUUID()}").path
        val flags = OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_EXCL or
            OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW
        val fd = Os.open(path, flags, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        try {
            Os.remove(path) // Unlink the empty regular file before writing a single byte.
            return fd
        } catch (failure: ErrnoException) {
            Os.close(fd)
            throw failure
        }
    }

    private fun readPages(renderer: PdfRenderer, vision: Boolean): List<String> {
        val total = renderer.pageCount
        val limit = min(total, MAX_PAGES)
        val parts = ArrayList<String>(MAX_PAGES + 1)
        val missing = mutableListOf<Int>()
        var remaining = OUTPUT_BYTES - 512 // Page labels and final omissions notice.
        for (index in 0 until limit) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val part = try {
                renderer.openPage(index).use { page ->
                    val text = if (Build.VERSION.SDK_INT >= 35) {
                        try { text(page, index + 1) } catch (_: Exception) { null }
                    } else null
                    text ?: if (vision) image(page, remaining / (limit - index)) else null
                }
            } catch (_: Exception) {
                null
            }
            if (part == null) {
                missing.add(index + 1)
            } else {
                parts.add(part)
                remaining -= if (part.startsWith(JPEG)) part.length else part.toByteArray().size
            }
        }
        if (parts.isEmpty()) return emptyList()
        if (total > limit || missing.isNotEmpty()) {
            parts.add(buildString {
                append("[PDF 共 ${total} 页。")
                if (total > limit) append("仅解析到第 ${limit} 页，后续页面未包含。")
                if (missing.isNotEmpty()) append("第 ${missing.joinToString("、")} 页未能提取，已跳过。")
                append(']')
            })
        }
        return parts
    }

    @TargetApi(35)
    private fun text(page: PdfRenderer.Page, number: Int): String? {
        val out = StringBuilder()
        var truncated = false
        for ((index, block) in page.textContents.withIndex()) {
            if (index >= 4096 || out.length >= MAX_CHARS) {
                truncated = true
                break
            }
            val raw = block.text
            if (raw.isEmpty()) continue
            if (out.isNotEmpty()) out.append('\n')
            val end = min(MAX_CHARS - out.length, raw.length)
            out.append(raw, 0, end)
            if (end < raw.length) {
                if (out.lastOrNull()?.isHighSurrogate() == true) out.setLength(out.length - 1)
                truncated = true
                break
            }
        }
        val content = out.toString().replace('\u0000', ' ').trim()
        if (content.isBlank()) return null
        // A text layer starting with a data URI must never be interpreted as a new image.
        return "[PDF 第 ${number} 页]\n$content" + if (truncated) "\n[本页文字已截断]" else ""
    }

    private fun image(page: PdfRenderer.Page, budget: Int): String? {
        val width = page.width
        val height = page.height
        if (width !in 1..32_768 || height !in 1..32_768) return null
        val scale = minOf(2.5, 1440.0 / maxOf(width, height), sqrt(MAX_PIXELS.toDouble() / width / height))
        var bitmap = Bitmap.createBitmap(
            (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            // Include the data URL and base64 padding in the cost, not just the compressed bytes.
            val output = JpegBuffer((budget - JPEG.length) / 4 * 3)
            for (quality in intArrayOf(82, 73, 65, 56)) {
                output.reset()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    output.encoded()?.let { return it }
                }
                if (quality == 56) break
                val smaller = Bitmap.createScaledBitmap(
                    bitmap, (bitmap.width * 7 / 10).coerceAtLeast(1),
                    (bitmap.height * 7 / 10).coerceAtLeast(1), true,
                )
                if (bitmap === smaller) break
                bitmap.recycle()
                bitmap = smaller
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }

    /** Never retain oversized JPEG output or throw across the native encoder callback. */
    private class JpegBuffer(capacity: Int) : OutputStream() {
        private val buffer = ByteArray(capacity)
        private var size = 0
        fun reset() { size = 0 }
        override fun write(value: Int) {
            if (size < buffer.size) buffer[size++] = value.toByte() else size = buffer.size + 1
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > buffer.size - size) {
                size = buffer.size + 1
                return
            }
            bytes.copyInto(buffer, size, offset, offset + length)
            size += length
        }
        fun encoded(): String? = if (size in 1..buffer.size) {
            JPEG + Base64.encodeToString(buffer, 0, size, Base64.NO_WRAP)
        } else null
    }
}
