/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.os.SolConnectivityMesh
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.settings.SolSettingsStore
import android.app.KeyguardManager
import android.app.Notification
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.SystemClock
import android.os.UserManager
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.text.DateFormat
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import android.os.Build

/**
 * Live Multi-Sensor + NPU/SNN Perception Snapshot for Sol Next Personal Twin.
 */
data class SolPerceptionSnapshot(
    val foregroundPkg: String = "",
    val foregroundLabel: String = "",
    val dwellSec: Long = 0L,
    val screenArchetype: String = "standby",
    val brainLobe: String = "THALAMUS",
    val vitalityPct: Int = 82,
    val focusPct: Int = 78,
    val cautionPct: Int = 18,
    val batteryPct: Int = -1,
    val isCharging: Boolean = false,
    val networkType: String = "检测中",
    val ringerMode: String = "响铃",
    val timeSegment: String = "",
    val recentApps: List<String> = emptyList(),
    val recentNotifications: List<String> = emptyList(),
    val todayEventCount: Int = 0,
    val todayTopApps: List<String> = emptyList(),
    val suggestedPrompt: String = "",
    val updatedAtMs: Long = 0L,
) {
    fun toPromptContext(scope: String = "all"): String {
        val s = scope.trim().lowercase()
        val all = s.isBlank() || s == "all"
        val sb = StringBuilder()
        if (all || s == "device") {
            val bat = if (batteryPct in 0..100) {
                "${batteryPct}%（${if (isCharging) "充电中" else "未充电"}）"
            } else {
                "未知"
            }
            val seg = timeSegment.ifBlank { "当前" }
            sb.appendLine("- 设备状态：时段=$seg · 电量=$bat · 网络=$networkType · 声音=$ringerMode")
        }
        if (all || s == "neural") {
            sb.appendLine("- 神经感知：场景=$screenArchetype · 活跃脑区=$brainLobe · 活力${vitalityPct}% · 专注${focusPct}% · 警觉${cautionPct}%")
        }
        if (all || s == "apps") {
            val fg = when {
                foregroundLabel.isNotBlank() -> "$foregroundLabel($foregroundPkg, 停留${dwellSec}s)"
                foregroundPkg.isNotBlank() -> "$foregroundPkg(停留${dwellSec}s)"
                else -> "待无障碍感知"
            }
            sb.appendLine("- 当前前台：$fg")
            if (recentApps.isNotEmpty()) {
                sb.appendLine("- 近期应用轨迹：${recentApps.take(6).joinToString(" → ")}")
            }
            val topStr = if (todayTopApps.isNotEmpty()) " · 高频=${todayTopApps.take(5).joinToString("、")}" else ""
            sb.appendLine("- 今日活动：共${todayEventCount}条感知事件$topStr")
        }
        if (all || s == "notifications") {
            if (recentNotifications.isNotEmpty()) {
                sb.appendLine("- 近期安全通知(${recentNotifications.size}条)：${recentNotifications.take(6).joinToString(" | ")}")
            } else {
                sb.appendLine("- 近期安全通知：暂无新通知")
            }
        }
        if (all && suggestedPrompt.isNotBlank()) {
            sb.appendLine("- 主动建议：$suggestedPrompt")
        }
        return sb.toString().trim()
    }
}

data class SolTimelineEvent(
    val timestampMs: Long,
    val packageName: String,
    val appLabel: String,
    val kind: String,
    val detail: String,
)

data class SolNeuralReadout(
    val activeLobe: String = "PREFRONTAL",
    val vitalityPct: Int = 82,
    val focusPct: Int = 78,
    val cautionPct: Int = 18,
)

/**
 * Real Multi-Sensor + NPU/SNN Personal Perception Engine with Android KeyStore AES-256-GCM
 * encrypted local SQLite timeline (`sol-next-timeline.db`).
 *
 * Zero-config all-ON by default: observes all safe non-self non-password apps, reads real
 * BatteryManager / ConnectivityManager / AudioManager / LocalTime sensors, runs throttled
 * on-device NPU scene perception, and captures safe non-OTP notifications automatically.
 */
