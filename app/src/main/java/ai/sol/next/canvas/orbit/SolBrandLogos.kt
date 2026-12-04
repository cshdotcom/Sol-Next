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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.net.URI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Maps any provider preset id, display name, base URL, or model ID to a canonical vector brand ID
 * accepted by [SolServiceBrandBadge] using strict 3-tier priority:
 *  1. [baseUrl] host & port (authoritative network origin),
 *  2. [idOrName] checking gateways/platforms BEFORE model families,
 *  3. [modelId] only as final fallback.
 */
fun inferProviderBrandId(
    idOrName: String,
    baseUrl: String = "",
    modelId: String = "",
): String {
    // Tier 1: Authoritative baseUrl host/port matching
    inferBrandFromBaseUrl(baseUrl)?.let { return it }

    // Tier 2: idOrName — check gateways & platforms BEFORE model families
    val name = idOrName.trim().lowercase()
    if (name.isNotEmpty()) {
        when {
            "sub2" in name -> return "sub2api"
            "newapi" in name || "new-api" in name || "new api" in name || "oneapi" in name || "one-api" in name -> return "newapi"
            "openrouter" in name -> return "openrouter"
            "siliconflow" in name || "硅基" in name -> return "siliconflow"
            "cloudflare" in name -> return "cloudflare"
            "groq" in name -> return "groq"
            "github" in name -> return "github"
            "volc" in name || "volces" in name || "doubao" in name || "火山" in name || "豆包" in name || "ark-code" in name -> return "volc"
            "ollama" in name || "lm studio" in name || "lmstudio" in name || "本机" in name || "本地模型" in name -> return "ollama"
            "together" in name -> return "together"
            "notion" in name -> return "notion"
            "sentry" in name -> return "sentry"
            "linear" in name -> return "linear"
            "figma" in name -> return "figma"
            "supabase" in name -> return "supabase"
            "vercel" in name -> return "vercel"
            "stripe" in name -> return "stripe"
            "slack" in name -> return "slack"
            // Model families in idOrName
            "deepseek" in name -> return "deepseek"
            "anthropic" in name || "claude" in name -> return "claude"
            "openai" in name || "chatgpt" in name || "gpt-" in name || "o1-" in name || "o3-" in name || "o4-" in name -> return "openai"
            "gemini" in name || "google" in name -> return "gemini"
            "qwen" in name || "dashscope" in name || "通义" in name || "千问" in name || "百炼" in name -> return "qwen"
            "kimi" in name || "moonshot" in name || "月之暗面" in name -> return "kimi"
            "zhipu" in name || "bigmodel" in name || "glm" in name || "智谱" in name -> return "zhipu"
            "x.ai" in name || "xai" in name || "grok" in name -> return "xai"
        }
    }

    // Tier 3: modelId final fallback
    val model = modelId.trim().lowercase()
    if (model.isNotEmpty()) {
        when {
            "@cf/" in model -> return "cloudflare"
            "deepseek" in model -> return "deepseek"
            "anthropic" in model || "claude" in model -> return "claude"
            "gpt-" in model || "o1-" in model || "o3-" in model || "o4-" in model || "chatgpt" in model || "openai" in model -> return "openai"
            "gemini" in model || "imagen" in model || "veo" in model -> return "gemini"
            "doubao" in model || "ark-code" in model || "seedream" in model || "seedance" in model -> return "volc"
            "qwen" in model || "qwq" in model || "wanx" in model -> return "qwen"
            "kimi" in model || "moonshot" in model -> return "kimi"
            "glm" in model || "cogview" in model || "cogvideo" in model -> return "zhipu"
            "grok" in model -> return "xai"
        }
    }

    return "ai_generic"
}

