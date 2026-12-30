/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.R
import ai.sol.next.canvas.SolTab
import ai.sol.next.canvas.rememberSolMarkdown
import ai.sol.next.core.proactive.SolMagicCueEngine
import ai.sol.next.os.SolOtaManager
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// ─────────────────────────────────────────────────────────────────────────────
// Dawn Orbit editorial design tokens — ONE light porcelain palette across every
// screen, sheet, dialog, drawer, PiP, capsule, and home-screen widget.
// ─────────────────────────────────────────────────────────────────────────────
internal object DawnTokens {
    val PearlOpaque = Color(0xFFFFFAFB)
    val PearlSheetEnd = Color(0xFFFFF0F4)
    val Pearl = Color(0xF5FFFAFB)
    val PearlStrong = Color(0xFCFFFAFB)
    val PearlSoft = Color(0xCCFFF6F8)
    val Silver = Color(0xFFF2CEDB)
    val SilverSoft = Color(0xB3FFF8FA)
    val Divider = Color(0xFFF9E0E8)
    val Ink = Color(0xFF2A161F)
    val Ink2 = Color(0xFF6B4B58)
    val Ink3 = Color(0xFF9B7B88)
    val Blue = Color(0xFFC83E6B)
    val BlueSoft = Color(0xFFFFE4ED)
    val Gold = Color(0xFFD99A4E)
    val GoldSoft = Color(0xFFFFF3E2)
    val Green = Color(0xFF258C5A)
    val GreenSoft = Color(0xFFE2F6EB)
    val Red = Color(0xFFD44350)
    val RedSoft = Color(0xFFFDE6E9)
    val Amber = Color(0xFFC97A22)
    val BgTop = Color(0xFFFFEEF3)
    val BgMid = Color(0xFFFFF6F8)
    val BgBot = Color(0xFFFFE8F0)
    val Scrim = Color(0x662B131E)
    // Soft rose-velvet diffused shadow (never muddy black)
    val Shadow = Color(0x2B591E35)
}

/** Live task hint shown near the top of Screen 1 so users can jump straight to `任务报告`. */
data class SolHomeTaskPill(
    val running: Boolean,
    val title: String,
    val reportPreview: String = "",
)

/**
 * Choreographed tactile press: spring scale-down + crisp haptic feedback,
 * implemented directly as a `@Composable` Modifier extension (zero deprecated `composed`).
 */
@Composable
internal fun Modifier.dawnPressable(
    onClick: () -> Unit,
    enabled: Boolean = true,
    label: String? = null,
    pressedScale: Float = 0.92f,
    strongHaptic: Boolean = false,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "dawn_press",
    )
    val haptics = LocalHapticFeedback.current
    return this
        .graphicsLayer {
            val s = scale.value
            scaleX = s
            scaleY = s
        }
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            role = Role.Button,
            onClickLabel = label,
        ) {
            haptics.performHapticFeedback(
                if (strongHaptic) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove,
            )
            onClick()
        }
}

/** Layered porcelain glass surface with crisp specular edge and cool-slate diffused elevation. */
internal fun Modifier.dawnGlass(
    shape: Shape = RoundedCornerShape(20.dp),
    fill: Color = DawnTokens.Pearl,
    borderColor: Color = Color.White.copy(alpha = 0.92f),
    elevation: Dp = 10.dp,
): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
    .clip(shape)
    .background(fill)
    .border(0.85.dp, borderColor, shape)

/**
 * 100% opaque pearl bottom sheet with vertical drag-to-dismiss on the grab handle.
 * Eliminates all background bleed-through (`08-screen3-call-history.png`).
 */
@Composable
internal fun DawnBottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    var dragOffsetPx by remember(visible) { mutableFloatStateOf(0f) }
    val animatedDrag = animateFloatAsState(
        targetValue = dragOffsetPx,
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
        label = "sheet_drag",
    )
    val dismissThresholdPx = with(density) { 72.dp.toPx() }

    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible = visible, enter = fadeIn(tween(220)), exit = fadeOut(tween(180))) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(DawnTokens.Scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(290, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(230, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(160)),
        ) {
            val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationY = animatedDrag.value.coerceAtLeast(0f) }
                    .shadow(24.dp, shape, clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                    .clip(shape)
                    .background(
                        Brush.verticalGradient(
                            0f to DawnTokens.PearlOpaque,
                            1f to DawnTokens.PearlSheetEnd,
                        ),
                    )
                    .border(1.dp, Color(0xFFE4EAF4), shape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Generous draggable grab-handle zone (>= 32dp vertical hit area)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { delta ->
                                dragOffsetPx = (dragOffsetPx + delta).coerceAtLeast(0f)
                            },
                            onDragStopped = { velocity ->
                                if (dragOffsetPx > dismissThresholdPx || velocity > 650f) {
                                    dragOffsetPx = 0f
                                    onDismiss()
                                } else {
                                    dragOffsetPx = 0f
                                }
                            },
                        )
                        .padding(top = 8.dp, bottom = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 40.dp, height = 4.5.dp)
                            .clip(SolShapes.Pill)
                            .background(Color(0xFFCED6E4)),
                    )
                }
                content()
            }
        }
    }
}

internal enum class DawnGlyphKind { HOME, TASKS, CALL, SETTINGS, SHIELD, HISTORY, SPARK, PHONE_SCREEN, PLUS, TRANSLATE, GAMEPAD, CLOCK, KEYBOARD, MIC, SEND }

/** Crisp hairline glyphs drawn in Canvas so every icon shares one geometric stroke language. */
@Composable
internal fun DawnGlyph(kind: DawnGlyphKind, color: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val s = (w * 0.085f).coerceAtLeast(1.2.dp.toPx())
        when (kind) {
            DawnGlyphKind.HOME -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.48f)
                    lineTo(w * 0.5f, h * 0.18f)
                    lineTo(w * 0.84f, h * 0.48f)
                    moveTo(w * 0.26f, h * 0.40f)
                    lineTo(w * 0.26f, h * 0.84f)
                    lineTo(w * 0.74f, h * 0.84f)
                    lineTo(w * 0.74f, h * 0.40f)
                }
                drawPath(p, color, style = Stroke(s, cap = StrokeCap.Round))
            }
            DawnGlyphKind.TASKS -> {
                val top = Path().apply {
                    moveTo(w * 0.5f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.34f)
                    lineTo(w * 0.5f, h * 0.54f)
                    lineTo(w * 0.12f, h * 0.34f)
                    close()
                }
                drawPath(top, color, style = Stroke(s))
                val mid = Path().apply {
                    moveTo(w * 0.14f, h * 0.52f)
                    lineTo(w * 0.5f, h * 0.71f)
                    lineTo(w * 0.86f, h * 0.52f)
                    moveTo(w * 0.14f, h * 0.68f)
                    lineTo(w * 0.5f, h * 0.87f)
                    lineTo(w * 0.86f, h * 0.68f)
                }
                drawPath(mid, color, style = Stroke(s, cap = StrokeCap.Round))
            }
            DawnGlyphKind.CALL -> {
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.14f)
                    lineTo(w * 0.38f, h * 0.14f)
                    lineTo(w * 0.46f, h * 0.34f)
                    lineTo(w * 0.36f, h * 0.43f)
                    quadraticTo(w * 0.44f, h * 0.58f, w * 0.57f, h * 0.65f)
                    lineTo(w * 0.66f, h * 0.55f)
                    lineTo(w * 0.86f, h * 0.63f)
                    lineTo(w * 0.86f, h * 0.77f)
                    quadraticTo(w * 0.84f, h * 0.88f, w * 0.72f, h * 0.87f)
                    quadraticTo(w * 0.14f, h * 0.80f, w * 0.13f, h * 0.27f)
                    quadraticTo(w * 0.13f, h * 0.15f, w * 0.24f, h * 0.14f)
                    close()
                }
                drawPath(p, color, style = Stroke(s, cap = StrokeCap.Round))
            }
            DawnGlyphKind.SETTINGS -> {
                val c = Offset(w / 2f, h / 2f)
                drawCircle(color, radius = w * 0.14f, center = c, style = Stroke(s))
                drawCircle(color, radius = w * 0.30f, center = c, style = Stroke(s))
                for (i in 0 until 8) {
                    val a = (i * PI / 4).toFloat()
                    drawLine(
                        color,
                        Offset(c.x + cos(a) * w * 0.31f, c.y + sin(a) * w * 0.31f),
                        Offset(c.x + cos(a) * w * 0.41f, c.y + sin(a) * w * 0.41f),
                        strokeWidth = s * 1.25f,
                        cap = StrokeCap.Round,
                    )
                }
            }
            DawnGlyphKind.SHIELD -> {
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.10f)
                    lineTo(w * 0.84f, h * 0.24f)
                    lineTo(w * 0.80f, h * 0.60f)
                    quadraticTo(w * 0.72f, h * 0.82f, w * 0.5f, h * 0.92f)
                    quadraticTo(w * 0.28f, h * 0.82f, w * 0.20f, h * 0.60f)
                    lineTo(w * 0.16f, h * 0.24f)
                    close()
                }
                drawPath(p, color, style = Stroke(s))
                drawLine(color, Offset(w * 0.35f, h * 0.51f), Offset(w * 0.46f, h * 0.62f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.46f, h * 0.62f), Offset(w * 0.67f, h * 0.40f), s, StrokeCap.Round)
            }
            DawnGlyphKind.HISTORY -> {
                val c = Offset(w / 2f, h / 2f)
                drawCircle(color, radius = w * 0.36f, center = c, style = Stroke(s))
                drawLine(color, c, Offset(c.x, c.y - h * 0.2f), s, StrokeCap.Round)
                drawLine(color, c, Offset(c.x + w * 0.15f, c.y + h * 0.08f), s, StrokeCap.Round)
            }
            DawnGlyphKind.SPARK -> {
                val c = Offset(w / 2f, h / 2f)
                val p = Path().apply {
                    moveTo(c.x, h * 0.10f)
                    quadraticTo(c.x + w * 0.06f, c.y - h * 0.06f, w * 0.90f, c.y)
                    quadraticTo(c.x + w * 0.06f, c.y + h * 0.06f, c.x, h * 0.90f)
                    quadraticTo(c.x - w * 0.06f, c.y + h * 0.06f, w * 0.10f, c.y)
                    quadraticTo(c.x - w * 0.06f, c.y - h * 0.06f, c.x, h * 0.10f)
                    close()
                }
                drawPath(p, color, style = Stroke(s, cap = StrokeCap.Round))
            }
            DawnGlyphKind.PHONE_SCREEN -> {
                drawRoundRect(
                    color,
                    topLeft = Offset(w * 0.28f, h * 0.10f),
                    size = Size(w * 0.44f, h * 0.80f),
                    cornerRadius = CornerRadius(w * 0.09f, w * 0.09f),
                    style = Stroke(s),
                )
                drawLine(color, Offset(w * 0.44f, h * 0.80f), Offset(w * 0.56f, h * 0.80f), s, StrokeCap.Round)
            }
            DawnGlyphKind.PLUS -> {
                drawLine(color, Offset(w * 0.5f, h * 0.2f), Offset(w * 0.5f, h * 0.8f), s * 1.2f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.2f, h * 0.5f), Offset(w * 0.8f, h * 0.5f), s * 1.2f, StrokeCap.Round)
            }
            DawnGlyphKind.TRANSLATE -> {
                // Clean geometric bilingual glyph (文 / A)
                drawLine(color, Offset(w * 0.14f, h * 0.26f), Offset(w * 0.54f, h * 0.26f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.34f, h * 0.14f), Offset(w * 0.34f, h * 0.26f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.46f, h * 0.26f), Offset(w * 0.20f, h * 0.66f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.22f, h * 0.36f), Offset(w * 0.48f, h * 0.64f), s, StrokeCap.Round)
                val aPath = Path().apply {
                    moveTo(w * 0.54f, h * 0.84f)
                    lineTo(w * 0.70f, h * 0.44f)
                    lineTo(w * 0.86f, h * 0.84f)
                }
                drawPath(aPath, color, style = Stroke(s, cap = StrokeCap.Round))
                drawLine(color, Offset(w * 0.60f, h * 0.72f), Offset(w * 0.80f, h * 0.72f), s, StrokeCap.Round)
            }
            DawnGlyphKind.GAMEPAD -> {
                drawRoundRect(
                    color,
                    topLeft = Offset(w * 0.10f, h * 0.28f),
                    size = Size(w * 0.80f, h * 0.46f),
                    cornerRadius = CornerRadius(h * 0.22f, h * 0.22f),
                    style = Stroke(s),
                )
                drawLine(color, Offset(w * 0.28f, h * 0.42f), Offset(w * 0.28f, h * 0.60f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.19f, h * 0.51f), Offset(w * 0.37f, h * 0.51f), s, StrokeCap.Round)
                drawCircle(color, radius = s * 0.95f, center = Offset(w * 0.66f, h * 0.46f))
                drawCircle(color, radius = s * 0.95f, center = Offset(w * 0.75f, h * 0.56f))
            }
            DawnGlyphKind.CLOCK -> {
                val c = Offset(w / 2f, h / 2f)
                drawCircle(color, radius = w * 0.37f, center = c, style = Stroke(s))
                drawLine(color, c, Offset(c.x, c.y - h * 0.21f), s, StrokeCap.Round)
                drawLine(color, c, Offset(c.x + w * 0.17f, c.y + h * 0.08f), s, StrokeCap.Round)
            }
            DawnGlyphKind.KEYBOARD -> {
                drawRoundRect(
                    color,
                    topLeft = Offset(w * 0.10f, h * 0.24f),
                    size = Size(w * 0.80f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                    style = Stroke(s),
                )
                val dotR = s * 0.62f
                listOf(0.28f, 0.43f, 0.57f, 0.72f).forEach { fx ->
                    drawCircle(color, dotR, Offset(w * fx, h * 0.43f))
                }
                drawLine(color, Offset(w * 0.30f, h * 0.60f), Offset(w * 0.70f, h * 0.60f), s, StrokeCap.Round)
            }
            DawnGlyphKind.MIC -> {
                drawRoundRect(
                    color,
                    topLeft = Offset(w * 0.35f, h * 0.14f),
                    size = Size(w * 0.30f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
                    style = Stroke(s),
                )
                drawArc(
                    color = color,
                    startAngle = 15f,
                    sweepAngle = 150f,
                    useCenter = false,
                    topLeft = Offset(w * 0.22f, h * 0.28f),
                    size = Size(w * 0.56f, h * 0.44f),
                    style = Stroke(s, cap = StrokeCap.Round),
                )
                drawLine(color, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.88f), s, StrokeCap.Round)
                drawLine(color, Offset(w * 0.36f, h * 0.88f), Offset(w * 0.64f, h * 0.88f), s, StrokeCap.Round)
            }
            DawnGlyphKind.SEND -> {
                drawLine(color, Offset(w * 0.50f, h * 0.80f), Offset(w * 0.50f, h * 0.22f), s * 1.2f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.26f, h * 0.46f), Offset(w * 0.50f, h * 0.22f), s * 1.2f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.74f, h * 0.46f), Offset(w * 0.50f, h * 0.22f), s * 1.2f, StrokeCap.Round)
            }
        }
    }
}

