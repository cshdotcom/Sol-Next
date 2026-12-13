package ai.sol.next

import ai.sol.next.canvas.orbit.SolOrbitMode
import ai.sol.next.i18n.SolGlobalEqualityCopy
import ai.sol.next.i18n.SolLanguage
import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Renders sheets in an already-offline, signed-out test host. Does not submit tasks or import files. */
internal object CenterProbe {
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @androidx.compose.runtime.Composable private fun Home(night:Boolean, running:Boolean = false) {
        val amplitude=androidx.compose.runtime.remember { kotlinx.coroutines.flow.MutableStateFlow(0f) }
        val mode = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(SolOrbitMode.CHAT) }
        ai.sol.next.canvas.orbit.SolOrbitMainScreen(
            isDark=night,
            mode = mode.value,
            onModeChange = { mode.value = it },
            activeModelName="Sol Next",
            activeProfileId="",
            customProfiles=emptyList(),
            deepseekEffort="auto",
            otaState=ai.sol.next.os.SolOtaManager.OtaState(),
            taskPill=null,
            persistedTurns=emptyList(),
            liveTurn = if (running) ai.sol.next.session.SolSessionHub.LiveTurn(
                id = "mode-probe", threadId = "fixture", intentText = "Local test", statusHint = "Running",
            ) else null,
            attachedFileName = if (running) "fixture.txt" else null,
            onOpenMultiVirtualScreen = { error("Preview cannot open screens") },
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
            modifier = (if (running) Modifier.widthIn(max = 320.dp) else Modifier)
                .semantics { testTagsAsResourceId = true },
        )
    }

    private fun View.editor(): EditText? {
        if (this is EditText) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).editor()?.let { return it }
        return null
    }

    private suspend fun verifyModes(probe: Instrumentation, host: ComposeView, language: SolLanguage, running: Boolean) {
        val copy = SolGlobalEqualityCopy.forLanguage(language)
        val draft = "Draft · 草稿 · Черновик\n" + "1234567890".repeat(900)
        val editor = withTimeoutOrNull(4000) {
            withContext(Dispatchers.Main) {
                while (host.editor()?.hint?.toString() != copy.composerHintChat) delay(50)
                checkNotNull(host.editor()).apply {
                    setText(draft)
                    setSelection(7)
                }
            }
        } ?: error("Chat input missing")
        fun hasLabel(node: AccessibilityNodeInfo, label: String): Boolean {
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return true
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (hasLabel(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        fun visit(node: AccessibilityNodeInfo, tag: String, label: String, click: Boolean): Boolean {
            if (node.viewIdResourceName == tag && node.isVisibleToUser && hasLabel(node, label)) {
                // Compose exposes the current tab as selected, with no click action.
                if (!click) return node.isSelected
                return !node.isSelected && node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (visit(child, tag, label, click)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun tab(tag: String, label: String, click: Boolean) {
            val found = withTimeoutOrNull(4000) {
                while (true) {
                    val root = probe.uiAutomation.rootInActiveWindow
                    if (root != null) try {
                        if (root.packageName?.toString() == probe.targetContext.packageName && visit(root, tag, label, click)) break
                    } finally { root.recycle() }
                    delay(50)
                }
                true
            }
            check(found == true) { "Missing or unresponsive tab $tag, click=$click" }
        }
        tab("orbit-mode-chat", copy.modeChat, false)
        for (task in listOf(true, false)) {
            val tag = if (task) "orbit-mode-task" else "orbit-mode-chat"
            val label = if (task) copy.modeTask else copy.modeChat
            val hint = if (!task) copy.composerHintChat else if (running) copy.composerHintSteer else copy.composerHintTask
            tab(tag, label, true)
            tab(tag, label, false)
            withContext(Dispatchers.Main) {
                check(host.editor() === editor && editor.text.toString() == draft && editor.selectionEnd == 7) {
                    "Mode change replaced the editor, draft or cursor"
                }
                check(editor.hint?.toString() == hint) { "Unexpected composer hint for $tag" }
            }
        }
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
            "touch" to "个人触点校准","results" to "成果中心","trip" to "行程改期")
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
                    while(expected !in current) { delay(120);current=visibleText() }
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
                if(page in setOf("desk","tools","skills","touch","memory") && (if(russian) "Центр задач" else "任务中心") !in text)
                    problems+="$page · task center title missing"
                val untranslated=result.getString("${resultPrefix}center_${page}_untranslated").orEmpty()
                if(russian && untranslated.isNotBlank()) problems+="$page · untranslated $untranslated"
                if (page == "home" || page == "night") {
                    val running = page == "night"
                    val language = if (running) SolLanguage.EN else selected
                    if (running) withContext(Dispatchers.Main) {
                        // Replace the entire fixture tree, including the changed locale provider.
                        // Reusing the previous slot table would attach its state to the new theme.
                        host.second.disposeComposition()
                        host.second.setContent {
                            ai.sol.next.i18n.ProvideSolI18n(language.code) {
                                ai.sol.next.ui.theme.SolTheme(dark = true, reduceMotion = true) {
                                    Home(night = true, running = true)
                                }
                            }
                        }
                    }
                    verifyModes(probe, host.second, language, running)
                    result.putBoolean("${resultPrefix}center_${page}_modes", true)
                }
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
            // Instrumentation can kill this process as soon as the probe returns.
            // Flush the restored language and loopback profile before the next run.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                check(app.getSharedPreferences("sol_next_zero_config_settings", 0).edit().commit())
            }
        }
    }
}
