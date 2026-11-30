/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.plugins

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Official Scan-to-Connect QR Code Authentication & Messaging Protocols for:
 *  1. **WeChat QR Connect (`微信扫码连接`)** via Tencent Official iLink Bot Protocol (`https://ilinkai.weixin.qq.com`):
 *     - `GET /ilink/bot/get_bot_qrcode?bot_type=3` -> QR content URL + ticket
 *     - `GET /ilink/bot/get_qrcode_status?qrcode=<ticket>` -> long-poll (`wait` -> `scaned`/`scanned` -> `confirmed`)
 *       yielding `bot_token`, `ilink_bot_id`, `ilink_user_id`, `baseurl`
 *     - `POST /ilink/bot/getupdates` -> real-time incoming personal WeChat messages (`from_user_id`, `context_token`, text)
 *     - `POST /ilink/bot/sendmessage` -> send replies & task reports back into personal WeChat!
 *  2. **Feishu / Lark QR Connect (`飞书扫码连接`)** via Official Feishu OAuth App Registration Device Flow
 *     (`https://accounts.feishu.cn/oauth/v1/app/registration` / `https://accounts.larksuite.com/oauth/v1/app/registration`):
 *     - `POST action=begin&archetype=PersonalAgent&auth_method=client_secret&request_user_info=open_id`
 *       -> `device_code`, `user_code`, `verification_uri_complete`, `expires_in`, `interval`
 *     - `POST action=poll&device_code=<device_code>`
 *       -> polls until approved -> automatically provisions `client_id` (App ID), `client_secret` (App Secret),
 *          and `open_id` with ZERO manual developer console setup!
 */
