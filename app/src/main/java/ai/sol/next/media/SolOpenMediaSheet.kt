/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Hi-Res Flagship Audio & Media Studio UI)
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.media

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolSwitch
import ai.sol.next.ui.theme.SolType
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color as AndroidColor
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode as AnimRepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private val PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val SLEEP_TIMER_PRESETS = listOf(15, 30, 60)
private val DISCOVERY_TAGS = listOf("lofi", "piano", "jazz", "classical", "space", "nature")

// Sony Walkman Signature Champagne-Gold accents for Hi-Res lossless badges
private val WalkmanGoldDark = Color(0xFFE5C158)
private val WalkmanGoldLight = Color(0xFF9A7314)
private val WalkmanGoldSoftDark = Color(0x28E5C158)
private val WalkmanGoldSoftLight = Color(0x20B8891E)

/**
 * Sol Next Hi-Res 32-bit Float Flagship Audio & Media Studio Sheet:
 * - Tab 0 (`正在播放`): Sony Walkman / Apple Music sculptural Hero Soundstage, real-time 32-band fluid Canvas spectrum,
 *   precision scrubber, iconic spacious transport bar & quiet micro-toolbar.
 * - Tab 1 (`64-bit 调音台`): Studio Mastering Console with live cubic Bézier frequency-response curve,
 *   10-band tactile vertical faders, L/R True-Peak VU + LUFS + Limiter GR telemetry, BS2B/M-S/Balance/LUFS/TPDF controls & USB-C DAC status.
 * - Tab 2 (`曲库与发现`): 1-tap lossless library scan, uncluttered music/video library rows, embedded video player & public media discovery.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolOpenMediaSheet(
    app: SolNextApp,
    isDark: Boolean,
    initialTab: Int = 0,
    onDismiss: () -> Unit,
) {
    val palette = rememberOrbitPalette(isDark)
    val engine = remember(app) { SolOpenMediaEngine.get(app) }
    val state by engine.state.collectAsState()
    val scope = rememberCoroutineScope()

    var activeTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    // Tab 2 sub-toggle: 0 = 本机音乐, 1 = 视频与链接
    var librarySection by remember(initialTab) { mutableIntStateOf(if (initialTab == 2) 1 else 0) }

    // Inline collapsible URL forms
    var showAddAudioUrl by remember { mutableStateOf(false) }
    var audioUrlDraft by remember { mutableStateOf("") }
    var audioTitleDraft by remember { mutableStateOf("") }

    var showAddVideoUrl by remember { mutableStateOf(false) }
    var videoUrlDraft by remember { mutableStateOf("") }
    var videoTitleDraft by remember { mutableStateOf("") }

    // Discovery search & web media extraction drafts
    var searchQuery by remember { mutableStateOf("") }
    var crawlUrlDraft by remember { mutableStateOf("") }

    // SAF local media pickers
    val pickLocalAudio = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            val item = engine.addLocalUri(uri, MediaKind.AUDIO)
            engine.playAudio(item)
            activeTab = 0
        }
    }

    val pickLocalVideo = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            val item = engine.addLocalUri(uri, MediaKind.VIDEO)
            engine.selectVideo(item)
            activeTab = 2
            librarySection = 1
        }
    }

    // 1-tap runtime permission launcher for MediaStore local phone library scan
    val scanMediaPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        scope.launch { engine.scanDeviceMediaLibrary() }
    }

    val triggerLocalMediaScan: () -> Unit = {
        if (engine.hasMediaScanPermission()) {
            scope.launch { engine.scanDeviceMediaLibrary() }
        } else {
            scanMediaPermLauncher.launch(engine.requiredMediaScanPermissions())
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Clean Flagship Header (Title + 1 sleek right technical pill — zero clutter)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Hi-Res 影音中心",
                    style = SolType.Title.copy(
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp,
                    ),
                    color = palette.ink,
                )

                val isHiRes = state.hiResSpec.isHiRes
                val indicatorText = if (isHiRes) {
                    "Hi-Res ${state.hiResSpec.sampleRateShort}"
                } else {
                    "64-bit DSP"
                }
                val goldFg = if (palette.isDark) WalkmanGoldDark else WalkmanGoldLight
                val goldBg = if (palette.isDark) WalkmanGoldSoftDark else WalkmanGoldSoftLight

                Surface(
                    onClick = { activeTab = 1 },
                    shape = SolShapes.Pill,
                    color = if (isHiRes) goldBg else palette.blueContainer,
                    border = BorderStroke(
                        width = 0.75.dp,
                        color = if (isHiRes) goldFg.copy(alpha = 0.45f) else palette.blue.copy(alpha = 0.30f),
                    ),
                ) {
                    Text(
                        text = indicatorText,
                        style = SolType.Micro.copy(
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = if (isHiRes) goldFg else palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                    )
                }
            }

            // 2. Clean 3-Tab Segmented Navigation
            AudiophileSegmentedBar(
                palette = palette,
                labels = listOf("正在播放", "64-bit 调音台", "曲库与发现"),
                selectedIndex = activeTab,
                onSelect = { activeTab = it },
            )

            // Quiet transient feedback only during active scan/search or warning
            val isWarn = state.statusMessage.contains("拦截") ||
                state.statusMessage.contains("失败") ||
                state.statusMessage.contains("出错") ||
                state.statusMessage.contains("无法") ||
                state.statusMessage.contains("权限")
            if (state.crawling || isWarn) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isWarn) palette.redSoft else palette.surfaceHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.crawling) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = palette.blue,
                            )
                        }
                        Text(
                            text = state.statusMessage,
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.sp),
                            color = if (isWarn) palette.red else palette.ink2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // 3. Active Tab Body
            when (activeTab) {
                0 -> NowPlayingStageTab(
                    palette = palette,
                    state = state,
                    onTogglePlayPause = { engine.togglePlayPause() },
                    onPrev = { engine.prevAudio() },
                    onNext = { engine.nextAudio() },
                    onSeek = { engine.seekAudio(it) },
                    onCycleRepeat = { engine.cycleRepeatMode() },
                    onSelectSpeed = { engine.setPlaybackSpeed(it) },
                    onStartSleepTimer = { engine.startSleepTimer(it) },
                    onCancelSleepTimer = { engine.cancelSleepTimer() },
                    onScanLocal = triggerLocalMediaScan,
                    onOpenLibrary = {
                        librarySection = 0
                        activeTab = 2
                    },
                )

                1 -> MasteringConsoleTab(
                    palette = palette,
                    state = state,
                    onApplyPreset = { engine.applyEqPreset(it) },
                    onBandGainChange = { idx, db -> engine.setEqBandGain(idx, db) },
                    onResetDsp = { engine.resetDspToReference() },
                    onCrossfeedChange = { engine.setBs2bCrossfeed(it) },
                    onStereoWidthChange = { engine.setStereoWidth(it) },
                    onBalanceChange = { engine.setStereoBalance(it) },
                    onLufsNormToggle = { engine.setLufsNormalization(it) },
                    onLimiterToggle = { engine.setTruePeakLimiter(it) },
                    onDitherToggle = { engine.setTpdfDither24Bit(it) },
                    onRefreshDac = { engine.refreshAudioOutputDevice() },
                )

                else -> LibraryAndDiscoveryTab(
                    palette = palette,
                    state = state,
                    section = librarySection,
                    onSelectSection = { librarySection = it },
                    showAddAudioUrl = showAddAudioUrl,
                    audioUrlDraft = audioUrlDraft,
                    audioTitleDraft = audioTitleDraft,
                    onToggleAddAudioUrl = { showAddAudioUrl = !showAddAudioUrl },
                    onAudioUrlChange = { audioUrlDraft = it },
                    onAudioTitleChange = { audioTitleDraft = it },
                    onPasteAudioUrl = {
                        val clip = readClipboardText(app)
                        if (clip.isNotBlank()) audioUrlDraft = clip.take(1024)
                    },
                    onSubmitAudioUrl = { autoPlay ->
                        val added = engine.addDirectUrl(audioUrlDraft, audioTitleDraft, MediaKind.AUDIO)
                        if (added != null) {
                            audioUrlDraft = ""
                            audioTitleDraft = ""
                            showAddAudioUrl = false
                            if (autoPlay) {
                                engine.playAudio(added)
                                activeTab = 0
                            }
                        }
                    },
                    showAddVideoUrl = showAddVideoUrl,
                    videoUrlDraft = videoUrlDraft,
                    videoTitleDraft = videoTitleDraft,
                    onToggleAddVideoUrl = { showAddVideoUrl = !showAddVideoUrl },
                    onVideoUrlChange = { videoUrlDraft = it },
                    onVideoTitleChange = { videoTitleDraft = it },
                    onPasteVideoUrl = {
                        val clip = readClipboardText(app)
                        if (clip.isNotBlank()) videoUrlDraft = clip.take(1024)
                    },
                    onSubmitVideoUrl = { autoPlay ->
                        val added = engine.addDirectUrl(videoUrlDraft, videoTitleDraft, MediaKind.VIDEO)
                        if (added != null) {
                            videoUrlDraft = ""
                            videoTitleDraft = ""
                            showAddVideoUrl = false
                            if (autoPlay) engine.selectVideo(added)
                        }
                    },
                    searchQuery = searchQuery,
                    crawlUrlDraft = crawlUrlDraft,
                    onSearchQueryChange = { searchQuery = it },
                    onCrawlUrlChange = { crawlUrlDraft = it },
                    onPasteCrawlUrl = {
                        val clip = readClipboardText(app)
                        if (clip.isNotBlank()) crawlUrlDraft = clip.take(1024)
                    },
                    onScanDeviceMedia = triggerLocalMediaScan,
                    onPickLocalAudio = { pickLocalAudio.launch(arrayOf("audio/*")) },
                    onPickLocalVideo = { pickLocalVideo.launch(arrayOf("video/*")) },
                    onPlayAudio = { item ->
                        if (state.currentAudio?.id == item.id) {
                            engine.togglePlayPause()
                        } else {
                            engine.playAudio(item)
                        }
                    },
                    onRemoveAudio = { engine.removeItem(it.id, MediaKind.AUDIO) },
                    onSelectVideo = { engine.selectVideo(it) },
                    onCloseVideo = { engine.selectVideo(null) },
                    onRemoveVideo = { engine.removeItem(it.id, MediaKind.VIDEO) },
                    onSearchMusic = { q ->
                        searchQuery = q
                        scope.launch { engine.searchOpenMusic(q) }
                    },
                    onSearchVideo = { q ->
                        searchQuery = q
                        scope.launch { engine.searchOpenVideos(q) }
                    },
                    onCrawlUrl = { u ->
                        scope.launch { engine.crawlPageForMedia(u) }
                    },
                    onAddDiscoveryOnly = { engine.addMediaItem(it) },
                    onAddDiscoveryAndPlay = { item ->
                        val saved = engine.addMediaItem(item)
                        if (saved.kind == MediaKind.AUDIO) {
                            engine.playAudio(saved)
                            activeTab = 0
                        } else {
                            engine.selectVideo(saved)
                            librarySection = 1
                        }
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
        }
    }
}

// ==================== Tab 0: Apple Music × Sony Walkman Now-Playing Stage ====================

@Composable
private fun NowPlayingStageTab(
    palette: OrbitPalette,
    state: OpenMediaState,
    onTogglePlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onCycleRepeat: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onStartSleepTimer: (Int) -> Unit,
    onCancelSleepTimer: () -> Unit,
    onScanLocal: () -> Unit,
    onOpenLibrary: () -> Unit,
) {
    val current = state.currentAudio
    val isLiveStream = current != null && state.audioDurationMs <= 0L

    var isSeeking by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var expandedTool by remember { mutableIntStateOf(0) } // 0 = none, 1 = speed, 2 = sleep

    val progressFraction = if (isSeeking) {
        dragFraction
    } else if (state.audioDurationMs > 0L) {
        (state.audioPositionMs.toFloat() / state.audioDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    val displayedPosMs = if (isSeeking && state.audioDurationMs > 0L) {
        (dragFraction * state.audioDurationMs).toLong()
    } else {
        state.audioPositionMs
    }

    // 1. Sculptural Hero Soundstage Card (210.dp tall) + ONE ultra-clean signal-path caption below
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeroSoundstageCard(
            palette = palette,
            current = current,
            isPlaying = state.isAudioPlaying,
            isLiveStream = isLiveStream,
            repeatMode = state.repeatMode,
            spec = state.hiResSpec,
            telemetry = state.dspTelemetry,
            onCycleRepeat = onCycleRepeat,
        )

        val signalPathCaption = if (current != null) {
            state.hiResSpec.outputPipelineLabel
        } else {
            "32-bit Float · Rust 64-bit DSP · ${state.usbDacStatus}"
        }
        Text(
            text = signalPathCaption,
            style = SolType.Micro.copy(
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.1.sp,
            ),
            color = palette.ink3,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        )
    }

    // 2. Precision Time Scrubber with clean monospace timestamps
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Slider(
            value = progressFraction,
            onValueChange = { frac ->
                isSeeking = true
                dragFraction = frac.coerceIn(0f, 1f)
            },
            onValueChangeFinished = {
                if (state.audioDurationMs > 0L) {
                    onSeek((dragFraction * state.audioDurationMs).toLong())
                }
                isSeeking = false
            },
            enabled = current != null && state.audioDurationMs > 0L,
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = palette.ink,
                activeTrackColor = palette.blue,
                inactiveTrackColor = palette.border,
                disabledThumbColor = palette.ink3.copy(alpha = 0.4f),
                disabledActiveTrackColor = palette.border,
                disabledInactiveTrackColor = palette.border.copy(alpha = 0.6f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatDurationMs(displayedPosMs),
                style = SolType.Micro.copy(
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                ),
                color = palette.ink3,
            )
            Text(
                text = if (isLiveStream) "LIVE" else formatDurationMs(state.audioDurationMs),
                style = SolType.Micro.copy(
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                    fontWeight = if (isLiveStream) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (isLiveStream) palette.green else palette.ink3,
            )
        }
    }

    // 3. Iconic, Spacious Transport Bar (Previous · Large 64dp Play/Pause · Next)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(30.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Previous Track
        Surface(
            onClick = onPrev,
            shape = CircleShape,
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.border),
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                SkipTrackIcon(
                    isNext = false,
                    tint = palette.ink,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        // Large 64dp Play / Pause Centerpiece
        Surface(
            onClick = onTogglePlayPause,
            shape = CircleShape,
            color = palette.blue,
            shadowElevation = if (palette.isDark) 0.dp else 6.dp,
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                PlayPauseIcon(
                    isPlaying = state.isAudioPlaying,
                    tint = palette.onBlue,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        // Next Track
        Surface(
            onClick = onNext,
            shape = CircleShape,
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.border),
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                SkipTrackIcon(
                    isNext = true,
                    tint = palette.ink,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }

    // 4. Clean Quiet Bottom Micro-Toolbar (Speed · Sleep Timer · Scan Local)
    val sleepSec = state.sleepRemainingSec
    val sleepActive = sleepSec > 0
    val sleepLabel = when {
        sleepActive && sleepSec <= 10 -> "淡出 ${formatCountdownSec(sleepSec)}"
        sleepActive -> formatCountdownSec(sleepSec)
        else -> "定时"
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MicroToolbarPill(
                palette = palette,
                label = formatSpeedChip(state.playbackSpeed),
                active = expandedTool == 1 || abs(state.playbackSpeed - 1.0f) > 0.04f,
                onClick = { expandedTool = if (expandedTool == 1) 0 else 1 },
                modifier = Modifier.weight(1f),
            )
            MicroToolbarPill(
                palette = palette,
                label = sleepLabel,
                active = expandedTool == 2 || sleepActive,
                isAmber = sleepActive && sleepSec <= 10,
                onClick = { expandedTool = if (expandedTool == 2) 0 else 2 },
                modifier = Modifier.weight(1f),
            )
            MicroToolbarPill(
                palette = palette,
                label = if (state.crawling) "扫描中…" else "扫描本机",
                active = false,
                onClick = {
                    if (state.audioLibrary.size <= 4) {
                        onScanLocal()
                    } else {
                        onOpenLibrary()
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }

        // Quiet expandable Speed selector strip
        AnimatedVisibility(
            visible = expandedTool == 1,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.surface,
                border = BorderStroke(0.5.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYBACK_SPEEDS.forEach { spd ->
                        val selected = abs(state.playbackSpeed - spd) < 0.04f
                        Surface(
                            onClick = {
                                onSelectSpeed(spd)
                                expandedTool = 0
                            },
                            shape = SolShapes.Pill,
                            color = if (selected) palette.blueContainer else Color.Transparent,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = formatSpeedChip(spd),
                                style = SolType.Micro.copy(
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = if (selected) palette.onBlueContainer else palette.ink2,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }

        // Quiet expandable Sleep Timer strip
        AnimatedVisibility(
            visible = expandedTool == 2,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.surface,
                border = BorderStroke(0.5.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SLEEP_TIMER_PRESETS.forEach { mins ->
                        val selected = sleepActive && sleepSec in ((mins - 1) * 60 + 1)..(mins * 60)
                        Surface(
                            onClick = {
                                onStartSleepTimer(mins)
                                expandedTool = 0
                            },
                            shape = SolShapes.Pill,
                            color = if (selected) palette.blueContainer else Color.Transparent,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "${mins} 分钟",
                                style = SolType.Micro.copy(
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) palette.onBlueContainer else palette.ink2,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(vertical = 7.dp),
                            )
                        }
                    }
                    if (sleepActive) {
                        Surface(
                            onClick = {
                                onCancelSleepTimer()
                                expandedTool = 0
                            },
                            shape = SolShapes.Pill,
                            color = palette.redSoft,
                            modifier = Modifier.weight(0.9f),
                        ) {
                            Text(
                                text = "关闭",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.red,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroSoundstageCard(
    palette: OrbitPalette,
    current: OpenMediaItem?,
    isPlaying: Boolean,
    isLiveStream: Boolean,
    repeatMode: RepeatMode,
    spec: HiResAudioSpec,
    telemetry: AudioDspTelemetrySnapshot,
    onCycleRepeat: () -> Unit,
) {
    // Calm ambient phase ONLY when playing a remote MediaPlayer stream without direct FFT bins
    val ambientPhase = if (isPlaying && !telemetry.isActive) {
        val transition = rememberInfiniteTransition(label = "stream-wave")
        val phase by transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3_600, easing = LinearEasing),
                repeatMode = AnimRepeatMode.Restart,
            ),
            label = "stream-phase",
        )
        phase
    } else {
        0f
    }

    val stageBgTop = if (palette.isDark) Color(0xFF131620) else Color(0xFF171B26)
    val stageBgBottom = if (palette.isDark) Color(0xFF0C0E14) else Color(0xFF10131C)
    val stageInk = Color(0xFFF3F5FA)
    val stageMuted = Color(0xFFA7B0C2)
    val energy = ((telemetry.peakL + telemetry.peakR) * 0.5f).coerceIn(0f, 1f)
    val auraAlpha = if (isPlaying) 0.24f + energy * 0.22f else 0.14f
    val accentGlow = if (spec.isHiRes) WalkmanGoldDark else palette.blue

    Surface(
        shape = RoundedCornerShape(26.dp),
        color = stageBgBottom,
        border = BorderStroke(
            width = 0.75.dp,
            color = if (spec.isHiRes && isPlaying) {
                WalkmanGoldDark.copy(alpha = 0.36f)
            } else {
                Color.White.copy(alpha = 0.08f)
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(210.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(stageBgTop, stageBgBottom))),
        ) {
            // Soft luminous radial acoustic depth
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerTop = Offset(size.width * 0.5f, size.height * 0.36f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accentGlow.copy(alpha = auraAlpha),
                            palette.blue.copy(alpha = auraAlpha * 0.35f),
                            Color.Transparent,
                        ),
                        center = centerTop,
                        radius = size.width * 0.65f,
                    ),
                    radius = size.width * 0.65f,
                    center = centerTop,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top quiet row: format micro-tag + subtle repeat pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val leftBadge = when {
                        current == null -> "SOL AUDIO"
                        isLiveStream -> "LIVE · ${spec.codecName}"
                        spec.isDirectFloatPipeline -> "${spec.codecName} · ${spec.bitDepth}-BIT"
                        else -> spec.codecName
                    }
                    Text(
                        text = leftBadge,
                        style = SolType.Micro.copy(
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 0.8.sp,
                        ),
                        color = if (spec.isHiRes) WalkmanGoldDark else stageMuted,
                    )

                    val repeatLabel = when (repeatMode) {
                        RepeatMode.LIST -> "列表循环"
                        RepeatMode.ONE -> "单曲循环"
                        RepeatMode.SHUFFLE -> "随机播放"
                    }
                    Surface(
                        onClick = onCycleRepeat,
                        shape = SolShapes.Pill,
                        color = Color.White.copy(alpha = 0.08f),
                    ) {
                        Text(
                            text = repeatLabel,
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                            color = if (repeatMode != RepeatMode.LIST) stageInk else stageMuted,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }

                // Centerpiece: Real-Time Silky 32-Band Fluid Spectrum with Mirrored Reflection
                FluidSpectrum32Canvas(
                    bins = telemetry.spectrumBins32,
                    isPlaying = isPlaying,
                    isLiveDsp = telemetry.isActive,
                    ambientPhase = ambientPhase,
                    primaryAccent = if (spec.isHiRes) WalkmanGoldDark else Color(0xFF72B6FF),
                    secondaryAccent = Color(0xFF9E8CFF),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(82.dp),
                )

                // Bottom crisp typography: Track Title (20sp bold) & Artist (14sp muted)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = current?.title ?: "准备聆听母带级原声",
                        style = SolType.Title.copy(
                            fontSize = 20.sp,
                            lineHeight = 25.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = stageInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = current?.artistOrSource ?: "轻点播放或前往曲库扫描手机无损音乐",
                        style = SolType.Caption.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        color = stageMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FluidSpectrum32Canvas(
    bins: List<Float>,
    isPlaying: Boolean,
    isLiveDsp: Boolean,
    ambientPhase: Float,
    primaryAccent: Color,
    secondaryAccent: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val barCount = 32
        val w = size.width
        val h = size.height
        val horizonY = h * 0.72f
        val maxUpperH = horizonY - 4.dp.toPx()
        val maxMirrorH = (h - horizonY) - 2.dp.toPx()
        val slotW = w / barCount
        val barW = (slotW * 0.56f).coerceAtLeast(2.dp.toPx())
        val radius = CornerRadius(barW * 0.5f, barW * 0.5f)

        val amplitudes = FloatArray(barCount) { i ->
            when {
                isLiveDsp -> bins.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                isPlaying -> {
                    // Calm organic harmonic envelope for remote MediaPlayer streams
                    val norm = i.toFloat() / (barCount - 1)
                    val bell = sin(norm * PI).toFloat()
                    val waveA = 0.5f + 0.5f * sin(ambientPhase + i * 0.42f)
                    val waveB = 0.5f + 0.5f * sin(ambientPhase * 1.7f - i * 0.27f)
                    ((0.10f + 0.52f * bell * (0.6f * waveA + 0.4f * waveB))).coerceIn(0.04f, 0.72f)
                }
                else -> 0.03f
            }
        }

        // Soft fluid cubic envelope glow behind the 32 bars
        val fillPath = Path()
        fillPath.moveTo(0f, horizonY)
        val pts = Array(barCount) { i ->
            val cx = (i + 0.5f) * slotW
            val py = horizonY - max(2.dp.toPx(), amplitudes[i] * maxUpperH)
            Offset(cx, py)
        }
        fillPath.lineTo(pts[0].x, pts[0].y)
        for (i in 0 until barCount - 1) {
            val p0 = pts[i]
            val p1 = pts[i + 1]
            val midX = (p0.x + p1.x) * 0.5f
            fillPath.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
        }
        fillPath.lineTo(w, horizonY)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    primaryAccent.copy(alpha = if (isPlaying) 0.24f else 0.08f),
                    Color.Transparent,
                ),
                startY = 0f,
                endY = horizonY,
            ),
        )

        // Delicate acoustic horizon hairline
        drawLine(
            color = Color.White.copy(alpha = 0.12f),
            start = Offset(0f, horizonY),
            end = Offset(w, horizonY),
            strokeWidth = 0.75.dp.toPx(),
        )

        // 32 luminous rounded bars + soft mirrored reflection
        val barBrush = Brush.verticalGradient(
            colors = listOf(primaryAccent, secondaryAccent.copy(alpha = 0.85f)),
            startY = 0f,
            endY = horizonY,
        )
        val mirrorBrush = Brush.verticalGradient(
            colors = listOf(primaryAccent.copy(alpha = 0.24f), Color.Transparent),
            startY = horizonY,
            endY = h,
        )

        for (i in 0 until barCount) {
            val left = i * slotW + (slotW - barW) * 0.5f
            val amp = amplitudes[i]
            val barH = max(2.5.dp.toPx(), amp * maxUpperH)
            drawRoundRect(
                brush = barBrush,
                topLeft = Offset(left, horizonY - barH),
                size = Size(barW, barH),
                cornerRadius = radius,
                alpha = if (isPlaying) 0.92f else 0.35f,
            )

            // Mirrored reflection beneath horizon
            val refH = max(1.5.dp.toPx(), amp * maxMirrorH * 0.92f)
            drawRoundRect(
                brush = mirrorBrush,
                topLeft = Offset(left, horizonY + 1.5.dp.toPx()),
                size = Size(barW, refH),
                cornerRadius = radius,
                alpha = if (isPlaying) 0.85f else 0.25f,
            )
        }
    }
}

// ==================== Tab 1: Studio Mastering Console (64-bit 调音台) ====================

@Composable
private fun MasteringConsoleTab(
    palette: OrbitPalette,
    state: OpenMediaState,
    onApplyPreset: (String) -> Unit,
    onBandGainChange: (Int, Float) -> Unit,
    onResetDsp: () -> Unit,
    onCrossfeedChange: (Float) -> Unit,
    onStereoWidthChange: (Float) -> Unit,
    onBalanceChange: (Float) -> Unit,
    onLufsNormToggle: (Boolean) -> Unit,
    onLimiterToggle: (Boolean) -> Unit,
    onDitherToggle: (Boolean) -> Unit,
    onRefreshDac: () -> Unit,
) {
    val cfg = state.dspConfig
    val telemetry = state.dspTelemetry

    // 1. Clean Preset Pills Row + Quiet Reset
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "10 段 64-bit 参量均衡 · ${cfg.eqPreset}",
                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
            Text(
                text = "重置参考",
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = palette.blue,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .clickable(role = Role.Button, onClick = onResetDsp)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HiResEqPresets.PRESET_PILLS.forEach { (canonicalName, shortLabel) ->
                val selected = cfg.eqPreset == canonicalName
                Surface(
                    onClick = { onApplyPreset(canonicalName) },
                    shape = SolShapes.Pill,
                    color = if (selected) palette.blueContainer else palette.surface,
                    border = BorderStroke(
                        width = 0.75.dp,
                        color = if (selected) palette.blue.copy(alpha = 0.45f) else palette.border,
                    ),
                ) {
                    Text(
                        text = shortLabel,
                        style = SolType.Micro.copy(
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) palette.onBlueContainer else palette.ink2,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }

    // 2. Smooth Cubic Bézier Frequency-Response Curve + 10 Vertical Band Faders
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FrequencyResponseCurveCanvas(
                gainsDb = cfg.eqBands10Db,
                accent = palette.blue,
                gridColor = palette.border,
                zeroLineColor = palette.ink3.copy(alpha = 0.35f),
                isDark = palette.isDark,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp),
            )

            // 10 crisp vertical tactile sliders aligned directly beneath curve nodes
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (band in 0 until 10) {
                    val db = cfg.eqBands10Db.getOrElse(band) { 0f }
                    VerticalEqBandFader(
                        freqLabel = HiResEqPresets.FREQ_LABELS[band],
                        gainDb = db,
                        palette = palette,
                        onGainChange = { newDb -> onBandGainChange(band, newDb) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    // 3. Clean Studio Telemetry Strip (L/R True-Peak VU Meters · LUFS · Limiter GR dB)
    StudioTelemetryStrip(
        palette = palette,
        telemetry = telemetry,
    )

    // 4. Calm Grouped Audiophile Switches & Sliders with Hairline Dividers
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            AudiophileSliderRow(
                palette = palette,
                title = "BS2B 耳机自然声场",
                valueLabel = "${(cfg.bs2bCrossfeed * 100f).roundToInt()}%",
                value = cfg.bs2bCrossfeed,
                valueRange = 0f..1f,
                onValueChange = onCrossfeedChange,
            )
            ConsoleHairline(palette)

            AudiophileSliderRow(
                palette = palette,
                title = "M/S 声场宽度",
                valueLabel = "${(cfg.stereoWidth * 100f).roundToInt()}%",
                value = cfg.stereoWidth,
                valueRange = 0.5f..1.5f,
                onValueChange = onStereoWidthChange,
            )
            ConsoleHairline(palette)

            val balPct = (cfg.stereoBalance * 100f).roundToInt()
            val balText = when {
                abs(balPct) <= 2 -> "居中"
                balPct < 0 -> "L ${abs(balPct)}%"
                else -> "R $balPct%"
            }
            AudiophileSliderRow(
                palette = palette,
                title = "左右声道平衡",
                valueLabel = balText,
                value = cfg.stereoBalance,
                valueRange = -1f..1f,
                onValueChange = onBalanceChange,
            )
            ConsoleHairline(palette)

            AudiophileSwitchRow(
                palette = palette,
                title = "ITU-R BS.1770 响度归一化",
                subtitle = "目标 -14 LUFS 广播级响度一致",
                checked = cfg.lufsNormalization,
                onCheckedChange = onLufsNormToggle,
            )
            ConsoleHairline(palette)

            AudiophileSwitchRow(
                palette = palette,
                title = "4× 真峰值防削波限制器",
                subtitle = "砖墙过采样保护，杜绝数码削波",
                checked = cfg.truePeakLimiter,
                onCheckedChange = onLimiterToggle,
            )
            ConsoleHairline(palette)

            AudiophileSwitchRow(
                palette = palette,
                title = "24-bit TPDF 抖动",
                subtitle = "三角概率密度去量化失真",
                checked = cfg.tpdfDither24Bit,
                onCheckedChange = onDitherToggle,
            )
            ConsoleHairline(palette)

            // USB-C DAC Hardware Status Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onRefreshDac)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "USB-C DAC 硬件状态",
                        style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                    Text(
                        text = state.usbDacStatus,
                        style = SolType.Micro.copy(
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = if (state.usbDacStatus.contains("Bit-Perfect")) {
                            if (palette.isDark) WalkmanGoldDark else WalkmanGoldLight
                        } else {
                            palette.blue
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "重新探测",
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink3,
                )
            }
        }
    }
}

@Composable
private fun FrequencyResponseCurveCanvas(
    gainsDb: List<Float>,
    accent: Color,
    gridColor: Color,
    zeroLineColor: Color,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val padV = 10.dp.toPx()
        val usableH = (h - padV * 2f).coerceAtLeast(1f)
        val zeroY = padV + usableH * 0.5f

        // Subtle horizontal dB gridlines (+12, +6, 0, -6, -12)
        val gridLevels = listOf(-12f, -6f, 0f, 6f, 12f)
        gridLevels.forEach { db ->
            val y = padV + ((12f - db) / 24f) * usableH
            drawLine(
                color = if (db == 0f) zeroLineColor else gridColor.copy(alpha = 0.55f),
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = if (db == 0f) 1.dp.toPx() else 0.5.dp.toPx(),
            )
        }

        val count = 10
        val stepX = w / count
        val points = Array(count) { i ->
            val db = gainsDb.getOrElse(i) { 0f }.coerceIn(-12f, 12f)
            val x = (i + 0.5f) * stepX
            val y = padV + ((12f - db) / 24f) * usableH
            Offset(x, y)
        }

        // Subtle vertical octave guide ticks
        for (i in 0 until count) {
            val x = points[i].x
            drawLine(
                color = gridColor.copy(alpha = 0.35f),
                start = Offset(x, padV),
                end = Offset(x, h - padV),
                strokeWidth = 0.5.dp.toPx(),
            )
        }

        // Smooth Catmull-Rom -> Cubic Bézier frequency-response spline
        val strokePath = Path()
        val fillPath = Path()
        strokePath.moveTo(0f, points[0].y)
        strokePath.lineTo(points[0].x, points[0].y)

        fillPath.moveTo(0f, zeroY)
        fillPath.lineTo(0f, points[0].y)
        fillPath.lineTo(points[0].x, points[0].y)

        for (i in 0 until count - 1) {
            val p0 = points[max(0, i - 1)]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = points[kotlin.math.min(count - 1, i + 2)]

            val cp1x = p1.x + (p2.x - p0.x) / 6f
            val cp1y = (p1.y + (p2.y - p0.y) / 6f).coerceIn(padV, h - padV)
            val cp2x = p2.x - (p3.x - p1.x) / 6f
            val cp2y = (p2.y - (p3.y - p1.y) / 6f).coerceIn(padV, h - padV)

            strokePath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2.x, p2.y)
            fillPath.cubicTo(cp1x, cp1y, cp2x, cp2y, p2.x, p2.y)
        }

        strokePath.lineTo(w, points.last().y)
        fillPath.lineTo(w, points.last().y)
        fillPath.lineTo(w, zeroY)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    accent.copy(alpha = if (isDark) 0.28f else 0.18f),
                    accent.copy(alpha = 0.04f),
                    accent.copy(alpha = if (isDark) 0.22f else 0.14f),
                ),
                startY = padV,
                endY = h - padV,
            ),
        )

        drawPath(
            path = strokePath,
            color = accent,
            style = Stroke(
                width = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )

        // Luminous precision control nodes
        for (i in 0 until count) {
            val pt = points[i]
            val active = abs(gainsDb.getOrElse(i) { 0f }) >= 0.25f
            if (active) {
                drawCircle(
                    color = accent.copy(alpha = 0.24f),
                    radius = 6.dp.toPx(),
                    center = pt,
                )
            }
            drawCircle(
                color = accent,
                radius = if (active) 3.2.dp.toPx() else 2.2.dp.toPx(),
                center = pt,
            )
        }
    }
}

@Composable
private fun VerticalEqBandFader(
    freqLabel: String,
    gainDb: Float,
    palette: OrbitPalette,
    onGainChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var trackHeightPx by remember { mutableIntStateOf(1) }
    val latestOnGainChange by rememberUpdatedState(onGainChange)
    val dbClamped = gainDb.coerceIn(-12f, 12f)
    val dbText = when {
        abs(dbClamped) < 0.25f -> "0"
        dbClamped > 0f -> "+${dbClamped.roundToInt()}"
        else -> "${dbClamped.roundToInt()}"
    }

    fun updateFromY(yPx: Float) {
        val h = trackHeightPx.coerceAtLeast(1).toFloat()
        val frac = (1f - (yPx / h).coerceIn(0f, 1f))
        val rawDb = (frac * 24f) - 12f
        val snapped = (rawDb * 2f).roundToInt() / 2f
        latestOnGainChange(snapped.coerceIn(-12f, 12f))
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = dbText,
            style = SolType.Micro.copy(
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (abs(dbClamped) >= 0.25f) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (abs(dbClamped) >= 0.25f) palette.blue else palette.ink3,
            maxLines = 1,
            softWrap = false,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .onSizeChanged { trackHeightPx = it.height.coerceAtLeast(1) }
                .pointerInput(Unit) {
                    detectTapGestures { offset -> updateFromY(offset.y) }
                }
                .pointerInput(Unit) {
                    detectVerticalDragGestures { change, _ ->
                        change.consume()
                        updateFromY(change.position.y)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width * 0.5f
                val pad = 7.dp.toPx()
                val topY = pad
                val botY = size.height - pad
                val usable = (botY - topY).coerceAtLeast(1f)
                val midY = topY + usable * 0.5f
                val thumbY = topY + ((12f - dbClamped) / 24f) * usable

                // Background rail
                drawLine(
                    color = palette.border,
                    start = Offset(cx, topY),
                    end = Offset(cx, botY),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                // Zero center micro-tick
                drawLine(
                    color = palette.ink3.copy(alpha = 0.45f),
                    start = Offset(cx - 5.dp.toPx(), midY),
                    end = Offset(cx + 5.dp.toPx(), midY),
                    strokeWidth = 1.dp.toPx(),
                )

                // Active gain fill from 0 dB center to thumb
                if (abs(thumbY - midY) > 1f) {
                    drawLine(
                        color = palette.blue,
                        start = Offset(cx, midY),
                        end = Offset(cx, thumbY),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // Tactile fader thumb
                drawCircle(
                    color = palette.surface,
                    radius = 6.5.dp.toPx(),
                    center = Offset(cx, thumbY),
                )
                drawCircle(
                    color = if (abs(dbClamped) >= 0.25f) palette.blue else palette.ink2,
                    radius = 6.5.dp.toPx(),
                    center = Offset(cx, thumbY),
                    style = Stroke(width = 1.8.dp.toPx()),
                )
            }
        }

        Text(
            text = freqLabel,
            style = SolType.Micro.copy(fontSize = 9.5.sp, fontFamily = FontFamily.Monospace),
            color = palette.ink3,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun StudioTelemetryStrip(
    palette: OrbitPalette,
    telemetry: AudioDspTelemetrySnapshot,
) {
    val active = telemetry.isActive
    val lufsText = if (active && telemetry.lufsMomentary > -65f) {
        String.format(Locale.ROOT, "%.1f", telemetry.lufsMomentary)
    } else {
        "--.-"
    }
    val grVal = if (active) telemetry.limiterGrDb else 0f
    val grText = String.format(Locale.ROOT, "%.1f dB", grVal)
    val drText = if (active && telemetry.dynamicRangeDb > 0.1f) {
        String.format(Locale.ROOT, "DR %.1f", telemetry.dynamicRangeDb)
    } else {
        "TRUE-PEAK"
    }
    val isLimiting = active && grVal < -0.15f

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Dual L/R Calibrated Studio True-Peak VU Meters
            Column(
                modifier = Modifier.weight(1.45f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TruePeakVuBar(
                    channelLabel = "L",
                    peakLinear = if (active) telemetry.peakL else 0f,
                    palette = palette,
                )
                TruePeakVuBar(
                    channelLabel = "R",
                    peakLinear = if (active) telemetry.peakR else 0f,
                    palette = palette,
                )
            }

            // Vertical divider
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .height(30.dp)
                    .background(palette.border),
            )

            // LUFS Loudness Readout
            Column(
                modifier = Modifier.weight(0.75f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = lufsText,
                    style = SolType.BodyStrong.copy(
                        fontSize = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = palette.ink,
                    maxLines = 1,
                )
                Text(
                    text = "LUFS",
                    style = SolType.Micro.copy(fontSize = 9.5.sp, fontFamily = FontFamily.Monospace),
                    color = palette.ink3,
                )
            }

            // Limiter GR dB + Dynamic Range Readout
            Column(
                modifier = Modifier.weight(0.8f),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = grText,
                    style = SolType.BodyStrong.copy(
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (isLimiting) palette.amber else palette.ink,
                    maxLines = 1,
                )
                Text(
                    text = drText,
                    style = SolType.Micro.copy(fontSize = 9.5.sp, fontFamily = FontFamily.Monospace),
                    color = palette.ink3,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun TruePeakVuBar(
    channelLabel: String,
    peakLinear: Float,
    palette: OrbitPalette,
) {
    val safeLin = if (peakLinear.isFinite()) peakLinear.coerceAtLeast(0f) else 0f
    val db = if (safeLin > 1e-4f) (20.0 * log10(safeLin.toDouble())).toFloat().coerceIn(-60f, 0f) else -60f
    val fillFrac = ((db + 60f) / 60f).coerceIn(0f, 1f)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            text = channelLabel,
            style = SolType.Micro.copy(
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            ),
            color = palette.ink3,
            modifier = Modifier.width(10.dp),
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(6.dp),
        ) {
            val r = CornerRadius(size.height * 0.5f, size.height * 0.5f)
            drawRoundRect(
                color = palette.surfaceHigh,
                size = size,
                cornerRadius = r,
            )
            val fillW = size.width * fillFrac
            if (fillW > 1f) {
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        0.0f to palette.green,
                        0.72f to palette.green,
                        0.88f to palette.amber,
                        1.0f to palette.red,
                    ),
                    size = Size(fillW, size.height),
                    cornerRadius = r,
                )
            }
        }
    }
}

@Composable
private fun AudiophileSliderRow(
    palette: OrbitPalette,
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
            )
            Text(
                text = valueLabel,
                style = SolType.Micro.copy(
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = palette.blue,
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = palette.blue,
                activeTrackColor = palette.blue,
                inactiveTrackColor = palette.border,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
        )
    }
}

@Composable
private fun AudiophileSwitchRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
            )
            Text(
                text = subtitle,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SolSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun ConsoleHairline(palette: OrbitPalette) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp)
            .height(0.5.dp)
            .background(palette.hairline),
    )
}

// ==================== Tab 2: Library, Video & Public Discovery (曲库与发现) ====================

@Composable
private fun LibraryAndDiscoveryTab(
    palette: OrbitPalette,
    state: OpenMediaState,
    section: Int,
    onSelectSection: (Int) -> Unit,
    showAddAudioUrl: Boolean,
    audioUrlDraft: String,
    audioTitleDraft: String,
    onToggleAddAudioUrl: () -> Unit,
    onAudioUrlChange: (String) -> Unit,
    onAudioTitleChange: (String) -> Unit,
    onPasteAudioUrl: () -> Unit,
    onSubmitAudioUrl: (Boolean) -> Unit,
    showAddVideoUrl: Boolean,
    videoUrlDraft: String,
    videoTitleDraft: String,
    onToggleAddVideoUrl: () -> Unit,
    onVideoUrlChange: (String) -> Unit,
    onVideoTitleChange: (String) -> Unit,
    onPasteVideoUrl: () -> Unit,
    onSubmitVideoUrl: (Boolean) -> Unit,
    searchQuery: String,
    crawlUrlDraft: String,
    onSearchQueryChange: (String) -> Unit,
    onCrawlUrlChange: (String) -> Unit,
    onPasteCrawlUrl: () -> Unit,
    onScanDeviceMedia: () -> Unit,
    onPickLocalAudio: () -> Unit,
    onPickLocalVideo: () -> Unit,
    onPlayAudio: (OpenMediaItem) -> Unit,
    onRemoveAudio: (OpenMediaItem) -> Unit,
    onSelectVideo: (OpenMediaItem) -> Unit,
    onCloseVideo: () -> Unit,
    onRemoveVideo: (OpenMediaItem) -> Unit,
    onSearchMusic: (String) -> Unit,
    onSearchVideo: (String) -> Unit,
    onCrawlUrl: (String) -> Unit,
    onAddDiscoveryOnly: (OpenMediaItem) -> Unit,
    onAddDiscoveryAndPlay: (OpenMediaItem) -> Unit,
) {
    // 1. Clean 1-Tap Hero Action: 扫描手机无损音乐与视频
    Button(
        enabled = !state.crawling,
        onClick = onScanDeviceMedia,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.blueContainer,
            contentColor = palette.onBlueContainer,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (state.crawling) "正在扫描手机无损音乐与视频…" else "扫描手机无损音乐与视频",
            style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            softWrap = false,
        )
    }

    // 2. Clean 2-Option Sub-Toggle: 本机音乐 / 视频与链接
    AudiophileSegmentedBar(
        palette = palette,
        labels = listOf(
            "本机音乐 (${state.audioLibrary.size})",
            "视频与链接 (${state.videoLibrary.size})",
        ),
        selectedIndex = section.coerceIn(0, 1),
        onSelect = onSelectSection,
    )

    if (section == 0) {
        // Quick unobtrusive import bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(
                onClick = onPickLocalAudio,
                shape = SolShapes.Pill,
                border = BorderStroke(0.75.dp, palette.border),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text("+ 导入无损音频", fontSize = 12.5.sp, color = palette.ink, maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onToggleAddAudioUrl,
                shape = SolShapes.Pill,
                border = BorderStroke(0.75.dp, palette.border),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (showAddAudioUrl) "收起直链" else "+ 添加音频链接",
                    fontSize = 12.5.sp,
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (showAddAudioUrl) {
            InlineAddUrlCard(
                palette = palette,
                header = "添加公开音频直链（HTTPS FLAC / WAV / MP3 / 电台）",
                urlDraft = audioUrlDraft,
                titleDraft = audioTitleDraft,
                urlPlaceholder = "https://example.com/master.flac",
                titlePlaceholder = "曲目标题（选填，留空自动识别）",
                onUrlChange = onAudioUrlChange,
                onTitleChange = onAudioTitleChange,
                onPaste = onPasteAudioUrl,
                onAddOnly = { onSubmitAudioUrl(false) },
                onAddAndPlay = { onSubmitAudioUrl(true) },
            )
        }

        // Crisp Uncluttered Music List (generous 58dp rows inside a single clean grouped container)
        if (state.audioLibrary.isEmpty()) {
            EmptyLibraryHint(
                palette = palette,
                text = "暂无音频曲目。轻点上方「扫描手机无损音乐与视频」即可一键导入本机 FLAC / WAV / MP3 曲库。",
            )
        } else {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    state.audioLibrary.forEachIndexed { idx, item ->
                        val isCurrent = state.currentAudio?.id == item.id
                        CleanMediaRow(
                            palette = palette,
                            item = item,
                            isActive = isCurrent,
                            isPlayingNow = isCurrent && state.isAudioPlaying,
                            onClick = { onPlayAudio(item) },
                            onRemove = { onRemoveAudio(item) },
                        )
                        if (idx < state.audioLibrary.lastIndex) {
                            ConsoleHairline(palette)
                        }
                    }
                }
            }
        }
    } else {
        // Video Player + Video Library + Public Discovery / Web Media Extractor
        val activeVideo = state.currentVideo
        if (activeVideo != null) {
            EmbeddedVideoPlayerCard(
                palette = palette,
                video = activeVideo,
                onClose = onCloseVideo,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(
                onClick = onPickLocalVideo,
                shape = SolShapes.Pill,
                border = BorderStroke(0.75.dp, palette.border),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text("+ 导入本地视频", fontSize = 12.5.sp, color = palette.ink, maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = onToggleAddVideoUrl,
                shape = SolShapes.Pill,
                border = BorderStroke(0.75.dp, palette.border),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (showAddVideoUrl) "收起直链" else "+ 添加视频链接",
                    fontSize = 12.5.sp,
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (showAddVideoUrl) {
            InlineAddUrlCard(
                palette = palette,
                header = "添加公开视频直链（HTTPS MP4 / WebM / M3U8）",
                urlDraft = videoUrlDraft,
                titleDraft = videoTitleDraft,
                urlPlaceholder = "https://example.com/movie.mp4",
                titlePlaceholder = "视频名称（选填，留空自动识别）",
                onUrlChange = onVideoUrlChange,
                onTitleChange = onVideoTitleChange,
                onPaste = onPasteVideoUrl,
                onAddOnly = { onSubmitVideoUrl(false) },
                onAddAndPlay = { onSubmitVideoUrl(true) },
            )
        }

        if (state.videoLibrary.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    state.videoLibrary.forEachIndexed { idx, item ->
                        val isCurrent = activeVideo?.id == item.id
                        CleanMediaRow(
                            palette = palette,
                            item = item,
                            isActive = isCurrent,
                            isPlayingNow = isCurrent,
                            onClick = { onSelectVideo(item) },
                            onRemove = { onRemoveVideo(item) },
                        )
                        if (idx < state.videoLibrary.lastIndex) {
                            ConsoleHairline(palette)
                        }
                    }
                }
            }
        }

        // Public Media Search & Web Link Extractor
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "公开电台检索与网页媒体提取",
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                    color = palette.ink,
                )
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { onSearchQueryChange(it.take(80)) },
                    placeholder = { Text("输入流派或主题，如 lofi / piano / jazz…", fontSize = 12.5.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DISCOVERY_TAGS.forEach { tag ->
                        val selected = searchQuery.equals(tag, ignoreCase = true)
                        Surface(
                            onClick = { onSearchQueryChange(tag) },
                            shape = SolShapes.Pill,
                            color = if (selected) palette.blueContainer else palette.surfaceHigh,
                        ) {
                            Text(
                                text = tag,
                                style = SolType.Micro.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (selected) palette.onBlueContainer else palette.ink2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !state.crawling,
                        onClick = { onSearchMusic(searchQuery.ifBlank { "lofi" }) },
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("检索音频", fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        enabled = !state.crawling,
                        onClick = { onSearchVideo(searchQuery.ifBlank { "nature" }) },
                        shape = SolShapes.Pill,
                        border = BorderStroke(0.75.dp, palette.border),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("检索视频", fontSize = 12.5.sp, color = palette.ink, maxLines = 1, softWrap = false)
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(palette.hairline),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "网页 / RSS / M3U8 媒体直链提取",
                        style = SolType.Label.copy(fontSize = 12.5.sp),
                        color = palette.ink2,
                    )
                    Text(
                        text = "粘贴",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .clickable(role = Role.Button, onClick = onPasteCrawlUrl)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                OutlinedTextField(
                    value = crawlUrlDraft,
                    onValueChange = { onCrawlUrlChange(it.take(1024)) },
                    placeholder = { Text("粘贴公开网页、播客 RSS 或 M3U8 地址…", fontSize = 12.5.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = !state.crawling && crawlUrlDraft.isNotBlank(),
                    onClick = { onCrawlUrl(crawlUrlDraft) },
                    shape = SolShapes.Pill,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (state.crawling) "正在安全提取…" else "安全提取公开媒体",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        if (state.crawlResults.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    state.crawlResults.forEachIndexed { idx, item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 58.dp)
                                .clickable { onAddDiscoveryAndPlay(item) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = item.title,
                                    style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${item.artistOrSource}${if (item.coverNote.isNotBlank()) " · ${item.coverNote}" else ""}",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FormatBadgePill(
                                badge = if (item.kind == MediaKind.AUDIO) "音频" else "视频",
                                isLossless = false,
                                palette = palette,
                            )
                            Text(
                                text = "收藏",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.blue,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable { onAddDiscoveryOnly(item) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        if (idx < state.crawlResults.lastIndex) {
                            ConsoleHairline(palette)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanMediaRow(
    palette: OrbitPalette,
    item: OpenMediaItem,
    isActive: Boolean,
    isPlayingNow: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val badge = resolveFormatBadge(item)
    val isLossless = badge in LOSSLESS_BADGES

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .background(if (isActive) palette.blueContainer.copy(alpha = 0.45f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Minimal active / format indicator dot
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(if (isActive) palette.blue else palette.surfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (isPlayingNow && item.kind == MediaKind.AUDIO) {
                PlayPauseIcon(
                    isPlaying = true,
                    tint = palette.onBlue,
                    modifier = Modifier.size(14.dp),
                )
            } else {
                PlayPauseIcon(
                    isPlaying = false,
                    tint = if (isActive) palette.onBlue else palette.ink2,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = SolType.Body.copy(
                    fontSize = 14.5.sp,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (isActive) palette.blue else palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(item.artistOrSource)
                    if (item.coverNote.isNotBlank()) {
                        append(" · ")
                        append(item.coverNote)
                    }
                },
                style = SolType.Micro.copy(fontSize = 12.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        FormatBadgePill(
            badge = badge,
            isLossless = isLossless,
            palette = palette,
        )

        Text(
            text = "×",
            style = SolType.Body.copy(fontSize = 16.sp),
            color = palette.ink3,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onRemove)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

// ==================== Embedded Native Video Player ====================

@Composable
private fun EmbeddedVideoPlayerCard(
    palette: OrbitPalette,
    video: OpenMediaItem,
    onClose: () -> Unit,
) {
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var loadedUri by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var posMs by remember { mutableLongStateOf(0L) }
    var durMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(video.uri, isPlaying) {
        while (isPlaying) {
            val vv = videoViewRef
            if (vv != null) {
                runCatching {
                    posMs = vv.currentPosition.toLong().coerceAtLeast(0L)
                    val d = vv.duration.toLong()
                    if (d > 0L) durMs = d
                }
            }
            delay(500L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { videoViewRef?.stopPlayback() }
            videoViewRef = null
            mediaPlayerRef = null
            loadedUri = null
        }
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(Color.Black),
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
                        val vv = VideoView(ctx).apply {
                            layoutParams = FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                Gravity.CENTER,
                            )
                            setZOrderMediaOverlay(true)
                            val controller = MediaController(ctx)
                            controller.setAnchorView(container)
                            setMediaController(controller)

                            setOnPreparedListener { mp ->
                                mediaPlayerRef = mp
                                isBuffering = false
                                errorMsg = null
                                durMs = runCatching { mp.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                                val vol = if (isMuted) 0f else 1f
                                runCatching { mp.setVolume(vol, vol) }
                                start()
                                isPlaying = true
                            }
                            setOnCompletionListener {
                                isPlaying = false
                            }
                            setOnErrorListener { _, what, extra ->
                                isBuffering = false
                                isPlaying = false
                                val curUri = loadedUri ?: video.uri
                                errorMsg = if (curUri.startsWith("http://", ignoreCase = true)) {
                                    "无法播放明文 HTTP 视频（系统安全策略要求 HTTPS，code=$what/$extra）"
                                } else {
                                    "视频解码或加载失败（code=$what/$extra），可尝试切换其他片源"
                                }
                                true
                            }
                        }
                        container.addView(vv)
                        videoViewRef = vv
                        container
                    },
                    update = { container ->
                        val vv = container.getChildAt(0) as? VideoView ?: return@AndroidView
                        videoViewRef = vv
                        if (loadedUri != video.uri) {
                            loadedUri = video.uri
                            mediaPlayerRef = null
                            isBuffering = true
                            isPlaying = false
                            errorMsg = null
                            posMs = 0L
                            durMs = 0L
                            runCatching {
                                vv.stopPlayback()
                                val parsed = Uri.parse(video.uri)
                                if (video.isLocal || video.uri.startsWith("content://", ignoreCase = true)) {
                                    vv.setVideoURI(parsed)
                                } else {
                                    vv.setVideoURI(parsed, mapOf("User-Agent" to SolOpenMediaEngine.MEDIA_USER_AGENT))
                                }
                                vv.requestFocus()
                            }.onFailure { err ->
                                isBuffering = false
                                errorMsg = "无法打开视频地址：${err.message?.take(48) ?: "格式不受支持"}"
                            }
                        }
                    },
                )

                if (isBuffering && errorMsg == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        color = Color.White,
                    )
                }

                if (!errorMsg.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color.Black.copy(alpha = 0.78f),
                        modifier = Modifier.padding(14.dp),
                    ) {
                        Text(
                            text = errorMsg!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = Color(0xFFFFB4AB),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = video.title,
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${video.artistOrSource} · ${formatDurationMs(posMs)} / ${if (durMs > 0L) formatDurationMs(durMs) else "流媒体"}",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontFamily = FontFamily.Monospace),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = {
                            runCatching { videoViewRef?.stopPlayback() }
                            isPlaying = false
                            onClose()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("关闭", fontSize = 12.sp, color = palette.red)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            val vv = videoViewRef ?: return@OutlinedButton
                            runCatching {
                                val target = (vv.currentPosition - 10_000).coerceAtLeast(0)
                                vv.seekTo(target)
                                posMs = target.toLong()
                            }
                        },
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text("-10s", fontSize = 12.sp, maxLines = 1, softWrap = false) }

                    Button(
                        onClick = {
                            val vv = videoViewRef ?: return@Button
                            runCatching {
                                if (vv.isPlaying) {
                                    vv.pause()
                                    isPlaying = false
                                } else {
                                    vv.start()
                                    isPlaying = true
                                }
                            }
                        },
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = if (isPlaying) "暂停" else "播放",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val vv = videoViewRef ?: return@OutlinedButton
                            runCatching {
                                val maxDur = vv.duration
                                val rawTarget = vv.currentPosition + 10_000
                                val target = if (maxDur > 0) rawTarget.coerceAtMost(maxDur) else rawTarget
                                vv.seekTo(target)
                                posMs = target.toLong()
                            }
                        },
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text("+10s", fontSize = 12.sp, maxLines = 1, softWrap = false) }

                    OutlinedButton(
                        onClick = {
                            val nextMute = !isMuted
                            isMuted = nextMute
                            val vol = if (nextMute) 0f else 1f
                            runCatching { mediaPlayerRef?.setVolume(vol, vol) }
                        },
                        shape = SolShapes.Pill,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = if (isMuted) "已静音" else "有声",
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

// ==================== Shared Refined Audiophile UI Primitives ====================

@Composable
private fun AudiophileSegmentedBar(
    palette: OrbitPalette,
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            labels.forEachIndexed { idx, label ->
                val selected = selectedIndex == idx
                Surface(
                    onClick = { onSelect(idx) },
                    shape = RoundedCornerShape(11.dp),
                    color = if (selected) palette.surface else Color.Transparent,
                    shadowElevation = if (selected && !palette.isDark) 1.5.dp else 0.dp,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = label,
                        style = SolType.Caption.copy(
                            fontSize = 12.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) palette.ink else palette.ink3,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MicroToolbarPill(
    palette: OrbitPalette,
    label: String,
    active: Boolean,
    isAmber: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        isAmber -> palette.amberSoft
        active -> palette.blueContainer
        else -> palette.surface
    }
    val fg = when {
        isAmber -> palette.amber
        active -> palette.onBlueContainer
        else -> palette.ink2
    }
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = bg,
        border = BorderStroke(0.5.dp, if (active || isAmber) Color.Transparent else palette.border),
        modifier = modifier,
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(
                fontSize = 12.sp,
                fontWeight = if (active || isAmber) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
        )
    }
}

@Composable
private fun FormatBadgePill(
    badge: String,
    isLossless: Boolean,
    palette: OrbitPalette,
) {
    val fg = if (isLossless) {
        if (palette.isDark) WalkmanGoldDark else WalkmanGoldLight
    } else {
        palette.ink3
    }
    val bg = if (isLossless) {
        if (palette.isDark) WalkmanGoldSoftDark else WalkmanGoldSoftLight
    } else {
        palette.surfaceHigh
    }
    Text(
        text = badge,
        style = SolType.Micro.copy(
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
        ),
        color = fg,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun PlayPauseIcon(
    isPlaying: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (isPlaying) {
            val barW = w * 0.24f
            val barH = h * 0.72f
            val top = (h - barH) * 0.5f
            val r = CornerRadius(barW * 0.4f, barW * 0.4f)
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.20f, top),
                size = Size(barW, barH),
                cornerRadius = r,
            )
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.56f, top),
                size = Size(barW, barH),
                cornerRadius = r,
            )
        } else {
            val path = Path().apply {
                moveTo(w * 0.26f, h * 0.16f)
                lineTo(w * 0.84f, h * 0.50f)
                lineTo(w * 0.26f, h * 0.84f)
                close()
            }
            drawPath(path = path, color = tint)
        }
    }
}

@Composable
private fun SkipTrackIcon(
    isNext: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.12f
        val top = h * 0.20f
        val bot = h * 0.80f
        val midY = h * 0.50f
        if (isNext) {
            val tri = Path().apply {
                moveTo(w * 0.18f, top)
                lineTo(w * 0.68f, midY)
                lineTo(w * 0.18f, bot)
                close()
            }
            drawPath(tri, color = tint)
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.72f, top),
                size = Size(barW, bot - top),
                cornerRadius = CornerRadius(barW * 0.4f, barW * 0.4f),
            )
        } else {
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.16f, top),
                size = Size(barW, bot - top),
                cornerRadius = CornerRadius(barW * 0.4f, barW * 0.4f),
            )
            val tri = Path().apply {
                moveTo(w * 0.82f, top)
                lineTo(w * 0.32f, midY)
                lineTo(w * 0.82f, bot)
                close()
            }
            drawPath(tri, color = tint)
        }
    }
}

@Composable
private fun InlineAddUrlCard(
    palette: OrbitPalette,
    header: String,
    urlDraft: String,
    titleDraft: String,
    urlPlaceholder: String,
    titlePlaceholder: String,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onPaste: () -> Unit,
    onAddOnly: () -> Unit,
    onAddAndPlay: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = header,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onPaste,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("粘贴", fontSize = 12.sp, color = palette.blue)
                }
            }
            OutlinedTextField(
                value = urlDraft,
                onValueChange = { onUrlChange(it.take(1024)) },
                placeholder = { Text(urlPlaceholder, fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = titleDraft,
                onValueChange = { onTitleChange(it.take(72)) },
                placeholder = { Text(titlePlaceholder, fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = urlDraft.isNotBlank(),
                    onClick = onAddOnly,
                    shape = SolShapes.Pill,
                    modifier = Modifier.weight(1f),
                ) { Text("加入列表", fontSize = 12.sp, maxLines = 1, softWrap = false) }
                Button(
                    enabled = urlDraft.isNotBlank(),
                    onClick = onAddAndPlay,
                    shape = SolShapes.Pill,
                    modifier = Modifier.weight(1f),
                ) { Text("加入并播放", fontSize = 12.sp, maxLines = 1, softWrap = false) }
            }
        }
    }
}

@Composable
private fun EmptyLibraryHint(palette: OrbitPalette, text: String) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.75.dp, palette.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
            color = palette.ink2,
            modifier = Modifier.padding(16.dp),
        )
    }
}

private val LOSSLESS_BADGES = setOf("FLAC", "WAV", "ALAC", "DSD", "Hi-Res")

private fun resolveFormatBadge(item: OpenMediaItem): String {
    val codec = SolHiResAudioPipeline.inferCodecTagFromText("${item.licenseTag} ${item.coverNote} ${item.uri}")
    if (codec.isNotBlank()) return codec
    if (item.kind == MediaKind.VIDEO) {
        val ext = item.uri.substringBefore('?').substringAfterLast('.', "").uppercase(Locale.ROOT)
        return when (ext) {
            "MP4", "WEBM", "MKV", "M3U8" -> ext
            else -> if (item.isLocal) "本机" else "视频"
        }
    }
    return when {
        item.licenseTag.contains("Radio", ignoreCase = true) -> "RADIO"
        item.isLocal -> "Hi-Res"
        else -> "STREAM"
    }
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
}

private fun formatCountdownSec(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val mins = safe / 60
    val secs = safe % 60
    return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
}

private fun formatSpeedChip(speed: Float): String {
    val num = if (speed % 1f == 0f) {
        String.format(Locale.ROOT, "%.1f", speed)
    } else {
        String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.')
    }
    return "${num}×"
}

private fun readClipboardText(context: Context): String {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    return runCatching {
        cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim()
    }.getOrDefault("")
}
