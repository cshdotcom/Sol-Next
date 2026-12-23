// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.BuildConfig
import ai.sol.next.R
import ai.sol.next.SolNextApp
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

private const val ID = "shareId"
private const val STOP = "ai.sol.next.canvas.STOP_SCREEN_SHARE"
private const val CHANNEL = "solnext-screen-share"
private const val NOTIFICATION = 57438

/** A result is consumed once and belongs to one login, including re-logins of the same user. */
internal class MobileShareConsent<T : Any>(val id: Long, private val owner: Pair<String, Long>) {
    private enum class Stage { CHOOSING, GRANTED, STARTING, LIVE, CLOSED }
    private var stage = Stage.CHOOSING
    private var result: T? = null

    fun valid(ticket: Long, account: Pair<String, Long>?, unlocked: Boolean, controlling: Boolean = false): Boolean =
        id != 0L && ticket == id && account == owner && unlocked && !controlling && stage != Stage.CLOSED

    fun approve(data: T): Boolean {
        if (stage != Stage.CHOOSING) return false
        result = data
        stage = Stage.GRANTED
        return true
    }

    fun consume(): T? {
        if (stage != Stage.GRANTED) return null
        stage = Stage.STARTING
        return result.also { result = null }
    }

    fun publish(): Boolean {
        if (stage != Stage.STARTING) return false
        stage = Stage.LIVE
        return true
    }

    fun close() {
        result = null
        stage = Stage.CLOSED
    }
}

private fun SolNextApp.ownerForShare() = auth.account.value?.takeIf { it.uid.isNotBlank() }
    ?.let { it.uid to it.loggedInAtMs }

private fun Context.canShareNow() =
    getSystemService(PowerManager::class.java)?.isInteractive == true &&
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

/** All ownership changes, including system callbacks, are serialized on the main looper. */
internal object MobileScreenShare {
    private val main = Handler(Looper.getMainLooper())
    private val running = MutableStateFlow(false)
    val active: StateFlow<Boolean> = running.asStateFlow()
    @Volatile private var published = 0L
    val sessionId: Long get() = published

    private class Attempt(val app: SolNextApp, val consent: MobileShareConsent<Intent>) : BroadcastReceiver() {
        val id = consent.id
        var accountWatch: Job? = null
        var controlWatch: Job? = null
        var service: MobileScreenShareService? = null
        val expires = Runnable { finish(id) }
        override fun onReceive(context: Context, intent: Intent) { finish(id) }
    }
    @Volatile private var current: Attempt? = null

