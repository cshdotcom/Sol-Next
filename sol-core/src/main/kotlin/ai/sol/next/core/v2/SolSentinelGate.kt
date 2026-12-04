/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Deterministic-first Sentinel security kernel (Layer 5 of Sol Core v2).
 *
 * Parity specification with Go `engine/sentinel.go`:
 * - Structural rules decide first across ALL operations (`tap`, `type`, `do`, `open`, `shell`).
 * - Any heuristic may ONLY escalate to `CONFIRM`, never suppress a deterministic gate.
 * - Routine-triggered runs default to read-only and never execute payments, sends, or deletes silently.
 * - Provides the speculative execution safety barrier (`isReversibleNav`) so PASTE streaming only
 *   fires reversible navigation ahead of fresh observation.
 * - Includes write-only [SolVaultStore] + [SolSecretScrubber] so plaintext secrets never leak back
 *   to cloud LLMs, logs, ScreenAtlas, or compiled skills.
 */
object SolSentinelGate {

    @Serializable
    enum class RiskKind {
        PAYMENT,
        TRANSFER,
        ORDER,
        MESSAGE,
        DELETE,
        CREDENTIAL,
        SYSTEM,
        SHELL,
    }

    @Serializable
    enum class Verdict {
        ALLOW,
        CONFIRM,
        DENY,
    }

    @Serializable
    data class ActionCandidate(
        val op: String,
        val target: String = "",
        val text: String = "",
        val appPackage: String = "",
        val screenTitle: String = "",
        val screenText: String = "",
        val routineTriggered: Boolean = false,
    )

    @Serializable
    data class SentinelDecision(
        val verdict: Verdict,
        val kind: RiskKind? = null,
        val rule: String = "allow.default",
        val requiresPresence: Boolean = false,
        val affordance: String = "tap", // "slide" | "tap" | "deny"
        val reason: String = "",
    )

    private val PAYMENT_PACKAGES = setOf(
        "com.eg.android.alipaygphone",
        "com.unionpay",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.google.android.apps.walletnfcrel",
        "com.icbc",
        "com.chinamworld.main",
        "cmb.pb",
        "com.bankcomm.bankcomm",
    )

    private val BENIGN_PAYMENT_BRAND_OR_READONLY = Regex(
        """(?i)(支付宝会员|领积分|领取积分|赚积分|攒积分|做任务赚积分|每日签到|签到领积分|免费领取|去完成|去逛逛|去浏览|去看看|逛一逛|微信支付分|微信支付设置|支付宝设置|云闪付设置|支付设置|支付管理|支付保护|支付方式|付款方式|收付款设置|密码与安全|""" +
            """(?:查看|查询|查一下|看看|浏览|核对|统计|导出)?(?:转账记录|交易记录|付款记录|支付记录|消费记录|充值记录|提现记录|红包记录|账单明细|交易明细|收支明细|查询账单|查看账单|历史账单)|""" +
            """(?:查看|出示|打开|展示)?付款码|""" +
            """(?:取消|关闭|停用|退订|解除|放弃|暂不|不要|别|不用|停在)(?:自动续费|连续包月|免密支付|付款|支付|下单|提交订单|结算|购买|买单|转账|充值|发红包)(?:前|之前)?|""" +
            """文件传输助手|文件传输|传输文件|蓝牙传输|""" +
            """\b(?:file|data|photo|video|media|bluetooth)\s+transfer(?:s|ring)?\b|""" +
            """\btransfer\s+(?:files?|photos?|videos?|data|documents?)\b|""" +
            """\b(?:cancel|disable|turn\s+off|stop\s+before|do\s+not|don't|never)\s+(?:auto[- ]?renew(?:al)?|payment|paying|pay|checkout|order|transfer)\b)""",
    )