/**
 * Sol Next — Dawn Orbit (“晨曦轨道”) Screen 1 · 首页 · 语音交互.
 *
 * Split into focused sub-composables (`DawnSkyCanvas`, `DawnHeaderBar`, `DawnHeroTagline`,
 * `DawnContextOverlay`, `DawnOrbitVoiceDock`) where every infinite animation ticks purely in
 * Draw/GraphicsLayer phase -> **0 idle recompositions/sec**!
 */
@Composable
fun SolDawnOrbitVoiceStage(
    voiceState: SolLiveVoiceEngine.VoiceState,
    otaState: SolOtaManager.OtaState,
    virtualScreen: SolVirtualScreenStatus,
    callActive: Boolean,
    taskPill: SolHomeTaskPill?,
    magicCue: SolMagicCueEngine.MagicCue?,
    onOpenMenu: () -> Unit,
    onToggleDuplex: () -> Unit,
    onTapVoiceOrb: () -> Unit,
    onOpenCapabilityGrid: () -> Unit,
    onOpenTasks: () -> Unit,
    onDismissTaskPill: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onRetryVoice: () -> Unit,
    onDismissVoiceError: () -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onOpenCallCenter: () -> Unit,
    onTriggerOtaUpgrade: () -> Unit,
    onDismissOtaBanner: () -> Unit,
    onTapMagicCue: (SolMagicCueEngine.MagicCue) -> Unit,
    onDismissMagicCue: (String) -> Unit,
    modifier: Modifier = Modifier,
    chatUserText: String = "",
    chatReplyText: String = "",
    chatGenerating: Boolean = false,
    recentChatTurns: List<Pair<String, String>> = emptyList(),
    micAmplitudeFlow: StateFlow<Float>? = null,
    aiAmplitudeFlow: StateFlow<Float>? = null,
    onSubmitText: (String) -> Unit = {},
    onTypingStart: () -> Unit = {},
    onStopVoice: () -> Unit = {},
    onStopChat: () -> Unit = {},
    onDismissTranscript: () -> Unit = {},
    onSpeakText: (String) -> Unit = {},
    onCopyText: (String) -> Unit = {},
) {
    val reduceMotion = SolTheme.reduceMotion
    val phase = voiceState.phase
    val isError = phase == SolLiveVoiceEngine.VoicePhase.ERROR || !voiceState.errorMessage.isNullOrBlank()
    val transcriptUser = voiceState.partialUserText.ifBlank {
        when {
            chatUserText.isNotBlank() -> chatUserText
            voiceState.liveAiText.isNotBlank() -> voiceState.lastUserText
            else -> ""
        }
    }
    val transcriptAi = voiceState.liveAiText.ifBlank { chatReplyText }
    val showTranscript = !isError && (
        transcriptUser.isNotBlank() ||
            transcriptAi.isNotBlank() ||
            chatGenerating ||
            recentChatTurns.isNotEmpty()
        )

    // Collect high-rate 50Hz mic / 30Hz AI audio flows when available for liquid-smooth orb animation!
    val liveMicAmp by (micAmplitudeFlow?.collectAsState() ?: remember { mutableFloatStateOf(voiceState.micAmplitude) })
    val liveAiAmp by (aiAmplitudeFlow?.collectAsState() ?: remember { mutableFloatStateOf(voiceState.aiAmplitude) })
    val effectiveMicAmp = if (micAmplitudeFlow != null) liveMicAmp else voiceState.micAmplitude
    val effectiveAiAmp = if (aiAmplitudeFlow != null) liveAiAmp else voiceState.aiAmplitude

    val liveEnergyRaw = when (phase) {
        SolLiveVoiceEngine.VoicePhase.LISTENING -> 0.28f + effectiveMicAmp * 0.72f
        SolLiveVoiceEngine.VoicePhase.SPEAKING -> 0.35f + effectiveAiAmp * 0.65f
        SolLiveVoiceEngine.VoicePhase.CONNECTING,
        SolLiveVoiceEngine.VoicePhase.EXECUTING -> 0.42f
        else -> 0f
    }
    val liveEnergyState = animateFloatAsState(
        targetValue = liveEnergyRaw.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 65),
        label = "live_energy",
    )

    Box(
        modifier
            .fillMaxSize()
            .testTag("sol-dawn-orbit-voice-stage"),
    ) {
        // 1. Atmospheric background + draw-phase eclipse halo (0 idle recompositions)
        DawnSkyCanvas(
            energyState = liveEnergyState,
            reduceMotion = reduceMotion,
        )

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 2. Clean header — hides idle "虚拟屏就绪" to keep Dawn sky pure
            DawnHeaderBar(
                callActive = callActive,
                virtualActive = virtualScreen.active,
                onOpenCallCenter = onOpenCallCenter,
                onOpenVirtualScreen = onOpenVirtualScreen,
                onOpenMenu = onOpenMenu,
            )

            // Optional whisper-quiet OTA banner (tapping opens full Update Popup with Release Notes!)
            val i18n = ai.sol.next.i18n.LocalSolStrings.current
            AnimatedVisibility(
                visible = otaState.shouldShowBanner && otaState.info != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                val upd = otaState.info
                if (upd != null) {
                    val readyLocal = !otaState.downloadedApkPath.isNullOrBlank()
                    val speedSuffix = if (otaState.downloading && otaState.speedBytesPerSec > 0L) {
                        " · ${ai.sol.next.i18n.SolI18n.formatSpeed(otaState.speedBytesPerSec)}"
                    } else {
                        ""
                    }
                    DawnFloatingPill(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp),
                        leading = { DawnDot(DawnTokens.Gold) },
                        text = when {
                            otaState.downloading -> String.format(java.util.Locale.US, i18n.otaBannerDownloading, upd.latestVersion, otaState.progressPct) + speedSuffix
                            readyLocal -> String.format(java.util.Locale.US, i18n.otaBannerReady, upd.latestVersion)
                            else -> String.format(java.util.Locale.US, i18n.otaBannerAvailable, upd.latestVersion)
                        },
                        onClick = onTriggerOtaUpgrade,
                        onClose = if (otaState.downloading) null else onDismissOtaBanner,
                    )
                }
            }

            // Live / recently-completed task status pill
            AnimatedVisibility(
                visible = taskPill != null,
                enter = fadeIn(tween(240)) + slideInVertically(tween(280)) { -it / 2 },
                exit = fadeOut(tween(180)) + slideOutVertically(tween(200)) { -it / 2 },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                val pill = taskPill
                if (pill != null) {
                    DawnFloatingPill(
                        modifier = Modifier
                            .padding(horizontal = 22.dp, vertical = 6.dp)
                            .testTag("sol-dawn-task-pill"),
                        leading = {
                            if (pill.running) {
                                DawnPulsingDot(DawnTokens.Blue, reduceMotion = reduceMotion)
                            } else {
                                DawnCheckDot()
                            }
                        },
                        text = if (pill.running) i18n.taskRunningPill else i18n.taskReadyPill,
                        subText = when {
                            !pill.running && pill.reportPreview.isNotBlank() -> pill.reportPreview
                            pill.title.isNotBlank() -> pill.title
                            else -> null
                        },
                        onClick = onOpenTasks,
                        onClose = if (pill.running) null else onDismissTaskPill,
                    )
                }
            }

            // 3. Hero eclipse tagline + floating contextual overlay
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                DawnHeroTagline(
                    hidden = showTranscript,
                    compactTop = taskPill != null,
                )

                DawnContextOverlay(
                    isError = isError,
                    showTranscript = showTranscript,
                    voiceState = voiceState,
                    transcriptUser = transcriptUser,
                    transcriptAi = transcriptAi,
                    chatGenerating = chatGenerating,
                    recentChatTurns = recentChatTurns,
                    magicCue = magicCue,
                    onOpenModelSettings = onOpenModelSettings,
                    onRetryVoice = onRetryVoice,
                    onDismissVoiceError = onDismissVoiceError,
                    onTapMagicCue = onTapMagicCue,
                    onDismissMagicCue = onDismissMagicCue,
                    onStopChat = onStopChat,
                    onDismissTranscript = onDismissTranscript,
                    onSpeakText = onSpeakText,
                    onCopyText = onCopyText,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 6.dp),
                )
            }

            // 4. Bottom voice + text dock (60fps draw-phase orbital animations + translucent Dawn text bar)
            DawnOrbitVoiceDock(
                voiceState = voiceState,
                isError = isError,
                energyState = liveEnergyState,
                reduceMotion = reduceMotion,
                onToggleDuplex = onToggleDuplex,
                onTapVoiceOrb = onTapVoiceOrb,
                onStopVoice = onStopVoice,
                onOpenCapabilityGrid = onOpenCapabilityGrid,
                onSubmitText = onSubmitText,
                onTypingStart = onTypingStart,
            )
        }
    }
}

