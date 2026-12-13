package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Account-owned local memory and reminders. Expired content is removed before it can be returned. */
object AssistantMemory {
    @Serializable data class Entry(val id:String,val text:String,val scope:String="通用",val kind:String="memory",
        val createdAt:Long,val expiresAt:Long=0,val dueAt:Long=0,val done:Boolean=false,val revision:Int=1,val notifiedAt:Long=0,val noticeDigest:String="",val cancelled:Boolean=false)
    @Serializable private data class Envelope(val owner:String,val entries:List<Entry>)
    internal class Store(private val file:File,private val owner:String,alias:String="sol_scoped_assistant_v1") {
        private val cipher=SolLocalCipher(alias)
        private val lock=locks.computeIfAbsent(file.absolutePath) { Any() }
        private fun read():List<Entry> {
            if(!file.exists()) return emptyList()
            val env=Json.decodeFromString<Envelope>(cipher.decrypt(file.readBytes()).decodeToString())
            check(env.owner==owner) { "Account mismatch" }
            return env.entries
        }
        private fun write(items:List<Entry>) {
            SolLocalCipher.writeBytesAtomically(file,cipher.encrypt(Json.encodeToString(Envelope(owner,items)).encodeToByteArray()))
        }
        fun list(now:Long):List<Entry> = synchronized(lock) {
            val all=read();val alive=all.filter { it.kind!="memory" || it.expiresAt==0L || it.expiresAt>now }
            if(alive.size!=all.size) write(alive)
            alive
        }
        fun add(text:String,scope:String,kind:String,now:Long,expiresAt:Long=0,dueAt:Long=0):Entry = synchronized(lock) {
            require(text.isNotBlank() && text.length<=500 && safe(text) && scope.length<=24 && safe(scope))
            require(expiresAt==0L || expiresAt>now)
            val all=list(now)
            require(all.size<200) { "Memory capacity reached" }
            val entry=Entry("m_"+UUID.randomUUID().toString().take(12),text,scope,kind,now,expiresAt,dueAt)
            write(all+entry);entry
        }
        fun update(id:String,now:Long,change:(Entry)->Entry):Entry?=synchronized(lock) {
            val all=list(now);val target=all.singleOrNull { it.id==id } ?: return@synchronized null
            val next=change(target).copy(id=target.id,createdAt=target.createdAt,revision=target.revision+1)
            require(next.text.isNotBlank() && next.text.length<=500 && safe(next.text))
            write(all.map { if(it.id==id) next else it });next
        }
        fun remove(id:String,now:Long):Boolean=synchronized(lock) {
            val all=list(now);val next=all.filterNot { it.id==id }
            if(next.size==all.size) return@synchronized false
            write(next);true
        }
        fun applyNotice(id:String?,notice:String,title:String,dueAt:Long,cancel:Boolean,now:Long):Entry = synchronized(lock) {
            require(safe(notice) && safe(title) && title.isNotBlank() && title.length<=500)
            val digest=MessageDigest.getInstance("SHA-256").digest(notice.trim().replace(Regex("\\s+")," ").toByteArray())
                .joinToString("") { "%02x".format(it) }
            val all=list(now)
            all.firstOrNull { it.noticeDigest==digest }?.let { previous ->
                require(id==null || id==previous.id) { "Notice already belongs to another record" }
                if(id==null || previous.text==title && previous.dueAt==dueAt && previous.cancelled==cancel)
                    return@synchronized previous
            }
            val existing=id?.let { target -> all.singleOrNull { it.id==target && it.kind!="memory" } ?: error("Record unavailable") }
            if(existing==null) require(!cancel && all.size<200)
            val entry=if(existing==null) Entry("m_"+UUID.randomUUID().toString().take(12),title,kind=if(dueAt>0)"reminder" else "todo",
                createdAt=now,dueAt=dueAt,noticeDigest=digest)
            else existing.copy(text=title,dueAt=dueAt,kind=if(dueAt>0)"reminder" else "todo",
                done=cancel,cancelled=cancel,revision=existing.revision+1,notifiedAt=0,noticeDigest=digest)
            write(all.filterNot { it.id==entry.id }+entry)
            entry
        }
        fun recall(scope:String,now:Long)=list(now).filter { it.kind=="memory" && it.scope==scope }.joinToString("\n") {
            "[${it.id} · 用户明确提供 · ${it.scope}] ${it.text}"
        }
    }
    private val locks=java.util.concurrent.ConcurrentHashMap<String,Any>()
    private val secret=Regex("密码|密钥|验证码|身份证|银行卡|私钥|(?i:password|passcode|api.?key|token|secret)")
    private fun safe(text:String)=!ai.sol.next.i18n.SolProductLocalizer.containsSensitiveTerm(text) && !secret.containsMatchIn(text) && SolPrivacyRedactor.redactStrict(text)==text
    private val remember=Regex("""^(?:记住(?:(.{1,24}?)记忆)?|临时记住)(?:([1-9]\d{0,3})(分钟|小时|天))?[：:]([\s\S]+)$""")
    private val view=Regex("""^查看(?:(.{1,24}?)记忆|记忆)$""")
    private val edit=Regex("""^(纠正记忆|撤回记忆|取消提醒|完成待办|完成提醒|延后提醒)[：:]\s*(m_[a-f0-9-]+)(?:[；;]([\s\S]+))?$""")
    private val remind=Regex("""^([1-9]\d{0,3})(分钟|小时|天)后提醒我(.+)$""")
    private val todo=Regex("""^添加待办[：:]([\s\S]+)$""")
    private val duration=Regex("""^([1-9]\d{0,3})(分钟|小时|天)$""")
    private val refer=Regex("""^参考(.{1,24}?)记忆[，,:：]""")
    private fun reminderOnly(text:String)=remind.matches(text) && !Regex("然后|接着|[；;]").containsMatchIn(text)
    fun matches(text:String):Boolean {
        val s=text.trim()
        return remember.matches(s)||view.matches(s)||edit.matches(s)||reminderOnly(s)||todo.matches(s)||
            s in setOf("查看提醒","查看本地待办","到期提醒")
    }
    private fun owner(app:SolNextApp):String {
        val uid=app.auth.account.value?.uid.orEmpty()
        require(uid.isNotBlank()) { "Sign in required" }
        return MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
    private fun store(app:SolNextApp,key:String)=Store(File(app.noBackupFilesDir,"assistant/$key.enc"),key)
    private fun millis(n:String,unit:String)=n.toLong()*when(unit) { "分钟"->60_000L;"小时"->3_600_000L;else->86_400_000L }
    private fun date(ms:Long)=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
    fun activeEntries(app:SolNextApp):List<Entry> {
        val key=owner(app)
        val entries=store(app,key).list(System.currentTimeMillis())
        check(owner(app)==key)
        return entries
    }
    fun applyNotice(app:SolNextApp,id:String?,notice:String,title:String,dueAt:Long,cancel:Boolean,account:String):Entry {
        check(app.auth.account.value?.uid==account)
        val key=owner(app)
        val result=store(app,key).applyNotice(id,notice,title,dueAt,cancel,System.currentTimeMillis())
        check(owner(app)==key)
        app.getSystemService(NotificationManager::class.java)?.cancel(key,result.id.hashCode())
        runCatching { refresh(app) }
        return result
    }
    fun contextForTask(app:SolNextApp,text:String):String {
        val scope=refer.find(text.trim())?.groupValues?.get(1) ?: return ""
        return runCatching { activeEntries(app).filter { it.kind=="memory" && it.scope==scope }.joinToString("\n") {
            "[${it.id} · 用户明确提供 · ${it.scope}] ${it.text}"
        } }.getOrElse { "用户指定的记忆范围暂时无法读取，请核对后继续。" }
    }
    fun briefing(app:SolNextApp):String = runCatching {
        val now=System.currentTimeMillis()
        store(app,owner(app)).list(now).filter { it.kind!="memory" && !it.done }.joinToString("\n") {
            "• [${it.id}] ${it.text} · "+if(it.dueAt>0) (if(it.dueAt<=now) "已到提醒时间 " else "提醒时间 ")+date(it.dueAt) else "待办"
        }
    }.getOrDefault("")
    suspend fun reply(app:SolNextApp,text:String):String? {
        if(!matches(text)) return null
        return withContext(Dispatchers.IO) {
            if(app.auth.account.value?.uid.isNullOrBlank()) return@withContext "请先登录，以便为当前账号单独保存记忆和提醒。"
            try {
                val key=owner(app);val db=store(app,key);val now=System.currentTimeMillis()
                val result=execute(text,db,now)
                check(owner(app)==key)
                if(result.startsWith("已处理 [")) edit.matchEntire(text.trim())?.let {
                    runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(key,it.groupValues[2].hashCode()) }
                }
                val scheduled=runCatching { refresh(app) }.isSuccess
                if(!scheduled) return@withContext result+"\n记录已保存，系统后台提醒暂未安排，可在本地待办中查看。"
                val notifications=app.getSystemService(NotificationManager::class.java)
                if(remind.matches(text.trim()) && notifications?.areNotificationsEnabled()!=true)
                    result+"\n系统通知尚未开启，提醒仍保存在本地，可在待办中查看。"
                else result
            } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel
            } catch(_:Exception) { "本次操作未确认保存，记忆库可能暂时不可用，或内容包含敏感信息、超出容量。请稍后查看记录核对。" }
        }
    }
    internal fun execute(text:String,db:Store,now:Long):String {
        val s=text.trim()
        remember.matchEntire(s)?.let {
            val scope=it.groupValues[1].ifBlank { "通用" }
            val ttl=if(it.groupValues[2].isBlank()) 0L else millis(it.groupValues[2],it.groupValues[3])
            if(s.startsWith("临时") && ttl==0L) return "请给临时记忆填写有效期，例如“临时记住7天：出差预算每天300元”。"
            val saved=db.add(it.groupValues[4].trim(),scope,"memory",now,if(ttl==0L)0 else now+ttl)
            return "已保存 [${saved.id}] · 范围 ${saved.scope} · "+(if(saved.expiresAt==0L)"长期有效" else "有效至 "+date(saved.expiresAt))+
                "\n可用“纠正记忆：${saved.id}；新内容”或“撤回记忆：${saved.id}”。在任务前写“参考${scope}记忆，…”可明确使用这个范围。"
        }
        remind.matchEntire(s)?.takeIf { reminderOnly(s) }?.let {
            val saved=db.add(it.groupValues[3].trim(),"通用","reminder",now,dueAt=now+millis(it.groupValues[1],it.groupValues[2]))
            return "已保存提醒 [${saved.id}] · "+date(saved.dueAt)+" · ${saved.text}\n可说“延后提醒：${saved.id}；30分钟”“完成提醒：${saved.id}”或“取消提醒：${saved.id}”。后台通知时间取决于系统调度。"
        }
        todo.matchEntire(s)?.let {
            val saved=db.add(it.groupValues[1].trim(),"通用","todo",now)
            return "已加入待办 [${saved.id}] ${saved.text}\n完成后可说“完成待办：${saved.id}”。"
        }
        edit.matchEntire(s)?.let {
            val command=it.groupValues[1];val id=it.groupValues[2];val value=it.groupValues[3].trim()
            val existing=db.list(now).singleOrNull { e->e.id==id } ?: return "未找到当前账号下的有效记录，可能已到期或撤回。"
            when(command) {
                "撤回记忆" -> { if(existing.kind!="memory")return "该编号是提醒或待办，请使用对应操作。";db.remove(id,now) }
                "取消提醒" -> { if(existing.kind=="memory")return "该编号是记忆，请使用撤回记忆。";db.remove(id,now) }
                "纠正记忆" -> { if(existing.kind!="memory" || value.isBlank())return "请指定记忆编号和新内容。";db.update(id,now) { e->e.copy(text=value) } }
                "延后提醒" -> {
                    val d=duration.matchEntire(value) ?: return "请给出延后时长，例如“延后提醒：$id；30分钟”。"
                    if(existing.kind!="reminder")return "该编号不是提醒。"
                    db.update(id,now) { e->e.copy(dueAt=now+millis(d.groupValues[1],d.groupValues[2]),done=false) }
                }
                else -> { if(existing.kind=="memory")return "该编号是记忆。";db.update(id,now) { e->e.copy(done=true) } }
            }
            return "已处理 [$id]。可查看记忆、查看提醒或查看本地待办核对。"
        }
        val selectedScope=view.matchEntire(s)?.groupValues?.get(1).orEmpty()
        val rows=db.list(now).filter {
            if(view.matches(s)) it.kind=="memory" && (selectedScope.isBlank() || it.scope==selectedScope)
            else it.kind!="memory" && !it.done && (s!="到期提醒" || it.dueAt in 1..now)
        }
        return if(rows.isEmpty()) "当前账号没有符合条件的有效记录。" else rows.joinToString("\n") {
            "• [${it.id}] ${it.text} · ${it.scope} · "+when {
                it.kind=="memory" && it.expiresAt>0 -> "有效至 "+date(it.expiresAt)
                it.kind=="memory" -> "长期有效"
                it.dueAt>0 -> "提醒时间 "+date(it.dueAt)
                else -> "待办"
            }
        }
    }
    private const val ACTION="ai.sol.next.ASSISTANT_REMINDER"
    private fun intent(app:SolNextApp,key:String,id:String,op:String)=Intent(app,SolRoutineReceiver::class.java)
        .setAction(ACTION).setData(Uri.parse("sol-memory://$key/$id/$op"))
        .putExtra("owner",key).putExtra("record",id).putExtra("op",op)
    private fun pending(app:SolNextApp,key:String,id:String,op:String)=PendingIntent.getBroadcast(app,0,intent(app,key,id,op),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun refresh(app:SolNextApp) {
        val key=runCatching { owner(app) }.getOrNull()
        val notifications=app.getSystemService(NotificationManager::class.java)
        notifications?.activeNotifications?.filter { it.notification.channelId=="sol_assistant_reminders" && it.tag!=key }
            ?.forEach { notifications.cancel(it.tag,it.id) }
        if(key==null) return
        val now=System.currentTimeMillis();val alarm=app.getSystemService(AlarmManager::class.java) ?: return
        val rows=store(app,key).list(now)
        val reminders=rows.filter { it.kind=="reminder" && !it.done && it.notifiedAt<it.dueAt }
        reminders.forEach {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,maxOf(it.dueAt,now+1000L),pending(app,key,it.id,"show"))
        }
        rows.filter { it.kind=="memory" && it.expiresAt>now }.minOfOrNull { it.expiresAt }?.let {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,it,pending(app,key,"expiry","expire"))
        }
        if(reminders.isNotEmpty()) SolRoutineScheduler.ensureWatchdogScheduled(app,true)
    }
    fun handles(intent:Intent?)=intent?.action==ACTION
    suspend fun receive(app:SolNextApp,intent:Intent) = withContext(Dispatchers.IO) {
        val key=intent.getStringExtra("owner").orEmpty()
        if(runCatching { owner(app) }.getOrNull()!=key) return@withContext
        val db=store(app,key);val now=System.currentTimeMillis();val id=intent.getStringExtra("record").orEmpty()
        if(intent.getStringExtra("op")=="expire") { db.list(now);refresh(app);return@withContext }
        val record=db.list(now).singleOrNull { it.id==id && it.kind=="reminder" && !it.done } ?: return@withContext
        if(runCatching { owner(app) }.getOrNull()!=key) return@withContext
        val manager=app.getSystemService(NotificationManager::class.java) ?: return@withContext
        when(intent.getStringExtra("op")) {
            "done" -> {db.update(id,now){it.copy(done=true)};manager.cancel(key,id.hashCode())}
            "later" -> {db.update(id,now){it.copy(dueAt=now+30*60_000L)};manager.cancel(key,id.hashCode());refresh(app)}
            else -> if(record.dueAt<=now && record.notifiedAt<record.dueAt) {
                manager.createNotificationChannel(NotificationChannel("sol_assistant_reminders","个人助理提醒",NotificationManager.IMPORTANCE_DEFAULT))
                val note=Notification.Builder(app,"sol_assistant_reminders").setSmallIcon(ai.sol.next.R.drawable.ic_sol_next)
                    .setContentTitle("个人助理提醒").setContentText(record.text).setStyle(Notification.BigTextStyle().bigText(record.text))
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
                    .addAction(Notification.Action.Builder(null,"完成",pending(app,key,id,"done")).build())
                    .addAction(Notification.Action.Builder(null,"延后30分钟",pending(app,key,id,"later")).build()).build()
                if(manager.areNotificationsEnabled()) {
                    manager.notify(key,id.hashCode(),note)
                    db.update(id,now){ it.copy(notifiedAt=now) }
                }
            }
        }
    }
}
