package ai.sol.next

import ai.sol.next.canvas.orbit.*
import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.MultiTouchPoint
import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Offline visual regression. Screenshots must be inspected individually, not just the status flags. */
internal object DisplayProbe {
    suspend fun run(probe:Instrumentation,app:SolNextApp):Bundle {
        check(app.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
        check(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null)
        val result=Bundle()
        val activity=probe.startActivitySync(android.content.Intent(app,ai.sol.next.canvas.SolCanvasActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(45000){app.bgHelper.connected.first{it}}
        val previous=app.settings.backgroundVirtualDisplay.value
        app.settings.setBackgroundVirtualDisplay(true)
        val pool=app.vscreenPool
        val view=mutableStateOf("empty")
        val dialog=withContext(Dispatchers.Main){
            val host=ComponentDialog(activity,android.R.style.Theme_Material_Light_NoActionBar)
            val compose=ComposeView(activity)
            compose.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            host.setContentView(compose);host.show()
            host.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
            compose.setContent {
                ai.sol.next.i18n.ProvideSolI18n("zh-CN"){
                    ai.sol.next.ui.theme.SolTheme(dark=false,reduceMotion=true){
                        when(view.value) {
                            "wall" -> SolMultiVirtualScreenWallSheet(app,rememberOrbitPalette(false),{view.value="empty"},{})
                            "pip" -> ai.sol.next.canvas.SolVirtualPhoneOverlay(app)
                            else -> androidx.compose.material3.Text("Sol display test")
                        }
                    }
                }
            }
            host
        }
        suspend fun show(mode:String) {
            withContext(Dispatchers.Main){view.value=mode}
            if(mode=="wall")pool.setWallVisible(true)
        }
        suspend fun capture(name:String,waitMs:Long=800) {
            delay(waitMs)
            val marker=java.io.File(app.filesDir,"display-check-marker")
            marker.writeText(name)
            withTimeout(8_000L){while(marker.exists())delay(24)}
            val states=pool.snapshot.value.slots
            result.putString("screen_$name",states.joinToString {s->
                "${s.displayId} ${s.appPkg} ${pool.slotDisplayGeometry(s.id)} gpu=${pool.slotDirectGpuActiveFlow(s.id)?.value}"
            })
        }
        try {
            val apps=listOf("com.android.settings","com.google.android.deskclock","com.google.android.documentsui","com.android.contacts")
            val slots=withTimeout(35_000){pool.runParallelBatch(apps.map{"Open $it"}){}}
            check(slots.map{it.displayId}.distinct().size==4 && slots.all{it.displayId>0})
            result.putInt("allocated",slots.size)
            show("wall");capture("wall",1550)
            pool.focusSlot(slots[0].id)
            capture("focus0",1300)
            pool.focusSlot(slots[1].id)
            capture("switch1",160);capture("focus1",1100)
            show("empty");delay(650);pool.focusSlot(null);show("wall")
            capture("reopen",1150)
            show("empty");pool.setWallVisible(false);pool.closeAll();delay(1250)
            val status=app.dualDriver.ensureTaskVirtualDisplaySilent(expandWhenReady=true)
            result.putBoolean("single",status.first)
            check(status.first)
            val vd=checkNotNull(app.dualDriver.activeVirtualDisplay())
            check(vd.startApp("com.android.settings"))
            app.session.setVirtualPhoneHidden(false);app.session.setVirtualPhoneExpanded(true)
            show("pip");capture("pip",2200)
            app.session.setVirtualPhoneExpanded(false);capture("mini",850)
            app.session.setVirtualPhoneExpanded(true);capture("restored",1200)
            result.putBoolean("singleGpu",vd.directGpuActive.value)
            result.putString("geometry",vd.viewportFlow.value.toString().take(350))
            if(runCatching{app.packageManager.getApplicationInfo("ai.sol.probe.touch",0)}.isSuccess) {
                check(vd.startApp("ai.sol.probe.touch"))
                delay(1200L)
                val tracks=(0..4).map { i->
                    val start=i*30L
                    val x=140+i*160
                    MultiTouchTrack(x,240,x,770,start,start+450,listOf(
                        MultiTouchPoint(x,240,start),MultiTouchPoint(x+90,490,start+170),
                        MultiTouchPoint(x+90,490,start+215),MultiTouchPoint(x,770,start+450)))
                }
                result.putBoolean("fiveFingerPath",withContext(Dispatchers.IO){vd.injectTimedMultiTouchNorm(tracks)})
                delay(350)
            }
        } finally {
            withContext(NonCancellable+Dispatchers.Main){dialog.dismiss()}
            pool.closeAll();pool.setWallVisible(false)
            app.session.closeVirtualDisplay()
            app.settings.setBackgroundVirtualDisplay(previous)
        }
        return result
    }
}
