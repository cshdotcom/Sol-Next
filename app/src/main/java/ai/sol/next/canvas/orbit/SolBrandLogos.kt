/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

/**
 * Maps any provider preset id, display name, base URL, or model ID to a canonical vector brand ID
 * accepted by [SolServiceBrandBadge].
 */
fun inferProviderBrandId(
    idOrName: String,
    baseUrl: String = "",
    modelId: String = "",
): String {
    val hay = "$idOrName $baseUrl $modelId".lowercase()
    return when {
        "deepseek" in hay -> "deepseek"
        "anthropic" in hay || "claude" in hay -> "claude"
        "openai" in hay || "chatgpt" in hay || "gpt-" in hay || "o4-" in hay -> "openai"
        "gemini" in hay || "generativelanguage.googleapis" in hay -> "gemini"
        "openrouter" in hay -> "openrouter"
        "cloudflare" in hay || "@cf/" in hay -> "cloudflare"
        "groq" in hay -> "groq"
        "siliconflow" in hay || "硅基" in hay -> "siliconflow"
        "volc" in hay || "volces" in hay || "doubao" in hay || "火山" in hay || "ark-code" in hay -> "volc"
        "qwen" in hay || "dashscope" in hay || "通义" in hay || "千问" in hay -> "qwen"
        "kimi" in hay || "moonshot" in hay || "月之暗面" in hay -> "kimi"
        "zhipu" in hay || "bigmodel" in hay || "glm" in hay || "智谱" in hay -> "zhipu"
        "x.ai" in hay || "xai" in hay || "grok" in hay -> "xai"
        "together" in hay -> "together"
        "ollama" in hay || "11434" in hay || "lm studio" in hay || "1234" in hay -> "ollama"
        "github" in hay || "models.inference.ai.azure" in hay -> "github"
        "sub2" in hay -> "sub2api"
        "newapi" in hay || "new-api" in hay || "oneapi" in hay -> "newapi"
        "notion" in hay -> "notion"
        "sentry" in hay -> "sentry"
        "linear" in hay -> "linear"
        "figma" in hay -> "figma"
        "supabase" in hay -> "supabase"
        "vercel" in hay -> "vercel"
        "stripe" in hay -> "stripe"
        "slack" in hay -> "slack"
        else -> "ai_generic"
    }
}

/**
 * Crisp 100% native Compose Vector Brand Marks (`真实品牌标志`) for official integrated services & AI providers:
 * Notion, Sentry, GitHub, Cloudflare, Linear, Figma, Supabase, Vercel, Stripe, Groq, Slack,
 * OpenAI, Claude, Gemini, DeepSeek, OpenRouter, SiliconFlow, Volcano/Doubao, Qwen, Kimi, Zhipu GLM, xAI, Together, Sub2API, New API, Ollama.
 */
