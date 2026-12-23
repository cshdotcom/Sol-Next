// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class SkydiveUiProjectionTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun rootActivityFlowIgnoresStatusAndMuteDetails() = runTest {
        val official = ai.sol.next.skydive.SolOfficialSkydiveState(
            active = true, statusText = "正在识别你的指令", muted = false,
        )
        val universal = ai.sol.next.skydive.SolUniversalSkydiveState(
            active = true, statusText = "正在识别你的指令", muted = false,
        )
        val officialState = MutableStateFlow(official)
        val universalState = MutableStateFlow(universal)
        val officialEvents = mutableListOf<Boolean>()
        val universalEvents = mutableListOf<Boolean>()
        val officialJob = launch { officialSkydiveActiveChanges(officialState).take(2).toList(officialEvents) }
        val universalJob = launch { universalSkydiveActiveChanges(universalState).take(2).toList(universalEvents) }
        runCurrent()

        officialState.value = official.copy(statusText = "听见：打开地图", muted = true)
        universalState.value = universal.copy(statusText = "听见：打开地图", muted = true)
        runCurrent()
        assertEquals(listOf(true), officialEvents)
        assertEquals(listOf(true), universalEvents)

        officialState.value = official.copy(active = false)
        universalState.value = universal.copy(active = false)
        runCurrent()
        officialJob.join()
        universalJob.join()
        assertEquals(listOf(true, false), officialEvents)
        assertEquals(listOf(true, false), universalEvents)
    }
}
