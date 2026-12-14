package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.TouchFit
import android.os.Build
import android.util.AtomicFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Only calibration residuals and fitted coefficients live here, never screen content or task taps. */
class TouchCalibration(private val app:SolNextApp) {
    private val root=File(app.noBackupFilesDir,"touch-v1")
    private val cache=ConcurrentHashMap<String,TouchFit.Report>()
    private val absent=ConcurrentHashMap.newKeySet<String>()
    private val profile=ThreadLocal<Pair<String,String>>()
    private val digest=ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val valid=Regex("[a-f0-9]{24}-[a-f0-9]{32}")
    fun key(displayId:Int,width:Int,height:Int,rotation:Int,kind:String):String {
        val owner=app.archiveOwnerKey()
        val d=app.resources.displayMetrics.densityDpi
        val label="$owner/$displayId/$width/$height/$rotation/$d/$kind"
        profile.get()?.let { if(it.first==label)return it.second }
        val id=owner+"-"+digest.get().digest((Build.FINGERPRINT+"/"+label).toByteArray()).take(16)
            .joinToString(""){"%02x".format(it)}
        profile.set(label to id)
        return id
    }
    private fun matches(key:String)=key.startsWith(app.archiveOwnerKey()+"-") && valid.matches(key)
    private fun file(key:String)=AtomicFile(File(root,key+".json"))
    @Synchronized private fun load(key:String):TouchFit.Report? {
        if(!matches(key) || key in absent)return null
        cache[key]?.let{return it}
        val fit=runCatching { Json.decodeFromString<TouchFit.Report>(file(key).readFully().decodeToString()) }
            .getOrNull()?.takeIf { it.accepted && it.before.isFinite() && it.after.isFinite() && it.after<it.before }
        if(fit==null)absent.add(key) else cache[key]=fit
        return fit
    }
    internal fun active(key:String):TouchFit.Report? {
        if(!key.startsWith(app.archiveOwnerKey()+"-") || key in absent)return null
        return cache[key] ?: load(key)
    }
    fun has(key:String)=matches(key) && (cache[key]!=null || key !in absent && load(key)!=null)
    fun measure(key:String,samples:List<TouchFit.Sample>,density:Float):TouchFit.Report {
        require(matches(key))
        val next=TouchFit.fit(samples,density)
        if(!next.accepted)return next
        val old=load(key) ?: return next
        val held=samples.filterIndexed { index,_->(index+1)%4==0 }
        val errors=held.map { sample->
            val (x,y)=TouchFit.correct(old,sample.x,sample.y)
            kotlin.math.hypot((x-sample.targetX).toDouble(),(y-sample.targetY).toDouble())
        }
        val baseline=kotlin.math.sqrt(errors.sumOf {it*it}/errors.size)
        val maxSlack=kotlin.math.max(0.5,0.25*density.coerceIn(0.5f,8f).toDouble())
        return if(next.after<baseline && next.maxAfter<=errors.max()+maxSlack)
            next.copy(before=baseline,maxBefore=errors.max())
        else next.copy(accepted=false,before=baseline,after=baseline,maxBefore=errors.max(),
            maxAfter=errors.max(),reason="existing_profile_better")
    }
    @Synchronized fun save(key:String,report:TouchFit.Report):Boolean {
        if(!matches(key) || !report.accepted || !report.before.isFinite() ||
            !report.after.isFinite() || report.after>=report.before)return false
        return runCatching {
            val bytes=Json.encodeToString(report).toByteArray()
            root.mkdirs()
            val dest=file(key)
            val stream=dest.startWrite()
            try { stream.write(bytes);dest.finishWrite(stream) }
            catch(e:Exception){dest.failWrite(stream);throw e}
            cache[key]=report
            absent.remove(key)
            true
        }.getOrDefault(false)
    }
    @Synchronized fun reset(key:String) {
        if(!matches(key))return
        file(key).delete()
        cache.remove(key)
        absent.add(key)
    }
    fun correct(key:String,x:Float,y:Float):Pair<Float,Float> {
        if(!key.startsWith(app.archiveOwnerKey()+"-") || key in absent)return x to y
        val fit=cache[key] ?: load(key) ?: return x to y
        val corrected=TouchFit.correct(fit,x,y)
        return if(corrected.first.isFinite() && corrected.second.isFinite())corrected else x to y
    }
    fun forInjection(display:Int,width:Int,height:Int,rotation:Int,x:Float,y:Float):Pair<Float,Float> {
        val (tx,ty)=correct(key(display,width,height,rotation,"accessibility"),x,y)
        val max=TouchAdaptationPolicy.maxShiftPx(app.resources.displayMetrics.density)
        if(tx !in 1f..(width-1f) || ty !in 1f..(height-1f) || kotlin.math.hypot(tx-x,ty-y)>max)return x to y
        return tx to ty
    }
}
