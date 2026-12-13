package ai.sol.next.bg

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import ai.sol.next.core.hyper.SolAppPlaybookAtlas
import ai.sol.next.os.SolOsAccessibilityService

/** Use only an installed handler in the app the user selected. Never offer a browser/chooser. */
internal object SolSearchLaunch {
    const val PACKAGE_EXTRA = "__sol_search_package__"

    fun intent(context:Context, name:String, pkg:String, query:String):Intent? {
        if(query.isBlank() || query.length>72 ||
            SolOsAccessibilityService.resolveInstalledPackage(context,name,allowPartial=false)?.first!=pkg)return null
        val uri=SolAppPlaybookAtlas.resolveDirectSearchUri(pkg,query)?.let(Uri::parse) ?: return null
        if(uri.scheme in setOf(null,"intent","file","content","http","https"))return null
        val intent=Intent(Intent.ACTION_VIEW,uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent.takeIf { it.resolveActivity(context.packageManager)?.packageName==pkg }
    }

    fun launch(vd:SolVirtualDisplay, intent:Intent):Boolean {
        val pkg=intent.`package` ?: return false
        return vd.startIntent(Intent.ACTION_VIEW,intent.dataString,Bundle().apply { putString(PACKAGE_EXTRA,pkg) })
    }
}