@Composable
fun SolServiceBrandBadge(
    brandId: String,
    size: Dp = 40.dp,
    isDark: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val key = brandId.trim().lowercase()
    val containerBg = when (key) {
        "notion" -> if (isDark) Color(0xFF1E1E1E) else Color(0xFFFFFFFF)
        "sentry" -> Color(0xFF362D59)
        "github" -> Color(0xFF181717)
        "cloudflare" -> Color(0xFFFFF4EB)
        "linear" -> Color(0xFF1F2235)
        "figma" -> Color(0xFF1E1E24)
        "supabase" -> Color(0xFF10241D)
        "vercel" -> Color(0xFF0A0A0A)
        "stripe" -> Color(0xFF635BFF)
        "groq" -> Color(0xFF2B140C)
        "slack" -> Color(0xFF4A154B)
        "openai" -> Color(0xFF10A37F)
        "claude" -> Color(0xFFD97757)
        "gemini" -> Color(0xFF1A2540)
        "deepseek" -> Color(0xFF3B66F5)
        "openrouter" -> Color(0xFF1D1B38)
        "siliconflow" -> Color(0xFF5B3CF5)
        "volc" -> Color(0xFF165DFF)
        "qwen" -> Color(0xFF5A48F5)
        "kimi" -> Color(0xFF111827)
        "zhipu" -> Color(0xFF2563EB)
        "xai" -> Color(0xFF09090B)
        "together" -> Color(0xFF0F62FE)
        "sub2api" -> Color(0xFF0EA5E9)
        "newapi" -> Color(0xFF14B8A6)
        "ollama" -> Color(0xFF1F2937)
        else -> Color(0xFF2563EB)
    }
    val borderCol = when (key) {
        "notion" -> if (isDark) Color(0x44FFFFFF) else Color(0x28000000)
        "cloudflare" -> Color(0x44F38020)
        else -> Color(0x26FFFFFF)
    }
    val corner = (size.value * 0.28f).dp

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(containerBg)
            .border(0.8.dp, borderCol, RoundedCornerShape(corner)),
        contentAlignment = Alignment.Center,
    ) {
        when (key) {
            "notion" -> NotionBrandGlyph(isDark = isDark, size = size)
            "sentry" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawSentryGlyph() }
            "github" -> Canvas(Modifier.fillMaxSize().padding(size * 0.15f)) { drawGitHubGlyph() }
            "cloudflare" -> Canvas(Modifier.fillMaxSize().padding(size * 0.13f)) { drawCloudflareGlyph() }
            "linear" -> Canvas(Modifier.fillMaxSize().padding(size * 0.17f)) { drawLinearGlyph() }
            "figma" -> Canvas(Modifier.fillMaxSize().padding(size * 0.17f)) { drawFigmaGlyph() }
            "supabase" -> Canvas(Modifier.fillMaxSize().padding(size * 0.19f)) { drawSupabaseGlyph() }
            "vercel" -> Canvas(Modifier.fillMaxSize().padding(size * 0.22f)) { drawVercelGlyph() }
            "stripe" -> Text(
                text = "S",
                color = Color.White,
                fontSize = (size.value * 0.52f).sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.SansSerif,
            )
            "groq" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawGroqGlyph() }
            "slack" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawSlackGlyph() }
            "gemini" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawGeminiSparkGlyph() }
            "claude" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawClaudeBurstGlyph() }
            "openai" -> Canvas(Modifier.fillMaxSize().padding(size * 0.17f)) { drawOpenAiKnotGlyph() }
            "deepseek" -> Canvas(Modifier.fillMaxSize().padding(size * 0.16f)) { drawDeepSeekWhaleGlyph() }
            "openrouter" -> Canvas(Modifier.fillMaxSize().padding(size * 0.17f)) { drawOpenRouterGlyph() }
            "siliconflow" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawSiliconFlowGlyph() }
            "volc" -> Canvas(Modifier.fillMaxSize().padding(size * 0.17f)) { drawVolcPrismGlyph() }
            "qwen" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawQwenGlyph() }
            "kimi" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawKimiMoonGlyph() }
            "zhipu" -> Text("GLM", color = Color.White, fontSize = (size.value * 0.28f).sp, fontWeight = FontWeight.Black)
            "xai" -> Canvas(Modifier.fillMaxSize().padding(size * 0.20f)) { drawXaiGlyph() }
            "together" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawTogetherGlyph() }
            "sub2api" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawSub2GatewayGlyph() }
            "newapi" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawNewApiHubGlyph() }
            "ollama" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawOllamaGlyph() }
            else -> Canvas(Modifier.fillMaxSize().padding(size * 0.20f)) { drawGeminiSparkGlyph() }
        }
    }
}

@Composable
private fun NotionBrandGlyph(isDark: Boolean, size: Dp) {
    val fg = if (isDark) Color.White else Color(0xFF111111)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(size * 0.14f)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            // Iconic Notion isometric 3D page cube frame
            val cube = Path().apply {
                moveTo(w * 0.16f, h * 0.20f)
                lineTo(w * 0.78f, h * 0.12f)
                lineTo(w * 0.90f, h * 0.22f)
                lineTo(w * 0.90f, h * 0.84f)
                lineTo(w * 0.28f, h * 0.92f)
                lineTo(w * 0.12f, h * 0.78f)
                close()
            }
            drawPath(cube, color = fg, style = stroke)
            // Top edge fold
            drawLine(fg, Offset(w * 0.16f, h * 0.20f), Offset(w * 0.28f, h * 0.30f), strokeWidth = w * 0.07f)
            drawLine(fg, Offset(w * 0.28f, h * 0.30f), Offset(w * 0.90f, h * 0.22f), strokeWidth = w * 0.07f)
            drawLine(fg, Offset(w * 0.28f, h * 0.30f), Offset(w * 0.28f, h * 0.92f), strokeWidth = w * 0.07f)
        }
        Text(
            text = "N",
            color = fg,
            fontSize = (size.value * 0.38f).sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Serif,
            modifier = Modifier.padding(start = size * 0.09f, top = size * 0.07f),
        )
    }
}

