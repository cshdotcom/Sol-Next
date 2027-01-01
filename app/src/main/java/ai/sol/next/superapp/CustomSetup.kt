// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.bridge.SolWebModelCatalog
import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.core.v2.SolAnyModelMasterEngine as Models
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/** Parse the user's own endpoint locally. Neither credentials nor the original input are logged. */
internal object CustomSetup {
    class Draft(val baseUrl: String, val protocol: String, val key: String, val model: String, val preference: String)

    private val officialHosts = ModelSetupAdvisor.Provider.entries.map { URI(it.baseUrl).host }
    private val loopback = setOf("localhost", "127.0.0.1", "::1")
    private val pathSegment = Regex("""[a-zA-Z0-9._~-]+""")
    private val credential = Regex("""[a-zA-Z0-9_.+/-]{8,1024}={0,2}""")
    private val reservedKey = listOf("AIza", "AQ.", "sk-proj-", "sk-ant-", "sk-or-v1-", "ya29.", "eyJ")
    private val placeholder = Regex(
        """(?i)(?:^|[-_])(?:your(?:[-_]?api)?[-_]?key|replace[-_]?me|api[-_]?key[-_]?here|placeholder|x{4,}|change[-_]?me|example)(?:$|[-_])""",
    )
    private val modelId = Regex("""[a-zA-Z0-9][a-zA-Z0-9_.-]*(?:[/:][a-zA-Z0-9][a-zA-Z0-9_.-]*){0,12}""")

    fun validKey(key: String): Boolean = key.length <= 1024 && credential.matches(key) && ".." !in key &&
        reservedKey.none { key.startsWith(it) } && !placeholder.containsMatchIn(key) && key.toSet().size > 2

    fun validModel(id: String): Boolean = id.length in 1..180 && modelId.matches(id) && ".." !in id &&
        reservedKey.none { id.startsWith(it) } && !id.startsWith("sk-") && !placeholder.containsMatchIn(id)

    fun validBase(baseUrl: String): Boolean {
        if (baseUrl.length !in 8..2048 || baseUrl.any { it.isWhitespace() || it.isISOControl() || it in "@#?\\%" }) return false
        val uri = runCatching { URI(baseUrl) }.getOrNull() ?: return false
        val url = baseUrl.toHttpUrlOrNull() ?: return false
        if (uri.host == null || uri.rawAuthority.endsWith(':') || uri.port == 0 || url.host.endsWith('.')) return false
        if (!url.isHttps && url.host !in loopback) return false
        if (url.host !in loopback && '.' !in url.host && ':' !in url.host) return false
        if (officialHosts.any { url.host == it || url.host.startsWith("$it.") }) return false
        val path = uri.rawPath.orEmpty().removeSuffix("/")
        return path.isEmpty() || path.removePrefix("/").split('/').all {
            pathSegment.matches(it) && it != "." && it != ".." && !it.startsWith("sk-") &&
                reservedKey.none { key -> it.startsWith(key) }
        }
    }

    private val nativePath = Regex("""(?i)/models/([^/]+):(?:streamGenerateContent|generateContent)$""")
    private val jsonKey = Regex("""(?:^|,)\s*"[^"\\]+"\s*:""")
    private val field = Regex(
        """(?i)(?<!\S)(?:export\s+)?(api\s+key|base\s+url|api\s+url|[a-z0-9_-]+|[\u4e00-\u9fff]+(?:ID)?)\s*(?:=|：|:(?!//))\s*(?:Bearer\s+)?(?:"([^"]*)"|'([^']*)'|([^\s"']+))""",
    )

    fun parse(text: String): Draft? {
        if (text.length !in 1..8192 || text.any { it.isISOControl() && it !in "\t\r\n" }) return null
        val input = text.trim()
        val fields = linkedMapOf<String, String>()
        fun put(name: String, value: String): Boolean {
            val label = name.lowercase(Locale.ROOT).replace(Regex("""[ _-]"""), "")
                .removePrefix("openai").removePrefix("anthropic").removePrefix("gemini")
            val type = when (label) {
                "base", "baseurl", "apibase", "apibaseurl", "apiurl", "url", "endpoint", "apiendpoint", "googlebaseurl",
                "地址", "接口地址", "服务地址", "中转地址", "端点", "接口" -> "url"
                "apikey", "key", "token", "authtoken", "authorization", "xapikey", "xgoogapikey", "密钥", "令牌" -> "key"
                "model", "modelid", "chatmodel", "模型", "模型id" -> "model"
                "protocol", "wire", "wireapi", "apiformat", "协议" -> "protocol"
                "preference", "偏好" -> "preference"
                else -> return false
            }
            if (value.isBlank() || type in fields) return false
            fields[type] = value.trim()
            return true
        }

        if (input.startsWith("{")) {
            val obj = runCatching { Json.parseToJsonElement(input) as? JsonObject }.getOrNull() ?: return null
            // Reject duplicate keys, including duplicates discarded by JSON decoders.
            if (jsonKey.findAll(input.drop(1)).count() != obj.size) return null
            for ((name, value) in obj) {
                if (value !is JsonPrimitive || !value.isString || !put(name, value.content)) return null
            }
        } else {
            var invalid = false
            val plain = input.replace(Regex("""[，,；;]"""), " ")
                .replace(Regex("""(?i)\b(?:api)\s*地址"""), "地址")
            val remaining = field.replace(plain) { m ->
                if (!put(m.groupValues[1], m.groupValues.drop(2).firstOrNull { it.isNotEmpty() }.orEmpty())) invalid = true
                " "
            }
            if (invalid) return null
            val hints = mutableListOf<String>()
            for (word in remaining.split(Regex("""\s+""")).filter { it.isNotEmpty() }) {
                val token = word.removeSurrounding("\"").removeSurrounding("'")
                when {
                    "://" in token -> if (!put("url", token)) return null
                    token.equals("Bearer", true) -> continue
                    token.all { it.isLetter() } && ModelSetupAdvisor.parse(token).preference != "balanced" -> hints.add(token)
                    validKey(token) && (token.length >= 16 || token.any { !it.isLetter() }) ->
                        if (!put("key", token)) return null
                    else -> return null
                }
            }
            if (hints.isNotEmpty() && !put("preference", hints.joinToString(" "))) return null
        }
        return parseFields(fields)
    }

