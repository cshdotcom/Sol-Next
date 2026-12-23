// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.i18n.solTr
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import ai.sol.next.personal.DotAlert
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import kotlinx.coroutines.launch

// Keep paragraphs in the thread and details. Blank lines should not consume a list preview.
private val dotPreviewWhitespace = Regex("""[\s\p{Z}]+""")
private fun String.dotPreview() = trim().replace(dotPreviewWhitespace, " ")

@Composable
internal fun DotBack(close:Boolean, go:()->Unit) {
    IconButton(go,Modifier.testTag("dot-back")) {
        Icon(if(close) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack,
            if(close) solTr("关闭","Close") else solTr("返回","Back"))
    }
}

@Composable
internal fun DotChatBar(name:String, model:String?, look:DotAppearance, count:Int, enabled:Boolean,
                        onClose:()->Unit, profile:()->Unit, alerts:()->Unit, reload:()->Unit,
                        customize:()->Unit, official:()->Unit) {
    var show by remember { mutableStateOf(false) }
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min=60.dp),verticalAlignment=Alignment.CenterVertically) {
        DotBack(true,onClose)
        Row(Modifier.weight(1f).heightIn(min=50.dp).clip(RoundedCornerShape(14.dp))
            .clickable(enabled=enabled,onClickLabel=solTr("查看活动","View activity"),onClick=profile)
            .testTag("dot-identity"),verticalAlignment=Alignment.CenterVertically) {
            DotPortrait(look,Modifier.size(35.dp))
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f,fill=false)) {
                Text(name,fontSize=17.sp,lineHeight=21.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(model ?: solTr("选择模型","Select model"),fontSize=12.sp,lineHeight=16.sp,
                    maxLines=2,overflow=TextOverflow.Ellipsis,color=c.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,null,Modifier.size(16.dp),tint=c.onSurfaceVariant)
        }
        IconButton(alerts,enabled=enabled) {
            BadgedBox(badge={ if(count>0) Badge { Text(count.toString()) } }) {
                Icon(Icons.Rounded.Notifications,solTr("主动消息","Updates"))
            }
        }
        Box {
            IconButton({show=true},enabled=enabled) { Icon(Icons.Rounded.MoreVert,solTr("更多","More")) }
            DropdownMenu(show,{show=false}) {
                for ((label,go) in listOf(solTr("活动","Activity") to profile,solTr("自定义","Customize") to customize,
                        solTr("刷新","Refresh") to reload,solTr("打开官方 Dot ↗","Open official Dot ↗") to official)) {
                    DropdownMenuItem({Text(label)}, {show=false;go()})
                }
            }
        }
    }
}

@Composable
private fun DotTime(ms:Long, date:Boolean=false):String {
    return remember(ms,date) {
        val format=if (date) DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT)
            else DateFormat.getTimeInstance(DateFormat.SHORT)
        format.format(Date(ms))
    }
}

@Composable
internal fun DotStateLabel(state:String): String = when (state) {
    "pending" -> solTr("等待回复","Pending")
    "answered" -> solTr("已回复","Answered")
    "done" -> solTr("已完成","Completed")
    else -> solTr("已取消","Canceled")
}

@Composable
private fun DotMessage(body:String, mine:Boolean) {
    if(body.isBlank()) return
    val c=MaterialTheme.colorScheme
    var expanded by remember(body) {mutableStateOf(false)}
    val clipped=body.length>850 || body.count{it=='\n'}>12
    Row(Modifier.fillMaxWidth(),horizontalArrangement=if(mine) Arrangement.End else Arrangement.Start) {
        Surface(Modifier.widthIn(max=560.dp).fillMaxWidth(if(mine) .88f else 1f).wrapContentWidth(if(mine) Alignment.End else Alignment.Start),
            shape=RoundedCornerShape(22.dp),color=if(mine)c.surfaceContainerHigh else c.background) {
            Column(if (mine)Modifier.padding(horizontal=16.dp,vertical=11.dp) else Modifier) {
                SelectionContainer {
                    Text(body,fontSize=16.sp,lineHeight=24.sp, maxLines=if (clipped && !expanded) 10 else Int.MAX_VALUE,
                        overflow=TextOverflow.Ellipsis)
                }
                if (clipped) TextButton({expanded=!expanded}) {
                    Text(if(expanded)solTr("收起","Show less") else solTr("展开全文","Read more"))
                }
            }
        }
    }
}

