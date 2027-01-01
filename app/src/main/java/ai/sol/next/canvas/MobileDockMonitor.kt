// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SlotPreviewPolicy
import ai.sol.next.bg.SolDisplayGeometry.RenderAndInputViewport
import ai.sol.next.bg.SolDualDisplayDriver.PreviewSource
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.i18n.SolLabels
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal enum class DockMonitorAction { WATCH, BACK, TAKE, STOP, GUIDE }

private fun DockScreen.sameOwner(other: DockScreen) =
    key == other.key && display == other.display && revision == other.revision && manual == other.manual

/** Commands, voice leases and folded controls stay pinned to the exact generation. */
internal fun DockScreen.sameTarget(other: DockScreen) = sameOwner(other) && generation == other.generation

internal fun DockState.currentMonitor(): DockScreen? {
    val selected = (if (liveVoice.active) liveVoice.target else monitor) ?: return null
    if (!showScreenPicker || !grid || sharing || working) return null
    return screens.firstOrNull(selected::sameTarget)
}

/**
 * An active preview increments its epoch on first frame, display state and rotation.
 * Only a still-mounted read-only view may follow that change. The actual frame flow is
 * unique per VirtualDisplay even when Android recycles a display number. Never use
 * this fallback to authenticate an old click, microphone session or steering request.
 */
internal fun DockState.resolveMountedPreview(
    mounted: DockScreen?,
    frames: StateFlow<*>?,
    sourceFor: (DockScreen) -> StateFlow<*>?,
): DockScreen? {
    currentMonitor()?.let { return it }
    if (!showScreenPicker || !grid || sharing || working) return null
    val old = monitor ?: return null
    if (liveVoice.active) {
        // The voice lease may publish its refreshed epoch after the mounted view. Do
        // not return to a previous monitor while another voice target is pending.
        val assigned = liveVoice.target ?: return null
        if (!old.sameOwner(assigned) || assigned.shielded || assigned.generation > old.generation) return null
    }
    if (frames == null || mounted == null || !old.sameTarget(mounted) ||
        old.display <= 0 || mounted.shielded || old.shielded) return null
    val next = screens.singleOrNull { it.key == old.key } ?: return null
    if (next.generation < old.generation || !old.sameOwner(next) || next.shielded) return null
    // Voice status (e.g. mute) can redraw between the frame and the voice owner's
    // next callback. The same mounted epoch was already checked against this source.
    if (next.generation == old.generation) return next
    return next.takeIf { sourceFor(it) === frames }
}

internal fun DockScreen.canRender(slot: SlotView?) =
    slot != null && owns(slot) && slot.contentReady && !slot.isSecureProtected && !shielded

internal fun SlotView.acceptsDockFrame(viewport: RenderAndInputViewport?, width: Int, height: Int): Boolean =
    (viewport == null || (viewport.logicalWidth == frameWidth && viewport.logicalHeight == frameHeight &&
        viewport.inputWidth == inputWidth && viewport.inputHeight == inputHeight)) &&
        SlotPreviewPolicy.matches(width, height, frameWidth, frameHeight)

internal fun DockScreen?.acceptsDockPress(down: DockScreen?): Boolean =
    this != null && down != null && sameTarget(down) && active == down.active &&
        shielded == down.shielded && waiting == down.waiting

