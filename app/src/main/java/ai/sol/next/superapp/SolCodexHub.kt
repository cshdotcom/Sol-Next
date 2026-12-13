package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolCodexPlanner
import ai.sol.next.canvas.orbit.*
import ai.sol.next.core.graph.SolPlanText
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.solUi
import android.view.Choreographer
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.DateFormat
import java.util.Date

/** One encrypted local archive per account and parent chat. Only completed turns become history. */
class SolCodexHub(private val app:SolNextApp) {
    data class Turn(val goal:String,val answer:String,val plan:Boolean,val id:String="",val at:Long=0)
    data class State(val turns:List<Turn> = emptyList(),val request:String="",val streaming:String="",
        val stage:String="",val busy:Boolean=false,val error:Boolean=false,
        val history:List<Turn> = emptyList(),val waiting:List<CodexQueuedInput> = emptyList(),
        val loading:Boolean=false,val storageError:Boolean=false,val held:Boolean=false,
        val unsaved:Turn?=null,val saving:Boolean=false,val usageTurnId:String="")
    val state=MutableStateFlow(State())
    private val owner=app.auth.account.value?.uid
    private val thread=app.conversations.activeThread().id
    private val vault=CodexHistory(app.noBackupFilesDir,owner,thread)
    private var book:CodexHistory.Book?=null
    private var job:Job?=null
    private var stream:CodexStreamBuffer?=null
    @Volatile private var serial=0L
    fun current()=app.auth.account.value?.uid==owner && app.conversations.activeThread().id==thread
    private fun valid(id:Long)=id==serial && current()

    init { reload() }

    @Synchronized private fun token(id:Long,chunk:String) {
        val buffer=stream ?: return
        if(id!=serial)return
        when(buffer.append(chunk)) {
            CodexStreamBuffer.Update.FIRST->paint(id,buffer)
            CodexStreamBuffer.Update.SCHEDULE->app.appScope.launch(Dispatchers.Main.immediate) {
                if(id==serial)Choreographer.getInstance().postFrameCallback {paint(id,buffer)}
            }
            CodexStreamBuffer.Update.MERGED->Unit
        }
    }
    @Synchronized private fun paint(id:Long,buffer:CodexStreamBuffer) {
        if(stream!==buffer || !valid(id))return
        buffer.frame()?.let {state.value=state.value.copy(streaming=it)}
    }
    private fun finishStream():String {
        val tail=stream?.finish() ?: state.value.streaming
        stream=null
        return tail
    }

    private fun CodexHistory.Record.turn()=Turn(goal,answer,plan,id,at)
    @Synchronized private fun loaded(id:Long,next:CodexHistory.Book) {
        if(!valid(id))return
        book=next
        val old=state.value
        state.value=State(turns=next.path().map {it.turn()},history=next.entries.asReversed().map {it.turn()},
            waiting=old.waiting,held=old.held)
        drain()
    }
    @Synchronized private fun failed(id:Long,storage:Boolean,unsaved:Turn?=null) {
        if(!valid(id))return
        state.value=state.value.copy(busy=false,loading=false,saving=false,error=true,storageError=storage,streaming=finishStream(),
            held=state.value.waiting.isNotEmpty(),unsaved=unsaved,
            stage=if(storage)"" else if(!app.hasConfiguredModelApi())"模型未配置" else "未完成")
    }
    @Synchronized fun reload() {
        val old=state.value
        if(!current() || old.busy || old.loading || old.saving)return
        val id=++serial
        state.value=old.copy(loading=true)
        job=app.appScope.launch(Dispatchers.IO) {
            try {loaded(id,vault.load())} catch(c:CancellationException){throw c}
            catch(_:Exception){failed(id,true,old.unsaved)}
        }
    }
    @Synchronized fun branch(head:String) {
        val base=book ?: return
        val old=state.value
        if(!current() || old.busy || old.loading || old.storageError || old.waiting.isNotEmpty())return
        if(head.isNotBlank() && base.entries.none {it.id==head})return
        val id=++serial
        state.value=old.copy(loading=true)
        job=app.appScope.launch(Dispatchers.IO) {
            try {loaded(id,vault.commit(base,base.branch(head)){valid(id)})}
            catch(c:CancellationException){throw c}
            catch(_:Exception){failed(id,true)}
        }
    }

