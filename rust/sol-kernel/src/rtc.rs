// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Real-Time Chunking (arXiv:2506.07339) + Minimum-Jerk Human-Like Curved Gesture & Precision Drag Synthesis.
//!
//! Combines Flash & Hogan (1985) minimum-jerk kinematics `s(t) = 10t^3 - 15t^4 + 6t^5`
//! with CHI 2012 One-Euro smoothing and 4-phase physical drag modeling:
//!   1. Anchor Hold (stationary keepalive < touchSlop for reliable LongPress / Drag-Lift)
//!   2. Controlled Breakaway (exact vector crossing of Android ViewConfiguration.touchSlop)
//!   3. C2 Minimum-Jerk Transport (60–90Hz smooth pixel transport across full 1:1 2K/4K displays)
//!   4. Zero-Velocity Drop Settle (stationary hold at destination so VelocityTracker = 0.0 px/s)

use crate::one_euro::OneEuro1D;

#[inline]
fn finite_or(v: f32, fallback: f32) -> f32 {
    if v.is_finite() { v } else { fallback }
}

/// Generate `steps` `(x, y)` points along a minimum-jerk smoothly-arced path from `(x1, y1)` to
/// `(x2, y2)`, safely bounded to `[0..=max_x] x [0..=max_y]` (supports full 1080x2400 / 4K displays).
pub fn generate_human_swipe_bounded(
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
    max_x: f32,
    max_y: f32,
    steps: usize,
    arc_ratio: f32,
) -> Vec<f32> {
    let n = steps.clamp(4, 48);
    let bound_x = finite_or(max_x, 999.0).max(1.0);
    let bound_y = finite_or(max_y, 999.0).max(1.0);
    let sx1 = finite_or(x1, 0.0).clamp(0.0, bound_x);
    let sy1 = finite_or(y1, 0.0).clamp(0.0, bound_y);
    let sx2 = finite_or(x2, sx1).clamp(0.0, bound_x);
    let sy2 = finite_or(y2, sy1).clamp(0.0, bound_y);
    let safe_arc = finite_or(arc_ratio, 0.0).clamp(-0.12, 0.12);
    let dx = sx2 - sx1;
    let dy = sy2 - sy1;
    let dist = (dx * dx + dy * dy).sqrt().max(1.0);
    let px = -dy / dist;
    let py = dx / dist;
    let arc_cap = (bound_x.min(bound_y) * 0.045).clamp(18.0, 64.0);
    let arc_amp = (dist * safe_arc).clamp(-arc_cap, arc_cap);

    let mut fx = OneEuro1D::new(4.0, 0.65, 1.0);
    let mut fy = OneEuro1D::new(4.0, 0.65, 1.0);
    let dt = 1.0 / 120.0;
    let mut out = Vec::with_capacity(n * 2);

    for i in 0..n {
        let t = if n <= 1 { 1.0 } else { i as f32 / (n - 1) as f32 };
        let s = t * t * t * (10.0 + t * (-15.0 + 6.0 * t));
        let arc = (core::f32::consts::PI * t).sin() * arc_amp;
        let rx = sx1 + dx * s + px * arc;
        let ry = sy1 + dy * s + py * arc;
        let (sx, sy) = if i == 0 || i + 1 == n {
            (rx, ry)
        } else {
            (fx.filter(rx, dt), fy.filter(ry, dt))
        };
        out.push(sx.clamp(0.0, bound_x));
        out.push(sy.clamp(0.0, bound_y));
    }
    out
}

/// Backward-compatible wrapper that preserves exact pixel coordinates on full-resolution screens
/// without truncating at `999.0`.
pub fn generate_human_swipe(
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
    steps: usize,
    arc_ratio: f32,
) -> Vec<f32> {
    let sx1 = finite_or(x1, 0.0);
    let sy1 = finite_or(y1, 0.0);
    let sx2 = finite_or(x2, sx1);
    let sy2 = finite_or(y2, sy1);
    let max_x = sx1.max(sx2).max(999.0);
    let max_y = sy1.max(sy2).max(999.0);
    generate_human_swipe_bounded(sx1, sy1, sx2, sy2, max_x, max_y, steps, arc_ratio)
}

