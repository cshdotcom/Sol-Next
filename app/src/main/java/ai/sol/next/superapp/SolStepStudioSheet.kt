package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import ai.sol.next.core.graph.*
import ai.sol.next.session.SolStepExecutionStore
import ai.sol.next.session.SolStepSessionRunner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.util.UUID

/** Local teaching and reviewed execution. The host's ordinary execution-mode and payment prompts remain in force. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolStepStudioSheet(app:SolNextApp,initialGoal:String,initialSteps:List<String>,onDismiss:()->Unit,allowTemplate:Boolean=true) {
    val uid by app.auth.account.collectAsState()
    val language by app.settings.appLanguage.collectAsState()
    val ownerUid=remember {uid?.uid};val thread=remember {app.conversations.activeThread().id}
    fun current()=ownerUid==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
    if(!current()) {LaunchedEffect(Unit){onDismiss()};return}
    val lang=language.substringBefore('-').lowercase()
    fun tr(zh:String,en:String,ru:String)=when(lang){"ru"->ru;"en"->en;else->zh}
    val store=remember {SolStepExecutionStore(app)}
    val scope=rememberCoroutineScope()
    var title by remember {mutableStateOf(initialGoal)}
    var text by remember {mutableStateOf(initialSteps.joinToString("\n"))}
    var useTemplate by remember {mutableStateOf(allowTemplate)}
    var inputs by remember {mutableStateOf(emptyMap<String,String>())}
    var independent by remember {mutableStateOf(false)}
    var editing by remember {mutableStateOf("")}
    var editText by remember {mutableStateOf("")}
    var checked by remember {mutableStateOf(false)}
    var reviewedRevision by remember {mutableIntStateOf(1)}
    var busy by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf("")}
    var library by remember {mutableStateOf<SolStepExecutionStore.Library?>(null)}
    var controller by remember {mutableStateOf<SolStepSessionRunner?>(null)}
    var readbacks by remember {mutableStateOf<Map<String,String>>(emptyMap())}
    val control=controller
    val state=control?.runner?.progress?.collectAsState()?.value
    val reviewed=checked && reviewedRevision==(state?.revision ?: 1)
    val running=control?.running?.collectAsState()?.value==true
    val lines=remember(text){text.lines().map {it.trim()}.filter {it.isNotEmpty()}}
    val keys=remember(lines,useTemplate){if(useTemplate)LocalTeaching.parameters(lines) else emptyList()}
    val expanded=remember(lines,inputs,useTemplate){if(useTemplate)LocalTeaching.fill(lines,inputs) else lines}
    val locked=state!=null || running || busy
    val dependencyPlan=remember(expanded,lines,independent) {PlanDependencies.compile(expanded ?: lines,independent)}
    val planValid=state!=null || dependencyPlan.valid
    LaunchedEffect(state,editing) {
        if(editing.isNotEmpty() && state?.steps?.none { it.definition.id==editing && it.status in setOf(StepStatus.PENDING,StepStatus.WAITING_APPROVAL,StepStatus.FAILED) }!=false) editing=""
    }
    fun launch(block:suspend()->Unit) {if(busy)return;busy=true;scope.launch {
        try{check(current());block()}
        catch(cancel:CancellationException){throw cancel}
        catch(error:Exception){message=error.message.orEmpty()}
        finally{busy=false}
    }}
    LaunchedEffect(store) {try{library=store.library()}catch(error:Exception){message=error.message.orEmpty()}}
    fun status(s:StepStatus)=when(s) {
        StepStatus.VERIFIED->tr("已核验","Verified","Проверено")
        StepStatus.WAITING_INPUT->tr("等待补充","Waiting for input","Ожидание ответа")
        StepStatus.WAITING_APPROVAL->tr("等待确认","Awaiting approval","Ожидание разрешения")
        StepStatus.NEEDS_REVIEW->tr("需核对，勿重复","Review before retry","Проверьте перед повтором")
        StepStatus.FAILED->tr("未完成","Incomplete","Не выполнено")
        StepStatus.DISPATCHED,StepStatus.RUNNING->tr("执行中","Running","Выполняется")
        else->tr("待执行","Pending","В очереди")
    }
    OrbitWorkSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(18.dp).imePadding().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            WorkHeading(tr("步骤与教学","Steps and teaching","Шаги и обучение"),OrbitIconKind.LAYERS)
            WorkPanel {
            Text(tr("每行一个步骤。核对后执行，完成以实际结果为准。关闭面板不会重新执行。",
                "One step per line. Review before running. Completion requires observed results. Closing this sheet does not replay work.",
                "Один шаг на строку. Проверьте план перед запуском. Завершение требует подтвержденного результата."),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(title,{title=it;checked=false;controller=null},enabled=!locked,label={Text(tr("目标或技能名称","Goal or skill name","Цель или имя навыка"))},modifier=Modifier.fillMaxWidth())
            OutlinedTextField(text,{text=it;checked=false;controller=null},enabled=!locked,label={Text(tr("逐行编辑步骤","Edit steps, one per line","Редактируйте шаги построчно"))},minLines=4,maxLines=8,modifier=Modifier.fillMaxWidth())
            if(state==null && useTemplate) {
                if(keys.isEmpty()) Text(tr("可用 {{城市}} 这样的参数保存通用流程。","Use {{city}} to make a workflow reusable.","Для повторного использования добавьте параметр {{город}}."),style=MaterialTheme.typography.bodySmall)
                keys.forEach { name -> key(name) {
                    OutlinedTextField(inputs[name].orEmpty(),{value->
                        inputs=inputs+(name to value.replace(Regex("[\\r\\n\\u0085\\u2028\\u2029]+")," "))
                        checked=false
                    },label={Text(name)},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
                } }
            }
            }
            if(state==null && lines.isNotEmpty()) {
                WorkSection(tr("步骤预览","Step preview","Предпросмотр шагов"),lines.size)
                if(!dependencyPlan.valid)Text(tr("第 ${dependencyPlan.invalidLine} 行依赖无效，请只引用前面的步骤。","Invalid dependency at line ${dependencyPlan.invalidLine}. Reference earlier steps only.","Проверьте зависимости в строке ${dependencyPlan.invalidLine}."),color=MaterialTheme.colorScheme.error)
                else WorkPanel {dependencyPlan.steps.forEachIndexed { i,step->
                    WorkStep(i+1,step.instruction)
                    val sources=dependencyPlan.sources(step)
                    if(dependencyPlan.explicit) Text(if(sources.isEmpty())tr("可独立执行","Independent","Независимый шаг")
                        else tr("等待核验","Requires","Требуются шаги")+" · "+sources.joinToString(", "),style=MaterialTheme.typography.labelMedium)
                }}
            }
            if(!locked && lines.size>1 && !dependencyPlan.explicit) {
                Row(verticalAlignment=Alignment.CenterVertically) {Checkbox(independent,{independent=it;checked=false})
                    Text(tr("各步骤相互独立。某项受阻时，继续下一项。","Steps are independent. Continue when one is blocked.","Шаги независимы. Продолжать после препятствия."))}
            }
            Row(verticalAlignment=Alignment.CenterVertically) {Checkbox(reviewed,{checked=it;reviewedRevision=state?.revision ?: 1},enabled=!running && !busy && expanded!=null && planValid);Text(tr("我已审核并授权执行以上步骤；付款和系统授权仍单独确认。","I reviewed and authorize these steps. Payment and system permissions still require separate approval.","Я проверил и разрешаю эти шаги. Оплата и системные разрешения подтверждаются отдельно."))}
            Button(modifier=Modifier.fillMaxWidth(),enabled=reviewed && planValid && !running && !busy && title.isNotBlank() && !expanded.isNullOrEmpty() && editing.isEmpty() && (state==null || state.steps.any{it.status==StepStatus.PENDING || it.status==StepStatus.WAITING_APPROVAL}),onClick={launch {
                val actual=controller ?: run {
                    val definitions=dependencyPlan.steps
                    check(dependencyPlan.valid)
                    SolStepSessionRunner.bind(app,store.open(UUID.randomUUID().toString(),title,definitions)).also{controller=it}
                }
                check(actual.start(reviewed=reviewed,reviewedRevision=reviewedRevision))
                message=tr("按步骤执行中，需要补充时请回答原任务的问题。","Running steps. Answer any questions shown by the task.","Шаги запущены. Отвечайте на вопросы задачи.")
                library=store.library()
            }}){Text(if(state==null)tr("执行审核后的计划","Run reviewed plan","Выполнить план") else tr("继续未完成项","Resume remaining steps","Продолжить оставшиеся шаги"))}
            if(control!=null)WorkActions {
                OutlinedButton(enabled=running,onClick={control?.pause()}){Text(tr("暂停本步骤","Pause this step","Пауза шага"))}
                OutlinedButton(enabled=running,onClick={control?.resume()}){Text(tr("继续","Resume","Продолжить"))}
                TextButton(enabled=running,onClick={control?.stop()}){Text(tr("停止本流程","Stop this workflow","Остановить процесс"))}
            }
            if(state!=null) {
                WorkSection(StepExecution.label(state,lang))
                LinearProgressIndicator(progress={state.steps.count{it.status==StepStatus.VERIFIED}.toFloat()/state.steps.size.coerceAtLeast(1)},modifier=Modifier.fillMaxWidth())
                OutlinedButton(enabled=!busy,onClick={launch {
                    val snapshot=checkNotNull(control).runner.progress.value
                    val report=buildString {
                        appendLine(snapshot.goal)
                        appendLine("${snapshot.id} · v${snapshot.revision} · ${java.time.Instant.now()}")
                        appendLine(StepExecution.label(snapshot,lang))
                        snapshot.steps.forEachIndexed { idx,item ->
                            appendLine()
                            appendLine("${idx+1}. ${status(item.status)} · ${item.definition.instruction}")
                            item.evidence?.let { proof ->
                                appendLine("${java.time.Instant.ofEpochMilli(proof.observedAt)} · ${proof.source} · ${proof.id}")
                                appendLine(proof.summary)
                            }
                            if(item.message.isNotBlank())appendLine(item.message)
                        }
                    }
                    val file=withContext(Dispatchers.IO) {
                        check(current())
                        app.fileAssistant.saveBytes("docs","Sol-${snapshot.id.take(8)}","txt",
                            ai.sol.next.core.privacy.SolPrivacyRedactor.redact(report).toByteArray(),"text/plain",autoSaveToGallery=false)
                    }
                    message=tr("已保存至成果中心","Saved to results","Сохранено в результаты")+" · "+file.name
                }}){Text(tr("保存每一步的结果与来源","Save step evidence","Сохранить результаты и источники"))}
                state.steps.forEachIndexed { i,row ->
                    WorkPanel {
                    WorkStep(i+1,row.definition.instruction)
                    if(row.status==StepStatus.PENDING) {
                        val waiting=state.steps.mapIndexedNotNull { n,other ->
                            if(other.definition.id in row.definition.dependsOn && other.status!=StepStatus.VERIFIED)n+1 else null
                        }
                        if(waiting.isNotEmpty())Text(tr("等待前置步骤","Waiting for","Ожидает шаги")+" · "+waiting.joinToString(", "),style=MaterialTheme.typography.labelMedium)
                    }
                    Text(status(row.status),style=MaterialTheme.typography.labelLarge,fontWeight=FontWeight.SemiBold,
                        color=if(row.status==StepStatus.FAILED)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    if(row.message.isNotBlank())Text(row.message)
                    row.evidence?.let{Text("${it.source} · ${it.observedAt}\n${it.summary.take(700)}",style=MaterialTheme.typography.bodySmall)}
                    val stepId=row.definition.id
                    if(row.status in setOf(StepStatus.PENDING,StepStatus.WAITING_APPROVAL,StepStatus.FAILED)) {
                        if(editing==stepId) {
                            OutlinedTextField(editText,{editText=it},label={Text(tr("仅修改这一步","Edit just this step","Изменить только этот шаг"))},modifier=Modifier.fillMaxWidth())
                            OutlinedButton(enabled=!busy && editText.isNotBlank() && editText.trim()!=row.definition.instruction,onClick={launch {
                                val updated=checkNotNull(control).runner.amendPending(stepId,state.revision,editText)
                                if(updated) {
                                    text=PlanDependencies.serialize(checkNotNull(control).runner.progress.value.steps.map{it.definition})
                                    useTemplate=false;checked=false
                                    message=tr("已保留核验结果。请重新审核后继续，正在执行的步骤会先完成。","Verified results are saved. Review again to continue after the current step finishes.","Результаты сохранены. После текущего шага проверьте план заново.")
                                    library=store.library()
                                } else message=tr("步骤状态已改变，请核对最新进度。","Step status changed. Review progress.","Статус шага изменился. Проверьте ход работы.")
                                editing=""
                            }}){Text(tr("确认替换此步骤","Confirm replacement","Подтвердить замену"))}
                            TextButton(onClick={editing=""}){Text(tr("取消修改","Cancel edit","Отменить изменение"))}
                        } else TextButton(enabled=!busy,onClick={editing=stepId;editText=row.definition.instruction}) {
                            Text(tr("修改这一步","Edit this step","Изменить этот шаг"))
                        }
                    }
                    if(row.status==StepStatus.FAILED) TextButton(enabled=reviewed && !running,onClick={launch {
                        if(checkNotNull(control).runner.retry(row.definition.id))control.start(reviewed=reviewed,reviewedRevision=reviewedRevision)
                    }}){Text(tr("重试此未下发步骤","Retry undispatched step","Повторить неотправленный шаг"))}
                    if(row.status==StepStatus.NEEDS_REVIEW) {
                        val note=readbacks[row.definition.id].orEmpty()
                        OutlinedTextField(note,{readbacks=readbacks+(row.definition.id to it.take(2000))},
                            label={Text(tr("写下你实际看到的完成结果","Describe the completed result you observed","Опишите наблюдаемый результат"))},modifier=Modifier.fillMaxWidth())
                        OutlinedButton(enabled=note.isNotBlank() && !running,onClick={launch {
                            checkNotNull(control).runner.reconcile(row.definition.id,StepEvidence(UUID.randomUUID().toString(),
                                "user_confirmation",note,System.currentTimeMillis(),true))
                            message=tr("已记录你的人工核对，没有重复执行。","Your verification was saved without replaying the action.","Ваше подтверждение сохранено без повтора действия.")
                        }}){Text(tr("我已亲自核对完成","I personally verified completion","Я лично проверил завершение"))}
                    }
                    }
                }
            }
            OutlinedButton(modifier=Modifier.fillMaxWidth(),enabled=!running && !busy && title.isNotBlank() && lines.isNotEmpty(),onClick={launch {
                val rawPlan=PlanDependencies.compile(lines,independent)
                check(rawPlan.valid)
                var skill=TaughtSkill(UUID.randomUUID().toString(),store.ownerScope(),title,PlanDependencies.serialize(rawPlan.steps).lines())
                if(checked && keys.isEmpty())skill=LocalTeaching.confirm(skill,store.ownerScope(),LocalTeaching.digest(skill))
                store.saveSkill(skill);library=store.library();message=tr("已保存到本地教学库","Saved in the local teaching library","Сохранено в локальную библиотеку")
            }}){Text(tr("另存为本地技能","Save as a local skill","Сохранить как локальный навык"))}
            TextButton(enabled=!running,onClick={controller=null;checked=false;editing="";readbacks=emptyMap();inputs=emptyMap()}){Text(tr("开启新一轮（重新审核）","New run (review again)","Новый запуск (проверить снова)"))}
            TextButton(onClick={launch{library=store.library()}}){Text(tr("刷新保存记录","Refresh saved records","Обновить сохраненные записи"))}
            if(message.isNotBlank())Text(message,color=MaterialTheme.colorScheme.primary)
            library?.let { lib ->
                if(lib.errors.isNotEmpty())Text(tr("部分记录无法读取，原文件保留。","Some records could not be read; original files were retained.","Некоторые записи не прочитаны. Исходные файлы сохранены."))
                WorkSection(tr("已保存的流程","Saved workflows","Сохраненные процессы"),lib.runs.size)
                WorkGrid(lib.runs) { saved ->
                    WorkEntry(saved.goal,StepExecution.label(saved,lang),OrbitIconKind.HISTORY,enabled=!running) {launch {
                    val restored=store.open(saved.id,saved.goal,saved.steps.map{it.definition})
                    editing="";inputs=emptyMap();readbacks=emptyMap();independent=saved.steps.size>1 && saved.steps.all{it.definition.dependsOn.isEmpty()};useTemplate=false;controller=SolStepSessionRunner.bind(app,restored);title=saved.goal;text=PlanDependencies.serialize(saved.steps.map{it.definition});checked=false
                    }}
                }
                WorkSection(tr("本地技能","Local skills","Локальные навыки"),lib.skills.size)
                WorkGrid(lib.skills) { skill ->
                    WorkEntry(skill.name,tr("共 ${skill.instructions.size} 步","${skill.instructions.size} steps","Шагов — ${skill.instructions.size}"),
                        OrbitIconKind.PLAY,enabled=!running) {
                        editing="";independent=false;inputs=emptyMap();readbacks=emptyMap();useTemplate=true
                        title=skill.name;text=skill.instructions.joinToString("\n");controller=null;checked=false
                    }
                }
            }
            TextButton(onClick=onDismiss){Text(tr("收起，后台继续","Close; continue in background","Закрыть и продолжить в фоне"))}
        }
    }
}
