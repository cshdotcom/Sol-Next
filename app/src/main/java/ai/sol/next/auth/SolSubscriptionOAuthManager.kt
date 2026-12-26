/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auth

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Subscription & OAuth Model Login Manager (`自定义模型 · 订阅账号登录`).
 *
 * Supports:
 * - **Real 1-Tap OAuth 2.0 PKCE (`S256`) for Official ChatGPT / OpenAI & OpenRouter**:
 *   - ChatGPT / OpenAI official sign-in launches Chrome Custom Tabs PKCE via `SolSkydiveLaunchActivity`
 *     and immediately powers Official Native Skydive plus Codex CLI / Web.
 *   - OpenRouter launches `openrouter.ai/auth`, persists encrypted PKCE state across process death,
 *     receives `solnext://auth/model-openrouter?code=...`, and exchanges for a live scoped token.
 * - **Rich Mainstream Official Providers (16 total)**: ChatGPT/OpenAI, OpenRouter, GitHub Copilot,
 *   Google Gemini, Claude/Anthropic, DeepSeek, xAI Grok, Qwen/Bailian, Kimi/Moonshot, Zhipu GLM,
 *   Volcengine Ark/Doubao, MiniMax, Mistral AI, Groq, Cloudflare Workers AI, and SiliconFlow —
 *   storing OAuth/API tokens encrypted via Android Keystore AES-256-GCM.
 */
class SolSubscriptionOAuthManager(context: Context? = null) {

    data class SubscriptionProviderSpec(
        val id: String,
        val name: String,
        val subtitle: String,
        val baseUrl: String,
        val defaultModel: String,
        val authPortalUrl: String,
        val supportsDirectPkce: Boolean = false,
        val badge: String = "订阅",
        val protocol: String = SolProviderGateway.PROTO_OPENAI,
        val nameEn: String = name,
        val subtitleEn: String = subtitle,
        val badgeEn: String = badge,
        val supportsOfficialSkydive: Boolean = false,
        val category: String = "global", // "direct_oauth" | "global" | "china"
    )

    data class PkceExchangeResult(
        val ok: Boolean,
        val message: String,
        val apiKey: String = "",
        val providerName: String = "OpenRouter 订阅",
        val baseUrl: String = "https://openrouter.ai/api/v1",
        val defaultModel: String = "google/gemini-2.5-flash",
    )

    private val pkceLock = Any()
    private val pkceCipher = SolLocalCipher(PKCE_CIPHER_ALIAS)
    @Volatile private var appContext: Context? = context?.applicationContext
    @Volatile private var pendingOpenRouterVerifier: String = ""
    @Volatile private var pendingOpenRouterIssuedAtMs: Long = 0L

