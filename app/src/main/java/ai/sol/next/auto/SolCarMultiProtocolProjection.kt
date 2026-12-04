/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Multi-Protocol Car Projection Hub)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auto

import ai.sol.next.SolNextApp
import ai.sol.next.map.SolOpenMapEngine
import ai.sol.next.os.SolAudioDeviceDetector
import ai.sol.next.plugins.SolQrEngine
import ai.sol.next.voice.SolLiveVoiceEngine
import android.app.Activity
import android.app.Application
import android.app.Presentation
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

internal data class CarReplySnapshot(
    val query: String = "",
    val reply: String = "",
    val updatedAtMs: Long = 0L,
)

/**
 * Shared latest car-command/briefing reply cache across all 4 car surfaces
 * (Android Auto, Phone Driving Sheet, External Display Presentation, and Web Cockpit)
 * so stale `liveVoice.state.liveAiText` never shadows newer car briefs or quick replies.
 */
internal object SolCarReplyCache {
    private val _latest = MutableStateFlow(CarReplySnapshot())
    val latest: StateFlow<CarReplySnapshot> = _latest.asStateFlow()

    fun update(query: String = "", reply: String) {
        val cleanReply = reply.replace('\n', ' ').trim()
        if (cleanReply.isEmpty()) return
        val cleanQuery = query.replace('\n', ' ').trim()
        _latest.value = CarReplySnapshot(
            query = cleanQuery.ifBlank { _latest.value.query },
            reply = cleanReply,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun resolveReply(
        voice: SolLiveVoiceEngine.VoiceState,
        liveTurnReply: String?,
        presetReply: String = "",
        presetBusy: Boolean = false,
    ): String {
        val liveVoiceActive = voice.active && (
            voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING ||
                voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING ||
                voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING
            )
        val voiceText = voice.liveAiText.replace('\n', ' ').trim()
        val turnText = liveTurnReply.orEmpty().replace('\n', ' ').trim()
        val presetText = presetReply.replace('\n', ' ').trim()
        val cachedText = _latest.value.reply

        if (liveVoiceActive && !presetBusy && voiceText.isNotBlank()) {
            return voiceText
        }
        return presetText
            .ifBlank { turnText }
            .ifBlank { cachedText }
            .ifBlank { if (voice.active) voiceText else "" }
    }

    fun resolveUserText(
        voice: SolLiveVoiceEngine.VoiceState,
        presetQuery: String = "",
        presetBusy: Boolean = false,
    ): String {
        val liveVoiceActive = voice.active && (
            voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING ||
                voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING ||
                voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING
            )
        val liveSpoken = voice.partialUserText.ifBlank { voice.lastUserText }.replace('\n', ' ').trim()
        val preset = presetQuery.replace('\n', ' ').trim()
        val cached = _latest.value.query
        if (liveVoiceActive && !presetBusy && liveSpoken.isNotBlank()) {
            return liveSpoken
        }
        return preset
            .ifBlank { cached }
            .ifBlank { if (voice.active) liveSpoken else "" }
    }
}

// =================================================================================================
// 1. Wired Dual Type-C (DP Alt Mode / USB-C -> HDMI) & Wireless Miracast External Display Projector
// =================================================================================================

data class ExternalDisplayInfo(
    val displayId: Int,
    val name: String,
    val widthPx: Int,
    val heightPx: Int,
    val refreshHz: Int,
    val isPresentationCategory: Boolean,
    val transportHint: String,
)

data class UsbConnectionState(
    val usbConnected: Boolean = false,
    val usbTetheringActive: Boolean = false,
    val attachedDeviceCount: Int = 0,
    val summary: String = "未检测到 USB-C 数据线或外接设备",
)

data class ExternalDisplayState(
    val externalDisplays: List<ExternalDisplayInfo> = emptyList(),
    val activeDisplayId: Int? = null,
    val activeDisplayName: String = "",
    val projecting: Boolean = false,
    val usbState: UsbConnectionState = UsbConnectionState(),
    val statusMessage: String = "插入双 Type-C 视频线 / USB-C 转 HDMI 或开启无线投屏后自动识别副屏",
)

/**
 * Native Secondary Display Car Dashboard Projector (`DisplayManager` + `android.app.Presentation`).
 *
 * - Discovers external wired Dual Type-C (DP Alt Mode / HDMI) and wireless Miracast/WFD displays
 *   while strictly ignoring Sol's internal private virtual displays (`FLAG_PRIVATE` / `SolVirtual`).
 * - Renders a zero-crash native-View high-contrast glare-free widescreen car cockpit on the
 *   external display, kept alive even after the phone-side bottom sheet is closed, and auto-cleaned
 *   the moment the cable is unplugged or the user taps Stop.
 */
object SolCarExternalDisplayProjector {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val _state = MutableStateFlow(ExternalDisplayState())
    val state: StateFlow<ExternalDisplayState> = _state.asStateFlow()

    private var activePresentation: SolCarDashboardPresentation? = null
    private var activeDisplayManager: DisplayManager? = null
    private var activeUnplugListener: DisplayManager.DisplayListener? = null
    private var hostActivityRef: WeakReference<Activity>? = null
    private var hostAppForLifecycle: Application? = null
    private var hostActivityLifecycleCallback: Application.ActivityLifecycleCallbacks? = null

    fun refreshDisplays(context: Context): ExternalDisplayState {
        val appCtx = context.applicationContext
        val displays = scanExternalDisplays(appCtx)
        val usb = probeUsbState(appCtx)
        val curActiveId = synchronized(lock) { activePresentation?.display?.displayId }
        val stillPresent = curActiveId != null && displays.any { it.displayId == curActiveId }
        if (curActiveId != null && !stillPresent) {
            stopProjection("外接副屏已断开，已自动结束投屏")
        }

        val currentProjecting = synchronized(lock) { activePresentation?.isShowing == true }
        val activeName = displays.firstOrNull { it.displayId == curActiveId }?.name.orEmpty()
        val msg = when {
            currentProjecting -> "正在外接副屏「${activeName.ifBlank { "车机屏幕" }}」投射防眩光宽屏仪表盘"
            displays.isNotEmpty() -> {
                val first = displays.first()
                "已识别 ${displays.size} 块外接屏：${first.name} (${first.widthPx}×${first.heightPx}) · 可一键直投"
            }
            usb.usbTetheringActive -> "检测到有线 Type-C USB 网络共享已开启 · 推荐使用下方「车机浏览器投屏」"
            usb.usbConnected -> "已检测到 USB-C 连接 · 若车机支持 DP 一线通将自动出现副屏，也可走 Android Auto / USB 共享"
            else -> "插入双 Type-C 视频线 / HDMI 扩展坞或打开系统无线投屏即可识别车载副屏"
        }

        val next = ExternalDisplayState(
            externalDisplays = displays,
            activeDisplayId = if (currentProjecting) curActiveId else null,
            activeDisplayName = if (currentProjecting) activeName else "",
            projecting = currentProjecting,
            usbState = usb,
            statusMessage = msg,
        )
        _state.value = next
        return next
    }

    /** Registers a lifecycle-scoped `DisplayListener` and returns a clean unregister callback. */
    fun registerObserver(context: Context): () -> Unit {
        val appCtx = context.applicationContext
        val dm = runCatching {
            appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }.getOrNull()
        refreshDisplays(appCtx)
        if (dm == null) return {}

        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                refreshDisplays(appCtx)
            }

            override fun onDisplayRemoved(displayId: Int) {
                refreshDisplays(appCtx)
            }

            override fun onDisplayChanged(displayId: Int) {
                refreshDisplays(appCtx)
            }
        }
        runCatching { dm.registerDisplayListener(listener, mainHandler) }
        return {
            runCatching { dm.unregisterDisplayListener(listener) }
        }
    }

    fun startProjection(
        context: Context,
        app: SolNextApp,
        targetDisplayId: Int? = null,
    ): String {
        val appCtx = context.applicationContext
        val dm = runCatching {
            appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }.getOrNull()
            ?: return "当前设备不支持系统外接显示管理（DisplayManager）"

        val candidates = resolveRawExternalDisplays(dm)
        val chosen = if (targetDisplayId != null) {
            candidates.firstOrNull { it.displayId == targetDisplayId } ?: candidates.firstOrNull()
        } else {
            candidates.firstOrNull()
        }

        if (chosen == null) {
            refreshDisplays(appCtx)
            return "未检测到外接双 Type-C (DP/HDMI) 或无线 Miracast 副屏，请先连接视频线或打开无线投屏"
        }

        val hostActivity = findHostActivity(context)
        val canOverlay = Settings.canDrawOverlays(appCtx)
        // Prefer Application overlay Presentation when overlay permission is granted so we never
        // bind the projection lifecycle to an Activity; otherwise bind via WeakReference + lifecycle teardown.
        val useOverlayWindow = canOverlay || hostActivity == null
        if (useOverlayWindow && !canOverlay) {
            return "请在应用前台打开驾驶舱或授予悬浮窗权限后再启动外接副屏投射"
        }

        val activityWeakRef = if (!useOverlayWindow && hostActivity != null) WeakReference(hostActivity) else null
        var resultMsg = "正在启动外接副屏投射…"

        val startTask = Runnable {
            synchronized(lock) {
                dismissActiveLocked()
                val resolvedHostContext: Context? = if (useOverlayWindow) {
                    appCtx
                } else {
                    activityWeakRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
                }
                if (resolvedHostContext == null) {
                    resultMsg = "启动副屏投射失败：宿主界面已关闭，请重试"
                } else {
                    val presentation = runCatching {
                        SolCarDashboardPresentation(resolvedHostContext, chosen, app).apply {
                            if (useOverlayWindow) {
                                window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                            }
                            setOnDismissListener {
                                synchronized(lock) {
                                    if (activePresentation === this) {
                                        activePresentation = null
                                        clearHostActivityBindingLocked()
                                        unregisterInternalListenerLocked()
                                    }
                                }
                                refreshDisplays(appCtx)
                            }
                            show()
                        }
                    }.onFailure { err ->
                        resultMsg = "启动副屏投射失败：${err.message?.take(48) ?: "外接屏暂不可用"}"
                    }.getOrNull()

                    if (presentation != null) {
                        activePresentation = presentation
                        if (!useOverlayWindow && resolvedHostContext is Activity) {
                            bindHostActivityLifecycleLocked(app, resolvedHostContext)
                        }
                        registerInternalUnplugListenerLocked(dm, appCtx, chosen.displayId)
                        resultMsg = "✓ 已向「${chosen.name.ifBlank { "外接车机屏" }}」投射宽屏车载仪表盘"
                    }
                }
            }
            refreshDisplays(appCtx)
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            startTask.run()
        } else {
            mainHandler.post(startTask)
            resultMsg = "已发送外接副屏投射指令（${chosen.name.ifBlank { "Display #${chosen.displayId}" }}）"
        }
        return resultMsg
    }

