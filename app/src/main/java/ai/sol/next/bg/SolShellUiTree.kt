/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.roundToInt

/**
 * Route B+ Zero-Accessibility Direct Node Tree Engine running inside `SolBgShellService` (`uid=2000` / `uid=0`).
 *
 * Connects directly to Android's framework `UiAutomationConnection` with
 * `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`, enabling live multi-display UI hierarchy reads
 * across BOTH Display 0 and background VirtualDisplays **even when ALL system Accessibility Services
 * are completely turned OFF in Android Settings** — eliminating Java AccessibilityService Binder
 * indirection and working seamlessly on both non-Root wireless ADB and KernelSU Root devices.
 */
internal class SolShellUiTree {
    private val lock = Any()
    @Volatile private var thread: HandlerThread? = null
    @Volatile private var uiAutomation: UiAutomation? = null
    @Volatile
    private var connected = false
    @Volatile
    private var lastConnectAttemptMs = 0L

    // Connection creation may run on an authorized RPC, teardown on the app death
    // callback. Keep the same owner for the framework connection in both cases.
    // Caller checks remain at SolBgShellService.onTransact. No user operation runs here.
    private inline fun connectionLifecycle(block:()->Unit) {
        val token=Binder.clearCallingIdentity()
        try { block() } finally { Binder.restoreCallingIdentity(token) }
    }

