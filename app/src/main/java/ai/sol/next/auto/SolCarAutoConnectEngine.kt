/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auto

import ai.sol.next.SolNextApp
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiModeManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * **Sol Next Domestic Car-Link Full Auto-Detect, Auto-Connect Projection & Car Voice Hub**
 *
 * Supports **Baidu CarLife / CarLife+** and all mainstream domestic Chinese & global car-link apps:
 * - 百度 CarLife / CarLife+ (all OEM preinstall variants)
 * - 华为 HiCar / 鸿蒙智行
 * - 荣耀 CarConnect / 智慧车联
 * - 小米 CarWith / 澎湃车联
 * - OPPO / 一加 Car+ 车联
 * - vivo / iQOO Jovi InCar
 * - 魅族 Flyme Link / Flyme Auto
 * - 亿连驾驶助手 / CarbitLink
 * - ICCOA Carlink / 车连易 AutoKit 互联盒子
 * - 腾讯车联 / 小度车载 / Android Auto / 全车系浏览器投屏 (18990) / 有线双 Type-C 副屏直投
 *
 * Automatically detects car Bluetooth HFP/A2DP, USB-C / AOA car cable plug-in, Car UI Mode, and
 * external presentation displays, launches & auto-confirms projection handshakes, and routes
 * incoming car head-unit voice assistant commands directly to Sol with Bluetooth TTS readback.
 */
object SolCarAutoConnectEngine {

    data class CarLinkAppSpec(
        val id: String,
        val displayName: String,
        val brandAffinity: String, // "", "xiaomi", "huawei", "honor", "oppo", "vivo", "meizu"
        val packages: List<String>,
        val priority: Int,
    )

    data class CarLinkAutoState(
        val autoConnectEnabled: Boolean = true,
        val autoConfirmProjection: Boolean = false,
        val preferredAppId: String = "auto",
        val connected: Boolean = false,
        val connectedCarBluetoothName: String = "",
        val activeProtocolId: String = "",
        val activeProtocolName: String = "",
        val installedCarApps: List<String> = emptyList(),
        val installedCarAppIds: List<String> = emptyList(),
        val lastTriggerReason: String = "",
        val lastVoiceCommand: String = "",
        val statusMessage: String = "自动监听车机蓝牙 / USB / 外接副屏 · 插入或上车即自动连接百度 CarLife / 车联投屏",
    )

