package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Explicit preference commands are handled entirely on the device. */
object AssistantPreferences {
    data class Fact(val id:String,val text:String,val category:String="偏好")
    data class Activity(val id:String,val title:String,val state:String,val at:Long)
    internal interface Store {
        val locked:Boolean
        fun facts():List<Fact>
        fun add(text:String):Fact
        fun remove(id:String):Boolean
        fun persisted():List<Fact>
    }
    private val save=Regex("""^记住我的偏好\s*[：:]\s*([\s\S]*)$""")
    private val forget=Regex("""^忘记偏好\s*[：:]\s*([\s\S]*)$""")
    private val secret=Regex("""密码|口令|验证码|私钥|密钥|银行卡|身份证|\b(?:password|passcode|otp|token|secret|cvv|api[_ -]?key)\b""",RegexOption.IGNORE_CASE)
    private val recent=setOf("助理最近做过什么","你最近做过什么","最近执行记录","查看助理执行记录")
    private fun command(text:String):String {
        val clean=text.trim()
        return if(save.matches(clean) || forget.matches(clean)) clean else clean.trimEnd('？','?','。')
    }
    fun matches(text:String):Boolean {
        val s=command(text)
        return AssistantMemory.matches(text) || s=="查看我的偏好" || s in recent || save.matches(s) || forget.matches(s)
    }
    private fun allowed(text:String)=!ai.sol.next.i18n.SolProductLocalizer.containsSensitiveTerm(text) && !secret.containsMatchIn(text) && SolPrivacyRedactor.redactStrict(text)==text

    suspend fun reply(app:SolNextApp,text:String):String? {
        if(AssistantMemory.matches(text)) return AssistantMemory.reply(app,text)
        if(!matches(text)) return null
        return withContext(Dispatchers.IO) {
            if(command(text) in recent) {
                val records=mutableListOf<Activity>()
                app.routineStore.routines.value.filter { it.lastSuccessMs>0 }.forEach {
                    records+=Activity("routine/"+it.id,it.title,"done",it.lastSuccessMs)
                }
                app.parallelTasks.tasks.value.filter { it.finishedAtMs>0 }.forEach {
                    records+=Activity("parallel/"+it.id,it.title,it.status.name.lowercase(),it.finishedAtMs)
                }
                val memory=app.vscreenPool.teamMemory
                val owner=memory.scopeId(app.conversations.activeThread().id)
                memory.entries.value.filter { it.thread==owner && it.state!="running" }.forEach {
                    records+=Activity("team/"+it.batch+"/"+it.worker,it.goal,it.state,it.at)
                }
                history(records,ZoneId.systemDefault())
            } else {
                val twin=app.personalTwin
                val port=object:Store {
                    override val locked get()=twin.encryptedFactsStore.loadFailed || twin.twinStoreLoadFailed
                    override fun facts()=twin.encryptedFactsStore.facts.value.map { Fact(it.id,it.fact,it.category) }
                    override fun add(text:String):Fact {
                        val saved=twin.addFact(text,"偏好")
                        return Fact(saved.id,saved.fact,saved.category)
                    }
                    override fun remove(id:String):Boolean {
                        // Delete this ID in both stores. The broader runtime delete also removes text aliases.
                        val removed=twin.agent.deleteFact(id)
                        val encryptedRemoved=twin.encryptedFactsStore.deleteFact(id)
                        return removed || encryptedRemoved
                    }
                    override fun persisted():List<Fact> {
                        val disk=SolPersonalFactsStore(app)
                        check(!disk.loadFailed)
                        return disk.facts.value.map { Fact(it.id,it.fact,it.category) }
                    }
                }
                execute(text,port)
            }
        }
    }

    internal fun execute(text:String,store:Store):String? {
        val s=command(text)
        if(!matches(s) || s in recent) return null
        if(store.locked) return "个人偏好加密库暂时无法解锁，本次没有修改。"
        val facts=store.facts().filter { it.category=="偏好" }
        if(s=="查看我的偏好") {
            val visible=facts.filter { allowed(it.text) && allowed(it.id) }
            return buildString {
                appendLine("本机保存的偏好")
                if(visible.isEmpty()) appendLine("当前没有可显示的偏好。")
                visible.forEach { appendLine("• [${it.id}] ${it.text.replace('\n',' ')}") }
                if(visible.size<facts.size) appendLine("包含敏感信息的条目已隐藏。")
                append("可用“忘记偏好：条目编号”删除指定一条。这些偏好会参与既有助理个性化上下文。")
            }
        }
        save.matchEntire(s)?.let {
            val value=it.groupValues[1].trim()
            if(value.isEmpty()) return "请在“记住我的偏好：”后填写具体偏好。"
            if(value.length>240) return "单条偏好最多 240 个字符，本次没有保存，请分成更具体的条目。"
            if(!allowed(value)) return "这条内容包含敏感信息，本次没有保存。请只填写一般生活或工作偏好。"
            if(store.facts().size>=120 && facts.none { f -> f.text.equals(value,true) })
                return "本机偏好库已达到容量，请先按编号删除不需要的条目，再保存新偏好。"
            return try {
                val saved=store.add(value)
                if(store.persisted().none { f -> f.id==saved.id && f.text==saved.text })
                    "本次偏好尚未确认写入加密存储，请稍后重试。"
                else "已在本机保存偏好 [${saved.id}] ${saved.text}\n本次没有调用模型。该偏好会参与既有助理个性化上下文。修改时可先用“忘记偏好：${saved.id}”删除此条，再保存新内容。"
            } catch(_:Exception) { "本次偏好尚未确认保存，请稍后重试。" }
        }
        forget.matchEntire(s)?.let {
            val selector=it.groupValues[1].trim().removePrefix("[").removeSuffix("]")
            if(selector.isEmpty()) return "请填写要删除的偏好编号或完整原文。可以先说“查看我的偏好”。"
            val candidates=facts.filter { f -> f.id==selector || f.text==selector }
            if(candidates.size!=1) return "没有找到唯一匹配的偏好，本次没有删除。请使用“查看我的偏好”中的编号或完整原文。"
            val target=candidates.single()
            return try {
                if(store.remove(target.id) && store.persisted().none { f -> f.id==target.id })
                    "已删除指定偏好 [${target.id}]。其他条目保持原样。"
                else "本次删除尚未确认写入加密存储，请稍后检查。"
            } catch(_:Exception) { "本次删除尚未确认完成，请稍后检查。" }
        }
        return null
    }

    internal fun history(records:List<Activity>,zone:ZoneId):String {
        val fmt=DateTimeFormatter.ofPattern("MM-dd HH:mm")
        val safe=records.filter { it.at>0 && allowed(it.title) }.distinctBy { it.id }
            .sortedByDescending { it.at }.take(20)
        return buildString {
            appendLine("本机最近 20 条助理执行记录（$zone）")
            if(safe.isEmpty()) appendLine("当前没有可显示的已结束执行记录。")
            safe.forEach {
                val state=when(it.state) { "done"->"已完成"; "error"->"执行中断"
                    "cancelled","stopped"->"已停止"; "interrupted"->"重启后待恢复"; else->"结果待核验" }
                appendLine("• ${fmt.format(Instant.ofEpochMilli(it.at).atZone(zone))} · ${it.title.replace('\n',' ')} · $state")
            }
            append("来源为本机计划、并发任务与当前会话团队记录，仅展示任务名称和状态。")
        }
    }
}
