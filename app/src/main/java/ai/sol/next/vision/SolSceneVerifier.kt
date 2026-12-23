package ai.sol.next.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale

/** Optional corroboration only. This classifier does not return actionable handles or coordinates. */
object SolSceneVerifier {
    private const val SIZE=224
    private const val AREA=SIZE*SIZE
    private const val IDLE_RELEASE_MS = 60_000L
    private val unit=Mutex()
    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastUsedAtMs = 0L
    @Volatile private var idleReaper: Job? = null
    private val mean=floatArrayOf(.48145466f,.4578275f,.40821073f)
    private val scale=floatArrayOf(.26862954f,.26130258f,.27577711f)
    private class Encoder(context:Context) {
        val names=context.assets.open("concepts.txt").bufferedReader().use { it.readLines() }
        val vectors=FloatArray(names.size*512)
        val env=OrtEnvironment.getEnvironment().also { env -> env.setTelemetry(false) }
        // Serialized by unit. Reuse scratch storage and compare the exact input to the encoder.
        val input = Bitmap.createBitmap(SIZE,SIZE,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(input)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val rgba = ByteBuffer.allocate(AREA*4).order(ByteOrder.nativeOrder())
        val pixels = IntArray(AREA)
        val normalized = FloatArray(AREA*3)
        val vector = FloatArray(512)
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        var lastDigest:ByteArray?=null
        var lastMatch:Match?=null
        var validThrough=0L
        val session:OrtSession
        init {
            val data=context.assets.open("concepts.f32").use {it.readBytes()}
            require(data.size==vectors.size*4)
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vectors)
            session=OrtSession.SessionOptions().use { options->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                options.addConfigEntry("session.intra_op.allow_spinning","0")
                options.addConfigEntry("session.inter_op.allow_spinning","0")
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                context.assets.open("tinyclip.onnx").use {env.createSession(it.readBytes(),options)}
            }
        }
    }
    @Volatile private var encoder:Encoder?=null
    data class Match(val concept:String,val similarity:Float,val margin:Float)

    private fun scheduleIdleRelease() {
        lastUsedAtMs = android.os.SystemClock.elapsedRealtime()
        idleReaper?.cancel()
        idleReaper = idleScope.launch {
            delay(IDLE_RELEASE_MS)
            val elapsed = android.os.SystemClock.elapsedRealtime() - lastUsedAtMs
            if (elapsed >= IDLE_RELEASE_MS && unit.tryLock()) {
                try {
                    if (android.os.SystemClock.elapsedRealtime() - lastUsedAtMs >= IDLE_RELEASE_MS) {
                        closeLocked()
                    }
                } finally {
                    unit.unlock()
                }
            }
        }
    }

    private fun closeLocked() {
        val current = encoder ?: return
        encoder = null
        runCatching { current.session.close() }
        runCatching { if (!current.input.isRecycled) current.input.recycle() }
    }

    fun close() {
        idleReaper?.cancel()
        idleReaper = null
        if (unit.tryLock()) {
            try {
                closeLocked()
            } finally {
                unit.unlock()
            }
        } else {
            idleScope.launch {
                unit.lock()
                try {
                    closeLocked()
                } finally {
                    unit.unlock()
                }
            }
        }
    }

    /** No backlog when calls overlap. A result can only be consumed by the request for its own bitmap. */
    suspend fun observe(context:Context,source:Bitmap):Match?=withContext(ai.sol.next.os.SolWorkQueues.sceneAnalysis) {
        if(source.isRecycled || source.width<64 || source.height<64 || !unit.tryLock())return@withContext null
        try {
            val e=encoder ?: Encoder(context.applicationContext).also { encoder=it }
            ensureActive()
            val edge=minOf(source.width,source.height)
            val x=(source.width-edge)/2
            val y=(source.height-edge)/2
            val pixels=e.pixels
            e.input.eraseColor(android.graphics.Color.TRANSPARENT)
            e.canvas.drawBitmap(source,Rect(x,y,x+edge,y+edge),Rect(0,0,SIZE,SIZE),e.paint)
            e.input.getPixels(pixels,0,SIZE,0,0,SIZE,SIZE)
            e.rgba.clear()
            e.rgba.asIntBuffer().put(pixels)
            val digest=e.sha.digest(e.rgba.array())
            val now=android.os.SystemClock.elapsedRealtime()
            if(now<=e.validThrough && digest.contentEquals(e.lastDigest) && e.lastMatch!=null) {
                ensureActive()
                return@withContext e.lastMatch
            }
            val dest=e.normalized
            for(i in pixels.indices) {
                val v=pixels[i]
                dest[i]=(((v ushr 16) and 255)/255f-mean[0])/scale[0]
                dest[i+AREA]=(((v ushr 8) and 255)/255f-mean[1])/scale[1]
                dest[i+2*AREA]=((v and 255)/255f-mean[2])/scale[2]
            }
            ensureActive()
            val z=e.vector
            OnnxTensor.createTensor(e.env,FloatBuffer.wrap(dest),longArrayOf(1,3,224,224)).use { t->
                e.session.run(mapOf("pixels" to t)).use { result ->
                    (result[0] as OnnxTensor).floatBuffer.get(z)
                }
            }
            var first=-1f;var second=-1f;var best=-1
            for(k in e.names.indices) {
                var dot=0f
                for(i in z.indices)dot+=e.vectors[k*512+i]*z[i]
                if(dot>first) { second=first;first=dot;best=k } else if(dot>second)second=dot
            }
            ensureActive()
            if(best<0 || !first.isFinite())null else Match(e.names[best],first,first-second).also { result ->
                e.lastDigest=digest;e.lastMatch=result;e.validThrough=now+2_000L
            }
        } catch(c:CancellationException){throw c}
          catch(_:Exception){null}
          catch(_:LinkageError){null}
          finally {
              try {
                  encoder?.let { it.input.eraseColor(android.graphics.Color.TRANSPARENT);it.pixels.fill(0)
                      it.rgba.array().fill(0);it.normalized.fill(0f);it.vector.fill(0f) }
              } finally {
                  unit.unlock()
                  if (encoder != null) scheduleIdleRelease()
              }
          }
    }

    fun agreed(match:Match?,labels:List<String>,ocrCount:Int):String {
        if(match==null || match.similarity<.26f || match.margin<.032f || ocrCount>=4) return ""
        val tokens=match.concept.lowercase(Locale.ROOT).split(' ').filter { it.length>=3 && it !in generic }
        val seen=labels.map {it.lowercase(Locale.ROOT).trim()}.filter {it.length>=3}.toSet()
        val supported=tokens.filter {it in seen}
        if(supported.isEmpty())return ""
        // Only report the overlapping terms. Do not imply that the entire generated hypothesis was verified.
        return "Visual context agreed by local image encoders (non-actionable): "+supported.distinct().joinToString(", ")
    }
    private val generic=setOf("the","and","with","screen","photo","photograph","image","app","game","object","video","picture","view","page","text","white","black","computer")
}
