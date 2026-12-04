/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import android.Manifest
import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Zero-GUI Direct Android ContentProvider + App Shortcuts + MCP Web-API Bridge (`能调接口绝不碰界面`).
 *
 * Works 100% offline (< 15ms, 0 LLM tokens, 0 screen touches) for:
 *  - Contacts (`ContactsContract.CommonDataKinds.Phone`)
 *  - Calendar (`CalendarContract.Instances`)
 *  - SMS & OTP (`Telephony.Sms.Inbox` + `SolNoticeListenerService`)
 *  - App Shortcuts (`LauncherApps.getShortcuts` / `startShortcut` with `cmd shortcut` shell fallback)
 *  - Optional direct MCP Web-API JSON-RPC 2.0 invocation
 */
class SolZeroGuiContentProvider(
    private val context: Context,
    private val shellRunner: suspend (String) -> Pair<Int, String>? = { null },
) {
    private val app = context.applicationContext
    private val http by lazy {
        ai.sol.next.core.net.SolSharedHttp.newBuilder()
            .connectTimeout(2_500L, TimeUnit.MILLISECONDS)
            .readTimeout(6_000L, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun queryContacts(query: String, limit: Int = 8): String {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return "缺少通讯录读取权限（READ_CONTACTS），请授权后使用零界面直查"
        }
        val q = query.trim()
        val results = mutableListOf<String>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val selection = if (q.isNotEmpty()) {
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        } else null
        val selectionArgs = if (q.isNotEmpty()) arrayOf("%$q%", "%$q%") else null

        runCatching {
            app.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { c ->
                val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val seen = HashSet<String>()
                while (c.moveToNext() && results.size < limit.coerceIn(1, 20)) {
                    val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty().trim() else ""
                    val num = if (numIdx >= 0) c.getString(numIdx).orEmpty().trim() else ""
                    val key = "$name|$num"
                    if (num.isNotEmpty() && seen.add(key)) {
                        results += "• ${name.ifBlank { "未命名" }}：$num"
                    }
                }
            }
        }
        return if (results.isEmpty()) {
            if (q.isEmpty()) "通讯录暂无号码记录" else "通讯录未找到匹配「$q」的联系人"
        } else {
            "✓ 零界面直查通讯录（${results.size}条）：\n${results.joinToString("\n")}"
        }
    }

    fun queryCalendarEvents(daysAhead: Int = 3, limit: Int = 10): String {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return "日历直查已在精简权限版中关闭（该功能已在精简权限版中关闭）"
        }
        val now = System.currentTimeMillis()
        val end = now + daysAhead.coerceIn(1, 30) * 24L * 3_600_000L
        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        android.content.ContentUris.appendId(uriBuilder, now - 3_600_000L)
        android.content.ContentUris.appendId(uriBuilder, end)

        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val rows = mutableListOf<String>()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.EVENT_LOCATION,
        )
        runCatching {
            app.contentResolver.query(
                uriBuilder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                val tIdx = c.getColumnIndex(CalendarContract.Instances.TITLE)
                val bIdx = c.getColumnIndex(CalendarContract.Instances.BEGIN)
                val lIdx = c.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                while (c.moveToNext() && rows.size < limit.coerceIn(1, 20)) {
                    val title = if (tIdx >= 0) c.getString(tIdx).orEmpty().trim() else ""
                    val begin = if (bIdx >= 0) c.getLong(bIdx) else 0L
                    val loc = if (lIdx >= 0) c.getString(lIdx).orEmpty().trim() else ""
                    if (title.isNotBlank()) {
                        val locTag = if (loc.isNotBlank()) " @ $loc" else ""
                        rows += "• ${fmt.format(Date(begin))} $title$locTag"
                    }
                }
            }
        }
        return if (rows.isEmpty()) {
            "未来 ${daysAhead.coerceIn(1, 30)} 天内暂无日历日程"
        } else {
            "✓ 零界面直查日程（未来${daysAhead.coerceIn(1, 30)}天 · ${rows.size}条）：\n${rows.joinToString("\n")}"
        }
    }

    fun readRecentSms(query: String = "", limit: Int = 6): String {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            // Fall back cleanly to Notification Listener OTP if READ_SMS wasn't granted
            val otp = ai.sol.next.personal.SolNoticeListenerService.readLatestVerificationCode(app, query)
            return if (otp.startsWith("✓")) otp else "短信直读已在精简权限版中关闭，且通知栏暂未捕获新短信"
        }
        val q = query.trim()
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val rows = mutableListOf<String>()
        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
        )
        runCatching {
            app.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                val aIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                val bIdx = c.getColumnIndex(Telephony.Sms.BODY)
                val dIdx = c.getColumnIndex(Telephony.Sms.DATE)
                while (c.moveToNext() && rows.size < limit.coerceIn(1, 12)) {
                    val addr = if (aIdx >= 0) c.getString(aIdx).orEmpty().trim() else ""
                    val body = if (bIdx >= 0) c.getString(bIdx).orEmpty().replace('\n', ' ').trim() else ""
                    val date = if (dIdx >= 0) c.getLong(dIdx) else 0L
                    if (q.isEmpty() || addr.contains(q, ignoreCase = true) || body.contains(q, ignoreCase = true)) {
                        rows += "• [${fmt.format(Date(date))}] $addr：${body.take(90)}"
                    }
                }
            }
        }
        return if (rows.isEmpty()) {
            if (q.isEmpty()) "收件箱暂无短信" else "短信收件箱未找到包含「$q」的消息"
        } else {
            "✓ 零界面直读短信（${rows.size}条）：\n${rows.joinToString("\n")}"
        }
    }

    /** Reads latest OTP across BOTH NotificationListener AND Telephony.Sms.Inbox (< 10ms, offline). */
    fun readOtpUnified(sourceHint: String = ""): String {
        val fromNotice = ai.sol.next.personal.SolNoticeListenerService.readLatestVerificationCode(app, sourceHint)
        if (fromNotice.startsWith("✓")) return fromNotice
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return fromNotice
        }
        val cutoffMs = System.currentTimeMillis() - 10L * 60_000L
        val otpRegex = Regex("""(?<!\d)(\d{4,8})(?!\d)""")
        val kwRegex = Regex("""验证码|校验码|动态码|确认码|code|otp|verification""", RegexOption.IGNORE_CASE)
        runCatching {
            app.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val addr = c.getString(0).orEmpty()
                    val body = c.getString(1).orEmpty()
                    if (sourceHint.isNotBlank() && !addr.contains(sourceHint, ignoreCase = true) && !body.contains(sourceHint, ignoreCase = true)) {
                        continue
                    }
                    if (!kwRegex.containsMatchIn(body)) continue
                    val code = otpRegex.find(body)?.groupValues?.getOrNull(1)
                    if (!code.isNullOrBlank()) {
                        return "✓ 短信库直读验证码：$code（来源=$addr · 摘要=${body.replace('\n', ' ').take(48)}）"
                    }
                }
            }
        }
        return fromNotice
    }

    /** Launches or lists App Shortcuts via `LauncherApps` (with `cmd shortcut` shell fallback). */
    suspend fun launchAppShortcut(appPackageOrName: String, shortcutQuery: String): String = withContext(Dispatchers.IO) {
        val targetPkg = resolvePackageName(appPackageOrName)
        if (targetPkg.isBlank()) {
            return@withContext "未找到匹配「$appPackageOrName」的已安装应用"
        }
        val la = runCatching { app.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps }.getOrNull()
        if (la != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            val q = LauncherApps.ShortcutQuery().apply {
                setPackage(targetPkg)
                setQueryFlags(
                    LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED,
                )
            }
            val shortcuts = runCatching { la.getShortcuts(q, Process.myUserHandle()).orEmpty() }.getOrDefault(emptyList())
            if (shortcuts.isNotEmpty()) {
                val cleanQ = shortcutQuery.trim()
                if (cleanQ.isEmpty() || cleanQ.equals("list", ignoreCase = true)) {
                    val lines = shortcuts.take(10).map { "• ${it.shortLabel ?: it.id} (id=${it.id})" }
                    return@withContext "✓ $targetPkg 可用 App Shortcuts：\n${lines.joinToString("\n")}"
                }
                val hit = shortcuts.firstOrNull {
                    it.shortLabel?.toString()?.contains(cleanQ, ignoreCase = true) == true ||
                        it.longLabel?.toString()?.contains(cleanQ, ignoreCase = true) == true ||
                        it.id.equals(cleanQ, ignoreCase = true)
                }
                if (hit != null) {
                    val launched = runCatching {
                        la.startShortcut(hit, null, null)
                        true
                    }.getOrDefault(false)
                    if (launched) {
                        return@withContext "✓ 已通过 App Shortcut 零点击直达「${hit.shortLabel ?: hit.id}」($targetPkg)"
                    }
                }
            }
        }
        // Fallback: Shell `cmd shortcut` / Deep-Link catalog
        val dl = ai.sol.next.core.graph.SolDeepLinkCatalog.resolve(appPackageOrName, shortcutQuery)
        if (dl != null) {
            val safeUri = dl.uri.filterNot { it == '\'' || it == '\n' || it == '\r' || it == '\u0000' }
            val shellRes = shellRunner("am start -a android.intent.action.VIEW -d '$safeUri'")
            if (shellRes?.first == 0) {
                return@withContext "✓ 已通过 Deep-Link 零界面直达「${dl.appLabel}」(${dl.uri})"
            }
        }
        "未找到 $targetPkg 匹配「$shortcutQuery」的 App Shortcut（提示：非默认启动器时需 Shell 权限或改用 Deep-Link）"
    }

    /** Lightweight JSON-RPC 2.0 direct MCP / Web-API bridge (zero screen touch, SSRF & HTTPS-downgrade hardened). */
    suspend fun callMcpWebApi(endpointUrl: String, toolName: String, argumentsJson: String = "{}"): String =
        withContext(Dispatchers.IO) {
            val url = endpointUrl.trim()
            val parsedUrl = url.toHttpUrlOrNull()
                ?: return@withContext "MCP Web-API 地址无效：$url"
            val scheme = parsedUrl.scheme.lowercase(Locale.ROOT)
            val host = parsedUrl.host
                .removePrefix("[")
                .removeSuffix("]")
                .substringBefore('%')
                .trimEnd('.')
                .lowercase(Locale.ROOT)
            if (host.isBlank() || (scheme != "https" && scheme != "http")) {
                return@withContext "MCP Web-API 地址无效：$url"
            }
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
            // Block cleartext remote calls and private-network SSRF (RFC1918 / link-local / CGNAT / ULA / IPv4-mapped IPv6 / DNS rebinding).
            if (scheme == "http" && !isLoopback) {
                return@withContext "安全策略已拦截非 HTTPS 的远程 MCP 请求：$url"
            }
            if (!isLoopback) {
                val guardBlocker = ai.sol.next.core.hyper.SolBrowserSafetyGuard.validateUrl(url)
                if (guardBlocker != null) {
                    return@withContext "安全策略已拦截指向内网或非法地址的 MCP 请求：${guardBlocker.reason}"
                }
            }
            val resolvedAddrs = runCatching { InetAddress.getAllByName(host).toList() }.getOrElse {
                return@withContext "MCP Web-API 域名解析失败：$host"
            }
            if (resolvedAddrs.isEmpty()) {
                return@withContext "MCP Web-API 域名未解析到有效地址：$host"
            }
            val pinnedAddrs = if (isLoopback) {
                val loopbackOnly = resolvedAddrs.filter { it.isLoopbackAddress }
                if (loopbackOnly.isEmpty()) {
                    return@withContext "安全策略已拦截异常环回解析地址：$host"
                }
                loopbackOnly
            } else {
                if (resolvedAddrs.any { isBlockedPrivateOrSpecialAddress(it) }) {
                    return@withContext "安全策略已拦截解析到内网/保留 IP 的 MCP 请求：$host"
                }
                resolvedAddrs
            }
            val parsedArgs = runCatching { Json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject }.getOrNull()
                ?: buildJsonObject {}
            val payload = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", System.currentTimeMillis())
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", toolName.trim())
                    put("arguments", parsedArgs)
                })
            }.toString()
            // Pin validated DNS answers into the per-call client and keep redirects disabled so
            // neither DNS rebinding nor 3xx HTTPS->HTTP downgrade / redirect-SSRF can bypass checks.
            val pinnedClient = http.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val norm = hostname.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)
                        if (norm != host) {
                            throw UnknownHostException("Blocked unexpected DNS lookup for $hostname")
                        }
                        return pinnedAddrs
                    }
                })
                .build()
            runCatching {
                val req = Request.Builder()
                    .url(parsedUrl)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("Accept", "application/json")
                    .build()
                pinnedClient.newCall(req).execute().use { resp ->
                    if (resp.isRedirect) {
                        val location = resp.header("Location").orEmpty()
                        val downgraded = location.startsWith("http://", ignoreCase = true)
                        return@withContext if (downgraded) {
                            "安全策略已拦截 MCP HTTPS→HTTP 降级重定向（HTTP ${resp.code}）"
                        } else {
                            "安全策略已拦截 MCP 响应重定向（HTTP ${resp.code}），请配置最终直连地址"
                        }
                    }
                    val body = resp.body?.string().orEmpty().take(1200)
                    if (resp.isSuccessful) "✓ MCP Web-API 直连成功($toolName)：$body"
                    else "MCP Web-API 调用失败 HTTP ${resp.code}：${body.take(200)}"
                }
            }.getOrElse { "MCP Web-API 异常：${it.message}" }
        }

    private fun isBlockedPrivateOrSpecialAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val b = addr.address
        return when (b.size) {
            4 -> isBlockedIpv4Bytes(
                b[0].toInt() and 0xFF,
                b[1].toInt() and 0xFF,
                b[2].toInt() and 0xFF,
            )
            16 -> {
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                // IPv6 ULA fc00::/7, link-local fe80::/10, site-local fec0::/10, multicast ff00::/8
                if ((b0 and 0xFE) == 0xFC) return true
                if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
                if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
                if (b0 == 0xFF) return true
                // IPv4-mapped (::ffff:a.b.c.d) or IPv4-compatible (::a.b.c.d)
                val prefixZero10 = (0 until 10).all { b[it] == 0.toByte() }
                val isMapped = prefixZero10 && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
                val isCompat = prefixZero10 && b[10] == 0.toByte() && b[11] == 0.toByte()
                if (isMapped || isCompat) {
                    isBlockedIpv4Bytes(
                        b[12].toInt() and 0xFF,
                        b[13].toInt() and 0xFF,
                        b[14].toInt() and 0xFF,
                    )
                } else {
                    false
                }
            }
            else -> true
        }
    }

    private fun isBlockedIpv4Bytes(b0: Int, b1: Int, b2: Int): Boolean =
        b0 == 0 ||
            b0 == 10 ||
            b0 == 127 ||
            (b0 == 100 && b1 in 64..127) || // CGNAT 100.64.0.0/10
            (b0 == 169 && b1 == 254) || // Link-local / cloud metadata 169.254.0.0/16
            (b0 == 172 && b1 in 16..31) || // RFC1918
            (b0 == 192 && b1 == 168) || // RFC1918
            (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) || // IETF protocol / TEST-NET-1
            (b0 == 198 && b1 in 18..19) || // Benchmark 198.18.0.0/15
            b0 >= 224 // Multicast & reserved

    private fun resolvePackageName(appQuery: String): String {
        val clean = appQuery.trim()
        if (clean.contains('.') && !clean.contains(' ')) return clean
        SolOsAccessibilityService.resolveInstalledPackage(app, clean)?.let { return it.first }
        val known = mapOf(
            "微信" to "com.tencent.mm",
            "wechat" to "com.tencent.mm",
            "支付宝" to "com.eg.android.AlipayGphone",
            "alipay" to "com.eg.android.AlipayGphone",
            "钉钉" to "com.alibaba.android.rimet",
            "飞书" to "com.ss.android.lark",
            "淘宝" to "com.taobao.taobao",
            "高德" to "com.autonavi.minimap",
            "美团" to "com.sankuai.meituan",
            "抖音" to "com.ss.android.ugc.aweme",
            "小红书" to "com.xingin.xhs",
            "qq" to "com.tencent.mobileqq",
        )
        known[clean.lowercase()]?.let { return it }
        val pm = app.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val hit = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
            .firstOrNull { it.loadLabel(pm)?.toString()?.contains(clean, ignoreCase = true) == true }
        return hit?.activityInfo?.packageName.orEmpty()
    }
}
