/*
 * Copyright (c) 2026 codex go (codex go) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.auth.ModelServiceUnavailable
import ai.sol.next.canvas.MobileVoiceRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal object SkydiveVoiceRecoveryPolicy {
    enum class VisionRetry { STOP, SAME_REQUEST, WITHOUT_IMAGE }

    fun visionRetry(error: Exception, hasImage: Boolean, dispatched: Boolean, current: Boolean): VisionRetry {
        if (!current || dispatched || error !is ModelServiceUnavailable) return VisionRetry.STOP
        return when {
            error.transientStream -> VisionRetry.SAME_REQUEST
            hasImage && error.rejectedPayload -> VisionRetry.WITHOUT_IMAGE
            else -> VisionRetry.STOP
        }
    }

    const val IDLE_TIMEOUT_MS = 10 * 60_000L
    const val ZERO_READ_RETRY_LIMIT = 3

    enum class RecorderReadAction { ACCEPT, RETRY, REOPEN }

    fun recorderReadAction(readResult: Int, consecutiveZeroReads: Int): RecorderReadAction = when {
        readResult > 0 -> RecorderReadAction.ACCEPT
        readResult == 0 && consecutiveZeroReads < ZERO_READ_RETRY_LIMIT -> RecorderReadAction.RETRY
        else -> RecorderReadAction.REOPEN
    }

    fun recorderRetryDelayMs(failures: Int): Long {
        val exponent = (failures - 1).coerceIn(0, 4)
        return (150L shl exponent).coerceAtMost(2_400L)
    }

    fun ttsWatchdogDelayMs(characters: Int): Long =
        (characters.coerceAtLeast(0) * 260L + 1_500L).coerceAtLeast(2_800L).coerceAtMost(90_000L)

    fun shouldBargeIn(peakAbs: Int, rms: Double): Boolean =
        peakAbs >= 5_200 || (peakAbs >= 2_600 && rms >= 1_200.0)

    fun bargeInRequiredFrames(headsetActive: Boolean, aecAvailable: Boolean): Int = when {
        headsetActive -> 2
        aecAvailable -> 3
        else -> 4
    }

    fun shouldBargeIn(
        peakAbs: Int, rms: Double, ambientRms: Double, headsetActive: Boolean, aecAvailable: Boolean,
    ): Boolean {
        // Require both sustained energy and a peak. A single digital click is not speech.
        val floor = ambientRms.coerceAtLeast(0.0)
        return when {
            headsetActive -> peakAbs >= 520 && rms >= maxOf(190.0, floor * 1.8)
            aecAvailable -> peakAbs >= 1_350 && rms >= maxOf(490.0, floor * 2.45)
            else -> peakAbs >= 2_600 && rms >= maxOf(1_100.0, floor * 3.2)
        }
    }

    fun postTtsMicGateMs(headsetActive: Boolean, aecAvailable: Boolean): Long = when {
        headsetActive -> 0L
        aecAvailable -> 220L
        else -> 420L
    }

    fun postTtsEchoFilterMs(headsetActive: Boolean): Long = if (headsetActive) 0L else 1_800L

    // ASR may finish well after the acoustic tail or during the next narration.
    // Keep two immutable string references per bounded clip, never audio or a log.
    class Overlap(val captureId: Long) {
        private var first = ""
        private var last = ""
        val heardPlayback: Boolean get() = first.isNotEmpty()

        fun observe(playback: String) {
            if (playback.isEmpty()) return
            if (first.isEmpty()) first = playback
            last = playback
        }

        fun echo(raw: String, corrected: String, current: String): Boolean {
            fun matches(text: String) = text.isNotEmpty() && (MobileVoiceRules.echo(raw, text) ||
                (raw != corrected && MobileVoiceRules.echo(corrected, text)))
            return matches(first) || (last !== first && matches(last)) ||
                (current !== first && current !== last && matches(current))
        }
    }

    // A loud speaker candidate pauses new input without cancelling a task on
    // microphone energy alone. A previous clip must not clear a later one.
    class SpeakerChecks {
        private val pending = mutableSetOf<Overlap>()
        @Synchronized fun hold(clip: Overlap) { pending.add(clip) }
        private val revision = MutableStateFlow(0L)
        @Synchronized fun release(clip: Overlap) {
            if (pending.remove(clip)) revision.value++
        }
        @Synchronized fun invalidate() {
            pending.clear()
            revision.value++
        }
        @Synchronized fun waiting(captureId: Long) = pending.any { it.captureId == captureId }

        // Read the revision before checking pending so a release between
        // the check and the subscription cannot be missed.
        suspend fun awaitQuiet(captureId: Long, current: () -> Boolean): Boolean {
            if (!waiting(captureId)) return current()
            return withTimeoutOrNull(40_000L) {
                while (true) {
                    val seen = revision.value
                    if (!current()) return@withTimeoutOrNull false
                    if (!waiting(captureId)) break
                    revision.first { it != seen }
                }
                current()
            } == true
        }
    }
}
