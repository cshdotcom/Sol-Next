/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.bg

import ai.sol.next.core.graph.Assignment

/** One coordinator owns the queue. Provisioning a display never consumes a task. */
internal class BatchDispatch(
    private val jobs: List<Assignment>,
    private val status: (Int) -> String?,
) {
    private val waiting = jobs.indices.toMutableSet()
    val pending: Set<Int> get() = waiting

    fun admit(index: Int) {
        check(waiting.remove(index)) { "同一任务不能重复下发" }
    }

    fun blockDependants(markBlocked: (Int) -> Unit): Boolean {
        var changed = false
        do {
            val blocked = waiting.filter { i ->
                jobs[i].dependsOn.any { parent -> status(parent)?.let { it != "done" } == true }
            }
            for (i in blocked) {
                markBlocked(i)
                waiting.remove(i)
                changed = true
            }
        } while (blocked.isNotEmpty())
        return changed
    }

    fun ready(active: List<Int>): List<Int> {
        val packages = active.mapTo(mutableSetOf()) { jobs[it].pkg }
        val goals = active.mapTo(mutableSetOf()) { jobs[it].goal.trim() }
        return waiting.filter { index ->
            val job = jobs[index]
            val goal = job.goal.trim()
            job.dependsOn.all { status(it) == "done" } && goal !in goals &&
                (job.pkg.isBlank() || packages.add(job.pkg)) && goals.add(goal)
        }
    }

    companion object {
        /** A failed creation is not a worker. Non-device work can still use a background slot. */
        fun admittedIndices(tasks: List<String>, requiredDisplays: Set<String>, capacity: Int,
            alive: (Int) -> Boolean): List<Int> =
            tasks.indices.filter { tasks[it] !in requiredDisplays || alive(it) }.take(capacity.coerceAtLeast(0))
    }
}
