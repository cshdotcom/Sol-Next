package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class SolDutyDesk private constructor(private val app:SolNextApp) {
    @Serializable data class Target(val pkg:String,val userKey:String,val notificationKey:String,val conversation:String,val account:String="") {
        val label get()=SolPrivacyRedactor.redactStrict("$pkg · $userKey · $conversation"+if(account.isBlank())"" else " · $account")
    }
    @Serializable data class Rule(val keyword:String,val answer:String)
    @Serializable data class Config(val enabled:Boolean=false,val target:Target?=null,val rules:List<Rule> = emptyList(),
        val autoUntilMs:Long=0L,val startMinute:Int=0,val endMinute:Int=1440)
    @Serializable data class Event(val id:String,val target:Target,val preview:String,val draft:String,val status:String,
        val at:Long,val source:String="template",val fingerprint:String="")
    @Serializable data class State(val config:Config=Config(),val events:List<Event> = emptyList(),val error:String="")
    data class Preview(val draft:String?,val status:String,val matchedKeyword:String?=null)
    internal data class Match(
        val preview:Preview,
        val keywords:List<String> = emptyList(),
        val blockedInput:Boolean = false,
    )
    private data class Live(val owner:String,val key:String,val at:Long,val hash:String,val action:Notification.Action)
    private val lock=Any()
    private val json=Json {ignoreUnknownKeys=true}
    private val cipher=SolLocalCipher("sol-duty-desk-v1")
    private val mutable=MutableStateFlow(State())
    val state:StateFlow<State> = mutable
    @Volatile private var listener:NotificationListenerService?=null
    private var owner=""
    private var unreadable=false
    private val live=linkedMapOf<String,Live>()
    private val seen=linkedMapOf<String,Long>()
    private val lastSent=mutableMapOf<Target,Pair<String,Long>>()
    init { app.appScope.launch(Dispatchers.IO) { app.auth.account.collect { reload() } } }
    private fun identity()=app.auth.account.value?.uid.orEmpty()
    private fun path(user:String)=File(app.noBackupFilesDir,"duty/${digest(user)}.enc")
    private fun reload()=synchronized(lock) {
        val user=identity()
        if(owner==user && !unreadable)return@synchronized
        owner=user;live.clear();seen.clear();lastSent.clear()
        val result=runCatching {if(user.isNotBlank() && path(user).isFile)json.decodeFromString<State>(cipher.decrypt(path(user).readBytes()).decodeToString()) else State()}
        unreadable=result.isFailure
        mutable.value=result.getOrElse {State(error="值守配置暂时无法解锁")}
    }
    private fun persist(next:State) {
        check(identity()==owner && owner.isNotBlank() && !unreadable)
        SolLocalCipher.writeBytesAtomically(path(owner),cipher.encrypt(json.encodeToString(next).toByteArray()))
        mutable.value=next
    }
    fun bind(service:NotificationListenerService?) {listener=service}
    /** User-opened picker over local inbox history only. Never returns a draft or reply handle. */
    internal fun followUpReplies(account: String, item: AssistantFollowUps.Item, now: Long): List<AssistantFollowUps.Candidate> =
        synchronized(lock) {
            reload()
            check(!unreadable && account.isNotBlank() && owner == account && identity() == account)
            mutable.value.events.mapNotNull { AssistantFollowUps.fromEvent(item,it,now) }
                .distinctBy { it.eventKey }.sortedByDescending { it.at }
        }
    fun targets():List<Target> = listener?.activeNotifications.orEmpty().mapNotNull {sbn->
        val target=target(sbn)
        if(replyAction(sbn)!=null && target.conversation.isNotBlank())target else null
    }.distinct()
    fun configure(config:Config,confirmedAuto:Boolean=false)=synchronized(lock) {
        reload()
        require(validRules(config.rules))
        require(config.startMinute in 0..1439 && config.endMinute in 1..1440)
        if(config.enabled)require(config.target?.let {it.pkg.isNotBlank() && it.userKey.isNotBlank() && it.notificationKey.isNotBlank() && it.conversation.isNotBlank()}==true)
        if(config.autoUntilMs>System.currentTimeMillis()) {
            require(confirmedAuto && config.enabled && config.rules.isNotEmpty()){"自动发送需明确确认目标、模板和截止时间"}
            require(config.rules.none {sensitive.containsMatchIn(it.answer)})
        }
        persist(State(config.copy(target=config.target?.copy(),rules=config.rules.map {it.copy()}),mutable.value.events.toList()))
    }
    fun pause()=synchronized(lock) {
        reload()
        val next=mutable.value.copy(config=mutable.value.config.copy(enabled=false,autoUntilMs=0))
        mutable.value=next
        persist(next)
    }
    fun onRemoved(key:String)=synchronized(lock) {live.entries.removeAll {it.value.key==key}}
    fun onPosted(service:NotificationListenerService,sbn:StatusBarNotification) {
        listener=service
        if(!mutable.value.config.enabled || sbn.packageName==app.packageName || sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY!=0)return
        val style=androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        val latest=style?.messages?.lastOrNull()
        if(style!=null && latest!=null) {
            val person=latest.person
            val own=style.user
            if(person==null || own.key?.takeIf {it.isNotBlank()}?.let {it==person.key}==true)return
        }
        val extracted=SolNoticeListenerService.extractNotificationTitleAndText(sbn.notification)
        val target=target(sbn)
        val text=extracted.second.trim()
        if(text.isBlank())return
        app.appScope.launch(Dispatchers.IO) {
            val auto=synchronized(lock) {
                reload()
                val cfg=mutable.value.config;val now=System.currentTimeMillis()
                if(!cfg.enabled || cfg.target!=target || owner.isBlank() || !withinWindow(cfg,now))return@synchronized null
                val echo=lastSent[target]
                if(echo!=null && now-echo.second in 0..300_000 && looksLikeOwnReply(text,echo.first))return@synchronized null
                val fingerprint=digest(target.notificationKey+"|"+text)
                if(fingerprint in seen || mutable.value.events.any {it.fingerprint==fingerprint})return@synchronized null
                if(mutable.value.events.any {it.target==target && it.status in setOf("dispatching","sent_unverified","send_unconfirmed") &&
                    now-it.at in 0..300_000 && looksLikeOwnReply(text,it.draft)})return@synchronized null
                seen[fingerprint]=now
                seen.entries.removeAll {now-it.value>24*60*60_000L}
                while(seen.size>200)seen.remove(seen.keys.first())
                val preview=preview(cfg.rules,text)
                val action=replyAction(sbn)
                val status=when {preview.status=="human"->"human";action==null->"no_reply_action";preview.draft==null->preview.status;else->"draft"}
                val event=Event("d_"+UUID.randomUUID().toString().take(12),target,redact(text).take(600),preview.draft.orEmpty(),status,now,fingerprint=fingerprint)
                if(action!=null) {
                    live[event.id]=Live(owner,sbn.key,sbn.postTime,digest(text),action)
                    while(live.size>60)live.remove(live.keys.first())
                }
                persist(mutable.value.copy(events=(listOf(event)+mutable.value.events).take(100)))
                if(automaticAllowed(cfg,target,"template",status,now))event.id else null
            }
            if(auto!=null)runCatching {send(auto,confirmed=false,automatic=true)}
        }
    }
    fun sendDraft(eventId:String,confirmed:Boolean):Boolean=runCatching {send(eventId,confirmed,false)}.getOrDefault(false)
    private fun send(eventId:String,confirmed:Boolean,automatic:Boolean):Boolean=synchronized(lock) {
        reload()
        val state=mutable.value;val event=state.events.singleOrNull {it.id==eventId} ?: return@synchronized false
        if(event.status!="draft" || event.draft.isBlank())return@synchronized false
        val now=System.currentTimeMillis()
        val cfg=state.config
        if(!confirmed && !automatic)return@synchronized false
        if(automatic && (!automaticAllowed(cfg,event.target,event.source,event.status,now) ||
                cfg.rules.none {it.answer==event.draft}))return@synchronized false
        if(sensitive.containsMatchIn(event.preview+" "+event.draft))return@synchronized false
        val handle=live[eventId] ?: return@synchronized false
        if(handle.owner!=owner || now-event.at !in 0..600_000L)return@synchronized false
        val current=listener?.activeNotifications?.singleOrNull {it.key==handle.key && it.postTime==handle.at} ?: return@synchronized false
        if(target(current)!=event.target || digest(SolNoticeListenerService.extractNotificationTitleAndText(current.notification).second.trim())!=handle.hash)return@synchronized false
        val action=replyAction(current) ?: return@synchronized false
        if(action.actionIntent!=handle.action.actionIntent || action.actionIntent.creatorPackage!=event.target.pkg)return@synchronized false
        val input=action.remoteInputs.singleOrNull {it.allowFreeFormInput && it.resultKey.isNotBlank()} ?: return@synchronized false
        // Persist the ambiguous-dispatch barrier before sending. It is never automatically retried.
        change(event.id,"dispatching")
        lastSent[event.target]=event.draft to now
        try {
            val fill=Intent();val answers=Bundle().apply {putCharSequence(input.resultKey,event.draft)}
            RemoteInput.addResultsToIntent(arrayOf(input),fill,answers)
            action.actionIntent.send(app,0,fill)
            change(event.id,"sent_unverified")
            live.remove(event.id)
            true
        } catch(_:Exception) {change(event.id,"send_unconfirmed");false}
    }
    fun takeOver(eventId:String)=synchronized(lock) {
        reload()
        val next=mutable.value.copy(config=mutable.value.config.copy(autoUntilMs=0),
            events=mutable.value.events.map {if(it.id==eventId)it.copy(status="human") else it})
        mutable.value=next
        live.remove(eventId)
        persist(next)
    }
    suspend fun suggest(eventId:String,consented:Boolean):String?=withContext(Dispatchers.IO) {
        require(consented){"需要同意将脱敏内容交给已配置模型"}
        check(app.hasConfiguredModelApi())
        val before=synchronized(lock) {reload();mutable.value.events.singleOrNull {it.id==eventId && it.status in setOf("draft","unmatched")}} ?: return@withContext null
        val user=identity()
        if(sensitive.containsMatchIn(before.preview))return@withContext null
        val response=app.mesh.chatDirect(messages=listOf(ai.sol.next.core.net.SolMeshClient.ChatMessage("user",
            "根据以下脱敏客户消息拟一条简短客服建议，不承诺退款、转账或未核验事实。仅返回建议文字。\n"+before.preview)),maxTokens=300).text
        val draft=redact(response).take(500)
        synchronized(lock) {
            if(identity()!=user)return@synchronized null
            val current=mutable.value.events.singleOrNull {it.id==eventId}
            if(current!=before)return@synchronized null
            persist(mutable.value.copy(events=mutable.value.events.map {if(it.id==eventId)it.copy(draft=draft,status="draft",source="model") else it}))
            draft
        }
    }
    private fun change(id:String,status:String) {
        persist(mutable.value.copy(events=mutable.value.events.map {if(it.id==id)it.copy(status=status) else it}))
    }
    private fun target(sbn:StatusBarNotification):Target {
        val (title,_)=SolNoticeListenerService.extractNotificationTitleAndText(sbn.notification)
        return Target(sbn.packageName,sbn.user.toString(),sbn.key,title.trim(),sbn.notification.extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty())
    }
    private fun replyAction(sbn:StatusBarNotification)=sbn.notification.actions.orEmpty().filter {action->
        action.actionIntent?.creatorPackage==sbn.packageName && action.actionIntent?.creatorUserHandle==sbn.user &&
            action.remoteInputs.orEmpty().count {it.allowFreeFormInput && it.resultKey.isNotBlank()}==1
    }.singleOrNull()
    companion object {
        @Volatile private var instance:SolDutyDesk?=null
        fun get(app:SolNextApp):SolDutyDesk=instance ?: synchronized(this){instance ?: SolDutyDesk(app).also {instance=it}}
        private val sensitive=Regex("退款|转账|打款|支付|验证码|密码|银行卡|身份证|赔偿|删除账号|(?i:refund|transfer|payment|password|verification code|bank account|delete account|возврат|перевод денег|парол|оплат|код подтверждения|банк|удалить аккаунт|remboursement|virement|paiement|mot de passe|reembolso|transferencia|contraseña|rückerstattung|überweisung|passwort)")
        private fun redact(s:String)=SolPrivacyRedactor.redactStrict(s)
        private fun digest(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString(""){"%02x".format(it)}
        fun parseRules(script:String):List<Rule> = script.lineSequence().map {it.trim()}.filter {it.isNotBlank()}.map {
            val p=it.split("=>",limit=2);require(p.size==2 && p.all {s->s.isNotBlank()})
            Rule(p[0].trim(),p[1].trim())
        }.toList()
        internal fun validRules(rules:List<Rule>) = rules.size<=50 &&
            rules.all { it.keyword.isNotBlank() && it.answer.isNotBlank() && it.answer.length<=500 }
        fun preview(rules:List<Rule>,text:String):Preview = inspect(rules,text).preview
        /** Shared by real notifications and local replay. Blocked input leaves no sample text or keywords. */
        internal fun inspect(rules:List<Rule>,text:String):Match {
            if(sensitive.containsMatchIn(text) || redact(text)!=text)return Match(Preview(null,"human"),blockedInput=true)
            val matched=rules.filter {text.contains(it.keyword,ignoreCase=true)}
            if(matched.isEmpty())return Match(Preview(null,"unmatched"))
            if(matched.size>1)return Match(Preview(null,"ambiguous"),matched.map {it.keyword}.sorted())
            val rule=matched.single()
            val hit=listOf(rule.keyword)
            if(sensitive.containsMatchIn(rule.answer) || redact(rule.answer)!=rule.answer)return Match(Preview(null,"human"),hit)
            return Match(Preview(rule.answer,"draft",rule.keyword),hit)
        }
        fun looksLikeOwnReply(incoming:String,reply:String):Boolean {
            if(reply.isBlank())return false
            val text=incoming.trim()
            if(text==reply)return true
            if(!text.endsWith(reply))return false
            return Regex("""(?i)^(?:我|你|本人|you|me|я|вы)[：:\s]*$""").matches(text.removeSuffix(reply).trim())
        }
        fun automaticAllowed(config:Config,target:Target,source:String,status:String,now:Long):Boolean =
            config.enabled && config.target==target && config.rules.isNotEmpty() && config.autoUntilMs>now && source=="template" &&
                status=="draft" && withinWindow(config,now)
        fun withinWindow(config:Config,now:Long,zone:ZoneId=ZoneId.systemDefault()):Boolean {
            val local=Instant.ofEpochMilli(now).atZone(zone);val minute=local.hour*60+local.minute
            return if(config.startMinute<config.endMinute) minute in config.startMinute until config.endMinute
                else minute>=config.startMinute || minute<config.endMinute
        }
    }
}
