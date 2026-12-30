// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenServices
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One user-initiated camera result. The camera never gets the URI that is given to the editor. */
internal class MobileCameraDraft private constructor(
    private val app: SolNextApp, private val input: File, val output: Uri,
) {
    fun discard() {
        runCatching { app.revokeUriPermission(output, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        input.delete()
    }

    suspend fun normalized(): Uri? = withContext(Dispatchers.IO) {
        if (!input.isFile || input.length() !in 1L..32L * 1024 * 1024) return@withContext null
        val bitmap = SpokenServices.picture(app, output)
        try {
            val prepared = temporary(app)
            // Decode orientation first and write only pixels, never camera GPS or EXIF.
            prepared.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            check(prepared.length() in 1L..6L * 1024 * 1024)
            uri(app, prepared)
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        internal fun accepts(types: List<String>): Boolean = types.isEmpty() || types.any { field ->
            field.split(',').any { it.trim().lowercase() in setOf("", "*/*", "image/*", "image/jpeg", ".jpeg", ".jpg") }
        }

        internal fun sameDestination(original: String, live: String?, generation: Int, current: Int) =
            generation == current && original.isNotBlank() && original == live

        private const val TTL = 15 * 60_000L
        private fun uri(app: SolNextApp, file: File) =
            FileProvider.getUriForFile(app, app.packageName + ".updatefiles", file)

        private fun temporary(app: SolNextApp): File {
            val base = File(app.cacheDir, "exports/camera-drafts")
            check(base.mkdirs() || base.isDirectory)
            val cutoff = System.currentTimeMillis() - TTL
            base.listFiles()?.filter { it.name.startsWith("capture-") && it.lastModified() < cutoff }?.forEach { it.delete() }
            val file = File.createTempFile("capture-", ".jpg", base)
            app.appScope.launch(Dispatchers.IO) { delay(TTL); file.delete() }
            return file
        }

        fun prepare(app: SolNextApp): MobileCameraDraft {
            val file = temporary(app)
            return MobileCameraDraft(app, file, uri(app, file))
        }
    }
}
