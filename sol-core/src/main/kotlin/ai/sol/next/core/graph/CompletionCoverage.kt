package ai.sol.next.core.graph

import java.security.MessageDigest
import java.text.Normalizer

/** Coverage of explicit numbered execution requirements. Does not judge the meaning of tool results. */
object CompletionCoverage {
    data class Item(val number:Int,val description:String,val key:String)
    enum class EvidenceKind { OBSERVED_RESULT, DISPATCH_ACKNOWLEDGEMENT, MODEL_CLAIM }
    data class Receipt(
        val runId:String,
        val itemKey:String,
        val evidenceId:String,
        val observedResult:String,
        val verified:Boolean,
        val kind:EvidenceKind=EvidenceKind.OBSERVED_RESULT,
    )
    data class Verdict(val applicable:Boolean,val items:List<Item>,val missing:List<Item>) {
        val covered:Int get()=items.size-missing.size
        val complete:Boolean get()=applicable && missing.isEmpty()
        fun blocker():String? = if(!applicable || missing.isEmpty()) null else
            "已核验 $covered/${items.size} 项。"+missing.take(6).joinToString("；") {
                "第${it.number}项「${it.description.take(64)}」缺少对应执行结果"
            }+"。请补齐这些项目或报告未完成，不能将本轮总结作为执行凭据。"
    }
    private val marker=Regex("""(?m)(?:^|[；;])[ \t]*(?:\[(\d+)\]|\((\d+)\)|（(\d+)）|(\d+)[)、．]|(\d+)\.[ \t]+)[ \t]*""")
    private fun normalized(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC)
        .trim().replace(Regex("\\s+")," ")

    /** Only a complete consecutive 1..N list activates this check. Plain tasks and data numbers are untouched. */
    fun items(goal:String):List<Item> {
        val matches=marker.findAll(goal).toList()
        if(matches.size<2) return emptyList()
        val numbers=matches.map { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.toIntOrNull() }
        if(numbers!=matches.indices.map { it+1 }) return emptyList()
        return matches.mapIndexed { index,m ->
            val body=goal.substring(m.range.last+1,matches.getOrNull(index+1)?.range?.first ?: goal.length).trim()
            if(body.isBlank()) return emptyList()
            val stable=normalized(body)
            val hash=MessageDigest.getInstance("SHA-256").digest(stable.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            Item(index+1,body,"${index+1}/$hash")
        }
    }

    /** Call only with receipts bound to a requirement by the execution verifier, never by final-summary text. */
    fun evaluate(goal:String, runId:String, receipts:Collection<Receipt>, executionTask:Boolean=true):Verdict {
        if(!executionTask) return Verdict(false,emptyList(),emptyList())
        val required=items(goal)
        if(required.isEmpty()) return Verdict(false,emptyList(),emptyList())
        val keys=if(runId.isBlank()) emptySet() else receipts.asSequence().filter {
            it.runId==runId && it.verified && it.kind==EvidenceKind.OBSERVED_RESULT &&
                it.evidenceId.isNotBlank() && it.observedResult.isNotBlank()
        }.map { it.itemKey }.toSet()
        return Verdict(true,required,required.filterNot { it.key in keys })
    }
}
