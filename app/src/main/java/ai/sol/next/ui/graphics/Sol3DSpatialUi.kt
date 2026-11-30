/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.ui.graphics

import ai.sol.next.ui.theme.SolTheme
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.hypot

/**
 * **Sol Next Unified Spatial 3D Liquid-Glass UI System**
 *
 * Tactile Apple VisionOS + macOS Tahoe depth primitives engineered for 120Hz Android displays:
 * - Zero idle GPU cost (reactive pointer-driven springs + static specular brushes).
 * - Automatic light/dark Fresnel rim lighting with top-left light-catching highlights and cool bottom-right bounce.
 * - Full respect for [SolTheme.reduceMotion].
 */

/**
 * Shared Fresnel diagonal specular rim brush:
 * Bright pearl-white catch at top-left -> calm translucent sides -> delicate cool bounce at bottom-right.
 */
fun sol3DFresnelRimBrush(
    isDark: Boolean,
    borderColor: Color,
    accentTint: Color = Color.Unspecified,
    emphasized: Boolean = false,
): Brush {
    val topLeft = when {
        emphasized && accentTint != Color.Unspecified ->
            Color.White.copy(alpha = if (isDark) 0.56f else 0.96f)
        isDark -> Color.White.copy(alpha = 0.28f)
        else -> Color.White.copy(alpha = 0.92f)
    }
    val upperMid = when {
        emphasized && accentTint != Color.Unspecified ->
            accentTint.copy(alpha = if (isDark) 0.42f else 0.34f)
        isDark -> borderColor.copy(alpha = 0.44f)
        else -> borderColor.copy(alpha = 0.58f)
    }
    val sideFade = borderColor.copy(alpha = if (isDark) 0.14f else 0.24f)
    val bottomRightBounce = when {
        accentTint != Color.Unspecified ->
            accentTint.copy(alpha = if (isDark) 0.34f else 0.28f)
        isDark -> Color(0xFF9AC5FF).copy(alpha = 0.16f)
        else -> Color(0xFF8AA8D6).copy(alpha = 0.26f)
    }
    return Brush.linearGradient(
        0.00f to topLeft,
        0.30f to upperMid,
        0.68f to sideFade,
        1.00f to bottomRightBounce,
    )
}

/**
 * Subtle physical 3D perspective micro-tilt reacting to the exact finger contact position on a surface.
 *
 * Observes pointer events in [PointerEventPass.Initial] without consuming changes, so child clicks,
 * switches, ripples, and parent vertical scrolling remain 100% uninterrupted. Automatically clears
 * tilt if the pointer moves into a scroll drag.
 */
@Composable
fun Modifier.sol3DTouchTilt(
    maxTiltDeg: Float = 7f,
    pressedScale: Float = 0.975f,
    enabled: Boolean = true,
): Modifier {
    val reduceMotion = SolTheme.reduceMotion
    if (!enabled || reduceMotion) return this

    var targetRotX by remember { mutableFloatStateOf(0f) }
    var targetRotY by remember { mutableFloatStateOf(0f) }
    var pressed by remember { mutableStateOf(false) }

    val tiltSpec = remember {
        spring<Float>(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow)
    }
    val scaleSpec = remember {
        spring<Float>(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium)
    }

    val rotX by animateFloatAsState(
        targetValue = if (pressed) targetRotX else 0f,
        animationSpec = tiltSpec,
        label = "sol3d_rot_x",
    )
    val rotY by animateFloatAsState(
        targetValue = if (pressed) targetRotY else 0f,
        animationSpec = tiltSpec,
        label = "sol3d_rot_y",
    )
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = scaleSpec,
        label = "sol3d_scale",
    )

    return this
        .pointerInput(enabled, maxTiltDeg) {
            awaitPointerEventScope {
                var downOrigin = Offset.Zero
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val active = event.changes.firstOrNull { it.pressed }
                    if (active != null) {
                        val pos = active.position
                        if (!pressed) {
                            downOrigin = pos
                        }
                        val dragDist = hypot(pos.x - downOrigin.x, pos.y - downOrigin.y)
                        val w = size.width.coerceAtLeast(1).toFloat()
                        val h = size.height.coerceAtLeast(1).toFloat()
                        val inside = pos.x in -12f..(w + 12f) && pos.y in -12f..(h + 12f)
                        if (dragDist > 26f || !inside) {
                            pressed = false
                            targetRotX = 0f
                            targetRotY = 0f
                        } else {
                            val nx = ((pos.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                            val ny = ((pos.y / h) * 2f - 1f).coerceIn(-1f, 1f)
                            // Pressing top edge tilts top inward (+rotX); pressing right edge tilts right inward (+rotY)
                            targetRotX = -ny * maxTiltDeg
                            targetRotY = nx * maxTiltDeg
                            pressed = true
                        }
                    } else if (pressed) {
                        pressed = false
                        targetRotX = 0f
                        targetRotY = 0f
                    }
                }
            }
        }
        .graphicsLayer {
            cameraDistance = 14f * density
            rotationX = rotX
            rotationY = rotY
            scaleX = scale
            scaleY = scale
        }
}

