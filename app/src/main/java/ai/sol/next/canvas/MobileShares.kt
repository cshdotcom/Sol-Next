// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Copy only externally granted content to this signed-in user's workspace. Never auto-send. */
internal suspend fun importChatShares(context: Context, workspace: File, uris: List<Uri>): List<String> =
    withContext(Dispatchers.IO) {
        require(uris.size in 1..20 && uris.all { it.scheme == "content" && !it.authority.isNullOrBlank() })
        val root = workspace.canonicalFile
        val directory = File(root, "shared-" + UUID.randomUUID().toString().take(12))
        check(directory.mkdir() && directory.canonicalFile.parentFile == root)
        val resolver = context.contentResolver
        var remaining = 100L * 1024 * 1024
        val buffer = ByteArray(64 * 1024)
        try {
            uris.mapIndexed { index, uri ->
                ensureActive()
                val label = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull().orEmpty()
                val safe = mobileShareName(label, index)
                val file = File(directory, safe)
                check(file.createNewFile() && file.canonicalFile == file)
                checkNotNull(resolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { output ->
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            remaining -= read
                            require(remaining >= 0)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                directory.name + "/" + safe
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
