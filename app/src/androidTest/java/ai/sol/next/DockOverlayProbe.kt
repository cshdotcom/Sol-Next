// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.canvas.*
import ai.sol.next.canvas.orbit.SolImeFocusHelper
import ai.sol.next.i18n.SolLabels
import android.app.Instrumentation
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.WindowManager.LayoutParams as LP
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Real overlay and editor, synthetic slot state. No login, network, worker or external app actions. */
internal fun Instrumentation.verifyDockOverlay(result: Bundle, systemIme: Boolean) {
    val app = targetContext.applicationContext as SolNextApp
    check(BuildConfig.DEBUG && Build.MODEL.startsWith("sdk_gphone") && Build.VERSION.SDK_INT >= 35)
    check(app.packageName == "ai.sol.next.aurora" && app.auth.account.value == null)
    check(Settings.canDrawOverlays(app)) { "Overlay permission required on isolated test host" }
    fun <T> ui(block: () -> T): T {
        val task = FutureTask<T> { block() }
        runOnMainSync(task)
        return task.get()
    }
    fun await(label: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 3000
        while (!ui(condition)) {
            check(SystemClock.uptimeMillis() < until) { "Timed out waiting for $label" }
            SystemClock.sleep(20)
        }
    }
    lateinit var window: MobileFloatView
    lateinit var wm: WindowManager
    val lp = LP(LP.WRAP_CONTENT, LP.WRAP_CONTENT, LP.TYPE_APPLICATION_OVERLAY,
        LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_SECURE or LP.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        setFitInsetsIgnoringVisibility(true)
        softInputMode = if (systemIme) LP.SOFT_INPUT_ADJUST_RESIZE else LP.SOFT_INPUT_STATE_ALWAYS_HIDDEN
    }
    val dock = DockPlacement()
    var state = DockState()
    val actions = mutableListOf<DockAction>()
    val calls = mutableListOf<Pair<DockMonitorAction, DockScreen>>()
    val opened = mutableListOf<DockScreen>()
    fun render(next: DockState) {
        state = next
        window.bind(next)
        val area = window.availableArea(wm)
        window.measureWithin(area)
        lp.width = window.measuredWidth
        lp.height = window.measuredHeight
        dock.layout(area, lp.width, lp.height, next.open, window.fullHeight)
        lp.x = dock.x
        lp.y = dock.y
        if (window.isAttachedToWindow) wm.updateViewLayout(window, lp) else wm.addView(window, lp)
    }
    fun drag(v: View, e: MotionEvent): Boolean {
        val slop = ViewConfiguration.get(v.context).scaledTouchSlop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> dock.begin(e.rawX, e.rawY, lp.x)
            MotionEvent.ACTION_MOVE -> if (dock.move(e.rawX, e.rawY, slop)) {
                lp.x = dock.x
                lp.y = dock.y
                wm.updateViewLayout(window, lp)
            }
            MotionEvent.ACTION_UP -> {
                dock.move(e.rawX, e.rawY, slop)
                when (dock.release()) {
                    DockPlacement.Release.CLICK -> v.performClick()
                    DockPlacement.Release.SNAP -> render(state)
                    DockPlacement.Release.IGNORE -> Unit
                }
            }
            MotionEvent.ACTION_CANCEL -> { dock.cancel(); render(state) }
        }
        return true
    }
    fun center(v: View): Pair<Float, Float> {
        val rect = Rect()
        check(v.isShown && v.getLocalVisibleRect(rect) && !rect.isEmpty)
        val origin = IntArray(2)
        v.getLocationOnScreen(origin)
        // TextView may center one line in a much wider internal scrolling layout.
        // Its own scroll offset belongs to the content, not to the window's hit rect.
        rect.offset(-v.scrollX, -v.scrollY)
        check(rect.intersect(0, 0, v.width, v.height))
        val x = origin[0] + rect.exactCenterX()
        val y = origin[1] + rect.exactCenterY()
        check(wm.currentWindowMetrics.bounds.contains(x.toInt(), y.toInt())) { "Target out of bounds" }
        return x to y
    }
    fun button(view: View, label: String): View? {
        if (!view.isShown) return null
        if (view is TextView && view.text.toString() == label && view.isClickable) return view
        if (view is ViewGroup) for (i in 0 until view.childCount)
            button(view.getChildAt(i), label)?.let { return it }
        return null
    }
    fun gesture(start: Pair<Float, Float>, end: Pair<Float, Float> = start, between: () -> Unit = {}) {
        // A View may already have a valid size while the compositor still routes
        // input to the launcher. Keep UID-targeted injection and wait for presentation.
        val committed = CountDownLatch(1)
        ui {
            check(window.isAttachedToWindow && window.isHardwareAccelerated)
            window.viewTreeObserver.registerFrameCommitCallback {
                window.postOnAnimation { committed.countDown() }
            }
            window.invalidate()
        }
        check(committed.await(3, TimeUnit.SECONDS)) { "Overlay frame did not commit" }
        waitForIdleSync()
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, point: Pair<Float, Float>) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.first, point.second, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { sendPointerSync(event) } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Overlay missed input at stage ${actions.size}/${calls.size} event=$action", e)
            } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, start)
        ui { Unit }
        if (end != start) send(MotionEvent.ACTION_MOVE, end)
        between()
        send(MotionEvent.ACTION_UP, end)
        waitForIdleSync()
    }
    var added = false
    try {
        ui {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val context = app.createDisplayContext(display).createWindowContext(LP.TYPE_APPLICATION_OVERLAY, null)
            wm = context.getSystemService(WindowManager::class.java)
            window = MobileFloatView(context, { action ->
                actions.add(action)
                when (action) {
                    DockAction.OPEN -> render(state.copy(open = true))
                    DockAction.INPUT -> {
                        lp.flags = lp.flags and LP.FLAG_NOT_FOCUSABLE.inv()
                        wm.updateViewLayout(window, lp)
                        if (window.input.requestFocus() && systemIme) {
                            SolImeFocusHelper.ensureDisplay0ImeReady(app, window.input)
                        }
                    }
                    else -> Unit
                }
            }, { opened.add(it) }, ::drag, {}).apply {
                onMonitor = { action, screen -> calls.add(action to screen) }
                input.showSoftInputOnFocus = systemIme
            }
            render(state)
            added = true
        }
        await("attached compact overlay") { window.isAttachedToWindow && window.width > 0 }
        val right = ui { center(window) }
        val left = ui { window.width * .65f to right.second + window.height }
        gesture(right, left)
        await("drag to left edge") { dock.x == 0 && center(window).first < right.first / 2 }
        check(ui { actions.isEmpty() && !state.open })
        result.putBoolean("dockDrag", true)
        gesture(ui { center(window) })
        await("open by tap") { window.input.isShown && window.input.width > 0 && !window.isLayoutRequested }
        check(ui { actions == listOf(DockAction.OPEN) })
        fun keyboardVisible() = wm.currentWindowMetrics.windowInsets.isVisible(WindowInsets.Type.ime())
        if (systemIme) check(ui { !keyboardVisible() })
        gesture(ui { center(window.input) })
        await("editor focus from one tap") { window.input.hasWindowFocus() && window.input.hasFocus() }
        if (systemIme) {
            await("software keyboard after a single tap") { keyboardVisible() }
            result.putBoolean("dockKeyboard", true)
        }
        ui {
            val info = EditorInfo()
            val connection = checkNotNull(window.input.onCreateInputConnection(info))
            check(info.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEND)
            check(info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0)
            check(connection.setComposingText("试", 1))
            check(connection.performEditorAction(EditorInfo.IME_ACTION_SEND))
            check(DockAction.SEND !in actions) { "sent an unfinished composition" }
            check(connection.commitText("试一下 input 123", 1))
            check(window.input.text.toString() == "试一下 input 123")
            check(connection.performEditorAction(EditorInfo.IME_ACTION_SEND))
        }
        await("one IME submission") { actions.count { it == DockAction.SEND } == 1 }
        result.putBoolean("dockInput", true)
        if (systemIme) {
            ui {
                SolImeFocusHelper.cancelPendingIme(window.input)
                window.input.windowInsetsController?.hide(WindowInsets.Type.ime())
            }
            await("software keyboard dismissed") { !keyboardVisible() }
            gesture(ui { center(window.input) })
            await("keyboard reopened on first tap") { keyboardVisible() && window.input.hasFocus() }
            result.putBoolean("dockReopened", true)
            return
        }
        val first = DockScreen("a", 12, 3, 1, "执行中", revision = 7, active = true, guidance = true)
        val second = first.copy(key = "b", display = 13, number = 2)
        fun select(screen: DockScreen) {
            render(state.copy(grid = true, monitor = screen, screens = listOf(first, second)))
        }
        fun enter(action: Int) = window.input.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
        ui {
            select(first)
            check(window.input.requestFocus()) { "Editor lost focus" }
            enter(KeyEvent.ACTION_DOWN)
            select(second)
            enter(KeyEvent.ACTION_UP)
            check(calls.isEmpty()) { "old Enter was delivered to another screen" }
            enter(KeyEvent.ACTION_DOWN)
            enter(KeyEvent.ACTION_UP)
            check(calls == listOf(DockMonitorAction.GUIDE to second)) { "Expected one guide to second, got ${calls.size}" }
        }
        result.putBoolean("dockEnter", true)
        fun take() = center(checkNotNull(button(window, SolLabels.show("接管"))))
        await("takeover control") { !window.isLayoutRequested && (button(window, SolLabels.show("接管"))?.width ?: 0) > 0 }
        gesture(ui { take() }) { ui { select(first) } }
        check(ui { calls.size == 1 && opened.isEmpty() }) { "press crossed a slot change" }
        await("updated controls") { !window.isLayoutRequested && (button(window, SolLabels.show("接管"))?.width ?: 0) > 0 }
        gesture(ui { take() })
        await("one takeover") { calls.size == 2 }
        check(ui { calls.last() == (DockMonitorAction.TAKE to first) && opened.isEmpty() &&
            actions.count { it == DockAction.SEND } == 1 })
        result.putBoolean("dockSlotFence", true)
    } finally {
        if (added) ui {
            if (systemIme) SolImeFocusHelper.cancelPendingIme(window.input)
            wm.removeViewImmediate(window)
        }
    }
}
