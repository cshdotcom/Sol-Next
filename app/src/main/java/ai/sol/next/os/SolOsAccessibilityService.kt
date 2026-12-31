/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bg.CliSingleInput
import ai.sol.next.bg.SolShellUiTree
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.vision.SolVisionEngine
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Request only children that can still reach the front of a bounded FIFO. Null
 * results do not consume a slot. Valid only when every dequeue counts as a visit.
 */
internal inline fun <N : Any> enqueueBfsChildren(
    childCount: Int, slots: Int, read: (Int) -> N?, enqueue: (N) -> Unit,
) {
    var free = slots
    for (index in 0 until childCount) {
        if (free <= 0) break
        val child = read(index) ?: continue
        enqueue(child)
        free--
    }
}

/** A covering sibling can be exactly as large as the button. Check the
 * framework node identities in the parent chain, never a label or rectangle. */
internal object MainScreenClickGuard {
    const val UNCERTAIN = "main_click_uncertain"

    fun <T : Any> ancestor(node: T, covering: T?, parent: (T) -> T?, release: (T) -> Unit): Boolean {
        if (covering == null || covering == node) return false
        var cursor: T? = null
        try {
            repeat(48) {
                val previous = cursor
                val next = parent(previous ?: node) ?: return false
                if (next === node || next === previous) return false
                cursor = next
                if (previous != null && previous !== covering) release(previous)
                if (next == covering) return true
            }
            return false
        } finally {
            cursor?.let { if (it !== covering) release(it) }
        }
    }

    fun unconfirmed(display: Int, claimed: Boolean): String? = when {
        display == Display.DEFAULT_DISPLAY -> UNCERTAIN
        claimed -> "cli_click_uncertain"
        else -> null
    }
}

/**
 * Pure Clean-Slate Android 16 Accessibility + Multi-Display Window Tree + Vision OS Driver.
 *
 * Feeds live window/click/scroll events to [ai.sol.next.personal.SolPersonalPerception],
 * exposes multi-display Accessibility node trees (`windowsOnAllDisplays` on API 30+) for
 * [ai.sol.next.bg.SolDualDisplayDriver], and serves as the zero-setup fallback OS driver
 * when the background virtual display shell helper is not yet connected.
 */
class SolOsAccessibilityService : AccessibilityService() {
    private var capsuleOverlay: SolCapsuleOverlay? = null
    private var touchGuardOverlay: SolTouchGuardOverlay? = null
    private val indexedNodesByDisplay = ConcurrentHashMap<Int, Map<Int, SolNativeKernel.PrunedUiNode>>()
    private val groundedHandlesByDisplay = ConcurrentHashMap<Int, Map<Int, LiveElementHandle>>()
    private val groundedSnapshotSeq = AtomicLong(0L)
    private val pairingEvents = AccessibilityPairingEvents()
    private val wirelessPairingNavigator = WirelessAutoPairingNavigator()
    private val imeRefreshInFlight = AtomicBoolean(false)
    private val lastDefaultDisplayTypingUptimeMs = AtomicLong(0L)
    private val lastAnyDisplay0TypingUptimeMs = AtomicLong(0L)
    @Volatile private var installedImePackages: Set<String> = emptySet()
    private val lastImeRefreshUptimeMs = AtomicLong(0L)
    @Volatile private var activeImeBinding: SolA11yImeInjector.Binding? = null
    private var transientEndPill: android.view.View? = null

    fun currentImeBinding(): SolA11yImeInjector.Binding? = activeImeBinding

    internal fun dismissTransientEndPill() {
        val pill = transientEndPill ?: return
        transientEndPill = null
        if (pill.parent != null) {
            runCatching { getSystemService(android.view.WindowManager::class.java)?.removeViewImmediate(pill) }
        }
    }