    fun isReady(): Boolean = connected && uiAutomation != null && thread?.isAlive == true

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun ensureConnected(): UiAutomation? {
        uiAutomation?.takeIf { connected && thread?.isAlive == true }?.let { return it }
        synchronized(lock) {
            uiAutomation?.takeIf { connected && thread?.isAlive == true }?.let { return it }
            // Auto-heal dead HandlerThread (fixes permanent UiAutomation blindness after system/GC kills thread!)
            val wasDeadThread = connected && thread?.isAlive != true
            if (wasDeadThread) {
                Log.w(TAG, "Detected dead sol-shell-uiauto HandlerThread — auto-healing UiAutomationConnection immediately")
                resetConnectionUnlocked()
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (!wasDeadThread && now - lastConnectAttemptMs < 1_500L) return null
            lastConnectAttemptMs = now

            return runCatching {
                val existing = thread
                val ht = if (existing != null && existing.isAlive && existing.looper != null) {
                    existing
                } else {
                    runCatching { existing?.quitSafely() }
                    HandlerThread("sol-shell-uiauto").also {
                        it.isDaemon = true
                        it.start()
                        thread = it
                    }
                }
                val looper = ht.looper ?: throw IllegalStateException("sol-shell-uiauto looper null")
                val connClass = Class.forName("android.app.UiAutomationConnection")
                val iConnClass = Class.forName("android.app.IUiAutomationConnection")
                val conn = connClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnClass)
                    .apply { isAccessible = true }
                val ua = ctor.newInstance(looper, conn)

                val connectWithFlags = runCatching {
                    UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                }.getOrNull()
                connectionLifecycle {
                    if (connectWithFlags != null) {
                        connectWithFlags.invoke(ua, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                    } else {
                        UiAutomation::class.java.getMethod("connect").invoke(ua)
                    }
                }

                runCatching {
                    val info = ua.serviceInfo
                    if (info != null) {
                        info.flags = info.flags or
                            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                        ua.serviceInfo = info
                    }
                }
                uiAutomation = ua
                connected = true
                Log.i(TAG, "UiAutomationConnection ready (Zero-Accessibility direct tree active)")
                ua
            }.onFailure {
                Log.w(TAG, "UiAutomationConnection init failed: ${(it.cause ?: it).javaClass.simpleName}")
                connected = false
            }.getOrNull()
        }
    }

    /**
     * Reads the live node tree on [displayId] directly via `UiAutomationConnection` and returns the
     * 16 base TSV columns expected by Rust v3.10 `SolNativeKernel.pruneUiTreeTsv()`, prefixed with
     * `#PKG=<packageName>\n`. Optional trailers carry the parent marker and/or the
     * clipped bounds and focus flag. Disabled controls keep their readable labels and
     * bounds, clear the legacy interaction flags, and add d=1 before any root window ID.
     */
    fun dumpUiTreeTsv(displayId: Int, width: Int, height: Int, fresh: Boolean = false): String {
        val ua = ensureConnected() ?: return ""
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        return runCatching {
            // The counter and its sibling labels can be invalidated at different times.
            // Do not let a previous card survive a receipt in the helper's node cache.
            val refreshEach = fresh && (Build.VERSION.SDK_INT < 34 || !ua.clearCache())
            val roots = allAppRootsOnDisplay(ua, displayId, maxRoots = 3)
            val primaryRoot = roots.firstOrNull() ?: return@runCatching ""
            val pkg = primaryRoot.packageName?.toString().orEmpty()
            val sb = StringBuilder(6144)
            sb.append("#PKG=").append(pkg).append('\n')
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val parents = if (displayId > Display.DEFAULT_DISPLAY) ArrayDeque<Int>() else null
            roots.forEach { root -> queue.addLast(root); parents?.addLast(0) }
            // Only a single application root can attest that another hit under
            // the same point is the actual ancestor of a leaf button.
            val containers = if (parents != null && roots.size == 1 && primaryRoot.windowId >= 0)
                ArrayDeque<Int>().apply { addLast(0) } else null
            var seen = 0
            val rect = Rect()
            try {
                while (queue.isNotEmpty() && seen < 720) {
                    val node = queue.removeFirst()
                    val parent = parents?.removeFirst() ?: 0
                    val ancestor = containers?.removeFirst() ?: 0
                    seen++
                    try {
                        if (refreshEach && !node.refresh()) return@runCatching ""
                        if (displayId > Display.DEFAULT_DISPLAY && node.packageName?.toString() != pkg) {
                            if (fresh) return@runCatching ""
                            continue
                        }
                        val cls = sanitizeTsvField(node.className)
                        val visible = node.isVisibleToUser
                        val password = isPasswordNode(node)
                        val txt = if (password) "" else sanitizeTsvField(node.text)
                        val desc = if (password) "" else sanitizeTsvField(node.contentDescription)
                        val hint = if (!password && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            sanitizeTsvField(node.hintText)
                        } else ""
                        val viewId = sanitizeTsvField(node.viewIdResourceName)
                        node.getBoundsInScreen(rect)
                        val clipped = clipBoundsToViewport(rect.left, rect.top, rect.right, rect.bottom, w, h)
                        val effectiveVisible = visible && clipped.visibleInViewport
                        val enabled = node.isEnabled
                        sb.append(cls).append('\t')
                            .append(txt).append('\t')
                            .append(desc).append('\t')
                            .append(hint).append('\t')
                            .append(viewId).append('\t')
                        appendTsvFlags(sb, enabled, node.isClickable, node.isEditable, node.isCheckable,
                            node.isChecked, node.isScrollable, node.isSelected)
                        sb.append(if (effectiveVisible) '1' else '0').append('\t')
                            .append(if (password) '1' else '0').append('\t')
                            .append(clipped.cx).append('\t')
                            .append(clipped.cy).append('\t')
                            .append(clipped.area)
                        val children = node.childCount
                        if (parent != 0 && children == 0 && effectiveVisible && !password &&
                            !node.isLongClickable && enabled && !node.isFocused)
                            sb.append("\tp=").append(CliTreeElements.leafMarker(parent))
                        // A passive instruction or receipt also needs a real visible rectangle.
                        // A normalized centre alone cannot attest its geometry.
                        if (parents != null && effectiveVisible && (node.isClickable || node.isEditable ||
                                node.isCheckable || node.isScrollable || textLeafBounds(cls, txt, children, password))) {
                            sb.append("\tb=").append(rect.left.coerceIn(0, w)).append(',').append(rect.top.coerceIn(0, h))
                                .append(',').append(rect.right.coerceIn(0, w)).append(',').append(rect.bottom.coerceIn(0, h))
                                .append(',').append(if (node.isFocused) '1' else '0')
                        }
                        val safe = containers != null && effectiveVisible && !password && enabled &&
                            !node.isLongClickable && !node.isEditable && !node.isCheckable && !node.isScrollable &&
                            !node.isSelected && !node.isFocused && hint.isBlank()
                        val wrapper = safe && children > 0 && node.isClickable &&
                            txt.isBlank() && desc.isBlank() && viewId.isBlank() &&
                            (cls == "android.widget.LinearLayout" || cls == "android.widget.FrameLayout" ||
                                cls == "android.widget.RelativeLayout") &&
                            rect.width() >= w * 0.85 && rect.height() >= h * 0.75
                        if (wrapper) sb.append("\ta=").append(-seen)
                        else if (ancestor > 0 && safe && node.isClickable && children == 0 &&
                            cls == "android.widget.Button" && txt.isNotBlank() && viewId.isNotBlank())
                            sb.append("\ta=").append(ancestor)
                        val carry = if (wrapper) seen else if (safe && !node.isClickable) ancestor else 0
                        // Optional root-only trailer. Older readers consume the same first 16
                        // columns. Never combine a background window with its foreground dialog
                        // for a counted sequence. No window identity is emitted when ambiguous.
                        val window = if (seen == 1 && parents != null && roots.size == 1) node.windowId else -1
                        finishTsvRow(sb, enabled, window)
                        val marker = if (parents == null || seen <= roots.size || !effectiveVisible || !enabled || password ||
                            children !in 1..5 || node.isScrollable || node.isClickable || node.isEditable ||
                            node.isCheckable || node.isLongClickable) 0
                        else if (children == 1) CliTreeElements.throughWrapper(parent, children, rect.height(), h,
                            txt.isEmpty() && desc.isEmpty() && hint.isEmpty() &&
                                !node.isSelected && !node.isFocused)
                        else CliTreeElements.marker(seen, children, rect.height(), h)
                        for (i in 0 until children) {
                            val child = node.getChild(i)
                            if (child == null) {
                                if (fresh) return@runCatching ""
                                continue
                            }
                            queue.addLast(child)
                            parents?.addLast(marker)
                            containers?.addLast(carry)
                        }
                    } finally {
                        safeRecycle(node)
                    }
                }
            } finally {
                while (queue.isNotEmpty()) {
                    safeRecycle(queue.removeFirst())
                }
            }
            if (fresh && seen >= 720) return@runCatching ""
            sb.toString()
        }.onFailure {
            Log.w(TAG, "UiAutomation dump failed on display #$displayId: ${it.message}")
            if (it is IllegalStateException || it is SecurityException) {
                resetConnection(ua)
            }
        }.getOrDefault("")
    }

    /** Read and then re-check one focused field around the clipboard transaction. Select its
     * current value without clearing it. A rejected paste leaves the user's draft intact. */
    /** Captures a text-independent identity hash of the currently focused editable field for multi-chunk paste verification. */
    fun captureFocusedEditorIdentity(displayId: Int): String? =
        withFocusedEditor(displayId) { editor ->
            focusedEditorIdentity(displayId, editor)
        }

    fun verifyFocusedEditorIdentity(displayId: Int, expectedIdentity: String): Boolean =
        withFocusedEditor(displayId) { editor ->
            focusedEditorIdentity(displayId, editor) == expectedIdentity
        } == true

    fun verifyFocusedEditorKey(displayId: Int, expectedKey: String): Boolean =
        withFocusedEditor(displayId) { editor ->
            focusedEditorKey(displayId, editor) == expectedKey
        } == true

    fun preparePaste(displayId: Int, original: String, expectedKey: String?): String? =
        withFocusedEditor(displayId) { editor ->
            val key = focusedEditorKey(displayId, editor, original) ?: return@withFocusedEditor null
            if (expectedKey != null && (key != expectedKey || !selectVerifiedDraft(displayId, editor, original))) null
            else key
        }

    /** Only the top window's focused, non-sensitive editor can receive a shortcut. */
    fun performEditorShortcut(displayId: Int, pkg: String, key: String, send: () -> Boolean): Boolean =
        withFocusedEditor(displayId) { editor ->
            if (displayId <= 0 || editor.packageName?.toString() != pkg || focusedEditorKey(displayId, editor) == null)
                return@withFocusedEditor false
            ai.sol.next.os.SolA11yImeInjector.performNodeShortcut(editor, key) ?: send()
        } == true

    private inline fun <T> withFocusedEditor(displayId: Int, block: (AccessibilityNodeInfo) -> T): T? {
        val ua = ensureConnected() ?: return null
        return runCatching {
            val root = allAppRootsOnDisplay(ua, displayId, maxRoots = 1).firstOrNull() ?: return@runCatching null
            try {
                val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching null
                try {
                    if (!editor.refresh() || root.windowId != editor.windowId || root.packageName != editor.packageName) return@runCatching null
                    block(editor)
                } finally {
                    if (editor !== root) safeRecycle(editor)
                }
            } finally {
                safeRecycle(root)
            }
        }.getOrNull()
    }

    /** Reads the currently focused (or uniquely editable) field's text via `UiAutomationConnection`. */
    fun readFocusedInputText(displayId: Int): String? {
        val ua = ensureConnected() ?: return null
        return runCatching {
            val roots = allAppRootsOnDisplay(ua, displayId, maxRoots = 3)
            if (roots.isEmpty()) return@runCatching null
            try {
                val editor = findFocusedOrUniqueEditableNode(roots, query = null) ?: return@runCatching null
                try {
                    if (isPasswordNode(editor)) return@runCatching null
                    if (editor.isShowingHintText) "" else editor.text?.toString().orEmpty()
                } finally {
                    if (roots.none { it === editor }) safeRecycle(editor)
                }
            } finally {
                roots.forEach(::safeRecycle)
            }
        }.getOrNull()
    }

    /**
     * Zero-Accessibility direct native node action via `UiAutomationConnection` (`~3-4ms`):
     *  - `actionType = 1` (`ACTION_CLICK`)
     *  - `actionType = 2` (`ACTION_LONG_CLICK`)
     *  - `actionType = 3` (`ACTION_SET_TEXT` — instant Chinese/Unicode input with zero clipboard flicker!)
     *  - `actionType = 4` (`ACTION_SCROLL_FORWARD`)
     *  - `actionType = 5` (`ACTION_SCROLL_BACKWARD`)
     * Returns `1` if executed, `0` if node/action not matched, `-1` if UiAutomation unavailable.
     */
    fun performNodeAction(displayId: Int, query: String?, actionType: Int, textArg: String?,
                          onImeDispatch: (() -> Unit)? = null): Int {
        if (actionType == ACTION_SET_FOCUSED_TEXT && (displayId <= 0 || query.isNullOrBlank() || textArg.isNullOrEmpty())) return 0
        val ua = ensureConnected() ?: return -1
        return runCatching {
            val roots = allAppRootsOnDisplay(ua, displayId, maxRoots = 3)
            if (roots.isEmpty()) return@runCatching 0
            try {
                when (actionType) {
                    ACTION_CLICK, ACTION_LONG_CLICK -> {
                        val q = query?.trim().orEmpty()
                        if (q.isEmpty()) return@runCatching 0
                        val target = roots.firstNotNullOfOrNull { findBestNode(it, q, requireEditable = false) }
                            ?: return@runCatching 0
                        val a11yAction = if (actionType == ACTION_LONG_CLICK) {
                            AccessibilityNodeInfo.ACTION_LONG_CLICK
                        } else {
                            AccessibilityNodeInfo.ACTION_CLICK
                        }
                        var cur: AccessibilityNodeInfo? = target
                        var hops = 0
                        try {
                            while (cur != null && hops < 6) {
                                val canDo = cur.isEnabled && if (actionType == ACTION_LONG_CLICK) {
                                    cur.isLongClickable
                                } else {
                                    cur.isClickable
                                }
                                if (canDo && cur.performAction(a11yAction)) {
                                    return@runCatching 1
                                }
                                val next = cur.parent
                                if (cur !== target && roots.none { it === cur }) {
                                    safeRecycle(cur)
                                }
                                cur = next
                                hops++
                            }
                        } finally {
                            if (cur != null && cur !== target && roots.none { it === cur }) {
                                safeRecycle(cur)
                            }
                            if (roots.none { it === target }) safeRecycle(target)
                        }
                        0
                    }
                    ACTION_SET_FOCUSED_TEXT -> {
                        // For a profile-bound CLI input never search another window,
                        // focus a replacement field or replay an uncertain write.
                        val root = roots.first()
                        val editor = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return@runCatching 0
                        try {
                            if (!editor.refresh() || root.packageName?.toString() != editor.packageName?.toString() ||
                                root.windowId != editor.windowId || query != focusedEditorKey(displayId, editor))
                                return@runCatching 0
                            val args = android.os.Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textArg)
                            }
                            if (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) 1 else 0
                        } finally {
                            if (roots.none { it === editor }) safeRecycle(editor)
                        }
                    }
                    ACTION_SET_TEXT -> {
                        val text = textArg.orEmpty()
                        val editor = findFocusedOrUniqueEditableNode(roots, query = query) ?: return@runCatching 0
                        try {
                            val args = android.os.Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                            }
                            // Android <= 13 Anti-IME-Theft: NEVER call ACTION_FOCUS before ACTION_SET_TEXT on a
                            // VirtualDisplay! Calling ACTION_FOCUS triggers InputMethodManager.checkFocus() and
                            // collapses the user's open soft keyboard on Display 0. Try focus-free SET_TEXT first!
                            if (displayId == Display.DEFAULT_DISPLAY && !editor.isFocused) {
                                runCatching { editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                            }
                            if (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                                return@runCatching 1
                            }
                            val blockFocusSteal = displayId > Display.DEFAULT_DISPLAY &&
                                Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU &&
                                isImeVisibleOnDisplay(ua, Display.DEFAULT_DISPLAY)
                            if (displayId > Display.DEFAULT_DISPLAY && !editor.isFocused && !blockFocusSteal) {
                                runCatching { editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                                if (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                                    return@runCatching 1
                                }
                            }
                            0
                        } finally {
                            if (roots.none { it === editor }) safeRecycle(editor)
                        }
                    }
                    ACTION_IME_ENTER -> {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@runCatching 0
                        val editor = findFocusedOrUniqueEditableNode(roots, query = query) ?: return@runCatching 0
                        try {
                            val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                            if (onImeDispatch != null && editor.actionList.none { it.id == action }) return@runCatching 0
                            onImeDispatch?.invoke()
                            if (editor.performAction(action)) 1 else 0
                        } finally {
                            if (roots.none { it === editor }) safeRecycle(editor)
                        }
                    }
                    ACTION_CLICK_AT_COORD, ACTION_LONG_CLICK_AT_COORD -> {
                        val coords = parsePxCoord(query) ?: return@runCatching 0
                        val longClick = actionType == ACTION_LONG_CLICK_AT_COORD
                        val hit = findSmallestActionableNodeAt(roots, coords.first, coords.second, longClick)
                            ?: return@runCatching 0
                        try {
                            val act = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                            if (hit.performAction(act)) 1 else 0
                        } finally {
                            if (roots.none { it === hit }) safeRecycle(hit)
                        }
                    }
                    ACTION_SCROLL_FORWARD, ACTION_SCROLL_BACKWARD -> {
                        val scrollAct = if (actionType == ACTION_SCROLL_FORWARD) {
                            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        } else {
                            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        }
                        val queue = ArrayDeque<AccessibilityNodeInfo>()
                        roots.forEach(queue::addLast)
                        var seen = 0
                        try {
                            while (queue.isNotEmpty() && seen < 360) {
                                val node = queue.removeFirst()
                                seen++
                                val isRoot = roots.any { it === node }
                                try {
                                    if (node.isScrollable && node.isVisibleToUser && node.isEnabled && node.performAction(scrollAct)) {
                                        return@runCatching 1
                                    }
                                    for (i in 0 until node.childCount) {
                                        node.getChild(i)?.let(queue::addLast)
                                    }
                                } finally {
                                    if (!isRoot) safeRecycle(node)
                                }
                            }
                        } finally {
                            while (queue.isNotEmpty()) {
                                val rem = queue.removeFirst()
                                if (roots.none { it === rem }) safeRecycle(rem)
                            }
                        }
                        0
                    }
                    else -> 0
                }
            } finally {
                roots.forEach(::safeRecycle)
            }
        }.onFailure {
            Log.w(TAG, "UiAutomation performNodeAction($actionType) failed on display #$displayId: ${it.message}")
            if (it is IllegalStateException || it is SecurityException) {
                resetConnection(ua)
            }
        }.getOrDefault(0)
    }

