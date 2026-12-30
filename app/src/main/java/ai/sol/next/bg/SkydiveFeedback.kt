// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/** Local evidence for the end of a gesture. No editor contents leave this operation. */
internal object SkydiveFeedback {
    private val sendLabels = setOf("发送", "发送消息", "发送信息", "发消息", "發送", "傳送", "傳送訊息",
        "send", "send message", "send text")
    private val sendIds = setOf("send", "send_btn", "btn_send", "send_button", "iv_send", "tv_send", "send_message")
    private val spaces = Regex("\\s+")
    private val status = Regex("""^(?:已发送|发送成功|已送达|已读|已傳送|已讀|sent|delivered|read)(?:\s+\d[\d:/ .-]*)?$""", RegexOption.IGNORE_CASE)
    private val failure = Regex("""^(?:发送失败|未送达|消息发送失败|傳送失敗|failed to send|not delivered)(?:$|[，。!！, .:].*)""", RegexOption.IGNORE_CASE)

    fun sendLabel(label: String): Boolean = label.trim().lowercase().replace(spaces, " ") in sendLabels ||
        label.trim().replace(" ", "") == "发送"

    fun sendControl(item: UiItem): Boolean = !item.editable && !item.isPassword &&
        (sendLabel(item.label.ifBlank { item.hint }) ||
            item.label.isBlank() && item.hint.isBlank() && item.resId.substringAfterLast('/').lowercase() in sendIds)

    /** A cached label is not permission to hit a replacement at the same position. */
    fun liveSend(hits: List<UiItem>, bound: UiItem?): Boolean {
        val sender = hits.singleOrNull { sendControl(it) && it.role != "ocr" } ?: return false
        if (!sender.enabled || hits.any { it.editable || it.isPassword || (it !== sender && it.clickable) }) return false
        if (bound == null) return true
        if (!sendControl(bound) || !bound.enabled) return false
        return bound.role == "ocr" || (bound.resId == sender.resId && bound.className == sender.className &&
            bound.label == sender.label && bound.hint == sender.hint)
    }

    fun canFocus(hits: List<UiItem>, bound: UiItem?, nx: Int, ny: Int): Boolean {
        if (hits.any { it.isPassword || sendControl(it) }) return false
        val editor = hits.singleOrNull { it.editable } ?: return false
        if (!editor.enabled || hits.any { it !== editor && it.clickable && it.enabled && it.label.isNotBlank() }) return false
        return SkydiveActionPolicy.matchesTargetEditor(editor, bound, nx, ny)
    }

    /** Only absence of a supported action permits choosing a different route. */
    inline fun ime(supported: Boolean, dispatch: () -> Boolean): CliSingleInput =
        if (supported) CliSingleInput.send({ true }, dispatch) else CliSingleInput.UNSUPPORTED

    // Element numbers belong to one observation, never to a position in a new list.
    // An editor may gain focus, but a changed draft, row or action invalidates the pin.
    fun sameBatchTarget(original: List<UiItem>, latest: List<UiItem>, id: Int): Boolean {
        val prior = original.singleOrNull { it.id == id } ?: return false
        val now = latest.singleOrNull { it.id == id } ?: return false
        if (prior.role == "ocr" || prior.isPassword || !prior.enabled ||
            prior.copy(focused = now.focused) != now) return false
        // Recycled list rows can have identical buttons and bounds but a different recipient.
        fun row(items: List<UiItem>) = items.asSequence().filter {
            it.id != id && it.role != "ocr" && !it.isPassword && !it.editable && it.label.isNotBlank() &&
                it.nt < prior.nb && it.nb > prior.nt
        }.map { Triple(it.resId, it.label, it.nx) }.toList()
        return row(original) == row(latest)
    }

    fun sameHit(target: UiItem, hits: List<UiItem>): Boolean {
        if (target.isPassword || !target.enabled) return false
        val candidate = hits.singleOrNull { it.clickable } ?: return false
        return candidate.copy(id = target.id, focused = target.focused) == target
    }

    fun wakeForEvent(display: Int, targetPkg: String, since: Long, eventDisplay: Int,
                     pkg: String, eventTime: Long): Boolean =
        display > 0 && eventDisplay == display && eventTime >= since &&
            (targetPkg.isBlank() || targetPkg.equals(pkg, ignoreCase = true))

    fun launchMatches(requested: String, actual: String, active: Boolean, ready: Boolean) =
        ready && active && requested.isNotBlank() && actual.trim().equals(requested, ignoreCase = true)

    fun nativeReceipt(update: Update?, read: SkydiveVirtualCore.ScreenRead): Boolean =
        update == Update.VISIBLE && !read.hasCanvasSurface && !read.hasWebView &&
            read.items.any { !it.isPassword && !it.editable && it.role != "ocr" && status.matches(it.label.trim()) }

    // The screenshot can have the final button while Android still reports
    // the editor translated off the right edge of the same display.
    // During a launch the text rendered on the buffer can precede the window
    // transform used by accessibility. OCR is a veto only, never a tap target.
    fun launchDisagreement(items: List<UiItem>): Boolean {
        val labels = items.filter { it.role == "ocr" && it.label.isNotBlank() }
        if (labels.isEmpty()) return false
        val native = items.filter { it.role != "ocr" && !it.isPassword }
        if (native.size < 3) return false
        val right = native.all { it.nl > 60 }
        val left = native.all { it.nr < 940 }
        if (!right && !left) return false
        return native.any { button ->
            if (!button.clickable || button.editable || button.label.isBlank()) return@any false
            val painted = labels.singleOrNull {
                it.label.trim() == button.label.trim() && kotlin.math.abs(it.ny - button.ny) <= 30
            } ?: return@any false
            (right && button.nx - painted.nx >= 65) || (left && painted.nx - button.nx >= 65)
        }
    }

