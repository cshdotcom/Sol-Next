package ai.sol.next.vision

import android.content.Context
import android.graphics.Bitmap
import com.google.common.util.concurrent.ListenableFuture
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.imagedescription.ImageDescription
import com.google.mlkit.genai.imagedescription.ImageDescriberOptions
import com.google.mlkit.genai.imagedescription.ImageDescriptionRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/** Optional explicit photo description on an already provisioned system model. Never used by touch dispatch. */
object SolSystemCaption {
    private val active=Mutex()
    private val direct=Executor { it.run() }

    suspend fun describe(context:Context,bitmap:Bitmap):String? {
        if(bitmap.isRecycled || !active.tryLock())return null
        try {
            return withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val client=runCatching {
                    ImageDescription.getClient(ImageDescriberOptions.builder(context.applicationContext).build())
                }.getOrNull() ?: return@withContext null
                try {
                    val status=withTimeoutOrNull(1200L) { client.checkFeatureStatus().awaitOwned() }
                    if(status!=FeatureStatus.AVAILABLE || bitmap.isRecycled)return@withContext null
                    currentCoroutineContext().ensureActive()
                    val scale=minOf(1f,1024f/maxOf(bitmap.width,bitmap.height))
                    val scaled=if(scale<1f) Bitmap.createScaledBitmap(bitmap,
                        (bitmap.width*scale).roundToInt().coerceAtLeast(1),
                        (bitmap.height*scale).roundToInt().coerceAtLeast(1),true) else bitmap
                    // Own an immutable software copy. Never recycle a bitmap the SDK may still read
                    // after cancellation; normal SDK/GC ownership releases this uncached copy.
                    val owned=try { scaled.copy(Bitmap.Config.ARGB_8888,false) }
                        finally { if(scaled!==bitmap)scaled.recycle() }
                        ?: return@withContext null
                    val request=ImageDescriptionRequest.builder(owned).build()
                    withTimeoutOrNull(6500L) {
                        client.runInference(request).awaitOwned().description.trim().takeIf {it.isNotEmpty()}
                    }
                } catch(cancel:CancellationException) {
                    currentCoroutineContext().ensureActive()
                    null
                } catch(_:Exception) {
                    null
                } finally {
                    runCatching { client.close() }
                }
            }
        } finally { active.unlock() }
    }

    private suspend fun <T> ListenableFuture<T>.awaitOwned():T=suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel(true) }
        addListener({
            if(continuation.isActive) {
                try { continuation.resume(get()) }
                catch(error:Exception) { continuation.resumeWithException(error.cause ?: error) }
            }
        },direct)
    }
}
