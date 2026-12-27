/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.LocalPhotoDraft
import ai.sol.next.canvas.LocalScreenAttachment
import ai.sol.next.canvas.ComposerPhotoStrip

import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.canvas.v8.SolVirtualScreenStatus
import ai.sol.next.canvas.v8.dawnPressable
import ai.sol.next.i18n.solTr
import ai.sol.next.personal.SolAgentPersonaStore
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.theme.SolType
import ai.sol.next.ui.theme.keepsKeyboard
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Explicit Dual Mode for Sol Next's Material 3 Spatial Mobile UI:
 * - [CHAT] (`对话`): Pure conversational chat, Q&A, deep research, writing, and specialist agents.
 * - [TASK] (`任务`): Full conversation UI + Background Virtual Display pulled up automatically for phone automation.
 */
enum class SolOrbitMode {
    CHAT,
    TASK,
}

/**
 * Sol Next Material 3 Adaptive Palette (Light & Dark) with high-contrast tokens across all surfaces.
 */
internal data class OrbitPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val sheetBg: Color,
    val menuBg: Color,
    val composerBg: Color,
    val userBubble: Color,
    val border: Color,
    val hairline: Color,
    val ink: Color,
    val ink2: Color,
    val ink3: Color,
    val blue: Color,
    val onBlue: Color,
    val blueContainer: Color,
    val onBlueContainer: Color,
    val green: Color,
    val greenSoft: Color,
    val amber: Color,
    val amberSoft: Color,
    val red: Color,
    val redSoft: Color,
    val liveBtnBg: Color,
    val liveBtnIcon: Color,
    val drawerBg: Color,
    val drawerPillBg: Color,
    val drawerActiveBg: Color,
    val chatBottomGlow: Color,
    val taskBottomGlow: Color,
)

/**
 * VisionOS 9.5.1 palette bridge used by v9.5.2 Multi-Virtual-Screen Wall & CC-Switch Studio
 * so every new workbench sheet natively matches v9.5.1's exact OKLCH + Spatial 3D Liquid-Glass theme!
 */
internal data class OrbitEditorialPalette(
    val topSkyWashStart: Color,
    val topSkyWashMid: Color,
    val segmentTrack: Color,
    val obsidianBg: Color,
    val obsidianFg: Color,
    val pastelSky: Color,
    val pastelSkyInk: Color,
)

@Composable
internal fun rememberOrbitEditorialPalette(isDark: Boolean): OrbitEditorialPalette {
    val p = rememberOrbitPalette(isDark)
    return remember(p) {
        OrbitEditorialPalette(
            topSkyWashStart = p.blue.copy(alpha = if (p.isDark) 0.14f else 0.10f),
            topSkyWashMid = p.chatBottomGlow.copy(alpha = if (p.isDark) 0.06f else 0.05f),
            segmentTrack = p.surfaceHigh,
            obsidianBg = p.blue,
            obsidianFg = p.onBlue,
            pastelSky = p.blueContainer,
            pastelSkyInk = p.onBlueContainer,
        )
    }
}

@Composable
internal fun rememberOrbitPalette(isDark: Boolean): OrbitPalette {
    val preset = ai.sol.next.ui.theme.LocalSolThemePreset.current
    val style = ai.sol.next.ui.theme.LocalSolUiStyle.current
    val eyeCareWarmth by ai.sol.next.ui.theme.SolOpticsThemeEngine.eyeCareWarmthFlow.collectAsState()
    return remember(isDark, preset, style, eyeCareWarmth) {
        val spec = ai.sol.next.ui.theme.SolOpenSourceThemeEngine.resolvePalette(
            preset = preset,
            isDark = isDark,
            style = style,
            eyeCareWarmth = eyeCareWarmth,
        )
        OrbitPalette(
            isDark = spec.isDark,
            bg = spec.bg,
            surface = spec.surface,
            surfaceHigh = spec.surfaceHigh,
            sheetBg = spec.sheetBg,
            menuBg = spec.menuBg,
            composerBg = spec.composerBg,
            userBubble = spec.userBubble,
            border = spec.border,
            hairline = spec.hairline,
            ink = spec.ink,
            ink2 = spec.ink2,
            ink3 = spec.ink3,
            blue = spec.accent,
            onBlue = spec.onAccent,
            blueContainer = spec.accentContainer,
            onBlueContainer = spec.onAccentContainer,
            green = spec.green,
            greenSoft = spec.greenSoft,
            amber = spec.amber,
            amberSoft = spec.amberSoft,
            red = spec.red,
            redSoft = spec.redSoft,
            liveBtnBg = spec.liveBtnBg,
            liveBtnIcon = spec.liveBtnIcon,
            drawerBg = spec.drawerBg,
            drawerPillBg = spec.drawerPillBg,
            drawerActiveBg = spec.drawerActiveBg,
            chatBottomGlow = spec.chatBottomGlow,
            taskBottomGlow = spec.taskBottomGlow,
        )
    }
}

internal object OrbitBrandColors {
    val GoogleBlue = Color(0xFF405DB7)
    val DeepBlue = Color(0xFF233D8B)
    val SendBlue = Color(0xFF354FAD)
    val Violet = Color(0xFF5866BA)
    val Coral = Color(0xFFC99852)
    val Cyan = Color(0xFF72A5DA)
    val EndRed = Color(0xFFB23548)
    val SparkleGradient: Brush = Brush.linearGradient(listOf(DeepBlue, GoogleBlue, Cyan))
    val AvatarRingGradient: Brush = Brush.sweepGradient(
        listOf(GoogleBlue, Cyan, Coral, DeepBlue, GoogleBlue),
    )
}

@Composable
private fun dockText(zh: String, en: String, ru: String): String =
    if (ai.sol.next.i18n.LocalSolLanguage.current.code == "ru") ru else solTr(zh, en)

internal enum class OrbitIconKind {
    MENU,
    CHEVRON_DOWN,
    CHEVRON_UP,
    CHEVRON_RIGHT,
    NEW_CHAT,
    TEMP_CHAT,
    PLUS,
    TOOLS,
    MIC,
    MIC_OFF,
    SEND,
    STOP,
    SPEAKER,
    VOLUME_OFF,
    COPY,
    THUMB_UP,
    THUMB_DOWN,
    REFRESH,
    MORE_VERT,
    MORE_HORIZ,
    VIRTUAL_PHONE,
    PHONE_CALL,
    SEARCH,
    GEM,
    HISTORY,
    GRID_LIBRARY,
    FILTER,
    SETTINGS,
    PAUSE,
    PLAY,
    CLOSE,
    EXPAND,
    POP_OUT,
    CHECK,
    BRAIN,
    CLOCK,
    LAYERS,
    TRASH,
    CHAT_BACK,
    PHOTO,
    FILE,
    EDIT,
}

/**
 * 4-point sparkle mark used only for tiny indicator accents (Sol Next's own Orbit Logo remains primary everywhere).
 */
@Composable
internal fun OrbitSparkleMark(
    size: Dp,
    modifier: Modifier = Modifier,
    spinning: Boolean = false,
    tint: Color? = null,
) {
    val angle = if (spinning) {
        val inf = rememberInfiniteTransition(label = "orbit_sparkle_spin")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart),
            label = "orbit_sparkle_deg",
        ).value
    } else 0f

    Canvas(modifier.size(size).rotate(angle)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) * 0.47f
        val path = Path().apply {
            moveTo(cx, cy - r)
            cubicTo(cx, cy - r * 0.14f, cx + r * 0.14f, cy, cx + r, cy)
            cubicTo(cx + r * 0.14f, cy, cx, cy + r * 0.14f, cx, cy + r)
            cubicTo(cx, cy + r * 0.14f, cx - r * 0.14f, cy, cx - r, cy)
            cubicTo(cx - r * 0.14f, cy, cx, cy - r * 0.14f, cx, cy - r)
            close()
        }
        if (tint != null) {
            drawPath(path, color = tint)
        } else {
            drawPath(
                path = path,
                brush = Brush.linearGradient(
                    colors = listOf(OrbitBrandColors.DeepBlue, OrbitBrandColors.GoogleBlue, OrbitBrandColors.Cyan),
                    start = Offset(0f, 0f),
                    end = Offset(w, h),
                ),
            )
        }
    }
}

/**
 * Circular live-voice soundwave button glyph: 4 balanced vertical soundwave bars (`· | ı ·`).
 */
@Composable
internal fun OrbitLiveGlyph(
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.105f).coerceAtLeast(1.7.dp.toPx())
        // 4 clean centered vertical audio bars (short, tall, medium-tall, short)
        drawLine(tint, Offset(w * 0.20f, h * 0.43f), Offset(w * 0.20f, h * 0.57f), sw, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.40f, h * 0.24f), Offset(w * 0.40f, h * 0.76f), sw, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.60f, h * 0.34f), Offset(w * 0.60f, h * 0.66f), sw, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.80f, h * 0.43f), Offset(w * 0.80f, h * 0.57f), sw, StrokeCap.Round)
    }
}

/**
 * Crisp Material 3 vector outline icon renderer for Sol Next controls.
 */
