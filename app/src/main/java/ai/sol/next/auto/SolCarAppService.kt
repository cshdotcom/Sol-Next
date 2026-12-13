/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Android Auto Car App Projection)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auto

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.map.MapTravelMode
import ai.sol.next.map.SolOpenMapEngine
import ai.sol.next.os.SolAudioDeviceDetector
import ai.sol.next.voice.SolLiveVoiceEngine
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.HostException
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Official Android Auto / Android Automotive OS Car App Service (`androidx.car.app:app:1.7.0`).
 *
 * Strictly adheres to Car API Level 1+ templates (`ListTemplate`, `PaneTemplate`, `MessageTemplate`)
 * and driver-distraction rules (<= 6 items per list, <= 4 rows & <= 2 actions per pane, at most 1
 * custom colored action per pane, non-clickable pane rows, and <= 2 lines per row) so it works
 * seamlessly across USB Android Auto, Wireless dongles, OEM head units, and Desktop Head Unit (DHU).
 */
class SolCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator {
        return if (BuildConfig.DEBUG) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session = SolCarSession()
}

/**
 * Active Android Auto projection session for Sol Next.
 * Handles initial launch as well as incoming `CarContext.ACTION_NAVIGATE` intents from the head unit.
 */
class SolCarSession : Session() {

    override fun onCreateScreen(intent: Intent): Screen {
        if (intent.action == CarContext.ACTION_NAVIGATE) {
            val query = extractGeoQuery(intent.data)
            if (query.isNotBlank()) {
                val screenManager = carContext.getCarService(androidx.car.app.ScreenManager::class.java)
                screenManager.push(SolCarHomeScreen(carContext))
                return SolCarNavScreen(carContext, autoSearchQuery = query)
            }
        }
        return SolCarHomeScreen(carContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == CarContext.ACTION_NAVIGATE) {
            val query = extractGeoQuery(intent.data)
            if (query.isNotBlank()) {
                carContext.getCarService(androidx.car.app.ScreenManager::class.java)
                    .push(SolCarNavScreen(carContext, autoSearchQuery = query))
            }
        }
    }

    private fun extractGeoQuery(uri: Uri?): String {
        if (uri == null) return ""
        if (uri.isHierarchical) {
            val q = runCatching { uri.getQueryParameter("q")?.trim().orEmpty() }.getOrDefault("")
            if (q.isNotBlank()) return q
        }
        // Opaque `geo:` URIs (e.g. `geo:0,0?q=parking&z=15`) throw UnsupportedOperationException on
        // `uri.getQueryParameter(...)`; parse the scheme-specific part safely and URL-decode `q=`.
        val rawSsp = (uri.encodedSchemeSpecificPart ?: uri.schemeSpecificPart)?.trim().orEmpty()
        if (rawSsp.isEmpty()) return ""
        val queryPart = rawSsp.substringAfter('?', "").substringBefore('#')
        if (queryPart.isNotEmpty()) {
            for (pair in queryPart.split('&')) {
                val eqIdx = pair.indexOf('=')
                if (eqIdx <= 0) continue
                val key = pair.substring(0, eqIdx).trim()
                if (key.equals("q", ignoreCase = true)) {
                    val rawVal = pair.substring(eqIdx + 1)
                    val decoded = runCatching {
                        java.net.URLDecoder.decode(rawVal, Charsets.UTF_8.name())
                    }.getOrElse {
                        runCatching { Uri.decode(rawVal) }.getOrDefault(rawVal)
                    }.trim()
                    if (decoded.isNotBlank()) return decoded
                }
            }
        }
        val coordsOnly = rawSsp.substringBefore('?').substringBefore('#').trim()
        val parts = coordsOnly.split(',')
        if (parts.size >= 2) {
            val lat = parts[0].trim().toDoubleOrNull()
            val lon = parts[1].trim().toDoubleOrNull()
            if (lat != null && lon != null && (lat != 0.0 || lon != 0.0)) {
                return "$lat,$lon"
            }
        }
        return ""
    }
}

/**
 * Lifecycle-aware base screen that manages coroutine observation safely across `onStart`/`onStop`/`onDestroy`
 * and throttles `invalidate()` calls to respect Android Auto host refresh budgets.
 */