@Composable
private fun DotReplyCard(item:DotItem, open:()->Unit, cite:()->Unit, enabled:Boolean) {
    val c=MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        DotMessage(item.text,true)
        if (item.answer.isNotBlank()) DotMessage(item.answer,false)
        if (item.state in setOf("answered", "pending") && remember(item.text) { DotFollowUp.suggest(item.text) } != null) {
            OutlinedButton(open, enabled=enabled) {
                Text(solTr("查看跟进提醒", "Review reminder"))
            }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text(DotTime(item.createdMs),Modifier.weight(1f),color=c.onSurfaceVariant,style=MaterialTheme.typography.bodySmall,
                maxLines=1,overflow=TextOverflow.Ellipsis)
            TextButton(cite,enabled=enabled) {Text(solTr("引用追问","Reply"),color=if(enabled)c.onSurface else c.outline)}
            Surface(open,enabled=enabled,shape=CircleShape,color=c.surfaceContainerLow) {
                Row(Modifier.heightIn(min=40.dp).padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(DotStateLabel(item.state),style=MaterialTheme.typography.labelMedium)
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,null,Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
internal fun DotTimeline(
    modifier:Modifier, timeline:LazyListState, name:String, look:DotAppearance, tasks:List<DotItem>, alerts:List<DotAlert>,
    pending:String?, enabled:Boolean, onOpen:(DotItem)->Unit, onReply:(DotItem)->Unit,
    onAlerts:()->Unit, example:(String)->Unit,
) {
    val c=MaterialTheme.colorScheme
    val scope=rememberCoroutineScope()
    val zone=ZoneId.systemDefault()
    val events=remember(tasks,alerts) { DotThread.events(tasks,alerts) }
    val scrollDown by remember(timeline){ derivedStateOf { timeline.firstVisibleItemIndex>0 || timeline.firstVisibleItemScrollOffset>550 } }
    LaunchedEffect(pending,events.firstOrNull()?.id) {
        if(pending!=null || !scrollDown) timeline.scrollToItem(0)
    }
    Box(modifier) {
        LazyColumn(Modifier.fillMaxSize().testTag("dot-thread"),state=timeline,reverseLayout=true,
            contentPadding=PaddingValues(start=18.dp,end=18.dp,bottom=10.dp,top=22.dp),
            verticalArrangement=Arrangement.spacedBy(18.dp,Alignment.Top)) {
            if(pending!=null) item(key="sending"){ DotMessage(pending,true) }
            itemsIndexed(events,key={_,e->e.id}) { index,e->
                Column(verticalArrangement=Arrangement.spacedBy(16.dp)) {
                    if(events.getOrNull(index+1)?.day(zone)!=e.day(zone)) {
                        Text(if(e.day(zone)==LocalDate.now(zone))solTr("今天","Today") else
                            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.ms)),
                            Modifier.align(Alignment.CenterHorizontally),color=c.onSurfaceVariant,style=MaterialTheme.typography.labelMedium)
                    }
                    e.item?.let { task -> DotReplyCard(task,{onOpen(task)},{onReply(task)},enabled) }
                    e.alert?.let { record ->
                        Surface(onAlerts,Modifier.fillMaxWidth(),enabled=enabled,shape=RoundedCornerShape(18.dp),color=c.surfaceContainerLow) {
                            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                Text(record.source+" · "+DotTime(record.createdMs),style=MaterialTheme.typography.labelMedium,color=c.onSurfaceVariant)
                                Text(record.text)
                                Text(solTr("查看主动消息","Review update"),style=MaterialTheme.typography.labelLarge,fontWeight=FontWeight.Medium)
                            }
                        }
                    }
                }
            }
            if (events.isEmpty() && pending==null) item(key="hello") {
                Column(Modifier.fillMaxWidth().padding(top=18.dp),horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    DotPortrait(look,Modifier.size(76.dp))
                    Text(solTr("你好，我是 ","Hi, I’m ")+name,style=MaterialTheme.typography.headlineSmall,
                        fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Text(solTr("从一件想跟进的事开始。","What would you like to follow up on?"),color=c.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    listOf(
                        solTr("整理今天的待办","Prioritize my day") to solTr("帮我把下面的事按紧急程度排好，列出今天可以先做的三步。","Help me organize my to-do list and pick three steps to take today."),
                        solTr("拆解一个目标","Plan a project") to solTr("帮我把这个目标拆成阶段，列出验收标准和可能的风险。","Break this goal into milestones, acceptance criteria and risks."),
                        solTr("准备下一次会议","Prepare for a meeting") to solTr("根据这些材料，列一份精简议程和会前需要确认的问题。","Draft an agenda and list the questions to resolve beforehand.")
                    ).forEach { (label,prompt)->
                        Surface({example(prompt)},Modifier.fillMaxWidth(),enabled=enabled,color=c.surfaceContainerLow,shape=RoundedCornerShape(18.dp)) {
                            Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically) {
                                Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyLarge)
                                Icon(Icons.Rounded.Add,null,Modifier.size(20.dp),tint=c.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        if(scrollDown) FilledTonalIconButton({scope.launch {timeline.animateScrollToItem(0)}},Modifier.align(Alignment.BottomCenter)) {
            Icon(Icons.Rounded.KeyboardArrowDown,solTr("回到最新消息","Go to latest"))
        }
    }
}

@Composable
private fun DotMic() {
    val ink=MaterialTheme.colorScheme.onSurface
    val label=solTr("语音输入","Dictate")
    Canvas(Modifier.size(22.dp).semantics{contentDescription=label}) {
        val s=size.width/24f
        val pen=Stroke(1.85f*s,cap=StrokeCap.Round)
        drawRoundRect(ink,Offset(9*s,2*s),Size(6*s,12*s),CornerRadius(3*s),style=pen)
        drawArc(ink,0f,180f,false,Offset(5*s,4*s),Size(14*s,14*s),style=pen)
        drawLine(ink,Offset(12*s,18*s),Offset(12*s,22*s),pen.width,StrokeCap.Round)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DotComposeBar(text:String, change:(String)->Unit, name:String, allowed:Boolean, canSend:Boolean,
                            waiting:Boolean, note:String?, noteClick:()->Unit, addText:()->Unit,
                            photo:()->Unit, dictate:()->Unit, send:()->Unit) {
    var menu by remember {mutableStateOf(false)}
    val c=MaterialTheme.colorScheme
    val keyboardOpen = WindowInsets.isImeVisible
    // Preserve the IME composing range while typing. A quote/import should place the caret at the end.
    var editor by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val visibleValue = if (editor.text == text) editor else TextFieldValue(text, TextRange(text.length))
    SideEffect { if (editor.text != text) editor = visibleValue }
    Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal=12.dp,vertical=8.dp)) {
        if(note!=null) Text(note,Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick=noteClick)
            .padding(horizontal=10.dp,vertical=8.dp),color=c.onSurfaceVariant,style=MaterialTheme.typography.bodySmall,
            maxLines=if (keyboardOpen) 2 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis)
        Surface(Modifier.fillMaxWidth(),color=c.surfaceContainerLow,shape=RoundedCornerShape(26.dp)) {
            Row(Modifier.padding(3.dp),verticalAlignment=Alignment.Bottom) {
                Box {
                    IconButton({menu=true},enabled=allowed) { Icon(Icons.Rounded.Add,solTr("添加内容","Add content")) }
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem({Text(solTr("提取照片文字","Read text from a photo"))},{menu=false;photo()})
                        DropdownMenuItem({Text(solTr("导入文本文件","Import a text file"))},{menu=false;addText()})
                    }
                }
                androidx.compose.foundation.text.BasicTextField(visibleValue,{ next ->
                    editor=next
                    if (next.text != text) change(next.text)
                },
                    Modifier.weight(1f).heightIn(min=48.dp).testTag("dot-input"),maxLines=if(keyboardOpen) 3 else 5,
                    textStyle=MaterialTheme.typography.bodyLarge.copy(color=c.onSurface),
                    cursorBrush=androidx.compose.ui.graphics.SolidColor(c.onSurface),
                    decorationBox={inner->
                        Box(Modifier.padding(vertical=12.dp),contentAlignment=Alignment.CenterStart) {
                            if(text.isEmpty())Text(solTr("发消息给 ","Message ")+name,color=c.onSurfaceVariant,
                                style=MaterialTheme.typography.bodyLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                            inner()
                        }
                    })
                if(text.isBlank() && !waiting) IconButton(dictate,enabled=allowed){DotMic()}
                else FilledIconButton(send,enabled=waiting || canSend,
                    colors=IconButtonDefaults.filledIconButtonColors(containerColor=c.onSurface,contentColor=c.surface)) {
                    val label=if(waiting)solTr("停止等待","Stop waiting") else solTr("发送","Send")
                    val color=LocalContentColor.current
                    Canvas(Modifier.size(20.dp).semantics{contentDescription=label}) {
                        val d=size.width
                        if(waiting) drawRoundRect(color,Offset(.16f*d,.16f*d),Size(.68f*d,.68f*d),CornerRadius(d*.12f))
                        else {
                            val p=Offset(.5f*d,.12f*d)
                            for(end in listOf(Offset(.17f*d,.45f*d),Offset(.83f*d,.45f*d),Offset(.5f*d,.9f*d)))
                                drawLine(color,p,end,.1f*d,StrokeCap.Round)
                        }
                    }
                }
            }
        }
    }
}
@Composable
internal fun DotWorkspaceHeader(
    name:String,look:DotAppearance,pane:DotPane,count:Int,selection:(DotPane)->Unit,
    edit:()->Unit,back:()->Unit,refresh:()->Unit,enabled:Boolean,
) {
    val colors=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min=62.dp),verticalAlignment=Alignment.CenterVertically) {
        DotBack(false,back)
        DotPortrait(look,Modifier.size(40.dp))
        Spacer(Modifier.width(12.dp))
        Text(name,Modifier.weight(1f),fontWeight=FontWeight.SemiBold,fontSize=20.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
        IconButton(edit, enabled=enabled) {Icon(Icons.Rounded.Edit,solTr("编辑个人资料","Edit profile"))}
        IconButton(refresh, enabled=enabled) {Icon(Icons.Rounded.Refresh,solTr("刷新","Refresh"))}
    }
    val scroll=rememberScrollState()
    LaunchedEffect(pane) {
        if(pane==DotPane.CUSTOMIZE) scroll.scrollTo(scroll.maxValue)
        if(pane==DotPane.ACTIVITY) scroll.scrollTo(0)
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal=12.dp,vertical=5.dp),
        horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        DotPane.entries.forEach { p->
            val active=pane==p
            val title=when(p) {
                DotPane.ACTIVITY -> solTr("活动","Activity")
                DotPane.SCHEDULED -> solTr("定时","Scheduled") + if(count>0) "  $count" else ""
                DotPane.CUSTOMIZE -> solTr("自定义","Customize")
            }
            Surface({selection(p)},Modifier.testTag("dot-pane-"+p.name).semantics{selected=active},
                shape=CircleShape,color=if(active)colors.surfaceContainerHigh else colors.background) {
                Text(title,Modifier.padding(horizontal=16.dp,vertical=11.dp),fontSize=14.sp,
                    fontWeight=if(active)FontWeight.SemiBold else FontWeight.Normal,
                    color=if(active)colors.onSurface else colors.onSurfaceVariant)
            }
        }
    }
    HorizontalDivider(color=colors.outlineVariant.copy(alpha=.45f))
}

@Composable
internal fun DotActivityFeed(
    modifier:Modifier, tasks:List<DotItem>, scheduled:Boolean, reminders:Map<String,String>,
    filter:DotFilter,changeFilter:(DotFilter)->Unit,query:String,search:(String)->Unit,
    open:(DotItem)->Unit,showAll:()->Unit,enabled:Boolean,
) {
    val c=MaterialTheme.colorScheme
    val results=remember(tasks,query,filter,scheduled,reminders) {
        DotThread.filter(tasks,query,filter,if (scheduled)reminders.keys else null)
    }
    LazyColumn(modifier.testTag("dot-activity"),contentPadding=PaddingValues(horizontal=16.dp,vertical=10.dp)) {
        item("search") {
            OutlinedTextField(query,search,Modifier.fillMaxWidth(),singleLine=true,shape=CircleShape,
                placeholder={Text(solTr("搜索请求或回复","Search tasks"),maxLines=1,overflow=TextOverflow.Ellipsis)},
                leadingIcon={Icon(Icons.Rounded.Search,null)},
                trailingIcon={
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if (!scheduled) Text("${tasks.size}/20",
                            Modifier.padding(end=if (query.isEmpty()) 16.dp else 0.dp),
                            style=MaterialTheme.typography.labelMedium,color=c.onSurfaceVariant,maxLines=1)
                        if(query.isNotEmpty()) IconButton({search("")}) {Icon(Icons.Rounded.Close,solTr("清空","Clear"))}
                    }
                },
                colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=c.outlineVariant.copy(alpha=.35f),
                    unfocusedContainerColor=c.surfaceContainerLow,focusedBorderColor=c.outlineVariant))
            if(!scheduled) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical=4.dp),
                horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                for(f in DotFilter.entries) {
                    FilterChip(filter==f,{changeFilter(f)},label={Text(when(f) {
                        DotFilter.ALL -> solTr("全部","All")
                        DotFilter.OPEN -> solTr("待跟进","Open")
                        DotFilter.DONE -> solTr("已结束","Closed")
                    })},shape=CircleShape)
                }
            } else Text(solTr("按所选时区提醒，不自动执行。",
                "Reminders use your time zone. Tasks only run when you choose."),
                Modifier.padding(vertical=12.dp),style=MaterialTheme.typography.bodySmall,color=c.onSurfaceVariant)
        }
        if(results.isEmpty()) item("none") {
            Column(Modifier.fillMaxWidth().padding(vertical=32.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                Text(when{
                    query.isNotEmpty() -> solTr("没有匹配的任务","No matching tasks")
                    scheduled -> solTr("还没有设置提醒","No reminders scheduled")
                    tasks.isEmpty() -> solTr("发出第一条消息后，任务会出现在这里。","Your first message will appear here as a task.")
                    else -> solTr("暂时没有这类任务","No tasks in this view")
                },color=c.onSurfaceVariant)
                if (query.isNotEmpty()) TextButton({search("")}) { Text(solTr("清除搜索","Clear search")) }
                else if(scheduled || filter!=DotFilter.ALL) TextButton(showAll){ Text(solTr("查看全部活动","View all activity")) }
            }
        }
        itemsIndexed(results,key={_,task->task.id}){ _,task->
            Column(Modifier.fillMaxWidth().clickable(enabled=enabled){open(task)}.padding(vertical=14.dp),
                verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(remember(task.text) { task.text.dotPreview() },Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Medium)
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,null,tint=c.onSurfaceVariant,modifier=Modifier.size(18.dp))
                }
                if (task.answer.isNotBlank())Text(remember(task.answer) { task.answer.dotPreview() },maxLines=2,overflow=TextOverflow.Ellipsis,
                    style=MaterialTheme.typography.bodyMedium,color=c.onSurfaceVariant)
                Text(DotStateLabel(task.state)+" · "+DotTime(task.createdMs,true),
                    style=MaterialTheme.typography.labelMedium,color=c.onSurfaceVariant)
                reminders[task.id]?.let{ Text(it,style=MaterialTheme.typography.labelLarge,color=c.primary) }
            }
            HorizontalDivider(color=c.outlineVariant.copy(alpha=.45f))
        }
    }
}

