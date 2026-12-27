// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * A state ID in text proves only that a tree was requested. For a canvas with no readable
 * nodes, the caller must also have received the image. Print a one-use reference on the
 * outgoing copy only, never on the actual display, in the tree, or in the logs.
 */
internal class SkydiveScreenGuard {
    private data class Frame(val state: String, val code: String)
    private val frames = ConcurrentHashMap<Int, Frame>()
    private val random = SecureRandom()

    fun invalidate(displayId: Int) { frames.remove(displayId) }

    fun issue(displayId: Int, state: String): String {
        require(displayId > 0 && state.isNotBlank())
        val code = (100000 + random.nextInt(900000)).toString()
        frames[displayId] = Frame(state, code)
        return code
    }

    fun admit(
        displayId: Int, observed: NocaObservationLedger.Observation?, livePkg: String,
        liveWindow: String, width: Int, height: Int, grid: ByteArray?, active: Boolean,
        allowImage: Boolean, frameCode: String, ocrTarget: Boolean,
    ): Boolean {
        val frame = frames.remove(displayId)
        if (!active || displayId <= 0 || observed == null || observed.displayId != displayId ||
            livePkg.isBlank() || observed.pkg != livePkg || observed.windowSig != liveWindow ||
            width != observed.width || height != observed.height ||
            observed.lumaGrid?.size != SkydiveFrameGrid.GRID_SIZE || grid?.size != SkydiveFrameGrid.GRID_SIZE ||
            SkydiveFrameGrid.gridDiff(observed.lumaGrid, grid) != 0) return false
        return ocrTarget || (allowImage && frame != null && frame.state == observed.stateId &&
            frame.code == frameCode && grid.any { it != grid[0] })
    }

    companion object {
        val guardedOps = setOf("tap", "double_tap", "long_press", "type_text", "scroll", "swipe", "pinch", "path_drag", "press")
        const val EMPTY = "empty screen tree. Never guess coordinates or use system capture. Only act on a clearly visible target in the current image with its frame_code. If unavailable, use read_screen once, then request user takeover."
    }
}
