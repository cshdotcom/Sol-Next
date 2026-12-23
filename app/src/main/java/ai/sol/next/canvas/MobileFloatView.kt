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
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import kotlin.math.*

/** The external control surface never holds task text, screenshots or full pool snapshots. */
internal data class DockScreen(val key:String, val display:Int, val generation:Long, val number:Int, val status:String) {
    fun matches(s:SlotView) = s.backendMode=="shell_vd" && s.id==key && display>0 &&
        s.displayId==display && s.previewEpoch==generation
}
internal fun dockScreens(slots:List<SlotView>) = slots.asSequence()
    .filter { it.backendMode=="shell_vd" && it.displayId>0 }.distinctBy { it.displayId }
    .take(4).map { DockScreen(it.id,it.displayId,it.previewEpoch,it.index,it.overviewStatus()) }.toList()

internal data class DockState(
    val open:Boolean=false, val sharing:Boolean=false, val listening:Boolean=false,
    val working:Boolean=false, val control:Boolean=false, val confirm:Boolean=false,
    val speaking:Boolean=false, val status:String="", val answer:String="",
    val voiceSetup:Boolean=false, val marked:Bitmap?=null,
    val screens:List<DockScreen> = emptyList(), val grid:Boolean=false,
    val freefall:Boolean=false,
) {
    val compactLabel get()=when {
        control -> "接回控制"
        listening -> "正在听"
        speaking -> "朗读中"
        working -> "思考中"
        sharing -> "共享中"
        answer.isNotBlank() -> "查看回复"
        else -> ""
    }
}

internal enum class DockAction { OPEN,FOLD,DISMISS,INPUT,VOICE,STOP,SEND,SHARE,CONTROL,SCREENS,CHAT,READ,TASK,FREEFALL }
internal enum class DockPhase { IDLE, LISTENING, THINKING, WORKING, WAITING, PAUSED, ERROR, DONE }

internal val DockState.phase:DockPhase get() = when {
    listening -> DockPhase.LISTENING
    control -> DockPhase.WORKING
    confirm || voiceSetup -> DockPhase.WAITING
    working -> DockPhase.THINKING
    speaking -> DockPhase.WORKING
    status.startsWith("已结束录音") || answer.startsWith("已停止接管") -> DockPhase.PAUSED
    listOf("未取得", "无法", "系统限制", "系统未允许", "没有获得", "语音模型不可用", "主屏已变化",
        "共享的画面暂不可用", "朗读不可用").any { status.startsWith(it) || answer.startsWith(it) } -> DockPhase.ERROR
    answer.isNotBlank() -> DockPhase.DONE
    else -> DockPhase.IDLE
}

