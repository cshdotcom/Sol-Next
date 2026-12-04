// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! CHI 2012 Adaptive One-Euro Filter (Casiez, Roussel & Vogel) — zero-allocation Rust 2024.
//! Eliminates micro-tremor at low velocity while preserving zero phase lag on fast flicks.

use std::f32::consts::TAU;

#[derive(Clone, Copy, Debug)]
pub struct OneEuro1D {
    min_cutoff: f32,
    beta: f32,
    d_cutoff: f32,
    x_prev: f32,
    dx_prev: f32,
    initialized: bool,
}

impl OneEuro1D {
    pub const fn new(min_cutoff: f32, beta: f32, d_cutoff: f32) -> Self {
        Self {
            min_cutoff,
            beta,
            d_cutoff,
            x_prev: 0.0,
            dx_prev: 0.0,
            initialized: false,
        }
    }

    #[inline]
    fn alpha(cutoff: f32, dt: f32) -> f32 {
        let tau = 1.0 / (TAU * cutoff.max(1e-4));
        1.0 / (1.0 + tau / dt.max(1e-4))
    }

    pub fn filter(&mut self, x: f32, dt: f32) -> f32 {
        if !x.is_finite() {
            return if self.initialized && self.x_prev.is_finite() {
                self.x_prev
            } else {
                0.0
            };
        }
        let safe_dt = if dt.is_finite() { dt.clamp(0.002, 0.25) } else { 0.016 };
        if !self.initialized {
            self.initialized = true;
            self.x_prev = x;
            self.dx_prev = 0.0;
            return x;
        }
        let min_cutoff = if self.min_cutoff.is_finite() { self.min_cutoff.max(0.05) } else { 1.0 };
        let beta = if self.beta.is_finite() { self.beta.max(0.0) } else { 0.0 };
        let d_cutoff = if self.d_cutoff.is_finite() { self.d_cutoff.max(1e-4) } else { 1.0 };

        let raw_dx = (x - self.x_prev) / safe_dt;
        let dx = if raw_dx.is_finite() { raw_dx } else { 0.0 };
        let ad = Self::alpha(d_cutoff, safe_dt);
        let dx_hat = ad * dx + (1.0 - ad) * self.dx_prev;
        let cutoff = min_cutoff + beta * dx_hat.abs();
        let a = Self::alpha(cutoff, safe_dt);
        let x_hat = a * x + (1.0 - a) * self.x_prev;
        if x_hat.is_finite() && dx_hat.is_finite() {
            self.x_prev = x_hat;
            self.dx_prev = dx_hat;
            x_hat
        } else {
            self.x_prev
        }
    }
}

/// Smooth a trajectory array `[x0, y0, x1, y1, ...]` in-place with One-Euro filtering.
pub fn filter_trajectory_2d(xy: &mut [f32], dt: f32, min_cutoff: f32, beta: f32) {
    let mut fx = OneEuro1D::new(min_cutoff, beta, 1.0);
    let mut fy = OneEuro1D::new(min_cutoff, beta, 1.0);
    for pair in xy.chunks_exact_mut(2) {
        pair[0] = fx.filter(pair[0], dt);
        pair[1] = fy.filter(pair[1], dt);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn suppresses_jitter_and_tracks_step_fast() {
        let mut f = OneEuro1D::new(1.6, 0.45, 1.0);
        let dt = 1.0 / 120.0;
        let mut dev = 0.0f32;
        for i in 0..50 {
            let v = 0.5 + if i % 2 == 0 { 0.04 } else { -0.04 };
            let out = f.filter(v, dt);
            if i > 10 {
                dev = dev.max((out - 0.5).abs());
            }
        }
        assert!(dev < 0.02, "dev={dev}");
        let mut cur = 0.5;
        for _ in 0..8 {
            cur = f.filter(-1.0, dt);
        }
        assert!(cur < -0.70, "cur={cur}");
    }

    #[test]
    fn ignores_nan_and_inf_without_poisoning_state() {
        let mut f = OneEuro1D::new(1.6, 0.45, 1.0);
        let first = f.filter(f32::NAN, 0.016);
        assert_eq!(first, 0.0);
        assert!((f.filter(10.0, 0.016) - 10.0).abs() < 1e-5);
        // NaN x returns last valid value and never poisons state
        let after_nan_x = f.filter(f32::NAN, 0.016);
        assert!(after_nan_x.is_finite() && (after_nan_x - 10.0).abs() < 1e-5);
        // NaN dt uses safe default and remains finite
        let after_nan_dt = f.filter(12.0, f32::NAN);
        assert!(after_nan_dt.is_finite() && after_nan_dt > 10.0 && after_nan_dt <= 12.0);
        let after_inf = f.filter(f32::INFINITY, f32::INFINITY);
        assert!(after_inf.is_finite());
    }
}
