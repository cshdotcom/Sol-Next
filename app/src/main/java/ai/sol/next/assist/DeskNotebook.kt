package ai.sol.next.assist

import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable internal data class DeskNote(val id:String, val title:String, val body:String, val updated:Long)

/** Atomic, account-bound local notes. Read failures never turn into an empty writable notebook. */
internal class DeskNotebook(root:File, uid:String?) {
    @Serializable private data class Book(val owner:String, val notes:List<DeskNote>)
    private val owner = MessageDigest.getInstance("SHA-256")
        .digest((uid?.takeIf { it.isNotBlank() }?.let { "account/$it" } ?: "guest").toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val file = File(root,"assistant-notes/v1-$owner.enc")
    private val cipher = SolLocalCipher("sol_assistant_notes_v1")
    private companion object {
        val lock = Any()
        const val MAX_BYTES = 6*1024*1024
    }

    fun load():List<DeskNote> = synchronized(lock) {
        if (!file.exists()) return@synchronized emptyList()
        check(file.isFile && file.length() in 1L..MAX_BYTES.toLong())
        val data = cipher.decrypt(file.readBytes()).decodeToString(throwOnInvalidSequence=true)
        val book = Json.decodeFromString<Book>(data)
        check(book.owner==owner && book.notes.map { it.id }.distinct().size==book.notes.size)
        book.notes
    }

    /** Null body means explicit deletion. Revision check is per note, so editing a different note is safe. */
    fun update(base:DeskNote?, title:String, body:String?, current:()->Boolean):List<DeskNote> = synchronized(lock) {
        check(current())
        val all = load()
        if (base!=null) check(all.firstOrNull { it.id==base.id }==base)
        val rest = all.filterNot { it.id==base?.id }
        val next = if (body==null) {
            require(base!=null)
            rest
        } else {
            require(body.isNotBlank() && body.length<=100_000)
            val caption = title.trim().ifBlank { body.trim().lineSequence().first() }.take(100)
            val at = maxOf(System.currentTimeMillis(),(base?.updated ?: 0L)+1)
            listOf(DeskNote(base?.id ?: UUID.randomUUID().toString(),caption,body,at)) + rest
        }
        val bytes = Json.encodeToString(Book(owner,next)).encodeToByteArray()
        check(bytes.size <= MAX_BYTES-64)
        val encrypted = cipher.encrypt(bytes)
        check(current())
        SolLocalCipher.writeBytesAtomically(file,encrypted)
        next
    }
}
