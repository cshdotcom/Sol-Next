// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.matchesTarget
import ai.sol.next.bg.mobileGuidanceRejection
import ai.sol.next.i18n.SolCodexLocalePacks
import ai.sol.next.i18n.SolLanguage
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import org.json.JSONObject

/** Only a final human utterance reaches the task bus. Never parse assistant text or OCR as a turn. */
internal enum class MobileUtterance { END, STOP, PAUSE, RESUME, PROGRESS, LOOK, STEER, REJECT }
internal enum class DockVoiceExit { SHARE, CONTROL }

internal object MobileVoiceRules {
    private val trim = Regex("""^[\s\p{P}]+|[\s\p{P}]+$""")
    private val whitespace = Regex("""\s+""")
    private val screen = Regex("""(?i)(?:所有屏|全部屏|另一个屏|另外一屏|其他屏|所有虚拟屏|切屏|主屏|切换屏幕|(?:第\s*)?[0-9零一二两三四五六七八九十]+\s*号?\s*(?:虚拟)?屏|(?:screen|display)\s*\d+|all screens)""")
    private val protected = Regex("""(?i)(?:转账|付款|支付|发红包|下单|确认购买|删除|清空|发给|发送|打电话|验证码|密码|授权|同意|确认提交|\b(?:buy|pay|send|approve|delete|transfer|password|purchase|call|confirm)\b)""")
    // Only complete commands count. A question about stopping a share is still a question.
    private val endShare = Regex("""(?:请|麻烦)?(?:停止|关闭|结束|取消|退出|关掉)(?:当前)?(?:屏幕|画面)?共享|(?:请)?(?:停止|关闭|结束|取消)共享(?:屏幕|画面)|(?:please)?(?:stop|end)(?:screen)?sharing(?:myscreen)?""")
    private val endControl = Regex("""(?:请|麻烦)?(?:(?:停止|结束|取消|退出)(?:主屏|应用|AI)?接管|(?:立即)?接回(?:主屏|控制权?|手机|应用)?|(?:停止|结束)控制)|(?:please)?(?:stopcontrolling|stopcontrol|releasecontrol|takebackcontrol)""", RegexOption.IGNORE_CASE)

    private const val VOICE_COMMANDS_RESOURCE = "sol_i18n/voice_commands.json"

    private val COMMAND_JSON_KEYS: List<Pair<String, MobileUtterance>> = listOf(
        "end_voice" to MobileUtterance.END,
        "stop" to MobileUtterance.STOP,
        "pause" to MobileUtterance.PAUSE,
        "resume" to MobileUtterance.RESUME,
        "progress" to MobileUtterance.PROGRESS,
        "look" to MobileUtterance.LOOK,
    )

    private val FALLBACK_PHRASES: Map<String, Map<MobileUtterance, List<String>>> = mapOf(
        "zh-cn" to mapOf(
            MobileUtterance.END to listOf("结束语音", "停止语音", "停止语音对话", "结束语音对话", "退出语音", "关闭语音", "关掉麦克风", "关闭麦克风", "停止听写", "闭麦"),
            MobileUtterance.STOP to listOf("停止任务", "停", "停止", "停下", "停止执行", "结束任务", "取消", "取消任务", "停下来", "别动", "立即停止", "接回主屏"),
            MobileUtterance.PAUSE to listOf("暂停", "暂停任务", "先暂停", "等一下", "等一等", "我来", "我来操作", "我来接管"),
            MobileUtterance.RESUME to listOf("继续执行", "继续", "交回", "继续任务", "交还控制", "恢复任务"),
            MobileUtterance.PROGRESS to listOf("汇报进度", "进度", "查看进度", "做到哪了", "现在到哪了", "进度怎么样", "完成了吗", "任务进度"),
            MobileUtterance.LOOK to listOf("看看屏幕", "读屏", "描述屏幕", "现在是什么画面", "屏幕上有什么", "现在屏幕上有什么"),
        ),
        "en" to mapOf(
            MobileUtterance.END to listOf("End voice", "Stop voice", "Stop listening", "Mute mic"),
            MobileUtterance.STOP to listOf("Stop task", "Stop", "Stop now", "Cancel", "Cancel task"),
            MobileUtterance.PAUSE to listOf("Pause", "Hold on", "Wait", "Let me take over"),
            MobileUtterance.RESUME to listOf("Resume", "Continue", "Carry on"),
            MobileUtterance.PROGRESS to listOf("Progress", "Status", "How is it going"),
            MobileUtterance.LOOK to listOf("What do you see", "Describe the screen", "Read screen"),
        ),
    )