private fun inferBrandFromBaseUrl(baseUrl: String): String? {
    val raw = baseUrl.trim().lowercase()
    if (raw.isEmpty()) return null
    val normalized = if ("://" in raw) raw else "https://$raw"
    val parsed = runCatching { URI(normalized) }.getOrNull()
    val host = parsed?.host?.lowercase().orEmpty()
        .ifBlank {
            raw.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfterLast('@').substringBefore(':')
        }
    val port = parsed?.port?.takeIf { it > 0 } ?: run {
        val authority = raw.substringAfter("://").substringBefore('/').substringAfterLast('@')
        authority.substringAfter(':', "").toIntOrNull() ?: -1
    }
    if (host.isEmpty()) return null
    return when {
        "openrouter.ai" in host -> "openrouter"
        "cloudflare.com" in host -> "cloudflare"
        "groq.com" in host -> "groq"
        "siliconflow." in host -> "siliconflow"
        "volces.com" in host || "volcengine.com" in host -> "volc"
        "dashscope.aliyuncs.com" in host || "aliyuncs.com" in host -> "qwen"
        "moonshot.cn" in host || "moonshot.ai" in host -> "kimi"
        "bigmodel.cn" in host || "zhipuai.cn" in host -> "zhipu"
        host == "api.x.ai" || host.endsWith(".x.ai") || host == "x.ai" -> "xai"
        "together.xyz" in host || "together.ai" in host -> "together"
        "models.inference.ai.azure.com" in host || "github.com" in host || "githubcopilot.com" in host -> "github"
        "deepseek.com" in host -> "deepseek"
        "anthropic.com" in host -> "claude"
        "openai.com" in host -> "openai"
        "generativelanguage.googleapis.com" in host || "aiplatform.googleapis.com" in host -> "gemini"
        "notion.com" in host || "notion.so" in host -> "notion"
        "sentry.io" in host || "sentry.dev" in host -> "sentry"
        "linear.app" in host -> "linear"
        "figma.com" in host -> "figma"
        "supabase.com" in host || "supabase.co" in host -> "supabase"
        "vercel.com" in host || "vercel.app" in host -> "vercel"
        "stripe.com" in host -> "stripe"
        "slack.com" in host -> "slack"
        "sub2" in host -> "sub2api"
        "newapi" in host || "new-api" in host || "oneapi" in host || "one-api" in host -> "newapi"
        port == 11434 || port == 1234 || "ollama" in host -> "ollama"
        else -> null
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
    val isLightContainer = key == "cloudflare" || (key == "notion" && !isDark)
    val borderCol = when {
        key == "notion" && !isDark -> Color(0x28000000)
        key == "cloudflare" -> Color(0x44F38020)
        isDark && !isLightContainer -> Color(0x4DFFFFFF)
        else -> Color(0x26FFFFFF)
    }
    val corner = (size.value * 0.28f).dp
    val density = LocalDensity.current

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
                fontSize = with(density) { (size * 0.52f).toSp() },
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.SansSerif,
                maxLines = 1,
                softWrap = false,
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
            "zhipu" -> Text(
                text = "GLM",
                color = Color.White,
                fontSize = with(density) { (size * 0.28f).toSp() },
                fontWeight = FontWeight.Black,
                maxLines = 1,
                softWrap = false,
            )
            "xai" -> Canvas(Modifier.fillMaxSize().padding(size * 0.20f)) { drawXaiGlyph() }
            "together" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawTogetherGlyph() }
            "sub2api" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawSub2GatewayGlyph() }
            "newapi" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawNewApiHubGlyph() }
            "ollama" -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawOllamaGlyph() }
            else -> Canvas(Modifier.fillMaxSize().padding(size * 0.18f)) { drawGenericAiNodeGlyph() }
        }
    }
}

@Composable
private fun NotionBrandGlyph(isDark: Boolean, size: Dp) {
    val fg = if (isDark) Color.White else Color(0xFF111111)
    val density = LocalDensity.current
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
            fontSize = with(density) { (size * 0.38f).toSp() },
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Serif,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(start = size * 0.09f, top = size * 0.07f),
        )
    }
}

