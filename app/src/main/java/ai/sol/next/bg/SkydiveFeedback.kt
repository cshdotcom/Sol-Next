// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Local evidence for the end of a gesture. No editor contents leave this operation. */
internal object SkydiveFeedback {
    // Coalesce bursts to at most one read per high-refresh interval. Static
    // surfaces still get a bounded accessibility recheck without busy polling.
    suspend fun awaitNextFrame(frames: StateFlow<Long>, remainingMs: Long, seen: Long = frames.value) {
        waitForPulse(frames, seen, minOf(48L, remainingMs))
    }

    /** Use the sequence observed before the read so a repaint during it isn't lost.
     * The caller must recheck the target. A pulse by itself never confirms a change. */
    suspend fun waitForPulse(frames: StateFlow<Long>, seen: Long, budget: Long, minGap: Long = 7L) {
        if (budget <= 0L) return
        val coalesce = minOf(minGap, budget)
        delay(coalesce)
        if (budget > coalesce && frames.value == seen) {
            withTimeoutOrNull(budget - coalesce) { frames.first { it != seen } }
        }
    }

    /** A matching event or a new frame can schedule a re-read. Preserve the
     * bounded fallback on static pages, and never treat a signal as a match. */
    suspend fun <T> awaitContentHint(
        frames: StateFlow<Long>, seen: Long, remaining: Long, allowFrame: Boolean,
        events: Flow<T>, elapsedMs: () -> Long, matches: (T) -> Boolean,
    ): Boolean {
        if (remaining <= 0) return false
        val budget = minOf(120L, remaining)
        return withTimeoutOrNull(budget) {
            val event = events.filter { matches(it) }.map { false }
            val wake = if (allowFrame) {
                merge(event, frames.filter { it != seen }.map { true }).first()
            } else event.first()
            val left = 20L - elapsedMs()
            if (left > 0L) delay(left)
            wake
        } ?: false
    }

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
        if (!sender.enabled || !sender.clickable || sender.checkable || sender.scrollable || sender.visual != null ||
            hits.any { it.editable || it.isPassword || (it !== sender && (it.clickable || it.checkable)) }) return false
        if (bound == null) return true
        if (!sendControl(bound) || !bound.enabled) return false
        return bound.role == "ocr" || (bound.resId == sender.resId && bound.className == sender.className &&
            bound.label == sender.label && bound.hint == sender.hint)
    }

    // Only selects a candidate for a fresh hierarchy walk. An enclosing rectangle
    // can also be an overlay and never authorizes a coordinate tap on its own.
    fun wrappedTarget(hits: List<UiItem>, bound: UiItem?): UiItem? {
        val pinned = bound ?: hits.singleOrNull { it.clickable && sendControl(it) } ?: return null
        val leaf = hits.singleOrNull { it.copy(id = pinned.id, focused = pinned.focused) == pinned } ?: return null
        fun safe(item: UiItem) = item.enabled && item.role != "ocr" && item.visual == null &&
            !item.editable && !item.isPassword && !item.checkable && !item.scrollable && !item.isWebView
        if (!safe(leaf) || !leaf.clickable || leaf.label.isBlank() || leaf.label.length >= 96) return null
        val others = hits.filter { it !== leaf && it.clickable }
        return leaf.takeIf {
            others.isNotEmpty() && others.all { parent ->
                safe(parent) && parent.label.isBlank() && parent.hint.isBlank() &&
                    parent.leftPx <= leaf.leftPx && parent.topPx <= leaf.topPx &&
                    parent.rightPx >= leaf.rightPx && parent.bottomPx >= leaf.bottomPx
            }
        }
    }

    private fun String.lineText() = trim().replace('\n', ' ')

    fun draft(items: List<UiItem>): String? {
        val editor = items.singleOrNull { it.editable } ?: return null
        if (!editor.enabled || editor.isPassword || editor.role == "ocr") return null
        return editor.label.lineText().takeIf {
            it.isNotBlank() && it.length < 96 && it != editor.hint.lineText()
        }
    }

    /** A send selected by name has to refer to one real, enabled control. */
    fun sender(items: List<UiItem>): UiItem? =
        items.singleOrNull(::sendControl)?.takeIf {
            it.enabled && it.clickable && it.role != "ocr" && !it.checkable && !it.scrollable && it.visual == null
        }

    fun sameDraft(prior: List<UiItem>, fresh: List<UiItem>): Boolean {
        val old = prior.singleOrNull { it.editable } ?: return false
        val now = fresh.singleOrNull { it.editable } ?: return false
        return old.resId == now.resId && old.className == now.className && old.hint == now.hint &&
            draft(prior)?.let { it == draft(fresh) } == true
    }

    // quickWindowSig can be empty when the shell is the only source of UI data.
    // A same-package popup must not supply another window's draft or receipt.
    fun sameMessageSurface(before: ScreenRead, after: ScreenRead, window: String): Boolean =
        before.displayId > 0 && before.displayId == after.displayId && before.pkg.isNotBlank() &&
            before.pkg == after.pkg && before.width == after.width && before.height == after.height &&
            !before.translatedRoot && !after.translatedRoot && before.shellWindowId == after.shellWindowId &&
            (window.isNotBlank() || before.shellWindowId != null)

    /** Re-prove a direct send under the input lock, after coordinate calibration.
     * Never follow a moved control or let another editor inherit the request. */
    fun sameSendTarget(
        before: ScreenRead, after: ScreenRead, window: String, sender: UiItem, px: Int, py: Int,
    ): Boolean {
        if (!sameMessageSurface(before, after, window)) return false
        val hits = after.items.filter { px in it.leftPx until it.rightPx && py in it.topPx until it.bottomPx }
        if (!liveSend(hits, sender)) return false
        val current = hits.singleOrNull { it.clickable } ?: return false
        if (current.copy(id = sender.id, focused = sender.focused) != sender ||
            !sameRow(sender, before.items, after.items, current.id)) return false
        if (before.items.none { it.editable }) return after.items.none { it.editable }
        return sameDraft(before.items, after.items)
    }

    fun canFocus(hits: List<UiItem>, bound: UiItem?, nx: Int, ny: Int): Boolean {
        if (hits.any { it.isPassword || sendControl(it) }) return false
        val editor = hits.singleOrNull { it.editable } ?: return false
        if (!editor.enabled || hits.any { it !== editor && it.clickable && it.enabled && it.label.isNotBlank() }) return false
        return SkydiveActionPolicy.matchesTargetEditor(editor, bound, nx, ny)
    }

    /** A focused row sharing a resource ID with the requested row is not a relocated editor. */
    fun resolveEditor(
        items: List<UiItem>, bound: UiItem?, nx: Int, ny: Int, allowDirect: Boolean = false,
    ): UiItem? {
        val fields = items.filter { it.editable }
        val focused = fields.filter { it.focused }
        if (focused.size > 1) return null
        val candidates = fields.filter { nx in it.nl..it.nr && ny in it.nt..it.nb }
        val field = when {
            candidates.isNotEmpty() -> candidates.singleOrNull() ?: return null
            else -> {
                val id = bound?.takeIf { it.editable }?.resId?.takeIf { it.isNotBlank() } ?: return null
                fields.singleOrNull { it.resId == id }?.takeIf { it.focused } ?: return null
            }
        }
        if (!SkydiveActionPolicy.matchesTargetEditor(field, bound, nx, ny)) return null
        if (focused.isNotEmpty()) return field.takeIf { it.focused }
        return field.takeIf { allowDirect || fields.size == 1 }
    }

    fun focusedHit(items: List<UiItem>, hits: List<UiItem>, bound: UiItem?, nx: Int, ny: Int): Boolean {
        if (!canFocus(hits, bound, nx, ny)) return false
        val field = resolveEditor(items, bound, nx, ny) ?: return false
        return field.focused && hits.any { it === field }
    }

    /** Only absence of a supported action permits choosing a different route. */
    inline fun ime(supported: Boolean, dispatch: () -> Boolean): CliSingleInput =
        if (supported) CliSingleInput.send({ true }, dispatch) else CliSingleInput.UNSUPPORTED

    // Element numbers belong to one observation, never to a position in a new list.
    // An editor may gain focus, but a changed draft, row or action invalidates the pin.
    fun sameBatchTarget(original: List<UiItem>, latest: List<UiItem>, id: Int, latestId: Int = id): Boolean {
        val prior = original.singleOrNull { it.id == id } ?: return false
        val now = latest.singleOrNull { it.id == latestId } ?: return false
        if (prior.role == "ocr" || prior.isPassword || !prior.enabled ||
            prior.copy(id = latestId, focused = now.focused) != now) return false
        return sameRow(prior, original, latest, latestId)
    }

    // Native rows can be recycled while a request is in flight. Read only
    // sibling labels in this row, in place, without building a second tree.
    fun sameRow(target: UiItem, original: List<UiItem>, latest: List<UiItem>, latestId: Int): Boolean {
        fun sibling(item: UiItem, except: Int) = item.id != except && item.nt < target.nb && item.nb > target.nt &&
            item.role != "ocr" && !item.isPassword && !item.editable && item.label.isNotBlank()
        var cursor = 0
        for (old in original) {
            if (!sibling(old, target.id)) continue
            while (cursor < latest.size && !sibling(latest[cursor], latestId)) cursor++
            val next = latest.getOrNull(cursor++) ?: return false
            if (old.resId != next.resId || old.label != next.label || old.nx != next.nx) return false
        }
        while (cursor < latest.size) if (sibling(latest[cursor++], latestId)) return false
        return true
    }

    fun sameHit(target: UiItem, hits: List<UiItem>): Boolean {
        if (target.isPassword || !target.enabled) return false
        val candidate = hits.singleOrNull { it.clickable &&
            it.copy(id = target.id, focused = target.focused) == target } ?: return false
        val other = hits.filter { it !== candidate && it.clickable }
        if (other.isEmpty()) return true
        // Bounds alone cannot distinguish a parent from a covering window.
        // Require both linked nodes from the same live shell traversal.
        val wrapper = other.singleOrNull() ?: return false
        return candidate.shellContainer in 1..720 && wrapper.shellContainer == -candidate.shellContainer &&
            candidate.className == "android.widget.Button" && candidate.label.isNotBlank() &&
            candidate.resId.isNotBlank() && !candidate.editable && !candidate.checkable &&
            !candidate.isWebView && !sendControl(candidate) &&
            wrapper.enabled && !wrapper.isPassword && !wrapper.editable && !wrapper.checkable &&
            !wrapper.scrollable && !wrapper.isWebView && wrapper.label.isBlank() &&
            wrapper.hint.isBlank() && wrapper.resId.isBlank() &&
            wrapper.leftPx < candidate.leftPx && wrapper.topPx < candidate.topPx &&
            wrapper.rightPx > candidate.rightPx && wrapper.bottomPx > candidate.bottomPx
    }

    /** A queued native click stays pinned to the same row and exact control.
     * List recycling can preserve both the button label and its coordinates. */
    fun sameTapTarget(before: ScreenRead, after: ScreenRead, target: UiItem, px: Int, py: Int): Boolean {
        if (before.displayId <= 0 || before.displayId != after.displayId || before.pkg.isBlank() ||
            before.pkg != after.pkg || before.width != after.width || before.height != after.height ||
            before.shellWindowId != after.shellWindowId || before.translatedRoot || after.translatedRoot ||
            target.role == "ocr" || target.isPassword || !target.enabled) return false
        val hits = after.items.filter { px in it.leftPx until it.rightPx && py in it.topPx until it.bottomPx }
        val live = hits.singleOrNull { it.copy(id = target.id, focused = target.focused) == target } ?: return false
        if (hits.any { it.isPassword || sendControl(it) }) return false
        if (target.editable) {
            if (target.focused != live.focused || !canFocus(hits, target, target.nx, target.ny)) return false
        } else if (!sameHit(target, hits)) return false
        return sameRow(target, before.items, after.items, live.id)
    }

    // A denied claim did not dispatch. A lost reply may already have changed
    // the app. In neither case should the fallback backends repeat this touch.
    fun terminalTapResult(dispatch: CliSingleInput?): SkydiveActionOutcome? = when (dispatch) {
        CliSingleInput.BLOCKED -> SkydiveActionOutcome(false, "stale_screen_hit")
        CliSingleInput.UNCERTAIN -> SkydiveActionOutcome(false, "tap_dispatched")
        else -> null
    }

    fun wakeForEvent(display: Int, targetPkg: String, since: Long, eventDisplay: Int,
                     pkg: String, eventTime: Long): Boolean =
        display > 0 && eventDisplay == display && eventTime >= since &&
            (targetPkg.isBlank() || targetPkg.equals(pkg, ignoreCase = true))

    fun launchMatches(requested: String, actual: String, active: Boolean, ready: Boolean) =
        ready && active && requested.isNotBlank() && actual.trim().equals(requested, ignoreCase = true)

    // Preflight reads the native tree. OCR can add labels to its cached copy,
    // but that does not give the rest of a canvas native hit targets.
    fun noNativeItems(items: List<UiItem>): Boolean = items.all { it.role == "ocr" }

    private val loadingStatus = Regex(
        """(?:正在(?:加载|載入)中?|(?:加载|載入)中|loading(?=[.…。(%（0-9０-９]))[.…。]*""" +
            """(?:[(（]?(?:100|１００|[0-9０-９]{1,2})[%％][)）]?)?[.…。]*""",
        RegexOption.IGNORE_CASE,
    )

    private val progressLine = Regex(
        """(?:(?:正在)?(?:检查|校验|检测|下载|更新|同步|连接|读取|初始化)(?:资源|版本|服务|数据|文件|网络|服务器|配置)(?:是否最新|中)?[,，.。…]*)?(?:请稍(?:后|候|等)|请等待|pleasewait)[.…。!！]*""",
        RegexOption.IGNORE_CASE,
    )
    // OCR may include a vertical edge of a progress bar. Ignore it only
    // when comparing captions to the fully anchored loading vocabulary.
    private fun caption(label: String) = label.filterNot(Char::isWhitespace).trimStart('|','｜','丨')
    internal fun loadingText(label: String): Boolean {
        if (label.length>48) return false
        val text=caption(label)
        return loadingStatus.matches(text) || progressLine.matches(text)
    }

    /** Ignore only non-interactive OCR fragments already classified as tiny
     * corner decoration. Never ignore a real button or a popup while waiting. */
    fun loadingCanvas(items: List<UiItem>): Boolean {
        if (items.size !in 1..8 || !noNativeItems(items) || items.any {
                it.isWebView || it.editable || it.checkable || it.scrollable || it.isPassword || it.visual != null
            }) return false
        val content = items.filterNot {
            !it.clickable && it.ny !in 64..935 && cornerFragment(it.label, it.nl, it.nt, it.nr, it.nb)
        }
        // OCR may expose both the line and overlapping fragments. Only
        // coalesce fragments on the same row inside an explicit status.
        val message=content.filter {
            it.nx in 380..620 && it.ny in 320..880 && loadingText(it.label)
        }.maxByOrNull { it.label.length } ?: return false
        val whole=caption(message.label)
        val distinct=content.filterNot { item ->
            val fragment=caption(item.label)
            item!==message && fragment.length>=2 && fragment in whole &&
                kotlin.math.abs(item.ny-message.ny)<=9 && item.nl>=message.nl-12 && item.nr<=message.nr+12
        }
        if (distinct.size !in 1..2) return false
        val status = distinct.singleOrNull {
            it.nx in 380..620 && it.ny in 320..880 && loadingText(it.label)
        } ?: return false
        return distinct.all {
            it === status || (it.nx in 415..585 && it.ny in 90..300 && status.ny - it.ny >= 160 &&
                it.label.trim().singleOrNull()?.isLetter() == true && !it.label.trim().equals("x", true))
        }
    }

    // A line of instructions or several links can share one OCR rectangle.
    // Its midpoint is neither a checkbox nor an identifiable link. Keep the
    // caption readable but do not turn the whole line into a synthetic button.
    private val checkboxInstruction = Regex(
        """^(?:请先?|請先?|需先|须先|需要先|必须先|先|請您|请您)(?:勾选|勾選|打勾)|^(?:please )?(?:check|tick|select) (?:the |this |a )?(?:check ?box|box)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val multipleLinks = Regex("""》\s*[、,，和与及或/|·]*\s*《""")

    // OCR sometimes merges a provider icon with the label or drops 登.
    private val signIn = Regex("""(?:登录|登陆|登入|(?:微信|QQ|苹果|谷歌|手机)录)$|^(?:log in|sign in)(?: with .+)?$""", RegexOption.IGNORE_CASE)
    private val skipSignIn = Regex("""(?:免|不|无需|跳过|暂缓|稍后|取消|退出|注销|关闭)(?:账号)?登[录陆入]""")

    fun signInControl(label: String): Boolean {
        val text = label.trim().trimEnd('>', '›', '»', '→').trimEnd()
        return text.length <= 64 && signIn.containsMatchIn(text) && !skipSignIn.containsMatchIn(text)
    }

    // On successive frames the same badge can alternate between a digit
    // and a letter with stray punctuation. Count Unicode letters/numbers
    // so combining marks and surrogate pairs never make a second glyph.
    private val cornerGlyph = Regex("""[^\p{L}\p{N}]*[\p{L}\p{N}][^\p{L}\p{N}]*""")

    // Tiny corner badges, ratings and version fragments are especially
    // ambiguous on a canvas. Retain their text, but require visual grounding
    // instead of inventing a button or checkbox from the OCR midpoint.
    fun cornerFragment(text: String, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        if (right - left !in 0..88 || bottom - top !in 0..48 ||
            (left + right) / 2 in 100..899 || (top + bottom) / 2 in 64..935) return false
        // OCR can also split a single edge badge into numbers and garbled
        // words. Do not expose a second target at the clipped edge. This
        // never applies to a native control or a full-size edge button.
        if ((top + bottom) / 2 !in 18..981 && bottom - top <= 34) return true
        if (cornerGlyph.matches(text)) return true
        return text.any { it.isDigit() } && text.all { it.isDigit() || it in " +-−–—.·/:%％" }
    }

    private val adjacentControls = Regex("""[)）][\s　]*[(（]""")

    private const val verticalBorders = "|｜丨"
    internal fun hasVerticalBorder(item: UiItem) =
        item.role == "ocr" && item.label.any { it in verticalBorders }

    // An OCR box around adjacent pills can contain their rounded borders.
    // Strip only outer edges for exact option comparisons. Never split a
    // merged box or invent a click location from its component labels.
    fun optionText(item: UiItem): String {
        val label = item.label.trim()
        if (item.role != "ocr") return label
        if (adjacentControls.containsMatchIn(label)) return ""
        val text = label.removePrefix("(").removePrefix("（").removeSuffix(")").removeSuffix("）").trim()
        if (!hasVerticalBorder(item)) return text
        // An OCR edge can be mistaken for one vertical stroke. Preserve
        // interior separators and compound captions verbatim. The original
        // label stays intact for sensitive-action and stale-screen checks.
        val start = if (text.firstOrNull()?.let { it in verticalBorders } == true) 1 else 0
        val end = if (text.lastOrNull()?.let { it in verticalBorders } == true) text.length - 1 else text.length
        if (end <= start) return label
        val word = text.substring(start, end).trim()
        return if (word.length in 2..48 && word.none { it in verticalBorders } &&
            word.all { it.isLetterOrDigit() || it == ' ' }) word else label
    }

    fun ocrTapCandidate(label: String): Boolean {
        val text = label.trim().trimStart { it.isWhitespace() || it in "|｜丨" }
        if (text.isEmpty() || adjacentControls.containsMatchIn(text) || loadingText(text) || checkboxInstruction.containsMatchIn(text) || multipleLinks.containsMatchIn(text)) return false
        return !(text.startsWith("我已阅读") && '《' in text)
    }

    /** Issue only when there is room to print the entire proof on the outgoing copy. */
    fun canvasCode(
        guard: SkydiveScreenGuard, displayId: Int, state: String, items: List<UiItem>,
        width: Int, height: Int, readable: Boolean,
    ): String? {
        if (!readable || displayId <= 0 || state.isBlank() || width < 128 || height < 64 ||
            !noNativeItems(items) || items.any { it.isPassword }) return null
        return guard.issue(displayId, state)
    }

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
        private val editor = before.singleOrNull { it.editable }
        private val draft = SkydiveFeedback.draft(before)
        private val previous = signs(before)

        private fun signs(items: List<UiItem>) = items.asSequence()
            .filter { !it.editable && !it.isPassword && it.role != "ocr" &&
                !(it.clickable && status.matches(it.label.trim())) }
            .map { it.label.lineText() }
            .filter { it.isNotEmpty() && (it == draft || status.matches(it) || failure.matches(it)) }
            .groupingBy { it }.eachCount()

        fun update(items: List<UiItem>): Update {
            // A previous message may turn "Read" while this draft is still
            // in the editor. Do not lift the duplicate-send guard on that edge.
            val fields = items.filter { it.editable }
            val current = fields.singleOrNull()
            val cleared = editor != null && draft != null && current != null &&
                current.enabled && !current.isPassword && current.role != "ocr" &&
                current.resId == editor.resId && current.className == editor.className &&
                current.hint == editor.hint &&
                (current.label.isBlank() || current.label.lineText() == current.hint.lineText())
            var result = Update.PENDING
            for ((label, count) in signs(items)) {
                if (count <= (previous[label] ?: 0)) continue
                if (failure.matches(label)) return Update.FAILED
                if (cleared || (fields.isEmpty() && label == draft)) result = Update.VISIBLE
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

/**
 * Called only after rejecting an input and reading the current canvas. This
 * records negative evidence only. A null result keeps the normal refusal.
 */
internal class SkydiveInvalidElementGuard {
    private data class Rejection(
        val ticket: Long, val display: Int, val pkg: String, val window: String,
        val width: Int, val height: Int, val id: Int, val choices: List<Int>,
    )

    // At most one failed request per live feed. Never retain a screen or visual binding.
    private val last = java.util.WeakHashMap<VirtualScreenFeed, Rejection>()

    @Synchronized fun clear(feed: VirtualScreenFeed) {
        last.remove(feed)
    }

    @Synchronized fun rejected(
        feed: VirtualScreenFeed, ticket: Long, screen: ScreenRead, window: String, id: Int?,
    ): String? {
        if (id == null || !SkydiveFeedback.noNativeItems(screen.items) || screen.items.any { it.isPassword }) {
            clear(feed)
            return null
        }
        val choices = screen.items.filter { it.enabled && it.clickable }
        if (choices.any { it.id == id }) {
            clear(feed)
            return null
        }
        // A new state ID, a noisy caption or a re-created visual binding is
        // not a new actionable target. Preserve changes in label, ID or bounds.
        val key = Rejection(ticket, screen.displayId, screen.pkg, window, screen.width, screen.height,
            id, choices.map { it.copy(visual = null).hashCode() }.sorted())
        if (last.put(feed, key) == key) {
            return "ELEMENT_RETRY_PAUSED: element=$id 仍无效，已暂停，未执行操作。请停止重试，不要猜坐标。" +
                "只有在出现可核实的新目标后才能继续，否则请用户接管。"
        }
        return "SCREEN_UNVERIFIED: element=$id 已失效或不可点击，未执行操作。不要重试该编号。" +
            "请核对最新画面，只选择可确认的有效目标，无法确认时请暂停。\n${screen.formattedTree}"
    }
}
