// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolOsAccessibilityService
import android.app.KeyguardManager
import android.content.*
import android.graphics.PixelFormat
import android.os.*
import android.view.*
import android.view.WindowManager.LayoutParams as LP
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs
import kotlin.math.roundToInt

internal class DockReturn(val tasks:Boolean, val screen:DockScreen?, val draft:String, val page:String="") {
    fun consumedDraft(next:DockReturn?, originalRevision:Long, revision:Long, text:String) =
        next == null && draft.isNotEmpty() && originalRevision == revision && text.trim() == draft
}

internal fun DockState.allowsSpokenQuestion() =
    sharing && !confirm && !control && !voiceSetup && !working && !listening

// A folded or detached overlay has no screen picker or count. Subscribe only
// while those controls are visible, and render the current list on opening.
internal class DockScreenObserver {
    private var observation: Job? = null
    private var current = emptyList<DockScreen>()

    fun show(scope: CoroutineScope, pool: StateFlow<PoolSnapshot>, changed: (List<DockScreen>) -> Unit): List<DockScreen> {
        if (observation?.isActive == true) return current
        current = dockScreens(pool.value.slots)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            pool.collect {
                val next = dockScreens(it.slots)
                if (next != current) {
                    current = next
                    changed(next)
                }
            }
        }
        observation = job
        job.start()
        return current
    }

    fun hide() {
        observation?.cancel()
        observation = null
        current = emptyList()
    }
}

/** Only a signed-in mobile workspace creates this controller. Android owns projection
 * consent. No display-0 action may be inferred from a transcription or a model answer. */
