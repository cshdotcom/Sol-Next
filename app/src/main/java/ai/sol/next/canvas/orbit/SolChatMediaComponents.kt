/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.core.chat.SolConversationStore.PersistedMediaAttachment
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.core.content.FileProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Native Chat-Inline Media Gallery for AI-generated Images & Videos (plus cropped screenshots).
 *
 * - **Images**: Decoded asynchronously off the main thread, rendered directly inside the chat turn
 *   with VisionOS 9.5.1 rounded glass styling, tappable for full-screen pinch-zoom preview.
 * - **Videos**: Extracts real keyframe thumbnail & duration, plays **directly inline inside the
 *   conversation UI** via native Android `VideoView`, plus 1-tap full-screen player with scrubber.
 * - **Productivity Strip**: 1-tap **`📕 发小红书`**, **`🎵 发抖音`**, **`存相册`**, and **`分享`** right below
 *   every generated image or video!
 */
@Composable
internal fun OrbitInlineMediaGallery(
    palette: OrbitPalette,
    mediaList: List<PersistedMediaAttachment>,
    onPublishXiaohongshu: (PersistedMediaAttachment) -> Unit,
    onPublishDouyin: (PersistedMediaAttachment) -> Unit,
    onSaveToGallery: (PersistedMediaAttachment) -> Unit,
    onShareSystem: (PersistedMediaAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (mediaList.isEmpty()) return
    var lightboxImage by remember { mutableStateOf<PersistedMediaAttachment?>(null) }
    var fullScreenVideo by remember { mutableStateOf<PersistedMediaAttachment?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        mediaList.forEach { item ->
            when {
                isDocumentAttachment(item) -> {
                    OrbitInlineDocumentCard(
                        palette = palette,
                        item = item,
                        onShareSystem = { onShareSystem(item) },
                    )
                }
                isVideoAttachment(item) -> {
                    OrbitInlineVideoCard(
                        palette = palette,
                        item = item,
                        onExpandFullScreen = { fullScreenVideo = item },
                        onPublishXiaohongshu = { onPublishXiaohongshu(item) },
                        onPublishDouyin = { onPublishDouyin(item) },
                        onSaveToGallery = { onSaveToGallery(item) },
                        onShareSystem = { onShareSystem(item) },
                    )
                }
                else -> {
                    OrbitInlineImageCard(
                        palette = palette,
                        item = item,
                        onOpenLightbox = { lightboxImage = item },
                        onPublishXiaohongshu = { onPublishXiaohongshu(item) },
                        onPublishDouyin = { onPublishDouyin(item) },
                        onSaveToGallery = { onSaveToGallery(item) },
                        onShareSystem = { onShareSystem(item) },
                    )
                }
            }
        }
    }

    lightboxImage?.let { imgItem ->
        SolFullScreenImageLightbox(
            item = imgItem,
            onDismiss = { lightboxImage = null },
            onPublishXiaohongshu = {
                lightboxImage = null
                onPublishXiaohongshu(imgItem)
            },
            onPublishDouyin = {
                lightboxImage = null
                onPublishDouyin(imgItem)
            },
            onSaveToGallery = { onSaveToGallery(imgItem) },
            onShareSystem = { onShareSystem(imgItem) },
        )
    }

    fullScreenVideo?.let { vidItem ->
        SolFullScreenVideoDialog(
            item = vidItem,
            onDismiss = { fullScreenVideo = null },
            onPublishXiaohongshu = {
                fullScreenVideo = null
                onPublishXiaohongshu(vidItem)
            },
            onPublishDouyin = {
                fullScreenVideo = null
                onPublishDouyin(vidItem)
            },
            onShareSystem = { onShareSystem(vidItem) },
        )
    }
}

internal fun PersistedMediaAttachment.isConversationInputPhoto():Boolean =
    kind.equals("image",true) && (title=="用户上传图片" || fileId.startsWith("attach_") || File(filePath).name.startsWith("attach_"))

/** Photo references belong to the question. Publishing actions apply only to generated media. */
@Composable internal fun UserPhotoRow(photos:List<PersistedMediaAttachment>) {
    var selected by remember(photos) { mutableStateOf<PersistedMediaAttachment?>(null) }
    val lang=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    val label=when(lang){"zh"->"附件";"ru"->"Вложение";else->"Attachment"}
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("turn-input-photos"),
        horizontalArrangement=Arrangement.spacedBy(7.dp,Alignment.End)) {
        photos.forEachIndexed { index,item ->
            var thumb by remember(item.filePath) {mutableStateOf<Bitmap?>(null)}
            LaunchedEffect(item.filePath) {
                thumb=withContext(Dispatchers.IO){decodeScaledBitmap(item.filePath,maxDim=320)}
            }
            Box(Modifier.size(74.dp).clip(RoundedCornerShape(13.dp)).background(Color(0x1A738BA8))
                .clickable(enabled=thumb!=null){selected=item}) {
                thumb?.let { image ->
                    Image(image.asImageBitmap(),"$label ${index+1}",Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
                }
                Text("${index+1}",modifier=Modifier.align(Alignment.BottomStart)
                    .background(Color(0xB317263B),RoundedCornerShape(topEnd=10.dp)).padding(horizontal=7.dp,vertical=2.dp),
                    color=Color.White,fontSize=12.sp)
            }
        }
    }
    selected?.let { item ->
        SolFullScreenImageLightbox(item=item,onDismiss={selected=null},onPublishXiaohongshu={},
            onPublishDouyin={},onSaveToGallery={},onShareSystem={})
    }
}

@Composable
private fun OrbitInlineImageCard(
    palette: OrbitPalette,
    item: PersistedMediaAttachment,
    onOpenLightbox: () -> Unit,
    onPublishXiaohongshu: () -> Unit,
    onPublishDouyin: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareSystem: () -> Unit,
) {
    var bitmap by remember(item.filePath) { mutableStateOf<Bitmap?>(null) }
    var fileMissing by remember(item.filePath) { mutableStateOf(false) }

    LaunchedEffect(item.filePath) {
        val loaded = withContext(Dispatchers.IO) { decodeScaledBitmap(item.filePath, maxDim = 1280) }
        bitmap = loaded
        fileMissing = loaded == null
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.6.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 170.dp, max = 360.dp)
                    .background(if (palette.isDark) Color(0xFF141820) else Color(0xFFF2F5FA))
                    .clickable(enabled = bitmap != null, onClick = onOpenLightbox),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = bitmap
                when {
                    bmp != null -> {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.title.ifBlank { "AI 生成图片" },
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 190.dp, max = 360.dp),
                        )
                    }
                    fileMissing -> {
                        Text(
                            text = "图片文件已移动或清理（${item.title.ifBlank { "图片" }}）",
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    else -> {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("正在加载高清图片…"),
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }

                // Subtle top badges
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0x88000000), Color.Transparent),
                            ),
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MediaOverlayPill(
                        text = buildString {
                            append("🎨 AI 生图")
                            if (item.modelUsed.isNotBlank()) append(" · ${item.modelUsed}")
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    if (item.savedToGallery) {
                        MediaOverlayPill(text = "✓ 已入相册")
                    }
                }

                if (bmp != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp),
                    ) {
                        MediaOverlayPill(text = "点击放大查看")
                    }
                }
            }

            MediaSocialActionRow(
                palette = palette,
                isVideo = false,
                onPublishXiaohongshu = onPublishXiaohongshu,
                onPublishDouyin = onPublishDouyin,
                onSaveToGallery = onSaveToGallery,
                onShareSystem = onShareSystem,
            )
        }
    }
}

