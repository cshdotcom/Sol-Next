package ai.sol.next.canvas.orbit

/** Offsets only, so opening a long message does not duplicate its full contents. */
internal class LongTextPages(private val source:String) {
    private val offsets=buildList {
        add(0)
        var cursor=0
        while(cursor<source.length) {
            val start=cursor
            var lines=0
            while(cursor<source.length && cursor-start<1600 && lines<64) {
                if(source[cursor]=='\n')lines++
                cursor++
            }
            if(cursor<source.length && cursor>start && Character.isHighSurrogate(source[cursor-1]) &&
                Character.isLowSurrogate(source[cursor]))cursor++
            add(cursor)
        }
    }
    val count:Int get()=offsets.size-1
    fun page(index:Int):String=source.substring(offsets[index],offsets[index+1])
    companion object {
        const val PREVIEW_LIMIT=1200
        fun preview(text:String):String {
            if(text.length<=PREVIEW_LIMIT)return text
            var end=PREVIEW_LIMIT
            if(Character.isHighSurrogate(text[end-1]) && Character.isLowSurrogate(text[end]))end--
            return text.substring(0,end)
        }
    }
}
