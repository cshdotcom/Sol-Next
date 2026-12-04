/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.hub

import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import ai.sol.next.plugins.SolQrEngine
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Pure Android Canvas + on-device QR Viral Share Poster Engine for Sol Next.
 *
 * Renders 1080×1350 warm sculpted Orbit rose-ivory share cards with an embedded scannable QR code
 * via [SolQrEngine.renderStyledQrBitmap], writes the PNG under the manifest-authorized
 * `FileProvider` cache directory (`cacheDir/exports/share_posters`), and launches Android's native
 * `ACTION_SEND` chooser — automatically falling back to `text/plain` sharing if rendering or URI
 * export fails so it never crashes.
 */
object SolSharePosterEngine {

    const val SOL_LANDING_URL = "https://chongyangzhang92-hub.github.io/Sol-Next/"
    const val POSTER_WIDTH_PX = 1080
    const val POSTER_HEIGHT_PX = 1350

    private const val SHARE_CACHE_SUBDIR = "exports/share_posters"
    private const val MAX_CACHED_POSTERS = 12

    // Warm Sculpted Orbit Rose-Ivory Palette
    private const val COLOR_BG_TOP = 0xFFFFF8FA.toInt()
    private const val COLOR_BG_MID = 0xFFFDEEF3.toInt()
    private const val COLOR_BG_BOTTOM = 0xFFFBE4EC.toInt()
    private const val COLOR_CARD_BG = 0xFFFFFCFD.toInt()
    private const val COLOR_INNER_PANEL = 0xFFFFF5F8.toInt()
    private const val COLOR_CARD_BORDER = 0xFFF2CEDB.toInt()
    private const val COLOR_ACCENT = 0xFFC83E6B.toInt()
    private const val COLOR_ACCENT_SOFT = 0xFFFFEAF1.toInt()
    private const val COLOR_ACCENT_DEEP = 0xFF8F1D45.toInt()
    private const val COLOR_INK_PRIMARY = 0xFF2A161F.toInt()
    private const val COLOR_INK_BODY = 0xFF452834.toInt()
    private const val COLOR_INK_MUTED = 0xFF7C5C69.toInt()
    private const val COLOR_DIVIDER = 0xFFF3D5DF.toInt()

    internal data class PosterContent(
        val kindSlug: String,
        val badgeLabel: String,
        val iconEmoji: String,
        val title: String,
        val subtitle: String,
        val body: String,
        val tags: List<String>,
        val qrUrl: String,
        val shareCaption: String,
        val chooserTitle: String,
        val isZh: Boolean,
    )

    /** Renders and shares a Flash Mini-App poster synchronously (safe fallback to text/plain). */
    fun shareMiniAppPoster(
        context: Context,
        appItem: SolFlashMiniApp,
        isZh: Boolean,
    ): Boolean {
        val payload = buildMiniAppPosterContent(appItem, isZh)
        return launchPosterShare(context, preparePosterUri(context, payload), payload)
    }

    /** Renders and shares an Open-Source Plugin poster synchronously (safe fallback to text/plain). */
    fun sharePluginPoster(
        context: Context,
        plugin: SolPluginPlazaSpec.SolPluginManifest,
        isZh: Boolean,
    ): Boolean {
        val payload = buildPluginPosterContent(plugin, isZh)
        return launchPosterShare(context, preparePosterUri(context, payload), payload)
    }

    /** Renders and shares a Global Square post poster synchronously (safe fallback to text/plain). */
    fun shareSquarePostPoster(
        context: Context,
        post: SolSocialSquareClient.SocialPost,
        isZh: Boolean,
    ): Boolean {
        val payload = buildSquarePostPosterContent(post, isZh)
        return launchPosterShare(context, preparePosterUri(context, payload), payload)
    }

    /** Coroutine-friendly variant for Compose buttons (renders PNG off-main, launches chooser on Main). */
    suspend fun shareMiniAppPosterAsync(
        context: Context,
        appItem: SolFlashMiniApp,
        isZh: Boolean,
    ): Boolean {
        val payload = buildMiniAppPosterContent(appItem, isZh)
        val uri = withContext(Dispatchers.IO) { preparePosterUri(context, payload) }
        return withContext(Dispatchers.Main) { launchPosterShare(context, uri, payload) }
    }

