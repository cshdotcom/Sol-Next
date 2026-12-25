/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

/** Count verified screen actions only. Do not repeat text, links, or other screen contents in speech. */
internal class SkydiveGoalProgress {
    private var verified = 0
    private var uncertain = 0

    fun record(type: String, ok: Boolean) {
        if (type == "wait" || type == "zoom") return
        if (ok) verified++ else uncertain++
    }

    fun limitMessage(limit: Int) = buildString {
        append("已达到 ${limit} 步上限，任务暂停。")
        if (verified > 0) append("已验证 ${verified} 次操作。")
        if (uncertain > 0) append("另有 ${uncertain} 次操作结果待核对。")
        append("目标是否完成仍需确认。说“继续”后我会先重新查看屏幕，避免重复操作。")
    }
}
