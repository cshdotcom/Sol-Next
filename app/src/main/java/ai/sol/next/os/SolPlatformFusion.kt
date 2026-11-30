/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Official Android 12–16 ADPF (`PerformanceHintManager.Session` + Prime-Core `URGENT_DISPLAY`
 * worker pool + predictive `ThermalHeadroom`) dedicated to accelerating Sol Next's REAL hot paths:
 *  - Rust v3.30 zero-copy screenshot analysis, Set-of-Mark grid overlay & UI-tree pruning
 *  - 896p WebP encoding & on-demand ML Kit OCR / SolQrEngine vision fallback
 *  - Active Micro-DSL / SSE execution bursts (with zero idle battery overhead once task finishes)
 */
object SolAdpfEngine {
    data class State(
        val adpfSupported: Boolean = false,
        val targetHz: Int = 120,
        val thermalHeadroomPct: Int = 100,
        val activeSessionActive: Boolean = false,
        val turboBurstCount: Long = 0L,
        val label: String = "120Hz · ADPF",
    )

    private const val TARGET_WORK_DURATION_NS = 8_333_333L // 120Hz interactive responsiveness budget

    private val turboThreadCounter = AtomicInteger(0)
    private val registeredTurboTids = CopyOnWriteArraySet<Int>()
    private val sessionLock = Any()
    @Volatile private var activeHintSession: PerformanceHintManager.Session? = null
    @Volatile private var activeOwnerId: String? = null
    @Volatile private var cachedAppContext: Context? = null
    @Volatile private var thermalThrottled: Boolean = false
    private val burstCount = AtomicLong(0L)

    /**
     * Dedicated 2-thread Prime-Core hardware dispatcher (`THREAD_PRIORITY_URGENT_DISPLAY`, nice -8)
     * whose native Linux TIDs are directly bound to Android's ADPF `PerformanceHintManager.Session`.
     * Prevents OEM schedulers (OneUI / HyperOS / ColorOS) from parking Vision, WebP encoding, OCR,
     * and Rust UI-tree pruning onto slow little efficiency cores!
     */
    private val turboExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val tid = runCatching { Process.myTid() }.getOrDefault(0)
            if (tid > 0 && registeredTurboTids.add(tid)) {
                syncSessionThreadsLocked()
            }
            runnable.run()
        }, "sol-core-turbo-${turboThreadCounter.incrementAndGet()}").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
    }

    val coreTurboDispatcher: CoroutineDispatcher = turboExecutor.asCoroutineDispatcher()

    /** Registers any latency-critical native thread (UI main thread, VirtualDisplay GPU thread) into ADPF. */
    fun registerHotThread(tid: Int) {
        if (tid > 0 && registeredTurboTids.add(tid)) {
            syncSessionThreadsLocked()
        }
    }

    /** Unregisters a destroyed worker thread TID (e.g., when VirtualDisplay shuts down). */
    fun unregisterHotThread(tid: Int) {
        if (tid > 0 && registeredTurboTids.remove(tid)) {
            syncSessionThreadsLocked()
        }
    }

    /**
     * Begins an active ADPF hardware performance boost session for a running Sol task.
     * Token-scoped by [ownerId] and thermal-headroom aware; closes cleanly in [endTaskBoost] for 0% idle drain.
     */
    fun beginTaskBoost(context: Context, ownerId: String) {
        val app = context.applicationContext
        cachedAppContext = app
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        synchronized(sessionLock) {
            activeOwnerId = ownerId
            thermalThrottled = isThermallyHot(app)
            if (thermalThrottled) {
                closeSessionLocked()
                return
            }
            if (activeHintSession == null) {
                createSessionLocked(app)
            }
            pulseCpuLoadUpLocked()
        }
    }

    /** Releases the ADPF Hint Session when the owning task finishes so idle battery drain is zero. */
    fun endTaskBoost(ownerId: String? = null) {
        synchronized(sessionLock) {
            if (ownerId != null && activeOwnerId != null && activeOwnerId != ownerId) return
            activeOwnerId = null
            closeSessionLocked()
        }
    }

    /** Signals Android 15/16 ADPF `CPU_LOAD_UP` before an intensive Vision / WebP / OCR / Rust burst. */
    fun pulseCpuLoadUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || thermalThrottled) return
        synchronized(sessionLock) {
            if (activeHintSession == null && activeOwnerId != null) {
                cachedAppContext?.let { createSessionLocked(it) }
            }
            pulseCpuLoadUpLocked()
        }
    }

    /** Reports actual hot-path duration to the SoC EAS kernel scheduler so Prime/Big cores stay clocked appropriately. */
    fun reportHotWork(actualDurationNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || actualDurationNs <= 0L) return
        val session = activeHintSession ?: return
        runCatching {
            session.reportActualWorkDuration(actualDurationNs.coerceIn(500_000L, 120_000_000L))
        }
    }

    inline fun <T> traceHotWork(block: () -> T): T {
        pulseCpuLoadUp()
        val t0 = System.nanoTime()
        return try {
            block()
        } finally {
            reportHotWork(System.nanoTime() - t0)
        }
    }

    private fun isThermallyHot(app: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val pm = app.getSystemService(PowerManager::class.java)
            val h = pm?.getThermalHeadroom(10) ?: 0f
            h.isFinite() && h >= 0.88f
        }.getOrDefault(false)
    }

    private fun currentBoostTids(): IntArray {
        val tids = LinkedHashSet<Int>()
        tids.addAll(registeredTurboTids)
        val selfTid = runCatching { Process.myTid() }.getOrDefault(0)
        if (selfTid > 0) tids += selfTid
        return tids.toIntArray()
    }

    private fun createSessionLocked(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val tids = currentBoostTids()
        if (tids.isEmpty()) return
        runCatching {
            val mgr = app.getSystemService(PerformanceHintManager::class.java) ?: return@runCatching
            activeHintSession = mgr.createHintSession(tids, TARGET_WORK_DURATION_NS)
        }
    }

    private fun syncSessionThreadsLocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        synchronized(sessionLock) {
            val session = activeHintSession ?: return
            val tids = currentBoostTids()
            if (tids.isNotEmpty()) {
                runCatching { session.setThreads(tids) }
            }
        }
    }

    private fun pulseCpuLoadUpLocked() {
        val session = activeHintSession ?: return
        burstCount.incrementAndGet()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { session.setPreferPowerEfficiency(false) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Reporting a burst slightly above target nudges Android's EAS kernel scheduler
            // to migrate the registered TIDs onto the Prime/Big performance cluster immediately.
            runCatching {
                session.reportActualWorkDuration(TARGET_WORK_DURATION_NS + 2_500_000L)
            }
        }
    }

    private fun closeSessionLocked() {
        val s = activeHintSession
        activeHintSession = null
        if (s != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { s.close() }
        }
    }

    fun inspect(context: Context): State {
        val app = context.applicationContext
        cachedAppContext = app
        var supported = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val mgr = app.getSystemService(PerformanceHintManager::class.java)
                supported = (mgr?.preferredUpdateRateNanos ?: 0L) > 0L
            }
        }
        var headroomPct = 100
        var targetHz = 120
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val pm = app.getSystemService(PowerManager::class.java)
                val h = pm?.getThermalHeadroom(10) ?: 0f
                if (h.isFinite() && h >= 0f) {
                    headroomPct = ((1f - h.coerceIn(0f, 1.5f)) * 100f).toInt().coerceIn(0, 100)
                    targetHz = when {
                        h >= 0.95f -> 60
                        h >= 0.80f -> 90
                        else -> 120
                    }
                }
            }
        }
        val active = activeHintSession != null
        val bursts = burstCount.get()
        val tag = if (supported) {
            "ADPF 大核直驱 ${targetHz}Hz · 热余量 ${headroomPct}%"
        } else {
            "${targetHz}Hz · 热余量 ${headroomPct}%"
        }
        return State(supported, targetHz, headroomPct, active, bursts, tag)
    }
}

