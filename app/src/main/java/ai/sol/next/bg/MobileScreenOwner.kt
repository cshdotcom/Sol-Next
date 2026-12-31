// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

internal data class MobileScreenOwner(val account: String, val thread: String)

/** Guarded by the pool lock. A conversation survives a turn/model change, a frame ticket does not. */
internal class MobileScreenLease(private val changed: () -> Unit = {}) {
    private var holder: MobileScreenOwner? = null
    var lastUse = 0L
        private set

    fun current(now: Long, busy: Boolean, account: String?): MobileScreenOwner? {
        val owner = holder ?: return null
        if (owner.account != account || (!busy && now - lastUse >= IDLE_MS)) clear()
        return holder
    }

    fun available(owner: MobileScreenOwner?, now: Long, busy: Boolean, account: String?): Boolean {
        val previous = current(now, busy, account)
        return (owner == null || owner.account == account && owner.thread.isNotBlank()) &&
            (previous == null || previous == owner)
    }

    fun bind(owner: MobileScreenOwner?, now: Long, busy: Boolean, account: String?): Boolean {
        if (!available(owner, now, busy, account)) return false
        if (owner != null) {
            lastUse = now
            if (holder != owner) {
                holder = owner
                changed()
            }
        }
        return true
    }

    // Start the idle window after a long-running job without reviving a handed-off lease.
    fun finish(owner: MobileScreenOwner, now: Long, account: String?) {
        if (current(now, true, account) == owner) lastUse = now
    }

    fun clear() {
        if (holder == null) return
        holder = null
        changed()
    }

    companion object { const val IDLE_MS = 5 * 60_000L }
}
