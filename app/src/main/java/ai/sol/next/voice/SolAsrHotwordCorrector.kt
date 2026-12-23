/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import android.content.Context
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin zero-dependency ASR post-CTC hotword biasing & homophone correction engine.
 *
 * Combines:
 * 1. Built-in Sol Next domain dictionary & high-frequency Chinese/English phonetic ASR confusions.
 * 2. User-editable custom hotwords persisted in [android.content.SharedPreferences] with
 *    weighted CJK homophone/edit-distance matching and Latin phonetic-skeleton fuzzy matching
 *    (supporting colleagues' names, medical/tech jargon, brand names, and explicit `Target=alias1,alias2` rules).
 * 3. Bilingual CJK/English spacing & punctuation polish (`normalizeCjkEnglishSpacing`).
 */
object SolAsrHotwordCorrector {

    private const val PREFS_NAME = "sol_next_asr_hotwords"
    private const val KEY_CUSTOM_HOTWORDS = "custom_hotwords_v1"
    private const val MAX_CUSTOM_HOTWORDS = 200

    private data class BuiltInRule(
        val regex: Regex,
        val replacement: String,
    )

    private data class ParsedHotword(
        val canonical: String,
        val explicitAliases: List<String>,
    )

    /** Built-in domain hotword dictionary (`canonical -> ASR phonetic/homophone confusions`). */
    private val BUILT_IN_ENTRIES: List<Pair<String, List<String>>> = listOf(
        "抖音" to listOf("斗音", "抖因", "抖鹰", "dou yin", "douyin"),
        "淘宝" to listOf("逃宝", "淘保", "桃宝", "tao bao", "taobao"),
        "小红书" to listOf("小红树", "小红叔", "小红输", "xiao hong shu", "xiaohongshu"),
        "微信" to listOf("微芯", "微讯", "wei xin", "wechat"),
        "支付宝" to listOf("支付保", "支附宝", "知付宝", "alipay"),
        "美团" to listOf("美团儿", "美团网", "每团", "mei tuan", "meituan"),
        "拼多多" to listOf("拼多朵", "拼朵朵", "拼多夺", "pin duo duo", "pinduoduo"),
        "京东" to listOf("京冬", "金东", "精东", "jing dong", "jingdong"),
        "高德地图" to listOf("高得地图", "高德地途", "高的地图", "gaode map", "amap"),
        "哔哩哔哩" to listOf("比利比利", "哔里哔里", "哔哩哔里", "bili bili", "bilibili"),
        "携程" to listOf("协程旅行", "携成", "携城", "xie cheng", "ctrip"),
        "滴滴" to listOf("嘀嘀打车", "滴地打车", "嘀嘀", "di di", "didi"),
        "Codex Go" to listOf("扣得克斯狗", "扣德克斯够", "code x go", "codexgo", "codex go"),
        "Skydive" to listOf("斯凯戴夫", "斯凯戴弗", "sky dive", "skydive"),
        "Sol Next" to listOf(
            "骚耐斯特", "索尔耐斯特", "首耐特", "索耐斯特", "搜耐斯特", "索尔内斯特",
            "so next", "sol next", "soul next", "sole next", "so-next", "sol-next",
        ),
        "灵狐朔" to listOf(
            "灵胡说", "灵狐说", "凌胡说", "玲狐朔", "灵湖说", "灵狐硕", "灵狐锁",
        ),
        "云豚悠" to listOf(
            "云屯优", "云豚油", "云屯油", "云吞优", "云团优", "云屯悠", "云豚优",
        ),
        "DeepSeek" to listOf(
            "迪普西克", "地铺西克", "第普西克", "低普西克", "deep seek", "deepseek",
        ),
        "WPS" to listOf(
            "维普斯", "微普斯", "wps",
        ),
        "GitHub" to listOf(
            "吉特哈布", "吉他哈布", "吉特哈伯", "git hub", "github",
        ),
        "OpenAI" to listOf(
            "欧鹏AI", "欧鹏ai", "欧朋AI", "欧朋ai", "欧彭AI", "欧彭ai", "open ai", "openai",
        ),
        "卡皮巴拉" to listOf(
            "卡皮吧啦", "卡皮芭拉", "卡比巴拉", "卡比吧啦", "卡皮八拉",
        ),
        "SenseVoice" to listOf(
            "桑斯沃伊斯", "sense voice", "sensevoice",
        ),
        "ChatGPT" to listOf(
            "恰特GPT", "恰特gpt", "chat gpt", "chatgpt",
        ),
        "Gemini" to listOf(
            "杰米尼", "吉米尼",
        ),
        "ONNX" to listOf(
            "onnx",
        ),
        "Kotlin" to listOf(
            "kotlin",
        ),
        "Wi-Fi" to listOf(
            "wi-fi", "wifi",
        ),
    )

    private val BUILT_IN_RULES: List<BuiltInRule> = BUILT_IN_ENTRIES
        .flatMap { (canonical, aliases) -> aliases.map { alias -> alias to canonical } }
        .sortedByDescending { it.first.length }
        .map { (alias, canonical) -> BuiltInRule(compileAliasRegex(alias), canonical) }

    /**
     * Compact Chinese homophone & high-frequency ASR confusion clusters (flat/retroflex, nasal/lateral,
     * common surnames, given-name characters, tech/medical syllables).
     */
    private val CJK_PHONETIC_GROUPS: List<String> = listOf(
        "重中仲钟忠众终种",
        "阳杨洋扬羊养样",
        "张章彰樟掌长常昌",
        "王汪旺望网往",
        "李理里礼丽力立利黎",
        "陈晨辰沉臣成程诚城承",
        "刘流留柳六",
        "林琳霖临邻灵凌玲铃令",
        "明铭鸣名民敏茗",
        "宇雨羽语玉育裕于余鱼予誉",
        "轩宣玄炫旋选",
        "瑞锐睿蕊",
        "幸兴星新心辛欣信芯",
        "咖卡喀咔",
        "啡飞非菲费肥",
        "医伊依一易义艺意亿益翼",
        "疗聊辽廖料",
        "阿啊安艾",
        "莫默墨末魔模磨",
        "西希溪稀息席习洗系细",
        "科克客可刻课",
        "技济计纪季际机基极集吉急",
        "智志治制致质知之支直值",
        "能宁凝",
        "云匀韵运允",
        "豚屯吞团敦",
        "悠优油游由友有又佑",
        "狐胡湖虎护互户",
        "朔说硕烁锁索",
        "迈麦脉买卖",
        "华化画话花划",
        "腾藤滕疼",
        "讯迅训寻巡勋",
        "字自资子紫",
        "节杰洁捷结界解",
        "跳调条",
        "动东冬懂董",
        "巴吧芭八拔把",
        "拉啦腊辣",
        "皮比彼批辟",
        "欧偶殴呕",
        "鹏朋彭棚膨",
        "迪地第低底滴",
        "普铺谱扑浦",
        "维微伟卫威韦唯",
        "斯思丝司私四死",
        "特德得",
        "耐内奈",
        "骚索首搜",
        "哈蛤",
        "布部步补簿",
        "清青轻庆晴倾",
        "周洲舟州",
        "伦轮论纶",
        "俊军君均钧",
        "杰洁捷",
        "涵韩寒汉翰",
        "浩豪昊好号",
        "博波伯柏",
        "文闻纹稳温",
        "雅亚娅芽",
        "娜纳那",
        "莎沙杀纱",
        "诺洛罗络",
        "琳林霖",
        "梗更耕耿",
        "死司思",
        "腺线先仙现",
        "炎研严颜延演",
        "糖唐堂塘",
        "尿鸟",
        "酮同通铜童",
        "醇纯春唇",
        "胺安按案",
        "肽太态泰",
        "酶梅美每眉",
    )

    private val CJK_CHAR_GROUPS: Map<Char, IntArray> = run {
        val temp = HashMap<Char, MutableList<Int>>()
        CJK_PHONETIC_GROUPS.forEachIndexed { groupId, chars ->
            for (ch in chars) {
                temp.getOrPut(ch) { mutableListOf() }.add(groupId)
            }
        }
        temp.mapValues { (_, list) -> list.toIntArray() }
    }

    /** Common Chinese function words guarded against aggressive 1-unrelated-char fuzzy replacement. */
    private val CJK_FUNCTION_CHARS: Set<Char> = setOf(
        '的', '了', '是', '在', '我', '你', '他', '她', '它', '不',
        '有', '和', '就', '也', '都', '要', '会', '很', '这', '那',
        '们', '着', '过', '把', '被', '让', '给', '到', '去', '来',
    )

    private val CJK_SPACE_CJK = Regex("""([\u4E00-\u9FFF\u3400-\u4DBF])\s+(?=[\u4E00-\u9FFF\u3400-\u4DBF])""")
    private val CJK_TO_LATIN = Regex("""([\u4E00-\u9FFF\u3400-\u4DBF])([A-Za-z])""")
    private val LATIN_TO_CJK = Regex("""([A-Za-z])([\u4E00-\u9FFF\u3400-\u4DBF])""")
    private val SPACE_BEFORE_PUNCT = Regex("""\s+([，。！？；：、,.!?;:])""")
    private val SPACE_AFTER_FULLWIDTH_PUNCT = Regex("""([，。！？；：、])\s+""")
    private val MULTI_WHITESPACE = Regex("""\s+""")
    private val LEADING_ARTIFACT_PUNCT = Regex("""^[,，、;；:：.\s]+""")
    private val DUP_FULLWIDTH_COMMA = Regex("""，{2,}""")
    private val DUP_FULLWIDTH_PERIOD = Regex("""。{2,}""")
    private val MIXED_COMMA_PERIOD = Regex("""[，,]\s*[。.]""")
    private val TRAILING_STRAY_DELIM = Regex("""[、,，]+$""")
    private val CJK_RUN_REGEX = Regex("""[\u4E00-\u9FFF\u3400-\u4DBF]+""")
    private val LATIN_WORD_REGEX = Regex("""[A-Za-z0-9][A-Za-z0-9._+-]*""")

    /** Reads all persisted user-defined custom hotwords from [SharedPreferences]. */
    fun getHotwords(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM_HOTWORDS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .toList()
    }

    /** Overwrites the persisted user-defined custom hotwords list in [SharedPreferences]. */
    fun setHotwords(context: Context, hotwords: Collection<String>) {
        val cleaned = sanitizeHotwordList(hotwords)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CUSTOM_HOTWORDS, cleaned.joinToString("\n")).apply()
    }

    /** Adds or updates a single custom hotword (supports plain `"codex go"` or `"codex go=朝阳,中阳"`). */
    fun addHotword(context: Context, hotword: String): Boolean {
        val trimmed = hotword.trim()
        if (trimmed.isEmpty()) return false
        val current = getHotwords(context).toMutableList()
        val key = canonicalOf(trimmed).lowercase(Locale.ROOT)
        current.removeAll { canonicalOf(it).lowercase(Locale.ROOT) == key }
        current.add(trimmed)
        setHotwords(context, current)
        return true
    }

    /** Removes a custom hotword by canonical name or exact entry match. */
    fun removeHotword(context: Context, hotword: String): Boolean {
        val trimmed = hotword.trim()
        if (trimmed.isEmpty()) return false
        val current = getHotwords(context).toMutableList()
        val key = canonicalOf(trimmed).lowercase(Locale.ROOT)
        val removed = current.removeAll {
            it.equals(trimmed, ignoreCase = true) ||
                canonicalOf(it).lowercase(Locale.ROOT) == key
        }
        if (removed) {
            setHotwords(context, current)
        }
        return removed
    }

    /** Clears all persisted user-defined custom hotwords. */
    fun clearHotwords(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_CUSTOM_HOTWORDS).apply()
    }

    /**
     * Runs the full post-CTC domain hotword correction & typography normalization pipeline:
     * 1. Cleans raw SentencePiece / invalid UTF-8 artifacts.
     * 2. Applies built-in Sol Next high-frequency domain dictionary.
     * 3. Applies user-editable custom hotwords (explicit aliases + fuzzy phonetic / edit-distance matching).
     * 4. Normalizes CJK-English spacing & cleans stray punctuation artifacts.
     */
    fun correct(
        text: String,
        customHotwords: Collection<String> = emptyList(),
        context: Context? = null,
    ): String {
        if (text.isBlank()) return ""
        var out = text
            .replace('\u2581', ' ')
            .replace("\uFFFD", "")
            .trim()
        if (out.isEmpty()) return ""

        out = applyBuiltInDictionary(out)

        val mergedCustom = buildList {
            if (context != null) {
                addAll(getHotwords(context))
            }
            addAll(customHotwords)
        }
        val parsedCustom = sanitizeHotwordList(mergedCustom)
            .map(::parseHotwordEntry)
            .filter { it.canonical.length >= 2 }
            .sortedByDescending { it.canonical.length }

        for (entry in parsedCustom) {
            for (alias in entry.explicitAliases.sortedByDescending { it.length }) {
                out = compileAliasRegex(alias).replace(out) { entry.canonical }
            }
            out = applyFuzzyHotword(out, entry.canonical)
        }

        return normalizeCjkEnglishSpacing(out)
    }

    /**
     * Polishes bilingual Chinese + English spacing and strips stray CTC punctuation artifacts:
     * - Collapses stray spaces between CJK characters.
     * - Inserts clean single spaces between adjacent CJK and Latin letters (e.g. `打开Sol Next` -> `打开 Sol Next`).
     * - Removes spaces before punctuation and after full-width punctuation.
     * - Strips stray leading punctuation and duplicate full-width comma/period artifacts.
     */
    fun normalizeCjkEnglishSpacing(input: String): String {
        if (input.isBlank()) return ""
        var s = input
            .replace('\u2581', ' ')
            .replace("\uFFFD", "")
            .let { MULTI_WHITESPACE.replace(it, " ") }
            .trim()
        s = CJK_SPACE_CJK.replace(s, "$1")
        s = CJK_TO_LATIN.replace(s, "$1 $2")
        s = LATIN_TO_CJK.replace(s, "$1 $2")
        s = SPACE_BEFORE_PUNCT.replace(s, "$1")
        s = SPACE_AFTER_FULLWIDTH_PUNCT.replace(s, "$1")
        s = DUP_FULLWIDTH_COMMA.replace(s, "，")
        s = DUP_FULLWIDTH_PERIOD.replace(s, "。")
        s = MIXED_COMMA_PERIOD.replace(s, "。")
        s = LEADING_ARTIFACT_PUNCT.replace(s, "")
        s = TRAILING_STRAY_DELIM.replace(s, "")
        return MULTI_WHITESPACE.replace(s, " ").trim()
    }

    /** Standard Levenshtein edit distance (case-insensitive for ASCII). */
    fun editDistance(a: String, b: String): Int {
        val s1 = a.lowercase(Locale.ROOT)
        val s2 = b.lowercase(Locale.ROOT)
        val m = s1.length
        val n = s2.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val c1 = s1[i - 1]
            for (j in 1..n) {
                val cost = if (c1 == s2[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    /**
     * Compact Metaphone-inspired English phonetic skeleton for ASR fuzzy matching
     * (e.g., `"Kubernetis"` and `"Kubernetes"` both map to `"KBRNTS"`, `"Antropic"` / `"Anthropic"` -> `"ANTRPK"`).
     */
    fun latinPhoneticKey(word: String): String {
        val raw = word.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
        if (raw.isEmpty()) return ""
        val normalized = raw
            .replace("ph", "f")
            .replace("ck", "k")
            .replace("ch", "k")
            .replace("sh", "s")
            .replace("th", "t")
            .replace("qu", "kw")
            .replace('q', 'k')
            .replace('c', 'k')
            .replace('z', 's')
            .replace('w', 'v')
            .replace('y', 'i')
        val sb = StringBuilder(normalized.length)
        var prev = '\u0000'
        for (idx in normalized.indices) {
            val ch = normalized[idx]
            if (ch == prev) continue
            prev = ch
            val isVowel = ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u'
            if (idx == 0 || !isVowel) {
                sb.append(ch.uppercaseChar())
            }
        }
        return sb.toString()
    }

    /** Returns `0f` for identical CJK chars, `0.25f` for known homophone/ASR confusions, `1f` otherwise. */
    internal fun cjkPhoneticCost(a: Char, b: Char): Float {
        if (a == b) return 0f
        val ga = CJK_CHAR_GROUPS[a] ?: return 1f
        val gb = CJK_CHAR_GROUPS[b] ?: return 1f
        for (x in ga) {
            for (y in gb) {
                if (x == y) return 0.25f
            }
        }
        return 1f
    }

    // These common nouns are also valid dictation. Correct them only in an app command.
    private val APP_CONTEXT = Regex("""(打开|启动|切到|进入|切换到|去|用|上|在)\s*(威信|协程)(?!旅行)""")

    private fun applyBuiltInDictionary(text: String): String {
        var out = APP_CONTEXT.replace(text) {
            it.groupValues[1] + if (it.groupValues[2] == "协程") "携程" else "微信"
        }
        for (rule in BUILT_IN_RULES) {
            out = rule.regex.replace(out) { rule.replacement }
        }
        return out
    }

    private fun applyFuzzyHotword(text: String, canonical: String): String {
        val hasCjk = canonical.any(::isCjkChar)
        val hasLatin = canonical.any(::isAsciiAlphaNum)
        return when {
            hasCjk && !hasLatin -> applyCjkFuzzyHotword(text, canonical)
            !hasCjk && hasLatin -> applyLatinFuzzyHotword(text, canonical)
            else -> applyMixedHotword(text, canonical)
        }
    }

    private fun applyCjkFuzzyHotword(text: String, hotword: String): String {
        val targetLen = hotword.length
        if (targetLen < 2 || text.length < targetLen) return text

        return CJK_RUN_REGEX.replace(text) { match ->
            val run = match.value
            if (run.length < targetLen) return@replace run
            val sb = StringBuilder(run.length)
            var i = 0
            while (i <= run.length - targetLen) {
                val window = run.substring(i, i + targetLen)
                val cost = scoreCjkWindow(window, hotword)
                if (cost != null) {
                    // Check if a strictly better overlapping match starts slightly later inside this window.
                    var betterOffset = -1
                    var bestCost: Float = cost
                    val limit = min(i + targetLen, run.length - targetLen + 1)
                    for (j in (i + 1) until limit) {
                        val altCost = scoreCjkWindow(run.substring(j, j + targetLen), hotword)
                        if (altCost != null && altCost + 0.01f < bestCost) {
                            bestCost = altCost
                            betterOffset = j
                        }
                    }
                    if (betterOffset != -1) {
                        sb.append(run[i])
                        i++
                    } else {
                        sb.append(hotword)
                        i += targetLen
                    }
                } else {
                    sb.append(run[i])
                    i++
                }
            }
            if (i < run.length) {
                sb.append(run.substring(i))
            }
            sb.toString()
        }
    }

    private fun scoreCjkWindow(window: String, hotword: String): Float? {
        if (window == hotword) return 0f
        val len = hotword.length
        var totalCost = 0f
        var exactCount = 0
        var unrelatedDiffs = 0
        var touchesFunctionWordOnMismatch = false
        for (k in 0 until len) {
            val wc = window[k]
            val hc = hotword[k]
            val c = cjkPhoneticCost(wc, hc)
            totalCost += c
            if (c == 0f) {
                exactCount++
            } else if (c >= 0.99f) {
                unrelatedDiffs++
                if (wc in CJK_FUNCTION_CHARS) {
                    touchesFunctionWordOnMismatch = true
                }
            }
        }
        return when {
            len == 2 -> {
                // 2-char CJK hotword requires both chars to be exact or known homophones.
                if (unrelatedDiffs == 0 && totalCost <= 0.55f) totalCost else null
            }
            len == 3 -> {
                val maxAllowed = if (touchesFunctionWordOnMismatch) 0.75f else 1.05f
                if (totalCost <= maxAllowed && (exactCount >= 1 || unrelatedDiffs == 0)) totalCost else null
            }
            else -> {
                val maxAllowed = max(1.05f, len * 0.34f)
                val maxUnrelated = if (touchesFunctionWordOnMismatch) 0 else max(1, len / 3)
                if (totalCost <= maxAllowed && unrelatedDiffs <= maxUnrelated) totalCost else null
            }
        }
    }

    private fun applyLatinFuzzyHotword(text: String, hotword: String): String {
        val hwParts = hotword.trim().split(MULTI_WHITESPACE).filter { it.isNotEmpty() }
        if (hwParts.isEmpty()) return text

        if (hwParts.size > 1) {
            // Multi-word English hotword (e.g. "Sol Next", "Dr Chen"): match exact phrase or fuzzy adjacent span.
            val exactPhrase = compileAliasRegex(hotword)
            val afterExact = exactPhrase.replace(text) { Regex.escapeReplacement(hotword) }
            val joinedTarget = hwParts.joinToString("").lowercase(Locale.ROOT)
            if (joinedTarget.length < 5) return afterExact
            val targetPhonetic = latinPhoneticKey(joinedTarget)
            val matches = LATIN_WORD_REGEX.findAll(afterExact).toList()
            if (matches.size < hwParts.size) return afterExact

            val sb = StringBuilder(afterExact.length)
            var cursor = 0
            var idx = 0
            while (idx <= matches.size - hwParts.size) {
                val first = matches[idx]
                val last = matches[idx + hwParts.size - 1]
                val spanText = afterExact.substring(first.range.first, last.range.last + 1)
                val betweenOnlySpace = (idx until idx + hwParts.size - 1).all { k ->
                    val gap = afterExact.substring(matches[k].range.last + 1, matches[k + 1].range.first)
                    gap.isNotEmpty() && gap.all { it == ' ' || it == '-' }
                }
                if (betweenOnlySpace && isLatinFuzzyMatch(spanText.replace(" ", "").replace("-", ""), joinedTarget, targetPhonetic)) {
                    sb.append(afterExact, cursor, first.range.first)
                    sb.append(hotword)
                    cursor = last.range.last + 1
                    idx += hwParts.size
                } else {
                    idx++
                }
            }
            sb.append(afterExact, cursor, afterExact.length)
            return sb.toString()
        }

        val targetLower = hotword.lowercase(Locale.ROOT)
        val targetPhonetic = latinPhoneticKey(targetLower)
        return LATIN_WORD_REGEX.replace(text) { match ->
            val token = match.value
            if (token.equals(hotword, ignoreCase = true)) {
                hotword
            } else if (isLatinFuzzyMatch(token, targetLower, targetPhonetic)) {
                hotword
            } else {
                token
            }
        }
    }

    private fun isLatinFuzzyMatch(candidate: String, targetLower: String, targetPhonetic: String): Boolean {
        val candLower = candidate.lowercase(Locale.ROOT)
        if (candLower == targetLower) return true
        val len = targetLower.length
        if (len < 4) return false
        if (abs(candLower.length - len) > 2) return false
        val dist = editDistance(candLower, targetLower)
        val candPhonetic = latinPhoneticKey(candLower)
        val phoneticExact = targetPhonetic.length >= 3 && candPhonetic == targetPhonetic
        return when {
            len <= 5 -> dist <= 1 && (candLower[0] == targetLower[0] || phoneticExact)
            len <= 8 -> dist <= 1 || (dist <= 2 && (phoneticExact || editDistance(candPhonetic, targetPhonetic) <= 1))
            else -> {
                val maxDist = max(2, len / 4)
                dist <= maxDist && (phoneticExact || editDistance(candPhonetic, targetPhonetic) <= 1 || dist <= 2)
            }
        }
    }

    private fun applyMixedHotword(text: String, hotword: String): String {
        val exact = compileAliasRegex(hotword)
        return exact.replace(text) { hotword }
    }

    private fun compileAliasRegex(alias: String): Regex {
        val escaped = Regex.escape(alias.trim())
        val prefix = if (alias.firstOrNull()?.let(::isAsciiAlphaNum) == true) "(?<![A-Za-z0-9])" else ""
        val suffix = if (alias.lastOrNull()?.let(::isAsciiAlphaNum) == true) "(?![A-Za-z0-9])" else ""
        return Regex("$prefix$escaped$suffix", RegexOption.IGNORE_CASE)
    }

    private fun parseHotwordEntry(raw: String): ParsedHotword {
        val trimmed = raw.trim()
        val sepIdx = when {
            trimmed.contains("->") -> trimmed.indexOf("->")
            trimmed.contains('=') -> trimmed.indexOf('=')
            else -> -1
        }
        if (sepIdx <= 0) {
            return ParsedHotword(canonical = trimmed, explicitAliases = emptyList())
        }
        val sepLen = if (trimmed.startsWith("->", sepIdx)) 2 else 1
        val canonical = trimmed.substring(0, sepIdx).trim()
        val aliases = trimmed.substring(sepIdx + sepLen)
            .split(',', '，', '|', '/', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(canonical, ignoreCase = true) }
            .distinct()
        return ParsedHotword(canonical = canonical, explicitAliases = aliases)
    }

    private fun canonicalOf(raw: String): String = parseHotwordEntry(raw).canonical

    private fun sanitizeHotwordList(hotwords: Collection<String>): List<String> =
        hotwords.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { canonicalOf(it).lowercase(Locale.ROOT) }
            .take(MAX_CUSTOM_HOTWORDS)
            .toList()

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

    private fun isAsciiAlphaNum(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'
}
