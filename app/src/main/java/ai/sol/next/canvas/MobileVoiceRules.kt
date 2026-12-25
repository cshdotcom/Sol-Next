// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.matchesTarget
import java.util.Locale
import kotlin.math.abs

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

    fun dockExit(raw: String): DockVoiceExit? {
        if (raw.length > 80) return null
        val command = simple(raw)
        return when {
            endShare.matches(command) -> DockVoiceExit.SHARE
            endControl.matches(command) -> DockVoiceExit.CONTROL
            else -> null
        }
    }

    fun parse(raw: String): MobileUtterance {
        val text = raw.trim().replace(trim, "").lowercase(Locale.ROOT).replace(whitespace," ")
        return when (text) {
            "结束语音","停止语音","停止语音对话","结束语音对话","退出语音","关闭语音","关掉麦克风","关闭麦克风","停止听写","闭麦","stop listening","end voice","mute mic" -> MobileUtterance.END
            "停","停止","停下","停止执行","结束任务","停止任务","取消","取消任务","停下来","别动","立即停止","接回主屏","stop","stop now","cancel","stop task","cancel task" -> MobileUtterance.STOP
            "暂停","暂停任务","先暂停","等一下","等一等","我来","我来操作","我来接管","pause","hold on","wait","let me take over" -> MobileUtterance.PAUSE
            "继续","交回","继续执行","继续任务","交还控制","恢复任务","resume","continue","carry on" -> MobileUtterance.RESUME
            "进度","汇报进度","查看进度","做到哪了","现在到哪了","进度怎么样","完成了吗","任务进度","status","progress","how is it going" -> MobileUtterance.PROGRESS
            "看看屏幕","读屏","描述屏幕","现在是什么画面","屏幕上有什么","现在屏幕上有什么","what do you see","describe the screen","read screen" -> MobileUtterance.LOOK
            "","好","好的","可以","是","是的","确认","允许","确定","好的继续","嗯","啊","哦","谢谢","ok","yes","yep","no" -> MobileUtterance.REJECT
            else -> when {
                dockExit(text) != null || screen.containsMatchIn(text) || protected.containsMatchIn(text) ||
                    text.length !in 2..300 || text.startsWith("停一下再") ||
                    text.any { it.isISOControl() } -> MobileUtterance.REJECT
                else -> MobileUtterance.STEER
            }
        }
    }

    fun sameTurn(now:SlotView, original:SlotView) = now.matchesTarget(original) &&
        now.backendMode == "shell_vd" && now.displayId > 0 && now.taskActive == original.taskActive &&
        !now.isSecureProtected && !now.waitingForConfirmation && !original.isSecureProtected &&
        !original.waitingForConfirmation

    private val punctuation = Regex("""[\p{P}\p{Z}\s]""")
    private fun simple(s:String) = s.lowercase(Locale.ROOT).replace(punctuation,"")
    fun echo(transcript:String, playback:String):Boolean {
        val t = simple(transcript)
        val p = simple(playback)
        if (p.isEmpty()) return false
        if (t.isEmpty() || p.contains(t) || t.contains(p)) return true
        // Refuse a near match even if the engine inserts a filler or drops a syllable.
        if (t.length < 3) return false
        return t.windowed(2).count { it in p } * 5 >= (t.length - 1) * 3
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
