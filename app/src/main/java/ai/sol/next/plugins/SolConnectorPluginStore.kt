/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.plugins

import ai.sol.next.BuildConfig

import ai.sol.next.core.plugins.SolConnectorPluginClient
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/**
 * Hardware-backed AES-256-GCM encrypted on-device store for Sol Next's **WeChat (`连接微信`)**
 * and **Feishu (`连接飞书`)** Connector Plugins.
 *
 * Security guarantees:
 *  - Every webhook URL, Feishu signature secret, and Feishu OpenAPI `appSecret` is encrypted via
 *    [SolLocalCipher] (Android KeyStore AES-256-GCM) and NEVER written to plaintext SharedPreferences or logs.
 *  - Never transmits credentials anywhere other than the user-configured official Feishu / WeCom API endpoint.
 */
class SolConnectorPluginStore(
    context: Context,
    private val client: SolConnectorPluginClient = SolConnectorPluginClient(),
    val qrAuth: ai.sol.next.core.plugins.SolQrConnectorAuthClient = ai.sol.next.core.plugins.SolQrConnectorAuthClient(),
) {
    @Serializable
    data class ConnectorConfig(
        val version: Int = 4,
        val feishu: SolConnectorPluginClient.FeishuConfig = SolConnectorPluginClient.FeishuConfig(),
        /** User-selected active Feishu transport (`"openapi"` | `"webhook"` | `""` auto). */
        val feishuTransportMode: String = "",
        val wechat: SolConnectorPluginClient.WechatConfig = SolConnectorPluginClient.WechatConfig(),
        val telegram: SolConnectorPluginClient.TelegramConfig = SolConnectorPluginClient.TelegramConfig(),
        val whatsapp: SolConnectorPluginClient.WhatsappConfig = SolConnectorPluginClient.WhatsappConfig(),
    ) {
        val resolvedFeishuMode: String
            get() = when (feishuTransportMode.trim().lowercase(Locale.ROOT)) {
                FEISHU_MODE_OPENAPI -> when {
                    feishu.hasOpenApi || feishu.hasQrAppCredentials -> FEISHU_MODE_OPENAPI
                    feishu.hasWebhook -> FEISHU_MODE_WEBHOOK
                    else -> FEISHU_MODE_OPENAPI
                }
                FEISHU_MODE_WEBHOOK -> when {
                    feishu.hasWebhook -> FEISHU_MODE_WEBHOOK
                    feishu.hasOpenApi || feishu.hasQrAppCredentials -> FEISHU_MODE_OPENAPI
                    else -> FEISHU_MODE_WEBHOOK
                }
                else -> when {
                    feishu.qrConnectedAtMs > 0L && (feishu.hasOpenApi || feishu.hasQrAppCredentials) -> FEISHU_MODE_OPENAPI
                    feishu.hasWebhook -> FEISHU_MODE_WEBHOOK
                    feishu.hasOpenApi || feishu.hasQrAppCredentials -> FEISHU_MODE_OPENAPI
                    else -> ""
                }
            }
        val feishuConnected: Boolean get() = feishu.isReady
        val feishuQrConnected: Boolean get() = feishu.enabled && feishu.hasQrAppCredentials
        val wechatIlinkConnected: Boolean get() = wechat.enabled && wechat.hasIlinkSession
        val wecomConnected: Boolean get() = wechat.enabled && wechat.hasWecomWebhook
        val wechatConnected: Boolean get() = wechat.isReady
        val telegramConnected: Boolean get() = telegram.isReady
        val whatsappConnected: Boolean get() = whatsapp.isReady
        val connectedCount: Int
            get() = (if (feishuConnected) 1 else 0) +
                (if (wechatConnected) 1 else 0) +
                (if (telegramConnected) 1 else 0) +
                (if (whatsappConnected) 1 else 0)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val cipher = SolLocalCipher("sol_connector_plugins_aes256_v1")
    private val storeFile = File(File(context.applicationContext.filesDir, "plugins"), "connectors_v1.enc")
    private val lock = Any()

    @Volatile
    var loadFailed: Boolean = false
        private set

    private val _keyStoreLocked = MutableStateFlow(false)
    val keyStoreLocked: StateFlow<Boolean> = _keyStoreLocked.asStateFlow()

    private val _config = MutableStateFlow(ConnectorConfig())
    val config: StateFlow<ConnectorConfig> = _config.asStateFlow()

    init {
        load()
    }

    fun updateFeishu(transform: (SolConnectorPluginClient.FeishuConfig) -> SolConnectorPluginClient.FeishuConfig) {
        updateFeishuInternal(modeOverride = null, transform = transform)
    }

    fun setFeishuTransportMode(mode: String) {
        val normalized = normalizeFeishuMode(mode)
        synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) return
            val next = _config.value.copy(feishuTransportMode = normalized)
            if (saveLocked(next)) {
                _config.value = next
            }
        }
    }

    private fun updateFeishuInternal(
        modeOverride: String?,
        transform: (SolConnectorPluginClient.FeishuConfig) -> SolConnectorPluginClient.FeishuConfig,
    ) {
        synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) return
            val cur = _config.value
            val prevFeishu = cur.feishu
            val nextFeishu = transform(prevFeishu)
            val webhookChanged = nextFeishu.webhookUrl.trim() != prevFeishu.webhookUrl.trim() ||
                nextFeishu.webhookSecret.trim() != prevFeishu.webhookSecret.trim()
            val openApiChanged = nextFeishu.appId.trim() != prevFeishu.appId.trim() ||
                nextFeishu.appSecret.trim() != prevFeishu.appSecret.trim() ||
                nextFeishu.receiveId.trim() != prevFeishu.receiveId.trim() ||
                nextFeishu.qrConnectedAtMs != prevFeishu.qrConnectedAtMs
            val hasOpenApiCreds = nextFeishu.hasOpenApi || nextFeishu.hasQrAppCredentials
            val nextMode = when {
                modeOverride != null -> normalizeFeishuMode(modeOverride)
                !nextFeishu.hasWebhook && !hasOpenApiCreds -> ""
                !nextFeishu.hasWebhook && hasOpenApiCreds -> FEISHU_MODE_OPENAPI
                nextFeishu.hasWebhook && !hasOpenApiCreds -> FEISHU_MODE_WEBHOOK
                webhookChanged && !openApiChanged -> FEISHU_MODE_WEBHOOK
                openApiChanged && !webhookChanged -> FEISHU_MODE_OPENAPI
                nextFeishu.qrConnectedAtMs > prevFeishu.qrConnectedAtMs -> FEISHU_MODE_OPENAPI
                else -> cur.feishuTransportMode
            }
            val next = cur.copy(feishu = nextFeishu, feishuTransportMode = nextMode)
            if (saveLocked(next)) {
                _config.value = next
            }
        }
    }

    fun updateWechat(transform: (SolConnectorPluginClient.WechatConfig) -> SolConnectorPluginClient.WechatConfig) {
        synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) return
            val next = _config.value.copy(wechat = transform(_config.value.wechat))
            if (saveLocked(next)) {
                _config.value = next
            }
        }
    }

    fun clearFeishu() {
        updateFeishuInternal(modeOverride = "") { SolConnectorPluginClient.FeishuConfig() }
    }

    fun clearWechat() {
        updateWechat { SolConnectorPluginClient.WechatConfig() }
    }

    fun updateTelegram(transform: (SolConnectorPluginClient.TelegramConfig) -> SolConnectorPluginClient.TelegramConfig) {
        synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) return
            val next = _config.value.copy(telegram = transform(_config.value.telegram))
            if (saveLocked(next)) {
                _config.value = next
            }
        }
    }

    fun updateWhatsapp(transform: (SolConnectorPluginClient.WhatsappConfig) -> SolConnectorPluginClient.WhatsappConfig) {
        synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) return
            val next = _config.value.copy(whatsapp = transform(_config.value.whatsapp))
            if (saveLocked(next)) {
                _config.value = next
            }
        }
    }

    fun clearTelegram() {
        updateTelegram { SolConnectorPluginClient.TelegramConfig() }
    }

    fun clearWhatsapp() {
        updateWhatsapp { SolConnectorPluginClient.WhatsappConfig() }
    }

    /** Persists encrypted credentials obtained from Tencent official WeChat iLink QR confirmation. */
    fun applyWechatQrLogin(res: ai.sol.next.core.plugins.SolQrConnectorAuthClient.WechatQrPollResult) {
        updateWechat { prev ->
            prev.copy(
                enabled = true,
                ilinkBotToken = res.botToken.trim(),
                ilinkBotId = res.botId.trim(),
                ilinkBaseUrl = res.baseUrl.trim().ifBlank { ai.sol.next.core.plugins.SolQrConnectorAuthClient.DEFAULT_WECHAT_ILINK_BASE },
                ilinkUserId = res.userId.trim().ifBlank { prev.ilinkUserId },
                ilinkConnectedAtMs = System.currentTimeMillis(),
            )
        }
    }

    /** Disconnects the WeChat iLink QR session cleanly without erasing optional WeCom settings. */
    fun disconnectWechatIlink() {
        updateWechat { prev ->
            prev.copy(
                ilinkBotToken = "",
                ilinkBotId = "",
                ilinkUserId = "",
                ilinkLastContextToken = "",
                ilinkCursor = "",
                ilinkConnectedAtMs = 0L,
            )
        }
    }

    /** Persists encrypted credentials provisioned automatically by Feishu/Lark official QR registration. */
    fun applyFeishuQrLogin(res: ai.sol.next.core.plugins.SolQrConnectorAuthClient.FeishuQrPollResult) {
        updateFeishuInternal(modeOverride = FEISHU_MODE_OPENAPI) { prev ->
            prev.copy(
                enabled = true,
                appId = res.appId.trim(),
                appSecret = res.appSecret.trim(),
                receiveId = res.openId.trim().ifBlank { prev.receiveId },
                receiveIdType = if (res.openId.isNotBlank()) "open_id" else prev.receiveIdType.ifBlank { "chat_id" },
                apiBaseUrl = res.apiBaseUrl.trim().ifBlank { "https://open.feishu.cn" },
                qrConnectedAtMs = System.currentTimeMillis(),
            )
        }
    }

    /** Clears QR-provisioned Feishu app credentials while preserving any manual Webhook if present. */
    fun disconnectFeishuQr() {
        updateFeishuInternal(modeOverride = null) { prev ->
            prev.copy(
                appId = "",
                appSecret = "",
                receiveId = "",
                qrConnectedAtMs = 0L,
                enabled = prev.hasWebhook,
            )
        }
    }

    /** Imports Feishu or WeCom credentials decoded from a gallery QR screenshot. */
    fun applyScannedConfigQr(rawText: String): Pair<Boolean, String> {
        val parsed = ai.sol.next.core.plugins.SolQrConnectorAuthClient.parseScannedConfigQr(rawText)
        if (parsed.isEmpty()) {
            return false to "未识别到有效的飞书/企业微信配置二维码，请使用上方「生成二维码扫码连接」或核对二维码图片。"
        }
        val channel = parsed["channel"].orEmpty()
        val feishuHook = parsed["webhook_url"] ?: parsed["feishu_webhook"].orEmpty()
        val wecomHook = parsed["wecom_webhook_url"] ?: parsed["wecom_webhook"].orEmpty()
        val appId = parsed["app_id"] ?: parsed["client_id"].orEmpty()
        val appSecret = parsed["app_secret"] ?: parsed["client_secret"].orEmpty()
        val receiveId = parsed["receive_id"] ?: parsed["chat_id"] ?: parsed["open_id"].orEmpty()
        val secret = parsed["secret"] ?: parsed["webhook_secret"].orEmpty()

        return when {
            channel == "feishu" || feishuHook.isNotBlank() || (appId.isNotBlank() && appSecret.isNotBlank()) -> {
                val scannedMode = when {
                    appId.isNotBlank() && appSecret.isNotBlank() && feishuHook.isBlank() -> FEISHU_MODE_OPENAPI
                    feishuHook.isNotBlank() && appId.isBlank() -> FEISHU_MODE_WEBHOOK
                    else -> null
                }
                updateFeishuInternal(modeOverride = scannedMode) { prev ->
                    prev.copy(
                        enabled = true,
                        webhookUrl = feishuHook.ifBlank { prev.webhookUrl },
                        webhookSecret = secret.ifBlank { prev.webhookSecret },
                        appId = appId.ifBlank { prev.appId },
                        appSecret = appSecret.ifBlank { prev.appSecret },
                        receiveId = receiveId.ifBlank { prev.receiveId },
                        receiveIdType = if (!parsed["open_id"].isNullOrBlank()) "open_id" else prev.receiveIdType,
                    )
                }
                true to "✓ 已从相册二维码导入飞书配置并加密保存！"
            }
            channel == "wechat" || channel == "wecom" || wecomHook.isNotBlank() -> {
                updateWechat { prev ->
                    prev.copy(
                        enabled = true,
                        wecomWebhookUrl = wecomHook.ifBlank { prev.wecomWebhookUrl },
                    )
                }
                true to "✓ 已从相册二维码导入企业微信配置并加密保存！"
            }
            else -> false to "二维码内容不含已知的飞书或微信配置字段。"
        }
    }

    fun connectedSummary(): String {
        val cfg = _config.value
        val parts = mutableListOf<String>()
        if (cfg.wechatConnected) {
            parts += when {
                cfg.wechatIlinkConnected -> "微信已扫码"
                cfg.wecomConnected -> "企微已连"
                else -> "微信已开"
            }
        }
        if (cfg.feishuConnected) {
            parts += if (cfg.resolvedFeishuMode == FEISHU_MODE_OPENAPI && cfg.feishuQrConnected) "飞书已扫码" else "飞书已连"
        }
        if (cfg.telegramConnected) parts += "Telegram已连"
        if (cfg.whatsappConnected) parts += "WhatsApp已连"
        return if (parts.isEmpty()) "未连接" else parts.joinToString(" · ")
    }

    suspend fun pushToTelegram(title: String, content: String, targetChatId: String = ""): SolConnectorPluginClient.PushResult {
        val tg = _config.value.telegram.let { cur ->
            if (targetChatId.isNotBlank()) cur.copy(chatId = targetChatId.trim()) else cur
        }
        return client.sendTelegramMessage(config = tg, title = title, markdownContent = content)
    }

    suspend fun pushToWhatsapp(title: String, content: String, targetPhone: String = ""): SolConnectorPluginClient.PushResult {
        val raw = _config.value.whatsapp.let { cur ->
            if (targetPhone.isNotBlank()) cur.copy(recipientPhone = targetPhone.trim()) else cur
        }
        // Strict credential isolation: Bridge mode MUST NEVER receive Cloud API `accessToken`,
        // and Cloud API mode MUST NEVER receive `bridgeBearerToken`.
        val isolated = if (raw.hasCloudApi) {
            raw.copy(bridgeBearerToken = "")
        } else {
            raw.copy(accessToken = "")
        }
        return client.sendWhatsappMessage(config = isolated, title = title, markdownContent = content)
    }

    suspend fun testTelegram(): SolConnectorPluginClient.PushResult {
        val cfg = _config.value.telegram.copy(enabled = true)
        return client.sendTelegramMessage(
            config = cfg,
            title = "Sol Next Telegram 插件连接成功",
            markdownContent = "你好！这是来自 Sol Next v${BuildConfig.VERSION_NAME} 的 Telegram Bot 连接测试消息。凭据已通过 Android KeyStore AES-256-GCM 硬件加密存储。",
        )
    }

    suspend fun testWhatsapp(): SolConnectorPluginClient.PushResult {
        val raw = _config.value.whatsapp.copy(enabled = true)
        val isolated = if (raw.hasCloudApi) {
            raw.copy(bridgeBearerToken = "")
        } else {
            raw.copy(accessToken = "")
        }
        return client.sendWhatsappMessage(
            config = isolated,
            title = "Sol Next WhatsApp 插件连接成功",
            markdownContent = "你好！这是来自 Sol Next v${BuildConfig.VERSION_NAME} 的 WhatsApp 连接测试消息。凭据已通过 Android KeyStore AES-256-GCM 硬件加密存储。",
        )
    }

    suspend fun pushToWechatIlink(title: String, content: String): SolConnectorPluginClient.PushResult {
        val wc = _config.value.wechat
        if (!wc.enabled || !wc.hasIlinkSession) {
            return SolConnectorPluginClient.PushResult(
                ok = false,
                channel = "wechat_ilink",
                message = "尚未通过微信扫码连接，请先在「连接插件 › 连接微信」扫码完成授权。",
            )
        }
        val body = buildString {
            if (title.isNotBlank()) append("【").append(title.trim().take(60)).append("】\n")
            append(content.trim())
        }
        return qrAuth.sendWechatIlinkMessage(
            baseUrl = wc.ilinkBaseUrl,
            botToken = wc.ilinkBotToken,
            toUserId = wc.ilinkUserId,
            contextToken = wc.ilinkLastContextToken,
            text = body,
        )
    }

    private fun effectiveFeishuConfigForDispatch(
        cfg: ConnectorConfig,
        forceEnabled: Boolean = false,
    ): SolConnectorPluginClient.FeishuConfig {
        val raw = if (forceEnabled) cfg.feishu.copy(enabled = true) else cfg.feishu
        return when (cfg.resolvedFeishuMode) {
            // Strict transport isolation: an older saved Webhook MUST NEVER intercept OpenAPI messages!
            FEISHU_MODE_OPENAPI -> raw.copy(webhookUrl = "", webhookSecret = "")
            FEISHU_MODE_WEBHOOK -> raw.copy(appId = "", appSecret = "", receiveId = "")
            else -> raw
        }
    }

    suspend fun pushToFeishu(title: String, content: String): SolConnectorPluginClient.PushResult =
        client.pushFeishu(effectiveFeishuConfigForDispatch(_config.value), title = title, markdownContent = content)

    suspend fun pushToWecom(title: String, content: String): SolConnectorPluginClient.PushResult {
        val wc = _config.value.wechat
        if (!wc.enabled) {
            return SolConnectorPluginClient.PushResult(
                ok = false,
                channel = "wecom",
                message = "微信插件尚未开启，请在「设置 › 连接插件（微信 · 飞书）」开启。",
            )
        }
        if (!wc.hasWecomWebhook) {
            return SolConnectorPluginClient.PushResult(
                ok = false,
                channel = "wecom",
                message = "尚未填写企业微信机器人 Webhook（如需直接发给个人微信联系人「${wc.defaultContact.ifBlank { "文件传输助手" }}」，可使用微信操作任务）。",
            )
        }
        return client.sendWecomWebhook(
            webhookUrl = wc.wecomWebhookUrl,
            title = title,
            markdownContent = content,
        )
    }

    suspend fun testFeishu(): SolConnectorPluginClient.PushResult {
        val cfg = effectiveFeishuConfigForDispatch(_config.value, forceEnabled = true)
        return client.pushFeishu(
            config = cfg,
            title = "Sol Next 飞书插件连接成功",
            markdownContent = "你好！这是来自 **Sol Next 9.0.5** 的连接测试卡片。\n\n- 凭据已通过本机 **Android KeyStore AES-256-GCM** 硬件加密存储\n- 后续可一键或自动把复杂任务报告推送到此飞书会话。",
        )
    }

    suspend fun testWecom(): SolConnectorPluginClient.PushResult {
        val url = _config.value.wechat.wecomWebhookUrl
        return client.sendWecomWebhook(
            webhookUrl = url,
            title = "Sol Next 微信/企微插件连接成功",
            markdownContent = "你好！这是来自 **Sol Next 9.0.5** 的企业微信机器人测试消息。\n\n- Webhook 已通过本机 **AES-256-GCM** 加密存储\n- 支持自动分段推送超长任务报告，永不丢字。",
        )
    }

    /**
     * Checks if an incoming WeChat / WeCom notification matches the user's opt-in remote command trigger
     * (disabled by default; requires exact trusted sender + command prefix like `#sol`).
     */
    fun matchIncomingWechatCommand(pkg: String, sender: String, text: String): String? {
        val wc = _config.value.wechat
        if (!wc.enabled || !wc.remoteCommandEnabled) return null
        if (pkg != "com.tencent.mm" && pkg != "com.tencent.wework") return null
        val trusted = wc.trustedSender.trim()
        if (trusted.isEmpty()) return null
        val cleanSender = sender.trim()
        if (!cleanSender.equals(trusted, ignoreCase = true)) {
            return null
        }
        val prefix = wc.commandPrefix.trim().ifBlank { "#sol" }
        val cleanText = text.trim()
        if (!cleanText.startsWith(prefix, ignoreCase = true)) return null
        return cleanText.substring(prefix.length).trim().takeIf { it.length >= 2 }
    }

    /**
     * Native agent tool bridge for `connector_plugin(channel, action, title, content, target)`.
     */
    suspend fun handleAgentTool(
        channel: String,
        action: String,
        title: String,
        content: String,
        target: String,
    ): String {
        val ch = channel.trim().lowercase(Locale.ROOT)
        val act = action.trim().lowercase(Locale.ROOT).ifBlank { "send" }
        val cfg = _config.value
        if (ch == "status" || act == "status") {
            return buildString {
                appendLine("✓ 插件连接状态：")
                val feishuModeLabel = if (cfg.resolvedFeishuMode == FEISHU_MODE_OPENAPI) "开放平台自建应用" else "群机器人 Webhook"
                appendLine("- 飞书插件：${if (cfg.feishuConnected) "已连接（$feishuModeLabel，自动推送=${if (cfg.feishu.autoPushReports) "开" else "关"}）" else "未配置"}")
                appendLine("- 微信插件：${if (cfg.wechatConnected) "已开启（个人微信扫码=${if (cfg.wechatIlinkConnected) "已连接" else "未扫码"}，企微机器人=${if (cfg.wecomConnected) "已连接" else "未配置"}，默认微信联系人=${cfg.wechat.defaultContact.ifBlank { "文件传输助手" }}）" else "未配置"}")
                appendLine("- Telegram 插件：${if (cfg.telegramConnected) "已连接（Chat ID=${cfg.telegram.chatId.take(12)}，自动推送=${if (cfg.telegram.autoPushReports) "开" else "关"}）" else "未配置"}")
                appendLine("- WhatsApp 插件：${if (cfg.whatsappConnected) "已连接（${if (cfg.whatsapp.hasCloudApi) "Cloud API" else "桥接 Webhook"}，自动推送=${if (cfg.whatsapp.autoPushReports) "开" else "关"}）" else "未配置"}")
            }.trim()
        }
        return when (ch) {
            "telegram", "tg", "电报" -> pushToTelegram(title.ifBlank { "Sol Next 任务报告" }, content, target).message
            "whatsapp", "wa", "whatsup" -> pushToWhatsapp(title.ifBlank { "Sol Next 任务报告" }, content, target).message
            "feishu", "lark", "飞书" -> {
                val res = pushToFeishu(
                    title = title.ifBlank { "Sol Next 任务报告" },
                    content = content,
                )
                res.message
            }
            "wecom", "qywx", "企业微信", "企微" -> {
                val res = pushToWecom(
                    title = title.ifBlank { "Sol Next 任务报告" },
                    content = content,
                )
                res.message
            }
            "wechat", "wx", "微信" -> {
                val cleanTarget = target.trim()
                val safeTitle = title.ifBlank { "Sol Next 任务报告" }
                if (cleanTarget.isNotEmpty()) {
                    // Explicit recipient target: NEVER silently post a personal contact message to a WeCom group webhook!
                    if (cfg.wechatIlinkConnected &&
                        cfg.wechat.ilinkUserId.isNotBlank() &&
                        cleanTarget.equals(cfg.wechat.ilinkUserId.trim(), ignoreCase = true)
                    ) {
                        return pushToWechatIlink(title = safeTitle, content = content).message
                    }
                    if (cfg.wecomConnected && matchesWecomGroupWebhookTarget(cleanTarget, cfg.wechat.wecomWebhookUrl)) {
                        return pushToWecom(title = safeTitle, content = content).message
                    }
                    return if (cfg.wecomConnected) {
                        "✗ 目标不匹配：指定收件人「$cleanTarget」不是当前已配置的企业微信群 Webhook，已拒绝误发到企微群。如需发送到个人微信联系人「$cleanTarget」，请使用 app_open(app=\"微信\") 进入「$cleanTarget」会话发送。"
                    } else {
                        "✗ 目标不匹配：无法通过微信插件直推至个人联系人「$cleanTarget」（未配置匹配的直推目标）。请使用 app_open(app=\"微信\") 进入「$cleanTarget」会话发送内容。"
                    }
                }
                if (cfg.wechatIlinkConnected && cfg.wechat.ilinkUserId.isNotBlank()) {
                    val ilinkRes = pushToWechatIlink(title = safeTitle, content = content)
                    if (ilinkRes.ok) return ilinkRes.message
                }
                if (cfg.wecomConnected) {
                    pushToWecom(
                        title = safeTitle,
                        content = content,
                    ).message
                } else {
                    val contact = cfg.wechat.defaultContact.ifBlank { "文件传输助手" }
                    "微信插件提示：未配置企业微信 Webhook 或尚未在微信里与已扫码绑定的机器人发消息激活会话；若需直接发送到个人微信联系人「$contact」，请使用 app_open(app=\"微信\") 进入「$contact」并发送内容（将遵循安全确认设置）。"
                }
            }
            "all", "both" -> {
                val safeTitle = title.ifBlank { "Sol Next 任务报告" }
                val results = mutableListOf<String>()
                var okCount = 0
                var failCount = 0
                if (cfg.feishuConnected) {
                    val r = pushToFeishu(safeTitle, content)
                    if (r.ok) okCount++ else failCount++
                    results += "飞书：${r.message}"
                }
                if (cfg.wechatIlinkConnected && cfg.wechat.ilinkUserId.isNotBlank()) {
                    val r = pushToWechatIlink(safeTitle, content)
                    if (r.ok) okCount++ else failCount++
                    results += "个人微信：${r.message}"
                }
                if (cfg.wecomConnected) {
                    val r = pushToWecom(safeTitle, content)
                    if (r.ok) okCount++ else failCount++
                    results += "企业微信：${r.message}"
                }
                if (cfg.telegramConnected) {
                    val r = pushToTelegram(safeTitle, content, target)
                    if (r.ok) okCount++ else failCount++
                    results += "Telegram：${r.message}"
                }
                if (cfg.whatsappConnected) {
                    val r = pushToWhatsapp(safeTitle, content, target)
                    if (r.ok) okCount++ else failCount++
                    results += "WhatsApp：${r.message}"
                }
                when {
                    results.isEmpty() ->
                        "✗ 尚未配置任何已连接的微信、飞书、Telegram 或 WhatsApp 推送插件，请在「设置 › 连接插件」配置。"
                    okCount > 0 ->
                        "✓ 已推送 $okCount 个通道${if (failCount > 0) "（$failCount 个失败）" else ""}：\n${results.joinToString("\n")}"
                    else ->
                        "✗ 全部推送通道均失败：\n${results.joinToString("\n")}"
                }
            }
            else -> "不支持的插件通道：$channel（支持 feishu | wechat | wecom | telegram | whatsapp | all | status）"
        }
    }

    private fun migrateWhatsappCredentialsIfNeeded(cfg: ConnectorConfig): Pair<ConnectorConfig, Boolean> {
        if (cfg.version >= 3) return cfg to false
        val wa = cfg.whatsapp
        val savedInBridgeMode = wa.webhookBridgeUrl.trim().isNotEmpty() && wa.phoneNumberId.trim().isEmpty()
        val migratedWa = if (savedInBridgeMode && wa.bridgeBearerToken.isBlank() && wa.accessToken.isNotBlank()) {
            // Migrate legacy bridge token ONLY into bridge mode and clear Cloud API accessToken.
            wa.copy(
                bridgeBearerToken = wa.accessToken.trim(),
                accessToken = "",
            )
        } else {
            // Cloud API mode keeps `accessToken` exclusively; never copy it into `bridgeBearerToken`.
            wa
        }
        return cfg.copy(version = 3, whatsapp = migratedWa) to true
    }

    private fun tryRecoverIfLoadFailedLocked(): Boolean {
        loadLocked()
        return !loadFailed
    }

    private fun load() = synchronized(lock) {
        loadLocked()
    }

    private fun loadLocked() {
        if (!storeFile.isFile) {
            loadFailed = false
            _keyStoreLocked.value = false
            _config.value = ConnectorConfig()
            return
        }
        val rawBytes = try {
            storeFile.readBytes()
        } catch (_: Throwable) {
            loadFailed = true
            _keyStoreLocked.value = true
            return
        }
        if (rawBytes.isEmpty()) {
            loadFailed = false
            _keyStoreLocked.value = false
            _config.value = ConnectorConfig()
            return
        }
        val loaded = runCatching {
            val plain = String(cipher.decrypt(rawBytes), Charsets.UTF_8)
            json.decodeFromString<ConnectorConfig>(plain)
        }.getOrNull()
        if (loaded == null) {
            // Existing non-empty encrypted connector store failed to decrypt/parse — fail CLOSED!
            loadFailed = true
            _keyStoreLocked.value = true
            _config.value = ConnectorConfig()
        } else {
            loadFailed = false
            _keyStoreLocked.value = false
            val (migrated, needsSave) = migrateWhatsappCredentialsIfNeeded(loaded)
            _config.value = migrated
            if (needsSave) {
                saveLocked(migrated)
            }
        }
    }

    private fun normalizeFeishuMode(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        FEISHU_MODE_OPENAPI -> FEISHU_MODE_OPENAPI
        FEISHU_MODE_WEBHOOK -> FEISHU_MODE_WEBHOOK
        else -> ""
    }

    private fun matchesWecomGroupWebhookTarget(target: String, webhookUrl: String): Boolean {
        val t = target.trim()
        if (t.isEmpty()) return false
        val cleanUrl = webhookUrl.trim()
        if (cleanUrl.isNotEmpty() && t.equals(cleanUrl, ignoreCase = true)) return true
        val low = t.lowercase(Locale.ROOT)
        return low in setOf(
            "wecom",
            "qywx",
            "wecom_webhook",
            "webhook",
            "企业微信",
            "企微",
            "企业微信群",
            "企微群",
            "企微机器人",
            "企业微信机器人",
        )
    }

    private fun saveLocked(cfg: ConnectorConfig): Boolean {
        if (loadFailed) return false
        return runCatching {
            val plain = json.encodeToString(cfg).toByteArray(Charsets.UTF_8)
            val encrypted = cipher.encrypt(plain)
            SolLocalCipher.writeBytesAtomically(storeFile, encrypted)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val FEISHU_MODE_OPENAPI = "openapi"
        const val FEISHU_MODE_WEBHOOK = "webhook"
    }
}
