package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.graph.TravelWorkflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType

@Composable internal fun ItineraryChangeEditor(app:SolNextApp,flow:TravelWorkflow,close:()->Unit) {
    val language by app.settings.appLanguage.collectAsState()
    fun tr(c:String,e:String,r:String)=when(language.substringBefore('-')){"ru"->r;"en"->e;else->c}
    var expanded by remember(flow){mutableStateOf(false)}
    OutlinedButton(onClick={expanded=!expanded}) {Text(tr("调整最近一次行程中的一站","Edit one stop in the latest itinerary","Изменить одну остановку маршрута"))}
    if(!expanded)return
    val legs=flow.plan.legs
    var index by remember(flow){mutableIntStateOf(0)}
    val stop=legs[index]
    var nights by remember(flow,index){mutableStateOf(stop.nights.toString())}
    var place by remember(flow,index){mutableStateOf(stop.attraction)}
    var message by remember(flow,index){mutableStateOf("")}
    var preview by remember(flow,index,nights,place){mutableStateOf<TravelWorkflow?>(null)}
    Text("${index+1}/${legs.size} · ${stop.day} · ${stop.from} → ${stop.to}")
    Row {
        TextButton(enabled=index>0,onClick={index--}) {Text(tr("上一站","Previous","Назад"))}
        TextButton(enabled=index<legs.lastIndex,onClick={index++}) {Text(tr("下一站","Next","Далее"))}
    }
    OutlinedTextField(place,{place=it.take(48)},label={Text(tr("景点","Place","Место"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    OutlinedTextField(nights,{nights=it.filter(Char::isDigit).take(2)},label={Text(tr("过夜晚数","Nights","Ночей"))},singleLine=true,
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth())
    val number=nights.toIntOrNull() ?: -1
    val canPreview=number in 0..30 && place.none{it=='\n'||it=='\r'}
    Text(tr("可保留同一会话近 5 分钟的有效结果。修改晚数将顺延或提前后续行程。仅查询，不预订。",
        "Keep matching results from the last 5 minutes. Changing nights shifts later dates. Research only, no bookings.",
        "Сохраняются подходящие результаты за 5 минут. Изменение ночей сдвигает даты. Без бронирования."))
    OutlinedButton(enabled=canPreview,onClick={message="";preview=flow.revise(index,number,place)}){Text(tr("预览保留项与待查项","Preview changes","Проверить изменения"))}
    preview?.let { proposed ->
        Text(proposed.report(),style=MaterialTheme.typography.bodySmall)
        val missing=proposed.tasks.size-proposed.reused.size
        Button(enabled=missing>0,onClick={
            if(app.session.applyRouteChange(flow,index,number,place,proposed.reused))close()
            else {preview=null;message=tr("请确认日期、当前任务及结果时效，再重新预览。","Check dates, current tasks and result freshness before reviewing again.","Проверьте даты, задачи и актуальность данных.")}
        }) {Text(tr("确认，查询 $missing 项","Confirm and check $missing items","Проверить $missing поз."))}
    }
    if(message.isNotBlank())Text(message)
    HorizontalDivider()
}
