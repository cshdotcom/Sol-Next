/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Flagship Apple Utilities / Nothing OS Essential Apps Suite)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.osapps

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.graphics.SolAudioHarmonicShaderCanvas
import ai.sol.next.ui.graphics.SolLiquidAuraBackdrop
import ai.sol.next.ui.graphics.SolSpecularGlassCard
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

enum class EssentialAppKind(val labelZh: String, val emoji: String) {
    DIALER("电话拨号", "📞"),
    CALCULATOR("计算器", "🧮"),
    CLOCK("时钟秒表", "⏰"),
    CALENDAR("日历日程", "📅"),
    RECORDER("录音机", "🎙️"),
    TOOLS_SENSORS("手电指南针", "🔦"),
    BROWSER("轻浏览器", "🌐"),
    FILES("文件管理", "📂"),
}

/**
 * Sol Next v9.5.0 Built-In Essential Phone Apps Suite — Apple Utilities / Nothing OS Aesthetic:
 * 8 zero-bloat, 100% clean-room native Android utilities framed inside an airy 2-column launcher
 * with spacious 96dp specular cards, crisp custom Canvas vector glyphs, and a clean back-arrow
 * top bar when inside any sub-tool.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolEssentialAppsSheet(
    app: SolNextApp,
    isDark: Boolean,
    initialApp: EssentialAppKind? = null,
    onDismiss: () -> Unit,
    onAskSolSummarizeUrl: (String) -> Unit = {},
    onCrawlUrlMedia: (String) -> Unit = {},
    onPlaceAiCall: (String) -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val reduceMotion = SolTheme.reduceMotion
    // Open the airy 2-column Utilities Launcher when initialApp is null,
    // or jump straight into ANY specifically requested tool (including DIALER!) with 1-tap Back Arrow to the Launcher.
    var activeApp by remember(initialApp) {
        mutableStateOf<EssentialAppKind?>(initialApp)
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
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Clean Apple Utilities / Nothing OS Top Bar (with Back Arrow inside sub-tools)
            EssentialSheetTopBar(
                activeApp = activeApp,
                palette = palette,
                onBackToLauncher = { activeApp = null },
                onDismiss = onDismiss,
            )

            AnimatedContent(
                targetState = activeApp,
                transitionSpec = {
                    val spec = if (reduceMotion) snap<Float>() else tween<Float>(durationMillis = 180)
                    fadeIn(spec) togetherWith fadeOut(spec)
                },
                label = "essential_apps_route",
            ) { current ->
                if (current == null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        EssentialUtilitiesLauncherGrid(
                            app = app,
                            palette = palette,
                            onSelectApp = { activeApp = it },
                        )
                    }
                } else if (current == EssentialAppKind.BROWSER) {
                    EssentialBrowserPanel(
                        palette = palette,
                        onAskSolSummarizeUrl = { url ->
                            onAskSolSummarizeUrl(url)
                            onDismiss()
                        },
                        onCrawlUrlMedia = { url ->
                            onCrawlUrlMedia(url)
                            onDismiss()
                        },
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        when (current) {
                            EssentialAppKind.DIALER -> EssentialDialerPanel(
                                palette = palette,
                                onPlaceAiCall = { num ->
                                    onPlaceAiCall(num)
                                    onDismiss()
                                },
                            )
                            EssentialAppKind.CALCULATOR -> EssentialCalculatorPanel(palette = palette)
                            EssentialAppKind.CLOCK -> EssentialClockPanel(app = app, palette = palette)
                            EssentialAppKind.CALENDAR -> EssentialCalendarPanel(app = app, palette = palette)
                            EssentialAppKind.RECORDER -> EssentialRecorderPanel(app = app, palette = palette)
                            EssentialAppKind.TOOLS_SENSORS -> EssentialSensorsTorchPanel(palette = palette)
                            EssentialAppKind.FILES -> EssentialFilesPanel(app = app, palette = palette)
                            EssentialAppKind.BROWSER -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EssentialSheetTopBar(
    activeApp: EssentialAppKind?,
    palette: OrbitPalette,
    onBackToLauncher: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (activeApp != null) {
                Surface(
                    onClick = onBackToLauncher,
                    shape = CircleShape,
                    color = palette.surface,
                    border = BorderStroke(0.8.dp, palette.border),
                    modifier = Modifier.size(40.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        UtilityGlyphIcon(UtilityGlyphKind.BACK_ARROW, tint = palette.ink, size = 18.dp)
                    }
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = activeApp?.labelZh ?: "实用工具",
                    style = SolType.LargeTitle.copy(
                        fontSize = if (activeApp == null) 24.sp else 20.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = activeApp?.let { essentialToolSubtitle(it) } ?: "原生离线 · 8 项随身工具",
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Surface(
            onClick = onDismiss,
            shape = CircleShape,
            color = palette.surfaceHigh,
            border = BorderStroke(0.75.dp, palette.border),
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                UtilityGlyphIcon(UtilityGlyphKind.CLOSE, tint = palette.ink2, size = 16.dp)
            }
        }
    }
}

private fun essentialToolSubtitle(kind: EssentialAppKind): String = when (kind) {
    EssentialAppKind.DIALER -> "系统直拨 · AI 智能代打"
    EssentialAppKind.CALCULATOR -> "科学运算 · 实时预览"
    EssentialAppKind.CLOCK -> "世界时间 · 秒表 · 倒计时"
    EssentialAppKind.CALENDAR -> "月历视图 · 本地日程"
    EssentialAppKind.RECORDER -> "本机高清 AAC 录音"
    EssentialAppKind.TOOLS_SENSORS -> "闪光灯 · 指南针 · 水平仪"
    EssentialAppKind.BROWSER -> "轻量网页 · AI 一键总结"
    EssentialAppKind.FILES -> "录音 · 导出报告 · 安装包"
}

// =================================================================================================
// Airy 2-Column Apple Utilities / Nothing OS Launcher Grid (Spacious 96dp Specular Cards)
// =================================================================================================

@Composable
private fun EssentialUtilitiesLauncherGrid(
    app: SolNextApp,
    palette: OrbitPalette,
    onSelectApp: (EssentialAppKind) -> Unit,
) {
    val today = remember { LocalDate.now() }
    var nowClockLabel by remember { mutableStateOf(currentShortTimeLabel()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowClockLabel = currentShortTimeLabel()
            delay(15_000L)
        }
    }

    val todayEventCount = remember(app, today) {
        val iso = today.toString()
        loadLocalCalendarEvents(app).count { it.dateIso == iso }
    }
    val recordingCount = remember(app) {
        listAudioRecordings(File(app.filesDir, "recordings")).size
    }

    val cardRows = remember(nowClockLabel, todayEventCount, recordingCount, today) {
        listOf(
            EssentialAppKind.DIALER to "直拨 · AI 代打",
            EssentialAppKind.CALCULATOR to "科学运算 · 历史",
            EssentialAppKind.CLOCK to "$nowClockLabel · 世界时间",
            EssentialAppKind.CALENDAR to if (todayEventCount > 0) "${today.monthValue}月${today.dayOfMonth}日 · $todayEventCount 条日程" else "${today.monthValue}月${today.dayOfMonth}日 · 今日空闲",
            EssentialAppKind.RECORDER to if (recordingCount > 0) "已保存 $recordingCount 条录音" else "本地 AAC 高清",
            EssentialAppKind.TOOLS_SENSORS to "手电 · 指南针 · 水平仪",
            EssentialAppKind.BROWSER to "轻浏览 · AI 总结",
            EssentialAppKind.FILES to "录音 · 文档 · APK",
        ).chunked(2)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        cardRows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                rowItems.forEach { (kind, status) ->
                    EssentialLauncherCard(
                        kind = kind,
                        status = status,
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectApp(kind) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EssentialLauncherCard(
    kind: EssentialAppKind,
    status: String,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val accent = when (kind) {
        EssentialAppKind.DIALER -> palette.green
        EssentialAppKind.CALCULATOR -> palette.blue
        EssentialAppKind.CLOCK -> palette.amber
        EssentialAppKind.CALENDAR -> palette.red
        EssentialAppKind.RECORDER -> palette.red
        EssentialAppKind.TOOLS_SENSORS -> palette.amber
        EssentialAppKind.BROWSER -> palette.blue
        EssentialAppKind.FILES -> palette.green
    }
    val glyph = when (kind) {
        EssentialAppKind.DIALER -> UtilityGlyphKind.DIALER
        EssentialAppKind.CALCULATOR -> UtilityGlyphKind.CALCULATOR
        EssentialAppKind.CLOCK -> UtilityGlyphKind.CLOCK
        EssentialAppKind.CALENDAR -> UtilityGlyphKind.CALENDAR
        EssentialAppKind.RECORDER -> UtilityGlyphKind.RECORDER
        EssentialAppKind.TOOLS_SENSORS -> UtilityGlyphKind.COMPASS
        EssentialAppKind.BROWSER -> UtilityGlyphKind.BROWSER
        EssentialAppKind.FILES -> UtilityGlyphKind.FILES
    }

    SolSpecularGlassCard(
        containerColor = palette.surface,
        borderColor = palette.border,
        shape = RoundedCornerShape(22.dp),
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        modifier = modifier.heightIn(min = 98.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = if (palette.isDark) 0.18f else 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    UtilityGlyphIcon(glyph, tint = accent, size = 21.dp)
                }
                UtilityGlyphIcon(
                    UtilityGlyphKind.CHEVRON_RIGHT,
                    tint = palette.ink3.copy(alpha = 0.6f),
                    size = 14.dp,
                )
            }
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = kind.labelZh,
                    style = SolType.BodyStrong.copy(fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = status,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun currentShortTimeLabel(): String =
    ZonedDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm", Locale.US))

// ===========================================================================
// 1. DIALER (内置电话拨号盘 — Tactile Apple Keypad + AI Proxy Call)
// ===========================================================================
@Composable
private fun EssentialDialerPanel(
    palette: OrbitPalette,
    onPlaceAiCall: (String) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var rawNumber by remember { mutableStateOf("") }
    var statusTip by remember { mutableStateOf<String?>(null) }

    val quickShortcuts = remember {
        listOf(
            "10086" to "移动",
            "10010" to "联通",
            "10000" to "电信",
            "12306" to "铁路",
            "114" to "查号",
            "120" to "急救",
        )
    }
    val keypadRows = remember {
        listOf(
            listOf("1" to " ", "2" to "ABC", "3" to "DEF"),
            listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
            listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
            listOf("*" to "", "0" to "+", "#" to ""),
        )
    }

    // Spacious Number Display
    SolSpecularGlassCard(
        containerColor = palette.surface,
        borderColor = palette.border,
        shape = RoundedCornerShape(24.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = if (rawNumber.isEmpty()) "输入号码" else formatPhoneNumber(rawNumber),
                style = SolType.Display.copy(
                    fontSize = if (rawNumber.length > 14) 24.sp else 32.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                    letterSpacing = 0.5.sp,
                ),
                color = if (rawNumber.isEmpty()) palette.ink3 else palette.ink,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = {
                        if (rawNumber.length < 24) {
                            rawNumber += "+"
                            statusTip = null
                        }
                    },
                    shape = SolShapes.Pill,
                    color = palette.blueContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("+ 国际区号"),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (rawNumber.isNotEmpty()) {
                        Surface(
                            onClick = {
                                rawNumber = ""
                                statusTip = null
                            },
                            shape = SolShapes.Pill,
                            color = palette.surfaceHigh,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("清空"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                        Surface(
                            onClick = {
                                rawNumber = rawNumber.dropLast(1)
                                statusTip = null
                            },
                            shape = SolShapes.Pill,
                            color = palette.surfaceHigh,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("⌫ 退格"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    // Calm Quick Dial Shortcuts
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        quickShortcuts.forEach { (num, label) ->
            UtilityChoicePill(
                label = "$label $num",
                selected = rawNumber == num,
                palette = palette,
                onClick = {
                    rawNumber = num
                    statusTip = "已填入 $label ($num)"
                },
            )
        }
    }

    // Spacious Tactile 3x4 Keypad (62dp keys)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        keypadRows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                row.forEach { (digit, sub) ->
                    Surface(
                        onClick = {
                            if (rawNumber.length < 24) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                rawNumber += digit
                                statusTip = null
                            }
                        },
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.8.dp, palette.border),
                        modifier = Modifier
                            .weight(1f)
                            .height(62.dp),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = digit,
                                style = SolType.Title.copy(
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = palette.ink,
                            )
                            if (sub.isNotEmpty()) {
                                Text(
                                    text = sub,
                                    style = SolType.Micro.copy(fontSize = 10.sp, letterSpacing = 1.2.sp),
                                    color = palette.ink3,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Primary Call Actions (54dp Tactile Pills)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(
            onClick = {
                val clean = rawNumber.trim()
                if (clean.isEmpty()) {
                    statusTip = "请先输入电话号码"
                } else {
                    statusTip = launchSystemDialOrCall(context, clean)
                }
            },
            shape = SolShapes.Pill,
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.green,
                contentColor = Color.White,
            ),
            modifier = Modifier
                .weight(1f)
                .height(54.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                UtilityGlyphIcon(UtilityGlyphKind.DIALER, tint = Color.White, size = 18.dp)
                Text(ai.sol.next.i18n.SolLabels.show("直接拨号"), style = SolType.BodyStrong.copy(fontSize = 15.sp), maxLines = 1, softWrap = false)
            }
        }
        Button(
            onClick = {
                val clean = rawNumber.trim()
                if (clean.isEmpty()) {
                    statusTip = "请先输入号码后再让 AI 代打"
                } else {
                    onPlaceAiCall(clean)
                }
            },
            shape = SolShapes.Pill,
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.blue,
                contentColor = palette.onBlue,
            ),
            modifier = Modifier
                .weight(1f)
                .height(54.dp),
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("AI 代打"), style = SolType.BodyStrong.copy(fontSize = 15.sp), maxLines = 1, softWrap = false)
        }
    }

    if (!statusTip.isNullOrBlank()) {
        StatusPillBanner(text = statusTip!!, palette = palette)
    }
}

private fun formatPhoneNumber(raw: String): String {
    val digitsOnly = raw.all { it.isDigit() }
    if (!digitsOnly) return raw
    return when {
        raw.length == 11 && raw.startsWith("1") -> "${raw.substring(0, 3)} ${raw.substring(3, 7)} ${raw.substring(7)}"
        raw.length == 10 && (raw.startsWith("400") || raw.startsWith("800")) ->
            "${raw.substring(0, 3)}-${raw.substring(3, 6)}-${raw.substring(6)}"
        raw.length > 7 && raw.length <= 11 -> "${raw.substring(0, 3)} ${raw.substring(3, 7)} ${raw.substring(7)}"
        raw.length > 3 && raw.length <= 7 -> "${raw.substring(0, 3)} ${raw.substring(3)}"
        else -> raw
    }
}

private fun launchSystemDialOrCall(context: Context, rawNumber: String): String {
    val clean = rawNumber.trim()
    val telUri = Uri.parse("tel:${Uri.encode(clean, "+*")}")
    val hasCallPerm = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.CALL_PHONE,
    ) == PackageManager.PERMISSION_GRANTED
    if (hasCallPerm) {
        val directOk = runCatching {
            val callIntent = Intent(Intent.ACTION_CALL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(callIntent)
            true
        }.getOrDefault(false)
        if (directOk) return "正在直接呼出 $clean"
    }
    return runCatching {
        val dialIntent = Intent(Intent.ACTION_DIAL, telUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(dialIntent)
        "已打开系统拨号盘：$clean"
    }.getOrElse { err ->
        "无法打开拨号器：${err.message ?: "设备不支持通话功能"}"
    }
}

// ===========================================================================
// 2. CALCULATOR (科学计算器 + 递归下降数学解析器 + 计算历史)
// ===========================================================================
@Composable
private fun EssentialCalculatorPanel(palette: OrbitPalette) {
    val haptic = LocalHapticFeedback.current
    var expr by remember { mutableStateOf("") }
    var displayResult by remember { mutableStateOf("0") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var useDegrees by remember { mutableStateOf(true) }
    var justEvaluated by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    val livePreview = remember(expr, useDegrees) {
        if (expr.isBlank()) null
        else SolScientificMathEngine.evaluate(expr, useDegrees).getOrNull()
    }

    fun appendToken(token: String) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        errorMsg = null
        val isOperator = token in setOf("+", "-", "×", "÷", "^", "%")
        if (justEvaluated) {
            expr = if (isOperator && displayResult != "0" && !displayResult.startsWith("错误")) {
                displayResult + token
            } else {
                token
            }
            justEvaluated = false
        } else {
            expr += token
        }
    }

    fun evaluateNow() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (expr.isBlank()) return
        val res = SolScientificMathEngine.evaluate(expr, useDegrees)
        res.onSuccess { formatted ->
            val snapshot = expr
            displayResult = formatted
            errorMsg = null
            history = (listOf(snapshot to formatted) + history).take(20)
            justEvaluated = true
        }.onFailure { err ->
            errorMsg = err.message ?: "表达式有误"
        }
    }

    // Precision Calculator Display Screen
    SolSpecularGlassCard(
        containerColor = palette.surface,
        borderColor = palette.border,
        shape = RoundedCornerShape(24.dp),
        contentPadding = PaddingValues(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = { useDegrees = !useDegrees },
                    shape = SolShapes.Pill,
                    color = palette.blueContainer,
                ) {
                    Text(
                        text = if (useDegrees) "DEG" else "RAD",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp),
                        color = palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
                Text(
                    text = if (livePreview != null && !justEvaluated && livePreview != expr) "= $livePreview" else "",
                    style = SolType.Caption.copy(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = expr.ifBlank { "0" },
                style = SolType.Title.copy(
                    fontSize = if (expr.length > 18) 19.sp else 24.sp,
                    fontWeight = FontWeight.Normal,
                    fontFeatureSettings = "tnum",
                ),
                color = palette.ink2,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = errorMsg ?: displayResult,
                style = SolType.Display.copy(
                    fontSize = if (errorMsg != null) 16.sp else 38.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = if (errorMsg != null) palette.red else palette.ink,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // Scientific Functions Row
    val sciButtons = remember {
        listOf(
            "sin" to "sin(",
            "cos" to "cos(",
            "tan" to "tan(",
            "√" to "√(",
            "ln" to "ln(",
            "π" to "π",
            "^" to "^",
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        sciButtons.forEach { (label, insert) ->
            Surface(
                onClick = { appendToken(insert) },
                shape = RoundedCornerShape(14.dp),
                color = palette.surfaceHigh,
                border = BorderStroke(0.7.dp, palette.border),
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.blue,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    // Utility Top Row: C, ⌫, (, ), %
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        listOf("C", "⌫", "(", ")", "%").forEach { key ->
            val isDanger = key == "C"
            Surface(
                onClick = {
                    when (key) {
                        "C" -> {
                            expr = ""
                            displayResult = "0"
                            errorMsg = null
                            justEvaluated = false
                        }
                        "⌫" -> {
                            errorMsg = null
                            justEvaluated = false
                            expr = dropLastCalcToken(expr)
                        }
                        else -> appendToken(key)
                    }
                },
                shape = RoundedCornerShape(16.dp),
                color = if (isDanger) palette.redSoft else palette.blueContainer.copy(alpha = 0.65f),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = key,
                        style = SolType.BodyStrong.copy(fontSize = 17.sp),
                        color = if (isDanger) palette.red else palette.onBlueContainer,
                    )
                }
            }
        }
    }

    // Spacious Tactile 4x4 Arithmetic Grid (60dp tall keys)
    val mainRows = remember {
        listOf(
            listOf("7", "8", "9", "÷"),
            listOf("4", "5", "6", "×"),
            listOf("1", "2", "3", "-"),
            listOf("0", ".", "=", "+"),
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        mainRows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                row.forEach { key ->
                    val isEq = key == "="
                    val isOp = key in setOf("÷", "×", "-", "+")
                    Surface(
                        onClick = { if (isEq) evaluateNow() else appendToken(key) },
                        shape = RoundedCornerShape(18.dp),
                        color = when {
                            isEq -> palette.blue
                            isOp -> palette.blueContainer
                            else -> palette.surface
                        },
                        border = if (isEq || isOp) null else BorderStroke(0.8.dp, palette.border),
                        modifier = Modifier
                            .weight(1f)
                            .height(60.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = key,
                                style = SolType.Title.copy(
                                    fontSize = 23.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = when {
                                    isEq -> palette.onBlue
                                    isOp -> palette.onBlueContainer
                                    else -> palette.ink
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    // Calculation History
    if (history.isNotEmpty()) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.border,
            shape = RoundedCornerShape(20.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("历史记录"),
                        style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink3,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("清空"),
                        style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.blue,
                        modifier = Modifier.clickable { history = emptyList() },
                    )
                }
                history.take(8).forEach { (formula, res) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                expr = res
                                displayResult = res
                                errorMsg = null
                                justEvaluated = false
                            }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = formula,
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "= $res",
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontFeatureSettings = "tnum"),
                            color = palette.blue,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

private fun dropLastCalcToken(expr: String): String {
    if (expr.isEmpty()) return ""
    val prefixes = listOf("sin(", "cos(", "tan(", "sqrt(", "ln(", "log(", "√(")
    for (p in prefixes) {
        if (expr.endsWith(p)) return expr.dropLast(p.length)
    }
    return expr.dropLast(1)
}

/** Clean-room recursive-descent scientific math parser (`+ - * / ^ % ()`, `sin/cos/tan/sqrt/ln/log/pi/e`, DEG/RAD). */
private object SolScientificMathEngine {
    private const val MAX_LEN = 256
    private const val MAX_DEPTH = 64

