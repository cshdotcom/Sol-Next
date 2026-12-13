/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.plugins.SolConnectorPluginClient
import ai.sol.next.core.plugins.SolQrConnectorAuthClient
import ai.sol.next.plugins.SolConnectorPluginStore
import ai.sol.next.plugins.SolQrCodeUtil
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Scan-to-Connect Encrypted Plugin Manager (`微信扫码连接 · 飞书扫码连接`).
 *
 * Zero manual copy-paste required:
 *  - **微信扫码连接**: Official Tencent iLink QR login (`ilinkai.weixin.qq.com`) -> live QR code +
 *    real-time scan polling -> automatic AES-256 encrypted persistence + bidirectional personal WeChat bridge!
 *    Supports 1-phone flow (`保存二维码到相册并打开微信`) & 2-device direct scan.
 *  - **飞书扫码连接**: Official Feishu/Lark Device-Registration QR flow (`accounts.feishu.cn`) ->
 *    live QR code + `user_code` + automatic `App ID` / `App Secret` / `open_id` provisioning!
 *    Supports 1-phone direct launch (`本机一键打开飞书授权`) & 2-device direct scan.
 *  - Also preserves full manual Webhook / OpenAPI / Gallery QR Import options inside collapsible drawers.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolConnectorPluginsSheet(
    visible: Boolean,
    app: SolNextApp,
    onDismiss: () -> Unit,
    isDark: Boolean = isSystemInDarkTheme(),
) {
    val palette = rememberOrbitPalette(isDark)
    // WCAG AA (>= 4.5:1) high-contrast brand green action buttons in both Light & Dark modes:
    // Light: darkened green #127A3E with pure white text (5.41:1).
    // Dark: brand green (#07C160 / #25D366) with deep dark ink #0A2E1A (6.33:1 / 7.52:1).
    val wechatActionBg = if (palette.isDark) Color(0xFF07C160) else Color(0xFF127A3E)
    val wechatActionFg = if (palette.isDark) Color(0xFF0A2E1A) else Color.White
    val whatsappActionBg = if (palette.isDark) Color(0xFF25D366) else Color(0xFF127A3E)
    val whatsappActionFg = if (palette.isDark) Color(0xFF0A2E1A) else Color.White
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by app.connectorPlugins.config.collectAsState()
    val bridgeState by app.wechatBridge.state.collectAsState()

    var activeTab by remember { mutableIntStateOf(0) } // 0 = 微信, 1 = 飞书, 2 = Telegram, 3 = WhatsApp
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var testing by remember { mutableStateOf(false) }

    // --- Telegram & WhatsApp Form States ---
    var tgBotToken by remember { mutableStateOf(cfg.telegram.botToken) }
    var tgChatId by remember { mutableStateOf(cfg.telegram.chatId) }
    var tgAutoPush by remember { mutableStateOf(cfg.telegram.autoPushReports) }

    var waUseBridge by remember { mutableStateOf(!cfg.whatsapp.hasCloudApi && cfg.whatsapp.hasBridgeWebhook) }
    var waPhoneNumberId by remember { mutableStateOf(cfg.whatsapp.phoneNumberId) }
    var waCloudToken by remember { mutableStateOf(cfg.whatsapp.accessToken) }
    var waBridgeToken by remember { mutableStateOf(cfg.whatsapp.bridgeBearerToken) }
    var waRecipientPhone by remember { mutableStateOf(cfg.whatsapp.recipientPhone) }
    var waBridgeUrl by remember { mutableStateOf(cfg.whatsapp.webhookBridgeUrl) }
    var waAutoPush by remember { mutableStateOf(cfg.whatsapp.autoPushReports) }

    // --- Live WeChat iLink QR Login State ---
    var wechatQrSession by remember { mutableStateOf<SolQrConnectorAuthClient.WechatQrSession?>(null) }
    var wechatQrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var wechatQrLoading by remember { mutableStateOf(false) }
    var wechatQrStatusText by remember { mutableStateOf("") }
    var wechatQrScanned by remember { mutableStateOf(false) }
    var wechatShowAdvanced by remember { mutableStateOf(false) }

    // --- Live Feishu / Lark QR Registration State ---
    var feishuDomain by remember { mutableStateOf(SolQrConnectorAuthClient.DOMAIN_FEISHU) }
    var feishuQrSession by remember { mutableStateOf<SolQrConnectorAuthClient.FeishuQrSession?>(null) }
    var feishuQrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var feishuQrLoading by remember { mutableStateOf(false) }
    var feishuQrStatusText by remember { mutableStateOf("") }
    var feishuQrSeq by remember { mutableIntStateOf(0) }
    var feishuShowAdvanced by remember { mutableStateOf(false) }

    // --- Advanced Manual Form States ---
    var wecomWebhook by remember { mutableStateOf(cfg.wechat.wecomWebhookUrl) }
    var wechatDefaultContact by remember { mutableStateOf(cfg.wechat.defaultContact.ifBlank { "文件传输助手" }) }
    var wechatAutoPush by remember { mutableStateOf(cfg.wechat.autoPushViaWecom) }
    var wechatAutoExec by remember { mutableStateOf(cfg.wechat.ilinkAutoExecuteMessages) }
    var wechatRemoteCmd by remember { mutableStateOf(cfg.wechat.remoteCommandEnabled) }
    var wechatTrustedSender by remember { mutableStateOf(cfg.wechat.trustedSender) }
    var wechatCmdPrefix by remember { mutableStateOf(cfg.wechat.commandPrefix.ifBlank { "#sol" }) }

    var feishuModeOpenApi by remember {
        mutableStateOf(cfg.resolvedFeishuMode == SolConnectorPluginStore.FEISHU_MODE_OPENAPI)
    }
    var feishuWebhook by remember { mutableStateOf(cfg.feishu.webhookUrl) }
    var feishuSecret by remember { mutableStateOf(cfg.feishu.webhookSecret) }
    var feishuAppId by remember { mutableStateOf(cfg.feishu.appId) }
    var feishuAppSecret by remember { mutableStateOf(cfg.feishu.appSecret) }
    var feishuReceiveId by remember { mutableStateOf(cfg.feishu.receiveId) }
    var feishuIdType by remember { mutableStateOf(cfg.feishu.receiveIdType.ifBlank { "open_id" }) }
    var feishuAutoPush by remember { mutableStateOf(cfg.feishu.autoPushReports) }

    // Gallery QR photo importer (decodes Feishu / WeCom Webhook QR screenshots offline!)
    val pickQrImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = withContext(Dispatchers.IO) { SolQrCodeUtil.decodeQrFromUri(context, uri) }
            if (decoded.isNullOrBlank()) {
                statusBanner = false to "未在所选图片中识别到二维码，请换清晰截图重试。"
            } else {
                val (ok, msg) = app.connectorPlugins.applyScannedConfigQr(decoded)
                statusBanner = ok to msg
                if (ok) {
                    val c = app.connectorPlugins.config.value
                    feishuModeOpenApi = c.resolvedFeishuMode == SolConnectorPluginStore.FEISHU_MODE_OPENAPI
                    feishuWebhook = c.feishu.webhookUrl
                    feishuSecret = c.feishu.webhookSecret
                    feishuAppId = c.feishu.appId
                    feishuAppSecret = c.feishu.appSecret
                    feishuReceiveId = c.feishu.receiveId
                    wecomWebhook = c.wechat.wecomWebhookUrl
                }
            }
        }
    }

    fun startWechatQr() {
        wechatQrLoading = true
        wechatQrScanned = false
        wechatQrStatusText = "正在向微信官方申请连接二维码…"
        statusBanner = null
        scope.launch {
            val session = app.connectorPlugins.qrAuth.startWechatQrLogin()
            wechatQrLoading = false
            if (!session.ok) {
                wechatQrSession = null
                wechatQrBitmap = null
                wechatQrStatusText = ""
                statusBanner = false to session.message
            } else {
                val bmp = withContext(Dispatchers.Default) {
                    SolQrCodeUtil.generateQrBitmap(session.qrContentUrl, sizePx = 640)
                }
                wechatQrSession = session
                wechatQrBitmap = bmp
                wechatQrStatusText = "⏳ 等待微信扫一扫…"
            }
        }
    }

    fun startFeishuQr(targetDomain: String = feishuDomain) {
        val reqSeq = feishuQrSeq + 1
        feishuQrSeq = reqSeq
        feishuQrLoading = true
        feishuQrSession = null
        feishuQrBitmap = null
        val domainLabel = if (targetDomain == SolQrConnectorAuthClient.DOMAIN_LARK) "国际版 Lark" else "国内飞书"
        feishuQrStatusText = "正在向${domainLabel}官方申请扫码授权码…"
        statusBanner = null
        scope.launch {
            val session = app.connectorPlugins.qrAuth.beginFeishuQrRegistration(domain = targetDomain)
            if (feishuQrSeq != reqSeq) return@launch
            feishuQrLoading = false
            if (!session.ok) {
                feishuQrSession = null
                feishuQrBitmap = null
                feishuQrStatusText = ""
                statusBanner = false to session.message
            } else {
                val bmp = withContext(Dispatchers.Default) {
                    SolQrCodeUtil.generateQrBitmap(session.verificationUrl, sizePx = 640)
                }
                if (feishuQrSeq != reqSeq) return@launch
                feishuQrSession = session
                feishuQrBitmap = bmp
                feishuQrStatusText = "⏳ 等待${domainLabel}扫码或本机点击授权…"
            }
        }
    }

    // Sync state when sheet opens / clears active QR sessions when sheet closes
    LaunchedEffect(visible) {
        if (visible) {
            val c = app.connectorPlugins.config.value
            wecomWebhook = c.wechat.wecomWebhookUrl
            wechatDefaultContact = c.wechat.defaultContact.ifBlank { "文件传输助手" }
            wechatAutoPush = c.wechat.autoPushViaWecom
            wechatAutoExec = c.wechat.ilinkAutoExecuteMessages
            wechatRemoteCmd = c.wechat.remoteCommandEnabled
            wechatTrustedSender = c.wechat.trustedSender
            wechatCmdPrefix = c.wechat.commandPrefix.ifBlank { "#sol" }

            feishuModeOpenApi = c.resolvedFeishuMode == SolConnectorPluginStore.FEISHU_MODE_OPENAPI
            feishuWebhook = c.feishu.webhookUrl
            feishuSecret = c.feishu.webhookSecret
            feishuAppId = c.feishu.appId
            feishuAppSecret = c.feishu.appSecret
            feishuReceiveId = c.feishu.receiveId
            feishuIdType = c.feishu.receiveIdType.ifBlank { "open_id" }
            feishuAutoPush = c.feishu.autoPushReports
            feishuDomain = if (c.feishu.apiBaseUrl.contains("larksuite", ignoreCase = true)) {
                SolQrConnectorAuthClient.DOMAIN_LARK
            } else {
                SolQrConnectorAuthClient.DOMAIN_FEISHU
            }
            tgBotToken = c.telegram.botToken
            tgChatId = c.telegram.chatId
            tgAutoPush = c.telegram.autoPushReports
            waUseBridge = !c.whatsapp.hasCloudApi && c.whatsapp.hasBridgeWebhook
            waPhoneNumberId = c.whatsapp.phoneNumberId
            waCloudToken = c.whatsapp.accessToken
            waBridgeToken = c.whatsapp.bridgeBearerToken
            waRecipientPhone = c.whatsapp.recipientPhone
            waBridgeUrl = c.whatsapp.webhookBridgeUrl
            waAutoPush = c.whatsapp.autoPushReports
            statusBanner = null
        } else {
            wechatQrSession = null
            feishuQrSession = null
        }
    }

    // Active background poller for WeChat QR login!
    LaunchedEffect(visible, activeTab, wechatQrSession?.qrcode) {
        val sess = wechatQrSession ?: return@LaunchedEffect
        if (!visible || activeTab != 0 || !sess.ok) return@LaunchedEffect
        while (isActive) {
            val poll = app.connectorPlugins.qrAuth.pollWechatQrStatus(sess.qrcode, sess.baseUrl)
            when (poll.state) {
                SolQrConnectorAuthClient.WechatQrState.WAIT -> {
                    wechatQrStatusText = "⏳ 等待微信扫一扫…"
                    delay(800L)
                }
                SolQrConnectorAuthClient.WechatQrState.SCANNED -> {
                    wechatQrScanned = true
                    wechatQrStatusText = "📱 已扫码！请在微信上点击「确认登录」…"
                    delay(800L)
                }
                SolQrConnectorAuthClient.WechatQrState.CONFIRMED -> {
                    app.connectorPlugins.applyWechatQrLogin(poll)
                    app.wechatBridge.syncLifecycle()
                    wechatQrSession = null
                    wechatQrBitmap = null
                    wechatQrScanned = false
                    wechatQrStatusText = ""
                    statusBanner = true to "✓ 微信扫码连接成功！凭据已本机 AES-256 加密保存，实时收发通道已开启。"
                    break
                }
                SolQrConnectorAuthClient.WechatQrState.EXPIRED -> {
                    wechatQrStatusText = "⚠️ 二维码已过期，请点击「刷新二维码」"
                    break
                }
                SolQrConnectorAuthClient.WechatQrState.ERROR -> {
                    wechatQrStatusText = poll.message
                    delay(2_500L)
                }
            }
        }
    }

    // Active background poller for Feishu / Lark QR registration!
    LaunchedEffect(visible, activeTab, feishuQrSession?.deviceCode) {
        val sess = feishuQrSession ?: return@LaunchedEffect
        if (!visible || activeTab != 1 || !sess.ok) return@LaunchedEffect
        var intervalMs = (sess.intervalSec.coerceIn(3, 15)) * 1_000L
        while (isActive) {
            delay(intervalMs)
            val poll = app.connectorPlugins.qrAuth.pollFeishuQrRegistration(
                deviceCode = sess.deviceCode,
                domain = sess.domain,
            )
            when (poll.state) {
                SolQrConnectorAuthClient.FeishuQrState.PENDING -> {
                    feishuQrStatusText = "⏳ 等待飞书确认授权（配对码 ${sess.userCode}）…"
                }
                SolQrConnectorAuthClient.FeishuQrState.SLOW_DOWN -> {
                    intervalMs = (intervalMs + 3_000L).coerceAtMost(20_000L)
                    feishuQrStatusText = "⏳ 正在等待飞书授权确认…"
                }
                SolQrConnectorAuthClient.FeishuQrState.AUTHORIZED -> {
                    app.connectorPlugins.applyFeishuQrLogin(poll)
                    feishuModeOpenApi = true
                    feishuAppId = poll.appId
                    feishuAppSecret = poll.appSecret
                    feishuReceiveId = poll.openId
                    feishuIdType = "open_id"
                    feishuQrSession = null
                    feishuQrBitmap = null
                    feishuQrStatusText = ""
                    statusBanner = true to "✓ 飞书扫码连接成功！已自动签发并加密保存专属应用凭据，正在发送欢迎卡片…"
                    if (poll.openId.isNotBlank()) {
                        val testRes = app.connectorPlugins.testFeishu()
                        statusBanner = testRes.ok to if (testRes.ok) {
                            "✓ 飞书扫码连接成功，欢迎测试卡片已送达你的飞书！"
                        } else {
                            "✓ 飞书已扫码授权成功（${testRes.message}）"
                        }
                    }
                    break
                }
                SolQrConnectorAuthClient.FeishuQrState.DENIED -> {
                    feishuQrStatusText = "已取消飞书授权，可随时重新发起"
                    statusBanner = false to poll.message
                    break
                }
                SolQrConnectorAuthClient.FeishuQrState.EXPIRED -> {
                    feishuQrStatusText = "⚠️ 飞书二维码已过期，请点击「刷新二维码」"
                    break
                }
                SolQrConnectorAuthClient.FeishuQrState.ERROR -> {
                    feishuQrStatusText = poll.message
                    delay(3_000L)
                }
            }
        }
    }

    if (!visible) return

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("sol-connector-plugins-sheet"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.blueContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    DawnGlyph(DawnGlyphKind.SPARK, palette.onBlueContainer, 18.dp)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("全球消息连接插件"),
                        style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        maxLines = 1,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("全球即时通讯直连 · 本机硬件 AES-256 加密存储"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                    )
                }
                Box(
                    Modifier
                        .heightIn(min = 42.dp)
                        .clip(SolShapes.Pill)
                        .background(palette.surfaceHigh)
                        .dawnPressable(onClick = onDismiss, label = "收起", pressedScale = 0.92f)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("收起"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                }
            }

            // 4-Tab Segmented Switcher: 微信 | 飞书 | Telegram | WhatsApp
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surfaceHigh)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PluginTabChip(
                    palette = palette,
                    label = if (cfg.wechatIlinkConnected || cfg.wecomConnected) "微信 ✓" else "微信",
                    dotColor = if (cfg.wechatIlinkConnected || cfg.wecomConnected) palette.green else Color(0xFF07C160),
                    selected = activeTab == 0,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeTab = 0
                        statusBanner = null
                    },
                )
                PluginTabChip(
                    palette = palette,
                    label = if (cfg.feishuConnected) "飞书 ✓" else "飞书",
                    dotColor = if (cfg.feishuConnected) palette.green else Color(0xFF3370FF),
                    selected = activeTab == 1,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeTab = 1
                        statusBanner = null
                    },
                )
                PluginTabChip(
                    palette = palette,
                    label = if (cfg.telegramConnected) "TG ✓" else "Telegram",
                    dotColor = if (cfg.telegramConnected) palette.green else Color(0xFF229ED9),
                    selected = activeTab == 2,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeTab = 2
                        statusBanner = null
                    },
                )
                PluginTabChip(
                    palette = palette,
                    label = if (cfg.whatsappConnected) "WA ✓" else "WhatsApp",
                    dotColor = if (cfg.whatsappConnected) palette.green else Color(0xFF25D366),
                    selected = activeTab == 3,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        activeTab = 3
                        statusBanner = null
                    },
                )
            }

            statusBanner?.let { (ok, msg) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (ok) palette.greenSoft else palette.redSoft)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = msg,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
                        color = if (ok) palette.green else palette.red,
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (activeTab == 0) {
                    // =========================================================================
                    // TAB 0: 微信扫码连接 (Tencent Official iLink QR Protocol)
                    // =========================================================================
                    if (cfg.wechatIlinkConnected && wechatQrSession == null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.greenSoft)
                                .border(1.dp, palette.green.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFF07C160)))
                                Text(
                                    ai.sol.next.i18n.SolLabels.show("微信已扫码连接（官方 iLink 通道）"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.green,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = buildString {
                                    append("绑定标识：").append(cfg.wechat.ilinkBotId.ifBlank { "已授权会话" })
                                    append(" · 实时监听：").append(if (bridgeState.listening) "在线" else "待机")
                                    if (bridgeState.receivedCount > 0) append("（已收 ${bridgeState.receivedCount} 条）")
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink2,
                            )
                            if (cfg.wechat.ilinkUserId.isBlank()) {
                                Text(
                                    ai.sol.next.i18n.SolLabels.show("💡 提示：首次连接后，请在微信里向该机器人发一句「你好」，即可激活主动推送报告通道。"),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
                                    color = palette.amber,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(wechatActionBg)
                                        .dawnPressable(
                                            enabled = !testing,
                                            onClick = {
                                                testing = true
                                                scope.launch {
                                                    val res = app.connectorPlugins.pushToWechatIlink(
                                                        title = "Sol Next 微信扫码连接测试",
                                                        content = "你好！这是来自 Sol Next ${BuildConfig.VERSION_NAME} 的微信直连测试消息，随时可在微信发消息操控手机或接收任务报告。",
                                                    )
                                                    testing = false
                                                    statusBanner = res.ok to res.message
                                                }
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(if (testing) "发送中…" else "发测试消息", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = wechatActionFg)
                                }
                                Box(
                                    Modifier
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.surface)
                                        .border(0.85.dp, palette.border, SolShapes.Pill)
                                        .dawnPressable(onClick = { startWechatQr() }, pressedScale = 0.94f)
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("重新扫码"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink)
                                }
                                Box(
                                    Modifier
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.redSoft)
                                        .dawnPressable(
                                            onClick = {
                                                app.connectorPlugins.disconnectWechatIlink()
                                                app.wechatBridge.syncLifecycle()
                                                statusBanner = true to "已断开微信扫码连接"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("断开"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.red)
                                }
                            }
                        }

                        PluginSwitchRow(
                            palette = palette,
                            title = "微信发消息自动执行任务并回复",
                            subtitle = "你在微信给绑定机器人发指令，手机 Sol Next 自动执行并把完整报告发回微信",
                            checked = wechatAutoExec,
                            onCheckedChange = { next ->
                                wechatAutoExec = next
                                app.connectorPlugins.updateWechat { it.copy(ilinkAutoExecuteMessages = next) }
                            },
                        )
                        PluginSwitchRow(
                            palette = palette,
                            title = "手机任务完成自动推送报告到微信",
                            subtitle = "复杂任务完成后自动发回你的个人微信（或企业微信）",
                            checked = wechatAutoPush,
                            onCheckedChange = { next ->
                                wechatAutoPush = next
                                app.connectorPlugins.updateWechat { it.copy(autoPushViaWecom = next) }
                            },
                        )
                    } else {
                        // Live WeChat QR Scan Card
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(palette.surface)
                                .border(0.9.dp, palette.green.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                ai.sol.next.i18n.SolLabels.show("微信扫一扫 · 一键直连 Sol Next"),
                                style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                color = palette.ink,
                            )
                            Text(
                                ai.sol.next.i18n.SolLabels.show("基于微信官方 iLink 扫码登录协议，免手动填 Token，连上后既可把复杂任务报告秒推回微信，也可直接在微信发消息指挥手机。"),
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.5.sp),
                                color = palette.ink2,
                                textAlign = TextAlign.Center,
                            )

                            val bmp = wechatQrBitmap
                            if (bmp != null && wechatQrSession != null) {
                                Box(
                                    Modifier
                                        .size(216.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color.White)
                                        .border(1.2.dp, if (wechatQrScanned) Color(0xFF07C160) else palette.border, RoundedCornerShape(16.dp))
                                        .padding(10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = ai.sol.next.i18n.SolLabels.show("微信扫码连接二维码"),
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(196.dp),
                                    )
                                }
                                if (wechatQrStatusText.isNotBlank()) {
                                    Text(
                                        text = wechatQrStatusText,
                                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (wechatQrScanned) palette.green else palette.blue,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                                // 1-Phone Killer Button: Save QR to Gallery + Open WeChat!
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .heightIn(min = 44.dp)
                                            .clip(SolShapes.Pill)
                                            .background(wechatActionBg)
                                            .dawnPressable(
                                                onClick = {
                                                    val saved = SolQrCodeUtil.saveQrBitmapToGallery(
                                                        context,
                                                        bmp,
                                                        "SolNext_WeChat_Connect_QR.png",
                                                    )
                                                    val opened = SolQrCodeUtil.launchWechatApp(context)
                                                    val hint = when {
                                                        saved && opened -> "二维码已存相册并打开微信：点右上角「+ → 扫一扫 → 相册」选图确认即可！"
                                                        saved -> "二维码已保存到相册，请打开微信「扫一扫 → 相册」识别确认"
                                                        else -> "请截屏保存此二维码，用微信扫一扫识别"
                                                    }
                                                    runCatching { Toast.makeText(context, hint, Toast.LENGTH_LONG).show() }
                                                    statusBanner = true to hint
                                                },
                                                pressedScale = 0.94f,
                                                strongHaptic = true,
                                            )
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            ai.sol.next.i18n.SolLabels.show("存相册并打开微信扫码"),
                                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = wechatActionFg,
                                        )
                                    }
                                    Box(
                                        Modifier
                                            .heightIn(min = 44.dp)
                                            .clip(SolShapes.Pill)
                                            .background(palette.surfaceHigh)
                                            .dawnPressable(onClick = { startWechatQr() }, pressedScale = 0.94f)
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(ai.sol.next.i18n.SolLabels.show("刷新"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                                    }
                                }
                            } else {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(SolShapes.Pill)
                                        .background(wechatActionBg)
                                        .dawnPressable(
                                            enabled = !wechatQrLoading,
                                            onClick = { startWechatQr() },
                                            pressedScale = 0.95f,
                                            strongHaptic = true,
                                        )
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (wechatQrLoading) "正在生成微信官方二维码…" else "立即生成微信连接二维码",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = wechatActionFg,
                                    )
                                }
                            }
                        }
                    }

                    // Collapsible Advanced WeCom Webhook & Personal WeChat Local Bridge
                    AdvancedToggleRow(
                        palette = palette,
                        title = "高级设置：企业微信 Webhook / 个人微信联系人 / 相册导码",
                        expanded = wechatShowAdvanced,
                        onToggle = { wechatShowAdvanced = !wechatShowAdvanced },
                    )
                    AnimatedVisibility(
                        visible = wechatShowAdvanced,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .clip(SolShapes.Pill)
                                    .background(palette.greenSoft)
                                    .dawnPressable(onClick = { pickQrImageLauncher.launch("image/*") }, pressedScale = 0.95f)
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("📷 从相册识别企业微信 Webhook 二维码"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.green)
                            }
                            ConnectorTextField(
                                palette = palette,
                                value = wecomWebhook,
                                onValueChange = { wecomWebhook = it },
                                label = "企业微信机器人 Webhook（可选，0界面秒推）",
                                singleLine = true,
                                password = true,
                            )
                            ConnectorTextField(
                                palette = palette,
                                value = wechatDefaultContact,
                                onValueChange = { wechatDefaultContact = it },
                                label = "个人微信默认发送联系人（如：文件传输助手）",
                                singleLine = true,
                            )
                            PluginSwitchRow(
                                palette = palette,
                                title = "微信通知远程指令触发（实验）",
                                subtitle = "默认关闭；仅接受下方信任联系人发来的前缀指令",
                                checked = wechatRemoteCmd,
                                onCheckedChange = { wechatRemoteCmd = it },
                            )
                            if (wechatRemoteCmd) {
                                ConnectorTextField(
                                    palette = palette,
                                    value = wechatTrustedSender,
                                    onValueChange = { wechatTrustedSender = it },
                                    label = "信任联系人昵称（精确匹配）",
                                    singleLine = true,
                                )
                                ConnectorTextField(
                                    palette = palette,
                                    value = wechatCmdPrefix,
                                    onValueChange = { wechatCmdPrefix = it },
                                    label = "触发前缀（默认 #sol）",
                                    singleLine = true,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.greenSoft)
                                        .dawnPressable(
                                            enabled = !testing,
                                            onClick = {
                                                app.connectorPlugins.updateWechat {
                                                    it.copy(
                                                        enabled = true,
                                                        wecomWebhookUrl = wecomWebhook.trim(),
                                                        defaultContact = wechatDefaultContact.trim().ifBlank { "文件传输助手" },
                                                        autoPushViaWecom = wechatAutoPush,
                                                        trustedSender = wechatTrustedSender.trim(),
                                                        commandPrefix = wechatCmdPrefix.trim().ifBlank { "#sol" },
                                                        remoteCommandEnabled = wechatRemoteCmd,
                                                    )
                                                }
                                                testing = true
                                                scope.launch {
                                                    val res = app.connectorPlugins.testWecom()
                                                    testing = false
                                                    statusBanner = res.ok to res.message
                                                }
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(if (testing) "测试中…" else "测试企微 Webhook", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.green)
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .clip(SolShapes.Pill)
                                        .background(wechatActionBg)
                                        .dawnPressable(
                                            onClick = {
                                                app.connectorPlugins.updateWechat {
                                                    it.copy(
                                                        enabled = true,
                                                        wecomWebhookUrl = wecomWebhook.trim(),
                                                        defaultContact = wechatDefaultContact.trim().ifBlank { "文件传输助手" },
                                                        autoPushViaWecom = wechatAutoPush,
                                                        trustedSender = wechatTrustedSender.trim(),
                                                        commandPrefix = wechatCmdPrefix.trim().ifBlank { "#sol" },
                                                        remoteCommandEnabled = wechatRemoteCmd,
                                                    )
                                                }
                                                statusBanner = true to "✓ 微信/企微高级设置已加密保存"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("保存设置"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = wechatActionFg)
                                }
                            }
                        }
                    }
                } else if (activeTab == 1) {
                    // =========================================================================
                    // TAB 1: 飞书扫码连接 (Official Feishu / Lark Device-Registration QR Flow)
                    // =========================================================================
                    if (cfg.feishuQrConnected && feishuQrSession == null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.blueContainer.copy(alpha = if (palette.isDark) 0.45f else 0.72f))
                                .border(1.dp, palette.blue.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(9.dp).clip(CircleShape).background(palette.blue))
                                Text(
                                    ai.sol.next.i18n.SolLabels.show("飞书已扫码授权连接"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.blue,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = "应用 ID：${cfg.feishu.appId.take(18)} · 接收标识：${cfg.feishu.receiveId.ifBlank { "待填写" }.take(18)}",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink2,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.blue)
                                        .dawnPressable(
                                            enabled = !testing,
                                            onClick = {
                                                testing = true
                                                scope.launch {
                                                    val res = app.connectorPlugins.testFeishu()
                                                    testing = false
                                                    statusBanner = res.ok to res.message
                                                }
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(if (testing) "测试中…" else "发测试卡片", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlue)
                                }
                                Box(
                                    Modifier
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.surface)
                                        .border(0.85.dp, palette.border, SolShapes.Pill)
                                        .dawnPressable(onClick = { startFeishuQr() }, pressedScale = 0.94f)
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("重新扫码"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink)
                                }
                                Box(
                                    Modifier
                                        .heightIn(min = 42.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.redSoft)
                                        .dawnPressable(
                                            onClick = {
                                                app.connectorPlugins.disconnectFeishuQr()
                                                statusBanner = true to "已断开飞书扫码授权连接"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("断开"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.red)
                                }
                            }
                        }

                        PluginSwitchRow(
                            palette = palette,
                            title = "任务完成自动推送报告到飞书",
                            subtitle = "复杂任务完成后自动将完整 Markdown 卡片推送至飞书",
                            checked = feishuAutoPush,
                            onCheckedChange = { next ->
                                feishuAutoPush = next
                                app.connectorPlugins.updateFeishu { it.copy(autoPushReports = next) }
                            },
                        )
                    } else {
                        // Live Feishu / Lark Official QR Registration Card
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(palette.surface)
                                .border(0.9.dp, palette.blue.copy(alpha = 0.30f), RoundedCornerShape(20.dp))
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                ai.sol.next.i18n.SolLabels.show("飞书扫一扫 · 零配置自动创建并绑定机器人"),
                                style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                color = palette.ink,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                ai.sol.next.i18n.SolLabels.show("基于飞书官方 OAuth 扫码注册协议：扫码或点击「本机一键打开飞书授权」点同意后，自动签发专属 App ID / Secret 与你的接收身份，全程零复制粘贴！"),
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.5.sp),
                                color = palette.ink2,
                                textAlign = TextAlign.Center,
                            )

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ModeSelectPill(palette, "国内飞书 (feishu.cn)", feishuDomain == SolQrConnectorAuthClient.DOMAIN_FEISHU, Modifier.weight(1f)) {
                                    if (feishuDomain != SolQrConnectorAuthClient.DOMAIN_FEISHU) {
                                        feishuDomain = SolQrConnectorAuthClient.DOMAIN_FEISHU
                                        if (feishuQrSession != null || feishuQrBitmap != null || feishuQrLoading) {
                                            startFeishuQr(SolQrConnectorAuthClient.DOMAIN_FEISHU)
                                        }
                                    }
                                }
                                ModeSelectPill(palette, "国际版 Lark", feishuDomain == SolQrConnectorAuthClient.DOMAIN_LARK, Modifier.weight(1f)) {
                                    if (feishuDomain != SolQrConnectorAuthClient.DOMAIN_LARK) {
                                        feishuDomain = SolQrConnectorAuthClient.DOMAIN_LARK
                                        if (feishuQrSession != null || feishuQrBitmap != null || feishuQrLoading) {
                                            startFeishuQr(SolQrConnectorAuthClient.DOMAIN_LARK)
                                        }
                                    }
                                }
                            }

                            val bmp = feishuQrBitmap
                            val sess = feishuQrSession
                            if (bmp != null && sess != null) {
                                Box(
                                    Modifier
                                        .size(216.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color.White)
                                        .border(1.2.dp, palette.blue.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                                        .padding(10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = ai.sol.next.i18n.SolLabels.show("飞书扫码授权二维码"),
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(196.dp),
                                    )
                                }
                                if (sess.userCode.isNotBlank()) {
                                    Text(
                                        text = "安全配对码：${sess.userCode}",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp, fontFeatureSettings = "tnum"),
                                        color = palette.blue,
                                    )
                                }
                                if (feishuQrStatusText.isNotBlank()) {
                                    Text(
                                        text = feishuQrStatusText,
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                        color = palette.ink2,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                                // 1-Phone Killer Button: Open Feishu Authorization URL directly on this phone!
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 46.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.blue)
                                        .dawnPressable(
                                            onClick = {
                                                val ok = SolQrCodeUtil.openAuthorizationUrl(context, sess.verificationUrl)
                                                if (!ok) {
                                                    statusBanner = false to "无法直接打开链接，请保存二维码到相册用飞书扫一扫"
                                                }
                                            },
                                            pressedScale = 0.95f,
                                            strongHaptic = true,
                                        )
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        ai.sol.next.i18n.SolLabels.show("本机一键打开飞书确认授权"),
                                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                        color = palette.onBlue,
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .heightIn(min = 42.dp)
                                            .clip(SolShapes.Pill)
                                            .background(palette.blueContainer)
                                            .dawnPressable(
                                                onClick = {
                                                    val saved = SolQrCodeUtil.saveQrBitmapToGallery(
                                                        context,
                                                        bmp,
                                                        "SolNext_Feishu_Connect_QR.png",
                                                    )
                                                    val msg = if (saved) "飞书授权二维码已保存到相册，打开飞书「扫一扫 → 相册」即可确认" else "保存失败，请直接截屏"
                                                    runCatching { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                                                    statusBanner = saved to msg
                                                },
                                                pressedScale = 0.94f,
                                            )
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(ai.sol.next.i18n.SolLabels.show("存相册给飞书扫"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlueContainer)
                                    }
                                    Box(
                                        Modifier
                                            .heightIn(min = 42.dp)
                                            .clip(SolShapes.Pill)
                                            .background(palette.surfaceHigh)
                                            .dawnPressable(onClick = { startFeishuQr() }, pressedScale = 0.94f)
                                            .padding(horizontal = 14.dp, vertical = 9.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(ai.sol.next.i18n.SolLabels.show("刷新"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                                    }
                                }
                            } else {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.blue)
                                        .dawnPressable(
                                            enabled = !feishuQrLoading,
                                            onClick = { startFeishuQr() },
                                            pressedScale = 0.95f,
                                            strongHaptic = true,
                                        )
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (feishuQrLoading) "正在生成飞书官方授权二维码…" else "立即生成飞书扫码授权码",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.onBlue,
                                    )
                                }
                            }
                        }
                    }

                    // Collapsible Advanced Feishu Webhook / Manual App / Gallery QR Import
                    AdvancedToggleRow(
                        palette = palette,
                        title = "高级设置：手动填写群机器人 Webhook / 自建应用 / 相册导码",
                        expanded = feishuShowAdvanced,
                        onToggle = { feishuShowAdvanced = !feishuShowAdvanced },
                    )
                    AnimatedVisibility(
                        visible = feishuShowAdvanced,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .clip(SolShapes.Pill)
                                    .background(palette.blueContainer)
                                    .dawnPressable(onClick = { pickQrImageLauncher.launch("image/*") }, pressedScale = 0.95f)
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("📷 从相册识别飞书 Webhook 二维码"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlueContainer)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ModeSelectPill(palette, "群机器人 Webhook", !feishuModeOpenApi, Modifier.weight(1f)) { feishuModeOpenApi = false }
                                ModeSelectPill(palette, "开放平台自建应用", feishuModeOpenApi, Modifier.weight(1f)) { feishuModeOpenApi = true }
                            }
                            if (!feishuModeOpenApi) {
                                ConnectorTextField(
                                    palette = palette,
                                    value = feishuWebhook,
                                    onValueChange = { feishuWebhook = it },
                                    label = "飞书 Webhook 地址 (https://open.feishu.cn/...)",
                                    singleLine = true,
                                )
                                ConnectorTextField(
                                    palette = palette,
                                    value = feishuSecret,
                                    onValueChange = { feishuSecret = it },
                                    label = "签名校验密钥 Secret（可选）",
                                    singleLine = true,
                                    password = true,
                                )
                            } else {
                                ConnectorTextField(palette = palette, value = feishuAppId, onValueChange = { feishuAppId = it }, label = "飞书 App ID (cli_xxx)", singleLine = true)
                                ConnectorTextField(palette = palette, value = feishuAppSecret, onValueChange = { feishuAppSecret = it }, label = "飞书 App Secret", singleLine = true, password = true)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ModeSelectPill(palette, "个人私聊 (open_id)", feishuIdType == "open_id", Modifier.weight(1f)) {
                                        feishuIdType = "open_id"
                                    }
                                    ModeSelectPill(palette, "群聊会话 (chat_id)", feishuIdType == "chat_id", Modifier.weight(1f)) {
                                        feishuIdType = "chat_id"
                                    }
                                }
                                ConnectorTextField(
                                    palette = palette,
                                    value = feishuReceiveId,
                                    onValueChange = { rawId ->
                                        feishuReceiveId = rawId
                                        val trimmedId = rawId.trim()
                                        if (trimmedId.startsWith("oc_", ignoreCase = true)) {
                                            feishuIdType = "chat_id"
                                        } else if (trimmedId.startsWith("ou_", ignoreCase = true)) {
                                            feishuIdType = "open_id"
                                        }
                                    },
                                    label = if (feishuIdType == "chat_id") "群聊会话 ID (chat_id，如 oc_xxx)" else "接收用户 ID (open_id，如 ou_xxx)",
                                    singleLine = true,
                                )
                            }
                            PluginSwitchRow(
                                palette = palette,
                                title = "任务完成自动推送到飞书",
                                subtitle = "复杂任务执行完毕后自动发送卡片至飞书",
                                checked = feishuAutoPush,
                                onCheckedChange = { feishuAutoPush = it },
                            )
                            fun persistFeishuAdvancedConfig() {
                                val resolvedBaseUrl = if (feishuDomain == SolQrConnectorAuthClient.DOMAIN_LARK) {
                                    "https://open.larksuite.com"
                                } else {
                                    "https://open.feishu.cn"
                                }
                                val effectiveReceiveId = feishuReceiveId.trim()
                                val effectiveIdType = when {
                                    feishuIdType == "chat_id" || effectiveReceiveId.startsWith("oc_", ignoreCase = true) -> "chat_id"
                                    else -> "open_id"
                                }
                                feishuIdType = effectiveIdType
                                val selectedMode = if (feishuModeOpenApi) {
                                    SolConnectorPluginStore.FEISHU_MODE_OPENAPI
                                } else {
                                    SolConnectorPluginStore.FEISHU_MODE_WEBHOOK
                                }
                                app.connectorPlugins.updateFeishu {
                                    it.copy(
                                        enabled = true,
                                        webhookUrl = feishuWebhook.trim(),
                                        webhookSecret = feishuSecret.trim(),
                                        appId = feishuAppId.trim(),
                                        appSecret = feishuAppSecret.trim(),
                                        receiveId = effectiveReceiveId,
                                        receiveIdType = effectiveIdType,
                                        apiBaseUrl = resolvedBaseUrl,
                                        autoPushReports = feishuAutoPush,
                                    )
                                }
                                app.connectorPlugins.setFeishuTransportMode(selectedMode)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.blueContainer)
                                        .dawnPressable(
                                            enabled = !testing,
                                            onClick = {
                                                persistFeishuAdvancedConfig()
                                                testing = true
                                                scope.launch {
                                                    val res = app.connectorPlugins.testFeishu()
                                                    testing = false
                                                    statusBanner = res.ok to res.message
                                                }
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(if (testing) "测试中…" else "一键测试飞书", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlueContainer)
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.blue)
                                        .dawnPressable(
                                            onClick = {
                                                persistFeishuAdvancedConfig()
                                                statusBanner = true to "✓ 飞书高级配置已通过 AES-256 加密保存"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("保存设置"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlue)
                                }
                            }
                        }
                    }
                } else if (activeTab == 2) {
                    // =========================================================================
                    // TAB 2: Telegram Bot 直连 (Official Telegram Bot API)
                    // =========================================================================
                    val tgTintBg = if (palette.isDark) Color(0xFF132634) else Color(0xFFEAF7FD)
                    val tgTintFg = if (palette.isDark) Color(0xFF67C9F5) else Color(0xFF1476A6)
                    if (cfg.telegramConnected) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(tgTintBg)
                                .border(1.dp, Color(0xFF229ED9).copy(alpha = 0.42f), RoundedCornerShape(18.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFF229ED9)))
                                Text(
                                    ai.sol.next.i18n.SolLabels.show("Telegram Bot 已直连"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = tgTintFg,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.redSoft)
                                        .dawnPressable(
                                            onClick = {
                                                app.connectorPlugins.clearTelegram()
                                                tgBotToken = ""
                                                tgChatId = ""
                                                statusBanner = true to "已断开 Telegram Bot 连接"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("断开"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.red)
                                }
                            }
                            Text(
                                text = "Chat ID：${cfg.telegram.chatId} · 官方 api.telegram.org HTTPS 加密通道",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink2,
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(palette.surface)
                            .border(0.9.dp, Color(0xFF229ED9).copy(alpha = 0.32f), RoundedCornerShape(20.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("Telegram Bot API 官方直连"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            ai.sol.next.i18n.SolLabels.show("在 Telegram 搜索 @BotFather 发送 /newbot 获取 Bot Token；向机器人发一条消息后，可通过 @userinfobot 获取你的 Chat ID。配置后支持实时推送任务报告与对话摘要。"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
                            color = palette.ink2,
                        )
                        ConnectorTextField(
                            palette = palette,
                            value = tgBotToken,
                            onValueChange = { tgBotToken = it },
                            label = "Telegram Bot Token (123456:ABC-DEF...)",
                            singleLine = true,
                            password = true,
                        )
                        ConnectorTextField(
                            palette = palette,
                            value = tgChatId,
                            onValueChange = { tgChatId = it },
                            label = "接收 Chat ID（个人数字 ID 或 -100 群组 ID）",
                            singleLine = true,
                        )
                        PluginSwitchRow(
                            palette = palette,
                            title = "任务完成自动推送报告到 Telegram",
                            subtitle = "复杂任务完成后自动推送完整报告至你的 Telegram 会话",
                            checked = tgAutoPush,
                            onCheckedChange = { tgAutoPush = it },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                                    .clip(SolShapes.Pill)
                                    .background(tgTintBg)
                                    .dawnPressable(
                                        enabled = !testing,
                                        onClick = {
                                            app.connectorPlugins.updateTelegram {
                                                it.copy(
                                                    enabled = true,
                                                    botToken = tgBotToken.trim(),
                                                    chatId = tgChatId.trim(),
                                                    autoPushReports = tgAutoPush,
                                                )
                                            }
                                            testing = true
                                            scope.launch {
                                                val res = app.connectorPlugins.testTelegram()
                                                testing = false
                                                statusBanner = res.ok to res.message
                                            }
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(if (testing) "测试中…" else "一键测试 TG", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = tgTintFg)
                            }
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                                    .clip(SolShapes.Pill)
                                    .background(Color(0xFF229ED9))
                                    .dawnPressable(
                                        onClick = {
                                            app.connectorPlugins.updateTelegram {
                                                it.copy(
                                                    enabled = true,
                                                    botToken = tgBotToken.trim(),
                                                    chatId = tgChatId.trim(),
                                                    autoPushReports = tgAutoPush,
                                                )
                                            }
                                            statusBanner = true to "✓ Telegram 连接配置已通过 AES-256 加密保存"
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("保存设置"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                            }
                        }
                    }
                } else {
                    // =========================================================================
                    // TAB 3: WhatsApp 直连 (Meta Official Cloud API / HTTPS Bridge Webhook)
                    // =========================================================================
                    if (cfg.whatsappConnected) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.greenSoft)
                                .border(1.dp, palette.green.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFF25D366)))
                                Text(
                                    ai.sol.next.i18n.SolLabels.show("WhatsApp 已直连"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.green,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.redSoft)
                                        .dawnPressable(
                                            onClick = {
                                                app.connectorPlugins.clearWhatsapp()
                                                waPhoneNumberId = ""
                                                waCloudToken = ""
                                                waBridgeToken = ""
                                                waRecipientPhone = ""
                                                waBridgeUrl = ""
                                                statusBanner = true to "已断开 WhatsApp 连接"
                                            },
                                            pressedScale = 0.94f,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("断开"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.red)
                                }
                            }
                            Text(
                                text = if (cfg.whatsapp.hasCloudApi) {
                                    "Meta Cloud API · 接收号码：+${cfg.whatsapp.recipientPhone.removePrefix("+")}"
                                } else {
                                    "自建 HTTPS Bridge · 已启用"
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink2,
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(palette.surface)
                            .border(0.9.dp, palette.green.copy(alpha = 0.32f), RoundedCornerShape(20.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("WhatsApp 官方 Cloud API / Bridge 直连"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            ai.sol.next.i18n.SolLabels.show("支持 Meta 官方 WhatsApp Business Cloud API（graph.facebook.com）或自建 HTTPS Webhook / WAHA（/api/sendText）Bridge。两种模式凭据严格隔离，切换 Bridge 绝不回传 Meta Cloud API Token，且完整保留 JID（@c.us / @g.us）。"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
                            color = palette.ink2,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ModeSelectPill(palette, "官方 Cloud API", !waUseBridge, Modifier.weight(1f)) { waUseBridge = false }
                            ModeSelectPill(palette, "Webhook / WAHA Bridge", waUseBridge, Modifier.weight(1f)) { waUseBridge = true }
                        }
                        if (!waUseBridge) {
                            ConnectorTextField(
                                palette = palette,
                                value = waPhoneNumberId,
                                onValueChange = { waPhoneNumberId = it },
                                label = "Meta Phone Number ID",
                                singleLine = true,
                            )
                            ConnectorTextField(
                                palette = palette,
                                value = waCloudToken,
                                onValueChange = { waCloudToken = it },
                                label = "Meta Permanent Access Token（仅 Cloud API 使用）",
                                singleLine = true,
                                password = true,
                            )
                            ConnectorTextField(
                                palette = palette,
                                value = waRecipientPhone,
                                onValueChange = { waRecipientPhone = it },
                                label = "接收手机号（含国际区号，如 8613800138000 / 14155550199）",
                                singleLine = true,
                            )
                        } else {
                            ConnectorTextField(
                                palette = palette,
                                value = waBridgeUrl,
                                onValueChange = { waBridgeUrl = it },
                                label = "自定义 Webhook 或 WAHA 地址（如 https://host/api/sendText）",
                                singleLine = true,
                            )
                            ConnectorTextField(
                                palette = palette,
                                value = waBridgeToken,
                                onValueChange = { waBridgeToken = it },
                                label = "Bridge Bearer Token / WAHA API Key（选填，独立保存）",
                                singleLine = true,
                                password = true,
                            )
                            ConnectorTextField(
                                palette = palette,
                                value = waRecipientPhone,
                                onValueChange = { waRecipientPhone = it },
                                label = "目标手机号或完整 JID（保留 @c.us / @g.us，如 8613800138000@c.us）",
                                singleLine = true,
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("协议说明：填写 /api/sendText 将按 WAHA 契约发送 {chatId, text, session} + X-Api-Key；其他 HTTPS 地址按自定义 Webhook 发送 {to, chatId, title, text} + Bearer，并完整保留 @c.us / @g.us JID。"),
                                style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 16.sp),
                                color = palette.ink2,
                            )
                        }
                        PluginSwitchRow(
                            palette = palette,
                            title = "任务完成自动推送报告到 WhatsApp",
                            subtitle = "复杂任务完成后自动推送结果至你的 WhatsApp",
                            checked = waAutoPush,
                            onCheckedChange = { waAutoPush = it },
                        )
                        fun persistWhatsapp() {
                            app.connectorPlugins.updateWhatsapp {
                                it.copy(
                                    enabled = true,
                                    phoneNumberId = if (waUseBridge) "" else waPhoneNumberId.trim(),
                                    accessToken = if (waUseBridge) "" else waCloudToken.trim(),
                                    bridgeBearerToken = if (waUseBridge) waBridgeToken.trim() else "",
                                    recipientPhone = waRecipientPhone.trim(),
                                    webhookBridgeUrl = if (waUseBridge) waBridgeUrl.trim() else "",
                                    autoPushReports = waAutoPush,
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                                    .clip(SolShapes.Pill)
                                    .background(palette.greenSoft)
                                    .dawnPressable(
                                        enabled = !testing,
                                        onClick = {
                                            persistWhatsapp()
                                            testing = true
                                            scope.launch {
                                                val res = app.connectorPlugins.testWhatsapp()
                                                testing = false
                                                statusBanner = res.ok to res.message
                                            }
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(if (testing) "测试中…" else "一键测试 WA", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.green)
                            }
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                                    .clip(SolShapes.Pill)
                                    .background(whatsappActionBg)
                                    .dawnPressable(
                                        onClick = {
                                            persistWhatsapp()
                                            statusBanner = true to "✓ WhatsApp 连接配置已通过 AES-256 加密保存"
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("保存设置"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = whatsappActionFg)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun ConnectorTextField(
    palette: OrbitPalette,
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    singleLine: Boolean = true,
    password: Boolean = false,
) {
    var revealed by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = SolType.Micro.copy(fontSize = 12.sp)) },
        singleLine = singleLine,
        visualTransformation = if (password && !revealed) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
        ),
        trailingIcon = if (password) {
            {
                TextButton(onClick = { revealed = !revealed }) {
                    Text(
                        text = if (revealed) "隐藏" else "显示",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                    )
                }
            }
        } else null,
        shape = RoundedCornerShape(14.dp),
        textStyle = SolType.Body.copy(fontSize = 14.sp, color = palette.ink),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = palette.blue,
            unfocusedBorderColor = palette.border,
            focusedLabelColor = palette.blue,
            unfocusedLabelColor = palette.ink3,
            cursorColor = palette.blue,
            focusedContainerColor = if (palette.isDark) palette.surfaceHigh else Color.White,
            unfocusedContainerColor = if (palette.isDark) palette.surfaceHigh.copy(alpha = 0.72f) else palette.surfaceHigh,
            focusedTextColor = palette.ink,
            unfocusedTextColor = palette.ink,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AdvancedToggleRow(
    palette: OrbitPalette,
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surfaceHigh)
            .clickable(onClick = onToggle)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = palette.ink2,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (expanded) "收起 ▴" else "展开 ▾",
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = palette.blue,
        )
    }
}

@Composable
private fun PluginTabChip(
    palette: OrbitPalette,
    label: String,
    dotColor: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) (if (palette.isDark) palette.surface else Color.White) else Color.Transparent)
            .border(
                width = if (selected) 0.8.dp else 0.dp,
                color = if (selected) palette.border else Color.Transparent,
                shape = RoundedCornerShape(12.dp),
            )
            .dawnPressable(onClick = onClick, pressedScale = 0.96f)
            .padding(horizontal = 4.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.size(4.dp))
        Text(
            text = label,
            style = SolType.BodyStrong.copy(
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected) palette.ink else palette.ink2,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ModeSelectPill(
    palette: OrbitPalette,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .heightIn(min = 38.dp)
            .clip(SolShapes.Pill)
            .background(if (selected) palette.blueContainer else palette.surfaceHigh)
            .border(
                width = 0.85.dp,
                color = if (selected) palette.blue.copy(alpha = 0.40f) else Color.Transparent,
                shape = SolShapes.Pill,
            )
            .dawnPressable(onClick = onClick, pressedScale = 0.95f)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = if (selected) palette.onBlueContainer else palette.ink2,
        )
    }
}

@Composable
private fun PluginSwitchRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface)
            .border(0.85.dp, palette.border, RoundedCornerShape(16.dp))
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink)
            Text(subtitle, style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp), color = palette.ink3)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onBlue,
                checkedTrackColor = palette.blue,
                uncheckedThumbColor = if (palette.isDark) palette.ink2 else Color.White,
                uncheckedTrackColor = palette.surfaceHigh,
                uncheckedBorderColor = palette.border,
            ),
        )
    }
}
