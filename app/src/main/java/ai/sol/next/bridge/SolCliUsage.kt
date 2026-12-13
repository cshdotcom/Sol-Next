package ai.sol.next.bridge

import ai.sol.next.core.net.LiveUsage
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

    // A translated invocation may have several provider calls. Keep only numbers.
    // The CLI can turn absent fields into zero, or omit cache writes and the total.
    // Use one combined receipt in place of its echo, never in addition to it.
    internal data class Translated(
        val input: Long?, val output: Long?, val total: Long?, val read: Long?, val written: Long?,
    ) {
        operator fun plus(other: Translated): Translated {
            fun sum(a: Long?, b: Long?) =
                if (a != null && b != null && a <= Long.MAX_VALUE - b) a + b else null
            return Translated(sum(input, other.input), sum(output, other.output),
                sum(total, other.total), sum(read, other.read), sum(written, other.written))
        }

        fun json() = buildJsonObject {
            input?.let { put("input_tokens", it) }
            output?.let { put("output_tokens", it) }
            total?.let { put("total_tokens", it) }
            read?.let { put("cached_input_tokens", it) }
            written?.let { put("cache_creation_input_tokens", it) }
        }
    }

    private var translated: Translated? = null
    private var nativeResponse = false

    @Synchronized fun recordTranslation(value: Translated) {
        if (!closed && terminal == null && !nativeResponse) translated = translated?.plus(value) ?: value
    }

    // A mixed run needs the CLI's combined receipt, since the raw Responses stream
    // bypasses translation and the local subtotal would miss those requests.
    @Synchronized fun nativeResponseForwarded() {
        nativeResponse = true
        translated = null
    }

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
        val source = translated
        val usage = source?.json() ?: obj["usage"] as? JsonObject ?: return
        fun count(key: String) = (usage[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }
        val input = count("input_tokens")
        val outputTokens = count("output_tokens")
        val explicit = count("total_tokens") != null || count("prompt_tokens") != null ||
            count("completion_tokens") != null ||
            (count("prompt_cache_hit_tokens") != null && count("prompt_cache_miss_tokens") != null)
        // A bare CLI 0/0 is also the placeholder for a missing receipt. Preserve
        // explicit provider zeros, including zero output and a real zero cache read.
        if (!explicit && input == null && outputTokens == null) return
        if (!explicit && source == null && input == 0L && outputTokens == 0L) return
        observe(JsonObject(mapOf("usage" to usage)))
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