    fun stopProjection(reason: String = "已停止外接副屏投射"): String {
        val stopTask = Runnable {
            synchronized(lock) {
                dismissActiveLocked()
                unregisterInternalListenerLocked()
            }
            _state.update {
                it.copy(
                    projecting = false,
                    activeDisplayId = null,
                    activeDisplayName = "",
                    statusMessage = reason,
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopTask.run()
        } else {
            mainHandler.post(stopTask)
        }
        return reason
    }

    private fun dismissActiveLocked() {
        clearHostActivityBindingLocked()
        activePresentation?.let { pres ->
            activePresentation = null
            runCatching { pres.dismiss() }
        }
    }

    private fun bindHostActivityLifecycleLocked(application: Application, activity: Activity) {
        clearHostActivityBindingLocked()
        val ref = WeakReference(activity)
        hostActivityRef = ref
        val cb = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (ref.get() === a || ref.get() == null) {
                    stopProjection("宿主界面已关闭，已自动停止副屏投射")
                }
            }
        }
        hostAppForLifecycle = application
        hostActivityLifecycleCallback = cb
        runCatching { application.registerActivityLifecycleCallbacks(cb) }
    }

    private fun clearHostActivityBindingLocked() {
        val app = hostAppForLifecycle
        val cb = hostActivityLifecycleCallback
        hostAppForLifecycle = null
        hostActivityLifecycleCallback = null
        hostActivityRef?.clear()
        hostActivityRef = null
        if (app != null && cb != null) {
            runCatching { app.unregisterActivityLifecycleCallbacks(cb) }
        }
    }

    private fun registerInternalUnplugListenerLocked(
        dm: DisplayManager,
        appCtx: Context,
        displayId: Int,
    ) {
        unregisterInternalListenerLocked()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayChanged(id: Int) {}
            override fun onDisplayRemoved(id: Int) {
                if (id == displayId) {
                    stopProjection("检测到双 Type-C / 无线副屏断开，已自动停止投射")
                    refreshDisplays(appCtx)
                }
            }
        }
        activeDisplayManager = dm
        activeUnplugListener = listener
        runCatching { dm.registerDisplayListener(listener, mainHandler) }
    }

    private fun unregisterInternalListenerLocked() {
        val dm = activeDisplayManager
        val listener = activeUnplugListener
        activeDisplayManager = null
        activeUnplugListener = null
        if (dm != null && listener != null) {
            runCatching { dm.unregisterDisplayListener(listener) }
        }
    }

    private fun findHostActivity(context: Context): Activity? {
        var cur: Context? = context
        var depth = 0
        while (cur is ContextWrapper && depth < 12) {
            if (cur is Activity) {
                return if (!cur.isFinishing && !cur.isDestroyed) cur else null
            }
            cur = cur.baseContext
            depth++
        }
        return (cur as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    private fun resolveRawExternalDisplays(dm: DisplayManager): List<Display> {
        val byId = LinkedHashMap<Int, Display>()
        runCatching { dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) }
            .getOrNull()
            .orEmpty()
            .forEach { d ->
                if (isEligibleExternalDisplay(d)) {
                    byId[d.displayId] = d
                }
            }
        runCatching { dm.displays }
            .getOrNull()
            .orEmpty()
            .forEach { d ->
                if (isEligibleExternalDisplay(d) && d.displayId !in byId) {
                    byId[d.displayId] = d
                }
            }
        return byId.values.toList()
    }

    private fun isEligibleExternalDisplay(display: Display): Boolean {
        if (display.displayId == Display.DEFAULT_DISPLAY) return false
        if (!display.isValid) return false
        if (display.state == Display.STATE_OFF) return false
        val flags = display.flags
        // Exclude all private virtual displays (including Sol's OWN_CONTENT_ONLY|PRESENTATION displays)
        val isPrivate = (flags and Display.FLAG_PRIVATE) != 0
        if (isPrivate) return false
        val nameLower = display.name.orEmpty().lowercase(Locale.US)
        if (
            nameLower.contains("sol-next-bg") ||
            nameLower.contains("sol-next-harmony") ||
            nameLower.contains("sol-next-local") ||
            nameLower.contains("sol-next-vdisplay") ||
            nameLower.contains("solvirtual") ||
            nameLower.contains("sol_virtual") ||
            nameLower.contains("sol-vdisplay") ||
            nameLower.contains("sol_vdisplay") ||
            nameLower.contains("scrcpy")
        ) {
            return false
        }
        return true
    }

    private fun scanExternalDisplays(appCtx: Context): List<ExternalDisplayInfo> {
        val dm = runCatching {
            appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }.getOrNull() ?: return emptyList()

        val presentationIds = runCatching {
            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }.toSet()
        }.getOrDefault(emptySet())

        return resolveRawExternalDisplays(dm).map { d ->
            val mode = runCatching { d.mode }.getOrNull()
            val w = mode?.physicalWidth ?: 1280
            val h = mode?.physicalHeight ?: 720
            val hz = mode?.refreshRate?.roundToInt()?.coerceAtLeast(30) ?: 60
            val rawName = d.name.orEmpty().ifBlank { "外接车机副屏 #${d.displayId}" }
            val lower = rawName.lowercase(Locale.US)
            val transport = when {
                lower.contains("wifi") || lower.contains("wfd") || lower.contains("miracast") ||
                    lower.contains("wireless") || lower.contains("cast") -> "无线投屏 / Miracast 副屏"
                lower.contains("hdmi") || lower.contains("dp") || lower.contains("type") ||
                    lower.contains("usb") -> "有线双 Type-C / HDMI 扩展屏"
                else -> "外接车机副屏（有线 DP / 无线投屏）"
            }
            ExternalDisplayInfo(
                displayId = d.displayId,
                name = rawName,
                widthPx = w,
                heightPx = h,
                refreshHz = hz,
                isPresentationCategory = d.displayId in presentationIds,
                transportHint = transport,
            )
        }
    }

    fun probeUsbState(context: Context): UsbConnectionState {
        val appCtx = context.applicationContext
        val sticky = runCatching {
            appCtx.registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        }.getOrNull()
        val usbConnected = sticky?.getBooleanExtra("connected", false) ?: false
        val rndisOn = (sticky?.getBooleanExtra("rndis", false) ?: false) ||
            (sticky?.getBooleanExtra("ncm", false) ?: false)
        val attachedDevices = runCatching {
            val um = appCtx.getSystemService(Context.USB_SERVICE) as? UsbManager
            um?.deviceList?.size ?: 0
        }.getOrDefault(0)

        val summary = when {
            rndisOn -> "有线 Type-C USB 网络共享已激活（可零延迟直连车机浏览器）"
            usbConnected && attachedDevices > 0 -> "已接入 USB-C 数据线与 $attachedDevices 个外设/车联盒子"
            usbConnected -> "已接入 USB-C 数据线（支持 Android Auto / HiCar / CarLife / USB 共享）"
            attachedDevices > 0 -> "已识别 $attachedDevices 个 USB-C 扩展外设（扩展坞 / 车联盒子）"
            else -> "未检测到 USB-C 数据线或外接设备"
        }

        return UsbConnectionState(
            usbConnected = usbConnected || attachedDevices > 0,
            usbTetheringActive = rndisOn,
            attachedDeviceCount = attachedDevices,
            summary = summary,
        )
    }
}

/**
 * Zero-Crash Native-View Widescreen Anti-Glare Car Dashboard rendered directly on an external
 * Dual Type-C (DP Alt Mode / HDMI) or wireless Miracast display.
 */