@Composable
private fun OrbitInlineVideoCard(
    palette: OrbitPalette,
    item: PersistedMediaAttachment,
    onExpandFullScreen: () -> Unit,
    onPublishXiaohongshu: () -> Unit,
    onPublishDouyin: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareSystem: () -> Unit,
) {
    var thumb by remember(item.filePath) { mutableStateOf<Bitmap?>(null) }
    var durationMs by remember(item.filePath) { mutableLongStateOf(0L) }
    var playingInline by remember(item.filePath) { mutableStateOf(false) }
    var muted by remember(item.filePath) { mutableStateOf(false) }
    val fileExists = remember(item.filePath) { item.filePath.isNotBlank() && File(item.filePath).exists() }

    LaunchedEffect(item.filePath) {
        if (!fileExists) return@LaunchedEffect
        val (bmp, dur) = withContext(Dispatchers.IO) { extractVideoThumbAndDuration(item.filePath) }
        thumb = bmp
        durationMs = dur
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.6.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .background(Color(0xFF0B0E14)),
                contentAlignment = Alignment.Center,
            ) {
                if (playingInline && fileExists) {
                    var videoViewRef by remember(item.filePath) { mutableStateOf<VideoView?>(null) }
                    var mediaPlayerRef by remember(item.filePath) { mutableStateOf<MediaPlayer?>(null) }
                    var playerPrepared by remember(item.filePath) { mutableStateOf(false) }
                    val currentMuted by rememberUpdatedState(muted)

                    LaunchedEffect(muted, mediaPlayerRef, playerPrepared) {
                        if (playerPrepared) {
                            runCatching {
                                val vol = if (muted) 0f else 1f
                                mediaPlayerRef?.setVolume(vol, vol)
                            }
                        }
                    }

                    DisposableEffect(item.filePath) {
                        onDispose {
                            playerPrepared = false
                            mediaPlayerRef = null
                            runCatching { videoViewRef?.stopPlayback() }
                        }
                    }
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                videoViewRef = this
                                setVideoURI(Uri.fromFile(File(item.filePath)))
                                setOnPreparedListener { mp ->
                                    mediaPlayerRef = mp
                                    playerPrepared = true
                                    mp.isLooping = true
                                    val vol = if (currentMuted) 0f else 1f
                                    mp.setVolume(vol, vol)
                                    start()
                                }
                                setOnErrorListener { _, _, _ ->
                                    playerPrepared = false
                                    mediaPlayerRef = null
                                    playingInline = false
                                    true
                                }
                            }
                        },
                        update = { vv ->
                            if (playerPrepared && !vv.isPlaying) {
                                runCatching { vv.start() }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Inline playback overlay controls
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MediaOverlayPill(
                            text = if (muted) "🔇 静音" else "🔊 有声",
                            onClick = { muted = !muted },
                        )
                        MediaOverlayPill(
                            text = "⏸ 暂停",
                            onClick = { playingInline = false },
                        )
                        MediaOverlayPill(
                            text = "⛶ 全屏",
                            onClick = {
                                playingInline = false
                                onExpandFullScreen()
                            },
                        )
                    }
                } else {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.title.ifBlank { "AI 生成视频" },
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable(enabled = fileExists) { playingInline = true },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x44000000))
                            .clickable(enabled = fileExists) { playingInline = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (fileExists) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xCCFFFFFF),
                                shadowElevation = 6.dp,
                                modifier = Modifier.size(56.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "▶",
                                        fontSize = 22.sp,
                                        color = Color(0xFF111827),
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("视频文件已移动或清理"),
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = Color(0xCCFFFFFF),
                            )
                        }
                    }

                    // Top model + duration badges
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MediaOverlayPill(
                            text = buildString {
                                append("🎬 AI 视频")
                                if (item.modelUsed.isNotBlank()) append(" · ${item.modelUsed}")
                            },
                        )
                        Spacer(Modifier.weight(1f))
                        if (durationMs > 0L) {
                            val sec = (durationMs / 1000L).coerceAtLeast(1L)
                            MediaOverlayPill(text = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60))
                        }
                    }

                    if (fileExists) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MediaOverlayPill(text = "▶ 对话内播放", onClick = { playingInline = true })
                            MediaOverlayPill(text = "⛶ 全屏播放", onClick = onExpandFullScreen)
                        }
                    }
                }
            }

            MediaSocialActionRow(
                palette = palette,
                isVideo = true,
                onPublishXiaohongshu = onPublishXiaohongshu,
                onPublishDouyin = onPublishDouyin,
                onSaveToGallery = onSaveToGallery,
                onShareSystem = onShareSystem,
            )
        }
    }
}

