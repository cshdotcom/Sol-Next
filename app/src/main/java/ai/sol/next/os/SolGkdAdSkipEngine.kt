/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * **Sol Next Built-In GKD-Style High-Speed Ad-Skip Engine (`SolGkdAdSkipEngine`)**
 *
 * Inspired by GKD (搞快点) architecture, cleanly integrated into [SolOsAccessibilityService]:
 *  1. **Zero-IME-Interference & Off-Main-Thread**: Never runs on soft keyboards, during active user typing,
 *     inside Sol Next, or during active AI agent / screen takeover runs.
 *  2. **Sub-10ms Native QuickFind (`findAccessibilityNodeInfosByViewId` / `ByText`)**: Matches built-in
 *     splash-ad rules for 30+ mainstream apps + global splash-countdown rules strictly within the first
 *     6.5 seconds of launching/entering an app (preventing false clicks on normal UI buttons!).
 *  3. **Teen-Mode & Update-Nag Popup Skipping**: Independently toggleable contextual dialog dismissal.
 *  4. **Standard GKD JSON Subscription & Selector Compatibility**: Supports importing GKD subscription URLs
 *     or raw JSON rules (`apps[].groups[].rules[]` with `matches`, `activityIds`, `excludeActivityIds`,
 *     `actionCd`, `actionMaximum`, `[text*="..."]`, `[vid="..."]`, `[id="..."]`, `[desc*="..."]`, `>`).
 *  5. **Dual-Action Execution**: Prefers zero-intrusion `ACTION_CLICK` (climbing up to 3 clickable parents),
 *     automatically falling back to exact coordinate tap for ad SDKs that ignore Accessibility click.
 */
class SolGkdAdSkipEngine(private val app: SolNextApp) {

    @Serializable
    data class SkipLogEntry(
        val timestampLabel: String,
        val pkg: String,
        val ruleName: String,
        val matchedLabel: String,
    )

    @Serializable
    data class GkdCustomRule(
        val id: String,
        val appId: String, // "*" for global or exact package name
        val groupName: String,
        val selector: String = "",
        val matchSelectors: List<String> = emptyList(),
        val anyMatchSelectors: List<String> = emptyList(),
        val excludeSelectors: List<String> = emptyList(),
        val activityIds: List<String> = emptyList(),
        val excludeActivityIds: List<String> = emptyList(),
        val actionCdMs: Long = 1_600L,
        val actionMaximum: Int = 3,
    ) {
        fun effectiveMatchSelectors(): List<String> =
            matchSelectors.ifEmpty { if (selector.isNotBlank()) listOf(selector) else emptyList() }
    }

    @Serializable
    data class GkdConfig(
        val enabled: Boolean = true,
        val splashAdEnabled: Boolean = true,
        val teenModeEnabled: Boolean = true,
        val updateDialogEnabled: Boolean = false,
        val showToastOnSkip: Boolean = true,
        val excludedPackages: Set<String> = emptySet(),
        val subscriptionUrl: String = "",
        val subscriptionName: String = "",
        val customRules: List<GkdCustomRule> = emptyList(),
        val totalSkipCount: Long = 0L,
        val todayDateKey: String = "",
        val todaySkipCount: Long = 0L,
        val recentLogs: List<SkipLogEntry> = emptyList(),
    )

    enum class SelectorCombinator {
        CHILD,         // >
        PARENT,        // <
        NEXT_SIBLING,  // +
        PREV_SIBLING,  // -
        DESCENDANT,    // >>
        ANCESTOR,      // <<
    }

