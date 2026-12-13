package ai.sol.next.canvas.orbit

/** Each tile or focused canvas owns its own binding, even for an identical display and epoch. */
internal class WallPreviewTicket(
    val slotId: String,
    val displayId: Int,
    val epoch: Long,
    val generation: Long = 0,
) {
    fun accepts(current: WallPreviewTicket, slot: String, display: Int, previewEpoch: Long): Boolean =
        current === this && slotId == slot && displayId == display && epoch == previewEpoch

    fun reconnect(current: WallPreviewTicket, slot: String, display: Int, previewEpoch: Long,
                  secure: Boolean, physical: Boolean): WallPreviewTicket? {
        if (secure || !physical || !accepts(current, slot, display, previewEpoch)) return null
        return WallPreviewTicket(slotId, displayId, epoch, generation + 1)
    }
}

internal enum class WallPreviewMode { WAITING, GPU, BITMAP }

internal fun WallFrameGate.presentationMode(
    gpuActive: Boolean?, contentReady: Boolean, bitmapPresented: Boolean,
): WallPreviewMode = when {
    showTexture(gpuActive, contentReady) -> WallPreviewMode.GPU
    contentReady && bitmapPresented -> WallPreviewMode.BITMAP
    else -> WallPreviewMode.WAITING
}
