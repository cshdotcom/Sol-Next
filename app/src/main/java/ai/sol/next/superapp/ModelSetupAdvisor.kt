// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.SolWebModelCatalog
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine as Models
import java.net.URI
import java.util.Locale

/** Local parsing only. A pasted endpoint is evidence, never the request destination. */
internal object ModelSetupAdvisor {
    enum class Provider(val label: String, val baseUrl: String, val protocol: String) {
        GOOGLE("Google AI Studio", "https://generativelanguage.googleapis.com/v1beta", Gateway.PROTO_GEMINI),
        OPENAI("OpenAI", "https://api.openai.com/v1", Gateway.PROTO_OPENAI_RESPONSES),
        DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", Gateway.PROTO_OPENAI),
        ANTHROPIC("Anthropic", "https://api.anthropic.com/v1", Gateway.PROTO_ANTHROPIC),
        OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", Gateway.PROTO_OPENAI),
    }

    // No generated toString, serialization, logs or retention of the original text.
    class Draft(val provider: Provider?, val key: String, val conflict: Boolean, val preference: String = "balanced")

    private val keyPattern = Regex(
        """(?<![A-Za-z0-9_.-])(?:AIza[A-Za-z0-9_-]{30,}|AQ\.[A-Za-z0-9_-]{20,}|sk-[A-Za-z0-9_-]{8,})(?![A-Za-z0-9_.-])""",
    )
    private val assignment = Regex(
        """(?i)(?<![a-z0-9_])(?:([a-z0-9_]+)_)?(?:api[_ -]?)?key["']?\s*[=:：]\s*["']?(?:Bearer\s+)?([a-z0-9_.-]{10,})""",
    )
    private val endpoint = Regex(
        """(?i)(?<![a-z0-9_-])(?:[a-z][a-z0-9+.-]*://|(?:[a-z0-9_-]+\.){1,12}[a-z]{2,}(?![a-z0-9_-])|(?:\d{1,3}\.){3}\d{1,3})[^\s"'<>，。；,;]*""",
    )
    private val names = mapOf(
        Provider.GOOGLE to "google(?:[ _-]?generative[ _-]?ai)?|gemini|ai[ _-]?studio|谷歌|谷歌助手",
        Provider.OPENAI to "open[ _-]?ai|chatgpt",
        Provider.DEEPSEEK to "deep[ _-]?seek|深度求索",
        Provider.ANTHROPIC to "anthropic|claude",
        Provider.OPENROUTER to "open[ _-]?router",
    ).mapValues { (_, name) -> Regex("""(?i)(?<![a-z0-9])(?:$name)(?![a-z0-9])""") }

    fun parse(text: String): Draft {
        fun reject() = Draft(null, "", true)
        if (text.length > 8192 || '\u0000' in text) return reject()
        val keys = linkedSetOf<String>()
        val hints = linkedSetOf<Provider>()
        var unsafe = false
        val freeText = assignment.replace(text) { match ->
            val key = match.groupValues[2]
            val owner = match.groupValues[1].uppercase(Locale.ROOT).removeSuffix("_API")
            if (owner.isNotBlank() && !owner.equals("API", true) &&
                names.values.none { it.matches(owner) }) unsafe = true
            keys.add(key)
            " $owner "
        }
        val masked = keyPattern.replace(freeText) { match ->
            keys.add(match.value)
            " "
        }
        if (keys.size > 1) return reject()
        val key = keys.firstOrNull().orEmpty()
        if (key.length > 1024 || key.startsWith("ya29.") || key.startsWith("eyJ") ||
            key.isNotEmpty() && !keyPattern.matches(key)) return reject()
        when {
            key.startsWith("AIza") || key.startsWith("AQ.") -> hints.add(Provider.GOOGLE)
            key.startsWith("sk-proj-") -> hints.add(Provider.OPENAI)
            key.startsWith("sk-ant-") -> hints.add(Provider.ANTHROPIC)
            key.startsWith("sk-or-v1-") -> hints.add(Provider.OPENROUTER)
        }

        val words = endpoint.replace(masked) { match ->
            val url = match.value.let { if ("://" in it) it else "https://$it" }
            val uri = runCatching { URI(url) }.getOrNull()
            val provider = Provider.values().firstOrNull { URI(it.baseUrl).host.equals(uri?.host, true) }
            if (provider == null || uri == null || !uri.scheme.equals("https", true) ||
                uri.userInfo != null || uri.port !in setOf(-1, 443) || uri.query != null || uri.fragment != null) {
                unsafe = true
            } else hints.add(provider)
            " "
        }
        if (unsafe) return reject()
        for ((provider, pattern) in names) if (pattern.containsMatchIn(words)) hints.add(provider)
        if (hints.size > 1) return reject()
        return Draft(hints.firstOrNull(), key, false, extractPreference(words))
    }

    private fun extractPreference(words: String): String {
        val text = words.lowercase(Locale.ROOT)
        return when {
            Regex("""免费|不付费|零成本|\bfree\b""").containsMatchIn(text) -> "free"
            Regex("""视觉|识图|看图|读屏|图片|多模态|\b(?:vision|image|multimodal)\b""").containsMatchIn(text) -> "vision"
            Regex("""最强|高质量|高智|推理|深度思考|能力优先|\b(?:quality|best|smartest|reasoning)\b""").containsMatchIn(text) -> "quality"
            Regex("""速度|便宜|低价|省钱|快|低延迟|\b(?:fast|fastest|cheap|speed)\b""").containsMatchIn(text) -> "fast"
            else -> "balanced"
        }
    }

