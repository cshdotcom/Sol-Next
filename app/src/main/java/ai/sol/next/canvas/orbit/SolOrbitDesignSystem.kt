/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.canvas.v8.SolVirtualScreenStatus
import ai.sol.next.canvas.v8.dawnPressable
import ai.sol.next.i18n.solTr
import ai.sol.next.personal.SolAgentPersonaStore
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.graphics.Sol3DSculptedIconBadge
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.graphics.sol3DFresnelRimBrush
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import ai.sol.next.ui.theme.keepsKeyboard
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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
    val GoogleBlue = Color(0xFFE05282)
    val DeepBlue = Color(0xFFC83E6B)
    val SendBlue = Color(0xFFD64575)
    val Violet = Color(0xFFC468A8)
    val Coral = Color(0xFFF07B8B)
    val Cyan = Color(0xFFFF9EBF)
    val EndRed = Color(0xFFE0485A)

    val SparkleGradient: Brush = Brush.linearGradient(
        colors = listOf(Color(0xFFE85C8B), Color(0xFFF48BA9), Color(0xFFD96BA8)),
    )

    val AvatarRingGradient: Brush = Brush.sweepGradient(
        colors = listOf(
            Color(0xFFE85C8B),
            Color(0xFFF7A1B9),
            Color(0xFFF5B895),
            Color(0xFFD96BA8),
            Color(0xFFE85C8B),
        ),
    )
}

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
                    colors = listOf(Color(0xFF4285F4), Color(0xFF7B68EE), Color(0xFF9B72CB), Color(0xFFD96570)),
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
        val sw = (w * 0.082f).coerceIn(1.45.dp.toPx(), 2.2.dp.toPx())
        val st = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            OrbitIconKind.MENU -> {
                // Sleek 2-bar menu glyph (`=`)
                drawLine(tint, Offset(w * 0.15f, h * 0.38f), Offset(w * 0.85f, h * 0.38f), sw * 1.05f, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.15f, h * 0.62f), Offset(w * 0.85f, h * 0.62f), sw * 1.05f, StrokeCap.Round)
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
                // Smooth open-arc compose bubble + diagonal pen
                drawArc(
                    tint,
                    startAngle = 15f,
                    sweepAngle = 250f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.22f),
                    size = Size(w * 0.66f, h * 0.64f),
                    style = st,
                )
                drawLine(tint, Offset(w * 0.46f, h * 0.54f), Offset(w * 0.82f, h * 0.18f), sw, StrokeCap.Round)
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

