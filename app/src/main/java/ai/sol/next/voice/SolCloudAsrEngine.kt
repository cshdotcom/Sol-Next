/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * SOTA Cloud BYOK ASR Providers + Zero-Config Android Native SpeechRecognizer fallback.
 *
 * Replaces the 99 MB bundled on-device neural weights with instant-boot, highest-accuracy
 * cloud speech-to-text across 6 major providers plus automatic zero-key fallback to Android
 * system `SpeechRecognizer`.
 */
enum class SolAsrProvider(
    val id: String,
    val labelZh: String,
    val subtitleZh: String,
    val defaultEndpoint: String,
    val defaultModel: String,
    val fallbackModels: List<String> = emptyList(),
    val requiresApiKey: Boolean = true,
) {
    SOL_FREE_CLOUD(
        id = "sol_free_cloud",
        labelZh = "内置免费云端语音（推荐 · 免 API Key）",
        subtitleZh = "开箱即用，免下载模型、免配置密钥，亚秒级中英多语识别，断网自动回退本地",
        defaultEndpoint = SolFreeCloudVoiceClient.DEFAULT_ASR_URL,
        defaultModel = SolFreeCloudVoiceClient.DEFAULT_ASR_MODEL,
        requiresApiKey = false,
    ),
    SILICONFLOW_FREE(
        id = "siliconflow_free",
        labelZh = "硅基流动免费语音（国内直连）",
        subtitleZh = "官方免费语音识别额度，国内直连低延迟，自备硅基流动 API Key 即可使用",
        defaultEndpoint = "https://api.siliconflow.cn/v1/audio/transcriptions",
        defaultModel = "FunAudioLLM/SenseVoiceSmall",
    ),
    GROQ_WHISPER_TURBO(
        id = "groq_whisper_turbo",
        labelZh = "Groq Whisper v3 Turbo",
        subtitleZh = "亚秒级超快 Whisper Large v3 Turbo（免费额度高）",
        defaultEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
        defaultModel = "whisper-large-v3-turbo",
        fallbackModels = listOf("whisper-large-v3"),
    ),
    OPENAI_GPT4O_TRANSCRIBE(
        id = "openai_gpt4o_transcribe",
        labelZh = "OpenAI GPT-4o Transcribe",
        subtitleZh = "旗舰高精度多语种识别（自动兼容 whisper-1）",
        defaultEndpoint = "https://api.openai.com/v1/audio/transcriptions",
        defaultModel = "gpt-4o-transcribe",
        fallbackModels = listOf("whisper-1"),
    ),
    ALIYUN_FUNASR(
        id = "aliyun_funasr",
        labelZh = "阿里云 FunASR / Paraformer",
        subtitleZh = "国内直连低延迟，中英混说与专有名词识别极佳",
        defaultEndpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/audio/transcriptions",
        defaultModel = "paraformer-v2",
        fallbackModels = listOf("fun-asr"),
    ),
    DEEPGRAM_NOVA3(
        id = "deepgram_nova3",
        labelZh = "Deepgram Nova-3",
        subtitleZh = "工业级多语言自动检测 + 智能标点",
        defaultEndpoint = "https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&detect_language=true",
        defaultModel = "nova-3",
    ),
    DOUBAO_STREAMING(
        id = "doubao_streaming",
        labelZh = "豆包 / 火山流式 ASR",
        subtitleZh = "复用豆包语音管线，适合中文口语与实时通话",
        defaultEndpoint = "https://openspeech.bytedance.com/api/v3/auc/bigmodel/recognize/flash",
        defaultModel = "bigmodel",
    ),
    CUSTOM_OPENAI_COMPAT(
        id = "custom_openai_compat",
        labelZh = "自定义 OpenAI 兼容 ASR",
        subtitleZh = "支持硅基流动、自建 Whisper 或任意 OpenAI 兼容语音转写接口",
        defaultEndpoint = "https://api.siliconflow.cn/v1/audio/transcriptions",
        defaultModel = "FunAudioLLM/SenseVoiceSmall",
    ),
    SYSTEM_NATIVE(
        id = "system_native",
        labelZh = "系统内置语音识别（免 API Key）",
        subtitleZh = "零配置开箱即用，使用手机内置 SpeechRecognizer",
        defaultEndpoint = "",
        defaultModel = "",
        requiresApiKey = false,
    ),
    ;

    companion object {
        fun fromId(raw: String?): SolAsrProvider =
            entries.firstOrNull {
                it.id.equals(raw?.trim(), ignoreCase = true) ||
                    it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: SYSTEM_NATIVE

        /** Infers the best matching [SolAsrProvider] from a user-entered endpoint URL. */
        fun inferFromUrl(rawUrl: String): SolAsrProvider {
            val host = SolCloudAsrClient.hostOf(rawUrl)
            return when {
                host.isEmpty() -> SYSTEM_NATIVE
                host == "api.solnext.app" && rawUrl.contains("/v1/voice", ignoreCase = true) -> SOL_FREE_CLOUD
                host.contains("siliconflow") -> SILICONFLOW_FREE
                host.contains("groq.com") -> GROQ_WHISPER_TURBO
                host == "api.openai.com" -> OPENAI_GPT4O_TRANSCRIBE
                host.contains("dashscope") -> ALIYUN_FUNASR
                host.contains("deepgram.com") -> DEEPGRAM_NOVA3
                host.contains("bytedance") || host.contains("volces") -> DOUBAO_STREAMING
                else -> CUSTOM_OPENAI_COMPAT
            }
        }
    }
}

/** Result wrapper from [SolCloudAsrEngine.transcribeAuto] indicating whether caller should fall back to Android native SpeechRecognizer. */
data class SolCloudAsrOutcome(
    val result: SolAsrResult,
    val provider: SolAsrProvider,
    val shouldFallbackToSystem: Boolean,
)

/**
 * Multi-provider SOTA Cloud BYOK ASR engine supporting:
 * 1. `GROQ_WHISPER_TURBO` (`multipart/form-data` -> `whisper-large-v3-turbo`)
 * 2. `OPENAI_GPT4O_TRANSCRIBE` (`multipart/form-data` -> `gpt-4o-transcribe`, fallback `whisper-1`)
 * 3. `ALIYUN_FUNASR` (`multipart/form-data` -> `paraformer-v2` / `fun-asr`, fallback DashScope `input_audio`)
 * 4. `DEEPGRAM_NOVA3` (`audio/wav` binary upload -> `Authorization: Token ...`, Deepgram JSON parser)
 * 5. `DOUBAO_STREAMING` (delegates to existing `SolCloudAsrClient` / Doubao pipeline)
 * 6. `CUSTOM_OPENAI_COMPAT` (SiliconFlow `FunAudioLLM/SenseVoiceSmall`, self-hosted Whisper, any relay)
 * 7. `SYSTEM_NATIVE` (zero-config Android built-in `SpeechRecognizer` fallback)
 */
class SolCloudAsrEngine(
    private val http: OkHttpClient = defaultHttp,
) {
    private val legacyClient = SolCloudAsrClient(http)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Transcribes raw 16-bit mono PCM samples using [config] (or optional allowlisted BYOK LLM credentials),
     * cleanly signaling [SolCloudAsrOutcome.shouldFallbackToSystem] whenever no cloud key is configured or
     * cloud transcription fails due to network/unsupported endpoint so voice ALWAYS works out of the box!
     */
    fun transcribeAuto(
        pcm16: ShortArray,
        sampleRate: Int = SolAcousticVad.DEFAULT_SAMPLE_RATE,
        config: VoiceAsrConfig,
        fallbackLlmBaseUrl: String = "",
        fallbackLlmApiKey: String = "",
        fallbackLlmModel: String = "",
    ): SolCloudAsrOutcome {
        if (pcm16.isEmpty()) {
            return SolCloudAsrOutcome(
                result = SolAsrResult.Failure(SolAsrResult.Kind.EMPTY, "empty_pcm"),
                provider = config.provider,
                shouldFallbackToSystem = false,
            )
        }
        val wav = pcm16ToWavBytes(pcm16, sampleRate = sampleRate)
        return transcribeWavAuto(
            wav = wav,
            config = config,
            fallbackLlmBaseUrl = fallbackLlmBaseUrl,
            fallbackLlmApiKey = fallbackLlmApiKey,
            fallbackLlmModel = fallbackLlmModel,
        )
    }

    fun transcribeWavAuto(
        wav: ByteArray,
        config: VoiceAsrConfig,
        fallbackLlmBaseUrl: String = "",
        fallbackLlmApiKey: String = "",
        fallbackLlmModel: String = "",
    ): SolCloudAsrOutcome {
        // 1. Explicit BYOK Cloud ASR provider configured
        if (config.configured && config.provider != SolAsrProvider.SYSTEM_NATIVE) {
            val res = transcribeWithProvider(wav, config)
            val shouldFallback = when (res) {
                is SolAsrResult.Text -> false
                is SolAsrResult.Failure -> res.kind == SolAsrResult.Kind.NETWORK || res.kind == SolAsrResult.Kind.UNSUPPORTED
            }
            return SolCloudAsrOutcome(result = res, provider = config.provider, shouldFallbackToSystem = shouldFallback)
        }

        // 2. Auto-reuse allowlisted audio-capable BYOK LLM key (OpenAI / Groq / SiliconFlow / Gemini / DashScope)
        val llmKey = fallbackLlmApiKey.trim()
        if (llmKey.isNotEmpty() && SolCloudAsrClient.supportsCloudAsr(fallbackLlmBaseUrl, fallbackLlmModel, isDedicatedAsr = false)) {
            val inferred = SolAsrProvider.inferFromUrl(fallbackLlmBaseUrl)
            val res = legacyClient.transcribe(
                wav = wav,
                baseUrl = fallbackLlmBaseUrl,
                apiKey = llmKey,
                chatModel = fallbackLlmModel,
            )
            val shouldFallback = when (res) {
                is SolAsrResult.Text -> false
                is SolAsrResult.Failure -> res.kind == SolAsrResult.Kind.NETWORK || res.kind == SolAsrResult.Kind.UNSUPPORTED
            }
            return SolCloudAsrOutcome(result = res, provider = inferred, shouldFallbackToSystem = shouldFallback)
        }

        // 3. Zero-config default: route seamlessly to Android built-in SpeechRecognizer (SYSTEM_NATIVE)
        return SolCloudAsrOutcome(
            result = SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "system_native_fallback"),
            provider = SolAsrProvider.SYSTEM_NATIVE,
            shouldFallbackToSystem = true,
        )
    }

    /** Executes transcription directly against the specified [VoiceAsrConfig.provider]. */
    fun transcribeWithProvider(wav: ByteArray, config: VoiceAsrConfig): SolAsrResult {
        val provider = config.provider
        if (provider == SolAsrProvider.SYSTEM_NATIVE) {
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "system_native")
        }
        val language = normalizeLanguageCode(config.language)
        if (provider == SolAsrProvider.SOL_FREE_CLOUD) {
            val customEndpoint = config.baseUrl.trim()
                .takeIf { it.isNotEmpty() && it != SolFreeCloudVoiceClient.DEFAULT_ASR_URL }
                .orEmpty()
            return if (customEndpoint.isNotEmpty()) {
                SolFreeCloudVoiceClient(asrHttp = http).transcribeWav(
                    wav = wav,
                    language = language,
                    endpointOverride = resolveTranscriptionsUrl(customEndpoint),
                )
            } else {
                SolFreeCloudVoice.transcribeWav(wav = wav, language = language)
            }
        }
        val apiKey = SolCloudAsrClient.sanitizeHeaderToken(config.apiKey)
        if (apiKey.isEmpty()) {
            return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "missing_key")
        }
        val endpoint = config.effectiveEndpoint
        if (endpoint.isEmpty() || !SolCloudAsrClient.isAllowedAsrUrl(endpoint)) {
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        }
        val primaryModel = config.effectiveModel

        return when (provider) {
            SolAsrProvider.SILICONFLOW_FREE -> transcribeOpenAiMultipartCascade(
                wav = wav,
                endpoint = resolveTranscriptionsUrl(endpoint),
                apiKey = apiKey,
                models = (listOf(primaryModel) + provider.fallbackModels).filter { it.isNotBlank() }.distinct(),
                language = language,
                viaPrefix = "siliconflow",
            )
            SolAsrProvider.GROQ_WHISPER_TURBO -> transcribeOpenAiMultipartCascade(
                wav = wav,
                endpoint = resolveTranscriptionsUrl(endpoint),
                apiKey = apiKey,
                models = (listOf(primaryModel) + provider.fallbackModels).filter { it.isNotBlank() }.distinct(),
                language = language,
                viaPrefix = "groq",
            )
            SolAsrProvider.OPENAI_GPT4O_TRANSCRIBE -> transcribeOpenAiMultipartCascade(
                wav = wav,
                endpoint = resolveTranscriptionsUrl(endpoint),
                apiKey = apiKey,
                models = (listOf(primaryModel) + provider.fallbackModels).filter { it.isNotBlank() }.distinct(),
                language = language,
                viaPrefix = "openai",
            )
            SolAsrProvider.ALIYUN_FUNASR -> {
                val models = (listOf(primaryModel) + provider.fallbackModels).filter { it.isNotBlank() }.distinct()
                val direct = transcribeOpenAiMultipartCascade(
                    wav = wav,
                    endpoint = resolveTranscriptionsUrl(endpoint),
                    apiKey = apiKey,
                    models = models,
                    language = language,
                    viaPrefix = "aliyun",
                )
                if (direct is SolAsrResult.Text) return direct
                if (direct is SolAsrResult.Failure &&
                    (direct.kind != SolAsrResult.Kind.UNSUPPORTED)
                ) {
                    return direct
                }
                // Automatic fallback to DashScope compatible multimodal chat/input_audio (Qwen-Omni)
                val base = SolCloudAsrClient.normalizeBaseUrl(endpoint)
                legacyClient.transcribeViaChatAudio(wav, base, apiKey, "qwen-omni-turbo")
            }
            SolAsrProvider.DEEPGRAM_NOVA3 -> transcribeDeepgram(
                wav = wav,
                endpoint = endpoint,
                apiKey = apiKey,
                model = primaryModel,
                language = language,
            )
            SolAsrProvider.DOUBAO_STREAMING -> {
                if (isDoubaoNativeAsrEndpoint(endpoint)) {
                    transcribeDoubaoFlash(
                        wav = wav,
                        endpoint = endpoint,
                        apiKey = apiKey,
                        model = primaryModel,
                        language = language,
                    )
                } else {
                    // User configured an OpenAI-compatible relay endpoint for Doubao
                    transcribeOpenAiMultipartCascade(
                        wav = wav,
                        endpoint = resolveTranscriptionsUrl(endpoint),
                        apiKey = apiKey,
                        models = listOf(primaryModel.ifBlank { "whisper-1" }),
                        language = language,
                        viaPrefix = "doubao_compat",
                    )
                }
            }
            SolAsrProvider.CUSTOM_OPENAI_COMPAT -> {
                val direct = transcribeOpenAiMultipartCascade(
                    wav = wav,
                    endpoint = resolveTranscriptionsUrl(endpoint),
                    apiKey = apiKey,
                    models = listOf(primaryModel.ifBlank { "whisper-1" }),
                    language = language,
                    viaPrefix = "custom",
                )
                if (direct is SolAsrResult.Text) return direct
                if (direct is SolAsrResult.Failure && direct.kind == SolAsrResult.Kind.UNSUPPORTED) {
                    val base = SolCloudAsrClient.normalizeBaseUrl(endpoint)
                    return legacyClient.transcribe(
                        wav = wav,
                        baseUrl = base,
                        apiKey = apiKey,
                        chatModel = primaryModel,
                        preferredModel = primaryModel,
                    )
                }
                direct
            }
            SolAsrProvider.SOL_FREE_CLOUD -> SolFreeCloudVoice.transcribeWav(wav = wav, language = language)
            SolAsrProvider.SYSTEM_NATIVE -> SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "system_native")
        }
    }

    private fun transcribeOpenAiMultipartCascade(
        wav: ByteArray,
        endpoint: String,
        apiKey: String,
        models: List<String>,
        language: String,
        viaPrefix: String,
    ): SolAsrResult {
        val parsedUrl = endpoint.toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val safeKey = SolCloudAsrClient.sanitizeHeaderToken(apiKey)
        if (safeKey.isEmpty()) {
            return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "invalid_key")
        }
        var lastFailure: SolAsrResult.Failure = SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "no_models")
        for (model in models) {
            val req = runCatching {
                val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("file", "voice.wav", wav.toRequestBody(WAV_MEDIA_TYPE))
                    .addFormDataPart("model", model)
                    .addFormDataPart("response_format", "json")
                if (language.isNotEmpty() && language != "auto") {
                    builder.addFormDataPart("language", language)
                }
                if (model.contains("whisper", ignoreCase = true) || model.contains("transcribe", ignoreCase = true)) {
                    if (language.isEmpty() || language == "auto" || language.startsWith("zh")) {
                        builder.addFormDataPart("prompt", ZH_PROMPT)
                    }
                }
                Request.Builder()
                    .url(parsedUrl)
                    .header("Authorization", "Bearer $safeKey")
                    .post(builder.build())
                    .build()
            }.getOrElse { err ->
                return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
            }
            when (val res = executeRequest(req, "$viaPrefix:$model") { raw -> parseOpenAiTranscript(raw) }) {
                is SolAsrResult.Text -> return res
                is SolAsrResult.Failure -> {
                    if (res.kind != SolAsrResult.Kind.UNSUPPORTED) return res
                    lastFailure = res
                    if (res.detail == "http_404" || res.detail == "http_405") break
                }
            }
        }
        return lastFailure
    }

    private fun transcribeDoubaoFlash(
        wav: ByteArray,
        endpoint: String,
        apiKey: String,
        model: String,
        language: String,
    ): SolAsrResult {
        val parsedUrl = endpoint.toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val (rawAppId, rawAccessToken) = parseDoubaoAppAndToken(apiKey)
        val appId = SolCloudAsrClient.sanitizeHeaderToken(rawAppId)
        val accessToken = SolCloudAsrClient.sanitizeHeaderToken(rawAccessToken)
        if (appId.isEmpty() || accessToken.isEmpty()) {
            return SolAsrResult.Failure(
                SolAsrResult.Kind.AUTH,
                "doubao_asr_requires_appid_colon_token",
            )
        }
        val resourceId = SolCloudAsrClient.sanitizeHeaderToken(
            model.trim().takeIf { it.startsWith("volc.", ignoreCase = true) } ?: "volc.bigasr.auc_turbo",
        ).ifEmpty { "volc.bigasr.auc_turbo" }
        val modelName = model.trim().takeIf { it.isNotEmpty() && !it.startsWith("volc.", ignoreCase = true) }
            ?: "bigmodel"
        val audioB64 = Base64.getEncoder().encodeToString(wav)
        val payload = buildJsonObject {
            putJsonObject("user") {
                put("uid", "sol_next_user")
            }
            putJsonObject("audio") {
                put("data", audioB64)
            }
            putJsonObject("request") {
                put("model_name", modelName)
                put("enable_itn", true)
                put("enable_punc", true)
                if (language.isNotEmpty() && language != "auto") {
                    put("language", language)
                }
            }
        }.toString()
        val req = runCatching {
            Request.Builder()
                .url(parsedUrl)
                .header("X-Api-App-Key", appId)
                .header("X-Api-Access-Key", accessToken)
                .header("X-Api-Resource-Id", resourceId)
                .header("X-Api-Request-Id", UUID.randomUUID().toString())
                .header("X-Api-Sequence", "-1")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        }.getOrElse { err ->
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
        }
        return retryVoiceAsr {
            http.newCall(req.singleVoiceUpload()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val apiStatus = resp.header("X-Api-Status-Code").orEmpty().trim()
                val apiMsg = resp.header("X-Api-Message").orEmpty().trim()
                when {
                    resp.code == 429 || apiStatus == "45000029" ->
                        SolAsrResult.Failure(SolAsrResult.Kind.RATE_LIMITED, "doubao_rate_limit")
                    resp.code == 401 || resp.code == 403 || apiStatus.startsWith("450") || apiStatus == "40000001" ->
                        SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "doubao_auth_${apiStatus.ifBlank { resp.code.toString() }}")
                    resp.code in 500..599 ->
                        SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "doubao_http_${resp.code}")
                    !resp.isSuccessful ->
                        SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "doubao_http_${resp.code}_${apiMsg.take(40)}")
                    apiStatus.isNotEmpty() && apiStatus != "20000000" && apiStatus != "20000003" ->
                        SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "doubao_status_${apiStatus}_${apiMsg.take(40)}")
                    else -> {
                        val parsed = parseDoubaoTranscript(raw)?.trim()
                        when {
                            raw.isBlank() || raw.trimStart().startsWith('{') && !raw.trimEnd().endsWith('}') ->
                                SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "incomplete_response")
                            parsed == null -> SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "doubao_unparseable")
                            parsed.isEmpty() -> SolAsrResult.Failure(SolAsrResult.Kind.EMPTY, "empty")
                            else -> SolAsrResult.Text(SolCloudAsrClient.cleanTranscript(parsed), "doubao:$modelName")
                        }
                    }
                }
            }
        }
    }

    internal fun parseDoubaoTranscript(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val resultObj = obj["result"] as? JsonObject
        val directText = (resultObj?.get("text") as? JsonPrimitive)?.content
            ?: (obj["text"] as? JsonPrimitive)?.content
        if (!directText.isNullOrBlank()) return directText
        val utterances = resultObj?.get("utterances") as? JsonArray
        if (utterances != null) {
            return utterances.mapNotNull { el ->
                ((el as? JsonObject)?.get("text") as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
            }.joinToString("")
        }
        return if (resultObj != null) "" else null
    }

    private fun transcribeDeepgram(
        wav: ByteArray,
        endpoint: String,
        apiKey: String,
        model: String,
        language: String,
    ): SolAsrResult {
        val finalUrl = buildDeepgramUrl(endpoint, model, language)
        val parsedUrl = finalUrl.toHttpUrlOrNull()
            ?: return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_url")
        val safeKey = SolCloudAsrClient.sanitizeHeaderToken(apiKey)
        if (safeKey.isEmpty()) {
            return SolAsrResult.Failure(SolAsrResult.Kind.AUTH, "invalid_key")
        }
        val req = runCatching {
            Request.Builder()
                .url(parsedUrl)
                .header("Authorization", "Token $safeKey")
                .header("Content-Type", "audio/wav")
                .post(wav.toRequestBody(WAV_MEDIA_TYPE))
                .build()
        }.getOrElse { err ->
            return SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, "invalid_request:${err.javaClass.simpleName}")
        }
        return executeRequest(req, "deepgram:${model.ifBlank { "nova-3" }}") { raw ->
            parseDeepgramTranscript(raw)
        }
    }

    private fun executeRequest(req: Request, via: String, parse: (String) -> String?): SolAsrResult =
        executeAsrRequest(http, req, via, parse = parse)

    internal fun parseOpenAiTranscript(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (!trimmed.startsWith("{")) return trimmed
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        return (obj["text"] as? JsonPrimitive)?.content
            ?: ((obj["data"] as? JsonObject)?.get("text") as? JsonPrimitive)?.content
            ?: ((obj["output"] as? JsonObject)?.get("text") as? JsonPrimitive)?.content
    }

    internal fun parseDeepgramTranscript(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val results = obj["results"] as? JsonObject ?: return null
        val channels = results["channels"] as? JsonArray ?: return null
        val firstChannel = channels.firstOrNull() as? JsonObject ?: return ""
        val alternatives = firstChannel["alternatives"] as? JsonArray ?: return ""
        val best = alternatives.firstOrNull() as? JsonObject ?: return ""
        return (best["transcript"] as? JsonPrimitive)?.content.orEmpty()
    }

    companion object {
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val ZH_PROMPT = "以下是普通话的句子，使用简体中文。"

        internal fun isDoubaoNativeAsrEndpoint(rawEndpoint: String): Boolean {
            val lower = rawEndpoint.trim().lowercase(Locale.ROOT)
            if (lower.contains("/audio/transcriptions") || lower.contains("/compatible-mode")) return false
            return lower.contains("openspeech.bytedance.com") ||
                lower.contains("/api/v3/auc") ||
                lower.contains("/api/v1/asr")
        }

        internal fun parseDoubaoAppAndToken(rawApiKey: String): Pair<String, String> {
            val clean = rawApiKey.trim()
            val sep = clean.indexOfFirst { it == ':' || it == '|' || it == ',' }
            return if (sep > 0 && sep < clean.lastIndex) {
                clean.substring(0, sep).trim() to clean.substring(sep + 1).trim()
            } else {
                "" to clean
            }
        }

        private val defaultHttp: OkHttpClient by lazy {
            SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                .callTimeout(35, TimeUnit.SECONDS)
                .build()
        }

        /** Ensures OpenAI-compatible transcription URLs always end with `/audio/transcriptions` cleanly. */
        internal fun resolveTranscriptionsUrl(rawEndpoint: String): String {
            val trimmed = rawEndpoint.trim().trimEnd('/')
            if (trimmed.endsWith("/audio/transcriptions", ignoreCase = true)) return trimmed
            val base = SolCloudAsrClient.normalizeBaseUrl(trimmed)
            return "$base/audio/transcriptions"
        }

        /** Builds a canonical Deepgram `/v1/listen` URL preserving `smart_format=true` & language detection. */
        internal fun buildDeepgramUrl(rawEndpoint: String, model: String, language: String): String {
            val base = rawEndpoint.trim().ifBlank { SolAsrProvider.DEEPGRAM_NOVA3.defaultEndpoint }
            val parsed = base.toHttpUrlOrNull() ?: return base
            val builder = parsed.newBuilder()
            val cleanModel = model.trim().ifBlank { "nova-3" }
            builder.setQueryParameter("model", cleanModel)
            if (parsed.queryParameter("smart_format") == null) {
                builder.setQueryParameter("smart_format", "true")
            }
            if (language.isNotEmpty() && language != "auto") {
                builder.removeAllQueryParameters("detect_language")
                builder.setQueryParameter("language", language)
            } else if (parsed.queryParameter("detect_language") == null && parsed.queryParameter("language") == null) {
                builder.setQueryParameter("detect_language", "true")
            }
            return builder.build().toString()
        }

        internal fun normalizeLanguageCode(raw: String?): String {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                clean.isEmpty() || clean == "auto" -> "auto"
                clean.startsWith("zh") -> "zh"
                clean.startsWith("en") -> "en"
                clean.startsWith("ja") -> "ja"
                clean.startsWith("ko") -> "ko"
                else -> clean.take(8)
            }
        }

        /** Checks whether Android's built-in on-device or system `SpeechRecognizer` is present. */
        fun isSystemRecognizerAvailable(context: Context): Boolean {
            val appCtx = context.applicationContext
            val onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx) }.getOrDefault(false)
            if (onDevice) return true
            return runCatching { SpeechRecognizer.isRecognitionAvailable(appCtx) }.getOrDefault(false)
        }

        /** Resolves the active BYOK Cloud ASR config from `SolRealtimeVoicePrefs` and `SolVoiceAsrPrefs`. */
        fun resolveActiveAsrConfig(context: Context): VoiceAsrConfig {
            val app = context.applicationContext as? ai.sol.next.SolNextApp
            if (app != null) {
                val rtCfg = app.realtimeVoicePrefs.getCloudAsrConfig()
                if (rtCfg.configured) return rtCfg
                val dedicated = app.liveVoice.asrPrefs.state.value
                if (dedicated.configured) return dedicated
            }
            return VoiceAsrConfig(provider = SolAsrProvider.SYSTEM_NATIVE)
        }

        /** True when a cloud BYOK ASR provider (explicit or allowlisted audio LLM host) is configured. */
        fun hasCloudAsrConfigured(context: Context): Boolean {
            if (resolveActiveAsrConfig(context).configured) return true
            val app = context.applicationContext as? ai.sol.next.SolNextApp ?: return false
            val key = app.settings.customApiKey.value.trim()
            if (key.isEmpty()) return false
            return SolCloudAsrClient.supportsCloudAsr(
                app.settings.customApiBaseUrl.value,
                app.settings.customModelId.value,
                isDedicatedAsr = false,
            )
        }

        /** True when ANY speech recognition engine (Built-in Free Cloud, BYOK Cloud ASR, or Android built-in SpeechRecognizer) is ready. */
        fun isAvailable(context: Context): Boolean {
            val app = context.applicationContext as? ai.sol.next.SolNextApp
            if (app != null && app.realtimeVoicePrefs.state.value.useBuiltInFreeCloudVoice) return true
            return hasCloudAsrConfigured(context) || isSystemRecognizerAvailable(context)
        }
    }
}
