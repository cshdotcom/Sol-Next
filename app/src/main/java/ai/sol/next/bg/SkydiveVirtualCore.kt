/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolA11yImeInjector
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Skydive Codex Go Virtual-Screen Execution Core ported into Sol Next (`codex-go-opt`).
 *
 * Delivers the full Skydive architecture directly over `SolVirtualDisplay` + `SolBgShellService`:
 * 1. Guarded precision input, exact accessibility leaf, then display-targeted shell.
 * 2. Ripple-immune 8x8 luminance grid adaptive settle (`fastest` default: 30ms / 70ms / 550ms).
 * 3. Action + Settled Post-Screen Fusion (`withPostScreen`) returning compact `[id]` UI tree in ONE turn.
 * 4. Automatic Set-of-Mark (`[id]` numbered overlay JPEG) visual rescue on sparse/WebView screens or `NOTHING CHANGED`.
 * 5. Single-turn `do_steps` batch execution (up to 12 actions) + safe-padded interior scrolling + live `SkydiveVirtualHud`.
 */
class SkydiveVirtualCore(
    private val app: SolNextApp,
) {
    data class ToolResult(
        val ok: Boolean,
        val text: String,
        val imageBase64Jpeg: String? = null,
        // Local provenance only. Never infer a display from screen text.
        val sourceSlot: String? = null,
        val sourceDisplay: Int? = null,
        val sourceEpoch: Long? = null,
        val sourcePackage: String? = null,
        // A tap may start delayed work without producing an immediate visual change.
        // Only a previously authorized observer can resume. Keep the tap unverified.
        val delayedTap: Boolean = false,
        internal val postScreen: String? = null,
        // Set only by the native verifier. Never derive a receipt from tool/assistant prose.
        internal val matchReceipt: Pair<Boolean, String>? = null,
        internal val choiceReceipt: Pair<Boolean, String>? = null,
    ) {
        // Recovery headers identify the rejected operation and old window. Do not
        // truncate them or repeat the tree in the batch log.
        internal fun batchHeadline(): String {
            val line = text.lineSequence().firstOrNull().orEmpty()
            return if (!ok && postScreen != null && line.startsWith("STALE_SCREEN:")) line else line.take(160)
        }

        internal fun canFollowScreen(resuming: Boolean): Boolean =
            sourceSlot != null && sourceDisplay != null && sourceEpoch != null && !sourcePackage.isNullOrBlank() &&
                (ok || (resuming && delayedTap))
    }

    internal data class UiItem(
        val id: Int,
        val role: String,
        val label: String,
        val hint: String,
        val resId: String,
        val className: String,
        val leftPx: Int,
        val topPx: Int,
        val rightPx: Int,
        val bottomPx: Int,
        val nx: Int,
        val ny: Int,
        val nl: Int,
        val nt: Int,
        val nr: Int,
        val nb: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val isPassword: Boolean,
        val isWebView: Boolean,
        val enabled: Boolean = true,
        val visual: SkydiveVisualEvidence? = null,
        val shellContainer: Int = 0,
        val selected: Boolean = false,
    )

    internal data class TextTap(val item: UiItem, val observation: NocaObservationLedger.Observation) {
        fun matches(screen: ScreenRead, latestId: String?, window: String, now: Long): Boolean =
            latestId == observation.stateId && observation.displayId > 0 && screen.displayId == observation.displayId &&
                observation.pkg.isNotBlank() && screen.pkg == observation.pkg && window == observation.windowSig &&
                screen.width == observation.width && screen.height == observation.height &&
                screen.structureSig == observation.structureSig &&
                now - observation.capturedAtMs in 0L..ai.sol.next.os.GroundedClickSafety.SNAPSHOT_FRESH_WINDOW_MS &&
                exactTextTap(screen.items, item.label)?.copy(id = item.id) == item
    }

    /** A later action may use the native controls observed at this checkpoint only.
     * Animation, a title left over from the prior tab or an OCR caption is not a receipt. */
    internal class BatchTap(val pin: TextTap, val before: ScreenRead) {
        private val target = pin.item
        private val tab = SkydiveFeedback.conflictingTab(before.items, target)

        fun sameSurface(after: ScreenRead, window: String): Boolean =
            after.displayId == before.displayId && before.pkg.isNotBlank() && before.pkg == after.pkg &&
                window == pin.observation.windowSig && before.width == after.width && before.height == after.height

        fun transitioned(after: ScreenRead): Boolean {
            if (after.hasWebView || after.hasCanvasSurface || after.items.isEmpty()) return false
            if (!tab) return before.items != after.items && !SkydiveFeedback.conflictingTab(after.items, target)
            val title = after.items.singleOrNull { it.ny < 100 && !it.clickable && it.role == "txt" &&
                !it.editable && !it.isPassword && it.label == target.label }
            val selected = after.items.singleOrNull { it.role != "ocr" && it.label == target.label &&
                kotlin.math.abs(it.ny - target.ny) < 45 && kotlin.math.abs(it.nx - target.nx) < 45 }
            return title != null && selected != null && !selected.clickable && !selected.editable &&
                !selected.isPassword && SkydiveFeedback.controlsChanged(before.items, after.items)
        }
    }

    internal data class ScreenRead(
        val displayId: Int,
        val pkg: String,
        val width: Int,
        val height: Int,
        val items: List<UiItem>,
        val hasWebView: Boolean,
        val hasCanvasSurface: Boolean = false,
        val sparse: Boolean,
        val formattedTree: String,
        val stateId: String = "",
        val structureSig: String = "",
        val shellWindowId: Int? = null,
        val translatedRoot: Boolean = false,
    )

    internal data class AccessibilityClickCandidate(
        val bounds: SolTapSnap.Box,
        val className: String,
        val clickable: Boolean,
        val longClickable: Boolean,
        val checkable: Boolean,
        val enabled: Boolean,
        val visible: Boolean,
    )

    private val commands = MobileScreenLanes()
    private val readDelta = SkydiveReadDelta()
    private val screenGuard = SkydiveScreenGuard()
    private data class SequenceOffer(
        val ticket: Long, val args: JsonObject, val goal: String, val turn: String, val continuation: Boolean = false,
    )
    // Guard each feed with its conversation lane. Synchronize the weak index separately.
    private val offers = java.util.Collections.synchronizedMap(java.util.WeakHashMap<VirtualScreenFeed, SequenceOffer>())
    // Read tickets expire independently of a user's one-shot order.
    // The bridge owns the runtime token in (runtime, thread, model). A model change,
    // replacement display or observation must not reissue a consumed order.
    internal class SingleOrderGuard {
        private val used = java.util.WeakHashMap<Any, MutableSet<Pair<String?, String>>>()

        private fun runtime(owner: Any): Any = (owner as? Triple<*, *, *>)?.first ?: owner
        private fun thread(owner: Any): String? = (owner as? Triple<*, *, *>)?.second as? String

        @Synchronized fun claim(owner: Any, turn: String?): Boolean {
            if (turn.isNullOrBlank()) return false
            return used.getOrPut(runtime(owner)) { hashSetOf() }.add(thread(owner) to turn)
        }

        @Synchronized fun blocked(owner: Any, turn: String?, op: String): Boolean {
            if (turn.isNullOrBlank() || op in readOnly) return false
            return used[runtime(owner)]?.contains(thread(owner) to turn) == true
        }

        // A new batch must explicitly name the new receipt. Supplying identical
        // target labels alone cannot distinguish a retry from a continuation.
        @Synchronized fun sequenceAllowed(owner: Any, turn: String?, continuation: Boolean, expected: String?, requested: String): Boolean {
            val used = blocked(owner, turn, "run_sequence")
            return if (continuation) used && requested.isNotBlank() && requested == expected else !used
        }

        private val readOnly = setOf("list_apps", "read_screen", "screenshot", "zoom", "find", "wait_for", "annotate_screen")
    }
    private val singleOrders = SingleOrderGuard()
    private fun repeatedOrder() = ToolResult(false, "本轮单次任务已受理，禁止重复操作。请核对已有回执，不要重新调用工具。")
    private val canvasIds = SkydiveCanvasIds()
    private val invalidElements = SkydiveInvalidElementGuard()
    private val tapProgress = SkydiveTapProgress()
    private val lastItemsByDisplay = ConcurrentHashMap<Int, List<UiItem>>()
    private val lastSignaturesByDisplay = ConcurrentHashMap<Int, Set<String>>()
    /** NOCA observation ledger: monotonic state IDs, bounded observation metadata, zoom mappings, and 1 retained bitmap per display. */
    private val stateSeq = AtomicLong(0L)
    private val zoomSeq = AtomicLong(0L)
    private val lastObsByDisplay = ConcurrentHashMap<Int, NocaObservationLedger.Observation>()
    private val obsByStateId = ConcurrentHashMap<String, NocaObservationLedger.Observation>()
    private val zoomsById = ConcurrentHashMap<String, NocaVisualGrounder.ZoomMapping>()
    @Volatile private var cachedAppIndex: List<Pair<String, String>> = emptyList()
    @Volatile private var cachedAppIndexAtMs: Long = 0L

    /** Pre-warms the launchable app label->package index on IO so first open_app takes <1ms. */
    fun prewarmAppIndex() {
        runCatching { loadLaunchableAppIndex(force = false) }
    }

    /**
     * Zero-Wi-Fi self-healing before failing a Skydive virtual-screen action:
     * 1. Fast-path if the helper Binder is already connected and alive.
     * 2. Local abstract-socket wakeup (`tryWakeHelperAndAwait`) to re-attach a surviving `uid=2000`
     *    helper daemon in <30ms with zero Wi-Fi (fails fast in <5ms if no daemon is listening).
     * 3. Short bounded silent reconnect via `wirelessAdb` (if paired; includes loopback/Shizuku/TLS)
     *    or `shizukuBridge` (if already authorized and running).
     */
    private suspend fun ensureHelperConnectedForSkydive(): Boolean =
        ensureHelperConnected(
            isConnected = { app.bgHelper.connected.value },
            ping = { app.bgHelper.ping() },
            tryWake = { app.bgHelper.tryWakeHelperAndAwait(timeoutMs = 2_000L) },
            isWirelessPaired = { app.wirelessAdb.state.value.paired },
            reconnectWireless = {
                withTimeoutOrNull(4_000L) {
                    app.wirelessAdb.connectAndLaunchHelper(silent = true)
                }
            },
            isShizukuReady = { app.shizukuBridge.isReadyToLaunch() },
            launchShizuku = {
                withTimeoutOrNull(4_000L) {
                    app.shizukuBridge.launchHelperViaShizuku(silent = true)
                }
            },
        )

    /**
     * Ultra-fast single-goal entry point for Codex CLI (`sol_vscreen_exec` turbo fast-path).
     * Never blocks on stale `MobileRunJournal` entries, reuses the pre-warmed virtual display
     * in <1ms, launches the target app (or reuses it immediately if already foreground), and
     * returns the fresh Skydive `[id]` UI tree (+ Set-of-Mark JPEG on sparse/game/WebView screens).
     */
    internal suspend fun startGoalFast(
        goal: String,
        screen: String = "",
        allowImage: Boolean = true,
        feedOwner: Any = Any(),
        userOrder: String? = null,
        orderTurn: String? = null,
        screenOwner: MobileScreenOwner? = null,
        confirmSensitive: (suspend (title: String, detail: String) -> Boolean)? = null,
    ): ToolResult = withContext(Dispatchers.IO) {
        commands.withLock(screenOwner) {
            val dispatch = currentCoroutineContext()
            dispatch.ensureActive()
            if (singleOrders.blocked(feedOwner, orderTurn, "open_app")) return@withLock repeatedOrder()
            if (!ensureHelperConnectedForSkydive()) {
                return@withLock ToolResult(
                    ok = false,
                    text = "虚拟屏助手未连接。请先打开「权限与设备 → 独立虚拟屏」完成无线调试连接后再操作手机应用（虚拟屏离线期间可改用内置 WebView 浏览器 sol_os_action(op='open_url') 或 sol_web_search / sol_web_fetch）。",
                )
            }
            val bound = app.vscreenPool.ensureSkydiveSlot(screen, screenOwner)
                ?: return@withLock ToolResult(false, "无法获取或创建独立虚拟屏，请检查无线调试助手连接状态。")
            val (slotId, vd) = bound
            if (app.vscreenPool.isSlotHumanTakeover(slotId)) {
                return@withLock ToolResult(false, "用户已接管虚拟屏 #${vd.displayId}，已暂停自动操作，请等待用户交回。")
            }
            if (vd.isSecureProtected) {
                return@withLock ToolResult(false, "虚拟屏 #${vd.displayId} 当前显示受安全保护窗口（如验证码/支付页），请提醒用户在主屏自行处理。")
            }
            val (feed, ticket) = app.vscreenPool.openChatFeed(slotId, vd, screenOwner, feedOwner, operation = true)
                ?: return@withLock expiredScreen()
            try {
                app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                // An explicit launch must not inherit any handles or image from the
                // previous foreground application when the name could not be resolved.
                val choice = SkydiveChoice.parse(userOrder)
                val selection = SkydiveListSelection.parse(userOrder)
                val navigation = SkydiveReadNavigation.parse(userOrder)
                val offline = OfflineBoardRequest.parse(userOrder)
                val requested = selection?.app ?: choice?.app ?: launchSubject(goal)
                val resolved = if (navigation != null) {
                    val installed = loadLaunchableAppIndex(force = true)
                    navigation.installedTarget(installed)
                        ?: return@withLock ToolResult(false, "无法唯一确认指定应用，已停止，未点击。")
                } else if (selection != null) {
                    val target = loadLaunchableAppIndex(force = true).filter { selection.isSupportedPackage(it.first) }
                        .distinctBy { it.first }.singleOrNull()
                    target ?: return@withLock ToolResult(false, "无法唯一确认文件管理器，未操作。")
                } else if (offline != null) {
                    offline.installedTarget(loadLaunchableAppIndex(force = true))
                        ?: return@withLock ToolResult(false,
                            "APP_UNVERIFIED: 无法唯一匹配已安装应用的完整名称，未启动对局。")
                } else if (requested != null) {
                    installedLaunch(requested, loadLaunchableAppIndex(force = false))
                        ?: installedLaunch(requested, loadLaunchableAppIndex(force = true))
                        ?: return@withLock ToolResult(false,
                            "APP_UNVERIFIED: 未能唯一确认要打开的应用，未提供旧屏幕。请用 list_apps 核对完整应用名和包名，再用 open_app。请勿操作原应用。")
                } else extractTargetAppFromGoal(goal)?.let { resolveAppPackage(it) }
                if (resolved != null) {
                    // Resolve the explicit target first, then consume before the first possible
                    // side effect. A lost launch acknowledgment or cancellation must not rearm it.
                    if (choice != null && choice.app != resolved.first && choice.app != resolved.second)
                        return@withLock ToolResult(false, "App name did not match the user's selection. No input sent.")
                    if ((navigation != null || selection != null || offline != null || choice != null) && !singleOrders.claim(feedOwner, orderTurn))
                        return@withLock repeatedOrder()
                    // The next verified read supplies the final image. Keep the launch
                    // geometry proof, but don't encode a discarded intermediate JPEG.
                    val openRes = executeOpenApp(slotId, vd, resolved.first, resolved.second, attachPostScreen = true,
                        allowImage = allowImage && navigation == null && selection == null,
                        foregroundOnly = navigation?.launchOnly == true) {
                        dispatch.isActive && app.vscreenPool.ownsSkydiveDisplay(slotId, vd) &&
                            feed.valid(ticket, SystemClock.uptimeMillis())
                    }
                    if (!openRes.ok) return@withLock liveReply(slotId, vd, feed, ticket, openRes)
                    offers.remove(feed)
                    if (offline!=null && !orderTurn.isNullOrBlank() && resolved.second==offline.appName &&
                        feed.valid(ticket,SystemClock.uptimeMillis())) {
                        val session=OfflineBoardSession(offline,resolved.first,orderTurn,ticket)
                        val outcome=try {
                            followOfflineGoal(slotId,vd,feed,session,allowImage,confirmSensitive)
                        } finally {
                            session.consumed=true
                        }
                        val final=(if(outcome.ok) "任务已完成。" else "任务未完成，已暂停。")+outcome.text+
                            "\n本轮已结束。只向用户报告实际结果，切勿再调用工具。FINAL RESULT. Reply directly to the user."
                        session.receipt=final
                        return@withLock liveReply(slotId,vd,feed,ticket,outcome.copy(text=final))
                            .copy(matchReceipt=outcome.ok to outcome.text)
                    }
                    val boundObs = lastObsByDisplay[vd.displayId]
                    if (navigation != null) {
                        val result = if (navigation.launchOnly) openRes else
                            navigateReadOnly(slotId, vd, feed, ticket, resolved.first, navigation,
                            allowImage && navigation.receipt == null)
                        val reply = liveReply(slotId, vd, feed, ticket, result)
                        if (navigation.receipt != null && reply.ok)
                            return@withLock reply.copy(text = navigation.receipt, choiceReceipt = true to navigation.receipt)
                        return@withLock reply
                    }
                    if (selection != null) {
                        val job = SkydiveSelectionRunner(this@SkydiveVirtualCore, app, slotId, vd, feed, ticket, resolved.first)
                        val selected = job.execute(selection)
                        return@withLock selected.copy(choiceReceipt = selected.ok to selected.text)
                    }
                    if (choice != null) {
                        val fresh = readScreenTree(vd, recordState = false, refreshNodes = true)
                        if (boundObs == null || fresh.translatedRoot || fresh.pkg != resolved.first ||
                            fresh.pkg != boundObs.pkg || fresh.width != boundObs.width || fresh.height != boundObs.height ||
                            quickWindowSig(vd.displayId) != boundObs.windowSig ||
                            !LaunchGeometry.sameControls(lastItemsByDisplay[vd.displayId].orEmpty(), fresh.items))
                            return@withLock movingLaunch
                        val args = SkydiveSequenceHint.arguments(requireNotNull(userOrder),
                            fresh.copy(stateId = boundObs.stateId), slotId, choice = choice)
                            ?: return@withLock ToolResult(false, "No inputs sent. Cannot verify the requested field, options and progress.")
                        val executed = executeCountedSequence(slotId, vd, args, feed, ticket, feedOwner, orderTurn, choice)
                        val reply = liveReply(slotId, vd, feed, ticket, executed)
                        return@withLock reply.copy(choiceReceipt = executed.ok to executed.text)
                    }
                    if (boundObs != null && (userOrder ?: goal).any(Char::isDigit) &&
                        lastItemsByDisplay[vd.displayId].orEmpty().any { it.role == "btn" }) {
                        val latest = readScreenTree(vd, recordState = false, refreshNodes = true)
                        if (latest.translatedRoot || latest.pkg != boundObs.pkg || latest.structureSig != boundObs.structureSig ||
                            latest.width != boundObs.width || latest.height != boundObs.height ||
                            quickWindowSig(vd.displayId) != boundObs.windowSig ||
                            !LaunchGeometry.sameControls(lastItemsByDisplay[vd.displayId].orEmpty(), latest.items)) {
                            return@withLock movingLaunch
                        } else {
                            val pinned = latest.copy(stateId = boundObs.stateId)
                            val order = userOrder ?: goal
                            val suggestion = SkydiveSequenceHint.arguments(order, pinned, slotId)
                            if (suggestion != null && feed.valid(ticket, SystemClock.uptimeMillis())) {
                                val bound = userOrder != null && !orderTurn.isNullOrBlank()
                                if (bound) offers[feed] = SequenceOffer(ticket, suggestion, requireNotNull(userOrder), requireNotNull(orderTurn))
                                return@withLock liveReply(slotId, vd, feed, ticket, openRes.copy(
                                    text = sequenceAdvice(suggestion, bound) + "\n" + openRes.text))
                            }
                        }
                    }
                    val nextHint = "Goal=\"${goal.take(120)}\" | Next: continue directly with sol_vscreen_skydive (tap / double_tap / type_text / scroll / swipe / path_drag / pinch / do_steps / run_sequence) on screen=$slotId."
                    return@withLock liveReply(slotId, vd, feed, ticket, openRes.copy(text = "$nextHint\n${openRes.text}"))
                }
                vd.boostPreview(2_400L)
                vd.requestImmediateFrameAndAwait(120L)
                val read = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val img = if (allowImage) {
                    captureSetOfMarkJpeg(vd, read.items, drawBoxes = true)
                } else null
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "Skydive 已就绪 (${read.items.size} 元素)", read.pkg.takeIf { it.isNotBlank() }, "idle")
                liveReply(slotId, vd, feed, ticket, ToolResult(
                    ok = read.items.isNotEmpty() || img != null,
                    text = "Goal=\"${goal.take(120)}\" | screen=$slotId (#${vd.displayId}) pkg=${read.pkg} items=${read.items.size}\nNext: continue directly with sol_vscreen_skydive (open_app / tap / double_tap / type_text / scroll / swipe / path_drag / pinch / do_steps / run_sequence).\n${read.formattedTree}",
                    imageBase64Jpeg = img,
                ))
            } finally {
                feed.finish(ticket, SystemClock.uptimeMillis())
            }
        }
    }

    private fun expiredScreen() = ToolResult(false,
        "STALE_SCREEN: 虚拟屏已切换、被接管或不可读取。未共享画面，请先核对已执行的操作，勿重复提交。")

    private fun liveReply(
        slotId: String, vd: SolVirtualDisplay, feed: VirtualScreenFeed, ticket: Long, result: ToolResult,
    ): ToolResult {
        if (app.vscreenPool.chatFeed(slotId, vd) !== feed) return expiredScreen()
        // A producer tick between sampling and reporting must not turn a completed
        // action into a stale reply. chatFrame reads local metadata only, never the pool.
        val reply = synchronized(feed) {
            val now = SystemClock.uptimeMillis()
            if (!feed.valid(ticket, now)) return expiredScreen()
            val frame = vd.chatFrame()
            val image = result.imageBase64Jpeg?.takeIf { frame.atMs > 0L }
            feed.sample(now, frame.epoch, frame.grid)
            val report = feed.report(ticket, now, frame.epoch, frame.atMs, image != null) ?: return expiredScreen()
            result.copy(text = result.text + "\n" + report, imageBase64Jpeg = image)
        }
        if (app.vscreenPool.chatFeed(slotId, vd) !== feed || !feed.valid(ticket, SystemClock.uptimeMillis())) return expiredScreen()
        val target = app.vscreenPool.snapshot.value.slots.singleOrNull {
            it.id == slotId && it.displayId == vd.displayId && it.previewEpoch > 0 && it.appPkg.isNotBlank()
        } ?: return reply
        return reply.copy(sourceSlot = slotId, sourceDisplay = vd.displayId,
            sourceEpoch = target.previewEpoch, sourcePackage = target.appPkg)
    }

    internal suspend fun execute(
        args: JsonObject,
        allowImage: Boolean = true,
        feedOwner: Any = Any(),
        orderTurn: String? = null,
        screenOwner: MobileScreenOwner? = null,
        confirmSensitive: (suspend (title: String, detail: String) -> Boolean)? = null,
    ): ToolResult = withContext(Dispatchers.IO) {
        // Read-only change subscriptions must not hold the input mutex while
        // another screen or the user is working. Revalidate before delivering.
        val watchMs = (args.intOrNull("watch_ms") ?: 0).coerceIn(0, 5000)
        if (args.str("op") == "read_screen" && watchMs > 0) {
            val (id, vd) = app.vscreenPool.observationSlot(args.str("screen"), screenOwner)
                ?: return@withContext expiredScreen()
            val (feed, ticket) = app.vscreenPool.openChatFeed(id, vd, screenOwner, feedOwner)
                ?: return@withContext expiredScreen()
            val initial = vd.captureLumaBaseline().second
            vd.boostPreview(watchMs + 350L)
            withTimeoutOrNull(watchMs.toLong()) {
                vd.frameSequence.first {
                    !app.vscreenPool.ownsSkydiveDisplay(id, vd) ||
                        SkydiveFrameGrid.gridDiff(initial, vd.captureLumaBaseline().second) >= SkydiveFrameGrid.MIN_CHANGED_CELLS
                }
            }
            return@withContext commands.withLock(screenOwner) {
                if (app.vscreenPool.chatFeed(id, vd) !== feed || !feed.valid(ticket, SystemClock.uptimeMillis())) return@withLock expiredScreen()
                val result = executeSingleOp(id, vd, "read_screen", args, allowImage, confirmSensitive, true, feed, ticket)
                liveReply(id, vd, feed, ticket, result)
            }
        }
        commands.withLock(screenOwner) {
            currentCoroutineContext().ensureActive()
            executeLocked(args, allowImage, feedOwner, orderTurn, screenOwner, confirmSensitive)
        }
    }

    private suspend fun executeLocked(
        args: JsonObject,
        allowImage: Boolean,
        feedOwner: Any,
        orderTurn: String?,
        screenOwner: MobileScreenOwner?,
        confirmSensitive: (suspend (title: String, detail: String) -> Boolean)?,
    ): ToolResult {
        val op = args.str("op").lowercase(Locale.ROOT)
        if (op.isEmpty()) {
            return ToolResult(false, "Missing required parameter: op")
        }
        // run_sequence checks its exact continuation offer under this same lock.
        if (op != "run_sequence" && singleOrders.blocked(feedOwner, orderTurn, op)) return repeatedOrder()
        if (op == "list_apps") {
            val query = args.str("query").ifEmpty { args.str("app") }.ifEmpty { args.str("text") }
            return listInstalledAppsResult(query)
        }
        if (!ensureHelperConnectedForSkydive()) {
            return ToolResult(
                ok = false,
                text = "虚拟屏助手未连接。请先打开「后台虚拟屏 / 权限与连接」完成无线调试连接后再操作手机应用（虚拟屏离线期间可改用内置 WebView 浏览器 sol_os_action(op='open_url') 或 sol_web_search / sol_web_fetch）。",
            )
        }
        val screenParam = args.str("screen")
        val bound = if (op in setOf("open_app", "open_url") || op == "do_steps" &&
            ((args["steps"] as? JsonArray)?.firstOrNull() as? JsonObject)?.str("op") in setOf("open_app", "open_url")) {
            app.vscreenPool.ensureSkydiveSlot(screenParam, screenOwner)
        } else app.vscreenPool.observationSlot(screenParam, screenOwner)
        if (bound == null) return ToolResult(false,
            "没有可确认的目标虚拟屏。请核对原屏幕编号或让用户选择当前要看的虚拟屏。未切换到其他屏幕。")
        val (slotId, vd) = bound
        if (app.vscreenPool.isSlotHumanTakeover(slotId)) {
            return ToolResult(false, "用户已接管虚拟屏 #${vd.displayId}，已暂停自动操作，请等待用户交回。")
        }
        if (vd.isSecureProtected) {
            return ToolResult(false, "虚拟屏 #${vd.displayId} 当前显示受安全保护窗口（如验证码/支付页），请提醒用户在主屏自行处理。")
        }
        val operation = op == "run_sequence" || op == "moba_training" || op == "do_steps" || op == "collect" || op == "open_app" || op == "open_url" ||
            op in SkydiveScreenGuard.guardedOps
        val (feed, ticket) = app.vscreenPool.openChatFeed(slotId, vd, screenOwner, feedOwner, operation)
            ?: return expiredScreen()
        try {
            val images = allowImage && args.boolOrNull("include_image") != false
            if (operation && op != "run_sequence") offers.remove(feed)
            val result = if (op == "run_sequence") {
                executeCountedSequence(slotId, vd, args, feed, ticket, feedOwner, orderTurn)
            } else if (op == "do_steps") {
                executeBatchSteps(slotId, vd, args, images, confirmSensitive, feed, ticket)
            } else executeSingleOp(slotId, vd, op, args, images, confirmSensitive, true, feed, ticket, standalone = true)
            return liveReply(slotId, vd, feed, ticket, result)
        } finally {
            if (operation) feed.finish(ticket, SystemClock.uptimeMillis())
        }
    }

    /** The turn was consumed before launch. Re-check the native target under the
     * input lock and never resend, even after a lost Binder reply. */
    private suspend fun navigateReadOnly(
        slotId: String, vd: SolVirtualDisplay, feed: VirtualScreenFeed, ticket: Long,
        pkg: String, navigation: SkydiveReadNavigation, allowImage: Boolean,
    ): ToolResult {
        val dispatch = currentCoroutineContext()
        val display = vd.displayId
        val obs = lastObsByDisplay[display] ?: return expiredScreen()
        val w = obs.width
        val h = obs.height
        fun current() = dispatch.isActive && display > 0 && vd.displayId == display &&
            vd.aliveCached && !vd.isSecureProtected && feed.valid(ticket, SystemClock.uptimeMillis()) &&
            app.vscreenPool.ownsSkydiveDisplay(slotId, vd) && !app.vscreenPool.isSlotHumanTakeover(slotId) &&
            vd.inputWidth == w && vd.inputHeight == h && vd.topPackage().trim() == pkg &&
            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE
        fun read(record: Boolean = false) = readScreenTree(vd, recordState = record,
            refreshNodes = true, sequenceRead = true, needStructure = true)
        fun ScreenRead.owned(window: String) = displayId == display && width == w && height == h &&
            this.pkg == pkg && (window.isNotEmpty() || shellWindowId != null) &&
            window == quickWindowSig(display) && current()
        fun safe(page: ScreenRead, target: UiItem) =
            SolSensitiveGuard.evaluateAction(toolName = "ui_click", actionText = target.label,
                currentPackage = pkg, screenText = page.items.joinToString(" ") { it.label }.take(2048),
                policy = app.settings.currentSensitivePolicy()) == null
        val unverified = ToolResult(false, "无法唯一核实指定的只读页面，已停止。不要重复点击或改用其他工具。")
        if (obs.pkg != pkg || !current()) return expiredScreen()
        val first = read()
        if (!first.owned(obs.windowSig) || first.structureSig != obs.structureSig) return unverified
        val alreadyThere = navigation.arrived(first)
        var priorFrame = -1L
        if (!alreadyThere) {
            val target = navigation.target(first) ?: return unverified
            if (!safe(first, target) || !vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE) ||
                !feed.nextStep(ticket, SystemClock.uptimeMillis())) return unverified
            checkFreshnessAbort(vd, "tap", pkg, obs.stateId, obs, true, false, ::current, first)?.let { return unverified }
            val result = vd.withSkydiveInputFocus {
                val live = read()
                fun valid() = current() && quickWindowSig(display) == obs.windowSig
                if (!live.owned(obs.windowSig) || live.shellWindowId != first.shellWindowId ||
                    !LaunchGeometry.sameGeometry(first, live) || navigation.target(live) != target ||
                    !safe(live, target) || !lastObsByDisplay.remove(display, obs)) CliSingleInput.BLOCKED
                else {
                    vd.observationFrames.clear()
                    screenGuard.invalidate(display)
                    priorFrame = vd.frameEpoch
                    val box = SolTapSnap.Box(target.leftPx, target.topPx, target.rightPx, target.bottomPx)
                    vd.cliTapInside(target.nx, target.ny, true, w, h, box, ::valid)
                }
            }
            if (result != CliSingleInput.ACCEPTED) return unverified
        }
        // A same-package activity may replace the launch window. Only accept
        // two matching observations of the new title, controls and window.
        val deadline = SystemClock.uptimeMillis() + 1_500L
        while (current()) {
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            val seen = vd.frameSequence.value
            val window = quickWindowSig(display)
            val page = read()
            if (page.owned(window) && vd.frameEpoch > priorFrame && navigation.arrived(page) &&
                (alreadyThere || page.structureSig != first.structureSig)) {
                awaitControlFrame(vd, minOf(remaining, 48L), seen)
                if (!current()) return expiredScreen()
                val final = read(record = true)
                if (!final.owned(window) || final.shellWindowId != page.shellWindowId ||
                    !LaunchGeometry.sameGeometry(page, final) || !navigation.arrived(final)) continue
                val image = if (allowImage) captureSetOfMarkJpeg(vd, final.items, drawBoxes = false, stateId = final.stateId) else null
                if (!final.owned(window)) return expiredScreen()
                return ToolResult(true, "已核实页面，请直接按画面回复，不再操作。\n" + final.formattedTree, image)
            }
            awaitControlFrame(vd, remaining, seen)
        }
        return unverified
    }

    /** Resolve one uniquely visible unmet intention at a time using the same
     * guarded input path as an individual CLI action. No menu paths or coordinates
     * are recorded. Delayed transitions only permit further observations. */
    private suspend fun followOfflineGoal(
        slotId: String, vd: SolVirtualDisplay, feed: VirtualScreenFeed, session: OfflineBoardSession,
        images: Boolean, confirm: (suspend (title: String, detail: String) -> Boolean)?,
    ): ToolResult {
        val dispatch = currentCoroutineContext()
        val display = vd.displayId
        val ticket = session.ticket
        val started = SystemClock.uptimeMillis()
        val sent = linkedSetOf<String>()
        fun current() = dispatch.isActive && display > 0 && display == vd.displayId &&
            app.vscreenPool.ownsSkydiveDisplay(slotId, vd) && !app.vscreenPool.isSlotHumanTakeover(slotId) &&
            vd.aliveCached && !vd.isSecureProtected && vd.topPackage().trim() == session.pkg &&
            feed.valid(ticket,SystemClock.uptimeMillis())
        fun receipt() = if(sent.isEmpty()) "" else "已投递选项 "+sent.joinToString("、")+"。"
        fun stop(reason:String) = ToolResult(false,"未完成对局。"+receipt()+reason)
        var waitSince = started
        val firstControl = CanvasNavigationGate()
        // Cold canvas apps may spend several seconds checking resources.
        // Allow extra observation before any input, never a second delivery.
        while(current() && SystemClock.uptimeMillis()-started < 25_000L) {
            vd.requestImmediateFrameAndAwait(90L)
            val raw=readScreenTree(vd,refreshNodes=true)
            if (!current() || raw.pkg!=session.pkg || raw.translatedRoot) return stop("当前窗口不稳定")
            val window = if (sent.isEmpty()) quickWindowSig(display) else ""
            val before = if (sent.isEmpty()) vd.chatFrame() else null
            val page=enrichWithOcrIfNeeded(vd,raw)
            if (!current()) return stop("窗口已变化")
            val items=page.items
            if (items.any { it.visual is SkydiveGridTargets.Cell }) {
                if (session.side == null) return stop(session.missing)
                val result=playVerifiedMatch(slotId,vd,feed,session,images)
                return result.copy(text=receipt()+result.text)
            }
            session.observePage(items) { boardFrame(vd) }
            val next=session.nextControl(items)
            val ready = before == null || firstControl.observe(page, next, window, quickWindowSig(display),
                before, vd.chatFrame(), vd.isContinuousRenderSurface(), SystemClock.uptimeMillis())
            if(next==null || !ready || SkydiveFeedback.optionText(next) in sent) {
                val elapsed = SystemClock.uptimeMillis() - waitSince
                if (elapsed > firstControl.waitLimit(sent.isEmpty())) return stop(if(session.side == null) session.missing else "当前界面没有唯一可确认的下一步，已保留现有进度")
                delay(if (elapsed >= 3600L) 220L else 85L)
                continue
            }
            if (sent.size >= 4 || !current() || SystemClock.uptimeMillis()-started >= 25_000L ||
                SystemClock.uptimeMillis()-waitSince > firstControl.waitLimit(sent.isEmpty()) ||
                !feed.nextStep(ticket,SystemClock.uptimeMillis()))
                return stop("已停止。请核对当前界面")
            val args=JsonObject(mapOf("element" to JsonPrimitive(next.id),
                "expected_pkg" to JsonPrimitive(session.pkg), "expected_state" to JsonPrimitive(page.stateId)))
            val side=session.side
            val result=executeSingleOp(slotId,vd,"tap",args,false,confirm,true,feed,ticket,standalone=true)
            if(!result.ok && !result.delayedTap) return stop("无法确认选项投递。"+result.text.lineSequence().first().take(135))
            val label=SkydiveFeedback.optionText(next)
            sent.add(label)
            session.accept(label,side)
            waitSince=SystemClock.uptimeMillis()
        }
        return stop("操作时限已到或窗口已变化")
    }

    private fun boardFrame(vd:SolVirtualDisplay):GridImage? {
        if(!vd.aliveCached || vd.isSecureProtected) return null
        val b=vd.latestFullBitmapCopy() ?: return null
        return try {
            val w=b.width
            val h=b.height
            if(w !in 64..16384 || h !in 64..16384 || w*h>5_000_000) return null
            val pixels=IntArray(w*h)
            b.getPixels(pixels,0,w,0,0,w,h)
            GridImage(w,h,pixels)
        } finally { b.recycle() }
    }

    private suspend fun playVerifiedMatch(
        slotId:String, vd:SolVirtualDisplay, feed:VirtualScreenFeed, match:OfflineBoardSession, images:Boolean
    ):ToolResult {
        val dispatch=currentCoroutineContext()
        val display=vd.displayId
        val epoch=vd.frameEpoch
        val window=quickWindowSig(display)
        val width=vd.inputWidth
        val height=vd.inputHeight
        val start=SystemClock.uptimeMillis()
        fun current():Boolean {
            val now=SystemClock.uptimeMillis()
            return dispatch.isActive && now-start in 0L..280_000L && feed.valid(match.ticket,now) &&
                app.vscreenPool.ownsSkydiveDisplay(slotId,vd) && !app.vscreenPool.isSlotHumanTakeover(slotId) &&
                vd.displayId==display && vd.frameEpoch>=epoch && vd.inputWidth==width && vd.inputHeight==height &&
                vd.displayState.value==SolVirtualDisplay.DisplayContentState.ACTIVE &&
                !vd.isSecureProtected && quickWindowSig(display)==window && vd.topPackage().trim()==match.pkg
        }
        val cpuFirst=match.side ?: return ToolResult(false,"${match.missing}，实际落子 0 步。未完成，不要试点。")
        if (!current() || !vd.supportsCliInput(app.bgHelper.currentShell(),CliSingleInput.TAP_ONCE))
            return ToolResult(false,"无法确认单击通道，未操作棋盘。不要试点。")
        val runner=OfflineMatch(java.io.File(app.applicationInfo.nativeLibraryDir,"libsol_board_uci.so"),
            match.request,cpuFirst,::current,{boardFrame(vd)}, { grid,proof,index ->
                val cell=grid.cells[index]
                current() && feed.nextStep(match.ticket,SystemClock.uptimeMillis()) && vd.withSkydiveInputFocus {
                    val live=readScreenTree(vd,recordState=false,refreshNodes=true)
                    if (!current() || live.pkg!=match.pkg || !SkydiveFeedback.noNativeItems(live.items)) false
                    else vd.cliTapOnce(cell.x*999/(grid.w-1),cell.y*999/(grid.h-1),true,width,height) {
                        current() && boardFrame(vd)?.let { grid.same(proof,it,index) }==true
                    }==CliSingleInput.ACCEPTED
                }
            }, vd::chatFrame, {
                val read=enrichWithOcrIfNeeded(vd,readScreenTree(vd,refreshNodes=true))
                read.takeIf { current() && it.displayId == display && it.pkg == match.pkg &&
                    it.width == width && it.height == height }
            })
        val receipt=runner.play()
        if (!current()) return ToolResult(false,receipt.detail)
        val proof=if(images) captureSetOfMarkJpeg(vd,emptyList(),drawBoxes=false) else null
        return ToolResult(receipt.finished,receipt.detail,proof)
    }

    private fun sequenceAdvice(args: JsonObject, short: Boolean): String {
        val use = if (short) JsonObject(args.filterKeys { it in setOf("op", "screen", "expected_state") }) else args
        return "For this ordered task, verify the proposed cycle against the user request: $args. " +
            "If correct, call sol_vscreen_skydive once with exactly $use. " +
            "Each step checks visible progress and stops on a mismatch. Do not also tap individually."
    }

    /** A bounded, counted workflow, not a macro. Re-read the native controls and receipt
     * after each single dispatch. Loss of acknowledgement never authorizes a retry. */
    private suspend fun executeCountedSequence(
        slotId: String, vd: SolVirtualDisplay, args: JsonObject, feed: VirtualScreenFeed, ticket: Long,
        feedOwner: Any, orderTurn: String?, choice: SkydiveChoice? = null,
    ): ToolResult {
        // A condition can only come from the original, already claimed chat
        // order. It is never accepted as executable data from a tool or page.
        val offer = offers[feed]?.takeIf { it.ticket == ticket && it.turn == orderTurn &&
            it.args.str("screen") == slotId }
        if (choice == null && !singleOrders.sequenceAllowed(feedOwner, orderTurn, offer?.continuation == true,
                offer?.args?.str("expected_state"), args.str("expected_state"))) return repeatedOrder()
        val request = if (offer != null && SkydiveSequenceHint.accepts(offer.args, args, orderTurn, offer.turn))
            offer.args else args
        if (offer != null && request != offer.args) return ToolResult(false,
            "Sequence differs from the verified order. Nothing sent. " + sequenceAdvice(offer.args, true))
        val plan = SkydiveSequence.parse(request, choice) ?: return ToolResult(false,
            "run_sequence needs expected_pkg, expected_state, targets (one cycle of visible labels), count (total taps), counter (current exact text), optional invariants. Nothing sent.")
        val dispatch = currentCoroutineContext()
        val duration = if (choice == null) SkydiveSequence.MAX_DURATION_MS else SkydiveChoice.MAX_DURATION_MS
        val start = SystemClock.uptimeMillis()
        val display = vd.displayId
        val epoch = vd.frameEpoch
        val window = quickWindowSig(display)
        val w = vd.inputWidth
        val h = vd.inputHeight
        var done = 0
        fun active(): Boolean {
            val now = SystemClock.uptimeMillis()
            return dispatch.isActive && now - start in 0L..duration &&
                app.vscreenPool.ownsSkydiveDisplay(slotId, vd) && feed.valid(ticket, now) &&
                vd.displayId == display && vd.frameEpoch >= epoch && vd.inputWidth == w && vd.inputHeight == h &&
                vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE
        }
        fun current() = active() && quickWindowSig(display) == window && vd.topPackage().trim() == plan.expectedPkg
        fun reread() = readScreenTree(vd, recordState = false, refreshNodes = true, sequenceRead = true)
        fun stop(reason: String, uncertain: Boolean = false): ToolResult {
            if (choice != null) {
                val caution = if (uncertain) "最后一次操作结果待确认，未重复点击。" else "未继续点击。"
                return ToolResult(false, "已核对 $done/${plan.count} 项。$reason，$caution")
            }
            val pending = if (uncertain) "One additional input may have arrived. Verify its effect before doing anything. " else ""
            return ToolResult(false, "SEQUENCE_STOPPED: $done/${plan.count} verified. $pending$reason. Do not repeat this sequence. Read the screen before continuing.")
        }
        if (!current() || !vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE))
            return stop("当前无法确认触控通道")
        val obs = lastObsByDisplay[display] ?: return stop("尚未获取当前界面")
        if (obs.stateId != plan.expectedState || obs.pkg != plan.expectedPkg || obs.windowSig != window)
            return stop("窗口已切换")
        val seen = lastItemsByDisplay[display].orEmpty()
        val pinned = plan.targets.distinct().associateWith { name ->
            exactTextTap(seen, name) ?: return stop("无法唯一确认安全目标")
        }
        val initial = readScreenTree(vd, recordState = false, refreshNodes = true, sequenceRead = true, needStructure = true)
        checkFreshnessAbort(vd, "run_sequence", plan.expectedPkg, plan.expectedState, obs, true,
            false, ::current, initial)?.let { return it }
        fun sameSurface(read: ScreenRead): Boolean =
            read.displayId == display && read.width == w && read.height == h &&
                (window.isNotEmpty() || initial.shellWindowId != null) &&
                initial.shellWindowId == read.shellWindowId
        val layout = choice?.let { SkydiveChoiceLayout(it, pinned, initial) }
        fun resolve(read: ScreenRead, index: Int): UiItem? {
            if (!sameSurface(read) || !plan.check(read, index)) return null
            val policy = app.settings.currentSensitivePolicy()
            val screenText = read.items.joinToString(" ") { it.label }.take(2048)
            val hits = pinned.mapValues { (name, original) ->
                val hit = exactTextTap(read.items, name) ?: return null
                if ((choice == null && hit.copy(id = original.id) != original) || hit.label != name ||
                    hit.checkable || SkydiveFeedback.signInControl(name) ||
                    hit.leftPx < 0 || hit.topPx < 0 || hit.rightPx > w || hit.bottomPx > h ||
                    SolSensitiveGuard.evaluateAction(toolName = "ui_click", actionText = name,
                        currentPackage = read.pkg, screenText = screenText, policy = policy)?.requiresConfirmation == true
                ) return null
                hit
            }
            if (choice == null) return hits[plan.label(index)]
            if (layout?.accepts(read, hits, afterReceipt = index > 0) != true) return null
            val selected = choice.select(read) ?: return null
            return hits[selected]
        }
        var expectedCard = initial
        var expectedHit = resolve(initial, 0) ?: return stop("初始控件或进度不匹配")
        // Consume before the first touch. If a reply is lost, only a fresh observation
        // may authorize another input, even while the old counter is still visible.
        offers.remove(feed)
        if (!lastObsByDisplay.remove(display, obs)) return stop("该次界面观察已用于其他操作")
        vd.observationFrames.clear()
        if (offer != null && !offer.continuation && !singleOrders.claim(feedOwner, orderTurn)) return repeatedOrder()
        invalidElements.clear(feed)
        tapProgress.session(feed, ticket).resetTaps()
        screenGuard.invalidate(display)
        while (done < plan.count) {
            dispatch.ensureActive()
            if (!active() || !feed.nextStep(ticket, SystemClock.uptimeMillis())) return stop("窗口变化或控制已中断")
            val hit = expectedHit
            var priorEpoch = Long.MAX_VALUE
            val sent = vd.withSkydiveInputFocus {
                // The focus lock may have suspended us, so repeat preflight under the lock.
                val live = reread()
                val now = resolve(live, done)
                if (now == null || now.copy(id = hit.id) != hit ||
                    choice != null && !SkydiveChoiceLayout.sameCard(expectedCard, live) || !current()) CliSingleInput.BLOCKED
                else {
                    priorEpoch = vd.frameEpoch
                    val box = SolTapSnap.Box(hit.leftPx, hit.topPx, hit.rightPx, hit.bottomPx)
                    vd.cliTapInside(hit.nx, hit.ny, true, w, h, box, ::current)
                }
            }
            if (sent != CliSingleInput.ACCEPTED)
                return stop("未能确认触控结果（$sent）", sent == CliSingleInput.UNCERTAIN)
            val deadline = SystemClock.uptimeMillis() + SkydiveSequence.STEP_TIMEOUT_MS
            while (true) {
                dispatch.ensureActive()
                if (!active()) return stop("窗口变化或控制已中断", true)
                val seenFrame = vd.frameSequence.value
                val receiptEpoch = vd.frameEpoch
                val read = reread()
                if (!sameSurface(read) || !current()) return stop("核对进度时窗口已切换", true)
                if (plan.check(read, done + 1)) {
                    if (choice == null || receiptEpoch > priorEpoch) {
                        done++
                        if (done < plan.count) {
                            // The walk that first sees +1 may straddle two cards. Use it
                            // solely as a receipt. Start both decision reads after that edge.
                            expectedCard = if (choice == null) read else reread()
                            expectedHit = resolve(expectedCard, done)
                                ?: return stop("下一项的目标缺失、重名或布局变化过大")
                        }
                        break
                    }
                    vd.requestImmediateFrame()
                } else if (!plan.canWait(read, done) || read.translatedRoot ||
                    choice == null && resolve(read, done)?.copy(id = hit.id) != hit) {
                    return stop("进度异常或目标已变化", true)
                }
                // Buttons may be transiently disabled while the previous receipt is visible.
                // The only permitted action in this state is a bounded read-only wait.
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0L) return stop("等待进度更新超时", true)
                SkydiveFeedback.waitForPulse(vd.frameSequence, seenFrame, minOf(24L, remaining))
            }
        }
        if (!current()) return stop("当前已离开目标窗口")
        val finalRead = readScreenTree(vd, refreshNodes = true, sequenceRead = true)
        if (!sameSurface(finalRead) || !plan.check(finalRead, done) || !current()) return stop("最终进度发生变化")
        val elapsed = SystemClock.uptimeMillis() - start
        if (choice != null) return ToolResult(true,
            "已按当前界面逐项核对 $done 次，最终进度「${plan.counterAt(done)}」，用时 ${elapsed / 1000}.${elapsed % 1000 / 100} 秒。")
        val next = offer?.let { SkydiveSequenceHint.arguments(it.goal, finalRead, slotId, done) }
        if (offer != null && next != null) offers[feed] = SequenceOffer(ticket, next, offer.goal, offer.turn, continuation = true)
        val advice = if (next != null) sequenceAdvice(next, true) + "\n" else ""
        return ToolResult(true, "run_sequence verified $done/${plan.count} separate receipts in ${elapsed}ms.\n$advice${finalRead.formattedTree}")
    }

    private suspend fun executeBatchSteps(
        slotId: String,
        vd: SolVirtualDisplay,
        args: JsonObject,
        allowImage: Boolean,
        confirmSensitive: (suspend (title: String, detail: String) -> Boolean)?,
        feed: VirtualScreenFeed,
        ticket: Long,
    ): ToolResult {
        val dispatch = currentCoroutineContext()
        fun current() = dispatch.isActive && app.vscreenPool.ownsSkydiveDisplay(slotId, vd) &&
            feed.valid(ticket, SystemClock.uptimeMillis())
        val stepsArr = args["steps"] as? JsonArray
            ?: return ToolResult(false, "do_steps requires a JSON array in 'steps' (1..12 items).")
        if (stepsArr.isEmpty() || stepsArr.size > MAX_BATCH_STEPS) {
            return ToolResult(false, "do_steps supports 1..$MAX_BATCH_STEPS steps per call (got ${stepsArr.size}).")
        }
        // NOCA pre-dispatch transaction validation: reject malformed step specs BEFORE mutating the screen.
        NocaStepExpectation.validateBatchSteps(stepsArr, ALLOWED_BATCH_OPS)?.let { err ->
            return ToolResult(false, err)
        }
        // Optional batch-level freshness guard (`expected_state` / `expected_pkg`) before step 1 fires.
        val batchExpState = args.str("expected_state").ifEmpty { args.str("state_id") }
        val batchExpPkg = args.str("expected_pkg")
        if (batchExpState.isNotEmpty() || batchExpPkg.isNotEmpty()) {
            checkFreshnessAbort(
                vd = vd,
                op = "do_steps",
                expectedPkg = batchExpPkg,
                expectedStateId = batchExpState,
                pinnedObs = null,
                strictDrift = batchExpState.isNotEmpty(),
                allowImage = allowImage,
                canShare = ::current,
            )?.let { return it }
        }
        val initialObs = lastObsByDisplay[vd.displayId]
        val initialItems = lastItemsByDisplay[vd.displayId].orEmpty()
        val logLines = ArrayList<String>(stepsArr.size)
        var allOk = true
        for (idx in stepsArr.indices) {
            val stepObj = stepsArr[idx] as? JsonObject
            if (stepObj == null) {
                logLines += "${idx + 1}. ERROR: step is not a JSON object"
                allOk = false
                break
            }
            val subOp = stepObj.str("op").lowercase(Locale.ROOT)
            if (subOp.isEmpty() || subOp == "do_steps") {
                logLines += "${idx + 1}. ERROR: invalid sub-op '$subOp'"
                allOk = false
                break
            }
            if (!current() || !feed.nextStep(ticket, SystemClock.uptimeMillis())) return expiredScreen()
            val numeric = stepObj.intOrNull("element") ?: stepObj.intOrNull("id")
            if (idx > 0 && numeric != null && subOp in setOf("tap", "double_tap", "long_press", "type_text")) {
                val latest = lastObsByDisplay[vd.displayId]
                if (initialObs == null || latest == null || initialObs.pkg.isBlank() || initialObs.pkg != latest.pkg ||
                    initialObs.windowSig != latest.windowSig || initialObs.width != latest.width ||
                    initialObs.height != latest.height || initialObs.structureSig != latest.structureSig ||
                    !SkydiveFeedback.sameBatchTarget(initialItems, lastItemsByDisplay[vd.displayId].orEmpty(), numeric)) {
                    return ToolResult(false, logLines.joinToString("\n") +
                        "\nSTALE_SCREEN: step ${idx + 1} target [$numeric] changed. Read the screen before continuing. Do not repeat prior steps.")
                }
            }
            val isLast = idx == stepsArr.lastIndex
            val res = executeSingleOp(
                slotId = slotId,
                vd = vd,
                op = subOp,
                args = stepObj,
                allowImage = allowImage,
                confirmSensitive = confirmSensitive,
                attachPostScreen = isLast,
                feed = feed,
                ticket = ticket,
            )
            val firstLine = res.batchHeadline()
            logLines += "${idx + 1}. [$subOp] ${if (res.ok) "OK" else "FAIL"}: $firstLine"
            // The last action already produced a synchronized tree and (if requested)
            // image. Do not OCR, encode, or advance the state ID a second time.
            if (res.postScreen != null && (isLast || !res.ok)) {
                if (!current()) return expiredScreen()
                val summary = if (res.ok) "do_steps completed (${logLines.size}/${stepsArr.size}) on screen=$slotId (#${vd.displayId}):"
                    else "do_steps stopped at step ${idx + 1}/${stepsArr.size}:"
                return res.copy(text = summary + "\n" + logLines.joinToString("\n") + "\n\n" + res.postScreen)
            }
            if (!res.ok) {
                if ((firstLine.startsWith("SCREEN_UNVERIFIED:") || firstLine.startsWith("ELEMENT_RETRY_PAUSED:")) && subOp != "collect") {
                    return res.copy(text = "do_steps stopped at step ${idx + 1}/${stepsArr.size}.\n" +
                        logLines.dropLast(1).joinToString("\n") + "\n" + res.text)
                }
                allOk = false
                if (!current()) {
                    return ToolResult(false, logLines.joinToString("\n") + "\nSTALE_SCREEN: paused, protected or disconnected")
                }
                val finalScreen = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val rescueImg = if (allowImage) captureSetOfMarkJpeg(vd, finalScreen.items, drawBoxes = true, stateId = finalScreen.stateId) else null
                return ToolResult(
                    ok = false,
                    text = buildString {
                        appendLine("do_steps stopped at step ${idx + 1}/${stepsArr.size}:")
                        logLines.forEach { appendLine(it) }
                        appendLine()
                        append(finalScreen.formattedTree)
                    },
                    imageBase64Jpeg = rescueImg,
                    delayedTap = res.delayedTap,
                )
            }
            // Smart early-stop: halt batch cleanly on STALE_SCREEN, EXPECT_FAILED, or NOTHING CHANGED tap
            if (!isLast && (
                    firstLine.startsWith("STALE_SCREEN") ||
                        firstLine.startsWith("SCREEN_CHANGED") ||
                        firstLine.contains("EXPECT_FAILED") ||
                        firstLine.contains("no_ui_change") || firstLine.contains("NOTHING CHANGED")
                    )
            ) {
                if (!current()) {
                    return ToolResult(false, logLines.joinToString("\n") + "\nSTALE_SCREEN: paused, protected or disconnected")
                }
                val finalScreen = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val rescueImg = if (allowImage) captureSetOfMarkJpeg(vd, finalScreen.items, drawBoxes = true, stateId = finalScreen.stateId) else null
                val reason = when {
                    firstLine.contains("EXPECT_FAILED") -> "post-step expectation failed"
                    firstLine.startsWith("STALE_SCREEN") || firstLine.startsWith("SCREEN_CHANGED") -> "screen changed unexpectedly before step"
                    else -> "no_ui_change — verify before continuing"
                }
                return ToolResult(
                    ok = false,
                    text = buildString {
                        appendLine("do_steps paused early at step ${idx + 1}/${stepsArr.size} ($reason):")
                        logLines.forEach { appendLine(it) }
                        appendLine()
                        append(finalScreen.formattedTree)
                    },
                    imageBase64Jpeg = rescueImg,
                )
            }
            // An action reply already published its synchronized map. The next
            // step still does a live preflight and checks its original target.
            // A successful intermediate text tap has already recorded the exact
            // native tree used for expect. Never replace it with another page.
            if (!isLast && res.postScreen == null && !(subOp == "tap" && "text" in stepObj)) {
                val nextObj = stepsArr[idx + 1] as? JsonObject
                if (nextObj != null && (nextObj.intOrNull("element") != null || nextObj.intOrNull("id") != null || nextObj.str("op") == "find" ||
                        (nextObj.str("op") == "tap" && "text" in nextObj))) {
                    enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                }
            }
        }
        if (!current()) {
            return ToolResult(false, logLines.joinToString("\n") + "\nSTALE_SCREEN: paused, protected or disconnected")
        }
        val finalRead = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
        val attachImg = if (allowImage) {
            captureSetOfMarkJpeg(vd, finalRead.items, drawBoxes = true, stateId = finalRead.stateId)
        } else null
        return ToolResult(
            ok = allOk,
            text = buildString {
                appendLine("do_steps completed (${logLines.size}/${stepsArr.size}) on screen=$slotId (#${vd.displayId}):")
                logLines.forEach { appendLine(it) }
                appendLine()
                append(finalRead.formattedTree)
            },
            imageBase64Jpeg = attachImg,
        )
    }

    private suspend fun executeSingleOp(
        slotId: String,
        vd: SolVirtualDisplay,
        op: String,
        args: JsonObject,
        allowImage: Boolean,
        confirmSensitive: (suspend (title: String, detail: String) -> Boolean)?,
        attachPostScreen: Boolean,
        feed: VirtualScreenFeed,
        ticket: Long,
        standalone: Boolean = false,
    ): ToolResult {
        val displayId = vd.displayId
        val expectSpec = NocaStepExpectation.parse(args["expect"] as? JsonObject)
        val dispatch = currentCoroutineContext()
        fun canAct() = dispatch.isActive && app.vscreenPool.ownsSkydiveDisplay(slotId, vd) &&
            feed.valid(ticket, SystemClock.uptimeMillis())
        if (!canAct()) return ToolResult(false, "STALE_SCREEN: display unavailable")
        val progress = tapProgress.session(feed, ticket)
        fun sendStopped(pending: Boolean): ToolResult {
            app.vscreenPool.updateSkydiveSlotProgress(slotId,
                if (pending) "等待先前发送结果" else "请核对发送目标和草稿", status = "idle")
            return if (pending) ToolResult(false,
                "NO_PROGRESS: no new input sent. Observe the previous send. Do not repeat it.", delayedTap = true)
            else if (op == "type_text") ToolResult(false,
                "Draft entered. Send blocked. Read the conversation without retyping or resending.", delayedTap = true)
            else ToolResult(false, "STALE_SCREEN: no input sent. Recheck the current send control and draft.", delayedTap = true)
        }
        suspend fun sendFrom(screen: ScreenRead, window: String, pinned: List<UiItem>): SkydiveActionOutcome {
            val sender = SkydiveFeedback.sender(screen.items)
            if (sender == null || !SkydiveFeedback.sameDraft(pinned, screen.items)) {
                return SkydiveActionOutcome(false, "stale_send_target")
            }
            return performVerifiedTap(vd, sender.nx, sender.ny, label = sender.label, boundTarget = sender,
                progress = progress, composer = screen.items, canAct = {
                    canAct() && screen.pkg == vd.topPackage().trim() && window == quickWindowSig(displayId)
                })
        }
        if (op != "tap" && (op in SkydiveScreenGuard.guardedOps || op == "open_app" ||
                op == "open_url" || op == "moba_training" || op == "collect")) progress.resetTaps()
        if (op == "moba_training") {
            // A standalone, bounded local feedback loop. It never launches an app, taps
            // menus, queues a match, replays a stale coordinate, or falls back to display 0.
            val pkg = args.str("expected_pkg")
            val duration = if ("duration_ms" in args) args.intOrNull("duration_ms") ?: -1 else 5_000
            val observed = lastObsByDisplay[displayId]
            val window = quickWindowSig(displayId)
            val width = vd.inputWidth
            val height = vd.inputHeight
            val game = pkg.isNotBlank() && (pkg == "com.tencent.tmgp.sgame" ||
                SolGameRuntimeClassifier.isStaticGamePackage(app, pkg))
            val state = args.str("expected_state").ifEmpty { args.str("state_id") }
            fun activeGame() = canAct() && vd.inputWidth == width && vd.inputHeight == height &&
                vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE &&
                SolOsAccessibilityService.recentPasswordRectsNorm(displayId).isEmpty()
            if (observed == null || !activeGame() || !TrainingSessionGuard.admits(
                    observed, state, pkg, displayId, vd.topPackage().trim(), window, width, height,
                    SystemClock.uptimeMillis(), game, duration,
                ) || !lastObsByDisplay.remove(displayId, observed)
            ) return ToolResult(false, "Training requires a fresh read_screen on the same visible landscape game window. No input sent.")
            screenGuard.invalidate(displayId)
            vd.observationFrames.clear()
            val token = "training_${displayId}_${SystemClock.uptimeMillis()}"
            app.dualDriver.acquireGameZeroAnimVeto(token)
            val training = try {
                SolVisualServoEngine.runTraining(vd, SolVisualServoEngine.Config(
                    app = pkg, durationMs = duration.toLong(),
                    isSessionActive = ::activeGame, isTargetWindow = { quickWindowSig(displayId) == window },
                ))
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) { app.dualDriver.releaseGameZeroAnimVeto(token) }
            }
            if (!activeGame() || vd.topPackage().trim() != pkg || quickWindowSig(displayId) != window)
                return ToolResult(false, "Game window changed or control ended. Training stopped.")
            val reply = buildActionReply(vd, training.report, changed = false, attachPostScreen = true,
                forceVisualOnNoChange = true, allowImage = allowImage)
            return if (training.completed) reply else reply.copy(ok = false)
        }
        var textTap: TextTap? = null
        var preflight: ScreenRead? = null
        if (op in SkydiveScreenGuard.guardedOps) {
            // This runs for each individual operation, including intermediate do_steps.
            // Never execute the requested action against a screen first discovered by recovery.
            val live = readScreenTree(vd, recordState = false, refreshNodes = !standalone && op == "tap" && "text" in args)
            preflight = live
            val cached = lastItemsByDisplay[displayId]
            val wasCanvasOnly = cached != null && SkydiveFeedback.noNativeItems(cached)
            if (live.items.isEmpty() || wasCanvasOnly) {
                val id = args.intOrNull("element") ?: args.intOrNull("id")
                val nx = args.intOrNull("nx") ?: args.intOrNull("x")
                val ny = args.intOrNull("ny") ?: args.intOrNull("y")
                val knownOcr = op in setOf("tap", "double_tap", "long_press", "type_text") && cached.orEmpty().any {
                    it.role == "ocr" && it.clickable && args.str("zoom_id").isEmpty() &&
                        (if (id != null) id == it.id else nx != null && ny != null && nx in it.nl..it.nr && ny in it.nt..it.nb)
                }
                val admitted = screenGuard.admit(
                    displayId, lastObsByDisplay[displayId], live.pkg, quickWindowSig(displayId),
                    live.width, live.height, vd.captureLumaBaseline().second,
                    // A native panel appearing or disappearing invalidates even an
                    // otherwise matching frame. Consume its one-use proof either way.
                    wasCanvasOnly && live.items.isEmpty() && canAct() &&
                        vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE,
                    allowImage, args.str("frame_code"), knownOcr,
                )
                val lostTarget = id != null && !knownOcr && op in setOf("tap", "double_tap", "long_press", "type_text")
                if (!admitted || lostTarget) {
                    if (!canAct()) return ToolResult(false, "STALE_SCREEN: display unavailable")
                    vd.requestImmediateFrameAndAwait(160L)
                    if (!canAct()) return ToolResult(false, "STALE_SCREEN: display unavailable")
                    val fresh = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                    if (!canAct()) return ToolResult(false, "STALE_SCREEN: display unavailable")
                    val rejected = invalidElements.rejected(feed, ticket, fresh, quickWindowSig(displayId), id)
                    if (rejected?.startsWith("ELEMENT_RETRY_PAUSED:") == true) return ToolResult(false, rejected)
                    val img = if (allowImage) captureSetOfMarkJpeg(vd, fresh.items, true, fresh.stateId) else null
                    if (!canAct()) return expiredScreen()
                    if (rejected != null) return ToolResult(false, rejected, img)
                    val hint = when {
                        op in setOf("tap","double_tap","long_press") && id == null && (nx == null || ny == null) ->
                            "Missing target. Supply element=<visible numeric ID> or both nx and ny (0..1000). Omit zoom_id unless using a real zoom crop."
                        img != null && SkydiveFeedback.noNativeItems(fresh.items) ->
                            "Choose an exact [id] with element or supply nx, ny and the new image frame_code for a visible target."
                        fresh.items.isNotEmpty() -> "Use the refreshed elements below."
                        img != null -> "Use frame_code from the refreshed image only if the target is visible."
                        else -> "No readable elements or image. Ask for takeover."
                    }
                    return ToolResult(false, "SCREEN_UNVERIFIED: $op was not sent. $hint Do not guess or use system capture.\n${fresh.formattedTree}", img)
                }
            } else screenGuard.invalidate(displayId)
            invalidElements.clear(feed)
            if (op == "tap" && "text" in args) {
                if (args.keys.any { it in TEXT_TAP_CONFLICTS }) return ToolResult(false, TEXT_TAP_RETRY)
                val item = exactTextTap(cached.orEmpty(), args.str("text")) ?: return ToolResult(false, TEXT_TAP_RETRY)
                val obs = lastObsByDisplay[displayId] ?: return ToolResult(false, TEXT_TAP_RETRY)
                val pin = TextTap(item, obs)
                if (!pin.matches(live, obs.stateId, quickWindowSig(displayId), SystemClock.uptimeMillis())) {
                    return ToolResult(false, TEXT_TAP_RETRY)
                }
                if (!standalone && (live.hasCanvasSurface || live.hasWebView || vd.topPackage().trim() != live.pkg)) {
                    return ToolResult(false, TEXT_TAP_RETRY)
                }
                textTap = pin
            }
            if (!canAct()) return ToolResult(false, "STALE_SCREEN: display unavailable")
        }
        if (op == "scroll" || op == "swipe" || op == "path_drag" || op == "pinch" || op == "press") {
            val state = args.str("expected_state").ifEmpty { args.str("state_id") }
            val pkg = args.str("expected_pkg")
            if (state.isNotEmpty() || pkg.isNotEmpty()) {
                checkFreshnessAbort(vd, op, pkg, state, null, state.isNotEmpty(), allowImage,
                    canShare = ::canAct)?.let { return it }
            }
        }
        return when (op) {
            "open_app" -> {
                val query = args.str("app").ifEmpty { args.str("package") }.ifEmpty { args.str("target") }
                if (query.isEmpty()) return ToolResult(false, "open_app requires 'app' (app name or package name).")
                val resolved = resolveAppPackage(query)
                    ?: run {
                        val suggestions = formatInstalledAppSuggestions(query)
                        val suffix = if (suggestions.isNotEmpty()) "\n$suggestions" else " 可先调用 op='list_apps' 查看本机已安装应用。"
                        return ToolResult(false, "未找到已安装应用「$query」。$suffix")
                    }
                val (pkg, appLabel) = resolved
                executeOpenApp(slotId, vd, pkg, appLabel, attachPostScreen, allowImage, expectSpec, canAct = ::canAct)
            }

            "open_url" -> {
                val url = args.str("url").ifEmpty { args.str("uri") }
                if (url.isEmpty()) return ToolResult(false, "open_url requires 'url'.")
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "打开链接…", status = "running", logLine = "open_url: ${url.take(48)}")
                val (beforeHash, beforeGrid) = vd.captureLumaBaseline()
                val beforeWin = quickWindowSig(displayId)
                if (!canAct()) return expiredScreen()
                val ok = vd.startUri(android.content.Intent.ACTION_VIEW, url)
                if (!ok) return ToolResult(false, "无法在虚拟屏 #$displayId 打开链接: $url")
                var settle = vd.skydiveSettle(
                    beforeHash = beforeHash,
                    beforeGrid = beforeGrid,
                    beforeWindowSig = beforeWin,
                    minWaitMs = 90L,
                    quietWindowMs = 110L,
                    maxWaitMs = 1_100L,
                    windowSigProvider = { quickWindowSig(displayId) },
                )
                val top = vd.topPackage()
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "已打开链接", top.takeIf { it.isNotBlank() }, "idle")
                buildActionReply(
                    vd = vd,
                    header = "Opened URL on screen=$slotId (#$displayId) [pkg=$top, ${settle.elapsedMs}ms]",
                    changed = settle.changed || top.isNotBlank(),
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = false,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "read_screen" -> {
                vd.requestImmediateFrameAndAwait(160L)
                if (!canAct()) return expiredScreen()
                val previousState = lastObsByDisplay[displayId]?.stateId
                val previousItems = lastItemsByDisplay[displayId]
                val read = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val obs = lastObsByDisplay[displayId]
                val tree = if (standalone && obs != null && obs.stateId == read.stateId &&
                    args.boolOrNull("include_image") == false &&
                    args.keys.all { it in READ_DELTA_FIELDS }
                ) readDelta.render(slotId, feed, ticket, obs.windowSig, read, previousState, previousItems,
                    args.str("delta_from")) else read.formattedTree
                val wantImg = allowImage && args.boolOrNull("include_image") != false
                val img = if (wantImg) captureSetOfMarkJpeg(vd, read.items, drawBoxes = true, stateId = read.stateId) else null
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "已读取画面 (${read.items.size} 元素)", read.pkg.takeIf { it.isNotBlank() })
                ToolResult(
                    ok = read.items.isNotEmpty() || img != null,
                    text = "screen=$slotId (#$displayId) state=${read.stateId} pkg=${read.pkg} ${read.width}x${read.height} items=${read.items.size}\n$tree",
                    imageBase64Jpeg = img,
                    postScreen = tree,
                )
            }

            "screenshot" -> {
                vd.requestImmediateFrameAndAwait(160L)
                val read = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val drawSom = args.boolOrNull("som") != false
                val img = if (allowImage) {
                    captureSetOfMarkJpeg(vd, read.items, drawBoxes = drawSom, stateId = read.stateId)
                        ?: return ToolResult(false, "当前虚拟屏 #$displayId 尚未产生可读画面帧，请先 open_app 或稍后重试。")
                } else null
                ToolResult(
                    ok = img != null || read.items.isNotEmpty(),
                    text = if (img == null) "No image sent. Use only the readable UI elements below.\n${read.formattedTree}"
                        else "Screenshot (SoM=$drawSom, state=${read.stateId}) screen=$slotId (#$displayId) pkg=${read.pkg} ${read.width}x${read.height}\n${read.formattedTree}",
                    imageBase64Jpeg = img,
                    postScreen = read.formattedTree,
                )
            }

            "zoom" -> executeZoom(slotId, vd, args, allowImage, ::canAct)

            "tap", "double_tap", "long_press" -> {
                val isLong = op == "long_press"
                val isDouble = op == "double_tap"
                val durMs = (args.intOrNull("duration_ms")?.toLong() ?: 750L).coerceIn(450L, 3_000L)
                val elemId = textTap?.item?.id ?: args.intOrNull("element") ?: args.intOrNull("id")
                if ("uncheck" in args && (elemId == null || op != "tap" || args["uncheck"] !in setOf(JsonPrimitive(true), JsonPrimitive(false))))
                    return ToolResult(false, "uncheck requires one checked element, not coordinates. Nothing sent.")
                val expectedPkg = args.str("expected_pkg")
                val expectedStateId = args.str("expected_state").ifEmpty { args.str("state_id") }
                    .ifEmpty { textTap?.observation?.stateId.orEmpty() }
                val zoomId = args.str("zoom_id")
                val zoomMapping = if (zoomId.isNotEmpty()) {
                    if (elemId != null) return ToolResult(false, "Use zoom coordinates or element, not both.")
                    zoomsById[zoomId]?.takeIf {
                        it.displayId == displayId && currentCrop(vd, it.sourceStateId)
                    } ?: return ToolResult(false, "zoom_id='$zoomId' 已过期或不存在，请先对最新画面调用 zoom。")
                } else null
                val pinnedObs = when {
                    zoomMapping != null -> obsByStateId[zoomMapping.sourceStateId]
                    expectedStateId.isNotEmpty() -> obsByStateId[expectedStateId]
                    elemId != null -> lastObsByDisplay[displayId]
                    else -> null
                }
                // Element-bound actions are tied to the prior UI tree, so also detect a same-window
                // structural replacement while ignoring ordinary video and animation luma drift.
                checkFreshnessAbort(
                    vd = vd,
                    op = op,
                    expectedPkg = expectedPkg.ifEmpty { zoomMapping?.sourcePkg.orEmpty() },
                    expectedStateId = expectedStateId.ifEmpty { zoomMapping?.sourceStateId.orEmpty() },
                    pinnedObs = pinnedObs,
                    canShare = ::canAct,
                    preflight = preflight,
                    unsentElement = if (standalone && op == "tap" && zoomMapping == null) elemId else null,
                    strictDrift = expectedStateId.isNotEmpty() || zoomMapping != null || elemId != null,
                    allowImage = allowImage,
                )?.let { return it }

                val livePkg = vd.topPackage().trim()
                val liveWindow = quickWindowSig(displayId)
                val cachedList = lastItemsByDisplay[displayId].orEmpty()
                val targetItem = textTap?.item ?: if (elemId != null) {
                    cachedList.firstOrNull { it.id == elemId }
                        ?: return ToolResult(false, "元素 [$elemId] 不在当前虚拟屏中，请先 read_screen 获取最新编号。")
                } else null

                val nx: Int
                val ny: Int
                val tapLabel: String
                if (targetItem != null) {
                    if ((targetItem.visual as? SkydiveCanvasTargets.Binding)?.markVisible == true &&
                        (op != "tap" || args["uncheck"] != JsonPrimitive(true))) {
                        return ToolResult(false, "ALREADY_CHECKED: a tick is visible at [$elemId]. No tap sent. " +
                            "Leave it checked and continue with the next visible control. Only when explicitly asked to clear it, set uncheck=true.")
                    }
                    if (args["uncheck"] == JsonPrimitive(true) &&
                        (targetItem.visual as? SkydiveCanvasTargets.Binding)?.markVisible != true)
                        return ToolResult(false, "No verified tick to clear. No tap sent.")
                    if (targetItem.role == "ocr" && !targetItem.clickable) {
                        return ToolResult(false, "OCR caption only. No tap sent. Inspect the actual control or zoom in.")
                    }
                    nx = targetItem.nx
                    ny = targetItem.ny
                    tapLabel = targetItem.label.ifBlank { targetItem.hint }.ifBlank { "#${targetItem.id}" }
                } else if (zoomMapping != null) {
                    val rawZx = args.intOrNull("zx") ?: args.intOrNull("nx") ?: args.intOrNull("x")
                    val rawZy = args.intOrNull("zy") ?: args.intOrNull("ny") ?: args.intOrNull("y")
                    if (rawZx == null || rawZy == null || rawZx !in 0..1000 || rawZy !in 0..1000) {
                        return ToolResult(false, "$op with zoom_id requires zoom coordinates ('nx','ny' or 'zx','zy' in 0..1000).")
                    }
                    val mapped = NocaVisualGrounder.mapZoomNormToScreenNorm(zoomMapping, rawZx, rawZy)
                    nx = mapped.first
                    ny = mapped.second
                    tapLabel = "zoom[$zoomId]($rawZx,$rawZy)->($nx,$ny)"
                } else {
                    val rawNx = args.intOrNull("nx") ?: args.intOrNull("x")
                    val rawNy = args.intOrNull("ny") ?: args.intOrNull("y")
                    if (rawNx == null || rawNy == null || rawNx !in 0..1000 || rawNy !in 0..1000) {
                        return ToolResult(false, "$op requires either 'element' (id) or normalized coordinates ('nx', 'ny' in 0..1000).")
                    }
                    // Magnetic accessibility snap: gently corrects near-miss raw coordinates without affecting game/WebView targets.
                    val snapped = SolTapSnap.snapNormalizedOnDisplay(
                        displayId = displayId,
                        nx = rawNx.coerceIn(0, 999),
                        ny = rawNy.coerceIn(0, 999),
                        inputWidth = vd.inputWidth,
                        inputHeight = vd.inputHeight,
                    )
                    nx = snapped.first
                    ny = snapped.second
                    tapLabel = "($nx,$ny)"
                }

                // A coordinate on a recognized cell cannot skip its live visual checks.
                if (targetItem == null && SkydiveGridTargets.covers(cachedList, nx, ny)) {
                    return ToolResult(false, "No tap sent. This grid control has a displayed element ID. " +
                        "Verify the current selection and use its ID so the grid can be rechecked.")
                }
                // Payment / sensitive confirmation guard
                val guardLabel = targetItem?.let { "${it.label} ${it.hint} ${it.resId}" } ?: tapLabel
                val signIn = cachedList.any { item ->
                    (item === targetItem || nx in item.nl..item.nr && ny in item.nt..item.nb) &&
                        SkydiveFeedback.signInControl(item.label)
                }
                if (signIn) return ToolResult(false, "检测到登录入口，已停止该次点击。请让用户自行完成登录，或使用界面提供的免登录功能。")
                val sensitiveDecision = SolSensitiveGuard.evaluateAction(
                    toolName = "ui_click",
                    actionText = guardLabel,
                    currentPackage = livePkg,
                    screenText = cachedList.joinToString(" ") { it.label }.take(2048),
                    policy = app.settings.currentSensitivePolicy(),
                )
                if (sensitiveDecision != null && sensitiveDecision.requiresConfirmation) {
                    if (textTap != null) return ToolResult(false, TEXT_TAP_RETRY)
                    val approved = confirmSensitive?.invoke(
                        sensitiveDecision.title,
                        "虚拟屏 #$displayId · ${sensitiveDecision.detail} · 目标：$tapLabel",
                    ) ?: false
                    if (!approved) {
                        return ToolResult(false, "安全拦截：目标「$tapLabel」触发敏感操作保护（${sensitiveDecision.title}），未获确认，已停止点击。")
                    }
                }

                if (!canAct() || !SkydiveActionPolicy.sameScreen(livePkg, liveWindow, vd.topPackage().trim(), quickWindowSig(displayId))) {
                    return ToolResult(false, "STALE_SCREEN: target changed before dispatch")
                }
                val actionZh = when {
                    isLong -> "长按"
                    isDouble -> "双击"
                    else -> "点击"
                }
                app.vscreenPool.updateSkydiveSlotProgress(
                    slotId,
                    "Skydive $actionZh $tapLabel",
                    status = "running",
                    logLine = "$op $tapLabel @($nx,$ny)",
                )
                val (tapHash, tapBeforeGrid) = vd.captureLumaBaseline()
                val outcome = performVerifiedTap(vd, nx, ny, isLong, if (isDouble) 2 else 1, tapLabel,
                    longPressMs = durMs, confirmed = sensitiveDecision?.requiresConfirmation == true,
                    textTap = textTap, boundTarget = targetItem, progress = progress, zoom = zoomMapping,
                    expectation = if (!isLong && !isDouble && (targetItem != null || textTap != null)) expectSpec else null,
                    tapVisual = tapHash.takeIf { standalone && op == "tap" &&
                        args.boolOrNull("intentional_repeat") != true && !vd.isContinuousRenderSurface() },
                    canAct = ::canAct)
                restoreDisplay0FocusAfterSkydiveOp(displayId)
                if (outcome.mode == "stale_screen_hit") {
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "控件位置已变化，正在重新读取", status = "idle")
                    val gridChanged = targetItem?.visual is SkydiveGridTargets.Cell
                    return refreshRejectedInput(
                        vd, op, if (gridChanged) "grid changed, reassess the entire position and active side"
                            else "control moved or is obscured", livePkg, liveWindow, allowImage,
                        ::canAct, pinnedObs, if (!gridChanged && standalone && op == "tap" && zoomMapping == null) elemId else null,
                    )
                }
                if (outcome.mode in setOf("stale_screen", "protected_target", "unavailable", "stale_text_target")) {
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "目标需要重新核对", status = "idle")
                    return ToolResult(false, "STALE_SCREEN: ${outcome.mode}. Verify the current target and prior effects before continuing.")
                }
                if (outcome.mode == "stale_send_target" || outcome.mode == "send_pending") {
                    return sendStopped(outcome.mode == "send_pending")
                }
                if (outcome.mode == "repeat_pending") {
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "等待先前操作结果", status = "idle")
                    return ToolResult(false, "NO_PROGRESS: no new input sent. Read the screen and verify the " +
                        "previous action. Do not repeat it; use a different route only after verification.", delayedTap = true)
                }
                val dispatched = !outcome.changed && outcome.mode == "tap_dispatched"
                if (textTap != null && !outcome.changed && !dispatched && outcome.messageUpdate == null) {
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "文字点击未核实", status = "idle")
                    return ToolResult(false, "${outcome.mode}: $TEXT_TAP_RETRY")
                }
                val statusTag = if (outcome.changed) "CHANGED" else "no_ui_change"
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "已$actionZh $tapLabel ($statusTag)", status = "idle")
                val verb = when {
                    isLong -> "Long-pressed"
                    isDouble -> "Double-tapped"
                    else -> "Tapped"
                }
                // A visible marker can disappear immediately and the underlying
                // canvas can still change again. Never replay the accepted tap.
                val marker = !isDouble && !isLong && (outcome.changed || dispatched) &&
                    (targetItem?.visual as? SkydiveGridTargets.Cell)?.target?.kind == SkydiveVisualGrid.Kind.MARKER
                fun markerSurface() = canAct() && vd.aliveCached && !vd.isSecureProtected &&
                    vd.topPackage().trim() == livePkg && quickWindowSig(displayId) == liveWindow
                val settledGrid = if (marker) {
                    if (!markerSurface()) return expiredScreen()
                    val grid = observeMarkerFrames(
                        now = SystemClock::uptimeMillis,
                        read = { if (canAct() && vd.aliveCached && !vd.isSecureProtected) vd.chatFrame() else null },
                        wait = { awaitControlFrame(vd, it) },
                    )
                    if (!markerSurface()) return expiredScreen()
                    grid ?: return movingMarker(vd)
                } else null
                val reply = buildActionReply(
                    vd = vd,
                    header = (if (dispatched) "Tap accepted by Android. Effect pending, observe without tapping again. " else "") +
                        "$verb $tapLabel @($nx,$ny) via ${outcome.mode} -> $statusTag (${outcome.elapsedMs}ms, diff=${outcome.diffCells})",
                    changed = outcome.changed,
                    attachPostScreen = attachPostScreen || marker,
                    forceVisualOnNoChange = !outcome.changed,
                    allowImage = allowImage,
                    beforeGrid = tapBeforeGrid,
                    expectSpec = expectSpec,
                    delayedTap = dispatched,
                    canvasInput = !marker && targetItem?.role == "ocr" && !isDouble && !isLong,
                    batchTap = if (!standalone && textTap != null && expectSpec?.hasTextAssertion == true)
                        BatchTap(textTap, checkNotNull(preflight)) else null,
                    messageUpdate = outcome.messageUpdate,
                    navigationTarget = targetItem?.takeIf {
                        outcome.changed && !isLong && !isDouble && outcome.messageUpdate == null && it.ny >= 820
                    },
                )
                if (settledGrid != null) {
                    if (!markerSurface()) return expiredScreen()
                    // Recognition and image encoding can outlive the observed
                    // frame. Withhold both the tree and the image on any drift.
                    val bound = lastObsByDisplay[displayId]
                    if (bound == null || bound.pkg != livePkg || bound.windowSig != liveWindow ||
                        bound.width != vd.inputWidth || bound.height != vd.inputHeight ||
                        !markerReceiptCurrent(settledGrid, bound.lumaGrid, vd.chatFrame().grid))
                        return movingMarker(vd)
                }
                reply
            }

            "type_text" -> {
                val text = (args["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                if (text.isEmpty()) return ToolResult(false, "type_text requires non-empty 'text'.")
                val elemId = args.intOrNull("element") ?: args.intOrNull("id")
                val submit = args.boolOrNull("submit") == true
                val clear = args.boolOrNull("clear") != false
                val expectedStateId = args.str("expected_state").ifEmpty { args.str("state_id") }
                val expectedPkg = args.str("expected_pkg")
                val zoomId = args.str("zoom_id")
                val zoomMapping = if (zoomId.isNotEmpty()) {
                    if (elemId != null) return ToolResult(false, "Use zoom coordinates or element, not both.")
                    zoomsById[zoomId]?.takeIf {
                        it.displayId == displayId && currentCrop(vd, it.sourceStateId)
                    } ?: return ToolResult(false, "zoom_id='$zoomId' 已过期或不存在，请先对最新画面调用 zoom。")
                } else null
                if (expectedStateId.isNotEmpty() || expectedPkg.isNotEmpty() || zoomMapping != null || elemId != null) {
                    checkFreshnessAbort(
                        vd = vd,
                        op = op,
                        expectedPkg = expectedPkg.ifEmpty { zoomMapping?.sourcePkg.orEmpty() },
                        expectedStateId = expectedStateId.ifEmpty { zoomMapping?.sourceStateId.orEmpty() },
                        preflight = preflight,
                        canShare = ::canAct,
                        pinnedObs = when {
                            zoomMapping != null -> obsByStateId[zoomMapping.sourceStateId]
                            expectedStateId.isNotEmpty() -> obsByStateId[expectedStateId]
                            else -> null
                        },
                        strictDrift = expectedStateId.isNotEmpty() || zoomMapping != null || elemId != null,
                        allowImage = allowImage,
                    )?.let { return it }
                }
                val targetItem = if (elemId != null) {
                    lastItemsByDisplay[displayId].orEmpty().firstOrNull { it.id == elemId }
                        ?: return ToolResult(false, "STALE_SCREEN: unknown editor [$elemId]. Read the screen again.")
                } else null
                val rawFocusCoords = if (zoomMapping != null) {
                    val zx = args.intOrNull("zx") ?: args.intOrNull("nx") ?: args.intOrNull("x")
                    val zy = args.intOrNull("zy") ?: args.intOrNull("ny") ?: args.intOrNull("y")
                    if (zx == null || zy == null || zx !in 0..1000 || zy !in 0..1000)
                        return ToolResult(false, "type_text requires valid zoom coordinates.")
                    NocaVisualGrounder.mapZoomNormToScreenNorm(zoomMapping, zx, zy)
                } else {
                    val rx = args.intOrNull("nx") ?: args.intOrNull("x")
                    val ry = args.intOrNull("ny") ?: args.intOrNull("y")
                    if (rx != null && ry != null) rx.coerceIn(0, 999) to ry.coerceIn(0, 999) else null
                }
                val rawNx = rawFocusCoords?.first
                val rawNy = rawFocusCoords?.second

                if (elemId != null && targetItem == null) return ToolResult(false, "type_text: stale element")
                if (targetItem?.isPassword == true) return ToolResult(false, "type_text: protected editor")
                val focusX = targetItem?.nx ?: rawNx
                val focusY = targetItem?.ny ?: rawNy
                fun editorCurrent() = canAct() && (zoomMapping == null ||
                    zoomMapping.sourcePkg == vd.topPackage().trim() && zoomMapping.sourceWindowSig == quickWindowSig(displayId))
                var resolvedEditor: UiItem? = null
                if (targetItem?.focused != true && focusX != null && focusY != null) {
                    val focusResult = performVerifiedTap(vd, focusX, focusY, label = "聚焦输入框",
                        boundTarget = targetItem, focusOnly = true, zoom = zoomMapping, canAct = ::canAct)
                    if (!focusResult.changed && focusResult.mode != "no_ui_change" && focusResult.mode != "already_focused") {
                        return ToolResult(false, "type_text: "+ focusResult.mode)
                    }
                }
                if (focusX != null && focusY != null) {
                    val focusedOrDirect = ensureTargetEditorFocused(vd, targetItem, focusX, focusY, ::editorCurrent, allowNudge = zoomMapping == null)
                    if (focusedOrDirect == null || focusedOrDirect.isPassword) {
                        return ToolResult(false, "type_text: focused editor could not be matched to target")
                    }
                    resolvedEditor = focusedOrDirect
                }
                if (!editorCurrent()) return ToolResult(false, "type_text: screen unavailable")

                val (beforeHash, beforeGrid) = vd.captureLumaBaseline()
                val beforeWin = quickWindowSig(displayId)
                val hudX = targetItem?.nx?.toFloat() ?: rawNx?.toFloat() ?: -1f
                val hudY = targetItem?.ny?.toFloat() ?: rawNy?.toFloat() ?: -1f
                SkydiveVirtualHud.emitType(displayId, hudX, hudY, text)
                vd.boostPreview(2_400L)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "Skydive 输入文字…", status = "running", logLine = "type: ${text.length} chars")

                val targetEditorQuery = resolvedEditor?.resId?.takeIf { it.isNotBlank() }
                    ?: targetItem?.takeIf { it.editable }?.resId?.takeIf { it.isNotBlank() }
                // Geometry is available without another full accessibility walk.
                // performVerifiedText still reads the live editor under the input lock.
                val targetPxX = focusX?.let { ((it / 999.0) * (vd.inputWidth - 1).coerceAtLeast(1)).roundToInt() }
                val targetPxY = focusY?.let { ((it / 999.0) * (vd.inputHeight - 1).coerceAtLeast(1)).roundToInt() }
                val edit = if (!submit && zoomMapping == null && beforeWin.isNotBlank() &&
                    expectSpec?.regionChanged == null && preflight != null
                ) SkydiveReceipt.edit(preflight, resolvedEditor ?: targetItem, text, clear) else null
                val sequenceBeforeWrite = vd.frameSequence.value
                val write = performVerifiedText(
                    vd = vd,
                    text = text,
                    clear = clear,
                    canAct = ::editorCurrent,
                    targetEditorQuery = targetEditorQuery,
                    targetPxX = targetPxX,
                    targetPxY = targetPxY,
                    targetItem = resolvedEditor ?: targetItem,
                    focusX = focusX,
                    focusY = focusY,
                )
                val typedOk = write.changed
                val method = write.mode
                var submitNote = ""
                var messageUpdate: SkydiveFeedback.Update? = null
                var submitAlreadySettled = false
                var submitElapsedMs = 0L
                if (submit && typedOk && editorCurrent() && beforeWin == quickWindowSig(displayId)) {
                    val (subHash, subGrid) = vd.captureLumaBaseline()
                    val subWin = quickWindowSig(displayId)
                    val subEpoch = vd.frameEpoch
                    val subScreen = readScreenTree(vd, recordState = false, refreshNodes = true, needStructure = false)
                    val send = subScreen.items.any(SkydiveFeedback::sendControl)
                    if (!SkydiveFeedback.sameSurface(editorCurrent(), subEpoch, vd.frameEpoch, subWin, quickWindowSig(displayId)) ||
                        subScreen.pkg != vd.topPackage().trim()) return expiredScreen()
                    if (send) {
                        // A multiline composer can interpret ENTER as a newline. Use the
                        // exact visible action once, and never fall back after a refusal.
                        val actual = SkydiveFeedback.draft(subScreen.items)
                        val expected = text.trim().replace('\n', ' ')
                        val prior = resolvedEditor ?: targetItem
                        if (actual == null || expected.isEmpty() ||
                            (if (clear) actual != expected else prior == null ||
                                actual != (prior.label + text).trim().replace('\n', ' '))) {
                            restoreDisplay0FocusAfterSkydiveOp(displayId)
                            return sendStopped(false)
                        }
                        val sent = sendFrom(subScreen, subWin, subScreen.items)
                        restoreDisplay0FocusAfterSkydiveOp(displayId)
                        messageUpdate = sent.messageUpdate ?: return sendStopped(sent.mode == "send_pending")
                        submitNote = sent.mode
                        submitElapsedMs = sent.elapsedMs
                        submitAlreadySettled = true
                    } else {
                        val ime = tryImeEnterViaAccessibility(displayId)
                        if (ime != CliSingleInput.UNSUPPORTED) {
                            submitNote = if (ime == CliSingleInput.ACCEPTED) "ime_enter" else "ime_pending"
                        } else {
                            if (!editorCurrent()) return expiredScreen()
                            vd.injectKey(KeyEvent.KEYCODE_ENTER)
                            submitNote = "key_enter"
                        }
                        val subSettle = vd.skydiveSettle(
                            beforeHash = subHash,
                            beforeGrid = subGrid,
                            beforeWindowSig = subWin,
                            minWaitMs = 45L,
                            quietWindowMs = 60L,
                            maxWaitMs = 300L,
                            windowSigProvider = { quickWindowSig(displayId) },
                        )
                        submitElapsedMs = subSettle.elapsedMs
                        // Many Chinese super-apps (Douyin, Taobao, WeChat) ignore KEYCODE_ENTER and require tapping "搜索"/"发送".
                        if (!subSettle.changed && ime != CliSingleInput.UNCERTAIN) {
                            val liveRead = readScreenTree(vd)
                            val submitBtn = findAutoSubmitButton(liveRead.items, targetItem)
                            if (submitBtn != null && SkydiveActionPolicy.allowsReplay(submitBtn.label, false, false) &&
                                beforeWin == quickWindowSig(displayId) && editorCurrent()) {
                                val btnOut = performVerifiedTap(vd, submitBtn.nx, submitBtn.ny, label = submitBtn.label, canAct = ::editorCurrent)
                                submitNote = "auto_btn(${submitBtn.label})"
                                submitAlreadySettled = btnOut.changed
                                submitElapsedMs += btnOut.elapsedMs
                            }
                        } else {
                            submitAlreadySettled = subSettle.settled
                        }
                    }
                }
                val settle = if (submitAlreadySettled) {
                    SkydiveFrameGrid.SettleResult(true, true, submitElapsedMs, 2, 0L, false)
                } else {
                    vd.skydiveSettle(
                        beforeHash = beforeHash,
                        beforeGrid = beforeGrid,
                        beforeWindowSig = beforeWin,
                        minWaitMs = if (typedOk && edit != null) 16L else 30L,
                        quietWindowMs = 55L,
                        maxWaitMs = if (submit) 460L else 280L,
                        windowSigProvider = { quickWindowSig(displayId) },
                        sequenceBeforeDispatch = sequenceBeforeWrite,
                        expectedTransition = if (!typedOk || edit == null || write.mode == "already_present") null else ({
                            fun current() = editorCurrent() && vd.aliveCached && !vd.isSecureProtected &&
                                beforeWin == quickWindowSig(displayId)
                            current() && edit.observed(readScreenTree(vd, recordState = false, refreshNodes = true)) &&
                                current()
                        }),
                    )
                }
                restoreDisplay0FocusAfterSkydiveOp(displayId)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, if (typedOk) "已输入文字" else "未能确认输入内容", status = "idle")
                val typedReply = buildActionReply(
                    vd = vd,
                    header = if (typedOk) "Typed ${text.length} chars via $method (submit=$submit${if (submitNote.isNotEmpty()) "/$submitNote" else ""}, ok=true, ${settle.elapsedMs}ms)"
                        else "Input unverified ($method). No submit. Read the editor before continuing. Do not repeat the write.",
                    changed = typedOk,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = !typedOk,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                    messageUpdate = messageUpdate,
                )
                if (typedOk) typedReply else typedReply.copy(ok = false)
            }

            "scroll" -> {
                val dir = args.str("direction").lowercase(Locale.ROOT).ifEmpty { "down" }
                val amount = args.str("amount").lowercase(Locale.ROOT).ifEmpty { "normal" }
                val span = when (amount) {
                    "small" -> 260
                    "large" -> 520
                    else -> 400
                }
                // Skydive safe-padded interior strokes (strictly within 22%..78% so edge back/home gestures never fire!)
                val (x1, y1, x2, y2) = when (dir) {
                    "down" -> arrayOf(500, (500 + span / 2).coerceAtMost(780), 500, (500 - span / 2).coerceAtLeast(220))
                    "up" -> arrayOf(500, (500 - span / 2).coerceAtLeast(220), 500, (500 + span / 2).coerceAtMost(780))
                    "left" -> arrayOf((500 + span / 2).coerceAtMost(820), 500, (500 - span / 2).coerceAtLeast(180), 500)
                    "right" -> arrayOf((500 - span / 2).coerceAtLeast(180), 500, (500 + span / 2).coerceAtMost(820), 500)
                    else -> return ToolResult(false, "scroll direction must be down|up|left|right (got '$dir').")
                }
                val durMs = SolAntiFlingSwipe.scrollDurationMs(span)
                val (_, beforeGrid) = vd.captureLumaBaseline()
                SkydiveVirtualHud.emitSwipe(displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durMs + SolAntiFlingSwipe.SCROLL_TAIL_MS, "滚动 $dir")
                vd.boostPreview(2_400L)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "Skydive 滚动 ($dir)", status = "running")
                val settle = performVerifiedSwipe(vd, x1, y1, x2, y2, durMs, standardScroll = true, canAct = ::canAct)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, if (settle.changed) "已滚动 ($dir)" else "页面未滚动", status = "idle")
                restoreDisplay0FocusAfterSkydiveOp(displayId)
                buildActionReply(
                    vd = vd,
                    header = "$op via ${settle.mode} -> ${if (settle.changed) "CHANGED" else "no_ui_change"} (${settle.elapsedMs}ms)",
                    changed = settle.changed,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = true,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "swipe" -> {
                val x1 = (args.intOrNull("nx1") ?: args.intOrNull("x1") ?: return ToolResult(false, "swipe requires nx1, ny1, nx2, ny2")).coerceIn(0, 999)
                val y1 = (args.intOrNull("ny1") ?: args.intOrNull("y1") ?: return ToolResult(false, "swipe requires nx1, ny1, nx2, ny2")).coerceIn(0, 999)
                val x2 = (args.intOrNull("nx2") ?: args.intOrNull("x2") ?: return ToolResult(false, "swipe requires nx1, ny1, nx2, ny2")).coerceIn(0, 999)
                val y2 = (args.intOrNull("ny2") ?: args.intOrNull("y2") ?: return ToolResult(false, "swipe requires nx1, ny1, nx2, ny2")).coerceIn(0, 999)
                val durMs = (args.intOrNull("duration_ms")?.toLong() ?: 280L).coerceIn(80L, 2_000L)
                val (_, beforeGrid) = vd.captureLumaBaseline()
                SkydiveVirtualHud.emitSwipe(displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durMs, "滑动")
                vd.boostPreview(2_400L)
                val settle = performVerifiedSwipe(vd, x1, y1, x2, y2, durMs, canAct = ::canAct)
                restoreDisplay0FocusAfterSkydiveOp(displayId)
                buildActionReply(
                    vd = vd,
                    header = "$op via ${settle.mode} -> ${if (settle.changed) "CHANGED" else "no_ui_change"} (${settle.elapsedMs}ms)",
                    changed = settle.changed,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = true,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "path_drag" -> {
                val pts = parseNormalizedPoints(args["points"])
                if (pts.size < 2) {
                    return ToolResult(false, "path_drag requires 'points' with at least 2 normalized [x,y] pairs in 0..999.")
                }
                val durMs = (args.intOrNull("duration_ms")?.toLong() ?: 520L).coerceIn(140L, 3_000L)
                val holdMs = (args.intOrNull("hold_ms")?.toLong() ?: 0L).coerceIn(0L, 1_500L)
                val (_, beforeGrid) = vd.captureLumaBaseline()
                val flat = FloatArray(pts.size * 2) { i ->
                    val p = pts[i / 2]
                    if (i % 2 == 0) p.first.toFloat() else p.second.toFloat()
                }
                SkydiveVirtualHud.emitPolyline(displayId, flat, colorArgb = 0xFF5A8CFFL, label = "路径拖动", durationMs = max(1_400L, durMs + 800L))
                vd.boostPreview(2_800L)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "Skydive 连续路径拖动 (${pts.size}点)", status = "running")
                val settle = performVerifiedSwipe(vd, pts.first().first, pts.first().second, pts.last().first, pts.last().second,
                    durMs, path = pts, holdMs = holdMs, canAct = ::canAct)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, if (settle.changed) "已完成路径拖动" else "页面未变化", status = "idle")
                restoreDisplay0FocusAfterSkydiveOp(displayId)
                buildActionReply(
                    vd = vd,
                    header = "$op via ${settle.mode} -> ${if (settle.changed) "CHANGED" else "no_ui_change"} (${settle.elapsedMs}ms)",
                    changed = settle.changed,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = true,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "pinch" -> {
                val cx = (args.intOrNull("nx") ?: args.intOrNull("x") ?: 500).coerceIn(100, 900)
                val cy = (args.intOrNull("ny") ?: args.intOrNull("y") ?: 500).coerceIn(100, 900)
                val scale = ((args["scale"] as? JsonPrimitive)?.content?.toFloatOrNull() ?: 1.6f).coerceIn(0.25f, 4.0f)
                val durMs = (args.intOrNull("duration_ms")?.toLong() ?: 320L).coerceIn(160L, 2_000L)
                val (beforeHash, beforeGrid) = vd.captureLumaBaseline()
                val beforeWin = quickWindowSig(displayId)
                SkydiveVirtualHud.emitPinch(displayId, cx.toFloat(), cy.toFloat(), scale, durMs)
                vd.boostPreview(2_400L)
                app.vscreenPool.updateSkydiveSlotProgress(slotId, if (scale >= 1f) "Skydive 放大" else "Skydive 缩小", status = "running")
                if (!canAct()) return expiredScreen()
                val ok = vd.injectPinchNorm(cx, cy, scale, durMs)
                val settle = vd.skydiveSettle(
                    beforeHash = beforeHash,
                    beforeGrid = beforeGrid,
                    beforeWindowSig = beforeWin,
                    minWaitMs = 55L,
                    quietWindowMs = 85L,
                    maxWaitMs = 600L,
                    windowSigProvider = { quickWindowSig(displayId) },
                )
                app.vscreenPool.updateSkydiveSlotProgress(slotId, "已缩放", status = "idle")
                buildActionReply(
                    vd = vd,
                    header = "Pinched @($cx,$cy) scale=${"%.2f".format(Locale.US, scale)} (ok=$ok, changed=${settle.changed}, ${settle.elapsedMs}ms)",
                    changed = settle.changed || ok,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = false,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "press" -> {
                val keyName = args.str("key").lowercase(Locale.ROOT).ifEmpty { "back" }
                val (beforeHash, beforeGrid) = vd.captureLumaBaseline()
                val beforeWin = quickWindowSig(displayId)
                vd.boostPreview(2_200L)
                val pressEpoch = vd.frameEpoch
                val chat = if (keyName in setOf("send", "enter", "return")) {
                    readScreenTree(vd, recordState = false, refreshNodes = true, needStructure = false)
                        .takeIf { keyName == "send" || it.items.any(SkydiveFeedback::sendControl) }
                } else null
                if (!SkydiveFeedback.sameSurface(canAct(), pressEpoch, vd.frameEpoch, beforeWin, quickWindowSig(displayId)) ||
                    chat != null && chat.pkg != vd.topPackage().trim()) return expiredScreen()
                val pressStart = SystemClock.uptimeMillis()
                val chatKey = chat?.let { SkydiveTapProgress.sendKey(it, beforeWin) }
                if (chatKey != null && progress.blocksSend(chatKey, pressStart)) return sendStopped(true)
                if (keyName == "send" && chat != null && chat.items.any(SkydiveFeedback::sendControl)) {
                    val sent = sendFrom(chat, beforeWin, lastItemsByDisplay[displayId].orEmpty())
                    restoreDisplay0FocusAfterSkydiveOp(displayId)
                    val update = sent.messageUpdate ?: return sendStopped(sent.mode == "send_pending")
                    return buildActionReply(vd, "Pressed send via verified control", update == SkydiveFeedback.Update.VISIBLE,
                        attachPostScreen, true, allowImage, beforeGrid, expectSpec, messageUpdate = update)
                }
                val ok = when (keyName) {
                    "clear" -> vd.clearFocusedText()
                    "search", "send", "go", "done" -> {
                        val ime = tryImeEnterViaAccessibility(displayId)
                        if (ime != CliSingleInput.UNSUPPORTED) {
                            restoreDisplay0FocusAfterSkydiveOp(displayId)
                            ime == CliSingleInput.ACCEPTED
                        } else {
                            if (!canAct()) return expiredScreen()
                            vd.injectKey(if (keyName == "search") KeyEvent.KEYCODE_SEARCH else KeyEvent.KEYCODE_ENTER)
                        }
                    }
                    "home" -> displayId > 0 && canAct() && vd.startComponent(VirtualLaunchIsolation.HOME)
                    "select_all" -> tryEditorClipboardAction(displayId, "select_all")
                    "copy" -> tryEditorClipboardAction(displayId, "copy")
                    "paste" -> tryEditorClipboardAction(displayId, "paste")
                    else -> {
                        val keyCode = when (keyName) {
                            "back", "esc", "escape" -> KeyEvent.KEYCODE_BACK
                            "recents", "app_switch" -> KeyEvent.KEYCODE_APP_SWITCH
                            "enter", "return" -> KeyEvent.KEYCODE_ENTER
                            "delete", "backspace" -> KeyEvent.KEYCODE_DEL
                            "tab" -> KeyEvent.KEYCODE_TAB
                            "up" -> KeyEvent.KEYCODE_DPAD_UP
                            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                            else -> return ToolResult(false, "press supports back|home|recents|enter|search|send|delete|clear|tab|select_all|copy|paste|up|down|left|right (got '$keyName').")
                        }
                        vd.injectKey(keyCode)
                    }
                }
                if (keyName == "home" && !ok) {
                    return ToolResult(false, "HOME_UNVERIFIED: virtual home was not verified on this display. Do not retry blindly.")
                }
                if (chat != null && chatKey != null) {
                    progress.dispatched(chatKey, pressStart)
                    val update = observeSend(vd, chat, beforeWin, pressEpoch, pressStart, ::canAct)
                    progress.observed(update)
                    return buildActionReply(vd, "Pressed $keyName (ok=$ok)", update == SkydiveFeedback.Update.VISIBLE,
                        attachPostScreen, true, allowImage, beforeGrid, expectSpec, messageUpdate = update)
                }
                val settle = vd.skydiveSettle(
                    beforeHash = beforeHash,
                    beforeGrid = beforeGrid,
                    beforeWindowSig = beforeWin,
                    minWaitMs = 45L,
                    quietWindowMs = 85L,
                    maxWaitMs = 550L,
                    windowSigProvider = { quickWindowSig(displayId) },
                )
                if (keyName == "home") {
                    // An accepted start can precede composition by several frames.
                    // Wait only for observation. Never inject HOME or restart on timeout.
                    val until = SystemClock.uptimeMillis() + 720L
                    while (true) {
                        if (!canAct() || !vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                        val seen = vd.frameSequence.value
                        val root = runCatching { SolOsAccessibilityService.instance?.rootOnDisplay(displayId) }.getOrNull()
                        val windowPkg = try { root?.packageName?.toString().orEmpty() } finally {
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root?.recycle()
                        }
                        val pkg = VirtualLaunchIsolation.HOME_PACKAGE
                        if (vd.frameEpoch > pressEpoch && (windowPkg.isEmpty() || windowPkg == pkg) &&
                            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE &&
                            vd.topPackage().trim() == pkg) break
                        val remaining = until - SystemClock.uptimeMillis()
                        if (remaining <= 0L) return ToolResult(false, "HOME_UNVERIFIED: virtual home is not in front.")
                        vd.requestImmediateFrame()
                        awaitControlFrame(vd, remaining, seen)
                    }
                    if (!canAct()) return expiredScreen()
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "已打开虚拟桌面",
                        appPkg = VirtualLaunchIsolation.HOME_PACKAGE, status = "idle")
                }
                buildActionReply(
                    vd = vd,
                    header = "Pressed $keyName (ok=$ok, changed=${settle.changed}, ${settle.elapsedMs}ms)",
                    changed = settle.changed,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = false,
                    allowImage = allowImage,
                    beforeGrid = beforeGrid,
                    expectSpec = expectSpec,
                )
            }

            "wait_for" -> {
                val wantText = args.str("text")
                val wantGone = args.str("gone")
                val wantApp = args.str("app")
                val timeoutMs = (args.intOrNull("timeout_ms")?.toLong() ?: 4_000L).coerceIn(200L, 12_000L)
                val start = SystemClock.uptimeMillis()
                var matched = false
                if (wantText.isEmpty() && wantGone.isEmpty() && wantApp.isEmpty()) {
                    val (h, g) = vd.captureLumaBaseline()
                    val r = vd.skydiveSettle(h, g, quickWindowSig(displayId), 60L, 120L, min(timeoutMs, 2_000L),
                        windowSigProvider = { quickWindowSig(displayId) })
                    matched = r.settled
                } else {
                    val targetPkg = if (wantApp.isNotEmpty()) resolveAppPackage(wantApp)?.first ?: wantApp else ""
                    var frameProbeAt = start
                    var refresh = false
                    while (SystemClock.uptimeMillis() - start < timeoutMs && vd.aliveCached) {
                        if (!canAct() || vd.isSecureProtected) return expiredScreen()
                        val readAt = SystemClock.uptimeMillis()
                        val seen = vd.frameSequence.value
                        val read = readScreenTree(vd, recordState = false, refreshNodes = refresh)
                        val hasText = wantText.isEmpty() || read.items.any {
                            it.label.contains(wantText, ignoreCase = true) || it.hint.contains(wantText, ignoreCase = true)
                        }
                        val isGone = wantGone.isEmpty() || read.items.isNotEmpty() && read.items.none {
                            it.label.contains(wantGone, ignoreCase = true) || it.hint.contains(wantGone, ignoreCase = true)
                        }
                        val appOk = targetPkg.isEmpty() || read.pkg.equals(targetPkg, ignoreCase = true)
                        if (hasText && isGone && appOk) {
                            matched = true
                            break
                        }
                        val remaining = timeoutMs - (SystemClock.uptimeMillis() - start)
                        if (remaining <= 0L) break
                        // One extra frame-driven probe per fallback period. Continuous
                        // video must not turn wait_for into 144 full tree walks per second.
                        refresh = SkydiveFeedback.awaitContentHint(
                            vd.frameSequence, seen, remaining, readAt >= frameProbeAt,
                            SolOsAccessibilityService.uiEvents, elapsedMs = { SystemClock.uptimeMillis() - readAt },
                        ) { event ->
                            SkydiveFeedback.wakeForEvent(displayId, targetPkg, readAt,
                                event.displayId, event.pkg, event.timestampMs)
                        }
                        if (refresh) frameProbeAt = readAt + 120L
                    }
                }
                val elapsed = SystemClock.uptimeMillis() - start
                buildActionReply(
                    vd = vd,
                    header = "wait_for matched=$matched (${elapsed}ms)",
                    changed = matched,
                    attachPostScreen = attachPostScreen,
                    forceVisualOnNoChange = false,
                    allowImage = allowImage,
                ).let { if (matched) it else it.copy(ok = false) }
            }

            "find" -> {
                val q = args.str("query").ifEmpty { args.str("text") }
                if (q.isEmpty()) return ToolResult(false, "find requires 'query'.")
                val read = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                val hits = read.items.filter {
                    it.label.contains(q, ignoreCase = true) ||
                        it.hint.contains(q, ignoreCase = true) ||
                        it.resId.contains(q, ignoreCase = true)
                }
                val body = if (hits.isEmpty()) {
                    "No visible elements matching '$q' on ${read.pkg}."
                } else {
                    buildString {
                        appendLine("Found ${hits.size} matching element(s) for '$q' on ${read.pkg}:")
                        hits.take(24).forEach { appendLine(formatItemLineStatic(it)) }
                    }
                }
                ToolResult(true, body)
            }

            "collect" -> {
                val maxScrolls = (args.intOrNull("max_scrolls") ?: 3).coerceIn(1, 6)
                val dir = args.str("direction").lowercase(Locale.ROOT).ifEmpty { "down" }
                val collected = LinkedHashSet<String>()
                var pages = 0
                for (p in 0..maxScrolls) {
                    val read = enrichWithOcrIfNeeded(vd, readScreenTree(vd))
                    if (read.items.isEmpty() || !canAct()) return ToolResult(
                        false, "SCREEN_UNVERIFIED: stopped collecting before scrolling. Partial results:\n" +
                            collected.take(160).joinToString("\n"),
                    )
                    pages++
                    for (it in read.items) {
                        val txt = it.label.ifBlank { it.hint }.trim()
                        if (txt.length >= 2) collected += txt
                    }
                    if (p == maxScrolls) break
                    val (x1, y1, x2, y2) = if (dir == "up") arrayOf(500, 300, 500, 720) else arrayOf(500, 720, 500, 300)
                    val s = performVerifiedSwipe(vd, x1, y1, x2, y2, SolAntiFlingSwipe.scrollDurationMs(420),
                        standardScroll = true, canAct = ::canAct)
                    if (!s.changed) break
                }
                ToolResult(
                    ok = true,
                    text = buildString {
                        appendLine("Collected ${collected.size} unique lines across $pages page(s):")
                        collected.take(160).forEach { appendLine("- $it") }
                    },
                )
            }

            "annotate_screen" -> {
                val x1 = (args.intOrNull("nx1") ?: 450).coerceIn(0, 1000).toFloat()
                val y1 = (args.intOrNull("ny1") ?: 450).coerceIn(0, 1000).toFloat()
                val x2 = (args.intOrNull("nx2") ?: x1.toInt()).coerceIn(0, 1000).toFloat()
                val y2 = (args.intOrNull("ny2") ?: y1.toInt()).coerceIn(0, 1000).toFloat()
                val label = args.str("label")
                val style = args.str("style").ifEmpty { "box" }
                val durMs = (args.intOrNull("duration_ms")?.toLong() ?: 3_500L).coerceIn(1_000L, 15_000L)
                SkydiveVirtualHud.emitHighlight(displayId, x1, y1, x2, y2, label, style, durMs)
                vd.boostPreview(2_000L)
                ToolResult(true, "Annotated virtual screen #$displayId ($style) '$label'")
            }

            else -> ToolResult(false, "Unsupported skydive op '$op'. Supported: list_apps, open_app, open_url, read_screen, zoom, tap, double_tap, long_press, type_text, scroll, swipe, path_drag, pinch, press, wait_for, find, collect, screenshot, annotate_screen, do_steps.")
        }
    }

    /** Re-check ownership and window between tiers. Retries always use the original display. */
    private suspend fun performVerifiedGesture(
        vd: SolVirtualDisplay,
        canAct: () -> Boolean,
        before: ScreenRead,
        allowReplay: Boolean,
        primary: suspend () -> Boolean,
        secondary: () -> Boolean,
        fallback: suspend () -> Boolean,
        names: List<String>,
        tap: Boolean = false,
        fastNavigation: Boolean = false,
        receipt: SkydiveReceipt? = null,
        focusTarget: UiItem? = null,
        singleTapResult: (() -> CliSingleInput?)? = null,
    ): SkydiveActionOutcome {
        val displayId = vd.displayId
        val window = quickWindowSig(displayId)
        val (hash, grid) = vd.captureLumaBaseline()
        val start = SystemClock.uptimeMillis()
        fun owns() = canAct() && vd.aliveCached && !vd.isSecureProtected &&
            vd.inputWidth == before.width && vd.inputHeight == before.height
        fun stillHere() = owns() && SkydiveActionPolicy.sameScreen(
            before.pkg, window, vd.topPackage().trim(), quickWindowSig(displayId),
        )
        var cells = 0
        for (tier in 0..2) {
            if (!stillHere()) return SkydiveActionOutcome(false, "stale_screen")
            var sequenceBeforeDispatch: Long? = null
            val accepted = vd.withSkydiveInputFocus {
                if (!stillHere()) return@withSkydiveInputFocus false
                if (tier == 0 && (receipt != null || focusTarget != null))
                    sequenceBeforeDispatch = vd.frameSequence.value
                when (tier) {
                    0 -> primary()
                    1 -> secondary()
                    else -> fallback()
                }
            }
            if (!tap) {
                if (!owns()) return SkydiveActionOutcome(false, "interrupted")
                if (!accepted) return SkydiveActionOutcome(false, "swipe_unconfirmed")
            }
            if (!accepted && tier == 0 && singleTapResult != null) {
                SkydiveFeedback.terminalTapResult(singleTapResult())?.let { return it }
            }
            if (!accepted && tier == 1) continue
            val quick = fastNavigation && accepted && before.items.isNotEmpty() && before.pkg.isNotEmpty()
            val probe = receipt?.takeIf { quick && tier == 0 && window.isNotBlank() }
            val focus = focusTarget?.takeIf { accepted && tier == 0 && window.isNotBlank() }
            val strict = probe != null || focus != null
            val result = vd.skydiveSettle(
                hash, grid, window, minWaitMs = if (strict) 16L else 40L, quietWindowMs = if (quick) 38L else 60L, maxWaitMs = 240L,
                windowSigProvider = { quickWindowSig(displayId) },
                sequenceBeforeDispatch = if (strict) sequenceBeforeDispatch else null,
                stillOwned = if (tap) null else ::owns,
                expectedTransition = if (!strict) null else ({
                    if (!stillHere()) false else {
                        val after = readScreenTree(vd, recordState = false, refreshNodes = true, needStructure = false)
                        val observed = probe?.observed(after)
                            ?: (focus != null && SkydiveReceipt.gainedFocus(before, after, focus))
                        observed && stillHere()
                    }
                }),
                controlsChanged = if (!quick || strict) null else ({
                    if (!owns()) false else {
                        val after = readScreenTree(vd, recordState = false, needStructure = false)
                        before.pkg == after.pkg && before.width == after.width && before.height == after.height &&
                            SkydiveFeedback.controlsChanged(before.items, after.items)
                    }
                }),
            )
            cells = max(cells, result.diffCells)
            // A successful navigation may already have invalidated the old frame epoch.
            // Report that change, but never authorize another injection against a new window.
            if (!owns()) {
                if (tap && accepted && result.windowChanged && vd.aliveCached && !vd.isSecureProtected) {
                    return SkydiveActionOutcome(true, names[tier], SystemClock.uptimeMillis() - start, cells)
                }
                return SkydiveActionOutcome(false, "interrupted")
            }
            val visualChange = !shouldEscalateZeroReaction(
                result.changed, result.diffCells, hash, result.finalHash, result.windowChanged,
            )
            // A focus, tiny switch, selection or label update can miss all 64 luma sample points.
            val semanticChange = if (visualChange) false else {
                val after = readScreenTree(vd, recordState = false)
                !SkydiveActionPolicy.sameScreen(before.pkg, window, after.pkg, quickWindowSig(displayId)) ||
                    (before.items.isNotEmpty() && after.items.isNotEmpty() &&
                        (before.structureSig != after.structureSig || before.items != after.items))
            }
            if (visualChange || semanticChange) {
                if (!accepted) return SkydiveActionOutcome(false, "stale_screen")
                return SkydiveActionOutcome(true, names[tier], SystemClock.uptimeMillis() - start, cells)
            }
            // A dispatched tap may arm a timer or start a request. A quiet screen
            // is not a reason to issue the same input through another backend.
            if (tap && accepted) return SkydiveActionOutcome(
                false, "tap_dispatched", SystemClock.uptimeMillis() - start, cells)
            if (!allowReplay) break
        }
        return SkydiveActionOutcome(false, "no_ui_change", SystemClock.uptimeMillis() - start, cells)
    }

    private fun dispatchVerifiedNode(
        vd: SolVirtualDisplay, before: ScreenRead, window: String, target: UiItem,
        px: Int, py: Int, draft: String?, canAct: () -> Boolean,
    ): CliSingleInput {
        val id = before.displayId
        val epoch = vd.frameEpoch
        fun current() = id > 0 && vd.displayId == id && vd.aliveCached && !vd.isSecureProtected &&
            before.width == vd.inputWidth && before.height == vd.inputHeight &&
            before.pkg.isNotBlank() && vd.topPackage().trim() == before.pkg && window.isNotBlank() &&
            SkydiveFeedback.sameSurface(canAct(), epoch, vd.frameEpoch, window, quickWindowSig(id))
        if (Build.VERSION.SDK_INT < 30 || !current()) return CliSingleInput.BLOCKED
        val service = SolOsAccessibilityService.instance ?: return CliSingleInput.BLOCKED
        val roots = runCatching { service.allAppRootsOnDisplay(id) }.getOrNull() ?: return CliSingleInput.BLOCKED
        return try {
            val root = roots.singleOrNull() ?: return CliSingleInput.BLOCKED
            val result = if (draft == null) {
                LiveControlProof.click(root, before.pkg, target.label, target.resId, null, px, py, ::current)
            } else {
                ChatSendProof.click(root, before.pkg, target.label, target.resId, draft, px, py, ::current)
            }
            when (result) {
                true -> CliSingleInput.ACCEPTED
                false -> CliSingleInput.UNCERTAIN
                null -> CliSingleInput.BLOCKED
            }
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                roots.forEach { runCatching { it.recycle() } }
            }
        }
    }

    /** Follow one dispatch on the original conversation only. A cleared editor, a tap
     * ripple or an accepted IPC reply is not evidence of a new message. */
    private suspend fun observeSend(
        vd: SolVirtualDisplay, before: ScreenRead, window: String, epoch: Long, start: Long,
        canAct: () -> Boolean,
    ): SkydiveFeedback.Update {
        fun current() = vd.aliveCached && !vd.isSecureProtected &&
            vd.inputWidth == before.width && vd.inputHeight == before.height &&
            SkydiveFeedback.sameSurface(canAct(), epoch, vd.frameEpoch, window, quickWindowSig(vd.displayId))
        if (!current() || before.pkg.isBlank()) return SkydiveFeedback.Update.INTERRUPTED
        vd.requestImmediateFrame()
        var seq = vd.frameSequence.value
        var lastRefresh = -1L
        var firstCheck = true
        val result = SkydiveFeedback.awaitMessage(
            SkydiveFeedback.Message(before.items), maxOf(start, SystemClock.uptimeMillis()) + 1_500L, SystemClock::uptimeMillis, ::current,
            read = {
                val next = vd.frameSequence.value
                val now = SystemClock.uptimeMillis()
                val refresh = lastRefresh < 0L || next != seq || now - lastRefresh >= 140L
                if (refresh) lastRefresh = now
                seq = next
                readScreenTree(vd, recordState = false, refreshNodes = refresh,
                    needStructure = false, freshShell = refresh)
                    .takeIf { SkydiveFeedback.sameMessageSurface(before, it, window) }?.items
            },
            wait = { ms ->
                // The first bubble often appears within one refresh. Keep the
                // slower scan rate for animations and delayed server receipts.
                SkydiveFeedback.waitForPulse(vd.frameSequence, seq, ms, if (firstCheck) 8L else 28L)
                firstCheck = false
            },
        )
        // The accessibility event can precede composition by a frame. Wake the preview
        // and give it a short head start before the optional image/OCR capture.
        if (result == SkydiveFeedback.Update.INTERRUPTED || !current()) return SkydiveFeedback.Update.INTERRUPTED
        vd.requestImmediateFrame()
        if (result != SkydiveFeedback.Update.PENDING && vd.frameSequence.value == seq) {
            withTimeoutOrNull(32L) { vd.frameSequence.first { it != seq } }
        }
        return if (current() && vd.topPackage().trim() == before.pkg) result else SkydiveFeedback.Update.INTERRUPTED
    }

    private suspend fun awaitControlFrame(
        vd: SolVirtualDisplay, remaining: Long, seen: Long = vd.frameSequence.value,
    ) {
        // Wake on a new frame instead of sleeping through two or three updates.
        // This only schedules a fresh read. Surface, geometry and action proofs
        // below remain mandatory even after a timeout or an unrelated animation.
        SkydiveFeedback.awaitNextFrame(vd.frameSequence, remaining, seen)
    }

    internal suspend fun performVerifiedTap(
        vd: SolVirtualDisplay,
        nx: Int,
        ny: Int,
        longPress: Boolean = false,
        clicks: Int = 1,
        label: String = "点击",
        longPressMs: Long = 750L,
        confirmed: Boolean = false,
        textTap: TextTap? = null,
        boundTarget: UiItem? = null,
        focusOnly: Boolean = false,
        progress: SkydiveTapProgress.Session? = null,
        tapVisual: Long? = null,
        composer: List<UiItem>? = null,
        zoom: NocaVisualGrounder.ZoomMapping? = null,
        expectation: NocaStepExpectation.Spec? = null,
        canAct: () -> Boolean,
    ): SkydiveActionOutcome {
        val id = vd.displayId
        if (id <= 0 || nx !in 0..999 || ny !in 0..999 || !canAct() || vd.isSecureProtected || !vd.aliveCached) {
            return SkydiveActionOutcome(false, "unavailable")
        }
        val window = quickWindowSig(id)
        val pinnedItems = composer ?: lastItemsByDisplay[id].orEmpty()
        val startedReading = SystemClock.uptimeMillis()
        var seenEditorFrame = vd.frameSequence.value
        val initial = readScreenTree(vd, recordState = false,
            refreshNodes = focusOnly || boundTarget?.let(SkydiveFeedback::sendControl) == true || SkydiveFeedback.sendLabel(label))
        // Refresh only the observation, never the action or requested point.
        // Do not wait on a stable replacement button or retarget another editor.
        val before = if (boundTarget != null && SkydiveFeedback.sendControl(boundTarget) &&
            SkydiveFeedback.slidingEditor(initial.items)) {
            var latest = initial
            val until = SystemClock.uptimeMillis() + 235L
            val epoch = vd.frameEpoch
            while (SkydiveFeedback.slidingEditor(latest.items)) {
                val remaining = until - SystemClock.uptimeMillis()
                if (remaining <= 0L) return SkydiveActionOutcome(false, "stale_send_target")
                awaitControlFrame(vd, remaining, seenEditorFrame)
                if (!vd.aliveCached || vd.isSecureProtected || initial.pkg.isBlank() ||
                    !SkydiveFeedback.sameSurface(canAct(), epoch, vd.frameEpoch, window, quickWindowSig(id))) {
                    return SkydiveActionOutcome(false, "stale_send_target")
                }
                seenEditorFrame = vd.frameSequence.value
                latest = readScreenTree(vd, recordState = false, refreshNodes = true)
                if (initial.pkg != latest.pkg || initial.width != latest.width || initial.height != latest.height ||
                    initial.items.filter { it.editable }.map { it.resId to it.label } !=
                    latest.items.filter { it.editable }.map { it.resId to it.label }) {
                    return SkydiveActionOutcome(false, "stale_send_target")
                }
            }
            latest
        } else initial
        val px = ((nx / 999.0) * (before.width - 1)).roundToInt()
        val py = ((ny / 999.0) * (before.height - 1)).roundToInt()
        val hits = before.items.filter { px in it.leftPx until it.rightPx && py in it.topPx until it.bottomPx }
        if (focusOnly && !SkydiveFeedback.canFocus(hits, boundTarget, nx, ny)) {
            return SkydiveActionOutcome(false, "protected_editor_target")
        }
        val ambiguous = !focusOnly && boundTarget != null && boundTarget.clickable && boundTarget.role != "ocr" &&
            !SkydiveFeedback.sendControl(boundTarget) && !SkydiveFeedback.sameHit(boundTarget, hits)
        // A unique ordinary hit stays on the direct path. Only ambiguous
        // hits need a second pass to establish native parentage.
        val canCheckTree = !focusOnly && !longPress && clicks == 1 && zoom == null && textTap == null
        val linked = if (ambiguous && canCheckTree) SkydiveFeedback.wrappedTarget(hits, boundTarget) else null
        if (ambiguous && linked == null) {
            // This particular failure always precedes all input. A generic
            // stale_screen can also mean an uncertain outcome after dispatch.
            return SkydiveActionOutcome(false, "stale_screen_hit")
        }
        if (!focusOnly && boundTarget != null && boundTarget.clickable && !boundTarget.editable &&
            boundTarget.role != "ocr" && boundTarget.visual == null && !SkydiveFeedback.sendControl(boundTarget) &&
            pinnedItems.any { it === boundTarget }) {
            val live = hits.singleOrNull { it.clickable && it.resId == boundTarget.resId &&
                it.label == boundTarget.label && it.className == boundTarget.className }
            if (live == null || !SkydiveFeedback.sameRow(boundTarget, pinnedItems, before.items, live.id))
                return SkydiveActionOutcome(false, "stale_screen_hit")
        }
        if (textTap != null && (!textTap.matches(before, lastObsByDisplay[id]?.stateId, window, SystemClock.uptimeMillis()) ||
                hits.singleOrNull { it.clickable }?.copy(id = textTap.item.id) != textTap.item)) {
            return SkydiveActionOutcome(false, "stale_text_target")
        }
        val target = hits.minByOrNull { (it.rightPx - it.leftPx).toLong() * (it.bottomPx - it.topPx) }
        val targetLabel = target?.label?.ifBlank { target.hint }?.ifBlank { label } ?: label
        val policy = app.settings.currentSensitivePolicy()
        val screenText = before.items.joinToString(" ") { it.label }.take(2048)
        val labels = hits.mapNotNull { it.label.ifBlank { it.hint }.takeIf(String::isNotBlank) }.toSet() + targetLabel
        val sensitive = labels.filter { hit ->
            SolSensitiveGuard.evaluateAction(
                toolName = "ui_click", actionText = hit, currentPackage = before.pkg,
                screenText = screenText, policy = policy,
            )?.requiresConfirmation == true
        }
        if (hits.any { it.isPassword } || sensitive.any { !confirmed || it != label }) {
            return SkydiveActionOutcome(false, "protected_target")
        }
        // Visual elements have no accessibility node and must never be replayed.
        val visual = boundTarget?.visual
        if (visual != null && (longPress || clicks != 1 || focusOnly || before.items.isNotEmpty())) {
            return SkydiveActionOutcome(false, "stale_screen")
        }
        val repeatable = zoom == null && visual == null && textTap == null && hits.isNotEmpty() && !confirmed && sensitive.isEmpty() &&
            SkydiveActionPolicy.allowsReplay(label, false, false, longPress, clicks) && hits.all {
                SkydiveActionPolicy.allowsReplay(it.label.ifBlank { it.hint }, it.checkable, it.isPassword)
            }
        if (!canAct() || (window.isNotBlank() && quickWindowSig(id) != window)) return SkydiveActionOutcome(false, "stale_screen")
        fun targetCurrent() = zoom == null || currentZoomTarget(vd, zoom, nx, ny, canAct)
        // A coordinate-only type request often follows an explicit focus tap. Never tap
        // the same live editor again (this can move the caret or dismiss the IME).
        // The caller still has to resolve it again and verify the exact text under lock.
        if (focusOnly && zoom == null && before.pkg.isNotBlank() && !before.translatedRoot &&
            before.pkg == vd.topPackage().trim() && SkydiveFeedback.focusedHit(before.items, hits, boundTarget, nx, ny)
        ) return SkydiveActionOutcome(false, "already_focused")
        val sending = SkydiveFeedback.sendLabel(label) || boundTarget?.let(SkydiveFeedback::sendControl) == true ||
            hits.any(SkydiveFeedback::sendControl)
        if (sending) {
            val direct = SkydiveFeedback.liveSend(hits, boundTarget)
            val control = if (direct) hits.singleOrNull { it.clickable } else null
            val sender = if (!direct && canCheckTree) SkydiveFeedback.wrappedTarget(hits, boundTarget) else null
            val draft = SkydiveFeedback.draft(before.items)
            val pinned = SkydiveFeedback.sameDraft(pinnedItems, before.items)
            if (longPress || clicks != 1 || focusOnly || before.translatedRoot ||
                (window.isBlank() && before.shellWindowId == null) ||
                (pinnedItems.any { it.editable } && !pinned) ||
                (!direct && (sender == null || !SkydiveFeedback.sendControl(sender) || draft == null || !pinned))) {
                return SkydiveActionOutcome(false, "stale_send_target")
            }
            val epoch = vd.frameEpoch
            val start = SystemClock.uptimeMillis()
            fun valid() = vd.aliveCached && !vd.isSecureProtected &&
                SkydiveFeedback.sameSurface(canAct(), epoch, vd.frameEpoch, window, quickWindowSig(id)) &&
                before.pkg.isNotBlank() && before.pkg == vd.topPackage().trim() &&
                before.width == vd.inputWidth && before.height == vd.inputHeight
            // The input lock and viewport poll can both suspend this send while
            // an editor, dialog or recipient is changing. Never rebind by label.
            fun claimDirect(): Boolean {
                if (control == null || !valid()) return false
                val live = readScreenTree(vd, recordState = false, refreshNodes = true,
                    needStructure = false, freshShell = true)
                return SkydiveFeedback.sameSendTarget(before, live, window, control, px, py) && valid()
            }
            val key = progress?.let { SkydiveTapProgress.sendKey(before, window) }
            if (progress != null && key != null && progress.blocksSend(key, start)) {
                return SkydiveActionOutcome(false, "send_pending")
            }
            vd.boostPreview(2_400L)
            val dispatch = vd.withSkydiveInputFocus {
                if (!valid() || !targetCurrent()) CliSingleInput.BLOCKED
                else if (!direct && sender != null && draft != null) {
                    dispatchVerifiedNode(vd, before, window, sender, px, py, draft, ::valid)
                }
                else if (control == null) CliSingleInput.BLOCKED
                else if (vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE)) {
                    val box = SolTapSnap.Box(control.leftPx, control.topPx, control.rightPx, control.bottomPx)
                    vd.cliTapInside(nx, ny, true, before.width, before.height, box, ::claimDirect)
                } else CliSingleInput.send(::claimDirect) {
                    // Legacy raw taps can retry a lost response. A node action is issued once.
                    vd.performNodeAction("$px,$py", SolShellUiTree.ACTION_CLICK_AT_COORD) == 1
                }
            }
            if (dispatch == CliSingleInput.BLOCKED) return SkydiveActionOutcome(false, "stale_send_target")
            if (key != null) progress?.dispatched(key, start)
            val update = observeSend(vd, before, window, epoch, start, canAct)
            progress?.observed(update)
            val changed = update == SkydiveFeedback.Update.VISIBLE || update == SkydiveFeedback.Update.FAILED
            return SkydiveActionOutcome(changed, "send_once", SystemClock.uptimeMillis() - start, messageUpdate = update)
        }
        val quietKey = if (progress != null && tapVisual != null && !confirmed && !longPress && clicks == 1)
            SkydiveTapProgress.tapKey(before, window, hits, tapVisual) else null
        if (progress != null && progress.blocksTap(quietKey, SystemClock.uptimeMillis())) {
            if (!SolGameRuntimeClassifier.isStaticGamePackage(app, before.pkg)) {
                return SkydiveActionOutcome(false, "repeat_pending")
            }
            progress.resetTaps()
        }
        fun matchesFrame(evidence: SkydiveVisualEvidence): Boolean {
            val frame = vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy() ?: return false
            return try {
                evidence.current(lastObsByDisplay[id]?.stateId, frame.width, frame.height) { x, y -> gray(frame, x, y) }
            } finally { frame.recycle() }
        }
        var gridRejected = false
        var zoomRejected = false
        if (visual != null) {
            // Grid validation runs just once at the final claim after viewport polling.
            if (visual !is SkydiveGridTargets.Cell && !matchesFrame(visual))
                return SkydiveActionOutcome(false, "stale_screen_hit")
            if (!canAct() || !vd.aliveCached || vd.isSecureProtected ||
                visual.state != lastObsByDisplay[id]?.stateId || quickWindowSig(id) != window ||
                vd.topPackage().trim() != before.pkg) return SkydiveActionOutcome(false, "stale_screen")
        }
        val count = if (longPress) 1 else clicks.coerceIn(1, 3)
        // The legacy helper may replay a DOWN/UP after a lost reply. On a
        // capable display, use one timed gesture with a final viewport claim.
        val timed = !longPress && count == 1 && visual == null && !ambiguous &&
            vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE)
        val anchor = when {
            !timed -> null
            focusOnly -> hits.singleOrNull { it.editable }
            boundTarget != null && boundTarget.clickable && boundTarget.role != "ocr" ->
                hits.singleOrNull { it.copy(id = boundTarget.id, focused = boundTarget.focused) == boundTarget }
            else -> hits.singleOrNull { it.clickable || it.editable }
        }
        val bounds = anchor?.let { SolTapSnap.Box(it.leftPx, it.topPx, it.rightPx, it.bottomPx) }
        fun claimTap(): Boolean {
            fun current() = canAct() && vd.displayId == id && vd.aliveCached && !vd.isSecureProtected &&
                vd.inputWidth == before.width && vd.inputHeight == before.height &&
                before.pkg == vd.topPackage().trim() && window == quickWindowSig(id)
            if (!current()) return false
            if (!targetCurrent()) {
                zoomRejected = true
                return false
            }
            if (anchor == null) return true
            if (before.translatedRoot || anchor.isPassword || !anchor.enabled) return false
            // Recheck after contention or a repaint without paying another
            // full tree traversal for the same frame on a quiet, fast path.
            if (!confirmed && !focusOnly && vd.frameSequence.value == seenEditorFrame &&
                SystemClock.uptimeMillis() - startedReading in 0L..15L) return true
            val live = readScreenTree(vd, recordState = false, refreshNodes = true,
                needStructure = textTap != null, freshShell = before.shellWindowId != null)
            if (textTap != null && !textTap.matches(live, lastObsByDisplay[id]?.stateId, window,
                    SystemClock.uptimeMillis())) return false
            return SkydiveFeedback.sameTapTarget(before, live, anchor, px, py) && current()
        }
        if (count > 1) SkydiveVirtualHud.emitDoubleTap(id, nx.toFloat(), ny.toFloat(), label)
        else if (!timed) SkydiveVirtualHud.emitTap(id, nx.toFloat(), ny.toFloat(), longPress, label)
        vd.boostPreview(2_400L)
        suspend fun series(send: () -> Boolean): Boolean {
            var accepted = false
            repeat(count) { index ->
                if (index > 0) {
                    delay(65L)
                    if (!canAct() || !vd.aliveCached || vd.isSecureProtected ||
                        !SkydiveActionPolicy.sameScreen(before.pkg, window, vd.topPackage().trim(), quickWindowSig(id))
                    ) return accepted
                }
                if (!targetCurrent()) {
                    zoomRejected = true
                    return accepted
                }
                accepted = send() || accepted
            }
            return accepted
        }
        var nodeDispatch: CliSingleInput? = null
        return performVerifiedGesture(vd, canAct, before, repeatable && !ambiguous && !timed,
            singleTapResult = { nodeDispatch },
            primary = {
                if (ambiguous && linked != null) {
                    nodeDispatch = dispatchVerifiedNode(vd, before, window, linked, px, py, null, canAct)
                    nodeDispatch == CliSingleInput.ACCEPTED
                } else if (timed) {
                    nodeDispatch = vd.cliTapInside(nx, ny, true, before.width, before.height, bounds, ::claimTap)
                    nodeDispatch == CliSingleInput.ACCEPTED
                } else if (visual == null) series {
                    if (longPress) vd.injectLongPressNorm(nx, ny, longPressMs) else vd.injectTapNorm(nx, ny)
                } else {
                    // A checkbox is a toggle. A lost reply must never trigger a second touch.
                    fun stillValid() = canAct() && visual.state == lastObsByDisplay[id]?.stateId &&
                        quickWindowSig(id) == window && vd.topPackage().trim() == before.pkg
                    stillValid() && vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE) &&
                        vd.cliTapOnce(nx, ny, true, before.width, before.height) {
                            if (!stillValid()) false
                            else if (visual !is SkydiveGridTargets.Cell) true
                            else if (!matchesFrame(visual)) {
                                // This callback precedes any dispatch. An uncertain Binder
                                // reply must never be reported as a rejected, unsent tap.
                                gridRejected = true
                                false
                            } else stillValid()
                        } == CliSingleInput.ACCEPTED
                }
            },
            secondary = {
                clickUnambiguousAccessibilityLeafAtPoint(id, px, py, longPress) ||
                    (SolOsAccessibilityService.instance == null && vd.performNodeAction(
                        "$px,$py", if (longPress) SolShellUiTree.ACTION_LONG_CLICK_AT_COORD else SolShellUiTree.ACTION_CLICK_AT_COORD,
                    ) == 1)
            },
            fallback = {
                val command = SkydiveActionPolicy.shellTapCommand(id, before.width, before.height, px, py, if (longPress) longPressMs else 0L)
                command != null && series { runCatching { app.bgHelper.runShellCommand(command)?.first == 0 }.getOrDefault(false) }
            },
            names = listOf(if (ambiguous) "verified_leaf" else "precision", "a11y_leaf", "shell_tap"),
            tap = true,
            focusTarget = if (!focusOnly) null else hits.singleOrNull {
                it.editable && !it.isPassword && it.resId.isNotBlank()
            },
            receipt = if (expectation != null && (textTap != null || boundTarget?.clickable == true) &&
                !confirmed && sensitive.isEmpty() && visual == null && zoom == null &&
                hits.any { it.clickable && it.enabled } &&
                SkydiveActionPolicy.allowsReplay(label, false, false, longPress, clicks) &&
                hits.all { SkydiveActionPolicy.allowsReplay(it.label.ifBlank { it.hint }, it.checkable, it.isPassword) }
            ) SkydiveReceipt.prepare(before, expectation) else null,
            fastNavigation = !longPress && count == 1 && !confirmed && sensitive.isEmpty() &&
                hits.none { it.editable || it.isPassword },
        ).let { result ->
            if (zoomRejected) SkydiveActionOutcome(false, "stale_screen")
            else if (gridRejected || nodeDispatch == CliSingleInput.BLOCKED) SkydiveActionOutcome(false, "stale_screen_hit")
            else if (nodeDispatch == CliSingleInput.UNCERTAIN) SkydiveActionOutcome(false, "tap_dispatched")
            else result.also { progress?.record(quietKey, it, SystemClock.uptimeMillis()) }
        }
    }

    internal suspend fun performVerifiedSwipe(
        vd: SolVirtualDisplay,
        x1: Int, y1: Int, x2: Int, y2: Int,
        baseDurationMs: Long = 280L,
        path: List<Pair<Int, Int>>? = null,
        holdMs: Long = 0L,
        standardScroll: Boolean = false,
        canAct: () -> Boolean,
    ): SkydiveActionOutcome {
        if (vd.displayId <= 0 || !canAct() || !vd.aliveCached || vd.isSecureProtected) {
            return SkydiveActionOutcome(false, "unavailable")
        }
        val before = readScreenTree(vd, recordState = false)
        vd.boostPreview(2_400L)
        // A delayed redraw is not evidence that a swipe was lost. Never retry a
        // partially executed drag through another injection backend.
        val points = path ?: SolAntiFlingSwipe.buildDeceleratedPathNorm(x1, y1, x2, y2)
        val duration = if (path != null || standardScroll) baseDurationMs
            else SolAntiFlingSwipe.computeDurationMs(x1, y1, x2, y2, baseDurationMs)
        val settle = when {
            path != null -> 0L
            standardScroll -> SolAntiFlingSwipe.SCROLL_TAIL_MS
            else -> SolAntiFlingSwipe.TERMINAL_SETTLE_MS
        }
        return performVerifiedGesture(vd, canAct, before, allowReplay = false,
            primary = {
                vd.injectSkydiveSwipe(points, duration, holdMs, settle, standardScroll, canAct)
            },
            secondary = { false }, fallback = { false },
            names = listOf(if (path == null) "precision" else "path"),
        )
    }

    /**
     * Reliably focuses a target editable field on a secondary VirtualDisplay, including multi-editor
     * screens (e.g. Title + Body novel/note editors) where Display 0 holds IME focus and a raw touch
     * tap alone can take 60–200 ms to propagate `isFocused` or require direct Accessibility `ACTION_FOCUS`.
     */
    private suspend fun ensureTargetEditorFocused(
        vd: SolVirtualDisplay,
        targetItem: UiItem?,
        focusX: Int,
        focusY: Int,
        canAct: () -> Boolean,
        allowNudge: Boolean,
    ): UiItem? {
        val displayId = vd.displayId
        fun findMatched(allowDirect: Boolean = false): UiItem? {
            val tree = readScreenTree(vd, recordState = false, refreshNodes = true, needStructure = false)
            return SkydiveFeedback.resolveEditor(tree.items, targetItem, focusX, focusY, allowDirect)
        }

        val signals = SkydiveReadback.frames(vd.frameSequence)
        fun verifiedField(): UiItem? = if (canAct() && vd.aliveCached && !vd.isSecureProtected)
            findMatched() else null
        verifiedField()?.let { return it }
        for (waitMs in longArrayOf(65L, 110L)) {
            if (!canAct()) return null
            signals.checkAfter(waitMs, ::verifiedField)?.let { return it }
        }

        if (!allowNudge) return null
        // Escalate to direct Accessibility ACTION_FOCUS + ACTION_CLICK on the exact editable node.
        val snap = readScreenTree(vd, recordState = false)
        if (!canAct() || snap.items.none { SkydiveActionPolicy.matchesTargetEditor(it, targetItem, focusX, focusY) }) return null
        val px = ((focusX.coerceIn(0, 999) / 999.0) * (snap.width - 1).coerceAtLeast(1)).roundToInt()
        val py = ((focusY.coerceIn(0, 999) / 999.0) * (snap.height - 1).coerceAtLeast(1)).roundToInt()
        val liveHits = snap.items.filter { px in it.leftPx until it.rightPx && py in it.topPx until it.bottomPx }
        if (!SkydiveFeedback.canFocus(liveHits, targetItem, focusX, focusY)) return null
        val preferredResId = targetItem?.takeIf { it.editable }?.resId?.takeIf { it.isNotBlank() }
        val access = SolOsAccessibilityService.instance
        val nudged = if (access != null) {
            access.focusEditableAtPoint(displayId, px, py, preferredResId)
        } else {
            vd.performNodeAction("$px,$py", SolShellUiTree.ACTION_CLICK_AT_COORD) == 1
        }
        if (nudged) {
            for (waitMs in longArrayOf(55L, 95L, 130L)) {
                if (!canAct()) return null
                signals.checkAfter(waitMs, ::verifiedField)?.let { return it }
            }
        }
        // On some Android 14–16 ROMs, a secondary VirtualDisplay keeps reporting `isFocused=false`
        // while Display 0 holds window focus, even though the target editable node is unambiguously
        // identified and accepts direct `ACTION_SET_TEXT` / `ACTION_PASTE`.
        if (!canAct() || !vd.aliveCached || vd.isSecureProtected) return null
        return findMatched(allowDirect = true)
    }

    internal suspend fun performVerifiedText(
        vd: SolVirtualDisplay,
        text: String,
        clear: Boolean,
        canAct: () -> Boolean,
        targetEditorQuery: String? = null,
        targetPxX: Int? = null,
        targetPxY: Int? = null,
        targetItem: UiItem? = null,
        focusX: Int? = null,
        focusY: Int? = null,
    ): SkydiveActionOutcome {
        val id = vd.displayId
        if (id <= 0 || !canAct() || !vd.aliveCached || vd.isSecureProtected) return SkydiveActionOutcome(false, "unavailable")
        val pkg = vd.topPackage().trim()
        val window = quickWindowSig(id)
        val access = SolOsAccessibilityService.instance
        val hasExplicitTarget = !targetEditorQuery.isNullOrBlank() || (targetPxX != null && targetPxY != null)
        val epoch = vd.frameEpoch
        val before = readScreenTree(vd, recordState = false, needStructure = false)
        if (before.items.any { it.isPassword && (it.focused || before.items.none { e -> e.editable && e.focused }) }) {
            return SkydiveActionOutcome(false, "protected_password_field")
        }
        if (SolSensitiveGuard.evaluateAction(
                toolName = "ui_type", actionText = text, currentPackage = pkg,
                screenText = before.items.joinToString(" ") { it.label }.take(2048), policy = app.settings.currentSensitivePolicy(),
            )?.requiresConfirmation == true
        ) return SkydiveActionOutcome(false, "protected_editor")
        fun shellFocusedMatchesExplicitTarget(): Boolean {
            if (!hasExplicitTarget) return true
            val tree = readScreenTree(vd, recordState = false, needStructure = false)
            val fields = tree.items.filter { it.editable }
            val focused = fields.singleOrNull { it.focused } ?: return false
            if (focused.isPassword || !focused.enabled) return false
            if (focusX != null && focusY != null) {
                return SkydiveFeedback.resolveEditor(fields, targetItem, focusX, focusY) === focused
            }
            val cleanRes = targetEditorQuery?.trim()?.substringAfterLast('/').orEmpty()
            return cleanRes.isNotEmpty() && focused.resId.substringAfterLast('/') == cleanRes
        }
        fun a11yNodeMatchesExplicitTarget(editor: AccessibilityNodeInfo): Boolean {
            if (!hasExplicitTarget) return true
            val cleanRes = targetEditorQuery?.trim()?.substringAfterLast('/').orEmpty()
            val nodeRes = editor.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            if (cleanRes.isNotEmpty() && nodeRes.isNotEmpty() && nodeRes != cleanRes) return false
            if (targetPxX != null && targetPxY != null) {
                val r = android.graphics.Rect()
                editor.getBoundsInScreen(r)
                if (!r.isEmpty && targetPxX in r.left..r.right && targetPxY in r.top..r.bottom) return true
            }
            return cleanRes.isNotEmpty() && nodeRes == cleanRes
        }
        var unresolvedNode = false
        fun read(): String? {
            unresolvedNode = false
            if (!canAct() || !vd.aliveCached || vd.isSecureProtected ||
                !SkydiveActionPolicy.sameScreen(pkg, window, vd.topPackage().trim(), quickWindowSig(id))
            ) return null
            if (access != null) {
                val live = access.readFocusedInputReadback(
                    displayId = id,
                    allowUniqueEditableFallback = !hasExplicitTarget,
                    expectedPackage = pkg.ifBlank { null },
                    targetResId = targetEditorQuery,
                    targetPxX = targetPxX,
                    targetPxY = targetPxY,
                )
                if (live.isPassword) return null
                if (live.available) return live.text.takeIf { live.isEditable }
                if (hasExplicitTarget) {
                    unresolvedNode = true
                    return null
                }
            }
            if (hasExplicitTarget && !shellFocusedMatchesExplicitTarget()) return null
            return vd.readFocusedInputText()
        }
        // The accessibility tree can briefly omit the just-edited node during relayout.
        // Resolve this only on a short, pinned edit and only by observing, never writing.
        suspend fun recoverBoundRead(expected: String): String? {
            if (!unresolvedNode || window.isBlank() || pkg != before.pkg || access == null) return null
            val receipt = SkydiveReceipt.edit(before, targetItem, text, clear) ?: return null
            fun current() = canAct() && vd.aliveCached && !vd.isSecureProtected &&
                vd.frameEpoch == epoch && SolOsAccessibilityService.instance === access &&
                pkg == vd.topPackage().trim() && window == quickWindowSig(id)
            if (!current()) return null
            awaitControlFrame(vd, 32L)
            if (!current()) return null
            val fresh = readScreenTree(vd, recordState = false, refreshNodes = true, sequenceRead = true)
            if (!current() || !receipt.observed(fresh)) return null
            return read()?.takeIf { it == expected && current() }
        }
        return vd.withSkydiveInputFocus {
            SkydiveActionPolicy.verifyText(text, clear, ::read, SkydiveReadback.frames(vd.frameSequence),
                recoverBoundRead = ::recoverBoundRead) { method, original, expected ->
                when (method) {
                    SkydiveActionPolicy.Write.SET_TEXT ->
                        (access?.performTypeTextOnDisplay(
                            displayId = id,
                            text = expected,
                            clearFirst = true,
                            targetResId = targetEditorQuery,
                            targetPxX = targetPxX,
                            targetPxY = targetPxY,
                        ) == true) ||
                            (!hasExplicitTarget && vd.performNodeAction(null, SolShellUiTree.ACTION_SET_TEXT, expected) == 1) ||
                            (!targetEditorQuery.isNullOrBlank() && shellFocusedMatchesExplicitTarget() &&
                                vd.performNodeAction(targetEditorQuery, SolShellUiTree.ACTION_SET_TEXT, expected) == 1) ||
                            (hasExplicitTarget && targetEditorQuery.isNullOrBlank() && shellFocusedMatchesExplicitTarget() &&
                                vd.performNodeAction(null, SolShellUiTree.ACTION_SET_TEXT, expected) == 1)
                    SkydiveActionPolicy.Write.PASTE ->
                        (access?.performClipboardPasteOnDisplay(
                            displayId = id,
                            text = expected,
                            clearFirst = true,
                            targetResId = targetEditorQuery,
                            targetPxX = targetPxX,
                            targetPxY = targetPxY,
                        ) == true) ||
                            (shellFocusedMatchesExplicitTarget() &&
                                vd.performNodeAction(original, SolShellUiTree.ACTION_INPUT_PASTE, expected) == 1)
                    SkydiveActionPolicy.Write.IME -> {
                        // The global accessibility IME usually points to Display 0. A package check
                        // alone is insufficient when the same app has two windows.
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || access == null || pkg.isEmpty()) false
                        else runCatching {
                            val binding = access.currentImeBinding() ?: return@runCatching false
                            val win = access.windowsOnAllDisplays.get(id)?.singleOrNull { it.isFocused && it.isActive }
                                ?: return@runCatching false
                            if (win.id != binding.windowId || binding.packageName != pkg) return@runCatching false
                            // Never send DEL before replacement. A failed commit must preserve the old draft.
                            val root = win.root ?: return@runCatching false
                            var editor: AccessibilityNodeInfo? = null
                            try {
                                editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching false
                                if (!a11yNodeMatchesExplicitTarget(editor)) return@runCatching false
                                if (editor.windowId != win.id || editor.packageName?.toString() != pkg ||
                                    !SolShellUiTree.selectVerifiedDraft(id, editor, original) || !canAct() ||
                                    binding != access.currentImeBinding()) return@runCatching false
                                SolA11yImeInjector.commitTextDirect(access, binding, expected, clearFirst = false, expectedPackage = pkg)
                            } finally {
                                if (editor !== root) runCatching { editor?.recycle() }
                                runCatching { root.recycle() }
                            }
                        }.getOrDefault(false)
                    }
                    SkydiveActionPolicy.Write.INJECT -> {
                        // injectText appends (including KEYCODE_PASTE for Unicode). Never clear an
                        // existing draft merely because a delayed edit could not be confirmed, and
                        // always verify focused editor matches explicit target before injecting.
                        if ((clear && original.isNotEmpty()) || !shellFocusedMatchesExplicitTarget()) false else vd.injectText(text)
                    }
                }
            }
        }
    }

    private fun movingMarker(vd: SolVirtualDisplay): ToolResult {
        val displayId = vd.displayId
        vd.observationFrames.clear()
        screenGuard.invalidate(displayId)
        lastObsByDisplay.remove(displayId)
        lastItemsByDisplay.remove(displayId)
        return ToolResult(false, "SCREEN_UNVERIFIED: Tap sent. The display is still changing or has no fresh frame. " +
            "Wait for a stable screen and read_screen before continuing. Do not repeat the tap.", delayedTap = true)
    }

    private suspend fun buildActionReply(
        vd: SolVirtualDisplay,
        header: String,
        changed: Boolean,
        attachPostScreen: Boolean,
        forceVisualOnNoChange: Boolean,
        allowImage: Boolean = true,
        beforeGrid: ByteArray? = null,
        expectSpec: NocaStepExpectation.Spec? = null,
        delayedTap: Boolean = false,
        canvasInput: Boolean = false,
        messageUpdate: SkydiveFeedback.Update? = null,
        navigationTarget: UiItem? = null,
        launch: LaunchGeometry? = null,
        batchTap: BatchTap? = null,
    ): ToolResult {
        val refreshWindow = launch != null || messageUpdate != null
        if (messageUpdate == SkydiveFeedback.Update.INTERRUPTED) {
            return ToolResult(false, "Send interrupted by a screen change. Verify the original conversation without resending.")
        }
        var read: ScreenRead? = null
        var expectSuffix = ""
        var expectFailed = false
        if (expectSpec != null && expectSpec.hasAnyAssertion) {
            val deadline = SystemClock.uptimeMillis() + expectSpec.timeoutMs
            var eval: NocaStepExpectation.EvalOutcome
            while (true) {
                if (!vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                val seen = vd.frameSequence.value
                val (_, afterGrid) = vd.captureLumaBaseline()
                val liveRead = if (expectSpec.hasSemanticAssertion) {
                    val native = readScreenTree(vd, refreshNodes = read != null || batchTap != null || refreshWindow)
                    if (launch != null && !launch.matches(native, quickWindowSig(vd.displayId))) return movingLaunch
                    if (batchTap != null) {
                        if (!batchTap.sameSurface(native, quickWindowSig(vd.displayId)) ||
                            vd.topPackage().trim() != native.pkg) return expiredScreen()
                        native
                    } else if (!attachPostScreen && !expectSpec.hasTextAssertion) native
                    else enrichWithOcrIfNeeded(vd, native)
                } else null
                if (liveRead != null) read = liveRead
                val livePkg = liveRead?.pkg ?: vd.topPackage().trim()
                eval = NocaStepExpectation.evaluate(
                    spec = expectSpec,
                    changed = changed,
                    beforeGrid = beforeGrid,
                    afterGrid = afterGrid,
                    pkg = livePkg,
                    items = liveRead?.items.orEmpty(),
                )
                if (eval.passed && batchTap != null && (!changed || liveRead == null || !batchTap.transitioned(liveRead))) {
                    eval = NocaStepExpectation.EvalOutcome(false, "EXPECT_FAILED: target transition not verified")
                }
                val remaining = deadline - SystemClock.uptimeMillis()
                if (eval.passed || !expectSpec.hasSemanticAssertion || remaining <= 0L || !vd.aliveCached) break
                awaitControlFrame(vd, remaining, seen)
            }
            expectSuffix = " | ${eval.detail}"
            expectFailed = !eval.passed
        }
        val note = when (messageUpdate) {
            SkydiveFeedback.Update.PENDING -> "Send attempted. No new bubble or status verified. Read only, do not resend. "
            SkydiveFeedback.Update.FAILED -> "A new send error is visible. Do not automatically resend. "
            SkydiveFeedback.Update.VISIBLE -> "New message text or status visible. Check the actual status below. "
            else -> ""
        }
        val pending = delayedTap || messageUpdate == SkydiveFeedback.Update.PENDING
        val fullHeader = "$note$header$expectSuffix"
        val ok = !expectFailed && !pending && messageUpdate != SkydiveFeedback.Update.FAILED &&
            (changed || !header.contains("no_ui_change"))
        if (!attachPostScreen && !expectFailed && !pending && messageUpdate != SkydiveFeedback.Update.FAILED) {
            return ToolResult(ok = ok, text = fullHeader)
        }
        // Keep the new observation ID and requested image. An explicit native
        // receipt needs no OCR pass or synthetic click targets over its text.
        val finalRead = read ?: run {
            var seenNavigationFrame = vd.frameSequence.value
            var fresh = readScreenTree(vd, refreshNodes = refreshWindow)
            if (launch != null && !launch.matches(fresh, quickWindowSig(vd.displayId))) return movingLaunch
            if (navigationTarget != null && SkydiveFeedback.conflictingTab(fresh.items, navigationTarget)) {
                val until = SystemClock.uptimeMillis() + 280L
                val originalPkg = fresh.pkg
                val originalWindow = quickWindowSig(vd.displayId)
                while (SkydiveFeedback.conflictingTab(fresh.items, navigationTarget)) {
                    val remaining = until - SystemClock.uptimeMillis()
                    if (remaining <= 0L) return ToolResult(false,
                        "Navigation pending. Read the screen again without repeating the tap.", delayedTap = true)
                    awaitControlFrame(vd, remaining, seenNavigationFrame)
                    if (!vd.aliveCached || vd.isSecureProtected || vd.topPackage().trim() != originalPkg ||
                        quickWindowSig(vd.displayId) != originalWindow) return expiredScreen()
                    seenNavigationFrame = vd.frameSequence.value
                    fresh = readScreenTree(vd, refreshNodes = true)
                    if (fresh.pkg != originalPkg) return expiredScreen()
                }
            }
            // A delayed canvas transition can begin after Android accepted a touch.
            // Inspect actual frames while the old view is still present. Don't send
            // a second touch to discover whether the first one worked.
            if (canvasInput && fresh.items.isEmpty() && beforeGrid != null) {
                val deadline = SystemClock.uptimeMillis() + 430L
                val initialPkg = fresh.pkg
                while (SystemClock.uptimeMillis() < deadline) {
                    val seq = vd.frameSequence.value
                    val grid = vd.captureLumaBaseline().second ?: break
                    if (SkydiveFrameGrid.gridDiff(beforeGrid, grid) != 0) break
                    SkydiveFeedback.waitForPulse(vd.frameSequence, seq, 24L)
                    if (!vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                }
                fresh = readScreenTree(vd, refreshNodes = true)
                if (fresh.pkg != initialPkg) return expiredScreen()
            }
            var visible = if (SkydiveFeedback.nativeReceipt(messageUpdate, fresh)) fresh else enrichWithOcrIfNeeded(vd, fresh)
            // A scene cut can occur while the previous touch receipt is
            // being recognized. Observe once more on the new frame, never
            // carry over old labels or reissue an input across a transition.
            if (canvasInput && fresh.items.isEmpty() && visible.items.none { it.visual != null }) {
                val prior = lastObsByDisplay[vd.displayId]?.takeIf { it.stateId == fresh.stateId }
                val before = prior?.lumaGrid
                var seen = vd.frameSequence.value
                var now = vd.captureLumaBaseline().second
                // A press animation can change one tile before the scene is replaced.
                // Sample the next frames, never feed the outgoing labels to a second tap.
                val until=SystemClock.uptimeMillis()+235L
                while(before!=null && now!=null && SkydiveFrameGrid.gridDiff(before,now)<4 &&
                    SystemClock.uptimeMillis()<until && visible.items.any { it.role=="ocr" && it.clickable }) {
                    SkydiveFeedback.waitForPulse(vd.frameSequence, seen, 30L)
                    if (!vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                    seen = vd.frameSequence.value
                    now=vd.captureLumaBaseline().second
                }
                if (before != null && now != null && SkydiveFrameGrid.gridDiff(before, now) >= 4) {
                    vd.requestImmediateFrameAndAwait(80L)
                    if (!vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                    val next = readScreenTree(vd, refreshNodes = true)
                    if (next.pkg != fresh.pkg) return expiredScreen()
                    fresh = next
                    visible = enrichWithOcrIfNeeded(vd, fresh)
                }
            }
            if (launch != null && fresh.items.isEmpty()) {
                // Observe splash -> loading -> content without relaunching the app.
                // A centred logo alone earns a short probe, explicit progress can
                // extend it. Never extend the overall deadline on each new frame.
                val started = SystemClock.uptimeMillis()
                var seen = vd.frameSequence.value
                var baseline = vd.captureLumaBaseline().second
                var lastReadAt = started
                var loading = SkydiveFeedback.loadingCanvas(visible.items)
                var observedLoading = loading
                while (fresh.items.isEmpty() && (loading || (visible.items.size <= 2 &&
                        visible.items.all { it.nx in 220..780 && it.ny in 240..760 }))) {
                    val elapsed = SystemClock.uptimeMillis() - started
                    if (elapsed >= (if (observedLoading) 7500L else 1450L)) break
                    SkydiveFeedback.waitForPulse(vd.frameSequence, seen, 45L, 16L)
                    if (!vd.aliveCached || vd.isSecureProtected) return expiredScreen()
                    seen = vd.frameSequence.value
                    val current = vd.captureLumaBaseline().second
                    val now = SystemClock.uptimeMillis()
                    val changedPage = baseline != null && current != null &&
                        SkydiveFrameGrid.gridDiff(baseline, current) >= 4
                    if (!changedPage && (!loading || now - lastReadAt < 510L)) continue
                    if (now - lastReadAt < 120L) continue
                    vd.requestImmediateFrameAndAwait(80L)
                    fresh = readScreenTree(vd, refreshNodes = true)
                    if (!launch.matches(fresh, quickWindowSig(vd.displayId))) return movingLaunch
                    baseline = vd.captureLumaBaseline().second
                    visible = enrichWithOcrIfNeeded(vd, fresh)
                    loading = SkydiveFeedback.loadingCanvas(visible.items)
                    observedLoading = observedLoading || loading
                    lastReadAt = SystemClock.uptimeMillis()
                }
            }
            if (launch != null && fresh.items.any { it.clickable || it.editable }) {
                val until = SystemClock.uptimeMillis() + 410L
                val launchWindow = quickWindowSig(vd.displayId)
                val original = fresh.pkg
                // The first accessibility read can be stale for the whole OCR pass.
                // Recheck directly after that pass, without a fixed cold-start delay.
                while (true) {
                    if (!vd.aliveCached || vd.isSecureProtected || quickWindowSig(vd.displayId) != launchWindow)
                        return expiredScreen()
                    val seen = vd.frameSequence.value
                    val probe = readScreenTree(vd, recordState = false, refreshNodes = true)
                    if (original.isBlank() || probe.pkg != original) return expiredScreen()
                    if (!launch.matches(probe, launchWindow)) return movingLaunch
                    if (LaunchGeometry.sameGeometry(probe, fresh) && !SkydiveFeedback.launchDisagreement(visible.items)) break
                    val remaining = until - SystemClock.uptimeMillis()
                    if (remaining <= 0L) return ToolResult(false,
                        "SCREEN_UNVERIFIED: controls still moving. Read the screen before acting.")
                    awaitControlFrame(vd, remaining, seen)
                    fresh = readScreenTree(vd, refreshNodes = true)
                    if (fresh.pkg != original || fresh.items.isEmpty()) return expiredScreen()
                    if (!launch.matches(fresh, quickWindowSig(vd.displayId))) return movingLaunch
                    visible = enrichWithOcrIfNeeded(vd, fresh)
                }
            }
            visible
        }
        if (launch != null && read != null) {
            val probe = readScreenTree(vd, recordState = false, refreshNodes = true)
            if (!launch.matches(probe, quickWindowSig(vd.displayId)) ||
                SkydiveFeedback.launchDisagreement(finalRead.items)) return movingLaunch
        }
        val wantVisual = allowImage && (attachPostScreen || expectFailed || (forceVisualOnNoChange && !changed))
        val img = if (wantVisual) captureSetOfMarkJpeg(vd, finalRead.items, drawBoxes = true, stateId = finalRead.stateId) else null
        // A launch animation can finish between observing controls and encoding
        // the frame. Use the existing bounded read-only launch retry if the
        // accessible layout moved too. Never redispatch the launch or any tap.
        if (launch != null) {
            val bound = lastObsByDisplay[vd.displayId] ?: return movingLaunch
            if (bound.stateId != finalRead.stateId || !vd.aliveCached || vd.isSecureProtected ||
                vd.topPackage().trim() != bound.pkg || quickWindowSig(vd.displayId) != bound.windowSig)
                return movingLaunch
            val baseline = bound.lumaGrid
            val live = vd.captureLumaBaseline().second
            if (!launch.frameCurrent(live)) return movingLaunch
            if ((img != null && finalRead.items.any { it.clickable || it.editable || it.checkable || it.scrollable }) ||
                (baseline != null && live != null && SkydiveFrameGrid.gridDiff(baseline, live) >=
                    NocaObservationLedger.STALE_EXPLICIT_DRIFT_CELLS)) {
                val probe = readScreenTree(vd, recordState = false, refreshNodes = true)
                if (!launch.matches(probe, quickWindowSig(vd.displayId))) return movingLaunch
            }
        }
        return ToolResult(
            ok = ok,
            text = buildString {
                appendLine(fullHeader)
                append(finalRead.formattedTree)
            },
            imageBase64Jpeg = img,
            // An unmet visual expectation keeps ok=false. It does not invalidate
            // the independent same-screen read grant for delayed effects.
            delayedTap = pending,
            postScreen = finalRead.formattedTree,
        )
    }

    /**
     * NOCA observation-bound freshness guard: aborts pointer actions cleanly when the foreground app,
     * same-app modal/popup window, or screen visuals drifted significantly since observation.
     */
    private suspend fun checkFreshnessAbort(
        vd: SolVirtualDisplay,
        op: String,
        expectedPkg: String,
        expectedStateId: String,
        pinnedObs: NocaObservationLedger.Observation?,
        strictDrift: Boolean,
        allowImage: Boolean,
        canShare: () -> Boolean,
        preflight: ScreenRead? = null,
        unsentElement: Int? = null,
    ): ToolResult? {
        val displayId = vd.displayId
        val livePkg = vd.topPackage().trim()
        val liveWin = quickWindowSig(displayId)
        val liveGrid = if (strictDrift) vd.captureLumaBaseline().second else null
        val latestObs = lastObsByDisplay[displayId]
        val obsToCheck = pinnedObs ?: if (expectedStateId.isNotBlank()) obsByStateId[expectedStateId] else latestObs
        // Read lightweight structure only for strict observation-bound actions. This distinguishes
        // video/luma motion from a same-window page replacement without adding latency to ordinary taps.
        // Reuse only the tree from this synchronous operation. The dispatch path
        // still reads independently after any dialog or asynchronous work.
        val liveStructureSig = if (strictDrift) {
            preflight?.takeIf { it.displayId == displayId && it.pkg == livePkg &&
                it.width == vd.inputWidth && it.height == vd.inputHeight }?.structureSig
                ?: readScreenTree(vd, recordState = false).structureSig
        } else ""
        val driftThreshold = if (strictDrift) NocaObservationLedger.STALE_EXPLICIT_DRIFT_CELLS else Int.MAX_VALUE
        val verdict = NocaObservationLedger.evaluateFreshness(
            expected = obsToCheck,
            latestStateId = latestObs?.stateId.orEmpty(),
            expectedPkg = expectedPkg,
            expectedStateId = expectedStateId,
            livePkg = livePkg,
            liveWindowSig = liveWin,
            liveStructureSig = liveStructureSig,
            liveLumaGrid = liveGrid,
            driftThresholdCells = driftThreshold,
            liveDisplayId = displayId,
        )
        if (verdict.fresh) return null
        val sameRequest = (expectedPkg.isBlank() || expectedPkg == livePkg) &&
            (expectedStateId.isBlank() || expectedStateId == latestObs?.stateId)
        return refreshRejectedInput(vd, op, verdict.reason, livePkg, liveWin, allowImage,
            canShare, obsToCheck, unsentElement.takeIf { sameRequest }, strictDrift)
    }

    /** Only for proven pre-dispatch failures. A new observation does not
     * authorize reissuing this input, or completing a partially sent gesture. */
    private suspend fun refreshRejectedInput(
        vd: SolVirtualDisplay, op: String, reason: String, livePkg: String, liveWin: String,
        allowImage: Boolean, canShare: () -> Boolean,
        obsToCheck: NocaObservationLedger.Observation?, unsentElement: Int?, strictDrift: Boolean = true,
    ): ToolResult {
        val displayId = vd.displayId
        fun active() = canShare() && vd.aliveCached && !vd.isSecureProtected &&
            livePkg.isNotBlank() && vd.topPackage().trim() == livePkg && quickWindowSig(displayId) == liveWin
        if (!active()) return expiredScreen()
        val priorItems = if (unsentElement != null && obsToCheck === lastObsByDisplay[displayId])
            lastItemsByDisplay[displayId] else null
        // A changed overlay can leave cached descendants from the old dialog.
        // Refresh once. Never redispatch the rejected operation to the new window.
        val fresh = enrichWithOcrIfNeeded(vd, readScreenTree(vd, refreshNodes = true))
        fun current(): Boolean = active() &&
            currentRecovery(fresh, lastObsByDisplay[displayId], displayId, livePkg, liveWin,
                vd.inputWidth, vd.inputHeight)
        val hint = if (priorItems != null && unsentElement != null && obsToCheck != null)
            unsentTarget(obsToCheck, priorItems, unsentElement, fresh, liveWin) else null
        return staleReply(op, reason, fresh, ::current, hint) {
            if (allowImage && (fresh.sparse || fresh.hasWebView || fresh.hasCanvasSurface || strictDrift)) {
                captureSetOfMarkJpeg(vd, fresh.items, drawBoxes = true, stateId = fresh.stateId)
            } else null
        }
    }

    /**
     * NOCA local screenshot magnification (`visual_tools.py` + `ZoomPointTarget` adapted for Android):
     * crops and upscales a retained full-resolution virtual-screen bitmap locally with ZERO device
     * mutation, renders a subtle `0..1000` zoom-local coordinate grid, runs high-recall focused OCR
     * (giving pure-text models magnifying-glass vision too!), and returns an exact `zoom_id` +
     * coordinate mapping usable directly by `tap`/`double_tap`/`long_press`/`type_text`.
     */
    private suspend fun executeZoom(
        slotId: String,
        vd: SolVirtualDisplay,
        args: JsonObject,
        allowImage: Boolean,
        canShare: () -> Boolean,
    ): ToolResult {
        val displayId = vd.displayId
        val reqStateId = args.str("state_id")
        if (reqStateId.startsWith("z", ignoreCase = true) && zoomsById.containsKey(reqStateId)) {
            return ToolResult(false, "Cannot zoom an existing zoom ('$reqStateId'). Crop an original screen state_id instead.")
        }
        val currentObs = lastObsByDisplay[displayId] ?: run {
            readScreenTree(vd)
            lastObsByDisplay[displayId]
        } ?: return ToolResult(false, "当前虚拟屏 #$displayId 尚未产生观察状态，请先 read_screen 或 open_app。")

        val targetObs = if (reqStateId.isNotEmpty()) {
            obsByStateId[reqStateId]
                ?: return ToolResult(false, "未找到观察状态 state_id='$reqStateId'（当前最新为 ${currentObs.stateId}）。")
        } else currentObs
        if (targetObs.displayId != displayId || targetObs.stateId != currentObs.stateId) {
            return ToolResult(false, "STALE_SCREEN: zoom requires the current display observation")
        }

        val elemId = args.intOrNull("element") ?: args.intOrNull("id")
        val elemBounds = if (elemId != null) {
            val found = lastItemsByDisplay[displayId].orEmpty().firstOrNull { it.id == elemId }
                ?: return ToolResult(false, "元素 [$elemId] 不在当前虚拟屏中，无法对其局部放大。")
            intArrayOf(found.nl, found.nt, found.nr, found.nb)
        } else null

        val normBox = NocaVisualGrounder.resolveCropBoundsNorm(
            nx = args.intOrNull("nx") ?: args.intOrNull("x"),
            ny = args.intOrNull("ny") ?: args.intOrNull("y"),
            nw = args.intOrNull("nw") ?: args.intOrNull("width"),
            nh = args.intOrNull("nh") ?: args.intOrNull("height"),
            nx1 = args.intOrNull("nx1") ?: args.intOrNull("x1"),
            ny1 = args.intOrNull("ny1") ?: args.intOrNull("y1"),
            nx2 = args.intOrNull("nx2") ?: args.intOrNull("x2"),
            ny2 = args.intOrNull("ny2") ?: args.intOrNull("y2"),
            elementBounds = elemBounds,
        ) ?: return ToolResult(false, "zoom requires 'element' or crop bounds ('nx','ny','nw','nh' or 'nx1','ny1','nx2','ny2' in 0..1000, span >= ${NocaVisualGrounder.MIN_CROP_SPAN_NORM}).")

        val nl = normBox[0]
        val nt = normBox[1]
        val nr = normBox[2]
        val nb = normBox[3]
        val spanW = nr - nl
        val spanH = nb - nt

        fun valid() = canShare() && currentCrop(vd, targetObs.stateId) &&
            targetObs.pkg.isNotBlank() && vd.topPackage().trim() == targetObs.pkg &&
            targetObs.windowSig == quickWindowSig(displayId)
        fun stale() = ToolResult(false, "STALE_SCREEN: zoom source changed. Read the screen again.")
        if (!valid()) return stale()
        // Crop while the original is pinned. Never clone a full screen just to
        // extract one small region or let OCR recycle the retained original.
        fun crop(): Bitmap? = vd.observationFrames.copy(targetObs.stateId, vd.frameEpoch, vd.lastPixelHash) { src ->
            val l = (nl * src.width / 1000.0).roundToInt().coerceIn(0, (src.width - 2).coerceAtLeast(0))
            val t = (nt * src.height / 1000.0).roundToInt().coerceIn(0, (src.height - 2).coerceAtLeast(0))
            val r = (nr * src.width / 1000.0).roundToInt().coerceIn(l + 1, src.width)
            val b = (nb * src.height / 1000.0).roundToInt().coerceIn(t + 1, src.height)
            val region = Bitmap.createBitmap(src, l, t, r - l, b - t)
            if (region === src) src.copy(Bitmap.Config.ARGB_8888, false) else region
        }
        var cropped: Bitmap? = null
        var upscaled: Bitmap? = null
        return try {
            cropped = crop() ?: run {
                val epoch = if (vd.directGpuActive.value && !vd.supportsDirectGpuSurface()) 0L else vd.frameEpoch
                val full = vd.latestFullBitmapCopy()
                val raw = full ?: vd.latestPreviewBitmapCopy() ?: return stale()
                if (!vd.observationFrames.retain(targetObs.stateId, vd.frameEpoch, vd.lastPixelHash, raw,
                        if (full != null) epoch else 0L)) raw.recycle()
                crop() ?: return stale()
            }
            if (!currentCrop(vd, targetObs.stateId)) return stale()
            val cropW = cropped.width
            val cropH = cropped.height
            val reqOutW = args.intOrNull("output_width") ?: NocaVisualGrounder.DEFAULT_OUTPUT_WIDTH
            val (outW, outH) = NocaVisualGrounder.computeOutputDimensions(cropW, cropH, reqOutW)

            upscaled = Bitmap.createScaledBitmap(cropped, outW, outH, true)
                .let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true).also { _ -> it.recycle() } }

            val zoomId = "z${zoomSeq.incrementAndGet()}"
            val mapping = NocaVisualGrounder.ZoomMapping(
                zoomId = zoomId,
                displayId = displayId,
                sourceStateId = targetObs.stateId,
                sourcePkg = targetObs.pkg,
                sourceWindowSig = targetObs.windowSig,
                sourceFrameHash = targetObs.frameHash,
                originNl = nl,
                originNt = nt,
                spanNw = spanW,
                spanNh = spanH,
                cropWidthPx = cropW,
                cropHeightPx = cropH,
                outputWidthPx = outW,
                outputHeightPx = outH,
                createdAtMs = SystemClock.uptimeMillis(),
            )

            // Focused high-recall OCR on the upscaled region: unlocks magnifying-glass reading even for pure-text LLMs!
            val ocrBoxes = runCatching {
                withTimeoutOrNull(450L) {
                    ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(
                        source = upscaled,
                        maxSide = max(outW, outH).coerceAtLeast(720),
                        highRecall = true,
                        gameCanvasMode = true,
                    ).first
                }.orEmpty()
            }.getOrDefault(emptyList())

            // Draw subtle zoom-local 0..1000 coordinate grid lines (250 / 500 / 750) for surgical precision
            val jpeg = if (allowImage) {
                val canvas = Canvas(upscaled)
                val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.2f
                    color = 0x6638BDF8.toInt()
                }
                val tickBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = 0xAA0A0F1A.toInt()
                }
                val tickTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFE2E8F0.toInt()
                    textSize = 14f
                    isFakeBoldText = true
                }
                for (mark in intArrayOf(250, 500, 750)) {
                    val gx = outW * (mark / 1000f)
                    val gy = outH * (mark / 1000f)
                    canvas.drawLine(gx, 0f, gx, outH.toFloat(), gridPaint)
                    canvas.drawLine(0f, gy, outW.toFloat(), gy, gridPaint)
                    val label = mark.toString()
                    canvas.drawRect(gx + 2f, 2f, gx + 34f, 18f, tickBg)
                    canvas.drawText(label, gx + 4f, 15f, tickTxt)
                    canvas.drawRect(2f, gy + 2f, 34f, gy + 18f, tickBg)
                    canvas.drawText(label, 4f, gy + 15f, tickTxt)
                }
                if (targetObs.stateId == lastObsByDisplay[displayId]?.stateId && !vd.isSecureProtected) {
                    drawCanvasCode(vd, upscaled, targetObs.stateId, lastItemsByDisplay[displayId].orEmpty())
                }
                val baos = ByteArrayOutputStream(48 * 1024)
                upscaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } else null

            val body = buildString {
                appendLine("Zoomed screen=$slotId (#$displayId) zoom_id=$zoomId source_state=${targetObs.stateId} pkg=${targetObs.pkg}")
                appendLine("region=($nl,$nt..$nr,$nb) span=(${spanW}x${spanH}) out=${outW}x${outH} | Use tap(zoom_id=\"$zoomId\", nx=0..1000, ny=0..1000) OR full_nx = $nl + zoom_nx*$spanW/1000, full_ny = $nt + zoom_ny*$spanH/1000")
                if (SkydiveFeedback.noNativeItems(lastItemsByDisplay[displayId].orEmpty())) {
                    appendLine("On this canvas include frame_code from the zoom image when using coordinates. If missing, read the screen again.")
                }
                if (ocrBoxes.isNotEmpty()) {
                    appendLine("Zoom OCR (${ocrBoxes.size} hits, full-screen @nx,ny pre-mapped):")
                    for (box in ocrBoxes.take(32)) {
                        val txt = box.text.replace('\n', ' ').trim().take(72)
                        if (txt.isEmpty()) continue
                        val mapped = NocaVisualGrounder.mapCropRectNormToScreenNorm(mapping, box.leftNorm, box.topNorm, box.rightNorm, box.bottomNorm)
                        val zCx = ((box.leftNorm + box.rightNorm) / 2).coerceIn(0, 999)
                        val zCy = ((box.topNorm + box.bottomNorm) / 2).coerceIn(0, 999)
                        appendLine("- \"$txt\" zoom@($zCx,$zCy) -> full@(${mapped[4]},${mapped[5]})")
                    }
                } else {
                    appendLine("Zoom OCR: 0 text hits in region (inspect visual grid 250/500/750 on attached image).")
                }
            }
            // OCR may suspend across a new window, revoked ticket or protected screen.
            if (!valid()) return stale()
            registerZoomMapping(mapping)
            ToolResult(ok = true, text = body, imageBase64Jpeg = jpeg)
        } catch (t: Throwable) {
            ToolResult(false, "局部放大失败: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            if (upscaled != null && upscaled !== cropped && !upscaled.isRecycled) upscaled.recycle()
            if (cropped != null && !cropped.isRecycled) cropped.recycle()
        }
    }

    private fun currentZoomTarget(
        vd: SolVirtualDisplay, zoom: NocaVisualGrounder.ZoomMapping, nx: Int, ny: Int, canAct: () -> Boolean,
    ): Boolean {
        val epoch = vd.frameEpoch
        val width = vd.inputWidth
        val height = vd.inputHeight
        fun valid() = canAct() && !vd.isSecureProtected && vd.displayId == zoom.displayId &&
            currentCrop(vd, zoom.sourceStateId) && zoom.sourcePkg == vd.topPackage().trim() &&
            zoom.sourceWindowSig == quickWindowSig(vd.displayId) && vd.frameEpoch == epoch
        fun patch(image: Bitmap): IntArray? {
            if (image.isRecycled || image.width != width || image.height != height) return null
            val side = minOf(width, height, 81)
            val x = ((nx / 999.0) * (width - 1)).roundToInt()
            val y = ((ny / 999.0) * (height - 1)).roundToInt()
            return IntArray(side * side).also {
                image.getPixels(it, 0, side, (x - side / 2).coerceIn(0, width - side),
                    (y - side / 2).coerceIn(0, height - side), side, side)
            }
        }
        return vd.observationFrames.sameTarget(zoom.sourceStateId, epoch, vd.lastPixelHash, ::valid, ::patch) {
            if (vd.directGpuActive.value && !vd.supportsDirectGpuSurface()) vd.withFullFrameSnapshot(::patch)
            else vd.withTimedFrameSnapshot { bitmap, frame, _ -> if (frame == epoch) patch(bitmap) else null }
        }
    }

    private fun currentCrop(vd: SolVirtualDisplay, state: String): Boolean {
        val obs = lastObsByDisplay[vd.displayId] ?: return false
        return obs.stateId == state && obs.width == vd.inputWidth && obs.height == vd.inputHeight &&
            vd.aliveCached && vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE &&
            vd.observationFrames.matches(state, vd.frameEpoch, vd.lastPixelHash) &&
            lastItemsByDisplay[vd.displayId].orEmpty().none { it.isPassword } &&
            SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isEmpty()
    }

    private fun registerZoomMapping(mapping: NocaVisualGrounder.ZoomMapping) {
        zoomsById[mapping.zoomId] = mapping
        if (zoomsById.size > MAX_RETAINED_ZOOMS) {
            val oldest = zoomsById.values.minByOrNull { it.createdAtMs }
            if (oldest != null) zoomsById.remove(oldest.zoomId)
        }
    }

    private fun recordObservation(
        vd: SolVirtualDisplay,
        pkg: String,
        w: Int,
        h: Int,
        structureSig: String,
    ): NocaObservationLedger.Observation {
        val displayId = vd.displayId
        val (frameHash, lumaGrid) = vd.captureLumaBaseline()
        val winSig = quickWindowSig(displayId)
        val stateId = "s${stateSeq.incrementAndGet()}"
        val obs = NocaObservationLedger.Observation(
            stateId = stateId,
            displayId = displayId,
            pkg = pkg,
            windowSig = winSig,
            structureSig = structureSig,
            frameHash = frameHash,
            lumaGrid = lumaGrid,
            width = w,
            height = h,
            capturedAtMs = SystemClock.uptimeMillis(),
        )
        screenGuard.invalidate(displayId)
        vd.observationFrames.bind(stateId, vd.frameEpoch, vd.lastPixelHash)
        lastObsByDisplay[displayId] = obs
        obsByStateId[stateId] = obs
        if (obsByStateId.size > MAX_RETAINED_OBSERVATIONS) {
            val oldest = obsByStateId.values.minByOrNull { it.capturedAtMs }
            if (oldest != null) obsByStateId.remove(oldest.stateId)
        }
        return obs
    }

    /**
     * Automatic on-device OCR spatial fusion for pure-text LLMs (DeepSeek, built-in free credit, etc.)
     * on sparse, WebView, Flutter, game-canvas, or blank-body virtual screens.
     * Enriches [read] with clickable normalized `[id]` OCR elements so non-multimodal models achieve
     * full spatial perception on every virtual screen with zero settings or mode switching.
     */
    internal suspend fun enrichWithOcrIfNeeded(vd: SolVirtualDisplay, read: ScreenRead): ScreenRead {
        if (vd.isSecureProtected || !vd.aliveCached ||
            !shouldRunOcrFusion(read.items, read.sparse, read.hasWebView, read.hasCanvasSurface)) return read
        val bmp = vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy() ?: return read
        return try {
            val ocrBoxes = readOcrBoxes(bmp, read.items.isEmpty(), read.hasCanvasSurface)
            if ((ocrBoxes.isEmpty() && read.items.isNotEmpty()) || vd.isSecureProtected || !vd.aliveCached) read
            else mergeOcrBoxes(read, bmp, ocrBoxes)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private suspend fun readOcrBoxes(bmp: Bitmap, empty: Boolean, canvas: Boolean): List<ai.sol.next.vision.OcrBox> =
        try {
            // Cold OCR startup may exceed the fast enrichment timeout. When there are
            // no UI nodes this is the only available source for text-only models.
            withTimeoutOrNull(if (empty) 1_500L else 450L) {
                ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(
                    source = bmp,
                    maxSide = 960,
                    highRecall = true,
                    gameCanvasMode = empty || canvas,
                ).first
            }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }

    private fun gray(bmp: Bitmap, x: Int, y: Int): Int {
        val argb = bmp.getPixel(x, y)
        return (((argb ushr 16) and 255) * 3 + ((argb ushr 8) and 255) * 6 + (argb and 255)) / 10
    }

    private fun mergeOcrBoxes(read: ScreenRead, bmp: Bitmap, ocrBoxes: List<ai.sol.next.vision.OcrBox>): ScreenRead {
        val merged = ArrayList<UiItem>(read.items.size + ocrBoxes.size)
        merged.addAll(read.items)
        var nextId = (read.items.maxOfOrNull { it.id } ?: 0) + 1
        val w = read.width.coerceAtLeast(1)
        val h = read.height.coerceAtLeast(1)
        var added = 0
        for (box in ocrBoxes) {
            if (merged.size >= MAX_ITEMS) break
            val txt = box.text.replace('\n', ' ').trim().take(96)
            if (txt.isEmpty()) continue
            val nl = box.leftNorm.coerceIn(0, 999)
            val nt = box.topNorm.coerceIn(0, 999)
            val nr = box.rightNorm.coerceIn(nl, 999)
            val nb = box.bottomNorm.coerceIn(nt, 999)
            val nx = ((nl + nr) / 2).coerceIn(0, 999)
            val ny = ((nt + nb) / 2).coerceIn(0, 999)
            val duplicate = read.items.any { existing ->
                abs(existing.nx - nx) <= 45 && abs(existing.ny - ny) <= 35 &&
                    (existing.label.contains(txt, ignoreCase = true) || txt.contains(existing.label, ignoreCase = true))
            }
            if (duplicate) continue
            merged += UiItem(
                id = nextId++,
                role = "ocr",
                label = txt,
                hint = "",
                resId = "",
                className = "OCR",
                leftPx = ((nl / 999.0) * (w - 1)).roundToInt(),
                topPx = ((nt / 999.0) * (h - 1)).roundToInt(),
                rightPx = ((nr / 999.0) * (w - 1)).roundToInt(),
                bottomPx = ((nb / 999.0) * (h - 1)).roundToInt(),
                nx = nx,
                ny = ny,
                nl = nl,
                nt = nt,
                nr = nr,
                nb = nb,
                clickable = SkydiveFeedback.ocrTapCandidate(txt) &&
                    !SkydiveCanvasIds.statusLabel(txt) && !SkydiveFeedback.cornerFragment(txt, nl, nt, nr, nb),
                editable = false,
                checkable = false,
                checked = false,
                scrollable = false,
                focused = false,
                isPassword = false,
                isWebView = read.hasWebView,
            )
            added++
        }
        val targets = SkydiveCanvasTargets.attachImage(merged, read.stateId, bmp.width, bmp.height, w, h, bmp::getPixel) { x, y ->
            gray(bmp, x, y)
        }
        val controls = if (read.items.isEmpty() && !read.hasWebView &&
            targets.none { it.visual != null } && bmp.width.toLong() * bmp.height <= 5_000_000L) {
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val grid = SkydiveVisualGrid.detect(bmp.width, bmp.height, pixels)
            SkydiveGridTargets.attach(read, targets, bmp.width, bmp.height, grid, pixels) { x, y -> gray(bmp, x, y) }
        } else targets
        val sorted = canvasIds.assign(read, quickWindowSig(read.displayId), compactAndSortItems(controls)) {
            if (it.visual is SkydiveGridTargets.Cell) it.resId.toIntOrNull() else null
        }
        val prevSigs = lastSignaturesByDisplay[read.displayId].orEmpty()
        lastItemsByDisplay[read.displayId] = sorted
        lastSignaturesByDisplay[read.displayId] = sorted.mapTo(HashSet(sorted.size), ::itemSignature)
        val formatted = formatStructuredTree(read.pkg, w, h, sorted, prevSigs, ocrAdded = added, stateId = read.stateId)
        return read.copy(items = sorted, sparse = sorted.size <= 2, formattedTree = formatted)
    }

    internal fun readScreenTree(
        vd: SolVirtualDisplay, recordState: Boolean = true, refreshNodes: Boolean = false,
        sequenceRead: Boolean = false, needStructure: Boolean = !sequenceRead || recordState,
        freshShell: Boolean = false,
    ): ScreenRead {
        val displayId = vd.displayId
        val w = vd.inputWidth.coerceAtLeast(1)
        val h = vd.inputHeight.coerceAtLeast(1)
        val pkgFromVd = vd.topPackage().trim()
        val rawItems = ArrayList<UiItem>(80)
        var traversalLimited = false
        var detectedPkg = pkgFromVd
        var translatedRoot = false
        var hasWebView = false
        var hasCanvasSurface = false

        val a11y = SolOsAccessibilityService.instance
        if (a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windows = runCatching { a11y.windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
            val sorted = windows.sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                    .thenByDescending { it.isActive }
                    .thenByDescending { it.layer },
            )
            var visited = 0
            var nextId = 1
            val rect = Rect()
            for (win in sorted) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                    win.type != AccessibilityWindowInfo.TYPE_SYSTEM
                ) continue
                // Refresh only the application window on the controlled display.
                // A new frame can arrive before Android invalidates its cached descendants.
                var refreshEach = sequenceRead
                val root = runCatching {
                    val first = win.root ?: return@runCatching null
                    if (refreshNodes && win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && a11y.clearCachedSubtree(first)
                    ) {
                        refreshEach = false
                        win.root
                    } else first
                }.getOrNull() ?: continue
                if (detectedPkg.isBlank()) {
                    detectedPkg = root.packageName?.toString().orEmpty()
                }
                val stack = ArrayDeque<AccessibilityNodeInfo>()
                stack.add(root)
                while (stack.isNotEmpty() && visited < MAX_WALK_NODES && rawItems.size < MAX_RAW_ITEMS) {
                    val node = stack.removeLast()
                    visited++
                    try {
                        if (refreshEach && !runCatching { node.refresh() }.getOrDefault(false)) {
                            traversalLimited = true
                            break
                        }
                        val cls = node.className?.toString().orEmpty()
                        if (!hasWebView && cls.contains("WebView", ignoreCase = true)) hasWebView = true
                        if (!hasCanvasSurface && (cls.contains("SurfaceView", ignoreCase = true) ||
                            cls.contains("TextureView", ignoreCase = true) ||
                            cls.contains("FlutterView", ignoreCase = true) ||
                            cls.contains("UnityPlayer", ignoreCase = true) ||
                            cls.contains("Cocos2dx", ignoreCase = true))
                        ) {
                            hasCanvasSurface = true
                        }
                        val isVisible = node.isVisibleToUser
                        // Skip invisible offscreen RecyclerView subtrees early so dense e-commerce pages
                        // (Taobao/Douyin/Meituan) never truncate the visible bottom action bar.
                        if (!isVisible && node !== root) continue
                        if (isVisible) {
                            node.getBoundsInScreen(rect)
                            // Preserve evidence of a translated full-size window before clipping.
                            // Insets, partial dialogs and scrolling descendants are not evidence.
                            if (node === root && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                                translatedRoot = LaunchGeometry.translated(w, h, rect.left, rect.top, rect.right, rect.bottom)
                            }
                            val cl = rect.left.coerceIn(0, w)
                            val ct = rect.top.coerceIn(0, h)
                            val cr = rect.right.coerceIn(0, w)
                            val cb = rect.bottom.coerceIn(0, h)
                            val bw = cr - cl
                            val bh = cb - ct
                            if (bw >= 6 && bh >= 6) {
                                val password = node.isPassword || SolShellUiTree.isPasswordInputType(node.inputType)
                                val rawText = if (password) "[password]" else node.text?.toString().orEmpty().trim()
                                val desc = node.contentDescription?.toString().orEmpty().trim()
                                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    node.hintText?.toString().orEmpty().trim()
                                } else ""
                                val label = rawText.ifBlank { desc }.replace('\n', ' ').take(96)
                                val resId = node.viewIdResourceName?.substringAfterLast('/').orEmpty().take(40)
                                val interesting = node.isClickable || node.isEditable || node.isCheckable ||
                                    node.isScrollable || label.isNotBlank() || hint.isNotBlank()
                                if (interesting) {
                                    val cx = (cl + cr) / 2
                                    val cy = (ct + cb) / 2
                                    val nx = ((cx * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val ny = ((cy * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val nl = ((cl * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val nt = ((ct * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val nr = ((cr * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val nb = ((cb * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                                    val role = shortRole(cls, node.isEditable, node.isCheckable, node.isClickable, node.isScrollable)
                                    rawItems += UiItem(
                                        id = nextId++,
                                        role = role,
                                        label = label,
                                        hint = if (password) "" else hint.take(48),
                                        resId = resId,
                                        className = cls,
                                        leftPx = cl,
                                        topPx = ct,
                                        rightPx = cr,
                                        bottomPx = cb,
                                        nx = nx,
                                        ny = ny,
                                        nl = nl,
                                        nt = nt,
                                        nr = nr,
                                        nb = nb,
                                        clickable = node.isClickable,
                                        enabled = node.isEnabled,
                                        editable = node.isEditable,
                                        checkable = node.isCheckable,
                                        checked = node.isChecked,
                                        selected = node.isSelected,
                                        scrollable = node.isScrollable,
                                        focused = node.isFocused,
                                        isPassword = password,
                                        isWebView = hasWebView,
                                    )
                                }
                            }
                        }
                        if (visited >= MAX_WALK_NODES || rawItems.size >= MAX_RAW_ITEMS) break
                        val childCount = node.childCount
                        for (i in childCount - 1 downTo 0) {
                            val child = node.getChild(i)
                            if (child != null) stack.add(child) else if (sequenceRead) traversalLimited = true
                        }
                    } finally {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            @Suppress("DEPRECATION")
                            runCatching { node.recycle() }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    stack.forEach { runCatching { it.recycle() } }
                }
                if (visited >= MAX_WALK_NODES) traversalLimited = true
                // Lower windows can contain clickable controls behind the current app dialog.
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION || win.isFocused) break
            }
        }

        var shellWindowId: Int? = null
        // Shell UiAutomation TSV fallback when AccessibilityService isn't enabled or returns 0 nodes
        if (rawItems.isEmpty()) {
            val tsv = runCatching {
                val helper = app.bgHelper.currentShell()
                if (sequenceRead || freshShell) helper?.dumpFreshUiTreeTsv(displayId, w, h).orEmpty()
                else helper?.dumpUiTreeTsv(displayId, w, h).orEmpty()
            }.getOrDefault("")
            if (tsv.isNotBlank()) {
                var nextId = 1
                val treePackage = tsv.substringBefore('\n').takeIf { it.startsWith("#PKG=") }?.removePrefix("#PKG=").orEmpty()
                if (detectedPkg.isEmpty()) detectedPkg = treePackage
                for (line in tsv.lineSequence()) {
                    if (treePackage.isNotBlank() && treePackage != detectedPkg) break
                    if (rawItems.size >= MAX_RAW_ITEMS) break
                    val cols = line.split('\t')
                    if (cols.size >= 16) {
                        if (cols.size in 17..19 && cols.last().startsWith("w=") && rawItems.isEmpty()) {
                            shellWindowId = cols.last().drop(2).toIntOrNull()?.takeIf { it >= 0 }
                        }
                        val item = parseShellItem(cols, w, h, nextId) ?: continue
                        hasWebView = hasWebView || item.isWebView
                        hasCanvasSurface = hasCanvasSurface || SolTapSnap.isSparseSurfaceClass(item.className)
                        rawItems += item
                        nextId++
                        continue
                    }
                    if (cols.size !in 6..7) continue
                    val label = cols[0].trim().take(96)
                    val l = cols[1].toIntOrNull() ?: continue
                    val t = cols[2].toIntOrNull() ?: continue
                    val r = cols[3].toIntOrNull() ?: continue
                    val b = cols[4].toIntOrNull() ?: continue
                    val flags = cols[5]
                    if (r - l < 6 || b - t < 6) continue
                    val cx = (l + r) / 2
                    val cy = (t + b) / 2
                    val nx = ((cx * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                    val ny = ((cy * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)
                    rawItems += UiItem(
                        id = nextId++,
                        role = if (flags.contains('E')) "input" else if (flags.contains('C')) "btn" else "txt",
                        label = label,
                        hint = "",
                        resId = cols.getOrNull(6).orEmpty().take(40),
                        className = "",
                        leftPx = l,
                        topPx = t,
                        rightPx = r,
                        bottomPx = b,
                        nx = nx,
                        ny = ny,
                        nl = ((l * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999),
                        nt = ((t * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999),
                        nr = ((r * 999.0) / (w - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999),
                        nb = ((b * 999.0) / (h - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999),
                        clickable = flags.contains('C'),
                        editable = flags.contains('E'),
                        checkable = flags.contains('K'),
                        checked = flags.contains('V'),
                        scrollable = flags.contains('S'),
                        focused = flags.contains('F'),
                        isPassword = false,
                        isWebView = false,
                    )
                }
            }
        }

        // Compaction merges nearby identical texts for the model. A counter or button
        // must instead be unique in the unmerged tree, including on the final receipt.
        val compact = if (needStructure || !sequenceRead) compactAndSortItems(rawItems) else emptyList()
        val items = when {
            !sequenceRead -> compact
            traversalLimited || rawItems.size >= MAX_ITEMS -> emptyList()
            else -> rawItems
        }
        val structureSig = if (needStructure) structureSignature(compact) + (shellWindowId?.let { "|window=$it" } ?: "") else ""
        val stateId = if (recordState) {
            val prevSigs = lastSignaturesByDisplay[displayId].orEmpty()
            if (items.isNotEmpty()) canvasIds.clear(displayId)
            lastItemsByDisplay[displayId] = items
            lastSignaturesByDisplay[displayId] = items.mapTo(HashSet(items.size), ::itemSignature)
            val observation = recordObservation(vd, detectedPkg, w, h, structureSig)
            observation.stateId to prevSigs
        } else "" to lastSignaturesByDisplay[displayId].orEmpty()
        val interactiveCount = items.count { it.clickable || it.editable || it.checkable }
        val sparse = items.isEmpty() || interactiveCount <= 2
        val formatted = if (recordState) {
            formatStructuredTree(detectedPkg, w, h, items, stateId.second, ocrAdded = 0, stateId = stateId.first)
        } else ""
        return ScreenRead(displayId, detectedPkg, w, h, items, hasWebView, hasCanvasSurface, sparse, formatted, stateId.first, structureSig, shellWindowId, translatedRoot)
    }

    internal fun structureSignature(items: List<UiItem>): String = items.asSequence()
        .filter { it.clickable || it.editable || it.checkable || it.scrollable }
        .take(120)
        .joinToString("|") { item ->
            val cls = item.className.substringAfterLast('.').take(32)
            "$cls:${item.resId.takeLast(48)}:${item.role}:${item.nl / 25}:${item.nt / 25}:${item.nr / 25}:${item.nb / 25}:" +
                "${item.clickable}${item.editable}${item.checkable}${item.scrollable}"
        }

    private fun shortRole(
        cls: String,
        editable: Boolean,
        checkable: Boolean,
        clickable: Boolean,
        scrollable: Boolean,
    ): String = when {
        editable -> "input"
        checkable -> "toggle"
        cls.endsWith("Button") || cls.endsWith("ImageButton") -> "btn"
        cls.endsWith("ImageView") -> "img"
        cls.endsWith("TextView") -> if (clickable) "link" else "txt"
        cls.contains("WebView") -> "web"
        scrollable -> "list"
        clickable -> "item"
        else -> "view"
    }

    /** Ultra-fast (<2ms) Accessibility window signature for ripple-immune settle detection. */
    internal fun quickWindowSig(displayId: Int): String {
        val a11y = SolOsAccessibilityService.instance ?: return ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return runCatching {
            val wins = a11y.windowsOnAllDisplays.get(displayId).orEmpty().filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM
            }
            // Child count, title and keyboard visibility change as videos, carousels or IME animate.
            // Stable window IDs still detect a new modal even if the app kept input focus.
            wins.sortedByDescending { it.layer }.joinToString("|") { "${it.id}.${it.type}" }
        }.getOrDefault("")
    }

    /** Draws Skydive Set-of-Mark `[id]` boxes onto a scaled <= 720px upright JPEG and encodes to Base64. */
    private fun drawCanvasCode(vd: SolVirtualDisplay, image: Bitmap, state: String, items: List<UiItem>) {
        val code = SkydiveFeedback.canvasCode(
            screenGuard, vd.displayId, state, items, image.width, image.height,
            readable = vd.aliveCached && !vd.isSecureProtected &&
                vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE,
        ) ?: return
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 18f
            isFakeBoldText = true
        }
        val text = "frame_code $code"
        val width = (image.width - 8).toFloat()
        if (paint.measureText(text) > width) paint.textSize *= width / paint.measureText(text)
        canvas.drawRect(0f, 0f, paint.measureText(text) + 8f, 28f, paint)
        paint.color = Color.WHITE
        canvas.drawText(text, 4f, 21f, paint)
    }

    internal fun captureSetOfMarkJpeg(
        vd: SolVirtualDisplay,
        items: List<UiItem>,
        drawBoxes: Boolean,
        stateId: String = "",
    ): String? {
        if (vd.displayId <= 0 || vd.isSecureProtected || !vd.aliveCached || items.any { it.isPassword } ||
            vd.displayState.value != SolVirtualDisplay.DisplayContentState.ACTIVE) return null
        val capturedEpoch = if (vd.directGpuActive.value && !vd.supportsDirectGpuSurface()) 0L else vd.frameEpoch
        val full = vd.latestFullBitmapCopy()
        val raw = full ?: vd.latestPreviewBitmapCopy() ?: return null
        val retainKey = stateId.ifBlank { lastObsByDisplay[vd.displayId]?.stateId.orEmpty() }
        var transferred = false
        var scaled: Bitmap? = null
        return try {
            val maxEdge = if (items.any { it.visual is SkydiveGridTargets.Cell }) 1280 else 720
            val srcW = raw.width
            val srcH = raw.height
            val scale = if (max(srcW, srcH) > maxEdge) maxEdge.toFloat() / max(srcW, srcH).toFloat() else 1f
            val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
            val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)
            // Scaling to the original size may return raw itself. Never paint on the
            // frame used for future crops. Transfer it after encoding, without cloning it.
            val resized = Bitmap.createScaledBitmap(raw, dstW, dstH, true)
            scaled = if (resized !== raw && resized.isMutable) resized else {
                try { resized.copy(Bitmap.Config.ARGB_8888, true) ?: return null }
                finally { if (resized !== raw) resized.recycle() }
            }

            if (drawBoxes && items.isNotEmpty()) {
                val canvas = Canvas(scaled)
                val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2.2f
                }
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = 0xD90A0F1A.toInt()
                }
                val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 16f
                    isFakeBoldText = true
                }
                val rectF = RectF()
                val somItems = items.filter { it.clickable || it.editable || it.checkable }.take(45)
                for (it in somItems) {
                    if (it.visual is SkydiveGridTargets.Cell) {
                        // Keep icon interiors legible. The row/column listing carries exact IDs.
                        val marker = it.visual.target.kind == SkydiveVisualGrid.Kind.MARKER
                        txtPaint.textSize = if (marker) 15f else 13f
                        val tag = it.id.toString()
                        val cx = it.nx / 999f * dstW
                        val ty = (it.nt / 999f * dstH + 1).coerceIn(15f, dstH.toFloat())
                        val half = txtPaint.measureText(tag) / 2
                        bgPaint.color = if (marker) 0xFF076044.toInt() else 0xCC0A0F1A.toInt()
                        canvas.drawRect(cx - half - 2, ty - 15, cx + half + 2, ty + 1, bgPaint)
                        canvas.drawText(tag, cx - half, ty - 2, txtPaint)
                        bgPaint.color = 0xD90A0F1A.toInt()
                        txtPaint.textSize = 16f
                        continue
                    }
                    val l = (it.nl / 999f) * dstW
                    val t = (it.nt / 999f) * dstH
                    val r = (it.nr / 999f) * dstW
                    val b = (it.nb / 999f) * dstH
                    if (r - l < 4f || b - t < 4f) continue
                    boxPaint.color = when {
                        it.editable -> 0xFF2DD4BF.toInt()
                        it.checkable -> 0xFFF59E0B.toInt()
                        else -> 0xFF38BDF8.toInt()
                    }
                    rectF.set(l, t, r, b)
                    canvas.drawRoundRect(rectF, 4f, 4f, boxPaint)
                    val tag = it.id.toString()
                    val tw = txtPaint.measureText(tag)
                    val pw = tw + 8f
                    val ph = 20f
                    val tl = l.coerceIn(0f, (dstW - pw).coerceAtLeast(0f))
                    val tt = (t - ph + 2f).coerceIn(0f, (dstH - ph).coerceAtLeast(0f))
                    rectF.set(tl, tt, tl + pw, tt + ph)
                    canvas.drawRoundRect(rectF, 4f, 4f, bgPaint)
                    canvas.drawText(tag, tl + 4f, tt + ph - 4f, txtPaint)
                }
            }
            drawCanvasCode(vd, scaled, retainKey, items)
            val baos = ByteArrayOutputStream(40 * 1024)
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos) ||
                vd.displayState.value != SolVirtualDisplay.DisplayContentState.ACTIVE || !vd.aliveCached ||
                SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isNotEmpty()) return null
            val encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            transferred = vd.observationFrames.retain(retainKey, vd.frameEpoch, vd.lastPixelHash, raw, if (full != null) capturedEpoch else 0L)
            encoded
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== raw && !scaled.isRecycled) scaled.recycle()
            if (!transferred && !raw.isRecycled) raw.recycle()
        }
    }

    /**
     * Restores Display 0 top-focus safely after Accessibility or raw `input` actions on a VirtualDisplay,
     * preventing `mTopFocusedDisplayId` from lingering on a `DISPLAY_IME_POLICY_HIDE` VirtualDisplay and
     * silently suppressing the user's soft keyboard when tapping the chat input box during a task.
     */
    private fun restoreDisplay0FocusAfterSkydiveOp(displayId: Int) {
        if (displayId <= Display.DEFAULT_DISPLAY || !app.bgHelper.connected.value) return
        runCatching {
            app.bgHelper.runShellCommand("${SolBgShellService.INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX}$displayId")
        }
    }

    private fun tryImeEnterViaAccessibility(displayId: Int): CliSingleInput {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return CliSingleInput.UNSUPPORTED
        val a11y = SolOsAccessibilityService.instance ?: return CliSingleInput.UNSUPPORTED
        val root = a11y.rootOnDisplay(displayId) ?: return CliSingleInput.UNSUPPORTED
        var focused: AccessibilityNodeInfo? = null
        return try {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return CliSingleInput.UNSUPPORTED
            focused = node
            val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            SkydiveFeedback.ime(node.actionList.any { it.id == action }) { node.performAction(action) }
        } finally {
            if (focused != null && focused !== root) recycleCompat(focused)
            recycleCompat(root)
        }
    }

    private fun tryEditorClipboardAction(displayId: Int, action: String): Boolean {
        val a11y = SolOsAccessibilityService.instance ?: return false
        val root = a11y.rootOnDisplay(displayId) ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val ok = try {
            when (action) {
                "select_all" -> {
                    val len = focused?.text?.length ?: 0
                    if (focused != null && len > 0) {
                        val b = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                        }
                        focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                    } else false
                }
                "copy" -> focused?.performAction(AccessibilityNodeInfo.ACTION_COPY) == true
                "paste" -> focused?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
                else -> false
            }
        } catch (_: Throwable) {
            false
        } finally {
            if (focused != null && focused !== root) recycleCompat(focused)
            recycleCompat(root)
        }
        if (ok) restoreDisplay0FocusAfterSkydiveOp(displayId)
        return ok
    }

    /** Read-only evidence before the first canvas navigation. A cached frame
     * may attest a static page but cannot prove a moving producer is alive. */
    internal class CanvasNavigationGate {
        private class Sample(val page: ScreenRead, val target: UiItem, val window: String,
                           val frame: VirtualScreenFeed.Frame, val at: Long, val streaming: Boolean)
        private var anchor: Sample? = null

        fun waitLimit(beforeInput: Boolean): Long = if (beforeInput) 15_000L else 3_600L

        fun observe(page: ScreenRead, target: UiItem?, window: String, afterWindow: String,
                    before: VirtualScreenFeed.Frame, after: VirtualScreenFeed.Frame,
                    streaming: Boolean, now: Long): Boolean {
            val old = anchor
            anchor = null
            if (target == null || !target.clickable || !target.enabled || page.translatedRoot ||
                window != afterWindow) return false
            if (target.role != "ocr" && !page.hasCanvasSurface) return true
            fun unchanged(a: ByteArray?, b: ByteArray?) =
                a?.size == SkydiveFrameGrid.GRID_SIZE && b?.size == a.size &&
                    SkydiveFrameGrid.gridDiff(a,b) < SkydiveFrameGrid.MIN_CHANGED_CELLS &&
                    SkydiveFrameGrid.regionGridDiff(a,b,target.nl,target.nt,target.nr,target.nb) == 0
            if (page.stateId.isBlank() || before.epoch <= 0 || after.epoch < before.epoch ||
                !unchanged(before.grid,after.grid) || SkydiveFeedback.launchDisagreement(page.items) ||
                page.items.any { it.role == "ocr" && SkydiveFeedback.loadingText(it.label) }) return false
            fun actions(read: ScreenRead) = read.items.filter { it.role == "ocr" && it.clickable }
                .map { it.label to it.enabled }
            if (old == null || old.window != window || old.page.shellWindowId != page.shellWindowId ||
                !LaunchGeometry.sameGeometry(old.page,page) || old.target.copy(id = target.id) != target ||
                actions(old.page) != actions(page) ||
                !unchanged(old.frame.grid, before.grid) || !unchanged(old.frame.grid, after.grid) ||
                before.epoch < old.frame.epoch || now < old.at) {
                anchor = Sample(page,target,window,after,now,streaming)
                return false
            }
            anchor = old
            return now - old.at >= 180L && page.stateId != old.page.stateId &&
                (!(streaming || old.streaming) || before.epoch > old.frame.epoch)
        }
    }

    /** Launch animation changes individual screen-space bounds even when the
     * frame grid is already quiet and the 25-unit structural buckets match.
     * Only a new launch pays this cost. A static app need not draw again. */
    internal class LaunchGeometry(
        private val display: Int, private val pkg: String, private val initiallySettled: Boolean = true,
    ) {
        private var anchor: ScreenRead? = null
        private var window = ""
        private var since = 0L
        private var samples = 0
        private var quietMs = 0L
        private var lastPixels: ByteArray? = null
        private var lastMotion = 0L
        private var motionStart = 0L
        private var changes = 0
        private var continuous = false
        private var sawControls = false

        // A JPEG or OCR pass can span the last compositor frame. A cached
        // accessibility tree alone cannot attest controls after that cut.
        fun frameCurrent(pixels: ByteArray?): Boolean = !sawControls || continuous ||
            SkydiveFrameGrid.gridDiff(lastPixels, pixels) < 4

        // Never carry samples past a failed proof. Keep sawControls so an
        // empty tree cannot validate a screen that previously had buttons.
        fun restart() { anchor = null }

        fun matches(read: ScreenRead, signature: String): Boolean =
            !read.translatedRoot && window == signature && anchor?.let { sameGeometry(it, read) } == true

        fun observe(
            read: ScreenRead, signature: String, now: Long, allowSparse: Boolean = false,
            pixels: ByteArray? = null,
        ): Boolean {
            val controls = read.items.filter { it.actionable() }
            if (read.displayId != display || display <= 0 || pkg.isBlank() || read.pkg != pkg ||
                read.width <= 0 || read.height <= 0 || read.translatedRoot || SkydiveFeedback.clippedLaunch(read.items) ||
                SkydiveFeedback.slidingEditor(read.items) || controls.isEmpty() && sawControls
            ) {
                anchor = null
                return false
            }
            if (controls.isNotEmpty()) sawControls = true
            if (!matches(read, signature) || now < since) {
                anchor = read
                window = signature
                since = now
                lastPixels = pixels
                lastMotion = now
                changes = 0
                continuous = false
                samples = 1
                // A partially clipped two-column row can evade the original
                // offset heuristic. Never assume a particular app or midpoint.
                val left = controls.minOfOrNull { it.nl } ?: 0
                val right = 999 - (controls.maxOfOrNull { it.nr } ?: 999)
                val asymmetric = controls.size >= 2 && minOf(left, right) < 60 && abs(left - right) >= 12
                val offset = asymmetric || SkydiveFeedback.offsetControls(read.items)
                quietMs = when {
                    !initiallySettled && offset -> 340L
                    offset -> 200L
                    !initiallySettled && controls.isNotEmpty() -> 125L
                    else -> 84L
                }
                return false
            }
            samples++
            // The accessibility cache may repeat a mid-animation layout
            // while the compositor keeps drawing. Allow the tree to catch up.
            // A running video must not starve launch confirmation indefinitely.
            if (controls.isNotEmpty() && SkydiveFrameGrid.gridDiff(lastPixels, pixels) >= 4) {
                if (changes == 0 || now - lastMotion >= 84L) {
                    changes = 0
                    motionStart = now
                }
                changes++
                lastMotion = now
            }
            if (pixels != null) lastPixels = pixels
            // Only sustained animation may use the live-video fallback. In
            // particular a single late slide cannot inherit the age of a
            // previously static tree, even after the usual video deadline.
            continuous = changes >= 4 && lastMotion - motionStart >= 180L &&
                now - lastMotion < 84L && now - since >= maxOf(275L, quietMs + 140L)
            return (read.items.size >= 2 || allowSparse) && samples >= 3 && now - since >= quietMs &&
                (now - lastMotion >= 84L || continuous)
        }

        companion object {
            // The first OCR read can outlast the geometry budget. Give a late
            // scene change one new proof window, bounded by the original launch.
            fun secondProofDeadline(start: Long, now: Long): Long =
                minOf(start + 12_000L, now + 1_200L)

            fun translated(w: Int, h: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean =
                (right - left == w && left != 0) || (bottom - top == h && top != 0)

            private fun UiItem.actionable() = role != "ocr" && (clickable || editable || checkable || scrollable)

            fun sameGeometry(a: ScreenRead, b: ScreenRead): Boolean {
                if (a.displayId != b.displayId || a.pkg != b.pkg || a.width != b.width || a.height != b.height ||
                    a.structureSig != b.structureSig) return false
                return sameControls(a.items, b.items)
            }

            fun sameControls(a: List<UiItem>, b: List<UiItem>): Boolean {
                // Retain every pixel and every actionable node, including rows
                // beyond the structure signature's limit. Ignore clocks/video.
                val before = a.asSequence().filter { it.actionable() }.iterator()
                for (item in b) {
                    if (!item.actionable()) continue
                    if (!before.hasNext()) return false
                    val old = before.next()
                    if (old.role != item.role || old.resId != item.resId || old.className != item.className ||
                        old.clickable != item.clickable || old.editable != item.editable ||
                        old.checkable != item.checkable || old.scrollable != item.scrollable ||
                        old.leftPx != item.leftPx || old.topPx != item.topPx ||
                        old.rightPx != item.rightPx || old.bottomPx != item.bottomPx) return false
                }
                return !before.hasNext()
            }
        }
    }

    private val movingLaunch = ToolResult(false,
        "SCREEN_UNVERIFIED: launch controls still moving. Read the screen before acting. No tap was sent.")

    private suspend fun executeOpenApp(
        slotId: String,
        vd: SolVirtualDisplay,
        pkg: String,
        appLabel: String,
        attachPostScreen: Boolean,
        allowImage: Boolean = true,
        expectSpec: NocaStepExpectation.Spec? = null,
        foregroundOnly: Boolean = false,
        canAct: () -> Boolean,
    ): ToolResult {
        val displayId = vd.displayId
        val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
            ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
        if (d0Fg.equals(pkg, ignoreCase = true)) {
            return ToolResult(false, "「$appLabel」($pkg) 正在主屏前台使用，已避免抢占主屏。请先切回桌面或 Codex Go。")
        }
        app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
        ai.sol.next.skydive.SolSkydiveRecentApps.record(app, pkg)
        fun verifyLaunch(): ToolResult? {
            if (!canAct()) return expiredScreen()
            // The shell may briefly cache the last foreground task. A conflicting
            // application window on the target display vetoes that cached label.
            val root = runCatching { SolOsAccessibilityService.instance?.rootOnDisplay(displayId) }.getOrNull()
            val appWindow = try {
                root?.packageName?.toString().orEmpty()
            } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root?.recycle()
            }
            if ((appWindow.isBlank() || appWindow == pkg) && SkydiveFeedback.launchMatches(pkg, vd.topPackage(),
                    vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE,
                    vd.aliveCached && !vd.isSecureProtected && vd.displayId == displayId)) return null
            app.vscreenPool.updateSkydiveSlotProgress(slotId, "未确认目标应用，已暂停", status = "error")
            return ToolResult(false, "SCREEN_UNVERIFIED: $pkg is not confirmed on display #$displayId. Read the screen before acting.")
        }
        // A pure launch has no follow-up input. Validate the foreground display and
        // window twice, without requiring dynamic content (maps, clocks) to freeze.
        // Never leave a previous application's targets available for the next turn.
        val launchEpoch = vd.frameEpoch
        suspend fun foregroundReceipt(reused: Boolean): ToolResult {
            lastObsByDisplay.remove(displayId)
            lastItemsByDisplay.remove(displayId)
            vd.observationFrames.clear()
            screenGuard.invalidate(displayId)
            val until = SystemClock.uptimeMillis() + 1_500L
            var previous: Pair<String, Int?>? = null
            while (SystemClock.uptimeMillis() < until) {
                if (!canAct() || vd.displayId != displayId || vd.isSecureProtected ||
                    app.vscreenPool.isSlotHumanTakeover(slotId)) return expiredScreen()
                val seen = vd.frameSequence.value
                val window = quickWindowSig(displayId)
                val frame = vd.chatFrame()
                val read = readScreenTree(vd, recordState = false, refreshNodes = true, sequenceRead = true)
                val signature = window to read.shellWindowId
                if (read.pkg == pkg && read.displayId == displayId && read.items.isNotEmpty() &&
                    read.width == vd.inputWidth && read.height == vd.inputHeight && !read.translatedRoot &&
                    (window.isNotBlank() || read.shellWindowId != null) && window == quickWindowSig(displayId) &&
                    frame.atMs > 0L && (reused || frame.epoch > launchEpoch)) {
                    if (previous == signature) {
                        verifyLaunch()?.let { return it }
                        app.vscreenPool.updateSkydiveSlotProgress(slotId, "已打开 $appLabel", pkg, "idle")
                        return ToolResult(true, "已核实目标应用在前台。")
                    }
                    previous = signature
                } else previous = null
                awaitControlFrame(vd, minOf(40L, until - SystemClock.uptimeMillis()), seen)
            }
            return ToolResult(false, "未核实指定应用的前台窗口，未继续操作。")
        }
        val alreadyTop = vd.topPackage().equals(pkg, ignoreCase = true)
        if (alreadyTop && vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE) {
            val (_, curGrid) = vd.captureLumaBaseline()
            vd.boostPreview(2_400L)
            if (foregroundOnly) {
                vd.requestImmediateFrame()
                return foregroundReceipt(reused = true)
            }
            vd.requestImmediateFrameAndAwait(60L)
            verifyLaunch()?.let { return it }
            app.vscreenPool.updateSkydiveSlotProgress(slotId, "已就绪：$appLabel", pkg, "idle")
            return buildActionReply(
                vd = vd,
                header = "Already open: $appLabel ($pkg) on screen=$slotId (#$displayId) [0ms instant reuse]",
                changed = true,
                attachPostScreen = attachPostScreen,
                forceVisualOnNoChange = false,
                allowImage = allowImage,
                beforeGrid = curGrid,
                expectSpec = expectSpec,
            )
        }
        // Android can migrate an existing single-task activity to the requested display.
        // Check and reserve under the pool lock before issuing the launch.
        if (!app.vscreenPool.claimSkydiveLaunch(slotId, vd, pkg))
            return ToolResult(false, "该应用已在另一个虚拟屏中使用或本屏已变化，未移动应用。")
        app.vscreenPool.updateSkydiveSlotProgress(slotId, "Skydive 启动 $appLabel…", pkg, "running", "启动 $appLabel ($pkg)")
        val (beforeHash, beforeGrid) = vd.captureLumaBaseline()
        val beforeWin = quickWindowSig(displayId)
        if (!canAct()) return expiredScreen()
        val started = alreadyTop || vd.startApp(pkg) || vd.topPackage().equals(pkg, ignoreCase = true)
        if (!started) {
            app.vscreenPool.updateSkydiveSlotProgress(slotId, "启动失败：$appLabel", status = "error")
            return ToolResult(false, "无法在虚拟屏 #$displayId 启动「$appLabel」($pkg)。")
        }
        vd.setPreviewVisible(true)
        vd.boostPreview(4_500L)
        // Event-driven wait for foreground + non-black first frame (wakes immediately on frame arrival;
        // 6s ceiling covers heavy Chinese super-app cold starts like Taobao while warm apps return in <300ms!)
        val deadline = SystemClock.uptimeMillis() + 6_000L
        while (SystemClock.uptimeMillis() < deadline && vd.aliveCached) {
            if (!canAct()) return expiredScreen()
            // A frame can arrive while the foreground Binder query is in flight.
            val seq = vd.frameSequence.value
            val fg = vd.topPackage().ifBlank { SolOsAccessibilityService.foregroundPackageForDisplay(displayId) }
            if (fg.equals(pkg, ignoreCase = true) &&
                vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE
            ) {
                break
            }
            vd.requestImmediateFrame()
            withTimeoutOrNull(140L) { vd.frameSequence.first { it != seq } }
        }
        if (foregroundOnly) {
            restoreDisplay0FocusAfterSkydiveOp(displayId)
            return foregroundReceipt(reused = false)
        }
        val settle = vd.skydiveSettle(
            beforeHash = beforeHash,
            beforeGrid = beforeGrid,
            beforeWindowSig = beforeWin,
            minWaitMs = 30L,
            quietWindowMs = 60L,
            maxWaitMs = 350L,
            windowSigProvider = { quickWindowSig(displayId) },
        )
        restoreDisplay0FocusAfterSkydiveOp(displayId)
        // Only wait for an additional image if launch did not already publish
        // a live frame. The geometry and foreground receipts below are still mandatory.
        if (settle.changed && vd.frameEpoch > launchEpoch &&
            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE) vd.requestImmediateFrame()
        else vd.requestImmediateFrameAndAwait(160L)
        // The preview can be settled before WindowManager stops transforming
        // accessibility coordinates. Never reuse a cached sample as confirmation.
        val geometry = LaunchGeometry(displayId, pkg, initiallySettled = settle.settled)
        val startedProbing = SystemClock.uptimeMillis()
        var deadlineForProof = startedProbing + 1_200L
        app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
        // A slide may finish during the final tree/OCR read. Re-observe the
        // same display once without launching again, tapping or replaying
        // any expectation. Never retry an expired or unrelated result.
        for (attempt in 0..1) {
            if (attempt > 0) {
                if (SystemClock.uptimeMillis() >= deadlineForProof) break
                verifyLaunch()?.let { return it }
                geometry.restart()
            }
            val until = if (attempt == 0) startedProbing + 650L else deadlineForProof
            var stable = false
            while (true) {
                if (!canAct() || !vd.aliveCached || vd.isSecureProtected || vd.displayId != displayId)
                    return expiredScreen()
                val seen = vd.frameSequence.value
                val signature = quickWindowSig(displayId)
                val probe = readScreenTree(vd, recordState = false, refreshNodes = true)
                val now = SystemClock.uptimeMillis()
                val remaining = until - now
                if (geometry.observe(probe, signature, now, allowSparse = remaining <= 100L,
                        pixels = vd.captureLumaBaseline().second) &&
                    quickWindowSig(displayId) == signature) {
                    stable = true
                    break
                }
                if (remaining <= 0L) break
                awaitControlFrame(vd, remaining, seen)
            }
            if (!stable) continue
            verifyLaunch()?.let { return it }
            val reply = buildActionReply(
                vd = vd,
                launch = geometry,
                header = "Opened $appLabel ($pkg) on screen=$slotId (#$displayId) [settled=${settle.settled} ${settle.elapsedMs}ms]",
                changed = true,
                attachPostScreen = attachPostScreen,
                forceVisualOnNoChange = false,
                allowImage = allowImage,
                beforeGrid = beforeGrid,
                expectSpec = expectSpec,
            )
            if (reply === movingLaunch && attempt == 0 && expectSpec?.hasAnyAssertion != true) {
                deadlineForProof = LaunchGeometry.secondProofDeadline(startedProbing, SystemClock.uptimeMillis())
                continue
            }
            if (reply.ok) app.vscreenPool.updateSkydiveSlotProgress(slotId, "已打开 $appLabel", pkg, "idle")
            else app.vscreenPool.updateSkydiveSlotProgress(slotId, "请核对当前画面", status = "error")
            return reply
        }
        app.vscreenPool.updateSkydiveSlotProgress(slotId, "画面尚未稳定，请重新读取", status = "error")
        return movingLaunch
    }

    private fun loadLaunchableAppIndex(force: Boolean): List<Pair<String, String>> {
        val now = SystemClock.uptimeMillis()
        val existing = cachedAppIndex
        if (!force && existing.isNotEmpty() && now - cachedAppIndexAtMs < APP_INDEX_TTL_MS) {
            return existing
        }
        val pm = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_ALL) }.getOrNull().orEmpty()
        val seen = HashSet<String>(resolved.size)
        val fresh = ArrayList<Pair<String, String>>(resolved.size)
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull().orEmpty().ifBlank { pkg }
            fresh += pkg to label
        }
        if (fresh.isNotEmpty()) {
            cachedAppIndex = fresh
            cachedAppIndexAtMs = now
        }
        return fresh
    }

    private fun listInstalledAppsResult(query: String): ToolResult {
        val index = loadLaunchableAppIndex(force = false)
        val matched = filterInstalledApps(index, query)
        val helperState = if (app.bgHelper.connected.value) "connected" else "disconnected"
        return ToolResult(
            ok = true,
            text = buildString {
                if (query.isBlank()) {
                    appendLine("Installed launchable apps (showing ${matched.size} of ${index.size}, vscreen_helper=$helperState):")
                } else {
                    appendLine("Installed apps matching '$query' (${matched.size} found, vscreen_helper=$helperState):")
                }
                if (matched.isEmpty()) {
                    appendLine("(none matched '$query'; try a shorter keyword or omit query to list installed apps, or use op='open_url' in the real mobile browser)")
                } else {
                    matched.forEach { (pkg, label) -> appendLine("- $label ($pkg)") }
                }
            }.trim(),
        )
    }

    private fun formatInstalledAppSuggestions(query: String): String {
        val index = loadLaunchableAppIndex(force = false)
        val hints = filterInstalledApps(index, query, limit = 8)
        if (hints.isEmpty()) return ""
        return "本机已安装的相关应用：" + hints.joinToString("、") { (pkg, label) -> "$label ($pkg)" }
    }

    private fun resolveAppPackage(query: String): Pair<String, String>? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val pm = app.packageManager
        // 1. O(1) <1ms direct package check when query already looks like a package name
        if (clean.contains('.') && pm.getLaunchIntentForPackage(clean) != null) {
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(clean, 0)).toString()
            }.getOrDefault(clean)
            return clean to label
        }
        // 2. O(1) <1ms built-in Chinese/English popular app alias table
        val aliasPkg = lookupFastAppAlias(clean)
        if (aliasPkg != null && pm.getLaunchIntentForPackage(aliasPkg) != null) {
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(aliasPkg, 0)).toString()
            }.getOrDefault(clean)
            return aliasPkg to label
        }
        // 3. Cached launchable app index (avoids repeated 200-600ms full PackageManager scans)
        val index = loadLaunchableAppIndex(force = false)
        index.firstOrNull { (_, label) -> label.equals(clean, ignoreCase = true) }?.let { return it }
        index.firstOrNull { (_, label) -> label.contains(clean, ignoreCase = true) }?.let { return it }
        index.firstOrNull { (pkg, _) -> pkg.equals(clean, ignoreCase = true) }?.let { return it }
        // 4. Fallback to SolOsAccessibilityService full resolver
        SolOsAccessibilityService.resolveInstalledPackage(app, clean, allowPartial = true)?.let { return it }
        return null
    }

    private fun recycleCompat(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun JsonObject.str(key: String): String =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

    private fun JsonObject.intOrNull(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.booleanOrNull

    companion object {
        const val TOOL_NAME = "sol_vscreen_skydive"

        /** Wait for a quiet run of produced frames, never for a particular application state. */
        internal suspend fun observeMarkerFrames(
            now: () -> Long, read: () -> VirtualScreenFeed.Frame?, wait: suspend (Long) -> Unit,
        ): ByteArray? {
            val start = now()
            val deadline = start + 750L
            var anchor: VirtualScreenFeed.Frame? = null
            var lastEpoch = -1L
            var changedAgain = false
            while (true) {
                val frame = read() ?: return null
                val grid = frame.grid ?: return null
                val time = now()
                if (time > deadline || grid.size != SkydiveFrameGrid.GRID_SIZE ||
                    frame.epoch < lastEpoch || frame.atMs <= 0L) return null
                lastEpoch = frame.epoch
                val pinned = anchor
                if (pinned == null || SkydiveFrameGrid.gridDiff(pinned.grid, grid) != 0) {
                    changedAgain = pinned != null
                    anchor = frame
                } else if (frame.epoch > pinned.epoch && frame.atMs - pinned.atMs >= 130L &&
                    time - frame.atMs in 0L..130L && time - start >= (if (changedAgain) 320L else 500L)) {
                    return grid
                }
                if (time >= deadline) return null
                wait(deadline - time)
            }
        }

        internal fun markerReceiptCurrent(settled: ByteArray, observed: ByteArray?, live: ByteArray?): Boolean =
            settled.size == SkydiveFrameGrid.GRID_SIZE && observed?.size == settled.size &&
                live?.size == settled.size && SkydiveFrameGrid.gridDiff(settled, observed) == 0 &&
                SkydiveFrameGrid.gridDiff(observed, live) == 0 && SkydiveFrameGrid.gridDiff(settled, live) == 0

        internal fun currentRecovery(
            read: ScreenRead, latest: NocaObservationLedger.Observation?, display: Int,
            pkg: String, window: String, width: Int, height: Int,
        ): Boolean = latest != null && display > 0 && read.displayId == display && latest.displayId == display &&
            read.stateId.isNotBlank() && read.stateId == latest.stateId &&
            pkg.isNotBlank() && read.pkg == pkg && latest.pkg == pkg && latest.windowSig == window &&
            read.width == width && read.height == height && latest.width == width && latest.height == height &&
            read.structureSig == latest.structureSig

        // A control number can change on refresh. Offer a reference only for
        // the identical unique native button in the same window and row.
        internal fun unsentTarget(
            prior: NocaObservationLedger.Observation, items: List<UiItem>, id: Int,
            fresh: ScreenRead, window: String,
        ): Int? {
            if (prior.displayId != fresh.displayId || prior.pkg.isBlank() || prior.pkg != fresh.pkg ||
                window.isBlank() || prior.windowSig != window || prior.width != fresh.width ||
                prior.height != fresh.height || fresh.hasWebView || fresh.hasCanvasSurface) return null
            val old = items.singleOrNull { it.id == id } ?: return null
            if (old.checkable || SkydiveFeedback.signInControl(old.label) ||
                exactTextTap(items, old.label) != old) return null
            val now = exactTextTap(fresh.items, old.label) ?: return null
            return now.id.takeIf { SkydiveFeedback.sameBatchTarget(items, fresh.items, id, now.id) }
        }

        /** A failed guard returns exactly one recovery payload, even in the middle
         * of a batch. Recheck after JPEG encoding before attaching either output. */
        internal fun staleReply(
            op: String, reason: String, read: ScreenRead,
            current: () -> Boolean, unsentElement: Int? = null, capture: () -> String?,
        ): ToolResult {
            val valid = current()
            val image = if (valid) capture() else null
            val share = valid && current()
            val next = when {
                !share -> "Screen changed again. Use read_screen on the original virtual screen before continuing."
                read.items.isEmpty() && image == null -> "No readable target. Request user takeover."
                op == "tap" && unsentElement != null ->
                    "Current step NOT executed. Do not advance. Recheck the same target [${unsentElement}] " +
                        "on expected_state=${read.stateId} before deciding whether to tap."
                else -> "Current step NOT executed. Do not advance. Verify prior effects and locate the target again using expected_state=${read.stateId}."
            }
            val body = buildString {
                if (share && reason == "explicit observation expired or mismatched") {
                    append("Invalid observation ID. expected_state must be copied literally from the latest screen, ")
                    append("never a page name. Recheck the target on this image. Current field: ")
                    append(JsonObject(mapOf("expected_state" to JsonPrimitive(read.stateId)))).append(". ")
                }
                append(next)
                append(" Never replay prior steps, reuse old coordinates or use system capture/input.")
                if (share) append('\n').append(read.formattedTree)
            }
            return ToolResult(
                ok = false,
                text = "STALE_SCREEN: $op not sent. $reason\n$body",
                imageBase64Jpeg = if (share) image else null,
                postScreen = body,
            )
        }

        private const val MAX_WALK_NODES = 700
        private const val MAX_RAW_ITEMS = 240
        private const val MAX_ITEMS = 160
        private const val TEXT_TAP_RETRY = "TEXT_TARGET_UNVERIFIED: 文字点击只支持唯一、安全且未变化的可点击标签。请先 read_screen 核实结果，再按需使用最新 element，不要猜坐标或重复点击。"
        internal val TEXT_TAP_CONFLICTS = setOf("element", "id", "nx", "ny", "x", "y", "zx", "zy", "zoom_id", "frame_code")

        internal fun exactTextTap(items: List<UiItem>, text: String): UiItem? {
            val query = text.trim()
            if (query.length !in 1..95 || items.size >= MAX_ITEMS) return null
            val item = items.singleOrNull { it.label.trim().equals(query, ignoreCase = true) } ?: return null
            if (!item.clickable || !item.enabled || item.editable || item.scrollable || item.isWebView ||
                item.role == "ocr" || item.label.length >= 96 || item.rightPx - item.leftPx < 6 ||
                item.bottomPx - item.topPx < 6 || item.nx !in item.nl..item.nr || item.ny !in item.nt..item.nb ||
                !SkydiveActionPolicy.allowsReplay(query, item.checkable, item.isPassword) ||
                !SkydiveActionPolicy.allowsReplay(item.hint + " " + item.resId, false, false)) return null
            if (items.any { it !== item && item.nx in it.nl..it.nr && item.ny in it.nt..it.nb &&
                    (it.clickable || it.isPassword || it.editable || it.checkable || it.label.isNotBlank()) }) return null
            return item
        }
        private const val MAX_BATCH_STEPS = 12
        private const val APP_INDEX_TTL_MS = 60_000L
        private const val MAX_RETAINED_OBSERVATIONS = 24
        private const val MAX_RETAINED_ZOOMS = 16
        internal val ALLOWED_BATCH_OPS = setOf(
            "open_app", "open_url", "read_screen", "zoom", "tap", "double_tap", "long_press",
            "type_text", "scroll", "swipe", "path_drag", "pinch", "press", "wait_for",
            "find", "collect", "screenshot", "annotate_screen",
        )

        /** SolShellUiTree returns normalized centers, not pixel bounds. Older helpers do not
         * include bounds: use only the observed center instead of guessing a hit rectangle. */
        internal fun parseShellItem(cols: List<String>, w: Int, h: Int, id: Int): UiItem? {
            if (w < 2 || h < 2 || cols.size < 16 || cols[11] != "1" || (cols[15].toIntOrNull() ?: 0) <= 0) return null
            val nx = cols[13].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
            val ny = cols[14].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
            val cx = (nx / 999.0 * (w - 1)).roundToInt()
            val cy = (ny / 999.0 * (h - 1)).roundToInt()
            val row = if (cols.size > 16 && cols.last().startsWith("w=")) cols.dropLast(1) else cols
            val disabled = SolShellUiTree.disabledTsvRow(row)
            val data = if (disabled) row.dropLast(1) else row
            val container = data.lastOrNull()?.takeIf { data.size in 18..19 && it.startsWith("a=") }
                ?.drop(2)?.toIntOrNull()?.takeIf { it in -720..720 && it != 0 }
            val fields = if (container != null) data.dropLast(1) else data
            val bounds = if (fields.size == 18 && CliTreeElements.shellMarker(fields) != 0)
                fields[17] else fields.getOrNull(16)
            val b = bounds?.takeIf { it.startsWith("b=") }?.substring(2)?.split(',')
            val left = b?.getOrNull(0)?.toIntOrNull() ?: cx
            val top = b?.getOrNull(1)?.toIntOrNull() ?: cy
            val right = b?.getOrNull(2)?.toIntOrNull() ?: cx + 1
            val bottom = b?.getOrNull(3)?.toIntOrNull() ?: cy + 1
            if (left !in 0 until right || right > w || top !in 0 until bottom || bottom > h) return null
            val password = cols[12] == "1"
            val label = if (password) "[password]" else cols[1].ifBlank { cols[2] }.take(96)
            val hint = if (password) "" else cols[3].take(48)
            val clickable = cols[5] == "1"
            val editable = cols[6] == "1"
            val checkable = cols[7] == "1"
            val scrollable = cols[9] == "1"
            val web = cols[0].contains("WebView", ignoreCase = true)
            if (!clickable && !editable && !checkable && !scrollable && label.isBlank() && hint.isBlank() &&
                !SolTapSnap.isSparseSurfaceClass(cols[0])) return null
            val role = when {
                password -> "pwd"
                editable -> "input"
                checkable -> "toggle"
                clickable -> "btn"
                scrollable -> "list"
                web -> "web"
                else -> "txt"
            }
            fun norm(value: Int, size: Int) = (value * 999.0 / (size - 1)).roundToInt().coerceIn(0, 999)
            return UiItem(id, role, label, hint, cols[4].substringAfterLast('/').take(40), cols[0],
                left, top, right, bottom, nx, ny, norm(left, w), norm(top, h), norm(right, w), norm(bottom, h),
                clickable, editable, checkable, cols[8] == "1", scrollable, b?.getOrNull(4) == "1", password, web,
                enabled = !disabled, selected = cols[10] == "1", shellContainer = if (b?.size == 5) container ?: 0 else 0)
        }

        /** Picks one smallest actionable node under the point, rejecting tied and oversized targets. */
        internal fun selectUnambiguousAccessibilityClickLeaf(
            candidates: List<AccessibilityClickCandidate>,
            px: Int,
            py: Int,
            maxArea: Long,
            longPress: Boolean = false,
        ): Int? {
            val matches = candidates.withIndex().filter { (_, candidate) ->
                candidate.visible && candidate.enabled &&
                    (if (longPress) candidate.longClickable else candidate.clickable || candidate.checkable) &&
                    !SolTapSnap.isSparseSurfaceClass(candidate.className) &&
                    candidate.bounds.contains(px, py) && candidate.bounds.area() in 1 until maxArea
            }
            val smallestArea = matches.minOfOrNull { it.value.bounds.area() } ?: return null
            val leaves = matches.filter { it.value.bounds.area() == smallestArea }
            val selected = leaves.singleOrNull() ?: return null
            if (matches.any { !it.value.bounds.encloses(selected.value.bounds) }) return null
            return selected.index
        }

        /**
         * Safely dispatches ACTION_CLICK to one unambiguous, smallest accessibility leaf at a
         * display-local point. The caller must already have applied its sensitive-action guard.
         */
        internal fun clickUnambiguousAccessibilityLeafAtPoint(
            displayId: Int,
            px: Int,
            py: Int,
            longPress: Boolean = false,
        ): Boolean {
            if (displayId <= Display.DEFAULT_DISPLAY || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val a11y = SolOsAccessibilityService.instance ?: return false
            val root = a11y.rootOnDisplay(displayId) ?: return false
            fun recycleNode(node: AccessibilityNodeInfo) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    runCatching { node.recycle() }
                }
            }
            val nodes = ArrayList<AccessibilityNodeInfo>()
            val candidates = ArrayList<AccessibilityClickCandidate>()
            val candidateNodeIndexes = ArrayList<Int>()
            val rect = Rect()
            val rootBounds = Rect()
            val maxArea = try {
                root.getBoundsInScreen(rootBounds)
                (rootBounds.width().toLong() * rootBounds.height().toLong() * 45L / 100L).coerceAtLeast(1L)
            } catch (_: Throwable) {
                0L
            }
            if (maxArea <= 1L) {
                recycleNode(root)
                return false
            }
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.add(root)
            var visited = 0
            try {
                while (stack.isNotEmpty() && visited < MAX_WALK_NODES) {
                    val node = stack.removeLast()
                    nodes += node
                    visited++
                    if (runCatching { SolTapSnap.isSparseSurfaceClass(node.className?.toString().orEmpty()) }.getOrDefault(false)) {
                        node.getBoundsInScreen(rect)
                        if (node.isVisibleToUser && rect.contains(px, py)) return false
                    } else {
                        if (runCatching { node.getBoundsInScreen(rect) }.isSuccess) {
                            val bounds = SolTapSnap.Box(rect.left, rect.top, rect.right, rect.bottom)
                            val isVisible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                            val isEnabled = runCatching { node.isEnabled }.getOrDefault(false)
                            val isClickable = runCatching { node.isClickable }.getOrDefault(false)
                            val isLongClickable = runCatching { node.isLongClickable }.getOrDefault(false)
                            val isCheckable = runCatching { node.isCheckable }.getOrDefault(false)
                            candidates += AccessibilityClickCandidate(
                                bounds = bounds,
                                className = runCatching { node.className?.toString().orEmpty() }.getOrDefault(""),
                                clickable = isClickable,
                                longClickable = isLongClickable,
                                checkable = isCheckable,
                                enabled = isEnabled,
                                visible = isVisible,
                            )
                            candidateNodeIndexes += nodes.lastIndex
                        }
                        val childCount = runCatching { node.childCount }.getOrDefault(0)
                        for (index in childCount - 1 downTo 0) {
                            runCatching { node.getChild(index) }.getOrNull()?.let(stack::add)
                        }
                    }
                }
                if (stack.isNotEmpty()) return false
                val selectedIndex = selectUnambiguousAccessibilityClickLeaf(candidates, px, py, maxArea, longPress) ?: return false
                val nodeIndex = candidateNodeIndexes.getOrNull(selectedIndex) ?: return false
                val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                return runCatching { nodes[nodeIndex].performAction(action) }.getOrDefault(false)
            } finally {
                nodes.forEach(::recycleNode)
                stack.forEach(::recycleNode)
            }
        }

        internal fun itemSignature(it: UiItem): String =
            "${it.role}:${it.label.take(36)}:${it.nx / 24}:${it.ny / 24}:${it.checked}"

        /**
         * Gates Tier-2 tap auto-recovery strictly on true zero-reaction.
         *
         * `SkydiveFrameGrid` requires `>= 2` changed cells (`MIN_CHANGED_CELLS = 2`) to ignore
         * full-button ripples, so tapping a tiny checkbox, switch, or heart icon often flips only
         * 1 grid cell (`diffCells == 1`) or shifts the quantized FNV hash (`finalHash != beforeHash`).
         * Escalating to Tier-2 on those subtle changes would re-tap and un-toggle the control!
         */
        internal fun shouldEscalateTier2Tap(
            changed: Boolean,
            diffCells: Int,
            beforeHash: Long,
            finalHash: Long,
            windowChanged: Boolean,
        ): Boolean {
            if (changed || windowChanged || diffCells > 0) return false
            if (beforeHash != 0L && finalHash != 0L && finalHash != beforeHash) return false
            return true
        }

        internal fun shouldEscalateZeroReaction(
            changed: Boolean,
            diffCells: Int,
            beforeHash: Long,
            afterHash: Long,
            windowChanged: Boolean,
        ): Boolean = !changed && !windowChanged && diffCells == 0 &&
            (beforeHash == 0L || afterHash == 0L || beforeHash == afterHash)

        internal fun matchesEnteredText(
            actual: String?,
            expected: String,
            allowEditorParagraphIndent: Boolean = false,
        ): Boolean {
            if (actual == null) return false
            fun normalize(value: String): String = java.text.Normalizer.normalize(
                value.replace('\u00A0', ' '),
                java.text.Normalizer.Form.NFC,
            )
            val live = normalize(actual)
            val target = normalize(expected)
            if (live == target) return true
            // Pre-write checks must remain strictly exact so trimming/whitespace edits are never skipped.
            if (!allowEditorParagraphIndent) return false
            if (target == target.trim(' ') && live.trim(' ') == target) return true
            // Post-write readback ONLY: Chinese novel/article editors (e.g. Fanqie Writer) auto-insert
            // full-width CJK paragraph indentation (\u3000) at line starts and normalize CRLF / blank
            // lines between paragraphs. Preserve ALL ASCII spaces, tabs, code indentation, word
            // separators, and exact trailing newline counts so whitespace edits are never skipped.
            if (target.length >= 80) {
                fun normalizeCjkParagraphIndent(s: String): String {
                    val lf = s.replace("\r\n", "\n").replace('\r', '\n')
                    val trailingNl = lf.takeLastWhile { it == '\n' }
                    val body = lf.dropLast(trailingNl.length)
                    val lines = body.split('\n')
                        .map { it.trimStart('\u3000') }
                        .filter { it.isNotEmpty() }
                    return lines.joinToString("\n") + trailingNl
                }
                if (normalizeCjkParagraphIndent(live) == normalizeCjkParagraphIndent(target)) return true
            }
            return false
        }

        internal fun shellSwipeCommand(
            displayId: Int,
            width: Int,
            height: Int,
            x1: Int,
            y1: Int,
            x2: Int,
            y2: Int,
            durationMs: Long,
        ): String? {
            if (displayId <= Display.DEFAULT_DISPLAY || width < 2 || height < 2) return null
            fun px(norm: Int, size: Int): Int = ((norm.coerceIn(0, 999) / 999.0) * (size - 1)).roundToInt()
            return "/system/bin/input -d $displayId swipe ${px(x1, width)} ${px(y1, height)} ${px(x2, width)} ${px(y2, height)} ${durationMs.coerceIn(80L, 2_000L)}"
        }

        /**
         * Determines whether on-device OCR spatial fusion should enrich the virtual screen tree:
         * triggers on sparse trees, WebViews, explicit Canvas/SurfaceView/Flutter/Game surfaces, OR
         * whenever the main `BODY` zone (`ny in 150..850`) contains fewer than 3 labeled elements
         * (catches board games like 天天象棋, live-stream cards, and custom mini-programs even when
         * top/bottom chrome bars have 6+ native buttons).
         */
        internal fun shouldRunOcrFusion(
            items: List<UiItem>,
            sparse: Boolean,
            hasWebView: Boolean,
            hasCanvasSurface: Boolean,
        ): Boolean {
            if (sparse || hasWebView || hasCanvasSurface || items.size < 6) return true
            val bodyLabeled = items.count { it.ny in 150..850 && (it.label.isNotBlank() || it.hint.isNotBlank()) }
            return bodyLabeled < 3
        }

        /**
         * Compacts noisy Android Accessibility trees for super-apps (Taobao, Douyin, WeChat, Meituan):
         * 1. Hoists short child text labels onto unlabeled clickable wrappers inside the same bounding box,
         *    and drops redundant non-clickable duplicate children so clickable `[id]` buttons carry exact labels.
         * 2. Deduplicates overlapping identical elements within ±18 normalized coords.
         * 3. Sorts in natural reading order (`row = ny / 28`, then `nx`) and re-indexes `[1..N]`.
         */
        internal fun compactAndSortItems(raw: List<UiItem>): List<UiItem> {
            if (raw.isEmpty()) return emptyList()
            val consumedChildIndices = HashSet<Int>()
            val hoisted = ArrayList<UiItem>(raw.size)

            for (i in raw.indices) {
                val it = raw[i]
                if ((it.clickable || it.checkable) && !it.editable && it.label.isEmpty() && it.hint.isEmpty()) {
                    val area = (it.nr - it.nl).coerceAtLeast(1) * (it.nb - it.nt).coerceAtLeast(1)
                    // Only hoist for button/card-sized wrappers (not full-screen containers)
                    if (area <= 320_000) {
                        val parts = ArrayList<String>(3)
                        for (j in raw.indices) {
                            if (i == j || j in consumedChildIndices) continue
                            val child = raw[j]
                            if (child.clickable || child.editable || child.checkable || child.label.isEmpty()) continue
                            val inside = child.nl >= it.nl - 8 && child.nt >= it.nt - 8 &&
                                child.nr <= it.nr + 8 && child.nb <= it.nb + 8
                            if (inside) {
                                if (parts.size < 3 && child.label !in parts) parts += child.label
                                consumedChildIndices += j
                            }
                        }
                        if (parts.isNotEmpty()) {
                            hoisted += it.copy(label = parts.joinToString(" · ").take(96))
                            continue
                        }
                    }
                }
                hoisted += it
            }

            val deduped = ArrayList<UiItem>(hoisted.size)
            for (i in hoisted.indices) {
                if (i in consumedChildIndices) continue
                val it = hoisted[i]
                // Drop pure empty non-interactive layout wrappers
                if (it.label.isEmpty() && it.hint.isEmpty() && it.resId.isEmpty() &&
                    !it.clickable && !it.editable && !it.checkable && !it.scrollable
                ) continue
                val dup = deduped.any { prev ->
                    abs(prev.nx - it.nx) <= 18 && abs(prev.ny - it.ny) <= 18 &&
                        prev.label.equals(it.label, ignoreCase = true) &&
                        prev.editable == it.editable &&
                        (prev.clickable || !it.clickable)
                }
                if (!dup) deduped += it
            }

            val sorted = deduped
                .sortedWith(compareBy<UiItem>({ it.ny / 28 }, { it.nx }, { if (it.clickable || it.editable) 0 else 1 }))
                .take(MAX_ITEMS)
            return sorted.mapIndexed { idx, item -> item.copy(id = idx + 1) }
        }

        private const val OCR_ONLY_HINT = "Use element only with a displayed [number], never the frame code. " +
            "Treat captions as text, not buttons. For other targets, " +
            "use the single-use frame_code from the current image only if the target is clearly visible. Never guess."

        internal fun formatStructuredTree(
            pkg: String,
            w: Int,
            h: Int,
            items: List<UiItem>,
            previousSigs: Set<String> = emptySet(),
            ocrAdded: Int = 0,
            stateId: String = "",
        ): String = buildString {
            val tag = if (ocrAdded > 0) "UI Tree + OCR Fusion" else "UI Tree"
            val statePart = if (stateId.isNotBlank()) "state=$stateId, " else ""
            val extra = if (ocrAdded > 0) ", ocr=+$ocrAdded" else ""
            appendLine("--- $tag (${statePart}pkg=${pkg.ifBlank { "unknown" }}, ${w}x${h}, total=${items.size}$extra) ---")
            val overlay = detectDismissibleOverlay(items)
            if (overlay != null) {
                appendLine("Hint: dismissible overlay/prompt detected -> [${overlay.id}] \"${overlay.label}\" @(${overlay.nx},${overlay.ny})")
            }
            if (items.isEmpty()) {
                appendLine(SkydiveScreenGuard.EMPTY)
            } else {
                if (SkydiveFeedback.noNativeItems(items)) {
                    if (SkydiveFeedback.loadingCanvas(items))
                        appendLine("A loading indicator is still visible. Wait for content on this same screen. Do not tap the loading text or relaunch.")
                    appendLine(OCR_ONLY_HINT)
                    val cells = items.filter { it.visual is SkydiveGridTargets.Cell && it.clickable }
                    if (cells.isNotEmpty()) {
                        val dots = cells.filter { (it.visual as SkydiveGridTargets.Cell).target.kind == SkydiveVisualGrid.Kind.MARKER }
                        appendLine("Grid [ID] r=row (top down), c=column (left to right). Colors and ~OCR are estimates. Verify the image. List order does not indicate ownership.")
                        val selected = cells.filter { (it.visual as SkydiveGridTargets.Cell).target.kind == SkydiveVisualGrid.Kind.HIGHLIGHT }
                        if (selected.isNotEmpty()) appendLine("Enlarged: " + selected.joinToString { "[${it.id}]" } + ". Do not tap the current selection again.")
                        if (selected.isEmpty())
                            appendLine("For turn-based play, verify the active side and your own color. A color set for the computer belongs to the opponent. Never probe pieces by tapping.")
                        if (dots.isNotEmpty()) appendLine("Small visible dots: " +
                            dots.joinToString { "[${it.id}] (${it.nx},${it.ny})" } + if (selected.isEmpty())
                                ". Without a confirmed selection a dot may mark a previous action. Do not assume it is a destination."
                            else ". Check whether these are offered destinations before selecting one.")
                    }
                    items.filter { it.visual is SkydiveCanvasTargets.Binding }.forEach {
                        val hint = if ((it.visual as SkydiveCanvasTargets.Binding).markVisible)
                            "A check mark is already visible. Tapping can UNCHECK it. Leave it alone if the goal requires a tick."
                        else "Verify the image and user permission. If already ticked, do not tap to select it."
                        appendLine("Visual checkbox [${it.id}] at (${it.nx},${it.ny}). $hint")
                    }
                }
                var currentZone = ""
                for (it in items.take(120)) {
                    val zone = when {
                        it.ny < 150 -> "TOP_BAR"
                        it.ny > 860 -> "BOTTOM_BAR"
                        else -> "BODY"
                    }
                    if (zone != currentZone) {
                        currentZone = zone
                        appendLine("[$zone]")
                    }
                    val isNew = previousSigs.isNotEmpty() && itemSignature(it) !in previousSigs
                    val cell = it.visual as? SkydiveGridTargets.Cell
                    if (cell != null && it.clickable) {
                        append('[').append(it.id).append("] ").append(cell.shortLabel())
                    } else append(formatItemLineStatic(it))
                    if (isNew) append(" *NEW")
                    appendLine()
                }
                if (items.size > 120) appendLine("... (+${items.size - 120} more; use find or scroll)")
            }
        }

        private val READ_DELTA_FIELDS = setOf("op", "screen", "watch_ms", "include_image", "delta_from")

        internal fun formatItemLineStatic(it: UiItem): String = buildString {
            if (it.visual is SkydiveGridTargets.Cell) {
                append("[${it.id}] visual(C) ${it.label} @(${it.nx},${it.ny})")
                return@buildString
            }
            if (it.visual != null) {
                append('[').append(it.id).append("] visual(C) possible checkbox next to \"")
                append(it.label).append('"')
                if ((it.visual as? SkydiveCanvasTargets.Binding)?.markVisible == true)
                    append(" (visible tick, do not toggle it to select)")
                else append(" (state unknown, verify image and authorization)")
                return@buildString
            }
            if (it.role == "ocr" && !it.clickable) {
                append("OCR caption (not a target): ").append(it.label)
                return@buildString
            }
            append('[').append(it.id).append("] ").append(it.role)
            val flags = buildString {
                if (it.clickable) append('C')
                if (it.editable) append('E')
                if (it.checkable) append(if (it.checked) "K+" else "K-")
                if (it.scrollable) append('S')
                if (it.focused) append('*')
            }
            if (flags.isNotEmpty()) append('(').append(flags).append(')')
            if (it.label.isNotEmpty()) append(" \"").append(it.label).append('"')
            else if (it.hint.isNotEmpty()) append(" hint=\"").append(it.hint).append('"')
            else if (it.resId.isNotEmpty()) append(" id=").append(it.resId)
            append(" @(").append(it.nx).append(',').append(it.ny).append(')')
        }

        private val SUBMIT_BTN_LABELS = setOf("搜索", "发送", "search", "send", "搜一下", "查找", "确定", "提交")
        private val OVERLAY_DISMISS_EXACT = setOf(
            "跳过", "跳过广告", "关闭", "关闭广告", "暂不更新", "以后再说", "暂不需要",
            "我知道了", "知道了", "同意并继续", "skip", "skip ad", "close", "dismiss", "not now",
        )

        /** Detects common startup splash ads / modal prompts so even text-only models clear them in 1 turn. */
        internal fun detectDismissibleOverlay(items: List<UiItem>): UiItem? {
            return items.firstOrNull { it ->
                !it.editable && (it.clickable || it.role == "ocr" || it.role == "btn") && it.label.isNotBlank() && run {
                    val norm = it.label.trim().lowercase(Locale.ROOT)
                    norm in OVERLAY_DISMISS_EXACT ||
                        (norm.startsWith("跳过") && norm.length <= 7) ||
                        (norm.endsWith("跳过") && norm.length <= 7)
                }
            }
        }

        /** Parses `points` JSON array (either `[[x,y], ...]` or flat `[x1,y1,x2,y2,...]`) into normalized 0..999 pairs. */
        internal fun parseNormalizedPoints(el: kotlinx.serialization.json.JsonElement?): List<Pair<Int, Int>> {
            val arr = el as? JsonArray ?: return emptyList()
            if (arr.isEmpty()) return emptyList()
            val out = ArrayList<Pair<Int, Int>>(arr.size)
            val first = arr[0]
            if (first is JsonArray) {
                for (entry in arr) {
                    val pair = entry as? JsonArray ?: continue
                    if (pair.size < 2) continue
                    val x = (pair[0] as? JsonPrimitive)?.intOrNull ?: continue
                    val y = (pair[1] as? JsonPrimitive)?.intOrNull ?: continue
                    out += x.coerceIn(0, 999) to y.coerceIn(0, 999)
                    if (out.size >= 32) break
                }
            } else {
                var i = 0
                while (i + 1 < arr.size && out.size < 32) {
                    val x = (arr[i] as? JsonPrimitive)?.intOrNull
                    val y = (arr[i + 1] as? JsonPrimitive)?.intOrNull
                    if (x != null && y != null) {
                        out += x.coerceIn(0, 999) to y.coerceIn(0, 999)
                    }
                    i += 2
                }
            }
            return out
        }

        /** Finds a visible clickable Search/Send button near an input field when IME Enter is ignored by an app. */
        internal fun findAutoSubmitButton(items: List<UiItem>, inputItem: UiItem?): UiItem? {
            val candidates = items.filter { item ->
                !item.editable && (item.clickable || item.role == "ocr" || item.role == "btn") &&
                    item.label.trim().lowercase(Locale.ROOT) in SUBMIT_BTN_LABELS
            }
            if (candidates.isEmpty()) return null
            if (inputItem != null) {
                // Prefer button on the same horizontal band as the focused input box (within ±90 norm Y)
                candidates
                    .filter { abs(it.ny - inputItem.ny) <= 90 && it.nx >= inputItem.nx }
                    .minByOrNull { abs(it.ny - inputItem.ny) + abs(it.nx - inputItem.nr) }
                    ?.let { return it }
            }
            return candidates.firstOrNull()
        }

        /** Instant O(1) Chinese & English app alias -> package map (ordered longest alias first for substring extraction). */
        internal val FAST_APP_ALIASES: List<Pair<String, String>> = listOf(
            "欢乐斗地主" to "com.qqgame.hlddz",
            "天天象棋" to "com.tencent.qqgame.xq",
            "王者荣耀" to "com.tencent.tmgp.sgame",
            "和平精英" to "com.tencent.tmgp.pubgmhd",
            "抖音极速版" to "com.ss.android.ugc.aweme.lite",
            "企业微信" to "com.tencent.wework",
            "微信读书" to "com.tencent.weread",
            "网易云音乐" to "com.netease.cloudmusic",
            "高德地图" to "com.autonavi.minimap",
            "百度地图" to "com.baidu.BaiduMap",
            "大众点评" to "com.dianping.v1",
            "美团外卖" to "com.sankuai.meituan.takeoutnew",
            "滴滴出行" to "com.sdu.didi.psnger",
            "铁路12306" to "com.MobileTicket",
            "哔哩哔哩" to "tv.danmaku.bili",
            "QQ音乐" to "com.tencent.qqmusic",
            "qq音乐" to "com.tencent.qqmusic",
            "小红书" to "com.xingin.xhs",
            "拼多多" to "com.xunmeng.pinduoduo",
            "支付宝" to "com.eg.android.AlipayGphone",
            "饿了么" to "me.ele",
            "去哪儿" to "com.Qunar",
            "12306" to "com.MobileTicket",
            "instagram" to "com.instagram.android",
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "youtube" to "com.google.android.youtube",
            "twitter" to "com.twitter.android",
            "spotify" to "com.spotify.music",
            "chatgpt" to "com.openai.chatgpt",
            "github" to "com.github.android",
            "wechat" to "com.tencent.mm",
            "taobao" to "com.taobao.taobao",
            "meituan" to "com.sankuai.meituan",
            "douyin" to "com.ss.android.ugc.aweme",
            "alipay" to "com.eg.android.AlipayGphone",
            "bilibili" to "tv.danmaku.bili",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "settings" to "com.android.settings",
            "微信" to "com.tencent.mm",
            "淘宝" to "com.taobao.taobao",
            "美团" to "com.sankuai.meituan",
            "高德" to "com.autonavi.minimap",
            "抖音" to "com.ss.android.ugc.aweme",
            "快手" to "com.smile.gifmaker",
            "百度" to "com.baidu.searchbox",
            "夸克" to "com.quark.browser",
            "京东" to "com.jingdong.app.mall",
            "携程旅行" to "ctrip.android.view",
            "携程" to "ctrip.android.view",
            "爱彼迎" to "com.airbnb.android",
            "airbnb" to "com.airbnb.android",
            "booking.com" to "com.booking",
            "booking" to "com.booking",
            "expedia" to "com.expedia.bookings",
            "万豪旅享家" to "com.marriott.mrt",
            "万豪" to "com.marriott.mrt",
            "希尔顿" to "com.hilton.android.hhonors",
            "洲际IHG" to "com.ihg.apps.android",
            "ihg" to "com.ihg.apps.android",
            "华住会" to "com.htinns",
            "锦江荟" to "com.plateno.botaoota",
            "亚朵酒店" to "com.atour.life",
            "亚朵" to "com.atour.life",
            "飞猪旅行" to "com.taobao.trip",
            "飞猪" to "com.taobao.trip",
            "去哪儿旅行" to "com.Qunar",
            "去哪儿" to "com.Qunar",
            "同程旅行" to "com.tongcheng.android",
            "同程" to "com.tongcheng.android",
            "航旅纵横" to "com.umetrip.android.msky.app",
            "飞常准" to "com.feeyo.vz.pro.dom",
            "铁路12306" to "com.MobileTicket",
            "智行火车票" to "com.yipiao",
            "智行" to "com.yipiao",
            "番茄作家助手" to "com.dragon.read.oversea.writer",
            "飞书" to "com.ss.android.lark",
            "钉钉" to "com.alibaba.android.rimet",
            "知乎" to "com.zhihu.android",
            "微博" to "com.sina.weibo",
            "滴滴" to "com.sdu.didi.psnger",
            "闲鱼" to "com.taobao.idlefish",
            "斗鱼" to "air.tv.douyu.android",
            "虎牙" to "com.duowan.kiwi",
            "酷狗" to "com.kugou.android",
            "原神" to "com.miHoYo.Yuanshen",
            "象棋" to "com.tencent.qqgame.xq",
            "B站" to "tv.danmaku.bili",
            "b站" to "tv.danmaku.bili",
            "QQ" to "com.tencent.mobileqq",
            "qq" to "com.tencent.mobileqq",
            "设置" to "com.android.settings",
        )

        internal fun lookupFastAppAlias(query: String): String? {
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isEmpty()) return null
            return FAST_APP_ALIASES.firstOrNull { (alias, _) ->
                alias.lowercase(Locale.ROOT) == q
            }?.second
        }

        private val directLaunch = Regex("""打开|启动|切换?到|\b(?:open|launch)\s+""", RegexOption.IGNORE_CASE)
        private val afterApp = Regex(
            """^(?:[，,。！!？?、；;：:/"'”’」》)）]|$|(?:and|then|to)\b|并|后|里面|里|上|下|玩|点|帮|查|搜|看|发|做|找|选|买|进行|进入|开始|完成|执行|测试|输入|页面|应用|软件|的)""",
            RegexOption.IGNORE_CASE,
        )
        internal fun launchSubject(goal: String): String? {
            val lower = goal.lowercase(Locale.ROOT)
            val verb = directLaunch.findAll(goal).firstOrNull {
                !isNegatedAppMention(lower, it.range.first)
            } ?: return null
            return goal.substring(verb.range.last + 1)
                .trimStart { it.isWhitespace() || it in "“‘「《\"'" }.takeIf { it.isNotEmpty() }
        }

        // An installed name may contain spaces, dots, or an embedded alias. Prefer
        // the longest whole name. Duplicate labels require the actual package ID.
        internal fun installedLaunch(subject: String, installed: List<Pair<String, String>>): Pair<String, String>? {
            fun matches(name: String) = name.isNotBlank() && subject.startsWith(name, ignoreCase = true) &&
                afterApp.containsMatchIn(subject.substring(name.length).trimStart())
            val candidates = installed.mapNotNull { item ->
                val size = listOf(item.first, item.second).filter(::matches).maxOfOrNull { it.length }
                size?.let { it to item }
            }
            val alias = FAST_APP_ALIASES.filter { matches(it.first) }.maxByOrNull { it.first.length }
            val best = candidates.maxOfOrNull { it.first } ?: 0
            if (alias != null && alias.first.length >= best) {
                return installed.singleOrNull { it.first == alias.second }
            }
            return candidates.filter { it.first == best }.singleOrNull()?.second
        }

        private val GOAL_APP_REGEX = Regex("""(?:打开|启动|进入|切到|切换到|帮我在|在|用|去)\s*([A-Za-z0-9\u4e00-\u9fa5]{2,10})""")
        private val GOAL_APP_STOP_VERBS = listOf("搜索", "搜一下", "搜", "查一下", "查看", "查", "买", "点", "看", "玩", "发", "找", "帮", "里", "中", "的", "上")

        // Longest first prevents nested aliases (e.g. 微信 in 企业微信) from escaping a negation.
        private val GOAL_ALIASES_BY_NAME = FAST_APP_ALIASES.map { it.first }
            .distinctBy { it.lowercase(Locale.ROOT) }.associateBy { it.lowercase(Locale.ROOT) }
        private val GOAL_ALIAS_REGEX = Regex(
            GOAL_ALIASES_BY_NAME.keys.sortedByDescending { it.length }.joinToString("|") { alias ->
                val escaped = Regex.escape(alias)
                if (alias.first() in 'a'..'z' || alias.first() in '0'..'9') {
                    "(?<![a-z0-9])$escaped(?![a-z0-9])"
                } else escaped
            },
        )
        private val HOTEL_BRAND_ALIASES = setOf("万豪", "希尔顿", "洲际ihg", "亚朵酒店", "亚朵")
        private val EXPLICIT_APP_PREFIX = Regex(
            """(?:打开|启动|进入|切换?到|使用|选用|改用|通过|只查|只看|用|\b(?:open|launch|use|using|on|via))\s*$""",
        )
        private val APP_LIST_SEPARATOR = Regex("""\s*(?:[、,，/和与或及]|以及|或者|and|or)\s*""")

        /** Prefer an explicitly requested platform over an earlier mention of the hotel brand. */
        internal fun extractTargetAppFromGoal(goal: String): String? {
            val clean = goal.trim()
            if (clean.isEmpty()) return null
            val lower = clean.lowercase(Locale.ROOT)
            var firstAlias: String? = null
            var previousEnd = 0
            var excluded = false
            for (mention in GOAL_ALIAS_REGEX.findAll(lower)) {
                val start = mention.range.first
                val before = lower.substring(previousEnd, start)
                excluded = isNegatedAppMention(lower, start) ||
                    (excluded && APP_LIST_SEPARATOR.matches(before))
                previousEnd = mention.range.last + 1
                if (excluded) continue
                val alias = GOAL_ALIASES_BY_NAME.getValue(mention.value)
                // Preserve the usual first-app rule for ordinary instructions and quoted text.
                if (mention.value !in HOTEL_BRAND_ALIASES &&
                    (firstAlias == null || before.trimEnd().endsWith("在") || before.trimEnd().endsWith("去"))
                ) return alias
                if (EXPLICIT_APP_PREFIX.containsMatchIn(before)) return alias
                if (firstAlias == null) firstAlias = alias
            }
            if (firstAlias != null) return firstAlias
            // Ignore nested matches in excluded aliases (e.g. 去 inside 去哪儿).
            val match = GOAL_APP_REGEX.findAll(clean).firstOrNull { candidateMatch ->
                val candidateStart = candidateMatch.groups[1]!!.range.first
                !isNegatedAppMention(lower, candidateStart) &&
                    !GOAL_ALIAS_REGEX.containsMatchIn(candidateMatch.value.lowercase(Locale.ROOT))
            } ?: return null
            var candidate = match.groupValues[1].trim()
            for (verb in GOAL_APP_STOP_VERBS) {
                val pos = candidate.indexOf(verb)
                if (pos >= 2) candidate = candidate.substring(0, pos)
            }
            return candidate.takeIf { it.length >= 2 }
        }

        private val NEGATED_APP_MENTION_PREFIX = Regex(
            """(?:(?:不要|别|禁止|不能|不许|不需要|不想|不使用|不用|不选|不查|不考虑|排除|避开|跳过)(?:再|去|给我)?(?:打开|使用|选用|选择|查询|搜索|查看|考虑|选|查|用|在)?|\b(?:avoid|except|exclude|do not|don't|never)(?:\s+(?:use|open|launch))?)[\s，,。；;：:、和及也]*$""",
        )

        private fun isNegatedAppMention(lowerGoal: String, appStart: Int): Boolean {
            if (appStart <= 0) return false
            val before = lowerGoal.substring(maxOf(0, appStart - 24), appStart)
            return NEGATED_APP_MENTION_PREFIX.containsMatchIn(before)
        }

        internal fun filterInstalledApps(
            index: List<Pair<String, String>>,
            query: String,
            limit: Int = 30,
        ): List<Pair<String, String>> {
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isEmpty()) return index.take(limit)
            val categoryKeywords = when {
                HOTEL_QUERY_REGEX.containsMatchIn(q) -> HOTEL_APP_KEYWORDS
                TRAVEL_QUERY_REGEX.containsMatchIn(q) -> TRAVEL_APP_KEYWORDS
                SHOPPING_QUERY_REGEX.containsMatchIn(q) -> SHOPPING_APP_KEYWORDS
                FOOD_QUERY_REGEX.containsMatchIn(q) -> FOOD_APP_KEYWORDS
                BROWSER_QUERY_REGEX.containsMatchIn(q) -> BROWSER_APP_KEYWORDS
                else -> emptyList()
            }
            val direct = index.filter { (pkg, label) ->
                label.lowercase(Locale.ROOT).contains(q) || pkg.lowercase(Locale.ROOT).contains(q)
            }
            if (categoryKeywords.isEmpty()) return direct.take(limit)
            val seen = LinkedHashSet<String>()
            val out = ArrayList<Pair<String, String>>(limit)
            for (item in direct) {
                if (seen.add(item.first)) out += item
                if (out.size >= limit) return out
            }
            for (item in index) {
                if (item.first in seen) continue
                val lowLabel = item.second.lowercase(Locale.ROOT)
                val lowPkg = item.first.lowercase(Locale.ROOT)
                if (categoryKeywords.any { kw -> lowLabel.contains(kw) || lowPkg.contains(kw) }) {
                    seen.add(item.first)
                    out += item
                    if (out.size >= limit) break
                }
            }
            return out
        }

        private val TRAVEL_QUERY_REGEX = Regex("(?:机票|航班|飞机|火车|高铁|动车|酒店|出行|机酒|旅游|携程|去哪儿|飞猪|同程|航旅|12306|flight|ticket|hotel|travel|train|ホテル|宿泊|料金|ホテル|호텔|숙박|요금)", RegexOption.IGNORE_CASE)
        private val HOTEL_QUERY_REGEX = Regex(
            """(?:酒店|住宿|民宿|hotel|accommodation|lodging|hôtel|hébergement|hotel|ホテル|宿泊|料金|ホテル|호텔|숙박|요금|华住会|汉庭|全季|锦江|亚朵|万豪|希尔顿|洲际|携程|去哪儿|飞猪|同程|booking|airbnb|expedia|marriott|hilton|ihg|trip\.com)""",
            RegexOption.IGNORE_CASE,
        )
        private val HOTEL_APP_KEYWORDS = listOf(
            "ctrip", "携程", "qunar", "去哪儿", "taobao.trip", "fliggy", "飞猪",
            "tongcheng", "同程", "htinns", "华住", "汉庭", "全季", "桔子酒店",
            "plateno", "锦江", "atour", "亚朵", "维也纳酒店", "marriott", "万豪",
            "hilton", "希尔顿", "ihg", "洲际",
            "meituan", "美团", "trip.com", "booking", "airbnb", "爱彼迎", "expedia",
            "agoda", "tripadvisor",
        )
        private val TRAVEL_APP_KEYWORDS = listOf(
            "ctrip", "携程", "qunar", "去哪儿", "taobao.trip", "fliggy", "飞猪",
            "tongcheng", "同程", "umetrip", "航旅", "mobileticket", "12306",
            "feeyo", "飞常准", "yipiao", "智行", "meituan", "美团", "alipay", "支付宝",
            "amap", "高德", "trip.com", "booking", "expedia", "skyscanner", "tencent.mm", "微信",
        )
        private val SHOPPING_QUERY_REGEX = Regex("(?:购物|比价|商品|价格|多少钱|淘宝|京东|拼多多|闲鱼|得物|电商|shop|price|buy)", RegexOption.IGNORE_CASE)
        private val SHOPPING_APP_KEYWORDS = listOf(
            "taobao", "淘宝", "jingdong", "京东", "pinduoduo", "拼多多", "idlefish", "闲鱼",
            "meituan", "美团", "xhs", "小红书", "aweme", "抖音", "tmall", "天猫", "shizhuang", "得物", "amazon",
        )
        private val FOOD_QUERY_REGEX = Regex("(?:外卖|点餐|奶茶|咖啡|餐厅|美食|饿了么|美团|food|delivery)", RegexOption.IGNORE_CASE)
        private val FOOD_APP_KEYWORDS = listOf(
            "meituan", "美团", "ele", "饿了么", "dianping", "大众点评", "jingdong", "京东", "taobao", "淘宝",
        )
        private val BROWSER_QUERY_REGEX = Regex("(?:浏览器|网页|browser|chrome|edge|quark|uc)", RegexOption.IGNORE_CASE)
        private val BROWSER_APP_KEYWORDS = listOf(
            "chrome", "edge", "firefox", "quark", "夸克", "ucmobile", "browser", "浏览器", "via", "sbrowser",
        )

        fun mcpSchema() = kotlinx.serialization.json.buildJsonObject {
            put("op", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("enum", JsonArray(listOf(
                    "list_apps", "open_app", "open_url", "read_screen", "zoom", "tap", "double_tap", "long_press",
                    "type_text", "scroll", "swipe", "path_drag", "pinch", "press", "wait_for",
                    "find", "collect", "screenshot", "annotate_screen", "do_steps", "run_sequence", "moba_training", "save_screenshot", "record_clip",
                ).map(::JsonPrimitive)))
                put("description", JsonPrimitive("Tap needs element (number from current UI tree), or both nx and ny (0..1000). Never use zoom_id as an element. Only when the user explicitly wants a local attachment, call save_screenshot or record_clip (3s, silent) with an explicit screen as a separate operation. Requires user approval. It offers Android sharing without sending anything. For user-requested offline MOBA practice on a visible training field, use moba_training after read_screen with expected_pkg and expected_state. Set duration_ms to the requested practice time (2500..${TrainingSessionGuard.MAX_DURATION_MS}, default 5000). For longer practice verify the result and read fresh state before each segment. Never use to enter matchmaking."))
            })
            for ((key, info) in listOf(
                "targets" to "One ordered cycle of exact visible native button labels for run_sequence.",
                "invariants" to "Exact visible labels that must stay unchanged, e.g. a zero error count.",
            )) put(key, kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("array"))
                put("items", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("string")) })
                put("description", JsonPrimitive(info))
            })
            put("count", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Total individual taps across all cycles, 1..${SkydiveSequence.MAX_COUNT}."))
            })
            put("counter", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Exact current visible progress label containing a single number that increases by one per tap."))
            })
            put("element", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Element [id] from latest UI tree or Set-of-Mark screenshot"))
            })
            put("nx", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Normalized X coordinate 0..1000 for tap/double_tap/long_press/pinch/type_text"))
            })
            put("ny", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Normalized Y coordinate 0..1000 for tap/double_tap/long_press/pinch/type_text"))
            })
            put("query", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Optional keyword or category (e.g. '机票', 'travel', '购物', '外卖', 'browser') for op='list_apps'"))
            })
            put("crop", MobileClipRegion.schema())
            put("screen", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Optional virtual screen ID or index; omit to reuse or auto-create"))
            })
            put("expected_pkg", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Optional action-freshness guard: abort tap if foreground package changed"))
            })
            put("frame_code", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("For empty or OCR-only trees, copy the six digits after ID in the top-left of the current virtual screen image. Single use. Never guess."))
            })
            put("expected_state", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("pattern", JsonPrimitive("^s[1-9][0-9]*$"))
                put("description", JsonPrimitive("Copy only the exact current state=s... value. Never a page name or desired effect. Rejects stale screens."))
            })
            put("state_id", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Observation state_id for zoom or freshness guard"))
            })
            put("zoom_id", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Zoom crop ID (e.g. 'z1') from op='zoom'; maps zoom-local nx/ny (0..1000) directly to full-screen coords with source freshness validation"))
            })
            put("nw", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Normalized crop width (24..1000) for op='zoom'"))
            })
            put("nh", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Normalized crop height (24..1000) for op='zoom'"))
            })
            put("output_width", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("description", JsonPrimitive("Upscaled pixel width (240..1080, default 720) for op='zoom'"))
            })
            put("expect", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("object"))
                put("description", JsonPrimitive("Optional NOCA post-action verification ({changed, region_changed:{nx1,ny1,nx2,ny2}, text, any_text, gone, pkg, focused, timeout_ms}); halts do_steps immediately on mismatch"))
            })
            put("app", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("App name or Android package ID for open_app / wait_for"))
            })
            put("url", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Deep link or URL for open_url"))
            })
            put("text", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Text for type_text or wait_for. For tap after read_screen, use the exact unique visible clickable label (Stopwatch or 秒表) without element or coordinates. If uncertain, refresh and use element."))
            })
            put("gone", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Text that must disappear for wait_for"))
            })
            put("query", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("Search substring for find"))
            })
            put("uncheck", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("boolean"))
                put("description", JsonPrimitive("Only for an explicit user request to clear a currently ticked visual checkbox using tap(element). Never use to select or accept."))
            })
            put("intentional_repeat", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("boolean"))
                put("description", JsonPrimitive("Only for an explicitly requested series of identical ordinary taps. Never retry a pending action. Does not override send or safety checks."))
            })
            put("submit", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("boolean"))
                put("description", JsonPrimitive("Press IME Enter (or auto-click Search/Send) after type_text"))
            })
            put("clear", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("boolean"))
                put("description", JsonPrimitive("Replace existing field text in type_text (default true)"))
            })
            put("direction", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("enum", JsonArray(listOf("down", "up", "left", "right").map(::JsonPrimitive)))
            })
            put("amount", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("enum", JsonArray(listOf("small", "normal", "large").map(::JsonPrimitive)))
            })
            put("nx1", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("ny1", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("nx2", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("ny2", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("points", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("array"))
                put("description", JsonPrimitive("Multi-waypoint polyline [[x1,y1],[x2,y2],...] in 0..999 for continuous path_drag"))
                put("items", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("array")) })
            })
            put("scale", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("number"))
                put("description", JsonPrimitive("Pinch zoom scale (>1 zoom in, <1 zoom out, 0.25..4.0)"))
            })
            put("hold_ms", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("key", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("enum", JsonArray(listOf(
                    "back", "home", "recents", "enter", "search", "send", "delete", "clear",
                    "tab", "select_all", "copy", "paste", "up", "down", "left", "right",
                ).map(::JsonPrimitive)))
            })
            put("duration_ms", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("timeout_ms", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("max_scrolls", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("integer")) })
            put("som", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("boolean")) })
            put("delta_from", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("For repeated standalone read_screen calls with include_image=false, pass the preceding read's state_id to request changed rows and anchors. Omit for full tree."))
            })
            put("watch_ms", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("integer"))
                put("minimum", JsonPrimitive(0))
                put("maximum", JsonPrimitive(5000))
                put("description", JsonPrimitive("For read_screen in ordinary chat, wait up to this long for a visible change. Returns current UI, OCR and frame changes even for text-only models. Default 0 is immediate."))
            })
            put("include_image", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("boolean")) })
            put("label", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("string")) })
            put("style", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("enum", JsonArray(listOf("box", "circle", "pointer").map(::JsonPrimitive)))
            })
            put("steps", kotlinx.serialization.json.buildJsonObject {
                put("type", JsonPrimitive("array"))
                put("description", JsonPrimitive("Up to 12 Skydive steps. Each intermediate native tap by unique text requires expect.text, any_text or gone for the resulting page. Do not mix targets or repeat pending taps."))
                put("items", kotlinx.serialization.json.buildJsonObject {
                    put("type", JsonPrimitive("object"))
                })
            })
        }

        internal suspend fun ensureHelperConnected(
            isConnected: () -> Boolean,
            ping: () -> Boolean,
            tryWake: suspend () -> Boolean,
            isWirelessPaired: () -> Boolean,
            reconnectWireless: suspend () -> Unit,
            isShizukuReady: () -> Boolean,
            launchShizuku: suspend () -> Unit,
        ): Boolean {
            if (isConnected() && ping()) return true
            if (tryWake() && isConnected() && ping()) return true
            if (isWirelessPaired()) {
                try {
                    reconnectWireless()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort silent reconnect; fall through cleanly.
                }
                if (isConnected() && ping()) return true
            }
            if (isShizukuReady()) {
                try {
                    launchShizuku()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort silent Shizuku reconnect; fall through cleanly.
                }
                if (isConnected() && ping()) return true
            }
            return isConnected() && ping()
        }
    }
}