internal class MobileTaskWindow(private val app:SolNextApp) {
    val returning=MutableStateFlow<DockReturn?>(null)
    private val windows=app.getSystemService(WindowManager::class.java)
    private val keys=app.getSystemService(KeyguardManager::class.java)
    private val keyboard=app.getSystemService(InputMethodManager::class.java)
    private val voice=MobileDockVoice(app)
    private var conversation:MobileLiveTalk?=null
    private var spokenJob:Job?=null
    private val chat=MobileShareChat(app)
    private val control=MobileScreenControl(app)
    private lateinit var work:CoroutineScope
    private var job:Job?=null
    private var speechTimer:Job?=null
    private var state=DockState()
    private val screenObserver = DockScreenObserver()
    private var selectedApp: String? = null
    private var enabled=false
    private var dismissed=false
    private var foreground=false
    private var showInApp=false
    private var sharingVoice=false
    private var hiddenForFrame=false
    private var lock=false
    private var attached=false
    private var armed=false
    private var dragging=false
    private var x0=0f
    private var y0=0f
    private var lastX=0
    private var lastY=0
    private var right=true
    private var anchor=.36f
    private var frameQueued=false
    private var generation=0
    private var inputRevision=0L
    private val owner=app.auth.account.value?.let{it.uid to it.loggedInAtMs}
    private val lp=LP(LP.WRAP_CONTENT,LP.WRAP_CONTENT,LP.TYPE_APPLICATION_OVERLAY,
        LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT).apply {
        gravity=Gravity.TOP or Gravity.LEFT
        title="codex go · 交互"
        @Suppress("DEPRECATION")
        softInputMode=LP.SOFT_INPUT_ADJUST_RESIZE
    }
    private val window=lazy {
        MobileFloatView(app,::action,{ go(true,it) },::drag){
            inputRevision++
            if(attached && state.open && (lp.flags and LP.FLAG_SECURE)==0 && !hiddenForFrame) draw()
        }.apply {
            addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v:View) = Unit
                override fun onViewDetachedFromWindow(v:View) {
                    if(!attached)return
                    // The system removed our only stop control (e.g. overlay permission revoked).
                    attached=false;dragging=false;armed=false
                    hideIme()
                    windowUnavailable()
                }
            })
        }
    }
    private val ui get()=window.value
    private val guard=object:BroadcastReceiver(){
        override fun onReceive(c:Context,i:Intent) {
            lock=i.action==Intent.ACTION_SCREEN_OFF || keys.isKeyguardLocked
            if(lock) reset()
            draw()
        }
    }
    private val config=object:ComponentCallbacks{
        override fun onConfigurationChanged(c:android.content.res.Configuration){if(attached)draw()}
        override fun onLowMemory(){if(!attached)chat.clear()}
    }
    private fun valid()=owner!=null && app.auth.account.value?.let{it.uid to it.loggedInAtMs}==owner
    private fun px(n:Int)=(app.resources.displayMetrics.density*n).roundToInt()
    private fun message(text:String){ Toast.makeText(app,text,Toast.LENGTH_SHORT).show() }

    suspend fun watch():Unit=supervisorScope {
        work=this
        val filter=IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(app,guard,filter,ContextCompat.RECEIVER_NOT_EXPORTED)
        app.registerComponentCallbacks(config)
        try {
            launch {
                combine(app.session.appInForeground,app.settings.floatingCapsule){fg,pref->fg to pref}
                    .distinctUntilChanged().collectLatest { (fg,pref)->
                        if(fg!=foreground) {
                            if(fg) { dismissed=false;showInApp=false }
                            else if(!state.sharing&&!state.control)showInApp=false
                            foreground=fg
                        }
                        if(!pref && enabled)reset()
                        enabled=pref
                        if(!fg && !attached)delay(230)
                        lock=keys.isKeyguardLocked
                        if(fg && !showInApp && !state.sharing && !state.control)fold()
                        draw()
                    }
            }
            launch {
                MobileScreenShare.active.collect { live ->
                    if(live && (state.control || control.active.value)) {
                        MobileScreenShare.stop()
                    } else if(live && valid()) {
                        dismissed=false
                        set(state.copy(sharing=true,open=true,confirm=false,grid=false,status="",answer=""))
                    } else if(state.sharing) endShare()
                }
            }
            launch {
                app.auth.account.first { !valid() }
                reset();detach()
            }
            awaitCancellation()
        } finally {
            reset();detach()
            runCatching{app.unregisterReceiver(guard)}
            app.unregisterComponentCallbacks(config)
        }
    }
    fun show(){
        if(!valid())return
        app.settings.setFloatingCapsule(true)
        enabled=true;dismissed=false;showInApp=true
        set(state.copy(open=true))
    }
    private fun set(next:DockState){state=next;draw()}
    private fun reset(){
        screenObserver.hide()
        generation++;job?.cancel();job=null
        control.stop();MobileScreenShare.stop();chat.clear();silence()
        selectedApp=null
        returning.value=null
        state=DockState();showInApp=false;hiddenForFrame=false
        if(window.isInitialized())ui.input.text?.clear()
    }
    private fun detach(){
        screenObserver.hide()
        if(!attached)return
        attached=false;dragging=false;armed=false
        hideIme()
        runCatching{windows.removeViewImmediate(ui)}
        lp.flags=lp.flags or LP.FLAG_NOT_FOCUSABLE
    }
    private fun windowUnavailable(){
        detach()
        if(state.control || state.sharing) reset()
        else if(state.listening || state.speaking){
            silence()
            state=state.copy(status="")
        }
    }
    private fun draw(){
        if(lock || !enabled || dismissed || !valid() || (foreground&&!showInApp&&!state.sharing&&!state.control)){
            screenObserver.hide()
            if(attached)windowUnavailable()
            return
        }
        if(!attached && (!SolPermissionBootstrap.hasOverlayPermission(app) ||
            !SolPermissionBootstrap.hasWorkspaceAccess(app) || keys.isKeyguardLocked)){
            windowUnavailable();return
        }
        if(state.showScreenPicker && !hiddenForFrame) {
            val screens = screenObserver.show(work,app.vscreenPool.snapshot) { next ->
                if(attached && state.showScreenPicker && !hiddenForFrame &&
                    (state.grid || state.screens.size != next.size))draw()
            }
            if(state.screens != screens) state=state.copy(screens=screens)
        } else screenObserver.hide()
        ui.bind(state)
        ui.visibility=if(hiddenForFrame)View.INVISIBLE else View.VISIBLE
        val discreet=state.sharing || state.confirm || state.control || state.answer.isNotEmpty() ||
            !ui.input.text.isNullOrEmpty() || state.listening
        lp.flags=if(discreet)lp.flags or LP.FLAG_SECURE else lp.flags and LP.FLAG_SECURE.inv()
        lp.flags=if(state.open)lp.flags or LP.FLAG_WATCH_OUTSIDE_TOUCH else lp.flags and LP.FLAG_WATCH_OUTSIDE_TOUCH.inv()
        val size=app.resources.displayMetrics
        val room=(size.widthPixels-px(6)).coerceAtLeast(px(80))
        val width=if(state.open) minOf(px(364),room) else minOf(px(166),room)
        ui.measure(View.MeasureSpec.makeMeasureSpec(width,if(state.open)View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(size.heightPixels,View.MeasureSpec.AT_MOST))
        lp.width=ui.measuredWidth;lp.height=LP.WRAP_CONTENT
        val maxX=(size.widthPixels-lp.width).coerceAtLeast(0)
        val maxY=(size.heightPixels-ui.measuredHeight-px(80)).coerceAtLeast(0)
        lp.x=if(right)maxX else 0
        lp.y=(anchor*(size.heightPixels-px(80))-ui.measuredHeight*.5f).roundToInt().coerceIn(0,maxY)
        runCatching {
            if(attached)windows.updateViewLayout(ui,lp)
            else { windows.addView(ui,lp);attached=true }
        }.onFailure { windowUnavailable() }
    }
    private fun drag(view:View,event:MotionEvent):Boolean {
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN -> {
                x0=event.rawX;y0=event.rawY;lastX=lp.x;lastY=lp.y;dragging=false;armed=true
            }
            MotionEvent.ACTION_MOVE -> if(armed){
                val dx=event.rawX-x0;val dy=event.rawY-y0
                if(!dragging && abs(dx)+abs(dy)<ViewConfiguration.get(app).scaledTouchSlop)return true
                dragging=true
                val size=app.resources.displayMetrics
                lp.x=(lastX+dx).toInt().coerceIn(0,(size.widthPixels-lp.width).coerceAtLeast(0))
                lp.y=(lastY+dy).toInt().coerceIn(0,(size.heightPixels-ui.height-px(80)).coerceAtLeast(0))
                if(!frameQueued){
                    frameQueued=true
                    ui.postOnAnimation {
                        frameQueued=false
                        if(attached&&dragging)runCatching{windows.updateViewLayout(ui,lp)}
                            .onFailure { windowUnavailable() }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_UP -> if(armed){
                armed=false
                if(dragging){
                    dragging=false
                    val size=app.resources.displayMetrics
                    right=lp.x+lp.width/2>=size.widthPixels/2
                    anchor=((lp.y+ui.height*.5f)/(size.heightPixels-px(80)).coerceAtLeast(1)).coerceIn(0f,1f)
                    draw()
                }else if(event.actionMasked==MotionEvent.ACTION_UP)view.performClick()
            }
        }
        return true
    }

    private fun hideIme(){
        if(!window.isInitialized())return
        if((lp.flags and LP.FLAG_NOT_FOCUSABLE)==0){
            runCatching{ keyboard.hideSoftInputFromWindow(ui.input.windowToken,0) }
            ui.input.clearFocus()
            lp.flags=lp.flags or LP.FLAG_NOT_FOCUSABLE
        }
    }
    private fun fold(){
        hideIme()
        selectedApp=null
        state=state.copy(open=false,confirm=false,grid=false,voiceSetup=false,freefall=state.freefall && state.control)
        if(foreground&&!state.sharing&&!state.control&&!state.listening&&!state.working)showInApp=false
    }
    private fun silence(){
        conversation?.close()
        conversation=null
        if(spokenJob!=null) {
            spokenJob?.cancel()
            spokenJob=null
            hiddenForFrame=false
            state=state.copy(working=state.control)
        }
        sharingVoice=false;speechTimer?.cancel();voice.close()
        state=state.copy(listening=false,speaking=false)
    }
    private fun endShare(){
        if(!state.control){generation++;job?.cancel();job=null}
        silence();chat.clear();MobileScreenShare.stop()
        hiddenForFrame=false
        set(state.copy(sharing=false,answer="",marked=null,working=state.control,status="",confirm=false))
    }
    private fun go(tasks:Boolean=false,screen:DockScreen?=null,page:String="",draft:String=""){
        if(state.control)return
        if(screen!=null && app.vscreenPool.snapshot.value.slots.none(screen::matches)){
            set(state.copy(status="虚拟屏已更换，请重新选择"));return
        }
        silence();fold();showInApp=false
        val handoff=DockReturn(tasks,screen,draft,page)
        val revision=inputRevision
        returning.value=handoff
        if(!foreground)runCatching{
            app.startActivity(Intent(app,SolCanvasActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure {returning.compareAndSet(handoff,null);message("请先打开 codex go");draw();return}
        if(draft.isNotEmpty())work.launch {
            // The host consumes the handoff only once its composer is ready. Preserve any
            // subsequent edits, even if the user typed the exact same text again.
            val next=returning.first { it!==handoff }
            if(valid() && handoff.consumedDraft(next,revision,inputRevision,ui.input.text.toString())){
                ui.input.text.clear()
            }
        }
        draw()
    }
    private fun speak(thenListen:Boolean){
        if(state.answer.isBlank())return
        voice.close();set(state.copy(speaking=true,listening=false))
        if(!attached || !state.speaking)return
        val epoch=generation
        voice.speak(state.answer,completed={ok->
            if(valid()&&epoch==generation&&state.speaking){
                set(state.copy(speaking=false,status=if(ok)"" else "朗读不可用，请检查手机的语音合成设置"))
                if(thenListen && ok && sharingVoice && state.sharing && attached)listen()
            }
        })
    }
    private val voiceChoice by lazy { app.getSharedPreferences("mobile_voice",Context.MODE_PRIVATE) }
    private val voiceKey by lazy { "phone_asr_v2_"+ai.sol.next.settings.SolSettingsStore.modelReviewId(owner?.first.orEmpty()) }
    private fun startConversation(phoneApproved:Boolean) {
        val controlling=state.control
        val epoch=generation
        val sid=MobileScreenShare.sessionId
        if (controlling && !control.active.value || !controlling && sid==0L) return
        silence()
        fun available()=attached && valid() && !lock && epoch==generation && !state.confirm &&
            if (controlling) state.control && control.active.value
            else state.sharing && sid==MobileScreenShare.sessionId && !state.control
        fun clearAnswer() {
            if (spokenJob==null) return
            spokenJob?.cancel()
            spokenJob=null
            hiddenForFrame=false
            set(state.copy(working=false))
        }
        val live=MobileLiveTalk(app,app.ccSwitch.explicitModuleProfile("voice"),phoneApproved,::available,
            onInfo={ if (available()) set(state.copy(status=it)) },
            onText=turn@{ text ->
                if (!available()) return@turn
                val intent=MobileVoiceRules.parse(text)
                if (controlling) {
                    when(intent) {
                        MobileUtterance.STOP,MobileUtterance.PAUSE -> releaseControl()
                        MobileUtterance.STEER -> if (!control.steer(text)) message("当前操作已变化，指令未发送")
                        else -> message("请用文字补充，或说「停止」接回")
                    }
                    return@turn
                }
                clearAnswer()
                if (intent==MobileUtterance.STOP || intent==MobileUtterance.PAUSE) {
                    silence();set(state.copy(status="已结束语音，仍在共享"));return@turn
                }
                // Only an already-authorized projection can answer. No primary-screen
                // action is ever authorized by a transcript or by an assistant answer.
                val turn=work.launch(start=CoroutineStart.LAZY) {
                    try {
                        hiddenForFrame=true
                        set(state.copy(open=false,working=true,status="正在查看共享画面…",answer="",marked=null))
                        delay(110)
                        if (!available()) return@launch
                        val jpeg=MobileScreenShare.jpeg()
                        if (!available()) return@launch
                        hiddenForFrame=false
                        draw()
                        val answer=if(jpeg==null) "共享画面不可用，请查看所选应用"
                            else chat.ask(sid,text,jpeg)
                        ensureActive()
                        if (!available()) return@launch
                        set(state.copy(open=true,answer=answer,marked=if(jpeg!=null)chat.annotated else null,
                            status="继续提问，或说「结束语音」"))
                        conversation?.speak(answer)
                    } catch(e:CancellationException){ throw e }
                      catch(_:Exception){ if (available()) set(state.copy(open=true,status="未取得回答，请检查模型和网络")) }
                    finally {
                        if (spokenJob===coroutineContext[Job]) {
                            spokenJob=null
                            hiddenForFrame=false
                            set(state.copy(working=false))
                        }
                    }
                }
                spokenJob=turn
                turn.start()
            },
            onEnd={reason ->
                clearAnswer()
                conversation=null
                if (attached && valid()) set(state.copy(listening=false,status=reason))
            })
        conversation=live
        set(state.copy(listening=true,speaking=false,voiceSetup=false,status=if(controlling)
            "正在听补充指令，说「停止」接回" else "说完即发送问题与当前画面，点波形结束"))
        if (available()) live.start() else silence()
    }

    private fun listen(){
        if(!attached || (state.working && !state.control))return
        val route=voice.recognitionRoute()
        val phoneApproved=voiceChoice.getBoolean(voiceKey,false)
        val dialogue=(state.control || state.allowsSpokenQuestion()) && ui.input.text.isNullOrBlank()
        val streaming=dialogue && MobileRealtimeWire.supports(app.ccSwitch.explicitModuleProfile("voice"))
        if(MobileLiveTalk.busy()) {message("请先结束另一段语音");return}
        if(!streaming && !route.canListen(phoneApproved)){
            if(state.control){
                message("请打字补充指令，接回主屏后可选择语音识别方式")
                return
            }
            // Keep confirm intact: a dictated control command must never become a shared question.
            set(state.copy(voiceSetup=true,grid=false))
            message("手机语音可能联网识别。请明确选择识别方式。")
            return
        }
        if(!SolPermissionBootstrap.hasMicrophonePermission(app)){
            if(state.control)message("请先打字补充指令，接回主屏后可开启麦克风")
            else go(page="microphone")
            return
        }
        hideIme()
        voice.close()
        val initial=ui.input.text.toString()
        if (dialogue) { startConversation(phoneApproved);return }
        val live=state.allowsSpokenQuestion() && initial.isBlank()
        sharingVoice=live
        set(state.copy(listening=true,speaking=false,voiceSetup=false,status=if(live)"连续问答 · 说完后发送画面和问题，点波形停止" else "语音转文字 · 确认后发送"))
        if(!attached || !state.listening)return
        speechTimer?.cancel()
        speechTimer=work.launch {
            delay(43_000)
            if(state.listening){
                silence();set(state.copy(open=true,status="已结束录音。可以再次点麦克风。"))
            }
        }
        val epoch=generation
        voice.start(route,phoneApproved,onPartial={partial->
            if(valid() && epoch==generation && state.listening && !state.confirm && ui.input.text.toString()==initial)
                set(state.copy(status=partial.take(100)))
        },onResult={text,code->
            if(valid() && epoch==generation && state.listening){
                speechTimer?.cancel()
                val accepted=!text.isNullOrBlank() && ui.input.text.toString()==initial
                val error=when(code){
                    MobileDockVoice.ERROR_BACKGROUND -> "系统限制了后台录音。请返回 codex go 再试。"
                    MobileDockVoice.ERROR_MODEL -> "语音模型不可用，请检查 CC Switch 的语音线路。"
                    android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "系统未允许录音，请检查麦克风权限。"
                    else -> "没有获得语音，请检查系统语音识别或直接打字。"
                }
                set(state.copy(listening=false,open=true,status=if(accepted)"" else error))
                if(accepted && attached && valid() && epoch==generation && !lock){
                    ui.input.setText(initial+text.orEmpty().trim())
                    ui.input.setSelection(ui.input.length())
                    if(live && sharingVoice && state.sharing)send(true)
                }else sharingVoice=false
            }
        })
    }
    private fun releaseControl(){
        silence()
        if(control.active.value)control.stop()
        else if(state.control){
            generation++;job?.cancel();job=null
            set(state.copy(open=true,working=false,control=false,freefall=false,answer="已停止接管",status=""))
        }
    }
    private fun action(a:DockAction){
        if(!valid() || lock || !attached)return
        if(state.control && (a==DockAction.STOP || a==DockAction.CONTROL)){
            releaseControl();return
        }
        if(state.voiceSetup)when(a){
            DockAction.SHARE -> {
                voiceChoice.edit().putBoolean(voiceKey,true).apply()
                set(state.copy(voiceSetup=false));listen();return
            }
            DockAction.VOICE -> {message("请选择「手机语音」或「配置模型」");return}
            DockAction.CONTROL -> {go(page="voice");return}
            else -> state=state.copy(voiceSetup=false)
        }
        when(a){
            DockAction.OPEN -> set(state.copy(open=true))
            DockAction.FOLD -> {fold();draw()}
            DockAction.DISMISS -> {
                if(!state.sharing&&!state.control&&!state.listening&&!state.working&&!state.speaking){
                    dismissed=true;showInApp=false
                }
                fold();draw()
            }
            DockAction.INPUT -> {
                if(state.listening||state.speaking){silence();state=state.copy(status="")}
                lp.flags=lp.flags and LP.FLAG_NOT_FOCUSABLE.inv()
                draw()
                ui.input.requestFocus()
                ai.sol.next.canvas.orbit.SolImeFocusHelper.ensureDisplay0ImeReady(app, ui.input, forceShowIme = true)
                ui.input.postDelayed({ if(attached&&state.open&&ui.input.hasFocus())
                    ai.sol.next.canvas.orbit.SolImeFocusHelper.ensureDisplay0ImeReady(app, ui.input, forceShowIme = true) },70)
            }
            DockAction.SHARE -> if(state.sharing)endShare() else if(!state.working){
                silence();fold();draw();MobileScreenShare.request(app)
            }
            DockAction.VOICE -> if(state.listening) {
                silence();set(state.copy(status=""))
            } else listen()
            DockAction.READ -> if(state.speaking){silence();draw()}else {silence();speak(false)}
            DockAction.FREEFALL -> {
                if (state.control) { releaseControl(); return }
                if (state.working) { message("请先停止当前请求"); return }
                if (state.confirm && state.freefall) {
                    selectedApp=null
                    set(state.copy(confirm=false,freefall=false,status=""))
                    return
                }
                val service=SolOsAccessibilityService.instance
                if (service==null) { message("接管应用需要开启无障碍服务"); go(page="permissions"); return }
                val target=service.foregroundPackageOnDefaultDisplay().orEmpty()
                if (foreground || !ai.sol.next.freefall.FreefallBoundary.validTarget(target,app.packageName)) {
                    message("请在目标应用里打开悬浮窗，再点「接管应用」")
                    return
                }
                silence()
                selectedApp=target
                set(state.copy(confirm=true,freefall=true,status="",grid=false))
            }
            DockAction.CONTROL -> when {
                state.control -> releaseControl()
                state.working -> message("请先停止当前请求")
                SolOsAccessibilityService.instance==null -> {message("接管主屏需要无障碍服务");go(page="permissions")}
                else -> {silence();selectedApp=null;set(state.copy(confirm=!state.confirm,freefall=false,status="",grid=false))}
            }
            DockAction.STOP -> when {
                state.control -> releaseControl()
                state.sharing -> endShare()
                else -> {silence();set(state.copy(status=""))}
            }
            DockAction.SCREENS -> set(state.copy(grid=!state.grid,confirm=false))
            DockAction.TASK -> go(true)
            DockAction.CHAT -> go()
            DockAction.SEND -> send(false)
        }
    }
    private fun send(spoken:Boolean){
        if(spoken && (!sharingVoice || !state.allowsSpokenQuestion()))return
        val text=ui.input.text.toString().trim()
        if(text.isEmpty()||state.listening)return
        if(!spoken)silence()
        if(state.control){
            if(control.steer(text))ui.input.text.clear() else message("当前操作已变化，请核对后再补充")
            return
        }
        if(state.working)return
        val operate=state.confirm
        val freefallTarget=if (operate && state.freefall) selectedApp else null
        if (operate && state.freefall && (freefallTarget==null ||
                SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()!=freefallTarget)) {
            selectedApp=null
            set(state.copy(confirm=false,freefall=false,status="目标应用已变化，请重新点「接管应用」"))
            return
        }
        if(!operate&&!state.sharing){
            // A draft never executes an action by itself.
            go(draft=text);return
        }
        if(operate){
            if(foreground){set(state.copy(confirm=false,status="请先切到要操作的应用，再展开悬浮窗接管主屏"));return}
            if(state.sharing)endShare() else MobileScreenShare.stop() // includes a pending system picker
        }
        val sid=MobileScreenShare.sessionId
        if(!operate&&sid==0L){endShare();return}
        val ticket=++generation
        hideIme()
        ui.input.text.clear()
        selectedApp=null
        state=state.copy(working=true,control=operate,freefall=freefallTarget!=null,confirm=false,grid=false,answer="",marked=null,
            open=false,status=if(operate)"正在接管" else "正在查看共享画面…")
        hiddenForFrame=!operate
        draw()
        if(!attached || ticket!=generation || lock || !valid())return
        job=work.launch {
            var answer=""
            var restore=false
            try {
                if(operate){
                    delay(205)
                    if(!valid()||foreground||lock) { restore=true;answer="主屏已变化，请重新确认" }
                    else answer=control.execute(text,freefallTarget)
                } else {
                    // Wait for the window and keyboard to leave the composed frame.
                    delay(245)
                    val frame=MobileScreenShare.jpeg()
                    if(!valid() || ticket!=generation || sid!=MobileScreenShare.sessionId)return@launch
                    hiddenForFrame=false;draw()
                    if(frame==null) {restore=true;answer="共享的画面暂不可用，请检查所选应用或受保护的页面。"}
                    else answer=chat.ask(sid,text,frame)
                }
            } catch(e:CancellationException){throw e}
              catch(_:Exception){answer="未取得回答，请检查模型配置和连接。";restore=!operate}
            finally {
                if(ticket==generation && valid()){
                    hiddenForFrame=false
                    val ok=operate||sid==MobileScreenShare.sessionId
                    if(restore && ui.input.text.isNullOrBlank())ui.input.setText(text)
                    if (operate) silence()
                    set(state.copy(open=true,control=false,freefall=false,working=false,status="",answer=if(ok)answer else "",
                        marked=if(!operate&&ok&&!restore)chat.annotated else null))
                    if(ok && spoken && sharingVoice && !restore && answer.isNotBlank())speak(true)
                }
            }
        }
    }
}
