package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.LocalActionRanker
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.FeedBrowse
import ai.sol.next.core.agent.AppEntryMemory
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.agent.ScreenExperience
import ai.sol.next.core.frontier.SolWorldModelEngine
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest

/** A caller-supplied foreground package cannot establish the identity of a requested app.
 * Return a terminal, unverified outcome so another executor cannot continue on that page. */
internal fun openedAppMismatch(opened: String?, resolved: String?, displayId: Int?): LocalScreenAgent.Outcome? {
    if (opened == null && displayId == null) return null
    if (!resolved.isNullOrBlank() && (opened == null || opened == resolved)) return null
    val reason = if (resolved.isNullOrBlank()) "无法确认指定应用已安装或可打开。"
        else "当前页面与指定应用不符。"
    return LocalScreenAgent.Outcome(
        verified = false, reply = reason + "已停止，未在当前应用继续操作。",
        completed = 0, displayId = displayId, canContinue = false,
    )
}

/** Owned by one serial run. Only strict preflight lookups can populate it.
 * A scheduled read or a caller supplying the same package twice has no such proof. */
internal class SeriesPackages(private val installed: (String) -> String?) {
    private val resolved = mutableMapOf<String, String>()

    fun preflight(target: String): String? =
        resolved[target] ?: installed(target)?.takeIf { it.isNotBlank() }?.also { resolved[target] = it }

    fun match(target: String, opened: String?, expected: String?): String? =
        resolved[target]?.takeIf { it == opened && it == expected }
}

/** Local learning is scoped to an account. Only bounded numeric weights leave RAM, never input values. */
internal class DeviceExecution(private val app:SolNextApp) {
    init {
        app.appScope.launch(Dispatchers.IO) {
            // Old records have no account or app version. Sanitize in place but never attribute
            // them to whoever happens to sign in next.
            val legacy=File(app.filesDir,"memory/world_model_v1.json")
            if(legacy.exists() || File("$legacy.bak").exists() || File("$legacy.tmp").exists())
                SolWorldModelEngine(legacy)
        }
    }
    private var owner:String?=null
    @Volatile private var profile:PhoneLearningProfile?=null
    @Synchronized private fun profile(user:String):PhoneLearningProfile {
        if(user!=owner) {
            val old=profile
            old?.retire()
            val id=MessageDigest.getInstance("SHA-256").digest(user.toByteArray()).take(12).joinToString(""){"%02x".format(it)}
            profile=PhoneLearningProfile(app.noBackupFilesDir,id,app.appScope,old?.writer)
            owner=user
        }
        return checkNotNull(profile)
    }
    fun currentProfile()=profile(app.auth.account.value?.uid.orEmpty())

    data class Rehearsal(
        val plan:LocalScreenAgent.Plan?=null,
        val paths:List<SolWorldModelEngine.ShadowPath> = emptyList(),
        val appAvailable:Boolean=false,
    )

    /** Package lookup and a read-only rollout only. Never launch, capture, submit or inject. */
    suspend fun rehearse(input:String,expected:PhoneLearningProfile):Rehearsal = withContext(Dispatchers.IO) {
        val plan=LocalScreenAgent.parse(input) ?: return@withContext Rehearsal()
        val first=plan.steps.first()
        if(first.verb!=LocalScreenAgent.Verb.OPEN || plan.steps.size==1)return@withContext Rehearsal()
        val pkg=runCatching { SolOsAccessibilityService.resolveInstalledPackage(app,first.target,allowPartial=false)?.first }
            .getOrNull() ?: return@withContext Rehearsal(plan)
        if(expected!==currentProfile() || !expected.enabled)return@withContext Rehearsal()
        val paths=learnedContext(pkg)?.experience?.preview(plan).orEmpty()
        if(expected!==currentProfile() || !expected.enabled)return@withContext Rehearsal()
        Rehearsal(plan,paths,true)
    }

    suspend fun sequence(parts:List<LocalScreenAgent.Plan>,driver:OsDriverPort,
                         gate:suspend()->Boolean,progress:(String)->Unit):LocalScreenAgent.Outcome? {
        val owner=app.auth.account.value?.uid
        val thread=app.conversations.activeThread().id
        fun sameSession()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
        suspend fun owns()=sameSession() && gate() && sameSession()
        return LocalScreenAgent.runSequence(parts,
            resolve={ SolOsAccessibilityService.resolveInstalledPackage(app,it,allowPartial=false)?.first },
            policy=app.settings.currentSensitivePolicy(),gate=::owns,progress=progress
        ) { plan,expected,display,step->
            execute(plan,driver,pinned=display,gate={
                owns() && (display==null || app.dualDriver.stillOnDisplay(display))
            },progress=step,expectedPackage=expected)
        }
    }

