package ai.sol.next.superapp

/** The owning hub serializes access. No growing String copies are made between screen frames. */
internal class CodexStreamBuffer(private val window:Int=40000) {
    enum class Update { FIRST, SCHEDULE, MERGED }
    private val pending=StringBuilder()
    private var scheduled=false
    private var closed=false
    fun append(chunk:String):Update {
        if(closed || chunk.isEmpty())return Update.MERGED
        val first=pending.isEmpty()
        if(chunk.length>window)pending.setLength(0)
        pending.append(chunk, (chunk.length-window).coerceAtLeast(0),chunk.length)
        if(pending.length>window+4096)pending.delete(0,pending.length-window)
        if(first)return Update.FIRST
        if(scheduled)return Update.MERGED
        scheduled=true
        return Update.SCHEDULE
    }
    fun frame():String? {
        if(closed)return null
        scheduled=false
        var start=(pending.length-window).coerceAtLeast(0)
        if(start<pending.length && pending[start].isLowSurrogate())start++
        return pending.substring(start)
    }
    fun finish():String?=frame().also {closed=true;pending.setLength(0)}
}