@Composable
private fun DawnSkyCanvas(
    energyState: State<Float>,
    reduceMotion: Boolean,
) {
    val breathState: State<Float> = if (reduceMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        rememberInfiniteTransition(label = "dawn_sky_breath").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "sky_breath_v",
        )
    }

    Image(
        painter = painterResource(R.drawable.sol_dawn_orbit_bg),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
    )
    Canvas(Modifier.fillMaxSize()) {
        val breath = breathState.value
        val energy = energyState.value
        val c = Offset(size.width * 0.5f, size.height * 0.36f)
        val r = size.width * (0.46f + 0.02f * breath)
        drawCircle(
            brush = Brush.radialGradient(
                0f to Color(0xFFFFF4DC).copy(alpha = (0.10f + 0.06f * breath + energy * 0.10f).coerceAtMost(0.32f)),
                0.6f to Color(0xFFFFE9C2).copy(alpha = 0.04f),
                1f to Color.Transparent,
                center = c,
                radius = r,
            ),
            radius = r,
            center = c,
        )
        drawRect(
            brush = Brush.verticalGradient(
                0.62f to Color.Transparent,
                1f to Color(0x2E0F1A2E),
                startY = 0f,
                endY = size.height,
            ),
        )
    }
}

@Composable
private fun DawnHeaderBar(
    callActive: Boolean,
    virtualActive: Boolean,
    onOpenCallCenter: () -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onOpenMenu: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 22.dp, end = 10.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SolOrbitLogoMark(size = 34.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            text = "Sol Next",
            style = SolType.Title.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.Normal,
                letterSpacing = 0.5.sp,
                shadow = Shadow(Color(0x44000000), Offset(0f, 1.5f), 6f),
            ),
            color = Color.White.copy(alpha = 0.96f),
        )
        Spacer(Modifier.weight(1f))
        val i18n = ai.sol.next.i18n.LocalSolStrings.current
        if (callActive) {
            DawnSkyChip(text = i18n.inCallChip, dot = DawnTokens.Green, onClick = onOpenCallCenter)
            Spacer(Modifier.width(6.dp))
        }
        if (virtualActive) {
            DawnSkyChip(text = i18n.virtualScreenActiveChip, dot = DawnTokens.Green, onClick = onOpenVirtualScreen)
            Spacer(Modifier.width(4.dp))
        }
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .dawnPressable(onClick = onOpenMenu, label = "打开菜单", pressedScale = 0.84f),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(22.dp)) {
                val stroke = 2.dp.toPx()
                listOf(0.34f, 0.66f).forEach { fy ->
                    drawLine(
                        color = Color.White.copy(alpha = 0.95f),
                        start = Offset(2f, size.height * fy),
                        end = Offset(size.width - 2f, size.height * fy),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

@Composable
private fun DawnHeroTagline(
    hidden: Boolean,
    compactTop: Boolean,
) {
    val taglineAlpha = animateFloatAsState(
        targetValue = if (hidden) 0f else 1f,
        animationSpec = tween(300),
        label = "tagline_alpha",
    )
    val i18n = ai.sol.next.i18n.LocalSolStrings.current
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val isCjk = activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN ||
        activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW ||
        activeLang == ai.sol.next.i18n.SolLanguage.JA ||
        activeLang == ai.sol.next.i18n.SolLanguage.KO
    Column(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = taglineAlpha.value },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(if (compactTop) 0.26f else 0.31f))
        Text(
            text = i18n.heroTagline,
            style = SolType.Title.copy(
                fontSize = 21.sp,
                fontWeight = FontWeight.Light,
                letterSpacing = if (isCjk) 4.2.sp else 0.6.sp,
                shadow = Shadow(Color(0x52000000), Offset(0f, 2f), 10f),
            ),
            color = Color.White.copy(alpha = 0.96f),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = i18n.authorBadge,
            style = SolType.Micro.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = if (isCjk) 1.6.sp else 0.3.sp,
                shadow = Shadow(Color(0x4A000000), Offset(0f, 1f), 6f),
            ),
            color = Color(0xFFFFF5DE).copy(alpha = 0.95f),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .clip(SolShapes.Pill)
                .background(Color(0x33FFFFFF))
                .border(0.65.dp, Color(0x66FFF4D6), SolShapes.Pill)
                .padding(horizontal = 13.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(7.dp))
        var authorQrOpen by remember { mutableStateOf(false) }
        Text(
            text = i18n.contactBadge,
            style = SolType.Micro.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.3.sp,
                shadow = Shadow(Color(0x4A000000), Offset(0f, 1f), 6f),
            ),
            color = Color.White.copy(alpha = 0.94f),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .clip(SolShapes.Pill)
                .background(Color(0x2EFFFFFF))
                .border(0.6.dp, Color(0x55FFFFFF), SolShapes.Pill)
                .dawnPressable(
                    onClick = { authorQrOpen = true },
                    label = i18n.contactBadge,
                    pressedScale = 0.95f,
                )
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
        if (authorQrOpen) {
            SolAuthorContactDialog(onDismiss = { authorQrOpen = false })
        }
        Spacer(Modifier.weight(0.69f))
    }
}

@Composable
private fun DawnContextOverlay(
    isError: Boolean,
    showTranscript: Boolean,
    voiceState: SolLiveVoiceEngine.VoiceState,
    transcriptUser: String,
    transcriptAi: String,
    chatGenerating: Boolean,
    recentChatTurns: List<Pair<String, String>>,
    magicCue: SolMagicCueEngine.MagicCue?,
    onOpenModelSettings: () -> Unit,
    onRetryVoice: () -> Unit,
    onDismissVoiceError: () -> Unit,
    onTapMagicCue: (SolMagicCueEngine.MagicCue) -> Unit,
    onDismissMagicCue: (String) -> Unit,
    onStopChat: () -> Unit,
    onDismissTranscript: () -> Unit,
    onSpeakText: (String) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bottomCard: String = when {
        isError -> "error"
        showTranscript -> "transcript"
        magicCue != null && !voiceState.active -> "cue"
        else -> "none"
    }
    AnimatedContent(
        targetState = bottomCard,
        transitionSpec = {
            (fadeIn(tween(240)) + slideInVertically(tween(280)) { it / 3 } + scaleIn(tween(280), initialScale = 0.96f))
                .togetherWith(fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.98f))
        },
        modifier = modifier,
        label = "dock_context_card",
    ) { kind ->
        when (kind) {
            "error" -> DawnVoiceGuidancePill(
                message = voiceState.errorMessage?.takeIf { it.isNotBlank() }
                    ?: voiceState.statusPrompt.takeIf { it.isNotBlank() && it != "说出你的指令" }
                    ?: "暂时没听清，请再试一次",
                needsApiKey = voiceState.needsApiKeyConfig,
                onPrimary = if (voiceState.needsApiKeyConfig) onOpenModelSettings else onRetryVoice,
                onDismiss = onDismissVoiceError,
            )
            "transcript" -> DawnVoiceTranscriptCard(
                userText = transcriptUser,
                aiText = transcriptAi,
                phase = voiceState.phase,
                chatGenerating = chatGenerating,
                recentTurns = recentChatTurns,
                isPartialStreaming = voiceState.partialUserText.isNotBlank() && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING,
                onStopChat = onStopChat,
                onDismiss = onDismissTranscript,
                onSpeak = onSpeakText,
                onCopy = onCopyText,
            )
            "cue" -> {
                val cue = magicCue
                if (cue != null) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        DawnFloatingPill(
                            leading = { DawnGlyph(DawnGlyphKind.SPARK, DawnTokens.Gold, 14.dp) },
                            text = cue.label,
                            onClick = { onTapMagicCue(cue) },
                            onClose = { onDismissMagicCue(cue.payload) },
                        )
                    }
                }
            }
            else -> Spacer(Modifier.height(1.dp))
        }
    }
}

