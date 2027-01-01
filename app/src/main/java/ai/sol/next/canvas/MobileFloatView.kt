// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
/*
 * Freefall overlay port, MIT, Copyright (c) 2026 Freefall contributors.
 * https://github.com/walidboulanouar/freefall/tree/30085234f8fe4fee8a42e2bc31a25843f294ed7a
 * app/Sources/FreefallClient/UI/{Theme,BuddyViews,BuddyModel,Flight,Overlay}.swift
 * and app/Sources/FreefallApp/PopoverView.swift. Android touch and consent remain local.
 */
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.overviewStatus
import ai.sol.next.i18n.SolLabels
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import kotlin.math.*

/** The external control surface never holds task text, screenshots or full pool snapshots. */
internal data class DockScreen(val key:String, val display:Int, val generation:Long, val number:Int, val status:String,
    val revision:Long=0L, val manual:Boolean=false, val active:Boolean=false,
    val guidance:Boolean=false, val shielded:Boolean=false, val waiting:Boolean=false) {
    fun matches(s:SlotView) = s.backendMode=="shell_vd" && s.id==key && display>0 &&
        s.displayId==display && s.previewEpoch==generation
}
internal fun dockScreens(slots:List<SlotView>) = slots.asSequence()
    .filter { it.backendMode=="shell_vd" && it.displayId>0 }.distinctBy { it.displayId }
    .take(4).map { DockScreen(it.id,it.displayId,it.previewEpoch,it.index,it.overviewStatus(),
        it.controlEpoch, it.humanTakeover, it.taskActive && (it.status=="running" || it.humanTakeover),
        it.acceptsGuidance && it.taskActive && it.status=="running" && !it.humanTakeover &&
            !it.waitingForConfirmation && !it.isSecureProtected,
        it.isSecureProtected,it.waitingForConfirmation) }.toList()

internal enum class DockStatusKind { NONE, PAUSED, ERROR }

internal data class DockState(
    val open:Boolean=false, val sharing:Boolean=false, val listening:Boolean=false,
    val working:Boolean=false, val control:Boolean=false, val confirm:Boolean=false,
    val speaking:Boolean=false, val status:String="", val answer:String="",
    val preparingVoice:Boolean=false, val marked:Bitmap?=null,
    val screens:List<DockScreen> = emptyList(), val grid:Boolean=false,
    val freefall:Boolean=false,
    val statusKind:DockStatusKind=DockStatusKind.NONE,
    val rawStatus:Boolean=false,
    val monitor:DockScreen?=null,
    val tracked:DockScreen?=null,
    val liveVoice:DockSkydiveState=DockSkydiveState(),
) {
    val voiceActive get()=listening || preparingVoice || liveVoice.active
    val canStartSkydive get()=open && !confirm && !control && !working && !sharing && !voiceActive &&
        !speaking && (!grid || monitor?.let { !it.manual && !it.waiting && !it.shielded }==true)
    val compactLabel get()=when {
        liveVoice.active -> SolLabels.show(when {
            liveVoice.muted -> "已静音"
            liveVoice.speaking -> "正在说话"
            liveVoice.listening -> "正在听"
            else -> "实时语音"
        })
        control -> SolLabels.show("接回控制")
        preparingVoice -> SolLabels.show("连接中")
        listening -> SolLabels.show("正在听")
        speaking -> SolLabels.show("朗读中")
        working -> SolLabels.show("思考中")
        sharing -> SolLabels.show("共享中")
        tracked!=null -> "${tracked.number} · ${SolLabels.show(tracked.status)}"
        answer.isNotBlank() -> SolLabels.show("查看回复")
        else -> ""
    }
}

internal enum class DockAction { OPEN,FOLD,DISMISS,INPUT,VOICE,STOP,SEND,SHARE,CONTROL,SCREENS,CHAT,READ,TASK,FREEFALL,SKYDIVE,MUTE,HANGUP }
internal enum class DockPhase { IDLE, LISTENING, THINKING, WORKING, WAITING, PAUSED, ERROR, DONE }
internal enum class DockVoiceMode { DICTATE, SHARE, STEER }

internal fun DockState.voiceMode(draft:CharSequence?) = when {
    confirm || !draft.isNullOrBlank() -> DockVoiceMode.DICTATE
    control -> DockVoiceMode.STEER
    allowsSpokenQuestion() -> DockVoiceMode.SHARE
    else -> DockVoiceMode.DICTATE
}

internal fun DockState.micLabel(draft:CharSequence?) = when {
    preparingVoice -> SolLabels.show("取消连接")
    listening -> SolLabels.show("结束语音")
    voiceMode(draft) == DockVoiceMode.DICTATE -> SolLabels.show("听写")
    else -> SolLabels.show("实时语音")
}

internal val DockState.phase:DockPhase get() = when {
    liveVoice.active && liveVoice.muted -> DockPhase.PAUSED
    liveVoice.active && liveVoice.listening -> DockPhase.LISTENING
    liveVoice.active -> DockPhase.WORKING
    listening -> DockPhase.LISTENING
    monitor?.waiting==true -> DockPhase.WAITING
    monitor?.active==true -> DockPhase.WORKING
    control -> DockPhase.WORKING
    confirm || preparingVoice -> DockPhase.WAITING
    working -> DockPhase.THINKING
    speaking -> DockPhase.WORKING
    statusKind == DockStatusKind.PAUSED -> DockPhase.PAUSED
    statusKind == DockStatusKind.ERROR -> DockPhase.ERROR
    status.startsWith("已结束录音") || answer.startsWith("已停止接管") -> DockPhase.PAUSED
    listOf("未取得", "提问未完成", "无法", "系统限制", "系统未允许", "没有获得", "语音模型不可用", "主屏已变化",
        "共享的画面暂不可用", "朗读不可用", "语音暂不可用", "朗读暂不可用").any { status.startsWith(it) || answer.startsWith(it) } -> DockPhase.ERROR
    answer.isNotBlank() -> DockPhase.DONE
    else -> DockPhase.IDLE
}