abstract class SolCarObservedScreen(carContext: CarContext) :
    Screen(carContext),
    DefaultLifecycleObserver {

    protected val app: SolNextApp? = carContext.applicationContext as? SolNextApp
    protected val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var observeJob: Job? = null
    private var pendingInvalidateJob: Job? = null
    private var lastInvalidateAtMs: Long = 0L
    private val briefingRequestSeq = AtomicLong(0L)

    protected fun carActionIcon(@DrawableRes resId: Int): CarIcon {
        return CarIcon.Builder(IconCompat.createWithResource(carContext, resId))
            .setTint(CarColor.DEFAULT)
            .build()
    }

    init {
        lifecycle.addObserver(this)
    }

    protected abstract fun startObserving(): Job?

    override fun onStart(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = startObserving()
        requestInvalidate()
    }

    override fun onStop(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = null
        pendingInvalidateJob?.cancel()
        pendingInvalidateJob = null
    }

    override fun onDestroy(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = null
        pendingInvalidateJob?.cancel()
        pendingInvalidateJob = null
        screenScope.cancel()
    }

    protected fun requestInvalidate() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastInvalidateAtMs
        if (elapsed >= INVALIDATE_THROTTLE_MS) {
            lastInvalidateAtMs = now
            pendingInvalidateJob?.cancel()
            pendingInvalidateJob = null
            runCatching { invalidate() }
        } else if (pendingInvalidateJob == null) {
            val waitMs = (INVALIDATE_THROTTLE_MS - elapsed).coerceAtLeast(30L)
            pendingInvalidateJob = screenScope.launch {
                delay(waitMs)
                pendingInvalidateJob = null
                lastInvalidateAtMs = SystemClock.elapsedRealtime()
                runCatching { invalidate() }
            }
        }
    }

    protected fun showCarToast(message: String, long: Boolean = false) {
        runCatching {
            CarToast.makeText(
                carContext,
                message,
                if (long) CarToast.LENGTH_LONG else CarToast.LENGTH_SHORT,
            ).show()
        }
    }

    protected fun speakAloud(text: String) {
        val solApp = app ?: return
        val clean = text.trim()
        if (clean.isEmpty()) return
        runCatching { solApp.voiceSpeaker.speak(clean, force = true) }
    }

    protected fun startCarVoiceAndOpenScreen(openVoiceScreen: Boolean = true) {
        val solApp = app
        if (solApp == null) {
            showCarToast("Sol Next 尚未就绪")
            return
        }
        if (!solApp.liveVoice.hasRecordAudioPermission()) {
            showCarToast("请先在手机端授予麦克风权限（可使用车载快捷指令）", long = true)
            speakAloud("请先在手机端开启麦克风权限，你也可以直接点击车载快捷指令。")
        } else if (!solApp.liveVoice.state.value.active) {
            solApp.voiceSpeaker.stop()
            solApp.openMedia.pauseAudioIfPlaying()
            solApp.liveVoice.start(continuous = true)
        }
        if (openVoiceScreen) {
            screenManager.push(SolCarVoiceScreen(carContext))
        }
    }

    protected fun launchCarMapNavigation(lat: Double, lon: Double, label: String): Boolean {
        val encodedLabel = Uri.encode(label.ifBlank { "目的地" })
        val geoUri = Uri.parse("geo:$lat,$lon?q=$lat,$lon($encodedLabel)")
        val intent = Intent(CarContext.ACTION_NAVIGATE, geoUri)
        return try {
            carContext.startCarApp(intent)
            true
        } catch (_: HostException) {
            showCarToast("车机暂不支持外部地图跳转，已为你切换语音播报导航", long = true)
            false
        } catch (_: Throwable) {
            showCarToast("无法唤起车机地图，请使用内置开源语音导航")
            false
        }
    }

    protected fun launchCarDialer(number: String, displayName: String = ""): Boolean {
        val uri = if (number.isBlank()) Uri.parse("tel:") else Uri.parse("tel:${Uri.encode(number)}")
        val intent = Intent(Intent.ACTION_DIAL, uri)
        return try {
            carContext.startCarApp(intent)
            if (displayName.isNotBlank()) {
                showCarToast("已打开拨号：$displayName")
            }
            true
        } catch (_: HostException) {
            showCarToast("当前车机不支持拉起拨号盘，请使用方向盘语音拨号", long = true)
            false
        } catch (_: Throwable) {
            showCarToast("无法拉起车载拨号盘")
            false
        }
    }

    protected fun triggerSpokenDailyBriefing() {
        val solApp = app ?: return
        val reqId = briefingRequestSeq.incrementAndGet()
        val replyBuilder = StringBuilder()
        solApp.openMedia.pauseAudioIfPlaying()
        showCarToast("正在生成并播报今日简报…")
        SolCarReplyCache.update(query = "今日简报", reply = "正在生成并播报今日简报…")
        solApp.session.converse(
            text = DAILY_BRIEF_PROMPT,
            speakReply = true,
            voiceMode = true,
            onToken = onToken@{ chunk ->
                if (reqId != briefingRequestSeq.get()) return@onToken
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
            onFinished = onFinished@{ reply, error ->
                if (reqId != briefingRequestSeq.get()) return@onFinished
                val accumulated = synchronized(replyBuilder) {
                    replyBuilder.toString().replace('\n', ' ').trim()
                }
                if (!error.isNullOrBlank()) {
                    val snap = solApp.personalPerception.livePerception.value
                    val batText = if (snap.batteryPct in 0..100) "手机电量百分之${snap.batteryPct}" else "手机状态正常"
                    val fallback = "当前网络暂不可用。离线简报：$batText，祝你一路顺风，安全驾驶。"
                    SolCarReplyCache.update(query = "今日简报", reply = fallback)
                    speakAloud(fallback)
                } else {
                    val finalReply = reply.replace('\n', ' ').trim().ifBlank { accumulated }
                    if (finalReply.isNotBlank()) {
                        SolCarReplyCache.update(query = "今日简报", reply = finalReply)
                    }
                }
            },
        )
    }

    protected fun resolveConfiguredSavedAddress(isHome: Boolean): String? {
        val solApp = app ?: return null
        val prefKey = if (isHome) PREF_KEY_HOME_ADDRESS else PREF_KEY_WORK_ADDRESS
        val fromPref = runCatching {
            solApp.getSharedPreferences(PREFS_CAR_PLACES, Context.MODE_PRIVATE)
                .getString(prefKey, null)
                ?.trim()
        }.getOrNull()
        if (!fromPref.isNullOrBlank() && !isBarePlaceAlias(fromPref)) {
            return fromPref
        }

        val regex = if (isHome) HOME_ADDRESS_FACT_REGEX else WORK_ADDRESS_FACT_REGEX
        val facts = runCatching { solApp.personalTwin.factStrings() }.getOrDefault(emptyList())
        for (factText in facts) {
            val match = regex.find(factText) ?: continue
            val candidate = match.groupValues.getOrNull(1)
                ?.trim()
                ?.trimEnd('。', '，', ',', ';', '；', '!', '！')
                ?.trim()
                .orEmpty()
            if (candidate.length >= 2 && !isBarePlaceAlias(candidate)) {
                return candidate
            }
        }
        return null
    }

    protected fun isBarePlaceAlias(query: String): Boolean {
        val q = query.trim().lowercase()
        return q in setOf("家", "我家", "回家", "家里", "公司", "我公司", "去公司", "单位", "上班", "home", "work", "office")
    }

    companion object {
        private const val INVALIDATE_THROTTLE_MS = 280L
        private const val PREFS_CAR_PLACES = "sol_car_places"
        private const val PREF_KEY_HOME_ADDRESS = "home_address"
        private const val PREF_KEY_WORK_ADDRESS = "work_address"
        private val HOME_ADDRESS_FACT_REGEX = Regex(
            """(?:家庭地址|家的地址|家庭住址|我家在|我住在|家住|住址|home\s*address)\s*[:：是位于在]?\s*(.{2,64})""",
            RegexOption.IGNORE_CASE,
        )
        private val WORK_ADDRESS_FACT_REGEX = Regex(
            """(?:公司地址|工作地址|单位地址|办公地址|我公司在|公司位于|工作地点|上班地点|work\s*address|office\s*address)\s*[:：是位于在]?\s*(.{2,64})""",
            RegexOption.IGNORE_CASE,
        )
        const val DAILY_BRIEF_PROMPT =
            "简短播报当前时间、今日安排与一条实用建议（60字内，适合开车听）"
    }
}