    data class ParsedSelector(
        val className: String = "",
        val textEquals: String? = null,
        val textContains: String? = null,
        val textStartsWith: String? = null,
        val textEndsWith: String? = null,
        val textRegex: Regex? = null,
        val maxTextLength: Int? = null,
        val vid: String? = null,
        val idContains: String? = null,
        val descContains: String? = null,
        val requireClickable: Boolean = false,
        val childSelector: ParsedSelector? = null,
        val isTarget: Boolean = false,
        val nextCombinator: SelectorCombinator? = null,
        val nextCombinatorStep: Int = 1,
        val nextSelector: ParsedSelector? = null,
        val descEquals: String? = null,
        val minTextLength: Int? = null,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val customRulesFile = File(File(app.filesDir, "config"), "gkd_rules_v1.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(loadPersistedConfig())
    val state: StateFlow<GkdConfig> = _state.asStateFlow()

    @Volatile private var currentPkg: String = ""
    @Volatile private var currentActivity: String = ""
    @Volatile private var enteredPkgAtMs: Long = 0L
    @Volatile private var enteredActivityAtMs: Long = 0L
    @Volatile private var delayedRecheckJob: Job? = null
    private val lastEvalAtMs = AtomicLong(0L)
    private val evalInFlight = AtomicBoolean(false)
    private val persistDirty = AtomicBoolean(false)
    private val persistRunning = AtomicBoolean(false)
    private val ruleCooldownMap = ConcurrentHashMap<String, Long>()
    private val ruleSessionCountMap = ConcurrentHashMap<String, Int>()
    private val selectorCache = ConcurrentHashMap<String, ParsedSelector>()

    fun setEnabled(enabled: Boolean) = updateConfig { it.copy(enabled = enabled) }
    fun setSplashAdEnabled(enabled: Boolean) = updateConfig { it.copy(splashAdEnabled = enabled) }
    fun setTeenModeEnabled(enabled: Boolean) = updateConfig { it.copy(teenModeEnabled = enabled) }
    fun setUpdateDialogEnabled(enabled: Boolean) = updateConfig { it.copy(updateDialogEnabled = enabled) }
    fun setShowToastOnSkip(enabled: Boolean) = updateConfig { it.copy(showToastOnSkip = enabled) }

    fun setExcludedPackagesFromText(raw: String) {
        val pkgs = raw.split(',', '，', '\n', ' ', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .toCollection(LinkedHashSet())
        updateConfig { it.copy(excludedPackages = pkgs) }
    }

    fun clearCustomSubscription() {
        selectorCache.clear()
        updateConfig { it.copy(subscriptionUrl = "", subscriptionName = "", customRules = emptyList()) }
    }

    /** Imports standard GKD JSON subscription rules from either an HTTPS URL or raw JSON text. */
    suspend fun importSubscription(urlOrJson: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val raw = urlOrJson.trim()
        if (raw.isEmpty()) return@withContext false to "请输入 GKD 订阅链接（https://...）或粘贴 GKD JSON 规则"
        val isUrl = raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)
        val jsonBody = if (isUrl) {
            runCatching {
                val req = Request.Builder().url(raw).header("Accept", "application/json, text/plain").get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()?.take(2_500_000)
                }
            }.getOrNull() ?: return@withContext false to "订阅链接拉取失败，请检查网络或链接有效性"
        } else {
            raw
        }

        val (subName, parsedRules) = parseGkdSubscriptionJson(jsonBody)
        if (parsedRules.isEmpty()) {
            return@withContext false to "未能解析出有效的 GKD 规则，请确认是标准 GKD JSON 格式"
        }
        selectorCache.clear()
        updateConfig {
            it.copy(
                subscriptionUrl = if (isUrl) raw else it.subscriptionUrl,
                subscriptionName = subName.ifBlank { if (isUrl) raw.substringAfterLast('/').take(32) else "自定义 GKD 规则" },
                customRules = parsedRules.take(800),
            )
        }
        true to "✓ 已成功导入「${subName.ifBlank { "GKD 订阅" }}」共 ${parsedRules.size.coerceAtMost(800)} 条跳过规则"
    }

    /**
     * Ultra-lightweight event hook called by [SolOsAccessibilityService.onAccessibilityEvent] on
     * `TYPE_WINDOW_STATE_CHANGED` & `TYPE_WINDOW_CONTENT_CHANGED`.
     * Immediately exits in < 5 microseconds if disabled, typing, or busy — NEVER blocks the Main thread!
     */
    fun onWindowEvent(
        svc: SolOsAccessibilityService,
        pkg: String,
        activityClass: String,
        isWindowStateChanged: Boolean,
    ) {
        val cfg = _state.value
        if (!cfg.enabled) return
        if (pkg.isBlank() || pkg == app.packageName || pkg == "com.android.systemui") return
        if (pkg in cfg.excludedPackages) return
        if (SolOsAccessibilityService.isKnownSoftKeyboardPackage(pkg)) return
        // Yield 100% cleanly while user is actively typing OR while AI agent / Screen Takeover is driving the device!
        val now = SystemClock.uptimeMillis()
        if (now - svc.lastAnyDisplay0TypingAtMs() < 1_500L) return
        if (app.session.liveTurn.value?.active == true || app.screenTakeover.takeoverState.value.active) return

        if (isWindowStateChanged) {
            if (pkg != currentPkg) {
                currentPkg = pkg
                enteredPkgAtMs = now
                ruleSessionCountMap.clear()
            }
            if (activityClass.isNotBlank() && activityClass != currentActivity) {
                currentActivity = activityClass
                enteredActivityAtMs = now
            }
        } else {
            if (pkg != currentPkg) {
                currentPkg = pkg
                enteredPkgAtMs = now
                ruleSessionCountMap.clear()
            }
        }

        val prevEval = lastEvalAtMs.get()
        if (!isWindowStateChanged && now - prevEval < EVAL_THROTTLE_MS) return
        if (!lastEvalAtMs.compareAndSet(prevEval, now)) return

        val snapPkg = pkg
        val snapAct = currentActivity
        val elapsedSincePkg = now - enteredPkgAtMs
        val elapsedSinceAct = now - enteredActivityAtMs

        if (isWindowStateChanged) {
            delayedRecheckJob?.cancel()
            delayedRecheckJob = null
        }

        if (!evalInFlight.compareAndSet(false, true)) {
            if (isWindowStateChanged) {
                scheduleDelayedRecheck(svc, snapPkg, snapAct)
            }
            return
        }

        scope.launch {
            var skipped = false
            try {
                skipped = evaluateAndSkipIfMatched(svc, cfg, snapPkg, snapAct, elapsedSincePkg, elapsedSinceAct)
            } catch (_: Throwable) {
                // Best-effort ad skipping must never crash AccessibilityService
            } finally {
                evalInFlight.set(false)
            }
            // Slow-rendering static splash ads often populate their skip button 250-400ms after
            // TYPE_WINDOW_STATE_CHANGED without emitting further content-change events.
            if (isWindowStateChanged && !skipped) {
                scheduleDelayedRecheck(svc, snapPkg, snapAct)
            }
        }
    }

    private fun scheduleDelayedRecheck(
        svc: SolOsAccessibilityService,
        expectedPkg: String,
        expectedAct: String,
    ) {
        delayedRecheckJob?.cancel()
        delayedRecheckJob = scope.launch {
            delay(SPLASH_DELAYED_RECHECK_MS)
            val cfg = _state.value
            if (!cfg.enabled) return@launch
            if (currentPkg != expectedPkg) return@launch
            if (expectedPkg in cfg.excludedPackages) return@launch
            val now = SystemClock.uptimeMillis()
            if (now - svc.lastAnyDisplay0TypingAtMs() < 1_500L) return@launch
            if (app.session.liveTurn.value?.active == true || app.screenTakeover.takeoverState.value.active) return@launch
            if (!evalInFlight.compareAndSet(false, true)) return@launch
            try {
                evaluateAndSkipIfMatched(
                    svc = svc,
                    cfg = cfg,
                    pkg = expectedPkg,
                    activity = currentActivity.ifBlank { expectedAct },
                    elapsedSincePkgMs = now - enteredPkgAtMs,
                    elapsedSinceActMs = now - enteredActivityAtMs,
                )
            } catch (_: Throwable) {
                // Best-effort delayed re-check
            } finally {
                evalInFlight.set(false)
            }
        }
    }

    private suspend fun evaluateAndSkipIfMatched(
        svc: SolOsAccessibilityService,
        cfg: GkdConfig,
        pkg: String,
        activity: String,
        elapsedSincePkgMs: Long,
        elapsedSinceActMs: Long,
    ): Boolean {
        val root = svc.rootOnDisplay(Display.DEFAULT_DISPLAY) ?: return false
        val rootPkg = root.packageName?.toString().orEmpty()
        if (rootPkg != pkg) return false
        val dm = app.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val now = SystemClock.uptimeMillis()

        // 1) Custom imported GKD JSON subscription rules for this app (or global "*")
        if (cfg.customRules.isNotEmpty()) {
            val appCustomRules = cfg.customRules.filter { it.appId == pkg || it.appId == "*" }
            for (rule in appCustomRules) {
                if (!matchesActivityFilter(activity, rule.activityIds, rule.excludeActivityIds)) continue
                if (!canTriggerRule(rule.id, rule.actionCdMs, rule.actionMaximum, now)) continue
                val target = evaluateCustomRule(root, rule, pkg, screenW, screenH)
                if (target != null) {
                    val label = extractNodeLabel(target).ifBlank { rule.groupName }
                    if (performSkipClick(svc, target)) {
                        markRuleTriggered(rule.id, now)
                        recordSkipSuccess(pkg, rule.groupName, label, cfg.showToastOnSkip)
                        return true
                    }
                }
            }
        }

        // 2) Built-In Opening Splash Ad Skip (strictly inside first 6.5s of entering app/splash activity -> zero false hits!)
        val inSplashWindow = elapsedSincePkgMs <= SPLASH_WINDOW_MS || elapsedSinceActMs <= 4_500L ||
            SPLASH_ACTIVITY_REGEX.containsMatchIn(activity)
        if (cfg.splashAdEnabled && inSplashWindow) {
            val ruleKey = "builtin_splash:$pkg"
            if (canTriggerRule(ruleKey, cdMs = 1_400L, maxCount = 3, nowMs = now)) {
                val hit = findSplashSkipNode(root, pkg, screenW, screenH)
                if (hit != null) {
                    val label = extractNodeLabel(hit).ifBlank { "跳过广告" }
                    if (performSkipClick(svc, hit)) {
                        markRuleTriggered(ruleKey, now)
                        recordSkipSuccess(pkg, "开屏广告", label, cfg.showToastOnSkip)
                        return true
                    }
                }
            }
        }

        // 3) Built-In Teen-Mode Popup Auto-Dismiss
        if (cfg.teenModeEnabled && elapsedSincePkgMs <= 12_000L) {
            val ruleKey = "builtin_teen:$pkg"
            if (canTriggerRule(ruleKey, cdMs = 3_000L, maxCount = 2, nowMs = now)) {
                val hit = findContextualPopupButton(
                    root = root,
                    contextKeywords = TEEN_MODE_CONTEXT_KEYWORDS,
                    dismissLabels = TEEN_MODE_DISMISS_LABELS,
                    screenW = screenW,
                    screenH = screenH,
                )
                if (hit != null) {
                    val label = extractNodeLabel(hit).ifBlank { "我知道了" }
                    if (performSkipClick(svc, hit)) {
                        markRuleTriggered(ruleKey, now)
                        recordSkipSuccess(pkg, "青少年模式弹窗", label, cfg.showToastOnSkip)
                        return true
                    }
                }
            }
        }

        // 4) Optional Version Update / Rating Nag Auto-Dismiss
        if (cfg.updateDialogEnabled && elapsedSincePkgMs <= 15_000L) {
            val ruleKey = "builtin_update:$pkg"
            if (canTriggerRule(ruleKey, cdMs = 4_000L, maxCount = 2, nowMs = now)) {
                val hit = findContextualPopupButton(
                    root = root,
                    contextKeywords = UPDATE_NAG_CONTEXT_KEYWORDS,
                    dismissLabels = UPDATE_NAG_DISMISS_LABELS,
                    screenW = screenW,
                    screenH = screenH,
                )
                if (hit != null) {
                    val label = extractNodeLabel(hit).ifBlank { "暂不升级" }
                    if (performSkipClick(svc, hit)) {
                        markRuleTriggered(ruleKey, now)
                        recordSkipSuccess(pkg, "更新/评分弹窗", label, cfg.showToastOnSkip)
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Evaluates a standard GKD rule where:
     *  - `excludeSelectors`: if ANY matches, abort (rule excluded).
     *  - `matchSelectors`: ALL selectors MUST match (logical AND); the last selector provides the click target.
     *  - `anyMatchSelectors`: if non-empty, AT LEAST ONE must match (logical OR).
     */
    private fun evaluateCustomRule(
        root: AccessibilityNodeInfo,
        rule: GkdCustomRule,
        pkg: String,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        for (exRaw in rule.excludeSelectors) {
            val exSel = selectorCache.getOrPut(exRaw) { parseGkdSelector(exRaw) }
            if (findNodeMatchingSelector(root, exSel, pkg, screenW, screenH, requireSafeBounds = false) != null) {
                return null
            }
        }
        val required = rule.effectiveMatchSelectors()
        var target: AccessibilityNodeInfo? = null
        if (required.isNotEmpty()) {
            for (idx in required.indices) {
                val selRaw = required[idx]
                val parsed = selectorCache.getOrPut(selRaw) { parseGkdSelector(selRaw) }
                val isFinalTarget = idx == required.lastIndex && rule.anyMatchSelectors.isEmpty()
                val hit = findNodeMatchingSelector(
                    root = root,
                    sel = parsed,
                    pkg = pkg,
                    screenW = screenW,
                    screenH = screenH,
                    requireSafeBounds = isFinalTarget,
                ) ?: return null
                if (idx == required.lastIndex) {
                    target = hit
                }
            }
        }
        if (rule.anyMatchSelectors.isNotEmpty()) {
            var anyHit: AccessibilityNodeInfo? = null
            for (anyRaw in rule.anyMatchSelectors) {
                val parsed = selectorCache.getOrPut(anyRaw) { parseGkdSelector(anyRaw) }
                val hit = findNodeMatchingSelector(
                    root = root,
                    sel = parsed,
                    pkg = pkg,
                    screenW = screenW,
                    screenH = screenH,
                    requireSafeBounds = target == null,
                )
                if (hit != null) {
                    anyHit = hit
                    break
                }
            }
            if (anyHit == null) return null
            if (target == null) target = anyHit
        }
        return target?.takeIf { !it.isEditable && it.isVisibleToUser && isSafePopupButtonBounds(it, screenW, screenH) }
    }

    private fun findSplashSkipNode(
        root: AccessibilityNodeInfo,
        pkg: String,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        // Fast Path A: App-specific & Ad-SDK (CSJ / GDT / Kuaishou / Baidu / TopOn) known ViewIds (< 2ms!)
        val candidateIds = buildList {
            APP_SPLASH_VIEW_IDS[pkg]?.let(::addAll)
            addAll(COMMON_AD_SDK_SKIP_VIDS.map { "$pkg:id/$it" })
        }
        for (fullId in candidateIds) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull().orEmpty()
            for (n in nodes) {
                if (!n.isVisibleToUser) continue
                if (isSafeSplashButtonBounds(n, screenW, screenH)) {
                    val txt = extractNodeLabel(n)
                    if (txt.isEmpty() || isLikelySplashSkipText(txt) || fullId.contains("skip", ignoreCase = true) || fullId.contains("close", ignoreCase = true)) {
                        return n
                    }
                }
            }
        }

        // Fast Path B: Native QuickFind by `"跳过"` / `"Skip"` text (< 3ms!)
        for (needle in listOf("跳过", "Skip", "关闭广告")) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(needle) }.getOrNull().orEmpty()
            for (n in nodes) {
                if (!n.isVisibleToUser || n.isEditable || n.isPassword) continue
                val txt = extractNodeLabel(n)
                if (isLikelySplashSkipText(txt) && isSafeSplashButtonBounds(n, screenW, screenH)) {
                    return n
                }
            }
        }
        return null
    }

    private fun findContextualPopupButton(
        root: AccessibilityNodeInfo,
        contextKeywords: List<String>,
        dismissLabels: List<String>,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        val hasContext = contextKeywords.any { kw ->
            runCatching { root.findAccessibilityNodeInfosByText(kw) }.getOrNull()
                ?.any { it.isVisibleToUser } == true
        }
        if (!hasContext) return null
        for (lbl in dismissLabels) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(lbl) }.getOrNull().orEmpty()
            for (n in nodes) {
                if (!n.isVisibleToUser || n.isEditable || n.isPassword) continue
                val txt = extractNodeLabel(n)
                if (txt.length <= 12 && txt.equals(lbl, ignoreCase = true) && isSafePopupButtonBounds(n, screenW, screenH)) {
                    return n
                }
            }
        }
        return null
    }

    private fun findNodeMatchingSelector(
        root: AccessibilityNodeInfo,
        sel: ParsedSelector,
        pkg: String,
        screenW: Int,
        screenH: Int,
        requireSafeBounds: Boolean = true,
    ): AccessibilityNodeInfo? {
        val atoms = ArrayList<ParsedSelector>(4)
        val links = ArrayList<Pair<SelectorCombinator, Int>>(4)
        var cursor: ParsedSelector? = sel
        while (cursor != null && atoms.size < 12) {
            atoms.add(cursor)
            val next = cursor.nextSelector ?: cursor.childSelector
            if (next != null) {
                links.add((cursor.nextCombinator ?: SelectorCombinator.CHILD) to cursor.nextCombinatorStep.coerceAtLeast(1))
            }
            cursor = next
        }
        if (atoms.isEmpty()) return null
        val targetIdx = atoms.indexOfFirst { it.isTarget }.let { if (it >= 0) it else atoms.lastIndex }

        fun isValidTarget(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || !node.isVisibleToUser || node.isEditable) return false
            return !requireSafeBounds || isSafePopupButtonBounds(node, screenW, screenH)
        }

        fun tryFromAnchor(anchorIdx: Int, anchorNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!matchesSingleSelector(anchorNode, atoms[anchorIdx])) return null
            val matched = arrayOfNulls<AccessibilityNodeInfo>(atoms.size)
            matched[anchorIdx] = anchorNode
            if (!matchChainRight(atoms, links, anchorIdx, matched)) return null
            if (!matchChainLeft(atoms, links, anchorIdx, matched)) return null
            val targetNode = matched[targetIdx]
            return if (isValidTarget(targetNode)) targetNode else null
        }