    private fun resolvePrefs(context: Context? = null): SharedPreferences? {
        val ctx = (context ?: appContext)?.applicationContext ?: return null
        return runCatching { ctx.getSharedPreferences(PKCE_PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun savePendingPkceLocked(context: Context?, verifier: String, issuedAtMs: Long) {
        pendingOpenRouterVerifier = verifier
        pendingOpenRouterIssuedAtMs = issuedAtMs
        val prefs = resolvePrefs(context) ?: return
        if (verifier.isBlank() || issuedAtMs <= 0L) {
            prefs.edit()
                .remove(K_OPENROUTER_VERIFIER_ENC)
                .remove(K_OPENROUTER_VERIFIER_PLAIN)
                .remove(K_OPENROUTER_ISSUED_AT_MS)
                .commit()
            return
        }
        val enc = runCatching { pkceCipher.encryptStringToBase64(verifier) }.getOrNull().orEmpty()
        val editor = prefs.edit().remove(K_OPENROUTER_VERIFIER_PLAIN)
        if (enc.isNotBlank()) {
            editor.putLong(K_OPENROUTER_ISSUED_AT_MS, issuedAtMs)
                .putString(K_OPENROUTER_VERIFIER_ENC, enc)
        } else {
            // Fail closed: NEVER persist PKCE verifier in plaintext; keep only in-memory for this process.
            editor.remove(K_OPENROUTER_VERIFIER_ENC)
                .remove(K_OPENROUTER_ISSUED_AT_MS)
        }
        // Commit synchronously so Android process death during browser OAuth never loses encrypted PKCE state!
        editor.commit()
    }

    private fun loadPendingPkceLocked(context: Context?): Pair<String, Long> {
        if (pendingOpenRouterVerifier.isNotBlank() && pendingOpenRouterIssuedAtMs > 0L) {
            return pendingOpenRouterVerifier to pendingOpenRouterIssuedAtMs
        }
        val prefs = resolvePrefs(context) ?: return "" to 0L
        if (prefs.contains(K_OPENROUTER_VERIFIER_PLAIN)) {
            prefs.edit().remove(K_OPENROUTER_VERIFIER_PLAIN).apply()
        }
        val issued = prefs.getLong(K_OPENROUTER_ISSUED_AT_MS, 0L)
        val enc = prefs.getString(K_OPENROUTER_VERIFIER_ENC, "").orEmpty()
        val verifier = if (enc.isNotBlank()) {
            runCatching { pkceCipher.decryptStringFromBase64(enc) }.getOrNull().orEmpty()
        } else {
            ""
        }
        if (verifier.isNotBlank() && issued > 0L) {
            pendingOpenRouterVerifier = verifier
            pendingOpenRouterIssuedAtMs = issued
            return verifier to issued
        }
        return "" to 0L
    }

    /** Launches OpenRouter's official OAuth PKCE browser login with `solnext://auth/model-openrouter` callback. */
    fun launchOpenRouterPkceLogin(context: Context): Boolean {
        appContext = context.applicationContext
        val verifier = generatePkceVerifier()
        val challenge = computePkceChallengeS256(verifier)
        val nowMs = System.currentTimeMillis()
        synchronized(pkceLock) {
            savePendingPkceLocked(context, verifier, nowMs)
        }
        val authUrl = buildOpenRouterAuthUrl(challenge)
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
    }

    /** Exchanges the `?code=` returned by OpenRouter OAuth PKCE callback for a real scoped API key. */
    suspend fun exchangeOpenRouterPkceCode(
        code: String,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): PkceExchangeResult = withContext(Dispatchers.IO) {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            return@withContext PkceExchangeResult(false, "OpenRouter 授权回调缺少 code")
        }
        val verifier = synchronized(pkceLock) {
            val (v, issued) = loadPendingPkceLocked(context)
            if (!isPkceSessionValid(v, issued, nowMs)) {
                savePendingPkceLocked(context, "", 0L)
                ""
            } else {
                v
            }
        }
        if (verifier.isBlank()) {
            return@withContext PkceExchangeResult(false, "授权会话已超时，请重新点击 OpenRouter 一键订阅登录")
        }
        runCatching {
            val conn = (URL("https://openrouter.ai/api/v1/auth/keys").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 12_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val (status, resp) = try {
                val body = JSONObject()
                    .put("code", cleanCode)
                    .put("code_verifier", verifier)
                    .put("code_challenge_method", "S256")
                    .toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val codeStatus = conn.responseCode
                val bodyText = runCatching {
                    (if (codeStatus in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                codeStatus to bodyText
            } finally {
                runCatching { conn.disconnect() }
            }
            val json = runCatching { JSONObject(resp) }.getOrNull()
            val key = json?.optString("key").orEmpty().trim()
            if (status in 200..299 && key.isNotBlank()) {
                synchronized(pkceLock) { savePendingPkceLocked(context, "", 0L) }
                PkceExchangeResult(
                    ok = true,
                    message = "✓ OpenRouter 订阅 OAuth 授权成功，已自动添加并切换模型",
                    apiKey = key,
                )
            } else {
                PkceExchangeResult(false, "OpenRouter 授权换取密钥失败（HTTP $status）")
            }
        }.getOrElse { err ->
            PkceExchangeResult(false, "网络异常：${err.message ?: "请检查网络后重试"}")
        }
    }

    /** Opens the official subscription/OAuth authorization portal for any mainstream AI provider. */
    fun openProviderPortal(context: Context, spec: SubscriptionProviderSpec): Boolean =
        when (spec.id) {
            "chatgpt_plus" -> runCatching {
                ai.sol.next.skydive.SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = false)
                true
            }.getOrDefault(false)
            "openrouter" -> launchOpenRouterPkceLogin(context)
            else -> runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(spec.authPortalUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
        }

    companion object {
        const val OPENROUTER_CALLBACK_URI = "solnext://auth/model-openrouter"
        const val PKCE_SESSION_TTL_MS = 15L * 60L * 1000L
        private const val PKCE_PREFS_NAME = "sol_sub_oauth_pkce_v1"
        private const val PKCE_CIPHER_ALIAS = "sol-next-sub-oauth-pkce-aes"
        private const val K_OPENROUTER_VERIFIER_ENC = "openrouter_pkce_verifier_enc"
        private const val K_OPENROUTER_VERIFIER_PLAIN = "openrouter_pkce_verifier"
        private const val K_OPENROUTER_ISSUED_AT_MS = "openrouter_pkce_issued_at_ms"

        internal fun isPkceSessionValid(verifier: String, issuedAtMs: Long, nowMs: Long): Boolean =
            verifier.length >= 43 && issuedAtMs > 0L && (nowMs - issuedAtMs) in 0L..PKCE_SESSION_TTL_MS

        val PROVIDERS: List<SubscriptionProviderSpec> = listOf(
            SubscriptionProviderSpec(
                id = "chatgpt_plus",
                name = "ChatGPT / OpenAI 官方登录",
                subtitle = "一键浏览器 PKCE 官方登录，登录后直接支持并用于官方原生 Skydive 实时看屏与语音",
                baseUrl = "https://api.openai.com/v1",
                defaultModel = "gpt-5.3-codex",
                authPortalUrl = "https://auth.openai.com",
                supportsDirectPkce = true,
                badge = "一键官方登录 · Skydive",
                protocol = SolProviderGateway.PROTO_OPENAI,
                nameEn = "ChatGPT / OpenAI Official",
                subtitleEn = "1-tap PKCE browser sign-in — directly unlocks & powers Official Native Skydive live screen & voice",
                badgeEn = "1-Tap OAuth · Skydive",
                supportsOfficialSkydive = true,
                category = "direct_oauth",
            ),
            SubscriptionProviderSpec(
                id = "openrouter",
                name = "OpenRouter 官方登录",
                subtitle = "官方一键 OAuth 网页授权，免手动复制（聚合 Gemini / Claude / GPT / DeepSeek）",
                baseUrl = "https://openrouter.ai/api/v1",
                defaultModel = "google/gemini-2.5-flash",
                authPortalUrl = "https://openrouter.ai/auth",
                supportsDirectPkce = true,
                badge = "一键 OAuth",
                nameEn = "OpenRouter Official",
                subtitleEn = "1-tap OAuth web login with automatic callback (Gemini / Claude / GPT / DeepSeek)",
                badgeEn = "1-Tap OAuth",
                category = "direct_oauth",
            ),
            SubscriptionProviderSpec(
                id = "github_models",
                name = "GitHub Copilot / Models",
                subtitle = "GitHub 官方账号授权，支持 GPT-4o / Claude / DeepSeek 等主流模型",
                baseUrl = "https://models.inference.ai.azure.com",
                defaultModel = "gpt-4o-mini",
                authPortalUrl = "https://github.com/settings/tokens",
                badge = "GitHub 官方",
                nameEn = "GitHub Copilot / Models",
                subtitleEn = "Official GitHub account access for GPT-4o, Claude, DeepSeek, and more",
                badgeEn = "GitHub",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "google_ai",
                name = "Google Gemini / AI Studio",
                subtitle = "Google 官方账号登录 AI Studio，直连 Gemini 2.5 Pro / Flash",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                defaultModel = "gemini-2.5-flash",
                authPortalUrl = "https://aistudio.google.com/app/apikey",
                badge = "Google 官方",
                nameEn = "Google Gemini / AI Studio",
                subtitleEn = "Sign in with Google AI Studio for Gemini 2.5 Pro and Flash",
                badgeEn = "Google",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "claude_pro",
                name = "Claude / Anthropic 官方",
                subtitle = "Anthropic 官方控制台授权，原生支持 Claude Sonnet / Opus",
                baseUrl = "https://api.anthropic.com/v1",
                defaultModel = "claude-sonnet-4-20250514",
                authPortalUrl = "https://console.anthropic.com/settings/keys",
                badge = "Claude 官方",
                protocol = SolProviderGateway.PROTO_ANTHROPIC,
                nameEn = "Claude / Anthropic Official",
                subtitleEn = "Official Anthropic Console access for Claude Sonnet & Opus",
                badgeEn = "Claude",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "deepseek_official",
                name = "DeepSeek 官方账号",
                subtitle = "DeepSeek 官方开放平台直连，国内高速低延迟访问",
                baseUrl = "https://api.deepseek.com/v1",
                defaultModel = "deepseek-chat",
                authPortalUrl = "https://platform.deepseek.com/api_keys",
                badge = "DeepSeek",
                nameEn = "DeepSeek Official",
                subtitleEn = "Direct official DeepSeek API platform access",
                badgeEn = "DeepSeek",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "xai_grok",
                name = "xAI Grok 官方",
                subtitle = "xAI 官方控制台授权，直连 Grok 3 / Grok 3 Mini",
                baseUrl = "https://api.x.ai/v1",
                defaultModel = "grok-3-mini",
                authPortalUrl = "https://console.x.ai/",
                badge = "xAI",
                nameEn = "xAI Grok Official",
                subtitleEn = "Official xAI Console access for Grok 3 and Grok 3 Mini",
                badgeEn = "xAI",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "qwen_bailian",
                name = "通义千问 / 阿里云百炼",
                subtitle = "阿里云百炼官方账号直连，支持通义千问全系对话、视觉与生图",
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                defaultModel = "qwen-plus",
                authPortalUrl = "https://bailian.console.aliyun.com/?apiKey=1",
                badge = "通义官方",
                nameEn = "Qwen / Alibaba Cloud Bailian",
                subtitleEn = "Official Alibaba Cloud Bailian endpoint for Qwen chat, vision, and image models",
                badgeEn = "Qwen",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "kimi_moonshot",
                name = "Kimi / 月之暗面官方",
                subtitle = "月之暗面官方开放平台直连，支持 Kimi K2 长上下文推理",
                baseUrl = "https://api.moonshot.cn/v1",
                defaultModel = "kimi-k2-0711-preview",
                authPortalUrl = "https://platform.moonshot.cn/console/api-keys",
                badge = "Kimi",
                nameEn = "Kimi / Moonshot Official",
                subtitleEn = "Official Moonshot AI platform for Kimi K2 long-context reasoning",
                badgeEn = "Kimi",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "zhipu_glm",
                name = "智谱 GLM 官方",
                subtitle = "智谱 AI 开放平台官方接入，支持 GLM-4.5 系列对话与多模态",
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                defaultModel = "glm-4.5-flash",
                authPortalUrl = "https://open.bigmodel.cn/usercenter/apikeys",
                badge = "智谱 GLM",
                nameEn = "Zhipu GLM Official",
                subtitleEn = "Official Zhipu AI platform for GLM-4.5 chat and multimodal models",
                badgeEn = "GLM",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "volc_ark",
                name = "火山方舟 / 豆包官方",
                subtitle = "字节跳动火山方舟官方接入，支持豆包 Seed 系列大模型",
                baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                defaultModel = "doubao-seed-1-6-flash",
                authPortalUrl = "https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey",
                badge = "火山方舟",
                nameEn = "Volcengine Ark / Doubao",
                subtitleEn = "Official Volcengine Ark platform for Doubao Seed models",
                badgeEn = "Volcengine",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "minimax_official",
                name = "MiniMax 官方",
                subtitle = "MiniMax 官方开放平台直连，支持 MiniMax-M1 推理与多模态",
                baseUrl = "https://api.minimax.chat/v1",
                defaultModel = "MiniMax-M1",
                authPortalUrl = "https://platform.minimaxi.com/user-center/basic-information/interface-key",
                badge = "MiniMax",
                nameEn = "MiniMax Official",
                subtitleEn = "Official MiniMax platform for MiniMax-M1 reasoning and multimodal models",
                badgeEn = "MiniMax",
                category = "china",
            ),
            SubscriptionProviderSpec(
                id = "mistral_ai",
                name = "Mistral AI 官方",
                subtitle = "Mistral AI 官方控制台接入，支持 Mistral Medium / Large",
                baseUrl = "https://api.mistral.ai/v1",
                defaultModel = "mistral-medium-latest",
                authPortalUrl = "https://console.mistral.ai/api-keys",
                badge = "Mistral",
                nameEn = "Mistral AI Official",
                subtitleEn = "Official Mistral AI Console access for Mistral Medium & Large",
                badgeEn = "Mistral",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "groq_cloud",
                name = "Groq 官方",
                subtitle = "Groq LPU 官方高速推理平台，支持 Llama 3.3 70B 极速响应",
                baseUrl = "https://api.groq.com/openai/v1",
                defaultModel = "llama-3.3-70b-versatile",
                authPortalUrl = "https://console.groq.com/keys",
                badge = "Groq",
                nameEn = "Groq Official",
                subtitleEn = "Official Groq LPU ultra-fast inference for Llama 3.3 70B",
                badgeEn = "Groq",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "cloudflare_workers_ai",
                name = "Cloudflare Workers AI",
                subtitle = "全球边缘 GPU 官方推理接口（Llama 3.3 / QwQ / DeepSeek）",
                baseUrl = "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
                defaultModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                authPortalUrl = "https://dash.cloudflare.com/?to=/:account/ai/workers-ai",
                badge = "Cloudflare",
                nameEn = "Cloudflare Workers AI",
                subtitleEn = "Official Cloudflare global edge GPU inference (Llama 3.3 / QwQ / DeepSeek)",
                badgeEn = "Cloudflare",
                category = "global",
            ),
            SubscriptionProviderSpec(
                id = "deepseek_sub",
                name = "硅基流动 SiliconFlow",
                subtitle = "国内直连高速开放推理平台，支持主流开源旗舰模型",
                baseUrl = "https://api.siliconflow.cn/v1",
                defaultModel = "deepseek-ai/DeepSeek-V3",
                authPortalUrl = "https://cloud.siliconflow.cn/account/ak",
                badge = "硅基流动",
                nameEn = "SiliconFlow Official",
                subtitleEn = "Direct high-speed inference platform for mainstream open-weights models",
                badgeEn = "SiliconFlow",
                category = "china",
            ),
        )

        internal fun generatePkceVerifier(rng: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(32)
            rng.nextBytes(bytes)
            return base64UrlNoPad(bytes)
        }

        internal fun computePkceChallengeS256(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            return base64UrlNoPad(digest)
        }

        internal fun buildOpenRouterAuthUrl(challenge: String): String =
            "https://openrouter.ai/auth?callback_url=${java.net.URLEncoder.encode(OPENROUTER_CALLBACK_URI, "UTF-8")}" +
                "&code_challenge=$challenge&code_challenge_method=S256"

        private fun base64UrlNoPad(bytes: ByteArray): String =
            try {
                Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            } catch (_: Throwable) {
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            }
    }
}
