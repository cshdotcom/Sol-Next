/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgShellService
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.keepsKeyboard
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.ArrowKeyMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.WeakHashMap

/** One input target owns keyboard recovery. A later tap, including on the same
 * view after cancellation, must never re-enable an earlier asynchronous retry. */
internal class PendingImeRequest<T : Any> {
    private var owner: java.lang.ref.WeakReference<T>? = null
    private var tappedAt = 0L
    private var requestedAt = 0L

    fun begin(view: T, now: Long, force: Boolean): (() -> Boolean)? {
        tappedAt = now
        if (force && owner?.get() === view && now - requestedAt < 120L) return null
        requestedAt = now
        val request = java.lang.ref.WeakReference(view)
        owner = request
        return { owner === request }
    }

    fun cancel(view: T) {
        if (owner?.get() === view) owner = null
    }

    fun recover(now: Long): T? = owner?.get()?.takeIf { now - tappedAt in 0L..2_500L }
}

/**
 * Universal Display-0 IME Focus & Third-Party Chinese IME Compatibility Helper.
 *
 * Engineered specifically for **Doubao IME (豆包输入法)**, **iFlytek IME (讯飞输入法)**,
 * WeType, Sogou, Baidu, Samsung Honeyboard, and Gboard while 1–4 Android VirtualDisplays run:
 *  1. Deduplicates back-to-back `onFocusChange` + `onClick` invocations via per-view timestamps.
 *  2. Asynchronously restores `mTopFocusedDisplayId = 0` via `SolBgShellService.__sol_focus_display0__`
 *     so IMMS NEVER silently drops `showSoftInput` onto a `DISPLAY_IME_POLICY_HIDE` VirtualDisplay.
 *  3. Yields any active in-app `SolLiveVoiceEngine` mic hold when the user focuses a text input so
 *     Doubao IME & iFlytek IME voice-dictation buttons grab the microphone with zero AudioRecord conflict.
 *  4. Schedules a single bounded 220ms `restartInput + showSoftInput` verification pass, cleanly cancelled
 *     on view detach so no leaked Runnables or stale IME restarts ever fire.
 */
internal object SolImeFocusHelper {
    private val lastFocusSnapMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val lock = Any()
    private val pendingIme = PendingImeRequest<View>() // Main looper, including shell completion callbacks.
    private val pendingFallbacksByView = WeakHashMap<View, List<Runnable>>()
    private val detachListenerAttached = WeakHashMap<View, Boolean>()

    fun cancelPendingIme(view: View) {
        pendingIme.cancel(view)
        synchronized(lock) {
            pendingFallbacksByView.remove(view)?.forEach { view.removeCallbacks(it) }
        }
    }