    suspend fun execute(plan:LocalScreenAgent.Plan, driver:OsDriverPort, opened:String?=null,
                        pinned:Int?=null, gate:suspend()->Boolean, expectedPackage:String?=null,
                        seriesPackages:SeriesPackages?=null,
                        progress:(String)->Unit):LocalScreenAgent.Outcome? {
        val user=app.auth.account.value?.uid.orEmpty()
        val learner=profile(user)
        val first=plan.steps.first()
        val pkg=if(first.verb==LocalScreenAgent.Verb.OPEN) {
            // The strict resolver checks installed packages, OEM names and exact aliases.
            val resolved=seriesPackages?.match(first.target, opened, expectedPackage)
                ?: SolOsAccessibilityService.resolveInstalledPackage(app,first.target,allowPartial=false)?.first
            openedAppMismatch(opened, resolved, pinned)?.let { return it }
            resolved ?: return null
        } else opened
        if(expectedPackage!=null && pkg!=expectedPackage)return null
        // Cold starts may still be restoring / retiring an encrypted account profile.
        // A deterministic command can run without learned weights or writes to that profile.
        if(app.auth.account.value?.uid.orEmpty()!=user || profile!==learner)return null
        val useLearning=learner.ready.isCompleted && !learner.ready.isCancelled && learner.enabled
        val ready=if(useLearning) learner.ranker else LocalActionRanker()
        val learned=if(useLearning) learnedContext(pkg ?: driver.currentForegroundPackage()) else null
        return withContext(SolAdpfEngine.coreTurboDispatcher) {
            SolAdpfEngine.pulseCpuLoadUp()
            LocalScreenAgent.run(plan,driver,ready,app.settings.currentSensitivePolicy(),pkg,pinned,opened!=null,
                gate={gate() && app.auth.account.value?.uid.orEmpty()==user},learning=learned,step=progress)
        }
    }
    suspend fun learnedContext(pkg:String):AppEntryMemory.Context? {
        val user=app.auth.account.value?.uid.orEmpty()
        val current=profile(user)
        if(pkg.isBlank() || !current.ready.isCompleted || current.ready.isCancelled || !current.enabled || current!==profile)return null
        val version=withContext(Dispatchers.IO) {runCatching {
            @Suppress("DEPRECATION") val info=app.packageManager.getPackageInfo(pkg,0)
            "${info.longVersionCode}:${info.lastUpdateTime}"
        }.getOrNull()} ?: return null
        if(app.auth.account.value?.uid.orEmpty()!=user)return null
        if(!current.enabled || profile!==current)return null
        val entries=current.entries
        val experience=ScreenExperience(current.model,pkg,version) {
            current===profile && current.entries===entries && user==app.auth.account.value?.uid.orEmpty()
        }
        return entries.context(pkg,version,experience)
    }
    suspend fun browse(request:FeedBrowse.Request,driver:OsDriverPort,opened:String?=null,pinned:Int?=null,
                       gate:suspend()->Boolean,progress:(String)->Unit):LocalScreenAgent.Outcome {
        val user=app.auth.account.value?.uid.orEmpty()
        suspend fun current()=user==app.auth.account.value?.uid.orEmpty() && gate()
        if(!driver.isConnected() || !current()) return LocalScreenAgent.Outcome(false,"屏幕未连接或任务已切换，未开始浏览。",0)
        val pkg=when {
            request.app.isBlank() -> opened ?: driver.currentForegroundPackage()
            else -> SolOsAccessibilityService.resolveInstalledPackage(app,request.app,allowPartial=false)?.first
                ?: return LocalScreenAgent.Outcome(false,"无法找到指定应用 ${request.app}。",0)
        }
        if(opened!=null && opened!=pkg) return LocalScreenAgent.Outcome(false,"目标应用已变化。",0)
        if(request.app.isNotBlank() && driver.currentForegroundPackage()!=pkg) {
            val open=LocalScreenAgent.Plan("打开"+request.app,listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,request.app)))
            val result=execute(open,driver,opened,pinned,::current,progress=progress)
                ?: return LocalScreenAgent.Outcome(false,"未能核实目标应用已打开，已停止浏览。",0)
            if(!result.verified) return result
        }
        return withContext(SolAdpfEngine.coreTurboDispatcher) {
            FeedBrowse.run(request,driver,pkg,pinned,::current,progress)
        }
    }

    suspend fun trainingCount():Long {
        val current=currentProfile()
        current.ready.await()
        return if(current===profile && current.enabled)current.ranker.export().observations else 0
    }
}

/** Device budgets leave cores for SurfaceFlinger, IME and input on multi-display runs. */
internal object DeviceBudget {
    data class Budget(val workers:Int,val ocrThreads:Int,val preferXnnpack:Boolean)
    fun select(profile:SolSocProfileEngine.SocProfile,thermal:SolAdpfEngine.ThermalTier,
               displays:Int,game:Boolean,cores:Int=8):Budget {
        val qcom=profile.vendor==SolSocProfileEngine.Vendor.QUALCOMM_SNAPDRAGON
        val hot=thermal==SolAdpfEngine.ThermalTier.SEVERE_THROTTLED
        val warm=thermal==SolAdpfEngine.ThermalTier.WARM_EFFICIENCY
        val parallel=displays.coerceIn(1,4)
        val threads=when {
            hot -> 1
            warm || game || parallel>=3 -> 2
            qcom && profile.isAllBigCore && parallel==1 -> 5
            qcom -> 4
            else -> 3
        }
        val cpu = ComputePlan.select(cores, thermal).cpu
        val workers = when {
            hot || game || warm -> 1
            qcom && parallel > 1 -> 3
            else -> 2
        }
        return Budget(minOf(workers, cpu), minOf(threads, profile.onnxIntraThreads.coerceAtLeast(1), cpu),
            qcom && profile.preferXnnpack)
    }
    fun current()=select(SolSocProfileEngine.current,SolAdpfEngine.thermalTier.value,
        SolAdpfEngine.activeSlotCount(),SolAdpfEngine.hasReflexOwner(),SolAdpfEngine.cpuCores)
    fun deviceLabel():String {
        val profile=SolSocProfileEngine.current
        val chip=if(Build.VERSION.SDK_INT>=31) Build.SOC_MODEL else Build.HARDWARE
        val b=current()
        return "${profile.displayName} · $chip · ${profile.vendor.labelZh} · ${SolAdpfEngine.thermalTier.value} · OCR ${b.ocrThreads} 线程"
    }
}
