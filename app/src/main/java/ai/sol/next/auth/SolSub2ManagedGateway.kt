/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Built-In Sub2API Managed Gateway)
 */

package ai.sol.next.auth

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.settings.SolSettingsStore
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Sub2ManagedState(
    val serverReady: Boolean = false,
    val provisioned: Boolean = false,
    val baseUrl: String = "",
    val activeModel: String = "",
    val availableModels: List<String> = emptyList(),
    val quotaLabel: String = "",
    val planName: String = "Sol 聚合网关",
    val syncing: Boolean = false,
    val statusNote: String = "聚合网关架构已就绪 · 本地待命（暂不自动连接后端服务，可随时手动接入）",
)

/**
 * **Sol Next v9.5.0 — Pre-Built Sub2API Managed API Service Layer (`SolSub2ManagedGateway`)**
 *
 * Pre-integrates the full Sub2API multi-protocol gateway stack (OpenAI Chat / OpenAI Responses /
 * Anthropic Messages + `/v1/models` live discovery + billing quota sync):
 *  1. **Zero-Rebuild Cloud Provisioning**: Automatically queries `GET {authBaseUrl}/sub2/entitlement`
 *     with the signed-in user's session token. The moment the owner enables hosted Sub2API service
 *     on the backend, every v9.5.0 client automatically activates managed models & quota with 0 updates!
 *  2. **1-Tap Self-Hosted Sub2API Binding**: Users can also bind any custom Sub2API URL + Key
 *     (automatically creating/updating a KeyStore-encrypted `PROTO_SUB2API` profile in [SolSettingsStore]).
 */
