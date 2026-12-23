// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.canvas.MobileRealtimeWire.Event
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic GA event sequences. No microphone, screenshot, credentials, or network required. */
class MobileRealtimeWireTest {
    private val profile = ProviderProfile(
        id = "synthetic", name = "Voice", kind = "custom", baseUrl = "https://voice.test/v1",
        apiKey = "fixture-only", chatModel = "gpt-realtime", voiceModel = "gpt-realtime-2.1"
    )
    private val image = byteArrayOf(-1, -40, 0, 1, -1, -39)
    private val pcm = byteArrayOf(0, 1, 2, 3)
    private val sent = mutableListOf<JsonObject>()
    private val events = mutableListOf<Event>()
    private var time = 0L
    private var count = 0L
    private var writable = true
    private val wire = RealtimeWireProtocol(
        send = { if (writable) sent.add(Json.parseToJsonElement(it).jsonObject) else false },
        queued = { count }, emit = { events.add(it) }, now = { time }
    )
    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun receive(event: String) = assertTrue(wire.receive(event))
    private fun ready() {
        assertTrue(wire.open())
        val config = sent.single().obj("session")
        receive("""{"type":"session.created"}""")
        assertTrue(events.isEmpty())
        receive("""{"type":"session.updated","session":$config}""")
        assertEquals(listOf(Event.Ready), events)
    }
    private fun start(id: String) = receive("""{"type":"input_audio_buffer.speech_started","item_id":"$id"}""")
    private fun end(id: String) {
        receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"$id"}""")
        receive("""{"type":"input_audio_buffer.committed","item_id":"$id"}""")
    }
    private fun complete(id: String, text: String) =
        receive("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"$id","transcript":"$text"}""")
    private fun frame(): String {
        assertTrue(wire.frame(image))
        val item = sent.last { it.str("type") == "conversation.item.create" }.obj("item")
        val id = item.str("id")
        receive("""{"type":"conversation.item.added","item":{"id":"$id"}}""")
        return id
    }
    private fun ask(): String {
        start("t1")
        end("t1")
        complete("t1", "这里是什么？")
        assertTrue(wire.describe())
        assertFalse(wire.describe())
        return sent.last().obj("response").obj("metadata").str("question")
    }
    private fun created(tag: String) =
        receive("""{"type":"response.created","response":{"metadata":{"question":"$tag"},"id":"r_$tag"}}""")
    private fun answer(tag: String) = receive(
        """{"type":"response.done","response":{"metadata":{"question":"$tag"},"id":"r_$tag","status":"completed",
        "output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"日历"}]}]}}"""
    )

    @Test fun onlyAnExplicitRealtimeVoiceModelAndSecureUrlCanStart() {
        assertFalse(MobileRealtimeWire.supports(null))
        for (model in listOf("gpt-realtime", "gpt-realtime-mini-2025-10-06", "gpt-realtime-1.5", "gpt-realtime-2.1")) {
            assertTrue(MobileRealtimeWire.supports(profile.copy(voiceModel = model)))
        }
        for (model in listOf("", "whisper-1", "gpt-realtime-transcribe", "gpt-realtime?token=1", "gpt-realtime-x")) {
            assertFalse(MobileRealtimeWire.supports(profile.copy(voiceModel = model)))
        }
        for (url in listOf("ws://voice.test", "http://127.0.0.1", "https://x@voice.test", "https://voice.test?k=x",
            "https://voice.test/#x", "https://api.deepseek.com", "https://voice.test/v1/../other")) {
            assertFalse(MobileRealtimeWire.supports(profile.copy(baseUrl = url)))
        }
        for (url in listOf("https://voice.test", "https://voice.test/v1/chat/completions", "https://voice.test/v1/responses",
            "wss://voice.test/v1/realtime/")) {
            assertEquals("https://voice.test/v1/realtime?model=gpt-realtime-2.1",
                MobileRealtimeWire.endpoint(profile.copy(baseUrl = url)).toString())
        }
        assertFalse(MobileRealtimeWire.supports(profile.copy(protocol = "anthropic")))
        assertFalse(MobileRealtimeWire.supports(profile.copy(apiKey = "")))
        assertFalse(MobileRealtimeWire.supports(profile.copy(apiKey = "bad\nkey")))
    }

    @Test fun voiceAndVisionWaitForConfirmedGaSession() {
        assertFalse(wire.audio(pcm))
        assertFalse(wire.frame(image))
        assertFalse(wire.describe())
        ready()
        val input = sent.single().obj("session").obj("audio").obj("input")
        assertEquals("audio/pcm", input.obj("format").str("type"))
        assertEquals("24000", input.obj("format").str("rate"))
        assertEquals("server_vad", input.obj("turn_detection").str("type"))
        assertEquals("300", input.obj("turn_detection").str("silence_duration_ms"))
        assertEquals("false", input.obj("turn_detection").str("create_response"))
        assertEquals("gpt-4o-mini-transcribe", input.obj("transcription").str("model"))
        assertTrue(wire.audio(pcm))
        assertEquals("input_audio_buffer.append", sent.last().str("type"))
        assertEquals("AAECAw==", sent.last().str("audio"))
        wire.close()
        assertFalse(wire.audio(pcm))
        assertFalse(wire.frame(image))
        assertFalse(wire.receive("""{"type":"error"}"""))
        assertEquals(listOf(Event.Ready), events)
    }

    @Test fun serverCannotEnableAutomaticResponses() {
        assertTrue(wire.open())
        val changed = sent.single().obj("session").toString().replace("\"create_response\":false", "\"create_response\":true")
        assertFalse(wire.receive("""{"type":"session.updated","session":$changed}"""))
        assertEquals(listOf(Event.Failure), events)
    }

    @Test fun reverseCompletionsHaveOneFinalPerTurnAndPartialDeltasAreDeduplicated() {
        ready()
        start("a")
        start("a")
        end("a")
        val delta = """{"type":"conversation.item.input_audio_transcription.delta","event_id":"e1","item_id":"a","delta":"你"}"""
        receive(delta)
        receive(delta)
        receive(delta.replace("e1", "e2").replace("你", "好"))
        start("b")
        end("b")
        complete("b", "第二")
        assertTrue(events.none { it is Event.Final })
        complete("a", "你好")
        complete("a", "重复")
        complete("b", "重复")
        assertEquals(listOf(Event.Ready, Event.Started, Event.Ended, Event.Partial("你"), Event.Partial("你好"),
            Event.Started, Event.Ended, Event.Final("你好"), Event.Final("第二")), events)
        assertEquals(1, sent.size)
        assertFalse(wire.describe())
        assertFalse(events.toString().contains("你好"))
    }

    @Test fun latestImageAndActualQuestionOnlyProduceOneTextAnswer() {
        ready()
        val first = frame()
        val last = frame()
        assertNotEquals(first, last)
        assertEquals("conversation.item.delete", sent.last().str("type"))
        assertEquals(first, sent.last().str("item_id"))
        assertFalse(wire.describe())
        val tag = ask()
        val request = sent.last().obj("response")
        val input = request.getValue("input").jsonArray
        assertEquals("item_reference", input[0].jsonObject.str("type"))
        assertEquals(last, input[0].jsonObject.str("id"))
        assertEquals("这里是什么？", input[1].jsonObject.getValue("content").jsonArray[0].jsonObject.str("text"))
        assertEquals("none", request.str("conversation"))
        assertEquals("none", request.str("tool_choice"))
        assertEquals("[]", request["tools"].toString())
        assertEquals("""["text"]""", request["output_modalities"].toString())
        created(tag)
        receive("""{"type":"response.output_text.delta","delta":"不应朗读"}""")
        assertFalse(wire.frame(image))
        assertTrue(events.none { it is Event.Answer })
        answer(tag)
        answer(tag)
        assertEquals(listOf(Event.Answer("日历")), events.filterIsInstance<Event.Answer>())
    }

    @Test fun cancelBeforeServerCreatesReplyStillCancelsOnlyThatReply() {
        ready()
        frame()
        val tag = ask()
        start("next")
        assertTrue(sent.none { it.str("type") == "response.cancel" })
        created(tag)
        assertEquals("response.cancel", sent.last().str("type"))
        assertEquals("r_$tag", sent.last().str("response_id"))
        end("next")
        complete("next", "下一轮")
        assertTrue(wire.describe())
        val fresh = sent.last().obj("response").obj("metadata").str("question")
        created(fresh)
        answer(tag)
        assertTrue(events.none { it is Event.Answer })
        answer(fresh)
        assertEquals(1, events.filterIsInstance<Event.Answer>().size)
    }

    @Test fun interruptAfterCreationIgnoresRacingCompletion() {
        ready()
        frame()
        val tag = ask()
        created(tag)
        start("second")
        val id = sent.last().str("event_id")
        answer(tag)
        receive("""{"type":"error","error":{"code":"response_cancel_not_active","event_id":"$id"}}""")
        assertTrue(events.none { it is Event.Answer || it is Event.Failure })
    }

    @Test fun modelActionIsNeverDelivered() {
        ready()
        frame()
        created(ask())
        assertFalse(wire.receive("""{"type":"response.output_item.added","item":{"type":"function_call"}}"""))
        assertEquals(Event.Failure, events.last())
        assertTrue(events.none { it is Event.Answer })
    }

    @Test fun completedReplyWalksReasoningAndMultipleTextPartsWithoutChangingOutput() {
        ready()
        frame()
        val tag = ask()
        created(tag)
        receive("""{"type":"response.done","response":{"metadata":{"question":"$tag"},"id":"r_$tag","status":"completed",
            "output":[{"type":"reasoning","summary":[]},
            {"type":"message","role":"assistant","content":[{"type":"output_text","text":"一"},{"type":"output_text","text":"二"}]},
            {"type":"message","role":"assistant","content":[{"type":"output_text","text":"三"}]}]}}""")
        assertEquals(listOf("一二三"), events.filterIsInstance<Event.Answer>().map { it.text })
    }

    @Test fun congestedOrPendingFramesDropButOverloadedAudioEndsTheSession() {
        ready()
        count = 20_000
        assertFalse(wire.frame(image))
        assertTrue(wire.audio(pcm))
        count = 0
        assertTrue(wire.frame(image))
        assertFalse(wire.frame(image))
        assertTrue(wire.audio(pcm))
        count = 600_000
        assertFalse(wire.audio(pcm))
        assertFalse(wire.audio(pcm))
        assertEquals(listOf(Event.Ready, Event.Failure), events)
    }

    @Test fun aFailedAudioWriteCannotBeReplayed() {
        ready()
        writable = false
        assertFalse(wire.audio(pcm))
        writable = true
        assertFalse(wire.audio(pcm))
        assertEquals(1, sent.size)
        assertEquals(listOf(Event.Ready, Event.Failure), events)
    }

    @Test fun incompleteTranscriptionTimesOutWithoutReplay() {
        ready()
        start("a")
        end("a")
        time = 26_000L
        assertFalse(wire.checkTimeout())
        assertEquals(Event.Failure, events.last())
        assertEquals(1, sent.size)
    }

    @Test fun malformedOrFailedEventsCannotLeakServerText() {
        ready()
        assertFalse(wire.receive("""{"type":"conversation.item.input_audio_transcription.failed","error":"sensitive"}"""))
        assertFalse(wire.receive("bad"))
        assertEquals(listOf(Event.Ready, Event.Failure), events)
    }

    @Test fun explicitCloseBeforeConnectIsSilentAndTerminal() {
        val client = MobileRealtimeWire { events.add(it) }
        client.close()
        assertFalse(client.connect(profile))
        assertFalse(client.audio(pcm))
        assertFalse(client.frame(image))
        assertFalse(client.describe())
        assertTrue(events.isEmpty())
    }
}
