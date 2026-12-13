package ai.sol.next.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

/** Discovers declared text handlers. Nothing is launched until the user confirms a target. */
object SolAppHandoff {
    data class Target(val packageName:String,val activityName:String,val label:String,
                      val mode:SolAppHandoffContract.Mode) {
        val key:String get()="$packageName/$activityName/${mode.name}"
    }
    private fun base(mode:SolAppHandoffContract.Mode)=Intent(when(mode) {
        SolAppHandoffContract.Mode.PROTOCOL->SolAppHandoffContract.ACTION
        SolAppHandoffContract.Mode.PROCESS_TEXT->Intent.ACTION_PROCESS_TEXT
        SolAppHandoffContract.Mode.SHARE->Intent.ACTION_SEND
    }).setType("text/plain")
    fun discover(context:Context):List<Target> {
        val pm=context.packageManager
        return SolAppHandoffContract.Mode.entries.flatMap {mode->
            @Suppress("DEPRECATION")
            val found=if(Build.VERSION.SDK_INT>=33)pm.queryIntentActivities(base(mode),PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                else pm.queryIntentActivities(base(mode),PackageManager.MATCH_DEFAULT_ONLY)
            found.mapNotNull {item->
                val info=item.activityInfo ?: return@mapNotNull null
                if(!info.enabled || !info.exported || !info.applicationInfo.enabled || info.packageName==context.packageName)
                    return@mapNotNull null
                if(!info.permission.isNullOrBlank() && pm.checkPermission(info.permission,context.packageName)!=PackageManager.PERMISSION_GRANTED)
                    return@mapNotNull null
                Target(info.packageName,info.name,item.loadLabel(pm).toString().ifBlank {info.packageName},mode)
            }
        }.distinctBy {it.key}.sortedWith(compareBy({it.label.lowercase(Locale.ROOT)},{it.mode.ordinal},{it.key}))
    }
    fun intent(context:Context,target:Target,text:String,requestId:String):Intent {
        require(SolAppHandoffContract.validText(text))
        require(requestId.isNotBlank())
        check(discover(context).any {it==target}) {"所选应用已不可用，请刷新列表"}
        return base(target.mode).setComponent(ComponentName(target.packageName,target.activityName)).apply {
            when(target.mode) {
                SolAppHandoffContract.Mode.PROTOCOL->{
                    putExtra(SolAppHandoffContract.EXTRA_VERSION,SolAppHandoffContract.VERSION)
                    putExtra(SolAppHandoffContract.EXTRA_ID,requestId)
                    putExtra(SolAppHandoffContract.EXTRA_TEXT,text)
                }
                SolAppHandoffContract.Mode.PROCESS_TEXT->{
                    putExtra(Intent.EXTRA_PROCESS_TEXT,text)
                    putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY,false)
                }
                SolAppHandoffContract.Mode.SHARE->putExtra(Intent.EXTRA_TEXT,text)
            }
        }
    }
}
