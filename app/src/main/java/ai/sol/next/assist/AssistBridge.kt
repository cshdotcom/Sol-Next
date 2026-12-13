package ai.sol.next.assist

/** Single-use, short-lived transfer between tools. No system clipboard or disk. */
internal object AssistBridge {
    private var owner:Pair<String?,String>?=null
    private var draft:String?=null
    private var expires=0L
    @Synchronized fun attach(user:String?,thread:String) {
        val key=user to thread
        if(owner!=key){ clear();owner=key }
    }
    @Synchronized fun put(text:String) {
        draft=text.take(100_000)
        expires=android.os.SystemClock.elapsedRealtime()+120_000L
    }
    @Synchronized fun take():String? {
        val value=draft?.takeIf{android.os.SystemClock.elapsedRealtime()<=expires}
        clear()
        return value
    }
    @Synchronized fun clear() {draft=null;expires=0L}
}
