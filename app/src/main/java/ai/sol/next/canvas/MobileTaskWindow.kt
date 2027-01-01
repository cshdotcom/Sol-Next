// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.superapp.managedVoice
import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.mobileGuidanceRejection
import ai.sol.next.bg.matchesTarget
import ai.sol.next.canvas.orbit.SolImeFocusHelper
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import android.animation.ValueAnimator
import android.app.AppOpsManager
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

internal class DockReturn(val tasks:Boolean, val screen:DockScreen?, val draft:String, val page:String="") {
    private var accepted = false
    fun acceptDraft(enqueue: (String) -> Boolean): Boolean {
        if (draft.isEmpty() || accepted) return true
        accepted = enqueue(draft)
        return accepted
    }
    fun consumedDraft(next:DockReturn?, originalRevision:Long, revision:Long, text:String) =
        accepted && next == null && draft.isNotEmpty() && originalRevision == revision && text.trim() == draft
}

internal fun DockState.allowsSpokenQuestion() =
    sharing && !confirm && !control && !working && !voiceActive

// The overlay folds temporarily while obtaining the shared frame. Only a live
// spoken question can keep the reply window open, never dictation or typed work.
internal fun DockState.awaitingSpokenReply(question: Job?): Boolean =
    sharing && listening && working && !confirm && !control && question?.isActive == true

/** Android may fold the panel while asking permission. Keep the original intent,
 * especially dictation from a takeover confirmation that has since been folded. */
internal class DockVoiceRequest(
    val mode:DockVoiceMode,
    private val generation:Int,
    private val revision:Long,
    private val shareId:Long,
    private val settingsVersion:Long,
    private val profile:ProviderProfile? = null,
) {
    fun current(state:DockState, epoch:Int, inputRevision:Long, sessionId:Long, version:Long,
                currentProfile:ProviderProfile? = null) =
        generation==epoch && revision==inputRevision && shareId==sessionId &&
            settingsVersion==version && sameVoiceRoute(profile, currentProfile) &&
            !state.voiceActive && (!state.working || state.control) &&
            when(mode) {
                DockVoiceMode.SHARE -> state.allowsSpokenQuestion() && sessionId!=0L
                DockVoiceMode.STEER -> state.control && !state.confirm
                DockVoiceMode.DICTATE -> true
            }
}

internal fun dockOwnsLogin(owner: Pair<String, Long>?, current: Pair<String, Long>?) =
    owner != null && owner.first.isNotBlank() && owner == current

internal fun canRestoreDockQuestion(revision: Long, current: Long, input: CharSequence?) =
    revision == current && input.isNullOrEmpty()

/** A foreground event may arrive after the explicit open that followed Android Settings. */
internal class DockVisibility {
    var foreground = false
        private set
    var enabled = false
        private set
    var showInApp = false
        private set

    fun update(inApp: Boolean, preference: Boolean) {
        if (!preference || (foreground && !inApp)) showInApp = false
        foreground = inApp
        enabled = preference
    }

    fun open(inApp: Boolean) {
        update(inApp, true)
        showInApp = true
    }

    fun hideInApp() { showInApp = false }

    // Regranting overlay permission from Settings need not change either app
    // foreground state or the persisted preference. Reattach only the shortcut.
    fun restoreBackgroundShortcut(inApp: Boolean, preference: Boolean, attached: Boolean, locked: Boolean): Boolean {
        if (inApp || !preference || attached || locked) return false
        update(inApp = false, preference = true)
        hideInApp()
        return true
    }

    fun visible(state: DockState) = enabled && (!foreground || showInApp || state.sharing || state.control || state.liveVoice.active)
}

