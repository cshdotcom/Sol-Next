package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import ai.sol.next.i18n.solUi
import ai.sol.next.core.graph.SolDeskTools
import ai.sol.next.core.graph.ResumePlan
import ai.sol.next.personal.AssistantMemory
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolMissionSheet(app:SolNextApp,initial:String,onDismiss:()->Unit,onSubmit:(String)->Unit,
                    onNavigate:(String)->Unit,onDesktop:(String)->Unit) {
    val account by app.auth.account.collectAsState()
    val entryUid=remember { account?.uid }
    val thread=remember { app.conversations.activeThread().id }
    if(account?.uid!=entryUid || thread!=app.conversations.activeThread().id) {
        LaunchedEffect(Unit){onDismiss()}
        return
    }
    var tab by remember { mutableStateOf(initial) }
    var diagnostics by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled=diagnostics) { diagnostics=false }
    val tabs=listOf("desk" to "任务","memory" to "助理","tools" to "工具","skills" to "技能","touch" to "触控")
    OrbitWorkSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(horizontal=18.dp).navigationBarsPadding().imePadding()
            .testTag("sol-task-center"),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(ai.sol.next.i18n.SolLabels.show("任务中心"),OrbitIconKind.CLOCK,Modifier.weight(1f))
                TextButton({onNavigate("results")},modifier=Modifier.widthIn(max=140.dp)) {
                    OrbitIcon(OrbitIconKind.FILE,MaterialTheme.colorScheme.primary,16.dp)
                    Spacer(Modifier.width(5.dp))
                    Text(ai.sol.next.i18n.SolLabels.show("成果与版本"))
                }
            }
            WorkTabs(tabs.map {solUi(it.second)},tabs.indexOfFirst {it.first==tab}.coerceAtLeast(0)) {diagnostics=false;tab=tabs[it].first}
            key(tab, diagnostics) {
                val scroll=rememberScrollState()
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom=20.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    if (diagnostics) {
                        SolDeviceHealthPanel(app) { diagnostics=false }
                    } else {
                        if(tab=="tools" || tab=="touch") DeviceHealthEntry { diagnostics=true }
                        when(tab) {
                            "memory" -> MemoryPanel(app,onNavigate)
                            "tools" -> ToolPanel(app,onNavigate,onDesktop)
                            "skills" -> SkillPanel(app,onSubmit,scroll)
                            "touch" -> TouchPanel(app) {onNavigate("screens")}
                            else -> MissionsPanel(app,thread,onNavigate,onSubmit,onDesktop)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Actions(content:@Composable ()->Unit) = WorkActions(content)

@Composable private fun MissionsPanel(app:SolNextApp,thread:String,onNavigate:(String)->Unit,
                                      onSubmit:(String)->Unit,onDesktop:(String)->Unit) {
    val turn by app.session.liveTurn.collectAsState()
    val paused by app.session.paused.collectAsState()
    val reports by app.reportArchive.reports.collectAsState()
    val records by app.vscreenPool.teamMemory.entries.collectAsState()
    val active=turn?.takeIf { it.active && it.threadId==thread }
    val mine=records.filter { it.thread==app.vscreenPool.teamMemory.scopeId(thread) }
    val recent=mine.groupBy { it.batch }.values.firstOrNull { it.size>=2 }.orEmpty()
    var detail by remember { mutableStateOf("") }
    val scope=rememberCoroutineScope()
    WorkPanel(toned=true) {
        Text(solUi("当前会话"),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
        if(active!=null) {
            Text(active.intentText.take(120),fontSize=18.sp,lineHeight=25.sp,fontWeight=FontWeight.SemiBold)
            Text(solUi(active.statusHint),style=MaterialTheme.typography.bodyMedium)
            val progress=active.liveProgress
            if(progress!=null) {
                Text("${progress.currentStepIndex}/${progress.totalStepsEstimate} · ${progress.currentActionSummary}")
                if(progress.totalStepsEstimate>0) LinearProgressIndicator(
                    progress={ (progress.currentStepIndex.toFloat()/progress.totalStepsEstimate).coerceIn(0f,1f) },
                    modifier=Modifier.fillMaxWidth())
            }
            Actions {
                OutlinedButton({
                    if(app.session.liveTurn.value?.id==active.id) {
                        if(paused) app.session.resumeExecution() else app.session.pauseExecution()
                    }
                }) { Text(solUi(if(paused)"继续" else "暂停本任务")) }
                if(app.session.canReduceBatch(active.id)) OutlinedButton({app.session.reduceBatch(active.id)}) { Text(ai.sol.next.i18n.SolLabels.show("剩余改单屏")) }
                TextButton({onNavigate("screens")}) { Text(ai.sol.next.i18n.SolLabels.show("查看各屏")) }
            }
        } else {
            Button({onNavigate("capabilities")},modifier=Modifier.fillMaxWidth()) {
                OrbitIcon(OrbitIconKind.PLAY,MaterialTheme.colorScheme.onPrimary,16.dp)
                Spacer(Modifier.width(8.dp))
                Text(solUi("帮我完成"))
            }
        }
    }
    if(active!=null) WorkEntry(solUi("帮我完成"),"",OrbitIconKind.PLAY){onNavigate("capabilities")}
    WorkGrid(listOf("codex","steps")) { destination->
        if(destination=="codex") WorkEntry(solUi("Sol Next 助手"),"",OrbitIconKind.BRAIN){onNavigate("codex")}
        else WorkEntry(solUi("执行与教学"),"",OrbitIconKind.LAYERS){onNavigate("steps")}
    }
    if(recent.isNotEmpty()) {
        val ok=recent.count { it.state=="done" }
        WorkSection(solUi("最近协作记录 · 已核验 $ok/${recent.size}"))
        LinearProgressIndicator(progress={ok.toFloat()/recent.size},modifier=Modifier.fillMaxWidth())
        recent.sortedBy { it.at }.forEach { row ->
            val status=when(row.state) {
                "done" -> "已核验"
                "running" -> "执行中"
                "cancelled" -> "已取消"
                "interrupted" -> "已中断"
                else -> "待核验"
            }
            Text("${solUi(status)} · ${row.goal.take(100)}")
            val info=row.result.ifBlank { row.progress }
            if(info.isNotEmpty()) Text(info.take(300),style=MaterialTheme.typography.bodySmall)
        }
        val ids=recent.map { it.goal }
        val retry=ResumePlan.recover(recent,recent.first().thread,ids,System.currentTimeMillis())
        if(active==null && retry.isNotEmpty()) {
            Button({
                scope.launch {
                    val latest=withContext(Dispatchers.IO) { app.vscreenPool.teamMemory.pending(thread) }
                    if(latest==retry && app.bgHelper.connected.value && app.settings.backgroundVirtualDisplay.value &&
                        app.conversations.activeThread().id==thread && !app.session.isActiveTaskRunning())
                        onSubmit("只重试未完成项")
                    else Toast.makeText(app,ai.sol.next.i18n.SolLabels.show("请检查当前会话、待处理项和虚拟屏连接"),Toast.LENGTH_SHORT).show()
                }
            }) { Text(solUi("只补做 ${retry.size} 项独立查询")) }
        }
    }
    val rows=reports.filter { it.threadId==thread }.sortedByDescending { it.updatedAtMs }.take(24)
    WorkSection(solUi("任务报告 · ${rows.size}"))
    if(rows.isEmpty()) WorkPanel {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            OrbitIcon(OrbitIconKind.FILE,MaterialTheme.colorScheme.primary,22.dp)
            Text(ai.sol.next.i18n.SolLabels.show("完成任务后，可在这里核对报告、归档或准备电脑接力。"),
                color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodyMedium)
        }
    }
    rows.forEach { row ->
        val state=if(row.partial)"部分完成" else if(row.verified)"已核验" else "待核验"
        val action=solUi(if(detail==row.id)"收起" else "查看报告与交付")
        WorkEntry(row.title.take(80),solUi(state)+" · "+DateFormat.getDateTimeInstance().format(Date(row.updatedAtMs))+"\n"+action,
            if(row.verified && !row.partial)OrbitIconKind.CHECK else OrbitIconKind.FILE) {
            detail=if(detail==row.id)"" else row.id
        }
        if(detail==row.id) {
            Text(row.reportText.take(6000))
            Actions {
                OutlinedButton({scope.launch {
                    val saved=withContext(Dispatchers.IO) { runCatching {
                        val text="$state\n${row.title}\n\n${row.reportText}"
                        app.fileAssistant.saveBytes("docs","任务报告","txt",text.toByteArray(),"text/plain","任务 ${row.id} · $state",false)
                    }.getOrNull() }
                    Toast.makeText(app,if(saved!=null)"已保存到成果中心" else "未能保存",Toast.LENGTH_SHORT).show()
                }}) { Text(ai.sol.next.i18n.SolLabels.show("存到成果中心")) }
                OutlinedButton({onDesktop(SolDeskTools.handoff(row.id,row.title,row.verified,row.partial,row.reportText))}) { Text(ai.sol.next.i18n.SolLabels.show("起草电脑交接单")) }
            }
            Text(ai.sol.next.i18n.SolLabels.show("交接单包含任务编号和摘要，打开电脑面板后可以编辑，确认发送前不会传给电脑。"),style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun MemoryPanel(app:SolNextApp,onNavigate:(String)->Unit) {
    val owner by app.auth.account.collectAsState()
    var rows by remember(owner?.uid) { mutableStateOf<List<AssistantMemory.Entry>>(emptyList()) }
    var refresh by remember { mutableIntStateOf(0) }
    var command by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(owner?.uid,refresh) {
        rows=withContext(Dispatchers.IO) { runCatching { AssistantMemory.activeEntries(app) }.getOrDefault(emptyList()) }
    }
    fun execute(text:String) {
        if(busy) return
        busy=true
        scope.launch {
            try {
                message=AssistantMemory.reply(app,text) ?: "请按示例输入记忆、提醒或待办指令。"
                refresh++
            } finally {busy=false}
        }
    }
    WorkSection(ai.sol.next.i18n.SolLabels.show("个人记忆与提醒"))
    ai.sol.next.personal.FollowUpEntry(app) { onNavigate("followups") }
    Actions {
        listOf("限期记忆" to "记住工作出行记忆7天：","提醒" to "30分钟后提醒我","待办" to "添加待办：").forEach { (label,prefix)->
            OutlinedButton({command=prefix}) { Text(solUi(label)) }
        }
        TextButton({onNavigate("notice")}) { Text(ai.sol.next.i18n.SolLabels.show("通知转待办")) }
    }
    OutlinedTextField(command,{command=it.take(600)},label={Text(ai.sol.next.i18n.SolLabels.show("输入或修改指令"))},modifier=Modifier.fillMaxWidth())
    Actions {
        Button({execute(command)},enabled=!busy && command.isNotBlank()) {Text(ai.sol.next.i18n.SolLabels.show("执行本机指令"))}
        TextButton({refresh++;message=""}) { Text(ai.sol.next.i18n.SolLabels.show("刷新")) }
    }
    if(message.isNotEmpty()) Text(solUi(message))
    Text(ai.sol.next.i18n.SolLabels.show("使用时请写明“参考工作出行记忆，…”。到期后不再引用。"),style=MaterialTheme.typography.bodySmall)
    rows.filterNot { it.done }.forEach { row ->
        HorizontalDivider()
        Text(row.text)
        val date=row.dueAt.takeIf { it>0 } ?: row.expiresAt
        Text(row.scope+" · "+if(date>0) DateFormat.getDateTimeInstance().format(Date(date)) else solUi("长期有效"),
            style=MaterialTheme.typography.labelMedium)
        Actions {
            when(row.kind) {
                "memory" -> {
                    TextButton({command="纠正记忆：${row.id}；${row.text}"}) { Text(ai.sol.next.i18n.SolLabels.show("编辑")) }
                    TextButton({command="撤回记忆：${row.id}"}) { Text(ai.sol.next.i18n.SolLabels.show("准备撤回")) }
                }
                "todo" -> TextButton({execute("完成待办：${row.id}")}) { Text(ai.sol.next.i18n.SolLabels.show("完成待办")) }
                else -> {
                    TextButton({execute("延后提醒：${row.id}；30分钟")}) { Text(ai.sol.next.i18n.SolLabels.show("延后 30 分钟")) }
                    TextButton({execute("完成提醒：${row.id}")}) { Text(ai.sol.next.i18n.SolLabels.show("完成提醒")) }
                }
            }
        }
    }
}

@Composable private fun ToolPanel(app:SolNextApp,onNavigate:(String)->Unit,onDesktop:(String)->Unit) {
    val bridge by app.desktopBridge.state.collectAsState()
    val plugins by app.universalPlugins.persisted.collectAsState()
    val mcp by app.mcpA2aStore.state.collectAsState()
    val files by app.fileAssistant.files.collectAsState()
    val slotState by app.vscreenPool.snapshot.collectAsState()
    val helper by app.bgHelper.connected.collectAsState()
    WorkSection(ai.sol.next.i18n.SolLabels.show("工具与设备"))
    val links=listOf(
        Triple("duty","消息值守","客服草稿、脚本规则与人工接管"),
        Triple("capabilities","帮我完成","插件、工具与技能"),
        Triple("codex","Sol Next 助手","与 Sol Next 对话，生成可以审核的步骤"),
        Triple("steps","执行与教学","逐步执行，保存并复用已审核的流程"),
        Triple("results","成果与版本","${files.size} 份文件 · 版本、来源、CSV 核对"),
        Triple("trip","行程改期","对照旧日期和新日期，检查受影响的行程"),
        Triple("notice","通知转待办","粘贴通知，核对变更后更新待办"),
        Triple("screens","虚拟屏","${slotState.slots.size} 块屏 · 辅助服务"+if(helper)"已连接" else "未连接"),
        Triple("browser","内置浏览器","网页正文和表格可另存到成果中心"),
        Triple("desktop","手机与电脑","${bridge.pairedMachines.size} 台已配对 · "+if(bridge.online)"在线" else "离线"),
        Triple("plugins","插件与连接","${plugins.customPlugins.size} 个自定义插件 · ${mcp.mcpServers.size} 个 MCP 服务 · ${mcp.a2aPeers.size} 个协作端")
    )
    val pack by ai.sol.next.i18n.SolLanguagePacks.progress.collectAsState()
    val lang=ai.sol.next.i18n.LocalSolLanguage.current
    if(!lang.code.startsWith("zh")) {
        Text("${lang.toLocale().getDisplayName(lang.toLocale())} · ${pack.phase} · ${pack.count}")
        if(pack.phase!="ready") OutlinedButton({ai.sol.next.i18n.SolLanguagePacks.activate(app,lang,allowMobile=true)}) {
            Text(if(lang.code=="ru") "Загрузить языковой пакет через мобильную сеть" else "Download offline UI language pack using mobile data")
        }
    }
    WorkGrid(links) { (id,label,body) ->
        val icon=when(id) {
            "duty" -> OrbitIconKind.CHAT_BACK
            "capabilities" -> OrbitIconKind.LAYERS
            "codex" -> OrbitIconKind.BRAIN
            "steps" -> OrbitIconKind.PLAY
            "results" -> OrbitIconKind.FILE
            "trip" -> OrbitIconKind.EDIT
            "notice" -> OrbitIconKind.CLOCK
            "screens" -> OrbitIconKind.VIRTUAL_PHONE
            "browser" -> OrbitIconKind.SEARCH
            "desktop" -> OrbitIconKind.POP_OUT
            else -> OrbitIconKind.TOOLS
        }
        WorkEntry(solUi(label),solUi(body),icon) {
            if(id=="desktop") onDesktop("") else onNavigate(id)
        }
    }
}

private fun starterIcon(id:String)=when(id) {
    "price-compare" -> OrbitIconKind.SEARCH
    "trip-change" -> OrbitIconKind.EDIT
    "monthly-expenses" -> OrbitIconKind.FILE
    "web-evidence" -> OrbitIconKind.POP_OUT
    "service-handoff" -> OrbitIconKind.CHAT_BACK
    "meeting-actions" -> OrbitIconKind.CHECK
    "code-review" -> OrbitIconKind.TOOLS
    "file-integrity" -> OrbitIconKind.LAYERS
    "screen-task" -> OrbitIconKind.VIRTUAL_PHONE
    "cross-language" -> OrbitIconKind.COPY
    "long-reminder" -> OrbitIconKind.CLOCK
    else -> OrbitIconKind.PLAY
}

/** Pure matching rules shared by the review UI and regression tests. Values are literal, never re-evaluated. */
internal object SkillReuseReview {
    private val token=Regex("""\{\{\s*([\p{L}\p{N}_ .-]{1,48})\s*}}|\$\{([\p{L}\p{N}_ .-]{1,48})}""")
    fun parameters(text:String)=token.findAll(text).map { (it.groups[1]?.value ?: it.groups[2]!!.value).trim() }.distinct().toList()
    fun render(text:String,values:Map<String,String>)=token.replace(text) {
        values[(it.groups[1]?.value ?: it.groups[2]!!.value).trim()]?.takeIf(String::isNotBlank) ?: it.value
    }
    data class Installed(val name:String,val pkg:String)
    fun matches(query:String,apps:List<Installed>)=apps.filter {
        it.pkg.equals(query.trim(),true) || it.name.equals(query.trim(),true)
    }.distinctBy { it.pkg }
    fun requests(text:String)=text.split(',', '，', '\n').map {it.trim()}.filter {it.isNotEmpty()}.distinct()
}

@Composable private fun SkillPanel(app:SolNextApp,onSubmit:(String)->Unit,scroll:ScrollState) {
    val lang=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun tr(zh:String,en:String,ru:String)=when(lang){"ru"->ru;"en"->en;else->solUiLabel(zh)}
    val recipes=remember { app.skillRecipes.listRecipes() }
    var starters by remember {mutableStateOf<List<SolStarterSkills.Entry>>(emptyList())}
    var singleTask by remember {mutableStateOf(true)}
    val store=remember {ai.sol.next.session.SolStepExecutionStore(app)}
    val scope=rememberCoroutineScope()
    val owner=remember {app.auth.account.value?.uid}
    val thread=remember {app.conversations.activeThread().id}
    fun current()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
    var taught by remember {mutableStateOf<List<ai.sol.next.core.graph.TaughtSkill>>(emptyList())}
    var apps by remember {mutableStateOf<List<SkillReuseReview.Installed>>(emptyList())}
    var appsReady by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var query by remember {mutableStateOf("")}
    var selected by remember {mutableStateOf("")}
    var title by remember {mutableStateOf("")}
    var draft by remember {mutableStateOf("")}
    var appNames by remember {mutableStateOf("")}
    var values by remember {mutableStateOf<Map<String,String>>(emptyMap())}
    var reviewed by remember {mutableStateOf(false)}
    var studio by remember {mutableStateOf(false)}
    var usesScreen by remember {mutableStateOf(false)}
    val helper by app.bgHelper.connected.collectAsState()
    val enabled by app.settings.backgroundVirtualDisplay.collectAsState()
    LaunchedEffect(store) {
        try {
            val bundled=withContext(Dispatchers.IO) {app.assets.open("sol_starter_skills.json").bufferedReader().use {SolStarterSkills.parse(it.readText())}}
            if(current())starters=bundled
            val library=store.library();if(current())taught=library.skills
            if(library.errors.isNotEmpty())message=tr("部分技能无法读取，原文件保留。","Some skills could not be read; originals are retained.","Некоторые навыки не прочитаны. Исходные файлы сохранены.")
            val installed=withContext(Dispatchers.IO) {
                val intent=android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                app.packageManager.queryIntentActivities(intent,0).map {
                    SkillReuseReview.Installed(it.loadLabel(app.packageManager).toString(),it.activityInfo.packageName)
                }.distinctBy {it.pkg}.sortedBy {it.name}
            }
            if(current()){apps=installed;appsReady=true}
        } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
        catch(error:Exception){message=tr("无法完成本地检查，请重新打开。","Local checks failed. Please reopen this panel.","Локальная проверка не удалась. Откройте панель снова.")}
    }
    fun choose(id:String,name:String,text:String,screen:Boolean,wholeGoal:Boolean=true) {
        singleTask=wholeGoal
        selected=id;title=name;draft=text;values=emptyMap();appNames="";reviewed=false;usesScreen=screen;message=""
    }
    LaunchedEffect(selected) {if(selected.isNotBlank())scroll.scrollTo(0)}
    if(selected.isBlank()) {
        WorkSearch(query,{query=it},solUi("搜索技能或用途"))
        val templates=starters.filter {it.name(lang).contains(query,true)||it.summary(lang).contains(query,true)||it.title.contains(query,true)}
        val stored=recipes.filter {it.title.contains(query,true)||it.subtitle.contains(query,true)||
            it.builtIn && (solUiLabel(it.title).contains(query,true) || solUiLabel(it.subtitle).contains(query,true))}
        val recorded=taught.filter {it.name.contains(query,true)}
        if(templates.isNotEmpty()) {
            WorkSection(tr("本地实用模板","Ready-to-use templates","Готовые шаблоны"),templates.size)
            WorkGrid(templates) { item->
                WorkEntry(item.name(lang),item.summary(lang),starterIcon(item.id)) {
                    choose("starter_"+item.id,item.name(lang),item.prompt,item.vscreen)
                }
            }
        }
        if(stored.isNotEmpty()) {
            WorkSection(tr("已有与导入技能","Saved and imported skills","Сохраненные и импортированные навыки"),stored.size)
            WorkGrid(stored) { item->
                WorkEntry(if(item.builtIn)solUi(item.title) else item.title,
                    if(item.builtIn)solUi(item.subtitle) else item.subtitle,
                    if(item.usesVirtualScreen)OrbitIconKind.VIRTUAL_PHONE else OrbitIconKind.GEM) {
                    choose(item.id,item.title,item.promptTemplate,item.usesVirtualScreen)
                }
            }
        }
        if(recorded.isNotEmpty()) {
            WorkSection(tr("录制与修订技能","Recorded and revised skills","Записанные и исправленные навыки"),recorded.size)
            WorkGrid(recorded) { item->
                WorkEntry(item.name,tr("共 ${item.instructions.size} 步","${item.instructions.size} steps","Шагов — ${item.instructions.size}"),OrbitIconKind.HISTORY) {
                    choose(item.id,item.name,item.instructions.joinToString("\n"),false,false)
                }
            }
        }
        if(query.isNotBlank() && templates.isEmpty() && stored.isEmpty() && recorded.isEmpty())
            WorkPanel {Text(tr("没有匹配的技能","No matching skills","Подходящих навыков нет"))}
    } else TextButton({selected="";studio=false}) {
        OrbitIcon(OrbitIconKind.GRID_LIBRARY,MaterialTheme.colorScheme.primary,16.dp)
        Spacer(Modifier.width(8.dp))
        Text(tr("返回技能列表","Back to skills","К списку навыков"))
    }
    if(selected.isNotBlank()) {
        WorkSection(title)
        recipes.firstOrNull {it.id==selected}?.let {Text("${it.author} · ${it.recommendedMode}",style=MaterialTheme.typography.labelMedium)}
        OutlinedTextField(title,{title=it.take(80);reviewed=false},label={Text(tr("版本名称","Version name","Название версии"))},modifier=Modifier.fillMaxWidth())
        Text(if(singleTask)tr("配方作为完整目标审核与执行，保留条件和验收。用 {{参数名}} 标记需要填写的内容。",
            "Review this recipe as one complete goal, including conditions and acceptance checks. Fill {{parameters}} below.",
            "Рецепт проверяется как единая цель вместе с условиями и критериями. Заполните {{параметры}} ниже.") else tr("每行一个动作，可修复旧按钮或失效步骤。用 {{参数名}} 或 ${'$'}{参数名} 标记复用参数。",
            "One action per line. Edit outdated actions. Use {{name}} or ${'$'}{name} for reusable parameters.",
            "Один шаг на строку. Исправьте устаревшие действия. Параметры обозначайте {{имя}} или ${'$'}{имя}."),style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(draft,{draft=it.take(12000);reviewed=false},label={Text(tr("指令与动作","Instructions and actions","Инструкции и действия"))},modifier=Modifier.fillMaxWidth(),minLines=3,maxLines=8)
        val checks=SolDeskTools.readiness(usesScreen,helper,enabled,app.hasConfiguredModelApi(),false)
        checks.forEach {Text(solUi(it),style=MaterialTheme.typography.bodySmall)}
        val keys=SkillReuseReview.parameters(draft)
        keys.forEach {name->OutlinedTextField(values[name].orEmpty(),{values=values+(name to it.take(2000));reviewed=false},label={Text(name)},modifier=Modifier.fillMaxWidth())}
        OutlinedTextField(appNames,{appNames=it;reviewed=false},label={Text(tr("目标应用名或包名，可选，逗号分隔","Target app name or package, optional, comma-separated","Приложения или пакеты, необязательно, через запятую"))},modifier=Modifier.fillMaxWidth())
        val requests=SkillReuseReview.requests(appNames)
        val matched=requests.associateWith {SkillReuseReview.matches(it,apps)}
        matched.forEach {(name,matches)->
            Text(when(matches.size){
                1->"$name → ${matches.single().pkg}"
                0->"$name · "+tr("未检测到，请检查安装情况或包名","Not detected; check installation or package name","Не найдено. Проверьте установку или имя пакета")
                else->"$name · "+tr("匹配多个应用，请填写具体包名","Multiple matches; enter the exact package","Несколько совпадений. Укажите точный пакет")+"\n"+matches.joinToString("\n"){it.pkg}
            },style=MaterialTheme.typography.bodySmall)
        }
        val executionSteps=SkillTemplateExecution.steps(draft,values,singleTask)
        val materialized=executionSteps.joinToString("\n")
        val ready=materialized.isNotBlank() && title.isNotBlank() && SkillTemplateExecution.ready(draft,values) &&
            (requests.isEmpty() || appsReady && matched.values.all {it.size==1}) && (!usesScreen || helper && enabled)
        Text(tr("应用匹配仅核对本机可见的安装项。界面、账号及工具可用性会在执行时核对，遇到歧义先询问。",
            "App checks cover locally visible installations. Screen, account and tool compatibility must be checked during execution; ambiguities require clarification.",
            "Проверяются видимые установленные приложения. Экран, учетная запись и инструменты проверяются при выполнении. При неоднозначности нужен ответ."),style=MaterialTheme.typography.bodySmall)
        WorkSection(tr("本次预览","Preview this run","Предпросмотр запуска"))
        WorkPanel(toned=true) {Text(materialized,style=MaterialTheme.typography.bodyMedium)}
        Row(verticalAlignment=Alignment.CenterVertically) {
            Checkbox(reviewed,{reviewed=it},enabled=ready)
            Text(tr("我已核对本次参数与目标应用","I checked these parameters and target apps","Я проверил параметры и приложения"))
        }
        Actions {
            Button({if(current() && ready && reviewed)studio=true},enabled=ready && reviewed && !busy) {Text(tr("审核并逐步执行","Review and run steps","Проверить и выполнить шаги"))}
            OutlinedButton({
                if(current() && !busy && title.isNotBlank() && draft.isNotBlank()) {
                    busy=true
                    scope.launch {
                        try {
                            val id=java.util.UUID.randomUUID().toString()
                            val revision=ai.sol.next.core.graph.TaughtSkill(id,store.ownerScope(),title+" · "+id.take(8),SkillTemplateExecution.steps(draft,emptyMap(),singleTask))
                            store.saveSkill(revision);val saved=store.loadSkill(id)
                            check(saved==revision)
                            if(current()){taught=store.library().skills;message=tr("新版本已保存并读回核对，原版本保留。","New version saved and read back; original retained.","Новая версия сохранена и проверена чтением. Оригинал сохранен.")}
                        } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                        catch(error:Exception){message=tr("未能核验保存结果，请刷新检查。","Could not verify the save. Reopen to check.","Не удалось проверить сохранение. Откройте снова для проверки.")}
                        finally{busy=false}
                    }
                }
            },enabled=!busy && title.isNotBlank() && draft.isNotBlank()) {Text(tr("保存为新技能版本","Save as a new skill version","Сохранить новую версию навыка"))}
        }
        if(studio) {
            val appConstraint=matched.values.mapNotNull {it.singleOrNull()}.takeIf {it.isNotEmpty()}?.joinToString(", "){SkillTemplateExecution.singleInstruction("${it.name} (${it.pkg})")}
            val steps=executionSteps.map {line->
                if(appConstraint==null)line else line+" · "+tr("目标应用仅限 $appConstraint，应用多义或不可用时先询问。","Use only $appConstraint. Ask if unavailable or ambiguous.","Используйте только $appConstraint. Уточните, если приложение недоступно или неоднозначно.")
            }
            SolStepStudioSheet(app,title,steps,{studio=false},allowTemplate=false)
        }
    }
    if(message.isNotBlank())Text(message,color=MaterialTheme.colorScheme.primary)
}

private fun solUiLabel(text:String)=ai.sol.next.i18n.SolLabels.show(text)

@Composable private fun TouchPanel(app:SolNextApp,onScreens:()->Unit) {
    val frame by app.vscreenPool.snapshot.collectAsState()
    ai.sol.next.os.PersonalTouchPanel(app)
    WorkSection(ai.sol.next.i18n.SolLabels.show("虚拟屏画面"))
    frame.slots.filter {app.vscreenPool.controlKey(it.id)!=null}.forEach {
        Text(solUi("${it.title} · ${it.frameWidth} × ${it.frameHeight} · 帧序号 ${it.frameVersion}"))
        Text(if(it.isSecureProtected)solUi("受保护画面") else "${it.status} · ${it.lastStep.take(60)}")
    }
    TextButton(onScreens) {Text(ai.sol.next.i18n.SolLabels.show("查看虚拟屏"))}
}