    val DOMESTIC_CAR_LINK_SPECS: List<CarLinkAppSpec> = listOf(
        CarLinkAppSpec(
            id = "baidu_carlife",
            displayName = "百度 CarLife+",
            brandAffinity = "",
            packages = listOf(
                "com.baidu.carlife",
                "com.baidu.carlifevehicle",
                "com.baidu.carlife.xiaomi",
                "com.baidu.carlife.vivo",
                "com.baidu.carlife.oppo",
                "com.baidu.carlife.samsung",
                "com.baidu.carlife.honor",
                "com.baidu.carlife.meizu",
                "com.baidu.carlife.oneplus",
            ),
            priority = 95,
        ),
        CarLinkAppSpec(
            id = "huawei_hicar",
            displayName = "华为 HiCar / 鸿蒙智行",
            brandAffinity = "huawei",
            packages = listOf(
                "com.huawei.hicar",
                "com.huawei.ohos.car",
                "com.huawei.hms.car",
            ),
            priority = 92,
        ),
        CarLinkAppSpec(
            id = "honor_carconnect",
            displayName = "荣耀 CarConnect 智慧车联",
            brandAffinity = "honor",
            packages = listOf(
                "com.hihonor.carconnect",
                "com.hihonor.hicar",
                "com.hihonor.magiclink",
                "com.hihonor.magiccar",
            ),
            priority = 92,
        ),
        CarLinkAppSpec(
            id = "xiaomi_carwith",
            displayName = "小米 CarWith / 澎湃车联",
            brandAffinity = "xiaomi",
            packages = listOf(
                "com.miui.carlink",
                "com.xiaomi.carwith",
                "com.mi.car.mobile",
                "com.xiaomi.carlink",
            ),
            priority = 92,
        ),
        CarLinkAppSpec(
            id = "oppo_carplus",
            displayName = "OPPO / 一加 Car+ 车联",
            brandAffinity = "oppo",
            packages = listOf(
                "com.oplus.carlink",
                "com.heytap.carlink",
                "com.coloros.carlink",
            ),
            priority = 90,
        ),
        CarLinkAppSpec(
            id = "vivo_jovi_incar",
            displayName = "vivo / iQOO Jovi InCar",
            brandAffinity = "vivo",
            packages = listOf(
                "com.vivo.car.networking",
                "com.vivo.carlauncher",
                "com.vivo.joviincar",
            ),
            priority = 90,
        ),
        CarLinkAppSpec(
            id = "flyme_link",
            displayName = "魅族 Flyme Link / Auto",
            brandAffinity = "meizu",
            packages = listOf(
                "com.flyme.auto.link",
                "com.flyme.link",
                "com.meizu.flymelink",
                "com.upuphone.star.launcher",
            ),
            priority = 90,
        ),
        CarLinkAppSpec(
            id = "carbit_easyconn",
            displayName = "亿连驾驶助手 / CarbitLink",
            brandAffinity = "",
            packages = listOf(
                "net.easyconn",
                "net.easyconn.carman",
                "com.carbit.link",
            ),
            priority = 86,
        ),
        CarLinkAppSpec(
            id = "iccoa_autokit",
            displayName = "ICCOA Carlink / 车连易盒子",
            brandAffinity = "",
            packages = listOf(
                "com.iccoa.carlink",
                "cn.manstep.phonemirrorBox",
                "com.carlinkit.autokit",
            ),
            priority = 84,
        ),
        CarLinkAppSpec(
            id = "tencent_duer_car",
            displayName = "腾讯车联 / 小度车载",
            brandAffinity = "",
            packages = listOf(
                "com.tencent.wecar",
                "com.baidu.duer.auto",
            ),
            priority = 80,
        ),
        CarLinkAppSpec(
            id = "android_auto",
            displayName = "Android Auto",
            brandAffinity = "",
            packages = listOf("com.google.android.projection.gearhead"),
            priority = 78,
        ),
    )

    private const val PREFS_NAME = "sol_car_autoconnect_v1"
    private const val KEY_AUTO_CONNECT = "auto_connect_enabled"
    private const val KEY_AUTO_CONFIRM = "auto_confirm_projection"
    private const val KEY_PREFERRED_APP = "preferred_app_id"
    private const val AUTO_TRIGGER_COOLDOWN_MS = 20_000L

    private val NON_CAR_BT_EXCLUDE_RE = Regex(
        """(airpods|buds|freebuds|enco|earbud|headphone|headset|wh-1000|wf-1000|bose\s*qc|jabra|sony\s*link|beats|marshall|jbl\s*(flip|charge|go|pulse)|watch|band|mi\s*band|fitbit|garmin|mouse|keyboard|pencil|stylus|手环|手表|耳机|音箱|鼠标|键盘|触控笔)""",
        RegexOption.IGNORE_CASE,
    )

    private val CAR_BT_MATCH_RE = Regex(
        """(carlife|hicar|carwith|carlink|carplay|carbit|easyconn|autokit|carkit|car\s*bt|car\s*audio|car\s*multimedia|handsfree\s*car|my\s*car|dilink|byd|geely|lynk|zeekr|nio|xpeng|lixiang|li\s*auto|aito|wenjie|changan|chery|haval|tank\s*\d|wey|gac|aion|roewe|mg\s*pilot|avatr|deepal|voyah|ora\s*cat|vw|volkswagen|audi|bmw|mercedes|benz|mb\s*bluetooth|toyota|lexus|honda|acura|nissan|infiniti|buick|cadillac|chevrolet|ford|sync\s*\d?|hyundai|kia|mazda|volvo|tesla|subaru|porsche|skoda|peugeot|citroen|renault|jeep|land\s*rover|jaguar|车载|车机|汽车蓝牙|中控屏|智慧车联|百度车联)""",
        RegexOption.IGNORE_CASE,
    )