    /**
     * Immediately snaps WindowManager's `mTopFocusedDisplayId` back to Display 0 asynchronously
     * (off Main thread) and activates `SolBgShellService`'s user-input grace window so
     * concurrent VirtualDisplay operations never silently drop `showSoftInput` on Display 0.
     */
    fun snapDisplay0TopFocusAsync(
        app: SolNextApp?,
        throttleMs: Long = 80L,
        onCompleteOnMain: (() -> Unit)? = null,
    ) {
        if (app == null || !app.bgHelper.connected.value) return
        val nowMs = SystemClock.uptimeMillis()
        val prev = lastFocusSnapMs.get()
        if (nowMs - prev >= throttleMs && lastFocusSnapMs.compareAndSet(prev, nowMs)) {
            app.appScope.launch(Dispatchers.IO) {
                runCatching { app.bgHelper.runShellCommand(SolBgShellService.INTERNAL_FOCUS_DISPLAY0_CMD) }
                if (onCompleteOnMain != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        onCompleteOnMain()
                    }
                }
            }
        } else if (onCompleteOnMain != null) {
            onCompleteOnMain()
        }
    }

    /** Called by `SolCanvasActivity.onWindowFocusChanged(true)` to recover WebView IME after a VD focus bounce. */
    fun recoverPendingWebImeOnWindowFocus(app: SolNextApp?) {
        val view = pendingIme.recover(SystemClock.uptimeMillis())?.takeIf { it.isAttachedToWindow } ?: return
        val imeVisible = isImeVisible(view)
        if (imeVisible) return
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (!view.hasFocus()) view.requestFocus()
        requestImeShowCompat(view, imm, restartFirst = true)
    }

    /** A non-focusable overlay can join the IME session one traversal after the tap. */
    fun onDockWindowFocused(view: EditText) {
        if (pendingIme.recover(SystemClock.uptimeMillis()) !== view) return
        view.post {
            if (pendingIme.recover(SystemClock.uptimeMillis()) !== view || !view.isAttachedToWindow ||
                !view.hasWindowFocus() || !view.hasFocus() || !view.isShown || isImeVisible(view)) return@post
            val imm = view.context.getSystemService(InputMethodManager::class.java) ?: return@post
            requestImeShowCompat(view, imm, restartFirst = false)
        }
    }

    internal fun isImeVisible(view: View): Boolean = runCatching {
        ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    }.getOrDefault(false)

    private fun findHostActivity(context: Context?): Activity? {
        var cur = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private fun requestImeShowCompat(view: View, imm: InputMethodManager, restartFirst: Boolean) {
        if (restartFirst) {
            runCatching { imm.restartInput(view) }
        }
        val shown = runCatching { imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT) }.getOrDefault(false)
        if (!shown) {
            runCatching { imm.showSoftInput(view, 0) }
            runCatching {
                findHostActivity(view.context)?.window?.let { win ->
                    WindowCompat.getInsetsController(win, view).show(WindowInsetsCompat.Type.ime())
                }
            }
        }
    }

    fun ensureDisplay0ImeReady(
        app: SolNextApp?,
        editText: EditText,
        forceShowIme: Boolean = true,
    ) = ensureDisplay0ImeReadyForView(app, editText, forceShowIme)

    /**
     * Universal Display-0 IME focus + recovery helper for ANY input-capable view (`EditText`,
     * `WebView` composer, etc.) while 1–4 background VirtualDisplays are actively executing tasks.
     */
    fun ensureDisplay0ImeReadyForView(
        app: SolNextApp?,
        targetView: View,
        forceShowIme: Boolean = true,
    ) {
        if (!targetView.isAttachedToWindow) return

        val current = pendingIme.begin(targetView, SystemClock.uptimeMillis(), forceShowIme) ?: return

        // 1. Yield Sol's own mic listener when the user taps a text field so Doubao / iFlytek voice typing never conflicts.
        runCatching {
            if (app?.liveVoice?.state?.value?.active == true) {
                app.liveVoice.stop()
            }
        }

        val imm = targetView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

        // 2. Restore Display 0 top focus asynchronously off Main & arm the user-input grace window.
        //    Once the shell focus snap completes (~2-5ms), immediately re-attempt showSoftInput if
        //    the IME hasn't surfaced yet (crucial when a VirtualDisplay held mTopFocusedDisplayId).
        snapDisplay0TopFocusAsync(
            app = app,
            throttleMs = 50L,
            onCompleteOnMain = if (forceShowIme && imm != null) {
                {
                    if (current() && targetView.isAttachedToWindow && !isImeVisible(targetView)) {
                        if (!targetView.hasFocus()) targetView.requestFocus()
                        requestImeShowCompat(targetView, imm, restartFirst = false)
                    }
                }
            } else null,
        )

        if (!forceShowIme || imm == null) return

        val isWebView = targetView is android.webkit.WebView
        if (!targetView.isFocusable) targetView.isFocusable = true
        if (!targetView.isFocusableInTouchMode) targetView.isFocusableInTouchMode = true
        if (!targetView.hasFocus()) {
            targetView.requestFocus()
        }
        requestImeShowCompat(targetView, imm, restartFirst = false)

        // 3. Bounded verification retry: if the initial showSoftInput was dropped by Android 16's
        //    HIDE_DISPLAY_IME_POLICY_HIDE (leaving serverVisible=false while clientVisible=true!),
        //    only THEN run `imm.restartInput(targetView)` + `showSoftInput` to re-bind a fresh
        //    InputConnection on Display 0. When the keyboard opened cleanly, `isImeVisible` is true
        //    and this never triggers (zero Doubao / Gboard flicker).
        val retryDelays = if (isWebView) longArrayOf(160L, 380L) else longArrayOf(160L, 340L)
        fun makeFallback(isLast: Boolean): Runnable = Runnable {
            if (!current() || !targetView.isAttachedToWindow) return@Runnable
            if (isImeVisible(targetView)) return@Runnable
            if (!targetView.hasFocus()) {
                targetView.requestFocus()
            }
            if (!targetView.hasFocus()) return@Runnable
            // The keyboard is local. Missing wireless debugging must not suppress
            // the recovery callback. Don't restart an active composing session.
            val recover = {
                if (current() && targetView.isAttachedToWindow && targetView.hasWindowFocus() &&
                    targetView.hasFocus() && targetView.isShown && !isImeVisible(targetView)) {
                    val composing = targetView is EditText &&
                        BaseInputConnection.getComposingSpanStart(targetView.text) >= 0
                    requestImeShowCompat(targetView, imm, restartFirst = !composing)
                }
            }
            if (app?.bgHelper?.connected?.value == true) snapDisplay0TopFocusAsync(app, 40L, recover)
            else recover()
            if (isLast) {
                synchronized(lock) { pendingFallbacksByView.remove(targetView) }
            }
        }
        val passes = retryDelays.mapIndexed { idx, delayMs ->
            delayMs to makeFallback(isLast = idx == retryDelays.lastIndex)
        }
        synchronized(lock) {
            pendingFallbacksByView.remove(targetView)?.forEach { targetView.removeCallbacks(it) }
            pendingFallbacksByView[targetView] = passes.map { it.second }
            if (detachListenerAttached[targetView] != true) {
                detachListenerAttached[targetView] = true
                targetView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) = cancelPendingIme(v)
                })
            }
        }
        passes.forEach { (delayMs, runnable) -> targetView.postDelayed(runnable, delayMs) }
    }

    /** Applies a crisp theme-accent cursor drawable & selection highlight visible in both light & dark modes. */
    fun applyCursorAndHighlightColor(editText: EditText, accentArgb: Int) {
        editText.highlightColor = (accentArgb and 0x00FFFFFF) or 0x44000000
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val widthPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    2f,
                    editText.resources.displayMetrics,
                ).toInt().coerceAtLeast(2)
                val drawable = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setSize(widthPx, -1)
                    setColor(accentArgb)
                }
                editText.textCursorDrawable = drawable
            }
        }
    }

    /** Clears an EditText cleanly, calling `imm.restartInput()` ONLY if an active CJK composing span was cleared. */
    fun clearEditTextSafely(editText: EditText) {
        val editable = editText.text
        val hadComposing = editable != null && BaseInputConnection.getComposingSpanStart(editable) != -1
        editable?.clear()
        editText.scrollTo(0, 0)
        if (hadComposing && editText.isAttachedToWindow) {
            val imm = editText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            runCatching { imm?.restartInput(editText) }
        }
    }
}