/**
 * Primary Android Auto Dashboard Screen (`ListTemplate`, strictly 6 items for full driving safety).
 *
 * Exposes live voice duplex, open-source car radio/music, OSRM open navigation voice readout,
 * hands-free car dialer, privacy-safe notification voice readout, and daily schedule/goals briefing.
 */
class SolCarHomeScreen(carContext: CarContext) : SolCarObservedScreen(carContext) {

    override fun startObserving(): Job? {
        val solApp = app ?: return null
        return screenScope.launch {
            launch {
                solApp.liveVoice.state
                    .map { Triple(it.phase, it.active, it.liveAiText.take(40)) }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.openMedia.state
                    .map { st ->
                        Triple(
                            st.currentAudio?.id.orEmpty() to st.currentAudio?.title.orEmpty(),
                            st.isAudioPlaying,
                            st.audioLibrary.size,
                        )
                    }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.openMap.state
                    .map { st ->
                        Triple(
                            st.activeRoute?.destination?.name.orEmpty(),
                            st.navigating,
                            st.activeStepIndex,
                        )
                    }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.calls.state
                    .map { it.phase to it.activeNumber.orEmpty() }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.settings.notificationVoiceReadout
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.notificationReader.lastSpoken
                    .map { it.take(32) }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.routineStore.routines
                    .map { list -> list.count { it.enabled } }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.superHub.goals
                    .map { list -> list.count { !it.completed } }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.personalPerception.livePerception
                    .map { it.batteryPct }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.session.liveTurn
                    .map { it?.streamedReply?.take(48).orEmpty() to (it?.active == true) }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                SolCarReplyCache.latest
                    .map { it.updatedAtMs }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val solApp = app
            ?: return MessageTemplate.Builder("Sol Next 车载核心服务正在初始化，请稍候轻点重试。")
                .setTitle(ai.sol.next.i18n.SolLabels.show("Sol Next · 车载 AI 语音助手"))
                .setHeaderAction(Action.APP_ICON)
                .addAction(
                    Action.Builder()
                        .setTitle(ai.sol.next.i18n.SolLabels.show("重新连接"))
                        .setBackgroundColor(CarColor.PRIMARY)
                        .setOnClickListener { requestInvalidate() }
                        .build(),
                )
                .build()

        val voice = solApp.liveVoice.state.value
        val media = solApp.openMedia.state.value
        val map = solApp.openMap.state.value
        val notifOn = solApp.settings.notificationVoiceReadout.value
        val enabledRoutines = solApp.routineStore.routines.value.count { it.enabled }
        val activeGoals = solApp.superHub.goals.value.count { !it.completed }
        val perception = solApp.personalPerception.livePerception.value

        // Item 1: Real-time Voice Duplex + latest AI reply preview
        val voiceStatusLine = when {
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> "正在聆听 · 直接开口说话"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "Sol 正在播报回复 · 随时可打断"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING -> "正在理解并执行你的指令…"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING -> "正在启动实时语音引擎…"
            voice.phase == SolLiveVoiceEngine.VoicePhase.ERROR -> voice.statusPrompt.ifBlank { "语音异常 · 轻点重试" }
            else -> "待命 · 轻点直接开口"
        }
        val latestReply = SolCarReplyCache.resolveReply(
            voice = voice,
            liveTurnReply = solApp.session.liveTurn.value?.streamedReply,
        )
        val voicePreviewLine = if (latestReply.isNotBlank()) {
            "最近回复：${latestReply.take(36)}"
        } else {
            "免提连续对话 · 语音控车 / 问路 / 查日程"
        }

        // Item 2: Open-source Car Music & Radio
        val currentTrack = media.currentAudio
        val mediaLine1 = when {
            currentTrack != null && media.isAudioPlaying -> "正在播放：${currentTrack.title.take(28)}"
            currentTrack != null -> "已暂停：${currentTrack.title.take(28)}"
            else -> "点击播放开源电台（曲库 ${media.audioLibrary.size} 首）"
        }
        val mediaLine2 = when {
            currentTrack != null -> "${currentTrack.artistOrSource} · 轻点切换播放/暂停"
            else -> "支持方向盘切歌与车机媒体栏无缝联动"
        }

        // Item 3: Open-source Navigation Voice Readout
        val route = map.activeRoute
        val navLine1 = if (route != null) {
            val dist = SolOpenMapEngine.formatDistanceZh(route.distanceMeters)
            val dur = SolOpenMapEngine.formatDurationZh(route.durationSeconds)
            "前往 ${route.destination.name.take(16)} · $dist ($dur)"
        } else {
            "用语音说目的地，开源地图为你播报路线"
        }
        val navStep = route?.steps?.getOrNull(map.activeStepIndex)?.instructionZh.orEmpty()
        val navLine2 = if (navStep.isNotBlank()) {
            "当前指引：${navStep.take(32)}"
        } else {
            "支持加油站/充电站/停车场一键路线与转交车机地图"
        }

        // Item 4: Quick Car Dialer
        val callState = solApp.calls.state.value
        val dialLine1 = if (!callState.activeNumber.isNullOrBlank()) {
            "当前通话：${callState.activeContactName ?: callState.activeNumber}"
        } else {
            "常用联系人一键拨号 · 支持车机原生通话"
        }

        // Item 5: Driving Notification Voice Readout
        val hasNotifPerm = NotificationManagerCompat.getEnabledListenerPackages(carContext)
            .contains(carContext.packageName)
        val notifEffective = notifOn && hasNotifPerm
        val notifLine1 = when {
            notifEffective -> "已开启（自动隐藏验证码 · 通话自动静音）"
            notifOn -> "需在手机端授予「通知使用权」后生效"
            else -> "已关闭 · 轻点开启开车免看手机朗读"
        }
        val lastNotice = solApp.notificationReader.lastSpoken.value.trim()
        val notifLine2 = if (lastNotice.isNotBlank()) {
            "最近播报：${lastNotice.take(30)}"
        } else {
            "来消息自动压低音乐音量并清晰播报"
        }

        // Item 6: Daily Briefing, Schedules & Smart Goals
        val batStr = if (perception.batteryPct in 0..100) "电量 ${perception.batteryPct}%" else "状态良好"
        val briefLine1 = "日程 $enabledRoutines 项 · 目标 $activeGoals 项 · $batStr"
        val briefLine2 = "轻点播报今日简报、待办进度与安全提醒"

        val itemList = ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 随时语音对话 / 语音办事"))
                    .addText(voiceStatusLine)
                    .addText(voicePreviewLine)
                    .setBrowsable(true)
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎵 开源车载音乐与电台"))
                    .addText(mediaLine1)
                    .addText(mediaLine2)
                    .setOnClickListener {
                        solApp.openMedia.togglePlayPause()
                        val st = solApp.openMedia.state.value
                        val toastText = if (st.isAudioPlaying || st.statusMessage.contains("正在缓冲")) {
                            "正在播放：${st.currentAudio?.title ?: "开源电台"}"
                        } else {
                            st.statusMessage.ifBlank { "已切换播放状态" }
                        }
                        showCarToast(toastText)
                        requestInvalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🗺️ 开源导航语音播报"))
                    .addText(navLine1)
                    .addText(navLine2)
                    .setBrowsable(true)
                    .setOnClickListener {
                        if (route != null && navStep.isNotBlank()) {
                            speakAloud(navStep)
                        }
                        screenManager.push(SolCarNavScreen(carContext))
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("📞 快捷车载拨号"))
                    .addText(dialLine1)
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(SolCarDialScreen(carContext)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🔔 开车通知语音朗读"))
                    .addText(notifLine1)
                    .addText(notifLine2)
                    .setOnClickListener {
                        val granted = NotificationManagerCompat.getEnabledListenerPackages(carContext)
                            .contains(carContext.packageName)
                        val currentlyEffective = solApp.settings.notificationVoiceReadout.value && granted
                        val next = !currentlyEffective
                        if (next && !granted) {
                            showCarToast("请先在手机系统「通知使用权」中为 Sol Next 授权", long = true)
                            speakAloud("请先在手机系统设置中开启通知使用权，再使用开车通知语音朗读。")
                        } else {
                            solApp.settings.setNotificationVoiceReadout(next)
                            if (next) {
                                showCarToast("已开启开车通知语音朗读（自动隐藏验证码）")
                                speakAloud("已开启开车通知语音朗读，验证码将自动隐藏。")
                            } else {
                                solApp.notificationReader.stop()
                                showCarToast("已关闭通知语音朗读")
                            }
                        }
                        requestInvalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("📋 日程简报与智能目标"))
                    .addText(briefLine1)
                    .addText(briefLine2)
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(SolCarBriefScreen(carContext)) }
                    .build(),
            )
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 语音对话"))
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setIcon(carActionIcon(android.R.drawable.ic_lock_silent_mode_off))
                    .setOnClickListener { triggerSpokenDailyBriefing() }
                    .build(),
            )
            .build()

        return ListTemplate.Builder()
            .setTitle(ai.sol.next.i18n.SolLabels.show("Sol Next · 车载 AI 语音助手"))
            .setHeaderAction(Action.APP_ICON)
            .setActionStrip(actionStrip)
            .setSingleList(itemList)
            .build()
    }
}

/**
 * Live Hands-Free Car Voice Screen (`PaneTemplate`).
 *
 * Displays live user speech transcript and Sol AI reply in distraction-safe rows with 2 large
 * primary actions (`继续说 / 打断` and `停止对话 / 重播`) plus a top-right `快捷指令` preset menu.
 */
class SolCarVoiceScreen(carContext: CarContext) : SolCarObservedScreen(carContext) {

