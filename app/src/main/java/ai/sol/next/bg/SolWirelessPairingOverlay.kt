// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.i18n.SolLabels
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Compact draggable floating `TYPE_APPLICATION_OVERLAY` pairing card shown over System Settings
 * during Wireless Debugging setup. Supports BOTH:
 * 1) Direct manual 6-digit pairing code entry (without leaving the Settings pairing dialog!)
 * 2) One-tap & automatic pairing-code recognition via [SolOsAccessibilityService.triggerImmediatePairingScan].
 */
internal class SolWirelessPairingOverlay(
    private val app: Context,
    private val scope: CoroutineScope,
    private val onSubmitCode: suspend (rawCode: String, portHint: Int?, generation: Long) -> Unit,
    private val onDismissRequested: () -> Unit,
) {
    companion object {
        const val WINDOW_TITLE = "codex-go-wireless-pairing"
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm: WindowManager? by lazy { app.getSystemService(WindowManager::class.java) }

    @Volatile
    private var attachedFlag: Boolean = false

    @Volatile
    private var inputFocusedFlag: Boolean = false

    @Volatile
    private var temporarilyHiddenFlag: Boolean = false

    fun isVisible(): Boolean = attachedFlag && !temporarilyHiddenFlag && activeGeneration != 0L

    fun isInputFocused(): Boolean = attachedFlag && !temporarilyHiddenFlag && inputFocusedFlag && activeGeneration != 0L

    /**
     * Temporarily hides or restores the overlay without terminating the active pairing ticket.
     * Enforces [generation] == [activeGeneration] on both caller and Main thread so a delayed
     * callback from an older session can never alter a replacement pairing session.
     */
    fun setTemporarilyHidden(generation: Long, hidden: Boolean) {
        if (generation == 0L || generation != activeGeneration) return
        if (temporarilyHiddenFlag == hidden) return
        temporarilyHiddenFlag = hidden
        main.post {
            if (generation != activeGeneration) return@post
            val view = root ?: return@post
            if (hidden) {
                setFocusableOverlay(false)
                view.visibility = View.GONE
            } else {
                view.visibility = View.VISIBLE
            }
        }
    }

    private var root: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private var titleView: TextView? = null
    private var statusView: TextView? = null
    private var codeInput: EditText? = null
    private var autoBtn: Button? = null
    private var pairBtn: Button? = null
    private var a11yHintBtn: TextView? = null

    @Volatile
    private var activeGeneration: Long = 0L

    @Volatile
    private var currentPort: Int? = null

    private var busyGuardJob: Job? = null

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        app.resources.displayMetrics,
    ).toInt()

    fun show(generation: Long, initialStatus: String, port: Int?) {
        if (!Settings.canDrawOverlays(app)) return
        activeGeneration = generation
        currentPort = port
        temporarilyHiddenFlag = false
        main.post {
            if (activeGeneration != generation) return@post
            if (root != null) {
                root?.visibility = View.VISIBLE
                updateUi(initialStatus, port, busy = false)
                return@post
            }
            attachOverlay(initialStatus, port)
        }
    }

    fun update(generation: Long, status: String, port: Int? = currentPort, busy: Boolean = false) {
        if (generation != activeGeneration) return
        if (port != null) currentPort = port
        if (!busy) {
            busyGuardJob?.cancel()
            busyGuardJob = null
        }
        main.post {
            if (activeGeneration != generation || root == null) return@post
            updateUi(status, currentPort, busy)
        }
    }

    fun dismiss() {
        activeGeneration = 0L
        currentPort = null
        temporarilyHiddenFlag = false
        busyGuardJob?.cancel()
        busyGuardJob = null
        main.post { detachOverlay() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlay(initialStatus: String, port: Int?) {
        val manager = wm ?: return
        if (!Settings.canDrawOverlays(app)) return
        detachOverlay()

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#F2141820"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#4458A6FF"))
        }
        val inputBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FF202632"))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#33FFFFFF"))
        }
        val primaryBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FF238636"))
            cornerRadius = dp(10).toFloat()
        }
        val autoBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FF1F6FEB"))
            cornerRadius = dp(10).toFloat()
        }

        val container = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(10).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // Draggable Header Row
        val header = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(app).apply {
            text = formatHeader(port)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(app).apply {
            text = "✕"
            contentDescription = SolLabels.show("关闭")
            setTextColor(Color.parseColor("#FF9BA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                dismiss()
                onDismissRequested()
            }
        }
        header.addView(title)
        header.addView(closeBtn)

        val status = TextView(app).apply {
            text = SolLabels.show(initialStatus)
            setTextColor(Color.parseColor("#FFD0D7DE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(6))
            maxLines = 2
        }

        // Input + Submit Row
        val inputRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val edit = EditText(app).apply {
            hint = SolLabels.show("输入6位配对码")
            setHintTextColor(Color.parseColor("#FF8B949E"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = inputBg
            setPadding(dp(10), dp(7), dp(10), dp(7))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(13))
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setFocusableOverlay(true)
                    v.requestFocus()
                    main.post {
                        runCatching {
                            val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitManualCode()
                    true
                } else false
            }
        }
        val pairButton = Button(app).apply {
            text = SolLabels.show("配对")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = primaryBtnBg
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { submitManualCode() }
        }
        inputRow.addView(edit)
        inputRow.addView(pairButton)

        // Auto-Recognize Action Row
        val actionRow = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, 0)
        }
        val autoButton = Button(app).apply {
            text = SolLabels.show("自动识别配对码")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = autoBtnBg
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { triggerAutoRecognize() }
        }
        actionRow.addView(autoButton)

        val a11yJump = TextView(app).apply {
            text = SolLabels.show("开启无障碍自动读码 ›").trimEnd(' ', '›', '‹') + " ›"
            setTextColor(Color.parseColor("#FF58A6FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(6), 0, 0)
            visibility = if (ai.sol.next.os.SolOsAccessibilityService.instance == null) View.VISIBLE else View.GONE
            setOnClickListener {
                setFocusableOverlay(false)
                runCatching {
                    app.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        }

        container.addView(header)
        container.addView(status)
        container.addView(inputRow)
        container.addView(actionRow)
        container.addView(a11yJump)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            dp(296),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            setTitle(WINDOW_TITLE)
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(44)
        }

        // Smooth header drag so user can move the card out of the way of the Settings pairing dialog
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        params.x = startX + dx
                        params.y = (startY + dy).coerceAtLeast(dp(12))
                        runCatching { manager.updateViewLayout(container, params) }
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            manager.addView(container, params)
            root = container
            attachedFlag = true
            lp = params
            titleView = title
            statusView = status
            codeInput = edit
            autoBtn = autoButton
            pairBtn = pairButton
            a11yHintBtn = a11yJump
        }
    }

    private fun setFocusableOverlay(focusable: Boolean) {
        inputFocusedFlag = focusable
        val view = root ?: return
        val params = lp ?: return
        val manager = wm ?: return
        val baseFlags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val nextFlags = if (focusable) {
            baseFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (nextFlags != params.flags) {
            params.flags = nextFlags
            runCatching { manager.updateViewLayout(view, params) }
        }
    }

    private fun formatHeader(port: Int?): String =
        if (port != null && port in 1..65535) "${SolLabels.show("无线调试配对")} · ${SolLabels.show("端口")} $port"
        else SolLabels.show("无线调试配对悬浮窗")

    private fun updateUi(statusText: String, port: Int?, busy: Boolean) {
        titleView?.text = formatHeader(port)
        statusView?.text = SolLabels.show(statusText)
        pairBtn?.isEnabled = !busy
        autoBtn?.isEnabled = !busy
        a11yHintBtn?.visibility = if (ai.sol.next.os.SolOsAccessibilityService.instance == null) View.VISIBLE else View.GONE
    }

    private fun scheduleBusyTimeoutGuard(generation: Long, timeoutMs: Long, message: String) {
        busyGuardJob?.cancel()
        busyGuardJob = scope.launch {
            delay(timeoutMs)
            if (activeGeneration == generation) {
                withContext(Dispatchers.Main) {
                    if (activeGeneration == generation && root != null && pairBtn?.isEnabled == false) {
                        updateUi(message, currentPort, busy = false)
                    }
                }
            }
        }
    }

    private fun submitManualCode() {
        val gen = activeGeneration
        if (gen == 0L) return
        val raw = codeInput?.text?.toString().orEmpty().trim()
        if (VirtualWirelessInput.reply(raw) == null) {
            setFocusableOverlay(false)
            statusView?.text = SolLabels.show("请输入 6 位数字配对码（或「配对码 端口」，如 123456 37891）")
            return
        }
        setFocusableOverlay(false)
        updateUi("正在提交配对码…", currentPort, busy = true)
        scheduleBusyTimeoutGuard(gen, 15_000L, "配对超时，请核对最新 6 位配对码后重试")
        scope.launch {
            try {
                onSubmitCode(raw, currentPort, gen)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (activeGeneration == gen) {
                    update(gen, "配对请求异常，请核对 6 位配对码后重试", currentPort, busy = false)
                }
            }
        }
    }

    private fun triggerAutoRecognize() {
        val gen = activeGeneration
        if (gen == 0L) return
        // Return window focus to the Settings dialog underneath before scanning!
        setFocusableOverlay(false)
        val a11y = ai.sol.next.os.SolOsAccessibilityService.instance
        if (a11y == null) {
            a11yHintBtn?.visibility = View.VISIBLE
            statusView?.text = SolLabels.show("无障碍服务未开启：请先点下方开启，或直接输入 6 位配对码")
            return
        }
        updateUi("正在自动识别当前配对码弹窗…", currentPort, busy = true)
        scope.launch(Dispatchers.IO) {
            val outcome = runCatching { a11y.triggerImmediatePairingScan(gen) }
                .getOrDefault(SolWirelessAdb.PairingScanOutcome.NOT_FOUND)
            withContext(Dispatchers.Main) {
                if (activeGeneration != gen) return@withContext
                when (outcome) {
                    SolWirelessAdb.PairingScanOutcome.PAIRING_STARTED -> {
                        updateUi("✓ 已自动识别配对码，正在配对连接…", currentPort, busy = true)
                        scheduleBusyTimeoutGuard(gen, 15_000L, "自动配对超时，请核对最新配对码后重试")
                    }
                    SolWirelessAdb.PairingScanOutcome.WAITING_FOR_PORT -> {
                        updateUi("✓ 已识别配对码，正在探测本机配对端口…", currentPort, busy = true)
                        scheduleBusyTimeoutGuard(gen, 5_000L, "未探测到配对端口，请重新打开系统配对码弹窗或输入「配对码 端口」")
                    }
                    SolWirelessAdb.PairingScanOutcome.ALREADY_IN_PROGRESS -> {
                        updateUi("已有配对任务正在执行，请稍候…", currentPort, busy = false)
                    }
                    SolWirelessAdb.PairingScanOutcome.ALREADY_TRIED -> {
                        updateUi("当前配对码已尝试过，请关闭并重新打开系统配对码弹窗获取新码", currentPort, busy = false)
                    }
                    SolWirelessAdb.PairingScanOutcome.NOT_FOUND -> {
                        updateUi("未检测到配对码弹窗，请点系统「使用配对码配对设备」后再点自动识别或手动输入", currentPort, busy = false)
                    }
                }
            }
        }
    }

    private fun detachOverlay() {
        attachedFlag = false
        inputFocusedFlag = false
        temporarilyHiddenFlag = false
        val view = root ?: return
        root = null
        lp = null
        titleView = null
        statusView = null
        codeInput = null
        autoBtn = null
        pairBtn = null
        a11yHintBtn = null
        runCatching { wm?.removeViewImmediate(view) }
    }
}
