package ai.sol.next.superapp

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.canvas.orbit.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.os.SolPermissionBootstrap
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

private data class LocalChecks(
    val kernel:Int, val endpoint:DeviceHealthReport.Endpoint, val cli:String?, val cliMs:Long,
    val skills:Int, val mic:Boolean, val a11y:Boolean, val overlay:Boolean, val battery:Boolean,
)

/** The version command has an isolated environment, never the user's CLI home or credentials. */
private fun probeVersion(app:SolNextApp):String? {
    val binary=File(app.applicationInfo.nativeLibraryDir,SolEmbeddedAgentRuntime.BINARY_NAME)
    if(!binary.isFile || !binary.canExecute()) return null
    val root=java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"version-probe-").toFile()
    var child:Process?=null
    return try {
        val builder=ProcessBuilder(binary.absolutePath,"--version").directory(root).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("PATH","/system/bin:/system/xbin");put("LANG","C.UTF-8")
            put("HOME",root.absolutePath);put("CODEX_HOME",root.absolutePath);put("TMPDIR",root.absolutePath)
            put("HTTP_PROXY","http://127.0.0.1:1");put("HTTPS_PROXY","http://127.0.0.1:1")
        }
        val process=builder.start()
        child=process
        process.outputStream.close()
        if(!process.waitFor(4,TimeUnit.SECONDS) || process.exitValue()!=0) null else {
            val bytes=ByteArray(2048)
            val size=process.inputStream.use { it.read(bytes) }
            if(size<=0) null else DeviceHealthReport.cliVersion(String(bytes,0,size,Charsets.UTF_8))
        }
    } finally {
        child?.let { if (it.isAlive) it.destroyForcibly() }
        root.deleteRecursively()
    }
}

private fun localChecks(app:SolNextApp):LocalChecks {
    val permissions=SolPermissionBootstrap.audit(app)
    fun permission(id:String)=permissions.specialItems.any { it.id==id && it.granted }
    val endpoint=runCatching {
        val route=app.resolvePrimaryRouteSnapshot()
        val base=route.baseUrl
        val uri=runCatching { URI(base) }.getOrNull()
        when {
            base.isBlank() || SolCcSwitchStore.isPlaceholderEndpoint(base) -> DeviceHealthReport.Endpoint.MISSING
            uri==null || uri.host.isNullOrBlank() || uri.scheme?.lowercase() !in setOf("https","http") -> DeviceHealthReport.Endpoint.INVALID
            !app.hasConfiguredModelApi() -> DeviceHealthReport.Endpoint.MISSING
            SolCcSwitchStore.isLocalEndpoint(base) -> DeviceHealthReport.Endpoint.LOCAL
            else -> DeviceHealthReport.Endpoint.REMOTE
        }
    }.getOrDefault(DeviceHealthReport.Endpoint.UNKNOWN)
    val start=SystemClock.elapsedRealtime()
    val cli=runCatching { probeVersion(app) }.getOrNull()
    val elapsed=SystemClock.elapsedRealtime()-start
    return LocalChecks(SolNativeKernel.kernelVersion,endpoint,cli,elapsed,
        runCatching { app.skillRecipes.listRecipes().size }.getOrDefault(-1),
        app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED,
        permission("a11y"),permission("overlay"),permission("battery"))
}

@Composable
internal fun DeviceHealthEntry(onClick:()->Unit) {
    val code=LocalSolLanguage.current.code.substringBefore('-')
    WorkEntry(when(code) {"ru"->"Диагностика устройства";"zh"->"设备与工具体检";else->"Device diagnostics"},
        when(code) {"ru"->"Экраны, разрешения, CLI и расширения";"zh"->"屏幕、权限、CLI、扩展与耗时";else->"Screens, permissions, CLI and extensions"},
        OrbitIconKind.TOOLS,Modifier.testTag("sol-device-health-open"),onClick=onClick)
}