@Composable
private fun DawnSkyChip(text: String, dot: Color, onClick: () -> Unit) {
    Row(
        Modifier
            .heightIn(min = 34.dp)
            .clip(SolShapes.Pill)
            .background(Color(0x45FFFFFF))
            .border(0.75.dp, Color(0x8AFFFFFF), SolShapes.Pill)
            .dawnPressable(onClick = onClick, pressedScale = 0.92f)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.5.dp).clip(CircleShape).background(dot))
        Text(text, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
    }
}

@Composable
internal fun DawnDot(color: Color) {
    Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
    }
}

@Composable
internal fun DawnPulsingDot(color: Color, reduceMotion: Boolean = false) {
    val pulseState: State<Float> = if (reduceMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        rememberInfiniteTransition(label = "dot_pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "dot_pulse_v",
        )
    }
    Canvas(Modifier.size(14.dp)) {
        val p = pulseState.value
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color.copy(alpha = 0.24f * (1f - p * 0.45f)), radius = (3.5f + 3.2f * p).dp.toPx(), center = c)
        drawCircle(color, radius = 3.5.dp.toPx(), center = c)
    }
}

@Composable
private fun DawnCheckDot() {
    Canvas(Modifier.size(15.dp)) {
        val r = size.minDimension / 2f
        drawCircle(DawnTokens.Green, r)
        val s = 1.6.dp.toPx()
        drawLine(Color.White, Offset(r * 0.55f, r * 1.02f), Offset(r * 0.88f, r * 1.34f), s, StrokeCap.Round)
        drawLine(Color.White, Offset(r * 0.88f, r * 1.34f), Offset(r * 1.45f, r * 0.68f), s, StrokeCap.Round)
    }
}

/** Opaque porcelain floating pill used for task status, OTA, and magic cues (>=48dp touch targets). */
@Composable
internal fun DawnFloatingPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subText: String? = null,
    leading: @Composable () -> Unit = {},
    onClose: (() -> Unit)? = null,
) {
    Row(
        modifier
            .dawnGlass(shape = SolShapes.Pill, fill = DawnTokens.PearlStrong, elevation = 10.dp)
            .dawnPressable(onClick = onClick, pressedScale = 0.96f)
            .padding(start = 13.dp, end = if (onClose != null) 2.dp else 14.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        leading()
        Column(
            Modifier
                .weight(1f, fill = false)
                .padding(vertical = 4.dp),
        ) {
            Text(
                text = text,
                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = DawnTokens.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subText.isNullOrBlank()) {
                Text(
                    text = subText,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 15.5.sp),
                    color = DawnTokens.Ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onClose != null) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .dawnPressable(onClick = onClose, label = "关闭", pressedScale = 0.82f),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(10.dp)) {
                    val s = 1.5.dp.toPx()
                    drawLine(DawnTokens.Ink3, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                    drawLine(DawnTokens.Ink3, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
                }
            }
        }
    }
}

/** Clear reason + 1-tap fix whenever voice cannot proceed — never a silent dead tap. */
@Composable
private fun DawnVoiceGuidancePill(
    message: String,
    needsApiKey: Boolean,
    onPrimary: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("sol-dawn-voice-guidance")
            .dawnGlass(shape = RoundedCornerShape(22.dp), fill = DawnTokens.PearlOpaque, borderColor = DawnTokens.Silver, elevation = 14.dp)
            .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (needsApiKey) DawnTokens.BlueSoft else DawnTokens.GoldSoft),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (needsApiKey) "!" else "i",
                style = SolType.BodyStrong.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                color = if (needsApiKey) DawnTokens.Blue else DawnTokens.Amber,
            )
        }
        val i18n = ai.sol.next.i18n.LocalSolStrings.current
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (needsApiKey) i18n.voiceNeedApiTitle else i18n.voiceErrorTitle,
                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                color = DawnTokens.Ink,
                maxLines = 1,
            )
            Text(
                text = message,
                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 15.5.sp),
                color = DawnTokens.Ink2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .clip(SolShapes.Pill)
                .background(DawnTokens.Blue)
                .dawnPressable(onClick = onPrimary, pressedScale = 0.92f, strongHaptic = true)
                .padding(horizontal = 13.dp, vertical = 9.dp),
        ) {
            Text(
                text = if (needsApiKey) i18n.configureApiBtn else i18n.retryBtn,
                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = Color.White,
            )
        }
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .dawnPressable(onClick = onDismiss, label = "关闭提示", pressedScale = 0.82f),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(10.dp)) {
                val s = 1.5.dp.toPx()
                drawLine(DawnTokens.Ink3, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                drawLine(DawnTokens.Ink3, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
            }
        }
    }
}

