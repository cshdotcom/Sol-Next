/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Android 13+ AGSL Real-Time GPU Shader Engine)
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.ui.graphics

import ai.sol.next.ui.theme.SolTheme
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Runtime hardware capability probes for Sol Next's AGSL GPU shader pipeline.
 */
object SolGpuShaderCapabilities {
    /** True on Android 13 (API 33 / TIRAMISU) and newer where `RuntimeShader` AGSL is available. */
    val isAgslSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
}

// =================================================================================================
// AGSL Fragment Shaders (SkSL / Android 13+ GPU Execution)
// =================================================================================================

/**
 * Flowing optical caustic dispersion & domain-warped liquid aurora fragment shader.
 * Adapts optical intensity automatically to light vs dark `uSurface` luminance so foreground
 * typography and controls remain crisp and high-contrast across all 12 Sol Next themes.
 */
private const val LIQUID_AURA_AGSL = """
uniform float2 uResolution;
uniform float uTime;
uniform float uEnergy;
uniform float3 uPrimary;
uniform float3 uSecondary;
uniform float3 uSurface;

float solWave(float2 p, float t) {
    return sin(p.x * 2.1 + t * 0.72) * cos(p.y * 1.85 - t * 0.54)
         + 0.5 * sin((p.x + p.y) * 3.05 - t * 0.88)
         + 0.25 * cos((p.x - p.y) * 4.2 + t * 1.12);
}

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0, 1.0));
    float minDim = max(min(res.x, res.y), 1.0);
    float2 uv = (fragCoord - 0.5 * res) / minDim;
    float2 normUv = fragCoord / res;

    float e = clamp(uEnergy, 0.0, 1.0);
    float t = uTime * (0.42 + 0.36 * e);

    float2 q = float2(
        solWave(uv * 1.32 + float2(0.38, -0.22), t),
        solWave(uv * 1.32 + float2(-0.68, 0.48), t * 0.84 + 1.7)
    );
    float2 r = float2(
        solWave(uv * 1.62 + 0.52 * q + float2(1.08, 0.32), t * 0.70),
        solWave(uv * 1.62 + 0.52 * q + float2(-0.42, -1.16), t * 0.62 + 2.35)
    );

    float field = 0.5 + 0.28 * solWave(uv * 1.42 + 0.62 * r, t * 0.58);
    float caustic = exp(-abs(r.x - r.y) * (2.65 - 0.62 * e));
    float radial = exp(-dot(uv, uv) * (1.28 - 0.36 * e));

    // Top-left catching specular optical sheen (safe ascending smoothstep bounds)
    float topFalloff = 1.0 - smoothstep(0.0, 0.85, normUv.y);
    float leftBias = 1.0 - smoothstep(0.0, 1.0, normUv.x);
    float topSheen = topFalloff * (0.62 + 0.38 * leftBias);
    float sheenArc = exp(-abs(normUv.y - 0.16 - 0.055 * q.x) * 9.5) * topSheen;

    float3 aurora = mix(uPrimary, uSecondary, clamp(field, 0.0, 1.0));
    float3 specColor = mix(aurora, float3(1.0, 1.0, 1.0), 0.46);

    float surfLum = dot(uSurface, float3(0.2126, 0.7152, 0.0722));
    float isLight = step(0.5, surfLum);

    float darkMix = clamp((0.20 + 0.28 * e) * radial + (0.14 + 0.18 * e) * caustic, 0.0, 0.74);
    float lightMix = clamp((0.10 + 0.14 * e) * radial + (0.07 + 0.09 * e) * caustic, 0.0, 0.34);
    float blendAmt = mix(darkMix, lightMix, isLight);

    float3 col = mix(uSurface, aurora, blendAmt);
    float specBoost = mix(0.16 + 0.16 * e, 0.09 + 0.08 * e, isLight);
    col += specColor * (caustic * specBoost * 0.55 + sheenArc * specBoost * 0.45);
    col = clamp(col, 0.0, 1.0);

    return half4(col.r, col.g, col.b, 1.0);
}
"""