/** Read-only display. The in-app virtual phone is the only surface that may forward touch. */
internal class DockLiveView(context: Context) : View(context) {
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = resources.displayMetrics.density * 11f
        textAlign = Paint.Align.CENTER
    }
    private val dest = RectF()
    private var job: Job? = null
    private var target: DockScreen? = null
    private var pressedTarget: DockScreen? = null
    private var source: PreviewSource? = null
    private var pool: SolMultiVirtualScreenPool? = null
    private var allowed: (() -> Boolean)? = null

    fun resolveMonitor(state: DockState, pool: SolMultiVirtualScreenPool): DockScreen? =
        state.resolveMountedPreview(target, source?.frames.takeIf { job?.isActive == true && this.pool === pool }) {
            val slot = pool.snapshot.value.slots.firstOrNull(it::owns)
            if (slot == null || slot.isSecureProtected) null else pool.pipSource(slot)?.frames
        }

    private fun cancelPress() {
        pressedTarget = null
        cancelPendingInputEvents() // Includes a performClick posted by ACTION_UP before a rebind.
        isPressed = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> pressedTarget = target
            MotionEvent.ACTION_CANCEL -> pressedTarget = null
            else -> if (!target.acceptsDockPress(pressedTarget)) {
                cancelPress()
                return true
            }
        }
        return super.onTouchEvent(event).also {
            if (event.actionMasked == MotionEvent.ACTION_UP) pressedTarget = null
        }
    }

    override fun performClick(): Boolean {
        // Accessibility clicks do not carry DOWN. Validate again at invocation.
        val selected = target ?: return false
        if (allowed?.invoke() != true || pool?.snapshot?.value?.slots?.any(selected::owns) != true) return false
        return super.performClick()
    }

    fun clear() {
        if (target == null && job == null) return
        cancelPress()
        job?.cancel()
        job = null
        target = null
        source = null
        pool = null
        allowed = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    fun watch(scope: CoroutineScope, pool: SolMultiVirtualScreenPool, selected: DockScreen, allowed: () -> Boolean) {
        val old = target
        if (old != null && !selected.acceptsDockPress(old)) cancelPress()
        if (old != null && selected.sameTarget(old) && old.shielded == selected.shielded &&
            this.pool === pool && job?.isActive == true) {
            target = selected
            this.allowed = allowed
            return
        }
        val slot = pool.snapshot.value.slots.firstOrNull(selected::owns)
        val next = if (selected.shielded || slot == null || slot.isSecureProtected) null else pool.pipSource(slot)
        // Reusing a matching observer avoids dropping and re-requesting frame demand at rotation.
        val reuse = next != null && this.pool === pool && source?.frames === next.frames &&
            job?.isActive == true && old != null && old.sameOwner(selected)
        if (!reuse) clear()
        target = selected
        this.pool = pool
        this.allowed = allowed
        source = next
        invalidate()
        if (reuse || next == null) return
        val demand = pool.slotLiveFramesFlow(selected.key) ?: return
        // The source and wall demand are acquired independently. Reject a display
        // that was replaced between them before mounting any demand for its slot.
        if (slot == null || pool.pipSource(slot)?.frames !== next.frames) return
        // One collector requests the chosen screen, without taking PiP focus. The frame
        // callback is already on Main so invalidate directly into the upcoming traversal.
        job = scope.launch(Dispatchers.Main.immediate) {
            launch { next.content.collect { invalidate() } }
            launch { next.viewport.collect { invalidate() } }
            launch { next.directActive.collect { invalidate() } }
            demand.collectPreviewUpdates { invalidate() }
        }
    }

    private fun paintFrame(canvas: Canvas): Boolean {
        val selected = target ?: return false
        val preview = source ?: return false
        val slot = pool?.snapshot?.value?.slots?.firstOrNull(selected::matches) ?: return false
        if (job?.isActive != true || !selected.canRender(slot) || allowed?.invoke() != true ||
            !SlotPreviewPolicy.ready(preview.content.value) || preview.directActive.value) return false
        val bitmap = preview.frames.value ?: return false
        if (bitmap.isRecycled || !slot.acceptsDockFrame(preview.viewport.value, bitmap.width, bitmap.height)) return false
        val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val left = (width - bitmap.width * scale) / 2
        val top = (height - bitmap.height * scale) / 2
        dest.set(left, top, width - left, height - top)
        canvas.drawBitmap(bitmap, null, dest, image)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xff141922.toInt())
        if (!paintFrame(canvas)) {
            val text = SolLabels.show(if (target?.shielded == true) "系统保护" else "暂无画面")
            canvas.drawText(text, width * .5f, height * .5f - (label.ascent() + label.descent()) * .5f, label)
        }
    }
}

internal fun DockState.currentTracked(): DockScreen? {
    val previous = tracked ?: return null
    if (open || needsStop || !previous.active) return null
    return screens.firstOrNull { it.active && previous.sameTarget(it) }
}

/** Rebind a folded indicator after rotation without accepting input from the old panel. */
internal fun DockState.resolveFolded(
    frames: StateFlow<*>?, sourceFor: (DockScreen) -> StateFlow<*>?,
): DockScreen? {
    currentTracked()?.let { return it }
    val old = tracked ?: return null
    if (frames == null || open || needsStop || !old.active || old.shielded) return null
    val next = screens.singleOrNull { it.key == old.key } ?: return null
    return next.takeIf { it.active && !it.shielded && old.sameOwner(it) &&
        it.generation > old.generation && sourceFor(it) === frames }
}

internal fun DockScreen.canStop(slot: SlotView): Boolean =
    active && owns(slot) && slot.taskActive && (slot.status == "running" || slot.humanTakeover)
