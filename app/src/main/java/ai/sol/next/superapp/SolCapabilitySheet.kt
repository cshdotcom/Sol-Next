package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolCodexExtensions
import ai.sol.next.bridge.SolCodexExtensions.Op
import ai.sol.next.bridge.SolPluginCatalog
import ai.sol.next.core.graph.CodexCapability
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import ai.sol.next.i18n.solUi
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.util.Locale
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolCapabilitySheet(app:SolNextApp,initial:String,onDismiss:()->Unit,
                       onPlan:(String)->Unit,onDevice:(String)->Unit,onDesktop:(String)->Unit) {
    val lang=LocalSolLanguage.current
    fun t(zh:String,en:String,ru:String)=when(lang.code) {
        "en"->en
        "ru"->ru
        else->SolLabels.show(zh)
    }
    val scope=rememberCoroutineScope()
    val owner by app.auth.account.collectAsState()
    val uid=remember{owner?.uid}
    if(owner?.uid!=uid) { LaunchedEffect(Unit){onDismiss()};return }
    val service=remember { SolCodexExtensions(app) }
    var catalog by remember { mutableStateOf<SolPluginCatalog?>(null) }
    var goal by remember { mutableStateOf(initial) }
    var picked by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Job?>(null) }
    var ready by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var loginReply by remember { mutableStateOf("") }
    var action by remember { mutableStateOf(Op.VERSION) }
    var value by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf("") }
    var replyId by remember { mutableStateOf<String?>(null) }
    var sessions by remember { mutableStateOf(emptyList<SolCodexExtensions.SessionInfo>()) }
    var stdio by remember {mutableStateOf(false)}
    var confirmed by remember { mutableStateOf<(() -> Unit)?>(null) }
    var confirmation by remember { mutableStateOf("") }
    var waitingForLogin by remember { mutableStateOf(false) }
    var skillNames by remember { mutableStateOf(emptyList<String>()) }
    val jobs=remember(catalog){catalog?.items.orEmpty()}
    val suggested=remember(goal,jobs) { CodexCapability.suggest(goal,jobs.map { it.name }) }
    val choice=jobs.firstOrNull { it.name==(picked.ifBlank { suggested.orEmpty() }) }
    fun notifyLine(text:String) {
        scope.launch(Dispatchers.Main.immediate) { output=(output+text+"\n").takeLast(14000) }
    }
    fun launch(block:suspend ()->Unit) {
        if(pending!=null)return
        output=""
        pending=scope.launch(start=CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO){ block() }
            } catch(c:CancellationException){throw c}
              catch(e:Exception){notifyLine(e.message?.let { ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(it).take(300) }
                ?:t("未完成","Not completed","Не завершено"))}
              finally {pending=null}
        }.also { it.start() }
    }
    fun ask(text:String,work:()->Unit) {confirmation=text;confirmed=work}
    fun manage(op:Op,a:String="",b:String="")=launch {
        val response=service.command(op,a,b,confirmed=true,onOutput=::notifyLine)
        withContext(Dispatchers.Main) {
            if(op==Op.LOGIN_DEVICE || op==Op.LOGIN_STATUS || op==Op.LOGOUT) ready=response.exitCode==0 && op!=Op.LOGOUT
            output=response.output.ifBlank { output }.takeLast(14000)
        }
    }
    suspend fun perform(task:String,plugin:String,prior:String?) {
        val marker=if(plugin.isBlank())"" else "Use only the selected installed plugin $plugin for this integration. If it is unavailable or has a different source, stop and report the missing requirement. "
        val result=service.execute(marker+task,true,::notifyLine,::notifyLine,prior)
        val recent=service.sessions()
        withContext(Dispatchers.Main) {
            if(result.exitCode==0) replyId=result.sessionId
            sessions=recent
            output=(if(plugin.isBlank())"" else "$plugin\n")+result.text.ifBlank {output}.takeLast(14000)
        }
    }
    fun runGoal(withLogin:Boolean) {
        val target=choice
        val task=goal.trim()
        val catalogNow=catalog ?: return
        if(task.isEmpty())return
        val old=replyId
        launch {
            val selectedPlugin=if(target!=null) {
                notifyLine(t("正在准备","Preparing","Подготовка")+" · "+target.name)
                catalogNow.install(target.name,::notifyLine)
            } else ""
            if(withLogin) {
                withContext(Dispatchers.Main) { waitingForLogin=true }
                val login=try { service.command(Op.LOGIN_DEVICE,confirmed=true,onOutput=::notifyLine) }
                finally {withContext(NonCancellable+Dispatchers.Main){waitingForLogin=false}}
                if(login.exitCode!=0) {notifyLine(login.output);return@launch}
                withContext(Dispatchers.Main){ready=true}
            }
            check(app.auth.account.value?.uid==uid)
            perform(task,selectedPlugin,if(target==null)old else null)
        }
    }
    LaunchedEffect(Unit) {
        catalog=withContext(Dispatchers.IO){SolPluginCatalog(app).also { it.items }}
        skillNames=withContext(Dispatchers.IO){service.skills().map { it.name }}
        sessions=withContext(Dispatchers.IO){service.sessions()}
        ready=withContext(Dispatchers.IO){runCatching {service.command(Op.LOGIN_STATUS).exitCode==0}.getOrDefault(false)}
    }
    val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri->
        if(uri!=null) launch {
            val text=app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader->
                val buffer=CharArray(524289)
                var used=0
                while(used<buffer.size) {
                    val n=reader.read(buffer,used,buffer.size-used)
                    if(n<0)break
                    used+=n
                }
                require(used<buffer.size)
                String(buffer,0,used)
            }.orEmpty()
            val name=Regex("""(?m)^name:\s*([a-z0-9-]+)\s*$""").find(text)?.groupValues?.get(1)
                ?:error(t("需要含名称的 SKILL.md","Choose a SKILL.md with a name","Выберите SKILL.md с именем"))
            withContext(Dispatchers.Main) { ask(t("导入技能","Import skill","Импорт навыка")+" · "+name) {
                launch {service.installSkill(name,text,true);val updated=service.skills().map {it.name}
                    withContext(Dispatchers.Main){skillNames=updated;output=name}}
            }}
        }
    }
    ModalBottomSheet(onDismissRequest={if(pending==null)onDismiss()},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal=18.dp,vertical=10.dp).testTag("sol-capabilities"),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(t("帮我完成","Help me with a task","Помощь с задачей"),style=MaterialTheme.typography.titleLarge)
            OutlinedTextField(goal,{goal=it.take(10000);picked=""},label={Text(t("你想做什么？","What would you like to do?","Что нужно сделать?"))},
                enabled=pending==null,modifier=Modifier.fillMaxWidth(),maxLines=5)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf("gmail" to t("整理邮件","Triage emails","Разобрать письма"),
                    "google-calendar" to t("核对日程","Check schedule","Проверить календарь"),
                    "canva" to t("制作演示文稿","Make a presentation","Создать презентацию"),
                    "github" to t("检查代码","Review code","Проверить код")).forEach { (id,label)->
                    SuggestionChip({picked=id;goal=label},{Text(label)},enabled=pending==null)
                }
            }
            if(choice!=null) {
                val size=String.format(Locale.ROOT,"%.2f MiB",choice.bytes/1048576.0)
                Text(t("建议使用","Suggested","Рекомендуется")+" · "+choice.name,style=MaterialTheme.typography.titleMedium)
                Text((if(choice.local) "OpenAI / plugins · $size" else
                    t("外部来源，可能需要 Git","External source, may require Git","Внешний источник, может потребоваться Git"))+
                    "\n"+t("首次使用将自动下载并验证插件。服务可能另需登录。","Sol downloads and verifies the plugin on first use. The service may require sign-in.",
                    "При первом запуске Sol загрузит и проверит плагин. Сервис может запросить вход."))
            }
            if(goal.isNotBlank() && pending==null) {
                Button({
                    ask(t("允许 Sol Next 在独立工作区内使用已启用的扩展处理以下任务？这会向服务提供方发送任务内容。",
                        "Allow Sol Next to use enabled extensions in its workspace and send this request to the service?",
                        "Разрешить Sol Next использовать расширения в рабочей области и отправить запрос сервису?")+"\n\n"+goal.take(320)) {
                        runGoal(!ready)
                    }
                },enabled=catalog!=null,modifier=Modifier.fillMaxWidth()) {
                    Text(if(ready)t("使用 Sol Next 执行","Run with Sol Next","Выполнить в Sol Next") else
                        t("连接后继续","Connect and continue","Подключиться и продолжить"))
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({onDevice(goal)}) {Text(solUi("直接交给 Sol"))}
                    OutlinedButton({onPlan(goal)}) {Text(solUi("任务规划"))}
                    TextButton({onDesktop(goal)}) { Text(t("在电脑上继续","Continue on desktop","Продолжить на компьютере")) }
                }
            }
            if(pending!=null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({pending?.cancel()}) { Text(solUi("取消")) }
            }
            if(output.isNotBlank()) SelectionContainer {Text(output.takeLast(4500),style=MaterialTheme.typography.bodyMedium)}
            if(waitingForLogin || action==Op.LOGIN_DEVICE && pending!=null) TextButton({
                app.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://auth.openai.com/codex/device")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) {Text(t("打开登录页面","Open sign-in page","Открыть страницу входа"))}
            if(action==Op.MCP_LOGIN && pending!=null) {
                OutlinedTextField(loginReply,{loginReply=it},label={Text("OAuth callback URL")})
                TextButton({service.submitLoginReply(loginReply);loginReply=""}) {Text(solUi("发送"))}
            }
            HorizontalDivider()
            var browse by remember {mutableStateOf(false)}
            TextButton({browse=!browse}) {Text(t("浏览官方目录","Browse official catalog","Официальный каталог")+" · "+jobs.size)}
            if(browse) {
                var filter by remember {mutableStateOf("")}
                OutlinedTextField(filter,{filter=it},label={Text(t("搜索","Search","Поиск"))},modifier=Modifier.fillMaxWidth())
                jobs.filter {it.name.contains(filter,true) || it.category.contains(filter,true)}.forEach { item->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton({picked=item.name;browse=false},enabled=pending==null) {Text(item.name)}
                        TextButton({ask("OpenAI / plugins · "+item.name) {launch {
                            val id=catalog!!.install(item.name,::notifyLine)
                            notifyLine(t("已安装","Installed","Установлено")+" · "+id)
                        }}},enabled=pending==null){Text(t("安装","Install","Установить"))}
                    }
                }
            }
            TextButton({advanced=!advanced}) {Text(t("高级工具与技能","Advanced tools and skills","Инструменты и навыки"))}
            if(advanced) {
                Text(t("Sol Next 工具会话","Sol Next tools","Инструменты Sol Next")+" · "+if(ready)"✓" else "—")
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    TextButton({replyId=null;output=""}) {Text(solUi("新对话"))}
                    OutlinedButton({importer.launch(arrayOf("text/*","application/octet-stream"))},enabled=pending==null){Text(t("导入技能","Import skill","Импорт навыка"))}
                    TextButton({manage(Op.PLUGIN_LIST)},enabled=pending==null){Text(t("已装插件","Installed plugins","Плагины"))}
                }
                for(s in sessions.take(6)) {
                    TextButton({replyId=s.id;goal="";picked=""},enabled=pending==null) {
                        Text((if(s.id==replyId)"✓ " else "")+s.title.take(72))
                    }
                }
                for(name in skillNames) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton({goal="$"+name+" "+goal}) {Text(name)}
                    TextButton({ask(t("移除","Remove","Удалить")+" "+name){launch {
                        service.removeSkill(name,true)
                        val updated=service.skills().map {it.name}
                        withContext(Dispatchers.Main){skillNames=updated}
                    }}},enabled=pending==null) {Text(t("移除","Remove","Удалить"))}
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Op.values().forEach {op->
                        FilterChip(op==action,{action=op;value="";extra=""},{Text(op.name.lowercase().replace('_',' '))},enabled=pending==null)
                    }
                }
                if(action.name.endsWith("ADD") || action.name.endsWith("REMOVE") || action==Op.MCP_LOGIN)
                    OutlinedTextField(value,{value=it},label={Text(if(action==Op.PLUGIN_ADD || action==Op.PLUGIN_REMOVE) "plugin@marketplace" else "Name / URL")},modifier=Modifier.fillMaxWidth())
                if(action==Op.MCP_ADD) {
                    TextButton({stdio=!stdio;extra=""},enabled=pending==null) {Text(if(stdio)"stdio → HTTPS" else "HTTPS → stdio")}
                    OutlinedTextField(extra,{extra=it},label={Text(if(stdio)"Command and arguments · JSON array" else "HTTPS URL")},modifier=Modifier.fillMaxWidth())
                }
                OutlinedButton({
                    if(action.name.endsWith("LIST") || action==Op.VERSION || action==Op.LOGIN_STATUS) manage(action)
                    else ask("Sol Next · "+action.name+"\n"+value+"\n"+extra) {
                        if(action==Op.MCP_ADD && stdio) launch {
                            val args=Json.parseToJsonElement(extra).jsonArray.map { it.jsonPrimitive.content }
                            notifyLine(service.addMcpStdio(value,args,true,::notifyLine).output)
                        } else manage(action,value,extra)
                    }
                },enabled=pending==null){ Text("Sol Next · "+action.name.lowercase().replace('_',' ')) }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
    if(confirmed!=null) AlertDialog(onDismissRequest={confirmed=null},title={Text(solUi("确认"))},text={Text(confirmation)},
        confirmButton={TextButton({val next=confirmed;confirmed=null;next?.invoke()}){Text(solUi("确认"))}},
        dismissButton={TextButton({confirmed=null}){Text(solUi("取消"))}})
}
