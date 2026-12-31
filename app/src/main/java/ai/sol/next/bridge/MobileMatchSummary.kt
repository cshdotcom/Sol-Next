// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.OfflineBoardRequest
import kotlinx.serialization.json.*

/** Only the native verifier can finish a single authorized local task.
 * Never trust a model, screenshot, transcript or stale on-disk receipt as the result.
 */
internal class MobileMatchSummary {
    private data class Scope(val owner:String, val thread:String, val turn:String)
    private data class Ticket(val order:String, val callId:String, val result:Pair<Boolean,String>)
    private val closed = linkedMapOf<Scope,Ticket>()

    @Synchronized fun record(owner:String, thread:String, turn:String, order:String?,
                             callId:String?, result:Pair<Boolean,String>) {
        if (owner.isBlank() || thread.isBlank() || turn.isBlank() || order == null ||
            callId.isNullOrBlank() || callId.length > 256 || result.second.isBlank() ||
            result.second.length > 8192 || (OfflineBoardRequest.parse(order) == null && !MobileChoiceTools.localReceipt(order))) return
        closed.keys.removeAll { it.owner == owner && it.thread == thread && it.turn != turn }
        closed.putIfAbsent(Scope(owner,thread,turn), Ticket(order,callId,result))
        if (closed.size > 32) closed.remove(closed.keys.first())
    }

    /** The exact same continuation may be read twice after a lost downstream reply.
     * It must receive the same receipt without a new model call or device action. */
    @Synchronized fun receipt(request:JsonObject, owner:String, thread:String, turn:String,
                              order:String?): String? {
        val key = Scope(owner,thread,turn)
        val ticket = closed[key] ?: return null
        if (order != ticket.order) {
            closed.remove(key)
            return null
        }
        val last = (request["input"] as? JsonArray)?.lastOrNull() as? JsonObject ?: return null
        if (last["type"] != JsonPrimitive("function_call_output") ||
            last["call_id"] != JsonPrimitive(ticket.callId) || request["stream"] != JsonPrimitive(true)) return null
        if ("tool_choice" in request && request["tool_choice"] !in listOf(JsonPrimitive("auto"),JsonPrimitive("none"))) return null
        val format = (request["text"] as? JsonObject)?.get("format")
        if (format != null && (format as? JsonObject)?.get("type") != JsonPrimitive("text")) return null
        val (finished, detail) = ticket.result
        if (MobileChoiceTools.localReceipt(order)) return if (finished) detail else "手机任务已停止。$detail"
        return (if (finished) "本机回执 · 对局已结束" else "本机回执 · 对局未完成，已停止操作") + "\n\n" + detail
    }
}
