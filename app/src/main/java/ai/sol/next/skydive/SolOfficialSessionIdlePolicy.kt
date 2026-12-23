/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

internal object SolOfficialSessionIdlePolicy {
    const val IDLE_TIMEOUT_MS = 10 * 60_000L
    const val MIC_ACTIVITY_THRESHOLD = 0.02

    fun remainingMs(lastActivityAtMs: Long, nowMs: Long): Long =
        (IDLE_TIMEOUT_MS - (nowMs - lastActivityAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)

    fun isIdleExpired(lastActivityAtMs: Long, nowMs: Long): Boolean =
        remainingMs(lastActivityAtMs, nowMs) == 0L

    fun isActivity(type: String): Boolean = when (type) {
        "computer.commands", "computer.label.updated", "computer.safety.started", "computer.safety.finished",
        "input_audio_buffer.speech_started", "input_audio_buffer.speech_stopped",
        "output_audio_buffer.started", "output_audio_buffer.stopped", "response.audio.delta",
        "response.output_audio.delta", "response.audio_transcript.delta", "response.output_audio_transcript.delta" -> true
        else -> false
    }

    fun hasMicActivity(bands: DoubleArray): Boolean =
        bands.any { it.isFinite() && it >= MIC_ACTIVITY_THRESHOLD }
}