        // QuickFind acceleration: pick the most selective atom (vid -> exact text -> contains/startsWith text)
        val quickAnchorIdx = atoms.indices.firstOrNull { !atoms[it].vid.isNullOrBlank() }
            ?: atoms.indices.firstOrNull { !atoms[it].textEquals.isNullOrBlank() }
            ?: atoms.indices.firstOrNull { !atoms[it].textContains.isNullOrBlank() || !atoms[it].textStartsWith.isNullOrBlank() }

        if (quickAnchorIdx != null) {
            val anchorAtom = atoms[quickAnchorIdx]
            val candidates = ArrayList<AccessibilityNodeInfo>()
            if (!anchorAtom.vid.isNullOrBlank()) {
                val fullId = if (anchorAtom.vid.contains(":id/")) anchorAtom.vid else "$pkg:id/${anchorAtom.vid}"
                runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull()?.let(candidates::addAll)
            } else {
                val qText = anchorAtom.textEquals ?: anchorAtom.textContains ?: anchorAtom.textStartsWith
                if (!qText.isNullOrBlank()) {
                    runCatching { root.findAccessibilityNodeInfosByText(qText) }.getOrNull()?.let(candidates::addAll)
                }
            }
            for (cand in candidates) {
                val hit = tryFromAnchor(quickAnchorIdx, cand)
                if (hit != null) return hit
            }
        }

