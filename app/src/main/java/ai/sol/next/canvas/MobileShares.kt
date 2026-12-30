// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import ai.sol.next.skydive.CodexVoiceHandoffs
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Snapshots come from the granted stream, never from a path supplied by a web page.
// All originals remain available in the workspace even if the editor rejects an image.
internal class MobileInlineImage(val name: String, val mime: String, val parts: List<String>)
internal class MobileImportedFile(val reference: String, val image: MobileInlineImage?)
internal class MobileShareDraft(owner: String, path: String, private val text: String?, files: List<MobileImportedFile>) {
    private fun compose(items: List<MobileImportedFile>) = listOfNotNull(text?.takeIf { it.isNotBlank() })
        .plus(items.map { mobileImportReference(it.reference) }).joinToString("\n")
    val item = CodexVoiceHandoffs.Item(UUID.randomUUID().toString(), owner, path, compose(files))
    val images = files.mapNotNull { it.image }
    val caption = compose(files.filter { it.image == null })
}

private const val INLINE_BYTES = 6 * 1024 * 1024
private const val PART_BYTES = 192 * 1024
private const val MAX_INLINE_IMAGES = 8

internal fun mobileShareImageType(mime: String?, name: String): String? {
    val byName = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "" -> null
        else -> return null
    }
    return when (val byType = mime?.substringBefore(';')?.trim()?.lowercase()) {
        null, "", "application/octet-stream", "image/*" -> byName
        "image/png", "image/jpeg", "image/webp" -> byType.takeIf { byName == null || byName == it }
        else -> null
    }
}

internal fun mobileShareImageAllowed(expected: String, decoded: String?, width: Int, height: Int, remaining: Long) =
    expected == decoded && expected in setOf("image/jpeg", "image/png", "image/webp") &&
        width in 1..8192 && height in 1..8192 && width.toLong() * height <= minOf(remaining, 20_000_000L)

private class ShareImageBudget {
    var remaining = INLINE_BYTES
        private set
    private var pixels = 32_000_000L
    private var count = 0
    fun canRead() = remaining > 0 && pixels > 0 && count < MAX_INLINE_IMAGES

    fun image(name: String, type: String, bytes: ByteArray): MobileInlineImage? {
        if (!canRead() || bytes.size !in 1..remaining) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (_: RuntimeException) { return null }
        if (!mobileShareImageAllowed(type, bounds.outMimeType, bounds.outWidth, bounds.outHeight, pixels)) return null
        remaining -= bytes.size
        pixels -= bounds.outWidth.toLong() * bounds.outHeight
        count++
        val parts = (bytes.indices step PART_BYTES).map { offset ->
            Base64.encodeToString(bytes, offset, minOf(PART_BYTES, bytes.size - offset), Base64.NO_WRAP)
        }
        return MobileInlineImage(if ('.' in name) name else name + "." + type.substringAfter('/'), type, parts)
    }
}

// Android can repeat a provider URI in a drag. Check the original batch limit
// first, then reserve inline slots once per source, never per display name.
internal fun <T> mobileShareSources(sources: List<T>): List<T> {
    require(sources.size in 1..20)
    return sources.distinct()
}

/** Copy only externally granted content to this signed-in user's workspace. Never auto-send. */
internal suspend fun importChatShares(context: Context, workspace: File, uris: List<Uri>): List<MobileImportedFile> =
    withContext(Dispatchers.IO) {
        val sources = mobileShareSources(uris)
        require(sources.all {
            it.scheme == "content" && !it.authority.isNullOrBlank() &&
                it.authority?.substringAfterLast('@') != context.packageName + ".updatefiles"
        })
        val images = ShareImageBudget()
        val root = workspace.canonicalFile
        val directory = File(root, "shared-" + UUID.randomUUID().toString().take(12))
        check(directory.mkdir() && directory.canonicalFile.parentFile == root)
        val resolver = context.contentResolver
        var remaining = 100L * 1024 * 1024
        val buffer = ByteArray(64 * 1024)
        try {
            sources.mapIndexed { index, uri ->
                ensureActive()
                val label = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull().orEmpty()
                val safe = mobileShareName(label, index)
                val file = File(directory, safe)
                val type = if (images.canRead()) mobileShareImageType(
                    runCatching { resolver.getType(uri) }.getOrNull(), safe
                ) else null
                var captured = if (type != null) ByteArrayOutputStream() else null
                checkNotNull(resolver.openInputStream(uri)).use { input ->
                    check(directory.canonicalFile == directory && file.canonicalFile == file)
                    Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            remaining -= read
                            require(remaining >= 0)
                            output.write(buffer, 0, read)
                            captured?.let { copy ->
                                if (copy.size() + read <= images.remaining) copy.write(buffer, 0, read)
                                else captured = null
                            }
                        }
                    }
                }
                ensureActive()
                val preview = if (type != null) captured?.let { images.image(safe, type, it.toByteArray()) } else null
                MobileImportedFile(directory.name + "/" + safe, preview)
            }
        } catch (e: Throwable) {
            directory.deleteRecursively()
            throw e
        }
    }

internal fun mobileShareName(label: String, index: Int): String {
    val safe = label.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").trim('.').ifEmpty { "file" }
    return "${index + 1}-" + if (safe.length <= 64) safe else safe.take(44) + "_" + safe.takeLast(18)
}
