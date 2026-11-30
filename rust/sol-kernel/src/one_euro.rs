// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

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
        let safe_dt = dt.clamp(0.002, 0.25);
        if !self.initialized {
            self.initialized = true;
            self.x_prev = x;
            self.dx_prev = 0.0;
            return x;
        }
        let dx = (x - self.x_prev) / safe_dt;
        let ad = Self::alpha(self.d_cutoff, safe_dt);
        let dx_hat = ad * dx + (1.0 - ad) * self.dx_prev;
        let cutoff = self.min_cutoff.max(0.05) + self.beta.max(0.0) * dx_hat.abs();
        let a = Self::alpha(cutoff, safe_dt);
        let x_hat = a * x + (1.0 - a) * self.x_prev;
        self.x_prev = x_hat;
        self.dx_prev = dx_hat;
        x_hat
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
}