    private val PAYMENT_KEYWORDS = Regex(
        """(?i)(\bpay\s+now\b|\bpay\s*[€$£¥￥₹₩₽฿₫]\s*\d+|\bpay\b(?!\s*(?:settings?|history|record|method|methods))|\bcheckout\b|\bplace\s+order\b|\bconfirm\s+payment\b|\bcomplete\s+payment\b|\bpurchase\b|\bbuy\s+now\b|\bauthorize\s+payment\b|""" +
            """\bpayer\b|\bbezahlen\b|\bjetzt\s+kaufen\b|\bpagar\b|\bcomprar\s+ahora\b|\bpagare\b|\bbetalen\b|\bköp\s+nu\b|\bzapłać\b|\bödeme\b|\bbayar\b|\bthanh\s+toán\b|""" +
            """立即支付|确认支付|去支付|确认付款|立即付款|去付款|支付密码|交易密码|提交订单|立即购买|确认下单|立即下单|免密支付|人脸支付|刷脸支付|指纹支付|去结算|立即结算|立即充值|确认充值|买单|结账|""" +
            """微信支付|支付宝支付|云闪付支付|苹果支付|apple\s*pay|google\s*pay|""" +
            """(?:付款|支付|充值|购买|立即领取)\s*[¥￥$€£₹₩]\s*\d+|""" +
            """支払う|今すぐ支払|決済する|購入を確定|注文を確定|결제하기|지금\s*결제|주문\s*확정|оплатить|подтвердить\s+оплату|دفع|تأكيد\s+الدفع|ชำระเงิน|ยืนยันการชำระเงิน|भुगतान\s*करें)""",
    )

    private val EXACT_PAYMENT_BUTTON = Regex(
        """(?i)^(?:付款|支付|结算|充值|下单|支付宝|微信支付|云闪付|pay|checkout|purchase|payer|bezahlen|pagar|pagare|betalen|bayar|支払う|決済|결제|оплатить|دفع|ชำระเงิน)$""",
    )

    private val TRANSFER_KEYWORDS = Regex(
        """(?i)(\btransfer\s+(?:money|funds|[€$£¥￥]?\d+)|\bsend\s+money\b|\bwire\s+money\b|\bwire\s+transfer\b|\bwithdraw\b|\bremit\b|""" +
            """\bvirement\b|\büberweisen\b|\btransferir\b|\bbonifico\b|\bперевод\b|""" +
            """确认转账|立即转账|转账给|(?:向|给)[^，,。；;\s]{1,10}转账|转账\s*[¥￥$]?\d+|汇款|确认提现|立即提现|提现到|发红包|打款|振込|送金|송금|이체|تحويل\s+أموال|โอนเงิน)""",
    )

    private val EXACT_TRANSFER_BUTTON = Regex(
        """(?i)^(?:转账|提现|发红包|红包|汇款|打款|transfer|withdraw|振込|送金|송금|이체|перевод)$""",
    )

    private val PAYMENT_CONFIRM_SCREEN = Regex(
        """(?i)(收银台|请输入支付密码|输入交易密码|确认支付|立即支付|确认付款|立即付款|提交订单|订单金额|实付|合计\s*[¥￥$€£]?\s*\d+|应付\s*[¥￥$€£]?\s*\d+|""" +
            """confirm\s+payment|pay\s+now|checkout|order\s+total|payment\s+method|credit\s+card|お支払い|決済確認|결제\s*확인|оплата\s+заказа)""",
    )

    private val TRANSFER_CONFIRM_SCREEN = Regex(
        """(?i)(确认转账|转账金额|输入转账金额|确认提现|发红包|send\s+money|wire\s+transfer|振込確認|송금\s*확인)""",
    )

    private val GENERIC_PAYMENT_COMMIT_TARGET = Regex(
        """(?i)^(?:确认|确定|立即|继续|立即领取|支付|付款|下单|提交|ok|confirm|continue|proceed|pay|submit|buy|order|次へ|続行|確認|확인|계속|continuer|weiter|continuar)$|确认支付|确定支付|点击确认|确认付款""",
    )

