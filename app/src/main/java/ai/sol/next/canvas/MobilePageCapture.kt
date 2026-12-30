// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Draw just the active page viewport, without capturing other windows or
 * writing the page to the clipboard, storage or an external service. */
internal suspend fun captureMobilePage(view: WebView): String? {
    val width = view.width
    val height = view.height
    if (width < 2 || height < 2) return null
    val scale = minOf(1f, 1536f / maxOf(width, height))
    var bitmap: Bitmap? = null
    return try {
        val frame = Bitmap.createBitmap(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        bitmap = frame
        val canvas = Canvas(frame)
        canvas.drawColor(Color.WHITE)
        canvas.scale(scale, scale)
        view.draw(canvas)
        withContext(Dispatchers.Default) {
            val bytes = ByteArrayOutputStream()
            for (quality in intArrayOf(90, 74, 52)) {
                bytes.reset()
                if (frame.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= 480 * 1024)
                    return@withContext Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }
            null
        }
    } catch (_: RuntimeException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    } finally {
        bitmap?.recycle()
    }
}