/**
 * Sol Next Material 3 Top App Bar:
 * `[=]   Sol Next DeepSeek Flash ⌄    [✎] [Original Orbit Logo Avatar]`
 * Tapping `Sol Next DeepSeek Flash ⌄` opens the anchored rounded Material 3 Model Dropdown Card.
 */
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
    val avatarRingBrush = remember(palette.blue, palette.chatBottomGlow, palette.taskBottomGlow) {
        Brush.sweepGradient(
            colors = listOf(
                palette.blue,
                palette.chatBottomGlow,
                palette.taskBottomGlow,
                palette.blue.copy(alpha = 0.72f),
                palette.blue,
            ),
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left: Sleek 2-line Menu button (`=`)
        IconButton(
            onClick = onOpenDrawer,
            modifier = Modifier
                .size(40.dp)
                .semantics { contentDescription = "Menu" }
                .testTag("orbit-top-menu"),
        ) {
            OrbitIcon(OrbitIconKind.MENU, palette.ink, 21.dp)
        }

        Spacer(Modifier.width(4.dp))

        // Top-Left Single-Line Inline Model Selector (`Sol Next <Model> ⌄`) + Anchored Dropdown Card
        Box(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onToggleModelMenu(!modelMenuExpanded) }
                    .padding(horizontal = 6.dp, vertical = 6.dp)
                    .semantics { contentDescription = "Sol Next $displayModelName" }
                    .testTag("orbit-model-selector"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = "Sol Next",
                    style = SolType.Title.copy(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Normal,
                        letterSpacing = (-0.2).sp,
                    ),
                    color = palette.ink,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    text = displayModelName,
                    style = SolType.Title.copy(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Normal,
                        letterSpacing = (-0.2).sp,
                    ),
                    color = palette.ink3,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                OrbitIcon(
                    kind = if (modelMenuExpanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    tint = palette.ink2,
                    size = 15.dp,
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

        // Right 1: New Chat / Active Chat Paired Pill
        if (hasMessages) {
            Row(
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(palette.surface.copy(alpha = if (palette.isDark) 0.9f else 0.85f))
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onNewChat,
                    modifier = Modifier
                        .size(36.dp)
                        .semantics { contentDescription = "New Chat" }
                        .testTag("orbit-top-newchat"),
                ) {
                    OrbitIcon(OrbitIconKind.NEW_CHAT, palette.ink, 19.dp)
                }
                Box {
                    IconButton(
                        onClick = { chatMoreOpen = true },
                        modifier = Modifier
                            .size(36.dp)
                            .semantics { contentDescription = "More" }
                            .testTag("orbit-top-chat-more"),
                    ) {
                        OrbitIcon(OrbitIconKind.MORE_HORIZ, palette.ink, 18.dp)
                    }
                    androidx.compose.material3.DropdownMenu(
                        expanded = chatMoreOpen,
                        onDismissRequest = { chatMoreOpen = false },
                        shape = RoundedCornerShape(18.dp),
                        containerColor = palette.menuBg,
                    ) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(solTr("发起新对话", "New Chat"), fontSize = 14.sp, color = palette.ink) },
                            onClick = { chatMoreOpen = false; onNewChat() },
                        )
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(solTr("打开后台虚拟屏", "Open Virtual Display"), fontSize = 14.sp, color = palette.ink) },
                            onClick = { chatMoreOpen = false; onOpenVirtualScreen() },
                        )
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(solTr("查看报告与文档库", "View Report Archive"), fontSize = 14.sp, color = palette.ink) },
                            onClick = { chatMoreOpen = false; onOpenReportArchive() },
                        )
                    }
                }
            }
        } else {
            IconButton(
                onClick = onNewChat,
                modifier = Modifier
                    .size(40.dp)
                    .semantics { contentDescription = "New Chat" }
                    .testTag("orbit-top-newchat"),
            ) {
                OrbitIcon(OrbitIconKind.TEMP_CHAT, palette.ink, 21.dp)
            }
        }

        Spacer(Modifier.width(4.dp))

        // Right 2: Circular Avatar preserving Sol Next's original Orbit Logo with theme-harmonized ring
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .border(1.7.dp, avatarRingBrush, CircleShape)
                .padding(2.5.dp)
                .clip(CircleShape)
                .background(if (currentAccount != null) palette.blueContainer else palette.menuBg)
                .clickable(onClick = onOpenAccount)
                .semantics {
                    contentDescription = if (currentAccount != null) {
                        currentAccount.displayName
                    } else {
                        "Account"
                    }
                }
                .testTag("orbit-top-avatar"),
            contentAlignment = Alignment.Center,
        ) {
            if (currentAccount != null) {
                Text(
                    text = currentAccount.avatarInitial.take(2),
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.onBlueContainer,
                    maxLines = 1,
                )
            } else {
                SolOrbitLogoMark(size = 26.dp)
            }
        }
    }
}

/**
 * Floating Mode Pill Switcher (`对话` | `任务`), centered directly above the floating pill composer,
 * with a live 1-tap Virtual Screen / Accessibility status pill when Task Mode is active.
 */
