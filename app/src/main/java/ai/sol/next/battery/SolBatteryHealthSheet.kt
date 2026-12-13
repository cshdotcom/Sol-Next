/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Built-In Battery Health Diagnostic & Longevity Care)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.battery

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolType
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

private val BATTERY_SHEET_TABS = listOf("实时遥测", "健康与保护")

private val CHARGE_LIMIT_SEGMENTS = listOf(
    0 to "关闭",
    80 to "80%",
    85 to "85%",
    90 to "90%",
)

private val DESIGN_CAPACITY_PRESETS = listOf(
    0 to "自动",
    4_500 to "4500",
    5_000 to "5000",
    5_500 to "5500",
    6_000 to "6000",
)

/**
 * Sol Next Built-In Battery Health Diagnostic & Longevity Care Sheet.
 *
 * Calm, spacious iOS Battery / Tesla Energy presentation adapting cleanly across all
 * 12 Sol Next themes × 4 visual styles via [rememberOrbitPalette].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolBatteryHealthSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onAskSolAi: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val palette = rememberOrbitPalette(isDark)
    val engine = remember(app) { SolBatteryHealthEngine.get(app) }
    val snap by engine.state.collectAsState()
    val customDesignMah by engine.designCapacityOverrideMah.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    DisposableEffect(engine) {
        // High-frequency 2s telemetry while sheet is visible; on dispose, downgrades to
        // application-scoped background monitoring (keeps charge-limit, >=42°C overheat
        // alerts, and 30-day peak trend recording active!).
        engine.startLivePolling(2_000L)
        onDispose {
            engine.stopLivePolling()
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 1. Clean Header: Title + Quiet Live Phase Status
            BatterySheetHeader(
                snap = snap,
                palette = palette,
            )

            // 2. Hero Centerpiece Card: 128.dp Battery Arc + 3-Column Metric Strip
            BatteryHeroCenterpieceCard(
                snap = snap,
                palette = palette,
            )

            // 3. Clean 2-Tab Segmented Switcher
            BatterySegmentedTabs(
                tabs = BATTERY_SHEET_TABS,
                selectedIndex = selectedTab,
                palette = palette,
                onSelect = { selectedTab = it },
            )

            // 4. Tab Content
            if (selectedTab == 0) {
                LiveTelemetryTab(
                    snap = snap,
                    palette = palette,
                )
            } else {
                HealthAndProtectionTab(
                    snap = snap,
                    customDesignMah = customDesignMah,
                    palette = palette,
                    onSelectChargeLimit = { pct -> engine.setChargeLimitReminder(pct) },
                    onToggleOverheatAlert = { enabled -> engine.setOverheatAlertEnabled(enabled) },
                    onSelectDesignCapacity = { mah -> engine.setDesignCapacityOverride(mah) },
                    onAskSolAi = {
                        onAskSolAi(buildSolAiCarePrompt(snap))
                        onDismiss()
                    },
                    onOpenSystemBattery = { engine.openSystemBatteryUsage(context) },
                )
            }
        }
    }
}

@Composable
private fun BatterySheetHeader(
    snap: BatteryHealthSnapshot,
    palette: OrbitPalette,
) {
    val shortPhase = formatQuietPhaseLabel(snap)
    val phaseColor = when {
        snap.isFull -> palette.green
        snap.chargingPhaseLabel.contains("CV") -> palette.amber
        snap.isCharging -> palette.green
        snap.temperatureC >= 42.0f -> palette.red
        else -> palette.ink2
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = ai.sol.next.i18n.SolLabels.show("电池健康"),
            style = SolType.LargeTitle.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
            color = palette.ink,
            maxLines = 1,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(phaseColor),
            )
            Text(
                text = shortPhase,
                style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = phaseColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BatteryHeroCenterpieceCard(
    snap: BatteryHealthSnapshot,
    palette: OrbitPalette,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val arcColor = when {
        snap.temperatureC >= 42.0f -> palette.red
        snap.isCharging || snap.isFull -> palette.green
        snap.levelPercent <= 15 -> palette.red
        snap.levelPercent <= 25 -> palette.amber
        else -> palette.green
    }
    val animatedLevel by animateFloatAsState(
        targetValue = (snap.levelPercent.coerceIn(0, 100) / 100f),
        animationSpec = tween(durationMillis = 550),
        label = "battery_hero_arc_level",
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.06f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Sculpted 128.dp Circular Battery Arc
            Box(
                modifier = Modifier.size(128.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(128.dp)) {
                    val strokePx = 9.5.dp.toPx()
                    val inset = strokePx / 2f + 2.dp.toPx()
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

                    val sweep = (animatedLevel * 360f).coerceIn(3f, 360f)
                    drawArc(
                        color = arcColor,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "${snap.levelPercent}%",
                        style = SolType.Display.copy(
                            fontSize = 36.sp,
                            lineHeight = 40.sp,
                            fontWeight = FontWeight.Light,
                        ),
                        color = palette.ink,
                        maxLines = 1,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${snap.healthScore} 分 · ${snap.healthGrade.substringBefore(" ")}",
                        style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Normal),
                        color = palette.ink3,
                        maxLines = 1,
                    )
                }
            }

            if (snap.etaLabel.isNotBlank()) {
                Text(
                    text = snap.etaLabel,
                    style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Normal),
                    color = palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)

            // Clean 3-Column Metric Strip: Power · Temperature · Kalman R_int
            val powerSign = if (snap.powerWatts > 0f) "+" else ""
            val powerText = if (snap.currentMa != 0) "${powerSign}${formatOneDec(snap.powerWatts)} W" else "0.0 W"
            val powerTint = if (snap.isCharging) palette.green else palette.ink

            val tempText = if (snap.temperatureC > 0f) "${formatOneDec(snap.temperatureC)} °C" else "-- °C"
            val tempTint = when {
                snap.temperatureC >= 42.0f -> palette.red
                snap.temperatureC >= 38.0f -> palette.amber
                else -> palette.ink
            }

            val irText = if (snap.internalResistanceMohm > 0) "${snap.internalResistanceMohm} mΩ" else "-- mΩ"
            val irTint = when {
                snap.internalResistanceMohm <= 0 -> palette.ink3
                snap.internalResistanceMohm >= 220 -> palette.red
                snap.internalResistanceMohm > 120 -> palette.amber
                else -> palette.ink
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeroMetricCell(
                    value = powerText,
                    label = "实时功率",
                    valueColor = powerTint,
                    labelColor = palette.ink3,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .height(34.dp)
                        .background(hairlineColor),
                )
                HeroMetricCell(
                    value = tempText,
                    label = "电池温度",
                    valueColor = tempTint,
                    labelColor = palette.ink3,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .height(34.dp)
                        .background(hairlineColor),
                )
                HeroMetricCell(
                    value = irText,
                    label = "卡尔曼内阻",
                    valueColor = irTint,
                    labelColor = palette.ink3,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HeroMetricCell(
    value: String,
    label: String,
    valueColor: Color,
    labelColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = value,
            style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = label,
            style = SolType.Caption.copy(fontSize = 12.5.sp),
            color = labelColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun BatterySegmentedTabs(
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
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) palette.ink else palette.ink2,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LiveTelemetryTab(
    snap: BatteryHealthSnapshot,
    palette: OrbitPalette,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Card 1: Spacious Bezier Power Sparkline Card
        LivePowerSparklineCard(
            history = snap.history,
            isCharging = snap.isCharging,
            sessionPeakWatts = snap.sessionPeakWatts,
            palette = palette,
        )

        // Card 2: Grouped Hardware Telemetry Rows
        GroupedTelemetryRowsCard(
            snap = snap,
            palette = palette,
        )
    }
}

@Composable
private fun LivePowerSparklineCard(
    history: List<BatteryTelemetrySample>,
    isCharging: Boolean,
    sessionPeakWatts: Float,
    palette: OrbitPalette,
) {
    val lineColor = if (isCharging) palette.green else palette.blue
    val hairlineColor = palette.ink.copy(alpha = 0.08f)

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("实时功率波动"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = if (sessionPeakWatts >= 0.1f) "峰值 ${formatOneDec(sessionPeakWatts)} W" else "每 2 秒采样",
                    style = SolType.Caption.copy(fontSize = 13.sp),
                    color = palette.ink3,
                )
            }

            if (history.size < 2) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(124.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("正在采集实时功耗采样，数秒后自动绘制曲线"),
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink3,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                val powerPoints = history.map { abs(it.powerWatts) }
                val rawMin = powerPoints.minOrNull() ?: 0f
                val rawMax = powerPoints.maxOrNull() ?: 0f
                val axisMin = max(0f, rawMin * 0.85f)
                val axisMax = max(rawMax * 1.15f, axisMin + 2.0f)
                val span = (axisMax - axisMin).coerceAtLeast(0.5f)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "最高 ${formatOneDec(rawMax)} W",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                    Text(
                        text = "最低 ${formatOneDec(rawMin)} W",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                }

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(128.dp),
                ) {
                    val padH = 4.dp.toPx()
                    val padV = 10.dp.toPx()
                    val w = (size.width - padH * 2f).coerceAtLeast(1f)
                    val h = (size.height - padV * 2f).coerceAtLeast(1f)

                    // Subtle top, middle, and baseline hairlines
                    for (i in 0..2) {
                        val y = padV + h * (i / 2f)
                        drawLine(
                            color = hairlineColor,
                            start = Offset(padH, y),
                            end = Offset(padH + w, y),
                            strokeWidth = 0.5.dp.toPx(),
                        )
                    }

                    val stepX = w / (powerPoints.size - 1).coerceAtLeast(1)
                    val coords = powerPoints.mapIndexed { idx, value ->
                        val x = padH + idx * stepX
                        val norm = ((value - axisMin) / span).coerceIn(0f, 1f)
                        val y = padV + h * (1f - norm)
                        Offset(x, y)
                    }

                    // Smooth cubic Bezier path + soft gradient fill
                    val strokePath = Path()
                    val fillPath = Path()
                    strokePath.moveTo(coords.first().x, coords.first().y)
                    fillPath.moveTo(coords.first().x, padV + h)
                    fillPath.lineTo(coords.first().x, coords.first().y)

                    for (i in 1 until coords.size) {
                        val prev = coords[i - 1]
                        val curr = coords[i]
                        val ctrlX = (prev.x + curr.x) * 0.5f
                        strokePath.cubicTo(ctrlX, prev.y, ctrlX, curr.y, curr.x, curr.y)
                        fillPath.cubicTo(ctrlX, prev.y, ctrlX, curr.y, curr.x, curr.y)
                    }

                    val lastPt = coords.last()
                    fillPath.lineTo(lastPt.x, padV + h)
                    fillPath.close()

                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                lineColor.copy(alpha = 0.22f),
                                lineColor.copy(alpha = 0.0f),
                            ),
                            startY = padV,
                            endY = padV + h,
                        ),
                    )
                    drawPath(
                        path = strokePath,
                        color = lineColor,
                        style = Stroke(
                            width = 2.4.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                    drawCircle(
                        color = lineColor.copy(alpha = 0.22f),
                        radius = 7.dp.toPx(),
                        center = lastPt,
                    )
                    drawCircle(
                        color = lineColor,
                        radius = 3.5.dp.toPx(),
                        center = lastPt,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "近 ${history.size} 次硬件采样",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                    val curTemp = history.lastOrNull()?.temperatureC ?: 0f
                    if (curTemp > 0f) {
                        Text(
                            text = "实时温度 ${formatOneDec(curTemp)} °C",
                            style = SolType.Caption.copy(fontSize = 12.5.sp),
                            color = palette.ink3,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupedTelemetryRowsCard(
    snap: BatteryHealthSnapshot,
    palette: OrbitPalette,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val curSign = if (snap.currentMa > 0) "+" else ""
    val avgSign = if (snap.averageCurrentMa > 0) "+" else ""

    val voltageVal = if (snap.voltageMv > 0) "${formatTwoDec(snap.voltageMv / 1000f)} V" else "-- V"
    val voltageSub = if (snap.voltageMv > 0) "${snap.voltageMv} mV · ${snap.pluggedLabel}" else snap.pluggedLabel

    val currentVal = "${curSign}${snap.currentMa} mA"
    val currentSub = "均值 ${avgSign}${snap.averageCurrentMa} mA"

    val jouleVal = if (snap.jouleLossMw >= 0) "${snap.jouleLossMw} mW" else "待观测"
    val jouleSub = if (snap.internalResistanceMohm > 0) {
        "卡尔曼内阻置信度 ${snap.resistanceConfidencePct}% · 电芯欧姆发热"
    } else {
        "等待电流跃变 ≥250 mA 自动校准内阻"
    }
    val jouleColor = when {
        snap.jouleLossMw < 0 -> palette.ink3
        snap.jouleLossMw >= 1_200 -> palette.amber
        else -> palette.ink
    }

    val phaseVal = formatQuietPhaseLabel(snap)
    val phaseSub = "${snap.chargeSpeedTier} · 电芯 ${snap.technology}"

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
            TelemetryKeyValueRow(
                title = "电池电压",
                subtitle = voltageSub,
                value = voltageVal,
                valueColor = palette.ink,
                palette = palette,
            )
            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
            TelemetryKeyValueRow(
                title = "实时电流",
                subtitle = currentSub,
                value = currentVal,
                valueColor = if (snap.isCharging) palette.green else palette.ink,
                palette = palette,
            )
            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
            TelemetryKeyValueRow(
                title = "焦耳内阻热耗",
                subtitle = jouleSub,
                value = jouleVal,
                valueColor = jouleColor,
                palette = palette,
            )
            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)
            TelemetryKeyValueRow(
                title = "充电阶段",
                subtitle = phaseSub,
                value = phaseVal,
                valueColor = palette.ink,
                palette = palette,
            )
        }
    }
}

@Composable
private fun TelemetryKeyValueRow(
    title: String,
    subtitle: String,
    value: String,
    valueColor: Color,
    palette: OrbitPalette,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 62.dp)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
                maxLines = 1,
            )
            Text(
                text = subtitle,
                style = SolType.Caption.copy(fontSize = 13.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = value,
            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            color = valueColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun HealthAndProtectionTab(
    snap: BatteryHealthSnapshot,
    customDesignMah: Int,
    palette: OrbitPalette,
    onSelectChargeLimit: (Int) -> Unit,
    onToggleOverheatAlert: (Boolean) -> Unit,
    onSelectDesignCapacity: (Int) -> Unit,
    onAskSolAi: () -> Unit,
    onOpenSystemBattery: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Card 1: Grouped Protection & Capacity Controls (iOS Settings Style)
        ProtectionSettingsCard(
            snap = snap,
            customDesignMah = customDesignMah,
            palette = palette,
            onSelectChargeLimit = onSelectChargeLimit,
            onToggleOverheatAlert = onToggleOverheatAlert,
            onSelectDesignCapacity = onSelectDesignCapacity,
        )

        // Card 2: Rolling 30-Day Health & Thermal Bar Chart
        ThirtyDayHealthTrendCard(
            dailyTrend = snap.dailyTrend,
            palette = palette,
        )

        // Primary 1-Tap AI Diagnosis Action + Quiet Secondary System Link
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onAskSolAi,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.blue,
                    contentColor = palette.onBlue,
                ),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("让 Sol AI 诊断电池"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }

            TextButton(onClick = onOpenSystemBattery) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("查看系统耗电排行"),
                    style = SolType.Caption.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink2,
                )
            }
        }
    }
}

@Composable
private fun ProtectionSettingsCard(
    snap: BatteryHealthSnapshot,
    customDesignMah: Int,
    palette: OrbitPalette,
    onSelectChargeLimit: (Int) -> Unit,
    onToggleOverheatAlert: (Boolean) -> Unit,
    onSelectDesignCapacity: (Int) -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = 0.08f)
    val trackColor = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.06f)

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
            // 1. Charge Limit Reminder (Off / 80% / 85% / 90%)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("充电上限提醒"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("充至设定电量时轻柔提醒拔电，减少高压满充损耗"),
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink3,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(trackColor)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    CHARGE_LIMIT_SEGMENTS.forEach { (pct, label) ->
                        val selected = snap.chargeLimitReminderPercent == pct
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (selected) palette.surface else Color.Transparent)
                                .clickable(role = Role.RadioButton) { onSelectChargeLimit(pct) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = SolType.Caption.copy(
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) palette.blue else palette.ink2,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = hairlineColor)

            // 2. Overheat Protection Switch (>= 42°C)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("高温保护预警"),
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("电池温度达到 42°C 及以上时提醒降温"),
                        style = SolType.Caption.copy(fontSize = 13.sp),
                        color = palette.ink3,
                    )
                }
                Switch(
                    checked = snap.overheatAlertEnabled,
                    onCheckedChange = onToggleOverheatAlert,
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

            // 3. Capacity Retention, Cycle Count & Optional Design Capacity Calibration
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                            text = ai.sol.next.i18n.SolLabels.show("容量保持与循环"),
                            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                        )
                        val capSub = buildString {
                            if (snap.estimatedFullCapacityMah > 0 && snap.designCapacityMah > 0) {
                                append("估算 ${snap.estimatedFullCapacityMah} / ${snap.designCapacityMah} mAh")
                            } else if (snap.designCapacityMah > 0) {
                                append("标称 ${snap.designCapacityMah} mAh")
                            } else {
                                append("可选标称容量以测算保持率")
                            }
                            if (snap.cycleCount >= 0) {
                                append(" · 循环 ${snap.cycleCount} 次")
                            }
                        }
                        Text(
                            text = capSub,
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = if (snap.healthPercent > 0) "${snap.healthPercent}%" else "待校准",
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = if (snap.healthPercent >= 85) palette.green else palette.ink,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DESIGN_CAPACITY_PRESETS.forEach { (mah, label) ->
                        val selected = customDesignMah == mah
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) palette.blueContainer else trackColor)
                                .clickable(role = Role.RadioButton) { onSelectDesignCapacity(mah) }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = if (mah == 0) label else "$label mAh",
                                style = SolType.Caption.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) palette.onBlueContainer else palette.ink2,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThirtyDayHealthTrendCard(
    dailyTrend: List<DailyBatteryRecord>,
    palette: OrbitPalette,
) {
    val slotColor = palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f)
    val hairlineColor = palette.ink.copy(alpha = 0.08f)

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("30 天健康趋势"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = "已记录 ${dailyTrend.size} 天",
                    style = SolType.Caption.copy(fontSize = 13.sp),
                    color = palette.ink3,
                )
            }

            if (dailyTrend.isEmpty()) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("首次采样后将按日自动记录近 30 天健康评分与峰值温度。"),
                    style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = palette.ink3,
                )
            } else {
                val records = dailyTrend.takeLast(30)
                val slotCount = max(records.size, 15).coerceAtMost(30)
                val emptyLeading = slotCount - records.size

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp),
                ) {
                    val padV = 6.dp.toPx()
                    val chartH = (size.height - padV * 2f).coerceAtLeast(1f)
                    val gap = 4.dp.toPx()
                    val totalGap = gap * (slotCount - 1)
                    val barW = ((size.width - totalGap) / slotCount.toFloat()).coerceIn(3.dp.toPx(), 14.dp.toPx())
                    val usedWidth = barW * slotCount + totalGap
                    val startX = (size.width - usedWidth) / 2f
                    val radius = CornerRadius(barW / 2f, barW / 2f)

                    // Subtle baseline hairline
                    drawLine(
                        color = hairlineColor,
                        start = Offset(0f, padV + chartH),
                        end = Offset(size.width, padV + chartH),
                        strokeWidth = 0.5.dp.toPx(),
                    )

                    for (slot in 0 until slotCount) {
                        val x = startX + slot * (barW + gap)
                        // Full height faint track slot
                        drawRoundRect(
                            color = slotColor,
                            topLeft = Offset(x, padV),
                            size = Size(barW, chartH),
                            cornerRadius = radius,
                        )
                        val recIdx = slot - emptyLeading
                        if (recIdx in records.indices) {
                            val rec = records[recIdx]
                            val barFrac = (rec.healthScore.coerceIn(0, 100) / 100f).coerceIn(0.12f, 1f)
                            val barH = chartH * barFrac
                            val barColor = when {
                                rec.peakTempC >= 42.0f || rec.healthScore < 70 -> palette.red
                                rec.peakTempC >= 39.0f || rec.healthScore < 85 -> palette.amber
                                else -> palette.green
                            }
                            drawRoundRect(
                                color = barColor,
                                topLeft = Offset(x, padV + chartH - barH),
                                size = Size(barW, barH),
                                cornerRadius = radius,
                            )
                        }
                    }
                }

                val peakTemp30d = records.maxOf { it.peakTempC }
                val peakWatts30d = records.maxOf { it.peakWatts }
                val firstDate = shortMonthDay(records.first().dateYmd)
                val lastDate = shortMonthDay(records.last().dateYmd)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (records.size > 1) "$firstDate – $lastDate" else lastDate,
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                    Text(
                        text = "峰值 ${formatOneDec(peakTemp30d)}°C · ${formatOneDec(peakWatts30d)}W",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink2,
                    )
                }
            }
        }
    }
}

private fun formatQuietPhaseLabel(snap: BatteryHealthSnapshot): String = when {
    snap.isFull -> "充满浮充"
    snap.chargingPhaseLabel.contains("CV") -> "恒压护充 CV"
    snap.chargingPhaseLabel.contains("CC") -> "恒流快充 CC"
    snap.isCharging -> "充电中"
    else -> "平稳放电"
}

private fun shortMonthDay(dateYmd: String): String =
    if (dateYmd.length >= 10) dateYmd.substring(5, 10) else dateYmd

private fun buildSolAiCarePrompt(snap: BatteryHealthSnapshot): String = buildString {
    appendLine("请根据我手机当前的真实电池硬件检测数据，为我定制一份简洁实用的电池保养与续航优化方案：")
    appendLine("- 当前电量与状态：${snap.levelPercent}%（${snap.statusLabel} · ${snap.pluggedLabel} · ${snap.chargeSpeedTier} · ${snap.chargingPhaseLabel}）")
    appendLine("- 综合健康评分：${snap.healthScore} 分（${snap.healthGrade}）· 硬件状态：${snap.hardwareHealthLabel} · 电芯：${snap.technology}")
    val pSign = if (snap.powerWatts > 0f) "+" else ""
    val cSign = if (snap.currentMa > 0) "+" else ""
    appendLine("- 实时功率与电流：${pSign}${formatOneDec(snap.powerWatts)} W / ${cSign}${snap.currentMa} mA · 电压 ${formatTwoDec(snap.voltageMv / 1000f)} V（${snap.voltageMv} mV）")
    appendLine("- 电池温度：${formatOneDec(snap.temperatureC)} °C（本次峰值 ${formatOneDec(max(snap.sessionPeakTempC, snap.temperatureC))} °C）")
    if (snap.internalResistanceMohm > 0) {
        appendLine("- 卡尔曼等效内阻：${snap.internalResistanceMohm} mΩ（置信度 ${snap.resistanceConfidencePct}%）")
    }
    if (snap.jouleLossMw >= 0) {
        appendLine("- 实时焦耳内阻热耗：${snap.jouleLossMw} mW")
    }
    if (snap.healthPercent > 0) {
        appendLine("- 容量保持率：${snap.healthPercent}%（估算满电 ${snap.estimatedFullCapacityMah} mAh / 标称 ${snap.designCapacityMah} mAh）")
    } else if (snap.designCapacityMah > 0) {
        appendLine("- 标称容量：${snap.designCapacityMah} mAh")
    }
    if (snap.cycleCount >= 0) {
        appendLine("- 循环次数：${snap.cycleCount} 次")
    }
    if (snap.dailyTrend.isNotEmpty()) {
        val peakTemp = snap.dailyTrend.maxOf { it.peakTempC }
        val peakW = snap.dailyTrend.maxOf { it.peakWatts }
        appendLine("- 近 ${snap.dailyTrend.size} 日峰值：最高温 ${formatOneDec(peakTemp)} °C · 最高功率 ${formatOneDec(peakW)} W")
    }
    val limitStr = if (snap.chargeLimitReminderPercent > 0) "${snap.chargeLimitReminderPercent}%" else "关闭"
    append("- 当前养护设置：充电上限提醒 $limitStr · 高温预警 ${if (snap.overheatAlertEnabled) "开启" else "关闭"}")
}

private fun formatOneDec(v: Float): String = String.format(Locale.US, "%.1f", v)

private fun formatTwoDec(v: Float): String = String.format(Locale.US, "%.2f", v)