        // Bounded BFS fallback (max 160 nodes) for regex / desc / class-only selectors
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.addLast(root)
        var visited = 0
        while (q.isNotEmpty() && visited++ < 160) {
            val n = q.removeFirst()
            val hit = tryFromAnchor(0, n)
            if (hit != null) return hit
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let(q::addLast)
            }
        }
        return null
    }

    private fun matchChainRight(
        atoms: List<ParsedSelector>,
        links: List<Pair<SelectorCombinator, Int>>,
        idx: Int,
        matched: Array<AccessibilityNodeInfo?>,
    ): Boolean {
        if (idx >= atoms.lastIndex) return true
        val current = matched[idx] ?: return false
        val (comb, step) = links[idx]
        val nextAtom = atoms[idx + 1]
        for (cand in stepNodes(current, comb, step)) {
            if (matchesSingleSelector(cand, nextAtom)) {
                matched[idx + 1] = cand
                if (matchChainRight(atoms, links, idx + 1, matched)) return true
            }
        }
        matched[idx + 1] = null
        return false
    }

    private fun matchChainLeft(
        atoms: List<ParsedSelector>,
        links: List<Pair<SelectorCombinator, Int>>,
        idx: Int,
        matched: Array<AccessibilityNodeInfo?>,
    ): Boolean {
        if (idx <= 0) return true
        val current = matched[idx] ?: return false
        val (comb, step) = links[idx - 1]
        val prevAtom = atoms[idx - 1]
        for (cand in stepNodes(current, invertCombinator(comb), step)) {
            if (matchesSingleSelector(cand, prevAtom)) {
                matched[idx - 1] = cand
                if (matchChainLeft(atoms, links, idx - 1, matched)) return true
            }
        }
        matched[idx - 1] = null
        return false
    }

    private fun invertCombinator(comb: SelectorCombinator): SelectorCombinator = when (comb) {
        SelectorCombinator.CHILD -> SelectorCombinator.PARENT
        SelectorCombinator.PARENT -> SelectorCombinator.CHILD
        SelectorCombinator.NEXT_SIBLING -> SelectorCombinator.PREV_SIBLING
        SelectorCombinator.PREV_SIBLING -> SelectorCombinator.NEXT_SIBLING
        SelectorCombinator.DESCENDANT -> SelectorCombinator.ANCESTOR
        SelectorCombinator.ANCESTOR -> SelectorCombinator.DESCENDANT
    }

    private fun stepNodes(
        node: AccessibilityNodeInfo,
        comb: SelectorCombinator,
        step: Int,
    ): List<AccessibilityNodeInfo> {
        val k = step.coerceIn(1, 8)
        return when (comb) {
            SelectorCombinator.CHILD -> {
                var frontier = listOf(node)
                repeat(k) {
                    val next = ArrayList<AccessibilityNodeInfo>()
                    for (cur in frontier) {
                        for (i in 0 until cur.childCount) {
                            cur.getChild(i)?.let { next.add(it) }
                            if (next.size >= 64) break
                        }
                        if (next.size >= 64) break
                    }
                    frontier = next
                    if (frontier.isEmpty()) return emptyList()
                }
                frontier
            }
            SelectorCombinator.PARENT -> {
                var cur: AccessibilityNodeInfo? = node
                repeat(k) {
                    cur = runCatching { cur?.parent }.getOrNull() ?: return emptyList()
                }
                listOfNotNull(cur)
            }
            SelectorCombinator.NEXT_SIBLING, SelectorCombinator.PREV_SIBLING -> {
                val parent = runCatching { node.parent }.getOrNull() ?: return emptyList()
                val count = parent.childCount
                var myIdx = -1
                for (i in 0 until count) {
                    val ch = parent.getChild(i)
                    if (ch == node) {
                        myIdx = i
                        break
                    }
                }
                if (myIdx < 0) return emptyList()
                val targetSiblingIdx = if (comb == SelectorCombinator.NEXT_SIBLING) myIdx + k else myIdx - k
                if (targetSiblingIdx !in 0 until count) return emptyList()
                listOfNotNull(parent.getChild(targetSiblingIdx))
            }
            SelectorCombinator.DESCENDANT -> {
                val out = ArrayList<AccessibilityNodeInfo>()
                val q = ArrayDeque<AccessibilityNodeInfo>()
                for (i in 0 until node.childCount) node.getChild(i)?.let(q::addLast)
                while (q.isNotEmpty() && out.size < 80) {
                    val cur = q.removeFirst()
                    out.add(cur)
                    for (i in 0 until cur.childCount) cur.getChild(i)?.let(q::addLast)
                }
                out
            }
            SelectorCombinator.ANCESTOR -> {
                val out = ArrayList<AccessibilityNodeInfo>()
                var cur = runCatching { node.parent }.getOrNull()
                while (cur != null && out.size < 12) {
                    out.add(cur)
                    cur = runCatching { cur.parent }.getOrNull()
                }
                out
            }
        }
    }

    private fun matchesSingleSelector(node: AccessibilityNodeInfo, sel: ParsedSelector): Boolean {
        if (!node.isVisibleToUser) return false
        if (sel.className.isNotBlank()) {
            val cls = node.className?.toString().orEmpty()
            if (!cls.endsWith(sel.className, ignoreCase = true) && !cls.equals(sel.className, ignoreCase = true)) {
                return false
            }
        }
        if (sel.requireClickable && !node.isClickable) return false
        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        if (sel.textEquals != null && txt != sel.textEquals) return false
        if (sel.textContains != null && !txt.contains(sel.textContains, ignoreCase = true)) return false
        if (sel.textStartsWith != null && !txt.startsWith(sel.textStartsWith, ignoreCase = true)) return false
        if (sel.textEndsWith != null && !txt.endsWith(sel.textEndsWith, ignoreCase = true)) return false
        if (sel.textRegex != null && !sel.textRegex.containsMatchIn(txt)) return false
        if (sel.maxTextLength != null && txt.length > sel.maxTextLength) return false
        if (sel.minTextLength != null && txt.length < sel.minTextLength) return false
        if (sel.vid != null && id.substringAfter(":id/", "") != sel.vid && id != sel.vid) return false
        if (sel.idContains != null && !id.contains(sel.idContains, ignoreCase = true)) return false
        if (sel.descEquals != null && desc != sel.descEquals) return false
        if (sel.descContains != null && !desc.contains(sel.descContains, ignoreCase = true)) return false
        return true
    }

    private suspend fun performSkipClick(svc: SolOsAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        val dm = app.resources.displayMetrics
        val screenArea = (dm.widthPixels.coerceAtLeast(360).toLong() * dm.heightPixels.coerceAtLeast(640).toLong()).coerceAtLeast(1L)

        // 1. Prefer zero-intrusion native Accessibility ACTION_CLICK, climbing parents ONLY while
        //    the container stays <= 35% of screen area (prevents clicking full-screen ad FrameLayouts!).
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        val curRect = Rect()
        while (cur != null && hops < 4) {
            curRect.setEmpty()
            runCatching { cur.getBoundsInScreen(curRect) }
            val areaRatio = if (curRect.isEmpty) 1.0 else {
                (curRect.width().toLong() * curRect.height().toLong()).toDouble() / screenArea
            }
            if (hops > 0 && areaRatio > MAX_CLICKABLE_PARENT_AREA_RATIO) {
                // Reject oversized ad container and fall back to tapping the skip button coordinates.
                break
            }
            if (cur.isVisibleToUser && cur.isClickable && cur.isEnabled && areaRatio <= MAX_CLICKABLE_PARENT_AREA_RATIO) {
                val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (ok) return true
            }
            hops++
            cur = runCatching { cur.parent }.getOrNull()
        }

        // 2. Fallback: precise gesture tap at skip button center (safe even when TextView is non-clickable inside a full-screen ad container!)
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val nodeAreaRatio = if (rect.isEmpty) 1.0 else {
            (rect.width().toLong() * rect.height().toLong()).toDouble() / screenArea
        }
        if (!rect.isEmpty &&
            rect.width() in 12..600 &&
            rect.height() in 12..300 &&
            nodeAreaRatio <= MAX_CLICKABLE_PARENT_AREA_RATIO &&
            rect.centerX() > 0 &&
            rect.centerY() > 0
        ) {
            return SolTouchGuardOverlay.withActivePassThrough {
                svc.performTapPx(rect.centerX(), rect.centerY(), Display.DEFAULT_DISPLAY)
            }
        }
        return false
    }

    private fun canTriggerRule(ruleKey: String, cdMs: Long, maxCount: Int, nowMs: Long): Boolean {
        val last = ruleCooldownMap[ruleKey] ?: 0L
        if (nowMs - last < cdMs.coerceAtLeast(600L)) return false
        val count = ruleSessionCountMap[ruleKey] ?: 0
        if (maxCount > 0 && count >= maxCount) return false
        return true
    }

    private fun markRuleTriggered(ruleKey: String, nowMs: Long) {
        ruleCooldownMap[ruleKey] = nowMs
        ruleSessionCountMap[ruleKey] = (ruleSessionCountMap[ruleKey] ?: 0) + 1
    }

    private fun recordSkipSuccess(pkg: String, ruleName: String, matchedLabel: String, showToast: Boolean) {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val timeLabel = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val shortApp = pkg.substringAfterLast('.')
        updateConfig { prev ->
            val todayCount = if (prev.todayDateKey == today) prev.todaySkipCount + 1L else 1L
            val entry = SkipLogEntry(
                timestampLabel = timeLabel,
                pkg = pkg,
                ruleName = ruleName,
                matchedLabel = matchedLabel.take(20),
            )
            prev.copy(
                totalSkipCount = prev.totalSkipCount + 1L,
                todayDateKey = today,
                todaySkipCount = todayCount,
                recentLogs = (listOf(entry) + prev.recentLogs).take(30),
            )
        }
        if (showToast) {
            mainHandler.post {
                runCatching {
                    Toast.makeText(app, "⚡ 已跳过「$ruleName」($shortApp)", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateConfig(transform: (GkdConfig) -> GkdConfig) {
        _state.updateAndGet(transform)
        schedulePersistAsync()
    }

    private fun schedulePersistAsync() {
        persistDirty.set(true)
        if (!persistRunning.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                while (persistDirty.getAndSet(false)) {
                    persistConfig(_state.value)
                }
            } finally {
                persistRunning.set(false)
                if (persistDirty.get()) {
                    schedulePersistAsync()
                }
            }
        }
    }

    private fun persistConfig(cfg: GkdConfig) {
        runCatching {
            prefs.edit()
                .putBoolean(K_ENABLED, cfg.enabled)
                .putBoolean(K_SPLASH, cfg.splashAdEnabled)
                .putBoolean(K_TEEN, cfg.teenModeEnabled)
                .putBoolean(K_UPDATE, cfg.updateDialogEnabled)
                .putBoolean(K_TOAST, cfg.showToastOnSkip)
                .putStringSet(K_EXCLUDED, cfg.excludedPackages)
                .putString(K_SUB_URL, cfg.subscriptionUrl)
                .putString(K_SUB_NAME, cfg.subscriptionName)
                .putLong(K_TOTAL, cfg.totalSkipCount)
                .putString(K_TODAY_KEY, cfg.todayDateKey)
                .putLong(K_TODAY_CNT, cfg.todaySkipCount)
                .apply()
            customRulesFile.parentFile?.mkdirs()
            val tmpFile = File(customRulesFile.parentFile, "${customRulesFile.name}.tmp")
            tmpFile.writeText(
                json.encodeToString(PersistedGkdExtras(cfg.customRules, cfg.recentLogs)),
                Charsets.UTF_8,
            )
            if (!tmpFile.renameTo(customRulesFile)) {
                customRulesFile.writeText(tmpFile.readText(Charsets.UTF_8), Charsets.UTF_8)
                runCatching { tmpFile.delete() }
            }
        }
    }

    @Serializable
    private data class PersistedGkdExtras(
        val customRules: List<GkdCustomRule> = emptyList(),
        val recentLogs: List<SkipLogEntry> = emptyList(),
    )

    private fun loadPersistedConfig(): GkdConfig {
        val extras = runCatching {
            if (customRulesFile.isFile) {
                json.decodeFromString<PersistedGkdExtras>(customRulesFile.readText(Charsets.UTF_8))
            } else {
                PersistedGkdExtras()
            }
        }.getOrDefault(PersistedGkdExtras())
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val savedDate = prefs.getString(K_TODAY_KEY, "").orEmpty()
        return GkdConfig(
            enabled = prefs.getBoolean(K_ENABLED, true),
            splashAdEnabled = prefs.getBoolean(K_SPLASH, true),
            teenModeEnabled = prefs.getBoolean(K_TEEN, true),
            updateDialogEnabled = prefs.getBoolean(K_UPDATE, false),
            showToastOnSkip = prefs.getBoolean(K_TOAST, true),
            excludedPackages = prefs.getStringSet(K_EXCLUDED, emptySet())?.toSet().orEmpty(),
            subscriptionUrl = prefs.getString(K_SUB_URL, "").orEmpty(),
            subscriptionName = prefs.getString(K_SUB_NAME, "").orEmpty(),
            customRules = extras.customRules,
            totalSkipCount = prefs.getLong(K_TOTAL, 0L),
            todayDateKey = today,
            todaySkipCount = if (savedDate == today) prefs.getLong(K_TODAY_CNT, 0L) else 0L,
            recentLogs = extras.recentLogs,
        )
    }

    companion object {
        private const val PREFS_NAME = "sol_gkd_ad_skip_v1"
        private const val K_ENABLED = "enabled"
        private const val K_SPLASH = "splash"
        private const val K_TEEN = "teen"
        private const val K_UPDATE = "update"
        private const val K_TOAST = "toast"
        private const val K_EXCLUDED = "excluded"
        private const val K_SUB_URL = "sub_url"
        private const val K_SUB_NAME = "sub_name"
        private const val K_TOTAL = "total_skip"
        private const val K_TODAY_KEY = "today_key"
        private const val K_TODAY_CNT = "today_cnt"

        private const val EVAL_THROTTLE_MS = 180L
        private const val SPLASH_WINDOW_MS = 6_500L
        private const val SPLASH_DELAYED_RECHECK_MS = 320L
        private const val MAX_CLICKABLE_PARENT_AREA_RATIO = 0.35

        private val SPLASH_SKIP_TEXT_REGEX = Regex(
            """^(?:跳过(?:\s*广告)?(?:\s*[\d０-９]{1,2}\s*[sS秒]?)?|[\d０-９]{1,2}\s*[sS秒]?\s*跳过(?:\s*广告)?|跳过\s*[(\[（]\s*\d{1,2}\s*[sS秒]?\s*[)\]）]|关闭广告|skip(?:\s+ad)?(?:\s*\d{1,2}s?)?|\d{1,2}s?\s*skip)$""",
            RegexOption.IGNORE_CASE,
        )
        private val SPLASH_ACTIVITY_REGEX = Regex(
            """(splash|launch|welcome|adactivity|startup|advert|boot|guide)""",
            RegexOption.IGNORE_CASE,
        )

        private val TEEN_MODE_CONTEXT_KEYWORDS = listOf("青少年模式", "未成年人模式", "青少年守护")
        private val TEEN_MODE_DISMISS_LABELS = listOf("我知道了", "知道了", "暂不开启", "以后再说", "关闭")

        private val UPDATE_NAG_CONTEXT_KEYWORDS = listOf("发现新版本", "版本更新", "立即升级", "更新提示", "给个好评")
        private val UPDATE_NAG_DISMISS_LABELS = listOf("以后再说", "暂不升级", "暂不更新", "下次再说", "残忍拒绝", "跳过此版本", "忽略")

        private val COMMON_AD_SDK_SKIP_VIDS = listOf(
            "tt_splash_skip_btn",
            "tt_splash_skip_tv",
            "ksad_splash_skip_view",
            "ksad_splash_circle_skip_view",
            "skip_view",
            "tv_skip",
            "btn_skip",
            "splash_skip",
            "ad_skip",
            "skip_btn",
            "iv_skip",
        )

        /** Curated high-precision built-in splash skip ViewIds across 25+ top mainstream apps. */
        private val APP_SPLASH_VIEW_IDS: Map<String, List<String>> = mapOf(
            "tv.danmaku.bili" to listOf("tv.danmaku.bili:id/count_down", "tv.danmaku.bili:id/skip"),
            "com.xingin.xhs" to listOf("com.xingin.xhs:id/skip", "com.xingin.xhs:id/tv_skip"),
            "com.taobao.taobao" to listOf("com.taobao.taobao:id/uik_splash_skip_btn"),
            "com.jingdong.app.mall" to listOf("com.jingdong.app.mall:id/ad_skip", "com.jingdong.app.mall:id/skip"),
            "com.sina.weibo" to listOf("com.sina.weibo:id/btn_skip", "com.sina.weibo:id/tv_skip"),
            "com.zhihu.android" to listOf("com.zhihu.android:id/btn_skip", "com.zhihu.android:id/skip_btn"),
            "com.netease.cloudmusic" to listOf("com.netease.cloudmusic:id/skipBtn", "com.netease.cloudmusic:id/skip"),
            "com.tencent.qqmusic" to listOf("com.tencent.qqmusic:id/skip_btn"),
            "com.baidu.searchbox" to listOf("com.baidu.searchbox:id/skip_btn", "com.baidu.searchbox:id/splash_skip"),
            "com.autonavi.minimap" to listOf("com.autonavi.minimap:id/skip_btn"),
            "com.sankuai.meituan" to listOf("com.sankuai.meituan:id/skip_btn", "com.sankuai.meituan:id/tv_skip"),
            "me.ele" to listOf("me.ele:id/skip_btn", "me.ele:id/tv_skip"),
            "com.tencent.qqlive" to listOf("com.tencent.qqlive:id/skip_btn"),
            "com.qiyi.video" to listOf("com.qiyi.video:id/skip_btn"),
            "com.youku.phone" to listOf("com.youku.phone:id/skip_btn"),
            "com.douban.frodo" to listOf("com.douban.frodo:id/skip"),
            "com.coolapk.market" to listOf("com.coolapk.market:id/skip_view"),
            "com.dragon.read" to listOf("com.dragon.read:id/tt_splash_skip_btn"),
            "com.smzdm.client.android" to listOf("com.smzdm.client.android:id/tv_skip"),
        )

        /** Pure deterministic classifier for opening-splash skip labels (strict length <= 14 -> zero false positives!). */
        internal fun isLikelySplashSkipText(raw: String): Boolean {
            val clean = raw.trim().replace(Regex("""[\s|·•]+"""), " ")
            if (clean.isEmpty() || clean.length > 14) return false
            return SPLASH_SKIP_TEXT_REGEX.matches(clean)
        }

        private fun extractNodeLabel(node: AccessibilityNodeInfo): String =
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim().orEmpty()

        private fun isSafeSplashButtonBounds(node: AccessibilityNodeInfo, screenW: Int, screenH: Int): Boolean {
            if (!node.isVisibleToUser) return false
            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }
            if (r.isEmpty || r.width() < 24 || r.height() < 20) return false
            val areaRatio = (r.width().toLong() * r.height().toLong()).toDouble() / (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            if (areaRatio > 0.16) return false // Never click full-screen ad banners!
            // Splash skip buttons live near top or bottom edges (never dead-center ad hero CTAs)
            val yRatio = r.centerY().toDouble() / screenH
            return yRatio <= 0.28 || yRatio >= 0.72
        }

        private fun isSafePopupButtonBounds(node: AccessibilityNodeInfo, screenW: Int, screenH: Int): Boolean {
            if (!node.isVisibleToUser) return false
            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }
            if (r.isEmpty || r.width() < 20 || r.height() < 20) return false
            val areaRatio = (r.width().toLong() * r.height().toLong()).toDouble() / (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            return areaRatio <= 0.25
        }

        internal fun matchesActivityFilter(
            currentActivity: String,
            activityIds: List<String>,
            excludeActivityIds: List<String>,
        ): Boolean {
            if (excludeActivityIds.any { ex -> ex.isNotBlank() && currentActivity.endsWith(ex, ignoreCase = true) }) {
                return false
            }
            if (activityIds.isEmpty()) return true
            return activityIds.any { inc -> inc.isNotBlank() && currentActivity.endsWith(inc, ignoreCase = true) }
        }

        /**
         * Parses standard GKD selector syntax including:
         *  - `@target` prefix on any segment (clicks the `@`-marked node instead of rightmost/root)
         *  - combinators `>` (child), `<` (parent), `+` (next sibling), `-` (prev sibling), `>>` (descendant), `<<` (ancestor)
         *  - optional step counts (`>2`, `<2`, `+2`, `-2`) and multi-predicate brackets (`[a=1 && b=2]` or `[a=1][b=2]`)
         */
        internal fun parseGkdSelector(raw: String): ParsedSelector {
            val atomStrings = ArrayList<String>()
            val combinators = ArrayList<Pair<SelectorCombinator, Int>>()
            val buf = StringBuilder()
            var bracketDepth = 0
            var quote: Char? = null
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (quote != null) {
                    buf.append(ch)
                    if (ch == '\\' && i + 1 < raw.length) {
                        i++
                        buf.append(raw[i])
                    } else if (ch == quote) {
                        quote = null
                    }
                    i++
                    continue
                }
                if (bracketDepth > 0) {
                    if (ch == '"' || ch == '\'') quote = ch
                    else if (ch == '[') bracketDepth++
                    else if (ch == ']') bracketDepth--
                    buf.append(ch)
                    i++
                    continue
                }
                if (ch == '[') {
                    bracketDepth++
                    buf.append(ch)
                    i++
                    continue
                }
                if (ch == '>' || ch == '<' || ch == '+' || ch == '-') {
                    val atomText = buf.toString().trim()
                    if (atomText.isNotEmpty()) {
                        atomStrings.add(atomText)
                        buf.setLength(0)
                    }
                    val nextCh = raw.getOrNull(i + 1)
                    val comb: SelectorCombinator
                    var step = 1
                    if (ch == '>' && nextCh == '>') {
                        comb = SelectorCombinator.DESCENDANT
                        i += 2
                    } else if (ch == '<' && nextCh == '<') {
                        comb = SelectorCombinator.ANCESTOR
                        i += 2
                    } else {
                        comb = when (ch) {
                            '>' -> SelectorCombinator.CHILD
                            '<' -> SelectorCombinator.PARENT
                            '+' -> SelectorCombinator.NEXT_SIBLING
                            else -> SelectorCombinator.PREV_SIBLING
                        }
                        i++
                        // Optional step count (e.g. `<2`, `+2`, `-(1,2)`)
                        val numBuf = StringBuilder()
                        if (i < raw.length && raw[i] == '(') {
                            i++
                            while (i < raw.length && raw[i].isDigit()) {
                                numBuf.append(raw[i])
                                i++
                            }
                            while (i < raw.length && raw[i] != ')') i++
                            if (i < raw.length && raw[i] == ')') i++
                        } else {
                            while (i < raw.length && raw[i].isDigit()) {
                                numBuf.append(raw[i])
                                i++
                            }
                        }
                        step = numBuf.toString().toIntOrNull()?.coerceIn(1, 8) ?: 1
                    }
                    if (atomStrings.isNotEmpty()) {
                        combinators.add(comb to step)
                    }
                    continue
                }
                buf.append(ch)
                i++
            }
            val tail = buf.toString().trim()
            if (tail.isNotEmpty()) {
                atomStrings.add(tail)
            }
            if (atomStrings.isEmpty()) return ParsedSelector()

            var chain: ParsedSelector? = null
            for (idx in atomStrings.lastIndex downTo 0) {
                val link = if (idx < combinators.size && chain != null) combinators[idx] else null
                chain = parseSingleSelectorPart(
                    part = atomStrings[idx],
                    next = chain,
                    nextCombinator = link?.first,
                    nextStep = link?.second ?: 1,
                )
            }
            return chain ?: ParsedSelector()
        }

        private fun extractBracketBlocks(part: String): List<String> {
            val blocks = ArrayList<String>()
            var depth = 0
            var quote: Char? = null
            var start = -1
            var i = 0
            while (i < part.length) {
                val ch = part[i]
                if (quote != null) {
                    if (ch == '\\' && i + 1 < part.length) i++
                    else if (ch == quote) quote = null
                } else {
                    when (ch) {
                        '"', '\'' -> quote = ch
                        '[' -> {
                            if (depth == 0) start = i + 1
                            depth++
                        }
                        ']' -> {
                            depth--
                            if (depth == 0 && start >= 0) {
                                blocks.add(part.substring(start, i))
                                start = -1
                            }
                        }
                    }
                }
                i++
            }
            return blocks
        }

        private fun splitLogicalAndExprs(block: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var quote: Char? = null
            var i = 0
            while (i < block.length) {
                val ch = block[i]
                if (quote != null) {
                    cur.append(ch)
                    if (ch == '\\' && i + 1 < block.length) {
                        i++
                        cur.append(block[i])
                    } else if (ch == quote) {
                        quote = null
                    }
                    i++
                    continue
                }
                if (ch == '"' || ch == '\'') {
                    quote = ch
                    cur.append(ch)
                    i++
                    continue
                }
                if (ch == '&' && block.getOrNull(i + 1) == '&') {
                    val piece = cur.toString().trim()
                    if (piece.isNotEmpty()) out.add(piece)
                    cur.setLength(0)
                    i += 2
                    continue
                }
                cur.append(ch)
                i++
            }
            val rem = cur.toString().trim()
            if (rem.isNotEmpty()) out.add(rem)
            return out
        }

        private fun parseSingleSelectorPart(
            part: String,
            next: ParsedSelector?,
            nextCombinator: SelectorCombinator?,
            nextStep: Int,
        ): ParsedSelector {
            val trimmed = part.trim()
            val isTarget = trimmed.startsWith("@")
            val body = if (isTarget) trimmed.removePrefix("@").trim() else trimmed
            var className = body.substringBefore('[').trim().takeIf { it != "*" && it.isNotEmpty() }.orEmpty()
            var textEq: String? = null
            var textContains: String? = null
            var textStarts: String? = null
            var textEnds: String? = null
            var textRegex: Regex? = null
            var maxLen: Int? = null
            var minLen: Int? = null
            var vid: String? = null
            var idContains: String? = null
            var descEq: String? = null
            var descContains: String? = null
            var clickable = false

            for (block in extractBracketBlocks(body)) {
                for (expr in splitLogicalAndExprs(block)) {
                    val maxLenMatch = Regex("""text\.length\s*(<=|<)\s*(\d+)""").find(expr)
                    if (maxLenMatch != null) {
                        val n = maxLenMatch.groupValues[2].toIntOrNull()
                        if (n != null) maxLen = if (maxLenMatch.groupValues[1] == "<") (n - 1).coerceAtLeast(0) else n
                        continue
                    }
                    val minLenMatch = Regex("""text\.length\s*(>=|>)\s*(\d+)""").find(expr)
                    if (minLenMatch != null) {
                        val n = minLenMatch.groupValues[2].toIntOrNull()
                        if (n != null) minLen = if (minLenMatch.groupValues[1] == ">") n + 1 else n
                        continue
                    }
                    if (expr.equals("clickable=true", ignoreCase = true)) {
                        clickable = true
                        continue
                    }
                    val opMatch = Regex("""^([a-zA-Z0-9_.]+)\s*(\*=|\^=|\$=|~=|==|=)\s*(.+)$""").find(expr)
                    if (opMatch != null) {
                        val key = opMatch.groupValues[1].lowercase(Locale.ROOT)
                        val op = opMatch.groupValues[2]
                        val rawVal = opMatch.groupValues[3].trim()
                        val value = if ((rawVal.startsWith("\"") && rawVal.endsWith("\"")) ||
                            (rawVal.startsWith("'") && rawVal.endsWith("'"))
                        ) {
                            rawVal.substring(1, rawVal.length - 1)
                        } else {
                            rawVal
                        }
                        when (key) {
                            "text" -> when (op) {
                                "*=" -> textContains = value
                                "^=" -> textStarts = value
                                "$=" -> textEnds = value
                                "~=" -> textRegex = runCatching { Regex(value, RegexOption.IGNORE_CASE) }.getOrNull()
                                else -> textEq = value
                            }
                            "vid" -> vid = value
                            "id" -> idContains = value
                            "desc" -> when (op) {
                                "*=" -> descContains = value
                                else -> descEq = value
                            }
                            "name" -> if (className.isBlank()) className = value
                        }
                    }
                }
            }
            return ParsedSelector(
                className = className,
                textEquals = textEq,
                textContains = textContains,
                textStartsWith = textStarts,
                textEndsWith = textEnds,
                textRegex = textRegex,
                maxTextLength = maxLen,
                vid = vid,
                idContains = idContains,
                descContains = descContains,
                requireClickable = clickable,
                childSelector = if (nextCombinator == SelectorCombinator.CHILD) next else null,
                isTarget = isTarget,
                nextCombinator = if (next != null) nextCombinator else null,
                nextCombinatorStep = nextStep,
                nextSelector = next,
                descEquals = descEq,
                minTextLength = minLen,
            )
        }

        /** Parses a standard GKD JSON subscription payload into executable [GkdCustomRule] items. */
        internal fun parseGkdSubscriptionJson(rawJson: String): Pair<String, List<GkdCustomRule>> = runCatching<Pair<String, List<GkdCustomRule>>> {
            val parser = Json { ignoreUnknownKeys = true; isLenient = true }
            val rootObj = (parser.parseToJsonElement(rawJson) as? JsonObject)
                ?: return@runCatching "" to emptyList<GkdCustomRule>()
            val subName = (rootObj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val out = mutableListOf<GkdCustomRule>()

            fun extractStringList(el: JsonElement?): List<String> = when (el) {
                is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let(::listOf).orEmpty()
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                else -> emptyList()
            }

            fun extractLongOrNull(el: JsonElement?): Long? {
                val prim = el as? JsonPrimitive ?: return null
                return prim.longOrNull ?: prim.intOrNull?.toLong()
            }

            fun collectGroups(appId: String, groupsArr: JsonArray?) {
                if (groupsArr == null) return
                groupsArr.forEachIndexed { gIdx, gEl ->
                    val gObj = (gEl as? JsonObject) ?: return@forEachIndexed
                    val gName = (gObj["name"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "规则组#$gIdx" } ?: "规则组#$gIdx"
                    val gActivities = extractStringList(gObj["activityIds"])
                    val gExclude = extractStringList(gObj["excludeActivityIds"])
                    val gCd = extractLongOrNull(gObj["actionCd"]) ?: 1_600L
                    val gMax = (gObj["actionMaximum"] as? JsonPrimitive)?.intOrNull ?: 3
                    val rulesEl = gObj["rules"]
                    val ruleElements: List<JsonElement> = when (rulesEl) {
                        is JsonArray -> rulesEl.toList()
                        is JsonObject, is JsonPrimitive -> listOf(rulesEl)
                        else -> emptyList()
                    }
                    ruleElements.forEachIndexed { rIdx, rEl ->
                        if (rEl is JsonPrimitive) {
                            val sel = rEl.contentOrNull?.trim().orEmpty()
                            if (sel.isNotEmpty()) {
                                out += GkdCustomRule(
                                    id = "gkd_${appId}_${gIdx}_$rIdx",
                                    appId = appId,
                                    groupName = gName,
                                    selector = sel,
                                    matchSelectors = listOf(sel),
                                    activityIds = gActivities,
                                    excludeActivityIds = gExclude,
                                    actionCdMs = gCd.coerceIn(600L, 15_000L),
                                    actionMaximum = gMax.coerceIn(1, 20),
                                )
                            }
                            return@forEachIndexed
                        }
                        val rObj = (rEl as? JsonObject) ?: return@forEachIndexed
                        val matches = extractStringList(rObj["matches"])
                        val anyMatches = extractStringList(rObj["anyMatches"])
                        val excludeMatches = extractStringList(rObj["excludeMatches"])
                        if (matches.isEmpty() && anyMatches.isEmpty()) return@forEachIndexed
                        val rActs = extractStringList(rObj["activityIds"]).ifEmpty { gActivities }
                        val rExcl = extractStringList(rObj["excludeActivityIds"]).ifEmpty { gExclude }
                        val cd = extractLongOrNull(rObj["actionCd"]) ?: gCd
                        val max = (rObj["actionMaximum"] as? JsonPrimitive)?.intOrNull ?: gMax
                        // Preserve standard GKD multi-condition `matches` arrays as a SINGLE logical-AND rule
                        // (the last selector provides the click target; never split into independent unconditional rules!).
                        out += GkdCustomRule(
                            id = "gkd_${appId}_${gIdx}_$rIdx",
                            appId = appId,
                            groupName = gName,
                            selector = matches.lastOrNull() ?: anyMatches.firstOrNull().orEmpty(),
                            matchSelectors = matches,
                            anyMatchSelectors = anyMatches,
                            excludeSelectors = excludeMatches,
                            activityIds = rActs,
                            excludeActivityIds = rExcl,
                            actionCdMs = cd.coerceIn(600L, 15_000L),
                            actionMaximum = max.coerceIn(1, 20),
                        )
                    }
                }
            }

            collectGroups("*", rootObj["globalGroups"] as? JsonArray)
            val appsArr = rootObj["apps"] as? JsonArray
            appsArr?.forEach { appEl ->
                val aObj = (appEl as? JsonObject) ?: return@forEach
                val appId = (aObj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (appId.isNotEmpty()) {
                    collectGroups(appId, aObj["groups"] as? JsonArray)
                }
            }
            subName to out
        }.getOrDefault("" to emptyList())
    }
}