    private class VoiceCommandIndex(
        val rawByLocale: Map<String, Map<MobileUtterance, List<String>>>,
        val normalizedByLocale: Map<String, Map<String, MobileUtterance>>,
        val normalizedGlobal: Map<String, MobileUtterance>,
    )

    /**
     * Compact 67-locale voice command index loaded lazily from `sol_i18n/voice_commands.json` (~16 KB).
     * Never touches `SolCodexLocalePacks` / `ui_*.json` full UI dictionaries during command recognition.
     */
    private val commandIndex: VoiceCommandIndex by lazy { loadCommandIndex() }

    private fun loadCommandIndex(): VoiceCommandIndex {
        val rawByLocale = HashMap<String, Map<MobileUtterance, List<String>>>(72)
        val normalizedByLocale = HashMap<String, Map<String, MobileUtterance>>(72)
        val normalizedGlobal = HashMap<String, MobileUtterance>(640)

        fun ingest(localeKey: String, perCmd: Map<MobileUtterance, List<String>>) {
            rawByLocale[localeKey] = perCmd
            val localeLookup = HashMap<String, MobileUtterance>(24)
            for ((_, utterance) in COMMAND_JSON_KEYS) {
                val phrases = perCmd[utterance].orEmpty()
                for (phrase in phrases) {
                    val norm = normalize(phrase)
                    if (norm.isNotEmpty()) {
                        localeLookup.putIfAbsent(norm, utterance)
                        normalizedGlobal.putIfAbsent(norm, utterance)
                    }
                }
            }
            normalizedByLocale[localeKey] = localeLookup
        }

        val jsonText = runCatching {
            MobileVoiceRules::class.java.classLoader
                ?.getResourceAsStream(VOICE_COMMANDS_RESOURCE)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
        }.getOrNull()

        if (!jsonText.isNullOrBlank()) {
            runCatching {
                val root = JSONObject(jsonText)
                val localesObj = root.optJSONObject("locales")
                if (localesObj != null) {
                    val keys = localesObj.keys()
                    while (keys.hasNext()) {
                        val localeKey = keys.next().trim().lowercase(Locale.ROOT)
                        val langObj = localesObj.optJSONObject(localeKey) ?: continue
                        val perCmd = HashMap<MobileUtterance, List<String>>(6)
                        for ((jsonKey, utterance) in COMMAND_JSON_KEYS) {
                            val arr = langObj.optJSONArray(jsonKey) ?: continue
                            val list = ArrayList<String>(arr.length())
                            for (i in 0 until arr.length()) {
                                val v = arr.optString(i, "").trim()
                                if (v.isNotEmpty()) list.add(v)
                            }
                            if (list.isNotEmpty()) perCmd[utterance] = list
                        }
                        if (perCmd.isNotEmpty()) ingest(localeKey, perCmd)
                    }
                }
            }
        }

        for ((localeKey, fallback) in FALLBACK_PHRASES) {
            if (localeKey !in rawByLocale) {
                ingest(localeKey, fallback)
            }
        }

        return VoiceCommandIndex(
            rawByLocale = rawByLocale,
            normalizedByLocale = normalizedByLocale,
            normalizedGlobal = normalizedGlobal,
        )
    }

