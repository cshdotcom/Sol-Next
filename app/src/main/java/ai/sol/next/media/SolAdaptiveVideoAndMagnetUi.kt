/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v0.3.1 Hardware TextureView Adaptive Video & Magnet Hub UI)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.media

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private val VIDEO_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val MAGNET_QUICK_TAGS = listOf("4k", "movie", "documentary", "flac", "music", "animation")

/**
 * Hardware-accelerated `TextureView` + `MediaPlayer` video player that works reliably inside
 * Compose `ModalBottomSheet` & scrolling layouts across Android 10–17:
 *  - Zero `SurfaceView` black-screen / Z-order bugs
 *  - Handles local bare paths, `file://`, SAF/MediaStore `content://` (`ParcelFileDescriptor`), and HTTP redirects
 *  - Adaptive GPU Picture Quality Enhancement (`RenderEffect` API 31+ / hardware `ColorMatrixColorFilter` API 29-30)
 *  - Adaptive Spatial Audio + Phone Speaker Acoustic Mastering (`SolHardwareMasteringRack`) attached to video audio session
 *  - True aspect-ratio Matrix scaling (16:9, 9:16 portrait, 21:9 cinema), Seekbar, Speed & Fullscreen Cinema Mode
 */
@Composable
internal fun EmbeddedVideoPlayerCard(
    palette: OrbitPalette,
    engine: SolOpenMediaEngine,
    video: OpenMediaItem,
    pictureMode: VideoPictureMode,
    onSelectPictureMode: (VideoPictureMode) -> Unit,
    onEnterFullscreen: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SolAdaptiveTextureVideoCore(
            palette = palette,
            engine = engine,
            video = video,
            pictureMode = pictureMode,
            isFullscreen = false,
            onSelectPictureMode = onSelectPictureMode,
            onToggleFullscreen = onEnterFullscreen,
            onClose = onClose,
        )
    }
}

@Composable
internal fun FullscreenVideoDialog(
    palette: OrbitPalette,
    engine: SolOpenMediaEngine,
    video: OpenMediaItem,
    pictureMode: VideoPictureMode,
    onSelectPictureMode: (VideoPictureMode) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            SolAdaptiveTextureVideoCore(
                palette = palette,
                engine = engine,
                video = video,
                pictureMode = pictureMode,
                isFullscreen = true,
                onSelectPictureMode = onSelectPictureMode,
                onToggleFullscreen = onDismiss,
                onClose = onDismiss,
            )
        }
    }
}