    @Volatile private var lastPresetQuery: String = ""
    @Volatile private var lastPresetReply: String = ""
    @Volatile private var presetBusy: Boolean = false
    private val presetRequestSeq = AtomicLong(0L)

    override fun startObserving(): Job? {
        val solApp = app ?: return null
        return screenScope.launch {
            launch {
                solApp.liveVoice.state
                    .map { st ->
                        listOf(
                            st.phase.name,
                            st.active.toString(),
                            st.partialUserText.take(64),
                            st.lastUserText.take(64),
                            st.liveAiText.take(120),
                            st.statusPrompt.take(40),
                            st.errorMessage.orEmpty().take(48),
                        )
                    }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.voiceSpeaker.speaking
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.session.liveTurn
                    .map { it?.streamedReply?.take(120).orEmpty() to (it?.active == true) }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                SolCarReplyCache.latest
                    .map { it.updatedAtMs }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        val solApp = app
        if (solApp != null && solApp.liveVoice.state.value.active) {
            runCatching { solApp.liveVoice.stop() }
        }
        super.onDestroy(owner)
    }

    fun runPresetVoiceCommand(label: String, prompt: String) {
        val solApp = app ?: return
        val reqId = presetRequestSeq.incrementAndGet()
        val replyBuilder = StringBuilder()
        lastPresetQuery = label
        lastPresetReply = "正在思考并准备语音播报…"
        presetBusy = true
        SolCarReplyCache.update(query = label, reply = lastPresetReply)
        solApp.openMedia.pauseAudioIfPlaying()
        if (solApp.liveVoice.state.value.active) {
            solApp.liveVoice.stop()
        }
        requestInvalidate()
        solApp.session.converse(
            text = prompt,
            speakReply = true,
            voiceMode = true,
            onToken = onToken@{ chunk ->
                if (reqId != presetRequestSeq.get()) return@onToken
                if (chunk.isNotEmpty()) {
                    val accumulated = synchronized(replyBuilder) {
                        replyBuilder.append(chunk)
                        replyBuilder.toString().replace('\n', ' ').trim()
                    }
                    if (accumulated.isNotBlank()) {
                        lastPresetReply = accumulated
                        SolCarReplyCache.update(query = label, reply = accumulated)
                        requestInvalidate()
                    }
                }
            },
            onFinished = onFinished@{ reply, error ->
                if (reqId != presetRequestSeq.get()) return@onFinished
                presetBusy = false
                val accumulated = synchronized(replyBuilder) {
                    replyBuilder.toString().replace('\n', ' ').trim()
                }
                val finalMsg = when {
                    reply.isNotBlank() -> reply.replace('\n', ' ').trim()
                    accumulated.isNotBlank() -> accumulated
                    !error.isNullOrBlank() -> "执行遇到问题：${error.take(64)}"
                    else -> "已完成指令"
                }
                lastPresetReply = finalMsg
                SolCarReplyCache.update(query = label, reply = finalMsg)
                requestInvalidate()
            },
        )
    }

    override fun onGetTemplate(): Template {
        val solApp = app
            ?: return MessageTemplate.Builder("语音服务未就绪，请返回主屏重试。")
                .setTitle(ai.sol.next.i18n.SolLabels.show("Sol 实时车载语音"))
                .setHeaderAction(Action.BACK)
                .build()

        val voice = solApp.liveVoice.state.value
        val speakerSpeaking = solApp.voiceSpeaker.speaking.value
        val liveTurn = solApp.session.liveTurn.value
        val hasMicPerm = solApp.liveVoice.hasRecordAudioPermission()

        val phaseLine = when {
            presetBusy -> "正在执行车载快捷指令…"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.LISTENING ->
                "正在聆听 · 直接说话（${voice.recordingSeconds}s）"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING ->
                "Sol 正在播报 · 轻点下方可随时打断"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING ->
                "正在思考与执行任务…"
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING ->
                "正在连接实时语音引擎…"
            voice.phase == SolLiveVoiceEngine.VoicePhase.ERROR ->
                voice.errorMessage?.take(48) ?: voice.statusPrompt
            speakerSpeaking -> "正在通过车载音频播报回复…"
            !hasMicPerm -> "未授予麦克风权限 · 可使用右上角快捷指令"
            else -> "已就绪 · 轻点下方开始免提语音对话"
        }

        val userSpoken = SolCarReplyCache.resolveUserText(
            voice = voice,
            presetQuery = lastPresetQuery,
            presetBusy = presetBusy,
        ).ifBlank { "直接开口说话，或轻点右上角「快捷指令」" }

        val aiReply = SolCarReplyCache.resolveReply(
            voice = voice,
            liveTurnReply = liveTurn?.streamedReply,
            presetReply = lastPresetReply,
            presetBusy = presetBusy,
        ).ifBlank { "支持语音问答、放音乐、导航问路、日程播报与总结通知" }

        val primaryTitle = when {
            voice.active && voice.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "🎙️ 打断并继续说"
            voice.active -> "🎙️ 继续说 / 发送"
            else -> "🎙️ 开始语音对话"
        }

        val secondaryIsStop = voice.active || speakerSpeaking || presetBusy
        val secondaryTitle = if (secondaryIsStop) "⏹ 停止对话" else "🔊 重播回复"

        // Pane rules: 1..4 non-clickable rows, <= 2 actions, AT MOST ONE colored action!
        val pane = Pane.Builder()
            .addRow(
                Row.Builder()
                    .setTitle("状态 · ${voice.engineTag.take(22)}")
                    .addText(phaseLine)
                    .build(),
            )
            .addRow(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("你说的"))
                    .addText(userSpoken.take(120))
                    .build(),
            )
            .addRow(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("Sol 回复"))
                    .addText(aiReply.take(160))
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle(primaryTitle)
                    .setBackgroundColor(CarColor.PRIMARY)
                    .setOnClickListener {
                        if (!solApp.liveVoice.hasRecordAudioPermission()) {
                            showCarToast("请先在手机端开启麦克风权限，或点右上角快捷指令", long = true)
                            speakAloud("请先在手机端开启麦克风权限，你也可以点击右上角快捷指令。")
                            return@setOnClickListener
                        }
                        solApp.voiceSpeaker.stop()
                        solApp.openMedia.pauseAudioIfPlaying()
                        presetRequestSeq.incrementAndGet()
                        presetBusy = false
                        lastPresetQuery = ""
                        lastPresetReply = ""
                        if (voice.active) {
                            solApp.liveVoice.toggleOrbVoice()
                        } else {
                            solApp.liveVoice.start(continuous = true)
                        }
                        requestInvalidate()
                    }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle(secondaryTitle)
                    .setOnClickListener {
                        if (secondaryIsStop) {
                            presetRequestSeq.incrementAndGet()
                            presetBusy = false
                            solApp.liveVoice.stop()
                            solApp.voiceSpeaker.stop()
                            showCarToast("已停止语音对话")
                            requestInvalidate()
                        } else {
                            speakAloud(aiReply)
                            showCarToast("正在重播 Sol 回复")
                        }
                    }
                    .build(),
            )
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⚡ 快捷指令"))
                    .setOnClickListener {
                        screenManager.push(SolCarVoicePresetsScreen(carContext, parentVoiceScreen = this))
                    }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setIcon(carActionIcon(android.R.drawable.ic_lock_silent_mode))
                    .setOnClickListener {
                        presetRequestSeq.incrementAndGet()
                        presetBusy = false
                        solApp.liveVoice.stop()
                        solApp.voiceSpeaker.stop()
                        solApp.notificationReader.stop()
                        showCarToast("已静音")
                        requestInvalidate()
                    }
                    .build(),
            )
            .build()

