/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.agent

import java.util.Locale

/**
 * Unified, pure-JVM Sensitive Action & Sensitive App Policy Guard.
 *
 * Protects users by default (`allowPayment = false`, `allowWechat = false`,
 * `allowSensitiveAppsAndSystem = false`): whenever an allow toggle is OFF, Sol MUST pause
 * and explicitly ask the user before executing payments, WeChat actions, or financial/destructive
 * system operations. Turning an allow toggle ON (in Settings or via "始终允许" in the confirmation
 * dialog) lets that category proceed smoothly without repeated prompts.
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
            dialogTitle = "微信敏感应用确认",
            subtitle = "未开启「允许直接操作微信」，执行微信操作前需由你确认",
        ),
        SENSITIVE_APP_OR_SYSTEM(
            key = "SENSITIVE_APP_OR_SYSTEM",
            label = "敏感应用与系统操作",
            dialogTitle = "敏感应用与系统操作确认",
            subtitle = "涉及财务金融应用、删除、卸载或高风险系统操作，放行前由你把关",
        ),
    }

    data class SensitivePolicy(
        val allowPayment: Boolean = false,
        val allowWechat: Boolean = false,
        val allowSensitiveAppsAndSystem: Boolean = false,
    ) {
        fun isAllowed(category: SensitiveCategory): Boolean = when (category) {
            SensitiveCategory.PAYMENT -> allowPayment
            SensitiveCategory.WECHAT -> allowWechat
            SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> allowSensitiveAppsAndSystem
        }
    }

    data class SensitiveDecision(
        val category: SensitiveCategory,
        val title: String,
        val detail: String,
        val requiresConfirmation: Boolean,
    )

    private val BENIGN_SETTINGS_REGEX = Regex(
        "(密码与安全|支付设置|支付管理|支付保护|支付方式|清理缓存|清除缓存)",
        RegexOption.IGNORE_CASE,
    )

    private val PAYMENT_ACTION_REGEX = Regex(
        "(确认支付|立即支付|去支付|确认付款|立即付款|付款|支付密码|转账|汇款|打款|提现|充值|确认下单|立即下单|提交订单|立即购买|发红包|领红包|免密支付|开通会员|自动续费|结账|买单|扫付款码|付款码|confirm payment|checkout|transfer|wire money)",
        RegexOption.IGNORE_CASE,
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

    private val GENERIC_COMMIT_LABELS = setOf(
        "确认", "确定", "继续", "立即", "支付", "发送", "确定支付", "确认发送", "confirm", "pay", "send",
    )

    private val GENERIC_COMMIT_REGEX = Regex(
        """(?:^|[\s点击按选])(?:确认|确定|继续|立即|支付|付款|下单|提交|发送|确定支付|确认发送|下一步|confirm|pay|checkout|submit|send)(?:按钮|键)?(?:\s|$)""",
        RegexOption.IGNORE_CASE,
    )

    private val SAFE_EXIT_LABELS = setOf("取消", "返回", "关闭", "放弃", "cancel", "back", "close")

    private fun stripBenignSettingsPhrases(raw: String): String =
        BENIGN_SETTINGS_REGEX.replace(raw, " ").trim()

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
        val onPaymentScreen = PAYMENT_ACTION_REGEX.containsMatchIn(screenText)
        val isGenericCommit = !isSafeExit && (
            lowerAction in GENERIC_COMMIT_LABELS ||
                GENERIC_COMMIT_LABELS.any { tok -> lowerAction.startsWith("$tok ") || lowerAction.endsWith(" $tok") } ||
                GENERIC_COMMIT_REGEX.containsMatchIn(lowerAction)
            )

        val category = when {
            PAYMENT_ACTION_REGEX.containsMatchIn(cleanAction) -> SensitiveCategory.PAYMENT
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
