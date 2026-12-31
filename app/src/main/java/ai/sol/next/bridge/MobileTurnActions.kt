// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.SupervisorJob

/**
 * One local app-server session, not one device. A steer keeps the same turn id:
 * retire its current generation and admit new work only after its user item arrives.
 * No raw thread ids, user messages or API credentials cross the host status pipe.
 */
internal class MobileTurnActions(val secret: String = UUID.randomUUID().toString()) {
    private val lock = Any()
    private val active = mutableMapOf<String, MutableSet<CompletableJob>>()
    private val stopped = linkedMapOf<String, Boolean>() // true = terminal interrupt
    private var closed = false

    internal fun key(thread: String, turn: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest("$secret:$thread:$turn".toByteArray())
        return buildString(64) {
            for (b in bytes) {
                append(HEX[(b.toInt() ushr 4) and 15])
                append(HEX[b.toInt() and 15])
            }
        }
    }

    inner class Lease internal constructor(private val key: String) : AutoCloseable {
        val job = SupervisorJob()
        // Only an explicit, terminal turn/interrupt may defer the downstream FIN.
        // A steer, logout or host teardown must not delay a genuine transport error.
        val userInterrupted: Boolean
            get() = job.isCancelled && synchronized(lock) { stopped[key] == true }
        override fun close() {
            synchronized(lock) {
                active[key]?.let { jobs ->
                    jobs.remove(job)
                    if (jobs.isEmpty()) active.remove(key)
                }
            }
            job.complete()
        }
    }

    fun claim(thread: String, turn: String): Lease {
        val key = key(thread, turn)
        val lease = Lease(key)
        synchronized(lock) {
            if (closed || key in stopped) lease.job.cancel()
            else active.getOrPut(key) { mutableSetOf() }.add(lease.job)
        }
        return lease
    }

    fun receive(line: String) {
        val m = EVENT.matchEntire(line) ?: return
        val (kind, key) = m.destructured
        val old = synchronized(lock) {
            if (closed) return
            if (kind == "resume") {
                if (stopped[key] == false) stopped.remove(key)
                return
            }
            stopped[key] = kind == "interrupt" || stopped[key] == true
            if (stopped.size > 1024) stopped.remove(stopped.keys.first())
            active.remove(key)?.toList().orEmpty()
        }
        // Cancellation handlers may re-enter the registry. Never call them under lock.
        old.forEach { it.cancel() }
    }

    fun close() {
        val old = synchronized(lock) {
            closed = true
            active.values.flatten().also { active.clear(); stopped.clear() }
        }
        old.forEach { it.cancel() }
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        private val EVENT = Regex("SOL_ACTION (steer|interrupt|resume) ([a-f0-9]{64})")
        const val CHANGED = "用户已调整或中断任务。先前的操作可能已经执行，结果尚未核实。请按最新要求先检查当前状态，勿重复提交。"
    }
}
