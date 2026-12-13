package ai.sol.next.voice

import ai.sol.next.voice.SolLiveVoiceEngine.UtteranceRoute

/** Only the manual mode selector changes the default. A prompt authorizes one transcript. */
internal class VoiceTaskMode {
    @Volatile var enabled = false
        private set

    fun select(task: Boolean) {
        enabled = task
    }

    enum class Choice { EXECUTE, CHAT, CANCEL }

    data class Prompt(val title: String, val question: String, val options: List<String>) {
        fun answer(text: String, cancelled: Boolean): Choice = when {
            cancelled -> Choice.CANCEL
            text == options[0] -> Choice.EXECUTE
            text == options[1] -> Choice.CHAT
            else -> Choice.CANCEL
        }
    }

    fun prompt(language: String): Prompt = when {
        language.startsWith("zh") -> Prompt(
            "这次语音请求怎么处理？",
            "对话只给出回答或建议，不操作手机。任务会按指令执行，必要时打开应用、使用虚拟屏。选择只对本次生效，首页和下次语音的模式保持不变。",
            listOf("本次执行任务", "本次只对话", "取消"),
        )
        language.startsWith("ru") -> Prompt(
            "Как обработать этот голосовой запрос?",
            "В режиме «Чат» Sol только отвечает или даёт совет, не управляя телефоном. В режиме «Задача» Sol выполняет запрос и при необходимости открывает приложения или виртуальный экран. Выбор действует только для этого запроса. Режим на главном экране и для следующего запроса не изменится.",
            listOf("Выполнить задачу", "Только чат", "Отмена"),
        )
        !language.startsWith("en") -> {
            val lang = ai.sol.next.i18n.SolLanguage.fromCodeOrNull(language) ?: ai.sol.next.i18n.SolLanguage.EN
            val copy = ai.sol.next.i18n.SubmissionCopy.forLanguage(lang)
            val modes = ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(lang)
            Prompt(copy.title, "${modes.modeChat} · ${copy.chatHint}\n${modes.modeTask} · ${copy.taskHint}",
                listOf(copy.execute, copy.chat, ai.sol.next.i18n.SolI18n.stringsFor(lang).cancel))
        }
        else -> Prompt(
            "How should Sol handle this voice request?",
            "Chat gives answers or advice without operating your phone. Task carries out your request and may open apps or use a virtual display. This choice applies only to this request. Your home screen and next voice request keep their current mode.",
            listOf("Run task once", "Chat only", "Cancel"),
        )
    }

    suspend fun authorize(
        route: UtteranceRoute,
        isCurrent: () -> Boolean,
        ask: suspend () -> Choice,
    ): UtteranceRoute? {
        if (!isCurrent()) return null
        if (enabled || (route != UtteranceRoute.DEVICE_TASK && route != UtteranceRoute.ADD_TASK &&
                route != UtteranceRoute.STEER_TASK)) return route
        val choice = ask()
        if (!isCurrent() || enabled) return null
        return when (choice) {
            Choice.EXECUTE -> route
            Choice.CHAT -> UtteranceRoute.CHAT
            Choice.CANCEL -> null
        }
    }
}
