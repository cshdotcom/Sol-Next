package ai.sol.next.os

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import java.io.ByteArrayOutputStream

internal data class CapsuleDraftTarget(val owner:String,val slot:String?,val key:String?,val question:String?,val turn:String?=null)
internal object CapsuleDraftPolicy {
    fun sameTarget(before:CapsuleDraftTarget,after:CapsuleDraftTarget)=before==after
    fun previewDelay(visible:Boolean,changed:Boolean,powerSave:Boolean)=when {
        !visible -> 750L
        powerSave -> 500L
        changed -> 120L
        else -> 350L
    }
}

/** Reads only a URI already accessible to this process. Never requests or persists a new grant. */
internal object CapsuleDrop {
    data class Content(val text:String,val bitmap:Bitmap?)
    fun read(context:Context,clip:ClipData):Content {
        require(clip.itemCount in 1..8) { "too_many" }
        val texts=mutableListOf<String>();var image:Bitmap?=null
        try {
            for(i in 0 until clip.itemCount) {
                val item=clip.getItemAt(i)
                item.text?.toString()?.takeIf {it.isNotBlank()}?.let {texts+=it}
                val uri=item.uri ?: continue
                require(uri.scheme=="content") { "share_required" }
                val granted=context.checkUriPermission(uri,Process.myPid(),Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)==PackageManager.PERMISSION_GRANTED
                val own=context.packageManager.resolveContentProvider(uri.authority.orEmpty(),0)?.applicationInfo?.uid==Process.myUid()
                require(granted || own) { "share_required" }
                require(context.contentResolver.getType(uri)?.startsWith("image/")==true && image==null) { "image_only" }
                val bytes=context.contentResolver.openInputStream(uri)?.use { input ->
                    val out=ByteArrayOutputStream();val buffer=ByteArray(16384)
                    while(true) { val n=input.read(buffer);if(n<0)break;require(out.size()+n<=8*1024*1024){"too_large"};out.write(buffer,0,n) }
                    out.toByteArray()
                } ?: error("share_required")
                val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                require(bounds.outWidth in 1..32768 && bounds.outHeight in 1..32768){"image_invalid"}
                var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/sample>1280)sample*=2
                image=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply{inSampleSize=sample}) ?: error("image_invalid")
            }
            val text=texts.joinToString("\n");require(text.length<=12000){"too_large"}
            require(text.isNotBlank() || image!=null){"empty"}
            return Content(text,image)
        } catch(e:Exception) {image?.recycle();throw e}
    }
}
