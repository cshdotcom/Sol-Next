// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolTtsProvider
import ai.sol.next.voice.SolVoiceEngineMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test

class ManagedMediaTest {
    private val wire = SolModelServiceProtocol
    private val slots = mapOf("image" to "image", "video" to "second", "transcription" to "minute", "speech" to "character")
    private val user = SolAccountAuthManager.SolUserAccount(
        uid = "fixture-owner", provider = SolAccountAuthManager.AuthProvider.EMAIL,
        displayName = "Fixture", loggedInAtMs = 1000L, sessionToken = "fixture-session",
    )
    private val login = requireNotNull(ManagedMedia.owner(user))
    private fun entry(key: String, id: String = "go-$key", available: Boolean = true, recommended: Boolean = true) =
        buildJsonObject {
            put("id", id)
            put("display_name", "Example $key")
            put("capability", key)
            put("unit", slots.getValue(key))
            put("price_usd", "0.0000100")
            put("available", available)
            put("recommended", recommended)
        }

    private fun status(entries: List<JsonObject>? = slots.keys.map { entry(it) }, balance: String = "1") =
        requireNotNull(wire.status(buildJsonObject {
            put("enabled", true)
            put("linked", true)
            put("model", wire.MODEL)
            put("balance_usd", balance)
            put("payment_enabled", false)
            if (entries != null) put("media_models", JsonArray(entries))
        })).also { it.mediaOwner = login }

    @Test fun oldServersNeverAuthorizeMediaAndRecommendationsStayOutOfChat() {
        assertTrue(status(null).mediaModels.isEmpty())
        val response = status(listOf(entry("image", "go-a", recommended = false), entry("image"),
            entry("video", available = false), entry("speech"), entry("transcription")))
        val automatic = ManagedMedia.defaults(response.mediaModels)
        assertEquals(setOf("image", "transcription", "speech"), automatic.keys)
        assertEquals("go-image", automatic.getValue("image").id)
        assertEquals("0.0000100", automatic.getValue("speech").priceUsd)
        assertEquals(wire.MODEL, response.models.single().id)
        assertThrows(ModelServiceDenied::class.java) { response.selectableModel("go-image") }
    }

    @Test fun malformedMediaCannotEnableAnUnquotedOrAmbiguousOperation() {
        val image = entry("image")
        for ((field, bad) in listOf("capability" to JsonPrimitive("chat"), "id" to JsonPrimitive("https://invalid"),
            "display_name" to JsonPrimitive("bad\nname"), "available" to JsonPrimitive("true"),
            "unit" to JsonPrimitive("minute"), "price_usd" to JsonNull, "price_usd" to JsonPrimitive(-1),
            "price_usd" to JsonPrimitive("1e-10"))) {
            assertThrows(ModelServiceUnavailable::class.java) { status(listOf(JsonObject(image + (field to bad)))) }
        }
        assertThrows(ModelServiceUnavailable::class.java) { status(listOf(image, image)) }
    }

    @Test fun usersMaySelectAnyQuotedAvailableModelForEveryOpenSlotButNeverAnUnlistedOne() {
        val other = entry("image", "go-alt", recommended = false)
        val off = JsonObject(entry("image", "go-pending", available = false) - "price_usd")
        val response = status(listOf(entry("image"), other, off, entry("video"),
            entry("speech", available = false), entry("transcription")))
        assertEquals(6, response.mediaModels.size)
        val pending = response.mediaModels.single { it.id == "go-pending" }
        assertFalse(pending.available)
        assertEquals("0", pending.priceUsd)
        val manual = setOf("video")
        val automatic = ManagedMedia.defaults(response.mediaModels).filterKeys { it !in manual }
        assertEquals(setOf("image", "transcription"), automatic.keys)
        assertEquals("go-image", automatic.getValue("image").id)
        val alternative = response.mediaModels.single { it.id == "go-alt" }
        val choices = automatic + ("image" to alternative)
        val saved = requireNotNull(ManagedMedia.authorize(login, manual, response, choices))
        assertEquals("go-alt", saved.slots.getValue("image").id)
        for (incorrect in listOf(choices - "transcription", choices + ("image" to pending),
            choices + ("image" to pending.copy(available = true)), choices + ("transcription" to alternative),
            choices + ("video" to response.mediaModels.single { it.capability == "video" }))) {
            assertNull(ManagedMedia.authorize(login, manual, response, incorrect))
        }
    }

