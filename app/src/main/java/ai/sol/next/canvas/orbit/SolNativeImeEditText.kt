/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolBgShellService
import ai.sol.next.ui.theme.keepsKeyboard
import android.content.Context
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

/**
 * Universal Display-0 IME Focus & Third-Party Chinese IME Compatibility Helper.
 *
 * Engineered specifically for **Doubao IME (豆包输入法)**, **iFlytek IME (讯飞输入法)**,
 * WeType, Sogou, Baidu, Samsung Honeyboard, and Gboard while 1–4 Android VirtualDisplays run:
 *  1. Asynchronously restores `mTopFocusedDisplayId = 0` via `SolBgShellService.__sol_focus_display0__`
 *     so IMMS NEVER silently drops `showSoftInput` onto a `DISPLAY_IME_POLICY_HIDE` VirtualDisplay.
 *  2. Yields any active in-app `SolLiveVoiceEngine` mic hold when the user focuses a text input so
 *     Doubao IME & iFlytek IME voice-dictation buttons grab the microphone with zero AudioRecord conflict.
 *  3. Performs a single bounded 95ms `restartInput + showSoftInput` verification pass if the IME window
 *     did not yet become visible — eliminating the need to switch apps in Recents to summon the keyboard.
 */
internal object SolImeFocusHelper {
    private val lastFocusSnapMs = java.util.concurrent.atomic.AtomicLong(0L)

    fun ensureDisplay0ImeReady(
        app: SolNextApp?,
        editText: EditText,
        forceShowIme: Boolean = true,
    ) {
        if (!editText.isAttachedToWindow) return

        // 1. Yield Sol's own mic listener when the user taps a text field so Doubao / iFlytek voice typing never conflicts.
        runCatching {
            if (app?.liveVoice?.state?.value?.active == true) {
                app.liveVoice.stop()
            }
        }

        // 2. Restore Display 0 top focus asynchronously off Main if shell virtual screens are connected.
        if (app != null && app.bgHelper.connected.value) {
            val now = android.os.SystemClock.uptimeMillis()
            val prev = lastFocusSnapMs.get()
            if (now - prev >= 120L && lastFocusSnapMs.compareAndSet(prev, now)) {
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

        // 3. Single bounded fallback if Display 0 focus snapback just completed asynchronously (fixes Doubao/iFlytek cold pop).
        editText.postDelayed(
            {
                if (!editText.isAttachedToWindow || !editText.hasFocus()) return@postDelayed
                val imeVisible = runCatching {
                    ViewCompat.getRootWindowInsets(editText)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }.getOrDefault(false)
                if (!imeVisible) {
                    runCatching {
                        imm.restartInput(editText)
                        imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            },
            95L,
        )
    }
}

/**
 * Native Android `EditText` composable optimized for **Doubao IME (豆包输入法)**, **iFlytek IME (讯飞输入法)**,
 * Sogou, WeType, Baidu, and Gboard:
 * - Preserves live IME composing spans (`BaseInputConnection.getComposingSpanStart`) during recomposition
 *   so Pinyin candidate underlines and streaming voice dictation NEVER lose characters or jump cursors.
 * - Clears `IME_FLAG_NO_ENTER_ACTION` + enables `IME_FLAG_NO_EXTRACT_UI` so Send & Voice toolbars stay intact.
 * - Automatically wraps itself in `.keepsKeyboard()` and invokes [SolImeFocusHelper.ensureDisplay0ImeReady].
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
) {
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnSubmit by rememberUpdatedState(onSubmit)
    var editTextRef by remember { mutableStateOf<EditText?>(null) }
    val inkArgb = textColor.toArgb()
    val hintArgb = hintColor.toArgb()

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
            .heightIn(min = minHeight),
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
                    hint = placeholder
                    this.isSingleLine = singleLine
                    this.maxLines = maxLines
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    movementMethod = ArrowKeyMovementMethod.getInstance()
                    inputType = if (singleLine) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    }
                    imeOptions = imeAction or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setText(value)
                    if (value.isNotEmpty()) setSelection(value.length)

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
                            val txt = s?.toString().orEmpty()
                            latestOnValueChange(txt)
                        }
                    })
                    setOnEditorActionListener { _, actionId, event ->
                        val isEnter = event != null &&
                            event.keyCode == KeyEvent.KEYCODE_ENTER &&
                            event.action == KeyEvent.ACTION_DOWN &&
                            !event.isShiftPressed
                        if (actionId == EditorInfo.IME_ACTION_SEND ||
                            actionId == EditorInfo.IME_ACTION_DONE ||
                            actionId == EditorInfo.IME_ACTION_SEARCH ||
                            isEnter
                        ) {
                            latestOnSubmit()
                            true
                        } else {
                            false
                        }
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (keyCode == KeyEvent.KEYCODE_ENTER &&
                            event.action == KeyEvent.ACTION_DOWN &&
                            !event.isShiftPressed
                        ) {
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
                if (et.hint?.toString() != placeholder) et.hint = placeholder
                val editable = et.text
                // NEVER call setText() while Doubao / iFlytek IME has an active composing span!
                val isComposing = editable != null && BaseInputConnection.getComposingSpanStart(editable) != -1
                if (!isComposing && editable?.toString() != value) {
                    et.setText(value)
                    et.setSelection(value.length.coerceAtMost(et.text?.length ?: 0))
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
