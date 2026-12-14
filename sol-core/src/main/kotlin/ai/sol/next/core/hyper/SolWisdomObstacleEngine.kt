/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.SolTaskRun
import java.util.Locale

/**
 * **Sol Next Generalized Common-Sense Wisdom & Autonomous Obstacle Self-Healing Engine (`SolWisdomObstacleEngine`)**
 *
 * Moves mobile automation beyond brittle rule-following into resourceful, human-like problem solving:
 *  1. **Zero-LLM `<0.5ms` Live Obstacle Analysis** across universal real-world mobile friction:
 *     - Dismissible login walls (`暂不登录` / `跳过` / `先逛逛`) — skip cleanly instead of nagging the user!
 *     - Offline / network failures — self-heal via `wifi_on` + retry instead of giving up!
 *     - Missing location / system permission prerequisites — authorize transient System Settings fix & return!
 *     - Empty search / sold-out / no direct route / closed merchant — pivot keywords, broaden hub/date, or select high-rated equivalent!
 *     - App crash / frozen blank screen — recover via back / pull-to-refresh / clean reopen!
 *     - Freshly installed app onboarding & App Store download progress — smooth end-to-end continuation!
 *  2. **Generalized Equivalent-App Fallback** when a target app is unavailable AND the user did not
 *     impose a strict single-app mandate.
 */
object SolWisdomObstacleEngine {
    enum class ObstacleKind {
        NONE,
        DISMISSIBLE_LOGIN_MODAL,
        NETWORK_OFFLINE,
        LOCATION_OR_PERMISSION_OFF,
        EMPTY_OR_SOLD_OUT,
        APP_CRASH_OR_STUCK,
        FRESH_INSTALL_ONBOARDING,
        STORE_DOWNLOAD_IN_PROGRESS,
    }

    data class WisdomAdvice(
        val kind: ObstacleKind,
        val coachHint: String,
        val compactTag: String,
        val needsSystemSettingsScope: Boolean = false,
        val needsAppStoreScope: Boolean = false,
    )

    private val LOGIN_CUE_RE = Regex(
        """(请先登录|一键登录|手机号验证码登录|短信验证码登录|扫码登录|立即登录|账号登录|sign\s+in\s+to\s+continue|log\s+in\s+required)""",
        RegexOption.IGNORE_CASE,
    )
    private val LOGIN_ESCAPE_BTN_RE = Regex(
        """^(?:暂不登录|跳过登录|跳过|先逛逛|随便逛逛|随便看看|游客浏览|游客体验|以后再说|稍后再说|暂不|关闭|skip|not\s+now|maybe\s+later|continue\s+as\s+guest|browse\s+first)$""",
        RegexOption.IGNORE_CASE,
    )
    private val ACCOUNT_REQUIRED_GOAL_RE = Regex(
        """(我的订单|查我的|我的收藏|我的账单|我的购物车|发微信|发消息|发评论|点赞|关注|发帖|下单|付款|支付|签到|领积分|my\s+orders?|my\s+account|send\s+message|post\s+comment)""",
        RegexOption.IGNORE_CASE,
    )
    private val OFFLINE_SCREEN_RE = Regex(
        """(当前无网络连接|无网络连接|没有网络连接|网络不可用|网络异常|网络不给力|网络连接失败|请检查网络|加载失败.{0,8}重试|无法连接网络|no\s+internet|network\s+unavailable|you\s+are\s+offline|check\s+your\s+connection)""",
        RegexOption.IGNORE_CASE,
    )
    private val LOCATION_PERM_OFF_RE = Regex(
        """(定位服务未开启|未开启定位|开启定位服务|无法获取当前位置|获取位置失败|请开启位置权限|需要位置权限|需要定位权限|去开启定位|location\s+services?\s+(?:are\s+)?(?:disabled|off)|enable\s+location|turn\s+on\s+location)""",
        RegexOption.IGNORE_CASE,
    )
    private val EMPTY_OR_SOLD_OUT_RE = Regex(
        """(暂无相关结果|没有找到相关|搜索无结果|未找到相关|换个关键词试试|暂无搜索结果|暂无结果|已售罄|已售完|暂无余票|全部订满|暂无可订|暂无直达|暂未找到直达|已打烊|暂停营业|休息中|no\s+results?\s+found|nothing\s+found|sold\s+out|out\s+of\s+stock|no\s+direct\s+(?:trains?|flights?|routes?))""",
        RegexOption.IGNORE_CASE,
    )
    private val APP_CRASH_OR_STUCK_RE = Regex(
        """(屡次停止运行|已停止运行|无响应|等待还是关闭|页面出错了|网页无法打开|服务器开小差|系统繁忙|502\s+bad\s+gateway|503\s+service|app\s+keeps\s+stopping|isn't\s+responding)""",
        RegexOption.IGNORE_CASE,
    )
    private val FRESH_ONBOARDING_RE = Regex(
        """(用户协议|隐私政策|隐私保护指引|服务协议|欢迎使用|开启体验|立即体验|开始体验|privacy\s+policy|terms\s+of\s+(?:service|use)|get\s+started)""",
        RegexOption.IGNORE_CASE,
    )
    private val ONBOARDING_PROCEED_BTN_RE = Regex(
        """^(?:同意并继续|同意并进入|同意并使用|同意并开启|已阅读并同意|同意|开启体验|立即体验|开始体验|进入首页|跳过引导|agree\s+and\s+continue|accept\s+and\s+continue|accept|agree|get\s+started)$""",
        RegexOption.IGNORE_CASE,
    )
    private val STORE_PROGRESS_RE = Regex(
        """(下载中|正在下载|安装中|正在安装|等待下载|等待中|校验中|downloading|installing|pending|\b\d{1,3}\s*%)""",
        RegexOption.IGNORE_CASE,
    )
    private val STRICT_SINGLE_APP_MANDATE_RE = Regex(
        """(只用|仅用|必须用|一定要用|只能用|别用其他|不要用网页|只用.{0,12}(?:app|应用)|only\s+use|exclusively\s+use|must\s+use)""",
        RegexOption.IGNORE_CASE,
    )

