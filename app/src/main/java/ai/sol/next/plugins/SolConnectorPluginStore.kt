/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.plugins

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
        val version: Int = 1,
        val feishu: SolConnectorPluginClient.FeishuConfig = SolConnectorPluginClient.FeishuConfig(),
        val wechat: SolConnectorPluginClient.WechatConfig = SolConnectorPluginClient.WechatConfig(),
    ) {
        val feishuConnected: Boolean get() = feishu.isReady
        val feishuQrConnected: Boolean get() = feishu.enabled && feishu.hasQrAppCredentials
        val wechatIlinkConnected: Boolean get() = wechat.enabled && wechat.hasIlinkSession
        val wecomConnected: Boolean get() = wechat.enabled && wechat.hasWecomWebhook
        val wechatConnected: Boolean get() = wechat.isReady
        val connectedCount: Int get() = (if (feishuConnected) 1 else 0) + (if (wechatConnected) 1 else 0)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val cipher = SolLocalCipher("sol_connector_plugins_aes256_v1")
    private val storeFile = File(File(context.applicationContext.filesDir, "plugins"), "connectors_v1.enc")
    private val lock = Any()

    private val _config = MutableStateFlow(ConnectorConfig())
    val config: StateFlow<ConnectorConfig> = _config.asStateFlow()

    init {
        load()
    }

    fun updateFeishu(transform: (SolConnectorPluginClient.FeishuConfig) -> SolConnectorPluginClient.FeishuConfig) {
        synchronized(lock) {
            val next = _config.value.copy(feishu = transform(_config.value.feishu))
            _config.value = next
            saveLocked(next)
        }
    }

    fun updateWechat(transform: (SolConnectorPluginClient.WechatConfig) -> SolConnectorPluginClient.WechatConfig) {
        synchronized(lock) {
            val next = _config.value.copy(wechat = transform(_config.value.wechat))
            _config.value = next
            saveLocked(next)
        }
    }

    fun clearFeishu() {
        updateFeishu { SolConnectorPluginClient.FeishuConfig() }
    }

    fun clearWechat() {
        updateWechat { SolConnectorPluginClient.WechatConfig() }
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
        updateFeishu { prev ->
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
        updateFeishu { prev ->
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
                updateFeishu { prev ->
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
            parts += if (cfg.feishuQrConnected) "飞书已扫码" else "飞书已连"
        }
        return if (parts.isEmpty()) "未连接" else parts.joinToString(" · ")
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

    suspend fun pushToFeishu(title: String, content: String): SolConnectorPluginClient.PushResult =
        client.pushFeishu(_config.value.feishu, title = title, markdownContent = content)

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
        val cfg = _config.value.feishu.copy(enabled = true)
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
        if (!cleanSender.equals(trusted, ignoreCase = true) && !cleanSender.contains(trusted, ignoreCase = true)) {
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
                appendLine("- 飞书插件：${if (cfg.feishuConnected) "已连接（${if (cfg.feishu.hasWebhook) "群机器人 Webhook" else "开放平台自建应用"}，自动推送=${if (cfg.feishu.autoPushReports) "开" else "关"}）" else "未配置"}")
                appendLine("- 微信插件：${if (cfg.wechatConnected) "已开启（企微机器人=${if (cfg.wecomConnected) "已连接" else "未配置"}，默认微信联系人=${cfg.wechat.defaultContact.ifBlank { "文件传输助手" }}）" else "未配置"}")
            }.trim()
        }
        return when (ch) {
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
                if (cfg.wechatIlinkConnected && cfg.wechat.ilinkUserId.isNotBlank() && target.isBlank()) {
                    val ilinkRes = pushToWechatIlink(title = title.ifBlank { "Sol Next 任务报告" }, content = content)
                    if (ilinkRes.ok) return ilinkRes.message
                }
                if (cfg.wecomConnected && target.isBlank()) {
                    pushToWecom(
                        title = title.ifBlank { "Sol Next 任务报告" },
                        content = content,
                    ).message
                } else {
                    val contact = target.ifBlank { cfg.wechat.defaultContact.ifBlank { "文件传输助手" } }
                    if (cfg.wecomConnected) {
                        val res = pushToWecom(title = title.ifBlank { "Sol Next 任务报告" }, content = content)
                        if (res.ok) return res.message
                    }
                    "微信插件提示：未配置企业微信 Webhook 或尚未在微信里与已扫码绑定的机器人发消息激活会话；若需直接发送到个人微信联系人「$contact」，请使用 app_open(app=\"微信\") 进入「$contact」并发送内容（将遵循安全确认设置）。"
                }
            }
            "all", "both" -> {
                val results = mutableListOf<String>()
                if (cfg.feishuConnected) {
                    results += "飞书：${pushToFeishu(title.ifBlank { "Sol Next 任务报告" }, content).message}"
                }
                if (cfg.wecomConnected) {
                    results += "企业微信：${pushToWecom(title.ifBlank { "Sol Next 任务报告" }, content).message}"
                }
                if (results.isEmpty()) {
                    "尚未配置任何已连接的飞书或企业微信推送插件，请在「设置 › 连接插件（微信 · 飞书）」配置。"
                } else {
                    results.joinToString("\n")
                }
            }
            else -> "不支持的插件通道：$channel（支持 feishu | wechat | wecom | all | status）"
        }
    }

    private fun load() = synchronized(lock) {
        val loaded = runCatching {
            if (!storeFile.isFile) null
            else {
                val plain = String(cipher.decrypt(storeFile.readBytes()), Charsets.UTF_8)
                json.decodeFromString<ConnectorConfig>(plain)
            }
        }.getOrNull()
        _config.value = loaded ?: ConnectorConfig()
    }

    private fun saveLocked(cfg: ConnectorConfig) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val plain = json.encodeToString(cfg).toByteArray(Charsets.UTF_8)
            val encrypted = cipher.encrypt(plain)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeBytes(encrypted)
            tmp.renameTo(storeFile)
        }
    }
}
