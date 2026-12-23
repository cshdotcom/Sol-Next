package ai.sol.next

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Renders sheets in an already-offline, signed-out test host. Does not submit tasks or import files. */
internal object CenterProbe {
    @androidx.compose.runtime.Composable private fun Home(night:Boolean) {
        val amplitude=androidx.compose.runtime.remember { kotlinx.coroutines.flow.MutableStateFlow(0f) }
        ai.sol.next.canvas.orbit.SolOrbitMainScreen(
            isDark=night,
            activeModelName="Sol Next",
            activeProfileId="",
            customProfiles=emptyList(),
            deepseekEffort="auto",
            otaState=ai.sol.next.os.SolOtaManager.OtaState(),
            taskPill=null,
            persistedTurns=emptyList(),
            liveTurn=null,
            chatTurn=null,
            richGenUi=emptyMap(),
            virtualScreen=ai.sol.next.canvas.v8.SolVirtualScreenStatus(),
            virtualFrameFlow=androidx.compose.runtime.remember { kotlinx.coroutines.flow.MutableStateFlow<android.graphics.Bitmap?>(null) },
            voiceState=ai.sol.next.voice.SolLiveVoiceEngine.VoiceState(),
            micAmplitudeFlow=amplitude,
            aiAmplitudeFlow=amplitude,
            micMuted=false,
            onOpenDrawer={ error("Preview cannot execute actions") },
            onNewChat={ error("Preview cannot execute actions") },
            onOpenAccount={ error("Preview cannot execute actions") },
            onOpenReportArchive={ error("Preview cannot execute actions") },
            onSelectProfile={ _ -> error("Preview cannot execute actions") },
            onDeleteCustomProfile={ _ -> error("Preview cannot execute actions") },
            onRequestAddCustomModel={ error("Preview cannot execute actions") },
            onOpenModelSettings={ error("Preview cannot execute actions") },
            onSelectQuickEffort={ _ -> error("Preview cannot execute actions") },
            onOpenPlusMenu={ error("Preview cannot execute actions") },
            onTriggerOtaUpgrade={ error("Preview cannot execute actions") },
            onDismissOtaBanner={ error("Preview cannot execute actions") },
            onSubmitMessage={ _ -> error("Preview cannot execute actions") },
            onStopCurrent={ error("Preview cannot execute actions") },
            onOpenVirtualPhoneOverlay={ error("Preview cannot execute actions") },
            onBringVirtualToMain={ error("Preview cannot execute actions") },
            onCloseVirtualDisplay={ error("Preview cannot execute actions") },
            onToggleInChatVoice={ error("Preview cannot execute actions") },
            onOpenOrbitVoice={ error("Preview cannot execute actions") },
            onToggleVoiceMute={ error("Preview cannot execute actions") },
            onStopVoice={ error("Preview cannot execute actions") },
            onSpeakReply={ _ -> error("Preview cannot execute actions") },
            onCopyText={ _ -> error("Preview cannot execute actions") },
            onFeedback={ _,_ -> error("Preview cannot execute actions") },
            onRegenerate={ _,_ -> error("Preview cannot execute actions") },
            onPushToFeishu={ _,_ -> error("Preview cannot execute actions") },
            onPushToWechat={ _,_ -> error("Preview cannot execute actions") },
            onExportReport={ _,_ -> error("Preview cannot execute actions") },
            onSaveRoutine={ _,_ -> error("Preview cannot execute actions") },
            onSaveSkill={ _,_,_ -> error("Preview cannot execute actions") },
        )
    }