/// Generates a 4-phase precision drag trajectory as interleaved `[x, y, time_ms, ...]` triples:
///   1. Anchor Hold (`0..hold_ms`): stationary keepalive frames at `(x1, y1)` (< touchSlop)
///   2. Controlled Breakaway: deliberate vector exit past Android `touchSlop` when `hold_ms > 0`
///   3. C2 Minimum-Jerk Transport (`move_ms`): exact straight-line smooth carry to `(x2, y2)`
///   4. Zero-Velocity Drop Settle (`settle_ms`): stationary frames at `(x2, y2)` so release velocity = 0
pub fn generate_precision_drag(
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
    max_x: f32,
    max_y: f32,
    hold_ms: u32,
    move_ms: u32,
    settle_ms: u32,
) -> Vec<f32> {
    let bx = finite_or(max_x, 999.0).max(1.0);
    let by = finite_or(max_y, 999.0).max(1.0);
    let sx = finite_or(x1, 0.0).clamp(0.0, bx);
    let sy = finite_or(y1, 0.0).clamp(0.0, by);
    let ex = finite_or(x2, sx).clamp(0.0, bx);
    let ey = finite_or(y2, sy).clamp(0.0, by);

    let hold = hold_ms.min(3_500);
    let mv = move_ms.clamp(120, 4_000);
    let settle = settle_ms.clamp(50, 500);

    let mut out = Vec::with_capacity(96 * 3);
    let mut push_pt = |x: f32, y: f32, t: u32| {
        out.push(x.clamp(0.0, bx));
        out.push(y.clamp(0.0, by));
        out.push(t as f32);
    };

    // t = 0 anchor point (ACTION_DOWN)
    push_pt(sx, sy, 0);

    // Phase 1: Anchor Hold keepalive heartbeats (~70ms cadence, strictly stationary = 0px drift)
    if hold > 0 {
        let hold_steps = ((hold as f32 / 70.0).ceil() as u32).clamp(1, 45);
        for k in 1..=hold_steps {
            let t = ((hold as u64 * k as u64) / hold_steps as u64) as u32;
            push_pt(sx, sy, t.max(1));
        }
    }

    // Phase 2 + 3: Breakaway + Minimum-Jerk C2 Transport
    let dx = ex - sx;
    let dy = ey - sy;
    let dist = (dx * dx + dy * dy).sqrt();
    let break_ms = if hold > 0 && dist >= 40.0 {
        (mv / 5).clamp(48, 96)
    } else {
        0
    };
    let break_frac = if break_ms > 0 {
        (32.0 / dist).clamp(0.06, 0.22)
    } else {
        0.0
    };

    let mut cursor_t = hold;
    if break_ms > 0 {
        let b_steps = 4u32;
        for k in 1..=b_steps {
            let u = k as f32 / b_steps as f32;
            // Smooth quadratic breakaway strictly along exact drag vector
            let frac = break_frac * u * u;
            let t = hold + ((break_ms as u64 * k as u64) / b_steps as u64) as u32;
            push_pt(sx + dx * frac, sy + dy * frac, t);
            cursor_t = t;
        }
    }

    let main_mv = mv.saturating_sub(break_ms).max(60);
    let main_steps = ((main_mv as f32 / 14.0).round() as u32).clamp(10, 48);
    let start_frac = break_frac;
    let rem_frac = 1.0 - start_frac;
    for k in 1..=main_steps {
        let u = k as f32 / main_steps as f32;
        // Minimum-jerk S-curve: zero velocity at arrival
        let s = u * u * u * (10.0 + u * (-15.0 + 6.0 * u));
        let frac = start_frac + rem_frac * s;
        let t = cursor_t + ((main_mv as u64 * k as u64) / main_steps as u64) as u32;
        push_pt(sx + dx * frac, sy + dy * frac, t);
    }
    let arrive_t = cursor_t + main_mv;

    // Phase 4: Zero-Velocity Drop Settle (stationary hold at destination before ACTION_UP)
    let settle_steps = ((settle as f32 / 40.0).ceil() as u32).clamp(2, 10);
    for k in 1..=settle_steps {
        let t = arrive_t + ((settle as u64 * k as u64) / settle_steps as u64) as u32;
        push_pt(ex, ey, t);
    }
    out
}