@Composable
private fun SolAdaptiveTextureVideoCore(
    palette: OrbitPalette,
    engine: SolOpenMediaEngine,
    video: OpenMediaItem,
    pictureMode: VideoPictureMode,
    isFullscreen: Boolean,
    onSelectPictureMode: (VideoPictureMode) -> Unit,
    onToggleFullscreen: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audioRack = remember { SolHardwareMasteringRack() }

    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var surfaceRef by remember { mutableStateOf<Surface?>(null) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var openPfdRef by remember { mutableStateOf<ParcelFileDescriptor?>(null) }

    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var posMs by remember { mutableLongStateOf(0L) }
    var durMs by remember { mutableLongStateOf(0L) }
    var videoWidth by remember { mutableIntStateOf(0) }
    var videoHeight by remember { mutableIntStateOf(0) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekFraction by remember { mutableFloatStateOf(0f) }
    var retryTick by remember { mutableIntStateOf(0) }

    val pictureParams = remember(pictureMode, videoWidth, videoHeight) {
        SolAdaptiveAudioMasterEngine.resolveVideoPictureParams(pictureMode, videoWidth, videoHeight)
    }
    val audioSolution = remember(video.uri, engine.state.value.dspConfig) {
        engine.resolveVideoMasteringSolution()
    }

    // Apply GPU picture enhancement whenever mode or video resolution updates
    LaunchedEffect(textureViewRef, pictureParams) {
        textureViewRef?.let { tv -> applyPictureEnhancement(tv, pictureParams) }
    }

    // Update live spatial/speaker mastering audio when DSP config changes
    LaunchedEffect(audioSolution) {
        runCatching { audioRack.apply(audioSolution) }
    }

    // Load & prepare MediaPlayer cleanly whenever video URI or surface becomes ready
    LaunchedEffect(video.uri, surfaceRef, retryTick) {
        val surface = surfaceRef ?: return@LaunchedEffect
        isBuffering = true
        isPlaying = false
        errorMsg = null
        posMs = 0L
        durMs = 0L
        videoWidth = 0
        videoHeight = 0

        // Tear down any previous MediaPlayer safely
        audioRack.release()
        mediaPlayerRef?.let { old ->
            runCatching { if (old.isPlaying) old.stop() }
            runCatching { old.reset() }
            runCatching { old.release() }
        }
        mediaPlayerRef = null
        runCatching { openPfdRef?.close() }
        openPfdRef = null

        val resolvedUriStr = if (video.uri.startsWith("http://", true) || video.uri.startsWith("https://", true)) {
            engine.resolvePlayableVideoUrl(video.uri)
        } else {
            video.uri
        }

        val mp = MediaPlayer()
        mediaPlayerRef = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            mp.setSurface(surface)
            mp.setScreenOnWhilePlaying(true)

            withContext(Dispatchers.IO) {
                when {
                    resolvedUriStr.startsWith("/") -> {
                        val f = File(resolvedUriStr)
                        if (!f.isFile) throw IllegalStateException("本地视频文件不存在")
                        mp.setDataSource(f.absolutePath)
                    }
                    resolvedUriStr.startsWith("file://", ignoreCase = true) -> {
                        val path = Uri.parse(resolvedUriStr).path
                        if (!path.isNullOrBlank() && File(path).isFile) {
                            mp.setDataSource(path)
                        } else {
                            mp.setDataSource(context, Uri.parse(resolvedUriStr))
                        }
                    }
                    resolvedUriStr.startsWith("content://", ignoreCase = true) -> {
                        val parsed = Uri.parse(resolvedUriStr)
                        val pfd = runCatching { context.contentResolver.openFileDescriptor(parsed, "r") }.getOrNull()
                        if (pfd != null) {
                            openPfdRef = pfd
                            mp.setDataSource(pfd.fileDescriptor)
                        } else {
                            mp.setDataSource(context, parsed)
                        }
                    }
                    else -> {
                        mp.setDataSource(
                            context,
                            Uri.parse(resolvedUriStr),
                            mapOf("User-Agent" to SolOpenMediaEngine.MEDIA_USER_AGENT),
                        )
                    }
                }
            }

            mp.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    textureViewRef?.let { tv -> applyAspectMatrix(tv, w, h) }
                }
            }
            mp.setOnPreparedListener { readyMp ->
                if (mediaPlayerRef !== readyMp) return@setOnPreparedListener
                isBuffering = false
                errorMsg = null
                videoWidth = runCatching { readyMp.videoWidth }.getOrDefault(0)
                videoHeight = runCatching { readyMp.videoHeight }.getOrDefault(0)
                textureViewRef?.let { tv ->
                    if (videoWidth > 0 && videoHeight > 0) applyAspectMatrix(tv, videoWidth, videoHeight)
                    applyPictureEnhancement(tv, SolAdaptiveAudioMasterEngine.resolveVideoPictureParams(pictureMode, videoWidth, videoHeight))
                }
                durMs = runCatching { readyMp.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                val vol = if (isMuted) 0f else 1f
                runCatching { readyMp.setVolume(vol, vol) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && playbackSpeed != 1.0f) {
                    runCatching {
                        val p = runCatching { readyMp.playbackParams }.getOrNull() ?: PlaybackParams()
                        p.speed = playbackSpeed
                        readyMp.playbackParams = p
                    }
                }
                val sid = runCatching { readyMp.audioSessionId }.getOrDefault(0)
                if (sid > 0) {
                    audioRack.attach(sid, engine.resolveVideoMasteringSolution(), applyInlineEq = true)
                }
                runCatching { readyMp.start() }
                isPlaying = true
            }
            mp.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> isBuffering = true
                    MediaPlayer.MEDIA_INFO_BUFFERING_END,
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> isBuffering = false
                }
                false
            }
            mp.setOnCompletionListener {
                isPlaying = false
            }
            mp.setOnErrorListener { _, what, extra ->
                isBuffering = false
                isPlaying = false
                errorMsg = "视频解码或加载失败（code=$what/$extra），请点重试或切换本地/直链片源"
                true
            }
            mp.prepareAsync()
        } catch (t: Throwable) {
            isBuffering = false
            isPlaying = false
            errorMsg = "无法打开视频：${t.message?.take(64) ?: "格式不受支持"}"
        }
    }

    // Live position ticker
    LaunchedEffect(video.uri, isPlaying) {
        while (isPlaying) {
            val mp = mediaPlayerRef
            if (mp != null && !isSeeking) {
                runCatching {
                    posMs = mp.currentPosition.toLong().coerceAtLeast(0L)
                    val d = mp.duration.toLong()
                    if (d > 0L) durMs = d
                }
            }
            delay(400L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            audioRack.release()
            mediaPlayerRef?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
            mediaPlayerRef = null
            runCatching { surfaceRef?.release() }
            surfaceRef = null
            runCatching { openPfdRef?.close() }
            openPfdRef = null
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        val stageModifier = if (isFullscreen) {
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(Color.Black)
        }

        Box(
            modifier = stageModifier,
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val container = FrameLayout(ctx).apply {
                        setBackgroundColor(AndroidColor.BLACK)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                    val tv = TextureView(ctx).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        )
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                runCatching { surfaceRef?.release() }
                                surfaceRef = Surface(st)
                                if (videoWidth > 0 && videoHeight > 0) {
                                    applyAspectMatrix(this@apply, videoWidth, videoHeight)
                                }
                                applyPictureEnhancement(this@apply, pictureParams)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                if (videoWidth > 0 && videoHeight > 0) {
                                    applyAspectMatrix(this@apply, videoWidth, videoHeight)
                                }
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                runCatching { mediaPlayerRef?.setSurface(null) }
                                runCatching { surfaceRef?.release() }
                                surfaceRef = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                    container.addView(tv)
                    textureViewRef = tv
                    container
                },
                update = { container ->
                    val tv = container.getChildAt(0) as? TextureView ?: return@AndroidView
                    textureViewRef = tv
                    if (videoWidth > 0 && videoHeight > 0) {
                        applyAspectMatrix(tv, videoWidth, videoHeight)
                    }
                    applyPictureEnhancement(tv, pictureParams)
                },
            )

            // Top-left live adaptive picture & resolution badge
            val resBadge = if (videoWidth > 0 && videoHeight > 0) "${videoWidth}×${videoHeight} · " else ""
            Surface(
                shape = SolShapes.Pill,
                color = Color.Black.copy(alpha = 0.56f),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp),
            ) {
                Text(
                    text = "$resBadge${pictureParams.summaryBadge}",
                    style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }

            if (isBuffering && errorMsg == null) {
                CircularProgressIndicator(
                    modifier = Modifier.size(30.dp),
                    strokeWidth = 2.6.dp,
                    color = Color.White,
                )
            }

            if (!errorMsg.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color.Black.copy(alpha = 0.82f),
                    modifier = Modifier.padding(14.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = errorMsg!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = Color(0xFFFFB4AB),
                            textAlign = TextAlign.Center,
                        )
                        OutlinedButton(
                            onClick = { retryTick++ },
                            shape = SolShapes.Pill,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("重新加载"), fontSize = 11.5.sp, color = Color.White)
                        }
                    }
                }
            }
        }

        // Control Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isFullscreen) Color(0xFF101318) else palette.surface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = video.title,
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = if (isFullscreen) Color.White else palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatVideoMs(posMs)} / ${if (durMs > 0L) formatVideoMs(durMs) else "流媒体"} · ${audioSolution.summaryLabel}",
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = if (isFullscreen) Color(0xFFB6C0CF) else palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = {
                        runCatching { mediaPlayerRef?.pause() }
                        isPlaying = false
                        onClose()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (isFullscreen) "退出全屏" else "关闭", fontSize = 12.sp, color = palette.red)
                }
            }

            // Interactive Scrubber Slider
            if (durMs > 0L) {
                val frac = if (isSeeking) seekFraction else (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
                Slider(
                    value = frac,
                    onValueChange = {
                        isSeeking = true
                        seekFraction = it.coerceIn(0f, 1f)
                    },
                    onValueChangeFinished = {
                        val target = (seekFraction * durMs).toLong().coerceIn(0L, durMs)
                        runCatching { mediaPlayerRef?.seekTo(target.toInt()) }
                        posMs = target
                        isSeeking = false
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = palette.blue,
                        activeTrackColor = palette.blue,
                        inactiveTrackColor = if (isFullscreen) Color(0xFF343B46) else palette.border,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp),
                )
            }

            // Transport + Speed + Fullscreen Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        val mp = mediaPlayerRef ?: return@OutlinedButton
                        runCatching {
                            val target = (mp.currentPosition - 10_000).coerceAtLeast(0)
                            mp.seekTo(target)
                            posMs = target.toLong()
                        }
                    },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text("-10s", fontSize = 11.5.sp, color = if (isFullscreen) Color.White else palette.ink, maxLines = 1) }

                Button(
                    onClick = {
                        val mp = mediaPlayerRef ?: return@Button
                        runCatching {
                            if (mp.isPlaying) {
                                mp.pause()
                                isPlaying = false
                            } else {
                                mp.start()
                                isPlaying = true
                            }
                        }
                    },
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                    contentPadding = PaddingValues(horizontal = 15.dp, vertical = 5.dp),
                ) {
                    Text(if (isPlaying) "暂停" else "播放", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }

                OutlinedButton(
                    onClick = {
                        val mp = mediaPlayerRef ?: return@OutlinedButton
                        runCatching {
                            val maxD = mp.duration
                            val raw = mp.currentPosition + 10_000
                            val target = if (maxD > 0) raw.coerceAtMost(maxD) else raw
                            mp.seekTo(target)
                            posMs = target.toLong()
                        }
                    },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text("+10s", fontSize = 11.5.sp, color = if (isFullscreen) Color.White else palette.ink, maxLines = 1) }

                OutlinedButton(
                    onClick = {
                        val idx = VIDEO_SPEEDS.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.04f }
                        val next = VIDEO_SPEEDS[(idx + 1) % VIDEO_SPEEDS.size]
                        playbackSpeed = next
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            mediaPlayerRef?.let { mp ->
                                runCatching {
                                    val wasPlaying = mp.isPlaying
                                    val p = runCatching { mp.playbackParams }.getOrNull() ?: PlaybackParams()
                                    p.speed = next
                                    mp.playbackParams = p
                                    if (!wasPlaying && mp.isPlaying) mp.pause()
                                }
                            }
                        }
                    },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) {
                    val lbl = if (playbackSpeed % 1f == 0f) "${playbackSpeed.toInt()}.0×" else "${playbackSpeed}×"
                    Text(lbl, fontSize = 11.5.sp, color = if (isFullscreen) Color.White else palette.ink, maxLines = 1)
                }

                OutlinedButton(
                    onClick = {
                        isMuted = !isMuted
                        val v = if (isMuted) 0f else 1f
                        runCatching { mediaPlayerRef?.setVolume(v, v) }
                    },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text(if (isMuted) "静音" else "有声", fontSize = 11.5.sp, color = if (isFullscreen) Color.White else palette.ink, maxLines = 1) }

                OutlinedButton(
                    onClick = onToggleFullscreen,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text(if (isFullscreen) "小窗" else "全屏", fontSize = 11.5.sp, color = palette.blue, maxLines = 1) }
            }

            // Adaptive Video Picture Quality Enhancement Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("画质"),
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = if (isFullscreen) Color(0xFFB6C0CF) else palette.ink3,
                )
                VideoPictureMode.entries.forEach { mode ->
                    val selected = pictureMode == mode
                    Surface(
                        onClick = { onSelectPictureMode(mode) },
                        shape = SolShapes.Pill,
                        color = if (selected) palette.blueContainer else (if (isFullscreen) Color(0xFF20252E) else palette.surfaceHigh),
                    ) {
                        Text(
                            text = mode.shortLabel,
                            style = SolType.Micro.copy(
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (selected) palette.onBlueContainer else (if (isFullscreen) Color.White else palette.ink2),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun applyAspectMatrix(textureView: TextureView, videoW: Int, videoH: Int) {
    val viewW = textureView.width.toFloat()
    val viewH = textureView.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || videoW <= 0 || videoH <= 0) return
    val videoRatio = videoW.toFloat() / videoH.toFloat()
    val viewRatio = viewW / viewH
    var scaleX = 1f
    var scaleY = 1f
    if (videoRatio > viewRatio) {
        scaleY = viewRatio / videoRatio
    } else {
        scaleX = videoRatio / viewRatio
    }
    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
    textureView.setTransform(matrix)
}

private fun applyPictureEnhancement(textureView: TextureView, params: VideoPictureParams) {
    val isIdentity = params.contrast == 1.0f &&
        params.brightness == 0f &&
        params.saturation == 1.0f &&
        params.redGain == 1.0f &&
        params.greenGain == 1.0f &&
        params.blueGain == 1.0f

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (isIdentity) {
            textureView.setRenderEffect(null)
            return
        }
        val cm = buildPictureColorMatrix(params)
        runCatching {
            textureView.setRenderEffect(RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm)))
        }
    } else {
        if (isIdentity) {
            textureView.setLayerType(View.LAYER_TYPE_NONE, null)
            return
        }
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(buildPictureColorMatrix(params)) }
        textureView.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
    }
}