    fun request(context: Context) {
        if (!BuildConfig.SOL_CODEX_MOBILE) return
        if (Looper.myLooper() != main.looper) {
            main.post { request(context) }
            return
        }
        if (current != null) return
        val app = context.applicationContext as? SolNextApp ?: return
        val owner = app.ownerForShare() ?: return
        if (!app.canShareNow() || app.screenTakeover.currentTakeoverRunId() != 0L) return
        val id = SystemClock.elapsedRealtimeNanos().coerceAtLeast(1L)
        val attempt = Attempt(app, MobileShareConsent(id, owner))
        current = attempt
        try {
            val off = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(attempt, off, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(attempt, off)
            // A vendor may silently suppress launching the picker from a background context.
            main.postDelayed(attempt.expires, 120_000L)
            attempt.accountWatch = app.appScope.launch(Dispatchers.Main.immediate) {
                app.auth.account.first { it?.uid != owner.first || it.loggedInAtMs != owner.second }
                finish(id)
            }
            if (current !== attempt) return
            attempt.controlWatch = app.appScope.launch(Dispatchers.Main.immediate) {
                app.screenTakeover.takeoverState.first { it.active }
                finish(id)
            }
            if (current !== attempt) return
            val intent = Intent(context, MobileShareConsentActivity::class.java).putExtra(ID, id)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            finish(id)
            Toast.makeText(app, "请在 codex go 中重新发起屏幕共享", Toast.LENGTH_SHORT).show()
        }
    }

    fun stop() {
        val id = current?.id ?: return
        if (Looper.myLooper() == main.looper) finish(id) else main.post { finish(id) }
    }

    internal fun finish(id: Long) {
        val attempt = current?.takeIf { it.id == id } ?: return
        current = null
        published = 0L
        attempt.consent.close()
        main.removeCallbacks(attempt.expires)
        attempt.accountWatch?.cancel()
        attempt.controlWatch?.cancel()
        runCatching { attempt.app.unregisterReceiver(attempt) }
        attempt.service?.shutdown()
        running.value = false
    }

    internal fun consent(id: Long): MobileShareConsent<Intent>? {
        val attempt = current?.takeIf { it.id == id } ?: return null
        if (attempt.consent.valid(id, attempt.app.ownerForShare(), attempt.app.canShareNow(),
                controlling = attempt.app.screenTakeover.currentTakeoverRunId() != 0L)) return attempt.consent
        finish(id)
        return null
    }

    internal fun publish(id: Long, service: MobileScreenShareService) {
        check(consent(id)?.publish() == true)
        val attempt = checkNotNull(current)
        main.removeCallbacks(attempt.expires)
        attempt.service = service
        published = id
        running.value = true
    }

    suspend fun jpeg(): ByteArray? {
        val id = sessionId.takeIf { it != 0L } ?: return null
        return withContext(Dispatchers.Main.immediate) {
            if (consent(id) == null) return@withContext null
            val frame = current?.service?.frame() ?: return@withContext null
            // A logout, lock or revocation during JPEG encoding invalidates the result.
            if (id == sessionId && consent(id) != null) frame else null
        }
    }
}

/** Keep the system result in memory only. The service intent contains just a ticket. */
@Suppress("DEPRECATION")
internal class MobileShareConsentActivity : Activity() {
    private val id get() = intent.getLongExtra(ID, 0L)
    private var handedOff = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (MobileScreenShare.consent(id) == null) return finish()
        if (state != null) return
        try {
            // System default offers single-app sharing on supported devices.
            val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
            startActivityForResult(manager.createScreenCaptureIntent(), 1)
        } catch (_: Exception) {
            MobileScreenShare.finish(id)
            Toast.makeText(this, "系统暂时无法启动屏幕共享", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1) return
        try {
            if (resultCode == RESULT_OK && data != null && MobileScreenShare.consent(id)?.approve(data) == true) {
                val service = Intent(this, MobileScreenShareService::class.java).putExtra(ID, id)
                handedOff = startForegroundService(service) != null
            }
        } catch (_: Exception) {
            Toast.makeText(this, "无法启动屏幕共享服务", Toast.LENGTH_SHORT).show()
        } finally {
            if (!handedOff) MobileScreenShare.finish(id)
            finish()
        }
    }

