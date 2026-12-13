package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SolDutySheet(app:SolNextApp,onDismiss:()->Unit) {
    val lang=LocalSolLanguage.current.code
    fun t(zh:String,en:String,ru:String)=when(lang) {"ru"->ru;"en"->en;else->SolLabels.show(zh)}
    val hub=remember {SolDutyDesk.get(app)}
    val state by hub.state.collectAsState()
    val access by SolNoticeListenerService.connected.collectAsState()
    val owner by app.auth.account.collectAsState()
    val first=remember {owner?.uid}
    if(owner?.uid!=first){LaunchedEffect(Unit){onDismiss()};return}
    var following by remember {mutableStateOf(false)}
    val cfg=state.config
    val scope=rememberCoroutineScope()
    var source by remember(cfg) {mutableStateOf(cfg.target)}
    var targets by remember {mutableStateOf<List<SolDutyDesk.Target>>(emptyList())}
    var draft by remember(cfg) {mutableStateOf(cfg.rules.joinToString("\n"){"${it.keyword} => ${it.answer}"})}
    var samples by remember {mutableStateOf("")}
    var update by remember {mutableIntStateOf(0)}
    var task by remember {mutableStateOf(false)}
    var hint by remember {mutableStateOf("")}
    var clock by remember {mutableLongStateOf(System.currentTimeMillis())}
    var warning by remember {mutableStateOf("")}
    var confirm by remember {mutableStateOf<(() -> Unit)?>(null)}
    var window by remember(cfg){mutableStateOf("%02d:%02d-%02d:%02d".format(java.util.Locale.ROOT,cfg.startMinute/60,cfg.startMinute%60,cfg.endMinute/60,cfg.endMinute%60))}
    fun time(value:Long)=DateFormat.getTimeInstance(DateFormat.SHORT,LocalSolTime.locale(lang)).format(Date(value))
    fun checkThen(text:String,action:()->Unit){warning=text;confirm=action}
    fun run(block:suspend ()->String) {
        if(task)return
        task=true
        scope.launch {
            try {hint=withContext(Dispatchers.IO){block()}}
            catch(c:CancellationException){throw c}
            catch(_:Exception){hint=t("操作未完成，请检查会话、规则或权限","Check the conversation, rules and permissions","Проверьте диалог, правила и разрешения")}
            finally {task=false}
        }
    }
    LaunchedEffect(access,update) {targets=if(!access)emptyList() else withContext(Dispatchers.IO){runCatching {hub.targets()}.getOrDefault(emptyList())}}
    LaunchedEffect(Unit){while(isActive){clock=System.currentTimeMillis();delay(15000)}}
    val script=remember(draft){runCatching{SolDutyDesk.parseRules(draft)}.getOrNull()?.takeIf { SolDutyDesk.validRules(it) }}
    val range=remember(window) {
        Regex("""([01][0-9]|2[0-3]):([0-5][0-9])-([01][0-9]|2[0-4]):([0-5][0-9])""").matchEntire(window.trim())?.let {
            val v=it.groupValues.drop(1).map(String::toInt)
            (v[0]*60+v[1] to v[2]*60+v[3]).takeIf { p->p.second in 1..1440 && p.first!=p.second }
        }
    }
    fun describe(status:String)=when(status){
        "draft"->t("待确认草稿","Draft","Черновик")
        "sent_unverified","dispatching"->t("已请求发送，送达待核验","Dispatch requested, delivery unverified","Отправка запрошена, доставка не проверена")
        "human"->t("转人工","Human review","Проверить вручную")
        "unmatched","ambiguous"->t("没有唯一匹配","No unique match","Нет однозначного совпадения")
        "no_reply_action"->t("需要打开原应用","Open the original app","Откройте исходное приложение")
        else->t("待核验","Needs review","Требуется проверка")
    }
    val pause=t("立即接管","Take over","Взять управление")
    val enabled=source!=null && source in targets && access && range!=null && script!=null && !task && !owner?.uid.isNullOrBlank()
    val accepted=t("已更新","Updated","Обновлено")
    if(following) {
        SolFollowUpSheet(app) { following=false }
        return
    }
    OrbitWorkSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).navigationBarsPadding().imePadding().padding(horizontal=18.dp,vertical=10.dp)
            .testTag("sol-duty"),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            WorkHeading(t("消息值守","Inbox duty","Дежурство"),OrbitIconKind.CHAT_BACK)
            WorkPanel(toned=true) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            OrbitIcon(if(cfg.enabled)OrbitIconKind.CLOCK else OrbitIconKind.PAUSE,MaterialTheme.colorScheme.onPrimaryContainer,18.dp)
            Text(when {
                !cfg.enabled ->t("已关闭","Off","Выключено")
                !access ->t("等待通知读取权限","Notification access needed","Нужен доступ к уведомлениям")
                clock<cfg.autoUntilMs ->t("模板自动回复至 ","Auto-reply until ","Автоответы до ")+time(cfg.autoUntilMs)
                else->t("仅生成草稿","Drafts only","Только черновики")
            },modifier=Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            if(cfg.enabled) Button({scope.launch(Dispatchers.IO){hub.pause()}},modifier=Modifier.widthIn(max=144.dp)){Text(pause)}
            }
            if(cfg.enabled) Text(cfg.target?.label.orEmpty(),style=MaterialTheme.typography.bodySmall,maxLines=2)
            }
            if(state.error.isNotBlank() || hint.isNotBlank())Text(state.error.ifBlank{hint})
            Column(Modifier.fillMaxWidth().weight(1f,false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                WorkSection(t("回复规则","Reply rules","Правила ответов"))
                WorkPanel {
                Text(t("每行一条规则，多个关键词同时命中时不自动发。","One rule per line. Multiple matches require review.","По одному правилу в строке. Несколько совпадений требуют проверки."))
                OutlinedTextField(draft,{draft=it.take(16000)},modifier=Modifier.fillMaxWidth().testTag("sol-duty-rules"),minLines=3,maxLines=6,
                    label={Text(t("关键词 => 已核对的答复","Keyword => Reviewed reply","Ключ => Проверенный ответ"))})
                if(draft.isBlank()) OutlinedButton({
                    val example=SolDutyReplay.example(lang)
                    draft=example.after
                    if(samples.isBlank())samples=example.samples
                }){
                    Text(t("试用示例规则","Try sample","Попробовать пример"))
                }
                }
                SolDutyReplayPanel(cfg.rules,script,samples) { samples=it }
                WorkSection(t("值守会话","Conversations","Диалоги"),targets.size)
                Text(t("只匹配选中的可回复通知。收款、退款、验证码和歧义内容交给人工。模型只起草，经你确认才发。",
                    "Uses only the chosen notification. Payments, account codes and uncertain matches need review. AI replies stay in drafts.",
                    "Только выбранное уведомление. Платежи, коды и неоднозначные запросы проверяет человек. ИИ создаёт черновики."),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(!access) OutlinedButton({app.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}){
                    Text(t("管理通知权限","Notification access","Доступ к уведомлениям"))
                }
                TextButton({update++}){Text(t("刷新可回复会话","Refresh conversations","Обновить диалоги"))}
                if(targets.isEmpty()) Text(t("收到新消息后，可在这里选择值守会话。","Choose a conversation here when a message arrives.","Выберите диалог после получения сообщения."))
                WorkGrid(targets.take(40)) { target->
                    WorkEntry(target.label,"",OrbitIconKind.CHAT_BACK,selected=source==target){source=target}
                }
                WorkSection(t("应用规则","Apply rules","Применить правила"))
                OutlinedTextField(window,{window=it.take(11)},label={Text(t("生效时段","Hours","Время работы"))},modifier=Modifier.fillMaxWidth(),singleLine=true)
                if(!cfg.enabled && script!=null && range!=null && script.isNotEmpty()) {
                    OutlinedButton({run {
                        hub.configure(SolDutyDesk.Config(false,source,script,0L,range.first,range.second))
                        accepted
                    }},enabled=!task && !owner?.uid.isNullOrBlank()) {
                        Text(t("保存规则，暂不开启","Save rules without starting","Сохранить без запуска"))
                    }
                }
                val selected=source
                if(range!=null && script!=null && selected!=null) {
                    val config=SolDutyDesk.Config(true,selected,script,0L,range.first,range.second)
                    Button({run {hub.configure(config);accepted}},enabled=enabled,modifier=Modifier.fillMaxWidth()){
                        Text(t("开启草稿值守","Start draft mode","Готовить черновики"))
                    }
                    val auto=t("按模板自动回复 30 分钟","Auto-reply with templates for 30 min","Автоответы по шаблону на 30 минут")
                    OutlinedButton({
                        checkThen(auto+"\n"+selected.label+"\n"+window+"\n\n"+draft) {
                            run {hub.configure(config.copy(autoUntilMs=System.currentTimeMillis()+1800000L),true);accepted}
                        }
                    },enabled=enabled && script.isNotEmpty(),modifier=Modifier.fillMaxWidth()){Text(auto)}
                }
                if(range==null || script==null) Text(t("请核对时间和规则格式","Invalid time or rules","Проверьте время и правила"))
                FollowUpEntry(app) { following=true }
                WorkSection(t("最近处理","Recent activity","Недавние действия"),state.events.take(40).size)
                state.events.take(40).forEach {event->
                    WorkPanel {
                    Text(time(event.at)+" · "+describe(event.status)+"\n"+event.target.label)
                    Text(event.preview,style=MaterialTheme.typography.bodySmall)
                    if(event.draft.isNotEmpty())Text(event.draft)
                    if(event.status=="draft" || event.status=="unmatched") {
                        TextButton({run {hub.takeOver(event.id);accepted}},enabled=!task) {
                            Text(t("转人工并结束自动回复","Take over and stop auto-reply","Взять диалог и остановить автоответ"))
                        }
                        TextButton({checkThen(t("将脱敏消息交给配置的模型生成建议？","Send the redacted message to your model for a draft?","Передать обезличенный текст модели?")+"\n"+event.preview){
                            run {hub.suggest(event.id,true) ?: t("请人工核对","Review manually","Проверьте вручную")}
                        }},enabled=!task){ Text(t("生成建议","Suggest reply","Предложить ответ")) }
                        if(event.status=="draft") OutlinedButton({checkThen(event.target.label+"\n"+event.draft) {
                            run {if(hub.sendDraft(event.id,true))describe("sent_unverified") else t("消息已变化或已失效，未重发","Stale message. No retry.","Сообщение устарело. Повтора нет.")}
                        }},enabled=!task){Text(t("核对并发送","Review and send","Проверить и отправить"))}
                    }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
    if(confirm!=null) AlertDialog(onDismissRequest={confirm=null},title={Text(t("确认值守操作","Confirm action","Подтвердить"))},
        text={Text(warning,modifier=Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState()))},
        confirmButton={Button({val action=confirm;confirm=null;action?.invoke()}){Text(t("确认","Confirm","Да"))}},
        dismissButton={TextButton({confirm=null}){Text(t("取消","Cancel","Отмена"))}})
}
private object LocalSolTime {fun locale(code:String)=java.util.Locale.forLanguageTag(code)}
