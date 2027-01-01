// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolTtsProvider
import ai.sol.next.voice.SolVoiceEngineMode
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class ManagedMediaModel(
    val id: String,
    val displayName: String,
    val capability: String,
    val available: Boolean,
    val recommended: Boolean,
    val unit: String,
    val priceUsd: String,
)

/** Saved only in the encrypted CC Switch state. No account ID, bearer, provider or endpoint. */
@Serializable
data class ManagedMediaGrant(
    val owner: String,
    val generation: String,
    val slots: Map<String, ManagedMediaModel>,
)

internal class ManagedMediaSelection(
    val model: ManagedMediaModel,
    private val grant: ManagedMediaGrant,
) {
    fun isCurrent(app: SolNextApp): Boolean {
        val state = app.ccSwitch.state.value
        return !app.ccSwitch.isStorageLoadFailed() && state.managedMedia == grant &&
            grant.owner == ManagedMedia.owner(app.auth.account.value) &&
            grant.slots[model.capability] == model && model.capability !in ManagedMedia.manualSlots(app)
    }
}

internal object ManagedMedia {
    fun owner(account: SolUserAccount?): String? {
        if (account == null || account.uid.isBlank() || account.loggedInAtMs <= 0 || account.sessionToken.isBlank()) return null
        val login = "media-v1\u0000${account.uid}\u0000${account.loggedInAtMs}"
        return MessageDigest.getInstance("SHA-256").digest(login.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    fun defaults(models: List<ManagedMediaModel>): Map<String, ManagedMediaModel> =
        models.filter { it.available }.groupBy { it.capability }.mapValues { (_, choices) ->
            choices.firstOrNull { it.recommended } ?: choices.first()
        }

    fun manualSlots(app: SolNextApp) = manualSlots(app.ccSwitch.state.value, app.realtimeVoicePrefs.state.value)

    fun manualSlots(state: CcSwitchState, voiceConfig: SolRealtimeVoiceConfig? = null): Set<String> = buildSet {
        if (state.activeImageProfileId.isNotBlank()) add("image")
        if (state.activeVideoProfileId.isNotBlank()) add("video")
        if (state.activeVoiceProfileId.isNotBlank()) {
            // An unknown or realtime voice profile may serve both directions.
            val voice = state.profiles.firstOrNull { it.id == state.activeVoiceProfileId }?.voiceModel.orEmpty().lowercase()
            val asr = listOf("transcrib", "whisper", "asr", "stt", "sensevoice", "paraformer").any { it in voice }
            val tts = listOf("tts", "cosyvoice", "text-to-speech").any { it in voice }
            if (asr || !tts) add("transcription")
            if (tts || !asr) add("speech")
        }
        if (voiceConfig != null) {
            if (voiceConfig.engineMode != SolVoiceEngineMode.AUTO || voiceConfig.customRealtimeConfigured) {
                add("transcription")
                add("speech")
            }
            if (voiceConfig.asrProvider != SolAsrProvider.SYSTEM_NATIVE &&
                voiceConfig.asrProvider != SolAsrProvider.SOL_FREE_CLOUD) add("transcription")
            if (voiceConfig.cloudTtsEnabled && voiceConfig.cloudTtsProvider != SolTtsProvider.SYSTEM_BUILTIN)
                add("speech")
        }
    }

    fun configured(app: SolNextApp): Map<String, ManagedMediaModel> {
        if (app.ccSwitch.isStorageLoadFailed()) return emptyMap()
        val grant = app.ccSwitch.state.value.managedMedia ?: return emptyMap()
        return if (grant.owner == owner(app.auth.account.value)) grant.slots else emptyMap()
    }

    fun stillOffered(status: ModelServiceStatus, chosen: ManagedMediaModel): Boolean =
        status.linked && status.creditAvailable && chosen.available && status.mediaModels.any {
            it.copy(recommended = chosen.recommended) == chosen
        }

    internal fun authorize(
        login: String, manual: Set<String>, verified: ModelServiceStatus, confirmed: Map<String, ManagedMediaModel>,
    ): ManagedMediaGrant? {
        if (verified.mediaOwner != login || !verified.linked || !verified.creditAvailable || confirmed.isEmpty()) return null
        val slots = defaults(verified.mediaModels).keys - manual
        if (confirmed.keys != slots || confirmed.any { (slot, choice) ->
                choice.capability != slot || !stillOffered(verified, choice)
            }) return null
        return ManagedMediaGrant(login, UUID.randomUUID().toString(), confirmed.toMap())
    }

    suspend fun configure(
        app: SolNextApp, verified: ModelServiceStatus, confirmedMedia: Map<String, ManagedMediaModel>,
    ): Boolean = withContext(Dispatchers.IO) {
        val state = app.ccSwitch.state.value
        val login = owner(app.auth.account.value) ?: return@withContext false
        val grant = authorize(login, manualSlots(app), verified, confirmedMedia) ?: return@withContext false
        app.ccSwitch.setManagedMedia(state, grant) && login == owner(app.auth.account.value)
    }

    suspend fun clear(app: SolNextApp): Boolean = withContext(Dispatchers.IO) {
        val state = app.ccSwitch.state.value
        val grant = state.managedMedia ?: return@withContext true
        grant.owner == owner(app.auth.account.value) && app.ccSwitch.setManagedMedia(state, null)
    }
}

internal fun SolNextApp.activeManagedMedia(capability: String): ManagedMediaSelection? {
    val grant = ccSwitch.state.value.managedMedia ?: return null
    val model = grant.slots[capability]?.takeIf { it.capability == capability && it.available } ?: return null
    return ManagedMediaSelection(model, grant).takeIf { it.isCurrent(this) }
}
