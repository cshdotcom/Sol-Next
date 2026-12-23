// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.skydive.SolSpatialScreenMap.Snapshot
import ai.sol.next.skydive.SolSpatialScreenMap.SpatialElement
import ai.sol.next.skydive.SolUniversalSkydiveEngine.ActionInstruction

/** Shared by local, early and final dispatch. The execution layer rechecks the live target. */
internal object SkydiveActionGuard {
    private val early = setOf("click", "scroll", "drag", "back", "home", "open_app", "type_text", "recents", "spotlight",
        "press_key", "open_url", "pinch")
    private val taps = setOf("click", "double_click", "long_press")
    private val protected = Regex(
        """密码|支付(?!宝)|付款|转账|购买|下单|结算|验证码|安全码|授权|卸载|注销|删除|清空|允许|\b(?:pay|payment|purchase|buy|checkout|transfer|delete|remove|erase|uninstall|allow|password|passcode|otp)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun protectedTarget(element: SpatialElement): Boolean = element.role == "pwd" || protected.containsMatchIn(element.text)

    private fun targets(action: ActionInstruction, screen: Snapshot): List<SpatialElement> = screen.elements.filter {
        if (!action.hasCoords) it.focused && (it.editable || it.role == "pwd")
        else action.x in it.left..it.right && action.y in it.top..it.bottom
    }

    fun requiresOcr(action: ActionInstruction, screen: Snapshot): Boolean = action.hasCoords && screen.elements.any {
        it.source == SolSpatialScreenMap.Source.OCR_VISUAL &&
            (action.x in it.left..it.right && action.y in it.top..it.bottom ||
                action.type == "drag" && action.toX in it.left..it.right && action.toY in it.top..it.bottom)
    }

    fun zoomRegion(action: ActionInstruction, screen: Snapshot): SolSpatialScreenMap.ZoomRegion? {
        if (action.type != "zoom" || !action.hasCoords) return null
        val rect = if (action.elementId == null && action.targetLabel.isBlank() &&
            action.toX > action.x && action.toY > action.y) {
            SolSpatialScreenMap.ZoomRegion(action.x, action.y, action.toX, action.toY)
        } else {
            SolSpatialScreenMap.ZoomRegion(maxOf(0, action.x - 140), maxOf(0, action.y - 120),
                minOf(1000, action.x + 140), minOf(1000, action.y + 120))
        }
        return rect.takeUnless {
            screen.elements.any { el -> protectedTarget(el) && el.left < rect.right && el.right > rect.left &&
                el.top < rect.bottom && el.bottom > rect.top }
        }
    }

    /** Coordinate-bearing edits must not fall through to a different, already focused editor. */
    fun editorForInput(action: ActionInstruction, screen: Snapshot): SpatialElement? {
        val hits = targets(action, screen)
        if (hits.any { it.role == "pwd" }) return null
        return hits.singleOrNull { it.editable && (action.hasCoords || it.focused) }
    }

    fun allows(
        action: ActionInstruction, screen: Snapshot, goal: String, streaming: Boolean,
        policy: SolSensitiveGuard.SensitivePolicy = SolSensitiveGuard.SensitivePolicy.paymentOnly(),
    ): Boolean {
        if (streaming && action.type !in early) return false
        if (!action.hasCoords && (action.elementId != null || action.targetLabel.isNotBlank())) return false
        if (protected.containsMatchIn(action.targetLabel)) return false
        if (action.type == "open_url" && SkydiveInput.safeUrl(action.text) == null) return false
        if (action.type == "zoom" && zoomRegion(action, screen) == null) return false
        if (action.type == "pinch" && (action.scale !in 0.25f..4f || action.scale == 1f)) return false
        if (action.type in taps || action.type == "drag") {
            if (!action.hasCoords) return false
        }
        if (action.type == "open_app" && action.text.isBlank()) return false
        if (action.type == "wait") return true
        val typing = action.type == "type_text"
        val key = action.type == "press_key"
        val keyName = if (key) SkydiveInput.key(action.key) ?: return false else ""
        if (key && screen.elements.any { it.focused && protectedTarget(it) }) return false
        if (key && keyName in setOf("select_all", "copy", "cut", "paste", "undo", "redo", "clear") &&
            screen.elements.any(::protectedTarget)) return false
        val targets = when {
            action.type == "drag" -> targets(action, screen) + targets(action.copy(x = action.toX, y = action.toY), screen)
            typing || key || action.hasCoords -> targets(action, screen)
            else -> emptyList()
        }
        if (targets.any { it.role == "pwd" } || (typing || key) && screen.elements.any { it.focused && it.role == "pwd" }) return false
        if (typing && (action.text.isEmpty() || streaming && editorForInput(action, screen) == null)) return false
        if (streaming && action.type in taps && targets.none { it.clickable || it.editable || it.role == "btn" }) return false
        if (action.type == "drag" && action.x == action.toX && action.y == action.toY) return false
        if (streaming && protected.containsMatchIn(goal)) return false
        val targetText = targets.joinToString(" ") { it.text }
        val confirms = typing && action.submit || key && keyName in setOf("enter", "send", "go", "done", "search")
        if (confirms && screen.elements.any { it.role == "pwd" || protected.containsMatchIn(it.text) }) return false
        if (protected.containsMatchIn(targetText) || protected.containsMatchIn(action.text)) return false
        if ((typing || action.type in taps || key || action.type in setOf("drag", "open_url", "pinch", "zoom")) &&
            protected.containsMatchIn(goal)) return false
        if (action.type == "back" || action.type == "home" || action.type == "recents" || action.type == "spotlight") return true
        val decision = SolSensitiveGuard.evaluateAction(
            toolName = when { typing -> "ui_type"; action.type == "open_app" -> "open_app"; else -> "ui_click" },
            actionText = listOf(targetText, goal, action.text).filter { it.isNotEmpty() }.joinToString(" "),
            currentPackage = screen.packageName,
            screenText = screen.elements.joinToString(" ") { it.text }.take(2048), policy = policy,
        )
        return decision?.requiresConfirmation != true
    }

    /** Compare spatial targets, never compare pixels or incompatible tree serialization formats. */
    fun targetStillMatches(action: ActionInstruction, before: Snapshot, live: Snapshot): Boolean {
        if (before.packageName.isNotBlank() && before.packageName != live.packageName) return false
        if (action.type == "drag" && !targetStillMatches(
                ActionInstruction("click", action.toX, action.toY, true), before, live)) return false
        // Check the addressed object itself, even when a clickable parent covers a text label.
        // Live IDs can be renumbered. Reusing an ordinal on a different page is unsafe.
        if (action.elementId != null || action.targetLabel.isNotBlank()) {
            if (!action.hasCoords) return false
            val original = targets(action, before).singleOrNull {
                if (action.elementId != null) it.elementId == action.elementId
                else it.text.trim().equals(action.targetLabel, ignoreCase = true)
            } ?: return false
            if (targets(action, live).count {
                    it.source == original.source && it.role == original.role && it.text == original.text &&
                        it.editable == original.editable && !protectedTarget(it)
                } != 1) return false
        }
        if (action.type !in taps && action.type != "type_text" && action.type != "drag" &&
            action.type != "press_key" && action.elementId == null && action.targetLabel.isBlank()) return true
        fun smallest(screen: Snapshot) = targets(action, screen).filter {
            it.clickable || it.editable || it.role == "pwd" || it.role == "btn"
        }.minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
        val previous = smallest(before)
        val current = smallest(live)
        if (current?.role == "pwd") return false
        if (previous == null || current == null) return previous == current
        return previous.role == current.role && previous.editable == current.editable &&
            (previous.text == current.text || action.type == "drag" ||
                (previous.text.startsWith("跳过") && current.text.startsWith("跳过")))
    }
}
