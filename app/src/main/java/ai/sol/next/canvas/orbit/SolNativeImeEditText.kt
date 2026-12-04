/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgShellService
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.keepsKeyboard
import android.content.Context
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
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.WeakHashMap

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
    private val lastEnsureMsByView = WeakHashMap<EditText, Long>()
    private val pendingFallbackByView = WeakHashMap<EditText, Runnable>()
    private val detachListenerAttached = WeakHashMap<EditText, Boolean>()

    fun ensureDisplay0ImeReady(
        app: SolNextApp?,
        editText: EditText,
        forceShowIme: Boolean = true,
    ) {
        if (!editText.isAttachedToWindow) return

        val nowMs = SystemClock.uptimeMillis()
        synchronized(lock) {
            val prevTrigger = lastEnsureMsByView[editText] ?: 0L
            if (forceShowIme && nowMs - prevTrigger < 180L) {
                return
            }
            lastEnsureMsByView[editText] = nowMs
        }

        // 1. Yield Sol's own mic listener when the user taps a text field so Doubao / iFlytek voice typing never conflicts.
        runCatching {
            if (app?.liveVoice?.state?.value?.active == true) {
                app.liveVoice.stop()
            }
        }

        // 2. Restore Display 0 top focus asynchronously off Main if shell virtual screens are connected.
        if (app != null && app.bgHelper.connected.value) {
            val prev = lastFocusSnapMs.get()
            if (nowMs - prev >= 150L && lastFocusSnapMs.compareAndSet(prev, nowMs)) {
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.bgHelper.runShellCommand(SolBgShellService.INTERNAL_FOCUS_DISPLAY0_CMD) }
                }
            }
        }

        if (!forceShowIme) return

        val imm = editText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
        imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)

        // 3. Single bounded 220ms fallback (cancelling any prior pending runnable & detaching cleanly on view detach).
        val fallback = Runnable {
            synchronized(lock) { pendingFallbackByView.remove(editText) }
            if (!editText.isAttachedToWindow || !editText.hasFocus()) return@Runnable
            val imeVisible = runCatching {
                ViewCompat.getRootWindowInsets(editText)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }.getOrDefault(false)
            if (!imeVisible) {
                runCatching {
                    imm.restartInput(editText)
                    imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        synchronized(lock) {
            pendingFallbackByView.remove(editText)?.let { editText.removeCallbacks(it) }
            pendingFallbackByView[editText] = fallback
            if (detachListenerAttached[editText] != true) {
                detachListenerAttached[editText] = true
                editText.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        synchronized(lock) {
                            pendingFallbackByView.remove(editText)?.let { editText.removeCallbacks(it) }
                        }
                    }
                })
            }
        }
        editText.postDelayed(fallback, 220L)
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
