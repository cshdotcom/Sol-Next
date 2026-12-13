package ai.sol.next

import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.i18n.SolGlobalEqualityCopy
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolLabels
import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Real activity, editor, IME Send and dialog actions. The itinerary stays outside the repository. */
object ModeChoiceProbe {
    private fun View.editor(): EditText? {
        if (this is EditText && isShown) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).editor()?.let { return it }
        return null
    }

    suspend fun run(probe: Instrumentation, app: SolNextApp, result: Bundle) = coroutineScope {
        val pkg = "ai.sol.next.coretest"
        check(probe.targetContext.packageName == pkg && app.packageName == pkg)
        val network = app.getSystemService(ConnectivityManager::class.java)
        fun isolated() {
            check(network.activeNetwork == null && app.auth.account.value == null && !app.trialGateway.state.value.signedIn) {
                "Use only the offline signed-out laboratory package"
            }
        }
        isolated()
        val settings = app.settings
        check(!app.hasConfiguredModelApi() && settings.customApiKey.value.isBlank() &&
            settings.customModelProfiles.value.isEmpty() && settings.customModelId.value.isBlank())
        val session = app.session
        fun noScreen() = !session.virtualDisplayActive.value && app.vscreenPool.snapshot.value.activeCount == 0
        check(session.liveTurn.value?.active != true && noScreen() && session.pendingSnapshot.value == null)
        val fixture = File(app.filesDir, "mode-choice-original.txt")
        val original = fixture.readText().trim()
        check(original.length in 150..16_000 && original.contains("大交通") && original.contains("小交通"))
        result.putInt("modeInputChars", original.length)
        val ui = probe.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val copy = SolGlobalEqualityCopy.forLanguage(SolLanguage.ZH_CN)
        val previousLang = settings.appLanguage.value
        val previousResolved = ai.sol.next.i18n.SolI18n.resolveForContext(app, previousLang)
        val previousCompletion = settings.onboardingCompletedOnce.value
        val previousSkip = settings.onboardingWirelessSkipped.value
        val previousMandatory = settings.mandatoryPermsVerified.value
        val oldThread = app.conversations.activeThreadId.value
        val server = ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))
        val endpoint = "http://127.0.0.1:${server.localPort}/v1"
        val responder = launch(Dispatchers.IO) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use { socket ->
                    runCatching {
                        socket.soTimeout = 2500
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        var size = 0
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) size = line.substringAfter(':').trim().toInt()
                        }
                        repeat(size.coerceIn(0, 1_000_000)) { input.read() }
                        val body = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Offline chat fixture\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray())
                    }
                }
            }
        }
        var activity: Activity? = null
        var testThread: String? = null
        @Suppress("DEPRECATION")
        fun inspect(label: String, click: Boolean = false): Boolean {
            val root = ui.rootInActiveWindow ?: return false
            fun visit(node: AccessibilityNodeInfo, parent: AccessibilityNodeInfo?): Boolean {
                val button = if (node.isClickable && node.isEnabled) node else parent
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                if (node.isVisibleToUser) {
                    if (!click && (label in text || label in description)) return true
                    if (click && (label == text || label == description) && button != null) {
                        return button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try { if (visit(child, button)) return true } finally { child.recycle() }
                }
                return false
            }
            return try { root.packageName?.toString() == pkg && visit(root, null) } finally { root.recycle() }
        }
        suspend fun waitFor(step: String, timeout: Long = 12_000L, ok: suspend () -> Boolean) {
            result.putString("modeStep", step)
            check(withTimeoutOrNull(timeout) {
                while (true) {
                    isolated()
                    if (ok()) break
                    delay(80L)
                }
                true
            } == true) { "Mode probe timed out at $step" }
        }
        suspend fun click(label: String) = waitFor("click-$label") { inspect(label, true) }
        suspend fun ready(hint: String, draft: String = "") = withContext(Dispatchers.Main) {
            val et = activity?.window?.decorView?.editor()
            et?.hint?.toString() == hint && et.text.toString() == draft && et.hasWindowFocus()
        }
        suspend fun send(restore: Boolean = false) {
            isolated()
            withContext(Dispatchers.Main) {
                val et = checkNotNull(activity?.window?.decorView?.editor())
                if (!restore) et.setText(original)
                check(et.text.toString() == original)
                et.setSelection(original.length)
                et.onEditorAction(EditorInfo.IME_ACTION_SEND)
            }
        }
        val dialog = "这条消息怎么处理？"
        val execute = "用任务模式执行这一次"
        val chat = "用对话模式回答"
        val cancel = "取消，保留草稿"
        suspend fun offer(restore: Boolean = false) {
            val previous = session.liveTurn.value?.id
            val turns = app.conversations.activeThread().turns.size
            send(restore)
            waitFor("task-mode-choice") {
                inspect(dialog) && inspect(execute) && inspect(chat) && inspect(cancel)
            }
            check(noScreen() && previous == session.liveTurn.value?.id &&
                turns == app.conversations.activeThread().turns.size)
        }
        suspend fun verifyTrip(previous: String?, key: String) {
            waitFor(key, 30_000L) {
                check(!inspect(dialog)) { "A second confirmation opened in Task mode" }
                val turn = session.liveTurn.value
                turn != null && turn.id != previous && !turn.active && !turn.conversational &&
                    turn.threadId == testThread && turn.intentText == original
            }
            val turn = checkNotNull(session.liveTurn.value)
            val rows = turn.streamedReply.lineSequence().count { it.startsWith("- ") }
            check(turn.routeInfo == "行程助理" && turn.verifiedResult == false &&
                "行程核对 0/41 项" in turn.streamedReply && rows == 41 && "待核验" in turn.streamedReply) {
                "Unexpected trip report ${turn.routeInfo} rows=$rows verified=${turn.verifiedResult} header=${turn.streamedReply.take(100)}"
            }
            waitFor("persist-$key") { app.conversations.activeThread().turns.any { it.id == turn.id && it.replyText.contains("0/41 项") } }
            result.putInt(key, rows)
            result.putBoolean("${key}MissingApps", "未安装或无法打开" in turn.streamedReply)
            result.putBoolean("${key}Unverified", true)
            val visible = withTimeoutOrNull(4000L) {
                while (!inspect("待核验") && !inspect("0/41 项")) delay(120L)
                true
            }
            result.putBoolean("${key}Rendered", visible == true)
        }
        try {
            testThread = app.conversations.createNewThread().id
            withContext(Dispatchers.Main) {
                settings.setAppLanguage(SolLanguage.ZH_CN.code)
                SolLabels.select(SolLanguage.ZH_CN)
                settings.saveCustomModelConfigAtomic(endpoint, "offline-mode-probe", "", activateNow = true)
            }
            check(app.hasConfiguredModelApi() && settings.matchesCustomRoute(endpoint, ""))
            activity = probe.startActivitySync(Intent(app, SolCanvasActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("home", 25_000L) {
                when {
                    inspect("适配这台手机") -> { inspect("跳过", true) || inspect("完成", true); false }
                    inspect("基础权限已全部就绪，稍后再配对后台副屏 · 立即进入 ›", true) -> false
                    inspect("暂不开启全部权限 · 稍后在设置中配置，先进入工作台 ›", true) -> false
                    else -> ready(copy.composerHintChat) && inspect(copy.modeChat) && inspect(copy.modeTask)
                }
            }
            offer()
            check(inspect("不操作手机") && inspect("按需操作 App"))
            delay(220)
            ui.takeScreenshot()?.let { bmp ->
                try {
                    File(app.filesDir, "mode-offer.png").outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bmp.recycle() }
            }
            result.putBoolean("modeOfferedWithoutExecution", true)
            click(cancel)
            waitFor("restore") { ready(copy.composerHintChat, original) && noScreen() }
            result.putBoolean("modeRestored", true)
            offer(restore = true)
            val before = session.liveTurn.value?.id
            click(execute)
            waitFor("dismiss-choice") { !inspect(dialog) }
            verifyTrip(before, "modeConfirmedRows")
            waitFor("ready-chat") { ready(copy.composerHintChat) }
            result.putBoolean("modeOneShot", true)
            offer()
            click(chat)
            waitFor("chat-only", 25_000L) {
                check(noScreen())
                val turn = session.liveTurn.value
                turn?.conversational == true && !turn.active && turn.intentText == original
            }
            result.putBoolean("modeChatNoScreen", true)
            result.putBoolean("modeLocalReply", session.liveTurn.value?.streamedReply?.contains("Offline chat fixture") == true)
            waitFor("chat-idle") { ready(copy.composerHintChat) }
            click(copy.modeTask)
            waitFor("manual-task") { ready(copy.composerHintTask) }
            val chatId = session.liveTurn.value?.id
            send()
            verifyTrip(chatId, "modeManualRows")
            result.putString("modeStep", "passed")
        } finally {
            server.close()
            responder.cancel()
            withContext(NonCancellable + Dispatchers.Main) {
                activity?.finish()
                if (testThread != null && session.liveTurn.value?.threadId == testThread &&
                    session.liveTurn.value?.active == true) session.stopComposerReply()
                if (settings.matchesCustomRoute(endpoint, "") && settings.customModelId.value == "offline-mode-probe") {
                    settings.clearCustomModelConfig()
                }
                check(!app.hasConfiguredModelApi()) { "Fixture route cleanup failed" }
                settings.setOnboardingCompletedOnce(previousCompletion)
                settings.setOnboardingWirelessSkipped(previousSkip)
                settings.setMandatoryPermsVerified(previousMandatory)
                settings.setAppLanguage(previousLang)
                SolLabels.select(previousResolved)
                testThread?.let { app.conversations.deleteThread(it) }
                app.conversations.selectThread(oldThread)
                fixture.delete()
            }
            // Instrumentation can kill this process as soon as the probe returns.
            // Flush the restored language and loopback profile before the next run.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                check(app.getSharedPreferences("sol_next_zero_config_settings", 0).edit().commit())
            }
        }
    }
}