class SolSub2ManagedGateway(
    context: Context,
    private val settings: SolSettingsStore,
    private val authBaseUrl: String = SolAccountAuthManager.DEFAULT_AUTH_BASE_URL,
) {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(Sub2ManagedState())
    val state: StateFlow<Sub2ManagedState> = _state.asStateFlow()

    init {
        scope.launch {
            val savedUrl = prefs.getString(K_BASE_URL, "").orEmpty()
            val savedModel = prefs.getString(K_MODEL, "").orEmpty()
            val savedQuota = prefs.getString(K_QUOTA, "").orEmpty()
            if (savedUrl.isNotBlank()) {
                _state.update {
                    it.copy(
                        serverReady = true,
                        provisioned = true,
                        baseUrl = savedUrl,
                        activeModel = savedModel,
                        quotaLabel = savedQuota,
                        statusNote = "已绑定聚合网关：$savedUrl",
                    )
                }
            }
        }
    }

    /** Cloud entitlement sync is intentionally disabled by default (`AUTO_CLOUD_SYNC_ENABLED = false`). */
    suspend fun syncAccountEntitlement(sessionToken: String): Boolean = withContext(Dispatchers.IO) {
        if (!AUTO_CLOUD_SYNC_ENABLED || sessionToken.isBlank()) {
            _state.update {
                it.copy(
                    syncing = false,
                    statusNote = if (it.provisioned) "已绑定聚合网关：${it.baseUrl}" else "聚合网关已就绪 · 暂未连接后端服务",
                )
            }
            return@withContext false
        }
        _state.update { it.copy(syncing = true) }
        val url = "${authBaseUrl.trimEnd('/')}/sub2/entitlement"
        val result = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $sessionToken")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            }
        }.getOrNull()

        if (result == null || result["enabled"]?.jsonPrimitive?.booleanOrNull != true) {
            _state.update {
                it.copy(
                    syncing = false,
                    statusNote = if (it.provisioned) "已连接聚合网关：${it.baseUrl}" else "聚合网关已就绪 · 支持接入官方或自建服务",
                )
            }
            return@withContext false
        }

        val base = SolProviderGateway.normalizeGatewayBaseUrl(result["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val apiKey = result["api_key"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val defaultModel = result["default_model"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().ifBlank { "claude-sonnet-4-5" }
        val models = result["models"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
        val quota = result["quota_label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val plan = result["plan_name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Sol Sub2 云端服务" }

        if (base.isNotBlank() && apiKey.isNotBlank()) {
            bindSub2Gateway(
                baseUrl = base,
                apiKey = apiKey,
                modelId = defaultModel,
                displayName = plan,
                activateImmediately = false,
                knownModels = models,
                quotaLabel = quota,
            )
            _state.update { it.copy(syncing = false, serverReady = true) }
            return@withContext true
        }
        _state.update { it.copy(syncing = false) }
        false
    }

    /** Binds a Sub2API gateway (managed or self-hosted), discovers live models & billing quota, and persists cleanly. */
    suspend fun bindSub2Gateway(
        baseUrl: String,
        apiKey: String,
        modelId: String = "",
        displayName: String = "Sol Sub2 聚合网关",
        activateImmediately: Boolean = true,
        knownModels: List<String> = emptyList(),
        quotaLabel: String = "",
    ): Result<Sub2ManagedState> = withContext(Dispatchers.IO) {
        val normUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
        // Match ONLY the managed Sub2API profile ID (never hijack an unrelated user-created Sub2API profile!).
        val existingSub2 = settings.customModelProfiles.value.firstOrNull {
            it.id == MANAGED_SUB2_PROFILE_ID
        }
        // Preserve existing stored key when apiKey is blank during an update.
        val cleanKey = apiKey.trim().ifBlank {
            existingSub2?.apiKey?.trim()?.takeIf { it.isNotBlank() }
                ?: unseal(prefs.getString(K_KEY_ENC, "").orEmpty()).trim()
        }
        if (normUrl.isBlank() || cleanKey.length < 6) {
            return@withContext Result.failure(IllegalArgumentException("请输入有效的聚合网关服务器地址与 API Key"))
        }
        _state.update { it.copy(syncing = true, statusNote = "正在同步聚合网关模型目录与额度…") }
        val discovered = knownModels.ifEmpty {
            runCatching {
                SolProviderGateway.fetchGatewayModels(normUrl, cleanKey, SolProviderGateway.PROTO_SUB2API).models
            }.getOrDefault(emptyList())
        }
        val billing = quotaLabel.ifBlank {
            runCatching {
                val q = SolProviderGateway.probeGatewayBalance(normUrl, cleanKey)
                if (q.available) q.summary else ""
            }.getOrDefault("")
        }
        val chosenModel = modelId.trim().ifBlank {
            discovered.firstOrNull { it.contains("claude", true) || it.contains("gpt", true) || it.contains("deepseek", true) }
                ?: discovered.firstOrNull()
                ?: existingSub2?.modelId?.takeIf { it.isNotBlank() }
                ?: "claude-sonnet-4-5"
        }
        val cleanName = displayName.trim().ifBlank { "Sol Sub2 聚合网关" }
        if (existingSub2 != null) {
            settings.updateCustomModelProfile(
                profileId = MANAGED_SUB2_PROFILE_ID,
                displayName = cleanName,
                baseUrl = normUrl,
                modelId = chosenModel,
                apiKey = cleanKey,
                protocol = SolProviderGateway.PROTO_SUB2API,
                cachedModels = discovered.take(30),
                activateNow = activateImmediately,
            )
        } else {
            settings.addCustomModelProfile(
                displayName = cleanName,
                baseUrl = normUrl,
                modelId = chosenModel,
                apiKey = cleanKey,
                activateNow = activateImmediately,
                protocol = SolProviderGateway.PROTO_SUB2API,
                cachedModels = discovered.take(30),
                explicitId = MANAGED_SUB2_PROFILE_ID,
            )
        }
        // Mirror managed Sub2API gateway cleanly into CC-Switch without overriding Settings active custom profile.
        runCatching {
            val solApp = appContext as? ai.sol.next.SolNextApp
            solApp?.ccSwitch?.upsertProfile(
                id = "relay_sub2api",
                name = cleanName,
                kind = "sub2api",
                category = "all",
                baseUrl = normUrl,
                protocol = SolProviderGateway.PROTO_SUB2API,
                apiKey = cleanKey,
                chatModel = chosenModel,
                imageModel = "",
                videoModel = "",
                activateFor = "",
            )
        }
        val sealedKey = seal(cleanKey)
        val editor = prefs.edit()
            .putString(K_BASE_URL, normUrl)
            .putString(K_MODEL, chosenModel)
            .putString(K_QUOTA, billing)
        if (sealedKey.isNotBlank()) {
            editor.putString(K_KEY_ENC, sealedKey)
        }
        editor.apply()
        val next = Sub2ManagedState(
            serverReady = true,
            provisioned = true,
            baseUrl = normUrl,
            activeModel = chosenModel,
            availableModels = discovered.take(30),
            quotaLabel = billing.ifBlank { if (discovered.isNotEmpty()) "已发现 ${discovered.size} 个模型" else "已连接聚合网关" },
            planName = cleanName,
            syncing = false,
            statusNote = "✓ 聚合网关已就绪（模型：$chosenModel）",
        )
        _state.value = next
        Result.success(next)
    }

    private fun getOrCreateKey(): SecretKey = synchronized(keystoreLock) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        gen.generateKey()
    }

    private fun seal(plain: String): String = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        "${Base64.encodeToString(c.iv, Base64.NO_WRAP)}.${Base64.encodeToString(ct, Base64.NO_WRAP)}"
    }.getOrDefault("")

    private fun unseal(sealed: String): String = runCatching {
        val parts = sealed.trim().split('.')
        if (parts.size != 2) return ""
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct), Charsets.UTF_8)
    }.getOrDefault("")

    companion object {
        private val keystoreLock = Any()
        private const val AUTO_CLOUD_SYNC_ENABLED = false
        const val MANAGED_SUB2_PROFILE_ID = "sol_managed_sub2api"
        private const val PREFS = "sol_sub2_managed_v1"
        private const val K_BASE_URL = "sub2_base_url"
        private const val K_KEY_ENC = "sub2_key_enc"
        private const val K_MODEL = "sub2_model"
        private const val K_QUOTA = "sub2_quota"
        private const val KEY_ALIAS = "sol_next_sub2_managed_aes_v1"
    }
}