@Composable
private fun MediaSocialActionRow(
    palette: OrbitPalette,
    isVideo: Boolean,
    onPublishXiaohongshu: () -> Unit,
    onPublishDouyin: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareSystem: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isVideo) {
            MediaActionChip(
                text = "🎵 发抖音",
                bg = if (palette.isDark) Color(0xFF1F2430) else Color(0xFF141820),
                fg = Color.White,
                modifier = Modifier.weight(1.1f),
                onClick = onPublishDouyin,
            )
            MediaActionChip(
                text = "📕 发小红书",
                bg = Color(0xFFFF2442),
                fg = Color.White,
                modifier = Modifier.weight(1.1f),
                onClick = onPublishXiaohongshu,
            )
        } else {
            MediaActionChip(
                text = "📕 发小红书",
                bg = Color(0xFFFF2442),
                fg = Color.White,
                modifier = Modifier.weight(1.1f),
                onClick = onPublishXiaohongshu,
            )
            MediaActionChip(
                text = "🎵 发抖音",
                bg = if (palette.isDark) Color(0xFF1F2430) else Color(0xFF141820),
                fg = Color.White,
                modifier = Modifier.weight(1.1f),
                onClick = onPublishDouyin,
            )
        }
        MediaActionChip(
            text = "存相册",
            bg = palette.surfaceHigh,
            fg = palette.ink2,
            onClick = onSaveToGallery,
        )
        MediaActionChip(
            text = "分享",
            bg = palette.surfaceHigh,
            fg = palette.ink2,
            onClick = onShareSystem,
        )
    }
}

