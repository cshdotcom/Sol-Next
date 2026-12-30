// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.SolWebModelCatalog
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile

/** Pure selection over configured cards. Catalog entries describe models, they never opt one in. */
internal object SolModuleMatcher {
    private val imageName = Regex("""(?:^|[-_.])(gpt-image|dall-e|dalle|imagen|flux|seedream|cogview|kolors|stable-diffusion|t2i|image-gen|image-preview)(?:[-_.\d]|$)""")
    private val videoName = Regex("""(?:^|[-_.])(sora|veo|kling|seedance|cogvideox|t2v|i2v|video-gen)(?:[-_.\d]|$)""")
    private val voiceName = Regex("""(?:^|[-_.])(realtime|whisper|transcribe|tts|asr|sensevoice|cosyvoice|paraformer)(?:[-_.\d]|$)""")
    private val agentName = Regex("""(?:^|[-_.])(codex|coder|coding|agent|reasoner|thinking)(?:[-_.]|$)""")

    private fun score(p: ProviderProfile, module: String): Int? {
        val slot = when (module) {
            "agent" -> p.agentModel
            "vision" -> p.visionModel
            "voice" -> p.voiceModel
            "image" -> p.imageModel
            "video" -> p.videoModel
            else -> ""
        }
        // Only borrow the card's chosen primary model. A different specialist's override is not a default.
        val chosen = slot.ifBlank { p.chatModel }.trim()
        if (chosen.isEmpty()) return null
        val id = SolProviderGateway.catalogId(chosen, p.baseUrl)
        val fact = p.modelMetadata.firstOrNull { it.id == id }
        val input = fact?.inputModalities.orEmpty()
        val output = fact?.outputModalities.orEmpty()
        val bare = SolAnyModelMasterEngine.normalizeBareModelId(id)
        val dedicated = slot.isNotBlank() || p.category == module && module != "chat"
        val text = output.isEmpty() || "text" in output
        val utility = imageName.containsMatchIn(bare) || videoName.containsMatchIn(bare) ||
            voiceName.containsMatchIn(bare) || SolWebModelCatalog.isNonReasoningUtilityModel(id)
        val capability = when (module) {
            "chat", "agent" -> {
                if (!text || fact?.supportsGenerateContent == false ||
                    input.isNotEmpty() && "text" !in input && input != listOf("image") ||
                    output.isEmpty() && (utility || p.category in listOf("image", "video", "voice")) && !dedicated
                ) return null
                when {
                    module == "chat" -> if ("text" in output) 20 else 10
                    fact?.supportsTools == false -> return null
                    fact?.supportsTools == true -> 60
                    fact?.supportsReasoning == true -> 40
                    agentName.containsMatchIn(bare) -> 30
                    else -> 10
                }
            }
            "vision" -> when {
                !text || fact?.supportsGenerateContent == false -> return null
                input.isNotEmpty() -> if ("image" in input) 60 else return null
                dedicated -> 40
                !utility && SolAnyModelMasterEngine.isKnownVisionModel(id, p.baseUrl) -> 25
                else -> return null
            }
            "voice" -> when {
                "audio" in input && "audio" in output -> 70
                "audio" in input || "audio" in output -> 50
                input.isNotEmpty() && output.isNotEmpty() -> return null
                "realtime" in bare && voiceName.containsMatchIn(bare) -> 45
                dedicated || voiceName.containsMatchIn(bare) -> 30
                else -> return null
            }
            "image", "video" -> when {
                output.isNotEmpty() -> if (module in output) 60 else return null
                dedicated -> 40
                (if (module == "image") imageName else videoName).containsMatchIn(bare) -> 25
                else -> return null
            }
            else -> return null
        }
        return capability + (if (dedicated) 30 else 0)
    }

    fun best(profiles: List<ProviderProfile>, module: String, chatId: String): ProviderProfile? =
        profiles.mapNotNull { p -> score(p, module)?.let { p to it } }
            .minWithOrNull(compareBy<Pair<ProviderProfile, Int>> { it.first.status == "degraded" }
                .thenByDescending { it.second }
                .thenByDescending { it.first.id == chatId }
                .thenBy { it.first.failoverPriority }
                .thenBy { it.first.lastTtftMs?.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
                .thenBy { it.first.id })
            ?.first?.let { SolCcSwitchStore.projectProfileForModule(it, module) }
}
