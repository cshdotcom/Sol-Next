/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (Zero-ONNX Lightweight Wake Helpers)
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM wake-phrase alias splitter & default `"阿比比"` family classifier (zero model assets).
 *
 * Used by [SolWakeWordMatcher] to support natural greeting+comma+name wake phrases (`"Hi, 阿比比"`,
 * `"你好，小星"`) alongside comma/slash-separated multi-alias lists (`"小星, 你好索尔, Hey Sol"`).
 */
object SolKwsPhonemeCompiler {

    data class CompiledPlan(
        val lines: List<String>,
        val allowedDisplayLabels: Set<String>,
        val usesDefaultAbibi: Boolean,
        val hasUncompiledAlias: Boolean,
    ) {
        fun toInlineSpec(): String = lines.joinToString("/")
    }

    private val LONE_GREETING_TOKENS = setOf(
        "hi", "hey", "hello", "ok", "okay", "yo",
        "嗨", "嘿", "哈喽", "你好", "喂",
    )

    private val DEFAULT_ABIBI_COMPACT = setOf(
        "hi阿比比", "hey阿比比", "hello阿比比",
        "嗨阿比比", "嘿阿比比", "哈喽阿比比", "你好阿比比", "喂阿比比",
        "阿比比", "小阿比比", "小比比", "阿比比在吗", "比比你好",
        "hi比比", "hey比比", "嗨比比", "嘿比比",
        "hiabibi", "heyabibi", "helloabibi", "abibi", "hibibi",
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val STRONG_ALIAS_SEP_REGEX = Regex("""[/|;；\n]+""")
    private val COMMA_ALIAS_SEP_REGEX = Regex("""[,，]+""")

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

    private fun compactWakeKey(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.isWhitespace() || ch == ',' || ch == '，' || ch == '。' || ch == '!' || ch == '！' || ch == '、' || ch == '?' || ch == '？') {
                continue
            }
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    fun sanitizeLabel(label: String): String {
        val stripped = label.trim()
            .replace("/", "")
            .replace("@", "")
            .replace(":", "")
            .replace("#", "")
            .replace("\r", "")
            .replace("\n", "")
        return WHITESPACE_REGEX.replace(stripped, "_").trim('_')
    }

    fun restoreDisplayLabel(rawKeyword: String): String =
        rawKeyword.replace('_', ' ').replace(WHITESPACE_REGEX, " ").trim()

    /**
     * Splits user-entered wake phrase text into individual wake aliases while preserving natural
     * greeting+comma+name phrases like `"Hi, 阿比比"`, `"Hey, Sol"`, or `"你好，小星"`.
     */
    fun splitWakeAliases(rawPhrase: String): List<String> {
        val trimmed = rawPhrase.trim()
        if (trimmed.isEmpty()) return emptyList()
        val result = LinkedHashSet<String>()
        val strongSegments = trimmed.split(STRONG_ALIAS_SEP_REGEX)
        for (seg in strongSegments) {
            val cleanSeg = seg.trim()
            if (cleanSeg.isEmpty()) continue
            val commaParts = cleanSeg.split(COMMA_ALIAS_SEP_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            var i = 0
            while (i < commaParts.size) {
                val cur = commaParts[i]
                val curKey = cur.lowercase(Locale.ROOT)
                if (curKey in LONE_GREETING_TOKENS && i + 1 < commaParts.size) {
                    val next = commaParts[i + 1]
                    val joiner = if (cur.any { isCjkChar(it) }) "，" else ", "
                    result.add("$cur$joiner$next")
                    i += 2
                } else {
                    result.add(cur)
                    i++
                }
            }
        }
        return result.toList()
    }

    /** True when [alias] represents blank or one of the built-in default `"阿比比"` wake phrases. */
    fun isDefaultAbibiAlias(alias: String): Boolean {
        val compact = compactWakeKey(alias)
        return compact.isEmpty() || compact in DEFAULT_ABIBI_COMPACT
    }
}

/**
 * Zero-ONNX Lightweight Wake Standby helper.
 *
 * Eliminates the legacy 4.4 MB ONNX KWS model and pairs with [SolAcousticVad] + [SolWakeWordController]
 * for instant Bluetooth headset button / Car voice key / Floating Pet tap wake-up and optional
 * hands-free Cloud ASR wake-word detection.
 */
class SolLocalNeuralKws(context: Context) {

    @Suppress("UNUSED_PRIVATE_PROPERTY")
    private val appContext = context.applicationContext

    val isReady: Boolean get() = false
    val activeProvider: String get() = "dsp-standby"

    suspend fun warmUp(
        @Suppress("UNUSED_PARAMETER") keywordsThreshold: Float = SolRealtimeVoiceConfig.DEFAULT_WAKE_SENSITIVITY,
    ): Boolean = withContext(Dispatchers.Default) { false }

    fun prepareKeywordPlan(
        rawPhrase: String,
        @Suppress("UNUSED_PARAMETER") threshold: Float = SolRealtimeVoiceConfig.DEFAULT_WAKE_SENSITIVITY,
    ): SolKwsPhonemeCompiler.CompiledPlan {
        val aliases = SolKwsPhonemeCompiler.splitWakeAliases(rawPhrase)
        val defaultOnly = aliases.isEmpty() || aliases.all { SolKwsPhonemeCompiler.isDefaultAbibiAlias(it) }
        return SolKwsPhonemeCompiler.CompiledPlan(
            lines = emptyList(),
            allowedDisplayLabels = aliases.toSet(),
            usesDefaultAbibi = defaultOnly,
            hasUncompiledAlias = false,
        )
    }

    fun openSession(
        @Suppress("UNUSED_PARAMETER") customKeywordsSpec: String = "",
        @Suppress("UNUSED_PARAMETER") allowedDisplayLabels: Set<String>? = null,
        @Suppress("UNUSED_PARAMETER") keywordsThreshold: Float = SolRealtimeVoiceConfig.DEFAULT_WAKE_SENSITIVITY,
    ): KwsSession? = null

    fun openSessionForPhrase(
        rawPhrase: String,
        keywordsThreshold: Float = SolRealtimeVoiceConfig.DEFAULT_WAKE_SENSITIVITY,
    ): Pair<KwsSession?, SolKwsPhonemeCompiler.CompiledPlan> =
        null to prepareKeywordPlan(rawPhrase, keywordsThreshold)

    fun shutdown() = Unit

    inner class KwsSession internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)

        fun feedPcm16(
            @Suppress("UNUSED_PARAMETER") pcm16: ShortArray,
            @Suppress("UNUSED_PARAMETER") count: Int = 0,
            @Suppress("UNUSED_PARAMETER") gain: Float = 1.0f,
        ): String = ""

        fun finishAndCheck(@Suppress("UNUSED_PARAMETER") trailingSilenceMs: Int = 360): String = ""

        fun reset() = Unit

        override fun close() {
            closed.set(true)
        }
    }

    companion object {
        const val SAMPLE_RATE = SolAcousticVad.DEFAULT_SAMPLE_RATE
        const val DEFAULT_KEYWORDS_SCORE = 1.5f

        /** Bundled ONNX KWS model has been removed; wake runs in zero-ONNX lightweight acoustic-VAD / button mode. */
        fun isAvailable(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false
    }
}