@Composable
private fun MediaActionChip(
    text: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = bg,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MediaOverlayPill(
    text: String,
    onClick: (() -> Unit)? = null,
) {
    val baseMod = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Box(
        modifier = baseMod
            .clip(SolShapes.Pill)
            .background(Color(0x99000000))
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = Color.White,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SolFullScreenImageLightbox(
    item: PersistedMediaAttachment,
    onDismiss: () -> Unit,
    onPublishXiaohongshu: () -> Unit,
    onPublishDouyin: () -> Unit,
    onSaveToGallery: () -> Unit,
    onShareSystem: () -> Unit,
) {
    var bitmap by remember(item.filePath) { mutableStateOf<Bitmap?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(item.filePath) {
        bitmap = withContext(Dispatchers.IO) { decodeScaledBitmap(item.filePath, maxDim = 2048) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF206080D))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 4f)
                                offset = if (scale > 1f) offset + pan else Offset.Zero
                            }
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if(item.isConversationInputPhoto()) when(ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')) {
                        "zh"->"你添加的图片";"ru"->"Ваше изображение";else->"Your image"
                    } else item.title.ifBlank { "AI 生成图片" },
                    style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                MediaOverlayPill(text = "✕ 关闭", onClick = onDismiss)
            }

            if (!item.isConversationInputPhoto()) Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MediaActionChip("📕 发小红书", Color(0xFFFF2442), Color.White, Modifier.weight(1f), onPublishXiaohongshu)
                MediaActionChip("🎵 发抖音", Color(0xFF1E2430), Color.White, Modifier.weight(1f), onPublishDouyin)
                MediaActionChip("存相册", Color(0x33FFFFFF), Color.White, onClick = onSaveToGallery)
                MediaActionChip("分享", Color(0x33FFFFFF), Color.White, onClick = onShareSystem)
            }
        }
    }
}

@Composable
private fun SolFullScreenVideoDialog(
    item: PersistedMediaAttachment,
    onDismiss: () -> Unit,
    onPublishXiaohongshu: () -> Unit,
    onPublishDouyin: () -> Unit,
    onShareSystem: () -> Unit,
) {
    var vvRef by remember { mutableStateOf<VideoView?>(null) }
    var mcRef by remember { mutableStateOf<MediaController?>(null) }

    fun dismissCleanly() {
        runCatching { mcRef?.hide() }
        runCatching { vvRef?.setMediaController(null) }
        runCatching { vvRef?.stopPlayback() }
        mcRef = null
        onDismiss()
    }

    Dialog(
        onDismissRequest = ::dismissCleanly,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            DisposableEffect(item.filePath) {
                onDispose {
                    runCatching { mcRef?.hide() }
                    runCatching { vvRef?.setMediaController(null) }
                    runCatching { vvRef?.stopPlayback() }
                    mcRef = null
                }
            }
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        vvRef = this
                        val mc = MediaController(ctx)
                        mcRef = mc
                        mc.setAnchorView(this)
                        setMediaController(mc)
                        setVideoURI(Uri.fromFile(File(item.filePath)))
                        setOnPreparedListener { mp ->
                            mp.isLooping = true
                            start()
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.Center),
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.title.ifBlank { "AI 生成视频" },
                    style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                MediaOverlayPill(text = "✕ 关闭", onClick = ::dismissCleanly)
            }

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MediaActionChip("🎵 发抖音", Color(0xFF1E2430), Color.White, Modifier.weight(1f)) {
                    dismissCleanly()
                    onPublishDouyin()
                }
                MediaActionChip("📕 发小红书", Color(0xFFFF2442), Color.White, Modifier.weight(1f)) {
                    dismissCleanly()
                    onPublishXiaohongshu()
                }
                MediaActionChip("分享", Color(0x33FFFFFF), Color.White, onClick = onShareSystem)
            }
        }
    }
}

