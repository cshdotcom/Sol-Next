/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.ui.theme

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Sol Next 2.0.0 Design System:
 * Warm ivory Light surface (`#F7F5F1`) + crisp white elevated cards (`#FFFFFF`) and
 * Deep obsidian Dark surface (`#17161B`) + subtle hairline cards (`#222126`).
 * Engineered for zero-idle-GPU 120Hz fluidity on flagship Android displays.
 */
@Immutable
class SolColors(
    val bg: Color,
    val surface: Color,
    val fill: Color,
    val ink: Color,
    val ink2: Color,
    val ink3: Color,
    val hair: Color,
    val edge: Color,
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val ok: Color,
    val okSoft: Color,
    val warn: Color,
    val warnSolid: Color,
    val warnSoft: Color,
    val bad: Color,
    val badSoft: Color,
    val violet: Color,
    val violetSoft: Color,
    val cyan: Color,
    val cyanSoft: Color,
    val neutralSoft: Color,
    val answer: Color,
    val greySoft: Color,
    val glass: Color,
    val glassEdge: Color,
    val cardShadow: Color,
    val floatShadow: Color,
    val thumb: Color,
    val series: List<Color>,
    val seriesOther: Color,
    val grid: Color,
    val isDark: Boolean,
)

val SolLightColors = SolColors(
    bg = Color(0xFFFFF7F9),
    surface = Color(0xFFFFFAFB),
    fill = Color(0xFFFFEDF2),
    ink = Color(0xFF2A161F),
    ink2 = Color(0xFF5E3F4D),
    ink3 = Color(0xFF8C6B79),
    hair = Color(0xFFF9E2EA),
    edge = Color(0xFFF4D2DE),
    accent = Color(0xFFC83E6B),
    accentSoft = Color(0xFFFFE2EC),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF197A4B),
    okSoft = Color(0xFFE4F6EC),
    warn = Color(0xFFB55A14),
    warnSolid = Color(0xFFF59E0B),
    warnSoft = Color(0xFFFFF2DE),
    bad = Color(0xFFC9323B),
    badSoft = Color(0xFFFEE7E9),
    violet = Color(0xFFB85490),
    violetSoft = Color(0xFFFBE6F3),
    cyan = Color(0xFFE05784),
    cyanSoft = Color(0xFFFFE2EC),
    neutralSoft = Color(0xFFFFEDF2),
    answer = Color(0xFFFFFAFB),
    greySoft = Color(0xFFF9E2EA),
    glass = Color(0xEBFFF8FA),
    glassEdge = Color(0xFFF4D2DE),
    cardShadow = Color(0xFFC83E6B),
    floatShadow = Color(0xFF4A182B),
    thumb = Color(0xFFFFFFFF),
    series = listOf(Color(0xFFC83E6B), Color(0xFFE87A9E), Color(0xFFB85490)),
    seriesOther = Color(0xFFB895A3),
    grid = Color(0xFFF9E2EA),
    isDark = false,
)

val SolDarkColors = SolColors(
    bg = Color(0xFF160E12),
    surface = Color(0xFF22151C),
    fill = Color(0xFF301D27),
    ink = Color(0xFFFFF2F6),
    ink2 = Color(0xFFDFC0CB),
    ink3 = Color(0xFFA98895),
    hair = Color(0xFF371F2C),
    edge = Color(0xFF4B2B3C),
    accent = Color(0xFFFF8EB3),
    accentSoft = Color(0xFF4D1D32),
    onAccent = Color(0xFF3D0A1E),
    ok = Color(0xFF72D69A),
    okSoft = Color(0xFF133622),
    warn = Color(0xFFF6C667),
    warnSolid = Color(0xFFF59E0B),
    warnSoft = Color(0xFF3F2D10),
    bad = Color(0xFFFF8C94),
    badSoft = Color(0xFF4F1D22),
    violet = Color(0xFFE3A2D4),
    violetSoft = Color(0xFF3D1E3B),
    cyan = Color(0xFFFF8EB3),
    cyanSoft = Color(0xFF4D1D32),
    neutralSoft = Color(0xFF301D27),
    answer = Color(0xFF22151C),
    greySoft = Color(0xFF3B2430),
    glass = Color(0xE022151C),
    glassEdge = Color(0xFF4B2B3C),
    cardShadow = Color.Transparent,
    floatShadow = Color(0xFF000000),
    thumb = Color(0xFFFFFFFF),
    series = listOf(Color(0xFFFF8EB3), Color(0xFF72D69A), Color(0xFFE3A2D4)),
    seriesOther = Color(0xFF8C6B79),
    grid = Color(0xFF371F2C),
    isDark = true,
)

