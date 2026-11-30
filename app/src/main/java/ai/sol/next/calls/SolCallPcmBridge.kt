/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.calls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Bidirectional 16 kHz capture -> 24 kHz playback PCM16 LE mono pipe bridge. */
internal class SolCallPcmBridge(
    private val capture: InputStream,
    private val playback: OutputStream,
    private val interruptPlayback: suspend () -> Boolean,
    private val onForceClosePipes: () -> Unit = {},
) {
    suspend fun run(
        session: CallRealtimeSession,
        greeting: String,
        counters: CallMediaCounters?,
        onTranscript: (String, String) -> Unit,
        onFinalTranscript: (String, String) -> Unit = { _, _ -> },
        playedOutputFrames: suspend () -> Long = { 0L },
        awaitFarewellDrain: suspend (CallFarewellFence) -> Boolean = { false },
        commitFarewell: () -> Boolean = { false },
        sendDtmf: suspend (String) -> CallDtmfResult = { CallDtmfResult.rejected("unavailable", it.length) },
    ): Unit = coroutineScope {
        val playbackQueue = CallPlaybackQueue()
        val writerLock = Mutex()
        val assistantText = StringBuilder()
        val farewell = CallFarewellPlayback()
        val finished = CompletableDeferred<Unit>()
        var toolJob: Job? = null
        var farewellWaiter: Job? = null

        fun cancelFarewellWaiter() {
            farewellWaiter?.cancel()
            farewellWaiter = null
        }

        fun checkFarewell() {
            if (toolJob?.isActive == true) return
            val fence = farewell.takeFence() ?: return
            farewellWaiter = launch {
                if (awaitFarewellDrain(fence)) {
                    currentCoroutineContext().ensureActive()
                    if (commitFarewell()) finished.complete(Unit)
                }
            }
        }

        fun flushAssistantText(completed: Boolean = false) {
            if (assistantText.isNotBlank()) {
                val text = assistantText.toString()
                onTranscript("assistant", text)
                if (completed) onFinalTranscript("assistant", text)
            }
            assistantText.clear()
        }

        val output = launch(Dispatchers.IO) {
            val pcm = ByteArray(CallPlaybackQueue.WRITE_BYTES)
            while (true) {
                val block = playbackQueue.take(pcm) ?: break
                try {
                    writerLock.withLock {
                        if (playbackQueue.isCurrent(block)) {
                            callPipeIo { playback.write(pcm, 0, block.byteCount) }
                            counters?.outputWritten(block.byteCount)
                        }
                    }
                } finally {
                    playbackQueue.release(block)
                }
            }
        }

        try {
            if (!session.setMuted(false) || (greeting.isNotBlank() && !session.sendGreeting(greeting))) {
                throw CallMediaFailure("语音服务未接受本次通话的开场白")
            }
            val input = launch(Dispatchers.IO) {
                val inputPacer = CallInputPacer(session.inputChunkBytes, session.inputSampleRate)
                val frame = ByteArray(session.inputChunkBytes)
                var position = 0
                while (true) {
                    val count = callPipeIo { capture.read(frame, position, frame.size - position) }
                    if (count < 0) throw CallMediaFailure("运营商音频输入已断开")
                    if (count == 0) continue
                    position += count
                    if (position == frame.size) {
                        if (!inputPacer.send { session.sendPcm16(frame) }) {
                            throw CallMediaFailure("语音服务音频输入已中断")
                        }
                        counters?.inputAccepted(frame)
                        position = 0
                    }
                }
            }

            val eventReader = launch {
                try {
                    session.events.collect { event ->
                        counters?.eventReceived(event)
                        when (event) {
                            is VolcRealtimeEvent.Audio -> {
                                val queuedBytes = playbackQueue.offer(event.pcm)
                                if (queuedBytes == null) {
                                    counters?.outputRejected()
                                    throw CallMediaFailure("通话待播音频积压超过安全上限，已交还系统")
                                }
                                cancelFarewellWaiter()
                                farewell.audio(event.pcm.size)
                                counters?.outputQueued(queuedBytes)
                            }
                            VolcRealtimeEvent.UserSpeaking, VolcRealtimeEvent.AssistantInterrupted -> {
                                cancelFarewellWaiter()
                                farewell.cancelCandidate()
                                if (farewell.hasPlaybackSinceFlush) {
                                    playbackQueue.invalidate()
                                    val truncation = session.playbackTruncation?.takeIf { it.hasAudio }
                                    val heardFrames = if (truncation != null) playedOutputFrames() else 0L
                                    val cleared = interruptPlayback() && withTimeoutOrNull(750) {
                                        writerLock.withLock { interruptPlayback() }
                                    } == true
                                    if (!cleared) throw CallMediaFailure("通话音频无法及时停止，已交还系统")
                                    farewell.afterPairedFlush()
                                    if (truncation?.interrupt(heardFrames) == false) {
                                        throw CallMediaFailure("无法同步已播放的电话音频，已交还系统")
                                    }
                                }
                                flushAssistantText()
                            }
                            is VolcRealtimeEvent.UserTranscript -> {
                                if (event.isCurrentTurn) cancelFarewellWaiter()
                                if (event.isFinal) {
                                    if (event.isCurrentTurn) {
                                        farewell.callerFinal(event.text, event.isCompleteFinal && !event.hasUnresolvedPriorTurn)
                                    }
                                    onTranscript("caller", event.text)
                                    onFinalTranscript("caller", event.text)
                                } else if (event.isCurrentTurn) {
                                    farewell.cancelCandidate()
                                }
                            }
                            VolcRealtimeEvent.AssistantAudioStarted -> {
                                cancelFarewellWaiter()
                                farewell.audioStarted()
                            }
                            VolcRealtimeEvent.AssistantAudioEnded -> {
                                farewell.audioEnded()
                                checkFarewell()
                            }
                            is VolcRealtimeEvent.AssistantTranscript -> {
                                val room = SolCallHistory.MAX_LINE_LENGTH - assistantText.length
                                if (room > 0) assistantText.append(event.delta.take(room))
                            }
                            VolcRealtimeEvent.AssistantTextEnded -> {
                                farewell.assistantFinal(assistantText.toString())
                                flushAssistantText(completed = true)
                                checkFarewell()
                            }
                            is VolcRealtimeEvent.FunctionCall -> {
                                cancelFarewellWaiter()
                                farewell.cancelCandidate()
                                val digits = event.arguments["digits"]?.jsonPrimitive?.content.orEmpty()
                                fun reply(result: CallDtmfResult) {
                                    if (!session.sendToolResult(
                                            event.callId,
                                            buildJsonObject {
                                                put("status", result.status)
                                                put("sent_digits", result.sentDigits)
                                                put("requested_digits", result.requestedDigits)
                                                put("remote_confirmed", false)
                                                put("next", "Wait for the next phone prompt; never retry uncertain or partial input automatically.")
                                            },
                                        )
                                    ) {
                                        throw CallMediaFailure("电话按键结果无法回传，已交还系统")
                                    }
                                }
                                if (event.name != "send_dtmf" || digits.isEmpty() || digits.length > 32 ||
                                    digits.any { it !in "0123456789*#" }
                                ) {
                                    reply(CallDtmfResult.rejected("invalid_digits"))
                                } else if (toolJob?.isActive == true) {
                                    reply(CallDtmfResult.rejected("busy", digits.length))
                                } else {
                                    toolJob = launch {
                                        val result = try {
                                            sendDtmf(digits)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            CallDtmfResult.rejected("execution_uncertain", digits.length)
                                        }
                                        reply(result)
                                        farewell.cancelCandidate()
                                    }
                                }
                            }
                            is VolcRealtimeEvent.Failed -> throw event.error
                            VolcRealtimeEvent.Closed -> throw CallMediaFailure("实时语音会话已结束，电话由系统处理")
                            else -> Unit
                        }
                    }
                    throw CallMediaFailure("实时语音连接已断开，电话由系统处理")
                } finally {
                    input.cancel()
                    flushAssistantText()
                }
            }
            try {
                finished.await()
                eventReader.cancelAndJoin()
            } finally {
                cancelFarewellWaiter()
                toolJob?.cancel()
                eventReader.cancel()
            }
        } finally {
            playbackQueue.close()
            output.cancel()
            runCatching { onForceClosePipes() }
            runCatching { capture.close() }
            runCatching { playback.close() }
        }
    }
}