    fun evaluate(rawExpr: String, useDegrees: Boolean): Result<String> = runCatching {
        val normalized = rawExpr.trim()
            .replace('×', '*')
            .replace('÷', '/')
            .replace('−', '-')
            .replace('（', '(')
            .replace('）', ')')
            .replace(",", "")
        require(normalized.isNotEmpty()) { "表达式为空" }
        require(normalized.length <= MAX_LEN) { "表达式过长" }

        val openBalance = normalized.count { it == '(' } - normalized.count { it == ')' }
        val balanced = if (openBalance > 0) normalized + ")".repeat(openBalance) else normalized

        val value = Parser(balanced, useDegrees).parse()
        if (value.isNaN() || value.isInfinite()) {
            throw ArithmeticException("计算无定义（除以 0 或参数越界）")
        }
        formatNumber(value)
    }

    private fun formatNumber(raw: Double): String {
        val v = if (abs(raw) < 1e-12) 0.0 else raw
        if (!v.isFinite()) return "错误"
        if (v != 0.0 && (abs(v) >= 1e15 || abs(v) < 1e-7)) {
            return String.format(Locale.US, "%.6e", v)
                .replace(Regex("0+e"), "e")
                .replace(".e", "e")
        }
        val bd = BigDecimal.valueOf(v)
            .setScale(10, RoundingMode.HALF_UP)
            .stripTrailingZeros()
        val out = bd.toPlainString()
        return if (out == "-0") "0" else out
    }

    private class Parser(private val s: String, private val useDegrees: Boolean) {
        private var pos = 0
        private var depth = 0

        fun parse(): Double {
            val v = parseExpr()
            skipWs()
            if (pos < s.length) throw IllegalArgumentException("无法识别字符 '${s[pos]}'")
            return v
        }