/** Opaque porcelain live transcript card (“你” / “Sol”) floating cleanly above the dock. */
@Composable
private fun DawnVoiceTranscriptCard(
    userText: String,
    aiText: String,
    phase: SolLiveVoiceEngine.VoicePhase,
    chatGenerating: Boolean,
    recentTurns: List<Pair<String, String>>,
    isPartialStreaming: Boolean,
    onStopChat: () -> Unit,
    onDismiss: () -> Unit,
    onSpeak: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    val scroll = rememberScrollState()
    val reduceMotion = SolTheme.reduceMotion
    val latestSpeakable = aiText.ifBlank { recentTurns.lastOrNull()?.second.orEmpty() }
    val showBusy = chatGenerating || phase == SolLiveVoiceEngine.VoicePhase.EXECUTING || phase == SolLiveVoiceEngine.VoicePhase.CONNECTING
    LaunchedEffect(userText.length, aiText.length, recentTurns.size) {
        runCatching { scroll.animateScrollTo(scroll.maxValue) }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("sol-dawn-voice-transcript")
            .dawnGlass(shape = RoundedCornerShape(22.dp), fill = DawnTokens.PearlStrong, elevation = 14.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val i18n = ai.sol.next.i18n.LocalSolStrings.current
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                isPartialStreaming -> {
                    DawnPulsingDot(DawnTokens.Blue, reduceMotion = reduceMotion)
                    Text(i18n.liveTranscribing, style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                }
                phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> {
                    DawnPulsingDot(DawnTokens.Gold, reduceMotion = reduceMotion)
                    Text(i18n.solSpeaking, style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Amber)
                }
                showBusy -> {
                    DawnPulsingDot(DawnTokens.Blue, reduceMotion = reduceMotion)
                    Text(i18n.solThinking, style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                }
                else -> {
                    Text(
                        if (recentTurns.size > 1) "${i18n.chatReply} · ${recentTurns.size}" else i18n.chatReply,
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Ink3,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (chatGenerating) {
                Text(
                    i18n.stop,
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = DawnTokens.Red,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.RedSoft)
                        .dawnPressable(onClick = onStopChat, pressedScale = 0.92f)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            } else if (phase == SolLiveVoiceEngine.VoicePhase.IDLE && latestSpeakable.isNotBlank()) {
                Text(
                    i18n.speak,
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = DawnTokens.Blue,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.BlueSoft)
                        .dawnPressable(onClick = { onSpeak(latestSpeakable) }, pressedScale = 0.92f)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                )
                Text(
                    i18n.copy,
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = DawnTokens.Ink2,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(Color(0xFFEFF2F7))
                        .dawnPressable(onClick = { onCopy(latestSpeakable) }, pressedScale = 0.92f)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                )
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .dawnPressable(onClick = onDismiss, label = "收起对话卡片", pressedScale = 0.85f),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(9.dp)) {
                        val s = 1.4.dp.toPx()
                        drawLine(DawnTokens.Ink3, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                        drawLine(DawnTokens.Ink3, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
                    }
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 280.dp)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Prior recent turns in the current conversation (deduped against live turn)
            val priorTurns = remember(recentTurns, userText, aiText) {
                recentTurns.dropLastWhile { (u, a) ->
                    u == userText && (a == aiText || aiText.isBlank())
                }
            }
            priorTurns.forEach { (prevUser, prevAi) ->
                if (prevUser.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("你"),
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = DawnTokens.Blue.copy(alpha = 0.8f),
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft.copy(alpha = 0.7f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Text(
                            text = prevUser,
                            style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                            color = DawnTokens.Ink2,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (prevAi.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            "Sol",
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = DawnTokens.Amber.copy(alpha = 0.85f),
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.GoldSoft.copy(alpha = 0.75f))
                                .padding(horizontal = 5.5.dp, vertical = 2.dp),
                        )
                        Text(
                            text = rememberSolMarkdown(
                                raw = prevAi,
                                accentColor = DawnTokens.Blue,
                                inkColor = DawnTokens.Ink2,
                                codeBgColor = Color(0xFFEFF2F7),
                            ),
                            style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                            color = DawnTokens.Ink2,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(0.6.dp).background(DawnTokens.Divider))
            }

            if (userText.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Text(
                        ai.sol.next.i18n.SolLabels.show("你"),
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Blue,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.BlueSoft)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                    Text(
                        text = if (isPartialStreaming) "$userText ▍" else userText,
                        style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 21.sp),
                        color = DawnTokens.Ink,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (aiText.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Text(
                        "Sol",
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Amber,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.GoldSoft)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Text(
                        text = rememberSolMarkdown(
                            raw = aiText,
                            accentColor = DawnTokens.Blue,
                            inkColor = DawnTokens.Ink,
                            codeBgColor = Color(0xFFEFF2F7),
                        ),
                        style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 21.sp),
                        color = DawnTokens.Ink,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else if (showBusy) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Sol",
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Amber,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.GoldSoft)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Text(ai.sol.next.i18n.SolLabels.show("正在组织回复…"), style = SolType.Micro.copy(fontSize = 12.5.sp), color = DawnTokens.Ink3)
                }
            }
        }
    }
}

/**
 * Bottom Voice Dock — draw-phase orbital glow, `∞` duplex toggle with soft radial bloom,
 * frosted voice orb with reactive 5-bar waveform, `○○/○○` quick center, and crossfading prompt.
 */
@Composable
private fun DawnOrbitVoiceDock(
    voiceState: SolLiveVoiceEngine.VoiceState,
    isError: Boolean,
    energyState: State<Float>,
    reduceMotion: Boolean,
    onToggleDuplex: () -> Unit,
    onTapVoiceOrb: () -> Unit,
    onStopVoice: () -> Unit,
    onOpenCapabilityGrid: () -> Unit,
    onSubmitText: (String) -> Unit,
    onTypingStart: () -> Unit,
) {
    var textDraft by remember { mutableStateOf("") }
    var textFocused by remember { mutableStateOf(false) }
    var wantTextFocusAfterVoiceStop by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val activeDuplex = voiceState.active && voiceState.continuousDuplex

    LaunchedEffect(voiceState.active, wantTextFocusAfterVoiceStop) {
        if (!voiceState.active && wantTextFocusAfterVoiceStop) {
            wantTextFocusAfterVoiceStop = false
            runCatching { focusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    fun dismissKeyboardAndClearFocus() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }
    val breathState: State<Float> = if (reduceMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        rememberInfiniteTransition(label = "dock_breath").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "dock_breath_v",
        )
    }
    val wavePhaseState: State<Float> = if (reduceMotion || !voiceState.active) {
        remember { mutableFloatStateOf(0f) }
    } else {
        rememberInfiniteTransition(label = "dock_wave").animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart),
            label = "dock_wave_v",
        )
    }

    val orbStateDesc = when {
        isError -> "语音出错，轻点重试"
        voiceState.canCommitRecording -> "正在聆听，轻点发送"
        voiceState.active -> "实时语音对话中"
        else -> "待命，轻点开始说话"
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(126.dp),
            contentAlignment = Alignment.Center,
        ) {
            // Luminous golden-white wings (Draw phase only)
            Canvas(Modifier.fillMaxSize()) {
                val liveEnergy = energyState.value
                val breath = breathState.value
                val cx = size.width * 0.5f
                val cy = size.height * 0.54f
                val orbR = 45.dp.toPx()
                val glowBoost = 1f + liveEnergy * 0.55f + breath * 0.08f

                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to Color(0xFFFFF6DC).copy(alpha = (0.56f * glowBoost).coerceAtMost(0.92f)),
                        0.45f to Color(0xFFF6D9A5).copy(alpha = (0.26f * glowBoost).coerceAtMost(0.55f)),
                        1.0f to Color.Transparent,
                        center = Offset(cx, cy + orbR * 0.35f),
                        radius = orbR * 2.2f,
                    ),
                    radius = orbR * 2.2f,
                    center = Offset(cx, cy + orbR * 0.35f),
                )

                val wingSpan = size.width * 0.40f
                val wingTopY = cy - orbR * 0.62f
                listOf(-1f, 1f).forEach { side ->
                    val wing = Path().apply {
                        moveTo(cx + side * orbR * 0.72f, cy + orbR * 0.68f)
                        quadraticTo(cx + side * wingSpan * 0.45f, cy + orbR * 0.12f, cx + side * wingSpan, wingTopY)
                    }
                    val inner = cx + side * orbR * 0.65f
                    val outer = cx + side * wingSpan
                    val coreColors = listOf(Color(0xFFFFF4D4).copy(alpha = (0.80f * glowBoost).coerceAtMost(1f)), Color.Transparent)
                    val haloColors = listOf(Color(0xFFFFE9B8).copy(alpha = (0.26f * glowBoost).coerceAtMost(0.6f)), Color.Transparent)
                    val start = if (side < 0) outer else inner
                    val end = if (side < 0) inner else outer
                    drawPath(
                        path = wing,
                        brush = Brush.horizontalGradient(if (side < 0) haloColors.reversed() else haloColors, startX = start, endX = end),
                        style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawPath(
                        path = wing,
                        brush = Brush.horizontalGradient(if (side < 0) coreColors.reversed() else coreColors, startX = start, endX = end),
                        style = Stroke(width = 1.6.dp.toPx() * glowBoost, cap = StrokeCap.Round),
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // Left: `∞` continuous real-time duplex (soft warm radial halo, never a hard disc)
                Box(
                    Modifier
                        .testTag("sol-dawn-duplex-btn")
                        .size(56.dp)
                        .clip(CircleShape)
                        .semantics { stateDescription = if (activeDuplex) "已开启连续对话" else "未开启连续对话" }
                        .dawnPressable(onClick = onToggleDuplex, label = "连续实时语音对话", pressedScale = 0.84f),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(48.dp)) {
                        val breath = breathState.value
                        val center = Offset(size.width / 2f, size.height / 2f)
                        if (activeDuplex) {
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0.0f to Color(0x70FFE9B8),
                                    0.55f to Color(0x30FFF1D0),
                                    1.0f to Color.Transparent,
                                    center = center,
                                    radius = size.minDimension * (0.48f + 0.04f * breath),
                                ),
                                radius = size.minDimension * (0.48f + 0.04f * breath),
                                center = center,
                            )
                        }
                        val iconW = 30.dp.toPx()
                        val iconH = 30.dp.toPx()
                        val ox = (size.width - iconW) / 2f
                        val cy = size.height * 0.5f
                        val path = Path().apply {
                            moveTo(ox + iconW * 0.5f, cy)
                            cubicTo(ox + iconW * 0.34f, cy - iconH * 0.34f, ox + iconW * 0.08f, cy - iconH * 0.28f, ox + iconW * 0.08f, cy)
                            cubicTo(ox + iconW * 0.08f, cy + iconH * 0.28f, ox + iconW * 0.34f, cy + iconH * 0.34f, ox + iconW * 0.5f, cy)
                            cubicTo(ox + iconW * 0.66f, cy - iconH * 0.34f, ox + iconW * 0.92f, cy - iconH * 0.28f, ox + iconW * 0.92f, cy)
                            cubicTo(ox + iconW * 0.92f, cy + iconH * 0.28f, ox + iconW * 0.66f, cy + iconH * 0.34f, ox + iconW * 0.5f, cy)
                        }
                        drawPath(
                            path = path,
                            color = if (activeDuplex) Color(0xFFFFF4D6) else Color.White.copy(alpha = 0.92f),
                            style = Stroke(width = if (activeDuplex) 2.2.dp.toPx() else 1.7.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                }

                // Center: glowing frosted voice orb + phase-aware Dawn halo + 60fps reactive 5-bar waveform
                Box(
                    Modifier
                        .testTag("sol-dawn-voice-orb")
                        .size(94.dp)
                        .clip(CircleShape)
                        .semantics { stateDescription = orbStateDesc }
                        .dawnPressable(
                            onClick = {
                                dismissKeyboardAndClearFocus()
                                onTapVoiceOrb()
                            },
                            label = if (voiceState.canCommitRecording) "发送语音" else "实时语音指令",
                            pressedScale = 0.88f,
                            strongHaptic = true,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val liveEnergy = energyState.value
                        val breath = breathState.value
                        val wavePhase = wavePhaseState.value
                        val idleBreath = if (voiceState.active) 0f else breath * 0.012f
                        val r = size.minDimension * (0.452f + idleBreath)
                        val center = Offset(size.width / 2f, size.height / 2f)

                        drawCircle(
                            brush = Brush.radialGradient(
                                0.0f to Color(0xA89BA8C2),
                                0.62f to Color(0xBCACB5CA),
                                0.90f to Color(0xDCE4DEEA),
                                1.0f to Color(0xFFFFF6E4),
                                center = Offset(center.x, center.y - r * 0.14f),
                                radius = r * 1.12f,
                            ),
                            radius = r,
                            center = center,
                        )
                        drawCircle(
                            brush = Brush.verticalGradient(
                                0f to Color.White.copy(alpha = 0.36f),
                                0.5f to Color.Transparent,
                                startY = center.y - r,
                                endY = center.y + r * 0.2f,
                            ),
                            radius = r * 0.92f,
                            center = Offset(center.x, center.y - r * 0.04f),
                        )
                        drawCircle(
                            brush = Brush.sweepGradient(
                                0.0f to Color(0xAAFFFFFF),
                                0.22f to Color(0xFFFFF7E2),
                                0.38f to Color(0xFFFFE5AD),
                                0.56f to Color(0xCCFFFFFF),
                                0.78f to Color(0x99F3F6FA),
                                1.0f to Color(0xAAFFFFFF),
                                center = center,
                            ),
                            radius = r,
                            center = center,
                            style = Stroke(width = (2.4.dp.toPx() + liveEnergy * 1.6.dp.toPx())),
                        )
                        if (voiceState.active) {
                            val phaseRingColor = when (voiceState.phase) {
                                SolLiveVoiceEngine.VoicePhase.LISTENING -> Color(0xFFA7CEFF)
                                SolLiveVoiceEngine.VoicePhase.SPEAKING -> Color(0xFFFFE3A3)
                                else -> Color(0xFFFFF4D6)
                            }
                            drawCircle(
                                color = phaseRingColor.copy(alpha = (0.34f + liveEnergy * 0.38f).coerceIn(0f, 0.78f)),
                                radius = r + (3.dp.toPx() + liveEnergy * 4.5.dp.toPx()),
                                center = center,
                                style = Stroke(width = 2.6.dp.toPx()),
                            )
                            if (voiceState.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING ||
                                voiceState.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING
                            ) {
                                val sweepStart = (wavePhase * 180f / PI.toFloat()) % 360f
                                drawArc(
                                    color = Color(0xFFFFF7E0),
                                    startAngle = sweepStart,
                                    sweepAngle = 78f,
                                    useCenter = false,
                                    topLeft = Offset(center.x - (r + 3.5.dp.toPx()), center.y - (r + 3.5.dp.toPx())),
                                    size = Size((r + 3.5.dp.toPx()) * 2f, (r + 3.5.dp.toPx()) * 2f),
                                    style = Stroke(width = 2.8.dp.toPx(), cap = StrokeCap.Round),
                                )
                            }
                        }
                        if (isError) {
                            drawCircle(
                                color = Color(0xFFFFD9A8).copy(alpha = 0.55f),
                                radius = r + 3.dp.toPx(),
                                center = center,
                                style = Stroke(width = 1.5.dp.toPx()),
                            )
                        }

                        val baseHeights = floatArrayOf(0.11f, 0.21f, 0.32f, 0.21f, 0.11f)
                        val phases = floatArrayOf(0.0f, 1.1f, 2.2f, 3.3f, 4.4f)
                        val barWidth = 3.1.dp.toPx()
                        val gap = 4.6.dp.toPx()
                        val totalW = barWidth * 5 + gap * 4
                        val startX = center.x - totalW / 2f
                        for (i in 0 until 5) {
                            val waveBoost = if (voiceState.active) {
                                val osc = ((sin(wavePhase * 1.8f + phases[i]) + 1f) * 0.5f)
                                liveEnergy * (0.14f + osc * 0.24f)
                            } else {
                                0f
                            }
                            val hFrac = (baseHeights[i] + waveBoost).coerceIn(0.08f, 0.56f)
                            val barH = size.height * hFrac
                            val x = startX + i * (barWidth + gap)
                            drawRoundRect(
                                color = Color.White.copy(alpha = 0.96f),
                                topLeft = Offset(x, center.y - barH / 2f),
                                size = Size(barWidth, barH),
                                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                            )
                        }
                    }
                }

                // Right: `○○/○○` quick center
                Box(
                    Modifier
                        .testTag("sol-dawn-capability-btn")
                        .size(56.dp)
                        .clip(CircleShape)
                        .dawnPressable(onClick = onOpenCapabilityGrid, label = "快捷中心", pressedScale = 0.84f),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(24.dp)) {
                        val r = 4.3.dp.toPx()
                        val stroke = 1.65.dp.toPx()
                        val o = size.width * 0.27f
                        listOf(
                            Offset(o, o),
                            Offset(size.width - o, o),
                            Offset(o, size.height - o),
                            Offset(size.width - o, size.height - o),
                        ).forEach { pt ->
                            drawCircle(Color.White.copy(alpha = 0.92f), radius = r, center = pt, style = Stroke(width = stroke))
                        }
                    }
                }
            }
        }

        // Crossfading bottom prompt (only shows MM:SS timer when tier==2 or timer has ticked)
        val i18n = ai.sol.next.i18n.LocalSolStrings.current
        val prompt = when {
            voiceState.canCommitRecording && (voiceState.recordingSeconds > 0 || voiceState.tier == 2) -> {
                val secs = voiceState.recordingSeconds.coerceAtLeast(0)
                if (voiceState.partialUserText.isNotBlank()) {
                    "正在聆听 ${secs / 60}:${(secs % 60).toString().padStart(2, '0')} · 轻点光球发送"
                } else {
                    "正在聆听 ${secs / 60}:${(secs % 60).toString().padStart(2, '0')} · 说话即可识别"
                }
            }
            voiceState.canCommitRecording -> if (voiceState.partialUserText.isNotBlank()) "正在聆听 · 轻点光球发送" else "正在聆听 · 直接说出指令"
            isError -> i18n.retryBtn
            activeDuplex && voiceState.statusPrompt.isBlank() -> i18n.voicePromptIdle
            voiceState.statusPrompt.isBlank() || voiceState.statusPrompt == "说出你的指令" -> i18n.voicePromptIdle
            else -> voiceState.statusPrompt
        }
        AnimatedContent(
            targetState = prompt,
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
            label = "dock_prompt_fade",
        ) { line ->
            Text(
                text = line,
                style = SolType.Caption.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Normal,
                    letterSpacing = 1.2.sp,
                    fontFeatureSettings = "tnum",
                    shadow = Shadow(Color(0x4A000000), Offset(0f, 1f), 6f),
                ),
                color = Color.White.copy(alpha = 0.95f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
            )
        }

        // Live voice quick-control strip (1-tap barge-in / stop / seamless switch to keyboard!)
        AnimatedVisibility(
            visible = voiceState.active,
            enter = fadeIn(tween(180)) + expandVertically(tween(200)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(160)),
        ) {
            Row(
                Modifier.padding(top = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING) {
                    DawnSkyChip(text = i18n.bargeIn, dot = DawnTokens.Gold, onClick = onTapVoiceOrb)
                }
                DawnSkyChip(text = i18n.stopVoice, dot = DawnTokens.Red, onClick = onStopVoice)
                DawnSkyChip(
                    text = i18n.switchToText,
                    dot = Color.White,
                    onClick = {
                        wantTextFocusAfterVoiceStop = true
                        onStopVoice()
                    },
                )
            }
        }

        // Translucent Dawn Glass text input bar + focused-only quick starters (zero idle clutter!)
        AnimatedVisibility(
            visible = !voiceState.active,
            enter = fadeIn(tween(200)) + expandVertically(tween(220)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
        ) {
            val canSend = textDraft.isNotBlank()
            fun submitNow(overrideText: String? = null) {
                val cmd = (overrideText ?: textDraft).trim()
                if (cmd.isNotEmpty()) {
                    textDraft = ""
                    dismissKeyboardAndClearFocus()
                    onSubmitText(cmd)
                }
            }
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Focused + empty quick starters right above keyboard for effortless 1-tap launch!
                AnimatedVisibility(
                    visible = textFocused && textDraft.isEmpty(),
                    enter = fadeIn(tween(160)) + expandVertically(tween(180)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(140)),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        i18n.quickStarters.forEach { quick ->
                            Text(
                                text = quick,
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = Color.White,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(Color(0x52FFFFFF))
                                    .border(0.7.dp, Color(0x96FFFFFF), SolShapes.Pill)
                                    .dawnPressable(onClick = { submitNow(quick) }, pressedScale = 0.93f)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                        .heightIn(min = 48.dp)
                        .dawnGlass(
                            shape = RoundedCornerShape(24.dp),
                            fill = Color(0xEBFFFFFF),
                            borderColor = if (textFocused) DawnTokens.Blue.copy(alpha = 0.55f) else Color(0xFAFFFFFF),
                            elevation = if (textFocused) 14.dp else 10.dp,
                        )
                        .padding(start = 15.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    DawnGlyph(DawnGlyphKind.KEYBOARD, if (textFocused) DawnTokens.Blue else DawnTokens.Ink2, 18.dp)
                    Box(
                        Modifier
                            .weight(1f)
                            .testTag("sol-dawn-text-input"),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (textDraft.isEmpty()) {
                            Text(
                                text = i18n.inputPlaceholder,
                                style = SolType.Body.copy(fontSize = 14.5.sp),
                                color = DawnTokens.Ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = textDraft,
                            onValueChange = { next ->
                                if (textDraft.isEmpty() && next.isNotEmpty()) onTypingStart()
                                textDraft = next
                            },
                            maxLines = 4,
                            textStyle = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 20.sp, color = DawnTokens.Ink),
                            cursorBrush = SolidColor(DawnTokens.Blue),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submitNow() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .onFocusChanged { textFocused = it.isFocused },
                        )
                    }
                    if (textDraft.length >= 6) {
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .dawnPressable(onClick = { textDraft = "" }, label = "清空输入", pressedScale = 0.85f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(9.dp)) {
                                val s = 1.4.dp.toPx()
                                drawLine(DawnTokens.Ink3, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                                drawLine(DawnTokens.Ink3, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
                            }
                        }
                    }
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (canSend) DawnTokens.Blue else Color(0xFFE9EEF6))
                            .testTag("sol-dawn-text-send")
                            .dawnPressable(
                                onClick = { submitNow() },
                                enabled = canSend,
                                label = "发送文字指令",
                                pressedScale = 0.88f,
                                strongHaptic = canSend,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnGlyph(DawnGlyphKind.SEND, if (canSend) Color.White else DawnTokens.Ink3, 17.dp)
                    }
                }
            }
        }
    }
}

/**
 * Sol Next Flagship 3D Research Spirit Fox Brand Logo Mark with zero-idle-cost VisionOS 3D entrance:
 * - Plays a silky 1.8s 3D perspective tilt + diagonal optical specular sheen sweep on mount
 * - Reads animation progress strictly inside `graphicsLayer {}` & `Canvas {}` (0 recompositions/sec)
 * - Settles cleanly to 0 FPS / 0% idle CPU so 120Hz LTPO displays drop immediately to ultra-low-power idle
 */
@Composable
fun SolOrbitLogoMark(
    size: Dp = 34.dp,
    modifier: Modifier = Modifier,
) {
    if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(ai.sol.next.R.drawable.codex_go),
            contentDescription = ai.sol.next.clientDisplayName, modifier = modifier.size(size).clip(RoundedCornerShape(27)),
        )
        return
    }
    val reduceMotion = ai.sol.next.ui.theme.SolTheme.reduceMotion
    val animateEntrance = !reduceMotion && size >= 40.dp
    val entranceProgress = remember { androidx.compose.animation.core.Animatable(if (animateEntrance) 0f else 1f) }
    LaunchedEffect(animateEntrance) {
        if (animateEntrance) {
            entranceProgress.snapTo(0f)
            entranceProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 1_800, easing = FastOutSlowInEasing),
            )
        } else {
            entranceProgress.snapTo(1f)
        }
    }

    val shape = RoundedCornerShape(percent = 26)
    val density = LocalDensity.current.density
    val amplitude = if (size >= 52.dp) 1f else 0.55f
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val p = entranceProgress.value
                val env = kotlin.math.sin(p * kotlin.math.PI.toFloat())
                val sway = kotlin.math.sin(p * (2.0 * kotlin.math.PI).toFloat()) * env
                cameraDistance = 12f * density
                rotationY = sway * 7.0f * amplitude
                rotationX = env * 3.5f * amplitude
                translationY = -env * 2.0f * amplitude * density
            }
            .clip(shape)
            .background(Color(0xFF0C1430))
            .border(
                width = if (size >= 40.dp) 1.1.dp else 0.65.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color(0xCC9EE8FF),
                        Color(0x38FFFFFF),
                        Color(0x667EA6FF),
                    ),
                ),
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(id = ai.sol.next.R.drawable.sol_brand_logo_3d),
            contentDescription = "Sol Next",
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (animateEntrance) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val p = entranceProgress.value
                if (p < 0.999f) {
                    val w = this.size.width
                    val h = this.size.height
                    val sheenPhase = -0.35f + p * 1.70f
                    val cx = w * sheenPhase
                    drawRect(
                        brush = Brush.linearGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                0.42f to Color.Transparent,
                                0.50f to Color.White.copy(alpha = 0.24f),
                                0.58f to Color.Transparent,
                                1.0f to Color.Transparent,
                            ),
                            start = Offset(cx - w * 0.55f, 0f),
                            end = Offset(cx + w * 0.55f, h),
                        ),
                    )
                }
            }
        }
    }
}