    @Test fun manualVoiceDirectionsAndLocalPreferencesAlwaysTakePriority() {
        val profile = ProviderProfile("manual", "Existing", "custom", baseUrl = "https://fixture.invalid")
        fun voice(id: String) = ManagedMedia.manualSlots(CcSwitchState(
            activeVoiceProfileId = profile.id, profiles = listOf(profile.copy(voiceModel = id))))
        assertEquals(setOf("transcription"), voice("example-transcribe"))
        assertEquals(setOf("speech"), voice("example-tts"))
        assertEquals(setOf("transcription", "speech"), voice("example-realtime"))
        val state = CcSwitchState(profiles = emptyList())
        val config = SolRealtimeVoiceConfig()
        assertTrue(ManagedMedia.manualSlots(state, config).isEmpty())
        assertEquals(setOf("transcription", "speech"),
            ManagedMedia.manualSlots(state, config.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY)))
        assertEquals(setOf("transcription"),
            ManagedMedia.manualSlots(state, config.copy(asrProvider = SolAsrProvider.CUSTOM_OPENAI_COMPAT)))
        assertEquals(setOf("speech"), ManagedMedia.manualSlots(state,
            config.copy(cloudTtsEnabled = true, cloudTtsProvider = SolTtsProvider.OPENAI_COMPAT_TTS)))
    }

    @Test fun encryptedStoreSnapshotRoundTripPreservesManualSlotsAndOnlyBindsConfirmedOffers() {
        val current = CcSwitchState(activeChatProfileId = "old", activeImageProfileId = "manual",
            activeVideoProfileId = "manual", profiles = emptyList())
        val manual = ManagedMedia.manualSlots(current)
        val response = status()
        val all = ManagedMedia.defaults(response.mediaModels)
        val confirmed = all.filterKeys { it !in manual }
        assertEquals(setOf("transcription", "speech"), confirmed.keys)
        assertNull(ManagedMedia.authorize(login, manual, response, all))
        assertNull(ManagedMedia.authorize(login, manual, response, emptyMap()))
        assertNull(ManagedMedia.authorize(login, manual, status(balance = "0"), confirmed))
        val other = requireNotNull(ManagedMedia.owner(user.copy(loggedInAtMs = 1001)))
        assertNull(ManagedMedia.authorize(other, manual, response, confirmed))
        assertNull(ManagedMedia.owner(user.copy(sessionToken = "")))
        val changed = confirmed.getValue("speech").copy(priceUsd = "99")
        assertNull(ManagedMedia.authorize(login, manual, response, confirmed + ("speech" to changed)))
        assertFalse(ManagedMedia.stillOffered(response, changed))
        assertTrue(ManagedMedia.stillOffered(response, confirmed.getValue("speech")))
        val grant = requireNotNull(ManagedMedia.authorize(login, manual, response, confirmed))
        assertNotEquals(grant.generation, ManagedMedia.authorize(login, manual, response, confirmed)?.generation)
        val encoded = Json.encodeToString(current.copy(managedMedia = grant))
        assertFalse(encoded.contains(user.sessionToken) || encoded.contains(user.uid))
        val restored = Json.decodeFromString<CcSwitchState>(encoded)
        assertEquals(current, restored.copy(managedMedia = null))
        assertEquals(confirmed, restored.managedMedia?.slots)
    }

    @Test fun chatAndMediaGrantsCannotBeUsedInterchangeably() {
        val offers = ManagedMedia.defaults(status().mediaModels)
        val selection = ManagedMediaSelection(offers.getValue("video"), ManagedMediaGrant(login, "first", offers))
        val response = buildJsonObject {
            put("model", wire.MODEL)
            put("ticket", "go_mt_" + "ab".repeat(32))
            put("expires_at_ms", 301000L)
        }
        val chat = wire.ticket(response, 1000L, { 1000L }) { true }
        val video = wire.ticket(response, 1000L, { 1000L }, media = selection) { true }
        assertThrows(ModelServiceDenied::class.java) {
            runBlocking { chat.media(selection.model, null, "job", false) { fail() } }
        }
        assertThrows(ModelServiceDenied::class.java) {
            runBlocking { video.chat(buildJsonObject { put("model", wire.MODEL) }) { fail() } }
        }
        assertThrows(ModelServiceDenied::class.java) {
            runBlocking { video.media(offers.getValue("speech"), null, "job", false) { fail() } }
        }
        chat.close()
        video.close()
    }

    @Test fun fixedMediaRequestsHaveNoHeadersForLoginAndRejectChangedModelsOrRedirects() {
        val offers = ManagedMedia.defaults(status().mediaModels)
        val root = "https://api.solnext.app/v1/models-service/v1/"
        for ((capability, path) in mapOf("image" to "images/generations", "video" to "videos", "speech" to "audio/speech")) {
            val model = offers.getValue(capability)
            val body = buildJsonObject { put("model", model.id) }.toString().toRequestBody("application/json".toMediaType())
            val req = ManagedMediaRequest.request(model, body, null)
            assertEquals("POST", req.method)
            assertEquals(root + path, req.url.toString())
            assertNull(req.header("Authorization"))
            assertThrows(ModelServiceDenied::class.java) { ManagedMediaRequest.request(model.copy(id = "go-other"), body, null) }
            assertThrows(ModelServiceDenied::class.java) { ManagedMediaRequest.request(model, body, "job") }
        }
        val asr = offers.getValue("transcription")
        val audio = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("model", asr.id).build()
        assertEquals(root + "audio/transcriptions", ManagedMediaRequest.request(asr, audio, null).url.toString())
        assertThrows(ModelServiceDenied::class.java) { ManagedMediaRequest.request(asr.copy(id = "go-other"), audio, null) }
        assertThrows(ModelServiceDenied::class.java) { ManagedMediaRequest.request(asr, null, "job") }
        val video = offers.getValue("video")
        val poll = ManagedMediaRequest.request(video, null, "job_1")
        assertEquals("GET", poll.method)
        assertEquals(root + "videos/job_1", poll.url.toString())
        val content = ManagedMediaRequest.request(video, null, "job_1", videoContent = true)
        assertEquals("GET", content.method)
        assertEquals(root + "videos/job_1/content", content.url.toString())
        assertEquals("video/mp4", content.header("Accept"))
        assertThrows(ModelServiceDenied::class.java) { wire.mediaUrl("video", videoContent = true) }
        assertThrows(ModelServiceDenied::class.java) { wire.mediaUrl("image", "job", videoContent = true) }
        for (id in listOf(null, "", "..", "other/path", "https://invalid", "a".repeat(161))) {
            assertThrows(ModelServiceDenied::class.java) { ManagedMediaRequest.request(video, null, id) }
        }
    }
}
