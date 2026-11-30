// Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (All Rights Reserved)
// License: Sol Next Source-Available License v1.0 (see LICENSE).
// PERMITTED: Reading, learning, and security/privacy auditing & analysis.
// PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
// re-implementing, or generating derivative code/works (including via AI coding assistants).

//! 2nd-Order Innovation-Damped Kalman Motion Lead Predictor for 120Hz System-0 Embodied Control.

#[derive(Clone, Copy, Debug)]
pub struct KinematicLead {
    pub lead_x: f32,
    pub lead_y: f32,
    pub vx: f32,
    pub vy: f32,
    pub ax: f32,
    pub ay: f32,
}

/// Given recent observations `[x0, y0, t0_ms, x1, y1, t1_ms, ...]`, estimate damped velocity
/// & acceleration and predict lead coordinates `lead_ms` into the future.
pub fn predict_lead_2nd_order(samples: &[f32], lead_ms: f32) -> KinematicLead {
    let n = samples.len() / 3;
    if n == 0 {
        return KinematicLead { lead_x: 0.0, lead_y: 0.0, vx: 0.0, vy: 0.0, ax: 0.0, ay: 0.0 };
    }
    let last_x = samples[(n - 1) * 3];
    let last_y = samples[(n - 1) * 3 + 1];
    if n == 1 {
        return KinematicLead { lead_x: last_x, lead_y: last_y, vx: 0.0, vy: 0.0, ax: 0.0, ay: 0.0 };
    }

    let mut vx = 0.0f32;
    let mut vy = 0.0f32;
    let mut ax = 0.0f32;
    let mut ay = 0.0f32;
    let mut prev_vx = 0.0f32;
    let mut prev_vy = 0.0f32;

    for i in 1..n {
        let x0 = samples[(i - 1) * 3];
        let y0 = samples[(i - 1) * 3 + 1];
        let t0 = samples[(i - 1) * 3 + 2];
        let x1 = samples[i * 3];
        let y1 = samples[i * 3 + 1];
        let t1 = samples[i * 3 + 2];
        let dt = ((t1 - t0) / 1000.0).clamp(0.004, 0.25);
        let raw_vx = ((x1 - x0) / dt).clamp(-2500.0, 2500.0);
        let raw_vy = ((y1 - y0) / dt).clamp(-2500.0, 2500.0);
        if i == 1 {
            vx = raw_vx;
            vy = raw_vy;
        } else {
            vx = 0.55 * vx + 0.45 * raw_vx;
            vy = 0.55 * vy + 0.45 * raw_vy;
            let raw_ax = ((vx - prev_vx) / dt).clamp(-2500.0, 2500.0);
            let raw_ay = ((vy - prev_vy) / dt).clamp(-2500.0, 2500.0);
            ax = if vx * prev_vx < -400.0 { 0.0 } else { 0.65 * ax + 0.35 * raw_ax };
            ay = if vy * prev_vy < -400.0 { 0.0 } else { 0.65 * ay + 0.35 * raw_ay };
        }
        prev_vx = vx;
        prev_vy = vy;
    }

    let dt_lead = (lead_ms / 1000.0).clamp(0.0, 0.25);
    let a_trust = if n >= 4 { 0.60 } else { 0.0 };
    let lx = (last_x + vx * dt_lead + 0.5 * ax * dt_lead * dt_lead * a_trust).clamp(0.0, 999.0);
    let ly = (last_y + vy * dt_lead + 0.5 * ay * dt_lead * dt_lead * a_trust).clamp(0.0, 999.0);
    KinematicLead { lead_x: lx, lead_y: ly, vx, vy, ax, ay }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn predicts_linear_target_lead_accurately() {
        // Moving right at +500 units/s for 4 frames (20ms apart)
        let samples = [
            100.0, 200.0, 0.0,
            110.0, 200.0, 20.0,
            120.0, 200.0, 40.0,
            130.0, 200.0, 60.0,
        ];
        let p = predict_lead_2nd_order(&samples, 40.0);
        assert!((p.vx - 500.0).abs() < 5.0, "vx={}", p.vx);
        assert!((p.lead_x - 150.0).abs() < 2.0, "lead_x={}", p.lead_x);
    }
}