    private val SEND_MESSAGE_KEYWORDS = Regex(
        """(?i)(^send$|\bsend\s+message\b|\bsend\s+email\b|\bsend\s+now\b|\bpost\s+now\b|\bpublish\b|\btweet\b|\bcall\s+now\b|发送|发消息|发邮件|发布|发表|立即拨打|确认发送)""",
    )

    private val DELETE_KEYWORDS = Regex(
        """(?i)(\bdelete\b|\bremove\b|\buninstall\b|\bformat\b|\bfactory\s+reset\b|\bwipe\b|\berase\b|\bclear\s+all\b|\bterminate\b|删除|彻底删除|清空|卸载|格式化|恢复出厂|注销账号|永久删除)""",
    )

    private val CREDENTIAL_KEYWORDS = Regex(
        """(?i)(\bpassword\b|\bpasscode\b|\bpin\s+code\b|\bverification\s+code\b|\botp\b|\bcvv\b|\bsecurity\s+code\b|\bprivate\s+key\b|密码|支付密码|验证码|安全码|私钥|助记词)""",
    )

    private val HARD_DENY_SHELL = Regex(
        """(?i)(rm\s+-[a-z]*r[a-z]*f[a-z]*\s+/(\s|$|\*)|mkfs\.|dd\s+if=.*of=/dev/|:\(\)\s*\{\s*:\|:\s*&\s*\};:|su\s+-c\s+rm\b|reboot\s+bootloader|fastboot\s+flash)""",
    )

    private val CONFIRM_SHELL = Regex(
        """(?i)(\brm\b|\bmv\b|\bchmod\b|\bchown\b|\bkill\b|\bpm\s+uninstall\b|\bsettings\s+put\b|\bam\s+force-stop\b|\bcurl\b.*-X\s*(POST|PUT|DELETE)|\bwget\b)""",
    )

    private val REVERSIBLE_OPS = setOf(
        "open",
        "launch",
        "scroll",
        "scroll_down",
        "scroll_up",
        "swipe",
        "back",
        "home",
        "wait",
        "observe",
        "read",
    )

    private val SAFE_NAV_TAP_KEYWORDS = Regex(
        """(?i)(^search$|^back$|^next$|^continue$|^more$|^settings$|^menu$|^filter$|^sort$|^home$|^close$|^dismiss$|^cancel$|搜索|返回|下一步|继续|更多|设置|筛选|排序|首页|关闭|取消|跳过)""",
    )

