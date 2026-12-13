package ai.sol.next.core.graph

/** Binds numbered task_finish references to recent *observations*, never to model notes or action arguments. */
class ObservedChecklist private constructor(private val goal:String,private val items:List<CompletionCoverage.Item>) {
    private val evidence=ArrayDeque<String>()
    private val receipts=linkedMapOf<Int,CompletionCoverage.Receipt>()
    private val claimed=mutableSetOf<String>()
    private val run=java.util.UUID.randomUUID().toString()
    private val row=Regex("""^\s*(?:\[|（|\()?(\d+)(?:\]|）|\)|[.、:：])\s*(.{2,160})$""")
    private val whitespace=Regex("\\s+")
    private fun compact(s:String)=s.trim().lowercase().replace(whitespace,"")
    fun observe(result:String) {
        val visible=compact(result.take(3500))
        if(visible.isEmpty() || visible==evidence.lastOrNull()) return
        if(evidence.size==64) evidence.removeFirst()
        evidence.addLast(visible)
    }
    fun bind(citations:String) {
        for(raw in citations.take(32000).lineSequence()) {
            val match=row.matchEntire(raw) ?: continue
            val number=match.groupValues[1].toIntOrNull() ?: continue
            val item=items.getOrNull(number-1) ?: continue
            val quote=compact(match.groupValues[2].trim('「','」','“','”','"'))
            if(number in receipts || quote.length<3 || quote in claimed || quote in compact(item.description)) continue
            if(evidence.none { quote in it }) continue
            claimed.add(quote)
            receipts[number]=CompletionCoverage.Receipt(run,item.key,quote,quote,true)
        }
    }
    fun missing():String? {
        val v=CompletionCoverage.evaluate(goal,run,receipts.values)
        if(v.complete) return null
        return v.blocker()+" 请仅处理尚未完成的项目，已执行的写入不要重放。使用 task_finish 的 evidence 逐行注明“序号: 结果原文”，每行至少三个字符。"
    }
    companion object {
        const val GUIDE="\n显式编号任务须逐项核验。task_finish 的 evidence 用多行文本，按原序号写“1: 结果原文”，每项摘录对应页面或查询结果中不同的连续文字，至少三个字符。不要引用目标文字或点击回执。"
        fun start(goal:String,execution:Boolean):ObservedChecklist? {
            if(!execution || !goal.any { it=='1' }) return null
            val items=CompletionCoverage.items(goal)
            return if(items.size<2) null else ObservedChecklist(goal,items)
        }
    }
}