/**
 * Real-time GPU harmonic ripple & plasma resonance fragment shader modulated directly
 * by live audio FFT band energies (`uBass`, `uMid`, `uHigh` in `0.0..1.0`).
 */
private const val AUDIO_HARMONIC_AGSL = """
uniform float2 uResolution;
uniform float uTime;
uniform float uBass;
uniform float uMid;
uniform float uHigh;
uniform float3 uAccent;
uniform float3 uSecondary;
uniform float3 uSurface;

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0, 1.0));
    float minDim = max(min(res.x, res.y), 1.0);
    float2 uv = (fragCoord - 0.5 * res) / minDim;
    float2 nUv = fragCoord / res;

    float bass = clamp(uBass, 0.0, 1.0);
    float mid = clamp(uMid, 0.0, 1.0);
    float high = clamp(uHigh, 0.0, 1.0);
    float t = uTime;

    float r = length(uv);
    float safeX = abs(uv.x) < 0.0001 ? 0.0001 : uv.x;
    float angle = atan(uv.y, safeX);

    // 1. Bass-driven radial harmonic pressure rings & subwoofer pulse
    float ripplePhase = r * (10.5 - 2.4 * bass) - t * (2.1 + 1.8 * bass) + 0.24 * sin(angle * 3.0 + t * 0.85);
    float ripple = 0.5 + 0.5 * sin(ripplePhase);
    float bassRing = exp(-abs(r - (0.22 + 0.19 * bass)) * 7.5) * (0.32 + 0.68 * bass);
    float bassField = exp(-r * (2.6 - 0.85 * bass)) * (0.20 + 0.55 * bass) + bassRing * (0.45 + 0.55 * ripple);

    // 2. Mid-driven dual plasma standing-wave harmonic ribbons
    float x = (nUv.x - 0.5) * 6.283185;
    float y = (nUv.y - 0.5) * 2.0;
    float wave1 = (0.12 + 0.34 * mid) * sin(x * 1.4 + t * 1.85 + 0.42 * sin(x * 0.72 - t * 1.05));
    float wave2 = (0.09 + 0.28 * mid) * cos(x * 2.1 - t * 1.50 + 0.34 * cos(x * 1.25 + t * 0.78));
    float ribbon1 = exp(-abs(y - wave1) * (8.5 - 2.1 * mid));
    float ribbon2 = exp(-abs(y - wave2) * (9.8 - 2.3 * mid));
    float midPlasma = (ribbon1 * 0.65 + ribbon2 * 0.55) * (0.24 + 0.76 * mid);

    // 3. High-frequency crystalline overtone shimmer along wave crests
    float overtone = sin(x * 5.2 + t * 3.2) * cos(y * 7.2 - t * 2.5);
    float crest = exp(-abs(y - 0.5 * (wave1 + wave2)) * 13.5);
    float highSparkle = max(overtone, 0.0) * crest * (0.14 + 0.86 * high);

    float colorMix = clamp(0.5 + 0.5 * sin(x * 0.65 - t * 0.68 + r * 2.15), 0.0, 1.0);
    float3 harmonicCol = mix(uAccent, uSecondary, colorMix);
    float3 crestCol = mix(harmonicCol, float3(1.0, 1.0, 1.0), 0.54);

    float surfLum = dot(uSurface, float3(0.2126, 0.7152, 0.0722));
    float isLight = step(0.5, surfLum);

    float intensity = clamp(bassField * 0.66 + midPlasma * 0.78, 0.0, 1.0);
    float blendAmt = mix(intensity * 0.74, intensity * 0.38, isLight);

    float3 col = mix(uSurface, harmonicCol, blendAmt);
    float crestBoost = mix(0.50, 0.22, isLight);
    col += crestCol * (highSparkle * crestBoost + (ribbon1 * ribbon2) * (0.18 + 0.28 * mid) * crestBoost);
    col = clamp(col, 0.0, 1.0);

    return half4(col.r, col.g, col.b, 1.0);
}
"""

