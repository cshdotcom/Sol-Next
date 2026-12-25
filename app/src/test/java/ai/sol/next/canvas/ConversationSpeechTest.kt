// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.voice.SolVoiceEngineMode
import org.junit.Assert.*
import org.junit.Test

class ConversationSpeechTest {
    @Test fun inheritedTextModelAllowsFreeAudioWithoutChangingChatOrExplicitVoice() {
        val chat = SolCcSwitchStore.ProviderProfile("chat", "Chat", "openai",
            baseUrl = "https://api.openai.com/v1", apiKey = "fixture", chatModel = "text-only")
        val state = SolCcSwitchStore.CcSwitchState(profiles = listOf(chat), activeChatProfileId = chat.id)
        val shared = SolCcSwitchStore.conversationVoiceProfile(state)
        assertEquals("text-only", shared?.voiceModel)
        assertTrue(sharedTextVoice(state, shared))
        val auto = SolRealtimeVoiceConfig()
        assertTrue(offerSponsoredSpeech(auto, state, shared))
        assertTrue(offerSponsoredSpeech(auto, state, null))
        assertFalse(offerSponsoredSpeech(auto.copy(freeCloudVoiceEnabled = false), state, shared))
        assertFalse(offerSponsoredSpeech(auto.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY), state, shared))
        assertFalse(offerSponsoredSpeech(auto.copy(engineMode = SolVoiceEngineMode.CUSTOM_REALTIME_API), state, null))
        assertEquals("", chat.voiceModel)
        val audio = state.copy(profiles = listOf(chat.copy(chatModel = "gpt-realtime")))
        val realtime = SolCcSwitchStore.conversationVoiceProfile(audio)
        assertTrue(MobileRealtimeWire.supports(realtime))
        assertFalse(sharedTextVoice(audio, realtime))
        assertFalse(offerSponsoredSpeech(auto, audio, realtime))
        val voice = chat.copy(id = "voice", voiceModel = "gpt-realtime")
        val separate = state.copy(profiles = listOf(chat, voice), activeVoiceProfileId = voice.id)
        assertEquals(voice, SolCcSwitchStore.conversationVoiceProfile(separate))
        assertFalse(offerSponsoredSpeech(auto, separate, voice))
        val cleared = separate.copy(profiles = listOf(chat, voice.copy(voiceModel = "")))
        assertEquals("", SolCcSwitchStore.conversationVoiceProfile(cleared)?.voiceModel)
        assertEquals(chat, SolCcSwitchStore.resolveExplicitOrSingleAutoModule(cleared, "chat"))
    }

    @Test fun routesAreConversationScoped() {
        assertEquals("/", mobileChatPath("/"))
        assertEquals("/thread/Ab_c-01", mobileChatPath("/thread/Ab_c-01"))
        for (invalid in listOf("", "/settings", "/thread/", "/thread/..", "//thread/a", "/thread/a/s",
            "/thread/a%2F", "/thread/a?draft", "/thread/" + "a".repeat(161))) {
            assertEquals("", mobileChatPath(invalid))
        }
    }

    @Test fun localOnlyAndExplicitModelsTakePriorityOverSponsoredVoice() {
        for (mask in 0..15) {
            val local = mask and 8 != 0
            val realtime = mask and 4 != 0
            val asr = mask and 2 != 0
            val sponsored = mask and 1 != 0
            val route = speechPath(local, realtime, asr, sponsored)
            assertEquals(when(mask) {
                1 -> SpeechPath.SPONSORED
                in 2..3 -> SpeechPath.TRANSCRIBE
                in 4..7 -> SpeechPath.REALTIME
                else -> SpeechPath.DEVICE
            }, route)
        }
    }

    @Test fun explicitRealtimeConfigurationOnlySetsVoiceModel() {
        val config = SolRealtimeVoiceConfig(engineMode = SolVoiceEngineMode.CUSTOM_REALTIME_API,
            wsEndpoint = "wss://api.openai.com/v1/realtime", model = "gpt-realtime", apiKey = "fixture-key")
        val profile = requireNotNull(configuredSpeechProfile(config, null))
        assertEquals("gpt-realtime", profile.voiceModel)
        assertTrue(MobileRealtimeWire.supports(profile))
        assertNull(configuredSpeechProfile(config.copy(engineMode = SolVoiceEngineMode.LOCAL_ONLY), profile))
    }

    @Test fun voiceChatCannotSendScreenDataOrAskForASecondAnswer() {
        val writes = mutableListOf<String>()
        val protocol = RealtimeWireProtocol(send = { writes.add(it) }, queued = { 0L }, emit = {}, transcriptionOnly = true)
        assertTrue(protocol.open())
        assertTrue(writes.single().contains("Transcribe only"))
        assertFalse(writes.single().contains("latest image"))
        assertTrue(protocol.receive(writes.single().replace("session.update", "session.updated")))
        assertTrue(protocol.audio(byteArrayOf(0,0)))
        assertFalse(protocol.frame(byteArrayOf(-1,-40,1,2,-1,-39)))
        assertFalse(protocol.describe())
        assertEquals(2, writes.size)
    }
}