private fun DrawScope.drawSentryGlyph() {
    val w = size.width
    val h = size.height
    val strokeW = w * 0.115f
    val color = Color.White
    val st = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
    // Iconic Sentry triangular A-frame with twin stepped arcs strictly bounded inside the frame
    val outer = Path().apply {
        moveTo(w * 0.12f, h * 0.84f)
        lineTo(w * 0.45f, h * 0.16f)
        cubicTo(w * 0.48f, h * 0.10f, w * 0.52f, h * 0.10f, w * 0.55f, h * 0.16f)
        lineTo(w * 0.88f, h * 0.84f)
        lineTo(w * 0.74f, h * 0.84f)
    }
    drawPath(outer, color = color, style = st)
    // Inner left base notch
    drawLine(color, Offset(w * 0.12f, h * 0.84f), Offset(w * 0.24f, h * 0.84f), strokeWidth = strokeW, cap = StrokeCap.Round)
    // Concentric outer & inner warning arcs anchored at (0.20w, 0.84h) — zero left-leg protrusion
    val cx = w * 0.20f
    val cy = h * 0.84f
    val rOuter = w * 0.44f
    drawArc(
        color = color,
        startAngle = -60f,
        sweepAngle = 60f,
        useCenter = false,
        topLeft = Offset(cx - rOuter, cy - rOuter),
        size = Size(rOuter * 2f, rOuter * 2f),
        style = st,
    )
    val rInner = w * 0.24f
    drawArc(
        color = Color(0xFFB3A9F0),
        startAngle = -58f,
        sweepAngle = 58f,
        useCenter = false,
        topLeft = Offset(cx - rInner, cy - rInner),
        size = Size(rInner * 2f, rInner * 2f),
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
    val r = minOf(w, h) / 6f
    val d = r * 2f
    val left = (w - d * 2f) / 2f
    val top = (h - d * 3f) / 2f
    val cr = CornerRadius(r, r)

    // Top-left red-orange (rounded left corners, square right corners)
    drawPath(
        Path().apply {
            addRoundRect(
                RoundRect(
                    left = left,
                    top = top,
                    right = left + d,
                    bottom = top + d,
                    topLeftCornerRadius = cr,
                    topRightCornerRadius = CornerRadius.Zero,
                    bottomRightCornerRadius = CornerRadius.Zero,
                    bottomLeftCornerRadius = cr,
                ),
            )
        },
        color = Color(0xFFF24E1E),
    )
    // Top-right coral (square left corners, rounded right corners)
    drawPath(
        Path().apply {
            addRoundRect(
                RoundRect(
                    left = left + d,
                    top = top,
                    right = left + d * 2f,
                    bottom = top + d,
                    topLeftCornerRadius = CornerRadius.Zero,
                    topRightCornerRadius = cr,
                    bottomRightCornerRadius = cr,
                    bottomLeftCornerRadius = CornerRadius.Zero,
                ),
            )
        },
        color = Color(0xFFFF7262),
    )
    // Mid-left purple (rounded left corners, square right corners)
    drawPath(
        Path().apply {
            addRoundRect(
                RoundRect(
                    left = left,
                    top = top + d,
                    right = left + d,
                    bottom = top + d * 2f,
                    topLeftCornerRadius = cr,
                    topRightCornerRadius = CornerRadius.Zero,
                    bottomRightCornerRadius = CornerRadius.Zero,
                    bottomLeftCornerRadius = cr,
                ),
            )
        },
        color = Color(0xFFA259FF),
    )
    // Mid-right cyan full circle (exact 2r diameter, tangent to grid)
    drawCircle(Color(0xFF1ABCFE), radius = r, center = Offset(left + d + r, top + d + r))
    // Bottom-left green drop (rounded top-left, bottom-left, bottom-right; sharp top-right)
    drawPath(
        Path().apply {
            addRoundRect(
                RoundRect(
                    left = left,
                    top = top + d * 2f,
                    right = left + d,
                    bottom = top + d * 3f,
                    topLeftCornerRadius = cr,
                    topRightCornerRadius = CornerRadius.Zero,
                    bottomRightCornerRadius = cr,
                    bottomLeftCornerRadius = cr,
                ),
            )
        },
        color = Color(0xFF0ACF83),
    )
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

/** Distinct neutral white network-node glyph for generic/unknown AI providers (not Gemini sparkle). */
private fun DrawScope.drawGenericAiNodeGlyph() {
    val w = size.width
    val h = size.height
    val cx = w * 0.50f
    val cy = h * 0.50f
    val st = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val n1 = Offset(w * 0.50f, h * 0.16f)
    val n2 = Offset(w * 0.20f, h * 0.72f)
    val n3 = Offset(w * 0.80f, h * 0.72f)
    drawLine(Color.White.copy(alpha = 0.82f), Offset(cx, cy), n1, strokeWidth = st.width, cap = StrokeCap.Round)
    drawLine(Color.White.copy(alpha = 0.82f), Offset(cx, cy), n2, strokeWidth = st.width, cap = StrokeCap.Round)
    drawLine(Color.White.copy(alpha = 0.82f), Offset(cx, cy), n3, strokeWidth = st.width, cap = StrokeCap.Round)
    drawCircle(Color.White, radius = w * 0.15f, center = Offset(cx, cy))
    drawCircle(Color.White, radius = w * 0.10f, center = n1)
    drawCircle(Color.White, radius = w * 0.10f, center = n2)
    drawCircle(Color.White, radius = w * 0.10f, center = n3)
}