/**
 * `○○/○○` Quick Hub — opaque pearl Dawn Orbit sheet with flagship tiles,
 * One-Tap Screen Translator, Smart Routines entry, and compact Game Live Hub (`游戏直通舱`).
 */
@Composable
fun SolDawnCapabilitySheet(
    visible: Boolean,
    vDisplayActive: Boolean,
    pinnedShortcuts: List<String>,
    onDismiss: () -> Unit,
    onOpenTab: (SolTab) -> Unit,
    onOpenVirtualPhone: () -> Unit,
    onRunPrompt: (String) -> Unit,
    currentAppName: String = "",
    activeRoutineCount: Int = 0,
    onScreenTranslate: () -> Unit = { onRunPrompt("翻译当前屏幕") },
    onOpenRoutines: () -> Unit = {},
    archivedReportCount: Int = 0,
    pluginStatusSummary: String = "未连接",
    onOpenReportArchive: () -> Unit = {},
    onOpenConnectorPlugins: () -> Unit = {},
    frontierSummary: String = "蜂群 · 深度研究 · 树搜索 · MCP/A2A",
    onOpenFrontierHub: () -> Unit = {},
) {
    val gameActive = vDisplayActive || isKnownGameLabel(currentAppName)
    val reduceMotion = SolTheme.reduceMotion
    val i18n = ai.sol.next.i18n.LocalSolStrings.current

    DawnBottomSheet(visible = visible, onDismiss = onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SolOrbitLogoMark(size = 28.dp)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(i18n.quickHubTitle, style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink)
                Text(i18n.quickHubSub, style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(SolShapes.Pill)
                    .background(Color(0xFFEFF2F7))
                    .dawnPressable(onClick = onDismiss, label = i18n.collapse, pressedScale = 0.92f)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(i18n.collapse, style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Ink2)
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Spotlight Singularity OS Command Center Card (`前沿智核 · 蜂群 / 深研 / 树搜索 / 技能工坊 / MCP / A2A / Titans / World Model`)
            Row(
                Modifier
                    .fillMaxWidth()
                    .dawnGlass(
                        shape = RoundedCornerShape(20.dp),
                        fill = Color(0xFFF3F8FF),
                        borderColor = Color(0xFFBFD7FA),
                        elevation = 4.dp,
                    )
                    .dawnPressable(
                        onClick = {
                            onDismiss()
                            onOpenFrontierHub()
                        },
                        pressedScale = 0.96f,
                        strongHaptic = true,
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(DawnTokens.Blue),
                    contentAlignment = Alignment.Center,
                ) {
                    DawnGlyph(DawnGlyphKind.SPARK, Color.White, 21.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        ai.sol.next.i18n.SolLabels.show("前沿智核 · Singularity OS"),
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = DawnTokens.Ink,
                    )
                    Text(
                        frontierSummary,
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = DawnTokens.Blue,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.Blue)
                        .padding(horizontal = 11.dp, vertical = 5.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("进入"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                }
            }

            data class Tile(val title: String, val sub: String, val glyph: DawnGlyphKind, val tint: Color, val bg: Color, val action: () -> Unit)
            val routineSub = if (activeRoutineCount > 0) "$activeRoutineCount · ${i18n.scheduledTasksSub}" else i18n.scheduledTasksSub
            val tiles = listOf(
                Tile(i18n.tabTasks, i18n.tabTasksSub, DawnGlyphKind.TASKS, DawnTokens.Blue, DawnTokens.BlueSoft) { onOpenTab(SolTab.TASKS) },
                Tile(i18n.tabCall, i18n.tabCallSub, DawnGlyphKind.CALL, DawnTokens.Green, DawnTokens.GreenSoft) { onOpenTab(SolTab.CALL) },
                Tile("历史报告", if (archivedReportCount > 0) "已归档 $archivedReportCount 份" else "多轮报告检索", DawnGlyphKind.HISTORY, DawnTokens.Blue, DawnTokens.BlueSoft, onOpenReportArchive),
                Tile("微信 · 飞书", pluginStatusSummary, DawnGlyphKind.SPARK, DawnTokens.Green, DawnTokens.GreenSoft, onOpenConnectorPlugins),
                Tile(i18n.screenTranslate, i18n.screenTranslateSub, DawnGlyphKind.TRANSLATE, DawnTokens.Blue, DawnTokens.BlueSoft, onScreenTranslate),
                Tile(i18n.scheduledTasks, routineSub, DawnGlyphKind.CLOCK, DawnTokens.Amber, DawnTokens.GoldSoft, onOpenRoutines),
                Tile(i18n.tabSettings, i18n.tabSettingsSub, DawnGlyphKind.SETTINGS, DawnTokens.Ink2, Color(0xFFEEF1F6)) { onOpenTab(SolTab.SETTINGS) },
                if (vDisplayActive) {
                    Tile(i18n.virtualScreenActiveChip, i18n.tabTasksLive, DawnGlyphKind.PHONE_SCREEN, DawnTokens.Green, DawnTokens.GreenSoft, onOpenVirtualPhone)
                } else {
                    Tile(i18n.permissionsLabel, i18n.corePermissionsHeader, DawnGlyphKind.SHIELD, DawnTokens.Amber, DawnTokens.GoldSoft) { onOpenTab(SolTab.CONTROL) }
                },
            )
            tiles.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEach { t ->
                        Row(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 60.dp)
                                .dawnGlass(shape = RoundedCornerShape(18.dp), fill = DawnTokens.PearlOpaque, borderColor = DawnTokens.Silver, elevation = 4.dp)
                                .dawnPressable(
                                    onClick = {
                                        onDismiss()
                                        t.action()
                                    },
                                    pressedScale = 0.95f,
                                )
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(t.bg),
                                contentAlignment = Alignment.Center,
                            ) {
                                DawnGlyph(t.glyph, t.tint, 19.dp)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(t.title, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = DawnTokens.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(t.sub, style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"), color = DawnTokens.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            // High-frequency everyday 1-tap recipes (`生活高频一键指令`)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DawnGlyph(DawnGlyphKind.SPARK, DawnTokens.Blue, 15.dp)
                    Text(ai.sol.next.i18n.SolLabels.show("高频一键指令"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Spacer(Modifier.weight(1f))
                    Text(ai.sol.next.i18n.SolLabels.show("点一下即刻自动执行"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf(
                        "查电量和存储" to "帮我查一下电量和剩余存储空间",
                        "切换深色模式" to "帮我切换深色模式",
                        "打开蓝牙设置" to "打开蓝牙设置",
                        "总结当前屏幕" to "总结当前屏幕重点",
                        "淘宝比价搜好物" to "打开淘宝",
                    ).forEach { (label, prompt) ->
                        Text(
                            text = label,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = DawnTokens.Ink,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(Color(0xFFEEF3FB))
                                .border(0.75.dp, Color(0xFFD3E1F8), SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        onDismiss()
                                        onRunPrompt(prompt)
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            // Feature 1: Game Live Hub (`游戏直通舱`) — sleek compact horizontal porcelain chip strip
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DawnGlyph(DawnGlyphKind.GAMEPAD, DawnTokens.Ink2, 15.dp)
                    Text(ai.sol.next.i18n.SolLabels.show("游戏直通舱"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = if (gameActive) "后台虚拟屏实时托管" else "默认后台独立屏运行",
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = if (gameActive) DawnTokens.Green else DawnTokens.Ink3,
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (gameActive) {
                        Row(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.GreenSoft)
                                .border(0.85.dp, Color(0xFFB3E5C5), SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        onDismiss()
                                        onRunPrompt("帮我实时操作并打通当前游戏")
                                    },
                                    pressedScale = 0.94f,
                                    strongHaptic = true,
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DawnPulsingDot(DawnTokens.Green, reduceMotion = reduceMotion)
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("当前游戏 · 实时托管"),
                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                color = DawnTokens.Green,
                                maxLines = 1,
                            )
                        }
                    }
                    val gameChips = listOf(
                        Triple("金铲铲之战", DawnTokens.Gold, "帮我打开金铲铲之战并实时运营帮我吃鸡"),
                        Triple("斗地主", DawnTokens.Amber, "帮我玩斗地主实时出牌获胜"),
                        Triple("王者荣耀", DawnTokens.Blue, "帮我实时操控王者荣耀对局"),
                        Triple("和平精英", DawnTokens.Green, "帮我实时玩和平精英"),
                        Triple("当前游戏通关", DawnTokens.Ink2, "帮我实时操作并打通当前游戏"),
                    )
                    gameChips.forEach { (label, dotColor, prompt) ->
                        Row(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.PearlOpaque)
                                .border(0.85.dp, DawnTokens.Silver, SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        onDismiss()
                                        onRunPrompt(prompt)
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(Modifier.size(6.5.dp).clip(CircleShape).background(dotColor))
                            Text(
                                text = label,
                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = DawnTokens.Ink,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(ai.sol.next.i18n.SolLabels.show("试试这样说"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                val quickPrompts = (
                    pinnedShortcuts.take(2).map { "★ ${it.take(10)}" to it } + listOf(
                        "查看电量和存储" to "帮我查一下当前电量、剩余存储空间和内存状态",
                        "总结当前页面" to "总结当前页面",
                        "关掉烦人弹窗" to "检查当前屏幕是否有广告弹窗或升级提示，并帮我安全关闭",
                        "打开深色模式" to "帮我打开系统深色模式",
                    )
                    ).take(4)
                quickPrompts.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (lbl, prm) ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(SolShapes.Pill)
                                    .background(DawnTokens.BlueSoft.copy(alpha = 0.72f))
                                    .border(0.75.dp, Color(0xFFD0DFF9), SolShapes.Pill)
                                    .dawnPressable(
                                        onClick = {
                                            onDismiss()
                                            onRunPrompt(prm)
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "“$lbl”",
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                    color = DawnTokens.Blue,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isKnownGameLabel(label: String): Boolean {
    val clean = label.trim().lowercase()
    if (clean.isEmpty()) return false
    return listOf("金铲铲", "jkchess", "斗地主", "hlddz", "王者", "sgame", "和平精英", "pubgmhd", "原神", "yuanshen", "星穹", "hkrpg", "英雄联盟", "lolm", "游戏")
        .any { clean.contains(it) }
}

/**
 * Smart Routines & Scheduled Automations (`定时/循环自动任务`) opaque pearl bottom sheet + creation dialog.
 */
@Composable
fun SolDawnRoutinesSheet(
    visible: Boolean,
    routines: List<ai.sol.next.personal.SolRoutine>,
    onDismiss: () -> Unit,
    onToggleRoutine: (id: String, enabled: Boolean) -> Unit,
    onRunRoutineNow: (ai.sol.next.personal.SolRoutine) -> Unit,
    onDeleteRoutine: (id: String) -> Unit,
    onCreateRoutine: (title: String, prompt: String, hour: Int, minute: Int, repeatDaily: Boolean) -> String?,
) {
    var createDialogOpen by remember { mutableStateOf(false) }

    DawnBottomSheet(visible = visible, onDismiss = onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(DawnTokens.GoldSoft),
                contentAlignment = Alignment.Center,
            ) {
                DawnGlyph(DawnGlyphKind.CLOCK, DawnTokens.Amber, 18.dp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(ai.sol.next.i18n.SolLabels.show("定时任务"), style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("按时自动执行 · 锁屏时自动转为一键提醒"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
            }
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.Blue)
                    .dawnPressable(onClick = { createDialogOpen = true }, label = "新建定时任务", pressedScale = 0.94f, strongHaptic = true)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                DawnGlyph(DawnGlyphKind.PLUS, Color.White, 12.dp)
                Text(ai.sol.next.i18n.SolLabels.show("新建"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }

        if (routines.isEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(DawnTokens.PearlOpaque)
                    .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
                    .padding(horizontal = 18.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("还没有定时自动任务"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
                Text(
                    ai.sol.next.i18n.SolLabels.show("点击右上角「+ 新建」，或直接对 Sol 说“每天早上8点帮我查电量”。"),
                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    color = DawnTokens.Ink3,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                routines.forEach { routine ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(DawnTokens.PearlOpaque)
                            .border(
                                0.85.dp,
                                if (routine.enabled) Color(0xFFC4D8F8) else DawnTokens.Silver,
                                RoundedCornerShape(18.dp),
                            )
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = routine.formattedTime(),
                                style = SolType.Title.copy(
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = if (routine.enabled) DawnTokens.Blue else DawnTokens.Ink3,
                            )
                            Box(
                                Modifier
                                    .clip(SolShapes.Pill)
                                    .background(if (routine.repeatDaily) DawnTokens.BlueSoft else Color(0xFFEEF1F6))
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = if (routine.repeatDaily) "每天" else "单次",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = if (routine.repeatDaily) DawnTokens.Blue else DawnTokens.Ink2,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            Switch(
                                checked = routine.enabled,
                                onCheckedChange = { onToggleRoutine(routine.id, it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = DawnTokens.Blue,
                                    uncheckedThumbColor = Color.White,
                                    uncheckedTrackColor = Color(0xFFD5DCE7),
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = routine.title,
                                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                color = DawnTokens.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = routine.prompt,
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = DawnTokens.Ink2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (routine.lastSummary.isNotBlank()) {
                                Text(
                                    text = "上次：${routine.lastSummary}",
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = DawnTokens.Green,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(SolShapes.Pill)
                                    .background(DawnTokens.BlueSoft)
                                    .dawnPressable(
                                        onClick = { onRunRoutineNow(routine) },
                                        label = "立即运行${routine.title}",
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("运行"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                            }
                            Spacer(Modifier.weight(1f))
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFF4F6FA))
                                    .dawnPressable(
                                        onClick = { onDeleteRoutine(routine.id) },
                                        label = "删除${routine.title}",
                                        pressedScale = 0.88f,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Canvas(Modifier.size(11.dp)) {
                                    val s = 1.6.dp.toPx()
                                    drawLine(DawnTokens.Ink2, Offset(0f, 0f), Offset(size.width, size.height), s, StrokeCap.Round)
                                    drawLine(DawnTokens.Ink2, Offset(size.width, 0f), Offset(0f, size.height), s, StrokeCap.Round)
                                }
                            }
                        }
                    }
                }
            }
        }

        Text(
            text = ai.sol.next.i18n.SolLabels.show("端侧 AES-256 加密保存 · 拒绝支付、转账、删除或卸载类高风险自动指令"),
            style = SolType.Micro.copy(fontSize = 11.sp),
            color = DawnTokens.Ink3,
        )
    }

    if (createDialogOpen) {
        var title by remember { mutableStateOf("") }
        var prompt by remember { mutableStateOf("") }
        var hour by remember { mutableStateOf(8) }
        var minute by remember { mutableStateOf(0) }
        var repeatDaily by remember { mutableStateOf(true) }
        var errorText by remember { mutableStateOf<String?>(null) }

        fun submitCreate() {
            val err = onCreateRoutine(title, prompt, hour, minute, repeatDaily)
            if (err != null) {
                errorText = err
            } else {
                createDialogOpen = false
            }
        }

        DawnDialog(
            title = "新建定时任务",
            subtitle = "设置执行时间与自然语言目标，到点自动运行",
            onDismiss = { createDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("保存并启用"),
            onConfirm = ::submitCreate,
        ) {
            DawnTextField(
                value = title,
                onValueChange = {
                    title = it
                    errorText = null
                },
                label = "任务名称（可选，如 早安电量简报）",
                imeAction = ImeAction.Next,
            )
            DawnTextField(
                value = prompt,
                onValueChange = {
                    prompt = it
                    errorText = null
                },
                label = "要自动执行的内容（必填）",
                singleLine = false,
                maxLines = 3,
                errorText = errorText,
            )

            // Tactile HH:MM stepper (>=48dp touch targets + tabular numerals)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFFF5F7FB))
                    .border(0.75.dp, DawnTokens.Silver, RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                TimeStepButton("−") { hour = (hour + 23) % 24 }
                Text(
                    text = hour.toString().padStart(2, '0'),
                    style = SolType.Title.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    color = DawnTokens.Ink,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                TimeStepButton("+") { hour = (hour + 1) % 24 }
                Text(
                    text = ":",
                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                    color = DawnTokens.Ink3,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                TimeStepButton("−") { minute = (minute + 55) % 60 }
                Text(
                    text = minute.toString().padStart(2, '0'),
                    style = SolType.Title.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    color = DawnTokens.Ink,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                TimeStepButton("+") { minute = (minute + 5) % 60 }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(8 to 0, 12 to 30, 21 to 30, 22 to 0).forEach { (h, m) ->
                    val active = hour == h && minute == m
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                            .clip(SolShapes.Pill)
                            .background(if (active) DawnTokens.Blue else DawnTokens.BlueSoft)
                            .dawnPressable(
                                onClick = {
                                    hour = h
                                    minute = m
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                            color = if (active) Color.White else DawnTokens.Blue,
                        )
                    }
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFFF5F7FB))
                    .toggleable(
                        value = repeatDaily,
                        role = Role.Switch,
                        onValueChange = { repeatDaily = it },
                    )
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(ai.sol.next.i18n.SolLabels.show("每天重复执行"), style = SolType.Body.copy(fontSize = 14.sp), color = DawnTokens.Ink)
                    Text(
                        if (repeatDaily) "每天同一时间自动触发" else "仅执行一次后自动关闭",
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = DawnTokens.Ink3,
                    )
                }
                Switch(
                    checked = repeatDaily,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = DawnTokens.Blue,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0xFFD5DCE7),
                        uncheckedBorderColor = Color.Transparent,
                    ),
                )
            }
        }
    }
}

@Composable
private fun TimeStepButton(symbol: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(DawnTokens.PearlOpaque)
            .border(0.75.dp, DawnTokens.Silver, CircleShape)
            .dawnPressable(onClick = onClick, pressedScale = 0.88f),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Ink)
    }
}

/**
 * 100% opaque porcelain dialog with `imePadding()` + internal scroll so keyboards NEVER cover buttons.
 */
@Composable
internal fun DawnDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    confirmColor: Color = DawnTokens.Blue,
    dismissText: String? = "取消",
    secondaryActionText: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(DawnTokens.Scrim)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .shadow(24.dp, RoundedCornerShape(26.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.verticalGradient(
                            0f to DawnTokens.PearlOpaque,
                            1f to Color(0xFFFAFBFD),
                        ),
                    )
                    .border(1.dp, Color(0xFFE0E7F3), RoundedCornerShape(26.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    leading?.invoke()
                    Column(Modifier.weight(1f)) {
                        Text(title, style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink)
                        if (!subtitle.isNullOrBlank()) {
                            Text(subtitle, style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink3)
                        }
                    }
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    content()
                }

                if (secondaryActionText != null && onSecondaryAction != null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.RedSoft)
                            .dawnPressable(onClick = onSecondaryAction, pressedScale = 0.96f)
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(secondaryActionText, style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Red)
                    }
                }

                if (confirmText != null || dismissText != null) {
                    Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (dismissText != null) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(SolShapes.Pill)
                                    .background(Color(0xFFEFF2F7))
                                    .dawnPressable(onClick = onDismiss, pressedScale = 0.95f)
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(dismissText, style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink2)
                            }
                        }
                        if (confirmText != null && onConfirm != null) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(SolShapes.Pill)
                                    .background(if (confirmEnabled) confirmColor else Color(0xFFBAC8DF))
                                    .dawnPressable(
                                        onClick = onConfirm,
                                        enabled = confirmEnabled,
                                        pressedScale = 0.95f,
                                        strongHaptic = true,
                                    )
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(confirmText, style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pearl outlined text field with password eye toggle, IME actions, and inline error messaging. */
@Composable
internal fun DawnTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    password: Boolean = false,
    maxLines: Int = if (singleLine) 1 else 3,
    keyboardType: KeyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
    imeAction: ImeAction = if (singleLine) ImeAction.Done else ImeAction.Default,
    onImeAction: (() -> Unit)? = null,
    errorText: String? = null,
) {
    var revealed by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label, style = SolType.Micro.copy(fontSize = 12.sp)) },
            singleLine = singleLine,
            maxLines = maxLines,
            isError = !errorText.isNullOrBlank(),
            visualTransformation = if (password && !revealed) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = imeAction,
            ),
            keyboardActions = KeyboardActions(
                onDone = onImeAction?.let { cb -> { cb() } },
                onNext = onImeAction?.let { cb -> { cb() } },
                onSend = onImeAction?.let { cb -> { cb() } },
            ),
            trailingIcon = if (password) {
                {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .dawnPressable(
                                onClick = { revealed = !revealed },
                                label = if (revealed) "隐藏密钥" else "显示密钥",
                                pressedScale = 0.86f,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnEyeGlyph(open = revealed, color = DawnTokens.Ink2)
                    }
                }
            } else {
                null
            },
            shape = RoundedCornerShape(14.dp),
            textStyle = SolType.Body.copy(fontSize = 14.5.sp, color = DawnTokens.Ink),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = DawnTokens.Blue,
                unfocusedBorderColor = DawnTokens.Silver,
                errorBorderColor = DawnTokens.Red,
                focusedLabelColor = DawnTokens.Blue,
                unfocusedLabelColor = DawnTokens.Ink3,
                cursorColor = DawnTokens.Blue,
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color(0xFFF8FAFD),
                focusedTextColor = DawnTokens.Ink,
                unfocusedTextColor = DawnTokens.Ink,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!errorText.isNullOrBlank()) {
            Text(
                text = errorText,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = DawnTokens.Red,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@Composable
private fun DawnEyeGlyph(open: Boolean, color: Color) {
    Canvas(Modifier.size(18.dp)) {
        val w = size.width
        val h = size.height
        val s = 1.55.dp.toPx()
        val eye = Path().apply {
            moveTo(w * 0.10f, h * 0.50f)
            quadraticTo(w * 0.50f, h * 0.14f, w * 0.90f, h * 0.50f)
            quadraticTo(w * 0.50f, h * 0.86f, w * 0.10f, h * 0.50f)
            close()
        }
        drawPath(eye, color, style = Stroke(s, cap = StrokeCap.Round))
        drawCircle(color, radius = w * 0.12f, center = Offset(w * 0.5f, h * 0.5f), style = Stroke(s))
        if (!open) {
            drawLine(color, Offset(w * 0.16f, h * 0.16f), Offset(w * 0.84f, h * 0.84f), s, StrokeCap.Round)
        }
    }
}