class SolPersonalPerception(
    context: Context,
    private val settings: SolSettingsStore,
    private val perceiveScreenOnNpu: (
        pkg: String,
        summary: String,
        elementCount: Int,
        clickableCount: Int,
        editableCount: Int,
        treePoor: Boolean,
    ) -> String? = { _, _, _, _, _, _ -> null },
    private val readNeuralReadout: () -> SolNeuralReadout = { SolNeuralReadout() },
    private val readExtraFacts: () -> List<String> = { emptyList() },
) {
    private val app = context.applicationContext
    private val cipher = SolLocalCipher("sol-next-timeline-aes")
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-next-timeline-writer").apply { isDaemon = true }
    }
    private val perceptionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-next-perception").apply { isDaemon = true }
    }
    private val dbLock = Any()
    private val noticeLock = Any()
    private val recentNotices = ArrayDeque<String>(12)

    @Volatile
    private var lastNeuralPerceiveUptimeMs = 0L
    @Volatile
    private var currentFgPkg = ""
    @Volatile
    private var currentFgLabel = ""
    @Volatile
    private var currentFgSinceMs = 0L
    @Volatile
    private var lastScreenArchetype = "standby"
    @Volatile
    private var lastNeuralPkg = ""
    @Volatile
    private var lastNeuralAtMs = 0L
    @Volatile
    private var lastEventKey = ""
    @Volatile
    private var lastEventTimeMs = 0L

    private val dbHelper = object : SQLiteOpenHelper(app, DB_NAME, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, body BLOB NOT NULL)")
            db.execSQL("CREATE INDEX idx_events_at ON events(at)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    private val _livePerception = MutableStateFlow(SolPerceptionSnapshot())
    val livePerception: StateFlow<SolPerceptionSnapshot> = _livePerception.asStateFlow()

    private val _timelineRevision = MutableStateFlow(0L)
    val timelineRevision: StateFlow<Long> = _timelineRevision.asStateFlow()

    fun acceptsPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg == app.packageName) return false
        if (!settings.personalPerceptionAllApps.value) return false
        return !EXCLUDED_PACKAGES.contains(pkg)
    }

    private val neuralScanInFlight = AtomicBoolean(false)
    @Volatile
    private var cachedUnlocked: Boolean = true
    @Volatile
    private var cachedUnlockedAtUptimeMs: Long = 0L

    fun onAccessibilityEvent(
        event: AccessibilityEvent,
        rootProvider: () -> AccessibilityNodeInfo?,
    ) {
        val pkg = event.packageName?.toString() ?: return
        if (!acceptsPackage(pkg) || event.isPassword) return
        val uptimeMs = SystemClock.uptimeMillis()
        if (!isDeviceUnlockedFast(uptimeMs)) return

        val nowMs = System.currentTimeMillis()
        val kind = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window"
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "tap"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            else -> return
        }
        val safeClass = event.className?.toString().orEmpty()
            .takeIf { it.matches(SAFE_CLASS_REGEX) }
            .orEmpty()
        recordEventAsync(nowMs, pkg, kind, safeClass)

        // Run ALL Accessibility tree IPC & on-device NPU perception 100% off the Main Thread
        // so slow third-party apps (WeChat/WeCom/Chrome) can NEVER stall Choreographer or trigger ANR!
        val shouldPerceiveNpu = (
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                pkg != lastNeuralPkg ||
                nowMs - lastNeuralAtMs >= 12_000L
            ) && (uptimeMs - lastNeuralPerceiveUptimeMs >= NEURAL_THROTTLE_MS)
        if (shouldPerceiveNpu && neuralScanInFlight.compareAndSet(false, true)) {
            lastNeuralPerceiveUptimeMs = uptimeMs
            perceptionExecutor.execute {
                try {
                    if (!isDeviceUnlocked()) return@execute
                    val features = extractSafeFeatures(pkg, rootProvider) ?: return@execute
                    val archetype = runCatching {
                        perceiveScreenOnNpu(
                            pkg,
                            features.summary,
                            features.elementCount,
                            features.clickableCount,
                            features.editableCount,
                            features.elementCount < 6,
                        )
                    }.getOrNull()?.trim().orEmpty()
                    if (archetype.isNotEmpty()) {
                        lastScreenArchetype = archetype
                        lastNeuralPkg = pkg
                        lastNeuralAtMs = System.currentTimeMillis()
                        runCatching { refreshLivePerception() }
                    }
                } finally {
                    neuralScanInFlight.set(false)
                }
            }
        }
    }

    fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!settings.personalNotifications.value) return
        val pkg = sbn.packageName ?: return
        if (!acceptsPackage(pkg) || sbn.isOngoing || !isDeviceUnlocked()) return
        val notif = sbn.notification ?: return
        if (notif.visibility == Notification.VISIBILITY_SECRET) return

        val (extractedTitle, extractedBody) = SolNoticeListenerService.extractNotificationTitleAndText(notif)
        val rawTitle = extractedTitle.take(60)
        val rawBody = extractedBody.replace('\n', ' ').replace(Regex("\\s+"), " ").trim().take(90)
        val combined = listOf(rawTitle, rawBody).filter { it.isNotBlank() }.joinToString("：")
        if (SENSITIVE_REGEX.containsMatchIn(combined)) return

        val safeTitle = rawTitle.takeUnless { SENSITIVE_REGEX.containsMatchIn(it) }.orEmpty()
        val safeBody = rawBody.takeUnless { SENSITIVE_REGEX.containsMatchIn(it) || it == safeTitle }.orEmpty()
        val safeDetail = when {
            safeTitle.isNotBlank() && safeBody.isNotBlank() -> "$safeTitle：$safeBody"
            safeTitle.isNotBlank() -> safeTitle
            safeBody.isNotBlank() -> safeBody
            else -> ""
        }.take(115)
        val baseLabel = appLabelOf(pkg)
        val isClone = runCatching { sbn.user != null && sbn.user != android.os.Process.myUserHandle() }.getOrDefault(false)
        val label = if (isClone && !baseLabel.contains("分身")) "${baseLabel}分身" else baseLabel
        val displayEntry = if (safeDetail.isNotBlank()) "$label · $safeDetail" else "$label: 新通知"
        synchronized(noticeLock) {
            recentNotices.remove(displayEntry)
            if (recentNotices.size >= 10) recentNotices.removeLast()
            recentNotices.addFirst(displayEntry)
        }
        recordEventAsync(System.currentTimeMillis(), pkg, "notification", safeDetail)
        if (safeDetail.isNotBlank() && URGENT_NOTICE_REGEX.containsMatchIn(displayEntry)) {
            runCatching {
                (app as? ai.sol.next.SolNextApp)?.personalTwin?.onUrgentNotificationCaptured(label, safeDetail)
            }
        }
        perceptionExecutor.execute { runCatching { refreshLivePerception() } }
    }

    /** Non-blocking off-main-thread perception refresh for Activity lifecycle hooks. */
    fun refreshLivePerceptionAsync(extraFacts: List<String> = emptyList()) {
        perceptionExecutor.execute {
            runCatching { refreshLivePerception(extraFacts) }
        }
    }

    /** Refreshes live multi-sensor + NPU/SNN + encrypted SQLite timeline perception snapshot. */
    @Synchronized
    fun refreshLivePerception(extraFacts: List<String> = emptyList()): SolPerceptionSnapshot {
        val now = System.currentTimeMillis()
        updateForegroundTracking(now)

        val (batteryPct, isCharging) = readBatteryState()
        val networkType = readNetworkType()
        val ringerMode = readRingerMode()
        val timeSegment = currentTimeSegment()

        val zone = ZoneId.systemDefault()
        val todayStart = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()
        val todayRows = runCatching { queryEventsSince(todayStart, limit = 250) }.getOrDefault(emptyList())

        val recentAppLabels = LinkedHashSet<String>()
        if (currentFgLabel.isNotBlank()) recentAppLabels += currentFgLabel
        for (row in todayRows) {
            if (row.kind != "notification") {
                recentAppLabels += row.appLabel
                if (recentAppLabels.size >= 6) break
            }
        }

        val todayTopApps = todayRows
            .filter { it.kind != "notification" }
            .groupingBy { it.appLabel }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(5)
            .map { "${it.key}(${it.value})" }

        val mergedNotices = LinkedHashSet<String>()
        synchronized(noticeLock) {
            mergedNotices.addAll(recentNotices)
        }
        for (row in todayRows) {
            if (row.kind == "notification") {
                mergedNotices += if (row.detail.isNotBlank()) "${row.appLabel}: ${row.detail}" else "${row.appLabel}: 新通知"
                if (mergedNotices.size >= 8) break
            }
        }

        val dwellSec = if (currentFgSinceMs > 0L) ((now - currentFgSinceMs) / 1000L).coerceAtLeast(0L) else 0L
        val neural = runCatching { readNeuralReadout() }.getOrDefault(SolNeuralReadout())
        val archetype = lastScreenArchetype.takeIf {
            currentFgPkg.isNotBlank() && lastNeuralPkg == currentFgPkg && (now - lastNeuralAtMs) in 0L..20_000L
        } ?: if (currentFgPkg.isNotBlank()) "active_app" else "standby"

        val noticeList = mergedNotices.toList().take(6)
        val mergedFacts = if (extraFacts.isNotEmpty()) extraFacts else runCatching { readExtraFacts() }.getOrDefault(emptyList())
        val urgentNotice = noticeList.firstOrNull { URGENT_NOTICE_REGEX.containsMatchIn(it) }
        val autoJudgment = when {
            batteryPct in 1..20 && !isCharging -> "🤖 自主判断[紧急]: 电量仅剩 ${batteryPct}%，在后台帮我打开设置检查省电模式"
            urgentNotice != null -> "🤖 自主判断[待办]: 发现重要提醒（${urgentNotice.take(26)}），立即整理要点"
            noticeList.isNotEmpty() -> "🤖 自主判断[分析]: 捕捉到 ${noticeList.size} 条新通知，帮你挑出重点并自动记忆"
            todayTopApps.isNotEmpty() -> "🤖 自主判断[记忆]: 今日高频使用 ${todayTopApps.first()}，点击查看助理分析与建议"
            mergedFacts.isNotEmpty() -> "🤖 自主判断[守护]: 全应用感知在线，结合已学习记忆给我当前贴心建议"
            else -> "感知我现在的手机状态和近期通知"
        }
        autoLearnFromPerception(timeSegment, todayTopApps, urgentNotice)

        val snapshot = SolPerceptionSnapshot(
            foregroundPkg = currentFgPkg,
            foregroundLabel = currentFgLabel,
            dwellSec = dwellSec,
            screenArchetype = archetype,
            brainLobe = neural.activeLobe,
            vitalityPct = neural.vitalityPct.coerceIn(0, 100),
            focusPct = neural.focusPct.coerceIn(0, 100),
            cautionPct = neural.cautionPct.coerceIn(0, 100),
            batteryPct = batteryPct,
            isCharging = isCharging,
            networkType = networkType,
            ringerMode = ringerMode,
            timeSegment = timeSegment,
            recentApps = recentAppLabels.toList().take(6),
            recentNotifications = noticeList,
            todayEventCount = todayRows.size,
            todayTopApps = todayTopApps,
            suggestedPrompt = autoJudgment,
            updatedAtMs = now,
        )
        _livePerception.value = snapshot
        return snapshot
    }

    private val autoLearnedKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Sol Next 2.1 自主记忆学习：将高频应用习惯与重要安全提醒自动沉淀至端侧加密记忆库（自动去重、严防隐私泄露）。 */
    private fun autoLearnFromPerception(
        timeSegment: String,
        todayTopApps: List<String>,
        urgentNotice: String?,
    ) {
        if (!settings.personalHabits.value) return
        val twin = runCatching { (app as? ai.sol.next.SolNextApp)?.personalTwin }.getOrNull() ?: return
        val top = todayTopApps.firstOrNull()
        if (top != null) {
            val m = Regex("^(.+)\\((\\d+)\\)$").matchEntire(top)
            val appName = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val cnt = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            if (appName.isNotBlank() && cnt >= 4 && !appName.equals("Settings", true) && !appName.equals("设置", true)) {
                val k = "habit|$timeSegment|$appName"
                if (autoLearnedKeys.add(k)) {
                    runCatching { twin.addFact("自主记忆：${timeSegment}高频使用「$appName」（已感知 ${cnt} 次）", "偏好") }
                }
            }
        }
        if (urgentNotice != null && !SENSITIVE_REGEX.containsMatchIn(urgentNotice)) {
            val k = "notice|${urgentNotice.take(36)}"
            if (autoLearnedKeys.add(k)) {
                runCatching { twin.addFact("自主记忆：重要日程/提醒「${urgentNotice.take(64)}」", "待办") }
            }
        }
    }

    fun recentEvents(hours: Int = 24, limit: Int = 80): List<SolTimelineEvent> {
        val since = System.currentTimeMillis() - hours.coerceIn(1, 720) * 3_600_000L
        return runCatching { queryEventsSince(since, limit.coerceIn(1, 300)) }.getOrDefault(emptyList())
    }

    fun summarizeTimeline(hours: Int = 24): String {
        val rows = recentEvents(hours = hours, limit = 150)
        if (rows.isEmpty()) return "最近 ${hours} 小时暂无手机行为感知记录。"
        val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
        val appCounts = rows.filter { it.kind != "notification" }
            .groupingBy { it.appLabel }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(6)
            .joinToString("、") { "${it.key}(${it.value}次)" }
        val notices = rows.filter { it.kind == "notification" }.take(6)
        return buildString {
            appendLine("近 ${hours} 小时共记录 ${rows.size} 条加密感知事件。")
            if (appCounts.isNotBlank()) appendLine("高频应用：$appCounts")
            if (notices.isNotEmpty()) {
                appendLine("近期通知：")
                notices.forEach { n ->
                    appendLine("- ${fmt.format(Date(n.timestampMs))} ${n.appLabel}: ${n.detail.ifBlank { "新通知" }}")
                }
            }
            appendLine("最近轨迹：")
            rows.take(12).forEach { r ->
                val detail = if (r.detail.isNotBlank()) " · ${r.detail}" else ""
                appendLine("- ${fmt.format(Date(r.timestampMs))} ${r.appLabel} [${r.kind}]$detail")
            }
        }.trim()
    }

    fun clearTimeline() {
        synchronized(noticeLock) { recentNotices.clear() }
        synchronized(dbLock) {
            runCatching { dbHelper.writableDatabase.delete("events", null, null) }
        }
        _timelineRevision.value += 1
        refreshLivePerception()
    }

    private fun recordEventAsync(atMs: Long, pkg: String, kind: String, detail: String) {
        val dedupKey = "$pkg|$kind|$detail"
        if (dedupKey == lastEventKey && (atMs - lastEventTimeMs) in 0L..1_500L) return
        lastEventKey = dedupKey
        lastEventTimeMs = atMs
        writer.execute {
            synchronized(dbLock) {
                runCatching {
                    val db = dbHelper.writableDatabase
                    val payload = JSONArray().put(pkg).put(kind).put(detail).toString().toByteArray(Charsets.UTF_8)
                    val enc = cipher.encrypt(payload)
                    val cv = ContentValues().apply {
                        put("at", atMs)
                        put("body", enc)
                    }
                    db.insert("events", null, cv)
                    val cutoff = atMs - RETENTION_DAYS * 86_400_000L
                    db.delete("events", "at < ?", arrayOf(cutoff.toString()))
                    _timelineRevision.value += 1
                }
            }
        }
    }

    private fun queryEventsSince(sinceMs: Long, limit: Int): List<SolTimelineEvent> = synchronized(dbLock) {
        val out = ArrayList<SolTimelineEvent>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT at, body FROM events WHERE at >= ? ORDER BY at DESC, id DESC LIMIT ?",
            arrayOf(sinceMs.toString(), limit.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val at = cursor.getLong(0)
                val blob = cursor.getBlob(1)
                runCatching {
                    val arr = JSONArray(cipher.decrypt(blob).toString(Charsets.UTF_8))
                    val pkg = arr.optString(0)
                    val kind = arr.optString(1)
                    val detail = arr.optString(2)
                    if (pkg.isNotBlank()) {
                        out += SolTimelineEvent(
                            timestampMs = at,
                            packageName = pkg,
                            appLabel = appLabelOf(pkg),
                            kind = kind,
                            detail = detail,
                        )
                    }
                }
            }
        }
        out
    }

    private fun updateForegroundTracking(nowMs: Long) {
        val observed = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
            ?.takeIf { acceptsPackage(it) }
            .orEmpty()
        if (observed != currentFgPkg) {
            currentFgPkg = observed
            currentFgSinceMs = if (observed.isBlank()) 0L else nowMs
            currentFgLabel = if (observed.isBlank()) "" else appLabelOf(observed)
        }
    }

    private data class SafeScreenFeatures(
        val summary: String,
        val elementCount: Int,
        val clickableCount: Int,
        val editableCount: Int,
    )

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }

    private fun extractSafeFeatures(
        pkg: String,
        rootProvider: () -> AccessibilityNodeInfo?,
    ): SafeScreenFeatures? {
        val root = runCatching { rootProvider() }.getOrNull() ?: return null
        if (root.packageName?.toString() != pkg) {
            safeRecycle(root)
            return null
        }
        val labels = ArrayList<String>(16)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var clickable = 0
        var editable = 0
        try {
            while (queue.isNotEmpty() && visited < 48) {
                val n = queue.removeFirst()
                try {
                    if (!n.isVisibleToUser || n.packageName?.toString() != pkg) continue
                    if (n.isPassword) return null
                    visited++
                    if (n.isClickable) clickable++
                    if (n.isEditable) {
                        editable++
                    } else if (labels.size < 16) {
                        val txt = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
                        if (txt.isNotEmpty() && !SENSITIVE_REGEX.containsMatchIn(txt)) {
                            labels += txt.take(24)
                        }
                    }
                    val limit = minOf(n.childCount, 48 - visited - queue.size).coerceAtLeast(0)
                    for (i in 0 until limit) n.getChild(i)?.let(queue::addLast)
                } finally {
                    safeRecycle(n)
                }
            }
            return SafeScreenFeatures(
                summary = labels.joinToString(" | ").take(240),
                elementCount = visited,
                clickableCount = clickable,
                editableCount = editable,
            )
        } finally {
            while (queue.isNotEmpty()) {
                safeRecycle(queue.removeFirst())
            }
        }
    }

    private fun isDeviceUnlockedFast(uptimeMs: Long): Boolean {
        val prevAt = cachedUnlockedAtUptimeMs
        if (prevAt > 0L && (uptimeMs - prevAt) in 0L..2_000L) {
            return cachedUnlocked
        }
        val unlocked = isDeviceUnlocked()
        cachedUnlocked = unlocked
        cachedUnlockedAtUptimeMs = uptimeMs
        return unlocked
    }

    private fun isDeviceUnlocked(): Boolean = runCatching {
        val um = app.getSystemService(UserManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        (um == null || um.isUserUnlocked) && (km == null || !km.isKeyguardLocked)
    }.getOrDefault(true)

    private fun readBatteryState(): Pair<Int, Boolean> {
        val sticky = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val bm = runCatching { app.getSystemService(BatteryManager::class.java) }.getOrNull()
        val propPct = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 }.getOrDefault(-1)
        val pct = when {
            level >= 0 && scale > 0 -> ((level * 100) / scale).coerceIn(0, 100)
            propPct in 0..100 -> propPct
            else -> -1
        }
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            runCatching { bm?.isCharging == true }.getOrDefault(false)
        return pct to charging
    }

    private fun readNetworkType(): String {
        val detected = runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
            val active = cm.activeNetwork ?: return@runCatching "离线"
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching "离线"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "5G/移动网络"
                else -> "在线"
            }
        }.getOrNull()
        return detected ?: SolConnectivityMesh.transport.value.ifBlank { "未知" }
    }

    private fun readRingerMode(): String = runCatching {
        when (app.getSystemService(AudioManager::class.java)?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "静音"
            AudioManager.RINGER_MODE_VIBRATE -> "震动"
            AudioManager.RINGER_MODE_NORMAL -> "响铃"
            else -> "正常"
        }
    }.getOrDefault("正常")

    private fun currentTimeSegment(): String = when (LocalTime.now().hour) {
        in 0..5 -> "凌晨"
        in 6..8 -> "清晨"
        in 9..11 -> "上午"
        in 12..13 -> "中午"
        in 14..17 -> "下午"
        in 18..19 -> "傍晚"
        else -> "晚间"
    }

    private fun appLabelOf(pkg: String): String = runCatching {
        val pm = app.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    companion object {
        private const val DB_NAME = "sol-next-timeline.db"
        private const val NEURAL_THROTTLE_MS = 4_000L
        private const val RETENTION_DAYS = 30L
        private val SAFE_CLASS_REGEX = Regex("[a-zA-Z0-9_.$]{1,200}")
        private val SENSITIVE_REGEX = Regex(
            "验证码|口令|密码|密钥|token|secret|verification|passcode|password|otp|\\b\\d{4,8}\\b",
            RegexOption.IGNORE_CASE,
        )
        private val URGENT_NOTICE_REGEX = Regex(
            "会议|周会|提醒|截止|紧急|重要|快递|外卖|取件|登机|航班|列车|高铁|预约|挂号|日程|meeting|urgent|deadline|flight|delivery|reminder",
            RegexOption.IGNORE_CASE,
        )
        private val EXCLUDED_PACKAGES = setOf(
            "com.android.systemui",
            "com.google.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
        )
    }
}
