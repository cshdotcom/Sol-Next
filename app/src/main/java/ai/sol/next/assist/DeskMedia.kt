package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.CircleFlow
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolOnDeviceVisionCortex
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.*
import kotlin.math.roundToInt

/** Explicit, local imports only. A selected file grants no access to other media. */
internal object DeskMedia {
    private suspend fun read(bitmap:Bitmap):String {
        val boxes=withTimeoutOrNull(3500) {
            SolVisionEngine.analyzeOcrBoxes(bitmap,maxSide=1600,highRecall=true).first
        }.orEmpty()
        return boxes.sortedWith(compareBy<OcrBox> { it.topNorm/12 }.thenBy { it.leftNorm })
            .joinToString("\n") { it.text.trim() }.trim().take(24_000)
    }
    suspend fun screen(app:SolNextApp):String {
        val bmp=CircleFlow.externalScreen(app) ?: return ""
        return try { read(bmp) } finally { bmp.recycle() }
    }

    private suspend fun visual(bitmap:Bitmap,t:DeskWords):String=coroutineScope {
        val text=async { read(bitmap).take(490) }
        val scene=withTimeoutOrNull(1400) {
            SolOnDeviceVisionCortex.analyzeFullCortex(bitmap,includeBarcodes=false,timeoutMs=1100)
        }
        val labels=scene?.sceneTags.orEmpty().filter { it.confidencePct>=62 }.take(5)
            .map { if(t.lang=="zh")it.labelZh.ifBlank { it.labelEn } else it.labelEn }
        listOf(labels.joinToString(" · "),SolPrivacyRedactor.redactStrict(text.await()))
            .filter { it.isNotBlank() }.joinToString("\n")
    }

    suspend fun load(app:SolNextApp,uri:Uri,social:Boolean,t:DeskWords):String=withContext(Dispatchers.IO) {
        require(uri.scheme=="content")
        if(app.contentResolver.getType(uri)?.startsWith("video/")==true) {
            require(social)
            val retriever=MediaMetadataRetriever()
            try {
                retriever.setDataSource(app,uri)
                val ms=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    ?.coerceIn(1,86_400_000) ?: return@withContext ""
                val width=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
                val height=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
                val scale=minOf(1.0,800.0/maxOf(1,width,height))
                val lines=mutableListOf<String>()
                for(fraction in listOf(0.1,0.5,0.9)) {
                    currentCoroutineContext().ensureActive()
                    val time=(ms*fraction).toLong()
                    val frame=retriever.getScaledFrameAtTime(time*1000,MediaMetadataRetriever.OPTION_CLOSEST,
                        (width*scale).roundToInt().coerceIn(1,800),(height*scale).roundToInt().coerceIn(1,800)) ?: continue
                    val info=try {visual(frame,t)} finally {frame.recycle()}
                    if(info.isNotEmpty())lines += "${time/1000.0}s · $info"
                }
                lines.joinToString("\n").take(1800)
            } finally {retriever.release()}
        } else {
            val src=ImageDecoder.createSource(app.contentResolver,uri)
            val bmp=ImageDecoder.decodeBitmap(src) { decoder,info,_ ->
                decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                val largest=maxOf(info.size.width,info.size.height)
                val scale=minOf(1.0,(if(social)1200.0 else 1800.0)/largest.coerceAtLeast(1))
                decoder.setTargetSize((info.size.width*scale).roundToInt().coerceAtLeast(1),
                    (info.size.height*scale).roundToInt().coerceAtLeast(1))
            }
            try {if(social)visual(bmp,t) else read(bmp)} finally {bmp.recycle()}
        }
    }
}
