// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.auth.SolModelServiceProtocol as Service
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import ai.sol.next.core.net.SolProviderGateway as Gateway
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SharedScreenReactionTest {
    private fun route(snapshot: PrimaryRouteSnapshot, profile: String = "test") = SelectedBuilderRoute(
        CandidateModel(profile, snapshot.model, snapshot.baseUrl, snapshot.model, snapshot.apiKey, snapshot.protocol),
        snapshot, "high", false, 0,
    )
    private val trial = route(ManagedChatRoute.snapshot(), Service.PROFILE_ID + ":test")
    private val custom = PrimaryRouteSnapshot("https://example.invalid/v1", "example", "gpt-4o", "openai_chat")
    private val request = Json.parseToJsonElement("""{"input":[{"role":"user","content":"now"}]}""").jsonObject
    private fun sample(n: Int, bytes: Int = 1024) = LiveReactionTrail().apply {
        repeat(n) { i -> screen(listOf("OK"), i + 1, emptyList(), ByteArray(bytes) { (i + 1).toByte() }) }
    }
    private fun content(r: JsonObject) =
        r.getValue("input").jsonArray.last().jsonObject.getValue("content").jsonArray
    private fun photos(r: JsonObject) = content(r).filter { it.jsonObject["type"] == JsonPrimitive("input_image") }

    @Test fun trialSupportsImagesButUnknownTextProvidersDoNot() {
        assertTrue(SharedScreenReaction.supportsImages(trial))
        assertFalse(SharedScreenReaction.supportsImages(route(custom.copy(model = "text-only-unknown"))))
    }

    @Test fun automaticChatRetainsLiveReactionAfterSavingAProfile() {
        fun automatic(url: String, model: String = custom.model) = route(custom.copy(
            model = model, baseUrl = Gateway.normalizeGatewayBaseUrl(url),
            protocol = Gateway.automaticProtocol(url, modelId = model),
        ))
        val chat = automatic("https://relay.invalid/v1/chat/completions")
        assertTrue(SharedScreenReaction.supported(chat))
        assertTrue(SharedScreenReaction.supportsImages(chat))
        val text = automatic("https://api.deepseek.com/v1", "deepseek-chat")
        assertTrue(SharedScreenReaction.supported(text))
        assertFalse(SharedScreenReaction.supportsImages(text))
        assertFalse(SharedScreenReaction.supported(automatic("http://relay.invalid/v1/chat/completions")))
        assertFalse(SharedScreenReaction.supported(automatic("https://relay.invalid/v1/responses")))
        assertFalse(SharedScreenReaction.supported(automatic("https://api.anthropic.com/v1/messages")))
    }

    @Test fun studioUsesSelectedNativeOrCompatibleRouteForScreenUpdates() {
        val base = "https://generativelanguage.googleapis.com/v1beta"
        for (mode in listOf("auto", "gemini", "openai_chat")) {
            val selected = route(custom.copy(model = "models/gemini-2.5-flash", baseUrl = base, protocol = mode))
            assertTrue(mode, SharedScreenReaction.supported(selected))
            assertTrue(mode, SharedScreenReaction.supportsImages(selected))
        }
        val native = custom.copy(model = "gemini-3-flash-preview", baseUrl = base, protocol = "gemini")
        assertFalse(SharedScreenReaction.supported(route(native.copy(apiKey = ""))))
        assertFalse(SharedScreenReaction.supported(route(native.copy(baseUrl = "https://relay.invalid/v1beta"))))
        assertFalse(SharedScreenReaction.supported(route(native.copy(baseUrl = "$base?key=no"))))
        assertFalse(SharedScreenReaction.supported(route(native.copy(model = "gemini-2.5-flash-image"))))
    }

    @Test fun keepLastFiveComparisonsInOrder() {
        val t = sample(16)
        val result = t.attach(request)
        val photos = photos(result)
        assertEquals(5, photos.size)
        assertEquals(12, t.size)
        val values = photos.map {
            val b64 = it.jsonObject.getValue("image_url").jsonPrimitive.content.substringAfter(',')
            java.util.Base64.getDecoder().decode(b64).first().toInt()
        }
        assertEquals((12..16).toList(), values)
        assertFalse(request.toString().contains("data:image"))
        assertTrue(result.getValue("instructions").jsonPrimitive.content.contains("before above"))
    }

    @Test fun cliKeepsUserMediaInsteadOfAutomaticCrops() {
        val r = Json.parseToJsonElement("""{"input":[{"role":"user","content":[
            {"type":"input_text","text":"now"},{"type":"input_image","image_url":"saved"}]}]}""").jsonObject
        val augmented = sample(6).attach(r)
        assertEquals(1, photos(augmented).size)
        assertFalse(augmented.toString().contains("data:image"))
        assertTrue(augmented.toString().contains("saved"))
        assertTrue(augmented.toString().contains("visual_change"))
    }

    @Test fun keepWithinTheBudgetEvenOnDetailedImages() {
        assertEquals(2, photos(sample(6,60_000).attach(request)).size)
        assertFalse(sample(2,65_000).attach(request).toString().contains("data:image"))
    }

    @Test fun everyLeaseChangeDropsPixels() {
        val t = sample(5)
        assertFalse(t.copyForControl().attach(request).toString().contains("data:image"))
        t.close()
        assertSame(request, t.attach(request))
    }

    @Test fun userDocumentsDoNotCompeteWithPassiveImages() {
        val r = Json.parseToJsonElement("""{"input":[{"role":"user","content":[
          {"type":"input_file","file_id":"existing"}]}]}""").jsonObject
        val result = sample(3).attach(r)
        assertTrue(result.toString().contains("existing"))
        assertFalse(result.toString().contains("data:image"))
    }

    @Test fun imagesReachNormalChatOnlyInTheSelectedUserTurn() {
        val trail = LiveReactionTrail()
        trail.screen(listOf("OK"), 1, emptyList(), byteArrayOf(-1, -40, -1, -32, 0, 16, 74, 70, 73, 70, -1, -39))
        val result = ManagedChatRoute.payload(trail.attach(request), "high")
        assertTrue(result.toString().contains("data:image/jpeg"))
        assertTrue(result.toString().contains("live_virtual_screen"))
        assertTrue(result.toString().contains("now"))
        assertFalse(result.toString().contains("automatic_reactions"))
    }
}
