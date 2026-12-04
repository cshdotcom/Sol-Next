/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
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
 * - **Real 1-Tap OAuth 2.0 PKCE (`S256`) for OpenRouter**: launches browser `openrouter.ai/auth`,
 *   persists the PKCE verifier + timestamp in SharedPreferences so Android process death never
 *   breaks callback exchange, receives `solnext://auth/model-openrouter?code=...`, and exchanges
 *   the PKCE code for a live scoped OpenRouter token with ZERO manual copy-paste!
 * - **Mainstream AI Subscription Providers**: Google Gemini / AI Studio, ChatGPT Plus / Pro,
 *   Claude Pro / Max, GitHub Copilot / Models (free tier with GitHub account!), DeepSeek, Kimi,
 *   and SiliconFlow — launching each provider's official sign-in / token authorization portal and
 *   storing the resulting OAuth/Subscription token encrypted via Android Keystore AES-256-GCM.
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
        if (spec.supportsDirectPkce && spec.id == "openrouter") {
            launchOpenRouterPkceLogin(context)
        } else {
            runCatching {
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
                id = "openrouter",
                name = "OpenRouter 订阅",
                subtitle = "官方一键 OAuth 网页授权，免手动复制（聚合 Gemini / Claude / GPT / DeepSeek）",
                baseUrl = "https://openrouter.ai/api/v1",
                defaultModel = "google/gemini-2.5-flash",
                authPortalUrl = "https://openrouter.ai/auth",
                supportsDirectPkce = true,
                badge = "一键OAuth",
            ),
            SubscriptionProviderSpec(
                id = "github_models",
                name = "GitHub Copilot / Models",
                subtitle = "GitHub 账号免费/订阅额度，支持 GPT-4o / Claude / DeepSeek",
                baseUrl = "https://models.inference.ai.azure.com",
                defaultModel = "gpt-4o-mini",
                authPortalUrl = "https://github.com/settings/tokens",
                badge = "免费订阅",
            ),
            SubscriptionProviderSpec(
                id = "google_ai",
                name = "Google Gemini Pro 订阅",
                subtitle = "Google 账号 AI Studio / Gemini 订阅授权接入",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                defaultModel = "gemini-2.5-flash",
                authPortalUrl = "https://aistudio.google.com/app/apikey",
                badge = "Google",
            ),
            SubscriptionProviderSpec(
                id = "chatgpt_plus",
                name = "ChatGPT Plus / OpenAI 订阅",
                subtitle = "ChatGPT / OpenAI 订阅直连 · OAuth 访问令牌接入",
                baseUrl = "https://api.openai.com/v1",
                defaultModel = "gpt-4o-mini",
                authPortalUrl = "https://platform.openai.com/api-keys",
                badge = "OpenAI",
            ),
            SubscriptionProviderSpec(
                id = "claude_pro",
                name = "Claude Pro / Max 订阅",
                subtitle = "Anthropic 订阅账号 OAuth Token 接入",
                baseUrl = "https://api.anthropic.com/v1",
                defaultModel = "claude-sonnet-4-20250514",
                authPortalUrl = "https://console.anthropic.com/settings/keys",
                badge = "Claude",
                protocol = SolProviderGateway.PROTO_ANTHROPIC,
            ),
            SubscriptionProviderSpec(
                id = "cloudflare_workers_ai",
                name = "Cloudflare Workers AI",
                subtitle = "全球边缘 GPU 推理（每日免费额度 · Llama 3.3 / QwQ / DeepSeek）",
                baseUrl = "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1",
                defaultModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
                authPortalUrl = "https://dash.cloudflare.com/?to=/:account/ai/workers-ai",
                badge = "边缘 AI",
            ),
            SubscriptionProviderSpec(
                id = "deepseek_sub",
                name = "DeepSeek / 硅基流动账号",
                subtitle = "国内直连极速订阅账号接入",
                baseUrl = "https://api.siliconflow.cn/v1",
                defaultModel = "deepseek-ai/DeepSeek-V3",
                authPortalUrl = "https://cloud.siliconflow.cn/account/ak",
                badge = "国内直连",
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