        private inline fun <T> guarded(block: () -> T): T {
            if (++depth > MAX_DEPTH) throw IllegalArgumentException("嵌套层级过深")
            return try {
                block()
            } finally {
                depth--
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun eat(ch: Char): Boolean {
            skipWs()
            if (pos < s.length && s[pos] == ch) {
                pos++
                return true
            }
            return false
        }

        private fun peekNonWs(): Char? {
            skipWs()
            return if (pos < s.length) s[pos] else null
        }

        private fun parseExpr(): Double = guarded {
            var x = parseTerm()
            while (true) {
                x = when {
                    eat('+') -> x + parseTerm()
                    eat('-') -> x - parseTerm()
                    else -> return@guarded x
                }
            }
            @Suppress("UNREACHABLE_CODE")
            x
        }

        private fun parseTerm(): Double = guarded {
            var x = parseUnary()
            while (true) {
                when {
                    eat('*') -> x *= parseUnary()
                    eat('/') -> {
                        val d = parseUnary()
                        if (d == 0.0) throw ArithmeticException("不能除以 0")
                        x /= d
                    }
                    else -> {
                        val next = peekNonWs()
                        if (next != null && (next == '(' || next == 'π' || next == '√' || next.isLetter())) {
                            x *= parsePower()
                        } else {
                            return@guarded x
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            x
        }

        private fun parseUnary(): Double = guarded {
            when {
                eat('+') -> parseUnary()
                eat('-') -> -parseUnary()
                else -> parsePower()
            }
        }

        private fun parsePower(): Double = guarded {
            var base = parsePostfix()
            if (eat('^')) {
                val exp = parseUnary()
                base = base.pow(exp)
            }
            base
        }

        private fun parsePostfix(): Double {
            var x = parsePrimary()
            while (eat('%')) {
                x /= 100.0
            }
            return x
        }

        private fun parsePrimary(): Double = guarded {
            skipWs()
            if (eat('(')) {
                val inner = parseExpr()
                if (!eat(')')) throw IllegalArgumentException("缺少右括号 ')'")
                return@guarded inner
            }
            if (eat('π')) return@guarded PI
            if (eat('√')) {
                val arg = if (eat('(')) {
                    val v = parseExpr()
                    if (!eat(')')) throw IllegalArgumentException("√ 缺少右括号 ')'")
                    v
                } else {
                    parsePrimary()
                }
                if (arg < 0.0) throw ArithmeticException("负数不能开平方")
                return@guarded sqrt(arg)
            }
            val start = pos
            if (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) {
                var dotCount = 0
                while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) {
                    if (s[pos] == '.') dotCount++
                    pos++
                }
                if (dotCount > 1) throw IllegalArgumentException("小数点格式错误")
                // Recognize scientific notation exponent (e.g. 1e+12, 2.5E-5, 1e6) as part of the numeric literal
                // while leaving standalone `2e` (= 2 * Math.E) intact when no exponent digits follow!
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    val expPos = pos
                    var look = pos + 1
                    if (look < s.length && (s[look] == '+' || s[look] == '-')) {
                        look++
                    }
                    val digitsStart = look
                    while (look < s.length && s[look].isDigit()) {
                        look++
                    }
                    if (look > digitsStart) {
                        pos = look
                    } else {
                        pos = expPos
                    }
                }
                return@guarded s.substring(start, pos).toDouble()
            }
            if (pos < s.length && s[pos].isLetter()) {
                while (pos < s.length && s[pos].isLetter()) pos++
                val name = s.substring(start, pos).lowercase(Locale.US)
                if (name == "pi") return@guarded PI
                if (name == "e") return@guarded Math.E
                val arg = if (eat('(')) {
                    val v = parseExpr()
                    if (!eat(')')) throw IllegalArgumentException("函数 $name 缺少 ')'")
                    v
                } else {
                    parseUnary()
                }
                return@guarded when (name) {
                    "sin" -> sin(if (useDegrees) Math.toRadians(arg) else arg)
                    "cos" -> cos(if (useDegrees) Math.toRadians(arg) else arg)
                    "tan" -> {
                        if (useDegrees) {
                            val mod = ((arg % 180.0) + 180.0) % 180.0
                            if (abs(mod - 90.0) < 1e-9) throw ArithmeticException("tan(90°) 无定义")
                        }
                        tan(if (useDegrees) Math.toRadians(arg) else arg)
                    }
                    "sqrt" -> {
                        if (arg < 0.0) throw ArithmeticException("负数不能开平方")
                        sqrt(arg)
                    }
                    "ln" -> {
                        if (arg <= 0.0) throw ArithmeticException("ln 参数须大于 0")
                        ln(arg)
                    }
                    "log" -> {
                        if (arg <= 0.0) throw ArithmeticException("log 参数须大于 0")
                        log10(arg)
                    }
                    "abs" -> abs(arg)
                    else -> throw IllegalArgumentException("未知函数：$name")
                }
            }
            throw IllegalArgumentException("表达式语法错误")
        }
    }
}

// ===========================================================================
// 3. CLOCK (世界时钟 · 秒表 · 倒计时)
// ===========================================================================
@Composable
private fun EssentialClockPanel(app: SolNextApp, palette: OrbitPalette) {
    val context = LocalContext.current
    var subTab by remember {
        mutableIntStateOf(
            when {
                SolCountdownTimerStore.state.value.running || SolCountdownTimerStore.state.value.finishedBanner -> 2
                SolStopwatchStore.state.value.running -> 1
                else -> 0
            },
        )
    } // 0: clock | 1: stopwatch | 2: timer

    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowEpochMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    val swState by SolStopwatchStore.state.collectAsState()
    val swRunning = swState.running
    val swLaps = swState.laps
    var swDisplayMs by remember { mutableLongStateOf(SolStopwatchStore.currentElapsedMs()) }

    LaunchedEffect(swState.running, swState.startedElapsedMs, swState.accumulatedMs) {
        if (!swState.running) {
            swDisplayMs = swState.accumulatedMs
            return@LaunchedEffect
        }
        while (true) {
            swDisplayMs = SolStopwatchStore.currentElapsedMs()
            delay(33L)
        }
    }

    val cdState by SolCountdownTimerStore.state.collectAsState()
    val cdTotalMs = cdState.totalMs
    val cdRemainingMs = cdState.remainingMs
    val cdRunning = cdState.running
    val cdFinishedBanner = cdState.finishedBanner

    // Sleek Apple Segmented Switcher
    UtilitySegmentedBar(
        labels = listOf("世界时钟", "秒表", "倒计时"),
        selectedIndex = subTab,
        palette = palette,
        onSelect = { subTab = it },
    )

    if (cdFinishedBanner) {
        SolSpecularGlassCard(
            containerColor = palette.amberSoft,
            borderColor = palette.amber.copy(alpha = 0.65f),
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("倒计时时间到了"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp),
                    color = palette.amber,
                )
                TextButton(
                    onClick = { SolCountdownTimerStore.dismissFinishedBanner() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("知道了"), fontWeight = FontWeight.SemiBold, color = palette.ink)
                }
            }
        }
    }

    when (subTab) {
        0 -> {
            val instant = Instant.ofEpochMilli(nowEpochMs)
            val localZdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US) }
            val dateFmt = remember { DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE) }
            val cityDateFmt = remember { DateTimeFormatter.ofPattern("MM/dd", Locale.US) }

            val clockShape = RoundedCornerShape(26.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(clockShape)
                    .border(BorderStroke(1.dp, palette.border), clockShape),
            ) {
                SolLiquidAuraBackdrop(
                    primary = palette.blue,
                    secondary = palette.amber,
                    surface = palette.surface,
                    energy = 0.28f,
                    modifier = Modifier.matchParentSize(),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 26.dp, horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = localZdt.zone.id,
                        style = SolType.Micro.copy(fontSize = 12.sp, letterSpacing = 0.6.sp),
                        color = palette.ink3,
                    )
                    Text(
                        text = localZdt.format(timeFmt),
                        style = SolType.Display.copy(
                            fontSize = 48.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = palette.ink,
                    )
                    Text(
                        text = localZdt.format(dateFmt),
                        style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                    )
                }
            }

