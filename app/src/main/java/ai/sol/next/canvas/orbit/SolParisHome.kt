package ai.sol.next.canvas.orbit

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.LocalSolReduceMotion
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.util.Locale
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private data class LaunchItem(val icon:OrbitIconKind,val title:String,val action:()->Unit)

@Composable
internal fun SolParisHome(
    p:OrbitPalette,language:String,heading:String,agentLine:String?,task:Boolean,ime:Boolean,
    petName:String,screenName:String,ready:Boolean,count:Int,cards:List<OrbitStarterPromptCard>,
    onPet:()->Unit,onWorkspace:()->Unit,onDesk:()->Unit,onResults:()->Unit,onScreens:()->Unit,
    onMore:()->Unit,onPrompt:(String)->Unit,modifier:Modifier=Modifier,
) {
    val locale=remember(language){Locale.forLanguageTag(language)}
    val isRu=language.startsWith("ru")
    @Composable fun tr(c:String,e:String,r:String)=if(isRu)r else solTr(c,e)
    val day=LocalDate.now()
    val date=remember(day,locale){DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(day)}
    val compact=ime
    val reduce=LocalSolReduceMotion.current
    val show=remember{Animatable(if(reduce)1f else 0f)}
    LaunchedEffect(Unit){if(!reduce)show.animateTo(1f,tween(340,easing=FastOutSlowInEasing))}
    val scroll=rememberScrollState()
    LaunchedEffect(task){scroll.scrollTo(0)}
    Box(modifier,contentAlignment=Alignment.TopCenter) {
        Column(Modifier.widthIn(max=620.dp).fillMaxWidth().verticalScroll(scroll)
            .graphicsLayer { alpha=show.value;translationY=(1f-show.value)*12.dp.toPx() }
            .padding(start=20.dp,end=20.dp,top=if(compact)4.dp else 14.dp,bottom=14.dp)) {
            if(!compact) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(if(p.isDark) Color(0xFFF4C78A) else Color(0xFFB17B3F),CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(date,color=p.ink2,fontSize=12.sp,fontWeight=FontWeight.Medium,letterSpacing=.55.sp)
                Spacer(Modifier.weight(1f))
                if(count>0) TextButton(onClick=onDesk,contentPadding=PaddingValues(horizontal=6.dp,vertical=0.dp)){
                    Text(tr("$count 项进行中","$count active","В работе · $count"),color=p.blue,fontSize=13.sp)
                }
            }
            Text(heading,color=p.ink,fontFamily=FontFamily.Serif,
                fontWeight=FontWeight.Medium,fontSize=if(compact)22.sp else 30.sp,
                lineHeight=if(compact)29.sp else 39.sp,letterSpacing=(-.6).sp,
                modifier=Modifier.padding(top=5.dp,bottom=if(compact)4.dp else 14.dp))
            if(!agentLine.isNullOrBlank() && !compact) {
                Text(agentLine,color=p.ink2,fontSize=14.sp,lineHeight=21.sp,maxLines=3,overflow=TextOverflow.Ellipsis)
                Spacer(Modifier.height(12.dp))
            }
            if(!compact) {
                val shape=RoundedCornerShape(24.dp)
                Box(Modifier.fillMaxWidth().aspectRatio(2.21f).clip(shape).clickable(onClick=onPet)) {
                    Image(painterResource(R.drawable.sol_paris_sky),contentDescription=tr("打开伙伴","Open companion","Открыть спутника"),
                        modifier=Modifier.matchParentSize(),contentScale=ContentScale.Crop)
                    Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                        Color(0xFF152142).copy(alpha=if(p.isDark).23f else .015f),Color.Transparent,Color(0x69101832)))))
                    Row(Modifier.align(Alignment.BottomStart).padding(15.dp,12.dp),verticalAlignment=Alignment.CenterVertically){
                        Text(petName.ifBlank{"Sol"},color=Color.White,fontWeight=FontWeight.SemiBold,fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.widthIn(max=160.dp))
                        Spacer(Modifier.width(5.dp));OrbitIcon(OrbitIconKind.CHEVRON_RIGHT,Color.White,12.dp)
                    }
                }
                Spacer(Modifier.height(17.dp))
            }
            val nav=listOf(
                LaunchItem(OrbitIconKind.GRID_LIBRARY,tr("工作区","Workspace","Рабочая область"),onWorkspace),
                LaunchItem(OrbitIconKind.LAYERS,tr("任务","Tasks","Задачи"),onDesk),
                LaunchItem(OrbitIconKind.FILE,tr("成果","Results","Результаты"),onResults),
                LaunchItem(OrbitIconKind.MORE_HORIZ,tr("更多","More","Ещё"),onMore))
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow=maxWidth<330.dp || isRu || androidx.compose.ui.platform.LocalDensity.current.fontScale>1.18f
                Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    nav.chunked(if(narrow)2 else 4).forEach {group->
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                            group.forEach {item->
                                val active=item==nav.first()
                                val tint=if(active)p.onBlue else p.blue
                                val badge: @Composable ()->Unit = {
                                    Box(Modifier.size(if(narrow)36.dp else 46.dp).background(if(active)p.blue else p.blueContainer,RoundedCornerShape(if(narrow)12.dp else 16.dp)),contentAlignment=Alignment.Center){
                                        OrbitIcon(item.icon,tint,if(narrow)18.dp else 21.dp)
                                    }
                                }
                                val tile=Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(onClick=item.action)
                                if(narrow)Row(tile.heightIn(min=48.dp).padding(end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                                    badge();Spacer(Modifier.width(7.dp))
                                    Text(item.title,color=p.ink,fontWeight=FontWeight.Medium,fontSize=13.sp,lineHeight=17.sp)
                                } else Column(tile.padding(vertical=4.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                    badge();Spacer(Modifier.height(7.dp))
                                    Text(item.title,color=p.ink,fontWeight=FontWeight.Medium,fontSize=13.sp,lineHeight=17.sp,textAlign=TextAlign.Center)
                                }
                            }
                        }
                    }
                }
            }
            if(task || ready) {
                Row(Modifier.fillMaxWidth().padding(top=10.dp).clip(RoundedCornerShape(16.dp))
                    .background(p.surfaceHigh).clickable(onClick=onScreens).heightIn(min=52.dp).padding(horizontal=14.dp,vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    OrbitIcon(OrbitIconKind.VIRTUAL_PHONE,if(ready)p.green else p.blue,19.dp)
                    Text(if(ready)screenName.ifBlank{tr("虚拟屏已就绪","Virtual display ready","Виртуальный экран готов")}
                        else tr("打开虚拟屏","Open virtual display","Открыть виртуальный экран"),Modifier.weight(1f),color=p.ink,fontSize=14.sp)
                    OrbitIcon(OrbitIconKind.CHEVRON_RIGHT,p.ink3,14.dp)
                }
            }
            if(!compact && cards.isNotEmpty()){
                var offset by remember(cards){mutableIntStateOf(0)}
                Row(Modifier.fillMaxWidth().padding(top=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(tr("试试这样开始","Suggestions","Идеи для начала"),Modifier.weight(1f),color=p.ink2,fontWeight=FontWeight.Medium,fontSize=14.sp)
                    if(cards.size>2) IconButton(onClick={offset=(offset+2)%cards.size}) {
                        OrbitIcon(OrbitIconKind.REFRESH,p.ink2,16.dp)
                    }
                }
                repeat(minOf(2,cards.size)) { index ->
                    val example=cards[(offset+index)%cards.size]
                    HorizontalDivider(color=p.hairline)
                    Row(Modifier.fillMaxWidth().clickable { onPrompt(example.prompt) }.heightIn(min=50.dp).padding(vertical=11.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        OrbitIcon(example.icon,p.blue,17.dp)
                        Text(example.title,Modifier.weight(1f),color=p.ink,fontSize=15.sp,lineHeight=21.sp)
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT,p.ink3,14.dp)
                    }
                }
            }
            if (!compact) {
                (LocalContext.current.applicationContext as? SolNextApp)?.let { app ->
                    Spacer(Modifier.height(14.dp))
                    SolHomeCommunityRow(app, p)
                }
            }
        }
    }
}
