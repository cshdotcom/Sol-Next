package ai.sol.next.core.net

import java.util.regex.Pattern

/**
 * Local text accounting for identified model families. Vocabulary entries are
 * length-prefixed byte strings in merge-rank order. See solusage/LICENSE-tiktoken.txt.
 * Never claim an exact tokenizer for a vendor alias. Unmatched model families may use
 * a separately labeled reference metric. This work never runs on the transport thread.
 */
internal class LocalEncoding private constructor(name:String) {
    companion object {
        private val newer=Regex("""(?:gpt-4o(?:-mini)?|gpt-4\.1(?:-mini|-nano)?|gpt-5(?:\.\d+)?(?:-mini|-nano|-pro|-codex(?:-mini|-max)?|-chat-latest)?|o1(?:-mini)?|o3(?:-mini)?|o4-mini)(?:-\d{4}-\d{2}-\d{2})?""")
        private val earlier=Regex("""(?:gpt-4(?:-turbo)?|gpt-3\.5-turbo)(?:-\d{4}(?:-\d{2}-\d{2})?)?""")
        fun forModel(model:String):String?=when(model.trim().lowercase().removePrefix("openai/")) {
            in newer -> "o200k_base"
            in earlier -> "cl100k_base"
            else -> null
        }
        private operator fun Regex.contains(name:String)=matches(name)
        private var cached:Pair<String,LocalEncoding>?=null
        @Synchronized fun load(name:String):LocalEncoding {
            cached?.let { if(it.first==name)return it.second }
            return LocalEncoding(name).also { cached=name to it }
        }
    }
    private val o=name=="o200k_base"
    private val data=checkNotNull(LocalEncoding::class.java.getResourceAsStream("/solusage/$name.ranks")).use { it.readBytes() }
    private val offsets=IntArray(if(o)199998 else 100256)
    private val buckets=IntArray(if(o)524288 else 262144)
    private val mask=buckets.size-1
    private val split=Pattern.compile(if(o)
        """[^\r\n\p{L}\p{N}]?[\p{Lu}\p{Lt}\p{Lm}\p{Lo}\p{M}]*[\p{Ll}\p{Lm}\p{Lo}\p{M}]+(?i:'s|'t|'re|'ve|'m|'ll|'d)?|[^\r\n\p{L}\p{N}]?[\p{Lu}\p{Lt}\p{Lm}\p{Lo}\p{M}]+[\p{Ll}\p{Lm}\p{Lo}\p{M}]*(?i:'s|'t|'re|'ve|'m|'ll|'d)?|\p{N}{1,3}| ?[^\s\p{L}\p{N}]+[\r\n/]*|\s*[\r\n]+|\s+(?!\S)|\s+"""
        else """'(?i:[sdmt]|ll|ve|re)|[^\r\n\p{L}\p{N}]?+\p{L}++|\p{N}{1,3}+| ?[^\s\p{L}\p{N}]++[\r\n]*+|\s++\z|\s*[\r\n]|\s+(?!\S)|\s""")
    private fun hash(bytes:ByteArray,a:Int,b:Int):Int {
        var h=-2128831035
        for(i in a until b) h=(h xor (bytes[i].toInt() and 255))*16777619
        return (h xor (h ushr 16)) and mask
    }
    init {
        var at=0
        for(i in offsets.indices){
            offsets[i]=at
            val end=at+1+(data[at].toInt() and 255)
            var pos=hash(data,at+1,end)
            while(buckets[pos]!=0)pos=(pos+1) and mask
            buckets[pos]=i+1
            at=end
        }
        check(at==data.size)
    }
    private fun rank(bytes:ByteArray,a:Int,b:Int):Int {
        if(b-a>128)return Int.MAX_VALUE
        var pos=hash(bytes,a,b)
        loop@while(true){
            val id=buckets[pos]-1
            if(id<0)return Int.MAX_VALUE
            val start=offsets[id]
            pos=(pos+1) and mask
            if((data[start].toInt() and 255)!=b-a)continue
            for(k in a until b)if(bytes[k]!=data[start+1+k-a])continue@loop
            return id
        }
    }
    private fun piece(buf:ByteArray):Int {
        val n=buf.size
        require(n in 1..2048)
        if(n==1 || rank(buf,0,n)!=Int.MAX_VALUE)return 1
        val ends=IntArray(n+1){it}
        val ranks=IntArray(n-1){rank(buf,it,it+2)}
        var size=n
        while(size>1) {
            var best=Int.MAX_VALUE
            var index=-1
            for(i in 0 until size-1)if(ranks[i]<best){best=ranks[i];index=i}
            if(index<0)break
            ends.copyInto(ends,index+1,index+2,size+1)
            if(index+2<size)ranks.copyInto(ranks,index,index+1,size-1)
            size--
            if(index>0)ranks[index-1]=rank(buf,ends[index-1],ends[index+1])
            if(index<size-1)ranks[index]=rank(buf,ends[index],ends[index+2])
        }
        return size
    }
    fun count(text:String):Long {
        // Java and Android differ on exotic whitespace and ill-formed UTF-16.
        // Omit rather than substitute an unrecognized character.
        require(text.none{it.code>127 && (it.isWhitespace() || it.code==0x85)})
        require(text.toByteArray().toString(Charsets.UTF_8)==text)
        val matcher=split.matcher(text)
        var count=0L
        var end=0
        while(matcher.find()) {
            check(matcher.start()==end)
            count+=piece(matcher.group().toByteArray(Charsets.UTF_8))
            end=matcher.end()
        }
        check(end==text.length)
        return count
    }
}
