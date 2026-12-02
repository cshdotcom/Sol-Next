/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Rect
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
    private var thread: HandlerThread? = null
    private var uiAutomation: UiAutomation? = null
    @Volatile
    private var connected = false
    @Volatile
    private var lastConnectAttemptMs = 0L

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
                if (connectWithFlags != null) {
                    connectWithFlags.invoke(ua, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                } else {
                    UiAutomation::class.java.getMethod("connect").invoke(ua)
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
                Log.w(TAG, "UiAutomationConnection init failed: ${it.message}")
                connected = false
            }.getOrNull()
        }
    }

    /**
     * Reads the live node tree on [displayId] directly via `UiAutomationConnection` and returns the
     * 16-column TSV expected by Rust v3.10 `SolNativeKernel.pruneUiTreeTsv()`, prefixed with
     * `#PKG=<packageName>\n`. Returns empty string if unavailable.
     */
    fun dumpUiTreeTsv(displayId: Int, width: Int, height: Int): String {
        val ua = ensureConnected() ?: return ""
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        return runCatching {
            val roots = allAppRootsOnDisplay(ua, displayId, maxRoots = 3)
            val primaryRoot = roots.firstOrNull() ?: return@runCatching ""
            val pkg = primaryRoot.packageName?.toString().orEmpty()
            val sb = StringBuilder(6144)
            sb.append("#PKG=").append(pkg).append('\n')
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            roots.forEach(queue::addLast)
            var seen = 0
            val rect = Rect()
            try {
                while (queue.isNotEmpty() && seen < 720) {
                    val node = queue.removeFirst()
                    seen++
                    try {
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
                        sb.append(cls).append('\t')
                            .append(txt).append('\t')
                            .append(desc).append('\t')
                            .append(hint).append('\t')
                            .append(viewId).append('\t')
                            .append(if (node.isClickable) '1' else '0').append('\t')
                            .append(if (node.isEditable) '1' else '0').append('\t')
                            .append(if (node.isCheckable) '1' else '0').append('\t')
                            .append(if (node.isChecked) '1' else '0').append('\t')
                            .append(if (node.isScrollable) '1' else '0').append('\t')
                            .append(if (node.isSelected) '1' else '0').append('\t')
                            .append(if (effectiveVisible) '1' else '0').append('\t')
                            .append(if (password) '1' else '0').append('\t')
                            .append(clipped.cx).append('\t')
                            .append(clipped.cy).append('\t')
                            .append(clipped.area).append('\n')
                        for (i in 0 until node.childCount) {
                            node.getChild(i)?.let(queue::addLast)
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
            sb.toString()
        }.onFailure {
            Log.w(TAG, "UiAutomation dump failed on display #$displayId: ${it.message}")
            if (it is IllegalStateException || it is SecurityException) {
                resetConnection()
            }
        }.getOrDefault("")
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
    fun performNodeAction(displayId: Int, query: String?, actionType: Int, textArg: String?): Int {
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
                            if (editor.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) 1 else 0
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
                resetConnection()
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
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach(queue::addLast)
        var seen = 0
        try {
            while (queue.isNotEmpty() && seen < 420) {
                val node = queue.removeFirst()
                seen++
                val isRoot = roots.any { it === node }
                var kept = false
                if (node.isVisibleToUser && node.isEnabled) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.contains(xPx, yPx)) {
                        val canDo = if (longClick) node.isLongClickable else node.isClickable
                        if (canDo) {
                            val area = rect.width().toLong() * rect.height().toLong()
                            if (area in 1L until bestArea) {
                                best?.let { old -> if (roots.none { it === old }) safeRecycle(old) }
                                best = node
                                bestArea = area
                                kept = true
                            }
                        }
                        for (i in 0 until node.childCount) {
                            node.getChild(i)?.let(queue::addLast)
                        }
                    }
                }
                if (!kept && !isRoot) safeRecycle(node)
            }
        } finally {
            while (queue.isNotEmpty()) {
                val rem = queue.removeFirst()
                if (rem !== best && roots.none { it === rem }) safeRecycle(rem)
            }
        }
        return best
    }

    private fun findFocusedOrUniqueEditableNode(
        roots: List<AccessibilityNodeInfo>,
        query: String?,
    ): AccessibilityNodeInfo? {
        for (r in roots) {
            val focused = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
            if (focused.isEditable && focused.isVisibleToUser && focused.isEnabled && !isPasswordNode(focused)) {
                return focused
            }
            if (focused !== r) safeRecycle(focused)
        }
        val cleanQuery = query?.trim().orEmpty()
        if (cleanQuery.isNotEmpty()) {
            roots.firstNotNullOfOrNull { findBestNode(it, cleanQuery, requireEditable = true) }?.let { return it }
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

    private fun resetConnection() {
        synchronized(lock) {
            resetConnectionUnlocked()
        }
    }

    private fun resetConnectionUnlocked() {
        connected = false
        val old = uiAutomation
        uiAutomation = null
        if (old != null) {
            runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(old) }
        }
        val oldThread = thread
        if (oldThread != null && !oldThread.isAlive) {
            thread = null
        }
    }

    fun destroy() {
        resetConnection()
        synchronized(lock) {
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