internal val DockState.needsStop get() = control || sharing || voiceActive || working || speaking
internal val DockState.showScreenPicker get() = open && !control && !confirm
internal val DockState.showFreefall get() = !control && !confirm && !working && !voiceActive
// Compact mode contains only the launcher, a generic status and the stop target.
// The expanded panel can contain a draft or a screenshot, including while settling.
internal fun DockState.protectPanel(hasDraft: Boolean) = open && (monitor!=null || sharing || confirm || control ||
    answer.isNotEmpty() || marked != null || hasDraft || voiceActive || rawStatus)

internal val DockState.canSubmitFromKeyboard get() = !grid && !voiceActive && !(confirm && freefall)
internal val DockState.dockNotice:String get() = when {
    confirm && freefall -> SolLabels.show("点箭头后，当前屏幕画面会发给所选模型，AI 只操作当前应用。可能产生用量，可随时接回。")
    confirm -> SolLabels.show("确认后将结束共享，并允许 AI 操作整个手机主屏。输入指令后点箭头确认。")
    control && freefall -> SolLabels.show("正在操作当前应用 · 可随时接回")
    control -> SolLabels.show("正在操作主屏 · 可随时接回")
    status.isNotBlank() -> if (rawStatus) status else SolLabels.show(status)
    sharing -> SolLabels.show("共享中 · 提问时发送当前画面。输入框为空时，点麦克风开启实时语音。")
    else -> ""
}

private fun Context.px(dp:Int)=(resources.displayMetrics.density*dp).roundToInt()
private fun Context.isNight()=resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
    android.content.res.Configuration.UI_MODE_NIGHT_YES
private fun Int.opacity(alpha:Float)=(this and 0x00ffffff) or ((alpha.coerceIn(0f,1f)*255f).roundToInt() shl 24)

private class DockTheme(val dark:Boolean) {
    private fun tone(day:Int,night:Int)=Color.BLACK or if(dark) night else day
    val accent=tone(0x365ce5,0x89a6ff)
    val hold=tone(0xf2a600,0xffbb2e)
    val cutaway=tone(0xe3365a,0xff5577)
    val landed=tone(0x1fa971,0x38c98b)
    val ink=tone(0x15171c,0xf3f4f7)
    val ink2=tone(0x5a606c,0xa4a9b5)
    val surface=tone(0xffffff,0x1d1f26)
    val sunken=tone(0xf2f3f5,0x15171c)
    val hairline=tone(0x15171c,0xffffff).opacity(if(dark).09f else .1f)
    fun dot(state:DockPhase)=when(state){
        DockPhase.PAUSED,DockPhase.WAITING -> hold
        DockPhase.ERROR -> cutaway
        DockPhase.DONE -> landed
        else -> accent
    }
}