private fun DrawScope.drawSentryGlyph() {
    val w = size.width
    val h = size.height
    val strokeW = w * 0.12f
    val color = Color.White
    val st = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
    // Iconic Sentry triangular A-frame with stepped warning arcs
    val outer = Path().apply {
        moveTo(w * 0.10f, h * 0.84f)
        lineTo(w * 0.45f, h * 0.16f)
        cubicTo(w * 0.48f, h * 0.10f, w * 0.54f, h * 0.10f, w * 0.57f, h * 0.16f)
        lineTo(w * 0.92f, h * 0.84f)
        lineTo(w * 0.74f, h * 0.84f)
    }
    drawPath(outer, color = color, style = st)
    // Inner left base notch
    drawLine(color, Offset(w * 0.10f, h * 0.84f), Offset(w * 0.28f, h * 0.84f), strokeWidth = strokeW, cap = StrokeCap.Round)
    // Outer arc
    drawArc(
        color = color,
        startAngle = -85f,
        sweepAngle = 82f,
        useCenter = false,
        topLeft = Offset(-w * 0.18f, h * 0.34f),
        size = Size(w * 0.88f, h * 0.98f),
        style = st,
    )
    // Inner arc
    drawArc(
        color = Color(0xFFB3A9F0),
        startAngle = -82f,
        sweepAngle = 78f,
        useCenter = false,
        topLeft = Offset(-w * 0.02f, h * 0.56f),
        size = Size(w * 0.52f, h * 0.58f),
        style = st,
    )
}

private fun DrawScope.drawGitHubGlyph() {
    val w = size.width
    val h = size.height
    val white = Color.White
    // Iconic GitHub Octocat circle + head silhouette with cat ears
    drawCircle(color = white, radius = w * 0.48f, center = Offset(w * 0.5f, h * 0.5f))
    val dark = Color(0xFF181717)
    val head = Path().apply {
        // Left ear
        moveTo(w * 0.31f, h * 0.39f)
        lineTo(w * 0.27f, h * 0.21f)
        lineTo(w * 0.41f, h * 0.29f)
        // Crown
        cubicTo(w * 0.47f, h * 0.27f, w * 0.53f, h * 0.27f, w * 0.59f, h * 0.29f)
        // Right ear
        lineTo(w * 0.73f, h * 0.21f)
        lineTo(w * 0.69f, h * 0.39f)
        // Right cheek -> torso
        cubicTo(w * 0.77f, h * 0.48f, w * 0.74f, h * 0.64f, w * 0.60f, h * 0.69f)
        lineTo(w * 0.62f, h * 0.95f)
        lineTo(w * 0.38f, h * 0.95f)
        lineTo(w * 0.40f, h * 0.69f)
        // Left cheek
        cubicTo(w * 0.26f, h * 0.64f, w * 0.23f, h * 0.48f, w * 0.31f, h * 0.39f)
        close()
    }
    drawPath(head, color = dark)
    // Iconic curved tail on lower-left
    val tail = Path().apply {
        moveTo(w * 0.40f, h * 0.81f)
        cubicTo(w * 0.28f, h * 0.85f, w * 0.25f, h * 0.73f, w * 0.17f, h * 0.72f)
    }
    drawPath(tail, color = dark, style = Stroke(width = w * 0.09f, cap = StrokeCap.Round))
}

private fun DrawScope.drawCloudflareGlyph() {
    val w = size.width
    val h = size.height
    val cfOrange = Color(0xFFF38020)
    val cfGold = Color(0xFFFAAD3F)
    // Secondary right amber puff (iconic two-tone Cloudflare cloud)
    drawCircle(color = cfGold, radius = w * 0.18f, center = Offset(w * 0.77f, h * 0.60f))
    drawRoundRect(
        color = cfGold,
        topLeft = Offset(w * 0.62f, h * 0.56f),
        size = Size(w * 0.32f, h * 0.22f),
        cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
    )
    // Main Cloudflare orange cloud silhouette
    drawCircle(color = cfOrange, radius = w * 0.24f, center = Offset(w * 0.48f, h * 0.47f))
    drawCircle(color = cfOrange, radius = w * 0.17f, center = Offset(w * 0.26f, h * 0.60f))
    drawCircle(color = cfOrange, radius = w * 0.16f, center = Offset(w * 0.66f, h * 0.61f))
    drawRoundRect(
        color = cfOrange,
        topLeft = Offset(w * 0.10f, h * 0.56f),
        size = Size(w * 0.72f, h * 0.22f),
        cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
    )
}