@Composable
internal fun OrbitModeSwitcherPills(
    palette: OrbitPalette,
    mode: SolOrbitMode,
    onSelectMode: (SolOrbitMode) -> Unit,
    virtualScreen: SolVirtualScreenStatus? = null,
    isTaskRunning: Boolean = false,
    onOpenVirtualScreen: (() -> Unit)? = null,
    multiVScreenCount: Int = 0,
    onOpenMultiVirtualScreen: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbitModePillTab(
                    palette = palette,
                    label = globalCopy.modeChat,
                    selected = mode == SolOrbitMode.CHAT,
                    onClick = { onSelectMode(SolOrbitMode.CHAT) },
                    tag = "orbit-mode-chat",
                )
                OrbitModePillTab(
                    palette = palette,
                    label = globalCopy.modeTask,
                    selected = mode == SolOrbitMode.TASK,
                    onClick = { onSelectMode(SolOrbitMode.TASK) },
                    tag = "orbit-mode-task",
                )
                if (onOpenMultiVirtualScreen != null) {
                    Spacer(Modifier.width(4.dp))
                    Surface(
                        onClick = onOpenMultiVirtualScreen,
                        shape = SolShapes.Pill,
                        color = if (multiVScreenCount > 0) palette.blueContainer else palette.surfaceHigh.copy(alpha = 0.85f),
                        border = BorderStroke(
                            0.6.dp,
                            if (multiVScreenCount > 0) palette.blue.copy(alpha = 0.35f) else palette.hairline,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OrbitIcon(
                                kind = OrbitIconKind.VIRTUAL_PHONE,
                                tint = if (multiVScreenCount > 0) palette.blue else palette.ink2,
                                size = 13.dp,
                            )
                            val multiLabel = solTr("多虚拟屏", "Multi-Screen")
                            Text(
                                text = if (multiVScreenCount > 0) "$multiLabel·$multiVScreenCount" else multiLabel,
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = if (multiVScreenCount > 0) palette.onBlueContainer else palette.ink2,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }

            if (mode == SolOrbitMode.TASK && virtualScreen != null && onOpenVirtualScreen != null) {
                val cleanApp = virtualScreen.appName.takeIf { it.isNotBlank() && !it.contains("虚拟") }
                val isVdReadyOrActive = virtualScreen.active || virtualScreen.ready
                val statusText = when {
                    virtualScreen.active && cleanApp != null -> solTr("独立虚拟屏 · $cleanApp", "Virtual Display · $cleanApp")
                    virtualScreen.active -> solTr("独立虚拟屏运行中", "Virtual Display Active")
                    virtualScreen.ready -> solTr("独立虚拟屏就绪", "Virtual Display Ready")
                    else -> solTr("主屏无障碍模式", "Main Screen Accessibility")
                }
                val dotColor = when {
                    isTaskRunning -> palette.blue
                    isVdReadyOrActive -> palette.green
                    else -> palette.amber
                }
                val pillBg = when {
                    isVdReadyOrActive -> palette.greenSoft.copy(alpha = if (palette.isDark) 0.85f else 0.92f)
                    else -> palette.surface.copy(alpha = if (palette.isDark) 0.92f else 0.90f)
                }
                Surface(
                    onClick = onOpenVirtualScreen,
                    shape = SolShapes.Pill,
                    color = pillBg,
                    border = BorderStroke(
                        0.75.dp,
                        if (isVdReadyOrActive) palette.green.copy(alpha = 0.35f) else palette.border,
                    ),
                    modifier = Modifier
                        .semantics { contentDescription = statusText }
                        .testTag("orbit-task-vscreen-pill"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            Modifier
                                .size(6.5.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = statusText,
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (isVdReadyOrActive) palette.green else palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                        OrbitIcon(
                            kind = OrbitIconKind.CHEVRON_RIGHT,
                            tint = if (isVdReadyOrActive) palette.green else palette.ink3,
                            size = 12.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitModePillTab(
    palette: OrbitPalette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
) {
    val bg by animateColorAsState(
        targetValue = when {
            selected && !palette.isDark -> palette.menuBg
            selected && palette.isDark -> palette.surfaceHigh
            else -> Color.Transparent
        },
        animationSpec = tween(180),
        label = "orbit_mode_tab_bg",
    )
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = bg,
        border = if (selected) {
            BorderStroke(
                0.9.dp,
                sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.border),
            )
        } else {
            null
        },
        shadowElevation = if (selected && !palette.isDark) 4.dp else 0.dp,
        modifier = Modifier.testTag(tag),
    ) {
        Text(
            text = label,
            style = SolType.Body.copy(
                fontSize = 14.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (selected) palette.ink else palette.ink2,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 18.dp)
                .testTag("orbit-plus-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top horizontal large rounded-square attachment & quick-action tiles
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.PHOTO,
                    label = solTr("图/视频", "Photo/Video"),
                    highlighted = false,
                    onClick = { onDismiss(); onPickPhoto() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.FILE,
                    label = solTr("导入文件", "Import File"),
                    highlighted = false,
                    onClick = { onDismiss(); onPickFile() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.VIRTUAL_PHONE,
                    label = if (virtualScreenActive) solTr("虚拟屏中", "V-Screen On") else solTr("虚拟屏", "V-Screen"),
                    highlighted = virtualScreenActive,
                    onClick = { onDismiss(); onOpenVirtualScreen() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.LAYERS,
                    label = solTr("多虚拟屏", "Multi-Screen"),
                    highlighted = false,
                    onClick = { onDismiss(); onOpenMultiVirtualScreen() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.MIC,
                    label = solTr("实时语音", "Live Voice"),
                    highlighted = false,
                    onClick = { onDismiss(); onToggleLiveVoice() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.SPEAKER,
                    label = if (notificationReadoutEnabled) solTr("朗读中", "Reading On") else solTr("通知朗读", "Readout"),
                    highlighted = notificationReadoutEnabled,
                    onClick = { onDismiss(); onToggleNotificationReadout() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.PHONE_CALL,
                    label = solTr("AI 电话", "AI Call"),
                    highlighted = false,
                    onClick = { onDismiss(); onOpenPhoneCall() },
                )
                OrbitBigSheetTile(
                    palette = palette,
                    icon = OrbitIconKind.CLOCK,
                    label = solTr("已安排", "Scheduled"),
                    highlighted = false,
                    onClick = { onDismiss(); onOpenRoutines() },
                )
            }

            Spacer(Modifier.height(2.dp))

            // Clean vertical action list
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.SEARCH,
                label = solTr("深度研究与前沿中心", "Deep Research & Frontier Hub"),
                onClick = { onDismiss(); onOpenFrontierHub() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.GRID_LIBRARY,
                label = solTr("报告与文档库", "Reports & Document Library"),
                onClick = { onDismiss(); onOpenReportArchive() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.VIRTUAL_PHONE,
                label = solTr("多虚拟屏并行矩阵（同时运行 2–4 屏 · 人工接管）", "Multi-Virtual-Screen Matrix (2–4 Parallel Screens)"),
                onClick = { onDismiss(); onOpenMultiVirtualScreen() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.PHOTO,
                label = solTr("生图与生视频模型配置（GPT-Image / Sora / Veo / 万相 / 发小红书抖音）", "Image & Video Generation Studio"),
                onClick = { onDismiss(); onOpenMediaGenConfig() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.LAYERS,
                label = solTr("CC-Switch 模型中枢与 JEV 浏览器（7 模块独立配置）", "CC-Switch Model Hub & JEV Browser"),
                onClick = { onDismiss(); onOpenCcSwitchStudio() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.LAYERS,
                label = solTr("连接飞书与微信", "Connect Feishu & WeChat"),
                onClick = { onDismiss(); onOpenConnectors() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.FILE,
                label = solTr("Sol 办公套件（表格 · 文档 · 演示 · 本地导出）", "Sol Office Suite (Docs · Sheets · Slides)"),
                onClick = { onDismiss(); onOpenOfficeWps() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.MIC,
                label = solTr("多协议车机投屏（Android Auto · 无线 · 双 Type-C）", "Car Projection (Android Auto · Wireless · USB-C)"),
                onClick = { onDismiss(); onOpenCarDriving() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.SPEAKER,
                label = solTr("蓝牙耳机中心（LDAC 高解析监测 · 调音 · 寻物）", "Bluetooth Headset Hub (LDAC · EQ · Finder)"),
                onClick = { onDismiss(); onOpenBluetoothHeadset() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.BRAIN,
                label = solTr("电池健康诊断（卡尔曼内阻 · 功率 · 延寿）", "Battery Health Diagnostics"),
                onClick = { onDismiss(); onOpenBatteryHealth() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.PLAY,
                label = solTr("Hi-Res 音乐与影音中心（Rust 64-bit DSP）", "Hi-Res Music & Media Center (Rust 64-bit DSP)"),
                onClick = { onDismiss(); onOpenOpenMedia() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.SEARCH,
                label = solTr("Sol 离线优先地图导航（原生矢量引擎）", "Sol Offline-First Maps & Navigation"),
                onClick = { onDismiss(); onOpenOpenMap() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.PHONE_CALL,
                label = solTr("电话拨号盘 · 计算器 · 日历 · 录音 · 轻浏览器", "Dialer · Calculator · Calendar · Recorder · Browser"),
                onClick = { onDismiss(); onOpenEssentialApps() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.GEM,
                label = solTr("美学与光学主题工坊（12 套 OKLCH 原创主题）", "Optical Theme Studio (12 OKLCH Themes)"),
                onClick = { onDismiss(); onOpenThemeStudio() },
            )
            OrbitSheetListRow(
                palette = palette,
                icon = OrbitIconKind.TOOLS,
                label = solTr("前沿工具箱", "Frontier Toolbox"),
                onClick = { onDismiss(); onOpenToolbox() },
            )
        }
    }
}

/**
 * Shared VisionOS Spatial 3D Liquid-Glass card container used across Settings, Account, and Model surfaces.
 */
@Composable
internal fun OrbitSettingsCard(
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    accentTint: Color = Color.Unspecified,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Sol3DSpatialCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        containerColor = palette.surface,
        borderColor = palette.border,
        isDark = palette.isDark,
        accentTint = accentTint,
        elevation = if (palette.isDark) 5.dp else 8.dp,
        contentPadding = contentPadding,
        content = content,
    )
}

@Composable
private fun OrbitBigSheetTile(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Sol3DSpatialCard(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        containerColor = if (highlighted) palette.blueContainer else palette.surface,
        borderColor = if (highlighted) palette.blue.copy(alpha = 0.45f) else palette.border,
        isDark = palette.isDark,
        accentTint = if (highlighted) palette.blue else Color.Unspecified,
        elevation = if (highlighted) 8.dp else 5.dp,
        interactiveTilt = true,
        maxTiltDeg = 6.5f,
        modifier = Modifier.size(width = 108.dp, height = 104.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Sol3DSculptedIconBadge(
                size = 40.dp,
                tint = if (highlighted) palette.blue else palette.ink2,
                isDark = palette.isDark,
                cornerRadius = 13.dp,
            ) {
                OrbitIcon(
                    kind = icon,
                    tint = if (highlighted) palette.onBlueContainer else palette.ink,
                    size = 21.dp,
                )
            }
            Spacer(Modifier.height(9.dp))
            Text(
                text = label,
                style = SolType.Body.copy(
                    fontSize = 13.sp,
                    fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (highlighted) palette.onBlueContainer else palette.ink,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun OrbitSheetListRow(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Sol3DSculptedIconBadge(
            size = 36.dp,
            tint = palette.blue,
            isDark = palette.isDark,
            cornerRadius = 11.dp,
        ) {
            OrbitIcon(icon, palette.ink, 18.dp)
        }
        Text(
            text = label,
            style = SolType.Body.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Normal),
            color = palette.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3.copy(alpha = 0.72f), 14.dp)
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
        micMuted -> solTr("麦克风已静音 · 点击恢复", "Mic muted · Tap to unmute")
        isTaskRunning -> solTr("正在边语音边执行 · 随时说话调整任务", "Executing with live voice · Speak anytime to steer")
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> solTr("Sol Next 正在语音播报…", "Sol Next is speaking…")
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING -> solTr("正在启动端侧实时语音…", "Starting on-device live voice…")
        else -> solTr("端侧实时语音已开启 · 随时开口", "Live voice active · Speak anytime")
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(
                brush = Brush.horizontalGradient(
                    colors = if (palette.isDark) {
                        listOf(palette.surface, palette.surfaceHigh)
                    } else {
                        listOf(palette.menuBg, palette.blueContainer.copy(alpha = 0.45f))
                    },
                ),
            )
            .border(
                width = 1.dp,
                color = palette.blue.copy(alpha = if (palette.isDark) 0.45f else 0.28f),
                shape = RoundedCornerShape(22.dp),
            )
            .clickable(onClick = onExpandFullScreenLive)
            .padding(horizontal = 14.dp, vertical = 9.dp)
            .testTag("orbit-simultaneous-voice-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SimultaneousVoiceWaveformBars(
            micAmplitudeFlow = micAmplitudeFlow,
            aiAmplitudeFlow = aiAmplitudeFlow,
            micMuted = micMuted,
        )

        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = solTr("端侧实时语音", "On-Device Live Voice"),
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.blue,
                    maxLines = 1,
                    softWrap = false,
                )
                if (isTaskRunning) {
                    Text(
                        text = solTr("· 边说边执行", "· Speak While Running"),
                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.green,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Text(
                text = caption,
                style = SolType.Micro.copy(fontSize = 12.5.sp),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val micToggleDesc = if (micMuted) solTr("取消麦克风静音", "Unmute microphone") else solTr("静音麦克风", "Mute microphone")
        val expandLiveDesc = solTr("展开全屏实时语音", "Expand full-screen live voice")
        val stopVoiceDesc = solTr("结束实时语音", "End live voice")
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(if (micMuted) palette.redSoft else palette.surface)
                .clickable(onClick = onToggleMute)
                .semantics { contentDescription = micToggleDesc },
            contentAlignment = Alignment.Center,
        ) {
            OrbitIcon(
                kind = if (micMuted) OrbitIconKind.MIC_OFF else OrbitIconKind.MIC,
                tint = if (micMuted) palette.red else palette.ink,
                size = 16.dp,
            )
        }

        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(palette.surface)
                .clickable(onClick = onExpandFullScreenLive)
                .semantics { contentDescription = expandLiveDesc },
            contentAlignment = Alignment.Center,
        ) {
            OrbitIcon(OrbitIconKind.EXPAND, palette.blue, 15.dp)
        }

        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(palette.redSoft)
                .clickable(onClick = onStopVoice)
                .semantics { contentDescription = stopVoiceDesc },
            contentAlignment = Alignment.Center,
        ) {
            OrbitIcon(OrbitIconKind.CLOSE, palette.red, 15.dp)
        }
    }
}

@Composable
private fun SimultaneousVoiceWaveformBars(
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    micMuted: Boolean,
) {
    val micAmp by micAmplitudeFlow.collectAsState()
    val aiAmp by aiAmplitudeFlow.collectAsState()
    val inf = rememberInfiniteTransition(label = "sim_voice_bars")
    val wavePhase = inf.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "sim_voice_phase",
    )

    Canvas(Modifier.size(width = 24.dp, height = 22.dp)) {
        val level = maxOf(micAmp, aiAmp).coerceIn(0f, 1f)
        val phase = wavePhase.value
        val bars = 4
        val gap = size.width / (bars + 1)
        val colors = listOf(Color(0xFF4285F4), Color(0xFF6B7CFF), Color(0xFF9B72CB), Color(0xFFD96570))
        for (i in 0 until bars) {
            val amp = if (micMuted) {
                0.18f
            } else {
                (0.28f + 0.55f * (0.5f + 0.5f * sin(phase + i * 1.15f)) * (0.45f + level * 0.9f)).coerceIn(0.18f, 0.92f)
            }
            val barH = size.height * amp
            val x = gap * (i + 1)
            drawLine(
                color = colors[i % colors.size],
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
    var draftText by remember { mutableStateOf("") }
    var draftCursor by remember { mutableStateOf(0) }
    var editTextRef by remember { mutableStateOf<android.widget.EditText?>(null) }
    val hasText = draftText.isNotBlank()
    val hasAttachment = attachedImage != null || !attachedFileName.isNullOrBlank()
    val canSend = hasText || hasAttachment

    val currentOnSendText by rememberUpdatedState(onSendText)
    val currentHasAttachment by rememberUpdatedState(hasAttachment)

    fun dispatchSend() {
        val liveRaw = editTextRef?.text?.toString() ?: draftText
        val clean = liveRaw.trim()
        if (clean.isNotEmpty() || currentHasAttachment) {
            editTextRef?.let { et ->
                SolImeFocusHelper.clearEditTextSafely(et)
            }
            draftText = ""
            draftCursor = 0
            currentOnSendText(clean)
        }
    }

    val currentDispatchSend by rememberUpdatedState(::dispatchSend)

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

    val shape = RoundedCornerShape(28.dp)
    val attachedImgBitmap = remember(attachedImage) {
        attachedImage?.takeIf { !it.isRecycled }?.let { runCatching { it.asImageBitmap() }.getOrNull() }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .keepsKeyboard(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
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
                if (attachedImgBitmap != null) {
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
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(Color(0xB8000000))
                                .clickable(onClick = onRemoveAttachedImage)
                                .semantics { contentDescription = removeImgDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            OrbitIcon(OrbitIconKind.CLOSE, Color(0xFFFFFFFF), 11.dp)
                        }
                    }
                } else if (attachedImageBusy) {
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
                            Column {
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
                                    .size(24.dp)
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
                    elevation = if (palette.isDark) 6.dp else 10.dp,
                    shape = shape,
                    ambientColor = if (palette.isDark) Color(0x99000000) else Color(0x1C1A73E8),
                    spotColor = if (palette.isDark) Color(0xCC000000) else Color(0x221A73E8),
                )
                .clip(shape)
                .background(palette.composerBg)
                .border(
                    width = 1.dp,
                    brush = sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.border),
                    shape = shape,
                )
                .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
                .testTag("orbit-bottom-composer"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Removable Active Agent chip inside top of composer card when a specialist agent is bound
            if (!activeAgentName.isNullOrBlank()) {
                Row(
                    modifier = Modifier.padding(start = 6.dp, top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = SolShapes.Pill,
                        color = palette.blueContainer.copy(alpha = 0.78f),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.GEM, palette.onBlueContainer, 13.dp)
                            Text(
                                text = "${solTr("智能体：", "Agent: ")}$activeAgentName",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.onBlueContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val clearAgentDesc = solTr("退出当前智能体", "Clear active agent")
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onClearActiveAgent)
                                    .semantics { contentDescription = clearAgentDesc },
                                contentAlignment = Alignment.Center,
                            ) {
                                OrbitIcon(OrbitIconKind.CLOSE, palette.onBlueContainer, 11.dp)
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Left: `+` Attachments & Tools Bottom Sheet trigger
                val plusAttachmentsDesc = solTr("添加附件与工具", "Add attachments & tools")
                IconButton(
                    onClick = onPlusClick,
                    modifier = Modifier
                        .size(40.dp)
                        .semantics { contentDescription = plusAttachmentsDesc }
                        .testTag("orbit-composer-plus"),
                ) {
                    OrbitIcon(OrbitIconKind.PLUS, palette.ink, 22.dp)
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
                        .heightIn(min = 40.dp, max = 124.dp)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    AndroidView(
                        factory = { ctx ->
                            object : android.widget.EditText(ctx) {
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
                                        val txt = s?.toString().orEmpty()
                                        if (draftText != txt) draftText = txt
                                        draftCursor = selectionEnd.coerceAtLeast(0)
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

                // Right 1: In-chat quick Mic toggle
                Box(
                    modifier = Modifier
                        .padding(bottom = 1.dp)
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (voiceActive) palette.blueContainer else Color.Transparent)
                        .semantics { contentDescription = "Live Voice" }
                        .dawnPressable(onClick = onMicToggleInChat, label = "Live Voice", pressedScale = 0.90f)
                        .testTag("orbit-composer-mic"),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbitIcon(
                        kind = OrbitIconKind.MIC,
                        tint = if (voiceActive) palette.blue else palette.ink,
                        size = 21.dp,
                    )
                }

                // Right 2: Send Accent `↑` OR Stop Task OR Live Waveform Circle (harmonized across all 12 OKLCH themes!)
                when {
                    canSend -> {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(palette.blue)
                                .semantics { contentDescription = "Send" }
                                .dawnPressable(onClick = ::dispatchSend, label = "Send", pressedScale = 0.90f)
                                .testTag("orbit-composer-send"),
                            contentAlignment = Alignment.Center,
                        ) {
                            OrbitIcon(OrbitIconKind.SEND, palette.onBlue, 20.dp)
                        }
                    }
                    isTaskRunning -> {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(palette.redSoft)
                                .semantics { contentDescription = "Stop" }
                                .dawnPressable(onClick = onStopTask, label = "Stop", pressedScale = 0.90f)
                                .testTag("orbit-composer-stop"),
                            contentAlignment = Alignment.Center,
                        ) {
                            OrbitIcon(OrbitIconKind.STOP, palette.red, 16.dp)
                        }
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    brush = if (voiceActive) {
                                        Brush.linearGradient(listOf(palette.blue, palette.taskBottomGlow))
                                    } else {
                                        SolidColor(palette.liveBtnBg)
                                    },
                                )
                                .semantics { contentDescription = "Full-Screen Live Voice" }
                                .dawnPressable(onClick = onOpenOrbitVoice, label = "Full-Screen Live Voice", pressedScale = 0.90f)
                                .testTag("orbit-composer-live"),
                            contentAlignment = Alignment.Center,
                        ) {
                            OrbitLiveGlyph(
                                tint = if (voiceActive) palette.onBlue else palette.liveBtnIcon,
                                size = 20.dp,
                            )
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
                shape = SolShapes.Pill,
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
        shape = SolShapes.Pill,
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
                    shape = SolShapes.Pill,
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