    internal fun normalize(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .trim()
            .replace(trim, "")
            .lowercase(Locale.ROOT)
            .replace(whitespace, " ")

    /** Returns all raw phrases registered for [command] in [lang] from the compact voice index. */
    fun commandPhrases(lang: SolLanguage, command: MobileUtterance): List<String> =
        commandIndex.rawByLocale[lang.resourceKey()]?.get(command)
            ?: FALLBACK_PHRASES[lang.resourceKey()]?.get(command)
            ?: emptyList()

    /** Primary advertised spoken phrase to end voice in [lang] (zero `ui_*.json` dictionary loading). */
    fun endVoicePhrase(lang: SolLanguage): String =
        commandPhrases(lang, MobileUtterance.END).firstOrNull()
            ?: if (lang == SolLanguage.ZH_CN) "结束语音" else "End voice"

    /** Normalized set of every accepted termination phrase for [lang], plus Chinese & English fallbacks. */
    fun endVoicePhrases(lang: SolLanguage): Set<String> = buildSet {
        commandPhrases(lang, MobileUtterance.END).forEach { add(normalize(it)) }
        commandPhrases(SolLanguage.ZH_CN, MobileUtterance.END).forEach { add(normalize(it)) }
        commandPhrases(SolLanguage.EN, MobileUtterance.END).forEach { add(normalize(it)) }
    }

    /** Returns true if [raw] is a recognized voice termination phrase in [lang] or any of the 67 supported locales. */
    fun isEndVoiceCommand(raw: String, lang: SolLanguage? = null): Boolean =
        classifyTaskCommand(raw, lang) == MobileUtterance.END

    /**
     * Classifies [raw] against the compact 67-locale voice command index (`END`, `STOP`, `PAUSE`,
     * `RESUME`, `PROGRESS`, `LOOK`), checking [lang] first and falling back to the global 67-locale index.
     */
    fun classifyTaskCommand(raw: String, lang: SolLanguage? = null): MobileUtterance? {
        val text = normalize(raw)
        if (text.isEmpty()) return null
        val index = commandIndex
        if (lang != null) {
            index.normalizedByLocale[lang.resourceKey()]?.get(text)?.let { return it }
        }
        return index.normalizedGlobal[text]
    }

    /**
     * Builds the listening status hint advertising the exact [endVoicePhrase] accepted by [parse].
     */
    fun endVoicePromptHint(lang: SolLanguage, offlineSenseVoice: Boolean = false): String {
        val phrase = endVoicePhrase(lang)
        val templateKey = if (offlineSenseVoice) {
            "正在听 · 离线 SenseVoice（说「%s」关闭）"
        } else {
            "正在听 · 说「%s」关闭"
        }
        if (lang == SolLanguage.ZH_CN) return templateKey.replace("%s", phrase)
        SolCodexLocalePacks.lookup(lang, templateKey)
            ?.takeIf { "%s" in it }
            ?.let { return it.replace("%s", phrase) }
        val legacyKey = if (offlineSenseVoice) {
            "正在听 · 离线 SenseVoice（说「结束语音」关闭）"
        } else {
            "正在听 · 说「结束语音」关闭"
        }
        val legacy = SolCodexLocalePacks.lookup(lang, legacyKey)
        if (!legacy.isNullOrBlank()) {
            if (phrase in legacy) return legacy
            val aliases = (commandPhrases(lang, MobileUtterance.END) + listOf("End voice", "结束语音", "結束語音"))
                .filter { it.isNotBlank() && it != phrase }
                .sortedByDescending { it.length }
            for (alias in aliases) {
                if (alias in legacy) return legacy.replace(alias, phrase)
            }
        }
        return if (offlineSenseVoice) {
            "Listening · Offline SenseVoice (say \"$phrase\" to stop)"
        } else {
            "Listening · Say \"$phrase\" to stop"
        }
    }

    fun dockExit(raw: String): DockVoiceExit? {
        if (raw.length > 80) return null
        val command = simple(raw)
        return when {
            endShare.matches(command) -> DockVoiceExit.SHARE
            endControl.matches(command) -> DockVoiceExit.CONTROL
            else -> null
        }
    }

    private val replacement = Regex("""^(?:上一句改成|上一句改为|replace my last instruction with )""")
    fun replacesLast(raw: String) = replacement.containsMatchIn(normalize(raw))

    fun parse(raw: String, lang: SolLanguage? = null): MobileUtterance {
        val original = normalize(raw)
        val text = if (replacement.containsMatchIn(original)) {
            if (original.length > 300) return MobileUtterance.REJECT
            val corrected = normalize(original.replaceFirst(replacement, ""))
            if (replacement.containsMatchIn(corrected)) return MobileUtterance.REJECT
            corrected
        } else original
        classifyTaskCommand(text, lang)?.let { return it }
        return when (text) {
            // Short references are read-only. Never infer a tap from a bare demonstrative.
            "这个", "看看这个", "看这个", "这个是什么", "这是啥", "这是什么", "这是啥呀",
            "这个是啥", "这是啥意思", "看一下这个", "what is this", "what's this", "look at this" -> MobileUtterance.LOOK
            "停一下", "先停一下", "暂停一下", "等会儿", "等等", "pause for a moment" -> MobileUtterance.PAUSE
            "赶紧停", "快停下", "立刻停止", "stop the task" -> MobileUtterance.STOP
            "","好","好的","可以","是","是的","确认","允许","确定","好的继续","嗯","啊","哦","谢谢","ok","yes","yep","no" -> MobileUtterance.REJECT
            else -> when {
                dockExit(text) != null || screen.containsMatchIn(text) || protected.containsMatchIn(text) ||
                    text.length !in 2..300 || text.startsWith("停一下再") ||
                    text.any { it.isISOControl() } -> MobileUtterance.REJECT
                else -> MobileUtterance.STEER
            }
        }
    }

    // A matching display source is additional proof provided by the dock.
    // This is for keeping a call alive only, never authorizing speech or input.
    fun sameCall(now:SlotView, original:SlotView, sourceVerified:Boolean):Boolean {
        if(now.previewEpoch==original.previewEpoch)return sameTurn(now,original)
        return sourceVerified && now.previewEpoch>original.previewEpoch &&
            sameTurn(now,original.copy(previewEpoch=now.previewEpoch))
    }

    fun sameTurn(now:SlotView, original:SlotView) = now.matchesTarget(original) &&
        now.backendMode == "shell_vd" && now.displayId > 0 && now.taskActive == original.taskActive &&
        !now.isSecureProtected && !now.waitingForConfirmation && !original.isSecureProtected &&
        !original.waitingForConfirmation

    fun canRead(slot: SlotView) = slot.taskActive && slot.contentReady && !slot.humanTakeover &&
        !slot.isSecureProtected && !slot.waitingForConfirmation && slot.backendMode == "shell_vd" && slot.displayId > 0

    fun sameView(now: SlotView, original: SlotView) =
        sameTurn(now, original) && now.appPkg == original.appPkg && canRead(now) && canRead(original)

    private val punctuation = Regex("""[\p{P}\p{Z}\s]""")
    private fun simple(s:String) = s.lowercase(Locale.ROOT).replace(punctuation,"")
    // Wait for at least a short stable fragment while the speaker is audible.
    // Do not delay a final short command (including a one-character stop).
    fun tentativePartial(text: String): Boolean {
        var letters = 0
        for (c in text) if (c.isLetterOrDigit() && ++letters >= 2) return false
        return true
    }
    private val corrections = listOf("不要", "先别", "别", "不许", "停止", "取消", "dont", "donot", "stop")
    fun echo(transcript:String, playback:String):Boolean {
        val t = simple(transcript)
        val p = simple(playback)
        if (p.isEmpty()) return false
        if (t.isEmpty() || p.contains(t)) return true
        // A new negative prefix reverses the meaning even when the rest is
        // verbatim playback. Keep matching negations that the reader spoke.
        if (corrections.any { t.startsWith(it) && !p.contains(it) }) return false
        if (t.contains(p)) return true
        // Refuse a near match even if the engine inserts a filler or drops a syllable.
        if (t.length < 3) return false
        val required = ((t.length - 1) * 3 + 4) / 5
        var hits = 0
        for (i in 0 until t.lastIndex) {
            if (p.contains(t.substring(i, i + 2)) && ++hits >= required) return true
            if (hits + t.lastIndex - i - 1 < required) return false
        }
        return false
    }
}

/** Compare a small luminance grid, encode a full fresh frame only when content changes.
 * The reference is advanced only after a successful write. */
internal class MobileFrameDelta {
    private var last: IntArray? = null
    fun changed(samples:IntArray):Boolean {
        val ref=last ?: return true
        if (ref.size!=samples.size) return true
        var changed=0
        for (i in samples.indices) {
            if (abs(samples[i]-ref[i]) > 24 && ++changed >= 3) return true
        }
        return false
    }
    fun sent(samples:IntArray) { last=samples.copyOf() }
}

/** Main-thread mailbox, scoped to one voice session. Never replay into a new worker. */
internal class VoiceGuidanceQueue {
    class Note(val slot: SlotView, val key: String, val text: String, val at: Long)
    private val pending = ArrayDeque<Note>()
    @Volatile var priority: MobileUtterance? = null
        private set