    private val CAR_VOICE_PREFIX_RE = Regex(
        """^(?:(?:小度小度|小度|小爱同学|小爱|小艺小艺|小艺|小布小布|小布|jovi|yoyo|你好车机|车机语音|hey\s+google|ok\s+google|hey\s+siri)[，,、\s]*)?(?:(?:请|帮我)?(?:打开|唤醒|调用|启动|叫|让|用|问一下|问|转交给?|交给)\s*(?:sol\s*next|sol|阿比比|索尔)\s*(?:帮我|来|去|执行|运行|说)?|(?:ask|tell|use|open|hey|hi)\s+sol(?:\s+next)?(?:\s+to)?)\s*[:：，,\s]*""",
        RegexOption.IGNORE_CASE,
    )

    private val CAR_CONNECT_COMMAND_RE = Regex(
        """^(?:(?:帮我|请|自动|全自动|一键)?(?:识别并?)?(?:连接|打开|启动|开启|进入)\s*(?:百度\s*)?(?:carlife\+?|carwith|hicar|carconnect|car\+|jovi\s*incar|flyme\s*link|亿连|carbitlink|车机|车载|车联)\s*(?:投屏|连接|助手|互联)?|(?:connect|start|launch)\s+(?:carlife|car\s*projection|carlink|hicar|carwith))$""",
        RegexOption.IGNORE_CASE,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val lastAutoTriggerAtMs = AtomicLong(0L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var receiverRef: BroadcastReceiver? = null
    @Volatile private var displayListenerRef: DisplayManager.DisplayListener? = null

    private val _state = MutableStateFlow(CarLinkAutoState())
    val state: StateFlow<CarLinkAutoState> = _state.asStateFlow()

    /** Pure JVM-testable car Bluetooth head-unit name classifier. */
    fun isLikelyCarBluetoothName(name: String?): Boolean {
        val clean = name?.trim().orEmpty()
        if (clean.length < 2) return false
        if (NON_CAR_BT_EXCLUDE_RE.containsMatchIn(clean)) return false
        return CAR_BT_MATCH_RE.containsMatchIn(clean)
    }

    /** Pure JVM-testable selector picking the best domestic/global car-link app for this phone. */
    fun pickBestCarLinkCandidate(
        installedPackages: Set<String>,
        deviceBrand: String = Build.BRAND.orEmpty(),
        preferredId: String = "auto",
    ): Pair<CarLinkAppSpec, String>? {
        if (installedPackages.isEmpty()) return null
        val brandLower = deviceBrand.trim().lowercase(Locale.US)
        val matched = DOMESTIC_CAR_LINK_SPECS.mapNotNull { spec ->
            val pkg = spec.packages.firstOrNull { it in installedPackages } ?: return@mapNotNull null
            spec to pkg
        }
        if (matched.isEmpty()) return null

        val prefClean = preferredId.trim().lowercase(Locale.US)
        if (prefClean.isNotBlank() && prefClean != "auto") {
            matched.firstOrNull { it.first.id == prefClean }?.let { return it }
        }

        // Priority: Baidu CarLife+ (universal China head-unit champion) OR exact device OEM native car-link!
        return matched.maxByOrNull { (spec, _) ->
            var score = spec.priority
            if (spec.brandAffinity.isNotBlank() && brandLower.contains(spec.brandAffinity)) {
                score += 6 // e.g., Xiaomi phone with CarWith (98) vs CarLife (95), Huawei with HiCar (98)
            }
            score
        }
    }

    /** Pure JVM-testable car voice assistant command cleaner. */
    fun stripCarAssistantPrefix(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val stripped = trimmed.replace(CAR_VOICE_PREFIX_RE, "").trim()
        return stripped.ifBlank { trimmed }
    }

    fun isCarAutoConnectVoiceCommand(raw: String): Boolean =
        CAR_CONNECT_COMMAND_RE.matches(stripCarAssistantPrefix(raw).trim())

    /** Starts lightweight zero-polling background detection for Car Bluetooth, USB, Car Mode, and External Displays. */
    fun startMonitoring(app: SolNextApp) {
        hydratePrefs(app)
        refreshAndSnapshot(app)
        if (!started.compareAndSet(false, true)) return

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(UiModeManager.ACTION_ENTER_CAR_MODE)
            addAction(UiModeManager.ACTION_EXIT_CAR_MODE)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction("android.hardware.usb.action.USB_STATE")
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent == null) return
                when (intent.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED,
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                    -> {
                        val stateExtra = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_CONNECTED)
                        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED && stateExtra != BluetoothProfile.STATE_CONNECTED) {
                            refreshAndSnapshot(app)
                            return
                        }
                        val devName = extractBluetoothDeviceName(app, intent)
                        if (isLikelyCarBluetoothName(devName)) {
                            _state.update {
                                it.copy(
                                    connected = true,
                                    connectedCarBluetoothName = devName,
                                    lastTriggerReason = "检测到车机蓝牙「$devName」已连接",
                                )
                            }
                            if (_state.value.autoConnectEnabled) {
                                triggerAutoConnectDebounced(app, "车机蓝牙「$devName」自动识别")
                            }
                        }
                    }

                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val devName = extractBluetoothDeviceName(app, intent)
                        if (devName.isNotBlank() && devName == _state.value.connectedCarBluetoothName) {
                            _state.update {
                                it.copy(
                                    connected = SolCarProtocolMatrix.isInCarUiMode(app) ||
                                        SolCarExternalDisplayProjector.state.value.projecting,
                                    connectedCarBluetoothName = "",
                                    statusMessage = "车机蓝牙「$devName」已断开",
                                )
                            }
                        }
                    }