private class SolCarDashboardPresentation(
    outerContext: Context,
    display: Display,
    private val app: SolNextApp,
) : Presentation(outerContext, display) {

    private var scope: CoroutineScope? = null
    private lateinit var clockView: TextView
    private lateinit var metaView: TextView
    private lateinit var voicePhaseView: TextView
    private lateinit var voiceUserView: TextView
    private lateinit var voiceReplyView: TextView
    private lateinit var navTitleView: TextView
    private lateinit var navStepView: TextView
    private lateinit var mediaTitleView: TextView
    private lateinit var mediaSubView: TextView
    private lateinit var notifBadgeView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070A0F"))
            setPadding(dp(28), dp(22), dp(28), dp(22))
        }

        // Top Bar: Giant Clock + Sol Next Car Dashboard Badge
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        clockView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 42f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(20)
            }
        }
        val brandView = TextView(context).apply {
            text = "🚗 Sol Next · 车载宽屏防眩光仪表盘"
            setTextColor(Color.parseColor("#8AB4F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        metaView = TextView(context).apply {
            setTextColor(Color.parseColor("#A8B3C5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(brandView)
        titleCol.addView(metaView)
        topBar.addView(clockView)
        topBar.addView(titleCol)
        root.addView(topBar)

        // Main 2-Column Widescreen Body
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(18)
            }
        }

        // Left Column: Live AI Voice Dialogue Card
        val voiceCard = createCardLayout("#111722", "#26354C").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.25f).apply {
                marginEnd = dp(14)
            }
        }
        voicePhaseView = TextView(context).apply {
            setTextColor(Color.parseColor("#6DD58C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        voiceUserView = TextView(context).apply {
            setTextColor(Color.parseColor("#B8C4D8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        voiceReplyView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply { topMargin = dp(12) }
        }
        voiceCard.addView(voicePhaseView)
        voiceCard.addView(voiceUserView)
        voiceCard.addView(voiceReplyView)

        // Right Column: Navigation + Media + Notification Readout
        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f)
        }

        val navCard = createCardLayout("#101D2E", "#24476B").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.05f,
            ).apply { bottomMargin = dp(14) }
        }
        navTitleView = TextView(context).apply {
            setTextColor(Color.parseColor("#8AB4F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        navStepView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        navCard.addView(navTitleView)
        navCard.addView(navStepView)

        val mediaCard = createCardLayout("#111722", "#26354C").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                0.95f,
            )
        }
        mediaTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        mediaSubView = TextView(context).apply {
            setTextColor(Color.parseColor("#A8B3C5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        notifBadgeView = TextView(context).apply {
            setTextColor(Color.parseColor("#FDD663"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        mediaCard.addView(mediaTitleView)
        mediaCard.addView(mediaSubView)
        mediaCard.addView(notifBadgeView)

        rightCol.addView(navCard)
        rightCol.addView(mediaCard)

        body.addView(voiceCard)
        body.addView(rightCol)
        root.addView(body)

        setContentView(root)
        renderSnapshot()
    }

    override fun onStart() {
        super.onStart()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            launch { app.liveVoice.state.collect { renderSnapshot() } }
            launch { app.openMedia.state.collect { renderSnapshot() } }
            launch { app.openMap.state.collect { renderSnapshot() } }
            launch { app.settings.notificationVoiceReadout.collect { renderSnapshot() } }
            launch { app.personalPerception.livePerception.collect { renderSnapshot() } }
            launch { app.session.liveTurn.collect { renderSnapshot() } }
            launch { SolCarReplyCache.latest.collect { renderSnapshot() } }
            launch {
                while (isActive) {
                    renderClockAndMeta()
                    delay(10_000L)
                }
            }
        }
    }

    override fun onStop() {
        scope?.cancel()
        scope = null
        super.onStop()
    }

    private fun renderClockAndMeta() {
        val now = Date()
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dateFmt = SimpleDateFormat("MM月dd日 EEEE", Locale.CHINA)
        clockView.text = timeFmt.format(now)
        val p = app.personalPerception.livePerception.value
        val bat = if (p.batteryPct in 0..100) "电量 ${p.batteryPct}%" else "电量正常"
        val audio = SolAudioDeviceDetector.outputRouteLabel(app)
        metaView.text = "${dateFmt.format(now)}  ·  $bat  ·  $audio"
    }

    private fun renderSnapshot() {
        renderClockAndMeta()
        val voice = app.liveVoice.state.value
        val media = app.openMedia.state.value
        val map = app.openMap.state.value
        val notifOn = app.settings.notificationVoiceReadout.value
        val liveTurn = app.session.liveTurn.value

        voicePhaseView.text = when {
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> "🎙️ 正在聆听 · 直接开口说话"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "🔊 Sol 正在播报回复"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING -> "⚡ 正在理解并执行指令…"
            voice.active -> "🎙️ 实时语音对话运行中"
            else -> "🎙️ Sol 车载语音待命（手机端或方向盘可随时唤醒）"
        }
        val userText = SolCarReplyCache.resolveUserText(voice)
        voiceUserView.text = if (userText.isNotBlank()) "你：$userText" else "你：等待语音指令…"
        val aiReply = SolCarReplyCache.resolveReply(voice, liveTurn?.streamedReply)
        voiceReplyView.text = aiReply.ifBlank {
            "支持语音问答、播放开源音乐、播报路线、今日简报与来消息自动播报（自动隐藏验证码）。"
        }

        val route = map.activeRoute
        if (route != null) {
            val dist = SolOpenMapEngine.formatDistanceZh(route.distanceMeters)
            val dur = SolOpenMapEngine.formatDurationZh(route.durationSeconds)
            navTitleView.text = "🗺️ 前往 ${route.destination.name} · $dist ($dur)"
            val step = route.steps.getOrNull(map.activeStepIndex)?.instructionZh.orEmpty()
            navStepView.text = step.ifBlank { "沿规划路线稳步前行" }
        } else {
            navTitleView.text = "🗺️ 开源导航（OpenStreetMap + OSRM）"
            navStepView.text = if (map.hasGpsFix) {
                "GPS 已定位 (${SolOpenMapEngine.formatCoord(map.myLat)}, ${SolOpenMapEngine.formatCoord(map.myLon)}) · 语音说目的地即刻规划"
            } else {
                "用语音说出目的地，开源地图为你实时语音播报路线"
            }
        }

        val track = media.currentAudio
        mediaTitleView.text = if (track != null) {
            "${if (media.isAudioPlaying) "🎵 正在播放" else "⏸ 已暂停"}：${track.title}"
        } else {
            "🎵 开源车载音乐（曲库 ${media.audioLibrary.size} 首）"
        }
        mediaSubView.text = track?.artistOrSource ?: "点击手机驾驶舱或方向盘按键即可播放开源电台"
        val hasNotifPerm = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
        notifBadgeView.text = when {
            notifOn && hasNotifPerm -> "🔔 开车通知语音朗读：已开启（自动隐藏验证码）"
            notifOn -> "⚠️ 开车通知语音朗读：需在手机端授予通知使用权"
            else -> "🔕 开车通知语音朗读：未开启"
        }
    }

    private fun createCardLayout(bgHex: String, strokeHex: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics)
            .roundToInt()
}

// =================================================================================================
// 2. All-Vehicle Browser Projection HTTP Server (Wi-Fi / Hotspot / Wired Dual Type-C USB Tethering)
// =================================================================================================

data class NetworkEndpoint(
    val ifaceName: String,
    val ipAddress: String,
    val kindLabel: String,
    val priority: Int,
)

data class WebCockpitState(
    val running: Boolean = false,
    val port: Int = SolCarWebCockpitServer.DEFAULT_PORT,
    val pin: String = "",
    val primaryUrl: String = "",
    val allUrls: List<Pair<String, String>> = emptyList(),
    val endpoints: List<NetworkEndpoint> = emptyList(),
    val lastClientAction: String = "",
    val statusMessage: String = "零车机装包：特斯拉/比亚迪/理想/蔚来/小鹏/鸿蒙/任意车机浏览器打开即投屏",
)

/**
 * Lightweight zero-dependency local HTTP Server (`java.net.ServerSocket`, port `18990..18995`) for
 * universal all-vehicle browser projection over Wi-Fi, Phone Hotspot, or Wired Dual Type-C USB
 * Tethering (`rndis*`/`usb*`/`ncm*`), secured with a 6-char high-entropy pairing PIN + session token,
 * per-IP brute-force lockout, POST-only mutating actions, bounded worker pool, and SolQrEngine QR Code.
 */
object SolCarWebCockpitServer {

    const val DEFAULT_PORT = 18990
    private const val MAX_PORT_TRIES = 6
    private const val MAX_REQUEST_BYTES = 16 * 1024
    private const val PIN_LENGTH = 6
    private const val PIN_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val MAX_FAILED_ATTEMPTS = 5
    private const val LOCKOUT_DURATION_MS = 5 * 60_000L
    private const val FAILURE_WINDOW_MS = 5 * 60_000L
    private const val MAX_TRACKED_IPS = 256
    private const val MAX_WORKER_THREADS = 8
    private const val MAX_WORKER_QUEUE = 32
    private const val CLIENT_SOCKET_TIMEOUT_MS = 4_000

    private data class IpAuthThrottle(
        var failedCount: Int = 0,
        var firstFailureMs: Long = 0L,
        var lockedUntilMs: Long = 0L,
    )

    private val lock = Any()
    private val runningFlag = AtomicBoolean(false)
    private val random = SecureRandom()
    private val requestCounter = AtomicInteger(0)
    private val remoteConverseSeq = AtomicInteger(0)
    private val ipThrottles = ConcurrentHashMap<String, IpAuthThrottle>()

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    @Volatile private var boundApp: SolNextApp? = null
    @Volatile private var currentPin: String = ""
    @Volatile private var currentSessionToken: String = ""
    @Volatile private var boundPort: Int = DEFAULT_PORT

    private val _state = MutableStateFlow(WebCockpitState())
    val state: StateFlow<WebCockpitState> = _state.asStateFlow()

    private fun generateSecurePin(): String {
        val chars = CharArray(PIN_LENGTH) {
            PIN_ALPHABET[random.nextInt(PIN_ALPHABET.length)]
        }
        return String(chars)
    }

    private fun generateSessionToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun isPinValid(supplied: String): Boolean {
        val clean = supplied.trim()
        if (clean.isEmpty()) return false
        return constantTimeEquals(clean.uppercase(Locale.US), currentPin)
    }

    private fun isSessionTokenValid(supplied: String): Boolean {
        val clean = supplied.trim()
        if (clean.isEmpty()) return false
        return constantTimeEquals(clean, currentSessionToken)
    }

    private fun isAllowedLoopbackHostPort(rawHostPort: String, port: Int): Boolean {
        val clean = rawHostPort.trim().lowercase(Locale.US)
        return clean == "127.0.0.1:$port" ||
            clean == "localhost:$port" ||
            clean == "[::1]:$port"
    }

    /**
     * Blocks cross-origin CSRF & DNS-rebinding attacks against the local loopback cockpit server:
     * enforces loopback `Host`, rejects `Sec-Fetch-Site: cross-site` / `same-site`, and validates
     * `Origin` / `Referer` strictly match `http://127.0.0.1:<port>` or `http://localhost:<port>`.
     */
    private fun isCrossOriginOrCsrfBlocked(headers: Map<String, String>, port: Int): Boolean {
        val hostHeader = headers["host"].orEmpty().trim()
        if (hostHeader.isNotEmpty() && !isAllowedLoopbackHostPort(hostHeader, port)) {
            return true
        }
        val secFetchSite = headers["sec-fetch-site"].orEmpty().trim().lowercase(Locale.US)
        if (secFetchSite.isNotEmpty() && secFetchSite != "same-origin" && secFetchSite != "none") {
            return true
        }
        val origin = headers["origin"].orEmpty().trim()
        if (origin.isNotEmpty()) {
            if (origin.equals("null", ignoreCase = true)) return true
            val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return true
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val h = uri.host?.lowercase(Locale.US).orEmpty()
            val p = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            if (scheme != "http" || (h != "127.0.0.1" && h != "localhost" && h != "::1") || p != port) {
                return true
            }
        }
        val referer = headers["referer"].orEmpty().trim()
        if (referer.isNotEmpty()) {
            val uri = runCatching { java.net.URI(referer) }.getOrNull() ?: return true
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val h = uri.host?.lowercase(Locale.US).orEmpty()
            val p = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            if (scheme != "http" || (h != "127.0.0.1" && h != "localhost" && h != "::1") || p != port) {
                return true
            }
        }
        return false
    }

    private fun checkIpLockoutRemainingSec(ip: String): Long {
        val now = System.currentTimeMillis()
        val entry = ipThrottles[ip] ?: return 0L
        synchronized(entry) {
            if (entry.lockedUntilMs > now) {
                return ((entry.lockedUntilMs - now) / 1_000L).coerceAtLeast(1L)
            }
            if (entry.lockedUntilMs > 0L && now >= entry.lockedUntilMs) {
                entry.lockedUntilMs = 0L
                entry.failedCount = 0
                entry.firstFailureMs = 0L
            }
            return 0L
        }
    }

    private fun recordAuthFailure(ip: String): Long {
        val now = System.currentTimeMillis()
        if (ipThrottles.size >= MAX_TRACKED_IPS) {
            ipThrottles.entries.removeIf { (_, v) ->
                synchronized(v) { v.lockedUntilMs <= now && (now - v.firstFailureMs) > FAILURE_WINDOW_MS }
            }
            if (ipThrottles.size >= MAX_TRACKED_IPS) {
                ipThrottles.clear()
            }
        }
        val entry = ipThrottles.computeIfAbsent(ip) { IpAuthThrottle() }
        synchronized(entry) {
            if (entry.lockedUntilMs > now) {
                return ((entry.lockedUntilMs - now) / 1_000L).coerceAtLeast(1L)
            }
            if (entry.firstFailureMs == 0L || (now - entry.firstFailureMs) > FAILURE_WINDOW_MS) {
                entry.firstFailureMs = now
                entry.failedCount = 1
            } else {
                entry.failedCount += 1
            }
            if (entry.failedCount >= MAX_FAILED_ATTEMPTS) {
                entry.lockedUntilMs = now + LOCKOUT_DURATION_MS
                entry.failedCount = 0
                return LOCKOUT_DURATION_MS / 1_000L
            }
            return 0L
        }
    }

    private fun clearAuthFailures(ip: String) {
        ipThrottles.remove(ip)
    }

    fun discoverNetworkEndpoints(): List<NetworkEndpoint> {
        val list = mutableListOf<NetworkEndpoint>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.orEmpty().lowercase(Locale.US)
                // Skip cellular WAN / VPN tunnels that car browsers cannot reach directly
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy")
                ) {
                    continue
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress.orEmpty()
                    if (ip.isBlank() || ip.startsWith("169.254.")) continue
                    val (label, priority) = classifyInterface(name, ip)
                    list.add(NetworkEndpoint(ifaceName = iface.name.orEmpty(), ipAddress = ip, kindLabel = label, priority = priority))
                }
            }
        }
        return list.distinctBy { it.ipAddress }.sortedBy { it.priority }
    }

    private fun classifyInterface(nameLower: String, ip: String): Pair<String, Int> = when {
        nameLower.startsWith("rndis") || nameLower.startsWith("usb") || nameLower.startsWith("ncm") ->
            "🔌 有线双 Type-C USB 共享" to 1
        nameLower.startsWith("ap") || nameLower.startsWith("swlan") || nameLower.startsWith("softap") ||
            ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") ->
            "📡 手机热点直连" to 2
        nameLower.startsWith("wlan") || nameLower.startsWith("wifi") ->
            "📶 无线 Wi-Fi 局域网" to 3
        nameLower.startsWith("eth") || nameLower.startsWith("en") ->
            "🌐 有线扩展坞 / 以太网" to 4
        else -> "局域网 ($nameLower)" to 5
    }

    fun start(app: SolNextApp): String {
        synchronized(lock) {
            boundApp = app
            if (runningFlag.get() && serverSocket != null && serverSocket?.isClosed == false) {
                refreshEndpoints()
                return "车机浏览器投屏服务已在运行：${_state.value.primaryUrl}"
            }

            val pin = generateSecurePin()
            val sessionToken = generateSessionToken()
            var opened: ServerSocket? = null
            var chosenPort = DEFAULT_PORT
            for (offset in 0 until MAX_PORT_TRIES) {
                val candidatePort = DEFAULT_PORT + offset
                val ss = runCatching {
                    ServerSocket().apply {
                        reuseAddress = true
                        // Security policy: bind strictly to loopback 127.0.0.1 (NEVER 0.0.0.0!)
                        // so untrusted devices on shared Wi-Fi/hotspots cannot reach the cockpit server.
                        bind(InetSocketAddress("127.0.0.1", candidatePort), 16)
                    }
                }.getOrNull()
                if (ss != null) {
                    opened = ss
                    chosenPort = candidatePort
                    break
                }
            }

            if (opened == null) {
                _state.update { it.copy(running = false, statusMessage = "启动失败：本地端口 $DEFAULT_PORT 被占用") }
                return "无法启动车机浏览器投屏服务（端口占用）"
            }

            currentPin = pin
            currentSessionToken = sessionToken
            ipThrottles.clear()
            boundPort = chosenPort
            serverSocket = opened
            runningFlag.set(true)
            val pool = ThreadPoolExecutor(
                2,
                MAX_WORKER_THREADS,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_WORKER_QUEUE),
                ThreadFactory { r ->
                    Thread(r, "sol-car-web-worker").apply { isDaemon = true }
                },
                ThreadPoolExecutor.AbortPolicy(),
            ).apply {
                allowCoreThreadTimeOut(true)
            }
            workerPool = pool

            val thread = Thread({
                while (runningFlag.get()) {
                    val client = try {
                        opened.accept()
                    } catch (_: Throwable) {
                        if (!runningFlag.get()) break
                        continue
                    }
                    runCatching {
                        client.soTimeout = CLIENT_SOCKET_TIMEOUT_MS
                        pool.execute {
                            runCatching {
                                handleClient(client)
                            }.onFailure {
                                runCatching {
                                    writeHttp(
                                        client,
                                        500,
                                        "application/json; charset=utf-8",
                                        """{"ok":false,"error":"internal_error"}""",
                                    )
                                }
                                runCatching { client.close() }
                            }
                        }
                    }.onFailure {
                        runCatching { client.close() }
                    }
                }
            }, "sol-car-web-accept").apply {
                isDaemon = true
                start()
            }
            acceptThread = thread
        }

        val updated = refreshEndpoints()
        return if (updated.primaryUrl.isNotBlank()) {
            "✓ 车机浏览器投屏已开启：${updated.primaryUrl}（安全配对码 ${updated.pin}）"
        } else {
            "✓ 服务已在端口 ${updated.port} 启动，请开启手机热点、连同一 Wi-Fi 或开启有线 Type-C USB 网络共享后刷新网址"
        }
    }

    fun stop(): String {
        synchronized(lock) {
            runningFlag.set(false)
            currentPin = ""
            currentSessionToken = ""
            ipThrottles.clear()
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { workerPool?.shutdownNow() }
            workerPool = null
            acceptThread = null
        }
        val endpoints = discoverNetworkEndpoints()
        _state.value = WebCockpitState(
            running = false,
            port = DEFAULT_PORT,
            pin = "",
            primaryUrl = "",
            allUrls = emptyList(),
            endpoints = endpoints,
            statusMessage = "已停止车机浏览器投屏服务",
        )
        return "已停止车机浏览器投屏服务"
    }

    fun refreshEndpoints(): WebCockpitState {
        val endpoints = discoverNetworkEndpoints()
        val isRunning = runningFlag.get() && serverSocket?.isClosed == false
        val pin = currentPin
        val port = boundPort
        val loopbackUrl = "http://127.0.0.1:$port/"
        val urls = if (isRunning) {
            listOf("🔒 本机安全环回地址 (127.0.0.1)" to loopbackUrl)
        } else {
            emptyList()
        }
        val primary = if (isRunning) loopbackUrl else ""
        val msg = when {
            isRunning ->
                "本地安全驾驶舱已就绪（仅监听 127.0.0.1:$port · 6位安全配对码 $pin · 每会话独立令牌防跨站攻击）"
            else ->
                "零车机装包：仅在本机安全环回监听并采用 6 位配对码与每会话令牌鉴权"
        }
        val next = _state.value.copy(
            running = isRunning,
            port = port,
            pin = if (isRunning) pin else "",
            primaryUrl = primary,
            allUrls = urls,
            endpoints = endpoints,
            statusMessage = msg,
        )
        _state.value = next
        return next
    }

    /** Generates a crisp styled pairing QR bitmap locally via Sol Next's zero-dependency [SolQrEngine]. */
    fun generatePairingQr(url: String, sizePx: Int = 440): Bitmap? {
        val clean = url.trim()
        if (clean.isEmpty()) return null
        val host = runCatching { Uri.parse(clean).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        if (host.isBlank() || host == "localhost" || host == "::1" || host == "0.0.0.0" || host.startsWith("127.") || host.startsWith("169.254.")) {
            return null
        }
        return SolQrEngine.renderStyledQrBitmap(
            content = clean,
            sizePx = sizePx,
            eccLevel = SolQrEngine.EccLevel.H,
            quietZoneModules = 3,
            roundedStyle = true,
            centerLabel = "SOL",
        )
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching { s.soTimeout = CLIENT_SOCKET_TIMEOUT_MS }
            val remoteAddr = s.inetAddress
            if (remoteAddr == null || !remoteAddr.isLoopbackAddress) {
                writeHttp(s, 403, "application/json; charset=utf-8", """{"ok":false,"error":"loopback_only"}""")
                return
            }
            val clientIp = runCatching { remoteAddr.hostAddress }.getOrNull().orEmpty().ifBlank { "127.0.0.1" }
            val rawReq = readHttpRequest(s) ?: return
            val headerEndIdx = rawReq.indexOf("\r\n\r\n").let { idx ->
                if (idx >= 0) idx else rawReq.indexOf("\n\n")
            }
            val headerSection = if (headerEndIdx >= 0) rawReq.substring(0, headerEndIdx) else rawReq
            val bodySection = if (headerEndIdx >= 0) {
                val delimLen = if (rawReq.startsWith("\r\n\r\n", headerEndIdx)) 4 else 2
                rawReq.substring((headerEndIdx + delimLen).coerceAtMost(rawReq.length))
            } else {
                ""
            }

            val firstLine = headerSection.lineSequence().firstOrNull()?.trim().orEmpty()
            val parts = firstLine.split(' ')
            if (parts.size < 2) {
                writeHttp(s, 400, "text/plain; charset=utf-8", "Bad Request")
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')

            // Collect normalized HTTP headers and separate PIN vs per-session token headers
            val headers = LinkedHashMap<String, String>()
            var headerSessionToken = ""
            var headerPin = ""
            headerSection.lineSequence().drop(1).forEach { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) return@forEach
                val k = line.substring(0, colon).trim().lowercase(Locale.US)
                val v = line.substring(colon + 1).trim()
                if (k.isNotEmpty() && k !in headers) {
                    headers[k] = v
                }
                when (k) {
                    "x-sol-token" -> headerSessionToken = v
                    "x-sol-pin" -> headerPin = v
                    "authorization" -> {
                        if (headerSessionToken.isBlank() && v.startsWith("Bearer ", ignoreCase = true)) {
                            headerSessionToken = v.substring(7).trim()
                        }
                    }
                }
            }

            if (isCrossOriginOrCsrfBlocked(headers, boundPort)) {
                writeHttp(s, 403, "application/json; charset=utf-8", """{"ok":false,"error":"csrf_blocked"}""")
                return
            }

            val lockedSec = checkIpLockoutRemainingSec(clientIp)
            if (lockedSec > 0L) {
                writeHttp(
                    s,
                    429,
                    "application/json; charset=utf-8",
                    """{"ok":false,"error":"rate_limited","retryAfterSec":$lockedSec}""",
                )
                return
            }

            when (path) {
                "/", "/index.html" -> {
                    if (method != "GET") {
                        writeHttp(s, 405, "text/plain; charset=utf-8", "Method Not Allowed")
                        return
                    }
                    // Never accept `?pin=` in URL query string or embed session tokens in HTML;
                    // the same-origin UI pairs via POST /api/pair to exchange PIN for the per-session token.
                    writeHttp(s, 200, "text/html; charset=utf-8", buildCarCockpitHtml(""))
                }

                "/api/pair" -> {
                    if (method != "POST") {
                        writeHttp(s, 405, "application/json; charset=utf-8", """{"ok":false,"error":"method_not_allowed"}""")
                        return
                    }
                    val bodyParams = parseQueryParams(bodySection)
                    val suppliedPin = headerPin.ifBlank { bodyParams["pin"].orEmpty() }
                    if (!isPinValid(suppliedPin)) {
                        val retryAfter = recordAuthFailure(clientIp)
                        if (retryAfter > 0L) {
                            writeHttp(s, 429, "application/json; charset=utf-8", """{"ok":false,"error":"rate_limited","retryAfterSec":$retryAfter}""")
                        } else {
                            writeHttp(s, 403, "application/json; charset=utf-8", """{"ok":false,"error":"invalid_pin"}""")
                        }
                        return
                    }
                    clearAuthFailures(clientIp)
                    val tokenJson = buildJsonObject {
                        put("ok", true)
                        put("token", currentSessionToken)
                    }.toString()
                    writeHttp(s, 200, "application/json; charset=utf-8", tokenJson)
                }

                "/api/status" -> {
                    if (method != "GET") {
                        writeHttp(s, 405, "application/json; charset=utf-8", """{"ok":false,"error":"method_not_allowed"}""")
                        return
                    }
                    if (!isSessionTokenValid(headerSessionToken)) {
                        val retryAfter = recordAuthFailure(clientIp)
                        if (retryAfter > 0L) {
                            writeHttp(s, 429, "application/json; charset=utf-8", """{"ok":false,"error":"rate_limited","retryAfterSec":$retryAfter}""")
                        } else {
                            writeHttp(s, 403, "application/json; charset=utf-8", """{"ok":false,"error":"invalid_auth"}""")
                        }
                        return
                    }
                    clearAuthFailures(clientIp)
                    writeHttp(s, 200, "application/json; charset=utf-8", buildStatusJson())
                }

                "/api/action" -> {
                    if (method != "POST") {
                        writeHttp(s, 405, "application/json; charset=utf-8", """{"ok":false,"error":"method_not_allowed"}""")
                        return
                    }
                    // Strictly require per-session auth token (never accept PIN or query-string params)
                    // and require explicit same-origin X-Sol-Token header to prevent form-based CSRF.
                    if (!isSessionTokenValid(headerSessionToken)) {
                        val retryAfter = recordAuthFailure(clientIp)
                        if (retryAfter > 0L) {
                            writeHttp(s, 429, "application/json; charset=utf-8", """{"ok":false,"error":"rate_limited","retryAfterSec":$retryAfter}""")
                        } else {
                            writeHttp(s, 403, "application/json; charset=utf-8", """{"ok":false,"error":"invalid_auth"}""")
                        }
                        return
                    }
                    clearAuthFailures(clientIp)
                    val bodyParams = parseQueryParams(bodySection)
                    val cmd = bodyParams["cmd"].orEmpty().trim()
                    val text = bodyParams["text"].orEmpty().trim()
                    val msg = executeRemoteAction(cmd, text)
                    val json = buildJsonObject {
                        put("ok", true)
                        put("message", msg)
                    }.toString()
                    writeHttp(s, 200, "application/json; charset=utf-8", json)
                }

                else -> {
                    writeHttp(s, 404, "text/plain; charset=utf-8", "Not Found")
                }
            }
        }
    }

    private fun readHttpRequest(socket: Socket): String? = runCatching {
        val input = BufferedInputStream(socket.getInputStream())
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        var headerEndByte = -1
        var expectedTotalBytes = -1
        while (total < MAX_REQUEST_BYTES) {
            val n = runCatching { input.read(buf) }.getOrDefault(-1)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
            val bytes = out.toByteArray()
            if (headerEndByte < 0) {
                headerEndByte = findHeaderEnd(bytes)
                if (headerEndByte >= 0) {
                    val headerText = String(bytes, 0, headerEndByte, StandardCharsets.UTF_8)
                    val contentLen = headerText.lineSequence()
                        .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.toIntOrNull()
                        ?.coerceIn(0, MAX_REQUEST_BYTES - headerEndByte)
                        ?: 0
                    expectedTotalBytes = (headerEndByte + contentLen).coerceAtMost(MAX_REQUEST_BYTES)
                }
            }
            if (expectedTotalBytes > 0 && total >= expectedTotalBytes) {
                break
            }
        }
        out.takeIf { it.size() > 0 }?.toString(StandardCharsets.UTF_8.name())
    }.getOrNull()

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        for (i in 0 until bytes.size - 1) {
            if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                return i + 2
            }
        }
        return -1
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        query.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val eq = pair.indexOf('=')
            val rawK = if (eq >= 0) pair.substring(0, eq) else pair
            val rawV = if (eq >= 0) pair.substring(eq + 1) else ""
            val k = runCatching { URLDecoder.decode(rawK, "UTF-8") }.getOrDefault(rawK)
            val v = runCatching { URLDecoder.decode(rawV, "UTF-8") }.getOrDefault(rawV)
            if (k.isNotBlank()) map[k] = v
        }
        return map
    }

    private fun writeHttp(socket: Socket, status: Int, contentType: String, body: String) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            else -> "Error"
        }
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store, no-cache\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Cross-Origin-Resource-Policy: same-origin\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        runCatching {
            val out = socket.getOutputStream()
            out.write(headers)
            out.write(bodyBytes)
            out.flush()
        }
    }

    private fun buildStatusJson(): String = runCatching {
        val app = boundApp
        val now = Date()
        val timeText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        val dateText = SimpleDateFormat("MM月dd日 EEEE", Locale.CHINA).format(now)
        if (app == null) {
            return@runCatching buildJsonObject {
                put("ok", true)
                put("time", timeText)
                put("date", dateText)
                put("voiceStatus", "等待连接")
            }.toString()
        }

        val voice = app.liveVoice.state.value
        val media = app.openMedia.state.value
        val map = app.openMap.state.value
        val notifOn = app.settings.notificationVoiceReadout.value
        val liveTurn = app.session.liveTurn.value
        val perception = app.personalPerception.livePerception.value

        val route = map.activeRoute
        val navStep = route?.steps?.getOrNull(map.activeStepIndex)?.instructionZh.orEmpty()
        val voicePhaseLabel = when {
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> "正在聆听 · 直接开口说话"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "Sol 正在播报回复"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING -> "正在思考与执行…"
            voice.active -> "实时语音运行中"
            else -> "语音待命 · 点击下方大按钮唤醒"
        }

        buildJsonObject {
            put("ok", true)
            put("time", timeText)
            put("date", dateText)
            put("voiceActive", voice.active)
            put("voicePhase", voice.phase.name)
            put("voiceStatus", voicePhaseLabel)
            put("userText", SolCarReplyCache.resolveUserText(voice).take(160))
            put("aiReply", SolCarReplyCache.resolveReply(voice, liveTurn?.streamedReply).take(320))
            put("speakerSpeaking", app.voiceSpeaker.speaking.value)
            put("mediaTitle", media.currentAudio?.title ?: "开源车载音乐 / 电台待命")
            put("mediaArtist", media.currentAudio?.artistOrSource ?: "曲库 ${media.audioLibrary.size} 首")
            put("mediaPlaying", media.isAudioPlaying)
            put("navDest", route?.destination?.name.orEmpty())
            put("navDistance", route?.let { SolOpenMapEngine.formatDistanceZh(it.distanceMeters) }.orEmpty())
            put("navDuration", route?.let { SolOpenMapEngine.formatDurationZh(it.durationSeconds) }.orEmpty())
            put("navStep", navStep.ifBlank { map.statusNote })
            put("navActive", route != null)
            put("notifReadout", notifOn && NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName))
            put("batteryPct", perception.batteryPct)
            put("isCharging", perception.isCharging)
            put("audioRoute", SolAudioDeviceDetector.outputRouteLabel(app))
        }.toString()
    }.getOrElse {
        """{"ok":false,"error":"status_unavailable"}"""
    }

    private fun executeRemoteAction(cmd: String, text: String): String {
        val app = boundApp ?: return "Sol Next 尚未就绪"
        val seq = requestCounter.incrementAndGet()
        val reply = runCatching {
            when (cmd) {
                "voice_toggle" -> {
                    if (!app.liveVoice.hasRecordAudioPermission()) {
                        app.voiceSpeaker.speak("请先在手机端开启麦克风权限。", force = true)
                        "请先在手机端授予麦克风权限"
                    } else {
                        app.voiceSpeaker.stop()
                        app.openMedia.pauseAudioIfPlaying()
                        if (app.liveVoice.state.value.active) {
                            app.liveVoice.toggleOrbVoice()
                            "已触发打断 / 发送语音"
                        } else {
                            app.liveVoice.start(continuous = true)
                            "已开启免提连续语音对话"
                        }
                    }
                }

                "voice_stop" -> {
                    app.liveVoice.stop()
                    app.voiceSpeaker.stop()
                    app.notificationReader.stop()
                    "已停止语音与播报"
                }

                "daily_brief" -> {
                    val reqId = remoteConverseSeq.incrementAndGet()
                    val replyBuilder = StringBuilder()
                    app.openMedia.pauseAudioIfPlaying()
                    SolCarReplyCache.update(query = "今日简报", reply = "正在生成今日驾驶简报…")
                    app.session.converse(
                        text = "简短播报当前时间、今日安排与一条实用建议（60字内，适合开车听）",
                        speakReply = true,
                        voiceMode = true,
                        onToken = onToken@{ chunk ->
                            if (reqId != remoteConverseSeq.get()) return@onToken
                            if (chunk.isNotEmpty()) {
                                val accumulated = synchronized(replyBuilder) {
                                    replyBuilder.append(chunk)
                                    replyBuilder.toString().replace('\n', ' ').trim()
                                }
                                if (accumulated.isNotBlank()) {
                                    SolCarReplyCache.update(query = "今日简报", reply = accumulated)
                                }
                            }
                        },
                        onFinished = onFinished@{ replyText, err ->
                            if (reqId != remoteConverseSeq.get()) return@onFinished
                            val accumulated = synchronized(replyBuilder) {
                                replyBuilder.toString().replace('\n', ' ').trim()
                            }
                            val finalMsg = replyText.replace('\n', ' ').trim()
                                .ifBlank { accumulated }
                                .ifBlank { err?.let { "简报获取失败：$it" } ?: "今日简报已播报" }
                            SolCarReplyCache.update(query = "今日简报", reply = finalMsg)
                        },
                    )
                    "正在手机/车载音响播报今日简报"
                }

                "media_toggle" -> {
                    app.openMedia.togglePlayPause()
                    val st = app.openMedia.state.value
                    st.statusMessage.ifBlank { "已切换播放状态" }
                }

                "media_next" -> {
                    app.openMedia.nextAudio()
                    "已切换下一首"
                }

                "media_prev" -> {
                    app.openMedia.prevAudio()
                    "已切换上一首"
                }

                "nav_speak" -> {
                    val map = app.openMap.state.value
                    val route = map.activeRoute
                    if (route != null) {
                        val step = route.steps.getOrNull(map.activeStepIndex)?.instructionZh.orEmpty()
                        if (!map.navigating) {
                            app.openMap.startNavigation { app.voiceSpeaker.speak(it, force = true) }
                        } else if (step.isNotBlank()) {
                            app.voiceSpeaker.speak(step, force = true)
                        }
                        "正在播报当前导航步骤"
                    } else {
                        app.voiceSpeaker.speak("当前尚未规划路线，请用语音说出目的地。", force = true)
                        "暂无规划路线，请用语音说出目的地"
                    }
                }

                "nav_next" -> {
                    val route = app.openMap.state.value.activeRoute
                    if (route != null) {
                        app.openMap.nextStep { app.voiceSpeaker.speak(it, force = true) }
                        "已推进并播报下一步导航指引"
                    } else {
                        "当前暂无规划路线"
                    }
                }

                "toggle_notif" -> {
                    val hasPerm = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
                    val currentlyEffective = app.settings.notificationVoiceReadout.value && hasPerm
                    val next = !currentlyEffective
                    if (next && !hasPerm) {
                        "请先在手机系统「通知使用权」中授权 Sol Next 后再开启播报"
                    } else {
                        app.settings.setNotificationVoiceReadout(next)
                        if (next) {
                            app.voiceSpeaker.speak("已开启开车通知语音朗读，自动隐藏验证码。", force = true)
                            "已开启开车通知语音朗读"
                        } else {
                            app.notificationReader.stop()
                            "已关闭通知语音朗读"
                        }
                    }
                }

                "ask" -> {
                    val clean = text.trim().take(200)
                    if (clean.isEmpty()) {
                        "请输入指令内容"
                    } else {
                        val reqId = remoteConverseSeq.incrementAndGet()
                        val replyBuilder = StringBuilder()
                        app.openMedia.pauseAudioIfPlaying()
                        SolCarReplyCache.update(query = clean, reply = "正在思考回复…")
                        app.session.converse(
                            text = clean,
                            speakReply = true,
                            voiceMode = true,
                            onToken = onToken@{ chunk ->
                                if (reqId != remoteConverseSeq.get()) return@onToken
                                if (chunk.isNotEmpty()) {
                                    val accumulated = synchronized(replyBuilder) {
                                        replyBuilder.append(chunk)
                                        replyBuilder.toString().replace('\n', ' ').trim()
                                    }
                                    if (accumulated.isNotBlank()) {
                                        SolCarReplyCache.update(query = clean, reply = accumulated)
                                    }
                                }
                            },
                            onFinished = onFinished@{ replyText, err ->
                                if (reqId != remoteConverseSeq.get()) return@onFinished
                                val accumulated = synchronized(replyBuilder) {
                                    replyBuilder.toString().replace('\n', ' ').trim()
                                }
                                val finalMsg = replyText.replace('\n', ' ').trim()
                                    .ifBlank { accumulated }
                                    .ifBlank { err?.let { "执行失败：$it" } ?: "已完成指令" }
                                SolCarReplyCache.update(query = clean, reply = finalMsg)
                            },
                        )
                        "已发送指令：$clean"
                    }
                }

                else -> "未知指令：$cmd"
            }
        }.getOrElse { err ->
            "指令执行异常：${err.message?.take(60) ?: err.javaClass.simpleName}"
        }
        _state.update { it.copy(lastClientAction = "#$seq · $reply") }
        return reply
    }

    private fun buildCarCockpitHtml(initialToken: String): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<title>Sol Next · 车机浏览器驾驶舱</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  body { margin:0; padding:18px; background:#070A0F; color:#F2F6FC; font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; }
  .top { display:flex; justify-content:space-between; align-items:center; gap:14px; margin-bottom:16px; }
  .clock { font-size:44px; font-weight:800; letter-spacing:1px; line-height:1; }
  .meta { color:#9FB0C8; font-size:15px; margin-top:4px; }
  .pill { background:#13233B; color:#8AB4F8; border:1px solid #2A4B7C; padding:8px 14px; border-radius:999px; font-weight:700; font-size:14px; }
  .grid { display:grid; grid-template-columns: 1.25fr 1fr; gap:16px; }
  @media (max-width: 780px) { .grid { grid-template-columns: 1fr; } }
  .card { background:#111824; border:1px solid #243247; border-radius:20px; padding:18px; display:flex; flex-direction:column; gap:12px; }
  .label { color:#8AB4F8; font-size:15px; font-weight:700; }
  .reply { font-size:22px; font-weight:700; line-height:1.45; min-height:84px; }
  .sub { color:#9FB0C8; font-size:15px; line-height:1.4; }
  .row { display:flex; gap:10px; flex-wrap:wrap; }
  button { flex:1; min-height:66px; border-radius:16px; border:1px solid #2C3D57; background:#1B2638; color:#FFF; font-size:18px; font-weight:700; padding:12px 14px; cursor:pointer; }
  button:active { transform:scale(0.98); opacity:0.9; }
  .primary { background:#1A73E8; border-color:#4285F4; }
  .green { background:#137333; border-color:#34A853; }
  .danger { background:#8C1D18; border-color:#EA4335; }
  .askbar { display:flex; gap:10px; margin-top:4px; }
  input { flex:1; min-height:56px; border-radius:14px; border:1px solid #2C3D57; background:#0B1018; color:#FFF; font-size:17px; padding:0 14px; }
  #pinGate { max-width:420px; margin:60px auto; text-align:center; }
  #toast { position:fixed; bottom:18px; left:50%; transform:translateX(-50%); background:#1A73E8; color:#fff; padding:10px 20px; border-radius:999px; font-size:15px; font-weight:700; display:none; }
</style>
</head>
<body>
<div id="pinGate" class="card" style="display:none;">
  <div class="label">🔐 Sol Next 车机浏览器配对</div>
  <div class="sub">请输入手机端显示的 6 位安全配对码</div>
  <input id="pinInput" type="text" maxlength="6" autocomplete="off" autocapitalize="characters" placeholder="输入 6 位安全配对码" style="text-transform:uppercase;letter-spacing:3px;text-align:center;" />
  <button class="primary" onclick="unlockWithPin()">立即连接驾驶舱</button>
</div>
<div id="cockpit" style="display:none;">
  <div class="top">
    <div>
      <div id="clock" class="clock">--:--</div>
      <div id="meta" class="meta">正在连接手机 Sol Next…</div>
    </div>
    <div id="badge" class="pill">🚗 Sol Next 全车系投屏</div>
  </div>
  <div class="grid">
    <div class="card">
      <div id="voiceStatus" class="label">🎙️ 语音待命</div>
      <div id="userText" class="sub">你：等待语音指令…</div>
      <div id="aiReply" class="reply">点击下方大按钮直接开始语音对话，或播报今日驾驶简报。</div>
      <div class="row">
        <button id="voiceBtn" class="primary" onclick="act('voice_toggle')">🎙️ 语音对话</button>
        <button class="danger" onclick="act('voice_stop')">⏹ 停止</button>
      </div>
      <div class="row">
        <button onclick="act('daily_brief')">⚡ 今日简报</button>
        <button id="notifBtn" onclick="act('toggle_notif')">🔔 通知朗读</button>
      </div>
      <div class="askbar">
        <input id="askInput" type="text" placeholder="停车时可输入指令发送给 Sol…" />
        <button class="primary" style="flex:0 0 110px;min-height:56px;" onclick="sendAsk()">发送</button>
      </div>
    </div>
    <div style="display:flex;flex-direction:column;gap:16px;">
      <div class="card">
        <div id="navTitle" class="label">🗺️ 开源车载导航</div>
        <div id="navStep" class="reply" style="font-size:20px;min-height:58px;">等待路线规划…</div>
        <div class="row">
          <button class="green" onclick="act('nav_speak')">🔊 播报路线</button>
          <button onclick="act('nav_next')">➡️ 下一步</button>
        </div>
      </div>
      <div class="card">
        <div id="mediaTitle" class="label">🎵 开源车载音乐</div>
        <div id="mediaArtist" class="sub">电台与本地曲库就绪</div>
        <div class="row">
          <button onclick="act('media_prev')">⏮ 上一首</button>
          <button id="playBtn" class="primary" onclick="act('media_toggle')">▶ 播放</button>
          <button onclick="act('media_next')">⏭ 下一首</button>
        </div>
      </div>
    </div>
  </div>
</div>
<div id="toast"></div>
<script>
let TOKEN = ${if (initialToken.isNotEmpty()) "\"$initialToken\"" else "\"\""};
try { if (window.location.search.indexOf('pin=') >= 0) history.replaceState(null, '', '/'); } catch (e) {}
function showToast(m) {
  const el = document.getElementById('toast');
  el.textContent = m; el.style.display = 'block';
  clearTimeout(window._tt); window._tt = setTimeout(() => el.style.display = 'none', 2600);
}
async function unlockWithPin() {
  const v = (document.getElementById('pinInput').value || '').trim().toUpperCase();
  if (v.length < 6) { showToast('请输入 6 位安全配对码'); return; }
  try {
    const r = await fetch('/api/pair', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'X-Sol-Pin': v },
      body: 'pin=' + encodeURIComponent(v)
    });
    if (r.status === 429) {
      const d = await r.json().catch(() => ({}));
      showToast('尝试次数过多，请 ' + (d.retryAfterSec || 300) + ' 秒后重试');
      return;
    }
    if (!r.ok) { showToast('配对码错误，请核对手机端'); return; }
    const d = await r.json();
    if (d && d.token) {
      TOKEN = d.token;
      poll();
    }
  } catch (e) { showToast('连接手机超时，请检查热点或 USB 共享'); }
}
async function act(cmd, text) {
  if (!TOKEN) { showPinGate(); return; }
  try {
    let body = 'cmd=' + encodeURIComponent(cmd);
    if (text) body += '&text=' + encodeURIComponent(text);
    const r = await fetch('/api/action', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded',
        'X-Sol-Token': TOKEN
      },
      body: body
    });
    if (r.status === 429) { showToast('操作受限，请稍后重试'); return; }
    if (r.status === 403) { TOKEN = ''; showPinGate(); return; }
    const d = await r.json();
    if (d.message) showToast(d.message);
    poll();
  } catch (e) { showToast('连接手机超时，请检查热点或 USB 共享'); }
}
function sendAsk() {
  const inp = document.getElementById('askInput');
  const txt = (inp.value || '').trim();
  if (!txt) return;
  inp.value = '';
  act('ask', txt);
}
function showPinGate() {
  document.getElementById('cockpit').style.display = 'none';
  document.getElementById('pinGate').style.display = 'flex';
}
async function poll() {
  if (!TOKEN) { showPinGate(); return; }
  try {
    const r = await fetch('/api/status', {
      method: 'GET',
      headers: { 'X-Sol-Token': TOKEN }
    });
    if (r.status === 429) { showToast('请求受限，请稍后重试'); return; }
    if (r.status === 403) { TOKEN = ''; showPinGate(); return; }
    const d = await r.json();
    document.getElementById('pinGate').style.display = 'none';
    document.getElementById('cockpit').style.display = 'block';
    document.getElementById('clock').textContent = d.time || '--:--';
    const bat = d.batteryPct >= 0 ? ('电量 ' + d.batteryPct + '%' + (d.isCharging ? ' 充电中' : '')) : '状态良好';
    document.getElementById('meta').textContent = (d.date || '') + ' · ' + bat + ' · ' + (d.audioRoute || '');
    document.getElementById('voiceStatus').textContent = '🎙️ ' + (d.voiceStatus || '语音待命');
    document.getElementById('userText').textContent = d.userText ? ('你：' + d.userText) : '你：等待语音指令…';
    document.getElementById('aiReply').textContent = d.aiReply || '点击下方大按钮直接开始语音对话，或播报今日简报。';
    document.getElementById('voiceBtn').textContent = d.voiceActive ? '🎙️ 打断 / 继续说' : '🎙️ 语音对话';
    document.getElementById('notifBtn').textContent = d.notifReadout ? '🔔 通知朗读：开' : '🔕 通知朗读：关';
    document.getElementById('navTitle').textContent = d.navDest ? ('🗺️ 前往 ' + d.navDest + ' · ' + d.navDistance + ' (' + d.navDuration + ')') : '🗺️ 开源车载导航';
    document.getElementById('navStep').textContent = d.navStep || '等待路线规划…';
    document.getElementById('mediaTitle').textContent = (d.mediaPlaying ? '🎵 正在播放：' : '🎵 ') + (d.mediaTitle || '开源音乐');
    document.getElementById('mediaArtist').textContent = d.mediaArtist || '';
    document.getElementById('playBtn').textContent = d.mediaPlaying ? '⏸ 暂停' : '▶ 播放';
  } catch (e) {}
}
poll();
setInterval(poll, 1200);
</script>
</body>
</html>"""
}

// =================================================================================================
// 3. Multi-Brand / Multi-Protocol / Multi-Tool Car Ecosystem Matrix (8 Major Standards)
// =================================================================================================

enum class CarProtocolId {
    ANDROID_AUTO,
    DUAL_TYPEC_DP,
    WEB_COCKPIT,
    MIRACAST_WFD,
    HUAWEI_HICAR,
    XIAOMI_CARWITH,
    BAIDU_CARLIFE,
    ICCOA_CARLINK_BOX,
}

data class CarProtocolItem(
    val id: CarProtocolId,
    val icon: String,
    val name: String,
    val badge: String,
    val vehicles: String,
    val statusText: String,
    val available: Boolean,
    val activeNow: Boolean,
    val detectedPackage: String?,
    val primaryActionLabel: String,
    val installFallbackName: String? = null,
    val installFallbackPkg: String? = null,
)

/**
 * Probes and launches 8 major wired, wireless, and Dual Type-C car projection ecosystems with
 * graceful system-settings and `app.universalInstaller` fallbacks.
 */
object SolCarProtocolMatrix {

    private const val PKG_ANDROID_AUTO = "com.google.android.projection.gearhead"
    private val PKGS_HICAR = listOf(
        "com.huawei.hicar",
        "com.huawei.ohos.car",
        "com.hihonor.carconnect",
        "com.hihonor.hicar",
        "com.huawei.hms.car",
        "com.hihonor.magiclink",
        "com.hihonor.magiccar",
    )
    private val PKGS_CARWITH = listOf(
        "com.miui.carlink",
        "com.xiaomi.carwith",
        "com.mi.car.mobile",
        "com.xiaomi.carlink",
    )
    private val PKGS_CARLIFE = listOf(
        "com.baidu.carlife",
        "com.baidu.carlifevehicle",
        "com.baidu.carlife.xiaomi",
        "com.baidu.carlife.vivo",
        "com.baidu.carlife.oppo",
        "com.baidu.carlife.samsung",
        "com.baidu.carlife.honor",
        "com.baidu.carlife.meizu",
        "com.baidu.carlife.oneplus",
    )
    private val PKGS_ICCOA_BOX = listOf(
        "com.iccoa.carlink",
        "com.oplus.carlink",
        "com.heytap.carlink",
        "com.coloros.carlink",
        "com.vivo.car.networking",
        "com.vivo.carlauncher",
        "com.vivo.joviincar",
        "com.flyme.auto.link",
        "com.flyme.link",
        "com.meizu.flymelink",
        "com.upuphone.star.launcher",
        "net.easyconn",
        "net.easyconn.carman",
        "com.carbit.link",
        "cn.manstep.phonemirrorBox",
        "com.carlinkit.autokit",
        "com.tencent.wecar",
        "com.baidu.duer.auto",
    )

    fun isInCarUiMode(context: Context): Boolean {
        val mgr = runCatching {
            context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        }.getOrNull()
        return runCatching {
            mgr?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)
    }

    fun isPackageInstalled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
    }

    private fun firstInstalledPackage(context: Context, candidates: List<String>): String? =
        candidates.firstOrNull { isPackageInstalled(context, it) }

    fun probeAll(
        context: Context,
        externalState: ExternalDisplayState,
        webState: WebCockpitState,
    ): List<CarProtocolItem> {
        val inCarMode = isInCarUiMode(context)
        val aaInstalled = isPackageInstalled(context, PKG_ANDROID_AUTO)
        val hicarPkg = firstInstalledPackage(context, PKGS_HICAR)
        val carWithPkg = firstInstalledPackage(context, PKGS_CARWITH)
        val carLifePkg = firstInstalledPackage(context, PKGS_CARLIFE)
        val iccoaPkg = firstInstalledPackage(context, PKGS_ICCOA_BOX)

        val hasExternalDisplay = externalState.externalDisplays.isNotEmpty()
        val hasWirelessDisplay = externalState.externalDisplays.any { it.transportHint.contains("无线") }

        return listOf(
            CarProtocolItem(
                id = CarProtocolId.ANDROID_AUTO,
                icon = "🚗",
                name = "Android Auto 官方车机投屏",
                badge = "有线 Type-C / 无线",
                vehicles = "奔驰 / 宝马 / 奥迪 / 大众 / 丰田 / 本田 / 福特 / 海外全系及无线盒子",
                statusText = when {
                    inCarMode -> "已连接车机屏幕 · Sol 仪表盘与媒体栏运行中"
                    aaInstalled -> "已安装 (Gearhead) · 插 Type-C 线或连无线盒子即自动投屏"
                    else -> "未安装 Gearhead · 点右侧可装包或直接用下方浏览器/副屏投屏"
                },
                available = aaInstalled,
                activeNow = inCarMode,
                detectedPackage = if (aaInstalled) PKG_ANDROID_AUTO else null,
                primaryActionLabel = if (aaInstalled) "打开设置" else "去安装",
                installFallbackName = "Android Auto",
                installFallbackPkg = PKG_ANDROID_AUTO,
            ),
            CarProtocolItem(
                id = CarProtocolId.DUAL_TYPEC_DP,
                icon = "🔌",
                name = "有线双 Type-C 直连副屏（DP / HDMI）",
                badge = "双 Type-C 视频一线通",
                vehicles = "支持 DP Alt Mode / HDMI 输入的车机大屏、便携车载屏、AR 眼镜",
                statusText = when {
                    externalState.projecting -> "正在投射：${externalState.activeDisplayName}"
                    hasExternalDisplay -> {
                        val d = externalState.externalDisplays.first()
                        "已识别副屏 ${d.name} (${d.widthPx}×${d.heightPx}) · 可一键直投"
                    }
                    externalState.usbState.usbConnected -> "已插 USB-C 线 · 若为 DP 视频线请切换车机 HDMI/Type-C 信号源"
                    else -> "插入支持视频传输的双 Type-C 线（USB 3.1/DP）自动识别副屏"
                },
                available = hasExternalDisplay,
                activeNow = externalState.projecting,
                detectedPackage = null,
                primaryActionLabel = when {
                    externalState.projecting -> "停止直投"
                    hasExternalDisplay -> "立即直投"
                    else -> "USB 设置"
                },
            ),
            CarProtocolItem(
                id = CarProtocolId.WEB_COCKPIT,
                icon = "🌐",
                name = "全车系车机浏览器投屏（零装包）",
                badge = "Wi-Fi / 热点 / 双 Type-C 共享",
                vehicles = "特斯拉 / 比亚迪 DiLink / 理想 / 蔚来 / 小鹏 / 极氪 / 鸿蒙 / 任意后装安卓车机",
                statusText = when {
                    webState.running && webState.primaryUrl.isNotBlank() ->
                        "运行中 · ${webState.primaryUrl}（配对码 ${webState.pin}）"
                    webState.running -> "服务已开 · 请开启手机热点或 Type-C USB 网络共享"
                    else -> "免装车机 App · 开启后车机浏览器扫码或输入网址即可大屏控车"
                },
                available = true,
                activeNow = webState.running,
                detectedPackage = null,
                primaryActionLabel = if (webState.running) "停止服务" else "开启投屏",
            ),
            CarProtocolItem(
                id = CarProtocolId.MIRACAST_WFD,
                icon = "📺",
                name = "无线投屏 Miracast / Wi-Fi Display",
                badge = "无线同屏 / 扩展屏",
                vehicles = "支持 Miracast / 无线显示协议的国产及后装智能中控屏",
                statusText = if (hasWirelessDisplay) {
                    "已连接无线扩展屏 · 支持直接投射宽屏仪表盘"
                } else {
                    "系统原生支持 · 点右侧打开系统无线投屏扫描车机屏幕"
                },
                available = true,
                activeNow = externalState.projecting && hasWirelessDisplay,
                detectedPackage = null,
                primaryActionLabel = if (hasWirelessDisplay && !externalState.projecting) "投射仪表盘" else "打开无线投屏",
            ),
            CarProtocolItem(
                id = CarProtocolId.HUAWEI_HICAR,
                icon = "🚘",
                name = "华为 HiCar / 荣耀车联",
                badge = "有线 Type-C / 无线",
                vehicles = "问界 / 比亚迪 / 吉利 / 长安 / 奇瑞 / 沃尔沃及 HiCar 无线盒子",
                statusText = if (hicarPkg != null) {
                    "已检测到组件 ($hicarPkg) · 支持蓝牙/双 Type-C 线直连"
                } else {
                    "未检测到系统 HiCar 组件（华为/荣耀机型内置，其他机型可用浏览器或 CarLife）"
                },
                available = hicarPkg != null,
                activeNow = false,
                detectedPackage = hicarPkg,
                primaryActionLabel = if (hicarPkg != null) "打开车联" else "去商店查看",
                installFallbackName = "华为 HiCar",
                installFallbackPkg = "com.huawei.hicar",
            ),
            CarProtocolItem(
                id = CarProtocolId.XIAOMI_CARWITH,
                icon = "⚡",
                name = "小米 CarWith / 澎湃车联",
                badge = "有线 Type-C / 无线",
                vehicles = "小米汽车 SU7 / 兼容百度 CarLife 与 ICCOA 协议的 1400+ 车型",
                statusText = if (carWithPkg != null) {
                    "已检测到组件 ($carWithPkg) · 一键直达车联连接页"
                } else {
                    "未检测到小米 CarWith（小米/Redmi 澎湃 OS 内置）"
                },
                available = carWithPkg != null,
                activeNow = false,
                detectedPackage = carWithPkg,
                primaryActionLabel = if (carWithPkg != null) "打开 CarWith" else "去商店查看",
                installFallbackName = "小米 CarWith",
                installFallbackPkg = "com.miui.carlink",
            ),
            CarProtocolItem(
                id = CarProtocolId.BAIDU_CARLIFE,
                icon = "🧭",
                name = "百度 CarLife+ 通用车联",
                badge = "有线 Type-C / 无线",
                vehicles = "大众 / 丰田 / 本田 / 别克 / 现代 / 起亚 / 日产等绝大多数合资车机",
                statusText = if (carLifePkg != null) {
                    "已安装 ($carLifePkg) · 插双 Type-C 数据线即可直连车机"
                } else {
                    "未安装百度 CarLife+ · 通用合资车机推荐一键安装"
                },
                available = carLifePkg != null,
                activeNow = false,
                detectedPackage = carLifePkg,
                primaryActionLabel = if (carLifePkg != null) "打开 CarLife" else "一键安装",
                installFallbackName = "百度 CarLife+",
                installFallbackPkg = "com.baidu.carlife",
            ),
            CarProtocolItem(
                id = CarProtocolId.ICCOA_CARLINK_BOX,
                icon = "📦",
                name = "ICCOA Carlink & Carlinkit / AutoKit 盒子",
                badge = "多品牌开放车联 / 互联盒子",
                vehicles = "OPPO / vivo / 魅族 / 小米开放车联，以及君用/车连易等全车系 USB 互联盒子",
                statusText = if (iccoaPkg != null) {
                    "已检测到车联组件 ($iccoaPkg) · 支持有线/无线盒子即插即用"
                } else {
                    "未检测到 Carlink / AutoKit · 使用互联盒子时可一键安装配套组件"
                },
                available = iccoaPkg != null,
                activeNow = false,
                detectedPackage = iccoaPkg,
                primaryActionLabel = if (iccoaPkg != null) "打开车联" else "去安装",
                installFallbackName = "Carlink 车联",
                installFallbackPkg = "com.iccoa.carlink",
            ),
        )
    }

    fun triggerProtocolAction(
        context: Context,
        app: SolNextApp,
        item: CarProtocolItem,
    ): String {
        return when (item.id) {
            CarProtocolId.DUAL_TYPEC_DP -> {
                if (item.activeNow) {
                    SolCarExternalDisplayProjector.stopProjection()
                } else if (item.available) {
                    SolCarExternalDisplayProjector.startProjection(context, app)
                } else {
                    openUsbSettings(context)
                }
            }

            CarProtocolId.WEB_COCKPIT -> {
                if (item.activeNow) {
                    SolCarWebCockpitServer.stop()
                } else {
                    SolCarWebCockpitServer.start(app)
                }
            }

            CarProtocolId.MIRACAST_WFD -> {
                val ext = SolCarExternalDisplayProjector.state.value
                val hasWireless = ext.externalDisplays.any { it.transportHint.contains("无线") }
                if (hasWireless && !ext.projecting) {
                    val target = ext.externalDisplays.first { it.transportHint.contains("无线") }
                    SolCarExternalDisplayProjector.startProjection(context, app, target.displayId)
                } else {
                    openCastSettings(context)
                }
            }

            CarProtocolId.ANDROID_AUTO -> {
                if (item.available) {
                    openAndroidAutoSettings(context)
                } else {
                    app.universalInstaller.openStoreToInstall(
                        item.installFallbackName ?: "Android Auto",
                        item.installFallbackPkg ?: PKG_ANDROID_AUTO,
                    )
                }
            }

            CarProtocolId.HUAWEI_HICAR,
            CarProtocolId.XIAOMI_CARWITH,
            CarProtocolId.BAIDU_CARLIFE,
            CarProtocolId.ICCOA_CARLINK_BOX,
            -> {
                val pkg = item.detectedPackage
                if (!pkg.isNullOrBlank()) {
                    launchPackageOrFallback(context, pkg, item.name)
                } else {
                    app.universalInstaller.openStoreToInstall(
                        item.installFallbackName ?: item.name,
                        item.installFallbackPkg.orEmpty(),
                    )
                }
            }
        }
    }

    private fun launchPackageOrFallback(context: Context, pkg: String, label: String): String {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            val ok = runCatching {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                true
            }.getOrDefault(false)
            if (ok) return "已打开「$label」"
        }
        // Some OEM built-in carlink services have no launcher activity and live under Connected Devices settings
        val settingsFallback = openConnectedDevicesOrWirelessSettings(context)
        return "已检测到系统内置「$label」，$settingsFallback"
    }

    fun openAndroidAutoSettings(context: Context): String {
        val candidates = listOf(
            context.packageManager.getLaunchIntentForPackage(PKG_ANDROID_AUTO),
            Intent("com.google.android.projection.gearhead.SETTINGS").setPackage(PKG_ANDROID_AUTO),
            Intent(Settings.ACTION_CAST_SETTINGS),
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
        )
        for (intent in candidates) {
            if (intent == null) continue
            if (tryStartActivity(context, intent)) {
                return when {
                    intent.`package` == PKG_ANDROID_AUTO -> "已打开 Android Auto 车机投屏设置"
                    intent.action == Settings.ACTION_CAST_SETTINGS -> "未检测到 Android Auto 组件，已打开系统无线投屏设置"
                    else -> "已打开系统蓝牙设置，请连接车载蓝牙音频"
                }
            }
        }
        return "请在系统「设置 › 已连接的设备 › Android Auto」中连接车机"
    }

    fun openCastSettings(context: Context): String {
        val candidates = listOf(
            Intent(Settings.ACTION_CAST_SETTINGS),
            Intent("android.settings.WIFI_DISPLAY_SETTINGS"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for (intent in candidates) {
            if (tryStartActivity(context, intent)) {
                return "已打开系统无线投屏（Miracast / Wi-Fi Display）设置"
            }
        }
        return "请在系统设置中搜索「无线投屏 / 投屏」并选择车机屏幕"
    }

    fun openUsbSettings(context: Context): String {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            if (tryStartActivity(context, intent)) {
                return "已打开系统连接与 USB 共享设置（可开启「USB 网络共享」配合双 Type-C 零延迟浏览器投屏）"
            }
        }
        return "请在下拉通知栏将 USB 用途切换为「USB 网络共享」或「文件传输 / Android Auto」"
    }

    fun openBluetoothSettings(context: Context): String {
        return if (tryStartActivity(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) {
            "已打开蓝牙设置，请配对车载音响"
        } else {
            "请在系统设置中开启蓝牙并连接车机"
        }
    }

    private fun openConnectedDevicesOrWirelessSettings(context: Context): String {
        val candidates = listOf(
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            if (tryStartActivity(context, intent)) {
                return "已打开系统连接与车联设置页"
            }
        }
        return "请在系统「设置 › 更多连接 / 智慧车联」中完成连接"
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