private fun DrawScope.drawLinearGlyph() {
    val w = size.width
    val h = size.height
    val accent = Color(0xFF5E6AD2)
    drawCircle(color = accent, radius = w * 0.47f, center = Offset(w * 0.5f, h * 0.5f))
    val dark = Color(0xFF1F2235)
    val sw = w * 0.085f
    // Iconic diagonal bottom-left stripes of Linear mark
    drawLine(dark, Offset(w * 0.08f, h * 0.56f), Offset(w * 0.44f, h * 0.92f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(dark, Offset(w * 0.16f, h * 0.36f), Offset(w * 0.64f, h * 0.84f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(dark, Offset(w * 0.31f, h * 0.23f), Offset(w * 0.77f, h * 0.69f), strokeWidth = sw, cap = StrokeCap.Round)
}

private fun DrawScope.drawFigmaGlyph() {
    val w = size.width
    val h = size.height
    val r = w * 0.165f
    val cxL = w * 0.34f
    val cxR = w * 0.66f
    val cyT = h * 0.20f
    val cyM = h * 0.50f
    val cyB = h * 0.80f
    // Top-left red-orange capsule half
    drawRoundRect(Color(0xFFF24E1E), Offset(cxL - r, cyT - r), Size(r * 2f, r * 2f), CornerRadius(r, r))
    // Top-right coral
    drawRoundRect(Color(0xFFFF7262), Offset(cxR - r, cyT - r), Size(r * 2f, r * 2f), CornerRadius(r, r))
    // Mid-left purple
    drawRoundRect(Color(0xFFA259FF), Offset(cxL - r, cyM - r), Size(r * 2f, r * 2f), CornerRadius(r, r))
    // Mid-right cyan circle
    drawCircle(Color(0xFF1ABCFE), radius = r, center = Offset(cxR, cyM))
    // Bottom-left green drop
    drawRoundRect(Color(0xFF0ACF83), Offset(cxL - r, cyB - r), Size(r * 2f, r * 2f), CornerRadius(r, r))
}

private fun DrawScope.drawSupabaseGlyph() {
    val w = size.width
    val h = size.height
    val boltTop = Path().apply {
        moveTo(w * 0.56f, h * 0.06f)
        lineTo(w * 0.14f, h * 0.56f)
        lineTo(w * 0.52f, h * 0.56f)
        close()
    }
    val boltBottom = Path().apply {
        moveTo(w * 0.44f, h * 0.94f)
        lineTo(w * 0.86f, h * 0.44f)
        lineTo(w * 0.48f, h * 0.44f)
        close()
    }
    drawPath(boltBottom, color = Color(0xFF249361))
    drawPath(boltTop, color = Color(0xFF3ECF8E))
}

private fun DrawScope.drawVercelGlyph() {
    val w = size.width
    val h = size.height
    val tri = Path().apply {
        moveTo(w * 0.50f, h * 0.12f)
        lineTo(w * 0.92f, h * 0.86f)
        lineTo(w * 0.08f, h * 0.86f)
        close()
    }
    drawPath(tri, color = Color.White)
}

private fun DrawScope.drawGroqGlyph() {
    val w = size.width
    val h = size.height
    val accent = Color(0xFFF55036)
    drawArc(
        color = accent,
        startAngle = 25f,
        sweepAngle = 290f,
        useCenter = false,
        topLeft = Offset(w * 0.12f, h * 0.12f),
        size = Size(w * 0.76f, h * 0.76f),
        style = Stroke(width = w * 0.16f, cap = StrokeCap.Round),
    )
    drawLine(
        color = accent,
        start = Offset(w * 0.52f, h * 0.50f),
        end = Offset(w * 0.86f, h * 0.50f),
        strokeWidth = w * 0.15f,
        cap = StrokeCap.Round,
    )
}

private fun DrawScope.drawSlackGlyph() {
    val w = size.width
    val h = size.height
    val sw = w * 0.17f
    // Blue top-left bar
    drawLine(Color(0xFF36C5F0), Offset(w * 0.18f, h * 0.36f), Offset(w * 0.44f, h * 0.36f), strokeWidth = sw, cap = StrokeCap.Round)
    // Green top-right bar
    drawLine(Color(0xFF2EB67D), Offset(w * 0.64f, h * 0.18f), Offset(w * 0.64f, h * 0.44f), strokeWidth = sw, cap = StrokeCap.Round)
    // Yellow bottom-right bar
    drawLine(Color(0xFFECB22E), Offset(w * 0.56f, h * 0.64f), Offset(w * 0.82f, h * 0.64f), strokeWidth = sw, cap = StrokeCap.Round)
    // Pink bottom-left bar
    drawLine(Color(0xFFE01E5A), Offset(w * 0.36f, h * 0.56f), Offset(w * 0.36f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
}

private fun DrawScope.drawGeminiSparkGlyph() {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.5f
    val star = Path().apply {
        moveTo(cx, h * 0.06f)
        quadraticTo(cx, cy, w * 0.94f, cy)
        quadraticTo(cx, cy, cx, h * 0.94f)
        quadraticTo(cx, cy, w * 0.06f, cy)
        quadraticTo(cx, cy, cx, h * 0.06f)
        close()
    }
    drawPath(star, color = Color(0xFF60A5FA))
}

private fun DrawScope.drawClaudeBurstGlyph() {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.5f
    val r = w * 0.40f
    for (i in 0 until 8) {
        val rad = (i * 45.0) * Math.PI / 180.0
        val ex = cx + (cos(rad) * r).toFloat()
        val ey = cy + (sin(rad) * r).toFloat()
        drawLine(Color.White, Offset(cx, cy), Offset(ex, ey), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawOpenAiKnotGlyph() {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.5f
    val orbitR = w * 0.22f
    val ringR = w * 0.21f
    val st = Stroke(width = w * 0.09f)
    for (i in 0 until 6) {
        val rad = (i * 60.0 - 90.0) * Math.PI / 180.0
        val px = cx + (cos(rad) * orbitR).toFloat()
        val py = cy + (sin(rad) * orbitR).toFloat()
        drawCircle(Color.White, radius = ringR, center = Offset(px, py), style = st)
    }
}

private fun DrawScope.drawDeepSeekWhaleGlyph() {
    val w = size.width
    val h = size.height
    val body = Path().apply {
        moveTo(w * 0.14f, h * 0.54f)
        cubicTo(w * 0.18f, h * 0.22f, w * 0.64f, h * 0.18f, w * 0.78f, h * 0.46f)
        cubicTo(w * 0.84f, h * 0.34f, w * 0.92f, h * 0.28f, w * 0.94f, h * 0.34f)
        cubicTo(w * 0.90f, h * 0.50f, w * 0.86f, h * 0.56f, w * 0.93f, h * 0.66f)
        cubicTo(w * 0.78f, h * 0.64f, w * 0.72f, h * 0.78f, w * 0.46f, h * 0.78f)
        cubicTo(w * 0.24f, h * 0.78f, w * 0.12f, h * 0.68f, w * 0.14f, h * 0.54f)
        close()
    }
    drawPath(body, color = Color.White)
    drawCircle(Color(0xFF3B66F5), radius = w * 0.055f, center = Offset(w * 0.36f, h * 0.48f))
}

private fun DrawScope.drawOpenRouterGlyph() {
    val w = size.width
    val h = size.height
    val sw = w * 0.11f
    val left = Offset(w * 0.16f, h * 0.50f)
    val mid = Offset(w * 0.44f, h * 0.50f)
    val topR = Offset(w * 0.82f, h * 0.22f)
    val botR = Offset(w * 0.82f, h * 0.78f)
    drawLine(Color.White, left, mid, strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color(0xFF818CF8), mid, topR, strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color(0xFF34D399), mid, botR, strokeWidth = sw, cap = StrokeCap.Round)
    drawCircle(Color.White, radius = w * 0.10f, center = left)
    drawCircle(Color(0xFF818CF8), radius = w * 0.10f, center = topR)
    drawCircle(Color(0xFF34D399), radius = w * 0.10f, center = botR)
}

private fun DrawScope.drawSiliconFlowGlyph() {
    val w = size.width
    val h = size.height
    val st = Stroke(width = w * 0.12f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val sPath = Path().apply {
        moveTo(w * 0.78f, h * 0.24f)
        cubicTo(w * 0.30f, h * 0.10f, w * 0.14f, h * 0.42f, w * 0.50f, h * 0.50f)
        cubicTo(w * 0.86f, h * 0.58f, w * 0.70f, h * 0.90f, w * 0.22f, h * 0.76f)
    }
    drawPath(sPath, color = Color.White, style = st)
}

private fun DrawScope.drawVolcPrismGlyph() {
    val w = size.width
    val h = size.height
    val peak = Path().apply {
        moveTo(w * 0.12f, h * 0.82f)
        lineTo(w * 0.46f, h * 0.18f)
        lineTo(w * 0.66f, h * 0.54f)
        lineTo(w * 0.78f, h * 0.36f)
        lineTo(w * 0.92f, h * 0.82f)
        close()
    }
    drawPath(peak, color = Color.White)
    drawCircle(Color(0xFF38BDF8), radius = w * 0.09f, center = Offset(w * 0.68f, h * 0.22f))
}

private fun DrawScope.drawQwenGlyph() {
    val w = size.width
    val h = size.height
    val st = Stroke(width = w * 0.13f, cap = StrokeCap.Round)
    drawCircle(Color.White, radius = w * 0.34f, center = Offset(w * 0.48f, h * 0.48f), style = st)
    drawLine(Color(0xFFA78BFA), Offset(w * 0.58f, h * 0.58f), Offset(w * 0.86f, h * 0.86f), strokeWidth = w * 0.14f, cap = StrokeCap.Round)
}

private fun DrawScope.drawKimiMoonGlyph() {
    val w = size.width
    val h = size.height
    drawCircle(Color(0xFFF8FAFC), radius = w * 0.38f, center = Offset(w * 0.48f, h * 0.52f))
    drawCircle(Color(0xFF111827), radius = w * 0.30f, center = Offset(w * 0.63f, h * 0.40f))
    drawCircle(Color(0xFF38BDF8), radius = w * 0.08f, center = Offset(w * 0.76f, h * 0.24f))
}

private fun DrawScope.drawXaiGlyph() {
    val w = size.width
    val h = size.height
    val sw = w * 0.14f
    drawLine(Color.White, Offset(w * 0.18f, h * 0.18f), Offset(w * 0.82f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color.White, Offset(w * 0.82f, h * 0.18f), Offset(w * 0.18f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
}

private fun DrawScope.drawTogetherGlyph() {
    val w = size.width
    val h = size.height
    val st = Stroke(width = w * 0.12f)
    drawCircle(Color.White, radius = w * 0.26f, center = Offset(w * 0.38f, h * 0.50f), style = st)
    drawCircle(Color(0xFF93C5FD), radius = w * 0.26f, center = Offset(w * 0.62f, h * 0.50f), style = st)
}

private fun DrawScope.drawSub2GatewayGlyph() {
    val w = size.width
    val h = size.height
    val sw = w * 0.12f
    drawLine(Color.White, Offset(w * 0.16f, h * 0.34f), Offset(w * 0.82f, h * 0.34f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color.White, Offset(w * 0.64f, h * 0.18f), Offset(w * 0.82f, h * 0.34f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color(0xFFBAE6FD), Offset(w * 0.84f, h * 0.66f), Offset(w * 0.18f, h * 0.66f), strokeWidth = sw, cap = StrokeCap.Round)
    drawLine(Color(0xFFBAE6FD), Offset(w * 0.36f, h * 0.82f), Offset(w * 0.18f, h * 0.66f), strokeWidth = sw, cap = StrokeCap.Round)
}

private fun DrawScope.drawNewApiHubGlyph() {
    val w = size.width
    val h = size.height
    val diamond = Path().apply {
        moveTo(w * 0.50f, h * 0.10f)
        lineTo(w * 0.90f, h * 0.50f)
        lineTo(w * 0.50f, h * 0.90f)
        lineTo(w * 0.10f, h * 0.50f)
        close()
    }
    drawPath(diamond, color = Color.White, style = Stroke(width = w * 0.11f, join = StrokeJoin.Round))
    drawCircle(Color.White, radius = w * 0.14f, center = Offset(w * 0.50f, h * 0.50f))
}

private fun DrawScope.drawOllamaGlyph() {
    val w = size.width
    val h = size.height
    // Clean stylized Llama silhouette (ears + round head + eyes)
    drawRoundRect(Color.White, Offset(w * 0.28f, h * 0.10f), Size(w * 0.14f, h * 0.32f), CornerRadius(w * 0.07f, w * 0.07f))
    drawRoundRect(Color.White, Offset(w * 0.58f, h * 0.10f), Size(w * 0.14f, h * 0.32f), CornerRadius(w * 0.07f, w * 0.07f))
    drawCircle(Color.White, radius = w * 0.32f, center = Offset(w * 0.50f, h * 0.58f))
    drawCircle(Color(0xFF1F2937), radius = w * 0.055f, center = Offset(w * 0.39f, h * 0.54f))
    drawCircle(Color(0xFF1F2937), radius = w * 0.055f, center = Offset(w * 0.61f, h * 0.54f))
}
