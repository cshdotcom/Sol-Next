/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.hub

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class SolFlashMiniApp(
    val id: String,
    val title: String,
    val icon: String = "✨",
    val description: String = "",
    val fileName: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Persistent On-Device Flash Mini-App Store (`filesDir/sol_workbench/miniapps/`).
 * Lets users generate, launch, customize, and persist instant standalone mobile mini-apps!
 */
class SolFlashMiniAppStore(private val rootDir: File) {
    private val appsDir = File(rootDir, "miniapps")
    private val indexFile = File(appsDir, "index_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var initialized = false

    private val _apps = MutableStateFlow<List<SolFlashMiniApp>>(emptyList())
    val apps: StateFlow<List<SolFlashMiniApp>> = _apps.asStateFlow()

    private val _pendingOpenMiniAppId = MutableStateFlow<String?>(null)
    val pendingOpenMiniAppId: StateFlow<String?> = _pendingOpenMiniAppId.asStateFlow()

    fun hasInstalledMiniApp(appId: String): Boolean {
        val clean = appId.trim()
        if (clean.isEmpty()) return false
        return synchronized(lock) {
            ensureLoadedLocked()
            _apps.value.any { it.id == clean }
        }
    }

    fun requestOpenMiniApp(appId: String) {
        val clean = appId.trim()
        if (clean.isNotEmpty()) _pendingOpenMiniAppId.value = clean
    }

    fun consumePendingOpenMiniApp(): String? {
        val current = _pendingOpenMiniAppId.value
        if (current != null) _pendingOpenMiniAppId.value = null
        return current
    }

    init {
        ioScope.launch {
            loadAndSeedDefaults()
        }
    }

    private suspend fun loadAndSeedDefaults() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            ensureLoadedLocked()
        }
    }

    private fun ensureLoadedLocked() {
        if (initialized) return
        initialized = true
        runCatching { appsDir.mkdirs() }
        // Seed starter mini-apps ONLY when index_v1.json has NEVER existed;
        // treat an existing index file (including valid empty list `[]`) as authoritative.
        if (indexFile.exists()) {
            val decoded = runCatching {
                json.decodeFromString<List<SolFlashMiniApp>>(indexFile.readText(Charsets.UTF_8))
            }
            if (decoded.isSuccess) {
                _apps.value = decoded.getOrThrow().filter { File(appsDir, it.fileName).isFile }
            }
            return
        }
        // Seed 2 warm Sakura-pink interactive starter mini-apps usable immediately offline!
        runCatching {
            val now = System.currentTimeMillis()
            val starterDefs = listOf(
                Triple(
                    SolFlashMiniApp(
                        id = "starter_pomodoro",
                        title = "暖心番茄专注钟",
                        icon = "🌸",
                        description = "25 分钟温柔专注计时 + 进度环 + 专注记录",
                        fileName = "starter_pomodoro.html",
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                    STARTER_POMODORO_HTML,
                    "starter_pomodoro.html",
                ),
                Triple(
                    SolFlashMiniApp(
                        id = "starter_ledger",
                        title = "随手轻记账本",
                        icon = "🌷",
                        description = "一秒记账 · 自动分类统计 · 本机永久保存",
                        fileName = "starter_ledger.html",
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                    STARTER_LEDGER_HTML,
                    "starter_ledger.html",
                ),
            )
            for ((appMeta, rawHtml, fileName) in starterDefs) {
                writeFileAtomically(File(appsDir, fileName), sanitizeMiniAppHtml(rawHtml, appMeta.title))
            }
            val starters = starterDefs.map { it.first }
            persistIndexAtomicallyLocked(starters)
            _apps.value = starters
        }
    }

    fun saveMiniApp(
        title: String,
        icon: String = "✨",
        description: String = "",
        html: String,
    ): SolFlashMiniApp = synchronized(lock) {
        ensureLoadedLocked()
        saveLocked(title, icon, description, html, forcedId = null)
    }

    private fun saveLocked(
        title: String,
        icon: String,
        description: String,
        html: String,
        forcedId: String?,
    ): SolFlashMiniApp {
        if (!appsDir.exists() && !appsDir.mkdirs() && !appsDir.isDirectory) {
            throw IOException("无法创建闪应用存储目录：${appsDir.absolutePath}")
        }
        val id = forcedId ?: generateUniqueMiniAppId()
        val fileName = "$id.html"
        val htmlFile = File(appsDir, fileName)
        val existedBefore = htmlFile.exists()
        val cleanHtml = sanitizeMiniAppHtml(html, title)
        writeFileAtomically(htmlFile, cleanHtml)
        val now = System.currentTimeMillis()
        val record = SolFlashMiniApp(
            id = id,
            title = title.trim().take(28).ifBlank { "Sol 闪应用" },
            icon = icon.trim().take(4).ifBlank { "✨" },
            description = description.trim().take(80).ifBlank { "专属互动小应用" },
            fileName = fileName,
            createdAtMs = now,
            updatedAtMs = now,
        )
        val updated = listOf(record) + _apps.value.filterNot { it.id == id }
        try {
            persistIndexAtomicallyLocked(updated)
        } catch (t: Throwable) {
            if (!existedBefore) runCatching { htmlFile.delete() }
            throw t
        }
        // Publish to StateFlow ONLY after durable atomic index persistence succeeds.
        _apps.value = updated
        return record
    }

    private fun generateUniqueMiniAppId(): String {
        val base = System.currentTimeMillis()
        var candidate = "mini_$base"
        var suffix = 1
        while (_apps.value.any { it.id == candidate } || File(appsDir, "$candidate.html").exists()) {
            candidate = "mini_${base}_${suffix++}"
        }
        return candidate
    }

    private fun persistIndexAtomicallyLocked(apps: List<SolFlashMiniApp>) {
        writeFileAtomically(indexFile, json.encodeToString(apps))
    }

    private fun writeFileAtomically(target: File, content: String) {
        val parent = target.parentFile ?: appsDir
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("无法创建闪应用目录：${parent.absolutePath}")
        }
        val tmp = File(parent, "${target.name}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    suspend fun readHtml(appItem: SolFlashMiniApp): String = withContext(Dispatchers.IO) {
        readHtmlSync(appItem)
    }

    internal fun readHtmlSync(appItem: SolFlashMiniApp): String =
        runCatching { File(appsDir, appItem.fileName).readText(Charsets.UTF_8) }.getOrDefault("")

    suspend fun deleteMiniApp(id: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            ensureLoadedLocked()
            val target = _apps.value.firstOrNull { it.id == id } ?: return@synchronized
            val updated = _apps.value.filterNot { it.id == id }
            persistIndexAtomicallyLocked(updated)
            _apps.value = updated
            runCatching { File(appsDir, target.fileName).delete() }
        }
    }

    fun formatListSummary(): String {
        val list = _apps.value
        if (list.isEmpty()) return "当前暂无闪应用。"
        return list.joinToString("\n") { "${it.icon} ${it.title} — ${it.description}" }
    }

    private fun escapeHtmlText(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun sanitizeMiniAppHtml(raw: String, title: String): String {
        val trimmed = raw.trim()
            .removePrefix("```html").removePrefix("```HTML").removePrefix("```")
            .removeSuffix("```").trim()
        return if (trimmed.contains("<html", ignoreCase = true) || trimmed.contains("<!doctype", ignoreCase = true)) {
            trimmed
        } else {
            """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1"><title>${escapeHtmlText(title)}</title></head><body>$trimmed</body></html>"""
        }
    }

    companion object {
        private val STARTER_POMODORO_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>暖心番茄专注钟</title>
<style>
  *{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif}
  body{margin:0;min-height:100vh;background:linear-gradient(180deg,#FFF7F9 0%,#FFE7F0 100%);color:#2A161F;display:flex;flex-direction:column;align-items:center;padding:24px 18px}
  .card{width:100%;max-width:380px;background:#FFFAFB;border:1px solid #F4D2DE;border-radius:26px;padding:24px;box-shadow:0 12px 30px rgba(200,62,107,.10);text-align:center}
  h1{margin:0 0 6px;font-size:20px;color:#2A161F}
  .sub{font-size:13px;color:#7A5A67;margin-bottom:20px}
  .timer{font-size:56px;font-weight:700;letter-spacing:2px;color:#C83E6B;margin:16px 0;font-variant-numeric:tabular-nums}
  .modes{display:flex;gap:8px;justify-content:center;margin-bottom:18px}
  .mode{border:1px solid #F4D2DE;background:#FFF0F5;color:#6B1435;border-radius:999px;padding:7px 14px;font-size:13px;font-weight:600;cursor:pointer}
  .mode.active{background:#C83E6B;color:#fff;border-color:#C83E6B}
  .btns{display:flex;gap:10px;justify-content:center;margin-top:10px}
  button.primary{flex:1;background:#C83E6B;color:#fff;border:none;border-radius:16px;padding:13px;font-size:15px;font-weight:600;cursor:pointer}
  button.sec{background:#FFE4ED;color:#6B1435;border:none;border-radius:16px;padding:13px 18px;font-size:14px;font-weight:600;cursor:pointer}
  .stat{margin-top:18px;padding-top:14px;border-top:1px solid #F8DCE6;font-size:13px;color:#6B4B58}
</style>
</head>
<body>
<div class="card">
  <h1>🌸 暖心番茄专注钟</h1>
  <div class="sub">温柔守护每一段专注时光</div>
  <div class="modes">
    <button class="mode active" onclick="setMode(25,this)">专注 25m</button>
    <button class="mode" onclick="setMode(15,this)">冲刺 15m</button>
    <button class="mode" onclick="setMode(5,this)">小憩 5m</button>
  </div>
  <div class="timer" id="t">25:00</div>
  <div class="btns">
    <button class="primary" id="startBtn" onclick="toggle()">开始专注</button>
    <button class="sec" onclick="reset()">重置</button>
  </div>
  <div class="stat" id="stat">今日已完成 0 次温柔专注</div>
</div>
<script>
  let total=25*60, left=total, timer=null;
  let done=parseInt(localStorage.getItem('sol_pomo_done')||'0',10);
  function render(){
    const m=String(Math.floor(left/60)).padStart(2,'0');
    const s=String(left%60).padStart(2,'0');
    document.getElementById('t').textContent=m+':'+s;
    document.getElementById('stat').textContent='今日已完成 '+done+' 次温柔专注';
  }
  function setMode(mins,el){
    clearInterval(timer); timer=null;
    document.querySelectorAll('.mode').forEach(b=>b.classList.remove('active'));
    el.classList.add('active');
    total=mins*60; left=total;
    document.getElementById('startBtn').textContent='开始专注';
    render();
  }
  function toggle(){
    if(timer){ clearInterval(timer); timer=null; document.getElementById('startBtn').textContent='继续专注'; return; }
    document.getElementById('startBtn').textContent='暂停';
    timer=setInterval(()=>{
      left--;
      if(left<=0){ clearInterval(timer); timer=null; done++; localStorage.setItem('sol_pomo_done',String(done)); left=total; document.getElementById('startBtn').textContent='再来一轮'; }
      render();
    },1000);
  }
  function reset(){ clearInterval(timer); timer=null; left=total; document.getElementById('startBtn').textContent='开始专注'; render(); }
  render();
</script>
</body>
</html>
        """.trimIndent()

        private val STARTER_LEDGER_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>随手轻记账本</title>
<style>
  *{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif}
  body{margin:0;min-height:100vh;background:#FFF7F9;color:#2A161F;padding:18px}
  .wrap{max-width:400px;margin:0 auto}
  .hero{background:linear-gradient(135deg,#C83E6B,#E86A95);color:#fff;border-radius:22px;padding:18px;margin-bottom:14px}
  .sum{font-size:32px;font-weight:700;margin-top:4px}
  .box{background:#FFFAFB;border:1px solid #F4D2DE;border-radius:20px;padding:14px;margin-bottom:12px}
  input,select{width:100%;padding:11px;border:1px solid #F4D2DE;border-radius:12px;margin-bottom:8px;font-size:14px;background:#fff}
  button{width:100%;background:#C83E6B;color:#fff;border:none;border-radius:14px;padding:12px;font-size:15px;font-weight:600}
  .row{display:flex;justify-content:space-between;align-items:center;padding:10px 0;border-bottom:1px solid #F9E3EB;font-size:14px}
  .del{color:#C9323B;font-size:12px;cursor:pointer;margin-left:8px}
</style>
</head>
<body>
<div class="wrap">
  <div class="hero">
    <div style="font-size:13px;opacity:.9">🌷 累计支出</div>
    <div class="sum" id="sum">¥0.00</div>
  </div>
  <div class="box">
    <input id="title" placeholder="项目名称（如：午餐 / 买书 / 鲜花）">
    <input id="amt" type="number" step="0.01" placeholder="金额（元）">
    <select id="cat"><option>餐饮</option><option>学习</option><option>出行</option><option>日用</option><option>公益与礼物</option></select>
    <button onclick="add()">记一笔</button>
  </div>
  <div class="box" id="list"></div>
</div>
<script>
  let items=JSON.parse(localStorage.getItem('sol_ledger_v1')||'[]');
  function render(){
    const total=items.reduce((a,b)=>a+Number(b.amt||0),0);
    document.getElementById('sum').textContent='¥'+total.toFixed(2);
    const el=document.getElementById('list');
    el.textContent='';
    if(!items.length){
      const empty=document.createElement('div');
      empty.style.cssText='text-align:center;color:#9B7B88;font-size:13px';
      empty.textContent='还没有记录，先记下今天的第一笔吧';
      el.appendChild(empty);
      return;
    }
    items.forEach((it,i)=>{
      const row=document.createElement('div');
      row.className='row';
      const left=document.createElement('div');
      const titleEl=document.createElement('b');
      titleEl.textContent=String(it.title??'');
      const catEl=document.createElement('span');
      catEl.style.cssText='color:#8C6B79;font-size:12px';
      catEl.textContent=' ['+String(it.cat??'')+']';
      left.append(titleEl,catEl);
      const right=document.createElement('div');
      const amtEl=document.createElement('b');
      amtEl.textContent='¥'+Number(it.amt||0).toFixed(2);
      const delEl=document.createElement('span');
      delEl.className='del';
      delEl.textContent='删';
      delEl.addEventListener('click',()=>rm(i));
      right.append(amtEl,delEl);
      row.append(left,right);
      el.appendChild(row);
    });
  }
  function add(){
    const title=document.getElementById('title').value.trim();
    const amt=parseFloat(document.getElementById('amt').value);
    const cat=document.getElementById('cat').value;
    if(!title||isNaN(amt)||amt<=0) return;
    items.unshift({title,amt,cat});
    localStorage.setItem('sol_ledger_v1',JSON.stringify(items));
    document.getElementById('title').value=''; document.getElementById('amt').value='';
    render();
  }
  function rm(i){ items.splice(i,1); localStorage.setItem('sol_ledger_v1',JSON.stringify(items)); render(); }
  render();
</script>
</body>
</html>
        """.trimIndent()
    }
}

/**
 * Native On-Device Flash Mini-App Creator & Gallery Sheet (`Sol 闪应用工坊`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolFlashMiniAppSheet(
    app: SolNextApp,
    palette: OrbitPalette,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val activeLang = LocalSolLanguage.current
    val isZh = activeLang == SolLanguage.ZH_CN || activeLang == SolLanguage.ZH_TW
    val savedApps by app.miniAppStore.apps.collectAsState()
    val pendingOpenId by app.miniAppStore.pendingOpenMiniAppId.collectAsState()
    var ideaDraft by remember { mutableStateOf("") }
    var building by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var runningApp by remember { mutableStateOf<SolFlashMiniApp?>(null) }

    androidx.compose.runtime.LaunchedEffect(pendingOpenId, savedApps) {
        val targetId = pendingOpenId ?: return@LaunchedEffect
        val found = savedApps.firstOrNull { it.id == targetId }
        app.miniAppStore.consumePendingOpenMiniApp()
        if (found != null) {
            runningApp = found
        }
    }

    val quickIdeas = remember {
        listOf(
            "背单词闪卡" to "做一个极简暖粉背单词闪卡小应用，内置 20 个高频英文单词，支持翻转看释义、标记已掌握和自建新卡片",
            "房贷与复利计算" to "做一个清晰的房贷等额本息与复利储蓄计算器小应用，支持滑块调节年限和利率，实时显示月供和总利息",
            "2048 治愈小游戏" to "做一个触控流畅的暖樱粉色 2048 益智小游戏，支持滑动与方向按钮，记录最高分",
            "旅行打包清单" to "做一个清爽的旅行打包清单小应用，按证件/衣物/电子/药品分类勾选，支持自定义新增条目和进度条",
        )
    }

    fun generateMiniAppNow(prompt: String) {
        val clean = prompt.trim()
        if (clean.isBlank() || building) return
        if (!app.hasConfiguredModelApi()) {
            statusText = "请先在顶部模型菜单或设置中配置任意模型后再生成闪应用"
            return
        }
        building = true
        statusText = "正在用端侧工作台为你设计并生成专属闪应用…"
        scope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    val sys = """你是 Sol Next 闪应用设计师，请直接输出一个**完整、美观、可直接运行在手机 WebView 中的单文件 HTML5+CSS3+JS 小应用**。
要求：
1. 风格采用温柔高级的暖樱粉白配色（背景 #FFF7F9，卡片 #FFFAFB，主色 #C83E6B，文字 #2A161F），大圆角、移动端单手好操作。
2. 零外部 CDN 依赖（不引用任何外网 js/css/字体），所有逻辑内联，使用 localStorage 保存用户数据。
3. 第一行请用 HTML 注释标明标题和图标，格式：`<!-- TITLE: 标题 | ICON: ✨ | DESC: 一句话简介 -->`，随后紧跟完整 `<!DOCTYPE html>...</html>` 代码，不要输出多余解释。"""
                    val comp = app.mesh.streamChat(
                        modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                        messages = listOf(
                            ai.sol.next.core.net.SolMeshClient.ChatMessage("system", sys),
                            ai.sol.next.core.net.SolMeshClient.ChatMessage("user", "请为我制作这个手机闪应用：$clean"),
                        ),
                    )
                    val raw = comp.text.trim()
                    val metaMatch = Regex("""<!--\s*TITLE:\s*([^|]+?)\s*\|\s*ICON:\s*([^|]+?)\s*\|\s*DESC:\s*([^-]+?)\s*-->""").find(raw)
                    val title = metaMatch?.groupValues?.getOrNull(1)?.trim()?.ifBlank { clean.take(14) } ?: clean.take(14)
                    val icon = metaMatch?.groupValues?.getOrNull(2)?.trim()?.ifBlank { "✨" } ?: "✨"
                    val desc = metaMatch?.groupValues?.getOrNull(3)?.trim()?.ifBlank { clean.take(40) } ?: clean.take(40)
                    val htmlStart = raw.indexOf("<!DOCTYPE", ignoreCase = true).takeIf { it >= 0 }
                        ?: raw.indexOf("<html", ignoreCase = true).takeIf { it >= 0 }
                        ?: 0
                    val htmlEnd = raw.lastIndexOf("</html>", ignoreCase = true).takeIf { it >= 0 }?.plus(7) ?: raw.length
                    val html = raw.substring(htmlStart, htmlEnd)
                    app.miniAppStore.saveMiniApp(title = title, icon = icon, description = desc, html = html)
                }
                ideaDraft = ""
                statusText = "✓ 已生成「${created.title}」，正在为你打开…"
                onToast("✓ 闪应用「${created.title}」已创建")
                runningApp = created
            } catch (e: Throwable) {
                statusText = "生成失败：${e.message?.take(80) ?: "请检查网络或模型配置"}"
            } finally {
                building = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp)
                .testTag("sol-flash-miniapp-sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("✨ 闪应用工坊"),
                        style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("一句话生成可交互手机小应用 · 本机沙盒持久保存 · 即点即用"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                Surface(
                    shape = SolShapes.Pill,
                    color = palette.blueContainer,
                ) {
                    Text(
                        text = "${savedApps.size} 个应用",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            // Creator Card
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                accentTint = palette.blue,
                elevation = if (palette.isDark) 4.dp else 7.dp,
                contentPadding = PaddingValues(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = ideaDraft,
                        onValueChange = { ideaDraft = it },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("描述你想做的小应用（如：习惯打卡 / 汇率换算 / 记账 / 2048）"), fontSize = 12.5.sp) },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        quickIdeas.forEach { (label, prompt) ->
                            Surface(
                                onClick = { ideaDraft = prompt },
                                shape = SolShapes.Pill,
                                color = palette.sheetBg,
                                border = BorderStroke(0.7.dp, palette.border),
                            ) {
                                Text(
                                    text = label,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink2,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                    Button(
                        onClick = { generateMiniAppNow(ideaDraft) },
                        enabled = !building && ideaDraft.isNotBlank(),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                    ) {
                        if (building) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.onBlue)
                            Spacer(Modifier.size(8.dp))
                            Text(ai.sol.next.i18n.SolLabels.show("正在生成交互式小应用…"), fontSize = 14.sp)
                        } else {
                            Text(ai.sol.next.i18n.SolLabels.show("✨ 一键生成专属小应用"), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (statusText.isNotBlank()) {
                        Text(
                            text = statusText,
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.blue,
                        )
                    }
                }
            }

            // Saved Mini-Apps Gallery
            Text(
                text = ai.sol.next.i18n.SolLabels.show("我的闪应用库"),
                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                color = palette.ink,
            )
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                savedApps.forEach { item ->
                    Surface(
                        onClick = { runningApp = item },
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.7.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(palette.blueContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(item.icon, fontSize = 20.sp)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = item.title,
                                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = item.description,
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink2,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Surface(
                                    shape = SolShapes.Pill,
                                    color = palette.blue,
                                ) {
                                    Text(
                                        text = solTr("打开", "Open"),
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.onBlue,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                    )
                                }
                                if (!item.id.startsWith("starter_")) {
                                    Box(
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .clickable {
                                                scope.launch {
                                                    runCatching { app.miniAppStore.deleteMiniApp(item.id) }
                                                        .onFailure { e ->
                                                            val msg = "删除闪应用失败：${e.message?.take(60) ?: "存储写入异常"}"
                                                            statusText = msg
                                                            onToast(msg)
                                                        }
                                                }
                                            }
                                            .padding(horizontal = 6.dp, vertical = 6.dp),
                                    ) {
                                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink3, 14.dp)
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    onClick = {
                                        scope.launch {
                                            val shared = SolSharePosterEngine.shareMiniAppPosterAsync(ctx, item, isZh)
                                            if (!shared) {
                                                onToast(if (isZh) "未找到可用的系统分享应用" else "No share target available")
                                            }
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    color = palette.sheetBg,
                                    border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.4f)),
                                ) {
                                    Text(
                                        text = solTr("分享海报", "Share"),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.blue,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                    )
                                }
                                Surface(
                                    onClick = {
                                        scope.launch {
                                            val (_, msg) = runCatching {
                                                app.workbenchRuntime.buildAndInstallViaAndroidCli(item)
                                            }.getOrElse { e ->
                                                false to "导出或安装失败：${e.message?.take(80) ?: e.javaClass.simpleName}"
                                            }
                                            statusText = msg
                                            onToast(msg)
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    color = palette.blueContainer,
                                ) {
                                    Text(
                                        text = solTr("安装APK", "Install APK"),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.onBlueContainer,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val activeRun = runningApp
    if (activeRun != null) {
        val loadedHtml by produceState<String?>(initialValue = null, activeRun.id, activeRun.updatedAtMs) {
            value = app.miniAppStore.readHtml(activeRun)
        }
        SolFlashMiniAppRunnerDialog(
            app = app,
            appItem = activeRun,
            htmlContent = loadedHtml,
            palette = palette,
            onToast = onToast,
            onDismiss = { runningApp = null },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SolFlashMiniAppRunnerDialog(
    app: SolNextApp,
    appItem: SolFlashMiniApp,
    htmlContent: String?,
    palette: OrbitPalette,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val activeLang = LocalSolLanguage.current
    val isZh = activeLang == SolLanguage.ZH_CN || activeLang == SolLanguage.ZH_TW
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.sheetBg)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(appItem.icon, fontSize = 18.sp)
                    Text(
                        text = appItem.title,
                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = {
                            scope.launch {
                                val shared = SolSharePosterEngine.shareMiniAppPosterAsync(ctx, appItem, isZh)
                                if (!shared) {
                                    onToast(if (isZh) "未找到可用的系统分享应用" else "No share target available")
                                }
                            }
                        },
                        shape = SolShapes.Pill,
                        color = palette.surface,
                        border = BorderStroke(0.8.dp, palette.blue.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = solTr("分享海报", "Share"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.blue,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = SolShapes.Pill,
                        border = BorderStroke(0.8.dp, palette.border),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(solTr("关闭", "Close"), fontSize = 12.sp, color = palette.ink, maxLines = 1, softWrap = false)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        onClick = {
                            val pinned = pinMiniAppToHomeScreen(ctx, appItem)
                            onToast(if (pinned) "✓ 已请求添加到手机桌面，点确认即可一键启动！" else "当前桌面不支持固定快捷方式，可点「装APK」导出原生工程")
                        },
                        shape = SolShapes.Pill,
                        color = palette.blueContainer,
                    ) {
                        Text(
                            text = solTr("装到桌面", "Pin to Home"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                    Surface(
                        onClick = {
                            scope.launch {
                                val (_, msg) = runCatching {
                                    app.workbenchRuntime.buildAndInstallViaAndroidCli(appItem)
                                }.getOrElse { e ->
                                    false to "导出或安装失败：${e.message?.take(80) ?: e.javaClass.simpleName}"
                                }
                                onToast(msg)
                            }
                        },
                        shape = SolShapes.Pill,
                        color = palette.blue,
                    ) {
                        Text(
                            text = solTr("装APK", "Install APK"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlue,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            val originHost = remember(appItem.id) { "app-${sanitizeOriginSlug(appItem.id)}.sol-miniapp.local" }
            val originUrl = remember(originHost) { "https://$originHost/" }
            if (htmlContent == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = palette.blue)
                }
            } else {
                key(appItem.id, appItem.updatedAtMs) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { viewCtx ->
                            WebView(viewCtx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                webViewClient = object : WebViewClient() {
                                    private fun blocked403(): WebResourceResponse = WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        403,
                                        "Forbidden",
                                        mapOf("X-Sol-MiniApp-Sandbox" to "blocked"),
                                        ByteArrayInputStream(ByteArray(0)),
                                    )

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val uri = request?.url ?: return blocked403()
                                        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
                                        val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
                                        if (scheme == "data" || scheme == "blob") {
                                            return super.shouldInterceptRequest(view, request)
                                        }
                                        if (scheme != "https" || host != originHost) {
                                            return blocked403()
                                        }
                                        return super.shouldInterceptRequest(view, request)
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val uri = request?.url ?: return true
                                        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
                                        val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
                                        return !(scheme == "https" && host == originHost)
                                    }
                                }
                                loadDataWithBaseURL(
                                    originUrl,
                                    htmlContent,
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            }
                        },
                        onRelease = { webView ->
                            runCatching {
                                webView.stopLoading()
                                webView.webViewClient = WebViewClient()
                                webView.loadUrl("about:blank")
                                webView.removeAllViews()
                                webView.destroy()
                            }
                        },
                    )
                }
            }
        }
    }
}

internal fun sanitizeOriginSlug(rawId: String): String {
    val lower = rawId.trim().lowercase(java.util.Locale.ROOT)
    val sanitized = lower
        .replace(Regex("""[^a-z0-9-]"""), "-")
        .replace(Regex("""-+"""), "-")
        .trim('-')
        .take(36)
        .ifBlank { "default" }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(rawId.toByteArray(Charsets.UTF_8))
        .take(4)
        .joinToString("") { "%02x".format(it) }
    return "$sanitized-$digest"
}

private fun pinMiniAppToHomeScreen(context: android.content.Context, appItem: SolFlashMiniApp): Boolean = runCatching {
    val sm = context.getSystemService(android.content.pm.ShortcutManager::class.java) ?: return@runCatching false
    if (!sm.isRequestPinShortcutSupported) return@runCatching false
    val launchIntent = android.content.Intent(context, ai.sol.next.canvas.SolCanvasActivity::class.java).apply {
        action = android.content.Intent.ACTION_VIEW
        putExtra("sol_open_miniapp_id", appItem.id)
        putExtra(
            ai.sol.next.canvas.SolCanvasActivity.EXTRA_INTERNAL_NONCE,
            ai.sol.next.canvas.SolCanvasActivity.getOrCreatePersistentIntentToken(context),
        )
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
    val shortcut = android.content.pm.ShortcutInfo.Builder(context, "sol_mini_${appItem.id}")
        .setShortLabel(appItem.title.take(16))
        .setLongLabel("${appItem.icon} ${appItem.title}")
        .setIcon(android.graphics.drawable.Icon.createWithResource(context, ai.sol.next.R.mipmap.ic_launcher))
        .setIntent(launchIntent)
        .build()
    sm.requestPinShortcut(shortcut, null)
}.getOrDefault(false)