    /** Coroutine-friendly variant for Compose buttons (renders PNG off-main, launches chooser on Main). */
    suspend fun sharePluginPosterAsync(
        context: Context,
        plugin: SolPluginPlazaSpec.SolPluginManifest,
        isZh: Boolean,
    ): Boolean {
        val payload = buildPluginPosterContent(plugin, isZh)
        val uri = withContext(Dispatchers.IO) { preparePosterUri(context, payload) }
        return withContext(Dispatchers.Main) { launchPosterShare(context, uri, payload) }
    }

    /** Coroutine-friendly variant for Compose buttons (renders PNG off-main, launches chooser on Main). */
    suspend fun shareSquarePostPosterAsync(
        context: Context,
        post: SolSocialSquareClient.SocialPost,
        isZh: Boolean,
    ): Boolean {
        val payload = buildSquarePostPosterContent(post, isZh)
        val uri = withContext(Dispatchers.IO) { preparePosterUri(context, payload) }
        return withContext(Dispatchers.Main) { launchPosterShare(context, uri, payload) }
    }

    internal fun buildMiniAppPosterContent(
        appItem: SolFlashMiniApp,
        isZh: Boolean,
    ): PosterContent {
        val cleanTitle = appItem.title.trim().ifBlank { if (isZh) "Sol 闪应用" else "Sol Flash Mini-App" }
        val cleanDesc = appItem.description.trim().ifBlank {
            if (isZh) "在 Sol Next 中一句话即时生成的专属互动小应用，离线沙盒永久可用。"
            else "An interactive mobile mini-app built in seconds inside Sol Next's offline sandbox."
        }
        val tags = if (isZh) {
            listOf("✨ 一句话生成", "📱 离线沙盒运行", "⚡ 即点即用")
        } else {
            listOf("✨ Built in Seconds", "📱 Offline Sandbox", "⚡ 1-Tap Launch")
        }
        val caption = if (isZh) {
            "我用 Sol Next 做了一个闪应用「$cleanTitle」— $cleanDesc\n免费开源 Android 原生 AI 智能体：$SOL_LANDING_URL"
        } else {
            "I built \"$cleanTitle\" in seconds with Sol Next — $cleanDesc\nTry the open-source Android native AI agent: $SOL_LANDING_URL"
        }
        return PosterContent(
            kindSlug = "miniapp",
            badgeLabel = if (isZh) "闪应用工坊 · Flash Mini-App" else "Flash Mini-App Studio",
            iconEmoji = appItem.icon.trim().ifBlank { "✨" },
            title = cleanTitle,
            subtitle = if (isZh) "Sol Next 端侧闪应用 · 本机沙盒持久保存" else "Created on-device with Sol Next",
            body = cleanDesc,
            tags = tags,
            qrUrl = SOL_LANDING_URL,
            shareCaption = caption,
            chooserTitle = if (isZh) "分享闪应用海报" else "Share Mini-App Poster",
            isZh = isZh,
        )
    }

    internal fun buildPluginPosterContent(
        plugin: SolPluginPlazaSpec.SolPluginManifest,
        isZh: Boolean,
    ): PosterContent {
        val cleanName = plugin.name.trim().ifBlank { plugin.id }
        val cleanBody = plugin.tagline.trim().ifBlank { plugin.description.trim() }.ifBlank {
            if (isZh) "Sol Next 开源插件生态扩展，支持一键安装到对话与任务引擎。"
            else "Open-source Sol Next plugin ready for 1-tap installation."
        }
        val subtitle = "${plugin.authorName.ifBlank { "Sol Community" }} (${plugin.authorHandle.ifBlank { "@sol_dev" }}) · v${plugin.version} · ↓${plugin.downloads} · ★${plugin.stars}"
        val tags = buildList {
            plugin.slashCommands.take(2).forEach { add(it) }
            if (plugin.mcpEndpointUrl.isNotBlank()) add(if (isZh) "MCP 远端集成" else "Remote MCP")
            if (plugin.verified) add(if (isZh) "官方认证" else "Verified")
            if (isEmpty()) add(if (isZh) "Apache-2.0 开源插件" else "Apache-2.0 Open Plugin")
        }.take(3)
        val qrTarget = plugin.repoUrl.trim().takeIf { it.startsWith("https://", ignoreCase = true) } ?: SOL_LANDING_URL
        val caption = if (isZh) {
            "推荐 Sol Next 开源插件「$cleanName」：$cleanBody\n开源主页与插件广场：$SOL_LANDING_URL"
        } else {
            "Check out \"$cleanName\" on Sol Next Open-Source Plugin Plaza — $cleanBody\nExplore Sol Next: $SOL_LANDING_URL"
        }
        return PosterContent(
            kindSlug = "plugin",
            badgeLabel = if (isZh) "开源插件广场 · Plugin Plaza" else "Open-Source Plugin Plaza",
            iconEmoji = plugin.iconEmoji.trim().ifBlank { "🧩" },
            title = cleanName,
            subtitle = subtitle,
            body = cleanBody,
            tags = tags,
            qrUrl = qrTarget,
            shareCaption = caption,
            chooserTitle = if (isZh) "分享开源插件海报" else "Share Plugin Poster",
            isZh = isZh,
        )
    }

