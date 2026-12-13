/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Bluetooth Earbuds & Headset Companion Sheet)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bluetooth

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.theme.SolIcons
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolWakeWordService
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

private val BT_SHEET_TABS = listOf("声学调音", "耳麦与同步", "设备与寻物")

private val EQ_BAND_SHORT_LABELS = listOf("60Hz", "230Hz", "910Hz", "3.6k", "14k")

/**
 * Built-In Bluetooth Earbuds & Headset Companion Sheet (`SolBluetoothHeadsetSheet`).
 *
 * Calm, spacious AirPods Pro flagship aesthetic adapting seamlessly across all
 * 12 Sol Next themes × 4 visual styles via [rememberOrbitPalette].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolBluetoothHeadsetSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onStartVoiceChat: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val palette = rememberOrbitPalette(isDark)
    val engine = remember(app) { SolBluetoothHeadsetEngine.get(app) }

    val btState by engine.state.collectAsState()
    val rtCfg by app.realtimeVoicePrefs.state.collectAsState()
    val wakeState by app.wakeWord.state.collectAsState()
    val taskBroadcastMode by app.settings.taskVoiceBroadcastMode.collectAsState()
    val notifVoiceReadout by app.settings.notificationVoiceReadout.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var localTip by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        engine.startMonitoring()
        onDispose {
            engine.stopAcousticTest()
            engine.stopMicPickupTest()
            engine.stopMonitoring()
        }
    }

    val btConnectPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        engine.refresh()
        localTip = if (granted) {
            "已授权读取蓝牙耳机名称、编码与实时电量"
        } else {
            "未授予附近设备权限，仍可通过系统音频通道使用耳机"
        }
    }

    val micWakePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            app.realtimeVoicePrefs.setWakeWordEnabled(true)
            SolWakeWordService.sync(app, true)
            localTip = "已开启耳机免提唤醒"
        } else {
            app.realtimeVoicePrefs.setWakeWordEnabled(false)
            SolWakeWordService.sync(app, false)
            localTip = "未获得麦克风权限，无法开启语音唤醒"
        }
    }

    val micTestPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            localTip = null
            engine.startMicPickupTest()
        } else {
            localTip = "请先授予麦克风权限后再测试耳机拾音"
        }
    }

    val headsetBroadcastEnabled =
        taskBroadcastMode == SolSettingsStore.TASK_VOICE_HEADSET_BT && notifVoiceReadout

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
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 1. Clean Header: Title + Quiet Refresh Icon Button
            BtSheetHeader(
                palette = palette,
                onRefresh = {
                    engine.refresh()
                    localTip = "已刷新蓝牙耳机与音频编码状态"
                },
            )

            // 2. Hero AirPods-Style Earbuds Card
            HeroEarbudsCard(
                palette = palette,
                btState = btState,
                onRequestBluetoothPermission = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        btConnectPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    }
                },
            )

            // 3. Clean 3-Tab Segmented Switcher
            BtSegmentedTabs(
                tabs = BT_SHEET_TABS,
                selectedIndex = selectedTab,
                palette = palette,
                onSelect = { selectedTab = it },
            )

            // 4. Tab Content
            when (selectedTab) {
                0 -> AcousticTuningTab(
                    palette = palette,
                    btState = btState,
                    onSelectPreset = { preset ->
                        localTip = null
                        engine.applyEqPreset(preset)
                    },
                    onBandDbChange = { idx, db ->
                        localTip = null
                        engine.setEqBandDb(idx, db)
                    },
                    onBassBoostChange = { strength ->
                        localTip = null
                        engine.setBassBoost(strength)
                    },
                    onStereoBalanceChange = { bal ->
                        localTip = null
                        engine.setStereoBalance(bal)
                    },
                    onTestStereoBalance = {
                        localTip = null
                        engine.playChannelTest("both")
                    },
                    onMediaVolumeChange = { pct -> engine.setMediaVolumePercent(pct) },
                    onVoiceVolumeChange = { pct -> engine.setVoiceVolumePercent(pct) },
                )

                1 -> MicAndSyncTab(
                    palette = palette,
                    btState = btState,
                    rtCfg = rtCfg,
                    wakeRunning = wakeState.running,
                    headsetBroadcastEnabled = headsetBroadcastEnabled,
                    onToggleMicTest = {
                        if (btState.micTestRunning) {
                            engine.stopMicPickupTest()
                            localTip = "已停止麦克风拾音测试"
                        } else {
                            val hasMic = ContextCompat.checkSelfPermission(
                                ctx,
                                Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!hasMic) {
                                micTestPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                localTip = null
                                engine.startMicPickupTest()
                            }
                        }
                    },
                    onToggleSyncPulse = {
                        localTip = null
                        engine.toggleSyncCalibrationPulse()
                    },
                    onToggleWakeWord = { enabled ->
                        if (enabled) {
                            val hasMic = ContextCompat.checkSelfPermission(
                                ctx,
                                Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!hasMic) {
                                micWakePermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                app.realtimeVoicePrefs.setWakeWordEnabled(true)
                                SolWakeWordService.sync(app, true)
                                localTip = "已开启耳机免提唤醒"
                            }
                        } else {
                            app.realtimeVoicePrefs.setWakeWordEnabled(false)
                            SolWakeWordService.sync(app, false)
                            localTip = "已暂停耳机语音唤醒"
                        }
                    },
                    onToggleHeadsetBroadcast = { enabled ->
                        if (enabled) {
                            app.settings.setTaskVoiceBroadcastMode(SolSettingsStore.TASK_VOICE_HEADSET_BT)
                            app.settings.setNotificationVoiceReadout(true)
                            app.settings.setNotificationReadoutHeadsetOnly(true)
                            localTip = "已开启仅戴耳机时自动语音播报"
                        } else {
                            app.settings.setTaskVoiceBroadcastMode(SolSettingsStore.TASK_VOICE_OFF)
                            app.settings.setNotificationVoiceReadout(false)
                            app.notificationReader.stop()
                            localTip = "已关闭耳机自动语音播报"
                        }
                    },
                    onStartVoiceChat = {
                        onDismiss()
                        onStartVoiceChat()
                    },
                )

                else -> DevicesAndFinderTab(
                    palette = palette,
                    btState = btState,
                    onToggleFinder = {
                        localTip = null
                        engine.toggleFindEarbudsTone()
                    },
                    onPlayChannel = { ch ->
                        localTip = null
                        engine.playChannelTest(ch)
                    },
                    onOpenBluetoothSettings = {
                        localTip = null
                        engine.openSystemBluetoothSettings(ctx)
                    },
                )
            }

            // 5. Calm Feedback Strip (only when active)
            val displayMessage = (localTip ?: btState.statusMessage).trim()
            if (displayMessage.isNotEmpty()) {
                val isWarn = displayMessage.contains("未获得") ||
                    displayMessage.contains("未授予") ||
                    displayMessage.contains("请先") ||
                    displayMessage.contains("失败") ||
                    displayMessage.contains("占用")
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isWarn) palette.amberSoft else palette.ink.copy(alpha = if (palette.isDark) 0.09f else 0.05f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = displayMessage,
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = if (isWarn) palette.amber else palette.ink2,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BtSheetHeader(
    palette: OrbitPalette,
    onRefresh: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = ai.sol.next.i18n.SolLabels.show("蓝牙耳机中心"),
            style = SolType.LargeTitle.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
            color = palette.ink,
            maxLines = 1,
        )

        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f))
                .clickable(role = Role.Button, onClick = onRefresh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SolIcons.Refresh,
                contentDescription = ai.sol.next.i18n.SolLabels.show("刷新蓝牙状态"),
                tint = palette.ink2,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun HeroEarbudsCard(
    palette: OrbitPalette,
    btState: BtHeadsetState,
    onRequestBluetoothPermission: () -> Unit,
) {
    val active = btState.activeDevice
    val codec = btState.codecProfile
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val isHiRes = codec?.isHiResCodec == true

    val capsuleText = when {
        codec != null && isHiRes -> "Hi-Res · ${codec.toSummary()}"
        btState.codecSummary.isNotBlank() -> btState.codecSummary
        active != null -> "系统协商中"
        else -> "未连接"
    }
    val capsuleBg = when {
        isHiRes -> palette.amberSoft
        active != null -> palette.blueContainer
        else -> palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f)
    }
    val capsuleFg = when {
        isHiRes -> palette.amber
        active != null -> palette.onBlueContainer
        else -> palette.ink3
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = active?.name ?: "未连接蓝牙耳机",
                        style = SolType.Title.copy(
                            fontSize = 20.sp,
                            lineHeight = 25.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    // Single Crisp Codec Capsule
                    Surface(
                        shape = SolShapes.Pill,
                        color = capsuleBg,
                    ) {
                        Text(
                            text = capsuleText,
                            style = SolType.Caption.copy(
                                fontSize = 12.5.sp,
                                fontWeight = if (isHiRes) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = capsuleFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        )
                    }

                    val secondaryLine = when {
                        active != null && btState.estimatedRemainingMin >= 0 ->
                            SolBluetoothHeadsetEngine.formatRemainingListeningTime(btState.estimatedRemainingMin)
                        active != null && codec?.channelModeLabel?.isNotBlank() == true ->
                            "${active.deviceKindLabel} · ${codec.channelModeLabel}"
                        active != null ->
                            "${active.deviceKindLabel} · ${btState.audioRouteLabel}"
                        else ->
                            "戴上并连接耳机后，自动同步电量与高清编码"
                    }
                    Text(
                        text = secondaryLine,
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = palette.ink3,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Right: Sculpted Battery Arc (when real battery is known) or Calm Minimalist Earbuds Glyph
                if (active != null && active.batteryPercent in 0..100) {
                    EarbudsBatteryArc(
                        percent = active.batteryPercent,
                        palette = palette,
                    )
                } else {
                    EarbudsMinimalGlyph(
                        connected = active != null,
                        palette = palette,
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !btState.permissionGranted) {
                HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("授权读取耳机名称、编码与实时电量"),
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink2,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                    )
                    TextButton(
                        onClick = onRequestBluetoothPermission,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("去授权"),
                            style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.blue,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EarbudsBatteryArc(
    percent: Int,
    palette: OrbitPalette,
) {
    val clamped = percent.coerceIn(0, 100)
    val arcColor = when {
        clamped >= 40 -> palette.green
        clamped >= 20 -> palette.amber
        else -> palette.red
    }
    val animatedFrac by animateFloatAsState(
        targetValue = clamped / 100f,
        animationSpec = tween(durationMillis = 500),
        label = "bt_hero_battery_arc",
    )

    Box(
        modifier = Modifier.size(80.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(78.dp)) {
            val strokePx = 7.dp.toPx()
            val inset = strokePx / 2f + 1.dp.toPx()
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.07f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            drawArc(
                color = arcColor,
                startAngle = -90f,
                sweepAngle = (animatedFrac * 360f).coerceIn(3f, 360f),
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
        Text(
            text = "$clamped%",
            style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.Medium),
            color = palette.ink,
            maxLines = 1,
        )
    }
}

@Composable
private fun EarbudsMinimalGlyph(
    connected: Boolean,
    palette: OrbitPalette,
) {
    val glyphColor = if (connected) palette.blue else palette.ink3
    val bgColor = if (connected) palette.blueContainer.copy(alpha = 0.65f) else palette.ink.copy(alpha = 0.05f)
    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(34.dp)) {
            val stroke = 2.2.dp.toPx()
            val w = size.width
            val h = size.height
            // Clean minimalist headphone arch + earcups
            drawArc(
                color = glyphColor,
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(w * 0.14f, h * 0.14f),
                size = Size(w * 0.72f, h * 0.72f),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            drawRoundRect(
                color = glyphColor,
                topLeft = Offset(w * 0.09f, h * 0.50f),
                size = Size(w * 0.20f, h * 0.34f),
                cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
            )
            drawRoundRect(
                color = glyphColor,
                topLeft = Offset(w * 0.71f, h * 0.50f),
                size = Size(w * 0.20f, h * 0.34f),
                cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
            )
        }
    }
}

@Composable
private fun BtSegmentedTabs(
    tabs: List<String>,
    selectedIndex: Int,
    palette: OrbitPalette,
    onSelect: (Int) -> Unit,
) {
    val trackColor = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(trackColor)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        tabs.forEachIndexed { idx, title ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (selected) palette.surface else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(idx) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title,
                    style = SolType.Body.copy(
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) palette.ink else palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ==================== Tab 1: 声学调音 ====================

@Composable
private fun AcousticTuningTab(
    palette: OrbitPalette,
    btState: BtHeadsetState,
    onSelectPreset: (BtEqPreset) -> Unit,
    onBandDbChange: (Int, Int) -> Unit,
    onBassBoostChange: (Int) -> Unit,
    onStereoBalanceChange: (Float) -> Unit,
    onTestStereoBalance: () -> Unit,
    onMediaVolumeChange: (Int) -> Unit,
    onVoiceVolumeChange: (Int) -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val trackColor = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Card 1: 5-Band Visual Vertical EQ + Preset Strip + Bass Boost
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("五段声学均衡"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = if (btState.eqAvailable) {
                                "系统全局 AudioFX 均衡器已接管"
                            } else {
                                "当前系统限制全局硬件 EQ（仅记录偏好，未写入蓝牙硬件）"
                            },
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink3,
                        )
                    }
                    TextButton(
                        onClick = { onSelectPreset(BtEqPreset.FLAT) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("还原原声"),
                            style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                        )
                    }
                }

                // Single-row calm preset strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BtEqPreset.entries.forEach { preset ->
                        val isMatch = btState.eqPreset == preset &&
                            btState.eqBandLevelsDb == preset.bandGainsDb &&
                            btState.bassBoostStrength == preset.bassBoostStrength
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isMatch) palette.blueContainer else trackColor)
                                .clickable(role = Role.RadioButton) { onSelectPreset(preset) }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = preset.labelZh,
                                style = SolType.Caption.copy(
                                    fontSize = 13.sp,
                                    fontWeight = if (isMatch) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (isMatch) palette.onBlueContainer else palette.ink2,
                                maxLines = 1,
                            )
                        }
                    }
                }

                // 5-Band Vertical Visual EQ Faders
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    EQ_BAND_SHORT_LABELS.forEachIndexed { idx, freqLabel ->
                        val db = btState.eqBandLevelsDb.getOrElse(idx) { 0 }.coerceIn(-6, 6)
                        VerticalEqBandFader(
                            freqLabel = freqLabel,
                            db = db,
                            palette = palette,
                            modifier = Modifier.weight(1f),
                            onDbChange = { nextDb -> onBandDbChange(idx, nextDb) },
                        )
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)

                // Bass Boost
                val bassPct = (btState.bassBoostStrength / 10f).roundToInt().coerceIn(0, 100)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("重低音增强"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                        )
                        Text(
                            text = "$bassPct%",
                            style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                            color = if (bassPct > 0) palette.blue else palette.ink3,
                        )
                    }
                    Slider(
                        value = btState.bassBoostStrength.toFloat(),
                        onValueChange = { onBassBoostChange(it.roundToInt()) },
                        valueRange = 0f..1000f,
                        colors = SliderDefaults.colors(
                            thumbColor = palette.blue,
                            activeTrackColor = palette.blue,
                            inactiveTrackColor = trackColor,
                        ),
                    )
                }
            }
        }

        // Card 2: Tactile L/R Stereo Balance (0.5 dB precision across ±6.0 dB)
        val bal = btState.stereoBalance.coerceIn(-1f, 1f)
        val balLabel = SolBluetoothHeadsetEngine.formatStereoBalanceDb(bal)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("左右耳试听声道平衡"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = "$balLabel · 仅作用于本页试听与校准音（系统全局平衡请至无障碍设置）",
                            style = SolType.Caption.copy(fontSize = 12.5.sp),
                            color = if (bal == 0f) palette.ink3 else palette.blue,
                        )
                    }
                    if (bal != 0f) {
                        TextButton(
                            onClick = { onStereoBalanceChange(0f) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("归中"),
                                style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                color = palette.blue,
                            )
                        }
                    }
                }

                Slider(
                    value = bal,
                    onValueChange = { raw ->
                        // Crisp 0.5 dB step alignment across ±6.0 dB (24 steps)
                        val snapped = (raw * 12f).roundToInt() / 12f
                        onStereoBalanceChange(snapped)
                    },
                    valueRange = -1f..1f,
                    steps = 23,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.blue,
                        activeTrackColor = palette.blue,
                        inactiveTrackColor = trackColor,
                        activeTickColor = Color.Transparent,
                        inactiveTickColor = Color.Transparent,
                    ),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("左"),
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            fontWeight = if (bal < 0f) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (bal < 0f) palette.blue else palette.ink3,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("左 ↔ 平衡 ↔ 右"),
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            fontWeight = if (bal == 0f) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = if (bal == 0f) palette.ink2 else palette.ink3,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("右"),
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            fontWeight = if (bal > 0f) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (bal > 0f) palette.blue else palette.ink3,
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(trackColor)
                        .clickable(role = Role.Button, onClick = onTestStereoBalance)
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("试听当前立体声平衡"),
                        style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                }
            }
        }

        // Card 3: Grouped Media & Voice Volume
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                VolumeSliderRow(
                    title = "媒体音量",
                    percent = btState.mediaVolumePercent,
                    accent = palette.blue,
                    trackColor = trackColor,
                    palette = palette,
                    onChange = onMediaVolumeChange,
                )
                HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
                VolumeSliderRow(
                    title = "通话与语音音量",
                    percent = btState.voiceVolumePercent,
                    accent = palette.green,
                    trackColor = trackColor,
                    palette = palette,
                    onChange = onVoiceVolumeChange,
                )
            }
        }
    }
}

@Composable
private fun VerticalEqBandFader(
    freqLabel: String,
    db: Int,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    onDbChange: (Int) -> Unit,
) {
    val latestDb by rememberUpdatedState(db)
    val latestOnDbChange by rememberUpdatedState(onDbChange)
    var trackHeightPx by remember { mutableIntStateOf(1) }

    val dbText = when {
        db > 0 -> "+$db"
        else -> "$db"
    }
    val railColor = palette.ink.copy(alpha = if (palette.isDark) 0.14f else 0.09f)
    val tickColor = palette.ink.copy(alpha = 0.22f)

    fun mapYToDb(yPx: Float): Int {
        val h = trackHeightPx.coerceAtLeast(1).toFloat()
        val pad = h * 0.08f
        val usable = (h - pad * 2f).coerceAtLeast(1f)
        val frac = ((yPx - pad) / usable).coerceIn(0f, 1f)
        return (6f - frac * 12f).roundToInt().coerceIn(-6, 6)
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = dbText,
            style = SolType.Caption.copy(
                fontSize = 12.5.sp,
                fontWeight = if (db != 0) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (db != 0) palette.blue else palette.ink3,
            maxLines = 1,
        )

        Box(
            modifier = Modifier
                .width(44.dp)
                .height(140.dp)
                .onSizeChanged { trackHeightPx = it.height }
                .pointerInput(freqLabel) {
                    detectTapGestures { offset ->
                        val next = mapYToDb(offset.y)
                        if (next != latestDb) latestOnDbChange(next)
                    }
                }
                .pointerInput(freqLabel) {
                    detectVerticalDragGestures { change, _ ->
                        change.consume()
                        val next = mapYToDb(change.position.y)
                        if (next != latestDb) latestOnDbChange(next)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .width(44.dp)
                    .height(140.dp),
            ) {
                val cx = size.width / 2f
                val padV = size.height * 0.08f
                val usableH = size.height - padV * 2f
                val railW = 5.dp.toPx()
                val midY = padV + usableH / 2f
                val norm = (6f - db.toFloat()) / 12f
                val thumbY = padV + usableH * norm

                // Vertical rail track
                drawRoundRect(
                    color = railColor,
                    topLeft = Offset(cx - railW / 2f, padV),
                    size = Size(railW, usableH),
                    cornerRadius = CornerRadius(railW / 2f, railW / 2f),
                )

                // Subtle 0 dB center notch
                drawLine(
                    color = tickColor,
                    start = Offset(cx - 7.dp.toPx(), midY),
                    end = Offset(cx + 7.dp.toPx(), midY),
                    strokeWidth = 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                // Active gain fill from 0 dB center to thumb
                if (db != 0) {
                    val topY = minOf(midY, thumbY)
                    val fillH = abs(thumbY - midY)
                    drawRoundRect(
                        color = palette.blue,
                        topLeft = Offset(cx - railW / 2f, topY),
                        size = Size(railW, fillH),
                        cornerRadius = CornerRadius(railW / 2f, railW / 2f),
                    )
                }

                // Crisp thumb
                val thumbR = 9.dp.toPx()
                drawCircle(
                    color = palette.surface,
                    radius = thumbR,
                    center = Offset(cx, thumbY),
                )
                drawCircle(
                    color = if (db != 0) palette.blue else palette.ink2,
                    radius = thumbR,
                    center = Offset(cx, thumbY),
                    style = Stroke(width = 2.2.dp.toPx()),
                )
            }
        }

        Text(
            text = freqLabel,
            style = SolType.Caption.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = palette.ink2,
            maxLines = 1,
        )
    }
}

@Composable
private fun VolumeSliderRow(
    title: String,
    percent: Int,
    accent: Color,
    trackColor: Color,
    palette: OrbitPalette,
    onChange: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
            )
            Text(
                text = "$percent%",
                style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink2,
            )
        }
        Slider(
            value = percent.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = 0f..100f,
            colors = SliderDefaults.colors(
                thumbColor = accent,
                activeTrackColor = accent,
                inactiveTrackColor = trackColor,
            ),
        )
    }
}

// ==================== Tab 2: 耳麦与同步 ====================

@Composable
private fun MicAndSyncTab(
    palette: OrbitPalette,
    btState: BtHeadsetState,
    rtCfg: SolRealtimeVoiceConfig,
    wakeRunning: Boolean,
    headsetBroadcastEnabled: Boolean,
    onToggleMicTest: () -> Unit,
    onToggleSyncPulse: () -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onToggleHeadsetBroadcast: (Boolean) -> Unit,
    onStartVoiceChat: () -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val trackColor = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f)
    val animatedMicLevel by animateFloatAsState(
        targetValue = btState.micTestLevel.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 75),
        label = "bt_mic_waveform_level",
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Card 1: Clean Live Mic Waveform Meter
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("耳机麦克风拾音"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        val micSub = when {
                            btState.micTestRunning && btState.micTestSourceLabel.isNotBlank() ->
                                "正在拾音 · ${btState.micTestSourceLabel}"
                            btState.hasBtMicInput ->
                                "蓝牙耳机麦克风已就绪"
                            else ->
                                "当前通道 · ${btState.audioRouteLabel}"
                        }
                        Text(
                            text = micSub,
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = if (btState.hasBtMicInput) palette.green else palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Button(
                        onClick = onToggleMicTest,
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (btState.micTestRunning) palette.red else palette.blue,
                            contentColor = Color.White,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = if (btState.micTestRunning) "停止" else "开始测试",
                            style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                        )
                    }
                }

                LiveMicWaveformCanvas(
                    level = animatedMicLevel,
                    running = btState.micTestRunning,
                    palette = palette,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (btState.micTestRunning) "正在聆听收音波形（4 秒后自动结束）" else "轻点开始测试并自然说一句话",
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink3,
                    )
                    if (btState.micTestRunning) {
                        Text(
                            text = "${(animatedMicLevel * 100f).roundToInt()}%",
                            style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.green,
                        )
                    }
                }
            }
        }

        // Card 2: Spacious 1 Hz Audio-Visual Sync Calibration Pulse Ring
        AudioSyncPulseCard(
            palette = palette,
            running = btState.syncPulseRunning,
            beatCount = btState.syncPulseBeatCount,
            onToggle = onToggleSyncPulse,
        )

        // Card 3: Quiet Hands-Free Voice Wake & Broadcast Grouped Rows
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 62.dp)
                        .padding(vertical = 10.dp),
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
                            text = ai.sol.next.i18n.SolLabels.show("耳机语音唤醒"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                        )
                        Text(
                            text = if (wakeRunning) "喊「${rtCfg.wakePhrase}」即可免提激活" else "离线低功耗待命，戴耳机轻声呼唤",
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = if (wakeRunning) palette.green else palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = rtCfg.wakeWordEnabled,
                        onCheckedChange = onToggleWakeWord,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onBlue,
                            checkedTrackColor = palette.blue,
                            uncheckedThumbColor = palette.ink3,
                            uncheckedTrackColor = trackColor,
                            uncheckedBorderColor = Color.Transparent,
                        ),
                    )
                }

                HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 62.dp)
                        .padding(vertical = 10.dp),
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
                            text = ai.sol.next.i18n.SolLabels.show("仅戴耳机时自动语音播报"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("外放保持静音，戴上耳机自动贴耳播报结果"),
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = headsetBroadcastEnabled,
                        onCheckedChange = onToggleHeadsetBroadcast,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = palette.onBlue,
                            checkedTrackColor = palette.blue,
                            uncheckedThumbColor = palette.ink3,
                            uncheckedTrackColor = trackColor,
                            uncheckedBorderColor = Color.Transparent,
                        ),
                    )
                }

                HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 54.dp)
                        .clickable(role = Role.Button, onClick = onStartVoiceChat)
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("进入耳机实时语音对话"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                    )
                    Icon(
                        imageVector = SolIcons.Chevron,
                        contentDescription = null,
                        tint = palette.ink3,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveMicWaveformCanvas(
    level: Float,
    running: Boolean,
    palette: OrbitPalette,
) {
    val barCount = 25
    val idleColor = palette.ink.copy(alpha = if (palette.isDark) 0.14f else 0.10f)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(68.dp),
    ) {
        val gap = 5.dp.toPx()
        val barW = ((size.width - gap * (barCount - 1)) / barCount.toFloat()).coerceIn(3.dp.toPx(), 8.dp.toPx())
        val totalW = barW * barCount + gap * (barCount - 1)
        val startX = (size.width - totalW) / 2f
        val midY = size.height / 2f
        val maxBarH = size.height * 0.90f
        val minBarH = 6.dp.toPx()
        val centerIdx = (barCount - 1) / 2f
        val radius = CornerRadius(barW / 2f, barW / 2f)

        for (i in 0 until barCount) {
            val normDist = (i - centerIdx) / centerIdx
            val envelope = exp(-normDist * normDist * 2.1).toFloat()
            val harmonic = 0.72f + 0.28f * abs(sin(i * 1.15f + level * 14f))
            val amplitude = if (running) (level * envelope * harmonic).coerceIn(0f, 1f) else 0f
            val barH = if (running) (minBarH + (maxBarH - minBarH) * amplitude) else minBarH
            val barColor = when {
                !running || amplitude < 0.05f -> idleColor
                amplitude >= 0.76f -> palette.amber
                else -> palette.green
            }
            val x = startX + i * (barW + gap)
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, midY - barH / 2f),
                size = Size(barW, barH),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun AudioSyncPulseCard(
    palette: OrbitPalette,
    running: Boolean,
    beatCount: Int,
    onToggle: () -> Unit,
) {
    val flashAnim = remember { Animatable(0f) }

    LaunchedEffect(running, beatCount) {
        if (running && beatCount > 0) {
            flashAnim.snapTo(1f)
            flashAnim.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 320),
            )
        } else if (!running) {
            flashAnim.snapTo(0f)
        }
    }

    val flash = flashAnim.value

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("音画同步校准"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("1 Hz 节拍脉冲"),
                    style = SolType.Caption.copy(fontSize = 13.sp),
                    color = palette.ink3,
                )
            }

            // Spacious 112.dp Centered Visual Pulse Ring
            Box(
                modifier = Modifier.size(112.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(110.dp)) {
                    val c = center
                    val maxR = size.minDimension / 2f
                    drawCircle(
                        color = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.07f),
                        radius = maxR * 0.88f,
                        center = c,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                    if (flash > 0.01f) {
                        val rippleRadius = maxR * (0.42f + 0.54f * (1f - flash))
                        drawCircle(
                            color = palette.blue.copy(alpha = flash * 0.72f),
                            radius = rippleRadius,
                            center = c,
                            style = Stroke(width = (4f * flash + 1.2f).dp.toPx()),
                        )
                        drawCircle(
                            color = palette.blue.copy(alpha = flash * 0.24f),
                            radius = maxR * 0.68f,
                            center = c,
                        )
                    }
                    drawCircle(
                        color = if (running) {
                            palette.blue.copy(alpha = 0.72f + 0.28f * flash)
                        } else {
                            palette.ink.copy(alpha = 0.14f)
                        },
                        radius = maxR * (0.28f + 0.10f * flash),
                        center = c,
                    )
                }

                if (running && beatCount > 0) {
                    Text(
                        text = beatCount.toString(),
                        style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                }
            }

            Text(
                text = if (running) {
                    "第 $beatCount / 12 拍 · 对比闪环与耳机节拍声是否同步"
                } else {
                    "每秒同步发出节拍音与闪环，直观判断蓝牙音画延迟"
                },
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = if (running) palette.blue else palette.ink3,
                textAlign = TextAlign.Center,
            )

            Button(
                onClick = onToggle,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) palette.red else palette.blueContainer,
                    contentColor = if (running) Color.White else palette.onBlueContainer,
                ),
            ) {
                Text(
                    text = if (running) "停止校准脉冲" else "启动 1 Hz 校准脉冲",
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }
        }
    }
}

// ==================== Tab 3: 设备与寻物 ====================

@Composable
private fun DevicesAndFinderTab(
    palette: OrbitPalette,
    btState: BtHeadsetState,
    onToggleFinder: () -> Unit,
    onPlayChannel: (String) -> Unit,
    onOpenBluetoothSettings: () -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val tileBg = palette.ink.copy(alpha = if (palette.isDark) 0.09f else 0.05f)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Card 1: Large Calm Find-My-Earbuds Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = if (btState.finderTonePlaying) palette.redSoft else palette.surface,
            border = BorderStroke(
                width = 0.5.dp,
                color = if (btState.finderTonePlaying) palette.red.copy(alpha = 0.45f) else palette.ink.copy(alpha = 0.06f),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("播放找耳机提示音"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("发出清晰双频脉冲音（12 秒后自动停止），播放前请先取下佩戴中的耳机"),
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = palette.ink3,
                    )
                }

                Button(
                    onClick = onToggleFinder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (btState.finderTonePlaying) palette.red else palette.blue,
                        contentColor = Color.White,
                    ),
                ) {
                    Text(
                        text = if (btState.finderTonePlaying) "停止提示音" else "播放找耳机提示音",
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                    )
                }
            }
        }

        // Card 2: Calm Left / Right Channel Test Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("左右耳通道测试"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("轻点播放柔和和弦，快速确认左右耳佩戴与立体声分离正常"),
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = palette.ink3,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ChannelTile(
                        symbol = "L",
                        label = "左耳",
                        tileBg = tileBg,
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        onClick = { onPlayChannel("left") },
                    )
                    ChannelTile(
                        symbol = "L · R",
                        label = "双耳",
                        tileBg = tileBg,
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        onClick = { onPlayChannel("both") },
                    )
                    ChannelTile(
                        symbol = "R",
                        label = "右耳",
                        tileBg = tileBg,
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        onClick = { onPlayChannel("right") },
                    )
                }
            }
        }

        // Card 3: Paired Devices Clean Grouped List
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = palette.surface,
            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("已配对设备"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    TextButton(
                        onClick = onOpenBluetoothSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("系统蓝牙"),
                            style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                        )
                    }
                }

                if (btState.pairedAudioDevices.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (!btState.bluetoothEnabled) {
                                "手机蓝牙当前未开启"
                            } else {
                                "暂未发现已配对的蓝牙音频设备"
                            },
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink3,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = onOpenBluetoothSettings) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("前往系统蓝牙连接"),
                                style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.blue,
                            )
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.height(4.dp))
                    btState.pairedAudioDevices.forEachIndexed { idx, dev ->
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
                        }
                        PairedDeviceCleanRow(
                            device = dev,
                            palette = palette,
                            onClick = onOpenBluetoothSettings,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelTile(
    symbol: String,
    label: String,
    tileBg: Color,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .height(68.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(tileBg)
            .clickable(role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = symbol,
            style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink,
            maxLines = 1,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = SolType.Caption.copy(fontSize = 12.5.sp),
            color = palette.ink3,
            maxLines = 1,
        )
    }
}

@Composable
private fun PairedDeviceCleanRow(
    device: BtHeadsetDevice,
    palette: OrbitPalette,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (device.connected) palette.green else palette.ink.copy(alpha = 0.22f)),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = device.name,
                style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(device.deviceKindLabel)
                if (device.batteryPercent in 0..100) {
                    append(" · 电量 ${device.batteryPercent}%")
                }
            }
            Text(
                text = meta,
                style = SolType.Caption.copy(fontSize = 13.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (device.connected) "已连接" else "未连接",
                style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = if (device.connected) palette.green else palette.ink3,
                maxLines = 1,
            )
            Icon(
                imageVector = SolIcons.Chevron,
                contentDescription = null,
                tint = palette.ink3,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}
