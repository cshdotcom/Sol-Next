/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import java.util.Locale

/**
 * Unified, pure-JVM Payment-Only Confirmation Policy Guard.
 *
 * By default (`allowPayment = false`, `allowWechat = true`, `allowSensitiveAppsAndSystem = true`),
 * ONLY payment / transfer / checkout actions pause to ask user confirmation; all other operations
 * (WeChat, messaging, settings, general apps, etc.) execute directly without interrupting the user.
 */
object SolSensitiveGuard {
    enum class SensitiveCategory(
        val key: String,
        val label: String,
        val dialogTitle: String,
        val subtitle: String,
    ) {
        PAYMENT(
            key = "PAYMENT",
            label = "付款与交易",
            dialogTitle = "付款与交易操作确认",
            subtitle = "检测到付款、转账、下单或资金变动，默认需经你确认后放行",
        ),
        WECHAT(
            key = "WECHAT",
            label = "微信应用操作",
            dialogTitle = "微信应用确认",
            subtitle = "默认直接操作微信；仅涉及付款转账时才会请求确认",
        ),
        SENSITIVE_APP_OR_SYSTEM(
            key = "SENSITIVE_APP_OR_SYSTEM",
            label = "应用与系统操作",
            dialogTitle = "系统操作确认",
            subtitle = "默认直接执行；仅涉及付款转账时才会请求确认",
        ),
    }

    data class SensitivePolicy(
        val allowPayment: Boolean = false,
        val allowWechat: Boolean = true,
        val allowSensitiveAppsAndSystem: Boolean = true,
    ) {
        fun isAllowed(category: SensitiveCategory): Boolean = when (category) {
            SensitiveCategory.PAYMENT -> allowPayment
            SensitiveCategory.WECHAT -> allowWechat
            SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> allowSensitiveAppsAndSystem
        }

        companion object {
            /** Canonical Payment-Only Confirmation policy: ONLY real payment/transfer/checkout pauses. */
            fun paymentOnly(): SensitivePolicy = SensitivePolicy(
                allowPayment = false,
                allowWechat = true,
                allowSensitiveAppsAndSystem = true,
            )
        }
    }

    data class SensitiveDecision(
        val category: SensitiveCategory,
        val title: String,
        val detail: String,
        val requiresConfirmation: Boolean,
    )

    private val BENIGN_SETTINGS_REGEX = Regex(
        "(支付宝会员|会员积分|领积分|领取积分|赚积分|攒积分|做任务赚积分|每日签到|签到领积分|全部领取|一键领取|立即领取|免费领取|立即签到|去完成|去逛逛|去浏览|去看看|逛一逛|逛逛|浏览\\s*\\d+\\s*秒|积分兑换|蚂蚁森林|蚂蚁庄园|芭芭农场|" +
            "密码与安全|支付设置|支付管理|支付保护|支付方式|付款方式|微信支付分|微信支付设置|支付宝设置|清理缓存|清除缓存|" +
            "(?:查看|查询|查一下|看看|浏览|核对|统计|汇总|导出)?(?:转账记录|交易记录|付款记录|支付记录|消费记录|充值记录|提现记录|红包记录|账单明细|交易明细|收支明细|消费明细|历史账单|月账单|年账单|查询账单|查看账单|查账单)|" +
            "(?:查看|出示|打开|展示|亮出)?付款码|" +
            "(?:取消|关闭|停用|退订|解除|放弃|暂不|不要|别再|别去|别|不用|切勿|严禁|禁止|先别|勿|不准|停止|停在)(?:自动续费|连续包月|连续包年|免密支付|免密付款|小额免密|付款|支付|下单|提交订单|结算|购买|买单|转账|充值|发红包|扣款)(?:前|之前)?|" +
            "文件传输助手|文件传输|传输文件|蓝牙传输|数据迁移|隔空投送|" +
            "\\b(?:file|data|photo|video|media|bluetooth)\\s+transfer(?:s|ring)?\\b|" +
            "\\btransfer\\s+(?:files?|photos?|videos?|data|documents?)\\b|" +
            "\\b(?:view|check|show|list)\\s+(?:transfer\\s+history|payment\\s+history|billing|transactions|receipts)\\b|" +
            "\\b(?:cancel|disable|turn\\s+off|stop\\s+before|do\\s+not|don't|never|avoid|without)\\s+(?:auto[- ]?renew(?:al)?|payment|paying|pay|checkout|order|ordering|transfer|purchas(?:e|ing))\\b)",
        RegexOption.IGNORE_CASE,
    )