private fun buildPictureColorMatrix(p: VideoPictureParams): ColorMatrix {
    val cm = ColorMatrix()
    cm.setSaturation(p.saturation)
    val c = p.contrast
    val t = (1f - c) * 128f + p.brightness
    val contrastAndWb = ColorMatrix(
        floatArrayOf(
            c * p.redGain, 0f, 0f, 0f, t,
            0f, c * p.greenGain, 0f, 0f, t,
            0f, 0f, c * p.blueGain, 0f, t,
            0f, 0f, 0f, 1f, 0f,
        ),
    )
    cm.postConcat(contrastAndWb)
    return cm
}

private fun formatVideoMs(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
}

// ==================== Tab 3: Magnet & Torrent Hub (磁力种子中心) ====================

@Composable
internal fun MagnetTorrentHubTab(
    app: SolNextApp,
    palette: OrbitPalette,
    magnetState: MagnetHubState,
    onImportMagnet: (String) -> Unit,
    onPickTorrentFile: () -> Unit,
    onSearchMagnets: (String, String) -> Unit,
    onProbeHealth: (MagnetTorrentItem) -> Unit,
    onBoostTrackers: (MagnetTorrentItem) -> Unit,
    onSaveItem: (MagnetTorrentItem) -> Unit,
    onRemoveItem: (String) -> Unit,
    onOpenExternal: (String) -> Unit,
    onCopyMagnet: (String) -> Unit,
    onDirectPlayMedia: (MagnetTorrentItem) -> Unit,
    onSaveCustomIndexer: (String) -> Unit,
) {
    var magnetInput by remember { mutableStateOf("") }
    var searchDraft by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("all") }
    var showIndexerConfig by remember { mutableStateOf(false) }
    var indexerDraft by remember(magnetState.customIndexerUrl) { mutableStateOf(magnetState.customIndexerUrl) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Status strip
        if (magnetState.statusMessage.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = palette.surfaceHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (magnetState.searching || magnetState.probingHash != null) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp, color = palette.blue)
                    }
                    Text(
                        text = magnetState.statusMessage,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = palette.ink2,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Card 1: Magnet Link / InfoHash Parser + Local .torrent Picker
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(15.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("磁力链接解析与 .torrent 种子读取"),
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("粘贴"),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(role = Role.Button) {
                                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = runCatching { cm?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty().trim() }.getOrDefault("")
                                if (clip.isNotBlank()) magnetInput = clip.take(2048)
                            }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                OutlinedTextField(
                    value = magnetInput,
                    onValueChange = { magnetInput = it.take(2048) },
                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("粘贴 magnet:?xt=urn:btih:... 或 40 位种子特征码"), fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = magnetInput.isNotBlank(),
                        onClick = {
                            onImportMagnet(magnetInput)
                            magnetInput = ""
                        },
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("解析并加速磁力"), fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onPickTorrentFile,
                        shape = SolShapes.Pill,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("+ 导入 .torrent"), fontSize = 12.5.sp, color = palette.ink, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Card 2: Open Magnet & Torrent Discovery Search
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(15.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("磁力资源搜索"),
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = if (showIndexerConfig) "收起自定源" else "自定义源",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable { showIndexerConfig = !showIndexerConfig }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }

                if (showIndexerConfig) {
                    OutlinedTextField(
                        value = indexerDraft,
                        onValueChange = { indexerDraft = it.take(512) },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("选填自定义公开 RSS / Torznab 磁力接口 URL"), fontSize = 11.5.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { onSaveCustomIndexer(indexerDraft) },
                        shape = SolShapes.Pill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("保存磁力接口配置"), fontSize = 12.sp, color = palette.ink)
                    }
                }

                OutlinedTextField(
                    value = searchDraft,
                    onValueChange = { searchDraft = it.take(100) },
                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("输入电影、无损音乐、纪录片关键词…"), fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("all" to "全部", "video" to "影视", "audio" to "无损音乐", "software" to "软件").forEach { (id, lbl) ->
                        val sel = category == id
                        Surface(
                            onClick = { category = id },
                            shape = SolShapes.Pill,
                            color = if (sel) palette.blueContainer else palette.surfaceHigh,
                        ) {
                            Text(
                                text = lbl,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal),
                                color = if (sel) palette.onBlueContainer else palette.ink2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MAGNET_QUICK_TAGS.forEach { tag ->
                        Surface(
                            onClick = {
                                searchDraft = tag
                                onSearchMagnets(tag, category)
                            },
                            shape = SolShapes.Pill,
                            color = palette.surfaceHigh,
                        ) {
                            Text(
                                text = "#$tag",
                                style = SolType.Micro.copy(fontSize = 11.sp),
                                color = palette.ink2,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                Button(
                    enabled = !magnetState.searching,
                    onClick = { onSearchMagnets(searchDraft.ifBlank { "4k documentary" }, category) },
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (magnetState.searching) "正在检索磁力种子…" else "搜索磁力种子",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Search Results
        if (magnetState.searchResults.isNotEmpty()) {
            Text(
                text = "检索结果（${magnetState.searchResults.size}）",
                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
            magnetState.searchResults.forEach { item ->
                MagnetItemCard(
                    palette = palette,
                    item = item,
                    isSaved = magnetState.savedItems.any { it.infoHash.equals(item.infoHash, ignoreCase = true) },
                    probing = magnetState.probingHash == item.infoHash,
                    onDirectPlay = { onDirectPlayMedia(item) },
                    onCopyMagnet = { onCopyMagnet(item.magnetUri) },
                    onOpenExternal = { onOpenExternal(item.magnetUri) },
                    onProbeHealth = { onProbeHealth(item) },
                    onBoostTrackers = { onBoostTrackers(item) },
                    onToggleSave = {
                        if (magnetState.savedItems.any { it.infoHash.equals(item.infoHash, ignoreCase = true) }) {
                            onRemoveItem(item.infoHash)
                        } else {
                            onSaveItem(item)
                        }
                    },
                )
            }
        }

        // Saved Magnet & Torrent Library
        if (magnetState.savedItems.isNotEmpty()) {
            Text(
                text = "已解析与收藏的磁力种子（${magnetState.savedItems.size}）",
                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
            magnetState.savedItems.forEach { item ->
                MagnetItemCard(
                    palette = palette,
                    item = item,
                    isSaved = true,
                    probing = magnetState.probingHash == item.infoHash,
                    onDirectPlay = { onDirectPlayMedia(item) },
                    onCopyMagnet = { onCopyMagnet(item.magnetUri) },
                    onOpenExternal = { onOpenExternal(item.magnetUri) },
                    onProbeHealth = { onProbeHealth(item) },
                    onBoostTrackers = { onBoostTrackers(item) },
                    onToggleSave = { onRemoveItem(item.infoHash) },
                )
            }
        }
    }
}

@Composable
private fun MagnetItemCard(
    palette: OrbitPalette,
    item: MagnetTorrentItem,
    isSaved: Boolean,
    probing: Boolean,
    onDirectPlay: () -> Unit,
    onCopyMagnet: () -> Unit,
    onOpenExternal: () -> Unit,
    onProbeHealth: () -> Unit,
    onBoostTrackers: () -> Unit,
    onToggleSave: () -> Unit,
) {
    var expandFiles by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = item.title,
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val healthStr = if (item.seeders >= 0) " · 做种 ${item.seeders}/下载 ${item.leechers}" else ""
                    Text(
                        text = "${item.category} · ${SolMagnetTorrentEngine.formatBytes(item.totalSizeBytes)} · ${item.fileCount} 文件 · ${item.trackers.size} Tracker$healthStr",
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "BTIH: ${item.infoHash.take(20).uppercase(Locale.ROOT)}…",
                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontFamily = FontFamily.Monospace),
                        color = palette.ink3,
                    )
                }
                Text(
                    text = if (isSaved) "移除" else "收藏",
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = if (isSaved) palette.red else palette.blue,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .clickable { onToggleSave() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }

            if (item.files.isNotEmpty()) {
                Text(
                    text = if (expandFiles) "收起种子文件列表 (${item.files.size})" else "查看种子内文件列表 (${item.files.size})",
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = palette.blue,
                    modifier = Modifier.clickable { expandFiles = !expandFiles },
                )
                if (expandFiles) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surfaceHigh)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        item.files.take(12).forEach { f ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = f.path,
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.size(8.dp))
                                Text(
                                    text = SolMagnetTorrentEngine.formatBytes(f.sizeBytes),
                                    style = SolType.Micro.copy(fontSize = 10.5.sp, fontFamily = FontFamily.Monospace),
                                    color = palette.ink3,
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.playableMediaUrl != null) {
                    Button(
                        onClick = onDirectPlay,
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(if (item.isPlayableVideo) "直接播视频" else "直接播音频", fontSize = 11.5.sp, maxLines = 1)
                    }
                }
                OutlinedButton(
                    onClick = onCopyMagnet,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                ) { Text(ai.sol.next.i18n.SolLabels.show("复制磁力"), fontSize = 11.5.sp, color = palette.ink, maxLines = 1) }

                OutlinedButton(
                    onClick = onOpenExternal,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                ) { Text(ai.sol.next.i18n.SolLabels.show("唤起下载器"), fontSize = 11.5.sp, color = palette.blue, maxLines = 1) }

                OutlinedButton(
                    enabled = !probing,
                    onClick = onProbeHealth,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text(if (probing) "探测中…" else "测健康度", fontSize = 11.5.sp, color = palette.ink2, maxLines = 1) }

                OutlinedButton(
                    onClick = onBoostTrackers,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                ) { Text(ai.sol.next.i18n.SolLabels.show("加速 Tracker"), fontSize = 11.5.sp, color = palette.ink2, maxLines = 1) }
            }
        }
    }
}

internal fun copyClipboardText(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    runCatching { cm.setPrimaryClip(ClipData.newPlainText("Sol Magnet", text)) }
}