    /**
     * Resolves the target editor for `ACTION_SET_TEXT` / `readFocusedInputText`:
     *  1. Explicitly input-focused visible non-password editable node across active display windows.
     *  2. If [query] is non-blank, best matching visible editable node.
     *  3. Safe unique-editor fallback: when focus isn't explicitly set yet (common on virtual displays
     *     with `DISPLAY_IME_POLICY_HIDE`), selects the editable node ONLY when strictly 1 visible
     *     enabled non-password editable node exists on screen (never guesses on multi-field forms!).
     */
    /** Fast live check whether an IME (soft keyboard) window is currently visible on [displayId]. */
    fun isImeVisibleOnDisplay(displayId: Int): Boolean {
        val ua = ensureConnected() ?: return false
        return isImeVisibleOnDisplay(ua, displayId)
    }

    private fun isImeVisibleOnDisplay(ua: UiAutomation, displayId: Int): Boolean {
        val wins: List<AccessibilityWindowInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ua.windowsOnAllDisplays.get(displayId).orEmpty()
            } else if (displayId == Display.DEFAULT_DISPLAY) {
                ua.windows.orEmpty()
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
        for (w in wins) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true
            val r = runCatching { w.root }.getOrNull()
            if (r != null) {
                val p = r.packageName?.toString().orEmpty()
                safeRecycle(r)
                if (p.isNotEmpty() && isImePackage(p)) return true
            }
        }
        return false
    }

    private fun parsePxCoord(query: String?): Pair<Int, Int>? {
        val parts = query?.trim()?.split(',') ?: return null
        if (parts.size != 2) return null
        val x = parts[0].trim().toIntOrNull() ?: return null
        val y = parts[1].trim().toIntOrNull() ?: return null
        return if (x >= 0 && y >= 0) x to y else null
    }

    private fun findSmallestActionableNodeAt(
        roots: List<AccessibilityNodeInfo>,
        xPx: Int,
        yPx: Int,
        longClick: Boolean,
    ): AccessibilityNodeInfo? {
        val rect = Rect()
        // The first root is the focused/top application. Never reach underneath a modal.
        val root = roots.firstOrNull() ?: return null
        root.getBoundsInScreen(rect)
        val maxArea = rect.width().toLong() * rect.height() * 45L / 100L
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val boxes = ArrayList<SolTapSnap.Box>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var selected: AccessibilityNodeInfo? = null
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen++ < 420) {
                val node = queue.removeFirst()
                var keep = false
                try {
                    if (!node.isVisibleToUser || !node.isEnabled) continue
                    node.getBoundsInScreen(rect)
                    if (rect.isEmpty || !rect.contains(xPx, yPx)) continue
                    if (isPasswordNode(node) || SolTapSnap.isSparseSurfaceClass(node.className?.toString().orEmpty())) return null
                    val canDo = if (longClick) node.isLongClickable else node.isClickable || node.isCheckable
                    if (canDo && rect.width().toLong() * rect.height() in 1L until maxArea) {
                        nodes += node
                        boxes += SolTapSnap.Box(rect.left, rect.top, rect.right, rect.bottom)
                        keep = true
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
                } finally {
                    if (!keep && node !== root) safeRecycle(node)
                }
            }
            if (queue.isNotEmpty()) return null
            val index = boxes.indices.singleOrNull { i -> boxes.all { it.encloses(boxes[i]) } } ?: return null
            selected = nodes[index]
            return selected
        } finally {
            nodes.forEach { if (it !== root && it !== selected) safeRecycle(it) }
            queue.forEach { if (it !== root) safeRecycle(it) }
        }
    }

    private fun findFocusedOrUniqueEditableNode(
        allRoots: List<AccessibilityNodeInfo>,
        query: String?,
    ): AccessibilityNodeInfo? {
        val roots = allRoots.take(1)
        val cleanQuery = query?.trim().orEmpty()
        val querySuffix = cleanQuery.substringAfterLast('/')
        for (r in roots) {
            val focused = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
            if (isPasswordNode(focused)) {
                if (focused !== r) safeRecycle(focused)
                return null
            }
            if (focused.isEditable && focused.isVisibleToUser && focused.isEnabled) {
                if (cleanQuery.isEmpty()) return focused
                val focusedRes = focused.viewIdResourceName?.trim().orEmpty()
                val resMatches = focusedRes == cleanQuery ||
                    (querySuffix.isNotEmpty() && focusedRes.substringAfterLast('/') == querySuffix)
                if (resMatches) return focused
                // A *different* editable field holds focus than the explicitly requested query: abort!
                if (focused !== r) safeRecycle(focused)
                return null
            }
            if (focused !== r) safeRecycle(focused)
        }
        if (cleanQuery.isNotEmpty()) {
            roots.firstNotNullOfOrNull { findBestNode(it, cleanQuery, requireEditable = true) }?.let { return it }
            return null
        }
        var uniqueEditor: AccessibilityNodeInfo? = null
        var editorCount = 0
        val rect = Rect()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach(queue::addLast)
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < 360) {
                val node = queue.removeFirst()
                seen++
                val isRoot = roots.any { it === node }
                var kept = false
                if (node.isEditable && node.isVisibleToUser && node.isEnabled && !isPasswordNode(node)) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        editorCount++
                        if (editorCount == 1) {
                            uniqueEditor = node
                            kept = true
                        } else {
                            // Ambiguous (>1 visible editable fields): never guess!
                            if (uniqueEditor != null && roots.none { it === uniqueEditor }) {
                                safeRecycle(uniqueEditor)
                            }
                            uniqueEditor = null
                            if (!isRoot) safeRecycle(node)
                            return null
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
                if (!kept && !isRoot) safeRecycle(node)
            }
            if (queue.isNotEmpty()) {
                if (uniqueEditor != null && roots.none { it === uniqueEditor }) safeRecycle(uniqueEditor)
                uniqueEditor = null
            }
        } finally {
            while (queue.isNotEmpty()) {
                val rem = queue.removeFirst()
                if (rem !== uniqueEditor && roots.none { it === rem }) safeRecycle(rem)
            }
        }
        return uniqueEditor
    }

    private fun findBestNode(
        root: AccessibilityNodeInfo,
        rawQuery: String,
        requireEditable: Boolean = false,
    ): AccessibilityNodeInfo? {
        val clean = rawQuery.trim().removePrefix("#")
        if (clean.isEmpty()) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < 320) {
                val node = queue.removeFirst()
                seen++
                val isRoot = node === root
                var becameBest = false
                if (!isPasswordNode(node) && node.isVisibleToUser) {
                    val editableOk = !requireEditable || (node.isEditable && node.isEnabled)
                    if (editableOk) {
                        val txt = node.text?.toString()?.trim().orEmpty()
                        val desc = node.contentDescription?.toString()?.trim().orEmpty()
                        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            node.hintText?.toString()?.trim().orEmpty()
                        } else ""
                        val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                        val score = when {
                            txt.equals(clean, ignoreCase = true) || desc.equals(clean, ignoreCase = true) -> 120
                            viewId.equals(clean, ignoreCase = true) -> 115
                            txt.startsWith(clean, ignoreCase = true) || desc.startsWith(clean, ignoreCase = true) -> 95
                            hint.equals(clean, ignoreCase = true) -> 90
                            txt.contains(clean, ignoreCase = true) || desc.contains(clean, ignoreCase = true) -> 75
                            viewId.contains(clean, ignoreCase = true) || hint.contains(clean, ignoreCase = true) -> 65
                            else -> -1
                        }
                        if (score > 0) {
                            val boost = (if (node.isClickable || node.isLongClickable) 20 else 0) +
                                (if (node.isEnabled) 5 else 0)
                            if (score + boost > bestScore) {
                                val prevBest = best
                                bestScore = score + boost
                                best = node
                                becameBest = true
                                if (prevBest != null && prevBest !== root) safeRecycle(prevBest)
                            }
                        }
                    }
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let(queue::addLast)
                    }
                }
                if (!becameBest && !isRoot) safeRecycle(node)
            }
        } finally {
            while (queue.isNotEmpty()) {
                val rem = queue.removeFirst()
                if (rem !== best && rem !== root) safeRecycle(rem)
            }
        }
        return best
    }

    private fun allAppRootsOnDisplay(
        ua: UiAutomation,
        displayId: Int,
        maxRoots: Int = 3,
    ): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = runCatching { ua.windowsOnAllDisplays.get(displayId) }.getOrNull()
            if (!byDisplay.isNullOrEmpty()) {
                val candidates = byDisplay
                    .filter {
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                            it.type == AccessibilityWindowInfo.TYPE_SYSTEM
                    }
                    .sortedByDescending {
                        computeWindowPriority(
                            isFocused = it.isFocused,
                            isActive = it.isActive,
                            isApplication = it.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                            layer = it.layer,
                        )
                    }
                try {
                    for (w in candidates) {
                        if (out.size >= maxRoots) break
                        val r = w.root ?: continue
                        val pkg = r.packageName?.toString().orEmpty()
                        if ((pkg == "com.android.systemui" && out.isNotEmpty() && !w.isFocused) ||
                            isImePackage(pkg)
                        ) {
                            safeRecycle(r)
                            continue
                        }
                        out += r
                    }
                } finally {
                    byDisplay.forEach(::safeRecycle)
                }
            }
        }
        if (out.isEmpty() && displayId == Display.DEFAULT_DISPLAY) {
            ua.rootInActiveWindow?.let(out::add)
        }
        return out
    }

    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || isPasswordInputType(node.inputType)

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun safeRecycle(window: AccessibilityWindowInfo?) {
        if (window != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            runCatching { window.recycle() }
        }
    }

    private fun resetConnection(failed:UiAutomation) {
        synchronized(lock) {
            if (uiAutomation === failed) resetConnectionUnlocked()
        }
    }

    private fun resetConnectionUnlocked() {
        connected = false
        val old = uiAutomation
        uiAutomation = null
        if (old != null) {
            runCatching {
                connectionLifecycle { UiAutomation::class.java.getMethod("disconnect").invoke(old) }
            }.onFailure {
                Log.w(TAG, "UiAutomation disconnect failed: ${(it.cause ?: it).javaClass.simpleName}")
            }
        }
        val oldThread = thread
        if (oldThread != null && !oldThread.isAlive) {
            thread = null
        }
    }

    fun destroy() {
        synchronized(lock) {
            resetConnectionUnlocked()
            lastConnectAttemptMs=0L
            thread?.quitSafely()
            thread = null
        }
    }

    internal data class ClippedBounds(
        val cx: Int,
        val cy: Int,
        val area: Int,
        val visibleInViewport: Boolean,
    )

    companion object {
        private const val TAG = "SolShellUiTree"
        const val ACTION_CLICK = 1
        const val ACTION_LONG_CLICK = 2
        const val ACTION_SET_TEXT = 3
        const val ACTION_SCROLL_FORWARD = 4
        const val ACTION_SCROLL_BACKWARD = 5
        const val ACTION_IME_ENTER = 6
        const val ACTION_CLICK_AT_COORD = 7
        const val ACTION_LONG_CLICK_AT_COORD = 8
        internal const val ACTION_SET_FOCUSED_TEXT = 9
        // 10 is reserved for CliSingleInput.ACTION_BACK_ONCE.
        internal const val ACTION_INPUT_BEGIN = 11
        internal const val ACTION_INPUT_END = 12
        internal const val ACTION_INPUT_PASTE = 13
        internal const val ACTION_EDIT_SHORTCUT = 14

        // Columns 5–10 are shared with the Rust pruner. Preserve checked/selected state
        // for display, while preventing legacy readers from treating a disabled view as a target.
        internal fun appendTsvFlags(
            row: StringBuilder, enabled: Boolean, clickable: Boolean, editable: Boolean,
            checkable: Boolean, checked: Boolean, scrollable: Boolean, selected: Boolean,
        ) {
            row.append(if (enabled && clickable) '1' else '0').append('\t')
                .append(if (enabled && editable) '1' else '0').append('\t')
                .append(if (enabled && checkable) '1' else '0').append('\t')
                .append(if (checked) '1' else '0').append('\t')
                .append(if (enabled && scrollable) '1' else '0').append('\t')
                .append(if (selected) '1' else '0').append('\t')
        }

        private const val DISABLED_FIELD = "d=1"

        internal fun textLeafBounds(cls: String, text: String, children: Int, password: Boolean): Boolean =
            !password && children == 0 && cls == "android.widget.TextView" && text.isNotBlank()

        internal fun finishTsvRow(row: StringBuilder, enabled: Boolean, window: Int) {
            if (!enabled) row.append('\t').append(DISABLED_FIELD)
            if (window >= 0) row.append("\tw=").append(window)
            row.append('\n')
        }

        // Only inspect metadata. A visible label or resource name can itself be "d=1".
        internal fun disabledTsvRow(fields: List<String>): Boolean {
            for (i in 16 until fields.size) if (fields[i] == DISABLED_FIELD) return true
            return false
        }

        /** Select for replacement only while focus, value, editor and selection agree. Never send DEL. */
        internal fun selectVerifiedDraft(displayId: Int, editor: AccessibilityNodeInfo, original: String): Boolean {
            val key = focusedEditorKey(displayId, editor, original) ?: return false
            if (original.isEmpty()) return true
            val selection = android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, original.length)
            }
            return editor.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection) && editor.refresh() &&
                editor.textSelectionStart == 0 && editor.textSelectionEnd == original.length &&
                focusedEditorKey(displayId, editor, original) == key
        }

        /** Stable focused editor identity independent of live text content (safe across multi-chunk pastes). */
        internal fun focusedEditorIdentity(displayId: Int, node: AccessibilityNodeInfo): String? {
            if (!node.isFocused || !node.isEditable || !node.isEnabled || !node.isVisibleToUser ||
                node.isPassword || isPasswordInputType(node.inputType) ||
                Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) return null
            val bounds = Rect().also(node::getBoundsInScreen)
            if (bounds.isEmpty) return null
            return editorFingerprint(
                displayId,
                node.packageName?.toString().orEmpty(),
                node.windowId,
                bounds.flattenToString(),
                node.className?.toString().orEmpty(),
                node.viewIdResourceName.orEmpty(),
                "<identity-only>",
            )
        }

        internal fun focusedEditorKey(displayId: Int, node: AccessibilityNodeInfo, expectedText: String? = null): String? {
            if (!node.isFocused || !node.isEditable || !node.isEnabled || !node.isVisibleToUser ||
                node.isPassword || isPasswordInputType(node.inputType) ||
                Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) return null
            val bounds = Rect().also(node::getBoundsInScreen)
            if (bounds.isEmpty) return null
            val raw = node.text?.toString().orEmpty()
            val hint = node.hintText?.toString().orEmpty()
            val value = if (hint.isNotEmpty() && node.isShowingHintText && raw == hint) "" else raw
            if (expectedText != null && expectedText != value) return null
            return editorFingerprint(displayId, node.packageName?.toString().orEmpty(), node.windowId,
                bounds.flattenToString(), node.className?.toString().orEmpty(), node.viewIdResourceName.orEmpty(), value)
        }

        // Standard Android InputType bitmask constants (pure JVM testable without android.text.InputType stubs)
        private const val INPUT_TYPE_MASK_CLASS = 0x0000000F
        private const val INPUT_TYPE_MASK_VARIATION = 0x00000FF0
        private const val INPUT_TYPE_CLASS_TEXT = 0x00000001
        private const val INPUT_TYPE_CLASS_NUMBER = 0x00000002
        private const val INPUT_TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
        private const val INPUT_TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
        private const val INPUT_TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000E0
        private const val INPUT_TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

        internal fun sanitizeTsvField(raw: CharSequence?): String =
            raw?.toString()
                ?.replace('\t', ' ')
                ?.replace('\n', ' ')
                ?.replace('\r', ' ')
                ?.trim()
                .orEmpty()

        /**
         * Clips raw screen bounds `[left, top, right, bottom]` to `0..displayWidth`, `0..displayHeight`
         * so off-screen RecyclerView/ViewPager nodes are rejected (`visibleInViewport=false`, `area=0`)
         * and partially scrolled nodes center on their actually visible on-screen region!
         */
        internal fun clipBoundsToViewport(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            displayWidth: Int,
            displayHeight: Int,
        ): ClippedBounds {
            val w = displayWidth.coerceAtLeast(1)
            val h = displayHeight.coerceAtLeast(1)
            if (right <= left || bottom <= top) {
                return ClippedBounds(cx = -1, cy = -1, area = 0, visibleInViewport = false)
            }
            val cl = left.coerceIn(0, w)
            val ct = top.coerceIn(0, h)
            val cr = right.coerceIn(0, w)
            val cb = bottom.coerceIn(0, h)
            val clippedW = (cr - cl).coerceAtLeast(0)
            val clippedH = (cb - ct).coerceAtLeast(0)
            val areaLong = clippedW.toLong() * clippedH.toLong()
            if (areaLong <= 0L) {
                return ClippedBounds(cx = -1, cy = -1, area = 0, visibleInViewport = false)
            }
            val area = areaLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val spanW = (w - 1).coerceAtLeast(1).toDouble()
            val spanH = (h - 1).coerceAtLeast(1).toDouble()
            val centerX = (cl + cr) * 0.5
            val centerY = (ct + cb) * 0.5
            val cx = ((centerX / spanW) * 999.0).roundToInt().coerceIn(0, 999)
            val cy = ((centerY / spanH) * 999.0).roundToInt().coerceIn(0, 999)
            return ClippedBounds(cx = cx, cy = cy, area = area, visibleInViewport = true)
        }

        /** Detects password fields even on custom views that set `inputType` without toggling `isPassword`. */
        internal fun isPasswordInputType(inputType: Int): Boolean {
            val cls = inputType and INPUT_TYPE_MASK_CLASS
            val variation = inputType and INPUT_TYPE_MASK_VARIATION
            return when (cls) {
                INPUT_TYPE_CLASS_TEXT -> variation == INPUT_TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == INPUT_TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == INPUT_TYPE_TEXT_VARIATION_WEB_PASSWORD
                INPUT_TYPE_CLASS_NUMBER -> variation == INPUT_TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }

        /** Filters soft keyboard / IME packages (including domestic OEM keyboards without `inputmethod` in pkg). */
        internal fun isImePackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val low = pkg.lowercase()
            return low.contains("inputmethod") ||
                low.contains("iflytek") ||
                low.contains("xunfei") ||
                low.contains("sogou") ||
                low.contains("qqpinyin") ||
                low.contains("honeyboard") ||
                low.endsWith(".ime") ||
                low == "com.baidu.input" ||
                low.startsWith("com.baidu.input_") ||
                low == "com.tencent.wetype"
        }

        /** Multi-window Z-order priority: focused modal dialogs > active windows > higher layer overlays > base activity. */
        internal fun computeWindowPriority(
            isFocused: Boolean,
            isActive: Boolean,
            isApplication: Boolean,
            layer: Int,
        ): Int = (if (isFocused) 20_000 else 0) +
            (if (isActive) 10_000 else 0) +
            (if (isApplication) 5_000 else 0) +
            layer.coerceIn(0, 1_000) * 100
    }
}
