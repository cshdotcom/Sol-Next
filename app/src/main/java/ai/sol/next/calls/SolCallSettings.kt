/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.calls

import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.settings.SolModelCredentials
import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Encrypted AI Call configuration & realtime voice credentials store.
 *
 * Out-of-the-box zero-click experience:
 * - Automatically falls back to Sol's bundled Volcengine Seeduplex 3.0 distribution keys
 *   (`SolModelCredentials.bundledVoicePair()`) when the user has not saved custom keys.
 * - Also allows saving custom Volcengine API Key / AppId+AccessKey or OpenAI Realtime API Key
 *   encrypted with Android KeyStore AES-256-GCM ([SolLocalCipher]).
 */
class SolCallSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = SolLocalCipher("sol-next-call-settings-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefsLock = Any()

    @Serializable
    private data class StoredCredentials(
        val apiKey: String = "",
        val appId: String = "",
        val accessKey: String = "",
    )

    private val _state = MutableStateFlow(loadConfig())
    val state: StateFlow<CallConfig> = _state.asStateFlow()

    fun reloadCredentialsState() {
        synchronized(prefsLock) {
            _state.value = loadConfig()
        }
    }

    fun resolveCredentials(): VolcRealtimeCredentials? {
        val custom = readCustomCredentials()
        if (custom != null && custom.valid) {
            return custom
        }
        if (_state.value.voiceProtocol == CallVoiceProtocol.VOLC_DUPLEX) {
            val pair = SolModelCredentials.bundledVoicePair()
            if (pair != null) {
                return VolcRealtimeCredentials(
                    appId = pair.first,
                    accessKey = pair.second,
                    officialOnly = true,
                ).takeIf { it.valid }
            }
        }
        return null
    }

    fun saveCustomCredentials(
        protocol: CallVoiceProtocol,
        apiKey: String = "",
        appId: String = "",
        accessKey: String = "",
    ): Boolean {
        val creds = VolcRealtimeCredentials(apiKey = apiKey, appId = appId, accessKey = accessKey)
        if (!creds.valid) return false
        if (protocol == CallVoiceProtocol.OPENAI_REALTIME && creds.apiKey.isBlank()) return false
        val encoded = runCatching {
            val raw = json.encodeToString(StoredCredentials(creds.apiKey, creds.appId, creds.accessKey)).toByteArray(Charsets.UTF_8)
            try {
                Base64.encodeToString(cipher.encrypt(raw), Base64.NO_WRAP)
            } finally {
                raw.fill(0)
            }
        }.getOrNull() ?: return false
        synchronized(prefsLock) {
            val editor = prefs.edit()
                .putString(K_PROTOCOL, protocol.name)
                .putString(K_CREDS_ENC, encoded)
            val currentSpeaker = _state.value.speaker
            if (protocol == CallVoiceProtocol.OPENAI_REALTIME &&
                currentSpeaker !in SolCallPolicy.OPENAI_SPEAKERS.map { it.first }
            ) {
                editor.putString(K_SPEAKER, OpenAiCallProtocol.VOICE)
            } else if (protocol == CallVoiceProtocol.VOLC_DUPLEX &&
                currentSpeaker !in SolCallPolicy.VOLC_SPEAKERS.map { it.first }
            ) {
                editor.putString(K_SPEAKER, VolcRealtimeConfig.DEFAULT_SPEAKER)
            }
            editor.apply()
            _state.value = loadConfig()
        }
        return true
    }

    fun clearCustomCredentialsUseBundled() {
        synchronized(prefsLock) {
            prefs.edit()
                .remove(K_CREDS_ENC)
                .putString(K_PROTOCOL, CallVoiceProtocol.VOLC_DUPLEX.name)
                .putString(K_SPEAKER, VolcRealtimeConfig.DEFAULT_SPEAKER)
                .apply()
            _state.value = loadConfig()
        }
    }

    fun setEnabled(enabled: Boolean) = edit { putBoolean(K_ENABLED, enabled) }
    fun setAutoAnswer(enabled: Boolean) = edit { putBoolean(K_AUTO_ANSWER, enabled) }
    fun setAllowAllIncoming(enabled: Boolean) = edit { putBoolean(K_ALLOW_ALL, enabled) }
    fun setSummaryEnabled(enabled: Boolean) = edit { putBoolean(K_SUMMARY_ENABLED, enabled) }
    fun setBackgroundStandbyEnabled(enabled: Boolean) = edit { putBoolean(K_STANDBY_ENABLED, enabled) }

    fun setAudioMode(mode: CallAudioMode) = edit { putString(K_AUDIO_MODE, mode.name) }

    fun markAudioVerified(mode: CallAudioMode, verified: Boolean) {
        markAudioVerifiedModes(setOf(mode), verified)
    }

    fun markAudioVerifiedModes(modes: Set<CallAudioMode>, verified: Boolean) {
        if (modes.isEmpty()) return
        synchronized(prefsLock) {
            val fp = Build.FINGERPRINT ?: "unknown"
            val current = prefs.getStringSet(K_VERIFIED_MODES, emptySet()).orEmpty().toMutableSet()
            for (mode in modes) {
                val key = "${mode.name}:$fp"
                if (verified) current.add(key) else current.remove(key)
            }
            prefs.edit().putStringSet(K_VERIFIED_MODES, current).apply()
            _state.value = loadConfig()
        }
    }

    fun setMaxCallSeconds(seconds: Int) = edit {
        putInt(K_MAX_SECONDS, seconds.coerceIn(30, SolCallPolicy.MAX_SECONDS))
    }

    fun setAutoAnswerDelaySeconds(seconds: Int) = edit {
        putInt(
            K_AUTO_DELAY,
            seconds.coerceIn(CallConfig.MIN_AUTO_ANSWER_DELAY_SECONDS, CallConfig.MAX_AUTO_ANSWER_DELAY_SECONDS),
        )
    }

    fun setSpeaker(speaker: String) {
        val clean = speaker.trim().take(SolCallPolicy.MAX_SPEAKER_CHARS)
        if (clean.isNotBlank()) edit { putString(K_SPEAKER, clean) }
    }

    fun setGreeting(greeting: String) = edit {
        putString(K_GREETING, greeting.trim().take(SolCallPolicy.MAX_GREETING_CHARS))
    }

    fun setSystemPrompt(prompt: String) = edit {
        putString(K_SYSTEM_PROMPT, prompt.trim().take(SolCallPolicy.MAX_PROMPT_CHARS))
    }

    fun setDefaultOutgoingSimId(simId: String?) = edit {
        val clean = simId?.trim()?.takeIf { SolCallPolicy.isRememberedSimId(it) }
        if (clean == null) remove(K_DEFAULT_SIM) else putString(K_DEFAULT_SIM, clean)
    }

    fun setAllowedNumbers(numbers: Set<String>) {
        val clean = numbers.mapNotNull { SolCallPolicy.incomingNumber(it) }
            .take(SolCallPolicy.MAX_ALLOWED_NUMBERS)
            .toSet()
        edit { putStringSet(K_ALLOWED_NUMBERS, clean) }
    }

    fun setBypassNumbers(numbers: Set<String>) {
        val clean = numbers.mapNotNull { SolCallPolicy.incomingNumber(it) }
            .take(SolCallPolicy.MAX_ALLOWED_NUMBERS)
            .toSet()
        edit { putStringSet(K_BYPASS_NUMBERS, clean) }
    }

    fun setAutoAnswerPausedUntil(untilMs: Long?) = edit {
        if (untilMs == null || untilMs <= System.currentTimeMillis()) remove(K_PAUSED_UNTIL)
        else putLong(K_PAUSED_UNTIL, untilMs)
    }

    private fun edit(block: android.content.SharedPreferences.Editor.() -> Unit) {
        synchronized(prefsLock) {
            prefs.edit().apply(block).apply()
            _state.value = loadConfig()
        }
    }

    private fun readCustomCredentials(): VolcRealtimeCredentials? {
        val enc = prefs.getString(K_CREDS_ENC, null)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val raw = cipher.decrypt(Base64.decode(enc, Base64.NO_WRAP))
            val stored = try {
                json.decodeFromString<StoredCredentials>(raw.toString(Charsets.UTF_8))
            } finally {
                raw.fill(0)
            }
            VolcRealtimeCredentials(
                apiKey = stored.apiKey,
                appId = stored.appId,
                accessKey = stored.accessKey,
            ).takeIf { it.valid }
        }.getOrNull()
    }

    private fun loadConfig(): CallConfig {
        val protocol = runCatching {
            CallVoiceProtocol.valueOf(prefs.getString(K_PROTOCOL, CallVoiceProtocol.VOLC_DUPLEX.name)!!)
        }.getOrDefault(CallVoiceProtocol.VOLC_DUPLEX)
        val audioMode = runCatching {
            CallAudioMode.valueOf(prefs.getString(K_AUDIO_MODE, CallAudioMode.AUTO.name)!!)
        }.getOrDefault(CallAudioMode.AUTO)
        val customCreds = readCustomCredentials()
        val bundledOk = protocol == CallVoiceProtocol.VOLC_DUPLEX && SolModelCredentials.hasBundledVoiceCredentials()
        val usingBundled = customCreds == null && bundledOk
        val fp = Build.FINGERPRINT ?: "unknown"
        val verifiedModes = prefs.getStringSet(K_VERIFIED_MODES, emptySet()).orEmpty()
        val audioVerified = "${audioMode.name}:$fp" in verifiedModes ||
            (audioMode == CallAudioMode.AUTO && (
                "${CallAudioMode.DIRECT.name}:$fp" in verifiedModes ||
                    "${CallAudioMode.REDIRECT.name}:$fp" in verifiedModes
                ))
        val pausedUntil = prefs.getLong(K_PAUSED_UNTIL, 0L).takeIf { it > System.currentTimeMillis() }

        return CallConfig(
            enabled = prefs.getBoolean(K_ENABLED, false),
            autoAnswer = prefs.getBoolean(K_AUTO_ANSWER, false),
            allowAllIncoming = prefs.getBoolean(K_ALLOW_ALL, false),
            allowedIncomingNumbers = prefs.getStringSet(K_ALLOWED_NUMBERS, emptySet()).orEmpty().toSet(),
            bypassIncomingNumbers = prefs.getStringSet(K_BYPASS_NUMBERS, emptySet()).orEmpty().toSet(),
            maxCallSeconds = prefs.getInt(K_MAX_SECONDS, SolCallPolicy.DEFAULT_SECONDS).coerceIn(30, SolCallPolicy.MAX_SECONDS),
            audioMode = audioMode,
            audioVerified = audioVerified,
            credentialsConfigured = customCreds != null || bundledOk,
            usingBundledCredentials = usingBundled,
            voiceProtocol = protocol,
            summaryEnabled = prefs.getBoolean(K_SUMMARY_ENABLED, true),
            greeting = prefs.getString(K_GREETING, SolCallPolicy.DEFAULT_GREETING) ?: SolCallPolicy.DEFAULT_GREETING,
            systemPrompt = prefs.getString(K_SYSTEM_PROMPT, "").orEmpty(),
            speaker = prefs.getString(K_SPEAKER, VolcRealtimeConfig.DEFAULT_SPEAKER)
                ?: VolcRealtimeConfig.DEFAULT_SPEAKER,
            autoAnswerDelaySeconds = prefs.getInt(K_AUTO_DELAY, CallConfig.MIN_AUTO_ANSWER_DELAY_SECONDS)
                .coerceIn(CallConfig.MIN_AUTO_ANSWER_DELAY_SECONDS, CallConfig.MAX_AUTO_ANSWER_DELAY_SECONDS),
            defaultOutgoingSimId = prefs.getString(K_DEFAULT_SIM, null),
            autoAnswerPausedUntilMs = pausedUntil,
            backgroundStandbyEnabled = prefs.getBoolean(K_STANDBY_ENABLED, false),
        )
    }

    companion object {
        private const val PREFS_NAME = "sol_next_call_settings"
        private const val K_ENABLED = "enabled"
        private const val K_AUTO_ANSWER = "auto_answer"
        private const val K_ALLOW_ALL = "allow_all"
        private const val K_ALLOWED_NUMBERS = "allowed_numbers"
        private const val K_BYPASS_NUMBERS = "bypass_numbers"
        private const val K_MAX_SECONDS = "max_seconds"
        private const val K_AUDIO_MODE = "audio_mode"
        private const val K_VERIFIED_MODES = "verified_modes"
        private const val K_PROTOCOL = "voice_protocol"
        private const val K_CREDS_ENC = "voice_creds_enc_v1"
        private const val K_SUMMARY_ENABLED = "summary_enabled"
        private const val K_GREETING = "greeting"
        private const val K_SYSTEM_PROMPT = "system_prompt"
        private const val K_SPEAKER = "speaker"
        private const val K_AUTO_DELAY = "auto_delay"
        private const val K_DEFAULT_SIM = "default_sim"
        private const val K_PAUSED_UNTIL = "paused_until"
        private const val K_STANDBY_ENABLED = "standby_enabled"
    }
}
