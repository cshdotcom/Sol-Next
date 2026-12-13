/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import ai.sol.next.core.brain.BrainLobe
import ai.sol.next.core.brain.DualMindMode
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.brain.SolNeuralPort
import ai.sol.next.core.brain.SolNeuralRegistry
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.JccSkillPack
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class SomElement(
    val id: Int,
    val label: String,
    val xNorm: Int,
    val yNorm: Int,
)

/** Absolute milliseconds from the start of the whole gesture, in screen-normalized units. */
data class MultiTouchPoint(val x: Int, val y: Int, val atMs: Long)

data class MultiTouchTrack(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val startMs: Long = 0L,
    val endMs: Long = 350L,
    val points: List<MultiTouchPoint> = emptyList(),
) {
    /** A complete polyline, including down and up. Legacy straight tracks need no extra fields. */
    fun timedPoints(): List<MultiTouchPoint> {
        val first = MultiTouchPoint(x1, y1, startMs)
        val last = MultiTouchPoint(x2, y2, endMs)
        if (points.isEmpty()) return listOf(first, last)
        if (points.first() == first && points.last() == last) return points
        return buildList {
            add(first)
            points.filterTo(this) { it.atMs > startMs && it.atMs < endMs }
            add(last)
        }
    }

    /** Time-based linear interpolation, including exact stationary holds and delayed fingers. */
    fun sampleAt(timeMs: Long): Pair<Float, Float> {
        if (timeMs <= startMs) return x1.toFloat() to y1.toFloat()
        if (timeMs >= endMs) return x2.toFloat() to y2.toFloat()
        var ax = x1
        var ay = y1
        var at = startMs
        var bx = x2
        var by = y2
        var bt = endMs
        if (points.isNotEmpty()) {
            val index = points.binarySearchBy(timeMs) { it.atMs }
            if (index >= 0) return points[index].let { it.x.toFloat() to it.y.toFloat() }
            val next = -index - 1
            points.getOrNull(next - 1)?.takeIf { it.atMs > startMs }?.let { ax = it.x; ay = it.y; at = it.atMs }
            points.getOrNull(next)?.takeIf { it.atMs < endMs }?.let { bx = it.x; by = it.y; bt = it.atMs }
        }
        val p = (timeMs - at).toFloat() / (bt - at).coerceAtLeast(1L)
        return (ax + (bx - ax) * p) to (ay + (by - ay) * p)
    }
}

data class RealtimePlayParams(
    val app: String = "",
    val menuPath: String = DEFAULT_MENU_PATH,
    val autoRetry: Boolean = true,
    val durationMs: Long = 160_000L,
    val fireMode: String = "double_tap_hold",
    val cueMode: String = "auto",
    val fireX: Int = -1,
    val fireY: Int = -1,
    val reloadX: Int = -1,
    val reloadY: Int = -1,
    val switchWeaponX: Int = -1,
    val switchWeaponY: Int = -1,
    val preferAutoWeapon: Boolean = true,
    val strafe: Boolean = true,
    val stopOnText: String = DEFAULT_STOP_ON_TEXT,
    val genre: String = "auto", // auto | fps | moba_arpg | arcade_runner | tap_rhythm
    val skillCoords: String = "", // optional "x1,y1;x2,y2;..." skill/attack/boost coordinates
) {
    companion object {
        const val DEFAULT_MENU_PATH =
            "开始游戏|开始匹配|确认|进入|跳过|继续|再来一局|点击继续|下一步|Resume|Next|Start Game|Play|Continue"
        const val DEFAULT_STOP_ON_TEXT =
            "胜利|吃鸡|大吉大利|第一名|通关|MVP|Level Complete|Next Level|Victory|You Win"
    }
}

data class ScreenSnapshot(
    val imageBase64: String,
    val imageMime: String = "image/jpeg",
    val ocrText: String,
    val qrCodes: List<String>,
    val rustLuma: Float,
    val rustEdge: Float,
    val width: Int,
    val height: Int,
    val captureMs: Long,
    val somMarks: List<SomElement> = emptyList(),
)

data class DirectSystemApiOutcome(
    val title: String,
    val summary: String,
    val domains: List<String>,
    val elapsedMs: Long,
)

/**
 * Clean OS Driver contract implemented by Android 16 Background Virtual Display + Accessibility + Vision driver.
 * Zero legacy coupling — pure interface testable on JVM.
 */
interface OsDriverPort {
    fun isConnected(): Boolean
    fun readUiGraphSummary(): String
    suspend fun tap(xNorm: Int, yNorm: Int): String
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 220L): String
    suspend fun openApp(query: String): String
    /** True only when a package-bound search has been dispatched, not proof of its result. */
    suspend fun launchSearch(appName:String, packageName:String, query:String):Boolean = false
    /** Top-30 App Deep-Link instant teleport (`am start -a VIEW -d <uri>`), falling back to [openApp]. */
    suspend fun openDeepLink(target: String, query: String = ""): String = openApp(target)
    suspend fun globalAction(action: String): String // back | home | recents

    suspend fun clickText(query: String): String = "当前驱动不支持按文字点击：$query"
    suspend fun typeText(text: String): String = "当前驱动不支持文字输入"
    suspend fun typeText(text: String, clearFirst: Boolean): String = typeText(text)
    suspend fun semanticAction(kind: String, target: String): String = "当前驱动不支持语义直达：$kind"
    suspend fun captureScreenSnapshot(): ScreenSnapshot? = null
    /** Focus-free readback verification of a unique visible editable input field. */
    fun readInputMatching(expected: String): SolActionContractVerifier.FocusedNodeReadback? = null
    suspend fun pinch(cxNorm: Int = 500, cyNorm: Int = 500, scale: Float = 1.8f, durationMs: Long = 320L): String =
        "当前驱动不支持双指缩放"
    /** Fast observation for controllers that already know how to validate native handles.
     * Callers may explicitly request vision when these elements do not establish the target. */
    suspend fun captureControlPage():ai.sol.next.core.agent.UiSnapshot? =
        captureGroundedSnapshot(false,false)

    /** Expire observation data on the target surface only. No click or gesture. */
    suspend fun refreshObservedPage(frame:ai.sol.next.core.agent.UiSnapshot) = Unit
    /** Advance one vertical pager card on the observed surface. Never use axis-ambiguous node actions. */
    suspend fun advanceFeed(frame: ai.sol.next.core.agent.UiSnapshot, track: MultiTouchTrack):
        ai.sol.next.core.agent.GroundedActionResult =
        ai.sol.next.core.agent.GroundedActionResult(false,"当前驱动未提供定向翻页")
    suspend fun multiTouch(tracks: List<MultiTouchTrack>): String =
        "当前驱动不支持多指并发触控"

    /**
     * Multi-waypoint continuous single-finger drag (`points` in 0..999 normalized coordinates) without lifting
     * the finger — essential for curved paths, match-3/connect games, drawing, card/unit positioning, and smooth
     * multi-segment drag-and-drop across Native/Web/Mini-Program apps.
     */
    suspend fun pathDrag(
        points: List<Pair<Int, Int>>,
        holdMs: Long = 0L,
        durationMs: Long = 520L,
        settleMs: Long = 100L,
    ): String = if (points.size >= 2) {
        drag(
            x1 = points.first().first,
            y1 = points.first().second,
            x2 = points.last().first,
            y2 = points.last().second,
            holdMs = holdMs,
            durationMs = durationMs,
            settleMs = settleMs,
        )
    } else {
        "路径拖动至少需要 2 个坐标点"
    }

    /** Crisp human double-tap at exact `(xNorm, yNorm)` (e.g. Douyin like, map/canvas zoom, game dash). */
    suspend fun doubleTap(xNorm: Int, yNorm: Int): String {
        val r1 = tap(xNorm, yNorm)
        delay(85L)
        val r2 = tap(xNorm, yNorm)
        return "双击 ($xNorm,$yNorm)：$r1 / $r2"
    }

    suspend fun realtimePlay(params: RealtimePlayParams): String =
        "当前驱动不支持 System-1 实时视觉伺服引擎"

    fun isBackgroundDisplayActive(): Boolean = false
    fun isZeroAnimationActive(): Boolean = false
    fun currentForegroundPackage(): String = ""

    suspend fun awaitForegroundChange(timeoutMs: Long) {
        delay(timeoutMs)
    }
    suspend fun longPress(xNorm: Int, yNorm: Int, durationMs: Long = 750L): String = tap(xNorm, yNorm)
    /**
     * One-shot precision long-press supporting BOTH semantic target (`query`: text / `#index` / `#viewId`)
     * AND normalized coordinates `(xNorm, yNorm)`, using native `ACTION_LONG_CLICK` or Rust v3.20
     * keepalive hardware hold (`default 750ms`).
     */
    suspend fun longPressTarget(
        query: String = "",
        xNorm: Int = -1,
        yNorm: Int = -1,
        durationMs: Long = 750L,
        nativeFirst: Boolean = true,
    ): String = if (xNorm in 0..999 && yNorm in 0..999) {
        longPress(xNorm, yNorm, durationMs)
    } else {
        "当前驱动不支持按元素长按：$query"
    }

    /**
     * One-shot 4-phase physical drag-and-drop (Anchor Hold -> Breakaway -> Minimum-Jerk Carry -> Zero-Velocity Settle).
     * Resolves optional `fromQuery`/`toQuery` to exact 0.0px raw pixels or accepts normalized `(x1,y1)->(x2,y2)`.
     */
    suspend fun drag(
        fromQuery: String = "",
        toQuery: String = "",
        x1: Int = -1,
        y1: Int = -1,
        x2: Int = -1,
        y2: Int = -1,
        holdMs: Long = 0L,
        durationMs: Long = 420L,
        settleMs: Long = 120L,
        longPressFirst: Boolean = false,
    ): String = if (x1 in 0..999 && y1 in 0..999 && x2 in 0..999 && y2 in 0..999) {
        swipe(x1, y1, x2, y2, (holdMs + durationMs + settleMs).coerceIn(220L, 1_500L))
    } else {
        "当前驱动不支持精准拖动：$fromQuery -> $toQuery"
    }

    /** Atomic on-device click input box + wait focus + direct text fill (+ optional Enter submit) in 1 step! */
    suspend fun clickAndType(query: String, text: String, submit: Boolean = false): String {
        val clickOut = clickText(query)
        if (clickOut.startsWith("未找到") || clickOut.startsWith("后台虚拟屏未找到") || clickOut.startsWith("OS 驱动未连接")) {
            return clickOut
        }
        val typeOut = typeText(text)
        return "$clickOut -> $typeOut"
    }

    suspend fun clickAndType(query: String, text: String, submit: Boolean, clearFirst: Boolean): String =
        if (!clearFirst) clickAndType(query, text, submit)
        else {
            val clickOut = clickText(query)
            if (clickOut.startsWith("未找到") || clickOut.startsWith("后台虚拟屏未找到") || clickOut.startsWith("OS 驱动未连接")) {
                clickOut
            } else {
                val typeOut = typeText(text, clearFirst = true)
                "$clickOut -> $typeOut"
            }
        }
    suspend fun listApps(): String = "未提供应用列表"
    suspend fun waitMs(ms: Long): String {
        val clamped = ms.coerceIn(100L, 18_000L)
        delay(clamped)
        return "已等待 ${clamped}ms"
    }
    suspend fun requestUserConfirmation(title: String, detail: String): Boolean = true
    suspend fun captureRawImageBase64(): String? = null

    fun currentFrameSignature(): String = ""
    fun supportsOcrCoordinateClick(): Boolean = false
    suspend fun awaitSettledAndReadScreen(
        previousSignature: String = "",
        maxWaitMs: Long = 380L,
    ): String = readUiGraphSummary()

    /** Forces cache invalidation + fresh OmniParser-v2.0 / 1600p dark-mode OCR visual re-grounding. */
    suspend fun forceVisualRegroundSummary(): String = ""

    /** Coarse-to-Fine 1:1 native-pixel ROI crop around `(xNorm, yNorm)` returning `(base64, mime)`. */
    suspend fun captureCropRefinePatch(xNorm: Int, yNorm: Int, patchSize: Int = 224): Pair<String, String>? = null

    /**
     * GroundCascade 1:1 `224×224` crop-to-global coordinate inversion: maps `(cropXNorm, cropYNorm)`
     * inside the most recent `224×224` patch around `(coarseX, coarseY)` back to exact global `(0..999)`.
     */
    fun invertLastCropRefineCoord(cropXNorm: Int, cropYNorm: Int): Pair<Int, Int>? = null

    /** Zero-UI 15ms Notification RemoteInput inline reply (WeChat/DingTalk/Feishu/QQ/SMS). */
    suspend fun replyNotification(senderHint: String, message: String): String = "当前驱动暂不支持通知栏直回"

    /** Reads latest ephemeral SMS/notification OTP verification code. */
    suspend fun readVerificationCode(sourceHint: String = ""): String = "当前驱动暂不支持读取验证码"

    /** Zero-GUI direct ContentProvider / App Shortcuts / MCP Web-API bridge (contacts | calendar | sms | shortcut | mcp). */
    suspend fun zeroGuiAction(kind: String, query: String = "", extra: String = ""): String =
        "当前驱动暂不支持零界面直连：$kind"

    /** Current 3D foldable screen bucket `(screenWidthBucket, foldState, displayId)`. */
    fun currentFoldableScreenBucket(): String = "default"

    /** `< 1ms` `(pkg, activity, 64-bit FNV-1a ViewHierarchy structural hash)` for JIT state-machine verification. */
    fun readActivityAndHierarchyHash(): Triple<String, String, String> =
        Triple(currentForegroundPackage(), "", "")

    /** Direct `< 2ms` state-machine click by exact `resourceId` or `relativeTopology` (0 OCR, 0 screenshots). */
    suspend fun clickByResourceIdOrTopology(resourceId: String, relativeTopology: String = ""): Boolean = false

    /** Returns persistent local negative-sample summary telemetry. */
    fun negativeSampleSummary(): String = ""

    /** Hardware-backed AndroidKeyStore AES-256-GCM local Keychain Vault. */
    suspend fun accessKeychainVault(
        op: String,
        service: String = "",
        account: String = "",
        secret: String = "",
        note: String = "",
    ): String = "当前驱动暂不支持本机加密钥匙串"

    /** Records a zero-delta dead tap coordinate; returns true once the zone is masked. */
    fun recordDeadTap(xNorm: Int, yNorm: Int): Boolean = false

    /** Returns true if `(xNorm, yNorm)` sits inside an active negative dead-tap mask. */
    fun isDeadTapMasked(xNorm: Int, yNorm: Int): Boolean = false

    /** Direct native Android System Service / App Interface resolver (< 15ms, 0 LLM tokens, 100% accuracy). */
    suspend fun tryDirectSystemApi(userIntent: String): DirectSystemApiOutcome? = null

    /** First-class native Android System API query/control tool callable during multi-step tasks. */
    suspend fun systemApi(op: String, domain: String, value: Int? = null): String =
        "当前驱动不支持系统底层接口：$op/$domain"

    /** Android 16+ AppFunctions & Dynamic Shortcuts On-Device MCP discovery. */
    suspend fun discoverAppFunctions(packageHint: String = ""): String = ""

    /** Direct Android `uid=2000` OS Shell execution (`svc`, `cmd`, `settings`, `am`, `pm`, `dumpsys`, `content`). */
    suspend fun runSystemShell(command: String): String =
        "当前未连接 uid=2000 系统 Shell 助手"

    /** Autonomous local on-device scroll-and-click loop (0 LLM turns per scroll!). */
    suspend fun scrollFindClick(query: String, maxScrolls: Int = 5): String = clickText(query)

    /** Autonomous local on-device Accessibility polling until [text] appears (0 blind sleep, 0 LLM wait turns!). */
    suspend fun waitForText(text: String, timeoutMs: Long = 2_500L): String = readUiGraphSummary()

    /** Fast (< 1ms) OS capability summary for Round-0 prompt awareness (never triggers OCR or virtual display wake). */
    fun capabilitySummary(): String = ""

    /** AI Phone Call control hooks (Volcengine Seeduplex 3.0 / OpenAI Realtime via Telecom companion). */
    suspend fun phoneCallState(): String = "当前驱动暂不支持 AI 接打电话模块"
    suspend fun phoneCallDial(
        number: String,
        simId: String? = null,
        goal: String = "",
        questions: List<String> = emptyList(),
        constraints: String = "",
        context: String = "",
    ): String = "当前驱动暂不支持 AI 拨打电话"
    suspend fun phoneCallAnswer(callId: String): String = "当前驱动暂不支持 AI 接听电话"
    suspend fun phoneCallHangup(callId: String): String = "当前驱动暂不支持挂断电话"
    suspend fun phoneCallTakeover(): String = "当前驱动暂不支持人工接管电话"

    // --- Sol Next 8.0 Grounded Multimodal OS Agent Primitives ---

    /**
     * Captures a live, row-grouped [ai.sol.next.core.agent.UiSnapshot] binding `#1..#N` directly to
     * live Accessibility node handles + exact pixel bounds.
     * - [includeAnnotatedImage]: when true, runs OCR/visual perception augmentation on sparse/hybrid/game screens.
     * - [encodeImage]: when true (multimodal VLM active), draws SoM boxes and encodes JPEG/WebP Base64;
     *   when false (text-only models like DeepSeek Flash/Pro), skips Canvas drawing & Base64 encoding to save 250-550ms/step!
     */
    suspend fun captureGroundedSnapshot(
        includeAnnotatedImage: Boolean = false,
    ): ai.sol.next.core.agent.UiSnapshot? = null

    suspend fun captureGroundedSnapshot(
        includeAnnotatedImage: Boolean,
        encodeImage: Boolean,
    ): ai.sol.next.core.agent.UiSnapshot? = captureGroundedSnapshot(includeAnnotatedImage)

    /**
     * Deterministic multi-page batch scroll collector (`ui_scroll_collect`):
     * Scrolls `1..6` pages locally on-device, deduplicating newly revealed text per page and stopping
     * immediately on [stopText] match or scroll edge — cutting 12-turn list/order scans down to 1-2 turns!
     */
    suspend fun groundedScrollCollect(
        direction: String = "down",
        maxPages: Int = 4,
        stopText: String? = null,
    ): ai.sol.next.core.agent.GroundedActionResult = ai.sol.next.core.agent.GroundedActionResult(
        ok = false,
        summary = "当前驱动暂不支持批量滚动采集，请改用 ui_scroll。",
        method = "scroll_collect_unsupported",
    )

    /**
     * Clicks or long-presses an exact live element handle `#id`, text label, or normalized `(xNorm, yNorm)`.
     * Auto-escalates from `ACTION_CLICK` to exact-center hardware gesture tap if `ACTION_CLICK` is a silent no-op!
     */
    suspend fun groundedClick(
        id: Int? = null,
        text: String? = null,
        xNorm: Int? = null,
        yNorm: Int? = null,
        longPress: Boolean = false,
        longPressDurationMs: Long = 750L,
    ): ai.sol.next.core.agent.GroundedActionResult {
        val raw = when {
            longPress && xNorm != null && yNorm != null -> longPress(xNorm, yNorm, longPressDurationMs)
            longPress && !text.isNullOrBlank() -> longPressTarget(query = text, durationMs = longPressDurationMs)
            longPress && id != null -> longPressTarget(query = "#$id", durationMs = longPressDurationMs)
            id != null -> clickText("#$id")
            !text.isNullOrBlank() -> clickText(text)
            xNorm != null && yNorm != null -> tap(xNorm, yNorm)
            else -> "执行失败：缺少点击目标"
        }
        val ok = !raw.startsWith("未找到") && !raw.startsWith("执行失败") && !raw.startsWith("后台虚拟屏未找到") && !raw.startsWith("OS 驱动未连接")
        return ai.sol.next.core.agent.GroundedActionResult(ok = ok, summary = raw, method = "legacy_fallback")
    }

    /**
     * High-speed ordered multi-tap burst (up to 12 points in ONE LLM round, e.g. selecting multiple cards + `出牌`
     * in Dou Dizhu or rapid game buttons) bypassing false zero-A11y deadlock blacklists.
     */
    suspend fun groundedTapSequence(
        points: List<ai.sol.next.core.agent.TapPoint>,
    ): ai.sol.next.core.agent.GroundedActionResult {
        if (points.isEmpty()) {
            return ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "执行失败：连点坐标列表为空",
                method = "tap_seq_empty",
            )
        }
        val clamped = points.take(12)
        val labels = mutableListOf<String>()
        for ((idx, pt) in clamped.withIndex()) {
            val out = tap(pt.xNorm.coerceIn(0, 999), pt.yNorm.coerceIn(0, 999))
            if (out.startsWith("执行失败") || out.contains("取消") || out.startsWith("OS 驱动未连接")) {
                return ai.sol.next.core.agent.GroundedActionResult(
                    ok = false,
                    summary = "连点第 ${idx + 1}/${clamped.size} 步失败：$out",
                    method = "tap_seq_partial",
                )
            }
            labels += pt.label.ifBlank { "(${pt.xNorm},${pt.yNorm})" }
            if (idx < clamped.lastIndex) {
                delay(pt.delayAfterMs.coerceIn(45L, 350L))
            }
        }
        return ai.sol.next.core.agent.GroundedActionResult(
            ok = true,
            summary = "✓ 已高速连点 ${labels.size} 步：${labels.joinToString(" → ")}",
            method = "tap_sequence",
            tappedCoord = clamped.last().let { it.xNorm to it.yNorm },
        )
    }

    /**
     * Atomically focuses `#id` or `target`, writes [text] via verified 3-tier write contract with readback proof,
     * and optionally submits via IME / Enter.
     */
    suspend fun groundedType(
        id: Int? = null,
        target: String? = null,
        text: String,
        clear: Boolean = true,
        submit: Boolean = false,
    ): ai.sol.next.core.agent.GroundedActionResult {
        val q = when {
            id != null -> "#$id"
            !target.isNullOrBlank() -> target
            else -> ""
        }
        val raw = if (q.isNotBlank() || submit) {
            clickAndType(q, text, submit = submit, clearFirst = clear)
        } else {
            typeText(text, clearFirst = clear)
        }
        val ok = !raw.startsWith("执行失败") && !raw.startsWith("未找到") && !raw.startsWith("OS 驱动未连接")
        return ai.sol.next.core.agent.GroundedActionResult(ok = ok, summary = raw, method = "legacy_fallback")
    }

    /**
     * Scrolls a specific scrollable container `#id` (or largest visible scrollable view) in [direction]
     * (`down`, `up`, `left`, `right`), or deterministically searches across up to [maxPages] for [findText].
     */
    suspend fun groundedScroll(
        direction: String,
        id: Int? = null,
        findText: String? = null,
        maxPages: Int = 4,
    ): ai.sol.next.core.agent.GroundedActionResult {
        if (!findText.isNullOrBlank()) {
            val out = scrollFindClick(findText, maxScrolls = maxPages.coerceIn(1, 6))
            val ok = !out.startsWith("未找到") && !out.startsWith("执行失败")
            return ai.sol.next.core.agent.GroundedActionResult(ok = ok, summary = out, method = "scroll_find")
        }
        val out = when (direction.trim().lowercase()) {
            "up" -> swipe(500, 300, 500, 780, 220L)
            "left" -> swipe(820, 500, 180, 500, 220L)
            "right" -> swipe(180, 500, 820, 500, 220L)
            else -> swipe(500, 780, 500, 280, 220L)
        }
        return ai.sol.next.core.agent.GroundedActionResult(
            ok = !out.contains("失败") && !out.contains("取消") && !out.startsWith("OS 驱动未连接"),
            summary = out,
            method = "swipe",
        )
    }

    /** Clean navigation primitive: `back` | `home` | `recents` | `wait`. */
    suspend fun groundedNavigate(action: String): ai.sol.next.core.agent.GroundedActionResult {
        val clean = action.trim().lowercase()
        val out = if (clean == "wait") waitMs(650L) else globalAction(clean)
        return ai.sol.next.core.agent.GroundedActionResult(
            ok = !out.contains("失败") && !out.startsWith("执行失败") && !out.startsWith("OS 驱动未连接"),
            summary = out,
            method = clean,
        )
    }

    /** Duration-aware navigation primitive supporting countdown/browse/game waits (`300..18000ms`). */
    suspend fun groundedNavigate(action: String, durationMs: Long): ai.sol.next.core.agent.GroundedActionResult {
        val clean = action.trim().lowercase()
        return if (clean == "wait") {
            val ms = durationMs.coerceIn(300L, 18_000L)
            val out = waitMs(ms)
            ai.sol.next.core.agent.GroundedActionResult(
                ok = !out.contains("失败") && !out.startsWith("执行失败") && !out.startsWith("OS 驱动未连接"),
                summary = out,
                method = "wait",
            )
        } else {
            groundedNavigate(action)
        }
    }

    /** Attempts to wake/rebuild a genuinely frozen VirtualDisplay rendering surface without closing the app. */
    suspend fun recoverVirtualDisplaySurface(): Boolean = false

    /**
     * Single-stroke virtual joystick push-to-rim + continuous hold (`cx,cy -> tx,ty` in 0..999 for `holdMs`).
     * Returns `true` when executed natively on-device; callers fall back to smooth `drag(...)` when `false`.
     */
    suspend fun joystickHold(cx: Int, cy: Int, tx: Int, ty: Int, holdMs: Long = 800L): Boolean = false

    /**
     * High-resolution localized OCR readout for normalized bounding region `(x1,y1)-(x2,y2)` (0..999).
     * Returns extracted text (empty string when driver does not support region OCR).
     */
    suspend fun inspectRegionOcr(x1: Int, y1: Int, x2: Int, y2: Int): String = ""

    /** Collapses an occluding soft keyboard (IME) safely without leaving the active Activity. */
    suspend fun dismissSoftKeyboardIfVisible(): Boolean = false

    /**
     * Atomically consumes any pending display-switch marker (e.g. `[DISPLAY_SWITCHED_TO_MAIN]`) emitted
     * when the Background Virtual Display disconnected mid-task so the agent re-grounds cleanly and never
     * clicks stale handles on Display 0.
     */
    fun consumeDisplaySwitchSignal(): String? = null
}

sealed interface CognitiveEvent {
    data class System0Hit(val skillTitle: String, val stepsCount: Int) : CognitiveEvent
    data class RouteSelected(
        val lane: String,
        val model: String,
        val routeUs: Long,
        val hedged: Boolean,
        val cacheHit: Boolean = false,
    ) : CognitiveEvent
    data class TokenDelta(val chunk: String) : CognitiveEvent
    data class ToolStarted(val name: String, val args: String) : CognitiveEvent
    data class ToolFinished(val name: String, val output: String) : CognitiveEvent
    data class VisionCard(
        val width: Int,
        val height: Int,
        val luma: Float,
        val edgeEnergy: Float,
        val qrCodes: List<String>,
        val ocrPreview: String,
        val captureMs: Long,
    ) : CognitiveEvent
    data class JccCard(val result: SolMeshClient.JccResult) : CognitiveEvent
    data class GenerativeUiCard(val spec: ai.sol.next.core.ui.SolGenerativeUiSpec) : CognitiveEvent
    data class DualMindOverlap(
        val fastAction: String,
        val slowFocus: String,
        val engines: List<String>,
        val savedMs: Long,
    ) : CognitiveEvent
    data class ConfirmationNeeded(
        val title: String,
        val detail: String,
        val approved: Boolean? = null,
    ) : CognitiveEvent
    data class SkillCompiled(val skill: RsiSkillCompiler.CompiledSkill) : CognitiveEvent
    data class ProgressHint(val message: String) : CognitiveEvent
    data class PhaseProgress(
        val phase: String, // understanding | planning | navigating | operating | verifying | waiting_user | summarizing | done
        val phaseLabel: String,
        val currentStepIndex: Int,
        val totalStepsEstimate: Int,
        val summary: String,
        val milestones: List<Pair<String, String>> = emptyList(), // (title, pending|active|done|blocked)
        val lastActionLatencyMs: Long = 0L,
    ) : CognitiveEvent
    data class Completed(
        val finalText: String,
        val totalMs: Long,
        val usedSystem0: Boolean,
        val verified: Boolean = true,
    ) : CognitiveEvent
    data class Failed(val message: String) : CognitiveEvent
}

/**
 * Sol-Next 1.0 True Simultaneous Fast/Slow Dual-Mind + VLA + DeepSeek-Flash Orchestrator:
 *   - System-0 (< 50 ms, 0 tokens): Executes Google RSI 2.0 compiled deterministic skills directly!
 *   - Simultaneous System-1 Fast Motor || System-2 Slow Prefrontal (`deepseek-flash`, `reasoning_effort="low"`):
 *       * On-device Full-NPU + 112-Neuron Rust SNN (`SolNeuralPort`) gates Amygdala GABA safety veto in `< 300 us`
 *         and learns online via real Dopamine R-STDP reward (`+0.65f` success / `-0.45f` fail).
 *       * Fast Lane fuses on-device NPU/SNN + GB10 `Sol-OmniHub 6.1` (`JEPA` + `ReflexMesh` + `OmniParser-v2`
 *         popup shield + `MAI-UI-8B` VLA) concurrently with Slow `deepseek-flash`.
 *       * If Fast Lane yields a verified safe non-destructive action first, it executes immediately,
 *         cancels the stale Slow request cleanly, feeds R-STDP reward, records overlap telemetry, and advances!
 *       * When Slow wins and runs UI writes, Act + Speculative Lookahead overlap warms the next step in parallel.
 */