private val DOCUMENT_EXTENSIONS = setOf(
    "pdf", "docx", "doc", "xlsx", "xls", "pptx", "ppt",
    "md", "markdown", "csv", "txt", "html", "htm", "json", "xml", "zip", "epub", "rtf",
)

private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp", "avi")

private fun extensionOfAttachment(item: PersistedMediaAttachment): String {
    val pathExt = item.filePath.substringAfterLast('/', item.filePath).substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (pathExt.isNotBlank() && pathExt.length <= 8) return pathExt
    val titleExt = item.title.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return if (titleExt.length <= 8) titleExt else ""
}

private fun isDocumentAttachment(item: PersistedMediaAttachment): Boolean {
    val k = item.kind.lowercase(Locale.ROOT)
    if (k in setOf("file", "doc", "document", "office", "pdf", "artifact", "archive", "report")) return true
    return extensionOfAttachment(item) in DOCUMENT_EXTENSIONS
}

private fun isVideoAttachment(item: PersistedMediaAttachment): Boolean {
    if (item.kind.equals("video", ignoreCase = true)) return true
    return extensionOfAttachment(item) in VIDEO_EXTENSIONS
}

private fun mimeTypeForExtension(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
    "pdf" -> "application/pdf"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "doc" -> "application/msword"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "xls" -> "application/vnd.ms-excel"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    "ppt" -> "application/vnd.ms-powerpoint"
    "md", "markdown" -> "text/markdown"
    "csv" -> "text/csv"
    "txt" -> "text/plain"
    "html", "htm" -> "text/html"
    "json" -> "application/json"
    "xml" -> "application/xml"
    "zip" -> "application/zip"
    "epub" -> "application/epub+zip"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase(Locale.ROOT)) ?: "*/*"
}

