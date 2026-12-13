package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import android.content.*
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/** Events create local items only. Event payloads are never treated as model instructions. */
class SolEventRules(private val app:SolNextApp) {
    @Serializable data class Rule(val id:String,val kind:String,val text:String,val place:Point?=null,
        val active:Boolean=true,val lastAt:Long=0,val lastKey:String="",val inside:Boolean?=null)
    @Serializable data class Point(val latitude:Double,val longitude:Double)
    private val mutex=Mutex()
    private val cipher=SolLocalCipher("sol_event_rules_v1")
    private val mutable=MutableStateFlow<List<Rule>>(emptyList())
    val rules=mutable.asStateFlow()
    private val warning=MutableStateFlow(false)
    val error=warning.asStateFlow()
    @Volatile private var owner=""
    private fun current()=app.auth.account.value?.uid.orEmpty()
    private fun file(user:String):File {
        require(user.isNotBlank())
        val key=MessageDigest.getInstance("SHA-256").digest(user.toByteArray()).take(16).joinToString(""){"%02x".format(it)}
        return File(app.noBackupFilesDir,"events/$key.enc")
    }
    fun start() {
        app.appScope.launch(Dispatchers.IO) {
            app.auth.account.map { it?.uid.orEmpty() }.distinctUntilChanged().collect { user->
                mutex.withLock {
                    owner=user
                    mutable.value=emptyList()
                    warning.value=false
                    if(user.isNotBlank())runCatching {
                        val f=file(user)
                        if(f.exists())mutable.value=Json.decodeFromString<List<Rule>>(cipher.decrypt(f.readBytes()).decodeToString())
                    }.onFailure {warning.value=true}
                }
            }
        }
        app.appScope.launch(Dispatchers.IO) {
            mutable.map { it.filter(Rule::active).map(Rule::kind).toSet() }.distinctUntilChanged().collectLatest { kinds->
                coroutineScope {
                    if("file" in kinds)launch {
                        var known=app.fileAssistant.files.value.map {it.id}.toSet()
                        val since=System.currentTimeMillis()
                        app.fileAssistant.files.collect { list->
                            val fresh=list.filter { it.id !in known && it.createdAtMs>=since }
                            known=list.map {it.id}.toSet()
                            for(f in fresh) react("file",f.id)
                        }
                    }
                    if("arrival" in kinds)launch {
                        app.session.appInForeground.collectLatest { foreground->
                            if(foreground)while(isActive) {
                                recentLocation()?.let { react("arrival","",it) }
                                delay(30_000L)
                            }
                        }
                    }
                    if("power" in kinds)launch {
                        val receiver=object:BroadcastReceiver() {
                            override fun onReceive(context:Context?,intent:Intent?) {
                                if(intent?.action==Intent.ACTION_POWER_CONNECTED)
                                    app.appScope.launch(Dispatchers.IO){ react("power",(System.currentTimeMillis()/60000L).toString()) }
                            }
                        }
                        val filter=IntentFilter(Intent.ACTION_POWER_CONNECTED)
                        if(android.os.Build.VERSION.SDK_INT>=33) app.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED)
                        else @Suppress("DEPRECATION") app.registerReceiver(receiver,filter)
                        try {awaitCancellation()} finally {runCatching {app.unregisterReceiver(receiver)}}
                    }
                }
            }
        }
    }
    @Suppress("MissingPermission")
    fun recentLocation():Point? {
        val manager=app.getSystemService(LocationManager::class.java)
        val last=runCatching {manager.getProviders(true).mapNotNull { name->
            runCatching {manager.getLastKnownLocation(name)}.getOrNull()
        }.maxByOrNull {it.elapsedRealtimeNanos}}.getOrNull() ?:return null
        if(!last.hasAccuracy() || last.accuracy>100 || SystemClock.elapsedRealtimeNanos()-last.elapsedRealtimeNanos !in 0..180_000_000_000L)return null
        return Point(last.latitude,last.longitude)
    }
    private fun persist(next:List<Rule>) {
        check(owner==current() && owner.isNotEmpty() && !warning.value)
        SolLocalCipher.writeBytesAtomically(file(owner),cipher.encrypt(Json.encodeToString(next).toByteArray()))
        mutable.value=next
    }
    suspend fun edit(id:String?,create:Rule?=null,remove:Boolean=false)=withContext(Dispatchers.IO) {
        mutex.withLock {
            val next=if(create!=null) {
                require(create.text.isNotBlank() && create.text.length<=150 && !ai.sol.next.i18n.SolProductLocalizer.containsSensitiveTerm(create.text))
                require(mutable.value.size<20)
                listOf(create)+mutable.value
            } else if(remove)mutable.value.filterNot { it.id==id } else
                mutable.value.map {if(it.id==id)it.copy(active=!it.active) else it}
            persist(next)
        }
    }
    private suspend fun react(kind:String,key:String,location:Point?=null) {
        val account=current()
        if(account.isBlank())return
        mutex.withLock {
            if(account!=owner || current()!=account || warning.value)return
            for(rule in mutable.value.filter { it.kind==kind && it.active }) {
                val now=System.currentTimeMillis()
                var next=rule
                val shouldFire=if(location!=null && rule.place!=null) {
                    val distance=FloatArray(1)
                    Location.distanceBetween(rule.place.latitude,rule.place.longitude,location.latitude,location.longitude,distance)
                    val inside=region(rule.inside,distance[0])
                    next=rule.copy(inside=inside)
                    rule.inside==false && inside==true && now-rule.lastAt>600_000L
                } else rule.lastKey!=key && now-rule.lastAt>(if(kind=="power")60_000L else 5_000L)
                if(shouldFire)next=next.copy(lastAt=now,lastKey=key)
                if(next==rule)continue
                try {
                    persist(mutable.value.map {if(it.id==rule.id) next else it})
                    if(shouldFire && account==current()) {
                        AssistantMemory.reply(app,"添加待办："+rule.text)
                    }
                } catch(c:CancellationException){throw c}
                catch(_:Exception){warning.value=true;return}
            }
        }
    }
    companion object {
        internal fun region(old:Boolean?,meters:Float):Boolean?=when{
            meters<=200f->true
            meters>=450f->false
            else->old
        }
    }
}

