//! `horizon_planner` — 200-Step Hierarchical Receding-Horizon Lookahead Planner (MPC).
//!
//! Architecture:
//! - **Macro Horizon (up to 256 steps)**: Persistent DAG of typed `HorizonStep` nodes with
//!   explicit preconditions, postconditions, fallback branches, and bounded loop counters.
//!   Lives in Rust memory/storage outside the sliding LLM chat window so long tasks NEVER
//!   suffer amnesia at step 50..200.
//! - **Meso Speculative Window (4–8 steps)**: Extracts contiguous deterministic sub-sequences
//!   for <100ms/step execution with <1ms dHash freshness verification between steps.
//! - **Micro Deviation Recovery**: Detects screen/state drift or cycle oscillation (`A->B->A->B`)
//!   in O(1), triggers localized subtree replanning without discarding remaining downstream steps.

use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};

pub const MAX_HORIZON_STEPS: usize = 256;
pub const DEFAULT_SPECULATIVE_WINDOW: usize = 6;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StepTier {
    /// L0 deterministic fast-path (Intent / DeepLink / MCP / local tool, 0 LLM)
    FastPathL0,
    /// L1 verified deterministic skill replay
    PlaybookL1,
    /// L2 speculative micro-macro UI step
    MicroMacroL2,
    /// L3 single-step high-precision grounding / crop-zoom
    PrecisionL3,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StepStatus {
    Pending,
    Active,
    Verified,
    Failed,
    Skipped,
    Replanned,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HorizonStep {
    pub index: usize,
    pub phase_id: String,
    pub tier: StepTier,
    pub app_key: String,
    pub action_summary: String,
    pub precondition_screen_hint: String,
    pub expected_postcondition: String,
    #[serde(default)]
    pub fallback_step_index: Option<usize>,
    #[serde(default)]
    pub depends_on: Vec<usize>,
    #[serde(default)]
    pub requires_payment_gate: bool,
    pub status: StepStatus,
    pub attempts: u8,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReplanReason {
    OnTrack,
    PostconditionMismatch,
    UnexpectedModalOrDrift,
    OscillationLoopDetected,
    PaymentGatePause,
    BlockedByDependency,
    HorizonCompleted,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LookaheadDecision {
    pub reason: ReplanReason,
    pub cursor: usize,
    pub remaining_steps: usize,
    pub speculative_batch: Vec<usize>,
    pub fallback_target: Option<usize>,
}

/// Persistent 200+ step Hierarchical MPC Lookahead Planner.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HorizonPlanGraph {
    pub goal: String,
    #[serde(default)]
    pub hard_constraints: Vec<String>,
    pub steps: Vec<HorizonStep>,
    #[serde(default)]
    pub cursor: usize,
    #[serde(default = "default_max_steps")]
    pub max_steps: usize,
    /// Rolling window of recent failed `(screen_hash, step_index)` fingerprints for O(1) oscillation detection.
    #[serde(default)]
    recent_fingerprints: VecDeque<(u64, usize)>,
    /// Visit count keyed by composite `(step_index, post_screen_hash)` fingerprint for failed steps.
    #[serde(default)]
    state_visit_counts: HashMap<u64, u16>,
}

fn default_max_steps() -> usize {
    MAX_HORIZON_STEPS
}

#[inline]
fn step_screen_visit_key(step_index: usize, screen_hash: u64) -> u64 {
    // 64-bit FNV-1a mix of (step_index, screen_hash) so JSON HashMap<u64, u16> remains valid
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in (step_index as u64).to_le_bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    for b in screen_hash.to_le_bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

impl HorizonPlanGraph {
    pub fn new(goal: impl Into<String>, hard_constraints: Vec<String>, steps: Vec<HorizonStep>) -> Self {
        let mut graph = Self {
            goal: goal.into(),
            hard_constraints,
            steps,
            cursor: 0,
            max_steps: MAX_HORIZON_STEPS,
            recent_fingerprints: VecDeque::with_capacity(24),
            state_visit_counts: HashMap::new(),
        };
        graph.sanitize();
        graph
    }

    /// Enforces step count cap (`MAX_HORIZON_STEPS`), sequential indices, valid in-bounds
    /// `fallback_step_index`, deduplicated in-bounds acyclic `depends_on`, and valid `cursor`.
    pub fn sanitize(&mut self) {
        self.max_steps = self.max_steps.clamp(1, MAX_HORIZON_STEPS);
        self.steps.truncate(self.max_steps);
        let total = self.steps.len();

        for (i, s) in self.steps.iter_mut().enumerate() {
            s.index = i;
            let mut clean_deps = Vec::with_capacity(s.depends_on.len());
            for &d in &s.depends_on {
                if d < total && d != i && !clean_deps.contains(&d) {
                    clean_deps.push(d);
                }
            }
            s.depends_on = clean_deps;
            s.fallback_step_index = s.fallback_step_index.filter(|&fb| fb < total && fb != i);
        }

        self.break_dependency_cycles();
        self.cursor = self.next_pending_index().unwrap_or(self.steps.len());
    }

    /// Removes back-edges in `depends_on` via 3-color DFS so the dependency graph is always a valid DAG.
    fn break_dependency_cycles(&mut self) {
        let n = self.steps.len();
        if n == 0 {
            return;
        }
        // 0 = unvisited, 1 = on current DFS stack, 2 = finished
        let mut color = vec![0u8; n];

        fn dfs(u: usize, steps: &mut [HorizonStep], color: &mut [u8]) {
            color[u] = 1;
            let deps = steps[u].depends_on.clone();
            let mut kept = Vec::with_capacity(deps.len());
            for d in deps {
                if d >= steps.len() || d == u {
                    continue;
                }
                if color[d] == 1 {
                    // Back-edge creates a cycle -> drop!
                    continue;
                }
                if color[d] == 0 {
                    dfs(d, steps, color);
                }
                kept.push(d);
            }
            steps[u].depends_on = kept;
            color[u] = 2;
        }

        for i in 0..n {
            if color[i] == 0 {
                dfs(i, &mut self.steps, &mut color);
            }
        }
    }

    pub fn total_steps(&self) -> usize {
        self.steps.len()
    }

    pub fn remaining_steps(&self) -> usize {
        self.steps
            .iter()
            .filter(|s| matches!(s.status, StepStatus::Pending | StepStatus::Active))
            .count()
    }

    /// Computes the next contiguous speculative micro-macro window (up to `window_size` steps)
    /// starting from `cursor`, stopping cleanly before any payment gate, unresolved dependency,
    /// cross-app switch, fallback branch referenced by an earlier batched step, or L3 precision barrier.
    pub fn next_speculative_batch(&self, window_size: usize) -> LookaheadDecision {
        let cap = window_size.clamp(1, 12);
        let Some(first_idx) = self.next_pending_index() else {
            let remaining = self.remaining_steps();
            if remaining > 0 {
                let blocked_cursor = self
                    .steps
                    .iter()
                    .position(|s| matches!(s.status, StepStatus::Pending | StepStatus::Active))
                    .unwrap_or(self.steps.len());
                let fb = self
                    .steps
                    .get(blocked_cursor)
                    .and_then(|s| s.fallback_step_index);
                return LookaheadDecision {
                    reason: ReplanReason::BlockedByDependency,
                    cursor: blocked_cursor,
                    remaining_steps: remaining,
                    speculative_batch: Vec::new(),
                    fallback_target: fb,
                };
            }
            return LookaheadDecision {
                reason: ReplanReason::HorizonCompleted,
                cursor: self.steps.len(),
                remaining_steps: 0,
                speculative_batch: Vec::new(),
                fallback_target: None,
            };
        };

        let first = &self.steps[first_idx];
        if first.requires_payment_gate {
            return LookaheadDecision {
                reason: ReplanReason::PaymentGatePause,
                cursor: first_idx,
                remaining_steps: self.remaining_steps(),
                speculative_batch: vec![first_idx],
                fallback_target: None,
            };
        }

        let mut batch = vec![first_idx];
        let mut batch_fallbacks: Vec<usize> = first.fallback_step_index.into_iter().collect();
        let base_app = first.app_key.as_str();

        // Only chain L0/L1/L2 steps in the same app without crossing a payment gate,
        // L3 barrier, or any fallback branch referenced by an earlier step in this batch.
        if first.tier != StepTier::PrecisionL3 {
            for idx in (first_idx + 1)..self.steps.len() {
                if batch.len() >= cap {
                    break;
                }
                let s = &self.steps[idx];
                if s.status != StepStatus::Pending {
                    continue;
                }
                if batch_fallbacks.contains(&idx) {
                    break;
                }
                if s.requires_payment_gate || s.tier == StepTier::PrecisionL3 || s.app_key != base_app {
                    break;
                }
                // All dependencies must either already be Verified or earlier in this exact batch.
                let deps_ok = s.depends_on.iter().all(|&d| {
                    d < self.steps.len()
                        && (self.steps[d].status == StepStatus::Verified || batch.contains(&d))
                });
                if !deps_ok {
                    break;
                }
                batch.push(idx);
                if let Some(fb) = s.fallback_step_index {
                    batch_fallbacks.push(fb);
                }
            }
        }

        LookaheadDecision {
            reason: ReplanReason::OnTrack,
            cursor: first_idx,
            remaining_steps: self.remaining_steps(),
            speculative_batch: batch,
            fallback_target: first.fallback_step_index,
        }
    }

    /// Records the observed post-execution screen hash and whether the expected postcondition matched.
    /// Tracks oscillation strictly on failed (`!postcondition_matched`) transitions per
    /// `(step_index, post_screen_hash)` and resets oscillation counters on clean advancement,
    /// so returning to a list/hub screen 4+ times during a 200-step batch workflow NEVER
    /// falsely triggers `OscillationLoopDetected`.
    pub fn record_step_outcome(
        &mut self,
        step_index: usize,
        post_screen_hash: u64,
        postcondition_matched: bool,
    ) -> LookaheadDecision {
        if step_index >= self.steps.len() {
            return self.next_speculative_batch(DEFAULT_SPECULATIVE_WINDOW);
        }

        let fallback = self.steps[step_index].fallback_step_index;
        self.steps[step_index].attempts = self.steps[step_index].attempts.saturating_add(1);

        if postcondition_matched {
            self.steps[step_index].status = StepStatus::Verified;
            // Clean forward progress resets transient oscillation counters.
            self.recent_fingerprints.clear();
            self.state_visit_counts.clear();
            self.cursor = self.next_pending_index().unwrap_or(self.steps.len());
            return self.next_speculative_batch(DEFAULT_SPECULATIVE_WINDOW);
        }

        // Only failed/unmatched steps contribute to oscillation detection!
        let visit_key = step_screen_visit_key(step_index, post_screen_hash);
        let visit_cnt = self.state_visit_counts.entry(visit_key).or_insert(0);
        *visit_cnt = visit_cnt.saturating_add(1);
        if self.recent_fingerprints.len() >= 24 {
            self.recent_fingerprints.pop_front();
        }
        self.recent_fingerprints.push_back((post_screen_hash, step_index));

        let oscillating = *visit_cnt >= 4 || self.has_ab_oscillation();
        self.steps[step_index].status = StepStatus::Failed;

        if oscillating {
            LookaheadDecision {
                reason: ReplanReason::OscillationLoopDetected,
                cursor: step_index,
                remaining_steps: self.remaining_steps(),
                speculative_batch: Vec::new(),
                fallback_target: fallback,
            }
        } else {
            LookaheadDecision {
                reason: ReplanReason::PostconditionMismatch,
                cursor: step_index,
                remaining_steps: self.remaining_steps(),
                speculative_batch: Vec::new(),
                fallback_target: fallback,
            }
        }
    }

    /// Surgical localized replanning: replaces ONLY `[start..end)` while preserving all verified
    /// history AND all remaining downstream steps up to 200+ steps, remapping ALL `depends_on`
    /// and `fallback_step_index` references across the entire plan (including `i < s` and
    /// normalized replacement steps) and rewiring to the verified predecessor when `new_len == 0`.
    pub fn splice_localized_replan(
        &mut self,
        replace_start: usize,
        replace_end_exclusive: usize,
        mut replacement: Vec<HorizonStep>,
    ) {
        let s = replace_start.min(self.steps.len());
        let e = replace_end_exclusive.clamp(s, self.steps.len());
        let old_len = e - s;
        let max_insert = self.max_steps.saturating_sub(self.steps.len() - old_len);
        replacement.truncate(max_insert);
        let new_len = replacement.len();
        let delta = new_len as isize - old_len as isize;

        // When deleting `[s..e)` (`new_len == 0`), find the nearest verified predecessor `< s`
        // (or nearest pending/active predecessor if none verified yet; NEVER a `Failed` step!).
        let verified_predecessor = (0..s)
            .rev()
            .find(|&k| self.steps[k].status == StepStatus::Verified)
            .or_else(|| {
                (0..s).rev().find(|&k| {
                    matches!(self.steps[k].status, StepStatus::Pending | StepStatus::Active)
                })
            });

        self.steps.splice(s..e, replacement);
        self.steps.truncate(self.max_steps);
        let total = self.steps.len();

        let remap_dep = |d: usize| -> Option<usize> {
            if d >= e {
                let shifted = d as isize + delta;
                if shifted >= 0 && (shifted as usize) < total {
                    Some(shifted as usize)
                } else {
                    None
                }
            } else if d >= s {
                if new_len > 0 {
                    Some(s + new_len - 1)
                } else {
                    verified_predecessor
                }
            } else if d < total {
                Some(d)
            } else {
                None
            }
        };

        let remap_fb = |fb: usize| -> Option<usize> {
            if fb >= e {
                let shifted = fb as isize + delta;
                if shifted >= 0 && (shifted as usize) < total {
                    Some(shifted as usize)
                } else {
                    None
                }
            } else if fb >= s {
                None
            } else if fb < total {
                Some(fb)
            } else {
                None
            }
        };

        for (i, st) in self.steps.iter_mut().enumerate() {
            st.index = i;
            if i >= s && i < s + new_len {
                // Normalize/clamp replacement steps' own depends_on & fallback_step_index.
                let mut clean_deps = Vec::with_capacity(st.depends_on.len());
                for &d in &st.depends_on {
                    if d < total && d != i && !clean_deps.contains(&d) {
                        clean_deps.push(d);
                    }
                }
                st.depends_on = clean_deps;
                st.fallback_step_index = st.fallback_step_index.filter(|&fb| fb < total && fb != i);
            } else {
                // Remap BOTH prefix (`i < s`) AND suffix (`i >= s + new_len`) references!
                let mut remapped = Vec::with_capacity(st.depends_on.len());
                for &d in &st.depends_on {
                    if let Some(m) = remap_dep(d)
                        && m != i
                        && !remapped.contains(&m)
                    {
                        remapped.push(m);
                    }
                }
                st.depends_on = remapped;
                st.fallback_step_index = st
                    .fallback_step_index
                    .and_then(remap_fb)
                    .filter(|&fb| fb != i);
            }
        }

        // Reset oscillation counters after localized replanning so recovery starts fresh.
        self.recent_fingerprints.clear();
        self.state_visit_counts.clear();
        self.break_dependency_cycles();
        self.cursor = self.next_pending_index().unwrap_or(self.steps.len());
    }

    fn next_pending_index(&self) -> Option<usize> {
        self.steps.iter().position(|s| {
            matches!(s.status, StepStatus::Pending | StepStatus::Active)
                && s.depends_on
                    .iter()
                    .all(|&d| d < self.steps.len() && self.steps[d].status == StepStatus::Verified)
        })
    }

    fn has_ab_oscillation(&self) -> bool {
        let len = self.recent_fingerprints.len();
        if len < 4 {
            return false;
        }
        let a1 = self.recent_fingerprints[len - 4].0;
        let b1 = self.recent_fingerprints[len - 3].0;
        let a2 = self.recent_fingerprints[len - 2].0;
        let b2 = self.recent_fingerprints[len - 1].0;
        a1 == a2 && b1 == b2 && a1 != b1
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_step(i: usize, app: &str, tier: StepTier, pay: bool) -> HorizonStep {
        HorizonStep {
            index: i,
            phase_id: format!("p{}", i / 10),
            tier,
            app_key: app.into(),
            action_summary: format!("step {i}"),
            precondition_screen_hint: "list".into(),
            expected_postcondition: "next".into(),
            fallback_step_index: None,
            depends_on: if i == 0 { vec![] } else { vec![i - 1] },
            requires_payment_gate: pay,
            status: StepStatus::Pending,
            attempts: 0,
        }
    }

    #[test]
    fn planner_handles_200_steps_with_speculative_batching_payment_stop_and_local_replan() {
        let mut steps: Vec<HorizonStep> = (0..200)
            .map(|i| mk_step(i, if i < 100 { "taobao" } else { "notion" }, StepTier::MicroMacroL2, i == 199))
            .collect();
        steps[50].tier = StepTier::PrecisionL3;

        let mut plan = HorizonPlanGraph::new("200-step batch workflow", vec!["budget<=500".into()], steps);
        assert_eq!(plan.total_steps(), 200);

        // Speculative window batches 6 same-app L2 steps together!
        let d0 = plan.next_speculative_batch(6);
        assert_eq!(d0.reason, ReplanReason::OnTrack);
        assert_eq!(d0.speculative_batch, vec![0, 1, 2, 3, 4, 5]);

        // Advance steps 0..48 smoothly
        for i in 0..48 {
            let dec = plan.record_step_outcome(i, 1000 + i as u64, true);
            assert_eq!(dec.reason, ReplanReason::OnTrack);
        }
        // Window stops cleanly right BEFORE L3 precision step 50!
        let before_l3 = plan.next_speculative_batch(6);
        assert_eq!(before_l3.speculative_batch, vec![48, 49]);

        // Localized replan replacing 1 step with 2 recovery steps preserves all downstream
        // dependency edges and advances through steps 48..200 without deadlocking!
        let mut fix1 = mk_step(48, "taobao", StepTier::MicroMacroL2, false);
        fix1.action_summary = "dismiss promo modal".into();
        fix1.depends_on = vec![47];
        let mut fix2 = mk_step(49, "taobao", StepTier::MicroMacroL2, false);
        fix2.action_summary = "resume original step 48".into();
        fix2.depends_on = vec![48];
        plan.splice_localized_replan(48, 49, vec![fix1, fix2]);
        assert_eq!(plan.total_steps(), 201);
        assert_eq!(plan.steps[50].depends_on, vec![49]);
        assert_eq!(plan.steps[51].tier, StepTier::PrecisionL3);
        assert_eq!(plan.steps[51].depends_on, vec![50]);
        assert!(plan.steps[200].requires_payment_gate);

        // Execute both recovery steps and confirm step 50 unblocks cleanly!
        let r1 = plan.record_step_outcome(48, 0x1001, true);
        assert_eq!(r1.reason, ReplanReason::OnTrack);
        let r2 = plan.record_step_outcome(49, 0x1002, true);
        assert_eq!(r2.reason, ReplanReason::OnTrack);
        assert_eq!(r2.cursor, 50);
        assert_eq!(r2.speculative_batch, vec![50]);

        // Oscillation detection catches A->B->A->B cycle immediately!
        plan.record_step_outcome(50, 0xAAAA, false);
        plan.record_step_outcome(50, 0xBBBB, false);
        plan.record_step_outcome(50, 0xAAAA, false);
        let osc = plan.record_step_outcome(50, 0xBBBB, false);
        assert_eq!(osc.reason, ReplanReason::OscillationLoopDetected);
    }

    #[test]
    fn blocked_by_dependency_and_dag_sanitization_never_misreport_completed() {
        // P1-9: Self-loops, out-of-bounds, and cycles are sanitized out in HorizonPlanGraph::new()
        let mut s0 = mk_step(0, "shop", StepTier::MicroMacroL2, false);
        s0.depends_on = vec![0, 1, 999]; // self-loop + cycle with s1 + out-of-bounds
        let mut s1 = mk_step(1, "shop", StepTier::MicroMacroL2, false);
        s1.depends_on = vec![0];
        let cyclic_plan = HorizonPlanGraph::new("cyclic", vec![], vec![s0, s1]);
        // Cycle broken, self-loop and 999 dropped -> graph is runnable!
        assert_eq!(cyclic_plan.next_speculative_batch(4).reason, ReplanReason::OnTrack);
        assert!(!cyclic_plan.steps[0].depends_on.contains(&0));
        assert!(!cyclic_plan.steps[0].depends_on.contains(&999));

        // If prerequisite step 0 fails in a linear DAG (step 1 depends on step 0),
        // step 1 is still pending -> MUST report BlockedByDependency, NOT HorizonCompleted!
        let mut linear = HorizonPlanGraph::new(
            "linear",
            vec![],
            vec![
                mk_step(0, "shop", StepTier::MicroMacroL2, false),
                mk_step(1, "shop", StepTier::MicroMacroL2, false),
            ],
        );
        let fail0 = linear.record_step_outcome(0, 0x1111, false);
        assert_eq!(fail0.reason, ReplanReason::PostconditionMismatch);
        let dec = linear.next_speculative_batch(4);
        assert_eq!(dec.reason, ReplanReason::BlockedByDependency);
        assert_eq!(dec.remaining_steps, 1);
    }

    #[test]
    fn returning_to_hub_screen_in_200_step_batch_never_falsely_triggers_oscillation() {
        // P1-10: Visiting hub 0x1000 and detail 0x2000 100 times cleanly (postcondition_matched=true)
        let steps: Vec<HorizonStep> = (0..40)
            .map(|i| mk_step(i, "shop", StepTier::MicroMacroL2, false))
            .collect();
        let mut plan = HorizonPlanGraph::new("batch hub loop", vec![], steps);
        for i in 0..40 {
            let screen_hash = if i % 2 == 0 { 0x1000 } else { 0x2000 };
            let dec = plan.record_step_outcome(i, screen_hash, true);
            assert_ne!(dec.reason, ReplanReason::OscillationLoopDetected);
            if i < 39 {
                assert_eq!(dec.reason, ReplanReason::OnTrack);
            } else {
                assert_eq!(dec.reason, ReplanReason::HorizonCompleted);
            }
        }
    }

    #[test]
    fn splice_remaps_prefix_fallbacks_rewires_empty_deletion_and_batch_excludes_fallback() {
        // P1-11: Build 5 steps where step 0 has fallback -> step 3, and step 1 fails before deleting step 2
        let mut steps: Vec<HorizonStep> = (0..5)
            .map(|i| mk_step(i, "shop", StepTier::MicroMacroL2, false))
            .collect();
        steps[0].fallback_step_index = Some(3);
        let mut plan = HorizonPlanGraph::new("replan test", vec![], steps);

        // P1-11: next_speculative_batch MUST stop before step 3 because step 0 references 3 as fallback!
        let b0 = plan.next_speculative_batch(6);
        assert_eq!(b0.speculative_batch, vec![0, 1, 2]);

        // Verify step 0, fail step 1, then splice-insert 2 steps at [2..3) (delta = +1)
        plan.record_step_outcome(0, 0x10, true);
        plan.record_step_outcome(1, 0x20, false);

        // Replacement with invalid out-of-bounds dep/fallback gets clamped cleanly
        let mut rep1 = mk_step(2, "shop", StepTier::MicroMacroL2, false);
        rep1.depends_on = vec![0, 999];
        rep1.fallback_step_index = Some(777);
        let mut rep2 = mk_step(3, "shop", StepTier::MicroMacroL2, false);
        rep2.depends_on = vec![2];
        plan.splice_localized_replan(2, 3, vec![rep1, rep2]);

        // Prefix step 0's fallback_step_index shifted from 3 -> 4!
        assert_eq!(plan.steps[0].fallback_step_index, Some(4));
        // Replacement step's invalid dep/fallback were clamped!
        assert_eq!(plan.steps[2].depends_on, vec![0]);
        assert_eq!(plan.steps[2].fallback_step_index, None);

        // Now delete [2..4) with new_len == 0: downstream step (old 4 -> new 2) MUST rewire to
        // verified predecessor step 0, NOT failed step 1!
        plan.splice_localized_replan(2, 4, vec![]);
        assert_eq!(plan.steps[2].depends_on, vec![0]);
        let after_del = plan.next_speculative_batch(4);
        assert_eq!(after_del.reason, ReplanReason::OnTrack);
        assert_eq!(after_del.cursor, 2);
    }
}