    private val specialist = Regex("""(?:^|[-_.])(?:live|robotics|search|research|instruct|computer-use|computer|transcription|translation|diarize|preview-tts|chatgpt)(?:[-_.]|$)""")
    private val safeId = Regex("""[A-Za-z0-9][A-Za-z0-9_.-]*(?:/[A-Za-z0-9][A-Za-z0-9_.-]*)?(?::free)?""")
    private val version = Regex("""(?:^|-)(\d{1,2})(?:[.-](\d{1,2}))?(?:$|-|o)""")

    /** Only rank IDs present in this account's catalog. Never guess a replacement model. */
    fun rank(
        provider: Provider, models: List<String>, metadata: List<Gateway.ModelMetadata>, preference: String,
    ): List<String> {
        val mode = extractPreference(preference)
        val facts = metadata.associateBy { Gateway.catalogId(it.id, provider.baseUrl) }
        return Gateway.filterAllowedModels(models, provider.baseUrl).asSequence()
            .map { Gateway.catalogId(it, provider.baseUrl) }.distinct()
            .filter { id ->
                val bare = Models.normalizeBareModelId(id)
                val info = facts[id]
                val output = info?.outputModalities.orEmpty()
                val input = info?.inputModalities.orEmpty()
                val supported = when (provider) {
                    Provider.GOOGLE -> bare.startsWith("gemini-") && info?.supportsGenerateContent != false
                    Provider.ANTHROPIC -> bare.startsWith("claude-")
                    Provider.DEEPSEEK -> bare.startsWith("deepseek-")
                    Provider.OPENAI -> bare.startsWith("gpt-") || Models.isOpenAiReasoningModel(bare)
                    Provider.OPENROUTER -> '/' in id
                }
                supported && id.length <= 256 && safeId.matches(id) &&
                    (provider == Provider.OPENROUTER || '/' !in id && ':' !in id) &&
                    !SolWebModelCatalog.isNonReasoningUtilityModel(id) && !specialist.containsMatchIn(bare) &&
                    (output.isEmpty() || "text" in output) &&
                    (mode != "free" || id.endsWith(":free")) &&
                    (mode != "vision" || if (input.isEmpty()) Models.isKnownVisionModel(id) else "image" in input)
            }
            .map { it to (capabilityPriority(facts[it], mode) * 1_000_000 + score(Models.normalizeBareModelId(it), mode)) }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
            .map { it.first }
            .toList()
    }

    // Explicit capabilities outrank a marketing suffix on automatic setup.
    // Missing metadata is "unknown", never a claim that tools are supported.
    internal fun capabilityPriority(facts: Gateway.ModelMetadata?, mode: String): Int {
        val tools = when (facts?.supportsTools) {
            true -> 8
            false -> -8
            null -> 0
        }
        if (mode == "fast") return tools
        val reasoning = if (facts?.supportsReasoning == true || !facts?.supportedLevels.isNullOrEmpty()) 2 else 0
        val vision = if (mode != "quality" && "image" in facts?.inputModalities.orEmpty()) 1 else 0
        return tools + reasoning + vision
    }

    /** Defaults for new cards only. Use the provider's spelling when it publishes a closed set. */
    fun recommendedEffort(
        baseUrl: String, modelId: String, metadata: List<Gateway.ModelMetadata>, preference: String = "balanced",
    ): String {
        val id = Gateway.catalogId(modelId, baseUrl)
        val facts = metadata.firstOrNull { Gateway.catalogId(it.id, baseUrl) == id }
        if (facts?.supportsReasoning == false || SolWebModelCatalog.isNonReasoningUtilityModel(id)) return "none"
        val levels = facts?.supportedLevels.orEmpty()
        val mode = extractPreference(preference)
        if (levels.isNotEmpty()) {
            val order = when (mode) {
                "fast" -> listOf("low", "fast", "minimal", "lowest", "medium", "balanced", "high")
                "quality" -> listOf("max", "xhigh", "ultra", "high", "deep", "medium", "low")
                else -> listOf("high", "deep", "medium", "balanced", "xhigh", "low", "minimal")
            }
            return order.firstOrNull { it in levels }
                ?: levels.firstOrNull { it !in setOf("off", "none", "disabled", "0") } ?: levels.first()
        }
        if (facts?.supportsReasoning != true && !SolWebModelCatalog.isKnownReasoningModel(id)) return "auto"
        return if (mode == "fast") "low" else "high"
    }

    private fun score(id: String, mode: String): Int {
        // The provider name "gemini" itself ends in "mini". Match ID segments only.
        val parts = id.split('-', '_')
        val fast = parts.any { it in fastFamilies }
        val strong = parts.any { it in strongFamilies }
        val priority = when (mode) {
            "fast" -> if (fast) 3 else if (strong) 0 else 1
            "quality" -> if (strong) 3 else if (fast) 0 else 2
            else -> when {
                "sonnet" in parts || fast && "nano" !in parts && "lite" !in parts -> 3
                strong -> 1
                else -> 2
            }
        }
        val release = version.find(id)?.groupValues
        val major = release?.get(1)?.toIntOrNull() ?: 0
        val minor = release?.get(2)?.toIntOrNull() ?: 0
        val preview = if ("preview" in id || "-exp" in id) 1 else 0
        return priority * 100_000 + major * 1000 + minor * 2 - preview
    }

    private val fastFamilies = setOf("flash", "mini", "nano", "lite", "haiku", "helium")
    private val strongFamilies = setOf("pro", "opus", "hydrogen", "neon")
}
