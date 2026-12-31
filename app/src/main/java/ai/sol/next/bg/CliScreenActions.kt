// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.MobileScreenSteps.Companion.SCAN_QQ
import ai.sol.next.bridge.ScreenCondition
import ai.sol.next.core.agent.ClickOriginProof
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** One instance per pinned app and display. The owner validates turn tokens and
 * final outcomes. A dispatch here only acknowledges one step. */
internal class CliScreenActions(
    private val io: OsDriverPort,
    private val display: Int,
    private val pkg: String,
    private val owns: () -> Boolean,
    private val beforeAction: () -> Unit,
    // A pinned display can verify ownership, connection and foreground together.
    // Wrapped drivers retain their own per-operation checks.
    private val boundForeground: (() -> Boolean)? = null,
) {
    private val lock = Mutex()
    private val progressHints = CliProgressHints()
    private var previous: UiSnapshot? = null
    private var frame: CliScreenView? = null
    // A full observation followed only by verified single-card deltas is
    // complete for comparisons. Action handles still come solely from previous.
    private var lastWasDelta = false
    private var receiptCard: CliScreenView.CardReceipt? = null
    private val qq = io as? VirtualQqDriver
    private val qqLevel = qq != null
    private var expanded = false
    private var scanOffered = false
    // Continuation is valid only on the next frame of the same read-only lookup.
    private var findPage: FindPage? = null
    private data class FindPage(val query: String, val offset: Int)
    private var change: CliFrameEvidence.Change? = null
    // A fresh frame token prevents retransmission of a command. It cannot tell us
    // whether an interrupted dispatch took effect. Keep these markers across reads,
    // re-numbering and guidance changes within this job. They never leave the worker.
    private data class ClickKey(val activity: String, val caption: String, val checked: Boolean, val selected: Boolean)
    private val uncertainClicks = mutableSetOf<ClickKey>()
    // No private text or screenshots are retained. Distinguish a lost receipt
    // on a static display from the next legitimate scroll on a changed page.
    private data class PendingMove(val op: String, val direction: String, val shape: Long)
    private val uncertainMoves = mutableSetOf<PendingMove>()
    private var eligible = false
    var timing = Timing()
        private set

    /** One worker, one step. Only counters, durations and fixed tokens may enter logcat. */
    class Timing {
        var reads = 0
        var visual = 0
        var wakes = 0
        var readNs = 0L
        var visualNs = 0L
        var actionNs = 0L
        var waitNs = 0L
        var confirmNs = 0L

        fun fields(op: String, reply: String): String {
            val operation = op.takeIf { it in operations } ?: "unknown"
            val status = when {
                reply.startsWith("status=observed ") || reply.startsWith("status=observed\n") -> "observed"
                reply.startsWith("status=dispatched ") -> "dispatched"
                reply.startsWith("status=blocked ") -> "blocked"
                else -> "uncertain"
            }
            val condition = when (reply.substringBefore('\n').substringAfter(" condition=", "").substringBefore(' ')) {
                "matched" -> "matched"
                "timeout" -> "timeout"
                "target_changed" -> "target_changed"
                else -> "none"
            }
            return "op=$operation status=$status condition=$condition reads=$reads visual=$visual wakes=$wakes " +
                "read_ms=${readNs / 1_000_000} visual_ms=${visualNs / 1_000_000} action_ms=${actionNs / 1_000_000} " +
                "wait_ms=${waitNs / 1_000_000} confirm_ms=${confirmNs / 1_000_000}"
        }
    }

    /** Drop any association with the prior operator or prior instructions. */
    suspend fun resetEvidence() = lock.withLock {
        qq?.resetEvidence()
        progressHints.clear()
        lastWasDelta = false
        receiptCard = null
        findPage = null
        previous = null
        frame = null
        expanded = false
        scanOffered = false
        eligible = false
        change = null
    }

    suspend fun finish(goal: String, quote: String): CliFrameEvidence.Verdict = lock.withLock {
        val missing = CliFrameEvidence.missing
        val old = previous ?: return@withLock missing
        val prior = frame ?: return@withLock missing
        previous = null
        frame = null
        if (!eligible || qqLevel || quote.length !in 2..80) return@withLock missing
        try {
            // Repeated values are common in lists. Only disambiguate read-only
            // results when a single visible row independently proves the target.
            fun exactRows(screen: UiSnapshot) = screen.elements.filter { label(it) == quote }
            fun row(screen: UiSnapshot, item: UiElement): String {
                val group = prior.groupIds(item.id)
                return screen.elements.filter { (group.isEmpty() || it.id in group) &&
                    abs(it.bounds.centerY - item.bounds.centerY) <= 12 }.joinToString(" ", transform = ::label)
            }
            val matches = exactRows(prior.page)
            if (matches.isEmpty() || matches.size > 24 || matches.any { it.id <= 0 || !it.bounds.isValid }) return@withLock missing
            val node = matches.singleOrNull() ?: run {
                if (change != null || matches.any { it.editable || it.clickable && !it.fromOcr }) return@withLock missing
                matches.singleOrNull { item ->
                    val context = row(prior.page, item)
                    !CliFrameEvidence.evaluate(goal, item, quote, quote, null).verified &&
                        CliFrameEvidence.evaluate(goal, item, quote, context, null).verified
                } ?: return@withLock missing
            }
            if (old.elements.singleOrNull { it.id == node.id } != node) return@withLock missing
            if (change != null && receiptCard?.let { node.id !in it.ids || prior.resultGroup(node.id) != it.ids } == true)
                return@withLock missing
            val exposed = row(old, node)
            val complete = row(prior.page, node)
            // A value at the frame boundary may have an off-list qualifier or a second price.
            // Neither hidden context alone nor a clipped row may establish success.
            val live = capture(node.fromOcr, prior = prior) ?: return@withLock missing
            val proof = view(live, prior)
            if (!sameWindow(old, live) || !proof.sameRow(prior, node) ||
                change != null && receiptCard?.let { !proof.keepsReceipt(prior, it) } == true ||
                live.elements.singleOrNull { it.id == node.id } != node || exactRows(live) != matches ||
                (matches.size > 1 && matches.any { !proof.sameRow(prior, it) }) || !owned()) return@withLock missing
            val verdict = CliFrameEvidence.evaluate(goal, node, quote, exposed, change)
            if (verdict.verified && exposed != complete)
                CliFrameEvidence.evaluate(goal, node, quote, complete, change) else verdict
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            missing
        }
    }

    private fun owned() = display > 0 && pkg.isNotBlank() &&
        (boundForeground?.invoke() ?: (owns() && io.isConnected() && io.isBackgroundDisplayActive() &&
            io.currentForegroundPackage() == pkg))

    // UiElement is immutable. Only skip the same per-string checks for an exact
    // element of the last validated page of this worker. Never reuse a screen,
    // user consent, foreground check, focus state or driver handle.
    private fun valid(page: UiSnapshot, prior: CliScreenView?): Boolean {
        if (page.pkg != pkg || page.displayId != display || page.widthPx <= 0 || page.heightPx <= 0 ||
            page.snapshotId <= 0 || page.focusedInput?.isPassword == true ||
            privateScreen.containsMatchIn(page.activity)) return false
        // One matcher per observation. Never retain a raw field past this check.
        val matcher = secret.toPattern().matcher("")
        fun sensitive(text: String) = text.isNotEmpty() && matcher.reset(text).find()
        if (sensitive(page.ocrSummary) || sensitive(page.focusedInput?.hint.orEmpty())) return false
        return page.elements.none { node ->
            prior?.hasExactControl(node) != true &&
                (sensitive(node.label) || sensitive(node.hint) || sensitive(node.resourceId) || sensitive(node.value))
        }
    }

    private fun inspectNative(page: UiSnapshot, lookup: ScreenCondition?, prior: CliScreenView?): CliDisplayScope.Read = when {
        !valid(page, prior) -> CliDisplayScope.Read.BLOCKED
        !needsOcr(page, lookup, prior) -> CliDisplayScope.Read.NATIVE
        owned() -> CliDisplayScope.Read.VISUAL
        else -> CliDisplayScope.Read.BLOCKED
    }

    private suspend fun capture(
        visual: Boolean = false, lookup: ScreenCondition? = null, prior: CliScreenView? = null,
        wake: CliFrameWake? = null,
    ): UiSnapshot? {
        // QQ must accept each native observation through its own evidence policy.
        val scope = CliDisplayScope(display, pkg, expanded, wake = wake,
            inspect = if (!visual && !qqLevel) ({ page -> inspectNative(page, lookup, prior) }) else null, timing = timing)
        val start = System.nanoTime()
        timing.reads++
        return try {
            withContext(scope) { captureBound(visual, scope, lookup, prior) }
        } finally {
            timing.readNs += System.nanoTime() - start
        }
    }

    private suspend fun captureBound(
        visual: Boolean, scope: CliDisplayScope, lookup: ScreenCondition?, prior: CliScreenView?,
    ): UiSnapshot? {
        if (!owned()) return null
        val native = if (visual) null else io.captureControlPage()
        val page = when {
            scope.read == CliDisplayScope.Read.BLOCKED -> return null
            scope.read != null -> native?.takeIf { scope.sameNative(it) || valid(it, prior) } ?: return null
            native != null && !valid(native, prior) -> return null
            native != null && !needsOcr(native, lookup, prior) -> native
            else -> {
                if (!visual && !owned()) return null
                io.captureGroundedSnapshot(includeAnnotatedImage = true, encodeImage = false)?.takeIf { scope.read != CliDisplayScope.Read.BLOCKED && valid(it, prior) }
                    ?: return null
            }
        }
        // The capture itself supplied the display and foreground package. Query
        // the foreground again immediately before dispatch, not for each label.
        if (!owns()) return null
        return page.copy(imageBase64 = null, qrCodes = emptyList())
    }

    private fun needsOcr(page: UiSnapshot, lookup: ScreenCondition?, prior: CliScreenView?): Boolean {
        fun visibleLabel(node: UiElement) = prior?.priorCaption(node) ?: caption(node)
        if (page.focusedInput != null || page.elements.any { it.editable }) return false
        // A native toolbar can hide the fact that a WebView has no accessible body.
        // Only explicitly requested missing labels may trigger this extra local read.
        if (!qqLevel && lookup != null && page.elements.any { it.className.endsWith("WebView") ||
                it.displayName.equals("WebView", ignoreCase = true) } &&
            page.elements.none { node -> node.fromOcr || node.bounds.isValid && lookup.accepts(node) && visibleLabel(node).let { label ->
                lookup.labels.any { label.contains(it, ignoreCase = true) }
            } })
            return true
        var webView = false
        var named = 0
        for (node in page.elements) {
            if (node.className.endsWith("WebView") || node.displayName.equals("WebView", ignoreCase = true)) {
                webView = true
            } else if (node.bounds.isValid && visibleLabel(node).isNotBlank()) {
                named++
                if (named > 3) return false
            }
        }
        // Native titles and toolbar buttons can surround an otherwise opaque WebView.
        return webView || named == 0
    }

    private fun label(node: UiElement) = caption(node).take(80)

    private fun caption(node: UiElement): String {
        // Never export editor values, raw OCR summaries, QR codes or driver diagnostics.
        val raw = if (node.editable) "" else node.label.ifBlank { node.hint }
        if (raw.isBlank()) return ""
        val clean = raw.replace(invisible, "").trim()
        if (clean.length > 512) return ""
        if (qqLevel && !qqControl.matches(clean) && !qqProgress.matches(clean)) return ""
        return personal.replace(SolPrivacyRedactor.redactStrict(clean), "[已隐藏]")
    }

    private fun view(page: UiSnapshot, prior: CliScreenView? = null) =
        CliScreenView(page.copy(ocrSummary = ""), qqLevel) { prior?.priorCaption(it) ?: caption(it) }

    // A fresh list can reuse all of the previous numbers, including the action ID.
    // Validate each observed transition independently of the chosen wire format.
    private fun validateReceipt(prior: CliScreenView?, current: CliScreenView) {
        val receipt = receiptCard ?: return
        if (prior == null || !current.keepsReceipt(prior, receipt)) {
            change = null
            receiptCard = null
        }
    }

    private fun describe(
        current: CliScreenView, prior: CliScreenView?, diff: Boolean, priority: List<Int> = emptyList(),
        query: String = "", seen: Set<Int> = emptySet(), anyText: List<String> = emptyList(),
        basis: UiSnapshot? = null, allowScan: Boolean = true,
    ): String {
        val card = if (diff && !qqLevel && prior != null && basis != null && seen.isEmpty() &&
            anyText.isEmpty() && basis.snapshotId == prior.page.snapshotId && sameWindow(basis, current.page))
            current.changedCard(prior, if (lastWasDelta) prior.page else basis)?.takeIf { delta ->
                priority.all { id -> delta.shown.elements.any { it.id == id } }
            } else null
        lastWasDelta = card != null
        validateReceipt(prior, current)
        val output = card ?: current.render(priority, diff, prior, query, seen, anyText)
        previous = output.shown
        frame = current
        val hint = qq?.rowHint(output.shown).orEmpty().let {
            if (allowScan) it else it.removePrefix("scan_available=true").removePrefix("，")
        }
        val showHint = hint.isNotEmpty() && output.body.length + hint.length <= 5_800
        scanOffered = showHint && hint.startsWith("scan_available=true")
        val body = if (showHint)
            output.body + "\nQQ 本页核对 · " + hint else output.body
        if (seen.isNotEmpty()) {
            progressHints.clear()
            return body
        }
        return progressHints.record(current.publicShape()) + body
    }

    private fun sameWindow(old: UiSnapshot, live: UiSnapshot) =
        old.snapshotId != live.snapshotId && old.activity == live.activity &&
            old.widthPx == live.widthPx && old.heightPx == live.heightPx

    private data class WaitResult(val view: CliScreenView?, val state: String, val ids: List<Int>)

    /** Read-only. An accessibility event wakes the driver early. A bounded second
     * read also handles WebViews and apps that never emit an accessibility event. */
    private suspend fun await(
        condition: ScreenCondition, prior: CliScreenView, origin: UiSnapshot,
        card: CliCardWait? = null, clickedId: Int? = null,
    ): WaitResult? {
        var latest: CliScreenView? = null
        var ids = emptyList<Int>()
        var state = "timeout"
        val complete = withTimeoutOrNull(condition.timeoutMs) {
            val lookup = condition.takeIf { card == null && it.labels.isNotEmpty() }
            var previousId = origin.snapshotId
            while (true) {
                currentCoroutineContext().ensureActive()
                val wake = CliFrameWake(display)
                val sample = capture(lookup = lookup, prior = latest ?: prior, wake = wake)
                    ?: return@withTimeoutOrNull false
                if (sample.snapshotId == previousId) return@withTimeoutOrNull false
                previousId = sample.snapshotId
                val current = view(sample, latest ?: prior)
                validateReceipt(latest ?: prior, current)
                latest = current
                if (condition.state == "window_changed") {
                    if (origin.activity.isNotBlank() && sample.activity.isNotBlank() && origin.activity != sample.activity) {
                        state = "matched"
                        break
                    }
                } else {
                    if (condition.id != null && !current.sameTarget(prior, condition.id)) {
                        state = "target_changed"
                        break
                    }
                    if (card != null) {
                        val matches = card.matches(prior, current)
                        if (matches == null) {
                            state = "target_changed"
                            break
                        }
                        ids = matches
                    } else {
                        ids = current.matches(condition)
                        // Backward-compatible calls may not supply card_id. When the
                        // clicked card is still here, a status on a *different*
                        // confirmed card cannot wake this call. Preserve page-wide
                        // matches for navigation, banners and ordinary lookups.
                        if (clickedId != null && ids.isNotEmpty() && origin.activity == sample.activity &&
                            condition.labels.isNotEmpty()) {
                            val group = prior.groupIds(clickedId)
                            if (group.isNotEmpty() && current.groupIds(clickedId) == group)
                                ids = ids.filter { it in group || current.groupIds(it).isEmpty() }
                        }
                    }
                    if (ids.isNotEmpty()) {
                        state = "matched"
                        break
                    }
                }
                val lastSignature = sample.frameDHash
                val watchVisual = lastSignature.isNotEmpty() && sample.elements.any { it.fromOcr }
                var unchangedChecks = 0
                // Avoid redoing expensive OCR on an unchanged image. A forced
                // recheck remains necessary because a small update can evade a hash.
                do {
                    val started = System.nanoTime()
                    timing.wakes++
                    try {
                        wake.await { io.awaitForegroundChange(175L) }
                        if (!owned()) return@withTimeoutOrNull false
                        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                        if (elapsedMs < 16L) delay(16L - elapsedMs)
                    } finally {
                        timing.waitNs += System.nanoTime() - started
                    }
                    unchangedChecks++
                    if (!watchVisual || unchangedChecks >= 3 || !io.currentFrameSignature().endsWith(lastSignature)) break
                } while (true)
            }
            true
        }
        if (complete == false || !owned()) return null
        if (complete == null) return WaitResult(latest, "timeout", emptyList())
        return WaitResult(latest, state, ids)
    }

    private fun focused(page: UiSnapshot): UiElement? {
        val focus = page.focusedInput ?: return null
        val field = page.elements.singleOrNull { it.focused && it.editable } ?: return null
        return field.takeIf {
            !it.fromOcr && it.enabled && it.bounds.isValid && !focus.isPassword && it.id > 0 && focus.elementId == it.id &&
                page.elements.count { node -> node.id == field.id } == 1
        }
    }

    // The accessibility tree contains a trimmed, 64-unit preview. Focus readback
    // is collected separately. Never infer a full match from either one alone.
    private fun exactInput(page: UiSnapshot, field: UiElement, text: String): Boolean {
        if (page.focusedInput?.text != text || field.value.isBlank()) return false
        if (field.value.all { it.isWhitespace() || it in "*＊•●·∙◦▪" || it.category == CharCategory.FORMAT }) return false
        val value = text.trim()
        return field.value == value || field.value == value.take(64)
    }

    private fun verifiedInput(before: UiSnapshot, after: UiSnapshot, text: String): Boolean {
        val original = focused(before) ?: return false
        val field = focused(after) ?: return false
        // Element numbers can be reused by a replacement screen or dialog.
        return sameWindow(before, after) &&
            original.copy(label = field.label, value = field.value) == field && exactInput(after, field, text)
    }

    private fun confirmation(page: UiSnapshot, target: UiElement): String? {
        // The scoped QQ driver admits only permitted level actions. Its own
        // allowClick consumes the ID and enforces separate check-in and claim scopes.
        if (qqLevel) return null
        val action = listOf(target.label, target.hint, target.resourceId, target.value)
            .joinToString(" ").replace(invisible, "").trim()
        val screen = page.elements.joinToString("\n") { it.label }.take(8192) + "\n" + page.ocrSummary.take(4096)
        val decision = SolSensitiveGuard.evaluateAction("ui_click", action, pkg, screen)
        return when {
            decision?.requiresConfirmation == true -> decision.title
            ExecutionPolicy.risky(action) || external.containsMatchIn(action) -> "确认执行此操作"
            else -> null
        }
    }

    private suspend fun scrollOnce(
        page: UiSnapshot, direction: String, id: Int?, current: () -> Boolean = ::owned,
    ) = withContext(ClickOriginProof.from(page, id) +
        CliDisplayScope(display, pkg, expanded, authorizeClick = current)) {
        if (!current()) return@withContext null
        io.groundedScroll(direction, id, findText = null, maxPages = 1)
    }

    /** The CLI may request one bounded inspection, never a list of arbitrary
     * actions. The just-verified post-scroll frame is the next turn's origin.
     * An interruption leaves the same uncertain-move fence as a single scroll. */
    private suspend fun scanList(
        old: UiSnapshot, prior: CliScreenView, current: () -> Boolean,
    ): String {
        val driver = qq ?: return LOST
        fun authorized() = current() && owned()
        if (!authorized() || !driver.canContinueReadOnlyScan(old)) return LOST
        var moving = false
        return try {
            withTimeoutOrNull(4_500L) {
                val fresh = capture(prior = prior) ?: return@withTimeoutOrNull LOST
                var live = view(fresh, prior)
                if (!sameWindow(old, fresh) || !live.sameSearchPage(prior) || !authorized() ||
                    !driver.canContinueReadOnlyScan(fresh)) return@withTimeoutOrNull LOST
                val visited = mutableSetOf<Long>()
                var turns = 0
                var stop = "limit"
                while (turns < 3) {
                    currentCoroutineContext().ensureActive()
                    val page = live.page
                    if (!authorized()) return@withTimeoutOrNull LOST
                    if (!driver.canContinueReadOnlyScan(page)) { stop = "review"; break }
                    val move = PendingMove("scroll", "down", live.publicShape())
                    if (!visited.add(move.shape)) { stop = "repeat"; break }
                    if (move in uncertainMoves) return@withTimeoutOrNull UNCERTAIN
                    beforeAction()
                    if (!authorized()) return@withTimeoutOrNull LOST
                    uncertainMoves.add(move)
                    moving = true
                    val start = System.nanoTime()
                    val result = try {
                        scrollOnce(page, "down", null, ::authorized) ?: return@withTimeoutOrNull UNCERTAIN
                    } finally { timing.actionNs += System.nanoTime() - start }
                    if (!result.ok) {
                        if (result.method !in refused && result.method != "cli_helper_required")
                            return@withTimeoutOrNull UNCERTAIN
                        uncertainMoves.remove(move)
                        return@withTimeoutOrNull "status=blocked 本次翻页未执行，请重新核对当前页面。"
                    }
                    if (!authorized()) return@withTimeoutOrNull UNCERTAIN
                    val next = capture(prior = live) ?: return@withTimeoutOrNull UNCERTAIN
                    if (!sameWindow(page, next) || !authorized()) return@withTimeoutOrNull UNCERTAIN
                    live = view(next, live)
                    turns++
                    uncertainMoves.remove(move)
                    moving = false
                    if (result.scrollState == "AT_EDGE") { stop = "edge"; break }
                    if (live.publicShape() in visited) { stop = "repeat"; break }
                    if (!driver.canContinueReadOnlyScan(next)) { stop = "review"; break }
                }
                if (!authorized()) return@withTimeoutOrNull LOST
                "status=observed op=$SCAN_QQ scrolls=$turns stop=$stop 只读，仍需核对清单。" +
                    describe(live, prior, false, allowScan = stop == "limit")
            } ?: if (moving) UNCERTAIN else "status=blocked 读取超时，请重新观察。"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (moving) UNCERTAIN else LOST
        }
    }

    suspend fun run(
        op: String, id: Int?, text: String, direction: String,
        condition: ScreenCondition? = null, diff: Boolean = false, scanCurrent: (() -> Boolean)? = null,
    ): String = lock.withLock {
        timing = Timing()
        val old = previous
        val prior = frame
        val mayScan = scanOffered
        scanOffered = false
        val cursor = findPage
        findPage = null
        previous = null
        frame = null
        eligible = false
        if (op !in reads) {
            change = null
            receiptCard = null
        }
        var attempted = false
        try {
            if (op !in operations || id != null && (id <= 0 || op !in numbered) ||
                op !in textOps && text.isNotEmpty() || op != "scroll" && direction.isNotEmpty() ||
                op == "find" && (!ScreenCondition.validText(text) || secret.containsMatchIn(text)) ||
                op == "wait_for" && (condition == null || condition.id != id || condition.text != text.trim()) ||
                condition != null && (op !in canWait || !condition.valid() || condition.labels.any(secret::containsMatchIn) ||
                    condition.id != null && old?.elements?.none { it.id == condition.id } != false) ||
                op == "click" && id == null ||
                op == "type" && (qqLevel || text.isBlank() || text.length > 2000 ||
                    text.any(Char::isISOControl) || secret.containsMatchIn(text) ||
                    SolPrivacyRedactor.redactStrict(text) != text) ||
                op == "scroll" && (direction !in directions || qqLevel && direction !in vertical)
            ) return@withLock "status=blocked 操作或参数不适用，请重新观察。"
            if (op != "observe" && (old == null || prior == null))
                return@withLock "status=blocked 请先观察当前虚拟屏。"
            if (op == SCAN_QQ) {
                if (!mayScan || diff || scanCurrent == null)
                    return@withLock "status=blocked 仅可在本人 QQ 等级清单提示可继续时只读翻页。"
                return@withLock scanList(requireNotNull(old), requireNotNull(prior), scanCurrent)
            }
            val card = if (condition?.cardId != null) {
                if (op !in setOf("click", "wait_for") || prior == null || old == null)
                    return@withLock "status=blocked 卡片条件只适用于点击或等待。"
                CliCardWait.bind(prior, old, condition, id)
                    ?: return@withLock "status=blocked condition=target_changed 请核对最新卡片标题和编号。"
            } else null
            // Keep the same local numbering for every re-read of a selected handle.
            // An explicit observe returns to the smaller default observation.
            if (op == "find" || op == "wait_for" && card == null && !condition?.labels.isNullOrEmpty()) expanded = true
            if (op == "observe") expanded = false
            if (op == "wait_for") {
                val result = await(requireNotNull(condition), requireNotNull(prior), requireNotNull(old), card)
                    ?: return@withLock LOST
                val current = result.view ?: return@withLock "status=blocked condition=timeout 未取得新的有效画面。"
                eligible = result.state == "matched"
                return@withLock "status=observed condition=" + result.state + " matches=" + result.ids.size +
                    describe(current, prior, diff, result.ids, text.trim(), anyText = condition.anyText,
                        basis = old.takeIf { eligible && card != null })
            }
            val chosen = id?.let { key -> old?.elements?.singleOrNull { it.id == key } }
            var page = capture(chosen?.fromOcr == true, if (op == "find") ScreenCondition(text.trim()) else null, prior)
                ?: return@withLock LOST
            fun reject(reason: String) = "status=blocked " + reason + describe(view(page, prior), prior, diff)
            if (op == "observe" || op == "find") {
                if (old?.snapshotId == page.snapshotId) return@withLock LOST
                val current = view(page, prior)
                val found = if (op == "find") current.find(text) else emptyList()
                eligible = true
                if (op != "find") return@withLock "status=observed" + describe(current, prior, diff, basis = old)
                val query = text.trim()
                val start = cursor?.takeIf { it.query == query && it.offset in found.indices &&
                    prior != null && current.sameSearchPage(prior) }?.offset ?: 0
                val body = describe(current, prior, diff, found.drop(start), query, found.take(start).toSet())
                val displayed = previous?.elements.orEmpty().mapTo(HashSet()) { it.id }
                val end = start + found.asSequence().drop(start).takeWhile { it in displayed }.count()
                val more = end in (start + 1) until found.size
                if (more) findPage = FindPage(query, end)
                val summary = " matches=${found.size} scrolled=false" +
                    (if (found.isEmpty()) "" else " range=${start + 1}-$end") +
                    (if (more) " more=true 使用相同 find 读取下一批，不会滚动。" else "")
                return@withLock "status=observed" + summary + body
            }
            if (old == null || !sameWindow(old, page)) return@withLock reject("画面已变化，请重新定位。")
            if (id != null && (chosen == null || !chosen.enabled ||
                    page.elements.singleOrNull { it.id == id } != chosen))
                return@withLock reject("编号对应的控件已变化，请重新定位。")

            var clickKey: ClickKey? = null
            when (op) {
                "click" -> {
                    val target = chosen ?: return@withLock reject("请选择已观察的控件。")
                    if (prior == null) return@withLock LOST
                    val live = view(page, prior)
                    if (!live.sameActionRow(prior, target)) return@withLock reject("同行内容已变化，请重新定位。")
                    if (card != null) {
                        val matches = card.matches(prior, live)
                            ?: return@withLock reject("condition=target_changed 卡片已变化，未点击。")
                        if (matches.isNotEmpty()) return@withLock reject("卡片已符合条件，未重复点击。")
                    }
                    if ((!target.clickable && !target.editable && !target.checkable && !target.fromOcr && !qqLevel) ||
                        target.fromOcr && target.bounds.area > 100_000)
                        return@withLock reject("该控件不可点击。")
                    if (qq != null && !qq.canClick(page, target.id))
                        return@withLock reject("QQ 等级页未确认本行可操作，请继续核对其他项目。")
                    // QQ uses a task-and-progress key. A generic button label such
                    // as 领取 can occur on multiple unrelated rows in one list.
                    if (SkydiveFeedback.signInControl(target.label))
                        return@withLock reject("检测到登录入口，请用户自行完成登录或选择免登录功能。")
                    if (qq == null) clickKey = ClickKey(page.activity, caption(target), target.checked, target.selected)
                    val repeat = clickKey in uncertainClicks
                    val title = confirmation(page, target) ?: if (repeat) "上次点击结果不明，确认再次点击？" else null
                    if (title != null) {
                        val start = System.nanoTime()
                        val granted = try {
                            owned() && io.requestUserConfirmation(title,
                                (if (repeat) "上次操作可能已生效。请先核对结果，避免重复操作。" else "") +
                                "请核对本屏内容和目标后再确认点击 #" + target.id + " " + label(target) + "。仅本次有效。")
                        } finally { timing.confirmNs += System.nanoTime() - start }
                        if (!granted) return@withLock "status=blocked 未获本次确认，未点击。"
                        val approved = page
                        page = capture(target.fromOcr, prior = prior) ?: return@withLock LOST
                        if (!sameWindow(approved, page) || approved.elements != page.elements ||
                            approved.focusedInput != page.focusedInput || approved.ocrSummary != page.ocrSummary ||
                            !view(page, prior).sameActionRow(prior, target) ||
                            card != null && card.matches(prior, view(page, prior))?.isEmpty() != true)
                            return@withLock reject("确认期间页面已变化，未点击。")
                    }
                }
                "type" -> {
                    val field = focused(page)
                    if (field == null || field != focused(old) || id != null && id != field.id ||
                        page.focusedInput != old.focusedInput)
                        return@withLock reject("请先点击同一非密码输入框并确认焦点。")
                    // Replacing identical text can fire search/autosave listeners again.
                    // Keep any requested wait read-only and preserve outstanding write guards.
                    if (exactInput(page, field, text)) {
                        if (!owned()) return@withLock LOST
                        val wait = condition?.let {
                            if (it.labels.isNotEmpty()) expanded = true
                            await(it, requireNotNull(prior), page) ?: return@withLock LOST
                        }
                        val current = if (wait == null) view(page, prior) else
                            wait.view ?: return@withLock "status=blocked condition=timeout 未重复输入。"
                        eligible = wait == null || wait.state == "matched"
                        val summary = wait?.let { " condition=" + it.state + " matches=" + it.ids.size }.orEmpty()
                        return@withLock "status=observed" + summary + " 输入框原有内容已匹配，未重复输入或提交。" +
                            describe(current, prior, diff, wait?.ids.orEmpty(), condition?.text.orEmpty(),
                                anyText = condition?.anyText.orEmpty())
                    }
                }
                "scroll" -> if (id != null && chosen?.scrollable != true)
                    return@withLock reject("请选择可滚动控件。")
            }
            val move = if (op == "scroll" || op == "type" || op == "back")
                PendingMove(op, direction, view(page, prior).publicShape()) else null
            if (move != null && move in uncertainMoves) {
                val start = System.nanoTime()
                val action = when (op) { "back" -> "返回"; "type" -> "输入"; else -> "滚动" }
                val granted = try {
                    owned() && io.requestUserConfirmation("上次${action}结果不明，确认再次操作？",
                        "请先核对当前虚拟屏是否已经生效。本次确认仅允许一次$action。")
                } finally { timing.confirmNs += System.nanoTime() - start }
                if (!granted) return@withLock "status=blocked 未获本次确认，未重复操作。"
                val approved = page
                page = capture(prior = prior) ?: return@withLock LOST
                if (!sameWindow(approved, page) || approved.elements != page.elements ||
                    approved.focusedInput != page.focusedInput || approved.ocrSummary != page.ocrSummary)
                    return@withLock reject("确认期间页面已变化，未执行。")
            }
            currentCoroutineContext().ensureActive()
            if (!owns()) return@withLock LOST
            if (op != "wait") beforeAction()
            if (!owned()) return@withLock LOST
            // Start pessimistically. A thrown exception, cancellation or missing
            // post-action frame must not silently re-arm this same target.
            val firstAttempt = clickKey != null && uncertainClicks.add(clickKey)
            val firstMove = move != null && uncertainMoves.add(move)
            attempted = true
            val actionStart = System.nanoTime()
            val result = try { when (op) {
                "click" -> withContext(ClickOriginProof.from(page, id) +
                    CliDisplayScope(display, pkg, expanded, authorizeClick = ::owned)) {
                    if (!owns()) return@withContext null
                    io.groundedClick(id = id)
                } ?: return@withLock LOST
                // Bind the focused editor even when the CLI omitted its ID. Passing
                // that ID to groundedType itself would allow an extra focus click.
                "type" -> withContext(ClickOriginProof.from(page, page.focusedInput?.elementId) +
                    CliDisplayScope(display, pkg, expanded, expectedFocus = page.focusedInput, authorizeClick = ::owned)) {
                    if (!owns()) return@withContext null
                    io.groundedType(text = text, clear = true, submit = false)
                } ?: return@withLock LOST
                "scroll" -> scrollOnce(page, direction, id) ?: return@withLock LOST
                "back" -> withContext(ClickOriginProof.from(page, null) +
                    CliDisplayScope(display, pkg, expanded, authorizeClick = ::owned)) {
                    if (!owns()) return@withContext null
                    io.groundedNavigate(op)
                } ?: return@withLock LOST
                else -> io.groundedNavigate(op)
            } } finally { timing.actionNs += System.nanoTime() - actionStart }
            if (!result.ok && (result.method in refused || result.method == "cli_helper_required")) {
                if (firstAttempt) uncertainClicks.remove(clickKey)
                if (firstMove) uncertainMoves.remove(move)
                if (result.method == "cli_helper_required")
                    return@withLock "status=blocked 未执行。请重新连接虚拟屏助手，再观察当前画面，勿自动重放。"
            }
            val group = if (op == "click" && id != null) prior?.groupIds(id).orEmpty() else emptyList()
            val write = if (!qqLevel && op == "click" && result.ok && chosen != null)
                CliFrameEvidence.change(page, chosen) else null
            val boundWrite = write != null && group.isNotEmpty()
            if (write != null) {
                if (boundWrite) receiptCard = prior?.cardReceipt(group, condition?.cardId, requireNotNull(id), write)
                change = write.takeIf { !boundWrite || receiptCard != null }
            }
            if (card == null && !condition?.labels.isNullOrEmpty()) expanded = true
            val wait = if (condition != null && result.ok) {
                await(condition, requireNotNull(prior), page, card, id.takeIf { op == "click" })
                    ?: return@withLock UNCERTAIN
            } else null
            val current = if (wait != null) wait.view ?: return@withLock (UNCERTAIN + " condition=timeout")
                else view(capture(prior = prior) ?: return@withLock UNCERTAIN, prior)
            val after = current.page
            if (after.snapshotId == page.snapshotId) return@withLock UNCERTAIN
            // A newer snapshot number alone does not prove a click took effect.
            if (boundWrite && wait == null) validateReceipt(prior, current)
            val localChange = group.isEmpty() || after.activity != page.activity ||
                ((if (boundWrite) current.resultGroup(requireNotNull(id)) else current.groupIds(requireNotNull(id))) == group &&
                    page.elements.any { it.id in group && !current.hasExactControl(it) })
            val observedEffect = (localChange || card != null && wait?.state == "matched") &&
                (!boundWrite || receiptCard != null) &&
                (wait == null || wait.state == "matched")
            if (clickKey != null && result.ok && observedEffect &&
                (after.activity != page.activity || after.elements != page.elements ||
                    after.focusedInput != page.focusedInput || after.ocrSummary != page.ocrSummary))
                uncertainClicks.remove(clickKey)
            if (op == "click" && !observedEffect) change = null
            val status = when {
                !result.ok && result.method in refused -> "status=blocked 未执行，请核对目标和权限。"
                !result.ok -> "status=uncertain 操作结果未确认，请勿重放。"
                op == "wait" -> "status=observed 已等待。"
                op == "type" && !verifiedInput(page, after, text) ->
                    "status=uncertain 输入结果未核验，请勿重复输入。"
                op == "type" -> "status=dispatched 已核对输入，未提交。"
                else -> "status=dispatched op=$op 请根据新画面核验结果。"
            }
            eligible = status.startsWith("status=observed") || status.startsWith("status=dispatched")
            if (move != null && status.startsWith("status=dispatched") && wait?.state != "timeout")
                uncertainMoves.remove(move)
            val summary = wait?.let { " condition=" + it.state + " matches=" + it.ids.size }.orEmpty()
            status + summary + describe(current, prior, diff, wait?.ids.orEmpty(), condition?.text.orEmpty(),
                anyText = condition?.anyText.orEmpty(),
                basis = old.takeIf { eligible && (condition == null || card != null && wait?.state == "matched") })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (attempted) UNCERTAIN else LOST
        } finally {
            if (!eligible) change = null
            if (change == null) receiptCard = null
        }
    }

    private companion object {
        const val LOST = "status=blocked 画面受保护或控制权、应用、屏幕已变化，请重新核对。"
        const val UNCERTAIN = "status=uncertain 未取得操作后的有效画面，请勿重放。"
        val reads = setOf("observe", "find", "wait_for", "wait")
        val canWait = setOf("wait_for", "click", "type", "scroll", "back")
        val operations = reads + canWait + SCAN_QQ
        val numbered = setOf("click", "type", "scroll", "wait_for")
        val textOps = setOf("type", "find", "wait_for")
        val vertical = setOf("up", "down")
        val directions = vertical + setOf("left", "right")
        val refused = setOf("qq_scope", "stale_handle_blocked", "target_occluded", "window_changed", "slot_vd_unavailable")
        val invisible = Regex("""[\p{Cc}\p{Cf}]""")
        val privateScreen = Regex("""login|password|passcode|keyguard|captcha|credential|authenticator""", RegexOption.IGNORE_CASE)
        val secret = ScreenCondition.secret
        val external = Regex("""转发|邀请|分享|授权|同意|允许|清空|注销|订阅|充值|安装|卸载|拨号|呼叫|上传|确认|确定|发表|发出|开通|续费|送信|發送|發佈|轉發|刪除|share|invite|authorize|allow|install|subscribe|send|publish|transfer|payment|checkout|submit|delete""", RegexOption.IGNORE_CASE)
        val personal = ScreenCondition.personal
        val qqProgress by lazy {
            Regex("""(?:\d{1,4}\s*[/／]\s*\d{1,4}(?:次|秒|天|分钟|项)?|(?:今日|每日|全部|更多|基础|成长|加速|等级)?任务[（( ]?\d{1,4}[/／]\d{1,4}[)）]?|已领(?:取|奖)|待领(?:取|奖)|可领(?:取|奖)|(?:进行|同步|审核|到账)中|(?:明日|稍后|待|未)到账|查看全部(?:任务)?|更多任务|展开(?:全部)?|(?:已到|已经到)底(?:部|了)?|没有更多(?:任务)?了?|点亮|去(?:阅读|访问|听歌|运动|观看|领取|领奖|点亮)|今日加速|剩余\d{1,4}秒|还需\d{1,4}(?:秒|分钟)|\+?\d+(?:\.\d+)?(?:天|活跃天数))""")
        }
        val qqControl = Regex("""(?:(?:我的|个人|個人|QQ|我的QQ)?[头頭]像|(?:我的|个人|個人)[资資]料卡?|個人(?:主頁|中心)|查看(?:我的)?(?:个人资料|個人資料|QQ等[级級]|等[级級])|(?:我的|当前|當前|个人|個人)?QQ等[级級](?:加速|加速中心|详情|詳情|中心|任务|任務)?|關閉|去瀏覽|去簽到|已簽到|已到帳|待到帳|我的?|个人(?:资料|头像|中心|主页)|头像|我的(?:头像|资料|主页)|返回|关闭|去完成|去看看|去体验|去参与|查看(?:详情|任务|进度)|立即完成|(?:LV\.?)?\d{1,3}级?|(?:我的|每日|今日|全部|当前|當前|个人|個人|立即|累計|累计|剩余|任务|加速|免费|去|已|未|可|待|QQ)?(?:等级|级别|活跃|签到|打卡|浏览|在线|任务|加速|领奖|领取|阅读|观看|还差|还需|听歌|走路|运动|访问|奖励|升级|LV\.?|等級|領取|領獎|獎勵|活躍|瀏覽|在線|閱讀|觀看|升級|頭像|簽到|任務)[\p{L}\d .:：/／+()（）-]{0,20}|已完成|未完成|已到账|待到账|已打卡|已签到|去做任务|去参与|全部完成)""", RegexOption.IGNORE_CASE)
    }
}
