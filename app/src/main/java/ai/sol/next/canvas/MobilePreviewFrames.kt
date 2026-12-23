// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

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
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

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

/** One observer per mounted surface. Borrow the current bitmap only for the draw call. */
internal class MobilePreviewFrames(private val source: StateFlow<Bitmap?>) {
    private val updates = MobilePreviewUpdates()
    private var lastFrameRef: Bitmap? = null
    val dimensions get() = updates.dimensions

    init { publish(source.value) }

    private fun publish(frame: Bitmap?) {
        if (frame === lastFrameRef && frame != null && !frame.isRecycled) return
        lastFrameRef = frame
        if (frame == null || frame.isRecycled) updates.publish(0, 0)
        else updates.publish(frame.width, frame.height)
    }

    suspend fun collect(): Nothing = source.collect { publish(it) }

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