    override fun onDestroy() {
        if (isFinishing && !handedOff) MobileScreenShare.finish(id)
        super.onDestroy()
    }
}

internal data class MobileShareSize(val width: Int, val height: Int) {
    companion object {
        fun fit(width: Int, height: Int): MobileShareSize {
            require(width > 0 && height > 0)
            val scale = minOf(1.0, 1600.0 / maxOf(width, height))
            return MobileShareSize(
                (width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1),
            )
        }
    }
}

internal class MobileScreenShareService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var id = 0L
    private var projection: MediaProjection? = null
    private var screen: VirtualDisplay? = null
    private lateinit var size: MobileShareSize
    private var waiting: CompletableDeferred<Boolean>? = null
    private var callback: MediaProjection.Callback? = null
    private fun callbackFor(ticket: Long) = object : MediaProjection.Callback() {
        override fun onStop() = MobileScreenShare.finish(ticket)
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (id == ticket && width > 0 && height > 0) resize(MobileShareSize.fit(width, height))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ticket = intent?.getLongExtra(ID, 0L) ?: 0L
        if (intent?.action == STOP) {
            if (ticket == id) MobileScreenShare.finish(ticket)
            if (id == 0L) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (id != 0L) return START_NOT_STICKY
        val grant = MobileScreenShare.consent(ticket)?.consume()
        if (grant == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        id = ticket
        try {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
            val session = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, grant))
            projection = session
            val events = callbackFor(ticket)
            callback = events
            session.registerCallback(events, main)
            size = initialSize()
            // One display per grant. No surface is connected between explicit requests.
            screen = checkNotNull(session.createVirtualDisplay(
                "solnext-sharing", size.width, size.height, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, main,
            ))
            MobileScreenShare.publish(ticket, this)
        } catch (_: Exception) {
            MobileScreenShare.finish(ticket)
            shutdown()
            Toast.makeText(this, "未能共享屏幕，请重新授权", Toast.LENGTH_SHORT).show()
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "屏幕共享", NotificationManager.IMPORTANCE_LOW))
        val end = Intent(this, MobileScreenShareService::class.java).setAction(STOP).putExtra(ID, id)
        val stop = PendingIntent.getService(
            this, id.hashCode(), end, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle("codex go 正在共享屏幕")
            .setContentText("发送消息时读取当前画面 · 点按停止共享")
            .setContentIntent(stop)
            .setDeleteIntent(stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "停止共享", stop).build())
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    @Suppress("DEPRECATION")
    private fun initialSize(): MobileShareSize {
        val wm = checkNotNull(getSystemService(WindowManager::class.java))
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.maximumWindowMetrics.bounds
            return MobileShareSize.fit(bounds.width(), bounds.height())
        }
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return MobileShareSize.fit(metrics.widthPixels, metrics.heightPixels)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // On Android 14+ the selected app may have different bounds from the phone.
        if (Build.VERSION.SDK_INT < 34 && screen != null) resize(initialSize())
    }

    private fun resize(next: MobileShareSize) {
        val display = screen ?: return
        if (size == next) return
        // A resumed Main.immediate sampler may attach its next reader synchronously.
        // Detach and resize the display before waking the old reader.
        val oldFrame = waiting
        size = next
        try {
            display.surface = null
            display.resize(next.width, next.height, resources.displayMetrics.densityDpi)
        } catch (_: Exception) {
            MobileScreenShare.finish(id)
        } finally {
            oldFrame?.complete(false)
        }
    }

    /** A fresh reader excludes queued images from older prompts or a previous orientation. */
    internal suspend fun frame(): ByteArray? {
        if (waiting != null) return null
        val ticket = id
        return try {
            withTimeoutOrNull(2_500L) {
                // A single-app grant can first report its real bounds when a surface is attached.
                repeat(2) {
                    val display = screen ?: return@withTimeoutOrNull null
                    if (ticket != id || MobileScreenShare.consent(ticket) == null) return@withTimeoutOrNull null
                    val target = size
                    val jpeg = sample(display, target)
                    if (target === size) return@withTimeoutOrNull jpeg
                }
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun sample(display: VirtualDisplay, target: MobileShareSize): ByteArray? {
        val reader = ImageReader.newInstance(target.width, target.height, PixelFormat.RGBA_8888, 2)
        val fresh = CompletableDeferred<Boolean>()
        var attached = false
        waiting = fresh
        try {
            reader.setOnImageAvailableListener({ fresh.complete(true) }, main)
            display.surface = reader.surface
            attached = true
            if (!fresh.await() || screen !== display || size !== target) return null
            val image = reader.acquireLatestImage() ?: return null
            return image.use {
                display.surface = null
                attached = false
                withContext(Dispatchers.Default) { it.asShareJpeg() }
            }
        } finally {
            if (waiting === fresh) waiting = null
            if (attached && screen === display) runCatching { display.surface = null }
            reader.close()
        }
    }

    internal fun shutdown() {
        if (id == 0L) return
        id = 0L
        waiting?.complete(false)
        screen?.let { runCatching { it.release() } }
        screen = null
        projection?.let { session ->
            callback?.let { runCatching { session.unregisterCallback(it) } }
            runCatching { session.stop() }
        }
        callback = null
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (rootIntent?.component?.className != MobileShareConsentActivity::class.java.name) MobileScreenShare.finish(id)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        MobileScreenShare.finish(id)
        shutdown()
        super.onDestroy()
    }
}

internal fun sharePixels(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int): ByteBuffer {
    require(width in 1..1600 && height in 1..1600)
    val row = width * 4
    require(rowStride >= row)
    require(buffer.remaining() >= (height - 1L) * rowStride + row)
    if (row == rowStride) return buffer.slice().apply { limit(row * height) }
    val compact = ByteBuffer.allocate(row * height)
    val line = buffer.slice()
    for (y in 0 until height) {
        val start = y * rowStride
        line.limit(start + row).position(start)
        compact.put(line)
    }
    compact.flip()
    return compact
}

// A protected window may be represented as solid black, with either alpha value.
// Never try a different screenshot source or reuse a previously captured image.
internal fun hasShareContent(pixels: ByteBuffer): Boolean {
    val rgba = pixels.slice().order(java.nio.ByteOrder.BIG_ENDIAN).asIntBuffer()
    while (rgba.hasRemaining()) if (rgba.get() ushr 8 != 0) return true
    return false
}

private fun Image.asShareJpeg(): ByteArray? {
    val plane = planes.singleOrNull() ?: return null
    if (plane.pixelStride != 4) return null
    val pixels = sharePixels(plane.buffer, width, height, plane.rowStride)
    if (!hasShareContent(pixels)) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
        bitmap.copyPixelsFromBuffer(pixels)
        val bytes = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.JPEG, 84, bytes)) bytes.toByteArray() else null
    } finally {
        bitmap.recycle()
    }
}