/** Typography tokens: size, line height, and weight only (colors provided from [SolTheme.colors]). */
object SolType {
    val LargeTitle = TextStyle(fontSize = 28.sp, lineHeight = 35.sp, fontWeight = FontWeight.Bold)
    val Title = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val Body = TextStyle(fontSize = 15.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal)
    val BodyStrong = TextStyle(fontSize = 15.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val Caption = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal)
    val Label = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    val Hint = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal)
    val Value = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal)
    val Micro = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Normal)
    val Display = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold)
}

/** Spacing scale. */
object SolSpace {
    val S4 = 4.dp
    val S8 = 8.dp
    val S12 = 12.dp
    val S16 = 16.dp
    val S20 = 20.dp
    val S24 = 24.dp
    val Page = 16.dp
}

/** Standard component dimensions. */
object SolSize {
    val TopBar = 56.dp
    val IconButton = 40.dp
    val RowMin = 52.dp
    val Button = 52.dp
    val Composer = 52.dp
    val Icon = 22.dp
    val Tile = 30.dp
    val TileIcon = 18.dp
    val SmallIcon = 16.dp
    const val IconStroke = 1.7f
}

/** Corner radii. */
object SolRadius {
    val Micro = 4.dp
    val BubbleTail = 6.dp
    val Tile = 9.dp
    val Chip = 12.dp
    val Button = 14.dp
    val Card = 16.dp
    val Bubble = 20.dp
    val Sheet = 24.dp
}

/** Pre-allocated shapes to avoid allocation during recomposition. */
object SolShapes {
    val Micro = RoundedCornerShape(SolRadius.Micro)
    val Card = RoundedCornerShape(SolRadius.Card)
    val Chip = RoundedCornerShape(SolRadius.Chip)
    val Sheet = RoundedCornerShape(SolRadius.Sheet)
    val SheetTop = RoundedCornerShape(topStart = SolRadius.Bubble, topEnd = SolRadius.Bubble)
    val UserBubble = RoundedCornerShape(SolRadius.Bubble, SolRadius.Bubble, SolRadius.BubbleTail, SolRadius.Bubble)
    val AnswerBubble = RoundedCornerShape(SolRadius.Bubble, SolRadius.Bubble, SolRadius.Bubble, SolRadius.BubbleTail)
    val Button = RoundedCornerShape(SolRadius.Button)
    val Tile = RoundedCornerShape(SolRadius.Tile)
    val Pill = CircleShape
}

/** Crisp deceleration motion curves respecting system reduced motion. */
object SolMotion {
    const val PAGE_MS = 220
    const val SWITCH_MS = 200
    val Decelerate: Easing = CubicBezierEasing(0f, 0f, 0.2f, 1f)

    fun <T> page(reduceMotion: Boolean): AnimationSpec<T> =
        if (reduceMotion) snap() else tween(PAGE_MS, easing = Decelerate)

    fun <T> switch(reduceMotion: Boolean): AnimationSpec<T> =
        if (reduceMotion) snap() else tween(SWITCH_MS, easing = Decelerate)
}

fun solAnimationsOff(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

/** Syncs edge-to-edge system bar icon polarity with active light/dark theme. */
fun ComponentActivity.solSystemBarsFor(dark: Boolean) {
    val transparent = android.graphics.Color.TRANSPARENT
    val lightScrim = android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
    val darkScrim = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    enableEdgeToEdge(
        statusBarStyle = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent),
        navigationBarStyle = if (dark) SystemBarStyle.dark(darkScrim) else SystemBarStyle.light(lightScrim, darkScrim),
    )
}

val LocalSolColors = staticCompositionLocalOf { SolLightColors }
val LocalSolReduceMotion = staticCompositionLocalOf { false }

object SolTheme {
    val colors: SolColors
        @Composable @ReadOnlyComposable get() = LocalSolColors.current

    val reduceMotion: Boolean
        @Composable @ReadOnlyComposable get() = LocalSolReduceMotion.current
}

