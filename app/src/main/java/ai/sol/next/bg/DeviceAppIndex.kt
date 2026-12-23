package ai.sol.next.bg

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.core.graph.UniversalAssignments
import ai.sol.next.os.ComputePool
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Device-local label index. Never serialize installation data or send it to a model. */
internal class DeviceAppIndex(private val app:SolNextApp) {
    @Volatile private var names=emptyMap<String,String>()
    @Volatile private var refreshed=0L
    private val busy=AtomicBoolean()
    // Only speculative label scans use this worker. It retires after 30 seconds idle.
    // Changing the priority of a shared Dispatchers.IO worker would affect unrelated work.
    private val idleScanner by lazy {
        ComputePool(1) { job ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                job.run()
            }, "sol-app-index").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }
    init { if (!BuildConfig.SOL_CODEX_MOBILE) refresh() }

    private fun expired() = refreshed == 0L || SystemClock.elapsedRealtime() - refreshed > 60_000L

    fun preload() {
        if (expired()) refresh(idleScanner)
    }

    private fun refresh(dispatcher: CoroutineDispatcher = Dispatchers.IO) {
        if(!busy.compareAndSet(false,true)) return
        app.appScope.launch(dispatcher) {
            try {
                val pm=app.packageManager
                val unique=linkedMapOf<String,String>()
                val ambiguous=mutableSetOf<String>()
                val launcher=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                @Suppress("DEPRECATION")
                val activities=pm.queryIntentActivities(launcher,0)
                for(entry in activities) {
                    val pkg=entry.activityInfo?.packageName ?: continue
                    if(pkg==app.packageName) continue
                    val label=runCatching { entry.loadLabel(pm).toString().trim() }.getOrNull()
                    for(name in listOfNotNull(pkg,label)) {
                        if(name.length<2 || name in ambiguous) continue
                        val old=unique.put(name,pkg)
                        if(old!=null && old!=pkg) { ambiguous.add(name);unique.remove(name) }
                    }
                }
                names=unique.toMap()
                refreshed=SystemClock.elapsedRealtime()
            } finally { busy.set(false) }
        }
    }
    /** A non-blocking snapshot shared by speech and the composer. No package scans on the UI thread. */
    fun labels():Set<String> {
        if (expired()) refresh()
        return names.keys
    }

    fun resolve(text:String):ai.sol.next.core.graph.AssignmentPlan? {
        if(!UniversalAssignments.candidate(text)) return null
        if (expired()) refresh()
        return UniversalAssignments.plan(text,names)
    }
}
