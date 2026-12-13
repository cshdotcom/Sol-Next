package ai.sol.next.personal

import ai.sol.next.SolNextApp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** User pastes the notice explicitly. No notification or clipboard access occurs here. */
@Composable
fun SolNoticeReviewSheet(app:SolNextApp,onDismiss:()->Unit) {
    val scope=rememberCoroutineScope()
    val account=remember { app.auth.account.value?.uid.orEmpty() }
    var notice by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var dateText by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    var cancel by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<AssistantMemory.Entry>>(emptyList()) }
    var message by remember { mutableStateOf("粘贴改期或取消通知，选择要更新的待办，再核对内容与时间。") }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val format=remember { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT) }
    LaunchedEffect(account) {
        val result=withContext(Dispatchers.IO) { runCatching { AssistantMemory.activeEntries(app) } }
        result.onSuccess { entries=it.filter { row->row.kind!="memory" } }
            .onFailure { message="当前账号的待办暂时无法读取，请登录后重试。" }
    }
    fun time(ms:Long)=if(ms>0) format.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())) else ""
    val needsDate=!cancel && Regex("改期|延期|改到|改至|更改时间|时间调整").containsMatchIn(notice)
    val candidates=entries.filter { !it.done }.sortedByDescending { notice.contains(it.text) }
    AlertDialog(onDismissRequest=onDismiss,title={Text(ai.sol.next.i18n.SolLabels.show("核对通知与待办"))},
        text={
            Column(Modifier.heightIn(max=620.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(message)
                OutlinedTextField(notice,{notice=it;saved=false;dateText=""},label={Text(ai.sol.next.i18n.SolLabels.show("在此粘贴通知"))},modifier=Modifier.fillMaxWidth(),minLines=3)
                TextButton(onClick={
                    val suggested=NoticeReview.suggest(notice)
                    if(suggested.title.isNotBlank()) title=suggested.title
                    if(suggested.localTime.isNotBlank()) dateText=suggested.localTime
                    cancel=suggested.cancel
                    saved=false
                    message=if(!suggested.cancel && suggested.localTime.isBlank() && needsDate)
                        "通知涉及改期，尚未识别完整时间，请填写新的日期和时间再确认。"
                    else "请核对下面的目标、内容和时间。确认前不会更新或创建待办。"
                },enabled=notice.isNotBlank()) {Text(ai.sol.next.i18n.SolLabels.show("提取供核对"))}
                Row {
                    RadioButton(selected==null,onClick={selected=null;saved=false})
                    Text(ai.sol.next.i18n.SolLabels.show("新建一条待办"))
                }
                candidates.forEach { entry ->
                    Row {
                        RadioButton(selected==entry.id,onClick={
                            selected=entry.id
                            if(title.isBlank())title=entry.text
                            if(dateText.isBlank() && !needsDate)dateText=time(entry.dueAt)
                            saved=false
                        })
                        Text("[${entry.id}] ${entry.text}\n${time(entry.dueAt).ifBlank { "未设时间" }}")
                    }
                }
                OutlinedTextField(title,{title=it;saved=false},label={Text(ai.sol.next.i18n.SolLabels.show("确认后的事项内容"))},modifier=Modifier.fillMaxWidth())
                OutlinedTextField(dateText,{dateText=it;saved=false},label={Text(ai.sol.next.i18n.SolLabels.show("时间 yyyy-MM-dd HH:mm，可留空"))},modifier=Modifier.fillMaxWidth())
                Row {
                    Checkbox(cancel,onCheckedChange={cancel=it;saved=false})
                    Text(ai.sol.next.i18n.SolLabels.show("通知确认取消所选事项"))
                }
                Text("本地时区 ${ZoneId.systemDefault()}。相同通知再次提交会返回原记录，避免重复创建。")
            }
        },
        confirmButton={
            TextButton(enabled=!busy && !saved && notice.isNotBlank() && title.isNotBlank() && (!cancel || selected!=null) && (!needsDate || dateText.isNotBlank()),onClick={
                val due=runCatching {
                    if(dateText.isBlank())0L else LocalDateTime.parse(dateText.trim(),format).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.getOrElse { message="时间格式无效，请核对年月日和小时分钟。";return@TextButton }
                busy=true
                scope.launch {
                    val result=withContext(Dispatchers.IO) {
                        runCatching { AssistantMemory.applyNotice(app,selected,notice,title.trim(),due,cancel,account) }
                    }
                    result.onSuccess {
                        message=if(it.cancelled)"已将 [${it.id}] 标记为取消。"
                            else "已核对并保存 [${it.id}]。重复通知不会新建副本。"
                        saved=true
                    }.onFailure { message="操作未确认完成，请核对账号、原记录、时间和是否含有敏感信息。" }
                    busy=false
                }
            }) { Text(if(busy)"保存中…" else if(saved)"已保存" else "确认更新") }
        },
        dismissButton={TextButton(onClick=onDismiss){Text(ai.sol.next.i18n.SolLabels.show("关闭"))}})
}

internal object NoticeReview {
    data class Suggestion(val title:String,val localTime:String,val cancel:Boolean)
    fun suggest(text:String):Suggestion {
        val title=Regex("""[【「](.{1,80})[】」]""").find(text)?.groupValues?.get(1).orEmpty()
        val date=Regex("""(20\d{2})[-年/](\d{1,2})[-月/](\d{1,2})[日]?\s*(\d{1,2})[:：点时](\d{1,2})?""").find(text)
        val time=if(date==null) "" else runCatching {
            val v=date.groupValues
            LocalDateTime.of(v[1].toInt(),v[2].toInt(),v[3].toInt(),v[4].toInt(),v[5].ifBlank{"0"}.toInt())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        }.getOrDefault("")
        val cancelled=Regex("已取消|取消通知|活动取消|会议取消|meeting cancelled|event cancelled",RegexOption.IGNORE_CASE).containsMatchIn(text)
        return Suggestion(title,time,cancelled)
    }
}