    fun offsetControls(items: List<UiItem>): Boolean {
        if (items.size < 3) return false
        // A whole column of buttons can still be sliding after the pixels settle.
        // Only the suspect launch requires a second geometry sample.
        // A slim tool rail can legitimately stay flush with either edge.
        fun wide(item: UiItem) = item.clickable && item.nr - item.nl >= 180
        return (items.all { it.nl > 36 } && items.count { wide(it) && it.nx > 520 && it.nr >= 990 } >= 2) ||
            (items.all { it.nr < 964 } && items.count { wide(it) && it.nx < 480 && it.nl <= 9 } >= 2)
    }

    fun slidingEditor(items: List<UiItem>): Boolean =
        items.size >= 2 && items.none { it.clickable && !it.editable } &&
            items.any { it.editable && ((it.nl > 160 && it.nr >= 995) || (it.nl <= 4 && it.nr < 840)) } &&
            (items.all { it.nl > 140 } || items.all { it.nr < 860 })

    // The selection and title can both be stale, or selection can change
    // one frame ahead of content. Only infer navigation within one tab row.
    fun conflictingTab(items: List<UiItem>, target: UiItem): Boolean {
        if (target.ny < 820 || target.label.isBlank() || target.editable || target.isPassword ||
            target.role == "ocr" || !target.clickable) return false
        val title = items.firstOrNull { it.ny < 100 && !it.clickable && it.role == "txt" &&
            !it.editable && !it.isPassword && it.label.isNotBlank() }?.label ?: return false
        if (title == target.label) return false
        fun inRow(item: UiItem) = item.role != "ocr" && !item.editable && !item.isPassword &&
            kotlin.math.abs(item.ny - target.ny) < 45
        return items.any { it.label == title && inRow(it) } &&
            items.any { it.label == target.label && inRow(it) }
    }

    // On launch Android can briefly report an entire, otherwise populated page
    // collapsed against one edge of the old window during a horizontal slide.
    fun clippedLaunch(items: List<UiItem>): Boolean = items.size >= 3 &&
        (items.all { it.nx >= 960 } || items.all { it.nx < 40 })

    // frameEpoch is the frame number and advances on EVERY successful copy.
    // The owning ticket pins the actual display instance. Only a regression in
    // frame numbers, a window change or loss of the ticket invalidates the read.
    fun sameSurface(ownsDisplay: Boolean, startFrame: Long, frame: Long, window: String, currentWindow: String) =
        ownsDisplay && frame >= startFrame && window == currentWindow

    /** Ignore animation, cursor, focus, scrolling and ID-only differences. */
    fun controlsChanged(before: List<UiItem>, after: List<UiItem>): Boolean {
        if (before.isEmpty() || after.isEmpty()) return false
        fun controls(items: List<UiItem>) = items.asSequence()
            .filter { !it.isPassword && !it.editable && (it.clickable || it.checkable) && it.label.isNotBlank() }
            .map { Triple(it.resId, it.label, it.checkable && it.checked) }.toSet()
        val old = controls(before)
        val live = controls(after)
        return old.any { it !in live } && live.any { it !in old }
    }

    enum class Update { PENDING, VISIBLE, FAILED, INTERRUPTED }

    /** Track counts, not membership. An old identical chat bubble cannot confirm this send. */
    class Message(before: List<UiItem>) {
        private val draft = before.filter { it.editable && !it.isPassword }
            .let { editors -> editors.singleOrNull { it.focused } ?: editors.singleOrNull() }
            ?.let { it.label.trim().takeUnless { text -> text.isEmpty() || text == it.hint } }
        private val previous = signs(before)

        private fun signs(items: List<UiItem>) = items.asSequence()
            .filter { !it.editable && !it.isPassword && it.role != "ocr" }
            .map { it.label.trim() }
            .filter { it.isNotEmpty() && (it == draft || status.matches(it) || failure.matches(it)) }
            .groupingBy { it }.eachCount()

        fun update(items: List<UiItem>): Update {
            var result = Update.PENDING
            for ((label, count) in signs(items)) {
                if (count <= (previous[label] ?: 0)) continue
                if (failure.matches(label)) return Update.FAILED
                result = Update.VISIBLE
            }
            return result
        }
    }

    // Read-only. Even a busy animation must not cause a tree walk on every frame.
    suspend fun awaitMessage(
        message: Message,
        deadline: Long,
        now: () -> Long,
        current: () -> Boolean,
        read: () -> List<UiItem>?,
        wait: suspend (Long) -> Unit,
    ): Update {
        while (current()) {
            val items = read() ?: return Update.INTERRUPTED
            if (!current()) return Update.INTERRUPTED
            val result = message.update(items)
            val remaining = deadline - now()
            if (result != Update.PENDING || remaining <= 0) return result
            wait(minOf(remaining, 70L))
        }
        return Update.INTERRUPTED
    }
}
