/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.plugins

import ai.sol.next.core.SolProductIdentity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Native On-Device Connector Plugin Engine for **Feishu / Lark (`连接飞书`)** and **WeChat / WeCom (`连接微信`)**.
 *
 * Supported official integrations (zero middleman server — direct TLS from device to Feishu/WeCom):
 *  1. **Feishu / Lark Custom Bot Webhook** (`open.feishu.cn` / `open.larksuite.com`) with optional
 *     HMAC-SHA256 signature secret (`timestamp + "\n" + secret`), rich Markdown interactive cards.
 *  2. **Feishu / Lark OpenAPI Self-Built App** (`App ID` + `App Secret` + `chat_id` / `open_id`)
 *     for direct IM message & card delivery into groups or personal chats.
 *  3. **WeCom (企业微信) Group Bot Webhook** (`qyapi.weixin.qq.com/cgi-bin/webhook/send`) with
 *     automatic UTF-8 3800-byte safe chunking so long multi-round task reports never fail 4096B limits.
 *  4. **Personal WeChat Local Safe Bridge Config** (default recipient e.g. `文件传输助手`, optional
 *     trusted-sender `#sol` notification command trigger — actual UI sending always respects Sol Next's
 *     sensitive confirmation guard!).
 */
class SolConnectorPluginClient(
    private val http: OkHttpClient = defaultHttpClient(),
) {
    @Serializable
    data class FeishuConfig(
        val enabled: Boolean = false,
        val webhookUrl: String = "",
        val webhookSecret: String = "",
        val appId: String = "",
        val appSecret: String = "",
        val receiveId: String = "",
        val receiveIdType: String = "chat_id",
        val apiBaseUrl: String = "https://open.feishu.cn",
        val qrConnectedAtMs: Long = 0L,
        val autoPushReports: Boolean = false,
    ) {
        val hasWebhook: Boolean get() = webhookUrl.trim().isNotEmpty()
        val hasOpenApi: Boolean get() = appId.trim().isNotEmpty() && appSecret.trim().isNotEmpty() && receiveId.trim().isNotEmpty()
        val hasQrAppCredentials: Boolean get() = appId.trim().isNotEmpty() && appSecret.trim().isNotEmpty()
        val isReady: Boolean get() = enabled && (hasWebhook || hasOpenApi || hasQrAppCredentials)
    }

    @Serializable
    data class TelegramConfig(
        val enabled: Boolean = false,
        val botToken: String = "",
        val chatId: String = "",
        val apiBaseUrl: String = "https://api.telegram.org",
        val autoPushReports: Boolean = false,
        val remoteCommandEnabled: Boolean = false,
        val trustedSender: String = "",
        val commandPrefix: String = "#sol",
    ) {
        val hasCredentials: Boolean get() = botToken.trim().isNotEmpty() && chatId.trim().isNotEmpty()
        val isReady: Boolean get() = enabled && hasCredentials
    }

    @Serializable
    data class WhatsappConfig(
        val enabled: Boolean = false,
        val phoneNumberId: String = "",
        val accessToken: String = "",
        val recipientPhone: String = "",
        val apiBaseUrl: String = "https://graph.facebook.com",
        val webhookBridgeUrl: String = "",
        val autoPushReports: Boolean = false,
        val remoteCommandEnabled: Boolean = false,
        val trustedSender: String = "",
        val commandPrefix: String = "#sol",
        /** Separate auth credential strictly for custom/WAHA Bridge Webhook mode (never shared with Meta Cloud API `accessToken`). */
        val bridgeBearerToken: String = "",
    ) {
        val hasCloudApi: Boolean
            get() = phoneNumberId.trim().isNotEmpty() && accessToken.trim().isNotEmpty() && recipientPhone.trim().isNotEmpty()
        val hasBridgeWebhook: Boolean get() = webhookBridgeUrl.trim().isNotEmpty()
        val isReady: Boolean get() = enabled && (hasCloudApi || hasBridgeWebhook)
    }

    @Serializable
    data class WechatConfig(
        val enabled: Boolean = false,
        val ilinkBotToken: String = "",
        val ilinkBotId: String = "",
        val ilinkBaseUrl: String = "https://ilinkai.weixin.qq.com",
        val ilinkUserId: String = "",
        val ilinkLastContextToken: String = "",
        val ilinkCursor: String = "",
        val ilinkConnectedAtMs: Long = 0L,
        val ilinkAutoExecuteMessages: Boolean = true,
        val wecomWebhookUrl: String = "",
        val defaultContact: String = "文件传输助手",
        val autoPushViaWecom: Boolean = false,
        val trustedSender: String = "",
        val commandPrefix: String = "#sol",
        val remoteCommandEnabled: Boolean = false,
    ) {
        val hasIlinkSession: Boolean get() = ilinkBotToken.trim().isNotEmpty()
        val hasWecomWebhook: Boolean get() = wecomWebhookUrl.trim().isNotEmpty()
        val isReady: Boolean get() = enabled && (hasIlinkSession || hasWecomWebhook || defaultContact.trim().isNotEmpty())
    }

    data class PushResult(
        val ok: Boolean,
        val channel: String,
        val statusCode: Int = 0,
        val latencyMs: Long = 0L,
        val message: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Sends a rich interactive Markdown card to a Feishu / Lark Custom Bot Webhook. */
    suspend fun sendFeishuWebhook(
        webhookUrl: String,
        title: String,
        markdownContent: String,
        secret: String = "",
        allowLocalTestHost: Boolean = false,
    ): PushResult = withContext(Dispatchers.IO) {
        val cleanUrl = webhookUrl.trim()
        val urlErr = validateFeishuWebhookUrl(cleanUrl, allowLocalTestHost)
        if (urlErr != null) {
            return@withContext PushResult(ok = false, channel = "feishu", message = urlErr)
        }
        val cleanTitle = title.trim().ifBlank { "Sol Next 任务报告" }.take(80)
        val cleanBody = markdownContent.trim().ifBlank { "（无正文内容）" }.take(3_600)
        val tsSec = System.currentTimeMillis() / 1000L
        val cardObj = buildFeishuCardObject(cleanTitle, cleanBody)
        val payload = buildJsonObject {
            if (secret.trim().isNotEmpty()) {
                put("timestamp", tsSec.toString())
                put("sign", computeFeishuSignature(tsSec, secret.trim()))
            }
            put("msg_type", "interactive")
            put("card", cardObj)
        }.toString()

        val t0 = System.nanoTime()
        try {
            val req = Request.Builder()
                .url(cleanUrl)
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()
            executeCancellable(req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                if (!resp.isSuccessful) {
                    return@withContext PushResult(
                        ok = false,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "飞书 Webhook 请求失败 (HTTP ${resp.code})：${raw.take(120)}",
                    )
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val code = obj?.get("code")?.jsonPrimitive?.intOrNull
                    ?: obj?.get("StatusCode")?.jsonPrimitive?.intOrNull
                    ?: 0
                val errMsg = obj?.get("msg")?.jsonPrimitive?.contentOrNull
                    ?: obj?.get("StatusMessage")?.jsonPrimitive?.contentOrNull
                    ?: ""
                if (code == 0) {
                    PushResult(
                        ok = true,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "✓ 已成功推送至飞书群机器人（${ms}ms）",
                    )
                } else {
                    PushResult(
                        ok = false,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "飞书返回错误 (code=$code)：${errMsg.ifBlank { raw.take(100) }}",
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            PushResult(
                ok = false,
                channel = "feishu",
                latencyMs = ms,
                message = "飞书连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}",
            )
        }
    }

    /** Sends a rich interactive Markdown card via Feishu / Lark OpenAPI Self-Built App (`tenant_access_token`). */
    suspend fun sendFeishuOpenApi(
        appId: String,
        appSecret: String,
        receiveId: String,
        receiveIdType: String = "chat_id",
        title: String,
        markdownContent: String,
        apiBaseUrl: String = "https://open.feishu.cn",
    ): PushResult = withContext(Dispatchers.IO) {
        val cid = appId.trim()
        val csec = appSecret.trim()
        val target = receiveId.trim()
        val idType = receiveIdType.trim().lowercase(Locale.ROOT).takeIf {
            it in setOf("chat_id", "open_id", "user_id", "union_id", "email")
        } ?: "chat_id"
        if (cid.isEmpty() || csec.isEmpty() || target.isEmpty()) {
            return@withContext PushResult(ok = false, channel = "feishu", message = "飞书自建应用参数不完整（需要 App ID、App Secret 与接收会话 ID）")
        }
        val base = apiBaseUrl.trim().trimEnd('/')
        val baseErr = validateFeishuApiBaseUrl(base)
        if (baseErr != null) {
            return@withContext PushResult(ok = false, channel = "feishu", message = baseErr)
        }
        val t0 = System.nanoTime()
        try {
            val tokPayload = buildJsonObject {
                put("app_id", cid)
                put("app_secret", csec)
            }.toString()
            val tokReq = Request.Builder()
                .url("$base/open-apis/auth/v3/tenant_access_token/internal")
                .post(tokPayload.toRequestBody(JSON_MEDIA))
                .build()
            val tenantToken = executeCancellable(tokReq).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val code = obj?.get("code")?.jsonPrimitive?.intOrNull ?: -1
                if (!resp.isSuccessful || code != 0) {
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext PushResult(
                        ok = false,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "飞书换取访问令牌失败 (code=$code)：${obj?.get("msg")?.jsonPrimitive?.contentOrNull ?: raw.take(100)}",
                    )
                }
                obj?.get("tenant_access_token")?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            if (tenantToken.isBlank()) {
                return@withContext PushResult(ok = false, channel = "feishu", message = "飞书未返回有效的 tenant_access_token")
            }

            val cardString = buildFeishuCardObject(
                title = title.trim().ifBlank { "Sol Next 任务报告" }.take(80),
                markdownContent = markdownContent.trim().ifBlank { "（无正文内容）" }.take(3_600),
            ).toString()
            val msgPayload = buildJsonObject {
                put("receive_id", target)
                put("msg_type", "interactive")
                put("content", cardString)
            }.toString()
            val msgReq = Request.Builder()
                .url("$base/open-apis/im/v1/messages?receive_id_type=$idType")
                .header("Authorization", "Bearer $tenantToken")
                .post(msgPayload.toRequestBody(JSON_MEDIA))
                .build()
            executeCancellable(msgReq).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val code = obj?.get("code")?.jsonPrimitive?.intOrNull ?: -1
                if (resp.isSuccessful && code == 0) {
                    PushResult(
                        ok = true,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "✓ 已通过飞书开放平台送达目标会话（${ms}ms）",
                    )
                } else {
                    PushResult(
                        ok = false,
                        channel = "feishu",
                        statusCode = resp.code,
                        latencyMs = ms,
                        message = "飞书发消息失败 (HTTP ${resp.code}, code=$code)：${obj?.get("msg")?.jsonPrimitive?.contentOrNull ?: raw.take(100)}",
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            PushResult(
                ok = false,
                channel = "feishu",
                latencyMs = ms,
                message = "飞书 OpenAPI 连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}",
            )
        }
    }

    /** Sends Markdown content to a WeCom (企业微信) Group Bot Webhook, safely chunking > 3800 UTF-8 bytes. */
    suspend fun sendWecomWebhook(
        webhookUrl: String,
        title: String,
        markdownContent: String,
        allowLocalTestHost: Boolean = false,
    ): PushResult = withContext(Dispatchers.IO) {
        val cleanUrl = webhookUrl.trim()
        val urlErr = validateWecomWebhookUrl(cleanUrl, allowLocalTestHost)
        if (urlErr != null) {
            return@withContext PushResult(ok = false, channel = "wecom", message = urlErr)
        }
        val cleanTitle = title.trim().ifBlank { "Sol Next 任务报告" }.take(80)
        val fullMd = buildString {
            append("### ").append(cleanTitle).append('\n')
            append(markdownContent.trim().ifBlank { "（无正文内容）" })
            append("\n\n> 来自 Sol Next · ${formatNow()}")
        }
        val chunks = chunkUtf8(fullMd, maxBytes = 3_800)
        val t0 = System.nanoTime()
        var lastCode = 200
        for ((idx, chunk) in chunks.withIndex()) {
            val partText = if (chunks.size > 1) "**(${idx + 1}/${chunks.size})**\n$chunk" else chunk
            val payload = buildJsonObject {
                put("msgtype", "markdown")
                put(
                    "markdown",
                    buildJsonObject {
                        put("content", partText)
                    },
                )
            }.toString()
            val errRes = try {
                val req = Request.Builder()
                    .url(cleanUrl)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
                executeCancellable(req).use { resp ->
                    lastCode = resp.code
                    val raw = readBoundedUtf8(resp.body)
                    if (!resp.isSuccessful) {
                        "企业微信 Webhook 请求失败 (HTTP ${resp.code})：${raw.take(120)}"
                    } else {
                        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                        val errcode = obj?.get("errcode")?.jsonPrimitive?.intOrNull ?: 0
                        if (errcode != 0) {
                            val errmsg = obj?.get("errmsg")?.jsonPrimitive?.contentOrNull ?: raw.take(100)
                            "企业微信返回错误 (errcode=$errcode)：$errmsg"
                        } else {
                            null
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                "企业微信连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}"
            }
            if (errRes != null) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                return@withContext PushResult(ok = false, channel = "wecom", statusCode = lastCode, latencyMs = ms, message = errRes)
            }
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val partNote = if (chunks.size > 1) "（自动分段 ${chunks.size} 条）" else ""
        PushResult(
            ok = true,
            channel = "wecom",
            statusCode = lastCode,
            latencyMs = ms,
            message = "✓ 已成功推送至企业微信机器人$partNote（${ms}ms）",
        )
    }

    /**
     * Sends a message via Official Telegram Bot API (`POST {apiBase}/bot{token}/sendMessage`).
     * Supports automatic UTF-8 chunking (Telegram 4096-char limit) and SSRF host validation.
     */
    suspend fun sendTelegramMessage(
        botToken: String,
        chatId: String,
        title: String,
        content: String,
        apiBaseUrl: String = "https://api.telegram.org",
        allowLocalTestHost: Boolean = false,
    ): PushResult = withContext(Dispatchers.IO) {
        val cleanToken = botToken.trim()
        val cleanChatId = chatId.trim()
        val cleanBase = apiBaseUrl.trim().ifBlank { "https://api.telegram.org" }.trimEnd('/')
        if (cleanToken.isBlank()) {
            return@withContext PushResult(ok = false, channel = "telegram", message = "请先填写 Telegram Bot Token（在 @BotFather 创建）")
        }
        if (cleanChatId.isBlank()) {
            return@withContext PushResult(ok = false, channel = "telegram", message = "请先填写 Telegram Chat ID（私聊 ID 或群组/频道 ID）")
        }
        val err = validateTelegramApiBaseUrl(cleanBase, allowLocalTestHost)
        if (err != null) return@withContext PushResult(ok = false, channel = "telegram", message = err)

        val safeTitle = title.trim().ifBlank { "Sol Next 任务报告" }
        val fullText = "$safeTitle\n\n${content.trim().ifBlank { "（无内容）" }}"
        val chunks = chunkUtf8(fullText, maxBytes = 3_800)
        val t0 = System.nanoTime()
        var lastCode = 200
        val endpoint = "$cleanBase/bot$cleanToken/sendMessage"

        for ((idx, chunk) in chunks.withIndex()) {
            val partText = if (chunks.size > 1) "(${idx + 1}/${chunks.size})\n$chunk" else chunk
            val payload = buildJsonObject {
                put("chat_id", cleanChatId)
                put("text", partText)
                put("disable_web_page_preview", true)
            }.toString()
            val errRes = try {
                val req = Request.Builder()
                    .url(endpoint)
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
                executeCancellable(req).use { resp ->
                    lastCode = resp.code
                    val raw = readBoundedUtf8(resp.body)
                    if (!resp.isSuccessful) {
                        "Telegram Bot API 请求失败 (HTTP ${resp.code})：${raw.take(120)}"
                    } else {
                        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                        val ok = obj?.get("ok")?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) ?: true
                        if (!ok) {
                            val desc = obj?.get("description")?.jsonPrimitive?.contentOrNull ?: raw.take(100)
                            "Telegram 返回错误：$desc"
                        } else {
                            null
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                "Telegram 连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}"
            }
            if (errRes != null) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                return@withContext PushResult(ok = false, channel = "telegram", statusCode = lastCode, latencyMs = ms, message = errRes)
            }
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val partNote = if (chunks.size > 1) "（自动分段 ${chunks.size} 条）" else ""
        PushResult(
            ok = true,
            channel = "telegram",
            statusCode = lastCode,
            latencyMs = ms,
            message = "✓ 已成功推送至 Telegram$partNote（${ms}ms）",
        )
    }

    /**
     * Sends a message via Official Meta WhatsApp Cloud API (`POST {apiBase}/v21.0/{phoneNumberId}/messages`)
     * OR a user-configured HTTPS WhatsApp Bridge Webhook.
     */
    suspend fun sendWhatsappMessage(
        phoneNumberId: String,
        accessToken: String,
        recipientPhone: String,
        title: String,
        content: String,
        bridgeWebhookUrl: String = "",
        apiBaseUrl: String = "https://graph.facebook.com",
        allowLocalTestHost: Boolean = false,
        bridgeBearerToken: String = "",
    ): PushResult = withContext(Dispatchers.IO) {
        val cleanPhoneId = phoneNumberId.trim()
        val cleanCloudToken = accessToken.trim()
        val cleanBridgeToken = bridgeBearerToken.trim()
        val rawRecipient = recipientPhone.trim()
        val cleanCloudRecipient = rawRecipient.substringBefore('@').filter { it.isDigit() || it == '+' }.removePrefix("+")
        val cleanBridge = bridgeWebhookUrl.trim()
        val safeTitle = title.trim().ifBlank { "Sol Next 任务报告" }
        val fullText = "*$safeTitle*\n\n${content.trim().ifBlank { "（无内容）" }}"
        val chunks = chunkUtf8(fullText, maxBytes = 3_600)
        val t0 = System.nanoTime()
        var lastCode = 200

        // Mode A: Official Meta WhatsApp Business Cloud API
        if (cleanPhoneId.isNotBlank() && cleanCloudToken.isNotBlank() && cleanCloudRecipient.isNotBlank()) {
            val cleanBase = apiBaseUrl.trim().ifBlank { "https://graph.facebook.com" }.trimEnd('/')
            val err = validateWhatsappApiBaseUrl(cleanBase, allowLocalTestHost)
            if (err != null) return@withContext PushResult(ok = false, channel = "whatsapp", message = err)
            val endpoint = "$cleanBase/v21.0/$cleanPhoneId/messages"
            for ((idx, chunk) in chunks.withIndex()) {
                val partText = if (chunks.size > 1) "(${idx + 1}/${chunks.size})\n$chunk" else chunk
                val payload = buildJsonObject {
                    put("messaging_product", "whatsapp")
                    put("recipient_type", "individual")
                    put("to", cleanCloudRecipient)
                    put("type", "text")
                    put(
                        "text",
                        buildJsonObject {
                            put("preview_url", false)
                            put("body", partText)
                        },
                    )
                }.toString()
                val errRes = try {
                    val req = Request.Builder()
                        .url(endpoint)
                        .header("Authorization", "Bearer $cleanCloudToken")
                        .post(payload.toRequestBody(JSON_MEDIA))
                        .build()
                    executeCancellable(req).use { resp ->
                        lastCode = resp.code
                        val raw = readBoundedUtf8(resp.body)
                        if (!resp.isSuccessful) {
                            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                            val apiMsg = obj?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                            "WhatsApp Cloud API 请求失败 (HTTP ${resp.code})：${(apiMsg ?: raw).take(120)}"
                        } else {
                            null
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    "WhatsApp Cloud API 连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}"
                }
                if (errRes != null) {
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext PushResult(ok = false, channel = "whatsapp", statusCode = lastCode, latencyMs = ms, message = errRes)
                }
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val partNote = if (chunks.size > 1) "（自动分段 ${chunks.size} 条）" else ""
            return@withContext PushResult(
                ok = true,
                channel = "whatsapp",
                statusCode = lastCode,
                latencyMs = ms,
                message = "✓ 已成功推送至 WhatsApp$partNote（${ms}ms）",
            )
        }

        // Mode B: User-hosted HTTPS WhatsApp Bridge Webhook (WAHA `/api/sendText` or custom webhook).
        // SECURITY: Strictly uses `bridgeBearerToken` — NEVER forwards Meta Cloud API `accessToken`!
        if (cleanBridge.isNotBlank()) {
            val uri = runCatching { URI(cleanBridge) }.getOrNull()
            val scheme = uri?.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri?.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocal = host == "localhost" || host == "127.0.0.1"
            if (uri == null || host.isBlank()) {
                return@withContext PushResult(ok = false, channel = "whatsapp", message = "WhatsApp Bridge 地址格式无效")
            }
            if (!(scheme == "https" || (isLocal && allowLocalTestHost && scheme == "http"))) {
                return@withContext PushResult(ok = false, channel = "whatsapp", message = "WhatsApp Bridge 必须使用 https:// 安全地址")
            }
            // Preserve WhatsApp JID suffixes (`@c.us`, `@g.us`, `@s.whatsapp.net`) intact!
            val bridgeTarget = if (rawRecipient.contains("@")) {
                rawRecipient.replace(Regex("""\s+"""), "")
            } else {
                cleanCloudRecipient
            }
            val isWahaSendText = cleanBridge.contains("/api/sendText", ignoreCase = true)
            val wahaChatId = if (bridgeTarget.contains("@") || bridgeTarget.isBlank()) {
                bridgeTarget
            } else {
                "$bridgeTarget@c.us"
            }

            for ((idx, chunk) in chunks.withIndex()) {
                val partText = if (chunks.size > 1) "[${idx + 1}/${chunks.size}]\n$chunk" else chunk
                val payload = if (isWahaSendText) {
                    buildJsonObject {
                        put("chatId", wahaChatId)
                        put("session", "default")
                        put("text", partText)
                    }.toString()
                } else {
                    buildJsonObject {
                        put("to", bridgeTarget)
                        put("chatId", bridgeTarget)
                        put("title", safeTitle)
                        put("text", partText)
                        put("message", partText)
                    }.toString()
                }
                val errRes = try {
                    val reqBuilder = Request.Builder()
                        .url(cleanBridge)
                        .post(payload.toRequestBody(JSON_MEDIA))
                    if (cleanBridgeToken.isNotBlank()) {
                        if (isWahaSendText) {
                            reqBuilder.header("X-Api-Key", cleanBridgeToken)
                        } else {
                            reqBuilder.header("Authorization", "Bearer $cleanBridgeToken")
                        }
                    }
                    executeCancellable(reqBuilder.build()).use { resp ->
                        lastCode = resp.code
                        if (!resp.isSuccessful) {
                            val raw = readBoundedUtf8(resp.body)
                            "WhatsApp Bridge 请求失败 (HTTP ${resp.code})：${raw.take(120)}"
                        } else null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    "WhatsApp Bridge 连接异常：${e.message?.take(120) ?: e.javaClass.simpleName}"
                }
                if (errRes != null) {
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext PushResult(ok = false, channel = "whatsapp", statusCode = lastCode, latencyMs = ms, message = errRes)
                }
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val partNote = if (chunks.size > 1) "（自动分段 ${chunks.size} 条）" else ""
            return@withContext PushResult(
                ok = true,
                channel = "whatsapp",
                statusCode = lastCode,
                latencyMs = ms,
                message = "✓ 已通过 WhatsApp Bridge 推送成功$partNote（${ms}ms）",
            )
        }

        PushResult(
            ok = false,
            channel = "whatsapp",
            message = "请先填写 WhatsApp Cloud API 凭据（Phone Number ID + Access Token + 接收手机号）或 HTTPS Bridge 地址。",
        )
    }

    /** Convenience config-object overload for [sendTelegramMessage]. */
    suspend fun sendTelegramMessage(
        config: TelegramConfig,
        title: String,
        markdownContent: String,
        allowLocalTestHost: Boolean = false,
    ): PushResult {
        if (!config.enabled) {
            return PushResult(ok = false, channel = "telegram", message = "Telegram 插件尚未开启，请在「连接插件 › Telegram」配置。")
        }
        return sendTelegramMessage(
            botToken = config.botToken,
            chatId = config.chatId,
            title = title,
            content = markdownContent,
            apiBaseUrl = config.apiBaseUrl.ifBlank { "https://api.telegram.org" },
            allowLocalTestHost = allowLocalTestHost,
        )
    }

    /** Convenience config-object overload for [sendWhatsappMessage]. */
    suspend fun sendWhatsappMessage(
        config: WhatsappConfig,
        title: String,
        markdownContent: String,
        allowLocalTestHost: Boolean = false,
    ): PushResult {
        if (!config.enabled) {
            return PushResult(ok = false, channel = "whatsapp", message = "WhatsApp 插件尚未开启，请在「连接插件 › WhatsApp」配置。")
        }
        return sendWhatsappMessage(
            phoneNumberId = config.phoneNumberId,
            accessToken = config.accessToken,
            recipientPhone = config.recipientPhone,
            title = title,
            content = markdownContent,
            bridgeWebhookUrl = config.webhookBridgeUrl,
            apiBaseUrl = config.apiBaseUrl.ifBlank { "https://graph.facebook.com" },
            allowLocalTestHost = allowLocalTestHost,
            bridgeBearerToken = config.bridgeBearerToken,
        )
    }

    /** Dispatches to Feishu using whichever mode is configured (Webhook first, then OpenAPI App). */
    suspend fun pushFeishu(
        config: FeishuConfig,
        title: String,
        markdownContent: String,
        allowLocalTestHost: Boolean = false,
    ): PushResult {
        if (!config.enabled) {
            return PushResult(ok = false, channel = "feishu", message = "飞书插件尚未开启，请在「设置 › 连接插件（微信 · 飞书）」开启并配置。")
        }
        if (config.hasWebhook) {
            return sendFeishuWebhook(
                webhookUrl = config.webhookUrl,
                title = title,
                markdownContent = markdownContent,
                secret = config.webhookSecret,
                allowLocalTestHost = allowLocalTestHost,
            )
        }
        if (config.hasOpenApi) {
            return sendFeishuOpenApi(
                appId = config.appId,
                appSecret = config.appSecret,
                receiveId = config.receiveId,
                receiveIdType = config.receiveIdType,
                title = title,
                markdownContent = markdownContent,
                apiBaseUrl = config.apiBaseUrl.ifBlank { "https://open.feishu.cn" },
            )
        }
        if (config.hasQrAppCredentials) {
            return PushResult(
                ok = false,
                channel = "feishu",
                message = "飞书扫码应用已绑定（App ID: ${config.appId.take(12)}…），还需填写接收者 open_id / chat_id 或群 Webhook 才能定向推消息。",
            )
        }
        return PushResult(ok = false, channel = "feishu", message = "飞书插件尚未扫码连接，也未填写群机器人 Webhook。")
    }

    private fun buildFeishuCardObject(title: String, markdownContent: String): JsonObject = buildJsonObject {
        put(
            "config",
            buildJsonObject {
                put("wide_screen_mode", true)
            },
        )
        put(
            "header",
            buildJsonObject {
                put("template", "blue")
                put(
                    "title",
                    buildJsonObject {
                        put("tag", "plain_text")
                        put("content", title)
                    },
                )
            },
        )
        put(
            "elements",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("tag", "markdown")
                        put("content", markdownContent)
                    },
                )
                add(buildJsonObject { put("tag", "hr") })
                add(
                    buildJsonObject {
                        put("tag", "note")
                        put(
                            "elements",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("tag", "plain_text")
                                        put("content", "Sol Next ${SolProductIdentity.versionName} · 本机加密直连 · ${formatNow()}")
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) cont.resume(response) else response.close()
                    }
                },
            )
        }

    companion object {
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int = MAX_RESPONSE_BYTES): String {
            if (body == null) return ""
            val source = body.source()
            source.request(maxBytes.toLong() + 1L)
            val buf = source.buffer
            return buf.clone().readUtf8(minOf(buf.size, maxBytes.toLong()))
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        private fun isOfficialFeishuHost(host: String): Boolean =
            host == "feishu.cn" || host.endsWith(".feishu.cn") ||
                host == "larksuite.com" || host.endsWith(".larksuite.com") ||
                host == "feishu-boe.cn" || host.endsWith(".feishu-boe.cn")

        /**
         * Official Feishu / Lark Custom Bot Webhook HMAC-SHA256 signature:
         * `sign = Base64(HMAC-SHA256(key = "$timestampSec\n$secret", data = ""))`
         */
        fun computeFeishuSignature(timestampSec: Long, secret: String): String {
            val stringToSign = "$timestampSec\n$secret"
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(stringToSign.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val signBytes = mac.doFinal(ByteArray(0))
            return Base64.getEncoder().encodeToString(signBytes)
        }

        fun validateFeishuWebhookUrl(url: String, allowLocalTestHost: Boolean = false): String? {
            if (url.isBlank()) return "请先填写飞书自定义机器人 Webhook 地址"
            val uri = runCatching { URI(url) }.getOrNull() ?: return "飞书 Webhook 地址格式无效"
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocal = host == "localhost" || host == "127.0.0.1"
            if (isLocal && allowLocalTestHost && scheme in setOf("http", "https")) return null
            if (scheme != "https") return "飞书 Webhook 必须使用 https:// 安全连接"
            if (!isOfficialFeishuHost(host)) return "仅允许官方飞书/Lark 域名（open.feishu.cn / open.larksuite.com）"
            return null
        }

        fun validateFeishuApiBaseUrl(url: String): String? {
            if (url.isBlank()) return "飞书开放平台地址不能为空"
            val uri = runCatching { URI(url) }.getOrNull() ?: return "飞书开放平台地址格式无效"
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if ((host == "localhost" || host == "127.0.0.1") && scheme in setOf("http", "https")) return null
            if (scheme != "https") return "飞书开放平台必须使用 https:// 安全连接"
            if (!isOfficialFeishuHost(host)) return "仅允许官方飞书/Lark 开放平台域名（open.feishu.cn / open.larksuite.com）"
            return null
        }

        fun validateWecomWebhookUrl(url: String, allowLocalTestHost: Boolean = false): String? {
            if (url.isBlank()) return "请先填写企业微信群机器人 Webhook 地址"
            val uri = runCatching { URI(url) }.getOrNull() ?: return "企业微信 Webhook 地址格式无效"
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocal = host == "localhost" || host == "127.0.0.1"
            if (isLocal && allowLocalTestHost && scheme in setOf("http", "https")) return null
            if (scheme != "https") return "企业微信 Webhook 必须使用 https:// 安全连接"
            if (host != "qyapi.weixin.qq.com") return "仅允许官方企业微信域名（qyapi.weixin.qq.com）"
            return null
        }

        fun validateTelegramApiBaseUrl(url: String, allowLocalTestHost: Boolean = false): String? {
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return "Telegram API 地址格式无效"
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocal = host == "localhost" || host == "127.0.0.1"
            if (isLocal && allowLocalTestHost && scheme in setOf("http", "https")) return null
            if (scheme != "https") return "Telegram Bot API 必须使用 https:// 安全连接"
            if (host != "api.telegram.org") return "仅允许官方 Telegram Bot API 域名（api.telegram.org）"
            return null
        }

        fun validateWhatsappApiBaseUrl(url: String, allowLocalTestHost: Boolean = false): String? {
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return "WhatsApp API 地址格式无效"
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocal = host == "localhost" || host == "127.0.0.1"
            if (isLocal && allowLocalTestHost && scheme in setOf("http", "https")) return null
            if (scheme != "https") return "WhatsApp Cloud API 必须使用 https:// 安全连接"
            if (host != "graph.facebook.com") return "仅允许官方 Meta Graph API 域名（graph.facebook.com）"
            return null
        }

        private fun utf8ByteLengthOfCodePoint(cp: Int): Int = when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
        }

        /**
         * Splits text cleanly by UTF-8 byte budget iterating Unicode code points (`Character.codePointAt` /
         * `Character.charCount`) and reserving room for multi-part `[i/n]\n` prefixes so supplementary
         * characters (emoji / surrogate pairs) and CJK characters are NEVER split or corrupted.
         */
        internal fun chunkUtf8(
            text: String,
            maxBytes: Int = 3_800,
            reservePrefixBytes: Int = 20,
        ): List<String> {
            val hardMax = maxBytes.coerceAtLeast(16)
            val totalBytes = text.toByteArray(Charsets.UTF_8)
            if (totalBytes.size <= hardMax) return listOf(text)
            val effectiveReserve = if (hardMax > 64) {
                reservePrefixBytes.coerceIn(0, hardMax / 4)
            } else {
                minOf(reservePrefixBytes.coerceAtLeast(0), (hardMax - 8).coerceAtLeast(0))
            }
            val budget = (hardMax - effectiveReserve).coerceAtLeast(4)
            val chunks = mutableListOf<String>()
            val sb = StringBuilder()
            var curBytes = 0
            for (line in text.lines()) {
                val lineWithNl = "$line\n"
                val lineBytes = lineWithNl.toByteArray(Charsets.UTF_8).size
                if (lineBytes > budget) {
                    if (sb.isNotEmpty()) {
                        chunks += sb.toString().trimEnd()
                        sb.clear()
                        curBytes = 0
                    }
                    // Unicode code-point safe split for extra-long single lines (never splits surrogate pairs!)
                    val lineBuf = StringBuilder()
                    var lb = 0
                    var i = 0
                    while (i < line.length) {
                        val cp = Character.codePointAt(line, i)
                        val charCount = Character.charCount(cp)
                        val cb = utf8ByteLengthOfCodePoint(cp)
                        if (lb + cb > budget && lineBuf.isNotEmpty()) {
                            chunks += lineBuf.toString()
                            lineBuf.clear()
                            lb = 0
                        }
                        lineBuf.appendCodePoint(cp)
                        lb += cb
                        i += charCount
                    }
                    if (lineBuf.isNotEmpty()) {
                        if (lb + 1 > budget) {
                            chunks += lineBuf.toString()
                        } else {
                            sb.append(lineBuf).append('\n')
                            curBytes = lb + 1
                        }
                    }
                } else {
                    if (curBytes + lineBytes > budget && sb.isNotEmpty()) {
                        chunks += sb.toString().trimEnd()
                        sb.clear()
                        curBytes = 0
                    }
                    sb.append(lineWithNl)
                    curBytes += lineBytes
                }
            }
            if (sb.isNotEmpty()) chunks += sb.toString().trimEnd()
            return chunks.ifEmpty { listOf(text) }
        }

        private fun formatNow(): String =
            runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date()) }.getOrDefault("")
    }
}
