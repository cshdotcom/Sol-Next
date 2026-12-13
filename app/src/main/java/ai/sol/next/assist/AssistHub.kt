package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.i18n.LocalSolLanguage
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun glyph(key:String)=when(key){
    "speech"->OrbitIconKind.MIC
    "call"->OrbitIconKind.PHONE_CALL
    "meeting"->OrbitIconKind.VIRTUAL_PHONE
    "travel"->OrbitIconKind.POP_OUT
    "write"->OrbitIconKind.EDIT
    "notes"->OrbitIconKind.FILE
    "transcript"->OrbitIconKind.SPEAKER
    "social"->OrbitIconKind.SEND
    "browse"->OrbitIconKind.SEARCH
    "ask"->OrbitIconKind.BRAIN
    "read"->OrbitIconKind.EXPAND
    "clipboard"->OrbitIconKind.COPY
    "photo"->OrbitIconKind.PHOTO
    "creative"->OrbitIconKind.GEM
    "clean"->OrbitIconKind.FILTER
    "wallpaper"->OrbitIconKind.LAYERS
    else->OrbitIconKind.CLOCK
}

@Composable internal fun BriefCover(code:String,count:Int?=null,navigate:()->Unit,primary:String?=null) {
    val now=LocalDateTime.now()
    val day=now.hour in 6..17
    val dusk=now.hour in 17..20
    val top=if(dusk)Color(0xFF634D86) else if(day)Color(0xFF2449AD) else Color(0xFF122655)
    val bottom=if(dusk)Color(0xFFEF8C63) else if(day)Color(0xFF528EE0) else Color(0xFF424C93)
    fun l(c:String,e:String,r:String)=AssistLabel(c,e,r).inLanguage(code)
    val language=Locale.forLanguageTag(code.replace('_','-'))
    val hint=primary ?:l("看日程、待办与跟进","Agenda and follow-ups","Дела и ответы")
    val title=if(count==null)AssistCatalog.byId.getValue("brief").title.inLanguage(code) else
        if(count==0)l("空闲时光","All clear","Свободное время") else l("$count 项动态","$count updates","События · $count")
    Box(Modifier.fillMaxWidth().heightIn(min=140.dp).clip(RoundedCornerShape(24.dp))
        .background(Brush.linearGradient(listOf(top,bottom))).clickable(onClick=navigate).testTag("assist-cover")) {
        Canvas(Modifier.matchParentSize()) {
            val w=size.width;val h=size.height
            val x=w*.811f;val y=h*.396f
            val radius=minOf(h*.195f,w*.114f)
            for(k in 3 downTo 1)drawCircle(Color.White.copy(alpha=.065f),radius*(1f+k*.43f),Offset(x,y))
            drawCircle(if(day)Color(0xFFFFE0A5) else Color(0xFFE9F2FF),radius,Offset(x,y))
            for(layer in 0..2) {
                val height=h*(.66f+layer*.105f)
                val curve=Path().apply {
                    moveTo(0f,h);lineTo(0f,height)
                    cubicTo(w*.46f,h*(1.12f-layer*.04f),w*.68f,h*(.26f+layer*.2f),w,height)
                    lineTo(w,h);close()
                }
                drawPath(curve,Color(0xFF0A254A).copy(alpha=.20f+.12f*layer))
            }
            drawRect(Brush.horizontalGradient(listOf(top.copy(alpha=.84f),top.copy(alpha=.24f),Color.Transparent)))
        }
        Column(Modifier.fillMaxWidth(.78f).padding(start=19.dp,top=16.dp,end=4.dp,bottom=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(now.format(DateTimeFormatter.ofPattern("MMM d  ·  EEE",language)),color=Color.White.copy(alpha=.84f),fontSize=12.sp)
            Text(title,color=Color.White,fontSize=23.sp,lineHeight=27.sp,fontWeight=FontWeight.SemiBold)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(hint,Modifier.weight(1f,false),color=Color.White,fontSize=13.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                OrbitIcon(OrbitIconKind.CHEVRON_RIGHT,Color.White,14.dp)
            }
        }
    }
}

@Composable internal fun AssistHub(app:SolNextApp,initial:String,close:()->Unit,external:(String)->Unit) {
    val user by app.auth.account.collectAsState()
    val thread by app.conversations.activeThreadId.collectAsState()
    val owner=remember {user?.uid to thread}
    val code=LocalSolLanguage.current.code
    var selected by rememberSaveable(initial){mutableStateOf(initial)}
    val start=initial=="assist"
    var query by rememberSaveable{mutableStateOf("")}
    val colors=MaterialTheme.colorScheme
    fun l(c:String,e:String,r:String)=AssistLabel(c,e,r).inLanguage(code)
    fun exit(){AssistBridge.clear();close()}
    if(owner!=(user?.uid to thread)) {LaunchedEffect(Unit){exit()};return}
    fun back(){
        if(selected!="assist") {selected="assist";AssistBridge.clear()}
        else exit()
    }
    fun open(key:String) {
        if(owner!=(app.auth.account.value?.uid to app.conversations.activeThread().id))return
        if(key=="assist" || key in AssistCatalog.byId)selected=key
        else external(key)
    }
    val current=AssistCatalog.byId[selected]
    val title=current?.title?.inLanguage(code) ?:l("个人助理","Personal assistant","Помощник")
    Dialog(onDismissRequest={if(!start&&selected==initial)exit() else back()},
        properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        Surface(Modifier.fillMaxSize().testTag("assist-hub"),color=colors.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(current!=null)IconButton({back()},Modifier.testTag("assist-back")){
                        OrbitIcon(OrbitIconKind.CHAT_BACK,colors.onSurface,20.dp)
                    }
                    Text(title,Modifier.weight(1f).padding(start=if(current==null)14.dp else 2.dp),fontSize=21.sp,
                        fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    IconButton({exit()},Modifier.testTag("assist-close")){OrbitIcon(OrbitIconKind.CLOSE,colors.onSurfaceVariant,19.dp)}
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    key(selected) {
                        when(selected) {
                            "brief" -> AssistBrief(app,code,::open)
                            "call","speech","meeting","travel","transcript" -> SpokenTools(app,selected,::open)
                            "photo","creative","clean","wallpaper" -> CreativeTools(app,selected,::open)
                            "write","ask","notes","social","browse","read","clipboard" -> DeskTools(app,selected,::open)
                            else -> {
                                val targets=AssistCatalog.all.filter { spec->
                                    query.isBlank() || (listOf(spec.title.cn,spec.title.tw,spec.title.en,spec.title.ru,
                                        spec.hint.inLanguage(code),spec.id)+spec.aliases).any { it.contains(query.trim(),true) }
                                }
                                LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(horizontal=16.dp,vertical=7.dp),
                                    verticalArrangement=Arrangement.spacedBy(9.dp)) {
                                    item {
                                        OutlinedTextField(query,{query=it.take(64)},Modifier.fillMaxWidth().testTag("assist-search"),
                                            singleLine=true,shape=RoundedCornerShape(20.dp),
                                            leadingIcon={OrbitIcon(OrbitIconKind.SEARCH,colors.onSurfaceVariant,17.dp)},
                                            placeholder={Text(l("搜索助理工具","Find a tool","Найти инструмент"))})
                                    }
                                    if(targets.any {it.id=="brief"})item {BriefCover(code,navigate={open("brief")})}
                                    if(targets.isEmpty())item {Text(l("没有找到相关工具","No matching tools","Нет совпадений"),Modifier.padding(16.dp))}
                                    AssistCatalog.groups.forEachIndexed { i,group->
                                        val members=targets.filter {it.group==i}
                                        if(members.isNotEmpty()) {
                                            item {Text(group.inLanguage(code),fontWeight=FontWeight.Medium,
                                                color=colors.onSurfaceVariant,fontSize=13.sp,modifier=Modifier.padding(start=3.dp,top=10.dp))}
                                            members.chunked(2).forEach {row->
                                                item(key=row.first().id){
                                                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                                        for(entry in row) {
                                                            val accent=listOf(Color(0xFF4472D9),Color(0xFF218B80),Color(0xFF9968C3),Color(0xFFC26953))[i]
                                                            Surface(onClick={open(entry.id)},modifier=Modifier.weight(1f).fillMaxHeight().testTag("assist-"+entry.id),
                                                                shape=RoundedCornerShape(18.dp),color=colors.surfaceContainerLow) {
                                                                Column(Modifier.padding(13.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                                                    OrbitIcon(glyph(entry.id),accent,22.dp)
                                                                    Text(entry.title.inLanguage(code),fontWeight=FontWeight.SemiBold,fontSize=15.sp,lineHeight=19.sp)
                                                                    Text(entry.hint.inLanguage(code),fontSize=12.sp,lineHeight=16.sp,color=colors.onSurfaceVariant)
                                                                }
                                                            }
                                                        }
                                                        if(row.size==1)Spacer(Modifier.weight(1f))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    item {Spacer(Modifier.height(14.dp))}
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