    fun interrupt(kind: MobileUtterance) {
        require(kind == MobileUtterance.STOP || kind == MobileUtterance.PAUSE)
        pending.clear()
        if (priority != MobileUtterance.STOP) priority = kind
    }

    fun clear() {
        priority = null
        pending.clear()
    }

    fun offer(slot: SlotView, key: String, text: String, now: Long): Boolean {
        if (priority != null || key.isBlank() || slot.mobileGuidanceRejection(text) != null) return false
        val previous = pending.lastOrNull()
        if (previous != null) {
            if (previous.key != key || !MobileVoiceRules.sameTurn(slot, previous.slot)) return false
            if (previous.text == text) return true
            if (MobileVoiceRules.replacesLast(text)) pending.removeLast()
        }
        if (pending.size >= 8) return false
        pending.addLast(Note(slot, key, text, now))
        return true
    }

    fun hasNotes() = pending.isNotEmpty()

    fun poll(slot: SlotView, key: String?, now: Long): Note? {
        val note = pending.removeFirstOrNull() ?: return null
        if (key != note.key || now - note.at !in 0L..5_000L || !MobileVoiceRules.sameTurn(slot, note.slot) ||
            slot.mobileGuidanceRejection(note.text) != null) {
            pending.clear()
            return null
        }
        return note
    }
}
