package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.TurnUsageText
import ai.sol.next.core.net.LiveUsage
import ai.sol.next.i18n.LocalSolLanguage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import ai.sol.next.core.net.LiveStats
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Subscribe at the leaf. Neither a sibling turn nor the outer chat list observes usage ticks. */
@Composable internal fun OrbitTurnUsage(turnId:String,palette:OrbitPalette?=null,pinned:Boolean=false) {
    if(turnId.isBlank())return
    key(turnId) {
        val stats by remember(turnId) {
            LiveUsage.snapshots.map {it[turnId]}.distinctUntilChanged()
        }.collectAsState(initial=LiveUsage.snapshots.value[turnId])
        val s=stats ?: if(pinned) LiveStats(0,0,0,true,null,null,null,null,null,null,0,null,null,null,null) else null
        if(s!=null && (pinned || s.requests>0 || s.savedTokens!=null)) {
            var expanded by remember(turnId){mutableStateOf(false)}
            val p=palette ?: rememberOrbitPalette(MaterialTheme.colorScheme.surface.luminance()<.43f)
            val language=LocalSolLanguage.current.code
            val words=remember(language){TurnUsageText(language)}
            val style=MaterialTheme.typography.labelSmall.copy(fontSize=11.5.sp,lineHeight=16.sp,
                fontFeatureSettings="tnum",letterSpacing=0.sp,fontWeight=FontWeight.Medium)
            val panel=if(pinned)Modifier.heightIn(max=if(expanded)168.dp else 96.dp).verticalScroll(rememberScrollState()) else Modifier
            Column(Modifier.fillMaxWidth().then(panel).clip(RoundedCornerShape(12.dp))
                .background(if(expanded)p.surfaceHigh else p.blueContainer.copy(alpha=.30f))
                .testTag("sol-turn-usage-$turnId")
                .clickable(role=Role.Button,onClickLabel=if(expanded)words.collapse else words.expand){expanded=!expanded}
                .padding(horizontal=10.dp,vertical=7.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    Column(Modifier.weight(1f)) {
                        if(pinned) {
                            val cells=words.cells(s)
                            for(row in 0..1) {
                                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    for(i in 0..1) {
                                        val cell=cells[row*2+i]
                                        Text(cell.first+"  "+cell.second,modifier=Modifier.weight(1f),style=style,
                                            color=if(i==0)p.blue else p.ink, maxLines=2,overflow=TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        } else {
                            Text(words.primary(s),style=style,color=p.blue,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Text(words.secondary(s),style=style,color=p.ink2,maxLines=2,overflow=TextOverflow.Ellipsis)
                        }
                    }
                    OrbitIcon(if(expanded)OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,p.ink2,14.dp)
                }
                if(expanded) {
                    Spacer(Modifier.height(7.dp))
                    for((label,value) in words.details(s)) {
                        Row(Modifier.fillMaxWidth().padding(vertical=2.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Text(label,Modifier.weight(1f),style=style,color=p.ink2)
                            Text(value,Modifier.weight(1f),style=style,color=p.ink,
                                textAlign=androidx.compose.ui.text.style.TextAlign.End)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(words.explanation(s),style=style.copy(fontWeight=FontWeight.Normal),color=p.ink2)
                }
            }
        }
    }
}
