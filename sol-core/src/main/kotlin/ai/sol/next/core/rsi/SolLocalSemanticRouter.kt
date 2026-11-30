/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.rsi

import java.util.Locale
import kotlin.math.sqrt

/**
 * Pure-JVM mirror of Rust v5.00 `semantic_router.rs` — Sol Next Feature-Queue 64-Dim Dense
 * Cosine Attention Router with Numeric Parameter-Slot Consistency Gate & Polarity Inhibition.
 *
 * On Android devices, [RsiSkillCompiler] delegates directly to native Rust JNI `nativeRouteSystem0`
 * (< 40 µs), and falls back identically to this JVM implementation in host unit tests.
 */
object SolLocalSemanticRouter {
    private const val EMBED_DIM = 64

    data class Decision(
        val bestIndex: Int,
        val confidence: Float,
        val elapsedUs: Long,
    )

    private val FILLERS = listOf(
        "请在后台虚拟手机中", "在后台虚拟手机中", "请在后台", "在后台",
        "请帮我", "帮我", "麻烦", "一下", "简要总结", "并总结", "总结一下",
        "看一下", "看看", "并且", "然后", "并", "please", "could you", "can you", "help me",
    )

    private val SYNONYMS = listOf(
        "无线网络" to "wifi", "无线网" to "wifi", "wlan" to "wifi", "wi-fi" to "wifi",
        "电池" to "battery", "电量" to "battery",
        "蓝牙" to "bluetooth",
        "深色模式" to "darkmode", "深色主题" to "darkmode", "暗黑模式" to "darkmode",
        "夜间模式" to "darkmode", "护眼模式" to "darkmode",
        "省电模式" to "powersaver", "低电量模式" to "powersaver",
        "飞行模式" to "airplane",
        "勿扰模式" to "dnd", "免打扰" to "dnd",
        "亮度" to "brightness",
        "音量" to "volume", "声音" to "volume",
        "静音" to "mute",
        "闹钟" to "alarm",
        "倒计时" to "timer", "计时器" to "timer",
        "存储空间" to "storage", "内存" to "memory",
        "锁屏" to "lockscreen",
        "手电筒" to "torch", "闪光灯" to "torch",
        "打开" to "open", "开启" to "open", "启动" to "open",
        "进入" to "open", "连接" to "open", "连上" to "open", "连" to "open", "切到" to "open",
        "关闭" to "close", "关掉" to "close", "禁用" to "close", "断开" to "close",
        "查看" to "view", "查询" to "view",
        "设置" to "settings",
    )

    private val NUMERIC_SLOT_REGEX = Regex("\\d+")

    private enum class Polarity { NONE, ON, OFF }

    private val NEGATED_ON_REGEX = Regex(
        """(?:不要|请勿|切勿|别|取消|停止)\s*(?:打开|开启|启动|启用|连接|连上|turn on|enable|open)""",
        RegexOption.IGNORE_CASE,
    )

    private fun detectPolarity(raw: String): Polarity {
        val s = raw.lowercase(Locale.ROOT)
        if (NEGATED_ON_REGEX.containsMatchIn(s)) return Polarity.OFF
        val hasOff = listOf("关闭", "关掉", "禁用", "取消", "停用", "断开", "turn off", "disable", "close").any { it in s }
        val hasOn = listOf("打开", "开启", "启动", "启用", "连接", "连上", "turn on", "enable", "open").any { it in s }
        return when {
            hasOn && !hasOff -> Polarity.ON
            hasOff && !hasOn -> Polarity.OFF
            else -> Polarity.NONE
        }
    }

    internal fun canonicalize(raw: String): String {
        var s = raw.trim().lowercase(Locale.ROOT)
        for (f in FILLERS) s = s.replace(f, " ")
        for ((from, to) in SYNONYMS) s = s.replace(from, " $to ")
        val sb = StringBuilder(s.length)
        var prevWs = true
        for (ch in s) {
            if (ch.isLetterOrDigit() || ch in '\u4E00'..'\u9FFF') {
                sb.append(ch)
                prevWs = false
            } else if (!prevWs && sb.isNotEmpty()) {
                sb.append(' ')
                prevWs = true
            }
        }
        return sb.toString().trim()
    }

    private fun fnv1a(seed: Long, bytes: ByteArray): Long {
        var h = seed
        for (b in bytes) {
            h = h xor (b.toLong() and 0xFFL)
            h *= 0x100000001b3L
        }
        return h
    }

