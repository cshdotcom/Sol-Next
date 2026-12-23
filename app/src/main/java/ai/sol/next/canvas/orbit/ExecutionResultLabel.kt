package ai.sol.next.canvas.orbit

import ai.sol.next.core.chat.SolConversationStore.PersistedTurn

internal data class ExecutionResultLabel(val state: String, val exitCode: Int?) {
    companion object {
        // 1043 persisted shell turns as chat, with an app-generated trailer after the code block.
        private val legacyTrailer = Regex("""^_exit=(-?[0-9]+) · [0-9]+ms · 内置 Termux Linux 工作站_$""")

        fun from(turn: PersistedTurn): ExecutionResultLabel {
            val shell = turn.routeInfo == "CLI · Termux 直跑"
            val exit = turn.exitCode ?: if (shell) {
                legacyTrailer.matchEntire(turn.replyText.substringAfterLast('\n'))?.groupValues?.get(1)?.toIntOrNull()
            } else null
            val state = when {
                turn.taskState == "stopped" || turn.taskState == "partial" -> turn.taskState
                turn.errorMsg != null || (exit != null && exit != 0) -> "failed"
                shell && exit == null -> "unverified"
                shell && exit == 0 && turn.taskState in setOf("", "chat") -> "verified"
                else -> turn.taskState
            }
            return ExecutionResultLabel(state, exit)
        }
    }
}
