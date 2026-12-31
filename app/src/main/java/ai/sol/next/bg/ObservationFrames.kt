package ai.sol.next.bg

/** Scoped to one display instance. IDs can outlive the surface they referred to.
 * Only a private, undecorated capture may be transferred here. A crop gets a
 * separate copy so asynchronous OCR can finish after invalidation. */
internal class ObservationFrames<T : Any>(private val release: (T) -> Unit) {
    private var state = ""
    private var origin = 0L
    private var pixels = 0L
    private var retained: T? = null
    private var verifiedEpoch = 0L

    @Synchronized fun clear() {
        state = ""
        origin = 0
        pixels = 0
        val old = retained
        retained = null
        verifiedEpoch = 0L
        if (old != null) release(old)
    }

    @Synchronized fun bind(id: String, epoch: Long, hash: Long) {
        clear()
        if (id.isBlank() || epoch <= 0) return
        state = id
        origin = epoch
        pixels = hash
    }

    @Synchronized fun matches(id: String, epoch: Long, hash: Long): Boolean {
        if (state.isEmpty() || id != state || epoch < origin) return false
        // Identical redraws are common. No hash means only the original frame is verifiable.
        return if (pixels == 0L) epoch == origin && hash == 0L else hash == pixels
    }

    /** A true return transfers ownership. A late or duplicate writer keeps its own image. */
    @Synchronized fun retain(id: String, epoch: Long, hash: Long, image: T, capturedEpoch: Long = 0L): Boolean {
        if (retained != null || !matches(id, epoch, hash)) return false
        retained = image
        verifiedEpoch = capturedEpoch.takeIf { it == epoch } ?: 0L
        return true
    }

    /** Never hold the observation lock across a live capture. Only the exact
     * capture epoch can skip the patch comparison, not an equal screen hash. */
    fun sameTarget(
        id: String, epoch: Long, hash: Long, valid: () -> Boolean,
        patch: (T) -> IntArray?, live: () -> IntArray?,
    ): Boolean {
        if (!valid()) return false
        val reference = synchronized(this) {
            if (!matches(id, epoch, hash)) return false
            val original = retained ?: return false
            if (epoch == verifiedEpoch) null else patch(original) ?: return false
        }
        if (reference != null && (reference.isEmpty() || !reference.contentEquals(live()))) return false
        return valid() && matches(id, epoch, hash)
    }

    @Synchronized fun copy(id: String, epoch: Long, hash: Long, duplicate: (T) -> T?): T? {
        if (!matches(id, epoch, hash)) return null
        return retained?.let(duplicate)
    }
}
