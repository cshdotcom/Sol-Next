// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Local to one acquisition or click. A rejected or interrupted click also consumes its permit. */
internal class CliDisplayScope(
    val displayId: Int,
    val pkg: String,
    val expanded: Boolean,
    private val inspect: ((UiSnapshot) -> Read)? = null,
    val timing: CliScreenActions.Timing? = null,
    val wake: CliFrameWake? = null,
    val expectedFocus: ai.sol.next.core.agent.FocusedInputSnapshot? = null,
    private val authorizeClick: (() -> Boolean)? = null,
) : AbstractCoroutineContextElement(Key) {
    private val taken = AtomicBoolean(false)

    enum class Read { BLOCKED, NATIVE, VISUAL }

    // The driver may complete a sparse native read with OCR in the same acquisition.
    // Never let a failed or rejected acquisition initiate another read.
    var read: Read? = null
        private set

    // The Android driver can add a pixel signature to the already inspected
    // tree. Snapshot the immutable node references so in-place list mutation
    // also invalidates the fast path.
    private var acceptedNative: UiSnapshot? = null

    fun sameNative(page: UiSnapshot): Boolean {
        val checked = acceptedNative ?: return false
        return read == Read.NATIVE && checked.snapshotId == page.snapshotId &&
            checked.displayId == page.displayId && checked.pkg == page.pkg && checked.activity == page.activity &&
            checked.widthPx == page.widthPx && checked.heightPx == page.heightPx &&
            checked.focusedInput == page.focusedInput && checked.ocrSummary == page.ocrSummary &&
            checked.elements == page.elements
    }

    /** A missing tree can use the visual path. An explicit refusal ends this acquisition. */
    fun blockRead(): Nothing? {
        read = Read.BLOCKED
        return null
    }

    fun acceptsTree(page: UiSnapshot?): Boolean =
        read != Read.BLOCKED && (page == null ||
            page.snapshotId > 0L && page.displayId == displayId && page.pkg == pkg)

    fun inspectNative(page: UiSnapshot): Read? {
        if (!acceptsTree(page)) {
            blockRead()
            return Read.BLOCKED
        }
        val classify = inspect ?: return null
        check(read == null)
        return classify(page).also {
            read = it
            if (it == Read.NATIVE) acceptedNative = page.copy(elements = page.elements.toList())
        }
    }

    fun accepts(isolated: Boolean, display: Int?, secure: Boolean): Boolean =
        read != Read.BLOCKED && isolated && displayId > 0 && displayId == display && !secure && pkg.isNotBlank()

    fun claimClick(): Boolean =
        taken.compareAndSet(false, true) && read != Read.BLOCKED && authorizeClick?.invoke() == true

    companion object Key : CoroutineContext.Key<CliDisplayScope>
}
