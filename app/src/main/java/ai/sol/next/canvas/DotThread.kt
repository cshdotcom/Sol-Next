// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.personal.DotAlert
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId

internal enum class DotPane { ACTIVITY, SCHEDULED, CUSTOMIZE }
internal enum class DotFilter { ALL, OPEN, DONE }
internal data class DotEvent(val id:String, val ms:Long, val item:DotItem?=null, val alert:DotAlert?=null) {
    fun day(zone: ZoneId) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
}
internal object DotThread {
    // Source order is newest first. Sorting is stable for events created in the same millisecond.
    fun events(tasks:List<DotItem>,alerts:List<DotAlert>):List<DotEvent> =
        (tasks.map { DotEvent("item/"+it.id,it.createdMs,item=it) } +
            alerts.map { DotEvent("alert/"+it.id,it.createdMs,alert=it) }).sortedByDescending { it.ms }

    fun filter(tasks:List<DotItem>, query:String, filter:DotFilter, scheduled:Set<String>?):List<DotItem> {
        val words=query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return tasks.filter { t ->
            val open=t.state=="answered" || t.state=="pending"
            val eligible=if (scheduled!=null) open && t.id in scheduled else when(filter) {
                DotFilter.ALL -> true
                DotFilter.OPEN -> open
                DotFilter.DONE -> !open
            }
            eligible && words.all { t.text.contains(it,true) || t.answer.contains(it,true) }
        }.sortedByDescending { it.createdMs }
    }

    // Quoted turns stay visible in the editor and are only submitted as part of an explicit send.
    fun quote(item:DotItem):String {
        val body=item.answer.ifBlank { item.text }.trim()
        val end=body.offsetByCodePoints(0, minOf(380, body.codePointCount(0,body.length)))
        return (body.substring(0,end)+(if (end<body.length) "…" else ""))
            .lineSequence().joinToString("\n") { "> $it" }
    }
    fun append(draft:String,addition:String) =
        if (draft.isBlank()) addition.trim() else draft.trimEnd()+"\n\n"+addition.trim()

    fun text(bytes:ByteArray):String {
        require(bytes.size in 1..16_384)
        val value=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            .removePrefix("\uFEFF").replace("\r\n","\n").trim()
        require(value.isNotBlank() && value.none { it.isISOControl() && it !in "\r\n\t" })
        return value
    }
    fun restore(sent:String,now:String):String = if (now.isBlank()) sent else append(sent,now)
}