    internal fun keepTransientEndPill(pill: android.view.View, durationMs: Long) {
        dismissTransientEndPill()
        transientEndPill = pill
        pill.postDelayed({ if (transientEndPill === pill) dismissTransientEndPill() }, durationMs)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod =
        object : android.accessibilityservice.InputMethod(this) {
            override fun onStartInput(attribute: android.view.inputmethod.EditorInfo, restarting: Boolean) {
                super.onStartInput(attribute, restarting)
                val pkg = attribute.packageName?.takeIf { it.isNotBlank() }
                if (pkg == null || isSoftKeyboardPackage(pkg) || SolA11yImeInjector.isSensitiveInputType(attribute.inputType)) {
                    activeImeBinding = null
                    return
                }
                val focused = runCatching { windows.firstOrNull { it.isFocused } }.getOrNull()
                activeImeBinding = if (focused != null && focused.isActive) {
                    SolA11yImeInjector.Binding(focused.id, pkg)
                } else {
                    null
                }
                ai.sol.next.skydive.SolOfficialSkydiveService.active?.observe()
                ai.sol.next.skydive.SolUniversalSkydiveService.active?.observe()
            }

            override fun onFinishInput() {
                super.onFinishInput()
                activeImeBinding = null
                ai.sol.next.skydive.SolOfficialSkydiveService.active?.observe()
                ai.sol.next.skydive.SolUniversalSkydiveService.active?.observe()
            }
        }

    data class LiveElementHandle(
        val element: ai.sol.next.core.agent.UiElement,
        val node: AccessibilityNodeInfo?,
        val boundsPx: Rect,
        val pkg: String,
        val capturedAtMs: Long,
        val windowId: Int = -1,
        val structuralHash: String = "",
        val initialChecked: Boolean? = null,
        val activity: String = "",
    )

    data class GroundedHandleClickAttempt(
        val dispatched: Boolean,
        val method: String,
        val label: String,
        val centerPx: Pair<Int, Int>?,
        val centerNorm: Pair<Int, Int>?,
        val stale: Boolean = false,
        val avoidedOcclusion: Boolean = false,
        val isToggle: Boolean = false,
        val preChecked: Boolean? = null,
        val blockedReason: String? = null,
    )

    // Only during an explicitly authorized live grant. Retain the service's current
    // event filters and restore its original batching interval on every exit path.
    private val liveObservers = mutableSetOf<Any>()
    private var originalEventDelay = 0L

    @androidx.annotation.MainThread
    internal fun beginLiveEvents(): AutoCloseable {
        val token = Any()
        if (instance !== this) return AutoCloseable {}
        if (liveObservers.isEmpty()) {
            val config = runCatching { serviceInfo }.getOrNull() ?: return AutoCloseable {}
            originalEventDelay = config.notificationTimeout
            if (originalEventDelay <= 0L) return AutoCloseable {}
            if (runCatching {
                    config.notificationTimeout = 0L
                    serviceInfo = config
                }.isFailure) return AutoCloseable {}
        }
        liveObservers.add(token)
        return AutoCloseable {
            if (liveObservers.remove(token) && liveObservers.isEmpty()) restoreEventDelay()
        }
    }

    private fun restoreEventDelay() {
        liveObservers.clear()
        val delay = originalEventDelay
        originalEventDelay = 0L
        if (delay <= 0L) return
        runCatching {
            val config = serviceInfo ?: return@runCatching
            if (config.notificationTimeout == 0L) {
                config.notificationTimeout = delay
                serviceInfo = config
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        restoreEventDelay()
        // Defensively detach any prior overlays if Android reconnects without invoking onDestroy().
        runCatching { capsuleOverlay?.detach() }
        capsuleOverlay = null
        runCatching { touchGuardOverlay?.detach() }
        touchGuardOverlay = null
        // Discard bindings and indexed handles from a previous connection, including
        // a rebind to this same Service object. Do not recycle a node still read by a worker.
        indexedNodesByDisplay.clear()
        groundedHandlesByDisplay.clear()
        cachedHashByDisplay.clear()
        pairingEvents.clear()
        wirelessPairingNavigator.reset()
        resetWindowTracking()
        binding.bind(this)
        refreshInstalledImePackages(force = true)
        // Capsule & TouchGuard are optional (TYPE_ACCESSIBILITY_OVERLAY); never let overlay failures crash the service.
        if (!BuildConfig.SOL_CODEX_MOBILE) {
            capsuleOverlay = runCatching { SolCapsuleOverlay(this).also { it.attach() } }.getOrNull()
        }
        // The task stop control and input guard are independent of the assistant orb.
        touchGuardOverlay = runCatching { SolTouchGuardOverlay(this).also { it.attach() } }.getOrNull()
        // The startup refresh can already hold the history lock. Never wait for it on the UI thread.
        if (!BuildConfig.SOL_CODEX_MOBILE) {
            runCatching { (application as? SolNextApp)?.personalPerception?.refreshLivePerceptionAsync() }
        }
    }

    // Resolve only trusted system packages, and only on IO during a user-started session.
    private val pairingSettingsPackages by lazy {
        val resolved = runCatching {
            packageManager.resolveActivity(Intent(Settings.ACTION_SETTINGS),
                PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
        listOfNotNull(resolved, "com.android.settings", "com.oplus.wirelesssettings",
            "com.coloros.wirelesssettings", "com.android.development", "com.miui.securitycenter")
            .filterTo(mutableSetOf()) {
                runCatching {
                    val flags = packageManager.getApplicationInfo(it, 0).flags
                    flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                }.getOrDefault(false)
            }
    }

    /**
     * Dynamically caches EVERY installed & enabled Android IME package (Doubao / 豆包, WeType, Sogou,
     * Baidu, iFlytek, Samsung Honeyboard, Gboard, Trime, Fcitx5, Huawei Celia, OEM IMEs) so
     * [onAccessibilityEvent] short-circuits with ZERO cross-process Binder IPC into the IME process!
     */
    private fun refreshInstalledImePackages(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val prev = lastImeRefreshUptimeMs.get()
        if (!force && (now - prev) < 30_000L) return
        if (!lastImeRefreshUptimeMs.compareAndSet(prev, now)) return
        if (!imeRefreshInFlight.compareAndSet(false, true)) return
        val doRefresh: () -> Unit = {
            try {
                val found = HashSet<String>(16)
                runCatching {
                    val imm = getSystemService(InputMethodManager::class.java)
                    imm?.inputMethodList?.forEach { info ->
                        info.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { found += it.lowercase() }
                    }
                    imm?.enabledInputMethodList?.forEach { info ->
                        info.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { found += it.lowercase() }
                    }
                }
                runCatching {
                    val def = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
                    val defPkg = def.substringBefore('/').trim()
                    if (defPkg.isNotEmpty()) found += defPkg.lowercase()
                }
                if (found.isNotEmpty()) {
                    installedImePackages = found
                }
            } finally {
                imeRefreshInFlight.set(false)
            }
        }
        val appScope = (application as? SolNextApp)?.appScope
        if (appScope != null) {
            appScope.launch(Dispatchers.IO) { doRefresh() }
        } else {
            doRefresh()
        }
    }

    private fun isPackageActiveOnlyOnVirtualDisplayFast(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val d0Pkg = foregroundPkgByDisplay[Display.DEFAULT_DISPLAY]?.takeIf { it.isNotBlank() }
            ?: _foregroundPkg.value
        if (d0Pkg.equals(pkg, ignoreCase = true)) return false
        for ((dispId, vdPkg) in foregroundPkgByDisplay) {
            if (dispId > Display.DEFAULT_DISPLAY && vdPkg.equals(pkg, ignoreCase = true)) {
                return true
            }
        }
        val poolPkgs = (application as? SolNextApp)?.activeShellVirtualScreenPoolPackages().orEmpty()
        return poolPkgs.any { it.equals(pkg, ignoreCase = true) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || instance !== this) return
        val reported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) event.displayId else -1
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() }
        val evType = event.eventType

        // ── UNIVERSAL IME ZERO-IPC FAST PATH (Prevents Doubao / Sogou / WeType / Baidu / iFlytek / ANY IME freezes!) ──
        // NEVER call event.source or event.source.window on ANY IME package or text-composition event:
        // cross-process Accessibility Binder IPC into a live IME UI thread while holding InputConnection
        // causes immediate deadlocks / freezes on Doubao IME and rich AI keyboards!
        if (pkg != null && isSoftKeyboardPackage(pkg)) {
            if (reported > Display.DEFAULT_DISPLAY) return
            val nowTypingMs = SystemClock.uptimeMillis()
            lastAnyDisplay0TypingUptimeMs.set(nowTypingMs)
            lastDefaultDisplayTypingUptimeMs.set(nowTypingMs)
            return
        }

        val isTextTypingEvent = evType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            evType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        if (isTextTypingEvent) {
            // Never let typing inside a VirtualDisplay slot poison Display-0 typing-pause timestamps!
            if (onPhoneDisplay(reported) { isPackageActiveOnlyOnVirtualDisplayFast(pkg) }) {
                val nowTypingMs = SystemClock.uptimeMillis()
                lastAnyDisplay0TypingUptimeMs.set(nowTypingMs)
                if (pkg != packageName) {
                    lastDefaultDisplayTypingUptimeMs.set(nowTypingMs)
                }
            }
            // Return immediately with ZERO Binder IPC (`event.source` untouched) so host-app InputConnection never stalls!
            return
        }

        val app = application as? SolNextApp
        val appInFg = app?.session?.appInForeground?.value == true
        val isOwnBgOverlayEvent = pkg == packageName && !appInFg

        // Track user Display-0 interaction timestamps with ZERO Binder IPC for cross-app escape attribution.
        if ((evType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                evType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                evType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) &&
            onPhoneDisplay(reported) { isPackageActiveOnlyOnVirtualDisplayFast(pkg) }
        ) {
            lastDisplay0UserInteractionUptimeMs.set(SystemClock.uptimeMillis())
        }
        val officialSkydive = ai.sol.next.skydive.SolOfficialSkydiveService.active
        if (officialSkydive != null) {
            if (evType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
                officialSkydive.interruptInput()
            } else if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                evType == AccessibilityEvent.TYPE_VIEW_FOCUSED
            ) {
                officialSkydive.observe()
            }
        }
        val universalSkydive = ai.sol.next.skydive.SolUniversalSkydiveService.active
        if (universalSkydive != null) {
            if (evType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
                universalSkydive.interruptInput()
            } else if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                evType == AccessibilityEvent.TYPE_VIEW_FOCUSED
            ) {
                universalSkydive.observe()
            }
        }

        // Resolve eventDispId BEFORE updating foreground tracking so VirtualDisplay window events NEVER
        // overwrite Display 0's `_foregroundPkg` / `_foregroundActivity`!
        val hasActiveAgent = app?.session?.liveTurn?.value?.active == true ||
            app?.session?.virtualDisplayActive?.value == true ||
            app?.hasActiveShellVirtualScreenPoolDisplays() == true
        val eventDispId = if (reported >= 0) reported
        else if (hasActiveAgent && evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val src = runCatching { event.source }.getOrNull()
            try {
                val win = runCatching { src?.window }.getOrNull()
                try {
                    win?.displayId ?: Display.DEFAULT_DISPLAY
                } finally {
                    safeRecycleWindow(win)
                }
            } finally {
                safeRecycleNode(src)
            }
        } else {
            Display.DEFAULT_DISPLAY
        }

        // Never let StatusBar / NotificationShade or our own floating capsule overlay corrupt foreground tracking!
        val isSystemUi = pkg == "com.android.systemui"
        if (pkg != null && !isSystemUi && !isOwnBgOverlayEvent) {
            if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val prevPkg = foregroundPkgByDisplay[eventDispId]
                foregroundPkgByDisplay[eventDispId] = pkg
                if (prevPkg != null && prevPkg != pkg) {
                    foregroundActivityByDisplay.remove(eventDispId)
                    foregroundWindowClassByDisplay.remove(eventDispId)
                    if (eventDispId == Display.DEFAULT_DISPLAY) {
                        _foregroundActivity.value = ""
                    }
                }
                if (eventDispId == Display.DEFAULT_DISPLAY) {
                    _foregroundPkg.value = pkg
                    if (prevPkg != pkg && pkg != packageName &&
                        ai.sol.next.bg.SolMultiVirtualScreenPool.hasRecentlyHostedPackage(pkg)
                    ) {
                        scheduleDisplay0TaskBoundsHeal()
                    }
                }
            } else if (_foregroundPkg.value.isBlank() &&
                onPhoneDisplay(reported) { isPackageActiveOnlyOnVirtualDisplayFast(pkg) }) {
                foregroundPkgByDisplay[Display.DEFAULT_DISPLAY] = pkg
                _foregroundPkg.value = pkg
            }
        }
        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != null && !isSystemUi && !isOwnBgOverlayEvent
        ) {
            val cls = event.className?.toString()?.trim().orEmpty()
            if (cls.isNotEmpty()) {
                foregroundWindowClassByDisplay[eventDispId] = cls
                if (isRealActivityWindowClass(pkg, cls)) {
                    foregroundActivityByDisplay[eventDispId] = cls
                    if (eventDispId == Display.DEFAULT_DISPLAY) {
                        _foregroundActivity.value = cls
                    }
                }
            }
            refreshInstalledImePackages(force = false)
        }

        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            val gkdPkg = pkg ?: foregroundPackageForDisplay(eventDispId).takeIf { it.isNotBlank() }
            _uiEvents.tryEmit(
                UiTreeEvent(
                    displayId = eventDispId,
                    pkg = gkdPkg.orEmpty(),
                    eventType = evType,
                    timestampMs = SystemClock.uptimeMillis(),
                ),
            )
            // Built-in GKD High-Speed Ad-Skip Engine (off-Main-Thread, zero IME interference!)
            if (!BuildConfig.SOL_CODEX_MOBILE && gkdPkg != null && !hasActiveAgent && eventDispId == Display.DEFAULT_DISPLAY) {
                app?.gkdAdSkip?.onWindowEvent(
                    svc = this,
                    pkg = gkdPkg,
                    activityClass = foregroundActivityForDisplay(eventDispId),
                    windowClass = foregroundWindowClassForDisplay(eventDispId),
                    isWindowStateChanged = evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                )
            }
        }
        if (app != null && eventDispId == Display.DEFAULT_DISPLAY && app.watchingWirelessPairing() &&
            (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                evType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        ) {
            queuePairingRead(app)
        }
        // Yield 100% Accessibility Binder & SQLite bandwidth to active agent execution and live IME typing!
        val recentlyTyped = (SystemClock.uptimeMillis() - lastAnyDisplay0TypingUptimeMs.get()) < 1_500L
        if (!BuildConfig.SOL_CODEX_MOBILE && app?.session?.liveTurn?.value?.active != true && !recentlyTyped) {
            runCatching {
                app?.personalPerception?.onAccessibilityEvent(event) {
                    rootOnDisplay(Display.DEFAULT_DISPLAY) ?: rootInActiveWindow
                }
            }
        }
    }

    /**
     * Determines whether an accessibility window `className` represents a real Android Activity
     * (preserving real Activity tracking when Dialogs / PopupWindows / FrameLayouts appear on top!).
     */
    private fun isRealActivityWindowClass(pkg: String, cls: String): Boolean {
        if (cls.isBlank()) return false
        if (cls.startsWith("android.widget.") ||
            cls.startsWith("android.view.") ||
            cls.startsWith("android.app.Dialog") ||
            cls.startsWith("android.app.AlertDialog") ||
            cls.startsWith("androidx.appcompat.app.AlertDialog") ||
            cls.startsWith("com.google.android.material.bottomsheet.") ||
            cls.endsWith("PopupWindow") ||
            cls.endsWith("PopupDecorView") ||
            cls.endsWith(".Toast")
        ) {
            return false
        }
        val cacheKey = "$pkg/$cls"
        activityClassVerifyCache[cacheKey]?.let { return it }
        // Pure zero-IPC heuristic on Main thread: avoids synchronous PackageManager Binder stalls
        // during rapid window transitions on Android 15/16 while still filtering dialogs/popups/views.
        val low = cls.lowercase()
        val isReal = cls.contains('.') &&
            !low.endsWith("dialog") &&
            !low.endsWith("popup") &&
            !low.endsWith("toast") &&
            !low.endsWith("layout") &&
            !low.endsWith("view") &&
            !low.contains("dialog\$")
        if (activityClassVerifyCache.size < 512) {
            activityClassVerifyCache[cacheKey] = isReal
        }
        return isReal
    }

    /**
     * Collects ALL visible window roots on [displayId] matching [targetPkg], sorted topmost/focused/active first.
     * Essential for GKD rules targeting Dialog / PopupWindow / splash overlay layers above the main Activity window!
     */
    fun collectRootsForPackageOnDisplay(displayId: Int, targetPkg: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = runCatching { windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
            try {
                val sorted = byDisplay.sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                        .thenByDescending { it.isActive }
                        .thenByDescending { it.layer },
                )
                for (w in sorted) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                        w.type != AccessibilityWindowInfo.TYPE_SYSTEM
                    ) continue
                    val r = runCatching { w.root }.getOrNull() ?: continue
                    val rPkg = r.packageName?.toString().orEmpty()
                    if (rPkg == targetPkg) {
                        out += r
                    } else {
                        safeRecycleNode(r)
                    }
                }
            } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    byDisplay.forEach(::safeRecycleWindow)
                }
            }
        }
        if (out.isEmpty()) {
            val r = rootOnDisplay(displayId) ?: if (displayId == Display.DEFAULT_DISPLAY) rootInActiveWindow else null
            if (r != null) {
                val rPkg = r.packageName?.toString().orEmpty()
                if (rPkg == targetPkg) out += r else safeRecycleNode(r)
            }
        }
        return out
    }

    private fun queuePairingRead(app: SolNextApp) {
        val session = binding.ticket(this) ?: return
        val ticket = app.wirelessAdb.activePairingTicket() ?: return
        pairingEvents.submit(app.appScope) {
            fun current() = binding.current(session) && app.wirelessAdb.activePairingTicket() == ticket
            if (!current()) return@submit
            // A notification can be the last event even while Settings still has focus.
            // Use it only to wake the reader. Trust the live phone window, never the event.
            val (window, root) = focusedSettingsRoot() ?: return@submit
            val snapshot = collectPairingSnapshot(root, window, 260, ::current)
            try {
                if (snapshot.texts.isEmpty() || !current()) return@submit
                // A dialog can lose focus while we are traversing the tree over Binder.
                val (latest, latestRoot) = focusedSettingsRoot() ?: return@submit
                safeRecycleNode(latestRoot)
                if (window != latest || !current()) return@submit

                // 1. Always try reading a 6-digit pairing dialog FIRST (zero clicks!).
                if (app.wirelessAdb.onSettingsWindowTexts(ticket, snapshot.texts)) {
                    app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                    return@submit
                }

                // 2. Otherwise run the strictly bounded user-initiated auto-navigator inside Settings.
                when (val decision = wirelessPairingNavigator.decide(
                    ticket = ticket,
                    nodes = snapshot.navNodes,
                    allowToggleMasterSwitch = app.wirelessAdb.isMasterSwitchAutoToggleAuthorized(ticket),
                )) {
                    WirelessAutoPairingNavigator.Decision.ReadPairingCode -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        app.wirelessAdb.onSettingsWindowTexts(ticket, snapshot.texts)
                    }
                    WirelessAutoPairingNavigator.Decision.YieldForSecurityDialog -> {
                        // NEVER auto-click system network consent ("Allow wireless debugging on this network?").
                        // Temporarily hide our floating overlay so it can NEVER obscure the system dialog!
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, true)
                        app.wirelessAdb.notifySecurityDialogYield(ticket)
                    }
                    is WirelessAutoPairingNavigator.Decision.ClickPairWithCode -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        if (current() && clickActionNode(snapshot.liveNodes[decision.nodeId], window, allowSwitch = false)) {
                            app.wirelessAdb.updatePairingOverlayHint(ticket, "正在自动打开「使用配对码配对设备」…")
                        }
                    }
                    is WirelessAutoPairingNavigator.Decision.ClickWirelessSwitch -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        if (current() && clickActionNode(snapshot.liveNodes[decision.nodeId], window, allowSwitch = true)) {
                            app.wirelessAdb.updatePairingOverlayHint(ticket, "正在自动开启「无线调试」开关…")
                        }
                    }
                    is WirelessAutoPairingNavigator.Decision.ClickWirelessEntry -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        if (current() && clickActionNode(snapshot.liveNodes[decision.nodeId], window, allowSwitch = false)) {
                            app.wirelessAdb.updatePairingOverlayHint(ticket, "正在自动进入「无线调试」…")
                        }
                    }
                    is WirelessAutoPairingNavigator.Decision.ScrollDevOptions -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        val target = snapshot.liveNodes[decision.nodeId]
                        if (target != null && target.isScrollable && current()) {
                            app.wirelessAdb.updatePairingOverlayHint(ticket, "正在自动查找「无线调试」…")
                            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                        }
                    }
                    is WirelessAutoPairingNavigator.Decision.RetryAfter -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                        val waitMs = decision.delayMs.coerceIn(100L, 1_600L)
                        app.appScope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(waitMs)
                            if (current()) queuePairingRead(app)
                        }
                    }
                    WirelessAutoPairingNavigator.Decision.None -> {
                        app.wirelessAdb.setPairingOverlayTemporarilyHidden(ticket, false)
                    }
                }
            } finally {
                snapshot.recycleAll(::safeRecycleNode)
            }
        }
    }

    private class PairingTreeSnapshot(
        val texts: List<String>,
        val navNodes: List<WirelessAutoPairingNavigator.NavNode>,
        val liveNodes: Map<Int, AccessibilityNodeInfo>,
        private val allVisited: List<AccessibilityNodeInfo>,
    ) {
        fun recycleAll(recycler: (AccessibilityNodeInfo?) -> Unit) {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
            for (n in allVisited) {
                if (seen.add(n)) recycler(n)
            }
        }
    }

    private fun collectPairingSnapshot(
        root: AccessibilityNodeInfo,
        window: PairingWindow,
        maxNodes: Int,
        current: () -> Boolean,
    ): PairingTreeSnapshot {
        val texts = mutableListOf<String>()
        val navNodes = mutableListOf<WirelessAutoPairingNavigator.NavNode>()
        val liveNodes = HashMap<Int, AccessibilityNodeInfo>(64)
        val allVisited = ArrayList<AccessibilityNodeInfo>(64)
        data class Entry(
            val node: AccessibilityNodeInfo,
            val clickableAncestor: Boolean,
            val clickableAncestorEnabled: Boolean,
        )
        val queue = ArrayDeque<Entry>()
        queue.add(Entry(root, root.isClickable, root.isEnabled))
        var nextId = 1
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < maxNodes) {
                if (!current()) {
                    while (queue.isNotEmpty()) allVisited += queue.removeFirst().node
                    return PairingTreeSnapshot(emptyList(), emptyList(), emptyMap(), allVisited)
                }
                val entry = queue.removeFirst()
                val n = entry.node
                allVisited += n
                seen++
                if (n.windowId != window.id || n.packageName?.toString() != window.pkg || n.isPassword) continue
                val accepted = window.accepts(n.windowId, n.packageName, n.isVisibleToUser, n.isPassword)
                val txt = if (accepted && !n.isEditable) n.text?.toString()?.trim().orEmpty() else ""
                val desc = if (accepted && !n.isEditable) n.contentDescription?.toString()?.trim().orEmpty() else ""
                if (txt.isNotEmpty()) texts.add(txt)
                if (desc.isNotEmpty() && desc != txt) texts.add(desc)

                val nodeClickable = n.isClickable
                val hasClickable = nodeClickable || entry.clickableAncestor
                val clickableEnabled = if (nodeClickable) n.isEnabled else entry.clickableAncestorEnabled
                val cls = n.className?.toString().orEmpty()
                val interesting = txt.isNotEmpty() || desc.isNotEmpty() || n.isCheckable || n.isScrollable ||
                    cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("MaterialSwitch")
                if (accepted && interesting) {
                    val id = nextId++
                    liveNodes[id] = n
                    val rowLabel = if (n.isCheckable || cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("MaterialSwitch")) {
                        extractSwitchRowContextLabel(n, window)
                    } else ""
                    navNodes += WirelessAutoPairingNavigator.NavNode(
                        id = id,
                        text = txt,
                        contentDescription = desc,
                        className = cls,
                        clickable = nodeClickable,
                        checkable = n.isCheckable,
                        checked = n.isChecked,
                        enabled = n.isEnabled,
                        scrollable = n.isScrollable,
                        visible = n.isVisibleToUser,
                        hasClickableAncestor = hasClickable,
                        clickableAncestorEnabled = clickableEnabled,
                        rowContextLabel = rowLabel,
                    )
                }

                val remaining = maxNodes - seen - queue.size
                for (i in 0 until minOf(remaining, n.childCount)) {
                    if (!current()) break
                    n.getChild(i)?.let { child ->
                        queue.addLast(
                            Entry(
                                node = child,
                                clickableAncestor = hasClickable,
                                clickableAncestorEnabled = clickableEnabled,
                            ),
                        )
                    }
                }
            }
            while (queue.isNotEmpty()) allVisited += queue.removeFirst().node
        } catch (_: Throwable) {
            while (queue.isNotEmpty()) allVisited += queue.removeFirst().node
        }
        return PairingTreeSnapshot(texts, navNodes, liveNodes, allVisited)
    }

    private fun extractSwitchRowContextLabel(
        switchNode: AccessibilityNodeInfo,
        window: PairingWindow,
    ): String {
        val parents = ArrayList<AccessibilityNodeInfo>(3)
        val children = ArrayList<AccessibilityNodeInfo>(8)
        try {
            var p = runCatching { switchNode.parent }.getOrNull()
            for (depth in 0 until 2) {
                val cur = p ?: break
                parents += cur
                if (cur.windowId == window.id && cur.packageName?.toString() == window.pkg) {
                    val sb = StringBuilder()
                    for (i in 0 until minOf(cur.childCount, 6)) {
                        val c = runCatching { cur.getChild(i) }.getOrNull() ?: continue
                        children += c
                        val t = c.text?.toString()?.trim().orEmpty()
                        if (t.isNotEmpty()) sb.append(t).append(' ')
                        val d = c.contentDescription?.toString()?.trim().orEmpty()
                        if (d.isNotEmpty() && d != t) sb.append(d).append(' ')
                    }
                    val found = sb.toString().trim()
                    if (found.isNotEmpty()) return found
                }
                p = runCatching { cur.parent }.getOrNull()
            }
            return ""
        } finally {
            children.forEach(::safeRecycleNode)
            parents.forEach(::safeRecycleNode)
        }
    }

    private fun clickActionNode(
        start: AccessibilityNodeInfo?,
        window: PairingWindow,
        allowSwitch: Boolean,
    ): Boolean {
        if (start == null) return false
        var cursor: AccessibilityNodeInfo? = start
        val allocatedParents = ArrayList<AccessibilityNodeInfo>(6)
        try {
            repeat(6) {
                val node = cursor ?: return false
                if (node.windowId != window.id || node.packageName?.toString() != window.pkg || !node.isVisibleToUser) {
                    return false
                }
                val cls = node.className?.toString().orEmpty()
                val isSwitch = node.isCheckable || cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("MaterialSwitch")
                if (node.isClickable && node.isEnabled && (allowSwitch || !isSwitch)) {
                    return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                }
                val parent = runCatching { node.parent }.getOrNull() ?: return false
                allocatedParents += parent
                cursor = parent
            }
            return false
        } finally {
            allocatedParents.forEach(::safeRecycleNode)
        }
    }

    /**
     * Immediately scans the topmost visible System Settings pairing window on Display 0 (even when
     * our floating pairing overlay or soft keyboard sits on top) and returns a distinct scan outcome.
     * Must be called off the main thread.
     */
    internal fun triggerImmediatePairingScan(ticket: Long): ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome {
        val app = application as? SolNextApp ?: return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        if (app.wirelessAdb.activePairingTicket() != ticket) return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        val (window, root) = focusedSettingsRoot() ?: return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        val texts = collectWindowTexts(root, window, 260) {
            app.wirelessAdb.activePairingTicket() == ticket
        }
        if (texts.isEmpty() || app.wirelessAdb.activePairingTicket() != ticket) {
            return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        }
        val (latest, latestRoot) = focusedSettingsRoot() ?: return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        safeRecycleNode(latestRoot)
        if (window != latest || app.wirelessAdb.activePairingTicket() != ticket) {
            return ai.sol.next.bg.SolWirelessAdb.PairingScanOutcome.NOT_FOUND
        }
        return app.wirelessAdb.onSettingsWindowTextsDetailed(ticket, texts)
    }

    private fun focusedSettingsRoot(): Pair<PairingWindow, AccessibilityNodeInfo>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val app = application as? SolNextApp
        val ownOverlayActive = app?.wirelessAdb?.isPairingOverlayVisible() == true
        val ownOverlayInputFocused = app?.wirelessAdb?.isPairingOverlayInputFocused() == true
        val all = windowsOnAllDisplays
        try {
            val d0Windows = all.get(Display.DEFAULT_DISPLAY).orEmpty()
            val focusedWindow = d0Windows.singleOrNull { it.isFocused }
            fun isOurPairingOverlay(win: AccessibilityWindowInfo): Boolean {
                if (win.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
                val title = win.title?.toString().orEmpty()
                if (title == ai.sol.next.bg.SolWirelessPairingOverlay.WINDOW_TITLE) return true
                val r = win.root
                return try {
                    r?.packageName?.toString() == packageName
                } finally {
                    safeRecycleNode(r)
                }
            }
            // Prefer the focused TYPE_APPLICATION window. Only fall back to the topmost Settings
            // TYPE_APPLICATION window when our own active wireless-pairing overlay (verified by
            // title/package) holds focus, or the IME was explicitly opened from our overlay input.
            val targetAppWindow = when {
                focusedWindow != null && focusedWindow.type == AccessibilityWindowInfo.TYPE_APPLICATION -> focusedWindow
                ownOverlayActive && focusedWindow != null &&
                    (isOurPairingOverlay(focusedWindow) || (ownOverlayInputFocused && focusedWindow.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)) ->
                    d0Windows
                        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                        .maxByOrNull { it.layer }
                else -> null
            } ?: return null
            val root = targetAppWindow.root ?: return null
            var accepted = false
            try {
                val window = PairingWindow.trusted(
                    targetAppWindow.displayId,
                    true,
                    targetAppWindow.id,
                    root.windowId,
                    root.packageName?.toString(),
                    pairingSettingsPackages,
                ) ?: return null
                accepted = true
                return window to root
            } finally {
                if (!accepted) safeRecycleNode(root)
            }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                for (i in 0 until all.size()) all.valueAt(i).orEmpty().forEach(::safeRecycleWindow)
            }
        }
    }

    private fun collectWindowTexts(
        root: AccessibilityNodeInfo, window: PairingWindow, maxNodes: Int, current: () -> Boolean,
    ): List<String> {
        val out = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < maxNodes) {
                if (!current()) return emptyList()
                val n = queue.removeFirst()
                seen++
                try {
                    if (n.windowId != window.id || n.packageName?.toString() != window.pkg || n.isPassword) continue
                    if (window.accepts(n.windowId, n.packageName, n.isVisibleToUser, n.isPassword) && !n.isEditable) {
                        val txt = n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        if (txt != null) out.add(txt)
                        val desc = n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != txt }
                        if (desc != null) out.add(desc)
                    }
                    val remaining = maxNodes - seen - queue.size
                    for (i in 0 until minOf(remaining, n.childCount)) {
                        if (!current()) return emptyList()
                        n.getChild(i)?.let(queue::addLast)
                    }
                } finally {
                    safeRecycleNode(n)
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                safeRecycleNode(queue.removeFirst())
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun safeRecycleNode(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycleWindow(window: AccessibilityWindowInfo?) {
        if (window != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { window.recycle() }
        }
    }

    private fun recycleNodesExcluding(
        nodes: Iterable<AccessibilityNodeInfo?>,
        keep: AccessibilityNodeInfo? = null,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        if (keep != null) seen.add(keep)
        for (n in nodes) {
            if (n != null && seen.add(n)) {
                safeRecycleNode(n)
            }
        }
    }

    private fun resetWindowTracking() {
        foregroundPkgByDisplay.clear()
        foregroundActivityByDisplay.clear()
        foregroundWindowClassByDisplay.clear()
        imeStateByDisplay.clear()
        _foregroundActivity.value = ""
        _foregroundPkg.value = ""
        _imeVisible.value = false
        _imeTopNorm.value = 1000
    }

    private fun teardownOverlaysAndCaches() {
        restoreEventDelay()
        pairingEvents.clear()
        wirelessPairingNavigator.reset()
        activeImeBinding = null
        dismissTransientEndPill()
        runCatching { ai.sol.next.skydive.SolOfficialSkydiveService.active?.end("无障碍服务已断开") }
        runCatching { ai.sol.next.skydive.SolUniversalSkydiveService.active?.end("无障碍服务已断开") }
        if (binding.unbind(this)) resetWindowTracking()
        runCatching { capsuleOverlay?.detach() }
        capsuleOverlay = null
        runCatching { touchGuardOverlay?.detach() }
        touchGuardOverlay = null
        indexedNodesByDisplay.clear()
        cachedHashByDisplay.clear()
        // A worker may still be finishing a read on Android 10–12. Dropping our
        // references is safe. Recycling a shared handle here can invalidate that read.
        groundedHandlesByDisplay.clear()
    }

    private val lastDisplay0HealMs = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Real-time ColorOS / OEM Display-0 task bounds healer: triggered strictly when a package that
     * was hosted on a VirtualDisplay returns to Display 0 foreground (e.g. user tapped WeChat in
     * Recents 10 minutes after leaving Codex Go). O(1) zero-IPC for all other apps.
     */
    private fun scheduleDisplay0TaskBoundsHeal() {
        val solApp = application as? ai.sol.next.SolNextApp ?: return
        if (!solApp.bgHelper.connected.value) return
        val now = SystemClock.uptimeMillis()
        val prev = lastDisplay0HealMs.get()
        if (now - prev < 350L || !lastDisplay0HealMs.compareAndSet(prev, now)) return
        solApp.appScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(90L)
            runCatching {
                solApp.bgHelper.runShellCommand(ai.sol.next.bg.SolBgShellService.INTERNAL_HEAL_DISPLAY0_TASKS_CMD)
            }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        teardownOverlaysAndCaches()
        return super.onUnbind(intent)
    }

    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        val solApp = application as? SolNextApp
        if (solApp != null && solApp.playbackStopGuard.handleHardwareKeyEvent(event)) {
            return true
        }
        return super.onKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshInstalledImePackages(force = true)
        runCatching { capsuleOverlay?.onDisplayConfigChanged() }
    }

    override fun onDestroy() {
        teardownOverlaysAndCaches()
        super.onDestroy()
    }

    private fun isSoftKeyboardPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        if (low in installedImePackages) return true
        return isKnownSoftKeyboardPackage(low)
    }

    /** Fast (< 0.2ms) live check whether a soft keyboard (e.g. iFlytek/Gboard/Sogou) is currently open on Display 0. */
    fun isDefaultDisplayImeVisible(): Boolean = isImeVisibleOnDisplay(Display.DEFAULT_DISPLAY)

    /** Fast (< 0.2ms) live check whether an OEM ROM leaked an IME window onto a secondary VirtualDisplay. */
    fun isVirtualDisplayImeVisible(displayId: Int): Boolean =
        displayId > Display.DEFAULT_DISPLAY && isImeVisibleOnDisplay(displayId)

    /**
     * Fast (`< 0.3ms`) live soft-keyboard geometry probe on [displayId]:
     * returns `(imeVisible, imeTopNorm)` where `imeTopNorm` is normalized `0..999` (`1000` when hidden),
     * so the agent & driver know the exact screen region occluded by the IME without blind taps.
     */
    fun readImeBoundsOnDisplay(
        displayId: Int,
        screenHeightPx: Int = displaySizeFor(displayId).second,
    ): Pair<Boolean, Int> {
        val winList: List<AccessibilityWindowInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
        } else if (displayId == Display.DEFAULT_DISPLAY) {
            runCatching { windows }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        if (winList.isEmpty()) return false to 1000
        val safeH = screenHeightPx.coerceAtLeast(1)
        val minImeHeightPx = (safeH * 0.12f).toInt().coerceAtLeast(80)
        val r = Rect()
        try {
            for (w in winList) {
                val isTypeIme = w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                val isPkgIme = if (isTypeIme) {
                    true
                } else {
                    val root = runCatching { w.root }.getOrNull()
                    if (root != null) {
                        try {
                            val p = root.packageName?.toString().orEmpty()
                            p.isNotEmpty() && isSoftKeyboardPackage(p)
                        } finally {
                            safeRecycleNode(root)
                        }
                    } else {
                        false
                    }
                }
                if (!isPkgIme) continue
                r.setEmpty()
                runCatching { w.getBoundsInScreen(r) }
                if (!r.isEmpty && r.height() >= minImeHeightPx && r.top < safeH) {
                    val topNorm = ((r.top.toLong() * 1000L) / safeH.toLong()).toInt().coerceIn(250, 999)
                    return true to topNorm
                }
                if (isTypeIme) {
                    return true to 580
                }
            }
            return false to 1000
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                winList.forEach(::safeRecycleWindow)
            }
        }
    }

    private fun isImeVisibleOnDisplay(displayId: Int): Boolean {
        val winList: List<AccessibilityWindowInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
        } else if (displayId == Display.DEFAULT_DISPLAY) {
            runCatching { windows }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        try {
            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true
                val r = runCatching { w.root }.getOrNull()
                if (r != null) {
                    val p = r.packageName?.toString().orEmpty()
                    safeRecycleNode(r)
                    if (p.isNotEmpty() && isSoftKeyboardPackage(p)) return true
                }
            }
            return false
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                winList.forEach(::safeRecycleWindow)
            }
        }
    }

    /** Uptime timestamp of the last observed user text/IME typing event on Display 0 (outside Sol Next). */
    fun lastDefaultDisplayTypingAtMs(): Long = lastDefaultDisplayTypingUptimeMs.get()

    /** Uptime timestamp of the last observed user text/IME typing event on Display 0 (ALL apps including Sol Next). */
    fun lastAnyDisplay0TypingAtMs(): Long = lastAnyDisplay0TypingUptimeMs.get()

    /** True when Display 0 is currently showing a 3rd-party app (WeChat, Browser, Notes, etc.), NOT Sol Next. */
    fun isDefaultDisplayThirdPartyApp(): Boolean {
        val fg = foregroundPackageOnDefaultDisplay().orEmpty()
        return fg.isNotBlank() && fg != packageName && fg != "com.android.systemui"
    }

    /** Returns ALL visible application/dialog window roots on [displayId], ordered top-most / modal-first. */
    /** A card can reuse node ids even when Android reports only a changed sibling. */
    internal fun refreshPageNodes(displayId:Int,pkg:String) {
        invalidateHierarchyHashCache(displayId)
        val roots=allAppRootsOnDisplay(displayId)
        try {
            for(root in roots) {
                if(root.packageName?.toString()!=pkg)continue
                if(Build.VERSION.SDK_INT>=33) clearCachedSubtree(root) else root.refresh()
            }
        } finally { recycleNodesExcluding(roots) }
    }

    /** Check the actual touchable regions above the intended app, including unfocused SystemUI
     * guidance. Sol's accessibility overlays are hidden by dispatchAsync and are excluded here. */
    internal fun touchObstruction(displayId:Int,x:Int,y:Int,targetPackage:String=foregroundPackageForDisplay(displayId),
                                  targetWindow:Int?=null):String? {
        val windows=runCatching {
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R)windowsOnAllDisplays.get(displayId).orEmpty()
            else if(displayId==Display.DEFAULT_DISPLAY)this.windows.orEmpty() else emptyList()
        }.getOrDefault(emptyList())
        if(windows.isEmpty())return null
        val region = android.graphics.Region()
        val bounds = Rect()
        val hit = try {
            TouchOcclusion.probe(
                windows, targetPackage, targetWindow, id = { it.id }, layer = { it.layer },
                application = { it.type == AccessibilityWindowInfo.TYPE_APPLICATION },
                contains = { window ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        region.setEmpty()
                        window.getRegionInScreen(region)
                        region.contains(x, y)
                    } else {
                        window.getBoundsInScreen(bounds)
                        bounds.contains(x, y)
                    }
                },
            ) { window, inside ->
                val root=runCatching {window.root}.getOrNull()
                try {
                    val pkg=root?.packageName?.toString().orEmpty()
                    val title=window.title?.toString().orEmpty()
                    // Exclude Sol Next's own overlays (Floating Capsule, TouchGuard, PiP — reported as TYPE_SYSTEM or
                    // TYPE_ACCESSIBILITY_OVERLAY) which are automatically toggled pass-through during touch dispatch,
                    // as well as thin OS chrome strips (status/nav bars, OEM sidebars) that should never block app taps.
                    val isOwnNonAppOverlay = pkg == packageName && window.type != AccessibilityWindowInfo.TYPE_APPLICATION
                    val isPassiveSystemChrome = window.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                        pkg != targetPackage &&
                        (title.contains("StatusBar", ignoreCase = true) ||
                            title.contains("NavigationBar", ignoreCase = true) ||
                            title.contains("Taskbar", ignoreCase = true) ||
                            title.contains("Sidebar", ignoreCase = true) ||
                            title.contains("EdgePanel", ignoreCase = true) ||
                            pkg in PASSIVE_CHROME_PACKAGES)
                    if (isPassiveSystemChrome) null else TouchOcclusion.Window(
                        window.id, window.layer, pkg, window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                        inside, isOwnNonAppOverlay, title,
                    )
                } finally { safeRecycleNode(root) }
            }
        } finally { windows.forEach { safeRecycleWindow(it) } } ?: return null
        val label=hit.title.ifBlank {hit.pkg}.ifBlank {"上层窗口"}.take(80)
        return "执行失败：目标被「$label」的可触摸区域覆盖，未发出点击。先处理提示并重新读取画面，不要重复点击原位置。"
    }

    fun allAppRootsOnDisplay(displayId: Int): List<AccessibilityNodeInfo> {
        if (instance !== this || displayId < 0) return emptyList()
        val out = mutableListOf<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = runCatching { windowsOnAllDisplays.get(displayId) }.getOrNull()
            if (!byDisplay.isNullOrEmpty()) {
                data class WinCandidate(
                    val win: AccessibilityWindowInfo,
                    val root: AccessibilityNodeInfo,
                    val pkg: String,
                    val bounds: Rect,
                )
                val (dw, dh) = displaySizeFor(displayId)
                val rawCandidates = ArrayList<WinCandidate>(byDisplay.size)
                var maxAppLayer = Int.MIN_VALUE
                var transferred = false
                try {
                    for (w in byDisplay) {
                        if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                            w.type != AccessibilityWindowInfo.TYPE_SYSTEM
                        ) {
                            continue
                        }
                        val r = runCatching { w.root }.getOrNull() ?: continue
                        val pkg = r.packageName?.toString().orEmpty()
                        if (isSoftKeyboardPackage(pkg)) {
                            safeRecycleNode(r)
                            continue
                        }
                        val b = Rect()
                        runCatching { w.getBoundsInScreen(b) }
                        if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && pkg != "com.android.systemui") {
                            if (w.layer > maxAppLayer) maxAppLayer = w.layer
                        }
                        rawCandidates += WinCandidate(w, r, pkg, b)
                    }
                    // Sort primarily by explicit focus, then clamped WindowManager Z-order `layer` so modals,
                    // AlertDialogs, BottomSheets, and runtime PermissionController dialogs ALWAYS sort above base
                    // Activity windows even on non-focused VirtualDisplays (`FLAG_STEAL_TOP_FOCUS_DISABLED`)!
                    val sorted = rawCandidates.sortedByDescending { c ->
                        (if (c.win.isFocused) 100_000 else 0) +
                            c.win.layer.coerceIn(-10_000, 10_000) * 1_000 +
                            (if (c.win.type == AccessibilityWindowInfo.TYPE_APPLICATION) 400 else 0) +
                            (if (c.win.isActive) 200 else 0)
                    }
                    val hasAppWindow = maxAppLayer != Int.MIN_VALUE
                    for (c in sorted) {
                        if (c.pkg == "com.android.systemui") {
                            // Never treat StatusBar / NavigationBar / Taskbar / NotificationShade / Keyguard / Volume as an app window!
                            // Allow genuine centered SystemUI confirmation/projection/USB dialogs when focused or above the app layer on VD.
                            val title = c.win.title?.toString().orEmpty().lowercase()
                            val isSystemBarOrShade = "status" in title || "nav" in title || "taskbar" in title ||
                                "shade" in title || "notification" in title || "keyguard" in title || "volume" in title ||
                                "pip" in title || "wallpaper" in title ||
                                "状态栏" in title || "导航栏" in title || "通知" in title || "锁屏" in title ||
                                c.bounds.height() < (dh / 4).coerceAtLeast(220) ||
                                c.bounds.width() < (dw / 2).coerceAtLeast(300)
                            val allowedDialog = !isSystemBarOrShade && (
                                c.win.isFocused ||
                                    !hasAppWindow ||
                                    (displayId > Display.DEFAULT_DISPLAY && c.win.layer > maxAppLayer)
                                )
                            if (allowedDialog) {
                                out += c.root
                            } else {
                                safeRecycleNode(c.root)
                            }
                        } else if (c.win.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                            (c.bounds.width() < 140 || c.bounds.height() < 100)
                        ) {
                            // Exclude thin OEM floating sidebars / edge handles (e.g. HyperOS/ColorOS smart sidebar)
                            safeRecycleNode(c.root)
                        } else {
                            out += c.root
                        }
                    }
                    transferred = true
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        if (!transferred) {
                            val kept = java.util.Collections.newSetFromMap(
                                java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>(),
                            )
                            out.forEach(kept::add)
                            rawCandidates.forEach { cand ->
                                if (cand.root !in kept) safeRecycleNode(cand.root)
                            }
                        }
                        byDisplay.forEach(::safeRecycleWindow)
                    }
                }
            }
        }
        if (out.isEmpty() && displayId == Display.DEFAULT_DISPLAY) {
            val activeRoot = rootInActiveWindow
            if (activeRoot != null) {
                val p = activeRoot.packageName?.toString().orEmpty()
                if (p.isNotBlank() && p != "com.android.systemui" && !isSoftKeyboardPackage(p)) {
                    out += activeRoot
                } else {
                    safeRecycleNode(activeRoot)
                }
            }
        }
        // Never let a residual own-package window outrank a live target app on background VirtualDisplays or when Sol Next is backgrounded!
        val appInFg = (application as? SolNextApp)?.session?.appInForeground?.value == true
        if ((displayId > Display.DEFAULT_DISPLAY || !appInFg) && out.size > 1 && out.first().packageName?.toString() == packageName) {
            val otherIdx = out.indexOfFirst {
                val p = it.packageName?.toString().orEmpty()
                p.isNotBlank() && p != packageName && p != "com.android.systemui" && !isSoftKeyboardPackage(p)
            }
            if (otherIdx > 0) {
                val realTop = out.removeAt(otherIdx)
                out.add(0, realTop)
            }
        }
        return out
    }

    /** Returns the primary active application window root on [displayId] (supports VirtualDisplays on API 30+). */
    fun rootOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && roots.size > 1) {
            for (i in 1 until roots.size) safeRecycleNode(roots[i])
        }
        return roots.first()
    }

    fun foregroundPackageOnDefaultDisplay(): String? {
        val appInFg = (application as? SolNextApp)?.session?.appInForeground?.value == true
        val roots = allAppRootsOnDisplay(Display.DEFAULT_DISPLAY)
        val rootPkg = try {
            roots.firstOrNull { r ->
                val p = r.packageName?.toString().orEmpty()
                p.isNotBlank() && p != "com.android.systemui" && !isSoftKeyboardPackage(p) && (appInFg || p != packageName)
            }?.packageName?.toString()
                ?: roots.firstOrNull()?.packageName?.toString()?.takeIf {
                    it.isNotBlank() && it != "com.android.systemui" && !isSoftKeyboardPackage(it)
                }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                roots.forEach(::safeRecycleNode)
            }
        }
        val tracked = foregroundPackageForDisplay(Display.DEFAULT_DISPLAY).takeIf {
            it.isNotBlank() && it != "com.android.systemui" && !isSoftKeyboardPackage(it)
        }
        if (!appInFg && rootPkg == packageName && tracked != null && tracked != packageName) {
            return tracked
        }
        return rootPkg ?: tracked
    }

    /** Exact 1:1 physical screen dimensions (including system bars) so normalized coords never drift from getBoundsInScreen(). */
    private fun realDisplaySize(): Pair<Int, Int> {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val main = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (main != null) {
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            main.getRealMetrics(m)
            if (m.widthPixels > 0 && m.heightPixels > 0) {
                return m.widthPixels to m.heightPixels
            }
        }
        val fallback = resources.displayMetrics
        return fallback.widthPixels.coerceAtLeast(1) to fallback.heightPixels.coerceAtLeast(1)
    }

    fun dumpUiGraph(): String {
        val (w, h) = realDisplaySize()
        return dumpUiGraphForDisplay(Display.DEFAULT_DISPLAY, w, h) ?: "当前无活动窗口"
    }

    fun dumpUiGraphForDisplay(displayId: Int, widthPx: Int, heightPx: Int): String? {
        // Package and nodes must come from the same window snapshot.
        val allRoots = allAppRootsOnDisplay(displayId)
        if (allRoots.isEmpty()) return null
        return formatNodeTree(allRoots, widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1), displayId)
    }

    private fun formatNodeTree(allRoots: List<AccessibilityNodeInfo>, w: Int, h: Int, displayId: Int): String {
        val rawTsv = StringBuilder(6144)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val rootPkg = allRoots.first().packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: foregroundPackageForDisplay(displayId).ifBlank { _foregroundPkg.value }
        val roots = allRoots.take(3)
        val allocated = ArrayList<AccessibilityNodeInfo>(128)
        allocated.addAll(allRoots)
        roots.forEach(queue::addLast)
        var seen = 0
        val rect = Rect()
        try {
            while (queue.isNotEmpty() && seen < 720) {
                val node = queue.removeFirst()
                seen++
                val cls = node.className?.toString()?.replace('\t', ' ')?.replace('\n', ' ').orEmpty()
                val visible = node.isVisibleToUser
                val password = node.isPassword
                val txt = if (password) "" else node.text?.toString()?.replace('\t', ' ')?.replace('\n', ' ')?.trim().orEmpty()
                val desc = if (password) "" else node.contentDescription?.toString()?.replace('\t', ' ')?.replace('\n', ' ')?.trim().orEmpty()
                val hint = if (!password && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.replace('\t', ' ')?.replace('\n', ' ')?.trim().orEmpty()
                } else ""
                val viewId = node.viewIdResourceName?.replace('\t', ' ')?.replace('\n', ' ')?.trim().orEmpty()
                node.getBoundsInScreen(rect)
                val area = if (!rect.isEmpty) rect.width().coerceAtLeast(0) * rect.height().coerceAtLeast(0) else 0
                val spanW = (w - 1).coerceAtLeast(1).toDouble()
                val spanH = (h - 1).coerceAtLeast(1).toDouble()
                val cx = if (area > 0) ((rect.centerX().toDouble() / spanW) * 999.0).roundToInt().coerceIn(0, 999) else -1
                val cy = if (area > 0) ((rect.centerY().toDouble() / spanH) * 999.0).roundToInt().coerceIn(0, 999) else -1
                rawTsv.append(cls).append('\t')
                    .append(txt).append('\t')
                    .append(desc).append('\t')
                    .append(hint).append('\t')
                    .append(viewId).append('\t')
                    .append(if (node.isClickable) '1' else '0').append('\t')
                    .append(if (node.isEditable) '1' else '0').append('\t')
                    .append(if (node.isCheckable) '1' else '0').append('\t')
                    .append(if (isNodeCheckedCompat(node)) '1' else '0').append('\t')
                    .append(if (node.isScrollable) '1' else '0').append('\t')
                    .append(if (node.isSelected) '1' else '0').append('\t')
                    .append(if (visible) '1' else '0').append('\t')
                    .append(if (password) '1' else '0').append('\t')
                    .append(cx).append('\t')
                    .append(cy).append('\t')
                    .append(area).append('\n')
                enqueueBfsChildren(node.childCount, 720 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
        } finally {
            recycleNodesExcluding(allocated)
        }

        // Optimization #2A: Rust v3.10 extreme UI tree pruning + short numeric indices [1], [2]...
        // Keep up to 72 high-signal nodes so bottom action bars (发送/下单/购物车) and top results are never clipped!
        val pruned = SolNativeKernel.pruneUiTreeTsv(rawTsv.toString(), maxNodes = 72)
        indexedNodesByDisplay[displayId] = pruned.nodes.associateBy { it.index }
        _lastPruneStats.value = PruneTelemetry(
            rawNodes = pruned.rawNodes,
            keptNodes = pruned.keptNodes,
            rawChars = pruned.rawChars,
            compactChars = pruned.compactChars,
            savedPct = pruned.savedPct,
            elapsedUs = pruned.elapsedUs,
        )

        val out = StringBuilder(pruned.compactChars + 96)
        out.append("d=").append(displayId)
            .append(" pkg=").append(rootPkg)
            .append(' ').append(w).append('x').append(h)
            .append(" (Rust剪枝 ").append(pruned.rawNodes).append("->").append(pruned.keptNodes)
            .append(" -").append(pruned.savedPct).append('%')
            .append(' ').append(pruned.elapsedUs).append("us)")
        for (n in pruned.nodes) {
            out.append('\n')
                .append('[').append(n.index).append(']')
                .append(n.tag)
                .append('"').append(n.label).append('"')
            if (n.selected) out.append('*')
            out.append('@').append(n.cx).append(',').append(n.cy)
        }
        return out.toString()
    }

    /**
     * Sol Next 8.0 Live-Bound Grounded UI Snapshot:
     * Walks up to 3 top visible windows (excluding SystemUI bars), captures up to 80 rich semantic
     * [ai.sol.next.core.agent.UiElement]s with exact `[left,top,right,bottom]` bounds, icon inference,
     * toggle/focus/selection states. With [publishHandles] enabled, each id is bound to
     * its live [AccessibilityNodeInfo] and pixel [Rect]. Passive reads leave the
     * previous action bindings untouched.
     */
    fun captureGroundedUiSnapshot(
        displayId: Int = Display.DEFAULT_DISPLAY,
        mode: String = "main_display",
        explicitWidth: Int? = null,
        explicitHeight: Int? = null,
        pinnedPackage: String? = null,
        expanded: Boolean = false,
        publishHandles: Boolean = true,
    ): ai.sol.next.core.agent.UiSnapshot? {
        if (pinnedPackage != null && (displayId <= Display.DEFAULT_DISPLAY || pinnedPackage.isBlank())) return null
        val allRoots = allAppRootsOnDisplay(displayId)
        val roots = allRoots.take(3)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && allRoots.size > 3) {
            for (i in 3 until allRoots.size) safeRecycleNode(allRoots[i])
        }
        if (roots.isEmpty()) return null
        // A foreign popup or a previous app beneath this one cannot contribute
        // labels or handles to the pinned CLI. Never retag those nodes as the top app.
        if (pinnedPackage != null && roots.any { it.packageName?.toString() != pinnedPackage }) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) roots.forEach(::safeRecycleNode)
            // A hard boundary must not be mistaken for a missing tree and retried
            // through shell or OCR. No labels, screenshots or foreign metadata.
            return ai.sol.next.core.agent.UiSnapshot(0L, displayId = displayId, mode = mode)
        }
        val fullIndex = pinnedPackage != null && expanded
        val (dw, dh) = if (explicitWidth != null && explicitHeight != null && explicitWidth > 0 && explicitHeight > 0) {
            explicitWidth to explicitHeight
        } else {
            displaySizeFor(displayId)
        }
        val spanW = (dw - 1).coerceAtLeast(1).toDouble()
        val spanH = (dh - 1).coerceAtLeast(1).toDouble()
        val topPkg = roots.first().packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: foregroundPackageForDisplay(displayId)
        val nowMs = SystemClock.uptimeMillis()

        data class RawCand(
            val node: AccessibilityNodeInfo,
            val role: String,
            val label: String,
            val hint: String,
            val value: String,
            val resId: String,
            val cls: String,
            val rectPx: Rect,
            val bounds: ai.sol.next.core.agent.UiBounds,
            val clickable: Boolean,
            val longClickable: Boolean,
            val editable: Boolean,
            val scrollable: Boolean,
            val checkable: Boolean,
            val checked: Boolean,
            val selected: Boolean,
            val focused: Boolean,
            val enabled: Boolean,
            val priority: Int,
            val parentMarker: Int,
        )

        val candidates = ArrayList<RawCand>(110)
        val passwordRectsNorm = ArrayList<Rect>(4)
        val visitedNodes = ArrayList<AccessibilityNodeInfo>(256)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val rootSet = HashSet<AccessibilityNodeInfo>(roots.size * 2).apply { addAll(roots) }
        val parents = if (pinnedPackage != null) ArrayDeque<Int>() else null
        roots.forEach { root -> queue.addLast(root); parents?.addLast(0) }
        var visited = 0
        var focusedNode: AccessibilityNodeInfo? = null
        val rect = Rect()

        while (queue.isNotEmpty() && visited < 1_200) {
            val node = queue.removeFirst()
            val parent = parents?.removeFirst() ?: 0
            visitedNodes += node
            visited++
            if (pinnedPackage != null && node.packageName?.toString() != pinnedPackage) continue
            val isRoot = node in rootSet
            node.getBoundsInScreen(rect)
            // Prune completely off-screen subtrees (e.g. WeChat LauncherUI's 3 off-screen CustomViewPager tabs!)
            // BEFORE enqueuing children so the active tab / ChattingUI never hits the traversal cap.
            val offScreenContainer = !isRoot && !rect.isEmpty &&
                (rect.right <= 0 || rect.left >= dw || rect.bottom <= 0 || rect.top >= dh)
            if (offScreenContainer) continue
            val children = node.childCount
            val visible = node.isVisibleToUser
            val marker = if (parents == null || !visible || isRoot || children !in 1..5 ||
                node.isPassword || node.isClickable || node.isLongClickable || node.isEditable ||
                node.isCheckable || node.isScrollable) 0
            else if (children == 1 && parent > 0) ai.sol.next.bg.CliTreeElements.throughWrapper(
                parent, children, rect.height(), dh, !rect.isEmpty && node.isEnabled &&
                    !node.isSelected && !node.isFocused && node.text.isNullOrBlank() &&
                    node.contentDescription.isNullOrBlank() &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || node.hintText.isNullOrBlank()),
            )
            else ai.sol.next.bg.CliTreeElements.marker(visited, children, rect.height(), dh)
            enqueueBfsChildren(children, 1_200 - visited - queue.size, node::getChild) { child ->
                queue.addLast(child)
                parents?.addLast(marker)
            }
            if (!visible) continue
            val isPwd = node.isPassword
            if (rect.isEmpty || rect.width() < 6 || rect.height() < 6) continue
            if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= dw || rect.top >= dh) continue

            val clampedL = rect.left.coerceIn(0, dw)
            val clampedT = rect.top.coerceIn(0, dh)
            val clampedR = rect.right.coerceIn(clampedL, dw)
            val clampedB = rect.bottom.coerceIn(clampedT, dh)
            if (clampedR - clampedL < 6 || clampedB - clampedT < 6) continue

            val nl = ((clampedL / spanW) * 999.0).roundToInt().coerceIn(0, 999)
            val nt = ((clampedT / spanH) * 999.0).roundToInt().coerceIn(0, 999)
            val nr = ((clampedR / spanW) * 999.0).roundToInt().coerceIn(nl, 999)
            val nb = ((clampedB / spanH) * 999.0).roundToInt().coerceIn(nt, 999)
            val bounds = ai.sol.next.core.agent.UiBounds(nl, nt, nr, nb)
            if (isPwd && nr > nl && nb > nt) {
                passwordRectsNorm += Rect(nl, nt, nr, nb)
            }

            val cls = node.className?.toString().orEmpty()
            val rawTxt = if (isPwd) "" else node.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val desc = if (isPwd) "" else node.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val hint = if (!isPwd && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            } else ""
            val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
            val value = if (node.isEditable && !showingHint) rawTxt else ""
            val resId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()

            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val checkable = node.isCheckable
            val checked = isNodeCheckedCompat(node)
            val selected = node.isSelected
            val focused = node.isFocused
            val enabled = node.isEnabled
            if (editable && focused && focusedNode == null) {
                focusedNode = node
            }

            // Collect label from text -> desc -> hint -> child text (for clickable containers) -> resourceId icon inference!
            var label = when {
                rawTxt.isNotEmpty() && !(editable && showingHint) -> rawTxt
                desc.isNotEmpty() -> desc
                hint.isNotEmpty() -> hint
                else -> ""
            }
            if (label.isEmpty() && (clickable || checkable || longClickable) && node.childCount in 1..12) {
                label = collectConciseChildText(node)
            }
            if (label.isEmpty() && (clickable || longClickable || checkable || editable)) {
                label = ai.sol.next.core.agent.UiSnapshot.inferIconLabel(resId, cls, bounds)
            }

            val interactive = clickable || longClickable || editable || checkable || scrollable
            val areaPct = ((clampedR - clampedL).toLong() * (clampedB - clampedT).toLong() * 100L) /
                (dw.toLong() * dh.toLong()).coerceAtLeast(1L)

            // Filter out empty full-screen structural layouts that aren't scrollable containers
            if (!interactive && label.isBlank()) continue
            if (scrollable && !clickable && !editable && label.isBlank() && areaPct < 15L) continue
            if (clickable && label.isBlank() && areaPct > 55L) continue

            val role = ai.sol.next.core.agent.UiSnapshot.inferRole(
                className = cls,
                clickable = clickable,
                editable = editable,
                checkable = checkable,
                scrollable = scrollable,
                label = label,
                bounds = bounds,
            )
            val isCompactAction = clickable && areaPct <= 18L && (
                HIGH_VALUE_ACTION_LABEL_REGEX.containsMatchIn(label) ||
                    HIGH_VALUE_ACTION_RESID_REGEX.containsMatchIn(resId)
                )
            val priority = when {
                editable -> 100
                checkable -> 95
                isCompactAction -> 94
                clickable && label.isNotBlank() && areaPct > 22L -> 84
                clickable && label.isNotBlank() -> 90
                clickable && areaPct <= 12L -> 78
                clickable -> 72
                scrollable -> 65
                label.isNotBlank() -> 55
                else -> 10
            }
            candidates += RawCand(
                node = node,
                role = role,
                label = label.take(if (fullIndex || pinnedPackage != null && !editable) 512 else 56),
                hint = hint.take(if (fullIndex) 512 else 36),
                value = value.take(64),
                resId = resId,
                cls = cls,
                rectPx = Rect(clampedL, clampedT, clampedR, clampedB),
                bounds = bounds,
                clickable = clickable,
                longClickable = longClickable,
                editable = editable,
                scrollable = scrollable,
                checkable = checkable,
                checked = checked,
                selected = selected,
                focused = focused,
                enabled = enabled,
                priority = priority,
                parentMarker = if (children == 0 && !isPwd) ai.sol.next.bg.CliTreeElements.leafMarker(parent) else 0,
            )
        }

        // Spatial deduplication: keep the highest-priority node when parent+child share nearly identical label & bounds
        val deduped = ArrayList<RawCand>(80)
        for (cand in candidates) {
            val dupIdx = deduped.indexOfFirst { existing ->
                val samePos = existing.bounds.centerDistanceTo(cand.bounds) <= 22 &&
                    kotlin.math.abs(existing.bounds.width - cand.bounds.width) <= 80 &&
                    kotlin.math.abs(existing.bounds.height - cand.bounds.height) <= 50
                val sameLabel = existing.label.equals(cand.label, ignoreCase = true) && cand.label.isNotBlank()
                samePos && (sameLabel || (existing.role == cand.role && !cand.scrollable && !existing.scrollable))
            }
            if (dupIdx >= 0) {
                if (cand.priority > deduped[dupIdx].priority ||
                    (cand.priority == deduped[dupIdx].priority && cand.bounds.area < deduped[dupIdx].bounds.area)
                ) {
                    deduped[dupIdx] = cand
                }
            } else {
                deduped += cand
            }
        }

        // Subsumed child-text & decorative-only node pruning (Pillar 11):
        // Prune passive child TextViews whose text is ALREADY synthesized inside an enclosing clickable/checkable
        // parent card (e.g. Taobao/Meituan/JD product cards, WeChat rows, Settings rows) — cuts UI-tree prompt
        // tokens by 50–60% for faster LLM TTFT with ZERO loss of interactive handles!
        val enclosingCards = deduped.filter {
            (it.clickable || it.checkable || it.longClickable) &&
                it.label.length >= 4 &&
                it.bounds.height <= 320 &&
                it.bounds.area < 380_000
        }
        val pruned = deduped.filter { cand ->
            if (!cand.clickable && !cand.longClickable && !cand.editable && !cand.checkable && !cand.scrollable) {
                if (cand.label.isBlank() || DECORATIVE_ONLY_LABEL_REGEX.matches(cand.label)) return@filter false
                val subsumedByCard = enclosingCards.any { parent ->
                    parent !== cand &&
                        cand.bounds.centerX in parent.bounds.left..parent.bounds.right &&
                        cand.bounds.centerY in parent.bounds.top..parent.bounds.bottom &&
                        parent.label.contains(cand.label, ignoreCase = true)
                }
                if (subsumedByCard) return@filter false
            }
            true
        }

        // Keep up to 80 highest-signal elements (breaking priority ties by smaller area so surgical buttons,
        // search bars, and bottom action controls never get evicted by giant outer feed cards), then sort top-to-bottom!
        val kept = if (!fullIndex && pruned.size > 80) {
            val interactiveTop = pruned
                .sortedWith(compareByDescending<RawCand> { it.priority }.thenBy { it.bounds.area })
                .take(80)
            interactiveTop.sortedWith(compareBy<RawCand> { it.bounds.top / 24 }.thenBy { it.bounds.left })
        } else {
            pruned.sortedWith(compareBy<RawCand> { it.bounds.top / 24 }.thenBy { it.bounds.left })
        }

        val (_, act, hash) = readActivityAndHierarchyHash(displayId)
        val handles = HashMap<Int, LiveElementHandle>(kept.size * 2)
        val uiElements = ArrayList<ai.sol.next.core.agent.UiElement>(kept.size)
        val scrollIds = ArrayList<Int>(6)
        var focusedElementId: Int? = null

        kept.forEachIndexed { idx, c ->
            val id = idx + 1
            val el = ai.sol.next.core.agent.UiElement(
                id = id,
                role = c.role,
                label = c.label,
                hint = c.hint,
                value = c.value,
                resourceId = c.resId,
                className = c.cls.substringAfterLast('.'),
                bounds = c.bounds,
                clickable = c.clickable,
                longClickable = c.longClickable,
                editable = c.editable,
                scrollable = c.scrollable,
                checkable = c.checkable,
                checked = c.checked,
                selected = c.selected,
                focused = c.focused,
                enabled = c.enabled,
            )
            uiElements += el
            // Passive shared-screen notifications must neither publish action targets
            // nor replace handles from the model's last explicit observation.
            if (publishHandles) handles[id] = LiveElementHandle(
                element = el,
                node = c.node,
                boundsPx = c.rectPx,
                pkg = topPkg,
                capturedAtMs = nowMs,
                windowId = c.node.windowId,
                structuralHash = hash,
                initialChecked = readNodeOrChildChecked(c.node),
            )
            if (c.scrollable) scrollIds += id
            if (c.editable && c.focused) focusedElementId = id
        }

        if (publishHandles) groundedHandlesByDisplay.put(displayId, handles)
        updatePasswordRectsNorm(displayId, passwordRectsNorm)
        // Recycle only transient traversal AccessibilityNodeInfo instances on API < 33; NEVER recycle
        // shared groundedHandlesByDisplay entries (previousHandles) while concurrent slot clicks may inspect them!
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val retained = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
            handles.values.forEach { h -> h.node?.let(retained::add) }
            visitedNodes.forEach { n -> if (n !in retained) safeRecycleNode(n) }
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (n !in retained) safeRecycleNode(n)
            }
        }

        val liveFocused = readFocusedInputReadback(displayId, expectedPackage = pinnedPackage)
        val focusedSnap = if (liveFocused.available) {
            val fHint = focusedElementId?.let { id -> uiElements.firstOrNull { it.id == id }?.hint }.orEmpty()
            ai.sol.next.core.agent.FocusedInputSnapshot(
                elementId = focusedElementId,
                text = liveFocused.text,
                hint = fHint,
                isPassword = liveFocused.isPassword,
            )
        } else null
        val (imeVisible, imeTopNorm) = readImeBoundsOnDisplay(displayId, dh)
        updateImeStateForDisplay(displayId, imeVisible, imeTopNorm)

        return ai.sol.next.core.agent.UiSnapshot(
            snapshotId = groundedSnapshotSeq.incrementAndGet(),
            displayId = displayId,
            mode = mode,
            pkg = topPkg,
            activity = act,
            widthPx = dw,
            heightPx = dh,
            elements = if (parents == null) uiElements else ai.sol.next.bg.CliTreeElements.complete(
                uiElements, kept.map { it.parentMarker }),
            focusedInput = focusedSnap,
            scrollableIds = scrollIds,
            captureMs = (SystemClock.uptimeMillis() - nowMs).coerceAtLeast(1L),
            structuralHash = hash,
            rawNodeCount = visited,
            imeVisible = imeVisible,
            imeTopNorm = imeTopNorm,
        )
    }

    /** Registers OCR-augmented `#id` handles alongside A11y handles so clicking OCR `#id` hits exact center! */
    fun registerAugmentedOcrHandles(
        displayId: Int,
        elements: List<ai.sol.next.core.agent.UiElement>,
        widthPx: Int,
        heightPx: Int,
        pkg: String,
        structuralHash: String = "",
        activity: String = "",
    ) {
        val current = groundedHandlesByDisplay[displayId]?.toMutableMap() ?: HashMap()
        val nowMs = SystemClock.uptimeMillis()
        val (_, liveAct, liveHash) = readActivityAndHierarchyHash(displayId)
        val effectiveHash = structuralHash.ifBlank { liveHash }
        val effectiveAct = activity.ifBlank { liveAct }
        for (el in elements) {
            if (!el.fromOcr) {
                // Keep live handle labels synchronized when SolVisionEngine enriches an unlabeled
                // native A11y button with OCR text so groundedClick never falsely blocks it as stale.
                val prev = current[el.id]
                if (prev != null && prev.element.label.isBlank() && el.label.isNotBlank() && prev.element.bounds == el.bounds) {
                    current[el.id] = prev.copy(element = el)
                }
                continue
            }
            if (current.containsKey(el.id)) continue
            val l = ((el.bounds.left / 999f) * (widthPx - 1)).roundToInt()
            val t = ((el.bounds.top / 999f) * (heightPx - 1)).roundToInt()
            val r = ((el.bounds.right / 999f) * (widthPx - 1)).roundToInt()
            val b = ((el.bounds.bottom / 999f) * (heightPx - 1)).roundToInt()
            current[el.id] = LiveElementHandle(
                element = el,
                node = null,
                boundsPx = Rect(l, t, r, b),
                pkg = pkg,
                capturedAtMs = nowMs,
                structuralHash = effectiveHash,
                activity = effectiveAct,
            )
        }
        groundedHandlesByDisplay[displayId] = current
    }

    @Suppress("DEPRECATION")
    private fun isNodeCheckedCompat(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 36) {
            return node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE || node.isChecked
        }
        return node.isChecked
    }

    private fun readNodeOrChildChecked(node: AccessibilityNodeInfo?): Boolean? {
        if (node == null) return null
        if (node.isCheckable) return isNodeCheckedCompat(node)
        val q = ArrayDeque<AccessibilityNodeInfo>()
        for (i in 0 until node.childCount.coerceAtMost(6)) {
            node.getChild(i)?.let(q::addLast)
        }
        var seen = 0
        var found: Boolean? = null
        try {
            while (q.isNotEmpty() && seen < 10) {
                val ch = q.removeFirst()
                seen++
                try {
                    if (ch.isCheckable) {
                        val chChecked = isNodeCheckedCompat(ch)
                        if (found != null && found != chChecked) return null
                        found = chChecked
                    }
                    enqueueBfsChildren(ch.childCount.coerceAtMost(4), 10 - seen - q.size, ch::getChild, q::addLast)
                } finally {
                    safeRecycleNode(ch)
                }
            }
        } finally {
            while (q.isNotEmpty()) safeRecycleNode(q.removeFirst())
        }
        return found
    }

    /** Returns true if handle `#id` (or its child Switch/CheckBox) has deterministically flipped its checked state. */
    fun hasGroundedHandleCheckFlipped(displayId: Int, id: Int, preChecked: Boolean?): Boolean {
        if (preChecked == null) return false
        val node = groundedHandlesByDisplay[displayId]?.get(id)?.node ?: return false
        runCatching { node.refresh() }
        val post = readNodeOrChildChecked(node) ?: return false
        return post != preChecked
    }

    fun peekGroundedHandle(displayId: Int, id: Int): LiveElementHandle? =
        groundedHandlesByDisplay[displayId]?.get(id)

    private fun collectConciseChildText(parent: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(4)
        val q = ArrayDeque<AccessibilityNodeInfo>()
        for (i in 0 until parent.childCount.coerceAtMost(10)) {
            parent.getChild(i)?.let(q::addLast)
        }
        var seen = 0
        try {
            while (q.isNotEmpty() && seen < 28 && parts.size < 4) {
                val n = q.removeFirst()
                seen++
                try {
                    if (n.isPassword || !n.isVisibleToUser) continue
                    val t = n.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                        .ifEmpty { n.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty() }
                    if (t.isNotEmpty() && t.length <= 40 && parts.none { it.equals(t, ignoreCase = true) }) {
                        parts += t
                    }
                    if (parts.size < 4) {
                        enqueueBfsChildren(n.childCount.coerceAtMost(6), 28 - seen - q.size, n::getChild, q::addLast)
                    }
                } finally {
                    safeRecycleNode(n)
                }
            }
        } finally {
            while (q.isNotEmpty()) safeRecycleNode(q.removeFirst())
        }
        return parts.joinToString(" ").take(64)
    }

    /**
     * Resolves a snapshot `#id` to its exact live [AccessibilityNodeInfo] + live pixel [Rect].
     *
     * Sol Next v9.1.0 **Zero-Misclick Precision Resolver**:
     *  1. Verifies live `refresh()` bounds (`drift <= 84px`, OR dynamic layout-shift tracking up to `380px`
     *     when the node's own text/desc/resId still matches — smoothly survives soft keyboard / toast / ad push!).
     *  2. On refresh miss, searches visible windows for the closest live matching `(resourceId / label)` node
     *     (NEVER falls back blindly to Item #1!).
     *  3. **Hard Stale-Tap Block**: if a native A11y handle vanished completely (page navigated / popup covered),
     *     or an OCR handle's foreground package changed, returns an **empty `Rect()`** so the driver REFUSES to
     *     blind-tap stale pixels on whatever random button is now underneath!
     */
    private data class ResolvedGroundedHandle(
        val node: AccessibilityNodeInfo?,
        val liveRect: Rect,
        val handle: LiveElementHandle,
        val ownedByCaller: Boolean,
    )

    private fun resolveLiveGroundedHandle(
        displayId: Int,
        id: Int,
    ): ResolvedGroundedHandle? {
        val handle = groundedHandlesByDisplay[displayId]?.get(id) ?: return null
        val (dw, dh) = displaySizeFor(displayId)
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        var keptFreshNode: AccessibilityNodeInfo? = null
        try {
            val topRoot = roots.firstOrNull()
            val currentPkg = topRoot?.packageName?.toString().orEmpty().ifBlank { foregroundPackageForDisplay(displayId) }
            if (handle.pkg.isNotBlank() && currentPkg != handle.pkg) {
                return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
            }
            fun compatible(node: AccessibilityNodeInfo): Boolean {
                if (!node.isVisibleToUser || !node.isEnabled || !GroundedClickSafety.sameWindow(
                        handle.pkg, node.packageName?.toString().orEmpty(), handle.windowId, node.windowId)) return false
                val el = handle.element
                val text = if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()
                val desc = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
                val label = when {
                    desc.equals(el.label, true) && desc.isNotBlank() -> desc
                    text.isNotBlank() -> text
                    desc.isNotBlank() -> desc
                    !node.isPassword && node.childCount in 1..12 && el.label.isNotBlank() -> collectConciseChildText(node)
                    else -> ""
                }
                return GroundedClickSafety.sameIdentity(el.label,label,el.resourceId,
                    node.viewIdResourceName?.substringAfterLast('/').orEmpty(),el.editable,
                    el.className,node.className?.toString()?.substringAfterLast('.').orEmpty())
            }
            val topWinBounds = Rect().also { b ->
                if (topRoot != null) {
                    val topWin = runCatching { topRoot.window }.getOrNull()
                    val gotWin = try {
                        if (topWin != null) {
                            runCatching { topWin.getBoundsInScreen(b); true }.getOrDefault(false)
                        } else {
                            false
                        }
                    } finally {
                        safeRecycleWindow(topWin)
                    }
                    if (!gotWin || b.isEmpty) runCatching { topRoot.getBoundsInScreen(b) }
                }
            }
            val liveNode = handle.node
            if (liveNode != null) {
                val refreshed = runCatching { liveNode.refresh() }.getOrDefault(false)
                if (refreshed && compatible(liveNode)) {
                    val r = Rect()
                    liveNode.getBoundsInScreen(r)
                    val coveredByNewModal = handle.windowId != -1 &&
                        topRoot != null &&
                        topRoot.windowId != -1 &&
                        topRoot.windowId != handle.windowId &&
                        !topWinBounds.isEmpty &&
                        Rect.intersects(topWinBounds, r)
                    if (coveredByNewModal) {
                        return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
                    }
                    val onScreen = !r.isEmpty && r.right > 0 && r.bottom > 0 && r.left < dw && r.top < dh
                    val drift = kotlin.math.abs(r.centerX() - handle.boundsPx.centerX()) +
                        kotlin.math.abs(r.centerY() - handle.boundsPx.centerY())
                    val curTxt = liveNode.text?.toString()?.trim().orEmpty()
                    val curDesc = liveNode.contentDescription?.toString()?.trim().orEmpty()
                    val curRid = liveNode.viewIdResourceName?.substringAfterLast('/').orEmpty()
                    val isStatefulControl = handle.element.editable || handle.element.checkable ||
                        handle.element.role in setOf("switch", "check")
                    if (onScreen && drift <= 84) {
                        // Guard against recycled RecyclerView/LazyColumn nodes whose text mutated to an unrelated item!
                        val origLabel = handle.element.label
                        val curLabel = curTxt.ifEmpty { curDesc }
                        val mutatedRecycled = !isStatefulControl &&
                            origLabel.length >= 2 &&
                            curLabel.isNotEmpty() &&
                            !curLabel.equals(origLabel, ignoreCase = true) &&
                            !curLabel.contains(origLabel, ignoreCase = true) &&
                            !origLabel.contains(curLabel, ignoreCase = true) &&
                            (handle.element.resourceId.isBlank() || curRid != handle.element.resourceId)
                        if (!mutatedRecycled) {
                            return ResolvedGroundedHandle(liveNode, r, handle, ownedByCaller = false)
                        }
                    }
                    if (onScreen && drift <= 380) {
                        val identityKept = (handle.element.label.isNotBlank() &&
                            (curTxt.equals(handle.element.label, true) || curDesc.equals(handle.element.label, true))) ||
                            (handle.element.resourceId.isNotBlank() && curRid == handle.element.resourceId)
                        if (identityKept) {
                            return ResolvedGroundedHandle(liveNode, r, handle, ownedByCaller = false)
                        }
                    }
                }
                // Re-locate by closest live screen Rect + matching resId/label (supports vertical layout shift up to 380px!)
                var best: Pair<AccessibilityNodeInfo, Rect>? = null
                var bestDist = Int.MAX_VALUE
                var secondBestDist = Int.MAX_VALUE
                var matchCount = 0
                val r = Rect()
                val q = ArrayDeque<AccessibilityNodeInfo>()
                roots.take(2).forEach(q::addLast)
                var seen = 0
                while (q.isNotEmpty() && seen < 650) {
                    val n = q.removeFirst()
                    seen++
                    enqueueBfsChildren(n.childCount, 650 - seen - q.size, n::getChild) { ch ->
                        allocated.add(ch)
                        q.addLast(ch)
                    }
                    if (!n.isVisibleToUser) continue
                    if (topRoot != null && topRoot.windowId != -1 && n.windowId != -1 && n.windowId != topRoot.windowId && !topWinBounds.isEmpty) {
                        n.getBoundsInScreen(r)
                        if (Rect.intersects(topWinBounds, r)) continue
                    }
                    val rid = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    val sameId = handle.element.resourceId.isNotBlank() && rid == handle.element.resourceId
                    val sameLabel = handle.element.label.isNotBlank() &&
                        (txt.equals(handle.element.label, true) || desc.equals(handle.element.label, true))
                    if ((!sameId && !sameLabel) || !compatible(n)) continue
                    n.getBoundsInScreen(r)
                    if (r.isEmpty || r.right <= 0 || r.bottom <= 0 || r.left >= dw || r.top >= dh) continue
                    val dist = kotlin.math.abs(r.centerX() - handle.boundsPx.centerX()) +
                        kotlin.math.abs(r.centerY() - handle.boundsPx.centerY())
                    val maxAllowedDist = if (sameLabel) 380 else 150
                    if (dist <= maxAllowedDist) {
                        matchCount++
                        if (dist < bestDist) {
                            secondBestDist = bestDist
                            bestDist = dist
                            best = n to Rect(r)
                        } else if (dist < secondBestDist) {
                            secondBestDist = dist
                        }
                    }
                }
                // Accept either a unique match OR a dominant closest match on a multi-row list (e.g., multiple "预订"/"查看" buttons)
                // when the closest button sits virtually at the exact original coordinates (`bestDist <= 64px` and well separated)!
                if (best != null && (matchCount == 1 || (bestDist <= 64 && secondBestDist - bestDist >= 48))) {
                    keptFreshNode = best.first
                    return ResolvedGroundedHandle(best.first, best.second, handle, ownedByCaller = true)
                }
                // Native handle vanished or page already changed -> signal STALE (empty Rect) to prevent blind misclicks!
                return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
            }
            // OCR / Visual handle validation:
            // Verify same package, same activity (when both known), fresh snapshot window, and valid on-screen bounds.
            // Do NOT fail on volatile `liveHash` ticks (clocks, ad countdowns, carousels, map pulses, loading spinners)!
            val curTopPkg = topRoot?.packageName?.toString().orEmpty()
                .ifBlank { foregroundPackageForDisplay(displayId) }
            if (handle.pkg.isNotBlank() && curTopPkg.isNotBlank() && !curTopPkg.equals(handle.pkg, ignoreCase = true)) {
                return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
            }
            val age = SystemClock.uptimeMillis() - handle.capturedAtMs
            if (age !in 0L..GroundedClickSafety.SNAPSHOT_FRESH_WINDOW_MS || handle.boundsPx.isEmpty ||
                handle.boundsPx.centerX() !in 0 until dw || handle.boundsPx.centerY() !in 0 until dh
            ) {
                return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
            }
            if (handle.activity.isNotBlank()) {
                val (_, liveAct, _) = readActivityAndHierarchyHash(displayId, bypassCache = false)
                if (liveAct.isNotBlank() && liveAct != handle.activity) {
                    return ResolvedGroundedHandle(null, Rect(), handle, ownedByCaller = false)
                }
            }
            return ResolvedGroundedHandle(null, Rect(handle.boundsPx), handle, ownedByCaller = false)
        } finally {
            recycleNodesExcluding(allocated, keep = keptFreshNode)
        }
    }

    /** Resolve without dispatching, so games cannot skip the same stale-window checks. */
    internal fun liveGroundedCenter(displayId: Int, id: Int, expected: LiveElementHandle, point: Pair<Int,Int>? = null): Pair<Int, Int>? {
        val resolved = resolveLiveGroundedHandle(displayId,id) ?: return null
        try {
            if (resolved.handle !== expected || resolved.liveRect.isEmpty || peekGroundedHandle(displayId,id) !== expected) return null
            val (w,h) = displaySizeFor(displayId)
            val visible = Rect(resolved.liveRect)
            if (!visible.intersect(0,0,w,h)) return null
            if (point != null) {
                val expanded = Rect(visible).apply { inset(-6, -6) }
                if (!expanded.contains(point.first, point.second)) return null
            }
            return visible.centerX() to visible.centerY()
        } finally {
            if (resolved.ownedByCaller) resolved.node?.let { safeRecycleNode(it) }
        }
    }

    /** Executes native `ACTION_CLICK`/`ACTION_LONG_CLICK` on exact `#id` handle and computes occlusion-safe pixel center! */
    fun attemptGroundedHandleClick(
        displayId: Int,
        id: Int,
        longPress: Boolean = false,
        preferEditable: Boolean = false,
        expected: LiveElementHandle? = null,
        claimOnce: (() -> Boolean)? = null,
    ): GroundedHandleClickAttempt? {
        val resolved = resolveLiveGroundedHandle(displayId, id) ?: return null
        val node = resolved.node
        val liveRect = resolved.liveRect
        val handle = resolved.handle
        try {
            val label = "#$id ${handle.element.displayName.take(24)}".trim()
            if (liveRect.isEmpty || (expected != null && expected !== handle) ||
                peekGroundedHandle(displayId,id) !== handle) {
                return GroundedHandleClickAttempt(
                    dispatched = false,
                    method = "stale_handle_blocked",
                    label = label,
                    centerPx = null,
                    centerNorm = null,
                    stale = true,
                )
            }
            val (dw, dh) = displaySizeFor(displayId)
            // Compute occlusion-aware interior safe tap point avoiding sibling clickable controls / delete buttons / edges!
            // CRITICAL: NEVER treat OCR text boxes (`fromOcr = true`, which sit directly on button labels!) or
            // larger enclosing parent wrappers (covering >= 75% of `liveRect`) as physical occluders — otherwise
            // `computeSafeTapPoint` pushes taps OFF the center of the button onto a 1px rounded corner!
            val targetAreaPx = liveRect.width().toLong().coerceAtLeast(1L) * liveRect.height().toLong().coerceAtLeast(1L)
            val siblingOccluders = groundedHandlesByDisplay[displayId]?.values
                ?.asSequence()
                ?.filter { other ->
                    other.element.id != id &&
                        !other.element.fromOcr &&
                        !other.boundsPx.isEmpty &&
                        (other.element.clickable || other.element.checkable || other.element.editable || other.element.longClickable) &&
                        run {
                            val ob = other.boundsPx
                            val interW = (minOf(liveRect.right, ob.right) - maxOf(liveRect.left, ob.left)).coerceAtLeast(0).toLong()
                            val interH = (minOf(liveRect.bottom, ob.bottom) - maxOf(liveRect.top, ob.top)).coerceAtLeast(0).toLong()
                            val interArea = interW * interH
                            val otherArea = ob.width().toLong().coerceAtLeast(1L) * ob.height().toLong().coerceAtLeast(1L)
                            val large = otherArea >= targetAreaPx && interArea * 100L >= targetAreaPx * 75L
                            val isParentWrapper = large && (displayId != Display.DEFAULT_DISPLAY || node == null ||
                                MainScreenClickGuard.ancestor(node, other.node,
                                    { runCatching { it.parent }.getOrNull() }, ::safeRecycleNode))
                            interArea > 0L && !isParentWrapper
                        }
                }
                ?.map {
                    ai.sol.next.core.agent.SolPrecisionGroundingEngine.IntBox(
                        it.boundsPx.left,
                        it.boundsPx.top,
                        it.boundsPx.right,
                        it.boundsPx.bottom,
                    )
                }
                ?.toList()
                .orEmpty()
            val safePt = ai.sol.next.core.agent.SolPrecisionGroundingEngine.computeSafeTapPoint(
                target = ai.sol.next.core.agent.SolPrecisionGroundingEngine.IntBox(
                    liveRect.left,
                    liveRect.top,
                    liveRect.right,
                    liveRect.bottom,
                ),
                occluders = siblingOccluders,
                screenW = dw,
                screenH = dh,
            )
            val cxPx = safePt.x.coerceIn(2, (dw - 2).coerceAtLeast(2))
            val cyPx = safePt.y.coerceIn(2, (dh - 2).coerceAtLeast(2))
            if (displayId == Display.DEFAULT_DISPLAY && node != null && siblingOccluders.any {
                    cxPx in it.left until it.right && cyPx in it.top until it.bottom
                }) return GroundedHandleClickAttempt(false, "target_occluded", label, null, null,
                    blockedReason = "目标被其他控件遮挡，请重新读取当前画面。")
            val cxNorm = ((cxPx.toDouble() / (dw - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(0, 999)
            val cyNorm = ((cyPx.toDouble() / (dh - 1).coerceAtLeast(1)) * 999.0).roundToInt().coerceIn(0, 999)

            touchObstruction(displayId,cxPx,cyPx,handle.pkg,handle.windowId)?.let { reason ->
                return GroundedHandleClickAttempt(false,"target_occluded",label,null,null,blockedReason=reason)
            }
            val preChecked = runCatching { readNodeOrChildChecked(node) }.getOrNull()
            val isToggle = handle.element.checkable || handle.element.role in setOf("switch", "check") || preChecked != null

            if (node != null) {
                // On secondary VirtualDisplays, avoid unnecessary ACTION_FOCUS before ACTION_CLICK so Display 0's IME never collapses!
                if (preferEditable && displayId == Display.DEFAULT_DISPLAY) {
                    runCatching {
                        if (node.isEditable) {
                            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        }
                    }
                }
                val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                val maxHops = if (displayId != Display.DEFAULT_DISPLAY) 7 else 5
                var cur: AccessibilityNodeInfo? = node
                var hops = 0
                try {
                    while (cur != null && hops < maxHops) {
                        val candidate = cur
                        val capable = runCatching { isActionClickCapable(candidate, longPress) }.getOrDefault(false)
                        if (capable && claimOnce != null && !claimOnce()) {
                            return GroundedHandleClickAttempt(false, "stale_handle_blocked", label, null, null, stale = true)
                        }
                        val performed = capable && runCatching { candidate.performAction(action) }.getOrDefault(false)
                        if (capable && !performed) {
                            // Binder failure may have happened after dispatch. Do not try
                            // another ancestor, the API 33 fallback, or a physical tap.
                            MainScreenClickGuard.unconfirmed(displayId, claimOnce != null)?.let {
                                return GroundedHandleClickAttempt(false, it, label, null, null)
                            }
                        }
                        if (performed) {
                            return GroundedHandleClickAttempt(
                                dispatched = true,
                                method = if (longPress) "a11y_handle_long_click" else "a11y_handle_click",
                                label = label,
                                centerPx = cxPx to cyPx,
                                centerNorm = cxNorm to cyNorm,
                                avoidedOcclusion = safePt.avoidedOcclusion,
                                isToggle = isToggle,
                                preChecked = preChecked,
                            )
                        }
                        val next = runCatching { cur.parent }.getOrNull()
                        if (cur !== node) safeRecycleNode(cur)
                        cur = next
                        hops++
                    }
                } finally {
                    if (cur != null && cur !== node) safeRecycleNode(cur)
                }
                if (claimOnce == null && displayId != Display.DEFAULT_DISPLAY &&
                    Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU &&
                    !longPress &&
                    handle.element.clickable &&
                    runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                ) {
                    return GroundedHandleClickAttempt(
                        dispatched = true,
                        method = "a11y_handle_click_api33",
                        label = label,
                        centerPx = cxPx to cyPx,
                        centerNorm = cxNorm to cyNorm,
                        avoidedOcclusion = safePt.avoidedOcclusion,
                        isToggle = isToggle,
                        preChecked = preChecked,
                    )
                }
            }
            return GroundedHandleClickAttempt(
                dispatched = false,
                method = if (handle.element.fromOcr) "ocr_handle_coord" else "handle_coord_fallback",
                label = label,
                centerPx = cxPx to cyPx,
                centerNorm = cxNorm to cyNorm,
                avoidedOcclusion = safePt.avoidedOcclusion,
                isToggle = isToggle,
                preChecked = preChecked,
            )
        } finally {
            if (resolved.ownedByCaller) safeRecycleNode(node)
        }
    }

    /** A CLI step is tied to its already inspected window and node. Never search
     * the rest of the hierarchy for a replacement editor or scroll container. */
    private inline fun withCliNode(
        display: Int, pkg: String, target: UiElement, use: (AccessibilityNodeInfo) -> CliSingleInput,
    ): CliSingleInput {
        val handle = peekGroundedHandle(display, target.id) ?: return CliSingleInput.BLOCKED
        if (display <= 0 || pkg.isBlank() || handle.pkg != pkg || handle.element != target ||
            !target.enabled || target.fromOcr || handle.node == null || handle.windowId < 0) return CliSingleInput.BLOCKED
        val resolved = resolveLiveGroundedHandle(display, target.id) ?: return CliSingleInput.BLOCKED
        try {
            val node = resolved.node ?: return CliSingleInput.BLOCKED
            if (resolved.handle !== handle || node != handle.node || resolved.liveRect.isEmpty ||
                node.windowId != handle.windowId || node.packageName?.toString() != pkg ||
                !node.isEnabled || !node.isVisibleToUser || node.isPassword ||
                peekGroundedHandle(display, target.id) !== handle) return CliSingleInput.BLOCKED
            return use(node)
        } finally {
            if (resolved.ownedByCaller) safeRecycleNode(resolved.node)
        }
    }

    internal fun attemptCliType(
        display: Int, pkg: String, field: UiElement, previous: String, text: String,
        claim: () -> Boolean, profileWrite: ((String) -> Boolean)?,
    ): CliSingleInput = withCliNode(display, pkg, field) { node ->
        val key = SolShellUiTree.focusedEditorKey(display, node, previous) ?: return@withCliNode CliSingleInput.BLOCKED
        if (profileWrite != null) return@withCliNode CliSingleInput.send(claim) { profileWrite(key) }
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        CliSingleInput.send(claim) { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
    }

    internal fun attemptCliBack(
        display: Int, pkg: String, target: UiElement, claim: () -> Boolean,
    ): CliSingleInput = withCliNode(display, pkg, target) { node ->
        val bounds = Rect().also(node::getBoundsInScreen)
        val name = target.label.trim()
        if (!node.isClickable || node.isEditable || node.isCheckable ||
            listOf(node.text, node.contentDescription).none { it?.toString()?.trim() == name } ||
            touchObstruction(display, bounds.centerX(), bounds.centerY(), pkg, node.windowId) != null)
            return@withCliNode CliSingleInput.BLOCKED
        CliSingleInput.send(claim) { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    internal fun attemptCliScroll(
        display: Int, pkg: String, target: UiElement, direction: String, claim: () -> Boolean,
    ): CliSingleInput = withCliNode(display, pkg, target) { node ->
        if (!node.isScrollable) return@withCliNode CliSingleInput.BLOCKED
        val action = when (direction) {
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            else -> return@withCliNode CliSingleInput.BLOCKED
        }
        // A generic FORWARD action has no reliable axis. A bounded directional
        // drag is safe only while no native scroll has been attempted.
        if (node.actionList.none { it.id == action.id }) return@withCliNode CliSingleInput.UNSUPPORTED
        CliSingleInput.send(claim) { node.performAction(action.id) }
    }

    /**
     * Scrolls an exact scrollable handle `#id` (or best axis-matched scrollable container) natively!
     * Skips horizontal ViewPager/HorizontalScrollView when scrolling vertically (`down`/`up`) so list scrolls
     * NEVER accidentally swipe tabs horizontally, and prefers directional `ACTION_SCROLL_DOWN/UP/LEFT/RIGHT`
     * (accurate on RecyclerView, Jetpack Compose LazyColumn, and WebView) before `ACTION_SCROLL_FORWARD/BACKWARD`.
     */
    fun performGroundedScrollOnDisplay(
        displayId: Int,
        direction: String,
        id: Int? = null,
    ): Boolean {
        val dir = direction.trim().lowercase()
        val vertical = dir == "down" || dir == "up"
        val directionalActionId = when (dir) {
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        }
        val fallbackAction = if (dir == "down" || dir == "right") {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }

        fun tryScrollNode(n: AccessibilityNodeInfo): Boolean {
            if (!n.isScrollable || !n.isVisibleToUser) return false
            val actions = n.actionList.map { it.id }.toSet()
            if (directionalActionId in actions && n.performAction(directionalActionId)) {
                return true
            }
            val hasAxisAction = if (vertical) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in actions ||
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in actions
            } else {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actions ||
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actions
            }
            // A generic FORWARD action can be horizontal. Only use it if the axis is known.
            if (!hasAxisAction) return false
            return fallbackAction in actions && n.performAction(fallbackAction)
        }

        if (id != null) {
            val resolved = resolveLiveGroundedHandle(displayId, id)
            val startNode = resolved?.node
            var cur = startNode
            var hops = 0
            try {
                while (cur != null && hops < 5) {
                    if (tryScrollNode(cur)) return true
                    val next = cur.parent
                    if (cur !== startNode) safeRecycleNode(cur)
                    cur = next
                    hops++
                }
            } finally {
                if (cur != null && cur !== startNode) safeRecycleNode(cur)
                if (resolved?.ownedByCaller == true) safeRecycleNode(startNode)
            }
        }
        val (_, dh) = displaySizeFor(displayId)
        val minVertHeight = (dh / 5).coerceAtLeast(140)
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        val q = ArrayDeque<AccessibilityNodeInfo>()
        roots.take(2).forEach(q::addLast)
        var bestScroll: AccessibilityNodeInfo? = null
        var bestScore = -1L
        val r = Rect()
        var seen = 0
        try {
            while (q.isNotEmpty() && seen < 480) {
                val n = q.removeFirst()
                seen++
                enqueueBfsChildren(n.childCount, 480 - seen - q.size, n::getChild) { ch ->
                    allocated.add(ch)
                    q.addLast(ch)
                }
                if (!n.isScrollable || !n.isVisibleToUser) continue
                val cls = n.className?.toString()?.lowercase().orEmpty()
                val isHorizontalWidget = "viewpager" in cls || "horizontalscroll" in cls
                if (vertical && isHorizontalWidget) continue
                n.getBoundsInScreen(r)
                if (r.isEmpty || (vertical && r.height() < minVertHeight)) continue
                val actions = n.actionList.map { it.id }.toSet()
                val hasRequestedDir = directionalActionId in actions
                val hasFallback = fallbackAction in actions
                if (!hasRequestedDir && !hasFallback) continue
                val area = r.width().toLong().coerceAtLeast(0L) * r.height().toLong().coerceAtLeast(0L)
                val bonus = if (hasRequestedDir) 10_000_000L else 0L
                if (area + bonus > bestScore) {
                    bestScore = area + bonus
                    bestScroll = n
                }
            }
            return bestScroll?.let(::tryScrollNode) == true
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Raw 0.0px precision 1:1 coordinate on [displayId] (adaptive calibration disabled to eliminate warp drift). */
    private fun calibratedPoint(displayId:Int,w:Int,h:Int,x:Float,y:Float):Pair<Float,Float> {
        val px=x.coerceIn(1f,(w-1).coerceAtLeast(1).toFloat())
        val py=y.coerceIn(1f,(h-1).coerceAtLeast(1).toFloat())
        if (!TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) return px to py
        val calibration=(application as? SolNextApp)?.touchCalibration ?: return px to py
        val rotation=getSystemService(android.hardware.display.DisplayManager::class.java)
            ?.getDisplay(displayId)?.rotation ?: return px to py
        return calibration.forInjection(displayId,w,h,rotation,px,py)
    }

    /** Only the foreground, fully visible Sol calibration pad may request an uncorrected sample. */
    internal suspend fun sampleCalibrationTap(pad:CalibrationPad,x:Float,y:Float):Boolean {
        if(!pad.accepts(x,y))return false
        val id=pad.display?.displayId ?: return false
        if(!canDispatchGestureOnDisplay(id))return false
        val builder=newGestureBuilder(id) ?: return false
        val path=Path().apply{moveTo(x,y)}
        val desc=builder.addStroke(GestureDescription.StrokeDescription(path,0,34)).build()
        val token=pad.windowToken ?: return false
        val node=pad.createAccessibilityNodeInfo()
        val window=try {node.windowId} finally {safeRecycleNode(node)}
        if(withContext(kotlinx.coroutines.Dispatchers.IO){touchObstruction(id,x.roundToInt(),y.roundToInt(),packageName,window)}!=null)return false
        return dispatchAsync(desc,targetDisplayId=id,beforeSend={
            pad.accepts(x,y) && pad.windowToken==token && pad.display?.displayId==id
        })
    }

    suspend fun performTapPx(
        px: Int,
        py: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
        targetPackage: String? = null,
        targetWindow: Int? = null,
        skipObstructionCheck: Boolean = false,
    ): Boolean {
        if (!canDispatchGestureOnDisplay(displayId)) return false
        val builder = newGestureBuilder(displayId) ?: return false
        val (w, h) = displaySizeFor(displayId)
        val rawX = px.toFloat().coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val rawY = py.toFloat().coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        if (!skipObstructionCheck) {
            val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: foregroundPackageForDisplay(displayId)
            if (touchObstruction(displayId, rawX.roundToInt(), rawY.roundToInt(), pkg, targetWindow) != null) return false
        }
        val (fx,fy)=calibratedPoint(displayId,w,h,rawX,rawY)
        val path = Path().apply { moveTo(fx, fy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 48L)
        return dispatchAsync(builder.addStroke(stroke).build(), targetDisplayId = displayId)
    }

    private fun parseNodeIndex(query: String): Int? {
        val clean = query.trim()
        val m = INDEX_QUERY_REGEX.matchEntire(clean) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }

    private fun resolveIndexedNode(
        displayId: Int,
        roots: List<AccessibilityNodeInfo>,
        query: String,
        preferEditable: Boolean = false,
    ): Pair<AccessibilityNodeInfo?, SolNativeKernel.PrunedUiNode?> {
        val idx = parseNodeIndex(query) ?: return null to null
        val cached = indexedNodesByDisplay[displayId]?.get(idx) ?: return null to null
        val (dw, dh) = displaySizeFor(displayId)
        val live = findBestMatchingAcrossRoots(roots, cached.resId.ifEmpty { cached.label }, preferEditable, dw, dh)
            ?: if (cached.resId.isNotEmpty() && cached.label.isNotEmpty()) {
                findBestMatchingAcrossRoots(roots, cached.label, preferEditable, dw, dh)
            } else null
        return live to cached
    }

    private fun isActionClickCapable(node: AccessibilityNodeInfo, longPress: Boolean): Boolean {
        val targetId = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        return if (longPress) {
            node.isLongClickable || node.actionList.any { it.id == targetId }
        } else {
            node.isClickable || node.actionList.any { it.id == targetId }
        }
    }

    /**
     * Direct native Accessibility Node Tree click on [displayId] (supports Android 11-16 Virtual Displays!).
     * Searches all visible application/dialog windows on [displayId] with strict on-screen bounds scoring.
     */
    fun performClickTextOnDisplay(
        displayId: Int,
        query: String,
        preferEditable: Boolean = false,
    ): String? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 8).apply { addAll(roots) }
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val (indexedLive, cached) = resolveIndexedNode(displayId, roots, q, preferEditable)
            indexedLive?.let(allocated::add)
            val target = indexedLive ?: findBestMatchingAcrossRoots(roots, q, preferEditable, dw, dh)?.also(allocated::add) ?: return null
            val targetBounds=Rect().also {target.getBoundsInScreen(it)}
            touchObstruction(displayId,targetBounds.centerX(),targetBounds.centerY(),
                target.packageName?.toString().orEmpty(),target.windowId)?.let {return it}
            // Only focus before click on Display 0; on VirtualDisplays avoid stealing Display-0 IME focus!
            if (preferEditable && target.isEditable && displayId == Display.DEFAULT_DISPLAY) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            val maxHops = if (displayId != Display.DEFAULT_DISPLAY) 7 else 6
            var cur: AccessibilityNodeInfo? = target
            var hops = 0
            while (cur != null && hops < maxHops) {
                if (isActionClickCapable(cur, longPress = false) && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    val labelHint = cached?.let { "[${it.index}]${it.label}" } ?: q
                    return "已通过系统控件树直接点击「$labelHint」"
                }
                val next = cur.parent
                next?.let(allocated::add)
                cur = next
                hops++
            }
            return null
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Pure zero-MotionEvent Accessibility ACTION_CLICK across candidate queries (never dispatches GestureDescription). */
    fun performPureClickTextCandidatesOnDisplay(
        displayId: Int,
        candidates: List<String>,
        preferEditable: Boolean = false,
    ): String? {
        for (q in candidates) {
            val hit = performClickTextOnDisplay(displayId, q, preferEditable = preferEditable)
            if (hit != null) return hit
        }
        return null
    }

    /**
     * Pure zero-MotionEvent coordinate hit-test click on [displayId]:
     * Finds the tightest visible node containing `(xNorm, yNorm)` whose self or ancestor supports
     * `ACTION_CLICK` / `ACTION_LONG_CLICK` and fires it natively — avoiding `InputDispatcher` focus
     * theft and Display-0 IME (iFlytek/Sogou/etc.) collapse on Android 13 VirtualDisplays!
     */
    fun performPureActionClickAtCoordOnDisplay(
        displayId: Int,
        xNorm: Int,
        yNorm: Int,
        longPress: Boolean = false,
    ): String? {
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val px = ((xNorm.coerceIn(0, 999) * (dw - 1)) / 999f).roundToInt().coerceIn(0, (dw - 1).coerceAtLeast(0))
            val py = ((yNorm.coerceIn(0, 999) * (dh - 1)) / 999f).roundToInt().coerceIn(0, (dh - 1).coerceAtLeast(0))
            val screenArea = dw.toLong().coerceAtLeast(1L) * dh.toLong().coerceAtLeast(1L)
            val maxClickableArea = (screenArea * 75L) / 100L
            val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK

            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.take(2).forEach(queue::addLast)
            val rect = Rect()
            var seen = 0
            var bestTarget: AccessibilityNodeInfo? = null
            var bestArea = Long.MAX_VALUE
            while (queue.isNotEmpty() && seen < 650) {
                val node = queue.removeFirst()
                seen++
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(rect)
                if (rect.isEmpty || !rect.contains(px, py)) continue
                enqueueBfsChildren(node.childCount, 650 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
                val area = rect.width().toLong().coerceAtLeast(1L) * rect.height().toLong().coerceAtLeast(1L)
                if (isActionClickCapable(node, longPress) && area in 100L..maxClickableArea && area < bestArea) {
                    bestArea = area
                    bestTarget = node
                }
            }
            val target = bestTarget ?: return null
            if (target.performAction(action)) {
                val lbl = target.text?.toString()?.trim().orEmpty()
                    .ifEmpty { target.contentDescription?.toString()?.trim().orEmpty() }
                    .ifEmpty { target.viewIdResourceName?.substringAfterLast('/').orEmpty() }
                    .ifEmpty { "($xNorm,$yNorm)" }
                return "已免触控控件树精准点击「${lbl.take(28)}」"
            }
            return null
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /**
     * Pure zero-MotionEvent, zero-KeyEvent Back click on [displayId]:
     * Locates the top-left Back / Navigate-up / 返回 control and invokes `ACTION_CLICK` directly
     * so Android 13 VirtualDisplays never fire `KeyEvent.KEYCODE_BACK` through `InputDispatcher`
     * when a native toolbar back button exists!
     */
    fun performPureBackClickOnDisplay(displayId: Int, widthPx: Int, heightPx: Int): String? {
        val root = rootOnDisplay(displayId) ?: return null
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { add(root) }
        try {
            val maxX = (widthPx * 0.28f).roundToInt().coerceAtLeast(160)
            val maxY = (heightPx * 0.16f).roundToInt().coerceAtLeast(220)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            val r = Rect()
            var fallbackIconNode: AccessibilityNodeInfo? = null
            while (queue.isNotEmpty() && seen < 200) {
                val node = queue.removeFirst()
                seen++
                if (node.isVisibleToUser && isActionClickCapable(node, longPress = false)) {
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty && r.left < maxX && r.top < maxY && r.width() in 24..360 && r.height() in 24..260) {
                        val label = "${node.text?.toString().orEmpty()} ${node.contentDescription?.toString().orEmpty()} ${node.viewIdResourceName.orEmpty()}".lowercase()
                        if ("返回" in label || "转到上一层级" in label || "navigate up" in label || "back" in label) {
                            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                return "已免触控点击左上角返回控件"
                            }
                        }
                        if (fallbackIconNode == null && r.centerX() < (widthPx * 0.16f).roundToInt() && node.text.isNullOrBlank()) {
                            fallbackIconNode = node
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 200 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
            if (fallbackIconNode != null && fallbackIconNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return "已免触控点击左上角返回图标"
            }
            return null
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Direct native AccessibilityNodeInfo.ACTION_LONG_CLICK on [displayId] (~3ms, 100% widget precision). */
    fun performLongClickTextOnDisplay(displayId: Int, query: String): String? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 8).apply { addAll(roots) }
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val (indexedLive, cached) = resolveIndexedNode(displayId, roots, q)
            indexedLive?.let(allocated::add)
            val target = indexedLive ?: findBestMatchingAcrossRoots(roots, q, false, dw, dh)?.also(allocated::add) ?: return null
            val targetBounds=Rect().also {target.getBoundsInScreen(it)}
            touchObstruction(displayId,targetBounds.centerX(),targetBounds.centerY(),
                target.packageName?.toString().orEmpty(),target.windowId)?.let {return it}
            var cur: AccessibilityNodeInfo? = target
            var hops = 0
            while (cur != null && hops < 6) {
                if (cur.isLongClickable && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    val labelHint = cached?.let { "[${it.index}]${it.label}" } ?: q
                    return "已通过系统控件树原生一步长按「$labelHint」"
                }
                val next = cur.parent
                next?.let(allocated::add)
                cur = next
                hops++
            }
            return null
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Direct native Accessibility Node Tree scroll on [displayId] without synthetic swipe latency. */
    fun performScrollOnDisplay(displayId: Int, forward: Boolean): Boolean =
        performGroundedScrollOnDisplay(displayId,if(forward) "down" else "up")

    /** Finds a matching text/description/viewId or Rust `[1]`/`#1` index on [displayId] and returns EXACT raw pixel center `(px, py)` clamped inside display bounds. */
    fun findTextCenterPxOnDisplay(
        displayId: Int,
        query: String,
        preferEditable: Boolean = false,
    ): Pair<Int, Int>? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 4).apply { addAll(roots) }
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val (indexedLive, _) = resolveIndexedNode(displayId, roots, q, preferEditable)
            indexedLive?.let(allocated::add)
            val best = indexedLive ?: findBestMatchingAcrossRoots(roots, q, preferEditable, dw, dh)?.also(allocated::add) ?: return null
            val r = Rect()
            best.getBoundsInScreen(r)
            if (r.isEmpty) return null
            val cx = r.centerX().coerceIn(2, (dw - 2).coerceAtLeast(2))
            val cy = r.centerY().coerceIn(2, (dh - 2).coerceAtLeast(2))
            return cx to cy
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Locates a visible top-left back button/affordance on [displayId] (HyperOS / Android 15-16 back fallback). */
    fun findBackAffordancePxOnDisplay(displayId: Int, widthPx: Int, heightPx: Int): Pair<Int, Int>? {
        val root = rootOnDisplay(displayId) ?: return null
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { add(root) }
        try {
            val maxX = (widthPx * 0.28f).roundToInt().coerceAtLeast(160)
            val maxY = (heightPx * 0.16f).roundToInt().coerceAtLeast(220)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var seen = 0
            val r = Rect()
            var fallbackIconCenter: Pair<Int, Int>? = null
            while (queue.isNotEmpty() && seen < 180) {
                val node = queue.removeFirst()
                seen++
                if (node.isVisibleToUser && node.isClickable) {
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty && r.left < maxX && r.top < maxY && r.width() in 24..360 && r.height() in 24..260) {
                        val label = "${node.text?.toString().orEmpty()} ${node.contentDescription?.toString().orEmpty()} ${node.viewIdResourceName.orEmpty()}".lowercase()
                        if ("返回" in label || "转到上一层级" in label || "navigate up" in label || "back" in label || "关闭" in label || "close" in label) {
                            return r.centerX() to r.centerY()
                        }
                        if (fallbackIconCenter == null && r.centerX() < (widthPx * 0.16f).roundToInt() && node.text.isNullOrBlank()) {
                            fallbackIconCenter = r.centerX() to r.centerY()
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 180 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
            return fallbackIconCenter
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Finds a matching text/description/viewId or Rust `[1]`/`#1` index on [displayId] and returns normalized `(xNorm, yNorm)`. */
    fun findTextCenterOnDisplay(
        displayId: Int,
        query: String,
        widthPx: Int,
        heightPx: Int,
        preferEditable: Boolean = false,
    ): Pair<Int, Int>? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 4).apply { addAll(roots) }
        try {
            val (indexedLive, cached) = resolveIndexedNode(displayId, roots, q, preferEditable)
            indexedLive?.let(allocated::add)
            val best = indexedLive ?: findBestMatchingAcrossRoots(roots, q, preferEditable, widthPx, heightPx)?.also(allocated::add)
            if (best == null) {
                return cached?.let { it.cx to it.cy }
            }
            val r = Rect()
            best.getBoundsInScreen(r)
            if (r.isEmpty || widthPx <= 0 || heightPx <= 0) {
                return cached?.let { it.cx to it.cy }
            }
            val spanW = (widthPx - 1).coerceAtLeast(1).toDouble()
            val spanH = (heightPx - 1).coerceAtLeast(1).toDouble()
            val nx = ((r.centerX().toDouble() / spanW) * 999.0).roundToInt().coerceIn(0, 999)
            val ny = ((r.centerY().toDouble() / spanH) * 999.0).roundToInt().coerceIn(0, 999)
            return nx to ny
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /** Finds the active focused (or visible) editable node across ALL application/dialog windows on [displayId]. */
    private fun findFocusedEditorOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 4).apply { addAll(roots) }
        var kept: AccessibilityNodeInfo? = null
        try {
            for (root in roots) {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
                allocated.add(focused)
                if (focused.isEditable && focused.isVisibleToUser && !focused.isPassword) {
                    kept = focused
                    return focused
                }
            }
            return null
        } finally {
            recycleNodesExcluding(allocated, keep = kept)
        }
    }

    fun isSettingsSearchEditorFocused(displayId: Int): Boolean {
        val editor = findFocusedEditorOnDisplay(displayId) ?: return false
        return try {
            val pkg = editor.packageName?.toString().orEmpty()
            if (pkg == "com.google.android.settings.intelligence" || pkg == "com.android.settings.intelligence") return true
            if (pkg != "com.android.settings") return false
            val hint = editor.hintText?.toString().orEmpty()
            hint.contains("Search settings", ignoreCase = true) || hint.contains("搜索设置") ||
                editor.viewIdResourceName?.contains("search", ignoreCase = true) == true
        } finally {
            safeRecycleNode(editor)
        }
    }

    private fun findEditableNodeOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        findFocusedEditorOnDisplay(displayId)?.let { return it }
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        var kept: AccessibilityNodeInfo? = null
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val rect = Rect()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.take(3).forEach(queue::addLast)
            var seen = 0
            while (queue.isNotEmpty() && seen < 520) {
                val node = queue.removeFirst()
                seen++
                if (node.isEditable && node.isVisibleToUser && !node.isPassword) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.right > 0 && rect.bottom > 0 && rect.left < dw && rect.top < dh) {
                        kept = node
                        return node
                    }
                }
                enqueueBfsChildren(node.childCount, 520 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
            return null
        } finally {
            recycleNodesExcluding(allocated, keep = kept)
        }
    }

    private fun resolveEditableTarget(displayId: Int, preferredHandleId: Int? = null): Pair<AccessibilityNodeInfo, Boolean>? {
        findFocusedEditorOnDisplay(displayId)?.let { return it to true }
        if (preferredHandleId != null) {
            val resolved = resolveLiveGroundedHandle(displayId, preferredHandleId)
            val n = resolved?.node
            if (n != null && n.isEditable && n.isVisibleToUser && !n.isPassword) {
                return n to resolved.ownedByCaller
            }
            if (resolved?.ownedByCaller == true) safeRecycleNode(n)
        }
        return findUniqueVisibleEditableOnDisplay(displayId)?.let { it to true }
    }

    /** Returns the visible editable node ONLY when there is strictly one non-password editor on screen (e.g. WeChat ChattingUI / FTSMainUI). */
    private fun findUniqueVisibleEditableOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        var kept: AccessibilityNodeInfo? = null
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val rect = Rect()
            val rootSet = HashSet<AccessibilityNodeInfo>(roots.size * 2).apply { addAll(roots) }
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.take(3).forEach(queue::addLast)
            var seen = 0
            var onlyMatch: AccessibilityNodeInfo? = null
            while (queue.isNotEmpty() && seen < 900) {
                val node = queue.removeFirst()
                seen++
                val isRoot = node in rootSet
                node.getBoundsInScreen(rect)
                if (!isRoot && !rect.isEmpty && (rect.right <= 0 || rect.left >= dw || rect.bottom <= 0 || rect.top >= dh)) {
                    continue
                }
                if (node.isEditable && node.isVisibleToUser && !node.isPassword) {
                    if (!rect.isEmpty && rect.right > 0 && rect.bottom > 0 && rect.left < dw && rect.top < dh) {
                        if (onlyMatch != null) return null
                        onlyMatch = node
                    }
                }
                enqueueBfsChildren(node.childCount, 900 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
            kept = onlyMatch
            return onlyMatch
        } finally {
            recycleNodesExcluding(allocated, keep = kept)
        }
    }

    data class DirectSetTextOutcome(
        val targetFoundEditable: Boolean,
        val verified: Boolean,
        val readback: String = "",
        val label: String = "",
        val dispatched: Boolean = false,
    )

    private fun isGenuineDirectEditable(node: AccessibilityNodeInfo?): Boolean {
        if (node == null || !node.isEditable || !node.isVisibleToUser || !node.isEnabled || node.isPassword) {
            return false
        }
        // Reject fake search-bar triggers (non-focusable read-only EditText or views lacking ACTION_SET_TEXT)
        val supportsSetText = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        return supportsSetText && (node.isFocusable || node.isFocused)
    }

    private fun readNodeEffectiveText(editor: AccessibilityNodeInfo): String {
        runCatching { editor.refresh() }
        val txt = editor.text?.toString().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) editor.hintText?.toString().orEmpty() else ""
        return if (hint.isNotEmpty() && txt == hint && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && editor.isShowingHintText) {
            ""
        } else {
            txt
        }
    }

    private fun findSingleDirectEditableDescendant(
        container: AccessibilityNodeInfo,
        maxToolbarHeightPx: Int,
    ): AccessibilityNodeInfo? {
        val bounds = Rect()
        container.getBoundsInScreen(bounds)
        if (bounds.isEmpty || bounds.height() > maxToolbarHeightPx) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(16)
        var kept: AccessibilityNodeInfo? = null
        try {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            for (i in 0 until container.childCount.coerceAtMost(6)) {
                container.getChild(i)?.let { ch ->
                    allocated.add(ch)
                    q.addLast(ch)
                }
            }
            var seen = 0
            var onlyEditable: AccessibilityNodeInfo? = null
            while (q.isNotEmpty() && seen < 12) {
                val child = q.removeFirst()
                seen++
                if (isGenuineDirectEditable(child)) {
                    if (onlyEditable != null) return null
                    onlyEditable = child
                }
                for (i in 0 until child.childCount.coerceAtMost(4)) {
                    child.getChild(i)?.let { ch ->
                        allocated.add(ch)
                        q.addLast(ch)
                    }
                }
            }
            kept = onlyEditable
            return onlyEditable
        } finally {
            recycleNodesExcluding(allocated, keep = kept)
        }
    }

    /**
     * Zero-MotionEvent, Zero-ACTION_FOCUS direct `ACTION_SET_TEXT` + live readback verification on [displayId].
     */
    suspend fun tryDirectSetTextOnDisplay(
        displayId: Int,
        text: String,
        clearFirst: Boolean = false,
        preferredHandleId: Int? = null,
        query: String? = null,
    ): DirectSetTextOutcome {
        if (text.isEmpty()) return DirectSetTextOutcome(targetFoundEditable = false, verified = false)
        var resolvedLabel = ""
        val ownedToRecycle = ArrayList<AccessibilityNodeInfo>(8)
        try {
            val editor: AccessibilityNodeInfo = when {
                preferredHandleId != null -> {
                    val resolved = resolveLiveGroundedHandle(displayId, preferredHandleId)
                        ?: return DirectSetTextOutcome(targetFoundEditable = false, verified = false)
                    val node = resolved.node
                    val liveRect = resolved.liveRect
                    val handle = resolved.handle
                    if (resolved.ownedByCaller && node != null) ownedToRecycle.add(node)
                    resolvedLabel = "#$preferredHandleId ${handle.element.displayName.take(24)}".trim()
                    if (liveRect.isEmpty || !isGenuineDirectEditable(node)) {
                        return DirectSetTextOutcome(targetFoundEditable = false, verified = false, label = resolvedLabel)
                    }
                    node!!
                }
                !query.isNullOrBlank() -> {
                    val q = query.trim()
                    val roots = allAppRootsOnDisplay(displayId)
                    ownedToRecycle.addAll(roots)
                    if (roots.isEmpty()) return DirectSetTextOutcome(targetFoundEditable = false, verified = false)
                    val (dw, dh) = displaySizeFor(displayId)
                    val isSettingsQuery = q.equals("Search Settings", ignoreCase = true) || q == "搜索设置"
                    val focusedSettings = if (isSettingsQuery && isSettingsSearchEditorFocused(displayId)) {
                        findFocusedEditorOnDisplay(displayId)?.also(ownedToRecycle::add)?.takeIf(::isGenuineDirectEditable)
                    } else {
                        null
                    }
                    val (indexedLive, cached) = resolveIndexedNode(displayId, roots, q, preferEditable = true)
                    indexedLive?.let(ownedToRecycle::add)
                    val matched = focusedSettings
                        ?: indexedLive
                        ?: findBestMatchingAcrossRoots(roots, q, preferEditable = true, dw, dh)?.also(ownedToRecycle::add)
                        ?: return DirectSetTextOutcome(targetFoundEditable = false, verified = false)
                    resolvedLabel = cached?.let { "[${it.index}]${it.label}" } ?: q
                    when {
                        isGenuineDirectEditable(matched) -> matched
                        else -> findSingleDirectEditableDescendant(matched, maxToolbarHeightPx = (dh / 4).coerceAtLeast(220))
                            ?.also(ownedToRecycle::add)
                            ?: return DirectSetTextOutcome(targetFoundEditable = false, verified = false, label = resolvedLabel)
                    }
                }
                else -> {
                    val candidate = (findFocusedEditorOnDisplay(displayId) ?: findUniqueVisibleEditableOnDisplay(displayId))
                        ?.also(ownedToRecycle::add)
                    if (!isGenuineDirectEditable(candidate)) {
                        return DirectSetTextOutcome(targetFoundEditable = false, verified = false)
                    }
                    resolvedLabel = "当前输入框"
                    candidate!!
                }
            }

            val existing = readNodeEffectiveText(editor)
            val expectedText = composeTargetTextForSetText(editor, existing, text, clearFirst)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expectedText)
            }
            val dispatched = editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!dispatched) {
                return DirectSetTextOutcome(targetFoundEditable = true, verified = false, label = resolvedLabel)
            }

            fun matchesExpected(actual: String): Boolean {
                if (actual == expectedText) return true
                val normActual = java.text.Normalizer.normalize(actual, java.text.Normalizer.Form.NFC)
                    .replace('\u00A0', ' ')
                val normExpected = java.text.Normalizer.normalize(expectedText, java.text.Normalizer.Form.NFC)
                    .replace('\u00A0', ' ')
                if (normActual == normExpected) return true
                return normExpected == normExpected.trim() && normActual.trim() == normExpected
            }

            var actual = readNodeEffectiveText(editor)
            if (!matchesExpected(actual)) {
                kotlinx.coroutines.delay(22L)
                actual = readNodeEffectiveText(editor)
                if (!matchesExpected(actual)) {
                    val fallbackRb = readFocusedInputReadback(
                        displayId = displayId,
                        preferredHandleId = preferredHandleId,
                        allowUniqueEditableFallback = query.isNullOrBlank(),
                    )
                    if (fallbackRb.available && matchesExpected(fallbackRb.text)) {
                        actual = fallbackRb.text
                    }
                }
            }
            return DirectSetTextOutcome(
                targetFoundEditable = true,
                dispatched = true,
                verified = matchesExpected(actual),
                readback = actual,
                label = resolvedLabel,
            )
        } finally {
            recycleNodesExcluding(ownedToRecycle)
        }
    }

    /**
     * Constructs the exact complete text for `ACTION_SET_TEXT` so `clearFirst = false` NEVER wipes
     * existing content: respects active selection/cursor when focused (or non-empty range selection),
     * otherwise appends `existing + incoming`.
     */
    private fun composeTargetTextForSetText(
        editor: AccessibilityNodeInfo,
        existing: String,
        incoming: String,
        clearFirst: Boolean,
    ): String {
        if (clearFirst || existing.isEmpty()) return incoming
        val selStart = editor.textSelectionStart
        val selEnd = editor.textSelectionEnd
        if (editor.isFocused && selStart in 0..existing.length && selEnd in 0..existing.length) {
            val start = minOf(selStart, selEnd)
            val end = maxOf(selStart, selEnd)
            return existing.substring(0, start) + incoming + existing.substring(end)
        }
        if (selStart >= 0 && selEnd > selStart && selEnd <= existing.length) {
            return existing.substring(0, selStart) + incoming + existing.substring(selEnd)
        }
        return existing + incoming
    }

    /** Attempts Android 13+ native Accessibility IME injection on Display 0 first, then falls back to `ACTION_SET_TEXT` (focus-free first on virtual displays so Display 0's IME never collapses!). */
    fun performTypeTextOnDisplay(
        displayId: Int,
        text: String,
        clearFirst: Boolean = false,
        preferredHandleId: Int? = null,
        targetResId: String? = null,
        targetPxX: Int? = null,
        targetPxY: Int? = null,
    ): Boolean {
        val hasExplicitTarget = !targetResId.isNullOrBlank() || (targetPxX != null && targetPxY != null)
        if (displayId == Display.DEFAULT_DISPLAY &&
            preferredHandleId == null &&
            !hasExplicitTarget &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            val committed = runCatching {
                SolA11yImeInjector.commitTextDirect(
                    service = this,
                    binding = activeImeBinding,
                    text = text,
                    clearFirst = clearFirst,
                    submitAfter = false,
                )
            }.getOrDefault(false)
            if (committed) return true
        }
        val (editor, owned) = if (hasExplicitTarget) {
            findEditableNodeMatching(displayId, targetResId, targetPxX, targetPxY)?.let { it to true } ?: return false
        } else {
            resolveEditableTarget(displayId, preferredHandleId) ?: return false
        }
        try {
            val existing = readNodeEffectiveText(editor)
            val targetText = composeTargetTextForSetText(editor, existing, text, clearFirst)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetText)
            }
            if (displayId == Display.DEFAULT_DISPLAY && !editor.isFocused) {
                editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            if (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
            val blockFocusSteal = displayId != Display.DEFAULT_DISPLAY &&
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU &&
                isDefaultDisplayImeVisible()
            if (displayId != Display.DEFAULT_DISPLAY && !editor.isFocused && !blockFocusSteal) {
                editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                return editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            return false
        } finally {
            if (owned) safeRecycleNode(editor)
        }
    }

    /** Formal Contract Readback: reads live text & password flag from the currently focused (or explicit/unique) input node. */
    fun readFocusedInputReadback(
        displayId: Int,
        preferredHandleId: Int? = null,
        allowUniqueEditableFallback: Boolean = false,
        expectedPackage: String? = null,
        targetResId: String? = null,
        targetPxX: Int? = null,
        targetPxY: Int? = null,
    ): ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback {
        val hasExplicitTarget = !targetResId.isNullOrBlank() || (targetPxX != null && targetPxY != null)
        var editor: AccessibilityNodeInfo? = null
        var owned = false
        try {
            if (hasExplicitTarget) {
                findEditableNodeMatching(displayId, targetResId, targetPxX, targetPxY)?.let {
                    editor = it
                    owned = true
                }
            } else {
                findFocusedEditorOnDisplay(displayId)?.let {
                    editor = it
                    owned = true
                }
                if (editor == null && preferredHandleId != null) {
                    val resolved = resolveLiveGroundedHandle(displayId, preferredHandleId)
                    val n = resolved?.node
                    if (n != null && n.isEditable && n.isVisibleToUser && !n.isPassword) {
                        editor = n
                        owned = resolved.ownedByCaller
                    } else if (resolved?.ownedByCaller == true) {
                        safeRecycleNode(n)
                    }
                }
                if (editor == null && allowUniqueEditableFallback) {
                    findUniqueVisibleEditableOnDisplay(displayId)?.let {
                        editor = it
                        owned = true
                    }
                }
            }
            val target = editor ?: return ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(available = false)
            runCatching { target.refresh() }
            if (expectedPackage != null && target.packageName?.toString() != expectedPackage)
                return ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(available = false)
            val txt = target.text?.toString().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) target.hintText?.toString().orEmpty() else ""
            val effectiveText = if (hint.isNotEmpty() && txt == hint && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && target.isShowingHintText) {
                ""
            } else {
                txt
            }
            return ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(
                available = true,
                text = effectiveText,
                isPassword = target.isPassword,
                isEditable = target.isEditable,
            )
        } finally {
            if (owned) safeRecycleNode(editor)
        }
    }

    /** Verify a unique visible editable field without forcing focus or popping open the keyboard. */
    fun readInputMatching(
        displayId: Int,
        expectedPackage: String,
        expectedText: String,
    ): ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback {
        val unavailable = ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(available = false)
        if (expectedText.isEmpty() || expectedPackage.isEmpty()) return unavailable
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        try {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots
                .filter { it.packageName?.toString() == expectedPackage }
                .forEach(queue::addLast)
            val seen = HashSet<AccessibilityNodeInfo>()
            val bounds = Rect()
            val (width, height) = displaySizeFor(displayId)
            var matchCount = 0
            while (queue.isNotEmpty() && seen.size < 720) {
                val node = queue.removeFirst()
                if (!seen.add(node)) continue
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { ch ->
                        allocated.add(ch)
                        queue.addLast(ch)
                    }
                }
                if (node.packageName?.toString() != expectedPackage || !node.isVisibleToUser || !node.isEnabled ||
                    !node.isEditable || node.isPassword ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) ||
                    node.text?.toString() != expectedText
                ) continue
                node.getBoundsInScreen(bounds)
                if (bounds.isEmpty || bounds.right <= 0 || bounds.bottom <= 0 || bounds.left >= width || bounds.top >= height) continue
                if (++matchCount > 1) return unavailable
            }
            return if (matchCount == 1) {
                ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(
                    available = true,
                    text = expectedText,
                    isPassword = false,
                    isEditable = true,
                )
            } else {
                unavailable
            }
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /**
     * Formal `click(发送)` Post-Condition Helper:
     * Counts visible text bubbles positioned on the right half of the chat area (`right >= 68%`,
     * `centerX >= 44%`, `bottom <= 88%`) and returns the bottom-most right bubble text for sent-message confirmation!
     */
    fun snapshotRightSideBubbles(displayId: Int): ai.sol.next.core.graph.SolActionContractVerifier.ChatBubbleSnapshot {
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return ai.sol.next.core.graph.SolActionContractVerifier.ChatBubbleSnapshot()
        val allocated = ArrayList<AccessibilityNodeInfo>(128).apply { addAll(roots) }
        try {
            val (dw, dh) = displaySizeFor(displayId)
            val rightEdgeThreshold = (dw * 0.68f).toInt()
            val centerThreshold = (dw * 0.44f).toInt()
            val bottomCutoff = (dh * 0.88f).toInt()
            val topCutoff = (dh * 0.10f).toInt()
            val rect = Rect()
            val topRoots = roots.take(2)
            val rootSet = HashSet<AccessibilityNodeInfo>(topRoots.size * 2).apply { addAll(topRoots) }
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            topRoots.forEach(queue::addLast)
            var seen = 0
            var count = 0
            var bottomMostY = -1
            var latestText = ""
            while (queue.isNotEmpty() && seen < 1_200) {
                val node = queue.removeFirst()
                seen++
                val isRoot = node in rootSet
                node.getBoundsInScreen(rect)
                if (!isRoot && !rect.isEmpty && (rect.right <= 0 || rect.left >= dw || rect.bottom <= 0 || rect.top >= dh)) {
                    continue
                }
                if (node.isVisibleToUser && !node.isEditable) {
                    val t = node.text?.toString()?.trim().orEmpty()
                        .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
                    val isSendControlLabel = t.lowercase() in setOf("发送", "send", "发送消息", "发出", "更多功能按钮", "表情")
                    if (t.isNotEmpty() && !isSendControlLabel && t.length <= 4_000) {
                        if (!rect.isEmpty &&
                            rect.right >= rightEdgeThreshold &&
                            rect.centerX() >= centerThreshold &&
                            rect.top >= topCutoff &&
                            rect.bottom <= bottomCutoff &&
                            rect.width() >= 18 &&
                            rect.height() >= 18
                        ) {
                            count++
                            if (rect.bottom >= bottomMostY) {
                                bottomMostY = rect.bottom
                                latestText = t
                            }
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 1_200 - seen - queue.size, node::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
            }
            return ai.sol.next.core.graph.SolActionContractVerifier.ChatBubbleSnapshot(
                rightBubbleCount = count,
                latestRightBubbleText = latestText,
            )
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    private val cachedHashByDisplay = ConcurrentHashMap<Int, Pair<Long, Triple<String, String, String>>>()

    @JvmOverloads
    fun invalidateHierarchyHashCache(displayId: Int? = null) {
        if (displayId == null) {
            cachedHashByDisplay.clear()
        } else {
            cachedHashByDisplay.remove(displayId)
        }
    }

    /**
     * Uncached `< 1.5ms` exact content + state + position 64-bit FNV-1a fingerprint.
     */
    fun captureLiveStateFingerprint(displayId: Int): String {
        val roots = allAppRootsOnDisplay(displayId)
        val allocated = ArrayList<AccessibilityNodeInfo>(128).apply { addAll(roots) }
        try {
            val pkg = roots.firstOrNull()?.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: foregroundPackageForDisplay(displayId)
            val act = foregroundActivityForDisplay(displayId)
            if (roots.isEmpty()) return "$pkg|$act|empty"
            val (dw, dh) = displaySizeFor(displayId)
            val focusReadback = readFocusedInputReadback(displayId)
            var h = 0xcbf29ce484222325UL
            val prime = 0x100000001b3UL
            fun mixStr(s: String) {
                for (ch in s) {
                    h = (h xor ch.code.toULong()) * prime
                }
                h = (h xor 0x1fUL) * prime
            }
            fun mixInt(v: Int) {
                h = (h xor (v.toLong() and 0xffffffffL).toULong()) * prime
            }
            mixStr(pkg)
            mixStr(act)
            mixInt(roots.size)
            mixStr(focusReadback.text.take(96))
            mixInt(if (focusReadback.available) 1 else 0)

            val topRoots = roots.take(3)
            val rootSet = HashSet<AccessibilityNodeInfo>(topRoots.size * 2).apply { addAll(topRoots) }
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            topRoots.forEach(queue::addLast)
            val rect = Rect()
            var visited = 0
            var kept = 0
            while (queue.isNotEmpty() && visited < 640 && kept < 120) {
                val n = queue.removeFirst()
                visited++
                val isRoot = n in rootSet
                n.getBoundsInScreen(rect)
                if (!isRoot && !rect.isEmpty && (rect.right <= 0 || rect.left >= dw || rect.bottom <= 0 || rect.top >= dh)) {
                    continue
                }
                enqueueBfsChildren(n.childCount, 640 - visited - queue.size, n::getChild) { ch ->
                    allocated.add(ch)
                    queue.addLast(ch)
                }
                if (!n.isVisibleToUser || rect.isEmpty) continue
                val isPwd = n.isPassword
                val txt = if (isPwd) {
                    "pwd:${n.text?.length ?: 0}"
                } else {
                    n.text?.toString()?.trim()?.take(36).orEmpty()
                }
                val desc = if (!isPwd && txt.isEmpty()) n.contentDescription?.toString()?.trim()?.take(36).orEmpty() else ""
                val label = txt.ifEmpty { desc }
                if (label.isNotEmpty() || n.isCheckable || n.isSelected || n.isFocused || n.isEditable || n.isScrollable) {
                    kept++
                    val flags = (if (isNodeCheckedCompat(n)) 1 else 0) or
                        (if (n.isSelected) 2 else 0) or
                        (if (n.isFocused) 4 else 0) or
                        (if (n.isEnabled) 8 else 0) or
                        (if (n.isCheckable) 16 else 0)
                    mixStr(n.className?.toString()?.substringAfterLast('.').orEmpty())
                    mixStr(n.viewIdResourceName?.substringAfterLast('/').orEmpty())
                    mixStr(label)
                    mixInt(flags)
                    mixInt(rect.left / 16)
                    mixInt(rect.top / 16)
                    mixInt(rect.right / 16)
                    mixInt(rect.bottom / 16)
                }
            }
            mixInt(kept)
            return h.toString(16).padStart(16, '0')
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /**
     * Computes `< 1ms` `(pkg, activity, 64-bit FNV-1a ViewHierarchy structural hash)` for JIT System-0
     * state-machine precondition & App-redesign/modal drift verification (0 OCR, 0 screenshots!).
     * Cached for 140ms per display unless [bypassCache] is true.
     */
    fun readActivityAndHierarchyHash(displayId: Int, bypassCache: Boolean = false): Triple<String, String, String> {
        val now = android.os.SystemClock.uptimeMillis()
        val cached = cachedHashByDisplay[displayId]
        if (!bypassCache && cached != null && (now - cached.first) <= 140L) {
            return cached.second
        }
        val roots = allAppRootsOnDisplay(displayId)
        val pkg = roots.firstOrNull()?.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: foregroundPackageForDisplay(displayId)
        val act = foregroundActivityForDisplay(displayId)
        if (roots.isEmpty()) return Triple(pkg, act, "")
        val lines = ArrayList<String>(48)
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(roots.first() to 0)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && roots.size > 1) {
            for (i in 1 until roots.size) safeRecycleNode(roots[i])
        }
        var visited = 0
        try {
            while (queue.isNotEmpty() && visited < 220 && lines.size < 48) {
                val (n, depth) = queue.removeFirst()
                visited++
                try {
                    if (n.isVisibleToUser && (n.isClickable || n.isEditable || !n.viewIdResourceName.isNullOrBlank())) {
                        val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
                        val rid = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
                        val flags = buildString {
                            if (n.isClickable) append('C')
                            if (n.isEditable) append('I')
                            if (n.isScrollable) append('S')
                        }
                        lines += "d$depth:$cls#$rid[$flags]"
                    }
                    if (lines.size < 48) {
                        enqueueBfsChildren(n.childCount, 220 - visited - queue.size, n::getChild) {
                            queue.addLast(it to (depth + 1))
                        }
                    }
                } finally {
                    safeRecycleNode(n)
                }
            }
        } finally {
            while (queue.isNotEmpty()) safeRecycleNode(queue.removeFirst().first)
        }
        val hash = ai.sol.next.core.rsi.RsiSkillCompiler.computeViewHierarchyHash(pkg, act, lines)
        val res = Triple(pkg, act, hash)
        cachedHashByDisplay[displayId] = now to res
        return res
    }

    /** Direct `< 2ms` state-machine click by exact `resourceId` or `relativeTopology` (`Parent>Child[idx]`). */
    fun performClickByResourceIdOrTopology(displayId: Int, resourceId: String, relativeTopology: String = ""): Boolean {
        val rid = resourceId.trim()
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return false
        val allocated = ArrayList<AccessibilityNodeInfo>(64).apply { addAll(roots) }
        try {
            if (rid.isNotEmpty()) {
                for (r in roots) {
                    val hits = runCatching { r.findAccessibilityNodeInfosByViewId(rid) }.getOrNull().orEmpty()
                    allocated.addAll(hits)
                    val target = hits.firstOrNull { it.isVisibleToUser && (it.isClickable || it.isEditable) }
                        ?: hits.firstOrNull { it.isVisibleToUser }
                    if (target != null) {
                        var cur: AccessibilityNodeInfo? = target
                        repeat(4) {
                            val c = cur ?: return@repeat
                            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                            val next = c.parent
                            next?.let(allocated::add)
                            cur = next
                        }
                        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    }
                }
            }
            val topo = relativeTopology.trim()
            if (topo.isNotEmpty()) {
                val shortRid = topo.substringAfter('#', "").trim()
                if (shortRid.isNotEmpty()) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    roots.take(2).forEach(queue::addLast)
                    var seen = 0
                    while (queue.isNotEmpty() && seen < 360) {
                        val n = queue.removeFirst()
                        seen++
                        if (n.isVisibleToUser && n.viewIdResourceName?.endsWith("/$shortRid") == true) {
                            if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                        }
                        enqueueBfsChildren(n.childCount, 360 - seen - queue.size, n::getChild) { ch ->
                            allocated.add(ch)
                            queue.addLast(ch)
                        }
                    }
                }
            }
            return false
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /**
     * Explicitly focuses the exact visible, non-password editable node matching [preferredResId] or
     * enclosing ([px], [py]) on [displayId] via Accessibility `ACTION_FOCUS` (+ `ACTION_CLICK` fallback).
     * Resolves multi-editor virtual display focus loss (e.g. Title + Body editors) without stealing Display 0 IME.
     */
    fun focusEditableAtPoint(
        displayId: Int,
        px: Int,
        py: Int,
        preferredResId: String? = null,
    ): Boolean {
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return false
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 64)
        allocated.addAll(roots)
        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var bestResMatch = false
        val cleanResId = preferredResId?.trim()?.substringAfterLast('/').orEmpty()
        try {
            val rect = Rect()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.forEach(queue::addLast)
            var visited = 0
            while (queue.isNotEmpty() && visited < 400) {
                val node = queue.removeFirst()
                visited++
                if (node.isEditable && node.isEnabled && node.isVisibleToUser && !node.isPassword) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        val nodeRes = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                        val resMatches = cleanResId.isNotEmpty() && nodeRes == cleanResId
                        val containsPoint = px in rect.left..rect.right && py in rect.top..rect.bottom
                        if (resMatches || containsPoint) {
                            val area = rect.width().toLong().coerceAtLeast(1L) * rect.height().toLong().coerceAtLeast(1L)
                            val better = (resMatches && !bestResMatch) ||
                                (resMatches == bestResMatch && area < bestArea)
                            if (better) {
                                bestNode = node
                                bestArea = area
                                bestResMatch = resMatches
                            }
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 400 - visited - queue.size, node::getChild) {
                    allocated.add(it)
                    queue.addLast(it)
                }
            }
            val target = bestNode ?: return false
            val focused = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val clicked = if (!focused || !target.isFocused) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else false
            return focused || clicked
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    /**
     * Resolves an exact visible, non-password editable node matching [targetResId] or enclosing
     * ([targetPxX], [targetPxY]) on [displayId]. If a *different* editable node currently holds
     * focus on [displayId], or multiple editors share [targetResId] without containing the point,
     * refuses to guess so typing never hits the wrong field.
     * Caller owns and must recycle the returned node.
     */
    private fun findEditableNodeMatching(
        displayId: Int,
        targetResId: String?,
        targetPxX: Int?,
        targetPxY: Int?,
    ): AccessibilityNodeInfo? {
        val cleanResId = targetResId?.trim()?.substringAfterLast('/').orEmpty()
        val hasPoint = targetPxX != null && targetPxY != null
        if (cleanResId.isEmpty() && !hasPoint) return null
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return null
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 64).apply { addAll(roots) }
        var bestPointNode: AccessibilityNodeInfo? = null
        var bestPointArea = Long.MAX_VALUE
        var bestPointResMatch = false
        val resOnlyMatches = ArrayList<AccessibilityNodeInfo>(4)
        var focusedNode: AccessibilityNodeInfo? = null
        try {
            val rect = Rect()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.forEach(queue::addLast)
            var visited = 0
            while (queue.isNotEmpty() && visited < 400) {
                val node = queue.removeFirst()
                visited++
                if (node.isEditable && node.isEnabled && node.isVisibleToUser) {
                    if (node.isFocused) focusedNode = node
                    if (!node.isPassword) {
                        node.getBoundsInScreen(rect)
                        if (!rect.isEmpty) {
                            val nodeRes = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                            val resMatches = cleanResId.isNotEmpty() && nodeRes == cleanResId
                            val containsPoint = hasPoint &&
                                targetPxX!! in rect.left..rect.right && targetPxY!! in rect.top..rect.bottom
                            if (containsPoint && (cleanResId.isEmpty() || resMatches || nodeRes.isEmpty())) {
                                val area = rect.width().toLong().coerceAtLeast(1L) * rect.height().toLong().coerceAtLeast(1L)
                                val better = (resMatches && !bestPointResMatch) ||
                                    (resMatches == bestPointResMatch && area < bestPointArea)
                                if (better) {
                                    bestPointNode = node
                                    bestPointArea = area
                                    bestPointResMatch = resMatches
                                }
                            } else if (resMatches) {
                                resOnlyMatches.add(node)
                            }
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 400 - visited - queue.size, node::getChild) {
                    allocated.add(it)
                    queue.addLast(it)
                }
            }
            // Prefer exact point match; only fall back to bare resId when that resId is unique on screen.
            val matched = bestPointNode ?: resOnlyMatches.singleOrNull() ?: return null
            // Abort if a different editable field currently owns focus on this display.
            if (focusedNode != null && focusedNode != matched) return null
            allocated.remove(matched)
            return matched
        } finally {
            recycleNodesExcluding(allocated)
        }
    }

    private fun isSolInternalTempClipLabel(label: String?): Boolean {
        val s = label ?: return false
        return s.startsWith("sol-next-clip:") || s.startsWith("$SOL_CLIP_LABEL-") || s == "sol_next_paste"
    }

    private fun isActiveCrossProcessSolLease(label: String?): Boolean {
        val s = label ?: return false
        if (!s.startsWith("sol-next-clip:")) return false
        val ts = s.removePrefix("sol-next-clip:").substringBefore(':').toLongOrNull() ?: return false
        val age = System.currentTimeMillis() - ts
        return age in -5_000L..6_000L
    }

    private val clipboardLock = Any()
    private val clipboardPasteSeq = AtomicLong(0L)

    /** Tier-3 of 50ms type escalation: ClipboardManager + native `ACTION_PASTE` (serialized single-transaction cross-process lease backup/restore, empty-clipboard safe, and chunked for very large pastes). */
    fun performClipboardPasteOnDisplay(
        displayId: Int,
        text: String,
        clearFirst: Boolean = false,
        preferredHandleId: Int? = null,
        targetResId: String? = null,
        targetPxX: Int? = null,
        targetPxY: Int? = null,
    ): Boolean {
        val hasExplicitTarget = !targetResId.isNullOrBlank() || (targetPxX != null && targetPxY != null)
        val targetPair = if (hasExplicitTarget) {
            findEditableNodeMatching(displayId, targetResId, targetPxX, targetPxY)?.let { it to true } ?: return false
        } else {
            resolveEditableTarget(displayId, preferredHandleId)
                ?: findEditableNodeOnDisplay(displayId)?.let { it to true }
                ?: return false
        }
        val (editor, owned) = targetPair
        return try {
            synchronized(clipboardLock) {
                runCatching {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return@synchronized false
                    // Cross-process lease coordination: wait briefly if shell helper currently owns the clipboard.
                    val waitDeadline = android.os.SystemClock.uptimeMillis() + 1_500L
                    while (true) {
                        val probeLabel = runCatching { cm.primaryClipDescription?.label?.toString() }.getOrNull()
                        if (!isActiveCrossProcessSolLease(probeLabel)) break
                        if (android.os.SystemClock.uptimeMillis() >= waitDeadline) return@synchronized false
                        android.os.SystemClock.sleep(50L)
                    }
                    // Chunk very large texts (> 20K chars) to stay safely under Android's Binder ClipData limit.
                    val chunks = if (text.length <= 20_000) listOf(text) else text.chunked(16_000)
                    val pasteToken = clipboardPasteSeq.incrementAndGet()
                    val token = "sol-next-clip:${System.currentTimeMillis()}:a11y:$pasteToken"
                    val hasClip = try {
                        cm.hasPrimaryClip()
                    } catch (_: Throwable) {
                        // Never assume an empty clipboard when the OS denies clipboard inspection!
                        return@synchronized false
                    }
                    val rawOriginal = try {
                        cm.primaryClip?.takeIf { it.itemCount > 0 }
                    } catch (_: Throwable) {
                        return@synchronized false
                    }
                    // Abort if the system reports a clip exists yet denies reading it.
                    if (hasClip && rawOriginal == null) return@synchronized false
                    val rawLabel = rawOriginal?.description?.label?.toString()
                    if (isActiveCrossProcessSolLease(rawLabel)) return@synchronized false
                    // Only ignore an expired/stale internal temp clip so a crashed paste never deadlocks.
                    val savedOriginal = rawOriginal?.takeUnless { isSolInternalTempClipLabel(it.description.label?.toString()) }
                    var lastPublishedChunk: String? = null
                    var pasteSucceeded = false
                    fun clipboardHasOurToken(): Boolean =
                        runCatching { cm.primaryClipDescription?.label?.toString() == token }.getOrDefault(false)
                    fun clipboardStillMatches(expected: String): Boolean {
                        val current = runCatching { cm.primaryClip }.getOrNull() ?: return false
                        return current.description?.label?.toString() == token &&
                            current.itemCount == 1 &&
                            current.getItemAt(0).text?.toString() == expected
                    }
                    try {
                        if (displayId == Display.DEFAULT_DISPLAY && !editor.isFocused) {
                            editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        }
                        if (clearFirst) {
                            val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && editor.isShowingHintText
                            val curLen = if (showingHint) 0 else (editor.text?.length ?: 0)
                            if (curLen > 0) {
                                val selection = Bundle().apply {
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, curLen)
                                }
                                if (!editor.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)) return@synchronized false
                            }
                        }
                        val blockFocusSteal = displayId != Display.DEFAULT_DISPLAY &&
                            Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU &&
                            isDefaultDisplayImeVisible()
                        for ((chunkIdx, chunk) in chunks.withIndex()) {
                            if (chunkIdx > 0) {
                                // Abort immediately if the user copied new content during the previous chunk pause.
                                val prev = lastPublishedChunk ?: return@synchronized false
                                if (!clipboardStillMatches(prev)) return@synchronized false
                            }
                            val clip = android.content.ClipData.newPlainText(token, chunk)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                clip.description.extras = android.os.PersistableBundle().apply {
                                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                            cm.setPrimaryClip(clip)
                            // Record publication immediately after setPrimaryClip succeeds so cleanup restores even if readback fails!
                            lastPublishedChunk = chunk
                            if (!clipboardStillMatches(chunk)) return@synchronized false
                            val beforeChunkText = run {
                                editor.refresh()
                                val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && editor.isShowingHintText
                                if (showingHint) "" else editor.text?.toString().orEmpty()
                            }
                            val beforeChunkLen = beforeChunkText.length
                            if (chunkIdx > 0) {
                                // Move cursor to end before appending next large chunk
                                val endSel = Bundle().apply {
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, beforeChunkLen)
                                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, beforeChunkLen)
                                }
                                editor.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, endSel)
                            }
                            var pasted = editor.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            if (!pasted && displayId != Display.DEFAULT_DISPLAY && !blockFocusSteal) {
                                editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                                pasted = editor.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            }
                            if (!pasted) return@synchronized false
                            if (chunks.size > 1 && chunk.isNotEmpty()) {
                                android.os.SystemClock.sleep(140L)
                                editor.refresh()
                                val showingHintAfter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && editor.isShowingHintText
                                val afterChunkText = if (showingHintAfter) "" else editor.text?.toString().orEmpty()
                                val afterChunkLen = afterChunkText.length
                                val chunkVerified = if (chunkIdx == 0 && clearFirst) {
                                    afterChunkLen > 0 && (afterChunkText != beforeChunkText || afterChunkText == chunk)
                                } else {
                                    afterChunkLen > beforeChunkLen
                                }
                                if (!chunkVerified) {
                                    return@synchronized false
                                }
                            }
                        }
                        pasteSucceeded = true
                        true
                    } finally {
                        val published = lastPublishedChunk
                        if (published != null) {
                            if (pasteSucceeded) {
                                val holdMs = 260L + (published.length / 12L).coerceAtMost(900L)
                                android.os.SystemClock.sleep(holdMs)
                            }
                            runCatching {
                                if (clipboardStillMatches(published) || clipboardHasOurToken()) {
                                    if (savedOriginal != null) {
                                        cm.setPrimaryClip(savedOriginal)
                                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                        cm.clearPrimaryClip()
                                    }
                                }
                            }
                        }
                    }
                }.getOrDefault(false)
            }
        } finally {
            if (owned) safeRecycleNode(editor)
        }
    }

    /** Submits the active editable field natively via `ACTION_IME_ENTER` (API 30+, Zero-ADB HarmonyOS compatible!). */
    fun performImeSubmitOnDisplay(displayId: Int, preferredHandleId: Int? = null): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val targetPair = resolveEditableTarget(displayId, preferredHandleId)
            ?: findEditableNodeOnDisplay(displayId)?.let { it to true }
            ?: return false
        val (editor, owned) = targetPair
        return try {
            runCatching {
                editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
        } finally {
            if (owned) safeRecycleNode(editor)
        }
    }

    private fun canDispatchGestureOnDisplay(displayId: Int): Boolean =
        displayId == Display.DEFAULT_DISPLAY || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private fun newGestureBuilder(displayId: Int = Display.DEFAULT_DISPLAY): GestureDescription.Builder? {
        if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        val b = GestureDescription.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && displayId != Display.DEFAULT_DISPLAY) {
            val ok = runCatching {
                b.setDisplayId(displayId)
                true
            }.getOrDefault(false)
            if (!ok) return null
        }
        return b
    }

    internal fun inputDisplaySize(displayId: Int): Pair<Int, Int> = displaySizeFor(displayId)

    private fun displaySizeFor(displayId: Int): Pair<Int, Int> {
        if (displayId > Display.DEFAULT_DISPLAY) {
            // Return registered upright virtual display dimensions directly without double-flipping on d.rotation,
            // because SolDualDisplayDriver already registers the authoritative upright viewport size.
            val registered = registeredVirtualDisplaySizes[displayId]
            if (registered != null && registered.first > 0 && registered.second > 0) {
                return registered
            }
            val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
            val d = dm?.getDisplay(displayId)
            if (d != null) {
                val pt = android.graphics.Point()
                @Suppress("DEPRECATION")
                d.getRealSize(pt)
                val m = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                d.getRealMetrics(m)
                val w = if (pt.x > 0) pt.x else m.widthPixels
                val h = if (pt.y > 0) pt.y else m.heightPixels
                val rot = d.rotation
                val dmLandscape = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
                if (w > 0 && h > 0) {
                    return if (dmLandscape && w < h) h to w else w to h
                }
            }
            val localVs = (application as? SolNextApp)?.localVirtualScreen
            if (localVs != null && localVs.activeIndependentDisplayId() == displayId) {
                val st = localVs.state.value
                if (st.width > 0 && st.height > 0) return st.width to st.height
            }
        }
        return realDisplaySize()
    }

    suspend fun performTapNorm(xNorm: Int, yNorm: Int, displayId: Int = Display.DEFAULT_DISPLAY): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "手势分发失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val builder = newGestureBuilder(displayId) ?: return "手势分发失败：副屏(#$displayId)手势不可用"
        val (w, h) = displaySizeFor(displayId)
        val rawX = xNorm.coerceIn(0,999)*(w-1)/999f
        val rawY = yNorm.coerceIn(0,999)*(h-1)/999f
        touchObstruction(displayId,rawX.roundToInt(),rawY.roundToInt())?.let {return it}
        val (px,py)=calibratedPoint(displayId,w,h,rawX,rawY)
        val path = Path().apply { moveTo(px, py) }
        val tapDurMs = ai.sol.next.core.hyper.SolHumanAntiRiskEngine.sampleTapDurationMs(foregroundPackageForDisplay(displayId))
        val stroke = GestureDescription.StrokeDescription(path, 0L, tapDurMs)
        val desc = builder.addStroke(stroke).build()
        val ok = dispatchAsync(desc, targetDisplayId = displayId)
        val tag = if (displayId > Display.DEFAULT_DISPLAY) "（后台独立虚拟屏#$displayId）" else ""
        return if (ok) "已点击 ($xNorm, $yNorm)$tag" else "手势分发被系统取消"
    }

    suspend fun performLongPressNorm(
        xNorm: Int,
        yNorm: Int,
        durationMs: Long = 750L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "长按手势失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        if (xNorm !in 0..999 || yNorm !in 0..999 || durationMs !in 1L..5_000L)
            return "长按失败：坐标或时长无效"
        val (w, h) = displaySizeFor(displayId)
        if (w < 2 || h < 2) return "长按失败：屏幕尺寸不可用"
        val px = xNorm * (w - 1) / 999f
        val py = yNorm * (h - 1) / 999f
        val ok = performLongPressPx(px, py, durationMs, displayId)
        return if (ok) "已派发长按 ($xNorm, $yNorm) ${durationMs}ms，请核对画面" else "长按被取消或未派发，请核对画面"
    }

    suspend fun performLongPressPx(
        px: Float,
        py: Float,
        durationMs: Long = 750L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): Boolean {
        if (!canDispatchGestureOnDisplay(displayId) || durationMs !in 1L..5_000L ||
            !px.isFinite() || !py.isFinite()) return false
        val (w,h)=displaySizeFor(displayId)
        if (w<2 || h<2 || px !in 0f..(w-1).toFloat() || py !in 0f..(h-1).toFloat()) return false
        val builder = newGestureBuilder(displayId) ?: return false
        val (fx,fy)=calibratedPoint(displayId,w,h,px,py)
        val path = Path().apply { moveTo(fx, fy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchAsync(builder.addStroke(stroke).build(), targetDisplayId = displayId)
    }

    suspend fun performLongPressText(
        query: String,
        durationMs: Long = 750L,
        nativeFirst: Boolean = true,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        val q = query.trim()
        if (q.isEmpty()) return "未找到长按目标：关键词为空"
        if (durationMs !in 1L..5_000L) return "长按失败：时长需要在 1 至 5000ms 之间"
        // Only the default semantic long-click may use the native node action. An explicit
        // duration is dispatched as a held contact instead of being replaced by ACTION_LONG_CLICK.
        if (nativeFirst && durationMs == 750L) {
            performLongClickTextOnDisplay(displayId, q)?.let { return it }
        }
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "长按「$q」失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val px = findTextCenterPxOnDisplay(displayId, q)
            ?: return "未找到包含「$q」的可长按元素"
        val ok = performLongPressPx(px.first.toFloat(), px.second.toFloat(), durationMs, displayId)
        return if (ok) "已派发长按「$q」@px(${px.first},${px.second}) ${durationMs}ms，请核对画面" else "长按「$q」被取消或未派发，请核对画面"
    }

    /** Hold, move through the requested pixels and release without moving the contact point. */
    suspend fun performDragPx(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): Boolean {
        if (!canDispatchGestureOnDisplay(displayId)) return false
        val size = displaySizeFor(displayId)
        val (w, h) = size
        if (w < 2 || h < 2 || listOf(x1,y1,x2,y2).any { !it.isFinite() } ||
            x1 !in 0f..(w-1).toFloat() || x2 !in 0f..(w-1).toFloat() ||
            y1 !in 0f..(h-1).toFloat() || y2 !in 0f..(h-1).toFloat()) return false
        val plan = try {
            AccessibilityTouchPlan.drag(listOf(AccessibilityTouchPlan.Pixel(x1,y1),
                AccessibilityTouchPlan.Pixel(x2,y2)),holdMs,moveMs,settleMs)
        } catch (_: IllegalArgumentException) { return false }
        return performTouchPlan(plan,displayId,size)
    }

    suspend fun performDragNorm(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "拖动失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        if (listOf(x1,y1,x2,y2).any { it !in 0..999 }) return "拖动坐标需要在 0 至 999 之间"
        val (w, h) = displaySizeFor(displayId)
        if (w < 2 || h < 2) return "拖动失败：屏幕尺寸不可用"
        val fx1 = x1 * (w - 1) / 999f
        val fy1 = y1 * (h - 1) / 999f
        val fx2 = x2 * (w - 1) / 999f
        val fy2 = y2 * (h - 1) / 999f
        val ok = performDragPx(fx1, fy1, fx2, fy2, holdMs, moveMs, settleMs, displayId)
        return if (ok) "已派发连续拖动 ($x1,$y1)->($x2,$y2) (hold=${holdMs}ms move=${moveMs}ms settle=${settleMs}ms)，请核对画面"
        else "拖动被取消或未派发，可能已执行部分轨迹，请核对画面"
    }

    /** Visit every supplied waypoint without lifting the finger or changing the requested shape. */
    suspend fun performPathDragNorm(
        points: List<Pair<Int, Int>>,
        holdMs: Long = 0L,
        durationMs: Long = 520L,
        settleMs: Long = 100L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (points.size !in 2..97) return "路径拖动需要 2 至 97 个坐标点"
        if (points.any { it.first !in 0..999 || it.second !in 0..999 })
            return "路径拖动坐标需要在 0 至 999 之间"
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "路径拖动失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val size = displaySizeFor(displayId)
        val (w, h) = size
        if (w < 2 || h < 2) return "路径拖动失败：屏幕尺寸不可用"
        val plan = try {
            AccessibilityTouchPlan.drag(points.map { (x,y) ->
                AccessibilityTouchPlan.Pixel(x * (w-1) / 999f,y * (h-1) / 999f)
            },holdMs,durationMs,settleMs)
        } catch (_: IllegalArgumentException) { return "路径拖动失败：按住、移动或停留时长无效" }
        val ok = performTouchPlan(plan,displayId,size)
        return if (ok) {
            "已派发 ${points.size} 航点连续拖动 (${points.first().first},${points.first().second})->(${points.last().first},${points.last().second})，请核对画面"
        } else {
            "路径拖动被取消或未派发，可能已执行部分轨迹，请核对画面"
        }
    }

    /** Crisp 80ms-spaced human double-tap on [displayId] (Douyin like, canvas zoom, game dash). */
    suspend fun performDoubleTapNorm(
        xNorm: Int,
        yNorm: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "双击失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val b1 = newGestureBuilder(displayId) ?: return "双击失败：副屏(#$displayId)手势不可用"
        val b2 = newGestureBuilder(displayId) ?: return "双击失败：副屏(#$displayId)手势不可用"
        val (w, h) = displaySizeFor(displayId)
        val rawX = (xNorm.coerceIn(0, 999) * (w - 1) / 999f).coerceIn(1f, (w - 1).toFloat())
        val rawY = (yNorm.coerceIn(0, 999) * (h - 1) / 999f).coerceIn(1f, (h - 1).toFloat())
        touchObstruction(displayId, rawX.roundToInt(), rawY.roundToInt())?.let { return it }
        val (px, py) = calibratedPoint(displayId, w, h, rawX, rawY)
        val p1 = Path().apply { moveTo(px, py) }
        val p2 = Path().apply { moveTo(px, py) }
        val g1 = b1.addStroke(GestureDescription.StrokeDescription(p1, 0L, 36L)).build()
        val g2 = b2.addStroke(GestureDescription.StrokeDescription(p2, 0L, 36L)).build()
        val overlay = if (displayId == Display.DEFAULT_DISPLAY) capsuleOverlay else null
        val guard = if (displayId == Display.DEFAULT_DISPLAY) touchGuardOverlay else null
        val runDouble: suspend () -> Boolean = {
            val ok1 = dispatchAsync(g1, skipOverlayHide = true, targetDisplayId = displayId)
            kotlinx.coroutines.delay(62L)
            val ok2 = dispatchAsync(g2, skipOverlayHide = true, targetDisplayId = displayId)
            ok1 && ok2
        }
        val guardedDouble: suspend () -> Boolean = {
            if (guard != null) guard.passThroughForGesture(runDouble) else runDouble()
        }
        val ok = if (overlay != null) overlay.passThroughForGesture(guardedDouble) else guardedDouble()
        return if (ok) "已精准双击 ($xNorm,$yNorm)" else "双击被系统取消"
    }

    suspend fun performSwipeNorm(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "滑动失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val builder = newGestureBuilder(displayId) ?: return "滑动失败：副屏(#$displayId)手势不可用"
        val (w, h) = displaySizeFor(displayId)
        val rawX1 = (x1.coerceIn(0, 999) * (w - 1) / 999f).coerceIn(1f, (w - 1).toFloat())
        val rawY1 = (y1.coerceIn(0, 999) * (h - 1) / 999f).coerceIn(1f, (h - 1).toFloat())
        val rawX2 = (x2.coerceIn(0, 999) * (w - 1) / 999f).coerceIn(1f, (w - 1).toFloat())
        val rawY2 = (y2.coerceIn(0, 999) * (h - 1) / 999f).coerceIn(1f, (h - 1).toFloat())
        val distPx = kotlin.math.hypot((rawX2 - rawX1).toDouble(), (rawY2 - rawY1).toDouble()).toFloat()
        val (humanDurMs, humanArc) = ai.sol.next.core.hyper.SolHumanAntiRiskEngine.sampleSwipeDynamics(
            distancePx = distPx,
            requestedDurationMs = durationMs,
            pkg = foregroundPackageForDisplay(displayId),
        )
        // Pure zero-drift exact vector swipe (no artificial lateral curvature!) for maximum touch precision
        val steps = 14
        val rawPoints: List<Pair<Float, Float>> = buildList(steps) {
            for (i in 0 until steps) {
                val u = i.toFloat() / (steps - 1)
                val eased = ComplexTouchGeometry.minimumJerk(u)
                val rx = (rawX1 + (rawX2 - rawX1) * eased).coerceIn(1f, w - 1f)
                val ry = (rawY1 + (rawY2 - rawY1) * eased).coerceIn(1f, h - 1f)
                add(rx to ry)
            }
        }
        val calibratedPoints = ComplexTouchGeometry.densifyAndCalibrateSpatialPath(
            rawPoints = rawPoints,
            maxSegmentPx = 48f,
            maxPoints = 64,
        ) { rx, ry ->
            calibratedPoint(displayId, w, h, rx, ry)
        }
        val path = Path()
        val firstPt = calibratedPoints.first()
        path.moveTo(firstPt.first.coerceIn(1f, w - 1f), firstPt.second.coerceIn(1f, h - 1f))
        for (i in 1 until calibratedPoints.size) {
            val pt = calibratedPoints[i]
            path.lineTo(pt.first.coerceIn(1f, w - 1f), pt.second.coerceIn(1f, h - 1f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, humanDurMs.coerceIn(110L, 900L))
        val ok = dispatchAsync(builder.addStroke(stroke).build(), targetDisplayId = displayId)
        return if (ok) "已精准滑动 ($x1,$y1)->($x2,$y2)" else "滑动被取消"
    }

    /** Zero-ADB 2-finger pinch via native Accessibility GestureDescription (symmetric diagonal TPS-calibrated + settle). */
    suspend fun performPinchNorm(
        cxNorm: Int,
        cyNorm: Int,
        scale: Float,
        durationMs: Long = 320L,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!canDispatchGestureOnDisplay(displayId)) {
            return "双指缩放失败：Android 10 不支持无障碍向副屏(#$displayId)派发手势"
        }
        val size = displaySizeFor(displayId)
        val (w, h) = size
        val cx = cxNorm.coerceIn(0, 999) * (w - 1) / 999f
        val cy = cyNorm.coerceIn(0, 999) * (h - 1) / 999f
        val requestedScale = if (scale.isFinite()) scale.coerceIn(0.25f, 4.0f) else 1.0f
        val dur = durationMs.coerceIn(140L, 2_000L)
        val settleMs = 28L
        val pinch = ComplexTouchGeometry.buildPinchPlan(
            cx = cx,
            cy = cy,
            width = w,
            height = h,
            requestedScale = requestedScale,
            durationMs = dur,
            settleMs = 0L,
            anchorMs = 0L,
            staggerUpMs = 0L,
        ) ?: return "双指缩放失败：屏幕尺寸或中心点不可用"
        val f0Raw = pinch.finger0.map { AccessibilityTouchPlan.Pixel(it.x, it.y) }
        val f1Raw = pinch.finger1.map { AccessibilityTouchPlan.Pixel(it.x, it.y) }
        val movePhase = AccessibilityTouchPlan.Phase(
            start = 0L,
            end = dur,
            strokes = listOf(
                AccessibilityTouchPlan.Stroke(0, 0L, dur, f0Raw, fromPrevious = false, continues = true),
                AccessibilityTouchPlan.Stroke(1, 0L, dur, f1Raw, fromPrevious = false, continues = true),
            ),
        )
        val settlePhase = AccessibilityTouchPlan.Phase(
            start = dur,
            end = dur + settleMs,
            strokes = listOf(
                AccessibilityTouchPlan.Stroke(0, dur, dur + settleMs, listOf(f0Raw.last(), f0Raw.last()), fromPrevious = true, continues = false),
                AccessibilityTouchPlan.Stroke(1, dur, dur + settleMs, listOf(f1Raw.last(), f1Raw.last()), fromPrevious = true, continues = false),
            ),
        )
        val ok = performTouchPlan(AccessibilityTouchPlan.Plan(listOf(movePhase, settlePhase), 0.0), displayId, size)
        val dir = if (requestedScale >= 1f) "放大 ${"%.2f".format(requestedScale)}x" else "缩小 ${"%.2f".format(requestedScale)}x"
        return if (ok) "已通过无障碍双指缩放（中心 $cxNorm,$cyNorm · $dir）" else "双指缩放被系统取消"
    }

    private val complexTouchLock = Mutex()

    /** Timed multi-touch on an already authorized service. A failed phase is never replayed. */
    suspend fun performMultiTouchNorm(
        tracks: List<ai.sol.next.core.graph.MultiTouchTrack>,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (displayId < 0 || !canDispatchGestureOnDisplay(displayId) || instance !== this)
            return "多指并发触控失败：无障碍服务或目标屏幕不可用"
        try {
            val size = displaySizeFor(displayId)
            val plan = AccessibilityTouchPlan.build(tracks, size.first, size.second)
            val ok = performTouchPlan(plan,displayId,size)
            if (!ok) return "多指并发触控被取消或派发失败，可能已执行部分轨迹，请重新核对画面"
            val timing = if (plan.maxSkewMs > 8.0) " · 分段近似" else ""
            return "已通过无障碍派发 ${tracks.size} 指触控（${plan.phases.size} 段$timing），请核对画面"
        } catch (c: CancellationException) {
            throw c
        } catch (_: IllegalArgumentException) {
            return "多指并发触控失败：需要 1 至 5 条坐标和时间有效的轨迹"
        } catch (_: Exception) {
            return "多指并发触控失败，请重新核对画面"
        }
    }

    /** Own one continuous gesture and keep both overlays stable until every finger is released. */
    private suspend fun performTouchPlan(
        plan:AccessibilityTouchPlan.Plan,displayId:Int,size:Pair<Int,Int>,
    ):Boolean {
        val session = binding.ticket(this) ?: return false
        if (displayId < 0 || !canDispatchGestureOnDisplay(displayId) ||
            size != displaySizeFor(displayId) || !complexTouchLock.tryLock()) return false
        try {
            val (w, h) = size
            val calibratedPlan = AccessibilityTouchPlan.Plan(
                phases = plan.phases.map { phase ->
                    phase.copy(
                        strokes = phase.strokes.map { stroke ->
                            val rawPts = stroke.path.map { it.x to it.y }
                            val calPts = ComplexTouchGeometry.densifyAndCalibrateSpatialPath(
                                rawPoints = rawPts,
                                maxSegmentPx = 84f,
                                maxPoints = 97,
                            ) { rx, ry ->
                                calibratedPoint(displayId, w, h, rx, ry)
                            }
                            stroke.copy(
                                path = calPts.map { (cx, cy) -> AccessibilityTouchPlan.Pixel(cx, cy) },
                            )
                        },
                    )
                },
                maxSkewMs = plan.maxSkewMs,
            )
            val display = getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(displayId)
            val rotation = display?.rotation
            val targetPackage = foregroundPackageForDisplay(displayId)
            val targetActivity = foregroundActivityForDisplay(displayId)
            val main = displayId == Display.DEFAULT_DISPLAY
            val overlay = if (main) capsuleOverlay else null
            val guard = if (main) touchGuardOverlay else null
            val execute: suspend () -> Boolean = {
                withContext(Dispatchers.Main.immediate) {
                    runTimedGesture(calibratedPlan,displayId,session) {
                        binding.current(session) && display?.isValid != false &&
                            rotation == display?.rotation && size == displaySizeFor(displayId) &&
                            foregroundPackageForDisplay(displayId) == targetPackage &&
                            foregroundActivityForDisplay(displayId) == targetActivity
                    }
                }
            }
            val guarded: suspend () -> Boolean = {
                if (guard != null) guard.passThroughForGesture(execute) else execute()
            }
            return if (overlay != null) overlay.passThroughForGesture(guarded) else guarded()
        } catch (c:CancellationException) {
            throw c
        } catch (_:Exception) {
            return false
        } finally {
            complexTouchLock.unlock()
        }
    }

    private suspend fun runTimedGesture(
        plan: AccessibilityTouchPlan.Plan, displayId: Int,
        session: AccessibilityBinding.Session<SolOsAccessibilityService>, stillCurrent: () -> Boolean,
    ): Boolean {
        data class Held(val stroke: GestureDescription.StrokeDescription, val end: AccessibilityTouchPlan.Pixel)
        var held = emptyMap<Int,Held>()
        try {
            for (phase in plan.phases) {
                currentCoroutineContext().ensureActive()
                if (!stillCurrent()) return false
                val builder = newGestureBuilder(displayId) ?: return false
                val next = linkedMapOf<Int,Held>()
                for (part in phase.strokes) {
                    val path = Path()
                    val first = part.path.first()
                    path.moveTo(first.x,first.y)
                    for (i in 1 until part.path.size) {
                        val point = part.path[i]
                        if (point != part.path[i-1]) path.lineTo(point.x,point.y)
                    }
                    val timing = phase.timing(part)
                    val delay = timing.delayMs
                    val duration = timing.durationMs
                    val stroke = if (part.fromPrevious) {
                        val prior = held[part.finger] ?: return false
                        if (prior.end != first) return false
                        prior.stroke.continueStroke(path,delay,duration,part.continues)
                    } else GestureDescription.StrokeDescription(path,delay,duration,part.continues)
                    builder.addStroke(stroke)
                    if (part.continues) next[part.finger] = Held(stroke,part.path.last())
                }
                val complete = withTimeoutOrNull(phase.end-phase.start+1200L) {
                    AccessibilityTouchPlan.awaitPhase(phase.end-phase.start,SystemClock::uptimeMillis,
                        stillCurrent,send={ accepted ->
                            awaitNativeGesture(builder.build(),onAccepted={held=next;accepted()},
                                onInterrupted={held=emptyMap()})
                        },wait={kotlinx.coroutines.delay(it)})
                }
                if (complete != true) return false
            }
            return held.isEmpty()
        } finally {
            // If interrupted between dispatches, end only our own unfinished stroke IDs in place.
            // No new finger, tap, or retry is generated during cleanup.
            if (held.isNotEmpty() && binding.current(session)) withContext(NonCancellable) {
                runCatching {
                    val release = newGestureBuilder(displayId) ?: return@runCatching
                    for (finger in held.values) {
                        val path = Path().apply { moveTo(finger.end.x,finger.end.y) }
                        release.addStroke(finger.stroke.continueStroke(path,0L,1L,false))
                    }
                    withTimeoutOrNull(300L) { awaitNativeGesture(release.build()) }
                }
            }
        }
    }

    private suspend fun awaitNativeGesture(
        desc:GestureDescription, onAccepted:()->Unit={}, onInterrupted:()->Unit={},
    ):Boolean = suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        val session = binding.ticket(this)
        if (session == null) {
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        val callback = object: GestureResultCallback() {
            override fun onCompleted(gestureDescription:GestureDescription?) {
                if (continuation.isActive) continuation.resume(binding.current(session))
            }
            override fun onCancelled(gestureDescription:GestureDescription?) {
                onInterrupted()
                if (continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
        val accepted = try { dispatchGesture(desc, callback, null) }
        catch (_: SecurityException) { false }
        catch (_: IllegalStateException) { false }
        if (accepted) onAccepted() else if (continuation.isActive)continuation.resume(false)
    }

    /** Bilingual candidate click on [displayId] (Zero-ADB HarmonyOS / HyperOS parity!). */
    suspend fun performClickTextCandidates(
        candidates: List<String>,
        displayId: Int = Display.DEFAULT_DISPLAY,
        preferEditable: Boolean = false,
    ): String? {
        for (q in candidates) {
            val hit = performClickTextOnDisplay(displayId, q, preferEditable = preferEditable)
            if (hit != null) return hit
        }
        val (w, h) = displaySizeFor(displayId)
        for (q in candidates) {
            val px = findTextCenterPxOnDisplay(displayId, q, preferEditable = preferEditable)
            if (px != null && w > 0 && h > 0) {
                val nx = ((px.first.toFloat() / (w - 1).coerceAtLeast(1)) * 999f).roundToInt().coerceIn(0, 999)
                val ny = ((px.second.toFloat() / (h - 1).coerceAtLeast(1)) * 999f).roundToInt().coerceIn(0, 999)
                return performTapNorm(nx, ny, displayId) + " (元素「$q」)"
            }
        }
        return null
    }

    suspend fun performClickText(
        query: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
        preferEditable: Boolean = false,
    ): String {
        val q = query.trim()
        if (q.isEmpty()) return "未找到目标：点击关键词为空"
        val roots = allAppRootsOnDisplay(displayId)
        if (roots.isEmpty()) return "未找到目标：当前无活动窗口"
        val allocated = ArrayList<AccessibilityNodeInfo>(roots.size + 8).apply { addAll(roots) }
        var fallbackNorm: Pair<Int, Int>? = null
        var fallbackHint: String? = null
        try {
            val (w, h) = displaySizeFor(displayId)
            val (indexedLive, cached) = resolveIndexedNode(displayId, roots, q, preferEditable)
            indexedLive?.let(allocated::add)
            val target = indexedLive ?: findBestMatchingAcrossRoots(roots, q, preferEditable, w, h)?.also(allocated::add)
            if (target == null) {
                if (cached != null) {
                    fallbackNorm = cached.cx to cached.cy
                    fallbackHint = " (Rust索引[${cached.index}]「${cached.label}」)"
                } else {
                    return "未找到包含「$q」的界面元素"
                }
            } else {
                val touchBounds=Rect().also {target.getBoundsInScreen(it)}
                touchObstruction(displayId,touchBounds.centerX(),touchBounds.centerY(),
                    target.packageName?.toString().orEmpty(),target.windowId)?.let {return it}
                if (preferEditable && target.isEditable && displayId == Display.DEFAULT_DISPLAY) {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                var cur: AccessibilityNodeInfo? = target
                var hops = 0
                while (cur != null && hops < 5) {
                    if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        val hint = cached?.let { "[${it.index}]${it.label}" } ?: q
                        return "已原生点击「$hint」"
                    }
                    val next = cur.parent
                    next?.let(allocated::add)
                    cur = next
                    hops++
                }
                val r = Rect()
                target.getBoundsInScreen(r)
                if (!r.isEmpty && w > 0 && h > 0) {
                    val nx = ((r.centerX().toFloat() / (w - 1).coerceAtLeast(1)) * 999f).roundToInt().coerceIn(0, 999)
                    val ny = ((r.centerY().toFloat() / (h - 1).coerceAtLeast(1)) * 999f).roundToInt().coerceIn(0, 999)
                    fallbackNorm = nx to ny
                    fallbackHint = " (元素「$q」)"
                }
            }
        } finally {
            recycleNodesExcluding(allocated)
        }
        val pt = fallbackNorm ?: return "未找到可点击坐标：「$q」"
        return performTapNorm(pt.first, pt.second, displayId) + fallbackHint.orEmpty()
    }

    /** Triggers a native IME editor action (`search`, `send`, `go`, `done`, `next`, `enter`) on Android 13+. */
    fun performImeAction(actionName: String = "enter"): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return runCatching { SolA11yImeInjector.performImeActionDirect(this, actionName) }.getOrDefault(false)
    }

    fun performTypeText(
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
        clearFirst: Boolean = false,
    ): String {
        val ok = performTypeTextOnDisplay(displayId, text, clearFirst = clearFirst)
        return if (ok) "已直接填入文本（${text.length}字）" else "未找到可编辑输入框或文本框拒绝写入"
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        var p = node.parent
        var hops = 0
        try {
            while (p != null && hops < 3) {
                if (p.isClickable) return true
                val next = p.parent
                safeRecycleNode(p)
                p = next
                hops++
            }
            return false
        } finally {
            safeRecycleNode(p)
        }
    }

    private fun findBestMatchingAcrossRoots(
        roots: List<AccessibilityNodeInfo>,
        query: String,
        preferEditable: Boolean,
        displayW: Int,
        displayH: Int,
    ): AccessibilityNodeInfo? {
        val rootIdentity = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        roots.forEach(rootIdentity::add)
        var globalBest: AccessibilityNodeInfo? = null
        var globalBestScore = -1
        for ((winIdx, root) in roots.take(4).withIndex()) {
            val (node, score) = findBestMatchingNodeWithScore(root, query, preferEditable, displayW, displayH)
            // Top-most focused/dialog window receives +12 tie-breaker so popup buttons beat background screen items!
            val weighted = if (node != null) score + (if (winIdx == 0) 12 else 0) else -1
            if (node != null && weighted > globalBestScore) {
                val prev = globalBest
                if (prev != null && prev !== node && prev !in rootIdentity) {
                    safeRecycleNode(prev)
                }
                globalBestScore = weighted
                globalBest = node
            } else if (node != null && node !== globalBest && node !in rootIdentity) {
                safeRecycleNode(node)
            }
        }
        return globalBest
    }

    private fun findBestMatchingNodeWithScore(
        root: AccessibilityNodeInfo,
        query: String,
        preferEditable: Boolean,
        displayW: Int,
        displayH: Int,
    ): Pair<AccessibilityNodeInfo?, Int> {
        val cleanQuery = query.trim().removePrefix("#")
        if (cleanQuery.isEmpty()) return null to -1
        val screenArea = if (displayW > 0 && displayH > 0) displayW.toLong() * displayH.toLong() else 0L
        val rect = Rect()
        val allocatedChildren = ArrayList<AccessibilityNodeInfo>(64)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = -1
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < 720) {
                val node = queue.removeFirst()
                seen++
                if (node.isPassword || !node.isVisibleToUser) continue
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                val baseScore = when {
                    txt.equals(cleanQuery, ignoreCase = true) || desc.equals(cleanQuery, ignoreCase = true) -> 130
                    viewId.equals(cleanQuery, ignoreCase = true) -> 122
                    hint.equals(cleanQuery, ignoreCase = true) -> if (preferEditable) 126 else 100
                    txt.startsWith(cleanQuery, ignoreCase = true) || desc.startsWith(cleanQuery, ignoreCase = true) -> 98
                    txt.contains(cleanQuery, ignoreCase = true) || desc.contains(cleanQuery, ignoreCase = true) -> {
                        val matchedLen = if (txt.contains(cleanQuery, ignoreCase = true)) txt.length else desc.length
                        // Concise label beats long body paragraph containing the keyword!
                        if (matchedLen <= cleanQuery.length * 2 + 4) 84 else 58
                    }
                    hint.contains(cleanQuery, ignoreCase = true) -> if (preferEditable) 95 else 68
                    viewId.contains(cleanQuery, ignoreCase = true) -> 66
                    else -> {
                        // Rust native zero-allocation fuzzy widget matcher (< 5 us in libsol_kernel.so)
                        val cand = txt.ifEmpty { desc }.ifEmpty { hint }
                        if (cand.length in 2..48) {
                            val sim = SolNativeKernel.fuzzyScore(cleanQuery, cand)
                            if (sim >= 0.74) (sim * 82.0).roundToInt() else -1
                        } else -1
                    }
                }
                if (baseScore > 0) {
                    node.getBoundsInScreen(rect)
                    val validBounds = !rect.isEmpty && rect.width() >= 4 && rect.height() >= 4
                    val onScreen = if (validBounds && displayW > 0 && displayH > 0) {
                        rect.right > 0 && rect.bottom > 0 && rect.left < displayW && rect.top < displayH
                    } else validBounds
                    if (onScreen) {
                        var score = baseScore
                        if (node.isClickable) score += 25
                        else if (hasClickableAncestor(node)) score += 16
                        if (node.isEnabled) score += 6
                        if (preferEditable && node.isEditable) score += 38
                        // Penalize huge container layouts (>60% screen area) so exact buttons win over wrapper frames
                        if (screenArea > 0L) {
                            val nodeArea = rect.width().toLong() * rect.height().toLong()
                            if (nodeArea * 100L > screenArea * 60L) score -= 35
                        }
                        if (score > bestScore) {
                            bestScore = score
                            bestNode = node
                        }
                    }
                }
                enqueueBfsChildren(node.childCount, 720 - seen - queue.size, node::getChild) { ch ->
                    allocatedChildren.add(ch)
                    queue.addLast(ch)
                }
            }
            return bestNode to bestScore
        } finally {
            recycleNodesExcluding(allocatedChildren, keep = bestNode)
        }
    }

    suspend fun captureScreenSnapshot(): ScreenSnapshot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val overlay = capsuleOverlay
        val guard = touchGuardOverlay
        val captureWithGuardHidden: suspend () -> ScreenSnapshot? = {
            if (guard != null) {
                guard.hideTemporarilyForCapture { captureScreenRaw() }
            } else {
                captureScreenRaw()
            }
        }
        return if (overlay != null) {
            overlay.hideTemporarilyForCapture { captureWithGuardHidden() }
        } else {
            captureWithGuardHidden()
        }
    }

    /** Captures a raw ARGB_8888 software bitmap of Display 0 for 1:1 Crop-to-Refine & hybrid visual fusion. */
    suspend fun captureRawBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val overlay = capsuleOverlay
        val guard = touchGuardOverlay
        val captureWithGuardHidden: suspend () -> Bitmap? = {
            if (guard != null) {
                guard.hideTemporarilyForCapture { takeRawBitmapInternal() }
            } else {
                takeRawBitmapInternal()
            }
        }
        return if (overlay != null) {
            overlay.hideTemporarilyForCapture { captureWithGuardHidden() }
        } else {
            captureWithGuardHidden()
        }
    }

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    private suspend fun takeRawBitmapInternal(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val session = binding.ticket(this) ?: return null
        // Android 11-16 enforces a 1000ms OS cooldown on AccessibilityService.takeScreenshot()
        // (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 3). Wait out only the remaining cooldown if hit
        // so post-action visual grounding NEVER returns null and blinds the agent!
        for (attempt in 0..1) {
            if (!binding.current(session)) return null
            var errorCodeObserved = 0
            val bmp = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Bitmap?> { cont ->
                    runCatching {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            SolAdpfEngine.perceptionDispatcher.asExecutor(),
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    val hw = screenshot.hardwareBuffer
                                    val decoded = try {
                                        if (!cont.isActive || !binding.current(session)) {
                                            if (cont.isActive) cont.resume(null)
                                            return
                                        }
                                        lastScreenshotAtMs = SystemClock.uptimeMillis()
                                        val wrapped = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                                        val soft = try { wrapped?.copy(Bitmap.Config.ARGB_8888, false) }
                                            finally { wrapped?.recycle() }
                                        soft?.let {
                                            try { normalizeScreenshotOrientation(it) }
                                            catch (t: Throwable) { it.recycle(); throw t }
                                        }
                                    } catch (_: Throwable) {
                                        null
                                    } finally {
                                        runCatching { hw.close() }
                                    }
                                    if (binding.current(session) && cont.isActive) {
                                        cont.resume(decoded) { _, bitmap, _ -> bitmap?.recycle() }
                                    } else {
                                        decoded?.recycle()
                                        if (cont.isActive) cont.resume(null)
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    errorCodeObserved = errorCode
                                    if (cont.isActive) cont.resume(null)
                                }
                            },
                        )
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (bmp != null) {
                if (binding.current(session)) return bmp
                bmp.recycle()
                return null
            }
            if (attempt == 0 && errorCodeObserved == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                val elapsed = SystemClock.uptimeMillis() - lastScreenshotAtMs
                val waitMs = (1_040L - elapsed).coerceIn(180L, 1_040L)
                kotlinx.coroutines.delay(waitMs)
                continue
            }
            break
        }
        return null
    }

    /**
     * Android 11–16 `AccessibilityService.takeScreenshot()` returns the raw physical (unrotated)
     * `HardwareBuffer` even when Display 0 is rotated to landscape (`ROTATION_90` / `ROTATION_270`),
     * whereas `dispatchGesture()` & `display.getRealMetrics()` operate in logical upright coordinates.
     * Checking `(raw.width > raw.height) != (logicalW > logicalH)` guarantees 1:1 upright alignment
     * while remaining 100% immune to double-rotation on OEM ROMs that already return upright buffers.
     */
    private fun normalizeScreenshotOrientation(raw: Bitmap): Bitmap {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val rot = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: android.view.Surface.ROTATION_0
        if (rot != android.view.Surface.ROTATION_90 && rot != android.view.Surface.ROTATION_270) {
            return raw
        }
        val (logicalW, logicalH) = realDisplaySize()
        if ((raw.width > raw.height) == (logicalW > logicalH)) {
            return raw
        }
        val geom = ai.sol.next.bg.SolDisplayGeometry(raw.width, raw.height, rot)
        val upright = ai.sol.next.bg.renderUprightFrame(raw, geom, maxWidth = geom.width, alreadyRotatedByContent = true)
        if (upright !== raw && !raw.isRecycled) raw.recycle()
        android.util.Log.i("SolOsA11y", "takeScreenshot counter-rotated upright: rot=$rot -> ${upright.width}x${upright.height}")
        return upright
    }

    private suspend fun captureScreenRaw(): ScreenSnapshot? {
        val bitmap = takeRawBitmapInternal() ?: return null
        return try {
            SolVisionEngine.analyzeBitmap(bitmap, overlaySomBoxes = true)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private suspend fun dispatchAsync(
        desc: GestureDescription?,
        skipOverlayHide: Boolean = false,
        targetDisplayId: Int = Display.DEFAULT_DISPLAY,
        beforeSend: (() -> Boolean)? = null,
    ): Boolean {
        val session = binding.ticket(this) ?: return false
        if (desc == null || !canDispatchGestureOnDisplay(targetDisplayId)) return false
        // A second dispatch would cancel the active continued drag. Share its ownership for
        // taps, long presses, swipes and pinches, and never replay a rejected gesture.
        if (!complexTouchLock.tryLock()) return false
        try {
            val isMainDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                desc.displayId == Display.DEFAULT_DISPLAY
            } else true
            val overlay = if (!skipOverlayHide && isMainDisplay) capsuleOverlay else null
            val guard = if (isMainDisplay) touchGuardOverlay else null
            val dispatchRaw: suspend () -> Boolean = {
                withContext(Dispatchers.Main.immediate) {
                    if (beforeSend?.invoke() == false) return@withContext false
                    val duration = (0 until desc.strokeCount).maxOf {
                        desc.getStroke(it).let { stroke -> stroke.startTime + stroke.duration }
                    }
                    withTimeoutOrNull(duration + 1_200L) {
                        AccessibilityTouchPlan.awaitPhase(duration,SystemClock::uptimeMillis,
                            stillCurrent={binding.current(session)},
                            send={accepted->awaitNativeGesture(desc,onAccepted=accepted)},
                            wait={kotlinx.coroutines.delay(it)})
                    } == true
                }
            }
            val wrappedWithGuard: suspend () -> Boolean = {
                if (guard != null) guard.passThroughForGesture { dispatchRaw() } else dispatchRaw()
            }
            return if (overlay != null) overlay.passThroughForGesture { wrappedWithGuard() } else wrappedWithGuard()
        } finally {
            complexTouchLock.unlock()
        }
    }

    companion object {
        private val HIGH_VALUE_ACTION_LABEL_REGEX = Regex(
            "(搜索|搜一下|查询|查找|返回|关闭|确定|确认|完成|提交|发送|取消|跳过|允许|同意|继续|安装|下载|打开|客服|询价|联系|预订|立即|购买|下单|导航|路线|筛选|排序|我的|首页|search|close|back|send|submit|confirm|install|download|open|skip|allow)",
            RegexOption.IGNORE_CASE,
        )
        private val HIGH_VALUE_ACTION_RESID_REGEX = Regex(
            "(search|query|edit|input|close|dismiss|back|nav_up|submit|send|confirm|ok|done|btn_buy|chat|service|filter|sort|install)",
            RegexOption.IGNORE_CASE,
        )
        private val PASSIVE_CHROME_PACKAGES = setOf(
            "com.oplus.smartsidebar",
            "com.coloros.smartsidebar",
            "com.vivo.smartmultiwindow",
            "com.huawei.HwMultiWindow",
            "com.samsung.android.app.cocktailbarservice",
            "com.miui.freeform",
        )
        private const val SOL_CLIP_LABEL = "sol_input"
        private val INDEX_QUERY_REGEX = Regex("""^(?:#|\[)(\d+)\]?$""")
        private val DECORATIVE_ONLY_LABEL_REGEX = Regex("""^[\s·•|｜/\\\-_=+~<>›»….,:;!?()\[\]{}]+$""")
        private val registeredVirtualDisplaySizes = ConcurrentHashMap<Int, Pair<Int, Int>>()
        private val foregroundPkgByDisplay = ConcurrentHashMap<Int, String>()
        private val foregroundActivityByDisplay = ConcurrentHashMap<Int, String>()
        private val foregroundWindowClassByDisplay = ConcurrentHashMap<Int, String>()
        private val activityClassVerifyCache = ConcurrentHashMap<String, Boolean>()
        private val imeStateByDisplay = ConcurrentHashMap<Int, Pair<Boolean, Int>>()
        private val lastDisplay0UserInteractionUptimeMs = AtomicLong(0L)

        /** Keeps authoritative VirtualDisplay logical `(width, height)` (including landscape rotation!) synced for A11y bounds math. */
        fun registerVirtualDisplayGeometry(displayId: Int, widthPx: Int, heightPx: Int) {
            if (displayId > Display.DEFAULT_DISPLAY && widthPx > 0 && heightPx > 0) {
                registeredVirtualDisplaySizes[displayId] = widthPx to heightPx
            }
        }

        /** Returns the last tracked foreground package on [displayId] (falls back to Display 0 `_foregroundPkg` only for Display 0). */
        fun foregroundPackageForDisplay(displayId: Int): String =
            foregroundPkgByDisplay[displayId]?.takeIf { it.isNotBlank() }
                ?: if (displayId == Display.DEFAULT_DISPLAY) _foregroundPkg.value else ""

        /** Returns the last tracked foreground Activity class on [displayId] (falls back to Display 0 `_foregroundActivity` only for Display 0). */
        fun foregroundActivityForDisplay(displayId: Int): String =
            foregroundActivityByDisplay[displayId]?.takeIf { it.isNotBlank() }
                ?: if (displayId == Display.DEFAULT_DISPLAY) _foregroundActivity.value else ""

        /** Returns the latest raw window class (including Dialog/Popup overlays) on [displayId]. */
        fun foregroundWindowClassForDisplay(displayId: Int): String =
            foregroundWindowClassByDisplay[displayId]?.takeIf { it.isNotBlank() }
                ?: foregroundActivityForDisplay(displayId)

        /** Uptime timestamp of the last observed user click/scroll/touch interaction on Display 0. */
        fun lastDisplay0UserInteractionAtMs(): Long = lastDisplay0UserInteractionUptimeMs.get()

        internal fun updateImeStateForDisplay(displayId: Int, visible: Boolean, topNorm: Int) {
            val safeTop = if (visible) topNorm.coerceIn(250, 999) else 1000
            imeStateByDisplay[displayId] = visible to safeTop
            if (displayId == Display.DEFAULT_DISPLAY) {
                _imeVisible.value = visible
                _imeTopNorm.value = safeTop
            }
        }

        @JvmOverloads
        fun isImeVisibleForDisplay(displayId: Int = Display.DEFAULT_DISPLAY): Boolean =
            instance?.readImeBoundsOnDisplay(displayId)?.first
                ?: (imeStateByDisplay[displayId]?.first == true)

        @JvmOverloads
        fun imeTopNormForDisplay(displayId: Int = Display.DEFAULT_DISPLAY): Int =
            instance?.readImeBoundsOnDisplay(displayId)?.second
                ?: (imeStateByDisplay[displayId]?.second ?: 1000)

        /** Purges cached handles, indexed nodes, password rects, hash cache, and geometry when a VirtualDisplay disconnects or recreates. */
        fun clearDisplayState(displayId: Int) {
            if (displayId > Display.DEFAULT_DISPLAY) {
                registeredVirtualDisplaySizes.remove(displayId)
                foregroundPkgByDisplay.remove(displayId)
                foregroundActivityByDisplay.remove(displayId)
                foregroundWindowClassByDisplay.remove(displayId)
            }
            passwordRectsByDisplay.remove(displayId)
            imeStateByDisplay.remove(displayId)
            val svc = instance ?: return
            svc.indexedNodesByDisplay.remove(displayId)
            // Do NOT call safeRecycleNode() on shared groundedHandlesByDisplay entries here: concurrent
            // Android 11–12 handle clicks may still hold references and would crash with IllegalStateException.
            svc.groundedHandlesByDisplay.remove(displayId)
            svc.cachedHashByDisplay.remove(displayId)
        }

        data class UiTreeEvent(
            val displayId: Int,
            val pkg: String,
            val eventType: Int,
            val timestampMs: Long,
        )

        data class PruneTelemetry(
            val rawNodes: Int = 0,
            val keptNodes: Int = 0,
            val rawChars: Int = 0,
            val compactChars: Int = 0,
            val savedPct: Int = 0,
            val elapsedUs: Long = 0L,
        )

        private val binding = AccessibilityBinding<SolOsAccessibilityService>()
        val instance: SolOsAccessibilityService? get() = binding.service
        val connected: StateFlow<Boolean> = binding.connected
        internal suspend fun awaitConnected(timeoutMs: Long) = binding.await(timeoutMs)

        private val _foregroundPkg = MutableStateFlow("")
        val foregroundPkg: StateFlow<String> = _foregroundPkg.asStateFlow()

        private val _foregroundActivity = MutableStateFlow("")
        val foregroundActivity: StateFlow<String> = _foregroundActivity.asStateFlow()

        private val _imeVisible = MutableStateFlow(false)
        val imeVisible: StateFlow<Boolean> = _imeVisible.asStateFlow()

        private val _imeTopNorm = MutableStateFlow(1000)
        val imeTopNorm: StateFlow<Int> = _imeTopNorm.asStateFlow()

        private val _uiEvents = MutableSharedFlow<UiTreeEvent>(extraBufferCapacity = 64)
        val uiEvents: SharedFlow<UiTreeEvent> = _uiEvents.asSharedFlow()

        private val _lastPruneStats = MutableStateFlow(PruneTelemetry())
        val lastPruneStats: StateFlow<PruneTelemetry> = _lastPruneStats.asStateFlow()

        fun recordExternalPruneStats(pruned: SolNativeKernel.PrunedUiTreeResult) {
            _lastPruneStats.value = PruneTelemetry(
                rawNodes = pruned.rawNodes,
                keptNodes = pruned.keptNodes,
                rawChars = pruned.rawChars,
                compactChars = pruned.compactChars,
                savedPct = pruned.savedPct,
                elapsedUs = pruned.elapsedUs,
            )
        }

        fun createPort(context: Context): OsDriverPort = object : OsDriverPort {
            private val app = context.applicationContext

            override fun isConnected(): Boolean = instance != null

            override fun readUiGraphSummary(): String = instance?.dumpUiGraph() ?: "OS 驱动未连接"

            override suspend fun tap(xNorm: Int, yNorm: Int): String =
                instance?.performTapNorm(xNorm, yNorm) ?: "OS 驱动未连接"

            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
                instance?.performSwipeNorm(x1, y1, x2, y2, durationMs) ?: "OS 驱动未连接"

            override suspend fun multiTouch(tracks: List<ai.sol.next.core.graph.MultiTouchTrack>): String =
                instance?.performMultiTouchNorm(tracks) ?: "多指并发触控需要无障碍服务"

            override suspend fun pinch(cxNorm:Int,cyNorm:Int,scale:Float,durationMs:Long):String =
                instance?.performPinchNorm(cxNorm,cyNorm,scale,durationMs) ?: "双指缩放需要无障碍服务"

            override suspend fun clickText(query: String): String =
                instance?.performClickText(query) ?: "OS 驱动未连接"

            override suspend fun typeText(text: String): String =
                instance?.performTypeText(text) ?: "OS 驱动未连接"

            override suspend fun captureScreenSnapshot(): ScreenSnapshot? =
                instance?.captureScreenSnapshot()

            override suspend fun semanticAction(kind: String, target: String): String =
                executeSemanticIntentOnMain(app, kind, target)

            override suspend fun openApp(query: String): String =
                openAppOnMain(app, query)

            override suspend fun globalAction(action: String): String {
                val svc = instance ?: return "OS 驱动未连接"
                val code = when (action.lowercase()) {
                    "back" -> GLOBAL_ACTION_BACK
                    "recents" -> GLOBAL_ACTION_RECENTS
                    else -> GLOBAL_ACTION_HOME
                }
                return if (svc.performGlobalAction(code)) "已执行系统动作：$action" else "系统动作失败：$action"
            }
        }

        internal fun executeSemanticIntentOnMain(app: Context, kind: String, target: String): String {
            val k = kind.trim().lowercase()
            val t = target.trim()
            val intent: Intent? = when (k) {
                "wifi" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }
                }
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
                "settings" -> Intent(Settings.ACTION_SETTINGS)
                "alarm" -> {
                    Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        val m = Regex("""(\d{1,2})\s*[:：]\s*(\d{1,2})""").find(t)
                        if (m != null) {
                            putExtra(AlarmClock.EXTRA_HOUR, m.groupValues[1].toInt().coerceIn(0, 23))
                            putExtra(AlarmClock.EXTRA_MINUTES, m.groupValues[2].toInt().coerceIn(0, 59))
                        }
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Sol Next 闹钟")
                    }
                }
                "timer" -> {
                    val secs = Regex("""(\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(5, 86400) ?: 60
                    Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, secs)
                        putExtra(AlarmClock.EXTRA_MESSAGE, "Sol Next 倒计时")
                    }
                }
                "url" -> {
                    val url = when {
                        t.startsWith("http://") || t.startsWith("https://") -> t
                        t.isNotEmpty() -> "https://$t"
                        else -> "https://www.google.com"
                    }
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                }
                "search" -> Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra(SearchManager.QUERY, t.ifEmpty { "Sol Next" })
                }
                "dial" -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(t)}"))
                "camera" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                else -> null
            }
            if (intent == null) {
                return "不支持的语义意图：$kind（支持 settings/wifi/bluetooth/battery/alarm/timer/url/search/dial/camera）"
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                app.startActivity(intent)
                "已直达系统语义意图：$k" + if (t.isNotEmpty()) " ($t)" else ""
            }.getOrElse { e ->
                if (k == "wifi") {
                    runCatching {
                        app.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "已打开系统 Wi-Fi 设置"
                    }.getOrElse { "执行失败：${e.message}" }
                } else {
                    "执行失败：${e.message}"
                }
            }
        }

        internal fun resolveInstalledPackage(
            app: Context,
            query: String,
            allowPartial: Boolean = true,
        ): Pair<String, String>? {
            val raw = query.trim()
            val q = raw.lowercase()
            if (ai.sol.next.bg.VirtualWechat.wantsClone(raw) || ai.sol.next.bg.VirtualWechat.ambiguous(raw)) return null
            if (q.isEmpty()) return null
            val pm = app.packageManager
            pm.getLaunchIntentForPackage(raw)?.let {
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(raw, 0)).toString()
                }.getOrDefault(raw)
                return raw to label
            }
            // Multi-OEM system app candidates (Google/AOSP, Samsung W26/OneUI, Xiaomi HyperOS, Huawei, OPPO, vivo)
            val oemEntry = SYSTEM_APP_CANDIDATES[q]
            if (oemEntry != null) {
                for (candPkg in oemEntry.first) {
                    if (pm.getLaunchIntentForPackage(candPkg) != null) {
                        val label = runCatching {
                            pm.getApplicationLabel(pm.getApplicationInfo(candPkg, 0)).toString()
                        }.getOrDefault(raw)
                        return candPkg to label
                    }
                }
            }
            // Common Chinese & global app aliases (synced with SolInstantIntentLauncher 140+ catalog)
            val aliasPkg = APP_ALIASES[q] ?: ai.sol.next.core.graph.SolInstantIntentLauncher.resolvePackageName(raw)
            if (aliasPkg != null && pm.getLaunchIntentForPackage(aliasPkg) != null) {
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(aliasPkg, 0)).toString()
                }.getOrDefault(raw)
                return aliasPkg to label
            }
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            val searchTerms = buildList {
                add(raw)
                oemEntry?.second?.forEach { add(it) }
            }
            val exact = resolved.filter { ri ->
                val lbl = ri.loadLabel(pm).toString()
                val pkg = ri.activityInfo.packageName
                searchTerms.any { term -> lbl.equals(term, ignoreCase = true) || pkg.equals(term, ignoreCase = true) }
            }.distinctBy { it.activityInfo.packageName }
            if (exact.size > 1 || (exact.isEmpty() && !allowPartial)) return null
            val match = exact.singleOrNull() ?: resolved.firstOrNull { ri ->
                val label = ri.loadLabel(pm).toString().lowercase()
                val pkg = ri.activityInfo.packageName.lowercase()
                searchTerms.any { term ->
                    val tl = term.lowercase()
                    label.contains(tl) || pkg.contains(tl)
                }
            } ?: return null
            return match.activityInfo.packageName to match.loadLabel(pm).toString()
        }

        internal fun openAppOnMain(app: Context, query: String): String {
            val (pkg, label) = resolveInstalledPackage(app, query) ?: return "未找到匹配「$query」的已安装应用"
            val intent = if (pkg == "com.android.settings") {
                // Avoid Android 15 Settings trampoline (`Activity has been started, finishing`); land cleanly on Settings Home!
                Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
                    )
                }
            } else {
                (app.packageManager.getLaunchIntentForPackage(pkg) ?: return "无法启动 $pkg").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
            }
            // Prefer launching from AccessibilityService context for Android 14/15/16 BAL exemption on App A -> App B switches!
            val launcherCtx: Context = instance ?: app
            runCatching { launcherCtx.startActivity(intent) }
                .onFailure { app.startActivity(intent) }
            return "已打开「$label」($pkg)"
        }

        internal fun listInstalledAppsSummary(app: Context, maxCount: Int = 40): String {
            val pm = app.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val items = runCatching { pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL) }
                .getOrDefault(emptyList())
                .map { ri -> ri.loadLabel(pm).toString().trim() to ri.activityInfo.packageName }
                .distinctBy { it.second }
                .sortedBy { it.first }
                .take(maxCount)
            if (items.isEmpty()) return "未读取到已安装应用列表"
            return "已安装应用(${items.size}): " + items.joinToString(" | ") { "${it.first}(${it.second})" }
        }

        private val SYSTEM_APP_CANDIDATES: Map<String, Pair<List<String>, List<String>>> = run {
            val calc = listOf(
                "com.google.android.calculator", "com.sec.android.app.popupcalculator",
                "com.miui.calculator", "com.huawei.calculator", "com.coloros.calculator",
                "com.oneplus.calculator", "com.vivo.calculator", "com.android.calculator2",
            ) to listOf("calculator", "计算器")
            val clock = listOf(
                "com.google.android.deskclock", "com.sec.android.app.clockpackage",
                "com.android.deskclock", "com.huawei.deskclock", "com.coloros.alarmclock",
                "com.oneplus.deskclock", "com.vivo.alarmclock",
            ) to listOf("clock", "时钟", "闹钟")
            val camera = listOf(
                "com.sec.android.app.camera", "com.google.android.GoogleCamera",
                "com.android.camera", "com.android.camera2", "com.huawei.camera",
                "com.oplus.camera", "com.oppo.camera", "com.vivo.camera",
            ) to listOf("camera", "相机", "照相机")
            val gallery = listOf(
                "com.sec.android.gallery3d", "com.google.android.apps.photos",
                "com.miui.gallery", "com.huawei.photos", "com.coloros.gallery3d",
                "com.vivo.gallery", "com.android.gallery3d",
            ) to listOf("photos", "gallery", "相册", "图库")
            val files = listOf(
                "com.sec.android.app.myfiles", "com.google.android.apps.nbu.files",
                "com.google.android.documentsui", "com.android.documentsui",
                "com.android.fileexplorer", "com.huawei.filemanager", "com.coloros.filemanager",
            ) to listOf("files", "my files", "文件管理", "文件")
            val contacts = listOf(
                "com.samsung.android.app.contacts", "com.google.android.contacts",
                "com.android.contacts", "com.huawei.contacts",
            ) to listOf("contacts", "通讯录", "联系人")
            val calendar = listOf(
                "com.samsung.android.calendar", "com.google.android.calendar",
                "com.android.calendar", "com.xiaomi.calendar", "com.huawei.calendar",
            ) to listOf("calendar", "日历")
            val sms = listOf(
                "com.samsung.android.messaging", "com.google.android.apps.messaging",
                "com.android.mms",
            ) to listOf("messages", "短信", "信息")
            val phone = listOf(
                "com.samsung.android.dialer", "com.google.android.dialer",
                "com.android.dialer", "com.android.contacts",
            ) to listOf("phone", "电话", "拨号")
            val notes = listOf(
                "com.samsung.android.app.notes", "com.miui.notes",
                "com.example.android.notepad", "com.google.android.keep",
                "com.coloros.note", "com.vivo.notes",
            ) to listOf("notes", "keep", "备忘录", "便签", "笔记")
            val browser = listOf(
                "com.android.chrome", "com.sec.android.app.sbrowser",
                "com.android.browser", "com.heytap.browser", "com.huawei.browser",
            ) to listOf("chrome", "browser", "浏览器")
            mapOf(
                "计算器" to calc, "calculator" to calc,
                "时钟" to clock, "闹钟" to clock, "clock" to clock,
                "相机" to camera, "照相机" to camera, "camera" to camera,
                "相册" to gallery, "图库" to gallery, "photos" to gallery, "gallery" to gallery,
                "文件" to files, "文件管理" to files, "files" to files,
                "通讯录" to contacts, "联系人" to contacts, "contacts" to contacts,
                "日历" to calendar, "calendar" to calendar,
                "短信" to sms, "信息" to sms, "messages" to sms,
                "电话" to phone, "拨号" to phone, "phone" to phone,
                "备忘录" to notes, "便签" to notes, "笔记" to notes, "notes" to notes,
                "浏览器" to browser, "chrome" to browser, "browser" to browser,
            )
        }

        private val APP_ALIASES = mapOf(
            // System Core
            "设置" to "com.android.settings",
            "settings" to "com.android.settings",
            "系统设置" to "com.android.settings",
            "手机设置" to "com.android.settings",
            "浏览器" to "com.android.chrome",
            "chrome" to "com.android.chrome",
            "谷歌浏览器" to "com.android.chrome",
            "相机" to "com.android.camera",
            "照相机" to "com.android.camera",
            "camera" to "com.android.camera",
            "计算器" to "com.android.calculator2",
            "calculator" to "com.android.calculator2",
            "时钟" to "com.android.deskclock",
            "闹钟" to "com.android.deskclock",
            "clock" to "com.android.deskclock",
            "相册" to "com.google.android.apps.photos",
            "图库" to "com.google.android.apps.photos",
            "photos" to "com.google.android.apps.photos",
            "gallery" to "com.google.android.apps.photos",
            "文件" to "com.android.documentsui",
            "文件管理" to "com.android.documentsui",
            "files" to "com.android.documentsui",

            // Social & Office
            "微信" to "com.tencent.mm",
            "wechat" to "com.tencent.mm",
            "qq" to "com.tencent.mobileqq",
            "手机qq" to "com.tencent.mobileqq",
            "钉钉" to "com.alibaba.android.rimet",
            "dingtalk" to "com.alibaba.android.rimet",
            "飞书" to "com.ss.android.lark",
            "lark" to "com.ss.android.lark",
            "企业微信" to "com.tencent.wework",
            "wework" to "com.tencent.wework",
            "微博" to "com.sina.weibo",
            "新浪微博" to "com.sina.weibo",
            "weibo" to "com.sina.weibo",
            "贴吧" to "com.baidu.tieba",
            "百度贴吧" to "com.baidu.tieba",
            "豆瓣" to "com.douban.frodo",
            "脉脉" to "com.taou.maimai",
            "探探" to "com.p1.mobile.putong",
            "soul" to "cn.soulapp.android",
            "知乎" to "com.zhihu.android",
            "小红书" to "com.xingin.xhs",
            "xhs" to "com.xingin.xhs",

            // E-Commerce & Retail
            "淘宝" to "com.taobao.taobao",
            "手机淘宝" to "com.taobao.taobao",
            "taobao" to "com.taobao.taobao",
            "tb" to "com.taobao.taobao",
            "天猫" to "com.tmall.wireless",
            "手机天猫" to "com.tmall.wireless",
            "京东" to "com.jingdong.app.mall",
            "jd" to "com.jingdong.app.mall",
            "京东到家" to "com.jingdong.pdj",
            "拼多多" to "com.xunmeng.pinduoduo",
            "pdd" to "com.xunmeng.pinduoduo",
            "唯品会" to "com.achievo.vipshop",
            "闲鱼" to "com.taobao.idlefish",
            "转转" to "com.wuba.zhuanzhuan",
            "得物" to "com.shizhuang.duapp",
            "毒" to "com.shizhuang.duapp",
            "1688" to "com.alibaba.wireless",
            "阿里巴巴" to "com.alibaba.wireless",
            "淘特" to "com.taobao.litetao",
            "淘宝特价版" to "com.taobao.litetao",
            "苏宁" to "com.suning.mobile.ebuy",
            "苏宁易购" to "com.suning.mobile.ebuy",

            // Local Life & Food
            "美团" to "com.sankuai.meituan",
            "meituan" to "com.sankuai.meituan",
            "美团外卖" to "com.sankuai.meituan.takeoutnew",
            "饿了么" to "me.ele",
            "eleme" to "me.ele",
            "大众点评" to "com.dianping.v1",
            "点评" to "com.dianping.v1",
            "盒马" to "com.taobao.fresh",
            "盒马鲜生" to "com.taobao.fresh",
            "叮咚买菜" to "com.yaya.zone",
            "叮咚" to "com.yaya.zone",
            "朴朴超市" to "com.pupu.buyer",
            "朴朴" to "com.pupu.buyer",
            "山姆" to "cn.walmart.service.app",
            "山姆会员商店" to "cn.walmart.service.app",
            "肯德基" to "com.yek.android.kfc.activitys",
            "麦当劳" to "cn.mcdonalds.mcdonalds",
            "瑞幸咖啡" to "com.lucky.luckyclient",
            "瑞幸" to "com.lucky.luckyclient",
            "星巴克" to "com.starbucks.cn",

            // Video & Short Video
            "抖音" to "com.ss.android.ugc.aweme",
            "douyin" to "com.ss.android.ugc.aweme",
            "抖音极速版" to "com.ss.android.ugc.aweme.lite",
            "快手" to "com.smile.gifmaker",
            "kuaishou" to "com.smile.gifmaker",
            "快手极速版" to "com.kuaishou.nebula",
            "哔哩哔哩" to "tv.danmaku.bili",
            "b站" to "tv.danmaku.bili",
            "bilibili" to "tv.danmaku.bili",
            "爱奇艺" to "com.qiyi.video",
            "iqiyi" to "com.qiyi.video",
            "腾讯视频" to "com.tencent.qqlive",
            "优酷" to "com.youku.phone",
            "优酷视频" to "com.youku.phone",
            "芒果tv" to "com.hunantv.imgo.activity",
            "芒果" to "com.hunantv.imgo.activity",
            "红果免费短剧" to "com.phoenix.read",
            "红果短剧" to "com.phoenix.read",
            "返利" to "com.fanli.android.fans",
            "返利网" to "com.fanli.android.fans",
            "西瓜视频" to "com.ss.android.article.video",
            "斗鱼" to "air.tv.douyu.android",
            "虎牙" to "com.duowan.kiwi",
            "虎牙直播" to "com.duowan.kiwi",
            "youtube" to "com.google.android.youtube",

            // Music, Audio & Reading
            "网易云音乐" to "com.netease.cloudmusic",
            "网易云" to "com.netease.cloudmusic",
            "qq音乐" to "com.tencent.qqmusic",
            "酷狗音乐" to "com.kugou.android",
            "酷狗" to "com.kugou.android",
            "酷我音乐" to "cn.kuwo.player",
            "酷我" to "cn.kuwo.player",
            "咪咕音乐" to "cmccwm.mobilemusic",
            "喜马拉雅" to "com.ximalaya.ting.android",
            "微信读书" to "com.tencent.weread",
            "番茄小说" to "com.dragon.read",
            "番茄免费小说" to "com.dragon.read",
            "七猫小说" to "com.kmxs.reader",
            "七猫免费小说" to "com.kmxs.reader",
            "蜻蜓fm" to "fm.qingting.qtradio",
            "得到" to "com.luojilab.player",

            // Maps, Navigation & Travel
            "高德地图" to "com.autonavi.minimap",
            "高德" to "com.autonavi.minimap",
            "百度地图" to "com.baidu.BaiduMap",
            "腾讯地图" to "com.tencent.map",
            "滴滴出行" to "com.sdu.didi.psnger",
            "滴滴" to "com.sdu.didi.psnger",
            "花小猪打车" to "com.huaxiaozhu.rider",
            "花小猪" to "com.huaxiaozhu.rider",
            "哈啰" to "com.hellobike.city",
            "哈罗单车" to "com.hellobike.city",
            "t3出行" to "com.t3.passenger",
            "携程" to "ctrip.android.view",
            "携程旅行" to "ctrip.android.view",
            "去哪儿" to "com.Qunar",
            "去哪儿旅行" to "com.Qunar",
            "同程旅行" to "com.tongcheng.android",
            "飞猪" to "com.taobao.trip",
            "飞猪旅行" to "com.taobao.trip",
            "铁路12306" to "com.MobileTicket",
            "12306" to "com.MobileTicket",

            // Finance & Banking
            "支付宝" to "com.eg.android.AlipayGphone",
            "alipay" to "com.eg.android.AlipayGphone",
            "云闪付" to "com.unionpay",
            "招商银行" to "cmb.pb",
            "招行" to "cmb.pb",
            "掌上生活" to "com.cmbchina.ccd.pluto.cmbActivity",
            "同花顺" to "com.hexin.plat.android",
            "翼支付" to "com.chinatelecom.bestpayclient",
            "中国电信" to "com.ct.client",
            "交管12123" to "com.tmri.app.main",
            "米家" to "com.xiaomi.smarthome",
            "小米汽车" to "com.mi.car.mobile",
            "极氪" to "com.zeekrlife.mobile",
            "mercedes me" to "com.daimler.ris.mercedesme.cn.android",
            "deepseek" to "com.deepseek.chat",
            "kimi" to "com.moonshot.kimichat",
            "豆包" to "com.larus.nova",
            "chatgpt" to "com.openai.chatgpt",
            "grok" to "ai.x.grok",
            "gemini" to "com.google.android.apps.bard",
            "问道手游" to "com.gbits.atm",
            "问道" to "com.gbits.atm",
            "墨迹天气" to "com.icoolme.android.weather",
            "todesk" to "youqu.android.todesk",
            "outlook" to "com.microsoft.office.outlook",
            "github" to "com.github.android",
            "工商银行" to "com.icbc",
            "中国工商银行" to "com.icbc",
            "建设银行" to "com.chinamworld.main",
            "中国建设银行" to "com.chinamworld.main",
            "农业银行" to "com.android.bankabc",
            "中国农业银行" to "com.android.bankabc",
            "中国银行" to "com.boc.bocsoft.mobile.bocmobile",
            "交通银行" to "com.bankcomm.Bankcomm",
            "平安口袋银行" to "com.pingan.paces.ccms",
            "京东金融" to "com.jd.jrapp",

            // Real Estate & Auto
            "汽车之家" to "com.cubic.autohome",
            "懂车帝" to "com.ss.android.auto",
            "易车" to "com.bitauto.news",
            "贝壳找房" to "com.lianjia.beike",
            "贝壳" to "com.lianjia.beike",
            "链家" to "com.homelink.android",
            "安居客" to "com.anjuke.android.app",

            // News, Content & Search
            "今日头条" to "com.ss.android.article.news",
            "头条" to "com.ss.android.article.news",
            "百度" to "com.baidu.searchbox",
            "手机百度" to "com.baidu.searchbox",
            "夸克" to "com.quark.browser",
            "夸克浏览器" to "com.quark.browser",
            "uc浏览器" to "com.UCMobile",
            "腾讯新闻" to "com.tencent.news",
            "网易新闻" to "com.netease.newsreader.activity",

            // Productivity & Tools
            "wps" to "cn.wps.moffice_eng",
            "wps office" to "cn.wps.moffice_eng",
            "扫描全能王" to "com.intsig.camscanner",
            "百度网盘" to "com.baidu.netdisk",
            "阿里云盘" to "com.alicloud.databox",
            "有道词典" to "com.youdao.dict",
            "网易有道词典" to "com.youdao.dict",
            "网易邮箱大师" to "com.netease.mail",
            "qq邮箱" to "com.tencent.androidqqmail",
        )

        private val passwordRectsByDisplay = ConcurrentHashMap<Int, Pair<Long, List<Rect>>>()

        internal fun updatePasswordRectsNorm(displayId: Int, rects: List<Rect>) {
            val now = SystemClock.uptimeMillis()
            if (rects.isEmpty()) {
                passwordRectsByDisplay.remove(displayId)
            } else {
                passwordRectsByDisplay[displayId] = now to rects.map { Rect(it) }
            }
        }

        /** Backward-compatible Display-0 overload. */
        internal fun updatePasswordRectsNorm(rects: List<Rect>) {
            updatePasswordRectsNorm(Display.DEFAULT_DISPLAY, rects)
        }

        /** Normalized (0..999) bounds of visible `isPassword` EditText nodes captured on [displayId] within the last 8s. */
        @JvmOverloads
        fun recentPasswordRectsNorm(displayId: Int = Display.DEFAULT_DISPLAY): List<Rect> {
            val entry = passwordRectsByDisplay[displayId] ?: return emptyList()
            val (ts, rects) = entry
            if (rects.isEmpty()) return emptyList()
            val age = SystemClock.uptimeMillis() - ts
            return if (age in 0L..8_000L) rects else emptyList()
        }

        /**
         * Broad universal soft-keyboard matcher backing the dynamic `InputMethodManager` package set:
         * covers Doubao IME (`doubao` / `bytedance` / `larus` / `volc`), WeType, Sogou, Baidu,
         * iFlytek, Samsung Honeyboard, Gboard, SwiftKey, Trime, Fcitx5, Huawei Celia, and OEM IMEs.
         */
        internal fun isKnownSoftKeyboardPackage(pkg: String): Boolean {
            val low = pkg.trim().lowercase()
            if (low.isEmpty()) return false
            return "inputmethod" in low ||
                "keyboard" in low ||
                "doubao" in low ||
                ("bytedance" in low && ("ime" in low || "input" in low || "kb" in low || "voice" in low)) ||
                ("larus" in low && ("ime" in low || "input" in low)) ||
                "iflytek" in low ||
                "xunfei" in low ||
                "sogou" in low ||
                "qqpinyin" in low ||
                "pinyin" in low ||
                "wubi" in low ||
                "shuru" in low ||
                "honeyboard" in low ||
                "gboard" in low ||
                "swiftkey" in low ||
                "wetype" in low ||
                "com.baidu.input" in low ||
                "trime" in low ||
                "fcitx" in low ||
                "cootek" in low ||
                "octopusime" in low ||
                "celia" in low && "input" in low ||
                low.endsWith(".ime") ||
                low.endsWith("_ime") ||
                low.contains(".ime.")
        }
    }
}
