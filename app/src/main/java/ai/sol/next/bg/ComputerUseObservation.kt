// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.agent.UiElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToInt
import ai.sol.next.core.privacy.SolPrivacyRedactor
import android.view.Display

/** Screen observations are narrower than the user's interactive control of a display. */
internal object ComputerUseObservation {
    private val privateApps = Regex(
        """(?:^|\.)(?:systemui|settings|permissioncontroller|packageinstaller|keyguard|credentialmanager|authenticator\w*|password\w*|wallet\w*|\w*bank\w*|mms|messaging)(?:\.|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val privateFields = Regex(
        """密码|口令|验证码|动态码|助记词|私钥|密钥|银行卡|身份证|付款码|收款码|支付码|password|passcode|passkey|verification[ _-]?code|one[ _-]?time[ _-]?(?:code|password)|\b(?:otp|pin|cvv|cvc)\b|recovery phrase|private key|api[ _-]?key""",
        RegexOption.IGNORE_CASE,
    )

    fun eligible(expected: SlotView): Boolean = expected.backendMode == "shell_vd" &&
        expected.displayId > Display.DEFAULT_DISPLAY && expected.previewEpoch > 0 &&
        expected.contentReady && expected.idleForNewTask() && expected.appPkg.isNotBlank() &&
        !expected.appPkg.startsWith("ai.sol.next") && shareablePackage(expected.appPkg)

    fun shareablePackage(pkg: String): Boolean = pkg.isNotBlank() &&
        !privateApps.containsMatchIn(pkg) && !SolSensitiveGuard.isFinancePackageOrName(pkg) &&
        !SolSensitiveGuard.isWechatPackageOrName(pkg)

    fun sameTarget(expected: SlotView, live: SlotView): Boolean =
        live.canReceiveTask(expected) && live.contentReady && live.appPkg == expected.appPkg &&
            live.index == expected.index && live.inputWidth == expected.inputWidth &&
            live.inputHeight == expected.inputHeight

    fun independent(health: SolVirtualDisplay.DisplayHealthSnapshot, pkg: String): Boolean =
        health.alive && health.displayState == Display.STATE_ON && health.displayGroupId > 0 &&
            !health.pausedBySystem && health.surfaceValid && health.topPkg == pkg

    fun fresh(baseEpoch: Long, baseMs: Long, requestedMs: Long, epoch: Long, frameMs: Long): Boolean =
        epoch > baseEpoch && frameMs > baseMs && frameMs >= requestedMs

    /** Use only visible, already screened button labels. No live handles or resource IDs. */
    fun clickHints(elements: List<UiElement>, width: Int, height: Int): String = buildString {
        if (width < 2 || height < 2) return@buildString
        for (node in elements) {
            val b = node.bounds
            if (!node.enabled || !node.clickable || node.editable || node.fromOcr || !b.isValid ||
                b.left < 0 || b.right > 999 || b.top < 0 || b.bottom > 999) continue
            val label = node.label.ifBlank { node.hint }.ifBlank { node.value }
            if (label.isBlank() || label.length > 80) continue
            val x = (b.centerX * (width - 1) / 999f).roundToInt()
            val y = (b.centerY * (height - 1) / 999f).roundToInt()
            val line = "${JsonPrimitive(label)} -> ($x,$y)\n"
            if (length + line.length > 3072) break
            append(line)
        }
    }

    fun safeText(text: String): Boolean = text.length <= 32_768 &&
        !privateFields.containsMatchIn(text) && !SolSensitiveGuard.isPaymentScreen(text) &&
        SolPrivacyRedactor.redactStrict(text) == text

    fun sameUi(a: UiSnapshot, b: UiSnapshot) = a.displayId == b.displayId && a.pkg == b.pkg &&
        a.activity == b.activity && a.widthPx == b.widthPx && a.heightPx == b.heightPx &&
        a.focusedInput == b.focusedInput && a.imeVisible == b.imeVisible &&
        a.elements.isNotEmpty() && a.elements == b.elements

    fun safePage(expected: SlotView, page: UiSnapshot): Boolean {
        if (page.displayId != expected.displayId || page.pkg != expected.appPkg ||
            page.focusedInput?.isPassword == true || page.imeVisible || page.elements.isEmpty()) return false
        val visible = StringBuilder()
        for (node in page.elements) {
            for (part in listOf(node.label, node.hint, node.value, node.resourceId)) {
                if (part.isBlank()) continue
                if (part.length > 32_767 - visible.length) return false
                visible.appendLine(part)
            }
        }
        return visible.isNotBlank() && safeText(visible.toString())
    }
}