/**
 * Multi-layered VisionOS Spatial 3D Liquid-Glass card container:
 * 1. Soft directional ambient & contact elevation shadow.
 * 2. Luminous translucent glass fill with gentle vertical luminance depth.
 * 3. Top-left overhead inner specular sheen wash.
 * 4. 1.dp Fresnel top-left-to-bottom-right light-catching rim gradient.
 */
@Composable
fun Sol3DSpatialCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    containerColor: Color = SolTheme.colors.surface,
    borderColor: Color = SolTheme.colors.edge,
    isDark: Boolean = SolTheme.colors.isDark,
    accentTint: Color = Color.Unspecified,
    elevation: Dp = if (isDark) 6.dp else 9.dp,
    surfaceAlpha: Float = if (isDark) 0.88f else 0.94f,
    interactiveTilt: Boolean = false,
    maxTiltDeg: Float = 5.5f,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val baseFill = containerColor.copy(alpha = surfaceAlpha.coerceIn(0.35f, 1f))
    val ambientShadowColor = remember(isDark, accentTint) {
        when {
            isDark -> Color(0x99000000)
            accentTint != Color.Unspecified -> accentTint.copy(alpha = 0.16f)
            else -> Color(0x1D0F1E3A)
        }
    }
    val spotShadowColor = remember(isDark, accentTint) {
        when {
            isDark -> Color(0xCC000000)
            accentTint != Color.Unspecified -> accentTint.copy(alpha = 0.20f)
            else -> Color(0x260F1E3A)
        }
    }
    val rimBrush = remember(isDark, borderColor, accentTint) {
        sol3DFresnelRimBrush(
            isDark = isDark,
            borderColor = borderColor,
            accentTint = accentTint,
            emphasized = accentTint != Color.Unspecified,
        )
    }
    val innerSheenBrush = remember(isDark, accentTint) {
        val topHighlight = when {
            accentTint != Color.Unspecified ->
                accentTint.copy(alpha = if (isDark) 0.14f else 0.08f)
            isDark -> Color.White.copy(alpha = 0.065f)
            else -> Color.White.copy(alpha = 0.56f)
        }
        val midWash = if (isDark) Color.White.copy(alpha = 0.015f) else Color.White.copy(alpha = 0.14f)
        Brush.verticalGradient(
            0.0f to topHighlight,
            0.34f to midWash,
            1.0f to Color.Transparent,
        )
    }
    val topSpecHighlight = if (isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.72f)

    val spatialModifier = modifier
        .then(
            if (interactiveTilt) {
                Modifier.sol3DTouchTilt(maxTiltDeg = maxTiltDeg, pressedScale = 0.982f, enabled = true)
            } else {
                Modifier
            },
        )
        .shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = ambientShadowColor,
            spotColor = spotShadowColor,
            clip = false,
        )

    val innerGlassModifier = Modifier
        .background(innerSheenBrush)
        .drawBehind {
            // Subtle top-left overhead refraction arc right beneath the Fresnel bevel
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(topSpecHighlight, Color.Transparent),
                    center = Offset(size.width * 0.18f, 0f),
                    radius = (size.width * 0.52f).coerceAtLeast(1f),
                ),
                size = size.copy(height = (size.height * 0.36f).coerceAtMost(48.dp.toPx())),
            )
        }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = baseFill,
            border = BorderStroke(1.dp, rimBrush),
            modifier = spatialModifier,
        ) {
            Box(
                modifier = innerGlassModifier,
                propagateMinConstraints = true,
            ) {
                Column(
                    modifier = Modifier.padding(contentPadding),
                    content = content,
                )
            }
        }
    } else {
        Box(
            modifier = spatialModifier
                .clip(shape)
                .background(baseFill)
                .then(innerGlassModifier)
                .border(BorderStroke(1.dp, rimBrush), shape),
            propagateMinConstraints = true,
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    }
}

