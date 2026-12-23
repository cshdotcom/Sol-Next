/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0)
 */

package ai.sol.next.voice

import ai.sol.next.calls.CallVoiceProtocol
import ai.sol.next.calls.OpenAiCallProtocol
import ai.sol.next.calls.VolcRealtimeConfig
import ai.sol.next.calls.VolcRealtimeProtocol
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.URI
import java.util.Locale

/**
 * User-selectable Realtime Voice Engine operating mode:
 * - [AUTO]: Intelligent cascade (Custom Realtime API -> BYOK Cloud SOTA ASR -> Android Native SpeechRecognizer + System TTS).
 * - [LOCAL_ONLY]: Forces zero-API-key native mode (Acoustic DSP VAD + Android Built-In SpeechRecognizer + Android Built-In TTS).
 * - [CUSTOM_REALTIME_API]: Connects directly to user's custom Realtime WebSocket API (OpenAI Realtime, Qwen-Omni-Realtime, Volcengine Duplex, or any compatible relay).
 */
enum class SolVoiceEngineMode(val id: String, val labelZh: String, val subtitleZh: String) {
    AUTO("auto", "智能极速优选", "优先使用已配语音 API，未配置时默认使用内置免费云端语音，断网自动回退本地"),
    LOCAL_ONLY("local_only", "免配系统语音", "仅使用手机本地与系统内置语音，不走云端语音服务"),
    CUSTOM_REALTIME_API("custom_realtime", "自定义实时语音 API", "直连 OpenAI Realtime / 通义千问 Omni / 豆包全双工或任意中转"),
    ;

