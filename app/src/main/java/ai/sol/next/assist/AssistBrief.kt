package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.personal.AssistantFollowUps
import ai.sol.next.personal.AssistantMemory
import ai.sol.next.personal.SolRoutineScheduler
import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.TimeZone

private fun calendarItems(app:SolNextApp,now:Long,zone:ZoneId):List<BriefLine> {
    val today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val end=today.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
    val uri=CalendarContract.Instances.CONTENT_URI.buildUpon()
    ContentUris.appendId(uri,today.atStartOfDay(zone).toInstant().toEpochMilli()-86_400_000L)
    ContentUris.appendId(uri,end+86_400_000L)
    return buildList {
        val rows=app.contentResolver.query(uri.build(),arrayOf("title","begin","end","allDay"),
            "visible=1 AND (eventStatus IS NULL OR eventStatus!=2)",null,"begin ASC") ?: error("calendar unavailable")
        rows.use {
            while(it.moveToNext() && size<50) {
                val all=it.getInt(3)==1
                fun local(t:Long)=if(!all)t else Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).toLocalDate()
                    .atStartOfDay(zone).toInstant().toEpochMilli()
                val at=local(it.getLong(1));val until=local(it.getLong(2))
                if(at>=end||until<=now)continue
                val title=it.getString(0)?.trim()?.take(140).orEmpty()
                if(title.isNotEmpty())add(BriefLine("calendar",title,at,active=at<=now,allDay=all))
            }
        }
    }
}

