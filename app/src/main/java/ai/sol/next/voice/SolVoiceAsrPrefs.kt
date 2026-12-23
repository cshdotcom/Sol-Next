/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * BYOK Cloud ASR configuration supporting 6 SOTA cloud providers + zero-config Android native fallback.
 */
data class VoiceAsrConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val provider: SolAsrProvider = SolAsrProvider.SYSTEM_NATIVE,
    val language: String = "zh",
) {
    val configured: Boolean
        get() = when (provider) {
            SolAsrProvider.SYSTEM_NATIVE -> false
            SolAsrProvider.SOL_FREE_CLOUD -> true
            SolAsrProvider.CUSTOM_OPENAI_COMPAT -> baseUrl.isNotBlank() && apiKey.isNotBlank()
            else -> apiKey.isNotBlank()
        }

    val effectiveEndpoint: String
        get() = baseUrl.trim().ifBlank { provider.defaultEndpoint }

    val effectiveModel: String
        get() = model.trim().ifBlank { provider.defaultModel }

    override fun toString(): String =
        "VoiceAsrConfig(provider=$provider, baseUrl=$effectiveEndpoint, model=$effectiveModel, lang=$language, key=${if (apiKey.isBlank()) "none" else "***"})"
}

/** Voice-owned encrypted store for the BYOK Cloud ASR provider & credentials (Android KeyStore AES-GCM). */
class SolVoiceAsrPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val cipher by lazy { SolLocalCipher("sol-next-voice-asr-aes") }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<VoiceAsrConfig> = _state.asStateFlow()

    /** Backwards-compatible save overload for OpenAI-compatible URL + API key + optional model. */
    fun save(baseUrl: String, apiKey: String, model: String = ""): Boolean {
        val url = SolCloudAsrClient.normalizeBaseUrl(baseUrl)
        val key = apiKey.trim()
        if (url.isBlank() || key.isBlank() || !SolCloudAsrClient.isAllowedAsrUrl(url)) return false
        val inferred = SolAsrProvider.inferFromUrl(url)
        val provider = if (inferred == SolAsrProvider.SYSTEM_NATIVE) SolAsrProvider.CUSTOM_OPENAI_COMPAT else inferred
        return saveProvider(
            provider = provider,
            apiKey = key,
            baseUrl = url,
            model = model.trim(),
            language = _state.value.language,
        )
    }

    /** Persists a full BYOK Cloud ASR provider configuration (or switches back to [SolAsrProvider.SYSTEM_NATIVE]). */
    fun saveProvider(
        provider: SolAsrProvider,
        apiKey: String,
        baseUrl: String = provider.defaultEndpoint,
        model: String = provider.defaultModel,
        language: String = "zh",
    ): Boolean {
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(language)
        if (provider == SolAsrProvider.SYSTEM_NATIVE || provider == SolAsrProvider.SOL_FREE_CLOUD) {
            prefs.edit()
                .putString(K_PROVIDER, provider.id)
                .putString(K_LANGUAGE, cleanLang)
                .remove(K_URL)
                .remove(K_KEY)
                .remove(K_MODEL)
                .apply()
            _state.value = VoiceAsrConfig(
                baseUrl = provider.defaultEndpoint,
                apiKey = "",
                model = provider.defaultModel,
                provider = provider,
                language = cleanLang,
            )
            return true
        }
        val effectiveUrl = baseUrl.trim().ifBlank { provider.defaultEndpoint }
        val key = apiKey.trim()
        if (effectiveUrl.isBlank() || key.isBlank() || !SolCloudAsrClient.isAllowedAsrUrl(effectiveUrl)) return false
        val cleanModel = model.trim().ifBlank { provider.defaultModel }
        val enc = runCatching {
            Base64.encodeToString(cipher.encrypt(key.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }.getOrNull() ?: return false

        prefs.edit()
            .putString(K_PROVIDER, provider.id)
            .putString(K_URL, effectiveUrl)
            .putString(K_KEY, enc)
            .putString(K_MODEL, cleanModel)
            .putString(K_LANGUAGE, cleanLang)
            .apply()
        _state.value = VoiceAsrConfig(
            baseUrl = effectiveUrl,
            apiKey = key,
            model = cleanModel,
            provider = provider,
            language = cleanLang,
        )
        return true
    }

    fun setLanguage(language: String) {
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(language)
        prefs.edit().putString(K_LANGUAGE, cleanLang).apply()
        _state.value = _state.value.copy(language = cleanLang)
    }

    fun clear() {
        prefs.edit().clear().apply()
        _state.value = VoiceAsrConfig()
    }

    private fun load(): VoiceAsrConfig {
        val savedProviderRaw = prefs.getString(K_PROVIDER, "").orEmpty()
        val url = prefs.getString(K_URL, "").orEmpty()
        val enc = prefs.getString(K_KEY, "").orEmpty()
        val model = prefs.getString(K_MODEL, "").orEmpty()
        val language = SolCloudAsrEngine.normalizeLanguageCode(prefs.getString(K_LANGUAGE, "zh"))

        val provider = if (savedProviderRaw.isNotBlank()) {
            SolAsrProvider.fromId(savedProviderRaw)
        } else if (url.isNotBlank()) {
            SolAsrProvider.inferFromUrl(url)
        } else {
            SolAsrProvider.SYSTEM_NATIVE
        }

        if (provider == SolAsrProvider.SYSTEM_NATIVE || provider == SolAsrProvider.SOL_FREE_CLOUD) {
            return VoiceAsrConfig(
                baseUrl = provider.defaultEndpoint,
                model = provider.defaultModel,
                provider = provider,
                language = language,
            )
        }
        val effectiveUrl = url.ifBlank { provider.defaultEndpoint }
        if (effectiveUrl.isBlank() || enc.isBlank() || !SolCloudAsrClient.isAllowedAsrUrl(effectiveUrl)) {
            return VoiceAsrConfig(provider = SolAsrProvider.SYSTEM_NATIVE, language = language)
        }
        val key = runCatching {
            cipher.decrypt(Base64.decode(enc, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }.getOrDefault("")
        if (key.isBlank()) {
            return VoiceAsrConfig(provider = SolAsrProvider.SYSTEM_NATIVE, language = language)
        }
        return VoiceAsrConfig(
            baseUrl = effectiveUrl,
            apiKey = key,
            model = model.ifBlank { provider.defaultModel },
            provider = provider,
            language = language,
        )
    }

    private companion object {
        const val PREFS = "sol_next_voice_asr"
        const val K_PROVIDER = "asr_provider_v2"
        const val K_URL = "asr_base_url"
        const val K_KEY = "asr_key_enc_v1"
        const val K_MODEL = "asr_model"
        const val K_LANGUAGE = "asr_language"
    }
}