@Composable
fun SolTheme(
    dark: Boolean = isSystemInDarkTheme(),
    reduceMotion: Boolean = false,
    themePreset: SolThemePreset = SolThemePreset.ORBIT_CLASSIC,
    uiStyle: SolUiStyle = SolUiStyle.STANDARD,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    remember(context) {
        SolOpticsThemeEngine.hydrateEyeCareWarmth(context)
        true
    }
    val eyeCareWarmth by SolOpticsThemeEngine.eyeCareWarmthFlow.collectAsState()
    val openSpec = remember(themePreset, dark, uiStyle, eyeCareWarmth) {
        SolOpenSourceThemeEngine.resolvePalette(
            preset = themePreset,
            isDark = dark,
            style = uiStyle,
            eyeCareWarmth = eyeCareWarmth,
        )
    }
    val colors = remember(openSpec) { SolOpenSourceThemeEngine.toSolColors(openSpec) }
    val materialColors = remember(colors, openSpec) { solMaterialScheme(colors, openSpec.onAccentContainer) }
    // Preserve LocalLayoutDirection supplied by ProvideSolI18n (or platform config) so RTL languages mirror properly.
    CompositionLocalProvider(
        LocalSolColors provides colors,
        LocalSolReduceMotion provides reduceMotion,
        LocalSolThemePreset provides themePreset,
        LocalSolUiStyle provides uiStyle,
    ) {
        MaterialTheme(colorScheme = materialColors) {
            CompositionLocalProvider(LocalContentColor provides colors.ink, content = content)
        }
    }
}

private fun solMaterialScheme(c: SolColors, onContainerColor: Color? = null): ColorScheme {
    val base = if (c.isDark) darkColorScheme() else lightColorScheme()
    val onContainer = onContainerColor ?: if (c.isDark) Color(0xFFD2E3FC) else Color(0xFF041E49)
    return base.copy(
        primary = c.accent,
        onPrimary = c.onAccent,
        primaryContainer = c.accentSoft,
        onPrimaryContainer = onContainer,
        secondary = c.accent,
        onSecondary = c.onAccent,
        secondaryContainer = c.accentSoft,
        onSecondaryContainer = onContainer,
        tertiary = c.accent,
        onTertiary = c.onAccent,
        tertiaryContainer = c.accentSoft,
        onTertiaryContainer = onContainer,
        background = c.bg,
        onBackground = c.ink,
        surface = c.surface,
        onSurface = c.ink,
        surfaceVariant = c.fill,
        onSurfaceVariant = c.ink2,
        surfaceContainerLowest = c.bg,
        surfaceContainerLow = c.surface,
        surfaceContainer = c.fill,
        surfaceContainerHigh = c.fill,
        surfaceContainerHighest = c.greySoft,
        surfaceTint = Color.Transparent,
        outline = c.edge,
        outlineVariant = c.hair,
        error = c.bad,
        onError = if (c.isDark) Color(0xFF0E1310) else Color.White,
    )
}

// ---------- Surfaces & Cards ----------

/** Crisp card surface: subtle light-mode ambient shadow + hairline edge; pure hairline edge in dark mode. */
fun Modifier.solCardSurface(colors: SolColors, shape: Shape = SolShapes.Card): Modifier =
    (if (colors.cardShadow.alpha > 0f) {
        shadow(
            elevation = 6.dp,
            shape = shape,
            clip = false,
            ambientColor = colors.cardShadow.copy(alpha = 0.40f),
            spotColor = colors.cardShadow.copy(alpha = 0.14f),
        )
    } else {
        this
    })
        .background(colors.surface, shape)
        .border(0.5.dp, colors.edge, shape)

/** Floating elevation shadow for composer bar, PiP window, and modals. */
fun Modifier.solFloatShadow(colors: SolColors, shape: Shape): Modifier =
    shadow(
        elevation = 14.dp,
        shape = shape,
        clip = false,
        ambientColor = colors.floatShadow.copy(alpha = if (colors.isDark) 0.42f else 0.24f),
        spotColor = colors.floatShadow.copy(alpha = if (colors.isDark) 0.48f else 0.28f),
    )

/** Standard elevated card clipped cleanly to its rounded corners. */
@Composable
fun SolCard(
    modifier: Modifier = Modifier,
    shape: Shape = SolShapes.Card,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .solCardSurface(SolTheme.colors, shape)
            .clip(shape),
        content = content,
    )
}

/** Grouped settings card with 12dp bottom rhythm. */
@Composable
fun SolGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    SolCard(modifier.padding(bottom = 12.dp), content = content)
}

@Composable
fun SolGroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier.padding(start = 4.dp, top = 8.dp, bottom = 6.dp),
        style = SolType.Label,
        color = SolTheme.colors.ink3,
    )
}