    private val POINTS_OR_TASK_SCREEN_REGEX = Regex(
        "(支付宝会员|赚积分|领积分|领取积分|做任务赚积分|全部领取|一键领取|浏览.{0,4}秒|逛一逛得积分|每日签到|任务中心|蚂蚁森林|蚂蚁庄园|芭芭农场)",
    )

    private val PAYMENT_ACTION_REGEX = Regex(
        "(确认支付|立即支付|去支付|确认付款|立即付款|去付款|支付密码|交易密码|确认转账|立即转账|转账给|(?:向|给)[^，,。；;\\s]{1,10}转账|转账\\s*[¥￥$]?\\d+|汇款|打款|确认提现|立即提现|提现到|立即充值|确认充值|充值\\s*[¥￥$]?\\d+|确认下单|立即下单|提交订单|立即购买|发红包|免密支付|开通会员|开通自动续费|去结算|立即结算|买单|结账|(?:付款|支付)\\s*[¥￥$€£]\\s*\\d+|\\bconfirm\\s+payment\\b|\\bpay\\s+now\\b|\\bpay\\s*[¥￥$€£]\\s*\\d+|\\bcheckout\\b|\\bplace\\s+order\\b|\\bwire\\s+money\\b|\\bsend\\s+money\\b|\\btransfer\\s+(?:money|funds|[¥￥$€£]?\\d+))",
        RegexOption.IGNORE_CASE,
    )

    private val EXACT_PAYMENT_BUTTON_REGEX = Regex(
        "^(?:付款|支付|去付款|去支付|转账|汇款|提现|充值|结算|买单|结账|下单|pay|checkout|purchase)$",
        RegexOption.IGNORE_CASE,
    )

    private val HARD_CASHIER_SCREEN_REGEX = Regex(
        "(收银台|请输入支付密码|输入交易密码|指纹支付|刷脸支付|人脸支付|确认支付|立即支付|确认付款|立即付款|确认转账|立即转账|confirm\\s+payment|pay\\s+now)",
        RegexOption.IGNORE_CASE,
    )

    private val ACTIVE_CASHIER_SCREEN_REGEX = Regex(
        "(收银台|请输入支付密码|输入交易密码|支付密码|指纹支付|刷脸支付|人脸支付|确认支付|立即支付|确认付款|立即付款|确认转账|立即转账|确认并支付|confirm\\s+payment|pay\\s+now)",
        RegexOption.IGNORE_CASE,
    )

    private val NON_CHECKOUT_BROWSE_SCREEN_REGEX = Regex(
        "(加入购物车|进店逛逛|商品详情|宝贝评价|交易成功|已签收|查看物流|申请售后|再次购买|我的订单|历史订单)",
    )

    /** Free / routine in-game actions that MUST NEVER trigger false payment pauses! */
    private val SAFE_IN_GAME_FREE_ACTION_REGEX = Regex(
        "(免费领取|免费召唤|免费抽|免费十连|免费刷新|每日签到|签到领奖|领取奖励|领取|领奖|召唤|师门任务|师门|主线任务|主线|支线|除暴|修行|刷道|日常任务|确认出战|出战|参战|自动战斗|取消自动|使用|装备|一键穿戴|穿戴|强化|升级|加点|卖出铜币|出售铜币|分解|合成|跳过|关闭|返回|继续|完成任务|接取任务|寻路|前往|开始游戏|开始匹配|确认匹配|挑战|进入副本|出牌|不出|抢地主|叫地主|托管|free\\s+claim|claim\\s+reward|equip|use|summon|auto\\s+battle|start\\s+game|play|close|skip)",
        RegexOption.IGNORE_CASE,
    )