    internal fun buildSquarePostPosterContent(
        post: SolSocialSquareClient.SocialPost,
        isZh: Boolean,
    ): PosterContent {
        val authorTitle = post.authorName.trim().ifBlank { if (isZh) "Sol 探索者" else "Sol Creator" }
        val handle = post.authorHandle.trim().ifBlank { "@sol_user" }
        val statsLine = "$handle · ❤️ ${post.likeCount} · 🔁 ${post.repostCount} · 💬 ${post.replyCount}"
        val bodyText = buildString {
            append(post.content.trim())
            post.pluginCard?.let { card ->
                append("\n\n")
                append(if (isZh) "🧩 附带插件：${card.name} — ${card.tagline}" else "🧩 Featured Plugin: ${card.name} — ${card.tagline}")
            }
        }
        val tags = post.tags.take(3).ifEmpty {
            listOf(if (isZh) "#SolNext" else "#SolNext", if (isZh) "#Sol全球广场" else "#GlobalSquare")
        }
        val snippet = post.content.trim().replace('\n', ' ').take(100)
        val caption = if (isZh) {
            "$authorTitle ($handle) 在 Sol 全球广场分享：「$snippet」\n加入 Sol Next 开源社区：$SOL_LANDING_URL"
        } else {
            "$authorTitle ($handle) on Sol Global Square: \"$snippet\"\nJoin Sol Next: $SOL_LANDING_URL"
        }
        return PosterContent(
            kindSlug = "square",
            badgeLabel = if (isZh) "Sol 全球广场 · Global Square" else "Sol Global Square",
            iconEmoji = post.pluginCard?.iconEmoji?.takeIf { it.isNotBlank() } ?: "🌍",
            title = authorTitle,
            subtitle = statsLine,
            body = bodyText,
            tags = tags,
            qrUrl = SOL_LANDING_URL,
            shareCaption = caption,
            chooserTitle = if (isZh) "分享广场动态海报" else "Share Post Poster",
            isZh = isZh,
        )
    }

    internal fun resolveFileProviderAuthorities(packageName: String): List<String> = listOf(
        "$packageName.updatefiles",
        "$packageName.fileprovider",
    )