    fun start(request:String,plan:Boolean) {submit(request,plan)}
    @Synchronized fun submit(request:String,plan:Boolean):Boolean {
        if(book==null && !state.value.loading && !state.value.storageError)reload()
        val old=state.value
        if(!current() || old.storageError || old.held)return false
        val pending=CodexInputQueue.add(old.waiting,CodexQueuedInput(request.trim(),plan)) ?: return false
        state.value=old.copy(waiting=pending)
        drain()
        return true
    }
    @Synchronized fun withdraw(id:String) {
        if(!current())return
        val old=state.value
        val remaining=CodexInputQueue.withdraw(old.waiting,id)
        state.value=old.copy(waiting=remaining,held=old.held && remaining.isNotEmpty())
    }
    @Synchronized fun resumeQueue() {
        if(!current() || state.value.storageError || state.value.busy)return
        state.value=state.value.copy(held=false)
        drain()
    }
    @Synchronized private fun drain() {
        val base=book ?: return
        val old=state.value
        if(!current() || old.loading || old.storageError)return
        val next=CodexInputQueue.next(old.waiting,old.busy,old.held) ?: return
        val context=old.turns.takeLast(6).flatMap {listOf("user" to it.goal.take(2400),"assistant" to it.answer.take(6000))}
        val id=++serial
        stream=CodexStreamBuffer()
        state.value=old.copy(busy=true,stage=if(next.plan)"正在规划" else "执行中",error=false,request=next.text,
            streaming="",waiting=old.waiting.drop(1),usageTurnId=next.id)
        fun change(transform:(State)->State)=synchronized(this) {
            if(valid(id))state.value=transform(state.value)
        }
        job=app.appScope.launch(Dispatchers.IO + ai.sol.next.core.net.LiveUsage.scope(next.id)) {
            try {
                if(!valid(id))return@launch
                val result=SolCodexPlanner(app).run(next.text,context,next.plan,
                    onEvent={event->change {it.copy(stage=event.take(150))}},
                    onText={text->token(id,text)})
                require(result.isNotBlank())
                change {finishStream();it.copy(saving=true,streaming=result.takeLast(40000))}
                try {
                    val updated=base.append(next.text,result,next.plan,next.id)
                    loaded(id,vault.commit(base,updated){valid(id)})
                } catch(c:CancellationException){throw c}
                catch(_:Exception){failed(id,true,Turn(next.text,result,next.plan,next.id,System.currentTimeMillis()))}
            } catch(_:TimeoutCancellationException){failed(id,false)}
            catch(c:CancellationException){failed(id,false);throw c}
            catch(_:Exception){failed(id,false)}
        }
    }
    suspend fun export(turn:Turn):String=withContext(Dispatchers.IO) {
        fun validTurn()=current() && (state.value.history.any {it==turn} || state.value.unsaved==turn)
        check(validTurn())
        val text=SolPrivacyRedactor.redactStrict(turn.goal+"\n\n"+turn.answer)
        check(validTurn())
        app.fileAssistant.saveBytes("docs","SolNext_"+turn.id.take(8),"md",text.toByteArray(),"text/markdown",
            "Sol Next · "+java.time.Instant.ofEpochMilli(turn.at),false).name
    }
    @Synchronized fun cancel(reset:Boolean=false) {
        if(!reset && (state.value.loading || state.value.saving))return
        val tail=finishStream()
        serial++
        job?.cancel();job=null
        if(reset)book=null
        state.value=if(reset)State() else state.value.copy(busy=false,streaming=tail,stage="已取消",
            error=false,held=state.value.waiting.isNotEmpty())
    }
}