private class NativeImeSyncState(
    var lastDispatchedText: String = "",
    var lastCursorArgb: Int = 0,
    var suppressingWatcher: Boolean = false,
)

/**
 * Native Android `EditText` composable optimized for **Doubao IME (豆包输入法)**, **iFlytek IME (讯飞输入法)**,
 * Sogou, WeType, Baidu, and Gboard:
 * - Sets `inputType` FIRST and then `isSingleLine`/`minLines`/`maxLines`/`movementMethod`/`imeOptions` AFTER
 *   so AOSP `TextView.setInputType()` never resets multiline constraints.
 * - Preserves live IME composing spans during recomposition and tracks `lastDispatchedText` so rapid keystrokes
 *   are never overwritten, while programmatic clears (`value.isEmpty()`) always flush active Pinyin composition.
 * - Never hijacks soft-keyboard Enter newlines on multiline inputs (`singleLine = false`).
 */
@Composable
internal fun SolNativeImeEditText(
    app: SolNextApp?,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    textColor: Color,
    hintColor: Color,
    textSizeSp: Float = 13.5f,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 4,
    imeAction: Int = EditorInfo.IME_ACTION_SEND,
    focusRequestToken: Int = 0,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 32.dp,
    maxHeight: Dp = if (singleLine) 56.dp else 140.dp,
    cursorColor: Color = SolTheme.colors.accent,
) {
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnSubmit by rememberUpdatedState(onSubmit)
    val latestSingleLine by rememberUpdatedState(singleLine)
    var editTextRef by remember { mutableStateOf<EditText?>(null) }
    val syncState = remember { NativeImeSyncState(lastDispatchedText = value) }
    val inkArgb = textColor.toArgb()
    val hintArgb = hintColor.toArgb()
    val cursorArgb = cursorColor.toArgb()

    LaunchedEffect(focusRequestToken, editTextRef) {
        if (focusRequestToken > 0) {
            val et = editTextRef ?: return@LaunchedEffect
            et.post {
                if (et.isAttachedToWindow) {
                    SolImeFocusHelper.ensureDisplay0ImeReady(app, et, forceShowIme = true)
                }
            }
        }
    }

    Box(
        modifier = modifier
            .keepsKeyboard()
            .heightIn(min = minHeight, max = maxHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        AndroidView(
            factory = { ctx ->
                object : EditText(ctx) {
                    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                        val ic = super.onCreateInputConnection(outAttrs)
                        outAttrs.imeOptions = (outAttrs.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv()) or
                            EditorInfo.IME_FLAG_NO_EXTRACT_UI
                        return ic
                    }
                }.apply {
                    background = null
                    setPadding(0, 4, 0, 4)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                    setTextColor(inkArgb)
                    setHintTextColor(hintArgb)
                    SolImeFocusHelper.applyCursorAndHighlightColor(this, cursorArgb)
                    syncState.lastCursorArgb = cursorArgb
                    hint = placeholder
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    // AOSP order: set inputType FIRST, then singleLine/minLines/maxLines/movementMethod/imeOptions!
                    inputType = if (singleLine) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    }
                    this.isSingleLine = singleLine
                    if (!singleLine) {
                        minLines = 1
                        isVerticalScrollBarEnabled = true
                    }
                    this.maxLines = maxLines
                    movementMethod = ArrowKeyMovementMethod.getInstance()
                    imeOptions = imeAction or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    isFocusable = true
                    isFocusableInTouchMode = true
                    syncState.suppressingWatcher = true
                    setText(value)
                    if (value.isNotEmpty()) setSelection(value.length)
                    syncState.lastDispatchedText = value
                    syncState.suppressingWatcher = false

                    setOnFocusChangeListener { v, hasFocus ->
                        if (hasFocus && v is EditText) {
                            SolImeFocusHelper.ensureDisplay0ImeReady(app, v, forceShowIme = true)
                        }
                    }
                    setOnClickListener { v ->
                        if (v is EditText) {
                            SolImeFocusHelper.ensureDisplay0ImeReady(app, v, forceShowIme = true)
                        }
                    }
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            if (syncState.suppressingWatcher) return
                            val txt = s?.toString().orEmpty()
                            syncState.lastDispatchedText = txt
                            latestOnValueChange(txt)
                        }
                    })
                    setOnEditorActionListener { _, actionId, event ->
                        val explicitImeAction = actionId == EditorInfo.IME_ACTION_SEND ||
                            actionId == EditorInfo.IME_ACTION_DONE ||
                            actionId == EditorInfo.IME_ACTION_SEARCH
                        val singleLineEnter = latestSingleLine &&
                            event != null &&
                            event.keyCode == KeyEvent.KEYCODE_ENTER &&
                            event.action == KeyEvent.ACTION_DOWN &&
                            !event.isShiftPressed
                        if (explicitImeAction || singleLineEnter) {
                            latestOnSubmit()
                            true
                        } else {
                            false
                        }
                    }
                    setOnKeyListener { _, keyCode, event ->
                        val isEnterDown = keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                        if (isEnterDown && ((latestSingleLine && !event.isShiftPressed) || (!latestSingleLine && event.isCtrlPressed))) {
                            latestOnSubmit()
                            true
                        } else {
                            false
                        }
                    }
                    editTextRef = this
                }
            },
            update = { et ->
                editTextRef = et
                if (et.currentTextColor != inkArgb) et.setTextColor(inkArgb)
                if (et.currentHintTextColor != hintArgb) et.setHintTextColor(hintArgb)
                if (syncState.lastCursorArgb != cursorArgb) {
                    SolImeFocusHelper.applyCursorAndHighlightColor(et, cursorArgb)
                    syncState.lastCursorArgb = cursorArgb
                }
                if (et.hint?.toString() != placeholder) et.hint = placeholder
                val editable = et.text
                val currentText = editable?.toString().orEmpty()
                if (value.isEmpty() && currentText.isNotEmpty()) {
                    // Always honor programmatic clear even mid-Pinyin composition!
                    syncState.suppressingWatcher = true
                    SolImeFocusHelper.clearEditTextSafely(et)
                    syncState.lastDispatchedText = ""
                    syncState.suppressingWatcher = false
                } else if (value != syncState.lastDispatchedText && currentText != value) {
                    val isComposing = editable != null && BaseInputConnection.getComposingSpanStart(editable) != -1
                    if (!isComposing) {
                        syncState.suppressingWatcher = true
                        et.setText(value)
                        et.setSelection(value.length.coerceAtMost(et.text?.length ?: 0))
                        syncState.lastDispatchedText = value
                        syncState.suppressingWatcher = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