    private fun preparePosterUri(context: Context, payload: PosterContent): Uri? {
        var bitmap: Bitmap? = null
        return try {
            bitmap = renderPosterBitmap(payload)
            val dir = File(context.cacheDir, SHARE_CACHE_SUBDIR)
            if (!dir.exists()) dir.mkdirs()
            pruneOldPosters(dir)
            val outFile = File(dir, "sol_poster_${payload.kindSlug}_${System.currentTimeMillis()}.png")
            FileOutputStream(outFile).use { fos ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 95, fos)) {
                    return null
                }
                fos.flush()
            }
            val appCtx = context.applicationContext ?: context
            for (authority in resolveFileProviderAuthorities(appCtx.packageName)) {
                val uri = runCatching { FileProvider.getUriForFile(appCtx, authority, outFile) }.getOrNull()
                if (uri != null) return uri
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { bitmap?.recycle() }
        }
    }

    private fun pruneOldPosters(dir: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".png", ignoreCase = true) } ?: return
            if (files.size > MAX_CACHED_POSTERS) {
                files.sortByDescending { it.lastModified() }
                files.drop(MAX_CACHED_POSTERS).forEach { runCatching { it.delete() } }
            }
        }
    }

    private fun launchPosterShare(
        context: Context,
        posterUri: Uri?,
        payload: PosterContent,
    ): Boolean {
        val intent = if (posterUri != null) {
            Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, posterUri)
                putExtra(Intent.EXTRA_SUBJECT, payload.title)
                putExtra(Intent.EXTRA_TEXT, payload.shareCaption)
                clipData = ClipData.newRawUri(payload.chooserTitle, posterUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, payload.title)
                putExtra(Intent.EXTRA_TEXT, payload.shareCaption)
            }
        }
        val chooser = Intent.createChooser(intent, payload.chooserTitle).apply {
            if (posterUri != null) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val primaryLaunched = runCatching {
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
        if (primaryLaunched) return true

        // Final text/plain safety fallback if image intent failed to resolve
        if (posterUri != null) {
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, payload.title)
                putExtra(Intent.EXTRA_TEXT, payload.shareCaption)
            }
            val fallbackChooser = Intent.createChooser(fallback, payload.chooserTitle).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(fallbackChooser)
                true
            }.getOrDefault(false)
        }
        return false
    }

    /**
     * Pure Android Canvas renderer producing a 1080×1350 sculpted Orbit rose-ivory poster bitmap.
     */
    internal fun renderPosterBitmap(payload: PosterContent): Bitmap {
        val w = POSTER_WIDTH_PX
        val h = POSTER_HEIGHT_PX
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)

        // 1. Warm Rose-Ivory Orbit Gradient Backdrop + Subtle Luminous Halos
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                w.toFloat(),
                h.toFloat(),
                intArrayOf(COLOR_BG_TOP, COLOR_BG_MID, COLOR_BG_BOTTOM),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val topGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                w * 0.86f,
                h * 0.12f,
                420f,
                intArrayOf(0x36C83E6B, 0x00C83E6B),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(w * 0.86f, h * 0.12f, 420f, topGlowPaint)

        val bottomGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                w * 0.16f,
                h * 0.88f,
                380f,
                intArrayOf(0x2EF4A261, 0x00F4A261),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(w * 0.16f, h * 0.88f, 380f, bottomGlowPaint)

        // 2. Main Sculpted Orbit Ivory Card with Soft Shadow & Rose Hairline
        val cardLeft = 58f
        val cardTop = 64f
        val cardRight = w - 58f
        val cardBottom = h - 64f
        val cardRect = RectF(cardLeft, cardTop, cardRight, cardBottom)
        val cardRadius = 48f

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x16C83E6B
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(
            RectF(cardLeft + 4f, cardTop + 14f, cardRight + 4f, cardBottom + 16f),
            cardRadius,
            cardRadius,
            shadowPaint,
        )

        val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CARD_BG
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardFillPaint)

        val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CARD_BORDER
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardStrokePaint)

        val innerLeft = cardLeft + 56f
        val innerRight = cardRight - 56f
        val contentWidth = innerRight - innerLeft

        // 3. Top Header Bar: Brand Pill + Category Pill
        var cursorY = cardTop + 56f
        val brandPillText = "SOL NEXT"
        val brandTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val brandW = brandTextPaint.measureText(brandPillText) + 46f
        val brandH = 54f
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_ACCENT }
        canvas.drawRoundRect(
            RectF(innerLeft, cursorY, innerLeft + brandW, cursorY + brandH),
            brandH / 2f,
            brandH / 2f,
            accentPaint,
        )
        drawCenteredTextY(canvas, brandPillText, innerLeft + 23f, cursorY + brandH / 2f, brandTextPaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_ACCENT_DEEP
            textSize = 24f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val badgeText = ellipsizeSingleLine(payload.badgeLabel, badgePaint, contentWidth - brandW - 24f)
        val badgeW = badgePaint.measureText(badgeText) + 38f
        val softPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_ACCENT_SOFT }
        val badgeLeft = innerRight - badgeW
        canvas.drawRoundRect(
            RectF(badgeLeft, cursorY, innerRight, cursorY + brandH),
            brandH / 2f,
            brandH / 2f,
            softPillPaint,
        )
        drawCenteredTextY(canvas, badgeText, badgeLeft + 19f, cursorY + brandH / 2f, badgePaint)

        cursorY += brandH + 46f

        // 4. Hero Emblem + Title + Subtitle
        val emblemSize = 112f
        val emblemRect = RectF(innerLeft, cursorY, innerLeft + emblemSize, cursorY + emblemSize)
        canvas.drawRoundRect(emblemRect, 30f, 30f, softPillPaint)
        canvas.drawRoundRect(emblemRect, 30f, 30f, cardStrokePaint)

        val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 56f
            textAlign = Paint.Align.CENTER
        }
        drawCenteredTextY(
            canvas,
            payload.iconEmoji,
            emblemRect.centerX(),
            emblemRect.centerY(),
            emojiPaint,
        )

        val titleLeft = innerLeft + emblemSize + 28f
        val titleMaxW = innerRight - titleLeft
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_PRIMARY
            textSize = 48f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val titleLines = wrapText(payload.title, titlePaint, titleMaxW, maxLines = 2)
        var titleY = cursorY + 46f
        for (line in titleLines) {
            canvas.drawText(line, titleLeft, titleY, titlePaint)
            titleY += 58f
        }

        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_MUTED
            textSize = 25f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val subLine = ellipsizeSingleLine(payload.subtitle, subtitlePaint, titleMaxW)
        canvas.drawText(subLine, titleLeft, maxOf(titleY - 12f, cursorY + emblemSize - 6f), subtitlePaint)

        cursorY = maxOf(cursorY + emblemSize, titleY + 14f) + 34f

        // 5. Sculpted Rose-Ivory Content Panel
        val footerTop = cardBottom - 340f
        val tagsAreaHeight = if (payload.tags.isNotEmpty()) 68f else 0f
        val panelBottom = (footerTop - tagsAreaHeight - 28f).coerceAtLeast(cursorY + 210f)
        val panelRect = RectF(innerLeft, cursorY, innerRight, panelBottom)
        val panelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_INNER_PANEL }
        canvas.drawRoundRect(panelRect, 32f, 32f, panelFillPaint)
        canvas.drawRoundRect(panelRect, 32f, 32f, cardStrokePaint)

        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_BODY
            textSize = 33f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val bodyPad = 38f
        val bodyLineHeight = 50f
        val availLines = (((panelBottom - cursorY - bodyPad * 2f) / bodyLineHeight).toInt()).coerceIn(3, 8)
        val bodyLines = wrapText(payload.body, bodyPaint, contentWidth - bodyPad * 2f, maxLines = availLines)
        var bodyY = cursorY + bodyPad + 32f
        for (line in bodyLines) {
            canvas.drawText(line, innerLeft + bodyPad, bodyY, bodyPaint)
            bodyY += bodyLineHeight
        }

        // 6. Highlight Pill Tags
        if (payload.tags.isNotEmpty()) {
            val tagY = panelBottom + 20f
            val tagH = 48f
            val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = COLOR_ACCENT_DEEP
                textSize = 23f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            var tagX = innerLeft
            for (tag in payload.tags.take(3)) {
                val cleanTag = tag.trim().take(24)
                if (cleanTag.isEmpty()) continue
                val tw = tagPaint.measureText(cleanTag) + 34f
                if (tagX + tw > innerRight) break
                canvas.drawRoundRect(
                    RectF(tagX, tagY, tagX + tw, tagY + tagH),
                    tagH / 2f,
                    tagH / 2f,
                    softPillPaint,
                )
                drawCenteredTextY(canvas, cleanTag, tagX + 17f, tagY + tagH / 2f, tagPaint)
                tagX += tw + 14f
            }
        }

        // 7. Divider + Footer CTA & On-Device QR Code
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_DIVIDER
            strokeWidth = 2f
        }
        canvas.drawLine(innerLeft, footerTop, innerRight, footerTop, dividerPaint)

        val qrBoxSize = 248f
        val qrBoxLeft = innerRight - qrBoxSize
        val qrBoxTop = footerTop + 34f
        val qrBoxRect = RectF(qrBoxLeft, qrBoxTop, innerRight, qrBoxTop + qrBoxSize)
        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawRoundRect(qrBoxRect, 26f, 26f, whitePaint)
        canvas.drawRoundRect(qrBoxRect, 26f, 26f, cardStrokePaint)

        val qrBitmap = runCatching {
            SolQrEngine.renderStyledQrBitmap(
                content = payload.qrUrl,
                sizePx = 220,
                foregroundColor = COLOR_INK_PRIMARY,
                backgroundColor = Color.WHITE,
                roundedStyle = true,
                centerLabel = "SOL",
            )
        }.getOrNull()
        if (qrBitmap != null) {
            try {
                val pad = 14f
                canvas.drawBitmap(
                    qrBitmap,
                    null,
                    RectF(qrBoxLeft + pad, qrBoxTop + pad, innerRight - pad, qrBoxTop + qrBoxSize - pad),
                    Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
                )
            } finally {
                runCatching { qrBitmap.recycle() }
            }
        }

        val ctaMaxW = qrBoxLeft - innerLeft - 32f
        val ctaHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_PRIMARY
            textSize = 37f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val ctaHead = if (payload.isZh) "扫码免费体验 Sol Next" else "Scan to Try Sol Next"
        canvas.drawText(ellipsizeSingleLine(ctaHead, ctaHeadPaint, ctaMaxW), innerLeft, qrBoxTop + 56f, ctaHeadPaint)

        val ctaSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_MUTED
            textSize = 25f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val ctaSub = if (payload.isZh) {
            "开源原生 Android 智能体\n一句话闪应用 · 多屏并行 · 开源插件生态"
        } else {
            "Open-Source Android Native AI Agent\nInstant Mini-Apps · Multi-Screen · Open Plugins"
        }
        val subLines = wrapText(ctaSub, ctaSubPaint, ctaMaxW, maxLines = 3)
        var subY = qrBoxTop + 106f
        for (sl in subLines) {
            canvas.drawText(sl, innerLeft, subY, ctaSubPaint)
            subY += 36f
        }

        val urlText = "chongyangzhang92-hub.github.io/Sol-Next"
        val urlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_ACCENT
            textSize = 21f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val urlClean = ellipsizeSingleLine(urlText, urlPaint, ctaMaxW - 28f)
        val urlPillW = urlPaint.measureText(urlClean) + 28f
        val urlPillTop = qrBoxTop + qrBoxSize - 48f
        canvas.drawRoundRect(
            RectF(innerLeft, urlPillTop, innerLeft + urlPillW, urlPillTop + 42f),
            21f,
            21f,
            softPillPaint,
        )
        drawCenteredTextY(canvas, urlClean, innerLeft + 14f, urlPillTop + 21f, urlPaint)

        return bitmap
        } catch (t: Throwable) {
            runCatching { bitmap.recycle() }
            throw t
        }
    }

    private fun drawCenteredTextY(canvas: Canvas, text: String, x: Float, centerY: Float, paint: Paint) {
        val fm = paint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, x, baseline, paint)
    }

    private fun ellipsizeSingleLine(text: String, paint: Paint, maxWidth: Float): String {
        val clean = text.replace('\n', ' ').trim()
        if (maxWidth <= 0f || paint.measureText(clean) <= maxWidth) return clean
        val ellipsis = "…"
        var end = clean.length
        while (end > 1 && paint.measureText(clean.substring(0, end) + ellipsis) > maxWidth) {
            end--
        }
        return clean.substring(0, end).trimEnd() + ellipsis
    }

    /** Clean hybrid CJK + Latin word/character wrapper with bounded lines & graceful ellipsis. */
    private fun wrapText(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        if (text.isBlank() || maxWidth <= 0f || maxLines <= 0) return emptyList()
        val lines = mutableListOf<String>()
        val paragraphs = text.replace("\r", "").split('\n')
        for ((pIdx, rawPara) in paragraphs.withIndex()) {
            val para = rawPara.trim()
            if (para.isEmpty()) {
                if (lines.isNotEmpty() && lines.size < maxLines) lines += ""
                continue
            }
            var start = 0
            while (start < para.length) {
                val remaining = para.substring(start)
                if (lines.size == maxLines - 1) {
                    val hasMore = pIdx < paragraphs.lastIndex || paint.measureText(remaining) > maxWidth
                    lines += if (hasMore) ellipsizeSingleLine(remaining, paint, maxWidth) else remaining
                    return lines
                }
                val count = paint.breakText(remaining, true, maxWidth, null).coerceAtLeast(1)
                var breakAt = count
                if (count < remaining.length) {
                    val nextChar = remaining[count]
                    val currChar = remaining[count - 1]
                    // Avoid splitting an ASCII word mid-word when a space is nearby
                    if (currChar.code in 33..126 && nextChar.code in 33..126) {
                        val lastSpace = remaining.lastIndexOf(' ', count - 1)
                        if (lastSpace > count / 2) {
                            breakAt = lastSpace
                        }
                    }
                }
                lines += remaining.substring(0, breakAt).trimEnd()
                start += breakAt
                while (start < para.length && para[start] == ' ') start++
            }
        }
        return lines.take(maxLines)
    }
}
