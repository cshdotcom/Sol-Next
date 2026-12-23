#!/usr/bin/env bash
# Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
# Use the same environment as aurora-codex.sh, for example
#   scripts/test-virtual-screen.sh -PsolCodexWebAssets="$assets" -I "$init" --offline
# Results in each module's build/test-results/virtualScreenTest and build/reports/tests/virtualScreenTest.
set -euo pipefail
cd "$(dirname "$0")/.."

tasks=()
select_screen_suites() {
    local module=$1 source=$2 namespace=$3 suite name file slash=/
    shift 3
    tasks+=(":${module}:virtualScreenTest")
    for suite in "$@"; do
        name="$namespace.$suite"
        file="$module/src/test/$source/${name//./$slash}.kt"
        # A Gradle filter with several patterns can pass even when a named suite disappears.
        if [[ ! -f "$file" ]] || ! grep -Eq "class[[:space:]]+${name##*.}([^[:alnum:]_]|$)" "$file"; then
            printf 'Missing virtual screen test %s in %s\n' "$name" "$file" >&2
            exit 1
        fi
        tasks+=(--tests "$name")
    done
    printf '%s virtual screen regression suites in %s\n' "$#" "$module"
}

select_screen_suites sol-core kotlin ai.sol.next.core \
    SolGroundedAgentTest SolTaskRunTest SolTaskReportAndGoalTest SwarmFanOutBoundaryTest \
    ExtremePerformanceAndSteerTest swarm.SwarmRunnerTest net.SolMeshRoutedEffortTest \
    agent.VirtualScreenRecoveryTest agent.VirtualTaskReasoningTest agent.SolTaskModePerfectionTest agent.LocalScreenRecoveryTest agent.LocalScreenTargetTest agent.ScreenTextQueryTest \
    agent.TaskContinuityTest agent.TaskChoicesTest agent.SolGroundedAgentEffortTest \
    agent.SolGroundedReviewTest agent.ScreenExperienceTest agent.GroundedClickEvidenceTest \
    agent.ControlAnchorTest agent.TapSequenceGuardTest agent.ReadProgressTest \
    agent.VerifiedSearchTest agent.FeedBrowseTest agent.UiSpatialFactsTest \
    graph.LongScreenPlanTest graph.ScreenChoiceTest graph.SolMultiTaskSplitterTest \
    graph.SolOrderedTaskSplitTest graph.UniversalAssignmentsTest graph.WorkGraphTest \
    graph.ShortTaskContextTest graph.SingleScreenTravelScheduleTest graph.RecoveryScopeTest \
    graph.StepExecutionTest graph.ReviewedStepExecutionTest graph.CompletionCoverageTest

select_screen_suites app java ai.sol.next \
    SolNextAppServicesTest bg.SolMultiScreenCrashRegressionTest bg.SolVirtualDisplayStabilityTest \
    bg.ShellHierarchyHashTest bg.LiveScreenObservationTest bg.VirtualFrameWaitTest bg.MobilePreviewDemandTest bg.SlotPreviewPolicyTest \
    bg.SlotDisplayBindingTest bg.SlotLaunchFramesTest bg.VirtualLaunchFramesTest bg.SlotLocalStepsTest bg.SlotRequestContextTest \
    bg.VirtualTaskControlsTest bg.DirectedSlotResultTest bg.VirtualAppRequestTest \
    bg.LongScreenJobServiceTest bg.SolBgTaskServiceLifecycleTest bg.SolTouchTimelineTest bg.DragPathTest \
    bridge.CliScreenPlanTest bridge.SolWebSessionTest bridge.MobileScreenSelectionTest bridge.MobileScreenRunsTest bridge.LongScreenBridgeTest bridge.ExecutionIntegrityTest \
    bridge.SolEmbeddedAgentRuntimeTest bridge.ToolReasoningCacheTest \
    canvas.SolPipLayoutAndPhysicsTest canvas.MobileChatPreviewTest canvas.MobileTaskWindowTest canvas.MobileScreenControlTest \
    canvas.orbit.WallPreviewTicketTest canvas.orbit.WallFrameGateTest \
    interaction.InteractionReplyQueueTest os.GroundedClickSafetyTest os.VirtualTouchProbeTest \
    os.TouchOcclusionTest os.DeviceExecutionTest vision.ConcurrentRecognitionTest \
    vision.OcrSpatialIndexTest vision.NativeInferenceSlotTest vision.FrameRecognitionTest vision.RecognitionResourcesTest

exec bash scripts/aurora-codex.sh "$@" -I "$PWD/scripts/test-virtual-screen.gradle" "${tasks[@]}"