                    UiModeManager.ACTION_ENTER_CAR_MODE -> {
                        _state.update {
                            it.copy(
                                connected = true,
                                activeProtocolId = "android_auto",
                                activeProtocolName = "车载模式 / Android Auto",
                                lastTriggerReason = "系统已进入车载模式",
                            )
                        }
                        if (_state.value.autoConnectEnabled) {
                            triggerAutoConnectDebounced(app, "系统进入车载模式")
                        }
                    }

                    UiModeManager.ACTION_EXIT_CAR_MODE -> {
                        refreshAndSnapshot(app)
                    }

                    UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> {
                        _state.update { it.copy(lastTriggerReason = "检测到 USB 车机/CarLife 数据线接入") }
                        if (_state.value.autoConnectEnabled) {
                            triggerAutoConnectDebounced(app, "USB AOA 车机数据线自动识别")
                        }
                    }

                    "android.hardware.usb.action.USB_STATE" -> {
                        val usbConnected = intent.getBooleanExtra("connected", false)
                        val accessory = intent.getBooleanExtra("accessory", false)
                        val rndis = intent.getBooleanExtra("rndis", false) || intent.getBooleanExtra("ncm", false)
                        if (usbConnected && (accessory || (rndis && _state.value.connectedCarBluetoothName.isNotBlank()))) {
                            if (_state.value.autoConnectEnabled) {
                                triggerAutoConnectDebounced(app, if (accessory) "USB 车机直连 (CarLife/AOA)" else "USB 共享车机连接")
                            }
                        }
                    }
                }
            }
        }
        receiverRef = receiver
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
        }

        val dm = runCatching { app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }.getOrNull()
        if (dm != null) {
            val dispListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {
                    val ext = SolCarExternalDisplayProjector.refreshDisplays(app)
                    if (ext.externalDisplays.isNotEmpty() && _state.value.autoConnectEnabled && !ext.projecting) {
                        triggerAutoConnectDebounced(app, "检测到外接车机副屏自动直投")
                    }
                }

                override fun onDisplayRemoved(displayId: Int) {
                    SolCarExternalDisplayProjector.refreshDisplays(app)
                    refreshAndSnapshot(app)
                }

                override fun onDisplayChanged(displayId: Int) {}
            }
            displayListenerRef = dispListener
            runCatching { dm.registerDisplayListener(dispListener, mainHandler) }
        }
    }

    fun setAutoConnectEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
        _state.update {
            it.copy(
                autoConnectEnabled = enabled,
                statusMessage = if (enabled) {
                    "已开启全自动识别并连接投屏（上车连蓝牙 / 插线即自动拉起 CarLife 或车联）"
                } else {
                    "已关闭上车自动拉起投屏（仍可随时一键手动连接）"
                },
            )
        }
    }

    fun setAutoConfirmProjection(context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Security policy: NEVER auto-click Android SystemUI or PermissionController consent dialogs.
        // Always persist false so system projection & permission prompts require explicit user tap.
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CONFIRM, false).apply()
        _state.update {
            it.copy(
                autoConfirmProjection = false,
                statusMessage = "出于系统安全合规，投屏与系统授权弹窗需由你在屏幕上亲自点击确认",
            )
        }
    }

    fun setPreferredAppId(context: Context, appId: String) {
        val clean = appId.trim().lowercase(Locale.US).ifBlank { "auto" }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PREFERRED_APP, clean).apply()
        _state.update { it.copy(preferredAppId = clean) }
    }

    fun refreshAndSnapshot(context: Context): CarLinkAutoState {
        val appCtx = context.applicationContext
        hydratePrefs(appCtx)
        val installedPkgs = scanInstalledCarLinkPackages(appCtx)
        val installedSpecs = DOMESTIC_CAR_LINK_SPECS.filter { spec -> spec.packages.any { it in installedPkgs } }
        val inCarUi = SolCarProtocolMatrix.isInCarUiMode(appCtx)
        val extState = SolCarExternalDisplayProjector.state.value
        val webState = SolCarWebCockpitServer.state.value
        val btCarName = probeConnectedCarBluetoothName(appCtx).ifBlank { _state.value.connectedCarBluetoothName }
        val isConnected = inCarUi || extState.projecting || webState.running || btCarName.isNotBlank()

        val best = pickBestCarLinkCandidate(installedPkgs, Build.BRAND.orEmpty(), _state.value.preferredAppId)
        val activeName = when {
            extState.projecting -> "外接副屏直投 (${extState.activeDisplayName})"
            inCarUi -> "车载模式 / Android Auto"
            webState.running -> "全车系浏览器投屏 :${webState.port}"
            btCarName.isNotBlank() && best != null -> "${best.first.displayName} · $btCarName"
            best != null -> "${best.first.displayName}（就绪）"
            else -> "全车系浏览器投屏（零装包）"
        }

        val next = _state.value.copy(
            connected = isConnected,
            connectedCarBluetoothName = btCarName,
            activeProtocolId = best?.first?.id ?: if (webState.running) "web_cockpit" else "",
            activeProtocolName = activeName,
            installedCarApps = installedSpecs.map { it.displayName },
            installedCarAppIds = installedSpecs.map { it.id },
            statusMessage = when {
                extState.projecting -> "✓ 正在自动投射宽屏车机副屏：${extState.activeDisplayName}"
                btCarName.isNotBlank() && best != null -> "✓ 已识别车机「$btCarName」· 优先自动拉起 ${best.first.displayName}"
                best != null -> "已识别本机车联组件：${installedSpecs.joinToString(" / ") { it.displayName }} · 支持全自动连接与车机语音调用"
                else -> "未检测到百度 CarLife / 车联组件 · 自动使用全车系浏览器投屏（免装车机端）"
            },
        )
        _state.value = next
        return next
    }

    /**
     * One-tap OR automatic car-link connection pipeline:
     * 1. Projects immediately if an external wired/wireless car display is detected.
     * 2. Otherwise launches the highest-priority installed car-link app when foreground Activity launch
     *    is permitted by Android 10–16 (API 29–36) BAL rules (NEVER auto-clicks SystemUI or
     *    PermissionController dialogs, and NEVER fakes `connected = true` when launch is blocked!).
     * 3. Falls back seamlessly to zero-install Web Cockpit Projection when no car-link app is installed.
     */
    fun autoConnectBestCarLink(
        context: Context,
        app: SolNextApp,
        reason: String = "一键全自动识别车机投屏",
        speakFeedback: Boolean = true,
    ): String {
        val appCtx = context.applicationContext
        val ext = SolCarExternalDisplayProjector.refreshDisplays(appCtx)
        if (ext.externalDisplays.isNotEmpty() && !ext.projecting) {
            val res = SolCarExternalDisplayProjector.startProjection(context, app)
            val extAfter = SolCarExternalDisplayProjector.state.value
            val realConnected = extAfter.projecting ||
                SolCarProtocolMatrix.isInCarUiMode(appCtx) ||
                SolCarWebCockpitServer.state.value.running ||
                _state.value.connectedCarBluetoothName.isNotBlank()
            _state.update {
                it.copy(
                    connected = realConnected,
                    activeProtocolId = if (extAfter.projecting) "dual_typec_dp" else it.activeProtocolId,
                    activeProtocolName = if (extAfter.projecting) "外接车机副屏直投" else it.activeProtocolName,
                    lastTriggerReason = reason,
                    statusMessage = res,
                )
            }
            if (speakFeedback && extAfter.projecting) {
                runCatching { app.voiceSpeaker.speak("已自动识别外接车机屏并投射仪表盘。", force = true) }
            }
            return res
        }

        val installedPkgs = scanInstalledCarLinkPackages(appCtx)
        val best = pickBestCarLinkCandidate(installedPkgs, Build.BRAND.orEmpty(), _state.value.preferredAppId)
        val hasRealConnection = {
            SolCarProtocolMatrix.isInCarUiMode(appCtx) ||
                SolCarExternalDisplayProjector.state.value.projecting ||
                SolCarWebCockpitServer.state.value.running ||
                _state.value.connectedCarBluetoothName.isNotBlank()
        }
        if (best != null) {
            val (spec, pkg) = best
            // Android 10–16 (API 29–36) Background Activity Launch (BAL) blocks silent background startActivity().
            // Report honest state instead of faking launch/connection success!
            val callerIsLiveActivity = context is Activity && !context.isFinishing && !context.isDestroyed
            val canLaunchActivityNow = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                callerIsLiveActivity ||
                app.session.appInForeground.value
            if (!canLaunchActivityNow) {
                val msg = "已识别「${spec.displayName}」，但 Android 系统限制后台直接拉起应用（$reason），请打开 Sol Next 前台一键启动连接"
                _state.update {
                    it.copy(
                        connected = hasRealConnection(),
                        activeProtocolId = spec.id,
                        activeProtocolName = "${spec.displayName}（待前台启动）",
                        lastTriggerReason = reason,
                        statusMessage = msg,
                    )
                }
                return msg
            }

            val launchCtx: Context = if (callerIsLiveActivity) context else appCtx
            val launched = launchCarLinkPackage(launchCtx, pkg)
            val msg = if (launched) {
                "已拉起「${spec.displayName}」，请在屏幕确认投屏授权完成连接（$reason）"
            } else {
                val fallback = SolCarProtocolMatrix.triggerProtocolAction(
                    context = launchCtx,
                    app = app,
                    item = SolCarProtocolMatrix.probeAll(
                        appCtx,
                        ext,
                        SolCarWebCockpitServer.state.value,
                    ).firstOrNull { it.detectedPackage == pkg }
                        ?: SolCarProtocolMatrix.probeAll(appCtx, ext, SolCarWebCockpitServer.state.value)
                            .first { it.id == CarProtocolId.WEB_COCKPIT },
                )
                "已识别「${spec.displayName}」：$fallback"
            }
            val realConnected = hasRealConnection()
            _state.update {
                it.copy(
                    connected = realConnected,
                    activeProtocolId = spec.id,
                    activeProtocolName = if (realConnected) spec.displayName else "${spec.displayName}（等待确认）",
                    lastTriggerReason = reason,
                    statusMessage = msg,
                )
            }
            if (speakFeedback && launched) {
                runCatching {
                    app.voiceSpeaker.speak("已打开${spec.displayName}，请在屏幕上确认连接。", force = true)
                }
            }
            return msg
        }

        // Zero-install universal car browser fallback!
        val webRes = SolCarWebCockpitServer.start(app)
        val webRunning = SolCarWebCockpitServer.state.value.running
        _state.update {
            it.copy(
                connected = webRunning || hasRealConnection(),
                activeProtocolId = if (webRunning) "web_cockpit" else it.activeProtocolId,
                activeProtocolName = if (webRunning) "车机浏览器驾驶舱" else it.activeProtocolName,
                lastTriggerReason = reason,
                statusMessage = webRes,
            )
        }
        if (speakFeedback && webRunning) {
            runCatching {
                app.voiceSpeaker.speak("本机未安装车联应用，已自动开启本地浏览器驾驶舱服务。", force = true)
            }
        }
        return webRes
    }

    /**
     * Unified entry point when ANY car head-unit voice assistant (小度/CarLife语音, 小爱/CarWith,
     * 小艺/HiCar, 小布/Car+, Jovi/InCar, YOYO, 讯飞/思必驰车机语音, Steering Wheel Assist) invokes Sol!
     */
    fun dispatchCarVoiceCommand(
        app: SolNextApp,
        rawQuery: String,
        source: String = "车机语音助手",
    ): Boolean {
        val cleaned = stripCarAssistantPrefix(rawQuery)
        if (cleaned.isBlank()) return false
        _state.update { it.copy(lastVoiceCommand = "[$source] $cleaned") }

        if (isCarAutoConnectVoiceCommand(cleaned)) {
            val msg = autoConnectBestCarLink(app, app, reason = "$source：$cleaned", speakFeedback = true)
            SolCarReplyCache.update(query = cleaned, reply = msg)
            return true
        }

        app.openMedia.pauseAudioIfPlaying()
        SolCarReplyCache.update(query = cleaned, reply = "正在执行车载语音指令…")
        app.session.converse(
            text = cleaned,
            speakReply = true,
            voiceMode = true,
            onToken = { chunk ->
                if (chunk.isNotBlank()) SolCarReplyCache.update(query = cleaned, reply = chunk)
            },
            onFinished = { reply, err ->
                val finalMsg = reply.replace('\n', ' ').trim()
                    .ifBlank { err?.let { "执行遇到问题：$it" } ?: "已完成指令" }
                SolCarReplyCache.update(query = cleaned, reply = finalMsg)
            },
        )
        return true
    }

    private fun triggerAutoConnectDebounced(app: SolNextApp, reason: String) {
        val now = System.currentTimeMillis()
        val prev = lastAutoTriggerAtMs.get()
        if (now - prev < AUTO_TRIGGER_COOLDOWN_MS) return
        if (!lastAutoTriggerAtMs.compareAndSet(prev, now)) return
        scope.launch {
            delay(800L)
            autoConnectBestCarLink(app, app, reason = reason, speakFeedback = true)
        }
    }

    private fun launchCarLinkPackage(context: Context, pkg: String): Boolean {
        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            val ok = runCatching {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                context.startActivity(launch)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        // Special action fallbacks for OEM built-in CarLife / HiCar / CarWith / Car+ services
        val actionFallbacks = listOf(
            Intent("com.baidu.carlife.ACTION_START").setPackage(pkg),
            Intent("com.huawei.hicar.ACTION_START").setPackage(pkg),
            Intent("com.miui.carlink.ACTION_CONNECT").setPackage(pkg),
            Intent("com.oplus.carlink.ACTION_CONNECT").setPackage(pkg),
            Intent("com.vivo.car.networking.ACTION_CONNECT").setPackage(pkg),
        )
        for (it in actionFallbacks) {
            if (pm.resolveActivity(it, 0) == null) continue
            val ok = runCatching {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(it)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun scanInstalledCarLinkPackages(context: Context): Set<String> {
        val out = LinkedHashSet<String>()
        for (spec in DOMESTIC_CAR_LINK_SPECS) {
            for (pkg in spec.packages) {
                if (SolCarProtocolMatrix.isPackageInstalled(context, pkg)) {
                    out.add(pkg)
                }
            }
        }
        return out
    }

    @SuppressLint("MissingPermission")
    private fun extractBluetoothDeviceName(context: Context, intent: Intent): String {
        if (!hasBluetoothConnectPermission(context)) return ""
        val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) }.getOrNull()
        }
        return runCatching { dev?.name.orEmpty().trim() }.getOrDefault("")
    }

    @SuppressLint("MissingPermission")
    private fun probeConnectedCarBluetoothName(context: Context): String {
        if (!hasBluetoothConnectPermission(context)) return ""
        return runCatching {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter = mgr?.adapter ?: return ""
            if (!adapter.isEnabled) return ""
            val a2dpConn = adapter.getProfileConnectionState(BluetoothProfile.A2DP) == android.bluetooth.BluetoothAdapter.STATE_CONNECTED
            val hfpConn = adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == android.bluetooth.BluetoothAdapter.STATE_CONNECTED
            if (!a2dpConn && !hfpConn) return ""
            adapter.bondedDevices.orEmpty()
                .mapNotNull { runCatching { it.name?.trim() }.getOrNull() }
                .firstOrNull { isLikelyCarBluetoothName(it) }
                .orEmpty()
        }.getOrDefault("")
    }

    private fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hydratePrefs(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val autoConn = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        val prefId = prefs.getString(KEY_PREFERRED_APP, "auto").orEmpty().ifBlank { "auto" }
        _state.update {
            it.copy(
                autoConnectEnabled = autoConn,
                autoConfirmProjection = false,
                preferredAppId = prefId,
            )
        }
    }
}
