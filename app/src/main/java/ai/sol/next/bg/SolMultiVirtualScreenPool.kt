/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.os.SolOsAccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

/**
 * **Sol Next Multi-Virtual-Screen Parallel Pool & Human Takeover Controller**
 *
 * Supports:
 *  1. **Parallel Multi-Task Execution (up to 4 simultaneous Virtual Screens)**:
 *     Each slot runs an independent coroutine and (when wireless/USB helper is connected) its own
 *     real Android [SolVirtualDisplay] (`displayId`), or seamlessly falls back to a parallel
 *     isolated research/worker virtual screen so multi-screen workflows run everywhere.
 *  2. **Simultaneous Multi-Screen Live Display**:
 *     Serves live JPEG frames per slot (`encodeSlotFrameJpeg(slotId)`) so the UI renders 2–4
 *     Virtual Screens side-by-side simultaneously in real time.
 *  3. **Direct Human Takeover (`人工接管虚拟屏`)**:
 *     Users can pause AI on any single Virtual Screen slot while other slots keep running in
 *     parallel, tap/swipe/long-press/type/back/home directly inside that Virtual Screen, pull
 *     its app to the main screen, or hand control back to Sol to resume!
 */
class SolMultiVirtualScreenPool(private val app: SolNextApp) {

    @Serializable
    data class SlotView(
        val id: String,
        val index: Int,
        val title: String,
        val task: String,
        val appPkg: String,
        val displayId: Int,
        val backendMode: String, // "shell_vd" | "worker_screen"
        val status: String, // "running" | "human_takeover" | "done" | "error" | "idle"
        val humanTakeover: Boolean,
        val lastStep: String,
        val resultSummary: String = "",
        val frameVersion: Long = 0L,
        val updatedAtMs: Long = System.currentTimeMillis(),
        val frameWidth: Int = 360,
        val frameHeight: Int = 640,
        val isSecureProtected: Boolean = false,
        val statusBanner: String = "",
        val muted: Boolean = false,
    )

    @Serializable
    data class PoolSnapshot(
        val visible: Boolean,
        val activeCount: Int,
        val slots: List<SlotView>,
        val focusedSlotId: String? = null,
    )

    data class DirectedSlotCommand(
        val screenNumber: Int,
        val actionKind: String, // "run" | "open_app" | "takeover" | "resume" | "back" | "home" | "to_main" | "close" | "focus"
        val commandBody: String,
    )

    private class SlotIoItem(
        val run: () -> Unit,
        val onCancel: () -> Unit = {},
    )

    private data class StepLoopOutcome(
        val status: String, // "done" | "incomplete" | "error"
        val summary: String,
    )

    private class LiveSlot(
        val id: String,
        val index: Int,
        @Volatile var title: String,
        @Volatile var task: String,
        @Volatile var appPkg: String = "",
        @Volatile var vd: SolVirtualDisplay? = null,
        @Volatile var status: String = "idle",
        @Volatile var humanTakeover: Boolean = false,
        @Volatile var lastExecutionStatus: String = "idle",
        @Volatile var lastStep: String = "就绪",
        @Volatile var resultSummary: String = "",
        @Volatile var muted: Boolean = false,
        @Volatile var cachedGeomWidth: Int = 360,
        @Volatile var cachedGeomHeight: Int = 640,
        val frameVersionGen: AtomicLong = AtomicLong(1L),
        val takeoverGeneration: AtomicLong = AtomicLong(0L),
        @Volatile var updatedAtMs: Long = System.currentTimeMillis(),
        @Volatile var job: Job? = null,
        var frameJob: Job? = null,
        val inputChannel: Channel<SlotIoItem> = Channel(Channel.UNLIMITED),
        var inputJob: Job? = null,
        val logs: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList(),
    ) {
        fun nextFrameVersion(): Long = frameVersionGen.incrementAndGet()

        fun refreshCachedGeometry(activeVd: SolVirtualDisplay?) {
            if (activeVd == null) return
            val w = activeVd.width
            val h = activeVd.height
            if (w > 0 && h > 0) {
                cachedGeomWidth = w
                cachedGeomHeight = h
            }
        }

        fun toView(): SlotView {
            val activeVd = vd
            val onMain = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
            val geomW: Int
            val geomH: Int
            if (activeVd == null) {
                geomW = 360
                geomH = 640
            } else if (onMain) {
                // Zero Main-thread Binder IPC: read cached geometry directly!
                geomW = cachedGeomWidth.takeIf { it > 0 } ?: activeVd.bufferWidth.coerceAtLeast(1)
                geomH = cachedGeomHeight.takeIf { it > 0 } ?: activeVd.bufferHeight.coerceAtLeast(1)
            } else {
                refreshCachedGeometry(activeVd)
                geomW = cachedGeomWidth.takeIf { it > 0 } ?: 360
                geomH = cachedGeomHeight.takeIf { it > 0 } ?: 640
            }
            return SlotView(
                id = id,
                index = index,
                title = title,
                task = task,
                appPkg = appPkg,
                displayId = activeVd?.displayId ?: -index,
                backendMode = if (activeVd != null) "shell_vd" else "worker_screen",
                status = status,
                humanTakeover = humanTakeover,
                lastStep = lastStep,
                resultSummary = resultSummary,
                frameVersion = frameVersionGen.get(),
                updatedAtMs = updatedAtMs,
                frameWidth = geomW,
                frameHeight = geomH,
                isSecureProtected = activeVd?.isSecureProtected == true,
                statusBanner = activeVd?.statusBanner.orEmpty(),
                muted = muted,
            )
        }
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    private fun isOnMainLooper(): Boolean =
        runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    private fun startSlotInputWorkerLocked(slot: LiveSlot) {
        slot.inputJob?.cancel()
        slot.inputJob = scope.launch(Dispatchers.IO) {
            for (item in slot.inputChannel) {
                runCatching { item.run() }
            }
        }
    }

    private fun dispatchSlotIo(slot: LiveSlot, block: () -> Boolean): Boolean {
        if (isOnMainLooper()) {
            return slot.inputChannel.trySend(SlotIoItem(run = { block() })).isSuccess
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val sent = slot.inputChannel.trySend(
            SlotIoItem(
                run = {
                    try {
                        result.set(block())
                    } finally {
                        latch.countDown()
                    }
                },
                onCancel = { latch.countDown() },
            ),
        ).isSuccess
        if (!sent) return false
        runCatching { latch.await(8L, TimeUnit.SECONDS) }
        return result.get()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val slots = ConcurrentHashMap<String, LiveSlot>()
    private val order = mutableListOf<String>()
    private val lock = Any()
    private val seq = AtomicInteger(0)
    private val slotLiveTouchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-wall-live-touch").apply { isDaemon = true }
    }
    private val vdProvisionExecutor = java.util.concurrent.Executors.newFixedThreadPool(MAX_SLOTS) { r ->
        Thread(r, "sol-vd-provision").apply { isDaemon = true }
    }
    @Volatile
    private var lastPoolLockRenewMs: Long = 0L

    /** 0ms 120Hz 5-pointer sub-pixel live touch streaming for Multi-Screen Focus Mode (strict FIFO, zero snapshot churn!). */
    fun commitSlotMultiTouch(
        slotId: String,
        pointerIds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        states: IntArray,
        count: Int,
    ): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            s to v
        }
        val safeCount = minOf(count.coerceIn(0, 5), pointerIds.size, normXs.size, normYs.size, states.size)
        if (!slot.humanTakeover && safeCount > 0) {
            setHumanTakeover(slotId, true)
        }
        val idsCopy = pointerIds.copyOf(safeCount)
        val normXsCopy = FloatArray(safeCount) { i -> normXs[i].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f }
        val normYsCopy = FloatArray(safeCount) { i -> normYs[i].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f }
        val stCopy = states.copyOf(safeCount)
        slotLiveTouchExecutor.execute {
            runCatching { vd.commitMultiTouchFrameNorm(idsCopy, normXsCopy, normYsCopy, stCopy, safeCount) }
        }
        return true
    }

    /** Strict FIFO release of all held pointers on a Focus Mode slot (guaranteed zero ghost fingers). */
    fun releaseSlotLiveTouch(slotId: String) {
        val vd = synchronized(lock) { slots[slotId]?.vd } ?: return
        slotLiveTouchExecutor.execute {
            runCatching { vd.releaseTouchFrame() }
        }
    }