@Composable
fun SolHairline(start: Dp = 16.dp) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = start)
            .height(0.5.dp)
            .background(SolTheme.colors.hair),
    )
}

// ---------- Frosted Floating Glass ----------

val SolGlassBlurSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Stable
class SolGlassBackdrop internal constructor(internal val layer: GraphicsLayer) {
    internal var origin by mutableStateOf(Offset.Zero)
}

@Composable
fun rememberSolGlassBackdrop(): SolGlassBackdrop? {
    if (!SolGlassBlurSupported) return null
    val layer = rememberGraphicsLayer()
    return remember(layer) { SolGlassBackdrop(layer) }
}

fun Modifier.solGlassSource(backdrop: SolGlassBackdrop?): Modifier =
    if (backdrop == null) {
        this
    } else {
        onGloballyPositioned { backdrop.origin = it.positionInRoot() }
            .drawWithContent {
                backdrop.layer.record { this@drawWithContent.drawContent() }
                drawLayer(backdrop.layer)
            }
    }

private val SolGlassBlur = BlurEffect(28f, 28f, TileMode.Clamp)

/** Floating frosted glass composer bar shell. Falls back cleanly to opaque surface when no backdrop is supplied. */
@Composable
fun SolGlassBar(
    modifier: Modifier = Modifier,
    backdrop: SolGlassBackdrop? = null,
    shape: Shape = SolShapes.Pill,
    content: @Composable RowScope.() -> Unit,
) {
    val c = SolTheme.colors
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier
            .solFloatShadow(c, shape)
            .clip(shape)
            .then(if (backdrop != null) Modifier.onGloballyPositioned { origin = it.positionInRoot() } else Modifier),
    ) {
        if (backdrop != null) {
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        renderEffect = SolGlassBlur
                        clip = true
                    }
                    .drawBehind {
                        val d = backdrop.origin - origin
                        translate(d.x, d.y) { drawLayer(backdrop.layer) }
                    },
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .background(if (backdrop != null) c.glass else c.surface)
                .border(0.5.dp, c.glassEdge, shape)
                .heightIn(min = SolSize.Composer)
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

@Composable
fun SolGlassSurface(
    modifier: Modifier = Modifier,
    backdrop: SolGlassBackdrop? = null,
    shape: Shape = SolShapes.Pill,
    content: @Composable BoxScope.() -> Unit,
) {
    val c = SolTheme.colors
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier
            .solFloatShadow(c, shape)
            .clip(shape)
            .then(if (backdrop != null) Modifier.onGloballyPositioned { origin = it.positionInRoot() } else Modifier),
    ) {
        if (backdrop != null) {
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        renderEffect = SolGlassBlur
                        clip = true
                    }
                    .drawBehind {
                        val d = backdrop.origin - origin
                        translate(d.x, d.y) { drawLayer(backdrop.layer) }
                    },
            )
        }
        Box(
            Modifier
                .background(if (backdrop != null) c.glass else c.surface)
                .border(0.5.dp, c.glassEdge, shape),
            content = content,
        )
    }
}

// ---------- Vertical Step Timeline (SolStepLine) ----------

enum class SolStepState { Done, Current, Paused, Failed }

private fun SolStepState.color(c: SolColors): Color = when (this) {
    SolStepState.Done -> c.ink3
    SolStepState.Current -> c.accent
    SolStepState.Paused -> c.warnSolid
    SolStepState.Failed -> c.bad
}

private fun SolStepState.halo(c: SolColors): Color? = when (this) {
    SolStepState.Done -> null
    SolStepState.Current -> c.accentSoft
    SolStepState.Paused -> c.warnSoft
    SolStepState.Failed -> c.badSoft
}

private val StepGutterWidth = 20.dp

@Composable
fun SolStepItem(
    state: SolStepState,
    first: Boolean,
    last: Boolean,
    modifier: Modifier = Modifier,
    dotY: Dp = 11.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = SolTheme.colors
    Row(modifier.height(IntrinsicSize.Min)) {
        Box(
            Modifier
                .width(StepGutterWidth)
                .fillMaxHeight()
                .drawBehind {
                    val x = size.width / 2f
                    val y = dotY.toPx()
                    val top = if (first) y else 0f
                    val bottom = if (last) y else size.height
                    if (bottom > top) {
                        drawLine(c.hair, Offset(x, top), Offset(x, bottom), strokeWidth = 1.5.dp.toPx())
                    }
                    state.halo(c)?.let { drawCircle(it, 6.5.dp.toPx(), Offset(x, y)) }
                    drawCircle(state.color(c), 3.5.dp.toPx(), Offset(x, y))
                },
        )
        Column(
            Modifier
                .weight(1f)
                .padding(bottom = if (last) 2.dp else 6.dp),
            content = content,
        )
    }
}