@Composable
internal fun SolDeviceHealthPanel(app:SolNextApp,onClose:()->Unit) {
    val code=LocalSolLanguage.current.code.substringBefore('-')
    fun l(zh:String,en:String,ru:String)=when(code){"ru"->ru;"zh"->zh;else->en}
    fun yes(flag:Boolean)=if(flag) l("是","Yes","Да") else l("否","No","Нет")
    val scope=rememberCoroutineScope()
    val view=LocalView.current
    val config=LocalConfiguration.current
    val pool by app.vscreenPool.snapshot.collectAsState()
    val helper by app.bgHelper.connected.collectAsState()
    val desktop by app.desktopBridge.state.collectAsState()
    val single by app.session.virtualDisplayActive.collectAsState()
    val mcp by app.mcpA2aStore.state.collectAsState()
    val plugins by app.universalPlugins.persisted.collectAsState()
    val reports by app.reportArchive.reports.collectAsState()
    val thread by app.conversations.activeThreadId.collectAsState()
    val times=remember(reports,thread) {DeviceHealthReport.times(reports.asSequence().filter { it.threadId==thread }
        .mapNotNull {it.totalMs}.filter {it>0}.take(100).toList())}
    val enabledPlugins=remember(plugins){app.universalPlugins.allPlugins().let { rows-> rows.count { it.enabled } to rows.size }}
    var round by remember {mutableIntStateOf(0)}
    var checks by remember {mutableStateOf<LocalChecks?>(null)}
    var checking by remember {mutableStateOf(true)}
    var outcome by remember {mutableStateOf<Boolean?>(null)}
    var frozen by remember {mutableStateOf<String?>(null)}
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri->
        val payload=frozen
        frozen=null
        if(uri!=null && payload!=null) scope.launch {
            outcome=withContext(Dispatchers.IO) {
                runCatching { requireNotNull(app.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(payload) } }.isSuccess
            }
        }
    }
    LaunchedEffect(round) {
        checking=true
        try { checks=withContext(Dispatchers.IO){localChecks(app)} }
        catch(e:CancellationException){throw e}
        catch(_:Exception){checks=null}
        finally{checking=false}
    }
    WorkSection(l("设备与工具体检","Device diagnostics","Диагностика устройства"))
    WorkActions {
        OutlinedButton(onClose){Text(l("返回","Back","Назад"))}
        Button({round++;outcome=null},enabled=!checking,modifier=Modifier.testTag("sol-device-health-refresh")) {
            Text(l("重新检查","Refresh","Обновить"))
        }
    }
    if(checking) LinearProgressIndicator(Modifier.fillMaxWidth())
    val local=checks
    if(local==null) {
        if(!checking) Text(l("检查未完成，请重试","Check incomplete. Retry.","Проверка не завершена. Повторите."))
        return
    }
    val width=view.rootView.width.takeIf{it>0} ?: (config.screenWidthDp*app.resources.displayMetrics.density).toInt()
    val height=view.rootView.height.takeIf{it>0} ?: (config.screenHeightDp*app.resources.displayMetrics.density).toInt()
    val screens=pool.slots.filter {it.backendMode=="shell_vd"}.map {
        DeviceHealthReport.Screen(it.frameWidth,it.frameHeight,it.contentReady,it.isSecureProtected)
    }
    val data=DeviceHealthReport(BuildConfig.VERSION_NAME,BuildConfig.VERSION_CODE,Build.VERSION.SDK_INT,width,height,
        helper,desktop.online,if(helper)app.vscreenPool.availableBatchScreenCount(thread) else 0,screens,
        local.mic,local.a11y,local.overlay,local.battery,local.kernel,local.endpoint,local.cli,local.cliMs,
        mcp.mcpServers.size,mcp.mcpServers.count {it.enabled},local.skills,enabledPlugins.second,enabledPlugins.first,times,single)
    HealthRow("Sol Next ${data.appVersion} (${data.build})","Android API ${data.sdk}   ·   $width × $height px")
    HealthRow(l("连接与可用屏幕","Connections and capacity","Подключения и экраны"),
        l("辅助服务","Display helper","Служба экранов")+" "+yes(helper)+"  ·  "+l("电脑","Desktop","Компьютер")+" "+yes(desktop.online)+
        "\n"+l("单屏已连接","Single screen active","Один экран активен")+" "+yes(single)+"  ·  "+l("可调度","Available","Доступно")+" ${data.available}/4")
    screens.forEachIndexed { i,s ->
        HealthRow(l("虚拟屏","Virtual screen","Виртуальный экран")+" ${i+1}  ·  ${s.width} × ${s.height}",
            when {s.secure->l("受保护","Protected","Защищено");s.ready->l("画面就绪","Frame ready","Кадр готов");else->l("等待画面","Waiting for frame","Ожидание кадра")})
    }
    HealthRow(l("权限","Permissions","Разрешения"),
        l("麦克风","Microphone","Микрофон")+" "+yes(local.mic)+"  ·  "+l("无障碍","Accessibility","Спец. возможности")+" "+yes(local.a11y)+
        "\n"+l("悬浮窗","Overlay","Поверх окон")+" "+yes(local.overlay)+"  ·  "+l("后台豁免","Battery exemption","Без ограничений")+" "+yes(local.battery))
    val unavailable=l("不可用","Unavailable","Недоступно")
    HealthRow(l("内核与命令行","Kernel and CLI","Ядро и CLI"),
        "JNI  "+(if(local.kernel>0)"v${local.kernel}" else unavailable)+"\nCLI --version  "+(local.cli ?: unavailable)+"  ·  ${local.cliMs} ms")
    HealthRow(l("模型端点","Model endpoint","Адрес модели"),when(local.endpoint){
        DeviceHealthReport.Endpoint.LOCAL -> l("本地地址已配置","Local endpoint configured","Локальный адрес настроен")
        DeviceHealthReport.Endpoint.REMOTE -> l("远程地址已配置","Remote endpoint configured","Удалённый адрес настроен")
        DeviceHealthReport.Endpoint.INVALID -> l("地址格式无效","Invalid address","Неверный адрес")
        DeviceHealthReport.Endpoint.MISSING -> l("配置不完整","Configuration incomplete","Неполная настройка")
        DeviceHealthReport.Endpoint.UNKNOWN -> unavailable
    }+"\n"+l("仅本地检查，未验证服务连通性。","Local checks only. Reachability not tested.","Локальная проверка. Связь с сервером не проверялась."))
    HealthRow(l("本机扩展 · 已启用 / 总数","Local extensions · enabled / total","Расширения · активны / всего"),
        "MCP  ${data.mcpEnabled}/${data.mcp}  ·  "+l("插件","Plugins","Плагины")+"  ${data.pluginsEnabled}/${data.plugins}\n"+
        l("本机技能","Local skills","Локальные навыки")+"  "+if(local.skills<0)unavailable else local.skills.toString())
    HealthRow(l("本会话任务耗时","Task timings in this chat","Время задач в этом чате"),
        times?.let { "n=${it.count}  ·  P50 ${it.p50} ms  ·  P95 ${it.p95} ms\n"+l("最长","Max","Максимум")+" ${it.max} ms" }
            ?: l("暂无已记录耗时","No recorded durations","Нет замеров"))
    Text(l("报告仅含版本、尺寸、状态、计数和耗时。","Only versions, dimensions, states, counts and timing are exported.",
        "В отчёте только версии, размеры, состояния, количество и время."),style=MaterialTheme.typography.bodySmall)
    OutlinedButton({
        frozen=data.export(code);outcome=null
        export.launch("Sol-Next-diagnostics-${data.build}.txt")
    },enabled=!checking && frozen==null,modifier=Modifier.fillMaxWidth().testTag("sol-device-health-export")) {
        Text(l("导出脱敏复现报告","Export diagnostic report","Экспорт отчёта"))
    }
    outcome?.let { Text(if(it)l("报告已保存","Report saved","Отчёт сохранён") else l("未能保存报告","Could not save report","Отчёт не сохранён")) }
}

@Composable private fun HealthRow(title:String,value:String) {
    Column(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(title,fontSize=15.sp,fontWeight=FontWeight.SemiBold)
        Text(value,fontSize=14.sp,lineHeight=20.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
}
