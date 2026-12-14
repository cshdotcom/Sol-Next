/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

/**
 * **Sol Next v9.5.0 — Deterministic Blocker & Anti-Loop State Machine**
 *
 * Detects hard human-required gates (`CAPTCHA`, `LOGIN`, `PAYMENT`), platform rate limits (`429`),
 * and dead-loop retries in `< 1ms` so the agent NEVER wastes 5+ LLM turns blindly clicking a broken
 * button or CAPTCHA slider.
 */
object SolBlockerStateMachine {
    enum class BlockerKind {
        NONE,
        CAPTCHA_OR_SLIDER,
        LOGIN_OR_AUTH,
        PAYMENT_OR_PASSWORD,
        RATE_LIMITED,
        DEAD_LOOP,
    }

    enum class RecoveryAction {
        CONTINUE,
        HANDOFF_TO_USER,
        GRACEFUL_BACKOFF,
        ESCALATE_AND_REGROUND,
    }

    data class Assessment(
        val kind: BlockerKind,
        val action: RecoveryAction,
        val message: String = "",
    )

    private const val MAX_SCAN_CHARS = 64_000

    private val CAPTCHA_RE = Regex(
        "(请进行安全验证|拖动滑块|滑块验证|拼图验证|完成拼图|请按顺序点击|点选验证|人机验证|verify you are human|are you a robot|recaptcha|hcaptcha|turnstile|security verification|cloudflare\\s+turnstile)",
        RegexOption.IGNORE_CASE,
    )
    private val LOGIN_RE = Regex(
        "(请先登录|登录已过期|手机号验证码登录|短信验证码登录|扫码登录|一键登录|sign in to continue|log in required)",
        RegexOption.IGNORE_CASE,
    )
    private val DISMISSIBLE_LOGIN_ESCAPE_RE = Regex(
        "(暂不登录|跳过登录|跳过此步|先逛逛|随便逛逛|随便看看|游客浏览|游客体验|以后再说|稍后再说|(?:^|[\\s\"「『\\[])跳过(?:$|[\\s\"」』\\]])|\\b(?:continue\\s+as\\s+guest|skip|not\\s+now|maybe\\s+later)\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val PAYMENT_RE = Regex(
        "(请输入支付密码|验证指纹支付|刷脸支付|人脸支付|确认支付\\s*[¥￥$€£]?|输入交易密码|enter\\s+(?:payment\\s+)?password|confirm\\s+payment|authorize\\s+payment)",
        RegexOption.IGNORE_CASE,
    )
    private val RATE_LIMIT_RE = Regex(
        "(操作过于频繁|请求过于频繁|账户目前受到限制|http\\s*429|rate limit reached|too many requests|请稍后再试)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Classifies whether the full screen/DOM text matches a modal human-gate blocker regardless of
     * element density or length beyond 2,500 chars.
     */
    fun detectRawBlockerKind(
        screenOrDomText: String,
        isGameOrCanvas: Boolean = false,
    ): BlockerKind {
        val sample = if (screenOrDomText.length > MAX_SCAN_CHARS) screenOrDomText.take(MAX_SCAN_CHARS) else screenOrDomText
        if (CAPTCHA_RE.containsMatchIn(sample)) return BlockerKind.CAPTCHA_OR_SLIDER
        if (PAYMENT_RE.containsMatchIn(sample)) return BlockerKind.PAYMENT_OR_PASSWORD
        if (!isGameOrCanvas && LOGIN_RE.containsMatchIn(sample)) return BlockerKind.LOGIN_OR_AUTH
        return BlockerKind.NONE
    }

    fun assess(
        screenOrDomText: String,
        recentActionSignatures: List<String> = emptyList(),
        noChangeStreak: Int = 0,
        elementCount: Int = 0,
        consecutiveBlockerHits: Int = 1,
        isGameOrCanvas: Boolean = false,
    ): Assessment {
        val sample = if (screenOrDomText.length > MAX_SCAN_CHARS) screenOrDomText.take(MAX_SCAN_CHARS) else screenOrDomText

        // Deny-First Security Invariant: CAPTCHA and Payment/Password gates MUST hand off to the human
        // user on the VERY FIRST hit — NEVER bypass on hit 1 even when `elementCount > 14` (e.g. a 15-key
        // payment PIN pad or 3x3 reCAPTCHA grid) or when the text appears past 2,500 chars!
        CAPTCHA_RE.find(sample)?.let { m ->
            return Assessment(
                kind = BlockerKind.CAPTCHA_OR_SLIDER,
                action = RecoveryAction.HANDOFF_TO_USER,
                message = "检测到安全验证/滑块门禁（${m.value}），已暂停并交由你手动完成，完成后说「继续」即可。",
            )
        }
        PAYMENT_RE.find(sample)?.let { m ->
            return Assessment(
                kind = BlockerKind.PAYMENT_OR_PASSWORD,
                action = RecoveryAction.HANDOFF_TO_USER,
                message = "检测到支付/密码确认界面（${m.value}），已按安全策略暂停交由你亲自操作。",
            )
        }
        if (!isGameOrCanvas) {
            RATE_LIMIT_RE.find(sample)?.let { m ->
                return Assessment(
                    kind = BlockerKind.RATE_LIMITED,
                    action = RecoveryAction.GRACEFUL_BACKOFF,
                    message = "目标服务触发频率限制（${m.value}），已自动停止盲目重试并切换替代路径。",
                )
            }
        }
        if (noChangeStreak >= 2 && recentActionSignatures.size >= 2) {
            val last = recentActionSignatures.last()
            val prev = recentActionSignatures[recentActionSignatures.lastIndex - 1]
            if (last == prev) {
                return Assessment(
                    kind = BlockerKind.DEAD_LOOP,
                    action = RecoveryAction.ESCALATE_AND_REGROUND,
                    message = "检测到连续重复动作（$last）且界面无变化，已自动升级强推理模型并触发视觉重定位。",
                )
            }
        }
        // Dense non-modal feeds/lists (e.g. > 14 interactive elements) may contain passive "请先登录" banners;
        // AND dismissible cold-start login modals that expose an explicit skip/guest escape ("暂不登录/跳过/先逛逛")
        // should NOT prematurely halt and nag the user on hit 1 — let the agent wisely skip them first!
        val hasDismissibleEscape = DISMISSIBLE_LOGIN_ESCAPE_RE.containsMatchIn(sample)
        val loginModalConfirmed = (elementCount <= 14 && !hasDismissibleEscape) || consecutiveBlockerHits >= 2
        if (!isGameOrCanvas) {
            LOGIN_RE.find(sample)?.let { m ->
                val msg = if (hasDismissibleEscape && !loginModalConfirmed) {
                    "检测到可跳过登录弹窗（${m.value}），优先点击「暂不登录/跳过/先逛逛」继续任务。"
                } else {
                    "检测到需要登录鉴权（${m.value}），请先在设备上完成登录后继续。"
                }
                if (loginModalConfirmed) {
                    return Assessment(
                        kind = BlockerKind.LOGIN_OR_AUTH,
                        action = RecoveryAction.HANDOFF_TO_USER,
                        message = msg,
                    )
                }
                return Assessment(
                    kind = BlockerKind.LOGIN_OR_AUTH,
                    action = RecoveryAction.CONTINUE,
                    message = msg,
                )
            }
        }
        return Assessment(BlockerKind.NONE, RecoveryAction.CONTINUE)
    }
}
