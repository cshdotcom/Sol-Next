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
        fun of(original:String, sent:String):TextBaseline? =
            if (original.length<=96_000 && sent.isNotEmpty() && original.startsWith(sent))
                TextBaseline(original,sent) else null
    }
}

internal object TextEconomy {
    internal fun check(modelId:String,messages:List<SolMeshClient.ChatMessage>): (() -> Pair<Long,Long>?)? {
        val base=messages.mapNotNull { m -> m.measuredSource?.takeIf {it.sent==m.content && !m.hasImages && m.toolCalls.isEmpty()} }
            .flatMap { it.parts.ifEmpty { listOf(it) } }
        if(base.isEmpty())return null
        if(base.all {it.sent==it.original})return {0L to 0L}
        val encoding=LocalEncoding.forModel(modelId) ?:return null
        return {
            runCatching {
                var original=0L
                var sent=0L
                val tokenizer=LocalEncoding.load(encoding)
                for(pair in base) {
                    val a=tokenizer.count(pair.original)
                    original+=a
                    sent+=if(pair.sent==pair.original)a else tokenizer.count(pair.sent)
                }
                original to sent
            }.getOrNull()
        }
    }
}