@Composable
internal fun OrbitIcon(
    kind: OrbitIconKind,
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.073f).coerceIn(1.3.dp.toPx(), 2.dp.toPx())
        val st = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            OrbitIconKind.MENU -> {
                val start = if (isRtl) 0.86f else 0.14f
                val end = if (isRtl) 0.14f else 0.86f
                drawLine(tint, Offset(w * start, h * .27f), Offset(w * end, h * .27f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * start, h * .50f), Offset(w * (start + (end-start)*.74f), h * .50f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * start, h * .73f), Offset(w * end, h * .73f), sw, StrokeCap.Round)
            }
            OrbitIconKind.CHEVRON_DOWN -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.38f)
                    lineTo(w * 0.50f, h * 0.62f)
                    lineTo(w * 0.74f, h * 0.38f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.CHEVRON_UP -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.62f)
                    lineTo(w * 0.50f, h * 0.38f)
                    lineTo(w * 0.74f, h * 0.62f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    if (isRtl) {
                        moveTo(w * 0.62f, h * 0.26f)
                        lineTo(w * 0.36f, h * 0.50f)
                        lineTo(w * 0.62f, h * 0.74f)
                    } else {
                        moveTo(w * 0.38f, h * 0.26f)
                        lineTo(w * 0.64f, h * 0.50f)
                        lineTo(w * 0.38f, h * 0.74f)
                    }
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.NEW_CHAT -> {
                val outline = Path().apply {
                    moveTo(w * .52f, h * .19f)
                    lineTo(w * .28f, h * .19f)
                    quadraticTo(w * .15f, h * .19f, w * .15f, h * .32f)
                    lineTo(w * .15f, h * .73f)
                    quadraticTo(w * .15f, h * .86f, w * .28f, h * .86f)
                    lineTo(w * .69f, h * .86f)
                    quadraticTo(w * .82f, h * .86f, w * .82f, h * .73f)
                    lineTo(w * .82f, h * .51f)
                }
                drawPath(outline, tint, style = st)
                drawLine(tint, Offset(w * .44f, h * .57f), Offset(w * .85f, h * .16f), sw * 1.2f, StrokeCap.Round)
            }
            OrbitIconKind.TEMP_CHAT -> {
                // Dotted circular compose icon
                val dotted = Stroke(
                    width = sw,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(sw * 0.6f, sw * 2.1f), 0f),
                )
                drawArc(
                    tint,
                    startAngle = 25f,
                    sweepAngle = 240f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.20f),
                    size = Size(w * 0.66f, h * 0.66f),
                    style = dotted,
                )
                drawLine(tint, Offset(w * 0.46f, h * 0.54f), Offset(w * 0.82f, h * 0.18f), sw, StrokeCap.Round)
            }
            OrbitIconKind.PLUS -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.82f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.50f), Offset(w * 0.82f, h * 0.50f), sw, StrokeCap.Round)
            }
            OrbitIconKind.TOOLS -> {
                drawLine(tint, Offset(w * 0.16f, h * 0.32f), Offset(w * 0.84f, h * 0.32f), sw, StrokeCap.Round)
                drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.36f, h * 0.32f))
                drawLine(tint, Offset(w * 0.16f, h * 0.68f), Offset(w * 0.84f, h * 0.68f), sw, StrokeCap.Round)
                drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.64f, h * 0.68f))
            }
            OrbitIconKind.MIC -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.35f, h * 0.14f),
                    size = Size(w * 0.30f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
                    style = st,
                )
                drawArc(
                    tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.22f, h * 0.28f),
                    size = Size(w * 0.56f, h * 0.44f),
                    style = st,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.86f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.86f), Offset(w * 0.66f, h * 0.86f), sw, StrokeCap.Round)
            }
            OrbitIconKind.MIC_OFF -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.35f, h * 0.14f),
                    size = Size(w * 0.30f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
                    style = st,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.86f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.18f), Offset(w * 0.82f, h * 0.82f), sw * 1.15f, StrokeCap.Round)
            }
            OrbitIconKind.SEND -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.78f)
                    lineTo(w * 0.50f, h * 0.22f)
                    moveTo(w * 0.26f, h * 0.46f)
                    lineTo(w * 0.50f, h * 0.22f)
                    lineTo(w * 0.74f, h * 0.46f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.STOP -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.28f, h * 0.28f),
                    size = Size(w * 0.44f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                )
            }
            OrbitIconKind.SPEAKER -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.40f)
                    lineTo(w * 0.36f, h * 0.40f)
                    lineTo(w * 0.56f, h * 0.22f)
                    lineTo(w * 0.56f, h * 0.78f)
                    lineTo(w * 0.36f, h * 0.60f)
                    lineTo(w * 0.18f, h * 0.60f)
                    close()
                }
                drawPath(p, tint, style = st)
                drawArc(tint, -42f, 84f, false, Offset(w * 0.54f, h * 0.34f), Size(w * 0.24f, h * 0.32f), style = st)
                drawArc(tint, -46f, 92f, false, Offset(w * 0.58f, h * 0.22f), Size(w * 0.32f, h * 0.56f), style = st)
            }
            OrbitIconKind.VOLUME_OFF -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.40f)
                    lineTo(w * 0.36f, h * 0.40f)
                    lineTo(w * 0.56f, h * 0.22f)
                    lineTo(w * 0.56f, h * 0.78f)
                    lineTo(w * 0.36f, h * 0.60f)
                    lineTo(w * 0.18f, h * 0.60f)
                    close()
                }
                drawPath(p, tint, style = st)
                drawLine(tint, Offset(w * 0.68f, h * 0.38f), Offset(w * 0.86f, h * 0.62f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.86f, h * 0.38f), Offset(w * 0.68f, h * 0.62f), sw, StrokeCap.Round)
            }
            OrbitIconKind.COPY -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.34f, h * 0.32f),
                    size = Size(w * 0.48f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = st,
                )
                val p = Path().apply {
                    moveTo(w * 0.66f, h * 0.32f)
                    lineTo(w * 0.66f, h * 0.22f)
                    lineTo(w * 0.22f, h * 0.22f)
                    lineTo(w * 0.22f, h * 0.68f)
                    lineTo(w * 0.34f, h * 0.68f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.THUMB_UP -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.46f)
                    lineTo(w * 0.22f, h * 0.82f)
                    moveTo(w * 0.34f, h * 0.82f)
                    lineTo(w * 0.72f, h * 0.82f)
                    lineTo(w * 0.82f, h * 0.50f)
                    lineTo(w * 0.56f, h * 0.46f)
                    lineTo(w * 0.60f, h * 0.22f)
                    lineTo(w * 0.48f, h * 0.22f)
                    lineTo(w * 0.34f, h * 0.46f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.THUMB_DOWN -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.18f)
                    lineTo(w * 0.22f, h * 0.54f)
                    moveTo(w * 0.34f, h * 0.18f)
                    lineTo(w * 0.72f, h * 0.18f)
                    lineTo(w * 0.82f, h * 0.50f)
                    lineTo(w * 0.56f, h * 0.54f)
                    lineTo(w * 0.60f, h * 0.78f)
                    lineTo(w * 0.48f, h * 0.78f)
                    lineTo(w * 0.34f, h * 0.54f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.REFRESH -> {
                drawArc(
                    tint,
                    startAngle = -55f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(w * 0.18f, h * 0.18f),
                    size = Size(w * 0.64f, h * 0.64f),
                    style = st,
                )
                val p = Path().apply {
                    moveTo(w * 0.78f, h * 0.18f)
                    lineTo(w * 0.78f, h * 0.40f)
                    lineTo(w * 0.58f, h * 0.40f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.MORE_VERT -> {
                drawCircle(tint, w * 0.072f, Offset(w * 0.50f, h * 0.24f))
                drawCircle(tint, w * 0.072f, Offset(w * 0.50f, h * 0.50f))
                drawCircle(tint, w * 0.072f, Offset(w * 0.50f, h * 0.76f))
            }
            OrbitIconKind.MORE_HORIZ -> {
                drawCircle(tint, w * 0.072f, Offset(w * 0.24f, h * 0.50f))
                drawCircle(tint, w * 0.072f, Offset(w * 0.50f, h * 0.50f))
                drawCircle(tint, w * 0.072f, Offset(w * 0.76f, h * 0.50f))
            }
            OrbitIconKind.VIRTUAL_PHONE -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.24f, h * 0.12f),
                    size = Size(w * 0.52f, h * 0.76f),
                    cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
                    style = st,
                )
                drawLine(tint, Offset(w * 0.42f, h * 0.76f), Offset(w * 0.58f, h * 0.76f), sw, StrokeCap.Round)
            }
            OrbitIconKind.PHONE_CALL -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.20f)
                    lineTo(w * 0.38f, h * 0.20f)
                    lineTo(w * 0.44f, h * 0.38f)
                    lineTo(w * 0.34f, h * 0.46f)
                    quadraticTo(w * 0.42f, h * 0.60f, w * 0.54f, h * 0.66f)
                    lineTo(w * 0.62f, h * 0.56f)
                    lineTo(w * 0.80f, h * 0.62f)
                    lineTo(w * 0.80f, h * 0.76f)
                    quadraticTo(w * 0.50f, h * 0.84f, w * 0.24f, h * 0.56f)
                    quadraticTo(w * 0.18f, h * 0.36f, w * 0.26f, h * 0.20f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.SEARCH -> {
                drawCircle(tint, w * 0.26f, Offset(w * 0.44f, h * 0.44f), style = st)
                drawLine(tint, Offset(w * 0.64f, h * 0.64f), Offset(w * 0.82f, h * 0.82f), sw, StrokeCap.Round)
            }
            OrbitIconKind.GEM -> {
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.18f)
                    lineTo(w * 0.70f, h * 0.18f)
                    lineTo(w * 0.86f, h * 0.42f)
                    lineTo(w * 0.50f, h * 0.84f)
                    lineTo(w * 0.14f, h * 0.42f)
                    close()
                }
                drawPath(p, tint, style = st)
                drawLine(tint, Offset(w * 0.16f, h * 0.42f), Offset(w * 0.84f, h * 0.42f), sw * 0.85f)
            }
            OrbitIconKind.HISTORY -> {
                drawArc(tint, -135f, 300f, false, Offset(w * 0.18f, h * 0.18f), Size(w * 0.64f, h * 0.64f), style = st)
                drawLine(tint, Offset(w * 0.50f, h * 0.34f), Offset(w * 0.50f, h * 0.52f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.52f), Offset(w * 0.64f, h * 0.60f), sw, StrokeCap.Round)
            }
            OrbitIconKind.GRID_LIBRARY -> {
                // 4-rounded-square Library icon
                val boxSize = Size(w * 0.28f, h * 0.28f)
                val cr = CornerRadius(w * 0.06f, w * 0.06f)
                drawRoundRect(tint, Offset(w * 0.16f, h * 0.16f), boxSize, cr, style = st)
                drawRoundRect(tint, Offset(w * 0.56f, h * 0.16f), boxSize, cr, style = st)
                drawRoundRect(tint, Offset(w * 0.16f, h * 0.56f), boxSize, cr, style = st)
                drawRoundRect(tint, Offset(w * 0.56f, h * 0.56f), boxSize, cr, style = st)
            }
            OrbitIconKind.FILTER -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.22f)
                    lineTo(w * 0.84f, h * 0.22f)
                    lineTo(w * 0.58f, h * 0.52f)
                    lineTo(w * 0.58f, h * 0.80f)
                    lineTo(w * 0.42f, h * 0.72f)
                    lineTo(w * 0.42f, h * 0.52f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.SETTINGS -> {
                drawCircle(tint, w * 0.16f, Offset(w * 0.50f, h * 0.50f), style = st)
                for (i in 0 until 8) {
                    val a = i * (PI / 4.0)
                    val x1 = w * 0.50f + (w * 0.24f * cos(a)).toFloat()
                    val y1 = h * 0.50f + (h * 0.24f * sin(a)).toFloat()
                    val x2 = w * 0.50f + (w * 0.36f * cos(a)).toFloat()
                    val y2 = h * 0.50f + (h * 0.36f * sin(a)).toFloat()
                    drawLine(tint, Offset(x1, y1), Offset(x2, y2), sw, StrokeCap.Round)
                }
            }
            OrbitIconKind.PAUSE -> {
                drawLine(tint, Offset(w * 0.36f, h * 0.24f), Offset(w * 0.36f, h * 0.76f), sw * 1.3f, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.64f, h * 0.24f), Offset(w * 0.64f, h * 0.76f), sw * 1.3f, StrokeCap.Round)
            }
            OrbitIconKind.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.32f, h * 0.22f)
                    lineTo(w * 0.78f, h * 0.50f)
                    lineTo(w * 0.32f, h * 0.78f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.CLOSE -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw, StrokeCap.Round)
            }
            OrbitIconKind.EXPAND -> {
                val p = Path().apply {
                    moveTo(w * 0.56f, h * 0.20f); lineTo(w * 0.80f, h * 0.20f); lineTo(w * 0.80f, h * 0.44f)
                    moveTo(w * 0.44f, h * 0.80f); lineTo(w * 0.20f, h * 0.80f); lineTo(w * 0.20f, h * 0.56f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.POP_OUT -> {
                drawRoundRect(tint, Offset(w * 0.18f, h * 0.28f), Size(w * 0.54f, h * 0.54f), CornerRadius(w * 0.08f), style = st)
                drawLine(tint, Offset(w * 0.48f, h * 0.52f), Offset(w * 0.82f, h * 0.18f), sw, StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.58f, h * 0.18f); lineTo(w * 0.82f, h * 0.18f); lineTo(w * 0.82f, h * 0.42f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.CHECK -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.52f)
                    lineTo(w * 0.42f, h * 0.72f)
                    lineTo(w * 0.78f, h * 0.30f)
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.BRAIN -> {
                drawArc(tint, 90f, 180f, false, Offset(w * 0.18f, h * 0.20f), Size(w * 0.34f, h * 0.60f), style = st)
                drawArc(tint, -90f, 180f, false, Offset(w * 0.48f, h * 0.20f), Size(w * 0.34f, h * 0.60f), style = st)
                drawLine(tint, Offset(w * 0.50f, h * 0.22f), Offset(w * 0.50f, h * 0.78f), sw * 0.9f, StrokeCap.Round)
            }
            OrbitIconKind.CLOCK -> {
                drawCircle(tint, w * 0.34f, Offset(w * 0.50f, h * 0.50f), style = st)
                drawLine(tint, Offset(w * 0.50f, h * 0.30f), Offset(w * 0.50f, h * 0.52f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.52f), Offset(w * 0.66f, h * 0.58f), sw, StrokeCap.Round)
            }
            OrbitIconKind.LAYERS -> {
                val top = Path().apply {
                    moveTo(w * 0.50f, h * 0.18f); lineTo(w * 0.84f, h * 0.36f)
                    lineTo(w * 0.50f, h * 0.54f); lineTo(w * 0.16f, h * 0.36f); close()
                }
                drawPath(top, tint, style = st)
                val bot = Path().apply {
                    moveTo(w * 0.16f, h * 0.58f); lineTo(w * 0.50f, h * 0.76f); lineTo(w * 0.84f, h * 0.58f)
                }
                drawPath(bot, tint, style = st)
            }
            OrbitIconKind.TRASH -> {
                drawLine(tint, Offset(w * 0.20f, h * 0.28f), Offset(w * 0.80f, h * 0.28f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.38f, h * 0.18f), Offset(w * 0.62f, h * 0.18f), sw, StrokeCap.Round)
                drawRoundRect(tint, Offset(w * 0.28f, h * 0.28f), Size(w * 0.44f, h * 0.54f), CornerRadius(w * 0.06f), style = st)
            }
            OrbitIconKind.CHAT_BACK -> {
                val p = Path().apply {
                    moveTo(w * 0.20f, h * 0.22f)
                    lineTo(w * 0.80f, h * 0.22f)
                    lineTo(w * 0.80f, h * 0.66f)
                    lineTo(w * 0.42f, h * 0.66f)
                    lineTo(w * 0.24f, h * 0.82f)
                    lineTo(w * 0.24f, h * 0.66f)
                    lineTo(w * 0.20f, h * 0.66f)
                    close()
                }
                drawPath(p, tint, style = st)
            }
            OrbitIconKind.PHOTO -> {
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.16f, h * 0.20f),
                    size = Size(w * 0.68f, h * 0.60f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = st,
                )
                drawCircle(tint, w * 0.065f, Offset(w * 0.35f, h * 0.38f))
                val m = Path().apply {
                    moveTo(w * 0.20f, h * 0.72f)
                    lineTo(w * 0.44f, h * 0.48f)
                    lineTo(w * 0.58f, h * 0.62f)
                    lineTo(w * 0.68f, h * 0.52f)
                    lineTo(w * 0.80f, h * 0.72f)
                }
                drawPath(m, tint, style = st)
            }
            OrbitIconKind.FILE -> {
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.16f)
                    lineTo(w * 0.58f, h * 0.16f)
                    lineTo(w * 0.76f, h * 0.34f)
                    lineTo(w * 0.76f, h * 0.84f)
                    lineTo(w * 0.24f, h * 0.84f)
                    close()
                }
                drawPath(p, tint, style = st)
                drawLine(tint, Offset(w * 0.36f, h * 0.50f), Offset(w * 0.64f, h * 0.50f), sw * 0.9f, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.36f, h * 0.66f), Offset(w * 0.58f, h * 0.66f), sw * 0.9f, StrokeCap.Round)
            }
            OrbitIconKind.EDIT -> {
                drawLine(tint, Offset(w * 0.22f, h * 0.78f), Offset(w * 0.74f, h * 0.26f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.62f, h * 0.20f), Offset(w * 0.80f, h * 0.38f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.82f), Offset(w * 0.34f, h * 0.82f), sw, StrokeCap.Round)
            }
        }
    }
}

