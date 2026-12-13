package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.time.ZoneId

@Composable internal fun ReceiptCalendarPanel(app:SolNextApp,rows:List<ReceiptReview.Row>,initialCapture:ReceiptCalendar.Capture?,initialZone:ZoneId?,onSource:(ReceiptCalendar.Capture?,ZoneId?)->Unit,onEvidence:(String)->Unit) {
    val language=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun tr(c:String,e:String,r:String)=when(language){"en"->e;"ru"->r;else->c}
    val owner=remember {app.auth.account.value?.uid};val thread=remember {app.conversations.activeThread().id}
    fun current()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
    val scope=rememberCoroutineScope()
    var zoneText by remember {mutableStateOf((initialZone ?: ZoneId.systemDefault()).id)}
    val zone=runCatching{ZoneId.of(zoneText.trim())}.getOrNull()
    var capture by remember {mutableStateOf(initialCapture)}
    var busy by remember {mutableStateOf(false)}
    var report by remember {mutableStateOf("")}
    var note by remember {mutableStateOf("")}
    var expanded by remember {mutableStateOf(false)}
    var sourceZone by remember {mutableStateOf(initialZone?.id.orEmpty())}
    var explainCalendar by remember { mutableStateOf(false) }
    var permissionPending by remember { mutableStateOf(false) }
    val dates=remember(rows) {
        rows.filterNot { it.excluded }.mapNotNull { row ->
            runCatching { java.time.LocalDate.parse(row.date.trim()) }.getOrNull()
        }
    }
    val rangeTooLong=dates.isNotEmpty() && java.time.temporal.ChronoUnit.DAYS.between(dates.min(),dates.max())>=366
    val canReadSystem=!busy && !permissionPending && zone!=null && dates.isNotEmpty() && !rangeTooLong
    fun read(block:suspend (ZoneId)->ReceiptCalendar.Capture) {
        val selected=zone ?: return
        if(busy || !current())return
        busy=true;capture=null;report="";onSource(null,null);onEvidence("");note=""
        scope.launch {
            try {val loaded=block(selected);check(current());capture=loaded;sourceZone=selected.id;onSource(loaded,selected);expanded=true}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){note=tr("未能读取，检查 ICS 格式、时区和票据日期。系统读取最多跨 366 天。","Read failed. Check ICS, timezone and receipt dates. System queries span at most 366 days.","Ошибка чтения. Проверьте ICS, часовой пояс и даты. Системный запрос ограничен 366 днями.");onEvidence(note)}
            finally{busy=false}
        }
    }
    fun readSystem() {
        if (current() && dates.isNotEmpty() && !rangeTooLong) {
            read { ReceiptCalendarAccess.system(app,rows,it) }
        }
    }
    val deniedText=tr("未获日历读取权限。可直接选择 ICS 文件，或在系统设置中允许 Sol Next 读取日历后重试。",
        "Calendar access was not granted. Choose an ICS file or allow calendar access for Sol Next in system settings and try again.",
        "Доступ к календарю не предоставлен. Выберите файл ICS или разрешите Sol Next читать календарь в настройках системы и повторите попытку.")
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requestedHere=permissionPending
        permissionPending=false
        if (requestedHere && current()) {
            if (granted) readSystem() else note=deniedText
        }
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->if(uri!=null)read {ReceiptCalendarAccess.ics(app,uri,it)}}
    if(explainCalendar) AlertDialog(
        onDismissRequest={explainCalendar=false},
        title={Text(tr("读取系统日历？","Read the system calendar?","Прочитать системный календарь?"))},
        text={Text(tr(
            "Sol Next 会在本机按票据日期匹配日程，候选标题和时间会写入导出的报告。此权限对整个应用生效，其他日历查询工具也可读取标题、时间和地点。不会修改日历。也可取消并选择 ICS 文件，无需授权。",
            "Sol Next matches receipt dates locally. Exported reports include matching event titles and times. This app-wide permission also allows other calendar tools to read titles, times and locations. Your calendar stays unchanged. Cancel to choose an ICS file without granting access.",
            "Sol Next сверяет даты чеков на устройстве. В отчет попадут названия и время совпавших событий. Разрешение действует для всего приложения. Другие инструменты календаря тоже смогут читать названия, время и места событий. Календарь не изменится. Можно отменить и выбрать ICS без разрешения."
        ))},
        confirmButton={TextButton(enabled=canReadSystem,onClick={
            explainCalendar=false
            if(current() && canReadSystem) {
                if(app.checkSelfPermission(Manifest.permission.READ_CALENDAR)==PackageManager.PERMISSION_GRANTED) {
                    readSystem()
                } else {
                    permissionPending=true
                    try { permission.launch(Manifest.permission.READ_CALENDAR) }
                    catch(_:Exception) { permissionPending=false;note=deniedText }
                }
            }
        }){Text(tr("继续","Continue","Продолжить"))}},
        dismissButton={TextButton(onClick={explainCalendar=false}){Text(tr("取消","Cancel","Отмена"))}}
    )
    LaunchedEffect(capture,rows,zoneText,language) {
        val data=capture
        if(data==null){report="";return@LaunchedEffect}
        val selected=zone
        report=if(selected==null || selected.id!=sourceZone)tr("时区已修改，请重新读取日历。","Timezone changed. Read the calendar again.","Часовой пояс изменен. Прочитайте календарь снова.")
            else withContext(Dispatchers.Default){ReceiptCalendar.report(rows,data,selected,language)}
        if(current())onEvidence(report)
    }
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(tr("票据与日历核对","Compare with calendar","Сверить с календарем"),style=MaterialTheme.typography.titleMedium)
        Text(tr("填写票据日期后可授权读取系统日历，也可直接选择 ICS 文件。只列候选，不修改票据和日历。核对结果会随票据报告导出。",
            "Enter a receipt date to request read access to your calendar, or select an ICS file. Candidates only. Receipts and events stay unchanged. Matches are included in the receipt report.",
            "Укажите дату чека и разрешите чтение календаря или выберите файл ICS. Чеки и события не изменятся. Возможные совпадения попадут в отчет."),style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(zoneText,{zoneText=it;onSource(null,null);onEvidence(tr("时区已变化，需要重新读取。","Timezone changed; read again.","Часовой пояс изменен. Прочитайте снова."))},enabled=!busy,label={Text(tr("票据日期所属时区","Timezone for receipt dates","Часовой пояс дат чеков"))},singleLine=true,modifier=Modifier.fillMaxWidth())
        if(rangeTooLong)Text(tr("系统日历最多跨 366 天，请分批核对或选择 ICS。","System calendar reads span up to 366 days. Split the batch or choose ICS.","Системный календарь доступен за период до 366 дней. Разделите чеки на группы или выберите ICS."))
        OutlinedButton(enabled=canReadSystem,onClick={if(current())explainCalendar=true}){Text(tr("读取系统日历","Read system calendar","Прочитать системный календарь"))}
        OutlinedButton(enabled=!busy && !permissionPending && zone!=null,onClick={picker.launch(arrayOf("text/calendar","application/ics","text/plain","application/octet-stream"))}){Text(tr("选择 ICS 日历文件","Choose ICS calendar file","Выбрать файл ICS"))}
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(note.isNotBlank())Text(note)
        if(report.isNotBlank()) {
            OutlinedButton(enabled=!busy,onClick={
                if(current()){busy=true;scope.launch {
                    try {
                        val selected=zone
                        val data=capture
                        val evidence=if(data!=null && selected!=null && selected.id==sourceZone)
                            withContext(Dispatchers.Default){ReceiptCalendar.report(rows,data,selected,language)} else report
                        val saved=withContext(Dispatchers.IO){check(current());app.fileAssistant.saveBytes("docs","票据日历核对","txt",evidence.toByteArray(),"text/plain","User-selected read-only calendar evidence",false)}
                        note=tr("已保存","Saved","Сохранено")+" · "+saved.name
                    } catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){note=tr("保存未完成，请检查成果中心。","Save incomplete. Check Results.","Сохранение не завершено. Проверьте результаты.")}
                    finally{busy=false}
                }}
            }){Text(tr("保存日历核对报告","Save calendar review","Сохранить сверку с календарем"))}
            TextButton(onClick={expanded=!expanded}){Text(tr("查看日历候选与缺口","View candidates and gaps","Кандидаты и пробелы"))}
            if(expanded)Text(report.take(14000),style=MaterialTheme.typography.bodySmall)
            if(report.length>14000)Text(tr("这里只显示前 14000 字符，导出包含完整报告。","Preview shows 14,000 characters. Export includes the full report.","Предпросмотр до 14000 символов. Экспорт содержит полный отчет."))
        }
    }
}