        return PaneTemplate.Builder(pane)
            .setTitle(ai.sol.next.i18n.SolLabels.show("Sol 实时车载语音"))
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStrip)
            .build()
    }
}

/**
 * High-frequency zero-typing driving voice commands (`ListTemplate`, strictly 6 items).
 */
private class SolCarVoicePresetsScreen(
    carContext: CarContext,
    private val parentVoiceScreen: SolCarVoiceScreen,
) : SolCarObservedScreen(carContext) {

    override fun startObserving(): Job? = null

    override fun onGetTemplate(): Template {
        val solApp = app
        val homeAddress = resolveConfiguredSavedAddress(isHome = true)
        val workAddress = resolveConfiguredSavedAddress(isHome = false)
        val itemList = ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("📋 播报今日日程与电量"))
                    .addText("60字驾驶简报 · 时间、日程与实用提醒")
                    .setOnClickListener {
                        parentVoiceScreen.runPresetVoiceCommand(
                            label = "播报今日日程与电量",
                            prompt = DAILY_BRIEF_PROMPT,
                        )
                        screenManager.pop()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎵 放首轻松开车音乐"))
                    .addText("立即播放内置开源车载音乐 / 切换下一首")
                    .setOnClickListener {
                        if (solApp != null) {
                            if (solApp.openMedia.state.value.isAudioPlaying) {
                                solApp.openMedia.nextAudio()
                            } else {
                                solApp.openMedia.togglePlayPause()
                            }
                            val title = solApp.openMedia.state.value.currentAudio?.title ?: "开源车载音乐"
                            showCarToast("正在播放：$title")
                        }
                        screenManager.pop()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🏠 导航回家"))
                    .addText(
                        if (!homeAddress.isNullOrBlank()) {
                            "前往已保存家庭地址：${homeAddress.take(26)}"
                        } else {
                            "尚未配置家庭地址 · 轻点语音提示设置方法"
                        },
                    )
                    .setBrowsable(!homeAddress.isNullOrBlank())
                    .setOnClickListener {
                        if (!homeAddress.isNullOrBlank()) {
                            screenManager.push(SolCarNavScreen(carContext, autoSearchQuery = homeAddress))
                        } else {
                            showCarToast("尚未配置家庭地址，请先在手机端或对 Sol 说「记住家庭地址在……」", long = true)
                            speakAloud("尚未设置家庭地址。请先在手机端或语音告诉我，记住我家在哪里，设置后再一键导航回家。")
                        }
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🏢 导航去公司"))
                    .addText(
                        if (!workAddress.isNullOrBlank()) {
                            "前往已保存公司地址：${workAddress.take(26)}"
                        } else {
                            "尚未配置公司地址 · 轻点语音提示设置方法"
                        },
                    )
                    .setBrowsable(!workAddress.isNullOrBlank())
                    .setOnClickListener {
                        if (!workAddress.isNullOrBlank()) {
                            screenManager.push(SolCarNavScreen(carContext, autoSearchQuery = workAddress))
                        } else {
                            showCarToast("尚未配置公司地址，请先在手机端或对 Sol 说「记住公司地址在……」", long = true)
                            speakAloud("尚未设置公司地址。请先在手机端或语音告诉我，记住公司地址在哪里，设置后再一键导航去公司。")
                        }
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🔔 总结最新未读通知"))
                    .addText("语音汇总近期重要消息，自动过滤验证码")
                    .setOnClickListener {
                        val notices = solApp?.personalPerception?.livePerception?.value?.recentNotifications.orEmpty()
                        val lastSpoken = solApp?.notificationReader?.lastSpoken?.value.orEmpty()
                        if (notices.isEmpty() && lastSpoken.isBlank()) {
                            speakAloud("当前没有新的未读通知，安心驾驶。")
                            showCarToast("暂无新的未读通知")
                            screenManager.pop()
                        } else {
                            val summaryInput = buildString {
                                append("请用60字内自然口语帮我总结以下最新通知，隐藏验证码和隐私数字：")
                                if (notices.isNotEmpty()) append(notices.take(5).joinToString("；"))
                                else append(lastSpoken)
                            }
                            parentVoiceScreen.runPresetVoiceCommand(
                                label = "总结最新通知",
                                prompt = summaryInput,
                            )
                            screenManager.pop()
                        }
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("✉️ 帮我写一段报平安消息"))
                    .addText("语音草拟「正在开车稍后回复」简短消息")
                    .setOnClickListener {
                        parentVoiceScreen.runPresetVoiceCommand(
                            label = "帮我写一段报平安消息",
                            prompt = "请帮我起草一句简短自然、礼貌的微信消息，说明我正在开车稍后回复（30字内，直接给正文）。",
                        )
                        screenManager.pop()
                    }
                    .build(),
            )
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⏹ 停止播报"))
                    .setOnClickListener {
                        solApp?.voiceSpeaker?.stop()
                        showCarToast("已停止语音播报")
                    }
                    .build(),
            )
            .build()

        return ListTemplate.Builder()
            .setTitle(ai.sol.next.i18n.SolLabels.show("⚡ 车载快捷语音指令"))
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStrip)
            .setSingleList(itemList)
            .build()
    }
}