// =================================================================================================
// Frame Clock & Safe RuntimeShader Factory
// =================================================================================================

/**
 * Zero-recomposition 60/120Hz monotonic shader clock returning a `State<Float>` read strictly inside
 * the draw phase. Freezes at `0f` with zero frame wakeups when [reduceMotion] is enabled.
 */
@Composable
private fun rememberShaderTimeSeconds(reduceMotion: Boolean): State<Float> {
    val timeState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            timeState.floatValue = 0f
            return@LaunchedEffect
        }
        var firstNanos = -1L
        while (true) {
            withFrameNanos { frameNanos ->
                if (firstNanos < 0L) firstNanos = frameNanos
                // Wrap cleanly at 3600s in Double to maintain crisp float32 trig precision indefinitely.
                timeState.floatValue = (((frameNanos - firstNanos) / 1_000_000_000.0) % 3600.0).toFloat()
            }
        }
    }
    return timeState
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun compileRuntimeShaderSafely(agslSource: String): RuntimeShader? =
    runCatching { RuntimeShader(agslSource) }.getOrNull()

private fun Color.relativeLum(): Float =
    0.2126f * red + 0.7152f * green + 0.0722f * blue

// =================================================================================================
// 1. SolLiquidAuraBackdrop — Domain-Warped Optical Caustic Aurora Shader
// =================================================================================================

/**
 * Real-time GPU procedural liquid-aurora & optical caustic backdrop powered by Android 13+ AGSL
 * `RuntimeShader` + `ShaderBrush`, with a silk-smooth Compose `Brush.radialGradient` fallback on
 * API 29–32 or software emulator GPUs. Strictly freezes `uTime = 0f` when [SolTheme.reduceMotion]
 * is active.
 */