    /** Explicit 1-tap Mute / Unmute toggle for a Virtual Screen slot (with 2.5s game frame-stall auto-rollback!). */
    fun toggleSlotAudioMute(slotId: String): Pair<Boolean, String> {
        val (slot, vd, pkg, currentlyMuted) = synchronized(lock) {
            val s = slots[slotId] ?: return false to "未找到虚拟屏"
            val v = s.vd?.takeIf { it.isAlive() } ?: return false to "请先连接独立虚拟屏"
            val p = s.appPkg.ifBlank { runCatching { v.topPackage().trim() }.getOrDefault("") }
            Quad4(s, v, p, s.muted)
        }
        if (pkg.isBlank() || pkg == app.packageName || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(pkg)) {
            return false to "当前虚拟屏暂无可静音的独立应用"
        }
        if (!app.bgHelper.connected.value) return false to "虚拟屏助手未连接"
        val nextMuted = !currentlyMuted
        val modeArg = if (nextMuted) "ignore" else "allow"
        val ok = app.bgHelper.runShellCommand("appops set $pkg PLAY_AUDIO $modeArg")?.first == 0
        if (!ok) return false to if (nextMuted) "静音失败" else "恢复声音失败"
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.muted = nextMuted
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot()
        if (nextMuted) {
            val isGame = SolGameRuntimeClassifier.isDisplayRunningGame(
                context = app,
                displayId = vd.displayId,
                topPkg = pkg,
                isContinuousRenderSurface = runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false),
            )
            if (isGame) {
                val seqBefore = vd.frameSequence.value
                scope.launch {
                    delay(2_500L)
                    val stillSame = synchronized(lock) { slots[slotId] === slot && slot.vd === vd && slot.muted }
                    if (stillSame && vd.frameSequence.value == seqBefore) {
                        app.bgHelper.runShellCommand("appops set $pkg PLAY_AUDIO allow")
                        synchronized(lock) {
                            if (slots[slotId] === slot) {
                                slot.muted = false
                                slot.lastStep = "游戏引擎不支持强静音，已自动恢复声音"
                                slot.nextFrameVersion()
                                slot.updatedAtMs = System.currentTimeMillis()
                            }
                        }
                        publishSnapshot()
                    }
                }
            }
        }
        return true to if (nextMuted) "🔇 已静音 ${slotDisplayLabel(slot)}" else "🔊 已恢复 ${slotDisplayLabel(slot)} 声音"
    }

    private data class Quad4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun unmuteSlotPkgIfNeededAsync(pkg: String, excludeSlotId: String? = null) {
        val clean = pkg.trim()
        if (clean.isBlank() || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(clean)) return
        val stillUsed = synchronized(lock) {
            slots.values.any { it.id != excludeSlotId && it.appPkg.equals(clean, ignoreCase = true) && it.muted }
        }
        if (stillUsed) return
        scope.launch {
            runCatching { app.bgHelper.runShellCommand("appops set $clean PLAY_AUDIO allow") }
        }
    }

    private val _snapshot = MutableStateFlow(PoolSnapshot(visible = false, activeCount = 0, slots = emptyList()))
    val snapshot: StateFlow<PoolSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var requestedFocusSlotId: String? = null

    fun focusSlot(slotId: String?) {
        val focusedVd = synchronized(lock) {
            requestedFocusSlotId = slotId
            slotId?.let { slots[it]?.vd }
        }
        publishSnapshot(forceVisible = if (slotId != null) true else null)
        syncCaptureThrottling()
        focusedVd?.requestImmediateFrame()
    }

    /**
     * Synchronizes per-slot ImageReader capture rate with actual wall visibility & focus state:
     * - Wall hidden: disables interactive capture on all slots and throttles preview on slots not actively running an agent loop.
     * - Wall visible + focused slot: ONLY the focused slot runs interactive 60 FPS capture; background slots throttle down.
     * - Wall visible + grid view: visible grid previews run standard preview FPS without 1080p60 interactive overhead.
     */
    private fun syncCaptureThrottling() {
        data class ThrottleTarget(val id: String, val vd: SolVirtualDisplay, val activelyRunning: Boolean)
        val (wallVisible, focusedId, targets) = synchronized(lock) {
            val curVisible = _snapshot.value.visible
            val curFocus = requestedFocusSlotId
            val list = order.mapNotNull { id ->
                val s = slots[id] ?: return@mapNotNull null
                val v = s.vd ?: return@mapNotNull null
                val runningAgent = s.job?.isActive == true && !s.humanTakeover
                ThrottleTarget(id, v, runningAgent)
            }
            Triple(curVisible, curFocus, list)
        }
        for (t in targets) {
            if (!wallVisible) {
                t.vd.setInteractive(false)
                t.vd.setPreviewVisible(t.activelyRunning)
            } else if (focusedId != null) {
                val isFocused = t.id == focusedId
                t.vd.setInteractive(isFocused)
                t.vd.setPreviewVisible(isFocused || t.activelyRunning)
            } else {
                t.vd.setInteractive(false)
                t.vd.setPreviewVisible(true)
            }
        }
    }

    /** Direct 60 FPS live [StateFlow] of immutable upright preview bitmaps for Focus Mode (zero-copy!). */
    fun slotLiveFramesFlow(slotId: String): StateFlow<Bitmap?>? =
        synchronized(lock) { slots[slotId]?.vd?.liveFrames }

    /** Thread-safe snapshot of active slot views guarded by the pool lock (prevents ConcurrentModificationException). */
    fun snapshotStates(): List<SlotView> = synchronized(lock) {
        order.mapNotNull { slots[it]?.toView() }
    }

    /** Attaches a GPU TextureView Surface directly to a slot's VirtualDisplay for crisp native 60–120 FPS Focus Mode. */
    fun attachSlotDirectSurface(slotId: String, surface: Surface): Boolean {
        val vd = slots[slotId]?.vd ?: return false
        return vd.attachDirectSurface(surface)
    }

    /** Detaches a GPU TextureView Surface from a slot's VirtualDisplay and restores ImageReader preview cleanly. */
    fun detachSlotDirectSurface(slotId: String, surface: Surface? = null) {
        slots[slotId]?.vd?.detachDirectSurface(surface)
    }

    /** Returns the slot's live display `(width, height)` for accurate aspect-ratio fitting and touch normalization. */
    fun slotDisplayGeometry(slotId: String): Pair<Int, Int> {
        val vd = slots[slotId]?.vd
        return if (vd != null) {
            vd.width.coerceAtLeast(1) to vd.height.coerceAtLeast(1)
        } else {
            360 to 640
        }
    }

    /** Dynamically picks 2 ACTUALLY INSTALLED apps for 1-tap dual-screen parallel launch (never hardcodes missing apps!). */
    fun recommendedDualParallelTasks(): List<String> {
        val preferred = listOf(
            "com.taobao.taobao" to "淘宝",
            "com.jingdong.app.mall" to "京东",
            "com.xunmeng.pinduoduo" to "拼多多",
            "com.sankuai.meituan" to "美团",
            "com.xingin.xhs" to "小红书",
            "com.ss.android.ugc.aweme" to "抖音",
            "tv.danmaku.bili" to "B站",
            "com.android.chrome" to "Chrome",
            "com.android.settings" to "设置",
            "com.android.calendar" to "日历",
            "com.android.deskclock" to "时钟",
        )
        val installed = preferred.filter { (pkg, _) ->
            runCatching { app.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        }
        return when {
            installed.size >= 2 -> listOf("打开${installed[0].second}待命", "打开${installed[1].second}待命")
            installed.size == 1 -> listOf("打开${installed[0].second}待命", "搜索今日科技热点")
            else -> listOf("搜索今日科技热点", "打开系统设置")
        }
    }

    fun parseDirectedSlotRequest(text: String): DirectedSlotCommand? =
        parseDirectedSlotRequestStatic(text)

    /** Directly launches an Android App onto a specific Virtual Screen slot (telling the slot which App to run!). */
    fun launchAppOnSlot(slotId: String, appQuery: String): Pair<Boolean, String> {
        val clean = appQuery.trim()
        if (clean.isEmpty()) return false to "请提供要打开的 App 名称"
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            s to s.vd
        }
        val resolved = SolOsAccessibilityService.resolveInstalledPackage(app, clean)
        val pkg = resolved?.first
        val label = resolved?.second ?: clean
        if (vd != null && vd.isAlive()) {
            if (pkg.isNullOrBlank()) {
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.lastStep = "本机未安装「$clean」"
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot(forceVisible = true)
                return false to "未检测到已安装的「$clean」"
            }
            val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
            if (d0Fg.equals(pkg, ignoreCase = true)) {
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.lastStep = "「$label」正在主屏前台使用，已避免抢占"
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot(forceVisible = true)
                return false to "「$label」正在主屏前台运行，切回 Sol 后即可在虚拟屏打开"
            }
            // Cross-slot duplicate-package guard: prevents Android singleTask thrashing across sibling VDs!
            val sibling = synchronized(lock) {
                slots.values.firstOrNull {
                    it.id != slotId && it.vd != null && it.vd!!.isAlive() && it.appPkg.equals(pkg, ignoreCase = true)
                }
            }
            if (sibling != null) {
                return false to "「$label」已在 ${slotDisplayLabel(sibling)} 运行，请先切至该屏或关闭后再在当前屏打开"
            }
            val prevPkg = synchronized(lock) { slot.appPkg }
            val ok = runCatching { vd.startApp(pkg) }.getOrDefault(false)
            val verifiedFg = if (ok) {
                runCatching { vd.topPackage().trim() }.getOrDefault("")
            } else {
                ""
            }
            if (ok && verifiedFg.equals(pkg, ignoreCase = true)) {
                if (prevPkg.isNotBlank() && !prevPkg.equals(verifiedFg, ignoreCase = true)) {
                    unmuteSlotPkgIfNeededAsync(prevPkg, excludeSlotId = slotId)
                }
                val isGame = SolGameRuntimeClassifier.isStaticGamePackage(app, verifiedFg)
                app.dualDriver.syncDisplayGameVetoAsync(vd.displayId, isGame)
                SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, vd.width, vd.height)
                if (SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(verifiedFg)) {
                    scope.launch { runCatching { app.bgHelper.runShellCommand("__sol_antifreeze_keepalive__:$verifiedFg") } }
                }
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.appPkg = verifiedFg
                        slot.muted = false
                        slot.task = "已打开 $label"
                        slot.lastStep = "已启动「$label」· 屏ID #${vd.displayId}"
                        slot.logs += "打开 App：$label ($verifiedFg)"
                        slot.lastExecutionStatus = if (slot.job?.isActive == true) "running" else "idle"
                        slot.status = if (slot.humanTakeover) "human_takeover" else slot.lastExecutionStatus
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                vd.setPreviewVisible(true)
                vd.requestImmediateFrame()
                publishSnapshot(forceVisible = true)
                syncCaptureThrottling()
                return true to "✓ 已在 ${slotDisplayLabel(slot)} 打开「$label」"
            }
            synchronized(lock) {
                if (slots[slotId] === slot) {
                    slot.lastStep = "无法在虚拟屏启动「$label」"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
            publishSnapshot(forceVisible = true)
            return false to "无法在 ${slotDisplayLabel(slot)} 启动「$label」（目标应用未能在虚拟屏前台就绪，可能正在主屏使用或被系统限制）"
        }
        // Fallback when not connected to shell helper: dispatch full instruction into worker slot.
        dispatchToSlot(slotId, "打开$clean")
        return true to "✓ 已通知 ${slotDisplayLabel(slot)} 打开「$label」"
    }

    /** Executes a natural-language numbered screen command (`在1打开抖音` / `在11号屏搜美食` / `在虚拟屏1点返回`). */
    fun executeDirectedSlotRequest(cmd: DirectedSlotCommand): Pair<Boolean, String> {
        val target = findOrCreateSlotByNumber(cmd.screenNumber, allowCreate = cmd.actionKind != "close")
            ?: run {
                val activeList = synchronized(lock) {
                    order.mapNotNull { slots[it] }.joinToString("、") { slotDisplayLabel(it) }
                }
                return false to if (activeList.isNotBlank()) {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（当前已开启：$activeList）。你可直接说「在1打开抖音」或新建虚拟屏。"
                } else {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（编号 1–$MAX_SLOTS 可自动创建，或先开启对应编号虚拟屏）。"
                }
            }
        val tag = slotDisplayLabel(target)
        return when (cmd.actionKind) {
            "open_app" -> {
                requestedFocusSlotId = target.id
                launchAppOnSlot(target.id, cmd.commandBody)
            }
            "run" -> {
                requestedFocusSlotId = target.id
                dispatchToSlot(target.id, cmd.commandBody)
                true to "✓ 已向 $tag 下发指令：${cmd.commandBody}"
            }
            "takeover" -> {
                requestedFocusSlotId = target.id
                setHumanTakeover(target.id, true)
            }
            "resume" -> {
                setHumanTakeover(target.id, false)
            }
            "back" -> {
                val ok = controlSlot(target.id, "back")
                ok to if (ok) "✓ 已让 $tag 返回上一页" else "$tag 暂不支持硬件返回键（需连接虚拟屏助手）"
            }
            "home" -> {
                val ok = controlSlot(target.id, "home")
                ok to if (ok) "✓ 已让 $tag 回到桌面" else "$tag 暂不支持桌面键（需连接虚拟屏助手）"
            }
            "to_main" -> {
                val ok = controlSlot(target.id, "to_main")
                ok to if (ok) "✓ 已把 $tag 当前应用拉回主屏" else "$tag 暂未运行可拉回的应用"
            }
            "close" -> {
                closeSlot(target.id)
                true to "✓ 已关闭 $tag"
            }
            else -> {
                focusSlot(target.id)
                true to "✓ 已切至并聚焦 $tag"
            }
        }
    }

    private fun slotDisplayLabel(slot: LiveSlot): String {
        val realId = slot.vd?.displayId
        return if (realId != null && realId > 0) "虚拟屏 #${slot.index}（${realId}号屏）" else "虚拟屏 #${slot.index}"
    }

    private fun findOrCreateSlotByNumber(screenNumber: Int, allowCreate: Boolean): LiveSlot? {
        synchronized(lock) {
            // 1. Exact match on real Android DisplayId (e.g. "在11号屏..." -> vd.displayId == 11)
            order.mapNotNull { slots[it] }.firstOrNull { it.vd?.displayId == screenNumber }?.let { return it }
            // 2. Exact match on slot index (e.g. "在1..." / "在虚拟屏1..." -> slot.index == 1)
            order.mapNotNull { slots[it] }.firstOrNull { it.index == screenNumber }?.let { return it }
            // 3. 1-based position in active order
            order.getOrNull(screenNumber - 1)?.let { slots[it] }?.let { return it }
        }
        // 4. Auto-spawn slots up to screenNumber (1..MAX_SLOTS) so "在1打开抖音" works even from cold start!
        if (allowCreate && screenNumber in 1..MAX_SLOTS) {
            while (true) {
                val curSize = synchronized(lock) { order.size }
                if (curSize >= screenNumber || curSize >= MAX_SLOTS) break
                createStandbySlot("虚拟屏 #${curSize + 1} 待命") ?: break
            }
            synchronized(lock) {
                order.mapNotNull { slots[it] }.firstOrNull { it.index == screenNumber }?.let { return it }
                return order.getOrNull(screenNumber - 1)?.let { slots[it] }
            }
        }
        return null
    }

    private fun attachFrameCollectorLocked(slot: LiveSlot, vd: SolVirtualDisplay) {
        slot.frameJob?.cancel()
        slot.cachedGeomWidth = vd.bufferWidth.coerceAtLeast(1)
        slot.cachedGeomHeight = vd.bufferHeight.coerceAtLeast(1)
        val slotId = slot.id
        slot.frameJob = scope.launch {
            launch {
                vd.frameSequence.collect { _ ->
                    slot.refreshCachedGeometry(vd)
                    val active = synchronized(lock) {
                        if (slots[slotId] !== slot || slot.vd !== vd) return@synchronized false
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                    if (!active) return@collect
                    publishSnapshot()
                    delay(if (requestedFocusSlotId == slotId) 33L else 125L)
                }
            }
            launch {
                vd.displayState.collect { st ->
                    val changed = synchronized(lock) {
                        if (slots[slotId] !== slot || slot.vd !== vd) return@synchronized false
                        when (st) {
                            SolVirtualDisplay.DisplayContentState.SECURE_CONTENT -> {
                                slot.lastStep = "🔒 受安全保护（如验证码/支付页），请移至主屏操作"
                                slot.nextFrameVersion()
                                slot.updatedAtMs = System.currentTimeMillis()
                                true
                            }
                            SolVirtualDisplay.DisplayContentState.FRAME_UNAVAILABLE -> {
                                slot.lastStep = "画面加载/切换中，正在重试捕获…"
                                slot.nextFrameVersion()
                                slot.updatedAtMs = System.currentTimeMillis()
                                true
                            }
                            SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY -> {
                                slot.appPkg = ""
                                slot.lastStep = "应用已移出此虚拟屏 · 屏ID #${vd.displayId} 待命"
                                slot.nextFrameVersion()
                                slot.updatedAtMs = System.currentTimeMillis()
                                true
                            }
                            else -> false
                        }
                    }
                    if (changed) publishSnapshot()
                }
            }
        }
    }

    private var holdingPoolKeepAlive = false

    init {
        activePoolInstance = this
        scope.launch {
            app.bgHelper.connected.collect { connected ->
                if (!connected) {
                    val deadVds = ArrayList<SolVirtualDisplay>()
                    synchronized(lock) {
                        slots.values.forEach { s ->
                            val deadVd = s.vd
                            if (deadVd != null) {
                                s.frameJob?.cancel()
                                s.frameJob = null
                                deadVds += deadVd
                                s.vd = null
                                s.lastStep = "虚拟屏助手已断开（等待重连）"
                                s.nextFrameVersion()
                                s.updatedAtMs = System.currentTimeMillis()
                            }
                        }
                    }
                    deadVds.forEach { runCatching { it.destroy() } }
                    if (deadVds.isNotEmpty()) publishSnapshot()
                } else {
                    // Reconnected! Automatically attach fresh real Android VirtualDisplays to all active slots lacking vd.
                    val needAttach = synchronized(lock) {
                        order.mapNotNull { slots[it] }.filter { it.vd == null }
                    }
                    var changed = false
                    for (s in needAttach) {
                        val freshVd = tryCreateShellVirtualDisplay() ?: break
                        val relaunchPkg = synchronized(lock) {
                            if (slots[s.id] !== s || s.vd != null) {
                                null
                            } else {
                                s.vd = freshVd
                                s.title = "虚拟屏 #${s.index}"
                                s.lastStep = "独立虚拟屏 #${freshVd.displayId} 已重新连接"
                                attachFrameCollectorLocked(s, freshVd)
                                s.nextFrameVersion()
                                s.updatedAtMs = System.currentTimeMillis()
                                s.appPkg
                            }
                        }
                        if (relaunchPkg != null) {
                            changed = true
                            freshVd.requestImmediateFrame()
                            if (relaunchPkg.isNotBlank()) {
                                runCatching { freshVd.startApp(relaunchPkg) }
                            }
                        } else {
                            runCatching { freshVd.destroy() }
                        }
                    }
                    if (changed) {
                        publishSnapshot()
                        syncCaptureThrottling()
                    }
                }
            }
        }
    }

    fun snapshotJson(): String = json.encodeToString(_snapshot.value)

    fun setWallVisible(visible: Boolean) {
        publishSnapshot(forceVisible = visible)
        syncCaptureThrottling()
    }

    /** Launches 1..4 parallel virtual screens simultaneously for the given subtasks! */
    fun launchParallelTasks(subtasks: List<String>, onChanged: (() -> Unit)? = null): List<SlotView> {
        return startSlots(subtasks, onChanged).map { it.toView() }
    }

    suspend fun runParallelBatch(subtasks: List<String>, onStarted: (List<SlotView>) -> Unit): List<SlotView> {
        val batch = startSlots(subtasks, null).map { it to it.job }
        onStarted(batch.map { it.first.toView() })
        try {
            batch.forEach { (_, job) -> job?.join() }
        } catch (cancel: CancellationException) {
            batch.forEach { (_, job) -> job?.cancel() }
            throw cancel
        }
        return batch.map { (slot, job) ->
            val view = slot.toView()
            if (job?.isCancelled == true) view.copy(status = "cancelled", resultSummary = "原指令已停止")
            else view
        }
    }

    private fun startSlots(subtasks: List<String>, onChanged: (() -> Unit)?): List<LiveSlot> {
        val clean = subtasks.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_SLOTS)
        if (clean.isEmpty()) return emptyList()

        // Preliminary capacity check under lock before allocating VirtualDisplays outside lock.
        val canFit = synchronized(lock) {
            val reclaimable = order.count { id ->
                val slot = slots[id] ?: return@count true
                !slot.humanTakeover && slot.job?.isActive != true && slot.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            needed <= reclaimable
        }
        if (!canFit) return emptyList()

        // Provision N SolVirtualDisplay surfaces IN PARALLEL OUTSIDE synchronized(lock) (cuts 3-screen bringup ~1.8s -> ~550ms!)
        val preCreatedVds: Array<SolVirtualDisplay?> = if (clean.size > 1 && app.bgHelper.connected.value) {
            val futures = Array(clean.size) {
                vdProvisionExecutor.submit<SolVirtualDisplay?> { tryCreateShellVirtualDisplay() }
            }
            Array(clean.size) { i ->
                runCatching { futures[i].get(2_500L, TimeUnit.MILLISECONDS) }.getOrNull()
            }
        } else {
            Array(clean.size) { tryCreateShellVirtualDisplay() }
        }
        val created = mutableListOf<LiveSlot>()
        val jobsToStart = mutableListOf<Job>()
        val vdsToDestroy = mutableListOf<SolVirtualDisplay>()

        synchronized(lock) {
            val reclaimable = order.filter { id ->
                val slot = slots[id] ?: return@filter true
                !slot.humanTakeover && slot.job?.isActive != true && slot.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            if (needed > reclaimable.size) {
                preCreatedVds.filterNotNull().forEach { vdsToDestroy += it }
            } else {
                reclaimable.take(needed).forEach { id ->
                    detachSlotLocked(id)?.let { vdsToDestroy += it }
                }
                for ((i, taskText) in clean.withIndex()) {
                    if (order.size >= MAX_SLOTS) {
                        preCreatedVds[i]?.let { vdsToDestroy += it }
                        continue
                    }
                    val idx = seq.incrementAndGet()
                    val id = "v$idx"
                    val vd = preCreatedVds[i]
                    preCreatedVds[i] = null
                    val slot = LiveSlot(
                        id = id,
                        index = idx,
                        title = if (vd != null) "虚拟屏 #$idx" else "后台任务 #$idx",
                        task = taskText,
                        vd = vd,
                        status = "running",
                        lastExecutionStatus = "running",
                        lastStep = if (vd != null) "独立虚拟屏 #${vd.displayId} 已启动" else "并行虚拟工作屏已启动",
                    )
                    slots[id] = slot
                    order += id
                    created += slot
                    startSlotInputWorkerLocked(slot)
                    if (vd != null) attachFrameCollectorLocked(slot, vd)
                    val job = scope.launch(start = CoroutineStart.LAZY) { runSlotTask(slot, onChanged) }
                    slot.job = job
                    jobsToStart += job
                }
                preCreatedVds.filterNotNull().forEach { vdsToDestroy += it }
            }
        }

        vdsToDestroy.forEach { runCatching { it.destroy() } }
        if (created.isEmpty()) return emptyList()
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        jobsToStart.forEach { it.start() }
        onChanged?.invoke()
        return created
    }

    /** Alias for [setHumanTakeover]. */
    fun setSlotHumanTakeover(slotId: String, takeover: Boolean): Pair<Boolean, String> =
        setHumanTakeover(slotId, takeover)

    /** Human Takeover toggle on a specific Virtual Screen slot (other slots keep running!). */
    fun setHumanTakeover(slotId: String, takeover: Boolean): Pair<Boolean, String> {
        val (vdToWake, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            if (takeover && slot.vd == null) return false to "请先连接虚拟屏助手 · Connect virtual screen helper"
            if (takeover) {
                slot.takeoverGeneration.incrementAndGet()
                if (!slot.humanTakeover && slot.status != "human_takeover") {
                    slot.lastExecutionStatus = slot.status
                }
            }
            slot.humanTakeover = takeover
            if (takeover) {
                slot.status = "human_takeover"
                slot.lastStep = "人工接管中 · 可直接点滑、输入或返回"
            } else {
                // Separate lastExecutionStatus from humanTakeover: if the task reached a terminal state
                // (done/incomplete/error/idle/cancelled) while paused in takeover, restore that actual status
                // instead of resurrecting a zombie "running"!
                val stillActivelyRunning = slot.job?.isActive == true && slot.lastExecutionStatus == "running"
                val restored = if (stillActivelyRunning) {
                    "running"
                } else {
                    slot.lastExecutionStatus.takeIf { it != "human_takeover" && it != "running" } ?: "idle"
                }
                slot.status = restored
                slot.lastStep = if (stillActivelyRunning) "已交回 Sol 继续执行" else "已交回 Sol"
            }
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            (if (takeover) slot.vd else null) to slot.title
        }
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        if (vdToWake != null) {
            vdToWake.setPreviewVisible(true)
            vdToWake.requestImmediateFrame()
        }
        return true to if (takeover) "已接管 $title，可直接点滑操作" else "已将 $title 交回 Sol"
    }

    /** Human tap directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun tapSlot(slotId: String, xFrac: Float, yFrac: Float): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            s to v
        }
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工点击 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            val ok = vd.injectTapFraction(xFrac, yFrac)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human swipe directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun swipeSlot(slotId: String, x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            s to v
        }
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工滑动"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            val ok = vd.injectSwipeFraction(x1, y1, x2, y2, 280L)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human long-press directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun longPressSlot(slotId: String, xFrac: Float, yFrac: Float, durationMs: Long = 680L): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            s to v
        }
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工长按 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            val ok = vd.injectLongPressFraction(xFrac, yFrac, durationMs)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Stops the currently running AI task on a specific Virtual Screen slot while keeping the screen open. */
    fun stopSlotTask(slotId: String): Pair<Boolean, String> {
        val (jobToCancel, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏"
            val hadActive = slot.job?.isActive == true
            val oldJob = slot.job
            slot.job = null
            slot.humanTakeover = false
            slot.lastExecutionStatus = "idle"
            slot.status = "idle"
            slot.lastStep = if (hadActive) "已停止当前任务 · 虚拟屏待命" else "虚拟屏待命"
            slot.logs += "手动停止任务"
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            oldJob to slot.title
        }
        jobToCancel?.cancel()
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        return true to "已停止 $title 当前任务"
    }

    /** Cancels all active slot jobs across every Virtual Screen and updates foreground keepalive cleanly. */
    fun stopAllActiveTasks() {
        val jobsToCancel = ArrayList<Job>()
        synchronized(lock) {
            slots.values.forEach { slot ->
                slot.job?.let { jobsToCancel += it }
                slot.job = null
                if (slot.status == "running" || slot.humanTakeover) {
                    slot.humanTakeover = false
                    slot.lastExecutionStatus = "idle"
                    slot.status = "idle"
                    slot.lastStep = "已停止当前任务 · 虚拟屏待命"
                    slot.logs += "全局停止任务"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
        }
        jobsToCancel.forEach { runCatching { it.cancel() } }
        publishSnapshot()
        syncCaptureThrottling()
    }

    /** Human text input directly inside a Virtual Screen slot. Non-blocking on Main! */
    fun typeInSlot(slotId: String, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            s to v
        }
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工输入「${clean.take(18)}」"
                slot.logs += "人工输入：$clean"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            val ok = vd.injectText(clean)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human Back / Home / Pull-to-Main-Screen inside a Virtual Screen slot. Non-blocking on Main! */
    fun controlSlot(slotId: String, action: String): Boolean {
        val act = action.lowercase()
        val (slot, vd, pkgSnapshot) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd?.takeIf { it.isAlive() } ?: return false
            Triple(s, v, s.appPkg)
        }
        if (act !in setOf("back", "home", "to_main", "open_app")) return false
        if (act == "open_app" && pkgSnapshot.isBlank()) return false
        return dispatchSlotIo(slot) {
            if (act == "to_main" && pkgSnapshot.isNotBlank()) {
                unmuteSlotPkgIfNeededAsync(pkgSnapshot, excludeSlotId = slotId)
            }
            val ok = when (act) {
                "back" -> vd.injectBack()
                "home" -> vd.injectHome()
                "to_main" -> vd.moveToMainScreen()
                "open_app" -> pkgSnapshot.isNotBlank() && vd.startApp(pkgSnapshot)
                else -> false
            }
            synchronized(lock) {
                if (slots[slotId] === slot) {
                    if (act == "to_main" && ok) {
                        slot.appPkg = ""
                        slot.muted = false
                        app.dualDriver.syncDisplayGameVetoAsync(vd.displayId, false)
                    }
                    slot.lastStep = when (act) {
                        "back" -> "人工返回上一页"
                        "home" -> "人工回到虚拟屏桌面"
                        "to_main" -> if (ok) "已移至主屏继续 · 当前屏待命" else "当前虚拟屏暂无可移出的应用"
                        else -> slot.lastStep
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
            publishSnapshot(forceVisible = true)
            ok
        }
    }

    /** Sends a new follow-up instruction to an existing Virtual Screen slot and resumes AI cleanly after cancelling any prior job. */
    fun dispatchToSlot(slotId: String, newInstruction: String, onChanged: (() -> Unit)? = null): Boolean {
        val clean = newInstruction.trim()
        if (clean.isEmpty()) return false
        val (prevJob, nextJob) = synchronized(lock) {
            val slot = slots[slotId] ?: return false
            val old = slot.job
            slot.task = clean
            slot.humanTakeover = false
            slot.lastExecutionStatus = "running"
            slot.status = "running"
            slot.lastStep = "收到新指令：${clean.take(28)}"
            slot.logs += "指令：$clean"
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            val created = scope.launch(start = CoroutineStart.LAZY) {
                old?.cancelAndJoin()
                runSlotTask(slot, onChanged)
            }
            slot.job = created
            old to created
        }
        prevJob?.cancel()
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        nextJob.start()
        return true
    }

    fun closeSlot(slotId: String) {
        val vd = synchronized(lock) { detachSlotLocked(slotId) }
        runCatching { vd?.destroy() }
        publishSnapshot()
        syncCaptureThrottling()
    }

    fun closeAll() {
        val vds = synchronized(lock) {
            order.toList().mapNotNull { detachSlotLocked(it) }
        }
        vds.forEach { runCatching { it.destroy() } }
        publishSnapshot(forceVisible = false)
    }

    /**
     * Releases idle/completed/error standby virtual screen slots under OS memory pressure
     * (Android 17 `MemoryLimiter:AnonSwap`). NEVER destroys slots while the wall is visible,
     * nor any focused, running, or human-takeover slot!
     */
    fun trimIdleStandbySlots(): Int {
        val (trimmedCount, vds) = synchronized(lock) {
            val curSnap = _snapshot.value
            if (curSnap.visible) return@synchronized 0 to emptyList<SolVirtualDisplay>()
            val focusedId = requestedFocusSlotId ?: curSnap.focusedSlotId
            val idleIds = order.filter { id ->
                val s = slots[id] ?: return@filter false
                id != focusedId && s.status != "running" && !s.humanTakeover && s.job?.isActive != true
            }
            if (idleIds.isEmpty()) return@synchronized 0 to emptyList<SolVirtualDisplay>()
            idleIds.size to idleIds.mapNotNull { detachSlotLocked(it) }
        }
        vds.forEach { runCatching { it.destroy() } }
        if (trimmedCount > 0) {
            publishSnapshot()
            syncCaptureThrottling()
        }
        return trimmedCount
    }

    fun shutdown() {
        closeAll()
        scope.coroutineContext[Job]?.cancel()
    }

    /** Returns live JPEG frame bytes for `https://sol.local/sol-vscreen/{slotId}/frame.jpg`. */
    fun encodeSlotFrameJpeg(slotId: String): ByteArray {
        val slot = synchronized(lock) { slots[slotId] } ?: return ByteArray(0)
        val liveBmp = slot.vd?.takeIf { it.isAlive() }?.latestPreviewBitmapCopy()
        val bmp = liveBmp ?: renderWorkerScreenBitmap(slot)
        val out = ByteArrayOutputStream(48 * 1024)
        return try {
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            out.toByteArray()
        } finally { bmp.recycle() }
    }

    /** Direct Bitmap snapshot for native Jetpack Compose Multi-Virtual-Screen rendering (zero JPEG round-trip, zero-copy live preview!). */
    fun latestSlotBitmapCopy(slotId: String): Bitmap? {
        val slot = synchronized(lock) { slots[slotId] } ?: return null
        val vd = slot.vd?.takeIf { it.isAlive() }
        return vd?.peekLivePreviewImmutable()
            ?: vd?.latestPreviewBitmapCopy()
            ?: renderWorkerScreenBitmap(slot)
    }

    /** Returns recent step log lines for a slot so native Compose UI can show live per-screen progress. */
    fun slotLogs(slotId: String): List<String> = synchronized(lock) { slots[slotId]?.logs?.takeLast(12).orEmpty() }

    /** Opens an interactive standby Virtual Screen slot immediately (up to [MAX_SLOTS]), creating VirtualDisplay outside lock! */
    fun createStandbySlot(initialTask: String = "独立虚拟屏待命"): SlotView? {
        if (synchronized(lock) { order.size >= MAX_SLOTS }) return null
        val vd = tryCreateShellVirtualDisplay()
        val created = synchronized(lock) {
            if (order.size >= MAX_SLOTS) {
                null
            } else {
                val idx = seq.incrementAndGet()
                val id = "v$idx"
                val slot = LiveSlot(
                    id = id,
                    index = idx,
                    title = if (vd != null) "虚拟屏 #$idx" else "并行屏 #$idx",
                    task = initialTask.trim().ifBlank { "独立虚拟屏待命" },
                    vd = vd,
                    status = if (vd != null) "human_takeover" else "idle",
                    humanTakeover = vd != null,
                    lastExecutionStatus = "idle",
                    lastStep = if (vd != null) "独立虚拟屏 #${vd.displayId} 已就绪 · 可直接点滑或下发任务" else "并行工作屏已就绪 · 可下发并行任务",
                )
                slots[id] = slot
                order += id
                startSlotInputWorkerLocked(slot)
                if (vd != null) attachFrameCollectorLocked(slot, vd)
                slot
            }
        }
        if (created == null) {
            runCatching { vd?.destroy() }
            return null
        }
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        vd?.requestImmediateFrame()
        return synchronized(lock) { created.toView() }
    }

    /**
     * Parses BOTH explicit multi-virtual-screen commands AND natural independent parallel requests
     * (e.g., "同时查高德路线、美团评分、帮我回复微信") while safely rejecting sequential data-dependent
     * pipelines and coalescing subtasks targeting the same Android package!
     */
    fun detectAndParseParallelRequest(task: String): List<String>? =
        parseParallelRequestStatic(task, shellConnected = app.bgHelper.connected.value)

    private suspend fun runSlotTask(slot: LiveSlot, onChanged: (() -> Unit)?) {
        val myJob = kotlin.coroutines.coroutineContext[Job]
        val zeroAnimToken = "vscreen_slot_${slot.id}_${System.nanoTime()}"
        val gameVetoToken = "vscreen_game_${slot.id}_${System.nanoTime()}"
        var zeroAnimLease = false
        var holdsGameVeto = false
        try {
            fun isCurrentOwner(): Boolean = synchronized(lock) {
                slot.job === myJob && slots[slot.id] === slot
            }

            fun bump(step: String, logLine: String? = null) {
                val updated = synchronized(lock) {
                    if (slot.job !== myJob || slots[slot.id] !== slot) return@synchronized false
                    slot.lastStep = step
                    if (!logLine.isNullOrBlank()) {
                        slot.logs += logLine
                        if (slot.logs.size > 16) slot.logs.removeAt(0)
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (updated) {
                    publishSnapshot()
                    onChanged?.invoke()
                }
            }

            fun writeTerminal(
                status: String,
                summary: String,
                step: String = summary,
                logLine: String? = null,
                appPkgOverride: String? = null,
                forceVisible: Boolean = false,
            ) {
                val updated = synchronized(lock) {
                    if (slot.job !== myJob || slots[slot.id] !== slot) return@synchronized false
                    if (appPkgOverride != null) slot.appPkg = appPkgOverride
                    slot.resultSummary = summary
                    slot.lastExecutionStatus = status
                    slot.status = if (slot.humanTakeover) "human_takeover" else status
                    slot.lastStep = step
                    if (!logLine.isNullOrBlank()) {
                        slot.logs += logLine
                        if (slot.logs.size > 16) slot.logs.removeAt(0)
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (updated) {
                    publishSnapshot(forceVisible = if (forceVisible) true else null)
                    syncCaptureThrottling()
                    onChanged?.invoke()
                }
            }

            // Pause cleanly whenever the human takes over this Virtual Screen, releasing task zero-animation while idle/human-operated!
            suspend fun awaitNotHumanTakeover() {
                if (!slot.humanTakeover) return
                if (zeroAnimLease) {
                    zeroAnimLease = false
                    app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken)
                }
                while (slot.humanTakeover) {
                    delay(250L)
                }
                if (isCurrentOwner() && !zeroAnimLease && !holdsGameVeto) {
                    zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
                }
            }

            // Release zero-animation lease while waiting on interactive user confirmation (e.g. payment guard)!
            suspend fun <T> withZeroAnimPausedForConfirmation(block: suspend () -> T): T {
                val hadLease = zeroAnimLease
                if (hadLease) {
                    zeroAnimLease = false
                    app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken)
                }
                return try {
                    block()
                } finally {
                    if (hadLease && isCurrentOwner() && !slot.humanTakeover && !zeroAnimLease && !holdsGameVeto) {
                        zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
                    }
                }
            }

            val (goal, vd) = synchronized(lock) { slot.task to slot.vd?.takeIf { it.isAlive() } }
            bump("正在分析并启动任务…", "开始：${goal.take(40)}")

            val isStandbyOnly = Regex("""^(?:待命|独立虚拟屏|虚拟屏\s*#?\d+\s*待命).*""").matches(goal)
            if (isStandbyOnly) {
                writeTerminal(
                    status = "idle",
                    summary = "",
                    step = if (vd != null) "独立屏 #${vd.displayId} 待命中 · 可直接点滑或派发任务"
                    else "待命中 · 连接无线调试或派发检索任务",
                )
                return
            }

            // Infer target package BEFORE zero-anim acquisition so native/mini-game slots acquire a Game Veto
            // instead of ever crushing `animator_duration_scale` to 0!
            val targetPkg = inferTargetAppPackage(goal)
            val openOnly = isOpenAppOnlyGoal(goal, targetPkg)
            val missingAppSimpleOpen = targetPkg.isBlank() && isUnresolvedSimpleOpenGoal(goal)
            val isGameSlot = SolGameRuntimeClassifier.isLikelyGameGoal(goal) ||
                (targetPkg.isNotBlank() && SolGameRuntimeClassifier.isStaticGamePackage(app, targetPkg)) ||
                (vd != null && runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false))

            awaitNotHumanTakeover()
            if (!isCurrentOwner()) return
            if (isGameSlot) {
                holdsGameVeto = true
                app.dualDriver.acquireGameZeroAnimVeto(gameVetoToken)
            } else if (!zeroAnimLease) {
                zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
            }

            if (vd != null && targetPkg.isNotBlank()) {
                awaitNotHumanTakeover()
                if (!isCurrentOwner()) return
                val launchGen = slot.takeoverGeneration.get()
                val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                    ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                if (d0Fg.equals(targetPkg, ignoreCase = true)) {
                    writeTerminal(
                        status = "error",
                        summary = "「$targetPkg」正在主屏前台使用，已避免强行抢占主屏",
                        logLine = "已保护主屏前台应用",
                    )
                    return
                }
                val sibling = synchronized(lock) {
                    slots.values.firstOrNull {
                        it.id != slot.id && it.vd != null && it.vd!!.isAlive() && it.appPkg.equals(targetPkg, ignoreCase = true)
                    }
                }
                if (sibling != null) {
                    writeTerminal(
                        status = "error",
                        summary = "「$targetPkg」已在 ${slotDisplayLabel(sibling)} 运行，已避免跨屏冲突",
                        logLine = "跨屏同包名保护",
                    )
                    return
                }
                if (slot.humanTakeover || launchGen != slot.takeoverGeneration.get()) {
                    awaitNotHumanTakeover()
                    if (!isCurrentOwner()) return
                }
                val launched = vd.startApp(targetPkg)
                if (!launched) {
                    writeTerminal(
                        status = "error",
                        summary = "无法在虚拟屏 #${vd.displayId} 启动 $targetPkg（目标应用未落入该虚拟屏）",
                        appPkgOverride = "",
                    )
                    return
                }
                SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, vd.width, vd.height)
                if (SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(targetPkg)) {
                    scope.launch { runCatching { app.bgHelper.runShellCommand("__sol_antifreeze_keepalive__:$targetPkg") } }
                }
                bump("已在虚拟屏 #${vd.displayId} 启动应用，正在核验前台窗口…", "启动应用：$targetPkg")
                var verifiedFg = ""
                for (tick in 1..4) {
                    delay(450L)
                    if (!isCurrentOwner()) return
                    vd.requestImmediateFrame()
                    val curFg = vd.topPackage().trim()
                    if (curFg.equals(targetPkg, ignoreCase = true)) {
                        verifiedFg = curFg
                        break
                    }
                    synchronized(lock) {
                        if (slot.job === myJob && slots[slot.id] === slot) {
                            slot.nextFrameVersion()
                            slot.updatedAtMs = System.currentTimeMillis()
                        }
                    }
                    // Never force-pop a minimized wall back over the user's app mid-task!
                    publishSnapshot()
                    onChanged?.invoke()
                }
                if (verifiedFg.isBlank()) {
                    verifiedFg = vd.topPackage().trim().takeIf { it.equals(targetPkg, ignoreCase = true) }.orEmpty()
                }
                if (verifiedFg.isBlank()) {
                    val observed = vd.topPackage().trim()
                    val msg = if (observed.isNotBlank()) {
                        "目标应用 $targetPkg 未能在虚拟屏 #${vd.displayId} 前台就绪（当前前台为 $observed）"
                    } else {
                        "目标应用 $targetPkg 未能在虚拟屏 #${vd.displayId} 前台就绪（可能仍在主屏或被系统拦截）"
                    }
                    writeTerminal(
                        status = "error",
                        summary = msg,
                        logLine = "启动核验未通过：$targetPkg",
                        appPkgOverride = observed,
                    )
                    return
                }
                synchronized(lock) {
                    if (slot.job === myJob && slots[slot.id] === slot) {
                        slot.appPkg = verifiedFg
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot()
                onChanged?.invoke()
                if (openOnly) {
                    writeTerminal(
                        status = "done",
                        summary = "✓ 已在虚拟屏 #${vd.displayId} 打开 $verifiedFg",
                        logLine = "已就绪：$verifiedFg",
                    )
                    return
                }
            } else if (vd != null && missingAppSimpleOpen) {
                writeTerminal(
                    status = "error",
                    summary = "本机未找到对应应用，请检查是否已安装",
                    logLine = "未找到目标应用",
                )
                return
            }

            awaitNotHumanTakeover()
            if (!isCurrentOwner()) return

            // 2) Execute REAL scoped automation steps inside this slot's VirtualDisplay (including follow-up
            //    commands on an existing slot where targetPkg is blank -> inherit live topPackage or slot.appPkg!).
            val effectivePkg = targetPkg.ifBlank {
                if (vd != null) {
                    runCatchingNonFatal { vd.topPackage().trim() }.getOrDefault("").ifBlank { slot.appPkg.trim() }
                } else {
                    ""
                }
            }
            if (vd != null && effectivePkg.isNotBlank()) {
                synchronized(lock) {
                    if (slot.job === myJob && slots[slot.id] === slot && slot.appPkg.isBlank()) {
                        slot.appPkg = effectivePkg
                    }
                }
                val stepOutcome = executeVirtualDisplayTaskSteps(
                    slot = slot,
                    vd = vd,
                    goal = goal,
                    targetPkg = effectivePkg,
                    bump = ::bump,
                    awaitNotHumanTakeover = ::awaitNotHumanTakeover,
                    awaitConfirmationWithLeaseReleased = { title, detail ->
                        withZeroAnimPausedForConfirmation {
                            app.session.requestConfirmation(title = title, detail = detail)
                        }
                    },
                )
                if (stepOutcome != null) {
                    val stepHeader = when (stepOutcome.status) {
                        "done" -> "✓ 任务完成"
                        "incomplete" -> "⚠ 步骤未全部完成"
                        else -> "✕ 执行未完成"
                    }
                    writeTerminal(
                        status = stepOutcome.status,
                        summary = stepOutcome.summary,
                        step = stepHeader,
                        logLine = stepOutcome.summary.lineSequence().firstOrNull()?.take(48),
                    )
                    return
                }
            }

            // 3) Parallel live web/search/tool execution — strictly gated on opt-in builtin_search plugin!
            val isSearchLike = Regex("""(?:^|\s|里|上|中)(?:search|research|查|搜|搜索|检索|比价|找)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(goal)
            if (isSearchLike && app.universalPlugins.isPluginEnabled("builtin_search")) {
                bump("正在检索资料…")
                val res = app.searchEngine.search(goal)
                awaitNotHumanTakeover()
                if (!isCurrentOwner()) return
                if (res.ok && res.hits.isNotEmpty()) {
                    val top = res.hits.take(4)
                    val summary = top.joinToString("\n") { "• ${it.title}：${it.snippet.take(70)}" }
                    synchronized(lock) {
                        if (slot.job === myJob && slots[slot.id] === slot) {
                            top.forEach { slot.logs += "• ${it.title.take(34)}" }
                        }
                    }
                    writeTerminal(
                        status = "done",
                        summary = summary,
                        step = "✓ 已整理 ${res.hits.size} 条结果（${res.elapsedMs}ms）",
                    )
                } else {
                    val err = res.error.ifBlank { "未找到搜索结果" }
                    writeTerminal(status = "error", summary = err)
                }
            } else if (vd == null) {
                writeTerminal(
                    status = "idle",
                    summary = "当前为并行工作屏：连接无线调试助手后可在真机独立屏操作 App",
                    step = "连接无线调试后可启动真机 App",
                )
            } else {
                val fg = vd.topPackage().orEmpty()
                val verified = effectivePkg.isNotBlank() && fg.equals(effectivePkg, ignoreCase = true)
                val summary = if (verified) {
                    "已在虚拟屏 #${vd.displayId} 运行 $fg（配置模型 API 后可自动多步操控，或轻触画面人工接管）"
                } else {
                    "独立屏 #${vd.displayId} 已就绪，可轻触画面人工接管或派发新指令"
                }
                // Honest status: launching an app for a multi-step goal without an LLM API is incomplete, not done!
                val finalStatus = if (verified && openOnly) "done" else if (verified) "incomplete" else "idle"
                writeTerminal(status = finalStatus, summary = summary)
            }
        } catch (cancel: CancellationException) {
            val updated = synchronized(lock) {
                if (slot.job === myJob && slots[slot.id] === slot) {
                    slot.lastExecutionStatus = "cancelled"
                    slot.status = if (slot.humanTakeover) "human_takeover" else "cancelled"
                    slot.lastStep = "已停止"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (updated) {
                publishSnapshot()
                syncCaptureThrottling()
            }
            throw cancel
        } catch (t: Throwable) {
            val errMsg = "执行中断：${t.message.orEmpty().take(48)}"
            val updated = synchronized(lock) {
                if (slot.job === myJob && slots[slot.id] === slot) {
                    slot.lastExecutionStatus = "error"
                    slot.status = if (slot.humanTakeover) "human_takeover" else "error"
                    slot.lastStep = errMsg
                    slot.resultSummary = errMsg
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (updated) {
                publishSnapshot()
                syncCaptureThrottling()
            }
        } finally {
            zeroAnimLease = false
            app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken)
            if (holdsGameVeto) {
                holdsGameVeto = false
                app.dualDriver.releaseGameZeroAnimVeto(gameVetoToken)
            }
        }
    }

    /**
     * Scoped per-VirtualDisplay automation loop (runs strictly on [vd.displayId] without touching Display 0
     * or other concurrent virtual screens):
     *  1. Fast deterministic in-app search execution when a search keyword is present (UI tree + OCR search box),
     *     verifying every tap/type/enter Boolean result and guarding against human takeover races.
     *  2. Bounded multi-step LLM vision/UI-tree loop with payment-only confirmation guard, takeover generation
     *     fencing before every gesture, and honest `done`/`incomplete`/`error` completion reporting.
     */
    private suspend fun executeVirtualDisplayTaskSteps(
        slot: LiveSlot,
        vd: SolVirtualDisplay,
        goal: String,
        targetPkg: String,
        bump: (String, String?) -> Unit,
        awaitNotHumanTakeover: suspend () -> Unit,
        awaitConfirmationWithLeaseReleased: suspend (title: String, detail: String) -> Boolean,
    ): StepLoopOutcome? {
        fun takeoverChangedSince(gen: Long): Boolean =
            slot.humanTakeover || gen != slot.takeoverGeneration.get()

        fun currentSlotVd(): SolVirtualDisplay? {
            val active = synchronized(lock) { slot.vd }
            if (active != null && active.isAlive()) return active
            return vd.takeIf { it.isAlive() }
        }

        suspend fun enforcePaymentGuardIfNeeded(
            activeVd: SolVirtualDisplay,
            toolName: String,
            actionLabel: String,
            screenText: String,
        ): Boolean {
            if (app.settings.allowSensitivePayment.value) return true
            val curPkg = runCatchingNonFatal { activeVd.topPackage().trim() }.getOrDefault("").ifBlank { targetPkg }
            val decision = SolSensitiveGuard.evaluateAction(
                toolName = toolName,
                actionText = actionLabel,
                currentPackage = curPkg,
                screenText = screenText,
                policy = app.settings.currentSensitivePolicy(),
            )
            if (decision != null &&
                decision.category == SolSensitiveGuard.SensitiveCategory.PAYMENT &&
                decision.requiresConfirmation
            ) {
                bump("等待确认付款操作…", "安全拦截：${decision.detail.take(40)}")
                val approved = awaitConfirmationWithLeaseReleased(
                    decision.title,
                    "虚拟屏 #${activeVd.displayId} · ${decision.detail}",
                )
                return approved
            }
            return true
        }

        val searchKeyword = extractInAppSearchKeyword(goal)
        val pureSearch = isPureSearchGoal(goal)
        var didDeterministicSearch = false
        var deterministicAttemptFailed = false
        if (!searchKeyword.isNullOrBlank()) {
            awaitNotHumanTakeover()
            val searchGen = slot.takeoverGeneration.get()
            val searchVd = currentSlotVd()
            if (searchVd != null) {
                fun searchVdStillActive(): Boolean = synchronized(lock) { slot.vd } === searchVd && searchVd.isAlive()
                bump("正在定位应用内搜索框…", "目标关键词：$searchKeyword")
                val tsv = runCatchingNonFatal { searchVd.dumpShellUiTreeTsv() }.getOrDefault("")
                val snap = runCatchingNonFatal { searchVd.captureScreenSnapshot() }.getOrNull()
                val searchPt = findSearchBoxNormInTsv(tsv)
                    ?: snap?.somMarks?.firstOrNull { m ->
                        val lbl = m.label.lowercase()
                        lbl.contains("搜索") || lbl.contains("搜") || lbl.contains("search") || lbl.contains("输入")
                    }?.let { it.xNorm to it.yNorm }
                if (searchPt != null && !takeoverChangedSince(searchGen) && searchVdStillActive()) {
                    val prevSig = searchVd.currentFrameSignature()
                    val tapped = if (!takeoverChangedSince(searchGen) && searchVdStillActive()) {
                        searchVd.injectTapNorm(searchPt.first, searchPt.second)
                    } else {
                        false
                    }
                    if (tapped) {
                        searchVd.awaitFrameSettled(prevSig, 900L)
                        delay(280L)
                        awaitNotHumanTakeover()
                        if (!takeoverChangedSince(searchGen) && searchVdStillActive()) {
                            bump("正在输入「$searchKeyword」…", "输入搜索词：$searchKeyword")
                            val typed = searchVd.injectText(searchKeyword)
                            if (typed) {
                                delay(260L)
                                awaitNotHumanTakeover()
                                if (!takeoverChangedSince(searchGen) && searchVdStillActive()) {
                                    val beforeEnterSig = searchVd.currentFrameSignature()
                                    val entered = searchVd.injectKey(KeyEvent.KEYCODE_ENTER)
                                    if (entered) {
                                        searchVd.awaitFrameSettled(beforeEnterSig, 1_400L)
                                        delay(650L)
                                        searchVd.requestImmediateFrame()
                                        didDeterministicSearch = true
                                        val afterSnap = runCatchingNonFatal { searchVd.captureScreenSnapshot() }.getOrNull()
                                        val ocrExcerpt = afterSnap?.ocrText?.lineSequence()
                                            ?.map { it.trim() }
                                            ?.filter { it.length >= 2 }
                                            ?.take(8)
                                            ?.joinToString("\n")
                                            .orEmpty()
                                        // ONLY short-circuit as "done" when the user's goal is a pure search goal
                                        // (no follow-up clause like 然后/并/打开首个/比较/查看参数)!
                                        if (pureSearch && (!app.hasConfiguredModelApi() || ocrExcerpt.isNotBlank())) {
                                            val msg = if (ocrExcerpt.isNotBlank()) {
                                                "已在虚拟屏 #${searchVd.displayId} 搜索「$searchKeyword」：\n$ocrExcerpt"
                                            } else {
                                                "已在虚拟屏 #${searchVd.displayId} ($targetPkg) 提交搜索「$searchKeyword」，画面已实时同步"
                                            }
                                            return StepLoopOutcome("done", msg)
                                        }
                                    } else {
                                        deterministicAttemptFailed = true
                                        bump("提交搜索回车未生效，转智能体继续…", "搜索回车失败")
                                    }
                                }
                            } else {
                                deterministicAttemptFailed = true
                                bump("输入搜索词未生效，转智能体继续…", "搜索输入失败")
                            }
                        }
                    } else if (!takeoverChangedSince(searchGen)) {
                        deterministicAttemptFailed = true
                        bump("点击搜索框未生效，转智能体继续…", "搜索框点击失败")
                    }
                }
            }
        }

        if (!app.hasConfiguredModelApi()) {
            val dispId = (currentSlotVd() ?: vd).displayId
            return when {
                didDeterministicSearch && pureSearch -> StepLoopOutcome("done", "已在虚拟屏 #$dispId 提交「$searchKeyword」搜索")
                didDeterministicSearch -> StepLoopOutcome("incomplete", "已在虚拟屏 #$dispId 提交「$searchKeyword」搜索，后续步骤需配置模型 API 或人工接管")
                deterministicAttemptFailed -> StepLoopOutcome("error", "虚拟屏 #$dispId 搜索「$searchKeyword」操作未生效，请人工接管或配置模型 API 后重试")
                else -> null
            }
        }

        // Bounded per-slot Vision + UI-Tree agent loop (max 6 steps) strictly scoped to the slot's LIVE curVd!
        val history = ArrayList<String>(6)
        var succeededActions = 0
        var failedActions = 0
        var lastFailureNote = ""
        var step = 1
        var recoveryReplans = 0
        while (step <= 6) {
            awaitNotHumanTakeover()
            val stepGen = slot.takeoverGeneration.get()
            val curVd = currentSlotVd() ?: break
            fun curVdStillActive(): Boolean = synchronized(lock) { slot.vd } === curVd && curVd.isAlive()
            if (curVd.isSecureProtected) {
                return StepLoopOutcome("error", "🔒 当前页受安全保护（验证码/支付页），请移至主屏操作")
            }
            if (curVd.displayState.value == SolVirtualDisplay.DisplayContentState.FRAME_UNAVAILABLE) {
                runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 100L, 0L, 450L) }
            }
            bump("第 $step 步 · 正在识别虚拟屏画面…", null)
            runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 300L, 0L, 450L) }
            var snap = runCatchingNonFatal { curVd.captureScreenSnapshot() }.getOrNull()
            if (snap == null && !curVd.isSecureProtected) {
                runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 50L, 0L, 450L) }
                snap = runCatchingNonFatal { curVd.captureScreenSnapshot() }.getOrNull()
            }
            val tsv = runCatchingNonFatal { curVd.dumpShellUiTreeTsv() }.getOrDefault("").take(3_500)
            val ocrSummary = snap?.ocrText?.take(1_200).orEmpty()
            val prompt = buildString {
                appendLine("你是运行在独立虚拟屏 #${curVd.displayId}（应用=$targetPkg）内的手机操控智能体。")
                appendLine("目标任务：$goal")
                if (history.isNotEmpty()) {
                    appendLine("已执行步骤：${history.joinToString(" -> ")}")
                }
                if (ocrSummary.isNotBlank()) {
                    appendLine("当前屏幕 OCR 文本：\n$ocrSummary")
                }
                if (tsv.isNotBlank()) {
                    appendLine("UI 控件树（规范化 0..999 坐标）：\n$tsv")
                }
                appendLine("请仅返回一个 JSON 对象，不要包含其他说明：")
                appendLine("""{"action":"tap|type|swipe|back|enter|done","x":500,"y":500,"x2":500,"y2":200,"text":"","submit":false,"summary":"简短说明"}""")
            }
            val resp = runCatchingNonFatal {
                app.mesh.chatDirect(
                    modelAlias = SolMeshClient.DEFAULT_MODEL,
                    messages = listOf(
                        SolMeshClient.ChatMessage(
                            role = "user",
                            content = prompt,
                            imageBase64Png = snap?.imageBase64?.takeIf { it.isNotBlank() },
                            imageMime = snap?.imageMime ?: "image/jpeg",
                        ),
                    ),
                    maxTokens = 320,
                    reasoningEffort = "low",
                )
            }.getOrNull()?.text.orEmpty()
            // Re-check human takeover & generation AFTER LLM network latency! Never inject a pre-takeover plan!
            if (takeoverChangedSince(stepGen)) {
                awaitNotHumanTakeover()
                step++
                continue
            }
            // Re-check whether recovery replaced slot.vd while awaiting the model response; if so, re-read & replan!
            if (!curVdStillActive()) {
                val nextVd = currentSlotVd() ?: break
                bump("第 $step 步 · 虚拟屏已自愈切换至 #${nextVd.displayId}，重新识别画面…", null)
                if (recoveryReplans < 3) {
                    recoveryReplans++
                } else {
                    step++
                }
                continue
            }
            val jsonStart = resp.indexOf('{')
            val jsonEnd = resp.lastIndexOf('}')
            if (jsonStart < 0 || jsonEnd <= jsonStart) {
                lastFailureNote = "模型未返回有效操作指令"
                break
            }
            val obj = runCatchingNonFatal { json.parseToJsonElement(resp.substring(jsonStart, jsonEnd + 1)).jsonObject }.getOrNull()
            if (obj == null) {
                lastFailureNote = "操作指令解析失败"
                break
            }
            val action = obj["action"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val summary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val prevSig = curVd.currentFrameSignature()
            when (action) {
                "done" -> {
                    val finalText = summary.ifBlank {
                        ocrSummary.lineSequence().filter { it.isNotBlank() }.take(5).joinToString("\n")
                            .ifBlank { "已完成虚拟屏 #${curVd.displayId} 任务：$goal" }
                    }
                    return StepLoopOutcome("done", finalText)
                }
                "tap" -> {
                    val x = obj["x"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val y = obj["y"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val nearLabel = snap?.somMarks
                        ?.minByOrNull { m -> hypot((m.xNorm - x).toDouble(), (m.yNorm - y).toDouble()) }
                        ?.takeIf { m -> hypot((m.xNorm - x).toDouble(), (m.yNorm - y).toDouble()) <= 90.0 }
                        ?.label
                        .orEmpty()
                    val actionLabel = listOf(nearLabel, summary).filter { it.isNotBlank() }.joinToString(" ")
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_click", actionLabel, "$ocrSummary\n$tsv")) {
                        return StepLoopOutcome("error", "已取消付款/交易操作（${actionLabel.ifBlank { "确认支付" }}），请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectTapNorm(x, y)
                    if (ok) {
                        succeededActions++
                        history += "tap($x,$y)"
                        bump("第 $step 步 · 点击 ($x,$y) ${summary.take(18)}", "点击 ($x,$y) $summary")
                    } else {
                        failedActions++
                        lastFailureNote = "点击 ($x,$y) 注入失败"
                        history += "tap_failed($x,$y)"
                        bump("第 $step 步 · 点击未生效，重新核验…", lastFailureNote)
                    }
                }
                "type" -> {
                    val txt = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val wantSubmit = obj["submit"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
                    if (txt.isNotBlank()) {
                        if (takeoverChangedSince(stepGen)) {
                            awaitNotHumanTakeover()
                            step++
                            continue
                        }
                        if (!curVdStillActive()) {
                            if (currentSlotVd() == null) break
                            if (recoveryReplans < 3) recoveryReplans++ else step++
                            continue
                        }
                        val typed = curVd.injectText(txt)
                        if (typed) {
                            // Never implicitly press Enter after type unless submit==true AND payment guard approves!
                            if (wantSubmit) {
                                val submitLabel = summary.ifBlank { "输入并提交「${txt.take(12)}」" }
                                if (!enforcePaymentGuardIfNeeded(curVd, "ui_key", submitLabel, "$ocrSummary\n$tsv")) {
                                    return StepLoopOutcome("error", "已取消付款/交易确认，请按需人工接管虚拟屏 #${curVd.displayId}")
                                }
                                delay(180L)
                                if (takeoverChangedSince(stepGen)) {
                                    awaitNotHumanTakeover()
                                    step++
                                    continue
                                }
                                if (!curVdStillActive()) {
                                    if (currentSlotVd() == null) break
                                    if (recoveryReplans < 3) recoveryReplans++ else step++
                                    continue
                                }
                                val entered = curVd.injectKey(KeyEvent.KEYCODE_ENTER)
                                if (entered) {
                                    succeededActions++
                                    history += "type($txt)+enter"
                                    bump("第 $step 步 · 输入并提交「${txt.take(16)}」", "输入并提交：$txt")
                                } else {
                                    failedActions++
                                    lastFailureNote = "输入后提交回车失败"
                                    history += "type_enter_failed($txt)"
                                    bump("第 $step 步 · 回车提交未生效…", lastFailureNote)
                                }
                            } else {
                                succeededActions++
                                history += "type($txt)"
                                bump("第 $step 步 · 输入「${txt.take(16)}」", "输入：$txt")
                            }
                        } else {
                            failedActions++
                            lastFailureNote = "文本输入「${txt.take(14)}」注入失败"
                            history += "type_failed($txt)"
                            bump("第 $step 步 · 输入未生效…", lastFailureNote)
                        }
                    }
                }
                "swipe" -> {
                    val x1 = obj["x"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val y1 = obj["y"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 750
                    val x2 = obj["x2"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val y2 = obj["y2"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 250
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectSwipeNorm(x1, y1, x2, y2, 320L)
                    if (ok) {
                        succeededActions++
                        history += "swipe"
                        bump("第 $step 步 · 滑动页面", "滑动 ($x1,$y1)->($x2,$y2)")
                    } else {
                        failedActions++
                        lastFailureNote = "滑动手势注入失败"
                        history += "swipe_failed"
                        bump("第 $step 步 · 滑动未生效…", lastFailureNote)
                    }
                }
                "back" -> {
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectBack()
                    if (ok) {
                        succeededActions++
                        history += "back"
                        bump("第 $step 步 · 返回上一页", "返回")
                    } else {
                        failedActions++
                        lastFailureNote = "返回键注入失败"
                        history += "back_failed"
                    }
                }
                "enter" -> {
                    val enterLabel = summary.ifBlank { "确认" }
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_key", enterLabel, "$ocrSummary\n$tsv")) {
                        return StepLoopOutcome("error", "已取消付款/交易确认，请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectKey(KeyEvent.KEYCODE_ENTER)
                    if (ok) {
                        succeededActions++
                        history += "enter"
                        bump("第 $step 步 · 确认回车", "回车")
                    } else {
                        failedActions++
                        lastFailureNote = "回车键注入失败"
                        history += "enter_failed"
                    }
                }
                else -> {
                    lastFailureNote = "未识别的操作类型：$action"
                    break
                }
            }
            if (curVdStillActive()) {
                curVd.awaitFrameSettled(prevSig, 1_100L)
                runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 150L, 0L, 450L) }
            }
            step++
        }
        val liveFinalVd = currentSlotVd() ?: vd
        val finalSnap = runCatchingNonFatal { liveFinalVd.captureScreenSnapshot() }.getOrNull()
        val finalOcr = finalSnap?.ocrText?.lineSequence()?.map { it.trim() }?.filter { it.length >= 2 }?.take(6)?.joinToString("\n").orEmpty()
        return when {
            succeededActions == 0 && (failedActions > 0 || lastFailureNote.isNotBlank() || deterministicAttemptFailed) -> {
                StepLoopOutcome(
                    "error",
                    "虚拟屏 #${liveFinalVd.displayId} 未能完成操作（${lastFailureNote.ifBlank { "触控/输入注入失败" }}），请重试或人工接管",
                )
            }
            succeededActions > 0 && failedActions >= succeededActions -> {
                StepLoopOutcome(
                    "error",
                    "虚拟屏 #${liveFinalVd.displayId} 多步操作失败（成功 $succeededActions / 失败 $failedActions：${lastFailureNote.ifBlank { "注入未生效" }}），请人工接管",
                )
            }
            succeededActions > 0 -> {
                val detail = buildString {
                    append("已在虚拟屏 #${liveFinalVd.displayId} 执行 $succeededActions 步，但尚未确认到达终点（可继续派发指令或人工接管）")
                    if (finalOcr.isNotBlank()) {
                        append("：\n")
                        append(finalOcr)
                    }
                }
                StepLoopOutcome("incomplete", detail)
            }
            else -> null
        }
    }

    /**
     * Strictly determines whether [goal] is a pure "open app only" instruction (e.g. "打开淘宝" / "打开淘宝待命")
     * versus a multi-step command (e.g. "打开淘宝搜索手机"). Returns true ONLY when stripping the open verb,
     * resolved app name/alias, and optional `app/应用/软件/待命` suffixes leaves blank text!
     */
    private fun isOpenAppOnlyGoal(goal: String, targetPkg: String): Boolean {
        val clean = goal.trim()
        if (clean.isEmpty() || targetPkg.isBlank()) return false
        val openVerbRe = Regex("""^(?:帮我|请)?(?:打开|启动|进|进入|open|launch)\s*""", RegexOption.IGNORE_CASE)
        if (!openVerbRe.containsMatchIn(clean)) return false
        val suffixRe = Regex("""(?:[\s，,。；;]*(?:app|应用|软件|待命|即可|就行|一下))+$""", RegexOption.IGNORE_CASE)
        val remainder = suffixRe.replace(openVerbRe.replaceFirst(clean, "").trim(), "").trim()
        if (remainder.isEmpty()) return true
        val aliases = mutableListOf(targetPkg)
        runCatching {
            val ai = app.packageManager.getApplicationInfo(targetPkg, 0)
            app.packageManager.getApplicationLabel(ai)?.toString()?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { aliases += it }
        for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
            if (pkg.equals(targetPkg, ignoreCase = true)) aliases.addAll(kws)
        }
        for ((kw, label) in CANDIDATE_APP_NAMES) {
            val resolvedPkg = runCatching { SolOsAccessibilityService.resolveInstalledPackage(app, label)?.first }.getOrNull()
            if (resolvedPkg != null && resolvedPkg.equals(targetPkg, ignoreCase = true)) {
                aliases += kw
                aliases += label
            }
        }
        val sortedAliases = aliases
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
        for (alias in sortedAliases) {
            if (remainder.equals(alias, ignoreCase = true)) return true
            if (remainder.startsWith(alias, ignoreCase = true)) {
                val afterAlias = suffixRe.replace(remainder.substring(alias.length).trim(), "").trim()
                if (afterAlias.isEmpty()) return true
            }
        }
        return false
    }

    private fun isUnresolvedSimpleOpenGoal(goal: String): Boolean {
        val clean = goal.trim()
        val m = Regex("""^(?:帮我|请)?(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;\n]{1,20})(?:\s*(?:app|应用|软件|待命))?$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean) ?: return false
        val body = m.groupValues[1]
        return !Regex("然后|并且|并|再|搜|搜索|查|查询|比价|找|买|点|发|看|\\band\\b|\\bsearch\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(body)
    }

    private fun extractInAppSearchKeyword(goal: String): String? {
        val m = Regex("""(?:搜索|搜一下|搜|查一下|查询|查|找一下|找|比价|search\s+for|search)\s*["“「]?([^"”」，,。；;\n]{1,36})["”」]?""", RegexOption.IGNORE_CASE)
            .find(goal) ?: return null
        val kw = m.groupValues[1].trim()
            .removePrefix("一下")
            .removeSuffix("的价格")
            .removeSuffix("价格")
            .trim()
        return kw.takeIf { it.isNotEmpty() && !it.equals("待命", true) }
    }

    private fun isPureSearchGoal(goal: String): Boolean {
        val followUpRe = Regex(
            """(然后|并且|并|接着|再|之后|打开首|打开第|点开|进入第|点进|比较|对比|查看参数|看参数|看详情|查看详情|详情页|加入购物车|加购|下单|购买|买|收藏|点赞|关注|评论|发给|发送|截图|筛选|排序|按销量|按价格|\bthen\b|\band\s+(?:open|click|tap|buy|compare|check|view)\b)""",
            RegexOption.IGNORE_CASE,
        )
        return !followUpRe.containsMatchIn(goal)
    }

    internal fun findSearchBoxNormInTsv(tsv: String): Pair<Int, Int>? {
        if (tsv.isBlank()) return null
        var fallbackCandidate: Pair<Int, Int>? = null
        for (line in tsv.lineSequence()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val p = line.split('\t')
            // SolShellUiTree.dumpUiTreeTsv 16-column format:
            // [0]=cls [1]=txt [2]=desc [3]=hint [4]=viewId [5]=clickable [6]=editable ... [11]=visible [12]=pwd [13]=cx [14]=cy [15]=area
            if (p.size < 15 || p[11] != "1") continue
            val cx = p[13].toIntOrNull() ?: continue
            val cy = p[14].toIntOrNull() ?: continue
            if (cx !in 1..998 || cy !in 1..420) continue
            val cls = p[0].lowercase()
            val textFields = "${p[1]} ${p[2]} ${p[3]} ${p[4]}".lowercase()
            val isEditable = p[6] == "1" || cls.contains("edittext")
            val looksSearch = textFields.contains("search") || textFields.contains("搜索") ||
                textFields.contains("query") || textFields.contains("搜你想") ||
                textFields.contains("输入") || cls.contains("search")
            if (isEditable && looksSearch) return cx.coerceIn(10, 990) to cy.coerceIn(10, 420)
            if (looksSearch && fallbackCandidate == null) {
                fallbackCandidate = cx.coerceIn(10, 990) to cy.coerceIn(10, 420)
            } else if (isEditable && fallbackCandidate == null) {
                fallbackCandidate = cx.coerceIn(10, 990) to cy.coerceIn(10, 420)
            }
        }
        return fallbackCandidate
    }

    private fun resolveDevicePortraitDisplaySpec(): Triple<Int, Int, Int> {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        var rawW = 0
        var rawH = 0
        var rawDpi = 0
        if (disp != null) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            disp.getRealMetrics(m)
            rawW = m.widthPixels
            rawH = m.heightPixels
            rawDpi = m.densityDpi
        }
        if ((rawW <= 0 || rawH <= 0) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = app.getSystemService(WindowManager::class.java)
            val b = wm?.currentWindowMetrics?.bounds
            if (b != null && b.width() > 0 && b.height() > 0) {
                rawW = b.width()
                rawH = b.height()
                rawDpi = app.resources.displayMetrics.densityDpi
            }
        }
        if (rawW <= 0 || rawH <= 0) {
            val m = app.resources.displayMetrics
            rawW = m.widthPixels.coerceAtLeast(720)
            rawH = m.heightPixels.coerceAtLeast(1600)
            rawDpi = m.densityDpi.coerceAtLeast(280)
        }
        val portraitW = minOf(rawW, rawH)
        val portraitH = maxOf(rawW, rawH)
        return SolDisplayGeometry.computeOptimalVirtualDisplaySpec(
            rawWidth = portraitW,
            rawHeight = portraitH,
            rawDpi = rawDpi.coerceIn(160, 840),
        )
    }

    private fun tryCreateShellVirtualDisplay(): SolVirtualDisplay? {
        val shell = app.bgHelper.currentShell() ?: return null
        val dm = app.getSystemService(DisplayManager::class.java)
        val (optW, optH, optDpi) = resolveDevicePortraitDisplaySpec()
        return runCatching {
            SolVirtualDisplay(
                shell = shell,
                bufferWidth = optW,
                bufferHeight = optH,
                dpi = optDpi,
                displayManager = dm,
            ).also { created ->
                SolOsAccessibilityService.registerVirtualDisplayGeometry(created.displayId, created.width, created.height)
                created.onDisplayRecoveryNeeded = {
                    scope.launch {
                        respawnSlotVirtualDisplay(created, "slot_surface_watchdog")
                    }
                }
            }
        }.getOrNull()
    }

    /** Stage-3 transparent respawn + verified task evacuation (`__sol_display_evacuate__`) for an individual slot! */
    private suspend fun respawnSlotVirtualDisplay(stalledVd: SolVirtualDisplay, reason: String) {
        val (slotId, storedPkg) = synchronized(lock) {
            val hit = slots.values.firstOrNull { it.vd === stalledVd } ?: return
            hit.id to hit.appPkg
        }
        val pkgHint = storedPkg.ifBlank { runCatching { stalledVd.topPackage().trim() }.getOrDefault("") }
        if (!app.bgHelper.connected.value) return
        val freshVd = tryCreateShellVirtualDisplay() ?: return
        val safePkgHint = pkgHint.trim().takeIf { it.matches(Regex("^[a-zA-Z0-9._]+$")) }.orEmpty()
        val evacuateCmd = if (safePkgHint.isNotEmpty()) {
            "__sol_display_evacuate__:${stalledVd.displayId}:${freshVd.displayId}:$safePkgHint"
        } else {
            "__sol_display_evacuate__:${stalledVd.displayId}:${freshVd.displayId}"
        }
        val evacuated = app.bgHelper.runShellCommand(evacuateCmd)?.first == 0
        val relaunched = if (!evacuated && safePkgHint.isNotEmpty()) {
            runCatching { freshVd.startApp(safePkgHint) }.getOrDefault(false)
        } else {
            false
        }
        var freshTopPkg = if (evacuated || relaunched) {
            runCatching { freshVd.topPackage().trim() }.getOrDefault("")
        } else {
            ""
        }
        if ((evacuated || relaunched) && freshTopPkg.isBlank()) {
            for (attempt in 0 until 3) {
                delay(100L)
                freshTopPkg = runCatching { freshVd.topPackage().trim() }.getOrDefault("")
                if (freshTopPkg.isNotBlank()) break
            }
        }
        val taskReachedFresh = freshVd.isAlive() && (evacuated || relaunched) && freshTopPkg.isNotBlank()
        if (!taskReachedFresh) {
            val oldTopPkg = if (stalledVd.isAlive()) {
                runCatching { stalledVd.topPackage().trim() }.getOrDefault("")
            } else {
                ""
            }
            val hadHostedTask = pkgHint.isNotBlank() || oldTopPkg.isNotBlank()
            val oldStillOwnsTask = stalledVd.isAlive() &&
                (oldTopPkg.isNotBlank() || (!evacuated && !relaunched && hadHostedTask))
            if (oldStillOwnsTask) {
                android.util.Log.w(
                    "SolMultiVScreen",
                    "Slot $slotId respawn aborted ($reason): hosted task did not reach d#${freshVd.displayId} " +
                        "(evacuated=$evacuated relaunched=$relaunched freshTop='$freshTopPkg' oldTop='$oldTopPkg'); " +
                        "destroying empty replacement and retaining live d#${stalledVd.displayId}",
                )
                runCatching { freshVd.destroy() }
                return
            }
        }
        val swapped = synchronized(lock) {
            val s = slots[slotId]
            if (s == null || s.vd !== stalledVd) {
                false
            } else {
                s.vd = freshVd
                if (freshTopPkg.isNotBlank() && s.appPkg.isBlank()) {
                    s.appPkg = freshTopPkg
                }
                s.lastStep = "已自愈恢复独立虚拟屏 #${freshVd.displayId}"
                s.logs += "虚拟屏防冻结自愈 ($reason): #${stalledVd.displayId} -> #${freshVd.displayId}"
                attachFrameCollectorLocked(s, freshVd)
                s.nextFrameVersion()
                s.updatedAtMs = System.currentTimeMillis()
                true
            }
        }
        if (swapped) {
            SolOsAccessibilityService.clearDisplayState(stalledVd.displayId)
            SolGameRuntimeClassifier.clearDisplay(stalledVd.displayId)
            app.dualDriver.syncDisplayGameVetoAsync(stalledVd.displayId, false)
            SolOsAccessibilityService.registerVirtualDisplayGeometry(freshVd.displayId, freshVd.width, freshVd.height)
            runCatching { stalledVd.destroy() }
            freshVd.requestImmediateFrame()
            publishSnapshot()
            syncCaptureThrottling()
        } else {
            runCatching { freshVd.destroy() }
        }
    }

    private fun inferTargetAppPackage(goal: String): String {
        Regex("""\b[a-zA-Z][\w]*(?:\.[\w]+){1,}\b""").findAll(goal).forEach {
            if (app.packageManager.getLaunchIntentForPackage(it.value) != null) return it.value
        }
        for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
            if (kws.any { goal.contains(it, ignoreCase = true) }) {
                if (app.packageManager.getLaunchIntentForPackage(pkg) != null) return pkg
            }
        }
        val matched = CANDIDATE_APP_NAMES.firstOrNull { (kw, _) -> goal.contains(kw, ignoreCase = true) }?.second ?: return ""
        return runCatching { SolOsAccessibilityService.resolveInstalledPackage(app, matched)?.first.orEmpty() }.getOrDefault("")
    }

    /** Draws multi-line wrapped text cleanly inside [maxWidth] so Chinese/English lines NEVER clip off-canvas. */
    private fun drawWrappedText(
        canvas: Canvas,
        text: String,
        x: Float,
        startY: Float,
        maxWidth: Float,
        paint: Paint,
        maxLines: Int,
        lineHeight: Float,
    ): Float {
        if (text.isBlank() || maxLines <= 0 || maxWidth <= 8f) return startY
        var y = startY
        var drawn = 0
        for (paragraph in text.lineSequence()) {
            var remaining = paragraph.trim()
            if (remaining.isEmpty()) continue
            while (remaining.isNotEmpty() && drawn < maxLines) {
                val count = paint.breakText(remaining, true, maxWidth, null).coerceAtLeast(1)
                val isLastAllowed = (drawn == maxLines - 1) && (count < remaining.length)
                val line = if (isLastAllowed && count > 1) {
                    remaining.substring(0, count - 1) + "…"
                } else {
                    remaining.substring(0, count)
                }
                canvas.drawText(line, x, y, paint)
                y += lineHeight
                drawn++
                if (isLastAllowed) return y
                remaining = remaining.substring(count).trimStart()
            }
            if (drawn >= maxLines) break
        }
        return y
    }

    private fun renderWorkerScreenBitmap(slot: LiveSlot?): Bitmap {
        val w = 360
        val h = 640
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val vd = slot?.vd
        val isHelperConnected = vd != null || app.bgHelper.connected.value
        val isSecure = vd?.isSecureProtected == true
        val isMovedEmpty = vd?.displayState?.value == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY

        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                when {
                    isSecure -> intArrayOf(Color.parseColor("#18151F"), Color.parseColor("#2A1B2E"), Color.parseColor("#161925"))
                    isHelperConnected -> intArrayOf(Color.parseColor("#101725"), Color.parseColor("#162338"), Color.parseColor("#132030"))
                    else -> intArrayOf(Color.parseColor("#181D2B"), Color.parseColor("#222A3D"), Color.parseColor("#241F33"))
                },
                null,
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 21f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isHelperConnected) Color.parseColor("#6EE7B7") else Color.parseColor("#A8C7FA")
            textSize = 14f
        }
        val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#93C5FD")
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E8EEF7")
            textSize = 14.5f
        }
        val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = 13f
        }
        val warnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDE68A")
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(34, 255, 255, 255)
        }
        val accentCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isHelperConnected) Color.argb(46, 16, 185, 129) else Color.argb(48, 59, 130, 246)
        }

        val english = app.settings.appLanguage.value.startsWith("en", true)
        val slotTitle = slot?.title ?: "虚拟屏"
        val title = if (vd != null) "$slotTitle · #${vd.displayId}号屏" else slotTitle
        val badge = when {
            isSecure -> if (english) "Protected (FLAG_SECURE)" else "🔒 安全保护页面"
            isMovedEmpty -> if (english) "App moved out · Standby" else "应用已移出 · 独立屏待命"
            slot?.humanTakeover == true -> if (english) "Human Takeover" else "人工接管中"
            slot?.status == "running" -> if (english) "Running in parallel…" else "并行执行中…"
            slot?.status == "done" -> if (english) "Completed" else "✓ 已完成"
            slot?.status == "error" -> if (english) "Error" else "执行异常"
            isHelperConnected -> if (english) "Android Virtual Display Ready" else "● 真实独立屏已连接"
            else -> if (english) "Worker Screen Standby" else "并行工作屏待命"
        }
        c.drawText(title.take(18), 20f, 40f, titlePaint)
        c.drawText(badge, 20f, 64f, subPaint)

        // Top Task & Step Card (wrapped cleanly inside 360px canvas)
        val innerMaxW = (w - 56).toFloat()
        c.drawRoundRect(RectF(16f, 80f, w - 16f, 182f), 16f, 16f, cardPaint)
        val nextY = drawWrappedText(
            canvas = c,
            text = slot?.task?.ifBlank { "待命" } ?: "待命",
            x = 28f,
            startY = 104f,
            maxWidth = innerMaxW,
            paint = bodyPaint,
            maxLines = 2,
            lineHeight = 20f,
        )
        drawWrappedText(
            canvas = c,
            text = slot?.lastStep.orEmpty(),
            x = 28f,
            startY = maxOf(nextY + 4f, 146f),
            maxWidth = innerMaxW,
            paint = mutedPaint,
            maxLines = 2,
            lineHeight = 18f,
        )

        // Middle Content Card (y=194..502): Honest FLAG_SECURE / Result Summary / Live Logs / Standby Launcher
        c.drawRoundRect(RectF(16f, 194f, w - 16f, 502f), 16f, 16f, cardPaint)
        val summary = slot?.resultSummary.orEmpty().trim()
        val recentLogs = slot?.logs?.takeLast(7).orEmpty()
        when {
            isSecure -> {
                c.drawText("🔒 受安全保护", 28f, 228f, warnPaint)
                drawWrappedText(
                    canvas = c,
                    text = "受安全保护（如验证码/支付页），系统禁止虚拟屏采集画面，请点击下方「移至主屏」继续安全操作。",
                    x = 28f,
                    startY = 258f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 6,
                    lineHeight = 22f,
                )
            }
            isMovedEmpty -> {
                c.drawText("独立屏已清空待命", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "当前应用已移至主屏或其他虚拟屏。可点击下方快捷 App 按钮启动新应用，或输入指令继续并行执行。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 6,
                    lineHeight = 22f,
                )
            }
            summary.isNotBlank() -> {
                c.drawText(if (english) "Result Summary" else "执行结果", 28f, 222f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = summary,
                    x = 28f,
                    startY = 248f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 11,
                    lineHeight = 21f,
                )
            }
            recentLogs.isNotEmpty() -> {
                c.drawText(if (english) "Live Progress" else "实时步骤日志", 28f, 222f, sectionPaint)
                var ly = 248f
                for (line in recentLogs) {
                    if (ly > 480f) break
                    ly = drawWrappedText(
                        canvas = c,
                        text = "• $line",
                        x = 28f,
                        startY = ly,
                        maxWidth = innerMaxW,
                        paint = mutedPaint,
                        maxLines = 2,
                        lineHeight = 19f,
                    ) + 4f
                }
            }
            isHelperConnected -> {
                c.drawText(if (english) "Virtual Display Standby" else "独立屏待命启动器", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "真实 Android 虚拟屏已就绪（无前景窗口时显示待命画布）。点击下方任意 App 图标或发送指令即可在独立屏运行，互不干扰主屏。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 7,
                    lineHeight = 22f,
                )
            }
            else -> {
                c.drawText(if (english) "Parallel Worker Mode" else "并行工作屏模式", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "当前可直接运行并发搜索/资料整理任务；连接无线调试助手后，每块卡片自动升级为真实 Android 独立手机屏幕。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 7,
                    lineHeight = 22f,
                )
            }
        }

        // Bottom Context-Accurate Footer Card (NEVER show "Connect helper" when already connected!)
        c.drawRoundRect(RectF(16f, 514f, w - 16f, 608f), 20f, 20f, accentCardPaint)
        if (isHelperConnected) {
            val footerTitle = when {
                isSecure -> if (english) "Tap 'Move to Main' below" else "受安全保护 · 请移至主屏操作"
                vd != null -> if (english) "Display #${vd.displayId} connected" else "✓ 真实独立屏 #${vd.displayId} 已连接"
                else -> if (english) "Virtual screen helper connected" else "✓ 虚拟屏助手已连接"
            }
            val footerSub = when {
                isSecure -> if (english) "System hides secure windows on virtual screens" else "验证码/密码框由系统安全层隐藏"
                else -> if (english) "Pick an app or send a task below" else "点击下方 App 或输入指令立即启动"
            }
            c.drawText(footerTitle, 28f, 548f, bodyPaint)
            drawWrappedText(c, footerSub, 28f, 574f, innerMaxW, subPaint, maxLines = 2, lineHeight = 18f)
        } else {
            c.drawText(if (english) "Connect virtual screen helper" else "连接无线调试虚拟屏助手", 28f, 548f, bodyPaint)
            drawWrappedText(
                canvas = c,
                text = if (english) "Tap here to open wireless debugging setup" else "轻触此处打开无线调试连接设置",
                x = 28f,
                startY = 574f,
                maxWidth = innerMaxW,
                paint = subPaint,
                maxLines = 2,
                lineHeight = 18f,
            )
        }
        return bmp
    }

    private fun detachSlotLocked(slotId: String): SolVirtualDisplay? {
        val s = slots.remove(slotId)
        order.remove(slotId)
        if (s != null) {
            s.frameJob?.cancel()
            s.frameJob = null
            s.job?.cancel()
            s.job = null
            s.inputChannel.close()
            while (true) {
                val dropped = s.inputChannel.tryReceive().getOrNull() ?: break
                runCatching { dropped.onCancel() }
            }
            s.inputJob?.cancel()
            s.inputJob = null
            if (s.muted && s.appPkg.isNotBlank()) {
                unmuteSlotPkgIfNeededAsync(s.appPkg, excludeSlotId = slotId)
            }
            s.vd?.let { oldVd ->
                SolOsAccessibilityService.clearDisplayState(oldVd.displayId)
                SolGameRuntimeClassifier.clearDisplay(oldVd.displayId)
                app.dualDriver.syncDisplayGameVetoAsync(oldVd.displayId, false)
            }
        }
        return s?.vd.also { s?.vd = null }
    }

    private fun publishSnapshot(forceVisible: Boolean? = null) {
        var startKeepAliveCount: Int? = null
        var stopKeepAlive = false
        var renewKeepAlive = false
        synchronized(lock) {
            val list = order.mapNotNull { slots[it]?.toView() }
            val vis = forceVisible ?: _snapshot.value.visible
            val nextSnap = PoolSnapshot(
                visible = vis && list.isNotEmpty(),
                activeCount = list.count { it.status == "running" || it.humanTakeover },
                slots = list,
                focusedSlotId = requestedFocusSlotId?.takeIf { fid -> list.any { it.id == fid } },
            )
            _snapshot.value = nextSnap
            val shouldHold = nextSnap.activeCount > 0
            if (shouldHold && !holdingPoolKeepAlive) {
                holdingPoolKeepAlive = true
                startKeepAliveCount = nextSnap.activeCount
                lastPoolLockRenewMs = android.os.SystemClock.uptimeMillis()
            } else if (!shouldHold && holdingPoolKeepAlive) {
                holdingPoolKeepAlive = false
                stopKeepAlive = true
            } else if (shouldHold && holdingPoolKeepAlive) {
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (nowMs - lastPoolLockRenewMs >= 10 * 60_000L) {
                    lastPoolLockRenewMs = nowMs
                    renewKeepAlive = true
                }
            }
        }
        startKeepAliveCount?.let { count ->
            runCatching {
                SolBgTaskService.start(app, POOL_KEEPALIVE_TOKEN, "Sol 多虚拟屏矩阵运行中", "$count 块虚拟屏并行保活中")
            }
        }
        if (renewKeepAlive) {
            runCatching { SolBgTaskService.renewLocks(app, POOL_KEEPALIVE_TOKEN) }
        }
        if (stopKeepAlive) {
            runCatching { SolBgTaskService.stop(app, POOL_KEEPALIVE_TOKEN) }
        }
    }

    companion object {
        const val MAX_SLOTS = 4
        private const val POOL_KEEPALIVE_TOKEN = "multi_vscreen_pool"
        private val RECLAIMABLE_STATUSES = setOf("done", "error", "cancelled", "incomplete")

        @Volatile
        private var activePoolInstance: SolMultiVirtualScreenPool? = null

        /** Non-eager snapshot of packages currently hosted on active shell VirtualDisplays in the pool. */
        internal fun activeShellDisplayPackages(): Set<String> {
            val pool = activePoolInstance ?: return emptySet()
            return pool.snapshotStates()
                .asSequence()
                .filter { it.backendMode == "shell_vd" && it.appPkg.isNotBlank() }
                .map { it.appPkg.trim() }
                .toSet()
        }

        private val DIRECT_APP_PKG_MAP = listOf(
            listOf("chrome", "浏览器", "网页", "browser") to "com.android.chrome",
            listOf("settings", "设置", "系统设置") to "com.android.settings",
            listOf("calendar", "日历", "日程") to "com.android.calendar",
            listOf("clock", "时钟", "闹钟", "计时") to "com.android.deskclock",
            listOf("contacts", "通讯录", "联系人") to "com.android.contacts",
            listOf("taobao", "淘宝") to "com.taobao.taobao",
            listOf("wechat", "微信") to "com.tencent.mm",
            listOf("meituan", "美团") to "com.sankuai.meituan",
            listOf("jd", "京东") to "com.jingdong.app.mall",
            listOf("pdd", "pinduoduo", "拼多多") to "com.xunmeng.pinduoduo",
            listOf("bili", "bilibili", "b站", "哔哩哔哩") to "tv.danmaku.bili",
            listOf("douyin", "抖音") to "com.ss.android.ugc.aweme",
            listOf("xiaohongshu", "小红书") to "com.xingin.xhs",
            listOf("alipay", "支付宝") to "com.eg.android.AlipayGphone",
            listOf("youtube") to "com.google.android.youtube",
            listOf("gmail") to "com.google.android.gm",
            listOf("maps", "高德", "高德地图") to "com.autonavi.minimap",
        )

        private val CANDIDATE_APP_NAMES = listOf(
            "微信" to "微信", "淘宝" to "淘宝", "美团" to "美团", "京东" to "京东",
            "拼多多" to "拼多多", "B站" to "哔哩哔哩", "bilibili" to "哔哩哔哩", "哔哩哔哩" to "哔哩哔哩",
            "抖音" to "抖音", "小红书" to "小红书", "支付宝" to "支付宝", "高德" to "高德地图",
            "百度" to "百度地图", "携程" to "携程", "飞书" to "飞书", "设置" to "设置",
            "Settings" to "Settings", "日历" to "Calendar", "Calendar" to "Calendar",
            "时钟" to "Clock", "Clock" to "Clock", "通讯录" to "Contacts", "Contacts" to "Contacts",
            "浏览器" to "Chrome", "Chrome" to "Chrome", "Gmail" to "Gmail", "YouTube" to "YouTube",
        )

        private val KNOWN_APP_ALIAS_PREFIXES: List<String> = (
            DIRECT_APP_PKG_MAP.flatMap { it.first } + CANDIDATE_APP_NAMES.map { it.first }
        ).distinctBy { it.lowercase() }.sortedByDescending { it.length }

        private val COMPOUND_ACTION_IN_OPEN_RE = Regex(
            """(并|然后|再|搜|查|买|点|发|看|刷|领|抢|找|聊|订|比价|播放|登录|关注|点赞|评论|加购|下单|支付|回复|输入|写|去|给|帮)""",
            RegexOption.IGNORE_CASE,
        )

        private val EXPLICIT_MULTI_VSCREEN_RE = Regex(
            """(多个虚拟屏|同时开.*虚拟屏|开[两二2三3四4]个虚拟屏|并行.*虚拟屏|同时显示.*虚拟屏|虚拟屏.*并行|双虚拟屏|多屏并行|virtual\s*screens?.*parallel|parallel\s*virtual\s*screens?|(?:open|run|launch|start|show)\s*(?:two|2|three|3|four|4|multiple|multi)\s*virtual\s*screens?)""",
            RegexOption.IGNORE_CASE,
        )

        private val NATURAL_PARALLEL_CUE_RE = Regex(
            """(同时|一起|顺便|顺手|分别|一边.{2,24}一边|并行|多屏|多个虚拟屏|双虚拟屏|parallel|at the same time|simultaneously)""",
            RegexOption.IGNORE_CASE,
        )

        private val SEQUENTIAL_DEPENDENCY_RE = Regex(
            """(把.{0,14}(?:结果|价格|链接|内容|截图|信息).{0,6}(?:发给|转发|复制|告诉|整理|汇总)|查完再|比价后发|对比后发|然后把|接着把|再去对比|综合对比)""",
        )

        private fun inferStaticAppKeyForCoalescing(clause: String): String? {
            val low = clause.lowercase()
            for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
                if (kws.any { low.contains(it.lowercase()) }) return pkg
            }
            for ((kw, label) in CANDIDATE_APP_NAMES) {
                if (low.contains(kw.lowercase())) return label
            }
            return null
        }

        /**
         * Pure JVM-testable parser for BOTH explicit multi-screen commands AND natural independent
         * parallel multi-app fan-out requests (e.g. "同时查高德路线、美团评分、帮我回复微信"),
         * rejecting data-dependent sequential chains and coalescing same-package subtasks!
         */
        fun parseParallelRequestStatic(task: String, shellConnected: Boolean = true): List<String>? {
            val clean = task.trim()
            if (clean.length < 8) return null
            val low = clean.lowercase()

            val explicitMulti = EXPLICIT_MULTI_VSCREEN_RE.containsMatchIn(low)
            if (!explicitMulti && SEQUENTIAL_DEPENDENCY_RE.containsMatchIn(clean)) return null
            if (!explicitMulti && !NATURAL_PARALLEL_CUE_RE.containsMatchIn(clean)) return null

            val stripped = clean
                .replace(Regex("""^(?:帮我|请)?(?:同时|顺便|分别)?(?:打开|开|启动|显示)?(?:[两二2三3四4多]个)?(?:并行)?(?:虚拟屏)?[，,：:\s]*"""), "")
                .replace(Regex("""^(?:please\s+)?(?:open|run|launch|start|show)\s+(?:two|2|three|3|four|4|multiple)\s+(?:parallel\s+)?virtual\s+screens?(?:\s+in\s+parallel)?(?:[:,\s-]+)?""", RegexOption.IGNORE_CASE), "")
                .trim()

            val rawParts = Regex(
                """(?:第?[一二三四1234]个(?:虚拟屏)?|一个|另一个|还有一个|一边|另一边|同时|另外|并且|顺便|以及|first|second|third|one\s+(?:to\s+)?|another\s+(?:to\s+)?)[：:\s]*|[、；;\n]|，(?=\s*(?:用|在|去|打开|查|帮我|回复|搜|看|发|给))|,\s*(?=and\s+|then\s+|one\s+|second\s+)""",
                RegexOption.IGNORE_CASE,
            )
                .split(stripped)
                .map { it.trim().trim('，', ',', '。', '；', ';', '、', '和', '与') }
                .filter { it.length >= 3 }

            if (rawParts.size < 2) {
                if (!explicitMulti) return null
                if (stripped.equals("for work", ignoreCase = true) || stripped.isBlank()) {
                    return listOf("打开 Chrome 查今日行业热点", "打开设置查看系统状态")
                }
                return listOf(stripped, "待命虚拟屏（可随时接管或派发任务）")
            }

            // Coalesce subtasks targeting the SAME package so Android singleTask never thrashes across sibling VDs!
            val groupedByPkg = LinkedHashMap<String, MutableList<String>>()
            var anonIdx = 0
            for (part in rawParts) {
                val key = inferStaticAppKeyForCoalescing(part) ?: "anon_${anonIdx++}"
                groupedByPkg.getOrPut(key) { mutableListOf() }.add(part)
            }
            val independentSubtasks = groupedByPkg.values.map { it.joinToString("，并且") }.take(MAX_SLOTS)

            if (!explicitMulti && (independentSubtasks.size < 2 || !shellConnected)) return null
            return independentSubtasks
        }

        /**
         * Pure parser for natural-language numbered virtual screen instructions (Voice or Text):
         * e.g. "在1打开抖音", "在11号屏搜美食", "在虚拟屏1点返回", "1号屏打开微信", "接管11号屏", "关闭虚拟屏2".
         */
        fun parseDirectedSlotRequestStatic(text: String): DirectedSlotCommand? {
            val clean = text.trim()
            if (clean.length < 2) return null

            fun parseNum(raw: String): Int? = when (raw.trim()) {
                "一" -> 1
                "二", "两" -> 2
                "三" -> 3
                "四" -> 4
                else -> raw.trim().toIntOrNull()
            }

            fun classifyBody(rawBody: String): Pair<String, String> {
                val body = rawBody.trim().trimStart('，', ',', '：', ':', ' ')
                return when {
                    Regex("""^(?:返回|后退|退回|上一页|点返回|back)$""", RegexOption.IGNORE_CASE).matches(body) -> "back" to body
                    Regex("""^(?:回桌面|回主页|桌面|主页|home)$""", RegexOption.IGNORE_CASE).matches(body) -> "home" to body
                    Regex("""^(?:拉回主屏|移回主屏|移到主屏|切回主屏|拉回|上主屏|to\s*main)$""", RegexOption.IGNORE_CASE).matches(body) -> "to_main" to body
                    Regex("""^(?:接管|人工接管|暂停|我来操作|takeover)$""", RegexOption.IGNORE_CASE).matches(body) -> "takeover" to body
                    Regex("""^(?:交回|恢复|继续执行|交给你|resume)$""", RegexOption.IGNORE_CASE).matches(body) -> "resume" to body
                    Regex("""^(?:关闭|关掉|退出|close)$""", RegexOption.IGNORE_CASE).matches(body) -> "close" to body
                    Regex("""^(?:查看|显示|放大|聚焦|focus)$""", RegexOption.IGNORE_CASE).matches(body) -> "focus" to body
                    Regex("""^(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;]{1,18})$""", RegexOption.IGNORE_CASE).matches(body) -> {
                        val appName = Regex("""^(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;]{1,18})$""", RegexOption.IGNORE_CASE)
                            .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                        val hasAliasActionTail = KNOWN_APP_ALIAS_PREFIXES.any { alias ->
                            if (appName.length > alias.length && appName.startsWith(alias, ignoreCase = true)) {
                                val tail = appName.substring(alias.length)
                                    .replace(Regex("""^(?:app|应用|软件|待命|一下)$""", RegexOption.IGNORE_CASE), "")
                                tail.isNotEmpty()
                            } else {
                                false
                            }
                        }
                        if (appName.isNotBlank() && !hasAliasActionTail && !COMPOUND_ACTION_IN_OPEN_RE.containsMatchIn(appName)) {
                            "open_app" to appName
                        } else {
                            "run" to body
                        }
                    }
                    else -> "run" to body
                }
            }

            val prefixActionRe = Regex(
                """^(?:帮我|请)?(接管|人工接管|控制|暂停|恢复|交回|继续|关闭|关掉|关|查看|显示|打开|切到|聚焦|拉回|移回主屏|返回)\s*(?:第)?\s*(?:虚拟屏|独立屏|副屏|屏幕|屏)?\s*#?(\d{1,3}|[一二两三四])\s*(?:号虚拟屏|号独立屏|号屏|号)?\s*(.*)$""",
                RegexOption.IGNORE_CASE,
            )
            prefixActionRe.matchEntire(clean)?.let { m ->
                val verb = m.groupValues[1]
                val num = parseNum(m.groupValues[2])
                val tail = m.groupValues[3].trim()
                if (num != null && num > 0) {
                    val hasExplicitScreenWord = clean.contains("屏") || verb in setOf("接管", "人工接管", "交回", "拉回", "移回主屏", "聚焦")
                    if (hasExplicitScreenWord) {
                        val kind = when {
                            verb in setOf("接管", "人工接管", "暂停") && tail.isEmpty() -> "takeover"
                            verb in setOf("恢复", "交回", "继续") && tail.isEmpty() -> "resume"
                            verb in setOf("关闭", "关掉", "关") && tail.isEmpty() -> "close"
                            verb in setOf("拉回", "移回主屏") && tail.isEmpty() -> "to_main"
                            verb == "返回" && tail.isEmpty() -> "back"
                            verb in setOf("查看", "显示", "切到", "聚焦", "控制", "打开") && tail.isEmpty() -> "focus"
                            tail.isNotEmpty() -> classifyBody(tail).first
                            else -> "focus"
                        }
                        val body = if (tail.isNotEmpty()) classifyBody(tail).second else clean
                        return DirectedSlotCommand(screenNumber = num, actionKind = kind, commandBody = body)
                    }
                }
            }

            val targetedPatterns = listOf(
                Regex(
                    """^(?:帮我|请)?(?:在|用|让|把|给)?\s*(?:第)?\s*(?:(?:虚拟屏|独立屏|副屏|屏幕|屏)\s*#?(\d{1,3}|[一二两三四])\s*(?:号|上|里|中)?|#?(\d{1,3}|[一二两三四])\s*(?:号虚拟屏|号独立屏|号屏幕|号屏))\s*[，,：:\s]*(.+)$""",
                    RegexOption.IGNORE_CASE,
                ),
                Regex(
                    """^(?:帮我|请)?(?:在|用|让|给)\s*#?(\d{1,3}|[一二两三四])\s*[，,：:\s]*((?:打开|启动|进|进入|搜|搜索|查|查找|点|点击|滑|滑动|刷|看|发|发送|输入|写|买|帮我|返回|点返回|回主页|桌面|接管|暂停|恢复|交回|关闭|关掉|拉回|移回主屏|移到主屏|切回|去|找|登录|领|抢|刷视频|放|播|播放|打开一下).+)$""",
                    RegexOption.IGNORE_CASE,
                ),
                Regex(
                    """^(?:on\s+|in\s+|use\s+)?(?:virtual\s*screen|screen|display)\s*#?(\d{1,3})\s*[:,]?\s+(.+)$""",
                    RegexOption.IGNORE_CASE,
                ),
            )
            for (re in targetedPatterns) {
                val m = re.matchEntire(clean) ?: continue
                val rawNum = if (m.groupValues.size >= 4) {
                    m.groupValues[1].ifEmpty { m.groupValues[2] }
                } else {
                    m.groupValues[1]
                }
                val body = m.groupValues.last().trim()
                val num = parseNum(rawNum) ?: continue
                if (num <= 0 || body.isEmpty()) continue
                val (kind, normalizedBody) = classifyBody(body)
                return DirectedSlotCommand(screenNumber = num, actionKind = kind, commandBody = normalizedBody)
            }
            return null
        }
    }
}