    private val EQUIVALENT_APP_GROUPS: List<List<String>> = listOf(
        listOf("去哪儿", "携程", "飞猪", "同程旅行", "铁路12306"),
        listOf("高德地图", "百度地图", "腾讯地图"),
        listOf("美团", "大众点评", "饿了么"),
        listOf("淘宝", "京东", "拼多多", "1688"),
        listOf("抖音", "快手", "小红书", "哔哩哔哩"),
        listOf("网易云音乐", "QQ音乐", "酷狗音乐"),
        listOf("滴滴出行", "高德打车", "花小猪打车"),
        listOf("微信", "QQ", "飞书", "钉钉"),
    )

    fun isStrictSingleAppMandate(goalText: String): Boolean =
        goalText.isNotBlank() && STRICT_SINGLE_APP_MANDATE_RE.containsMatchIn(goalText)

    fun suggestEquivalentApps(missingApp: String, goalText: String = ""): List<String> {
        val clean = missingApp.trim()
        if (clean.isEmpty() || isStrictSingleAppMandate(goalText)) return emptyList()
        val low = clean.lowercase(Locale.ROOT)
        for (group in EQUIVALENT_APP_GROUPS) {
            val idx = group.indexOfFirst { member ->
                val ml = member.lowercase(Locale.ROOT)
                low == ml || low.contains(ml) || ml.contains(low)
            }
            if (idx >= 0) {
                return group.filterIndexed { i, _ -> i != idx }.take(3)
            }
        }
        return emptyList()
    }

    /**
     * Analyzes the live screen snapshot in `< 0.5ms` to surface resourceful, human-like recovery
     * actions for common real-world obstacles without blocking execution or nagging the user.
     */
    fun analyzeLiveScreen(
        snapshot: UiSnapshot?,
        goalText: String = "",
    ): WisdomAdvice? {
        if (snapshot == null || snapshot.isGameOrCanvas) return null
        val labels = snapshot.elements.take(40).map { it.displayName.trim() }.filter { it.isNotEmpty() }
        val fullText = buildString {
            if (snapshot.ocrSummary.isNotBlank()) append(snapshot.ocrSummary.take(800)).append(' ')
            labels.forEach { append(it).append(' ') }
        }.trim()
        if (fullText.isEmpty()) return null

        // 1. Official App Store download / install lifecycle guidance
        if (SolTaskRun.isOfficialAppStorePackage(snapshot.pkg)) {
            val openBtn = snapshot.elements.firstOrNull { el ->
                el.enabled && el.clickable &&
                    Regex("""^(?:打开|启动|立即打开|open|launch)$""", RegexOption.IGNORE_CASE).matches(el.displayName.trim())
            }
            if (openBtn != null) {
                return WisdomAdvice(
                    kind = ObstacleKind.STORE_DOWNLOAD_IN_PROGRESS,
                    compactTag = "store_install_ready_open",
                    needsAppStoreScope = true,
                    coachHint = "\n⚡ [智慧闭环 · 安装完成] 应用商店已显示「${openBtn.displayName}」(#${openBtn.id})！请立刻点击 #${openBtn.id} 打开刚装好的应用，无缝继续完成用户原任务！",
                )
            }
            if (STORE_PROGRESS_RE.containsMatchIn(fullText)) {
                return WisdomAdvice(
                    kind = ObstacleKind.STORE_DOWNLOAD_IN_PROGRESS,
                    compactTag = "store_downloading",
                    needsAppStoreScope = true,
                    coachHint = "\n⏳ [智慧闭环 · 下载安装中] 应用正在商店下载或安装，可调用 `ui_navigate(action=\"wait\", duration_ms=3500)` 短暂等待进度完成，出现「打开」或安装完成后立即切入应用继续原任务！",
                )
            }
        }

        // 2. Dismissible Login Modal — NEVER give up or nag user when skip/guest is right on screen!
        if (LOGIN_CUE_RE.containsMatchIn(fullText) && !ACCOUNT_REQUIRED_GOAL_RE.containsMatchIn(goalText)) {
            val escapeBtn = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    LOGIN_ESCAPE_BTN_RE.matches(el.displayName.trim())
            }
            if (escapeBtn != null) {
                return WisdomAdvice(
                    kind = ObstacleKind.DISMISSIBLE_LOGIN_MODAL,
                    compactTag = "dismissible_login_skip",
                    coachHint = "\n💡 [智慧绕过 · 可跳过登录] 当前为非必需登录弹窗，且页面存在「${escapeBtn.displayName}」(#${escapeBtn.id})。请直接点击 #${escapeBtn.id} 跳过登录继续执行原任务，无需打断用户！",
                )
            }
        }

