package ai.sol.next

import android.app.Activity
import android.app.Instrumentation
import android.graphics.*
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.webkit.*
import ai.sol.next.vision.SolVisionEngine
import ai.sol.next.superapp.SolInteractiveBrowserController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import ai.sol.next.vision.ScreenTiles
import ai.sol.next.os.DeviceBudget
import ai.sol.next.vision.SolPaddleOcrEngine
import ai.sol.next.core.agent.LocalActionRanker
import ai.sol.next.core.agent.LocalScreenAgent

/** Local test apps and a WebView fixture. The two variants run the identical measurement path. */
class KernelProbe : Instrumentation() {
    private var serial=false
    private var timedFeed=false
    private var nativeBridge=false
    private var nativeScreen=false
    private var nativeTimedFeed=false
    private var nativeSerial=false
    private var displayProbe=false
    private var screens = false
    private var local=false
    private var navigation:String?=null
    private var assistantProbe=false
    private var assigned=false
    private var sharedTest=false
    private var consentProbe=false
    private var centerProbe=false
    private var centerRussian=false
    private var codexProbe=false
    private var extensionsProbe=false
    private var integrityProbe=false
    private var termuxProbe=false
    private var sceneProbe=false
    private var workflowProbe=false
    private var touches=false
    private var queueProbe=false
    private var queuePackages:String?=null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        serial=arguments?.getString("serial")=="true"
        timedFeed=arguments?.getString("timedFeed")=="true"
        local = arguments?.getString("local")=="true"
        navigation=arguments?.getString("navigation")
        displayProbe=arguments?.getString("displayProbe")=="true"
        screens = arguments?.getString("screens") == "true"
        assistantProbe=arguments?.getString("assistant")=="true"
        assigned=arguments?.getString("assigned")=="true"
        sharedTest=arguments?.getString("shared")=="true"
        consentProbe=arguments?.getString("consent")=="true"
        workflowProbe=arguments?.getString("workflow")=="true"
        sceneProbe=arguments?.getString("scene")=="true"
        nativeTimedFeed=arguments?.getString("nativeTimedFeed")=="true"
        nativeSerial=arguments?.getString("nativeSerial")=="true"
        nativeScreen=nativeTimedFeed || nativeSerial || arguments?.getString("nativeScreen")=="true"
        nativeBridge=nativeScreen || arguments?.getString("nativeBridge")=="true"
        extensionsProbe=arguments?.getString("extensions")=="true"
        integrityProbe=arguments?.getString("integrity")=="true"
        termuxProbe=arguments?.getString("termux")=="true"
        codexProbe=arguments?.getString("codex")=="true"
        centerRussian=arguments?.getString("centerRussian")=="true"
        centerProbe=centerRussian || arguments?.getString("center")=="true"
        touches=arguments?.getString("touches")=="true"
        queueProbe=arguments?.getString("queue")=="true"
        queuePackages=arguments?.getString("packages")
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val test = runCatching { runBlocking {
            check(targetContext.packageName in setOf("ai.sol.next.coretest","ai.sol.next.corebase"))
            val app = targetContext.applicationContext as SolNextApp
            if(serial) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi() && app.auth.account.value==null)
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while (!app.bgHelper.connected.value) delay(100) }
                val saved=app.settings.backgroundVirtualDisplay.value
                app.settings.setBackgroundVirtualDisplay(true)
                try {
                    suspend fun measure(label:String,goal:String):Boolean {
                        val waiter=async(start=CoroutineStart.UNDISPATCHED) {
                            withTimeout(30000) { app.session.turnOutcomes.first { it.intent==goal } }
                        }
                        val start=SystemClock.elapsedRealtime()
                        app.session.submitIntent(goal,speakReply=false)
                        val out=waiter.await()
                        result.putLong(label+"Ms",SystemClock.elapsedRealtime()-start)
                        result.putString(label+"Reply",out.reply.takeLast(760))
                        result.putBoolean(label+"Verified",out.verified)
                        result.putString(label+"Foreground",app.dualDriver.currentForegroundPackage())
                        return out.verified
                    }
                    val read=measure("read","打开设置，读取页面")
                    val before=measure("alarm","打开时钟，点击Alarm，确认显示Alarm，读取页面")
                    val timer=measure("timer","打开设置，读取页面，然后打开时钟，点击Timer，确认显示00，读取页面")
                    val roundTrip=measure("roundTrip","打开行程样例，确认显示行程样例，然后打开晴朗样例，确认显示晴朗样例，再打开行程样例，确认显示行程样例")
                    val missing=measure("missing","打开行程样例，确认显示不存在的条目98736，然后打开晴朗样例，读取页面")
                    result.putBoolean("virtual",app.dualDriver.isBackgroundDisplayActive())
                    result.putBoolean("treeReady",app.bgHelper.currentShell()?.isUiAutomationReady()==true)
                    check(read && before && timer && roundTrip && !missing && app.dualDriver.isBackgroundDisplayActive())
                    check(result.getBoolean("treeReady"))
                    check("已点击 Timer" in result.getString("timerReply").orEmpty())
                    check(result.getString("roundTripReply").orEmpty().contains("@晴朗样例"))
                    check(result.getString("timerForeground")=="com.google.android.deskclock" &&
                        result.getString("timerReply").orEmpty().contains("00"))
                    check(result.getString("roundTripForeground")=="dev.solqa.tripfixture" &&
                        result.getString("missingForeground")=="dev.solqa.tripfixture")
                } finally { app.settings.setBackgroundVirtualDisplay(saved) }
                return@runBlocking
            }
            if(timedFeed) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi() && app.auth.account.value==null)
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while (!app.bgHelper.connected.value) delay(100) }
                val saved=app.settings.backgroundVirtualDisplay.value
                app.settings.setBackgroundVirtualDisplay(true)
                try {
                    val previous="打开行程样例刷六个短视频，每条四秒"
                    val goal="打开晴朗样例刷三个短视频，每个视频刷三秒钟"
                    check(ai.sol.next.core.graph.UnifiedInput.standaloneFeed(goal))
                    val old=async(start=CoroutineStart.UNDISPATCHED) {
                        withTimeout(16000L){app.session.turnOutcomes.first { it.intent==previous }}
                    }
                    app.session.submitIntent(previous,speakReply=false)
                    withTimeout(12000L) {
                        app.session.liveTurn.first { it!=null && it.active && it.streamedReply.contains("1/6") }
                    }
                    check(app.session.replacesCurrentWithFeed(goal))
                    result.putString("priorApp",app.dualDriver.currentForegroundPackage())
                    val done=async(start=CoroutineStart.UNDISPATCHED) {
                        withTimeout(30000L) { app.session.turnOutcomes.first { it.intent==goal } }
                    }
                    val start=SystemClock.elapsedRealtime()
                    app.session.steerCurrent(goal)
                    result.putBoolean("priorVerified",old.await().verified)
                    val outcome=done.await()
                    result.putLong("duration",SystemClock.elapsedRealtime()-start)
                    result.putString("foreground",app.dualDriver.currentForegroundPackage())
                    result.putString("summary",outcome.reply.take(240))
                    result.putBoolean("verified",outcome.verified)
                    result.putBoolean("virtual",app.dualDriver.isBackgroundDisplayActive())
                    if (!outcome.verified) {
                        val frame=app.dualDriver.captureControlPage()
                        result.putString("diagnostic",frame?.let { s-> "${s.pkg} ${s.displayId} ${s.elements.take(9).map{it.label to it.bounds}}" })
                    }
                    check(!old.await().verified && outcome.verified && app.dualDriver.isBackgroundDisplayActive())
                    check(app.dualDriver.currentForegroundPackage()=="dev.solqa.cardfixture")
                } finally { app.settings.setBackgroundVirtualDisplay(saved) }
                return@runBlocking
            }
            if(displayProbe) {
                result.putAll(DisplayProbe.run(this@KernelProbe,app))
                return@runBlocking
            }
            if(workflowProbe) {
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                result.putAll(WorkflowProbe.run(app))
                return@runBlocking
            }
            if(sceneProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                val verifier=ai.sol.next.vision.SolSceneVerifier
                val bitmap=Bitmap.createBitmap(448,448,Bitmap.Config.ARGB_8888)
                try {
                    val canvas=Canvas(bitmap)
                    val paint=Paint(Paint.ANTI_ALIAS_FLAG)
                    val times=mutableListOf<Long>()
                    for(i in 0 until 31) {
                        canvas.drawColor(Color.WHITE)
                        for(y in 0..7)for(x in 0..7) {
                            paint.color=if((x+y+i)%2==0) Color.DKGRAY else Color.LTGRAY
                            canvas.drawRect(56f*x,56f*y,56f*x+56,56f*y+56,paint)
                        }
                        val start=SystemClock.elapsedRealtimeNanos()
                        val match=checkNotNull(verifier.observe(app,bitmap))
                        times+=(SystemClock.elapsedRealtimeNanos()-start)/1000L
                        check(match.similarity.isFinite() && verifier.agreed(match,emptyList(),0).isEmpty())
                    }
                    val cached=checkNotNull(verifier.observe(app,bitmap))
                    val repeats=List(20) {
                        val t=SystemClock.elapsedRealtimeNanos()
                        check(verifier.observe(app,bitmap)===cached)
                        (SystemClock.elapsedRealtimeNanos()-t)/1000L
                    }
                    result.putLong("unchangedMedianUs",repeats.sorted()[10])
                    bitmap.setPixel(220,220,Color.RED)
                    check(checkNotNull(verifier.observe(app,bitmap))!==cached)
                    result.putBoolean("changedInputMiss",true)
                    val ordered=times.drop(1).sorted()
                    result.putLong("sceneColdUs",times.first())
                    result.putLong("sceneMedianUs",ordered[ordered.size/2])
                    result.putLong("sceneP95Us",ordered[28])
                    val wrong=ai.sol.next.vision.SolSceneVerifier.Match("a shopping app product listing",.43f,.027f)
                    check(verifier.agreed(wrong,listOf("calendar"),12).isEmpty())
                    result.putBoolean("rejectedCalendarConflict",true)
                } finally {bitmap.recycle()}
                return@runBlocking
            }
            if(nativeBridge) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
                if (nativeScreen) {
                    check(app.auth.account.value == null)
                    startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    withTimeout(40000) { while (!app.bgHelper.connected.value) delay(100) }
                }
                result.putAll(ai.sol.next.bridge.SolNativeBridgeProbe.run(app, nativeScreen, nativeTimedFeed, nativeSerial))
                return@runBlocking
            }
            if(extensionsProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
                result.putAll(ai.sol.next.bridge.SolCodexExtensionsProbe.run(app))
                return@runBlocking
            }
            if(integrityProbe) {
                ExecutionIntegrityProbe.run(app, result)
                return@runBlocking
            }
            if(termuxProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                result.putAll(ai.sol.next.bridge.SolTermuxOnDeviceProbe.run(app))
                return@runBlocking
            }
            if(codexProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
                result.putAll(ai.sol.next.bridge.SolCodexPlannerProbe.run(app))
                return@runBlocking
            }
            if(centerProbe) {
                CenterProbe.run(this@KernelProbe,app,result,centerRussian)
                return@runBlocking
            }
            if(consentProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val pool=app.vscreenPool
                val hub=ai.sol.next.interaction.SolTaskInteractionHub
                val saved=app.settings.backgroundVirtualDisplay.value
                val options=listOf("单屏依次执行","多屏并行执行","取消本次任务")
                val settings="Open com.android.settings; read screen"
                val clock="Open com.google.android.deskclock; read screen"
                val failure="Open com.google.android.documentsui; tap SolMissingProbeZZZ; read screen"
                val appIndex=ai.sol.next.bg.DeviceAppIndex(app)
                suspend fun cleanScreens() {
                    pool.closeAll()
                    withTimeout(5000) { pool.snapshot.first { it.slots.isEmpty() } }
                    delay(150)
                }
                fun displayIds()=app.getSystemService(android.hardware.display.DisplayManager::class.java)
                    .displays.map { it.displayId }.toSet()
                try {
                    app.settings.setBackgroundVirtualDisplay(true)
                    val scenarios=listOf("single" to listOf(settings,clock),
                        "partial" to listOf(settings,clock,failure),"cancel" to listOf(settings,clock),
                        "singleFailure" to listOf(failure,clock,settings),"timeout" to listOf(settings,clock))
                    for((name,tasks) in scenarios) {
                        cleanScreens()
                        check(hub.pendingPrompts.value.isEmpty())
                        val goal=tasks.joinToString("，同时")
                        withTimeout(5000) { while(appIndex.resolve(goal)?.tasks?.size!=tasks.size) delay(50) }
                        val beforeDisplays=displayIds()
                        val modeIds=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                        val seenDisplays=java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
                        val promptWatcher=launch(start=CoroutineStart.UNDISPATCHED) {
                            hub.pendingPrompts.collect { rows -> rows.filter { it.options.containsAll(options) }.forEach { modeIds+=it.id } }
                        }
                        val screenWatcher=launch(start=CoroutineStart.UNDISPATCHED) {
                            pool.snapshot.collect { frame -> frame.slots.filter { it.displayId>0 }.forEach { seenDisplays+=it.displayId } }
                        }
                        val since=System.currentTimeMillis()
                        val started=SystemClock.elapsedRealtime()
                        val done=async(start=CoroutineStart.UNDISPATCHED) {
                            withTimeout(65000) { app.session.turnOutcomes.first { it.intent==goal } }
                        }
                        try {
                            app.session.submitIntent(goal,speakReply=false)
                            val ask=withTimeout(12000) { hub.activePrompt.first { it?.options?.containsAll(options)==true }!! }
                            check("建议" in ask.question && ("分工" in ask.question || "原因" in ask.question) &&
                                Regex("[1-4一二三四]").containsMatchIn(ask.question)) { "Choice must explain the proposed displays and work" }
                            delay(200)
                            check(!done.isCompleted && pool.snapshot.value.slots.isEmpty() && seenDisplays.isEmpty())
                            check((displayIds()-beforeDisplays).isEmpty()) { "A display was created before the user's mode choice" }
                            result.putBoolean("consentWaitNoScreens_$name",true)
                            check(ask.immediateChoice && !ask.allowFreeText)
                            val notifications=app.getSystemService(android.app.NotificationManager::class.java)
                            val actions=notifications.activeNotifications.mapNotNull { it.notification.actions }
                                .firstOrNull { row -> row.map { it.title.toString() }==options }
                            if (notifications.areNotificationsEnabled()) check(actions!=null) { "Missing choice actions" }
                            when (name) {
                                "timeout" -> Unit
                                "cancel" -> check(hub.cancelPrompt(ask.id,reason="choice_back"))
                                "partial" -> if(actions!=null) {
                                    actions[1].actionIntent.send()
                                    result.putBoolean("notificationParallel",true)
                                } else check(hub.deliverReply(options[1],promptId=ask.id))
                                else -> check(hub.deliverReply(options[0],promptId=ask.id))
                            }
                            val outcome=done.await()
                            result.putLong("consentMs_$name",SystemClock.elapsedRealtime()-started)
                            result.putBoolean("consentVerified_$name",outcome.verified)
                            result.putBoolean("consentPartial_$name",outcome.partial)
                            result.putString("consentError_$name",outcome.error.orEmpty())
                            result.putString("consentReply_$name",outcome.reply.take(4000))
                            result.putString("consentDisplays_$name",seenDisplays.sorted().joinToString())
                            result.putInt("consentPrompts_$name",modeIds.size)
                            check(modeIds.size==1) { "The same logical request asked for execution mode twice" }
                            check(hub.pendingPrompts.value.none { it.id==ask.id })
                            if(name=="cancel") {
                                check(!outcome.verified && !outcome.partial)
                                check(seenDisplays.isEmpty() && pool.snapshot.value.slots.isEmpty())
                            } else {
                                val rows=pool.teamMemory.entries.value.filter { it.at>=since && it.goal in tasks }
                                result.putString("consentTasks_$name",rows.joinToString { "${it.goal}=${it.state}" })
                                check(rows.size==tasks.size && rows.map { it.batch }.distinct().size==1)
                                check(rows.filter { it.goal in listOf(settings,clock) }.all { it.state=="done" })
                                check(outcome.error==null)
                                if(name=="single" || name=="timeout") {
                                    check(outcome.verified && !outcome.partial && seenDisplays.size==1)
                                    if(name=="timeout") check(SystemClock.elapsedRealtime()-started>=30_000)
                                } else {
                                    check(!outcome.verified && outcome.partial)
                                    check(seenDisplays.size==if(name=="singleFailure") 1 else 3)
                                    check(rows.single { it.goal==failure }.state!="done")
                                }
                            }
                            check(!app.session.paused.value)
                        } finally { done.cancel();promptWatcher.cancelAndJoin();screenWatcher.cancelAndJoin() }
                    }
                } finally {
                    app.session.stopCurrent()
                    pool.closeAll()
                    app.settings.setBackgroundVirtualDisplay(saved)
                }
                return@runBlocking
            }
            if(assigned) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val pool=app.vscreenPool
                val packages=listOf("ai.sol.probe.touch","ai.sol.probe.touch2")
                val index=ai.sol.next.bg.DeviceAppIndex(app)
                val goal="打开ai.sol.probe.touch读取页面，同时打开ai.sol.probe.touch2读取页面"
                val plan=withTimeout(5000) {
                    while(index.resolve(goal)==null) delay(50)
                    checkNotNull(index.resolve(goal))
                }
                check(plan.tasks.map { it.pkg }==packages)
                result.putString("bindings",plan.tasks.joinToString { it.pkg })
                try {
                    val batch=withTimeout(30000) { pool.runParallelBatch(plan.tasks.map { it.goal },assignments=plan) {} }
                    result.putString("newApps",batch.joinToString { "${it.appPkg}:${it.displayId}:${it.status} ${it.resultSummary.take(40)}" })
                    check(batch.map { it.appPkg }==packages && batch.map { it.displayId }.distinct().size==2)
                    check(batch.all { it.displayId>0 && it.status=="done" })
                } finally { pool.closeAll() }
                return@runBlocking
            }
            if(sharedTest) {
                check(targetContext.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
                val split=checkNotNull(ai.sol.next.core.graph.SharedLookup.parse("去京东和淘宝上询价"))
                check(split.tasks("显卡")==listOf("打开京东询价显卡","打开淘宝询价显卡"))
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val pool=app.vscreenPool
                val hub=ai.sol.next.interaction.SolTaskInteractionHub
                val saved=app.settings.backgroundVirtualDisplay.value
                var modeReplyJob:Job?=null
                val modeIds=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                val modeOptions=listOf("单屏依次执行","多屏并行执行","取消本次任务")
                try {
                    app.settings.setBackgroundVirtualDisplay(true)
                    val goal="去设置和Chrome查看"
                    check(ai.sol.next.core.graph.SharedLookup.parse(goal)?.apps?.size==2)
                    val done=async(start=CoroutineStart.UNDISPATCHED) {
                        withTimeout(45000) { app.session.turnOutcomes.first { it.intent==goal } }
                    }
                    modeReplyJob=launch(start=CoroutineStart.UNDISPATCHED) {
                        hub.activePrompt.collect { prompt ->
                            if(prompt!=null && prompt.options.containsAll(modeOptions) && modeIds.add(prompt.id)) {
                                check(pool.snapshot.value.slots.isEmpty())
                                check(hub.deliverReply("多屏并行执行",promptId=prompt.id,source="instrumentation"))
                            }
                        }
                    }
                    app.session.submitIntent(goal,speakReply=false)
                    val ask=withTimeout(20000) { hub.activePrompt.first { it!=null && !it.options.containsAll(modeOptions) }!! }
                    val ready=withTimeout(12000) { pool.snapshot.first { s -> s.slots.size==2 && s.slots.all { it.appPkg.isNotBlank() } } }
                    check(ready.slots.map { it.displayId }.distinct().size==2)
                    check(hub.pendingPrompts.value.size==1)
                    check(hub.deliverReply("页面",promptId=ask.id))
                    val outcome=done.await()
                    val views=pool.snapshotStates()
                    result.putString("shared",views.joinToString { "${it.displayId} ${it.task} ${it.status}" })
                    check(views.size==2 && views.all { it.task.endsWith("查看页面") })
                    check(hub.activePrompt.value==null && !app.session.paused.value)
                    result.putBoolean("verified",outcome.verified)
                    result.putBoolean("sharedAnswerResumed",true)
                    result.putInt("sharedModePrompts",modeIds.size)
                    check(modeIds.size==1)
                } finally {
                    modeReplyJob?.cancelAndJoin()
                    pool.closeAll()
                    app.settings.setBackgroundVirtualDisplay(saved)
                }
                return@runBlocking
            }
            if(touches) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val pool=app.vscreenPool
                val packages=listOf("ai.sol.probe.touch","ai.sol.probe.touch2")
                try {
                    val slots=pool.runParallelBatch(packages.map { "Open $it" }) {}
                    result.putString("targets",slots.joinToString { "${it.appPkg}:${it.displayId}:${it.status}" })
                    check(slots.size==2 && slots.zip(packages).all { (slot,pkg)-> slot.status=="done" && slot.appPkg==pkg && slot.displayId>0 })
                    delay(700)
                    val start=SystemClock.elapsedRealtime()
                    for(i in 0 until 64) for((n,slot) in slots.withIndex()){
                        val (w,h)=pool.slotDisplayGeometry(slot.id)
                        val x=if(i<4) (if(i%2==0) 12 else w-13) else 16+((i*197+n*149)%(w-32))
                        val y=if(i<4) (if(i/2==0) 12 else h-13) else 16+((i*283+n*71)%(h-32))
                        android.util.Log.i("SolTouchProbe","expect tap pkg=${slot.appPkg} d=${slot.displayId} i=$i w=$w h=$h x=$x y=$y")
                        check(pool.tapSlot(slot.id,(x+.5f)/w,(y+.5f)/h))
                        delay(12)
                    }
                    result.putLong("tapMs",SystemClock.elapsedRealtime()-start)
                    for((n,slot) in slots.withIndex()) {
                        val (w,h)=pool.slotDisplayGeometry(slot.id)
                        for(i in 0..3) {
                            val x=75+i*39
                            val y=180+i*28
                            val x2=w-1-x
                            val y2=h-1-y
                            android.util.Log.i("SolTouchProbe","expect swipe pkg=${slot.appPkg} d=${slot.displayId} x=$x y=$y x2=$x2 y2=$y2")
                            check(pool.swipeSlot(slot.id,x.toFloat()/(w-1),y.toFloat()/(h-1),x2.toFloat()/(w-1),y2.toFloat()/(h-1)))
                            delay(100)
                        }
                        check(pool.longPressSlot(slot.id,(w/2+.5f)/w,(h/2+.5f)/h,600))
                        delay(180)
                        for (count in listOf(1,2,5)) {
                            for(tick in 0..32) {
                                val state=when(tick){0->0;32->2;else->1}
                                val xs=FloatArray(count){ k-> (k+1f)/(count+1f)+.048f*kotlin.math.sin(tick*Math.PI/16.0).toFloat() }
                                val ys=FloatArray(count){ k-> if(k%2==0) .25f+tick/64f else .75f-tick/64f }
                                if(tick==0 || tick==32) android.util.Log.i("SolTouchProbe","expect stream pkg=${slot.appPkg} d=${slot.displayId} tick=$tick count=$count w=$w h=$h")
                                check(pool.commitSlotMultiTouch(slot.id,IntArray(count){it},xs,ys,IntArray(count){state},count))
                                delay(12)
                            }
                            pool.releaseSlotLiveTouch(slot.id)
                            delay(140)
                        }
                    }
                    delay(800)
                    result.putLong("totalMs",SystemClock.elapsedRealtime()-start)
                } finally { pool.closeAll() }
                return@runBlocking
            }
            if(assistantProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                check(!app.hasConfiguredModelApi()) { "Use the isolated test app without configured model credentials" }
                val connectivity=app.getSystemService(android.net.ConnectivityManager::class.java)
                check(connectivity.activeNetwork==null) { "Disable Wi-Fi and mobile data before this probe" }
                result.putBoolean("offline",true)
                result.putBoolean("hasModel",false)
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                val itinerary="明天从苏州出发去杭州，去杭州灵隐寺玩，然后在那住一晚，然后从杭州回苏州，然后再从苏州去合肥，然后再从合肥回到苏州，然后再从苏州去扬州，然后再从扬州回到苏州，然后再从苏州到宁波，然后再从宁波再到苏州，每个城市住一晚，然后玩的话，扬州到瘦西湖，宁波到天一阁。请规划大交通、小交通、住宿和用餐，小交通用高德 App，大交通用去哪儿 App，只用 App 规划"
                for((index,intent) in listOf("今日安排","查看我的偏好",itinerary).withIndex()) {
                    val start=SystemClock.elapsedRealtime()
                    val pending=async(start=CoroutineStart.UNDISPATCHED) {
                        withTimeout(45000) { app.session.turnOutcomes.first { it.intent==intent } }
                    }
                    app.session.submitIntent(intent,speakReply=false)
                    val outcome=pending.await()
                    result.putLong("assistantMs$index",SystemClock.elapsedRealtime()-start)
                    result.putBoolean("assistantVerified$index",outcome.verified)
                    check(outcome.reply.isNotBlank())
                    if(index==0) check("安排" in outcome.reply || "日程" in outcome.reply)
                    if(index==1) check("偏好" in outcome.reply || "记忆" in outcome.reply)
                    if(index==2) {
                        result.putString("itinerary",outcome.reply.take(6500))
                        check(!outcome.verified) { "Offline planning without app observations must not claim verified completion" }
                        check(listOf("8 段","灵隐寺","天一阁","瘦西湖","待核验","去哪儿","高德").all { it in outcome.reply })
                        check("宁波" in outcome.reply && "苏州" in outcome.reply)
                    }
                }
                check(!app.hasConfiguredModelApi())
                val hub=ai.sol.next.interaction.SolTaskInteractionHub
                val pendingQuestions=(1..2).map { i ->
                    async(start=CoroutineStart.UNDISPATCHED) {
                        hub.awaitUserReply(app,"slot_probe_$i","QA","测试 $i",isAppInForeground={true},timeoutMs=15000L)
                    }
                }
                val first=checkNotNull(hub.activePrompt.value)
                check(first.turnId=="slot_probe_1")
                val independent=async(start=CoroutineStart.UNDISPATCHED) {
                    withTimeout(8000) { app.session.turnOutcomes.first { it.intent=="手机体检" } }
                }
                app.session.submitIntent("手机体检",speakReply=false)
                check(independent.await().verified && pendingQuestions.none { it.isCompleted })
                check(hub.deliverReply("第一条",promptId=first.id))
                check(!hub.deliverReply("过期回复",promptId=first.id))
                val second=checkNotNull(hub.activePrompt.value)
                check(second.turnId=="slot_probe_2" && second.id!=first.id)
                check(hub.deliverReply("第二条",promptId=second.id))
                check(pendingQuestions.awaitAll().map { it.text }==listOf("第一条","第二条"))
                check(hub.activePrompt.value==null)
                result.putBoolean("parallelReplies",true)
                val sample="测试偏好"+java.util.UUID.randomUUID().toString().take(7)
                suspend fun assistant(text:String)=checkNotNull(ai.sol.next.personal.AssistantPreferences.reply(app,text))
                try {
                    check(assistant("记住我的偏好：$sample").contains("已在本机保存"))
                    check(sample in assistant("查看我的偏好"))
                } finally {
                    check(assistant("忘记偏好：$sample").contains("已删除"))
                }
                check(sample !in assistant("查看我的偏好"))
                result.putBoolean("preferenceRoundTrip",true)
                return@runBlocking
            }
            if(queueProbe) {
                check(targetContext.packageName=="ai.sol.next.coretest")
                check(!app.hasConfiguredModelApi())
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val candidates=queuePackages?.split(',')?.map { it.trim() } ?: listOf(
                    "com.android.settings","com.google.android.deskclock","com.google.android.documentsui",
                    "com.google.android.contacts","com.android.chrome","com.google.android.dialer",
                    "com.google.android.calculator","com.android.camera2")
                val apps=candidates.distinct().filter { app.packageManager.getLaunchIntentForPackage(it)!=null }.take(8)
                result.putString("queueApps",apps.joinToString())
                check(apps.size>=5) { "Need at least five installed launchable test apps, or supply -e packages pkg1,pkg2,..." }
                val pool=app.vscreenPool
                val tasks=apps.map { "Open $it" }
                var sawQueued=false
                var maxDisplays=0
                val wallStart=System.currentTimeMillis()
                val start=SystemClock.elapsedRealtime()
                try {
                    val control=ai.sol.next.core.graph.BatchScreenControl()
                    val batch=withTimeout(90000) { pool.runParallelBatch(tasks,control=control) { snapshot ->
                        if(snapshot.any { it.status=="queued" }) control.requestSingle()
                        check(snapshot.map { it.task }==tasks) { "Queue snapshots reordered or lost inputs" }
                        sawQueued=sawQueued || snapshot.any { it.status=="queued" }
                        maxDisplays=maxOf(maxDisplays,snapshot.map { it.displayId }.filter { it>0 }.distinct().size)
                    } }
                    result.putLong("queueMs",SystemClock.elapsedRealtime()-start)
                    result.putString("queueResults",batch.joinToString { "${it.task}:${it.status}:display${it.displayId}" })
                    result.putInt("queueCount",batch.size)
                    result.putInt("queueDistinctDisplays",batch.map { it.displayId }.distinct().size)
                    result.putBoolean("queueObservedWaiting",sawQueued)
                    check(batch.size==tasks.size && batch.map { it.task }==tasks)
                    check(batch.zip(apps).all { (slot,pkg)->slot.status=="done" && slot.appPkg==pkg && slot.displayId>0 })
                    check(sawQueued && maxDisplays in 1..4)
                    val afterSwitch=batch.drop(4).map { it.displayId }.distinct()
                    result.putString("displaysAfterReduction",afterSwitch.joinToString())
                    check(control.single && afterSwitch.size==1)
                    check(batch.map { it.id }.distinct().size<=4) { "The same batch must reuse its freed slots" }
                    val records=pool.teamMemory.entries.value.filter { it.at>=wallStart && it.goal in tasks }
                    result.putInt("queueMemoryRows",records.size)
                    result.putInt("queueGroups",records.map { it.batch }.distinct().size)
                    check(records.size==tasks.size && records.all { it.state=="done" })
                    check(records.map { it.batch }.distinct().size==1)
                } finally { pool.closeAll() }
                return@runBlocking
            }
            if(local) {
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                result.putBoolean("hasModel",app.hasConfiguredModelApi())
                check(!app.hasConfiguredModelApi())
                result.putString("soc", DeviceBudget.deviceLabel())
                val started=SystemClock.elapsedRealtime()
                val status="手机体检"
                val done=async(start=CoroutineStart.UNDISPATCHED) {
                    withTimeout(6000) { app.session.turnOutcomes.first { it.intent==status } }
                }
                app.session.submitIntent(status,speakReply=false)
                val report=done.await()
                result.putLong("statusMs",SystemClock.elapsedRealtime()-started)
                result.putBoolean("statusVerified",report.verified)
                result.putInt("statusLines",report.reply.lines().size)
                check(report.reply.contains("电池") && report.reply.contains("内存"))
                val bitmap=Bitmap.createBitmap(720,400,Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                val initial=ScreenTiles.from(bitmap)
                check(initial.dirty(ScreenTiles.from(bitmap))?.isEmpty()==true)
                bitmap.setPixel(391,135,Color.BLACK)
                val box=ScreenTiles.from(bitmap).dirty(initial)!!
                check(542 in box[0]..box[2] && 337 in box[1]..box[3])
                result.putString("singlePixel",box.joinToString())
                val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize=50f;color=Color.BLACK }
                Canvas(bitmap).drawText("Sol Next 5090",42f,150f,paint)
                val tiny=SolPaddleOcrEngine.recognizeIfReady(bitmap,app)
                check(tiny.any { it.text.contains("5090") })
                result.putBoolean("paddle",true)
                withTimeout(40000) { while(!app.bgHelper.connected.value) delay(100) }
                val pool=app.vscreenPool
                val tasks=listOf("Open com.android.settings, read screen",
                    "Open com.google.android.deskclock, tap Timer, verify 00, read screen")
                val before=app.deviceExecution.trainingCount()
                val start=SystemClock.elapsedRealtime()
                val batch=withTimeout(30000) { pool.runParallelBatch(tasks) {} }
                result.putLong("planMs",SystemClock.elapsedRealtime()-start)
                result.putString("batch",batch.joinToString { "${it.displayId}:${it.status}:${it.resultSummary.take(170)}" })
                val after=app.deviceExecution.trainingCount()
                result.putString("training","$before -> $after")
                delay(800)
                for(slot in batch) {
                    val frame=pool.latestSlotBitmapCopy(slot.id) ?: continue
                    targetContext.openFileOutput("accept-${slot.index}.png",0).use { frame.compress(Bitmap.CompressFormat.PNG,100,it) }
                    frame.recycle()
                }
                pool.closeAll()
                check(batch.size==2 && batch.all { it.status=="done" } && batch[0].displayId!=batch[1].displayId)
                val leases=ai.sol.next.os.SolAdpfEngine.activeSlotCount()
                result.putInt("remainingSlotBoosts",leases)
                check(leases==0)
                val clock=batch[1].resultSummary
                check("已找到" in clock && "00" in clock && "Timer" in clock)
                when (navigation) {
                    "cold" -> check("已点击 Timer" in clock && after==before+1)
                    "repeat" -> check("已在「Timer」页面" in clock && after==before)
                }
                return@runBlocking
            }
            if (screens) {
                startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                withTimeout(30000) { while (!app.bgHelper.connected.value) delay(100) }
                val pool = app.vscreenPool
                val apps = listOf("com.android.settings","com.google.android.deskclock",
                    "com.google.android.documentsui","com.google.android.contacts")
                val batches = mutableListOf<Long>()
                val readyTimes = mutableListOf<Long>()
                var correct = 0
                repeat(5) { i ->
                    val start = SystemClock.elapsedRealtime()
                    val batch=withTimeout(20000) { pool.runParallelBatch(apps.map { "Open $it" }) {} }
                    batches += SystemClock.elapsedRealtime()-start
                    val painted = mutableSetOf<String>()
                    while (painted.size<apps.size && SystemClock.elapsedRealtime()-start<6000L) {
                        for (slot in batch) {
                            if (slot.id in painted) continue
                            val frame = pool.slotLiveFramesFlow(slot.id)?.value ?: continue
                            if (!frame.isRecycled && runCatching {
                                (0..254).map { frame.getPixel((it%15)*frame.width/15,(it/15)*frame.height/17) }.distinct().size>2
                            }.getOrDefault(false)) painted += slot.id
                        }
                        if (painted.size<apps.size) delay(35)
                    }
                    readyTimes += SystemClock.elapsedRealtime()-start
                    val observed=batch.zip(apps).count { (s,p) -> s.status=="done" && s.appPkg==p && s.displayId>0 && s.id in painted }
                    if (batch.map{it.displayId}.distinct().size==4) correct += observed
                    result.putString("round$i",batch.joinToString { "${it.displayId}:${it.status}:${it.appPkg}" }+" paints="+painted.size)
                    if(i==0) delay(1400)
                    pool.closeAll()
                    delay(1300)
                }
                result.putString("returnMs",batches.joinToString())
                result.putString("paintedMs",readyTimes.joinToString())
                result.putInt("correct",correct)
                check(correct==20)
                return@runBlocking
            }
            val bitmap=Bitmap.createBitmap(720,400,Bitmap.Config.ARGB_8888)
            val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.BLACK;textSize=48f }
            val canvas=Canvas(bitmap)
            val times=mutableListOf<Long>()
            var correct=0
            repeat(12) { i ->
                val value=if(i%2==0) "1268" else "1269"
                canvas.drawColor(Color.WHITE)
                canvas.drawText("Sol Next 5090",55f,105f,paint)
                canvas.drawText("商品价格 $value",55f,213f,paint)
                canvas.drawText("Order 8675",55f,325f,paint)
                val t=SystemClock.elapsedRealtimeNanos()
                val text=SolVisionEngine.analyzeOcrBoxes(bitmap).first.joinToString(""){it.text}
                times += (SystemClock.elapsedRealtimeNanos()-t)/1000
                if(text.contains(value)&&text.contains("5090")&&text.contains("8675")) correct++
            }
            result.putInt("ocrCorrect",correct)
            result.putString("ocrUs",times.joinToString())
            bitmap.recycle()

            val browser=SolInteractiveBrowserController()
            val ready=CompletableDeferred<Unit>()
            val wv=withContext(Dispatchers.Main) {
                WebView(app).apply {
                    settings.javaScriptEnabled=true
                    measure(View.MeasureSpec.makeMeasureSpec(960,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1200,View.MeasureSpec.EXACTLY))
                    layout(0,0,960,1200)
                    browser.activeWebView=this
                    webViewClient=object:WebViewClient() {
                        override fun onPageFinished(view:WebView?,url:String?) { ready.complete(Unit) }
                    }
                    loadDataWithBaseURL("https://fixture.invalid/", """
                    <form onsubmit="event.preventDefault();window.sent=(window.sent||0)+1">
                    <input placeholder="Query"><input type="password" value="private-test">
                    <button id="b">Run</button></form><div id="host"></div>
                    <script>document.querySelector('#host').attachShadow({mode:'open'}).innerHTML='<button onclick="window.ok=7">Test</button>'</script>
                    ""","text/html","UTF-8",null)
                }
            }
            try {
                withTimeout(8000) { ready.await() }
                val dom=browser.captureFastDomContext(false)
                result.putBoolean("masked",dom.items.none { it.type=="password"||it.value=="private-test" })
                val search=dom.items.first { it.label=="Query" }
                check(browser.typeRef(search.ref,"5090",true))
                result.putString("submitCount",browser.evaluateJs("window.sent"))
                val shadow=dom.items.firstOrNull { it.label=="Test" }
                result.putBoolean("shadow",shadow!=null && browser.clickRef(shadow.ref) && browser.evaluateJs("window.ok")=="7")
                browser.evaluateJs("document.getElementById('b').textContent='Other'")
                result.putBoolean("staleBlocked",!browser.clickRef(dom.items.first{it.label=="Run"}.ref))
                browser.evaluateJs("""document.body.innerHTML='<button id="a">Inspect</button><button id="b">Inspect</button><button id="next">Confirm</button>';
                    window.selections=0;document.querySelectorAll('button').forEach(b=>b.onclick=()=>window.selections++);true""")
                val old=browser.captureFastDomContext(false)
                val latest=browser.captureFastDomContext(false)
                val target=latest.items.single{it.label=="Confirm"}.ref
                check(browser.clickByText("Inspect",latest.revision).isEmpty())
                check(browser.clickByText("",latest.revision).isEmpty())
                check(browser.clickByText("first_result",latest.revision).isEmpty())
                check(!browser.clickRef(target,old.revision))
                browser.evaluateJs("""let m=document.createElement('div');m.id="mask";m.style.cssText="position:fixed;inset:0;z-index:9999;background:white";document.body.append(m);true""")
                check(!browser.clickRef(target,latest.revision))
                browser.evaluateJs("""document.getElementById("mask").remove();document.getElementById("next").scrollIntoView=function(){this.textContent="Wrong target"};true""")
                check(!browser.clickRef(target,latest.revision))
                check(browser.evaluateJs("window.selections")=="0")
                result.putInt("rejectedBeforeActivation",6)
                browser.evaluateJs("""document.getElementById("next").textContent="Confirm";delete document.getElementById("next").scrollIntoView;true""")
                val finalPage=browser.captureFastDomContext(false)
                check(browser.clickRef(finalPage.items.single{it.label=="Confirm"}.ref,finalPage.revision))
                check(browser.evaluateJs("window.selections")=="1")
                result.putInt("verifiedSingleActivation",1)
                val waits=mutableListOf<Long>()
                repeat(5) {
                    val t=SystemClock.elapsedRealtime()
                    browser.waitForPageSettle()
                    waits+=SystemClock.elapsedRealtime()-t
                }
                result.putString("stableDomMs",waits.joinToString())
                if (app.packageName=="ai.sol.next.coretest") {
                    check(correct==12 && result.getBoolean("masked") && result.getBoolean("shadow") &&
                        result.getBoolean("staleBlocked") && result.getString("submitCount")=="1")
                }
            } finally { withContext(Dispatchers.Main) { wv.destroy() } }
        }}
        test.exceptionOrNull()?.let{result.putString("error",it.stackTraceToString().take(800))}
        finish(if(test.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
    }
}