    suspend fun run(probe:Instrumentation,app:SolNextApp,result:Bundle,russian:Boolean=false) {
        check(probe.targetContext.packageName=="ai.sol.next.coretest")
        check(app.auth.account.value==null && !app.hasConfiguredModelApi()) { "Use a signed-out isolated test app" }
        check(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null) { "Disable network before local UI verification" }
        val previousLanguage=app.settings.appLanguage.value
        val previousResolved=ai.sol.next.i18n.SolI18n.resolveForContext(app,previousLanguage)
        val selected=if(russian) ai.sol.next.i18n.SolLanguage.RU else ai.sol.next.i18n.SolLanguage.ZH_CN
        val prefix=if(russian) "ru-" else ""
        val resultPrefix=if(russian) "ru_" else ""
        withContext(Dispatchers.Main) {
            app.settings.setAppLanguage(selected.code)
            ai.sol.next.i18n.SolLabels.select(selected)
        }
        try {
        val activity=probe.startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        val pages=if(russian) listOf(
            "home" to "Рабочая область", "night" to "Рабочая область", "receipts" to "Проверка чеков", "events" to "Задачи по событиям","projects" to "Проекты и диалоги","duty" to "Дежурство", "workspace" to "Рабочая область", "desk" to "Текущий диалог", "tools" to "Инструменты и устройства",
            "skills" to "Поиск навыков и сценариев", "touch" to "Проверка точности касаний",
            "results" to "Центр результатов", "trip" to "Изменить даты поездки",
            "memory" to "Личная память и напоминания", "steps" to "Шаги и обучение",
            "codex" to "Помощник Sol Next", "notice" to "Проверить уведомление и задачу"
        ) else listOf("home" to "工作区", "night" to "工作区", "receipts" to "图片票据核对", "events" to "事件待办","projects" to "项目与会话","duty" to "消息值守","workspace" to "工作区","desk" to "当前会话","tools" to "工具与设备","skills" to "搜索技能或用途",
            "touch" to "原生 1:1 精准触控","results" to "成果中心","trip" to "行程改期")
        val codex=ai.sol.next.superapp.SolCodexHub(app)
        var presented=0
        val problems=mutableListOf<String>()
        fun visibleText():String {
            val root=probe.uiAutomation.rootInActiveWindow ?: return ""
            if(root.packageName?.toString()!=app.packageName) { root.recycle();return "" }
            val lines=mutableListOf<String>()
            fun visit(node:AccessibilityNodeInfo) {
                if(node.isVisibleToUser) {
                    node.text?.toString()?.takeIf { it.isNotBlank() }?.let { lines+=it }
                    node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { lines+=it }
                }
                for(i in 0 until node.childCount) node.getChild(i)?.let { child->visit(child);child.recycle() }
            }
            try { visit(root) } finally { root.recycle() }
            return lines.distinct().joinToString("\n")
        }
        for((page,expected) in pages) {
            val initialProblems=problems.size
            check(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null) { "Network state changed during local UI verification" }
            val host=withContext(Dispatchers.Main) {
                val dialog=ComponentDialog(activity)
                val compose=ComposeView(activity).apply {
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                }
                dialog.setContentView(compose)
                dialog.show()
                dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
                compose.setContent {
                    ai.sol.next.i18n.ProvideSolI18n(selected.code) {
                    ai.sol.next.ui.theme.SolTheme(dark=page=="night",reduceMotion=true) {
                        when(page) {
                            "home","night" -> Home(page=="night")
                            "receipts" -> ai.sol.next.superapp.SolReceiptReviewSheet(app,{})
                            "events" -> ai.sol.next.personal.SolEventRulesSheet(app,{})
                            "projects" -> ai.sol.next.superapp.SolProjectLibrary(app,{},{error("Probe cannot open chats")})
                            "duty" -> ai.sol.next.personal.SolDutySheet(app,{})
                            "workspace" -> ai.sol.next.canvas.orbit.SolOrbitWorkspace(app,false,{},{ error("Probe must not navigate") })
                            "results" -> ai.sol.next.superapp.SolResultsCenterSheet(app) { }
                            "trip" -> ai.sol.next.superapp.SolTripRevisionSheet(app,{ },{ error("Probe must not apply a travel change") })
                            "notice" -> ai.sol.next.personal.SolNoticeReviewSheet(app) { }
                            "steps" -> ai.sol.next.superapp.SolStepStudioSheet(app,"",emptyList(),{})
                            "codex" -> ai.sol.next.superapp.SolCodexSheet(app,codex,"",true,{ },{ _,_ -> error("Probe must not submit a Codex plan") })
                            else -> ai.sol.next.superapp.SolMissionSheet(app,page,{ },
                                { error("Probe must not submit a task") },
                                { error("Probe must not navigate away") },
                                { error("Probe must not send a desktop task") })
                        }
                    }
                    }
                }
                dialog to compose
            }
            try {
                val text=withTimeoutOrNull(12000) {
                    var current=""
                    while(expected !in current || (!russian && page=="touch" && "虚拟屏画面" !in current)) {
                        delay(120)
                        current=visibleText()
                    }
                    current
                } ?: visibleText()
                val localeMatches=expected in text
                if(text.isBlank()) problems+="$page · no readable text"
                /* check expected after saving evidence */
                if(russian) {
                    val forbidden=listOf("任务中心","成果中心","行程改期","个人记忆与提醒","搜索技能或用途","工具与设备","选择执行方式","保存版本","导入文件","新对话","返回聊天")
                    result.putString("${resultPrefix}center_${page}_untranslated",forbidden.filter { key -> text.lineSequence().any { it.trim()==key } }.joinToString("|"))
                    result.putString("${resultPrefix}center_${page}_locale",selected.code)
                }
                delay(250)
                val screen=checkNotNull(probe.uiAutomation.takeScreenshot()) { "Screenshot unavailable for $page" }
                try {
                    val pixels=if(screen.config==Bitmap.Config.HARDWARE) checkNotNull(screen.copy(Bitmap.Config.ARGB_8888,false)) else screen
                    try {
                        val colors=(1..23).flatMap { y->(1..15).map { x->pixels.getPixel(x*(pixels.width-1)/16,y*(pixels.height-1)/24) } }.toSet()
                        if(colors.size<2) problems+="$page · screenshot appears blank"
                    } finally { if(pixels!==screen)pixels.recycle() }
                    probe.targetContext.openFileOutput("${prefix}center-$page.png",0).use { check(screen.compress(Bitmap.CompressFormat.PNG,100,it)) }
                } finally { screen.recycle() }
                probe.targetContext.openFileOutput("${prefix}center-$page.txt",0).use { it.write(text.toByteArray(Charsets.UTF_8)) }
                result.putString("${resultPrefix}center_$page","visible=${if(localeMatches)expected else "missing"}; screenshot=files/${prefix}center-$page.png; text=files/${prefix}center-$page.txt; chars=${text.length}")
                if(!localeMatches) problems+="$page · expected label $expected missing"
                if (!russian && page in setOf("home", "night")) {
                    val missing = setOf("CLI", "虚拟屏任务", "/workspace", "/resume", "/skills", "/plugins", "/mcp", "/termux") -
                        text.lineSequence().map { it.trim() }.toSet()
                    if (missing.isNotEmpty()) problems += "$page · missing commands or modes $missing"
                }
                if (!russian && page == "touch" && "虚拟屏画面" !in text) problems += "$page · missing screen controls"
                if(page in setOf("desk","tools","skills","touch","memory") && (if(russian) "Центр задач" else "任务中心") !in text)
                    problems+="$page · task center title missing"
                val untranslated=result.getString("${resultPrefix}center_${page}_untranslated").orEmpty()
                if(russian && untranslated.isNotBlank()) problems+="$page · untranslated $untranslated"
                if(problems.size==initialProblems)presented++
            } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
            catch(error:Throwable) {
                problems+="$page · ${error.javaClass.simpleName} ${error.message.orEmpty().take(180)}"
                result.putString("${resultPrefix}center_${page}_failure",problems.last())
                val text=visibleText()
                probe.targetContext.openFileOutput("${prefix}center-$page.txt",0).use { it.write(text.toByteArray()) }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable+Dispatchers.Main) { host.second.disposeComposition();host.first.dismiss() }
                delay(150)
            }
        }
        check(app.auth.account.value==null && !app.hasConfiguredModelApi())
        check(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null)
        codex.cancel(true)
        result.putInt(if(russian) "ruCenterPresented" else "centerPresented",presented)
        result.putBoolean(if(russian) "ruCenterOffline" else "centerOffline",true)
        result.putInt(if(russian) "ruCenterAttempted" else "centerAttempted",pages.size)
        result.putString(if(russian) "ruCenterProblems" else "centerProblems",problems.joinToString("\n"))
        check(problems.isEmpty()) { "UI verification failed after all pages: "+problems.joinToString(" | ") }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable+Dispatchers.Main) {
                app.settings.setAppLanguage(previousLanguage)
                ai.sol.next.i18n.SolLabels.select(previousResolved)
            }
        }
    }
}
