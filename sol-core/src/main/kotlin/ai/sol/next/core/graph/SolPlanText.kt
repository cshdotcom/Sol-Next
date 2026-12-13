package ai.sol.next.core.graph

/** Only an editable draft crosses the planner/executor boundary. Never execute output while streaming. */
object SolPlanText {
    private val item=Regex("""^\s*(?:[-*•]|\d{1,3}[.)、])\s+""")
    fun draft(raw:String):List<String> {
        val lines=raw.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if(lines.size !in 1..48 || lines.any { it.length>1024 || it.startsWith("\u0060\u0060\u0060") || it.startsWith("~~~") }) return emptyList()
        return lines.map { item.replaceFirst(it,"").trim() }.takeIf { it.none(String::isBlank) }.orEmpty()
    }
    fun request(text:String):Pair<Boolean,String>? {
        val m=Regex("""(?i)^/?((?:sol ?next|codex)(?:\s+(?:plan|chat|план|чат|规划|对话))?|用\s*codex\s*规划|交给\s*codex|规划任务|教我执行)[\s:：]+(.+)$""",RegexOption.DOT_MATCHES_ALL)
            .matchEntire(text.trim()) ?: return null
        val mode=m.groupValues[1].lowercase()
        return (!mode.endsWith("chat") && !mode.endsWith("чат") && !mode.endsWith("对话")) to m.groupValues[2].trim()
    }
}
