/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.plugins

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

/**
 * 100% On-Device QR Code Renderer, Zero-Permission Gallery Saver, Gallery QR Decoder,
 * and Deep-Link Launcher powered by Sol Next's zero-dependency in-house [SolQrEngine]
 * (zero cloud QR services and zero external QR libraries!).
 */
object SolQrCodeUtil {

    /** Renders a crisp styled high-contrast QR code [Bitmap] locally on device via [SolQrEngine]. */
    fun generateQrBitmap(content: String, sizePx: Int = 640): Bitmap? {
        val clean = content.trim()
        if (clean.isEmpty()) return null
        return SolQrEngine.renderStyledQrBitmap(
            content = clean,
            sizePx = sizePx,
            eccLevel = SolQrEngine.EccLevel.M,
            quietZoneModules = 3,
            roundedStyle = true,
        )
    }

    /** Saves a QR bitmap into `Pictures/SolNext` via Android 10+ zero-permission MediaStore. */
    fun saveQrBitmapToGallery(context: Context, bmp: Bitmap, fileName: String): Boolean = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SolNext")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return@runCatching false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Throwable) {
            resolver.delete(uri, null, null)
            false
        }
    }.getOrDefault(false)

    /** Decodes any QR code image picked from the user's photo gallery completely offline via [SolQrEngine]. */
    fun decodeQrFromUri(context: Context, uri: Uri): String? = runCatching {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
        val maxSide = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        var sample = 1
        while (maxSide / sample > 1280) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return@runCatching null
        try {
            SolQrEngine.decodeQrBitmap(bmp)?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }.getOrNull()

    /** Opens WeChat (`com.tencent.mm`) directly so the user can scan the saved QR from gallery on a single phone. */
    fun launchWechatApp(context: Context): Boolean = runCatching {
        val launch = context.packageManager.getLaunchIntentForPackage("com.tencent.mm")
            ?: return@runCatching false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        true
    }.getOrDefault(false)

    /** Opens Feishu's official `verification_uri_complete` directly (triggers Feishu app authorization on the same phone). */
    fun openAuthorizationUrl(context: Context, url: String): Boolean = runCatching {
        val clean = url.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) return@runCatching false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