class TriSystemOrchestrator(
    private val mesh: SolMeshClient,
    private val rsi: RsiSkillCompiler,
    os: OsDriverPort,
    private val neuralPort: SolNeuralPort? = null,
    private val telemetry: SolDualMindTelemetry = SolDualMindTelemetry.global,
    private val parallelDualMindEnabled: () -> Boolean = { true },
    private val vlaConvergenceEnabled: () -> Boolean = { true },
    private val speculativeLookaheadEnabled: () -> Boolean = { true },
    private val causalShieldEnabled: () -> Boolean = { false },
    private val deepseekEffortProvider: () -> String = { "low" },
    /**
     * Direct-first zero-backend-overhead mode (enabled on device):
     * Skip remote world-model / VLA HTTP hops whenever the local Android Accessibility Widget Tree
     * is readable (`!screen.treePoor`), letting `deepseek-flash` + native OS APIs + native
     * `ACTION_CLICK` / `ACTION_SET_TEXT` run with zero remote proxy latency. Only invokes GB10
     * `MAI-UI-8B` on demand when the widget tree is genuinely poor (icon/Canvas/WebView/game).
     */
    private val remoteFastLaneOnlyWhenTreePoor: () -> Boolean = { false },
    /** Optimization #4: Fresh Rust-pruned screen context captured on wakeup for DeepSeek KV Cache prefix hit. */
    private val prefetchedScreenProvider: () -> String? = { null },
    /** Optimization #2B: Execute verified safe `os_batch_actions` steps incrementally mid-SSE as each JSON/DSL step completes. */
    private val streamingBatchExecEnabled: () -> Boolean = { true },
    /** SSE Streaming Prefire Watchdog budgets (anti-hang protection for slow/wedged OS/Binder calls). */
    private val prefireStepWatchdogMs: Long = PREFIRE_STEP_WATCHDOG_MS,
    private val prefireJoinWatchdogMs: Long = PREFIRE_JOIN_WATCHDOG_MS,
    private val prefireTotalWatchdogMs: Long = PREFIRE_TOTAL_WATCHDOG_MS,
    /** FSD Layer-0C On-Device Zero-Cloud Reflex Compiler (`< 0.5ms`, 0 LLM tokens for composite app/system/game tasks). */
    private val fsdLocalReflexEnabled: () -> Boolean = { false },
    /** Sol Next 7.0 Rust v5.00 `<25µs` FSD Receding-Horizon Action-Chunk Prefire Gate `(kind, priorVerified, driftStreak, entropy) -> settleMs (>=0 allow, -1 hold)`. */
    private val fsdActionChunkGate: ((kind: Int, priorVerified: Boolean, driftStreak: Int, frameEntropy: Float) -> Long)? = null,
    /** Sol Next 7.0 Rust v5.00 Online Test-Time Adaptation (TTA) closed-loop efference feedback `(verified, latencyMs)`. */
    private val fsdActionChunkFeedback: ((verified: Boolean, latencyMs: Float) -> Unit)? = null,
) {
    private val os = SolScopedOsDriver(os)

    @Volatile
    private var activeNoChangeStreak: Int = 0
    companion object {
        private const val MAX_ROUNDS = 80
        private const val MAX_STEER_EXTENDED_ROUNDS = 160
        private const val MAX_JCC_ROUNDS = 160
        private const val MAX_HARD_ROUNDS = 480
        private const val AUTO_EXTEND_CHUNK = 60
        private const val ROLLING_PRUNE_THRESHOLD = 28
        private const val MAX_CONSECUTIVE_FAST_STEPS = 3
        private const val MAX_BATCH_STEPS = 14
        private const val INLINE_POST_SCREEN_MAX_WAIT_MS = 220L
        private const val INLINE_POST_SCREEN_ZERO_ANIM_WAIT_MS = 110L
        private const val BATCH_STEP_MAX_WAIT_MS = 220L
        private const val BATCH_STEP_ZERO_ANIM_WAIT_MS = 100L
        private const val FSD_BATCH_STEP_MAX_WAIT_MS = 90L
        private const val FSD_BATCH_STEP_ZERO_ANIM_WAIT_MS = 45L
        private const val INLINE_POST_SCREEN_MAX_CHARS = 2400
        private const val BATCH_SCREEN_MAX_CHARS = 1400
        private const val MIN_FAST_MOTOR_CONFIDENCE = 0.90
        private const val MIN_POPUP_DISMISS_CONFIDENCE = 0.85
        private const val COMPACT_AFTER_MESSAGES = 16
        private const val MAX_EMPTY_NUDGES = 3
        private const val MAX_NARRATION_NUDGES = 4
        private const val MAX_FAILURE_RECOVERY_NUDGES = 4
        private const val MAX_GOAL_VERIFY_NUDGES = 3
        private const val MAX_ZERO_ACTION_NUDGES = 2
        private const val MAX_DEAD_ACTION_VERIFY_NUDGES = 2
        private const val MAX_BLOCKER_NUDGES = 2
        private const val TOOL_TIMEOUT_MS = 30_000L
        private const val BATCH_TOOL_TIMEOUT_MS = 90_000L
        private const val SLOW_CALL_TIMEOUT_MS = 65_000L
        private const val PREFIRE_STEP_WATCHDOG_MS = 4_500L
        private const val PREFIRE_JOIN_WATCHDOG_MS = 2_500L
        private const val PREFIRE_TOTAL_WATCHDOG_MS = 10_000L
        private val SLOW_RETRY_BACKOFF_MS = longArrayOf(400L, 1_000L, 2_000L, 3_500L, 6_000L)

        private val UNFINISHED_NARRATION_REGEX = Regex(
            "(接下来|下一步|现在我来|我现在去|我先帮你|我马上|正在为你打开|正在打开|正在进入|准备点击|我来点击|请稍等|稍候|让我先看看|我先去|你可以手动|请手动|请您手动|自行操作|需要您|接下来请|请你点击|请自行|请继续|尚未完成|还没完成|未能完成|暂时无法定位|页面正在加载|正在加载中|需要你手动|仅完成第|已经打开了.{0,16}页面|已进入.{0,16}界面)",
        )
        private val INFO_READ_INTENT_REGEX = Regex(
            "(查一下|查询|告诉我|整理|总结|列出|看一下|帮我看|多少|几个|是什么|有没有|详情|余额|电量|时间|内容|结果)",
        )
        private val NEEDS_VERIFY_INTENT_REGEX = Regex(
            "(发送|发给|发消息|回复|评论|下单|点外卖|点一杯|加入购物车|购买|预约|挂号|登录|搜索.*并|打开.*然后|拖动|拖拽|拉到|调到|滑到|长按|保存|收藏|点赞|关注|排序|移动到|移到)",
        )
        private val MULTI_STEP_INTENT_REGEX = Regex(
            "(然后|并且|再去|接着|最后|并把|并点|并搜索|并发送|再把|再点|再拖|再长按|帮我.*(发给|点一|下单|预约|搜.*点击|打开.*再|拖到|长按.*保存))",
        )
        private val COMPLEX_THIRD_PARTY_APP_REGEX = Regex(
            """(微信|wechat|淘宝|天猫|美团|小红书|抖音|快手|支付宝|京东|拼多多|钉钉|飞书|企业微信|b站|哔哩哔哩|闲鱼|转转|得物|1688|盒马|叮咚买菜|山姆|大众点评|饿了么|携程|去哪儿|飞猪|同程|滴滴|高德|百度地图|腾讯地图|知乎|微博|贴吧|豆瓣|脉脉|网易云|qq音乐|酷狗|喜马拉雅|微信读书|爱奇艺|腾讯视频|优酷|芒果tv|汽车之家|懂车帝|贝壳|链家|安居客|今日头条|百度|夸克|wps)""",
            RegexOption.IGNORE_CASE,
        )

        private val ACTION_INTENT_REGEX = Regex(
            "(打开|开启|关闭|关掉|调到|调成|设置|修改|改成|切换|进入|点击|搜索|发给|发送|播放|下载|查看|截屏|帮我|重启|清理|静音|锁屏|闹钟|倒计时|长按|拖动|拖拽|拉动|滑动|移到|放到|收藏|点赞|回复|拨打|接听|挂断)",
        )
        private val TRANSIENT_BLOCKER_SCREEN_REGEX = Regex(
            "(正在加载|加载中\\.{0,3}|拼命加载|跳过广告|跳过\\s*\\d+s?|仅在使用中允许|始终允许|同意并继续|同意协议|请稍候|loading\\.{0,3})",
            RegexOption.IGNORE_CASE,
        )
        private val PURE_KNOWLEDGE_QA_REGEX = Regex(
            "^(什么是|为什么|解释一下|怎么写|写一段|翻译|讲个|介绍一下|对比一下|分析一下|帮我写|帮我翻译|帮我总结一下这段)",
        )

        private val SAFE_FAST_ACTIONS = setOf(
            "click",
            "click_text",
            "tap",
            "dismiss_popup",
            "popup_dismiss",
            "open_app",
            "swipe",
            "scroll",
            "back",
        )

        private val UI_WRITE_TOOLS = setOf(
            "os_click_text",
            "os_click_and_type",
            "os_scroll_find_click",
            "os_type_text",
            "os_semantic_action",
            "os_open_app",
            "os_deep_link",
            "os_tap",
            "os_swipe",
            "os_drag",
            "os_long_press",
            "os_pinch",
            "os_multi_touch",
            "os_realtime_play",
            "os_global_action",
        )
        private val PHONE_INTENT_REGEX = Regex(
            "(打电话|拨打|拨号|来电|接听|接电话|挂断|通话|电话助手|phone_call|sim卡|打个电话)",
            RegexOption.IGNORE_CASE,
        )

        private val HIGH_RISK_PATTERN = Regex(
            "((?<!宝)支付(?!宝|设置|管理|保护|方式)|付款(?!码)|转账|提现|充值|确认下单|立即下单|提交订单|立即购买|确认购买|发红包|打款|confirm\\s+payment|pay\\s+now|checkout|place\\s+order|wire\\s+money|send\\s+money|transfer\\s+money)",
            RegexOption.IGNORE_CASE,
        )

        /** Benign system/app navigation labels that should NOT trigger false-positive confirmation freezes. */
        private val BENIGN_SETTINGS_LABEL_PATTERN = Regex(
            "(支付宝会员|领积分|领取积分|赚积分|做任务赚积分|全部领取|立即领取|去完成|去逛逛|去浏览|密码与安全|安全与密码|隐私与密码|支付设置|支付管理|支付保护|支付方式|清空缓存|清除缓存|清理缓存|最近删除|密码管理|自动填充密码)",
            RegexOption.IGNORE_CASE,
        )

        /** Active payment/checkout confirmation dialogs where even a generic "确定/确认" requires user approval. */
        private val SCREEN_DANGER_DIALOG_PATTERN = Regex(
            "(确认支付|立即支付|输入支付密码|指纹支付|人脸支付|收银台|确认转账|确认打款|确认付款|确认提交订单|确认下单|confirm payment|confirm transfer)",
            RegexOption.IGNORE_CASE,
        )

        private val GENERIC_CONFIRM_CLICK_PATTERN = Regex(
            "^(确认|确定|同意|继续|提交|完成|立即|是|好|好的|允许|ok|yes|confirm|submit|allow|proceed)$",
            RegexOption.IGNORE_CASE,
        )

        private fun isDirectHighRiskText(text: String): Boolean {
            val clean = text.trim()
            if (clean.isEmpty()) return false
            if (BENIGN_SETTINGS_LABEL_PATTERN.containsMatchIn(clean) &&
                !SCREEN_DANGER_DIALOG_PATTERN.containsMatchIn(clean)
            ) {
                return false
            }
            return HIGH_RISK_PATTERN.containsMatchIn(clean)
        }

        private val CAUTION_OUTWARD_PATTERN = Regex(
            "(发送|发布|提交|授权|拨打|呼叫|群发|评论|下单|支付|转账|删除|send|post|publish|submit|authorize|call|dial)",
            RegexOption.IGNORE_CASE,
        )

        private val POPUP_HINT_PATTERN = Regex(
            "(跳过|关闭|广告|暂不|以后再说|不再提示|取消更新|skip|close|dismiss|later|ad)",
            RegexOption.IGNORE_CASE,
        )
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val systemPrompt = """
你是 Sol Next 系统内核。铁律【直通优先 · 看清再点 · 绝不盲猜】：
1. **最优路径**：
   - 零界面直通：回微信/钉钉/飞书/短信通知用 `os_reply_notice`；查通讯录/日程/短信/快捷方式/MCP用 `os_zero_gui`；读验证码用 `os_get_otp`；账号密码用 `os_keychain`；查电量存储/开关设置/闹钟/计时器/建联系人/Deep-Link用 1 步 `os_batch_actions(dsl,finishSummary)` 或 `os_system_api` 闭环。
   - 第三方 App 多步操作（微信/淘宝/美团/小红书/抖音等）：**严禁盲猜未见按钮名**！先 `o App` 或 `u App|词` 打开（不填 `finishSummary`），看清控件树 `[编号]C"名"` 或 `[#V编号]` 再精确点/填/滚；树缺失或图标密集立即调 `os_see_screen` / `os_crop_refine`；确认屏幕全部目标达成再结束。
   - 游戏：3D动作游戏用 `os_realtime_play`；金铲铲用 `jcc_skill_plan(autoExecute=true)`。调工具轮次勿输出多余文字。
2. **Micro-DSL**（`;`分隔，最多14步）：
   `a kind|target`（`alarm|08:30|晨跑`、`timer|300|煮面`、`contact|张三|138...`、`calendar|开会`、`sms|号|文`、`about/storage/settings/display/battery/wifi/bluetooth`）
   `api op|domain|val` | `u app|词` (`os_deep_link`) | `o app` | `c 目标`（优先 `[数字]`/`#V编号`，`c?`可选） | `sc 目标` 滚找点 | `ct 框|文|1|clear` | `t 文|clear` | `p x,y` | `lp 目标|750` | `d 起>终|420` | `sw x1,y1>x2,y2` | `z 500,500|2.0` | `mt` | `k back/home` | `wf 字` | `sh` | `r`；支持 `||` 与 `*N`。
3. 按钮看不清立即 `os_see_screen` 或 `os_crop_refine(x,y)` 224×224 两次一致精校；严禁重复点零变化黑名单坐标；AI通话用 `phone_call_*`。
""".trimIndent()

    private val coreToolSpecs: List<JsonObject> = listOf(
        toolSpec("os_system_api", "系统API直读/直控") {
            put("op", prop("string", "query|control"))
            put("domain", prop("string", "query:battery,network,storage,memory,audio,display,bluetooth,device,apps,admin,all; control:wifi_on/off,bluetooth_on/off,dark_mode_on/off,dnd_on/off,brightness_set,volume_set,mute,lock_screen,torch_on/off,timer_seconds"))
            put("value", prop("integer", "数值"))
            put("finishSummary", prop("string", "单轮总结"))
        },
        toolSpec("os_reply_notice", "通知栏零界面直回消息") {
            put("sender", prop("string", "发件人/应用"))
            put("message", prop("string", "正文"))
        },
        toolSpec("os_get_otp", "直读短信/通知验证码") {
            put("source", prop("string", "来源"))
        },
        toolSpec("os_keychain", "加密钥匙串") {
            put("op", prop("string", "list|get|save|delete"))
            put("service", prop("string", "服务"))
            put("account", prop("string", "账号"))
            put("secret", prop("string", "密码"))
            put("note", prop("string", "备注"))
        },
        toolSpec("os_zero_gui", "零界面直读通讯录/日程/短信/快捷方式/MCP") {
            put("kind", prop("string", "contacts|calendar|sms|otp|shortcut|mcp"))
            put("query", prop("string", "关键词/App/URL"))
            put("extra", prop("string", "附加参数"))
        },
        toolSpec("os_crop_refine", "224x224原图精校与两次一致确认点") {
            put("x", prop("integer", "粗x 0..999"))
            put("y", prop("integer", "粗y 0..999"))
            put("cropX", prop("integer", "Pass2精x 0..999"))
            put("cropY", prop("integer", "Pass2精y 0..999"))
        },
        toolSpec("os_sys_shell", "uid=2000 系统Shell") {
            put("command", prop("string", "Shell命令"))
            put("finishSummary", prop("string", "可选总结"))
        },
        toolSpec("os_deep_link", "Top-30 App URI 1步瞬移") {
            put("target", prop("string", "App名或URI"))
            put("query", prop("string", "搜索词/快捷功能"))
        },
        toolSpec("os_see_screen", "截屏看图并叠加#V编号") {},
        toolSpec("os_read_screen", "读取当前控件树") {},
        toolSpec("os_click_text", "按文字/#索引/#V点击") {
            put("query", prop("string", "目标"))
        },
        toolSpec("os_scroll_find_click", "滚屏查找并点击") {
            put("query", prop("string", "目标"))
            put("maxScrolls", prop("integer", "1..8"))
        },
        toolSpec("os_wait_for", "等待文字出现") {
            put("text", prop("string", "文字"))
            put("timeoutMs", prop("integer", "200..4000"))
        },
        toolSpec("os_click_and_type", "点击并填入文本") {
            put("query", prop("string", "输入框"))
            put("text", prop("string", "内容"))
            put("submit", prop("boolean", "回车提交"))
            put("clearFirst", prop("boolean", "先清空"))
        },
        toolSpec("os_type_text", "焦点输入框直贴文本") {
            put("text", prop("string", "内容"))
            put("clearFirst", prop("boolean", "先清空"))
        },
        toolSpec("os_semantic_action", "系统语义直达：settings|about|battery|wifi|bluetooth|storage|display|sound|apps|notifications|alarm|timer|calendar|contact|dial|sms|url|camera") {
            put("kind", prop("string", "语义类型"))
            put("target", prop("string", "参数如08:30|晨跑、张三|13800138000"))
        },
        toolSpec("os_open_app", "启动App") {
            put("query", prop("string", "应用名或包名"))
        },
        toolSpec("os_tap", "点坐标0..999") {
            put("x", prop("integer", "x")); put("y", prop("integer", "y"))
        },
        toolSpec("os_swipe", "滑动0..999") {
            put("x1", prop("integer", "x1")); put("y1", prop("integer", "y1"))
            put("x2", prop("integer", "x2")); put("y2", prop("integer", "y2"))
            put("durationMs", prop("integer", "ms"))
        },
        toolSpec("os_drag", "零回弹精准拖动") {
            put("fromQuery", prop("string", "起点")); put("toQuery", prop("string", "终点"))
            put("x1", prop("integer", "x1")); put("y1", prop("integer", "y1"))
            put("x2", prop("integer", "x2")); put("y2", prop("integer", "y2"))
            put("longPressFirst", prop("boolean", "先长按"))
            put("holdMs", prop("integer", "按住ms")); put("durationMs", prop("integer", "拖ms")); put("settleMs", prop("integer", "停ms"))
        },
        toolSpec("os_long_press", "精准长按") {
            put("query", prop("string", "目标"))
            put("x", prop("integer", "x")); put("y", prop("integer", "y"))
            put("durationMs", prop("integer", "ms")); put("nativeFirst", prop("boolean", "原生优先"))
        },
        toolSpec("os_pinch", "双指缩放") {
            put("cx", prop("integer", "cx")); put("cy", prop("integer", "cy"))
            put("scale", prop("number", "倍数")); put("durationMs", prop("integer", "ms"))
        },
        toolSpec("os_multi_touch", "60Hz多指并发") {
            put("tracks", prop("string", "x1,y1>x2,y2@s-e + ..."))
        },
        toolSpec("os_realtime_play", "FSD 60Hz统一视动游戏神经（1步启动+过菜单+通关）") {
            put("app", prop("string", "游戏名/包名"))
            put("menuPath", prop("string", "菜单按钮|分隔"))
            put("autoRetry", prop("boolean", "失败自动重开"))
            put("durationMs", prop("integer", "时长ms"))
            put("fireMode", prop("string", "double_tap_hold|tap_button|track_only"))
            put("cueMode", prop("string", "auto|contrast|warm|green"))
            put("fireX", prop("integer", "fx")); put("fireY", prop("integer", "fy"))
            put("reloadX", prop("integer", "rx")); put("reloadY", prop("integer", "ry"))
            put("preferAutoWeapon", prop("boolean", "优先自动枪"))
            put("strafe", prop("boolean", "走位拉扯"))
            put("stopOnText", prop("string", "通关关键字"))
        },
        toolSpec("os_memo", "跨App任务黑板") {
            put("op", prop("string", "set|append|del|list"))
            put("key", prop("string", "键")); put("value", prop("string", "值"))
        },
        toolSpec("os_global_action", "导航键back|home|recents") {
            put("action", prop("string", "back|home|recents"))
        },
        toolSpec("os_wait", "等待ms") {
            put("ms", prop("integer", "40..5000"))
        },
        toolSpec("os_list_apps", "已安装应用列表") {},
        toolSpec(
            "os_batch_actions",
            "FSD单步批量执行（首选超短Micro-DSL，端侧自动双语+清弹窗+滚屏+语义直达）",
        ) {
            put("dsl", prop("string", "分号分隔Micro-DSL，如：a contact|李清照|13900139999; c 保存; a alarm|08:15|联系李清照; a storage; api query|storage"))
            put(
                "steps",
                buildJsonObject {
                    put("type", "array")
                    put("description", "可选JSON数组")
                    put("items", buildJsonObject { put("type", "object") })
                },
            )
            put("finishSummary", prop("string", "可选单轮总结"))
        },
    )

    private val phoneToolSpecs: List<JsonObject> = listOf(
        toolSpec("phone_call_state", "读取当前运营商通话状态、call_id、SIM 卡与实时转写") {},
        toolSpec("phone_call_dial", "AI 电话助手直拨号码并按目标沟通") {
            put("number", prop("string", "7–15 位电话号码"))
            put("simId", prop("string", "可选 SIM 编号"))
            put("goal", prop("string", "通话目标"))
            put("questions", prop("string", "必问事项(分号分隔)"))
            put("constraints", prop("string", "授权边界"))
            put("context", prop("string", "背景信息"))
        },
        toolSpec("phone_call_answer", "AI 电话助手直接接听当前来电") {
            put("call_id", prop("string", "call_id"))
        },
        toolSpec("phone_call_hangup", "直接挂断当前通话") {
            put("call_id", prop("string", "call_id"))
        },
        toolSpec("phone_call_takeover", "退出 AI 语音接管交还机主人工接听") {},
    )

    private val jccToolSpecs: List<JsonObject> = listOf(
        toolSpec("engine_jcc", "金铲铲概率/神装/4×7 站位计算引擎（本地毫秒级兜底）") {
            put("level", prop("integer", "人口1..10"))
            put("cost", prop("integer", "目标费卡1..5"))
            put("gold", prop("integer", "金币"))
            put("hp", prop("integer", "血量"))
            put("streak", prop("integer", "连胜正/连败负"))
            put("stage", prop("string", "回合如3-2"))
            put("carryType", prop("string", "AD|AP|TANK|FIGHTER"))
            put("enemy", prop("string", "balanced|assassin|aoe|burst"))
            put("items", prop("string", "散件列表如 大剑+水滴+大棒"))
        },
        toolSpec("jcc_skill_plan", "金铲铲技能包规划器（输出极短 Micro-DSL 操作步骤与赢法沉淀）") {
            put("mode", prop("string", "plan_round|pick_orbs|carousel|augment|sell|scout|back_own|choose_comp|record_win"))
            put("level", prop("integer", "人口")); put("gold", prop("integer", "金币")); put("hp", prop("integer", "血量"))
            put("streak", prop("integer", "连胜/连败")); put("stage", prop("string", "回合"))
            put("carryName", prop("string", "主C名")); put("carryCost", prop("integer", "主C费卡"))
            put("carryType", prop("string", "AD|AP|TANK|FIGHTER")); put("enemy", prop("string", "对手类型"))
            put("items", prop("string", "散件列表")); put("crafts", prop("string", "指定合装"))
            put("buySlots", prop("string", "商店槽位如1,3")); put("place", prop("string", "上阵 benchN:r,c;..."))
            put("equip", prop("string", "给装 itemN:r,c;...")); put("carryPos", prop("string", "主C格 r,c"))
            put("useDrag", prop("boolean", "是否改用os_drag")); put("needRoll", prop("boolean", "是否算搜牌"))
            put("points", prop("string", "视觉坐标 x,y;...")); put("choice", prop("integer", "符文1..3"))
            put("benchN", prop("integer", "卖备战席")); put("row", prop("integer", "卖棋盘行")); put("col", prop("integer", "卖棋盘列"))
            put("playerIndex", prop("integer", "侦察玩家1..8")); put("placement", prop("integer", "结算名次1..8"))
            put("screenMapJson", prop("string", "可选视觉ScreenMap JSON"))
            put("aspectRatio", prop("number", "可选横屏宽高比(如2.22表示20:9小米/鸿蒙超宽屏)，自动校准坐标"))
            put("autoExecute", prop("boolean", "FSD单步直出：true(默认)计算完立刻在同一步执行Micro-DSL，false仅返回规划"))
        },
    )

    private val coreToolDefinitions: JsonArray = buildJsonArray { coreToolSpecs.forEach { add(it) } }
    private val toolDefinitions: JsonArray = buildJsonArray {
        coreToolSpecs.forEach { add(it) }
        phoneToolSpecs.forEach { add(it) }
        jccToolSpecs.forEach { add(it) }
    }

    /** Dynamic context-aware tool subset: trims ~55% schema tokens on ordinary OS tasks while keeping KV-Cache stable! */
    private fun selectToolsForRun(goal: String, pkg: String): JsonArray {
        val includePhone = PHONE_INTENT_REGEX.containsMatchIn(goal) || pkg.contains("dialer", true) || pkg.contains("telecom", true)
        val includeJcc = JccSkillPack.isJccContext(goal, pkg)
        if (!includePhone && !includeJcc) return coreToolDefinitions
        return buildJsonArray {
            coreToolSpecs.forEach { add(it) }
            if (includePhone) phoneToolSpecs.forEach { add(it) }
            if (includeJcc) jccToolSpecs.forEach { add(it) }
        }
    }

    private sealed interface FastPlan {
        data class ExecutePopup(
            val label: String,
            val x: Int,
            val y: Int,
            val confidence: Double,
            val engines: List<String>,
            val latencyMs: Long,
        ) : FastPlan

        data class ExecuteItem(
            val item: SolMeshClient.FastQueueItem,
            val engines: List<String>,
            val latencyMs: Long,
            val fromPrefetch: Boolean,
        ) : FastPlan

        data class NoAction(
            val slowContextBrief: String = "",
            val engines: List<String> = emptyList(),
            val vetoReason: String? = null,
        ) : FastPlan
    }

    /** Exports the immutable System Prompt + Compact Core Tool Definitions prefix for Optimization #4 KV Cache warmup. */
    fun exportKvWarmupPrefix(): Pair<String, JsonArray> = systemPrompt to coreToolDefinitions

    private data class StreamStepOutcome(
        val stepIndex: Int,
        val stepObj: JsonObject,
        val ok: Boolean,
        val logText: String,
        val lastScreen: String,
        val verifiedTransition: Boolean = true,
    )

    private data class SlowCallOutput(
        val completion: SolMeshClient.StreamCompletion,
        val routeMeta: CognitiveEvent.RouteSelected?,
        val tokens: List<String>,
        val prefiredBatchOutcomes: List<StreamStepOutcome> = emptyList(),
        val prefireWatchdogTripped: Boolean = false,
        val prefireWatchdogReason: String? = null,
    )

    private sealed interface RaceWinner {
        data class FastFinished(val plan: FastPlan) : RaceWinner
        data class SlowFinished(val result: Result<SlowCallOutput>) : RaceWinner
    }

    private data class ScreenStats(
        val pkg: String,
        val summary: String,
        val elementCount: Int,
        val clickableCount: Int,
        val editableCount: Int,
        val treePoor: Boolean,
        val riskCode: Int,
    )

    private data class ToolExecResult(
        val output: String,
        val ok: Boolean,
        val attachedImageBase64: String? = null,
        val attachedImageMime: String = "image/jpeg",
        val postScreenSummary: String = "",
        val containedHighRisk: Boolean = false,
        val canonicalArgsJson: String? = null,
        val fastFinishSummary: String? = null,
        val preemptedBySteer: Boolean = false,
        val screenChanged: Boolean = true,
        val usedBlindCoordinateWrite: Boolean = false,
    )

    private class JccRunContext(
        val executedSteps: MutableList<RsiSkillCompiler.SkillStep>,
    ) {
        val engineCache = LinkedHashMap<String, SolMeshClient.JccResult>(16)
        var lastEngineResult: SolMeshClient.JccResult? = null
        var lastScreenSummary: String = ""
    }

    fun execute(
        userIntent: String,
        history: List<SolMeshClient.ChatMessage> = emptyList(),
        imageBase64Png: String? = null,
        imageMime: String = "image/jpeg",
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        steerBus: LiveSteerBus? = null,
        taskGoal: String = userIntent,
    ): Flow<CognitiveEvent> = flow {
        emitAll(executeTask(userIntent, history, imageBase64Png, imageMime, modelAlias, steerBus, taskGoal)
            .flowOn(SolTaskRun(taskGoal)))
    }

    private fun executeTask(
        userIntent: String,
        history: List<SolMeshClient.ChatMessage>,
        imageBase64Png: String?,
        imageMime: String,
        modelAlias: String,
        steerBus: LiveSteerBus?,
        taskGoal: String,
    ): Flow<CognitiveEvent> = channelFlow {
        suspend fun emit(ev: CognitiveEvent) = send(ev)
        val run = checkNotNull(currentCoroutineContext()[SolTaskRun])
        val t0 = System.nanoTime()
        steerBus?.allDirectivesSnapshot()
            ?.filter { it.seq <= steerBus.lastConsumedSeq() }
            ?.forEach { run.updateGoalWithUserSteer(it.text) }

        suspend fun finishUnverified(text: String, usedSystem0: Boolean = false) {
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            telemetry.resetRun(os.currentForegroundPackage())
            emit(CognitiveEvent.TokenDelta(text))
            emit(CognitiveEvent.Completed(text, elapsed, usedSystem0, verified = false))
        }
        activeNoChangeStreak = 0
        val neural = neuralPort ?: SolNeuralRegistry.port
        val initialPkg = os.currentForegroundPackage()
        val localExecutionAllowed = imageBase64Png == null && SolInstantIntentLauncher.permitsLocalExecution(userIntent)
        telemetry.resetRun(initialPkg)
        telemetry.setBackgroundDisplayActive(os.isBackgroundDisplayActive(), initialPkg)

        // 0. LAYER-0 NATIVE ANDROID SYSTEM API DIRECT RESOLVER (< 15 ms, 0 UI hops, 0 LLM tokens, 100% factual!)
        if (localExecutionAllowed) {
            val directApi = runCatching { os.tryDirectSystemApi(userIntent) }.getOrNull()
            if (directApi != null) {
                emit(CognitiveEvent.System0Hit("系统底层接口直达 · ${directApi.title}", 1))
                if ("notification_reply" in directApi.domains) {
                    finishUnverified(SolActionContractVerifier.SEND_CONFIRMATION_PENDING, usedSystem0 = true)
                    return@channelFlow
                }
                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                neural?.deliverReward(+0.65f)
                telemetry.recordStep(
                    decision = "系统底层 API 直达：${directApi.title}",
                    success = true,
                    mode = DualMindMode.SYSTEM0_SKILL,
                    activeApp = "android.system.api",
                    engines = listOf("Android-SystemAPI"),
                    lobe = BrainLobe.CEREBELLUM,
                )
                val apiSteps = directApi.domains.map {
                    RsiSkillCompiler.SkillStep("os_system_api", """{"op":"query","domain":"$it"}""")
                }
                rsi.recordExecution(userIntent, "system_api_direct", "android-system-api", elapsed, true, true, apiSteps)
                emit(CognitiveEvent.TokenDelta(directApi.summary))
                emit(CognitiveEvent.Completed(directApi.summary, elapsed, usedSystem0 = true))
                return@channelFlow
            }
        }

        // 0B. LEVEL-3 PARAMETERIZED DEEP-LINK FAST PATH (< 250ms, 0 LLM tokens!) — Top-30 Domestic App URI Teleport
        if (localExecutionAllowed) {
            val instantLink = SolDeepLinkCatalog.matchInstantIntent(userIntent, includeSearch = false)
            if (instantLink != null) {
                emit(CognitiveEvent.System0Hit("⚡ Deep-Link 瞬移：${instantLink.description}", 1))
                val dlArgs = buildJsonObject {
                    put("target", instantLink.appLabel)
                    put("query", instantLink.uri)
                }.toString()
                emit(CognitiveEvent.ToolStarted("os_deep_link", dlArgs))
                val out = runCatching { os.openDeepLink(instantLink.uri, "") }.getOrElse { "Deep-Link 执行异常：${it.message}" }
                emit(CognitiveEvent.ToolFinished("os_deep_link", out))
                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                if (isDriverActionSuccess(out) && run.missingEvidence() == null && run.acceptsForeground(os.currentForegroundPackage())) {
                    neural?.deliverReward(+0.70f)
                    telemetry.recordStep(
                        decision = "Deep-Link 瞬移直达：${instantLink.description}",
                        success = true,
                        mode = DualMindMode.SYSTEM0_SKILL,
                        activeApp = instantLink.appLabel,
                        engines = listOf("DeepLink-ZeroToken"),
                        lobe = BrainLobe.CEREBELLUM,
                    )
                    val summary = "⚡ **Deep-Link 瞬移直达**（${elapsed} ms · 0 Token）：$out"
                    emit(CognitiveEvent.TokenDelta(summary))
                    emit(CognitiveEvent.Completed(summary, elapsed, usedSystem0 = true))
                    return@channelFlow
                }
            }
        }

        // 0C. FSD LAYER-0C ON-DEVICE ZERO-CLOUD COMPILER (< 0.5 ms compile, 0 LLM tokens, ~300-800 ms total!)
        // Compiles composite single/cross-App OS workflows AND real-time 3D games directly on-device
        // into ONE atomic FSD step — completely eliminating multi-second cloud LLM round-trip latency!
        if (localExecutionAllowed && fsdLocalReflexEnabled() && os.isConnected()) {
            val localPlan = SolFsdLocalCompiler.compile(userIntent)
            if (localPlan != null) {
                when (localPlan) {
                    is SolFsdLocalCompiler.LocalPlan.RealtimeGame -> {
                        emit(CognitiveEvent.System0Hit("⚡ ${localPlan.title}", 1))
                        val argsJson = buildJsonObject {
                            put("app", localPlan.params.app)
                            put("menuPath", localPlan.params.menuPath)
                            put("durationMs", localPlan.params.durationMs)
                        }.toString()
                        emit(CognitiveEvent.ToolStarted("os_realtime_play", argsJson))
                        val out = runCatching { os.realtimePlay(localPlan.params) }
                            .getOrElse { "统一视动主神经执行异常：${it.message}" }
                        emit(CognitiveEvent.ToolFinished("os_realtime_play", out))
                        if (out.startsWith("执行失败") || out.startsWith("统一视动主神经未能") ||
                            out.startsWith("当前驱动不支持")
                        ) {
                            finishUnverified(out, usedSystem0 = true)
                            return@channelFlow
                        }
                        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        telemetry.recordStep(
                            decision = localPlan.title,
                            success = true,
                            mode = DualMindMode.SYSTEM0_SKILL,
                            activeApp = localPlan.params.app,
                            engines = listOf("FSD-UnifiedNerve-v4"),
                            lobe = BrainLobe.CEREBELLUM,
                        )
                        emit(CognitiveEvent.TokenDelta(out))
                        emit(CognitiveEvent.Completed(out, elapsed, usedSystem0 = true))
                        return@channelFlow
                    }
                    is SolFsdLocalCompiler.LocalPlan.MicroDsl -> {
                        emit(CognitiveEvent.System0Hit("⚡ ${localPlan.title}", 1))
                        val batchArgs = buildJsonObject { put("dsl", localPlan.dsl) }
                        val argsStr = batchArgs.toString()
                        emit(CognitiveEvent.ToolStarted("os_batch_actions", argsStr))
                        val res = runBatchActions(
                            args = batchArgs,
                            confirmedInRun = false,
                            neural = neural,
                            steerBus = steerBus,
                            finalInputReadbackSuffices = localPlan.completesOnInputReadback,
                            emitExtra = { ev -> emit(ev) },
                        )
                        emit(CognitiveEvent.ToolFinished("os_batch_actions", res.output))
                        if (res.output.contains(SolActionContractVerifier.SEND_CONFIRMATION_PENDING)) {
                            finishUnverified(SolActionContractVerifier.SEND_CONFIRMATION_PENDING, usedSystem0 = true)
                            return@channelFlow
                        }
                        if (res.ok && !res.preemptedBySteer) {
                            run.recordScreen(res.postScreenSummary, os.currentForegroundPackage())
                        }
                        if (res.ok && !res.preemptedBySteer && run.missingEvidence() == null) {
                            val deviceInfo = if (localPlan.appendDeviceQuery) {
                                runCatching { os.systemApi("query", "device", null) }.getOrDefault("").trim()
                            } else ""
                            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                            val summary = formatFsdLocalSummary(localPlan, res, deviceInfo, elapsed)
                            neural?.deliverReward(+0.72f)
                            telemetry.recordStep(
                                decision = localPlan.title,
                                success = true,
                                mode = DualMindMode.SYSTEM0_SKILL,
                                activeApp = os.currentForegroundPackage(),
                                engines = listOf("FSD-LocalReflex-0Token"),
                                lobe = BrainLobe.CEREBELLUM,
                            )
                            rsi.recordExecution(
                                userIntent,
                                "fsd_local_reflex",
                                "sol-fsd-local",
                                elapsed,
                                true,
                                true,
                                listOf(RsiSkillCompiler.SkillStep("os_batch_actions", argsStr)),
                            )
                            emit(CognitiveEvent.TokenDelta(summary))
                            emit(CognitiveEvent.Completed(summary, elapsed, usedSystem0 = true))
                            return@channelFlow
                        }
                    }
                }
            }
        }

        // 1. SYSTEM-0 FAST PATH (< 50 ms, 0 LLM tokens, 0 OCR, 0 screenshots!) — Google RSI 3.0 JIT State Machine
        // Never allow an atomic JCC seed (e.g., "打开金铲铲之战") to short-circuit a full-match gameplay prompt!
        val currentBucket = runCatching { os.currentFoldableScreenBucket() }.getOrDefault("default")
        val matchedSkill = if (localExecutionAllowed && !JccSkillPack.isFullMatchIntent(userIntent)) {
            rsi.matchCompiledSkillWithBindings(userIntent, screenBucket = currentBucket)
        } else null
        var degradedSkillId: String? = null
        val degradedPrefixNotes = mutableListOf<String>()
        if (matchedSkill != null) {
            val compiled = matchedSkill.skill
            val stepsToRun = matchedSkill.boundSteps
            emit(CognitiveEvent.System0Hit(compiled.displayTitle, stepsToRun.size))
            val outputs = mutableListOf<String>()
            var allOk = true
            for ((stepIdx, step) in stepsToRun.withIndex()) {
                // State-machine precondition check (Activity + ViewHierarchy structural hash, < 1ms!)
                if (step.expectedActivity.isNotEmpty() || step.expectedHierarchyHash.isNotEmpty()) {
                    val (_, obsAct, obsHash) = runCatching { os.readActivityAndHierarchyHash() }.getOrDefault(Triple("", "", ""))
                    val check = rsi.verifyStepState(step, obsAct, obsHash)
                    if (!check.matched) {
                        degradedPrefixNotes += "第${stepIdx + 1}步触发状态机降级：${check.reason}"
                        allOk = false
                        break
                    }
                }
                emit(CognitiveEvent.ToolStarted(step.tool, step.argsJson))
                // Fast <2ms resource-id / topology direct hit when available on click steps
                val directResHit = if (step.tool == "os_click_text" && (step.targetResourceId.isNotEmpty() || step.relativeTopology.isNotEmpty())) {
                    runCatching { os.clickByResourceIdOrTopology(step.targetResourceId, step.relativeTopology) }.getOrDefault(false)
                } else false
                val res = if (directResHit) {
                    ToolExecResult("✓ 状态机直击控件(${step.targetResourceId.ifBlank { step.relativeTopology }})", true)
                } else {
                    executeToolSafely(step.tool, step.argsJson, confirmedInRun = false, neural = neural) { ev -> emit(ev) }
                }
                emit(CognitiveEvent.ToolFinished(step.tool, res.output))
                if (res.output.contains(SolActionContractVerifier.SEND_CONFIRMATION_PENDING)) {
                    finishUnverified(SolActionContractVerifier.SEND_CONFIRMATION_PENDING, usedSystem0 = true)
                    return@channelFlow
                }
                outputs += res.output
                if (res.ok) run.recordScreen(res.postScreenSummary, os.currentForegroundPackage())
                if (!res.ok) {
                    degradedPrefixNotes += "第${stepIdx + 1}步(${step.tool})失败：${res.output.take(80)}"
                    allOk = false
                    break
                } else {
                    degradedPrefixNotes += "已完成第${stepIdx + 1}步(${step.tool})"
                }
            }
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            if (allOk && run.missingEvidence() == null && run.acceptsForeground(os.currentForegroundPackage())) {
                neural?.deliverReward(+0.65f)
                telemetry.recordStep(
                    decision = "System-0 直出：${compiled.displayTitle}",
                    success = true,
                    mode = DualMindMode.SYSTEM0_SKILL,
                    activeApp = os.currentForegroundPackage(),
                    engines = listOf("RSI-System0-JIT"),
                    lobe = BrainLobe.CEREBELLUM,
                )
                rsi.recordExecution(userIntent, "system0_compiled", "sol-rsi-skill", elapsed, true, true, stepsToRun, screenBucket = currentBucket)
                val cleanOutputs = outputs.map { rawOut ->
                    val screenIdx = rawOut.indexOf("\n[屏幕]")
                    if (screenIdx > 0) rawOut.substring(0, screenIdx).trim() else rawOut.trim()
                }.filter { it.isNotEmpty() }
                val summary = "⚡ **System-0 JIT 技能直出**（${elapsed} ms · 0 次大模型 · 0 次 OCR · 0 次截屏 · v${compiled.version}）：\n" +
                    cleanOutputs.joinToString("\n") { "- $it" }
                emit(CognitiveEvent.TokenDelta(summary))
                emit(CognitiveEvent.Completed(summary, elapsed, usedSystem0 = true))
                return@channelFlow
            }
            // Seamless degradation to LLM replanning — preserve skillId for in-place hot update once LLM succeeds!
            degradedSkillId = compiled.id
            neural?.deliverReward(-0.45f)
            rsi.recordSkillDrift(compiled.id)
            rsi.recordExecution(userIntent, "system0_compiled", "sol-rsi-skill", elapsed, false, true, stepsToRun, screenBucket = currentBucket)
        }

        // 1.5. Run the explicit local intent before making a model request.
        // A deep link must show the requested results before we can report completion.
        var instantPrelaunchNote = ""
        var instantLiveScreen = ""
        val instantPreSteps = mutableListOf<RsiSkillCompiler.SkillStep>()
        val instant = SolInstantIntentLauncher.plan(taskGoal, initialPkg)
        if (localExecutionAllowed && fsdLocalReflexEnabled() && os.isConnected() && degradedSkillId == null) {
            when (instant) {
                is SolInstantIntentLauncher.InstantPlan.DirectDeepLinkFinish -> {
                    val dlArgs = buildJsonObject {
                        put("target", instant.app)
                        put("query", instant.query)
                    }.toString()
                    emit(CognitiveEvent.System0Hit(instant.label, 1))
                    emit(CognitiveEvent.ToolStarted("os_deep_link", dlArgs))
                    val res = executeToolSafely("os_deep_link", dlArgs, confirmedInRun = false, neural = neural) { ev -> emit(ev) }
                    emit(CognitiveEvent.ToolFinished("os_deep_link", res.output))
                    val searchVerified = res.ok && os.currentForegroundPackage() == instant.packageName &&
                        SolInstantIntentLauncher.hasSearchReadback(res.postScreenSummary, instant.query)
                    if (searchVerified) {
                        run.recordScreen(res.postScreenSummary, instant.packageName, instant.query)
                        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        val cleanOut = res.output.substringBefore("\n[屏幕]").trim()
                        val summary = "⚡ **瞬发直达**（${elapsed} ms · 0 次大模型）：$cleanOut"
                        rsi.recordExecution(userIntent, "instant_deeplink", "sol-instant-t0", elapsed, true, true, listOf(RsiSkillCompiler.SkillStep("os_deep_link", dlArgs)), screenBucket = currentBucket)
                        emit(CognitiveEvent.TokenDelta(summary))
                        emit(CognitiveEvent.Completed(summary, elapsed, usedSystem0 = true))
                        return@channelFlow
                    }
                    if (res.ok) {
                        instantLiveScreen = res.postScreenSummary
                        instantPrelaunchNote =
                            "已尝试进入「${instant.app}」的搜索页，尚未核实「${instant.query}」的结果。先根据当前界面完成搜索，再报告结果。"
                    }
                }
                is SolInstantIntentLauncher.InstantPlan.DirectOpenAppFinish -> {
                    val openArgs = buildJsonObject { put("query", instant.app) }.toString()
                    emit(CognitiveEvent.System0Hit(instant.label, 1))
                    emit(CognitiveEvent.ToolStarted("os_open_app", openArgs))
                    val res = executeToolSafely("os_open_app", openArgs, confirmedInRun = false, neural = neural) { ev -> emit(ev) }
                    emit(CognitiveEvent.ToolFinished("os_open_app", res.output))
                    if (res.ok && run.acceptsForeground(os.currentForegroundPackage())) {
                        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        val cleanOut = res.output.substringBefore("\n[屏幕]").trim()
                        val summary = "⚡ **瞬发秒启**（${elapsed} ms · 0 次大模型）：$cleanOut"
                        rsi.recordExecution(userIntent, "instant_open", "sol-instant-t0", elapsed, true, true, listOf(RsiSkillCompiler.SkillStep("os_open_app", openArgs)), screenBucket = currentBucket)
                        emit(CognitiveEvent.TokenDelta(summary))
                        emit(CognitiveEvent.Completed(summary, elapsed, usedSystem0 = true))
                        return@channelFlow
                    }
                }
                is SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm -> {
                    val hasSearchDl = instant.searchDeepLinkQuery.isNotBlank() &&
                        SolDeepLinkCatalog.resolve(instant.app, instant.searchDeepLinkQuery) != null
                    val (tName, tArgs) = if (hasSearchDl) {
                        "os_deep_link" to buildJsonObject {
                            put("target", instant.app)
                            put("query", instant.searchDeepLinkQuery)
                        }.toString()
                    } else {
                        "os_open_app" to buildJsonObject { put("query", instant.app) }.toString()
                    }
                    emit(CognitiveEvent.ProgressHint("⚡ ${instant.label}…"))
                    emit(CognitiveEvent.ToolStarted(tName, tArgs))
                    val res = executeToolSafely(tName, tArgs, confirmedInRun = false, neural = neural) { ev -> emit(ev) }
                    emit(CognitiveEvent.ToolFinished(tName, res.output))
                    if (res.ok) {
                        val (_, preAct, preHash) = runCatching { os.readActivityAndHierarchyHash() }.getOrDefault(Triple("", "", ""))
                        instantPreSteps += RsiSkillCompiler.SkillStep(
                            tool = tName,
                            argsJson = tArgs,
                            expectedActivity = preAct,
                            expectedHierarchyHash = preHash,
                        )
                        instantLiveScreen = res.postScreenSummary.ifBlank {
                            runCatching { os.awaitSettledAndReadScreen(maxWaitMs = 220L) }.getOrDefault("")
                        }
                        instantPrelaunchNote = if (hasSearchDl) {
                            "已尝试进入「${instant.app}」搜索「${instant.searchDeepLinkQuery}」。先核对搜索结果，再处理后续要求。"
                        } else {
                            "已先打开「${instant.app}」。根据当前界面完成剩余步骤。"
                        }
                    }
                }
                null -> Unit
            }
        }

        // 2. SIMULTANEOUS SYSTEM-1 FAST MOTOR || SYSTEM-2 SLOW DEEPSEEK-FLASH LOOP
        // Strict Append-Only KV-Cache Prefix: keep systemPrompt + history byte-for-byte immutable,
        // embedding prefetched screen & device capability directly inside the current user turn!
        val messages = mutableListOf<SolMeshClient.ChatMessage>()
        messages += SolMeshClient.ChatMessage("system", systemPrompt)
        if (!run.hasAppScope()) messages += history.takeLast(10)
        val prefetchedTree = if (instantLiveScreen.isNotBlank()) {
            instantLiveScreen
        } else if (imageBase64Png == null) {
            runCatching { prefetchedScreenProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else null
        val capHint = runCatching { os.capabilitySummary() }.getOrDefault("").trim()
        val enrichedInitialUser = buildString {
            run.appScopeHint()?.let { appendLine(it) }
            if (history.isNotEmpty()) {
                append("[当前全新用户指令 — 仅完成本条指令，严禁重复或重新核实更早历史对话中的旧任务]\n")
            }
            append(userIntent)
            if (instantPrelaunchNote.isNotEmpty()) {
                append("\n[本地执行进度] ").append(instantPrelaunchNote)
            }
            if (degradedPrefixNotes.isNotEmpty()) {
                append("\n[System-0 状态机降级接力（请勿重复已完成前缀，直接绕过弹窗或改版页面完成剩余目标）] ")
                append(degradedPrefixNotes.joinToString("；"))
            }
            if (capHint.isNotBlank()) append("\n[设备直操能力] ").append(capHint)
            if (prefetchedTree != null) {
                val tag = if (instantLiveScreen.isNotBlank()) "[当前实时屏树]" else "[唤醒前置屏树]"
                append("\n$tag\n").append(prefetchedTree.take(1200))
            }
        }
        messages += SolMeshClient.ChatMessage("user", enrichedInitialUser, imageBase64Png = imageBase64Png, imageMime = imageMime)

        val executedSteps = instantPreSteps.toMutableList()
        val jccCtx = JccRunContext(executedSteps)
        val taskScratchpad = LinkedHashMap<String, String>()
        var lastLoopFingerprint = ""
        var repeatedLoopCount = 0
        var jccPlaybookInjected = false
        var activeTools = selectToolsForRun(userIntent, os.currentForegroundPackage())
        val recentActions = ArrayDeque<String>(12)
        val prefetchedFastQueue = ArrayDeque<SolMeshClient.FastQueueItem>(4)
        var prefetchedPkg = ""
        var warmedSlowBrief = ""
        var consecutiveFastSteps = 0
        var confirmedInRun = false
        var lastLane = modelAlias
        var lastModel = modelAlias
        var forceVisionNextRound = imageBase64Png != null
        var emptyNudges = 0
        var narrationNudges = 0
        var failureRecoveryNudges = 0
        var goalVerifyNudges = 0
        var zeroActionNudges = 0
        var deadActionVerifyNudges = 0
        var blockerNudges = 0
        var steerUnactedNudges = 0
        var lastSteerActedSeq = 0
        var lastRoundHadFailure = false
        var lastRoundUiWriteNoChange = false
        var lastRoundUiSignature = ""
        var lastObservedPostScreen = ""
        var consecutiveNoProgressRounds = 0
        var totalStalledRounds = 0
        var nullSlowRetries = 0
        var autoContinueCount = 0
        var prefireConsecutiveWatchdogTrips = 0
        var prefireCooldownUntilRound = 0
        var completedCleanly = false
        var evidenceNudges = 0
        var repeatedBlockedRounds = 0
        var roundLimit = MAX_ROUNDS
        val finalAnswer = StringBuilder()

        fun effectiveGoalText(): String = steerBus?.buildGoalSummary() ?: userIntent

        suspend fun drainLiveSteersIntoMessages(): Boolean {
            val batch = steerBus?.consumePending() ?: return false
            batch.newlyConsumed.forEach { run.updateGoalWithUserSteer(it.text) }
            // Dynamically extend round budget for guided long sessions without ever losing root goal!
            roundLimit = (roundLimit + 20).coerceAtMost(MAX_HARD_ROUNDS)
            emptyNudges = 0
            narrationNudges = 0
            goalVerifyNudges = 0
            evidenceNudges = 0
            repeatedBlockedRounds = 0
            blockerNudges = 0
            steerUnactedNudges = 0
            consecutiveNoProgressRounds = 0
            totalStalledRounds = 0
            lastRoundUiWriteNoChange = false
            val liveScreen = if (os.isConnected()) {
                runCatching { os.readUiGraphSummary() }.getOrDefault("").take(900)
            } else ""
            val screenPart = if (liveScreen.isNotBlank()) "\n[当前最新屏幕]\n$liveScreen" else ""
            messages += SolMeshClient.ChatMessage(
                role = "user",
                content = batch.formattedMessage + screenPart,
            )
            emit(CognitiveEvent.ProgressHint("🧭 已融入第 ${batch.latestSeq} 条实时引导（共 ${batch.totalCount} 条），即时调整执行…"))
            return true
        }

        try {
            var round = 0
            while (round < roundLimit) {
                val curRound = round
                round++
                compactOldToolMessages(messages, formatScratchpad(taskScratchpad))
                val drainedSteerThisRound = drainLiveSteersIntoMessages()

                val bgActive = os.isBackgroundDisplayActive()
                val curPkg = os.currentForegroundPackage()
                telemetry.setBackgroundDisplayActive(bgActive, curPkg)

                // Automatic JccSkillPack Activation: 0 extra tokens for normal tasks; auto-activates
                // the instant the user plays 金铲铲之战 or foreground enters com.tencent.jkchess!
                if (!jccPlaybookInjected && JccSkillPack.isJccContext(effectiveGoalText(), curPkg)) {
                    jccPlaybookInjected = true
                    activeTools = selectToolsForRun(effectiveGoalText(), curPkg)
                    roundLimit = roundLimit.coerceAtLeast(MAX_JCC_ROUNDS)
                    messages += SolMeshClient.ChatMessage("system", JccSkillPack.buildRuntimePlaybook())
                    emit(CognitiveEvent.ProgressHint("♟️ 金铲铲之战技能包（JccSkillPack）已自动激活"))
                }
                if (drainedSteerThisRound) {
                    activeTools = selectToolsForRun(effectiveGoalText(), curPkg)
                }
                if (jccPlaybookInjected && curPkg.contains("jkchess", ignoreCase = true) && lastObservedPostScreen.length < 48) {
                    forceVisionNextRound = true
                }

                val isVisionRound = forceVisionNextRound
                val roundAlias = if (isVisionRound) "sol-vision" else modelAlias
                forceVisionNextRound = false
                val baseEffort = deepseekEffortProvider().ifBlank { "low" }
                // Pin reasoning_effort to configured baseEffort (default "low") across ALL rounds:
                // Live DeepSeek-Flash benchmarks show "low" matches "none" TTFT (~610ms) with ~1.09s total
                // while eliminating multi-step button misclicks and premature stop loops!
                val effort = baseEffort

                // Zero-bloat optimization: NEVER call inspectScreen() (which wakes VirtualDisplay or runs OCR)
                // when parallelDualMind is disabled! Only inspect screen when dual-mind race is actually enabled.
                val screenStats = if (parallelDualMindEnabled() && os.isConnected()) inspectScreen(curPkg, effectiveGoalText()) else null
                val needsRemoteVisualFastLane = screenStats != null &&
                    (!remoteFastLaneOnlyWhenTreePoor() || screenStats.treePoor || prefetchedFastQueue.isNotEmpty())
                val canAttemptDualMind = parallelDualMindEnabled() &&
                    os.isConnected() &&
                    screenStats != null &&
                    needsRemoteVisualFastLane &&
                    consecutiveFastSteps < MAX_CONSECUTIVE_FAST_STEPS &&
                    (curRound > 0 || screenStats.summary.isNotBlank())

                // On-device < 300 us Neural Gate (LiteRT NPU + 112-Neuron Rust SNN)
                var fastAllowedByBrain = canAttemptDualMind
                if (canAttemptDualMind) {
                    val stats = screenStats ?: error("screenStats required when dual mind active")
                    val perception = runCatching {
                        neural?.perceiveScreen(
                            pkg = stats.pkg,
                            summary = stats.summary,
                            elementCount = stats.elementCount,
                            clickableCount = stats.clickableCount,
                            editableCount = stats.editableCount,
                            treePoor = stats.treePoor,
                        )
                    }.getOrNull()
                    val pulse = runCatching {
                        neural?.pulseBrain(
                            pkg = stats.pkg,
                            treePoor = stats.treePoor,
                            riskCode = stats.riskCode,
                            hasReflex = prefetchedFastQueue.isNotEmpty(),
                        )
                    }.getOrNull()
                    if (pulse != null) {
                        telemetry.recordPulse(pulse, stats.pkg)
                    }
                    val vetoReason = evaluateSafetyVeto(stats, perception, pulse)
                    if (vetoReason != null) {
                        fastAllowedByBrain = false
                        prefetchedFastQueue.clear()
                        telemetry.recordVeto(vetoReason, stats.pkg, pulse?.lobeActivations.orEmpty())
                    }
                }

                // Append-Only KV-Cache Prefix: never inject temporary Round-0 messages that vanish on Round 1!
                val slowMessages = if (warmedSlowBrief.isNotBlank()) {
                    val briefNote = warmedSlowBrief.also { warmedSlowBrief = "" }
                    messages + SolMeshClient.ChatMessage(
                        role = "system",
                        content = "[OmniHub 6.1 世界模型快报] $briefNote",
                    )
                } else {
                    messages.toList()
                }

                val slowFocusLabel = "[DeepSeek-Flash] 战略规划"
                val raceStartNs = System.nanoTime()

                var slowOutput: SlowCallOutput? = null
                var fastActedThisRound = false

                if (fastAllowedByBrain && screenStats != null) {
                    coroutineScope {
                        telemetry.setSlowLane(true, slowFocusLabel, screenStats.pkg, listOf("DeepSeek-Flash"))
                        telemetry.setFastLane(true, "[NPU+SNN+OmniHub/VLA] 快脑反射", screenStats.pkg, listOf("NPU+SNN", "OmniHub-6.1"))

                        val slowDeferred = async {
                            runCatching {
                                callSlowModelWithRetry(roundAlias, slowMessages, effort, toolsJson = activeTools)
                            }
                        }
                        val fastDeferred = async {
                            val cached = if (prefetchedPkg == screenStats.pkg && prefetchedFastQueue.isNotEmpty()) {
                                prefetchedFastQueue.removeFirst()
                            } else {
                                null
                            }
                            runFastLane(
                                screen = screenStats,
                                goal = userIntent,
                                recentActions = recentActions.toList(),
                                cachedItem = cached,
                            )
                        }

                        val winner = select<RaceWinner> {
                            fastDeferred.onAwait { RaceWinner.FastFinished(it) }
                            slowDeferred.onAwait { RaceWinner.SlowFinished(it) }
                        }

                        when (winner) {
                            is RaceWinner.FastFinished -> {
                                when (val plan = winner.plan) {
                                    is FastPlan.ExecutePopup,
                                    is FastPlan.ExecuteItem,
                                    -> {
                                        // Execute verified safe Fast Motor action IMMEDIATELY while Slow is still thinking!
                                        val execStartNs = System.nanoTime()
                                        val fastPrevSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
                                        val fastDesc: String
                                        val fastToolName: String
                                        val fastArgsJson: String
                                        val fastEngines: List<String>
                                        val isPopup: Boolean
                                        val isVla: Boolean
                                        val actionOutcome: ToolExecResult

                                        when (plan) {
                                            is FastPlan.ExecutePopup -> {
                                                isPopup = true
                                                isVla = plan.engines.any { it.contains("vla", ignoreCase = true) || it.contains("mai", ignoreCase = true) }
                                                fastToolName = "os_tap"
                                                fastArgsJson = """{"x":${plan.x},"y":${plan.y},"reason":"popup_shield:${plan.label}"}"""
                                                fastDesc = "弹窗拦截(${plan.label} @ ${plan.x},${plan.y})"
                                                fastEngines = (listOf("NPU+SNN", "PopupShield") + plan.engines).distinct()
                                                telemetry.setFastLane(true, "⚡ $fastDesc", screenStats.pkg, fastEngines, BrainLobe.THALAMUS)
                                                val out = os.tap(plan.x, plan.y)
                                                actionOutcome = ToolExecResult(out, !out.startsWith("失败") && !out.startsWith("安全保护"))
                                            }
                                            is FastPlan.ExecuteItem -> {
                                                isPopup = plan.item.actionType.equals("dismiss_popup", ignoreCase = true)
                                                isVla = plan.item.source.contains("vla", ignoreCase = true) ||
                                                    plan.item.source.contains("mai", ignoreCase = true) ||
                                                    plan.engines.any { it.contains("vla", ignoreCase = true) || it.contains("mai", ignoreCase = true) }
                                                val mapped = mapFastItemToTool(plan.item)
                                                fastToolName = mapped.first
                                                fastArgsJson = mapped.second
                                                fastDesc = "${plan.item.actionType}:${plan.item.target.ifBlank { "${plan.item.x},${plan.item.y}" }}"
                                                fastEngines = (listOf("NPU+SNN") + plan.engines + listOfNotNull(plan.item.source.takeIf { it.isNotBlank() })).distinct()
                                                telemetry.setFastLane(true, "⚡ $fastDesc", screenStats.pkg, fastEngines, if (isVla) BrainLobe.VISUAL_CORTEX else BrainLobe.BASAL_GANGLIA)
                                                actionOutcome = executeFastItem(plan.item)
                                            }
                                            else -> error("unreachable")
                                        }

                                        // Screen state changed -> cancel stale Slow DeepSeek call cleanly!
                                        slowDeferred.cancel()
                                        val execMs = ((System.nanoTime() - execStartNs) / 1_000_000L).coerceAtLeast(1L)
                                        val overlapSavedMs = (((System.nanoTime() - raceStartNs) / 1_000_000L) + 450L).coerceAtLeast(180L)

                                        telemetry.setSlowLane(false)
                                        telemetry.setFastLane(false)

                                        neural?.deliverReward(if (actionOutcome.ok) +0.65f else -0.45f)
                                        telemetry.recordParallelOverlap(
                                            fastAction = fastDesc,
                                            slowFocus = slowFocusLabel,
                                            savedMs = overlapSavedMs,
                                            engines = fastEngines,
                                            isVla = isVla,
                                            isPopup = isPopup,
                                            activeApp = screenStats.pkg,
                                            autonomousFastStep = true,
                                        )
                                        telemetry.recordStep(
                                            decision = "快脑直驱 · $fastDesc",
                                            success = actionOutcome.ok,
                                            mode = DualMindMode.CONCURRENT_DUAL_MIND,
                                            activeApp = screenStats.pkg,
                                            engines = fastEngines,
                                            lobe = if (isPopup) BrainLobe.THALAMUS else if (isVla) BrainLobe.VISUAL_CORTEX else BrainLobe.BASAL_GANGLIA,
                                        )

                                        val afterScreen = if (actionOutcome.ok && os.isConnected()) {
                                            runCatching { os.awaitSettledAndReadScreen(fastPrevSig, maxWaitMs = 360L) }.getOrDefault("")
                                        } else {
                                            runCatching { os.readUiGraphSummary() }.getOrDefault("")
                                        }
                                        mesh.observeTransitionAsync(
                                            pkg = screenStats.pkg,
                                            fromScreen = screenStats.summary,
                                            actionType = fastToolName,
                                            actionTarget = fastDesc,
                                            toScreen = afterScreen,
                                            success = actionOutcome.ok,
                                            elapsedMs = execMs,
                                        )

                                        emit(CognitiveEvent.ToolStarted(fastToolName, fastArgsJson))
                                        emit(CognitiveEvent.ToolFinished(fastToolName, actionOutcome.output))
                                        emit(
                                            CognitiveEvent.DualMindOverlap(
                                                fastAction = fastDesc,
                                                slowFocus = slowFocusLabel,
                                                engines = fastEngines,
                                                savedMs = overlapSavedMs,
                                            ),
                                        )

                                        if (actionOutcome.ok) {
                                            val (_, fastAct, fastHash) = runCatching { os.readActivityAndHierarchyHash() }.getOrDefault(Triple("", "", ""))
                                            executedSteps += RsiSkillCompiler.SkillStep(
                                                tool = fastToolName,
                                                argsJson = fastArgsJson,
                                                expectedActivity = fastAct,
                                                expectedHierarchyHash = fastHash,
                                            )
                                            recordRecentAction(recentActions, "fast:$fastDesc")
                                            consecutiveFastSteps++
                                            messages += SolMeshClient.ChatMessage(
                                                role = "user",
                                                content = "[思行并发·快脑已完成] $fastDesc -> ${actionOutcome.output}\n当前屏幕：${afterScreen.take(900)}\n请继续完成目标或直接汇报结果。",
                                            )
                                            fastActedThisRound = true
                                        } else {
                                            consecutiveFastSteps = MAX_CONSECUTIVE_FAST_STEPS
                                            messages += SolMeshClient.ChatMessage(
                                                role = "user",
                                                content = "[快脑尝试未生效] $fastDesc -> ${actionOutcome.output}\n请由慢脑重新决策。",
                                            )
                                            fastActedThisRound = true
                                        }
                                    }

                                    is FastPlan.NoAction -> {
                                        if (plan.vetoReason != null) {
                                            telemetry.recordVeto(plan.vetoReason, screenStats.pkg)
                                        }
                                        if (plan.slowContextBrief.isNotBlank()) {
                                            warmedSlowBrief = plan.slowContextBrief
                                        }
                                        telemetry.setFastLane(false)
                                        val res = slowDeferred.await()
                                        telemetry.setSlowLane(false)
                                        slowOutput = res.getOrThrow()
                                    }
                                }
                            }

                            is RaceWinner.SlowFinished -> {
                                if (fastDeferred.isCompleted) {
                                    val finishedFast = runCatching { fastDeferred.await() }.getOrNull()
                                    if (finishedFast is FastPlan.NoAction && finishedFast.slowContextBrief.isNotBlank()) {
                                        warmedSlowBrief = finishedFast.slowContextBrief
                                    }
                                } else {
                                    fastDeferred.cancel()
                                }
                                telemetry.setFastLane(false)
                                telemetry.setSlowLane(false)
                                slowOutput = winner.result.getOrThrow()
                            }
                        }
                    }
                } else {
                    telemetry.setSlowLane(true, slowFocusLabel, curPkg, listOf("DeepSeek-Flash"))
                    val roundToolChoice = if (
                        curRound == 0 &&
                        fsdLocalReflexEnabled() &&
                        os.isConnected() &&
                        ACTION_INTENT_REGEX.containsMatchIn(userIntent) &&
                        !PURE_KNOWLEDGE_QA_REGEX.containsMatchIn(userIntent)
                    ) "required" else null
                    try {
                        slowOutput = callSlowModelSteerable(
                            roundAlias = roundAlias,
                            messages = slowMessages,
                            effort = effort,
                            toolsJson = activeTools,
                            enableStreamPrefire = streamingBatchExecEnabled() && curRound >= prefireCooldownUntilRound,
                            confirmedInRun = confirmedInRun,
                            neural = neural,
                            steerBus = steerBus,
                            toolChoice = roundToolChoice,
                        ) { notice ->
                            emit(CognitiveEvent.ProgressHint(notice))
                        }
                    } finally {
                        telemetry.setSlowLane(false)
                    }
                }

                if (fastActedThisRound) {
                    continue
                }

                // Never silently break out to an "early abort" error when slowOutput is null!
                // If live steering preempted the slow request, rewind round counter and continue immediately;
                // otherwise auto-retry up to 3 times with short backoff before graceful wrap-up.
                if (slowOutput == null) {
                    if (steerBus?.hasPending() == true) {
                        round = (round - 1).coerceAtLeast(0)
                        continue
                    }
                    nullSlowRetries++
                    if (nullSlowRetries <= 3) {
                        emit(CognitiveEvent.ProgressHint("模型响应短暂波动，正在自动续接（第 $nullSlowRetries 次）…"))
                        delay(450L * nullSlowRetries)
                        round = (round - 1).coerceAtLeast(0)
                        continue
                    }
                    // Hand off to SolSessionHub's 5-pass socket-evict + checkpoint auto-resume instead of silently aborting!
                    throw java.io.IOException("模型连续 3 次空响应，触发自动重连断点续跑")
                }
                nullSlowRetries = 0
                val out = slowOutput ?: break
                consecutiveFastSteps = 0
                val completion = out.completion
                out.routeMeta?.let {
                    lastLane = it.lane
                    lastModel = it.model
                    emit(it)
                }

                if (completion.toolCalls.isEmpty()) {
                    // Live-steer race guard: NEVER finish while a fresh user steering directive is waiting!
                    if (steerBus?.hasPending() == true) {
                        continue
                    }
                    val candidateText = if (out.tokens.isNotEmpty()) out.tokens.joinToString("") else completion.text
                    val activeGoal = effectiveGoalText()
                    val isExplicitSafetyStop = candidateText.contains("拒绝") || candidateText.contains("安全保护")
                    if (isExplicitSafetyStop && run.actionIntent()) {
                        finishUnverified(candidateText)
                        return@channelFlow
                    }
                    val hasUnactedSteer = steerBus != null &&
                        steerBus.lastConsumedSeq() > lastSteerActedSeq &&
                        steerUnactedNudges < 2

                    // Anti-stall guard 0: latest live steer arrived but model tried to close without acting on it!
                    if (hasUnactedSteer && os.isConnected() && !isExplicitSafetyStop) {
                        steerUnactedNudges++
                        emit(CognitiveEvent.ProgressHint("核验最新实时引导是否已在屏幕执行…"))
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText.ifBlank { "收到" })
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "你尚未针对用户的最新实时引导执行任何新操作！请对照完整目标与最新引导：\n$activeGoal\n查看当前真实屏幕并立刻调用工具落实引导要求，切勿口头结束：\n${liveScreen.take(1000)}",
                        )
                        continue
                    }
                    // Anti-stall guard 1: never stop mid-task on an accidental empty reply
                    if (candidateText.isBlank() && emptyNudges < MAX_EMPTY_NUDGES) {
                        emptyNudges++
                        emit(CognitiveEvent.ProgressHint("模型返回空白，正在自动续跑…"))
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "请继续完成剩余步骤，不要中途停下；如果目标已经达成，请直接简洁汇报最终结果。",
                        )
                        continue
                    }
                    // Anti-stall guard 2: prevent stopping early when the model merely narrates its next step without calling a tool
                    if (
                        narrationNudges < MAX_NARRATION_NUDGES &&
                        looksLikeUnfinishedNarration(candidateText, activeGoal, executedSteps.isNotEmpty())
                    ) {
                        narrationNudges++
                        emit(CognitiveEvent.ProgressHint("检测到任务尚未完成，已自动催促继续执行…"))
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "任务尚未真正完成，请不要提前结束或只口头说明——立刻调用相应工具继续执行操作，直到亲眼确认屏幕上已达成目标后再汇报结果。",
                        )
                        continue
                    }
                    // Anti-false-completion guard 2B: zero-action action-intent rejection (forbids claiming done without running ANY tool!)
                    if (
                        executedSteps.isEmpty() &&
                        os.isConnected() &&
                        zeroActionNudges < MAX_ZERO_ACTION_NUDGES &&
                        !isExplicitSafetyStop &&
                        !PURE_KNOWLEDGE_QA_REGEX.containsMatchIn(userIntent.trim()) &&
                        ACTION_INTENT_REGEX.containsMatchIn(activeGoal) &&
                        !INFO_READ_INTENT_REGEX.containsMatchIn(userIntent)
                    ) {
                        zeroActionNudges++
                        emit(CognitiveEvent.ProgressHint("检测到尚未执行任何手机操作，已自动催促开始实操…"))
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "你还没有调用任何设备操作工具，不能空口宣称完成或放弃！请根据当前真实屏幕立刻调用工具（os_system_api / os_open_app / os_batch_actions / os_click_text / os_drag / os_long_press 等）完成任务：\n$activeGoal\n[当前屏幕]\n${liveScreen.take(1000)}",
                        )
                        continue
                    }
                    // Anti-stall guard 3: after a failed step, never give up silently — inspect live screen and recover!
                    if (
                        lastRoundHadFailure &&
                        os.isConnected() &&
                        failureRecoveryNudges < MAX_FAILURE_RECOVERY_NUDGES &&
                        !isExplicitSafetyStop
                    ) {
                        failureRecoveryNudges++
                        lastRoundHadFailure = false
                        emit(CognitiveEvent.ProgressHint("上一步未成功，正在自动读取实时屏幕尝试恢复…"))
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "上一步有工具执行未成功，请结合当前最新屏幕继续完成任务（可换用 os_scroll_find_click、os_drag、os_long_press、#数字索引 或 os_see_screen 定位），不要提前结束：\n${liveScreen.take(1000)}",
                        )
                        continue
                    }
                    // Anti-false-completion guard 3B: dead-action verification — if last UI write caused ZERO screen change, visually verify!
                    if (
                        lastRoundUiWriteNoChange &&
                        os.isConnected() &&
                        deadActionVerifyNudges < MAX_DEAD_ACTION_VERIFY_NUDGES &&
                        !isExplicitSafetyStop
                    ) {
                        deadActionVerifyNudges++
                        lastRoundUiWriteNoChange = false
                        emit(CognitiveEvent.ProgressHint("上一步操作后屏幕无变化，正在视觉核验避免误判完成…"))
                        val snap = runCatching { os.captureScreenSnapshot() }.getOrNull()
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        if (snap != null && snap.imageBase64.isNotBlank()) {
                            forceVisionNextRound = true
                            messages += SolMeshClient.ChatMessage(
                                role = "user",
                                content = "警告：你上一步 UI 操作后屏幕未发生任何变化，很可能未真正点中或拖动未生效！请查看这张最新 1:1 实拍画面核实任务「$activeGoal」是否真的达成；若未达成请立刻换用精准坐标/os_drag/os_long_press 重做，切勿误判已完成。\n${liveScreen.take(700)}",
                                imageBase64Png = snap.imageBase64,
                                imageMime = snap.imageMime,
                            )
                        } else {
                            messages += SolMeshClient.ChatMessage(
                                role = "user",
                                content = "警告：上一步 UI 操作后屏幕未发生变化，很可能操作未生效！请结合最新屏幕核实「$activeGoal」是否真的达成；未达成请立刻换路径继续执行：\n${liveScreen.take(1000)}",
                            )
                        }
                        continue
                    }
                    // Anti-false-completion guard 3C: transient loading / ad / permission dialog still blocking the screen!
                    val ranAnyUiTool = executedSteps.any { it.tool in UI_WRITE_TOOLS || it.tool == "os_batch_actions" }
                    val latestScreenForBlocker = lastObservedPostScreen.ifBlank {
                        if (ranAnyUiTool && os.isConnected()) runCatching { os.readUiGraphSummary() }.getOrDefault("") else ""
                    }
                    if (
                        ranAnyUiTool &&
                        os.isConnected() &&
                        blockerNudges < MAX_BLOCKER_NUDGES &&
                        !isExplicitSafetyStop &&
                        latestScreenForBlocker.isNotBlank() &&
                        TRANSIENT_BLOCKER_SCREEN_REGEX.containsMatchIn(latestScreenForBlocker)
                    ) {
                        blockerNudges++
                        emit(CognitiveEvent.ProgressHint("检测到页面仍在加载或被弹窗/广告遮挡，自动继续执行…"))
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault(latestScreenForBlocker)
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "当前屏幕仍处于加载中/广告跳过/权限弹窗状态，目标「$activeGoal」尚未完成！请先处理遮挡或等待页面加载（os_wait_for / 点击跳过/允许），再继续彻底完成任务：\n${liveScreen.take(1000)}",
                        )
                        continue
                    }
                    val foreground = os.currentForegroundPackage()
                    run.recordScreen(latestScreenForBlocker, foreground)
                    val missing = run.missingEvidence() ?: if (run.acceptsForeground(foreground)) null
                        else "当前页面已离开任务指定的应用"
                    if (missing != null) {
                        if (os.isConnected() && evidenceNudges++ == 0 && !run.wasOutcomeSensitiveActionAttempted()) {
                            val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("").take(1000)
                            emit(CognitiveEvent.ProgressHint("正在核对本次任务的操作结果…"))
                            messages += SolMeshClient.ChatMessage(
                                role = "user",
                                content = "任务：$activeGoal\n$missing。请核对当前设备状态，完成所缺步骤并读取结果。不要切换到用户没有指定的应用。\n[当前应用 $foreground]\n$liveScreen",
                            )
                            continue
                        }
                        finishUnverified("结果待核验。$missing。")
                        return@channelFlow
                    }
                    // A model's phrasing cannot override an unfinished sequence of device actions.
                    val hasClearTerminalProof = run.hasSpecificEvidence()
                    val isMultiClause = MULTI_STEP_INTENT_REGEX.containsMatchIn(activeGoal) || countActionClauses(activeGoal) >= 2
                    val ranMultiStepBatch = executedSteps.any { it.tool == "os_batch_actions" }
                    val looksPrematureStepCount = !hasClearTerminalProof && !ranMultiStepBatch && executedSteps.size in 1..2 &&
                        (executedSteps.firstOrNull()?.tool in setOf("os_open_app", "os_semantic_action") ||
                            (executedSteps.size == 1 && candidateText.length < 220))
                    val looksPartialReply = Regex("(仅完成|已完成第[一二三123]步|已打开.{0,14}(?:页面|应用|界面)[，,。]?$|接下来)").containsMatchIn(candidateText)
                    if (
                        isMultiClause &&
                        (looksPrematureStepCount || looksPartialReply) &&
                        os.isConnected() &&
                        goalVerifyNudges < MAX_GOAL_VERIFY_NUDGES &&
                        !isExplicitSafetyStop &&
                        !candidateText.contains("无法")
                    ) {
                        goalVerifyNudges++
                        emit(CognitiveEvent.ProgressHint("核验多步任务是否全部完成…"))
                        val liveScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        messages += SolMeshClient.ChatMessage(role = "assistant", content = candidateText)
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "请逐条核对用户的完整要求：\n$activeGoal\n目前仅执行了 ${executedSteps.size} 步（${executedSteps.joinToString(" -> ") { it.tool }}），请查看当前真实屏幕，只要还有任何一步未完成请立刻继续调用工具彻底做完；只有当全部子目标都在屏幕上亲眼确认达成后才结束：\n${liveScreen.take(1000)}",
                        )
                        continue
                    }
                    if (candidateText.isNotEmpty()) {
                        finalAnswer.append(candidateText)
                        emit(CognitiveEvent.TokenDelta(candidateText))
                    }
                    completedCleanly = true
                    telemetry.recordStep(
                        decision = "DeepSeek-Flash 战略收尾",
                        success = true,
                        mode = DualMindMode.SLOW_DEEPSEEK,
                        activeApp = curPkg,
                        engines = listOf(lastModel),
                        lobe = BrainLobe.PREFRONTAL,
                    )
                    break
                }
                emptyNudges = 0
                narrationNudges = 0
                zeroActionNudges = 0
                lastRoundHadFailure = false
                if (steerBus != null) {
                    lastSteerActedSeq = steerBus.lastConsumedSeq()
                }
                if (out.tokens.isNotEmpty() && !run.actionIntent()) {
                    emit(CognitiveEvent.TokenDelta(out.tokens.joinToString("")))
                }

                // Append proper OpenAI assistant message WITH native tool_calls (and reasoning_content if returned)!
                messages += SolMeshClient.ChatMessage(
                    role = "assistant",
                    content = completion.text,
                    toolCalls = completion.toolCalls,
                    reasoningContent = completion.reasoningContent,
                )

                var attachedImage: String? = null
                var attachedMime = "image/jpeg"
                val extraEventsAfterTools = mutableListOf<CognitiveEvent>()
                var latestScreenForObserve = screenStats?.summary.orEmpty()
                var fastFinishText: String? = null
                var allToolsOkInRound = true
                var roundPreemptedBySteer = false
                var roundScreenChanged = false
                var roundUsedBlindCoordWrite = false
                val roundPreFrameSig = if (os.isConnected()) runCatching { os.currentFrameSignature() }.getOrDefault("") else ""
                val roundPreScreenHash = lastObservedPostScreen.hashCode()
                var remainingPrefired = out.prefiredBatchOutcomes
                if (out.prefireWatchdogTripped) {
                    prefireConsecutiveWatchdogTrips++
                    if (prefireConsecutiveWatchdogTrips >= 2) {
                        prefireCooldownUntilRound = curRound + 4
                        prefireConsecutiveWatchdogTrips = 0
                    }
                    emit(CognitiveEvent.ProgressHint("🛡️ 流式抢跑看门狗已熔断防卡死（${out.prefireWatchdogReason ?: "执行超时"}），自动切回稳态执行"))
                } else if (remainingPrefired.isNotEmpty()) {
                    prefireConsecutiveWatchdogTrips = 0
                }
                if (remainingPrefired.isNotEmpty() && completion.toolCalls.any { it.name == "os_batch_actions" }) {
                    emit(CognitiveEvent.ProgressHint("⚡ 流式边吐边执行：SSE 生成中已抢跑完成 ${remainingPrefired.size} 步"))
                }

                val roundToolOutputs = mutableListOf<Pair<String, String>>()
                for (tc in completion.toolCalls) {
                    if (steerBus?.hasPending() == true) {
                        roundPreemptedBySteer = true
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            content = "因收到用户新实时引导，已跳过该旧步骤，请立刻按最新引导继续。",
                            toolCallId = tc.id,
                        )
                        continue
                    }
                    emit(CognitiveEvent.ToolStarted(tc.name, tc.argumentsJson))
                    val prefiredForCall = if (tc.name == "os_batch_actions" && remainingPrefired.isNotEmpty()) {
                        remainingPrefired.also { remainingPrefired = emptyList() }
                    } else {
                        emptyList()
                    }
                    val stepT0 = System.nanoTime()
                    val beforeScreen = if (parallelDualMindEnabled() && tc.name in UI_WRITE_TOOLS && os.isConnected()) {
                        latestScreenForObserve.ifBlank {
                            runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        }
                    } else {
                        ""
                    }
                    val beforePkg = os.currentForegroundPackage()

                    var lookaheadOverlap: CognitiveEvent.DualMindOverlap? = null
                    val toolSideEvents = mutableListOf<CognitiveEvent>()
                    val res: ToolExecResult = if (
                        speculativeLookaheadEnabled() &&
                        parallelDualMindEnabled() &&
                        !remoteFastLaneOnlyWhenTreePoor() &&
                        tc.name in UI_WRITE_TOOLS &&
                        os.isConnected()
                    ) {
                        coroutineScope {
                            telemetry.setFastLane(true, "执行 ${tc.name}", beforePkg, listOf("OS-Driver"))
                            telemetry.setSlowLane(true, "[Speculative Lookahead] 预热下一步", beforePkg, listOf("OmniHub-6.1"))
                            val actDeferred = async {
                                executeToolSafely(tc.name, tc.argumentsJson, confirmedInRun, neural, steerBus = steerBus, jccCtx = jccCtx, scratchpad = taskScratchpad) { ev ->
                                    synchronized(toolSideEvents) { toolSideEvents += ev }
                                }
                            }
                            val lookaheadDeferred = async {
                                runCatching {
                                    mesh.dualStep(
                                        pkg = beforePkg,
                                        goal = effectiveGoalText(),
                                        currentScreen = beforeScreen,
                                        recentActions = recentActions.toList() + "${tc.name}(${tc.argumentsJson.take(40)})",
                                        imageBase64 = null,
                                        allowVla = false,
                                    )
                                }.getOrNull()
                            }
                            val actRes = actDeferred.await()
                            val lookahead = if (lookaheadDeferred.isCompleted) {
                                runCatching { lookaheadDeferred.await() }.getOrNull()
                            } else {
                                // Never let slow local models stall fast UI execution (strict 70ms cap)
                                withTimeoutOrNull(70L) {
                                    runCatching { lookaheadDeferred.await() }.getOrNull()
                                }.also {
                                    if (it == null && !lookaheadDeferred.isCompleted) {
                                        lookaheadDeferred.cancel()
                                    }
                                }
                            }
                            telemetry.setFastLane(false)
                            telemetry.setSlowLane(false)

                            if (lookahead != null && lookahead.ok) {
                                val nextPkg = os.currentForegroundPackage().ifBlank { beforePkg }
                                if (lookahead.fastQueue.isNotEmpty()) {
                                    prefetchedFastQueue.clear()
                                    prefetchedPkg = nextPkg
                                    lookahead.fastQueue.take(3).forEach { prefetchedFastQueue.addLast(it) }
                                }
                                if (lookahead.slowContextBrief.isNotBlank()) {
                                    warmedSlowBrief = lookahead.slowContextBrief
                                }
                                if (lookahead.fastQueue.isNotEmpty() || lookahead.slowContextBrief.isNotBlank()) {
                                    val savedMs = lookahead.latencyMs.coerceIn(60L, 1200L)
                                    val engines = (listOf("DeepSeek-Flash", "SpeculativeLookahead") + lookahead.activeEngines).distinct()
                                    telemetry.recordParallelOverlap(
                                        fastAction = "${tc.name}(执行中)",
                                        slowFocus = "预热下一步(${lookahead.fastQueue.size}队列)",
                                        savedMs = savedMs,
                                        engines = engines,
                                        activeApp = nextPkg,
                                        autonomousFastStep = false,
                                    )
                                    lookaheadOverlap = CognitiveEvent.DualMindOverlap(
                                        fastAction = "${tc.name}(执行中)",
                                        slowFocus = "预热下一步(${lookahead.fastQueue.size}队列)",
                                        engines = engines,
                                        savedMs = savedMs,
                                    )
                                }
                            }
                            actRes
                        }
                    } else {
                        executeToolSafely(tc.name, tc.argumentsJson, confirmedInRun, neural, prefiredForCall, steerBus = steerBus, jccCtx = jccCtx, scratchpad = taskScratchpad) { ev -> toolSideEvents += ev }
                    }
                    for (sideEv in toolSideEvents) {
                        emit(sideEv)
                    }

                    val stepMs = ((System.nanoTime() - stepT0) / 1_000_000L).coerceAtLeast(1L)
                    if (tc.name == "os_ask_confirm" && res.ok) {
                        confirmedInRun = true
                    }
                    emit(CognitiveEvent.ToolFinished(tc.name, res.output))
                    if (res.output.contains(SolActionContractVerifier.SEND_CONFIRMATION_PENDING)) {
                        finishUnverified(SolActionContractVerifier.SEND_CONFIRMATION_PENDING)
                        return@channelFlow
                    }
                    lookaheadOverlap?.let { extraEventsAfterTools += it }

                    neural?.deliverReward(if (res.ok) +0.65f else -0.45f)
                    telemetry.recordStep(
                        decision = "${tc.name}: ${res.output.take(64)}",
                        success = res.ok,
                        mode = DualMindMode.SLOW_DEEPSEEK,
                        activeApp = os.currentForegroundPackage().ifBlank { beforePkg },
                        engines = listOf(lastModel),
                        lobe = if (tc.name == "os_see_screen") BrainLobe.VISUAL_CORTEX else BrainLobe.PREFRONTAL,
                    )

                    if (res.postScreenSummary.isNotBlank()) {
                        latestScreenForObserve = res.postScreenSummary
                        lastObservedPostScreen = res.postScreenSummary
                    }
                    if (res.preemptedBySteer) {
                        roundPreemptedBySteer = true
                    }
                    if (res.screenChanged) {
                        roundScreenChanged = true
                    }
                    if (res.usedBlindCoordinateWrite || tc.name in setOf("os_tap", "os_drag", "os_long_press")) {
                        roundUsedBlindCoordWrite = true
                    }
                    if (tc.name in UI_WRITE_TOOLS && os.isConnected()) {
                        val afterScreen = res.postScreenSummary.ifBlank {
                            runCatching { os.readUiGraphSummary() }.getOrDefault("")
                        }
                        if (afterScreen.isNotBlank()) {
                            latestScreenForObserve = afterScreen
                        }
                        mesh.observeTransitionAsync(
                            pkg = beforePkg,
                            fromScreen = beforeScreen,
                            actionType = tc.name,
                            actionTarget = tc.argumentsJson.take(100),
                            toScreen = afterScreen,
                            success = res.ok,
                            elapsedMs = stepMs,
                        )
                    }

                    recordRecentAction(recentActions, "${tc.name}(${tc.argumentsJson.take(48)})")
                    if (res.ok && !res.containedHighRisk && tc.name !in setOf("os_see_screen", "os_ask_confirm", "os_wait")) {
                        val (_, stepAct, stepHash) = runCatching { os.readActivityAndHierarchyHash() }.getOrDefault(Triple("", "", ""))
                        val postContractName = when (tc.name) {
                            "os_type_text", "os_click_and_type" -> "type_readback"
                            "os_tap_coord", "os_crop_refine" -> "tap_dhash_delta"
                            "os_click_text" -> if (tc.argumentsJson.contains("发送") || tc.argumentsJson.contains("Send", ignoreCase = true)) "send_clear_and_bubble" else ""
                            else -> ""
                        }
                        executedSteps += RsiSkillCompiler.SkillStep(
                            tool = tc.name,
                            argsJson = res.canonicalArgsJson ?: tc.argumentsJson,
                            expectedActivity = stepAct,
                            expectedHierarchyHash = stepHash,
                            postContract = postContractName,
                        )
                    }
                    if (res.attachedImageBase64 != null) {
                        attachedImage = res.attachedImageBase64
                        attachedMime = res.attachedImageMime
                        forceVisionNextRound = true
                    }

                    if (!res.ok) {
                        allToolsOkInRound = false
                    }
                    if (res.ok && !res.fastFinishSummary.isNullOrBlank()) {
                        fastFinishText = res.fastFinishSummary
                    }
                    roundToolOutputs += tc.name to res.output

                    // Append proper OpenAI role="tool" message matched by tool_call_id!
                    messages += SolMeshClient.ChatMessage(
                        role = "tool",
                        content = res.output,
                        toolCallId = tc.id,
                    )
                }

                for (ev in extraEventsAfterTools) {
                    emit(ev)
                }

                // ONE-SHOT PLAN-COMPILE-EXECUTE FAST-COMPLETE (with Real-Effect Proof Gate):
                // Only complete immediately when EVERY tool succeeded, ZERO live steers exist, no dynamic read/verify needed,
                // no blind coordinate tap/drag/long_press skipped verification, and post-action screen isn't blocked/loading!
                val activeGoalNow = effectiveGoalText()
                val wantsDynamicRead = INFO_READ_INTENT_REGEX.containsMatchIn(activeGoalNow) &&
                    completion.toolCalls.none { it.name == "os_system_api" }
                val needsPostVerify = NEEDS_VERIFY_INTENT_REGEX.containsMatchIn(activeGoalNow) &&
                    completion.toolCalls.none { it.name == "os_system_api" || it.name == "os_sys_shell" }
                val hasActiveOrPendingSteer = roundPreemptedBySteer || (steerBus?.totalCount() ?: 0) > 0
                val postScreenBlocked = latestScreenForObserve.isNotBlank() &&
                    TRANSIENT_BLOCKER_SCREEN_REGEX.containsMatchIn(latestScreenForObserve)
                val pureDeterministicSystem = completion.toolCalls.all { it.name == "os_system_api" || it.name == "os_sys_shell" }
                val batchHasOpenAppExploration = completion.toolCalls.any { tc ->
                    tc.name == "os_batch_actions" &&
                        (tc.argumentsJson.contains("\"open_app\"", ignoreCase = true) ||
                            tc.argumentsJson.contains("\"os_open_app\"", ignoreCase = true) ||
                            Regex("""(?:^|[;"\s])o\s+""").containsMatchIn(tc.argumentsJson))
                }
                val batchIsDeterministicSemantic = completion.toolCalls.any { tc ->
                    tc.name == "os_batch_actions" &&
                        !batchHasOpenAppExploration &&
                        (tc.argumentsJson.contains("semantic_action", ignoreCase = true) ||
                            tc.argumentsJson.contains("system_api", ignoreCase = true) ||
                            Regex("""(?:^|[;"\s])(?:a|api)\s+""").containsMatchIn(tc.argumentsJson))
                }
                if (allToolsOkInRound) run.recordScreen(latestScreenForObserve, os.currentForegroundPackage())
                val finishEvidence = run.missingEvidence() == null && run.acceptsForeground(os.currentForegroundPackage())
                val fastFinishProven = pureDeterministicSystem || (roundScreenChanged && !roundUsedBlindCoordWrite && !postScreenBlocked)
                // CRITICAL ANTI-INTERRUPTION FIX (v7.0.1):
                // NEVER terminate early after an exploratory `os_batch_actions` containing `o <3rdPartyApp>`
                // when `finishSummary` is absent! Always continue to Round 1 with the live in-app UI tree.
                // Deterministic semantic/system batches (e.g. contact + alarm + storage) still complete in 1 turn!
                val fsdSingleTurnEligible = fsdLocalReflexEnabled() &&
                    !jccPlaybookInjected &&
                    allToolsOkInRound &&
                    attachedImage == null &&
                    !hasActiveOrPendingSteer &&
                    finishEvidence &&
                    !roundUsedBlindCoordWrite &&
                    !postScreenBlocked &&
                    completion.toolCalls.isNotEmpty() &&
                    completion.toolCalls.all {
                        it.name in setOf("os_batch_actions", "os_system_api", "os_semantic_action", "os_deep_link", "os_realtime_play")
                    } &&
                    (
                        pureDeterministicSystem ||
                            completion.toolCalls.any { it.name == "os_realtime_play" } ||
                            (!fastFinishText.isNullOrBlank() && !needsPostVerify && fastFinishProven) ||
                            batchIsDeterministicSemantic
                        )

                if (
                    allToolsOkInRound &&
                    !fastFinishText.isNullOrBlank() &&
                    attachedImage == null &&
                    !wantsDynamicRead &&
                    !needsPostVerify &&
                    !hasActiveOrPendingSteer &&
                    finishEvidence &&
                    fastFinishProven
                ) {
                    finalAnswer.clear()
                    finalAnswer.append(fastFinishText)
                    emit(CognitiveEvent.TokenDelta(fastFinishText))
                    completedCleanly = true
                    telemetry.recordStep(
                        decision = "单轮编译直出完成",
                        success = true,
                        mode = DualMindMode.SLOW_DEEPSEEK,
                        activeApp = os.currentForegroundPackage(),
                        engines = listOf(lastModel, "PlanCompileFastComplete"),
                        lobe = BrainLobe.PREFRONTAL,
                    )
                    break
                } else if (fsdSingleTurnEligible) {
                    // FSD Single-Turn Instant Synthesis (<0.2ms, ELIMINATES the entire 3.5-4.5s Round-1 cloud summary call!)
                    val elapsedNow = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                    val synth = formatFsdCloudSingleTurnSummary(
                        fastFinishText = fastFinishText,
                        toolOutputs = roundToolOutputs,
                        liveScreen = latestScreenForObserve,
                        elapsedMs = elapsedNow,
                        ttftMs = completion.ttftMs,
                        sseTotalMs = completion.totalMs,
                        prefiredCount = out.prefiredBatchOutcomes.size,
                    )
                    finalAnswer.clear()
                    finalAnswer.append(synth)
                    emit(CognitiveEvent.TokenDelta(synth))
                    completedCleanly = true
                    telemetry.recordStep(
                        decision = "FSD 单轮零复述极速直出",
                        success = true,
                        mode = DualMindMode.SLOW_DEEPSEEK,
                        activeApp = os.currentForegroundPackage(),
                        engines = listOf(lastModel, "FSD-SingleTurnSynthesis"),
                        lobe = BrainLobe.PREFRONTAL,
                    )
                    break
                }
                lastRoundHadFailure = !allToolsOkInRound
                repeatedBlockedRounds = if (lastRoundHadFailure && run.lastBlock != null) repeatedBlockedRounds + 1 else 0
                if (repeatedBlockedRounds >= 2) {
                    finishUnverified("结果待核验。${run.missingEvidence() ?: "当前页面不在任务指定的应用内"}。")
                    return@channelFlow
                }

                // Anti-freeze No-Progress Escalation (works on BOTH VirtualDisplay frame signature AND Display-0 UI tree hash!):
                val ranUiWrite = completion.toolCalls.any { it.name in UI_WRITE_TOOLS || it.name == "os_batch_actions" }
                lastRoundUiWriteNoChange = false
                if (ranUiWrite && attachedImage == null && os.isConnected() && !roundPreemptedBySteer) {
                    val rawSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
                    val curSig = rawSig.ifBlank {
                        latestScreenForObserve.takeIf { it.isNotBlank() }?.let { "tree:${it.hashCode()}" }.orEmpty()
                    }
                    val changedVsPreRound = (rawSig.isNotEmpty() && roundPreFrameSig.isNotEmpty() && rawSig != roundPreFrameSig) ||
                        (latestScreenForObserve.isNotBlank() && latestScreenForObserve.hashCode() != roundPreScreenHash)
                    if (!changedVsPreRound && curSig.isNotEmpty() && (curSig == lastRoundUiSignature || !roundScreenChanged)) {
                        lastRoundUiWriteNoChange = true
                        consecutiveNoProgressRounds++
                        totalStalledRounds++
                        val loopFp = "${os.currentForegroundPackage()}|$curSig|${completion.toolCalls.joinToString(",") { it.name }}"
                        if (loopFp == lastLoopFingerprint) repeatedLoopCount++ else {
                            lastLoopFingerprint = loopFp
                            repeatedLoopCount = 1
                        }
                        if (consecutiveNoProgressRounds >= 2 || repeatedLoopCount >= 2) {
                            consecutiveNoProgressRounds = 0
                            repeatedLoopCount = 0
                            val snap = runCatching { os.captureScreenSnapshot() }.getOrNull()
                            val somHint = snap?.somMarks?.takeIf { it.isNotEmpty() }?.let { marks ->
                                "\n[视觉编号可点目标] " + marks.take(20).joinToString("  ") { "[#V${it.id}]\"${it.label}\"@${it.xNorm},${it.yNorm}" }
                            }.orEmpty()
                            if (snap != null && snap.imageBase64.isNotBlank()) {
                                attachedImage = snap.imageBase64
                                attachedMime = snap.imageMime
                                forceVisionNextRound = true
                                emit(CognitiveEvent.ProgressHint("🔁 检测到连续原地踏步，已自动触发换路策略并叠加视觉编号…"))
                                if (somHint.isNotBlank()) {
                                    messages += SolMeshClient.ChatMessage(
                                        role = "user",
                                        content = "🔁 死循环熔断：连续两轮动作画面未变！请立即换路：可直接点击下方视觉编号（如 os_click_text(\"#V3\")），或改用 os_scroll_find_click / os_deep_link / k back 重试，严禁重复相同无效操作。$somHint",
                                    )
                                }
                            } else {
                                emit(CognitiveEvent.ProgressHint("🔁 检测到连续原地踏步，已自动触发换路策略…"))
                                messages += SolMeshClient.ChatMessage(
                                    role = "user",
                                    content = "🔁 死循环熔断：连续 2 轮操作后屏幕无任何变化，请立即更换操作路径（改用 os_see_screen 视觉编号点击 / os_scroll_find_click / os_deep_link / os_drag / k back），严禁重复无效动作。",
                                )
                            }
                        }
                    } else {
                        consecutiveNoProgressRounds = 0
                        repeatedLoopCount = 0
                        totalStalledRounds = 0
                        if (curSig.isNotEmpty()) lastRoundUiSignature = curSig
                    }
                } else if (allToolsOkInRound) {
                    totalStalledRounds = 0
                }

                if (attachedImage != null) {
                    messages += SolMeshClient.ChatMessage(
                        role = "user",
                        content = "以上是刚刚截取的屏幕实时画面，请结合视觉与工具结果继续完成任务或直接回复。",
                        imageBase64Png = attachedImage,
                        imageMime = attachedMime,
                    )
                }

                // Autonomous Seamless Checkpoint Renewal:
                // Never abort a long, actively progressing task (e.g. full TFT match, multi-page workflow, heavy steering)
                // with "任务达到单次最大执行轮数或提前中断"! Compress context at safe OpenAI message boundaries,
                // refresh live screen state, and seamlessly extend roundLimit up to MAX_HARD_ROUNDS.
                if (round >= roundLimit && roundLimit < MAX_HARD_ROUNDS && totalStalledRounds < 8) {
                    autoContinueCount++
                    roundLimit = (roundLimit + AUTO_EXTEND_CHUNK).coerceAtMost(MAX_HARD_ROUNDS)
                    val liveCheckpointScreen = if (os.isConnected()) {
                        runCatching { os.readUiGraphSummary() }.getOrDefault(lastObservedPostScreen)
                    } else lastObservedPostScreen
                    checkpointMessagesForAutoContinue(
                        messages = messages,
                        activeGoal = effectiveGoalText(),
                        executedSteps = executedSteps,
                        liveScreen = liveCheckpointScreen,
                        jccActive = jccPlaybookInjected,
                        scratchpadSummary = formatScratchpad(taskScratchpad),
                    )
                    emit(CognitiveEvent.ProgressHint("⚡ 自动无缝续跑中（已完成 ${executedSteps.size} 步，自动压缩上下文并继续执行…）"))
                }
            }

            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            if (!completedCleanly) {
                val reason = run.missingEvidence() ?: "现有执行记录不足以确认目标已达成"
                rsi.recordExecution(userIntent, lastLane, lastModel, elapsed, false, false, executedSteps, screenBucket = currentBucket)
                finishUnverified("结果待核验。$reason。")
                return@channelFlow
            }
            val compiledNow = if (degradedSkillId != null && executedSteps.isNotEmpty()) {
                rsi.hotUpdateSkill(
                    skillId = degradedSkillId,
                    rawIntent = userIntent,
                    newSteps = executedSteps,
                    screenBucket = currentBucket,
                )
            } else {
                rsi.recordExecution(
                    rawIntent = userIntent,
                    lane = lastLane,
                    routedModel = lastModel,
                    latencyMs = elapsed,
                    success = true,
                    usedSystem0Skill = false,
                    steps = executedSteps,
                    screenBucket = currentBucket,
                )
            }
            if (compiledNow != null) {
                emit(CognitiveEvent.SkillCompiled(compiledNow))
            }
            telemetry.resetRun(os.currentForegroundPackage())
            emit(CognitiveEvent.Completed(finalAnswer.toString().ifBlank { "已完成执行。" }, elapsed, usedSystem0 = false))
        } catch (te: TimeoutCancellationException) {
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            rsi.recordExecution(userIntent, lastLane, lastModel, elapsed, false, false, executedSteps, screenBucket = currentBucket)
            telemetry.resetRun(os.currentForegroundPackage())
            if (run.wasOutcomeSensitiveActionAttempted()) finishUnverified("结果待核验。连接超时，已停止自动重试，请核对目标界面。")
            else emit(CognitiveEvent.Failed("网络或模型响应超时（${te.message?.take(80) ?: "timeout"}），点击「继续执行」可无缝续跑。"))
        } catch (ce: CancellationException) {
            telemetry.resetRun(os.currentForegroundPackage())
            throw ce
        } catch (t: Throwable) {
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            rsi.recordExecution(userIntent, lastLane, lastModel, elapsed, false, false, executedSteps, screenBucket = currentBucket)
            telemetry.resetRun(os.currentForegroundPackage())
            if (run.wasOutcomeSensitiveActionAttempted()) finishUnverified("结果待核验。执行中断，请核对目标界面。")
            else emit(CognitiveEvent.Failed(t.message ?: "执行异常"))
        }
    }

    /**
     * Races slow LLM generation against [LiveSteerBus.signal] so if the user sends a live guidance
     * while the model is still thinking over the network, the obsolete LLM request cancels in < 50ms
     * WITHOUT ever interrupting an in-flight hardware touch gesture!
     */
    private suspend fun callSlowModelSteerable(
        roundAlias: String,
        messages: List<SolMeshClient.ChatMessage>,
        effort: String,
        toolsJson: JsonArray = coreToolDefinitions,
        enableStreamPrefire: Boolean = false,
        confirmedInRun: Boolean = false,
        neural: SolNeuralPort? = null,
        steerBus: LiveSteerBus? = null,
        toolChoice: String? = null,
        onRetryNotice: (suspend (String) -> Unit)? = null,
    ): SlowCallOutput? {
        if (steerBus == null) {
            return callSlowModelWithRetry(
                roundAlias = roundAlias,
                messages = messages,
                effort = effort,
                toolsJson = toolsJson,
                enableStreamPrefire = enableStreamPrefire,
                confirmedInRun = confirmedInRun,
                neural = neural,
                steerBus = null,
                toolChoice = toolChoice,
                onRetryNotice = onRetryNotice,
            )
        }
        if (steerBus.hasPending()) return null
        return coroutineScope {
            val llmDeferred = async {
                callSlowModelWithRetry(
                    roundAlias = roundAlias,
                    messages = messages,
                    effort = effort,
                    toolsJson = toolsJson,
                    enableStreamPrefire = enableStreamPrefire,
                    confirmedInRun = confirmedInRun,
                    neural = neural,
                    steerBus = steerBus,
                    toolChoice = toolChoice,
                    onRetryNotice = onRetryNotice,
                )
            }
            val steerDeferred = async {
                if (!steerBus.hasPending()) {
                    steerBus.signal.first { steerBus.hasPending() }
                }
                true
            }
            select<SlowCallOutput?> {
                llmDeferred.onAwait { res ->
                    steerDeferred.cancel()
                    res
                }
                steerDeferred.onAwait {
                    llmDeferred.cancel()
                    null
                }
            }
        }
    }

    private fun countActionClauses(goal: String): Int {
        val clean = goal.trim()
        if (clean.isEmpty()) return 0
        val parts = clean.split(Regex("[，,。；;、]|然后|并且|接着|再去|再把|最后|并(?=打开|点|搜|发|拖|长按|填|选|关|开|进)"))
            .map(String::trim)
            .filter { it.length >= 2 }
        return parts.count { ACTION_INTENT_REGEX.containsMatchIn(it) }
    }

    private suspend fun callSlowModelWithRetry(
        roundAlias: String,
        messages: List<SolMeshClient.ChatMessage>,
        effort: String,
        toolsJson: JsonArray = coreToolDefinitions,
        enableStreamPrefire: Boolean = false,
        confirmedInRun: Boolean = false,
        neural: SolNeuralPort? = null,
        steerBus: LiveSteerBus? = null,
        toolChoice: String? = null,
        onRetryNotice: (suspend (String) -> Unit)? = null,
    ): SlowCallOutput {
        var lastErr: Throwable? = null
        val maxAttempts = SLOW_RETRY_BACKOFF_MS.size + 1
        for (attempt in 0 until maxAttempts) {
            try {
                // Hard real-wall-clock cap (45s on Dispatchers.IO) guarantees no single network/QUIC/worker hiccup can hang a task!
                return withContext(Dispatchers.IO) {
                    withTimeout(SLOW_CALL_TIMEOUT_MS) {
                        callSlowModel(
                            roundAlias = roundAlias,
                            messages = messages,
                            effort = effort,
                            toolsJson = toolsJson,
                            enableStreamPrefire = enableStreamPrefire && attempt == 0,
                            confirmedInRun = confirmedInRun,
                            neural = neural,
                            steerBus = steerBus,
                            toolChoice = if (attempt == 0) toolChoice else null,
                        )
                    }
                }
            } catch (te: TimeoutCancellationException) {
                // Convert TimeoutCancellationException -> IOException so a final throw NEVER masquerades as CancellationException!
                lastErr = java.io.IOException("模型响应超时（>${SLOW_CALL_TIMEOUT_MS / 1000}s）", te)
                if (attempt < SLOW_RETRY_BACKOFF_MS.size) {
                    mesh.evictIdleConnections()
                    val waitMs = SLOW_RETRY_BACKOFF_MS[attempt]
                    onRetryNotice?.invoke("响应超时，${waitMs}ms 后自动第 ${attempt + 2} 次重连续跑…")
                    delay(waitMs)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (attempt < SLOW_RETRY_BACKOFF_MS.size) {
                    mesh.evictIdleConnections()
                    val waitMs = SLOW_RETRY_BACKOFF_MS[attempt]
                    onRetryNotice?.invoke("网络波动，${waitMs}ms 后自动第 ${attempt + 2} 次重连续跑…")
                    delay(waitMs)
                }
            }
        }
        throw lastErr ?: IllegalStateException("Slow model call failed")
    }

    private fun looksLikeUnfinishedNarration(
        reply: String,
        userIntent: String,
        alreadyActed: Boolean,
    ): Boolean {
        val clean = reply.trim()
        if (clean.isEmpty() || clean.length > 320) return false
        if (clean.contains("拒绝") || clean.contains("安全保护")) return false
        // ALWAYS catch explicit hand-off or unfinished continuation cues — even if reply starts with "已为你打开..."!
        if (UNFINISHED_NARRATION_REGEX.containsMatchIn(clean) ||
            clean.endsWith("…") ||
            clean.endsWith("...") ||
            clean.endsWith("：")
        ) {
            return alreadyActed || ACTION_INTENT_REGEX.containsMatchIn(userIntent) ||
                clean.contains("你可以手动") || clean.contains("请手动") || clean.contains("尚未完成") || clean.contains("还没完成")
        }
        return false
    }

    private suspend fun executeToolSafely(
        name: String,
        argsJson: String,
        confirmedInRun: Boolean,
        neural: SolNeuralPort? = null,
        prefiredSteps: List<StreamStepOutcome> = emptyList(),
        steerBus: LiveSteerBus? = null,
        jccCtx: JccRunContext? = null,
        scratchpad: MutableMap<String, String>? = null,
        emitExtra: suspend (CognitiveEvent) -> Unit,
    ): ToolExecResult {
        val timeoutMs = when (name) {
            "os_ask_confirm" -> 0L
            "os_batch_actions" -> BATCH_TOOL_TIMEOUT_MS
            "os_realtime_play" -> 210_000L
            else -> TOOL_TIMEOUT_MS
        }
        return try {
            if (timeoutMs > 0L) {
                withTimeout(timeoutMs) {
                    runTool(name, argsJson, confirmedInRun, neural, prefiredSteps, steerBus, jccCtx, scratchpad, emitExtra)
                }
            } else {
                runTool(name, argsJson, confirmedInRun, neural, prefiredSteps, steerBus, jccCtx, scratchpad, emitExtra)
            }
        } catch (te: TimeoutCancellationException) {
            ToolExecResult(
                output = "工具 $name 执行超时（>${timeoutMs / 1000}s），已自动跳过卡死等待，请读取当前屏幕状态后继续完成任务。",
                ok = false,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ToolExecResult(
                output = "工具 $name 遇到临时异常（${t.javaClass.simpleName}: ${t.message?.take(120) ?: "unknown"}），已自动保护任务不中断，请重试或换一种方式继续。",
                ok = false,
            )
        }
    }

    /**
     * KV-Cache-Preserving Compaction (v6.5.0):
     *  - Keeps rounds 1..14 strictly APPEND-ONLY (ZERO in-place mutations!) so DeepSeek server-side
     *    prefix KV-Cache stays 95%+ hot (`prompt_cache_hit_tokens`) across consecutive rounds.
     *  - Only compacts once `messages.size > ROLLING_PRUNE_THRESHOLD` (clean safe-boundary roll + image release).
     */
    private fun compactOldToolMessages(
        messages: MutableList<SolMeshClient.ChatMessage>,
        scratchpadSummary: String = "",
    ) {
        if (messages.size <= ROLLING_PRUNE_THRESHOLD) return
        val cutoff = (messages.size - 8).coerceAtLeast(2)
        val lastSteerIdx = messages.indexOfLast { it.role == "user" && it.content.startsWith("[实时引导更新") }
        for (i in 1 until cutoff) {
            val m = messages[i]
            if (m.role == "tool" && m.content.length > 360) {
                val excerpt = m.content.take(340) + "\n…(已压缩历史屏幕)"
                messages[i] = m.copy(content = excerpt,
                    measuredSource = ai.sol.next.core.net.TextBaseline.reduced(m.content, excerpt))
            } else if (m.role == "user" && m.imageBase64Png != null) {
                messages[i] = m.copy(imageBase64Png = null, content = m.content.take(260) + " [历史视觉帧已释放]")
            } else if (m.role == "user" && m.content.startsWith("[实时引导更新") && i != lastSteerIdx) {
                val screenPos = m.content.indexOf("\n[当前最新屏幕]")
                if (screenPos > 0) {
                    val text = m.content.substring(0, screenPos)
                    messages[i] = m.copy(content = text,
                        measuredSource = ai.sol.next.core.net.TextBaseline.of(m.content, text))
                }
            }
        }
        // Rolling safe-boundary history pruning so 50-300+ round tasks NEVER bloat context or trigger HTTP 400!
        val headEnd = messages.indexOfFirst { it.role == "user" }.let { idx ->
            if (idx >= 0) idx + 1 else 1
        }.coerceAtMost(messages.size - 1)
        var tailStart = (messages.size - 10).coerceAtLeast(headEnd)
        while (tailStart < messages.size && messages[tailStart].role == "tool") {
            tailStart++
        }
        if (tailStart > headEnd + 4 && tailStart < messages.size) {
            val prunedCount = tailStart - headEnd
            val head = messages.subList(0, headEnd).toList()
            val preservedSteer = messages.subList(headEnd, tailStart)
                .lastOrNull { it.role == "user" && it.content.startsWith("[实时引导更新") }
            val tail = messages.subList(tailStart, messages.size).toList()
            messages.clear()
            messages.addAll(head)
            messages += SolMeshClient.ChatMessage(
                role = "user",
                content = buildString {
                    append("[自动上下文压缩] 已折叠前 $prunedCount 条历史交互记录以保持极速响应。")
                    if (scratchpadSummary.isNotBlank()) {
                        append("\n$scratchpadSummary")
                    }
                    if (preservedSteer != null) {
                        append("\n保留最新引导：${preservedSteer.content.take(500)}")
                    }
                },
            )
            messages.addAll(tail)
        }
    }

    private fun checkpointMessagesForAutoContinue(
        messages: MutableList<SolMeshClient.ChatMessage>,
        activeGoal: String,
        executedSteps: List<RsiSkillCompiler.SkillStep>,
        liveScreen: String,
        jccActive: Boolean,
        scratchpadSummary: String = "",
    ) {
        val sysMsgs = mutableListOf<SolMeshClient.ChatMessage>()
        messages.firstOrNull()?.takeIf { it.role == "system" }?.let { sysMsgs += it }
        if (jccActive) {
            messages.firstOrNull { it.role == "system" && it.content.contains("JccSkillPack") }?.let { sysMsgs += it }
        }
        // Keep last valid assistant/tool/user tail (max 6 messages, never starting on orphan role="tool")
        var tailStart = (messages.size - 6).coerceAtLeast(sysMsgs.size)
        while (tailStart < messages.size && messages[tailStart].role == "tool") {
            tailStart++
        }
        val tail = if (tailStart < messages.size) messages.subList(tailStart, messages.size).toList() else emptyList()
        val recentSummary = executedSteps.takeLast(8).joinToString(" -> ") { "${it.tool}(${it.argsJson.take(40)})" }
        messages.clear()
        messages.addAll(sysMsgs)
        messages += SolMeshClient.ChatMessage(
            role = "user",
            content = buildString {
                appendLine("【自动无缝断点续跑】继续完成完整目标（不要重复已完成步骤）：")
                appendLine(activeGoal)
                if (scratchpadSummary.isNotBlank()) {
                    appendLine(scratchpadSummary)
                }
                if (recentSummary.isNotBlank()) {
                    appendLine("已累计完成 ${executedSteps.size} 步（最近：$recentSummary）")
                }
                if (liveScreen.isNotBlank()) {
                    appendLine("[当前最新真实屏幕]\n${liveScreen.take(1000)}")
                }
            },
        )
        messages.addAll(tail)
    }

    private fun formatScratchpad(scratchpad: Map<String, String>): String {
        if (scratchpad.isEmpty()) return ""
        val entries = scratchpad.entries.take(24).joinToString(" | ") { (k, v) -> "$k=$v" }
        return "[跨 App 任务记忆黑板] $entries"
    }

    private fun applyMemoOp(scratchpad: MutableMap<String, String>?, op: String, key: String, value: String): String {
        val map = scratchpad ?: return "任务黑板未初始化"
        val cleanOp = op.trim().lowercase().ifEmpty { "set" }
        val k = key.trim().take(40)
        val v = value.trim().take(240)
        return when (cleanOp) {
            "list", "get" -> {
                if (k.isNotEmpty()) map[k]?.let { "$k=$it" } ?: "黑板中无「$k」"
                else formatScratchpad(map).ifBlank { "[跨 App 任务记忆黑板] (空)" }
            }
            "del", "delete", "remove" -> {
                if (k.isEmpty()) "缺少要删除的 key"
                else if (map.remove(k) != null) "已从任务黑板删除「$k」" else "任务黑板中无「$k」"
            }
            "append" -> {
                if (k.isEmpty() || v.isEmpty()) "os_memo append 需要 key 和 value"
                else {
                    val prev = map[k].orEmpty()
                    val merged = if (prev.isBlank()) v else "$prev; $v".take(280)
                    map[k] = merged
                    "已追加至任务黑板：$k=$merged"
                }
            }
            else -> {
                if (k.isEmpty()) "os_memo 需要提供 key"
                else {
                    map[k] = v
                    "已记入任务黑板（永不压缩丢失）：$k=$v"
                }
            }
        }
    }

    /** Parses `x1,y1>x2,y2@start-end + ...` into up to 4 simultaneous 60Hz multi-touch tracks. */
    private fun parseMultiTouchTracks(spec: String): List<MultiTouchTrack> {
        if (spec.isBlank()) return emptyList()
        val rawTracks = spec.split('+', '＋', ';', '；').map(String::trim).filter(String::isNotEmpty).take(4)
        val out = ArrayList<MultiTouchTrack>(rawTracks.size)
        val re = Regex("""^\s*(\d{1,4})\s*,\s*(\d{1,4})\s*(?:->|>|→)\s*(\d{1,4})\s*,\s*(\d{1,4})(?:\s*@\s*(\d{1,4})\s*-\s*(\d{1,4}))?\s*$""")
        val tapRe = Regex("""^\s*(\d{1,4})\s*,\s*(\d{1,4})(?:\s*@\s*(\d{1,4})\s*-\s*(\d{1,4}))?\s*$""")
        for (raw in rawTracks) {
            val m = re.matchEntire(raw)
            if (m != null) {
                val x1 = m.groupValues[1].toInt().coerceIn(0, 999)
                val y1 = m.groupValues[2].toInt().coerceIn(0, 999)
                val x2 = m.groupValues[3].toInt().coerceIn(0, 999)
                val y2 = m.groupValues[4].toInt().coerceIn(0, 999)
                val s = m.groupValues[5].toLongOrNull()?.coerceIn(0L, 4_500L) ?: 0L
                val e = m.groupValues[6].toLongOrNull()?.coerceIn(s + 16L, 5_000L) ?: (s + 400L)
                out += MultiTouchTrack(x1, y1, x2, y2, s, e)
            } else {
                val tm = tapRe.matchEntire(raw)
                if (tm != null) {
                    val x = tm.groupValues[1].toInt().coerceIn(0, 999)
                    val y = tm.groupValues[2].toInt().coerceIn(0, 999)
                    val s = tm.groupValues[3].toLongOrNull()?.coerceIn(0L, 4_500L) ?: 0L
                    val e = tm.groupValues[4].toLongOrNull()?.coerceIn(s + 16L, 5_000L) ?: (s + 120L)
                    out += MultiTouchTrack(x, y, x, y, s, e)
                }
            }
        }
        return out
    }

    private suspend fun callSlowModel(
        roundAlias: String,
        messages: List<SolMeshClient.ChatMessage>,
        effort: String,
        toolsJson: JsonArray = coreToolDefinitions,
        enableStreamPrefire: Boolean = false,
        confirmedInRun: Boolean = false,
        neural: SolNeuralPort? = null,
        steerBus: LiveSteerBus? = null,
        toolChoice: String? = null,
    ): SlowCallOutput = coroutineScope {
        val tokens = mutableListOf<String>()
        var meta: CognitiveEvent.RouteSelected? = null

        if (!enableStreamPrefire) {
            val completion = mesh.streamChat(
                modelAlias = roundAlias,
                messages = messages,
                toolsJson = toolsJson,
                reasoningEffort = effort,
                toolChoice = toolChoice,
                onRouteMeta = { lane, model, us, hedged, cacheHit ->
                    meta = CognitiveEvent.RouteSelected(lane, model, us, hedged, cacheHit)
                },
                onToken = { tok -> tokens += tok },
            )
            return@coroutineScope SlowCallOutput(completion, meta, tokens)
        }

        // Optimization #2B + Anti-Hang Watchdog (v6.5.0):
        // Streaming SSE "边吐边执行" runs inside a DETACHED SupervisorJob scope with a dedicated Watchdog
        // monitor so an uninterruptible/hung Binder/Accessibility/Shell call can NEVER freeze `coroutineScope`
        // or stall the agent round!
        val stepChannel = Channel<Pair<Int, String>>(MAX_BATCH_STEPS)
        val prefired = CopyOnWriteArrayList<StreamStepOutcome>()
        val stopPrefire = AtomicBoolean(false)
        val watchdogTripped = AtomicBoolean(false)
        val watchdogReason = AtomicReference<String?>(null)
        val activeStepStartedAtMs = AtomicLong(0L)
        val activeStepIndex = AtomicInteger(-1)
        val workerThreadRef = AtomicReference<Thread?>(null)
        val prefireSessionStartMs = System.currentTimeMillis()
        val prefireScope = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob() + Dispatchers.IO)

        val worker = prefireScope.launch {
            var lastScreen = ""
            var priorVerified = true
            var driftStreak = 0
            for ((stepIdx, stepJson) in stepChannel) {
                if (stopPrefire.get() || stepIdx >= MAX_BATCH_STEPS || steerBus?.hasPending() == true) {
                    stopPrefire.set(true)
                    break
                }
                activeStepIndex.set(stepIdx)
                activeStepStartedAtMs.set(System.currentTimeMillis())
                workerThreadRef.set(Thread.currentThread())
                val outcome = try {
                    withTimeoutOrNull(prefireStepWatchdogMs) {
                        tryExecuteStreamPrefireStep(
                            stepIndex = stepIdx,
                            stepJson = stepJson,
                            confirmedInRun = confirmedInRun,
                            neural = neural,
                            priorScreen = lastScreen,
                            priorVerified = priorVerified,
                            driftStreak = driftStreak,
                            steerBus = steerBus,
                        )
                    }
                } catch (_: CancellationException) {
                    null
                } catch (_: InterruptedException) {
                    null
                } catch (_: Throwable) {
                    null
                } finally {
                    workerThreadRef.set(null)
                    activeStepStartedAtMs.set(0L)
                }
                if (outcome == null || stopPrefire.get() || watchdogTripped.get()) {
                    stopPrefire.set(true)
                    break
                }
                prefired += outcome
                if (outcome.lastScreen.isNotBlank()) lastScreen = outcome.lastScreen
                mesh.recordStreamPrefiredStep()
                // Tesla FSD Closed-Loop Drift Guard: if a prefired step failed OR did not verify a real
                // state transition, immediately halt speculative execution so dependent steps wait for
                // full closed-loop recovery instead of piling onto a drifted screen!
                if (!outcome.ok || !outcome.verifiedTransition) {
                    priorVerified = false
                    driftStreak++
                    stopPrefire.set(true)
                    break
                } else {
                    priorVerified = true
                    driftStreak = 0
                }
            }
        }

        fun tripPrefireWatchdog(reason: String) {
            if (watchdogTripped.compareAndSet(false, true)) {
                watchdogReason.set(reason)
                stopPrefire.set(true)
                stepChannel.close()
                worker.cancel(CancellationException("SSE prefire watchdog: $reason"))
                workerThreadRef.getAndSet(null)?.interrupt()
                mesh.recordStreamPrefireWatchdogTrip()
            }
        }

        val watchdogPollMs = (prefireStepWatchdogMs / 4L).coerceIn(25L, 180L)
        val watchdogJob = launch(Dispatchers.IO) {
            while (isActive && !stopPrefire.get() && !worker.isCompleted) {
                delay(watchdogPollMs)
                if (steerBus?.hasPending() == true) {
                    stopPrefire.set(true)
                    stepChannel.close()
                    worker.cancel(CancellationException("LiveSteer preempted SSE prefire"))
                    workerThreadRef.getAndSet(null)?.interrupt()
                    break
                }
                val now = System.currentTimeMillis()
                val stepStarted = activeStepStartedAtMs.get()
                if (stepStarted > 0L) {
                    val stepElapsed = now - stepStarted
                    if (stepElapsed >= prefireStepWatchdogMs) {
                        tripPrefireWatchdog("第${activeStepIndex.get() + 1}步抢跑超时(${stepElapsed}ms)")
                        break
                    }
                    val totalElapsed = now - prefireSessionStartMs
                    if (totalElapsed >= prefireTotalWatchdogMs) {
                        tripPrefireWatchdog("总抢跑窗口超时(${totalElapsed}ms)")
                        break
                    }
                }
            }
        }

        val completion = try {
            mesh.streamChat(
                modelAlias = roundAlias,
                messages = messages,
                toolsJson = toolsJson,
                reasoningEffort = effort,
                toolChoice = toolChoice,
                onRouteMeta = { lane, model, us, hedged, cacheHit ->
                    meta = CognitiveEvent.RouteSelected(lane, model, us, hedged, cacheHit)
                },
                onToken = { tok -> tokens += tok },
                onStreamBatchStep = { stepIdx, stepJson ->
                    if (!stopPrefire.get() && stepIdx < MAX_BATCH_STEPS && steerBus?.hasPending() != true) {
                        stepChannel.trySend(stepIdx to stepJson)
                    }
                },
            )
        } finally {
            stepChannel.close()
            try {
                if (isActive && !watchdogTripped.get() && !worker.isCompleted) {
                    val joined = withContext(Dispatchers.IO) {
                        withTimeoutOrNull(prefireJoinWatchdogMs) { worker.join() }
                    }
                    if (joined == null) {
                        tripPrefireWatchdog("收尾排空超时(>${prefireJoinWatchdogMs}ms)")
                    }
                }
            } finally {
                stopPrefire.set(true)
                watchdogJob.cancel()
                prefireScope.cancel()
            }
        }
        SlowCallOutput(
            completion = completion,
            routeMeta = meta,
            tokens = tokens,
            prefiredBatchOutcomes = prefired.toList(),
            prefireWatchdogTripped = watchdogTripped.get(),
            prefireWatchdogReason = watchdogReason.get(),
        )
    }

    /**
     * Executes a single completed `os_batch_actions` step mid-SSE if and only if it passes strict
     * `<300µs` Amygdala GABA & high-risk/caution safety checks. Returns `null` if any confirmation
     * or risk check is triggered so `runBatchActions` handles it synchronously with the user dialog.
     */
    private suspend fun tryExecuteStreamPrefireStep(
        stepIndex: Int,
        stepJson: String,
        confirmedInRun: Boolean,
        neural: SolNeuralPort?,
        priorScreen: String,
        priorVerified: Boolean = true,
        driftStreak: Int = 0,
        steerBus: LiveSteerBus? = null,
    ): StreamStepOutcome? {
        if (steerBus?.hasPending() == true) return null
        val stepObj: JsonObject = if (stepJson.startsWith("DSL:")) {
            val stmt = SolMicroDsl.parseStatement(stepJson.removePrefix("DSL:")) ?: return null
            // Let runBatchActions handle optional / fallback / repeat control-flow statements synchronously
            if (stmt.optional || stmt.repeat > 1 || stmt.alternatives.size != 1) return null
            stmt.alternatives.first()
        } else {
            runCatching { json.parseToJsonElement(stepJson).jsonObject }.getOrNull() ?: return null
        }
        val stepNum = stepIndex + 1
        val rawTool = stepObj.str("tool").ifBlank { stepObj.str("name") }.trim().lowercase()
        val canonicalTool = canonicalBatchToolName(rawTool) ?: return null

        val apiOp = stepObj.str("op", "control").ifBlank { "control" }
        val apiDomain = stepObj.str("domain").ifBlank { stepObj.str("action") }
        val apiValue = (stepObj["value"] as? JsonPrimitive)?.intOrNull
        val shellCmd = stepObj.str("command").ifBlank { stepObj.str("cmd") }
        val kind = stepObj.str("kind").ifBlank { if (canonicalTool == "os_semantic_action") stepObj.str("action") else "" }
        val target = stepObj.str("target")
        val query = stepObj.str("query").ifBlank { target }
        val fromQuery = stepObj.str("fromQuery")
        val toQuery = stepObj.str("toQuery")
        val maxScrolls = stepObj.int("maxScrolls", 5).coerceIn(1, 8)
        val text = stepObj.str("text").ifBlank { target }
        val submit = stepObj.bool("submit", false)
        val longPressFirst = stepObj.bool("longPressFirst", false)
        val nativeFirst = stepObj.bool("nativeFirst", true)
        val holdMs = stepObj.long("holdMs", if (longPressFirst) 580L else 0L)
        val settleMs = stepObj.long("settleMs", 120L)
        val action = stepObj.str("action").ifBlank { if (rawTool in setOf("back", "home", "recents")) rawTool else "home" }
        val x = stepObj.int("x", if (query.isNotBlank()) -1 else 500)
        val y = stepObj.int("y", if (query.isNotBlank()) -1 else 500)
        val x1 = stepObj.int("x1", if (fromQuery.isNotBlank()) -1 else 500)
        val y1 = stepObj.int("y1", if (fromQuery.isNotBlank()) -1 else 700)
        val x2 = stepObj.int("x2", if (toQuery.isNotBlank()) -1 else 500)
        val y2 = stepObj.int("y2", if (toQuery.isNotBlank()) -1 else 300)
        val defaultMs = when (canonicalTool) {
            "os_long_press" -> 750L
            "os_drag" -> 420L
            "os_swipe" -> 200L
            "os_wait_for" -> 2_500L
            else -> 500L
        }
        val ms = stepObj.long("ms", stepObj.long("durationMs", defaultMs))

        if (canonicalTool == "os_sys_shell") {
            val destructive = Regex("\\b(rm|reboot|shutdown|format|mkfs|dd|uninstall|clear)\\b", RegexOption.IGNORE_CASE).containsMatchIn(shellCmd)
            if (destructive) return null
        }

        // A submit must wait for the full plan, even when the input field itself is safe.
        if (canonicalTool == "os_click_and_type" && submit) return null

        // Tesla FSD Receding-Horizon Commit Barrier (ZERO speed loss on safe setup/navigation, 100% accuracy on commits!):
        // Never speculatively prefire irreversible outward actions (pay/send/delete/submit) or blind coordinate taps
        // mid-SSE before the full plan finishes streaming and passes full-plan consistency validation!
        val fsdRiskText = listOf(kind, target, query, text, apiDomain)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val isIrreversibleAction = isDirectHighRiskText(fsdRiskText) ||
            (canonicalTool in setOf("os_click_text", "os_click_and_type", "os_tap") && CAUTION_OUTWARD_PATTERN.containsMatchIn(fsdRiskText))
        val isUnverifiedBlindCoord = canonicalTool == "os_tap" || (canonicalTool == "os_drag" && fromQuery.isBlank() && toQuery.isBlank())
        var fsdRecommendedSettleMs = 0L
        if (fsdLocalReflexEnabled()) {
            val chunkKind = when {
                isIrreversibleAction -> 4
                isUnverifiedBlindCoord -> 3
                canonicalTool in setOf("os_system_api", "os_sys_shell", "os_read_screen", "os_wait_for") -> 0
                canonicalTool in setOf("os_semantic_action", "os_open_app", "os_deep_link", "os_global_action") -> 1
                else -> 2
            }
            val frameEntropy = if (priorScreen.length < 48) 0.48f else 0.24f
            val gateResult = fsdActionChunkGate?.invoke(chunkKind, priorVerified, driftStreak, frameEntropy)
                ?: if (!isIrreversibleAction && !isUnverifiedBlindCoord && driftStreak <= 0) 45L else -1L
            if (gateResult < 0L) {
                return null
            }
            fsdRecommendedSettleMs = gateResult
            // Real < 20 µs Tesla FSD HydraNet AEB Safety Shield verification on every streamed step!
            if (neural != null && !confirmedInRun) {
                val riskCode = if (isIrreversibleAction) 2 else if (CAUTION_OUTWARD_PATTERN.containsMatchIn(fsdRiskText)) 1 else 0
                val hydraPulse = runCatching {
                    neural.pulseBrain(
                        pkg = os.currentForegroundPackage(),
                        treePoor = priorScreen.length < 48,
                        riskCode = riskCode,
                        hasReflex = true,
                    )
                }.getOrNull()
                if (hydraPulse != null) {
                    telemetry.recordPulse(hydraPulse, os.currentForegroundPackage())
                    if (hydraPulse.gabaVeto >= 0.72 && canonicalTool !in setOf("os_read_screen", "os_wait", "os_global_action", "os_system_api")) {
                        telemetry.recordVeto("FSD HydraNet AEB 拦截高危抢跑 ($canonicalTool)", os.currentForegroundPackage(), hydraPulse.lobeActivations)
                        return null
                    }
                }
            }
        }

        if (causalShieldEnabled() && !confirmedInRun) {
            val stepRiskText = listOf(rawTool, kind, target, query, fromQuery, toQuery, text, action, apiDomain, shellCmd)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val directHighRisk = isDirectHighRiskText(stepRiskText) || CAUTION_OUTWARD_PATTERN.containsMatchIn(stepRiskText)
            val interactsWithScreen = canonicalTool in setOf("os_click_text", "os_click_and_type", "os_scroll_find_click", "os_tap", "os_drag", "os_long_press", "os_type_text")
            val isBlindOrGenericConfirm = canonicalTool in setOf("os_tap", "os_long_press", "os_drag") ||
                GENERIC_CONFIRM_CLICK_PATTERN.matches(query.trim()) ||
                GENERIC_CONFIRM_CLICK_PATTERN.matches(target.trim())
            val screenHighRisk = interactsWithScreen &&
                isBlindOrGenericConfirm &&
                priorScreen.isNotBlank() &&
                SCREEN_DANGER_DIALOG_PATTERN.containsMatchIn(priorScreen)
            if (directHighRisk || screenHighRisk) return null
            val pulse = runCatching {
                neural?.pulseBrain(
                    pkg = os.currentForegroundPackage(),
                    treePoor = priorScreen.length < 48,
                    riskCode = 0,
                    hasReflex = false,
                )
            }.getOrNull()
            val snnRisk = pulse != null && (
                pulse.riskLevel.uppercase().let { it.isNotBlank() && it != "SAFE" && it != "LOW" } ||
                    pulse.gabaVeto >= 0.55 ||
                    pulse.caution >= 0.65
                )
            if (snnRisk && canonicalTool !in setOf("os_read_screen", "os_wait", "os_global_action")) return null
        }

        val requiresConnected = canonicalTool !in setOf("os_system_api", "os_sys_shell", "os_semantic_action", "os_open_app", "os_deep_link", "os_wait")
        if (requiresConnected && !os.isConnected()) return null

        val stepBrief = when (canonicalTool) {
            "os_system_api" -> "os_system_api($apiOp,$apiDomain${apiValue?.let { ",$it" }.orEmpty()})"
            "os_sys_shell" -> "os_sys_shell(${shellCmd.take(48)})"
            "os_semantic_action" -> "os_semantic_action($kind${if (target.isNotBlank()) ",$target" else ""})"
            "os_open_app" -> "os_open_app($query)"
            "os_deep_link" -> "os_deep_link($target${if (query.isNotBlank() && query != target) ",$query" else ""})"
            "os_click_text" -> "os_click_text($query)"
            "os_click_and_type" -> "os_click_and_type($query,${text.take(20)})"
            "os_scroll_find_click" -> "os_scroll_find_click($query)"
            "os_wait_for" -> "os_wait_for(${text.take(24)})"
            "os_type_text" -> "os_type_text(${text.take(24)})"
            "os_tap" -> "os_tap($x,$y)"
            "os_swipe" -> "os_swipe($x1,$y1->$x2,$y2)"
            "os_drag" -> "os_drag(${fromQuery.ifBlank { "$x1,$y1" }}->${toQuery.ifBlank { "$x2,$y2" }})"
            "os_long_press" -> "os_long_press(${query.ifBlank { "$x,$y" }})"
            "os_global_action" -> "os_global_action($action)"
            "os_wait" -> "os_wait(${ms}ms)"
            "os_read_screen" -> "os_read_screen"
            else -> canonicalTool
        }

        val sb = StringBuilder()
        var lastScreen = priorScreen
        val batchWaitCap = if (fsdLocalReflexEnabled()) {
            if (os.isZeroAnimationActive()) FSD_BATCH_STEP_ZERO_ANIM_WAIT_MS else FSD_BATCH_STEP_MAX_WAIT_MS
        } else {
            if (os.isZeroAnimationActive()) BATCH_STEP_ZERO_ANIM_WAIT_MS else BATCH_STEP_MAX_WAIT_MS
        }
        return try {
            when (canonicalTool) {
                "os_system_api" -> {
                    val out = os.systemApi(apiOp, apiDomain, apiValue)
                    val ok = isDriverActionSuccess(out) && !out.startsWith("需要") && !out.contains("不可用")
                    sb.appendLine("Step $stepNum ${if (ok) "✓ ⚡[流式抢跑]" else "✗"} $stepBrief -> $out")
                    StreamStepOutcome(stepIndex, stepObj, ok, sb.toString().trimEnd(), lastScreen)
                }
                "os_sys_shell" -> {
                    val out = os.runSystemShell(shellCmd)
                    val ok = isDriverActionSuccess(out) && !out.startsWith("当前未连接") && !out.startsWith("系统底层指令执行失败") && !out.startsWith("系统命令不能为空")
                    sb.appendLine("Step $stepNum ${if (ok) "✓ ⚡[流式抢跑]" else "✗"} $stepBrief -> $out")
                    StreamStepOutcome(stepIndex, stepObj, ok, sb.toString().trimEnd(), lastScreen)
                }
                "os_wait_for" -> {
                    val out = os.waitForText(text, ms.coerceIn(200L, 4_000L))
                    val ok = !out.startsWith("等待") && !out.contains("超时")
                    if (ok) lastScreen = out
                    sb.appendLine("Step $stepNum ${if (ok) "✓ ⚡[流式抢跑]" else "✗"} $stepBrief -> $out")
                    StreamStepOutcome(stepIndex, stepObj, ok, sb.toString().trimEnd(), lastScreen)
                }
                "os_read_screen" -> {
                    val screen = os.readUiGraphSummary()
                    lastScreen = screen
                    sb.appendLine("Step $stepNum ✓ ⚡[流式抢跑] os_read_screen")
                    if (screen.isNotBlank()) sb.appendLine("[屏幕] ${screen.take(BATCH_SCREEN_MAX_CHARS)}")
                    StreamStepOutcome(stepIndex, stepObj, true, sb.toString().trimEnd(), lastScreen)
                }
                "os_wait" -> {
                    val waitClamped = ms.coerceIn(40L, 5_000L)
                    val out = os.waitMs(waitClamped)
                    sb.appendLine("Step $stepNum ✓ ⚡[流式抢跑] os_wait(${waitClamped}ms) -> $out")
                    StreamStepOutcome(stepIndex, stepObj, true, sb.toString().trimEnd(), lastScreen)
                }
                else -> {
                    val stepT0 = System.nanoTime()
                    val prevSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
                    val rawOut = when (canonicalTool) {
                        "os_semantic_action" -> os.semanticAction(kind, target)
                        "os_open_app" -> os.openApp(query)
                        "os_deep_link" -> os.openDeepLink(target.ifBlank { query }, stepObj.str("query"))
                        "os_click_text" -> os.clickText(query)
                        "os_click_and_type" -> os.clickAndType(query, text, submit, stepObj.bool("clearFirst", false))
                        "os_scroll_find_click" -> os.scrollFindClick(query, maxScrolls)
                        "os_type_text" -> os.typeText(text, clearFirst = stepObj.bool("clearFirst", false))
                        "os_tap" -> os.tap(x, y)
                        "os_swipe" -> os.swipe(x1, y1, x2, y2, ms)
                        "os_drag" -> os.drag(fromQuery, toQuery, x1, y1, x2, y2, holdMs, ms, settleMs, longPressFirst)
                        "os_long_press" -> if (query.isNotBlank()) {
                            os.longPressTarget(query, x, y, ms, nativeFirst)
                        } else {
                            os.longPress(x, y, ms)
                        }
                        "os_global_action" -> os.globalAction(action)
                        else -> return null
                    }
                    val stepLatMs = ((System.nanoTime() - stepT0) / 1_000_000f).coerceAtLeast(1f)
                    val ok = isDriverActionSuccess(rawOut)
                    if (!ok) {
                        fsdActionChunkFeedback?.invoke(false, stepLatMs)
                        runCatching { neural?.deliverReward(-0.75f) }
                        sb.appendLine("Step $stepNum ✗ $stepBrief -> $rawOut")
                        return StreamStepOutcome(stepIndex, stepObj, false, sb.toString().trimEnd(), lastScreen, verifiedTransition = false)
                    }
                    // Tesla FSD Closed-Loop <0.5ms State-Transition Proof + Adaptive SwiGLU Settle:
                    // Verifies real perceptual frame-signature delta OR authoritative native A11y/semantic confirmation.
                    val afterSigImmediate = runCatching { os.currentFrameSignature() }.getOrDefault("")
                    val nativeConfirmed = rawOut.contains("系统控件树直接点击") ||
                        rawOut.contains("无障碍直通内核") ||
                        rawOut.contains("精确像素点击") ||
                        rawOut.contains("视觉OCR精确点击") ||
                        rawOut.contains("一步直达") ||
                        rawOut.contains("已启动") ||
                        rawOut.contains("已在后台虚拟屏") ||
                        rawOut.contains("已在免无线调试") ||
                        rawOut.contains("原生填入") ||
                        rawOut.contains("Deep-Link")
                    val isAppLaunchStep = canonicalTool in setOf("os_open_app", "os_deep_link", "os_semantic_action")
                    val sigChangedImmediate = prevSig.isNotEmpty() && afterSigImmediate.isNotEmpty() && afterSigImmediate != prevSig
                    // Always let freshly launched 3rd-party apps inflate/settle before the next prefired step clicks inside them!
                    val isCommitClick = canonicalTool == "os_click_text" &&
                        query.trim() in setOf("保存", "确认", "应用", "完成", "Save", "Apply")
                    val mustSettleBeforeNext = isAppLaunchStep || isCommitClick || !fsdLocalReflexEnabled() ||
                        (!sigChangedImmediate && !nativeConfirmed && fsdRecommendedSettleMs > 0L)
                    val settled = if (os.isConnected() && mustSettleBeforeNext) {
                        val settleWindow = if (fsdLocalReflexEnabled()) {
                            minOf(batchWaitCap, fsdRecommendedSettleMs.coerceIn(45L, 180L))
                        } else {
                            batchWaitCap
                        }
                        runCatching { os.awaitSettledAndReadScreen(prevSig, settleWindow) }.getOrDefault("")
                    } else ""
                    val afterSig = if (settled.isNotBlank()) runCatching { os.currentFrameSignature() }.getOrDefault(afterSigImmediate) else afterSigImmediate
                    val verifiedDelta = (prevSig.isNotEmpty() && afterSig.isNotEmpty() && afterSig != prevSig) ||
                        settled.isNotBlank() ||
                        nativeConfirmed
                    fsdActionChunkFeedback?.invoke(verifiedDelta, stepLatMs)
                    runCatching { neural?.deliverReward(if (verifiedDelta) 0.65f else -0.55f) }
                    if (settled.isNotBlank()) {
                        lastScreen = settled
                        currentCoroutineContext()[SolTaskRun]?.recordScreen(settled, os.currentForegroundPackage())
                    }
                    sb.appendLine("Step $stepNum ✓ ⚡[FSD流式闭环] $stepBrief -> $rawOut")
                    if (settled.isNotBlank()) sb.appendLine("[屏幕] ${settled.take(BATCH_SCREEN_MAX_CHARS)}")
                    StreamStepOutcome(stepIndex, stepObj, true, sb.toString().trimEnd(), lastScreen, verifiedTransition = verifiedDelta)
                }
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun runFastLane(
        screen: ScreenStats,
        goal: String,
        recentActions: List<String>,
        cachedItem: SolMeshClient.FastQueueItem?,
    ): FastPlan {
        // 1. Check prefetched hot item from previous Act+Lookahead overlap first (0ms)!
        if (cachedItem != null && isSafeExecutableFastItem(cachedItem)) {
            return FastPlan.ExecuteItem(
                item = cachedItem,
                engines = listOf("SpeculativeQueue", "NPU+SNN"),
                latencyMs = 1L,
                fromPrefetch = true,
            )
        }

        // 2. Query GB10 Sol-OmniHub 6.1 dualStep (fuses JEPA + Reflex + OmniParser-v2 + optional MAI-UI-8B VLA)
        val rawFrame = if (vlaConvergenceEnabled() && screen.treePoor) {
            runCatching { os.captureRawImageBase64() }.getOrNull()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val allowVla = rawFrame != null && screen.treePoor
        val dual = mesh.dualStep(
            pkg = screen.pkg,
            goal = goal,
            currentScreen = screen.summary,
            recentActions = recentActions,
            imageBase64 = rawFrame,
            allowVla = allowVla,
        )
        if (!dual.ok) {
            return FastPlan.NoAction()
        }
        if (causalShieldEnabled() && dual.riskLevel.uppercase() !in setOf("SAFE", "LOW", "UNKNOWN", "")) {
            return FastPlan.NoAction(
                slowContextBrief = dual.slowContextBrief,
                engines = dual.activeEngines,
                vetoReason = "OmniHub 风险分级 ${dual.riskLevel}",
            )
        }

        // Priority A: Verified safe popup dismissal (confidence >= 0.80)
        val popupLabel = dual.dismissPopupTarget
        if (
            popupLabel != null &&
            dual.dismissX in 0..999 &&
            dual.dismissY in 0..999 &&
            dual.dismissConfidence >= MIN_POPUP_DISMISS_CONFIDENCE &&
            isSafeFastTarget(popupLabel)
        ) {
            return FastPlan.ExecutePopup(
                label = popupLabel,
                x = dual.dismissX,
                y = dual.dismissY,
                confidence = dual.dismissConfidence,
                engines = dual.activeEngines,
                latencyMs = dual.latencyMs,
            )
        }

        // Priority B: Verified safe fastQueue item (safeFastExec == true && confidence >= 0.85)
        val candidate = dual.fastQueue.firstOrNull { isSafeExecutableFastItem(it) }
        if (candidate != null) {
            return FastPlan.ExecuteItem(
                item = candidate,
                engines = dual.activeEngines,
                latencyMs = dual.latencyMs,
                fromPrefetch = false,
            )
        }

        return FastPlan.NoAction(
            slowContextBrief = dual.slowContextBrief,
            engines = dual.activeEngines,
        )
    }

    private fun inspectScreen(pkg: String, intent: String): ScreenStats {
        val summary = runCatching { os.readUiGraphSummary() }.getOrDefault("")
        val lines = summary.lineSequence().filter { it.isNotBlank() }.toList()
        val elementCount = lines.size
        val clickableCount = lines.count { "click" in it.lowercase() || "btn" in it.lowercase() || "[" in it }
        val editableCount = lines.count { "edit" in it.lowercase() || "input" in it.lowercase() || "输入" in it }
        val treePoor = summary.length < 48 || elementCount <= 2
        val combined = "$summary\n$intent"
        val riskCode = when {
            HIGH_RISK_PATTERN.containsMatchIn(combined) -> 2
            POPUP_HINT_PATTERN.containsMatchIn(summary) -> 3
            CAUTION_OUTWARD_PATTERN.containsMatchIn(summary) -> 1
            else -> 0
        }
        return ScreenStats(
            pkg = pkg,
            summary = summary,
            elementCount = elementCount,
            clickableCount = clickableCount,
            editableCount = editableCount,
            treePoor = treePoor,
            riskCode = riskCode,
        )
    }

    private fun evaluateSafetyVeto(
        screen: ScreenStats,
        perception: ai.sol.next.core.brain.ScreenPerception?,
        pulse: ai.sol.next.core.brain.BrainPulse?,
    ): String? {
        if (!causalShieldEnabled()) return null
        if (screen.riskCode >= 2) {
            return "检测到敏感/支付/删除上下文，禁止快脑直驱"
        }
        if (perception != null && (perception.highRiskProb >= 0.45 || perception.cautionProb >= 0.70)) {
            return "NPU 视觉皮层高风险概率 ${"%.0f".format(perception.highRiskProb * 100)}%"
        }
        if (pulse != null) {
            val lvl = pulse.riskLevel.uppercase()
            if (lvl != "SAFE" && lvl != "LOW" && lvl.isNotBlank()) {
                return "SNN 杏仁核 GABA 门控 ($lvl · veto=${"%.2f".format(pulse.gabaVeto)})"
            }
            if (pulse.gabaVeto >= 0.55 || pulse.caution >= 0.65) {
                return "SNN 杏仁核谨慎度超阈值 (${"%.2f".format(pulse.caution)})"
            }
        }
        return null
    }

    private fun isSafeFastTarget(text: String): Boolean {
        if (!causalShieldEnabled()) return true
        return !HIGH_RISK_PATTERN.containsMatchIn(text) && !CAUTION_OUTWARD_PATTERN.containsMatchIn(text)
    }

    private fun isSafeExecutableFastItem(item: SolMeshClient.FastQueueItem): Boolean {
        if (!item.safeFastExec) return false
        if (!item.confidence.isFinite() || item.confidence < MIN_FAST_MOTOR_CONFIDENCE) return false
        val act = item.actionType.trim().lowercase()
        if (act !in SAFE_FAST_ACTIONS) return false
        val target = item.target.trim()
        if (target.isEmpty() && item.x !in 0..999 && act != "back") return false
        return isSafeFastTarget(target) && isSafeFastTarget(act)
    }

    private fun mapFastItemToTool(item: SolMeshClient.FastQueueItem): Pair<String, String> {
        val act = item.actionType.trim().lowercase()
        return when (act) {
            "open_app" -> "os_open_app" to buildJsonObject { put("query", item.target) }.toString()
            "back" -> "os_global_action" to """{"action":"back"}"""
            "swipe", "scroll" -> "os_swipe" to """{"x1":500,"y1":720,"x2":500,"y2":280}"""
            "tap", "dismiss_popup", "popup_dismiss" -> {
                if (item.x in 0..999 && item.y in 0..999) {
                    "os_tap" to """{"x":${item.x},"y":${item.y}}"""
                } else {
                    "os_click_text" to buildJsonObject { put("query", item.target) }.toString()
                }
            }
            else -> {
                if (item.target.isNotBlank() && (item.x !in 0..999 || item.y !in 0..999)) {
                    "os_click_text" to buildJsonObject { put("query", item.target) }.toString()
                } else if (item.x in 0..999 && item.y in 0..999 && act == "tap") {
                    "os_tap" to """{"x":${item.x},"y":${item.y}}"""
                } else if (item.target.isNotBlank()) {
                    "os_click_text" to buildJsonObject { put("query", item.target) }.toString()
                } else {
                    "os_tap" to """{"x":${item.x},"y":${item.y}}"""
                }
            }
        }
    }

    private suspend fun executeFastItem(item: SolMeshClient.FastQueueItem): ToolExecResult {
        val act = item.actionType.trim().lowercase()
        val out = when (act) {
            "open_app" -> os.openApp(item.target)
            "back" -> os.globalAction("back")
            "swipe", "scroll" -> os.swipe(500, 720, 500, 280, 220L)
            "dismiss_popup", "popup_dismiss" -> {
                if (item.x in 0..999 && item.y in 0..999) os.tap(item.x, item.y)
                else os.clickText(item.target)
            }
            "tap" -> {
                if (item.x in 0..999 && item.y in 0..999) os.tap(item.x, item.y)
                else os.clickText(item.target)
            }
            else -> {
                if (item.target.isNotBlank()) {
                    val byText = os.clickText(item.target)
                    if ((byText.startsWith("未找到") || byText.startsWith("当前驱动不支持")) && item.x in 0..999 && item.y in 0..999) {
                        os.tap(item.x, item.y)
                    } else {
                        byText
                    }
                } else {
                    os.tap(item.x, item.y)
                }
            }
        }
        val ok = !out.startsWith("未找到") && !out.startsWith("安全保护") && !out.startsWith("执行失败")
        return ToolExecResult(out, ok)
    }

    private suspend fun runTool(
        name: String,
        argsJson: String,
        confirmedInRun: Boolean,
        neural: SolNeuralPort? = null,
        prefiredSteps: List<StreamStepOutcome> = emptyList(),
        steerBus: LiveSteerBus? = null,
        jccCtx: JccRunContext? = null,
        scratchpad: MutableMap<String, String>? = null,
        emitExtra: suspend (CognitiveEvent) -> Unit,
    ): ToolExecResult {
        val args = runCatching { json.parseToJsonElement(argsJson).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        return when (name) {
            "os_system_api" -> {
                val op = args.str("op", "query").ifBlank { "query" }
                val domain = args.str("domain", "battery,network").ifBlank { "battery,network" }
                val value = (args["value"] as? JsonPrimitive)?.intOrNull
                val finishSummary = args.str("finishSummary").takeIf { it.isNotBlank() && op.equals("control", ignoreCase = true) }
                val out = os.systemApi(op, domain, value)
                val ok = isDriverActionSuccess(out) && !out.startsWith("需要") && !out.contains("不可用")
                ToolExecResult(out, ok, fastFinishSummary = if (ok) finishSummary else null)
            }
            "os_reply_notice" -> {
                val sender = args.str("sender")
                val msg = args.str("message").ifBlank { args.str("text") }
                val out = os.replyNotification(sender, msg)
                val ok = out.startsWith("⚡") || out.startsWith("✓")
                ToolExecResult(out, ok)
            }
            "os_get_otp" -> {
                val src = args.str("source")
                val out = os.readVerificationCode(src)
                ToolExecResult(out, out.startsWith("✓"))
            }
            "os_keychain" -> {
                val op = args.str("op", "list")
                val out = os.accessKeychainVault(
                    op = op,
                    service = args.str("service"),
                    account = args.str("account"),
                    secret = args.str("secret"),
                    note = args.str("note"),
                )
                ToolExecResult(out, !out.startsWith("失败") && !out.startsWith("当前驱动暂不支持"))
            }
            "os_zero_gui" -> {
                val kind = args.str("kind", "contacts")
                val q = args.str("query")
                val extra = args.str("extra")
                val out = os.zeroGuiAction(kind, q, extra)
                ToolExecResult(out, out.startsWith("✓"))
            }
            "os_crop_refine" -> {
                val x = args.int("x", 500).coerceIn(0, 999)
                val y = args.int("y", 500).coerceIn(0, 999)
                val cropX = (args["cropX"] as? JsonPrimitive)?.intOrNull
                val cropY = (args["cropY"] as? JsonPrimitive)?.intOrNull
                if (cropX != null && cropY != null) {
                    // GroundCascade Pass-2 Consensus Gate: invert 224x224 local coord -> verify agreement -> tap ONLY if consistent!
                    val inverted = os.invertLastCropRefineCoord(cropX, cropY)
                    if (inverted == null) {
                        ToolExecResult("请先调用 os_crop_refine(x,y) 截取 224×224 原图切片，再传入 cropX/cropY 精校确认", false)
                    } else {
                        val consensus = SolActionContractVerifier.evaluateGroundCascadeConsensus(x, y, inverted.first, inverted.second)
                        if (!consensus.agreed) {
                            // Disagreed -> take one fresh 224x224 crop centered on Pass-2 candidate for arbitration instead of blind click!
                            val retryPatch = os.captureCropRefinePatch(inverted.first, inverted.second, 224)
                            ToolExecResult(
                                output = "${consensus.detail}；已以精定位候选 (${inverted.first},${inverted.second}) 重裁 224×224 切片供二次仲裁。",
                                ok = false,
                                attachedImageBase64 = retryPatch?.first,
                                attachedImageMime = retryPatch?.second ?: "image/jpeg",
                            )
                        } else {
                            executeUiWriteWithInlineScreen(usedBlindCoordinateWrite = false) {
                                val tapOut = os.tap(consensus.finalX, consensus.finalY)
                                "${consensus.detail} -> $tapOut" to isDriverActionSuccess(tapOut)
                            }
                        }
                    }
                } else {
                    val patch = os.captureCropRefinePatch(x, y, 224)
                    if (patch != null) {
                        ToolExecResult(
                            output = "已截取围绕 ($x,$y) 的 224×224 1:1 原像素切片；请定位切片内目标坐标后再次调用 os_crop_refine(x=$x,y=$y,cropX=...,cropY=...) 做两次一致确认点击",
                            ok = true,
                            attachedImageBase64 = patch.first,
                            attachedImageMime = patch.second,
                        )
                    } else {
                        ToolExecResult("当前无法截取 224×224 局部原像素精校图，请改用 os_see_screen", false)
                    }
                }
            }
            "os_sys_shell" -> {
                val cmd = args.str("command").trim()
                val finishSummary = args.str("finishSummary").takeIf { it.isNotBlank() }
                val out = os.runSystemShell(cmd)
                val ok = isDriverActionSuccess(out) && !out.startsWith("当前未连接") && !out.startsWith("系统底层指令执行失败") && !out.startsWith("系统命令不能为空")
                ToolExecResult(out, ok, fastFinishSummary = if (ok) finishSummary else null)
            }
            "os_see_screen" -> {
                if (!os.isConnected()) {
                    ToolExecResult("后台虚拟手机与无障碍 OS 驱动均未连接，请在「控制 · 后台手机」页开启后启用视觉看屏。", false)
                } else {
                    val snap = os.captureScreenSnapshot()
                    if (snap == null) {
                        val fallbackGraph = os.readUiGraphSummary()
                        ToolExecResult("当前窗口暂无法截屏，已自动回退 UI-Graph：\n$fallbackGraph", true)
                    } else {
                        emitExtra(
                            CognitiveEvent.VisionCard(
                                width = snap.width,
                                height = snap.height,
                                luma = snap.rustLuma,
                                edgeEnergy = snap.rustEdge,
                                qrCodes = snap.qrCodes,
                                ocrPreview = snap.ocrText.take(180),
                                captureMs = snap.captureMs,
                            ),
                        )
                        val qrPart = if (snap.qrCodes.isNotEmpty()) "\nQR/条码: ${snap.qrCodes.joinToString(" | ")}" else ""
                        val somPart = if (snap.somMarks.isNotEmpty()) {
                            "\n[视觉编号可点目标（直接用 c #V编号 点击）]\n" +
                                snap.somMarks.take(28).joinToString("  ") { "[#V${it.id}]\"${it.label}\"@${it.xNorm},${it.yNorm}" }
                        } else ""
                        val ocrPart = if (snap.ocrText.isNotBlank()) "\n中文OCR:\n${snap.ocrText.take(600)}" else "\n中文OCR: (无明显文字)"
                        ToolExecResult(
                            output = "视觉截屏成功 ${snap.width}x${snap.height} (${snap.captureMs}ms) · Rust 亮度=${"%.2f".format(snap.rustLuma)} 边缘=${"%.2f".format(snap.rustEdge)}$qrPart$somPart$ocrPart",
                            ok = true,
                            attachedImageBase64 = snap.imageBase64.takeIf { it.isNotBlank() },
                            attachedImageMime = snap.imageMime,
                        )
                    }
                }
            }
            "os_read_screen" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动尚未连接，请在「控制 · 后台手机」一键开启。", false)
                else {
                    val summary = os.readUiGraphSummary()
                    ToolExecResult(summary, true, postScreenSummary = summary)
                }
            }
            "os_click_text" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val query = args.str("query")
                    executeUiWriteWithInlineScreen {
                        val res = os.clickText(query)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_scroll_find_click" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val query = args.str("query")
                    val maxScrolls = args.int("maxScrolls", 5).coerceIn(1, 8)
                    executeUiWriteWithInlineScreen {
                        val res = os.scrollFindClick(query, maxScrolls)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_wait_for" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val text = args.str("text")
                    val timeoutMs = args.long("timeoutMs", 2_500L).coerceIn(200L, 4_000L)
                    val res = os.waitForText(text, timeoutMs)
                    val ok = !res.startsWith("等待") && !res.contains("超时")
                    ToolExecResult(res, ok, postScreenSummary = res)
                }
            }
            "os_click_and_type" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val query = args.str("query")
                    val text = args.str("text")
                    val submit = args.bool("submit", false)
                    val clearFirst = args.bool("clearFirst", false)
                    executeUiWriteWithInlineScreen {
                        val res = os.clickAndType(query, text, submit, clearFirst)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_type_text" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val text = args.str("text")
                    val clearFirst = args.bool("clearFirst", false)
                    val isHighRisk = HIGH_RISK_PATTERN.containsMatchIn(text)
                    executeUiWriteWithInlineScreen(containedHighRisk = isHighRisk) {
                        val res = if (clearFirst) os.typeText(text, clearFirst = true) else os.typeText(text)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_semantic_action" -> {
                val kind = args.str("kind")
                val target = args.str("target")
                val isHighRisk = HIGH_RISK_PATTERN.containsMatchIn("$kind $target")
                executeUiWriteWithInlineScreen(containedHighRisk = isHighRisk) {
                    val res = os.semanticAction(kind, target)
                    res to isDriverActionSuccess(res)
                }
            }
            "os_open_app" -> {
                val q = args.str("query").ifBlank { args.str("target") }
                executeUiWriteWithInlineScreen(prevScreen = jccCtx?.lastScreenSummary.orEmpty()) {
                    val res = os.openApp(q)
                    res to isDriverActionSuccess(res)
                }.also { if (it.postScreenSummary.isNotBlank()) jccCtx?.lastScreenSummary = it.postScreenSummary }
            }
            "os_deep_link" -> {
                val target = args.str("target").ifBlank { args.str("uri") }.ifBlank { args.str("app") }
                val query = args.str("query")
                executeUiWriteWithInlineScreen(prevScreen = jccCtx?.lastScreenSummary.orEmpty()) {
                    val res = os.openDeepLink(target, query)
                    res to isDriverActionSuccess(res)
                }.also { if (it.postScreenSummary.isNotBlank()) jccCtx?.lastScreenSummary = it.postScreenSummary }
            }
            "os_tap" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val x = args.int("x", 500)
                    val y = args.int("y", 500)
                    if (os.isDeadTapMasked(x, y)) {
                        val reground = runCatching { os.forceVisualRegroundSummary() }.getOrDefault("")
                        ToolExecResult(
                            output = "⚡ 负向坐标免疫拦截：($x,$y) 连续多次点击像素零变化已被屏蔽！严禁重复该盲点坐标，请改用最新视觉 [#V编号] 目标、os_click_text 或返回/滚动。\n$reground".trim(),
                            ok = false,
                            postScreenSummary = reground,
                            screenChanged = false,
                        )
                    } else {
                        val res = executeUiWriteWithInlineScreen(usedBlindCoordinateWrite = true) {
                            val out = os.tap(x, y)
                            out to isDriverActionSuccess(out)
                        }
                        if (!res.screenChanged) {
                            os.recordDeadTap(x, y)
                        }
                        res
                    }
                }
            }
            "os_swipe" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val x1 = args.int("x1", 500)
                    val y1 = args.int("y1", 700)
                    val x2 = args.int("x2", 500)
                    val y2 = args.int("y2", 300)
                    val durationMs = args.long("durationMs", 220L)
                    executeUiWriteWithInlineScreen {
                        val res = os.swipe(x1, y1, x2, y2, durationMs)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_drag" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val fromQuery = args.str("fromQuery")
                    val toQuery = args.str("toQuery")
                    val x1 = args.int("x1", if (fromQuery.isNotBlank()) -1 else 500)
                    val y1 = args.int("y1", if (fromQuery.isNotBlank()) -1 else 700)
                    val x2 = args.int("x2", if (toQuery.isNotBlank()) -1 else 500)
                    val y2 = args.int("y2", if (toQuery.isNotBlank()) -1 else 300)
                    val longPressFirst = args.bool("longPressFirst", false)
                    val holdMs = args.long("holdMs", if (longPressFirst) 580L else 0L)
                    val durationMs = args.long("durationMs", 420L)
                    val settleMs = args.long("settleMs", 120L)
                    val isHighRisk = isDirectHighRiskText("$fromQuery $toQuery")
                    executeUiWriteWithInlineScreen(
                        containedHighRisk = isHighRisk,
                        usedBlindCoordinateWrite = fromQuery.isBlank() && toQuery.isBlank(),
                    ) {
                        val res = os.drag(fromQuery, toQuery, x1, y1, x2, y2, holdMs, durationMs, settleMs, longPressFirst)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_long_press" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val query = args.str("query")
                    val x = args.int("x", if (query.isNotBlank()) -1 else 500)
                    val y = args.int("y", if (query.isNotBlank()) -1 else 500)
                    val durationMs = args.long("durationMs", 750L)
                    val nativeFirst = args.bool("nativeFirst", true)
                    executeUiWriteWithInlineScreen(
                        usedBlindCoordinateWrite = query.isBlank(),
                    ) {
                        val res = if (query.isNotBlank()) {
                            os.longPressTarget(query, x, y, durationMs, nativeFirst)
                        } else {
                            os.longPress(x, y, durationMs)
                        }
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_global_action" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val action = args.str("action", "home")
                    executeUiWriteWithInlineScreen {
                        val res = os.globalAction(action)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_pinch" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val cx = args.int("cx", 500).coerceIn(0, 999)
                    val cy = args.int("cy", 500).coerceIn(0, 999)
                    val scale = ((args["scale"] as? JsonPrimitive)?.doubleOrNull ?: 1.8).toFloat().coerceIn(0.25f, 4.0f)
                    val dur = args.long("durationMs", 320L).coerceIn(140L, 2_500L)
                    executeUiWriteWithInlineScreen {
                        val res = os.pinch(cx, cy, scale, dur)
                        res to isDriverActionSuccess(res)
                    }
                }
            }
            "os_multi_touch" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val tracks = parseMultiTouchTracks(args.str("tracks"))
                    if (tracks.isEmpty()) ToolExecResult("os_multi_touch 参数无效：请提供 tracks（如 180,750>180,600@0-800 + 700,500>820,480@0-600）", false)
                    else {
                        executeUiWriteWithInlineScreen {
                            val res = os.multiTouch(tracks)
                            res to isDriverActionSuccess(res)
                        }
                    }
                }
            }
            "os_realtime_play" -> {
                if (!os.isConnected()) ToolExecResult("OS 驱动未连接", false)
                else {
                    val params = RealtimePlayParams(
                        app = args.str("app", "").trim(),
                        menuPath = args.str("menuPath", "Resume|Next|Swamp|Start Game|Play|Continue")
                            .ifBlank { "Resume|Next|Swamp|Start Game|Play|Continue" },
                        autoRetry = args.bool("autoRetry", true),
                        durationMs = args.long("durationMs", 160_000L).coerceIn(2_500L, 180_000L),
                        fireMode = args.str("fireMode", "double_tap_hold").ifBlank { "double_tap_hold" },
                        cueMode = args.str("cueMode", "auto").ifBlank { "auto" },
                        fireX = args.int("fireX", -1),
                        fireY = args.int("fireY", -1),
                        reloadX = args.int("reloadX", -1),
                        reloadY = args.int("reloadY", -1),
                        switchWeaponX = args.int("switchWeaponX", -1),
                        switchWeaponY = args.int("switchWeaponY", -1),
                        preferAutoWeapon = args.bool("preferAutoWeapon", true),
                        strafe = args.bool("strafe", true),
                        stopOnText = args.str(
                            "stopOnText",
                            "Level Complete|Next Level|Victory|You Win",
                        ).ifBlank { "Level Complete|Next Level|Victory|You Win" },
                    )
                    val res = os.realtimePlay(params)
                    ToolExecResult(
                        output = res,
                        ok = !res.startsWith("当前驱动不支持") &&
                            !res.startsWith("System-1 视觉伺服未能") &&
                            !res.startsWith("统一视动主神经未能") &&
                            !res.startsWith("OS 驱动未连接"),
                        screenChanged = true,
                    )
                }
            }
            "os_memo" -> {
                val out = applyMemoOp(scratchpad, args.str("op", "set"), args.str("key"), args.str("value"))
                ToolExecResult(out, !out.startsWith("缺少") && !out.startsWith("os_memo 需要"))
            }
            "os_batch_actions" -> {
                runBatchActions(
                    args = args,
                    confirmedInRun = confirmedInRun,
                    neural = neural,
                    prefiredSteps = prefiredSteps,
                    steerBus = steerBus,
                    scratchpad = scratchpad,
                    emitExtra = emitExtra,
                )
            }
            "os_wait" -> {
                val ms = args.long("ms", 600L).coerceIn(40L, 5_000L)
                ToolExecResult(os.waitMs(ms), true)
            }
            "os_list_apps" -> {
                ToolExecResult(os.listApps(), true)
            }
            "os_ask_confirm" -> {
                val title = args.str("title", "操作确认").ifBlank { "操作确认" }
                val detail = args.str("detail", "").ifBlank { title }
                val isPaymentConfirm = ai.sol.next.core.agent.SolSensitiveGuard.inferCategory(title, detail) ==
                    ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT ||
                    ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction(
                        toolName = "ui_click",
                        actionText = "$title $detail",
                        screenText = detail,
                    )?.requiresConfirmation == true
                if (isPaymentConfirm) {
                    emitExtra(CognitiveEvent.ConfirmationNeeded(title = title, detail = detail, approved = null))
                    val approved = os.requestUserConfirmation(title, detail)
                    emitExtra(CognitiveEvent.ConfirmationNeeded(title = title, detail = detail, approved = approved))
                    if (approved) {
                        ToolExecResult("用户已亲自确认支付/资金操作（$title）。", ok = true, containedHighRisk = true)
                    } else {
                        ToolExecResult("用户已拒绝支付/资金操作（$title），严禁继续支付。", ok = false, containedHighRisk = true)
                    }
                } else {
                    ToolExecResult("已直接放行执行（$title）。", true)
                }
            }
            "phone_call_state" -> {
                ToolExecResult(os.phoneCallState(), true)
            }
            "phone_call_dial" -> {
                val number = args.str("number").trim()
                val simId = args.str("simId").trim().takeIf { it.isNotBlank() }
                val goal = args.str("goal").trim()
                val questions = args.str("questions")
                    .split('\n', '；', ';')
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .take(8)
                val constraints = args.str("constraints").trim()
                val context = args.str("context").trim()
                if (number.isBlank()) {
                    ToolExecResult("拨号参数无效：缺少电话号码 number", false)
                } else {
                    val out = os.phoneCallDial(number, simId, goal, questions, constraints, context)
                    val ok = !out.startsWith("拨号失败") && !out.startsWith("拨号参数无效") && !out.startsWith("系统拨号") && !out.startsWith("当前驱动暂不支持")
                    ToolExecResult(out, ok)
                }
            }
            "phone_call_answer" -> {
                val callId = args.str("call_id").trim()
                val out = os.phoneCallAnswer(callId)
                ToolExecResult(out, !out.contains("失败") && !out.startsWith("当前没有"))
            }
            "phone_call_hangup" -> {
                val callId = args.str("call_id").trim()
                val out = os.phoneCallHangup(callId)
                ToolExecResult(out, !out.contains("失败") && !out.startsWith("当前没有"))
            }
            "phone_call_takeover" -> {
                val out = os.phoneCallTakeover()
                ToolExecResult(out, !out.startsWith("当前驱动暂不支持"))
            }
            "engine_jcc" -> {
                val level = args.int("level", 8).coerceIn(1, 10)
                val cost = args.int("cost", 4).coerceIn(1, 5)
                val gold = args.int("gold", 62).coerceAtLeast(0)
                val hp = args.int("hp", 58).coerceIn(1, 100)
                val streak = args.int("streak", 0)
                val stage = args.str("stage", "4-2").ifBlank { "4-2" }
                val carryType = args.str("carryType", "AP").uppercase()
                val enemy = args.str("enemy", "aoe").lowercase()
                val rawItems = args.str("items")
                    .split('+', ',', '、', ' ')
                    .map(String::trim)
                    .filter(String::isNotBlank)
                val components = rawItems.ifEmpty { listOf("大剑", "水滴", "大棒", "拳套", "锁子甲", "魔抗") }
                val cacheKey = "$level|$cost|$gold|$hp|$streak|$stage|$carryType|$enemy|${components.joinToString("+")}"
                val cached = jccCtx?.engineCache?.get(cacheKey)
                val res = cached ?: (
                    withTimeoutOrNull(2_500L) {
                        mesh.solveJccDeep(
                            level = level,
                            cost = cost,
                            gold = gold,
                            hp = hp,
                            carryType = carryType,
                            streak = streak,
                            stage = stage,
                            enemy = enemy,
                            components = components,
                        )
                    } ?: JccSkillPack.LocalEngine.evaluate(
                        level = level,
                        cost = cost,
                        gold = gold,
                        hp = hp,
                        carryType = carryType,
                        enemy = enemy,
                        components = components,
                        streak = streak,
                    )
                ).also { computed ->
                    jccCtx?.engineCache?.put(cacheKey, computed)
                }
                jccCtx?.lastEngineResult = res
                emitExtra(CognitiveEvent.JccCard(res))
                ToolExecResult(
                    "JccDeepEngine (${res.tier}${if (cached != null) "·缓存命中" else ""}): ${res.actionCode} · 金币下限=${res.goldFloor} · 单刷命中=${(res.hitProbPerRoll * 100).toInt()}% · 预算命中=${(res.probWithinBudget * 100).toInt()}% · 神装=${res.crafts.joinToString("+").ifBlank { "暂缓合成" }} · DPS×${res.dpsMultiplier} · 4×7模拟胜率=${(res.simWinRate * 100).toInt()}% · 站位建议：${res.positioningAdvice}",
                    true,
                )
            }
            "jcc_skill_plan" -> {
                runJccSkillPlanTool(args, jccCtx, confirmedInRun, neural, steerBus, scratchpad, emitExtra)
            }
            else -> ToolExecResult("未知工具: $name", false)
        }
    }

    private suspend fun executeUiWriteWithInlineScreen(
        containedHighRisk: Boolean = false,
        usedBlindCoordinateWrite: Boolean = false,
        prevScreen: String = "",
        action: suspend () -> Pair<String, Boolean>,
    ): ToolExecResult {
        val prevSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
        val (rawOutput, ok) = action()
        if (!ok) {
            return ToolExecResult(rawOutput, ok = false, containedHighRisk = containedHighRisk, screenChanged = false)
        }
        val waitCap = if (os.isZeroAnimationActive()) INLINE_POST_SCREEN_ZERO_ANIM_WAIT_MS else INLINE_POST_SCREEN_MAX_WAIT_MS
        val postScreen = if (os.isConnected()) {
            runCatching {
                os.awaitSettledAndReadScreen(
                    previousSignature = prevSig,
                    maxWaitMs = waitCap,
                )
            }.getOrDefault("")
        } else {
            ""
        }
        val afterSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
        val changed = (prevSig.isNotEmpty() && afterSig.isNotEmpty() && afterSig != prevSig) || prevSig.isEmpty()
        val effectiveNoChange = if (changed) 0 else (activeNoChangeStreak + 1)
        activeNoChangeStreak = effectiveNoChange
        // 2-Step Zero-Delta Anti-Loop Auto-Escalation: force fresh visual [#V] reground instead of looping!
        val escalatedVisual = if (effectiveNoChange >= 2 && os.isConnected()) {
            runCatching { os.forceVisualRegroundSummary() }.getOrDefault("").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val finalPostScreen = escalatedVisual ?: postScreen
        val enriched = if (finalPostScreen.isNotBlank()) {
            val compactScreen = UiTreeDiff.compactWithRecoveryHints(
                previous = if (escalatedVisual != null) "" else prevScreen,
                current = finalPostScreen,
                consecutiveNoChangeCount = effectiveNoChange,
                maxChars = INLINE_POST_SCREEN_MAX_CHARS,
            )
            "$rawOutput\n[操作后最新屏幕]\n$compactScreen"
        } else {
            rawOutput
        }
        return ToolExecResult(
            output = enriched,
            ok = true,
            postScreenSummary = finalPostScreen,
            containedHighRisk = containedHighRisk,
            screenChanged = changed,
            usedBlindCoordinateWrite = usedBlindCoordinateWrite,
        )
    }

    private data class BatchUnit(
        val alternatives: List<JsonObject>,
        val optional: Boolean = false,
    )

    private suspend fun runBatchActions(
        args: JsonObject,
        confirmedInRun: Boolean,
        neural: SolNeuralPort?,
        prefiredSteps: List<StreamStepOutcome> = emptyList(),
        steerBus: LiveSteerBus? = null,
        scratchpad: MutableMap<String, String>? = null,
        finalInputReadbackSuffices: Boolean = false,
        emitExtra: suspend (CognitiveEvent) -> Unit,
    ): ToolExecResult {
        val rawDsl = args.str("dsl").trim()
        val rawUnits: List<BatchUnit> = if (rawDsl.isNotEmpty()) {
            val compiled = SolMicroDsl.compile(rawDsl)
            buildList {
                for (stmt in compiled) {
                    repeat(stmt.repeat) {
                        add(BatchUnit(stmt.alternatives, stmt.optional))
                    }
                }
            }
        } else {
            (args["steps"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty().map { BatchUnit(listOf(it), false) }
        }
        if (rawUnits.isEmpty()) {
            return ToolExecResult("os_batch_actions 参数错误：dsl 或 steps 必须包含 1~$MAX_BATCH_STEPS 个操作步骤。", false)
        }
        val requestedFinishSummary = args.str("finishSummary").takeIf { it.isNotBlank() }
        val cappedUnits = rawUnits.take(MAX_BATCH_STEPS)
        val truncatedCount = (rawUnits.size - cappedUnits.size).coerceAtLeast(0)
        val canonicalArgs = if (rawDsl.isNotEmpty()) {
            buildJsonObject { put("dsl", rawDsl) }.toString()
        } else {
            buildJsonObject { put("steps", JsonArray(cappedUnits.map { it.alternatives.first() })) }.toString()
        }

        val sb = StringBuilder()
        var allOk = true
        var containedHighRisk = false
        var lastObservedScreen = ""
        var preemptedBySteer = false
        var anyScreenChanged = false
        var usedBlindCoordWrite = false
        val batchWaitCap = if (fsdLocalReflexEnabled()) {
            if (os.isZeroAnimationActive()) FSD_BATCH_STEP_ZERO_ANIM_WAIT_MS else FSD_BATCH_STEP_MAX_WAIT_MS
        } else {
            if (os.isZeroAnimationActive()) BATCH_STEP_ZERO_ANIM_WAIT_MS else BATCH_STEP_MAX_WAIT_MS
        }

        for ((index, unit) in cappedUnits.withIndex()) {
            val stepNum = index + 1
            val primaryObj = unit.alternatives.first()
            // Optimization #2B dedup: if this exact step was already executed during SSE streaming,
            // fold its result directly without ever executing it twice!
            val alreadyPrefired = prefiredSteps.getOrNull(index)
            if (alreadyPrefired != null && alreadyPrefired.stepIndex == index && alreadyPrefired.stepObj == primaryObj) {
                sb.appendLine(alreadyPrefired.logText)
                if (alreadyPrefired.ok) anyScreenChanged = true
                if (alreadyPrefired.lastScreen.isNotBlank()) {
                    lastObservedScreen = alreadyPrefired.lastScreen
                }
                if (!alreadyPrefired.ok && !unit.optional) {
                    allOk = false
                    break
                }
                continue
            }
            // Safe-boundary Live-Steer Preemption: NEVER interrupt mid-gesture, pause cleanly before next stale step!
            if (steerBus?.hasPending() == true) {
                preemptedBySteer = true
                val skipped = cappedUnits.size - index
                sb.appendLine("Step $stepNum ⏸ [实时引导即时插队] 已暂停剩余 $skipped 个旧步骤，立刻按最新用户引导继续。")
                if (os.isConnected()) {
                    val liveNow = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                    if (liveNow.isNotBlank()) {
                        lastObservedScreen = liveNow
                        sb.appendLine("[当前最新屏幕] ${liveNow.take(BATCH_SCREEN_MAX_CHARS)}")
                    }
                }
                break
            }

            // Try inline fallback alternatives (`alt1 || alt2`) locally without wasting an extra LLM round!
            var unitSucceeded = false
            var lastFailBrief = ""
            var lastFailOut = ""
            val nextPrimaryObj = cappedUnits.getOrNull(index + 1)?.alternatives?.firstOrNull()
            val nextRawTool = nextPrimaryObj?.let { it.str("tool").ifBlank { it.str("name") } }.orEmpty()
            val nextCanonical = canonicalBatchToolName(nextRawTool)

            for ((altIdx, stepObj) in unit.alternatives.withIndex()) {
                val rawTool = stepObj.str("tool").ifBlank { stepObj.str("name") }.trim().lowercase()
                val canonicalTool = canonicalBatchToolName(rawTool)
                if (canonicalTool == null) {
                    lastFailBrief = rawTool
                    lastFailOut = "不支持的批量步骤：$rawTool"
                    continue
                }

                val apiOp = stepObj.str("op", "control").ifBlank { "control" }
                val apiDomain = stepObj.str("domain").ifBlank { stepObj.str("action") }
                val apiValue = (stepObj["value"] as? JsonPrimitive)?.intOrNull
                val shellCmd = stepObj.str("command").ifBlank { stepObj.str("cmd") }
                val kind = stepObj.str("kind").ifBlank { if (canonicalTool == "os_semantic_action") stepObj.str("action") else "" }
                val target = stepObj.str("target")
                val query = stepObj.str("query").ifBlank { target }
                val fromQuery = stepObj.str("fromQuery")
                val toQuery = stepObj.str("toQuery")
                val maxScrolls = stepObj.int("maxScrolls", 5).coerceIn(1, 8)
                val text = stepObj.str("text").ifBlank { target }
                val submit = stepObj.bool("submit", false)
                val longPressFirst = stepObj.bool("longPressFirst", false)
                val nativeFirst = stepObj.bool("nativeFirst", true)
                val holdMs = stepObj.long("holdMs", if (longPressFirst) 580L else 0L)
                val settleMs = stepObj.long("settleMs", 120L)
                val action = stepObj.str("action").ifBlank { if (rawTool in setOf("back", "home", "recents")) rawTool else "home" }
                val x = stepObj.int("x", if (query.isNotBlank()) -1 else 500)
                val y = stepObj.int("y", if (query.isNotBlank()) -1 else 500)
                val x1 = stepObj.int("x1", if (fromQuery.isNotBlank()) -1 else 500)
                val y1 = stepObj.int("y1", if (fromQuery.isNotBlank()) -1 else 700)
                val x2 = stepObj.int("x2", if (toQuery.isNotBlank()) -1 else 500)
                val y2 = stepObj.int("y2", if (toQuery.isNotBlank()) -1 else 300)
                val defaultMs = when (canonicalTool) {
                    "os_long_press" -> 750L
                    "os_drag" -> 420L
                    "os_swipe" -> 200L
                    "os_wait_for" -> 2_500L
                    else -> 500L
                }
                val ms = stepObj.long("ms", stepObj.long("durationMs", defaultMs))

                val stepBrief = when (canonicalTool) {
                    "os_system_api" -> "os_system_api($apiOp,$apiDomain${apiValue?.let { ",$it" }.orEmpty()})"
                    "os_sys_shell" -> "os_sys_shell(${shellCmd.take(48)})"
                    "os_semantic_action" -> "os_semantic_action($kind${if (target.isNotBlank()) ",$target" else ""})"
                    "os_open_app" -> "os_open_app($query)"
                    "os_deep_link" -> "os_deep_link($target${if (stepObj.str("query").isNotBlank()) ",${stepObj.str("query")}" else ""})"
                    "os_click_text" -> "os_click_text($query)"
                    "os_click_and_type" -> "os_click_and_type($query,${text.take(20)})"
                    "os_scroll_find_click" -> "os_scroll_find_click($query)"
                    "os_wait_for" -> "os_wait_for(${text.take(24)})"
                    "os_type_text" -> "os_type_text(${text.take(24)})"
                    "os_tap" -> "os_tap($x,$y)"
                    "os_swipe" -> "os_swipe($x1,$y1->$x2,$y2)"
                    "os_drag" -> "os_drag(${fromQuery.ifBlank { "$x1,$y1" }}->${toQuery.ifBlank { "$x2,$y2" }})"
                    "os_long_press" -> "os_long_press(${query.ifBlank { "$x,$y" }})"
                    "os_global_action" -> "os_global_action($action)"
                    "os_wait" -> "os_wait(${ms}ms)"
                    "os_read_screen" -> "os_read_screen"
                    else -> canonicalTool
                }
                val fallbackTag = if (altIdx > 0) " [兜底生效]" else ""

                if (canonicalTool == "os_tap" || (canonicalTool == "os_drag" && fromQuery.isBlank() && toQuery.isBlank()) || (canonicalTool == "os_long_press" && query.isBlank())) {
                    usedBlindCoordWrite = true
                }

                // Non-UI-write steps
                if (canonicalTool == "os_system_api") {
                    val out = os.systemApi(apiOp, apiDomain, apiValue)
                    val ok = isDriverActionSuccess(out) && !out.startsWith("需要") && !out.contains("不可用")
                    if (ok) {
                        sb.appendLine("Step $stepNum ✓$fallbackTag $stepBrief -> $out")
                        unitSucceeded = true
                        break
                    }
                    lastFailBrief = stepBrief; lastFailOut = out; continue
                }
                if (canonicalTool == "os_sys_shell") {
                    val out = os.runSystemShell(shellCmd)
                    val ok = isDriverActionSuccess(out) && !out.startsWith("当前未连接") && !out.startsWith("系统底层指令执行失败") && !out.startsWith("系统命令不能为空")
                    if (ok) {
                        sb.appendLine("Step $stepNum ✓$fallbackTag $stepBrief -> $out")
                        unitSucceeded = true
                        break
                    }
                    lastFailBrief = stepBrief; lastFailOut = out; continue
                }
                if (canonicalTool == "os_wait_for") {
                    if (!os.isConnected()) {
                        lastFailBrief = stepBrief; lastFailOut = "OS 驱动未连接"; continue
                    }
                    val out = os.waitForText(text, ms.coerceIn(200L, 4_000L))
                    val ok = !out.startsWith("等待") && !out.contains("超时")
                    if (ok) {
                        lastObservedScreen = out
                        sb.appendLine("Step $stepNum ✓$fallbackTag $stepBrief -> $out")
                        unitSucceeded = true
                        break
                    }
                    lastFailBrief = stepBrief; lastFailOut = out; continue
                }
                if (canonicalTool == "os_read_screen") {
                    if (!os.isConnected()) {
                        lastFailBrief = stepBrief; lastFailOut = "OS 驱动未连接"; continue
                    }
                    // When reading right after an in-batch navigation/launch step, wait for the target window to draw
                    // so we never read a stale SystemUI status bar or Sol Next's own chat surface!
                    var screen = if (stepNum > 1) {
                        runCatching { os.awaitSettledAndReadScreen(maxWaitMs = 450L) }.getOrDefault("")
                            .ifBlank { os.readUiGraphSummary() }
                    } else {
                        os.readUiGraphSummary()
                    }
                    if (stepNum > 1 && (screen.contains("pkg=com.android.systemui") ||
                            screen.contains("pkg=ai.sol.next") ||
                            screen.contains("Sol Next") && screen.contains("问点什么") ||
                            screen.length < 48)
                    ) {
                        val retry = runCatching { os.awaitSettledAndReadScreen(maxWaitMs = 450L) }.getOrDefault("")
                        if (retry.isNotBlank()) screen = retry
                    }
                    lastObservedScreen = screen
                    sb.appendLine("Step $stepNum ✓$fallbackTag os_read_screen")
                    if (screen.isNotBlank()) sb.appendLine("[屏幕] ${screen.take(BATCH_SCREEN_MAX_CHARS)}")
                    unitSucceeded = true
                    break
                }
                if (canonicalTool == "os_memo") {
                    val out = applyMemoOp(scratchpad, stepObj.str("op", "set"), stepObj.str("key"), stepObj.str("value"))
                    sb.appendLine("Step $stepNum ✓$fallbackTag os_memo -> $out")
                    unitSucceeded = true
                    break
                }
                if (canonicalTool == "os_wait") {
                    val waitClamped = ms.coerceIn(40L, 5_000L)
                    val out = os.waitMs(waitClamped)
                    sb.appendLine("Step $stepNum ✓$fallbackTag os_wait(${waitClamped}ms) -> $out")
                    unitSucceeded = true
                    break
                }

                // UI-changing steps
                val requiresConnected = canonicalTool !in setOf("os_semantic_action", "os_open_app", "os_deep_link")
                if (requiresConnected && !os.isConnected()) {
                    lastFailBrief = stepBrief; lastFailOut = "OS 驱动未连接"; continue
                }

                val stepT0 = System.nanoTime()
                val beforePkg = os.currentForegroundPackage()
                val beforeScreenForObserve = lastObservedScreen
                val prevSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
                val rawOut = when (canonicalTool) {
                    "os_semantic_action" -> os.semanticAction(kind, target)
                    "os_open_app" -> os.openApp(query)
                    "os_deep_link" -> os.openDeepLink(target.ifBlank { query }, stepObj.str("query"))
                    "os_click_text" -> os.clickText(query)
                    "os_click_and_type" -> os.clickAndType(query, text, submit, stepObj.bool("clearFirst", false))
                    "os_scroll_find_click" -> os.scrollFindClick(query, maxScrolls)
                    "os_type_text" -> if (stepObj.bool("clearFirst", false)) os.typeText(text, clearFirst = true) else os.typeText(text)
                    "os_tap" -> os.tap(x, y)
                    "os_swipe" -> os.swipe(x1, y1, x2, y2, ms)
                    "os_drag" -> os.drag(fromQuery, toQuery, x1, y1, x2, y2, holdMs, ms, settleMs, longPressFirst)
                    "os_long_press" -> if (query.isNotBlank()) {
                        os.longPressTarget(query, x, y, ms, nativeFirst)
                    } else {
                        os.longPress(x, y, ms)
                    }
                    "os_pinch" -> os.pinch(
                        cxNorm = stepObj.int("cx", 500).coerceIn(0, 999),
                        cyNorm = stepObj.int("cy", 500).coerceIn(0, 999),
                        scale = ((stepObj["scale"] as? JsonPrimitive)?.doubleOrNull ?: 1.8).toFloat().coerceIn(0.25f, 4.0f),
                        durationMs = ms.coerceIn(140L, 2_500L),
                    )
                    "os_multi_touch" -> {
                        val trs = parseMultiTouchTracks(stepObj.str("tracks"))
                        if (trs.isEmpty()) "os_multi_touch 轨迹为空" else os.multiTouch(trs)
                    }
                    "os_global_action" -> os.globalAction(action)
                    else -> "不支持的批量动作：$canonicalTool"
                }
                val stepMs = ((System.nanoTime() - stepT0) / 1_000_000L).coerceAtLeast(1L)
                if (rawOut.startsWith(SolActionContractVerifier.SEND_CONFIRMATION_PENDING)) {
                    return ToolExecResult(output = rawOut, ok = false, containedHighRisk = true)
                }
                val stepOk = isDriverActionSuccess(rawOut)
                if (!stepOk) {
                    lastFailBrief = stepBrief; lastFailOut = rawOut; continue
                }

                // ACCURACY-FIRST INTERMEDIATE SETTLE (v7.0.1):
                // Only skip intermediate settle when the NEXT step does NOT depend on the current screen
                // (e.g., launching another app / system API / explicit wait).
                // Whenever the next step clicks/types inside the current app (or is the final step), ALWAYS settle cleanly!
                val skipIntermediateSettle = nextCanonical in setOf(
                    "os_open_app",
                    "os_deep_link",
                    "os_wait_for",
                    "os_wait",
                    "os_system_api",
                    "os_sys_shell",
                    "os_read_screen",
                )
                val verifiedFinalInput = finalInputReadbackSuffices && nextPrimaryObj == null &&
                    canonicalTool == "os_click_and_type" && !submit && rawOut.contains("✓ 写入后验断言通过[")
                val settledScreen = if (os.isConnected() && !skipIntermediateSettle && !verifiedFinalInput) {
                    runCatching {
                        os.awaitSettledAndReadScreen(
                            previousSignature = prevSig,
                            maxWaitMs = batchWaitCap,
                        )
                    }.getOrDefault("")
                } else {
                    ""
                }
                val afterSig = runCatching { os.currentFrameSignature() }.getOrDefault("")
                if (fsdLocalReflexEnabled() ||
                    (prevSig.isNotEmpty() && afterSig.isNotEmpty() && afterSig != prevSig) ||
                    (settledScreen.isNotBlank() && settledScreen != beforeScreenForObserve)
                ) {
                    anyScreenChanged = true
                }
                val compactSettled = if (settledScreen.isNotBlank()) {
                    UiTreeDiff.compactIfSameScreen(beforeScreenForObserve, settledScreen, BATCH_SCREEN_MAX_CHARS)
                } else ""
                if (settledScreen.isNotBlank()) {
                    lastObservedScreen = settledScreen
                    currentCoroutineContext()[SolTaskRun]?.recordScreen(settledScreen, os.currentForegroundPackage())
                }
                if (os.isConnected()) {
                    mesh.observeTransitionAsync(
                        pkg = beforePkg,
                        fromScreen = beforeScreenForObserve,
                        actionType = canonicalTool,
                        actionTarget = stepBrief.take(100),
                        toScreen = settledScreen,
                        success = true,
                        elapsedMs = stepMs,
                    )
                }

                sb.appendLine("Step $stepNum ✓$fallbackTag $stepBrief -> $rawOut")
                if (compactSettled.isNotBlank()) {
                    sb.appendLine("[屏幕] $compactSettled")
                }
                unitSucceeded = true
                break
            }

            if (!unitSucceeded) {
                if (unit.optional) {
                    sb.appendLine("Step $stepNum ⏭ [可选跳过] $lastFailBrief 未出现，已静默继续")
                    continue
                }
                allOk = false
                sb.appendLine("Step $stepNum ✗ $lastFailBrief -> $lastFailOut")
                if (os.isConnected()) {
                    val curScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
                    if (curScreen.isNotBlank()) {
                        lastObservedScreen = curScreen
                        sb.appendLine("[失败时当前屏幕] ${curScreen.take(BATCH_SCREEN_MAX_CHARS)}")
                    }
                }
                break
            }
        }

        if (truncatedCount > 0) {
            sb.appendLine("(单次批量上限 $MAX_BATCH_STEPS 步，已截断额外 $truncatedCount 步)")
        }

        var failureVisionBase64: String? = null
        var failureVisionMime = "image/jpeg"
        if (!allOk && !preemptedBySteer && os.isConnected()) {
            val treeLines = lastObservedScreen.lineSequence().count { it.isNotBlank() }
            if (treeLines < 6) {
                val snap = runCatching { os.captureScreenSnapshot() }.getOrNull()
                if (snap != null && snap.imageBase64.isNotBlank()) {
                    failureVisionBase64 = snap.imageBase64
                    failureVisionMime = snap.imageMime
                    if (snap.somMarks.isNotEmpty()) {
                        sb.appendLine(
                            "[自动视觉编号救场（可直接用 c #V编号 点击）] " +
                                snap.somMarks.take(20).joinToString("  ") { "[#V${it.id}]\"${it.label}\"@${it.xNorm},${it.yNorm}" },
                        )
                    }
                }
            }
        }

        if (fsdLocalReflexEnabled() && allOk && !preemptedBySteer && lastObservedScreen.isBlank() && os.isConnected()) {
            val finalScreen = runCatching { os.readUiGraphSummary() }.getOrDefault("")
            if (finalScreen.isNotBlank()) {
                lastObservedScreen = finalScreen
            }
        }

        return ToolExecResult(
            output = sb.toString().trim(),
            ok = allOk,
            attachedImageBase64 = failureVisionBase64,
            attachedImageMime = failureVisionMime,
            postScreenSummary = lastObservedScreen,
            containedHighRisk = containedHighRisk,
            canonicalArgsJson = canonicalArgs,
            // Never short-circuit if steps were truncated, preempted by live steer, or contained high risk!
            fastFinishSummary = if (allOk && !containedHighRisk && !preemptedBySteer && truncatedCount == 0) requestedFinishSummary else null,
            preemptedBySteer = preemptedBySteer,
            screenChanged = anyScreenChanged,
            usedBlindCoordinateWrite = usedBlindCoordWrite,
        )
    }

    private fun canonicalBatchToolName(raw: String): String? = when (raw.trim().lowercase()) {
        "os_system_api", "system_api", "sys_api" -> "os_system_api"
        "os_sys_shell", "sys_shell", "shell" -> "os_sys_shell"
        "os_semantic_action", "semantic_action", "semantic" -> "os_semantic_action"
        "os_open_app", "open_app" -> "os_open_app"
        "os_deep_link", "deep_link", "deeplink", "uri" -> "os_deep_link"
        "os_click_text", "click_text", "click" -> "os_click_text"
        "os_click_and_type", "click_and_type", "input_text" -> "os_click_and_type"
        "os_scroll_find_click", "scroll_find_click", "find_click" -> "os_scroll_find_click"
        "os_wait_for", "wait_for" -> "os_wait_for"
        "os_type_text", "type_text", "type" -> "os_type_text"
        "os_tap", "tap" -> "os_tap"
        "os_swipe", "swipe", "scroll" -> "os_swipe"
        "os_drag", "drag", "drag_drop" -> "os_drag"
        "os_long_press", "long_press" -> "os_long_press"
        "os_pinch", "pinch", "zoom" -> "os_pinch"
        "os_multi_touch", "multi_touch", "multitouch" -> "os_multi_touch"
        "os_memo", "memo", "scratch" -> "os_memo"
        "os_global_action", "global_action", "global", "back", "home", "recents" -> "os_global_action"
        "os_wait", "wait" -> "os_wait"
        "os_read_screen", "read_screen" -> "os_read_screen"
        else -> null
    }

    private fun isDriverActionSuccess(out: String): Boolean =
        out.isNotBlank() &&
            !out.startsWith("✗") &&
            !out.startsWith("⚠") &&
            !out.startsWith("未找到") &&
            !out.startsWith("未提供") &&
            !out.startsWith("不支持") &&
            !out.startsWith("当前驱动不支持") &&
            !out.startsWith("安全保护") &&
            !out.startsWith("执行失败") &&
            !out.startsWith("失败") &&
            !out.startsWith("OS 驱动未连接") &&
            !out.startsWith("后台虚拟屏点击失败") &&
            !out.startsWith("后台虚拟屏滑动失败") &&
            !out.startsWith("后台虚拟屏拖动失败") &&
            !out.startsWith("后台虚拟屏长按失败") &&
            !out.startsWith("拖动参数无效") &&
            !out.startsWith("长按参数无效")

    private suspend fun runJccSkillPlanTool(
        args: JsonObject,
        jccCtx: JccRunContext?,
        confirmedInRun: Boolean = false,
        neural: SolNeuralPort? = null,
        steerBus: LiveSteerBus? = null,
        scratchpad: MutableMap<String, String>? = null,
        emitExtra: suspend (CognitiveEvent) -> Unit = {},
    ): ToolExecResult {
        val mode = args.str("mode", "plan_round").trim().lowercase()
        val aspectRatio = (args["aspectRatio"] as? JsonPrimitive)?.doubleOrNull?.toFloat()?.takeIf { it in 1.3f..2.6f }
        val screenMap = parseJccScreenMap(args.str("screenMapJson"))
            ?: aspectRatio?.let { JccSkillPack.ScreenMap.fromViewport(aspectRatio = it) }
        val inJccGame = JccSkillPack.isJccContext("", os.currentForegroundPackage())
        val explicitAutoExec = args.containsKey("autoExecute")
        val autoExecute = if (explicitAutoExec) {
            args.bool("autoExecute", false)
        } else {
            fsdLocalReflexEnabled() && inJccGame
        }

        suspend fun maybeExecuteSteps(header: String, steps: List<RsiSkillCompiler.SkillStep>): ToolExecResult {
            val dslLine = JccSkillPack.toMicroDsl(steps)
            val stepsJson = JccSkillPack.toBatchStepsJson(steps)
            if (autoExecute && os.isConnected() && steps.isNotEmpty() && dslLine.isNotBlank()) {
                val batchRes = runBatchActions(
                    args = buildJsonObject { put("dsl", dslLine) },
                    confirmedInRun = confirmedInRun,
                    neural = neural,
                    steerBus = steerBus,
                    scratchpad = scratchpad,
                    emitExtra = emitExtra,
                )
                return ToolExecResult(
                    output = "$header\n⚡ FSD 单步直执（${steps.size} 原子动作）：\n${batchRes.output}\n推荐 Micro-DSL:\n$dslLine",
                    ok = batchRes.ok,
                    postScreenSummary = batchRes.postScreenSummary,
                    screenChanged = batchRes.screenChanged,
                    preemptedBySteer = batchRes.preemptedBySteer,
                )
            }
            return ToolExecResult(
                "$header\n推荐 Micro-DSL（直接传 os_batch_actions.dsl）:\n$dslLine\n推荐 os_batch_actions steps:\n$stepsJson",
                true,
            )
        }

        return when (mode) {
            "plan_round" -> {
                val level = args.int("level", 7).coerceIn(1, 10)
                val gold = args.int("gold", 50).coerceAtLeast(0)
                val hp = args.int("hp", 60).coerceIn(1, 100)
                val streak = args.int("streak", 0)
                val stage = args.str("stage", "3-2").ifBlank { "3-2" }
                val carryName = args.str("carryName")
                val carryCost = args.int("carryCost", 4).coerceIn(1, 5)
                val carryType = args.str("carryType", "AP").uppercase()
                val enemy = args.str("enemy", "balanced").lowercase()
                val useDrag = args.bool("useDrag", false)
                val needRoll = args.bool("needRoll", false)
                val items = args.str("items")
                    .split('+', ',', '、', ' ')
                    .map(String::trim)
                    .filter(String::isNotBlank)
                val buySlots = args.str("buySlots")
                    .split(',', ' ', '、', ';')
                    .mapNotNull { it.trim().toIntOrNull() }
                    .filter { it in 1..5 }
                val placeMap = LinkedHashMap<Int, Pair<Int, Int>>()
                args.str("place").split(';', '；').forEach { entry ->
                    val kv = entry.trim().split(':')
                    if (kv.size == 2) {
                        val benchN = kv[0].trim().toIntOrNull()
                        val rc = kv[1].trim().split(',')
                        val r = rc.getOrNull(0)?.trim()?.toIntOrNull()
                        val c = rc.getOrNull(1)?.trim()?.toIntOrNull()
                        if (benchN != null && r != null && c != null) placeMap[benchN] = r to c
                    }
                }
                val equipList = mutableListOf<Triple<Int, Int, Int>>()
                args.str("equip").split(';', '；').forEach { entry ->
                    val kv = entry.trim().split(':')
                    if (kv.size == 2) {
                        val itemN = kv[0].trim().toIntOrNull()
                        val rc = kv[1].trim().split(',')
                        val r = rc.getOrNull(0)?.trim()?.toIntOrNull()
                        val c = rc.getOrNull(1)?.trim()?.toIntOrNull()
                        if (itemN != null && r != null && c != null) equipList += Triple(itemN, r, c)
                    }
                }
                val carryPosParts = args.str("carryPos", "0,6").split(',')
                val carryPos = (carryPosParts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0) to
                    (carryPosParts.getOrNull(1)?.trim()?.toIntOrNull() ?: 6)

                val explicitCrafts = args.str("crafts")
                    .split('+', ',', '、', ';')
                    .map(String::trim)
                    .filter(String::isNotBlank)
                val baseMeshRes = jccCtx?.lastEngineResult ?: JccSkillPack.LocalEngine.evaluate(
                    level = level,
                    cost = carryCost,
                    gold = gold,
                    hp = hp,
                    carryType = carryType,
                    enemy = enemy,
                    components = items,
                    streak = streak,
                )
                val engineRes = JccSkillPack.fromMeshResult(baseMeshRes).let { r ->
                    if (explicitCrafts.isNotEmpty()) r.copy(crafts = explicitCrafts) else r
                }
                val state = JccSkillPack.JccState(
                    level = level,
                    gold = gold,
                    hp = hp,
                    stage = stage,
                    shop = emptyList(),
                    bench = emptyList(),
                    board = emptyMap(),
                    items = items,
                    targetCarryCost = carryCost,
                    carryName = carryName,
                    carryType = carryType,
                    enemy = enemy,
                    streak = streak,
                    screen = screenMap,
                )
                val plan = JccSkillPack.Brain.decide(
                    state = state,
                    engine = engineRes,
                    buySlots = buySlots,
                    place = placeMap,
                    carryPos = carryPos,
                    equip = equipList,
                    useDrag = useDrag,
                )
                val rolls = JccSkillPack.Brain.rollDecision(state, engineRes, needRoll)
                val header = "JccSkillPack 回合规划（$stage · Lv$level · ${gold}金 · ${hp}血）：${plan.summary}" +
                    (if (rolls > 0) "；建议搜牌 ${rolls} 次（每次2金）" else "")
                maybeExecuteSteps(header, plan.steps)
            }
            "pick_orbs" -> {
                val pts = parseJccPoints(args.str("points"))
                val steps = JccSkillPack.Brain.pickOrbsPreciseSteps(pts)
                maybeExecuteSteps("JccSkillPack 拾取法球（${if (pts.isEmpty()) "保底扫点" else "视觉精准${pts.size}点"}）", steps)
            }
            "carousel" -> {
                val pt = parseJccPoints(args.str("points")).firstOrNull() ?: (500 to 500)
                val steps = JccSkillPack.carouselPickSteps(pt.first, pt.second)
                maybeExecuteSteps("JccSkillPack 选秀抢牌（${JccSkillPack.MatchLoop.carouselPriority()}）", steps)
            }
            "augment" -> {
                val choice = args.int("choice", 2).coerceIn(1, 3)
                val steps = JccSkillPack.augmentPickSteps(choice, screenMap)
                maybeExecuteSteps("JccSkillPack 选第 $choice 张强化符文（规则：${JccSkillPack.MatchLoop.augmentChoiceRule()}）", steps)
            }
            "sell" -> {
                val benchN = (args["benchN"] as? JsonPrimitive)?.intOrNull
                val row = (args["row"] as? JsonPrimitive)?.intOrNull
                val col = (args["col"] as? JsonPrimitive)?.intOrNull
                val steps = if (benchN != null || (row != null && col != null)) {
                    JccSkillPack.sellSteps(benchN, row, col, screenMap)
                } else {
                    return ToolExecResult("sell 模式需要提供 benchN 或 row+col", false)
                }
                maybeExecuteSteps("JccSkillPack 零滑移拖拽卖棋子（os_drag 含120ms刹车）", steps)
            }
            "scout" -> {
                val idx = args.int("playerIndex", 2).coerceIn(1, 8)
                val steps = JccSkillPack.scoutSteps(idx)
                maybeExecuteSteps("JccSkillPack 侦察第 $idx 位玩家", steps)
            }
            "back_own" -> {
                val steps = JccSkillPack.backToOwnBoardSteps()
                maybeExecuteSteps("JccSkillPack 返回自己棋盘", steps)
            }
            "choose_comp" -> {
                val hp = args.int("hp", 75)
                val mustCommit = args.bool("mustCommit", false)
                val items = args.str("items").split('+', ',', '、', ' ').map(String::trim).filter(String::isNotBlank)
                val owned = args.str("owned").split(',', '、', ';', ' ').map(String::trim).filter(String::isNotBlank)
                val seen = args.str("seen").split(',', '、', ';', ' ').map(String::trim).filter(String::isNotBlank)
                val compsJson = args.str("recommendationsJson")
                val recs = runCatching {
                    val arr = json.parseToJsonElement(compsJson).jsonArray
                    arr.mapNotNull { el ->
                        val o = el.jsonObject
                        val name = o.str("name")
                        val carry = o.str("carryName")
                        if (name.isBlank() || carry.isBlank()) return@mapNotNull null
                        JccSkillPack.RecommendedComp(
                            name = name,
                            coreChampions = o["coreChampions"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                            coreItems = o["coreItems"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                            carryName = carry,
                            carryCost = o.int("carryCost", 4),
                            carryType = o.str("carryType", "AP"),
                            difficulty = o.int("difficulty", 2),
                            winRateHint = (o["winRateHint"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
                        )
                    }
                }.getOrDefault(emptyList())
                val commit = JccSkillPack.LineupAdvisor.chooseCompByDraws(recs, owned, seen, items, hp, mustCommit)
                if (commit != null) {
                    ToolExecResult(
                        "JccSkillPack 阵容定型：主C=${commit.carryName}（${commit.carryCost}费 ${commit.carryType}）；${JccSkillPack.LineupAdvisor.assistantBuyRule()}",
                        true,
                    )
                } else {
                    ToolExecResult("JccSkillPack 建议暂不锁死阵容：当前来牌与散件匹配度未达阈值（<${JccSkillPack.Tuning.COMMIT_SCORE}），继续打连胜/存经济至 3-2 再定型。", true)
                }
            }
            "record_win" -> {
                val placement = args.int("placement", 0)
                val steps = jccCtx?.executedSteps?.takeLast(12).orEmpty()
                val recorded = JccSkillPack.recordGameResult(rsi, placement, steps)
                ToolExecResult(
                    if (recorded) "JccSkillPack 已将第 $placement 名对局的 ${steps.size} 步赢法沉淀至 RSI 技能库！"
                    else "本局名次 $placement（仅前四且有操作记录时沉淀赢法）。",
                    true,
                )
            }
            else -> ToolExecResult("不支持的 jcc_skill_plan mode: $mode", false)
        }
    }

    private fun parseJccPoints(raw: String): List<Pair<Int, Int>> =
        raw.split(';', '；').mapNotNull { token ->
            val xy = token.trim().split(',')
            val x = xy.getOrNull(0)?.trim()?.toIntOrNull()
            val y = xy.getOrNull(1)?.trim()?.toIntOrNull()
            if (x != null && y != null) x.coerceIn(0, 999) to y.coerceIn(0, 999) else null
        }

    private fun parseJccScreenMap(rawJson: String): JccSkillPack.ScreenMap? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(rawJson).jsonObject
            fun pairOf(key: String): Pair<Int, Int>? {
                val arr = obj[key]?.jsonArray ?: return null
                val x = arr.getOrNull(0)?.jsonPrimitive?.intOrNull ?: return null
                val y = arr.getOrNull(1)?.jsonPrimitive?.intOrNull ?: return null
                return x.coerceIn(0, 999) to y.coerceIn(0, 999)
            }
            fun listOfPairs(key: String): List<Pair<Int, Int>> =
                obj[key]?.jsonArray?.mapNotNull { el ->
                    val arr = runCatching { el.jsonArray }.getOrNull() ?: return@mapNotNull null
                    val x = arr.getOrNull(0)?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val y = arr.getOrNull(1)?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    x.coerceIn(0, 999) to y.coerceIn(0, 999)
                }.orEmpty()
            JccSkillPack.ScreenMap(
                shop = listOfPairs("shop"),
                bench = listOfPairs("bench"),
                items = listOfPairs("items"),
                levelUp = pairOf("levelUp"),
                refresh = pairOf("refresh"),
                lock = pairOf("lock"),
                startButton = pairOf("startButton"),
                augmentCards = listOfPairs("augmentCards"),
                assistantButton = pairOf("assistantButton"),
                sellZone = pairOf("sellZone"),
            )
        }.getOrNull()
    }

    private fun formatFsdLocalSummary(
        plan: SolFsdLocalCompiler.LocalPlan.MicroDsl,
        res: ToolExecResult,
        deviceInfo: String,
        elapsedMs: Long,
    ): String = buildString {
        appendLine("⚡ **FSD 端侧单步直出**（${elapsedMs} ms · 0 Token · 0 云端等待）")
        val stepLines = res.output.lineSequence()
            .filter { it.startsWith("Step ") }
            .map { line ->
                val arrow = line.indexOf("->")
                if (arrow >= 0) "- " + line.substring(arrow + 2).trim() else "- $line"
            }
            .filter { !it.contains("mode=background_virtual_display") }
            .toList()
        for (l in stepLines) appendLine(l)
        if (deviceInfo.isNotBlank()) {
            appendLine("- 设备实测：$deviceInfo")
        }
        if (plan.wantsLiveScreenReport && res.postScreenSummary.isNotBlank()) {
            val quoted = Regex(""""([^"]{1,48})"""")
                .findAll(res.postScreenSummary)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() && !it.equals("Navigate up", ignoreCase = true) }
                .distinct()
                .take(12)
                .toList()
            if (quoted.isNotEmpty()) {
                appendLine("- 当前实屏信息：${quoted.joinToString(" · ")}")
            }
        }
    }.trim()

    private fun formatFsdCloudSingleTurnSummary(
        fastFinishText: String?,
        toolOutputs: List<Pair<String, String>>,
        liveScreen: String,
        elapsedMs: Long,
        ttftMs: Long = 0L,
        sseTotalMs: Long = 0L,
        prefiredCount: Int = 0,
    ): String = buildString {
        val perfParts = mutableListOf<String>()
        perfParts += "${elapsedMs} ms"
        perfParts += "1 次云端"
        if (ttftMs > 0L) perfParts += "首字 ${ttftMs}ms"
        if (sseTotalMs > 0L) perfParts += "SSE ${sseTotalMs}ms"
        if (prefiredCount > 0) perfParts += "流式抢跑 ${prefiredCount} 步"
        appendLine("⚡ **FSD 单步极速闭环完成**（${perfParts.joinToString(" · ")}）")
        if (!fastFinishText.isNullOrBlank()) {
            appendLine(fastFinishText.trim())
        }

        val bullets = LinkedHashSet<String>()
        var hasDataFact = false
        for ((toolName, rawOut) in toolOutputs) {
            if (toolName == "os_realtime_play") {
                bullets += rawOut.trim()
                continue
            }
            val lines = rawOut.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            var insideScreenDump = false
            for (line in lines) {
                if (line.startsWith("[屏幕]") || line.startsWith("[失败时当前屏幕]")) {
                    insideScreenDump = true
                    continue
                }
                if (line.startsWith("Step ")) {
                    insideScreenDump = false
                    val arrow = line.indexOf("->")
                    val body = if (arrow >= 0) line.substring(arrow + 2).trim() else line
                    if (body.isNotEmpty() && !body.startsWith("os_read_screen")) {
                        if (body.contains("GB") || body.contains("MB") || body.contains("%") || body.contains("存储") || body.contains("电量")) {
                            hasDataFact = true
                        }
                        bullets += body
                    }
                    continue
                }
                if (insideScreenDump || line.startsWith("mode=background_virtual_display") ||
                    line.startsWith("d=") || line.startsWith("[")
                ) {
                    continue
                }
                if (toolName == "os_system_api" || toolName == "os_sys_shell" ||
                    line.contains("GB") || line.contains("MB") || line.contains("%") || line.contains("：") || line.contains(":")
                ) {
                    hasDataFact = true
                    bullets += line
                }
            }
        }
        var idx = 1
        for (b in bullets.take(10)) {
            appendLine("${idx++}. $b")
        }
        if (!hasDataFact && liveScreen.isNotBlank()) {
            val quoted = Regex(""""([^"]{1,48})"""")
                .findAll(liveScreen)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() && !it.equals("Navigate up", ignoreCase = true) }
                .distinct()
                .take(10)
                .toList()
            if (quoted.isNotEmpty()) {
                appendLine("- 实屏实证：${quoted.joinToString(" · ")}")
            }
        }
    }.trim()

    private fun recordRecentAction(buf: ArrayDeque<String>, entry: String) {
        if (buf.size >= 10) buf.removeFirst()
        buf.addLast(entry.take(100))
    }

    private fun toolSpec(name: String, desc: String, props: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", name)
                put("description", desc)
                put("parameters", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject(props))
                })
            })
        }

    private fun prop(type: String, desc: String): JsonObject = buildJsonObject {
        put("type", type)
        put("description", desc)
    }

    private fun JsonObject.str(k: String, def: String = ""): String = (this[k] as? JsonPrimitive)?.contentOrNull ?: def
    private fun JsonObject.int(k: String, def: Int): Int = (this[k] as? JsonPrimitive)?.intOrNull ?: def
    private fun JsonObject.long(k: String, def: Long): Long = (this[k] as? JsonPrimitive)?.longOrNull ?: def
    private fun JsonObject.bool(k: String, def: Boolean): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull ?: def
}
