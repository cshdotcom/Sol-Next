/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.canvas.orbit

/**
 * Preview ownership is local to one TextureView, whereas GPU attachment is a display-wide signal.
 * A grid tile may still be releasing its surface when the focused view starts rendering.
 * The token is the actual Surface instance. Late callbacks from a replaced surface are inert.
 */
internal class WallFrameGate private constructor(
    val owner: Any?,
    private val painted: Boolean,
    val bitmapOnly: Boolean,
) {
    constructor() : this(null, false, false)

    fun attached(surface: Any): WallFrameGate =
        if (bitmapOnly) this else WallFrameGate(surface, false, false)

    fun updated(surface: Any): WallFrameGate =
        if (surface !== owner || painted) this else WallFrameGate(owner, true, false)

    fun resized(surface: Any): WallFrameGate =
        if (surface !== owner || !painted) this else WallFrameGate(owner, false, false)

    fun detached(surface: Any): WallFrameGate =
        if (surface !== owner) this else WallFrameGate()

    fun fallback(): WallFrameGate = if (bitmapOnly) this else WallFrameGate(null, false, true)

    fun showTexture(displayActive: Boolean?, contentReady: Boolean): Boolean =
        contentReady && painted && owner != null && displayActive != false

    fun allowInput(displayActive: Boolean?, contentReady: Boolean, bitmapPresented: Boolean): Boolean =
        contentReady && (showTexture(displayActive, true) ||
            (bitmapOnly && displayActive != true && bitmapPresented))

    companion object {
        // A single, bounded wait for a real first presentation. A static page needs no periodic repaint.
        const val FIRST_PAINT_TIMEOUT_MS = 1_500L
    }
}