@Composable
internal fun DotDetailTimeline(item:DotItem, name:String) {
    val c=MaterialTheme.colorScheme
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text(solTr("时间线","Timeline"),Modifier.weight(1f),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
        Text(DotStateLabel(item.state),style=MaterialTheme.typography.labelMedium,color=c.onSurfaceVariant)
    }
    val marks=buildList {
        add(DotTime(item.createdMs,true) to item.text)
        if(item.answer.isNotBlank())add(name to item.answer)
        when (item.state) {
            "pending" -> add(solTr("等待回复","Pending") to solTr("刷新查看进度。若请求已中断，可以取消该任务。","Refresh to check progress. You can cancel an interrupted task."))
            "done" -> add(solTr("已标记完成","Marked complete") to "")
            "cancelled" -> add(solTr("已取消","Canceled") to "")
        }
    }
    marks.forEachIndexed { i,entry->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Column(Modifier.width(22.dp).fillMaxHeight().padding(top=6.dp)) {
                Box(Modifier.size(9.dp).background(if(i==marks.lastIndex)c.onSurface else c.outline,CircleShape))
                if(i<marks.lastIndex)Box(Modifier.padding(start=4.dp).width(1.dp).weight(1f).background(c.outlineVariant))
            }
            Column(Modifier.weight(1f).padding(bottom=12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(entry.first,style=MaterialTheme.typography.labelLarge,color=c.onSurfaceVariant)
                if(entry.second.isNotEmpty()) SelectionContainer {Text(entry.second,style=MaterialTheme.typography.bodyLarge)}
            }
        }
    }
}

@Composable
internal fun DotOption(title:String, subtitle:String, enabled:Boolean=true, go:()->Unit) {
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(enabled=enabled,onClick=go)
        .padding(vertical=10.dp,horizontal=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end=6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,style=MaterialTheme.typography.titleMedium)
            Text(subtitle,style=MaterialTheme.typography.bodySmall,color=c.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,null,tint=c.onSurfaceVariant)
    }
}
