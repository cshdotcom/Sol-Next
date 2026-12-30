package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.bridge.DesktopCliKind
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.i18n.SolI18n
import ai.sol.next.plugins.SolQrCodeUtil
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The remote guide, workbench and terminal follow the active chat theme. */
internal fun remoteDesktopColors(dark: Boolean): ColorScheme {
    val paper = if (dark) Color(0xFF1E1E1E) else Color.White
    val ink = if (dark) Color(0xFFF2F2F2) else Color(0xFF202020)
    val muted = if (dark) Color(0xFFB6B6B6) else Color(0xFF616161)
    val fill = if (dark) Color(0xFF292929) else Color(0xFFF7F7F7)
    val selected = if (dark) Color(0xFF383838) else Color(0xFFEDEDED)
    val line = if (dark) Color(0xFF414141) else Color(0xFFE1E1E1)
    return (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = ink, onPrimary = paper, primaryContainer = selected, onPrimaryContainer = ink,
        secondary = muted, onSecondary = paper, secondaryContainer = selected, onSecondaryContainer = ink,
        background = paper, onBackground = ink, surface = paper, onSurface = ink,
        surfaceVariant = fill, onSurfaceVariant = muted, surfaceTint = Color.Transparent,
        surfaceContainerLowest = paper, surfaceContainerLow = paper, surfaceContainer = fill,
        surfaceContainerHigh = fill, surfaceContainerHighest = selected,
        outline = if (dark) Color(0xFF686868) else Color(0xFFB9B9B9), outlineVariant = line,
    )
}