// Subscribe only while the picker or an explicitly followed compact task is
// visible. No frame or task text is retained in the metadata observer.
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
    // The hosting activity can occupy only one split-screen pane. Ask the
    // overlay's own display context for both WindowManager and view resources.
    private val overlayContext:Context by lazy {
        if(Build.VERSION.SDK_INT<30)app else runCatching {
            val display=app.getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching app
            app.createDisplayContext(display).createWindowContext(LP.TYPE_APPLICATION_OVERLAY,null)
        }.getOrDefault(app)
    }
    private val windows by lazy { overlayContext.getSystemService(WindowManager::class.java) }
    private val keys=app.getSystemService(KeyguardManager::class.java)
    private val keyboard=app.getSystemService(InputMethodManager::class.java)
    private val voice=MobileDockVoice(app)
    private val skydive=DockSkydiveVoice(app)
    private var permissionTarget:DockScreen?=null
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
    private val visibility=DockVisibility()
    private val foreground get()=visibility.foreground
    private var pendingMicrophone:DockVoiceRequest?=null
    private var voicePreparation:Job?=null
    private var activeVoiceMode:DockVoiceMode?=null
    private var hiddenForFrame=false
    private var lock=false
    private var attached=false
    private val dock=DockPlacement()
    private var touchSlop=0
    private var settling:ValueAnimator?=null
    private fun cancelSnap() {
        val animator=settling
        settling=null
        animator?.cancel()
    }
    private val drafts=DockDrafts()
    private var foldedSource: java.lang.ref.WeakReference<kotlinx.coroutines.flow.StateFlow<*>>? = null
    private fun framesFor(screen: DockScreen): kotlinx.coroutines.flow.StateFlow<*>? {
        val pool = app.vscreenPool
        val slot = pool.snapshot.value.slots.firstOrNull(screen::owns) ?: return null
        return if (slot.isSecureProtected) null else pool.pipSource(slot)?.frames
    }
    private var restoringDraft=false
    private var appliedLayout:DockLayout?=null
    private var frameQueued=false
    private val moveFrame=Runnable {
        frameQueued=false
        if(attached && dock.dragging)place()
    }
    private fun endMotion() {
        cancelSnap()
        dock.cancel()
        if(frameQueued)ui.removeCallbacks(moveFrame)
        frameQueued=false
        appliedLayout=null
    }
    private var compactCommit=0L
    private var generation=0
    private var inputRevision=0L
    private var guidancePending=false
    private val owner=app.auth.account.value?.takeIf { it.uid.isNotBlank() }?.let{it.uid to it.loggedInAtMs}
    private val lp=LP(LP.WRAP_CONTENT,LP.WRAP_CONTENT,LP.TYPE_APPLICATION_OVERLAY,
        LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT).apply {
        gravity=Gravity.TOP or Gravity.LEFT
        if(Build.VERSION.SDK_INT>=30){
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setFitInsetsIgnoringVisibility(true)
        }
        title="codex go · 交互"
        @Suppress("DEPRECATION")
        softInputMode=LP.SOFT_INPUT_ADJUST_RESIZE
    }
    private val window=lazy {
        MobileFloatView(overlayContext,::action,{ go(true,it) },::drag){
            inputRevision++
            if (!restoringDraft) drafts.edited()
            if(!restoringDraft && attached && state.open && (lp.flags and LP.FLAG_SECURE)==0 && !hiddenForFrame) draw()
        }.apply {
            onMonitor=::monitor
            onNudge={dx,dy->
                if(attached && ownsSession() && !lock && dock.nudge(dx,dy)) {
                    this@MobileTaskWindow.draw()
                    true
                } else false
            }
            onAreaChanged={
                if(attached && dock.area!=availableArea(windows))this@MobileTaskWindow.draw()
            }
            addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v:View) = Unit
                override fun onViewDetachedFromWindow(v:View) {
                    if(!attached)return
                    // The system removed our only stop control (e.g. overlay permission revoked).
                    attached=false;endMotion();compactCommit++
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
    private fun valid()=dockOwnsLogin(owner, app.auth.account.value?.let{it.uid to it.loggedInAtMs})
    fun ownsSession() = ::work.isInitialized && work.isActive && valid()
    private fun activeLang() = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
    private fun message(text:String){
        val localized = ai.sol.next.i18n.SolLabels.show(text)
        if (localized.isNotBlank()) Toast.makeText(app, localized, Toast.LENGTH_SHORT).show()
    }

    suspend fun watch():Unit=supervisorScope {
        work=this
        if (!valid()) return@supervisorScope
        val ops=app.getSystemService(AppOpsManager::class.java)
        val permissionListener=AppOpsManager.OnOpChangedListener { _, changedPackage ->
            if (changedPackage == null || changedPackage == app.packageName) {
                launch(Dispatchers.Main.immediate) {
                    if (!ownsSession()) return@launch
                    if (!SolPermissionBootstrap.hasOverlayPermission(app)) {
                        detach()
                        reset()
                    } else if (visibility.restoreBackgroundShortcut(
                            inApp = app.session.appInForeground.value,
                            preference = app.settings.floatingCapsule.value,
                            attached = attached,
                            locked = lock || keys.isKeyguardLocked,
                        )) {
                        // draw() rechecks login, workspace and permission. Do not
                        // re-enable the setting or resume any cancelled activity.
                        if (state.open) fold()
                        draw()
                    }
                }
            }
        }
        val filter=IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(app,guard,filter,ContextCompat.RECEIVER_NOT_EXPORTED)
        app.registerComponentCallbacks(config)
        try {
            runCatching { ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName, permissionListener) }
            launch {
                combine(app.session.appInForeground,app.settings.floatingCapsule){fg,pref->fg to pref}
                    .distinctUntilChanged().collectLatest { (fg,pref)->
                        if(!fg && pref && !attached)delay(230)
                        if(!ownsSession() || fg!=app.session.appInForeground.value ||
                            pref!=app.settings.floatingCapsule.value) return@collectLatest
                        val disabled=!pref && visibility.enabled
                        visibility.update(fg,pref)
                        if(disabled || (attached && !SolPermissionBootstrap.hasOverlayPermission(app))) {
                            detach()
                            reset()
                            return@collectLatest
                        }
                        lock=keys.isKeyguardLocked
                        if(fg && !visibility.showInApp && !state.sharing && !state.control)fold()
                        draw()
                    }
            }
            launch {
                app.settings.appLanguage.drop(1).collect {
                    if (attached && ownsSession()) draw()
                }
            }
            launch {
                skydive.state.collect { voiceState ->
                    if(!ownsSession() || voiceState==state.liveVoice)return@collect
                    if(voiceState.active && (lock || !attached || !visibility.enabled || keys.isKeyguardLocked ||
                        !SolPermissionBootstrap.hasMicrophonePermission(app))) {
                        skydive.stop()
                        return@collect
                    }
                    // The voice service can allocate a display after connection. Only its
                    // exact lease may drive this preview, never the latest focused display.
                    val viewing=state.open && voiceState.active && voiceState.target!=null
                    state=state.copy(liveVoice=voiceState,grid=state.grid || viewing)
                    if(attached) {
                        voiceState.error?.takeIf { it.isNotBlank() }?.let(::message)
                        draw()
                    }
                }
            }
            launch {
                MobileScreenShare.active.collect { live ->
                    if(!valid())return@collect
                    if(live && (state.control || control.active.value || !app.settings.floatingCapsule.value ||
                        !SolPermissionBootstrap.hasOverlayPermission(app))) {
                        MobileScreenShare.stop()
                    } else if(live) {
                        if(!state.sharing) {
                            if(state.liveVoice.active)skydive.stop()
                            silence()
                        }
                        visibility.update(app.session.appInForeground.value,true)
                        set(state.copy(sharing=true,open=true,confirm=false,grid=false,status="",answer="",
                            marked=null,rawStatus=false,statusKind=DockStatusKind.NONE))
                    } else if(state.sharing) endShare()
                }
            }
            app.auth.account.first { !valid() }
            Unit
        } finally {
            coroutineContext.cancelChildren()
            runCatching { ops.stopWatchingMode(permissionListener) }
            detach();reset()
            skydive.close()
            runCatching{app.unregisterReceiver(guard)}
            app.unregisterComponentCallbacks(config)
        }
    }
    fun show(){
        if(!ownsSession() || !SolPermissionBootstrap.hasOverlayPermission(app))return
        lock=keys.isKeyguardLocked
        if(lock || !SolPermissionBootstrap.hasWorkspaceAccess(app))return
        app.settings.setFloatingCapsule(true)
        visibility.open(app.session.appInForeground.value)
        // A permission grant only reopens the selected destination. Never start the mic here.
        val destination=permissionTarget
        permissionTarget=null
        if(destination!=null) {
            val screens=dockScreens(app.vscreenPool.snapshot.value.slots)
            set(state.copy(open=true,grid=true,screens=screens,monitor=screens.firstOrNull(destination::sameTarget),tracked=null))
        } else set(state.copy(open=true))
    }
    private fun set(next:DockState){state=next;draw()}
    private fun reset(){
        permissionTarget=null
        skydive.stop()
        screenObserver.hide()
        generation++;job?.cancel();job=null
        control.stop()
        // MobileScreenShare also watches its own login. Never stop the next owner's projection.
        if(valid())MobileScreenShare.stop()
        chat.clear();silence()
        selectedApp=null
        returning.value=null
        state=DockState();visibility.hideInApp();hiddenForFrame=false
        foldedSource=null
        drafts.reset()
        if(window.isInitialized())ui.input.text?.clear()
    }
    private fun detach(){
        screenObserver.hide()
        if(!attached)return
        attached=false;endMotion();compactCommit++
        hideIme()
        runCatching{windows.removeViewImmediate(ui)}
        lp.flags=lp.flags or LP.FLAG_NOT_FOCUSABLE
    }
    private fun windowUnavailable(){
        if(state.liveVoice.active || skydive.state.value.active)skydive.stop()
        detach()
        if(state.control || state.sharing) reset()
        else if(state.voiceActive || state.speaking){
            silence()
            state=state.copy(status="")
        }
    }
    private fun draw(){
        if(lock || !ownsSession() || !visibility.visible(state)){
            screenObserver.hide()
            if(attached)windowUnavailable()
            return
        }
        if(!attached && (!SolPermissionBootstrap.hasOverlayPermission(app) ||
            !SolPermissionBootstrap.hasWorkspaceAccess(app) || keys.isKeyguardLocked)){
            windowUnavailable();return
        }
        if((state.showScreenPicker || state.tracked!=null) && !hiddenForFrame) {
            val screens = screenObserver.show(work,app.vscreenPool.snapshot) { next ->
                if(attached && !hiddenForFrame && (state.tracked!=null ||
                    state.showScreenPicker && (state.grid || state.screens.size != next.size)))draw()
            }
            if(state.screens != screens) state=state.copy(screens=screens)
        } else screenObserver.hide()
        val tracked=state.resolveFolded(foldedSource?.get(), ::framesFor)
        if(tracked==null)foldedSource=null
        if(state.tracked!=tracked) {
            state=state.copy(tracked=tracked)
            if(tracked==null && !state.showScreenPicker)screenObserver.hide()
        }
        val selected=if(hiddenForFrame) null else ui.live.resolveMonitor(state,app.vscreenPool)
        if(state.monitor!=selected) {
            if(selected?.guidance!=true)hideIme()
            state=state.copy(monitor=selected)
        }
        if(selected==null)ui.live.clear()
        drafts.switch(selected,state.screens) { ui.input.text.toString() }?.let { text ->
            hideIme()
            restoringDraft=true
            try {
                ui.input.setText(text)
                ui.input.setSelection(ui.input.length())
            } finally { restoringDraft=false }
        }
        ui.bind(state)
        ui.visibility=if(hiddenForFrame)View.INVISIBLE else View.VISIBLE
        // Never remove protection from a surface still showing the previous panel.
        // Only a committed, compact frame may be made visible to screen sharing.
        val frame=++compactCommit
        if(state.protectPanel(!ui.input.text.isNullOrEmpty()))lp.flags=lp.flags or LP.FLAG_SECURE
        if(!state.open && !hiddenForFrame && (lp.flags and LP.FLAG_SECURE)!=0) {
            if(!attached)lp.flags=lp.flags and LP.FLAG_SECURE.inv()
            else if(ui.isHardwareAccelerated) {
                ui.viewTreeObserver.registerFrameCommitCallback {
                    if(frame==compactCommit && attached && !state.open && !hiddenForFrame) {
                        lp.flags=lp.flags and LP.FLAG_SECURE.inv()
                        place()
                    }
                }
                ui.invalidate()
            }
        }
        // An IME key can arrive as ACTION_OUTSIDE. Keep typing in the focused panel.
        val watchOutside = state.open && (lp.flags and LP.FLAG_NOT_FOCUSABLE) != 0
        lp.flags=if(watchOutside)lp.flags or LP.FLAG_WATCH_OUTSIDE_TOUCH else lp.flags and LP.FLAG_WATCH_OUTSIDE_TOUCH.inv()
        val area=ui.availableArea(windows)
        ui.measureWithin(area)
        lp.width=ui.measuredWidth
        lp.height=ui.measuredHeight
        cancelSnap()
        dock.layout(area,lp.width,lp.height,state.open,ui.fullHeight)
        place()
        // Start borrowing frames only after the secure window attributes are installed.
        if(selected!=null && attached)ui.live.watch(work,app.vscreenPool,selected) {
            attached && !lock && !hiddenForFrame && (lp.flags and LP.FLAG_SECURE)!=0 &&
                ownsSession() && state.monitor?.sameTarget(selected)==true
        }
    }
    private fun place(x:Int=dock.x){
        lp.x=x
        lp.y=dock.y
        val request=DockLayout(lp.x,lp.y,lp.width,lp.height,lp.flags)
        if(attached && appliedLayout==request)return
        runCatching {
            if(attached)windows.updateViewLayout(ui,lp)
            else { windows.addView(ui,lp);attached=true }
            appliedLayout=request
        }.onFailure { windowUnavailable() }
    }
    private fun snap() {
        val from=dock.x
        val to=dock.snappedX
        if(from==to || !ValueAnimator.areAnimatorsEnabled() || state.needsStop) {
            draw()
            return
        }
        val animator=ValueAnimator.ofInt(from,to)
        settling=animator
        animator.duration=155L
        animator.interpolator=android.view.animation.DecelerateInterpolator()
        animator.addUpdateListener { frame ->
            if(attached && settling===frame)place(frame.animatedValue as Int)
        }
        animator.addListener(object:android.animation.AnimatorListenerAdapter(){
            override fun onAnimationEnd(animation:android.animation.Animator) {
                if(settling!==animation)return
                settling=null
                if(attached)draw()
            }
        })
        animator.start()
    }

    private fun drag(view:View,event:MotionEvent):Boolean {
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN -> {
                touchSlop=ViewConfiguration.get(view.context).scaledTouchSlop
                cancelSnap()
                dock.begin(event.rawX,event.rawY,lp.x)
            }
            MotionEvent.ACTION_MOVE -> if(dock.move(event.rawX,event.rawY,touchSlop) && !frameQueued){
                frameQueued=true
                ui.postOnAnimation(moveFrame)
            }
            MotionEvent.ACTION_UP -> {
                // Some short swipes have no intermediate MOVE before the finger lifts.
                dock.move(event.rawX,event.rawY,touchSlop)
                when(dock.release()){
                    DockPlacement.Release.CLICK -> if(attached && view.isShown)view.performClick()
                    DockPlacement.Release.SNAP -> snap()
                    DockPlacement.Release.IGNORE -> Unit
                }
            }
            MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL -> {
                if(dock.cancel() || dock.x!=dock.snappedX)draw()
            }
        }
        return true
    }

    private fun hideIme(){
        if(!window.isInitialized())return
        SolImeFocusHelper.cancelPendingIme(ui.input)
        if((lp.flags and LP.FLAG_NOT_FOCUSABLE)==0){
            runCatching{ keyboard.hideSoftInputFromWindow(ui.input.windowToken,0) }
            ui.input.clearFocus()
            lp.flags=lp.flags or LP.FLAG_NOT_FOCUSABLE
        }
    }
    private fun fold(){
        hideIme()
        selectedApp=null
        val tracked=state.currentMonitor()?.takeIf { it.active && !state.needsStop }
        foldedSource=tracked?.let(::framesFor)?.let { java.lang.ref.WeakReference(it) }
        state=state.copy(open=false,confirm=false,grid=false,freefall=state.freefall && state.control,
            monitor=null,tracked=tracked)
        if(foreground&&!state.sharing&&!state.control&&!state.voiceActive&&!state.working)visibility.hideInApp()
    }
    private fun silence(){
        pendingMicrophone=null
        activeVoiceMode=null
        voicePreparation?.cancel()
        voicePreparation=null
        conversation?.close()
        conversation=null
        if(spokenJob!=null) {
            spokenJob?.cancel()
            spokenJob=null
            hiddenForFrame=false
            state=state.copy(working=state.control)
        }
        speechTimer?.cancel();voice.close()
        state=state.copy(listening=false,preparingVoice=false,speaking=false)
    }
    private fun endShare(){
        if(!state.control){generation++;job?.cancel();job=null}
        silence();chat.clear();MobileScreenShare.stop()
        hiddenForFrame=false
        set(state.copy(sharing=false,answer="",marked=null,working=state.control,status="",confirm=false,
            rawStatus=false,statusKind=DockStatusKind.NONE))
    }
    private fun restoreQuestion(text:String,revision:Long) {
        if(canRestoreDockQuestion(revision,inputRevision,ui.input.text)){
            ui.input.setText(text)
            ui.input.setSelection(ui.input.length())
        }
    }
    private fun go(tasks:Boolean=false,screen:DockScreen?=null,page:String="",draft:String="",
                   microphone:DockVoiceRequest?=null){
        if(state.control || !attached || lock || !ownsSession())return
        if(screen!=null && app.vscreenPool.snapshot.value.slots.none(screen::owns)){
            set(state.copy(status="虚拟屏已更换，请重新选择"));return
        }
        val handoff=DockReturn(tasks,screen,draft,page)
        val revision=inputRevision
        if(!returning.compareAndSet(null,handoff)) {
            message("正在返回原会话，请稍候")
            return
        }
        silence()
        pendingMicrophone=microphone
        fold();visibility.hideInApp()
        if(!app.session.appInForeground.value)runCatching{
            app.startActivity(Intent(app,SolCanvasActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure {
            pendingMicrophone=null
            returning.compareAndSet(handoff,null);message("请先打开 codex go");draw();return
        }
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
    private fun speak(){
        if(state.answer.isBlank())return
        voice.close();set(state.copy(speaking=true,listening=false))
        if(!attached || !state.speaking)return
        val epoch=generation
        val local=voice.localOnly
        voice.speak(state.answer,completed={ok->
            if(valid()&&epoch==generation&&state.speaking){
                val status=when{
                    ok -> ""
                    local!=voice.localOnly -> MobileDockVoice.SETTINGS_CHANGED
                    else -> MobileDockVoice.DOWNLOAD_TTS
                }
                set(state.copy(speaking=false,status=status,rawStatus=false,statusKind=if(ok)DockStatusKind.NONE else DockStatusKind.ERROR))
                if(!ok && (state.control || state.confirm))message(status)
            }
        })
    }
    private val voiceChoice by lazy { app.getSharedPreferences("mobile_voice",Context.MODE_PRIVATE) }
    private val voiceKey by lazy { "phone_asr_v2_"+ai.sol.next.settings.SolSettingsStore.modelReviewId(owner?.first.orEmpty()) }
    private fun startConversation(phoneApproved:Boolean, relay:SponsoredSpeech?) {
        val controlling=state.control
        val epoch=generation
        val sid=MobileScreenShare.sessionId
        if (controlling && !control.active.value || !controlling && sid==0L) {
            voiceUnavailable("当前任务已变化，请重试")
            return
        }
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
            onInfo={ if (available()) {
                set(state.copy(status=it,rawStatus=false,statusKind=if(it==MobileDockVoice.DOWNLOAD_TTS)DockStatusKind.ERROR else DockStatusKind.NONE))
                if (controlling && it==MobileDockVoice.DOWNLOAD_TTS) message(it)
            } },
            onPartial={ partial -> if (available()) {
                set(state.copy(status=partial.take(100),rawStatus=true,statusKind=DockStatusKind.NONE))
            } },
            onText=turn@{ text ->
                if (!available()) return@turn
                // Handle explicit exit requests locally before taking any frame or steering.
                when (MobileVoiceRules.dockExit(text)) {
                    DockVoiceExit.SHARE -> {
                        if (!controlling) endShare() else message("未在共享屏幕，说「接回控制」可停止接管")
                        return@turn
                    }
                    DockVoiceExit.CONTROL -> {
                        if (controlling) releaseControl() else message("未在接管主屏，说「停止共享」可结束共享")
                        return@turn
                    }
                    null -> Unit
                }
                val intent=MobileVoiceRules.parse(text, activeLang())
                if (intent==MobileUtterance.END) {
                    silence()
                    set(state.copy(status=if(controlling)"" else "已结束语音，仍在共享",rawStatus=false,statusKind=DockStatusKind.PAUSED))
                    return@turn
                }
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
                    silence();set(state.copy(status="已结束语音，仍在共享",rawStatus=false,statusKind=DockStatusKind.PAUSED));return@turn
                }
                // Only an already-authorized projection can answer. No primary-screen
                // action is ever authorized by a transcript or by an assistant answer.
                val revision=inputRevision
                fun failed(reason:String) {
                    conversation?.close()
                    conversation=null
                    restoreQuestion(text,revision)
                    set(state.copy(open=true,listening=false,status="提问未完成，可编辑后重试",rawStatus=false,statusKind=DockStatusKind.ERROR,answer=reason,marked=null))
                }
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
                        val reply=if(jpeg==null) ShareVision.Reply(false,"共享画面不可用，请查看所选应用")
                            else chat.ask(sid,text,jpeg)
                        ensureActive()
                        if (!available()) return@launch
                        if (!reply.ok) return@launch failed(reply.text)
                        set(state.copy(open=true,answer=reply.text,marked=chat.annotated,
                            status="继续提问，或说「停止共享」"))
                        conversation?.speak(reply.text)
                    } catch(e:CancellationException){ throw e }
                      catch(_:Exception){ if (available()) failed("未取得回答，请检查模型和网络") }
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
                if (attached && valid()) {
                    set(state.copy(listening=false,status=reason,rawStatus=false,statusKind=DockStatusKind.NONE))
                    if (controlling && reason.isNotBlank()) message(reason)
                }
            },sponsored=relay,
            awaitingReply = { state.awaitingSpokenReply(spokenJob) && available() })
        conversation=live
        set(state.copy(listening=true,speaking=false,rawStatus=false,statusKind=DockStatusKind.NONE,status=if(controlling)
            "正在听补充指令，说「停止」接回" else "说完即发送问题与当前画面，点波形结束"))
        if (available()) live.start() else silence()
    }

    private fun DockVoiceRequest.current() = ownsSession() && !lock && !keys.isKeyguardLocked &&
        app.settings.floatingCapsule.value && SolPermissionBootstrap.hasOverlayPermission(app) &&
        current(state,generation,inputRevision,MobileScreenShare.sessionId,app.realtimeVoicePrefs.configVersion.value,
            app.ccSwitch.explicitModuleProfile("voice"))

    fun onMicrophoneResult(granted:Boolean) {
        val request=pendingMicrophone ?: return
        pendingMicrophone=null
        if(!granted || !request.current() || !SolPermissionBootstrap.hasMicrophonePermission(app))return
        show()
        if(attached && state.open)listen(request)
    }

    private fun voiceUnavailable(reason:String) {
        set(state.copy(preparingVoice=false,status=reason))
        if(state.confirm || state.control || !state.open)message(reason)
    }

    private fun listen(request:DockVoiceRequest=DockVoiceRequest(
        state.voiceMode(ui.input.text),generation,inputRevision,MobileScreenShare.sessionId,
        app.realtimeVoicePrefs.configVersion.value,app.ccSwitch.explicitModuleProfile("voice")
    )){
        if(!attached || !request.current())return
        if(MobileLiveTalk.busy() || activeMic!=null) {message("请先结束另一段语音");return}
        if(!SolPermissionBootstrap.hasMicrophonePermission(app)){
            if(state.control)message("请先打字补充指令，接回主屏后可开启麦克风")
            else go(page="microphone",microphone=request)
            return
        }
        hideIme()
        silence()
        val config=app.realtimeVoicePrefs.state.value
        val profile=app.ccSwitch.explicitModuleProfile("voice")
        if(app.managedVoice("transcription") != null || !offerSponsoredSpeech(config,app.ccSwitch.state.value,profile)) {
            beginVoice(request,null)
            return
        }
        set(state.copy(preparingVoice=true,status="正在连接语音…"))
        if(!attached || !state.preparingVoice)return
        val prepare=work.launch(start=CoroutineStart.LAZY) {
            val relay=SponsoredSpeech(app)
            val ready=relay.available()
            val offlineFallback = if (!ready) {
                withContext(Dispatchers.IO) {
                    val freeCloudEnabled = !voice.localOnly &&
                        app.realtimeVoicePrefs.state.value.useBuiltInFreeCloudVoice &&
                        !ai.sol.next.voice.SolFreeCloudVoice.isAsrCoolingDown()
                    freeCloudEnabled ||
                        ai.sol.next.voice.SolSenseVoiceModelManager.isReady(app) ||
                        ai.sol.next.assist.SpokenRecognizer(app).localAvailable()
                }
            } else false
            ensureActive()
            if(voicePreparation!==coroutineContext[Job])return@launch
            voicePreparation=null
            state=state.copy(preparingVoice=false)
            when {
                !request.current() ||
                    !offerSponsoredSpeech(app.realtimeVoicePrefs.state.value,app.ccSwitch.state.value,profile) ->
                    voiceUnavailable(MobileDockVoice.SETTINGS_CHANGED)
                !ready && !offlineFallback && !(!voice.localOnly && voiceChoice.getBoolean(voiceKey,false)) ->
                    voiceUnavailable(MobileDockVoice.DOWNLOAD_ASR)
                MobileLiveTalk.busy() || activeMic!=null -> voiceUnavailable("请先结束另一段语音")
                else -> beginVoice(request,if (ready) relay else null)
            }
        }
        voicePreparation=prepare
        prepare.start()
    }

    private fun beginVoice(request:DockVoiceRequest,relay:SponsoredSpeech?) {
        if(!attached || !request.current())return
        activeVoiceMode=request.mode
        val phoneApproved=!voice.localOnly && voiceChoice.getBoolean(voiceKey,false)
        if(request.mode!=DockVoiceMode.DICTATE) {
            startConversation(phoneApproved,relay)
            return
        }
        // Dictation only edits the draft. It cannot submit or steer, even after permission UI.
        val initial=ui.input.text.toString()
        val revision=inputRevision
        set(state.copy(listening=true,speaking=false,rawStatus=false,statusKind=DockStatusKind.NONE,status="正在听写 · 确认后发送"))
        if(!attached || !state.listening)return
        speechTimer?.cancel()
        speechTimer=work.launch {
            delay(43_000)
            if(state.listening){
                silence();set(state.copy(open=true,status="已结束录音。可以再次点麦克风。",rawStatus=false,statusKind=DockStatusKind.PAUSED))
            }
        }
        val epoch=generation
        voice.start(voice.recognitionRoute(),phoneApproved,relay,onPartial={partial->
            if(valid() && epoch==generation && state.listening && !state.confirm && revision==inputRevision)
                set(state.copy(status=partial.take(100),rawStatus=true,statusKind=DockStatusKind.NONE))
        },onResult={text,code->
            if(valid() && epoch==generation && state.listening){
                speechTimer?.cancel()
                activeVoiceMode=null
                val accepted=!text.isNullOrBlank() && revision==inputRevision
                val error=when(code){
                    MobileDockVoice.ERROR_LOCAL,MobileDockVoice.ERROR_MODEL,
                    android.speech.SpeechRecognizer.ERROR_NETWORK,
                    android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> MobileDockVoice.DOWNLOAD_ASR
                    MobileDockVoice.ERROR_SETTINGS -> MobileDockVoice.SETTINGS_CHANGED
                    MobileDockVoice.ERROR_BACKGROUND -> "系统限制了后台录音。请返回 codex go 再试。"
                    android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "系统未允许录音，请检查麦克风权限。"
                    else -> "没有获得语音，请再说一次或打字。"
                }
                set(state.copy(listening=false,open=true,status=if(accepted)"" else error,rawStatus=false,statusKind=if(accepted)DockStatusKind.NONE else DockStatusKind.ERROR))
                if(!accepted && (state.control || state.confirm))message(error)
                if(accepted && attached && valid() && epoch==generation && !lock){
                    ui.input.setText(initial+text.orEmpty().trim())
                    ui.input.setSelection(ui.input.length())
                }
            }
        })
    }
    private fun releaseControl(){
        silence()
        if(control.active.value)control.stop()
        else if(state.control){
            generation++;job?.cancel();job=null
            set(state.copy(open=true,working=false,control=false,freefall=false,answer=ai.sol.next.i18n.SolLabels.show("已停止接管"),status="",rawStatus=false,statusKind=DockStatusKind.PAUSED))
        }
    }
    private fun monitor(action:DockMonitorAction,target:DockScreen) {
        if(!ownsSession() || lock || !attached || hiddenForFrame || keys.isKeyguardLocked ||
            !SolPermissionBootstrap.hasOverlayPermission(app) || !state.grid ||
            !state.showScreenPicker || state.sharing || state.working)return
        if(action!=DockMonitorAction.WATCH && ui.live.resolveMonitor(state,app.vscreenPool)?.sameTarget(target)!=true)return
        if(state.liveVoice.active && action!=DockMonitorAction.STOP && action!=DockMonitorAction.TAKE)return
        if(action==DockMonitorAction.BACK) {
            hideIme()
            set(state.copy(monitor=null))
            return
        }
        val pool=app.vscreenPool
        val slot=pool.snapshot.value.slots.firstOrNull(target::matches)
        val now=slot?.let { dockScreens(listOf(it)).singleOrNull() }
        if(slot==null || now==null || !target.sameTarget(now) || target.active!=now.active) {
            message("任务已变化，请重新确认")
            draw()
            return
        }
        when(action) {
            DockMonitorAction.WATCH -> {
                if(state.monitor!=null || state.voiceActive || state.speaking)return
                hideIme()
                set(state.copy(monitor=now))
            }
            DockMonitorAction.STOP -> {
                if(!now.active)return
                if(state.liveVoice.active)skydive.stop()
                if(!pool.stopSlotTask(slot.id,slot).first)message("任务已变化，请重新确认")
                // Keep this monitor open. The observer publishes the actual terminal state.
            }
            DockMonitorAction.TAKE -> {
                if(!now.active || now.manual)return
                if(state.liveVoice.active)skydive.stop()
                if(!pool.setHumanTakeover(slot.id,true,slot).first) {
                    message("任务已变化，请重新确认")
                    return
                }
                val manual=pool.snapshot.value.slots.firstOrNull { it.id==slot.id }?.let(now::afterTakeover)
                if(manual!=null)go(tasks=true,screen=manual)
                else { message("虚拟屏已更换，请重新选择");draw() }
            }
            DockMonitorAction.GUIDE -> {
                if(guidancePending || state.voiceActive || !now.guidance || !target.guidance)return
                val text=ui.input.text.toString().trim()
                slot.mobileGuidanceRejection(text)?.let { message(it);return }
                val revision=inputRevision
                val sent=drafts.version
                guidancePending=true
                work.launch {
                    try {
                        val key=withContext(Dispatchers.IO) { pool.controlKey(slot.id) }
                        if(!attached || lock || !ownsSession() || inputRevision!=revision ||
                            state.currentMonitor()?.sameTarget(target)!=true || state.voiceActive)return@launch
                        val ok=key!=null && withContext(Dispatchers.IO) {
                            val current=pool.snapshot.value.slots.firstOrNull(target::matches)
                            current?.matchesTarget(slot)==true && valid() && pool.controlSteer(slot.id,key,text,slot)
                        }
                        if(!ownsSession() || lock)return@launch
                        if(ok && drafts.delivered(sent))ui.input.text.clear()
                        if(attached)message(if(ok)"已发送补充指令" else "当前操作已变化，指令未发送")
                    } catch(e:CancellationException){throw e}
                      catch(_:Exception){if(ownsSession() && attached)message("当前操作已变化，指令未发送")}
                    finally { guidancePending=false }
                }
            }
            DockMonitorAction.BACK -> Unit
        }
    }

    private fun startSkydive(){
        if(!state.canStartSkydive || skydive.state.value.active || keys.isKeyguardLocked)return
        val selected=state.monitor
        if(selected!=null) {
            val latest=dockScreens(app.vscreenPool.snapshot.value.slots).firstOrNull(selected::sameTarget)
            if(latest==null || latest.active!=selected.active || latest.manual || latest.waiting || latest.shielded) {
                message("任务已变化，请重新确认")
                return
            }
        }
        if(!SolPermissionBootstrap.hasMicrophonePermission(app)){
            go(page="microphone")
            if(returning.value?.page=="microphone")permissionTarget=selected
            return
        }
        permissionTarget=null
        hideIme()
        silence()
        if(MobileLiveTalk.busy() || activeMic!=null) {
            message("请先结束另一段语音")
            return
        }
        val before=skydive.state.value
        if(!skydive.start(selected)) {
            // Identical rejections are conflated by StateFlow. Still acknowledge every tap.
            val rejected=skydive.state.value
            if(rejected==before || rejected.error.isNullOrBlank())message(rejected.error ?: "语音暂不可用")
        }
    }

    private fun action(a:DockAction){
        if(!ownsSession() || lock || !attached)return
        if(!SolPermissionBootstrap.hasOverlayPermission(app)) { detach();reset();return }
        pendingMicrophone=null
        if(state.control && (a==DockAction.STOP || a==DockAction.CONTROL)){
            releaseControl();return
        }
        when(a){
            DockAction.SKYDIVE -> startSkydive()
            DockAction.MUTE -> if(state.liveVoice.active)skydive.mute(!state.liveVoice.muted)
            DockAction.HANGUP -> skydive.stop()
            DockAction.OPEN -> {
                val tracked=state.currentTracked() ?: state.liveVoice.target?.takeIf { state.liveVoice.active }
                set(state.copy(open=true,monitor=tracked,grid=tracked!=null,tracked=null))
            }
            DockAction.FOLD -> {fold();draw()}
            DockAction.DISMISS -> {
                if(state.needsStop || state.confirm)return
                visibility.update(foreground,false)
                app.settings.setFloatingCapsule(false)
                detach();reset()
            }
            DockAction.INPUT -> {
                if(!state.open || state.liveVoice.active || state.grid && state.monitor?.guidance!=true)return
                if(ui.input.hasFocus() && ui.input.hasWindowFocus() && keyboard.isActive(ui.input) &&
                    SolImeFocusHelper.isImeVisible(ui.input) && !state.voiceActive && !state.speaking)return
                if(state.voiceActive||state.speaking){silence();state=state.copy(status="")}
                lp.flags=lp.flags and LP.FLAG_NOT_FOCUSABLE.inv()
                draw()
                if(attached && state.open && ui.input.requestFocus()) {
                    // The helper owns delayed retries and hideIme cancels all of them.
                    SolImeFocusHelper.ensureDisplay0ImeReady(app, ui.input, forceShowIme = true)
                }
            }
            DockAction.SHARE -> if(state.sharing)endShare() else if(!state.working){
                silence();fold();draw();MobileScreenShare.request(app)
            }
            DockAction.VOICE -> if(state.listening && activeVoiceMode == DockVoiceMode.DICTATE) {
                set(state.copy(status="正在识别语音…"))
                voice.stop()
            } else if(state.voiceActive) {
                silence();set(state.copy(status=""))
            } else listen()
            DockAction.READ -> if(state.speaking){silence();draw()}else {silence();speak()}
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
                state.liveVoice.active -> skydive.stop()
                state.monitor?.active==true && !state.needsStop ->
                    state.monitor?.let { monitor(DockMonitorAction.STOP,it) }
                state.tracked!=null && !state.needsStop -> {
                    val target=state.currentTracked() ?: return
                    val pool=app.vscreenPool
                    val slot=pool.snapshot.value.slots.firstOrNull(target::matches)
                    if(slot==null || !target.canStop(slot) || !pool.stopSlotTask(target.key,slot).first)
                        message("任务已变化，请重新确认")
                }
                state.control -> releaseControl()
                state.sharing -> endShare()
                else -> {silence();set(state.copy(status=""))}
            }
            DockAction.SCREENS -> {
                hideIme()
                set(state.copy(grid=!state.grid,confirm=false))
            }
            DockAction.TASK -> go(true)
            DockAction.CHAT -> go()
            DockAction.SEND -> send()
        }
    }
    private fun send(){
        if(state.grid)return
        val text=ui.input.text.toString().trim()
        if(text.isEmpty()||state.voiceActive)return
        silence()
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
        val revision=inputRevision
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
                    else {
                        val reply=chat.ask(sid,text,frame)
                        answer=reply.text
                        restore=!reply.ok
                    }
                }
            } catch(e:CancellationException){throw e}
              catch(_:Exception){answer="未取得回答，请检查模型配置和连接。";restore=!operate}
            finally {
                if(ticket==generation && valid()){
                    hiddenForFrame=false
                    val ok=operate||sid==MobileScreenShare.sessionId
                    if(ok && restore)restoreQuestion(text,revision)
                    if (operate) silence()
                    set(state.copy(open=true,control=false,freefall=false,working=false,
                        status=if(ok && restore && !operate)"提问未完成，可编辑后重试" else "",rawStatus=false,
                        statusKind=if(ok && restore)DockStatusKind.ERROR else DockStatusKind.NONE,
                        answer=if(ok)answer else "",
                        marked=if(!operate&&ok&&!restore)chat.annotated else null))
                }
            }
        }
    }
}