    private fun accumulate(v: FloatArray, h: Long, weight: Float) {
        val idx1 = (h.toInt()) and (EMBED_DIM - 1)
        val sign1 = if (((h ushr 8) and 1L) == 0L) 1f else -1f
        val idx2 = ((h ushr 16).toInt()) and (EMBED_DIM - 1)
        val sign2 = if (((h ushr 24) and 1L) == 0L) 1f else -1f
        v[idx1] += sign1 * weight
        v[idx2] += sign2 * (weight * 0.707f)
    }

    private fun embedDense64(canonical: String): FloatArray {
        val v = FloatArray(EMBED_DIM)
        val basis = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (word in canonical.split(' ')) {
            if (word.isEmpty()) continue
            if (word.all { it.code < 128 }) {
                if (word.length >= 2) {
                    accumulate(v, fnv1a(basis xor 0xA1L, word.toByteArray(Charsets.UTF_8)), 1.85f)
                }
            } else {
                for (ch in word) {
                    accumulate(v, fnv1a(basis xor 0xB2L, ch.toString().toByteArray(Charsets.UTF_8)), 0.85f)
                }
                for (i in 0 until word.length - 1) {
                    accumulate(v, fnv1a(basis xor 0xC3L, word.substring(i, i + 2).toByteArray(Charsets.UTF_8)), 1.45f)
                }
            }
        }
        val compact = canonical.filterNot(Char::isWhitespace)
        for (i in 0 until compact.length - 2) {
            accumulate(v, fnv1a(basis xor 0xD4L, compact.substring(i, i + 3).toByteArray(Charsets.UTF_8)), 1.15f)
        }
        var normSq = 0f
        for (x in v) normSq += x * x
        val inv = if (normSq > 1e-8f) 1f / sqrt(normSq) else 0f
        for (i in v.indices) v[i] *= inv
        return v
    }

    private fun charBigramDice(a: String, b: String): Float {
        val ca = a.filterNot(Char::isWhitespace)
        val cb = b.filterNot(Char::isWhitespace)
        if (ca.isEmpty() || cb.isEmpty()) return 0f
        if (ca == cb) return 1f
        if (ca.length < 2 || cb.length < 2) {
            val sa = ca.toSet()
            val sb = cb.toSet()
            val inter = sa.count { it in sb }.toFloat()
            return (2f * inter) / (sa.size + sb.size).coerceAtLeast(1)
        }
        val ba = (0 until ca.length - 1).mapTo(HashSet()) { ca.substring(it, it + 2) }
        val bb = (0 until cb.length - 1).mapTo(HashSet()) { cb.substring(it, it + 2) }
        val inter = ba.count { it in bb }.toFloat()
        return (2f * inter) / (ba.size + bb.size).coerceAtLeast(1)
    }

    fun route(query: String, candidates: List<String>, minScore: Float = 0.52f): Decision {
        val t0 = System.nanoTime()
        val qPol = detectPolarity(query)
        val qNums = NUMERIC_SLOT_REGEX.findAll(query).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()
        val qCanon = canonicalize(query)
        if (qCanon.length < 2 || candidates.isEmpty()) {
            return Decision(-1, 0f, ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L))
        }
        val qEmb = embedDense64(qCanon)

        var bestIdx = -1
        var bestScore = 0f
        candidates.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEachIndexed
            val dPol = detectPolarity(trimmed)
            if (qPol != Polarity.NONE && dPol != Polarity.NONE && qPol != dPol) return@forEachIndexed
            val dNums = NUMERIC_SLOT_REGEX.findAll(trimmed).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()
            if (qNums.isNotEmpty() && dNums.isNotEmpty() && qNums != dNums) return@forEachIndexed

            val dCanon = canonicalize(trimmed)
            if (dCanon.isEmpty()) return@forEachIndexed
            if (dCanon == qCanon) {
                return Decision(idx, 1f, ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L))
            }
            val dEmb = embedDense64(dCanon)
            var cosine = 0f
            for (i in 0 until EMBED_DIM) cosine += qEmb[i] * dEmb[i]
            val cosClamped = cosine.coerceIn(0f, 1f)
            val dice = charBigramDice(qCanon, dCanon)
            val containBoost = if (qCanon.length >= 4 && dCanon.length >= 4 && (dCanon.contains(qCanon) || qCanon.contains(dCanon))) 0.88f else 0f
            val score = maxOf(0.60f * cosClamped + 0.40f * dice, containBoost).coerceIn(0f, 1f)
            if (score > bestScore) {
                bestScore = score
                bestIdx = idx
            }
        }
        val us = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(1L)
        return if (bestScore >= minScore) Decision(bestIdx, bestScore, us) else Decision(-1, bestScore, us)
    }
}