/** The model selector remains one anchor even when the current model has a long name. */
@Composable
internal fun OrbitTopBar(
    palette: OrbitPalette,
    activeModelName: String,
    activeProfileId: String,
    customProfiles: List<SolSettingsStore.CustomModelProfile>,
    deepseekEffort: String,
    currentAccount: ai.sol.next.auth.SolAccountAuthManager.SolUserAccount? = null,
    modelMenuExpanded: Boolean,
    hasMessages: Boolean,
    onToggleModelMenu: (Boolean) -> Unit,
    onSelectProfile: (String) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onRequestAddCustomModel: () -> Unit,
    onSelectQuickEffort: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onQuickSwitchModelId: (profileId: String, newModelId: String) -> Unit = { _, _ -> },
    onEditCustomProfile: (SolSettingsStore.CustomModelProfile) -> Unit = {},
    trialRemainingLabel: String = "",
    onOpenTrialCredit: () -> Unit = {},
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onOpenVirtualScreen: () -> Unit = {},
    onOpenReportArchive: () -> Unit = {},
    onOpenAccount: () -> Unit,
) {
    var chatMoreOpen by remember { mutableStateOf(false) }
    val displayModelName = solTr(activeModelName, activeModelName)
    val compact = LocalConfiguration.current.screenHeightDp < 460
    val menuLabel = dockText("菜单", "Menu", "Меню")
    val newChatLabel = dockText("发起新对话", "New chat", "Новый чат")
    val moreLabel = dockText("更多操作", "More", "Ещё")
    val accountLabel = currentAccount?.displayName ?: dockText("账号", "Account", "Профиль")
    val motion = !ai.sol.next.ui.theme.SolTheme.reduceMotion
    val arrow by animateFloatAsState(
        if (modelMenuExpanded) 180f else 0f, tween(if (motion) 180 else 0), label = "modelDisclosure",
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 1.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onOpenDrawer,
            modifier = Modifier.size(44.dp).semantics { contentDescription = menuLabel }.testTag("orbit-top-menu"),
        ) { OrbitIcon(OrbitIconKind.MENU, palette.ink, 24.dp) }
        Box(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable { onToggleModelMenu(!modelMenuExpanded) }
                    .semantics { contentDescription = "Sol Next $displayModelName" }
                    .testTag("orbit-model-selector")
                    .heightIn(min = 44.dp).padding(horizontal = 6.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Sol Next",
                        style = SolType.Title.copy(fontSize = 19.sp, lineHeight = 22.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = (-0.45).sp),
                        color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.blue, 15.dp, Modifier.rotate(arrow))
                }
                if (displayModelName.isNotBlank()) Text(
                    text = displayModelName,
                    style = SolType.Body.copy(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }

            // Anchored Model Switcher Dropdown
            OrbitModelDropdownMenu(
                expanded = modelMenuExpanded,
                palette = palette,
                activeProfileId = activeProfileId,
                customProfiles = customProfiles,
                deepseekEffort = deepseekEffort,
                onDismiss = { onToggleModelMenu(false) },
                onSelectProfile = onSelectProfile,
                onDeleteCustomProfile = onDeleteCustomProfile,
                onSelectEffort = onSelectQuickEffort,
                onRequestAddCustomModel = onRequestAddCustomModel,
                onOpenAdvancedModelSettings = onOpenModelSettings,
                onQuickSwitchModelId = onQuickSwitchModelId,
                onEditCustomProfile = onEditCustomProfile,
                trialRemainingLabel = trialRemainingLabel,
                onOpenTrialCredit = onOpenTrialCredit,
            )
        }

        IconButton(
            onClick = onNewChat,
            modifier = Modifier.size(44.dp).semantics { contentDescription = newChatLabel }.testTag("orbit-top-newchat"),
        ) { OrbitIcon(OrbitIconKind.NEW_CHAT, palette.ink, 22.dp) }
        if (hasMessages) Box {
            IconButton(
                onClick = { chatMoreOpen = true },
                modifier = Modifier.size(44.dp).semantics { contentDescription = moreLabel }.testTag("orbit-top-chat-more"),
            ) { OrbitIcon(OrbitIconKind.MORE_HORIZ, palette.ink, 22.dp) }
            androidx.compose.material3.DropdownMenu(
                expanded = chatMoreOpen,
                onDismissRequest = { chatMoreOpen = false },
                shape = RoundedCornerShape(18.dp),
                containerColor = palette.menuBg,
            ) {
                androidx.compose.material3.DropdownMenuItem(
                    leadingIcon = { OrbitIcon(OrbitIconKind.NEW_CHAT, palette.blue) },
                    text = { Text(newChatLabel, color = palette.ink) },
                    onClick = { chatMoreOpen = false; onNewChat() },
                )
                androidx.compose.material3.DropdownMenuItem(
                    leadingIcon = { OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, palette.blue) },
                    text = { Text(dockText("打开后台虚拟屏", "Open virtual display", "Открыть виртуальный экран"), color = palette.ink) },
                    onClick = { chatMoreOpen = false; onOpenVirtualScreen() },
                )
                androidx.compose.material3.DropdownMenuItem(
                    leadingIcon = { OrbitIcon(OrbitIconKind.GRID_LIBRARY, palette.blue) },
                    text = { Text(dockText("报告与文档库", "Reports and files", "Отчёты и файлы"), color = palette.ink) },
                    onClick = { chatMoreOpen = false; onOpenReportArchive() },
                )
            }
        }
        Box(
            modifier = Modifier.size(44.dp).semantics { contentDescription = accountLabel }
                .testTag("orbit-top-avatar").dawnPressable(onClick = onOpenAccount, label = accountLabel),
            contentAlignment = Alignment.Center,
        ) {
            if (currentAccount == null) {
                SolOrbitLogoMark(size = 32.dp)
            } else {
                Box(
                    Modifier.size(34.dp).border(1.dp, OrbitBrandColors.AvatarRingGradient, CircleShape)
                        .padding(3.dp).clip(CircleShape).background(palette.blueContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(currentAccount.avatarInitial.take(2), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        color = palette.onBlueContainer, maxLines = 1)
                }
            }
        }
    }
}

