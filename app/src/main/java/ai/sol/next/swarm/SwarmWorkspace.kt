package ai.sol.next.swarm

import ai.sol.next.SolNextApp
import ai.sol.next.core.swarm.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SwarmWorkspace(app: SolNextApp, initial: String, close: () -> Unit, handoff: (String,String) -> Unit) {
    val team = remember(app) { SwarmController.bind(app) }
    val running by team.running.collectAsState()
    val snapshot by team.work.collectAsState()
    val notice by team.notice.collectAsState()
    val ready by team.ready.collectAsState()
    val paused by team.paused.collectAsState()
    val phone by team.phoneTurn.collectAsState()
    val work = snapshot
    val busy by team.busy.collectAsState()
    var raw by remember { mutableStateOf<String?>(initial.takeIf { it.isNotBlank() }) }
    var budget by remember { mutableStateOf<Limits?>(null) }
    val limits = budget ?: work?.limits ?: Limits()
    val text = raw ?: work?.input.orEmpty()
    val changed = work == null || text.trim() != work.input || limits != work.limits
    val history by team.history.collectAsState()
    var browsing by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    Dialog(onDismissRequest=close, properties=DialogProperties(usePlatformDefaultWidth=false)) {
        if (clearing && work != null) {
            AlertDialog(onDismissRequest={clearing=false}, title={Text("清空当前分工？")},
                text={Text("将删除此会话的协作记录。原会话和已归档的成果保留。")},
                confirmButton={TextButton(onClick={ clearing=false; raw=""; budget=null; team.clear(work) }){Text("清空")}},
                dismissButton={TextButton(onClick={clearing=false}){Text("取消")}})
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal=18.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text("协作工作区",style=MaterialTheme.typography.headlineSmall)
                    TextButton(onClick=close) { Text(if(running) "回到会话" else "关闭") }
                }
                if (notice.isNotBlank()) Text(notice,color=MaterialTheme.colorScheme.primary)
                if (!ready && !busy) TextButton(onClick={team.load()}) { Text("重新读取") }
                if (work != null) {
                    Text("v${work.revision}   ·   已核验 ${work.verified} / ${work.rows.size}   ·   执行中 ${work.active}")
                    LinearProgressIndicator(progress={ work.verified.toFloat()/work.rows.size },modifier=Modifier.fillMaxWidth())
                    if (running) Row {
                        OutlinedButton(onClick={ team.pause(!paused) }) { Text(if(paused) "继续" else "暂停") }
                        TextButton(onClick={team.stop()}) { Text("停止") }
                        if(phone!=null) TextButton(onClick=close) { Text("查看手机任务") }
                    }
                }
                LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(vertical=14.dp)) {
                    item {
                        OutlinedTextField(text,{raw=it},Modifier.fillMaxWidth(),enabled=!busy,
                            label={Text("目标或任务清单")},minLines=3,maxLines=7,
                            placeholder={Text("每行一项，例如：\n计算：120 × 3\n计算：80 + 5\n合计")})
                        Text("并发上限 ${limits.workers}   ·   模型步骤预算 ${limits.requests} 次",style=MaterialTheme.typography.bodyMedium)
                        Slider(limits.workers.toFloat(),{budget=limits.copy(workers=it.toInt())},enabled=!busy,valueRange=1f..8f,steps=6)
                        Row {
                            listOf(0,6,32,128,256).forEach { n ->
                                TextButton(enabled=!busy,onClick={budget=limits.copy(requests=n)}) { Text("$n") }
                            }
                        }
                        Text("单次模型输出上限 ${limits.outputTokens} token",style=MaterialTheme.typography.bodySmall)
                        Slider(limits.outputTokens.toFloat(),{budget=limits.copy(outputTokens=it.toInt().coerceIn(256,4096))},
                            enabled=!busy,valueRange=256f..4096f,steps=14)
                        if (changed) Button(enabled=!busy && text.isNotBlank() && ready,onClick={team.plan(work,text,limits)}) {
                            Text(if(work==null) "预览分工" else "更新分工")
                        }
                        if (work!=null && changed) TextButton(enabled=!busy,onClick={raw=null;budget=null}) { Text("返回当前计划") }
                        if (work==null) TextButton(enabled=!busy,onClick={raw="计算：120 × 3\n计算：80 + 5\n合计"}) { Text("试试离线合计") }
                    }
                    if (history.isNotEmpty() && !busy) {
                        item {
                            TextButton(onClick={browsing=!browsing}) { Text(if(browsing) "收起历史方案" else "从历史方案分支") }
                            if (browsing) Text("选择后只填入草稿。更新时只沿用当前版本中步骤和依赖均未改变的结果。")
                        }
                        if(browsing) items(history) { previous ->
                            OutlinedButton(onClick={raw=previous;browsing=false},modifier=Modifier.fillMaxWidth()) {
                                Text(previous.take(160),maxLines=3)
                            }
                        }
                    }
                    if (work!=null && !changed) {
                        if (!busy && !work.complete) item {
                            if(work.modelCount>0) Text("模型步骤已预留 ${work.reserved} / ${limits.requests} 次，还需 ${work.requiredCalls} 次。任务和引用的前置结果会发送给所选模型。")
                            if(work.rows.any { it.task.role==Role.PHONE }) Text("手机任务使用 Sol 会话，可能另有模型用量。请回到会话选择屏幕并处理确认。")
                            if (work.canRun) Button(onClick={team.start(work)}) { Text("确认分工并执行就绪任务") }
                            else Text("请先核对下方结果或处理未完成项。")
                        }
                        items(work.rows,key={it.task.id}) { row ->
                            val task = row.task
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    Text("#${task.id}  ${task.role.title}  ·  ${row.phase.title}",style=MaterialTheme.typography.titleMedium)
                                    Text(task.instruction)
                                    if(task.after.isNotEmpty()) Text("依赖 " + task.after.joinToString { "#$it" })
                                    if(row.source.isNotBlank()) Text(row.source + " · " + java.util.Date(row.at),style=MaterialTheme.typography.bodySmall)
                                    if(task.role.model && row.attempts>0) Text("尝试 ${row.attempts} 次 · 本次 token " + (row.tokens?.toString() ?: "未知"))
                                    if(row.result.isNotBlank()) SelectionContainer { Text(row.result) }
                                    if(row.note.isNotBlank()) Text(row.note)
                                    if(!busy && row.phase==Phase.FAILED) TextButton(onClick={team.retry(work,task.id)}) { Text("重新加入计划") }
                                    if(!busy && row.phase==Phase.UNKNOWN) TextButton(onClick=close) { Text("回原会话核实") }
                                    if(!busy && row.phase==Phase.REVIEW) Row {
                                        Button(onClick={team.review(work,task.id,true)}) { Text("核对通过") }
                                        TextButton(onClick={team.review(work,task.id,false)}) { Text("退回") }
                                    }
                                }
                            }
                        }
                        if(work.complete && !busy) item {
                            if(!work.delivered) Button(enabled=!work.archiving,onClick={team.archive(work)}) { Text(if(work.archiving) "请至成果中心核对" else "确认并归档") }
                            else {
                                Text("已归档 · " + work.archive)
                                val report=work.report()
                                Row {
                                    TextButton(onClick={handoff("chat",report)}) { Text("带回对话") }
                                    if(ai.sol.next.dsh.hasLocalHost) TextButton(onClick={handoff("dsh",report)}) { Text("交给 DSH Go") }
                                }
                                Row {
                                    TextButton(onClick={handoff("codex",report)}) { Text("${ai.sol.next.agentDisplayName} 规划") }
                                    TextButton(onClick={handoff("workbench",report)}) { Text("电脑工作台") }
                                }
                            }
                        }
                        if(!busy) item { TextButton(onClick={clearing=true}) { Text("清空当前分工") } }
                    }
                }
            }
        }
    }
}