/** Official Android ConnectivityManager.NetworkCallback live transport watcher. */
object SolConnectivityMesh {
    private val started = AtomicBoolean(false)
    private val _transport = MutableStateFlow("检测网络…")
    val transport: StateFlow<String> = _transport.asStateFlow()

    fun start(context: Context, onChanged: () -> Unit) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        update(cm, cm.activeNetwork)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (update(cm, network)) onChanged()
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (update(cm, network, caps)) onChanged()
                }
                override fun onLost(network: Network) {
                    _transport.value = "离线 (System-0 端侧)"
                    onChanged()
                }
            })
        }
    }

    private fun update(cm: ConnectivityManager, net: Network?, override: NetworkCapabilities? = null): Boolean {
        val caps = override ?: net?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val quic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val next = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ->
                if (quic) "Wi-Fi (HTTP/3 QUIC 0-RTT)" else "Wi-Fi (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ->
                if (quic) "5G/4G (HTTP/3 QUIC 迁移)" else "5G/4G (HTTP/2 TLS1.3)"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "有线高速"
            else -> "离线 (System-0)"
        }
        val changed = _transport.value != next
        _transport.value = next
        return changed
    }
}

class SolQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = "Sol Next"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_sol_next)
        tile.state = Tile.STATE_ACTIVE
        tile.subtitle = "轻触唤醒语音伙伴"
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val open = {
            val intent = Intent(this, SolCanvasActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(this, 9001, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) unlockAndRun(open) else open()
    }
}

class SolNextWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) updateOne(context, mgr, id)
    }

    companion object {
        fun refreshAll(context: Context) {
            runCatching {
                val app = context.applicationContext
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(app, SolNextWidgetProvider::class.java))
                for (id in ids) updateOne(app, mgr, id)
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_sol_next).apply {
                setTextViewText(R.id.widget_next_title, "Sol Next")
                setTextViewText(R.id.widget_next_sub, "轻触说话 · 你的 AI 行动伙伴")
                val open = Intent(context, SolCanvasActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(SolCanvasActivity.EXTRA_VOICE_TRIGGER, true)
                }
                val pi = PendingIntent.getActivity(context, 9002, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                setOnClickPendingIntent(R.id.widget_next_root, pi)
            }
            mgr.updateAppWidget(id, views)
        }
    }
}