/**
 * Tactile 3D frosted-glass icon medallion with soft directional drop shadow,
 * subtle inner dome highlight, and hairline Fresnel bevel rim.
 */
@Composable
fun Sol3DSculptedIconBadge(
    size: Dp = 38.dp,
    tint: Color = SolTheme.colors.accent,
    isDark: Boolean = SolTheme.colors.isDark,
    cornerRadius: Dp = 12.dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val fillBrush = remember(tint, isDark) {
        if (isDark) {
            Brush.linearGradient(
                0.0f to tint.copy(alpha = 0.28f),
                0.55f to tint.copy(alpha = 0.14f),
                1.0f to Color(0xFF1A202E).copy(alpha = 0.90f),
            )
        } else {
            Brush.linearGradient(
                0.0f to Color.White.copy(alpha = 0.96f),
                0.48f to tint.copy(alpha = 0.13f),
                1.0f to tint.copy(alpha = 0.20f),
            )
        }
    }
    val rimBrush = remember(tint, isDark) {
        Brush.linearGradient(
            0.0f to Color.White.copy(alpha = if (isDark) 0.36f else 0.95f),
            0.45f to tint.copy(alpha = if (isDark) 0.24f else 0.18f),
            1.0f to tint.copy(alpha = if (isDark) 0.34f else 0.32f),
        )
    }
    val shadowColor = remember(tint, isDark) {
        if (isDark) Color(0x88000000) else tint.copy(alpha = 0.26f)
    }
    val domeGlowColor = if (isDark) Color.White.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.78f)

    Box(
        modifier = modifier
            .size(size)
            .shadow(
                elevation = if (isDark) 4.dp else 5.dp,
                shape = shape,
                ambientColor = shadowColor,
                spotColor = shadowColor,
                clip = false,
            )
            .clip(shape)
            .background(fillBrush)
            .drawBehind {
                // Inner 3D frosted dome top-left specular highlight
                val domeRadius = (this.size.minDimension * 0.62f).coerceAtLeast(1f)
                val domeCenter = Offset(this.size.width * 0.30f, this.size.height * 0.22f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(domeGlowColor, Color.Transparent),
                        center = domeCenter,
                        radius = domeRadius,
                    ),
                    radius = domeRadius,
                    center = domeCenter,
                )
            }
            .border(BorderStroke(0.9.dp, rimBrush), shape),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Recessed or extruded 3D VisionOS floating capsule for primary CTAs, download actions,
 * and active segmented indicators with overhead specular gloss.
 */
