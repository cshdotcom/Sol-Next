/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Frontier Optics Theme Studio)
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.ui.theme.SolContrastCalibrator
import ai.sol.next.ui.theme.SolOpenPaletteSpec
import ai.sol.next.ui.theme.SolOpticsThemeEngine
import ai.sol.next.ui.theme.SolThemePreset
import ai.sol.next.ui.theme.SolType
import ai.sol.next.ui.theme.SolUiStyle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Sol Next Flagship Optics Theme Studio:
 * - Spacious Apple / Linear / Arc minimal layout with calm typographic hierarchy
 * - Live Hero Preview Card with single quiet optical telemetry line (APCA Lc · WCAG · Kelvin)
 * - Grouped segmented controls for appearance polarity, material style, and 6500K–2700K Planckian slider
 * - Serene 2-column gallery across all 12 original Sol Next themes with zero badge clutter
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolThemeStudioSheet(
    isDark: Boolean,
    themeMode: String,
    activePreset: SolThemePreset,
    activeStyle: SolUiStyle,
    onSelectThemeMode: (String) -> Unit,
    onSelectPreset: (SolThemePreset) -> Unit,
    onSelectStyle: (SolUiStyle) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(context) {
        SolOpticsThemeEngine.hydrateEyeCareWarmth(context)
    }

    val eyeCareWarmth by SolOpticsThemeEngine.eyeCareWarmthFlow.collectAsState()
    val activeSpec = remember(activePreset, isDark, activeStyle, eyeCareWarmth) {
        SolOpticsThemeEngine.resolvePalette(
            preset = activePreset,
            isDark = isDark,
            style = activeStyle,
            eyeCareWarmth = eyeCareWarmth,
        )
    }

    val liveContrastRatio = remember(activeSpec) {
        SolContrastCalibrator.contrastRatio(activeSpec.ink, activeSpec.bg)
    }
    val liveApcaLc = remember(activeSpec) {
        SolContrastCalibrator.absApcaLc(activeSpec.ink, activeSpec.bg).roundToInt()
    }
    val liveContrastLevel = SolContrastCalibrator.wcagLevel(liveContrastRatio)
    val warmthKelvin = SolOpticsThemeEngine.colorTemperatureKelvin(eyeCareWarmth)

    val styleOptions = remember {
        listOf(
            SolUiStyle.MINIMAL_SWISS to SolUiStyle.MINIMAL_SWISS.displayNameZh,
            SolUiStyle.CRYSTAL_GLASS to SolUiStyle.CRYSTAL_GLASS.displayNameZh,
            SolUiStyle.STANDARD to SolUiStyle.STANDARD.displayNameZh,
            SolUiStyle.SOFT_PILL to SolUiStyle.SOFT_PILL.displayNameZh,
        )
    }
    val appearanceOptions = remember {
        listOf(
            "system" to "跟随系统",
            "light" to "浅色",
            "dark" to "深色",
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = activeSpec.sheetBg,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 8.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(activeSpec.ink3.copy(alpha = 0.28f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // 1. Clean Flagship Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("美学与光学主题"),
                    style = SolType.Title.copy(
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp,
                    ),
                    color = activeSpec.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    onClick = {
                        val candidates = SolThemePreset.entries.filter { it != activePreset }
                        if (candidates.isNotEmpty()) {
                            onSelectPreset(candidates.random())
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = activeSpec.surface,
                    border = BorderStroke(0.75.dp, activeSpec.hairline),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StudioSparkleIcon(
                            color = activeSpec.accent,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("随心换"),
                            style = SolType.Label.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = activeSpec.ink,
                            maxLines = 1,
                        )
                    }
                }
            }

            // 2. Refined Hero Preview Card
            ThemeStudioHeroPreview(
                spec = activeSpec,
                preset = activePreset,
                style = activeStyle,
                apcaLc = liveApcaLc,
                wcagLevel = liveContrastLevel,
                kelvin = warmthKelvin,
            )

            // 3. Clean Grouped Settings Section
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = activeSpec.surface,
                border = BorderStroke(0.75.dp, activeSpec.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    // 3-Way Appearance Polarity
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("外观模式"),
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = activeSpec.ink2,
                        )
                        StudioSegmentedTrack(
                            spec = activeSpec,
                            items = appearanceOptions,
                            selectedKey = themeMode,
                            onSelect = onSelectThemeMode,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.5.dp)
                            .background(activeSpec.hairline),
                    )

                    // 4-Way Material Style
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("材质风格"),
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = activeSpec.ink2,
                        )
                        StudioSegmentedTrack(
                            spec = activeSpec,
                            items = styleOptions,
                            selectedKey = activeStyle,
                            onSelect = onSelectStyle,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(0.5.dp)
                            .background(activeSpec.hairline),
                    )

                    // Sleek 6500K <-> 2700K Optical Eye-Care Slider (Zero Clutter)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("光学护眼色温"),
                                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                color = activeSpec.ink2,
                            )
                            Text(
                                text = "${warmthKelvin}K",
                                style = SolType.Label.copy(
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = activeSpec.ink,
                            )
                        }
                        Slider(
                            value = eyeCareWarmth,
                            onValueChange = { value ->
                                SolOpticsThemeEngine.setEyeCareWarmth(value, context)
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = activeSpec.accent,
                                activeTrackColor = activeSpec.accent,
                                inactiveTrackColor = activeSpec.border,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("6500K 日光"),
                                style = SolType.Hint.copy(fontSize = 11.5.sp),
                                color = activeSpec.ink3,
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("2700K 暖烛"),
                                style = SolType.Hint.copy(fontSize = 11.5.sp),
                                color = activeSpec.ink3,
                            )
                        }
                    }
                }
            }

            // 4. Spacious 2-Column Theme Gallery (12 Original Themes)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("主题色彩"),
                        style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        color = activeSpec.ink2,
                    )
                    Text(
                        text = "${SolThemePreset.entries.size} 款原创",
                        style = SolType.Hint.copy(fontSize = 12.sp),
                        color = activeSpec.ink3,
                    )
                }

                SolThemePreset.entries.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        pair.forEach { preset ->
                            val selected = preset == activePreset
                            val previewSpec = remember(preset, isDark, activeStyle, eyeCareWarmth) {
                                SolOpticsThemeEngine.resolvePalette(
                                    preset = preset,
                                    isDark = isDark,
                                    style = activeStyle,
                                    eyeCareWarmth = eyeCareWarmth,
                                )
                            }
                            ThemeGalleryTile(
                                preset = preset,
                                previewSpec = previewSpec,
                                isDark = isDark,
                                eyeCareWarmth = eyeCareWarmth,
                                selected = selected,
                                onClick = { onSelectPreset(preset) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ThemeStudioHeroPreview(
    spec: SolOpenPaletteSpec,
    preset: SolThemePreset,
    style: SolUiStyle,
    apcaLc: Int,
    wcagLevel: String,
    kelvin: Int,
) {
    Surface(
        shape = RoundedCornerShape(style.cardCornerDp),
        color = spec.bg,
        border = BorderStroke(style.borderWidthDp, spec.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // User message bubble (right-aligned)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
                    color = spec.userBubble,
                    modifier = Modifier.widthIn(max = 240.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("帮我安排下午的专注时段"),
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        ),
                        color = spec.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                    )
                }
            }

            // Assistant reply bubble (left-aligned with accent mark)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(spec.accent),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(spec.onAccent),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp),
                    color = spec.surface,
                    border = if (style == SolUiStyle.MINIMAL_SWISS || style == SolUiStyle.CRYSTAL_GLASS) {
                        BorderStroke(0.75.dp, spec.border)
                    } else {
                        null
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("已保留 14:30 – 16:00 深度阅读，并自动静音非紧急提醒。"),
                        style = SolType.Caption.copy(
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        ),
                        color = spec.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(spec.hairline),
            )

            // Single quiet optical telemetry line (zero rainbow pills)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = preset.displayNameZh,
                    style = SolType.Hint.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = spec.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "APCA Lc $apcaLc · WCAG $wcagLevel · ${kelvin}K",
                    style = SolType.Hint.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        letterSpacing = 0.15.sp,
                    ),
                    color = spec.ink3,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun <T> StudioSegmentedTrack(
    spec: SolOpenPaletteSpec,
    items: List<Pair<T, String>>,
    selectedKey: T,
    onSelect: (T) -> Unit,
) {
    val trackColor = if (spec.isDark) spec.bg else spec.surfaceHigh
    val activeThumbColor = if (spec.isDark) spec.surfaceHigh else spec.sheetBg

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(trackColor)
            .border(0.5.dp, spec.hairline, RoundedCornerShape(12.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items.forEach { (key, label) ->
            val selected = key == selectedKey
            val bgColor by animateColorAsState(
                targetValue = if (selected) activeThumbColor else Color.Transparent,
                animationSpec = tween(durationMillis = 160),
                label = "segment_bg",
            )
            val textColor by animateColorAsState(
                targetValue = if (selected) spec.ink else spec.ink2,
                animationSpec = tween(durationMillis = 160),
                label = "segment_fg",
            )
            val shape = RoundedCornerShape(9.dp)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(bgColor)
                    .then(
                        if (selected) {
                            Modifier.border(0.6.dp, spec.border.copy(alpha = 0.7f), shape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Tab,
                        onClick = { onSelect(key) },
                    )
                    .padding(vertical = 9.dp, horizontal = 4.dp),
            ) {
                Text(
                    text = label,
                    style = SolType.Label.copy(
                        fontSize = 12.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = textColor,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ThemeGalleryTile(
    preset: SolThemePreset,
    previewSpec: SolOpenPaletteSpec,
    isDark: Boolean,
    eyeCareWarmth: Float,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val swatches = remember(preset, isDark, eyeCareWarmth) {
        val raw = if (isDark) preset.darkSwatches else preset.lightSwatches
        raw.take(3).map { SolOpticsThemeEngine.applyEyeCareWarmth(it, eyeCareWarmth) }
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = previewSpec.surface,
        border = BorderStroke(
            width = if (selected) 2.dp else 0.75.dp,
            color = if (selected) previewSpec.accent else previewSpec.border,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    swatches.forEach { swatch ->
                        Box(
                            modifier = Modifier
                                .size(13.dp)
                                .clip(CircleShape)
                                .background(swatch)
                                .border(0.6.dp, previewSpec.border, CircleShape),
                        )
                    }
                }
                if (selected) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(previewSpec.accent),
                    ) {
                        StudioCheckIcon(
                            color = previewSpec.onAccent,
                            modifier = Modifier.size(10.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.size(18.dp))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = preset.displayNameZh,
                    style = SolType.BodyStrong.copy(
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = previewSpec.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = preset.poeticDescriptorZh,
                    style = SolType.Hint.copy(
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    ),
                    color = previewSpec.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StudioCheckIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val path = Path().apply {
            moveTo(size.width * 0.16f, size.height * 0.52f)
            lineTo(size.width * 0.42f, size.height * 0.78f)
            lineTo(size.width * 0.86f, size.height * 0.24f)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = size.minDimension * 0.22f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

@Composable
private fun StudioSparkleIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val r = size.minDimension * 0.48f
        val inner = r * 0.30f
        val path = Path().apply {
            moveTo(cx, cy - r)
            quadraticTo(cx + inner * 0.4f, cy - inner * 0.4f, cx + r, cy)
            quadraticTo(cx + inner * 0.4f, cy + inner * 0.4f, cx, cy + r)
            quadraticTo(cx - inner * 0.4f, cy + inner * 0.4f, cx - r, cy)
            quadraticTo(cx - inner * 0.4f, cy - inner * 0.4f, cx, cy - r)
            close()
        }
        drawPath(path = path, color = color)
        drawCircle(
            color = color.copy(alpha = 0.55f),
            radius = r * 0.14f,
            center = Offset(cx + r * 0.72f, cy - r * 0.72f),
        )
    }
}
