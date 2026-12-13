/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.bg

import ai.sol.next.core.graph.BatchScreenControl
import ai.sol.next.core.graph.WorkGraph

/**
 * A lane is an app, not a physical display. Only unclaimed work can move to another display.
 * The coordinator releases a worker after recording its result and observing its job's end.
 */
internal class TravelDispatch<T : Any>(
    private val graph: WorkGraph<T>,
    lanes: Map<String, Set<String>>,
    private val control: BatchScreenControl?,
) {
    private val workers = lanes.mapValuesTo(linkedMapOf()) { it.value.toMutableSet() }
    private val allLanes = lanes.values.flatten().toSet()

    init {
        require(workers.values.sumOf { it.size } == allLanes.size) { "同一应用只能有一个执行者" }
    }

    sealed interface Claim {
        data class Run(val node: WorkGraph.Node) : Claim
        data object Wait : Claim
        data object End : Claim
    }

    @Synchronized fun claim(worker: String, preferred: String?): Claim {
        val lanes = workers[worker] ?: return Claim.End
        if (control?.single == true && workers.size > 1) {
            // No new actions on any screen while an in-flight node is being verified.
            if (worker != workers.keys.first()) return Claim.End
            return Claim.Wait
        }
        graph.claimReady(lanes, preferred)?.let { return Claim.Run(it) }
        // Keep an idle peer available until the last unfinished app completes or hands off.
        val rows = graph.snapshot()
        return if (graph.nodes.any { it.lane in allLanes && rows.getValue(it.id).state in unfinished })
            Claim.Wait else Claim.End
    }

    @Synchronized fun release(worker: String, reason: String, allowTransfer: Boolean) {
        val lanes = workers.remove(worker) ?: return
        val survivor = if (allowTransfer) workers.values.firstOrNull() else null
        if (survivor == null) {
            lanes.forEach { graph.closeLane(it, reason) }
            return
        }
        for (node in graph.nodes) {
            if (node.lane in lanes && graph.row(node.id).state == WorkGraph.State.RUNNING) {
                graph.block(node.id, "原屏执行中断，操作结果待核验，未重复操作")
            }
        }
        // WAITING_INPUT remains parked until its original question gets a reply.
        val pending = graph.snapshot()
        for (node in graph.nodes) {
            if (node.lane in lanes && pending.getValue(node.id).state in unfinished) survivor.add(node.lane)
        }
    }

    @Synchronized fun owned(worker: String): Set<String> = workers[worker].orEmpty().toSet()
    @Synchronized fun single() = workers.size == 1 || control?.single == true

    private companion object {
        val unfinished = setOf(WorkGraph.State.READY, WorkGraph.State.RUNNING, WorkGraph.State.WAITING_INPUT)
    }
}
