// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ModelServiceDenied
import ai.sol.next.auth.SolModelServiceClient
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal data class DotItem(val id:String, val text:String, val answer:String, val state:String, val createdMs:Long)
internal data class DotBoard(val name:String, val instructions:String, val tasks:List<DotItem>)
internal enum class DotStage { SYNC, THINK, SAVE }
internal class DotProblem(val code:String, val pendingSave:DotPendingSave?=null): IOException() {
    val unsaved get() = pendingSave?.answer
}

internal object DotProtocol {
    fun board(r:JsonObject): DotBoard {
        val items=r.getValue("tasks").jsonArray
        require(items.size<=20)
        val tasks=items.map {
            val item=it.jsonObject
            val id=item.getValue("id").jsonPrimitive.content
            require(UUID.fromString(id).toString()==id)
            val state=item.getValue("state").jsonPrimitive.content
            require(state in setOf("pending","answered","cancelled","done"))
            DotItem(id,item.getValue("text").jsonPrimitive.content,
                item.getValue("answer").jsonPrimitive.content,state,item.getValue("created_ms").jsonPrimitive.long)
        }
        require(tasks.map{it.id}.distinct().size==tasks.size)
        return DotBoard(r.getValue("name").jsonPrimitive.content,r.getValue("instructions").jsonPrimitive.content,tasks)
    }
    fun context(r:JsonObject):List<Pair<String,String>> {
        val memory=r.getValue("context").jsonArray
        require(memory.size<=6 && memory.size%2==0)
        return memory.chunked(2).map { pair ->
            fun entry(i:Int, role:String):String {
                val part=pair[i].jsonObject
                require(part["role"]==JsonPrimitive(role))
                return part.getValue("content").jsonPrimitive.content
            }
            entry(0,"user") to entry(1,"assistant")
        }
    }
    fun verify(r:JsonObject):JsonObject {
        if(r["ok"]!=JsonPrimitive(true)) throw DotProblem(
            (r["error"] as? JsonPrimitive)?.content?.takeIf {it in setOf("busy","missing","conflict","invalid","full")} ?: "offline"
        )
        return r
    }
}

/** Both IDs and credentials are supplied by the active login. Neither goes into a prompt. */
internal class MyDotClient(private val app: SolNextApp) {
    private val owner=app.auth.account.value
    val login get() = checkNotNull(owner)
    private val model=MyDotModel(app)
    private val chat=owner?.let { SolModelServiceClient(app,it) }
    private val recovery by lazy {
        DotReplyRecovery(app.noBackupFilesDir, "${login.uid}@${login.loggedInAtMs}", ::current)
    }
    fun current():Boolean = owner!=null && app.auth.account.value===owner && chat?.current()==true
    @Volatile private var displayedModel: String? = null
    fun modelLabel():String? {
        val label=if(current()) runCatching{model.label()}.getOrNull() else null
        displayedModel=label
        return label
    }
    private fun checkOwner(){ if(!current()) throw DotProblem("account") }
    private suspend fun command(op:String, vararg args:Pair<String,String>):JsonObject = withContext(Dispatchers.IO) {
        checkOwner()
        try {
            val reply=checkNotNull(chat).dot(buildJsonObject {
                put("op",op)
                for((key,value) in args) put(key,value)
            })
            checkOwner()
            DotProtocol.verify(reply)
        } catch(e:CancellationException){throw e}
        catch(e:DotProblem){throw e}
        catch(_:ModelServiceDenied){throw DotProblem("account")}
        catch(_:Exception){checkOwner();throw DotProblem(if(op=="state")"offline" else "uncertain")}
    }
    suspend fun load()=DotProtocol.board(command("state"))
    suspend fun open(): DotBoard {
        checkOwner()
        app.dotReplyWork.recover(login, recovery)?.let { throw DotProblem("unsaved", it) }
        return load()
    }
    suspend fun discard(pending: DotPendingSave) = recovery.remove(pending)
    suspend fun profile(name:String,instructions:String)=DotProtocol.board(
        command("profile","name" to name.trim(),"instructions" to instructions.trim()))
    suspend fun update(id:String,operation:String):DotBoard {
        if(operation !in setOf("done","cancel","forget")) throw DotProblem("invalid")
        return DotProtocol.board(command(operation,"id" to id))
    }
    private suspend fun saveAnswer(pending:DotPendingSave, board:DotBoard):DotBoard {
        recovery.checkCurrent(pending)
        val result = pending.save(board) { id, answer ->
            checkOwner()
            DotProtocol.board(command("finish","id" to id,"answer" to answer))
        }
        checkOwner()
        recovery.remove(pending)
        return result
    }
    suspend fun retrySave(pending:DotPendingSave):DotBoard {
        // Query before writing. A lost response might mean the server has already saved it.
        recovery.checkCurrent(pending)
        val board = load()
        recovery.retain(pending)
        return saveAnswer(pending, board)
    }

    suspend fun ask(text:String,onProgress:(DotStage)->Unit):DotBoard {
        checkOwner()
        val route=displayedModel?:throw DotProblem("model")
        val prompt=text.trim()
        if(prompt.isEmpty() || prompt.length>4000) throw DotProblem("invalid")
        recovery.restore()?.let { throw DotProblem("unsaved", it) }
        val id=UUID.randomUUID().toString()
        val keepAliveToken = "dot-reply:$id"
        ai.sol.next.bg.SolBgTaskService.start(app, keepAliveToken,
            "智能伙伴正在回复", "正在生成并同步回复，切换应用或熄屏后继续")
        try {
            onProgress(DotStage.SYNC)
            val response=command("begin","id" to id,"text" to prompt)
            val board=DotProtocol.board(response)
            val pending=board.tasks.singleOrNull {it.id==id}
            if(response["fresh"]!=JsonPrimitive(true) || pending?.state!="pending" || pending.text!=prompt)
                throw DotProblem("conflict")
            checkOwner()
            onProgress(DotStage.THINK)
            val answer=try {
                withContext(Dispatchers.IO) {
                    checkOwner()
                    val preferences = "Preferred assistant name: "+board.name+"\n"+board.instructions
                    model.answer(route,preferences,DotProtocol.context(response),prompt).also { require(it.isNotBlank()) }
                }
            } catch(e:CancellationException){throw e}
            catch(_:Exception){checkOwner();throw DotProblem("model")}
            currentCoroutineContext().ensureActive()
            checkOwner()
            onProgress(DotStage.SAVE)
            val receipt = recovery.receipt(pending, answer)
            try {
                // Keep the original answer across process death, even if finish succeeds
                // remotely but the phone never receives the acknowledgement.
                recovery.retain(receipt)
                return saveAnswer(receipt, board)
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                checkOwner()
                if(e is DotProblem && e.code == "account")throw e
                if(e is DotProblem && e.code == "recovery")throw DotProblem("recovery", receipt)
                throw DotProblem("unsaved", receipt)
            }
        } finally {
            ai.sol.next.bg.SolBgTaskService.stop(app, keepAliveToken)
        }
    }
}
