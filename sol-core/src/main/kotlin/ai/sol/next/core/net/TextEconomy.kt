package ai.sol.next.core.net

/** Represents the same message text before and after a known, local context reduction. */
class TextBaseline private constructor(internal val original:String,internal val sent:String,internal val parts:List<TextBaseline> = emptyList()) {
    override fun toString()="TextBaseline(redacted)"
    companion object {
        // The CLI serializes prior messages inside one user prompt. Take measurements only
        // if the complete prompt survived the adapter and every measured entry is unchanged.
        fun embedded(wire:String,expected:String,fragments:List<TextBaseline>):TextBaseline? {
            if(fragments.isEmpty() || expected.isBlank() || !wire.contains(expected))return null
            var start=0
            for(f in fragments) {
                val encoded=kotlinx.serialization.json.JsonPrimitive(f.sent).toString()
                val at=expected.indexOf(encoded,start)
                if(at<0)return null
                start=at+encoded.length
            }
            return TextBaseline("",wire,fragments)
        }
        /** Only internal compaction sites can attach a replacement including a generated marker. */
        internal fun reduced(original:String, sent:String):TextBaseline? =
            if (original.length in 1..96_000 && sent.isNotEmpty() && sent.length<original.length)
                TextBaseline(original,sent) else null
        fun of(original:String, sent:String):TextBaseline? =
            if (original.length<=96_000 && sent.isNotEmpty() && original.startsWith(sent))
                TextBaseline(original,sent) else null
    }
}

internal object TextEconomy {
    data class Reduction(val tokens:Pair<Long,Long>?,val characters:Long?,val reference:Long?)

    /**
     * Preserve the first complete read and its position in the stable prefix. Replace only
     * byte-identical consecutive read results within THIS wire request. Recompute after
     * pruning so a marker never points outside context. No write results or images.
     */
    fun compactObservations(messages:List<SolMeshClient.ChatMessage>):List<SolMeshClient.ChatMessage> {
        if(messages.size<4)return messages
        var result:MutableList<SolMeshClient.ChatMessage>?=null
        var last:String?=null
        var lastName:String?=null
        var lastArgs:String?=null
        for(i in messages.indices) {
            val m=messages[i]
            if(m.role=="assistant" && m.toolCalls.size==1 && !m.hasImages)continue
            val call=if(i>0 && m.role=="tool" && m.content.length>=400 && !m.hasImages &&
                m.toolCalls.isEmpty() && m.measuredSource==null && !m.toolCallId.isNullOrBlank())
                messages[i-1].takeIf {it.role=="assistant" && !it.hasImages}?.toolCalls?.singleOrNull()
                else null
            if(call==null || call.id!=m.toolCallId ||
                (call.name!="os_read_screen" && call.name!="os_see_screen" && call.name!="ui_inspect")) {
                last=null;lastName=null;lastArgs=null
                continue
            }
            if(lastName==call.name && lastArgs==call.argumentsJson && last==m.content) {
                val marker="[Identical text to the preceding read.]"
                val copy=result ?: messages.toMutableList().also {result=it}
                copy[i]=m.copy(content=marker,measuredSource=TextBaseline.reduced(m.content,marker))
            }
            last=m.content
            lastName=call.name
            lastArgs=call.argumentsJson
        }
        return result ?: messages
    }

    /** Run tokenization only on the accounting worker. Unmatched models get a separate
     * reference metric. A provider receipt is the only source of real request totals. */
    internal fun plan(modelId:String,messages:List<SolMeshClient.ChatMessage>): (() -> Reduction)? {
        val base=messages.mapNotNull { m -> m.measuredSource?.takeIf {
            it.sent==m.content && !m.hasImages && m.toolCalls.isEmpty()
        } }.flatMap { it.parts.ifEmpty { listOf(it) } }
        if(base.isEmpty())return null
        val encoding=LocalEncoding.forModel(modelId)
        return {
            val chars=base.sumOf { pair ->
                if(pair.original==pair.sent) 0L else
                    pair.original.codePointCount(0,pair.original.length).toLong()-
                        pair.sent.codePointCount(0,pair.sent.length)
            }.takeIf { it>=0 }
            // Zero reduction needs no reference vocabulary. An exact tokenizer still
            // counts unchanged fragments in the denominator of a mixed turn.
            if(encoding==null && base.all {it.sent==it.original}) Reduction(0L to 0L,0,null)
            else {
                val counts=runCatching {
                    val tokenizer=LocalEncoding.load(encoding ?: "o200k_base")
                    var original=0L
                    var sent=0L
                    for(pair in base) {
                        val n=tokenizer.count(pair.original)
                        original+=n
                        sent+=if(pair.sent==pair.original)n else tokenizer.count(pair.sent)
                    }
                    (original to sent).takeIf { original>=sent }
                }.getOrNull()
                if(encoding!=null)Reduction(counts,chars,null)
                else Reduction(null,chars,counts?.let { (a,b)->a-b })
            }
        }
    }

    internal fun check(modelId:String,messages:List<SolMeshClient.ChatMessage>): (() -> Pair<Long,Long>?)? {
        if(LocalEncoding.forModel(modelId)==null)return null
        val job=plan(modelId,messages) ?:return null
        return { job().tokens }
    }
}