    /** Ironclad in-game recharge / IAP target lock (catches raw canvas taps resolved via OCR!). */
    private val GAME_RECHARGE_ACTION_REGEX = Regex(
        "(首充|首冲|累充|续充|立即充值|确认充值|充值中心|充值元宝|充值点券|充值仙玉|充值灵玉|充值钻石|充值|钻石购买|购买钻石|买钻石|购买元宝|买元宝|购买点券|买点券|购买仙玉|买仙玉|购买灵玉|买灵玉|购买礼包|特惠礼包|直购礼包|限时礼包|超值礼包|创世结晶|古老梦华|月卡|季卡|大月卡|战令解锁|解锁战令|开通战令|进阶战令|购买体力|VIP礼包|立即支付|确认支付|微信支付|支付宝|华为支付|小米支付|苹果支付|渠道支付|[¥￥$€£]\\s*\\d+(?:\\.\\d+)?|(?:^|[\\s（(])(?:6|12|18|30|68|98|128|198|328|648)\\s*元(?:$|[\\s）)])|\\b(?:top[- ]?up|recharge|iap|buy\\s+(?:gems?|diamonds?|coins?|pack|pass|crystals?))\\b)",
        RegexOption.IGNORE_CASE,
    )

    private val GAME_PAYMENT_CHECKOUT_SCREEN_REGEX = Regex(
        "(收银台|请输入支付密码|输入交易密码|指纹支付|刷脸支付|确认支付|立即支付|选择支付方式|支付方式|微信支付|支付宝支付|实付款|应付金额|订单金额|华为支付|小米支付|OPPO支付|vivo支付|Google\\s*Play|App\\s*Store)",
        RegexOption.IGNORE_CASE,
    )

    private val GAME_PRICE_TIER_REGEX = Regex(
        """(?:[¥￥$]\s*\d+(?:\.\d+)?|(?:^|[\s（(])(?:6|12|18|30|68|98|128|198|328|648)\s*元(?:$|[\s）)]))""",
    )

    private val WECHAT_REGEX = Regex(
        "(com\\.tencent\\.mm|微信|wechat|朋友圈|公众号|小程序)",
        RegexOption.IGNORE_CASE,
    )

    private val FINANCE_APP_REGEX = Regex(
        "(com\\.eg\\.android\\.alipaygphone|alipay|支付宝|云闪付|com\\.unionpay|中国银行|工商银行|建设银行|农业银行|招商银行|交通银行|邮储银行|平安口袋银行|中信银行|浦发银行|兴业银行|民生银行|光大银行|网商银行|微众银行|手机银行|证券|炒股|同花顺|东方财富|雪球app|雪球股票|打开雪球|com\\.xueqiu|数字人民币|(?:华为|小米|荣耀|oppo|vivo|三星|苹果|系统|手机|零钱|电子|数字)钱包|com\\.huawei\\.wallet|com\\.mipay\\.wallet|com\\.finshell\\.wallet|com\\.google\\.android\\.apps\\.walletnfcrel|com\\.icbc|com\\.chinamworld|cmb\\.pb|com\\.android\\.bankabc|com\\.bankcomm|com\\.pingan\\.paces|com\\.cib\\.cibmb|com\\.spdbccc|com\\.ecitic)",
        RegexOption.IGNORE_CASE,
    )

    private val EXACT_FINANCE_APP_NAMES = setOf("钱包", "雪球", "wallet")

    private val DESTRUCTIVE_SYSTEM_REGEX = Regex(
        "(永久删除|删除全部|清空全部|清空聊天|删除聊天|删除联系人|注销账号|销户|卸载|格式化|恢复出厂|抹掉数据|刷机|factory reset|rm\\s+-rf|pm\\s+uninstall|pm\\s+clear)",
        RegexOption.IGNORE_CASE,
    )

    // Exclude chat "发送" / "send" and non-payment "立即领取/立即签到/去完成" so routine actions NEVER trip payment confirmation!
    private val GENERIC_COMMIT_LABELS = setOf(
        "确认", "确定", "继续", "支付", "确定支付", "确认付款", "confirm", "pay", "submit",
    )

