/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

/** Pure policy for treating WebRTC DISCONNECTED as transient before ending a live session. */
internal object SolPeerConnectionRecovery {
    const val DISCONNECTED_GRACE_MS = 5_000L

    enum class Decision { KEEP, START_GRACE, CLEAR_GRACE, RECONNECT, FAIL }

    fun onState(state: String, gracePending: Boolean): Decision = when (state) {
        "CONNECTED" -> if (gracePending) Decision.CLEAR_GRACE else Decision.KEEP
        "DISCONNECTED" -> if (gracePending) Decision.KEEP else Decision.START_GRACE
        "FAILED", "CLOSED" -> if (gracePending) Decision.KEEP else Decision.FAIL
        else -> Decision.KEEP
    }

    fun onGraceExpired(state: String, reconnectAttempted: Boolean = false): Decision = when {
        state == "CONNECTED" -> Decision.CLEAR_GRACE
        state in recoverable && !reconnectAttempted -> Decision.RECONNECT
        else -> Decision.FAIL
    }

    // Once the SCTP channel has closed, CONNECTED only describes the media transport.
    fun effectiveState(state: String, channelFailed: Boolean): String =
        if (channelFailed) "CLOSED" else state

    private val recoverable = setOf("DISCONNECTED", "CONNECTING", "FAILED", "CLOSED")

    fun canAttemptReconnect(
        state: String,
        reconnectAttempted: Boolean,
        virtualScreen: Boolean,
        slotAlive: Boolean,
        humanTakenOver: Boolean,
    ): Boolean = state in recoverable &&
        !reconnectAttempted && virtualScreen && slotAlive && !humanTakenOver
}
