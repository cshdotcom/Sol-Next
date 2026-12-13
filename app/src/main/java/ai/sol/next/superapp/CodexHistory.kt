package ai.sol.next.superapp

import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A branch reuses its ancestors; selecting a turn never removes the original continuation. */
internal class CodexHistory(root:File,uid:String?,thread:String) {
    @Serializable data class Record(val id:String,val parent:String,val goal:String,val answer:String,
        val plan:Boolean,val at:Long)
    @Serializable data class Book(val scope:String,val revision:Long=0,val head:String="",val entries:List<Record> = emptyList()) {
        fun path():List<Record> {
            val index=entries.associateBy {it.id}
            val result=mutableListOf<Record>()
            var cursor=head
            while(cursor.isNotEmpty()) {
                check(result.size<entries.size)
                val row=checkNotNull(index[cursor])
                result+=row
                cursor=row.parent
            }
            return result.asReversed()
        }
        fun branch(id:String):Book {
            require(id.isEmpty() || entries.any {it.id==id})
            return copy(revision=revision+1,head=id)
        }
        fun append(goal:String,answer:String,plan:Boolean,id:String=UUID.randomUUID().toString()):Book {
            require(goal.isNotBlank() && goal.length<=14000 && answer.isNotBlank() && answer.length<=200000)
            require(id.isNotBlank() && entries.none { it.id == id })
            val row=Record(id,head,goal,answer,plan,System.currentTimeMillis())
            return copy(revision=revision+1,head=row.id,entries=entries+row)
        }
        fun validate(expected:String) {
            check(scope==expected && revision>=0 && entries.size<=MAX_TURNS)
            val ids=mutableSetOf<String>()
            for(row in entries) {
                check(row.id.isNotEmpty() && (row.parent.isEmpty() || row.parent in ids) && ids.add(row.id))
                check(row.goal.length in 1..14000 && row.answer.length in 1..200000)
            }
            check(head.isEmpty() || head in ids)
        }
    }
    companion object {
        private const val MAX_TURNS=1024
        private const val MAX_BYTES=8*1024*1024
        private val lock=Any()
        private fun digest(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString(""){"%02x".format(it)}
    }
    private val scope=digest((if(uid.isNullOrBlank())"guest" else "account/"+digest(uid))+"/"+digest(thread))
    private val cipher=SolLocalCipher("sol_codex_history_v1")
    private val file=File(root,"codex-history-v1/$scope.enc")
    fun load():Book=synchronized(lock) {
        if(!file.exists())return@synchronized Book(scope)
        check(file.isFile && file.length() in 1L..MAX_BYTES.toLong())
        val plain=cipher.decrypt(file.readBytes()).decodeToString(throwOnInvalidSequence=true)
        Json.decodeFromString<Book>(plain).also {it.validate(scope)}
    }

    /** Reject stale writers and unreadable vaults instead of overwriting another active view. */
    fun commit(base:Book,next:Book,current:()->Boolean):Book=synchronized(lock) {
        check(current() && base.scope==scope && next.revision==base.revision+1)
        next.validate(scope)
        check(next.entries.size in base.entries.size..base.entries.size+1 &&
            next.entries.subList(0,base.entries.size)==base.entries)
        check(load()==base)
        val plain=Json.encodeToString(next).encodeToByteArray()
        check(plain.size<=MAX_BYTES-64)
        val bytes=cipher.encrypt(plain)
        check(current())
        SolLocalCipher.writeBytesAtomically(file,bytes)
        next
    }
}

/** Pending inputs exist only in this live view. A process restart must never replay them. */
data class CodexQueuedInput(val text:String,val plan:Boolean,val id:String=UUID.randomUUID().toString())

internal object CodexInputQueue {
    const val LIMIT=8
    fun add(waiting:List<CodexQueuedInput>,value:CodexQueuedInput):List<CodexQueuedInput>? =
        if(waiting.size>=LIMIT || value.text.isBlank() || value.text.length>14000) null else waiting+value
    fun withdraw(waiting:List<CodexQueuedInput>,id:String)=waiting.filterNot {it.id==id}
    fun next(waiting:List<CodexQueuedInput>,busy:Boolean,held:Boolean)=
        if(busy || held)null else waiting.firstOrNull()
}
