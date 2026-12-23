// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * One binding per job, guarded by the pool lock. Object identity matters even when Android
 * recycles a display number. A replacement is read-only until a fresh snapshot is accepted.
 */
internal class SlotDisplayBinding<D : Any>(initial: D) {
    var current: D? = initial
        private set
    var candidate: D? = null
        private set
    private var move: CompletableDeferred<Unit>? = null
    val moving get() = move != null
    val pendingMove: Deferred<Unit>? get() = move

    private fun signalMoved() {
        val signal = move
        move = null
        signal?.complete(Unit)
    }
    var failure: String? = null
        private set
    private var expectedPackage = ""
    private var actionStarted = false

    val pendingReason: String?
        get() = failure ?: if (moving || candidate != null) RECHECK else null

    fun markAction() {
        actionStarted = true
        if (candidate != null) interrupt(RECHECK)
    }

    fun begin(from: D): Boolean {
        if (current !== from) return false
        current = null
        move = CompletableDeferred()
        return true
    }

    fun interrupt(reason: String) {
        failure = failure ?: reason
        current = null
        candidate = null
        signalMoved()
    }

    fun moved(to: D, verifiedPackage: String) {
        if (!moving) return
        if (actionStarted || verifiedPackage.isBlank()) return interrupt(RECHECK)
        candidate = to
        expectedPackage = verifiedPackage
        signalMoved()
    }

    fun observe(display: D, pkg: String): Boolean {
        if (candidate !== display) return false
        if (pkg != expectedPackage) {
            interrupt(RECHECK)
            return false
        }
        candidate = null
        current = display
        return true
    }

    companion object {
        const val RECHECK = "虚拟屏已变化，先前操作结果待核对。已停止本次任务，未自动重试。"
        const val MOVE_TIMEOUT_MS = 6_000L
        const val MOVE_TIMEOUT = "虚拟屏重建超时，操作结果待核对。已停止任务，未重复操作。"
        const val FAILED = "虚拟屏重建未能核实原应用和画面。请检查该屏，未自动重试。"
        const val DISCONNECTED = "虚拟屏助手已断开，原任务结果待核对。重连后请先检查该屏。"

        fun verified(
            fromId: Int, toId: Int, evacuated: Boolean, originalPkg: String,
            foreground: String, freshFrame: Boolean, secure: Boolean,
        ) = fromId > 0 && toId > 0 && fromId != toId && evacuated &&
            originalPkg.isNotBlank() && foreground == originalPkg && freshFrame && !secure
    }
}

/** A live foreground supersedes a cached label. A matching launch in flight is always reserved. */
internal object SlotLaunchPolicy {
    private val adLabel = Regex("""(?:跳过广告|关闭广告|Skip Ad|Close Ad)(?:\s*\d{1,2}\s*[s秒]?)?""", RegexOption.IGNORE_CASE)

    fun isExplicitAdDismiss(label: String) = adLabel.matches(label.trim())

    fun occupied(pkg: String, pending: String, live: String, cached: String): Boolean =
        pkg.isNotBlank() && (pending.equals(pkg, true) || live.trim().ifEmpty { cached }.equals(pkg, true))

    fun confirmed(pkg: String, live: String, sameDisplay: Boolean, visible: Boolean): Boolean =
        sameDisplay && visible && pkg.isNotBlank() && live.trim().equals(pkg, true)

    fun canSkipWindowEvent(
        foreground: Boolean, active: Boolean, protected: Boolean, frameMs: Long, now: Long, maxAgeMs: Long,
    ): Boolean = foreground && active && !protected && frameMs > 0L && now - frameMs in 0L..maxAgeMs
}

/** Count only producer frames from the current launch. GPU and background slots
 * may publish no thumbnail even while their full-size surfaces are rendering. */
internal class SlotLaunchFrames(private val started: Long, private val alreadyOpen: Boolean, private val initialEpoch: Long) {
    private var sampledEpoch = Long.MIN_VALUE
    private var painted = false

    fun splashRemaining(now: Long): Long =
        if (alreadyOpen) 0L else (started + 200L - now).coerceAtLeast(0L)

    fun ready(
        now: Long, epoch: Long, frameTime: Long, active: Boolean, protected: Boolean,
        directGpu: Boolean, preview: (Long) -> Boolean?, full: () -> Boolean?,
    ): Boolean {
        if (protected || !active || frameTime <= 0L || now < frameTime) return false
        if (!alreadyOpen && (splashRemaining(now) > 0L || frameTime < started || epoch <= initialEpoch)) return false
        if (sampledEpoch != epoch) {
            val fromRing = if (directGpu) null else preview(if (alreadyOpen) 0L else started)
            val visible = fromRing ?: full() ?: return false
            sampledEpoch = epoch
            painted = visible
        }
        return painted
    }
}