@Composable
private fun OrbitInlineDocumentCard(
    palette: OrbitPalette,
    item: PersistedMediaAttachment,
    onShareSystem: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember(item.filePath) { if (item.filePath.isNotBlank()) File(item.filePath) else null }
    val exists = remember(item.filePath) { file?.isFile == true && file.exists() }
    val ext = remember(item.filePath, item.title) { extensionOfAttachment(item) }
    val displayName = remember(item.title, item.filePath) {
        item.title.ifBlank { file?.name.orEmpty().ifBlank { "生成文档" } }
    }
    val sizeLabel = remember(item.filePath, exists) {
        val bytes = if (exists) file?.length() ?: 0L else 0L
        when {
            bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576f)
            bytes >= 1_024L -> String.format(Locale.US, "%.1f KB", bytes / 1_024f)
            bytes > 0L -> "$bytes B"
            else -> ""
        }
    }
    val (badgeIcon, badgeLabel, badgeBg, badgeFg) = when (ext) {
        "pdf" -> Quad("📕", "PDF", Color(0xFFFDE8E8), Color(0xFFB91C1C))
        "docx", "doc" -> Quad("📘", "WORD", Color(0xFFDBEAFE), Color(0xFF1D4ED8))
        "xlsx", "xls", "csv" -> Quad("📊", ext.uppercase(Locale.ROOT), Color(0xFFDCFCE7), Color(0xFF15803D))
        "pptx", "ppt" -> Quad("📽️", "PPT", Color(0xFFFFEDD5), Color(0xFFC2410C))
        "md", "markdown" -> Quad("📝", "MD", Color(0xFFEDE9FE), Color(0xFF6D28D9))
        "zip" -> Quad("🗜️", "ZIP", Color(0xFFE0E7FF), Color(0xFF3730A3))
        "html", "htm" -> Quad("🌐", "HTML", Color(0xFFE0F2FE), Color(0xFF0369A1))
        else -> Quad("📄", ext.ifBlank { "DOC" }.uppercase(Locale.ROOT), palette.blueContainer, palette.onBlueContainer)
    }

    fun openDocument() {
        val target = file
        if (target == null || !target.exists()) {
            runCatching { Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("文档文件已移动或清理"), Toast.LENGTH_SHORT).show() }
            return
        }
        val mime = mimeTypeForExtension(ext)
        val ok = runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", target)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(viewIntent, "打开文档：$displayName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("未找到可打开该格式的应用，可点击「分享」转发或另存"), Toast.LENGTH_LONG).show() }
        }
    }

    fun shareDocument() {
        val target = file
        if (item.fileId.isNotBlank() && target?.exists() == true) {
            onShareSystem()
            return
        }
        if (target == null || !target.exists()) {
            runCatching { Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("文档文件已移动或清理"), Toast.LENGTH_SHORT).show() }
            return
        }
        val mime = mimeTypeForExtension(ext)
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", target)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, displayName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(share, "分享文档：$displayName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            runCatching { Toast.makeText(context, "无法唤起系统分享：${it.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = exists, onClick = ::openDocument),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = badgeBg,
                    modifier = Modifier.size(44.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(text = badgeIcon, fontSize = 17.sp)
                        Text(
                            text = badgeLabel.take(4),
                            style = SolType.Micro.copy(fontSize = 8.5.sp, fontWeight = FontWeight.Bold),
                            color = badgeFg,
                            maxLines = 1,
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = displayName,
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaText = buildString {
                        append(badgeLabel)
                        if (sizeLabel.isNotBlank()) append(" · ").append(sizeLabel)
                        if (!exists) append(" · 文件已移动或清理")
                        else if (item.modelUsed.isNotBlank()) append(" · ").append(item.modelUsed)
                    }
                    Text(
                        text = metaText,
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = if (exists) palette.ink3 else palette.red,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (exists) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MediaActionChip(
                        text = "📂 打开查看",
                        bg = palette.blue,
                        fg = palette.onBlue,
                        modifier = Modifier.weight(1.1f),
                        onClick = ::openDocument,
                    )
                    MediaActionChip(
                        text = "💾 存至下载",
                        bg = palette.surfaceHigh,
                        fg = palette.ink,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val target = file ?: return@MediaActionChip
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    saveDocumentToDownloads(context, target, displayName, mimeTypeForExtension(ext))
                                }
                                Toast.makeText(
                                    context,
                                    if (saved) "✓ 已保存到系统「下载/SolNext」目录" else "保存失败，请尝试点击「分享」另存",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                    MediaActionChip(
                        text = "分享",
                        bg = palette.surfaceHigh,
                        fg = palette.ink2,
                        onClick = ::shareDocument,
                    )
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

private fun saveDocumentToDownloads(context: Context, srcFile: File, displayName: String, mime: String): Boolean = runCatching {
    if (!srcFile.isFile || !srcFile.exists()) return@runCatching false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SolNext")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { it.copyTo(out) }
            } ?: return@runCatching false
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Throwable) {
            resolver.delete(uri, null, null)
            false
        }
    } else {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SolNext").apply { mkdirs() }
        srcFile.copyTo(File(dir, displayName), overwrite = true)
        true
    }
}.getOrDefault(false)

private fun decodeScaledBitmap(path: String, maxDim: Int): Bitmap? {
    if (path.isBlank()) return null
    val f = File(path)
    if (!f.isFile || !f.exists()) return null
    return runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        val rawW = opts.outWidth.coerceAtLeast(1)
        val rawH = opts.outHeight.coerceAtLeast(1)
        var sample = 1
        while (maxOf(rawW / sample, rawH / sample) > maxDim) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()
}

private fun extractVideoThumbAndDuration(path: String): Pair<Bitmap?, Long> {
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(path)
        val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val scaledFrame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching {
                mmr.getScaledFrameAtTime(200_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 720, 720)
            }.getOrNull()
        } else {
            null
        }
        val frame = scaledFrame ?: mmr.getFrameAtTime(200_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { raw ->
            val maxSide = maxOf(raw.width, raw.height)
            if (maxSide > 720) {
                val scale = 720f / maxSide.toFloat()
                val dstW = (raw.width * scale).toInt().coerceAtLeast(1)
                val dstH = (raw.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, dstW, dstH, true).also {
                    if (it !== raw) raw.recycle()
                }
            } else {
                raw
            }
        }
        frame to dur
    } catch (_: Throwable) {
        null to 0L
    } finally {
        runCatching { mmr.release() }
    }
}