@Composable
fun SolCodexSheet(app:SolNextApp,hub:SolCodexHub,initial:String,asPlan:Boolean,onDismiss:()->Unit,
                  onReview:(String,List<String>)->Unit) {
    // Only the live answer subscribes to frame updates. History and controls remain stable.
    val full=hub.state.collectAsState()
    val current by remember(hub){derivedStateOf(structuralEqualityPolicy()) {full.value.copy(streaming="")}}
    val account by app.auth.account.collectAsState()
    val active by app.conversations.activeThreadId.collectAsState()
    val language=LocalSolLanguage.current.code.substringBefore('-')
    fun tr(z:String,e:String,r:String)=when(language){"ru"->r;"en"->e;else->z}
    LaunchedEffect(account?.uid,active){if(!hub.current())onDismiss()}
    if(!hub.current())return
    var draft by remember(hub,initial) {mutableStateOf(initial)}
    var plan by remember(hub,asPlan) {mutableStateOf(asPlan)}
    var historyOpen by remember(hub){mutableStateOf(false)}
    var queueOpen by remember(hub){mutableStateOf(false)}
    var query by remember(hub){mutableStateOf("")}
    var exportBusy by remember(hub){mutableStateOf(false)}
    var savedUnsaved by remember(current.unsaved?.id){mutableStateOf(false)}
    var notice by remember(hub){mutableStateOf("")}
    val scope=rememberCoroutineScope()
    val scroll=rememberLazyListState()
    val canBranch=!current.loading && !current.busy && !current.storageError && current.waiting.isEmpty()
    val turns=remember(historyOpen,query,current.history,current.turns,current.unsaved) {
        if(historyOpen)current.history.filter {query.isBlank() || it.goal.contains(query,true) || it.answer.contains(query,true)}
        else current.turns+listOfNotNull(current.unsaved)
    }
    var follow by remember(hub){mutableStateOf(true)}
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect {if(it is DragInteraction.Start)follow=false}
    }
    LaunchedEffect(current.turns.lastOrNull()?.id,current.busy,historyOpen,queueOpen,follow) {
        if(follow && !historyOpen && !queueOpen && (turns.isNotEmpty() || current.busy))
            scroll.scrollToItem(if(current.busy)turns.size else turns.lastIndex)
    }
    OrbitWorkSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).navigationBarsPadding().imePadding().padding(horizontal=18.dp)
            .testTag("sol-codex-hub"),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(solUi("Sol Next 助手"),OrbitIconKind.BRAIN,Modifier.weight(1f))
                TextButton({hub.branch("");draft="";historyOpen=false;queueOpen=false;notice=""},enabled=canBranch) {
                    Text(solUi("新对话"))
                }
            }
            val queueLabel=tr("排队","Queue","Очередь")+" · "+current.waiting.size
            WorkTabs(listOf(tr("当前","Current","Текущая"),tr("历史","History","История")+" · "+current.history.size,queueLabel),
                if(queueOpen)2 else if(historyOpen)1 else 0) {
                historyOpen=it==1;queueOpen=it==2
            }
            if(current.storageError)WorkPanel(toned=true) {
                Text(tr("本机存档无法读写或已达上限。请先另存未保存的回答，再重新读取。",
                    "History is unavailable or full. Export unsaved answers before reloading.",
                    "Архив недоступен или заполнен. Перед повторной загрузкой сохраните ответ."))
                TextButton({hub.reload()},enabled=!current.loading && !exportBusy && (current.unsaved==null || savedUnsaved)){Text(tr("重新读取存档","Reload history","Перечитать архив"))}
            }
            if(notice.isNotEmpty())Text(notice,style=MaterialTheme.typography.bodySmall)
            if(current.loading || current.saving)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(queueOpen) {
                Text(tr("按顺序接续当前分支。切换会话或退出应用后不自动重放。",
                    "Runs in order on this branch. Pending requests are not replayed after a chat change or restart.",
                    "Запросы идут по порядку. После смены диалога или перезапуска очередь не повторяется."),
                    style=MaterialTheme.typography.bodySmall)
                if(current.held)Button(onClick={hub.resumeQueue()},enabled=!current.storageError && !current.loading) {
                    Text(tr("继续处理排队要求","Resume queue","Продолжить очередь"))
                }
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    if(current.waiting.isEmpty())item {Text(tr("暂无排队要求","Queue is empty","Очередь пуста"))}
                    items(current.waiting,key={it.id}) {entry->
                        WorkPanel {
                            Text(solUi(if(entry.plan)"任务规划" else "与 Sol Next 对话"),style=MaterialTheme.typography.labelMedium)
                            Text(entry.text)
                            OutlinedButton(onClick={hub.withdraw(entry.id)}) {Text(tr("撤回排队","Remove from queue","Убрать из очереди"))}
                        }
                    }
                }
            } else {
                if(historyOpen) {
                    WorkSearch(query,{query=it},tr("搜索全部分支","Search all branches","Поиск по всем веткам"))
                    Text(tr("从所选轮次继续，原分支保留。下一次回复使用本分支最近 6 轮的摘录。","Branch from any turn. The original stays intact. Replies use excerpts from the latest six turns on this branch.",
                        "Исходная ветка сохранится. Для ответа используются фрагменты последних шести диалоговых пар этой ветки."),style=MaterialTheme.typography.bodySmall)
                } else {
                    Text(tr("计划须审核后执行。历史在本机加密，另存的副本进入本机共用成果中心。",
                        "Review plans before execution. History is encrypted locally. Exports go to shared local Results.",
                        "Планы требуют проверки. История зашифрована на устройстве. Экспорт доступен в общих результатах."),
                        style=MaterialTheme.typography.bodySmall)
                }
                key(historyOpen) {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f),state=if(historyOpen)rememberLazyListState() else scroll,
                        verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        items(turns,key={it.id}) {turn->
                            WorkPanel {
                                val date=DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(turn.at))
                                Text(date+" · "+solUi(if(turn.plan)"任务规划" else "与 Sol Next 对话")+" · #"+turn.id.take(6),
                                    style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(turn.goal,fontWeight=FontWeight.SemiBold)
                                OrbitTurnUsage(turn.id)
                                SelectionContainer {Text(turn.answer)}
                                WorkActions {
                                    if(turn.plan) {
                                        val lines=remember(turn.answer){SolPlanText.draft(turn.answer)}
                                        OutlinedButton({if(hub.current())onReview(turn.goal,lines)},enabled=!current.busy && !current.loading && lines.isNotEmpty()) {
                                            Text(solUi("交给 Sol 审核"))
                                        }
                                        if(lines.isEmpty())Text(solUi("请将计划整理为每行一个步骤"))
                                    }
                                    TextButton(onClick={hub.branch(turn.id);plan=turn.plan;historyOpen=false;notice=""},enabled=canBranch) {
                                        Text(tr("从此处分支","Branch here","Продолжить отсюда"))
                                    }
                                    TextButton(enabled=!exportBusy,onClick={
                                        exportBusy=true
                                        scope.launch {
                                            try {
                                                val name=hub.export(turn)
                                                if(hub.current() && current.unsaved?.id==turn.id)savedUnsaved=true
                                                if(hub.current())notice=tr("已存到成果中心","Saved in Results","Сохранено в результатах")+" · "+name
                                            } catch(c:CancellationException){throw c}
                                            catch(_:Exception){notice=tr("未能保存","Save failed","Ошибка сохранения")}
                                            finally{exportBusy=false}
                                        }
                                    }) {Text(tr("存到成果中心","Save to Results","Сохранить в результаты"))}
                                }
                            }
                        }
                        if(!historyOpen)item {
                            if(current.unsaved==null) {
                                if(current.request.isNotBlank())Text(current.request,fontWeight=FontWeight.SemiBold)
                                if(current.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                                if(current.stage.isNotBlank())Text(solUi(current.stage))
                                OrbitTurnUsage(current.usageTurnId)
                                CodexLiveAnswer(full)
                                if(current.error && current.request.isNotBlank())OutlinedButton({draft=current.request}) {Text(solUi("编辑"))}
                            }
                        }
                    }
                }
            }
            if(!historyOpen) {
                WorkActions {
                    FilterChip(selected=plan,onClick={plan=true},label={Text(solUi("任务规划"))})
                    FilterChip(selected=!plan,onClick={plan=false},label={Text(solUi("与 Sol Next 对话"))})
                }
                OutlinedTextField(draft,{draft=it.take(14000)},modifier=Modifier.fillMaxWidth(),maxLines=4,
                    label={Text(if(current.busy)tr("补充要求","Follow-up","Уточнение") else solUi(if(plan)"任务目标" else "与 Sol Next 对话"))})
                WorkActions {
                    if(!follow && !queueOpen)TextButton({follow=true}){Text(tr("回到最新","Latest","К последнему"))}
                    else TextButton(onDismiss){Text(solUi("返回聊天"))}
                    if(current.busy)OutlinedButton({hub.cancel()},enabled=!current.saving){Text(solUi("取消生成"))}
                    if(current.held)TextButton({queueOpen=true}){Text(queueLabel)}
                    else Button({if(hub.submit(draft,plan)){draft="";notice=""}},
                        enabled=draft.isNotBlank() && draft.length<=14000 && !current.storageError && current.waiting.size<CodexInputQueue.LIMIT) {
                        Text(if(current.busy || current.loading)tr("排队","Queue","В очередь") else solUi(if(plan)"生成步骤" else "发送"))
                    }
                }
            }
        }
    }
}


@Composable private fun CodexLiveAnswer(state:androidx.compose.runtime.State<SolCodexHub.State>) {
    val answer=state.value.streaming
    if(answer.isNotBlank())Text(answer)
}
