package ai.sol.next.canvas.orbit

import android.content.Context
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Sidebar metadata only. Conversation content, history identifiers and deletion remain in the conversation store. */
internal class SolDrawerOrganization(context:Context,private val owner:String,private val current:()->String) {
    @Serializable data class State(val pinned:Set<String> = emptySet(),val projects:Map<String,String> = emptyMap(),val membership:Map<String,String> = emptyMap())
    private val key=MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString(""){"%02x".format(it)}
    private val file=File(context.noBackupFilesDir,"drawer-projects/$key.bin")
    private val cipher=SolLocalCipher("sol_drawer_projects_v1")
    private val mutex=Mutex()
    private val mutable=MutableStateFlow(State())
    val state=mutable.asStateFlow()
    private val loaded=MutableStateFlow(false)
    val ready=loaded.asStateFlow()
    private val failure=MutableStateFlow(false)
    val failed=failure.asStateFlow()
    suspend fun load()=withContext(Dispatchers.IO) { mutex.withLock {
        if(current()!=owner)return@withLock
        try {
            val next=if(file.isFile)Json.decodeFromString<State>(cipher.decrypt(file.readBytes()).decodeToString()) else State()
            if(current()==owner){mutable.value=next;loaded.value=true;failure.value=false}
        } catch(_:Exception) { failure.value=true }
    } }
    suspend fun update(change:(State)->State)=withContext(Dispatchers.IO) { mutex.withLock {
        if(!loaded.value || current()!=owner)return@withLock
        val next=change(mutable.value)
        try {
            SolLocalCipher.writeBytesAtomically(file,cipher.encrypt(Json.encodeToString(next).encodeToByteArray()))
            if(current()==owner){mutable.value=next;failure.value=false}
        } catch(_:Exception) { failure.value=true }
    } }
}