/** Crisp vertical step timeline for live tool calls & execution logs. */
@Composable
fun SolStepLine(
    steps: List<Pair<SolStepState, String>>,
    modifier: Modifier = Modifier,
) {
    val c = SolTheme.colors
    Column(modifier.fillMaxWidth()) {
        steps.forEachIndexed { idx, (state, text) ->
            SolStepItem(
                state = state,
                first = idx == 0,
                last = idx == steps.lastIndex,
                dotY = 9.dp,
            ) {
                Text(
                    text = text,
                    style = SolType.Hint,
                    color = when (state) {
                        SolStepState.Current -> c.ink
                        SolStepState.Failed -> c.bad
                        SolStepState.Paused -> c.warn
                        SolStepState.Done -> c.ink2
                    },
                    fontWeight = if (state == SolStepState.Current) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---------- Non-Blocking Keyboard Dismiss Area ----------

private class SolKeyboardKeeper {
    val bounds = HashMap<Any, Rect>()
    val focused = HashSet<Any>()
    var area: LayoutCoordinates? = null
    fun contains(at: Offset): Boolean = bounds.values.any { it.contains(at) }
}

private val LocalSolKeyboardKeeper = staticCompositionLocalOf<SolKeyboardKeeper?> { null }

/**
 * Tapping or dragging anywhere outside registered [keepsKeyboard] input regions clears focus
 * and hides the IME cleanly without ever stealing touches from clickable controls, composer buttons,
 * or CJK IME candidate bars (uses [PointerEventPass.Final] + consumed check).
 */
@Composable
fun SolKeyboardDismissArea(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val parentKeeper = LocalSolKeyboardKeeper.current
    val keeper = remember(parentKeeper) { parentKeeper ?: SolKeyboardKeeper() }
    val ownsKeeper = parentKeeper == null
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val hostView = LocalView.current

    if (ownsKeeper) {
        DisposableEffect(keeper) {
            onDispose {
                keeper.area = null
                keeper.bounds.clear()
                keeper.focused.clear()
            }
        }
    }

    fun clearFocusAndHideIme() {
        val imm = hostView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val nativeFocused = hostView.rootView?.findFocus()
        val token = nativeFocused?.windowToken ?: hostView.windowToken
        imm?.hideSoftInputFromWindow(token, 0)
        focus.clearFocus(force = true)
        keyboard?.hide()
        if (nativeFocused is EditText) {
            // Pull focus onto non-editable hostView and keep isFocusableInTouchMode=true cleanly
            // without toggling isFocusable=false right after requestFocus() (which bounces focus back into sibling EditTexts!).
            if (hostView !is EditText) {
                hostView.isFocusable = true
                hostView.isFocusableInTouchMode = true
                hostView.requestFocus()
            } else {
                nativeFocused.clearFocus()
            }
            val afterFocused = hostView.rootView?.findFocus()
            if (afterFocused is EditText) {
                imm?.hideSoftInputFromWindow(afterFocused.windowToken, 0)
                afterFocused.clearFocus()
            }
        }
    }

    fun isInsideAnyEditableView(rootPoint: Offset, focused: View?): Boolean {
        if (focused is EditText && focused.isAttachedToWindow) {
            val rootLoc = IntArray(2)
            val viewLoc = IntArray(2)
            hostView.getLocationInWindow(rootLoc)
            focused.getLocationInWindow(viewLoc)
            val left = (viewLoc[0] - rootLoc[0]).toFloat()
            val top = (viewLoc[1] - rootLoc[1]).toFloat()
            val right = left + focused.width.toFloat()
            val bottom = top + focused.height.toFloat()
            if (rootPoint.x in left..right && rootPoint.y in top..bottom) return true
        }
        val rootView = hostView.rootView as? android.view.ViewGroup ?: return false
        val rootLoc = IntArray(2)
        hostView.getLocationInWindow(rootLoc)
        val viewLoc = IntArray(2)
        fun hitEditable(vg: android.view.ViewGroup): Boolean {
            for (i in 0 until vg.childCount) {
                val child = vg.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE) continue
                if (child is EditText && child.isAttachedToWindow) {
                    child.getLocationInWindow(viewLoc)
                    val left = (viewLoc[0] - rootLoc[0]).toFloat()
                    val top = (viewLoc[1] - rootLoc[1]).toFloat()
                    val right = left + child.width.toFloat()
                    val bottom = top + child.height.toFloat()
                    if (rootPoint.x in left..right && rootPoint.y in top..bottom) return true
                } else if (child is android.view.ViewGroup) {
                    if (hitEditable(child)) return true
                }
            }
            return false
        }
        return hitEditable(rootView)
    }

    Box(
        modifier
            .onGloballyPositioned { if (ownsKeeper && it.isAttached) keeper.area = it }
            .pointerInput(keeper, hostView, ownsKeeper) {
                if (!ownsKeeper) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                    val nativeFocused = hostView.rootView?.findFocus()
                    val hasActiveInput = keeper.focused.isNotEmpty() || nativeFocused is EditText
                    if (!hasActiveInput) return@awaitEachGesture
                    val at = keeper.area?.takeIf { it.isAttached }?.localToRoot(down.position) ?: return@awaitEachGesture
                    if (keeper.contains(at) || isInsideAnyEditableView(at, nativeFocused)) return@awaitEachGesture
                    var draggedFar = false
                    var consumedByChild = down.isConsumed
                    val slopThreshold = viewConfiguration.touchSlop * 1.6f
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Final)
                            .changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) consumedByChild = true
                        val delta = change.position - down.position
                        val absDx = kotlin.math.abs(delta.x)
                        val absDy = kotlin.math.abs(delta.y)
                        val dist = delta.getDistance()
                        if (dist > slopThreshold) {
                            draggedFar = true
                            // Dismiss ONLY on vertical scroll gestures (never kill IME when dragging pet, PiP, or horizontal code blocks!)
                            if (absDy > slopThreshold && absDy > absDx * 1.25f) {
                                clearFocusAndHideIme()
                                break
                            }
                            // Horizontal/free drag handled by child (pet/PiP/carousel) -> leave IME untouched
                            if (consumedByChild) {
                                break
                            }
                        }
                        if (!change.pressed) {
                            // Unconsumed tap on empty background clears keyboard; clickable buttons keep focus stable
                            if (!consumedByChild && !draggedFar) {
                                clearFocusAndHideIme()
                            }
                            break
                        }
                    }
                }
            },
    ) {
        if (ownsKeeper) {
            CompositionLocalProvider(LocalSolKeyboardKeeper provides keeper, content = content)
        } else {
            content()
        }
    }
}

