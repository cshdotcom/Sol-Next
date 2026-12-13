package ai.sol.next.canvas.orbit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The same paper, type and spacing are used for overlays opened outside the canvas host. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun OrbitWorkSheet(onDismiss:()->Unit,content:@Composable ColumnScope.()->Unit) {
    val p=rememberOrbitPalette(MaterialTheme.colorScheme.surface.luminance()<.43f)
    OrbitWorkspaceTheme(p) {
        ModalBottomSheet(
            onDismissRequest=onDismiss, sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
            containerColor=p.bg,contentColor=p.ink,tonalElevation=0.dp,
            shape=RoundedCornerShape(topStart=26.dp,topEnd=26.dp),
            dragHandle={ Box(Modifier.padding(vertical=12.dp).size(38.dp,4.dp).background(p.ink3.copy(alpha=.45f),CircleShape)) },
            content=content
        )
    }
}

@Composable internal fun WorkHeading(title:String,icon:OrbitIconKind,modifier:Modifier=Modifier) {
    val colors=MaterialTheme.colorScheme
    Row(modifier,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(39.dp).background(colors.primaryContainer,CircleShape),contentAlignment=Alignment.Center) {
            OrbitIcon(icon,colors.onPrimaryContainer,20.dp)
        }
        val headingSize=if(title.length>12 || LocalDensity.current.fontScale>1.2f)21.sp else 24.sp
        Text(title,modifier=Modifier.weight(1f),color=colors.onSurface,fontFamily=FontFamily.Serif,
            fontSize=headingSize,lineHeight=headingSize*1.26f,fontWeight=FontWeight.SemiBold,letterSpacing=.2.sp)
    }
}

@Composable internal fun WorkSection(title:String,count:Int?=null) {
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top=5.dp,bottom=1.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(9.dp)) {
        Box(Modifier.size(4.dp,15.dp).background(Color(0xFFC59B5B),CircleShape))
        Text(title,Modifier.weight(1f),color=c.onSurface,fontSize=16.sp,lineHeight=22.sp,fontWeight=FontWeight.SemiBold)
        if(count!=null)Text(count.toString().padStart(2,'0'),color=c.onSurfaceVariant,style=MaterialTheme.typography.labelMedium,
            letterSpacing=.8.sp,fontFamily=FontFamily.Monospace)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun WorkTabs(labels:List<String>,selected:Int,onSelect:(Int)->Unit) {
    val c=MaterialTheme.colorScheme
    val scroll=rememberScrollState()
    val positions=remember(labels){ mutableStateMapOf<Int,Int>() }
    LaunchedEffect(selected,positions[selected],scroll.maxValue) {
        positions[selected]?.let { x->scroll.scrollTo((x-32).coerceAtLeast(0)) }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        labels.forEachIndexed { index,item ->
            val current=selected==index
            Surface(selected=current,onClick={onSelect(index)},color=if(current)c.primary else Color.Transparent,
                contentColor=if(current)c.onPrimary else c.onSurfaceVariant,shape=RoundedCornerShape(15.dp),
                modifier=Modifier.onGloballyPositioned { positions[index]=it.positionInParent().x.toInt() }) {
                Text(item,Modifier.padding(vertical=10.dp,horizontal=13.dp),fontSize=14.sp,lineHeight=19.sp,
                    fontWeight=if(current)FontWeight.SemiBold else FontWeight.Medium)
            }
        }
    }
}

@Composable internal fun WorkSearch(value:String,onChange:(String)->Unit,caption:String,modifier:Modifier=Modifier) {
    val c=MaterialTheme.colorScheme
    val clear=when(ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')) {
        "ru"->"Очистить поиск"
        "en"->"Clear search"
        else->ai.sol.next.i18n.solUi("清空搜索")
    }
    OutlinedTextField(value,onChange,modifier.fillMaxWidth(),singleLine=true,shape=RoundedCornerShape(17.dp),
        leadingIcon={OrbitIcon(OrbitIconKind.SEARCH,c.onSurfaceVariant,20.dp)},
        label={Text(caption,maxLines=1,overflow=TextOverflow.Ellipsis)},
        trailingIcon=if(value.isEmpty())null else { { IconButton({onChange("")},modifier=Modifier.semantics {contentDescription=clear}) {OrbitIcon(OrbitIconKind.CLOSE,c.onSurface,17.dp)} } },
        colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=c.outlineVariant,focusedBorderColor=c.primary,
            unfocusedContainerColor=c.surface,focusedContainerColor=c.surface))
}

@Composable internal fun WorkPanel(modifier:Modifier=Modifier,toned:Boolean=false,content:@Composable ColumnScope.()->Unit) {
    val c=MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(),shape=RoundedCornerShape(19.dp),color=if(toned)c.primaryContainer else c.surface,
        contentColor=if(toned)c.onPrimaryContainer else c.onSurface,border=if(toned)null else BorderStroke(.7.dp,c.outlineVariant)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(9.dp),content=content)
    }
}

/** One large target per action. No separate, competing tap target for the chevron. */
@Composable internal fun WorkEntry(title:String,subtitle:String,icon:OrbitIconKind,modifier:Modifier=Modifier,
    selected:Boolean=false,enabled:Boolean=true,onClick:()->Unit) {
    val c=MaterialTheme.colorScheme
    Surface(onClick=onClick,enabled=enabled,modifier=modifier.fillMaxWidth(),
        shape=RoundedCornerShape(17.dp),color=if(selected)c.primaryContainer else c.surface,
        border=BorderStroke(if(selected)1.1.dp else .65.dp,if(selected)c.primary else c.outlineVariant)) {
        Row(Modifier.padding(horizontal=14.dp,vertical=13.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(37.dp).background(if(selected)c.primary else c.primaryContainer,RoundedCornerShape(12.dp)),
                contentAlignment=Alignment.Center) {
                OrbitIcon(icon,if(selected)c.onPrimary else c.onPrimaryContainer,19.dp)
            }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Text(title,color=c.onSurface,fontSize=15.sp,lineHeight=21.sp,fontWeight=FontWeight.SemiBold,
                    maxLines=3,overflow=TextOverflow.Ellipsis)
                if(subtitle.isNotBlank())Text(subtitle,color=c.onSurfaceVariant,fontSize=13.sp,lineHeight=18.sp,
                    maxLines=3,overflow=TextOverflow.Ellipsis)
            }
            if(enabled)OrbitIcon(if(selected)OrbitIconKind.CHECK else OrbitIconKind.CHEVRON_RIGHT,c.primary,15.dp)
        }
    }
}

@Composable internal fun <T> WorkGrid(entries:List<T>,content:@Composable (T)->Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns=if(maxWidth.value / LocalDensity.current.fontScale>=540)2 else 1
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            entries.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    group.forEach { item->Box(Modifier.weight(1f)){content(item)} }
                    if(group.size<columns)Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun WorkActions(content:@Composable ()->Unit) {
    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),
        verticalArrangement=Arrangement.spacedBy(4.dp)){content()}
}

@Composable internal fun WorkStep(index:Int,title:String) {
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.Top) {
        Text(index.toString().padStart(2,'0'),Modifier.background(c.primaryContainer,RoundedCornerShape(8.dp))
            .padding(vertical=5.dp,horizontal=8.dp),color=c.onPrimaryContainer,fontSize=13.sp,
            fontFamily=FontFamily.Monospace,fontWeight=FontWeight.SemiBold)
        Text(title,Modifier.weight(1f).padding(top=3.dp),style=MaterialTheme.typography.bodyMedium)
    }
}
