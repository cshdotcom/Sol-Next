package ai.sol.next.os

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Decisions shared by accessibility and display-specific click, scroll, and recovery dispatch. */
internal object GroundedClickSafety {
    const val PENDING = "点击已受理，结果待核验。请先读取最新画面，不要重复点击。"

    /**
     * Allow up to 45s between snapshot capture and execution so Balanced / Deep / Max reasoning turns
     * and slow mobile networks never suffer false-stale click rejections while the screen is unchanged.
     * Genuine screen transitions are always blocked by live pkg/activity/hash + dHash Hamming checks.
     */
    const val SNAPSHOT_FRESH_WINDOW_MS = 45_000L

    private val IRREVERSIBLE_OR_SENSITIVE_LABEL = Regex(
        """(支付|付款|立即支付|确认支付|去支付|去付款|买单|结账|结算|立即购买|购买|下单|提交订单|确认订单|转账|充值|提现|发红包|扣款|开通|续费|免密|删除|清空|注销|卸载|退出登录|发送|发出|提交|发表|发布|确认|确定|同意并继续|授权|pay|checkout|purchase|buy|order|transfer|delete|remove|clear|send|submit|post|publish|confirm|uninstall|logout)""",
        RegexOption.IGNORE_CASE,
    )

    // Match the whole key label, including optional accessibility role suffixes.
    // A number or operator inside a navigation title does not make it a keypad key.
    private val KEYPAD_LABEL = Regex(
        """(?:(?:(?:数字键?|數字鍵?|digit|number|key)\s*)?(?:\p{Nd}|[0０]{2,3}|[〇零一二三四五六七八九]|zero|one|two|three|four|five|six|seven|eight|nine)""" +
            """|[+＋−－×÷*/＊／=＝%％.．±^＾√()（）⌫⌦-]|[+＋][/／][−－-]""" +
            """|[加减減乘除][号號法]?|乘以|除以|等[于於号號]|小数点|小數點|百分号|百分號|正负号?|正負號?""" +
            """|plus|minus|subtract|multiply|times|divide|equals?|decimal(?: point)?|percent|plus or minus""" +
            """|退格|退位|刪除|back\s*space|del)(?:\s*[,，]?\s*(?:键|鍵|按钮|按鈕|key|button))?""",
        RegexOption.IGNORE_CASE,
    )

    fun validPoint(x: Int?, y: Int?) = (x == null && y == null) ||
        (x != null && y != null && x in 0..999 && y in 0..999)

    fun changed(before: String, after: String) = before.isNotBlank() && after.isNotBlank() &&
        !before.endsWith("|empty") && !after.endsWith("|empty") && after != before

    fun sameIdentity(
        oldLabel: String,
        newLabel: String,
        oldId: String,
        newId: String,
        editable: Boolean,
        oldClass: String,
        newClass: String,
    ): Boolean {
        if (oldClass.isNotEmpty() && oldClass != newClass) return false
        if (oldId.isNotEmpty() && oldId != newId) return false
        if (!editable && oldLabel.isNotBlank() && newLabel.isNotBlank() &&
            !oldLabel.trim().equals(newLabel.trim(), ignoreCase = true)
        ) return false
        return true
    }

    fun sameWindow(oldPkg: String, newPkg: String, oldWindow: Int, newWindow: Int) =
        (oldPkg.isBlank() || oldPkg == newPkg) && (oldWindow < 0 || oldWindow == newWindow)

    /**
     * Checks whether a live frame signature still matches a snapshot signature, tolerating minor
     * ambient animation/clock/cursor twinkle (`<= maxHamming` bits out of 64-bit hex dHash) while
     * strictly rejecting real page transitions (`>= maxHamming + 1` bits or dimension changes).
     */
    fun frameStillMatches(beforeSig: String, afterSig: String, maxHamming: Int = 3): Boolean {
        if (beforeSig.isBlank() || afterSig.isBlank()) return false
        if (beforeSig == afterSig) return true
        val beforeParts = beforeSig.split('|')
        val afterParts = afterSig.split('|')
        if (beforeParts.size != afterParts.size) return false
        // Non-hash prefix (e.g. display geometry / rotation) must match identically.
        for (i in 0 until beforeParts.lastIndex) {
            if (beforeParts[i] != afterParts[i]) return false
        }
        val dist = hexHammingDistance(beforeParts.last(), afterParts.last())
        return dist in 0..maxHamming.coerceAtLeast(0)
    }

    fun hexHammingDistance(a: String, b: String): Int {
        val h1 = a.trim().removePrefix("0x").removePrefix("0X")
        val h2 = b.trim().removePrefix("0x").removePrefix("0X")
        if (h1.length != 16 || h2.length != 16) return -1
        val v1 = h1.toULongOrNull(16) ?: return -1
        val v2 = h2.toULongOrNull(16) ?: return -1
        return (v1 xor v2).countOneBits()
    }