/** Marks an input region (or entire composer bar) so taps inside do not dismiss the keyboard. */
@Composable
fun Modifier.keepsKeyboard(): Modifier {
    val keeper = LocalSolKeyboardKeeper.current ?: return this
    val key = remember { Any() }
    DisposableEffect(keeper, key) {
        onDispose {
            keeper.bounds.remove(key)
            keeper.focused.remove(key)
        }
    }
    return this
        .onGloballyPositioned { if (it.isAttached) keeper.bounds[key] = it.boundsInRoot() }
        .onFocusChanged { if (it.hasFocus) keeper.focused.add(key) else keeper.focused.remove(key) }
}

// ---------- Tactile Controls ----------

/** Sleek 44×26dp animated toggle switch. */
@Composable
fun SolSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = SolTheme.colors
    val reduce = SolTheme.reduceMotion
    val position by animateFloatAsState(if (checked) 1f else 0f, SolMotion.switch(reduce), label = "sol-switch")
    val track by animateColorAsState(if (checked) c.accent else c.greySoft, SolMotion.switch(reduce), label = "sol-switch-track")
    val thumb = c.thumb
    val ring = c.floatShadow.copy(alpha = 0.14f)
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier
            .then(
                if (onCheckedChange != null) {
                    Modifier
                        .minimumInteractiveComponentSize()
                        .toggleable(
                            value = checked,
                            enabled = enabled,
                            role = Role.Switch,
                            interactionSource = interaction,
                            indication = null,
                            onValueChange = onCheckedChange,
                        )
                } else {
                    Modifier
                },
            )
            .size(44.dp, 26.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .drawBehind {
                drawRoundRect(track, cornerRadius = CornerRadius(size.height / 2f))
                val r = 11.dp.toPx()
                val inset = 2.dp.toPx()
                val cx = inset + r + (size.width - 2f * (inset + r)) * position
                val center = Offset(cx, size.height / 2f)
                drawCircle(ring, r + 0.6.dp.toPx(), center.copy(y = center.y + 0.5.dp.toPx()))
                drawCircle(thumb, r, center)
            },
    )
}