/**
 * Open-Source Car Navigation Screen (`ListTemplate`, strictly <= 6 items).
 *
 * Bridges `app.openMap` (OpenStreetMap Nominatim + OSRM turn-by-turn routing + on-device neural
 * voice readout) AND native Android Auto map handoff via `CarContext.ACTION_NAVIGATE`.
 */
class SolCarNavScreen(
    carContext: CarContext,
    private val autoSearchQuery: String? = null,
) : SolCarObservedScreen(carContext) {

    private var autoSearchTriggered = false
    private var searchRouteJob: Job? = null

    override fun startObserving(): Job? {
        val solApp = app ?: return null
        solApp.openMap.refreshMyLocation()
        if (!autoSearchTriggered && !autoSearchQuery.isNullOrBlank()) {
            autoSearchTriggered = true
            searchAndPlanDrivingRoute(autoSearchQuery)
        }
        return screenScope.launch {
            solApp.openMap.state
                .map { st ->
                    listOf(
                        st.searching.toString(),
                        st.routing.toString(),
                        st.navigating.toString(),
                        st.activeStepIndex.toString(),
                        st.activeRoute?.destination?.name.orEmpty(),
                        st.statusNote.take(48),
                    )
                }
                .distinctUntilChanged()
                .collect { requestInvalidate() }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        searchRouteJob?.cancel()
        searchRouteJob = null
        super.onDestroy(owner)
    }

    private fun searchAndPlanDrivingRoute(query: String) {
        val solApp = app ?: return
        val raw = query.trim()
        if (raw.isEmpty()) return
        val clean = when (raw.lowercase()) {
            "家", "我家", "回家", "家里", "home" -> {
                resolveConfiguredSavedAddress(isHome = true) ?: run {
                    showCarToast("尚未配置家庭地址，请先在手机端或对 Sol 说「记住家庭地址在……」", long = true)
                    speakAloud("尚未设置家庭地址，请先配置家庭地址后再导航回家。")
                    return
                }
            }
            "公司", "我公司", "去公司", "单位", "上班", "work", "office" -> {
                resolveConfiguredSavedAddress(isHome = false) ?: run {
                    showCarToast("尚未配置公司地址，请先在手机端或对 Sol 说「记住公司地址在……」", long = true)
                    speakAloud("尚未设置公司地址，请先配置公司地址后再导航去公司。")
                    return
                }
            }
            else -> raw
        }
        searchRouteJob?.cancel()
        showCarToast("正在通过开源地图搜索「$clean」…")
        searchRouteJob = screenScope.launch {
            solApp.openMap.refreshMyLocation()
            val places = solApp.openMap.searchPlaces(clean)
            val target = places.firstOrNull()
            if (target == null) {
                showCarToast("未找到「$clean」，可尝试发往车机地图搜索", long = true)
                speakAloud("暂未在开源地图找到${clean}，请换个更完整的地名。")
                requestInvalidate()
                return@launch
            }
            val route = solApp.openMap.planRouteTo(target, MapTravelMode.DRIVING)
            if (route != null) {
                solApp.openMap.startNavigation { spoken -> speakAloud(spoken) }
                showCarToast("已规划前往 ${target.name} 的驾车路线")
            } else {
                showCarToast("路线规划失败，可直接转交车机地图导航", long = true)
                speakAloud("已定位到${target.name}，当前网络路线规划失败，可以点击转交车机地图导航。")
            }
            requestInvalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val solApp = app
            ?: return MessageTemplate.Builder("开源导航引擎初始化中，请返回重试。")
                .setTitle(ai.sol.next.i18n.SolLabels.show("🗺️ 开源车载导航"))
                .setHeaderAction(Action.BACK)
                .build()

        val map = solApp.openMap.state.value
        val route = map.activeRoute
        val listBuilder = ItemList.Builder()

        if (route != null) {
            val stepCount = route.steps.size.coerceAtLeast(1)
            val stepIdx = map.activeStepIndex.coerceIn(0, (route.steps.size - 1).coerceAtLeast(0))
            val curStep = route.steps.getOrNull(stepIdx)?.instructionZh.orEmpty()
                .ifBlank { "沿规划路线前往 ${route.destination.name}" }
            val distStr = SolOpenMapEngine.formatDistanceZh(route.distanceMeters)
            val durStr = SolOpenMapEngine.formatDurationZh(route.durationSeconds)

            listBuilder.addItem(
                Row.Builder()
                    .setTitle("🔊 播报当前步骤（第 ${stepIdx + 1}/$stepCount 步）")
                    .addText(curStep.take(64))
                    .addText("目的地：${route.destination.name} · $distStr · $durStr")
                    .setOnClickListener {
                        if (!map.navigating) {
                            solApp.openMap.startNavigation { spoken -> speakAloud(spoken) }
                        } else {
                            speakAloud(curStep)
                        }
                        showCarToast("正在语音播报当前指引")
                    }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("➡️ 播报下一步转向指引"))
                    .addText("推进至下一导航节点并立即语音播报")
                    .setOnClickListener {
                        solApp.openMap.nextStep { spoken -> speakAloud(spoken) }
                        requestInvalidate()
                    }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚗 发往车机原生地图导航"))
                    .addText("将「${route.destination.name}」一键移交车机全屏导航")
                    .setOnClickListener {
                        launchCarMapNavigation(
                            lat = route.destination.lat,
                            lon = route.destination.lon,
                            label = route.destination.name,
                        )
                    }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⛽ 沿途搜索加油站"))
                    .addText("OpenStreetMap + OSRM 重新规划至最近加油站")
                    .setOnClickListener { searchAndPlanDrivingRoute("加油站") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⚡ 沿途搜索充电站"))
                    .addText("OpenStreetMap + OSRM 重新规划至最近充电站")
                    .setOnClickListener { searchAndPlanDrivingRoute("充电站") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🧹 结束并清除当前路线"))
                    .addText("停止语音导航播报并返回目的地选择")
                    .setOnClickListener {
                        solApp.openMap.stopNavigation()
                        solApp.openMap.clearRoute()
                        solApp.voiceSpeaker.stop()
                        showCarToast("已结束导航")
                        requestInvalidate()
                    }
                    .build(),
            )
        } else {
            val locSubtitle = when {
                map.searching || map.routing -> map.statusNote.take(48)
                map.hasGpsFix -> "GPS 已定位 (${SolOpenMapEngine.formatCoord(map.myLat)}, ${SolOpenMapEngine.formatCoord(map.myLon)})"
                else -> map.statusNote.take(48)
            }
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("📍 刷新本机 GPS 定位"))
                    .addText(locSubtitle)
                    .setOnClickListener {
                        val ok = solApp.openMap.refreshMyLocation()
                        showCarToast(if (ok) "已更新当前定位" else "正在等待 GPS 信号…")
                        requestInvalidate()
                    }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⛽ 搜索附近加油站"))
                    .addText("一键规划 OSRM 驾车路线并语音播报")
                    .setOnClickListener { searchAndPlanDrivingRoute("加油站") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⚡ 搜索附近充电站"))
                    .addText("新能源快充站一键规划驾车路线")
                    .setOnClickListener { searchAndPlanDrivingRoute("充电站") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🅿️ 搜索附近停车场"))
                    .addText("查找周边停车场并语音播报距离耗时")
                    .setOnClickListener { searchAndPlanDrivingRoute("停车场") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("☕ 附近服务区 / 休息站"))
                    .addText("查找高速服务区或休憩点并语音指引")
                    .setOnClickListener { searchAndPlanDrivingRoute("服务区") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 语音说出任意目的地"))
                    .addText("开启 Sol 语音直接说「导航去……」")
                    .setBrowsable(true)
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
        }

        val actionStripBuilder = ActionStrip.Builder()
        if (route != null) {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚗 车机地图"))
                    .setOnClickListener {
                        launchCarMapNavigation(route.destination.lat, route.destination.lon, route.destination.name)
                    }
                    .build(),
            )
        } else if (map.selectedPlace != null) {
            val place = map.selectedPlace
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚗 去选中点"))
                    .setOnClickListener {
                        launchCarMapNavigation(place.lat, place.lon, place.name)
                    }
                    .build(),
            )
        } else {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("📍 定位"))
                    .setOnClickListener {
                        solApp.openMap.refreshMyLocation()
                        showCarToast("已刷新定位")
                        requestInvalidate()
                    }
                    .build(),
            )
        }
        actionStripBuilder.addAction(
            Action.Builder()
                .setIcon(carActionIcon(android.R.drawable.ic_btn_speak_now))
                .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                .build(),
        )

        return ListTemplate.Builder()
            .setTitle(ai.sol.next.i18n.SolLabels.show("🗺️ 开源车载语音导航"))
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStripBuilder.build())
            .setSingleList(listBuilder.build())
            .build()
    }
}

