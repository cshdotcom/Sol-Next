package ai.sol.next.os

/** Only in-memory drafts. A reused screen receives a new control key and cannot inherit old text. */
internal class CapsuleInputDrafts {
    private val drafts = linkedMapOf<CapsuleDraftTarget, String>()
    var current: CapsuleDraftTarget? = null
        private set

    fun reset() {
        current = null
        drafts.clear()
    }

    fun select(next: CapsuleDraftTarget, text: String): String {
        val before = current
        if (before == next) return text
        if (before?.owner != next.owner) reset()
        else if (text.isNotEmpty()) drafts[before] = text
        else drafts.remove(before)
        current = next
        while (drafts.size > 16) drafts.remove(drafts.keys.first())
        return drafts.remove(next).orEmpty()
    }

    fun canSend(target: CapsuleDraftTarget, liveKeys: Map<String, String>, pending: Set<String>): Boolean {
        if (current != target) return false
        if (target.slot != null) return target.key != null && liveKeys[target.slot] == target.key && target.question == null
        return target.key == null && (target.question == null || target.question in pending)
    }
}

internal object CapsuleSummary {
    fun label(lang: String, pending: Int, running: Int, verified: Int, total: Int,
              paused: Boolean, step: Int, active: Boolean, selected: Int?): String {
        fun t(zh:String,en:String,ru:String) = when(lang.substringBefore('-')) {
            "en" -> en
            "ru" -> ru
            else -> zh
        }
        val prefix = selected?.let { "#$it · " }.orEmpty()
        return when {
            pending > 0 -> t("$pending 项待答","$pending pending","Ждут ответа: $pending")
            paused -> prefix + t("已暂停","Paused","Пауза")
            selected != null -> prefix + t("执行中","Running","В работе")
            total > 0 && running > 0 -> t("$running 屏运行 · $verified 已核验","$running active · $verified verified","Работают $running · готово $verified")
            active && step > 0 -> t("执行到第 $step 步","Step $step","Шаг $step")
            active -> t("执行中","Running","В работе")
            total > 0 -> t("$verified/$total 屏已核验","$verified/$total verified","Готово $verified/$total")
            else -> t("虚拟屏","Display","Экран")
        }
    }
}