class SolQrConnectorAuthClient(
    private val http: OkHttpClient = defaultShortHttp(),
    private val longPollHttp: OkHttpClient = defaultLongPollHttp(),
) {
    // =========================================================================
    // 1. WeChat Official iLink QR Login & Bidirectional Messaging Models
    // =========================================================================
    data class WechatQrSession(
        val ok: Boolean,
        val qrcode: String = "",
        val qrContentUrl: String = "",
        val baseUrl: String = DEFAULT_WECHAT_ILINK_BASE,
        val message: String = "",
    )

    enum class WechatQrState { WAIT, SCANNED, CONFIRMED, EXPIRED, ERROR }

    data class WechatQrPollResult(
        val state: WechatQrState,
        val botToken: String = "",
        val botId: String = "",
        val userId: String = "",
        val baseUrl: String = DEFAULT_WECHAT_ILINK_BASE,
        val message: String = "",
    )

    data class WechatIncomingMessage(
        val msgId: String,
        val fromUserId: String,
        val contextToken: String,
        val text: String,
    )

    data class WechatUpdatesBatch(
        val ok: Boolean,
        val messages: List<WechatIncomingMessage> = emptyList(),
        val nextCursor: String = "",
        val longPollTimeoutMs: Long = 35_000L,
        val unauthorized: Boolean = false,
        val message: String = "",
    )

    // =========================================================================
    // 2. Feishu / Lark Official Device-Registration QR Flow Models
    // =========================================================================
    data class FeishuQrSession(
        val ok: Boolean,
        val deviceCode: String = "",
        val userCode: String = "",
        val verificationUrl: String = "",
        val expiresInSec: Int = 600,
        val intervalSec: Int = 5,
        val domain: String = DOMAIN_FEISHU,
        val message: String = "",
    )

    enum class FeishuQrState { PENDING, SLOW_DOWN, AUTHORIZED, DENIED, EXPIRED, ERROR }

    data class FeishuQrPollResult(
        val state: FeishuQrState,
        val appId: String = "",
        val appSecret: String = "",
        val openId: String = "",
        val apiBaseUrl: String = FEISHU_OPEN_API_BASE,
        val message: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rng = SecureRandom()

    // =========================================================================
    // WECHAT iLINK IMPLEMENTATION
    // =========================================================================

    /** Step 1: Requests a fresh official Tencent WeChat iLink QR code login session. */
    suspend fun startWechatQrLogin(
        baseUrl: String = DEFAULT_WECHAT_ILINK_BASE,
    ): WechatQrSession = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_WECHAT_ILINK_BASE }
        val url = "$cleanBase/ilink/bot/get_bot_qrcode".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("bot_type", WECHAT_BOT_TYPE)
            ?.build()
            ?: return@withContext WechatQrSession(ok = false, message = "微信连接地址无效：$cleanBase")
        try {
            val req = Request.Builder()
                .url(url)
                .header("iLink-App-ClientVersion", "1")
                .get()
                .build()
            executeCancellable(http, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext WechatQrSession(ok = false, message = "获取微信二维码失败 (HTTP ${resp.code})")
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull ?: 0
                val qrcode = obj?.get("qrcode")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val content = obj?.get("qrcode_img_content")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (ret != 0 || qrcode.isBlank() || content.isBlank()) {
                    WechatQrSession(
                        ok = false,
                        message = "微信二维码生成异常 (ret=$ret)：${obj?.get("errmsg")?.jsonPrimitive?.contentOrNull ?: raw.take(80)}",
                    )
                } else {
                    WechatQrSession(
                        ok = true,
                        qrcode = qrcode,
                        qrContentUrl = content,
                        baseUrl = cleanBase,
                        message = "请使用微信扫一扫完成连接",
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            WechatQrSession(ok = false, message = "微信扫码服务连接失败：${e.message?.take(100) ?: e.javaClass.simpleName}")
        }
    }

    /** Step 2: Long-polls Tencent iLink QR status (`wait` -> `scaned`/`scanned` -> `confirmed`). */
    suspend fun pollWechatQrStatus(
        qrcode: String,
        baseUrl: String = DEFAULT_WECHAT_ILINK_BASE,
    ): WechatQrPollResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_WECHAT_ILINK_BASE }
        val url = "$cleanBase/ilink/bot/get_qrcode_status".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("qrcode", qrcode.trim())
            ?.build()
            ?: return@withContext WechatQrPollResult(WechatQrState.ERROR, message = "无效的扫码地址")
        try {
            val req = Request.Builder()
                .url(url)
                .header("iLink-App-ClientVersion", "1")
                .get()
                .build()
            executeCancellable(longPollHttp, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext WechatQrPollResult(
                        WechatQrState.ERROR,
                        message = "微信扫码状态查询失败 (HTTP ${resp.code})",
                    )
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    ?: return@withContext WechatQrPollResult(WechatQrState.WAIT, message = "等待微信扫码…")
                val status = obj["status"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
                when (status) {
                    "wait", "" -> WechatQrPollResult(WechatQrState.WAIT, message = "等待微信扫码…")
                    "scaned", "scanned" -> WechatQrPollResult(WechatQrState.SCANNED, message = "已扫码，请在微信上点击「确认登录」…")
                    "confirmed" -> {
                        val token = obj["bot_token"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val botId = obj["ilink_bot_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val userId = obj["ilink_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val rawNextBase = obj["baseurl"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        val nextBase = rawNextBase.takeIf {
                            it.startsWith("https://", ignoreCase = true) ||
                                (cleanBase.startsWith("http://", ignoreCase = true) && it.startsWith("http://", ignoreCase = true))
                        } ?: cleanBase
                        if (token.isBlank()) {
                            WechatQrPollResult(WechatQrState.ERROR, message = "微信已确认但未返回 bot_token，请重新扫码")
                        } else {
                            WechatQrPollResult(
                                state = WechatQrState.CONFIRMED,
                                botToken = token,
                                botId = botId,
                                userId = userId,
                                baseUrl = nextBase,
                                message = "✓ 微信扫码连接成功！",
                            )
                        }
                    }
                    "expired", "timeout", "cancel", "canceled" ->
                        WechatQrPollResult(WechatQrState.EXPIRED, message = "二维码已过期，请点击「刷新二维码」重试")
                    else ->
                        WechatQrPollResult(WechatQrState.WAIT, message = "状态：$status")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            // Long-poll read timeout simply means user hasn't scanned yet -> stay WAIT seamlessly!
            if (e is java.net.SocketTimeoutException) {
                WechatQrPollResult(WechatQrState.WAIT, message = "等待微信扫码…")
            } else {
                WechatQrPollResult(WechatQrState.ERROR, message = "微信扫码轮询异常：${e.message?.take(100)}")
            }
        }
    }

    /** Step 3: Long-polls `/ilink/bot/getupdates` for incoming personal WeChat messages. */
    suspend fun getWechatUpdates(
        baseUrl: String,
        botToken: String,
        cursor: String = "",
    ): WechatUpdatesBatch = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_WECHAT_ILINK_BASE }
        val payload = buildJsonObject {
            put("base_info", buildJsonObject { put("channel_version", CHANNEL_VERSION) })
            put("get_updates_buf", cursor)
        }.toString()
        try {
            val req = Request.Builder()
                .url("$cleanBase/ilink/bot/getupdates")
                .header("AuthorizationType", "ilink_bot_token")
                .header("Authorization", "Bearer ${botToken.trim()}")
                .header("X-WECHAT-UIN", randomWechatUinHeader())
                .header("iLink-App-ClientVersion", "1")
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()
            executeCancellable(longPollHttp, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext WechatUpdatesBatch(ok = false, unauthorized = true, message = "微信连接凭证已失效，请重新扫码连接")
                }
                if (!resp.isSuccessful) {
                    return@withContext WechatUpdatesBatch(ok = false, nextCursor = cursor, message = "HTTP ${resp.code}")
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    ?: return@withContext WechatUpdatesBatch(ok = true, nextCursor = cursor)
                val ret = obj["ret"]?.jsonPrimitive?.intOrNull ?: 0
                if (ret == -14 || ret == 401) {
                    return@withContext WechatUpdatesBatch(ok = false, unauthorized = true, message = "微信会话已过期 (ret=$ret)")
                }
                val nextBuf = obj["get_updates_buf"]?.jsonPrimitive?.contentOrNull ?: cursor
                val timeoutMs = obj["longpolling_timeout_ms"]?.jsonPrimitive?.longOrNull ?: 35_000L
                val rawMsgs = (obj["msgs"] as? JsonArray) ?: JsonArray(emptyList())
                val parsed = rawMsgs.mapNotNull { el ->
                    val m = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val fromUser = m["from_user_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val ctxTok = m["context_token"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val msgId = m["message_id"]?.jsonPrimitive?.contentOrNull
                        ?: m["seq"]?.jsonPrimitive?.contentOrNull
                        ?: "${fromUser}_${System.currentTimeMillis()}_${m.hashCode()}"
                    val items = (m["item_list"] as? JsonArray) ?: (m["msg_item"] as? JsonArray)
                    val text = extractWechatText(items)
                    if (fromUser.isBlank() || text.isBlank()) null
                    else WechatIncomingMessage(
                        msgId = msgId,
                        fromUserId = fromUser,
                        contextToken = ctxTok,
                        text = text,
                    )
                }
                WechatUpdatesBatch(
                    ok = true,
                    messages = parsed,
                    nextCursor = nextBuf,
                    longPollTimeoutMs = timeoutMs,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e is java.net.SocketTimeoutException) {
                WechatUpdatesBatch(ok = true, nextCursor = cursor)
            } else {
                WechatUpdatesBatch(ok = false, nextCursor = cursor, message = e.message?.take(100).orEmpty())
            }
        }
    }

    /** Step 4: Sends a text message or task report straight into personal WeChat via official iLink `sendmessage`. */
    suspend fun sendWechatIlinkMessage(
        baseUrl: String,
        botToken: String,
        toUserId: String,
        contextToken: String,
        text: String,
    ): SolConnectorPluginClient.PushResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_WECHAT_ILINK_BASE }
        val target = toUserId.trim()
        val tok = botToken.trim()
        if (tok.isBlank() || target.isBlank()) {
            return@withContext SolConnectorPluginClient.PushResult(
                ok = false,
                channel = "wechat_ilink",
                message = "微信扫码连接缺少会话信息，请先在微信里向已绑定的 Sol Next 机器人发送任意一条消息激活对话。",
            )
        }
        val chunks = SolConnectorPluginClient.chunkUtf8(text.trim().ifBlank { "（无正文内容）" }, maxBytes = 3_000)
        val t0 = System.nanoTime()
        var lastCode = 200
        for ((idx, chunk) in chunks.withIndex()) {
            val partText = if (chunks.size > 1) "(${idx + 1}/${chunks.size})\n$chunk" else chunk
            val payload = buildJsonObject {
                put(
                    "msg",
                    buildJsonObject {
                        put("from_user_id", "")
                        put("to_user_id", target)
                        put("client_id", "sol_${UUID.randomUUID().toString().replace("-", "").take(16)}")
                        put("message_type", 2)
                        put("message_state", 2)
                        if (contextToken.isNotBlank()) put("context_token", contextToken.trim())
                        put(
                            "item_list",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("type", 1)
                                        put("text_item", buildJsonObject { put("text", partText) })
                                    },
                                )
                            },
                        )
                    },
                )
                put("base_info", buildJsonObject { put("channel_version", CHANNEL_VERSION) })
            }.toString()
            val err = try {
                val req = Request.Builder()
                    .url("$cleanBase/ilink/bot/sendmessage")
                    .header("AuthorizationType", "ilink_bot_token")
                    .header("Authorization", "Bearer $tok")
                    .header("X-WECHAT-UIN", randomWechatUinHeader())
                    .header("iLink-App-ClientVersion", "1")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
                executeCancellable(http, req).use { resp ->
                    lastCode = resp.code
                    val raw = readBoundedUtf8(resp.body)
                    if (!resp.isSuccessful) {
                        "微信推送失败 (HTTP ${resp.code})：${raw.take(100)}"
                    } else {
                        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                        val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull ?: 0
                        if (ret != 0) {
                            val em = obj?.get("errmsg")?.jsonPrimitive?.contentOrNull ?: raw.take(80)
                            "微信返回错误 (ret=$ret)：$em"
                        } else {
                            null
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                "微信直连异常：${e.message?.take(100) ?: e.javaClass.simpleName}"
            }
            if (err != null) {
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                return@withContext SolConnectorPluginClient.PushResult(
                    ok = false,
                    channel = "wechat_ilink",
                    statusCode = lastCode,
                    latencyMs = ms,
                    message = err,
                )
            }
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        SolConnectorPluginClient.PushResult(
            ok = true,
            channel = "wechat_ilink",
            statusCode = lastCode,
            latencyMs = ms,
            message = "✓ 已通过微信扫码通道直达个人微信（${ms}ms）",
        )
    }

    // =========================================================================
    // FEISHU / LARK OFFICIAL QR REGISTRATION FLOW IMPLEMENTATION
    // =========================================================================

    /** Step 1: Starts Feishu/Lark official OAuth App Registration Device Flow -> QR code URL + `user_code`. */
    suspend fun beginFeishuQrRegistration(
        domain: String = DOMAIN_FEISHU,
        accountsBaseOverride: String? = null,
    ): FeishuQrSession = withContext(Dispatchers.IO) {
        val cleanDomain = if (domain.equals(DOMAIN_LARK, ignoreCase = true)) DOMAIN_LARK else DOMAIN_FEISHU
        val accountsBase = accountsBaseOverride?.trim()?.trimEnd('/')
            ?: if (cleanDomain == DOMAIN_LARK) LARK_ACCOUNTS_BASE else FEISHU_ACCOUNTS_BASE
        val form = FormBody.Builder()
            .add("action", "begin")
            .add("archetype", "PersonalAgent")
            .add("auth_method", "client_secret")
            .add("request_user_info", "open_id")
            .build()
        try {
            val req = Request.Builder()
                .url("$accountsBase/oauth/v1/app/registration")
                .post(form)
                .build()
            executeCancellable(http, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext FeishuQrSession(
                        ok = false,
                        domain = cleanDomain,
                        message = "发起飞书扫码连接失败 (HTTP ${resp.code})：${raw.take(100)}",
                    )
                }
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val deviceCode = obj?.get("device_code")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val userCode = obj?.get("user_code")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val verifyUrl = obj?.get("verification_uri_complete")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    .ifBlank { obj?.get("verification_uri")?.jsonPrimitive?.contentOrNull.orEmpty().trim() }
                val expiresIn = obj?.get("expires_in")?.jsonPrimitive?.intOrNull
                    ?: obj?.get("expire_in")?.jsonPrimitive?.intOrNull
                    ?: 600
                val interval = (obj?.get("interval")?.jsonPrimitive?.intOrNull ?: 5).coerceIn(2, 15)
                if (deviceCode.isBlank() || verifyUrl.isBlank()) {
                    FeishuQrSession(
                        ok = false,
                        domain = cleanDomain,
                        message = "飞书未返回有效的扫码授权链接：${raw.take(100)}",
                    )
                } else {
                    FeishuQrSession(
                        ok = true,
                        deviceCode = deviceCode,
                        userCode = userCode,
                        verificationUrl = verifyUrl,
                        expiresInSec = expiresIn,
                        intervalSec = interval,
                        domain = cleanDomain,
                        message = "请使用飞书扫码（或点击本机一键授权）确认连接",
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            FeishuQrSession(
                ok = false,
                domain = cleanDomain,
                message = "飞书扫码服务连接失败：${e.message?.take(100) ?: e.javaClass.simpleName}",
            )
        }
    }

    /** Step 2: Polls Feishu/Lark registration status until user confirms -> yields `client_id`, `client_secret`, `open_id`. */
    suspend fun pollFeishuQrRegistration(
        deviceCode: String,
        domain: String = DOMAIN_FEISHU,
        accountsBaseOverride: String? = null,
    ): FeishuQrPollResult = withContext(Dispatchers.IO) {
        val cleanDomain = if (domain.equals(DOMAIN_LARK, ignoreCase = true)) DOMAIN_LARK else DOMAIN_FEISHU
        val accountsBase = accountsBaseOverride?.trim()?.trimEnd('/')
            ?: if (cleanDomain == DOMAIN_LARK) LARK_ACCOUNTS_BASE else FEISHU_ACCOUNTS_BASE
        val apiBase = if (cleanDomain == DOMAIN_LARK) LARK_OPEN_API_BASE else FEISHU_OPEN_API_BASE
        val form = FormBody.Builder()
            .add("action", "poll")
            .add("device_code", deviceCode.trim())
            .build()
        try {
            val req = Request.Builder()
                .url("$accountsBase/oauth/v1/app/registration")
                .post(form)
                .build()
            executeCancellable(http, req).use { resp ->
                val raw = readBoundedUtf8(resp.body)
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                if (obj == null) {
                    return@withContext FeishuQrPollResult(
                        FeishuQrState.ERROR,
                        apiBaseUrl = apiBase,
                        message = "飞书响应解析失败 (HTTP ${resp.code})",
                    )
                }
                val clientId = obj["client_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    .ifBlank { obj["app_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim() }
                val clientSecret = obj["client_secret"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    .ifBlank { obj["app_secret"]?.jsonPrimitive?.contentOrNull.orEmpty().trim() }
                if (clientId.isNotBlank() && clientSecret.isNotBlank()) {
                    val userInfo = obj["user_info"] as? JsonObject
                    val openId = userInfo?.get("open_id")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        .ifBlank { obj["open_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim() }
                        .ifBlank { obj["user_open_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim() }
                    return@withContext FeishuQrPollResult(
                        state = FeishuQrState.AUTHORIZED,
                        appId = clientId,
                        appSecret = clientSecret,
                        openId = openId,
                        apiBaseUrl = apiBase,
                        message = "✓ 飞书扫码授权成功（已自动签发专属应用凭据）",
                    )
                }
                val err = obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().lowercase(Locale.ROOT)
                val desc = obj["error_description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                when (err) {
                    "authorization_pending", "" ->
                        FeishuQrPollResult(FeishuQrState.PENDING, apiBaseUrl = apiBase, message = "等待飞书扫码并点击确认授权…")
                    "slow_down" ->
                        FeishuQrPollResult(FeishuQrState.SLOW_DOWN, apiBaseUrl = apiBase, message = "正在等待飞书授权确认…")
                    "access_denied", "user_denied" ->
                        FeishuQrPollResult(FeishuQrState.DENIED, apiBaseUrl = apiBase, message = "你已取消飞书授权，可随时重新发起扫码")
                    "expired_token", "invalid_grant" ->
                        FeishuQrPollResult(FeishuQrState.EXPIRED, apiBaseUrl = apiBase, message = "飞书二维码已过期，请点击「刷新二维码」")
                    else ->
                        FeishuQrPollResult(
                            FeishuQrState.ERROR,
                            apiBaseUrl = apiBase,
                            message = "飞书扫码状态异常 ($err)：${desc.ifBlank { raw.take(80) }}",
                        )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            FeishuQrPollResult(
                FeishuQrState.ERROR,
                apiBaseUrl = apiBase,
                message = "飞书轮询异常：${e.message?.take(100) ?: e.javaClass.simpleName}",
            )
        }
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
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

    private fun extractWechatText(items: JsonArray?): String {
        if (items == null) return ""
        val parts = mutableListOf<String>()
        for (el in items) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val type = obj["type"]?.jsonPrimitive?.intOrNull ?: 0
            if (type == 1) {
                val txt = (obj["text_item"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (txt.isNotEmpty()) parts += txt
            }
        }
        return parts.joinToString("\n").trim()
    }

    private fun randomWechatUinHeader(): String {
        val uin = (rng.nextInt() and 0x7FFFFFFF).toLong() + 1L
        return Base64.getEncoder().encodeToString(uin.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val DEFAULT_WECHAT_ILINK_BASE = "https://ilinkai.weixin.qq.com"
        const val WECHAT_BOT_TYPE = "3"
        const val CHANNEL_VERSION = "1.0.0"

        const val DOMAIN_FEISHU = "feishu"
        const val DOMAIN_LARK = "lark"
        const val FEISHU_ACCOUNTS_BASE = "https://accounts.feishu.cn"
        const val LARK_ACCOUNTS_BASE = "https://accounts.larksuite.com"
        const val FEISHU_OPEN_API_BASE = "https://open.feishu.cn"
        const val LARK_OPEN_API_BASE = "https://open.larksuite.com"

        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val QR_PARSE_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun readBoundedUtf8(body: ResponseBody?, maxBytes: Int = MAX_RESPONSE_BYTES): String {
            if (body == null) return ""
            val source = body.source()
            source.request(maxBytes.toLong() + 1L)
            val buf = source.buffer
            return buf.clone().readUtf8(minOf(buf.size, maxBytes.toLong()))
        }

        private fun defaultShortHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        private fun defaultLongPollHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(42, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(50, TimeUnit.SECONDS)
            .build()

        /**
         * Parses any scanned QR code text from Feishu / WeCom / custom config QR images into a typed map
         * (supports raw HTTPS webhook URLs, `sol-plugin://feishu?...`, or JSON credential blobs).
         */
        fun parseScannedConfigQr(rawText: String): Map<String, String> {
            val clean = rawText.trim()
            if (clean.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            if (clean.startsWith("https://", ignoreCase = true)) {
                val uri = runCatching { URI(clean) }.getOrNull()
                val host = uri?.host?.lowercase(Locale.ROOT).orEmpty()
                val path = uri?.path?.lowercase(Locale.ROOT).orEmpty()
                when {
                    (host == "open.feishu.cn" || host == "open.larksuite.com") && path.startsWith("/open-apis/bot") -> {
                        out["channel"] = "feishu"
                        out["webhook_url"] = clean
                        return out
                    }
                    host == "qyapi.weixin.qq.com" && path.startsWith("/cgi-bin/webhook") -> {
                        out["channel"] = "wechat"
                        out["wecom_webhook_url"] = clean
                        return out
                    }
                }
            }
            if (clean.startsWith("{") && clean.endsWith("}")) {
                runCatching {
                    val obj = QR_PARSE_JSON.parseToJsonElement(clean).jsonObject
                    for ((k, v) in obj) {
                        val s = v.jsonPrimitive.contentOrNull?.trim().orEmpty()
                        if (s.isNotEmpty()) out[k.lowercase(Locale.ROOT)] = s
                    }
                }
                if (out.isNotEmpty()) return out
            }
            if (clean.startsWith("sol-plugin://", ignoreCase = true)) {
                val withoutScheme = clean.substring("sol-plugin://".length)
                val host = withoutScheme.substringBefore('?').substringBefore('/').trim().lowercase(Locale.ROOT)
                if (host.isNotEmpty()) out["channel"] = host
                val query = withoutScheme.substringAfter('?', "")
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val k = runCatching { java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault("").trim().lowercase(Locale.ROOT)
                    val v = runCatching { java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("").trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
                }
            }
            return out
        }
    }
}