    private val GENERIC_COMMIT_REGEX = Regex(
        """(?:^|[\s点击按选])(?:确认|确定|继续|支付|付款|下单|提交|确定支付|下一步|confirm|pay|checkout|submit)(?:按钮|键)?(?:\s|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val SAFE_EXIT_LABELS = setOf("取消", "返回", "关闭", "放弃", "跳过", "×", "✕", "✖", "x", "cancel", "back", "close", "skip")

    fun stripBenignSettingsPhrases(raw: String): String =
        BENIGN_SETTINGS_REGEX.replace(raw, " ").replace(Regex("\\s+"), " ").trim()

    fun isPointsOrTaskScreen(screenText: String): Boolean =
        screenText.isNotBlank() && POINTS_OR_TASK_SCREEN_REGEX.containsMatchIn(screenText)

    fun isPaymentScreen(screenText: String): Boolean {
        val cleaned = stripBenignSettingsPhrases(screenText)
        if (cleaned.isEmpty()) return false
        if (HARD_CASHIER_SCREEN_REGEX.containsMatchIn(cleaned)) return true
        if (isPointsOrTaskScreen(screenText)) return false
        if (NON_CHECKOUT_BROWSE_SCREEN_REGEX.containsMatchIn(cleaned)) return false
        return ACTIVE_CASHIER_SCREEN_REGEX.containsMatchIn(cleaned)
    }

    /**
     * Strict live game checkout / recharge store detector: NEVER falsely fires from a single passive corner
     * HUD "首充" badge, while catching real payment cashiers and multi-tier recharge walls (`¥6` + `¥648`)!
     */
    fun isGamePaymentCheckoutScreen(screenText: String): Boolean {
        val cleaned = stripBenignSettingsPhrases(screenText)
        if (cleaned.isEmpty()) return false
        if (GAME_PAYMENT_CHECKOUT_SCREEN_REGEX.containsMatchIn(cleaned)) return true
        return GAME_PRICE_TIER_REGEX.findAll(cleaned).map { it.value.trim() }.distinct().count() >= 2
    }

    fun isWechatPackageOrName(value: String): Boolean {
        val clean = value.trim()
        return clean.isNotEmpty() && WECHAT_REGEX.containsMatchIn(clean)
    }

    fun isFinancePackageOrName(value: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty()) return false
        if (clean.lowercase(Locale.ROOT) in EXACT_FINANCE_APP_NAMES) return true
        return FINANCE_APP_REGEX.containsMatchIn(clean)
    }

    /** Evaluates entering/opening an app or deep link (used by BOTH fast-path launchers and `app_open`). */
    fun evaluateAppEntry(
        appOrPkg: String,
        query: String = "",
        policy: SensitivePolicy = SensitivePolicy(),
        turnApprovedCategories: Set<SensitiveCategory> = emptySet(),
    ): SensitiveDecision? {
        val rawCombined = "$appOrPkg $query".trim()
        if (rawCombined.isEmpty()) return null
        val sanitizedCombined = stripBenignSettingsPhrases(rawCombined)
        val sanitizedApp = stripBenignSettingsPhrases(appOrPkg)
        val sanitizedQuery = stripBenignSettingsPhrases(query)
        if (sanitizedCombined.isEmpty()) return null

        val category = when {
            PAYMENT_ACTION_REGEX.containsMatchIn(sanitizedCombined) -> SensitiveCategory.PAYMENT
            isWechatPackageOrName(sanitizedApp) || isWechatPackageOrName(sanitizedQuery) -> SensitiveCategory.WECHAT
            DESTRUCTIVE_SYSTEM_REGEX.containsMatchIn(sanitizedCombined) -> SensitiveCategory.SENSITIVE_APP_OR_SYSTEM
            isFinancePackageOrName(sanitizedApp) || isFinancePackageOrName(sanitizedQuery) -> SensitiveCategory.SENSITIVE_APP_OR_SYSTEM
            else -> return null
        }

        val allowed = policy.isAllowed(category) ||
            (category != SensitiveCategory.PAYMENT && category in turnApprovedCategories)
        val targetSummary = if (query.isNotBlank()) "「${appOrPkg.trim()} · ${query.trim().take(28)}」" else "「${appOrPkg.trim()}」"
        val detail = when (category) {
            SensitiveCategory.PAYMENT -> "即将进入支付/资金相关页面：$targetSummary，是否允许继续？"
            SensitiveCategory.WECHAT -> "即将打开或进入敏感应用 $targetSummary。你可在设置中开启「允许直接操作微信」，或点击下方「本次任务允许」。"
            SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> "即将打开金融/敏感应用 $targetSummary，是否允许继续操作？"
        }
        return SensitiveDecision(
            category = category,
            title = category.dialogTitle,
            detail = detail,
            requiresConfirmation = !allowed,
        )
    }

    /** Evaluates any UI-mutating or system tool call during closed-loop execution. */
    fun evaluateAction(
        toolName: String,
        actionText: String,
        currentPackage: String = "",
        screenText: String = "",
        policy: SensitivePolicy = SensitivePolicy(),
        turnApprovedCategories: Set<SensitiveCategory> = emptySet(),
        isGameCanvas: Boolean = false,
    ): SensitiveDecision? {
        val rawAction = actionText.trim()
        val cleanAction = stripBenignSettingsPhrases(rawAction)
        val cleanPkg = currentPackage.trim()
        if (cleanAction.isEmpty() && cleanPkg.isEmpty()) return null
        if (rawAction.isNotEmpty() && cleanAction.isEmpty() && !isWechatPackageOrName(cleanPkg) && !isFinancePackageOrName(cleanPkg)) {
            return null
        }

        val lowerAction = cleanAction.lowercase(Locale.ROOT)
        val isSafeExit = lowerAction in SAFE_EXIT_LABELS
        if (isGameCanvas) {
            if (isSafeExit) return null
            if (GAME_RECHARGE_ACTION_REGEX.containsMatchIn(cleanAction)) {
                return SensitiveDecision(
                    category = SensitiveCategory.PAYMENT,
                    title = SensitiveCategory.PAYMENT.dialogTitle,
                    detail = "检测到游戏内充值/付费购买目标「${cleanAction.take(48)}」，默认已锁止防误氪；如需放行请亲自确认。",
                    requiresConfirmation = !policy.allowPayment,
                )
            }
            if (SAFE_IN_GAME_FREE_ACTION_REGEX.containsMatchIn(cleanAction)) return null
        }

        val onPaymentScreen = if (isGameCanvas) isGamePaymentCheckoutScreen(screenText) else isPaymentScreen(screenText)
        val isGenericCommit = !isSafeExit && (
            lowerAction in GENERIC_COMMIT_LABELS ||
                GENERIC_COMMIT_LABELS.any { tok -> lowerAction.startsWith("$tok ") || lowerAction.endsWith(" $tok") } ||
                GENERIC_COMMIT_REGEX.containsMatchIn(lowerAction)
            )
        val isExactPaymentButton = toolName in setOf("ui_click", "ui_action_chain", "ui_compound_action") &&
            EXACT_PAYMENT_BUTTON_REGEX.matches(cleanAction)

        val category = when {
            PAYMENT_ACTION_REGEX.containsMatchIn(cleanAction) || isExactPaymentButton -> SensitiveCategory.PAYMENT
            onPaymentScreen && isGenericCommit -> SensitiveCategory.PAYMENT
            toolName == "app_open" && isWechatPackageOrName(cleanAction) -> SensitiveCategory.WECHAT
            isWechatPackageOrName(cleanPkg) -> SensitiveCategory.WECHAT
            DESTRUCTIVE_SYSTEM_REGEX.containsMatchIn(cleanAction) -> SensitiveCategory.SENSITIVE_APP_OR_SYSTEM
            (toolName == "app_open" && isFinancePackageOrName(cleanAction)) || isFinancePackageOrName(cleanPkg) ->
                SensitiveCategory.SENSITIVE_APP_OR_SYSTEM
            else -> return null
        }

        val allowed = policy.isAllowed(category) ||
            (category != SensitiveCategory.PAYMENT && category in turnApprovedCategories)

        val readableAction = cleanAction.take(64).ifBlank { toolName }
        val detail = when (category) {
            SensitiveCategory.PAYMENT -> "即将执行付款/交易操作：$readableAction。为保障资金安全，请确认后继续。"
            SensitiveCategory.WECHAT -> "即将在「微信」中执行操作：$readableAction。确认后本次任务内将不再重复打扰。"
            SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> "即将执行敏感应用或系统操作：$readableAction。请确认是否放行。"
        }
        return SensitiveDecision(
            category = category,
            title = category.dialogTitle,
            detail = detail,
            requiresConfirmation = !allowed,
        )
    }

    /** Infers the [SensitiveCategory] from a confirmation dialog title/detail so UI can offer 1-tap "始终允许". */
    fun inferCategory(title: String, detail: String = ""): SensitiveCategory {
        val all = "$title $detail"
        return when {
            "付款" in all || "支付" in all || "交易" in all || "转账" in all || "下单" in all -> SensitiveCategory.PAYMENT
            "微信" in all || "wechat" in all.lowercase(Locale.ROOT) -> SensitiveCategory.WECHAT
            else -> SensitiveCategory.SENSITIVE_APP_OR_SYSTEM
        }
    }
}
