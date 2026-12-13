package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.LocalActionRanker
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.FeedBrowse
import ai.sol.next.core.agent.AppEntryMemory
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.personal.SolLocalCipher
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/** Local learning is scoped to an account. Only bounded numeric weights leave RAM, never input values. */
internal class DeviceExecution(private val app:SolNextApp) {
    private class Profile(app:SolNextApp,id:String) {
        val vault=SolLocalCipher("sol_local_actions_v1")
        val file=File(app.noBackupFilesDir,"local-actions-$id.bin")
        val entryFile=File(app.noBackupFilesDir,"local-entries-$id.bin")
        val dirty=Channel<Unit>(Channel.CONFLATED)
        val ranker=LocalActionRanker { dirty.trySend(Unit) }
        val entries=AppEntryMemory {dirty.trySend(Unit)}
        val active=app.appScope.launch(Dispatchers.IO) {
            // Serialization and flash writes never run inside the touch/vision dispatchers.
            for (event in dirty) {
                delay(400)
                while(dirty.tryReceive().isSuccess) Unit
                runCatching {
                    SolLocalCipher.writeBytesAtomically(file,vault.encrypt(Json.encodeToString(ranker.export()).encodeToByteArray()))
                    SolLocalCipher.writeBytesAtomically(entryFile,vault.encrypt(Json.encodeToString(entries.export()).encodeToByteArray()))
                }
            }
        }
        val ready=app.appScope.async(Dispatchers.IO) {
            if(file.isFile) runCatching {
                ranker.restore(Json.decodeFromString(vault.decrypt(file.readBytes()).decodeToString()))
            }.onFailure { dirty.close() }
            if(entryFile.isFile)runCatching {
                entries.restore(Json.decodeFromString(vault.decrypt(entryFile.readBytes()).decodeToString()))
            }
            ranker
        }
    }
    private var owner:String?=null
    private var profile:Profile?=null
    @Synchronized private fun profile(user:String):Profile {
        if(user!=owner) {
            profile?.dirty?.close()
            val id=MessageDigest.getInstance("SHA-256").digest(user.toByteArray()).take(12).joinToString(""){"%02x".format(it)}
            profile=Profile(app,id)
            owner=user
        }
        return checkNotNull(profile)
    }
    suspend fun execute(plan:LocalScreenAgent.Plan, driver:OsDriverPort, opened:String?=null,
                        pinned:Int?=null, gate:suspend()->Boolean, progress:(String)->Unit):LocalScreenAgent.Outcome? {
        val user=app.auth.account.value?.uid.orEmpty()
        val learner=profile(user).ready
        val first=plan.steps.first()
        val pkg=if(first.verb==LocalScreenAgent.Verb.OPEN) {
            val resolved=SolOsAccessibilityService.resolveInstalledPackage(app,first.target,allowPartial=false)?.first
            if(opened!=null && resolved!=null && resolved!=opened) return null
            resolved ?: opened ?: return null
        } else opened
        val ready=learner.await()
        val learned=learnedContext(pkg ?: driver.currentForegroundPackage())
        return withContext(SolAdpfEngine.coreTurboDispatcher) {
            SolAdpfEngine.pulseCpuLoadUp()
            LocalScreenAgent.run(plan,driver,ready,app.settings.currentSensitivePolicy(),pkg,pinned,opened!=null,
                gate={app.auth.account.value?.uid.orEmpty()==user && gate()},learning=learned,step=progress)
        }
    }
    suspend fun learnedContext(pkg:String):AppEntryMemory.Context? {
        val user=app.auth.account.value?.uid.orEmpty()
        val current=profile(user)
        current.ready.await()
        val version=withContext(Dispatchers.IO) {runCatching {
            @Suppress("DEPRECATION") val info=app.packageManager.getPackageInfo(pkg,0)
            "${info.longVersionCode}:${info.lastUpdateTime}"
        }.getOrNull()} ?: return null
        if(app.auth.account.value?.uid.orEmpty()!=user)return null
        return current.entries.context(pkg,version)
    }
    suspend fun browse(request:FeedBrowse.Request,driver:OsDriverPort,opened:String?=null,pinned:Int?=null,
                       gate:suspend()->Boolean,progress:(String)->Unit):LocalScreenAgent.Outcome? {
        val user=app.auth.account.value?.uid.orEmpty()
        suspend fun current()=user==app.auth.account.value?.uid.orEmpty() && gate()
        if(!driver.isConnected() || !current()) return null
        val pkg=when {
            request.app.isBlank() -> opened ?: driver.currentForegroundPackage()
            else -> SolOsAccessibilityService.resolveInstalledPackage(app,request.app,allowPartial=false)?.first
                ?: return LocalScreenAgent.Outcome(false,"无法找到指定应用 ${request.app}。",0)
        }
        if(opened!=null && opened!=pkg) return LocalScreenAgent.Outcome(false,"目标应用已变化。",0)
        if(request.app.isNotBlank() && driver.currentForegroundPackage()!=pkg) {
            val open=LocalScreenAgent.Plan("打开"+request.app,listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,request.app)))
            val result=execute(open,driver,opened,pinned,::current,progress) ?: return null
            if(!result.verified) return result
        }
        return withContext(SolAdpfEngine.coreTurboDispatcher) {
            FeedBrowse.run(request,driver,pkg,pinned,::current,progress)
        }
    }

    suspend fun trainingCount()=profile(app.auth.account.value?.uid.orEmpty()).ready.await().export().observations
}

/** Device budgets leave cores for SurfaceFlinger, IME and input on multi-display runs. */
internal object DeviceBudget {
    data class Budget(val workers:Int,val ocrThreads:Int,val preferXnnpack:Boolean)
    fun select(profile:SolSocProfileEngine.SocProfile,thermal:SolAdpfEngine.ThermalTier,
               displays:Int,game:Boolean):Budget {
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
        return Budget(if(hot||game)1 else if(qcom && !warm && parallel>1)3 else 2,
            minOf(threads,profile.onnxIntraThreads.coerceAtLeast(1)),qcom && profile.preferXnnpack)
    }
    fun current()=select(SolSocProfileEngine.current,SolAdpfEngine.thermalTier.value,
        SolAdpfEngine.activeSlotCount(),SolAdpfEngine.hasReflexOwner())
    fun deviceLabel():String {
        val profile=SolSocProfileEngine.current
        val chip=if(Build.VERSION.SDK_INT>=31) Build.SOC_MODEL else Build.HARDWARE
        val b=current()
        return "${profile.displayName} · $chip · ${profile.vendor.labelZh} · ${SolAdpfEngine.thermalTier.value} · OCR ${b.ocrThreads} 线程"
    }
}