/** Glyphs shared by the expanded controls and the compact status badge. */
private class DockGlyph(c:Context,kind:String):View(c) {
    var symbol=kind
        set(value){ if(field!=value){field=value;invalidate()} }
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply {strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
    private var palette=DockTheme(context.isNight())
    private var phase=DockPhase.IDLE
    private var readyIdle=false
    private var started=SystemClock.uptimeMillis()
    fun bind(theme:DockTheme,state:DockPhase,ready:Boolean=false){
        if(phase==state && palette===theme && readyIdle==ready)return
        if(phase!=state)started=SystemClock.uptimeMillis()
        phase=state;palette=theme;readyIdle=ready
        invalidate()
    }
    private fun paint(color:Int,width:Float=0f):Paint {
        brush.color=color
        brush.style=if(width==0f)Paint.Style.FILL else Paint.Style.STROKE
        brush.strokeWidth=width
        return brush
    }
    override fun onVisibilityAggregated(isVisible:Boolean) {
        super.onVisibilityAggregated(isVisible)
        if(isVisible)invalidate()
    }
    override fun onDraw(c:Canvas){
        val d=min(width,height).toFloat()
        if(d<1f)return
        c.translate(width*.5f,height*.5f)
        val motion=isShown && isAttachedToWindow && windowVisibility==VISIBLE && ValueAnimator.areAnimatorsEnabled()
        val time=(SystemClock.uptimeMillis()-started)/1000.0
        val p=palette
        if(symbol=="dot"){
            val pulse=phase==DockPhase.LISTENING && motion
            val tone=if(phase==DockPhase.IDLE && readyIdle)p.landed else p.dot(phase)
            c.drawCircle(0f,0f,d*.5f,paint(if(pulse)tone.opacity((.55+.45*cos(2*PI*time/1.2)).toFloat()) else tone))
            if(pulse)postInvalidateDelayed(48)
            return
        }
        c.scale(d/44,d/44)
        when(symbol){
            "mic","wave" -> {
                val listening=symbol=="wave"
                c.drawCircle(0f,0f,14f,paint(p.accent,if(listening)0f else 1.25f))
                if(listening){
                    // The voice service exposes listening state, not microphone samples.
                    for(i in 0..3){
                        val h=if(motion)(3.5+2.4*sin(time*12+i*1.8)).toFloat() else if(i%2==0)2f else 5f
                        val x=-6f+4*i
                        c.drawLine(x,-h,x,h,paint(Color.WHITE,1.9f))
                    }
                    if(motion)postInvalidateDelayed(40)
                } else {
                    c.drawRoundRect(-2.6f,-7f,2.6f,2f,3f,3f,paint(p.accent))
                    c.drawArc(-5f,-5f,5f,5f,0f,180f,false,paint(p.accent,1.5f))
                    c.drawLine(0f,5f,0f,7f,brush)
                }
            }
            "stop" -> {
                c.drawCircle(0f,0f,14f,paint(p.cutaway.opacity(.15f)))
                c.drawRoundRect(-4.8f,-4.8f,4.8f,4.8f,2f,2f,paint(p.cutaway))
            }
            "send" -> {
                c.drawCircle(0f,0f,14f,paint(p.accent))
                c.drawLine(0f,-6f,0f,6f,paint(Color.WHITE,2f))
                c.drawLine(-5f,-1f,0f,-6f,brush);c.drawLine(0f,-6f,5f,-1f,brush)
            }
            "fold" -> {
                c.drawLine(-5f,-2f,0f,3f,paint(p.ink2,1.8f));c.drawLine(0f,3f,5f,-2f,brush)
            }
        }
    }
}

internal class MobileFloatView(
    context:Context,private val act:(DockAction)->Unit,private val select:(DockScreen)->Unit,
    private val drag:(View,MotionEvent)->Boolean,private val changed:()->Unit,
):FrameLayout(context) {
    private val full=ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap=ViewGroup.LayoutParams.WRAP_CONTENT
    private var state=DockState()
    private var theme=DockTheme(context.isNight())
    private fun dp(n:Int)=context.px(n)
    private fun row()=LinearLayout(context).apply { gravity=Gravity.CENTER_VERTICAL }
    private fun column()=row().apply { orientation=LinearLayout.VERTICAL }
    private fun cell(w:Int,h:Int)=LinearLayout.LayoutParams(dp(w),dp(h))
    private fun weight(h:Int,f:Float=1f)=LinearLayout.LayoutParams(0,dp(h),f)
    private fun box(tone:Int,radius:Int,stroke:Int=theme.hairline)=GradientDrawable().apply {
        cornerRadius=dp(radius).toFloat();setColor(tone)
        setStroke(max(1,dp(1)/2),stroke)
    }
    private fun line(label:String,size:Float)=TextView(context).apply {
        text=label;textSize=size;setTextColor(theme.ink);gravity=Gravity.CENTER
        typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        setSingleLine(true);ellipsize=TextUtils.TruncateAt.END;includeFontPadding=false
    }
    private fun View.press(action:DockAction){
        isClickable=true;isFocusable=true;setOnClickListener { act(action) }
    }
    private fun View.show(value:Boolean){visibility=if(value)VISIBLE else GONE}
    private fun action(label:String,a:DockAction)=line(label,12f).apply {
        // Let the user's font scale through wherever the label fits. On a 274 dp window
        // the segmented buttons have 57 dp each. Avoid hiding the last character or count.
        setHorizontallyScrolling(false)
        setPadding(dp(3),0,dp(3),0)
        setAutoSizeTextTypeUniformWithConfiguration(dp(10),max(dp(12),textSize.roundToInt()),
            max(1,dp(1)/2),android.util.TypedValue.COMPLEX_UNIT_PX)
        background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.2f)),null,ColorDrawable(Color.WHITE))
        press(a)
    }
    var onNudge:((Int,Int)->Boolean)?=null
    private val handleAccessibility=object:View.AccessibilityDelegate(){
        override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host,info)
            info.addAction(AccessibilityAction.ACTION_SCROLL_LEFT)
            info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT)
            info.addAction(AccessibilityAction.ACTION_SCROLL_UP)
            info.addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        override fun performAccessibilityAction(host:View,action:Int,args:android.os.Bundle?):Boolean =
            when(action) {
                AccessibilityAction.ACTION_SCROLL_LEFT.id -> onNudge?.invoke(-1,0)==true
                AccessibilityAction.ACTION_SCROLL_RIGHT.id -> onNudge?.invoke(1,0)==true
                AccessibilityAction.ACTION_SCROLL_UP.id -> onNudge?.invoke(0,-1)==true
                AccessibilityAction.ACTION_SCROLL_DOWN.id -> onNudge?.invoke(0,1)==true
                else -> super.performAccessibilityAction(host,action,args)
            }
    }
    private val compact=column().apply {gravity=Gravity.CENTER_HORIZONTAL}
    private val launcher=ImageView(context).apply {
        scaleType=ImageView.ScaleType.FIT_CENTER
        // Same circular mask as the launcher, even when the day/night icon
        // bitmap includes its full square background. Keep the full hit area.
        outlineProvider=object:ViewOutlineProvider() {
            override fun getOutline(view:View, outline:Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline=true
        contentDescription=SolLabels.show("展开 codex go 悬浮窗，拖动可移动")
        press(DockAction.OPEN)
        setOnTouchListener(drag)
    }
    private val badge=row().apply {
        elevation=dp(4).toFloat();setPadding(dp(10),0,dp(3),0)
        press(DockAction.OPEN)
        setOnTouchListener(drag)
    }
    private val dot=DockGlyph(context,"dot")
    private val caption=line("",12f).apply {maxWidth=dp(84)}
    private val smallStop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val panel=column().apply {
        setPadding(dp(12),dp(2),dp(12),dp(10));elevation=dp(5).toFloat()
    }
    private val header=row().apply {
        press(DockAction.FOLD);setOnTouchListener(drag)
        contentDescription=SolLabels.show("收起，拖动可移动")
    }
    private val title=line("codex go",13f).apply {
        gravity=Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(4),0,0,0)
    }
    private val headerDot=DockGlyph(context,"dot")
    private val label=line("",11f).apply { maxWidth=dp(70);setPadding(dp(5),0,dp(3),0) }
    private val fold=DockGlyph(context,"fold").apply {
        contentDescription=SolLabels.show("收起，拖动可移动");press(DockAction.FOLD);setOnTouchListener(drag)
    }
    private val bar=row().apply {setPadding(0,0,dp(2),0)}
    private val mic=DockGlyph(context,"mic").apply {press(DockAction.VOICE)}
    private val send=DockGlyph(context,"send").apply {
        setOnClickListener { submitEditor() }
    }
    private val stop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val answer=line("",13.5f).apply {
        gravity=Gravity.START;setSingleLine(false);setTextIsSelectable(true)
        setPadding(dp(12),dp(9),dp(12),dp(9))
        typeface=Typeface.DEFAULT;ellipsize=null;setLineSpacing(dp(2).toFloat(),1f)
    }
    private val mark=ImageView(context).apply {
        scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription=SolLabels.show("本次共享画面中的位置提示")
    }
    private val liveStart=action("",DockAction.SKYDIVE)
    private val liveMute=action("",DockAction.MUTE)
    private val liveEnd=action("",DockAction.HANGUP)
    private val liveSummary=line("",12f).apply {
        gravity=Gravity.CENTER_VERTICAL or Gravity.START
        setSingleLine(false)
        maxLines=2
        setPadding(dp(6),0,dp(3),0)
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val liveWave=DockGlyph(context,"wave").apply {
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { if(state.canStartSkydive)act(DockAction.SKYDIVE) }
    }
    private val voiceStrip=row().apply {
        setPadding(dp(2),dp(2),dp(2),dp(2))
        addView(liveWave,cell(36,44))
        addView(liveSummary,weight(48))
        addView(liveStart,weight(44))
        addView(liveMute,cell(58,44))
        addView(liveEnd,cell(58,44))
    }
    private fun updateVoiceStrip(s:DockState) {
        val voice=s.liveVoice
        val active=voice.active
        voiceStrip.show(active || s.canStartSkydive)
        if(!active && !s.canStartSkydive)return
        val target=if(active)voice.target else s.monitor
        val destination=if(target==null)SolLabels.show("虚拟屏") else "${SolLabels.show("屏")} ${target.number}"
        liveWave.symbol=if(active && !voice.muted && (voice.speaking || voice.listening))"wave" else "mic"
        liveWave.bind(theme,s.phase)
        liveStart.show(!active)
        liveSummary.show(active)
        liveMute.show(active)
        liveEnd.show(active)
        liveStart.text="Skydive ${SolLabels.show("实时语音")}  ·  $destination"
        liveStart.setTextColor(theme.accent)
        liveSummary.setTextColor(theme.ink)
        liveSummary.text="Skydive · $destination\n${if(voice.muted)SolLabels.show("已静音") else voice.statusText.ifBlank { s.compactLabel }}"
        liveMute.text=SolLabels.show(if(voice.muted)"取消静音" else "静音")
        liveMute.setTextColor(theme.accent)
        liveEnd.text=SolLabels.show("结束")
        liveEnd.contentDescription=SolLabels.show("结束语音")
        liveEnd.setTextColor(theme.cutaway)
        voiceStrip.background=box(theme.accent.opacity(.08f),16,theme.accent.opacity(.19f))
    }
    private val grid=column()
    val live=DockLiveView(context).apply {
        isClickable=true
        isFocusable=true
        clipToOutline=true
        background=box(0xff141922.toInt(),14)
    }
    var onMonitor:((DockMonitorAction,DockScreen)->Unit)?=null
    private val monitorButtons=column()
    private val monitorCard=row().apply {
        setPadding(dp(5),dp(5),dp(5),dp(5))
        addView(live,weight(168,1.05f))
        addView(monitorButtons,weight(168,1f).apply { leftMargin=dp(6) })
    }
    private fun updateMonitor(screen:DockScreen,previous:DockScreen?,retint:Boolean) {
        val summary="${SolLabels.show("屏")} ${screen.number} · ${SolLabels.show(if(screen.waiting)"等待确认" else screen.status)}"
        val openLabel=SolLabels.show("打开虚拟屏")
        live.contentDescription="$summary · $openLabel"
        // A progress update while a finger is on Stop must not detach its click target.
        if(previous!=null && previous.sameTarget(screen) && previous.active==screen.active &&
            !retint && lastGridLangSignature==currentGridLangSignature()) {
            (monitorButtons.getChildAt(0) as TextView).text=summary
            return
        }
        lastGridLangSignature=currentGridLangSignature()
        monitorButtons.removeAllViews()
        monitorButtons.gravity=Gravity.CENTER
        monitorCard.background=box(theme.sunken,17)
        live.setOnClickListener { select(screen) }
        monitorButtons.addView(line(summary,12f).apply {
            setTextColor(theme.ink)
            accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
        },LinearLayout.LayoutParams(full,dp(24)))
        fun button(label:String,tone:Int,click:()->Unit) {
            monitorButtons.addView(line(SolLabels.show(label),12f).apply {
                setTextColor(tone)
                isFocusable=true
                setOnClickListener { click() }
                background=RippleDrawable(android.content.res.ColorStateList.valueOf(tone.opacity(.14f)),
                    box(tone.opacity(.08f),11,Color.TRANSPARENT),null)
            },LinearLayout.LayoutParams(full,dp(44)).apply { topMargin=dp(4) })
        }
        if(screen.active && !screen.manual)button("接管",theme.accent){onMonitor?.invoke(DockMonitorAction.TAKE,screen)}
        else button("打开虚拟屏",theme.accent){select(screen)}
        if(screen.active)button("停止任务",theme.cutaway){onMonitor?.invoke(DockMonitorAction.STOP,screen)}
        if(state.liveVoice.active)button("收起",theme.ink2){act(DockAction.FOLD)}
        else button("返回列表",theme.ink2){onMonitor?.invoke(DockMonitorAction.BACK,screen)}
    }
    // Only the drag handle, handback and fold controls must stay pinned. On a
    // short landscape window even the notice and the action rows may need to scroll.
    private val body=column()
    private val scroll=ScrollView(context).apply { addView(body,LayoutParams(full,wrap)) }
    private val tools=column().apply {setPadding(dp(2),dp(2),dp(2),dp(2))}
    private val firstRow=row()
    private val secondRow=row()
    private val share=action("共享屏幕",DockAction.SHARE)
    private val control=action("接管主屏",DockAction.CONTROL)
    private val freefall=action("接管应用",DockAction.FREEFALL).apply {
        contentDescription="接管当前应用，点按后需确认"
    }
    private val screens=action("虚拟屏",DockAction.SCREENS)
    private val close=action("隐藏",DockAction.DISMISS)
    private val read=action("朗读",DockAction.READ)
    private val status=line("",12f).apply {
        gravity=Gravity.START;setSingleLine(false);ellipsize=null
        setPadding(dp(3),dp(6),dp(3),0)
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val input:EditText=object : EditText(context) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) ai.sol.next.canvas.orbit.SolImeFocusHelper.onDockWindowFocused(this)
        }
        // TextView marks every multiline connection as no-action, even with ACTION_SEND.
        override fun onCreateInputConnection(outAttrs:EditorInfo):android.view.inputmethod.InputConnection? {
            val connection=super.onCreateInputConnection(outAttrs) ?: return null
            outAttrs.imeOptions=outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv()
            return connection
        }
    }.apply {
        background=null;textSize=14f;typeface=Typeface.DEFAULT
        setPadding(0,0,dp(4),0);setSingleLine(false);maxLines=4;isVerticalScrollBarEnabled=true;gravity=Gravity.CENTER_VERTICAL
        importantForAutofill=IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        filters=arrayOf(InputFilter.LengthFilter(200_000))
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions=EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        // The first tap may only give EditText view focus. Android then skips performClick
        // and the overlay would stay FLAG_NOT_FOCUSABLE until a second tap.
        setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP && !view.hasWindowFocus() &&
                event.x >= 0 && event.y >= 0 && event.x < view.width && event.y < view.height) {
                act(DockAction.INPUT)
            }
            false // Leave cursor placement, selection and accessibility click handling to EditText.
        }
        setOnClickListener {act(DockAction.INPUT)}
        setOnFocusChangeListener { _,_ -> updateField() }
        fun composing()=android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text)>=0
        var pendingEnter:DockState?=null
        var pendingTextRevision=0L
        setOnKeyListener { _,key,event ->
            if(key!=KeyEvent.KEYCODE_ENTER && key!=KeyEvent.KEYCODE_NUMPAD_ENTER)return@setOnKeyListener false
            if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                pendingEnter=state.takeIf { event.hasNoModifiers() && !composing() && it.canSubmitEditor }
                pendingTextRevision=editorRevision
            }
            val pressed=pendingEnter ?: return@setOnKeyListener false
            if(event.action==KeyEvent.ACTION_UP) {
                pendingEnter=null
                if(!event.isCanceled && event.hasNoModifiers() && !composing() && hasFocus() &&
                    pressed.sameControls(state) && pendingTextRevision==editorRevision && state.canSubmitEditor)submitEditor()
            }
            true
        }
        setOnEditorActionListener { _,id,event ->
            if(id!=EditorInfo.IME_ACTION_SEND || event!=null)return@setOnEditorActionListener false
            pendingEnter=null
            if(hasFocus() && state.canSubmitEditor && !composing())submitEditor()
            true
        }
        doAfterTextChanged {editorRevision++;send.show(canSend());updateMicLabel(it);changed()}
    }
    private fun updateMicLabel(text:CharSequence?) {
        val label=state.micLabel(text)
        if (mic.contentDescription!=label) mic.contentDescription=label
    }
    private fun submitEditor() {
        if(!state.open || !canSend() || !input.isShown)return
        if(state.grid) {
            state.guideFromEditor()?.let { onMonitor?.invoke(DockMonitorAction.GUIDE,it) }
        } else if(state.monitor==null) act(DockAction.SEND)
    }
    private fun canSend():Boolean=!input.text.isNullOrBlank() && !state.voiceActive &&
        (!state.working || state.control) && (!state.grid || state.monitor?.guidance==true)
    private fun buttons(){
        send.show(canSend())
        updateMicLabel(input.text)
        stop.show(state.needsStop || state.monitor?.active==true);smallStop.show(state.needsStop || state.tracked!=null)
        send.contentDescription=when {
            state.monitor!=null -> "${SolLabels.show("补充指令")} · ${SolLabels.show("屏")} ${state.monitor?.number}"
            state.confirm && state.freefall -> SolLabels.show("确认仅接管当前应用")
            state.confirm -> SolLabels.show("确认接管")
            state.control -> SolLabels.show("补充指令")
            state.sharing -> SolLabels.show("发送提问")
            else -> SolLabels.show("带入对话")
        }
        val stopLabel=when {
            state.liveVoice.active -> SolLabels.show("结束语音")
            state.monitor?.active==true && !state.needsStop -> "${SolLabels.show("停止任务")} · ${SolLabels.show("屏")} ${state.monitor?.number}"
            state.tracked!=null && !state.needsStop -> "${SolLabels.show("停止任务")} · ${SolLabels.show("屏")} ${state.tracked?.number}"
            state.control -> SolLabels.show("立即接回控制权")
            state.sharing -> SolLabels.show("停止共享")
            state.preparingVoice -> SolLabels.show("取消连接")
            state.listening -> SolLabels.show("结束听写")
            else -> SolLabels.show("停止")
        }
        stop.contentDescription=stopLabel;smallStop.contentDescription=stopLabel
    }
    private fun updateField() {
        bar.background=box(theme.sunken,17,if(input.hasFocus())theme.accent.opacity(.6f) else theme.hairline)
    }
    private fun refreshTheme(){
        // Sample the existing day/night 1024 px launcher artwork once per theme.
        val iconOptions=BitmapFactory.Options().apply { inSampleSize=if(dp(70)<=256) 4 else 2 }
        launcher.setImageBitmap(BitmapFactory.decodeResource(resources,ai.sol.next.R.drawable.codex_go,iconOptions))
        panel.background=box(theme.surface,22)
        badge.background=box(theme.surface,22)
        tools.background=box(theme.sunken,15)
        answer.background=box(theme.sunken,10)
        for(view in listOf(caption,title,answer,share,control,screens,read))view.setTextColor(theme.ink)
        for(view in listOf(label,status,close))view.setTextColor(theme.ink2)
        input.setTextColor(theme.ink);input.setHintTextColor(theme.ink2)
        input.textCursorDrawable=GradientDrawable().apply {setColor(theme.accent);setSize(dp(2),dp(15))}
        freefall.setTextColor(theme.ink)
        freefall.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.28f)),
            box(theme.accent.opacity(.10f),12,theme.accent.opacity(.26f)),null)
        updateField()
    }
    init {
        setPadding(dp(6),dp(6),dp(6),dp(8))
        for(handle in listOf(launcher,badge,header,fold))handle.accessibilityDelegate=handleAccessibility
        compact.addView(launcher,cell(54,54))
        badge.addView(dot,cell(6,6).apply {rightMargin=dp(7)})
        badge.addView(caption);badge.addView(smallStop,cell(44,44))
        compact.addView(badge,LinearLayout.LayoutParams(wrap,dp(44)))
        addView(compact,LayoutParams(wrap,wrap,Gravity.CENTER_HORIZONTAL))
        header.addView(title,weight(40))
        header.addView(headerDot,cell(6,6));header.addView(label)
        header.addView(read,cell(42,42));header.addView(stop,cell(44,44))
        header.addView(close,cell(44,44));header.addView(fold,cell(44,44))
        panel.addView(header,LinearLayout.LayoutParams(full,dp(44)))
        bar.addView(mic,cell(44,44));bar.addView(input,weight(44));bar.addView(send,cell(44,44))
        body.addView(bar,LinearLayout.LayoutParams(full,dp(46)))
        body.addView(voiceStrip,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(6)})
        body.addView(status,LinearLayout.LayoutParams(full,wrap))
        body.addView(monitorCard,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        firstRow.addView(share,weight(44));firstRow.addView(control,weight(44))
        firstRow.addView(freefall,weight(44,1.1f));firstRow.addView(screens,weight(44))
        tools.addView(firstRow,LinearLayout.LayoutParams(full,wrap))
        tools.addView(secondRow,LinearLayout.LayoutParams(full,wrap))
        body.addView(tools,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(grid,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        body.addView(mark,LinearLayout.LayoutParams(full,dp(158)).apply {topMargin=dp(8)})
        body.addView(answer,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        panel.addView(scroll,LinearLayout.LayoutParams(full,wrap))
        addView(panel,LayoutParams(full,wrap))
        refreshTheme()
        bind(state)
    }

    var onAreaChanged:(()->Unit)?=null
    private val checkArea=Runnable { if(isAttachedToWindow)onAreaChanged?.invoke() }
    private val legacyLayout=ViewTreeObserver.OnGlobalLayoutListener { queueAreaCheck() }
    private fun queueAreaCheck(){
        removeCallbacks(checkArea)
        postOnAnimation(checkArea)
    }
    override fun onAttachedToWindow(){
        super.onAttachedToWindow()
        if(Build.VERSION.SDK_INT<30)viewTreeObserver.addOnGlobalLayoutListener(legacyLayout)
        queueAreaCheck()
    }
    override fun onApplyWindowInsets(insets:WindowInsets):WindowInsets {
        queueAreaCheck()
        return super.onApplyWindowInsets(insets)
    }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration){
        super.onConfigurationChanged(newConfig)
        queueAreaCheck()
    }
    override fun onDetachedFromWindow(){
        removeCallbacks(checkArea)
        pressState=null
        if(Build.VERSION.SDK_INT<30)viewTreeObserver.removeOnGlobalLayoutListener(legacyLayout)
        unregisterBack()
        super.onDetachedFromWindow()
    }

    var fullHeight:Int=0
        private set
    fun availableArea(windows:WindowManager):DockArea {
        fullHeight=0
        // An overlay's rootWindowInsets can be clipped to its own tiny rectangle.
        // Measure the window's parent frame, including any IME already on screen.
        if(Build.VERSION.SDK_INT>=30)runCatching {
            val metrics=windows.currentWindowMetrics
            val bounds=metrics.bounds
            val insets=metrics.windowInsets
            val bars=insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            var ime=insets.getInsets(WindowInsets.Type.ime()).bottom
            if(ime==0 && rootWindowInsets?.isVisible(WindowInsets.Type.ime())==true){
                val visible=Rect()
                getWindowVisibleDisplayFrame(visible)
                if(!visible.isEmpty)ime=(bounds.bottom-visible.bottom).coerceAtLeast(0)
            }
            if(bounds.width()>0 && bounds.height()>0) {
                fullHeight=(bounds.height()-bars.top-bars.bottom).coerceAtLeast(1)
                return DockArea.fitted(bounds.width(),bounds.height(),bars.left,bars.top,bars.right,bars.bottom,ime)
            }
        }
        // API 29 delivers keyboard changes through global layout, before typed insets.
        if(isAttachedToWindow){
            val visible=Rect()
            getWindowVisibleDisplayFrame(visible)
            if(!visible.isEmpty)return DockArea(visible.width(),visible.height())
        }
        val size=resources.displayMetrics
        return DockArea(size.widthPixels.coerceAtLeast(1),size.heightPixels.coerceAtLeast(1))
    }

    fun measureWithin(area:DockArea){
        val w=min(dp(if(state.open)364 else 188),(area.width-dp(6)).coerceAtLeast(1))
        val short=area.height<dp(128)
        setPadding(dp(6),dp(if(short)2 else 6),dp(6),dp(if(short)2 else 8))
        if(state.open){
            val pad=dp(if(w<dp(220))6 else 12)
            panel.setPadding(pad,dp(2),pad,dp(if(short)2 else 10))
            val inside=w-paddingLeft-paddingRight-2*pad
            val fixed=listOf(fold,stop,read,close).filter{it.visibility==VISIBLE}.sumOf{it.layoutParams.width}
            // A landscape keyboard can leave less room than two rows. Keep
            // the fold and stop targets beside, instead of above, the editor.
            val beside=area.height<dp(108) && inside-fixed>=dp(158)
            val handle=fixed+dp(16)
            panel.orientation=if(beside)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            val headerWidth=if(beside)handle else full
            if(header.layoutParams.width!=headerWidth){
                header.layoutParams=LinearLayout.LayoutParams(headerWidth,dp(44))
                scroll.layoutParams=if(beside)LinearLayout.LayoutParams(0,wrap,1f)
                    else LinearLayout.LayoutParams(full,wrap)
            }
            title.show(!beside)
            val content=if(beside)inside-handle else inside
            val remaining=if(beside)0 else content-fixed-dp(6)
            headerDot.show(remaining>0)
            label.show(remaining>=dp(48))
            label.maxWidth=remaining.coerceIn(1,dp(70))
            val row=if(content<dp(238))secondRow else firstRow
            if(freefall.parent!==row){
                for(button in listOf(freefall,screens)){
                    (button.parent as ViewGroup).removeView(button)
                    row.addView(button,weight(44,if(button===freefall)1.1f else 1f))
                }
            }
            secondRow.show(row===secondRow && (freefall.visibility==VISIBLE || screens.visibility==VISIBLE))
        } else {
            val room=(w-paddingLeft-paddingRight).coerceAtLeast(1)
            val hasStop=state.needsStop || state.tracked!=null
            val hasStatus=state.compactLabel.isNotEmpty()
            // One unobtrusive row, with an independent stop target even on a short display.
            val horizontal=short || room>=dp(146)
            val showText=hasStatus && (!horizontal || room>=dp(if(hasStop)146 else 104))
            compact.orientation=if(horizontal)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            compact.gravity=Gravity.CENTER
            badge.show(hasStop || showText)
            dot.show(showText);caption.show(showText)
            badge.setPadding(if(showText)dp(10) else 0,0,if(showText)dp(3) else 0,0)
            val icon=if(horizontal && (showText || hasStop))44 else 54
            val reserved=if(horizontal)icon else 0
            caption.maxWidth=(room-dp(reserved+if(hasStop)70 else 36)).coerceIn(1,dp(94))
            val side=minOf(dp(icon),area.height-paddingTop-paddingBottom,
                room-if(horizontal && hasStop)dp(44) else 0).coerceAtLeast(1)
            if(launcher.layoutParams.width!=side)launcher.layoutParams=LinearLayout.LayoutParams(side,side)
        }
        measure(MeasureSpec.makeMeasureSpec(w,if(state.open)MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(min(area.height,dp(540)),MeasureSpec.AT_MOST))
    }

    private var removeBackCallback:(()->Unit)?=null
    private fun unregisterBack(){
        removeBackCallback?.invoke()
        removeBackCallback=null
    }
    override fun onWindowFocusChanged(hasWindowFocus:Boolean){
        super.onWindowFocusChanged(hasWindowFocus)
        updateBackHandler()
    }
    private fun updateBackHandler(){
        if(!state.open || !isAttachedToWindow || !hasWindowFocus()){
            unregisterBack()
        } else if(Build.VERSION.SDK_INT>=33 && removeBackCallback==null){
            val dispatcher=findOnBackInvokedDispatcher() ?: return
            val callback=android.window.OnBackInvokedCallback {
                if(state.open && hasWindowFocus())act(DockAction.FOLD)
            }
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,callback)
            removeBackCallback={dispatcher.unregisterOnBackInvokedCallback(callback)}
        }
    }
    override fun dispatchKeyEventPreIme(event:KeyEvent):Boolean {
        if(state.open && (event.keyCode==KeyEvent.KEYCODE_BACK || event.keyCode==KeyEvent.KEYCODE_ESCAPE)){
            if(event.action==KeyEvent.ACTION_UP && !event.isCanceled)act(DockAction.FOLD)
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }
    private var editorRevision=0L
    private var pressState:DockState?=null
    private var multiTouchCancelled=false
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean {
        if(ev.actionMasked==MotionEvent.ACTION_DOWN) {
            multiTouchCancelled=false
            pressState=state
        }
        if(multiTouchCancelled && ev.actionMasked!=MotionEvent.ACTION_OUTSIDE)return true
        if(ev.actionMasked==MotionEvent.ACTION_POINTER_DOWN ||
            (ev.actionMasked==MotionEvent.ACTION_UP && pressState?.sameControls(state)!=true)) {
            // Cancel before a ViewGroup can split a second finger onto Stop or Send.
            multiTouchCancelled=true
            val cancel=MotionEvent.obtain(ev)
            cancel.action=MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            return true
        }
        if(ev.actionMasked==MotionEvent.ACTION_OUTSIDE && state.open){
            act(DockAction.FOLD);return true
        }
        return super.dispatchTouchEvent(ev)
    }
    private var lastGridLangSignature=""
    private fun currentGridLangSignature():String =
        "${SolLabels.show("屏")}|${SolLabels.show("进入对话")}|${SolLabels.show("虚拟屏任务")}"
    private fun fillGrid(s:DockState){
        lastGridLangSignature = currentGridLangSignature()
        grid.removeAllViews()
        for(item in s.screens)grid.addView(row().apply {
            background=box(theme.sunken,13,Color.TRANSPARENT)
            addView(line("${SolLabels.show("屏")} ${item.number}  ·  ${SolLabels.show(item.status)}",13f).apply {
                setOnClickListener{select(item)}
                isFocusable=true
            },weight(46,1.45f))
            if(!s.sharing && !s.working && !s.voiceActive && !s.speaking) {
                addView(line(SolLabels.show("预览"),13f).apply {
                    setTextColor(theme.accent)
                    contentDescription="${SolLabels.show("预览")} · ${SolLabels.show("屏")} ${item.number}"
                    isFocusable=true
                    setOnClickListener{onMonitor?.invoke(DockMonitorAction.WATCH,item)}
                },weight(46))
            }
        },LinearLayout.LayoutParams(full,wrap).apply {bottomMargin=dp(4)})
        grid.addView(row().apply {
            addView(action(SolLabels.show("进入对话"),DockAction.CHAT),weight(44))
            addView(action(SolLabels.show("虚拟屏任务"),DockAction.TASK),weight(44))
        })
    }
    fun bind(s:DockState) {
        val before=state
        if(!before.sameControls(s)) {
            // View posts some clicks after UP. Discard them if the target has changed.
            cancelPendingInputEvents()
            editorRevision++
            pressState=null
        }
        state=s
        if(before.open!=s.open)updateBackHandler()
        val night=context.isNight()
        val retint=theme.dark!=night
        if(retint){theme=DockTheme(night);refreshTheme()}
        val phase=s.phase
        val readyIdle=phase==DockPhase.IDLE && s.answer.isBlank()
        dot.bind(theme,phase);headerDot.bind(theme,phase,ready=readyIdle)
        mic.bind(theme,phase);fold.bind(theme,phase);send.bind(theme,phase)
        stop.bind(theme,phase);smallStop.bind(theme,phase)
        launcher.contentDescription=SolLabels.show("展开 codex go 悬浮窗，拖动可移动")
        val foldDesc=SolLabels.show("收起，拖动可移动")
        header.contentDescription=foldDesc;fold.contentDescription=foldDesc
        mark.contentDescription=SolLabels.show("本次共享画面中的位置提示")
        compact.show(!s.open);panel.show(s.open)
        if(before.marked!==s.marked)mark.setImageBitmap(s.marked)
        buttons()
        if(!s.open){
            caption.text=s.compactLabel;badge.show(s.compactLabel.isNotEmpty())
            badge.contentDescription=s.compactLabel
            badge.accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
            caption.setPadding(0,0,if(s.needsStop || s.tracked!=null)0 else dp(10),0)
            return
        }
        updateVoiceStrip(s)
        val active=s.voiceActive||s.sharing||s.control||s.speaking
        val notice=s.dockNotice
        val labelText=when {
            s.liveVoice.active -> s.compactLabel
            s.preparingVoice -> SolLabels.show("连接中")
            s.listening -> SolLabels.show("正在听")
            s.control -> SolLabels.show("执行中")
            s.confirm -> SolLabels.show("等待确认")
            s.working -> SolLabels.show("思考中")
            s.speaking -> SolLabels.show("朗读中")
            phase==DockPhase.ERROR -> SolLabels.show("遇到问题")
            phase==DockPhase.PAUSED -> SolLabels.show("已停止")
            s.sharing -> SolLabels.show("共享中")
            s.answer.isNotBlank() -> SolLabels.show("已回复")
            else -> SolLabels.show("就绪")
        }
        headerDot.contentDescription=labelText
        label.text=labelText
        input.hint=when {
            s.control -> SolLabels.show("补充指令")
            s.confirm -> SolLabels.show("输入要执行的操作")
            active -> SolLabels.show("说话或打字")
            else -> SolLabels.show("你想做什么？")
        }
        mic.symbol=if(s.voiceActive)"wave" else "mic"
        share.text=if(s.sharing) SolLabels.show("停止共享") else SolLabels.show("共享屏幕")
        share.show(!s.control && !s.confirm)
        control.text=when {s.control->SolLabels.show("立即接回");s.confirm->SolLabels.show("取消接管");else->SolLabels.show("接管主屏")}
        control.setTextColor(if(s.confirm||s.control)theme.cutaway else theme.ink)
        freefall.text=SolLabels.show("接管应用")
        freefall.contentDescription=SolLabels.show("接管当前应用，点按后需确认")
        freefall.show(s.showFreefall)
        screens.text=when {s.grid->SolLabels.show("收起");s.screens.isEmpty()->SolLabels.show("虚拟屏");else->"${SolLabels.show("虚拟屏")} ${s.screens.size}"}
        screens.show(s.showScreenPicker)
        close.text=SolLabels.show("隐藏")
        close.show(!s.needsStop && !s.confirm)
        read.show(s.answer.isNotBlank()&&!s.confirm&&!s.control)
        read.text=if(s.speaking) SolLabels.show("停读") else SolLabels.show("朗读")
        if(before.answer!=s.answer || !before.open)answer.text=s.answer
        if(!before.open || before.answer!=s.answer || before.confirm!=s.confirm ||
            before.grid && !s.grid)scroll.scrollTo(0,0)
        val withResult=!s.confirm&&!s.control&&!s.grid&&!s.liveVoice.active
        answer.show(withResult&&s.answer.isNotBlank())
        mark.show(withResult&&s.marked!=null)
        status.maxLines=if(s.confirm)Int.MAX_VALUE else 3
        status.text=notice;status.show(notice.isNotEmpty())
        val screen=s.monitor
        monitorCard.show(screen!=null)
        tools.show(screen==null && !s.liveVoice.active)
        bar.show(!s.liveVoice.active && (!s.grid || screen?.guidance==true || s.voiceActive))
        if(s.liveVoice.active){read.show(false);status.show(false)}
        if(screen!=null) {
            if(!s.voiceActive && !s.rawStatus && s.statusKind==DockStatusKind.NONE)status.show(false)
            val refresh=retint || before.liveVoice.active!=s.liveVoice.active
            if(before.monitor!=screen || refresh || lastGridLangSignature!=currentGridLangSignature())
                updateMonitor(screen,before.monitor,refresh)
            input.hint="${SolLabels.show("屏")} ${screen.number} · ${SolLabels.show("补充指令")}"
            label.text=SolLabels.show(if(screen.waiting)"等待确认" else screen.status)
            headerDot.contentDescription=label.text
            read.show(false)
            close.show(false)
        }
        if(before.monitor?.key!=screen?.key)scroll.scrollTo(0,0)
        val showGrid=s.grid&&s.showScreenPicker&&screen==null&&!s.liveVoice.active
        grid.show(showGrid)
        val gridLangChanged = lastGridLangSignature != currentGridLangSignature()
        if(showGrid && (retint||gridLangChanged||!before.grid||before.screens!=s.screens||!before.open||
                before.monitor!=null || before.needsStop!=s.needsStop))fillGrid(s)
        if(!before.open && ValueAnimator.areAnimatorsEnabled() && !s.control){
            panel.animate().cancel();panel.alpha=.82f
            panel.animate().alpha(1f).setDuration(180).start()
        } else if(s.control || !ValueAnimator.areAnimatorsEnabled()){
            panel.animate().cancel();panel.alpha=1f
        }
    }
}