@Composable
fun SolLiquidAuraBackdrop(
    primary: Color,
    secondary: Color,
    surface: Color,
    energy: Float = 0.65f,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = SolTheme.reduceMotion
    val clampedEnergy = energy.coerceIn(0f, 1f)
    val smoothEnergy by animateFloatAsState(
        targetValue = clampedEnergy,
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = 360),
        label = "sol_liquid_aura_energy",
    )
    val timeState = rememberShaderTimeSeconds(reduceMotion = reduceMotion)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        AgslLiquidAuraCanvas(
            primary = primary,
            secondary = secondary,
            surface = surface,
            energy = smoothEnergy,
            timeState = timeState,
            modifier = modifier,
        )
    } else {
        FallbackLiquidAuraCanvas(
            primary = primary,
            secondary = secondary,
            surface = surface,
            energy = smoothEnergy,
            timeState = timeState,
            modifier = modifier,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun AgslLiquidAuraCanvas(
    primary: Color,
    secondary: Color,
    surface: Color,
    energy: Float,
    timeState: State<Float>,
    modifier: Modifier,
) {
    val runtimeShader = remember { compileRuntimeShaderSafely(LIQUID_AURA_AGSL) }
    var shaderFailed by remember { mutableStateOf(runtimeShader == null) }

    if (runtimeShader == null || shaderFailed) {
        FallbackLiquidAuraCanvas(
            primary = primary,
            secondary = secondary,
            surface = surface,
            energy = energy,
            timeState = timeState,
            modifier = modifier,
        )
        return
    }

    Canvas(modifier = modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        val t = timeState.value
        val ok = runCatching {
            runtimeShader.setFloatUniform("uResolution", size.width, size.height)
            runtimeShader.setFloatUniform("uTime", t)
            runtimeShader.setFloatUniform("uEnergy", energy)
            runtimeShader.setFloatUniform("uPrimary", primary.red, primary.green, primary.blue)
            runtimeShader.setFloatUniform("uSecondary", secondary.red, secondary.green, secondary.blue)
            runtimeShader.setFloatUniform("uSurface", surface.red, surface.green, surface.blue)
            drawRect(brush = ShaderBrush(runtimeShader))
            true
        }.getOrDefault(false)

        if (!ok) {
            shaderFailed = true
            drawLiquidAuraFallback(primary, secondary, surface, energy, t)
        }
    }
}

@Composable
private fun FallbackLiquidAuraCanvas(
    primary: Color,
    secondary: Color,
    surface: Color,
    energy: Float,
    timeState: State<Float>,
    modifier: Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        drawLiquidAuraFallback(primary, secondary, surface, energy, timeState.value)
    }
}

private fun DrawScope.drawLiquidAuraFallback(
    primary: Color,
    secondary: Color,
    surface: Color,
    energy: Float,
    timeSec: Float,
) {
    val w = size.width
    val h = size.height
    val maxDim = max(w, h).coerceAtLeast(1f)
    val isLight = surface.relativeLum() >= 0.5f
    val speed = 0.45f + 0.35f * energy
    val p = timeSec * speed

    drawRect(color = surface)

    // Primary drifting optical lobe
    val c1 = Offset(
        x = w * (0.28f + 0.18f * cos(p * 0.72f)),
        y = h * (0.30f + 0.16f * sin(p * 0.58f)),
    )
    val alpha1 = if (isLight) 0.14f + 0.12f * energy else 0.28f + 0.26f * energy
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(primary.copy(alpha = alpha1), Color.Transparent),
            center = c1,
            radius = maxDim * (0.72f + 0.18f * energy),
        ),
    )

    // Secondary counter-drifting aurora lobe
    val c2 = Offset(
        x = w * (0.74f + 0.16f * sin(p * 0.64f + 1.2f)),
        y = h * (0.68f + 0.16f * cos(p * 0.52f + 0.7f)),
    )
    val alpha2 = if (isLight) 0.12f + 0.10f * energy else 0.22f + 0.24f * energy
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(secondary.copy(alpha = alpha2), Color.Transparent),
            center = c2,
            radius = maxDim * (0.68f + 0.16f * energy),
        ),
    )

    // Subtle top-left optical specular sheen
    val sheenAlpha = if (isLight) 0.22f + 0.10f * energy else 0.08f + 0.08f * energy
    drawRect(
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = sheenAlpha),
                Color.Transparent,
            ),
            start = Offset(0f, 0f),
            end = Offset(w * 0.65f, h * 0.55f),
        ),
    )
}

// =================================================================================================
// 2. SolAudioHarmonicShaderCanvas — Live FFT Bass / Mid / High Plasma Resonance Field
// =================================================================================================

/**
 * Real-time GPU harmonic ripple & plasma resonance field modulated directly by live audio FFT band
 * energies ([bass], [mid], [high] in `0f..1f`), using Android 13+ AGSL `RuntimeShader` +
 * `ShaderBrush` with a crisp Compose `Canvas` fallback on API 29–32 / software GPUs.
 */
