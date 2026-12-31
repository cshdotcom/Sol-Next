// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

/**
 * The mic stays open during narration. An energy threshold cannot tell a person
 * from our own speaker. Pin the reference at speech onset, before ASR/network
 * delays, and also check the current output if playback changed mid-utterance.
 * Main owns transitions. The capture thread only reads immutable snapshots.
 */
internal class MobilePlaybackGuard {
    private class Output(val text: String, val until: Long)
    private class State(val token: Long, val playing: Boolean, val current: Output?, val previous: Output?)
    @Volatile private var state = State(0, false, null, null)
    val playing get() = state.playing

    class Capture(val generation: Long?, internal val text: String?, internal val previous: String?)

    fun start(text: String, now: Long): Long {
        val old = state
        state = State(old.token + 1, true, Output(text, Long.MAX_VALUE), old.current?.takeIf { now < it.until })
        return state.token
    }

    fun complete(token: Long, now: Long): Boolean {
        val old = state
        if (!old.playing || old.token != token) return false
        state = State(token, false, Output(checkNotNull(old.current).text, now + 3_000), old.previous)
        return true
    }

    // Invalidate first. Closing a reader can synchronously invoke its completion.
    fun interrupt(now: Long): Boolean {
        val old = state
        if (!old.playing) return false
        state = State(old.token, false, Output(checkNotNull(old.current).text, now + 4_000), old.previous)
        return true
    }

    fun capture(generation: Long?, now: Long): Capture {
        val snapshot = state
        return Capture(generation, snapshot.current?.takeIf { now < it.until }?.text,
            snapshot.previous?.takeIf { now < it.until }?.text)
    }

    fun ignore(text: String, partial: Boolean, onset: Capture?, now: Long): Boolean {
        val snapshot = state
        val current = snapshot.current?.takeIf { now < it.until }?.text
        val previous = snapshot.previous?.takeIf { now < it.until }?.text
        if (current == null && previous == null && onset?.text == null && onset?.previous == null) return false
        if (text.isBlank()) return true
        // A single unstable syllable cannot stop the speaker. A final short
        // command such as “停” is still evaluated immediately.
        if (partial && MobileVoiceRules.tentativePartial(text)) return true
        fun matches(reference: String?) = reference != null && MobileVoiceRules.echo(text, reference)
        return matches(current) || matches(previous) ||
            (onset?.text !== current && onset?.text !== previous && matches(onset?.text)) ||
            (onset?.previous !== current && onset?.previous !== previous && matches(onset?.previous))
    }
}
