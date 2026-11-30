/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.settings

import ai.sol.next.kernel.SolNativeKernel
import android.content.Context
import java.io.FileNotFoundException
import java.util.Properties

/**
 * Runtime credential & distribution model configuration loader for Sol Next.
 *
 * Security hierarchy (v9.0.3+):
 *  1. **Native Rust Encrypted Vault (`libsol_kernel.so` ChaCha20 + HMAC-SHA256 + HKDF-SHA256)**:
 *     Zero plaintext keys in Git, DEX, resources, or `assets/`. Unsealed on-demand inside Rust
 *     after verifying procfs package identity, APK Sig Block v2/v3 signing certificate SHA-256,
 *     and anti-debug/anti-Frida guards.
 *  2. **Legacy / Test Properties Fallback**:
 *     Used only in JVM unit tests (`setForTest`) or local developer builds where `sol-models.properties`
 *     is explicitly injected. Production v9.0.3 Public & Private APKs ship ZERO plaintext key files!
 */
object SolModelCredentials {
    private const val ASSET_FILE = "sol-models.properties"
    private const val KEY_DEEPSEEK_MAIN = "main"
    private const val KEY_ROUTER_TOKEN = "router"
    private const val KEY_VOICE_APP_ID = "voiceAppId"
    private const val KEY_VOICE_ACCESS_KEY = "voiceAccessKey"
    private const val KEY_DECISION = "decision"
    private const val KEY_BRAVE_SEARCH = "braveApiKey"

    const val CHAT_MODEL = "deepseek-flash"
    const val CHAT_URL = "https://api.deepseek.com/v1"
    const val DEFAULT_DEEPSEEK_EFFORT = "low"
    const val ROUTER_AUTO = "sol-auto"
    const val ROUTER_VISION = "sol-vision"
    const val ROUTER_FAST = "sol-fast"
    const val ROUTER_CODE = "sol-code"
    const val ROUTER_PRO = "sol-pro"
    const val DECISION_MODEL = "jev-1.13"
    const val DECISION_URL = "https://www.codex2api.com/v1/systemone"

    data class CatalogModel(
        val id: String,
        val label: String,
        val contextTokens: Int,
        val supportsVision: Boolean = true,
        val supportsTools: Boolean = true,
    )

    val OFFICIAL_CLOUD_CATALOG: List<CatalogModel> = listOf(
        CatalogModel(CHAT_MODEL, "DeepSeek V4.1 Flash (主力直连)", 1_000_000),
        CatalogModel(ROUTER_AUTO, "Sol RouteX · 自动路由", 1_000_000),
        CatalogModel(ROUTER_FAST, "Sol RouteX · 极速通道", 1_000_000),
        CatalogModel(ROUTER_VISION, "Sol RouteX · 视觉专精", 1_000_000),
        CatalogModel(ROUTER_CODE, "Sol RouteX · 代码专精", 400_000),
        CatalogModel(ROUTER_PRO, "Sol RouteX · 旗舰推理", 400_000),
        CatalogModel("grok-4.20-0309-non-reasoning", "Grok 4.20 Fast", 256_000),
        CatalogModel("gemini-3.1-flash-lite", "Gemini 3.1 Flash Lite", 1_000_000),
        CatalogModel("gpt-6.2-sol", "GPT-6.2 Sol", 400_000),
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var props: Properties? = null

    @Volatile
    private var assetsChecked: Boolean = false

    /** Zero-I/O `< 0.01ms` context binding for `Application.onCreate()` main thread. */
    fun bindContext(context: Context) {
        appContext = context.applicationContext
    }

    fun load(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (assetsChecked) return
        val loaded = try {
            app.assets.open(ASSET_FILE).use { stream ->
                Properties().apply { load(stream) }
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: Throwable) {
            null
        }
        props = loaded
        assetsChecked = true
    }

    private fun readSlot(slot: Int, propKey: String): String {
        // Explicit unit-test / local-dev properties override when set
        val fromProp = props?.getProperty(propKey)?.trim().orEmpty()
        if (fromProp.isNotEmpty()) return fromProp
        // Production path: unseal on demand directly from Rust native encrypted vault
        val ctx = appContext ?: return ""
        val vaultVal = SolNativeKernel.unsealVaultSlot(ctx, slot)?.trim().orEmpty()
        if (vaultVal.isNotEmpty()) return vaultVal
        if (!assetsChecked) {
            load(ctx)
            return props?.getProperty(propKey)?.trim().orEmpty()
        }
        return ""
    }

    fun isUsingNativeVault(): Boolean = SolNativeKernel.hasNativeVault()

    fun deepseekApiKey(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_DEEPSEEK_MAIN, KEY_DEEPSEEK_MAIN)

    fun routerToken(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_ROUTER_TOKEN, KEY_ROUTER_TOKEN)

    fun voiceAppId(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_VOICE_APP_ID, KEY_VOICE_APP_ID)

    fun voiceAccessKey(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_VOICE_ACCESS_KEY, KEY_VOICE_ACCESS_KEY)

    fun decisionApiKey(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_DECISION_KEY, KEY_DECISION)

    fun braveApiKey(): String =
        readSlot(SolNativeKernel.VAULT_SLOT_BRAVE_API_KEY, KEY_BRAVE_SEARCH)

    fun hasDeepseekKey(): Boolean = deepseekApiKey().isNotBlank()

    fun hasRouterToken(): Boolean = routerToken().isNotBlank()

    fun hasBundledVoiceCredentials(): Boolean =
        voiceAppId().isNotBlank() && voiceAccessKey().isNotBlank()

    fun hasDecisionKey(): Boolean = decisionApiKey().isNotBlank()

    fun hasBraveSearchKey(): Boolean = braveApiKey().isNotBlank()

    fun bundledVoicePair(): Pair<String, String>? {
        val id = voiceAppId()
        val key = voiceAccessKey()
        return if (id.isNotBlank() && key.isNotBlank()) id to key else null
    }

    fun summaryLine(): String {
        val parts = mutableListOf<String>()
        val vaultTag = if (isUsingNativeVault()) " · 原生加密" else ""
        parts += "DeepSeek-Flash ${if (hasDeepseekKey()) "✓$vaultTag" else "✗"}"
        parts += "Sol-RouteX ${if (hasRouterToken()) "✓" else "✗"}"
        parts += "AI电话实时语音 ${if (hasBundledVoiceCredentials()) "✓" else "✗"}"
        return parts.joinToString(" · ")
    }

    /** Hook for unit tests to inject synthetic properties without touching real secrets. */
    fun setForTest(properties: Properties?) {
        props = properties
    }
}