/**
 * Hands-Free Car Dialer Screen (`ListTemplate`, strictly <= 6 items).
 * Uses `Intent.ACTION_DIAL` via `CarContext.startCarApp` (universal Android Auto safety compliance)
 * and surfaces top frequent phonebook contacts when `READ_CONTACTS` is granted.
 */
private class SolCarDialScreen(carContext: CarContext) : SolCarObservedScreen(carContext) {

    override fun startObserving(): Job? {
        val solApp = app ?: return null
        return screenScope.launch {
            solApp.calls.state
                .map { Triple(it.phase, it.activeNumber, it.activeContactName) }
                .distinctUntilChanged()
                .collect { requestInvalidate() }
        }
    }

    override fun onGetTemplate(): Template {
        val solApp = app
        val contacts = solApp?.calls?.searchContacts("", limit = 4).orEmpty()
        val listBuilder = ItemList.Builder()

        listBuilder.addItem(
            Row.Builder()
                .setTitle(ai.sol.next.i18n.SolLabels.show("📞 打开车机原生拨号盘"))
                .addText("使用车辆原生安全通话界面拨号")
                .setOnClickListener { launchCarDialer("", "车机拨号盘") }
                .build(),
        )

        if (contacts.isNotEmpty()) {
            contacts.take(4).forEach { (name, number) ->
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("👤 $name")
                        .addText("$number · 轻点在车机拨号")
                        .setOnClickListener { launchCarDialer(number, name) }
                        .build(),
                )
            }
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 语音拨打其他联系人"))
                    .addText("说「给某某打电话」免提呼叫")
                    .setBrowsable(true)
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
        } else {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 语音拨打联系人（免提）"))
                    .addText("在手机端授权通讯录后可在此显示常用联系人")
                    .setBrowsable(true)
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚗 道路交通事故报警 122"))
                    .addText("轻点在车机拨号盘预填 122")
                    .setOnClickListener { launchCarDialer("122", "122 道路救援") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚑 医疗急救 120"))
                    .addText("轻点在车机拨号盘预填 120")
                    .setOnClickListener { launchCarDialer("120", "120 医疗急救") }
                    .build(),
            )
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🚨 紧急报警 110"))
                    .addText("轻点在车机拨号盘预填 110")
                    .setOnClickListener { launchCarDialer("110", "110 紧急报警") }
                    .build(),
            )
        }

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("🎙️ 语音拨号"))
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
            .build()

        return ListTemplate.Builder()
            .setTitle(ai.sol.next.i18n.SolLabels.show("📞 快捷车载拨号"))
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStrip)
            .setSingleList(listBuilder.build())
            .build()
    }
}