@Composable
fun Sol3DFloatingPill(
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    containerColor: Color = SolTheme.colors.accent,
    contentColor: Color = SolTheme.colors.onAccent,
    isDark: Boolean = SolTheme.colors.isDark,
    extruded: Boolean = true,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Center,
    content: @Composable RowScope.() -> Unit,
) {
    val effectiveContainer = if (enabled) containerColor else containerColor.copy(alpha = 0.48f)
    val effectiveContent = if (enabled) contentColor else contentColor.copy(alpha = 0.68f)

    val pillRim = remember(extruded, isDark, effectiveContainer) {
        if (extruded) {
            Brush.linearGradient(
                0.0f to Color.White.copy(alpha = if (isDark) 0.42f else 0.72f),
                0.45f to Color.White.copy(alpha = if (isDark) 0.12f else 0.22f),
                1.0f to Color.Black.copy(alpha = if (isDark) 0.35f else 0.14f),
            )
        } else {
            // Recessed glass rim: delicate shadow top-left, soft catch bottom-right
            Brush.linearGradient(
                0.0f to Color.Black.copy(alpha = if (isDark) 0.32f else 0.10f),
                0.5f to Color.Transparent,
                1.0f to Color.White.copy(alpha = if (isDark) 0.22f else 0.72f),
            )
        }
    }
    val glossOverlay = remember(extruded, isDark) {
        if (extruded) {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = if (isDark) 0.20f else 0.26f),
                0.48f to Color.White.copy(alpha = 0.03f),
                1.0f to Color.Black.copy(alpha = if (isDark) 0.12f else 0.05f),
            )
        } else {
            Brush.verticalGradient(
                0.0f to Color.Black.copy(alpha = if (isDark) 0.14f else 0.035f),
                0.55f to Color.Transparent,
                1.0f to Color.White.copy(alpha = if (isDark) 0.04f else 0.22f),
            )
        }
    }
    val shadowColor = remember(effectiveContainer, isDark) {
        if (isDark) Color(0x99000000) else effectiveContainer.copy(alpha = 0.36f)
    }

    val pillMod = modifier
        .then(
            if (onClick != null && enabled && extruded) {
                Modifier.sol3DTouchTilt(maxTiltDeg = 4.5f, pressedScale = 0.972f, enabled = true)
            } else {
                Modifier
            },
        )
        .then(
            if (extruded) {
                Modifier.shadow(
                    elevation = if (enabled) (if (isDark) 6.dp else 8.dp) else 2.dp,
                    shape = CircleShape,
                    ambientColor = shadowColor,
                    spotColor = shadowColor,
                    clip = false,
                )
            } else {
                Modifier
            },
        )

    if (onClick != null) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = CircleShape,
            color = effectiveContainer,
            contentColor = effectiveContent,
            border = BorderStroke(0.9.dp, pillRim),
            modifier = pillMod,
        ) {
            Box(
                modifier = Modifier.background(glossOverlay),
                contentAlignment = Alignment.Center,
            ) {
                CompositionLocalProvider(LocalContentColor provides effectiveContent) {
                    Row(
                        modifier = Modifier.padding(contentPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = horizontalArrangement,
                        content = content,
                    )
                }
            }
        }
    } else {
        Box(
            modifier = pillMod
                .clip(CircleShape)
                .background(effectiveContainer)
                .background(glossOverlay)
                .border(BorderStroke(0.9.dp, pillRim), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalContentColor provides effectiveContent) {
                Row(
                    modifier = Modifier.padding(contentPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = horizontalArrangement,
                    content = content,
                )
            }
        }
    }
}

/**
 * Recessed VisionOS glass segmented track for 2–3 tab switchers (Login tabs, Model Studio tabs, etc.).
 */
@Composable
fun Sol3DSegmentedTrack(
    isDark: Boolean,
    trackColor: Color,
    borderColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val rim = remember(isDark, borderColor) {
        Brush.linearGradient(
            0.0f to Color.Black.copy(alpha = if (isDark) 0.30f else 0.08f),
            0.5f to borderColor.copy(alpha = 0.25f),
            1.0f to Color.White.copy(alpha = if (isDark) 0.18f else 0.72f),
        )
    }
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(trackColor.copy(alpha = if (isDark) 0.85f else 0.92f))
            .border(BorderStroke(0.8.dp, rim), CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}