    // Keep typed fields separate. A pasted newline in an ID must never be parsed
    // as another endpoint or credential.
    fun fromFields(url: String, key: String, model: String): Draft? {
        val fields = mapOf("url" to url.trim(), "key" to key.trim(), "model" to model.trim())
        if (!validModel(fields.getValue("model"))) return null
        return parseFields(fields)
    }

    fun keylessLocal(base: String): Boolean = base.toHttpUrlOrNull()?.host in loopback

    private fun parseFields(fields: Map<String, String>): Draft? {
        val raw = fields["url"]?.trimEnd('/') ?: return null
        val native = nativePath.find(raw)
        val endpoint = if (native == null) raw else raw.substring(0, native.range.first)
        if (!validBase(endpoint)) return null
        val inferred = when {
            native != null -> Gateway.PROTO_GEMINI
            endpoint.endsWith("/chat/completions", true) -> Gateway.PROTO_OPENAI
            endpoint.endsWith("/responses", true) -> Gateway.PROTO_OPENAI_RESPONSES
            endpoint.endsWith("/messages", true) -> Gateway.PROTO_ANTHROPIC
            else -> Gateway.PROTO_AUTO
        }
        val requested = fields["protocol"]?.replace(' ', '_')?.replace('/', '_')
        val protocol = Gateway.normalizeProtocol(requested)
        if (requested != null && protocol == Gateway.PROTO_AUTO && !requested.equals("auto", true)) return null
        if (protocol != Gateway.PROTO_AUTO && inferred != Gateway.PROTO_AUTO && protocol != inferred) return null
        val embedded = native?.groupValues?.get(1)
        val model = fields["model"] ?: embedded.orEmpty()
        if (embedded != null && embedded != model || model.isNotBlank() && !validModel(model)) return null
        val key = fields["key"].orEmpty()
        if (key.isNotEmpty() && (!validKey(key) || key in raw || key in model)) return null
        val base = Gateway.normalizeGatewayBaseUrl(endpoint.toHttpUrlOrNull()?.toString() ?: return null)
        if (!validBase(base)) return null
        val preference = ModelSetupAdvisor.parse(fields["preference"].orEmpty()).preference
        return Draft(base, Gateway.automaticProtocol(raw, protocol, model), key, model, preference)
    }

    private val specialist = Regex("""(?:^|[-_./:])(?:live|video|robotics|search|research|computer-use|translation|diarize|stt|asr|tts|embedding|reranker|image|moderation)(?:$|[-_.:/])""")

    fun rank(
        baseUrl: String, models: List<String>, metadata: List<Gateway.ModelMetadata>, preference: String,
    ): List<String> {
        if (!validBase(baseUrl)) return emptyList()
        return rankCatalog(baseUrl, models, metadata, preference)
    }

    /** Local ranking only. No credential or URL is used to contact a provider. */
    internal fun rankCatalog(
        baseUrl: String, models: List<String>, metadata: List<Gateway.ModelMetadata>, preference: String = "balanced",
    ): List<String> {
        val mode = ModelSetupAdvisor.parse(preference).preference
        val byId = metadata.associateBy { it.id }
        return Gateway.filterAllowedModels(models, baseUrl).asSequence().filter { id ->
            val bare = Models.normalizeBareModelId(id)
            val facts = byId[id]
            val inputs = facts?.inputModalities.orEmpty()
            val outputs = facts?.outputModalities.orEmpty()
            validModel(id) && !SolWebModelCatalog.isNonReasoningUtilityModel(id) &&
                !specialist.containsMatchIn(bare) && facts?.supportsGenerateContent != false &&
                (outputs.isEmpty() || "text" in outputs) &&
                (mode != "free" || id.endsWith(":free")) &&
                (mode != "vision" || if (inputs.isEmpty()) Models.isKnownVisionModel(id) else "image" in inputs)
        }.sortedByDescending { id ->
            val segments = Models.normalizeBareModelId(id).split('-', '_', '.')
            val quick = segments.any { it in fast }
            val smart = segments.any { it in quality }
            val conversational = segments.any { it in chat }
            ModelSetupAdvisor.capabilityPriority(byId[id], mode) * 4 + when (mode) {
                "quality" -> if (smart) 3 else if (quick) 0 else 1
                "fast" -> if (quick) 3 else if (smart) 0 else 1
                else -> if (conversational) 2 else 1
            }
        }.toList()
    }

    private val fast = setOf("mini", "nano", "lite", "flash", "haiku", "fast", "turbo")
    private val quality = setOf("opus", "pro", "ultra", "max", "reasoner", "thinking")
    private val chat = setOf("chat", "instruct", "assistant", "sonnet", "flash", "mini", "gpt", "claude", "gemini")
}
