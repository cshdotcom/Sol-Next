package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.personal.SolLocalCipher
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Persistent, account-bound handoffs. Transport acceptance is never task success. */
internal class DesktopHandoffJournal(private val app: SolNextApp) {
    private val owner = app.auth.account.value?.uid.orEmpty().also { require(it.isNotBlank()) }
    private val key = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }
    private val dir = File(app.noBackupFilesDir, "desktop_handoffs/$key")
    private val cipher = SolLocalCipher("sol_desktop_handoffs_v1")
    private fun checkOwner() { check(app.auth.account.value?.uid == owner) }
    private fun file(id: String): File { require(id.matches(Regex("handoff_[a-f0-9-]{36}"))); return File(dir,"$id.enc") }
    private fun read(id:String):JSONObject = JSONObject(String(cipher.decrypt(file(id).readBytes())))
    private fun write(o:JSONObject) { checkOwner(); SolLocalCipher.writeBytesAtomically(file(o.getString("id")),cipher.encrypt(o.toString().toByteArray())) }
    fun list():List<JSONObject> = synchronized(lock) {
        checkOwner();dir.listFiles()?.filter { it.extension=="enc" }?.mapNotNull { runCatching { read(it.nameWithoutExtension) }.getOrNull() }
            ?.sortedByDescending { it.optLong("createdAt") }?.take(30).orEmpty()
    }
    fun create(machine:String,name:String,workspace:String,cli:String,text:String,source:String):String = synchronized(lock) {
        checkOwner();val id="handoff_"+UUID.randomUUID()
        write(JSONObject().put("id",id).put("machine",machine).put("device",name).put("workspace",workspace)
            .put("cli",cli).put("task",SolPrivacyRedactor.redactStrict(text)).put("source",source)
            .put("createdAt",System.currentTimeMillis()).put("status","prepared"))
        id
    }
    fun claim(id:String,machine:String,workspace:String,cli:String,text:String):Boolean = synchronized(lock) {
        checkOwner();val o=read(id)
        if(o.optString("status")!="prepared" || o.optString("machine")!=machine || o.optString("workspace")!=workspace ||
            o.optString("cli")!=cli || o.optString("task")!=SolPrivacyRedactor.redactStrict(text)) return@synchronized false
        write(o.put("status","attempted"));true
    }
    fun mark(id:String,status:String) = synchronized(lock) {
        checkOwner();val o=read(id)
        if(o.optString("status") !in setOf("succeeded","failed","unverified_receipt","withdrawn")) write(o.put("status",status))
    }
    fun receipt(id:String,machine:String,ok:Boolean,exit:Int?,stdout:String,stderr:String,truncated:Boolean) = synchronized(lock) {
        checkOwner();if(!file(id).isFile)return@synchronized
        val o=read(id);if(o.optString("machine")!=machine || o.optString("status") !in setOf("attempted","awaiting_receipt","delivery_unknown"))return@synchronized
        write(o.put("status",handoffReceiptStatus(ok,exit)).put("exitCode",exit ?: JSONObject.NULL)
            .put("receivedAt",System.currentTimeMillis()).put("truncated",truncated)
            .put("output",SolPrivacyRedactor.redactStrict((stdout+"\n"+stderr).take(32000))))
    }
    fun export(id:String):String = synchronized(lock) {
        checkOwner();val o=read(id)
        val text="Sol Next desktop handoff\n"+o.toString(2)+"\n\nStatus is based on an authenticated reply with matching request and device IDs. A successful exit does not verify the intended changes. No receipt means unverified.\n"
        app.fileAssistant.saveBytes("docs","Desktop_handoff","txt",SolPrivacyRedactor.redactStrict(text).toByteArray(),"text/plain",caption="Desktop handoff $id · ${o.optString("source")}",autoSaveToGallery=false).name
    }
    companion object { private val lock=Any() }
}

internal fun handoffReceiptStatus(ok:Boolean,exitCode:Int?):String = when {
    !ok || (exitCode!=null && exitCode!=0) -> "failed"
    exitCode==0 -> "succeeded"
    else -> "unverified_receipt"
}