/// Generates a hardware-accurate stationary long-press trajectory as `[x, y, time_ms, ...]` triples
/// with steady keepalive `ACTION_MOVE` heartbeats (~80ms cadence) so HyperOS/WebView/games never
/// cancel or miss the long-press threshold.
pub fn generate_precision_long_press(
    x: f32,
    y: f32,
    max_x: f32,
    max_y: f32,
    duration_ms: u32,
) -> Vec<f32> {
    let bx = finite_or(max_x, 999.0).max(1.0);
    let by = finite_or(max_y, 999.0).max(1.0);
    let cx = finite_or(x, 0.0).clamp(0.0, bx);
    let cy = finite_or(y, 0.0).clamp(0.0, by);
    let dur = duration_ms.clamp(300, 5_000);
    let segments = ((dur as f32 / 80.0).ceil() as u32).clamp(4, 60);
    let mut out = Vec::with_capacity(((segments + 1) * 3) as usize);
    for k in 0..=segments {
        let t = ((dur as u64 * k as u64) / segments as u64) as u32;
        out.push(cx);
        out.push(cy);
        out.push(t as f32);
    }
    out
}

/// Real-Time Chunking (arXiv:2506.07339) exponential prefix-frozen trajectory blend.
pub fn rtc_blend_1d(old_chunk: &[f32], new_chunk: &[f32], delay_ticks: usize, lambda: f32, beta: f32) -> Vec<f32> {
    let safe_lambda = finite_or(lambda, 0.85).clamp(0.1, 4.0);
    let safe_beta = finite_or(beta, 0.75).clamp(0.1, 0.95);
    let h = new_chunk.len().min(16);
    let mut out = Vec::with_capacity(h);
    let d = delay_ticks.min(old_chunk.len()).min(h.saturating_sub(1));
    for i in 0..h {
        if i < d {
            out.push(old_chunk[i]);
        } else if i < old_chunk.len() {
            let w_old = (-safe_lambda * (i - d) as f32).exp().min(safe_beta);
            out.push(old_chunk[i] * w_old + new_chunk[i] * (1.0 - w_old));
        } else {
            out.push(new_chunk[i]);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_smooth_minimum_jerk_swipe_endpoints() {
        let pts = generate_human_swipe(200.0, 800.0, 200.0, 200.0, 12, 0.04);
        assert_eq!(pts.len(), 24);
        assert!((pts[0] - 200.0).abs() < 0.1 && (pts[1] - 800.0).abs() < 0.1);
        assert!((pts[22] - 200.0).abs() < 0.1 && (pts[23] - 200.0).abs() < 0.1);
        assert!((pts[10] - 200.0).abs() > 2.0, "expected subtle natural arc, got {}", pts[10]);
    }

    #[test]
    fn full_hd_plus_swipe_is_never_clamped_at_999px() {
        // Regression test: 1080x2400 physical VirtualDisplay pixels MUST NOT truncate at 999!
        let pts = generate_human_swipe_bounded(540.0, 2100.0, 540.0, 400.0, 1079.0, 2399.0, 16, 0.03);
        assert_eq!(pts.len(), 32);
        assert!((pts[0] - 540.0).abs() < 0.1);
        assert!((pts[1] - 2100.0).abs() < 0.1, "y1 truncated to {}", pts[1]);
        assert!((pts[30] - 540.0).abs() < 0.1);
        assert!((pts[31] - 400.0).abs() < 0.1);
        // Verify early points smoothly descend from 2100 (well above 999)
        assert!(pts[5] > 1800.0, "expected y > 1800 early in swipe, got {}", pts[5]);
    }

    #[test]
    fn precision_drag_has_anchor_hold_monotonic_time_and_zero_velocity_settle() {
        let pts = generate_precision_drag(200.0, 1900.0, 920.0, 600.0, 1079.0, 2399.0, 560, 440, 120);
        assert!(pts.len() >= 18 * 3 && pts.len() % 3 == 0);
        let n = pts.len() / 3;
        // Starts at exact (200, 1900, 0)
        assert!((pts[0] - 200.0).abs() < 0.1 && (pts[1] - 1900.0).abs() < 0.1 && pts[2] == 0.0);
        // Ends at exact (920, 600, 1120)
        assert!((pts[(n - 1) * 3] - 920.0).abs() < 0.1);
        assert!((pts[(n - 1) * 3 + 1] - 600.0).abs() < 0.1);
        assert!((pts[(n - 1) * 3 + 2] - 1120.0).abs() < 1.5);
        // Stationary during anchor hold (t <= 560)
        for i in 0..n {
            let x = pts[i * 3];
            let y = pts[i * 3 + 1];
            let t = pts[i * 3 + 2];
            if i > 0 {
                assert!(t >= pts[(i - 1) * 3 + 2], "non-monotonic time at {i}");
            }
            if t <= 560.0 {
                assert!((x - 200.0).abs() < 0.01 && (y - 1900.0).abs() < 0.01, "drifted during hold at t={t}");
            }
            if t >= 1000.0 {
                assert!((x - 920.0).abs() < 0.1 && (y - 600.0).abs() < 0.1, "not settled at end t={t}");
            }
        }
        // Zero-velocity check on final 2 settle frames
        assert!((pts[(n - 1) * 3] - pts[(n - 2) * 3]).abs() < 0.01);
        assert!((pts[(n - 1) * 3 + 1] - pts[(n - 2) * 3 + 1]).abs() < 0.01);
    }

    #[test]
    fn precision_long_press_emits_stationary_keepalive_heartbeats() {
        let pts = generate_precision_long_press(540.0, 1680.0, 1079.0, 2399.0, 750);
        assert!(pts.len() >= 10 * 3 && pts.len() % 3 == 0);
        let n = pts.len() / 3;
        assert_eq!(pts[2], 0.0);
        assert_eq!(pts[(n - 1) * 3 + 2], 750.0);
        for i in 0..n {
            assert!((pts[i * 3] - 540.0).abs() < 0.01);
            assert!((pts[i * 3 + 1] - 1680.0).abs() < 0.01);
        }
    }

    #[test]
    fn rtc_preserves_frozen_prefix_and_blends_smoothly() {
        let old = [1.0, 1.0, 1.0, 1.0, 1.0, 1.0];
        let fresh = [-1.0, -1.0, -1.0, -1.0, -1.0, -1.0];
        let out = rtc_blend_1d(&old, &fresh, 2, 0.85, 0.75);
        assert!((out[0] - 1.0).abs() < 1e-5 && (out[1] - 1.0).abs() < 1e-5);
        assert!((out[2] - 0.5).abs() < 1e-4, "out={:?}", out);
        assert!(out[2] > out[3] && out[3] > out[4]);
    }

    #[test]
    fn bounded_generators_strictly_clamp_out_of_range_and_nan_inputs() {
        // Coordinates exceeding display bounds MUST be clamped inside [0, max_x] x [0, max_y]
        let pts = generate_human_swipe_bounded(-50.0, 2800.0, 1500.0, -10.0, 1079.0, 2399.0, 12, 0.08);
        assert_eq!(pts.len(), 24);
        for chunk in pts.chunks_exact(2) {
            assert!(chunk[0].is_finite() && (0.0..=1079.0).contains(&chunk[0]), "x={}", chunk[0]);
            assert!(chunk[1].is_finite() && (0.0..=2399.0).contains(&chunk[1]), "y={}", chunk[1]);
        }

        let drag = generate_precision_drag(1800.0, 3000.0, -20.0, 2900.0, 1079.0, 2399.0, 300, 300, 100);
        for tri in drag.chunks_exact(3) {
            assert!(tri[0].is_finite() && (0.0..=1079.0).contains(&tri[0]), "drag x={}", tri[0]);
            assert!(tri[1].is_finite() && (0.0..=2399.0).contains(&tri[1]), "drag y={}", tri[1]);
        }

        let lp = generate_precision_long_press(2000.0, -50.0, 1079.0, 2399.0, 500);
        for tri in lp.chunks_exact(3) {
            assert_eq!(tri[0], 1079.0);
            assert_eq!(tri[1], 0.0);
        }

        // NaN inputs never emit NaN
        let nan_pts = generate_human_swipe_bounded(f32::NAN, f32::NAN, f32::INFINITY, f32::NEG_INFINITY, f32::NAN, f32::NAN, 8, f32::NAN);
        assert!(nan_pts.iter().all(|v| v.is_finite()));
    }
}