    /**
     * Authorizes immediate zero-LLM physical coordinate tap escalation when synthetic `ACTION_CLICK`
     * returned `true` yet produced 0% UI state change and 0% frame change (common on WebView,
     * Flutter, React Native, WeChat Mini-Programs, Taobao, Amap, Qunar custom buttons).
     *
     * An accepted keypad click can update the input after the observation window.
     * Let the caller verify it before sending any more input.
     */
    fun shouldEscalateSilentClick(
        label: String,
        isToggle: Boolean,
        longPress: Boolean,
        changed: Boolean,
    ): Boolean {
        if (changed || isToggle || longPress) return false
        val clean = label.trim()
        return clean.isEmpty() || (!KEYPAD_LABEL.matches(clean) && !IRREVERSIBLE_OR_SENSITIVE_LABEL.containsMatchIn(clean))
    }

    /**
     * Scopes negative dead-tap memory to the EXACT UI page state (`activity#structuralHash` or
     * frame hash) so single-Activity super-apps (WeChat/Taobao/Amap/Qunar/Douyin) NEVER falsely
     * block valid buttons on a different Fragment, dialog, or scrolled page.
     */
    fun pageScopedActivityKey(
        activity: String,
        structuralHash: String,
        frameSig: String = "",
    ): String {
        val base = activity.trim().ifBlank { "unknown" }
        val h = structuralHash.trim()
        if (h.isNotEmpty()) return "$base#$h"
        val f = frameSig.trim().substringAfterLast('|').takeLast(16)
        return if (f.isNotEmpty()) "$base#f:$f" else base
    }

    /**
     * Computes a zero-overshoot `[x1, y1, x2, y2]` normalized scroll-drag segment strictly inside
     * [containerBoundsNorm] (`[left, top, right, bottom]`, optional) and strictly above any visible
     * soft keyboard (`imeTopNorm`), eliminating accidental modal dismissals, wrong-pane scrolls,
     * edge-back triggers, and keyboard swipes.
     */
    fun computeScrollDragSegment(
        direction: String,
        containerBoundsNorm: IntArray? = null,
        imeVisible: Boolean = false,
        imeTopNorm: Int = 1000,
    ): IntArray {
        val dir = direction.trim().lowercase()
        var left = 80
        var top = 140
        var right = 920
        var bottom = 880
        if (containerBoundsNorm != null && containerBoundsNorm.size == 4) {
            val cl = containerBoundsNorm[0].coerceIn(12, 987)
            val ct = containerBoundsNorm[1].coerceIn(36, 980)
            val cr = containerBoundsNorm[2].coerceIn(12, 987)
            val cb = containerBoundsNorm[3].coerceIn(36, 980)
            if (cr - cl >= 120 && cb - ct >= 120) {
                left = cl
                top = ct
                right = cr
                bottom = cb
            }
        }
        if (imeVisible && imeTopNorm in 220..960) {
            val safeAboveIme = (imeTopNorm - 28).coerceAtLeast(180)
            if (safeAboveIme < bottom) {
                bottom = safeAboveIme
                if (bottom - top < 120) {
                    top = (bottom - 140).coerceAtLeast(50)
                }
            }
        }
        val width = (right - left).coerceAtLeast(80)
        val height = (bottom - top).coerceAtLeast(80)
        val cx = ((left + right) / 2).coerceIn(40, 960)
        val cy = ((top + bottom) / 2).coerceIn(60, 940)
        val padX = max(24, (width * 0.16).roundToInt()).coerceAtMost(width / 3)
        val padY = max(24, (height * 0.16).roundToInt()).coerceAtMost(height / 3)
        val xStart = (left + padX).coerceIn(40, 959)
        val xEnd = (right - padX).coerceIn(xStart + 20, 960)
        val yTop = (top + padY).coerceIn(60, 939)
        val yBot = (bottom - padY).coerceIn(yTop + 20, 940)
        // Limit single-step travel to ~440 norm units so tall containers never overshoot past items.
        val maxVSpan = min(yBot - yTop, 440)
        val vMid = (yTop + yBot) / 2
        val vLow = (vMid - maxVSpan / 2).coerceIn(yTop, yBot - 10)
        val vHigh = (vMid + maxVSpan / 2).coerceIn(vLow + 10, yBot)

        val maxHSpan = min(xEnd - xStart, 620)
        val hMid = (xStart + xEnd) / 2
        val hLeft = (hMid - maxHSpan / 2).coerceIn(xStart, xEnd - 10)
        val hRight = (hMid + maxHSpan / 2).coerceIn(hLeft + 10, xEnd)

        return when (dir) {
            "up" -> intArrayOf(cx, vLow, cx, vHigh)
            "left" -> intArrayOf(hLeft, cy, hRight, cy)
            "right" -> intArrayOf(hRight, cy, hLeft, cy)
            else -> intArrayOf(cx, vHigh, cx, vLow)
        }
    }
}