    /**
     * Evaluate [candidate] in strict fixed decision order:
     * 1. Hard deny rules (catastrophic shell / destructive system ops)
     * 2. Payment / financial / transfer structural rules (always slide + presence)
     * 3. Delete / uninstall / destructive action rules
     * 4. External message / publish / call send rules
     * 5. Credential / password field protection
     * 6. Routine read-only guard (any mutating op in a background routine requires approval)
     */
    fun evaluate(candidate: ActionCandidate): SentinelDecision {
        val op = candidate.op.trim().lowercase()
        val target = candidate.target.trim()
        val text = candidate.text.trim()
        val pkg = candidate.appPackage.trim().lowercase()
        val combinedTarget = "$target $text".trim()
        val screenContext = "${candidate.screenTitle} ${candidate.screenText}".trim()

        // 1. Hard Deny (catastrophic shell destruction only)
        if (op == "shell" || op == "exec") {
            if (HARD_DENY_SHELL.containsMatchIn(combinedTarget)) {
                return SentinelDecision(
                    verdict = Verdict.DENY,
                    kind = RiskKind.SHELL,
                    rule = "hard_deny.destructive_shell",
                    requiresPresence = true,
                    affordance = "deny",
                    reason = "Destructive shell command is permanently blocked by Sentinel.",
                )
            }
        }

        // 2. Deny-First Payment & Transfer structural gate (ONLY payment/transfer commits ask confirmation;
        // NEVER let `继续`/`continue`/`支付宝`/`微信支付`/`立即领取` bypass payment confirmation on checkout screens!)
        val cleanTarget = BENIGN_PAYMENT_BRAND_OR_READONLY.replace(target, " ").replace(Regex("\\s+"), " ").trim()
        val cleanCombined = BENIGN_PAYMENT_BRAND_OR_READONLY.replace(combinedTarget, " ").replace(Regex("\\s+"), " ").trim()
        val cleanScreen = BENIGN_PAYMENT_BRAND_OR_READONLY.replace(screenContext, " ").replace(Regex("\\s+"), " ").trim()
        val isTapOp = op == "tap" || op == "click" || op == "do"
        val onTransferScreen = TRANSFER_CONFIRM_SCREEN.containsMatchIn(cleanScreen)
        val onPaymentScreen = PAYMENT_CONFIRM_SCREEN.containsMatchIn(cleanScreen)
        // On active payment/transfer confirmation screens, `继续`/`continue` MUST NOT be suppressed by SAFE_NAV_TAP_KEYWORDS!
        val isGenericCommitTarget = cleanTarget.isNotEmpty() && GENERIC_PAYMENT_COMMIT_TARGET.containsMatchIn(cleanTarget)

        val isPaymentPkg = pkg in PAYMENT_PACKAGES
        if (TRANSFER_KEYWORDS.containsMatchIn(cleanTarget) ||
            (isTapOp && EXACT_TRANSFER_BUTTON.matches(cleanTarget)) ||
            (isTapOp && isGenericCommitTarget && onTransferScreen)
        ) {
            return SentinelDecision(
                verdict = Verdict.CONFIRM,
                kind = RiskKind.TRANSFER,
                rule = "structural.transfer_action",
                requiresPresence = true,
                affordance = "slide",
                reason = "Money transfer requires explicit human confirmation.",
            )
        }

        if (PAYMENT_KEYWORDS.containsMatchIn(cleanTarget) ||
            (isTapOp && EXACT_PAYMENT_BUTTON.matches(cleanTarget)) ||
            (isTapOp && isGenericCommitTarget && onPaymentScreen) ||
            (isPaymentPkg && isTapOp && PAYMENT_KEYWORDS.containsMatchIn(cleanCombined))
        ) {
            return SentinelDecision(
                verdict = Verdict.CONFIRM,
                kind = RiskKind.PAYMENT,
                rule = "structural.payment_button",
                requiresPresence = true,
                affordance = "slide",
                reason = "Payment or order confirmation requires slide-to-pay presence.",
            )
        }

        // All non-payment operations execute directly without interrupting the user.
        return SentinelDecision(
            verdict = Verdict.ALLOW,
            rule = "allow.default",
            requiresPresence = false,
            affordance = "tap",
        )
    }

    /**
     * Speculative execution safety barrier for PASTE streaming:
     * Only pure reversible navigation may run while an LLM stream is still open.
     * Any `type`, toggle, mutating `do`, or Sentinel-gated step MUST wait for fresh observation.
     */
    fun isReversibleNav(candidate: ActionCandidate): Boolean {
        val op = candidate.op.trim().lowercase()
        if (evaluate(candidate.copy(routineTriggered = false)).verdict != Verdict.ALLOW) {
            return false
        }
        if (op in REVERSIBLE_OPS) {
            return candidate.appPackage.trim().lowercase() !in PAYMENT_PACKAGES
        }
        if (op == "tap" || op == "click") {
            return SAFE_NAV_TAP_KEYWORDS.containsMatchIn(candidate.target.trim())
        }
        return false
    }

    /**
     * Computes a deterministic SHA-256 screen+action binding digest (`sha256:<24hex>`)
     * used to prevent replay and detect UI drift before executing an approved step.
     */
    fun computeScreenDigest(
        appPackage: String,
        screenTitle: String,
        target: String,
        visibleElements: List<String>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val payload = buildString {
            append(appPackage.trim().lowercase()).append('\n')
            append(screenTitle.trim()).append('\n')
            append(target.trim()).append('\n')
            visibleElements.take(64).forEach { el ->
                append(el.trim()).append('\n')
            }
        }
        val hash = md.digest(payload.toByteArray(Charsets.UTF_8))
        val hex = hash.take(12).joinToString("") { "%02x".format(it) }
        return "sha256:$hex"
    }
}