internal class CallPlaybackQueue(capacityBytes: Int = MAX_PENDING_BYTES) {
    data class Block(val generation: Int, val byteCount: Int)

    private val lock = Any()
    private val pcm = ByteArray(capacityBytes)
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var head = 0
    private var pending = 0
    private var writing = 0
    @Volatile private var generation = 0
    private var closed = false

    init {
        require(capacityBytes > 0 && capacityBytes % 2 == 0)
    }

    fun offer(bytes: ByteArray): Int? = synchronized(lock) {
        if (closed || bytes.size % 2 != 0 || bytes.size > pcm.size - pending - writing) return null
        if (bytes.isEmpty()) return pending + writing
        val tail = (head + pending) % pcm.size
        val first = minOf(pcm.size - tail, bytes.size)
        bytes.copyInto(pcm, tail, 0, first)
        if (first < bytes.size) bytes.copyInto(pcm, 0, first)
        pending += bytes.size
        signal.trySend(Unit)
        pending + writing
    }

    suspend fun take(into: ByteArray): Block? {
        require(into.isNotEmpty() && into.size % 2 == 0)
        while (true) {
            synchronized(lock) {
                if (closed) return null
                check(writing == 0)
                if (pending > 0) {
                    val count = minOf(pending, into.size, WRITE_BYTES)
                    val first = minOf(pcm.size - head, count)
                    pcm.copyInto(into, 0, head, head + first)
                    if (first < count) pcm.copyInto(into, first, 0, count - first)
                    head = (head + count) % pcm.size
                    pending -= count
                    writing = count
                    return Block(generation, count)
                }
            }
            if (signal.receiveCatching().isClosed) return null
        }
    }

    fun isCurrent(block: Block): Boolean = generation == block.generation

    fun release(block: Block) = synchronized(lock) {
        if (isCurrent(block)) writing = 0
    }

    fun invalidate() = synchronized(lock) {
        generation++
        head = 0
        pending = 0
        writing = 0
    }

    fun close() = synchronized(lock) {
        closed = true
        invalidate()
        signal.close()
        Unit
    }

    companion object {
        private const val BYTES_PER_SECOND = VolcRealtimeClient.OUTPUT_SAMPLE_RATE * 2
        const val WRITE_BYTES = BYTES_PER_SECOND / 50
        const val MAX_PENDING_BYTES = BYTES_PER_SECOND * 20
    }
}

internal suspend inline fun <T> callPipeIo(crossinline action: () -> T): T {
    val context = currentCoroutineContext()
    context.ensureActive()
    val value = try {
        runInterruptible { action() }
    } catch (closed: IOException) {
        context.ensureActive()
        throw closed
    }
    context.ensureActive()
    return value
}

internal class CallMediaFailure(message: String) : Exception(message)
