package ai.sol.next.bridge

import ai.sol.next.core.net.LiveUsage
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext

/** One native CLI invocation owns one final usage report, even if it invokes many tools.
 * The read-only Codex planner already uses the metered mesh and must not use this adapter. */
internal class SolCliUsage(
    private val observe: (JsonObject) -> Unit,
    private val output: (String) -> Unit,
    private val finish: (Boolean) -> Unit,
) {
    private var terminal: Boolean? = null
    private var closed = false
    private var threadId = ""
    private var turnId = ""
    private data class ItemKey(val thread:String,val turn:String,val agent:String,val item:String)
    private val completedItems=HashSet<ItemKey>()

    @Synchronized fun event(obj: JsonObject) {
        if (closed || terminal != null) return
        when ((obj["type"] as? JsonPrimitive)?.content) {
            "thread.started" -> {
                threadId=(obj["thread_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                return
            }
            "turn.started" -> {
                turnId=(obj["turn_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                return
            }
            "turn.completed" -> terminal = true
            "turn.failed" -> terminal = false
            "item.completed" -> {
                val item = obj["item"] as? JsonObject ?: return
                if ((item["type"] as? JsonPrimitive)?.content == "agent_message") {
                    val text=(item["text"] as? JsonPrimitive)?.contentOrNull?.takeIf {it.isNotBlank()} ?: return
                    val id=(item["id"] as? JsonPrimitive)?.contentOrNull?.takeIf {it.isNotBlank()}
                    if(id!=null) {
                        fun field(name:String,fallback:String="")=(obj[name] as? JsonPrimitive)?.contentOrNull
                            ?: (item[name] as? JsonPrimitive)?.contentOrNull ?: fallback
                        val key=ItemKey(field("thread_id",threadId),field("turn_id",turnId),field("agent_id"),id)
                        if(!completedItems.add(key))return
                    }
                    // Identical text without an item identity may be two genuine messages.
                    output(text)
                }
                return
            }
            else -> return
        }
        val usage = obj["usage"] as? JsonObject ?: return
        // Translation adapters sometimes emit a synthetic zero pair when the provider
        // supplied no usage. Never turn that into a measured zero or cache miss.
        if (listOf("input_tokens","output_tokens").any {
                ((usage[it] as? JsonPrimitive)?.longOrNull ?: 0L) > 0L
            }) observe(JsonObject(mapOf("usage" to usage)))
    }

    @Synchronized fun close(ok: Boolean) {
        if (closed) return
        closed = true
        finish(ok && terminal == true)
    }

    companion object {
        suspend fun begin(): SolCliUsage? {
            val request = if (LiveUsage.capture() === EmptyCoroutineContext) {
                withContext(LiveUsage.scope("cli_${UUID.randomUUID()}")) { LiveUsage.begin() }
            } else LiveUsage.begin()
            request ?: return null
            return SolCliUsage({ request.observe(it) }, { request.output(it) }, { request.finish(it) })
        }
    }
}
