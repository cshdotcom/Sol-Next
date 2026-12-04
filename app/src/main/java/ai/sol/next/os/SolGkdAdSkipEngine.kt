/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * **Sol Next Built-In GKD v2 High-Speed Ad-Skip Engine (`SolGkdAdSkipEngine`)**
 *
 * Full GKD v2 compatible subscription & selector engine integrated cleanly into [SolOsAccessibilityService]:
 *  1. **Zero-IME-Interference & Off-Main-Thread**: Never runs on soft keyboards, during active user typing,
 *     inside Sol Next, or during active AI agent / screen takeover runs.
 *  2. **Full GKD v2 Selector AST Engine**: Supports `@target`, `>`/`>k`/`>(a,b)`/`>n`/`>>`, `<`/`<k`/`<(a,b)`/`<n`/`<<`/`<<n`,
 *     `+`/`+k`/`+(a,b)`/`+n`, `-`/`-k`/`-(a,b)`/`-n`, whitespace descendant combinator, top-level `(A) || (B)`,
 *     full boolean expressions (`&&`, `||`, `!(...)`, nested parens), null comparisons (`text=null`, `id!=null`),
 *     regex (`~=`, `!~=`), negated string ops (`!=`, `!*=` , `!^=`, `!$=`), numeric comparisons (`childCount`,
 *     `index`, `parent.childCount.minus(1)`, `width`, `height`, `left`, `top`, `right`, `bottom`, `*.length`),
 *     and chained `getChild(k)` / `parent` lookups.
 *  3. **Multi-Window Overlay Support & Dialog-Safe Activity Matching**: Scans ALL visible interactive windows
 *     of the foreground package on Display 0 (catching splash overlays, Dialogs, and PopupWindows) without
 *     letting Dialog class names clobber real Activity tracking.
 *  4. **O(1) Indexed Rule Store (up to 12,000 rules)**: Holds full AIsouler / lisonge / custom subscriptions
 *     including `globalGroups` app exclusions, `preKeys`/`key` segmented ads, `matchTime`, `actionDelay`,
 *     and `click` / `clickCenter` / `back` / `longClick` actions.
 *  5. **Automatic Background Subscription Updates**: Periodically checks `.version.json5` metadata and keeps
 *     imported GKD subscriptions automatically up to date without manual re-import.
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
        val excludeAppIds: List<String> = emptyList(),
        val actionCdMs: Long = 1_600L,
        val actionDelayMs: Long = 0L,
        val matchTimeMs: Long = 0L,
        val actionMaximum: Int = 3,
        val action: String = "click", // click | clickNode | clickCenter | back | longClick
        val order: Int = 0,
        val groupKey: Int = 0,
        val key: Int? = null,
        val preKeys: List<Int> = emptyList(),
        val fastQuery: Boolean = false,
        val isGlobal: Boolean = false,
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
        val autoUpdateEnabled: Boolean = true,
        val excludedPackages: Set<String> = emptySet(),
        val subscriptionUrl: String = "",
        val subscriptionName: String = "",
        val subscriptionVersion: Int = 0,
        val checkUpdateUrl: String = "",
        val lastUpdatedAtMs: Long = 0L,
        val lastCheckedAtMs: Long = 0L,
        val lastUpdateStatus: String = "",
        val customRules: List<GkdCustomRule> = emptyList(),
        val totalSkipCount: Long = 0L,
        val todayDateKey: String = "",
        val todaySkipCount: Long = 0L,
        val recentLogs: List<SkipLogEntry> = emptyList(),
    )

    data class ParsedSubscription(
        val name: String,
        val version: Int = 0,
        val checkUpdateUrl: String = "",
        val rules: List<GkdCustomRule> = emptyList(),
    )

    enum class SelectorCombinator {
        CHILD,         // >
        PARENT,        // <
        NEXT_SIBLING,  // +
        PREV_SIBLING,  // -
        DESCENDANT,    // >> / >n / space
        ANCESTOR,      // << / <<n / <n
    }

    sealed class StepSpec {
        data class Exact(val steps: Set<Int>) : StepSpec() {
            val primaryStep: Int get() = steps.minOrNull() ?: 1
        }

        data class RangeAny(
            val minStep: Int = 1,
            val mod: Int = 1,
            val rem: Int = 0,
        ) : StepSpec() {
            fun matches(step: Int): Boolean {
                if (step < minStep) return false
                if (mod <= 1) return true
                return (step - minStep) % mod == rem
            }
        }
    }

    sealed class PredicateExpr {
        data class And(val items: List<PredicateExpr>) : PredicateExpr()
        data class Or(val items: List<PredicateExpr>) : PredicateExpr()
        data class Not(val inner: PredicateExpr) : PredicateExpr()
        data class Compare(
            val attrPath: String,
            val op: String,
            val rawValue: String,
            val isQuoted: Boolean,
            val compiledRegex: Regex? = null,
        ) : PredicateExpr()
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
        val nextStepSpec: StepSpec = StepSpec.Exact(setOf(1)),
        val nextIsContextAncestor: Boolean = false,
        val nextSelector: ParsedSelector? = null,
        val descEquals: String? = null,
        val minTextLength: Int? = null,
        val predicates: List<PredicateExpr> = emptyList(),
        val orBranches: List<ParsedSelector> = emptyList(),
    )

    internal interface GkdNodeView {
        val className: String
        val text: String?
        val desc: String?
        val viewId: String?
        val pkgName: String?
        val isVisibleToUser: Boolean
        val isClickable: Boolean
        val isCheckable: Boolean
        val isChecked: Boolean
        val isFocusable: Boolean
        val isFocused: Boolean
        val isScrollable: Boolean
        val isLongClickable: Boolean
        val isSelected: Boolean
        val isEnabled: Boolean
        val isEditable: Boolean
        val childCount: Int
        val left: Int
        val top: Int
        val right: Int
        val bottom: Int
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        fun parent(): GkdNodeView?
        fun child(index: Int): GkdNodeView?
        fun indexInParent(): Int
        fun quickFindByViewId(fullId: String): List<GkdNodeView> = emptyList()
        fun quickFindByText(text: String): List<GkdNodeView> = emptyList()
        fun underlyingA11yNode(): AccessibilityNodeInfo? = null
    }

    private class A11yRecyclePool(roots: Collection<AccessibilityNodeInfo>) {
        private val rootSet: MutableSet<AccessibilityNodeInfo> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        private val acquired: MutableSet<AccessibilityNodeInfo> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

        init {
            rootSet.addAll(roots)
        }

        fun track(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && node !in rootSet) {
                acquired.add(node)
            }
            return node
        }

        fun trackAll(nodes: Collection<AccessibilityNodeInfo>) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            for (n in nodes) {
                if (n !in rootSet) acquired.add(n)
            }
        }

        fun recycleAll() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            for (n in acquired) {
                runCatching { @Suppress("DEPRECATION") n.recycle() }
            }
            acquired.clear()
        }
    }

    private class A11yNodeView(
        private val raw: AccessibilityNodeInfo,
        private val cachedParent: A11yNodeView? = null,
        private val cachedIndex: Int = -2,
        private val pool: A11yRecyclePool? = null,
    ) : GkdNodeView {
        private var boundsLoaded = false
        private val boundsRect = Rect()
        private var resolvedIndex = cachedIndex
        private var parentLoaded = cachedParent != null
        private var parentRef: A11yNodeView? = cachedParent

        private fun ensureBounds() {
            if (!boundsLoaded) {
                boundsLoaded = true
                runCatching { raw.getBoundsInScreen(boundsRect) }
            }
        }

        override val className: String get() = raw.className?.toString().orEmpty()
        override val text: String? get() = raw.text?.toString()
        override val desc: String? get() = raw.contentDescription?.toString()
        override val viewId: String? get() = raw.viewIdResourceName
        override val pkgName: String? get() = raw.packageName?.toString()
        override val isVisibleToUser: Boolean get() = runCatching { raw.isVisibleToUser }.getOrDefault(false)
        override val isClickable: Boolean get() = runCatching { raw.isClickable }.getOrDefault(false)
        override val isCheckable: Boolean get() = runCatching { raw.isCheckable }.getOrDefault(false)
        override val isChecked: Boolean get() = runCatching { raw.isChecked }.getOrDefault(false)
        override val isFocusable: Boolean get() = runCatching { raw.isFocusable }.getOrDefault(false)
        override val isFocused: Boolean get() = runCatching { raw.isFocused }.getOrDefault(false)
        override val isScrollable: Boolean get() = runCatching { raw.isScrollable }.getOrDefault(false)
        override val isLongClickable: Boolean get() = runCatching { raw.isLongClickable }.getOrDefault(false)
        override val isSelected: Boolean get() = runCatching { raw.isSelected }.getOrDefault(false)
        override val isEnabled: Boolean get() = runCatching { raw.isEnabled }.getOrDefault(true)
        override val isEditable: Boolean get() = runCatching { raw.isEditable }.getOrDefault(false)
        override val childCount: Int get() = runCatching { raw.childCount }.getOrDefault(0).coerceAtLeast(0)
        override val left: Int get() { ensureBounds(); return boundsRect.left }
        override val top: Int get() { ensureBounds(); return boundsRect.top }
        override val right: Int get() { ensureBounds(); return boundsRect.right }
        override val bottom: Int get() { ensureBounds(); return boundsRect.bottom }

        override fun parent(): GkdNodeView? {
            if (!parentLoaded) {
                parentLoaded = true
                val p = runCatching { raw.parent }.getOrNull()?.also { pool?.track(it) }
                parentRef = p?.let { A11yNodeView(it, pool = pool) }
            }
            return parentRef
        }

        override fun child(index: Int): GkdNodeView? {
            if (index < 0 || index >= childCount) return null
            val c = runCatching { raw.getChild(index) }.getOrNull()?.also { pool?.track(it) } ?: return null
            return A11yNodeView(c, cachedParent = this, cachedIndex = index, pool = pool)
        }

        override fun indexInParent(): Int {
            if (resolvedIndex >= -1) return resolvedIndex
            val p = parent() as? A11yNodeView
            if (p == null) {
                resolvedIndex = 0
                return 0
            }
            val cnt = p.childCount
            for (i in 0 until cnt) {
                val sib = runCatching { p.raw.getChild(i) }.getOrNull() ?: continue
                val matched = try {
                    sib == raw
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && sib !== raw) {
                        runCatching { @Suppress("DEPRECATION") sib.recycle() }
                    }
                }
                if (matched) {
                    resolvedIndex = i
                    return i
                }
            }
            resolvedIndex = -1
            return -1
        }

        override fun quickFindByViewId(fullId: String): List<GkdNodeView> =
            runCatching { raw.findAccessibilityNodeInfosByViewId(fullId) }
                .getOrNull().orEmpty().also { pool?.trackAll(it) }.map { A11yNodeView(it, pool = pool) }

        override fun quickFindByText(text: String): List<GkdNodeView> =
            runCatching { raw.findAccessibilityNodeInfosByText(text) }
                .getOrNull().orEmpty().also { pool?.trackAll(it) }.map { A11yNodeView(it, pool = pool) }

        override fun underlyingA11yNode(): AccessibilityNodeInfo = raw
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val customRulesFile = File(File(app.filesDir, "config"), "gkd_rules_v1.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(loadPersistedConfig())
    val state: StateFlow<GkdConfig> = _state.asStateFlow()

    @Volatile private var indexedAppRules: Map<String, List<GkdCustomRule>> = emptyMap()
    @Volatile private var indexedGlobalRules: List<GkdCustomRule> = emptyList()

    @Volatile private var currentPkg: String = ""
    @Volatile private var currentActivity: String = ""
    @Volatile private var currentWindowClass: String = ""
    @Volatile private var enteredPkgAtMs: Long = 0L
    @Volatile private var enteredActivityAtMs: Long = 0L
    @Volatile private var delayedRecheckJob: Job? = null
    @Volatile private var autoUpdateLoopJob: Job? = null
    private val lastEvalAtMs = AtomicLong(0L)
    private val evalInFlight = AtomicBoolean(false)
    private val autoUpdateInFlight = AtomicBoolean(false)
    private val persistDirty = AtomicBoolean(false)
    private val persistRunning = AtomicBoolean(false)
    private val ruleCooldownMap = ConcurrentHashMap<String, Long>()
    private val ruleSessionCountMap = ConcurrentHashMap<String, Int>()
    private val groupLastTriggeredKeyMap = ConcurrentHashMap<String, Pair<Int, Long>>()
    private val selectorCache = ConcurrentHashMap<String, ParsedSelector>()

    init {
        rebuildRuleIndex(_state.value.customRules)
    }

    private fun rebuildRuleIndex(rules: List<GkdCustomRule>) {
        if (rules.isEmpty()) {
            indexedAppRules = emptyMap()
            indexedGlobalRules = emptyList()
            return
        }
        val byApp = HashMap<String, MutableList<GkdCustomRule>>(256)
        val globals = ArrayList<GkdCustomRule>(16)
        for (rule in rules) {
            if (rule.appId == "*" || rule.isGlobal) {
                globals.add(rule)
            } else {
                byApp.getOrPut(rule.appId) { ArrayList(4) }.add(rule)
            }
        }
        globals.sortBy { it.order }
        for (list in byApp.values) {
            list.sortBy { it.order }
        }
        indexedAppRules = byApp
        indexedGlobalRules = globals
    }

    fun setEnabled(enabled: Boolean) = updateConfig { it.copy(enabled = enabled) }
    fun setSplashAdEnabled(enabled: Boolean) = updateConfig { it.copy(splashAdEnabled = enabled) }
    fun setTeenModeEnabled(enabled: Boolean) = updateConfig { it.copy(teenModeEnabled = enabled) }
    fun setUpdateDialogEnabled(enabled: Boolean) = updateConfig { it.copy(updateDialogEnabled = enabled) }
    fun setShowToastOnSkip(enabled: Boolean) = updateConfig { it.copy(showToastOnSkip = enabled) }
    fun setAutoUpdateEnabled(enabled: Boolean) {
        updateConfig { it.copy(autoUpdateEnabled = enabled) }
        if (enabled) {
            startAutoUpdateChecks()
        } else {
            autoUpdateLoopJob?.cancel()
            autoUpdateLoopJob = null
        }
    }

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
        rebuildRuleIndex(emptyList())
        updateConfig {
            it.copy(
                subscriptionUrl = "",
                subscriptionName = "",
                subscriptionVersion = 0,
                checkUpdateUrl = "",
                lastUpdatedAtMs = 0L,
                lastCheckedAtMs = 0L,
                lastUpdateStatus = "",
                customRules = emptyList(),
            )
        }
    }

    /** Starts automatic periodic background updates for any imported GKD subscription URL. */
    fun startAutoUpdateChecks() {
        val cfg = _state.value
        if (!cfg.autoUpdateEnabled) return
        if (autoUpdateLoopJob?.isActive == true) return
        autoUpdateLoopJob = scope.launch(Dispatchers.IO) {
            delay(3_500L)
            while (isActive) {
                val cur = _state.value
                if (!cur.autoUpdateEnabled) break
                if (cur.subscriptionUrl.isNotBlank()) {
                    val elapsed = System.currentTimeMillis() - cur.lastCheckedAtMs
                    if (elapsed >= AUTO_UPDATE_INTERVAL_MS || cur.customRules.isEmpty()) {
                        runCatching { checkAndAutoUpdate(force = false) }
                    }
                }
                delay(AUTO_UPDATE_POLL_MS)
            }
        }
    }

    /** Triggered on Wi-Fi / 5G handoff to opportunistically refresh stale subscriptions. */
    fun onNetworkChanged() {
        val cur = _state.value
        if (!cur.autoUpdateEnabled || cur.subscriptionUrl.isBlank()) return
        val elapsed = System.currentTimeMillis() - cur.lastCheckedAtMs
        if (elapsed >= AUTO_UPDATE_INTERVAL_MS || cur.customRules.isEmpty()) {
            scope.launch(Dispatchers.IO) {
                runCatching { checkAndAutoUpdate(force = false) }
            }
        }
    }

    /**
     * Checks whether the imported GKD subscription URL has a newer version and automatically updates rules.
     * Uses lightweight `checkUpdateUrl` metadata check when available to avoid downloading large JSON5 files needlessly.
     */
    suspend fun checkAndAutoUpdate(force: Boolean = false): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cur = _state.value
        val subUrl = cur.subscriptionUrl.trim()
        if (subUrl.isBlank()) {
            return@withContext false to "尚未导入 GKD 订阅链接，暂无需检查更新"
        }
        if (!autoUpdateInFlight.compareAndSet(false, true)) {
            return@withContext false to "正在检查订阅更新，请稍候…"
        }
        try {
            val nowEpoch = System.currentTimeMillis()
            val timeLabel = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(nowEpoch))
            val checkUrl = cur.checkUpdateUrl.trim().takeIf { it.isNotBlank() }
                ?: deriveSiblingVersionUrl(subUrl)

            if (!force && cur.customRules.isNotEmpty() && cur.subscriptionVersion > 0 && checkUrl.isNotBlank()) {
                val metaBody = fetchSubscriptionText(checkUrl)
                val remoteVer = metaBody?.let { extractVersionFromMetadata(it) }
                if (remoteVer != null && remoteVer <= cur.subscriptionVersion) {
                    val status = "已是最新 v${cur.subscriptionVersion}（$timeLabel 检查）"
                    updateConfig { it.copy(lastCheckedAtMs = nowEpoch, lastUpdateStatus = status) }
                    return@withContext true to "✓ 规则已是最新（v${cur.subscriptionVersion}）"
                }
            }

            val (ok, msg) = importSubscriptionInternal(
                urlOrJson = subUrl,
                isAutoRefresh = !force,
            )
            if (ok) {
                val updated = _state.value
                val verStr = if (updated.subscriptionVersion > 0) " v${updated.subscriptionVersion}" else ""
                val status = "已自动更新$verStr（$timeLabel）"
                updateConfig { it.copy(lastCheckedAtMs = nowEpoch, lastUpdateStatus = status) }
                true to msg
            } else {
                updateConfig { it.copy(lastCheckedAtMs = nowEpoch) }
                false to msg
            }
        } finally {
            autoUpdateInFlight.set(false)
        }
    }

    /** Returns count of currently imported rules that match apps installed on this phone (plus global rules). */
    fun countInstalledAppCoverage(): Pair<Int, Int> {
        val rules = _state.value.customRules
        if (rules.isEmpty()) return 0 to 0
        val installed = runCatching {
            app.packageManager.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
        }.getOrDefault(emptySet())
        if (installed.isEmpty()) return rules.size to 0
        val matchedAppSet = HashSet<String>()
        var matchedRuleCount = 0
        for (r in rules) {
            if (r.appId == "*" || r.isGlobal) {
                matchedRuleCount++
            } else if (r.appId in installed) {
                matchedRuleCount++
                matchedAppSet.add(r.appId)
            }
        }
        return matchedRuleCount to matchedAppSet.size
    }

    /** Imports standard GKD JSON/JSON5 subscription rules from either an HTTPS URL or raw JSON/JSON5 text. */
    suspend fun importSubscription(urlOrJson: String): Pair<Boolean, String> =
        importSubscriptionInternal(urlOrJson, isAutoRefresh = false)

    private suspend fun importSubscriptionInternal(
        urlOrJson: String,
        isAutoRefresh: Boolean,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val raw = urlOrJson.trim()
        if (raw.isEmpty()) return@withContext false to "请输入 GKD 订阅链接（https://...）或粘贴 GKD JSON/JSON5 规则"
        val isUrl = raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)
        var effectiveUrl = raw
        val jsonBody = if (isUrl) {
            effectiveUrl = normalizeSubscriptionUrl(raw)
            val fetched = fetchSubscriptionText(effectiveUrl)
                ?: return@withContext false to "订阅链接拉取失败，请检查网络或链接有效性"
            fetched
        } else {
            raw
        }

        var parsedSub = parseGkdSubscriptionFull(jsonBody)
        var checkUpdateCandidate = resolveRelativeUrl(effectiveUrl, parsedSub.checkUpdateUrl)
            .takeIf { it.startsWith("https://", ignoreCase = true) }
            .orEmpty()

        // Some users paste a `.version.json5` metadata link (e.g. `AIsouler_gkd.version.json5`); auto-resolve sibling `.json5`!
        if (parsedSub.rules.isEmpty() && isUrl && effectiveUrl.contains(".version.json", ignoreCase = true)) {
            val siblingUrl = effectiveUrl.replace(Regex("""\.version(\.json5?)$""", RegexOption.IGNORE_CASE), "$1")
            if (siblingUrl != effectiveUrl) {
                fetchSubscriptionText(siblingUrl)?.let { siblingBody ->
                    val retried = parseGkdSubscriptionFull(siblingBody)
                    if (retried.rules.isNotEmpty()) {
                        checkUpdateCandidate = effectiveUrl
                        effectiveUrl = siblingUrl
                        parsedSub = retried.copy(
                            name = retried.name.ifBlank { parsedSub.name },
                            version = if (retried.version > 0) retried.version else parsedSub.version,
                        )
                    }
                }
            }
        }

        if (parsedSub.rules.isEmpty()) {
            return@withContext false to "未能解析出有效的 GKD 规则，请确认链接指向完整 GKD 订阅 JSON/JSON5 文件（非网页 HTML）"
        }

        // Prioritize global rules (`*`) + rules matching apps ACTUALLY installed on this phone before capping at 12,000!
        val installedPkgs = runCatching {
            app.packageManager.getInstalledPackages(0).mapTo(HashSet()) { it.packageName }
        }.getOrDefault(emptySet())
        val parsedRules = parsedSub.rules
        val prioritized = if (installedPkgs.isNotEmpty() && parsedRules.size > MAX_STORED_CUSTOM_RULES) {
            val matched = parsedRules.filter { it.appId == "*" || it.isGlobal || it.appId in installedPkgs }
            val others = parsedRules.filterNot { it.appId == "*" || it.isGlobal || it.appId in installedPkgs }
            (matched + others).take(MAX_STORED_CUSTOM_RULES)
        } else {
            parsedRules.take(MAX_STORED_CUSTOM_RULES)
        }

        val nowEpoch = System.currentTimeMillis()
        val timeLabel = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(nowEpoch))
        val verTag = if (parsedSub.version > 0) " v${parsedSub.version}" else ""
        val resolvedName = parsedSub.name.ifBlank {
            if (isUrl) effectiveUrl.substringAfterLast('/').take(32) else "自定义 GKD 规则"
        }

        selectorCache.clear()
        rebuildRuleIndex(prioritized)
        val updatedCfg = _state.updateAndGet { prev ->
            prev.copy(
                enabled = if (isAutoRefresh) prev.enabled else true,
                subscriptionUrl = if (isUrl) effectiveUrl else prev.subscriptionUrl,
                subscriptionName = resolvedName,
                subscriptionVersion = parsedSub.version,
                checkUpdateUrl = if (isUrl) checkUpdateCandidate else prev.checkUpdateUrl,
                lastUpdatedAtMs = nowEpoch,
                lastCheckedAtMs = nowEpoch,
                lastUpdateStatus = "${if (isAutoRefresh) "已自动更新" else "已同步"}$verTag（$timeLabel）",
                customRules = prioritized,
            )
        }
        // Persist synchronously on IO thread so imported rules survive immediate process restarts!
        persistConfig(updatedCfg)
        if (isUrl && updatedCfg.autoUpdateEnabled) {
            startAutoUpdateChecks()
        }

        val matchedApps = if (installedPkgs.isNotEmpty()) {
            prioritized.mapNotNull { it.appId.takeIf { id -> id != "*" && id in installedPkgs } }.toSet().size
        } else 0
        val matchedCount = if (installedPkgs.isNotEmpty()) {
            prioritized.count { it.appId == "*" || it.isGlobal || it.appId in installedPkgs }
        } else {
            prioritized.size
        }
        val autoNote = if (isUrl && updatedCfg.autoUpdateEnabled) " · 已开启自动更新" else ""
        val appNote = if (matchedApps > 0) "（命中本机 $matchedApps 个应用共 $matchedCount 条）" else "（已覆盖 $matchedCount 条）"
        true to "✓ 已成功导入「$resolvedName」$verTag 共 ${prioritized.size} 条规则$appNote$autoNote"
    }

    private fun fetchSubscriptionText(url: String): String? = runCatching {
        var currentUrl = url.trim()
        for (hop in 0..MAX_SUBSCRIPTION_REDIRECTS) {
            val validated = ai.sol.next.bridge.SolExternalApiBridge.validateSafeOutboundUrl(
                rawUrl = currentUrl,
                allowLoopback = false,
            ) ?: return@runCatching null
            val (parsedUrl, pinnedAddrs) = validated
            val pinnedClient = http.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(
                    object : okhttp3.Dns {
                        override fun lookup(hostname: String): List<java.net.InetAddress> =
                            if (hostname.equals(parsedUrl.host, ignoreCase = true)) {
                                pinnedAddrs
                            } else {
                                throw java.net.UnknownHostException("Unexpected GKD subscription host: $hostname")
                            }
                    },
                )
                .build()
            val req = Request.Builder()
                .url(parsedUrl)
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/133.0 Mobile Safari/537.36")
                .get()
                .build()
            var nextRedirect: String? = null
            val bodyText: String? = pinnedClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val loc = resp.header("Location")?.trim().orEmpty()
                    if (loc.isBlank() || hop >= MAX_SUBSCRIPTION_REDIRECTS) return@runCatching null
                    nextRedirect = parsedUrl.resolve(loc)?.toString() ?: return@runCatching null
                    null
                } else if (!resp.isSuccessful) {
                    return@runCatching null
                } else {
                    val contentLen = resp.body?.contentLength() ?: -1L
                    if (contentLen > MAX_SUBSCRIPTION_BYTES) return@runCatching null
                    readStreamBoundedUtf8(resp.body?.byteStream(), MAX_SUBSCRIPTION_BYTES)
                        ?.take(MAX_SUBSCRIPTION_CHARS)
                }
            }
            if (nextRedirect != null) {
                currentUrl = nextRedirect!!
                continue
            }
            return@runCatching bodyText
        }
        null
    }.getOrNull()

    private fun readStreamBoundedUtf8(input: java.io.InputStream?, maxBytes: Int): String? {
        if (input == null) return null
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Ultra-lightweight event hook called by [SolOsAccessibilityService.onAccessibilityEvent] on
     * `TYPE_WINDOW_STATE_CHANGED`, `TYPE_WINDOW_CONTENT_CHANGED`, and `TYPE_WINDOWS_CHANGED`.
     * Immediately exits in < 5 microseconds if disabled, typing, or busy — NEVER blocks the Main thread!
     */
    fun onWindowEvent(
        svc: SolOsAccessibilityService,
        pkg: String,
        activityClass: String,
        windowClass: String = "",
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

        val pkgChanged = pkg != currentPkg
        if (pkgChanged) {
            currentPkg = pkg
            currentActivity = activityClass
            currentWindowClass = windowClass
            enteredPkgAtMs = now
            enteredActivityAtMs = now
            ruleSessionCountMap.clear()
            groupLastTriggeredKeyMap.clear()
        } else {
            if (activityClass.isNotBlank() && activityClass != currentActivity) {
                currentActivity = activityClass
                enteredActivityAtMs = now
            }
            if (windowClass.isNotBlank()) {
                currentWindowClass = windowClass
            }
        }

        val prevEval = lastEvalAtMs.get()
        if (!isWindowStateChanged && !pkgChanged && now - prevEval < EVAL_THROTTLE_MS) return
        if (!lastEvalAtMs.compareAndSet(prevEval, now)) return

        val snapPkg = pkg
        val snapAct = currentActivity
        val snapWinCls = currentWindowClass
        val elapsedSincePkg = now - enteredPkgAtMs
        val elapsedSinceAct = now - enteredActivityAtMs

        if (isWindowStateChanged || pkgChanged) {
            delayedRecheckJob?.cancel()
            delayedRecheckJob = null
        }

        if (!evalInFlight.compareAndSet(false, true)) {
            if (isWindowStateChanged || pkgChanged) {
                scheduleDelayedRecheck(svc, snapPkg, snapAct, snapWinCls)
            }
            return
        }

        scope.launch {
            var skipped = false
            try {
                skipped = evaluateAndSkipIfMatched(
                    svc = svc,
                    cfg = cfg,
                    pkg = snapPkg,
                    activity = snapAct,
                    windowClass = snapWinCls,
                    elapsedSincePkgMs = elapsedSincePkg,
                    elapsedSinceActMs = elapsedSinceAct,
                )
            } catch (_: Throwable) {
                // Best-effort ad skipping must never crash AccessibilityService
            } finally {
                evalInFlight.set(false)
            }
            // Slow-rendering splash ads & post-launch popups often populate 300-900ms after
            // TYPE_WINDOW_STATE_CHANGED without emitting another window-state event.
            if ((isWindowStateChanged || pkgChanged) && !skipped) {
                scheduleDelayedRecheck(svc, snapPkg, snapAct, snapWinCls)
            }
        }
    }

    private fun scheduleDelayedRecheck(
        svc: SolOsAccessibilityService,
        expectedPkg: String,
        expectedAct: String,
        expectedWinCls: String,
    ) {
        delayedRecheckJob?.cancel()
        delayedRecheckJob = scope.launch {
            for (waitMs in longArrayOf(SPLASH_DELAYED_RECHECK_MS, SPLASH_SECOND_RECHECK_MS)) {
                delay(waitMs)
                val cfg = _state.value
                if (!cfg.enabled) return@launch
                if (currentPkg != expectedPkg) return@launch
                if (expectedPkg in cfg.excludedPackages) return@launch
                val now = SystemClock.uptimeMillis()
                if (now - svc.lastAnyDisplay0TypingAtMs() < 1_500L) return@launch
                if (app.session.liveTurn.value?.active == true || app.screenTakeover.takeoverState.value.active) return@launch
                if (!evalInFlight.compareAndSet(false, true)) continue
                var hit = false
                try {
                    hit = evaluateAndSkipIfMatched(
                        svc = svc,
                        cfg = cfg,
                        pkg = expectedPkg,
                        activity = currentActivity.ifBlank { expectedAct },
                        windowClass = currentWindowClass.ifBlank { expectedWinCls },
                        elapsedSincePkgMs = now - enteredPkgAtMs,
                        elapsedSinceActMs = now - enteredActivityAtMs,
                    )
                } catch (_: Throwable) {
                    // Best-effort delayed re-check
                } finally {
                    evalInFlight.set(false)
                }
                if (hit) return@launch
            }
        }
    }

    private suspend fun evaluateAndSkipIfMatched(
        svc: SolOsAccessibilityService,
        cfg: GkdConfig,
        pkg: String,
        activity: String,
        windowClass: String,
        elapsedSincePkgMs: Long,
        elapsedSinceActMs: Long,
    ): Boolean {
        val rawRoots = svc.collectRootsForPackageOnDisplay(Display.DEFAULT_DISPLAY, pkg)
        if (rawRoots.isEmpty()) return false
        val nodePool = A11yRecyclePool(rawRoots)
        try {
            val dm = app.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(360)
            val screenH = dm.heightPixels.coerceAtLeast(640)
            val now = SystemClock.uptimeMillis()

            // 1) Custom imported GKD subscription rules (O(1) app-indexed rules FIRST, then global "*" rules)
            val appRules = indexedAppRules[pkg].orEmpty()
            val globalRules = indexedGlobalRules
            if (appRules.isNotEmpty() || globalRules.isNotEmpty()) {
                val rootViews = rawRoots.map { A11yNodeView(it, pool = nodePool) }
                // Evaluate app-specific rules first, then global rules
                for (isGlobalPass in booleanArrayOf(false, true)) {
                    val bucket = if (isGlobalPass) globalRules else appRules
                    for (rule in bucket) {
                        if (isGlobalPass && pkg in rule.excludeAppIds) continue
                        if (!matchesActivityFilter(activity, rule.activityIds, rule.excludeActivityIds, windowClass)) continue
                        if (rule.matchTimeMs > 0L &&
                            elapsedSincePkgMs > rule.matchTimeMs &&
                            elapsedSinceActMs > rule.matchTimeMs
                        ) {
                            continue
                        }
                        if (rule.preKeys.isNotEmpty()) {
                            val groupStateKey = "$pkg:${rule.groupKey}:${rule.groupName}"
                            val prev = groupLastTriggeredKeyMap[groupStateKey]
                            if (prev == null || (now - prev.second) > PRE_KEY_WINDOW_MS || prev.first !in rule.preKeys) {
                                continue
                            }
                        }
                        if (!canTriggerRule(rule.id, rule.actionCdMs, rule.actionMaximum, now)) continue

                        var matchedTarget: AccessibilityNodeInfo? = null
                        for (rootView in rootViews) {
                            val hitView = evaluateCustomRuleOnView(rootView, rule, pkg, screenW, screenH)
                            val a11y = hitView?.underlyingA11yNode()
                            if (a11y != null) {
                                matchedTarget = a11y
                                break
                            }
                        }
                        if (matchedTarget != null) {
                            if (rule.actionDelayMs > 0L) {
                                delay(rule.actionDelayMs.coerceIn(50L, 3_000L))
                                val liveCfg = _state.value
                                if (!liveCfg.enabled || currentPkg != pkg || pkg in liveCfg.excludedPackages) return false
                                val postDelayNow = SystemClock.uptimeMillis()
                                if (postDelayNow - svc.lastAnyDisplay0TypingAtMs() < 1_500L) return false
                                if (app.session.liveTurn.value?.active == true || app.screenTakeover.takeoverState.value.active) {
                                    return false
                                }
                                val liveAct = currentActivity.ifBlank { activity }
                                val liveWinCls = currentWindowClass.ifBlank { windowClass }
                                if (!matchesActivityFilter(liveAct, rule.activityIds, rule.excludeActivityIds, liveWinCls)) {
                                    continue
                                }
                                if (!rule.action.equals("back", ignoreCase = true)) {
                                    val refreshed = runCatching { matchedTarget.refresh() }.getOrDefault(false)
                                    val nodePkg = matchedTarget.packageName?.toString().orEmpty()
                                    if (!refreshed ||
                                        !matchedTarget.isVisibleToUser ||
                                        matchedTarget.isEditable ||
                                        (nodePkg.isNotEmpty() && nodePkg != pkg) ||
                                        !isSafeCustomTargetBounds(A11yNodeView(matchedTarget, pool = nodePool), screenW, screenH)
                                    ) {
                                        continue
                                    }
                                }
                            }
                            val label = extractNodeLabel(matchedTarget).ifBlank { rule.groupName }
                            val clickNow = SystemClock.uptimeMillis()
                            if (performRuleAction(svc, matchedTarget, rule.action)) {
                                markRuleTriggered(rule.id, clickNow)
                                rule.key?.let { rk ->
                                    groupLastTriggeredKeyMap["$pkg:${rule.groupKey}:${rule.groupName}"] = rk to clickNow
                                }
                                recordSkipSuccess(pkg, rule.groupName, label, cfg.showToastOnSkip)
                                return true
                            }
                        }
                    }
                }
            }

            // 2) Built-In Opening Splash Ad Skip (strictly inside first 6.5s of entering app/splash activity -> zero false hits!)
            val inSplashWindow = elapsedSincePkgMs <= SPLASH_WINDOW_MS || elapsedSinceActMs <= 4_500L ||
                SPLASH_ACTIVITY_REGEX.containsMatchIn(activity) || SPLASH_ACTIVITY_REGEX.containsMatchIn(windowClass)
            if (cfg.splashAdEnabled && inSplashWindow) {
                val ruleKey = "builtin_splash:$pkg"
                if (canTriggerRule(ruleKey, cdMs = 1_400L, maxCount = 3, nowMs = now)) {
                    for (root in rawRoots) {
                        val hit = findSplashSkipNode(root, pkg, screenW, screenH, nodePool)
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
            }

            // 3) Built-In Teen-Mode Popup Auto-Dismiss
            if (cfg.teenModeEnabled && elapsedSincePkgMs <= 12_000L) {
                val ruleKey = "builtin_teen:$pkg"
                if (canTriggerRule(ruleKey, cdMs = 3_000L, maxCount = 2, nowMs = now)) {
                    for (root in rawRoots) {
                        val hit = findContextualPopupButton(
                            root = root,
                            contextKeywords = TEEN_MODE_CONTEXT_KEYWORDS,
                            dismissLabels = TEEN_MODE_DISMISS_LABELS,
                            screenW = screenW,
                            screenH = screenH,
                            pool = nodePool,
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
            }

            // 4) Optional Version Update / Rating Nag Auto-Dismiss
            if (cfg.updateDialogEnabled && elapsedSincePkgMs <= 15_000L) {
                val ruleKey = "builtin_update:$pkg"
                if (canTriggerRule(ruleKey, cdMs = 4_000L, maxCount = 2, nowMs = now)) {
                    for (root in rawRoots) {
                        val hit = findContextualPopupButton(
                            root = root,
                            contextKeywords = UPDATE_NAG_CONTEXT_KEYWORDS,
                            dismissLabels = UPDATE_NAG_DISMISS_LABELS,
                            screenW = screenW,
                            screenH = screenH,
                            pool = nodePool,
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
            }
            return false
        } finally {
            nodePool.recycleAll()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                for (r in rawRoots) {
                    runCatching { @Suppress("DEPRECATION") r.recycle() }
                }
            }
        }
    }

    /**
     * Evaluates a standard GKD rule against a [GkdNodeView] tree:
     *  - `excludeSelectors`: if ANY matches, abort (rule excluded).
     *  - `matchSelectors`: ALL selectors MUST match (logical AND); the last selector provides the click target.
     *  - `anyMatchSelectors`: if non-empty, AT LEAST ONE must match (logical OR).
     */
    private fun evaluateCustomRuleOnView(
        root: GkdNodeView,
        rule: GkdCustomRule,
        pkg: String,
        screenW: Int,
        screenH: Int,
    ): GkdNodeView? {
        for (exRaw in rule.excludeSelectors) {
            val exSel = selectorCache.getOrPut(exRaw) { parseGkdSelector(exRaw) }
            if (findNodeMatchingSelectorView(root, exSel, pkg, screenW, screenH, requireSafeBounds = false) != null) {
                return null
            }
        }
        val required = rule.effectiveMatchSelectors()
        val isBackAction = rule.action.equals("back", ignoreCase = true)
        var target: GkdNodeView? = null
        if (required.isNotEmpty()) {
            for (idx in required.indices) {
                val selRaw = required[idx]
                val parsed = selectorCache.getOrPut(selRaw) { parseGkdSelector(selRaw) }
                val isFinalTarget = !isBackAction && idx == required.lastIndex && rule.anyMatchSelectors.isEmpty()
                val hit = findNodeMatchingSelectorView(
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
            var anyHit: GkdNodeView? = null
            for (anyRaw in rule.anyMatchSelectors) {
                val parsed = selectorCache.getOrPut(anyRaw) { parseGkdSelector(anyRaw) }
                val hit = findNodeMatchingSelectorView(
                    root = root,
                    sel = parsed,
                    pkg = pkg,
                    screenW = screenW,
                    screenH = screenH,
                    requireSafeBounds = !isBackAction && target == null,
                )
                if (hit != null) {
                    anyHit = hit
                    break
                }
            }
            if (anyHit == null) return null
            if (target == null) target = anyHit
        }
        if (target == null) return null
        if (isBackAction) return target
        return target.takeIf { !it.isEditable && it.isVisibleToUser && isSafeCustomTargetBounds(it, screenW, screenH) }
    }

    private fun findSplashSkipNode(
        root: AccessibilityNodeInfo,
        pkg: String,
        screenW: Int,
        screenH: Int,
        pool: A11yRecyclePool,
    ): AccessibilityNodeInfo? {
        // Fast Path A: App-specific & Ad-SDK (CSJ / GDT / Kuaishou / Baidu / TopOn) known ViewIds (< 2ms!)
        val candidateIds = buildList {
            APP_SPLASH_VIEW_IDS[pkg]?.let(::addAll)
            addAll(COMMON_AD_SDK_SKIP_VIDS.map { "$pkg:id/$it" })
        }
        for (fullId in candidateIds) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull().orEmpty()
            pool.trackAll(nodes)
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
            pool.trackAll(nodes)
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
        pool: A11yRecyclePool,
    ): AccessibilityNodeInfo? {
        val hasContext = contextKeywords.any { kw ->
            val found = runCatching { root.findAccessibilityNodeInfosByText(kw) }.getOrNull().orEmpty()
            pool.trackAll(found)
            found.any { it.isVisibleToUser }
        }
        if (!hasContext) return null
        for (lbl in dismissLabels) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(lbl) }.getOrNull().orEmpty()
            pool.trackAll(nodes)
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

    private suspend fun performRuleAction(
        svc: SolOsAccessibilityService,
        node: AccessibilityNodeInfo,
        action: String,
    ): Boolean = when (action.lowercase(Locale.ROOT)) {
        "back" -> runCatching { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }.getOrDefault(false)
        "clickcenter" -> performCoordinateTap(svc, node) || performSkipClick(svc, node)
        "longclick" -> {
            val ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)
            ok || performSkipClick(svc, node)
        }
        else -> performSkipClick(svc, node)
    }

    private suspend fun performCoordinateTap(svc: SolOsAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val dm = app.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val screenArea = (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val nodeAreaRatio = if (rect.isEmpty) 1.0 else {
            (rect.width().toLong() * rect.height().toLong()).toDouble() / screenArea
        }
        if (!rect.isEmpty &&
            rect.width() in 6..(screenW * 0.94).toInt() &&
            rect.height() in 6..(screenH * 0.50).toInt() &&
            nodeAreaRatio <= MAX_CUSTOM_TARGET_AREA_RATIO &&
            rect.centerX() in 1 until screenW &&
            rect.centerY() in 1 until screenH
        ) {
            return SolTouchGuardOverlay.withActivePassThrough {
                svc.performTapPx(rect.centerX(), rect.centerY(), Display.DEFAULT_DISPLAY)
            }
        }
        return false
    }

    private suspend fun performSkipClick(svc: SolOsAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        val dm = app.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val screenArea = (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)

        // 1. Prefer zero-intrusion native Accessibility ACTION_CLICK, climbing parents ONLY while
        //    the container stays <= 42% of screen area (prevents clicking full-screen ad FrameLayouts!).
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        val curRect = Rect()
        val acquiredParents = ArrayList<AccessibilityNodeInfo>(4)
        try {
            while (cur != null && hops < 4) {
                curRect.setEmpty()
                runCatching { cur.getBoundsInScreen(curRect) }
                val areaRatio = if (curRect.isEmpty) 1.0 else {
                    (curRect.width().toLong() * curRect.height().toLong()).toDouble() / screenArea
                }
                if (hops > 0 && areaRatio > MAX_CLICKABLE_PARENT_AREA_RATIO) {
                    break
                }
                if (cur.isVisibleToUser && cur.isClickable && cur.isEnabled && areaRatio <= MAX_CLICKABLE_PARENT_AREA_RATIO) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
                hops++
                val nextParent = runCatching { cur.parent }.getOrNull()
                if (nextParent != null && nextParent !== node) {
                    acquiredParents.add(nextParent)
                }
                cur = nextParent
            }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                for (p in acquiredParents) {
                    runCatching { @Suppress("DEPRECATION") p.recycle() }
                }
            }
        }

        // 2. Fallback: precise gesture tap at skip button center (safe even when View is non-clickable inside full-screen ad!)
        return performCoordinateTap(svc, node)
    }

    private fun canTriggerRule(ruleKey: String, cdMs: Long, maxCount: Int, nowMs: Long): Boolean {
        val last = ruleCooldownMap[ruleKey] ?: 0L
        if (nowMs - last < cdMs.coerceAtLeast(500L)) return false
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
                .putBoolean(K_AUTO_UPDATE, cfg.autoUpdateEnabled)
                .putStringSet(K_EXCLUDED, cfg.excludedPackages)
                .putString(K_SUB_URL, cfg.subscriptionUrl)
                .putString(K_SUB_NAME, cfg.subscriptionName)
                .putInt(K_SUB_VER, cfg.subscriptionVersion)
                .putString(K_CHECK_URL, cfg.checkUpdateUrl)
                .putLong(K_LAST_UPDATED, cfg.lastUpdatedAtMs)
                .putLong(K_LAST_CHECKED, cfg.lastCheckedAtMs)
                .putString(K_LAST_STATUS, cfg.lastUpdateStatus)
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
            autoUpdateEnabled = prefs.getBoolean(K_AUTO_UPDATE, true),
            excludedPackages = prefs.getStringSet(K_EXCLUDED, emptySet())?.toSet().orEmpty(),
            subscriptionUrl = prefs.getString(K_SUB_URL, "").orEmpty(),
            subscriptionName = prefs.getString(K_SUB_NAME, "").orEmpty(),
            subscriptionVersion = prefs.getInt(K_SUB_VER, 0),
            checkUpdateUrl = prefs.getString(K_CHECK_URL, "").orEmpty(),
            lastUpdatedAtMs = prefs.getLong(K_LAST_UPDATED, 0L),
            lastCheckedAtMs = prefs.getLong(K_LAST_CHECKED, 0L),
            lastUpdateStatus = prefs.getString(K_LAST_STATUS, "").orEmpty(),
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
        private const val K_AUTO_UPDATE = "auto_update"
        private const val K_EXCLUDED = "excluded"
        private const val K_SUB_URL = "sub_url"
        private const val K_SUB_NAME = "sub_name"
        private const val K_SUB_VER = "sub_version"
        private const val K_CHECK_URL = "check_update_url"
        private const val K_LAST_UPDATED = "last_updated_ms"
        private const val K_LAST_CHECKED = "last_checked_ms"
        private const val K_LAST_STATUS = "last_update_status"
        private const val K_TOTAL = "total_skip"
        private const val K_TODAY_KEY = "today_key"
        private const val K_TODAY_CNT = "today_cnt"

        private const val EVAL_THROTTLE_MS = 140L
        private const val SPLASH_WINDOW_MS = 6_500L
        private const val SPLASH_DELAYED_RECHECK_MS = 320L
        private const val SPLASH_SECOND_RECHECK_MS = 580L
        private const val PRE_KEY_WINDOW_MS = 15_000L
        private const val AUTO_UPDATE_INTERVAL_MS = 6L * 60L * 60L * 1_000L // 6 hours
        private const val AUTO_UPDATE_POLL_MS = 60L * 60L * 1_000L // 1 hour wakeup check
        private const val MAX_CLICKABLE_PARENT_AREA_RATIO = 0.42
        private const val MAX_CUSTOM_TARGET_AREA_RATIO = 0.48
        private const val MAX_BFS_NODES = 600
        private const val MAX_DESCENDANT_NODES = 260
        private const val MAX_ANCESTOR_HOPS = 32
        private const val MAX_SUBSCRIPTION_BYTES = 12 * 1024 * 1024
        private const val MAX_SUBSCRIPTION_REDIRECTS = 3
        private const val MAX_SUBSCRIPTION_CHARS = 12_000_000
        private const val MAX_STORED_CUSTOM_RULES = 12_000

        internal fun normalizeSubscriptionUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val ghBlob = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE).find(trimmed)
            if (ghBlob != null) {
                return "https://raw.githubusercontent.com/${ghBlob.groupValues[1]}/${ghBlob.groupValues[2]}/${ghBlob.groupValues[3]}"
            }
            return trimmed
        }

        internal fun resolveRelativeUrl(baseUrl: String, relativeOrAbsolute: String): String {
            val rel = relativeOrAbsolute.trim()
            if (rel.isEmpty()) return ""
            if (rel.startsWith("http://", ignoreCase = true) || rel.startsWith("https://", ignoreCase = true)) {
                return normalizeSubscriptionUrl(rel)
            }
            if (baseUrl.isBlank()) return ""
            return runCatching { URI(baseUrl).resolve(rel).toString() }.getOrDefault("")
        }

        internal fun deriveSiblingVersionUrl(subUrl: String): String {
            val clean = subUrl.trim()
            if (clean.isBlank() || clean.contains(".version.json", ignoreCase = true)) return ""
            return if (clean.endsWith(".json5", ignoreCase = true)) {
                clean.dropLast(6) + ".version.json5"
            } else if (clean.endsWith(".json", ignoreCase = true)) {
                clean.dropLast(5) + ".version.json"
            } else {
                ""
            }
        }

        internal fun extractVersionFromMetadata(rawMeta: String): Int? = runCatching {
            val parser = Json { ignoreUnknownKeys = true; isLenient = true }
            val trimmed = rawMeta.removePrefix("\uFEFF").trim()
            val el = runCatching { parser.parseToJsonElement(trimmed) }.getOrNull()
                ?: runCatching { parser.parseToJsonElement(normalizeJson5ToStrictJson(trimmed)) }.getOrNull()
            (el as? JsonObject)?.get("version")?.let { (it as? JsonPrimitive)?.intOrNull }
        }.getOrNull()

        /**
         * Converts real-world GKD JSON5 subscriptions (UTF-8 BOM, `//` & `/* */` comments, single-quoted strings,
         * unquoted object keys, trailing commas before `}` or `]`, line continuations, leading `+` / `.` numbers)
         * into clean strict JSON so `kotlinx.serialization.json.Json` parses AIsouler / lisonge / Adpro / custom GKD
         * subscriptions reliably in one single O(N) streaming pass.
         */
        internal fun normalizeJson5ToStrictJson(input: String): String {
            val src = input.removePrefix("\uFEFF").trim()
            if (src.isEmpty()) return src
            val n = src.length
            val out = StringBuilder(n + 64)
            var i = 0
            var expectingKey = false
            val containerStack = ArrayDeque<Char>() // '{' or '['

            fun peekNextNonWsOrComment(start: Int): Char? {
                var p = start
                while (p < n) {
                    val c = src[p]
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                        p++
                    } else if (c == '/' && p + 1 < n && src[p + 1] == '/') {
                        p += 2
                        while (p < n && src[p] != '\n') p++
                    } else if (c == '/' && p + 1 < n && src[p + 1] == '*') {
                        p += 2
                        while (p + 1 < n && !(src[p] == '*' && src[p + 1] == '/')) p++
                        p = (p + 2).coerceAtMost(n)
                    } else {
                        return c
                    }
                }
                return null
            }

            while (i < n) {
                val ch = src[i]
                if (ch == '/' && i + 1 < n && src[i + 1] == '/') {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                    continue
                }
                if (ch == '/' && i + 1 < n && src[i + 1] == '*') {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                    continue
                }
                if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                    out.append(ch)
                    i++
                    continue
                }
                if (ch == '"' || ch == '\'') {
                    val quote = ch
                    out.append('"')
                    i++
                    while (i < n) {
                        val c = src[i]
                        if (c == '\\' && i + 1 < n) {
                            val next = src[i + 1]
                            when (next) {
                                '\n' -> { i += 2; continue }
                                '\r' -> {
                                    i += if (i + 2 < n && src[i + 2] == '\n') 3 else 2
                                    continue
                                }
                                '\'' -> { out.append('\''); i += 2; continue }
                                '"' -> { out.append("\\\""); i += 2; continue }
                                '\\', '/', 'b', 'f', 'n', 'r', 't', 'u' -> {
                                    out.append('\\').append(next)
                                    i += 2
                                    continue
                                }
                                else -> {
                                    out.append("\\\\").append(next)
                                    i += 2
                                    continue
                                }
                            }
                        }
                        if (c == quote) {
                            i++
                            break
                        }
                        when (c) {
                            '"' -> out.append("\\\"")
                            '\n' -> out.append("\\n")
                            '\r' -> out.append("\\r")
                            '\t' -> out.append("\\t")
                            else -> if (c.code < 0x20) out.append("\\u%04x".format(c.code)) else out.append(c)
                        }
                        i++
                    }
                    out.append('"')
                    expectingKey = false
                    continue
                }
                when (ch) {
                    '{' -> {
                        containerStack.addLast('{')
                        out.append('{')
                        expectingKey = true
                        i++
                    }
                    '[' -> {
                        containerStack.addLast('[')
                        out.append('[')
                        expectingKey = false
                        i++
                    }
                    '}', ']' -> {
                        if (containerStack.isNotEmpty()) containerStack.removeLast()
                        out.append(ch)
                        expectingKey = false
                        i++
                    }
                    ',' -> {
                        val nextSig = peekNextNonWsOrComment(i + 1)
                        if (nextSig != '}' && nextSig != ']') {
                            out.append(',')
                            expectingKey = containerStack.lastOrNull() == '{'
                        } else {
                            expectingKey = false
                        }
                        i++
                    }
                    ':' -> {
                        out.append(':')
                        expectingKey = false
                        i++
                    }
                    else -> {
                        if (expectingKey && (ch.isLetter() || ch == '_' || ch == '$')) {
                            val start = i
                            while (i < n && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
                            val key = src.substring(start, i)
                            out.append('"').append(key).append('"')
                            expectingKey = false
                        } else if (ch == '+' && i + 1 < n && (src[i + 1].isDigit() || src[i + 1] == '.')) {
                            i++
                        } else if (ch == '.' && i + 1 < n && src[i + 1].isDigit()) {
                            out.append("0.")
                            i++
                        } else if (ch == '0' && i + 2 < n && (src[i + 1] == 'x' || src[i + 1] == 'X')) {
                            val start = i + 2
                            var end = start
                            while (end < n && src[end].lowercaseChar() in "0123456789abcdef") end++
                            val hexVal = src.substring(start, end).toLongOrNull(16)
                            if (hexVal != null) {
                                out.append(hexVal)
                                i = end
                            } else {
                                out.append(ch)
                                i++
                            }
                        } else {
                            out.append(ch)
                            i++
                        }
                    }
                }
            }
            return out.toString()
        }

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

        /** Curated high-precision built-in splash skip ViewIds across 45+ top mainstream apps. */
        private val APP_SPLASH_VIEW_IDS: Map<String, List<String>> = mapOf(
            "tv.danmaku.bili" to listOf("tv.danmaku.bili:id/count_down", "tv.danmaku.bili:id/skip"),
            "com.xingin.xhs" to listOf("com.xingin.xhs:id/skip", "com.xingin.xhs:id/tv_skip"),
            "com.taobao.taobao" to listOf("com.taobao.taobao:id/uik_splash_skip_btn"),
            "com.taobao.litetao" to listOf("com.taobao.litetao:id/skip_btn", "com.taobao.litetao:id/tv_skip"),
            "com.taobao.idlefish" to listOf("com.taobao.idlefish:id/splash_skip", "com.taobao.idlefish:id/tv_skip"),
            "com.jingdong.app.mall" to listOf("com.jingdong.app.mall:id/ad_skip", "com.jingdong.app.mall:id/skip"),
            "com.xunmeng.pinduoduo" to listOf("com.xunmeng.pinduoduo:id/skip", "com.xunmeng.pinduoduo:id/tv_skip"),
            "com.achievo.vipshop" to listOf("com.achievo.vipshop:id/skip_btn", "com.achievo.vipshop:id/tv_skip"),
            "com.fanli.android.fans" to listOf("com.fanli.android.fans:id/skip_btn", "com.fanli.android.fans:id/tv_skip"),
            "com.sina.weibo" to listOf("com.sina.weibo:id/btn_skip", "com.sina.weibo:id/tv_skip"),
            "com.zhihu.android" to listOf("com.zhihu.android:id/btn_skip", "com.zhihu.android:id/skip_btn"),
            "com.netease.cloudmusic" to listOf("com.netease.cloudmusic:id/skipBtn", "com.netease.cloudmusic:id/skip"),
            "com.tencent.qqmusic" to listOf("com.tencent.qqmusic:id/skip_btn"),
            "com.ximalaya.ting.android" to listOf("com.ximalaya.ting.android:id/main_tv_skip", "com.ximalaya.ting.android:id/skip_btn"),
            "com.baidu.searchbox" to listOf("com.baidu.searchbox:id/skip_btn", "com.baidu.searchbox:id/splash_skip"),
            "com.baidu.netdisk" to listOf("com.baidu.netdisk:id/countdown", "com.baidu.netdisk:id/skip_btn"),
            "com.baidu.netdisk.samsung" to listOf("com.baidu.netdisk.samsung:id/countdown", "com.baidu.netdisk.samsung:id/skip_btn"),
            "com.quark.browser" to listOf("com.quark.browser:id/skip_btn", "com.quark.browser:id/tv_skip"),
            "com.UCMobile" to listOf("com.UCMobile:id/skip_btn", "com.UCMobile:id/tv_skip"),
            "com.autonavi.minimap" to listOf("com.autonavi.minimap:id/skip_btn"),
            "com.baidu.BaiduMap" to listOf("com.baidu.BaiduMap:id/skip_btn", "com.baidu.BaiduMap:id/tv_skip"),
            "com.sankuai.meituan" to listOf("com.sankuai.meituan:id/skip_btn", "com.sankuai.meituan:id/tv_skip"),
            "com.dianping.v1" to listOf("com.dianping.v1:id/skip_btn", "com.dianping.v1:id/tv_skip"),
            "me.ele" to listOf("me.ele:id/skip_btn", "me.ele:id/tv_skip"),
            "ctrip.android.view" to listOf("ctrip.android.view:id/skip_btn", "ctrip.android.view:id/tv_skip"),
            "com.tongcheng.android" to listOf("com.tongcheng.android:id/skip_btn", "com.tongcheng.android:id/tv_skip"),
            "com.MobileTicket" to listOf("com.MobileTicket:id/tv_skip", "com.MobileTicket:id/skip_btn"),
            "com.wuba" to listOf("com.wuba:id/skip_btn", "com.wuba:id/tv_skip"),
            "com.ss.android.ugc.aweme" to listOf("com.ss.android.ugc.aweme:id/skip_btn", "com.ss.android.ugc.aweme:id/tt_splash_skip_btn"),
            "com.ss.android.ugc.aweme.lite" to listOf("com.ss.android.ugc.aweme.lite:id/skip_btn", "com.ss.android.ugc.aweme.lite:id/tt_splash_skip_btn"),
            "com.smile.gifmaker" to listOf("com.smile.gifmaker:id/splash_skip_btn", "com.smile.gifmaker:id/ksad_splash_skip_view"),
            "com.kuaishou.nebula" to listOf("com.kuaishou.nebula:id/splash_skip_btn", "com.kuaishou.nebula:id/ksad_splash_skip_view"),
            "com.ss.android.article.news" to listOf("com.ss.android.article.news:id/tt_splash_skip_btn", "com.ss.android.article.news:id/skip_btn"),
            "com.phoenix.read" to listOf("com.phoenix.read:id/tt_splash_skip_btn", "com.phoenix.read:id/skip_btn"),
            "com.tencent.qqlive" to listOf("com.tencent.qqlive:id/skip_btn"),
            "com.qiyi.video" to listOf("com.qiyi.video:id/skip_btn"),
            "com.youku.phone" to listOf("com.youku.phone:id/skip_btn"),
            "com.hunantv.imgo.activity" to listOf("com.hunantv.imgo.activity:id/skip_btn", "com.hunantv.imgo.activity:id/tv_skip"),
            "com.hunantv.imgo.samsung" to listOf("com.hunantv.imgo.samsung:id/skip_btn", "com.hunantv.imgo.samsung:id/tv_skip"),
            "air.tv.douyu.android" to listOf("air.tv.douyu.android:id/skip_btn", "air.tv.douyu.android:id/tv_skip"),
            "com.duowan.kiwi" to listOf("com.duowan.kiwi:id/skip_btn", "com.duowan.kiwi:id/tv_skip"),
            "com.hexin.plat.android" to listOf("com.hexin.plat.android:id/skip_btn", "com.hexin.plat.android:id/tv_skip"),
            "com.cmbchina.ccd.pluto.cmbActivity" to listOf("com.cmbchina.ccd.pluto.cmbActivity:id/skip_btn", "com.cmbchina.ccd.pluto.cmbActivity:id/tv_skip"),
            "com.icoolme.android.weather" to listOf("com.icoolme.android.weather:id/skip_btn", "com.icoolme.android.weather:id/tv_skip"),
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
            if (r.isEmpty || r.width() < 20 || r.height() < 16) return false
            val areaRatio = (r.width().toLong() * r.height().toLong()).toDouble() / (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            if (areaRatio > 0.18) return false
            val yRatio = r.centerY().toDouble() / screenH
            return yRatio <= 0.30 || yRatio >= 0.70
        }

        private fun isSafePopupButtonBounds(node: AccessibilityNodeInfo, screenW: Int, screenH: Int): Boolean {
            if (!node.isVisibleToUser) return false
            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }
            if (r.isEmpty || r.width() < 14 || r.height() < 14) return false
            val areaRatio = (r.width().toLong() * r.height().toLong()).toDouble() / (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            return areaRatio <= 0.32
        }

        private fun isSafeCustomTargetBounds(node: GkdNodeView, screenW: Int, screenH: Int): Boolean {
            if (!node.isVisibleToUser) return false
            val w = node.width
            val h = node.height
            if (w < 6 || h < 6) return false
            val areaRatio = (w.toLong() * h.toLong()).toDouble() / (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            return areaRatio <= MAX_CUSTOM_TARGET_AREA_RATIO
        }

        internal fun matchesActivityFilter(
            currentActivity: String,
            activityIds: List<String>,
            excludeActivityIds: List<String>,
            windowClass: String = "",
        ): Boolean {
            fun matchesOne(candidate: String, patternRaw: String): Boolean {
                if (candidate.isBlank() || patternRaw.isBlank()) return false
                val rawPat = patternRaw.trim()
                val candidatesToTry = if (rawPat.contains("/.")) {
                    listOf(rawPat.replace("/.", "."), rawPat.substringAfter('/'))
                } else if (rawPat.contains('/')) {
                    listOf(rawPat.replace("/", "."), rawPat.substringAfter('/'))
                } else {
                    listOf(rawPat)
                }
                for (pat in candidatesToTry) {
                    if (pat.isBlank()) continue
                    if (candidate.equals(pat, ignoreCase = true)) return true
                    if (candidate.endsWith(pat, ignoreCase = true)) {
                        if (pat.startsWith(".")) return true
                        val prefixIdx = candidate.length - pat.length - 1
                        if (prefixIdx < 0 || candidate[prefixIdx] == '.' || candidate[prefixIdx] == '$') return true
                    }
                }
                return false
            }

            if (excludeActivityIds.any { ex ->
                    matchesOne(currentActivity, ex) || (windowClass.isNotBlank() && matchesOne(windowClass, ex))
                }
            ) {
                return false
            }
            if (activityIds.isEmpty()) return true
            return activityIds.any { inc ->
                matchesOne(currentActivity, inc) || (windowClass.isNotBlank() && matchesOne(windowClass, inc))
            }
        }

        // =========================================================================
        // GKD v2 Selector AST Parser & Tree Evaluator
        // =========================================================================

        internal fun evaluateSelectorOnTree(
            root: GkdNodeView,
            rawSelector: String,
            pkg: String,
            screenW: Int = 1080,
            screenH: Int = 2400,
            requireSafeBounds: Boolean = false,
        ): GkdNodeView? {
            val parsed = parseGkdSelector(rawSelector)
            return findNodeMatchingSelectorView(root, parsed, pkg, screenW, screenH, requireSafeBounds)
        }

        internal fun findNodeMatchingSelectorView(
            root: GkdNodeView,
            sel: ParsedSelector,
            pkg: String,
            screenW: Int,
            screenH: Int,
            requireSafeBounds: Boolean = true,
        ): GkdNodeView? {
            if (sel.orBranches.isNotEmpty()) {
                for (branch in sel.orBranches) {
                    val hit = findNodeMatchingSelectorView(root, branch, pkg, screenW, screenH, requireSafeBounds)
                    if (hit != null) return hit
                }
                return null
            }

            val atoms = ArrayList<ParsedSelector>(4)
            val links = ArrayList<Triple<SelectorCombinator, StepSpec, Boolean>>(4)
            var cursor: ParsedSelector? = sel
            while (cursor != null && atoms.size < 16) {
                atoms.add(cursor)
                val next = cursor.nextSelector ?: cursor.childSelector
                if (next != null) {
                    val comb = cursor.nextCombinator ?: SelectorCombinator.CHILD
                    val spec = cursor.nextStepSpec
                    links.add(Triple(comb, spec, cursor.nextIsContextAncestor))
                }
                cursor = next
            }
            if (atoms.isEmpty()) return null

            // Official GKD target selection:
            //  1) Explicit `@` atom always wins.
            //  2) Otherwise if `<<` context-ancestor combinator is present, target is immediately left of first `<<`.
            //  3) Otherwise rightmost atom.
            val explicitTargetIdx = atoms.indexOfFirst { it.isTarget }
            val firstContextAncestorIdx = links.indexOfFirst { it.third }
            val targetIdx = when {
                explicitTargetIdx >= 0 -> explicitTargetIdx
                firstContextAncestorIdx >= 0 -> firstContextAncestorIdx
                else -> atoms.lastIndex
            }

            fun isValidTarget(node: GkdNodeView?): Boolean {
                if (node == null || !node.isVisibleToUser || node.isEditable) return false
                return !requireSafeBounds || isSafeCustomTargetBounds(node, screenW, screenH)
            }

            fun tryFromAnchor(anchorIdx: Int, anchorNode: GkdNodeView): GkdNodeView? {
                if (!matchesSingleSelectorView(anchorNode, atoms[anchorIdx], pkg)) return null
                val matched = arrayOfNulls<GkdNodeView>(atoms.size)
                matched[anchorIdx] = anchorNode
                if (!matchChainRightView(atoms, links, anchorIdx, matched, pkg)) return null
                if (!matchChainLeftView(atoms, links, anchorIdx, matched, pkg)) return null
                val targetNode = matched[targetIdx]
                return if (isValidTarget(targetNode)) targetNode else null
            }

            // QuickFind acceleration: pick the most selective atom with extractable vid/id/text keys
            val quickPlan = selectBestQuickFindAnchor(atoms)
            if (quickPlan != null) {
                val (anchorIdx, hints) = quickPlan
                val candidates = ArrayList<GkdNodeView>(16)
                for ((kind, value) in hints) {
                    when (kind) {
                        QuickHintKind.VID -> {
                            val fullId = if (value.contains(":id/")) value else "$pkg:id/$value"
                            candidates.addAll(root.quickFindByViewId(fullId))
                        }
                        QuickHintKind.FULL_ID -> {
                            candidates.addAll(root.quickFindByViewId(value))
                        }
                        QuickHintKind.TEXT -> {
                            candidates.addAll(root.quickFindByText(value))
                        }
                    }
                }
                for (cand in candidates) {
                    val hit = tryFromAnchor(anchorIdx, cand)
                    if (hit != null) return hit
                }
            }

            // Generous BFS traversal (up to 600 nodes) for regex / desc / class / structural selectors
            val q = ArrayDeque<GkdNodeView>()
            q.addLast(root)
            var visited = 0
            while (q.isNotEmpty() && visited++ < MAX_BFS_NODES) {
                val n = q.removeFirst()
                val hit = tryFromAnchor(0, n)
                if (hit != null) return hit
                val cnt = n.childCount
                for (i in 0 until cnt) {
                    n.child(i)?.let(q::addLast)
                }
            }
            return null
        }

        private enum class QuickHintKind { VID, FULL_ID, TEXT }

        private fun selectBestQuickFindAnchor(atoms: List<ParsedSelector>): Pair<Int, List<Pair<QuickHintKind, String>>>? {
            var bestIdx = -1
            var bestPriority = Int.MAX_VALUE
            var bestHints: List<Pair<QuickHintKind, String>> = emptyList()
            for (idx in atoms.indices) {
                val atom = atoms[idx]
                val vidHints = extractQuickHints(atom, QuickHintKind.VID)
                if (vidHints.isNotEmpty() && bestPriority > 1) {
                    bestPriority = 1
                    bestIdx = idx
                    bestHints = vidHints
                    break
                }
                val idHints = extractQuickHints(atom, QuickHintKind.FULL_ID)
                if (idHints.isNotEmpty() && bestPriority > 2) {
                    bestPriority = 2
                    bestIdx = idx
                    bestHints = idHints
                }
                val textHints = extractQuickHints(atom, QuickHintKind.TEXT)
                if (textHints.isNotEmpty() && bestPriority > 3) {
                    bestPriority = 3
                    bestIdx = idx
                    bestHints = textHints
                }
            }
            return if (bestIdx >= 0 && bestHints.isNotEmpty()) bestIdx to bestHints else null
        }

        private fun extractQuickHints(atom: ParsedSelector, kind: QuickHintKind): List<Pair<QuickHintKind, String>> {
            val out = LinkedHashSet<Pair<QuickHintKind, String>>()
            fun walk(expr: PredicateExpr, allowOr: Boolean): Boolean {
                return when (expr) {
                    is PredicateExpr.And -> {
                        expr.items.any { walk(it, allowOr = true) }
                    }
                    is PredicateExpr.Or -> {
                        if (!allowOr) return false
                        val sub = ArrayList<Pair<QuickHintKind, String>>()
                        for (branch in expr.items) {
                            val before = out.size
                            if (!walk(branch, allowOr = true) || out.size == before) {
                                // Only safe to QuickFind an OR if EVERY branch yields a QuickFind key
                                return false
                            }
                            sub.addAll(out.drop(before))
                        }
                        sub.isNotEmpty()
                    }
                    is PredicateExpr.Not -> false
                    is PredicateExpr.Compare -> {
                        val key = expr.attrPath.lowercase(Locale.ROOT)
                        val v = expr.rawValue
                        if (v.isBlank() || (!expr.isQuoted && v.equals("null", ignoreCase = true))) return false
                        when (kind) {
                            QuickHintKind.VID -> if (key == "vid" && (expr.op == "=" || expr.op == "==")) {
                                out.add(QuickHintKind.VID to v)
                                true
                            } else false
                            QuickHintKind.FULL_ID -> if (key == "id" && (expr.op == "=" || expr.op == "==") && v.contains(":id/")) {
                                out.add(QuickHintKind.FULL_ID to v)
                                true
                            } else false
                            QuickHintKind.TEXT -> if (key == "text" && (expr.op == "=" || expr.op == "==" || expr.op == "*=" || expr.op == "^=")) {
                                out.add(QuickHintKind.TEXT to v)
                                true
                            } else false
                        }
                    }
                }
            }
            for (pred in atom.predicates) {
                walk(pred, allowOr = true)
            }
            if (out.isEmpty()) {
                when (kind) {
                    QuickHintKind.VID -> atom.vid?.takeIf { it.isNotBlank() }?.let { out.add(QuickHintKind.VID to it) }
                    QuickHintKind.FULL_ID -> atom.idContains?.takeIf { it.contains(":id/") }?.let { out.add(QuickHintKind.FULL_ID to it) }
                    QuickHintKind.TEXT -> (atom.textEquals ?: atom.textContains ?: atom.textStartsWith)
                        ?.takeIf { it.isNotBlank() }?.let { out.add(QuickHintKind.TEXT to it) }
                }
            }
            return out.toList()
        }

        private fun matchChainRightView(
            atoms: List<ParsedSelector>,
            links: List<Triple<SelectorCombinator, StepSpec, Boolean>>,
            idx: Int,
            matched: Array<GkdNodeView?>,
            pkg: String,
        ): Boolean {
            if (idx >= atoms.lastIndex) return true
            val current = matched[idx] ?: return false
            val (comb, spec, _) = links[idx]
            val nextAtom = atoms[idx + 1]
            for (cand in stepNodesView(current, comb, spec)) {
                if (matchesSingleSelectorView(cand, nextAtom, pkg)) {
                    matched[idx + 1] = cand
                    if (matchChainRightView(atoms, links, idx + 1, matched, pkg)) return true
                }
            }
            matched[idx + 1] = null
            return false
        }

        private fun matchChainLeftView(
            atoms: List<ParsedSelector>,
            links: List<Triple<SelectorCombinator, StepSpec, Boolean>>,
            idx: Int,
            matched: Array<GkdNodeView?>,
            pkg: String,
        ): Boolean {
            if (idx <= 0) return true
            val current = matched[idx] ?: return false
            val (comb, spec, _) = links[idx - 1]
            val prevAtom = atoms[idx - 1]
            for (cand in stepNodesView(current, invertCombinator(comb), spec)) {
                if (matchesSingleSelectorView(cand, prevAtom, pkg)) {
                    matched[idx - 1] = cand
                    if (matchChainLeftView(atoms, links, idx - 1, matched, pkg)) return true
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

        private fun stepNodesView(
            node: GkdNodeView,
            comb: SelectorCombinator,
            spec: StepSpec,
        ): List<GkdNodeView> {
            return when (comb) {
                SelectorCombinator.CHILD -> {
                    when (spec) {
                        is StepSpec.Exact -> {
                            val maxDepth = (spec.steps.maxOrNull() ?: 1).coerceIn(1, 12)
                            val out = ArrayList<GkdNodeView>()
                            var frontier = listOf(node)
                            for (depth in 1..maxDepth) {
                                val next = ArrayList<GkdNodeView>()
                                for (cur in frontier) {
                                    val cnt = cur.childCount
                                    for (i in 0 until cnt) {
                                        cur.child(i)?.let { next.add(it) }
                                        if (next.size >= 160) break
                                    }
                                    if (next.size >= 160) break
                                }
                                if (depth in spec.steps) out.addAll(next)
                                frontier = next
                                if (frontier.isEmpty()) break
                            }
                            out
                        }
                        is StepSpec.RangeAny -> stepNodesView(node, SelectorCombinator.DESCENDANT, spec)
                    }
                }
                SelectorCombinator.PARENT -> {
                    when (spec) {
                        is StepSpec.Exact -> {
                            val maxDepth = (spec.steps.maxOrNull() ?: 1).coerceIn(1, MAX_ANCESTOR_HOPS)
                            val out = ArrayList<GkdNodeView>(spec.steps.size)
                            var cur: GkdNodeView? = node
                            for (depth in 1..maxDepth) {
                                cur = cur?.parent() ?: break
                                if (depth in spec.steps) out.add(cur)
                            }
                            out
                        }
                        is StepSpec.RangeAny -> stepNodesView(node, SelectorCombinator.ANCESTOR, spec)
                    }
                }
                SelectorCombinator.NEXT_SIBLING, SelectorCombinator.PREV_SIBLING -> {
                    val parent = node.parent() ?: return emptyList()
                    val count = parent.childCount
                    val myIdx = node.indexInParent()
                    if (myIdx < 0 || myIdx >= count) return emptyList()
                    val out = ArrayList<GkdNodeView>()
                    val dir = if (comb == SelectorCombinator.NEXT_SIBLING) 1 else -1
                    when (spec) {
                        is StepSpec.Exact -> {
                            for (k in spec.steps) {
                                val targetIdx = myIdx + dir * k
                                if (targetIdx in 0 until count) {
                                    parent.child(targetIdx)?.let(out::add)
                                }
                            }
                        }
                        is StepSpec.RangeAny -> {
                            var k = spec.minStep.coerceAtLeast(1)
                            while (true) {
                                val targetIdx = myIdx + dir * k
                                if (targetIdx !in 0 until count) break
                                if (spec.matches(k)) {
                                    parent.child(targetIdx)?.let(out::add)
                                }
                                k++
                            }
                        }
                    }
                    out
                }
                SelectorCombinator.DESCENDANT -> {
                    val out = ArrayList<GkdNodeView>()
                    val q = ArrayDeque<Pair<GkdNodeView, Int>>()
                    val cnt0 = node.childCount
                    for (i in 0 until cnt0) node.child(i)?.let { q.addLast(it to 1) }
                    var visited = 0
                    while (q.isNotEmpty() && visited++ < MAX_DESCENDANT_NODES) {
                        val (cur, depth) = q.removeFirst()
                        val matchesDepth = when (spec) {
                            is StepSpec.Exact -> depth in spec.steps
                            is StepSpec.RangeAny -> spec.matches(depth)
                        }
                        if (matchesDepth) out.add(cur)
                        val maxAllowed = if (spec is StepSpec.Exact) spec.steps.maxOrNull() ?: 12 else 18
                        if (depth < maxAllowed) {
                            val cnt = cur.childCount
                            for (i in 0 until cnt) cur.child(i)?.let { q.addLast(it to (depth + 1)) }
                        }
                    }
                    out
                }
                SelectorCombinator.ANCESTOR -> {
                    val out = ArrayList<GkdNodeView>()
                    var cur = node.parent()
                    var depth = 1
                    while (cur != null && depth <= MAX_ANCESTOR_HOPS) {
                        val matchesDepth = when (spec) {
                            is StepSpec.Exact -> depth in spec.steps
                            is StepSpec.RangeAny -> spec.matches(depth)
                        }
                        if (matchesDepth) out.add(cur)
                        cur = cur.parent()
                        depth++
                    }
                    out
                }
            }
        }

        internal fun matchesSingleSelectorView(
            node: GkdNodeView,
            sel: ParsedSelector,
            pkg: String = "",
        ): Boolean {
            if (sel.className.isNotBlank()) {
                val cls = node.className
                if (!cls.equals(sel.className, ignoreCase = true) &&
                    !cls.endsWith(".${sel.className}", ignoreCase = true)
                ) {
                    return false
                }
            }
            if (sel.predicates.isNotEmpty()) {
                for (pred in sel.predicates) {
                    if (!evalPredicate(node, pred, pkg)) return false
                }
                return true
            }
            // Legacy direct-field fallback (for synthetically constructed ParsedSelector objects)
            if (sel.requireClickable && !node.isClickable) return false
            val txt = node.text?.trim().orEmpty()
            val desc = node.desc?.trim().orEmpty()
            val id = node.viewId.orEmpty()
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

        private fun evalPredicate(node: GkdNodeView, expr: PredicateExpr, pkg: String): Boolean = when (expr) {
            is PredicateExpr.And -> expr.items.all { evalPredicate(node, it, pkg) }
            is PredicateExpr.Or -> expr.items.any { evalPredicate(node, it, pkg) }
            is PredicateExpr.Not -> !evalPredicate(node, expr.inner, pkg)
            is PredicateExpr.Compare -> evalCompare(node, expr, pkg)
        }

        private fun resolveAttrValue(node: GkdNodeView, path: String, pkg: String): Any? {
            val clean = path.trim()
            var target: GkdNodeView? = node
            var rest = clean

            // Support chained `parent.` and `getChild(k).` prefixes (common in AIsouler selectors!)
            while (target != null) {
                when {
                    rest.startsWith("parent.") -> {
                        target = target.parent()
                        rest = rest.removePrefix("parent.")
                    }
                    rest.startsWith("getChild(") -> {
                        val close = rest.indexOf(')')
                        if (close <= 9) return null
                        val idx = rest.substring(9, close).trim().toIntOrNull() ?: return null
                        target = target.child(idx)
                        rest = rest.substring(close + 1).removePrefix(".")
                    }
                    else -> break
                }
            }
            if (rest == "parent") return target?.parent()
            val t = target ?: return null

            return when (rest.lowercase(Locale.ROOT)) {
                "text" -> t.text
                "text.length" -> t.text?.length ?: 0
                "desc" -> t.desc
                "desc.length" -> t.desc?.length ?: 0
                "id" -> t.viewId
                "id.length" -> t.viewId?.length ?: 0
                "vid" -> t.viewId?.let { id ->
                    if (id.contains(":id/")) id.substringAfter(":id/") else id
                }
                "vid.length" -> t.viewId?.let { id ->
                    if (id.contains(":id/")) id.substringAfter(":id/").length else id.length
                } ?: 0
                "name" -> t.className
                "pkg", "packagename" -> t.pkgName ?: pkg
                "clickable" -> t.isClickable
                "visibletouser" -> t.isVisibleToUser
                "checkable" -> t.isCheckable
                "checked" -> t.isChecked
                "focusable" -> t.isFocusable
                "focused" -> t.isFocused
                "scrollable" -> t.isScrollable
                "longclickable" -> t.isLongClickable
                "selected" -> t.isSelected
                "enabled" -> t.isEnabled
                "editable" -> t.isEditable
                "childcount" -> t.childCount
                "index" -> t.indexInParent()
                "width" -> t.width
                "height" -> t.height
                "left" -> t.left
                "top" -> t.top
                "right" -> t.right
                "bottom" -> t.bottom
                "depth" -> {
                    var d = 0
                    var p = t.parent()
                    while (p != null && d < 64) {
                        d++
                        p = p.parent()
                    }
                    d
                }
                else -> null
            }
        }

        private fun resolveNumericRhs(node: GkdNodeView, rawVal: String, pkg: String): Double? {
            rawVal.toDoubleOrNull()?.let { return it }
            val trimmed = rawVal.trim()
            // Support GKD expressions like `parent.childCount.minus(1)` or `parent.childCount - 1`
            val minusCall = Regex("""^(.+)\.minus\((\d+)\)$""").find(trimmed)
            if (minusCall != null) {
                val base = (resolveAttrValue(node, minusCall.groupValues[1], pkg) as? Number)?.toDouble() ?: return null
                val sub = minusCall.groupValues[2].toDoubleOrNull() ?: return null
                return base - sub
            }
            val plusCall = Regex("""^(.+)\.plus\((\d+)\)$""").find(trimmed)
            if (plusCall != null) {
                val base = (resolveAttrValue(node, plusCall.groupValues[1], pkg) as? Number)?.toDouble() ?: return null
                val add = plusCall.groupValues[2].toDoubleOrNull() ?: return null
                return base + add
            }
            val binOp = Regex("""^([a-zA-Z0-9_.()]+)\s*([+-])\s*(\d+)$""").find(trimmed)
            if (binOp != null) {
                val base = (resolveAttrValue(node, binOp.groupValues[1], pkg) as? Number)?.toDouble() ?: return null
                val delta = binOp.groupValues[3].toDoubleOrNull() ?: return null
                return if (binOp.groupValues[2] == "-") base - delta else base + delta
            }
            return (resolveAttrValue(node, trimmed, pkg) as? Number)?.toDouble()
        }

        private fun evalCompare(node: GkdNodeView, cmp: PredicateExpr.Compare, pkg: String): Boolean {
            val lhs = resolveAttrValue(node, cmp.attrPath, pkg)
            val rhsRaw = cmp.rawValue

            // Null checks (`text=null`, `text!=null`, `parent=null`, `id=null`)
            if (!cmp.isQuoted && rhsRaw.equals("null", ignoreCase = true)) {
                val isNullOrMissing = when (lhs) {
                    null -> true
                    is String -> lhs.isEmpty()
                    else -> false
                }
                return when (cmp.op) {
                    "=", "==" -> isNullOrMissing
                    "!=" -> !isNullOrMissing
                    else -> false
                }
            }

            // Boolean checks (`clickable=true`, `visibleToUser=true`, `clickable=false`)
            if (!cmp.isQuoted && (rhsRaw.equals("true", ignoreCase = true) || rhsRaw.equals("false", ignoreCase = true))) {
                val expected = rhsRaw.equals("true", ignoreCase = true)
                val actual = lhs as? Boolean ?: return false
                return when (cmp.op) {
                    "=", "==" -> actual == expected
                    "!=" -> actual != expected
                    else -> false
                }
            }

            // Numeric comparisons (`<`, `<=`, `>`, `>=`, `=`, `!=` on numeric attributes)
            if (lhs is Number) {
                val lhsNum = lhs.toDouble()
                val rhsNum = resolveNumericRhs(node, rhsRaw, pkg) ?: return false
                return when (cmp.op) {
                    "=", "==" -> lhsNum == rhsNum
                    "!=" -> lhsNum != rhsNum
                    "<" -> lhsNum < rhsNum
                    "<=" -> lhsNum <= rhsNum
                    ">" -> lhsNum > rhsNum
                    ">=" -> lhsNum >= rhsNum
                    else -> false
                }
            }

            // String comparisons (`text`, `desc`, `id`, `vid`, `name`, `pkg`)
            val lhsStr = lhs as? String
            val actualStr = lhsStr.orEmpty()
            return when (cmp.op) {
                "=", "==" -> lhsStr != null && actualStr == rhsRaw
                "!=" -> lhsStr == null || actualStr != rhsRaw
                "*=" -> lhsStr != null && actualStr.contains(rhsRaw)
                "!*=" -> lhsStr == null || !actualStr.contains(rhsRaw)
                "^=" -> lhsStr != null && actualStr.startsWith(rhsRaw)
                "!^=" -> lhsStr == null || !actualStr.startsWith(rhsRaw)
                "$=" -> lhsStr != null && actualStr.endsWith(rhsRaw)
                "!$=" -> lhsStr == null || !actualStr.endsWith(rhsRaw)
                "~=" -> lhsStr != null && cmp.compiledRegex?.containsMatchIn(actualStr) == true
                "!~=" -> lhsStr == null || cmp.compiledRegex?.containsMatchIn(actualStr) != true
                else -> false
            }
        }

        /**
         * Parses standard GKD v2 selector syntax including:
         *  - Top-level `(A) || (B)` selector alternation
         *  - `@target` prefix on any segment
         *  - Combinators `>`/`>k`/`>(a,b)`/`>n`/`>>`, `<`/`<k`/`<(a,b)`/`<n`/`<<`/`<<n`, `+`/`+k`/`+(a,b)`/`+n`, `-`/`-k`/`-(a,b)`/`-n`, and whitespace descendant
         *  - Full boolean predicate trees (`&&`, `||`, `!(...)`, nested parens) inside `[...]`
         */
        internal fun parseGkdSelector(raw: String): ParsedSelector {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ParsedSelector()

            // 1) Split top-level `(selectorA) || (selectorB)` outside brackets & quotes
            val topOrParts = splitTopLevelOr(trimmed)
            if (topOrParts.size > 1) {
                val branches = topOrParts.map { part ->
                    parseGkdSelector(stripOuterMatchingParens(part.trim()))
                }
                return ParsedSelector(orBranches = branches)
            }
            val unwrapped = stripOuterMatchingParens(trimmed)
            if (unwrapped != trimmed) {
                return parseGkdSelector(unwrapped)
            }

            // 2) Tokenize selector chain into atoms and combinators
            val atomStrings = ArrayList<String>()
            val combinators = ArrayList<Triple<SelectorCombinator, StepSpec, Boolean>>()
            val buf = StringBuilder()
            var bracketDepth = 0
            var parenDepth = 0
            var quote: Char? = null
            var i = 0
            val n = unwrapped.length

            fun flushAtomIfAny(): Boolean {
                val t = buf.toString().trim()
                if (t.isNotEmpty()) {
                    atomStrings.add(t)
                    buf.setLength(0)
                    return true
                }
                return false
            }

            fun isStepQuantifierBoundary(idx: Int): Boolean {
                if (idx >= n) return true
                val c = unwrapped[idx]
                return c.isWhitespace() || c == '[' || c == '@' || c == '>' || c == '<' || c == '+' || c == '-'
            }

            fun parseStepSpecAfterCombinator(startIdx: Int): Pair<StepSpec, Int> {
                if (startIdx >= n || unwrapped[startIdx].isWhitespace()) {
                    return StepSpec.Exact(setOf(1)) to startIdx
                }
                val first = unwrapped[startIdx]
                // 1) Parenthesized quantifier: `(1,2)`, `(n+6)`, `(2n+1)` — only consume when inner text is a valid quantifier.
                if (first == '(') {
                    var p = startIdx + 1
                    var depth = 1
                    while (p < n && depth > 0) {
                        val c = unwrapped[p]
                        if (c == '(') depth++
                        else if (c == ')') depth--
                        p++
                    }
                    if (depth == 0) {
                        val inner = unwrapped.substring(startIdx + 1, p - 1).trim()
                        val validInner = inner.isNotEmpty() &&
                            inner.all { it.isDigit() || it == 'n' || it == 'N' || it == ',' || it == '+' || it == '-' || it.isWhitespace() } &&
                            inner.any { it.isDigit() || it == 'n' || it == 'N' }
                        if (validInner) {
                            return parseStepSpecToken(unwrapped.substring(startIdx, p)) to p
                        }
                    }
                    return StepSpec.Exact(setOf(1)) to startIdx
                }
                // 2) Numeric or `an+b` quantifier starting with digit (e.g. `2`, `2n`, `2n+1`) followed by boundary.
                if (first.isDigit()) {
                    var p = startIdx
                    while (p < n && unwrapped[p].isDigit()) p++
                    if (p < n && (unwrapped[p] == 'n' || unwrapped[p] == 'N')) {
                        p++
                        if (p < n && (unwrapped[p] == '+' || unwrapped[p] == '-')) {
                            val signPos = p
                            var q = p + 1
                            while (q < n && unwrapped[q].isDigit()) q++
                            if (q > signPos + 1) p = q
                        }
                    }
                    if (isStepQuantifierBoundary(p)) {
                        return parseStepSpecToken(unwrapped.substring(startIdx, p)) to p
                    }
                    return StepSpec.Exact(setOf(1)) to startIdx
                }
                // 3) `n` or `n+b` quantifier (ONLY when followed by boundary — never eat class names like `NavBar` or `TextView`!)
                if (first == 'n' || first == 'N') {
                    var p = startIdx + 1
                    if (p < n && (unwrapped[p] == '+' || unwrapped[p] == '-')) {
                        val signPos = p
                        var q = p + 1
                        while (q < n && unwrapped[q].isDigit()) q++
                        if (q > signPos + 1) p = q
                    }
                    if (isStepQuantifierBoundary(p)) {
                        return parseStepSpecToken(unwrapped.substring(startIdx, p)) to p
                    }
                }
                // Anything else (e.g. `FrameLayout>TextView[text="跳过"]` or `LinearLayout+ImageView`):
                // leave the following class name completely intact!
                return StepSpec.Exact(setOf(1)) to startIdx
            }

            while (i < n) {
                val ch = unwrapped[i]
                if (quote != null) {
                    buf.append(ch)
                    if (ch == '\\' && i + 1 < n) {
                        i++
                        buf.append(unwrapped[i])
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
                if (ch == '(') {
                    parenDepth++
                    buf.append(ch)
                    i++
                    continue
                }
                if (ch == ')') {
                    parenDepth = (parenDepth - 1).coerceAtLeast(0)
                    buf.append(ch)
                    i++
                    continue
                }
                if (parenDepth == 0 && (ch == '>' || ch == '<' || ch == '+' || ch == '-')) {
                    flushAtomIfAny()
                    val nextCh = unwrapped.getOrNull(i + 1)
                    val comb: SelectorCombinator
                    var isContextAnc = false
                    if (ch == '>' && nextCh == '>') {
                        comb = SelectorCombinator.DESCENDANT
                        i += 2
                    } else if (ch == '<' && nextCh == '<') {
                        comb = SelectorCombinator.ANCESTOR
                        isContextAnc = true
                        i += 2
                    } else {
                        comb = when (ch) {
                            '>' -> SelectorCombinator.CHILD
                            '<' -> SelectorCombinator.PARENT
                            '+' -> SelectorCombinator.NEXT_SIBLING
                            else -> SelectorCombinator.PREV_SIBLING
                        }
                        i++
                    }
                    val (spec, nextPos) = parseStepSpecAfterCombinator(i)
                    i = nextPos
                    val effectiveComb = when {
                        comb == SelectorCombinator.CHILD && spec is StepSpec.RangeAny -> SelectorCombinator.DESCENDANT
                        comb == SelectorCombinator.PARENT && spec is StepSpec.RangeAny -> SelectorCombinator.ANCESTOR
                        else -> comb
                    }
                    val effectiveSpec = if ((comb == SelectorCombinator.DESCENDANT || comb == SelectorCombinator.ANCESTOR) &&
                        spec is StepSpec.Exact && spec.steps == setOf(1)
                    ) {
                        StepSpec.RangeAny(minStep = 1)
                    } else {
                        spec
                    }
                    if (atomStrings.isNotEmpty()) {
                        combinators.add(Triple(effectiveComb, effectiveSpec, isContextAnc))
                    }
                    continue
                }
                // Whitespace descendant combinator (`ViewFactoryHolder FrameLayout` or `* [vid="..."]`)
                if (parenDepth == 0 && ch.isWhitespace()) {
                    var peek = i
                    while (peek < n && unwrapped[peek].isWhitespace()) peek++
                    val nextSig = unwrapped.getOrNull(peek)
                    if (buf.isNotBlank() &&
                        nextSig != null &&
                        nextSig != '>' && nextSig != '<' && nextSig != '+' && nextSig != '-'
                    ) {
                        flushAtomIfAny()
                        combinators.add(Triple(SelectorCombinator.DESCENDANT, StepSpec.RangeAny(minStep = 1), false))
                    }
                    i = peek
                    continue
                }
                buf.append(ch)
                i++
            }
            flushAtomIfAny()
            if (atomStrings.isEmpty()) return ParsedSelector()

            var chain: ParsedSelector? = null
            for (idx in atomStrings.lastIndex downTo 0) {
                val link = if (idx < combinators.size && chain != null) combinators[idx] else null
                chain = parseSingleSelectorPart(
                    part = atomStrings[idx],
                    next = chain,
                    nextCombinator = link?.first,
                    nextStepSpec = link?.second ?: StepSpec.Exact(setOf(1)),
                    nextIsContextAncestor = link?.third ?: false,
                )
            }
            return chain ?: ParsedSelector()
        }

        private fun parseStepSpecToken(raw: String): StepSpec {
            val clean = raw.trim().removePrefix("(").removeSuffix(")").trim()
            if (clean.isEmpty()) return StepSpec.Exact(setOf(1))
            if (clean.equals("n", ignoreCase = true)) return StepSpec.RangeAny(minStep = 1)
            // Polynomial `an+b` or `an-b` or `n±b` (e.g. `n+6`, `2n+1`, `2n-1`)
            val poly = Regex("""^(\d*)n(?:([+-])(\d+))?$""", RegexOption.IGNORE_CASE).find(clean)
            if (poly != null) {
                val a = poly.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val sign = poly.groupValues[2]
                val mag = poly.groupValues[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
                val b = if (sign == "-") -mag else mag
                var firstStep = a + b
                if (firstStep < 1) {
                    val needed = (1 - firstStep + a - 1) / a
                    firstStep += needed * a
                }
                return StepSpec.RangeAny(minStep = firstStep.coerceAtLeast(1), mod = a, rem = 0)
            }
            // Comma-separated tuple `(1,2,3)` or single number `2`
            val nums = clean.split(',').mapNotNull { it.trim().toIntOrNull()?.coerceIn(1, 16) }.toSet()
            if (nums.isNotEmpty()) return StepSpec.Exact(nums)
            return StepSpec.Exact(setOf(1))
        }

        private fun splitTopLevelOr(s: String): List<String> {
            val parts = ArrayList<String>()
            val cur = StringBuilder()
            var bracketDepth = 0
            var parenDepth = 0
            var quote: Char? = null
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (quote != null) {
                    cur.append(ch)
                    if (ch == '\\' && i + 1 < s.length) {
                        i++
                        cur.append(s[i])
                    } else if (ch == quote) {
                        quote = null
                    }
                    i++
                    continue
                }
                when (ch) {
                    '"', '\'' -> { quote = ch; cur.append(ch) }
                    '[' -> { bracketDepth++; cur.append(ch) }
                    ']' -> { bracketDepth = (bracketDepth - 1).coerceAtLeast(0); cur.append(ch) }
                    '(' -> { parenDepth++; cur.append(ch) }
                    ')' -> { parenDepth = (parenDepth - 1).coerceAtLeast(0); cur.append(ch) }
                    '|' -> {
                        if (bracketDepth == 0 && parenDepth == 0 && s.getOrNull(i + 1) == '|') {
                            val piece = cur.toString().trim()
                            if (piece.isNotEmpty()) parts.add(piece)
                            cur.setLength(0)
                            i += 2
                            continue
                        }
                        cur.append(ch)
                    }
                    else -> cur.append(ch)
                }
                i++
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) parts.add(tail)
            return parts
        }

        private fun stripOuterMatchingParens(s: String): String {
            var cur = s.trim()
            while (cur.startsWith("(") && cur.endsWith(")")) {
                var depth = 0
                var quote: Char? = null
                var wrapsAll = true
                for (i in cur.indices) {
                    val c = cur[i]
                    if (quote != null) {
                        if (c == '\\' && i + 1 < cur.length) continue
                        if (c == quote) quote = null
                    } else {
                        if (c == '"' || c == '\'') quote = c
                        else if (c == '(') depth++
                        else if (c == ')') {
                            depth--
                            if (depth == 0 && i < cur.lastIndex) {
                                wrapsAll = false
                                break
                            }
                        }
                    }
                }
                if (!wrapsAll || depth != 0) break
                cur = cur.substring(1, cur.length - 1).trim()
            }
            return cur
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

        /** Recursive-descent boolean expression parser for GKD bracket predicates `[a=1 && (b*=2 || !(c="x"))]`. */
        private fun parsePredicateExpr(raw: String): PredicateExpr? {
            val s = stripOuterMatchingParens(raw.trim())
            if (s.isEmpty()) return null

            // Split by top-level `||`
            val orParts = splitBinaryLogicalOp(s, '|')
            if (orParts.size > 1) {
                val sub = orParts.mapNotNull { parsePredicateExpr(it) }
                return when (sub.size) {
                    0 -> null
                    1 -> sub[0]
                    else -> PredicateExpr.Or(sub)
                }
            }

            // Split by top-level `&&`
            val andParts = splitBinaryLogicalOp(s, '&')
            if (andParts.size > 1) {
                val sub = andParts.mapNotNull { parsePredicateExpr(it) }
                return when (sub.size) {
                    0 -> null
                    1 -> sub[0]
                    else -> PredicateExpr.And(sub)
                }
            }

            // Unary negation `!(...)` or `!expr`
            if (s.startsWith("!")) {
                val inner = parsePredicateExpr(s.substring(1).trim()) ?: return null
                return PredicateExpr.Not(inner)
            }

            // Atomic comparison: `attrPath op value`
            val opMatch = ATOMIC_COMPARE_REGEX.find(s) ?: return null
            val attrPath = opMatch.groupValues[1].trim()
            val op = opMatch.groupValues[2].trim()
            val rawValToken = opMatch.groupValues[3].trim()
            val isQuoted = (rawValToken.startsWith("\"") && rawValToken.endsWith("\"") && rawValToken.length >= 2) ||
                (rawValToken.startsWith("'") && rawValToken.endsWith("'") && rawValToken.length >= 2)
            val unquoted = if (isQuoted) unescapeSelectorString(rawValToken.substring(1, rawValToken.length - 1)) else rawValToken
            val compiledRegex = if (op == "~=" || op == "!~=") {
                runCatching { Regex(unquoted) }.getOrNull()
                    ?: runCatching { Regex(unquoted, RegexOption.IGNORE_CASE) }.getOrNull()
            } else null

            return PredicateExpr.Compare(
                attrPath = attrPath,
                op = op,
                rawValue = unquoted,
                isQuoted = isQuoted,
                compiledRegex = compiledRegex,
            )
        }

        private val ATOMIC_COMPARE_REGEX = Regex(
            """^([a-zA-Z0-9_.()]+)\s*(!\*=|!\^=|!\$=|!~=|\*=|\^=|\$=|~=|!=|==|<=|>=|=|<|>)\s*(.+)$""",
        )

        private fun unescapeSelectorString(s: String): String {
            if (!s.contains('\\')) return s
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (val nxt = s[i + 1]) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        '\\' -> out.append('\\')
                        '"' -> out.append('"')
                        '\'' -> out.append('\'')
                        else -> { out.append('\\').append(nxt) }
                    }
                    i += 2
                } else {
                    out.append(c)
                    i++
                }
            }
            return out.toString()
        }

        private fun splitBinaryLogicalOp(s: String, opChar: Char): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var parenDepth = 0
            var quote: Char? = null
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (quote != null) {
                    cur.append(ch)
                    if (ch == '\\' && i + 1 < s.length) {
                        i++
                        cur.append(s[i])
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
                if (ch == '(') {
                    parenDepth++
                    cur.append(ch)
                    i++
                    continue
                }
                if (ch == ')') {
                    parenDepth = (parenDepth - 1).coerceAtLeast(0)
                    cur.append(ch)
                    i++
                    continue
                }
                if (parenDepth == 0 && ch == opChar && s.getOrNull(i + 1) == opChar) {
                    val piece = cur.toString().trim()
                    if (piece.isNotEmpty()) out.add(piece)
                    cur.setLength(0)
                    i += 2
                    continue
                }
                cur.append(ch)
                i++
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) out.add(tail)
            return out
        }

        private fun parseSingleSelectorPart(
            part: String,
            next: ParsedSelector?,
            nextCombinator: SelectorCombinator?,
            nextStepSpec: StepSpec,
            nextIsContextAncestor: Boolean,
        ): ParsedSelector {
            val trimmed = part.trim()
            val isTarget = trimmed.startsWith("@")
            val body = if (isTarget) trimmed.removePrefix("@").trim() else trimmed
            val className = body.substringBefore('[').trim().takeIf { it != "*" && it.isNotEmpty() }.orEmpty()

            // Populate both full AST predicates AND legacy convenience fields for unit-test compatibility
            val predicates = ArrayList<PredicateExpr>()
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

            fun harvestLegacyHints(expr: PredicateExpr) {
                when (expr) {
                    is PredicateExpr.And -> expr.items.forEach(::harvestLegacyHints)
                    is PredicateExpr.Compare -> {
                        val k = expr.attrPath.lowercase(Locale.ROOT)
                        val v = expr.rawValue
                        when (k) {
                            "text" -> if (expr.isQuoted || !v.equals("null", ignoreCase = true)) {
                                when (expr.op) {
                                    "=", "==" -> textEq = v
                                    "*=" -> textContains = v
                                    "^=" -> textStarts = v
                                    "$=" -> textEnds = v
                                    "~=" -> textRegex = expr.compiledRegex
                                }
                            }
                            "text.length" -> {
                                val num = v.toIntOrNull()
                                if (num != null) {
                                    when (expr.op) {
                                        "<=" -> maxLen = num
                                        "<" -> maxLen = (num - 1).coerceAtLeast(0)
                                        ">=" -> minLen = num
                                        ">" -> minLen = num + 1
                                    }
                                }
                            }
                            "vid" -> if (expr.op == "=" || expr.op == "==") vid = v
                            "id" -> if (expr.op == "=" || expr.op == "==" || expr.op == "*=") idContains = v
                            "desc" -> if (expr.isQuoted || !v.equals("null", ignoreCase = true)) {
                                when (expr.op) {
                                    "=", "==" -> descEq = v
                                    "*=" -> descContains = v
                                }
                            }
                            "clickable" -> if ((expr.op == "=" || expr.op == "==") && v.equals("true", ignoreCase = true)) {
                                clickable = true
                            }
                        }
                    }
                    else -> Unit
                }
            }

            for (block in extractBracketBlocks(body)) {
                val ast = parsePredicateExpr(block)
                if (ast != null) {
                    predicates.add(ast)
                    harvestLegacyHints(ast)
                }
            }

            val primaryStep = when (nextStepSpec) {
                is StepSpec.Exact -> nextStepSpec.primaryStep
                is StepSpec.RangeAny -> nextStepSpec.minStep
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
                nextCombinatorStep = primaryStep,
                nextStepSpec = nextStepSpec,
                nextIsContextAncestor = nextIsContextAncestor,
                nextSelector = next,
                descEquals = descEq,
                minTextLength = minLen,
                predicates = predicates,
            )
        }

        /** Backwards-compatible wrapper returning `(subscriptionName, rules)`. */
        internal fun parseGkdSubscriptionJson(rawJson: String): Pair<String, List<GkdCustomRule>> {
            val sub = parseGkdSubscriptionFull(rawJson)
            return sub.name to sub.rules
        }

        /**
         * Parses a complete standard GKD JSON or JSON5 subscription payload (full subscription with `globalGroups`
         * and `apps`, single app, single group, or array) into [ParsedSubscription] including `version`,
         * `checkUpdateUrl`, global app exclusions, `preKeys`/`key`, `matchTime`, `actionDelay`, and `action`.
         */
        internal fun parseGkdSubscriptionFull(rawJson: String): ParsedSubscription = runCatching {
            val trimmed = rawJson.removePrefix("\uFEFF").trim()
            if (trimmed.isEmpty() || trimmed.startsWith("<!DOCTYPE", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
                return@runCatching ParsedSubscription("")
            }
            val parser = Json { ignoreUnknownKeys = true; isLenient = true }
            val rootEl = runCatching { parser.parseToJsonElement(trimmed) }.getOrNull()
                ?: runCatching { parser.parseToJsonElement(normalizeJson5ToStrictJson(trimmed)) }.getOrNull()
                ?: return@runCatching ParsedSubscription("")

            val out = mutableListOf<GkdCustomRule>()

            fun extractStringList(el: JsonElement?): List<String> = when (el) {
                is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let(::listOf).orEmpty()
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                else -> emptyList()
            }

            fun extractIntList(el: JsonElement?): List<Int> = when (el) {
                is JsonPrimitive -> el.intOrNull?.let(::listOf).orEmpty()
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                else -> emptyList()
            }

            fun extractLongOrNull(el: JsonElement?): Long? {
                val prim = el as? JsonPrimitive ?: return null
                return prim.longOrNull ?: prim.intOrNull?.toLong()
            }

            fun extractGlobalExcludedApps(gObj: JsonObject): List<String> {
                val arr = gObj["apps"] as? JsonArray ?: return emptyList()
                val excluded = ArrayList<String>()
                for (el in arr) {
                    val o = el as? JsonObject ?: continue
                    val id = (o["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val en = (o["enable"] as? JsonPrimitive)?.booleanOrNull
                    if (id.isNotEmpty() && en == false) {
                        excluded.add(id)
                    }
                }
                return excluded
            }

            fun collectOneGroup(appId: String, gIdx: Int, gObj: JsonObject, isGlobal: Boolean) {
                if ((gObj["enable"] as? JsonPrimitive)?.booleanOrNull == false) return
                val gKey = (gObj["key"] as? JsonPrimitive)?.intOrNull ?: gIdx
                val gName = (gObj["name"] as? JsonPrimitive)?.contentOrNull?.ifBlank { "规则组#$gIdx" } ?: "规则组#$gIdx"
                val gActivities = extractStringList(gObj["activityIds"])
                val gExclude = extractStringList(gObj["excludeActivityIds"])
                val gExcludeApps = if (isGlobal) extractGlobalExcludedApps(gObj) else emptyList()
                val gCd = extractLongOrNull(gObj["actionCd"]) ?: 1_600L
                val gDelay = extractLongOrNull(gObj["actionDelay"]) ?: 0L
                val gMatchTime = extractLongOrNull(gObj["matchTime"]) ?: 0L
                val gMax = (gObj["actionMaximum"] as? JsonPrimitive)?.intOrNull ?: 3
                val gAction = (gObj["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "click" }
                val gOrder = (gObj["order"] as? JsonPrimitive)?.intOrNull ?: 0
                val gFastQuery = (gObj["fastQuery"] as? JsonPrimitive)?.booleanOrNull ?: false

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
                                id = "gkd_${appId}_${gKey}_$rIdx",
                                appId = appId,
                                groupName = gName,
                                selector = sel,
                                matchSelectors = listOf(sel),
                                activityIds = gActivities,
                                excludeActivityIds = gExclude,
                                excludeAppIds = gExcludeApps,
                                actionCdMs = gCd.coerceIn(500L, 15_000L),
                                actionDelayMs = gDelay.coerceIn(0L, 3_000L),
                                matchTimeMs = gMatchTime.coerceIn(0L, 60_000L),
                                actionMaximum = gMax.coerceIn(1, 20),
                                action = gAction,
                                order = gOrder,
                                groupKey = gKey,
                                fastQuery = gFastQuery,
                                isGlobal = isGlobal,
                            )
                        }
                        return@forEachIndexed
                    }
                    val rObj = (rEl as? JsonObject) ?: return@forEachIndexed
                    if ((rObj["enable"] as? JsonPrimitive)?.booleanOrNull == false) return@forEachIndexed
                    val matches = extractStringList(rObj["matches"])
                    val anyMatches = extractStringList(rObj["anyMatches"])
                    val excludeMatches = extractStringList(rObj["excludeMatches"])
                    if (matches.isEmpty() && anyMatches.isEmpty()) return@forEachIndexed
                    val rActs = extractStringList(rObj["activityIds"]).ifEmpty { gActivities }
                    val rExcl = extractStringList(rObj["excludeActivityIds"]).ifEmpty { gExclude }
                    val cd = extractLongOrNull(rObj["actionCd"]) ?: gCd
                    val delayMs = extractLongOrNull(rObj["actionDelay"]) ?: gDelay
                    val matchTime = extractLongOrNull(rObj["matchTime"]) ?: gMatchTime
                    val max = (rObj["actionMaximum"] as? JsonPrimitive)?.intOrNull ?: gMax
                    val action = (rObj["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { gAction }
                    val rKey = (rObj["key"] as? JsonPrimitive)?.intOrNull
                    val preKeys = extractIntList(rObj["preKeys"])
                    val rFastQuery = (rObj["fastQuery"] as? JsonPrimitive)?.booleanOrNull ?: gFastQuery
                    out += GkdCustomRule(
                        id = "gkd_${appId}_${gKey}_${rKey ?: rIdx}",
                        appId = appId,
                        groupName = gName,
                        selector = matches.lastOrNull() ?: anyMatches.firstOrNull().orEmpty(),
                        matchSelectors = matches,
                        anyMatchSelectors = anyMatches,
                        excludeSelectors = excludeMatches,
                        activityIds = rActs,
                        excludeActivityIds = rExcl,
                        excludeAppIds = gExcludeApps,
                        actionCdMs = cd.coerceIn(500L, 15_000L),
                        actionDelayMs = delayMs.coerceIn(0L, 3_000L),
                        matchTimeMs = matchTime.coerceIn(0L, 60_000L),
                        actionMaximum = max.coerceIn(1, 20),
                        action = action,
                        order = gOrder,
                        groupKey = gKey,
                        key = rKey,
                        preKeys = preKeys,
                        fastQuery = rFastQuery,
                        isGlobal = isGlobal,
                    )
                }
            }

            fun collectGroups(appId: String, groupsArr: JsonArray?, isGlobal: Boolean) {
                if (groupsArr == null) return
                val objs = groupsArr.mapNotNull { it as? JsonObject }
                objs.forEachIndexed { gIdx, gObj ->
                    // Strictly respect `enable: false` on every rule group — NEVER silently force-enable disabled groups!
                    if ((gObj["enable"] as? JsonPrimitive)?.booleanOrNull == false) return@forEachIndexed
                    collectOneGroup(appId, gIdx, gObj, isGlobal)
                }
            }

            var subName = ""
            var subVersion = 0
            var checkUpdateUrl = ""
            when (rootEl) {
                is JsonObject -> {
                    subName = (rootEl["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    subVersion = (rootEl["version"] as? JsonPrimitive)?.intOrNull ?: 0
                    checkUpdateUrl = (rootEl["checkUpdateUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    collectGroups("*", rootEl["globalGroups"] as? JsonArray, isGlobal = true)
                    val appsArr = rootEl["apps"] as? JsonArray
                    appsArr?.forEach { appEl ->
                        val aObj = (appEl as? JsonObject) ?: return@forEach
                        val appId = (aObj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (appId.isNotEmpty()) {
                            collectGroups(appId, aObj["groups"] as? JsonArray, isGlobal = false)
                        }
                    }
                    if (out.isEmpty()) {
                        val singleAppId = (rootEl["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (rootEl["groups"] is JsonArray) {
                            collectGroups(singleAppId.ifBlank { "*" }, rootEl["groups"] as? JsonArray, isGlobal = singleAppId.isBlank())
                        } else if (rootEl["rules"] != null) {
                            val resolvedAppId = singleAppId.takeIf { it.contains('.') } ?: "*"
                            collectOneGroup(resolvedAppId, 0, rootEl, isGlobal = resolvedAppId == "*")
                        } else if (rootEl["matches"] != null || rootEl["anyMatches"] != null) {
                            val resolvedAppId = singleAppId.takeIf { it.contains('.') } ?: "*"
                            val wrapGroup = JsonObject(
                                mapOf(
                                    "name" to JsonPrimitive(subName.ifBlank { "自定义规则" }),
                                    "rules" to JsonArray(listOf(rootEl)),
                                ),
                            )
                            collectOneGroup(resolvedAppId, 0, wrapGroup, isGlobal = resolvedAppId == "*")
                        }
                    }
                }
                is JsonArray -> {
                    subName = "自定义 GKD 规则集"
                    rootEl.forEachIndexed { idx, el ->
                        val obj = el as? JsonObject ?: return@forEachIndexed
                        val appId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        when {
                            obj["groups"] is JsonArray -> collectGroups(appId.ifBlank { "*" }, obj["groups"] as? JsonArray, isGlobal = appId.isBlank())
                            obj["rules"] != null -> {
                                val resolvedAppId = appId.takeIf { it.contains('.') } ?: "*"
                                collectOneGroup(resolvedAppId, idx, obj, isGlobal = resolvedAppId == "*")
                            }
                            obj["matches"] != null || obj["anyMatches"] != null -> {
                                val resolvedAppId = appId.takeIf { it.contains('.') } ?: "*"
                                collectOneGroup(
                                    resolvedAppId,
                                    idx,
                                    JsonObject(mapOf("name" to JsonPrimitive("规则#$idx"), "rules" to JsonArray(listOf(obj)))),
                                    isGlobal = resolvedAppId == "*",
                                )
                            }
                        }
                    }
                }
                else -> return@runCatching ParsedSubscription("")
            }
            ParsedSubscription(
                name = subName,
                version = subVersion,
                checkUpdateUrl = checkUpdateUrl,
                rules = out,
            )
        }.getOrDefault(ParsedSubscription(""))
    }
}