        // 3. Offline / Network Failure — autonomously enable Wi-Fi & retry!
        if (OFFLINE_SCREEN_RE.containsMatchIn(fullText)) {
            return WisdomAdvice(
                kind = ObstacleKind.NETWORK_OFFLINE,
                compactTag = "network_offline_heal",
                coachHint = "\n💡 [智慧自救 · 网络离线] 检测到断网或网络异常，切勿直接向用户报错放弃！请先调用 `sys_action(op=\"control\", target=\"wifi_on\")` 尝试开启 Wi-Fi，短暂等待后点击页面「重试/刷新」恢复继续执行原任务。",
            )
        }

        // 4. Location / Runtime System Permission Off — authorize transient Settings fix & return!
        if (LOCATION_PERM_OFF_RE.containsMatchIn(fullText)) {
            return WisdomAdvice(
                kind = ObstacleKind.LOCATION_OR_PERMISSION_OFF,
                compactTag = "location_permission_heal",
                needsSystemSettingsScope = true,
                coachHint = "\n💡 [智慧自救 · 定位/权限未开启] 检测到应用提示定位或权限未开启，已临时放行系统设置权限页：请点击「去开启/去设置/允许」打开对应定位或运行时权限后立即 `back` 返回原 App 继续任务（绝不触碰支付或删除项）！",
            )
        }

        // 5. Freshly Installed App Onboarding / Privacy Consent
        if (snapshot.elements.size <= 18 && FRESH_ONBOARDING_RE.containsMatchIn(fullText)) {
            val proceedBtn = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    ONBOARDING_PROCEED_BTN_RE.matches(el.displayName.trim())
            }
            if (proceedBtn != null) {
                return WisdomAdvice(
                    kind = ObstacleKind.FRESH_INSTALL_ONBOARDING,
                    compactTag = "fresh_onboarding_accept",
                    coachHint = "\n⚡ [智慧闭环 · 新装应用首启引导] 检测到首次启动协议/引导页，请直接点击「${proceedBtn.displayName}」(#${proceedBtn.id}) 进入主界面继续原任务！",
                )
            }
        }

        // 6. Empty Search / Sold Out / No Direct Route — creative human-like pivot!
        if (EMPTY_OR_SOLD_OUT_RE.containsMatchIn(fullText)) {
            return WisdomAdvice(
                kind = ObstacleKind.EMPTY_OR_SOLD_OUT,
                compactTag = "empty_or_sold_out_pivot",
                coachHint = "\n💡 [智慧变通 · 无结果/售罄/无直达] 切勿原地死磕或直接放弃！立即举一反三变通：① 缩短或泛化搜索词去掉冗余修饰；② 改查临近中转方案、相邻站点/商圈或同价位高评分可替代项；③ 在最终汇报中如实说明优选替代方案及原因。",
            )
        }

        // 7. App Crash / Frozen / Server Error — recover cleanly!
        if (APP_CRASH_OR_STUCK_RE.containsMatchIn(fullText)) {
            return WisdomAdvice(
                kind = ObstacleKind.APP_CRASH_OR_STUCK,
                compactTag = "app_crash_recover",
                coachHint = "\n💡 [智慧自救 · 应用异常/页面报错] 检测到页面报错或应用无响应：优先点「重试/重新加载」，或 `ui_navigate(action=\"back\")` / 重新 `app_open` 恢复后再继续原任务！",
            )
        }

        return null
    }
}