@Composable
fun SolAudioHarmonicShaderCanvas(
    bass: Float,
    mid: Float,
    high: Float,
    accent: Color,
    secondary: Color,
    surface: Color,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = SolTheme.reduceMotion
    val animSpec = remember(reduceMotion) {
        if (reduceMotion) snap<Float>() else tween<Float>(durationMillis = 120)
    }
    val smoothBass by animateFloatAsState(bass.coerceIn(0f, 1f), animSpec, label = "sol_fft_bass")
    val smoothMid by animateFloatAsState(mid.coerceIn(0f, 1f), animSpec, label = "sol_fft_mid")
    val smoothHigh by animateFloatAsState(high.coerceIn(0f, 1f), animSpec, label = "sol_fft_high")
    val timeState = rememberShaderTimeSeconds(reduceMotion = reduceMotion)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        AgslAudioHarmonicCanvas(
            bass = smoothBass,
            mid = smoothMid,
            high = smoothHigh,
            accent = accent,
            secondary = secondary,
            surface = surface,
            timeState = timeState,
            modifier = modifier,
        )
    } else {
        FallbackAudioHarmonicCanvas(
            bass = smoothBass,
            mid = smoothMid,
            high = smoothHigh,
            accent = accent,
            secondary = secondary,
            surface = surface,
            timeState = timeState,
            modifier = modifier,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun AgslAudioHarmonicCanvas(
    bass: Float,
    mid: Float,
    high: Float,
    accent: Color,
    secondary: Color,
    surface: Color,
    timeState: State<Float>,
    modifier: Modifier,
) {
    val runtimeShader = remember { compileRuntimeShaderSafely(AUDIO_HARMONIC_AGSL) }
    var shaderFailed by remember { mutableStateOf(runtimeShader == null) }

    if (runtimeShader == null || shaderFailed) {
        FallbackAudioHarmonicCanvas(
            bass = bass,
            mid = mid,
            high = high,
            accent = accent,
            secondary = secondary,
            surface = surface,
            timeState = timeState,
            modifier = modifier,
        )
        return
    }

    Canvas(modifier = modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        val t = timeState.value
        val ok = runCatching {
            runtimeShader.setFloatUniform("uResolution", size.width, size.height)
            runtimeShader.setFloatUniform("uTime", t)
            runtimeShader.setFloatUniform("uBass", bass)
            runtimeShader.setFloatUniform("uMid", mid)
            runtimeShader.setFloatUniform("uHigh", high)
            runtimeShader.setFloatUniform("uAccent", accent.red, accent.green, accent.blue)
            runtimeShader.setFloatUniform("uSecondary", secondary.red, secondary.green, secondary.blue)
            runtimeShader.setFloatUniform("uSurface", surface.red, surface.green, surface.blue)
            drawRect(brush = ShaderBrush(runtimeShader))
            true
        }.getOrDefault(false)

        if (!ok) {
            shaderFailed = true
            drawAudioHarmonicFallback(bass, mid, high, accent, secondary, surface, t)
        }
    }
}

@Composable
private fun FallbackAudioHarmonicCanvas(
    bass: Float,
    mid: Float,
    high: Float,
    accent: Color,
    secondary: Color,
    surface: Color,
    timeState: State<Float>,
    modifier: Modifier,
) {
    Canvas(modifier = modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        drawAudioHarmonicFallback(bass, mid, high, accent, secondary, surface, timeState.value)
    }
}

private fun DrawScope.drawAudioHarmonicFallback(
    bass: Float,
    mid: Float,
    high: Float,
    accent: Color,
    secondary: Color,
    surface: Color,
    timeSec: Float,
) {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.5f
    val minDim = min(w, h).coerceAtLeast(1f)
    val isLight = surface.relativeLum() >= 0.5f

    drawRect(color = surface)

    // Bass subwoofer radial bloom
    val bassAlpha = if (isLight) 0.14f + 0.16f * bass else 0.22f + 0.34f * bass
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(
                accent.copy(alpha = bassAlpha),
                secondary.copy(alpha = bassAlpha * 0.45f),
                Color.Transparent,
            ),
            center = Offset(cx, cy),
            radius = (minDim * (0.45f + 0.38f * bass)).coerceAtLeast(1f),
        ),
    )

    // Bass concentric resonance ring
    val ringRadius = minDim * (0.24f + 0.18f * bass)
    drawCircle(
        color = accent.copy(alpha = (if (isLight) 0.22f else 0.38f) * (0.35f + 0.65f * bass)),
        radius = ringRadius,
        center = Offset(cx, cy),
        style = Stroke(width = (1.5.dp.toPx() + 2.dp.toPx() * bass)),
    )

    // Mid-band dual harmonic plasma ribbons
    val steps = 40
    val amp1 = h * (0.10f + 0.22f * mid)
    val amp2 = h * (0.08f + 0.18f * mid)
    val path1 = Path()
    val path2 = Path()
    for (i in 0..steps) {
        val frac = i / steps.toFloat()
        val px = frac * w
        val theta = (frac - 0.5f) * (2f * PI.toFloat())
        val env = sin(frac * PI.toFloat())
        val y1 = cy + amp1 * env * sin(theta * 1.5f + timeSec * 2.1f)
        val y2 = cy + amp2 * env * cos(theta * 2.2f - timeSec * 1.65f)
        if (i == 0) {
            path1.moveTo(px, y1)
            path2.moveTo(px, y2)
        } else {
            path1.lineTo(px, y1)
            path2.lineTo(px, y2)
        }
    }
    val ribbonAlpha = if (isLight) 0.42f else 0.72f
    drawPath(
        path = path1,
        brush = Brush.horizontalGradient(listOf(Color.Transparent, accent.copy(alpha = ribbonAlpha), Color.Transparent)),
        style = Stroke(width = (2.2.dp.toPx() + 2.dp.toPx() * mid), cap = StrokeCap.Round),
    )
    drawPath(
        path = path2,
        brush = Brush.horizontalGradient(listOf(Color.Transparent, secondary.copy(alpha = ribbonAlpha * 0.85f), Color.Transparent)),
        style = Stroke(width = (1.8.dp.toPx() + 1.5.dp.toPx() * mid), cap = StrokeCap.Round),
    )

    // High-frequency specular crest shimmer
    if (high > 0.04f) {
        val sparkleAlpha = (if (isLight) 0.24f else 0.48f) * high
        drawLine(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, Color.White.copy(alpha = sparkleAlpha), Color.Transparent),
            ),
            start = Offset(w * 0.12f, cy),
            end = Offset(w * 0.88f, cy),
            strokeWidth = 1.4.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

// =================================================================================================
// 3. SolSpecularGlassCard — Flagship Optical Translucent Card with Hairline Specular Rim Lighting
// =================================================================================================

/**
 * Flagship Apple/Linear-grade translucent optical card featuring a calm surface fill, subtle
 * top-edge specular sheen wash, and hairline directional rim lighting that catches light cleanly
 * along the top edge without visual clutter.
 */
@Composable
fun SolSpecularGlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    containerColor: Color = SolTheme.colors.surface,
    surfaceAlpha: Float = if (SolTheme.colors.isDark) 0.80f else 0.94f,
    accentTint: Color = Color.Unspecified,
    borderColor: Color = SolTheme.colors.edge,
    borderWidth: Dp = 1.dp,
    specularStrength: Float = if (SolTheme.colors.isDark) 0.22f else 0.78f,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = SolTheme.colors.isDark
    val fillBase = containerColor.copy(alpha = surfaceAlpha.coerceIn(0.15f, 1f))
    val rimBrush = remember(borderColor, specularStrength, isDark) {
        val topRim = if (isDark) {
            Color.White.copy(alpha = specularStrength.coerceIn(0f, 0.55f))
        } else {
            Color.White.copy(alpha = specularStrength.coerceIn(0f, 0.95f))
        }
        val midRim = borderColor.copy(alpha = if (isDark) 0.58f else 0.75f)
        val bottomRim = borderColor.copy(alpha = if (isDark) 0.28f else 0.52f)
        Brush.verticalGradient(colors = listOf(topRim, midRim, bottomRim))
    }
    val topSheenBrush = remember(accentTint, isDark) {
        val topHighlight = when {
            accentTint != Color.Unspecified -> accentTint.copy(alpha = if (isDark) 0.12f else 0.08f)
            isDark -> Color.White.copy(alpha = 0.055f)
            else -> Color.White.copy(alpha = 0.42f)
        }
        Brush.verticalGradient(
            colors = listOf(topHighlight, Color.Transparent),
        )
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = fillBase,
            border = BorderStroke(borderWidth, rimBrush),
            modifier = modifier,
        ) {
            Box(
                modifier = Modifier.background(topSheenBrush),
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
            modifier = modifier
                .clip(shape)
                .background(fillBase)
                .background(topSheenBrush)
                .border(BorderStroke(borderWidth, rimBrush), shape),
            propagateMinConstraints = true,
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    }
}