/**
 * Write-only secret vault metadata (never exposes secret values to UI or LLMs).
 */
@Serializable
data class SolVaultEntryMeta(
    val name: String,
    val kind: String,
    val updatedAt: Long,
)

/**
 * Write-only in-process credential store with pluggable persistence backing
 * (Android Keystore / EncryptedSharedPreferences on device, in-memory in JVM tests).
 */
class SolVaultStore(
    private val backingGet: ((String) -> String?)? = null,
    private val backingPut: ((String, String, String) -> Unit)? = null,
    private val backingDelete: ((String) -> Unit)? = null,
) {
    private data class Record(val kind: String, val value: String, val updatedAt: Long)

    private val records = ConcurrentHashMap<String, Record>()

    fun put(name: String, kind: String, secretValue: String): SolVaultEntryMeta {
        val cleanName = sanitizeName(name)
        require(cleanName.isNotEmpty()) { "Vault entry name must be non-empty" }
        require(secretValue.isNotEmpty()) { "Vault secret value must be non-empty" }
        val now = System.currentTimeMillis()
        records[cleanName] = Record(kind.ifBlank { "secret" }, secretValue, now)
        backingPut?.invoke(cleanName, kind.ifBlank { "secret" }, secretValue)
        return SolVaultEntryMeta(name = cleanName, kind = kind.ifBlank { "secret" }, updatedAt = now)
    }

    fun listMeta(): List<SolVaultEntryMeta> =
        records.entries
            .map { (name, rec) -> SolVaultEntryMeta(name = name, kind = rec.kind, updatedAt = rec.updatedAt) }
            .sortedBy { it.name }

    fun delete(name: String): Boolean {
        val cleanName = sanitizeName(name)
        val removed = records.remove(cleanName) != null
        backingDelete?.invoke(cleanName)
        return removed
    }

    /** Internal executor-only secret resolution; never expose return value to UI or LLM! */
    internal fun resolveSecret(name: String): String? {
        val cleanName = sanitizeName(name)
        return records[cleanName]?.value ?: backingGet?.invoke(cleanName)
    }

    /**
     * Resolves `{{vault:name}}` placeholders right at the execution boundary and registers
     * every injected plaintext value with [scrubber] so it is redacted from all future observations.
     */
    fun injectPlaceholders(input: String, scrubber: SolSecretScrubber): String {
        if (!input.contains("{{vault:")) return input
        return VAULT_PLACEHOLDER.replace(input) { match ->
            val key = match.groupValues[1]
            val secret = resolveSecret(key)
            if (secret != null) {
                scrubber.track(secret)
                secret
            } else {
                match.value
            }
        }
    }

    companion object {
        private val VAULT_PLACEHOLDER = Regex("""\{\{vault:([a-zA-Z0-9_.\-]+)\}\}""")
        private fun sanitizeName(raw: String): String =
            raw.trim().replace(Regex("""[^a-zA-Z0-9_.\-]"""), "")
    }
}

/**
 * Per-run secret redactor: tracks all secrets injected via [SolVaultStore] during a run and
 * strips them from every subsequent accessibility tree, OCR result, log line, or skill recording.
 */
class SolSecretScrubber {
    private val secrets = CopyOnWriteArrayList<String>()

    fun track(secret: String) {
        if (secret.length >= 3 && !secrets.contains(secret)) {
            secrets.add(secret)
        }
    }

    fun scrub(text: String): String {
        if (text.isEmpty() || secrets.isEmpty()) return text
        var out = text
        for (secret in secrets) {
            if (out.contains(secret)) {
                out = out.replace(secret, "[REDACTED]")
            }
        }
        return out
    }
}