/**
 * Driving Daily Briefing, Routines & Smart Goals Screen (`ListTemplate`, strictly <= 6 items).
 */
private class SolCarBriefScreen(carContext: CarContext) : SolCarObservedScreen(carContext) {

    override fun startObserving(): Job? {
        val solApp = app ?: return null
        return screenScope.launch {
            launch {
                solApp.routineStore.routines
                    .map { it.size to it.count { r -> r.enabled } }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.superHub.goals
                    .map { it.size to it.count { g -> !g.completed } }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
            launch {
                solApp.personalPerception.livePerception
                    .map { it.batteryPct to it.networkType }
                    .distinctUntilChanged()
                    .collect { requestInvalidate() }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val solApp = app
            ?: return MessageTemplate.Builder("日程与目标数据加载中，请稍候重试。")
                .setTitle(ai.sol.next.i18n.SolLabels.show("📋 日程与智能目标"))
                .setHeaderAction(Action.BACK)
                .build()

        val perception = solApp.personalPerception.livePerception.value
        val routines = solApp.routineStore.routines.value.filter { it.enabled }
        val goals = solApp.superHub.goals.value.filter { !it.completed }
        val audioRoute = SolAudioDeviceDetector.outputRouteLabel(carContext)
        val batInfo = if (perception.batteryPct in 0..100) {
            "电量 ${perception.batteryPct}%（${if (perception.isCharging) "充电中" else "未充电"}）"
        } else {
            "电量正常"
        }

        val listBuilder = ItemList.Builder()
        var itemCount = 0

        listBuilder.addItem(
            Row.Builder()
                .setTitle(ai.sol.next.i18n.SolLabels.show("⚡ 播报今日简报与电量"))
                .addText("AI 用 60 字内清晰播报时间、安排与驾驶建议")
                .setOnClickListener { triggerSpokenDailyBriefing() }
                .build(),
        )
        itemCount++

        listBuilder.addItem(
            Row.Builder()
                .setTitle(ai.sol.next.i18n.SolLabels.show("🔋 车辆音频与手机状态"))
                .addText("$batInfo · 网络 ${perception.networkType}")
                .addText(audioRoute)
                .setOnClickListener {
                    speakAloud("当前${batInfo}，网络状态${perception.networkType}，音频输出为${audioRoute}。")
                    showCarToast("正在语音播报设备状态")
                }
                .build(),
        )
        itemCount++

        for (routine in routines) {
            if (itemCount >= 6) break
            val detail = "${routine.formattedTime()} · ${routine.badgeLabel()}"
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("⏰ ${routine.title.take(24)}")
                    .addText(detail)
                    .setOnClickListener {
                        val summary = routine.lastSummary.ifBlank { routine.prompt }
                        speakAloud("定时日程${routine.title}，计划时间${routine.formattedTime()}，内容：${summary.take(80)}")
                        showCarToast("正在播报日程：${routine.title}")
                    }
                    .build(),
            )
            itemCount++
        }

        for (goal in goals) {
            if (itemCount >= 6) break
            val progress = if (goal.steps.isNotEmpty()) {
                "进度 ${goal.doneSteps}/${goal.steps.size} 步"
            } else {
                "进行中智能目标 · 轻点语音播报"
            }
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("🎯 ${goal.title.take(24)}")
                    .addText(progress)
                    .setOnClickListener {
                        val nextStep = goal.steps.getOrNull(goal.doneSteps).orEmpty()
                        val msg = if (nextStep.isNotBlank()) {
                            "目标${goal.title}，当前${progress}，下一步是${nextStep}。"
                        } else {
                            "进行中目标：${goal.title}。"
                        }
                        speakAloud(msg)
                        showCarToast("正在播报目标：${goal.title}")
                    }
                    .build(),
            )
            itemCount++
        }

        if (itemCount == 2) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("✨ 暂无开启的日程与未完成目标"))
                    .addText("可轻点语音对话说「明天早上八点提醒我……」")
                    .setBrowsable(true)
                    .setOnClickListener { startCarVoiceAndOpenScreen(openVoiceScreen = true) }
                    .build(),
            )
        }

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(ai.sol.next.i18n.SolLabels.show("⏹ 停止播报"))
                    .setOnClickListener {
                        solApp.voiceSpeaker.stop()
                        showCarToast("已停止语音播报")
                    }
                    .build(),
            )
            .build()

        return ListTemplate.Builder()
            .setTitle(ai.sol.next.i18n.SolLabels.show("📋 日程与智能目标"))
            .setHeaderAction(Action.BACK)
            .setActionStrip(actionStrip)
            .setSingleList(listBuilder.build())
            .build()
    }
}