@Composable internal fun AssistBrief(app:SolNextApp,code:String,navigate:(String)->Unit) {
    fun l(c:String,e:String,r:String)=AssistLabel(c,e,r).inLanguage(code)
    val account by app.auth.account.collectAsState()
    val schedules by app.routineStore.routines.collectAsState()
    val current by remember(app) { app.session.liveTurn.map { t->t?.takeIf{it.active && !it.conversational}?.let {it.threadId to it.intentText} }.distinctUntilChanged() }
        .collectAsState(initial=null)
    val owner=account?.uid
    val prefs=remember(app){app.getSharedPreferences("assist_brief",android.content.Context.MODE_PRIVATE)}
    val setting=remember(owner){"calendar_"+owner.orEmpty()}
    var calendar by remember(owner){mutableStateOf(prefs.getBoolean(setting,false) && app.checkSelfPermission(Manifest.permission.READ_CALENDAR)==PackageManager.PERMISSION_GRANTED)}
    var tick by remember {mutableLongStateOf(System.currentTimeMillis())}
    var warning by remember(owner){mutableStateOf("")}
    var cards by remember(owner){mutableStateOf<List<BriefLine>?>(null)}
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok->
        if(app.auth.account.value?.uid==owner) {
            calendar=ok;prefs.edit().putBoolean(setting,ok).apply()
            if(!ok)warning=l("未读取系统日历","Calendar is not connected","Нет доступа к календарю")
        }
    }
    LaunchedEffect(Unit){while(isActive){delay(60_000-(System.currentTimeMillis()%60_000));tick=System.currentTimeMillis()}}
    val zone=ZoneId.systemDefault()
    val time=Instant.ofEpochMilli(tick).atZone(zone)
    LaunchedEffect(owner,current,schedules,tick,calendar) {
        val (rows,missing)=withContext(Dispatchers.IO){
            val lines=ArrayList<BriefLine>()
            val unavailable=mutableListOf<String>()
            current?.takeIf{it.first==app.conversations.activeThread().id}?.let {lines+=BriefLine("desk",it.second.take(130),active=true)}
            if(!owner.isNullOrBlank()) {
                runCatching { AssistantMemory.activeEntries(app) }.onFailure {unavailable+=l("提醒","Reminders","Напоминания")}
                    .getOrDefault(emptyList()).filter { it.kind!="memory" && !it.done }.forEach {
                        lines+=BriefLine("memory",it.text.take(140),it.dueAt,it.dueAt in 1..tick)
                    }
                runCatching {AssistantFollowUps.store(app,owner).list()}.onFailure {unavailable+=l("跟进","Follow-ups","Ответы")}
                    .getOrDefault(emptyList()).filterNot {it.closed}.forEach {
                        lines+=BriefLine("followups","${it.who} · ${it.subject.take(96)}",it.dueAt,it.stale(tick)||it.overdue(tick),it.candidate!=null)
                    }
            }
            val until=time.toLocalDate().plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
            for(s in schedules) {
                val attention=s.attemptId.isNotBlank() || s.consecutiveFailures>0 && s.lastAttemptMs>s.lastSuccessMs
                if(!s.enabled && !attention) continue
                val due=s.nextTriggerAtMs.takeIf{it>0L} ?:runCatching{
                    SolRoutineScheduler.computeRoutineTriggerAtMs(s,tick,false,TimeZone.getTimeZone(zone))
                }.getOrNull() ?:0L
                if(attention || due in 1 until until)
                    lines+=BriefLine("automation",s.title.ifBlank{s.prompt}.take(140),due,due in 1..tick,attention)
            }
            if(calendar)runCatching{ calendarItems(app,tick,zone) }.onSuccess { lines.addAll(it) }
                .onFailure {unavailable+=l("日历","Calendar","Календарь")}
            BriefAgenda.rank(lines,tick,zone) to unavailable
        }
        if(owner!=app.auth.account.value?.uid)return@LaunchedEffect
        cards=rows
        warning=if(missing.isEmpty())"" else l("暂未读取 ","Unavailable · ","Нет данных · ")+missing.joinToString()
    }
    fun action(id:String)=when(id){
        "memory"->l("提醒与待办","Reminders","Напоминания")
        "automation"->l("定时任务","Schedules","Расписание")
        "followups"->l("跟进答复","Follow-ups","Ответы")
        "desk"->l("查看任务进度","Task progress","Задачи")
        "calendar"->l("打开日历","Calendar","Календарь")
        else->AssistCatalog.byId[id]?.title?.inLanguage(code).orEmpty()
    }
    val items=cards.orEmpty()
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        item {
            val next=BriefAgenda.suggestion(items,time.hour)
            BriefCover(code,items.size,navigate={navigate(next)},primary=action(next))
        }
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text(l("纳入系统日历","Include calendar","Добавить календарь"),modifier=Modifier.weight(1f))
                Switch(checked=calendar,onCheckedChange={on->
                    if(on)request.launch(Manifest.permission.READ_CALENDAR)
                    else {calendar=false;prefs.edit().remove(setting).apply();cards=null}
                })
                TextButton({tick=System.currentTimeMillis()}) { Text(l("刷新","Refresh","Обновить")) }
            }
            if(!calendar) Text(l("仅在开启后读取今明两天的日程。","When enabled, reads today and tomorrow only.","Только события на сегодня и завтра."),style=MaterialTheme.typography.bodySmall)
            if(warning.isNotBlank())Text(warning,color=MaterialTheme.colorScheme.error)
        }
        if(cards==null)item{LinearProgressIndicator(Modifier.fillMaxWidth())}
        else if(items.isEmpty())item {Text(l("当前没有需要处理的记录。可添加提醒，或收下今天的灵感。","Nothing needs attention yet. Set a reminder or start a note.","Срочных дел нет. Добавьте напоминание или заметку."))}
        items(items) { row->
            Surface(onClick={navigate(row.source)},shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(15.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    val stamp=if(row.at<=0)"" else Instant.ofEpochMilli(row.at).atZone(zone)
                        .format(DateTimeFormatter.ofPattern(if(row.allDay)"MM/dd" else "MM/dd HH:mm"))
                    val state=when {
                        row.verify -> l("待核对","Review","Проверить")
                        row.urgent -> l("需跟进","Follow up","Напомнить")
                        row.active -> l("进行中","In progress","Сейчас")
                        else -> ""
                    }
                    Text(listOf(action(row.source),stamp,state).filter{it.isNotBlank()}.joinToString("   ·   "),
                        style=MaterialTheme.typography.labelMedium,color=if(row.urgent)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    Text(row.text,fontWeight=FontWeight.Medium,maxLines=3,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                listOf("memory","followups","automation","notes").forEach { id ->TextButton({navigate(id)}){Text(action(id))} }
            }
        }
    }
}