private data class DesktopDispatch(val machineId:String,val machine:String,val workspace:String,val cli:DesktopCliKind,val text:String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolDesktopWorkbench(app:SolNextApp,isDark:Boolean,onDismiss:()->Unit,onOpenGitHub:()->Unit,
                                 onStartVoice:()->Unit,initialDraft:String) {
    val state by app.desktopBridge.state.collectAsState()
    val language by app.settings.appLanguage.collectAsState()
    val account by app.auth.account.collectAsState()
    val journal=remember(account?.uid) { runCatching { DesktopHandoffJournal(app) }.getOrNull() }
    var records by remember(account?.uid) { mutableStateOf<List<org.json.JSONObject>>(emptyList()) }
    var dispatching by remember { mutableStateOf(false) }
    LaunchedEffect(journal,state.lines.lastOrNull()?.id,state.online) {
        records=withContext(Dispatchers.IO) { runCatching { journal?.list().orEmpty() }.getOrDefault(emptyList()) }
    }
    val code=SolI18n.resolveForContext(app,language).code
    fun l(zh:String,en:String,ru:String)=when {code.startsWith("zh")->zh;code.startsWith("ru")->ru;else->en}
    fun clean(s:String)=SolPrivacyRedactor.redactStrict(s)
    val scope=rememberCoroutineScope()
    var tab by remember {mutableIntStateOf(if(state.activeMachine==null)2 else 0)}
    val owner = account?.uid
    val machineId = state.activeMachine?.machineId
    var draft by remember(initialDraft, owner){mutableStateOf(initialDraft)}
    var reviewTarget by remember(initialDraft, owner){mutableStateOf<DesktopReviewTarget?>(null)}
    var workspace by remember(state.activeMachineId){mutableStateOf(state.cwd.ifBlank {state.activeMachine?.defaultWorkspace.orEmpty()})}
    var pair by remember{mutableStateOf("")}
    var message by remember(owner,machineId){mutableStateOf("")}
    var pending by remember(owner,machineId){mutableStateOf<DesktopDispatch?>(null)}
    var disconnect by remember{mutableStateOf<PairedDesktopRecord?>(null)}
    var git by remember(owner,machineId){mutableStateOf("")}
    var gitWorkspace by remember(owner,machineId){mutableStateOf("")}
    var gitReceipt by remember(owner,machineId){mutableStateOf("")}
    var gitBusy by remember(owner,machineId){mutableStateOf(false)}
    fun resolvedWorkspace(live:DesktopBridgeUiState) = workspace.trim().ifBlank {
        live.cwd.ifBlank { live.activeMachine?.defaultWorkspace.orEmpty() }.trim()
    }
    fun liveTarget():DesktopReviewTarget {
        val live = app.desktopBridge.state.value
        return DesktopReviewTarget(app.auth.account.value?.uid, live.activeMachine?.machineId, resolvedWorkspace(live))
    }
    val targetChanged = l("电脑或目录已变化，请重新读取变更并核对草稿。",
        "Computer or directory changed. Read changes again and check the draft.",
        "Компьютер или каталог изменился. Обновите изменения и проверьте черновик.")
    var sideBySide by remember{mutableStateOf(false)}
    var onlyErrors by remember{mutableStateOf(false)}
    val colorScheme = remember(isDark) { remoteDesktopColors(isDark) }
    fun copy(value:String) {
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("Sol",clean(value)))
        message=l("已复制脱敏内容","Redacted content copied","Содержимое скопировано без секретов")
    }
    fun queryGit(op:String) {
        val machine=state.activeMachine ?: return
        if (gitBusy || op !in setOf("git_status", "git_diff")) return
        val target=resolvedWorkspace(state)
        val requested=DesktopReviewTarget(owner,machine.machineId,target)
        gitBusy=true
        message=l("等待电脑返回 Git 数据…","Waiting for Git data from the computer…","Ожидаем данные Git с компьютера…")
        scope.launch {
            try {
                if (requested != liveTarget()) { message = targetChanged; return@launch }
                val reply = withContext(Dispatchers.IO) { app.desktopBridge.queryGit(requested, op) }
                if (requested != liveTarget()) { message = targetChanged; return@launch }
                if (reply == null) {
                    message=l("尚未收到本次查询回执，旧结果保留","No reply for this query yet. Previous results are retained.","Ответ ещё не получен. Предыдущий результат сохранён.")
                    return@launch
                }
                if (!reply.succeeded) {
                    message = clean(reply.stderr.ifBlank { reply.stdout }.take(300)).ifBlank {
                        l("电脑返回 Git 查询失败","Git query failed on the computer","Ошибка запроса Git на компьютере")
                    }
                    return@launch
                }
                val redacted = withContext(Dispatchers.Default) {
                    val empty = l("本次查询没有输出","No output for this query","Нет вывода по запросу")
                    clean(reply.summary(262144, empty))
                }
                if (requested == liveTarget()) {
                    git=redacted;gitWorkspace=target;gitReceipt=reply.commandId;message=""
                } else message=targetChanged
            } catch(e:kotlinx.coroutines.CancellationException) {
                throw e
            } catch(_:Exception) {
                message=l("查询未完成，请检查电脑连接","Query did not finish. Check the connection.","Запрос не завершён. Проверьте подключение.")
            } finally {gitBusy=false}
        }
    }
    val scan=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {uri->
        if(uri!=null)scope.launch {
            val decoded=withContext(Dispatchers.IO){SolQrCodeUtil.decodeQrFromUri(app,uri)}
            if(decoded?.startsWith("solbridge://")==true || decoded?.startsWith("solnext://")==true) {
                pair=decoded.orEmpty()
                message=l("链接已识别，请确认配对","Link recognized. Confirm pairing.","Ссылка распознана. Подтвердите сопряжение.")
            } else message=l("未识别到配对链接","No pairing link detected","Ссылка сопряжения не найдена")
        }
    }
    MaterialTheme(colorScheme=colorScheme) {
        ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
            containerColor=colorScheme.surface,contentColor=colorScheme.onSurface,
            shape=RoundedCornerShape(topStart=20.dp,topEnd=20.dp)) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(l("代码工作台","Coding workspace","Рабочая среда"),fontSize=20.sp,lineHeight=26.sp,fontWeight=FontWeight.SemiBold)
                        Text(state.activeMachine?.machineName ?: l("连接你的电脑","Connect your computer","Подключите компьютер"),
                            style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick=onDismiss){Text(l("完成","Done","Готово"))}
                }
                Row(Modifier.padding(horizontal=16.dp).horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick={app.desktopBridge.refreshStatus()},label={Text(
                        if(state.online) l("在线 · 加密连接","Online · encrypted","В сети · шифрование") else l("离线 · 刷新","Offline · refresh","Не в сети · обновить"))})
                    AssistChip(onClick={},enabled=false,label={Text(if(state.busy)l("电脑正在执行","Computer is running","Выполняется на компьютере")
                        else l("等待任务","Ready for a task","Ожидание задачи"))})
                }
                TabRow(selectedTabIndex=tab,containerColor=colorScheme.surface,contentColor=colorScheme.onSurface) {
                    listOf(l("工作台","Workspace","Работа"),l("变更","Changes","Изменения"),l("连接","Connections","Подключения")).forEachIndexed {i,t->
                        Tab(selected=tab==i,onClick={tab=i},text={Text(t,fontWeight=if(tab==i) FontWeight.SemiBold else FontWeight.Normal,
                            color=if(tab==i) colorScheme.onSurface else colorScheme.onSurfaceVariant)})
                    }
                }
                if(message.isNotBlank()) Surface(color=MaterialTheme.colorScheme.secondaryContainer,modifier=Modifier.fillMaxWidth()) {
                    Text(message,modifier=Modifier.padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.bodySmall)
                }
                Crossfade(targetState=tab,label="desktop-tab",modifier=Modifier.weight(1f)) {page->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        if(page!=2) {
                            OutlinedTextField(value=workspace,onValueChange={workspace=it},label={Text(l("项目工作目录","Project directory","Каталог проекта"))},
                                placeholder={Text(state.cwd.ifBlank {l("使用电脑默认目录","Use computer default","Каталог по умолчанию")})},
                                modifier=Modifier.fillMaxWidth(),singleLine=true)
                            Text(l("发送与查询将使用此目录","Tasks and queries use this directory","Задачи и запросы используют этот каталог"),
                                style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        when(page) {
                            0 -> {
                                records.take(10).forEach { entry ->
                                    WorkbenchCard {
                                        val status=when(entry.optString("status")) {
                                            "succeeded" -> l("电脑返回退出码 0 · 成果待核验","Computer exit 0 · verify changes","Код 0 · проверьте результат")
                                            "failed" -> l("电脑回执失败","Computer reported failure","Компьютер сообщил об ошибке")
                                            "withdrawn" -> l("已结束本机跟踪 · 未停止电脑","Local tracking ended · computer not stopped","Наблюдение завершено · компьютер не остановлен")
                                            "prepared" -> l("已确认 · 尚未提交","Confirmed · not submitted","Подтверждено · не отправлено")
                                            else -> l("已尝试交接 · 未核验完成","Handoff attempted · completion unverified","Передача предпринята · результат не проверен")
                                        }
                                        Text(status,fontWeight=FontWeight.SemiBold)
                                        Text(entry.optString("device")+" · "+entry.optString("workspace"),style=MaterialTheme.typography.bodySmall)
                                        Text(entry.optString("id"),style=MaterialTheme.typography.labelSmall)
                                        Text(clean(entry.optString("task")).take(240),style=MaterialTheme.typography.bodySmall)
                                        if(entry.optString("output").isNotBlank()) Text(clean(entry.optString("output")).take(1500),fontFamily=FontFamily.Monospace,fontSize=12.sp,lineHeight=18.sp)
                                        Row {
                                            TextButton(onClick={scope.launch {
                                                message=withContext(Dispatchers.IO) { runCatching { journal?.export(entry.getString("id")) }.getOrNull().orEmpty() }
                                            }}) { Text(l("保存回执到文件助手","Save record to files","Сохранить запись")) }
                                            TextButton(onClick={scope.launch {
                                                withContext(Dispatchers.IO) { runCatching { journal?.mark(entry.getString("id"),"withdrawn") } }
                                                records=withContext(Dispatchers.IO) { journal?.list().orEmpty() }
                                            }}) { Text(l("结束跟踪","End tracking","Завершить наблюдение")) }
                                        }
                                    }
                                }
                                Text(l("执行引擎","Execution engine","Движок выполнения"),fontWeight=FontWeight.SemiBold)
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                                    DesktopCliKind.entries.filter {it.id in state.installedClis}.forEach {cli->
                                        val label=when(cli) {DesktopCliKind.CODEX->"Codex";DesktopCliKind.SHELL->l("终端","Terminal","Терминал");else->cli.label}
                                        FilterChip(selected=state.selectedCli==cli,onClick={app.desktopBridge.selectCli(cli)},label={Text(label)},
                                            enabled=!state.busy && state.activeMachine!=null)
                                    }
                                }
                                Text(l("桥接器提供的候选引擎；安装状态需在电脑确认","Engine candidates from the bridge. Verify installation on the computer.",
                                    "Кандидаты от моста. Наличие программы проверяется на компьютере."),
                                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                state.pendingApproval?.let {approval->
                                    WorkbenchCard {
                                        Text(l("电脑需要审批","Approval needed on computer","Требуется подтверждение на компьютере"),fontWeight=FontWeight.Bold)
                                        SelectionContainer {Text(clean(approval.prompt))}
                                        Text(l("当前桥接协议尚未提供远程批准回执，请在电脑处理后刷新。","This bridge does not confirm remote approvals. Respond on the computer, then refresh.",
                                            "Мост не подтверждает удалённое разрешение. Ответьте на компьютере и обновите."))
                                        TextButton(onClick={app.desktopBridge.refreshStatus()}){Text(l("刷新审批状态","Refresh approval status","Обновить статус"))}
                                    }
                                }
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                    Text(l("实时输出","Live output","Вывод"),fontWeight=FontWeight.SemiBold)
                                    Row {
                                        TextButton(onClick={onlyErrors=!onlyErrors}){Text(if(onlyErrors)l("显示全部","Show all","Показать всё") else l("仅错误","Errors","Ошибки"))}
                                        TextButton(onClick={copy(state.lines.filter {!onlyErrors || it.stream=="stderr"}.joinToString("\n"){it.text})}){Text(l("复制","Copy","Копировать"))}
                                    }
                                }
                                val lines=state.lines.filter {!onlyErrors || it.stream=="stderr"}
                                WorkbenchCode(lines.joinToString("\n"){ "[${it.stream}] "+clean(it.text) }.ifBlank {
                                    l("尚无输出。发送任务后，电脑回执会显示在这里。","No output yet. Computer replies will appear here after you send a task.",
                                        "Вывода пока нет. После отправки задачи здесь появятся ответы компьютера.") })
                                state.lastError?.let {Text(clean(it),color=MaterialTheme.colorScheme.error)}
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick={app.desktopBridge.refreshStatus()},enabled=state.activeMachine!=null){Text(l("刷新状态","Refresh status","Обновить статус"))}
                                    OutlinedButton(onClick={onStartVoice()},enabled=!state.busy){Text(l("语音输入","Voice input","Голосовой ввод"))}
                                    OutlinedButton(onClick=onOpenGitHub){Text("GitHub")}
                                }
                                Text(l("远程停止尚无确认协议。如需立即停止，请在电脑终端处理。","Remote stop has no confirmed protocol yet. For an immediate stop, use the computer terminal.",
                                    "Подтверждённой удалённой остановки пока нет. Срочную остановку выполните в терминале компьютера."),
                                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            1 -> {
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    Button(onClick={queryGit("git_status")},enabled=state.online && !gitBusy){Text(l("读取 Git 状态","Read Git status","Статус Git"))}
                                    OutlinedButton(onClick={queryGit("git_diff")},enabled=state.online && !gitBusy){Text(l("读取 Diff","Read diff","Показать diff"))}
                                    OutlinedButton(onClick={sideBySide=!sideBySide}){Text(if(sideBySide)l("统一视图","Unified","Общий вид") else l("并排对照","Side by side","Рядом"))}
                                }
                                if(gitBusy)LinearProgressIndicator(Modifier.fillMaxWidth())
                                if(git.isBlank())WorkbenchCard {Text(l("点击读取后显示电脑的真实 Git 回执。打开页面不会自动读取文件或变更。",
                                    "Click a read button to show the computer's Git reply. Opening this page does not read files or changes.",
                                    "Нажмите кнопку чтения для получения ответа Git. Открытие страницы не читает файлы и изменения."))}
                                else {
                                    Text(l("请求目录","Requested directory","Запрошенный каталог")+" · "+gitWorkspace.ifBlank {l("默认","Default","По умолчанию")},
                                        style=MaterialTheme.typography.labelSmall)
                                    val scopeOfReply=DesktopReviewTarget(owner,machineId,gitWorkspace)
                                    val destination=DesktopReviewTarget(owner,machineId,resolvedWorkspace(state))
                                    val sameTarget=scopeOfReply.matches(destination) &&
                                        (reviewTarget==null || reviewTarget==destination)
                                    if(!sameTarget) Text(targetChanged, color=MaterialTheme.colorScheme.error)
                                    val receipt=gitReceipt
                                    key(receipt,scopeOfReply) {
                                        DesktopGitReviewPanel(git,code,sideBySide,sameTarget && !gitBusy && !dispatching,
                                            onDraft={brief->
                                                if(gitBusy || receipt!=gitReceipt || !scopeOfReply.matches(liveTarget()) ||
                                                    (reviewTarget!=null && reviewTarget!=scopeOfReply)) message=targetChanged
                                                else {
                                                    draft=DesktopGitReview.append(draft,clean(brief))
                                                    reviewTarget=scopeOfReply
                                                    pending=null
                                                    tab=0
                                                    message=l("摘要已加入草稿，尚未发送。请复查目录和内容。",
                                                        "Summary added to draft. Check the directory and text before sending.",
                                                        "Сводка добавлена в черновик. Проверьте каталог и текст перед отправкой.")
                                                }
                                            },
                                            raw={ if(sideBySide)WorkbenchDiff(git,l("修改前","Before","До"),l("修改后","After","После")) else WorkbenchCode(git) }
                                        )
                                    }
                                    TextButton(onClick={copy(git)}){Text(l("复制回执","Copy reply","Копировать ответ"))}
                                }
                            }
                            else -> {
                                WorkbenchCard {
                                    Text(l("配对电脑","Pair a computer","Подключить компьютер"),fontWeight=FontWeight.Bold)
                                    Text(l("在电脑运行桥接器后，粘贴它生成的配对链接。","Run the bridge on your computer and paste its pairing link.",
                                        "Запустите мост на компьютере и вставьте ссылку сопряжения."))
                                    OutlinedButton(onClick={copy(app.desktopBridge.oneLineInstallCommand())}){Text(l("复制 Linux x86_64 模板","Copy Linux x86_64 template","Скопировать шаблон Linux x86_64"))}
                                    OutlinedTextField(pair,{pair=it},label={Text(l("加密配对链接","Encrypted pairing link","Ссылка сопряжения"))},
                                        modifier=Modifier.fillMaxWidth(),visualTransformation=PasswordVisualTransformation())
                                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick={
                                            pair=(app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
                                        }){Text(l("粘贴","Paste","Вставить"))}
                                        TextButton(onClick={scan.launch("image/*")}){Text(l("二维码图片","QR image","Изображение QR"))}
                                        Button(onClick={
                                            app.desktopBridge.pairFromUri(pair.trim()).onSuccess {
                                                pair="";tab=0
                                                message=l("配对已保存，请刷新连接状态","Pairing saved. Refresh the connection status.","Сопряжение сохранено. Обновите статус подключения.")
                                            }.onFailure {message=l("配对未完成，请检查链接","Pairing failed. Check the link.","Сопряжение не выполнено. Проверьте ссылку.")}
                                        },enabled=pair.isNotBlank()){Text(l("确认配对","Confirm pairing","Подтвердить"))}
                                    }
                                }
                                state.pairedMachines.forEach {machine->
                                    WorkbenchCard {
                                        Text(machine.machineName,fontWeight=FontWeight.Bold)
                                        Text(machine.defaultWorkspace.ifBlank {l("默认工作区","Default workspace","Рабочая область по умолчанию")},fontFamily=FontFamily.Monospace)
                                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                            Button(onClick={app.desktopBridge.selectMachine(machine.machineId);tab=0},
                                                enabled=!state.busy){Text(if(state.activeMachine?.machineId==machine.machineId)l("当前电脑","Selected","Выбран") else l("选择","Select","Выбрать"))}
                                            TextButton(onClick={disconnect=machine},enabled=!state.busy){Text(l("解除配对","Unpair","Удалить сопряжение"))}
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if(tab==0) {
                    HorizontalDivider()
                    Column(Modifier.padding(horizontal=16.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                        OutlinedTextField(draft,{draft=it;if(it.isBlank())reviewTarget=null},modifier=Modifier.fillMaxWidth(),maxLines=5,
                            label={Text(if(state.selectedCli==DesktopCliKind.SHELL)l("终端命令","Terminal command","Команда терминала")
                                else l("描述要完成的开发任务","Describe your development task","Опишите задачу разработки"))})
                        Button(onClick={
                            if(reviewTarget!=null && reviewTarget!=liveTarget()) message=targetChanged
                            else if((initialDraft.isNotBlank() || reviewTarget!=null) && state.selectedCli==DesktopCliKind.SHELL)
                                message=l("交接资料不能作为终端命令发送，请选择代码助手。","Handoff material cannot be sent as a shell command. Select an assistant.",
                                    "Материалы передачи нельзя отправлять как команду оболочки. Выберите помощника.")
                            else state.activeMachine?.let {
                                val selectedWorkspace=workspace.trim().ifBlank {state.cwd.ifBlank {it.defaultWorkspace}}
                                if(selectedWorkspace.isBlank()) message=l("请填写工作目录，或先刷新电脑状态。","Enter a directory or refresh the computer status first.","Укажите каталог или обновите статус компьютера.")
                                else pending=DesktopDispatch(it.machineId,it.machineName,selectedWorkspace,state.selectedCli,draft.trim())
                            }
                        },enabled=draft.isNotBlank() && state.online && !state.busy && !dispatching && journal!=null,modifier=Modifier.fillMaxWidth()) {
                            Text(l("核对并发送到电脑","Review and send to computer","Проверить и отправить"))
                        }
                    }
                }
            }
        }
        pending?.let {request->
            AlertDialog(onDismissRequest={pending=null},title={Text(l("确认执行范围","Confirm execution scope","Подтвердите область выполнения"))},
                text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text(l("电脑","Computer","Компьютер")+" · "+request.machine)
                    Text(l("目录","Directory","Каталог")+" · "+request.workspace.ifBlank {l("电脑默认目录","Computer default","По умолчанию")},fontFamily=FontFamily.Monospace)
                    Text("CLI · "+request.cli.command)
                    Text(l("这项请求可能修改所选目录中的文件。请确认目标与内容。","This request may modify files in the selected directory. Check the destination and contents.",
                        "Запрос может изменить файлы выбранного каталога. Проверьте адресата и содержимое."))
                    SelectionContainer{Text(clean(request.text),modifier=Modifier.heightIn(max=180.dp).verticalScroll(rememberScrollState()))}
                }},confirmButton={Button(onClick={
                    if(!dispatching && journal!=null && request.cli!=DesktopCliKind.SHELL) {
                        dispatching=true
                        scope.launch {
                            try {
                                val live=app.desktopBridge.state.value
                                check(live.activeMachine?.machineId==request.machineId && live.online && !live.busy)
                                check(app.auth.account.value?.uid==owner && live.selectedCli==request.cli)
                                check(reviewTarget==null || (reviewTarget==liveTarget() && reviewTarget?.workspace==request.workspace))
                                val id=withContext(Dispatchers.IO) { journal.create(request.machineId,request.machine,request.workspace,request.cli.id,request.text,
                                    if(initialDraft.isBlank()) "workbench" else "conversation handoff") }
                                val accepted=withContext(Dispatchers.IO) { app.desktopBridge.sendTrackedPrompt(id,request.machineId,request.text,request.cli,request.workspace) }
                                withContext(Dispatchers.IO) { journal.mark(id,if(accepted) "awaiting_receipt" else "delivery_unknown") }
                                records=withContext(Dispatchers.IO) { journal.list() }
                                if (draft.trim()==request.text) { draft=""; reviewTarget=null }
                                message=l("交接单已保存。断线后不会自动重发。","Handoff saved. Reconnecting will not resend the task.","Передача записана. При переподключении задача не отправляется повторно.")
                            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
                            catch(_:Exception) { message=l("交接未核验，请查看记录并确认电脑状态。","Handoff unverified. Check the record and computer.","Передача не проверена. Проверьте запись и компьютер.") }
                            finally { dispatching=false }
                        }
                    } else message=l("请选择代码助手并核对设备状态","Select a coding assistant and verify the device","Выберите помощника и проверьте устройство")
                    pending=null
                }){Text(l("确认发送","Confirm and send","Подтвердить отправку"))}},
                dismissButton={TextButton(onClick={pending=null}){Text(l("取消","Cancel","Отмена"))}})
        }
        disconnect?.let {machine->
            AlertDialog(onDismissRequest={disconnect=null},title={Text(l("解除此电脑配对？","Unpair this computer?","Удалить сопряжение?"))},
                text={Text(machine.machineName)},confirmButton={TextButton(onClick={app.desktopBridge.removeMachine(machine.machineId);disconnect=null}){Text(l("解除","Unpair","Удалить"),color=MaterialTheme.colorScheme.error)}},
                dismissButton={TextButton(onClick={disconnect=null}){Text(l("取消","Cancel","Отмена"))}})
        }
    }
}

