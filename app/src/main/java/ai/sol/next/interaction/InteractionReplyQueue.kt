package ai.sol.next.interaction

import kotlinx.coroutines.CompletableDeferred

/** Each caller owns one wait. Presentation order cannot supersede another caller's answer. */
internal class InteractionReplyQueue<P, R> {
    class Entry<P, R>(val id:String, val owner:String, val prompt:P) {
        val visible = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<R>()
    }
    private val requests = LinkedHashMap<String, Entry<P, R>>()
    @Synchronized fun enqueue(id:String, owner:String, prompt:P):Entry<P, R> {
        require(id !in requests)
        return Entry<P, R>(id,owner,prompt).also {
            requests[id]=it
            requests.values.firstOrNull()?.visible?.complete(Unit)
        }
    }
    @Synchronized fun head():Entry<P, R>? = requests.values.firstOrNull()
    @Synchronized fun entries():List<Entry<P, R>> = requests.values.toList()
    @Synchronized fun find(id:String?):Entry<P, R>? = if(id.isNullOrBlank()) head() else requests[id]
    @Synchronized fun remove(id:String):Entry<P, R>? = requests.remove(id).also {
        requests.values.firstOrNull()?.visible?.complete(Unit)
    }
    @Synchronized fun complete(id:String, answer:R):Boolean {
        val entry=remove(id) ?: return false
        entry.visible.complete(Unit)
        return entry.reply.complete(answer)
    }
}