/** Flat `对话 | 任务` mode switcher shares one baseline with Workspace, Virtual Display, and Screen Wall. */
@Composable
internal fun OrbitConversationTools(
    palette: OrbitPalette,
    mode: SolOrbitMode = SolOrbitMode.CHAT,
    onModeChange: (SolOrbitMode) -> Unit = {},
    onWorkspace: () -> Unit,
    onProgress: () -> Unit,
    virtualScreen: SolVirtualScreenStatus? = null,
    isTaskRunning: Boolean = false,
    onOpenVirtualScreen: (() -> Unit)? = null,
    multiVScreenCount: Int = 0,
    onOpenMultiVirtualScreen: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val chatTabLabel = dockText("CLI", "CLI", "CLI")
    val taskTabLabel = dockText("虚拟屏任务", "Virtual task", "Экран")
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        val width = maxWidth
        val density = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val showStatus = virtualScreen != null && onOpenVirtualScreen != null
        val allowMultiLabel = width >= (if (showStatus) 500.dp else 400.dp) * density
        val statusLimit = if (showStatus && width >= 410.dp * density) width * .20f else 44.dp
        val showWorkspaceLabel = width >= 372.dp * density
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // Explicit 1-tap `对话 | 任务` mode switcher — zero guesswork, zero blocking popup!
            Row(
                Modifier
                    .selectableGroup()
                    .keepsKeyboard()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.hairline, RoundedCornerShape(14.dp))
                    .padding(horizontal = 3.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbitModeTab(
                    palette = palette,
                    label = chatTabLabel,
                    selected = mode == SolOrbitMode.CHAT,
                    tag = "orbit-mode-chat",
                    onClick = { onModeChange(SolOrbitMode.CHAT) },
                )
                Spacer(Modifier.width(2.dp))
                OrbitModeTab(
                    palette = palette,
                    label = taskTabLabel,
                    selected = mode == SolOrbitMode.TASK,
                    tag = "orbit-mode-task",
                    onClick = { onModeChange(SolOrbitMode.TASK) },
                )
            }
            Spacer(Modifier.weight(1f))
            val label = if (isTaskRunning) dockText("进度", "Progress", "Ход") else dockText("工作区", "Workspace", "Рабочая")
            Row(
                Modifier
                    .heightIn(min = 44.dp)
                    .testTag("orbit-conversation-tools")
                    .dawnPressable(onClick = if (isTaskRunning) onProgress else onWorkspace, label = label)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                OrbitIcon(if (isTaskRunning) OrbitIconKind.CLOCK else OrbitIconKind.GRID_LIBRARY, palette.blue, 19.dp)
                if (showWorkspaceLabel || isTaskRunning) {
                    Text(
                        label,
                        color = palette.blue,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (showStatus) {
                val app = virtualScreen.appName.takeIf { it.isNotBlank() && !it.contains("虚拟") }
                val active = virtualScreen.active || virtualScreen.ready
                val status = when {
                    virtualScreen.active && app != null -> app
                    virtualScreen.active -> dockText("运行中", "Active", "Активен")
                    virtualScreen.ready -> dockText("已就绪", "Ready", "Готов")
                    else -> dockText("主屏", "Main", "Основной")
                }
                val description = dockText("虚拟屏", "Virtual display", "Виртуальный экран") + " · " + status
                val signal by animateColorAsState(
                    if (isTaskRunning) palette.blue else if (active) palette.green else palette.amber,
                    label = "displaySignal",
                )
                Row(
                    Modifier.heightIn(min = 44.dp).widthIn(min = 44.dp, max = statusLimit)
                        .semantics { contentDescription = description }.testTag("orbit-task-vscreen-pill")
                        .dawnPressable(onClick = onOpenVirtualScreen, label = description)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                ) {
                    Box {
                        OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, palette.ink2, 20.dp)
                        Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape).background(signal)
                            .border(1.dp, palette.bg, CircleShape))
                    }
                    if (statusLimit > 44.dp) {
                        Text(status, fontSize = 13.sp, color = palette.ink2, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    }
                }
            }
            if (onOpenMultiVirtualScreen != null) {
                val label = dockText("多虚拟屏", "Screens", "Экраны")
                val count = multiVScreenCount.takeIf { it > 0 }?.toString()
                val description = if (count == null) label else "$label · $count"
                val tint = if (count == null) palette.ink2 else palette.blue
                Row(
                    Modifier.heightIn(min = 44.dp).widthIn(min = 44.dp, max = if (allowMultiLabel) 122.dp else 54.dp)
                        .semantics { contentDescription = description }.testTag("orbit-screen-wall")
                        .dawnPressable(onClick = onOpenMultiVirtualScreen, label = description)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                ) {
                    OrbitIcon(OrbitIconKind.LAYERS, tint, 20.dp)
                    if (allowMultiLabel || count != null) Text(
                        if (allowMultiLabel) description else count.orEmpty(), color = tint,
                        fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbitModeTab(
    palette: OrbitPalette,
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val duration = if (ai.sol.next.ui.theme.SolTheme.reduceMotion) 0 else 180
    val bg by animateColorAsState(
        if (selected) palette.blue else Color.Transparent,
        tween(duration),
        label = "modePillBg",
    )
    val tint by animateColorAsState(
        if (selected) palette.onBlue else palette.ink2,
        tween(duration),
        label = "modePillInk",
    )
    Box(
        Modifier
            .heightIn(min = 36.dp)
            .widthIn(min = 52.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(bg)
            .selectable(selected, role = Role.Tab) { if (!selected) onClick() }
            .testTag(tag)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 13.5.sp,
            lineHeight = 18.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Sol Next `+` Material 3 `ModalBottomSheet` for attachments and quick OS capabilities.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitPlusToolsBottomSheet(
    palette: OrbitPalette,
    virtualScreenActive: Boolean,
    notificationReadoutEnabled: Boolean,
    onDismiss: () -> Unit,
    onPickPhoto: () -> Unit = {},
    onCircleSearch: () -> Unit = {},
    onAssist: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onOpenVirtualScreen: () -> Unit,
    onToggleLiveVoice: () -> Unit,
    onToggleNotificationReadout: () -> Unit,
    onOpenPhoneCall: () -> Unit,
    onOpenRoutines: () -> Unit,
    onOpenFrontierHub: () -> Unit,
    onOpenReportArchive: () -> Unit,
    onOpenConnectors: () -> Unit,
    onOpenToolbox: () -> Unit,
    onOpenOpenMedia: () -> Unit = {},
    onOpenOpenMap: () -> Unit = {},
    onOpenOfficeWps: () -> Unit = {},
    onOpenMultiVirtualScreen: () -> Unit = {},
    onOpenCcSwitchStudio: () -> Unit = {},
    onOpenMediaGenConfig: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenEssentialApps: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = palette.sheetBg,
        contentColor = palette.ink,
    ) {
        val actions = listOf(
            OrbitSheetAction(OrbitIconKind.PHOTO, dockText("图/视频","Photo/Video","Фото, видео"), onPickPhoto),
            OrbitSheetAction(OrbitIconKind.FILE, dockText("导入文件","Import File","Файл"), onPickFile),
            OrbitSheetAction(OrbitIconKind.VIRTUAL_PHONE,
                if (virtualScreenActive) dockText("虚拟屏中","V-Screen On","Экран активен") else dockText("虚拟屏","V-Screen","Вирт. экран"),
                onOpenVirtualScreen, virtualScreenActive),
            OrbitSheetAction(OrbitIconKind.LAYERS, dockText("多虚拟屏","Screens","Экраны"), onOpenMultiVirtualScreen),
            OrbitSheetAction(OrbitIconKind.MIC, dockText("实时语音","Live Voice","Голос"), onToggleLiveVoice),
            OrbitSheetAction(OrbitIconKind.SPEAKER,
                if (notificationReadoutEnabled) dockText("朗读中","Reading On","Чтение вкл.") else dockText("通知朗读","Readout","Озвучка"),
                onToggleNotificationReadout, notificationReadoutEnabled),
            OrbitSheetAction(OrbitIconKind.PHONE_CALL, dockText("AI 电话","AI Call","ИИ-звонок"), onOpenPhoneCall),
            OrbitSheetAction(OrbitIconKind.CLOCK, dockText("已安排","Scheduled","Расписание"), onOpenRoutines),
        )
        val sections = listOf(
            dockText("工作与资料","Work and files","Работа и файлы") to listOf(
                OrbitSheetAction(OrbitIconKind.BRAIN, dockText("个人助理","Personal assistant","Помощник"),onAssist),
                OrbitSheetAction(OrbitIconKind.SEARCH, dockText("即圈即搜","Circle to search","Обвести и найти"), onCircleSearch),
                OrbitSheetAction(OrbitIconKind.SEARCH, dockText("深度研究","Deep research","Исследования"), onOpenFrontierHub),
                OrbitSheetAction(OrbitIconKind.GRID_LIBRARY, dockText("报告与文档库","Reports and files","Отчёты и файлы"), onOpenReportArchive),
                OrbitSheetAction(OrbitIconKind.FILE, dockText("Sol 办公套件","Sol Office","Офис Sol"), onOpenOfficeWps),
                OrbitSheetAction(OrbitIconKind.PHOTO, dockText("图像与视频生成","Image and video generation","Генерация изображений и видео"), onOpenMediaGenConfig),
                OrbitSheetAction(OrbitIconKind.LAYERS, dockText("连接飞书与微信","Connect Feishu and WeChat","Подключить Feishu и WeChat"), onOpenConnectors),
            ),
            dockText("设备与应用","Devices and apps","Устройства и приложения") to listOf(
                OrbitSheetAction(OrbitIconKind.VIRTUAL_PHONE, dockText("多屏与手动接管","Screen wall and takeover","Экраны и ручное управление"), onOpenMultiVirtualScreen),
                OrbitSheetAction(OrbitIconKind.PHONE_CALL, dockText("常用应用","Essential apps","Основные приложения"), onOpenEssentialApps),
                OrbitSheetAction(OrbitIconKind.PLAY, dockText("音乐与影音","Music and media","Музыка и медиа"), onOpenOpenMedia),
                OrbitSheetAction(OrbitIconKind.SEARCH, dockText("地图与导航","Maps and navigation","Карты и навигация"), onOpenOpenMap),
                OrbitSheetAction(OrbitIconKind.POP_OUT, dockText("车机投屏","Car projection","Экран автомобиля"), onOpenCarDriving),
                OrbitSheetAction(OrbitIconKind.SPEAKER, dockText("蓝牙耳机","Bluetooth audio","Bluetooth-наушники"), onOpenBluetoothHeadset),
                OrbitSheetAction(OrbitIconKind.BRAIN, dockText("电池健康","Battery health","Состояние батареи"), onOpenBatteryHealth),
            ),
            dockText("工具与设置","Tools and settings","Инструменты и настройки") to listOf(
                OrbitSheetAction(OrbitIconKind.TOOLS, dockText("前沿工具箱","Toolbox","Инструменты"), onOpenToolbox),
                OrbitSheetAction(OrbitIconKind.SETTINGS, dockText("模型与 JEV 浏览器","Models and JEV browser","Модели и браузер JEV"), onOpenCcSwitchStudio),
                OrbitSheetAction(OrbitIconKind.GEM, dockText("主题工坊","Themes","Темы"), onOpenThemeStudio),
            ),
        )
        val closeLabel = dockText("关闭", "Close", "Закрыть")
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .navigationBarsPadding().padding(horizontal = 18.dp).padding(bottom = 22.dp).testTag("orbit-plus-sheet")) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(dockText("附件与工具", "Attachments and tools", "Вложения и инструменты"),
                    fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold,
                    color = palette.ink, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = closeLabel }) {
                    OrbitIcon(OrbitIconKind.CLOSE, palette.ink2, 20.dp)
                }
            }
            Spacer(Modifier.height(10.dp))
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                val columns = when {
                    maxWidth >= 704.dp * scale -> 8
                    maxWidth >= 304.dp * scale -> 4
                    else -> 2
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    actions.chunked(columns).forEach { line ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            line.forEach { action ->
                                val active = action.active
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                                        .background(if (active) palette.blueContainer else palette.surfaceHigh)
                                        .dawnPressable(onClick = { onDismiss(); action.open() }, label = action.label, pressedScale = .96f)
                                        .padding(horizontal = 4.dp, vertical = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(contentAlignment = Alignment.Center) {
                                            OrbitIcon(action.icon, if (active) palette.onBlueContainer else palette.blue, 23.dp)
                                            if (active) Box(Modifier.align(Alignment.TopEnd).size(7.dp).clip(CircleShape).background(palette.green))
                                        }
                                        Spacer(Modifier.height(7.dp))
                                        Text(action.label, fontSize = 13.sp, lineHeight = 17.sp, minLines = 2,
                                            color = if (active) palette.onBlueContainer else palette.ink,
                                            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            sections.forEach { (heading, rows) ->
                Text(heading, fontSize = 14.sp, lineHeight = 20.sp, color = palette.blue,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 23.dp, bottom = 7.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                rows.forEach { action ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(10.dp))
                        .clickable { onDismiss(); action.open() }.padding(horizontal = 5.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        OrbitIcon(action.icon, palette.ink2, 21.dp)
                        Text(action.label, fontSize = 15.5.sp, lineHeight = 21.sp, color = palette.ink, modifier = Modifier.weight(1f))
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 15.dp)
                    }
                }
            }
        }
    }
}

private data class OrbitSheetAction(
    val icon: OrbitIconKind,
    val label: String,
    val open: () -> Unit,
    val active: Boolean = false,
)

@Composable
internal fun OrbitSettingsCard(
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    accentTint: Color = Color.Unspecified,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        contentColor = palette.ink,
        border = BorderStroke(.8.dp, if (accentTint == Color.Unspecified) palette.border else accentTint.copy(alpha = .34f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(contentPadding), content = content)
    }
}

/**
 * Live Simultaneous Voice-While-Executing Dock (`边语音边执行任务`).
 * Isolates 60fps waveform animation & amplitude flows in a leaf Canvas composable so sibling controls
 * and the text composer NEVER recompose during continuous voice listening.
 */
@Composable
internal fun OrbitSimultaneousVoiceBar(
    palette: OrbitPalette,
    voiceState: SolLiveVoiceEngine.VoiceState,
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    micMuted: Boolean,
    isTaskRunning: Boolean,
    onToggleMute: () -> Unit,
    onExpandFullScreenLive: () -> Unit,
    onStopVoice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val caption = when {
        voiceState.partialUserText.isNotBlank() -> voiceState.partialUserText
        voiceState.liveAiText.isNotBlank() -> voiceState.liveAiText
        micMuted -> dockText("麦克风已静音", "Mic muted", "Микрофон выключен")
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> dockText("正在播报", "Speaking", "Говорю")
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING -> dockText("正在连接", "Connecting", "Подключение")
        isTaskRunning -> dockText("说话即可调整任务", "Speak to steer", "Уточните задачу")
        else -> dockText("请说话", "Listening", "Слушаю")
    }
    val micLabel = if (micMuted) dockText("取消麦克风静音", "Unmute microphone", "Включить микрофон")
        else dockText("静音麦克风", "Mute microphone", "Выключить микрофон")
    val expandLabel = dockText("展开全屏实时语音", "Expand live voice", "Развернуть голосовой режим")
    val stopLabel = dockText("结束实时语音", "End live voice", "Завершить голосовой режим")
    val compact = LocalConfiguration.current.screenHeightDp < 460
    val shape = RoundedCornerShape(17.dp)
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
            .clip(shape).background(palette.surface).border(.8.dp, palette.border, shape)
            .clickable(onClick = onExpandFullScreenLive).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            .testTag("orbit-simultaneous-voice-bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SimultaneousVoiceWaveformBars(micAmplitudeFlow, aiAmplitudeFlow, micMuted, palette)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            if (!compact) Text(
                if (isTaskRunning) dockText("语音执行中", "Voice task", "Задача голосом")
                else dockText("实时语音", "Live voice", "Голосовой режим"),
                fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                color = palette.blue, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(caption, fontSize = 14.sp, lineHeight = 19.sp, color = palette.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        OrbitVoiceAction(if (micMuted) OrbitIconKind.MIC_OFF else OrbitIconKind.MIC,
            micLabel, if (micMuted) palette.red else palette.ink, onToggleMute)
        OrbitVoiceAction(OrbitIconKind.EXPAND, expandLabel, palette.ink2, onExpandFullScreenLive)
        OrbitVoiceAction(OrbitIconKind.CLOSE, stopLabel, palette.red, onStopVoice, palette.redSoft)
    }
}

@Composable
private fun OrbitVoiceAction(icon: OrbitIconKind, description: String, tint: Color,
    action: () -> Unit, background: Color = Color.Transparent) {
    Box(Modifier.size(44.dp).semantics { contentDescription = description }
        .dawnPressable(onClick = action, label = description), contentAlignment = Alignment.Center) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(background), contentAlignment = Alignment.Center) {
            OrbitIcon(icon, tint, 20.dp)
        }
    }
}

@Composable
private fun SimultaneousVoiceWaveformBars(
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    micMuted: Boolean,
    palette: OrbitPalette,
) {
    val micAmp by micAmplitudeFlow.collectAsState()
    val aiAmp by aiAmplitudeFlow.collectAsState()
    val motion = !ai.sol.next.ui.theme.SolTheme.reduceMotion
    val wavePhase = if (motion && !micMuted) {
        val transition = rememberInfiniteTransition(label = "sim_voice_bars")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
            label = "sim_voice_phase",
        )
    } else null
    val colors = remember(palette) { listOf(palette.blue, palette.blue, OrbitBrandColors.Cyan, OrbitBrandColors.Coral) }
    Canvas(Modifier.size(width = 24.dp, height = 26.dp)) {
        val level = maxOf(micAmp, aiAmp).coerceIn(0f, 1f)
        val phase = wavePhase?.value ?: 0f
        val bars = 4
        val gap = size.width / (bars + 1)
        for (i in 0 until bars) {
            val amp = if (micMuted) {
                0.18f
            } else {
                (0.28f + 0.55f * (0.5f + 0.5f * sin(phase + i * 1.15f)) * (0.45f + level * 0.9f)).coerceIn(0.18f, 0.92f)
            }
            val barH = size.height * amp
            val x = gap * (i + 1)
            drawLine(
                color = if (micMuted) palette.ink3 else colors[i % colors.size],
                start = Offset(x, (size.height - barH) / 2f),
                end = Offset(x, (size.height + barH) / 2f),
                strokeWidth = 3.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

internal data class MentionTokenMatch(
    val triggerStart: Int,
    val tokenEnd: Int,
    val query: String,
)

/**
 * Finds an active `@` or `＠` mention token ending at [cursorPos] without false-triggering on email addresses.
 * Supports mid-sentence cursor insertion and live CJK/ASCII filtering (e.g. `@代码`, `＠写`).
 */
internal fun findActiveMentionToken(text: CharSequence, cursorPos: Int): MentionTokenMatch? {
    val len = text.length
    if (len == 0) return null
    val end = cursorPos.coerceIn(0, len)
    if (end == 0) return null

    var idx = end - 1
    val minScan = (end - 16).coerceAtLeast(0)
    while (idx >= minScan) {
        val ch = text[idx]
        if (ch.isWhitespace()) return null
        if (ch == '@' || ch == '＠') {
            val prev = if (idx > 0) text[idx - 1] else null
            val isEmailLike = prev != null && (
                prev in 'A'..'Z' ||
                    prev in 'a'..'z' ||
                    prev in '0'..'9' ||
                    prev == '.' ||
                    prev == '_' ||
                    prev == '-'
                )
            if (isEmailLike) return null
            val query = text.subSequence(idx + 1, end).toString()
            return MentionTokenMatch(triggerStart = idx, tokenEnd = end, query = query)
        }
        idx--
    }
    return null
}

/**
 * Process-local composer prefill channel so external `ACTION_SEND` / `EXTRA_TEXT` / `EXTRA_INITIAL_INTENT`
 * safely populate the input bar for user review instead of auto-executing tasks without consent.
 */
object SolComposerPrefillBus {
    private val _pending = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, String>?>(null)
    val pending: kotlinx.coroutines.flow.StateFlow<Pair<Long, String>?> = _pending
    private var seq = 0L

    fun requestPrefill(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        seq += 1L
        _pending.value = seq to clean
    }

    fun consume(id: Long) {
        if (_pending.value?.first == id) {
            _pending.value = null
        }
    }
}

/**
 * High-performance Material 3 Floating Composer backed by native Android `EditText` (`EditableInputConnection`):
 * - Zero parent recomposition on every CJK IME keystroke / pinyin candidate update.
 * - Clears `IME_FLAG_NO_ENTER_ACTION` so Doubao/Sogou/WeType/Gboard always display the Send action button.
 * - Preserves `ArrowKeyMovementMethod` so cursor handles, text selection, and copy/paste work natively.
 * - Tracks `onSelectionChanged` so `@` / `＠` mention offsets stay exact after moving the cursor.
 * - Uses `rememberUpdatedState` for send/attachment callbacks so IME actions never invoke stale closures.
 */
@Composable
internal fun OrbitBottomComposer(
    palette: OrbitPalette,
    onSendText: (String) -> Unit,
    onStopTask: () -> Unit,
    isTaskRunning: Boolean,
    voiceActive: Boolean,
    onPlusClick: () -> Unit,
    onMicToggleInChat: () -> Unit,
    onOpenOrbitVoice: () -> Unit,
    activeAgentName: String? = null,
    onClearActiveAgent: () -> Unit = {},
    agents: List<SolAgentPersonaStore.SolAgentPersona> = emptyList(),
    onSelectAgentByMention: (String) -> Unit = {},
    attachedImage: Bitmap? = null,
    attachedImageBusy: Boolean = false,
    attachedFileName: String? = null,
    attachedFileSizeLabel: String? = null,
    onRemoveAttachedImage: () -> Unit = {},
    onRemoveAttachedFile: () -> Unit = {},
    placeholder: String = "问问 Sol Next",
    modifier: Modifier = Modifier,
) {
    // Native Android EditText (`EditableInputConnection`) inside AndroidView:
    // Eliminates Compose 1.7 `BasicTextField(TextFieldState)` / `StatelessInputConnection` composing deadlocks
    // on Doubao IME (豆包输入法), Sogou, WeType, Baidu, iFlytek, Samsung Honeyboard, Gboard, Trime & Fcitx5!
    val photoDraft=LocalPhotoDraft.current
    val removeScreen=LocalScreenAttachment.current
    var draftText by remember(photoDraft) { mutableStateOf(photoDraft?.text.orEmpty()) }
    var draftCursor by remember(photoDraft) { mutableStateOf(0) }
    var editTextRef by remember(photoDraft) { mutableStateOf<android.widget.EditText?>(null) }
    val hasText = draftText.isNotBlank()
    val hasAttachment = attachedImage != null || !attachedFileName.isNullOrBlank()
    val canSend = hasText || hasAttachment

    val currentOnSendText by rememberUpdatedState(onSendText)
    val currentHasAttachment by rememberUpdatedState(hasAttachment)
    val blocked by rememberUpdatedState(attachedImageBusy || (removeScreen!=null && attachedImage!=null))

    fun dispatchSend() {
        if(blocked || (photoDraft?.busy ?: 0)>0) return
        val liveRaw = editTextRef?.text?.toString() ?: draftText
        val clean = liveRaw.trim()
        if (clean.isNotEmpty() || currentHasAttachment) {
            // A permission/circle-search recovery can leave a pending restore
            // token. Sending the current text consumes that token so a late
            // recomposition cannot insert the just-sent prompt again.
            photoDraft?.restoreText = null
            photoDraft?.text = ""
            editTextRef?.let { et ->
                SolImeFocusHelper.clearEditTextSafely(et)
            }
            draftText = ""
            draftCursor = 0
            currentOnSendText(clean)
        }
    }

    val currentDispatchSend by rememberUpdatedState(::dispatchSend)
    LaunchedEffect(photoDraft?.restoreText,editTextRef,photoDraft) {
        val restore=photoDraft?.restoreText ?: return@LaunchedEffect
        val editor=editTextRef ?: return@LaunchedEffect
        if(editor.text.isNullOrEmpty() && restore.isNotBlank()){editor.setText(restore);editor.setSelection(editor.text.length)}
        photoDraft.restoreText=null
    }

    val pendingPrefill by SolComposerPrefillBus.pending.collectAsState()
    LaunchedEffect(pendingPrefill, editTextRef) {
        val item = pendingPrefill ?: return@LaunchedEffect
        val et = editTextRef ?: return@LaunchedEffect
        if (!et.isAttachedToWindow) {
            kotlinx.coroutines.delay(16L)
            if (!et.isAttachedToWindow) return@LaunchedEffect
        }
        val (prefillId, prefillText) = item
        val existing = et.text?.toString().orEmpty()
        val nextText = if (existing.isBlank()) prefillText else "$existing\n$prefillText"
        et.setText(nextText)
        et.setSelection(et.text?.length ?: 0)
        draftText = nextText
        draftCursor = nextText.length
        SolComposerPrefillBus.consume(prefillId)
    }

    var focused by remember { mutableStateOf(false) }
    val compact = LocalConfiguration.current.screenHeightDp < 460
    val shape = RoundedCornerShape(21.dp)
    val duration = if (ai.sol.next.ui.theme.SolTheme.reduceMotion) 0 else 170
    val outline by animateColorAsState(
        when {
            focused -> palette.blue.copy(alpha = .74f)
            voiceActive -> palette.blue.copy(alpha = .51f)
            else -> palette.border
        }, tween(duration), label = "composerFocus",
    )
    val attachedImgBitmap = remember(attachedImage) {
        attachedImage?.takeIf { !it.isRecycled }?.let { runCatching { it.asImageBitmap() }.getOrNull() }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .keepsKeyboard(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if(!hasAttachment && draftText.startsWith("/") && draftText.length<30 && draftText.none{it.isWhitespace()}) {
            val options=listOf(
                "/termux" to dockText("内置终端","Termux shell","Терминал"),
                "/recall" to dockText("任务档案","Task archive","Архив задач"),
                "/hub" to dockText("插件工作台","Plugin workspace","Плагины"),
                "/handoff" to dockText("应用互联","App handoff","Передача"),
                "/plan" to dockText("规划","Plan","План"),
                "/resume" to dockText("继续会话","Resume","Продолжить"),
                "/steps" to dockText("步骤","Steps","Шаги"),
                "/review" to dockText("审阅变更","Review","Изменения"),
                "/assist" to dockText("个人助理","Personal assistant","Помощник"),
                "/brief" to dockText("今日简报","Daily brief","Сводка дня"),
                "/circle" to dockText("即圈即搜","Circle search","Поиск по фото"),
                "/screens" to dockText("虚拟屏","Screens","Экраны"),
                "/skills" to dockText("技能","Skills","Навыки"),
                "/plugins" to dockText("插件","Plugins","Плагины"),
                "/workspace" to dockText("工作区","Workspace","Рабочая область"),
                "/mcp" to dockText("MCP 服务","MCP servers","Серверы MCP"),
                "/projects" to dockText("项目","Projects","Проекты"),
                "/results" to dockText("成果","Results","Результаты"),
                "/status" to dockText("进度","Progress","Ход задачи"),
                "/followups" to dockText("跟进","Follow-ups","Ожидание"),
                "/memory" to dockText("记忆","Memory","Память"),
                "/automate" to dockText("自动化","Automations","Автоматизация"),
                "/duty" to dockText("值守","Inbox","Дежурство"),
            ).filter{it.first.startsWith(draftText,true)}
            if(options.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("sol-quick-commands"),
                horizontalArrangement=Arrangement.spacedBy(7.dp)){
                options.forEach{(command,label)->
                    Surface(onClick={
                        editTextRef?.let { SolImeFocusHelper.clearEditTextSafely(it) }
                        draftText="";draftCursor=0;currentOnSendText(command)
                    },shape=RoundedCornerShape(14.dp),color=palette.blueContainer) {
                        Column(Modifier.padding(horizontal=14.dp,vertical=7.dp)){
                            Text(label,fontSize=13.sp,color=palette.ink,fontWeight=FontWeight.Medium)
                            Text(command,fontSize=11.sp,color=palette.blue)
                        }
                    }
                }
            }
        }
        // Isolated leaf composable for `@` / `＠` quick-mention strip -> zero parent recomposition while typing!
        if (agents.isNotEmpty()) {
            ComposerMentionStrip(
                palette = palette,
                draftText = draftText,
                cursorPos = draftCursor,
                agents = agents,
                onStripMentionToken = { start, end ->
                    val et = editTextRef
                    val editable = et?.text
                    if (editable != null) {
                        val safeStart = start.coerceIn(0, editable.length)
                        val safeEnd = end.coerceIn(safeStart, editable.length)
                        editable.delete(safeStart, safeEnd)
                        et.setSelection(safeStart.coerceIn(0, editable.length))
                    } else {
                        val safeStart = start.coerceIn(0, draftText.length)
                        val safeEnd = end.coerceIn(safeStart, draftText.length)
                        draftText = draftText.removeRange(safeStart, safeEnd)
                        draftCursor = safeStart
                    }
                },
                onSelectAgentByMention = onSelectAgentByMention,
            )
        }

        if(removeScreen!=null && attachedImage!=null) {
            androidx.compose.material3.TextButton(onClick=removeScreen) {
                Text(dockText("移除待处理截屏后发送所选图片","Remove the pending screenshot to send photos","Удалите ожидающий снимок, чтобы отправить фото"))
            }
        }
        if(!photoDraft?.warning.isNullOrBlank()) Text(photoDraft?.warning.orEmpty(),color=palette.amber,fontSize=13.sp)
        // Inline attachment preview strip (photos & imported documents right above the composer)
        if (attachedImgBitmap != null || attachedImageBusy || !attachedFileName.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (photoDraft!=null && photoDraft.images.isNotEmpty()) {
                    ComposerPhotoStrip(photoDraft)
                } else if (attachedImgBitmap != null) {
                    val imgPreviewDesc = solTr("已选图片预览", "Selected image preview")
                    val removeImgDesc = solTr("移除已选图片", "Remove selected image")
                    Box(modifier = Modifier.size(64.dp)) {
                        Image(
                            bitmap = attachedImgBitmap,
                            contentDescription = imgPreviewDesc,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .border(1.dp, palette.border, RoundedCornerShape(14.dp)),
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(3.dp)
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color(0xC5182645))
                                .clickable(onClick = onRemoveAttachedImage)
                                .semantics { contentDescription = removeImgDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            OrbitIcon(OrbitIconKind.CLOSE, Color(0xFFFFFFFF), 11.dp)
                        }
                    }
                }
                if (attachedImageBusy) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                    ) {
                        Text(
                            text = solTr("正在解析图片…", "Analyzing image…"),
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink2,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
                if (!attachedFileName.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.FILE, palette.blue, 16.dp)
                            Column(Modifier.widthIn(max = 206.dp)) {
                                Text(
                                    text = attachedFileName,
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!attachedFileSizeLabel.isNullOrBlank()) {
                                    Text(
                                        text = attachedFileSizeLabel,
                                        style = SolType.Micro.copy(fontSize = 10.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                            }
                            val removeFileDesc = solTr("移除已导入文件", "Remove imported file")
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onRemoveAttachedFile)
                                    .semantics { contentDescription = removeFileDesc },
                                contentAlignment = Alignment.Center,
                            ) {
                                OrbitIcon(OrbitIconKind.CLOSE, palette.ink3, 12.dp)
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = if (palette.isDark) 2.dp else 5.dp,
                    shape = shape,
                    ambientColor = Color(0x23172D60),
                    spotColor = Color(0x30172D60),
                )
                .clip(shape)
                .background(palette.composerBg)
                .border(if (focused) 1.25.dp else 1.dp, outline, shape)
                .padding(horizontal = 7.dp, vertical = if (compact) 4.dp else 7.dp)
                .testTag("orbit-bottom-composer"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!activeAgentName.isNullOrBlank()) {
                val clearAgent = dockText("退出当前智能体", "Clear active agent", "Отключить агента")
                Row(
                    Modifier.fillMaxWidth().padding(start = 10.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OrbitIcon(OrbitIconKind.GEM, palette.blue, 17.dp)
                    Text(activeAgentName, color = palette.blue, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = onClearActiveAgent, modifier = Modifier.size(36.dp)
                        .semantics { contentDescription = clearAgent }) {
                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink2, 16.dp)
                    }
                }
                Box(Modifier.fillMaxWidth().height(.8.dp).background(palette.hairline))
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val plusLabel = dockText("添加附件与工具", "Add attachments and tools", "Вложения и инструменты")
                Box(
                    Modifier.size(44.dp).semantics { contentDescription = plusLabel }
                        .dawnPressable(onClick = onPlusClick, label = plusLabel).testTag("orbit-composer-plus"),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbitIcon(OrbitIconKind.PLUS, palette.ink, 23.dp)
                }

                // Center: Native Android EditText (`EditableInputConnection`) -> 100% universal compatibility with
                // Doubao IME (豆包), WeType, Sogou, Baidu, iFlytek, Samsung Honeyboard, Gboard, Trime & Fcitx5!
                val inkArgb = palette.ink.toArgb()
                val hintArgb = palette.ink3.toArgb()
                val cursorArgb = palette.blue.toArgb()
                val appliedCursorArgb = remember { intArrayOf(0) }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp, max = if (compact) 78.dp else 132.dp)
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    androidx.compose.runtime.key(photoDraft) {
                    AndroidView(
                        factory = { ctx ->
                            object : LongComposerEditText(ctx) {
                                override fun onCreateInputConnection(
                                    outAttrs: android.view.inputmethod.EditorInfo,
                                ): android.view.inputmethod.InputConnection? {
                                    val ic = super.onCreateInputConnection(outAttrs)
                                    // Clear IME_FLAG_NO_ENTER_ACTION so Doubao/Sogou/WeType/Gboard keep Send action on multiline input.
                                    outAttrs.imeOptions = outAttrs.imeOptions and
                                        android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv()
                                    return ic
                                }

                                override fun onSelectionChanged(selStart: Int, selEnd: Int) {
                                    super.onSelectionChanged(selStart, selEnd)
                                    val safeCursor = selEnd.coerceAtLeast(0)
                                    if (draftCursor != safeCursor) {
                                        draftCursor = safeCursor
                                    }
                                }
                            }.apply {
                                background = null
                                setPadding(0, 6, 0, 6)
                                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16.5f)
                                setTextColor(inkArgb)
                                setHintTextColor(hintArgb)
                                SolImeFocusHelper.applyCursorAndHighlightColor(this, cursorArgb)
                                appliedCursorArgb[0] = cursorArgb
                                hint = placeholder
                                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                                // AOSP rule: set inputType FIRST, then isSingleLine / minLines / maxLines / movementMethod / imeOptions!
                                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                                isSingleLine = false
                                minLines = 1
                                maxLines = 5
                                isVerticalScrollBarEnabled = true
                                // Keep ArrowKeyMovementMethod so cursor waterdrop handles, text selection & copy/paste work cleanly.
                                movementMethod = android.text.method.ArrowKeyMovementMethod.getInstance()
                                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND or
                                    android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                                isFocusable = true
                                isFocusableInTouchMode = true
                                addTextChangedListener(object : android.text.TextWatcher {
                                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                    override fun afterTextChanged(s: android.text.Editable?) {
                                        // Pure read-only mirror (NEVER mutates Editable during IME composition!)
                                        mirrorDraft { txt,cursor ->
                                            photoDraft?.text=txt
                                            if (draftText != txt) draftText = txt
                                            draftCursor = cursor
                                        }
                                    }
                                })
                                setOnEditorActionListener { _, actionId, _ ->
                                    // Never hijack soft-keyboard newlines on multiline composer; only submit on explicit SEND/DONE IME action!
                                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                                        actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                                    ) {
                                        currentDispatchSend()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                setOnKeyListener { _, keyCode, event ->
                                    // Hardware Ctrl+Enter submits cleanly while soft-keyboard Enter inserts newlines
                                    if (keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                                        event.action == android.view.KeyEvent.ACTION_DOWN &&
                                        event.isCtrlPressed
                                    ) {
                                        currentDispatchSend()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                setOnFocusChangeListener { v, hasFocus ->
                                    focused = hasFocus
                                    if (hasFocus && v is android.widget.EditText) {
                                        SolImeFocusHelper.ensureDisplay0ImeReady(
                                            app = v.context.applicationContext as? ai.sol.next.SolNextApp,
                                            editText = v,
                                            forceShowIme = true,
                                        )
                                    }
                                }
                                setOnClickListener { v ->
                                    if (v is android.widget.EditText) {
                                        SolImeFocusHelper.ensureDisplay0ImeReady(
                                            app = v.context.applicationContext as? ai.sol.next.SolNextApp,
                                            editText = v,
                                            forceShowIme = true,
                                        )
                                    }
                                }
                                if(draftText.isNotEmpty()) { setText(draftText);setSelection(text.length) }
                                editTextRef = this
                            }
                        },
                        update = { et ->
                            editTextRef = et
                            if (et.currentTextColor != inkArgb) et.setTextColor(inkArgb)
                            if (et.currentHintTextColor != hintArgb) et.setHintTextColor(hintArgb)
                            if (appliedCursorArgb[0] != cursorArgb) {
                                SolImeFocusHelper.applyCursorAndHighlightColor(et, cursorArgb)
                                appliedCursorArgb[0] = cursorArgb
                            }
                            if (et.hint?.toString() != placeholder) et.hint = placeholder
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("orbit-composer-input"),
                    )
                    }
                }

                val voiceLabel = dockText("实时语音", "Live voice", "Голосовой режим")
                Box(
                    Modifier.size(44.dp).semantics { contentDescription = voiceLabel }
                        .dawnPressable(onClick = onMicToggleInChat, label = voiceLabel)
                        .testTag("orbit-composer-mic"),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbitIcon(OrbitIconKind.MIC, if (voiceActive) palette.blue else palette.ink2, 22.dp)
                    if (voiceActive) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(6.dp)
                        .clip(CircleShape).background(palette.green))
                }
                val stop = isTaskRunning && !canSend
                val actionLabel = when {
                    canSend -> dockText("发送", "Send", "Отправить")
                    stop -> dockText("停止", "Stop", "Остановить")
                    else -> dockText("全屏实时语音", "Full-screen live voice", "Голосовой режим на весь экран")
                }
                val action: () -> Unit = when {
                    canSend -> ::dispatchSend
                    stop -> onStopTask
                    else -> onOpenOrbitVoice
                }
                val actionColor by animateColorAsState(
                    when {
                        stop -> palette.redSoft
                        canSend || voiceActive -> palette.blue
                        else -> palette.liveBtnBg
                    }, tween(duration), label = "composerAction",
                )
                val tag = when {
                    canSend -> "orbit-composer-send"
                    stop -> "orbit-composer-stop"
                    else -> "orbit-composer-live"
                }
                Box(
                    Modifier.size(44.dp).semantics { contentDescription = actionLabel }
                        .dawnPressable(onClick = action, label = actionLabel, pressedScale = .91f)
                        .testTag(tag),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(14.dp)).background(actionColor),
                        contentAlignment = Alignment.Center) {
                        when {
                            canSend -> OrbitIcon(OrbitIconKind.SEND, palette.onBlue, 22.dp)
                            stop -> OrbitIcon(OrbitIconKind.STOP, palette.red, 18.dp)
                            else -> OrbitLiveGlyph(if (voiceActive) palette.onBlue else palette.liveBtnIcon, 24.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerMentionStrip(
    palette: OrbitPalette,
    draftText: String,
    cursorPos: Int,
    agents: List<SolAgentPersonaStore.SolAgentPersona>,
    onStripMentionToken: (start: Int, end: Int) -> Unit,
    onSelectAgentByMention: (String) -> Unit,
) {
    val match = remember(draftText, cursorPos) {
        findActiveMentionToken(draftText, cursorPos.coerceIn(0, draftText.length))
    } ?: return
    val matchedAgents = remember(agents, match.query) {
        val q = match.query.trim().lowercase()
        if (q.isEmpty()) {
            agents.take(8)
        } else {
            agents.filter {
                it.name.lowercase().contains(q) ||
                    it.subtitle.lowercase().contains(q) ||
                    it.category.lowercase().contains(q)
            }.take(8)
        }
    }
    if (matchedAgents.isEmpty()) return

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        matchedAgents.forEach { ag ->
            Surface(
                onClick = {
                    val curMatch = findActiveMentionToken(draftText, cursorPos.coerceIn(0, draftText.length))
                    if (curMatch != null) {
                        onStripMentionToken(curMatch.triggerStart, curMatch.tokenEnd)
                    }
                    onSelectAgentByMention(ag.id)
                },
                shape = RoundedCornerShape(12.dp),
                color = palette.blueContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    OrbitIcon(OrbitIconKind.GEM, palette.onBlueContainer, 13.dp)
                    Text(
                        text = "@${ag.name}",
                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * VisionOS 9.5.1 liquid-glass segmented switcher used by CC-Switch Studio & new v9.5.2 workbenches.
 */
@Composable
internal fun OrbitObsidianSegmentBar(
    palette: OrbitPalette,
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(15.dp),
        color = palette.surfaceHigh,
        border = BorderStroke(0.5.dp, palette.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                Surface(
                    onClick = { onSelect(idx) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (active) palette.blue else Color.Transparent,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = label,
                        style = SolType.Micro.copy(
                            fontSize = 12.5.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (active) palette.onBlue else palette.ink2,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
        }
    }
}