/** Crisp Apple-grade segmented pill control. */
@Composable
fun SolSegmentedControl(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    tags: List<String>? = null,
) {
    val c = SolTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .background(c.fill, SolShapes.Tile)
            .padding(2.dp),
    ) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(32.dp)
                    .then(
                        if (on) {
                            Modifier
                                .then(
                                    if (c.cardShadow.alpha > 0f) {
                                        Modifier.shadow(1.5.dp, SolShapes.Tile, clip = false, ambientColor = c.cardShadow, spotColor = c.cardShadow)
                                    } else {
                                        Modifier
                                    },
                                )
                                .background(c.surface, SolShapes.Tile)
                        } else {
                            Modifier
                        },
                    )
                    .clip(SolShapes.Tile)
                    .selectable(selected = on, role = Role.Tab) { onSelect(i) }
                    .then(if (tags != null && i < tags.size) Modifier.testTag(tags[i]) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = SolType.Caption.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                    color = if (on) c.ink else c.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

enum class SolPillTone { Ok, Warn, Bad, Neutral, Accent, Violet }

@Composable
fun SolStatusPill(
    text: String,
    tone: SolPillTone = SolPillTone.Neutral,
    modifier: Modifier = Modifier,
) {
    val c = SolTheme.colors
    val (bg, fg) = when (tone) {
        SolPillTone.Ok -> c.okSoft to c.ok
        SolPillTone.Warn -> c.warnSoft to c.warn
        SolPillTone.Bad -> c.badSoft to c.bad
        SolPillTone.Accent -> c.accentSoft to c.accent
        SolPillTone.Violet -> c.violetSoft to c.violet
        SolPillTone.Neutral -> c.greySoft to c.ink2
    }
    Text(
        text = text,
        modifier = modifier
            .background(bg, SolShapes.Pill)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        style = SolType.Hint.copy(fontWeight = FontWeight.SemiBold),
        color = fg,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

enum class SolButtonKind { Primary, Secondary, Tonal, Danger, Ok, Text }

enum class SolButtonSize(
    val height: Dp,
    val shape: RoundedCornerShape,
    val text: TextStyle,
    val padding: Dp,
) {
    Large(SolSize.Button, SolShapes.Button, SolType.BodyStrong, 20.dp),
    Medium(42.dp, SolShapes.Chip, SolType.Caption.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), 14.dp),
    Small(34.dp, SolShapes.Tile, SolType.Hint.copy(fontWeight = FontWeight.SemiBold), 12.dp),
}

@Composable
fun SolButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: SolButtonKind = SolButtonKind.Primary,
    size: SolButtonSize = SolButtonSize.Medium,
    enabled: Boolean = true,
) {
    val c = SolTheme.colors
    val shape = size.shape
    val (bg, fg) = when (kind) {
        SolButtonKind.Primary -> c.accent to c.onAccent
        SolButtonKind.Ok -> c.ok to (if (c.isDark) Color(0xFF0E1310) else Color.White)
        SolButtonKind.Secondary -> c.surface to c.accent
        SolButtonKind.Tonal -> c.fill to c.ink
        SolButtonKind.Danger -> c.badSoft to c.bad
        SolButtonKind.Text -> Color.Transparent to c.accent
    }
    Box(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .then(if (kind == SolButtonKind.Secondary) Modifier.solCardSurface(c, shape) else Modifier.background(bg, shape))
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .height(size.height)
            .padding(horizontal = size.padding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = size.text,
            color = fg,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------- Crisp Minimalist Vector Icons (24dp viewport, 1.7f stroke) ----------

object SolIcons {
    private fun stroke(name: String, vararg paths: String, width: Float = SolSize.IconStroke): ImageVector =
        ImageVector.Builder(name, SolSize.Icon, SolSize.Icon, 24f, 24f).apply {
            paths.forEach {
                addPath(
                    addPathNodes(it),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = width,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()

    val Menu = stroke("sol-menu", "M4 7 h16 M4 12 h16 M4 17 h10")
    val New = stroke("sol-new", "M12 20 h8", "M16.5 3.5 a2.1 2.1 0 0 1 3 3 L7 19 l-4 1 l1 -4 z")
    val Plus = stroke("sol-plus", "M12 5 v14 M5 12 h14", width = 2f)
    val Back = stroke("sol-back", "M15 5 l-7 7 l7 7", width = 2f)
    val Chevron = stroke("sol-chevron", "M9 6 l6 6 l-6 6", width = 2f)
    val Up = stroke("sol-up", "M12 19 V5 M6 11 l6 -6 l6 6", width = 2.2f)
    val Close = stroke("sol-close", "M6 6 l12 12 M18 6 L6 18", width = 2f)
    val Check = stroke("sol-check", "M5 12.5 l4.5 4.5 L19 7.5", width = 2.2f)
    val Refresh = stroke("sol-refresh", "M19.5 12 a7.5 7.5 0 1 1 -2.2 -5.3", "M19.5 4.5 v4 h-4")
    val Trash = stroke("sol-trash", "M4 7 h16 M9 7 V4.5 h6 V7", "M6.5 7 l1 13 h9 l1 -13")
    val Mic = stroke("sol-mic", "M9 6 a3 3 0 0 1 6 0 v5 a3 3 0 0 1 -6 0 z", "M5 11 a7 7 0 0 0 14 0", "M12 18 v3")
    val Eye = stroke("sol-eye", "M2.5 12 s3.5 -6.5 9.5 -6.5 s9.5 6.5 9.5 6.5 s-3.5 6.5 -9.5 6.5 S2.5 12 2.5 12 z", "M9.5 12 a2.5 2.5 0 1 0 5 0 a2.5 2.5 0 1 0 -5 0")
    val EyeOff = stroke("sol-eye-off", "M3 3 l18 18", "M10.6 10.6 a2.5 2.5 0 0 0 3.4 3.4", "M9.9 5.2 A9.5 9.5 0 0 1 21.5 12 s-1.3 2.5 -3.7 4.4", "M6.5 6.8 C4 8.6 2.5 12 2.5 12 s3.5 6.5 9.5 6.5 c1.5 0 2.9 -.3 4.1 -.9")
    val PopOut = stroke("sol-pop-out", "M14 4 h6 v6", "M10 14 L20 4", "M18 13 v5 a2 2 0 0 1 -2 2 H6 a2 2 0 0 1 -2 -2 V8 a2 2 0 0 1 2 -2 h5")
    val Sound = stroke("sol-sound", "M11 5 L6 9 H3 v6 h3 l5 4 V5 z", "M15.5 8.5 a5 5 0 0 1 0 7", "M18.5 6 a8.5 8.5 0 0 1 0 12")
    val Mute = stroke("sol-mute", "M11 5 L6 9 H3 v6 h3 l5 4 V5 z", "M22 9 l-6 6 M16 9 l6 6")
    val Chat = stroke("sol-chat", "M21 12 a8 8 0 0 1 -11.6 7.1 L4 20 l1 -4.6 A8 8 0 1 1 21 12 z")
    val Spark = stroke(
        "sol-spark",
        "M12 3 l1.9 5.6 L19.5 10.5 L13.9 12.4 L12 18 l-1.9 -5.6 L4.5 10.5 l5.6 -1.9 z",
        "M19 17 l0.7 2 l2 0.7 l-2 0.7 L19 22.4 l-0.7 -2 l-2 -0.7 l2 -0.7 z",
    )
    val Brain = stroke(
        "sol-brain",
        "M12 4.5 a4 4 0 0 0 -7 2.5 a3.5 3.5 0 0 0 -1 6.5 a3.5 3.5 0 0 0 2 5.5 a3.5 3.5 0 0 0 6 -1.5 V4.5 z",
        "M12 4.5 a4 4 0 0 1 7 2.5 a3.5 3.5 0 0 1 1 6.5 a3.5 3.5 0 0 1 -2 5.5 a3.5 3.5 0 0 1 -6 -1.5 V4.5 z",
    )
    val Phone = stroke(
        "sol-phone",
        "M7.5 3 h9 a2 2 0 0 1 2 2 v14 a2 2 0 0 1 -2 2 h-9 a2 2 0 0 1 -2 -2 V5 a2 2 0 0 1 2 -2 z",
        "M10.5 17.5 h3",
    )
    val Shield = stroke("sol-shield", "M12 3 l7 3 v5.5 c0 4.5 -3 7.8 -7 9.5 c-4 -1.7 -7 -5 -7 -9.5 V6 l7 -3 z")
    val Copy = stroke("sol-copy", "M9 9 h10 v10 H9 z", "M5 15 H4 a1 1 0 0 1 -1 -1 V4 a1 1 0 0 1 1 -1 h10 a1 1 0 0 1 1 1 v1")
    val Memory = stroke("sol-memory", "M4 6 h16 M4 12 h16 M4 18 h10")
}