internal val DockState.needsStop get() = control || sharing || listening || working || speaking
internal val DockState.showScreenPicker get() = open && !control && !voiceSetup && !confirm
internal val DockState.showFreefall get() = !control && !confirm && !voiceSetup && !working && !listening
internal val DockState.canSubmitFromKeyboard get() = !voiceSetup && !listening && !(confirm && freefall)
internal val DockState.dockNotice:String get() = when {
    voiceSetup -> "先在 CC Switch 配置语音模型，或直接使用手机自带语音。"
    confirm && freefall -> "点箭头后，当前屏幕画面会发给所选模型，AI 只操作当前应用。可能产生用量，可随时接回。"
    confirm -> "确认后将结束共享，并允许 AI 操作整个手机主屏。输入指令后点箭头确认。"
    control && freefall -> "正在操作当前应用 · 可随时接回"
    control -> "正在操作主屏 · 可随时接回"
    status.isNotBlank() -> status
    sharing -> "共享中 · 提问时发送当前画面。点麦克风开启连续问答。"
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
    private var started=SystemClock.uptimeMillis()
    fun bind(theme:DockTheme,state:DockPhase){
        if(phase==state && palette===theme)return
        if(phase!=state)started=SystemClock.uptimeMillis()
        phase=state;palette=theme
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
            val tone=if(phase==DockPhase.IDLE && contentDescription=="就绪")p.landed else p.dot(phase)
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
                c.drawCircle(0f,0f,12f,paint(p.ink.opacity(.1f)))
                c.drawRoundRect(-4.8f,-4.8f,4.8f,4.8f,2f,2f,paint(p.ink))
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
    private val compact=column().apply {gravity=Gravity.CENTER_HORIZONTAL}
    private val launcher=ImageView(context).apply {
        scaleType=ImageView.ScaleType.FIT_CENTER
        contentDescription="展开 codex go 悬浮窗，拖动可移动"
        press(DockAction.OPEN)
        setOnTouchListener(drag)
    }
    private val badge=row().apply {
        elevation=dp(4).toFloat();setPadding(dp(10),0,dp(3),0)
        press(DockAction.OPEN)
    }
    private val dot=DockGlyph(context,"dot")
    private val caption=line("",12f).apply {maxWidth=dp(84)}
    private val smallStop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val panel=column().apply {
        setPadding(dp(12),dp(2),dp(12),dp(10));elevation=dp(5).toFloat()
    }
    private val header=row().apply {
        press(DockAction.FOLD);setOnTouchListener(drag)
        contentDescription="收起，拖动可移动"
    }
    private val title=line("codex go",13f).apply {
        gravity=Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(4),0,0,0)
    }
    private val headerDot=DockGlyph(context,"dot")
    private val label=line("",11f).apply { maxWidth=dp(70);setPadding(dp(5),0,dp(3),0) }
    private val fold=DockGlyph(context,"fold").apply {
        contentDescription="收起，拖动可移动";press(DockAction.FOLD);setOnTouchListener(drag)
    }
    private val bar=row().apply {setPadding(0,0,dp(2),0)}
    private val mic=DockGlyph(context,"mic").apply {press(DockAction.VOICE)}
    private val send=DockGlyph(context,"send").apply {
        setOnClickListener { if(canSend())act(DockAction.SEND) }
    }
    private val stop=DockGlyph(context,"stop").apply {press(DockAction.STOP)}
    private val answer=line("",13.5f).apply {
        gravity=Gravity.START;setSingleLine(false);setTextIsSelectable(true)
        setPadding(dp(12),dp(9),dp(12),dp(9))
        typeface=Typeface.DEFAULT;ellipsize=null;setLineSpacing(dp(2).toFloat(),1f)
    }
    private val mark=ImageView(context).apply {
        scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription="本次共享画面中的位置提示"
    }
    private val grid=column()
    private val extras=object:ScrollView(context) {
        override fun onMeasure(w:Int,h:Int){
            val cap=min(dp(292),resources.displayMetrics.heightPixels/3)
            val limit=if(MeasureSpec.getMode(h)==MeasureSpec.UNSPECIFIED)cap else min(cap,MeasureSpec.getSize(h))
            super.onMeasure(w,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST))
        }
    }.apply {
        addView(column().apply {
            addView(grid,LinearLayout.LayoutParams(full,wrap))
            addView(mark,LinearLayout.LayoutParams(full,dp(158)))
            addView(answer,LinearLayout.LayoutParams(full,wrap))
        },LayoutParams(full,wrap))
    }
    private val tools=row().apply {setPadding(dp(2),dp(2),dp(2),dp(2))}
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
    val input: EditText=object:EditText(context){
        override fun onKeyPreIme(keyCode:Int,event:KeyEvent):Boolean {
            if(keyCode==KeyEvent.KEYCODE_BACK){
                if(event.action==KeyEvent.ACTION_UP)act(DockAction.FOLD)
                return true
            }
            return super.onKeyPreIme(keyCode,event)
        }
    }.apply {
        background=null;textSize=14f;typeface=Typeface.DEFAULT
        setPadding(0,0,dp(4),0);setSingleLine(true);gravity=Gravity.CENTER_VERTICAL
        importantForAutofill=IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        filters=arrayOf(InputFilter.LengthFilter(4000));inputType=InputType.TYPE_CLASS_TEXT
        imeOptions=EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setOnClickListener {act(DockAction.INPUT)}
        setOnFocusChangeListener { _,_ -> updateField() }
        setOnEditorActionListener { _,id,event ->
            if(id==EditorInfo.IME_ACTION_SEND || event?.keyCode==KeyEvent.KEYCODE_ENTER){
                if(state.canSubmitFromKeyboard && canSend() && (event==null || event.action==KeyEvent.ACTION_UP))
                    act(DockAction.SEND)
                true
            } else false
        }
        // Only the send action's visibility depends on draft text. Rewriting
        // accessibility labels for all controls on every keystroke is redundant.
        doAfterTextChanged {send.show(canSend());changed()}
    }
    private fun canSend():Boolean=!input.text.isNullOrBlank() && !state.voiceSetup && !state.listening &&
        (!state.working || state.control)
    private fun buttons(){
        send.show(canSend())
        mic.show(!state.voiceSetup)
        stop.show(state.needsStop);smallStop.show(state.needsStop)
        send.contentDescription=when {
            state.confirm && state.freefall -> "确认仅接管当前应用"
            state.confirm -> "确认接管"
            state.control -> "补充指令"
            state.sharing -> "发送提问"
            else -> "带入对话"
        }
        val stopLabel=when {
            state.control -> "立即接回控制权"
            state.sharing -> "停止共享"
            state.listening -> "结束听写"
            else -> "停止"
        }
        stop.contentDescription=stopLabel;smallStop.contentDescription=stopLabel
    }
    private fun updateField() {
        bar.background=box(theme.sunken,8,if(input.hasFocus())theme.accent.opacity(.6f) else theme.hairline)
    }
    private fun refreshTheme(){
        // Sample the existing day/night 1024 px launcher artwork once per theme.
        val iconOptions=BitmapFactory.Options().apply { inSampleSize=if(dp(70)<=256) 4 else 2 }
        launcher.setImageBitmap(BitmapFactory.decodeResource(resources,ai.sol.next.R.drawable.codex_go,iconOptions))
        panel.background=box(theme.surface,14)
        badge.background=box(theme.surface,22)
        tools.background=box(theme.sunken,10)
        answer.background=box(theme.sunken,10)
        for(view in listOf(caption,title,answer,share,control,screens,read))view.setTextColor(theme.ink)
        for(view in listOf(label,status,close))view.setTextColor(theme.ink2)
        input.setTextColor(theme.ink);input.setHintTextColor(theme.ink2)
        input.textCursorDrawable=GradientDrawable().apply {setColor(theme.accent);setSize(dp(2),dp(15))}
        freefall.setTextColor(theme.ink)
        freefall.background=RippleDrawable(android.content.res.ColorStateList.valueOf(theme.accent.opacity(.28f)),
            box(theme.accent.opacity(.13f),7,theme.accent.opacity(.52f)),null)
        updateField()
    }
    init {
        setPadding(dp(6),dp(6),dp(6),dp(8))
        compact.addView(launcher,cell(70,70))
        badge.addView(dot,cell(6,6).apply {rightMargin=dp(7)})
        badge.addView(caption);badge.addView(smallStop,cell(40,40))
        compact.addView(badge,LinearLayout.LayoutParams(wrap,dp(40)).apply {topMargin=-dp(4)})
        addView(compact,LayoutParams(wrap,wrap,Gravity.CENTER_HORIZONTAL))
        header.addView(title,weight(40))
        header.addView(headerDot,cell(6,6));header.addView(label)
        header.addView(read,cell(42,42));header.addView(stop,cell(44,44))
        header.addView(close,cell(40,42));header.addView(fold,cell(34,42))
        panel.addView(header,LinearLayout.LayoutParams(full,dp(44)))
        bar.addView(mic,cell(44,44));bar.addView(input,weight(44));bar.addView(send,cell(44,44))
        panel.addView(bar,LinearLayout.LayoutParams(full,dp(46)))
        panel.addView(status,LinearLayout.LayoutParams(full,wrap))
        tools.addView(share,weight(42));tools.addView(control,weight(42));tools.addView(freefall,weight(42,1.1f))
        tools.addView(screens,weight(42))
        panel.addView(tools,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        panel.addView(extras,LinearLayout.LayoutParams(full,wrap).apply {topMargin=dp(8)})
        addView(panel,LayoutParams(full,wrap))
        refreshTheme()
        bind(state)
    }
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean {
        if(ev.actionMasked==MotionEvent.ACTION_OUTSIDE && state.open){
            act(DockAction.FOLD);return true
        }
        return super.dispatchTouchEvent(ev)
    }
    fun bind(s:DockState) {
        val before=state;state=s
        val night=context.isNight()
        val retint=theme.dark!=night
        if(retint){theme=DockTheme(night);refreshTheme()}
        val phase=s.phase
        dot.bind(theme,phase);headerDot.bind(theme,phase)
        mic.bind(theme,phase);fold.bind(theme,phase);send.bind(theme,phase)
        stop.bind(theme,phase);smallStop.bind(theme,phase)
        compact.show(!s.open);panel.show(s.open)
        if(before.marked!==s.marked)mark.setImageBitmap(s.marked)
        buttons()
        if(!s.open){
            caption.text=s.compactLabel;badge.show(s.compactLabel.isNotEmpty())
            caption.setPadding(0,0,if(s.needsStop)0 else dp(10),0)
            return
        }
        val active=s.listening||s.sharing||s.control||s.speaking
        val notice=s.dockNotice
        val labelText=when {
            s.listening -> "正在听"
            s.control -> "执行中"
            s.voiceSetup -> "语音设置"
            s.confirm -> "等待确认"
            s.working -> "思考中"
            s.speaking -> "朗读中"
            phase==DockPhase.ERROR -> "遇到问题"
            phase==DockPhase.PAUSED -> "已停止"
            s.sharing -> "共享中"
            s.answer.isNotBlank() -> "已回复"
            else -> "就绪"
        }
        headerDot.contentDescription=labelText
        label.text=labelText
        input.hint=when {
            s.control -> "补充指令"
            s.confirm -> "输入要执行的操作"
            active -> "说话或打字"
            else -> "你想做什么？"
        }
        mic.symbol=if(s.listening)"wave" else "mic"
        mic.contentDescription=when {
            s.listening->"结束语音"
            s.sharing&&!s.confirm->"开启连续语音问答"
            else->"语音输入"
        }
        share.text=when {s.voiceSetup->"手机语音";s.sharing->"停止共享";else->"共享屏幕"}
        share.show(!s.control && (!s.confirm || s.voiceSetup))
        control.text=when {s.voiceSetup->"配置模型";s.control->"立即接回";s.confirm->"取消接管";else->"接管主屏"}
        control.setTextColor(if(s.confirm||s.control)theme.cutaway else theme.ink)
        freefall.show(s.showFreefall)
        screens.text=when {s.grid->"收起";s.screens.isEmpty()->"虚拟屏";else->"虚拟屏 "+s.screens.size}
        screens.show(s.showScreenPicker)
        close.show(!s.needsStop && !s.confirm && !s.voiceSetup)
        read.show(s.answer.isNotBlank()&&!s.confirm&&!s.control&&!s.voiceSetup)
        read.text=if(s.speaking)"停读" else "朗读"
        if(answer.text.toString()!=s.answer){answer.text=s.answer;extras.scrollTo(0,0)}
        val withResult=!s.confirm&&!s.control&&!s.voiceSetup&&!s.grid
        answer.show(withResult&&s.answer.isNotBlank())
        mark.show(withResult&&s.marked!=null)
        status.maxLines=if(s.confirm)Int.MAX_VALUE else 3
        status.text=notice;status.show(notice.isNotEmpty())
        val showGrid=s.grid&&s.showScreenPicker
        grid.show(showGrid)
        extras.show(showGrid || (withResult&&(s.answer.isNotBlank()||s.marked!=null)))
        if(showGrid && (retint||!before.grid||before.screens!=s.screens||!before.open)){
            extras.scrollTo(0,0)
            grid.removeAllViews()
            for(group in s.screens.chunked(2))grid.addView(row().apply {
                for(item in group)addView(line("屏 "+item.number+"  ·  "+item.status,13f).apply {
                    setOnClickListener{select(item)}
                },weight(44))
            })
            grid.addView(row().apply {
                addView(action("进入对话",DockAction.CHAT),weight(44))
                addView(action("虚拟屏任务",DockAction.TASK),weight(44))
            })
        }
        if(!before.open && ValueAnimator.areAnimatorsEnabled() && !s.control){
            panel.animate().cancel();panel.alpha=.82f
            panel.animate().alpha(1f).setDuration(180).start()
        } else if(s.control || !ValueAnimator.areAnimatorsEnabled()){
            panel.animate().cancel();panel.alpha=1f
        }
    }
}
