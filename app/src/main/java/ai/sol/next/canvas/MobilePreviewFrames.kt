// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

// The first non-black copy can set ACTIVE before the upright preview is published.
// A pre-launch bitmap is never evidence of a successful launch.
internal fun missingChatPreview(state: DisplayContentState, hasBitmap: Boolean, directActive: Boolean = false): Boolean =
    !directActive && when (state) {
        DisplayContentState.AWAITING_FIRST_FRAME, DisplayContentState.FRAME_UNAVAILABLE -> true
        DisplayContentState.ACTIVE -> !hasBitmap
        else -> false
    }

/** Retry the existing refresh action only while this card is mounted and waiting.
 * Leave surface repair to the display watchdog. A late frame still removes the notice. */
internal suspend fun retryMissingChatPreview(waiting: () -> Boolean, refresh: () -> Unit): Boolean {
    for (pauseMs in longArrayOf(300L, 600L, 1_200L)) {
        delay(pauseMs)
        if (!waiting()) return false
        refresh()
    }
    delay(2_400L)
    return waiting()
}

/** A stale image can still have valid dimensions. Request pixels only, never replay input. */
internal class PipTouchRefresh(private val scope: CoroutineScope) {
    private var wake: Job? = null

    fun released(revision: () -> Long, refresh: () -> Unit) {
        wake?.cancel()
        val atRelease = revision()
        wake = scope.launch {
            for (delayMs in longArrayOf(100L, 320L)) {
                delay(delayMs)
                if (revision() != atRelease) break
                refresh()
            }
        }
    }
}

/** The layout observes dimensions only. A new frame of the same size only invalidates draw. */
internal class MobilePreviewUpdates {
    var dimensions by mutableStateOf(IntSize.Zero)
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun publish(width: Int, height: Int) {
        val size = if (width > 0 && height > 0) IntSize(width, height) else IntSize.Zero
        if (size != dimensions) dimensions = size
        revision++
    }
}

// The preview ring may publish A -> B -> A while Main is busy. Collecting the
// StateFlow on Main would suppress the last A even though its pixels changed.
// Only signal on the publishing thread. Never queue bitmaps or draw off Main.
internal suspend fun <T> StateFlow<T>.collectPreviewUpdates(present: (T) -> Unit) {
    map { Unit }.conflate().flowOn(Dispatchers.Unconfined).collect { present(value) }
}

/** One observer per mounted surface. Borrow the current bitmap only for the draw call. */
internal class MobilePreviewFrames(private val source: StateFlow<Bitmap?>) {
    private val updates = MobilePreviewUpdates()
    val dimensions get() = updates.dimensions
    // Both callbacks are on Main. Only the visible path can acknowledge a fresh frame.
    private var directRevision = 0L
    fun directPainted() { directRevision++ }
    fun revision(direct: Boolean) = if (direct) directRevision else updates.revision.toLong()

    init { publish(source.value) }

    private fun publish(frame: Bitmap?) {
        if (frame == null || frame.isRecycled) updates.publish(0, 0)
        else updates.publish(frame.width, frame.height)
    }

    suspend fun collect() = source.collectPreviewUpdates(::publish)

    @Composable
    fun painter(): Painter {
        val expected = dimensions
        return remember(this, expected) {
            object : Painter() {
                private var cachedBitmap: Bitmap? = null
                private var cachedImage: androidx.compose.ui.graphics.ImageBitmap? = null
                override val intrinsicSize = Size(expected.width.toFloat(), expected.height.toFloat())
                override fun DrawScope.onDraw() {
                    // Never draw a frame for the previous display geometry during rotation.
                    updates.revision
                    val frame = source.value ?: return
                    if (frame.isRecycled || frame.width != expected.width || frame.height != expected.height) return
                    val image = if (cachedBitmap === frame && cachedImage != null) {
                        cachedImage!!
                    } else {
                        val wrapped = runCatching { frame.asImageBitmap() }.getOrNull() ?: return
                        cachedBitmap = frame
                        cachedImage = wrapped
                        wrapped
                    }
                    drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                        filterQuality = FilterQuality.Low)
                }
            }
        }
    }
}

@Composable
internal fun rememberMobilePreviewFrames(source: StateFlow<Bitmap?>): MobilePreviewFrames {
    val frames = remember(source) { MobilePreviewFrames(source) }
    LaunchedEffect(frames) { frames.collect() }
    return frames
}
