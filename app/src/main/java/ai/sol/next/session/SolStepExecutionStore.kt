package ai.sol.next.session

import ai.sol.next.SolNextApp
import ai.sol.next.core.graph.*
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Explicit API for opt-in step execution. Each store is bound to its originating account and conversation. */
class SolStepExecutionStore(private val app:SolNextApp) {
    private val owner=scope()
    private val cipher=SolLocalCipher("sol_step_execution_v1")
    companion object {
        private val mutex=Mutex()
        private val runners=mutableMapOf<String,StepExecution>()
    }
    private val json=Json { ignoreUnknownKeys=true;encodeDefaults=true }
    private fun scope()=app.auth.account.value?.uid.orEmpty()+"/"+app.conversations.activeThread().id
    private fun key(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString(""){"%02x".format(it)}
    private fun path(id:String,type:String)=File(app.noBackupFilesDir,"step-execution/${key(owner)}/$type-${key(id)}.bin")
    private fun checkOwner()=check(owner==scope()){ "账号或会话已变化，请重新打开任务" }
    suspend fun open(id:String,goal:String,steps:List<StepDefinition>):StepExecution = mutex.withLock {
        checkOwner()
        val runnerKey=key(owner)+"/"+id
        runners[runnerKey]?.let {
            require(it.progress.value.goal==goal && it.progress.value.steps.map { row->row.definition }==steps) { "任务标识对应不同计划" }
            return it
        }
        val file=path(id,"run")
        val initial=withContext(Dispatchers.IO) {
            if(file.isFile) json.decodeFromString<StepExecutionState>(cipher.decrypt(file.readBytes()).decodeToString())
            else StepExecution.create(id,owner,goal,steps)
        }
        require(initial.id==id && initial.owner==owner && initial.goal==goal && initial.steps.map { it.definition }==steps) { "任务标识对应不同计划" }
        StepExecution.open(initial,persist={ state -> withContext(Dispatchers.IO) {
            checkOwner()
            val sanitized=state.copy(steps=state.steps.map { row ->row.copy(
                message=SolPrivacyRedactor.redact(row.message),
                evidence=row.evidence?.let { it.copy(summary=SolPrivacyRedactor.redact(it.summary)) }) })
            SolLocalCipher.writeBytesAtomically(file,cipher.encrypt(json.encodeToString(sanitized).encodeToByteArray()))
        } },currentOwner={scope()}).also { runners[runnerKey]=it }
    }
    suspend fun saveSkill(skill:TaughtSkill)=withContext(Dispatchers.IO) {
        checkOwner();require(skill.owner==owner)
        SolLocalCipher.writeBytesAtomically(path(skill.id,"skill"),cipher.encrypt(json.encodeToString(skill).encodeToByteArray()))
    }
    suspend fun loadSkill(id:String):TaughtSkill?=withContext(Dispatchers.IO) {
        checkOwner();val file=path(id,"skill")
        if(!file.isFile)null else json.decodeFromString<TaughtSkill>(cipher.decrypt(file.readBytes()).decodeToString()).also {
            require(it.owner==owner && it.id==id)
        }
    }
    data class Library(val runs:List<StepExecutionState>,val skills:List<TaughtSkill>,val errors:List<String>)
    suspend fun library():Library=withContext(Dispatchers.IO) {
        checkOwner()
        val directory=path("index","run").parentFile
        val runs=mutableListOf<StepExecutionState>();val skills=mutableListOf<TaughtSkill>();val errors=mutableListOf<String>()
        directory?.listFiles()?.filter { it.extension=="bin" }?.sortedByDescending { it.lastModified() }?.forEach { file ->
            try {
                val raw=cipher.decrypt(file.readBytes()).decodeToString()
                if(file.name.startsWith("run-")) json.decodeFromString<StepExecutionState>(raw).also { require(it.owner==owner);runs+=it }
                if(file.name.startsWith("skill-")) json.decodeFromString<TaughtSkill>(raw).also { require(it.owner==owner);skills+=it }
            } catch(error:Exception) { errors+="${file.name.take(18)} · ${error.javaClass.simpleName}" }
        }
        Library(runs,skills,errors)
    }
    fun ownerScope():String=owner
}
