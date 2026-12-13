package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solUi
import ai.sol.next.core.graph.ItineraryPlanner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolTripRevisionSheet(app:SolNextApp,onDismiss:()->Unit,onApply:(String)->Unit) {
    val scope=rememberCoroutineScope()
    val originalThread=remember { app.conversations.activeThread().id }
    val owner=remember { app.auth.account.value?.uid }
    var original by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf(LocalDate.now().toString()) }
    var requested by remember { mutableStateOf(LocalDate.now().plusDays(1).toString()) }
    var preview by remember { mutableStateOf<TripRevision.Preview?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    fun current()=owner==app.auth.account.value?.uid && originalThread==app.conversations.activeThread().id
    fun launch(block:suspend ()->Unit) { if(busy)return;busy=true;scope.launch {
        try {check(current()){ "账号或会话已变化，请重新打开" };block()}
        catch(cancel:CancellationException){throw cancel}
        catch(e:Exception){message=e.message ?: "未完成"}
        finally {busy=false}
    } }
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(20.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(ai.sol.next.i18n.SolLabels.show("行程改期"),style=MaterialTheme.typography.headlineSmall)
            Text(ai.sol.next.i18n.SolLabels.show("选中或粘贴原始需求，预览全部往返、住宿与接驳的变化。确认后只交回助手查询，不修改已有订单。"),style=MaterialTheme.typography.bodySmall)
            val latest=app.session.recentItinerary()
            if(latest!=null && current() && latest.plan.clarifications.isEmpty() && latest.plan.legs.isNotEmpty()) {
                ItineraryChangeEditor(app,latest,onDismiss)
            }
            OutlinedButton(enabled=!busy,onClick={launch {
                val candidates=app.conversations.activeThread().turns.toList().asReversed()
                val match=withContext(Dispatchers.Default){candidates.firstOrNull { turn ->
                    ItineraryPlanner.parse(turn.intentText,Instant.ofEpochMilli(turn.createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate())!=null
                }} ?: error("当前会话没有可识别的完整原始行程，请粘贴需求")
                check(current()){ "会话已变化" }
                reference=Instant.ofEpochMilli(match.createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()
                original=match.intentText;preview=null;message="已载入当前会话最近行程，原文相对日期按 $reference 解释"
            }}){Text(ai.sol.next.i18n.SolLabels.show("载入本会话最近行程"))}
            OutlinedTextField(value=original,onValueChange={original=it.take(16000);preview=null},label={Text(ai.sol.next.i18n.SolLabels.show("原始行程需求"))},modifier=Modifier.fillMaxWidth(),minLines=4,maxLines=7,enabled=!busy)
            OutlinedTextField(value=reference,onValueChange={reference=it;preview=null},label={Text(ai.sol.next.i18n.SolLabels.show("原文中今天的日期 YYYY-MM-DD"))},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            OutlinedTextField(value=requested,onValueChange={requested=it;preview=null},label={Text(ai.sol.next.i18n.SolLabels.show("新的出发日 YYYY-MM-DD"))},modifier=Modifier.fillMaxWidth(),enabled=!busy)
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(message.isNotBlank())Text(solUi(message),color=MaterialTheme.colorScheme.primary)
            Button(enabled=!busy && original.isNotBlank(),onClick={launch {
                val date=TripRevision.parseDate(requested);require(!date.isBefore(LocalDate.now())){"新的出发日不能早于今天"}
                val draft=withContext(Dispatchers.Default){TripRevision.preview(original,TripRevision.parseDate(reference),date)}
                check(current()){ "会话已变化" };preview=draft;message="对照已生成，价格与班次仍需实际查询"
            }}){Text(ai.sol.next.i18n.SolLabels.show("预览改期影响"))}
            preview?.let { p ->
                Text(p.report.take(18000),style=MaterialTheme.typography.bodySmall)
                if(p.report.length>18000)Text(ai.sol.next.i18n.SolLabels.show("界面仅显示前 18000 字符，保存文件可查看全部对照"))
                OutlinedButton(enabled=!busy,onClick={launch {
                    val file=withContext(Dispatchers.IO){app.fileAssistant.saveBytes("docs","行程改期对照","txt",p.report.toByteArray(),"text/plain",caption="用户确认前的改期预览 · 原文日期 $reference",autoSaveToGallery=false)}
                    message="已保存 ${file.name}，可在成果中心查看"
                }}){Text(ai.sol.next.i18n.SolLabels.show("保存新旧对照"))}
                Button(enabled=!busy,onClick={confirm=true}){Text(ai.sol.next.i18n.SolLabels.show("确认并交回助手查询"))}
            }
            Spacer(Modifier.height(30.dp))
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text(ai.sol.next.i18n.SolLabels.show("按新日期重新查询"))},text={Text(ai.sol.next.i18n.SolLabels.show("保留路线与过夜要求，只查询新的交通、住宿和接驳。现有订单不会因此取消或改签。"))},confirmButton={TextButton(onClick={confirm=false;val p=preview;if(p!=null && current()){onApply(p.query);onDismiss()}else message="内容或会话已变化，请重新预览"}){Text(ai.sol.next.i18n.SolLabels.show("开始查询"))}},dismissButton={TextButton(onClick={confirm=false}){Text(ai.sol.next.i18n.SolLabels.show("返回检查"))}})
}