            val worldCities = remember {
                listOf(
                    listOf("北京" to "Asia/Shanghai", "东京" to "Asia/Tokyo"),
                    listOf("伦敦" to "Europe/London", "纽约" to "America/New_York"),
                )
            }
            val localOffsetSec = localZdt.offset.totalSeconds
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                worldCities.forEach { pairRow ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        pairRow.forEach { (cityName, zoneIdStr) ->
                            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.of(zoneIdStr))
                            val diffHours = (zdt.offset.totalSeconds - localOffsetSec) / 3600.0
                            val diffLabel = when {
                                abs(diffHours) < 0.01 -> "同时区"
                                diffHours > 0 -> "+${formatOffsetHours(diffHours)}h"
                                else -> "-${formatOffsetHours(-diffHours)}h"
                            }
                            SolSpecularGlassCard(
                                containerColor = palette.surface,
                                borderColor = palette.border,
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(16.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = cityName,
                                            style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = diffLabel,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                            color = palette.ink3,
                                        )
                                    }
                                    Text(
                                        text = zdt.format(timeFmt),
                                        style = SolType.Title.copy(
                                            fontSize = 23.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = palette.blue,
                                    )
                                    Text(
                                        text = zdt.format(cityDateFmt),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        1 -> {
            SolSpecularGlassCard(
                containerColor = palette.surface,
                borderColor = palette.border,
                shape = RoundedCornerShape(26.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 28.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Text(
                        text = formatStopwatchMs(swDisplayMs),
                        style = SolType.Display.copy(
                            fontSize = 46.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (swRunning) palette.blue else palette.ink,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { SolStopwatchStore.toggleStartPause() },
                            shape = SolShapes.Pill,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (swRunning) palette.amber else palette.blue,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier
                                .weight(1.25f)
                                .height(52.dp),
                        ) {
                            Text(
                                text = if (swRunning) "暂停" else if (swDisplayMs > 0L) "继续" else "开始",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        OutlinedButton(
                            enabled = swRunning || swDisplayMs > 0L,
                            onClick = { SolStopwatchStore.recordLap() },
                            shape = SolShapes.Pill,
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                        ) { Text(ai.sol.next.i18n.SolLabels.show("计次"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                        OutlinedButton(
                            enabled = !swRunning && (swDisplayMs > 0L || swLaps.isNotEmpty()),
                            onClick = { SolStopwatchStore.reset() },
                            shape = SolShapes.Pill,
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                        ) { Text(ai.sol.next.i18n.SolLabels.show("复位"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }

            if (swLaps.isNotEmpty()) {
                SolSpecularGlassCard(
                    containerColor = palette.surface,
                    borderColor = palette.border,
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "计次记录 · 共 ${swLaps.size} 圈",
                            style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink3,
                        )
                        swLaps.forEachIndexed { idx, (totalMs, splitMs) ->
                            val lapNo = swLaps.size - idx
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "第 $lapNo 次",
                                    style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink2,
                                )
                                Text(
                                    text = "+${formatStopwatchMs(splitMs)}",
                                    style = SolType.Caption.copy(fontSize = 13.sp, fontFeatureSettings = "tnum"),
                                    color = palette.blue,
                                )
                                Text(
                                    text = formatStopwatchMs(totalMs),
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink,
                                )
                            }
                        }
                    }
                }
            }
        }

        else -> {
            val presets = remember {
                listOf(1 to "1分", 3 to "3分", 5 to "5分", 10 to "10分", 25 to "25分")
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presets.forEach { (mins, label) ->
                    val presetMs = mins * 60_000L
                    UtilityChoicePill(
                        label = label,
                        selected = !cdRunning && cdTotalMs == presetMs && cdRemainingMs == presetMs,
                        palette = palette,
                        onClick = { SolCountdownTimerStore.selectPreset(presetMs) },
                    )
                }
            }

            val progress = if (cdTotalMs > 0L) (cdRemainingMs.toFloat() / cdTotalMs.toFloat()).coerceIn(0f, 1f) else 0f
            SolSpecularGlassCard(
                containerColor = palette.surface,
                borderColor = palette.border,
                shape = RoundedCornerShape(26.dp),
                contentPadding = PaddingValues(22.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Text(
                        text = formatCountdownMs(cdRemainingMs),
                        style = SolType.Display.copy(
                            fontSize = 48.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (cdRunning) palette.blue else palette.ink,
                    )
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(SolShapes.Pill),
                        color = palette.blue,
                        trackColor = palette.blueContainer,
                    )
                    if (!cdRunning) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(
                                onClick = { SolCountdownTimerStore.adjustBy(-30_000L) },
                                shape = SolShapes.Pill,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                            ) { Text(ai.sol.next.i18n.SolLabels.show("-30秒"), fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                            OutlinedButton(
                                onClick = { SolCountdownTimerStore.adjustBy(30_000L) },
                                shape = SolShapes.Pill,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                            ) { Text(ai.sol.next.i18n.SolLabels.show("+30秒"), fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { SolCountdownTimerStore.toggleStartPause(app) },
                            shape = SolShapes.Pill,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (cdRunning) palette.amber else palette.blue,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier
                                .weight(1.3f)
                                .height(52.dp),
                        ) {
                            Text(if (cdRunning) "暂停" else "开始倒计时", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { SolCountdownTimerStore.reset() },
                            shape = SolShapes.Pill,
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp),
                        ) { Text(ai.sol.next.i18n.SolLabels.show("复位"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }
}

private fun formatOffsetHours(hours: Double): String {
    val rounded = (hours * 10.0).roundToInt() / 10.0
    return if (abs(rounded - rounded.toInt()) < 0.01) rounded.toInt().toString() else rounded.toString()
}

private fun formatStopwatchMs(ms: Long): String {
    val totalCentis = (ms / 10L).coerceAtLeast(0L)
    val centis = totalCentis % 100L
    val totalSec = totalCentis / 100L
    val sec = totalSec % 60L
    val min = totalSec / 60L
    return String.format(Locale.US, "%02d:%02d.%02d", min, sec, centis)
}

private fun formatCountdownMs(ms: Long): String {
    val totalSec = ((ms + 999L) / 1000L).coerceAtLeast(0L)
    val hrs = totalSec / 3600L
    val min = (totalSec % 3600L) / 60L
    val sec = totalSec % 60L
    return if (hrs > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hrs, min, sec)
    } else {
        String.format(Locale.US, "%02d:%02d", min, sec)
    }
}

data class SolStopwatchState(
    val running: Boolean = false,
    val accumulatedMs: Long = 0L,
    val startedElapsedMs: Long = 0L,
    val laps: List<Pair<Long, Long>> = emptyList(),
)

/**
 * Process-scoped stopwatch store matching [SolCountdownTimerStore] so closing and reopening
 * [SolEssentialAppsSheet] preserves stopwatch timing and recorded laps.
 */
object SolStopwatchStore {
    private val lock = Any()
    private val _state = MutableStateFlow(SolStopwatchState())
    val state: StateFlow<SolStopwatchState> = _state.asStateFlow()

    fun currentElapsedMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val cur = _state.value
        return if (cur.running) {
            cur.accumulatedMs + (nowElapsedMs - cur.startedElapsedMs).coerceAtLeast(0L)
        } else {
            cur.accumulatedMs
        }
    }

    fun toggleStartPause() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = _state.value
            if (cur.running) {
                val total = cur.accumulatedMs + (now - cur.startedElapsedMs).coerceAtLeast(0L)
                _state.value = cur.copy(
                    running = false,
                    accumulatedMs = total,
                    startedElapsedMs = 0L,
                )
            } else {
                _state.value = cur.copy(
                    running = true,
                    startedElapsedMs = now,
                )
            }
        }
    }

    fun recordLap() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = _state.value
            val current = if (cur.running) {
                cur.accumulatedMs + (now - cur.startedElapsedMs).coerceAtLeast(0L)
            } else {
                cur.accumulatedMs
            }
            if (!cur.running && current <= 0L) return
            val prevTotal = cur.laps.firstOrNull()?.first ?: 0L
            val split = (current - prevTotal).coerceAtLeast(0L)
            _state.value = cur.copy(laps = (listOf(current to split) + cur.laps).take(200))
        }
    }

    fun reset() {
        synchronized(lock) {
            val cur = _state.value
            if (cur.running) return
            _state.value = SolStopwatchState()
        }
    }
}

data class SolCountdownTimerState(
    val totalMs: Long = 5 * 60_000L,
    val remainingMs: Long = 5 * 60_000L,
    val running: Boolean = false,
    val deadlineElapsedMs: Long = 0L,
    val finishedBanner: Boolean = false,
)

/**
 * Process-scoped countdown timer store backed by `app.appScope` so closing and reopening
 * [SolEssentialAppsSheet] never cancels an active countdown and completion alerts still fire.
 */
object SolCountdownTimerStore {
    private val lock = Any()
    private val _state = MutableStateFlow(SolCountdownTimerState())
    val state: StateFlow<SolCountdownTimerState> = _state.asStateFlow()

    private var tickerJob: Job? = null

    fun selectPreset(presetMs: Long) {
        synchronized(lock) {
            tickerJob?.cancel()
            tickerJob = null
            _state.value = SolCountdownTimerState(
                totalMs = presetMs,
                remainingMs = presetMs,
                running = false,
                deadlineElapsedMs = 0L,
                finishedBanner = false,
            )
        }
    }

    fun adjustBy(deltaMs: Long) {
        synchronized(lock) {
            val cur = _state.value
            if (cur.running) return
            val next = (cur.remainingMs + deltaMs).coerceIn(10_000L, 180 * 60_000L)
            _state.value = cur.copy(
                totalMs = next,
                remainingMs = next,
                finishedBanner = false,
            )
        }
    }

    fun toggleStartPause(app: SolNextApp) {
        val appContext = app.applicationContext
        synchronized(lock) {
            val cur = _state.value
            if (cur.running) {
                tickerJob?.cancel()
                tickerJob = null
                val left = (cur.deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                _state.value = cur.copy(
                    running = false,
                    remainingMs = left,
                    deadlineElapsedMs = 0L,
                    finishedBanner = false,
                )
            } else {
                val startRemaining = if (cur.remainingMs <= 0L) cur.totalMs else cur.remainingMs
                val deadline = SystemClock.elapsedRealtime() + startRemaining
                _state.value = cur.copy(
                    running = true,
                    remainingMs = startRemaining,
                    deadlineElapsedMs = deadline,
                    finishedBanner = false,
                )
                tickerJob?.cancel()
                tickerJob = app.appScope.launch {
                    while (true) {
                        val snap = _state.value
                        if (!snap.running) break
                        val left = (snap.deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                        if (left <= 0L) {
                            val completed = synchronized(lock) {
                                val latest = _state.value
                                if (latest.running && latest.deadlineElapsedMs == deadline) {
                                    tickerJob = null
                                    _state.value = latest.copy(
                                        running = false,
                                        remainingMs = 0L,
                                        deadlineElapsedMs = 0L,
                                        finishedBanner = true,
                                    )
                                    true
                                } else {
                                    false
                                }
                            }
                            if (completed) {
                                triggerTimerFinishAlert(appContext, app)
                            }
                            break
                        } else {
                            _state.update { latest ->
                                if (latest.running && latest.deadlineElapsedMs == deadline) {
                                    latest.copy(remainingMs = left)
                                } else {
                                    latest
                                }
                            }
                        }
                        delay(100L)
                    }
                }
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            tickerJob?.cancel()
            tickerJob = null
            val cur = _state.value
            _state.value = cur.copy(
                running = false,
                remainingMs = cur.totalMs,
                deadlineElapsedMs = 0L,
                finishedBanner = false,
            )
        }
    }

    fun dismissFinishedBanner() {
        _state.update { it.copy(finishedBanner = false) }
    }
}

private fun triggerTimerFinishAlert(context: Context, app: SolNextApp) {
    runCatching {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator?.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0L, 350L, 180L, 350L, 180L, 450L), -1),
        )
    }
    runCatching {
        val tone = ToneGenerator(AudioManager.STREAM_ALARM, 85)
        tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 650)
        app.appScope.launch {
            delay(750L)
            runCatching { tone.release() }
        }
    }
    runCatching {
        app.personalTwin.proactive.pushSystemNotificationDetailed(
            title = "⏰ 倒计时结束",
            body = "设定的倒计时时间到了",
            urgent = true,
            ignoreUserToggle = true,
        )
    }
    runCatching {
        app.voiceSpeaker.speak("倒计时时间到了", force = true)
    }
}

// ===========================================================================
// 4. CALENDAR (月历与本地日程 — SharedPreferences: sol_open_calendar_events_v1)
// ===========================================================================
private data class SolLocalCalendarEvent(
    val id: String,
    val dateIso: String,
    val timeLabel: String,
    val title: String,
)

private const val CALENDAR_PREFS_NAME = "sol_open_calendar_events_v1"
private const val CALENDAR_EVENTS_KEY = "events_json"

private fun loadLocalCalendarEvents(context: Context): List<SolLocalCalendarEvent> {
    val prefs = context.getSharedPreferences(CALENDAR_PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(CALENDAR_EVENTS_KEY, null).orEmpty()
    if (raw.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(raw)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val dateIso = obj.optString("dateIso")
                val timeLabel = obj.optString("timeLabel", "全天")
                val title = obj.optString("title")
                if (dateIso.isNotBlank() && title.isNotBlank()) {
                    add(SolLocalCalendarEvent(id, dateIso, timeLabel, title))
                }
            }
        }
    }.getOrDefault(emptyList())
}

private fun saveLocalCalendarEvents(context: Context, events: List<SolLocalCalendarEvent>) {
    val arr = JSONArray()
    events.forEach { ev ->
        arr.put(
            JSONObject().apply {
                put("id", ev.id)
                put("dateIso", ev.dateIso)
                put("timeLabel", ev.timeLabel)
                put("title", ev.title)
            },
        )
    }
    context.getSharedPreferences(CALENDAR_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(CALENDAR_EVENTS_KEY, arr.toString())
        .apply()
}

@Composable
private fun EssentialCalendarPanel(app: SolNextApp, palette: OrbitPalette) {
    val today = remember { LocalDate.now() }
    var currentMonth by remember { mutableStateOf(YearMonth.from(today)) }
    var selectedDate by remember { mutableStateOf(today) }
    var events by remember { mutableStateOf(loadLocalCalendarEvents(app)) }
    var showAddForm by remember { mutableStateOf(false) }
    var draftTitle by remember { mutableStateOf("") }
    var draftTime by remember { mutableStateOf("09:00") }

    val eventDatesInMonth = remember(events, currentMonth) {
        val prefix = currentMonth.toString()
        events.asSequence()
            .filter { it.dateIso.startsWith(prefix) }
            .map { it.dateIso }
            .toSet()
    }
    val selectedDayEvents = remember(events, selectedDate) {
        val iso = selectedDate.toString()
        events.filter { it.dateIso == iso }.sortedBy { it.timeLabel }
    }

    SolSpecularGlassCard(
        containerColor = palette.surface,
        borderColor = palette.border,
        shape = RoundedCornerShape(24.dp),
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = { currentMonth = currentMonth.minusMonths(1) },
                    shape = CircleShape,
                    color = palette.surfaceHigh,
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        UtilityGlyphIcon(UtilityGlyphKind.CHEVRON_LEFT, tint = palette.ink, size = 16.dp)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${currentMonth.year}年 ${currentMonth.monthValue}月",
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                    if (currentMonth != YearMonth.from(today) || selectedDate != today) {
                        Surface(
                            onClick = {
                                currentMonth = YearMonth.from(today)
                                selectedDate = today
                            },
                            shape = SolShapes.Pill,
                            color = palette.blueContainer,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("今天"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                Surface(
                    onClick = { currentMonth = currentMonth.plusMonths(1) },
                    shape = CircleShape,
                    color = palette.surfaceHigh,
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        UtilityGlyphIcon(UtilityGlyphKind.CHEVRON_RIGHT, tint = palette.ink, size = 16.dp)
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { i, dayLbl ->
                    Text(
                        text = dayLbl,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = if (i >= 5) palette.blue else palette.ink3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            val firstDay = currentMonth.atDay(1)
            val leadingBlanks = firstDay.dayOfWeek.value - 1
            val daysInMonth = currentMonth.lengthOfMonth()
            val totalCells = ((leadingBlanks + daysInMonth + 6) / 7) * 7
            val rowsCount = totalCells / 7

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (r in 0 until rowsCount) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        for (c in 0 until 7) {
                            val cellIndex = r * 7 + c
                            val dayNum = cellIndex - leadingBlanks + 1
                            if (dayNum < 1 || dayNum > daysInMonth) {
                                Spacer(modifier = Modifier.weight(1f).height(42.dp))
                            } else {
                                val cellDate = currentMonth.atDay(dayNum)
                                val isToday = cellDate == today
                                val isSelected = cellDate == selectedDate
                                val hasEvent = eventDatesInMonth.contains(cellDate.toString())
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(42.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            when {
                                                isSelected -> palette.blue
                                                isToday -> palette.blueContainer
                                                else -> Color.Transparent
                                            },
                                        )
                                        .clickable { selectedDate = cellDate },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = dayNum.toString(),
                                            style = SolType.Body.copy(
                                                fontSize = 14.sp,
                                                fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = when {
                                                isSelected -> palette.onBlue
                                                isToday -> palette.onBlueContainer
                                                else -> palette.ink
                                            },
                                        )
                                        if (hasEvent) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.dp)
                                                    .clip(CircleShape)
                                                    .background(if (isSelected) palette.onBlue else palette.blue),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${selectedDate.monthValue}月${selectedDate.dayOfMonth}日 · ${selectedDayEvents.size} 条日程",
            style = SolType.BodyStrong.copy(fontSize = 15.sp),
            color = palette.ink,
        )
        Button(
            onClick = { showAddForm = !showAddForm },
            shape = SolShapes.Pill,
            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(if (showAddForm) "收起" else "+ 添加日程", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    AnimatedVisibility(visible = showAddForm) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.blue.copy(alpha = 0.55f),
            shape = RoundedCornerShape(20.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    label = { Text(ai.sol.next.i18n.SolLabels.show("日程内容")) },
                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：团队周会、体检预约")) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("全天", "09:00", "11:00", "14:00", "17:00", "20:00").forEach { t ->
                        UtilityChoicePill(
                            label = t,
                            selected = draftTime == t,
                            palette = palette,
                            onClick = { draftTime = t },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { showAddForm = false; draftTitle = "" }) {
                        Text(ai.sol.next.i18n.SolLabels.show("取消"), color = palette.ink3)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = draftTitle.isNotBlank(),
                        onClick = {
                            val clean = draftTitle.trim()
                            if (clean.isNotEmpty()) {
                                val next = events + SolLocalCalendarEvent(
                                    id = UUID.randomUUID().toString(),
                                    dateIso = selectedDate.toString(),
                                    timeLabel = draftTime,
                                    title = clean,
                                )
                                events = next
                                saveLocalCalendarEvents(app, next)
                                draftTitle = ""
                                showAddForm = false
                            }
                        },
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                    ) { Text(ai.sol.next.i18n.SolLabels.show("保存日程"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }

    if (selectedDayEvents.isEmpty()) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.border,
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("当天暂无日程，点击右上角「+ 添加日程」记录本地提醒。"),
                style = SolType.Caption.copy(fontSize = 13.sp),
                color = palette.ink3,
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            selectedDayEvents.forEach { ev ->
                SolSpecularGlassCard(
                    containerColor = palette.surface,
                    borderColor = palette.border,
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = ev.timeLabel,
                            style = SolType.Micro.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = palette.onBlueContainer,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(palette.blueContainer)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                        Text(
                            text = ev.title,
                            style = SolType.Body.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                val next = events.filterNot { it.id == ev.id }
                                events = next
                                saveLocalCalendarEvents(app, next)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text(ai.sol.next.i18n.SolLabels.show("删除"), fontSize = 12.5.sp, color = palette.red) }
                    }
                }
            }
        }
    }
}

// ===========================================================================
// 5. RECORDER (本机录音机 — Real MediaRecorder + GPU Harmonic Level Field + MediaPlayer)
// ===========================================================================
@Composable
private fun EssentialRecorderPanel(app: SolNextApp, palette: OrbitPalette) {
    val context = LocalContext.current
    val recordingsDir = remember(app) { File(app.filesDir, "recordings").apply { mkdirs() } }
    var hasAudioPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var statusTip by remember { mutableStateOf<String?>(null) }
    var isRecording by remember { mutableStateOf(false) }
    var recordSec by remember { mutableLongStateOf(0L) }
    var liveLevel by remember { mutableFloatStateOf(0f) }
    var activeRecorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var activeRecordFile by remember { mutableStateOf<File?>(null) }

    var activePlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var files by remember { mutableStateOf(listAudioRecordings(recordingsDir)) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasAudioPerm = granted
        statusTip = if (granted) "已获得麦克风权限，可以开始录音" else "未授予麦克风权限，请在系统设置中允许录音权限"
    }

    fun stopPlayback() {
        val player = activePlayer
        activePlayer = null
        playingPath = null
        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
    }

    fun stopRecording(discardIfTooShort: Boolean = true) {
        val rec = activeRecorder
        val file = activeRecordFile
        activeRecorder = null
        activeRecordFile = null
        isRecording = false
        liveLevel = 0f
        if (rec != null) {
            val stoppedCleanly = runCatching { rec.stop(); true }.getOrDefault(false)
            runCatching { rec.reset() }
            runCatching { rec.release() }
            if (file != null) {
                if (!stoppedCleanly || (discardIfTooShort && file.length() < 256L)) {
                    runCatching { file.delete() }
                    statusTip = "录音时长过短，未保存"
                } else {
                    statusTip = "已保存录音：${file.name} (${formatHumanBytes(file.length())})"
                }
            }
        }
        files = listAudioRecordings(recordingsDir)
    }

    fun startRecording() {
        if (!hasAudioPerm) {
            statusTip = "请先授予麦克风权限"
            return
        }
        stopPlayback()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(recordingsDir, "rec_$stamp.m4a")
        var recorder: MediaRecorder? = null
        val rec = runCatching {
            val instance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder = instance
            instance.setAudioSource(MediaRecorder.AudioSource.MIC)
            instance.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            instance.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            instance.setAudioEncodingBitRate(128_000)
            instance.setAudioSamplingRate(44_100)
            instance.setOutputFile(outFile.absolutePath)
            instance.prepare()
            instance.start()
            instance
        }.onFailure { err ->
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            recorder = null
            runCatching { outFile.delete() }
            statusTip = "启动录音失败：${err.message ?: "麦克风可能被其他应用占用"}"
        }.getOrNull() ?: return

        activeRecorder = rec
        activeRecordFile = outFile
        recordSec = 0L
        isRecording = true
        statusTip = "正在录制高清 AAC 音频…"
    }

    fun togglePlay(file: File) {
        if (playingPath == file.absolutePath) {
            stopPlayback()
            return
        }
        if (isRecording) stopRecording()
        stopPlayback()
        var player: MediaPlayer? = null
        val mp = runCatching {
            MediaPlayer().also { player = it }.apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    playingPath = null
                    activePlayer = null
                    runCatching { release() }
                }
                setOnErrorListener { failedPlayer, _, _ ->
                    playingPath = null
                    activePlayer = null
                    runCatching { failedPlayer.release() }
                    statusTip = "播放失败：文件可能已损坏"
                    true
                }
                prepare()
                start()
            }
        }.onFailure { err ->
            runCatching { player?.reset() }
            runCatching { player?.release() }
            player = null
            statusTip = "无法播放录音：${err.message ?: "音频解码异常"}"
        }.getOrNull() ?: return
        activePlayer = mp
        playingPath = file.absolutePath
        statusTip = "正在播放：${file.name}"
    }

    LaunchedEffect(isRecording) {
        if (!isRecording) return@LaunchedEffect
        val startedMs = SystemClock.elapsedRealtime()
        while (isRecording) {
            recordSec = ((SystemClock.elapsedRealtime() - startedMs) / 1000L).coerceAtLeast(0L)
            val amp = runCatching { activeRecorder?.maxAmplitude ?: 0 }.getOrDefault(0)
            liveLevel = (amp / 22000f).coerceIn(0.08f, 1f)
            delay(120L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val rec = activeRecorder
            activeRecorder = null
            if (rec != null) {
                runCatching { rec.stop() }
                runCatching { rec.reset() }
                runCatching { rec.release() }
            }
            val mp = activePlayer
            activePlayer = null
            if (mp != null) {
                runCatching { mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
        }
    }

    if (!hasAudioPerm) {
        SolSpecularGlassCard(
            containerColor = palette.amberSoft,
            borderColor = palette.amber.copy(alpha = 0.6f),
            shape = RoundedCornerShape(20.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("需要麦克风权限"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp),
                    color = palette.ink,
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("录音文件仅保存在本机应用私有目录，不会上传云端。"),
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink2,
                )
                Button(
                    onClick = {
                        runCatching { permLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                            .onFailure { statusTip = "请在系统应用权限设置中开启麦克风权限" }
                    },
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                ) { Text(ai.sol.next.i18n.SolLabels.show("授予麦克风权限"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
    }

    // Studio Recording Console with Live GPU Harmonic Field & Tactile 72dp Record Trigger
    val recShape = RoundedCornerShape(26.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(recShape)
            .border(
                BorderStroke(
                    width = if (isRecording) 1.4.dp else 1.dp,
                    color = if (isRecording) palette.red.copy(alpha = 0.7f) else palette.border,
                ),
                recShape,
            ),
    ) {
        SolAudioHarmonicShaderCanvas(
            bass = if (isRecording) liveLevel else 0.08f,
            mid = if (isRecording) (liveLevel * 0.85f).coerceIn(0.12f, 1f) else 0.06f,
            high = if (isRecording) (liveLevel * 0.65f).coerceIn(0.05f, 1f) else 0.04f,
            accent = if (isRecording) palette.red else palette.blue,
            secondary = if (isRecording) palette.amber else palette.blue.copy(alpha = 0.65f),
            surface = palette.surface,
            modifier = Modifier.matchParentSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 26.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                text = if (isRecording) "REC · AAC 44.1kHz" else "就绪 · AAC 128kbps",
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp),
                color = if (isRecording) palette.red else palette.ink3,
            )
            Text(
                text = String.format(Locale.US, "%02d:%02d", recordSec / 60L, recordSec % 60L),
                style = SolType.Display.copy(
                    fontSize = 46.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = if (isRecording) palette.red else palette.ink,
            )

            // Tactile 72dp Nothing OS / Apple Voice Memos Circular Record Button
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .border(2.5.dp, if (isRecording) palette.red else palette.ink.copy(alpha = 0.35f), CircleShape)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(palette.surface.copy(alpha = 0.4f))
                    .clickable { if (isRecording) stopRecording() else startRecording() },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isRecording) 26.dp else 54.dp)
                        .clip(if (isRecording) RoundedCornerShape(7.dp) else CircleShape)
                        .background(palette.red),
                )
            }

            Text(
                text = if (isRecording) "轻点停止并保存" else "轻点开始录音",
                style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = palette.ink2,
            )
        }
    }

    if (!statusTip.isNullOrBlank()) {
        StatusPillBanner(text = statusTip!!, palette = palette)
    }

    Text(
        text = "已保存录音 · ${files.size}",
        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
        color = palette.ink,
    )
    if (files.isEmpty()) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.border,
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("暂无本地录音文件，点击上方红色圆钮即可开始高清录音。"),
                style = SolType.Caption.copy(fontSize = 13.sp),
                color = palette.ink3,
            )
        }
    } else {
        val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            files.forEach { f ->
                val isPlaying = playingPath == f.absolutePath
                SolSpecularGlassCard(
                    containerColor = if (isPlaying) palette.blueContainer.copy(alpha = 0.55f) else palette.surface,
                    borderColor = if (isPlaying) palette.blue else palette.border,
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = f.name,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${formatHumanBytes(f.length())} · ${dateFmt.format(Date(f.lastModified()))}",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                                color = palette.ink3,
                            )
                        }
                        OutlinedButton(
                            onClick = { togglePlay(f) },
                            shape = SolShapes.Pill,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text(if (isPlaying) "停止" else "播放", fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = {
                                if (playingPath == f.absolutePath) stopPlayback()
                                runCatching { f.delete() }
                                files = listAudioRecordings(recordingsDir)
                                statusTip = "已删除 ${f.name}"
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text(ai.sol.next.i18n.SolLabels.show("删除"), fontSize = 12.5.sp, color = palette.red) }
                    }
                }
            }
        }
    }
}

private fun listAudioRecordings(dir: File): List<File> {
    if (!dir.exists()) return emptyList()
    return dir.listFiles()
        ?.filter { f ->
            f.isFile && (
                f.name.endsWith(".m4a", true) ||
                    f.name.endsWith(".aac", true) ||
                    f.name.endsWith(".mp3", true) ||
                    f.name.endsWith(".wav", true)
                )
        }
        ?.sortedByDescending { it.lastModified() }
        .orEmpty()
}

// ===========================================================================
// 6. TOOLS_SENSORS (手电筒 · 电子指南针 · 水平仪 — Precision Instrument Dials)
// ===========================================================================
@Composable
private fun EssentialSensorsTorchPanel(palette: OrbitPalette) {
    val context = LocalContext.current
    val cameraManager = remember(context) { context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager }
    val backFlashCameraId = remember(cameraManager) { findBackFlashCameraId(cameraManager) }
    var torchOn by remember { mutableStateOf(false) }
    var torchTip by remember {
        mutableStateOf(
            if (backFlashCameraId == null) "当前设备未检测到可用闪光灯" else null,
        )
    }

    DisposableEffect(cameraManager, backFlashCameraId) {
        if (cameraManager == null || backFlashCameraId == null) {
            onDispose { }
        } else {
            val cb = object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == backFlashCameraId) torchOn = enabled
                }

                override fun onTorchModeUnavailable(cameraId: String) {
                    if (cameraId == backFlashCameraId) {
                        torchOn = false
                        torchTip = "闪光灯正被相机或其他应用占用"
                    }
                }
            }
            val registered = runCatching {
                cameraManager.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
                true
            }.getOrDefault(false)
            onDispose {
                if (registered) runCatching { cameraManager.unregisterTorchCallback(cb) }
            }
        }
    }

    var headingDeg by remember { mutableFloatStateOf(0f) }
    var pitchDeg by remember { mutableFloatStateOf(0f) }
    var rollDeg by remember { mutableFloatStateOf(0f) }
    var hasHeadingSensor by remember { mutableStateOf(false) }
    var hasLevelSensor by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm == null) {
            onDispose { }
        } else {
            val rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magSensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

            val rotMatrix = FloatArray(9)
            val orient = FloatArray(3)
            var lastAccel: FloatArray? = null
            var lastMag: FloatArray? = null
            var smoothSin = 0f
            var smoothCos = 1f
            var initializedHeading = false

            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val values = event?.values ?: return
                    when (event.sensor?.type) {
                        Sensor.TYPE_ROTATION_VECTOR -> {
                            if (values.size < 3) return
                            val vec = if (values.size > 4) values.copyOf(4) else values
                            SensorManager.getRotationMatrixFromVector(rotMatrix, vec)
                            SensorManager.getOrientation(rotMatrix, orient)
                            val rawDeg = ((Math.toDegrees(orient[0].toDouble()) + 360.0) % 360.0).toFloat()
                            val rad = Math.toRadians(rawDeg.toDouble())
                            if (!initializedHeading) {
                                smoothSin = sin(rad).toFloat()
                                smoothCos = cos(rad).toFloat()
                                initializedHeading = true
                            } else {
                                smoothSin = smoothSin * 0.82f + sin(rad).toFloat() * 0.18f
                                smoothCos = smoothCos * 0.82f + cos(rad).toFloat() * 0.18f
                            }
                            headingDeg = ((Math.toDegrees(atan2(smoothSin.toDouble(), smoothCos.toDouble())) + 360.0) % 360.0).toFloat()
                            pitchDeg = Math.toDegrees(orient[1].toDouble()).toFloat().coerceIn(-90f, 90f)
                            rollDeg = Math.toDegrees(orient[2].toDouble()).toFloat().coerceIn(-90f, 90f)
                            hasHeadingSensor = true
                            hasLevelSensor = true
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            if (values.size < 3) return
                            val acc = values.clone()
                            lastAccel = acc
                            val ax = values[0].toDouble()
                            val ay = values[1].toDouble()
                            val az = values[2].toDouble()
                            pitchDeg = Math.toDegrees(atan2(ay, sqrt(ax * ax + az * az))).toFloat().coerceIn(-90f, 90f)
                            rollDeg = Math.toDegrees(atan2(-ax, az)).toFloat().coerceIn(-90f, 90f)
                            hasLevelSensor = true
                            val mag = lastMag
                            if (rotSensor == null && mag != null && SensorManager.getRotationMatrix(rotMatrix, null, acc, mag)) {
                                SensorManager.getOrientation(rotMatrix, orient)
                                headingDeg = ((Math.toDegrees(orient[0].toDouble()) + 360.0) % 360.0).toFloat()
                                hasHeadingSensor = true
                            }
                        }
                        Sensor.TYPE_MAGNETIC_FIELD -> {
                            if (values.size < 3) return
                            val mag = values.clone()
                            lastMag = mag
                            val acc = lastAccel
                            if (rotSensor == null && acc != null && SensorManager.getRotationMatrix(rotMatrix, null, acc, mag)) {
                                SensorManager.getOrientation(rotMatrix, orient)
                                headingDeg = ((Math.toDegrees(orient[0].toDouble()) + 360.0) % 360.0).toFloat()
                                hasHeadingSensor = true
                            }
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            if (rotSensor != null) {
                hasHeadingSensor = true
                hasLevelSensor = true
                sm.registerListener(listener, rotSensor, SensorManager.SENSOR_DELAY_UI)
            } else {
                if (accelSensor != null) {
                    hasLevelSensor = true
                    sm.registerListener(listener, accelSensor, SensorManager.SENSOR_DELAY_UI)
                }
                if (magSensor != null) {
                    sm.registerListener(listener, magSensor, SensorManager.SENSOR_DELAY_UI)
                }
            }

            onDispose {
                sm.unregisterListener(listener)
            }
        }
    }

    // Tactile Flashlight Hero Card
    SolSpecularGlassCard(
        containerColor = if (torchOn) palette.amberSoft else palette.surface,
        accentTint = if (torchOn) palette.amber else Color.Unspecified,
        borderColor = if (torchOn) palette.amber.copy(alpha = 0.7f) else palette.border,
        borderWidth = if (torchOn) 1.3.dp else 1.dp,
        shape = RoundedCornerShape(22.dp),
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            (if (torchOn) palette.amber else palette.blue).copy(alpha = if (palette.isDark) 0.22f else 0.14f),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    UtilityGlyphIcon(
                        UtilityGlyphKind.TORCH,
                        tint = if (torchOn) palette.amber else palette.blue,
                        size = 22.dp,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (torchOn) "手电筒已开启" else "手电筒",
                        style = SolType.Title.copy(fontSize = 16.5.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                    Text(
                        text = torchTip ?: if (torchOn) "后置 LED 照明中" else "一键开关后置闪光灯",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Button(
                enabled = backFlashCameraId != null,
                onClick = {
                    val camId = backFlashCameraId ?: return@Button
                    val next = !torchOn
                    runCatching {
                        cameraManager?.setTorchMode(camId, next)
                        torchOn = next
                        torchTip = null
                    }.onFailure { err ->
                        torchTip = "切换失败：${err.message ?: "硬件不支持或被占用"}"
                    }
                },
                shape = SolShapes.Pill,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (torchOn) palette.amber else palette.blue,
                    contentColor = Color.White,
                ),
                modifier = Modifier.height(48.dp),
            ) {
                Text(if (torchOn) "关闭" else "开启", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    // Precision Compass & Spirit Level Instrument Dials
    val headingInt = ((headingDeg.roundToInt() % 360) + 360) % 360
    val cardinalZh = cardinalDirectionZh(headingInt)
    val isLevel = abs(pitchDeg) < 2.0f && abs(rollDeg) < 2.0f

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.border,
            shape = RoundedCornerShape(22.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.weight(1f),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("电子指南针"),
                    style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                )
                Box(modifier = Modifier.size(128.dp), contentAlignment = Alignment.Center) {
                    Canvas(modifier = Modifier.size(124.dp)) {
                        val r = size.minDimension / 2f
                        val c = Offset(size.width / 2f, size.height / 2f)
                        drawCircle(color = palette.border, radius = r, center = c, style = Stroke(width = 1.6.dp.toPx()))
                        drawCircle(color = palette.hairline, radius = r * 0.74f, center = c, style = Stroke(width = 1.dp.toPx()))
                        for (deg in 0 until 360 step 15) {
                            val rad = Math.toRadians((deg - headingDeg - 90f).toDouble())
                            val isCardinal = deg % 90 == 0
                            val isMajor = deg % 30 == 0
                            val tickLen = when {
                                isCardinal -> 11.dp.toPx()
                                isMajor -> 7.dp.toPx()
                                else -> 4.dp.toPx()
                            }
                            drawLine(
                                color = when {
                                    deg == 0 -> palette.red
                                    isCardinal -> palette.ink
                                    else -> palette.ink3.copy(alpha = 0.65f)
                                },
                                start = Offset(c.x + ((r - tickLen) * cos(rad)).toFloat(), c.y + ((r - tickLen) * sin(rad)).toFloat()),
                                end = Offset(c.x + ((r - 2.dp.toPx()) * cos(rad)).toFloat(), c.y + ((r - 2.dp.toPx()) * sin(rad)).toFloat()),
                                strokeWidth = if (deg == 0) 3.dp.toPx() else if (isCardinal) 2.dp.toPx() else 1.2.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        }
                        val northRad = Math.toRadians((-headingDeg - 90f).toDouble())
                        val needleLen = r - 18.dp.toPx()
                        val tip = Offset(c.x + (needleLen * cos(northRad)).toFloat(), c.y + (needleLen * sin(northRad)).toFloat())
                        val tail = Offset(c.x - (needleLen * 0.52f * cos(northRad)).toFloat(), c.y - (needleLen * 0.52f * sin(northRad)).toFloat())
                        drawLine(color = palette.red, start = c, end = tip, strokeWidth = 3.8.dp.toPx(), cap = StrokeCap.Round)
                        drawLine(color = palette.ink3, start = c, end = tail, strokeWidth = 2.6.dp.toPx(), cap = StrokeCap.Round)
                        drawCircle(color = palette.surface, radius = 5.dp.toPx(), center = c)
                        drawCircle(color = palette.blue, radius = 3.2.dp.toPx(), center = c)
                    }
                }
                Text(
                    text = if (hasHeadingSensor) "$cardinalZh ${headingInt}°" else "无方向传感器",
                    style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                    color = palette.blue,
                )
            }
        }

        SolSpecularGlassCard(
            containerColor = palette.surface,
            accentTint = if (isLevel && hasLevelSensor) palette.green else Color.Unspecified,
            borderColor = if (isLevel && hasLevelSensor) palette.green.copy(alpha = 0.7f) else palette.border,
            borderWidth = if (isLevel && hasLevelSensor) 1.3.dp else 1.dp,
            shape = RoundedCornerShape(22.dp),
            contentPadding = PaddingValues(16.dp),
            modifier = Modifier.weight(1f),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("电子水平仪"),
                    style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                )
                Box(modifier = Modifier.size(128.dp), contentAlignment = Alignment.Center) {
                    Canvas(modifier = Modifier.size(124.dp)) {
                        val r = size.minDimension / 2f
                        val c = Offset(size.width / 2f, size.height / 2f)
                        drawCircle(color = palette.border, radius = r, center = c, style = Stroke(width = 1.6.dp.toPx()))
                        drawCircle(color = palette.hairline, radius = r * 0.48f, center = c, style = Stroke(width = 1.2.dp.toPx()))
                        drawLine(color = palette.hairline, start = Offset(c.x - r, c.y), end = Offset(c.x + r, c.y), strokeWidth = 1.dp.toPx())
                        drawLine(color = palette.hairline, start = Offset(c.x, c.y - r), end = Offset(c.x, c.y + r), strokeWidth = 1.dp.toPx())

                        val maxTravel = r - 14.dp.toPx()
                        val nx = (rollDeg / 45f).coerceIn(-1f, 1f)
                        val ny = (pitchDeg / 45f).coerceIn(-1f, 1f)
                        val mag = sqrt(nx * nx + ny * ny)
                        val clampedX = if (mag > 1f) nx / mag else nx
                        val clampedY = if (mag > 1f) ny / mag else ny
                        val bubbleCenter = Offset(c.x + clampedX * maxTravel, c.y + clampedY * maxTravel)
                        val bubbleColor = if (isLevel && hasLevelSensor) palette.green else palette.blue
                        drawCircle(color = bubbleColor.copy(alpha = 0.22f), radius = 15.dp.toPx(), center = bubbleCenter)
                        drawCircle(color = bubbleColor, radius = 9.5.dp.toPx(), center = bubbleCenter)
                    }
                }
                Text(
                    text = if (hasLevelSensor) {
                        if (isLevel) "水平 ${pitchDeg.roundToInt()}° / ${rollDeg.roundToInt()}°"
                        else "${pitchDeg.roundToInt()}° / ${rollDeg.roundToInt()}°"
                    } else {
                        "无倾角传感器"
                    },
                    style = SolType.Title.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                    color = if (isLevel && hasLevelSensor) palette.green else palette.ink,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

private fun findBackFlashCameraId(cameraManager: CameraManager?): String? {
    if (cameraManager == null) return null
    return runCatching {
        var fallbackFlashId: String? = null
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return@runCatching id
            if (fallbackFlashId == null) fallbackFlashId = id
        }
        fallbackFlashId
    }.getOrNull()
}

private fun cardinalDirectionZh(deg: Int): String = when (((deg % 360) + 360) % 360) {
    in 0..22, in 338..359 -> "北"
    in 23..67 -> "东北"
    in 68..112 -> "东"
    in 113..157 -> "东南"
    in 158..202 -> "南"
    in 203..247 -> "西南"
    in 248..292 -> "西"
    else -> "西北"
}

// ===========================================================================
// 7. BROWSER (内置轻量开源浏览器 + AI 总结本页 + 音视频爬取)
// ===========================================================================
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EssentialBrowserPanel(
    palette: OrbitPalette,
    onAskSolSummarizeUrl: (String) -> Unit,
    onCrawlUrlMedia: (String) -> Unit,
) {
    val homeUrl = "https://cn.bing.com"
    var addressInput by remember { mutableStateOf(homeUrl) }
    var currentUrl by remember { mutableStateOf(homeUrl) }
    var pageTitle by remember { mutableStateOf("轻浏览器") }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun navigateTo(raw: String) {
        val target = normalizeBrowserUrl(raw)
        addressInput = target
        currentUrl = target
        webViewRef?.loadUrl(target)
    }

    DisposableEffect(Unit) {
        onDispose {
            val wv = webViewRef
            webViewRef = null
            if (wv != null) {
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearHistory()
                    wv.removeAllViews()
                    wv.destroy()
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = addressInput,
                onValueChange = { addressInput = it },
                placeholder = { Text(ai.sol.next.i18n.SolLabels.show("输入网址或搜索关键词…"), fontSize = 13.sp) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { navigateTo(addressInput) }),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { navigateTo(addressInput) },
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            ) { Text(ai.sol.next.i18n.SolLabels.show("前往"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false) }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                enabled = canGoBack,
                onClick = { webViewRef?.goBack() },
                shape = SolShapes.Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text("←", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
            OutlinedButton(
                enabled = canGoForward,
                onClick = { webViewRef?.goForward() },
                shape = SolShapes.Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text("→", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
            OutlinedButton(
                onClick = {
                    val wv = webViewRef
                    if (progress in 1..99) wv?.stopLoading() else wv?.reload()
                },
                shape = SolShapes.Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text(if (progress in 1..99) "停止" else "刷新", fontSize = 12.5.sp, maxLines = 1, softWrap = false) }

            listOf(
                "Bing" to "https://cn.bing.com",
                "DuckDuckGo" to "https://duckduckgo.com",
                "GitHub" to "https://github.com",
                "维基" to "https://zh.wikipedia.org",
            ).forEach { (name, url) ->
                UtilityChoicePill(
                    label = name,
                    selected = currentUrl.startsWith(url),
                    palette = palette,
                    onClick = { navigateTo(url) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { onAskSolSummarizeUrl(currentUrl) },
                shape = SolShapes.Pill,
                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f),
            ) { Text(ai.sol.next.i18n.SolLabels.show("AI 总结本页"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = { onCrawlUrlMedia(currentUrl) },
                shape = SolShapes.Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f),
            ) { Text(ai.sol.next.i18n.SolLabels.show("提取本页音视频"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false) }
        }

        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(SolShapes.Pill),
                color = palette.blue,
                trackColor = palette.surfaceHigh,
            )
        } else {
            Text(
                text = pageTitle,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = palette.bg,
            border = BorderStroke(0.8.dp, palette.border),
            modifier = Modifier
                .fillMaxWidth()
                .height(410.dp),
        ) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val scheme = request?.url?.scheme?.lowercase(Locale.US).orEmpty()
                                return scheme != "http" && scheme != "https"
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (!url.isNullOrBlank() && url != "about:blank") {
                                    currentUrl = url
                                    addressInput = url
                                }
                                canGoBack = view?.canGoBack() == true
                                canGoForward = view?.canGoForward() == true
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                if (!title.isNullOrBlank()) pageTitle = title
                            }
                        }
                        loadUrl(homeUrl)
                        webViewRef = this
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(410.dp),
            )
        }
    }
}

private fun normalizeBrowserUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "https://cn.bing.com"
    val lower = trimmed.lowercase(Locale.US)
    if (lower.startsWith("http://") || lower.startsWith("https://")) return trimmed
    val blockedScheme = lower.startsWith("javascript:") || lower.startsWith("file:") ||
        lower.startsWith("content:") || lower.startsWith("data:")
    if (!blockedScheme && !trimmed.contains(' ') && trimmed.contains('.') && !trimmed.startsWith('.')) {
        return "https://$trimmed"
    }
    val encoded = runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrDefault(trimmed)
    return "https://cn.bing.com/search?q=$encoded"
}

// ===========================================================================
// 8. FILES (轻量文件管理)
// ===========================================================================
private enum class FileCategoryTab(val labelZh: String) {
    RECORDINGS("录音文件"),
    DOCS("导出文档"),
    APKS("安装包 APK"),
}

private data class ManagedFileEntry(
    val id: String,
    val displayName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val file: File?,
    val contentUri: Uri?,
    val mimeType: String?,
    val isAppOwned: Boolean,
    val sourceLabel: String,
)

@Composable
private fun EssentialFilesPanel(app: SolNextApp, palette: OrbitPalette) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(FileCategoryTab.RECORDINGS) }
    var refreshNonce by remember { mutableIntStateOf(0) }
    var statusTip by remember { mutableStateOf<String?>(null) }
    var busyEntryId by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<ManagedFileEntry>>(emptyList()) }
    var safPickedEntries by remember { mutableStateOf<List<ManagedFileEntry>>(emptyList()) }
    var linkedFolders by remember { mutableStateOf(false) }
    val folderLabel=when(ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')) {
        "en"->"Linked folders"
        "ru"->"Доступ к папкам"
        else->"授权文件夹"
    }
    if(linkedFolders)ai.sol.next.superapp.SolFolderSheet(app) { count->
        linkedFolders=false
        if(count>0){activeTab=FileCategoryTab.DOCS;refreshNonce++}
    }

    val safFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { pickedUri: Uri? ->
        if (pickedUri != null) {
            scope.launch {
                val entry = withContext(Dispatchers.IO) {
                    runCatching {
                        app.contentResolver.takePersistableUriPermission(
                            pickedUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                    resolveSafManagedEntry(app, pickedUri)
                }
                if (entry != null) {
                    safPickedEntries = (listOf(entry) + safPickedEntries.filterNot { it.id == entry.id }).take(20)
                    statusTip = "已通过系统文件选择器载入：${entry.displayName}"
                } else {
                    statusTip = "未能读取所选文件元数据"
                }
            }
        }
    }

    LaunchedEffect(activeTab, refreshNonce) {
        entries = withContext(Dispatchers.IO) {
            scanManagedFiles(app, activeTab)
        }
    }

    val displayedEntries = remember(entries, safPickedEntries, activeTab) {
        val matchingSaf = safPickedEntries.filter { entry ->
            when (activeTab) {
                FileCategoryTab.RECORDINGS -> {
                    val lower = entry.displayName.lowercase(Locale.US)
                    lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".wav") ||
                        lower.endsWith(".aac") || lower.endsWith(".ogg") ||
                        entry.mimeType?.startsWith("audio/") == true
                }
                FileCategoryTab.DOCS -> !entry.displayName.endsWith(".apk", ignoreCase = true)
                FileCategoryTab.APKS -> entry.displayName.endsWith(".apk", ignoreCase = true)
            }
        }
        val seen = HashSet<String>()
        (matchingSaf + entries).filter { seen.add(it.id) }
    }

    UtilitySegmentedBar(
        labels = FileCategoryTab.entries.map { it.labelZh },
        selectedIndex = FileCategoryTab.entries.indexOf(activeTab),
        palette = palette,
        onSelect = { idx ->
            activeTab = FileCategoryTab.entries[idx]
            statusTip = null
        },
    )

    androidx.compose.material3.OutlinedButton(onClick={linkedFolders=true},modifier=Modifier.fillMaxWidth()) {
        Text(folderLabel,color=palette.blue)
    }
    val totalBytes = remember(displayedEntries) { displayedEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) } }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${displayedEntries.size} 个文件 · ${formatHumanBytes(totalBytes)}",
            style = SolType.Caption.copy(fontSize = 12.5.sp, fontFeatureSettings = "tnum"),
            color = palette.ink3,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = {
                    val mimeFilter = when (activeTab) {
                        FileCategoryTab.RECORDINGS -> arrayOf("audio/*")
                        FileCategoryTab.APKS -> arrayOf("application/vnd.android.package-archive", "*/*")
                        FileCategoryTab.DOCS -> arrayOf("*/*")
                    }
                    safFilePicker.launch(mimeFilter)
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) { Text(ai.sol.next.i18n.SolLabels.show("系统文件"), fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = palette.ink2) }
            TextButton(
                onClick = {
                    refreshNonce++
                    statusTip = "已刷新文件列表"
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text(ai.sol.next.i18n.SolLabels.show("刷新"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.blue) }
        }
    }

    if (!statusTip.isNullOrBlank()) {
        StatusPillBanner(text = statusTip!!, palette = palette)
    }

    if (displayedEntries.isEmpty()) {
        SolSpecularGlassCard(
            containerColor = palette.surface,
            borderColor = palette.border,
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = when (activeTab) {
                    FileCategoryTab.RECORDINGS -> "录音目录为空，前往「录音机」录制音频后会显示在这里，或点击右上角「系统文件」选取。"
                    FileCategoryTab.DOCS -> "未在应用目录或 MediaStore 下载库找到文档与报告，可点「系统文件」通过 SAF 选择外部文档。"
                    FileCategoryTab.APKS -> "未在 MediaStore 下载库或更新缓存找到 .apk 安装包，可点「系统文件」选择外部 APK。"
                },
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink3,
            )
        }
    } else {
        val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            displayedEntries.forEach { entry ->
                val isApk = entry.displayName.endsWith(".apk", ignoreCase = true)
                val badgeAccent = fileTypeAccent(entry.displayName, palette)
                SolSpecularGlassCard(
                    containerColor = palette.surface,
                    borderColor = palette.border,
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(badgeAccent.copy(alpha = if (palette.isDark) 0.18f else 0.12f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            UtilityGlyphIcon(fileTypeGlyph(entry.displayName), tint = badgeAccent, size = 19.dp)
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = entry.displayName,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${formatHumanBytes(entry.sizeBytes)} · ${entry.sourceLabel} · ${fmt.format(Date(entry.lastModifiedMs))}",
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val isBusyRow = busyEntryId == entry.id
                        OutlinedButton(
                            enabled = busyEntryId == null,
                            onClick = {
                                scope.launch {
                                    busyEntryId = entry.id
                                    statusTip = if (isApk) "正在准备安装包：${entry.displayName}…" else "正在准备打开：${entry.displayName}…"
                                    try {
                                        statusTip = if (isApk) {
                                            installManagedApkSafely(app, context, entry)
                                        } else {
                                            openManagedFileViaProvider(app, context, entry)
                                        }
                                    } finally {
                                        busyEntryId = null
                                    }
                                }
                            },
                            shape = SolShapes.Pill,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = when {
                                    isBusyRow -> "准备中…"
                                    isApk -> "安装"
                                    else -> "打开"
                                },
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (entry.isAppOwned && entry.file != null) {
                            TextButton(
                                enabled = busyEntryId == null,
                                onClick = {
                                    scope.launch {
                                        val deleted = withContext(Dispatchers.IO) {
                                            runCatching { entry.file.delete() }.getOrDefault(false)
                                        }
                                        refreshNonce++
                                        statusTip = if (deleted) "已删除 ${entry.displayName}" else "删除失败：${entry.displayName}"
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            ) { Text(ai.sol.next.i18n.SolLabels.show("删除"), fontSize = 12.5.sp, color = palette.red) }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveSafManagedEntry(app: SolNextApp, uri: Uri): ManagedFileEntry? {
    var displayName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "外部文件"
    var sizeBytes = 0L
    val mimeType = runCatching { app.contentResolver.getType(uri) }.getOrNull()
    runCatching {
        app.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                }
            }
        }
    }
    return ManagedFileEntry(
        id = "saf:$uri",
        displayName = displayName,
        sizeBytes = sizeBytes,
        lastModifiedMs = System.currentTimeMillis(),
        file = null,
        contentUri = uri,
        mimeType = mimeType,
        isAppOwned = false,
        sourceLabel = "SAF 系统文件",
    )
}

private fun scanManagedFiles(app: SolNextApp, tab: FileCategoryTab): List<ManagedFileEntry> {
    val results = mutableListOf<ManagedFileEntry>()
    val seenKeys = HashSet<String>()

    fun collectFromDir(dir: File?, isAppOwned: Boolean, label: String, predicate: (File) -> Boolean) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        val listed = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (f in listed) {
            if (f.isFile && predicate(f)) {
                val key = "file:${f.absolutePath}"
                if (seenKeys.add(key)) {
                    results += ManagedFileEntry(
                        id = key,
                        displayName = f.name,
                        sizeBytes = f.length().coerceAtLeast(0L),
                        lastModifiedMs = f.lastModified(),
                        file = f,
                        contentUri = null,
                        mimeType = null,
                        isAppOwned = isAppOwned,
                        sourceLabel = label,
                    )
                }
            }
        }
    }

    fun collectFromMediaStoreDownloads(isApkOnly: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.DATE_MODIFIED,
            MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.RELATIVE_PATH,
        )
        runCatching {
            app.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                val mimeCol = cursor.getColumnIndex(MediaStore.Downloads.MIME_TYPE)
                val relCol = cursor.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                var count = 0
                while (cursor.moveToNext() && count < 60) {
                    if (idCol < 0 || nameCol < 0) continue
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol)?.trim().orEmpty()
                    if (name.isBlank()) continue
                    val isApk = name.endsWith(".apk", ignoreCase = true)
                    if (isApkOnly != isApk) continue
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol).coerceAtLeast(0L) else 0L
                    val modSec = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    val mime = if (mimeCol >= 0 && !cursor.isNull(mimeCol)) cursor.getString(mimeCol) else null
                    val relPath = if (relCol >= 0 && !cursor.isNull(relCol)) cursor.getString(relCol).orEmpty() else ""
                    val contentUri = ContentUris.withAppendedId(collection, id)
                    val dedupKey = "ms:$contentUri"
                    if (seenKeys.add(dedupKey)) {
                        val label = if (relPath.contains("SolNext", ignoreCase = true)) {
                            "MediaStore/SolNext"
                        } else {
                            "Downloads (MediaStore)"
                        }
                        results += ManagedFileEntry(
                            id = dedupKey,
                            displayName = name,
                            sizeBytes = size,
                            lastModifiedMs = if (modSec > 0L) modSec * 1000L else System.currentTimeMillis(),
                            file = null,
                            contentUri = contentUri,
                            mimeType = mime,
                            isAppOwned = false,
                            sourceLabel = label,
                        )
                        count++
                    }
                }
            }
        }
    }

    val legacyDownloadsDir = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
    } else {
        null
    }
    val appPrivateDownloads = runCatching { app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
    val appPrivateDocs = runCatching { app.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) }.getOrNull()

    when (tab) {
        FileCategoryTab.RECORDINGS -> {
            collectFromDir(File(app.filesDir, "recordings"), true, "应用录音") { true }
            collectFromDir(runCatching { app.getExternalFilesDir(Environment.DIRECTORY_MUSIC) }.getOrNull(), true, "私有音频") { true }
        }
        FileCategoryTab.DOCS -> {
            collectFromDir(File(app.filesDir, "office_docs"), true, "办公文档") { true }
            collectFromDir(File(app.filesDir, "sol_files/docs"), true, "生成文档") { true }
            collectFromDir(File(app.filesDir, "mini_apps"), true, "小应用") { true }
            collectFromDir(File(app.cacheDir, "exports"), true, "导出报告") { true }
            collectFromDir(appPrivateDocs, true, "应用文档") { !it.name.endsWith(".apk", ignoreCase = true) }
            collectFromDir(appPrivateDownloads, true, "应用下载") { !it.name.endsWith(".apk", ignoreCase = true) }
            collectFromMediaStoreDownloads(isApkOnly = false)
            // Graceful legacy fallback only on pre-Android 10 devices
            collectFromDir(legacyDownloadsDir?.let { File(it, "SolNext") }, false, "Downloads/SolNext") { !it.name.endsWith(".apk", ignoreCase = true) }
            collectFromDir(legacyDownloadsDir, false, "Downloads") { !it.name.endsWith(".apk", ignoreCase = true) }
        }
        FileCategoryTab.APKS -> {
            collectFromDir(File(app.cacheDir, "sol-updates"), true, "安装缓存") { it.name.endsWith(".apk", ignoreCase = true) }
            collectFromDir(File(app.cacheDir, "ota"), true, "更新缓存") { it.name.endsWith(".apk", ignoreCase = true) }
            collectFromDir(appPrivateDownloads, true, "应用下载") { it.name.endsWith(".apk", ignoreCase = true) }
            collectFromMediaStoreDownloads(isApkOnly = true)
            collectFromDir(legacyDownloadsDir, false, "Downloads") { it.name.endsWith(".apk", ignoreCase = true) }
        }
    }
    return results.sortedByDescending { it.lastModifiedMs }.take(50)
}

private suspend fun installManagedApkSafely(app: SolNextApp, context: Context, entry: ManagedFileEntry): String {
    if (entry.file != null) {
        return installLocalApkSafely(app, context, entry.file)
    }
    val uri = entry.contentUri ?: return "无法定位安装包源文件"
    return try {
        val stagedFile = withContext(Dispatchers.IO) {
            val otaDir = File(app.cacheDir, "ota").apply { mkdirs() }
            val safeName = entry.displayName.replace(Regex("""[^A-Za-z0-9._\-\u4e00-\u9fa5]"""), "_")
                .ifBlank { "package_${System.currentTimeMillis()}.apk" }
            val target = File(otaDir, if (safeName.endsWith(".apk", true)) safeName else "$safeName.apk")
            app.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            } ?: throw java.io.FileNotFoundException("无法读取所选 APK 内容流")
            target
        }
        installLocalApkSafely(app, context, stagedFile)
    } catch (err: Throwable) {
        if (err is kotlinx.coroutines.CancellationException) throw err
        "拉起安装器失败：${err.message ?: "无法读取所选安装包"}"
    }
}

private suspend fun openManagedFileViaProvider(app: SolNextApp, context: Context, entry: ManagedFileEntry): String {
    if (entry.file != null) {
        return openLocalFileViaProvider(app, context, entry.file)
    }
    val uri = entry.contentUri ?: return "无法定位源文件"
    return try {
        val ext = entry.displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = entry.mimeType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "md", "txt", "log" -> "text/plain"
                "html", "htm" -> "text/html"
                "m4a", "aac" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "pdf" -> "application/pdf"
                else -> "*/*"
            }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        withContext(Dispatchers.Main) {
            context.startActivity(intent)
        }
        "正在打开：${entry.displayName}"
    } catch (err: Throwable) {
        if (err is kotlinx.coroutines.CancellationException) throw err
        if (err is ActivityNotFoundException) "系统未安装可打开此类型文件（${entry.displayName}）的应用"
        else "打开文件失败：${err.message ?: "未知错误"}"
    }
}

private suspend fun installLocalApkSafely(app: SolNextApp, context: Context, apkFile: File): String {
    val primary = withContext(Dispatchers.IO) {
        runCatching { app.universalInstaller.installLocalApk(apkFile.name) }.getOrNull()
    }
    if (!primary.isNullOrBlank() && primary.startsWith("✓")) return primary
    return try {
        val intent = withContext(Dispatchers.IO) {
            val otaDir = File(app.cacheDir, "ota").apply { mkdirs() }
            val staged = if (apkFile.parentFile?.absolutePath == otaDir.absolutePath) {
                apkFile
            } else {
                File(otaDir, apkFile.name).also { target ->
                    apkFile.inputStream().use { input ->
                        target.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                            output.flush()
                        }
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", staged)
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        withContext(Dispatchers.Main) {
            context.startActivity(intent)
        }
        "已拉起系统安装器：${apkFile.name}"
    } catch (err: Throwable) {
        if (err is kotlinx.coroutines.CancellationException) throw err
        primary ?: "拉起安装器失败：${err.message ?: "请检查未知来源安装权限"}"
    }
}

private suspend fun openLocalFileViaProvider(app: SolNextApp, context: Context, file: File): String {
    return try {
        val intent = withContext(Dispatchers.IO) {
            val exportDir = File(app.cacheDir, "exports").apply { mkdirs() }
            val staged = if (file.parentFile?.absolutePath == exportDir.absolutePath) {
                file
            } else {
                File(exportDir, file.name).also { target ->
                    file.inputStream().use { input ->
                        target.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                            output.flush()
                        }
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", staged)
            val ext = file.extension.lowercase(Locale.US)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
                "md", "txt", "log" -> "text/plain"
                "html", "htm" -> "text/html"
                "m4a", "aac" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "pdf" -> "application/pdf"
                else -> "*/*"
            }
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        withContext(Dispatchers.Main) {
            context.startActivity(intent)
        }
        "正在打开：${file.name}"
    } catch (err: Throwable) {
        if (err is kotlinx.coroutines.CancellationException) throw err
        if (err is ActivityNotFoundException) "系统未安装可打开此类型文件 (.${file.extension}) 的应用"
        else "打开文件失败：${err.message ?: "未知错误"}"
    }
}

private fun fileTypeGlyph(name: String): UtilityGlyphKind {
    val lower = name.lowercase(Locale.US)
    return when {
        lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".aac") -> UtilityGlyphKind.RECORDER
        lower.endsWith(".html") || lower.endsWith(".htm") -> UtilityGlyphKind.BROWSER
        else -> UtilityGlyphKind.FILES
    }
}

private fun fileTypeAccent(name: String, palette: OrbitPalette): Color {
    val lower = name.lowercase(Locale.US)
    return when {
        lower.endsWith(".apk") -> palette.green
        lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".aac") -> palette.red
        lower.endsWith(".html") || lower.endsWith(".htm") -> palette.blue
        else -> palette.amber
    }
}

private fun formatHumanBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b < 1024L -> "${b} B"
        b < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
    }
}

// =================================================================================================
// Shared Apple Utilities / Nothing OS Primitives & Clean Canvas Vector Glyphs
// =================================================================================================

@Composable
private fun UtilitySegmentedBar(
    labels: List<String>,
    selectedIndex: Int,
    palette: OrbitPalette,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surfaceHigh)
            .border(BorderStroke(0.75.dp, palette.border), RoundedCornerShape(16.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        labels.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Surface(
                onClick = { onSelect(idx) },
                shape = RoundedCornerShape(12.dp),
                color = if (selected) palette.surface else Color.Transparent,
                border = if (selected) BorderStroke(0.7.dp, palette.border) else null,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) palette.ink else palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun UtilityChoicePill(
    label: String,
    selected: Boolean,
    palette: OrbitPalette,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = if (selected) palette.blue else palette.surface,
        border = BorderStroke(0.75.dp, if (selected) palette.blue else palette.border),
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected) palette.onBlue else palette.ink2,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun StatusPillBanner(text: String, palette: OrbitPalette) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.blueContainer.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
            color = palette.onBlueContainer,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

private enum class UtilityGlyphKind {
    DIALER,
    CALCULATOR,
    CLOCK,
    CALENDAR,
    RECORDER,
    COMPASS,
    TORCH,
    BROWSER,
    FILES,
    BACK_ARROW,
    CHEVRON_LEFT,
    CHEVRON_RIGHT,
    CLOSE,
}

@Composable
private fun UtilityGlyphIcon(
    kind: UtilityGlyphKind,
    tint: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.088f).coerceIn(1.5.dp.toPx(), 2.4.dp.toPx())
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            UtilityGlyphKind.DIALER -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.20f)
                    lineTo(w * 0.39f, h * 0.20f)
                    lineTo(w * 0.44f, h * 0.38f)
                    lineTo(w * 0.35f, h * 0.46f)
                    quadraticTo(w * 0.43f, h * 0.59f, w * 0.54f, h * 0.65f)
                    lineTo(w * 0.62f, h * 0.56f)
                    lineTo(w * 0.80f, h * 0.61f)
                    lineTo(w * 0.80f, h * 0.75f)
                    quadraticTo(w * 0.50f, h * 0.84f, w * 0.24f, h * 0.56f)
                    quadraticTo(w * 0.18f, h * 0.36f, w * 0.26f, h * 0.20f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
            UtilityGlyphKind.CALCULATOR -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.20f, h * 0.14f),
                    size = Size(w * 0.60f, h * 0.72f),
                    cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.32f, h * 0.32f), Offset(w * 0.68f, h * 0.32f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.055f, Offset(w * 0.36f, h * 0.52f))
                drawCircle(tint, w * 0.055f, Offset(w * 0.64f, h * 0.52f))
                drawCircle(tint, w * 0.055f, Offset(w * 0.36f, h * 0.70f))
                drawCircle(tint, w * 0.055f, Offset(w * 0.64f, h * 0.70f))
            }
            UtilityGlyphKind.CLOCK -> {
                drawCircle(tint, w * 0.35f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.28f), Offset(w * 0.50f, h * 0.52f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.52f), Offset(w * 0.66f, h * 0.60f), sw, StrokeCap.Round)
            }
            UtilityGlyphKind.CALENDAR -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.16f, h * 0.22f),
                    size = Size(w * 0.68f, h * 0.62f),
                    cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.34f, h * 0.14f), Offset(w * 0.34f, h * 0.28f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.14f), Offset(w * 0.66f, h * 0.28f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.16f, h * 0.42f), Offset(w * 0.84f, h * 0.42f), sw * 0.85f)
                drawCircle(tint, w * 0.06f, Offset(w * 0.50f, h * 0.62f))
            }
            UtilityGlyphKind.RECORDER -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.36f, h * 0.14f),
                    size = Size(w * 0.28f, h * 0.42f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                    style = stroke,
                )
                drawArc(
                    tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.23f, h * 0.28f),
                    size = Size(w * 0.54f, h * 0.42f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.70f), Offset(w * 0.50f, h * 0.86f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.35f, h * 0.86f), Offset(w * 0.65f, h * 0.86f), sw, StrokeCap.Round)
            }
            UtilityGlyphKind.COMPASS -> {
                drawCircle(tint, w * 0.35f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                val needle = Path().apply {
                    moveTo(w * 0.64f, h * 0.36f)
                    lineTo(w * 0.54f, h * 0.54f)
                    lineTo(w * 0.36f, h * 0.64f)
                    lineTo(w * 0.46f, h * 0.46f)
                    close()
                }
                drawPath(needle, tint, style = stroke)
            }
            UtilityGlyphKind.TORCH -> {
                val beam = Path().apply {
                    moveTo(w * 0.34f, h * 0.20f)
                    lineTo(w * 0.66f, h * 0.20f)
                    lineTo(w * 0.58f, h * 0.42f)
                    lineTo(w * 0.58f, h * 0.82f)
                    lineTo(w * 0.42f, h * 0.82f)
                    lineTo(w * 0.42f, h * 0.42f)
                    close()
                }
                drawPath(beam, tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.54f), Offset(w * 0.50f, h * 0.64f), sw, StrokeCap.Round)
            }
            UtilityGlyphKind.BROWSER -> {
                drawCircle(tint, w * 0.35f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawOval(
                    tint,
                    topLeft = Offset(w * 0.34f, h * 0.15f),
                    size = Size(w * 0.32f, h * 0.70f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.16f, h * 0.50f), Offset(w * 0.84f, h * 0.50f), sw * 0.85f)
            }
            UtilityGlyphKind.FILES -> {
                val folder = Path().apply {
                    moveTo(w * 0.16f, h * 0.26f)
                    lineTo(w * 0.42f, h * 0.26f)
                    lineTo(w * 0.50f, h * 0.35f)
                    lineTo(w * 0.84f, h * 0.35f)
                    lineTo(w * 0.84f, h * 0.78f)
                    lineTo(w * 0.16f, h * 0.78f)
                    close()
                }
                drawPath(folder, tint, style = stroke)
            }
            UtilityGlyphKind.BACK_ARROW -> {
                drawLine(tint, Offset(w * 0.76f, h * 0.50f), Offset(w * 0.24f, h * 0.50f), sw, StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.46f, h * 0.26f)
                    lineTo(w * 0.22f, h * 0.50f)
                    lineTo(w * 0.46f, h * 0.74f)
                }
                drawPath(head, tint, style = stroke)
            }
            UtilityGlyphKind.CHEVRON_LEFT -> {
                val p = Path().apply {
                    moveTo(w * 0.62f, h * 0.24f)
                    lineTo(w * 0.34f, h * 0.50f)
                    lineTo(w * 0.62f, h * 0.76f)
                }
                drawPath(p, tint, style = stroke)
            }
            UtilityGlyphKind.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(w * 0.38f, h * 0.24f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.38f, h * 0.76f)
                }
                drawPath(p, tint, style = stroke)
            }
            UtilityGlyphKind.CLOSE -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw, StrokeCap.Round)
            }
        }
    }
}
