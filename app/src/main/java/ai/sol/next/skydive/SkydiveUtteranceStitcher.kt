// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.voice.SolSemanticTurnDetector

/** The caller owns the timer. A segment that starts inside the window may finish ASR after it. */
internal class SkydiveUtteranceStitcher {
    companion object {
        const val CONTINUATION_MS = 950L
        const val SILENCE_MS = 340
        private val unfinishedSend = Regex("""(?:^|帮我|请|然后)给[\p{L}\d]{1,12}发$""")
    }

    var pending = ""
        private set
    private var deadline = 0L

    fun accept(raw: String, nowMs: Long): String? {
        val text = SolSemanticTurnDetector.stitchSegments(listOf(pending), raw)
        val bare = text.trimEnd('。', '.', '！', '!', '？', '?', '，', ',', '…', ' ')
        if (bare.isEmpty()) return null
        // A bare app launch is complete in live mode, even if the general detector calls it a lead-in.
        if (SolSemanticTurnDetector.classify(bare) == SolSemanticTurnDetector.TurnTier.INCOMPLETE_DANGLING ||
            unfinishedSend.containsMatchIn(bare)
        ) {
            pending = bare
            deadline = nowMs + CONTINUATION_MS
            return null
        }
        reset()
        return text
    }

    fun expire(nowMs: Long, speechOrAsrInFlight: Boolean): String? {
        if (speechOrAsrInFlight || nowMs < deadline || pending.isEmpty()) return null
        return pending.also { reset() }
    }

    fun reset() {
        pending = ""
        deadline = 0L
    }
}

enum class SkydiveVoicePhase(val zh: String, val en: String) {
    IDLE("已暂停", "Paused"), LISTENING("正在聆听", "Listening"),
    SPEAKING_USER("听你说", "Hearing you"), CONTINUING("我在听，继续说…", "Go on, I’m listening…"),
    THINKING("正在思考", "Thinking"), ACTING("正在操作", "Acting"),
    SPEAKING_AI("正在回答", "Speaking"), RECONNECTING("正在重连", "Reconnecting"),
}

internal enum class SkydiveVoiceReflex {
    GREET, REPEAT, LOUDER, QUIETER, FASTER, SLOWER, SPEAKER, EARPIECE;

    fun nextRate(rate: Float): Float =
        (rate + when (this) { FASTER -> 0.1f; SLOWER -> -0.1f; else -> 0f }).coerceIn(0.85f, 1.45f)

    companion object {
        fun match(raw: String): SkydiveVoiceReflex? = when (
            raw.trim().trimEnd('。', '.', '！', '!', '？', '?', '，', ',').lowercase()
        ) {
            "你好", "在吗", "你在吗", "hello" -> GREET
            "再说一遍", "刚才说什么", "你刚才说什么", "repeat that" -> REPEAT
            "大声点", "大声一点", "音量大一点", "louder" -> LOUDER
            "小声点", "小声一点", "音量小一点", "quieter" -> QUIETER
            "说快点", "说快一点", "speak faster" -> FASTER
            "说慢点", "说慢一点", "speak slower" -> SLOWER
            "开外放", "切扬声器", "打开扬声器", "speakerphone" -> SPEAKER
            "切听筒", "关外放", "切到听筒", "earpiece" -> EARPIECE
            else -> null
        }
    }
}