@Composable
private fun WorkbenchCard(content:@Composable ColumnScope.()->Unit) {
    Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant,
        contentColor=MaterialTheme.colorScheme.onSurface,modifier=Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)
    }
}
@Composable
private fun WorkbenchCode(value:String) {
    Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth()) {
        SelectionContainer {
            Text(value,fontFamily=FontFamily.Monospace,fontSize=12.sp,
                modifier=Modifier.padding(14.dp).heightIn(min=180.dp,max=480.dp)
                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()))
        }
    }
}
@Composable
private fun WorkbenchDiff(value:String,before:String,after:String) {
    val lines=value.lines()
    WorkbenchCard {
        Row {Text(before,Modifier.weight(1f),fontWeight=FontWeight.Bold);Text(after,Modifier.weight(1f),fontWeight=FontWeight.Bold)}
        Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState())) {
            lines.forEach {line->
                if(line.startsWith("diff ") || line.startsWith("@@") || line.startsWith("---") || line.startsWith("+++"))
                    Text(line,fontFamily=FontFamily.Monospace,fontSize=11.sp,color=MaterialTheme.colorScheme.primary)
                else Row(Modifier.fillMaxWidth()) {
                    Text(if(line.startsWith("+"))"" else line.removePrefix("-"),Modifier.weight(1f).background(
                        if(line.startsWith("-"))Color(0x22e55858) else Color.Transparent).padding(3.dp),
                        fontFamily=FontFamily.Monospace,fontSize=12.sp,lineHeight=18.sp)
                    Text(if(line.startsWith("-"))"" else line.removePrefix("+"),Modifier.weight(1f).background(
                        if(line.startsWith("+"))Color(0x223cba8b) else Color.Transparent).padding(3.dp),
                        fontFamily=FontFamily.Monospace,fontSize=12.sp,lineHeight=18.sp)
                }
            }
        }
    }
}