    companion object {
        fun fromId(raw: String?): SolVoiceEngineMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/**
 * TTS synthesis engine provider:
 * - [SYSTEM_BUILTIN] (default): Android native `TextToSpeech` with smart ZH/EN local voice selection & sentence-chunked `QUEUE_ADD` streaming (`< 200ms` latency, 0 MB model weight).
 * - [OPENAI_COMPAT_TTS]: Optional BYOK Cloud TTS over `/v1/audio/speech` (OpenAI, SiliconFlow CosyVoice, self-hosted relays), with seamless fallback to system TTS.
 * - [DOUBAO_TTS]: Optional BYOK ByteDance / Doubao Cloud TTS, with seamless fallback to system TTS.
 */
enum class SolTtsProvider(val id: String, val labelZh: String, val subtitleZh: String) {
    SYSTEM_BUILTIN("system_builtin", "系统内置语音合成（默认推荐）", "零体积、免 API Key、按句流式播报，首句延迟 < 200ms"),
    OPENAI_COMPAT_TTS("openai_compat_tts", "OpenAI 兼容云端 TTS", "支持 OpenAI / SiliconFlow CosyVoice / 自建 /v1/audio/speech，失败自动回退系统语音"),
    DOUBAO_TTS("doubao_tts", "豆包 / 火山云端 TTS", "支持豆包云端高自然度语音合成，断网自动回退系统语音"),
    ;

    companion object {
        fun fromId(raw: String?): SolTtsProvider =
            entries.firstOrNull {
                it.id.equals(raw?.trim(), ignoreCase = true) ||
                    it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: SYSTEM_BUILTIN
    }
}

data class SolRealtimeVoiceConfig(
    val engineMode: SolVoiceEngineMode = SolVoiceEngineMode.AUTO,
    val protocol: CallVoiceProtocol = CallVoiceProtocol.OPENAI_REALTIME,
    val wsEndpoint: String = OpenAiCallProtocol.ENDPOINT,
    val apiKey: String = "",
    val volcAppId: String = "",
    val model: String = OpenAiCallProtocol.MODEL,
    val voice: String = OpenAiCallProtocol.VOICE,
    val wakeWordEnabled: Boolean = false,
    val wakePhrase: String = DEFAULT_WAKE_PHRASE,
    val wakeOneShotEnabled: Boolean = true,
    val wakeBluetoothMicEnabled: Boolean = true,
    val wakeSensitivity: Float = DEFAULT_WAKE_SENSITIVITY,
    // SOTA Cloud BYOK ASR settings
    val asrProvider: SolAsrProvider = SolAsrProvider.SYSTEM_NATIVE,
    val asrBaseUrl: String = "",
    val asrApiKey: String = "",
    val asrModel: String = "",
    val asrLanguage: String = "zh",
    // Android Built-In TTS (default) + Optional BYOK Cloud TTS settings
    val cloudTtsEnabled: Boolean = false,
    val cloudTtsProvider: SolTtsProvider = SolTtsProvider.SYSTEM_BUILTIN,
    val cloudTtsBaseUrl: String = DEFAULT_CLOUD_TTS_BASE_URL,
    val cloudTtsApiKey: String = "",
    val cloudTtsModel: String = DEFAULT_CLOUD_TTS_MODEL,
    val cloudTtsVoice: String = DEFAULT_CLOUD_TTS_VOICE,
    val ttsSpeechRate: Float = DEFAULT_TTS_SPEECH_RATE,
    val ttsPitch: Float = DEFAULT_TTS_PITCH,
    // Zero-config built-in Free Cloud Voice (ASR + Natural Neural TTS), enabled by default in AUTO mode
    val freeCloudVoiceEnabled: Boolean = true,
) {
    val useBuiltInFreeCloudVoice: Boolean
        get() = freeCloudVoiceEnabled && engineMode != SolVoiceEngineMode.LOCAL_ONLY

    val customRealtimeConfigured: Boolean
        get() = when (protocol) {
            CallVoiceProtocol.OPENAI_REALTIME ->
                isAllowedRealtimeWsUrl(wsEndpoint) && apiKey.trim().length >= 8
            CallVoiceProtocol.VOLC_DUPLEX ->
                isAllowedRealtimeWsUrl(wsEndpoint) && volcAppId.trim().isNotEmpty() && apiKey.trim().length >= 8
        }

    val hasCloudAsrConfigured: Boolean
        get() = when (asrProvider) {
            SolAsrProvider.SYSTEM_NATIVE, SolAsrProvider.SOL_FREE_CLOUD -> false
            SolAsrProvider.CUSTOM_OPENAI_COMPAT -> asrBaseUrl.isNotBlank() && asrApiKey.isNotBlank()
            else -> asrApiKey.isNotBlank()
        }

    val hasCloudTtsConfigured: Boolean
        get() = cloudTtsEnabled &&
            engineMode != SolVoiceEngineMode.LOCAL_ONLY &&
            cloudTtsProvider != SolTtsProvider.SYSTEM_BUILTIN &&
            SolCloudAsrClient.isAllowedAsrUrl(cloudTtsBaseUrl) &&
            cloudTtsApiKey.trim().isNotEmpty()

    fun toVoiceAsrConfig(): VoiceAsrConfig {
        val effectiveAsrKey = if (
            asrProvider == SolAsrProvider.DOUBAO_STREAMING &&
            asrApiKey.isNotBlank() &&
            !asrApiKey.contains(':') &&
            !asrApiKey.contains('|') &&
            volcAppId.isNotBlank()
        ) {
            "${volcAppId.trim()}:${asrApiKey.trim()}"
        } else {
            asrApiKey
        }
        return VoiceAsrConfig(
            baseUrl = asrBaseUrl.ifBlank { asrProvider.defaultEndpoint },
            apiKey = effectiveAsrKey,
            model = asrModel.ifBlank { asrProvider.defaultModel },
            provider = asrProvider,
            language = asrLanguage,
        )
    }

    override fun toString(): String =
        "SolRealtimeVoiceConfig(mode=$engineMode, proto=$protocol, endpoint=$wsEndpoint, model=$model, voice=$voice, key=${if (apiKey.isBlank()) "none" else "***"}, asr=$asrProvider/${if (asrApiKey.isBlank()) "none" else "***"}, cloudTts=$cloudTtsEnabled/$cloudTtsProvider/${if (cloudTtsApiKey.isBlank()) "none" else "***"}, wake=$wakeWordEnabled/$wakePhrase, btMic=$wakeBluetoothMicEnabled, sens=$wakeSensitivity)"

    companion object {
        const val DEFAULT_WAKE_PHRASE = "Hi, 阿比比"
        const val DEFAULT_WAKE_SENSITIVITY = 0.25f
        const val WAKE_SENSITIVITY_HIGH = 0.15f
        const val WAKE_SENSITIVITY_BALANCED = 0.25f
        const val WAKE_SENSITIVITY_STRICT = 0.38f

        const val DEFAULT_CLOUD_TTS_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_CLOUD_TTS_MODEL = "gpt-4o-mini-tts"
        const val DEFAULT_CLOUD_TTS_VOICE = "alloy"
        const val DEFAULT_TTS_SPEECH_RATE = 1.08f
        const val DEFAULT_TTS_PITCH = 1.0f

        data class RealtimePreset(
            val id: String,
            val label: String,
            val protocol: CallVoiceProtocol,
            val endpoint: String,
            val model: String,
            val voice: String,
        )

        val PRESETS: List<RealtimePreset> = listOf(
            RealtimePreset(
                id = "openai",
                label = "OpenAI Realtime",
                protocol = CallVoiceProtocol.OPENAI_REALTIME,
                endpoint = OpenAiCallProtocol.ENDPOINT,
                model = OpenAiCallProtocol.MODEL,
                voice = OpenAiCallProtocol.VOICE,
            ),
            RealtimePreset(
                id = "qwen_omni",
                label = "通义千问 Omni",
                protocol = CallVoiceProtocol.OPENAI_REALTIME,
                endpoint = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
                model = "qwen-omni-turbo-realtime",
                voice = "Chelsie",
            ),
            RealtimePreset(
                id = "volc_duplex",
                label = "豆包全双工",
                protocol = CallVoiceProtocol.VOLC_DUPLEX,
                endpoint = VolcRealtimeProtocol.ENDPOINT,
                model = VolcRealtimeConfig.MODEL,
                voice = VolcRealtimeConfig.DEFAULT_SPEAKER,
            ),
        )

        /** Strict WSS/HTTPS endpoint validation with loopback/LAN exception for self-hosted relays. */
        fun isAllowedRealtimeWsUrl(raw: String): Boolean {
            val s = raw.trim()
            if (s.isEmpty() || s.length > 512) return false
            val uri = runCatching { URI(s) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty()) return false
            if (scheme == "wss" || scheme == "https") return true
            if (scheme == "ws" || scheme == "http") {
                return host == "localhost" ||
                    host == "127.0.0.1" ||
                    host == "::1" ||
                    host == "[::1]" ||
                    host.startsWith("192.168.") ||
                    host.startsWith("10.") ||
                    Regex("""^172\.(?:1[6-9]|2\d|3[01])\.""").containsMatchIn(host)
            }
            return false
        }

        /** Normalizes user-entered `wss://` or `https://` realtime endpoints into clean form. */
        fun normalizeEndpoint(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.contains("://")) s = "wss://$s"
            return s
        }
    }
}

/**
 * Hardware-backed Android KeyStore AES-GCM encrypted store for:
 * - Realtime Voice Engine Mode (`AUTO` / `LOCAL_ONLY` / `CUSTOM_REALTIME_API`)
 * - Custom Realtime Voice Model API (OpenAI Realtime, Qwen-Omni-Realtime, Volcengine Duplex, or compatible relay)
 * - BYOK SOTA Cloud ASR provider (`SolAsrProvider`: Groq, OpenAI, Aliyun FunASR, Deepgram, Doubao, Custom, System Native)
 * - Android Built-In TTS rate/pitch + Optional BYOK Cloud TTS (`SolTtsProvider`)
 * - Hands-free Wake-Word & Bluetooth mic preferences
 */
class SolRealtimeVoicePrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val cipher by lazy { SolLocalCipher("sol-next-realtime-voice-aes-v1") }
    private val keyLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var rtKeyHydrated = false
    @Volatile private var asrKeyHydrated = false
    @Volatile private var ttsKeyHydrated = false
    @Volatile private var pendingEncryptedKey = ""
    @Volatile private var pendingEncryptedAsrKey = ""
    @Volatile private var pendingEncryptedTtsKey = ""

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<SolRealtimeVoiceConfig> = _state.asStateFlow()

    /** Monotonically incremented whenever Realtime/ASR/TTS API config or engine mode changes (used to reset backoff). */
    private val _configVersion = MutableStateFlow(0L)
    val configVersion: StateFlow<Long> = _configVersion.asStateFlow()

    init {
        if (!allSlotsHydrated()) {
            ioScope.launch { hydrateKeysOffMain() }
        }
    }

    private fun allSlotsHydrated(): Boolean = rtKeyHydrated && asrKeyHydrated && ttsKeyHydrated

    /** Ensures any stored KeyStore-encrypted keys are decrypted (safe off Main thread; never blocks Main thread). */
    fun ensureKeyLoaded() {
        if (allSlotsHydrated() || isMainThread()) return
        hydrateKeysOffMain()
    }

    private fun hydrateKeysOffMain() {
        val snapRt: String?
        val snapAsr: String?
        val snapTts: String?
        synchronized(keyLock) {
            snapRt = if (!rtKeyHydrated) pendingEncryptedKey else null
            snapAsr = if (!asrKeyHydrated) pendingEncryptedAsrKey else null
            snapTts = if (!ttsKeyHydrated) pendingEncryptedTtsKey else null
        }
        if (snapRt == null && snapAsr == null && snapTts == null) return

        val decRt: String? = snapRt?.let { if (it.isBlank()) "" else decryptOrNull(it) }
        val decAsr: String? = snapAsr?.let { if (it.isBlank()) "" else decryptOrNull(it) }
        val decTts: String? = snapTts?.let { if (it.isBlank()) "" else decryptOrNull(it) }

        var updated = false
        synchronized(keyLock) {
            val cur = _state.value
            var next = cur
            if (snapRt != null && !rtKeyHydrated && pendingEncryptedKey == snapRt && decRt != null) {
                rtKeyHydrated = true
                if (decRt.isNotEmpty()) next = next.copy(apiKey = decRt)
            }
            if (snapAsr != null && !asrKeyHydrated && pendingEncryptedAsrKey == snapAsr && decAsr != null) {
                asrKeyHydrated = true
                if (decAsr.isNotEmpty()) next = next.copy(asrApiKey = decAsr)
            }
            if (snapTts != null && !ttsKeyHydrated && pendingEncryptedTtsKey == snapTts && decTts != null) {
                ttsKeyHydrated = true
                if (decTts.isNotEmpty()) next = next.copy(cloudTtsApiKey = decTts)
            }
            if (next != cur) {
                _state.value = next
                updated = true
            }
        }
        if (updated) {
            _configVersion.value = _configVersion.value + 1L
        }
    }

    private fun decryptOrNull(enc: String): String? {
        if (enc.isBlank()) return ""
        return runCatching {
            cipher.decrypt(Base64.decode(enc, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun encryptQuietly(plain: String): String? {
        if (plain.isBlank()) return ""
        return runCatching {
            Base64.encodeToString(cipher.encrypt(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }.getOrNull()
    }

    fun setEngineMode(mode: SolVoiceEngineMode) {
        prefs.edit().putString(K_MODE, mode.id).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(engineMode = mode)
        }
        _configVersion.value = _configVersion.value + 1L
    }

    fun saveCustomRealtimeApi(
        protocol: CallVoiceProtocol,
        wsEndpoint: String,
        apiKey: String,
        model: String,
        voice: String,
        volcAppId: String = "",
        activateCustomMode: Boolean = true,
    ): Boolean {
        val normEndpoint = SolRealtimeVoiceConfig.normalizeEndpoint(wsEndpoint)
        val cleanKey = apiKey.trim()
        val cleanAppId = volcAppId.trim()
        val cleanModel = model.trim().ifBlank {
            if (protocol == CallVoiceProtocol.OPENAI_REALTIME) OpenAiCallProtocol.MODEL else VolcRealtimeConfig.MODEL
        }
        val cleanVoice = voice.trim().ifBlank {
            if (protocol == CallVoiceProtocol.OPENAI_REALTIME) OpenAiCallProtocol.VOICE else VolcRealtimeConfig.DEFAULT_SPEAKER
        }
        if (!SolRealtimeVoiceConfig.isAllowedRealtimeWsUrl(normEndpoint)) return false
        if (cleanKey.length < 8) return false
        if (protocol == CallVoiceProtocol.VOLC_DUPLEX && cleanAppId.isEmpty()) return false

        val encKey = encryptQuietly(cleanKey) ?: return false

        val nextMode = if (activateCustomMode) SolVoiceEngineMode.CUSTOM_REALTIME_API else _state.value.engineMode
        prefs.edit()
            .putString(K_MODE, nextMode.id)
            .putString(K_PROTO, protocol.name)
            .putString(K_ENDPOINT, normEndpoint)
            .putString(K_KEY_ENC, encKey)
            .putString(K_APP_ID, cleanAppId)
            .putString(K_MODEL, cleanModel)
            .putString(K_VOICE, cleanVoice)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedKey = encKey
            rtKeyHydrated = true
            _state.value = _state.value.copy(
                engineMode = nextMode,
                protocol = protocol,
                wsEndpoint = normEndpoint,
                apiKey = cleanKey,
                volcAppId = cleanAppId,
                model = cleanModel,
                voice = cleanVoice,
            )
        }
        _configVersion.value = _configVersion.value + 1L
        return true
    }

    fun clearCustomRealtimeApi() {
        prefs.edit()
            .remove(K_KEY_ENC)
            .remove(K_APP_ID)
            .putString(K_MODE, SolVoiceEngineMode.AUTO.id)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedKey = ""
            rtKeyHydrated = true
            _state.value = _state.value.copy(
                engineMode = SolVoiceEngineMode.AUTO,
                apiKey = "",
                volcAppId = "",
            )
        }
        _configVersion.value = _configVersion.value + 1L
    }

    // ------------------------------------------------------------------ BYOK Cloud ASR Helpers

    /** Returns the active BYOK Cloud ASR configuration snapshot (ready for [SolCloudAsrEngine]). */
    fun getCloudAsrConfig(): VoiceAsrConfig = _state.value.toVoiceAsrConfig()

    /** Saves a BYOK SOTA Cloud ASR provider + API key + endpoint/model/language (encrypted via KeyStore AES-GCM). */
    fun saveCloudAsr(
        provider: SolAsrProvider,
        apiKey: String,
        baseUrl: String = provider.defaultEndpoint,
        model: String = provider.defaultModel,
        language: String = _state.value.asrLanguage,
    ): Boolean {
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(language)
        if (provider == SolAsrProvider.SYSTEM_NATIVE) {
            clearCloudAsr(keepLanguage = cleanLang)
            return true
        }
        if (provider == SolAsrProvider.SOL_FREE_CLOUD) {
            prefs.edit()
                .putString(K_ASR_PROVIDER, provider.id)
                .putString(K_ASR_LANG, cleanLang)
                .putBoolean(K_FREE_CLOUD_VOICE_ENABLED, true)
                .remove(K_ASR_URL)
                .remove(K_ASR_KEY_ENC)
                .remove(K_ASR_MODEL)
                .apply()
            synchronized(keyLock) {
                pendingEncryptedAsrKey = ""
                asrKeyHydrated = true
                _state.value = _state.value.copy(
                    asrProvider = provider,
                    asrBaseUrl = provider.defaultEndpoint,
                    asrApiKey = "",
                    asrModel = provider.defaultModel,
                    asrLanguage = cleanLang,
                    freeCloudVoiceEnabled = true,
                )
            }
            runCatching { (appContext as? ai.sol.next.SolNextApp)?.liveVoice?.asrPrefs?.clear() }
            SolFreeCloudVoice.resetCircuitBreakers()
            _configVersion.value = _configVersion.value + 1L
            return true
        }
        val effectiveUrl = baseUrl.trim().ifBlank { provider.defaultEndpoint }
        val cleanKey = apiKey.trim()
        if (effectiveUrl.isBlank() || cleanKey.isBlank() || !SolCloudAsrClient.isAllowedAsrUrl(effectiveUrl)) {
            return false
        }
        val cleanModel = model.trim().ifBlank { provider.defaultModel }
        val encAsrKey = encryptQuietly(cleanKey) ?: return false

        prefs.edit()
            .putString(K_ASR_PROVIDER, provider.id)
            .putString(K_ASR_URL, effectiveUrl)
            .putString(K_ASR_KEY_ENC, encAsrKey)
            .putString(K_ASR_MODEL, cleanModel)
            .putString(K_ASR_LANG, cleanLang)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedAsrKey = encAsrKey
            asrKeyHydrated = true
            _state.value = _state.value.copy(
                asrProvider = provider,
                asrBaseUrl = effectiveUrl,
                asrApiKey = cleanKey,
                asrModel = cleanModel,
                asrLanguage = cleanLang,
            )
        }
        // Mirror cleanly into SolVoiceAsrPrefs if running inside SolNextApp
        runCatching {
            (appContext as? ai.sol.next.SolNextApp)?.liveVoice?.asrPrefs?.saveProvider(
                provider = provider,
                apiKey = cleanKey,
                baseUrl = effectiveUrl,
                model = cleanModel,
                language = cleanLang,
            )
        }
        _configVersion.value = _configVersion.value + 1L
        return true
    }

    fun clearCloudAsr(keepLanguage: String = _state.value.asrLanguage) {
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(keepLanguage)
        prefs.edit()
            .putString(K_ASR_PROVIDER, SolAsrProvider.SYSTEM_NATIVE.id)
            .putString(K_ASR_LANG, cleanLang)
            .remove(K_ASR_URL)
            .remove(K_ASR_KEY_ENC)
            .remove(K_ASR_MODEL)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedAsrKey = ""
            asrKeyHydrated = true
            _state.value = _state.value.copy(
                asrProvider = SolAsrProvider.SYSTEM_NATIVE,
                asrBaseUrl = "",
                asrApiKey = "",
                asrModel = "",
                asrLanguage = cleanLang,
            )
        }
        runCatching { (appContext as? ai.sol.next.SolNextApp)?.liveVoice?.asrPrefs?.clear() }
        _configVersion.value = _configVersion.value + 1L
    }

    fun setAsrLanguage(language: String) {
        val cleanLang = SolCloudAsrEngine.normalizeLanguageCode(language)
        prefs.edit().putString(K_ASR_LANG, cleanLang).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(asrLanguage = cleanLang)
        }
        runCatching { (appContext as? ai.sol.next.SolNextApp)?.liveVoice?.asrPrefs?.setLanguage(cleanLang) }
    }

    fun setFreeCloudVoiceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_FREE_CLOUD_VOICE_ENABLED, enabled).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(freeCloudVoiceEnabled = enabled)
        }
        if (enabled) SolFreeCloudVoice.resetCircuitBreakers()
        _configVersion.value = _configVersion.value + 1L
    }

    // ------------------------------------------------------------------ Built-In & Optional BYOK Cloud TTS Helpers

    fun setCloudTtsEnabled(enabled: Boolean) {
        val nextProvider = if (!enabled) {
            SolTtsProvider.SYSTEM_BUILTIN
        } else if (_state.value.cloudTtsProvider == SolTtsProvider.SYSTEM_BUILTIN) {
            SolTtsProvider.OPENAI_COMPAT_TTS
        } else {
            _state.value.cloudTtsProvider
        }
        prefs.edit()
            .putBoolean(K_CLOUD_TTS_ENABLED, enabled)
            .putString(K_CLOUD_TTS_PROVIDER, nextProvider.id)
            .apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(
                cloudTtsEnabled = enabled,
                cloudTtsProvider = nextProvider,
            )
        }
        _configVersion.value = _configVersion.value + 1L
    }

    fun saveCloudTts(
        provider: SolTtsProvider,
        baseUrl: String,
        apiKey: String,
        model: String = SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL,
        voice: String = SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE,
        enabled: Boolean = true,
    ): Boolean {
        if (provider == SolTtsProvider.SYSTEM_BUILTIN) {
            setCloudTtsEnabled(false)
            return true
        }
        val normUrl = SolCloudAsrClient.normalizeBaseUrl(baseUrl)
            .ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_BASE_URL }
        val cleanKey = apiKey.trim()
        if (!SolCloudAsrClient.isAllowedAsrUrl(normUrl) || cleanKey.isEmpty()) return false
        val cleanModel = model.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL }
        val cleanVoice = voice.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE }
        val encKey = encryptQuietly(cleanKey) ?: return false

        prefs.edit()
            .putBoolean(K_CLOUD_TTS_ENABLED, enabled)
            .putString(K_CLOUD_TTS_PROVIDER, provider.id)
            .putString(K_CLOUD_TTS_URL, normUrl)
            .putString(K_CLOUD_TTS_KEY_ENC, encKey)
            .putString(K_CLOUD_TTS_MODEL, cleanModel)
            .putString(K_CLOUD_TTS_VOICE, cleanVoice)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedTtsKey = encKey
            ttsKeyHydrated = true
            _state.value = _state.value.copy(
                cloudTtsEnabled = enabled,
                cloudTtsProvider = provider,
                cloudTtsBaseUrl = normUrl,
                cloudTtsApiKey = cleanKey,
                cloudTtsModel = cleanModel,
                cloudTtsVoice = cleanVoice,
            )
        }
        _configVersion.value = _configVersion.value + 1L
        return true
    }

    fun clearCloudTts() {
        prefs.edit()
            .putBoolean(K_CLOUD_TTS_ENABLED, false)
            .putString(K_CLOUD_TTS_PROVIDER, SolTtsProvider.SYSTEM_BUILTIN.id)
            .remove(K_CLOUD_TTS_KEY_ENC)
            .apply()
        synchronized(keyLock) {
            pendingEncryptedTtsKey = ""
            ttsKeyHydrated = true
            _state.value = _state.value.copy(
                cloudTtsEnabled = false,
                cloudTtsProvider = SolTtsProvider.SYSTEM_BUILTIN,
                cloudTtsApiKey = "",
            )
        }
        _configVersion.value = _configVersion.value + 1L
    }

    fun setTtsSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 1.8f)
        prefs.edit().putFloat(K_TTS_RATE, clamped).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(ttsSpeechRate = clamped)
        }
    }

    fun setTtsPitch(pitch: Float) {
        val clamped = pitch.coerceIn(0.6f, 1.6f)
        prefs.edit().putFloat(K_TTS_PITCH, clamped).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(ttsPitch = clamped)
        }
    }

    // ------------------------------------------------------------------ Wake-Word Helpers

    fun setWakeWordEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_WAKE_ENABLED, enabled).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(wakeWordEnabled = enabled)
        }
    }

    fun setWakePhrase(phrase: String) {
        val clean = phrase.trim().take(80).ifBlank { SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE }
        prefs.edit().putString(K_WAKE_PHRASE, clean).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(wakePhrase = clean)
        }
        runCatching { SolWakeWordService.updateNotification(clean) }
    }

    fun setWakeOneShotEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_WAKE_ONESHOT, enabled).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(wakeOneShotEnabled = enabled)
        }
    }

    fun setWakeBluetoothMicEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_BT_MIC, enabled).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(wakeBluetoothMicEnabled = enabled)
        }
    }

    fun setWakeSensitivity(threshold: Float) {
        val clamped = threshold.coerceIn(0.10f, 0.60f)
        prefs.edit().putFloat(KEY_WAKE_SENSITIVITY, clamped).apply()
        synchronized(keyLock) {
            _state.value = _state.value.copy(wakeSensitivity = clamped)
        }
    }

    private fun loadInitial(): SolRealtimeVoiceConfig {
        val mode = SolVoiceEngineMode.fromId(prefs.getString(K_MODE, SolVoiceEngineMode.AUTO.id))
        val protoName = prefs.getString(K_PROTO, CallVoiceProtocol.OPENAI_REALTIME.name).orEmpty()
        val proto = runCatching { CallVoiceProtocol.valueOf(protoName) }.getOrDefault(CallVoiceProtocol.OPENAI_REALTIME)
        val endpoint = prefs.getString(K_ENDPOINT, OpenAiCallProtocol.ENDPOINT).orEmpty()
            .ifBlank { OpenAiCallProtocol.ENDPOINT }

        val encRt = prefs.getString(K_KEY_ENC, "").orEmpty()
        val encAsr = prefs.getString(K_ASR_KEY_ENC, "").orEmpty()
        val encTts = prefs.getString(K_CLOUD_TTS_KEY_ENC, "").orEmpty()

        pendingEncryptedKey = encRt
        pendingEncryptedAsrKey = encAsr
        pendingEncryptedTtsKey = encTts

        val key: String
        val asrKey: String
        val ttsKey: String
        if (!isMainThread()) {
            val decRt = if (encRt.isBlank()) "" else decryptOrNull(encRt)
            val decAsr = if (encAsr.isBlank()) "" else decryptOrNull(encAsr)
            val decTts = if (encTts.isBlank()) "" else decryptOrNull(encTts)
            rtKeyHydrated = decRt != null
            asrKeyHydrated = decAsr != null
            ttsKeyHydrated = decTts != null
            key = decRt.orEmpty()
            asrKey = decAsr.orEmpty()
            ttsKey = decTts.orEmpty()
        } else {
            rtKeyHydrated = encRt.isBlank()
            asrKeyHydrated = encAsr.isBlank()
            ttsKeyHydrated = encTts.isBlank()
            key = ""
            asrKey = ""
            ttsKey = ""
        }

        val appId = prefs.getString(K_APP_ID, "").orEmpty()
        val model = prefs.getString(K_MODEL, OpenAiCallProtocol.MODEL).orEmpty().ifBlank { OpenAiCallProtocol.MODEL }
        val voice = prefs.getString(K_VOICE, OpenAiCallProtocol.VOICE).orEmpty().ifBlank { OpenAiCallProtocol.VOICE }
        val wakeEnabled = prefs.getBoolean(K_WAKE_ENABLED, false)
        val wakePhrase = prefs.getString(K_WAKE_PHRASE, SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE).orEmpty()
            .ifBlank { SolRealtimeVoiceConfig.DEFAULT_WAKE_PHRASE }
        val oneShot = prefs.getBoolean(K_WAKE_ONESHOT, true)
        val btMic = prefs.getBoolean(KEY_WAKE_BT_MIC, true)
        val sensitivity = prefs.getFloat(KEY_WAKE_SENSITIVITY, SolRealtimeVoiceConfig.DEFAULT_WAKE_SENSITIVITY)
            .coerceIn(0.10f, 0.60f)

        val asrProvider = SolAsrProvider.fromId(prefs.getString(K_ASR_PROVIDER, SolAsrProvider.SYSTEM_NATIVE.id))
        val asrUrl = prefs.getString(K_ASR_URL, asrProvider.defaultEndpoint).orEmpty()
        val asrModel = prefs.getString(K_ASR_MODEL, asrProvider.defaultModel).orEmpty()
        val asrLang = SolCloudAsrEngine.normalizeLanguageCode(prefs.getString(K_ASR_LANG, "zh"))

        val cloudTtsEnabled = prefs.getBoolean(K_CLOUD_TTS_ENABLED, false)
        val cloudTtsProvider = SolTtsProvider.fromId(prefs.getString(K_CLOUD_TTS_PROVIDER, SolTtsProvider.SYSTEM_BUILTIN.id))
        val cloudTtsUrl = prefs.getString(K_CLOUD_TTS_URL, SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_BASE_URL).orEmpty()
            .ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_BASE_URL }
        val cloudTtsModel = prefs.getString(K_CLOUD_TTS_MODEL, SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL).orEmpty()
            .ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL }
        val cloudTtsVoice = prefs.getString(K_CLOUD_TTS_VOICE, SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE).orEmpty()
            .ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE }
        val ttsRate = prefs.getFloat(K_TTS_RATE, SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE).coerceIn(0.6f, 1.8f)
        val ttsPitch = prefs.getFloat(K_TTS_PITCH, SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH).coerceIn(0.6f, 1.6f)
        val freeCloudVoiceEnabled = prefs.getBoolean(K_FREE_CLOUD_VOICE_ENABLED, true)

        return SolRealtimeVoiceConfig(
            engineMode = mode,
            protocol = proto,
            wsEndpoint = endpoint,
            apiKey = key,
            volcAppId = appId,
            model = model,
            voice = voice,
            wakeWordEnabled = wakeEnabled,
            wakePhrase = wakePhrase,
            wakeOneShotEnabled = oneShot,
            wakeBluetoothMicEnabled = btMic,
            wakeSensitivity = sensitivity,
            asrProvider = asrProvider,
            asrBaseUrl = asrUrl,
            asrApiKey = asrKey,
            asrModel = asrModel,
            asrLanguage = asrLang,
            cloudTtsEnabled = cloudTtsEnabled,
            cloudTtsProvider = cloudTtsProvider,
            cloudTtsBaseUrl = cloudTtsUrl,
            cloudTtsApiKey = ttsKey,
            cloudTtsModel = cloudTtsModel,
            cloudTtsVoice = cloudTtsVoice,
            ttsSpeechRate = ttsRate,
            ttsPitch = ttsPitch,
            freeCloudVoiceEnabled = freeCloudVoiceEnabled,
        )
    }

    private fun isMainThread(): Boolean = runCatching {
        val main = Looper.getMainLooper()
        main != null && Looper.myLooper() == main
    }.getOrDefault(false)

    private companion object {
        const val PREFS = "sol_next_realtime_voice_v1"
        const val K_MODE = "engine_mode"
        const val K_PROTO = "rt_protocol"
        const val K_ENDPOINT = "rt_endpoint"
        const val K_KEY_ENC = "rt_key_enc_v1"
        const val K_APP_ID = "rt_volc_app_id"
        const val K_MODEL = "rt_model"
        const val K_VOICE = "rt_voice"
        const val K_WAKE_ENABLED = "wake_enabled"
        const val K_WAKE_PHRASE = "wake_phrase"
        const val K_WAKE_ONESHOT = "wake_oneshot"
        const val KEY_WAKE_BT_MIC = "wake_bt_mic"
        const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"

        const val K_ASR_PROVIDER = "asr_provider_v2"
        const val K_ASR_URL = "asr_base_url_v2"
        const val K_ASR_KEY_ENC = "asr_key_enc_v2"
        const val K_ASR_MODEL = "asr_model_v2"
        const val K_ASR_LANG = "asr_language_v2"

        const val K_CLOUD_TTS_ENABLED = "cloud_tts_enabled_v1"
        const val K_CLOUD_TTS_PROVIDER = "cloud_tts_provider_v1"
        const val K_CLOUD_TTS_URL = "cloud_tts_url_v1"
        const val K_CLOUD_TTS_KEY_ENC = "cloud_tts_key_enc_v1"
        const val K_CLOUD_TTS_MODEL = "cloud_tts_model_v1"
        const val K_CLOUD_TTS_VOICE = "cloud_tts_voice_v1"
        const val K_TTS_RATE = "tts_speech_rate_v1"
        const val K_TTS_PITCH = "tts_pitch_v1"
        const val K_FREE_CLOUD_VOICE_ENABLED = "free_cloud_voice_enabled_v1"
    }
}