@Composable @OptIn(ExperimentalMaterial3Api::class)
fun SolEventRulesSheet(app:SolNextApp,onClose:()->Unit) {
    val lang=LocalSolLanguage.current.code
    fun t(c:String,e:String,r:String)=when(lang){"ru"->r;"en"->e;else->SolLabels.show(c)}
    val scope=rememberCoroutineScope()
    val store=app.eventRules
    val rules by store.rules.collectAsState()
    val failed by store.error.collectAsState()
    var kind by remember {mutableStateOf("file")}
    var title by remember {mutableStateOf("")}
    var message by remember {mutableStateOf("")}
    val types=mapOf("file" to t("新增 Sol 文件","New Sol file","Новый файл Sol"),
        "power" to t("连接充电器","Charger connected","Начало зарядки"),
        "arrival" to t("回到当前位置附近","Return to this area","Вернуться в этот район"))
    fun edit(action:suspend ()->Unit) {
        scope.launch {try {action();message=""}catch(c:CancellationException){throw c}
            catch(_:Exception){message=t("请登录并检查内容与位置权限","Check sign-in, input and location access","Проверьте вход, текст и доступ к геопозиции")}}
    }
    ModalBottomSheet(onDismissRequest=onClose,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(t("事件待办","Event tasks","Задачи по событиям"),style=MaterialTheme.typography.titleLarge)
            Text(t("仅在应用进程运行期间按事件添加本机待办。位置规则只在前台检查系统最近定位，不持续开启 GPS。切换账号后只加载当前账号规则。",
                "Adds tasks while Sol is running. Area checks only use recent location in the foreground.",
                "Создаёт задачи при работающем Sol. Положение проверяется только на переднем плане."))
            types.forEach { (k,label)->FilterChip(kind==k,{kind=k},{Text(label)}) }
            if(kind=="arrival")Text(t("请先授权位置，在地图中定位。离开 450 米后重新进入 200 米时添加待办。",
                "Enable location and open Maps first. Leave 450 m and return within 200 m.",
                "Разрешите геопозицию. Нужно отойти на 450 м и вернуться в радиус 200 м."))
            OutlinedTextField(title,{title=it.take(150)},label={Text(t("待办内容","Task","Действие"))},modifier=Modifier.fillMaxWidth())
            Button({
                val name=title.trim();val type=kind
                edit {
                    val point=if(type=="arrival") withContext(Dispatchers.IO){checkNotNull(store.recentLocation())} else null
                    store.edit(null,SolEventRules.Rule(UUID.randomUUID().toString(),type,name,point))
                    title=""
                }
            },enabled=title.isNotBlank() && !failed){Text(t("保存并开启","Enable","Включить"))}
            if(failed || message.isNotBlank())Text(message.ifEmpty {t("无法读取规则","Rules unavailable","Правила недоступны")})
            rules.forEach { row->
                HorizontalDivider()
                Text(types[row.kind].orEmpty()+" · "+row.text)
                Row {
                    Switch(row.active,{edit {store.edit(row.id)}})
                    TextButton({edit {store.edit(row.id,remove=true)}}){Text(t("移除规则","Remove","Удалить"))}
                }
            }
        }
    }
}
